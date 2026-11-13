"""From a log to per-sample evidence: one VE correction factor per usable sample and cylinder.

For the fuel injected at time t the ECU aimed at ``target lambda`` and multiplied the fuel by its closed-loop
trim.  The gas from that injection reaches the wideband a delay later.  If the VE table were right,

    measured lambda (t + delay) = target (t) / (trim (t) * enrichment (t))

so the factor by which the table is wrong at the operating point of time t is

    K = measured lambda (t + delay) * trim (t) * enrichment (t) / target (t)        new VE = old VE * K

A sample is used only when nothing else explains a lambda error: the wideband is ready, no fuel cut or
acceleration enrichment is recent, warm-up enrichment is small, and the operating point stayed put from a little
before the injection until the gas was measured.
"""
from __future__ import annotations

from dataclasses import dataclass, field
from typing import Dict, List, Optional, Sequence, Tuple

import numpy as np

from .channels import ChannelError, ChannelMap, cyl_role, discover
from .mlg import LogFile
from .settings import Settings
from .tune import CYL_NAME, FRONT, REAR, Tune

# gate codes, in the order they are tested; 0 = the sample is used
GATE_OK = 0
GATES: List[Tuple[int, str, str]] = [
    (1, "stopped", "Engine not running"),
    (2, "edge", "Start or end of a recording"),
    (3, "wideband", "Wideband not ready"),
    (4, "cut", "Fuel cut or recovery"),
    (5, "accel", "Acceleration enrichment or fuel film"),
    (6, "cold", "Warm-up enrichment"),
    (7, "overrun", "Closed-throttle overrun"),
    (8, "range", "Too rich for the sensor"),
    (9, "transient", "Operating point moving"),
    (10, "lean", "Lean spike: misfire or air at the sensor"),
    (11, "near_lean", "Next to a lean spike"),
]
GATE_LEAN = 10
GATE_NEAR_LEAN = 11
GATE_TITLE = {code: title for code, _key, title in GATES}
ELSEWHERE_KEY, ELSEWHERE_TITLE = "elsewhere", "Also recorded in another log"    # not a gate: see LogTrace.gate_seconds
GATE_KEY = {code: key for code, key, _title in GATES}


class _Range:
    """Min / max of an array over many [lo, hi) index windows (sparse table, built only as deep as needed)."""

    def __init__(self, x: np.ndarray):
        self._mn = [np.asarray(x, dtype=np.float64)]
        self._mx = [self._mn[0]]

    def _level(self, k: int) -> None:
        while len(self._mn) <= k:
            j = len(self._mn) - 1
            half = 1 << j
            a, b = self._mn[j], self._mx[j]
            if a.size <= half:
                self._mn.append(a)
                self._mx.append(b)
                continue
            self._mn.append(np.minimum(a[:-half], a[half:]))
            self._mx.append(np.maximum(b[:-half], b[half:]))

    def query(self, lo: np.ndarray, hi: np.ndarray) -> Tuple[np.ndarray, np.ndarray]:
        length = np.maximum(hi - lo, 1)
        k = np.floor(np.log2(length)).astype(int)
        self._level(int(k.max()) if k.size else 0)
        mn = np.empty(lo.shape, dtype=np.float64)
        mx = np.empty(lo.shape, dtype=np.float64)
        for kk in np.unique(k):
            sel = k == kk
            a, b = self._mn[kk], self._mx[kk]
            i0 = np.minimum(lo[sel], a.size - 1)
            i1 = np.clip(hi[sel] - (1 << kk), 0, a.size - 1)
            mn[sel] = np.minimum(a[i0], a[i1])
            mx[sel] = np.maximum(b[i0], b[i1])
        return mn, mx


def _long_runs(flag: np.ndarray, t: np.ndarray, min_seconds: float) -> np.ndarray:
    """``flag`` restricted to its runs that last at least ``min_seconds`` (a run touching the start counts)."""
    out = np.zeros(flag.shape, dtype=bool)
    if not flag.any():
        return out
    edges = np.flatnonzero(np.diff(np.concatenate([[0], flag.astype(np.int8), [0]])))
    for a, b in zip(edges[0::2], edges[1::2]):
        if a == 0 or t[b - 1] - t[a] >= min_seconds:
            out[a:b] = True
    return out


def _any_in(flag: np.ndarray, lo: np.ndarray, hi: np.ndarray) -> np.ndarray:
    """True where ``flag`` is set anywhere in [lo, hi)."""
    c = np.concatenate([[0], np.cumsum(flag.astype(np.int64))])
    return (c[np.maximum(hi, lo)] - c[lo]) > 0


@dataclass
class LogTrace:
    """Everything the analyzer derived from one log, sample by sample."""

    log: LogFile
    channels: ChannelMap
    t: np.ndarray
    dt: np.ndarray                      # seconds each sample stands for
    rpm: np.ndarray
    load: np.ndarray
    rf: np.ndarray                      # fractional row / column on the VE axes
    cf: np.ndarray
    delay: np.ndarray                   # modelled injection -> reading delay, s
    target: np.ndarray
    vvt_on: Optional[np.ndarray]
    lam: Dict[int, np.ndarray] = field(default_factory=dict)        # as logged
    lam_seen: Dict[int, np.ndarray] = field(default_factory=dict)   # reading that belongs to this injection
    trim: Dict[int, np.ndarray] = field(default_factory=dict)       # fuel multiplier applied by closed loop
    lnk: Dict[int, np.ndarray] = field(default_factory=dict)        # ln K, NaN where the sample is not used
    resid: Dict[int, np.ndarray] = field(default_factory=dict)      # ln K minus its one-second local mean
    gate: Dict[int, np.ndarray] = field(default_factory=dict)       # gate code per sample
    ve_logged: Dict[int, np.ndarray] = field(default_factory=dict)
    notes: List[str] = field(default_factory=list)
    tune_match: Dict[int, float] = field(default_factory=dict)      # fraction of samples whose logged VE = table
    # for folding a reading on the engine cycle (None / empty when the log has no engine-phase channel)
    theta: Optional[np.ndarray] = None  # position in the 720 degree cycle as an angle, radians (0..2 pi)
    fold_group: Optional[np.ndarray] = None                         # stretches over which the phase is one count
    fold: Dict[int, np.ndarray] = field(default_factory=dict)       # ln lambda minus its local mean, per record
    coast: Optional[np.ndarray] = None  # closed-throttle coasting as closed_throttle() tells it, None when it cannot
    idle: Optional[np.ndarray] = None   # idling, likewise
    # conditions of the usable data: baro_mult (median barometric fuel multiplier), clt_hot (temperature reached),
    # cool_share (share of the usable data more than 10 C below that)
    facts: Dict[str, float] = field(default_factory=dict)

    def usable(self, cyl: int) -> np.ndarray:
        return self.gate[cyl] == GATE_OK

    def gate_seconds(self, cyl: int) -> Dict[str, float]:
        """Seconds of running data removed by each gate, and kept ("used")."""
        g = self.gate[cyl]
        # a stretch of the ride that another log holds as well is counted there, and shown here as what it is
        there = getattr(self.log, "elsewhere", None)
        here = np.ones(g.size, dtype=bool) if there is None else ~there
        out = {"used": float(self.dt[(g == GATE_OK) & here].sum())}
        for code, key, _title in GATES:
            out[key] = float(self.dt[(g == code) & here].sum())
        if there is not None:
            out[ELSEWHERE_KEY] = float(self.dt[there].sum())
        return out


def _typical_step(step: np.ndarray, width: int = 9) -> np.ndarray:
    """The usual time between records around each record: the median of the ``width`` steps centred on it.
    Where the rate changes from one record to the next, every record keeps the rate of its own side."""
    if step.size < width:
        return np.full(step.size, float(np.median(step)))
    half = width // 2
    padded = np.concatenate([step[half:0:-1], step, step[-2:-half - 2:-1]])
    return np.median(np.lib.stride_tricks.sliding_window_view(padded, width), axis=1)


def model_delay(rpm: np.ndarray, s: Settings) -> np.ndarray:
    """Seconds from an injection to the wideband reading that shows it."""
    return s.delay_cycles * 120.0 / np.maximum(rpm, 300.0) + s.delay_lag_s


def _local_mean_residual(t: np.ndarray, x: np.ndarray, ok: np.ndarray, half_window=0.5) -> np.ndarray:
    """x minus the mean of the usable samples within +/- half_window seconds (NaN where not usable or alone).
    ``half_window`` is one number or one per sample."""
    out = np.full(x.shape, np.nan)
    xs = np.where(ok, x, 0.0)
    c1 = np.concatenate([[0.0], np.cumsum(xs)])
    c0 = np.concatenate([[0], np.cumsum(ok.astype(np.int64))])
    lo = np.searchsorted(t, t - half_window, side="left")
    hi = np.searchsorted(t, t + half_window, side="right")
    n = c0[hi] - c0[lo]
    good = ok & (n >= 4)
    mean = (c1[hi] - c1[lo]) / np.maximum(n, 1)
    # the mean includes the sample itself, which shrinks the residual by (n-1)/n: undo that
    out[good] = (x[good] - mean[good]) * (n[good] / (n[good] - 1.0))
    return out


def trim_multiplier(log: LogFile, cm: ChannelMap, role: str) -> np.ndarray:
    """A closed-loop trim as a fuel multiplier (1 = no trim); all ones when the channel is absent.

    The same channel is written in several ways.  TunerStudio logs of this firmware store the multiplier and
    show it as percent around zero (scale 100, transform -1); logs from the ECU's SD card store the bare
    multiplier; logs written by the rusEFI console show percent around 100; older firmware logs percent around
    zero as an integer.  In the first three the STORED number is the multiplier itself, so the field's scale and
    transform are undone and that number is used; only when it does not look like a multiplier is the value
    taken as percent around zero."""
    if not cm.has(role):
        return np.ones(log.n)
    name = cm.name(role)
    value = log.get(name)
    fin = np.isfinite(value)
    f = log.field_of(name)
    if f.is_float and f.scale != 0 and fin.any():
        stored = value / f.scale - f.transform
        off = np.abs(stored[fin] - 1.0)
        if float(np.median(off)) < 0.35 and float(np.percentile(off, 99)) < 0.6:
            return np.where(fin, stored, 1.0)
    return 1.0 + np.where(fin, value, 0.0) / 100.0


# How far above its rest position the throttle plate may sit and still count as closed, in points of travel.
# Measured on the real logs with a grip channel (about 300): with the grip at rest the plate stays within 3 points
# of where it idles while the bike coasts (the road speed falls for 65 to 88 % of that time, MAP 15 to 35 kPa).
# From 3 points up the road speed is held instead, which is cruise control: light cruise sits 3 to 6 points up
# (MAP about 40 kPa), a steady motorway cruise 10 to 15.  In the TunerStudio logs whose flags are good, 11 % of the
# time flagged as coasting and 0.4 % of the time flagged as idling lie above this, most of it cruise control.
PLATE_REST_MARGIN = 3.0
# A load that a closed throttle cannot reach: where a log cannot tell whether the throttle was closed, only a cell
# at this load or above counts as running under power.  Closed-throttle running sits at 15 to 35 kPa coasting and
# about 40 kPa idling on these engines, light cruise at about 40 kPa; 60 kPa is power on any of them.
POWER_LOAD_KPA = 60.0
_MIN_RECORDS = 50           # fewer records than this say nothing about a channel
_JUDGE_FLAGS_S = 5.0        # ... and the flags are judged on at least this much closed-throttle running
_IDLES_FOR_S = 20.0         # "the engine clearly idles": this long at idle speed with the plate at rest


def closed_throttle(log: LogFile, cm: ChannelMap, tune: Tune, rpm: np.ndarray, s: Settings,
                    notes: List[str]) -> Tuple[Optional[np.ndarray], Optional[np.ndarray]]:
    """(coasting, idling) per record: the throttle is closed with the engine above idle speed, or at idle.
    (None, None) when the log cannot say, and one of the two is None when only the other can be told.

    A closed throttle is the rider's hand and the plate.  On cruise control the grip is at rest, and the ECU's
    own coasting flag is set because it looks at the grip too, while the plate is open and the engine pulls.
    So wherever the log has a throttle position, the plate must also sit within PLATE_REST_MARGIN of where it
    rests: its usual position at idle or, in a log without an idle, the lowest position it takes.

    The ECU's flags are used where they behave like states and agree with the grip.  In logs from the ECU's SD
    card they do neither: they change several times a second and are often both set, which the ECU's idle
    logic cannot do, or they are never set at all.  There, and for a state the log has no flag for, the grip
    position against the tune's idle threshold says it (on TunerStudio logs it agrees with the flags on 96 % of
    the closed-throttle records)."""
    n = log.n
    running = rpm >= s.min_rpm
    n_run = int(running.sum())
    seconds = np.clip(np.diff(log.time, append=log.time[-1:]), 0.0, 0.5)       # per record, pauses left out
    limit = float(tune.facts.get("idle_grip_limit") or 0.0)
    limit = limit if np.isfinite(limit) and limit > 0 else 2.0
    idle_rpm = float(tune.facts.get("stft_idle_rpm") or 0.0)
    idle_rpm = idle_rpm if np.isfinite(idle_rpm) and idle_rpm > 0 else 1400.0
    flag = {key: cm.get(log, key) > 0 for key in ("coasting", "idling") if cm.has(key)}
    one = len(flag) == 1
    they, verb = ("it", "is") if one else ("they", "are")
    why = ""                # why the ECU's flags are not believed, where they are not
    if flag and n_run >= _MIN_RECORDS:
        changes = sum(int(np.count_nonzero(np.diff(f[running].astype(np.int8)))) for f in flag.values()) / (n_run * len(flag))
        both = float(np.mean(flag["coasting"][running] & flag["idling"][running])) if len(flag) == 2 else 0.0
        if changes > 0.03 or both > 0.02:
            why = "it changes too often to be a state" if one else "they change too often to be states"
    grip_closed = None
    if cm.has("pedal"):
        grip = cm.get(log, "pedal")
        grip_closed = np.isfinite(grip) & (grip < limit) & running

    # where the plate rests, and which records have it there
    at_rest = np.ones(n, dtype=bool)
    have_plate = False
    if cm.has("tps"):
        tps = cm.get(log, "tps")
        known = running & np.isfinite(tps)
        at_idle = grip_closed & (rpm <= idle_rpm) & known if grip_closed is not None else np.zeros(n, dtype=bool)
        if at_idle.sum() < _MIN_RECORDS and "idling" in flag and not why:
            at_idle = flag["idling"] & known
        rest = None
        if at_idle.sum() >= _MIN_RECORDS:
            rest = float(np.median(tps[at_idle]))
        elif known.sum() >= _MIN_RECORDS:
            # No idle in this log.  The plate is never held under its rest position for long, so its low end
            # stands in.  The 2nd percentile came within 1.5 points of the real rest in 89 % of 227 real rides
            # with their idle taken away, and too high by more than 3 in one; the 10th was too high in nine,
            # and in all four real logs of nothing but cruise control.
            rest = float(np.percentile(tps[known], 2))
        if rest is not None:
            have_plate = True
            at_rest = ~(tps > rest + PLATE_REST_MARGIN)
    plate = "with the throttle plate at rest " if have_plate else ""

    grip_rejected = ""      # why a grip position the log does have is not used (said once, in the log's one note)
    if grip_closed is not None and have_plate:
        # A grip that never reads closed while the engine sits at idle speed with the plate at rest is not the
        # rider's hand (a sensor offset, or a tune whose idle threshold is not this bike's).
        idles = running & (rpm <= idle_rpm) & at_rest
        if float(seconds[idles].sum()) >= _IDLES_FOR_S and float(np.mean(grip_closed[idles])) < 0.1:
            grip_rejected = (f"the grip position hardly ever reads under {limit:g} % in this log although the engine "
                             "idles, so it is not used to tell a closed throttle")
            grip_closed = None

    if flag and not why and grip_closed is not None:
        # The flags against the grip: of the running with the grip and the plate at rest, at least half must
        # carry a flag.  A single flag answers for its own part only, and "above idle speed" is taken with
        # room to spare, because the ECU's own limit between idling and coasting is not the tune's.
        part = grip_closed & at_rest
        where = ""
        if one and "coasting" in flag:
            part, where = part & (rpm > 1.25 * idle_rpm), "above idle speed "
        elif one:
            part, where = part & (rpm <= idle_rpm), "at idle speed "
        flagged = np.zeros(n, dtype=bool)
        for f in flag.values():
            flagged |= f
        n_part = int(part.sum())
        if (n_part >= _MIN_RECORDS and float(seconds[part].sum()) >= _JUDGE_FLAGS_S
                and int((flagged & part).sum()) < 0.5 * n_part):
            share = 100.0 * float((flagged & part).sum()) / n_part
            why = (f"{they} {verb} set in only {share:.0f} % of the running {where}with the grip "
                   f"{'and the throttle plate ' if have_plate else ''}at rest")

    name = f"{next(iter(flag))} flag is" if one else "idling and coasting flags are"
    if flag and not why:
        if grip_rejected:
            notes.append(grip_rejected)
        coast = flag["coasting"] & at_rest if "coasting" in flag else None
        idle = flag["idling"] & at_rest if "idling" in flag else None
        if grip_closed is not None:
            # A state this log has no flag for comes from the grip: a closed throttle that the one flag does
            # not claim is the other state, as in the ECU's own logic (whose idle speed is not the tune's).
            closed = grip_closed & at_rest
            if coast is None:
                coast = closed & ~idle
            if idle is None:
                idle = closed & ~coast
            # With both flags there is still running that neither claims: the ECU sets no flag while the bike
            # rolls with the engine at idle speed (clutch in, coasting to a stop; its maxIdleVss).  Hand off the
            # grip and plate at rest is a closed throttle all the same, and little exhaust flows.
            unclaimed = closed & ~coast & ~idle
            coast = coast | (unclaimed & (rpm > idle_rpm))
            idle = idle | (unclaimed & (rpm <= idle_rpm))
        return coast, idle
    if grip_closed is None:
        # Said for every log it is true of, in ONE note: a cell of such a log is judged without knowing the
        # throttle.  A grip that is there but was not believed is named as such (the log does have one).
        unknown = (f"whether the throttle was closed cannot be told from it, so its cells below {POWER_LOAD_KPA:g} kPa "
                   "are treated as possibly closed-throttle running, where air at the sensor can make readings lean")
        if grip_rejected:
            flags_too = (f"the ECU's {name} not usable either ({why})" if why
                         else "the log has no idling / coasting flags")
            notes.append(f"{grip_rejected}, and {flags_too}: {unknown}")
        elif why:
            notes.append(f"the ECU's {name} not usable in this log ({why}) and it has no grip position: {unknown}")
        else:
            notes.append(f"this log has neither the ECU's idling / coasting flags nor a grip position: {unknown}")
        return None, None
    if why:
        notes.append(f"the ECU's {name} not usable in this log ({why}); a grip position under {limit:g} % {plate}is "
                     "taken as a closed throttle instead")
    closed = grip_closed & at_rest
    return closed & (rpm > idle_rpm), closed & (rpm <= idle_rpm)


# ---- VE blend tables ----------------------------------------------------------------------------------------------
_BLEND_TELLS = 25 * 0.005 ** 2      # least movement of the blend that can show whether the logged VE follows it:
                                    # half a percent over 25 records, as a sum of squares of ln(blend)
_NODE_RECORDS = 5                   # a table node speaks for itself with this many records next to it
_NODES_TELL = 6                     # ... and this many such nodes are needed to compare them


def _table_weights(rf: np.ndarray, cf: np.ndarray, shape: Tuple[int, int]) -> Tuple[np.ndarray, np.ndarray]:
    """The four table nodes around each fractional position and their weights (how the ECU reads a table)."""
    nr, nc = shape
    r0 = np.clip(np.floor(rf).astype(np.int64), 0, max(nr - 2, 0))
    c0 = np.clip(np.floor(cf).astype(np.int64), 0, max(nc - 2, 0))
    fr = np.clip(rf - r0, 0.0, 1.0)
    fc = np.clip(cf - c0, 0.0, 1.0)
    r1 = np.minimum(r0 + 1, nr - 1)
    c1 = np.minimum(c0 + 1, nc - 1)
    nodes = np.stack([r0 * nc + c0, r1 * nc + c0, r0 * nc + c1, r1 * nc + c1])
    weights = np.stack([(1 - fr) * (1 - fc), fr * (1 - fc), (1 - fr) * fc, fr * fc])
    return nodes, weights


def _without_table_part(ys: Sequence[np.ndarray], nodes: np.ndarray, weights: np.ndarray, n_nodes: int,
                        keep: np.ndarray) -> List[np.ndarray]:
    """Each of ``ys`` minus its least-squares fit by a value per table node, read with the table's own weights:
    what is left is the part no difference between two tables could explain.  Fitted on the ``keep`` records."""
    k = keep.astype(np.float64)
    gram = np.zeros(n_nodes * n_nodes)
    for i in range(4):
        for j in range(4):
            gram += np.bincount(nodes[i] * n_nodes + nodes[j], weights=weights[i] * weights[j] * k,
                                minlength=n_nodes * n_nodes)
    gram = gram.reshape(n_nodes, n_nodes)
    gram[np.diag_indices(n_nodes)] += 1e-6 * max(float(np.trace(gram)) / n_nodes, 1e-6)     # nodes never visited
    out = []
    for y in ys:
        rhs = np.zeros(n_nodes)
        for i in range(4):
            rhs += np.bincount(nodes[i], weights=weights[i] * y * k, minlength=n_nodes)
        coef = np.linalg.solve(gram, rhs)
        out.append(y - (weights * coef[nodes]).sum(axis=0))
    return out


def _slope(d: np.ndarray, b: np.ndarray, clear, least: int) -> Tuple[float, float, float]:
    """Least-squares slope of ``d`` on ``b`` once ``clear(ys, keep)`` has taken out of both what else explains
    them, outliers clipped (never below ``least`` points): (slope, its standard error, sum of squares of the
    cleared ``b``)."""
    keep = np.ones(d.size, dtype=bool)
    slope = sxx = float("nan")
    res = np.zeros(d.size)
    for _ in range(4):
        dc, bc = clear([d, b], keep)
        sxx = float(np.sum(bc[keep] ** 2))
        if not sxx > 0:
            return float("nan"), float("inf"), 0.0
        slope = float(np.sum(bc[keep] * dc[keep]) / sxx)
        res = dc - slope * bc
        centre = float(np.median(res[keep]))
        sigma = 1.4826 * float(np.median(np.abs(res[keep] - centre)))
        again = np.abs(res - centre) <= max(4.0 * sigma, 0.005)
        if again.sum() < least or np.array_equal(again, keep):
            break
        keep = again
    return slope, float(np.sqrt(np.sum(res[keep] ** 2) / max(int(keep.sum()) - 2, 1) / sxx)), sxx


def logged_ve_holds_blend(logged: np.ndarray, lookup: np.ndarray, blend: np.ndarray, running: np.ndarray,
                          rf: np.ndarray, cf: np.ndarray, shape: Tuple[int, int], ask_nodes: bool = True) -> bool:
    """Whether a cylinder's logged VE holds the blend tables' share, read off how it moves WITH the blend.

    d = ln(logged VE / this tune's table lookup) and b = ln(blend factor).  If the logged VE holds the blend, d
    rises one for one with b; if it does not, d ignores b.  Whether the lookup fits the logged VE says nothing:
    the tune loaded here may differ from the table the ECU ran, and then neither fits.

    A table that differs moves d as well, so the question is asked twice, each time with an error that knows it:

    1. Inside the table's cells: d and b with their best fit by one value per table node taken out.  What is
       left is what no difference between two tables can explain.  A blend that switches with cam position, or
       anywhere but on the table's own nodes, leaves plenty, and an edit of the very columns it acts on leaves
       this slope alone (the plain slope of d on b goes from 1 to below a half there).
    2. From node to node (``ask_nodes``), where the blend follows the table's own grid: d and b averaged per
       node, and the slope of one on the other with an intercept.  Every node is one sample of how the two
       tables differ, so the error knows how little a 2 % blend can show against tables 5 % apart from cell to
       cell.  What it cannot know is an edit of just the nodes the blend sits on: a table raised 5 % where a
       blend of +8 % acts looks, from node to node, like a logged VE without the blend.

    The slope must be clearly on one side of a half.  Where neither can tell, and where the blend hardly moves
    at all, the logged VE is taken to hold the blend: the firmware computes the VE it logs after its blend
    tables.  That is known for the rear cylinder, so the rear is not asked from node to node at all; the front
    cylinder's VE comes from code that is not public, and there the nodes may say no.  (On 3000 random rides
    with tables up to 10 % apart per cell, noise and blends of 1 to 15 %, a logged VE that holds the blend was
    never taken for one that does not.)"""
    with np.errstate(divide="ignore", invalid="ignore"):
        ratio = logged / lookup
    ok = running & np.isfinite(ratio) & (ratio > 0.5) & (ratio < 2.0) & np.isfinite(blend) & (blend > 0.0)
    if int(ok.sum()) < _MIN_RECORDS:
        return True
    d, b = np.log(ratio[ok]), np.log(blend[ok])
    nodes, weights = _table_weights(rf[ok], cf[ok], shape)
    n_nodes = shape[0] * shape[1]

    def mean_out(ys, keep):
        return [y - float(np.mean(y[keep])) for y in ys]

    slope, error, moved = _slope(d, b, lambda ys, keep: _without_table_part(ys, nodes, weights, n_nodes, keep),
                                 _MIN_RECORDS)
    # three times the error: neighbouring records are not independent
    if moved >= _BLEND_TELLS and abs(slope - 0.5) >= 3.0 * error:
        return slope > 0.5
    if not ask_nodes:
        return True
    nearest = nodes[np.argmax(weights, axis=0), np.arange(d.size)]
    count = np.bincount(nearest, minlength=n_nodes)
    seen = count >= _NODE_RECORDS
    if int(seen.sum()) >= _NODES_TELL:
        d_node = np.bincount(nearest, weights=d, minlength=n_nodes)[seen] / count[seen]
        b_node = np.bincount(nearest, weights=b, minlength=n_nodes)[seen] / count[seen]
        slope, error, moved = _slope(d_node, b_node, mean_out, _NODES_TELL)
        # Only a "no" is asked of the nodes, since a "yes" is what is assumed anyway, and a clear one: nodes next
        # to each other share table values, which makes this error smaller than it should be.
        if moved >= _BLEND_TELLS / _NODE_RECORDS and slope + 5.0 * error < 0.5:
            return False
    # Neither way of asking could tell: a blend that stays the same all through the log moves nothing.  One thing
    # is left.  If the tune loaded here is the very table the ECU ran, the logged VE is its lookup to the last
    # digit, with the blend or without it, and which of the two it is settles the matter.  A different table
    # cannot pass for an answer here, because then neither fits; and a blend too small to tell the two fits
    # apart is too small to matter.
    acts = ok & (np.abs(blend - 1.0) >= 0.002)
    if int(acts.sum()) >= _MIN_RECORDS:
        plain = float(np.mean(np.abs(logged[acts] - lookup[acts]) <= 0.5))
        blended = float(np.mean(np.abs(logged[acts] - lookup[acts] * blend[acts]) <= 0.5))
        if plain >= 0.9 and blended <= 0.1:
            return False
    return True


# ---- the swing within the engine cycle in a slow log ---------------------------------------------------------------
_SLOW_STEP_S = 0.025        # slower than 40 records a second a log has a blind speed where engines are ridden
_BLIND_NEAR_RPM = 150.0     # this close to a blind speed more than half of a swing is hidden
_FOLD_NEEDS_HZ = 8.0        # below this rate the fold never finds its four readings within half a second


def cycle_swing_note(step: float, lo: float, hi: float, measured: bool, phase_known: bool = True) -> Optional[str]:
    """What a reader must be told about the swing of the reading within the engine cycle in one log, if anything.

    ``step``: seconds between two records of the ride; ``lo`` to ``hi``: the engine speeds of the samples used;
    ``measured``: the cycle fold has readings to speak of; ``phase_known``: the ECU knew the engine phase for
    most of the samples used.

    A slow log meets the same crank angle again and again wherever the time between two records is a whole
    number of engine cycles.  There a swing cannot be seen at all, and near those speeds it is seen smaller than
    it is: every one of them inside the speeds ridden is named.  (Where the time is a whole number of cycles
    and a half the logger meets two crank angles, and 5 RPM off that the swing is seen in full: no blind speed.)"""
    rate = 1.0 / step if step > 0 else float("inf")
    if not measured:
        swing = "the swing of the reading within the engine cycle, which is how reversion is recognised"
        if rate < _FOLD_NEEDS_HZ:
            return (f"logged at {rate:.0f} records a second: that is too slow to measure {swing} (log at 50 a second or "
                    "faster)")
        if not phase_known:
            return f"the ECU did not know the engine phase in this log, so {swing}, could not be measured"
        return f"{swing}, could not be measured in this log"
    if step <= _SLOW_STEP_S:
        return None
    every = 120.0 / step                # RPM at which one record spacing is one engine cycle
    first = max(int(np.ceil((lo - _BLIND_NEAR_RPM) / every)), 1)
    last = int(np.floor((hi + _BLIND_NEAR_RPM) / every))
    if last < first:
        return None
    near = [int(round(k * every / 50.0) * 50) for k in range(first, last + 1)]
    if len(near) > 4:
        where = f"{near[0]} RPM and every {int(round(every / 10.0) * 10)} RPM above that"
    else:
        where = ", ".join(str(v) for v in near) + " RPM"
    return (f"logged at {rate:.0f} records a second: the swing of the reading within the engine cycle is measured less "
            f"surely, and not at all near {where}, where the logger meets the same crank angle every time (log at 50 "
            "a second or faster)")


def build_trace(log: LogFile, tune: Tune, s: Settings, overrides: Optional[Dict[str, str]] = None) -> LogTrace:
    """Derive the per-sample evidence of one log.  Raises ChannelError when essential channels are missing."""
    cm = discover(log, overrides)
    notes: List[str] = list(cm.notes)
    if not cm.has("rpm"):
        raise ChannelError(f"{log.name}: no RPM channel")
    t = log.time
    n = log.n
    rpm = cm.get(log, "rpm")
    if cm.has("load"):
        load = cm.get(log, "load")
    else:
        axis = str(tune.facts.get("ve_load_axis", "MAP")).upper()
        role = "tps" if "TPS" in axis else "map"
        if not cm.has(role):
            raise ChannelError(f"{log.name}: no VE load-axis channel (looked for veTableYAxis and {role.upper()})")
        load = cm.get(log, role)
        notes.append(f"no veTableYAxis channel: using {cm.name(role)} as the VE load axis")
    rf, cf = tune.ve[REAR].frac_index(rpm, load)
    lively = (rpm >= s.min_rpm) & np.isfinite(load)
    if lively.sum() >= 50:
        bins = tune.ve[REAR].load_bins
        above = float(np.mean(load[lively] > bins[-1] + 0.5 * (bins[-1] - bins[-2])))
        below = float(np.mean(load[lively] < bins[0] - 0.5 * (bins[1] - bins[0])))
        if max(above, below) > 0.5:
            notes.append(f"{max(above, below) * 100:.0f} % of the running data lies {'above' if above > below else 'below'} "
                         f"the tune's load axis ({bins[0]:g} to {bins[-1]:g} {tune.ve[REAR].load_units}): the tune and "
                         "the log do not seem to use the same load axis or units")

    # Seconds each sample stands for (so 15 Hz and 100 Hz logs weigh the same per second of riding): the time to
    # the next record, but never more than three typical steps.  "Typical" is taken locally, because the rate
    # can change within a log (TunerStudio polls faster with the engine off) and one rate must not set the
    # ceiling for the other.
    dt = np.empty(n)
    step = np.diff(t)
    step_med = float(np.median(step)) if step.size else 0.01
    typical = np.full(n, step_med)
    for a, b in log.segments:
        if b - a >= 3:
            typical[a:b - 1] = _typical_step(step[a:b - 1])
            typical[b - 1] = typical[b - 2]
    dt[:-1] = np.minimum(step, 3.0 * typical[:-1])
    dt[-1] = typical[-1]
    for a, b in log.segments:
        dt[b - 1] = typical[b - 1]

    # target lambda: logged (includes adders and blends) or, failing that, the tune's table
    if cm.has("target_lambda"):
        target = cm.get(log, "target_lambda")
    elif cm.has("target_afr"):
        target = cm.get(log, "target_afr") / tune.stoich
        notes.append("no target lambda channel: using target AFR / stoich")
    elif tune.target is not None:
        target = tune.target.interp(rpm, load)
        notes.append("no target lambda channel: using the tune's target table (adders and blends are not seen)")
    else:
        raise ChannelError(f"{log.name}: no target lambda channel and no target table in the tune")

    delay = model_delay(rpm, s)
    enrich = np.ones(n)
    have_enrich = False
    for role in ("clt_corr", "post_crank"):
        if cm.has(role):
            v = cm.get(log, role)
            enrich = enrich * np.where(np.isfinite(v) & (v > 0.5), v, 1.0)
            have_enrich = True
    cut = (cm.get(log, "cut_code", 0.0) != 0) | (cm.get(log, "dfco", 0.0) != 0)
    if cm.has("inj_mass_1"):
        # deceleration fuel cut does not always raise a cut code: no fuel injected is the plain sign of it
        cut = cut | ((cm.get(log, "inj_mass_1") <= 0) & (rpm >= s.min_rpm))
    # the enrichment keeps adding fuel after its flag has dropped, so the fuel itself is the better witness;
    # the port wall film (logged for the rear cylinder, same dynamics on the front) is the other transient
    accel = cm.get(log, "ae_active", 0.0) != 0
    have_accel = cm.has("ae_active")
    if cm.has("ae_fuel"):
        # Milliseconds of extra fuel, zero while there is none: that is what it holds in every real log,
        # whatever the firmware calls it (in the 30 logs of the master line that names it "ms or fraction" it
        # is never negative and above zero for at most 0.9 s around a throttle movement).  A channel above zero
        # for most of a ride holds something else, a multiplier perhaps, and reading that as enrichment would
        # throw the ride away.
        adding = cm.get(log, "ae_fuel") > 0
        turning = rpm >= s.min_rpm
        if turning.sum() >= _MIN_RECORDS and float(np.mean(adding[turning])) > 0.5:
            notes.append(f"{cm.name('ae_fuel')!r} is above zero in {100.0 * float(np.mean(adding[turning])):.0f} % of the "
                         "running data, so it is not taken for acceleration-enrichment fuel in this log")
        else:
            accel = accel | adding
            have_accel = True
    have_wall = cm.has("wall_corr") and cm.has("inj_mass_1")
    if have_wall:
        fuel_mg = cm.get(log, "inj_mass_1") * 1000.0
        with np.errstate(divide="ignore", invalid="ignore"):
            share = np.abs(cm.get(log, "wall_corr")) / np.where(fuel_mg > 0, fuel_mg, np.nan) * 100.0
        accel = accel | (np.nan_to_num(share, nan=0.0) > s.wall_film_limit_pct)
    clt = cm.get(log, "clt", 999.0)
    tps = cm.get(log, "tps") if cm.has("tps") else None
    if tps is not None:
        tps = np.where(np.isfinite(tps), tps, 0.0)
    overrun_limit = float(tune.facts.get("stft_overrun_load") or 0.0)
    vvt = cm.get(log, "vvt") > 0 if cm.has("vvt") else None

    trace = LogTrace(log=log, channels=cm, t=t, dt=dt, rpm=rpm, load=load, rf=rf, cf=cf, delay=delay, target=target,
                     vvt_on=vvt, notes=notes)
    trace.coast, trace.idle = closed_throttle(log, cm, tune, rpm, s, notes)
    # Where each record sits in the 720 degree cycle.  The ECU reports it with tooth resolution, which is plenty
    # to see a reading that swings once per cycle, and it works at any logging rate because every record
    # carries its own phase.  A phase re-sync may turn the count by 360 degrees, so each stretch is its own group.
    phase_ok = np.zeros(n, dtype=bool)
    if cm.has("engine_phase"):
        ph = cm.get(log, "engine_phase")
        phase_ok = np.isfinite(ph) & (cm.get(log, "phase_known", 1.0) > 0)
        if float(np.nanmax(np.where(phase_ok, ph, 0.0))) > 1.0:        # a channel stuck at zero says nothing
            trace.theta = np.radians(np.where(phase_ok, ph, 0.0) * 0.5)
            resync = cm.get(log, "phase_resync", 0.0)
            trace.fold_group = np.where(np.isfinite(resync), resync, 0.0).astype(np.int64)
        else:
            phase_ok[:] = False

    # VE blend tables add a percentage on top of the VE table (by VVT position, for instance).  That share is in
    # the logged VE and stays in the tune, so it is no error of the table.
    blend = None
    for role in ("ve_blend_1", "ve_blend_2", "ve_blend_3", "ve_blend_4"):
        if cm.has(role):
            out = cm.get(log, role)
            out = np.where(np.isfinite(out) & (np.abs(out) < 60.0), out, 0.0)
            if np.any(out[rpm >= s.min_rpm] != 0):
                blend = (1.0 + out / 100.0) if blend is None else blend * (1.0 + out / 100.0)
    blend_out: List[str] = []       # cylinders whose logged VE had the blend's share taken out
    blend_left: List[str] = []      # ... and those whose logged VE does not move with the blend
    no_pump: List[int] = []         # cylinders without a live wideband pump-duty channel

    rpm_tol = np.maximum(s.steady_rpm, s.steady_rpm_pct / 100.0 * rpm)
    for cyl in tune.cylinders:
        lam_role = cyl_role("lambda", cyl)
        if cm.has(lam_role):
            lam = cm.get(log, lam_role)
        elif cm.has(cyl_role("afr", cyl)):
            lam = cm.get(log, cyl_role("afr", cyl)) / tune.stoich
            notes.append(f"{CYL_NAME[cyl]}: no lambda channel, using AFR / stoich")
        else:
            notes.append(f"{CYL_NAME[cyl]}: no lambda channel in this log, cylinder skipped")
            continue
        lam = np.where(np.isfinite(lam), lam, 0.0)
        # the closed loop trims fuel per bank, and the tune says which bank a cylinder is on (normally its own)
        bank = (tune.facts.get("bank") or {}).get(cyl)
        bank_cyl = {1: REAR, 2: FRONT}.get(bank, cyl)
        if bank_cyl != cyl:
            notes.append(f"{CYL_NAME[cyl]}: the tune puts this cylinder on bank {bank}, so that bank's trims are used for it")
        trim = trim_multiplier(log, cm, cyl_role("stft", bank_cyl)) * trim_multiplier(log, cm, cyl_role("ltft", bank_cyl))
        if not cm.has(cyl_role("stft", bank_cyl)):
            notes.append(f"{CYL_NAME[cyl]}: no short-term trim channel, assuming closed loop was off")
        elif bank_cyl == REAR and cyl == REAR and cm.has("gego"):
            # Gego is 100 x the rear short-term multiplier: a second reading of the same number
            gego = cm.get(log, "gego") / 100.0
            both = np.isfinite(gego) & (gego > 0.5) & (gego < 1.5) & (rpm >= s.min_rpm)
            if both.sum() >= 50:
                gap = float(np.median(np.abs(gego[both] - trim_multiplier(log, cm, cyl_role("stft", cyl))[both])))
                if gap > 0.01:
                    notes.append(f"the rear short-term trim channel and Gego disagree by {gap * 100:.1f} %: check how "
                                 "this log stores its trims before trusting the result")
        # exactly zero is how this firmware reports "no reading" (sensor cold, absent or dropped out); logs from
        # the SD card have no valid flag at all, so the zero is the only sign
        wb_ok = (cm.get(log, cyl_role("wb_valid", cyl), 1.0) > 0) & (lam > 0.05)
        # two different ways out of range: the pump saturates on a very rich mixture (the reading flat-lines),
        # and a misfire or free air at the sensor reads far lean.  The second is evidence about the cell.
        saturated = lam < s.lambda_min
        lean_out = lam > s.lambda_max
        pump_live = False
        if cm.has(cyl_role("wb_pump", cyl)):
            pump = cm.get(log, cyl_role("wb_pump", cyl))
            if float(np.nanmax(pump)) > 5.0:            # other controllers leave this channel at zero
                saturated |= (pump <= 3.0) | (pump >= 97.0)
                pump_live = True
        if not pump_live:
            no_pump.append(cyl)

        gate = np.full(n, 2, dtype=np.uint8)        # records outside every segment (torn ones) are never used
        lam_seen = np.full(n, np.nan)
        fold = np.full(n, np.nan)
        # a reading the cycle fold may use: a real number from a valid sensor, not the 0 of "not valid" nor the clamp
        readable = wb_ok & (lam > 0.3) & (lam < 1.99) & phase_ok
        for a, b in log.segments:
            if b - a < 5:
                gate[a:b] = 2
                continue
            ts = t[a:b]
            sl = slice(a, b)
            t_read = ts + delay[sl]
            lo_pre = np.searchsorted(ts, ts - s.steady_pre_s, side="left")
            hi_post = np.searchsorted(ts, t_read + s.steady_post_s, side="right")
            hi_read = np.searchsorted(ts, t_read, side="right")
            here = np.arange(b - a)
            g = np.zeros(b - a, dtype=np.uint8)

            def mark(mask: np.ndarray, code: int) -> None:
                g[(g == 0) & mask] = code

            mark(rpm[sl] < s.min_rpm, 1)
            mark((ts - s.steady_pre_s < ts[0]) | (t_read + s.steady_post_s > ts[-1]), 2)
            # a long invalid stretch is a warm-up (wait for the sensor to settle); a short one is a blip
            bad = ~wb_ok[sl]
            outage = _long_runs(bad, ts, s.wideband_outage_s)
            lo_settle = np.searchsorted(ts, ts - s.wideband_settle_s, side="left")
            lo_blip = np.searchsorted(ts, ts - s.wideband_blip_s, side="left")
            mark(_any_in(outage, lo_settle, hi_read) | _any_in(bad, lo_blip, hi_read), 3)
            lo_cut = np.searchsorted(ts, ts - s.cut_recovery_s, side="left")
            mark(_any_in(cut[sl], lo_cut, hi_read), 4)
            lo_acc = np.searchsorted(ts, ts - s.accel_recovery_s, side="left")
            mark(_any_in(accel[sl], lo_acc, hi_read), 5)
            if have_enrich:
                mark((enrich[sl] - 1.0) * 100.0 > s.max_enrichment_pct, 6)
            else:
                mark(clt[sl] < s.min_clt, 6)
            if s.skip_overrun:
                # closed-throttle coasting where the log can tell it (grip and plate at rest, above idle speed)
                if trace.coast is not None:
                    mark(trace.coast[sl], 7)
                elif overrun_limit > 0:
                    mark(load[sl] < overrun_limit, 7)
            mark(_any_in(saturated[sl] & ~lean_out[sl], here, hi_post) | ~(target[sl] > 0.5), 8)
            r_mn, r_mx = _Range(rpm[sl]).query(lo_pre, hi_post)
            load_range = _Range(load[sl])
            l_mn, l_mx = load_range.query(lo_pre, hi_post)
            lo_step = np.searchsorted(ts, ts - s.step_settle_s, side="left")
            s_mn, s_mx = load_range.query(lo_step, hi_post)
            # tolerances grow with load, so a boosted engine is not held to a naturally aspirated one's kPa
            steady_tol = np.maximum(s.steady_load, s.steady_load_pct / 100.0 * load[sl])
            step_tol = s.step_load * steady_tol / max(s.steady_load, 1e-9)
            moving = ((r_mx - r_mn) > rpm_tol[sl]) | ((l_mx - l_mn) > steady_tol) | ((s_mx - s_mn) > step_tol)
            if tps is not None and s.steady_tps > 0:
                # A throttle that moved a moment ago leaves the mixture lean (fuel film, enrichment not yet in
                # step) even when RPM and load have hardly changed: that is a transient-fuel error, not a VE error.
                lo_tps = np.searchsorted(ts, ts - s.steady_tps_s, side="left")
                t_mn, t_mx = _Range(tps[sl]).query(lo_tps, hi_post)
                moving |= (t_mx - t_mn) > s.steady_tps
            mark(moving, 9)
            # The reading credited to an injection is the record nearest to its arrival time, as logged.  A value
            # interpolated between two records would be smoother than the sensor is (and more so the slower the
            # log), and a far-lean record is one reading, not everything around it.
            near = np.clip(np.searchsorted(ts, t_read), 1, b - a - 1)
            near = np.where(t_read - ts[near - 1] <= ts[near] - t_read, near - 1, near)
            # last, so that they count only samples that were otherwise fit to use: far-lean time is the samples
            # whose own reading is far lean; the readings on either side of one are left out, on neither count
            mark(lean_out[sl][near], GATE_LEAN)
            mark(_any_in(lean_out[sl], here, hi_post), GATE_NEAR_LEAN)
            gate[sl] = g
            lam_seen[sl] = lam[sl][near]
            if trace.theta is not None:
                # The gas a record shows was fuelled one delay earlier: the record counts when that injection
                # does.  The reading is taken as logged (no interpolation), against its mean over a few cycles.
                src = np.clip(np.searchsorted(ts, ts - delay[sl], side="left"), 0, b - a - 1)
                okf = readable[sl] & ((g[src] == GATE_OK) | (g[src] == GATE_LEAN) | (g[src] == GATE_NEAR_LEAN))
                half = np.maximum(0.25, 1.5 * 120.0 / np.maximum(rpm[sl], 300.0))
                fold[sl] = _local_mean_residual(ts, np.log(np.where(okf, lam[sl], 1.0)), okf, half)

        if log.torn:
            gate[np.asarray(log.torn, dtype=np.int64)] = 2      # a torn record is never a sample
        ok = gate == GATE_OK
        # The fuel actually injected, against the fuel before trims, is the trim that was really applied: it
        # holds every multiplier, including ones the log has no channel for (long-term trim on SD-card logs).
        # Where that ratio is as clean as it is in TunerStudio logs it replaces the trim channels.
        mass_role = cyl_role("inj_mass", cyl)
        # One VE table for both cylinders: the front is fuelled from the rear's table, so the VE the ECU logged
        # for the rear is the one that counts for the front as well.  What such an ECU logs as the front's VE is
        # zero or a lookup of the table it does not use (seen in the three real logs of that kind).
        shared = cyl != REAR and tune.shared_table
        if cm.has("fuel_running") and cm.has(mass_role) and ok.any():
            share = np.ones(n)
            if cyl != REAR and not shared and cm.has("ve_1") and cm.has(cyl_role("ve", cyl)):
                with np.errstate(divide="ignore", invalid="ignore"):
                    share = cm.get(log, cyl_role("ve", cyl)) / cm.get(log, "ve_1")
            with np.errstate(divide="ignore", invalid="ignore"):
                applied = cm.get(log, mass_role) * 1000.0 / (cm.get(log, "fuel_running") * share)
            sane = np.isfinite(applied) & (applied > 0.5) & (applied < 2.0)
            both = ok & sane
            if both.sum() >= 50:
                gap = np.log(applied[both] / trim[both])
                med = float(np.median(gap))
                scatter = 1.4826 * float(np.median(np.abs(gap - med)))
                if scatter < 0.004:
                    if abs(med) > 0.003:
                        notes.append(f"{CYL_NAME[cyl]}: the injected fuel shows {np.expm1(med) * 100:+.1f} % more trim than "
                                     "the trim channels of this log; the injected fuel is used")
                    trim = np.where(sane, applied, trim)
                elif abs(med) > 0.01:
                    notes.append(f"{CYL_NAME[cyl]}: the injected fuel is {np.expm1(med) * 100:+.1f} % from what the trim "
                                 "channels of this log explain (a trim it does not record, such as long-term trim); "
                                 "the corrections are off by about that much")
        k = np.where(ok, lam_seen * trim * enrich / np.where(target > 0.5, target, 1.0), np.nan)
        # Refer every sample to the tune that was loaded here, not to whatever table the ECU held at that moment:
        # live tuning rewrites the table during a log, and a log may come from a slightly different tune.
        ve_role = "ve_1" if shared else cyl_role("ve", cyl)
        expect = None
        if cm.has(ve_role):
            expect = tune.ve[cyl].interp(rpm, load)
            if blend is not None:
                # The logged VE holds the blend tables' share, which must come out before it is compared with
                # the table.  Whether it does for this cylinder is read off the log: how the logged VE moves
                # with the blend, never whether a lookup fits it (the tune loaded here may not be the ECU's).
                if logged_ve_holds_blend(cm.get(log, ve_role), expect, blend, rpm >= s.min_rpm, rf, cf,
                                         tune.ve[cyl].shape, ask_nodes=cyl != REAR and not shared):
                    expect = expect * blend
                    blend_out.append(CYL_NAME[cyl].lower())
                else:
                    blend_left.append(CYL_NAME[cyl].lower())
            with np.errstate(divide="ignore", invalid="ignore"):
                ratio = cm.get(log, ve_role) / expect
            k = k * np.where(np.isfinite(ratio) & (ratio > 0.5) & (ratio < 2.0), ratio, 1.0)
        else:
            notes.append(f"{CYL_NAME[cyl]}: this log does not record the VE the ECU used, so it cannot be checked that "
                         "the ECU ran this tune's table; if it ran another one, the correction is off by the difference")
        lnk = np.full(n, np.nan)
        lnk[ok] = np.log(k[ok])
        resid = np.full(n, np.nan)
        for a, b in log.segments:
            resid[a:b] = _local_mean_residual(t[a:b], np.where(ok[a:b], lnk[a:b], 0.0), ok[a:b])

        trace.lam[cyl] = lam
        trace.lam_seen[cyl] = lam_seen
        trace.trim[cyl] = trim
        trace.lnk[cyl] = lnk
        trace.resid[cyl] = resid
        trace.gate[cyl] = gate
        if trace.theta is not None:
            trace.fold[cyl] = fold

        # does the tune given to us match what the ECU ran?  Against the expectation that was used above: with
        # a blend at work a matching tune's plain lookup is off by the blend, and that is no other table
        if cm.has(ve_role):
            logged = cm.get(log, ve_role)
            trace.ve_logged[cyl] = logged
            running = rpm >= s.min_rpm
            if running.any():
                trace.tune_match[cyl] = float(np.mean(np.abs(logged[running] - expect[running]) <= 0.5))

    # conditions of this log that the reader of a result should know about (turned into notes by the analyzer)
    used = np.zeros(n, dtype=bool)
    for g in trace.gate.values():
        used |= g == GATE_OK
    if blend is not None and used.any() and float(np.max(np.abs(blend[used] - 1.0))) >= 0.002:
        # said whenever a blend acted on samples that count (by more than a step of the table), whatever was
        # decided about it
        lo, hi = float(np.min(blend[used])), float(np.max(blend[used]))
        span = f"x{lo:.2f} to x{hi:.2f}" if hi - lo >= 0.005 else f"x{hi:.2f}"
        if blend_left:
            took = f"their share was taken out of the logged {' and '.join(blend_out)} VE; " if blend_out else ""
            does, it = ("does", "it") if len(blend_left) == 1 else ("do", "them")
            notes.append(f"VE blend tables were at work ({span}): {took}the logged {' and '.join(blend_left)} VE {does} "
                         f"not move with the blend in this log, so nothing was taken out of {it}. Check the "
                         "corrections where the blend acts")
        else:
            on = f" on the {' and '.join(blend_out)} VE" if blend_out else ""
            notes.append(f"VE blend tables were at work ({span}{on}): the corrections are for the VE table itself, "
                         "with the blend left as it is")
    if trace.theta is not None and used.any():
        # the logging rate of the ride itself: TunerStudio polls several times faster while the engine is off,
        # and those records must not pass for the rate the readings were taken at
        turning = rpm >= s.min_rpm
        ride = step[turning[:-1] & turning[1:]]
        # a fold with next to no readings measures nothing: a log too slow for it, or an engine that ran
        # without the ECU knowing which of the two revolutions it was in
        seen = max((int(np.isfinite(f).sum()) for f in trace.fold.values()), default=0)
        measured = seen >= 0.1 * int(used.sum())
        if measured or float(dt[used].sum()) >= 5.0:        # a few stray samples are no ride to speak about
            said = cycle_swing_note(float(np.median(ride)) if ride.size else step_med, float(np.min(rpm[used])),
                                    float(np.max(rpm[used])), measured, float(np.mean(phase_ok[used])) >= 0.5)
            if said:
                notes.append(said)
            known = float(dt[used & phase_ok].sum()) / max(float(dt[used].sum()), 1e-9)
            if measured and known < 0.9:
                # measured for part of the ride only: the cells of the rest have no swing to be judged by
                notes.append(f"the ECU knew the engine phase for only {known * 100:.0f} % of the usable data in this log: "
                             "the swing of the reading within the engine cycle is not checked for the rest")
    # A gate whose channel is missing is a gate that is off, and nothing else would say so.  One note for all of
    # them.  A missing valid flag needs none: a reading of exactly zero already means "no reading".
    gone = []
    if no_pump:
        card = " (logs from the SD card never have it)" if log.variant == "onboard" else ""
        gone.append(f"no wideband pump duty{card}: a reading stuck at the sensor's rich limit is recognised only below "
                    f"lambda {s.lambda_min:.2f}")
    if not have_accel:
        both = " or wall-film" if not have_wall else ""
        gone.append(f"no acceleration-enrichment{both} channel: tip-ins are recognised from throttle and load movement alone")
    elif not have_wall:
        # of three real sets analysed without it, one had three cells move (by up to 8.5 %), two had none
        gone.append("no usable wall-film channel: fuel still settling on the port walls is recognised from throttle "
                    "and load movement alone")
    if gone and used.any():
        notes.append("; ".join(gone))
    if used.any():
        if cm.has("baro_mult"):
            trace.facts["baro_mult"] = float(np.nanmedian(cm.get(log, "baro_mult")[used]))
        if cm.has("clt"):
            hot = float(np.nanpercentile(clt[used], 98))
            w = dt[used]
            trace.facts["clt_hot"] = hot
            trace.facts["cool_share"] = float(w[clt[used] < hot - 10.0].sum() / w.sum()) if np.isfinite(hot) else 0.0
    return trace
