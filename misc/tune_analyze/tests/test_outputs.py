"""Explanations, exports, the command line and a smoke test of the desktop app."""
import os
import shutil

import numpy as np
import pytest

import synth
from ta import analyze as A
from ta import export, mlg, tune as tune_mod
from ta.explain import cell_explanation, cell_headline, gate_breakdown, summary_lines
from ta.msq import Msq, differing_constants
from ta.settings import Settings
from ta.tune import FRONT, REAR


@pytest.fixture()
def session(tmp_path):
    rear, front = synth.base_tables()
    tune_path = tmp_path / "bike.msq"
    tune_path.write_bytes(synth.make_msq(rear, front).encode("latin-1"))

    def air(cyl, rpm, load, rng):
        hit = (cyl == REAR) & (load < 35) & (rng.random(rpm.size) < 0.45)
        return np.where(hit, 1.0 + rng.uniform(0.05, 0.30, rpm.size), 1.0)

    t, cols = synth.simulate(synth.grid_plan(), rear, front,
                             {REAR: lambda r, l: np.full(np.shape(r), 1.06), FRONT: lambda r, l: np.full(np.shape(r), 0.97)},
                             contaminate=air, rate=100.0)
    log_path = tmp_path / "ride.mlg"
    synth.write_mlg(str(log_path), synth.CHANNELS, cols, t)
    return str(tune_path), str(log_path)


def test_every_cell_has_an_explanation(session):
    tune_path, log_path = session
    s = Settings()
    res = A.analyze(tune_mod.load_tune(tune_path), [mlg.read_mlg(log_path)], s)
    for cr in res.cylinders.values():
        for r in range(cr.old.shape[0]):
            for c in range(cr.old.shape[1]):
                assert cell_headline(cr, r, c)
                lines = cell_explanation(cr, r, c, s)
                assert lines and all(isinstance(x, str) and x for x in lines)
    lines = summary_lines(res)
    assert len(lines) == 3 and "Rear cylinder" in lines[1]
    rows = gate_breakdown(res, REAR)
    assert rows[0][0] == "Used" and rows[0][1] > 0


def test_exports(session, tmp_path):
    tune_path, log_path = session
    tn = tune_mod.load_tune(tune_path)
    res = A.analyze(tn, [mlg.read_mlg(log_path)], Settings())
    out = tmp_path / "out.msq"
    export.save_tune(res, str(out))
    saved = Msq.from_file(str(out))
    assert differing_constants(tn.msq, saved) == ["ve2Table", "veTable"]
    again = tune_mod.tune_from_msq(saved)
    assert np.allclose(again.ve[REAR].values, res.cylinders[REAR].new, atol=0.051)
    block = export.paste_block(tn, FRONT, res.cylinders[FRONT].new).split("\r\n")
    assert len(block) == tn.shape[0] and float(block[0].split("\t")[0]) == pytest.approx(res.cylinders[FRONT].new[-1, 0], abs=0.051)
    assert "Rear cylinder" in export.text_report(res)

    sess = tmp_path / "s.tasession"
    overrides = {(REAR, 1, 2): (A.KEEP, 1.0), (FRONT, 0, 0): (A.AUTO, 0.5)}
    export.save_session(str(sess), tune_path, [log_path], Settings(ripple_limit_pct=6.0), overrides)
    t2, logs2, s2, ov2 = export.load_session(str(sess))
    assert (t2, logs2, ov2) == (tune_path, [log_path], overrides) and s2.ripple_limit_pct == 6.0


def test_command_line(session, tmp_path, capsys):
    import tune_analyze
    tune_path, log_path = session
    out = tmp_path / "cli"
    assert tune_analyze.main([log_path, "--tune", tune_path, "--out", str(out), "--set", "min_seconds=0.5"]) == 0
    text = capsys.readouterr().out
    assert "Rear cylinder" in text and "Wrote:" in text
    assert sorted(os.listdir(out)) == ["bike - analyzed.msq", "bike - front VE paste.txt", "bike - rear VE paste.txt",
                                       "bike - report.txt"]
    with pytest.raises(SystemExit):
        tune_analyze.main([log_path, "--tune", tune_path, "--set", "no_such_setting=1"])


@pytest.mark.parametrize("pair,word", [
    ("ripple_limit_pct=4,5", "decimal point"), ("fill_flagged=maybe", "yes or no"), ("to_dict=1", "no setting"),
    ("ripple_limit=5", "did you mean ripple_limit_pct"), ("prior_sigma_pct=0", "more than zero"),
    ("min_seconds=-1", "negative"), ("min_seconds=nan", "number"), ("nothing", "NAME=VALUE"),
])
def test_command_line_refuses_a_setting_it_cannot_use(session, pair, word):
    import tune_analyze
    tune_path, log_path = session
    with pytest.raises(SystemExit) as stop:
        tune_analyze.main([log_path, "--tune", tune_path, "--set", pair])
    assert str(stop.value).startswith("error:") and word in str(stop.value)


def test_command_line_says_why_it_stops(session, tmp_path):
    import tune_analyze
    tune_path, log_path = session
    in_the_way = tmp_path / "out"
    in_the_way.write_text("a file where the folder should go")
    with pytest.raises(SystemExit) as stop:
        tune_analyze.main([log_path, "--tune", tune_path, "--out", str(in_the_way)])
    assert str(stop.value).startswith("error:") and "written" in str(stop.value)
    with pytest.raises(SystemExit) as stop:
        tune_analyze.main([log_path, "--tune", log_path])                # a log given as the tune
    assert "datalog, not a tune" in str(stop.value)
    with pytest.raises(SystemExit) as stop:
        tune_analyze.main([log_path])                                    # this log carries no tune
    assert "embedded tune" in str(stop.value)
    with pytest.raises(SystemExit) as stop:
        tune_analyze.main([tune_path, "--tune", tune_path])              # a tune given as the log
    assert "not an MLG datalog" in str(stop.value)


def test_desktop_app_smoke(session):
    pytest.importorskip("PySide6")
    from PySide6.QtWidgets import QApplication

    from ta_gui.views import VIEWS
    from ta_gui.window import MainWindow

    app = QApplication.instance() or QApplication([])
    win = MainWindow()
    win.open_paths(list(session))
    assert win.result is not None and win.stack.currentIndex() == 1
    # a copy of the log under another name is the same ride and is not counted twice
    copy = os.path.join(os.path.dirname(session[1]), "ride (1).mlg")
    shutil.copyfile(session[1], copy)
    seconds = win.result.cylinders[REAR].samples_seconds
    win.add_logs([copy])
    assert len(win.logs) == 1 and win.result.cylinders[REAR].samples_seconds == seconds
    for key, _title, _tip in VIEWS:
        win.set_view(key)
        win.grab()
    cr = win.result.cylinders[REAR]
    noisy = np.argwhere(cr.status == A.NOISY)
    assert noisy.size
    r, c = map(int, noisy[0])
    win.table.select((r, c))
    assert win.inspector.title.text().startswith("Rear")
    before = win.full.cylinders[REAR].new[r, c]
    win.apply_mode(A.KEEP)
    assert win.full.cylinders[REAR].new[r, c] == pytest.approx(cr.old[r, c])
    win.apply_mode(A.AUTO)
    assert win.full.cylinders[REAR].new[r, c] == pytest.approx(before)
    win.set_cylinder(FRONT)
    win.replay_seek(win.rp_total / 2)
    assert win.result is not win.full and win.rp_pos is not None
    win.replay_stop()
    assert win.result is win.full
    win.toggle_theme()
    win.grab()
    win.close()
    app.processEvents()
