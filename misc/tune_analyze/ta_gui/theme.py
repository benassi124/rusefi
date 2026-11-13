"""Colours, type and the Qt style sheet.

Every colour on screen comes from the two palettes below.  Colour does one job at a time:

* identity  - rear cylinder blue, front cylinder orange (checked for colour-blind separation on both surfaces)
* magnitude - one blue ramp, receding towards the surface at the low end
* polarity  - blue (rich / fuel removed) to red (lean / fuel added) through a neutral grey
* state     - trusted / thin / flagged, always drawn with a glyph and a label, never colour alone
"""
from __future__ import annotations

from dataclasses import dataclass
from typing import Sequence, Tuple

from PySide6.QtGui import QColor, QFont

FONT_FAMILY = "Segoe UI"
_SEQ_BLUE = ["#cde2fb", "#b7d3f6", "#9ec5f4", "#86b6ef", "#6da7ec", "#5598e7", "#3987e5", "#2a78d6", "#256abf",
             "#1c5cab", "#184f95", "#104281", "#0d366b"]          # steps 100 .. 700


@dataclass(frozen=True)
class Palette:
    name: str
    plane: str          # window background
    surface: str        # cards and chart surfaces
    raised: str         # controls resting on a surface
    hover: str
    pressed: str
    border: str
    grid: str
    axis: str
    text: str
    text2: str
    muted: str
    accent: str
    accent_text: str
    rear: str
    front: str
    good: str
    warning: str
    serious: str
    critical: str
    div_mid: str
    div_neg: str        # rich / fuel removed
    div_pos: str        # lean / fuel added
    seq_low_to_high: Tuple[str, ...]
    unvisited: str      # an empty table cell
    shadow: str


DARK = Palette(
    name="dark", plane="#0d0d0d", surface="#1a1a19", raised="#242422", hover="#2c2c2a", pressed="#383835",
    border="#2f2f2d", grid="#2c2c2a", axis="#383835", text="#f0efec", text2="#c3c2b7", muted="#898781",
    accent="#3987e5", accent_text="#ffffff", rear="#3987e5", front="#d95926",
    good="#0ca30c", warning="#fab219", serious="#ec835a", critical="#d03b3b",
    div_mid="#383835", div_neg="#3987e5", div_pos="#e66767",
    seq_low_to_high=tuple(reversed(_SEQ_BLUE)), unvisited="#151514", shadow="#000000")

LIGHT = Palette(
    name="light", plane="#f9f9f7", surface="#fcfcfb", raised="#f3f2ef", hover="#eceae5", pressed="#e1e0d9",
    border="#e1e0d9", grid="#e1e0d9", axis="#c3c2b7", text="#0b0b0b", text2="#52514e", muted="#898781",
    accent="#2a78d6", accent_text="#ffffff", rear="#2a78d6", front="#eb6834",
    good="#0ca30c", warning="#fab219", serious="#ec835a", critical="#d03b3b",
    div_mid="#f0efec", div_neg="#2a78d6", div_pos="#e34948",
    seq_low_to_high=tuple(_SEQ_BLUE), unvisited="#f6f5f2", shadow="#00000022")


# ---- colour maths ---------------------------------------------------------------------------------------------------------
def _lin(c: float) -> float:
    c /= 255.0
    return c / 12.92 if c <= 0.04045 else ((c + 0.055) / 1.055) ** 2.4


def luminance(color: QColor) -> float:
    return 0.2126 * _lin(color.red()) + 0.7152 * _lin(color.green()) + 0.0722 * _lin(color.blue())


def ink_on(fill: QColor) -> QColor:
    """White or near-black, whichever reads on the fill."""
    return QColor("#0b0b0b") if luminance(fill) > 0.30 else QColor("#ffffff")


def mix(a: QColor, b: QColor, t: float) -> QColor:
    """Blend in linear light, t = 0 gives a, t = 1 gives b."""
    t = min(max(t, 0.0), 1.0)

    def ch(x: int, y: int) -> int:
        v = _lin(x) * (1 - t) + _lin(y) * t
        v = 12.92 * v if v <= 0.0031308 else 1.055 * v ** (1 / 2.4) - 0.055
        return int(round(min(max(v, 0.0), 1.0) * 255))

    return QColor(ch(a.red(), b.red()), ch(a.green(), b.green()), ch(a.blue(), b.blue()))


def ramp(colors: Sequence[str], t: float) -> QColor:
    """Colour at position t (0..1) along a list of stops."""
    t = min(max(t, 0.0), 1.0)
    pos = t * (len(colors) - 1)
    i = min(int(pos), len(colors) - 2)
    return mix(QColor(colors[i]), QColor(colors[i + 1]), pos - i)


def sequential(p: Palette, t: float) -> QColor:
    return ramp(p.seq_low_to_high, t)


def diverging(p: Palette, v: float, vmax: float) -> QColor:
    """v < 0 towards the rich / removed pole, v > 0 towards the lean / added pole, 0 neutral."""
    if vmax <= 0:
        return QColor(p.div_mid)
    t = min(abs(v) / vmax, 1.0) ** 0.8
    return mix(QColor(p.div_mid), QColor(p.div_pos if v > 0 else p.div_neg), t)


def with_alpha(color: str, alpha: float) -> QColor:
    c = QColor(color)
    c.setAlphaF(alpha)
    return c


# ---- type ---------------------------------------------------------------------------------------------------------------
def font(size: float = 9.5, weight: int = QFont.Weight.Normal, tabular: bool = False) -> QFont:
    f = QFont(FONT_FAMILY)
    f.setPointSizeF(size)
    f.setWeight(QFont.Weight(weight))
    f.setStyleStrategy(QFont.StyleStrategy.PreferAntialias)
    if tabular:
        f.setFeature(QFont.Tag("tnum"), 1)
    return f


# ---- style sheet ----------------------------------------------------------------------------------------------------------
def stylesheet(p: Palette) -> str:
    return f"""
* {{ font-family: "{FONT_FAMILY}"; font-size: 9.5pt; color: {p.text}; outline: 0; }}
QMainWindow, QDialog, #plane {{ background: {p.plane}; }}
QWidget#card {{ background: {p.surface}; border: 1px solid {p.border}; border-radius: 10px; }}
QLabel {{ background: transparent; }}
QLabel[role="title"] {{ font-size: 13pt; font-weight: 600; }}
QLabel[role="h2"] {{ font-size: 10.5pt; font-weight: 600; }}
QLabel[role="caption"] {{ color: {p.muted}; font-size: 8.5pt; }}
QLabel[role="secondary"] {{ color: {p.text2}; }}
QLabel[role="value"] {{ font-size: 15pt; font-weight: 600; }}
QLabel[role="chip"] {{ background: {p.raised}; border: 0; border-radius: 12px; padding: 0 12px; color: {p.text2};
    font-size: 9pt; }}
QLabel[role="toast"] {{ background: {p.raised}; border: 1px solid {p.axis}; border-radius: 10px; padding: 6px 14px;
    color: {p.text}; font-size: 9pt; }}
QWidget#notes {{ font-size: 8.5pt; }}
QFrame#notesPopup {{ background: {p.surface}; border: 1px solid {p.axis}; }}

QPushButton {{ background: {p.raised}; border: 1px solid {p.border}; border-radius: 7px; padding: 6px 14px; }}
QPushButton:hover {{ background: {p.hover}; }}
QPushButton:pressed {{ background: {p.pressed}; }}
QPushButton:disabled {{ color: {p.muted}; background: {p.surface}; }}
QPushButton[kind="primary"] {{ background: {p.accent}; border: 1px solid {p.accent}; color: {p.accent_text}; font-weight: 600; }}
QPushButton[kind="primary"]:hover {{ background: {mix(QColor(p.accent), QColor("#ffffff"), 0.12).name()}; }}
QPushButton[kind="primary"]:disabled {{ background: {p.raised}; border: 1px solid {p.border}; color: {p.muted}; }}
QPushButton[kind="ghost"] {{ background: transparent; border: 1px solid transparent; padding: 4px 8px; color: {p.text2}; }}
QPushButton[kind="ghost"]:hover {{ background: {p.hover}; color: {p.text}; }}
QPushButton[kind="seg"] {{ background: transparent; border: 0; border-radius: 6px; padding: 5px 12px; color: {p.text2}; }}
QPushButton[kind="seg"]:hover {{ color: {p.text}; }}
QPushButton[kind="seg"]:checked {{ background: {p.pressed}; color: {p.text}; font-weight: 600; }}
QWidget#segbar {{ background: {p.raised}; border: 1px solid {p.border}; border-radius: 8px; }}
QPushButton[kind="choice"] {{ text-align: left; padding: 7px 10px; }}
QPushButton[kind="choice"]:checked {{ border: 1px solid {p.accent}; background: {with_alpha(p.accent, 0.16).name(QColor.NameFormat.HexArgb)}; }}

QToolTip {{ background: {p.raised}; color: {p.text}; border: 1px solid {p.border}; padding: 6px 8px; border-radius: 6px; }}
QMenu {{ background: {p.surface}; border: 1px solid {p.border}; border-radius: 8px; padding: 5px; }}
QMenu::item {{ padding: 6px 22px 6px 12px; border-radius: 5px; }}
QMenu::item:selected {{ background: {p.hover}; }}
QMenu::separator {{ height: 1px; background: {p.border}; margin: 5px 8px; }}

QSlider::groove:horizontal {{ height: 4px; background: {p.pressed}; border-radius: 2px; }}
QSlider::sub-page:horizontal {{ background: {p.accent}; border-radius: 2px; }}
QSlider::handle:horizontal {{ width: 14px; height: 14px; margin: -6px 0; border-radius: 7px; background: {p.text};
    border: 2px solid {p.surface}; }}
QSlider::sub-page:horizontal:disabled {{ background: {p.pressed}; }}
QSlider::handle:horizontal:disabled {{ background: {p.muted}; }}
QCheckBox::indicator {{ width: 16px; height: 16px; border-radius: 4px; border: 1px solid {p.axis}; background: {p.raised}; }}
QCheckBox::indicator:checked {{ background: {p.accent}; border: 1px solid {p.accent}; }}
QDoubleSpinBox, QSpinBox, QComboBox, QLineEdit {{ background: {p.raised}; border: 1px solid {p.border}; border-radius: 6px;
    padding: 4px 8px; selection-background-color: {p.accent}; }}
QDoubleSpinBox::up-button, QDoubleSpinBox::down-button, QSpinBox::up-button, QSpinBox::down-button {{ width: 0; }}
QComboBox::drop-down {{ border: 0; width: 18px; }}
QComboBox QAbstractItemView {{ background: {p.surface}; border: 1px solid {p.border}; selection-background-color: {p.hover}; }}

QScrollArea {{ background: transparent; border: 0; }}
QScrollBar:vertical {{ background: transparent; width: 10px; margin: 2px; }}
QScrollBar::handle:vertical {{ background: {p.pressed}; border-radius: 4px; min-height: 28px; }}
QScrollBar::add-line:vertical, QScrollBar::sub-line:vertical {{ height: 0; }}
QScrollBar:horizontal {{ background: transparent; height: 10px; margin: 2px; }}
QScrollBar::handle:horizontal {{ background: {p.pressed}; border-radius: 4px; min-width: 28px; }}
QScrollBar::add-line:horizontal, QScrollBar::sub-line:horizontal {{ width: 0; }}
QSplitter::handle {{ background: {p.plane}; }}
QTabBar::tab {{ background: transparent; color: {p.text2}; padding: 6px 12px; border-bottom: 2px solid transparent; }}
QTabBar::tab:selected {{ color: {p.text}; border-bottom: 2px solid {p.accent}; font-weight: 600; }}
QTabWidget::pane {{ border: 0; }}
QTextEdit, QPlainTextEdit {{ background: {p.surface}; border: 1px solid {p.border}; border-radius: 8px; }}
"""
