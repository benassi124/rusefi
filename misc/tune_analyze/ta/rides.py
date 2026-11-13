"""Is this the same riding, recorded twice?

A laptop logging through TunerStudio and the ECU logging to its SD card record the same minutes twice, and a
tuner who loads both would have every second of them, and every pass, counted double.  Two logs hold the same
riding in the seconds of the ECU's own clock ("Uptime", whole seconds since power-on) that both of them
recorded within the same power-on of the same ECU.

The ECU's clock alone does not show that, because it starts from zero at every key-on: two rides on different
days cover the same seconds.  What does, in this order:

* the ECU's serial number: two different ECUs are never the same ride;
* the ECU's calendar clock: with it, clock minus uptime is the moment of power-on, the same in both recordings
  of one ride and different in any other.  It only counts when it has been set (a clock that was never set
  starts from the same default at every power-on);
* the injection counter, which counts from power-on: in two recordings of one ride it stands at the same number
  at the same second, and in two different rides it does not;
* failing all of these, the engine speed itself, moving the same way second by second (riding, not idling).

A log may cover several power-ons (TunerStudio keeps logging while the key is cycled, the SD card starts a file
at each one), so each power-on inside a log is looked at on its own.  And only the seconds that BOTH logs hold
are shared: where one of them has a hole, the other's records of that time are the only ones and stay in.
"""
from __future__ import annotations

from dataclasses import dataclass
from typing import List, Optional, Tuple

import numpy as np

from .mlg import LogFile

ECU_CLOCK_CHANNEL = "Uptime"
CALENDAR_CHANNEL = "rtcUnixEpochTime"
SERIAL_CHANNEL = "mcuSerial"
COUNTER_CHANNEL = "Fuel: Injection counter"
_CALENDAR_SET = 1.6e9               # a calendar clock before late 2020 was never set
_MIN_SECONDS = 20                   # seconds two logs must share before the engine's behaviour may decide
_MIN_RECORDS = 5                    # a power-on with fewer records than this is not looked at


@dataclass
class RideSignature:
    """What identifies the riding of one power-on of the ECU inside a log."""
    first: int                      # the records of the log that belong to this power-on: [first, last)
    last: int
    record_secs: np.ndarray         # the whole second of the ECU clock of each of those records
    secs: np.ndarray                # the whole seconds covered, each once, ascending
    rpm: np.ndarray                 # mean engine speed in each of them
    counter: Optional[np.ndarray]   # the injection counter at the end of each of them (None: not logged)
    power_on: Optional[float]       # calendar time of the ECU's power-on (None: no calendar clock, or never set)
    serial: Optional[float]         # the ECU's serial number (None: not logged)


def signatures(log: LogFile) -> List[RideSignature]:
    """One signature for every power-on of the ECU that the log covers (its clock starts over at each); empty
    without a usable ECU clock.  Worked out once per log: every pair of logs asks for it."""
    cached = getattr(log, "_ride_signatures", None)
    if cached is None:
        cached = _signatures(log)
        log._ride_signatures = cached
    return cached


def _signatures(log: LogFile) -> List[RideSignature]:
    if not (log.has(ECU_CLOCK_CHANNEL) and log.has("RPM")) or log.n < _MIN_RECORDS:
        return []
    clock = log.get(ECU_CLOCK_CHANNEL)
    if not np.isfinite(clock).all():
        return []
    rpm_all = log.get("RPM")
    rpm_all = np.where(np.isfinite(rpm_all), rpm_all, 0.0)
    counter_all = log.get(COUNTER_CHANNEL) if log.has(COUNTER_CHANNEL) else None
    if counter_all is not None and not np.isfinite(counter_all).all():
        counter_all = None
    calendar_all = log.get(CALENDAR_CHANNEL) if log.has(CALENDAR_CHANNEL) else None
    serial_all = log.get(SERIAL_CHANNEL) if log.has(SERIAL_CHANNEL) else None
    starts = np.concatenate([[0], np.flatnonzero(np.diff(clock) < 0) + 1, [clock.size]])
    out: List[RideSignature] = []
    for first, last in zip(starts[:-1], starts[1:]):
        first, last = int(first), int(last)
        if last - first < _MIN_RECORDS:
            continue
        part = slice(first, last)
        record_secs = clock[part].astype(np.int64)
        secs, inverse, count = np.unique(record_secs, return_inverse=True, return_counts=True)
        counter = None
        if counter_all is not None:
            counter = np.full(secs.size, -np.inf)
            np.maximum.at(counter, inverse, counter_all[part])
        power_on = None
        if calendar_all is not None:
            # Only records whose calendar clock has been set count, and they must agree: a clock that was set
            # (or corrected) during the ride gives two different moments of power-on, and then it says nothing.
            started = calendar_all[part] - clock[part]
            started = started[np.isfinite(started) & (calendar_all[part] > _CALENDAR_SET)]
            if started.size and float(started.max() - started.min()) <= 3.0:
                power_on = float(np.median(started))
        serial = None
        if serial_all is not None:
            number = float(np.median(serial_all[part]))
            if np.isfinite(number) and number != 0:
                serial = number
        out.append(RideSignature(first, last, record_secs, secs, np.bincount(inverse, weights=rpm_all[part]) / count,
                                 counter, power_on, serial))
    return out


def shared_seconds(a: RideSignature, b: RideSignature) -> Optional[np.ndarray]:
    """The seconds of the ECU clock that both power-ons recorded of the SAME riding; None when they share none
    or are different rides."""
    if a.serial is not None and b.serial is not None and a.serial != b.serial:
        return None
    common, ia, ib = np.intersect1d(a.secs, b.secs, return_indices=True)
    if common.size < 2:
        return None
    if a.power_on is not None and b.power_on is not None:
        return common if abs(a.power_on - b.power_on) <= 3.0 else None
    if common.size < _MIN_SECONDS:
        return None
    if a.counter is not None and b.counter is not None:
        ca, cb = a.counter[ia], b.counter[ib]
        running = np.concatenate([[False], (np.diff(ca) > 0) & (np.diff(cb) > 0)])
        if running.sum() < _MIN_SECONDS:
            return None                         # the engine hardly ran in what they share: nothing to count twice
        per_second = np.maximum(np.diff(ca, prepend=ca[0]), 1.0)
        close = np.abs(ca - cb) <= np.maximum(6.0, 0.15 * per_second)
        return common if float(np.mean(close[running])) >= 0.95 else None
    ra, rb = a.rpm[ia], b.rpm[ib]
    running = (ra >= 500.0) & (rb >= 500.0)
    if running.sum() < 30:
        return None
    ra, rb = ra[running], rb[running]
    if float(np.mean(np.abs(ra - rb) <= np.maximum(40.0, 0.03 * ra))) < 0.95:
        return None

    def alike(x: np.ndarray, y: np.ndarray) -> float:
        dx, dy = x - x.mean(), y - y.mean()
        spread = float(np.sqrt(np.mean(dx ** 2) * np.mean(dy ** 2)))
        return float(np.mean(dx * dy)) / spread if spread > 1.0 else 0.0

    # the same ups and downs, slow and from one second to the next: an idle that merely settles the same way
    # on two different days does not pass
    if alike(ra, rb) < 0.95 or alike(np.diff(ra), np.diff(rb)) < 0.6:
        return None
    return common


def same_ride(a: LogFile, b: LogFile) -> Optional[Tuple[np.ndarray, np.ndarray, int]]:
    """What two logs both recorded of the same riding: a mask over the records of each that lie in the shared
    seconds, and the number of those seconds.  None when they share nothing."""
    if a is b:
        return None
    in_a, in_b = np.zeros(a.n, dtype=bool), np.zeros(b.n, dtype=bool)
    seconds = 0
    signatures_b = signatures(b)
    for sa in signatures(a):
        for sb in signatures_b:
            common = shared_seconds(sa, sb)
            if common is None:
                continue
            in_a[sa.first:sa.last] |= np.isin(sa.record_secs, common)
            in_b[sb.first:sb.last] |= np.isin(sb.record_secs, common)
            seconds += int(common.size)
    return (in_a, in_b, seconds) if seconds else None


def records_per_second(log: LogFile) -> float:
    """How densely a log records the ECU's time: records per second of the ECU clock it covers (0 without one)."""
    found = signatures(log)
    covered = sum(int(sig.secs.size) for sig in found)
    return sum(sig.last - sig.first for sig in found) / covered if covered else 0.0
