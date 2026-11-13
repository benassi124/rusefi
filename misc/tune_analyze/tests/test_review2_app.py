"""The desktop app: one test for each thing the second review found in it (synthetic engines, no real files).

The window is driven on Qt's "offscreen" platform, where message boxes, file dialogs, context menus and toasts are
replaced by recorders.  That platform has no real fonts, so these tests check what must hold whatever a text
measures; the pixel figures (the smallest window, what fits at 1536 px) are checked by one test that starts the
app on the desktop's own platform, off screen, and is skipped where there is none.
"""
import json
import os
import subprocess
import sys
from types import SimpleNamespace

import numpy as np
import pytest

import synth
from ta import analyze as A
from ta import export
from ta import tune as tune_mod
from ta.evidence import GATES
from ta.msq import Msq
from ta.settings import Settings
from ta.tune import FRONT, REAR

pytest.importorskip("PySide6")
from PySide6.QtCore import QEvent, QPoint, QPointF, Qt            # noqa: E402
from PySide6.QtGui import QFont, QFontMetricsF, QWheelEvent       # noqa: E402
from PySide6.QtTest import QTest                                  # noqa: E402
from PySide6.QtWidgets import QApplication, QLabel, QMenu, QMessageBox, QScrollArea, QSlider   # noqa: E402

INFO = '"rusEFI test.hd81"\n"Capture Date: Mon Jan 01 00:00:00 PST 2026"\n'
TIMING = '<constant digits="1" name="ignitionTiming" units="deg">{}</constant>\r\n'
LEFT, NO_MOD = Qt.MouseButton.LeftButton, Qt.KeyboardModifier.NoModifier
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def _flat(value):
    return lambda rpm, load: np.full(np.shape(rpm), value)


def _write_tune(tmp_path, name, text):
    path = tmp_path / name
    path.write_bytes(text.encode("latin-1"))
    return str(path)


def _write_log(tmp_path, name, error=None, tables=None, embed=None, plan=None, cut=None, **kw):
    """A ride on the synthetic engine.  ``embed``: the tune text the log carries.  ``cut``: keep the first records only."""
    rear, front = tables if tables is not None else synth.base_tables()
    t, cols = synth.simulate(plan or synth.grid_plan(seconds=3.0), rear, front, error or {REAR: _flat(1.06), FRONT: _flat(0.97)}, **kw)
    if cut is not None:
        t, cols = t[:cut], {k: v[:cut] for k, v in cols.items()}
    path = str(tmp_path / name)
    if embed is not None:
        synth.write_mlg(path, synth.CHANNELS, cols, t, info=INFO + embed + "\0")
    else:
        synth.write_mlg(path, synth.CHANNELS, cols, t)
    return path


def _bike(tmp_path, name="bike", **kw):
    rear, front = synth.base_tables()
    return _write_tune(tmp_path, f"{name}.msq", synth.make_msq(rear, front)), _write_log(tmp_path, f"{name}.mlg", **kw)


@pytest.fixture()
def gui(monkeypatch):
    """The main window with everything that would block or reach the desktop replaced by a recorder."""
    from ta_gui import widgets
    from ta_gui import window as window_mod

    app = QApplication.instance() or QApplication([])
    rec = SimpleNamespace(app=app, shown=[], toasts=[], asked=[], menus=[], save="", open="", pick=None)
    monkeypatch.setattr(window_mod.QMessageBox, "warning",
                        lambda _parent, title, text, *a, **k: rec.shown.append((title, text)) or QMessageBox.StandardButton.Ok)
    real_say = widgets.Toast.say

    def say(self, text, ms=0):
        rec.toasts.append(text)
        return real_say(self, text, ms)

    monkeypatch.setattr(widgets.Toast, "say", say)

    def save_name(_parent, title, start, filt="", *a, **k):
        rec.asked.append((title, start, filt))
        return rec.save, filt

    def open_name(_parent, title, start, filt="", *a, **k):
        rec.asked.append((title, start, filt))
        return rec.open, filt

    monkeypatch.setattr(window_mod.QFileDialog, "getSaveFileName", staticmethod(save_name))
    monkeypatch.setattr(window_mod.QFileDialog, "getOpenFileName", staticmethod(open_name))

    class Menu(QMenu):
        """A context menu that is never shown: it records its entries and triggers the one named in ``rec.pick``."""

        def exec(self, *a, **k):
            rec.menus.append({x.text(): x.isEnabled() for x in self.actions()})
            want, rec.pick = rec.pick, None
            for x in self.actions():
                if x.text() == want and x.isEnabled():
                    x.trigger()

    monkeypatch.setattr(window_mod, "QMenu", Menu)
    rec.win = window_mod.MainWindow(dark=False)
    rec.win.show()
    app.processEvents()
    yield rec
    rec.win.close()
    rec.win.deleteLater()               # or every later window pays for restyling this one too
    app.sendPostedEvents(None, QEvent.Type.DeferredDelete)
    app.processEvents()


def _pump(gui, n=4):
    for _ in range(n):
        gui.app.processEvents()


def _expected(cr, cell, share):
    """About the value a cell takes when ``share`` of its change is applied (the engine rounds after scaling)."""
    return float(cr.old[cell]) + share * (float(cr.new[cell]) - float(cr.old[cell]))


# ---- G1: the share slider ----------------------------------------------------------------------------------------------
def test_the_share_slider_applies_whatever_its_label_says(gui, tmp_path):
    win, insp = gui.win, gui.win.inspector
    win.open_paths(list(_bike(tmp_path)))
    cell = (3, 3)
    win.table.select(cell)
    full = win.full.cylinders[REAR]
    assert abs(full.new[cell] - full.old[cell]) > 2.0
    key = (REAR,) + cell
    slider = insp.scale

    def agree(share):
        """Label, stored choice, table and panel all say ``share``."""
        assert insp.scale_label.text() == f"Apply {round(share * 100)} % of the change"
        assert win.overrides.get(key) == (None if share >= 1.0 else (A.AUTO, share))
        now = float(win.full.cylinders[REAR].new[cell])
        assert now == pytest.approx(_expected(full, cell, share), abs=0.11)
        assert now == float(A.redecide(win.full, {key: (A.AUTO, share)}).cylinders[REAR].new[cell])
        assert insp.t_new.value.text() == f"{now:.1f}"

    agree(1.0)
    for _ in range(4):                                              # arrow keys
        QTest.keyClick(slider, Qt.Key.Key_Left)
    agree(0.8)
    QTest.keyClick(slider, Qt.Key.Key_Home)                         # Home: none of the change
    agree(0.0)
    win.copy_table(REAR)                                            # the copied block holds the tune's value there
    from PySide6.QtGui import QGuiApplication
    rows = [line.split("\t") for line in QGuiApplication.clipboard().text().split("\r\n")]
    assert float(rows[full.old.shape[0] - 1 - cell[0]][cell[1]]) == pytest.approx(float(full.old[cell]), abs=0.051)
    QTest.keyClick(slider, Qt.Key.Key_End)
    agree(1.0)
    QTest.keyClick(slider, Qt.Key.Key_PageDown)                     # page keys
    agree(slider.value() / 20.0)
    assert slider.value() < 20
    slider.triggerAction(QSlider.SliderAction.SliderToMaximum)
    agree(1.0)

    # the wheel: it moves the slider only while the slider has the keyboard, and then it applies
    def wheel(notches):
        pos = QPointF(slider.rect().center())
        ev = QWheelEvent(pos, QPointF(slider.mapToGlobal(pos.toPoint())), QPoint(0, 0), QPoint(0, 120 * notches),
                         Qt.MouseButton.NoButton, NO_MOD, Qt.ScrollPhase.NoScrollPhase, False)
        QApplication.sendEvent(slider, ev)
        return ev.isAccepted()

    slider.hasFocus = lambda: False
    assert wheel(-2) is False                                       # left for the panel to scroll with
    agree(1.0)
    slider.hasFocus = lambda: True
    wheel(-2)
    assert slider.value() < 20
    agree(slider.value() / 20.0)

    # a drag: the label follows the handle, the share is applied when the handle is let go
    slider.setSliderDown(True)
    slider.setValue(10)
    assert insp.scale_label.text() == "Apply 50 % of the change" and win.overrides.get(key) != (A.AUTO, 0.5)
    slider.setSliderDown(False)
    agree(0.5)

    # a click on the groove, however the style takes it (a jump to the spot, or a page step)
    QTest.mouseClick(slider, LEFT, NO_MOD, QPoint(4, slider.height() // 2))
    agree(slider.value() / 20.0)
    assert slider.value() < 10

    # and what is saved is what the label says
    gui.save = str(tmp_path / "saved.msq")
    win.save_tune()
    saved = tune_mod.load_tune(gui.save).ve[REAR].values[cell]
    assert saved == pytest.approx(_expected(full, cell, slider.value() / 20.0), abs=0.11)
    assert saved == pytest.approx(float(win.full.cylinders[REAR].new[cell]), abs=0.001)


# ---- G2: a choice that cannot be honoured ---------------------------------------------------------------------------------
def _half_ridden(tmp_path):
    """A ride above 35 kPa only: the two lowest load rows have no readings and nothing to mirror."""
    return _bike(tmp_path, plan=synth.grid_plan(seconds=3.0, loads=[40, 55, 70, 85, 100]))


def test_a_choice_that_cannot_be_honoured_is_neither_offered_nor_stored(gui, tmp_path):
    win, insp = gui.win, gui.win.inspector
    win.open_paths(list(_half_ridden(tmp_path)))
    cr = win.full.cylinders[REAR]
    empty, ridden = (1, 3), (2, 3)
    assert not np.isfinite(cr.mirror_ve[empty]) and not np.isfinite(cr.measured_pct[empty])
    assert np.isfinite(cr.mirror_ve[ridden]) and np.isfinite(cr.measured_pct[ridden])

    # one cell without readings: the panel's buttons and the menu's entries for it are off, and say why
    win.table.select(empty)
    for mode in (A.MIRROR, A.USE_MEASURED):
        assert not insp.choice_buttons[mode].isEnabled()
        assert "Not possible in this cell" in insp.choice_buttons[mode].toolTip()
    for mode in (A.AUTO, A.FILL, A.KEEP):
        assert insp.choice_buttons[mode].isEnabled()
    gui.pick = "Mirror the other cylinder"
    win.table_menu(QPoint(0, 0))
    assert gui.menus[-1] == {"Follow the analyzer": True, "Use the readings": False, "Fill from neighbours": True,
                             "Mirror the other cylinder": False, "Keep the tune's value": True}
    assert win.overrides == {}
    for mode in (A.MIRROR, A.USE_MEASURED):                          # asked for all the same: nothing is stored
        win.apply_mode(mode)
        assert win.overrides == {} and not win.table.overridden
        assert "Nothing was changed" in gui.toasts[-1]
    assert "You chose" not in insp.why.text()

    # a block of both kinds: the choice is offered, goes to the cells that can take it, and a toast counts the rest
    win.table.select((0, 3))
    win.table.select((3, 4), extend=True)
    block = win.table.selected_cells()
    assert len(block) == 8
    assert insp.choice_buttons[A.MIRROR].isEnabled() and insp.choice_buttons[A.USE_MEASURED].isEnabled()
    gui.pick = "Mirror the other cylinder"
    win.table_menu(QPoint(0, 0))
    assert gui.menus[-1]["Mirror the other cylinder"] is True
    took = {(r, c) for (cyl, r, c), (mode, _s) in win.overrides.items() if cyl == REAR and mode == A.MIRROR}
    assert took == {(r, c) for r, c in block if r >= 2} and len(took) == 4
    assert win.table.overridden == took
    assert gui.toasts[-1].startswith("4 of the 8 selected cells were left as they were: ")
    now = win.full.cylinders[REAR]
    for r, c in block:
        if r >= 2:
            assert now.new[r, c] == pytest.approx(cr.mirror_ve[r, c], abs=0.06)
        else:
            assert now.new[r, c] == cr.new[r, c]
    win.table.select(empty)
    assert not insp.choice_buttons[A.MIRROR].isChecked() and "You chose" not in insp.why.text()
    # the panel's own button on a block does the same
    win.overrides.clear()
    win.redecide()
    win.table.select((1, 5))
    win.table.select((2, 5), extend=True)
    QTest.mouseClick(insp.choice_buttons[A.USE_MEASURED], LEFT)
    assert win.overrides == {(REAR, 2, 5): (A.USE_MEASURED, 1.0)}
    assert gui.toasts[-1].startswith("1 of the 2 selected cells was left as it was: ")


def test_during_a_replay_a_choice_needs_data_on_screen_as_well(gui, tmp_path):
    win, insp = gui.win, gui.win.inspector
    win.open_paths(list(_bike(tmp_path)))
    late = (6, 3)                                                   # ridden in the last part of the log
    assert np.isfinite(win.full.cylinders[REAR].measured_pct[late])
    win.replay_seek(win.rp_total * 0.3)
    assert not np.isfinite(win.result.cylinders[REAR].measured_pct[late])
    win.table.select(late)
    assert not insp.choice_buttons[A.USE_MEASURED].isEnabled() and not insp.choice_buttons[A.MIRROR].isEnabled()
    win.apply_mode(A.USE_MEASURED)
    assert win.overrides == {}                                      # the screen shows no readings there yet
    win.replay_stop()
    assert insp.choice_buttons[A.USE_MEASURED].isEnabled()
    win.apply_mode(A.USE_MEASURED)
    assert win.overrides == {(REAR,) + late: (A.USE_MEASURED, 1.0)}


def test_overrides_of_a_saved_session_are_kept_as_saved(gui, tmp_path):
    tune_path, log_path = _half_ridden(tmp_path)
    session = str(tmp_path / "work.tasession")
    saved = {(REAR, 1, 3): (A.MIRROR, 1.0), (REAR, 2, 3): (A.KEEP, 0.5)}        # the first has nothing to mirror
    export.save_session(session, tune_path, [log_path], Settings(), saved)
    gui.win.open_paths([session])
    assert gui.win.overrides == saved and gui.shown == []


# ---- G3: a tune that came out of a log -----------------------------------------------------------------------------------
def _two_rides(tmp_path, tables_differ=False):
    rear, front = synth.base_tables()
    rear2 = rear.copy()
    if tables_differ:
        rear2[2:5, 1:6] = np.round(rear2[2:5, 1:6] * 1.05, 1)
    monday = _write_log(tmp_path, "monday ride.mlg", embed=synth.make_msq(rear, front, extra=TIMING.format("10.0")))
    tuesday = _write_log(tmp_path, "tuesday ride.mlg", tables=(rear2, front), seed=7,
                         embed=synth.make_msq(rear2, front, extra=TIMING.format("14.0")))
    return monday, tuesday


def test_a_tune_that_came_out_of_a_log_leaves_with_it(gui, tmp_path):
    win = gui.win
    monday, tuesday = _two_rides(tmp_path)
    win.open_paths([monday])
    assert win.tune.msq.number("ignitionTiming") == 10.0
    win.table.select((3, 3))
    win.apply_mode(A.KEEP)
    win.clear_logs()
    assert win.tune is None and win.overrides == {} and win.result is None
    assert "came out of the logs" in gui.toasts[-1] and "1 cell" in gui.toasts[-1]
    win.open_paths([tuesday])                                       # the next log's own tune is taken
    assert win.tune.msq.number("ignitionTiming") == 14.0 and os.path.basename(win.tune.path) == "tuesday ride.mlg"
    gui.save = str(tmp_path / "out.msq")
    win.save_tune()
    assert gui.asked[-1][1].endswith("tuesday ride - analyzed.msq")
    assert Msq.from_file(gui.save).number("ignitionTiming") == 14.0
    # a tune opened from a file of its own stays when the logs go
    tune_path, log_path = _bike(tmp_path)
    win.open_paths([tune_path, log_path])
    win.clear_logs()
    assert win.tune is not None and os.path.basename(win.tune.path) == "bike.msq" and not win.tune_from_log


@pytest.mark.parametrize("tables_differ,count,tables", [(False, "1 setting (ignitionTiming)", "not in the VE tables"),
                                                        (True, "2 settings (ignitionTiming)", "the VE tables among them")])
def test_a_log_that_carries_another_tune_is_pointed_out(gui, tmp_path, tables_differ, count, tables):
    win = gui.win
    monday, tuesday = _two_rides(tmp_path, tables_differ)
    win.open_paths([monday])
    assert gui.toasts == ["Using the tune embedded in monday ride.mlg"]
    assert not any("tune of its own" in n for n in win.full.notes)  # nothing to remark on while there is one log
    win.add_logs([tuesday])
    note = next(n for n in win.full.notes if "carries a tune of its own" in n)
    assert note.startswith("tuesday ride.mlg carries a tune of its own that differs from the tune in use (monday ride.mlg) in "
                           f"{count}, {tables}")
    assert "choose that log under Open tune" in note
    assert gui.toasts[-1] == note                                   # said when the log came in ...
    assert note in win.notes.toolTip()                              # ... and readable afterwards
    assert win.tune.msq.number("ignitionTiming") == 10.0            # nothing is switched behind the user's back
    # "Open tune" takes a log that carries its tune, and choosing it switches
    gui.open = tuesday
    win.ask_tune()
    assert "*.mlg" in gui.asked[-1][2]
    assert win.tune.msq.number("ignitionTiming") == 14.0 and len(win.logs) == 2
    assert any(n.startswith("monday ride.mlg carries a tune of its own") for n in win.full.notes)
    assert not any(n.startswith("tuesday ride.mlg carries a tune of its own") for n in win.full.notes)


def test_a_log_whose_own_tune_is_the_tune_in_use_is_not_remarked_on(gui, tmp_path):
    from ta_gui.window import tune_differences

    rear, front = synth.base_tables()
    text = synth.make_msq(rear, front, extra=TIMING.format("10.0"))
    tune_path = _write_tune(tmp_path, "bike.msq", text)
    gui.win.open_paths([tune_path, _write_log(tmp_path, "ride.mlg", embed=text)])
    assert not any("tune of its own" in n for n in gui.win.full.notes) and gui.toasts == []
    # the same value written another way is no difference, and neither is the space the firmware keeps free
    other = Msq(text.replace(">10.0<", ">10<").replace("</page>", '<constant name="UNALLOCATED_SPACE_1">7</constant>\r\n</page>'))
    assert tune_differences(Msq(text), other) == []
    assert tune_differences(Msq(text), Msq(text.replace(">10.0<", ">12.0<"))) == ["ignitionTiming"]
    # Neither is what nobody set.  Of 70 real logs that carry a tune, 5 were remarked on against their own tune
    # file: for the tables the ECU learns while running, for what identifies the ECU, and for a script whose line
    # ends the two files write differently.
    def with_extras(line_end, learned, uid, revision, tick=10):
        extra = (f'<constant name="luaScript">"function onTick(){line_end}  setTickRate({tick}){line_end}end"</constant>\r\n'
                 f'<constant cols="2" digits="1" name="ltft_table_bank1" rows="1" units="%">\r\n         {learned} \r\n'
                 f'      </constant>\r\n<constant name="device_uid1">{uid}</constant>\r\n'
                 f'<constant name="hwRevision">{revision}</constant>\r\n')
        return Msq(text.replace("</page>", extra + "</page>"))

    as_file = with_extras("\r\n", "0.0 0.0", 11, 3)
    as_log = with_extras("\n", "1.5 -2.0", 77, 4)
    assert tune_differences(as_file, as_log) == []
    assert tune_differences(as_log, with_extras("\n", "1.5 -2.0", 77, 4, tick=20)) == ["luaScript"]


# ---- G4: the slice chart's marks ---------------------------------------------------------------------------------------------
def test_the_slice_marks_the_readings_where_use_the_readings_puts_the_cell(tmp_path):
    from ta import mlg
    from ta_gui import cellinfo
    from ta_gui.theme import LIGHT

    rear, front = synth.base_tables()

    def rich(rpm, load):                        # 26 % and 34 % too much fuel in two corners, 2 % too little elsewhere
        e = np.full(np.shape(rpm), 1.02)
        e = np.where((rpm < 1800) & (load < 35), 0.74, e)
        return np.where((rpm > 3700) & (load < 35), 0.66, e)

    log = mlg.read_mlg(_write_log(tmp_path, "rich.mlg", error={REAR: rich, FRONT: _flat(0.99)}, plan=synth.grid_plan(seconds=4.0),
                                  target=0.95, stft=(-15.0, 0.0)))
    res = A.analyze(tune_mod.tune_from_msq(Msq(synth.make_msq(rear, front))), [log], Settings())
    cr = res.cylinders[REAR]
    seen = 0
    for cell in ((0, 0), (0, 7), (3, 3)):
        asked = float(cellinfo.slice_data(res, REAR, cell, True, LIGHT).asked[cell[1]])
        forced = float(A.redecide(res, {(REAR,) + cell: (A.USE_MEASURED, 1.0)}).cylinders[REAR].new[cell])
        assert asked == pytest.approx(forced, abs=0.06)
        seen += cr.measured_pct[cell] < -25.0
    assert seen == 2                                # both rich corners were among them
    # at the limit the mark sits at tune x 0.70, not at tune / 1.30
    asked = float(cellinfo.slice_data(res, REAR, (0, 7), True, LIGHT).asked[7])
    assert cr.measured_pct[0, 7] < -31.0 and asked == pytest.approx(cr.old[0, 7] * 0.70, abs=0.06)


# ---- G5: what bold means in the Swing view -------------------------------------------------------------------------------
def test_the_swing_view_says_what_bold_means(tmp_path):
    from ta import mlg
    from ta_gui.theme import LIGHT
    from ta_gui.views import build_view

    def swing(cyl, rpm, load):
        return np.where(load < 35, 0.06 if cyl == REAR else 0.03, 0.0)

    rear, front = synth.base_tables()
    log = mlg.read_mlg(_write_log(tmp_path, "swing.mlg", error={REAR: _flat(1.0), FRONT: _flat(1.0)}, swing=swing, rate=100.0,
                                  plan=synth.grid_plan(seconds=6.0)))
    res = A.analyze(tune_mod.tune_from_msq(Msq(synth.make_msq(rear, front))), [log], Settings(cross_check=False))
    cr = res.cylinders[REAR]
    vd = build_view(res, REAR, "swing", LIGHT)
    assert vd.legend.caption == "Swing per engine cycle, plus and minus (bold: flagged, over 2.0 % and clearly more than noise)"
    rule = A.cycle_swing(cr.stats, res.settings) & (cr.status != A.UNVISITED)
    assert rule.sum() >= 8 and np.array_equal(vd.emphasis, rule)
    assert (cr.status[vd.emphasis] == A.NOISY).all()                # every bold cell is a flagged one
    # a cell over the limit that noise could explain is not flagged for it, and not bold: the caption covers it
    stats = cr.stats
    over = np.argwhere(vd.emphasis)[0]
    stats.cycle_ratio[tuple(over)] = 1.0
    assert not build_view(res, REAR, "swing", LIGHT).emphasis[tuple(over)]
    assert stats.cycle_amp[tuple(over)] * 100 > res.settings.cycle_swing_limit_pct


# ---- G6: every note can be read ----------------------------------------------------------------------------------------------
def test_every_note_can_be_read_in_the_app_and_the_analysis_comes_first(gui, tmp_path):
    win = gui.win
    # the front cylinder reads 20 % rich everywhere: under power the two are further apart than cylinders are
    win.open_paths(list(_bike(tmp_path, error={REAR: _flat(1.0), FRONT: _flat(0.80)})))
    own = A.result_notes(win.full)
    assert len(own) == 1 and "one wideband may be reading off" in own[0]
    assert win.full.notes[0] == own[0]                              # what the analysis found leads the list
    files = [f"file note number {i}: " + "something a reader should know about the logs " * 3 for i in range(1, 7)]
    win.full.notes = own + files
    win.refresh()
    _pump(gui)
    strip = win.notes
    assert strip.isVisible()
    for note in own + files:                                        # one hover away ...
        assert note in strip.toolTip()
    assert strip.notes() == own + files
    shown = strip.text()
    assert shown.startswith(own[0][:60])
    assert 0 < strip.hidden_count() < 7 and f"(+{strip.hidden_count()} more: click to read all)" in shown
    assert files[-1].strip() not in shown
    pop = strip.make_popup()                                        # ... and one click away
    try:
        for note in own + files:
            assert note in pop.body.text()
    finally:
        pop.close()
    QTest.mouseClick(strip, LEFT)
    assert strip._popup is not None and strip._popup.isVisible()
    strip._popup.close()
    # the strip never takes more than two lines, however many notes there are and however narrow it is
    line = strip._line_height()
    for width in (1900, 1500, 900):
        win.resize(width, 900)
        _pump(gui)
        assert line <= strip.height() <= 2 * line
        assert len(strip._lines) <= 2 and strip.hidden_count() >= 1
    # with no room even for the first note, that note is cut with a mark and the pointer to the rest stays
    lines, hidden = strip._fit(260.0, 1)
    assert len(lines) == 1 and "…" in lines[0] and lines[0].endswith("more: click to read all)") and hidden == len(files)


# ---- G7: a report or session that cannot be written ------------------------------------------------------------------------------
def test_a_report_or_session_that_cannot_be_written_says_not_saved(gui, tmp_path):
    win = gui.win
    win.open_paths(list(_bike(tmp_path)))
    gui.save = str(tmp_path / "no such folder" / "out.txt")
    for action in (win.act_report, win.act_save_session, win.act_save):
        shown, toasts = len(gui.shown), len(gui.toasts)
        action.trigger()                                            # must not raise out of the slot
        assert [title for title, _text in gui.shown[shown:]] == ["Not saved"]
        assert gui.toasts[toasts:] == []
    gui.save = str(tmp_path / "report.txt")
    win.act_report.trigger()
    assert gui.toasts[-1] == "Saved report.txt" and os.path.exists(gui.save)


# ---- G8: relative paths ----------------------------------------------------------------------------------------------------
def test_paths_given_relative_are_made_absolute(gui, tmp_path, monkeypatch):
    win = gui.win
    _bike(tmp_path)
    monkeypatch.chdir(tmp_path)
    win.open_paths(["bike.msq", "bike.mlg"])                        # as the command line of the readme gives them
    assert win.result is not None
    assert os.path.isabs(win.tune.path) and all(os.path.isabs(lg.path) for lg in win.logs)
    gui.save = str(tmp_path / "work.tasession")
    win.save_session()
    assert os.path.isabs(gui.asked[-1][1])                          # the dialog starts next to the tune
    with open(gui.save, "r", encoding="utf-8") as fh:
        d = json.load(fh)
    assert os.path.isabs(d["tune"]) and all(os.path.isabs(p) for p in d["logs"])
    monkeypatch.chdir(os.path.dirname(str(tmp_path)))
    win.clear_logs()
    win.open_paths([os.path.relpath(gui.save)])                     # a session named relative opens too
    assert win.result is not None and len(win.logs) == 1 and gui.shown == []


# ---- G9: the wheel in Settings ----------------------------------------------------------------------------------------------
def test_the_wheel_over_a_setting_scrolls_the_list_unless_the_box_has_the_keyboard(gui):
    from ta_gui.settings_dialog import SettingsDialog

    dlg = SettingsDialog(Settings(), gui.win)
    dlg.adv_toggle.setChecked(True)
    dlg.show()
    _pump(gui)
    area = dlg.findChild(QScrollArea)
    bar = area.verticalScrollBar()
    assert bar.maximum() > 0

    def wheel(box, notches=-1):
        """One wheel turn over ``box``, passed up the parents as Qt passes a real one.  Returns who took it."""
        centre = box.mapTo(dlg, box.rect().center())
        w = dlg.childAt(centre) or box
        while w is not None:
            ev = QWheelEvent(QPointF(w.mapFrom(dlg, centre)), QPointF(dlg.mapToGlobal(centre)), QPoint(0, 0), QPoint(0, 120 * notches),
                             Qt.MouseButton.NoButton, NO_MOD, Qt.ScrollPhase.NoScrollPhase, False)
            QApplication.sendEvent(w, ev)
            if ev.isAccepted() or w.isWindow():
                return w
            w = w.parentWidget()

    boxes = [dlg.spins[name] for name in ("max_change_pct", "delay_cycles", "min_seconds")] + [dlg.blend]
    for box in boxes:
        assert box.focusPolicy() == Qt.FocusPolicy.StrongFocus      # a wheel turn does not hand it the keyboard either
        bar.setValue(0)
        area.ensureWidgetVisible(box)
        _pump(gui)
        value = box.currentIndex() if box is dlg.blend else box.value()
        box.hasFocus = lambda: False
        before = bar.value()
        took = wheel(box)
        assert (box.currentIndex() if box is dlg.blend else box.value()) == value
        assert took is not box and bar.value() > before             # the list scrolled instead
    dlg._accept()
    assert dlg.result_settings.to_dict() == Settings().to_dict()
    # with the keyboard in the box the wheel steps it, as before
    box = dlg.spins["max_change_pct"]
    box.hasFocus = lambda: True
    wheel(box)
    assert box.value() == 29.0
    dlg.close()


# ---- G13: what the Settings dialog says ---------------------------------------------------------------------------------------
def test_settings_show_the_unit_of_the_tune_s_load_axis(gui, tmp_path):
    from ta_gui.settings_dialog import SettingsDialog

    win = gui.win
    tune_path, log_path = _bike(tmp_path)
    win.open_paths([tune_path, log_path])
    dlg = SettingsDialog(win.settings, win)                         # asks the window it belongs to
    assert dlg.spins["steady_load"].suffix() == " kPa" and dlg.spins["step_load"].suffix() == " kPa"
    dlg.close()
    rear, front = synth.base_tables()
    text = synth.make_msq(rear, front).replace('"Speed Density"', '"Alpha-N"')
    text = text.replace('name="veLoadBins" rows="7" units="kPa"', 'name="veLoadBins" rows="7" units="%"')
    assert 'units="%">' in text and "Alpha-N" in text
    win.open_paths([_write_tune(tmp_path, "tps.msq", text)])
    assert win.tune.facts["ve_load_axis"] == "TPS" and win.table.load_units == "%"
    dlg = SettingsDialog(win.settings, win)
    assert dlg.spins["steady_load"].text() == "4.0 % TPS" and dlg.spins["step_load"].text() == "10 % TPS"
    assert dlg.spins["steady_rpm_pct"].suffix() == " %"             # other settings keep their own units
    dlg.close()
    assert win.load_unit() == "% TPS"
    assert SettingsDialog(Settings()).load_unit == "kPa"            # no window and no tune: the usual axis


def test_the_fill_setting_says_what_holds_when_it_is_off(gui, tmp_path):
    from ta import mlg
    from ta_gui.settings_dialog import SettingsDialog

    dlg = SettingsDialog(Settings(), gui.win)
    captions = [lb.text() for lb in dlg.findChildren(QLabel)]
    caption = next(c for c in captions if c.startswith("Off: flagged cells keep the tune's value"))
    assert "A cell where the cylinders disagree still loses the fuel its own readings object to" in caption
    dlg.close()
    # and that is what happens: with the throttle closed the front table is 25 % too rich and its sensor reads 4 % rich
    rear, front = synth.base_tables()
    light = np.asarray(synth.LOAD_BINS) < 35
    tuned = front.copy()
    tuned[light] = np.round(tuned[light] * 1.25, 1)
    tn = tune_mod.tune_from_msq(Msq(synth.make_msq(rear, tuned)))
    log = mlg.read_mlg(_write_log(tmp_path, "coast.mlg", tables=(rear, tuned), coast=lambda rpm, load: load < 35,
                                  error={REAR: _flat(0.97), FRONT: lambda rpm, load: np.where(load < 35, 0.96, 0.97)}))
    res = A.analyze(tn, [log], Settings(fill_flagged=False))
    cr = res.cylinders[FRONT]
    disagree = cr.status == A.DISAGREE
    assert disagree.sum() >= 8
    assert (cr.new[disagree] < cr.old[disagree] - 0.05).all()       # the fuel its own readings object to is taken out


# ---- G10: the legend and the table, the smallest window ---------------------------------------------------------------------
LONG_NOTES = [f"note {i}: " + "words that a reader of the result should be able to get at " * 3 for i in range(1, 7)]


def test_the_legend_never_lies_over_the_table_whatever_the_window_s_size(gui, tmp_path):
    win = gui.win
    win.open_paths(list(_bike(tmp_path)))
    win.full.notes = list(LONG_NOTES)
    win.refresh()
    _pump(gui)
    smallest = win.minimumSizeHint()
    # nothing under the top bar asks for a height that depends on its width: such a widget (the wrapped notes) took
    # more than the window had planned for, and the table card paid for it
    assert not win.stack.widget(1).layout().hasHeightForWidth()
    for tab in ("cycle", "replay", "data", "slice"):
        QTest.mouseClick(win.seg_lower.buttons[tab], LEFT)
        win.meters.set_rows([(f"where the time went, row {i}", 10.0 + i, i == 0) for i in range(12)])
        for size in ((900, 500), (smallest.width(), smallest.height() + 9), (smallest.width() + 130, smallest.height() + 19),
                     (smallest.width() + 400, smallest.height() + 200)):
            win.resize(*size)
            _pump(gui)
            assert win.minimumSizeHint() == smallest                # no tab makes the window's smallest size larger
            table, legend = win.table.geometry(), win.legend.geometry()
            assert table.y() + table.height() <= legend.y()         # the table ends above its legend
            assert table.height() >= win.table.minimumSizeHint().height()
            assert win.notes.height() <= 2 * win.notes._line_height()
    assert win.lower_stack.minimumSizeHint().height() == 120        # the Data use list asks for no more than a chart


# ---- G11: the tune chip ---------------------------------------------------------------------------------------------------
def test_the_window_s_smallest_width_does_not_depend_on_the_tune_s_name(gui, tmp_path):
    win = gui.win
    rear, front = synth.base_tables()
    short = _write_tune(tmp_path, "a.msq", synth.make_msq(rear, front))
    vehicle = '<constant name="vehicleName">"SE135FLTRX M8 Thunderheader - Wednesday night build"</constant>\r\n'
    long_ = _write_tune(tmp_path, "135 Phd 256 tps based base tune - analyzed - analyzed.msq", synth.make_msq(rear, front, extra=vehicle))
    win.open_paths([short, _write_log(tmp_path, "ride.mlg")])
    _pump(gui)
    width = win.minimumSizeHint().width()
    win.open_paths([long_])
    _pump(gui)
    assert win.result is not None and win.minimumSizeHint().width() == width
    win.open_paths([short])
    chip = win.chip_tune
    win.resize(chip.sizeHint().width() + width, 900)
    _pump(gui)
    assert not chip.is_cut() and chip.shown_text() == chip.text() and chip.text().startswith("a.msq")
    win.open_paths([long_])
    _pump(gui)
    assert chip.text().startswith("135 Phd 256 tps based base tune - analyzed - analyzed.msq") and "Wednesday night build" in chip.text()
    win.resize(900, 500)
    _pump(gui)
    assert chip.is_cut() and "…" in chip.shown_text() and chip.width() < chip.sizeHint().width()
    assert chip.toolTip().startswith(chip.text())                   # the whole text is one hover away
    assert long_ in chip.toolTip()                                  # and so is where the file lies
    win.resize(chip.sizeHint().width() + width, 900)
    _pump(gui)
    assert not chip.is_cut() and chip.shown_text() == chip.text()


# ---- G12: texts that run out of room ----------------------------------------------------------------------------------------
def test_no_text_is_cut_without_a_mark(gui, tmp_path):
    from ta_gui import theme
    from ta_gui.views import VIEWS
    from ta_gui.widgets import ElideLabel

    win = gui.win
    win.open_paths(list(_bike(tmp_path)))
    # the Data use list: its columns are measured from the texts they hold
    rows = [("Used", 100.0, True)] + [(title, 10.0, False) for _code, _key, title in GATES]
    win.meters.set_rows(rows)
    win.meters.resize(1000, 400)
    label_w, value_w = win.meters.columns()
    plain, bold = QFontMetricsF(theme.font(9.0)), QFontMetricsF(theme.font(9.0, QFont.Weight.DemiBold))
    assert label_w - 10 >= max((bold if emph else plain).horizontalAdvance(title) for title, _v, emph in rows)
    figures = QFontMetricsF(theme.font(9.0, tabular=True))
    assert value_w >= max(figures.horizontalAdvance(win.meters._figure(v, 210.0)) for _t, v, _e in rows)
    # titles, the replay read-out and badge, the tune chip, the log's name in the panel: all give way with a mark
    for lb in (win.slice_title, win.fold_title, win.data_title, win.replay_text, win.replay_badge, win.chip_tune,
               win.inspector.trace_caption, win.verdict_rows[REAR][1].rest):
        assert isinstance(lb, ElideLabel)
    win.table.select((3, 3))
    win.seg_lower.set_current("replay")
    win.set_lower("replay")
    _pump(gui)
    smallest = win.minimumSizeHint()
    win.replay_seek(win.rp_total / 2)
    win.resize(900, 500)
    _pump(gui)
    badge, readout = win.replay_badge, win.replay_text
    assert badge.isVisible() and badge.width() > 0 and badge.text().startswith("Replay: first ")
    assert win.minimumSizeHint() == smallest                        # the badge has its place whether it shows or not
    for lb in (badge, readout):
        if lb.is_cut():
            assert lb.shown_text().endswith("…") and lb.toolTip() == lb.text()
        else:
            assert lb.toolTip() == ""
    assert badge.shown_text().startswith("Replay")                  # never less than the word itself
    win.resize(smallest.width() + badge.sizeHint().width() + readout.sizeHint().width(), 900)
    _pump(gui)
    assert not badge.is_cut() and not readout.is_cut() and badge.toolTip() == "" and readout.toolTip() == ""
    win.replay_stop()
    assert win.minimumSizeHint() == smallest
    # the legend's caption
    for width in (smallest.width(), smallest.width() + 2000):
        win.resize(width, 900)
        _pump(gui)
        for view, _title, _tip in VIEWS:
            win.set_view(view)
            caption, shown = win.legend.spec.caption, win.legend.caption_shown()
            if shown != caption:
                assert shown.endswith("…") and win.legend.toolTip() == caption
            else:
                assert win.legend.toolTip() == ""
    assert win.legend.caption_shown() == win.legend.spec.caption    # at the wide size the last caption shows whole


_MEASURE = r'''
import json, os, sys
root, tune, log, platform = sys.argv[1:5]
sys.path[:0] = [root, os.path.join(root, "tests")]
os.environ["QT_QPA_PLATFORM"] = platform
from PySide6.QtCore import Qt
from PySide6.QtGui import QFontInfo
from PySide6.QtWidgets import QApplication, QLabel, QMessageBox
from ta_gui import theme
from ta_gui.views import VIEWS
from ta_gui.window import MainWindow

app = QApplication([])
app.setFont(theme.font())
QMessageBox.warning = staticmethod(lambda *a, **k: QMessageBox.StandardButton.Ok)
win = MainWindow(dark=False)
win.setAttribute(Qt.WidgetAttribute.WA_DontShowOnScreen, True)
win.show()
print("STARTED", flush=True)
win.open_paths([tune, log])
win.full.notes = ["note %d: " % i + "words that a reader of the result should be able to get at " * 3 for i in range(1, 7)]
win.refresh()
win.table.select((3, 3))


def pump():
    for _ in range(6):
        app.processEvents()


out = {"font": QFontInfo(theme.font()).family(), "smallest": [], "over": [], "cut": [], "rows_at_793": 0}
pump()
out["smallest"].append([win.minimumSizeHint().width(), win.minimumSizeHint().height()])
for tab in ("cycle", "replay", "data", "slice"):
    win.seg_lower.set_current(tab)
    win.set_lower(tab)
    win.meters.set_rows([("row %d" % i, 10.0 + i, i == 0) for i in range(8)])
    for size in ((900, 500), (1536, 793), (1536, 780), (1920, 1009)):
        win.resize(*size)
        pump()
        out["smallest"].append([win.minimumSizeHint().width(), win.minimumSizeHint().height()])
        table, legend = win.table.geometry(), win.legend.geometry()
        if table.y() + table.height() > legend.y():
            out["over"].append([tab, win.width(), win.height()])
        if tab == "data" and size == (1536, 793):
            out["rows_at_793"] = int(win.meters.height() <= win.meter_scroll.viewport().height())
# a 1920 x 1080 screen at 125 %: is anything cut?
win.resize(1536, 793)
win.replay_seek(win.rp_total / 2)
for tab in ("slice", "cycle", "replay", "data"):
    win.seg_lower.set_current(tab)
    win.set_lower(tab)
    for view, _title, _tip in VIEWS:
        win.set_view(view)
        pump()
        for lb in win.findChildren(QLabel):
            if lb.isVisible() and hasattr(lb, "is_cut") and lb.is_cut():
                out["cut"].append(lb.text())
        if win.legend.caption_shown() != win.legend.spec.caption:
            out["cut"].append(win.legend.spec.caption)
print(json.dumps(out))
'''


@pytest.mark.skipif(sys.platform != "win32", reason="the pixel figures are those of the Windows desktop and its fonts")
def test_the_window_fits_a_1080p_screen_at_125_percent(tmp_path):
    """The figures the readme goes by: about 1,400 px of width, and a maximized window on a 1920 x 1080 screen at
    125 % (1536 x 793).  Measured with the real fonts, in a process of its own on the desktop's platform."""
    tune_path, log_path = _bike(tmp_path)
    proc = subprocess.run([sys.executable, "-B", "-c", _MEASURE, ROOT, tune_path, log_path, "windows"],
                          capture_output=True, text=True, timeout=180)
    if "STARTED" not in proc.stdout:
        pytest.skip("the app could not be started on the desktop here: " + proc.stderr.strip()[-300:])
    assert proc.returncode == 0, proc.stderr[-2000:]
    got = json.loads(proc.stdout.strip().splitlines()[-1])
    if got["font"] != "Segoe UI":
        pytest.skip(f"no Segoe UI here (got {got['font']!r}): the figures are for that font")
    sizes = {tuple(s) for s in got["smallest"]}
    assert len(sizes) == 1                                          # the same before and after every tab and size
    width, height = sizes.pop()
    assert height <= 780 and width <= 1440
    assert got["over"] == []                                        # the table never reaches its legend
    assert got["cut"] == []                                         # at 1536 px nothing is cut, in any view or tab
    assert got["rows_at_793"] == 1                                  # and eight Data use rows show without scrolling


# ---- G14: a new set, a session without its tune, another tune ------------------------------------------------------------------
def test_a_tune_and_logs_opened_together_start_a_new_set(gui, tmp_path):
    win = gui.win
    a_tune, a_log = _bike(tmp_path, "bike A")
    rear, front = synth.base_tables()
    tables_b = (np.round(rear * 0.90, 1), np.round(front * 0.92, 1))
    b_tune = _write_tune(tmp_path, "bike B.msq", synth.make_msq(*tables_b))
    b_log = _write_log(tmp_path, "bike B.mlg", tables=tables_b, error={REAR: _flat(0.95), FRONT: _flat(0.97)}, seed=5)
    win.open_paths([a_tune, a_log])
    assert gui.toasts == []                                         # nothing was open before: nothing to say
    win.table.select((3, 3))
    win.apply_mode(A.KEEP)
    win.open_paths([b_tune, b_log])                                 # one drop
    assert [lg.name for lg in win.logs] == ["bike B.mlg"] and win.overrides == {}
    assert gui.toasts[-1] == ("A tune and logs opened together start a new set: the 1 log opened before was closed and "
                              "your choices for 1 cell were dropped.")
    alone = A.analyze(tune_mod.load_tune(b_tune), win.logs, Settings())
    assert np.array_equal(win.full.cylinders[REAR].new, alone.cylinders[REAR].new)
    # logs added on their own stay additive
    again = _write_log(tmp_path, "bike B again.mlg", tables=tables_b, error={REAR: _flat(0.95), FRONT: _flat(0.97)}, seed=9)
    toasts = len(gui.toasts)
    win.open_paths([again])
    assert [lg.name for lg in win.logs] == ["bike B.mlg", "bike B again.mlg"] and gui.toasts[toasts:] == []
    # a set whose tune cannot be opened changes nothing: its logs belong to that tune
    win.open_paths([str(tmp_path / "gone.msq"), a_log])
    assert gui.shown[-1][0] == "Tune not opened"
    assert [lg.name for lg in win.logs] == ["bike B.mlg", "bike B again.mlg"] and os.path.basename(win.tune.path) == "bike B.msq"


def test_a_session_whose_tune_cannot_be_opened_leaves_the_window_as_it_was(gui, tmp_path):
    win = gui.win
    a_tune, a_log = _bike(tmp_path, "bike A")
    b_log = _write_log(tmp_path, "bike B.mlg", seed=5)
    win.open_paths([a_tune, a_log])
    win.table.select((3, 3))
    win.apply_mode(A.KEEP)
    before = (win.tune, list(win.logs), dict(win.overrides), win.settings, win.full)
    session = str(tmp_path / "bike B.tasession")
    export.save_session(session, str(tmp_path / "bike B (moved away).msq"), [b_log], Settings(min_seconds=2.0),
                        {(REAR, 1, 1): (A.FILL, 1.0)})
    win.open_paths([session])
    assert [title for title, _text in gui.shown] == ["Session not opened"]
    assert "could not be opened, so nothing was changed" in gui.shown[-1][1]
    assert (win.tune, list(win.logs), dict(win.overrides), win.settings, win.full) == before
    assert win.result is win.full and win.settings.min_seconds == Settings().min_seconds


def test_another_tune_drops_the_choices_made_for_the_one_before_and_says_so(gui, tmp_path):
    win = gui.win
    tune_path, log_path = _bike(tmp_path)
    win.open_paths([tune_path, log_path])
    win.load_tune(tune_path)
    assert gui.toasts == []                                         # there were no choices to lose
    win.table.select((2, 2))
    win.table.select((2, 4), extend=True)
    win.apply_mode(A.KEEP)
    assert len(win.overrides) == 3
    win.load_tune(tune_path)
    assert win.overrides == {} and gui.toasts[-1] == "Your choices for 3 cells were made for the tune before this one and were dropped."


# ---- G15: seconds without a pass -----------------------------------------------------------------------------------------------
def test_usable_seconds_without_a_counted_pass_are_explained(gui, tmp_path):
    win, insp = gui.win, gui.win.inspector
    win.open_paths(list(_bike(tmp_path)))
    cell = (3, 3)
    win.table.select(cell)
    assert insp.t_data.note.text() == "1 pass"
    stats = win.result.cylinders[REAR].stats
    stats.visits[cell] = 0                      # every visit was shorter than what counts as a pass
    stats.seconds[cell] = 0.4
    win.refresh()
    assert insp.t_data.value.text() == "0.4 s" and insp.t_data.note.text() == "in visits too brief to count as a pass"
    assert "0 passes" not in insp.t_data.note.text()
    stats.visits[cell] = 3
    win.refresh()
    assert insp.t_data.note.text() == "3 passes"
    stats.seconds[cell] = 0.0
    win.refresh()
    assert insp.t_data.note.text() == "never visited"


# ---- G16: copies of a recording --------------------------------------------------------------------------------------------
@pytest.mark.parametrize("partial_first", [True, False])
def test_a_partial_copy_of_a_recording_is_counted_once(gui, tmp_path, partial_first):
    win = gui.win
    tune_path, full = _bike(tmp_path, "ride")
    part = _write_log(tmp_path, "ride (copied while logging).mlg", cut=4000)
    alone = A.analyze(tune_mod.load_tune(tune_path), [__import__("ta.mlg", fromlist=["x"]).read_mlg(full)], Settings())
    first, second = (part, full) if partial_first else (full, part)
    win.open_paths([tune_path, first])
    assert [lg.path for lg in win.logs] == [first] and gui.toasts == []
    win.add_logs([second])
    assert [lg.name for lg in win.logs] == ["ride.mlg"]             # the full recording stays, whichever came first
    said = "ride (copied while logging).mlg holds the first 4000 records of ride.mlg"
    assert gui.toasts[-1].startswith(said) and gui.toasts[-1].endswith("and is left out")
    assert any(n.startswith(said) for n in win.full.notes)          # and it can be read afterwards
    for cyl in (REAR, FRONT):
        assert np.array_equal(win.full.cylinders[cyl].new, alone.cylinders[cyl].new)
        assert win.full.cylinders[cyl].samples_seconds == alone.cylinders[cyl].samples_seconds
    win.add_logs([part])                                            # again: still once, and the note is not doubled
    assert len(win.logs) == 1 and sum(n.startswith(said) for n in win.full.notes) == 1
    win.clear_logs()
    win.add_logs([full])
    assert win.full.notes == [] or not any("left out" in n for n in win.full.notes)


# ---- G17: a session with settings that cannot be used --------------------------------------------------------------------------
def test_a_session_says_which_settings_could_not_be_used(gui, tmp_path):
    win = gui.win
    tune_path, log_path = _bike(tmp_path)
    session = str(tmp_path / "edited.tasession")
    export.save_session(session, tune_path, [log_path], Settings(ripple_limit_pct=6.0, skip_overrun=True), {})
    with open(session, "r", encoding="utf-8") as fh:
        d = json.load(fh)
    d["settings"].update(max_change_pct=96, steady_rpm=0)           # edited by hand, or from another version
    with open(session, "w", encoding="utf-8") as fh:
        json.dump(d, fh)
    win.open_paths([session])
    assert [title for title, _text in gui.shown] == ["Some saved settings were not used"]
    text = gui.shown[0][1]
    assert "Largest correction (max_change_pct)" in text and "steady_rpm" in text and "left at their\ndefaults" not in text
    assert "defaults" in text and "ripple" not in text.lower()
    s = win.settings
    assert (s.max_change_pct, s.steady_rpm) == (Settings().max_change_pct, Settings().steady_rpm)
    assert s.ripple_limit_pct == 6.0 and s.skip_overrun is True     # the others are as saved
    assert win.result is not None
    # an untouched session opens without a word
    export.save_session(session, tune_path, [log_path], Settings(ripple_limit_pct=6.0), {})
    win.open_paths([session])
    assert len(gui.shown) == 1


# ---- G18: the cylinder comparison's numbers ------------------------------------------------------------------------------------
def test_the_cylinder_comparison_names_the_normal_relation_it_measures_from(gui, tmp_path):
    from ta_gui.views import build_view

    win, insp = gui.win, gui.win.inspector
    # a right tune: the front table is 15 % below the rear under power and equal to it with the throttle closed
    rear, front = synth.base_tables()
    light = np.asarray(synth.LOAD_BINS) < 35
    front = np.round(rear * 0.85, 1)
    front[light] = rear[light]
    tune_path = _write_tune(tmp_path, "bike.msq", synth.make_msq(rear, front))
    log_path = _write_log(tmp_path, "bike.mlg", tables=(rear, front), error={REAR: _flat(1.0), FRONT: _flat(1.0)},
                          coast=lambda rpm, load: load < 35)
    win.open_paths([tune_path, log_path])
    res = win.full
    assert res.cross.baseline_pct == pytest.approx(-15.0, abs=0.5)
    win.set_cylinder(FRONT)
    cr = res.cylinders[FRONT]
    cell = tuple(int(v) for v in np.argwhere(cr.status == A.DISAGREE)[0])
    win.table.select(cell)
    assert insp.t_split.value.text() == f"{abs(cr.split_pct[cell]):.0f} % more air" and abs(cr.split_pct[cell]) > 12
    note = insp.t_split.note.text()
    assert note.startswith("than the rear cylinder's readings imply here, beyond their normal difference "
                           "(front normally 15 % below the rear under power).")
    caption = build_view(res, FRONT, "split", win.pal).legend.caption
    assert caption == "Beyond their normal difference (front normally 15 % below the rear under power)"
    assert "normally show under power" in win.seg_view.buttons["split"].toolTip()
    from ta_gui.views import normal_relation
    assert normal_relation(res) == "front normally 15 % below the rear under power"
    # a cell that sits on the normal relation is not given a number that looks like a difference
    power = tuple(int(v) for v in np.argwhere(np.isfinite(cr.split_pct) & (np.abs(cr.split_pct) < 0.5))[0])
    win.table.select(power)
    assert insp.t_split.value.text() == "As expected" and "(front normally 15 % below the rear under power)" in insp.t_split.note.text()
    # where the cylinders were not compared the view says so instead of showing nothing
    off = A.redecide(res, {}, Settings(cross_check=False))
    assert build_view(off, FRONT, "split", win.pal).legend.caption == "The cylinder comparison is switched off in Settings"
    assert normal_relation(off) == ""


def test_the_split_view_says_when_the_cylinders_were_not_compared(tmp_path):
    from ta import mlg
    from ta_gui.theme import LIGHT
    from ta_gui.views import build_view

    rear, front = synth.base_tables()
    tn = tune_mod.tune_from_msq(Msq(synth.make_msq(rear, front)))
    # closed throttle only: there is no running under power to take the normal relation from
    log = mlg.read_mlg(_write_log(tmp_path, "idle.mlg", plan=synth.grid_plan(seconds=3.0, loads=[20, 30]),
                                  coast=lambda rpm, load: load < 35))
    res = A.analyze(tn, [log], Settings())
    assert res.cross.common_cells >= 4 and res.cross.reference_cells < 4
    assert (build_view(res, REAR, "split", LIGHT).legend.caption
            == "Not compared: fewer than four cells under power have data from both cylinders")
    log = mlg.read_mlg(_write_log(tmp_path, "short.mlg", plan=[(2000, 55, 3.0), (2500, 55, 3.0)]))
    res = A.analyze(tn, [log], Settings())
    assert res.cross.common_cells < 4
    assert build_view(res, REAR, "split", LIGHT).legend.caption == "Not compared: fewer than four cells have data from both cylinders"


# ---- G19: one VE table for both cylinders ---------------------------------------------------------------------------------------
def test_with_one_table_for_both_cylinders_the_front_view_is_read_only(gui, tmp_path):
    win, insp = gui.win, gui.win.inspector
    rear, front = synth.base_tables()
    single = _write_tune(tmp_path, "one table.msq", synth.make_msq(rear, front).replace('"Separate Tables"', '"Single Table"'))
    log_path = _write_log(tmp_path, "ride.mlg")
    win.open_paths([single, log_path])
    assert win.tune.separate_front is False and FRONT in win.tune.ve
    assert "one VE table for both cylinders" in win.chip_tune.text()
    assert win.one_table()
    assert "One VE table for both cylinders" in win.chip_tune.toolTip()
    assert win.act_copy_rear.isEnabled() and not win.act_copy_front.isEnabled()
    assert "one VE table for both cylinders" in win.act_copy_front.text()
    # the Rear view works as ever
    win.table.select((3, 3))
    assert all(b.isEnabled() for b in insp.choice_buttons.values()) and insp.scale.isEnabled() and not insp.lock_note.isVisible()
    win.apply_mode(A.KEEP)
    assert win.overrides == {(REAR, 3, 3): (A.KEEP, 1.0)}
    # the Front view shows the front cylinder's readings and takes no choices
    win.set_cylinder(FRONT)
    win.table.select((3, 3))
    why = "this tune has one VE table for both cylinders"
    assert not any(b.isEnabled() for b in insp.choice_buttons.values()) and not insp.scale.isEnabled()
    assert all(why in b.toolTip() for b in insp.choice_buttons.values()) and why in insp.scale.toolTip()
    assert insp.lock_note.isVisible() and "Make the choice in the Rear view" in insp.lock_note.text()
    gui.pick = "Keep the tune's value"
    win.table_menu(QPoint(0, 0))
    assert not any(gui.menus[-1].values())
    win.apply_mode(A.FILL)
    win.apply_scale(0.5)
    insp.scaleChosen.emit(0.25)
    assert win.overrides == {(REAR, 3, 3): (A.KEEP, 1.0)} and why in gui.toasts[-1]
    from PySide6.QtGui import QGuiApplication
    QGuiApplication.clipboard().setText("untouched")
    win.copy_table(FRONT)
    assert QGuiApplication.clipboard().text() == "untouched" and "copy the rear table" in gui.toasts[-1]
    # a tune with its two tables in use is not touched by any of this
    win.open_paths([_bike(tmp_path)[0]])
    win.set_cylinder(FRONT)
    win.table.select((3, 3))
    assert not win.one_table() and win.act_copy_front.isEnabled() and win.act_copy_front.text() == "Copy front VE table"
    assert all(b.isEnabled() for b in insp.choice_buttons.values()) and insp.scale.isEnabled()
    assert "one VE table" not in win.chip_tune.text()


# ---- G20: the report lists the cells set by hand --------------------------------------------------------------------------------
def test_the_saved_report_lists_the_cells_set_by_hand(gui, tmp_path):
    win = gui.win
    win.open_paths(list(_bike(tmp_path)))
    gui.save = str(tmp_path / "plain.txt")
    win.save_report()
    with open(gui.save, "r", encoding="utf-8") as fh:
        assert "Cells set by hand" not in fh.read()
    win.table.select((3, 4))
    win.apply_mode(A.KEEP)
    win.table.select((2, 2))
    win.apply_scale(0.5)
    gui.save = str(tmp_path / "by hand.txt")
    win.save_report()
    with open(gui.save, "r", encoding="utf-8") as fh:
        report = fh.read()
    assert "Cells set by hand (2; the analyzer was overruled here):" in report
    lines = [ln for ln in report.splitlines() if ln.startswith("  Rear ")]
    assert any("kept at the tune's value" in ln and f"{synth.RPM_BINS[4]} RPM" in ln for ln in lines)
    assert any("applied at 50 %" in ln and f"{synth.RPM_BINS[2]} RPM" in ln for ln in lines)


# ---- after the merge with the engine's side of the review ------------------------------------------------------------------------
def _one_table_files(tmp_path, **kw):
    rear, front = synth.base_tables()
    single = _write_tune(tmp_path, "one table.msq", synth.make_msq(rear, front).replace('"Separate Tables"', '"Single Table"'))
    return single, _write_log(tmp_path, "ride.mlg", **kw)


def test_with_one_table_both_views_show_the_same_table(gui, tmp_path):
    # the Front view of a one-table tune showed a separate front result that no file would ever carry
    win = gui.win
    single, log_path = _one_table_files(tmp_path, error={REAR: _flat(0.92), FRONT: _flat(1.04)})
    win.open_paths([single, log_path])
    rear, front = win.full.cylinders[REAR], win.full.cylinders[FRONT]
    assert np.array_equal(rear.new, front.new) and np.array_equal(rear.old, front.old)
    seen = np.isfinite(front.measured_pct)
    assert ((rear.new / rear.old - 1.0) * 100.0)[seen].min() > 1.5         # the table follows the front, which needs more
    assert not any("different table" in n for n in win.full.notes)
    win.table.select((3, 3))
    assert "This table fuels the front cylinder too" in win.inspector.why.text()
    # what is saved holds the one table once, and the unused table exactly as it was
    gui.save = str(tmp_path / "out.msq")
    win.save_tune()
    saved, was = Msq.from_file(gui.save), Msq.from_file(single)
    assert saved.constant("ve2Table").inner == was.constant("ve2Table").inner
    assert np.allclose(saved.array("veTable"), np.round(rear.new, 1), atol=0.051)


def test_a_session_for_a_one_table_tune_drops_choices_for_the_front_table(gui, tmp_path):
    # A choice for a front cell that came with a session (written before the Front view was locked) was marked,
    # had no effect, and could not be taken back: only loading another tune removed it.
    win = gui.win
    single, log_path = _one_table_files(tmp_path)
    session = str(tmp_path / "bike.tasession")
    export.save_session(session, single, [log_path], Settings(), {(REAR, 2, 2): (A.KEEP, 0.5), (FRONT, 3, 3): (A.KEEP, 1.0)})
    win.load_session_file(session)
    assert win.overrides == {(REAR, 2, 2): (A.KEEP, 0.5)}
    assert any("saved choices for 1 cell of the front table were dropped" in t for t in gui.toasts)
    # with two tables in use a session's front choices are kept as saved
    tune_path, log2 = _bike(tmp_path)
    export.save_session(session, tune_path, [log2], Settings(), {(FRONT, 3, 3): (A.KEEP, 1.0)})
    win.load_session_file(session)
    assert win.overrides == {(FRONT, 3, 3): (A.KEEP, 1.0)}


def test_what_the_analysis_found_is_said_before_what_the_files_are_like(gui, tmp_path):
    # the strip shows the first notes only: a remark about a file must not push out what the analysis found
    win = gui.win
    tune_path, _ = _bike(tmp_path)
    # an idle-only ride: the cylinders cannot be compared (analysis), and the log has no pump duty (file)
    plan = [(1000.0, 30.0, 6.0), (1000.0, 40.0, 6.0), (1500.0, 30.0, 6.0)]
    win.open_paths([tune_path, _write_log(tmp_path, "idle.mlg", plan=plan, coast=lambda rpm, load: np.ones(np.shape(rpm), bool))])
    notes = win.notes.notes()
    found = next(i for i, n in enumerate(notes) if "the two cylinders were not compared" in n)
    about_file = next(i for i, n in enumerate(notes) if n.startswith("idle.mlg:"))
    assert found < about_file


def test_a_block_takes_a_choice_its_current_cell_cannot(gui, tmp_path):
    # the panel's buttons followed the current cell alone: with a block selected, a choice that some of its cells
    # can take must stay on offer even when the cell the cursor is on cannot take it
    win, insp = gui.win, gui.win.inspector
    tune_path, log_path = _bike(tmp_path, plan=synth.grid_plan(seconds=3.0, rpms=synth.RPM_BINS[:4]))
    win.open_paths([tune_path, log_path])
    cr = win.full.cylinders[REAR]
    visited = np.isfinite(cr.measured_pct)
    r = int(np.flatnonzero(visited.any(axis=1))[0])
    inside = int(np.flatnonzero(visited[r])[-1])
    outside = int(np.flatnonzero(~visited[r])[0])
    assert not A.mode_available(cr, r, outside, A.USE_MEASURED) and A.mode_available(cr, r, inside, A.USE_MEASURED)
    win.table.select((r, outside))
    assert not insp.choice_buttons[A.USE_MEASURED].isEnabled()
    win.table.select((r, inside))
    win.table.select((r, outside), extend=True)                             # the cursor ends on the cell without readings
    assert win.table.current_cell() == (r, outside)
    assert insp.choice_buttons[A.USE_MEASURED].isEnabled()
    win.apply_mode(A.USE_MEASURED)
    assert (REAR, r, inside) in win.overrides and (REAR, r, outside) not in win.overrides


# ---- what the final check of the second review found in the app -------------------------------------------------------------------
def test_show_the_full_result_puts_the_full_result_on_screen(gui, tmp_path):
    # The button was connected to replay_stop itself, and the button's own 'checked' flag (False) landed in its
    # 'refresh' argument: the replay ended, the badge went, and the table, the verdict and the inspector kept
    # showing the first part of the ride.  Copy, Save and the report then wrote numbers that were not on screen.
    win = gui.win
    tune_path, log_path = _bike(tmp_path)
    win.open_paths([tune_path, log_path])
    full_changed = int((np.abs(win.full.cylinders[REAR].new - win.full.cylinders[REAR].old) >= 0.05).sum())
    win.replay_seek(0.2 * win.rp_total)
    assert win.rp_pos is not None and win.result is not win.full
    part = win.table.view.text.copy()
    win.btn_full.click()
    assert win.rp_pos is None and win.result is win.full
    assert not np.array_equal(win.table.view.text, part)                       # the table was drawn again
    from ta_gui.views import build_view

    shown = build_view(win.full, REAR, win.view, win.pal).text
    assert np.array_equal(win.table.view.text, shown) and full_changed > 20


def test_clear_logs_takes_the_choices_made_for_those_logs_with_it(gui, tmp_path):
    # With a tune from a file the choices stayed in force for whatever logs came next, without a word: a left-over
    # "Use the readings" put the next ride's readings into the table unseen.
    win = gui.win
    tune_path, log_path = _bike(tmp_path)
    win.open_paths([tune_path, log_path])
    win.table.select((3, 3))
    win.apply_mode(A.USE_MEASURED)
    win.table.select((2, 2))
    win.apply_mode(A.KEEP)
    assert len(win.overrides) == 2
    win.clear_logs()
    assert win.overrides == {} and win.tune is not None
    assert "choices for 2 cells" in gui.toasts[-1] and "dropped" in gui.toasts[-1]
    win.add_logs([_write_log(tmp_path, "next ride.mlg", seed=9)])
    assert win.overrides == {} and not win.table.overridden


def test_a_session_with_choices_outside_the_table_opens_and_says_so(gui, tmp_path):
    # the tune file was rewritten with a smaller table after the session was saved: IndexError out of the slot,
    # no message, the old table left on screen
    win = gui.win
    tune_path, log_path = _bike(tmp_path)
    session = str(tmp_path / "bike.tasession")
    export.save_session(session, tune_path, [log_path], Settings(), {(REAR, 2, 2): (A.KEEP, 1.0), (REAR, 15, 23): (A.KEEP, 1.0),
                                                                     (FRONT, 9, 1): (A.USE_MEASURED, 0.5)})
    win.load_session_file(session)
    assert win.full is not None and win.overrides == {(REAR, 2, 2): (A.KEEP, 1.0)}
    assert any("choices for 2 cells outside it were dropped" in t for t in gui.toasts)
    assert gui.shown == []                                                      # no error box


def test_two_tunes_dropped_together_are_not_chosen_between_in_silence(gui, tmp_path):
    win = gui.win
    tune_path, log_path = _bike(tmp_path)
    rear, front = synth.base_tables()
    other = _write_tune(tmp_path, "bike - analyzed.msq", synth.make_msq(np.round(rear * 1.05, 1), front))
    win.open_paths([tune_path, other, log_path])
    assert os.path.basename(win.tune.path) == "bike - analyzed.msq"
    assert any("Several tunes were given: bike - analyzed.msq is used, bike.msq was left out" in t for t in gui.toasts)
