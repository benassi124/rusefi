"""Files and the desktop app: cases a review of the readers and of the window brought up."""
import os
import re
import shutil

import numpy as np
import pytest

import synth
from ta import analyze as A
from ta import export, mlg, tune as tune_mod
from ta.channels import discover
from ta.msq import Msq, MsqError
from ta.settings import Settings
from ta.tune import FRONT, REAR

PSI = 6.894757


def _flat(value):
    return lambda rpm, load: np.full(np.shape(rpm), value)


def _write(tmp_path, cols, t, name="log.mlg", channels=None, **kw):
    path = str(tmp_path / name)
    synth.write_mlg(path, channels or synth.CHANNELS, cols, t, **kw)
    return path


def _ride(error=None, **kw):
    rear, front = synth.base_tables()
    t, cols = synth.simulate(synth.grid_plan(seconds=3.0), rear, front, error or {REAR: _flat(1.05), FRONT: _flat(0.97)}, **kw)
    return rear, front, t, cols


# ---- reading logs ----------------------------------------------------------------------------------------------------------
def test_a_file_that_ends_inside_its_header_is_refused_cleanly(tmp_path):
    _rear, _front, t, cols = _ride()
    data = open(_write(tmp_path, cols, t), "rb").read()
    for size in (8, 22, 23, 24, 60):
        cut = tmp_path / f"cut{size}.mlg"
        cut.write_bytes(data[:size])
        with pytest.raises(mlg.MlgError):
            mlg.read_mlg(str(cut))


def test_a_slow_log_is_not_all_pauses(tmp_path):
    # three records a second over a slow link: 0.33 s between records is the logging rate, not a pause
    t = np.arange(0, 40.0, 1 / 3.0)
    cols = {name: np.zeros(t.size) for name, *_ in synth.CHANNELS}
    cols["Time"] = t
    cols["RPM"] = np.full(t.size, 2000.0)
    cols["outputRequestPeriod"] = np.full(t.size, 1e6 / 3.0)
    log = mlg.read_mlg(_write(tmp_path, cols, t))
    assert len(log.segments) == 1
    assert log.rate_hz == pytest.approx(3.0, abs=0.2) and log.duration == pytest.approx(t[-1], rel=0.02)
    # a real pause in it still is one
    cols["outputRequestPeriod"][60] = 30e6
    assert len(mlg.read_mlg(_write(tmp_path, cols, t, name="paused.mlg")).segments) == 2


def test_channel_patterns_do_not_pick_up_a_channel_of_another_kind(tmp_path):
    # older logs lack some channels; a neighbour with a similar name must not be taken in their place
    rear, front, t, cols = _ride()
    cols["veBlendYAxis 1"] = np.full(t.size, 12.0)
    cols["Ign: CLT correction"] = np.full(t.size, 0.8)          # degrees of timing, not a fuel multiplier
    cols["dfcoDelayTimer"] = np.full(t.size, 3.0)
    channels = [c for c in synth.CHANNELS if c[0] not in ("veTableYAxis", "Fuel: CLT correction")] + [
        ("veBlendYAxis 1", "", "i16", 0.1, 0.0), ("Ign: CLT correction", "deg", "f32", 1.0, 0.0),
        ("dfcoDelayTimer", "s", "f32", 1.0, 0.0)]
    log = mlg.read_mlg(_write(tmp_path, cols, t, channels=channels))
    cm = discover(log)
    assert not cm.has("load") and not cm.has("clt_corr") and not cm.has("dfco")
    tn = tune_mod.tune_from_msq(Msq(synth.make_msq(rear, front)))
    res = A.analyze(tn, [log], Settings())
    assert np.nanmedian(res.cylinders[REAR].measured_pct) == pytest.approx(5.0, abs=0.5)
    assert any("using MAP as the VE load axis" in n for n in res.notes)


# ---- reading tunes -----------------------------------------------------------------------------------------------------------
def _with_target(text, values, units):
    rows = "".join("         " + " ".join(f"{v:.3f}" for v in row) + " \r\n" for row in values)
    block = (f'<constant cols="8" digits="3" name="lambdaTable" rows="7" units="{units}">\r\n{rows}      </constant>\r\n'
             + re.search(r'<constant[^>]*name="veRpmBins".*?</constant>\r\n', text, re.S).group(0).replace("veRpmBins", "lambdaRpmBins")
             + re.search(r'<constant[^>]*name="veLoadBins".*?</constant>\r\n', text, re.S).group(0).replace("veLoadBins", "lambdaLoadBins"))
    return text.replace("</page>", block + "</page>")


@pytest.mark.parametrize("units,scale,usable", [
    ("lambda", 1.0, True), ("afr", 14.7, True),
    ("{useLambdaOnInterface ? &quot;lambda&quot; : &quot;afr&quot;}", 1.0, True),   # names both, holds lambda
    ("{useLambdaOnInterface ? &quot;lambda&quot; : &quot;afr&quot;}", 14.7, True),
    ("lambda", 0.0, False),                                                          # a table never filled in
])
def test_target_table_is_read_by_what_it_holds(units, scale, usable):
    rear, front = synth.base_tables()
    lam = np.full(rear.shape, 0.88)
    tn = tune_mod.tune_from_msq(Msq(_with_target(synth.make_msq(rear, front), lam * scale, units)))
    if usable:
        assert np.allclose(tn.target.values, 0.88, atol=0.002)
    else:
        assert tn.target is None and any("target table" in w for w in tn.warnings)


def test_a_tune_saved_in_imperial_units_is_the_same_tune(tmp_path):
    # TunerStudio set to imperial units writes the load bins in psi; the ECU and its logs work in kPa
    rear, front, t, cols = _ride()
    metric = synth.make_msq(rear, front)
    psi = "".join(f"         {v / PSI:.3f} \r\n" for v in synth.LOAD_BINS)
    imperial = re.sub(r'(<constant[^>]*name="veLoadBins"[^>]*)units="kPa">.*?</constant>',
                      lambda m: m.group(1) + f'units="psi">\r\n{psi}      </constant>', metric, flags=re.S)
    assert imperial != metric
    log = mlg.read_mlg(_write(tmp_path, cols, t))
    a = A.analyze(tune_mod.tune_from_msq(Msq(metric)), [log], Settings())
    tn = tune_mod.tune_from_msq(Msq(imperial))
    assert np.allclose(tn.load_bins, synth.LOAD_BINS, atol=0.01) and tn.ve[REAR].load_units == "kPa"
    assert any("imperial" in w for w in tn.warnings)
    b = A.analyze(tn, [log], Settings())
    assert np.abs(a.cylinders[REAR].new - b.cylinders[REAR].new).max() < 0.11
    # the saved tune keeps its own bins: only the VE tables are written
    saved = tn.with_tables({REAR: b.cylinders[REAR].new})
    assert 'units="psi"' in saved.text and saved.constant("veLoadBins").inner == Msq(imperial).constant("veLoadBins").inner


def test_data_beyond_the_tune_s_load_axis_is_pointed_out(tmp_path):
    rear, front, t, cols = _ride()
    cols["veTableYAxis"] = cols["veTableYAxis"] * 3.0 + 150.0          # another axis altogether
    log = mlg.read_mlg(_write(tmp_path, cols, t))
    res = A.analyze(tune_mod.tune_from_msq(Msq(synth.make_msq(rear, front))), [log], Settings())
    assert any("load axis" in n and "above" in n for n in res.notes)


def test_a_log_that_carries_its_tune_can_stand_in_for_the_tune(tmp_path):
    rear, front, t, cols = _ride()
    msq_text = synth.make_msq(rear, front)
    info = '"rusEFI test.hd81"\n"Capture Date: Mon Jan 01 00:00:00 PST 2026"\n' + msq_text + "\0"
    path = _write(tmp_path, cols, t, name="ride with tune.mlg", info=info)
    log = mlg.read_mlg(path)
    assert log.embedded_msq is not None
    tn = tune_mod.load_tune(path)                                   # as a session file names it
    assert tn.path == path and np.allclose(tn.ve[REAR].values, rear)
    res = A.analyze(tn, [log], Settings())
    name = export.suggested_tune_name(tn.path)
    assert name.endswith("ride with tune - analyzed.msq")
    out = str(tmp_path / "out.msq")
    export.save_tune(res, out)
    saved = open(out, "rb").read()
    assert saved.startswith(b"<?xml") and len(saved) == len(msq_text.encode("latin-1"))
    # a log without a tune in it is no tune
    with pytest.raises(MsqError, match="datalog, not a tune"):
        tune_mod.load_tune(_write(tmp_path, cols, t, name="plain.mlg"))


# ---- what the panel promises is what the buttons do -----------------------------------------------------------------------
def test_fill_and_mirror_give_the_values_the_panel_names(tmp_path):
    rear, front = synth.base_tables()
    light = np.asarray(synth.LOAD_BINS) < 35
    tuned = rear.copy()
    tuned[light] *= 1.6                                              # far more than the largest change allowed
    tn = tune_mod.tune_from_msq(Msq(synth.make_msq(np.round(tuned, 1), front)))
    t, cols = synth.simulate(synth.grid_plan(), np.round(tuned, 1), front,
                             {REAR: lambda rpm, load: np.where(load < 35, 1 / 1.6, 1.0), FRONT: _flat(1.0)},
                             contaminate=lambda cyl, rpm, load, rng: np.where((cyl == REAR) & (load < 35), 1.6, 1.0),
                             coast=lambda rpm, load: load < 35)
    res = A.analyze(tn, [mlg.read_mlg(_write(tmp_path, cols, t))], Settings())
    cr = res.cylinders[REAR]
    flagged = np.argwhere(cr.status == A.DISAGREE)
    assert len(flagged) >= 12
    for r, c in map(tuple, flagged[:6]):
        # the mirror value shown is the one the button gives: held to 30 % although the readings imply 37 %
        assert cr.mirror_ve[r, c] == pytest.approx(cr.old[r, c] * 0.7, abs=0.06)
        mirrored = A.redecide(res, overrides={(REAR, int(r), int(c)): (A.MIRROR, 1.0)}).cylinders[REAR]
        assert mirrored.new[r, c] == pytest.approx(cr.mirror_ve[r, c], abs=0.06)
        filled = A.redecide(res, overrides={(REAR, int(r), int(c)): (A.FILL, 1.0)}).cylinders[REAR]
        assert filled.new[r, c] == pytest.approx(cr.filled_ve[r, c], abs=0.06)


# ---- the window --------------------------------------------------------------------------------------------------------------
@pytest.fixture()
def window(tmp_path, monkeypatch):
    pytest.importorskip("PySide6")
    from PySide6.QtWidgets import QApplication, QMessageBox

    from ta_gui import window as window_mod

    app = QApplication.instance() or QApplication([])
    shown = []
    monkeypatch.setattr(window_mod.QMessageBox, "warning", lambda _parent, title, text, *a, **k: shown.append((title, text)) or QMessageBox.StandardButton.Ok)
    win = window_mod.MainWindow(dark=False)
    win.shown = shown
    yield win
    win.close()
    app.processEvents()


def _files(tmp_path, shape=None, name="bike"):
    rear, front = synth.base_tables()
    rpm_bins, load_bins = synth.RPM_BINS, synth.LOAD_BINS
    if shape == "small":
        rear, front, rpm_bins, load_bins = rear[:4, :5], front[:4, :5], synth.RPM_BINS[:5], synth.LOAD_BINS[:4]
    tune_path = tmp_path / f"{name}.msq"
    tune_path.write_bytes(synth.make_msq(rear, front, rpm_bins, load_bins).encode("latin-1"))
    full_rear, full_front = synth.base_tables()
    t, cols = synth.simulate(synth.grid_plan(seconds=3.0), full_rear, full_front, {REAR: _flat(1.06), FRONT: _flat(0.97)})
    return str(tune_path), _write(tmp_path, cols, t, name=f"{name}.mlg")


def test_window_survives_a_tune_of_another_size(window, tmp_path):
    big_tune, big_log = _files(tmp_path)
    small_tune, _ = _files(tmp_path, shape="small", name="small")
    window.open_paths([big_tune, big_log])
    window.table.select((6, 7))                                     # the last cell of the 7 x 8 table
    window.apply_mode(A.KEEP)
    window.open_paths([small_tune])                                 # 4 x 5: that cell does not exist any more
    assert window.tune.shape == (4, 5) and window.overrides == {}
    cur = window.table.current_cell()
    assert cur is None or (cur[0] < 4 and cur[1] < 5)
    for action in (lambda: window.set_cylinder(FRONT), lambda: window.set_view("trust"), window.toggle_theme, window.grab):
        action()
    window.clear_logs()
    window.add_logs([big_log])
    assert window.result is not None


def test_session_round_trip_says_when_a_log_is_gone(window, tmp_path):
    tune_path, log_path = _files(tmp_path)
    second = str(tmp_path / "second.mlg")
    rear, front = synth.base_tables()
    t, cols = synth.simulate(synth.grid_plan(seconds=3.0), rear, front, {REAR: _flat(1.06), FRONT: _flat(0.97)}, seed=4)
    synth.write_mlg(second, synth.CHANNELS, cols, t)
    assert window.act_save.isEnabled() is False and window.btn_export.isEnabled()      # a session can be opened first
    window.open_paths([tune_path, log_path, second])
    window.table.select((3, 4))
    window.apply_mode(A.KEEP)
    session = str(tmp_path / "work.tasession")
    export.save_session(session, window.tune.path, [lg.path for lg in window.logs], window.settings, window.overrides)
    table = window.full.cylinders[REAR].new.copy()
    window.clear_logs()
    window.open_paths([session])                                    # dropped on the window
    assert len(window.logs) == 2 and window.overrides == {(REAR, 3, 4): (A.KEEP, 1.0)}
    assert np.array_equal(window.full.cylinders[REAR].new, table) and window.shown == []
    os.remove(second)
    window.load_session_file(session)
    assert len(window.logs) == 1
    assert window.shown and "missing" in window.shown[-1][0] and "second.mlg" in window.shown[-1][1]
    broken = tmp_path / "broken.tasession"
    broken.write_text("[1, 2, 3]")
    window.load_session_file(str(broken))
    assert "not opened" in window.shown[-1][0]


def test_exporting_during_a_replay_exports_what_the_screen_then_shows(window, tmp_path):
    from PySide6.QtGui import QGuiApplication

    tune_path, log_path = _files(tmp_path)
    window.open_paths([tune_path, log_path])
    window.replay_seek(window.rp_total * 0.3)
    assert window.result is not window.full
    assert "in the first" in window.verdict_side.text()
    part = float(window.result.cylinders[REAR].samples_seconds)
    assert 0 < part < float(window.full.cylinders[REAR].samples_seconds)
    assert f"{part:.0f} s usable" in window.verdict_side.text()
    window.copy_table(REAR)
    assert window.rp_pos is None and window.result is window.full           # the replay was ended first
    assert QGuiApplication.clipboard().text() == export.paste_block(window.tune, REAR, window.full.cylinders[REAR].new)


def test_enter_in_the_settings_dialog_applies(window):
    from PySide6.QtWidgets import QPushButton

    from ta_gui.settings_dialog import SettingsDialog

    dlg = SettingsDialog(Settings(), window)
    defaults = [b.text() for b in dlg.findChildren(QPushButton) if b.isDefault()]
    assert defaults == ["Apply"]
    assert [b.text() for b in dlg.findChildren(QPushButton) if b.autoDefault() and not b.isDefault()] == []
    dlg.spins["ripple_limit_pct"].setValue(6.0)
    dlg._accept()
    assert dlg.result_settings.ripple_limit_pct == 6.0 and dlg.result_settings.problems() == []
    dlg.close()


def test_a_copy_of_a_loaded_log_is_left_out(window, tmp_path):
    tune_path, log_path = _files(tmp_path)
    window.open_paths([tune_path, log_path])
    copy = str(tmp_path / "bike (1).mlg")
    shutil.copyfile(log_path, copy)
    seconds = window.full.cylinders[REAR].samples_seconds
    window.add_logs([copy])
    assert len(window.logs) == 1 and window.full.cylinders[REAR].samples_seconds == seconds
