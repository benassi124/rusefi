"""The analyzer: logs + tune -> a recommended rear and front VE table with a reason for every cell.

Pipeline (the same for a whole log, several logs, or a growing prefix during live replay):

1. ``evidence.build_trace``  one correction factor K per usable sample and cylinder (delay-aligned, gated)
2. ``cells.cell_stats``      per table node: seconds of data, median K, ripple, skew, passes, lean-spike time
3. ``cross_check``           where the two cylinders' readings imply very different air, one sensor is fooled
4. ``decide``                classify each node (not visited / thin / trusted / flagged) and size its correction
5. ``surface.fill_cells``    flagged nodes take the value of the smooth surface through the trusted ones
6. user overrides            per cell: follow the analyzer, use the readings, fill, mirror, or keep the tune

A wideband on a V-twin can be fooled in ways that all read LEAN: outside air reaching the sensor at low exhaust
flow, a misfire, pipes that breathe back.  A plain analyzer answers with fuel and the table grows a hump.  The
rules here are the ones a tuner applies by eye: readings that are noisy or jumpy are not believed; a correction
that does not fit the corrections around it is not believed; and when the two cylinders disagree about how much
air there is, the one asking for more is the suspect.
"""
from __future__ import annotations

import os
from dataclasses import dataclass, field
from typing import Dict, List, Optional, Sequence, Tuple

import numpy as np

from . import surface
from .cells import CellStats, Samples, cell_stats, pool_samples, weighted_quantile
from .evidence import POWER_LOAD_KPA, LogTrace, build_trace
from .mlg import LogFile, same_recording
from .rides import records_per_second, same_ride
from .settings import Settings
from .tune import CYL_NAME, FRONT, REAR, Tune

# cell status
UNVISITED, THIN, TRUSTED, NOISY, SHAPE, DISAGREE = 0, 1, 2, 3, 4, 5
STATUS_NAME = {UNVISITED: "Not visited", THIN: "Thin data", TRUSTED: "Trusted", NOISY: "Flagged: unsteady readings",
               SHAPE: "Flagged: does not fit its neighbours", DISAGREE: "Flagged: cylinders disagree"}
FLAGGED = (NOISY, SHAPE, DISAGREE)

# user override modes
AUTO, USE_MEASURED, FILL, KEEP, MIRROR = "auto", "measured", "fill", "keep", "mirror"


@dataclass
class CylinderResult:
    cyl: int
    stats: CellStats
    status: np.ndarray              # status code per cell
    reason: np.ndarray              # short machine-readable reason per cell (object array of str)
    measured_pct: np.ndarray        # what the samples say: median correction in percent (NaN if none)
    rich_edge_pct: np.ndarray       # correction estimated from the rich edge of the readings
    confidence: np.ndarray          # 0..1 share of the measured correction that is believed
    old: np.ndarray                 # the tune's table
    measured_ve: np.ndarray         # table with the believed share of every measured correction applied
    filled_ve: np.ndarray           # the full neighbour fill for every flagged or user-filled cell (NaN elsewhere)
    fill_inside: np.ndarray         # the fill is an interpolation between trusted cells (else: carried correction)
    fill_lower: np.ndarray          # how far a flagged cell's own readings let a fill go: down to its median's share,
                                    # up to its rich edge, never across the tune's value (so lower <= old <= upper)
    fill_upper: np.ndarray
    mirror_ve: np.ndarray           # what the other cylinder's readings imply for this cell (NaN if unknown)
    split_pct: np.ndarray           # air this cylinder's readings imply relative to the other's, percent (NaN)
    new: np.ndarray                 # the recommendation after overrides
    filled: np.ndarray              # cells whose recommended value is a fill or a mirror
    shape_pct: np.ndarray           # how far each recommended cell stands out from the smooth surface
    ripple_limit_pct: float
    clean_ripple_pct: float
    samples_seconds: float
    limited: np.ndarray             # the readings ask for more than the largest correction allowed in one pass
    samples: Optional[Samples] = None   # the pooled usable samples behind the statistics (for inspection)
    # the cylinders' normal relation under power: air the front's readings imply over the rear's, percent (NaN:
    # the cylinders were not compared).  ``split_pct`` is measured from this, not from zero.
    baseline_pct: float = float("nan")
    # for a cell that does not fit: its readings minus the median reading of the cells around it, percent
    misfit_pct: Optional[np.ndarray] = None
    # one VE table for both cylinders: cells whose value was set by what the OTHER cylinder needs
    follows_other: Optional[np.ndarray] = None
    # unsteady cells that the cylinder comparison marks as the suspect too: they never gain fuel
    also_suspect: Optional[np.ndarray] = None
    # the recommended table before the user's share of each change (the slider) was taken
    unscaled: Optional[np.ndarray] = None
    # one VE table for both cylinders: what this cylinder's readings alone would have made of the table
    own_new: Optional[np.ndarray] = None
    # noisy cells whose gain is capped by the median of their readings (at the share their data supports) and not
    # by the rich edge: where that median share is the smaller, and where the scatter is even under power
    gain_by_median: Optional[np.ndarray] = None
    # ... of those, the cells whose readings scatter evenly about their median under power: nothing points to
    # air at the sensor there
    even_scatter: Optional[np.ndarray] = None
    # a noisy cell between believed cells is held to the corrections those cells got: the lowest and the highest,
    # in percent (NaN for any other cell)
    span_low_pct: Optional[np.ndarray] = None
    span_high_pct: Optional[np.ndarray] = None

    @property
    def change_pct(self) -> np.ndarray:
        """Change from the tune in percent (0 for a table cell that holds nothing)."""
        live = self.old > 0
        return np.where(live, (self.new / np.where(live, self.old, 1.0) - 1.0) * 100.0, 0.0)

    def counts(self) -> Dict[int, int]:
        return {k: int((self.status == k).sum()) for k in STATUS_NAME}


@dataclass
class Result:
    tune: Tune
    settings: Settings
    traces: List[LogTrace]
    cylinders: Dict[int, CylinderResult]
    notes: List[str] = field(default_factory=list)
    cross: Optional["CrossCheck"] = None

    def new_tables(self) -> Dict[int, np.ndarray]:
        return {c: r.new for c, r in self.cylinders.items()}


Overrides = Dict[Tuple[int, int, int], Tuple[str, float]]     # (cyl, row, col) -> (mode, scale 0..1)


def change_limits(s: Settings) -> Tuple[float, float]:
    """The largest correction allowed in one go as (up, down) steps of ln VE, both positive.

    The limit is the same number of percent both ways: 30 % more fuel is x 1.30, 30 % less is x 0.70."""
    most = min(max(s.max_change_pct, 0.0), 95.0) / 100.0
    return float(np.log1p(most)), float(-np.log1p(-most))


def mode_available(cr: "CylinderResult", r: int, c: int, mode: str) -> bool:
    """Whether a user's choice for a cell has anything to work with.

    Mirroring needs readings of the other cylinder in that cell (and a comparison of the cylinders at all);
    using the readings needs readings.  A choice that cannot be honoured changes nothing, so it should neither
    be offered nor stored."""
    if not (cr.old[r, c] > 0):
        return mode in (AUTO, KEEP)
    if mode == MIRROR:
        return bool(np.isfinite(cr.mirror_ve[r, c]))
    if mode == USE_MEASURED:
        return bool(np.isfinite(cr.measured_pct[r, c]))
    return mode in (AUTO, FILL, KEEP)


def standard_error(st: CellStats, s: Settings) -> np.ndarray:
    """How uncertain each cell's measured correction is, in percent (1 sigma).

    A random part that shrinks with seconds of data and a pass-to-pass part that only shrinks with more separate
    passes through the cell."""
    sigma = np.where(np.isfinite(st.spread), np.maximum(st.spread * 100.0, 0.5), 5.0)
    n_ind = np.maximum(st.seconds / s.corr_time_s, 1e-6)
    passes = np.maximum(st.visits, 1)
    return np.sqrt(sigma ** 2 / n_ind + s.systematic_sigma_pct ** 2 / passes)


def confidence(st: CellStats, s: Settings) -> np.ndarray:
    """Share of a measured correction to apply: prior^2 / (prior^2 + standard error^2)."""
    conf = s.prior_sigma_pct ** 2 / (s.prior_sigma_pct ** 2 + standard_error(st, s) ** 2)
    return np.where(st.seconds >= s.min_seconds, conf, 0.0)


def _clean_ripple(st: CellStats, s: Settings) -> float:
    """The log's own idea of a quiet cell, in percent: the lowest decile of ripple among well-visited cells."""
    well = (st.seconds >= max(1.0, s.min_seconds)) & np.isfinite(st.ripple)
    if well.sum() < 6:
        return 2.0
    return float(np.clip(np.percentile(st.ripple[well], 10) * 100.0, 0.8, s.ripple_limit_pct))


def _ripple_limit(st: CellStats, s: Settings) -> float:
    return max(s.ripple_limit_pct, s.ripple_vs_clean * _clean_ripple(st, s))


def cycle_swing(st: CellStats, s: Settings) -> np.ndarray:
    """Cells whose reading swings once per engine cycle by more than the limit, and clearly more than noise.

    Under power the gas at the sensor is the same all through the cycle and the swing is a fraction of a
    percent.  A swing of several percent means the sensor sees exhaust during the pulse and something else
    (air, or gas drawn back up the pipe) between pulses: the mean of such a reading is not the mixture."""
    amp = np.nan_to_num(st.cycle_amp, nan=0.0) * 100.0
    return (amp > s.cycle_swing_limit_pct) & (np.nan_to_num(st.cycle_ratio, nan=0.0) >= s.cycle_swing_min_ratio)


CLOSED_SHARE = 0.7      # a cell belongs to closed-throttle running when this share of its data was taken there


def closed_share(st: CellStats) -> np.ndarray:
    """Share of each cell's data taken with the throttle closed, idling or coasting (NaN: the log cannot say)."""
    known = np.isfinite(st.coast_share) | np.isfinite(st.idle_share)
    return np.where(known, np.nan_to_num(st.coast_share, nan=0.0) + np.nan_to_num(st.idle_share, nan=0.0), np.nan)


def low_flow_zone(tune: Tune, sr: CellStats, sf: CellStats, both: np.ndarray) -> Tuple[np.ndarray, np.ndarray]:
    """(zone, under power): the cells whose data was mostly taken with the throttle closed, idling or coasting,
    and the cells known to have been run under power.

    Logs that cannot say: the lower end, by speed x load, of the cells both cylinders visited is the zone and
    the rest counts as under power.  Where some logs can say and others cannot, a cell that only the silent
    logs visited is neither: it is not held against a sensor, and the cylinders' normal relation is not read
    off it either."""
    cr, cf = closed_share(sr), closed_share(sf)
    known = np.isfinite(cr) | np.isfinite(cf)
    if known.any():
        zone = np.fmax(np.nan_to_num(cr, nan=0.0), np.nan_to_num(cf, nan=0.0)) >= CLOSED_SHARE
        return zone, known & ~zone
    flow = np.outer(tune.load_bins, tune.rpm_bins)
    zone = flow <= np.quantile(flow[both], 0.4) if both.any() else np.zeros(flow.shape, dtype=bool)
    return zone, ~zone


@dataclass
class CrossCheck:
    """What comparing the two cylinders says, per cylinder."""

    suspect: Dict[int, np.ndarray] = field(default_factory=dict)      # cells where this cylinder is the suspect
    mirror: Dict[int, np.ndarray] = field(default_factory=dict)       # VE the other cylinder implies for each cell
    split_pct: Dict[int, np.ndarray] = field(default_factory=dict)    # implied air relative to the other, percent
    baseline_pct: float = float("nan")                                # normal front-over-rear difference
    common_cells: int = 0           # cells both cylinders have data for
    reference_cells: int = 0        # ... of which under power: what the normal relation is taken from


def cross_check(tune: Tune, stats: Dict[int, CellStats], s: Settings) -> CrossCheck:
    """Compare the air the two widebands imply, cell by cell.

    Both cylinders draw from one manifold, so at the same speed and load their true VE differs by a few percent
    and that difference changes smoothly.  ``table x readings`` is each sensor's claim about the true VE.  Where
    the two claims drift apart by more than ``split_limit_pct`` from their normal relation, one sensor is being
    fooled, and since every known artefact (air at the sensor, misfire) reads lean, the cylinder that claims
    MORE air is the suspect."""
    out = CrossCheck()
    if REAR not in stats or FRONT not in stats or REAR not in tune.ve or FRONT not in tune.ve:
        return out
    sr, sf = stats[REAR], stats[FRONT]
    old_r, old_f = tune.ve[REAR].values, tune.ve[FRONT].values
    both = ((sr.seconds >= s.min_seconds) & (sf.seconds >= s.min_seconds) & np.isfinite(sr.lnk_med)
            & np.isfinite(sf.lnk_med) & (old_r > 0) & (old_f > 0))
    out.common_cells = int(both.sum())
    if both.sum() < 4:
        return out
    claim_r = np.log(np.maximum(old_r, 1e-3)) + np.where(both, sr.lnk_med, 0.0)
    claim_f = np.log(np.maximum(old_f, 1e-3)) + np.where(both, sf.lnk_med, 0.0)
    split = claim_f - claim_r                               # front over rear, natural log
    zone, powered = low_flow_zone(tune, sr, sf, both)
    # the normal relation: taken under power, where exhaust flows and the sensors are least likely fooled
    quiet = both & (np.nan_to_num(sr.ripple, nan=9.0) * 100.0 <= _ripple_limit(sr, s)) \
        & (np.nan_to_num(sf.ripple, nan=9.0) * 100.0 <= _ripple_limit(sf, s)) \
        & ~cycle_swing(sr, s) & ~cycle_swing(sf, s)
    pool = quiet if (quiet & powered).sum() >= 4 else both
    ref = pool & powered
    out.reference_cells = int(ref.sum())
    if ref.sum() < 4:
        # Nothing to compare against: with closed-throttle cells only, the "normal" relation would be taken from
        # the very cells under suspicion.  Better no verdict than one that flips as more data comes in.
        return out
    weights = np.minimum(np.minimum(sr.seconds, sf.seconds), 5.0)
    base = float(weighted_quantile(split[ref], weights[ref], 0.5)[0])
    dev = np.where(both, split - base, np.nan)
    limit = np.log1p(s.split_limit_pct / 100.0)
    out.baseline_pct = float(np.expm1(base) * 100.0)
    # A gap is held against a sensor only where a sensor can be fooled: at idle and coasting with the throttle
    # closed, when little exhaust flows.  Under power the two cylinders of a V-twin really breathe differently
    # (pipes, scavenging), and most tunes carry front and rear tables further apart than the limit somewhere.
    out.suspect[REAR] = both & zone & (dev < -limit)        # the rear claims more air than the front allows
    out.suspect[FRONT] = both & zone & (dev > limit)
    out.split_pct[REAR] = np.expm1(-dev) * 100.0
    out.split_pct[FRONT] = np.expm1(dev) * 100.0
    out.mirror[REAR] = np.where(both, np.exp(claim_f - base), np.nan)
    out.mirror[FRONT] = np.where(both, np.exp(claim_r + base), np.nan)
    return out


def decide(tune: Tune, cyl: int, st: CellStats, s: Settings, overrides: Optional[Overrides] = None,
           samples_seconds: float = 0.0, cross: Optional[CrossCheck] = None) -> CylinderResult:
    """Turn cell statistics into a recommended table."""
    table = tune.ve[cyl]
    old = table.values
    shape = old.shape
    rpm_bins, load_bins = table.rpm_bins, table.load_bins
    dead = ~(old > 0)                                       # a cell that holds nothing is left exactly as it is
    old_safe = np.where(dead, 1.0, old)
    visited = (st.seconds >= s.min_seconds) & ~dead
    limit, limit_down = change_limits(s)
    limited = visited & ((st.lnk_med > limit) | (st.lnk_med < -limit_down))
    measured = np.where(visited, np.clip(st.lnk_med, -limit_down, limit), np.nan)
    conf = confidence(st, s)
    clean = _clean_ripple(st, s)
    ripple_limit = max(s.ripple_limit_pct, s.ripple_vs_clean * clean)
    ripple_pct = st.ripple * 100.0
    nan = np.full(shape, np.nan)
    suspect = cross.suspect.get(cyl) if cross is not None else None
    # what the other cylinder's readings imply for each cell, held to the largest change allowed in one go
    mirror = cross.mirror.get(cyl, nan) if cross is not None else nan
    mirror = np.where(dead, np.nan, np.clip(mirror, old * np.exp(-limit_down), old * np.exp(limit)))
    split = cross.split_pct.get(cyl, nan) if cross is not None else nan

    # rule 1: noisy or jumpy readings are not believed
    status = np.full(shape, UNVISITED, dtype=np.int8)
    reason = np.full(shape, "", dtype=object)
    reason[~visited] = np.where(st.seconds[~visited] > 0, "too_little", "no_data")
    lean_share = st.lean_share * 100.0
    lean_out = (lean_share > s.lean_share_limit_pct) & ((st.seconds + st.lean_seconds + st.near_seconds) >= s.min_seconds)
    swing = visited & ~lean_out & cycle_swing(st, s)
    noisy = visited & ~lean_out & ~swing & np.isfinite(ripple_pct) & (ripple_pct > ripple_limit)
    skewed = np.isfinite(st.skew) & (st.skew > s.skew_limit) & np.isfinite(ripple_pct) & (ripple_pct > s.skew_min_ripple_pct)
    bursts = (st.lean_tail * 100.0 > s.lean_tail_limit_pct) & (st.lean_tail > 3.0 * st.rich_tail)
    spikes = visited & ~lean_out & ~swing & ~noisy & (skewed | bursts)
    disagree = (visited & ~lean_out & ~swing & ~noisy & ~spikes & np.isfinite(st.visit_spread)
                & (st.visit_spread * 100.0 > s.visit_spread_limit_pct))
    status[lean_out | swing | noisy | spikes | disagree] = NOISY
    reason[lean_out], reason[swing], reason[noisy] = "lean_out", "cycle_swing", "ripple"
    reason[spikes], reason[disagree] = "lean_spikes", "passes_disagree"
    good = visited & (status != NOISY)

    # rule 2: when the cylinders disagree about the air, the one claiming more is not believed
    if suspect is not None:
        two = good & suspect
        status[two], reason[two] = DISAGREE, "cylinders_disagree"
        good &= ~two
    # Thin: too little to lean on yet.  Less than a second or two of data, or one short pass that nothing has
    # confirmed.  A steady hold of a few seconds counts in one pass.  A thin cell moves by a reduced share.
    thin = (conf < 0.6) | (st.seconds < s.trust_seconds) | ((st.visits < 2) & (st.seconds < s.single_pass_seconds))
    # Thin as well: data that was all taken BESIDE the cell.  Every sample supports the four cells around it, so
    # a cell gathers seconds from running half a cell away without the engine ever having been there (the row
    # above the highest load that was ridden, for instance).  What its neighbour needs is then credited to it.
    beside = np.zeros(shape, dtype=bool)
    if st.core_seconds.shape == shape:
        beside = visited & (st.core_seconds < s.min_seconds)
    thin = thin | beside
    conf_full = conf                                                    # before the thin share is taken off
    conf = np.where((good | (status == DISAGREE)) & thin, conf * s.thin_share, conf)
    status[good & ~thin] = TRUSTED
    status[good & thin] = THIN
    reason[good & ~thin] = "ok"
    reason[good & thin] = "thin"

    # rule 3: a correction that stands alone among the corrections around it is not believed.  The comparison is
    # between READINGS: this cell's against the median of what its measured neighbours read, counted at the
    # share this cell's own data supports (a thin cell with a wild reading is noise, and its small share deals
    # with that).  The neighbours' readings are taken as they are: weighing them by their own confidence would
    # make the best-measured cell of a region that is off everywhere look like a misfit.
    # A reading that two or more neighbours share is no outlier, however far it is from the rest: it is a
    # feature - a row, a column, a block - of the engine or of the tune.  That allowance is not made for a shared
    # LEAN reading at closed throttle, which is exactly what air at the sensors looks like.
    applied = np.where(visited, np.nan_to_num(measured) * conf, 0.0)
    reading = np.where(visited, np.nan_to_num(measured), 0.0)
    closed = closed_share(st)
    # Where no log can say whether the throttle was closed in a cell (a log without usable flags and without a
    # grip channel), only a load that a closed throttle cannot reach counts as running under power: POWER_LOAD_KPA
    # and up (on a TPS load axis the same number is percent of throttle, and as clearly power).  Below it the cell
    # may have been idling or coasting.  A stand-in taken from whichever cells happened to be visited called a
    # fast coast-down "power" in one set of logs and a full-throttle row "closed" in another.
    load_grid = np.repeat(np.asarray(load_bins, dtype=np.float64)[:, None], shape[1], axis=1)
    under_power = np.where(np.isfinite(closed), closed < CLOSED_SHARE, load_grid >= POWER_LOAD_KPA)
    misfit = np.full(shape, np.nan)
    # Who shares a reading is settled once, among all the believable cells: a cell with two or more neighbours
    # that read like it, or one attached to such a cell (the end of a row).  It must not be recounted as cells
    # are flagged, or flagging the end of a row would take the support from the next cell and unzip the row.
    measured_ok = (status == TRUSTED) | (status == THIN)
    with np.errstate(invalid="ignore"):
        alike = np.abs(surface.neighbours(reading, measured_ok) - reading) * 100.0 <= s.shape_limit_pct
    strong = measured_ok & (alike.sum(axis=0) >= 2)
    # a cell is judged when it has three believable neighbours to be judged against; that too is settled once,
    # or a corner cell would drop out of the test as soon as one of its three neighbours is flagged
    judged = measured_ok & (np.isfinite(surface.neighbours(reading, measured_ok)).sum(axis=0) >= 3)
    supported = strong | (alike & (surface.neighbours(strong.astype(np.float64), measured_ok) > 0.5)).any(axis=0)
    for _ in range(shape[0] * shape[1]):
        known = (status == TRUSTED) | (status == THIN)
        nb = surface.neighbour_median(reading, known, min_neighbours=1)
        apart = np.where(np.isfinite(nb), reading - nb, 0.0) * 100.0
        shared = supported & ((apart < 0) | under_power)
        dev = np.where(known & judged & np.isfinite(nb) & ~shared, np.abs(apart) * conf_full, 0.0)
        worst = np.unravel_index(int(np.argmax(dev)), shape)
        if dev[worst] <= s.shape_limit_pct:
            break
        status[worst] = SHAPE
        reason[worst] = "shape_low_flow" if supported[worst] else "shape"
        misfit[worst] = np.expm1(st.lnk_med[worst] - nb[worst]) * 100.0      # as read, not held to the limit
    known = (status == TRUSTED) | (status == THIN)

    # measured corrections, optionally carried into the unmeasured cells around them
    corr = np.where(known, applied, 0.0)
    if s.blend_reach > 0:
        spread = surface.spread_corrections(corr, np.where(known, conf, 0.0), rpm_bins, load_bins, s.blend_reach)
        # A cell that was not measured takes a SHARE of the corrections next to it: never more than was measured
        # there, never the other way, and never further than the largest change allowed.
        low, high = surface.window_extremes(corr, int(np.ceil(s.blend_reach)) + 1)
        spread = np.clip(np.clip(spread, np.minimum(low, 0.0), np.maximum(high, 0.0)), -limit_down, limit)
        corr = np.where(status == UNVISITED, spread, corr)
    measured_ve = old * np.exp(corr)

    # what happens to each flagged cell: fill, mirror or hold; overrides have the last word
    # (a choice for a cell this table does not have - a session saved with a larger table - is no choice)
    ov = {(r, c): v for (cy, r, c), v in (overrides or {}).items()
          if cy == cyl and 0 <= r < shape[0] and 0 <= c < shape[1]}
    flagged = np.isin(status, FLAGGED)
    # A cell is filled only when it has usable readings of its own: they are what bounds the fill.  A cell
    # flagged for far-lean time with next to no usable data keeps the tune's value (a misfire is no reason to
    # take fuel out of a cell nobody measured).
    fill_mask = np.isin(status, (NOISY, SHAPE)) & bool(s.fill_flagged) & visited
    mirror_mask = (status == DISAGREE) & bool(s.disagree_mirror) & np.isfinite(mirror)
    forced = np.zeros(shape, dtype=bool)
    kept = np.zeros(shape, dtype=bool)
    user_fill = np.zeros(shape, dtype=bool)
    for (r, c), (mode, _scale) in ov.items():
        if mode == FILL:
            fill_mask[r, c], user_fill[r, c], mirror_mask[r, c] = True, True, False
        elif mode == MIRROR and np.isfinite(mirror[r, c]):
            mirror_mask[r, c], fill_mask[r, c] = True, False
        elif mode == USE_MEASURED and np.isfinite(measured[r, c]):
            fill_mask[r, c], mirror_mask[r, c], forced[r, c] = False, False, True
        elif mode == KEEP:
            fill_mask[r, c], mirror_mask[r, c], kept[r, c] = False, False, True
    base = measured_ve.copy()
    base[forced] = old[forced] * np.exp(measured[forced])
    base[kept] = old[kept]

    # the fill: flagged cells take the value of the smooth surface through the cells that are believed
    anchor = np.where(status == TRUSTED, 1.0, np.where(status == THIN, 0.5, s.unvisited_anchor_weight))
    anchor = np.where(forced | kept, 1.0, anchor)
    anchor = np.where(dead, 0.0, anchor)
    offered = (flagged | fill_mask) & ~forced & ~kept
    surface_fill = surface.fill_cells(base, offered, anchor, rpm_bins, load_bins, s.fill_tension)
    # Between trusted cells the surface interpolates, and the tune's own value there is not needed.  With trusted
    # cells on one side only it would extrapolate, so there the tune's shape is kept and the cell just takes the
    # correction its nearest trusted neighbours got, fading with distance.  A fill asked for by hand is this
    # same value, without the limits the cell's own readings put on it.
    believed = (known | forced) & ~offered
    inside = surface.enclosed(offered, believed)
    believed_corr = np.where(believed, np.log(np.maximum(base, 1e-3) / old_safe), 0.0)
    carried = old * np.exp(surface.spread_corrections(believed_corr, np.where(believed, np.maximum(conf, 0.3), 0.0),
                                                      rpm_bins, load_bins, s.fill_reach))
    # A noisy cell's readings are not believed, so what moves it is what the cells around it were found to need.
    # The surface interpolates their VALUES, and over a dip or a bump of the tune it would move the cell by the
    # tune's own unevenness, which nobody measured.  So a noisy cell between believed cells takes no more than
    # the largest correction those cells got and no less than the smallest (of the cells in its row and column
    # that enclose it); inside that span the surface places it.  A cell that does not fit its neighbours keeps
    # the plain surface: its own steady readings are the second witness there, and they bound it.
    span_low, span_high = surface.enclosing_span(np.where(believed, believed_corr, np.nan), believed)
    noisy_inside = inside & (status == NOISY)
    held_surface = np.clip(surface_fill, old_safe * np.exp(np.where(noisy_inside, span_low, -np.inf)),
                           old_safe * np.exp(np.where(noisy_inside, span_high, np.inf)))
    filled_all = np.where(inside, held_surface, carried)
    # what is published as "the fill" of a cell is what a fill can give it: no fill, the analyzer's own or one
    # asked for by hand, moves a cell further than the largest change allowed in one go
    filled_all = np.clip(filled_all, old_safe * np.exp(-limit_down), old_safe * np.exp(limit))
    filled_ve = np.where(offered, filled_all, np.nan)

    # The readings of a flagged cell are not believed, so they never push its value anywhere: they only hold the
    # neighbours' fill back.  The cell moves where the fill and its own readings point the same way, by the
    # smaller of the two.  LESS fuel only as far as the median asks, at the share its data supports: readings
    # that are all lean cannot be used to take fuel out, and readings that straddle the target leave the cell
    # where it is.  MORE fuel only as far as the side of the readings asks that the cell's noise allows:
    # - where contamination may be at work, the RICH EDGE (a noisy cell reads lean when air or unburned charge
    #   reaches the sensor, never rich, so its richest readings are the most fuel it can need);
    # - where nothing points to it - the readings scatter evenly about their median (no long lean tail, no lean
    #   bursts) and the engine was under power, with exhaust filling the pipe - the scatter is the engine's or the
    #   sensor's own and the MEDIAN, at the share its data supports, is the best estimate.  Held to its rich edge
    #   such a cell would stay lean below its neighbours however often it is logged: the rich edge of even scatter
    #   lies 0.84 sigma below the median (5 to 13 % at full load in the late check's simulations).
    median_share = np.where(visited, np.nan_to_num(measured) * conf, 0.0)
    edge = np.clip(np.nan_to_num(st.lnk_q20), -limit_down, limit)
    rich_edge = np.where(visited, np.minimum(edge, median_share), 0.0)
    lean_tailed = (np.isfinite(st.skew) & (st.skew > s.skew_limit)) | bursts
    even = visited & (status == NOISY) & ((reason == "ripple") | (reason == "passes_disagree")) & ~lean_tailed & under_power
    gain_cap = np.where(even, median_share, rich_edge)
    upper = old * np.exp(np.maximum(gain_cap, 0.0))
    lower = old * np.exp(np.minimum(median_share, 0.0))
    gain_by_median = visited & (status == NOISY) & (even | (median_share <= edge))
    # A swing with the engine cycle, lean bursts and far-lean time are contamination, and contamination reads
    # lean: such a cell may lose fuel on its neighbours' word, but it is never given more than the tune has.
    # The same holds for a noisy cell that the cylinder comparison marks as the suspect: being unsteady as well
    # is no reason to believe a reading that the other cylinder contradicts.
    reads_lean = (status == NOISY) & ((reason == "cycle_swing") | (reason == "lean_out") | (reason == "lean_spikes"))
    also_suspect = (status == NOISY) & suspect if suspect is not None else np.zeros(shape, dtype=bool)
    no_more = (reads_lean | also_suspect) & ~user_fill & bool(s.fill_within_readings)
    upper = np.where(no_more, old, upper)
    # A cell whose steady readings do not fit its neighbours has two witnesses, its own sensor and the surface
    # around it.  The fill may take it as far as its own readings ask and never the other way: where the two
    # point in opposite directions the cell stays where it is.
    own = old * np.exp(applied)
    apart = status == SHAPE
    lower = np.where(apart, np.minimum(old, own), lower)
    upper = np.where(apart, np.maximum(old, own), upper)
    bounded = fill_mask & np.isin(status, (NOISY, SHAPE)) & visited & ~user_fill & bool(s.fill_within_readings)
    fill_value = np.where(bounded, np.clip(filled_all, lower, upper), filled_all)
    fill_value = np.where(no_more, np.minimum(fill_value, old), fill_value)

    new = base.copy()
    held = flagged & ~forced
    new[held] = old[held]
    # A cell flagged by the cylinder comparison keeps the tune's value, with one exception: where its own
    # readings ask for less fuel.  A fooled sensor errs lean, so the mixture is at least as rich as it reads,
    # and taking that much fuel out is safe whichever of the two sensors is right.
    own_rich = (status == DISAGREE) & ~forced & ~kept & ~fill_mask & ~mirror_mask
    new[own_rich] = (old * np.exp(np.minimum(np.where(visited, np.nan_to_num(measured) * conf, 0.0), 0.0)))[own_rich]
    new[fill_mask] = fill_value[fill_mask]
    new[mirror_mask] = mirror[mirror_mask]
    unscaled = np.round(new / table.step) * table.step         # before the user's share of the change is taken
    unscaled[dead] = old[dead]
    for (r, c), (_mode, scale) in ov.items():
        if 0.0 <= scale < 1.0:
            new[r, c] = old[r, c] + scale * (new[r, c] - old[r, c])
    new = np.round(new / table.step) * table.step
    new[dead] = old[dead]

    edge = st.lnk_q20 + 0.8416 * clean / 100.0
    shape_pct = surface.shape_residual(new, rpm_bins, load_bins, limit_pct=s.shape_limit_pct)
    return CylinderResult(cyl=cyl, stats=st, status=status, reason=reason,
                          measured_pct=np.expm1(np.where(visited, st.lnk_med, np.nan)) * 100.0,
                          rich_edge_pct=np.where(visited, np.expm1(edge) * 100.0, np.nan),
                          confidence=conf, old=old.copy(), measured_ve=measured_ve, filled_ve=filled_ve,
                          fill_inside=(inside & offered),
                          fill_lower=np.where(visited, lower, np.nan), fill_upper=np.where(visited, upper, np.nan),
                          mirror_ve=np.asarray(mirror, dtype=np.float64).copy(),
                          split_pct=np.asarray(split, dtype=np.float64).copy(), new=new,
                          filled=(fill_mask | mirror_mask), shape_pct=shape_pct, ripple_limit_pct=ripple_limit,
                          clean_ripple_pct=clean, samples_seconds=samples_seconds, limited=limited,
                          baseline_pct=(cross.baseline_pct if cross is not None else float("nan")), misfit_pct=misfit,
                          also_suspect=also_suspect, unscaled=unscaled, gain_by_median=gain_by_median,
                          even_scatter=even,
                          span_low_pct=np.where(noisy_inside, np.expm1(np.where(noisy_inside, span_low, 0.0)) * 100.0, np.nan),
                          span_high_pct=np.where(noisy_inside, np.expm1(np.where(noisy_inside, span_high, 0.0)) * 100.0, np.nan))


def _own_overrides(tune: Tune, cyl: int, overrides: Optional[Overrides]) -> Optional[Overrides]:
    """The user's choices that apply to a cylinder.  With one table for both cylinders the table is the rear's to
    set by hand; the front's view of it follows."""
    return None if (cyl == FRONT and tune.shared_table) else overrides


# why a cell of a table that fuels both cylinders follows the other cylinder (CylinderResult.follows_other):
# it needs more fuel, only it has data, the cell was set by hand, or its wideband read far lean there (a misfire?)
FOLLOWS_MORE, FOLLOWS_ONLY, FOLLOWS_HAND, FOLLOWS_HELD = 1, 2, 3, 4


def wideband_cells(cr: CylinderResult, s: Settings) -> Tuple[int, int]:
    """(cells the engine ran in, ... of which this cylinder's wideband gave usable readings)."""
    st = cr.stats
    ran = (st.seconds + st.lean_seconds + st.near_seconds) >= s.min_seconds
    return int(ran.sum()), int((ran & (st.seconds >= s.min_seconds)).sum())


def wideband_reads(cr: CylinderResult, s: Settings) -> bool:
    """Does this cylinder's wideband read a mixture at all?  It does when most of the cells the engine ran in have
    usable readings of it.  A dead input that reads free air has usable readings in next to none of them (stray
    values on the way through), a cylinder that misfires in a few cells in nearly all of them."""
    ran, usable = wideband_cells(cr, s)
    return ran > 0 and usable >= 0.5 * ran


def one_table_for_both(res: "Result", overrides: Optional[Overrides] = None) -> None:
    """Where one VE table fuels both cylinders, make the two results one table.

    Each cylinder's readings were judged against that table on their own.  Where both have something to say
    about a cell, the table follows the cylinder that needs MORE fuel: the other one ends up rich there, which
    is the safe side, and no cylinder is leaned on the other one's word.  Where only one of them has any data
    in a cell there is one witness, and the table follows it either way, as it does when a bike has one
    wideband.  A cell the user set by hand stays as it was set."""
    if not res.tune.shared_table or REAR not in res.cylinders or FRONT not in res.cylinders:
        return
    rear, front = res.cylinders[REAR], res.cylinders[FRONT]
    shape = rear.new.shape
    # A cell is "set by hand" where a choice of the user's was really applied.  A stored choice that has nothing
    # to work with (asked for the readings of a cell that has none) was not applied, and must not shut the
    # front cylinder out of the cell.  A share alone (the slider) is no choice of a value: it scales the change
    # of the shared table, whichever cylinder that change comes from.
    by_hand = np.zeros(shape, dtype=bool)
    share = np.ones(shape)
    for (cyl, r, c), (mode, scale) in (overrides or {}).items():
        if cyl != REAR or not (0 <= r < shape[0] and 0 <= c < shape[1]):
            continue
        if mode != AUTO and mode_available(rear, r, c, mode):
            by_hand[r, c] = True
        elif 0.0 <= scale < 1.0:
            share[r, c] = scale
    # Which cylinder has something to say about a cell: the one with usable readings of its own there, flagged
    # or not (a flagged cell's value is the tune's or less, and that is a say).  A cell a sensor never read has
    # none, and neither has a cylinder whose wideband reads nothing anywhere: a bike with one wideband, whose
    # other input reads free air, is corrected from the sensor it has.  A cell in which a WORKING wideband read
    # far lean most of the time has too little usable data to count, but it may be a misfire: there the cylinder
    # keeps its say - the tune's value, below which the table is not taken on the other cylinder's word.
    s = res.settings

    def held(cr: CylinderResult) -> np.ndarray:
        return ((cr.status == NOISY) & (cr.reason == "lean_out") & ~np.isfinite(cr.measured_pct)
                & wideband_reads(cr, s))

    rear_held, front_held = held(rear), held(front)
    rear_says = np.isfinite(rear.measured_pct) | rear_held
    front_says = np.isfinite(front.measured_pct) | front_held
    rear_full = np.where(by_hand, rear.new, rear.unscaled)
    more = front_says & rear_says & (front.new > rear_full + 0.05)
    only = front_says & ~rear_says & (np.abs(front.new - rear_full) >= 0.05)
    take_front = ~by_hand & (more | only)
    shared = np.where(take_front, front.new, rear_full)
    # the share the user set for a cell applies to the change of the shared table
    step = res.tune.ve[REAR].step
    scaled = np.round((rear.old + share * (shared - rear.old)) / step) * step
    shared = np.where(~by_hand & (share < 1.0), scaled, shared)
    rear.own_new, front.own_new = rear.new.copy(), front.new.copy()
    rear.follows_other = np.where(take_front, np.where(more & front_held, FOLLOWS_HELD,
                                                       np.where(more, FOLLOWS_MORE, FOLLOWS_ONLY)), 0)
    differs = np.abs(shared - front.new) >= 0.05
    front.follows_other = np.where(differs, np.where(by_hand | (share < 1.0), FOLLOWS_HAND,
                                                     np.where(rear_held, FOLLOWS_HELD,
                                                              np.where(front_says, FOLLOWS_MORE, FOLLOWS_ONLY))), 0)
    rear.new = shared
    front.new = shared.copy()


def analyze_traces(tune: Tune, traces: Sequence[LogTrace], s: Settings, overrides: Optional[Overrides] = None,
                   until: Optional[Tuple[int, float]] = None) -> Result:
    """Statistics, decisions and fills from traces that were already built (fast: used for replay and overrides)."""
    res = Result(tune=tune, settings=s, traces=list(traces), cylinders={})
    samples = {cyl: pool_samples(traces, cyl, until) for cyl in tune.cylinders}
    stats = {cyl: cell_stats(samples[cyl], tune.shape) for cyl in tune.cylinders}
    cross = cross_check(tune, stats, s) if s.cross_check else None
    res.cross = cross
    for cyl in tune.cylinders:
        res.cylinders[cyl] = decide(tune, cyl, stats[cyl], s, _own_overrides(tune, cyl, overrides), samples[cyl].seconds, cross)
        res.cylinders[cyl].samples = samples[cyl]
    one_table_for_both(res, overrides)
    return res


def redecide(res: Result, overrides: Optional[Overrides] = None, s: Optional[Settings] = None) -> Result:
    """The same statistics decided again, e.g. after an override or a change of a decision setting."""
    s = s or res.settings
    out = Result(tune=res.tune, settings=s, traces=res.traces, cylinders={}, notes=list(res.notes))
    stats = {cyl: cr.stats for cyl, cr in res.cylinders.items()}
    cross = cross_check(res.tune, stats, s) if s.cross_check else None
    out.cross = cross
    for cyl, cr in res.cylinders.items():
        out.cylinders[cyl] = decide(res.tune, cyl, cr.stats, s, _own_overrides(res.tune, cyl, overrides), cr.samples_seconds, cross)
        out.cylinders[cyl].samples = cr.samples
    one_table_for_both(out, overrides)
    return out


def collect_notes(tune: Tune, traces: Sequence[LogTrace]) -> List[str]:
    """What a reader of the result should know about the files: most important first, the same note once."""
    notes = list(tune.warnings)
    for tr in traces:
        off = {cyl: frac for cyl, frac in tr.tune_match.items() if frac < 0.85}
        if tune.shared_table and REAR in off:
            off.pop(FRONT, None)                # one table and one logged VE: said once
        if off:
            # one line per log: the same thing said for the rear and again for the front crowds out other notes
            which = " and ".join(f"{frac * 100:.0f} % of the logged {CYL_NAME[cyl].lower()}" for cyl, frac in off.items())
            notes.append(f"{tr.log.name}: only {which} VE values match this tune's table{'s' if len(off) > 1 else ''} "
                         "- the ECU ran a different table (corrections are referred to the tune loaded here)")
    for tr in traces:
        cool, hot = tr.facts.get("cool_share", 0.0), tr.facts.get("clt_hot", float("nan"))
        if cool > 0.25 and np.isfinite(hot):
            notes.append(f"{tr.log.name}: the engine was still warming up ({cool * 100:.0f} % of the usable data was "
                         f"taken more than 10 C below the {hot:.0f} C it reached); idle corrections change with temperature")
    # Without the engine phase the swing of the reading within the cycle cannot be measured.  Said for every log
    # it is true of (one good log in a set must not hide it for the others), and with the real reason: a log
    # whose phase channel is there but never marked as known is not a log without the channel.
    blind = [tr for tr in traces if tr.theta is None]
    if blind:
        swing = ("the swing of the reading within the engine cycle, which is how reversion is recognised, cannot be "
                 "measured")
        absent = [tr.log.name for tr in blind if not tr.channels.has("engine_phase")]
        unknown = [tr.log.name for tr in blind if tr.channels.has("engine_phase")]
        if len(absent) == len(traces):
            notes.append(f"no engine-phase channel in these logs: {swing}")
        else:
            if absent:
                notes.append(f"{', '.join(absent)}: no engine-phase channel, so {swing} there")
            if unknown:
                notes.append(f"{', '.join(unknown)}: the ECU never knew the engine phase, so {swing} there")
    baro = [tr.facts["baro_mult"] for tr in traces if np.isfinite(tr.facts.get("baro_mult", float("nan")))]
    if baro and max(abs(b - 1.0) for b in baro) > 0.01:
        span = f"x{min(baro):.2f}" if max(baro) - min(baro) < 0.005 else f"x{min(baro):.2f} to x{max(baro):.2f}"
        notes.append(f"the tune's barometric correction was {span} in these logs: the corrected VE is right for this "
                     "barometer together with that table")
    seen: Dict[str, List[str]] = {}
    for tr in traces:
        for n in tr.notes + tr.log.warnings:
            seen.setdefault(n, []).append(tr.log.name)
    for text, names in seen.items():
        who = "every log" if len(traces) > 1 and len(names) == len(traces) else ", ".join(names)
        notes.append(f"{who}: {text}")
    return notes


def result_notes(res: Result) -> List[str]:
    """What the analysis itself found that a reader should know (as against what the files are like)."""
    notes: List[str] = []
    cross = res.cross
    both_seen = len(res.cylinders) >= 2 and all(cr.samples_seconds > 0 for cr in res.cylinders.values())
    if res.tune.shared_table and len(res.cylinders) >= 2 and not both_seen:
        blind = [CYL_NAME[cyl].lower() for cyl, cr in res.cylinders.items() if not cr.samples_seconds > 0]
        if len(blind) == 1:
            notes.append(f"one VE table fuels both cylinders, and the {blind[0]} cylinder has no usable wideband "
                         "data in these logs: the table is corrected from the other cylinder's readings alone")
    elif res.tune.shared_table and both_seen:
        # A wideband that reads no mixture - a dead input reading free air, with a few stray in-range readings on
        # the way through - has no say where it read far lean, and the table follows the other cylinder there.
        # Without this note nothing would say why the table was corrected from one sensor.
        for cyl, cr in res.cylinders.items():
            if not wideband_reads(cr, res.settings):
                ran, usable = wideband_cells(cr, res.settings)
                other = CYL_NAME[FRONT if cyl == REAR else REAR].lower()
                notes.append(f"one VE table fuels both cylinders, and the {CYL_NAME[cyl].lower()} cylinder's wideband "
                             f"gave usable readings in only {usable} of the {ran} cells the engine ran in (a dead input "
                             f"reading free air?): the table is corrected from the {other} cylinder's readings in the "
                             "others")
        # One table cannot be right for both where they do not ask for the same.  The tuner has to know how far
        # apart they are, because the cylinder that needs less runs rich by that much whatever the table holds.
        rear, front = res.cylinders[REAR], res.cylinders[FRONT]
        with np.errstate(invalid="ignore"):
            gap = np.abs((100.0 + front.measured_pct) / (100.0 + rear.measured_pct) - 1.0) * 100.0
        # only where both are believed: a reading that was flagged (air at a sensor, a misfire) is no fuel demand
        believed = np.isin(rear.status, (TRUSTED, THIN)) & np.isin(front.status, (TRUSTED, THIN))
        gap = np.where(believed, gap, np.nan)
        apart = np.isfinite(gap) & (gap > 3.0)
        if apart.any():
            n = int(apart.sum())
            notes.append(f"one VE table fuels both cylinders, and in {n} cell{'s' if n != 1 else ''} their readings ask "
                         f"for fuel more than 3 % apart (up to {float(np.nanmax(gap)):.0f} %). The table follows the "
                         "cylinder that needs more, so the other one runs rich by that difference there; separate "
                         "tables would let each have its own")
    if cross is not None and both_seen:
        if cross.reference_cells < 4:
            # said however few cells the two have in common: a short idle log is where it matters most
            few = "no such cell has" if cross.reference_cells == 0 else f"only {cross.reference_cells} such cell(s) have"
            notes.append("the two cylinders were not compared: their normal relation is taken from running under "
                         f"power, and {few} data from both (ride some steady cruise)")
        elif np.isfinite(cross.baseline_pct) and abs(cross.baseline_pct) > 15.0:
            way = "less" if cross.baseline_pct < 0 else "more"
            notes.append(f"under power the front cylinder's readings imply {abs(cross.baseline_pct):.0f} % {way} air than "
                         "the rear's, more than two cylinders usually differ: one wideband may be reading off everywhere "
                         "(an exhaust leak ahead of it, or its calibration)")
    # A log that is noisy throughout is judged against its own quietest cells, which raises the noise limit above
    # the one that is set.  The reader of the result has to know: lowering the setting would change nothing.
    raised = {cyl: cr for cyl, cr in res.cylinders.items() if cr.ripple_limit_pct > res.settings.ripple_limit_pct + 0.05}
    if raised:
        who = " and ".join(f"{cr.ripple_limit_pct:.1f} % for the {CYL_NAME[cyl].lower()} cylinder" for cyl, cr in raised.items())
        quiet = max(cr.clean_ripple_pct for cr in raised.values())
        notes.append(f"the readings are noisy all through these logs (even the quietest cells jump by {quiet:.1f} % "
                     f"within a second), so the noise limit in use is {who} instead of the "
                     f"{res.settings.ripple_limit_pct:g} % that is set")
    return notes


def unique_logs(logs: Sequence[LogFile]) -> Tuple[List[LogFile], List[str]]:
    """The logs with repeats of the same recording removed, and a note for each one left out.

    A copy under another name is the same recording, and so is a copy that was taken while the logger was
    still writing: it holds the beginning of the full recording.  Counting a ride twice would double its
    seconds and its passes, and cells would pass the least-data rules on data that is not there."""
    kept: List[LogFile] = []
    notes: List[str] = []

    def names(a: LogFile, b: LogFile) -> Tuple[str, str]:
        """The two files' names, with their folders when the names alone do not tell them apart."""
        if a.name != b.name:
            return a.name, b.name
        folders = [os.path.basename(os.path.dirname(os.path.abspath(x.path))) for x in (a, b)]
        if folders[0] != folders[1]:
            return tuple(os.path.join(folder, x.name) for folder, x in zip(folders, (a, b)))
        return tuple(os.path.abspath(x.path) for x in (a, b))

    for log in logs:
        gone = False
        for i, have in enumerate(kept):
            how = same_recording(log, have)
            if how is None:
                continue
            new_name, old_name = names(log, have)
            if how == "same":
                notes.append(f"{new_name} holds the same recording as {old_name} and is counted once")
            elif how == "first_in_second":
                notes.append(f"{new_name} holds the first {log.n} records of {old_name} (a copy taken while it was "
                             "still being recorded) and is left out")
            else:
                notes.append(f"{old_name} holds the first {have.n} records of {new_name} (a copy taken while it was "
                             "still being recorded) and is left out")
                kept[i] = log
            gone = True
            break
        if not gone:
            kept.append(log)
    # Two different recordings of the same riding (a laptop log and the SD-card log of the same minutes): the
    # seconds both hold are taken from the one that logs more records a second and left out of the other.
    # The choice between two logs is the same for every pair they are in (their logging rate, then their place
    # in the list), so a second that three logs hold always stays in one of them.
    for log in kept:
        log.elsewhere = None
    rate = [records_per_second(log) for log in kept]
    for i, first in enumerate(kept):
        for j in range(i + 1, len(kept)):
            second = kept[j]
            shared = same_ride(first, second)
            if shared is None:
                continue
            in_first, in_second, seconds = shared
            if rate[i] >= rate[j]:
                more, less, mask = first, second, in_second
            else:
                more, less, mask = second, first, in_first
            less.elsewhere = mask if less.elsewhere is None else (less.elsewhere | mask)
            less_name, more_name = names(less, more)
            notes.append(f"{less_name} and {more_name} recorded the same {seconds} s of riding (the same seconds "
                         "after the same power-on of the ECU): they are taken "
                         f"from {more_name}, which logs more records a second, and left out of {less_name}")
    return kept, notes


def analyze(tune: Tune, logs: Sequence[LogFile], s: Optional[Settings] = None,
            overrides: Optional[Overrides] = None) -> Result:
    """The whole thing: build the evidence of every log, then analyse."""
    s = s or Settings()
    logs, repeats = unique_logs(logs)
    traces = [build_trace(log, tune, s) for log in logs]
    res = analyze_traces(tune, traces, s, overrides)
    # what the analysis found, then which files were left out, then what the files are like
    res.notes = result_notes(res) + repeats + collect_notes(tune, traces)
    return res
