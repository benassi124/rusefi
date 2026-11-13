"""Charts drawn with QPainter: the table slice, the readings histogram, the lambda trace and the replay timeline.

House rules (shared by every chart): one y axis, 2 px lines, markers of at least 8 px with a surface ring,
hairline solid grid, text in ink colours and never in a series colour, a legend whenever there are two or more
series, and a hover read-out that lists every series at the pointer.
"""
from __future__ import annotations

import math
from dataclasses import dataclass, field
from typing import List, Optional, Sequence, Tuple

import numpy as np
from PySide6.QtCore import QPointF, QRectF, QSize, Qt, Signal
from PySide6.QtGui import QColor, QFont, QFontMetricsF, QPainter, QPainterPath, QPen, QPolygonF
from PySide6.QtWidgets import QSizePolicy, QWidget

from . import theme
from .theme import Palette


def nice_ticks(lo: float, hi: float, target: int = 5) -> List[float]:
    """Round tick values covering lo..hi."""
    if not (math.isfinite(lo) and math.isfinite(hi)) or hi <= lo:
        return [lo]
    raw = (hi - lo) / max(target, 1)
    mag = 10 ** math.floor(math.log10(raw))
    step = next(m * mag for m in (1, 2, 2.5, 5, 10) if m * mag >= raw)
    first = math.ceil(lo / step - 1e-9) * step
    ticks = []
    v = first
    while v <= hi + 1e-9 * step:
        ticks.append(round(v, 10))
        v += step
    return ticks


def fmt_tick(v: float) -> str:
    if abs(v) >= 1000:
        return f"{v:,.0f}"
    if abs(v - round(v)) < 1e-9:
        return f"{v:.0f}"
    return f"{v:.2f}".rstrip("0").rstrip(".") if abs(v) < 10 else f"{v:.1f}"


@dataclass
class TipRow:
    label: str
    value: str
    color: Optional[str] = None


class Chart(QWidget):
    """Plot area, axes, legend and hover box shared by the charts below."""

    margins = (46.0, 26.0, 14.0, 26.0)       # left, top, right, bottom

    def __init__(self, palette: Palette, parent: Optional[QWidget] = None):
        super().__init__(parent)
        self.pal = palette
        self.empty_text = ""
        self._mouse: Optional[QPointF] = None
        self.setMouseTracking(True)
        self.setSizePolicy(QSizePolicy.Policy.Expanding, QSizePolicy.Policy.Expanding)
        self.setMinimumHeight(120)

    def set_palette(self, palette: Palette) -> None:
        self.pal = palette
        self.update()

    # ---- geometry -----------------------------------------------------------------------------------------------
    def plot_rect(self) -> QRectF:
        l, t, r, b = self.margins
        return QRectF(l, t, max(self.width() - l - r, 10), max(self.height() - t - b, 10))

    @staticmethod
    def scale(v, lo: float, hi: float, a: float, b: float):
        return a + (np.asarray(v, dtype=np.float64) - lo) / (hi - lo if hi != lo else 1.0) * (b - a)

    # ---- drawing helpers ------------------------------------------------------------------------------------------
    def begin(self) -> QPainter:
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        p.setRenderHint(QPainter.RenderHint.TextAntialiasing)
        p.setFont(theme.font(8.5, tabular=True))
        return p

    def draw_empty(self, p: QPainter) -> None:
        p.setPen(QColor(self.pal.muted))
        p.setFont(theme.font(9.5))
        p.drawText(self.rect(), Qt.AlignmentFlag.AlignCenter, self.empty_text)

    def draw_y_axis(self, p: QPainter, rect: QRectF, lo: float, hi: float, ticks: Sequence[float], unit: str = "") -> None:
        pal = self.pal
        for v in ticks:
            y = float(self.scale(v, lo, hi, rect.bottom(), rect.top()))
            p.setPen(QPen(QColor(pal.grid), 1.0))
            p.drawLine(QPointF(rect.left(), y), QPointF(rect.right(), y))
            p.setPen(QColor(pal.muted))
            p.drawText(QRectF(0, y - 9, rect.left() - 6, 18), Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter,
                       fmt_tick(v))
        if unit:
            p.setPen(QColor(pal.muted))
            p.drawText(QRectF(0, 2, rect.left() - 6, 16), Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter, unit)

    def draw_baseline(self, p: QPainter, rect: QRectF) -> None:
        p.setPen(QPen(QColor(self.pal.axis), 1.0))
        p.drawLine(QPointF(rect.left(), rect.bottom()), QPointF(rect.right(), rect.bottom()))

    def draw_line(self, p: QPainter, xs, ys, color: str, width: float = 2.0) -> None:
        pts = [QPointF(float(x), float(y)) for x, y in zip(xs, ys) if math.isfinite(x) and math.isfinite(y)]
        if len(pts) < 2:
            return
        pen = QPen(QColor(color), width)
        pen.setCapStyle(Qt.PenCapStyle.RoundCap)
        pen.setJoinStyle(Qt.PenJoinStyle.RoundJoin)
        p.setPen(pen)
        p.setBrush(Qt.BrushStyle.NoBrush)
        p.drawPolyline(QPolygonF(pts))

    def draw_dot(self, p: QPainter, x: float, y: float, color: str, r: float = 4.0) -> None:
        p.setPen(QPen(QColor(self.pal.surface), 2.0))
        p.setBrush(QColor(color))
        p.drawEllipse(QPointF(x, y), r + 1.0, r + 1.0)

    def draw_legend(self, p: QPainter, items: Sequence[Tuple[str, str, str]], x: float = None, y: float = 4.0) -> None:
        """items: (label, colour, kind) with kind 'line' | 'dot' | 'cross' | 'bar'."""
        pal = self.pal
        p.setFont(theme.font(8.5))
        fm = p.fontMetrics()
        x = self.margins[0] + 14 if x is None else x
        for label, color, kind in items:
            cy = y + 8
            if kind == "line":
                pen = QPen(QColor(color), 2.0)
                pen.setCapStyle(Qt.PenCapStyle.RoundCap)
                p.setPen(pen)
                p.drawLine(QPointF(x, cy), QPointF(x + 14, cy))
            elif kind == "dot":
                p.setPen(Qt.PenStyle.NoPen)
                p.setBrush(QColor(color))
                p.drawEllipse(QPointF(x + 7, cy), 4, 4)
            elif kind == "cross":
                p.setPen(QPen(QColor(color), 2.0))
                p.drawLine(QPointF(x + 3, cy - 4), QPointF(x + 11, cy + 4))
                p.drawLine(QPointF(x + 3, cy + 4), QPointF(x + 11, cy - 4))
            else:
                p.setPen(Qt.PenStyle.NoPen)
                p.setBrush(QColor(color))
                p.drawRoundedRect(QRectF(x + 2, cy - 5, 10, 10), 2, 2)
            p.setPen(QColor(pal.text2))
            p.drawText(QRectF(x + 19, y, 400, 16), Qt.AlignmentFlag.AlignVCenter | Qt.AlignmentFlag.AlignLeft, label)
            x += 19 + fm.horizontalAdvance(label) + 16

    def draw_tip(self, p: QPainter, anchor: QPointF, title: str, rows: Sequence[TipRow]) -> None:
        """Hover read-out: values lead, labels follow, series keyed by a short stroke."""
        pal = self.pal
        label_font, value_font = theme.font(8.5), theme.font(8.5, QFont.Weight.DemiBold, tabular=True)
        p.setFont(value_font)
        vw = max([p.fontMetrics().horizontalAdvance(r.value) for r in rows] + [0])
        p.setFont(label_font)
        lw = max([p.fontMetrics().horizontalAdvance(r.label) for r in rows] + [0])
        tw = p.fontMetrics().horizontalAdvance(title)
        w = max(tw, 18 + lw + 14 + vw) + 20
        h = 12 + 17 + 17 * len(rows)
        x = anchor.x() + 12
        if x + w > self.width() - 4:
            x = anchor.x() - 12 - w
        x = max(x, 2)
        y = min(max(anchor.y() - h / 2, 2), self.height() - h - 2)
        box = QRectF(x, y, w, h)
        p.setPen(QPen(QColor(pal.border), 1.0))
        p.setBrush(QColor(pal.raised))
        p.drawRoundedRect(box, 6, 6)
        p.setPen(QColor(pal.muted))
        p.drawText(QRectF(x + 10, y + 6, w - 20, 16), Qt.AlignmentFlag.AlignLeft | Qt.AlignmentFlag.AlignVCenter, title)
        yy = y + 6 + 17
        for r in rows:
            if r.color:
                pen = QPen(QColor(r.color), 2.0)
                pen.setCapStyle(Qt.PenCapStyle.RoundCap)
                p.setPen(pen)
                p.drawLine(QPointF(x + 10, yy + 8), QPointF(x + 20, yy + 8))
            p.setFont(label_font)
            p.setPen(QColor(pal.text2))
            p.drawText(QRectF(x + 28, yy, lw + 4, 16), Qt.AlignmentFlag.AlignLeft | Qt.AlignmentFlag.AlignVCenter, r.label)
            p.setFont(value_font)
            p.setPen(QColor(pal.text))
            p.drawText(QRectF(x + 10, yy, w - 20, 16), Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter, r.value)
            yy += 17

    # ---- hover ----------------------------------------------------------------------------------------------------
    def mouseMoveEvent(self, e) -> None:
        self._mouse = e.position()
        self.update()

    def leaveEvent(self, _e) -> None:
        self._mouse = None
        self.update()


# ---- slice through the table ---------------------------------------------------------------------------------------------
@dataclass
class SliceData:
    x_labels: List[str]
    x_title: str
    current: np.ndarray
    recommended: np.ndarray
    asked: np.ndarray               # what the readings alone would set (NaN where there are none)
    flagged: np.ndarray             # bool per position
    selected: int                   # index of the selected cell, -1 for none
    series_color: str
    series_name: str


class SliceChart(Chart):
    """VE along one row or column of the table: the tune, the recommendation and what the readings ask for."""

    positionClicked = Signal(int)

    def __init__(self, palette: Palette, parent: Optional[QWidget] = None):
        super().__init__(palette, parent)
        self.data: Optional[SliceData] = None
        self.empty_text = "Select a cell to see its row"

    def set_data(self, data: Optional[SliceData]) -> None:
        self.data = data
        self.update()

    def _x(self, rect: QRectF, i) -> np.ndarray:
        n = len(self.data.x_labels)
        return rect.left() + (np.asarray(i, dtype=np.float64) + 0.5) * rect.width() / n

    def _index_at(self, pos: QPointF) -> int:
        rect = self.plot_rect()
        n = len(self.data.x_labels)
        return int(min(max((pos.x() - rect.left()) / rect.width() * n, 0), n - 1))

    def paintEvent(self, _e) -> None:
        p = self.begin()
        d = self.data
        if d is None:
            return self.draw_empty(p)
        pal = self.pal
        rect = self.plot_rect()
        vals = np.concatenate([d.current, d.recommended, d.asked[np.isfinite(d.asked)]])
        lo, hi = float(vals.min()), float(vals.max())
        pad = max((hi - lo) * 0.08, 1.0)
        ticks = nice_ticks(lo - pad, hi + pad, 5)
        lo, hi = min(lo - pad, ticks[0]), max(hi + pad, ticks[-1])
        self.draw_y_axis(p, rect, lo, hi, ticks, "VE %")
        self.draw_baseline(p, rect)
        n = len(d.x_labels)
        idx = np.arange(n)
        xs = self._x(rect, idx)
        ys = lambda v: self.scale(v, lo, hi, rect.bottom(), rect.top())  # noqa: E731
        if 0 <= d.selected < n:
            p.setPen(Qt.PenStyle.NoPen)
            p.setBrush(theme.with_alpha(pal.text, 0.07))
            w = rect.width() / n
            p.drawRoundedRect(QRectF(rect.left() + d.selected * w + 1, rect.top(), w - 2, rect.height()), 3, 3)
        # x labels: as many as fit
        p.setFont(theme.font(8.5, tabular=True))
        fm = p.fontMetrics()
        widest = max(fm.horizontalAdvance(s) for s in d.x_labels) + 8
        stride = max(1, int(math.ceil(widest / (rect.width() / n))))
        for i in range(0, n, stride):
            p.setPen(QColor(pal.text if i == d.selected else pal.muted))
            p.drawText(QRectF(xs[i] - 40, rect.bottom() + 4, 80, 16), Qt.AlignmentFlag.AlignHCenter | Qt.AlignmentFlag.AlignTop,
                       d.x_labels[i])
        self.draw_line(p, xs, ys(d.current), pal.muted, 2.0)
        self.draw_line(p, xs, ys(d.recommended), d.series_color, 2.0)
        for i in range(n):
            if not math.isfinite(d.asked[i]):
                continue
            y = float(ys(d.asked[i]))
            if d.flagged[i]:
                p.setPen(QPen(QColor(pal.surface), 4.0))
                p.drawLine(QPointF(xs[i] - 4, y - 4), QPointF(xs[i] + 4, y + 4))
                p.drawLine(QPointF(xs[i] - 4, y + 4), QPointF(xs[i] + 4, y - 4))
                p.setPen(QPen(QColor(pal.serious), 2.0))
                p.drawLine(QPointF(xs[i] - 4, y - 4), QPointF(xs[i] + 4, y + 4))
                p.drawLine(QPointF(xs[i] - 4, y + 4), QPointF(xs[i] + 4, y - 4))
            else:
                self.draw_dot(p, float(xs[i]), y, pal.good, 3.5)
        self.draw_legend(p, [("Tune", pal.muted, "line"), (f"Recommended ({d.series_name})", d.series_color, "line"),
                             ("Readings ask for, trusted", pal.good, "dot"), ("flagged", pal.serious, "cross")])
        if self._mouse is not None and rect.adjusted(-2, -2, 2, 2).contains(self._mouse):
            i = self._index_at(self._mouse)
            p.setPen(QPen(QColor(pal.axis), 1.0))
            p.drawLine(QPointF(xs[i], rect.top()), QPointF(xs[i], rect.bottom()))
            rows = [TipRow("Tune", f"{d.current[i]:.1f}", pal.muted),
                    TipRow("Recommended", f"{d.recommended[i]:.1f}", d.series_color)]
            if math.isfinite(d.asked[i]):
                rows.append(TipRow("Readings ask for" + (" (flagged)" if d.flagged[i] else ""), f"{d.asked[i]:.1f}",
                                   pal.serious if d.flagged[i] else pal.good))
            self.draw_tip(p, QPointF(float(xs[i]), self._mouse.y()), f"{d.x_labels[i]} {d.x_title}", rows)

    def mousePressEvent(self, e) -> None:
        if self.data is not None and e.button() == Qt.MouseButton.LeftButton and self.plot_rect().contains(e.position()):
            self.positionClicked.emit(self._index_at(e.position()))


# ---- histogram of readings ------------------------------------------------------------------------------------------------
@dataclass
class HistData:
    edges: np.ndarray               # bin edges, percent (+ lean)
    seconds: np.ndarray             # seconds per bin
    markers: List[Tuple[float, str]]    # (percent, label)
    color: str


class HistogramChart(Chart):
    """How the readings of one cell are spread: seconds of data per percent of lambda error."""

    margins = (34.0, 44.0, 12.0, 34.0)

    def __init__(self, palette: Palette, parent: Optional[QWidget] = None):
        super().__init__(palette, parent)
        self.data: Optional[HistData] = None
        self.empty_text = "No usable readings in this cell"

    def set_data(self, data: Optional[HistData]) -> None:
        self.data = data
        self.update()

    def paintEvent(self, _e) -> None:
        p = self.begin()
        d = self.data
        if d is None or d.seconds.sum() <= 0:
            return self.draw_empty(p)
        pal = self.pal
        rect = self.plot_rect()
        lo, hi = float(d.edges[0]), float(d.edges[-1])
        top = float(d.seconds.max())
        top = math.ceil(top * 10) / 10 if top >= 0.1 else top
        self.draw_y_axis(p, rect, 0.0, top, [0.0, top], "s")
        self.draw_baseline(p, rect)
        xs = self.scale(d.edges, lo, hi, rect.left(), rect.right())
        hover = -1
        if self._mouse is not None and rect.contains(self._mouse):
            hover = int(np.clip(np.searchsorted(xs, self._mouse.x()) - 1, 0, d.seconds.size - 1))
        for i, s in enumerate(d.seconds):
            if s <= 0:
                continue
            x0, x1 = float(xs[i]) + 1, float(xs[i + 1]) - 1
            w = min(x1 - x0, 24.0)
            cx = (x0 + x1) / 2
            y = float(self.scale(s, 0.0, top, rect.bottom(), rect.top()))
            h = rect.bottom() - y
            col = QColor(d.color)
            if i == hover:
                col = theme.mix(col, QColor(pal.text), 0.25)
            path = QPainterPath()
            rr = min(4.0, w / 2, h)
            path.moveTo(cx - w / 2, rect.bottom())
            path.lineTo(cx - w / 2, y + rr)
            path.quadTo(cx - w / 2, y, cx - w / 2 + rr, y)
            path.lineTo(cx + w / 2 - rr, y)
            path.quadTo(cx + w / 2, y, cx + w / 2, y + rr)
            path.lineTo(cx + w / 2, rect.bottom())
            path.closeSubpath()
            p.setPen(Qt.PenStyle.NoPen)
            p.setBrush(col)
            p.drawPath(path)
        # x ticks
        p.setFont(theme.font(8.5, tabular=True))
        for v in nice_ticks(lo, hi, 6):
            x = float(self.scale(v, lo, hi, rect.left(), rect.right()))
            p.setPen(QColor(pal.muted))
            p.drawText(QRectF(x - 30, rect.bottom() + 3, 60, 14), Qt.AlignmentFlag.AlignHCenter | Qt.AlignmentFlag.AlignTop,
                       f"{v:+.0f}".replace("-", "−") if v else "0")
        p.setPen(QColor(pal.muted))
        p.drawText(QRectF(rect.left(), rect.bottom() + 17, rect.width(), 14), Qt.AlignmentFlag.AlignCenter,
                   "← rich      reading against target, %      lean →")
        # markers: hairline plus a label on top, staggered when they crowd
        fm = p.fontMetrics()
        last_right = [-1e9, -1e9, -1e9]
        for v, label in sorted(d.markers):
            if not (lo <= v <= hi):
                continue
            x = float(self.scale(v, lo, hi, rect.left(), rect.right()))
            w = fm.horizontalAdvance(label)
            row = next((k for k in range(3) if x - w / 2 > last_right[k] + 6), 2)
            last_right[row] = x + w / 2
            ty = 2 + 13 * row
            p.setPen(QPen(QColor(pal.text2), 1.0))
            p.drawLine(QPointF(x, ty + 13), QPointF(x, rect.bottom()))
            p.setPen(QColor(pal.text2))
            lx = min(max(x - w / 2, 2), self.width() - w - 2)
            p.drawText(QRectF(lx, ty, w + 2, 13), Qt.AlignmentFlag.AlignLeft | Qt.AlignmentFlag.AlignVCenter, label)
        if hover >= 0 and d.seconds[hover] > 0:
            a, b = d.edges[hover], d.edges[hover + 1]
            title = f"{a:+.0f} to {b:+.0f} %".replace("-", "−")
            self.draw_tip(p, self._mouse, title, [TipRow("Data", f"{d.seconds[hover]:.2f} s", d.color)])


# ---- lambda trace ---------------------------------------------------------------------------------------------------------
@dataclass
class TraceData:
    t: np.ndarray
    lam: np.ndarray
    target: np.ndarray
    used: np.ndarray                # bool: samples that count for the selected cell
    rpm: np.ndarray
    load: np.ndarray
    color: str
    name: str
    caption: str = ""


class TraceChart(Chart):
    """The wideband against its target over the longest pass through the selected cell."""

    margins = (40.0, 26.0, 12.0, 24.0)

    def __init__(self, palette: Palette, parent: Optional[QWidget] = None):
        super().__init__(palette, parent)
        self.data: Optional[TraceData] = None
        self.empty_text = "No pass through this cell"

    def set_data(self, data: Optional[TraceData]) -> None:
        self.data = data
        self.update()

    def paintEvent(self, _e) -> None:
        p = self.begin()
        d = self.data
        if d is None or d.t.size < 3:
            return self.draw_empty(p)
        pal = self.pal
        rect = self.plot_rect()
        fin = np.isfinite(d.lam) & (d.lam > 0.3)
        vals = np.concatenate([d.lam[fin], d.target])
        lo, hi = float(vals.min()), float(vals.max())
        pad = max((hi - lo) * 0.1, 0.02)
        ticks = nice_ticks(lo - pad, hi + pad, 4)
        lo, hi = min(lo - pad, ticks[0]), max(hi + pad, ticks[-1])
        t0, t1 = float(d.t[0]), float(d.t[-1])
        self.draw_y_axis(p, rect, lo, hi, ticks, "λ")
        self.draw_baseline(p, rect)
        xs = self.scale(d.t, t0, t1, rect.left(), rect.right())
        # the stretch that counts for this cell
        if d.used.any():
            runs = np.flatnonzero(np.diff(np.concatenate([[0], d.used.astype(np.int8), [0]])))
            p.setPen(Qt.PenStyle.NoPen)
            p.setBrush(theme.with_alpha(pal.text, 0.07))
            for a, b in zip(runs[0::2], runs[1::2]):
                p.drawRect(QRectF(float(xs[a]), rect.top(), max(float(xs[b - 1] - xs[a]), 2.0), rect.height()))
        self.draw_line(p, xs, self.scale(d.target, lo, hi, rect.bottom(), rect.top()), pal.muted, 2.0)
        lam = np.where(fin, d.lam, np.nan)
        self.draw_line(p, xs, self.scale(lam, lo, hi, rect.bottom(), rect.top()), d.color, 2.0)
        p.setFont(theme.font(8.5, tabular=True))
        for v in nice_ticks(0.0, t1 - t0, 5):
            x = float(self.scale(v, 0.0, t1 - t0, rect.left(), rect.right()))
            p.setPen(QColor(pal.muted))
            p.drawText(QRectF(x - 30, rect.bottom() + 3, 60, 14), Qt.AlignmentFlag.AlignHCenter | Qt.AlignmentFlag.AlignTop,
                       f"{fmt_tick(v)} s")
        self.draw_legend(p, [(f"{d.name} wideband", d.color, "line"), ("Target", pal.muted, "line"),
                             ("counted for this cell", theme.with_alpha(pal.text, 0.22).name(QColor.NameFormat.HexArgb), "bar")])
        if self._mouse is not None and rect.adjusted(-2, -2, 2, 2).contains(self._mouse):
            i = int(np.clip(np.searchsorted(xs, self._mouse.x()), 0, d.t.size - 1))
            p.setPen(QPen(QColor(pal.axis), 1.0))
            p.drawLine(QPointF(float(xs[i]), rect.top()), QPointF(float(xs[i]), rect.bottom()))
            rows = [TipRow("Wideband", f"{d.lam[i]:.3f}", d.color), TipRow("Target", f"{d.target[i]:.3f}", pal.muted),
                    TipRow("RPM", f"{d.rpm[i]:.0f}"), TipRow("Load", f"{d.load[i]:.1f}")]
            self.draw_tip(p, QPointF(float(xs[i]), self._mouse.y()), f"{d.t[i] - t0:.2f} s", rows)


# ---- reading against crank angle ------------------------------------------------------------------------------------------
@dataclass
class FoldSeries:
    name: str
    color: str
    values: np.ndarray              # percent against the reading's own average per bin (+ lean), NaN = no data
    swing: float                    # fitted once-per-cycle swing, plus and minus percent (NaN = not known)


@dataclass
class FoldData:
    edges: np.ndarray               # bin edges in crank degrees, 0..720
    series: List[FoldSeries]


class FoldChart(Chart):
    """One cell's wideband readings laid over the 720 degree engine cycle.

    Under power the gas at the sensor is the same all through the cycle and the line is flat.  With reversion the
    sensor sees exhaust during the pulse and something else between pulses, and the line swings once per cycle."""

    margins = (46.0, 26.0, 14.0, 40.0)

    def __init__(self, palette: Palette, parent: Optional[QWidget] = None):
        super().__init__(palette, parent)
        self.data: Optional[FoldData] = None
        self.empty_text = "Select a cell to see its readings against crank angle"

    def set_data(self, data: Optional[FoldData], empty_text: str = "") -> None:
        self.data = data
        if empty_text:
            self.empty_text = empty_text
        self.update()

    def paintEvent(self, _e) -> None:
        p = self.begin()
        d = self.data
        if d is None or not d.series:
            return self.draw_empty(p)
        pal = self.pal
        rect = self.plot_rect()
        allv = np.concatenate([s.values[np.isfinite(s.values)] for s in d.series])
        top = max(float(np.abs(allv).max()) * 1.15 if allv.size else 1.0, 2.0)
        ticks = [t for t in nice_ticks(-top, top, 4)]
        lo, hi = min(-top, ticks[0]), max(top, ticks[-1])
        self.draw_y_axis(p, rect, lo, hi, ticks, "%")
        y0 = float(self.scale(0.0, lo, hi, rect.bottom(), rect.top()))
        p.setPen(QPen(QColor(pal.axis), 1.0))
        p.drawLine(QPointF(rect.left(), y0), QPointF(rect.right(), y0))
        centres = (d.edges[:-1] + d.edges[1:]) / 2.0
        xs = self.scale(centres, 0.0, 720.0, rect.left(), rect.right())
        p.setFont(theme.font(8.5, tabular=True))
        for v in (0, 180, 360, 540, 720):
            x = float(self.scale(v, 0.0, 720.0, rect.left(), rect.right()))
            p.setPen(QColor(pal.muted))
            p.drawText(QRectF(x - 30, rect.bottom() + 3, 60, 14), Qt.AlignmentFlag.AlignHCenter | Qt.AlignmentFlag.AlignTop,
                       f"{v}°")
        p.setPen(QColor(pal.muted))
        p.drawText(QRectF(rect.left(), rect.bottom() + 19, rect.width(), 14), Qt.AlignmentFlag.AlignCenter,
                   "crank angle within the 720° cycle  (up = leaner than the cell's average, down = richer)")
        for s in d.series:
            ys = self.scale(s.values, lo, hi, rect.bottom(), rect.top())
            fin = np.isfinite(s.values)
            # a gap in the data breaks the line instead of being bridged
            run: List[int] = []
            for i in range(len(xs) + 1):
                if i < len(xs) and fin[i]:
                    run.append(i)
                    continue
                if len(run) >= 2:
                    self.draw_line(p, xs[run], ys[run], s.color, 2.0)
                run = []
            for i in np.flatnonzero(fin):
                self.draw_dot(p, float(xs[i]), float(ys[i]), s.color, 3.0)
        legend = []
        for s in d.series:
            text = s.name if not math.isfinite(s.swing) else f"{s.name}: swing ±{s.swing:.1f} %"
            legend.append((text, s.color, "line"))
        self.draw_legend(p, legend)
        if self._mouse is not None and rect.adjusted(-2, -2, 2, 2).contains(self._mouse):
            i = int(np.clip((self._mouse.x() - rect.left()) / rect.width() * len(centres), 0, len(centres) - 1))
            p.setPen(QPen(QColor(pal.axis), 1.0))
            p.drawLine(QPointF(float(xs[i]), rect.top()), QPointF(float(xs[i]), rect.bottom()))
            rows = [TipRow(s.name, (f"{s.values[i]:+.1f} %".replace("-", "−") if math.isfinite(s.values[i]) else "no data"), s.color)
                    for s in d.series]
            self.draw_tip(p, QPointF(float(xs[i]), self._mouse.y()), f"{d.edges[i]:.0f}° to {d.edges[i + 1]:.0f}°", rows)


# ---- replay timeline ------------------------------------------------------------------------------------------------------
@dataclass
class TimelineData:
    tau: np.ndarray                 # replay seconds, pauses removed
    rpm: np.ndarray
    used: np.ndarray                # bool
    breaks: List[float] = field(default_factory=list)       # replay times where a new log or recording starts
    labels: List[Tuple[float, str]] = field(default_factory=list)


class Timeline(Chart):
    """Engine speed over the recording with the usable stretches marked; click or drag to move the playhead."""

    seek = Signal(float)
    margins = (46.0, 8.0, 14.0, 30.0)

    def __init__(self, palette: Palette, parent: Optional[QWidget] = None):
        super().__init__(palette, parent)
        self.data: Optional[TimelineData] = None
        self.position = 0.0
        self.empty_text = "Load logs to replay them"
        self.setMinimumHeight(96)
        self.setCursor(Qt.CursorShape.PointingHandCursor)

    def set_data(self, data: Optional[TimelineData]) -> None:
        self.data = data
        self._env = None
        self.update()

    def set_position(self, tau: float) -> None:
        self.position = tau
        self.update()

    def _envelope(self, width: int):
        d = self.data
        key = (width, d.tau.size)
        if getattr(self, "_env", None) is not None and self._env[0] == key:
            return self._env[1]
        n = max(min(width, d.tau.size), 2)
        edges = np.linspace(0, d.tau.size, n + 1).astype(int)
        lo = np.array([d.rpm[a:b].min() if b > a else np.nan for a, b in zip(edges[:-1], edges[1:])])
        hi = np.array([d.rpm[a:b].max() if b > a else np.nan for a, b in zip(edges[:-1], edges[1:])])
        used = np.array([d.used[a:b].mean() if b > a else 0.0 for a, b in zip(edges[:-1], edges[1:])])
        tau = np.array([d.tau[min(a, d.tau.size - 1)] for a in edges[:-1]])
        self._env = (key, (tau, lo, hi, used))
        return self._env[1]

    def paintEvent(self, _e) -> None:
        p = self.begin()
        d = self.data
        if d is None or d.tau.size < 3:
            return self.draw_empty(p)
        pal = self.pal
        rect = self.plot_rect()
        total = float(d.tau[-1])
        hi = float(np.nanpercentile(d.rpm, 99.8))      # a stray spike must not flatten the whole trace
        ticks = [t for t in nice_ticks(0, hi, 3)]
        top = max(hi, ticks[-1])
        self.draw_y_axis(p, rect, 0.0, top, ticks, "")
        self.draw_baseline(p, rect)
        tau, lo, hi_env, used = self._envelope(int(rect.width()))
        xs = self.scale(tau, 0.0, total, rect.left(), rect.right())
        mid = (lo + hi_env) / 2
        self.draw_line(p, xs, self.scale(mid, 0.0, top, rect.bottom(), rect.top()), pal.text2, 1.5)
        # usable data: a thin band under the plot
        band_y = rect.bottom() + 5
        p.setPen(Qt.PenStyle.NoPen)
        p.setBrush(QColor(pal.raised))
        p.drawRoundedRect(QRectF(rect.left(), band_y, rect.width(), 5), 2.5, 2.5)
        p.setBrush(QColor(pal.accent))
        w = rect.width() / max(len(xs), 1)
        start = None
        for i, u in enumerate(used):
            if u >= 0.5 and start is None:
                start = i
            if (u < 0.5 or i == len(used) - 1) and start is not None:
                end = i if u < 0.5 else i + 1
                p.drawRect(QRectF(float(xs[start]), band_y, max((end - start) * w, 1.0), 5))
                start = None
        for b in d.breaks:
            x = float(self.scale(b, 0.0, total, rect.left(), rect.right()))
            p.setPen(QPen(QColor(pal.axis), 1.0))
            p.drawLine(QPointF(x, rect.top()), QPointF(x, rect.bottom()))
        p.setFont(theme.font(8.5, tabular=True))
        for v in nice_ticks(0.0, total, 8):
            x = float(self.scale(v, 0.0, total, rect.left(), rect.right()))
            p.setPen(QColor(pal.muted))
            p.drawText(QRectF(x - 30, band_y + 7, 60, 14), Qt.AlignmentFlag.AlignHCenter | Qt.AlignmentFlag.AlignTop,
                       f"{fmt_tick(v)} s")
        p.setPen(QColor(pal.muted))
        fm = p.fontMetrics()
        names = sorted(d.labels)
        for i, (b, label) in enumerate(names):
            # a log's name has the room up to where the next log starts: a longer one is cut with an ellipsis
            x = float(self.scale(b, 0.0, total, rect.left(), rect.right()))
            end = float(self.scale(names[i + 1][0], 0.0, total, rect.left(), rect.right())) if i + 1 < len(names) else rect.right()
            room = max(end - x - 12, 0.0)
            p.drawText(QRectF(x + 5, rect.top(), room, 14), Qt.AlignmentFlag.AlignLeft | Qt.AlignmentFlag.AlignVCenter,
                       fm.elidedText(label, Qt.TextElideMode.ElideRight, int(room)))
        # playhead
        x = float(self.scale(min(max(self.position, 0.0), total), 0.0, total, rect.left(), rect.right()))
        p.setPen(Qt.PenStyle.NoPen)
        p.setBrush(theme.with_alpha(pal.plane, 0.55))
        p.drawRect(QRectF(x, rect.top(), rect.right() - x, rect.height()))
        p.setPen(QPen(QColor(pal.text), 1.5))
        p.drawLine(QPointF(x, rect.top() - 2), QPointF(x, band_y + 5))
        p.setBrush(QColor(pal.text))
        p.setPen(QPen(QColor(pal.surface), 2.0))
        p.drawEllipse(QPointF(x, rect.top() + 1), 5, 5)

    def _seek(self, pos: QPointF) -> None:
        if self.data is None:
            return
        rect = self.plot_rect()
        frac = min(max((pos.x() - rect.left()) / rect.width(), 0.0), 1.0)
        self.seek.emit(frac * float(self.data.tau[-1]))

    def mousePressEvent(self, e) -> None:
        if e.button() == Qt.MouseButton.LeftButton:
            self._seek(e.position())

    def mouseMoveEvent(self, e) -> None:
        if e.buttons() & Qt.MouseButton.LeftButton:
            self._seek(e.position())


# ---- ranked bars: where the recorded time went ------------------------------------------------------------------------
class MeterList(QWidget):
    """Named rows, each a bar and a figure, on one common scale (largest value = full width).

    The label and figure columns are as wide as their texts need.  Rows are 24 px apart when there is room and
    close up to 14 px when there is not (eight rows then fit the lower card at its smallest); shorter than
    that, the list is meant to sit in a scroll area."""

    ROW, ROW_MIN = 24.0, 14.0

    def __init__(self, palette: Palette, parent: Optional[QWidget] = None):
        super().__init__(parent)
        self.pal = palette
        self.rows: List[Tuple[str, float, bool]] = []       # label, value, emphasised
        self.unit = "s"
        self.setMinimumHeight(40)

    def set_palette(self, palette: Palette) -> None:
        self.pal = palette
        self.update()

    def set_rows(self, rows: List[Tuple[str, float, bool]], unit: str = "s") -> None:
        self.rows, self.unit = rows, unit
        self.setMinimumHeight(max(40, int(math.ceil(self.ROW_MIN * len(rows))) + 2))
        self.updateGeometry()
        self.update()

    def sizeHint(self) -> QSize:
        return QSize(400, max(40, int(self.ROW * len(self.rows)) + 2))

    def _figure(self, value: float, total: float) -> str:
        return f"{value:.0f} {self.unit}  {value / total * 100:.0f} %"

    def columns(self) -> Tuple[float, float]:
        """Widths of the label column and of the figure column, measured from the texts they hold."""
        if not self.rows:
            return 0.0, 0.0
        normal, bold = QFontMetricsF(theme.font(9.0)), QFontMetricsF(theme.font(9.0, QFont.Weight.DemiBold))
        figures = QFontMetricsF(theme.font(9.0, tabular=True))
        total = sum(v for _l, v, _e in self.rows) or 1.0
        label_w = max((bold if emph else normal).horizontalAdvance(label) for label, _v, emph in self.rows) + 16.0
        value_w = max(figures.horizontalAdvance(self._figure(v, total)) for _l, v, _e in self.rows) + 6.0
        # a list squeezed very narrow keeps a bar worth looking at: the labels give way (they are then elided)
        return min(label_w, max(self.width() - value_w - 8.0 - 60.0, 60.0)), value_w

    def paintEvent(self, _e) -> None:
        if not self.rows:
            return
        pal = self.pal
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        total = sum(v for _l, v, _e2 in self.rows) or 1.0
        top = max(v for _l, v, _e2 in self.rows) or 1.0
        label_w, value_w = self.columns()
        bar_x = label_w
        bar_w = max(self.width() - label_w - value_w - 8, 20)
        pitch = min(self.ROW, max((self.height() - 2.0) / len(self.rows), self.ROW_MIN))
        mid = 1.0 + pitch / 2                  # the middle of the first row; text and bar are centred on it
        for label, value, emph in self.rows:
            p.setFont(theme.font(9.0, QFont.Weight.DemiBold if emph else QFont.Weight.Normal))
            p.setPen(QColor(pal.text if emph else pal.text2))
            p.drawText(QRectF(0, mid - 10, label_w - 10, 20), Qt.AlignmentFlag.AlignLeft | Qt.AlignmentFlag.AlignVCenter,
                       p.fontMetrics().elidedText(label, Qt.TextElideMode.ElideRight, int(label_w - 10)))
            p.setPen(Qt.PenStyle.NoPen)
            p.setBrush(QColor(pal.raised))
            p.drawRoundedRect(QRectF(bar_x, mid - 4, bar_w, 8), 4, 4)
            p.setBrush(QColor(pal.accent if emph else pal.muted))
            p.drawRoundedRect(QRectF(bar_x, mid - 4, max(bar_w * value / top, 2.0), 8), 4, 4)
            p.setFont(theme.font(9.0, tabular=True))
            p.setPen(QColor(pal.text if emph else pal.text2))
            p.drawText(QRectF(bar_x + bar_w + 8, mid - 10, value_w, 20), Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter,
                       self._figure(value, total))
            mid += pitch
