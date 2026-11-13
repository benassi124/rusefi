"""The panel on the right: everything about the selected cell, and what to do with it."""
from __future__ import annotations

from typing import Dict, List, Optional, Tuple

import numpy as np
from PySide6.QtCore import Qt, Signal
from PySide6.QtWidgets import (QButtonGroup, QGridLayout, QHBoxLayout, QLabel, QScrollArea, QSizePolicy, QSlider,
                               QVBoxLayout, QWidget)

from ta import analyze as A
from ta.analyze import Overrides, Result
from ta.explain import cell_explanation, cell_headline, other_name
from ta.settings import Settings
from ta.tune import CYL_NAME

from . import cellinfo
from .charts import HistogramChart, TraceChart
from .theme import Palette
from .views import normal_relation
from .widgets import Card, ElideLabel, StatTile, StatusPill, button, label

Cell = Tuple[int, int]

CHOICES = [
    (A.AUTO, "Follow the analyzer", "Trusted cells take their correction; flagged cells are filled from their neighbours."),
    (A.USE_MEASURED, "Use the readings", "Believe this cell's own readings in full, whatever the analyzer thinks of them."),
    (A.FILL, "Fill from neighbours", "Ignore this cell's readings and take the value of the surface through the trusted cells around it."),
    (A.MIRROR, "Mirror other cylinder", "Set this cell from what the other cylinder's wideband says about the same speed and load."),
    (A.KEEP, "Keep the tune's value", "Leave this cell exactly as it is in the tune."),
]
CHOICE_TIP = {mode: tip for mode, _text, tip in CHOICES}


def blocked_choices(res: Result, cyl: int, cells: List[Cell]) -> Dict[str, str]:
    """The choices none of the cells can take, each with the reason in words.  A choice that at least one cell
    of a block can take is offered: it then goes to the cells that can take it."""
    out: Dict[str, str] = {}
    if cyl not in res.cylinders:
        return out
    for mode, _text, _tip in CHOICES:
        reasons = [cellinfo.why_not(res, cyl, r, c, mode) for r, c in cells]
        if reasons and all(reasons):
            out[mode] = max(set(reasons), key=reasons.count)
    return out


class ScaleSlider(QSlider):
    """The share slider.  The wheel moves it only while it has the keyboard: a wheel turn meant to scroll the
    panel, with the pointer happening to rest on the slider, must not change what is applied to the cell."""

    def wheelEvent(self, e) -> None:
        if self.hasFocus():
            super().wheelEvent(e)
        else:
            e.ignore()


class Inspector(QWidget):
    modeChosen = Signal(str)
    scaleChosen = Signal(float)

    def __init__(self, palette: Palette, parent: Optional[QWidget] = None):
        super().__init__(parent)
        self.pal = palette
        self.setFixedWidth(392)
        outer = QVBoxLayout(self)
        outer.setContentsMargins(0, 0, 0, 0)
        self.card = Card()
        outer.addWidget(self.card)
        scroll = QScrollArea()
        scroll.setWidgetResizable(True)
        scroll.setHorizontalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
        self.card.body.setContentsMargins(0, 0, 0, 0)
        self.card.body.addWidget(scroll)
        inner = QWidget()
        inner.setAttribute(Qt.WidgetAttribute.WA_StyledBackground, False)
        scroll.setWidget(inner)
        scroll.viewport().setAutoFillBackground(False)
        inner.setAutoFillBackground(False)
        lay = QVBoxLayout(inner)
        lay.setContentsMargins(16, 14, 16, 14)
        lay.setSpacing(10)

        self.placeholder = label("Click a cell to see what was measured there and why the analyzer decided what it did. "
                                 "Drag to select a block of cells.", "secondary", wrap=True)
        lay.addWidget(self.placeholder)

        self.content = QWidget()
        cl = QVBoxLayout(self.content)
        cl.setContentsMargins(0, 0, 0, 0)
        cl.setSpacing(10)
        lay.addWidget(self.content)
        lay.addStretch(1)

        # the cell's name, and its state under it: side by side the longest state names did not fit
        self.title = label("", "h2")
        self.pill = StatusPill(palette)
        cl.addWidget(self.title)
        cl.addWidget(self.pill, 0, Qt.AlignmentFlag.AlignLeft)
        self.more = label("", "caption", wrap=True)
        cl.addWidget(self.more)

        tiles = QGridLayout()
        tiles.setHorizontalSpacing(18)
        tiles.setVerticalSpacing(8)
        self.t_cur, self.t_new = StatTile("Tune"), StatTile("Recommended")
        self.t_read, self.t_data = StatTile("Readings say"), StatTile("Usable data")
        self.t_swing = StatTile("Swing per engine cycle")
        self.t_split = StatTile("Against other cylinder")
        tiles.addWidget(self.t_cur, 0, 0)
        tiles.addWidget(self.t_new, 0, 1)
        tiles.addWidget(self.t_read, 1, 0)
        tiles.addWidget(self.t_data, 1, 1)
        tiles.addWidget(self.t_swing, 2, 0, 1, 2)
        tiles.addWidget(self.t_split, 3, 0, 1, 2)
        cl.addLayout(tiles)

        self.why = label("", "secondary", wrap=True)
        cl.addWidget(self.why)

        cl.addWidget(label("What to do with this cell", "h2"))
        self.lock_note = label("", "caption", wrap=True)         # says why nothing can be chosen, when that is so
        self.lock_note.hide()
        cl.addWidget(self.lock_note)
        self.group = QButtonGroup(self)
        self.group.setExclusive(True)
        self.choice_buttons = {}
        grid = QGridLayout()
        grid.setSpacing(6)
        for i, (mode, text, tip) in enumerate(CHOICES):
            b = button(text, "choice", tip)
            b.setCheckable(True)
            self.group.addButton(b)
            self.choice_buttons[mode] = b
            grid.addWidget(b, i // 2, i % 2)
            b.clicked.connect(lambda _c=False, m=mode: self.modeChosen.emit(m))
        cl.addLayout(grid)
        row = QHBoxLayout()
        self.scale_label = label("Apply 100 % of the change", "caption")
        self.scale = ScaleSlider(Qt.Orientation.Horizontal)
        self.scale.setRange(0, 20)
        self.scale.setValue(20)
        self.scale.setFixedWidth(150)
        self.scale.valueChanged.connect(self._scale_moved)
        self.scale.sliderReleased.connect(lambda: self.scaleChosen.emit(self.scale.value() / 20.0))
        row.addWidget(self.scale_label, 1)
        row.addWidget(self.scale)
        cl.addLayout(row)

        self.hist_title = label("Readings in this cell", "h2")
        cl.addWidget(self.hist_title)
        self.hist = HistogramChart(palette)
        self.hist.setFixedHeight(168)
        cl.addWidget(self.hist)
        self.trace_title = label("Longest pass through this cell", "h2")
        cl.addWidget(self.trace_title)
        self.trace = TraceChart(palette)
        self.trace.setFixedHeight(168)
        cl.addWidget(self.trace)
        self.trace_caption = ElideLabel("", "caption", Qt.TextElideMode.ElideMiddle)     # a log's name can be long
        self.trace_caption.setSizePolicy(QSizePolicy.Policy.Ignored, QSizePolicy.Policy.Preferred)
        cl.addWidget(self.trace_caption)
        self.clear()

    def set_palette(self, palette: Palette) -> None:
        self.pal = palette
        for w in (self.pill, self.hist, self.trace):
            w.set_palette(palette)

    def clear(self) -> None:
        self.content.hide()
        self.placeholder.show()

    def _scale_moved(self, value: int) -> None:
        """The label always says what is applied.  While the handle is being dragged the share is applied on
        release; any other move (arrow keys, Home and End, page keys, the wheel, a click on the groove) is a
        finished choice and is applied at once."""
        self.scale_label.setText(f"Apply {value * 5} % of the change")
        if not self.scale.isSliderDown():
            self.scaleChosen.emit(value / 20.0)

    def show_cell(self, res: Result, cyl: int, cells: List[Cell], current: Optional[Cell], overrides: Overrides,
                  settings: Settings, blocked: Optional[Dict[str, str]] = None, locked: str = "") -> None:
        """``blocked``: choices that none of the selected cells can take, with the reason (worked out from ``res``
        when not given).  ``locked``: why nothing can be chosen in this view at all, or empty."""
        if current is None or cyl not in res.cylinders:
            return self.clear()
        self.placeholder.hide()
        self.content.show()
        cr = res.cylinders[cyl]
        t = res.tune.ve[cyl]
        r, c = current
        self.title.setText(f"{CYL_NAME[cyl]} · {t.rpm_bins[c]:g} RPM · {t.load_bins[r]:g} {t.load_units}".strip())
        self.pill.set(int(cr.status[r, c]), cell_headline(cr, r, c))
        extra = len(cells) - 1
        self.more.setText(f"and {extra} more selected: a choice goes to every one that can take it" if extra > 0 else "")
        self.more.setVisible(extra > 0)

        old, new = float(cr.old[r, c]), float(cr.new[r, c])
        change = float(cr.change_pct[r, c])
        self.t_cur.set(f"{old:.1f}", "VE %")
        self.t_new.set(f"{new:.1f}", "no change" if abs(new - old) < 0.05 else f"{change:+.1f} %".replace("-", "−"))
        m = float(cr.measured_pct[r, c])
        if np.isfinite(m):
            self.t_read.set(f"{abs(m):.1f} %", "on target" if abs(m) < 0.25 else ("lean" if m > 0 else "rich"))
        else:
            self.t_read.set("–", "no readings")
        secs = float(cr.stats.seconds[r, c])
        n = int(cr.stats.visits[r, c])
        if secs < 0.05:
            # "never visited" would be untrue for a cell the engine ran in while the sensor read far lean
            seen_lean = float(cr.stats.lean_seconds[r, c] + cr.stats.near_seconds[r, c]) >= 0.05
            passes = "no usable readings" if seen_lean else "never visited"
        elif n == 0:
            # every visit was shorter than what counts as a pass: "0 passes" beside seconds of data read as a contradiction
            passes = "in visits too brief to count as a pass"
        else:
            passes = "1 pass" if n == 1 else f"{n} passes"
        self.t_data.set(f"{secs:.1f} s", passes)
        swing = float(cr.stats.cycle_amp[r, c]) * 100.0
        if np.isfinite(swing):
            limit = settings.cycle_swing_limit_pct
            if bool(A.cycle_swing(cr.stats, settings)[r, c]):
                note = f"Over the limit of ±{limit:.1f} %: the gas at the sensor changes within each cycle (reversion)."
            elif swing > limit:
                note = f"Over ±{limit:.1f} %, but not clearly more than noise with this little data."
            elif swing >= 1.0:
                note = f"Under the limit of ±{limit:.1f} %."
            else:
                note = "Flat: the gas at the sensor is the same all through the cycle."
            self.t_swing.set(f"±{swing:.1f} %", note)
        self.t_swing.setVisible(bool(np.isfinite(swing)))
        split = float(cr.split_pct[r, c])
        if np.isfinite(split):
            # The number is measured from the cylinders' normal relation under power, not from zero: say so, and
            # say what that relation is, or "18 % more air" reads as a plain difference between the two.
            normal = normal_relation(res)
            beyond = f"beyond their normal difference ({normal})" if normal else "beyond their normal difference"
            mirror = float(cr.mirror_ve[r, c])
            tail = f" Mirroring it would give {mirror:.1f}." if np.isfinite(mirror) and not locked else ""
            if abs(split) < 0.5:
                self.t_split.set("As expected", f"The {other_name(cyl)} cylinder's readings imply the same air here, once their "
                                                f"normal difference is allowed for ({normal}).{tail}")
            else:
                self.t_split.set(f"{abs(split):.0f} % {'more' if split > 0 else 'less'} air",
                                 f"than the {other_name(cyl)} cylinder's readings imply here, {beyond}.{tail}")
        self.t_split.setVisible(bool(np.isfinite(split)))
        other = next((x for k, x in res.cylinders.items() if k != cyl), None)
        self.why.setText("\n\n".join(cell_explanation(cr, r, c, settings, other, overrides.get((cyl, r, c)))))

        mode, scale = overrides.get((cyl, r, c), (A.AUTO, 1.0))
        if blocked is None:
            blocked = blocked_choices(res, cyl, cells)
        where = "in this cell" if extra <= 0 else "in any of the selected cells"
        for k, b in self.choice_buttons.items():
            b.blockSignals(True)
            b.setChecked(k == mode)
            b.blockSignals(False)
            b.setEnabled(not locked and k not in blocked)
            if locked:
                b.setToolTip(locked)
            elif k in blocked:
                b.setToolTip(f"{CHOICE_TIP[k]}\nNot possible {where}: {blocked[k]}.")
            else:
                b.setToolTip(CHOICE_TIP[k])
        self.lock_note.setText(locked)
        self.lock_note.setVisible(bool(locked))
        self.scale.setEnabled(not locked)
        self.scale.setToolTip(locked)
        self.scale.blockSignals(True)
        self.scale.setValue(int(round(scale * 20)))
        self.scale.blockSignals(False)
        self.scale_label.setText(f"Apply {int(round(scale * 100))} % of the change")

        hd = cellinfo.hist_data(res, cyl, current, self.pal)
        self.hist.set_data(hd)
        td = cellinfo.trace_data(res, cyl, current, self.pal)
        self.trace.set_data(td)
        has = hd is not None
        for w in (self.hist_title, self.hist, self.trace_title, self.trace, self.trace_caption):
            w.setVisible(has)
        self.trace_caption.setText(f"From {td.caption}" if td is not None and td.caption else "")
