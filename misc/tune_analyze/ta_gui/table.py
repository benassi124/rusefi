"""The VE table: a heat-map of cells with a number, a status mark, hover, selection and a replay cursor."""
from __future__ import annotations

from typing import List, Optional, Set, Tuple

import numpy as np
from PySide6.QtCore import QPointF, QRectF, QSize, Qt, Signal
from PySide6.QtGui import QColor, QFont, QFontMetricsF, QPainter, QPainterPath, QPen
from PySide6.QtWidgets import QSizePolicy, QToolTip, QWidget

from ta import analyze as A

from . import theme
from .theme import Palette
from .views import LegendSpec, ViewData, status_fill

Cell = Tuple[int, int]


def draw_status_glyph(p: QPainter, status: int, rect: QRectF, color: QColor) -> None:
    """A small mark that says the cell's state without relying on colour: tick, tilde, bang or diamond."""
    if status == A.UNVISITED:
        return
    pen = QPen(color, max(1.3, rect.width() / 5.5))
    pen.setCapStyle(Qt.PenCapStyle.RoundCap)
    pen.setJoinStyle(Qt.PenJoinStyle.RoundJoin)
    p.setPen(pen)
    p.setBrush(Qt.BrushStyle.NoBrush)
    x, y, w, h = rect.x(), rect.y(), rect.width(), rect.height()
    if status == A.TRUSTED:
        path = QPainterPath(QPointF(x + 0.05 * w, y + 0.55 * h))
        path.lineTo(x + 0.38 * w, y + 0.88 * h)
        path.lineTo(x + 0.95 * w, y + 0.15 * h)
        p.drawPath(path)
    elif status == A.THIN:
        path = QPainterPath(QPointF(x, y + 0.6 * h))
        path.cubicTo(x + 0.3 * w, y + 0.05 * h, x + 0.6 * w, y + 1.0 * h, x + w, y + 0.4 * h)
        p.drawPath(path)
    elif status == A.NOISY:
        p.drawLine(QPointF(x + 0.5 * w, y + 0.05 * h), QPointF(x + 0.5 * w, y + 0.58 * h))
        p.drawPoint(QPointF(x + 0.5 * w, y + 0.95 * h))
    elif status == A.DISAGREE:                  # "not equal"
        p.drawLine(QPointF(x, y + 0.3 * h), QPointF(x + w, y + 0.3 * h))
        p.drawLine(QPointF(x, y + 0.75 * h), QPointF(x + w, y + 0.75 * h))
        p.drawLine(QPointF(x + 0.75 * w, y), QPointF(x + 0.25 * w, y + 1.05 * h))
    else:
        path = QPainterPath(QPointF(x + 0.5 * w, y))
        path.lineTo(x + w, y + 0.5 * h)
        path.lineTo(x + 0.5 * w, y + h)
        path.lineTo(x, y + 0.5 * h)
        path.closeSubpath()
        p.drawPath(path)


class VeTable(QWidget):
    """Shows one :class:`ViewData`.  Rows are drawn highest load on top, like TunerStudio."""

    selectionChanged = Signal()
    contextRequested = Signal(object)        # global QPoint

    def __init__(self, palette: Palette, parent: Optional[QWidget] = None):
        super().__init__(parent)
        self.pal = palette
        self.view: Optional[ViewData] = None
        self.status: Optional[np.ndarray] = None
        self.filled: Optional[np.ndarray] = None
        self.overridden: Set[Cell] = set()
        self.rpm_bins = np.zeros(0)
        self.load_bins = np.zeros(0)
        self.load_units = ""
        self.tips: Optional[np.ndarray] = None
        self._anchor: Optional[Cell] = None
        self._current: Optional[Cell] = None
        self._hover: Optional[Cell] = None
        self._cursor: Optional[Tuple[float, float]] = None
        self._dragging = False
        self.setMouseTracking(True)
        self.setFocusPolicy(Qt.FocusPolicy.StrongFocus)
        self.setSizePolicy(QSizePolicy.Policy.Expanding, QSizePolicy.Policy.Expanding)

    # The smallest size is a hint to the layout, not a hard minimum.  With a hard one the table kept its height
    # when a layout came up short and reached under the legend below it; now its rows get thinner instead.
    # 320 px (18 px a row with 16 load rows) lets the whole window fit a 1920 x 1080 screen at 125 %.
    def minimumSizeHint(self) -> QSize:
        return QSize(760, 320)

    def sizeHint(self) -> QSize:
        return self.minimumSizeHint()

    # ---- data ---------------------------------------------------------------------------------------------------
    def set_palette(self, palette: Palette) -> None:
        self.pal = palette
        self.update()

    def set_axes(self, rpm_bins: np.ndarray, load_bins: np.ndarray, load_units: str) -> None:
        self.rpm_bins, self.load_bins, self.load_units = rpm_bins, load_bins, load_units
        # a selection made in a table of another size points nowhere now
        nr, nc = load_bins.size, rpm_bins.size
        if any(cell is not None and not (0 <= cell[0] < nr and 0 <= cell[1] < nc) for cell in (self._anchor, self._current)):
            self._anchor = self._current = self._hover = None
        self.update()

    def set_view(self, view: Optional[ViewData], status: Optional[np.ndarray], filled: Optional[np.ndarray],
                 overridden: Set[Cell], tips: Optional[np.ndarray]) -> None:
        self.view, self.status, self.filled, self.overridden, self.tips = view, status, filled, overridden, tips
        if view is None:
            self._anchor = self._current = self._hover = None
        self.update()

    def set_cursor(self, pos: Optional[Tuple[float, float]]) -> None:
        """Replay marker at a fractional (row, column) position, or None."""
        self._cursor = pos
        self.update()

    # ---- selection ----------------------------------------------------------------------------------------------
    def selected_cells(self) -> List[Cell]:
        if self._anchor is None or self._current is None:
            return []
        r0, r1 = sorted((self._anchor[0], self._current[0]))
        c0, c1 = sorted((self._anchor[1], self._current[1]))
        return [(r, c) for r in range(r0, r1 + 1) for c in range(c0, c1 + 1)]

    def current_cell(self) -> Optional[Cell]:
        return self._current

    def select(self, cell: Optional[Cell], extend: bool = False) -> None:
        if cell is None:
            self._anchor = self._current = None
        else:
            self._current = cell
            if not extend or self._anchor is None:
                self._anchor = cell
        self.update()
        self.selectionChanged.emit()

    # ---- geometry -----------------------------------------------------------------------------------------------
    def _shape(self) -> Tuple[int, int]:
        return (self.load_bins.size, self.rpm_bins.size)

    def _grid(self) -> Tuple[float, float, float, float]:
        """left, top, cell width, cell height"""
        nr, nc = self._shape()
        left, top = 50.0, 26.0
        cw = (self.width() - left - 2) / max(nc, 1)
        ch = (self.height() - top - 2) / max(nr, 1)
        return left, top, cw, ch

    def _cell_rect(self, r: int, c: int) -> QRectF:
        left, top, cw, ch = self._grid()
        nr, _ = self._shape()
        return QRectF(left + c * cw, top + (nr - 1 - r) * ch, cw, ch)

    def _cell_at(self, pos: QPointF) -> Optional[Cell]:
        left, top, cw, ch = self._grid()
        nr, nc = self._shape()
        if nr == 0 or nc == 0 or pos.x() < left or pos.y() < top:
            return None
        c = int((pos.x() - left) / cw)
        row_from_top = int((pos.y() - top) / ch)
        if 0 <= c < nc and 0 <= row_from_top < nr:
            return nr - 1 - row_from_top, c
        return None

    # ---- painting -----------------------------------------------------------------------------------------------
    def paintEvent(self, _event) -> None:
        pal = self.pal
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        p.setRenderHint(QPainter.RenderHint.TextAntialiasing)
        nr, nc = self._shape()
        if nr == 0 or nc == 0:
            return
        left, top, cw, ch = self._grid()
        head = theme.font(8.5, QFont.Weight.Normal, tabular=True)
        p.setFont(head)
        cur = self._current
        for c in range(nc):
            p.setPen(QColor(pal.text if cur and cur[1] == c else pal.muted))
            p.drawText(QRectF(left + c * cw, 0, cw, top - 4), Qt.AlignmentFlag.AlignHCenter | Qt.AlignmentFlag.AlignBottom,
                       f"{self.rpm_bins[c]:g}")
        for r in range(nr):
            rect = self._cell_rect(r, 0)
            p.setPen(QColor(pal.text if cur and cur[0] == r else pal.muted))
            p.drawText(QRectF(0, rect.y(), left - 8, ch), Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter,
                       f"{self.load_bins[r]:g}")
        p.setPen(QColor(pal.muted))
        p.drawText(QRectF(0, 0, left - 8, top - 4), Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignBottom,
                   self.load_units or "load")

        size = 9.0 if cw >= 46 else (8.2 if cw >= 40 else 7.4)
        normal = theme.font(size, QFont.Weight.Normal, tabular=True)
        bold = theme.font(size, QFont.Weight.DemiBold, tabular=True)
        glyph = max(5.5, min(8.0, ch * 0.26))
        for r in range(nr):
            for c in range(nc):
                rect = self._cell_rect(r, c).adjusted(1, 1, -1, -1)
                fill = self.view.fill[r, c] if self.view is not None else QColor(pal.unvisited)
                if self._hover == (r, c):
                    fill = theme.mix(fill, QColor(pal.text), 0.14)
                p.setPen(Qt.PenStyle.NoPen)
                p.setBrush(fill)
                p.drawRoundedRect(rect, 3, 3)
                if self.view is None:
                    continue
                ink = theme.ink_on(fill)
                txt = self.view.text[r, c]
                if txt:
                    if self.view.dim[r, c]:
                        ink = theme.mix(ink, fill, 0.55)
                    p.setFont(bold if self.view.emphasis[r, c] else normal)
                    p.setPen(ink)
                    p.drawText(rect, Qt.AlignmentFlag.AlignCenter, txt)
                if self.status is not None:
                    st = int(self.status[r, c])
                    mark = theme.ink_on(fill)
                    mark.setAlphaF(0.85)
                    draw_status_glyph(p, st, QRectF(rect.x() + 3, rect.y() + 3, glyph, glyph), mark)
                if (r, c) in self.overridden:
                    tri = QPainterPath(QPointF(rect.right() - 8, rect.top()))
                    tri.lineTo(rect.right(), rect.top())
                    tri.lineTo(rect.right(), rect.top() + 8)
                    tri.closeSubpath()
                    p.setPen(Qt.PenStyle.NoPen)
                    p.setBrush(theme.ink_on(fill))
                    p.drawPath(tri)

        sel = self.selected_cells()
        if sel:
            r0, r1 = min(r for r, _ in sel), max(r for r, _ in sel)
            c0, c1 = min(c for _, c in sel), max(c for _, c in sel)
            box = self._cell_rect(r1, c0).united(self._cell_rect(r0, c1))
            pen = QPen(QColor(pal.text), 2.0)
            p.setPen(pen)
            p.setBrush(Qt.BrushStyle.NoBrush)
            p.drawRoundedRect(box.adjusted(0, 0, 0, 0), 4, 4)
        if self._cursor is not None:
            rf, cf = self._cursor
            x = left + (cf + 0.5) * cw
            y = top + (nr - 1 - rf + 0.5) * ch
            p.setPen(QPen(theme.with_alpha(pal.text, 0.35), 1.0))
            p.drawLine(QPointF(x, top), QPointF(x, top + nr * ch))
            p.drawLine(QPointF(left, y), QPointF(left + nc * cw, y))
            p.setPen(QPen(QColor(pal.surface), 2.0))
            p.setBrush(QColor(pal.text))
            p.drawEllipse(QPointF(x, y), 6.0, 6.0)

    # ---- interaction --------------------------------------------------------------------------------------------
    def mousePressEvent(self, e) -> None:
        cell = self._cell_at(e.position())
        if e.button() == Qt.MouseButton.LeftButton:
            self.setFocus()
            self.select(cell, extend=bool(e.modifiers() & Qt.KeyboardModifier.ShiftModifier))
            self._dragging = cell is not None
        elif e.button() == Qt.MouseButton.RightButton and cell is not None:
            if cell not in self.selected_cells():
                self.select(cell)
            self.contextRequested.emit(e.globalPosition().toPoint())

    def mouseMoveEvent(self, e) -> None:
        cell = self._cell_at(e.position())
        if self._dragging and cell is not None and cell != self._current:
            self.select(cell, extend=True)
        if cell != self._hover:
            self._hover = cell
            self.update()
            if cell is not None and self.tips is not None and self.tips[cell]:
                QToolTip.showText(e.globalPosition().toPoint(), self.tips[cell], self)
            else:
                QToolTip.hideText()

    def mouseReleaseEvent(self, _e) -> None:
        self._dragging = False

    def leaveEvent(self, _e) -> None:
        self._hover = None
        self.update()

    def keyPressEvent(self, e) -> None:
        nr, nc = self._shape()
        if self._current is None or nr == 0:
            return super().keyPressEvent(e)
        r, c = self._current
        step = {Qt.Key.Key_Left: (0, -1), Qt.Key.Key_Right: (0, 1), Qt.Key.Key_Up: (1, 0), Qt.Key.Key_Down: (-1, 0)}.get(e.key())
        if step is None:
            return super().keyPressEvent(e)
        cell = (min(max(r + step[0], 0), nr - 1), min(max(c + step[1], 0), nc - 1))
        self.select(cell, extend=bool(e.modifiers() & Qt.KeyboardModifier.ShiftModifier))


class Legend(QWidget):
    """The key under the table: a colour scale or the status swatches, plus the status marks."""

    def __init__(self, palette: Palette, parent: Optional[QWidget] = None):
        super().__init__(parent)
        self.pal = palette
        self.spec: Optional[LegendSpec] = None
        self.setFixedHeight(26)

    def set_palette(self, palette: Palette) -> None:
        self.pal = palette
        self.update()

    def set_spec(self, spec: Optional[LegendSpec]) -> None:
        self.spec = spec
        self._sync_tip()
        self.update()

    def resizeEvent(self, e) -> None:
        super().resizeEvent(e)
        self._sync_tip()

    def _walk(self, p: Optional[QPainter]) -> float:
        """Draw the scale and the marks, or only measure them when there is no painter.  Returns where they end."""
        pal = self.pal
        fm = QFontMetricsF(theme.font(8.5))
        h = self.height()
        x = 50.0
        spec = self.spec
        if spec.kind in ("diverging", "sequential"):
            if p is not None:
                p.setPen(QColor(pal.text2))
                p.drawText(QRectF(x, 0, 400, h), Qt.AlignmentFlag.AlignVCenter | Qt.AlignmentFlag.AlignLeft, spec.low)
            x += fm.horizontalAdvance(spec.low) + 8
            n = len(spec.colors)
            seg = 22.0
            if p is not None:
                for i, col in enumerate(spec.colors):
                    p.setPen(Qt.PenStyle.NoPen)
                    p.setBrush(col)
                    p.drawRoundedRect(QRectF(x + i * seg, h / 2 - 5, seg - 2, 10), 2, 2)
            x += n * seg + 6
            if p is not None:
                p.setPen(QColor(pal.text2))
                p.drawText(QRectF(x, 0, 400, h), Qt.AlignmentFlag.AlignVCenter | Qt.AlignmentFlag.AlignLeft, spec.high)
            x += fm.horizontalAdvance(spec.high) + 22
        marks = spec.items if spec.kind == "status" else [(A.TRUSTED, "trusted"), (A.THIN, "thin data"), (A.NOISY, "unsteady"),
                                                          (A.DISAGREE, "cylinders disagree")]
        for status, label in marks:
            if spec.kind == "status":
                if p is not None:
                    col = status_fill(pal, status)
                    p.setPen(QPen(QColor(pal.border), 1.0) if status == A.UNVISITED else Qt.PenStyle.NoPen)
                    p.setBrush(col)
                    p.drawRoundedRect(QRectF(x, h / 2 - 7, 14, 14), 3, 3)
                    draw_status_glyph(p, status, QRectF(x + 3.5, h / 2 - 3.5, 7, 7), theme.ink_on(col))
                x += 20
            else:
                if p is not None:
                    draw_status_glyph(p, status, QRectF(x, h / 2 - 4, 8, 8), QColor(pal.text2))
                x += 14
            if p is not None:
                p.setPen(QColor(pal.text2))
                p.drawText(QRectF(x, 0, 300, h), Qt.AlignmentFlag.AlignVCenter | Qt.AlignmentFlag.AlignLeft, label)
            x += fm.horizontalAdvance(label) + 16
        return x

    def caption_shown(self) -> str:
        """The caption as it fits beside the marks: whole, or cut with an ellipsis (then the tooltip has all of it)."""
        if self.spec is None or not self.spec.caption:
            return ""
        fm = QFontMetricsF(theme.font(8.5))
        room = max(self.width() - self._walk(None) - 10, 10)
        if fm.horizontalAdvance(self.spec.caption) <= room:
            return self.spec.caption
        return fm.elidedText(self.spec.caption, Qt.TextElideMode.ElideRight, room)

    def _sync_tip(self) -> None:
        full = self.spec.caption if self.spec is not None else ""
        self.setToolTip(full if full and self.caption_shown() != full else "")

    def paintEvent(self, _e) -> None:
        if self.spec is None:
            return
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        p.setFont(theme.font(8.5))
        x = self._walk(p)
        if self.spec.caption:
            p.setPen(QColor(self.pal.muted))
            p.drawText(QRectF(x + 6, 0, max(self.width() - x - 8, 10), self.height()),
                       Qt.AlignmentFlag.AlignVCenter | Qt.AlignmentFlag.AlignRight, self.caption_shown())
