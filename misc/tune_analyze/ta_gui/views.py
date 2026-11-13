"""What each table view shows: a number, a fill and a legend per cell.  Pure data, no widgets."""
from __future__ import annotations

from dataclasses import dataclass, field
from typing import Dict, List, Optional, Tuple

import numpy as np
from PySide6.QtGui import QColor

from ta import analyze as A
from ta.analyze import CylinderResult, Result
from ta.tune import FRONT, REAR

from . import theme
from .theme import Palette

VIEWS: List[Tuple[str, str, str]] = [
    ("change", "Change %", "How far each cell moves from the tune"),
    ("new", "Recommended", "The recommended VE table"),
    ("old", "Current", "The tune's VE table"),
    ("measured", "Readings %", "What the wideband says about each cell: + lean, - rich"),
    ("trust", "Trust", "Which cells are believed, and seconds of data behind them"),
    ("ripple", "Noise %", "How much the readings jump within a second"),
    ("swing", "Swing %", "How much the reading swings once per engine cycle: the mark of reversion"),
    ("split", "Split %", "Air this cylinder's readings imply against the other cylinder's, beyond the difference the two "
                         "normally show under power"),
]
VIEW_TITLE = {k: t for k, t, _ in VIEWS}
CHANGE_SCALE = 15.0         # percent at which the diverging colours saturate
SPLIT_SCALE = 20.0
RIPPLE_SCALE = 10.0
SWING_SCALE = 8.0


@dataclass
class LegendSpec:
    kind: str                           # "diverging" | "sequential" | "status"
    low: str = ""
    high: str = ""
    mid: str = ""
    colors: List[QColor] = field(default_factory=list)       # scale stops, low to high
    items: List[Tuple[int, str]] = field(default_factory=list)   # status code, label
    caption: str = ""


@dataclass
class ViewData:
    text: np.ndarray            # object array of str
    fill: np.ndarray            # object array of QColor
    emphasis: np.ndarray        # bool: draw the number bold
    dim: np.ndarray             # bool: draw the number muted
    legend: LegendSpec


def status_color(p: Palette, status: int) -> QColor:
    return QColor({A.TRUSTED: p.good, A.THIN: p.warning, A.NOISY: p.serious, A.SHAPE: p.critical,
                   A.DISAGREE: p.critical}.get(status, p.unvisited))


def status_fill(p: Palette, status: int) -> QColor:
    """The status colour toned towards the surface, for filling whole cells without shouting."""
    if status == A.UNVISITED:
        return QColor(p.unvisited)
    return theme.mix(status_color(p, status), QColor(p.surface), 0.38)


def ve_range(res: Result) -> Tuple[float, float]:
    """One VE colour scale for every table of the session, so rear and front compare by eye."""
    vals = np.concatenate([np.concatenate([cr.old.ravel(), cr.new.ravel()]) for cr in res.cylinders.values()])
    lo, hi = float(np.percentile(vals, 2)), float(np.percentile(vals, 98))
    return (lo, hi) if hi > lo else (lo, lo + 1.0)


def normal_relation(res: Result) -> str:
    """The cylinders' normal relation under power in words, e.g. 'front normally 15 % below the rear under power'.

    The cylinder comparison measures every cell against this relation, not against zero, so wherever one of its
    numbers is shown the relation has to be named with it.  Empty when the cylinders were not compared."""
    base = res.cross.baseline_pct if res.cross is not None else float("nan")
    if not np.isfinite(base):
        return ""
    if abs(base) < 0.5:
        return "front and rear normally alike under power"
    return f"front normally {abs(base):.0f} % {'below' if base < 0 else 'above'} the rear under power"


def not_compared(res: Result) -> str:
    """Why the Split view has nothing to show, in words."""
    if len(res.cylinders) < 2:
        return "This tune has one VE table, so there is nothing to compare"
    if not res.settings.cross_check:
        return "The cylinder comparison is switched off in Settings"
    if res.cross is not None and res.cross.common_cells >= 4:
        # their normal relation is taken from running under power, and too few such cells have data from both
        return "Not compared: fewer than four cells under power have data from both cylinders"
    return "Not compared: fewer than four cells have data from both cylinders"


def _fmt(v: float, signed: bool = False, digits: int = 1) -> str:
    if not np.isfinite(v):
        return ""
    s = f"{v:+.{digits}f}" if signed else f"{v:.{digits}f}"
    return s.replace("-", "−")


def build_view(res: Result, cyl: int, view: str, p: Palette) -> ViewData:
    cr: CylinderResult = res.cylinders[cyl]
    shape = cr.old.shape
    text = np.full(shape, "", dtype=object)
    fill = np.empty(shape, dtype=object)
    emphasis = np.zeros(shape, dtype=bool)
    dim = np.zeros(shape, dtype=bool)
    changed = np.abs(cr.new - cr.old) >= 0.05
    visited = cr.status != A.UNVISITED
    neutral = QColor(p.unvisited)
    div_stops = [theme.diverging(p, v, 1.0) for v in (-1.0, -0.5, 0.0, 0.5, 1.0)]

    if view in ("change", "measured", "split"):
        if view == "change":
            vals, show, scale = cr.change_pct, changed | visited, CHANGE_SCALE
            legend = LegendSpec("diverging", f"−{scale:.0f} % fuel", f"+{scale:.0f} % fuel", "no change", div_stops,
                                caption="Change from the tune")
        elif view == "measured":
            vals, show, scale = cr.measured_pct, np.isfinite(cr.measured_pct), CHANGE_SCALE
            legend = LegendSpec("diverging", f"{scale:.0f} % rich", f"{scale:.0f} % lean", "on target", div_stops,
                                caption="Wideband reading against target")
        else:
            vals, show, scale = cr.split_pct, np.isfinite(cr.split_pct), SPLIT_SCALE
            # The numbers are measured from the cylinders' normal relation under power, not from zero.  After the
            # scale's own words the caption reads "... more air, beyond their normal difference (...)"; it is kept
            # this short so that it shows whole on a 1536 px screen.
            normal = normal_relation(res)
            caption = f"Beyond their normal difference ({normal})" if normal and show.any() else not_compared(res)
            legend = LegendSpec("diverging", f"{scale:.0f} % less air", f"{scale:.0f} % more air", "same", div_stops,
                                caption=caption)
        for r in range(shape[0]):
            for c in range(shape[1]):
                if show[r, c] and np.isfinite(vals[r, c]):
                    v = float(vals[r, c])
                    fill[r, c] = theme.diverging(p, v, scale) if abs(v) >= 0.05 else QColor(p.div_mid)
                    text[r, c] = _fmt(v, signed=True)
                    dim[r, c] = abs(v) < 0.05
                else:
                    fill[r, c] = neutral
        if view == "change":
            emphasis = changed & (np.abs(cr.change_pct) >= 5.0)
    elif view in ("new", "old"):
        lo, hi = ve_range(res)
        vals = cr.new if view == "new" else cr.old
        for r in range(shape[0]):
            for c in range(shape[1]):
                fill[r, c] = theme.sequential(p, (float(vals[r, c]) - lo) / (hi - lo))
                text[r, c] = _fmt(float(vals[r, c]))
        if view == "new":
            emphasis = changed
        legend = LegendSpec("sequential", f"{lo:.0f} %", f"{hi:.0f} %", "", [theme.sequential(p, t) for t in np.linspace(0, 1, 7)],
                            caption="VE" + (" (changed cells in bold)" if view == "new" else ""))
    elif view == "trust":
        for r in range(shape[0]):
            for c in range(shape[1]):
                st = int(cr.status[r, c])
                fill[r, c] = status_fill(p, st)
                secs = float(cr.stats.seconds[r, c])
                if secs >= 0.05:
                    text[r, c] = f"{secs:.0f}" if secs >= 10 else f"{secs:.1f}"
                    dim[r, c] = st == A.UNVISITED
        legend = LegendSpec("status", items=[(A.TRUSTED, "Trusted"), (A.THIN, "Thin data"), (A.NOISY, "Unsteady readings"),
                                             (A.DISAGREE, "Cylinders disagree"), (A.SHAPE, "Does not fit"),
                                             (A.UNVISITED, "Not visited")],
                            caption="Number = seconds of usable data")
    elif view == "swing":
        vals = cr.stats.cycle_amp * 100.0
        limit = res.settings.cycle_swing_limit_pct
        over = A.cycle_swing(cr.stats, res.settings)
        for r in range(shape[0]):
            for c in range(shape[1]):
                if visited[r, c] and np.isfinite(vals[r, c]):
                    fill[r, c] = theme.sequential(p, float(vals[r, c]) / SWING_SCALE)
                    text[r, c] = _fmt(float(vals[r, c]))
                    emphasis[r, c] = bool(over[r, c])
                    dim[r, c] = vals[r, c] < 0.05
                else:
                    fill[r, c] = neutral
        known = bool(np.isfinite(vals).any())
        # bold follows the analyzer's rule, which has two halves: a cell over the limit on too little data to tell
        # the swing from noise is not flagged, and is not bold
        if known:
            caption = f"Swing per engine cycle, plus and minus (bold: flagged, over {limit:.1f} % and clearly more than noise)"
        elif not cr.samples_seconds > 0:
            caption = "This cylinder has no usable wideband readings in these logs, so its swing cannot be measured"
        else:
            caption = "The engine phase is not known in these logs, so the swing cannot be measured"
        legend = LegendSpec("sequential", "0 %", f"{SWING_SCALE:.0f} %", "", [theme.sequential(p, t) for t in np.linspace(0, 1, 7)],
                            caption=caption)
    else:   # ripple
        vals = cr.stats.ripple * 100.0
        for r in range(shape[0]):
            for c in range(shape[1]):
                if visited[r, c] and np.isfinite(vals[r, c]):
                    fill[r, c] = theme.sequential(p, float(vals[r, c]) / RIPPLE_SCALE)
                    text[r, c] = _fmt(float(vals[r, c]))
                    emphasis[r, c] = vals[r, c] > cr.ripple_limit_pct
                else:
                    fill[r, c] = neutral
        legend = LegendSpec("sequential", "0 %", f"{RIPPLE_SCALE:.0f} %", "", [theme.sequential(p, t) for t in np.linspace(0, 1, 7)],
                            caption=f"Short-term jump of the readings (limit {cr.ripple_limit_pct:.1f} %, over it in bold)")
    return ViewData(text=text, fill=fill, emphasis=emphasis, dim=dim, legend=legend)
