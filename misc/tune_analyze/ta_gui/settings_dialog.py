"""The settings dialog: a few everyday settings with a note on when to change each, the rest under Advanced."""
from __future__ import annotations

from dataclasses import fields
from typing import Dict, List, Optional, Tuple

from PySide6.QtCore import Qt
from PySide6.QtWidgets import (QCheckBox, QComboBox, QDialog, QDoubleSpinBox, QGridLayout, QHBoxLayout, QScrollArea,
                               QVBoxLayout, QWidget)

from ta.settings import Settings

from .widgets import button, label

# name, title, unit, min, max, step, decimals, note
Spec = Tuple[str, str, str, float, float, float, int, str]
LOAD = "load"       # stands for the unit of the tune's VE load axis (kPa, or % TPS), which the dialog fills in

EVERYDAY: List[Spec] = [
    ("cycle_swing_limit_pct", "Cycle swing limit", "%", 0.5, 10.0, 0.5, 1,
     "A reading that swings more than this, plus and minus, once per engine cycle is reversion and the cell is not "
     "believed. Under power the swing is a fraction of a percent. Needs the engine-phase channel in the log."),
    ("ripple_limit_pct", "Noise limit", "%", 1.0, 15.0, 0.5, 1,
     "Readings that jump more than this within a second are not believed. Raise it if good cells get flagged, "
     "lower it to be stricter. In a log that is noisy all through, the limit in use is the larger of this and 2.2 "
     "times the jumping of that log's own quietest cells; a note says when that is so."),
    ("split_limit_pct", "Cylinders may differ by", "%", 4.0, 40.0, 1.0, 0,
     "Checked at idle and when coasting with the throttle closed, where a sensor is easily fooled. When one "
     "cylinder's readings imply this much more air there than the other's (beyond their normal difference under "
     "power), that cylinder's cell is not believed."),
    ("min_seconds", "Least data per cell", "s", 0.2, 10.0, 0.1, 1,
     "Cells with less usable data than this are left alone. Raise it for long logs, lower it for a short pull."),
    ("trust_seconds", "Trust a cell from", "s", 0.2, 20.0, 0.1, 1,
     "A cell with less usable data than this is thin: it moves by half of what a trusted cell would, until more "
     "data confirms it."),
    ("max_change_pct", "Largest correction", "%", 5.0, 50.0, 1.0, 0,
     "No cell's own readings move it further than this in one go, adding fuel or removing it. Cells that ask for "
     "more are marked: log again with the new table."),
]
ADVANCED: List[Spec] = [
    ("single_pass_seconds", "One pass alone is trusted from", "s", 0.2, 30.0, 0.1, 1,
     "A cell the engine passed through only once is thin unless that one pass lasted this long (a steady hold)."),
    ("thin_share", "Share applied to a thin cell", "x", 0.0, 1.0, 0.05, 2,
     "A thin cell moves by this fraction of what a trusted cell would. 0 leaves thin cells alone, 1 treats them as trusted."),
    ("delay_cycles", "Delay: engine cycles", "cycles", 0.5, 5.0, 0.25, 2,
     "Engine cycles between an injection and its gas reaching the wideband."),
    ("delay_lag_s", "Delay: sensor lag", "s", 0.0, 0.5, 0.01, 2, "Sensor, controller and logging lag added to the above."),
    ("steady_load", "Steady: load may move", LOAD, 1.0, 15.0, 0.5, 1,
     "Peak-to-peak load change tolerated around a sample, on the tune's VE load axis."),
    ("steady_rpm_pct", "Steady: RPM may move", "%", 2.0, 30.0, 1.0, 0, "Peak-to-peak RPM change tolerated around a sample."),
    ("step_load", "Throttle step size", LOAD, 4.0, 40.0, 1.0, 0,
     "A load change larger than this, on the tune's VE load axis, is a tip-in or tip-out."),
    ("step_settle_s", "Settle after a throttle step", "s", 0.0, 4.0, 0.1, 1, "Data ignored after a tip-in or tip-out."),
    ("accel_recovery_s", "Settle after accel enrichment", "s", 0.0, 4.0, 0.1, 1, "Data ignored after acceleration enrichment ends."),
    ("cut_recovery_s", "Settle after fuel cut", "s", 0.0, 6.0, 0.1, 1, "Data ignored after a fuel cut ends."),
    ("max_enrichment_pct", "Warm-up enrichment allowed", "%", 0.0, 20.0, 0.5, 1,
     "Samples with more warm-up or after-start enrichment than this are skipped; less is compensated."),
    ("lean_share_limit_pct", "Far-lean time allowed", "%", 0.5, 30.0, 0.5, 1,
     "A cell that spends more of its time than this reading far lean (misfire or air at the sensor) is not believed."),
    ("skew_limit", "Lean-skew limit", "x", 1.2, 6.0, 0.1, 1, "Lean tail this many times longer than the rich tail flags a cell."),
    ("visit_spread_limit_pct", "Passes may disagree by", "%", 2.0, 25.0, 0.5, 1, "Separate passes disagreeing more than this flag a cell."),
    ("shape_limit_pct", "Correction may differ from neighbours by", "%", 3.0, 30.0, 0.5, 1,
     "A correction further than this from its measured neighbours' is not believed."),
    ("prior_sigma_pct", "Expected tune error", "%", 1.0, 20.0, 0.5, 1, "How wrong an unmeasured cell is assumed to be. Larger = bolder."),
    ("systematic_sigma_pct", "Pass-to-pass error", "%", 0.5, 10.0, 0.5, 1, "Error that only more separate passes can average out."),
]
BLEND = [("Off", 0.0), ("Light", 0.7), ("Strong", 1.2)]
FILL_TITLE = "Fill flagged cells from their trusted neighbours"
WITHIN_TITLE = "Keep a fill inside what the cell's own readings span"
CROSS_TITLE = "With the throttle closed, compare the two cylinders and do not believe the one that claims much more air"
MIRROR_TITLE = "Set such a cell from the other cylinder's readings"
COAST_TITLE = "Leave closed-throttle coasting out altogether"
BLEND_TITLE = "Blend corrections into unmeasured neighbours"
# what each setting is called in this dialog, by its name in a session file
SETTING_TITLE: Dict[str, str] = {**{spec[0]: spec[1] for spec in EVERYDAY + ADVANCED},
                                 "fill_flagged": FILL_TITLE, "fill_within_readings": WITHIN_TITLE, "cross_check": CROSS_TITLE,
                                 "disagree_mirror": MIRROR_TITLE, "skip_overrun": COAST_TITLE, "blend_reach": BLEND_TITLE}


def setting_name(name: str) -> str:
    """A setting as a person knows it: its title in this dialog with the session file's name, or that name alone
    for the settings the dialog does not show."""
    title = SETTING_TITLE.get(name)
    return f"{title} ({name})" if title else name


class _NumberBox(QDoubleSpinBox):
    """A number box that the mouse wheel leaves alone unless it has the keyboard.  The boxes sit in a list that
    is scrolled with the wheel, and a wheel turn on its way past must not change a setting."""

    def __init__(self) -> None:
        super().__init__()
        self.setFocusPolicy(Qt.FocusPolicy.StrongFocus)

    def wheelEvent(self, e) -> None:
        if self.hasFocus():
            super().wheelEvent(e)
        else:
            e.ignore()


class _ChoiceBox(QComboBox):
    """The same for a drop-down list."""

    def __init__(self) -> None:
        super().__init__()
        self.setFocusPolicy(Qt.FocusPolicy.StrongFocus)

    def wheelEvent(self, e) -> None:
        if self.hasFocus():
            super().wheelEvent(e)
        else:
            e.ignore()


class SettingsDialog(QDialog):
    def __init__(self, settings: Settings, parent: Optional[QWidget] = None, load_unit: Optional[str] = None):
        """``load_unit`` is the unit of the tune's VE load axis ("kPa", "% TPS"); the load settings are applied in
        it.  When it is not given the window the dialog belongs to is asked."""
        super().__init__(parent)
        self.setWindowTitle("Settings")
        self.setMinimumWidth(720)
        self.result_settings: Optional[Settings] = None
        self._base = settings
        if load_unit is None:
            load_unit = parent.load_unit() if hasattr(parent, "load_unit") else "kPa"
        self.load_unit = load_unit
        self.spins: Dict[str, QDoubleSpinBox] = {}
        # The settings scroll and the buttons stay in view, whatever the screen height; inside a scroll area the
        # wrapped notes also get the height their text needs.
        outer = QVBoxLayout(self)
        outer.setContentsMargins(0, 18, 0, 16)
        outer.setSpacing(12)
        head = QHBoxLayout()
        head.setContentsMargins(20, 0, 20, 0)
        head.addWidget(label("Settings", "title"))
        outer.addLayout(head)
        scroll = QScrollArea()
        scroll.setWidgetResizable(True)
        scroll.setHorizontalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
        scroll.setFrameShape(QScrollArea.Shape.NoFrame)
        inner = QWidget()
        scroll.setWidget(inner)
        # after setWidget, which switches the fill back on: the dialog's own background must show through
        scroll.viewport().setAutoFillBackground(False)
        inner.setAutoFillBackground(False)
        outer.addWidget(scroll, 1)
        lay = QVBoxLayout(inner)
        lay.setContentsMargins(20, 0, 20, 0)
        lay.setSpacing(12)

        self.fill = QCheckBox(FILL_TITLE)
        self.fill.setChecked(settings.fill_flagged)
        lay.addWidget(self.fill)
        lay.addWidget(label("Off: flagged cells keep the tune's value, with one exception. A cell where the cylinders "
                            "disagree still loses the fuel its own readings object to, whether this is on or off.",
                            "caption", wrap=True))
        self.within = QCheckBox(WITHIN_TITLE)
        self.within.setChecked(settings.fill_within_readings)
        lay.addWidget(self.within)
        lay.addWidget(label("Recommended. A flagged cell then moves only where its neighbours and its own readings point "
                            "the same way, and by the smaller of the two: it gains no more fuel than the rich edge of its "
                            "readings asks for and loses no more than their median asks for. Off: the neighbour surface "
                            "is used as is.",
                            "caption", wrap=True))
        self.cross = QCheckBox(CROSS_TITLE)
        self.cross.setChecked(settings.cross_check)
        lay.addWidget(self.cross)
        self.mirror = QCheckBox(MIRROR_TITLE)
        self.mirror.setChecked(settings.disagree_mirror)
        lay.addWidget(self.mirror)
        lay.addWidget(label("At idle and when coasting little exhaust flows and a sensor is easily fooled. Where the two "
                            "widebands disagree about the air there by more than the limit below, one of the readings is "
                            "probably not a mixture reading; air at the sensor and misfire both read lean. Off: fuel is never "
                            "added to the suspect cell (it still loses fuel if its own readings say rich) and you decide cell "
                            "by cell. On: it is set from the other cylinder, a large change that is wrong if the other "
                            "sensor is the one being fooled.", "caption", wrap=True))
        self.coast = QCheckBox(COAST_TITLE)
        self.coast.setChecked(settings.skip_overrun)
        lay.addWidget(self.coast)
        lay.addWidget(label("Off: coasting data is examined, and cells whose reading swings with the engine cycle are flagged. "
                            "On: it is dropped and those cells count as not visited, like locking them in TunerStudio.",
                            "caption", wrap=True))
        row = QHBoxLayout()
        row.addWidget(label(BLEND_TITLE))
        self.blend = _ChoiceBox()
        for name, _v in BLEND:
            self.blend.addItem(name)
        self.blend.setCurrentIndex(min(range(len(BLEND)), key=lambda i: abs(BLEND[i][1] - settings.blend_reach)))
        row.addWidget(self.blend)
        row.addStretch(1)
        lay.addLayout(row)
        lay.addWidget(label("Off: only measured cells change, like TunerStudio. Light or Strong: cells next to a measured "
                            "correction take a share of it, which avoids steps in the table.", "caption", wrap=True))

        lay.addLayout(self._grid(EVERYDAY, settings))

        self.adv_toggle = button("Advanced ▸", "ghost")
        self.adv_toggle.setCheckable(True)
        self.adv_toggle.setAutoDefault(False)       # Enter in a number box must not open or close this
        lay.addWidget(self.adv_toggle, 0, Qt.AlignmentFlag.AlignLeft)
        self.adv = QWidget()
        self.adv.setLayout(self._grid(ADVANCED, settings))
        self.adv.hide()
        lay.addWidget(self.adv)
        lay.addStretch(1)
        self.adv_toggle.toggled.connect(self._toggle_adv)

        buttons = QHBoxLayout()
        buttons.setContentsMargins(20, 0, 20, 0)
        reset = button("Reset to defaults", "ghost")
        reset.clicked.connect(self._reset)
        cancel = button("Cancel")
        cancel.clicked.connect(self.reject)
        ok = button("Apply", "primary")
        ok.clicked.connect(self._accept)
        for b in (reset, cancel):
            b.setAutoDefault(False)
        ok.setDefault(True)                         # Enter applies
        buttons.addWidget(reset)
        buttons.addStretch(1)
        buttons.addWidget(cancel)
        buttons.addWidget(ok)
        outer.addLayout(buttons)
        screen = self.screen().availableGeometry().height() if self.screen() is not None else 900
        self.resize(760, int(min(820, screen - 80)))

    def _grid(self, specs: List[Spec], settings: Settings) -> QGridLayout:
        grid = QGridLayout()
        grid.setHorizontalSpacing(12)
        grid.setVerticalSpacing(6)
        grid.setColumnStretch(2, 1)
        for i, (name, title, unit, lo, hi, step, dec, note) in enumerate(specs):
            sp = _NumberBox()
            sp.setRange(lo, hi)
            sp.setSingleStep(step)
            sp.setDecimals(dec)
            unit = self.load_unit if unit == LOAD else unit
            sp.setSuffix(f" {unit}" if unit else "")
            sp.setValue(float(getattr(settings, name)))
            sp.setFixedWidth(104)
            self.spins[name] = sp
            grid.addWidget(label(title), i, 0)
            grid.addWidget(sp, i, 1)
            grid.addWidget(label(note, "caption", wrap=True), i, 2)
        return grid

    def _toggle_adv(self, on: bool) -> None:
        self.adv.setVisible(on)
        self.adv_toggle.setText("Advanced ▾" if on else "Advanced ▸")

    def _reset(self) -> None:
        d = Settings()
        for name, sp in self.spins.items():
            sp.setValue(float(getattr(d, name)))
        self.fill.setChecked(d.fill_flagged)
        self.within.setChecked(d.fill_within_readings)
        self.cross.setChecked(d.cross_check)
        self.mirror.setChecked(d.disagree_mirror)
        self.coast.setChecked(d.skip_overrun)
        self.blend.setCurrentIndex(0)

    def _accept(self) -> None:
        values = self._base.to_dict()
        for name, sp in self.spins.items():
            values[name] = float(sp.value())
        values["fill_flagged"] = self.fill.isChecked()
        values["fill_within_readings"] = self.within.isChecked()
        values["cross_check"] = self.cross.isChecked()
        values["disagree_mirror"] = self.mirror.isChecked()
        values["skip_overrun"] = self.coast.isChecked()
        values["blend_reach"] = BLEND[self.blend.currentIndex()][1]
        self.result_settings = Settings.from_dict(values)
        self.accept()
