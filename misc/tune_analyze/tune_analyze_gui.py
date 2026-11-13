#!/usr/bin/env python3
"""
Tune Analyze desktop app for the Impact ECU.

    python tune_analyze_gui.py [tune.msq] [log.mlg ...]

Files given on the command line (or dropped on the window) are opened right away.  Needs PySide6 and numpy.
"""

import os
import sys

from PySide6.QtCore import Qt, QTimer
from PySide6.QtWidgets import QApplication

from ta import analyze as A
from ta_gui import theme
from ta_gui.settings_dialog import SettingsDialog
from ta_gui.window import MainWindow


def _screenshots(win: MainWindow, folder: str) -> None:
    """Developer aid: TUNE_ANALYZE_SCREENSHOT=<folder> renders the main states to PNG files and quits."""
    app = QApplication.instance()
    os.makedirs(folder, exist_ok=True)

    def shot(name: str, widget=None) -> None:
        for _ in range(3):
            app.processEvents()
        (widget or win).grab().save(os.path.join(folder, name + ".png"))

    if win.result is None:
        shot("00_welcome")
        app.quit()
        return
    shot("01_change_rear")
    cr = win.result.cylinders[win.cyl]
    flagged = [(r, c) for r in range(cr.status.shape[0]) for c in range(cr.status.shape[1]) if cr.status[r, c] == A.NOISY]
    trusted = [(r, c) for r in range(cr.status.shape[0]) for c in range(cr.status.shape[1]) if cr.status[r, c] == A.TRUSTED]
    if flagged:
        best = max(flagged, key=lambda rc: abs(cr.filled_ve[rc] - cr.new[rc]) if cr.filled_ve[rc] == cr.filled_ve[rc] else 0)
        win.table.select(best)
        shot("02_flagged_cell")
    split = [(r, c) for r in range(cr.status.shape[0]) for c in range(cr.status.shape[1]) if cr.status[r, c] == A.DISAGREE]
    if split:
        win.table.select(max(split, key=lambda rc: cr.stats.seconds[rc]))
        win.seg_view.set_current("split")
        win.set_view("split")
        shot("02b_cylinders_disagree")
    swing = [rc for rc in flagged if cr.reason[rc] == "cycle_swing"]
    if swing:
        win.table.select(max(swing, key=lambda rc: cr.stats.cycle_amp[rc] * min(cr.stats.seconds[rc], 3.0)))
        win.seg_view.set_current("swing")
        win.set_view("swing")
        win.seg_lower.set_current("cycle")
        win.set_lower("cycle")
        shot("02c_cycle_swing")
        win.seg_lower.set_current("slice")
        win.set_lower("slice")
    win.seg_view.set_current("trust")
    win.set_view("trust")
    shot("03_trust")
    if trusted:
        win.table.select(max(trusted, key=lambda rc: abs(cr.change_pct[rc])))
    win.seg_view.set_current("new")
    win.set_view("new")
    if len(win.result.cylinders) > 1:
        win.seg_cyl.set_current("2")
        win.set_cylinder(2)
    shot("04_front_recommended")
    win.seg_view.set_current("measured")
    win.set_view("measured")
    win.seg_axis.set_current("load")
    win.set_axis("load")
    shot("05_readings_slice_load")
    win.seg_view.set_current("change")
    win.set_view("change")
    win.seg_lower.set_current("replay")
    win.set_lower("replay")
    win.replay_seek(win.rp_total * 0.45)
    shot("06_replay")
    win.replay_stop()
    win.seg_lower.set_current("data")
    win.set_lower("data")
    shot("07_data_use")
    win.seg_lower.set_current("slice")
    win.set_lower("slice")
    win.seg_axis.set_current("rpm")
    win.set_axis("rpm")
    win.seg_cyl.set_current("1")
    win.set_cylinder(1)
    win.toggle_theme()
    shot("08_other_theme")
    win.toggle_theme()
    dlg = SettingsDialog(win.settings, win)
    dlg.setAttribute(Qt.WidgetAttribute.WA_DontShowOnScreen, True)
    dlg.adv_toggle.setChecked(True)
    dlg.show()
    shot("09_settings", dlg)
    dlg.close()
    app.quit()


def main(argv=None) -> int:
    argv = list(sys.argv if argv is None else argv)
    app = QApplication(argv)
    app.setApplicationName("Tune Analyze")
    app.setFont(theme.font())
    shots = os.environ.get("TUNE_ANALYZE_SCREENSHOT")
    win = MainWindow(dark=os.environ.get("TUNE_ANALYZE_THEME", "light") == "dark")
    if shots:
        win.setAttribute(Qt.WidgetAttribute.WA_DontShowOnScreen, True)
    win.show()
    paths = [a for a in argv[1:] if not a.startswith("-")]
    if paths:
        win.open_paths(paths)
    if shots:
        def run_shots() -> None:
            try:
                _screenshots(win, shots)
            except Exception:
                import traceback
                traceback.print_exc()
                app.exit(1)

        def fail(kind, value, tb) -> None:
            import traceback
            traceback.print_exception(kind, value, tb)
            app.exit(1)

        sys.excepthook = fail
        QTimer.singleShot(250, run_shots)
        QTimer.singleShot(90000, lambda: app.exit(2))
    return app.exec()


if __name__ == "__main__":
    sys.exit(main())
