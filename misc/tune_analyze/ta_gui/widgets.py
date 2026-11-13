"""Small building blocks: cards, segmented controls, stat tiles, status pills, toasts."""
from __future__ import annotations

from html import escape
from typing import List, Optional, Sequence, Tuple

from PySide6.QtCore import QEvent, QPoint, QRectF, QSize, Qt, QTimer, Signal
from PySide6.QtGui import QColor, QFont, QFontMetrics, QFontMetricsF, QIcon, QPainter, QPixmap, QTextLayout
from PySide6.QtWidgets import (QButtonGroup, QFrame, QHBoxLayout, QLabel, QPushButton, QScrollArea, QSizePolicy,
                               QVBoxLayout, QWidget)

from . import theme
from .table import draw_status_glyph
from .theme import Palette
from .views import status_color


def label(text: str = "", role: str = "", wrap: bool = False) -> QLabel:
    lb = QLabel(text)
    if role:
        lb.setProperty("role", role)
    if role == "chip":
        lb.setFixedHeight(24)
        lb.setSizePolicy(QSizePolicy.Policy.Maximum, QSizePolicy.Policy.Fixed)
    lb.setWordWrap(wrap)
    if wrap:
        lb.setTextInteractionFlags(Qt.TextInteractionFlag.TextSelectableByMouse)
    return lb


class ElideLabel(QLabel):
    """A one-line label that gives way when the window is narrow instead of forcing it wider.

    When its text does not fit it is shortened with an ellipsis and the whole text goes into the tooltip, so
    nothing is cut without a mark.  ``least`` is a text that must always fit (the label's smallest width)."""

    def __init__(self, text: str = "", role: str = "", mode: Qt.TextElideMode = Qt.TextElideMode.ElideRight,
                 least: str = "", parent: Optional[QWidget] = None):
        super().__init__(parent)
        self._full, self._mode, self._least, self._detail, self._tail = "", mode, least, "", ""
        self.setTextFormat(Qt.TextFormat.PlainText)
        if role:
            self.setProperty("role", role)
        self.setText(text)

    # ---- the text as it was set; what is painted may be shorter ---------------------------------------------------
    def text(self) -> str:
        return self._full

    def shown_text(self) -> str:
        return QLabel.text(self)

    def is_cut(self) -> bool:
        return QLabel.text(self) != self._full

    def setText(self, text: str) -> None:
        self._full = text
        self._fit()
        self.updateGeometry()

    def set_detail(self, text: str) -> None:
        """More about the label, for its tooltip.  When the text is cut, the whole text comes first."""
        self._detail = text
        self._fit()

    def set_tail(self, tail: str) -> None:
        """The ending of the text that stays whole when the text has to be shortened: what comes before it gives
        way instead.  (Empty: the text is shortened where the label's mode says.)"""
        self._tail = tail
        self._fit()

    # ---- size -------------------------------------------------------------------------------------------------
    def _measure(self, text: str) -> int:
        """The width QLabel itself reckons for a text."""
        self.ensurePolished()
        return self.fontMetrics().boundingRect(0, 0, 8000, 2000, int(Qt.AlignmentFlag.AlignLeft), text).width()

    def _extra(self) -> int:
        """Margins, padding and frame around the text, taken from what QLabel asks for the text it shows now."""
        return QLabel.sizeHint(self).width() - self._measure(QLabel.text(self))

    def sizeHint(self) -> QSize:
        return QSize(self._measure(self._full) + self._extra(), QLabel.sizeHint(self).height())

    def minimumSizeHint(self) -> QSize:
        # the same whatever the text is at the moment, so the window's smallest width does not move with it
        least = self._measure(self._least) + 2 + self._extra() if self._least else 0
        return QSize(least, QLabel.minimumSizeHint(self).height())

    def _fit(self) -> None:
        if getattr(self, "_full", None) is None:
            return
        room = self.width() - self._extra()
        shown = self._full
        if self._measure(self._full) > room:
            tail = self._tail if self._tail and self._full.endswith(self._tail) and self._full != self._tail else ""
            head_room = room - 1 - self._measure(tail) if tail else 0
            if tail and head_room >= self._measure("abc\u2026"):
                head = self._full[:-len(tail)]
                shown = self.fontMetrics().elidedText(head, Qt.TextElideMode.ElideRight, head_room) + tail
            else:
                shown = self.fontMetrics().elidedText(self._full, self._mode, max(room - 1, 0))
        if shown != QLabel.text(self):
            QLabel.setText(self, shown)
        tip = self._detail
        if shown != self._full:
            tip = self._full + ("\n" + self._detail if self._detail else "")
        if tip != self.toolTip():
            self.setToolTip(tip)

    def resizeEvent(self, e) -> None:
        super().resizeEvent(e)
        self._fit()

    def changeEvent(self, e) -> None:
        super().changeEvent(e)
        if e.type() in (QEvent.Type.FontChange, QEvent.Type.StyleChange):
            self._fit()


def chip(text: str = "", shrink: bool = False, mode: Qt.TextElideMode = Qt.TextElideMode.ElideRight,
         least: str = "") -> QLabel:
    lb = ElideLabel(text, mode=mode, least=least) if shrink else QLabel(text)
    lb.setProperty("role", "chip")
    lb.setFixedHeight(24)
    lb.setSizePolicy(QSizePolicy.Policy.Maximum, QSizePolicy.Policy.Fixed)
    return lb


def button(text: str, kind: str = "", tip: str = "") -> QPushButton:
    b = QPushButton(text)
    if kind:
        b.setProperty("kind", kind)
    if tip:
        b.setToolTip(tip)
    b.setCursor(Qt.CursorShape.PointingHandCursor)
    return b


class Card(QFrame):
    """A surface with a hairline border; children go into ``self.body``."""

    def __init__(self, title: str = "", parent: Optional[QWidget] = None, margins: Tuple[int, int, int, int] = (14, 12, 14, 12)):
        super().__init__(parent)
        self.setObjectName("card")
        self.setAttribute(Qt.WidgetAttribute.WA_StyledBackground, True)
        self.body = QVBoxLayout(self)
        self.body.setContentsMargins(*margins)
        self.body.setSpacing(8)
        self.title = None
        if title:
            self.title = label(title, "h2")
            self.body.addWidget(self.title)


class Segmented(QWidget):
    """One choice out of a few, as a row of flat buttons."""

    changed = Signal(str)

    def __init__(self, options: Sequence[Tuple[str, str, str]], parent: Optional[QWidget] = None):
        """options: (key, text, tooltip)"""
        super().__init__(parent)
        self.setObjectName("segbar")
        self.setAttribute(Qt.WidgetAttribute.WA_StyledBackground, True)
        lay = QHBoxLayout(self)
        lay.setContentsMargins(3, 3, 3, 3)
        lay.setSpacing(2)
        self.group = QButtonGroup(self)
        self.group.setExclusive(True)
        self.buttons = {}
        bold = QFontMetrics(theme.font(9.5, QFont.Weight.DemiBold))
        for key, text, tip in options:
            b = button(text, "seg", tip)
            b.setCheckable(True)
            # The checked state is bold: leave room for it (the style pads 12 px on each side).  No wider than
            # that: the row with the cylinders and the eight views must leave the replay badge its room.
            b.setMinimumWidth(bold.horizontalAdvance(text) + 24)
            self.group.addButton(b)
            lay.addWidget(b)
            self.buttons[key] = b
            b.clicked.connect(lambda _checked=False, k=key: self.changed.emit(k))
        self.setSizePolicy(QSizePolicy.Policy.Maximum, QSizePolicy.Policy.Fixed)

    def set_current(self, key: str) -> None:
        if key in self.buttons:
            self.buttons[key].setChecked(True)

    def current(self) -> Optional[str]:
        return next((k for k, b in self.buttons.items() if b.isChecked()), None)

    def set_enabled_keys(self, keys: Sequence[str]) -> None:
        for k, b in self.buttons.items():
            b.setEnabled(k in keys)


class StatTile(QWidget):
    """A caption, a value and an optional note underneath."""

    def __init__(self, caption: str, parent: Optional[QWidget] = None):
        super().__init__(parent)
        lay = QVBoxLayout(self)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.setSpacing(0)
        self.caption = label(caption, "caption")
        self.value = label("–", "value")
        self.note = label("", "caption")
        self.note.setWordWrap(True)
        for w in (self.caption, self.value, self.note):
            lay.addWidget(w)

    def set(self, value: str, note: str = "") -> None:
        self.value.setText(value)
        self.note.setText(note)


class StatusPill(QWidget):
    """A cell's state as a mark plus words on a tinted capsule."""

    def __init__(self, palette: Palette, parent: Optional[QWidget] = None):
        super().__init__(parent)
        self.pal = palette
        self.status = 0
        self.text = ""
        self.setFixedHeight(24)
        self.setSizePolicy(QSizePolicy.Policy.Fixed, QSizePolicy.Policy.Fixed)

    def set_palette(self, palette: Palette) -> None:
        self.pal = palette
        self.update()

    def set(self, status: int, text: str) -> None:
        self.status, self.text = status, text
        fm = self.fontMetrics()
        self.setFixedWidth(fm.horizontalAdvance(text) + 46)
        self.update()

    def paintEvent(self, _e) -> None:
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        col = status_color(self.pal, self.status) if self.status else QColor(self.pal.muted)
        tint = QColor(col)
        tint.setAlphaF(0.20)
        p.setPen(Qt.PenStyle.NoPen)
        p.setBrush(tint)
        p.drawRoundedRect(QRectF(0, 0, self.width(), self.height()), 12, 12)
        if self.status:
            mark = theme.mix(col, QColor(self.pal.text), 0.35)
            draw_status_glyph(p, self.status, QRectF(11, 8, 8, 8), mark)
        p.setPen(QColor(self.pal.text))
        p.setFont(theme.font(9.0, QFont.Weight.DemiBold))
        p.drawText(QRectF(26 if self.status else 12, 0, self.width() - 30, self.height()),
                   Qt.AlignmentFlag.AlignVCenter | Qt.AlignmentFlag.AlignLeft, self.text)


class Dot(QWidget):
    """A colour key: a small filled circle."""

    def __init__(self, color: str, parent: Optional[QWidget] = None):
        super().__init__(parent)
        self.color = color
        self.setFixedSize(10, 10)

    def set_color(self, color: str) -> None:
        self.color = color
        self.update()

    def paintEvent(self, _e) -> None:
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        p.setPen(Qt.PenStyle.NoPen)
        p.setBrush(QColor(self.color))
        p.drawEllipse(QRectF(1, 1, 8, 8))


class VerdictLine(QWidget):
    """One cylinder's verdict: its name in bold, then the counts.  The counts give way when the window is narrow
    (cut with an ellipsis, whole in the tooltip), so a long verdict never sets the window's smallest width."""

    def __init__(self, parent: Optional[QWidget] = None):
        super().__init__(parent)
        lay = QHBoxLayout(self)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.setSpacing(9)
        self.name = QLabel()
        self.rest = ElideLabel()
        lay.addWidget(self.name)
        lay.addWidget(self.rest, 1)
        self._name = ""

    def set(self, name: str, rest: str) -> None:
        self._name = name
        self.name.setText(f"<b>{escape(name)}</b>")
        self.rest.setText(rest)

    def text(self) -> str:
        return f"<b>{self._name}</b> &nbsp; {self.rest.text()}"


class NotesStrip(QWidget):
    """What a reader should know about the result, under the verdict.

    It shows as many notes as fit in the room it gets (one line at least, two when the window allows), says how
    many more there are, and gives all of them in its tooltip and, after a click, in a list whose text can be
    copied.  Its height never depends on its width in a way the layout cannot see: a wrapped label here once
    took three lines where the window had planned for one, and the table below ended up under its own legend."""

    SEP = "   •   "
    LINES = 2

    def __init__(self, palette: Palette, parent: Optional[QWidget] = None):
        super().__init__(parent)
        self.pal = palette
        self.setObjectName("notes")
        self._notes: List[str] = []
        self._lines: List[str] = []
        self._hidden = 0
        self._wanted = 1
        self._popup: Optional[QFrame] = None
        self.setSizePolicy(QSizePolicy.Policy.Expanding, QSizePolicy.Policy.Maximum)
        self.setCursor(Qt.CursorShape.PointingHandCursor)
        self.setFocusPolicy(Qt.FocusPolicy.TabFocus)

    def set_palette(self, palette: Palette) -> None:
        self.pal = palette
        self.update()

    # ---- content ------------------------------------------------------------------------------------------------
    def set_notes(self, notes: Sequence[str]) -> None:
        notes = [n for n in notes if n]
        if notes == self._notes:                # set again on every refresh, also 25 times a second in a replay
            return
        self._notes = notes
        self.setToolTip(self.all_html())
        self._relayout()
        self.updateGeometry()
        self.update()

    def notes(self) -> List[str]:
        return list(self._notes)

    def text(self) -> str:
        """What the strip shows right now."""
        return " ".join(line.strip() for line in self._lines)

    def hidden_count(self) -> int:
        """Notes that are not on the strip (they are in the tooltip and in the list a click opens)."""
        return self._hidden

    def all_html(self) -> str:
        if not self._notes:
            return ""
        return "<html>" + "".join(f"<p style='margin: 3px 0'>• {escape(n, quote=False)}</p>" for n in self._notes) + "</html>"

    # ---- fitting ------------------------------------------------------------------------------------------------
    @staticmethod
    def _font() -> QFont:
        return theme.font(8.5)

    def _line_height(self) -> int:
        return QFontMetrics(self._font()).lineSpacing()

    def _wrap(self, text: str, width: float) -> List[str]:
        layout = QTextLayout(text, self._font())
        layout.beginLayout()
        lines: List[str] = []
        while True:
            line = layout.createLine()
            if not line.isValid():
                break
            line.setLineWidth(width)
            lines.append(text[line.textStart():line.textStart() + line.textLength()])
        layout.endLayout()
        return lines

    def _fit(self, width: float, max_lines: int) -> Tuple[List[str], int]:
        """The lines to show in ``max_lines`` lines of ``width``, and how many notes are left out."""
        n = len(self._notes)
        if n == 0:
            return [], 0
        for k in range(n, 0, -1):
            more = f"   (+{n - k} more: click to read all)" if k < n else ""
            lines = self._wrap(self.SEP.join(self._notes[:k]) + more, width)
            if len(lines) <= max_lines:
                return lines, n - k
        # not even the first note fits: cut it with an ellipsis and keep the pointer to the rest
        more = f"   (+{n - 1} more: click to read all)" if n > 1 else "   (click to read it all)"
        lines = self._wrap(self._notes[0], width)
        fm = QFontMetricsF(self._font())
        rest = "".join(lines[max_lines - 1:])
        last = fm.elidedText(rest, Qt.TextElideMode.ElideRight, max(width - fm.horizontalAdvance(more) - 2, 20)) + more
        return lines[:max_lines - 1] + [last], n - 1

    def _relayout(self) -> None:
        width = float(max(self.width(), 80))
        line_h = self._line_height()
        wanted = max(1, len(self._fit(width, self.LINES)[0]))
        room = self.LINES if self.height() <= 0 else max(1, min(self.LINES, (self.height() + 2) // line_h))
        self._lines, self._hidden = self._fit(width, room)
        if wanted != self._wanted:
            self._wanted = wanted
            self.updateGeometry()

    def sizeHint(self) -> QSize:
        return QSize(400, self._wanted * self._line_height())

    def minimumSizeHint(self) -> QSize:
        return QSize(0, self._line_height())

    def resizeEvent(self, e) -> None:
        super().resizeEvent(e)
        self._relayout()

    def paintEvent(self, _e) -> None:
        p = QPainter(self)
        p.setRenderHint(QPainter.RenderHint.TextAntialiasing)
        p.setFont(self._font())
        p.setPen(QColor(self.pal.muted))
        line_h = self._line_height()
        for i, line in enumerate(self._lines):
            p.drawText(QRectF(0, i * line_h, self.width(), line_h),
                       int(Qt.AlignmentFlag.AlignLeft | Qt.AlignmentFlag.AlignVCenter | Qt.TextFlag.TextSingleLine), line)

    # ---- the whole list ---------------------------------------------------------------------------------------------
    def make_popup(self) -> QFrame:
        """All the notes, one under the other, in a small window that closes with a click elsewhere."""
        pop = QFrame(self.window(), Qt.WindowType.Popup)
        pop.setObjectName("notesPopup")
        pop.setAttribute(Qt.WidgetAttribute.WA_StyledBackground, True)
        pop.setAttribute(Qt.WidgetAttribute.WA_DeleteOnClose, True)
        lay = QVBoxLayout(pop)
        lay.setContentsMargins(16, 12, 8, 12)
        lay.setSpacing(6)
        lay.addWidget(label(f"Notes ({len(self._notes)})", "h2"))
        body = label(self.all_html(), "secondary", wrap=True)
        body.setTextFormat(Qt.TextFormat.RichText)
        body.setAlignment(Qt.AlignmentFlag.AlignLeft | Qt.AlignmentFlag.AlignTop)
        width = int(min(max(self.width(), 480), 900))
        scroll = QScrollArea()
        scroll.setWidgetResizable(True)
        scroll.setFrameShape(QFrame.Shape.NoFrame)
        scroll.setHorizontalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
        holder = QWidget()
        hl = QVBoxLayout(holder)
        hl.setContentsMargins(0, 0, 10, 0)
        hl.addWidget(body)
        hl.addStretch(1)
        scroll.setWidget(holder)
        scroll.viewport().setAutoFillBackground(False)
        holder.setAutoFillBackground(False)
        lay.addWidget(scroll, 1)
        need = body.heightForWidth(width - 16 - 8 - 10) + 4
        pop.setFixedWidth(width)
        pop.setFixedHeight(int(min(need, 420) + 12 + 12 + 6 + 26))
        pop.body = body
        return pop

    def show_all(self) -> None:
        if not self._notes:
            return
        self._popup = self.make_popup()
        self._popup.move(self.mapToGlobal(QPoint(0, self.height() + 6)))
        self._popup.show()

    def mousePressEvent(self, e) -> None:
        if e.button() == Qt.MouseButton.LeftButton:
            self.show_all()

    def keyPressEvent(self, e) -> None:
        if e.key() in (Qt.Key.Key_Return, Qt.Key.Key_Enter):       # Space is the window's key for the replay
            self.show_all()
        else:
            super().keyPressEvent(e)


class Toast(QLabel):
    """A short message that fades by itself.  A long one wraps instead of running off both ends of the window."""

    def __init__(self, parent: QWidget):
        super().__init__(parent)
        self.setProperty("role", "toast")
        self.setTextFormat(Qt.TextFormat.PlainText)
        self.hide()
        self._timer = QTimer(self)
        self._timer.setSingleShot(True)
        self._timer.timeout.connect(self.hide)

    def say(self, text: str, ms: int = 0) -> None:
        """Show ``text``; ``ms`` = 0 gives it the time its length needs to be read."""
        par = self.parentWidget()
        room = max(par.width() - 160, 240)
        self.setWordWrap(False)
        self.setText(text)
        self.adjustSize()
        if self.width() > room:
            self.setWordWrap(True)
            self.resize(room, self.heightForWidth(room))
        self.move((par.width() - self.width()) // 2, par.height() - self.height() - 18)
        self.show()
        self.raise_()
        self._timer.start(ms or int(min(15000, 4500 + 45 * max(len(text) - 60, 0))))

    def mousePressEvent(self, _e) -> None:
        # a long message stays up to 15 s and lies over the bottom of the window: a click puts it away
        self._timer.stop()
        self.hide()


def app_icon() -> QIcon:
    """Nine heat-map cells on a dark tile, drawn here so the app needs no image files."""
    icon = QIcon()
    for size in (16, 24, 32, 48, 64, 128, 256):
        pm = QPixmap(size, size)
        pm.fill(Qt.GlobalColor.transparent)
        p = QPainter(pm)
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        p.setPen(Qt.PenStyle.NoPen)
        p.setBrush(QColor("#1a1a19"))
        p.drawRoundedRect(QRectF(0, 0, size, size), size * 0.22, size * 0.22)
        colors = ["#184f95", "#3987e5", "#86b6ef", "#3987e5", "#383835", "#e66767", "#86b6ef", "#e66767", "#d03b3b"]
        pad, gap = size * 0.17, size * 0.045
        cell = (size - 2 * pad - 2 * gap) / 3
        for i, col in enumerate(colors):
            r, c = divmod(i, 3)
            p.setBrush(QColor(col))
            p.drawRoundedRect(QRectF(pad + c * (cell + gap), pad + r * (cell + gap), cell, cell), cell * 0.2, cell * 0.2)
        p.end()
        icon.addPixmap(pm)
    return icon
