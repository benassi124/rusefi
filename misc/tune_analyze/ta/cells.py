"""Per-cell statistics: what the usable samples say about every node of a VE table.

A sample at a fractional table position supports the four nodes around it with the same bilinear weights the
ECU uses to read the table, times the seconds the sample stands for.  Everything is therefore measured in
*seconds of data*, which makes a 15 Hz log and a 100 Hz log of the same ride agree.

The statistics are order-independent (weighted quantiles), so analysing a whole log, a growing prefix of it
(live replay) or several logs together all go through the same code.
"""
from __future__ import annotations

from dataclasses import dataclass, field
from typing import Dict, List, Optional, Sequence, Tuple

import numpy as np

from .evidence import GATE_LEAN, GATE_NEAR_LEAN, GATE_OK, LogTrace

MAD_TO_SIGMA = 1.4826
GATE_STOPPED = 1                # evidence.GATES: the engine is not running
_MIN_NODE_WEIGHT = 0.04         # a sample this far from a node says nothing about it
_VISIT_GAP_S = 1.5              # leaving a node for longer than this starts a new visit
_CORE_REACH = 0.5 - 1e-6        # "at the node": nearer to it than to any other node, on both axes
_MIN_VISIT_S = 0.15
_TAIL_MIN = 0.04                # a reading at least this far (4 %) from the cell's median counts as a burst
_MIN_FOLD_S = 0.5               # seconds of readings needed before a cycle swing is estimated
_MIN_FOLD_N = 12                # ... and this many readings
_FOLD_INDEPENDENT_S = 0.03      # readings closer than this are one reading (sensor response, 10 ms refresh)
_FOLD_COVERAGE = 0.08           # least spread of the readings over the cycle (0.5 = evenly spread)


@dataclass
class Samples:
    """The usable samples of one cylinder, pooled over logs."""

    t: np.ndarray           # seconds, with a large offset per log so visits never span two logs
    lnk: np.ndarray
    resid: np.ndarray
    w: np.ndarray           # seconds
    rf: np.ndarray
    cf: np.ndarray
    vvt: np.ndarray         # 1 on, 0 off, -1 unknown
    log_id: np.ndarray
    # samples that were fit to use except that the wideband read far lean (misfire or air at the sensor)
    lean_rf: np.ndarray = field(default_factory=lambda: np.zeros(0))
    lean_cf: np.ndarray = field(default_factory=lambda: np.zeros(0))
    lean_w: np.ndarray = field(default_factory=lambda: np.zeros(0))
    # ... and the samples next to such a reading, which are left out as well but are not far-lean time
    near_rf: np.ndarray = field(default_factory=lambda: np.zeros(0))
    near_cf: np.ndarray = field(default_factory=lambda: np.zeros(0))
    near_w: np.ndarray = field(default_factory=lambda: np.zeros(0))
    coast: np.ndarray = field(default_factory=lambda: np.zeros(0, np.int8))    # 1 coasting, 0 not, -1 unknown
    idle: np.ndarray = field(default_factory=lambda: np.zeros(0, np.int8))     # 1 idling, 0 not, -1 unknown
    # readings for the cycle fold: each as logged, with its own place in the 720 degree cycle
    fold_rf: np.ndarray = field(default_factory=lambda: np.zeros(0))
    fold_cf: np.ndarray = field(default_factory=lambda: np.zeros(0))
    fold_w: np.ndarray = field(default_factory=lambda: np.zeros(0))
    fold_theta: np.ndarray = field(default_factory=lambda: np.zeros(0))        # radians, 2 pi = 720 degrees
    fold_res: np.ndarray = field(default_factory=lambda: np.zeros(0))          # ln lambda minus its local mean
    fold_group: np.ndarray = field(default_factory=lambda: np.zeros(0, np.int64))
    # where the engine was at EVERY record, usable or not (same time base as ``t``): tells a second pass through
    # a node from one stay with a stretch of unusable data in it
    all_t: np.ndarray = field(default_factory=lambda: np.zeros(0))
    all_rf: np.ndarray = field(default_factory=lambda: np.zeros(0))
    all_cf: np.ndarray = field(default_factory=lambda: np.zeros(0))
    all_run: np.ndarray = field(default_factory=lambda: np.zeros(0, bool))     # the engine was running

    @property
    def n(self) -> int:
        return int(self.lnk.size)

    @property
    def seconds(self) -> float:
        return float(self.w.sum())


def pool_samples(traces: Sequence[LogTrace], cyl: int, until: Optional[Tuple[int, float]] = None) -> Samples:
    """Usable samples of ``cyl`` from all traces.  ``until`` = (trace index, time): replay cut-off, i.e. every
    earlier trace in full and the given trace up to that time."""
    parts: Dict[str, List[np.ndarray]] = {k: [] for k in ("t", "lnk", "resid", "w", "rf", "cf", "vvt", "log_id", "coast", "idle")}
    lean: Dict[str, List[np.ndarray]] = {k: [] for k in ("lean_rf", "lean_cf", "lean_w", "near_rf", "near_cf", "near_w")}
    fold: Dict[str, List[np.ndarray]] = {k: [] for k in ("fold_rf", "fold_cf", "fold_w", "fold_theta", "fold_res", "fold_group")}
    path: Dict[str, List[np.ndarray]] = {k: [] for k in ("all_t", "all_rf", "all_cf", "all_run")}
    for i, tr in enumerate(traces):
        if cyl not in tr.gate:
            continue
        if until is None or i <= until[0]:
            seen = np.ones(tr.t.size, dtype=bool) if until is None or i < until[0] else tr.t <= until[1]
            path["all_t"].append(tr.t[seen] + i * 1.0e7)
            path["all_rf"].append(tr.rf[seen])
            path["all_cf"].append(tr.cf[seen])
            path["all_run"].append(tr.gate[cyl][seen] != GATE_STOPPED)
        ok = tr.gate[cyl] == GATE_OK
        spike = tr.gate[cyl] == GATE_LEAN
        beside = tr.gate[cyl] == GATE_NEAR_LEAN
        folded = np.isfinite(tr.fold[cyl]) if cyl in tr.fold and tr.theta is not None else None
        elsewhere = getattr(tr.log, "elsewhere", None)
        if elsewhere is not None:
            # this stretch of the ride is in another log as well, and is counted there
            ok, spike, beside = ok & ~elsewhere, spike & ~elsewhere, beside & ~elsewhere
            if folded is not None:
                folded = folded & ~elsewhere
        if until is not None:
            if i > until[0]:
                continue
            if i == until[0]:
                ok = ok & (tr.t <= until[1])
                spike = spike & (tr.t <= until[1])
                beside = beside & (tr.t <= until[1])
                if folded is not None:
                    folded = folded & (tr.t <= until[1])
        if spike.any():
            lean["lean_rf"].append(tr.rf[spike])
            lean["lean_cf"].append(tr.cf[spike])
            lean["lean_w"].append(tr.dt[spike])
        if beside.any():
            lean["near_rf"].append(tr.rf[beside])
            lean["near_cf"].append(tr.cf[beside])
            lean["near_w"].append(tr.dt[beside])
        if folded is not None and folded.any():
            fold["fold_rf"].append(tr.rf[folded])
            fold["fold_cf"].append(tr.cf[folded])
            fold["fold_w"].append(tr.dt[folded])
            fold["fold_theta"].append(tr.theta[folded])
            fold["fold_res"].append(tr.fold[cyl][folded])
            group = tr.fold_group[folded] if tr.fold_group is not None else np.zeros(int(folded.sum()), np.int64)
            fold["fold_group"].append(i * 1_000_000 + group)
        idx = np.flatnonzero(ok)
        if idx.size == 0:
            continue
        parts["t"].append(tr.t[idx] + i * 1.0e7)
        parts["lnk"].append(tr.lnk[cyl][idx])
        parts["resid"].append(tr.resid[cyl][idx])
        parts["w"].append(tr.dt[idx])
        parts["rf"].append(tr.rf[idx])
        parts["cf"].append(tr.cf[idx])
        parts["vvt"].append(tr.vvt_on[idx].astype(np.int8) if tr.vvt_on is not None else np.full(idx.size, -1, np.int8))
        parts["log_id"].append(np.full(idx.size, i, np.int32))
        parts["coast"].append(tr.coast[idx].astype(np.int8) if tr.coast is not None else np.full(idx.size, -1, np.int8))
        parts["idle"].append(tr.idle[idx].astype(np.int8) if tr.idle is not None else np.full(idx.size, -1, np.int8))
    extra = {k: (np.concatenate(v) if v else np.zeros(0)) for k, v in lean.items()}
    extra.update({k: (np.concatenate(v) if v else np.zeros(0, np.int64 if k == "fold_group" else np.float64))
                  for k, v in fold.items()})
    extra.update({k: (np.concatenate(v) if v else np.zeros(0, bool if k == "all_run" else np.float64))
                  for k, v in path.items()})
    if not parts["t"]:
        e = np.zeros(0)
        return Samples(e, e, e, e, e, e, np.zeros(0, np.int8), np.zeros(0, np.int32), **extra)
    return Samples(**{k: np.concatenate(v) for k, v in parts.items()}, **extra)


def weighted_quantile(values: np.ndarray, weights: np.ndarray, q) -> np.ndarray:
    """Quantiles of ``values`` under ``weights`` (q in 0..1, scalar or sequence); NaN when there is no weight."""
    q = np.atleast_1d(np.asarray(q, dtype=np.float64))
    if values.size == 0 or weights.sum() <= 0:
        return np.full(q.shape, np.nan)
    order = np.argsort(values, kind="stable")
    v, w = values[order], weights[order]
    c = np.cumsum(w) - 0.5 * w
    c /= w.sum()
    return np.interp(q, c, v)


@dataclass
class CellStats:
    """Statistics per table node for one cylinder; every array has the table's shape."""

    seconds: np.ndarray         # seconds of usable data supporting the node
    lnk_med: np.ndarray         # weighted median of ln K
    lnk_q20: np.ndarray         # rich edge: 20th percentile of ln K
    spread: np.ndarray          # robust sigma of ln K (includes real variation of the error inside the cell)
    ripple: np.ndarray          # robust sigma of the short-term residual: "noisy / jumpy"
    skew: np.ndarray            # lean tail length / rich tail length of the residual
    visits: np.ndarray          # separate passes through the node
    visit_spread: np.ndarray    # robust sigma of the per-pass medians (NaN with fewer than two passes)
    logs: np.ndarray            # logs contributing
    vvt_delta: np.ndarray       # median ln K with VVT on minus off (NaN unless both were seen)
    lean_seconds: np.ndarray    # seconds of otherwise usable data in which the wideband read far lean
    near_seconds: np.ndarray    # seconds left out because they sit next to such a reading
    lean_tail: np.ndarray       # share of the usable readings that sit in a burst on the lean side (0..1)
    rich_tail: np.ndarray       # the same on the rich side
    cycle_amp: np.ndarray       # once-per-cycle swing of the reading, amplitude as a fraction (NaN = not known)
    cycle_ratio: np.ndarray     # that swing's power against what noise alone would show (NaN = not known)
    cycle_phase: np.ndarray     # where in the cycle the reading is leanest, radians (2 pi = 720 degrees)
    coast_share: np.ndarray     # share of the cell's usable data taken while coasting (NaN = not logged)
    idle_share: np.ndarray      # share of the cell's usable data taken while idling (NaN = not logged)
    # Seconds of usable data taken AT the node: with the engine nearer to it than to any other node.  ``seconds``
    # also counts data taken beside the node, up to a cell away, at its bilinear weight; a node can gather seconds
    # that way without the engine ever having been there.
    core_seconds: np.ndarray = field(default_factory=lambda: np.zeros((0, 0)))

    @property
    def shape(self) -> Tuple[int, int]:
        return self.seconds.shape

    @property
    def lean_share(self) -> np.ndarray:
        """Share of the time spent in a cell during which the sensor read far lean (0..1)."""
        total = self.seconds + self.lean_seconds + self.near_seconds
        return np.divide(self.lean_seconds, total, out=np.zeros(self.seconds.shape), where=total > 0)


def _bilinear(rf: np.ndarray, cf: np.ndarray, shape: Tuple[int, int]):
    """(node id, position index, weight) for the up-to-four nodes around each fractional table position."""
    nr, nc = shape
    r0 = np.clip(np.floor(rf).astype(np.int64), 0, max(nr - 2, 0))
    c0 = np.clip(np.floor(cf).astype(np.int64), 0, max(nc - 2, 0))
    fr = np.clip(rf - r0, 0.0, 1.0)
    fc = np.clip(cf - c0, 0.0, 1.0)
    r1 = np.minimum(r0 + 1, nr - 1)
    c1 = np.minimum(c0 + 1, nc - 1)
    node = np.concatenate([r0 * nc + c0, r1 * nc + c0, r0 * nc + c1, r1 * nc + c1])
    bw = np.concatenate([(1 - fr) * (1 - fc), fr * (1 - fc), (1 - fr) * fc, fr * fc])
    idx = np.tile(np.arange(rf.size), 4)
    keep = bw >= _MIN_NODE_WEIGHT
    return node[keep], idx[keep], bw[keep]


def _node_entries(s: Samples, shape: Tuple[int, int]):
    """Expand samples to (node id, sample index, weight) triples for the up-to-four nodes around each sample."""
    return _bilinear(s.rf, s.cf, shape)


def cycle_fit(theta: np.ndarray, res: np.ndarray, w: np.ndarray, group: np.ndarray) -> Tuple[float, float, float]:
    """The part of ``res`` that repeats with the engine cycle: (amplitude, power ratio, phase of the maximum).

    Cosines and sines of the cycle angle and of twice that angle are fitted by weighted least squares,
    separately for every group (a phase re-sync may turn the ECU's cycle count by 360 degrees) and the groups
    are combined by power.  The amplitude is that of the fitted swing (the two harmonics added in quadrature)
    with the share that noise alone would produce taken out; the ratio says how many times larger the measured
    power is than noise would give.  NaN when the readings do not cover the cycle or are too few."""
    power = ratio = wsum = cs = sn = 0.0
    for g in np.unique(group):
        m = group == g
        n = int(m.sum())
        if n < _MIN_FOLD_N:
            continue
        ww = w[m]
        total = float(ww.sum())
        if total <= 0:
            continue
        th, y = theta[m], res[m]
        one = np.ones(n)
        # Once per cycle, and once per revolution as well (a pipe that hears the other cylinder shows both).
        # The readings must be spread over the cycle for either: a slow log can meet the same crank angles
        # every time, and then the second harmonic, or all of it, cannot be told from a constant.
        n_ind = min(total ** 2 / float(np.sum(ww ** 2)), total / _FOLD_INDEPENDENT_S)
        mean = float(np.sum(ww * y) / total)
        everything = float(np.sum(ww * (y - mean) ** 2) / total)
        best = None             # the fullest fit the readings allow gives the amplitude
        evidence = 0.0          # ... and the clearer of the two fits says whether there is a swing at all
        for cols in ((np.cos(th), np.sin(th), np.cos(2 * th), np.sin(2 * th), one), (np.cos(th), np.sin(th), one)):
            x = np.column_stack(cols)
            mat = (x * ww[:, None]).T @ x / total
            k = x.shape[1] - 1
            cov = mat[:k, :k] - np.outer(mat[:k, k], mat[:k, k])
            if float(np.linalg.eigvalsh(cov)[0]) < _FOLD_COVERAGE:
                continue
            inv = np.linalg.inv(mat)
            beta = inv @ ((x * ww[:, None]).T @ y / total)
            spread = float(np.trace(inv[:k, :k])) / max(n_ind - (k + 1.0), 1.0)
            a2 = float(np.sum(beta[:k] ** 2))
            # the amplitude is cleared of what the scatter left after the fit would add to it; whether there
            # is a swing at all is judged against ALL the scatter, as shuffling the crank angles would
            left = float(np.sum(ww * (y - x @ beta) ** 2) / total)
            evidence = max(evidence, a2 / max(everything * spread, 1e-12))
            if best is None:
                best = (a2 - left * spread, float(beta[0]), float(beta[1]))
        if best is None:
            continue
        power += total * best[0]
        ratio += total * evidence
        cs += total * best[1]
        sn += total * best[2]
        wsum += total
    if wsum <= 0:
        return float("nan"), float("nan"), float("nan")
    return float(np.sqrt(max(power / wsum, 0.0))), ratio / wsum, float(np.arctan2(sn, cs) % (2.0 * np.pi))


def _left_between(s: Samples, t0: float, t1: float, row: int, col: int) -> bool:
    """Whether the engine left node (row, col) for longer than a visit gap between two of its usable samples.

    "Left" means out of reach of the node (more than a cell away on either axis), stopped, or not recorded.
    Without the engine's whole path (samples built by hand) every long gap counts as leaving."""
    if s.all_t.size == 0:
        return True
    a, b = int(np.searchsorted(s.all_t, t0, side="left")), int(np.searchsorted(s.all_t, t1, side="right"))
    if b - a < 2:
        return True
    away = 0.0
    # in pieces, so that the usual case (the engine went somewhere else) is settled by the first few seconds of
    # a gap that may be many minutes long
    for lo in range(a, b - 1, 4096):
        hi = min(lo + 4097, b)
        d_row, d_col = np.abs(s.all_rf[lo:hi] - row), np.abs(s.all_cf[lo:hi] - col)
        reach = (d_row < 1.0) & (d_col < 1.0) & ((1.0 - d_row) * (1.0 - d_col) >= _MIN_NODE_WEIGHT) & s.all_run[lo:hi]
        step = np.diff(s.all_t[lo:hi])
        if (step > _VISIT_GAP_S).any():         # a hole in the recording: nobody knows where the engine was
            return True
        away += float(step[~reach[:-1]].sum())  # each record away stands for the step that follows it
        if away > _VISIT_GAP_S:
            return True
    return False


def cell_stats(s: Samples, shape: Tuple[int, int]) -> CellStats:
    nr, nc = shape
    nan = lambda: np.full(shape, np.nan)  # noqa: E731
    out = CellStats(seconds=np.zeros(shape), lnk_med=nan(), lnk_q20=nan(), spread=nan(), ripple=nan(), skew=nan(),
                    visits=np.zeros(shape, dtype=np.int32), visit_spread=nan(), logs=np.zeros(shape, dtype=np.int32),
                    vvt_delta=nan(), lean_seconds=np.zeros(shape), near_seconds=np.zeros(shape),
                    lean_tail=np.zeros(shape), rich_tail=np.zeros(shape),
                    cycle_amp=nan(), cycle_ratio=nan(), cycle_phase=nan(), coast_share=nan(), idle_share=nan(),
                    core_seconds=nan())             # not known until there are samples to say
    if s.lean_w.size:
        node, idx, bw = _bilinear(s.lean_rf, s.lean_cf, shape)
        np.add.at(out.lean_seconds.reshape(-1), node, bw * s.lean_w[idx])
    if s.near_w.size:
        node, idx, bw = _bilinear(s.near_rf, s.near_cf, shape)
        np.add.at(out.near_seconds.reshape(-1), node, bw * s.near_w[idx])
    if s.fold_w.size:
        node, idx, bw = _bilinear(s.fold_rf, s.fold_cf, shape)
        order = np.argsort(node, kind="stable")
        node, idx, bw = node[order], idx[order], bw[order]
        starts = np.flatnonzero(np.diff(np.concatenate([[-1], node])))
        for a, b in zip(starts, np.concatenate([starts[1:], [node.size]])):
            ii = idx[a:b]
            w = bw[a:b] * s.fold_w[ii]
            if ii.size < _MIN_FOLD_N or float(w.sum()) < _MIN_FOLD_S:
                continue
            r, c = divmod(int(node[a]), nc)
            out.cycle_amp[r, c], out.cycle_ratio[r, c], out.cycle_phase[r, c] = cycle_fit(
                s.fold_theta[ii], s.fold_res[ii], w, s.fold_group[ii])
    if s.n == 0:
        return out
    near_r = np.clip(np.floor(s.rf + 0.5).astype(np.int64), 0, nr - 1)
    near_c = np.clip(np.floor(s.cf + 0.5).astype(np.int64), 0, nc - 1)
    at_node = (np.abs(s.rf - near_r) <= _CORE_REACH) & (np.abs(s.cf - near_c) <= _CORE_REACH)
    out.core_seconds[:] = 0.0
    np.add.at(out.core_seconds.reshape(-1), (near_r * nc + near_c)[at_node], s.w[at_node])
    node, idx, bw = _node_entries(s, shape)
    order = np.lexsort((s.t[idx], node))
    node, idx, bw = node[order], idx[order], bw[order]
    starts = np.flatnonzero(np.diff(np.concatenate([[-1], node])))
    ends = np.concatenate([starts[1:], [node.size]])
    for a, b in zip(starts, ends):
        k = int(node[a])
        r, c = divmod(k, nc)
        ii = idx[a:b]
        w = bw[a:b] * s.w[ii]
        total = float(w.sum())
        out.seconds[r, c] = total
        if total <= 0:
            continue
        lnk = s.lnk[ii]
        q20, q50 = weighted_quantile(lnk, w, [0.20, 0.50])
        out.lnk_med[r, c] = q50
        out.lnk_q20[r, c] = q20
        out.spread[r, c] = MAD_TO_SIGMA * float(weighted_quantile(np.abs(lnk - q50), w, 0.5)[0])
        # bursts: readings far on the lean side of an otherwise tight cluster (and the same on the rich side)
        far = max(3.0 * out.spread[r, c], _TAIL_MIN)
        out.lean_tail[r, c] = float(w[lnk > q50 + far].sum()) / total
        out.rich_tail[r, c] = float(w[lnk < q50 - far].sum()) / total
        res = s.resid[ii]
        fin = np.isfinite(res)
        if fin.sum() >= 4:
            rq10, rq50, rq90 = weighted_quantile(res[fin], w[fin], [0.10, 0.50, 0.90])
            out.ripple[r, c] = MAD_TO_SIGMA * float(weighted_quantile(np.abs(res[fin] - rq50), w[fin], 0.5)[0])
            rich = max(rq50 - rq10, 1e-4)
            out.skew[r, c] = (rq90 - rq50) / rich
        out.logs[r, c] = int(np.unique(s.log_id[ii]).size)
        for flags, share in ((s.coast, out.coast_share), (s.idle, out.idle_share)):
            if flags.size:
                fv = flags[ii]
                known = float(w[fv >= 0].sum())
                if known > 0:
                    share[r, c] = float(w[fv == 1].sum()) / known
        # Passes through the node.  A pass ends when the engine leaves the node for a while, not when the data
        # stops being usable: a steady stay with a stretch of gated data in its middle is one pass, and counting
        # it as two would let it pass for a reading that a second visit has confirmed.
        tt = s.t[ii]
        gaps = np.flatnonzero(np.diff(tt) > _VISIT_GAP_S)
        cut = np.asarray([g + 1 for g in gaps if _left_between(s, float(tt[g]), float(tt[g + 1]), r, c)], dtype=np.int64)
        v_meds, v_w = [], []
        for va, vb in zip(np.concatenate([[0], cut]), np.concatenate([cut, [tt.size]])):
            vw = w[va:vb]
            if vw.sum() < _MIN_VISIT_S:
                continue
            v_meds.append(float(weighted_quantile(lnk[va:vb], vw, 0.5)[0]))
            v_w.append(min(float(vw.sum()), 3.0))
        out.visits[r, c] = len(v_meds)
        if len(v_meds) >= 2:
            vm, vw_ = np.asarray(v_meds), np.asarray(v_w)
            centre = float(weighted_quantile(vm, vw_, 0.5)[0])
            mad = MAD_TO_SIGMA * float(weighted_quantile(np.abs(vm - centre), vw_, 0.5)[0])
            # with only two or three passes the MAD is too optimistic: fall back to half the range
            out.visit_spread[r, c] = max(mad, 0.5 * float(vm.max() - vm.min()) if len(v_meds) <= 3 else mad)
        vv = s.vvt[ii]
        on, off = vv == 1, vv == 0
        if w[on].sum() >= 0.5 and w[off].sum() >= 0.5:
            out.vvt_delta[r, c] = (float(weighted_quantile(lnk[on], w[on], 0.5)[0])
                                   - float(weighted_quantile(lnk[off], w[off], 0.5)[0]))
    return out


def node_fold(s: Samples, shape: Tuple[int, int], row: int, col: int):
    """The cycle-fold readings supporting one node: (cycle angle in degrees 0..720, residual, weight in seconds)."""
    if s.fold_w.size == 0:
        e = np.zeros(0)
        return e, e, e
    node, idx, bw = _bilinear(s.fold_rf, s.fold_cf, shape)
    sel = node == row * shape[1] + col
    ii = idx[sel]
    return np.degrees(s.fold_theta[ii]) * 2.0, s.fold_res[ii], bw[sel] * s.fold_w[ii]


def node_samples(s: Samples, shape: Tuple[int, int], row: int, col: int):
    """The samples supporting one node: (indices into ``s``, weights in seconds), time ordered."""
    node, idx, bw = _node_entries(s, shape)
    sel = node == row * shape[1] + col
    ii = idx[sel]
    w = bw[sel] * s.w[ii]
    order = np.argsort(s.t[ii], kind="stable")
    return ii[order], w[order]
