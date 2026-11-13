"""Data for the cell inspector and the slice chart, built from an analysis result.  No widgets here."""
from __future__ import annotations

from typing import List, Optional, Tuple

import numpy as np

from ta import analyze as A
from ta.analyze import CylinderResult, Result
from ta.cells import _MIN_NODE_WEIGHT, _VISIT_GAP_S, node_fold, node_samples
from ta.evidence import GATE_OK
from ta.explain import cell_headline
from ta.tune import CYL_NAME

from .charts import FoldData, FoldSeries, HistData, SliceData, TraceData
from .theme import Palette

FOLD_BIN_DEG = 45.0     # wider than the trigger wheel's gap (33.75 degrees), so every step holds readings


def cyl_color(p: Palette, cyl: int) -> str:
    return p.rear if cyl == 1 else p.front


def why_not(res: Result, cyl: int, r: int, c: int, mode: str) -> str:
    """Why a choice has nothing to work with in a cell, as the end of a sentence ("... left as it was: <this>").
    Empty when the cell can take the choice.  A choice that cannot be honoured is neither offered nor stored."""
    cr = res.cylinders[cyl]
    if A.mode_available(cr, r, c, mode):
        return ""
    if not (cr.old[r, c] > 0):
        return "the tune holds no value there"
    if mode == A.MIRROR:
        if not res.settings.cross_check:
            return "the cylinder comparison is switched off in Settings"
        if res.cross is None or not np.isfinite(res.cross.baseline_pct):
            return "the two cylinders could not be compared in these logs"
        return "the two cylinders do not both have enough data there"
    if mode == A.USE_MEASURED:
        return "too little usable data was recorded there"
    return "there is nothing there to do it with"


def cell_tip(res: Result, cyl: int, r: int, c: int) -> str:
    cr = res.cylinders[cyl]
    t = res.tune.ve[cyl]
    lines = [f"{t.rpm_bins[c]:g} RPM · {t.load_bins[r]:g} {t.load_units}".strip(),
             f"{cr.old[r, c]:.1f} → {cr.new[r, c]:.1f}  ({cr.change_pct[r, c]:+.1f} %)"]
    tail = cell_headline(cr, r, c)
    secs = float(cr.stats.seconds[r, c])
    if secs >= 0.05:
        tail += f" · {secs:.1f} s"
    m = float(cr.measured_pct[r, c])
    if np.isfinite(m):
        tail += f" · readings {abs(m):.1f} % {'lean' if m > 0 else 'rich'}"
    lines.append(tail)
    return "\n".join(lines)


def tips_grid(res: Result, cyl: int) -> np.ndarray:
    shape = res.tune.shape
    out = np.empty(shape, dtype=object)
    for r in range(shape[0]):
        for c in range(shape[1]):
            out[r, c] = cell_tip(res, cyl, r, c)
    return out


def slice_data(res: Result, cyl: int, cell: Tuple[int, int], along_rpm: bool, p: Palette) -> SliceData:
    cr = res.cylinders[cyl]
    t = res.tune.ve[cyl]
    r, c = cell
    if along_rpm:
        sel = np.s_[r, :]
        labels = [f"{v:g}" for v in t.rpm_bins]
        title = "RPM"
        selected = c
    else:
        sel = np.s_[:, c]
        labels = [f"{v:g}" for v in t.load_bins]
        title = t.load_units or "load"
        selected = r
    # held to the largest change exactly as the analyzer holds it (30 % less fuel is x 0.70, not / 1.30), so the
    # mark sits where "Use the readings" would put the cell
    up, down = A.change_limits(res.settings)
    asked = cr.old[sel] * np.exp(np.clip(np.log1p(cr.measured_pct[sel] / 100.0), -down, up))
    return SliceData(x_labels=labels, x_title=title, current=cr.old[sel].copy(), recommended=cr.new[sel].copy(),
                     asked=asked, flagged=np.isin(cr.status[sel], A.FLAGGED), selected=selected,
                     series_color=cyl_color(p, cyl), series_name=CYL_NAME[cyl].lower())


def hist_data(res: Result, cyl: int, cell: Tuple[int, int], p: Palette) -> Optional[HistData]:
    cr = res.cylinders[cyl]
    if cr.samples is None or cr.samples.n == 0:
        return None
    r, c = cell
    ii, w = node_samples(cr.samples, cr.old.shape, r, c)
    if ii.size < 3 or w.sum() <= 0:
        return None
    pct = np.expm1(cr.samples.lnk[ii]) * 100.0
    med = float(cr.measured_pct[r, c]) if np.isfinite(cr.measured_pct[r, c]) else float(np.median(pct))
    half = float(np.clip(3.5 * max(float(cr.stats.spread[r, c]) * 100.0, 1.5), 6.0, 30.0))
    lo, hi = np.floor(min(med - half, -2.0)), np.ceil(max(med + half, 2.0))
    width = 1.0 if hi - lo <= 30 else 2.0
    edges = np.arange(lo, hi + width, width)
    seconds, _ = np.histogram(np.clip(pct, lo, hi - 1e-9), bins=edges, weights=w)
    markers: List[Tuple[float, str]] = [(med, "median")]
    # the same number the sentence beside the histogram gives: one reading in five is richer than this
    edge = float(np.expm1(cr.stats.lnk_q20[r, c]) * 100.0)
    if np.isfinite(edge) and abs(edge - med) >= 1.0:
        markers.append((edge, "rich edge"))
    applied = float(cr.change_pct[r, c])
    if abs(applied - med) >= 1.0:
        markers.append((applied, "applied"))
    return HistData(edges=edges, seconds=seconds, markers=markers, color=cyl_color(p, cyl))


def has_phase(res: Result) -> bool:
    """Do any of the logs carry the engine-phase channel the cycle fold needs?"""
    return any(tr.theta is not None for tr in res.traces)


def fold_data(res: Result, cell: Tuple[int, int], p: Palette) -> Optional[FoldData]:
    """Both cylinders' readings in one cell, laid over the 720 degree cycle in steps of FOLD_BIN_DEG."""
    r, c = cell
    edges = np.arange(0.0, 720.0 + FOLD_BIN_DEG, FOLD_BIN_DEG)
    series: List[FoldSeries] = []
    for cyl, cr in res.cylinders.items():
        if cr.samples is None:
            continue
        ang, resid, w = node_fold(cr.samples, cr.old.shape, r, c)
        if w.size < 12 or float(w.sum()) < 0.5:
            continue
        which = np.clip((ang // FOLD_BIN_DEG).astype(int), 0, edges.size - 2)
        total = np.bincount(which, weights=w, minlength=edges.size - 1)
        mean = np.bincount(which, weights=w * resid, minlength=edges.size - 1)
        count = np.bincount(which, minlength=edges.size - 1)
        vals = np.where(count >= 2, np.expm1(mean / np.maximum(total, 1e-12)) * 100.0, np.nan)
        series.append(FoldSeries(CYL_NAME[cyl], cyl_color(p, cyl), vals, float(cr.stats.cycle_amp[r, c]) * 100.0))
    return FoldData(edges=edges, series=series) if series else None


def trace_data(res: Result, cyl: int, cell: Tuple[int, int], p: Palette) -> Optional[TraceData]:
    """The longest pass through the cell, with a second and a half of context on each side."""
    cr = res.cylinders[cyl]
    s = cr.samples
    if s is None or s.n == 0:
        return None
    r, c = cell
    ii, w = node_samples(s, cr.old.shape, r, c)
    if ii.size < 3:
        return None
    tt, lid = s.t[ii], s.log_id[ii]
    cuts = np.flatnonzero((np.diff(tt) > _VISIT_GAP_S) | (np.diff(lid) != 0)) + 1
    starts = np.concatenate([[0], cuts])
    ends = np.concatenate([cuts, [ii.size]])
    best = int(np.argmax([w[a:b].sum() for a, b in zip(starts, ends)]))
    a, b = starts[best], ends[best]
    k = int(lid[a])
    tr = res.traces[k]
    if cyl not in tr.lam:
        return None
    t_lo, t_hi = tt[a] - k * 1.0e7, tt[b - 1] - k * 1.0e7
    seg = next(((x, y) for x, y in tr.log.segments if tr.t[x] <= t_lo <= tr.t[y - 1]), (0, tr.t.size))
    i0 = max(int(np.searchsorted(tr.t, t_lo - 1.5)), seg[0])
    i1 = min(int(np.searchsorted(tr.t, t_hi + 1.5)), seg[1])
    if i1 - i0 < 3:
        return None
    sl = slice(i0, i1)
    weight = np.clip(1 - np.abs(tr.rf[sl] - r), 0, 1) * np.clip(1 - np.abs(tr.cf[sl] - c), 0, 1)
    used = (tr.gate[cyl][sl] == GATE_OK) & (weight >= _MIN_NODE_WEIGHT)
    return TraceData(t=tr.t[sl], lam=tr.lam[cyl][sl], target=tr.target[sl], used=used, rpm=tr.rpm[sl], load=tr.load[sl],
                     color=cyl_color(p, cyl), name=CYL_NAME[cyl], caption=tr.log.name)
