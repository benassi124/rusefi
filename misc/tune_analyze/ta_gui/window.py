"""The main window: files in, verdict, the table with its views, slice / replay / data tabs, the cell inspector."""
from __future__ import annotations

import os
import time
from contextlib import contextmanager
from typing import Dict, Iterator, List, Optional, Tuple

import numpy as np
from PySide6.QtCore import Qt, QTimer
from PySide6.QtGui import QAction, QGuiApplication, QKeySequence, QShortcut
from PySide6.QtWidgets import (QApplication, QFileDialog, QHBoxLayout, QMainWindow, QMenu, QMessageBox, QScrollArea,
                               QSizePolicy, QSplitter, QStackedWidget, QVBoxLayout, QWidget)

from ta import __version__
from ta import analyze as A
from ta import export, mlg
from ta import tune as tune_mod
from ta.analyze import Overrides, Result
from ta.channels import ChannelError
from ta.evidence import GATE_OK, LogTrace, build_trace
from ta.explain import cylinder_verdict, gate_breakdown, usable_text
from ta.msq import Msq, MsqError, differing_settings
from ta.settings import Settings
from ta.tune import CYL_NAME, FRONT, REAR, Tune

from . import cellinfo, theme
from .charts import FoldChart, MeterList, SliceChart, Timeline, TimelineData
from .inspector import CHOICE_TIP, CHOICES, Inspector
from .settings_dialog import SettingsDialog, setting_name
from .table import Legend, VeTable
from .theme import DARK, LIGHT, Palette
from .views import VIEWS, build_view
from .widgets import (Card, Dot, ElideLabel, NotesStrip, Segmented, StatusPill, Toast, VerdictLine, app_icon, button,
                      chip, label)

Cell = Tuple[int, int]
SPEEDS = [("1", "1×", "Real time"), ("4", "4×", ""), ("16", "16×", ""), ("64", "64×", "")]
VE_CONSTANTS = ("veTable", "ve2Table", "veRpmBins", "veLoadBins")
ONE_TABLE = "one VE table for both cylinders"


def tune_differences(a: Msq, b: Msq) -> List[str]:
    """Names of the settings in which two tunes differ.  A difference in the writing alone does not count, and
    neither does what nobody set: free space, what the ECU learned, what identifies the ECU."""
    return differing_settings(a, b)


def _cells(n: int) -> str:
    return "1 cell" if n == 1 else f"{n} cells"


def _is_log(path: str) -> bool:
    """Is the file a datalog?  A log that carries its tune can be opened as the tune."""
    try:
        with open(path, "rb") as fh:
            return fh.read(5) == b"MLVLG"
    except OSError:
        return False


class MainWindow(QMainWindow):
    def __init__(self, dark: bool = True):
        super().__init__()
        self.pal: Palette = DARK if dark else LIGHT
        self.settings = Settings()
        self.tune: Optional[Tune] = None
        self.tune_from_log = False                  # the tune in use came out of a log: it leaves with the logs
        self.logs: List[mlg.LogFile] = []
        self.left_out: List[str] = []               # what was said about logs that repeat another one
        self.traces: List[LogTrace] = []
        self.overrides: Overrides = {}
        self.full: Optional[Result] = None          # analysis of everything
        self.result: Optional[Result] = None        # what is on screen (the full one, or a replay prefix)
        self.cyl = REAR
        self.view = "change"
        self.along_rpm = True
        self.rp_tau: List[np.ndarray] = []
        self.rp_total = 0.0
        self.rp_pos: Optional[float] = None         # None = not replaying
        self.rp_playing = False
        self.rp_last = 0.0
        self._batch: Optional[List[str]] = None     # messages of the action under way, shown as one toast
        self.setWindowTitle("Tune Analyze – Impact ECU")
        self.setWindowIcon(app_icon())
        self.setAcceptDrops(True)
        self.resize(1560, 940)
        self._build()
        self._apply_theme()
        self.refresh()

    # ================================================================================================= construction
    def _build(self) -> None:
        root = QWidget()
        root.setObjectName("plane")
        root.setAttribute(Qt.WidgetAttribute.WA_StyledBackground, True)
        self.setCentralWidget(root)
        lay = QVBoxLayout(root)
        lay.setContentsMargins(14, 12, 14, 12)
        lay.setSpacing(10)

        # ---- top bar
        bar = QHBoxLayout()
        bar.setSpacing(8)
        title = QVBoxLayout()
        title.setSpacing(0)
        title.addWidget(label("Tune Analyze", "title"))
        title.addWidget(label(f"Impact ECU · proof of concept {__version__}", "caption"))
        bar.addLayout(title)
        bar.addSpacing(18)
        self.btn_tune = button("Open tune…", tip="The .msq the ECU was running, or a log that carries its tune (Ctrl+O)")
        self.btn_logs = button("Add logs…", tip="One or more .mlg logs (Ctrl+L)")
        self.btn_tune.clicked.connect(self.ask_tune)
        self.btn_logs.clicked.connect(self.ask_logs)
        bar.addWidget(self.btn_tune)
        bar.addWidget(self.btn_logs)
        # The tune chip gives way: a long file or vehicle name is cut in the middle (the whole text is in the
        # tooltip) instead of setting the window's smallest width.
        self.chip_tune = chip(shrink=True, mode=Qt.TextElideMode.ElideMiddle, least="tune.msq … on MAP")
        self.chip_logs = label("", "chip")
        self.chip_match = StatusPill(self.pal)
        for chip_ in (self.chip_tune, self.chip_logs, self.chip_match):
            bar.addWidget(chip_)
            chip_.hide()
        self.btn_clear = button("Clear logs", "ghost")
        self.btn_clear.clicked.connect(self.clear_logs)
        self.btn_clear.hide()
        bar.addWidget(self.btn_clear)
        bar.addStretch(1)
        self.btn_export = button("Export", "primary")
        menu = QMenu(self)
        self.act_save = menu.addAction("Save tune as…", self.save_tune, QKeySequence("Ctrl+S"))
        self.act_copy_rear = menu.addAction("Copy rear VE table", lambda: self.copy_table(REAR))
        self.act_copy_front = menu.addAction("Copy front VE table", lambda: self.copy_table(FRONT))
        menu.addSeparator()
        self.act_report = menu.addAction("Save report…", self.save_report)
        self.act_save_session = menu.addAction("Save session…", self.save_session)
        menu.addAction("Open session…", self.open_session)      # always there: a session can be the first thing opened
        self.btn_export.setMenu(menu)
        self.btn_settings = button("Settings")
        self.btn_settings.clicked.connect(self.open_settings)
        self.btn_theme = button("Light", "ghost", "Switch between the dark and the light look")
        self.btn_theme.clicked.connect(self.toggle_theme)
        bar.addWidget(self.btn_theme)
        bar.addWidget(self.btn_settings)
        bar.addWidget(self.btn_export)
        lay.addLayout(bar)

        self.stack = QStackedWidget()
        lay.addWidget(self.stack, 1)
        self.stack.addWidget(self._build_welcome())
        self.stack.addWidget(self._build_workspace())
        self.toast = Toast(root)

        QShortcut(QKeySequence("Ctrl+O"), self, self.ask_tune)
        QShortcut(QKeySequence("Ctrl+L"), self, self.ask_logs)
        QShortcut(QKeySequence(Qt.Key.Key_Space), self, self.replay_toggle)

    def _build_welcome(self) -> QWidget:
        page = QWidget()
        outer = QVBoxLayout(page)
        outer.addStretch(1)
        card = Card(margins=(36, 30, 36, 30))
        card.setMaximumWidth(640)
        card.body.setSpacing(12)
        card.body.addWidget(label("Correct the rear and front VE tables from your logs", "title"))
        self.welcome_text = label("", "secondary", wrap=True)
        card.body.addWidget(self.welcome_text)
        row = QHBoxLayout()
        b1 = button("Open tune…", "primary")
        b1.clicked.connect(self.ask_tune)
        b2 = button("Add logs…")
        b2.clicked.connect(self.ask_logs)
        row.addWidget(b1)
        row.addWidget(b2)
        row.addStretch(1)
        card.body.addLayout(row)
        self.welcome_state = label("", "caption", wrap=True)
        card.body.addWidget(self.welcome_state)
        mid = QHBoxLayout()
        mid.addStretch(1)
        mid.addWidget(card)
        mid.addStretch(1)
        outer.addLayout(mid)
        outer.addStretch(2)
        return page

    def _build_workspace(self) -> QWidget:
        page = QWidget()
        lay = QVBoxLayout(page)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.setSpacing(10)

        # ---- verdict strip
        self.verdict = Card(margins=(16, 10, 16, 10))
        vrow = QHBoxLayout()
        vrow.setSpacing(22)
        self.verdict_rows: Dict[int, Tuple[Dot, VerdictLine]] = {}
        col = QVBoxLayout()
        col.setSpacing(3)
        for cyl in (REAR, FRONT):
            r = QHBoxLayout()
            r.setSpacing(8)
            dot = Dot(self.pal.rear if cyl == REAR else self.pal.front)
            text = VerdictLine()
            r.addWidget(dot, 0, Qt.AlignmentFlag.AlignVCenter)
            r.addWidget(text, 1)
            col.addLayout(r)
            self.verdict_rows[cyl] = (dot, text)
        vrow.addLayout(col, 1)
        self.verdict_side = label("", "secondary")
        self.verdict_side.setAlignment(Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
        vrow.addWidget(self.verdict_side)
        self.verdict.body.addLayout(vrow)
        self.notes = NotesStrip(self.pal)
        self.verdict.body.addWidget(self.notes)
        lay.addWidget(self.verdict)

        # ---- body
        split = QHBoxLayout()
        split.setSpacing(10)
        left = QVBoxLayout()
        left.setSpacing(10)
        split.addLayout(left, 1)

        self.table_card = Card(margins=(12, 10, 12, 8))
        controls = QHBoxLayout()
        controls.setSpacing(10)
        self.seg_cyl = Segmented([(str(REAR), "Rear cylinder", "veTable"), (str(FRONT), "Front cylinder", "ve2Table")])
        self.seg_cyl.changed.connect(lambda k: self.set_cylinder(int(k)))
        self.seg_view = Segmented(VIEWS)
        self.seg_view.changed.connect(self.set_view)
        controls.addWidget(self.seg_cyl)
        controls.addWidget(self.seg_view)
        controls.addStretch(1)
        # Shows when a replay is on.  It keeps its place while hidden, so the window's smallest width is the same
        # with and without a replay, and that place is wide enough for the word "Replay" at the least.
        self.replay_badge = chip(shrink=True, least="Replay…")
        keep = self.replay_badge.sizePolicy()
        keep.setRetainSizeWhenHidden(True)
        self.replay_badge.setSizePolicy(keep)
        self.replay_badge.hide()
        controls.addWidget(self.replay_badge)
        self.table_card.body.addLayout(controls)
        self.table = VeTable(self.pal)
        self.table.selectionChanged.connect(self.on_selection)
        self.table.contextRequested.connect(self.table_menu)
        self.table_card.body.addWidget(self.table, 1)
        self.legend = Legend(self.pal)
        self.table_card.body.addWidget(self.legend)
        left.addWidget(self.table_card, 3)

        self.lower = Card(margins=(12, 8, 12, 10))
        tabs = QHBoxLayout()
        self.seg_lower = Segmented([("slice", "Slice", "The table along the selected row or column"),
                                    ("cycle", "Cycle", "The selected cell's readings against crank angle: reversion shows as a swing"),
                                    ("replay", "Replay", "Play the logs back and watch the table fill in as it would live"),
                                    ("data", "Data use", "Where the recorded time went")])
        self.seg_lower.changed.connect(self.set_lower)
        tabs.addWidget(self.seg_lower)
        tabs.addSpacing(8)
        self.lower_tools = QStackedWidget()
        self.lower_tools.setSizePolicy(QSizePolicy.Policy.Expanding, QSizePolicy.Policy.Fixed)
        tabs.addWidget(self.lower_tools, 1)
        self.lower.body.addLayout(tabs)
        self.lower_stack = QStackedWidget()
        self.lower.body.addWidget(self.lower_stack, 1)
        left.addWidget(self.lower, 2)

        def title_label() -> ElideLabel:
            # takes the room that is left; a text longer than that is cut with an ellipsis and whole in the tooltip
            lb = ElideLabel("", "secondary")
            lb.setSizePolicy(QSizePolicy.Policy.Ignored, QSizePolicy.Policy.Preferred)
            return lb

        # slice
        tools = QWidget()
        tl = QHBoxLayout(tools)
        tl.setContentsMargins(0, 0, 0, 0)
        self.seg_axis = Segmented([("rpm", "Along RPM", "The selected load row"), ("load", "Along load", "The selected RPM column")])
        self.seg_axis.changed.connect(self.set_axis)
        self.slice_title = title_label()
        tl.addWidget(self.seg_axis)
        tl.addWidget(self.slice_title, 1)
        self.lower_tools.addWidget(tools)
        self.slice = SliceChart(self.pal)
        self.slice.positionClicked.connect(self.slice_clicked)
        self.lower_stack.addWidget(self.slice)

        # replay
        tools = QWidget()
        tl = QHBoxLayout(tools)
        tl.setContentsMargins(0, 0, 0, 0)
        tl.setSpacing(8)
        self.btn_play = button("Play", "primary", "Space")
        self.btn_play.setFixedWidth(84)
        self.btn_play.clicked.connect(self.replay_toggle)
        self.seg_speed = Segmented(SPEEDS)
        self.seg_speed.set_current("16")
        self.btn_full = button("Show the full result", "ghost")
        # not replay_stop itself: clicked hands over the button's 'checked' flag (False), which would land in
        # 'refresh' and leave the replayed part on screen under a result that is the full one again
        self.btn_full.clicked.connect(lambda _checked=False: self.replay_stop())
        self.replay_text = title_label()
        tl.addWidget(self.btn_play)
        tl.addWidget(self.seg_speed)
        tl.addWidget(self.replay_text, 1)
        tl.addWidget(self.btn_full)
        self.lower_tools.addWidget(tools)
        self.timeline = Timeline(self.pal)
        self.timeline.seek.connect(self.replay_seek)
        self.lower_stack.addWidget(self.timeline)

        # data use
        tools = QWidget()
        tl = QHBoxLayout(tools)
        tl.setContentsMargins(0, 0, 0, 0)
        self.data_title = title_label()
        tl.addWidget(self.data_title, 1)
        self.lower_tools.addWidget(tools)
        self.meters = MeterList(self.pal)
        # The list sits in a scroll area no taller than the charts need.  As a plain widget its height (24 px a
        # row) became the smallest height of the whole card the first time another tab was opened, and the
        # window could no longer be made to fit a 1080p screen at 125 %.
        self.meter_scroll = QScrollArea()
        self.meter_scroll.setWidgetResizable(True)
        self.meter_scroll.setFrameShape(QScrollArea.Shape.NoFrame)
        self.meter_scroll.setHorizontalScrollBarPolicy(Qt.ScrollBarPolicy.ScrollBarAlwaysOff)
        self.meter_scroll.setWidget(self.meters)
        self.meter_scroll.viewport().setAutoFillBackground(False)
        self.meters.setAutoFillBackground(False)
        self.meter_scroll.setMinimumHeight(118)
        holder = QWidget()
        hl = QVBoxLayout(holder)
        hl.setContentsMargins(4, 2, 4, 0)
        hl.addWidget(self.meter_scroll, 1)
        self.lower_stack.addWidget(holder)

        # readings against crank angle
        tools = QWidget()
        tl = QHBoxLayout(tools)
        tl.setContentsMargins(0, 0, 0, 0)
        self.fold_title = title_label()
        tl.addWidget(self.fold_title, 1)
        self.lower_tools.addWidget(tools)
        self.fold = FoldChart(self.pal)
        self.lower_stack.addWidget(self.fold)

        self.inspector = Inspector(self.pal)
        self.inspector.modeChosen.connect(self.apply_mode)
        self.inspector.scaleChosen.connect(self.apply_scale)
        split.addWidget(self.inspector)
        lay.addLayout(split, 1)

        self.seg_cyl.set_current(str(REAR))
        self.seg_view.set_current(self.view)
        self.seg_lower.set_current("slice")
        self.seg_axis.set_current("rpm")
        self.rp_timer = QTimer(self)
        self.rp_timer.setSingleShot(True)
        self.rp_timer.timeout.connect(self.replay_tick)
        return page

    # ======================================================================================================== theme
    def _apply_theme(self) -> None:
        QApplication.instance().setStyleSheet(theme.stylesheet(self.pal))
        self.btn_theme.setText("Light" if self.pal is DARK else "Dark")
        for w in (self.table, self.legend, self.slice, self.fold, self.timeline, self.meters, self.inspector, self.chip_match,
                  self.notes):
            w.set_palette(self.pal)
        for cyl, (dot, _text) in self.verdict_rows.items():
            dot.set_color(self.pal.rear if cyl == REAR else self.pal.front)

    def toggle_theme(self) -> None:
        self.pal = LIGHT if self.pal is DARK else DARK
        self._apply_theme()
        self.refresh()

    # ===================================================================================================== messages
    def _say(self, text: str) -> None:
        """A toast.  Inside one action that has several things to say they are shown together."""
        if self._batch is not None:
            self._batch.append(text)
        else:
            self.toast.say(text)

    @contextmanager
    def _one_toast(self) -> Iterator[None]:
        """Everything said while this is open comes up as one toast: a later message would wipe an earlier one."""
        if self._batch is not None:
            yield
            return
        self._batch = []
        try:
            yield
        finally:
            said, self._batch = list(dict.fromkeys(self._batch)), None
            if said:
                self.toast.say("\n".join(said))

    # ======================================================================================================== files
    def dragEnterEvent(self, e) -> None:
        if e.mimeData().hasUrls():
            e.acceptProposedAction()

    def dropEvent(self, e) -> None:
        self.open_paths([u.toLocalFile() for u in e.mimeData().urls() if u.isLocalFile()])

    def open_paths(self, paths: List[str]) -> None:
        # Made absolute here: a path given relative on the command line would otherwise stay relative in the save
        # dialogs and in everything that names the file later.
        paths = [os.path.abspath(p) for p in paths]
        sessions = [p for p in paths if p.lower().endswith(".tasession")]
        if sessions:
            return self.load_session_file(sessions[-1])
        tunes = [p for p in paths if p.lower().endswith(".msq")]
        logs = [p for p in paths if p.lower().endswith(".mlg")]
        with self._one_toast():
            if len(tunes) > 1:
                # the order of a drop must not decide in silence which table everything is built on
                others = ", ".join(os.path.basename(p) for p in tunes[:-1])
                self._say(f"Several tunes were given: {os.path.basename(tunes[-1])} is used, {others} "
                          f"{'was' if len(tunes) == 2 else 'were'} left out.")
            self._open_files(tunes, logs, paths)

    def _open_files(self, tunes: List[str], logs: List[str], paths: List[str]) -> None:
        if tunes and logs:
            self.open_set(tunes[-1], logs)
        elif tunes:
            self.load_tune(tunes[-1])
        elif logs:
            self.add_logs(logs)
        elif paths:
            self.toast.say("Drop a .msq tune and .mlg logs, or a session")

    def open_set(self, tune_path: str, log_paths: List[str]) -> bool:
        """A tune and logs that arrive together (one drop, one command line) are a set of their own: the logs that
        were open before belong to another tune and are closed, and so are the choices made for it."""
        tune = self._read_tune(tune_path)
        if tune is None:
            return False                            # the logs came with that tune: the window stays as it was
        closed, dropped = len(self.logs), len(self.overrides)
        with self._one_toast():
            self._take_tune(tune, tune_path)
            self.logs, self.left_out = [], []
            if closed or dropped:
                parts = []
                if closed:
                    parts.append(f"the {closed} log{'s' if closed != 1 else ''} opened before "
                                 f"{'were' if closed != 1 else 'was'} closed")
                if dropped:
                    parts.append(f"your choices for {_cells(dropped)} were dropped")
                self._say("A tune and logs opened together start a new set: " + " and ".join(parts) + ".")
            self.add_logs(log_paths)
        return True

    def ask_tune(self) -> None:
        path, _ = QFileDialog.getOpenFileName(self, "Open the tune the ECU was running", self._dir(),
                                              "Tune, or a log that carries its tune (*.msq *.mlg)")
        if path:
            self.load_tune(path)

    def ask_logs(self) -> None:
        paths, _ = QFileDialog.getOpenFileNames(self, "Add logs", self._dir(), "Datalogs (*.mlg)")
        if paths:
            self.add_logs(paths)

    def _dir(self) -> str:
        if self.tune is not None and self.tune.path:
            return os.path.dirname(self.tune.path)
        if self.logs:
            return os.path.dirname(self.logs[-1].path)
        return os.path.expanduser("~")

    def _read_tune(self, path: str) -> Optional[Tune]:
        """The tune in a file, or None after saying why it could not be opened.  Nothing in the window changes."""
        try:
            return tune_mod.load_tune(path)
        except (MsqError, OSError) as e:
            QMessageBox.warning(self, "Tune not opened", str(e))
            return None

    def _take_tune(self, tune: Tune, path: str, from_log: Optional[bool] = None) -> None:
        """Make ``tune`` the tune in use.  Choices made for the tune before it do not carry over."""
        self.tune = tune
        self.tune_from_log = _is_log(path) if from_log is None else from_log
        self.overrides = {}
        if FRONT not in self.tune.ve:
            self.cyl = REAR

    def load_tune(self, path: str, rebuild: bool = True) -> bool:
        path = os.path.abspath(path)
        tune = self._read_tune(path)
        if tune is None:
            return False
        dropped = len(self.overrides)
        with self._one_toast():
            self._take_tune(tune, path)
            if dropped:
                self._say(f"Your choices for {_cells(dropped)} were made for the tune before this one and were dropped.")
            if rebuild:
                self.rebuild()
        return True

    def add_logs(self, paths: List[str]) -> None:
        QApplication.setOverrideCursor(Qt.CursorShape.WaitCursor)
        failed: List[str] = []
        fresh: List[mlg.LogFile] = []
        took = ""
        try:
            known = {os.path.normcase(os.path.abspath(lg.path)) for lg in self.logs}
            for p in paths:
                p = os.path.abspath(p)
                key = os.path.normcase(p)
                if key in known:
                    continue
                known.add(key)
                try:
                    fresh.append(mlg.read_mlg(p))
                except (mlg.MlgError, OSError) as e:
                    failed.append(f"{os.path.basename(p)}: {e}")
            # A copy of a recording, whole or of its beginning only, is the same ride: counting it twice would
            # double its seconds and passes.  The longer recording stays, whichever was opened first.
            self.logs, repeats = A.unique_logs(self.logs + fresh)
            if self.tune is None:
                embedded = next((lg for lg in self.logs if lg.embedded_msq), None)
                if embedded is not None:
                    try:
                        self._take_tune(tune_mod.tune_from_msq(Msq(embedded.embedded_msq), embedded.path), embedded.path,
                                        from_log=True)
                        took = embedded.name
                    except MsqError:
                        pass
        finally:
            QApplication.restoreOverrideCursor()
        if failed:
            QMessageBox.warning(self, "Some logs were not read", "\n".join(failed))
        self.left_out = list(dict.fromkeys(self.left_out + repeats))
        with self._one_toast():
            if took:
                self._say(f"Using the tune embedded in {took}")
            self.rebuild()
            for text in repeats:
                self._say(text)
            for text in self._own_tune_notes([lg for lg in fresh if any(lg is have for have in self.logs)]):
                self._say(text)

    def clear_logs(self) -> None:
        self.logs, self.left_out = [], []
        with self._one_toast():
            dropped = len(self.overrides)
            if self.tune is not None and self.tune_from_log:
                # A tune that came out of a log leaves with it.  Kept, it would be laid under the next log
                # dropped here, whose own tune would be passed over without a word.
                self.tune, self.tune_from_log, self.overrides = None, False, {}
                self._say("The tune came out of the logs, so it was closed with them"
                          + (f", and your choices for {_cells(dropped)} with it." if dropped else "."))
            elif dropped:
                # A choice was made looking at the readings of these logs.  Left in force, "Use the readings" would
                # put the next ride's readings into the table unseen, and "Keep" would hold its corrections back.
                self.overrides = {}
                self._say(f"Your choices for {_cells(dropped)} were made for the logs that are now closed, so they "
                          "were dropped with them. Save a session first if you want to keep choices.")
            self.rebuild()

    # ---- what the files have to say ---------------------------------------------------------------------------------
    def one_table(self) -> bool:
        """The tune has a front table but the ECU fuels both cylinders from the rear one."""
        return self.tune is not None and FRONT in self.tune.ve and not self.tune.separate_front

    def load_unit(self) -> str:
        """The unit of the tune's VE load axis as a setting shows it: 'kPa', or '% TPS' for a throttle-based tune."""
        if self.tune is None:
            return "kPa"
        units = (self.tune.ve[REAR].load_units or "").strip()
        axis = str(self.tune.facts.get("ve_load_axis") or "").strip()
        if units in ("%", "") and axis and axis.upper() != "MAP":
            return f"% {axis}"
        return units or "kPa"                       # a MAP table whose bins carry no unit is in kPa

    def _own_tune_notes(self, logs: Optional[List[mlg.LogFile]] = None) -> List[str]:
        """One note for every log that carries a tune of its own which is not the tune in use: the result, and
        what is saved, rest on the tune in use, and the bike may have run the other one."""
        if self.tune is None:
            return []
        in_use = os.path.basename(self.tune.path) or "the tune"
        here = os.path.normcase(os.path.abspath(self.tune.path)) if self.tune.path else ""
        notes: List[str] = []
        for lg in (self.logs if logs is None else logs):
            if not lg.embedded_msq or (self.tune_from_log and os.path.normcase(os.path.abspath(lg.path)) == here):
                continue
            seen = getattr(lg, "_differs_from", None)           # worked out once per log and tune
            if seen is None or seen[0] is not self.tune:
                seen = (self.tune, tune_differences(Msq(lg.embedded_msq), self.tune.msq))
                lg._differs_from = seen
            names = seen[1]
            if not names:
                continue
            ve = [n for n in names if n in VE_CONSTANTS]
            if not ve:
                tables = "not in the VE tables"
            elif len(names) == 1:
                tables = "a VE table"
            else:
                tables = "the VE tables among them"
            # a few differences are named, so the tuner can tell an idle setting from a fuel table at a glance
            other = [n for n in names if n not in VE_CONSTANTS]
            which = f" ({', '.join(other)})" if 0 < len(other) <= 3 else ""
            notes.append(f"{lg.name} carries a tune of its own that differs from the tune in use ({in_use}) in "
                         f"{len(names)} setting{'s' if len(names) != 1 else ''}{which}, {tables}; to switch to it, "
                         "choose that log under Open tune")
        return notes

    # ===================================================================================================== analysis
    def rebuild(self) -> None:
        """Build the evidence of every log and analyse.  Called when files or evidence settings change."""
        self.replay_stop(refresh=False)
        self.traces, self.full, self.result = [], None, None
        problems: List[str] = []
        if self.tune is not None and self.logs:
            QApplication.setOverrideCursor(Qt.CursorShape.WaitCursor)
            try:
                for lg in self.logs:
                    try:
                        self.traces.append(build_trace(lg, self.tune, self.settings))
                    except ChannelError as e:
                        problems.append(str(e))
                if self.traces:
                    self.full = A.analyze_traces(self.tune, self.traces, self.settings, self.overrides)
                    # what the analysis found first, then which tune and which logs it rests on, then what the
                    # files are like: the strip shows the first notes, and these are the ones to act on
                    self.full.notes = (A.result_notes(self.full) + self._own_tune_notes() + list(self.left_out)
                                       + A.collect_notes(self.tune, self.traces))
                    self.result = self.full
            finally:
                QApplication.restoreOverrideCursor()
        self._build_replay()
        if problems:
            QMessageBox.warning(self, "Some logs cannot be analysed", "\n".join(problems))
        self.refresh()
        self._select_something()

    def _select_something(self) -> None:
        """Open on a cell worth looking at (the trusted cell that moves most), so the first screen is not empty."""
        res = self.result
        if res is None or self.cyl not in res.cylinders or self.table.current_cell() is not None:
            return
        cr = res.cylinders[self.cyl]
        score = np.where(cr.status == A.TRUSTED, np.abs(cr.change_pct), -1.0)
        if float(score.max()) < 0:
            score = cr.stats.seconds
        if float(score.max()) <= 0:
            return
        r, c = np.unravel_index(int(np.argmax(score)), score.shape)
        self.table.select((int(r), int(c)))

    def redecide(self) -> None:
        """Overrides or decision settings changed: same statistics, new decisions."""
        if self.full is None:
            return
        self.full = A.redecide(self.full, self.overrides, self.settings)
        if self.rp_pos is None:
            self.result = self.full
        else:
            self._replay_show(self.rp_pos)
            return
        self.refresh()

    # ====================================================================================================== refresh
    def refresh(self) -> None:
        self._refresh_chrome()
        res = self.result
        if res is None:
            self.stack.setCurrentIndex(0)
            return
        self.stack.setCurrentIndex(1)
        if self.cyl not in res.cylinders:
            self.cyl = next(iter(res.cylinders))
        self.seg_cyl.set_enabled_keys([str(c) for c in res.cylinders])
        self.seg_cyl.set_current(str(self.cyl))
        self.seg_cyl.buttons[str(FRONT)].setToolTip("The front cylinder's readings against the one VE table (read only)"
                                                    if self.one_table() else "ve2Table")
        t = res.tune.ve[self.cyl]
        self.table.set_axes(t.rpm_bins, t.load_bins, t.load_units)
        vd = build_view(res, self.cyl, self.view, self.pal)
        cr = res.cylinders[self.cyl]
        marked = {(r, c) for (cy, r, c) in self.overrides if cy == self.cyl}
        self.table.set_view(vd, cr.status, cr.filled, marked, cellinfo.tips_grid(res, self.cyl))
        self.legend.set_spec(vd.legend)
        self._refresh_verdict()
        self._refresh_selection()
        self._refresh_data_use()

    def _refresh_chrome(self) -> None:
        has_tune, has_logs = self.tune is not None, bool(self.logs)
        one_table = self.one_table()
        if has_tune:
            f = self.tune.facts
            name = os.path.basename(self.tune.path) or "tune"
            what = f.get("vehicle") or f.get("engine") or ""
            parts = [name] + ([str(what)] if what else []) + [f"{self.tune.shape[0]} × {self.tune.shape[1]} on {f.get('ve_load_axis')}"]
            more = [self.tune.path] if self.tune.path else []
            if self.tune_from_log:
                more.append("This tune came out of the log. It is closed when the logs are cleared.")
            if one_table:
                parts.append(ONE_TABLE)
                more.append("One VE table for both cylinders: the ECU fuels the front cylinder from the rear table too.")
            # when the chip must give way, the name does: that one table fuels both cylinders stays readable
            self.chip_tune.set_tail(("  ·  " + ONE_TABLE) if one_table else "")
            self.chip_tune.setText("  ·  ".join(parts))
            self.chip_tune.set_detail("\n".join(more))
        self.chip_tune.setVisible(has_tune)
        if has_logs:
            total = sum(lg.duration for lg in self.logs)
            self.chip_logs.setText(f"{len(self.logs)} log{'s' if len(self.logs) != 1 else ''}  ·  {total:.0f} s")
            self.chip_logs.setToolTip("\n".join(lg.describe() for lg in self.logs))
        self.chip_logs.setVisible(has_logs)
        self.btn_clear.setVisible(has_logs)
        match = [frac for tr in self.traces for frac in tr.tune_match.values()]
        if match:
            ok = min(match) >= 0.85
            self.chip_match.set(A.TRUSTED if ok else A.NOISY, "Tune matches the logs" if ok else "Tune does not match the logs")
            self.chip_match.setToolTip(f"{min(match) * 100:.0f} % of the logged VE values equal this tune's table lookup")
        self.chip_match.setVisible(bool(match))
        ready = self.result is not None
        for act in (self.act_save, self.act_copy_rear, self.act_report):
            act.setEnabled(ready)
        # with one table for both cylinders there is no front table to paste: the entry says so and stays off
        self.act_copy_front.setText(f"Copy front VE table ({ONE_TABLE}: copy the rear)" if one_table else "Copy front VE table")
        self.act_copy_front.setEnabled(ready and FRONT in self.result.cylinders and not one_table)
        self.act_save_session.setEnabled(has_tune)
        self.welcome_text.setText(
            "Open the tune the ECU was running and one or more logs recorded with it. Each wideband reading is lined up "
            "with the injection that caused it, cells whose readings are noisy are set from their trusted neighbours "
            "instead of being believed, and nothing is written until you export.")
        if has_tune and not has_logs:
            state = f"Tune loaded: {os.path.basename(self.tune.path)}. Now add the logs recorded with it."
        elif has_logs and not has_tune:
            state = f"{len(self.logs)} log(s) loaded. Now open the tune the ECU was running."
        elif has_tune and has_logs:
            state = "The logs could not be analysed with this tune."
        else:
            state = "You can also drop the files anywhere on this window."
        self.welcome_state.setText(state)

    def _refresh_verdict(self) -> None:
        res = self.result
        for cyl, (dot, text) in self.verdict_rows.items():
            show = cyl in res.cylinders
            dot.setVisible(show)
            text.setVisible(show)
            if not show:
                continue
            v = cylinder_verdict(res.cylinders[cyl])
            line = f"{v['changed']} cells change"
            if v["changed"]:
                line += f", {v['max_remove']:+.1f} % to {v['max_add']:+.1f} %".replace("-", "−")
            parts = [f"{v['trusted']} trusted"]
            if v["thin"]:
                parts.append(f"{v['thin']} thin")
            if v["swing"]:
                parts.append(f"{v['swing']} swinging with the engine cycle")
            if v["noisy"]:
                parts.append(f"{v['noisy']} noisy")
            if v["disagree"]:
                parts.append(f"{v['disagree']} where the cylinders disagree")
            if v["shape"]:
                parts.append(f"{v['shape']} that do not fit")
            if v["limited"]:
                parts.append(f"{v['limited']} at the largest change allowed")
            text.set(CYL_NAME[cyl], line + "  ·  " + "  ·  ".join(parts))
        total = sum(tr.log.duration for tr in res.traces)
        if self.rp_pos is not None:
            self.verdict_side.setText(f"{usable_text(res)} in the first {self.rp_pos:.0f} s")
        else:
            self.verdict_side.setText(f"{usable_text(res)} of {total:.0f} s recorded")
        notes = (self.full.notes if self.full is not None else [])
        self.notes.set_notes(notes)
        self.notes.setVisible(bool(notes))

    def _refresh_selection(self) -> None:
        res = self.result
        cur = self.table.current_cell()
        cells = self.table.selected_cells()
        self.inspector.show_cell(res, self.cyl, cells, cur, self.overrides, self.settings, self._blocked(cells), self._locked())
        if cur is None:
            self.slice.set_data(None)
            self.slice_title.setText("")
            self.fold.set_data(None, "Select a cell to see its readings against crank angle")
            self.fold_title.setText("")
            return
        t = res.tune.ve[self.cyl]
        if not cellinfo.has_phase(res):
            self.fold.set_data(None, "These logs have no engine-phase channel, so readings cannot be laid over the cycle")
            self.fold_title.setText("")
        else:
            fd = cellinfo.fold_data(res, cur, self.pal)
            self.fold.set_data(fd, "Too few readings in this cell to lay over the engine cycle")
            self.fold_title.setText(f"Readings at {t.rpm_bins[cur[1]]:g} RPM, {t.load_bins[cur[0]]:g} {t.load_units} against crank "
                                    "angle. Flat means one gas all through the cycle; a swing means reversion."
                                    if fd is not None else "")
        self.slice.set_data(cellinfo.slice_data(res, self.cyl, cur, self.along_rpm, self.pal))
        if self.along_rpm:
            self.slice_title.setText(f"{CYL_NAME[self.cyl]} VE along the {t.load_bins[cur[0]]:g} {t.load_units} row")
        else:
            self.slice_title.setText(f"{CYL_NAME[self.cyl]} VE along the {t.rpm_bins[cur[1]]:g} RPM column")

    def _refresh_data_use(self) -> None:
        rows = gate_breakdown(self.result, self.cyl)
        self.meters.set_rows([(title, secs, i == 0) for i, (title, secs) in enumerate(rows)])
        whole = " (the whole logs, not the replayed part)" if self.rp_pos is not None else ""
        self.data_title.setText(f"Where the recorded time went, {CYL_NAME[self.cyl].lower()} cylinder{whole}")

    # ================================================================================================== interaction
    def set_cylinder(self, cyl: int) -> None:
        self.cyl = cyl
        self.refresh()

    def set_view(self, key: str) -> None:
        self.view = key
        self.refresh()

    def set_lower(self, key: str) -> None:
        i = {"slice": 0, "replay": 1, "data": 2, "cycle": 3}[key]
        self.lower_tools.setCurrentIndex(i)
        self.lower_stack.setCurrentIndex(i)

    def set_axis(self, key: str) -> None:
        self.along_rpm = key == "rpm"
        self._refresh_selection()

    def on_selection(self) -> None:
        if self.result is not None:
            self._refresh_selection()
            self.table.update()

    def slice_clicked(self, index: int) -> None:
        cur = self.table.current_cell()
        if cur is not None:
            self.table.select((cur[0], index) if self.along_rpm else (index, cur[1]))

    # ---- choices per cell -------------------------------------------------------------------------------------------
    def _locked(self) -> str:
        """Why nothing can be chosen in the view on screen, or empty."""
        if self.cyl == FRONT and self.one_table():
            return ("Nothing to choose here: this tune has one VE table for both cylinders, and the ECU fuels the front "
                    "cylinder from the rear table. Make the choice in the Rear view.")
        return ""

    def _why_not(self, mode: str, r: int, c: int) -> str:
        """Why a cell cannot take a choice, or empty.  It must have something to work with both in what is on
        screen (a replay shows less) and in the full result, which is what a choice is stored for."""
        for res in ((self.result,) if self.result is self.full else (self.result, self.full)):
            if res is not None and self.cyl in res.cylinders:
                why = cellinfo.why_not(res, self.cyl, r, c, mode)
                if why:
                    return why
        return ""

    def _blocked(self, cells: List[Cell]) -> Dict[str, str]:
        """The choices none of the selected cells can take, each with its reason."""
        out: Dict[str, str] = {}
        for mode, _text, _tip in CHOICES:
            reasons = [self._why_not(mode, r, c) for r, c in cells]
            if reasons and all(reasons):
                out[mode] = max(set(reasons), key=reasons.count)
        return out

    def table_menu(self, pos) -> None:
        cells = self.table.selected_cells()
        locked, blocked = self._locked(), self._blocked(cells)
        where = "in this cell" if len(cells) <= 1 else "in any of the selected cells"
        menu = QMenu(self)
        menu.setToolTipsVisible(True)
        for mode, text in [(A.AUTO, "Follow the analyzer"), (A.USE_MEASURED, "Use the readings"),
                           (A.FILL, "Fill from neighbours"), (A.MIRROR, "Mirror the other cylinder"),
                           (A.KEEP, "Keep the tune's value")]:
            act = menu.addAction(text, lambda m=mode: self.apply_mode(m))
            # a choice that no selected cell can take is not offered: it would be stored and marked without effect
            act.setEnabled(not locked and mode not in blocked)
            act.setToolTip(locked or (f"Not possible {where}: {blocked[mode]}." if mode in blocked else CHOICE_TIP[mode]))
        menu.exec(pos)

    def apply_mode(self, mode: str) -> None:
        cells = self.table.selected_cells()
        if not cells or self.result is None:
            return
        if self._locked():
            return self.toast.say(self._locked())
        left: Dict[str, int] = {}
        took = 0
        for r, c in cells:
            why = self._why_not(mode, r, c)
            if why:                                 # nothing there to do it with: the cell keeps what it had
                left[why] = left.get(why, 0) + 1
                continue
            key = (self.cyl, r, c)
            scale = self.overrides.get(key, (A.AUTO, 1.0))[1]
            if mode == A.AUTO and scale >= 1.0:
                self.overrides.pop(key, None)
            else:
                self.overrides[key] = (mode, scale)
            took += 1
        if took:
            self.redecide()
        if left:
            n, k = len(cells), sum(left.values())
            reasons = "; ".join(sorted(left, key=lambda why: -left[why]))
            if k == n:
                head = "Nothing was changed" if n == 1 else f"None of the {n} selected cells could take that choice"
            else:
                head = f"{k} of the {n} selected cells " + ("was left as it was" if k == 1 else "were left as they were")
            self.toast.say(f"{head}: {reasons}.")

    def apply_scale(self, scale: float) -> None:
        cells = self.table.selected_cells()
        if not cells or self.result is None or self._locked():
            return
        for r, c in cells:
            key = (self.cyl, r, c)
            mode = self.overrides.get(key, (A.AUTO, 1.0))[0]
            if mode == A.AUTO and scale >= 1.0:
                self.overrides.pop(key, None)
            else:
                self.overrides[key] = (mode, scale)
        self.redecide()

    def open_settings(self) -> None:
        dlg = SettingsDialog(self.settings, self, self.load_unit())
        if dlg.exec() and dlg.result_settings is not None:
            self.settings = dlg.result_settings
            self.rebuild()

    # ======================================================================================================= replay
    def _build_replay(self) -> None:
        self.rp_tau, self.rp_total = [], 0.0
        if not self.traces:
            self.timeline.set_data(None)
            return
        taus, rpms, useds, breaks, labels = [], [], [], [], []
        offset = 0.0
        for tr in self.traces:
            tau = offset + np.cumsum(tr.dt) - tr.dt
            self.rp_tau.append(tau)
            taus.append(tau)
            rpms.append(tr.rpm)
            used = np.zeros(tr.t.size, dtype=bool)
            for g in tr.gate.values():
                used |= g == GATE_OK
            useds.append(used)
            labels.append((offset, tr.log.name))
            breaks.extend(float(tau[a]) for a, _b in tr.log.segments if a > 0)
            if offset > 0:
                breaks.append(offset)
            offset = float(tau[-1] + tr.dt[-1])
        self.rp_total = offset
        self.timeline.set_data(TimelineData(np.concatenate(taus), np.concatenate(rpms), np.concatenate(useds), breaks, labels))
        self.timeline.set_position(self.rp_total)
        self.replay_text.setText(f"{self.rp_total:.0f} s recorded. Play to watch the analysis build up as it would live.")

    def _replay_locate(self, tau: float) -> Tuple[int, int]:
        k = 0
        for i, arr in enumerate(self.rp_tau):
            if arr.size and tau >= arr[0]:
                k = i
        j = int(np.clip(np.searchsorted(self.rp_tau[k], tau, side="right") - 1, 0, self.rp_tau[k].size - 1))
        return k, j

    def _replay_show(self, tau: float) -> None:
        if not self.traces:
            return
        tau = float(min(max(tau, 0.0), self.rp_total))
        self.rp_pos = tau
        k, j = self._replay_locate(tau)
        tr = self.traces[k]
        self.result = A.analyze_traces(self.tune, self.traces, self.settings, self.overrides, until=(k, float(tr.t[j])))
        self.timeline.set_position(tau)
        self.table.set_cursor((float(tr.rf[j]), float(tr.cf[j])))
        lam = "  ".join(f"{CYL_NAME[c][0]} λ " + (f"{tr.lam[c][j]:.2f}" if tr.lam[c][j] > 0.05 else "–") for c in sorted(tr.lam))
        self.replay_text.setText(f"{tau:.1f} s of {self.rp_total:.0f} s  ·  {tr.rpm[j]:.0f} RPM  ·  "
                                 f"{tr.load[j]:.0f} {self.tune.ve[REAR].load_units}  ·  {lam}")
        self.replay_badge.setText(f"Replay: first {tau:.0f} s of {self.rp_total:.0f} s")
        self.replay_badge.show()
        self.refresh()

    def replay_seek(self, tau: float) -> None:
        self.rp_last = time.monotonic()
        self._replay_show(tau)

    def replay_toggle(self) -> None:
        if not self.traces:
            return
        if self.rp_playing:
            self.rp_playing = False
            self.btn_play.setText("Play")
            return
        self.seg_lower.set_current("replay")
        self.set_lower("replay")
        if self.rp_pos is None or self.rp_pos >= self.rp_total - 1e-6:
            self.rp_pos = 0.0
        self.rp_playing = True
        self.btn_play.setText("Pause")
        self.rp_last = time.monotonic()
        self.rp_timer.start(0)

    def replay_tick(self) -> None:
        if not self.rp_playing or self.rp_pos is None:
            return
        now = time.monotonic()
        speed = float(self.seg_speed.current() or 16)
        pos = self.rp_pos + (now - self.rp_last) * speed
        self.rp_last = now
        if pos >= self.rp_total:
            self.rp_playing = False
            self.btn_play.setText("Play")
            self.replay_stop()
            self.toast.say("Replay finished: this is the full result")
            return
        self._replay_show(pos)
        self.rp_timer.start(40)

    def replay_stop(self, refresh: bool = True) -> None:
        self.rp_playing = False
        self.rp_pos = None
        if hasattr(self, "btn_play"):
            self.btn_play.setText("Play")
            self.replay_badge.hide()
            self.table.set_cursor(None)
            self.timeline.set_position(self.rp_total)
            if self.rp_total:
                self.replay_text.setText(f"{self.rp_total:.0f} s recorded. Play to watch the analysis build up as it would live.")
        self.result = self.full
        if refresh:
            self.refresh()

    # ======================================================================================================= export
    def _need_full(self) -> Optional[Result]:
        """The full result, for anything that leaves the app.  A replay in progress is ended first, so that what
        is exported is what the screen shows."""
        if self.full is None:
            self.toast.say("Open a tune and logs first")
        elif self.rp_pos is not None:
            self.replay_stop()
        return self.full

    def save_tune(self) -> None:
        res = self._need_full()
        if res is None:
            return
        path, _ = QFileDialog.getSaveFileName(self, "Save the corrected tune", export.suggested_tune_name(self.tune.path),
                                              "TunerStudio tune (*.msq)")
        if not path:
            return
        if os.path.normcase(os.path.abspath(path)) == os.path.normcase(os.path.abspath(self.tune.path)):
            QMessageBox.warning(self, "Not saved", "Choose a new file name: the original tune is never overwritten.")
            return
        try:
            export.save_tune(res, path)
        except (OSError, MsqError) as e:
            QMessageBox.warning(self, "Not saved", str(e))
            return
        self.toast.say(f"Saved {os.path.basename(path)}: only the VE tables differ from the original")

    def copy_table(self, cyl: int) -> None:
        res = self._need_full()
        if res is None or cyl not in res.cylinders:
            return
        if cyl == FRONT and self.one_table():
            return self.toast.say("This tune has one VE table for both cylinders: copy the rear table.")
        QGuiApplication.clipboard().setText(export.paste_block(self.tune, cyl, res.cylinders[cyl].new))
        self.toast.say(f"{CYL_NAME[cyl]} VE table copied. In TunerStudio select the whole table and paste.")

    def save_report(self) -> None:
        res = self._need_full()
        if res is None:
            return
        base = os.path.splitext(self.tune.path)[0] + " - report.txt"
        path, _ = QFileDialog.getSaveFileName(self, "Save the report", base, "Text (*.txt)")
        if not path:
            return
        try:
            with open(path, "w", encoding="utf-8") as fh:
                # with the overrides, so the report says which numbers a person chose
                fh.write(export.text_report(res, self.overrides))
        except OSError as e:
            QMessageBox.warning(self, "Not saved", str(e))
            return
        self.toast.say(f"Saved {os.path.basename(path)}")

    def save_session(self) -> None:
        if self.tune is None:
            return self.toast.say("Open a tune first")
        base = os.path.splitext(self.tune.path)[0] + ".tasession"
        path, _ = QFileDialog.getSaveFileName(self, "Save the session", base, "Tune Analyze session (*.tasession)")
        if not path:
            return
        try:
            export.save_session(path, self.tune.path, [lg.path for lg in self.logs], self.settings, self.overrides)
        except OSError as e:
            # said aloud: a session that silently was not written loses the choices made for the cells
            QMessageBox.warning(self, "Not saved", str(e))
            return
        self.toast.say(f"Saved {os.path.basename(path)}")

    def open_session(self) -> None:
        path, _ = QFileDialog.getOpenFileName(self, "Open a session", self._dir(), "Tune Analyze session (*.tasession)")
        if path:
            self.load_session_file(path)

    def load_session_file(self, path: str) -> None:
        path = os.path.abspath(path)
        unused: List[str] = []
        try:
            tune_path, logs, settings, overrides = export.load_session(path, unused)
        except (OSError, ValueError, KeyError, TypeError, AttributeError) as e:
            QMessageBox.warning(self, "Session not opened", f"{os.path.basename(path)} is not a session this app wrote ({e}).")
            return
        # The tune first, and nothing else until it is open: a session that cannot bring its tune must not lay
        # its logs and settings under the tune and the choices of whatever was on screen.
        try:
            if not tune_path:
                raise MsqError("the session names no tune")
            tune = tune_mod.load_tune(tune_path)
        except (MsqError, OSError) as e:
            QMessageBox.warning(self, "Session not opened",
                                f"The tune of {os.path.basename(path)} could not be opened, so nothing was changed.\n\n{e}")
            return
        with self._one_toast():
            self.settings = settings
            self._take_tune(tune, tune_path)
            self.overrides = dict(overrides)        # as saved, also where a choice has nothing to work with now
            # ... except choices for cells this tune's table does not have (the tune file was rewritten with
            # another table size since the session was saved): they are dropped, and said to be
            rows, cols = self.tune.shape
            outside = [key for key in self.overrides if not (0 <= key[1] < rows and 0 <= key[2] < cols)]
            for key in outside:
                del self.overrides[key]
            if outside:
                self._say(f"The tune's VE table is {rows} x {cols} now: your saved choices for {_cells(len(outside))} "
                          "outside it were dropped.")
            if self.one_table():
                # One table for both cylinders is set in the Rear view; the Front view is locked.  A choice stored
                # for a front cell (by a session from before that lock) could be neither seen to act nor taken back.
                front = [key for key in self.overrides if key[0] == FRONT]
                for key in front:
                    del self.overrides[key]
                if front:
                    self._say(f"This tune has {ONE_TABLE}: your saved choices for {_cells(len(front))} of the front "
                              "table were dropped (the table is set in the Rear view).")
            self.logs, self.left_out = [], []
            missing = [p for p in logs if not os.path.exists(p)]
            self.add_logs([p for p in logs if os.path.exists(p)])
        if unused:
            QMessageBox.warning(self, "Some saved settings were not used",
                                "These settings of the session hold values that cannot be used. They were left at their "
                                "defaults, so the result may not be the one that was saved:\n\n"
                                + "\n".join(setting_name(n) for n in unused))
        if missing:
            # fewer logs is another analysis: say so rather than show a result that looks like the saved one
            QMessageBox.warning(self, "Logs of this session are missing",
                                "These logs were not found, so the result is not the one that was saved:\n\n" + "\n".join(missing))
