"""Synthetic tunes and logs with a known answer, for the tests.

The simulated ECU fuels from its VE tables towards a target lambda.  The engine's real VE differs from the table
by a known factor per cylinder, so the wideband reads ``target x factor`` one transport delay later.  An analyzer
that works must return ``table x factor``.
"""
from __future__ import annotations

import struct
from typing import Callable, Dict, List, Optional, Sequence, Tuple

import numpy as np

RPM_BINS = [1000, 1500, 2000, 2500, 3000, 3500, 4000, 5000]
LOAD_BINS = [20, 30, 40, 55, 70, 85, 100]

_TYPES = {"u8": (0, ">u1"), "u16": (2, ">u2"), "i16": (3, ">i2"), "u32": (4, ">u4"), "f32": (7, ">f4")}


def make_msq(rear: np.ndarray, front: np.ndarray, rpm_bins: Sequence[float] = RPM_BINS,
             load_bins: Sequence[float] = LOAD_BINS, extra: str = "") -> str:
    """A minimal TunerStudio tune holding the two VE tables, laid out the way TunerStudio writes one."""
    def table(name: str, values: np.ndarray) -> str:
        rows = "".join("         " + " ".join(f"{v:.1f}" for v in row) + " \r\n" for row in values)
        return (f'<constant cols="{values.shape[1]}" digits="1" name="{name}" rows="{values.shape[0]}" units="%">\r\n'
                f"{rows}      </constant>\r\n")

    def column(name: str, values: Sequence[float], units: str) -> str:
        rows = "".join(f"         {v:.1f} \r\n" for v in values)
        return f'<constant cols="1" digits="0" name="{name}" rows="{len(values)}" units="{units}">\r\n{rows}      </constant>\r\n'

    return ('<?xml version="1.0" encoding="ISO-8859-1"?>\r\n<msq xmlns="http://www.msefi.com/:msq">\r\n'
            '<bibliography author="test" writeDate="Mon Jan 01 00:00:00 PST 2026"/>\r\n'
            '<versionInfo fileFormat="5.0" nPages="1" signature="rusEFI test.hd81"/>\r\n<page number="0">\r\n'
            + table("veTable", rear) + table("ve2Table", front)
            + column("veRpmBins", rpm_bins, "RPM") + column("veLoadBins", load_bins, "kPa")
            + '<constant name="useSecondVeTable">"Separate Tables"</constant>\r\n'
            + '<constant digits="1" name="stoichRatioPrimary" units=":1">14.7</constant>\r\n'
            + '<constant name="fuelAlgorithm">"Speed Density"</constant>\r\n'
            + '<constant digits="1" name="stft_maxOverrunLoad" units="load">15.0</constant>\r\n'
            + extra + "</page>\r\n</msq>\r\n")


def base_tables() -> Tuple[np.ndarray, np.ndarray]:
    """Smooth, plausible rear and front tables."""
    rpm = np.asarray(RPM_BINS, dtype=float)[None, :]
    load = np.asarray(LOAD_BINS, dtype=float)[:, None]
    rear = 55 + 0.35 * load + 12 * np.exp(-((rpm - 3500) / 1500) ** 2)
    front = rear * 0.97
    return np.round(rear, 1), np.round(front, 1)


def write_mlg(path: str, channels: List[Tuple[str, str, str, float, float]], columns: Dict[str, np.ndarray],
              t: np.ndarray, info: str = '"rusEFI test.hd81"\n"Capture Date: Mon Jan 01 00:00:00 PST 2026"\n\n\0',
              onboard: bool = False, pad: int = 0, pad_byte: int = 0xFF, marker_at: Optional[int] = None) -> None:
    """channels: (name, units, type, scale, transform).  Physical = (raw + transform) * scale, so raw is solved here."""
    n = t.size
    fields = b""
    dtype = [("blk", ">u1"), ("cnt", ">u1"), ("ts", ">u2")]
    for i, (name, units, kind, scale, transform) in enumerate(channels):
        code, np_type = _TYPES[kind]
        fields += struct.pack(">B34s10sBffb34s", code, name.encode("latin-1"), units.encode("latin-1"), 0, scale, transform, 3, b"")
        dtype.append((f"f{i}", np_type))
    dtype.append(("crc", ">u1"))
    rec = np.zeros(n, dtype=np.dtype(dtype))
    rec["cnt"] = np.arange(n) % 256
    rec["ts"] = np.round(t * 1e5).astype(np.int64) % 65536
    for i, (name, _units, kind, scale, transform) in enumerate(channels):
        raw = np.asarray(columns[name], dtype=np.float64) / scale - transform
        rec[f"f{i}"] = raw if kind == "f32" else np.rint(raw)
    body = rec.view(np.uint8).reshape(n, rec.dtype.itemsize).copy()
    body[:, -1] = body[:, 4:-1].sum(axis=1) & 0xFF
    rec_len = rec.dtype.itemsize - 5
    table_end = 24 + len(fields)
    info_bytes = b"" if onboard else info.encode("latin-1")
    info_start = 0 if onboard else table_end
    data_begin = table_end + len(info_bytes)
    header = struct.pack(">6sHIIIHH", b"MLVLG\0", 2, 0, info_start, data_begin, rec_len, len(channels))
    with open(path, "wb") as fh:
        fh.write(header + fields + info_bytes)
        if marker_at is None:
            fh.write(body.tobytes())
        else:
            fh.write(body[:marker_at].tobytes())
            fh.write(struct.pack(">BBH50s", 1, 0, 0, b"MARK 001"))
            fh.write(body[marker_at:].tobytes())
        if pad:
            fh.write(bytes([pad_byte]) * pad)


CHANNELS = [
    ("Time", "s", "f32", 1.0, 0.0), ("RPM", "RPM", "u16", 1.0, 0.0), ("veTableYAxis", "%", "u16", 0.01, 0.0),
    ("MAP", "kPa", "u16", 1 / 30, 0.0), ("TPS", "%", "i16", 0.01, 0.0), ("CLT", "deg C", "i16", 0.01, 0.0),
    ("Rear Lambda", "", "u16", 0.0001, 0.0), ("Front Lambda", "", "u16", 0.0001, 0.0),
    ("Fuel: target lambda", "", "u16", 0.0001, 0.0), ("Fuel: Rear VE", "ratio", "u16", 0.1, 0.0),
    ("ve2value", "", "f32", 1.0, 0.0), ("STFT: Bank 1", "%", "f32", 100.0, -1.0), ("STFT: Bank 2", "%", "f32", 100.0, -1.0),
    ("LTFT: Bank 1", "%", "f32", 100.0, -1.0), ("LTFT: Bank 2", "%", "f32", 100.0, -1.0),
    ("Fuel: Cut Code", "code", "u8", 1.0, 0.0), ("Fuel: TPS AE Active", "", "u8", 1.0, 0.0),
    ("wb1isValid", "", "u8", 1.0, 0.0), ("wb2isValid", "", "u8", 1.0, 0.0),
    ("Fuel: CLT correction", "", "f32", 1.0, 0.0), ("outputRequestPeriod", "", "u32", 1.0, 0.0),
    ("Sync: TDC Engine Phase", "deg", "f32", 1.0, 0.0), ("Idle: coasting", "", "u8", 1.0, 0.0),
    ("Idle: idling", "", "u8", 1.0, 0.0), ("accPedalUnfiltered", "%", "i16", 0.01, 0.0),
]
ECU_FLAGS = ("Idle: coasting", "Idle: idling")
GRIP = "accPedalUnfiltered"
PLATE_REST = 4.5        # % of travel where the throttle plate sits with the throttle closed (4 to 5 on the real bikes)
TOOTH_DEG = 11.25       # the ECU reports the engine phase with the resolution of its 32-tooth trigger wheel


def _interp(table: np.ndarray, rpm: np.ndarray, load: np.ndarray) -> np.ndarray:
    r = np.interp(load, LOAD_BINS, np.arange(len(LOAD_BINS)))
    c = np.interp(rpm, RPM_BINS, np.arange(len(RPM_BINS)))
    r0 = np.clip(np.floor(r).astype(int), 0, len(LOAD_BINS) - 2)
    c0 = np.clip(np.floor(c).astype(int), 0, len(RPM_BINS) - 2)
    fr, fc = r - r0, c - c0
    return ((1 - fr) * (1 - fc) * table[r0, c0] + fr * (1 - fc) * table[r0 + 1, c0]
            + (1 - fr) * fc * table[r0, c0 + 1] + fr * fc * table[r0 + 1, c0 + 1])


def simulate(plan: Sequence[Tuple[float, float, float]], rear: np.ndarray, front: np.ndarray,
             error: Dict[int, Callable[[np.ndarray, np.ndarray], np.ndarray]], rate: float = 50.0, seed: int = 1,
             target: float = 0.90, noise: float = 0.004, stft: Tuple[float, float] = (0.0, 0.0),
             delay_cycles: float = 2.0, delay_lag: float = 0.10,
             contaminate: Optional[Callable[[int, np.ndarray, np.ndarray, np.random.Generator], np.ndarray]] = None,
             warm_up_s: float = 0.0,
             swing: Optional[Callable[[int, np.ndarray, np.ndarray], np.ndarray]] = None,
             coast: Optional[Callable[[np.ndarray, np.ndarray], np.ndarray]] = None,
             cruise: Optional[Callable[[np.ndarray, np.ndarray], np.ndarray]] = None) -> Tuple[np.ndarray, Dict[str, np.ndarray]]:
    """plan: (rpm, load, seconds) holds joined by half-second ramps.  Returns (time, channel columns).

    ``error[cyl](rpm, load)`` is real VE / table VE.  ``contaminate(cyl, rpm, load, rng)`` returns a factor that
    multiplies the wideband reading (>= 1 for air or misfire).  ``swing(cyl, rpm, load)`` is the amplitude
    (fraction) of a swing of the reading once per engine cycle, the mark of reversion.  ``coast(rpm, load)`` says
    where the throttle is closed: there the ECU reports coasting, or idling below 1250 rpm, the grip is at rest
    and so is the throttle plate (at PLATE_REST; everywhere else it follows the load).  ``cruise(rpm, load)``
    says where cruise control holds the throttle: the rider's hand is off the grip, so the grip reads at rest
    and the ECU, which looks at the grip, reports coasting, while the plate stays open and the engine pulls."""
    rng = np.random.default_rng(seed)
    rpm_pts, load_pts, t_pts = [], [], []
    now = 0.0
    for rpm, load, secs in plan:
        t_pts += [now + 0.5, now + 0.5 + secs]
        rpm_pts += [rpm, rpm]
        load_pts += [load, load]
        now += 0.5 + secs
    t = np.arange(0.0, now, 1.0 / rate)
    rpm = np.interp(t, t_pts, rpm_pts)
    load = np.interp(t, t_pts, load_pts)
    cols: Dict[str, np.ndarray] = {"Time": t, "RPM": rpm, "veTableYAxis": load, "MAP": load,
                                   "CLT": np.full(t.size, 85.0), "Fuel: target lambda": np.full(t.size, target),
                                   "Fuel: Cut Code": np.zeros(t.size), "Fuel: TPS AE Active": np.zeros(t.size),
                                   "Fuel: CLT correction": np.ones(t.size),
                                   "outputRequestPeriod": np.full(t.size, 1e6 / rate)}
    cols["Fuel: Rear VE"] = _interp(rear, rpm, load)
    cols["ve2value"] = _interp(front, rpm, load)
    # crank angle: 6 degrees per second per RPM, reported in whole teeth within the 720 degree cycle
    crank = np.concatenate([[0.0], np.cumsum(rpm[:-1] * 6.0 / rate)]) + 137.0
    cols["Sync: TDC Engine Phase"] = np.floor((crank % 720.0) / TOOTH_DEG) * TOOTH_DEG
    closed = np.asarray(coast(rpm, load), dtype=bool) if coast is not None else np.zeros(t.size, dtype=bool)
    held = np.asarray(cruise(rpm, load), dtype=bool) & ~closed if cruise is not None else np.zeros(t.size, dtype=bool)
    cols["TPS"] = np.where(closed, PLATE_REST, load / 2.0)               # the plate rests only where the throttle is closed
    cols["Idle: coasting"] = ((closed | held) & (rpm >= 1250)).astype(float)
    cols["Idle: idling"] = ((closed | held) & (rpm < 1250)).astype(float)
    cols[GRIP] = np.where(closed | held, 0.0, np.maximum(load / 2.0, 4.0))      # the rider's hand
    delay =delay_cycles * 120.0 / rpm + delay_lag
    for cyl, name, trim in ((1, "Rear Lambda", stft[0]), (2, "Front Lambda", stft[1])):
        # the gas measured now was burned one delay ago, at the operating point of that moment
        t_src = t - delay
        src_rpm, src_load = np.interp(t_src, t, rpm), np.interp(t_src, t, load)
        lam = target * error[cyl](src_rpm, src_load) / (1.0 + trim / 100.0)
        lam = lam * (1.0 + rng.normal(0.0, noise, t.size))
        if swing is not None:
            # each cylinder's pipe breathes with its own exhaust event: the two swing about half a cycle apart
            lam = lam * (1.0 + swing(cyl, src_rpm, src_load) * np.cos(np.radians(crank * 0.5) + (0.0 if cyl == 1 else 3.2)))
        if contaminate is not None:
            lam = lam * contaminate(cyl, src_rpm, src_load, rng)
        cols[name] = np.clip(lam, 0.0, 2.0)
        cols[f"STFT: Bank {cyl}"] = np.full(t.size, trim)
        cols[f"LTFT: Bank {cyl}"] = np.zeros(t.size)
        cols[f"wb{cyl}isValid"] = (t >= warm_up_s).astype(float)
        cols[name] = np.where(t >= warm_up_s, cols[name], 0.0)
    return t, cols


def grid_plan(seconds: float = 4.0, rpms: Sequence[float] = RPM_BINS, loads: Sequence[float] = LOAD_BINS):
    """Hold every table node once, snaking through the table so consecutive holds are neighbours."""
    plan = []
    for i, load in enumerate(loads):
        row = list(rpms) if i % 2 == 0 else list(reversed(rpms))
        plan += [(rpm, load, seconds) for rpm in row]
    return plan
