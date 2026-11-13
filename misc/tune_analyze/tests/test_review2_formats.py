"""Files in and out: cases the second review brought up.  Each test says what went wrong before."""
import io
import json
import os
import sys

import numpy as np
import pytest

import synth
import tune_analyze
from ta import analyze as A
from ta import explain, export, mlg, rides, tune as tune_mod
from ta.msq import Msq
from ta.settings import Settings
from ta.tune import FRONT, REAR


def _flat(value):
    return lambda rpm, load: np.full(np.shape(rpm), value)


def _tune(extra=""):
    rear, front = synth.base_tables()
    return tune_mod.tune_from_msq(Msq(synth.make_msq(rear, front, extra=extra)))


def _ride(seconds=3.0, error=1.05, **kw):
    rear, front = synth.base_tables()
    return synth.simulate(synth.grid_plan(seconds=seconds), rear, front, {REAR: _flat(error), FRONT: _flat(1.0)}, **kw)


def _write(tmp_path, name, cols, t, channels=None, **kw):
    path = str(tmp_path / name)
    os.makedirs(os.path.dirname(path), exist_ok=True)
    synth.write_mlg(path, channels or synth.CHANNELS, cols, t, **kw)
    return path


# ---- the same recording twice ---------------------------------------------------------------------------------------------------
@pytest.mark.parametrize("order", ["full_first", "copy_first"])
def test_a_copy_taken_while_the_logger_was_still_writing_is_counted_once(tmp_path, order):
    # A copy made during the ride holds the first part of the finished log, record for record.  Only identical
    # files were recognised, so loading both doubled the seconds and the passes of that part: cells passed the
    # least-data rules on data that was not there.
    t, cols = _ride()
    full = mlg.read_mlg(_write(tmp_path, "ride.mlg", cols, t))
    m = int(t.size * 0.3)
    part = mlg.read_mlg(_write(tmp_path, "copy of ride.mlg", {k: v[:m] for k, v in cols.items()}, t[:m]))
    assert mlg.same_recording(part, full) == "first_in_second" and mlg.same_recording(full, part) == "second_in_first"
    alone = A.analyze(_tune(), [full], Settings())
    logs = [full, part] if order == "full_first" else [part, full]
    both = A.analyze(_tune(), logs, Settings())
    assert len(both.traces) == 1 and both.traces[0].log is full
    for cyl in (REAR, FRONT):
        assert np.array_equal(both.cylinders[cyl].new, alone.cylinders[cyl].new)
        assert np.array_equal(both.cylinders[cyl].stats.visits, alone.cylinders[cyl].stats.visits)
    said = [n for n in both.notes if "holds the first" in n]
    assert said and "copy of ride.mlg" in said[0] and f"first {m} records of ride.mlg" in said[0] and "left out" in said[0]


def test_a_different_ride_is_not_taken_for_a_copy(tmp_path):
    t, cols = _ride()
    a = mlg.read_mlg(_write(tmp_path, "a.mlg", cols, t))
    t2, cols2 = _ride(seed=7)
    b = mlg.read_mlg(_write(tmp_path, "b.mlg", cols2, t2))
    assert mlg.same_recording(a, b) is None
    kept, notes = A.unique_logs([a, b])
    assert kept == [a, b] and not notes


def test_two_files_of_the_same_name_are_told_apart_by_their_folders(tmp_path):
    t, cols = _ride()
    one = mlg.read_mlg(_write(tmp_path, os.path.join("laptop", "ride.mlg"), cols, t))
    two = mlg.read_mlg(_write(tmp_path, os.path.join("usb stick", "ride.mlg"), cols, t))
    kept, notes = A.unique_logs([one, two])
    assert kept == [one]
    assert "usb stick" in notes[0] and "laptop" in notes[0]


# ---- what an older recording left in an SD-card file -------------------------------------------------------------------------------
def _sd_file_with_an_older_recording(tmp_path, seam_step, n_new=2100, n_old=900):
    """An SD-card file: a new recording, then record-aligned records of an older one (its own counter, its own
    clock ``seam_step`` seconds on from the new recording's last record), then padding."""
    def recording(n, start, rpm):
        t = np.arange(n) * 0.04
        cols = {name: np.zeros(n) for name, *_ in synth.CHANNELS}
        cols["RPM"] = np.full(n, rpm)
        cols["Time"] = start + t
        return t, cols

    t_new, new = recording(n_new, 250.0, 2000.0)
    t_old, old = recording(n_old, 250.0 + (n_new - 1) * 0.04 + seam_step, 3000.0)
    a = _write(tmp_path, "new.mlg", new, t_new, onboard=True)
    b = _write(tmp_path, "old.mlg", old, t_old, onboard=True)
    data_begin = 24 + 89 * len(synth.CHANNELS)
    path = str(tmp_path / f"card {seam_step:+.2f}.mlg")
    with open(path, "wb") as fh:
        fh.write(open(a, "rb").read() + open(b, "rb").read()[data_begin:] + b"\xff" * 4096)
    return path


@pytest.mark.parametrize("seam_step", [0.34, -0.26, 295.0, -4.96])
def test_an_older_recording_in_the_tail_of_an_sd_card_file_is_never_analysed(tmp_path, seam_step):
    # Only a clock running back by more than half a second ended the recording.  An older recording whose clock
    # happens to be ahead of the new one, or a little behind it, was kept and analysed as part of the new ride.
    log = mlg.read_mlg(_sd_file_with_an_older_recording(tmp_path, seam_step))
    assert log.n == 2100
    assert set(np.unique(log.get("RPM"))) == {2000.0}
    assert any("after the end of the recording" in w for w in log.warnings)


def test_a_few_records_lost_by_the_card_do_not_end_the_recording(tmp_path):
    # the counter jumps by four and the clock by four records: the logger dropped three, the ride goes on
    n = 600
    t = np.arange(n) * 0.04
    cols = {name: np.zeros(n) for name, *_ in synth.CHANNELS}
    cols["RPM"] = np.full(n, 2000.0)
    cols["Time"] = 100.0 + t
    cols["Time"][300:] += 3 * 0.04
    path = _write(tmp_path, "lost.mlg", cols, t, onboard=True)
    data = bytearray(open(path, "rb").read())
    whole = mlg.read_mlg(path)
    stride = whole.records.dtype.itemsize
    begin = len(data) - n * stride
    for i in range(300, n):                                 # the counter is byte 1 of every record
        data[begin + i * stride + 1] = (i + 3) % 256
    open(path, "wb").write(bytes(data))
    log = mlg.read_mlg(path)
    assert log.n == n
    assert not any("after the end of the recording" in w for w in log.warnings)


def test_a_log_too_slow_to_be_of_use_says_so(tmp_path):
    t = np.arange(0, 60.0, 0.8)
    cols = {name: np.zeros(t.size) for name, *_ in synth.CHANNELS}
    cols["RPM"] = np.full(t.size, 2000.0)
    cols["Time"] = t
    log = mlg.read_mlg(_write(tmp_path, "slow.mlg", cols, t))
    assert any("fewer than two records a second" in w for w in log.warnings)
    t2, cols2 = _ride(rate=15.0)
    assert not any("fewer than two" in w for w in mlg.read_mlg(_write(tmp_path, "ok.mlg", cols2, t2)).warnings)


# ---- the tune file -----------------------------------------------------------------------------------------------------------------
def test_a_table_without_a_digits_attribute_keeps_its_decimals():
    # the table was written back in whole numbers: every cell of it rounded, the ones nobody changed included
    text = ('<msq>\n<constant cols="3" name="veTable" rows="2" units="%">\n   65.7 67.1 69.6 \n   70.2 71.0 73.3 \n</constant>\n'
            '<constant name="plain">3</constant>\n</msq>\n')
    msq = Msq(text)
    assert msq.constant("veTable").digits is None and msq.constant("veTable").write_digits == 1
    out = msq.patched({"veTable": np.array([[65.74, 67.1, 69.6], [70.2, 71.06, 73.3]])})
    assert "65.7 67.1 69.6" in out.text and "70.2 71.1 73.3" in out.text
    assert msq.constant("plain").write_digits == 0
    # with the attribute it is the attribute that counts
    assert Msq('<constant digits="2" name="x">1.5</constant>').constant("x").write_digits == 2


def test_a_utf8_tune_shows_its_names_as_written_and_saves_byte_for_byte(tmp_path):
    rear, front = synth.base_tables()
    text = synth.make_msq(rear, front, extra='<constant name="vehicleName">"Jörg’s 117"</constant>\r\n')
    raw = text.replace('encoding="ISO-8859-1"', 'encoding="UTF-8"').encode("utf-8")
    path = str(tmp_path / "console.msq")
    open(path, "wb").write(raw)
    tn = tune_mod.load_tune(path)
    assert tn.facts["vehicle"] == "Jörg’s 117"
    saved = str(tmp_path / "saved.msq")
    tn.msq.save(saved)
    assert open(saved, "rb").read() == raw
    # a tune as TunerStudio writes it (latin-1) reads as before
    latin = synth.make_msq(rear, front, extra='<constant name="vehicleName">"Jörg 117"</constant>\r\n')
    assert tune_mod.tune_from_msq(Msq(latin)).facts["vehicle"] == "Jörg 117"


@pytest.mark.parametrize("stored,banks", [(("1.0", "2.0"), {REAR: 1, FRONT: 2}), (("0.0", "1.0"), {REAR: 1, FRONT: 2}),
                                          (("1.0", "1.0"), {REAR: 1, FRONT: 1}), (("0.0", "0.0"), {REAR: 1, FRONT: 1}),
                                          (("2.0", "2.0"), {REAR: 2, FRONT: 2}), (("2.0", "3.0"), {REAR: 2, FRONT: 3})])
def test_bank_numbers_counted_from_zero_are_read_like_those_counted_from_one(stored, banks):
    extra = "".join(f'<constant digits="0" name="cylinderBankSelect{i + 1}">{v}</constant>\r\n' for i, v in enumerate(stored))
    tn = _tune(extra)
    assert tn.facts["bank"] == banks
    # A bank the firmware has is taken as written.  A real tune of May 2025 holds 2 and 3: its rear cylinder did
    # run on bank 2 (the pulse width in the log shows that bank 1's trim reached no injector).  The 3 is no bank,
    # and that is said for the cylinder it stands for instead of being passed over.
    said = [w for w in tn.warnings if "cylinderBankSelect puts" in w]
    assert bool(said) == (stored == ("2.0", "3.0"))
    if said:
        assert "the front cylinder on bank 3" in said[0] and "cannot be relied on" in said[0]


# ---- the command line ----------------------------------------------------------------------------------------------------------------
def test_the_command_line_survives_names_the_console_cannot_print(tmp_path, monkeypatch):
    # with its output sent to a file or a pipe, a name with a letter outside the Windows code page ended the run
    # in a traceback after the result files had been written
    t, cols = _ride()
    rear, front = synth.base_tables()
    folder = tmp_path / "Łukasz 日本"
    folder.mkdir()
    tune = str(folder / "bike ś.msq")
    open(tune, "w", newline="").write(synth.make_msq(rear, front))
    log = _write(folder, "ride ś.mlg", cols, t)
    piped = io.TextIOWrapper(io.BytesIO(), encoding="cp1252")
    monkeypatch.setattr(sys, "stdout", piped)
    assert tune_analyze.main([log, log, "--tune", tune, "--out", str(folder / "out")]) == 0
    piped.flush()
    printed = piped.buffer.getvalue().decode("cp1252")
    assert "Wrote:" in printed and "counted once" in printed
    assert len(os.listdir(folder / "out")) == 4


# ---- sessions ------------------------------------------------------------------------------------------------------------------------
def test_a_session_opens_from_any_folder(tmp_path, monkeypatch):
    # started with relative paths (the readme's own command line), the session stored them as given and could
    # not be reopened from another folder
    t, cols = _ride()
    rear, front = synth.base_tables()
    home = tmp_path / "bike"
    home.mkdir()
    open(home / "bike.msq", "w", newline="").write(synth.make_msq(rear, front))
    _write(home, "bike.mlg", cols, t)
    monkeypatch.chdir(home)
    session = str(home / "bike.session.json")
    export.save_session(session, "bike.msq", ["bike.mlg"], Settings(), {(REAR, np.int64(2), np.int32(3)): (A.KEEP, 1.0)})
    stored = json.load(open(session, encoding="utf-8"))
    assert os.path.isabs(stored["tune"]) and os.path.isabs(stored["logs"][0])
    assert stored["overrides"] == [{"cyl": REAR, "row": 2, "col": 3, "mode": "keep", "scale": 1.0}]
    monkeypatch.chdir(tmp_path)
    tune_path, logs, _s, overrides = export.load_session(session)
    assert os.path.exists(tune_path) and os.path.exists(logs[0]) and overrides == {(REAR, 2, 3): (A.KEEP, 1.0)}
    # an older session with relative paths: looked for next to the session file
    stored["tune"], stored["logs"] = "bike.msq", ["bike.mlg"]
    json.dump(stored, open(session, "w", encoding="utf-8"))
    tune_path, logs, _s, _o = export.load_session(session)
    assert os.path.samefile(tune_path, home / "bike.msq") and os.path.samefile(logs[0], home / "bike.mlg")


def test_a_session_says_which_saved_settings_it_could_not_use(tmp_path):
    session = str(tmp_path / "s.json")
    export.save_session(session, "", [], Settings(max_change_pct=10.0, skip_overrun=True), {})
    stored = json.load(open(session, encoding="utf-8"))
    stored["settings"]["steady_rpm"] = 0
    json.dump(stored, open(session, "w", encoding="utf-8"))
    dropped = []
    _t, _l, s, _o = export.load_session(session, dropped)
    assert dropped == ["steady_rpm"] and s.max_change_pct == 10.0 and s.skip_overrun is True
    assert s.steady_rpm == Settings().steady_rpm


def test_a_session_that_cannot_be_written_leaves_the_old_one_whole(tmp_path):
    session = str(tmp_path / "s.json")
    export.save_session(session, "a.msq", [], Settings(), {})
    before = open(session, "rb").read()
    with pytest.raises(TypeError):
        export.save_session(session, "a.msq", [], Settings(), {(REAR, 1, 1): (A.KEEP, object())})
    assert open(session, "rb").read() == before


# ---- notes ---------------------------------------------------------------------------------------------------------------------------
def test_a_tune_that_does_not_match_gets_one_note_per_log(tmp_path):
    # the same sentence for the rear and again for the front took two of the three notes the app has room for
    t, cols = _ride()
    log = mlg.read_mlg(_write(tmp_path, "ride.mlg", cols, t))
    rear, front = synth.base_tables()
    other = tune_mod.tune_from_msq(Msq(synth.make_msq(np.round(rear * 1.1, 1), np.round(front * 1.1, 1))))
    res = A.analyze(other, [log], Settings())
    said = [n for n in res.notes if "different table" in n]
    assert len(said) == 1 and "logged rear and" in said[0] and "logged front VE values match this tune's tables" in said[0]


# ---- one ride recorded twice: by the laptop and by the ECU's SD card ---------------------------------------------------------------
RIDE_CHANNELS = synth.CHANNELS + [("Uptime", "sec", "u32", 1.0, 0.0), ("rtcUnixEpochTime", "", "u32", 1.0, 0.0),
                                  ("mcuSerial", "", "u32", 1.0, 0.0), ("Fuel: Injection counter", "", "u32", 1.0, 0.0)]


def _with_ecu_clock(t, cols, power_on=1_790_000_000, uptime0=1000.0, serial=1688111224, calendar=True):
    """The channels that say which ride a log is of: the ECU's clock, its calendar clock, its serial number and
    its count of injections since power-on."""
    out = dict(cols)
    uptime = np.floor(uptime0 + t)
    out["Uptime"] = uptime
    out["rtcUnixEpochTime"] = (power_on if calendar else 343_500_000) + uptime
    out["mcuSerial"] = np.full(t.size, float(serial))
    out["Fuel: Injection counter"] = np.floor(np.concatenate([[0.0], np.cumsum(cols["RPM"][:-1] / 60.0 * np.diff(t))]) + 500.0)
    return out


def _both_recordings(tmp_path, calendar=True, part=slice(None)):
    """One ride as the laptop logged it (50 records a second, or a ``part`` of it) and as the SD card did (25)."""
    t, cols = _ride(seconds=4.0)
    cols = _with_ecu_clock(t, cols, calendar=calendar)
    laptop = str(tmp_path / "laptop.mlg")
    synth.write_mlg(laptop, RIDE_CHANNELS, {k: v[part] for k, v in cols.items()}, t[part] - t[part][0])
    card = str(tmp_path / "card.mlg")
    slow = {k: v[::2] for k, v in cols.items()}
    slow["Time"] = 1000.0 + t[::2]
    synth.write_mlg(card, RIDE_CHANNELS, slow, t[::2], onboard=True)
    return mlg.read_mlg(laptop), mlg.read_mlg(card)


@pytest.mark.parametrize("calendar", [True, False])
def test_a_ride_logged_by_laptop_and_sd_card_is_counted_once(tmp_path, calendar):
    # Loading both recordings of one ride doubled its seconds and its passes.  With the ECU's calendar clock the
    # moment of power-on settles it; without one (never set) the injection counter does.
    laptop, card = _both_recordings(tmp_path, calendar)
    alone = A.analyze(_tune(), [laptop], Settings())
    for logs in ([laptop, card], [card, laptop]):
        both = A.analyze(_tune(), logs, Settings())
        assert card.elsewhere is not None and card.elsewhere.mean() > 0.97 and laptop.elsewhere is None
        for cyl in (REAR, FRONT):
            assert both.cylinders[cyl].samples_seconds == pytest.approx(alone.cylinders[cyl].samples_seconds, rel=0.01)
            assert np.array_equal(both.cylinders[cyl].stats.visits, alone.cylinders[cyl].stats.visits)
            assert np.abs(both.cylinders[cyl].new - alone.cylinders[cyl].new).max() < 0.11
        said = [n for n in both.notes if "recorded the same" in n]
        assert said and "taken from laptop.mlg" in said[0] and "left out of card.mlg" in said[0]
        # where the time went adds up too: the card's seconds are shown as recorded elsewhere, not as used twice
        rows = dict(explain.gate_breakdown(both, REAR))
        assert rows["Used"] == pytest.approx(both.cylinders[REAR].samples_seconds, rel=0.01)
        assert rows["Also recorded in another log"] > 0.9 * card.duration
    # each on its own is analysed in full again
    assert A.analyze(_tune(), [card], Settings()).cylinders[REAR].samples_seconds > 0.9 * alone.cylinders[REAR].samples_seconds
    assert card.elsewhere is None


def test_only_the_stretch_both_logs_hold_is_left_out(tmp_path):
    # the laptop was plugged in for the middle third of the ride only: the card's first and last third still count
    n = int(_ride(seconds=4.0)[0].size)
    laptop, card = _both_recordings(tmp_path, part=slice(n // 3, 2 * n // 3))
    whole = A.analyze(_tune(), [card], Settings()).cylinders[REAR].samples_seconds
    both = A.analyze(_tune(), [laptop, card], Settings())
    assert 0.25 < card.elsewhere.mean() < 0.42
    assert both.cylinders[REAR].samples_seconds == pytest.approx(whole, rel=0.06)


@pytest.mark.parametrize("calendar", [True, False])
def test_two_rides_over_the_same_seconds_of_the_ecu_clock_are_two_rides(tmp_path, calendar):
    # the ECU's clock starts from zero at every key-on, so two rides on different days cover the same seconds
    t, cols = _ride(seconds=4.0)
    monday = _with_ecu_clock(t, cols, power_on=1_790_000_000, calendar=calendar)
    t2, cols2 = _ride(seconds=4.0, seed=9, error=1.02)
    cols2 = {k: v[::-1].copy() if k in ("RPM", "veTableYAxis", "MAP", "TPS") else v for k, v in cols2.items()}   # another route
    friday = _with_ecu_clock(t2, cols2, power_on=1_790_345_600, calendar=calendar)
    a, b = str(tmp_path / "monday.mlg"), str(tmp_path / "friday.mlg")
    synth.write_mlg(a, RIDE_CHANNELS, monday, t)
    synth.write_mlg(b, RIDE_CHANNELS, friday, t2)
    kept, notes = A.unique_logs([mlg.read_mlg(a), mlg.read_mlg(b)])
    assert len(kept) == 2 and not notes and all(log.elsewhere is None for log in kept)


def test_another_ecu_is_never_the_same_ride(tmp_path):
    t, cols = _ride(seconds=4.0)
    one, two = str(tmp_path / "one.mlg"), str(tmp_path / "two.mlg")
    synth.write_mlg(one, RIDE_CHANNELS, _with_ecu_clock(t, cols, calendar=False), t)
    synth.write_mlg(two, RIDE_CHANNELS, _with_ecu_clock(t, cols, calendar=False, serial=1687390327), t)
    assert rides.same_ride(mlg.read_mlg(one), mlg.read_mlg(two)) is None


# ---- one VE table for both cylinders -------------------------------------------------------------------------------------------
def _single_table_tune():
    rear, front = synth.base_tables()
    return tune_mod.tune_from_msq(Msq(synth.make_msq(rear, front).replace('"Separate Tables"', '"Single Table"')))


def _single_table_ride(tmp_path, rear_error, front_error, front_ve_logged="unused table", front_wideband=True):
    rear, front = synth.base_tables()
    t, cols = synth.simulate(synth.grid_plan(seconds=3.0), rear, front, {REAR: _flat(rear_error), FRONT: _flat(front_error)})
    if front_ve_logged == "zero":
        cols["ve2value"] = np.zeros(t.size)
    if not front_wideband:
        cols["Front Lambda"] = np.zeros(t.size)
        cols["wb2isValid"] = np.zeros(t.size)
    return mlg.read_mlg(_write(tmp_path, "ride.mlg", cols, t))


@pytest.mark.parametrize("front_ve_logged", ["unused table", "zero"])
def test_one_table_for_both_cylinders_follows_the_cylinder_that_needs_more_fuel(tmp_path, front_ve_logged):
    # With useSecondVeTable = "Single Table" the ECU fuels both cylinders from veTable.  That table was corrected
    # from the rear wideband alone: with the rear 8 % rich and the front 4 % lean it lost 8 %, which left the
    # front 12 % lean.  The front's readings were set against ve2Table, which the ECU does not use, and a note
    # claimed that "the ECU ran a different table".  What such an ECU logs as the front's VE is a lookup of that
    # unused table (first case) or zero (second case): neither is the VE that fuelled the front.
    rear, front = synth.base_tables()
    tn = _single_table_tune()
    assert tn.shared_table and np.array_equal(tn.ve[FRONT].values, tn.ve[REAR].values)
    res = A.analyze(tn, [_single_table_ride(tmp_path, 0.92, 1.04, front_ve_logged)], Settings())
    rear_res, front_res = res.cylinders[REAR], res.cylinders[FRONT]
    seen = np.isfinite(front_res.measured_pct) & np.isfinite(rear_res.measured_pct)
    assert seen.sum() >= 40
    assert np.allclose(front_res.measured_pct[seen], 4.0, atol=0.7)             # judged against the table that fuels it
    assert np.allclose(rear_res.measured_pct[seen], -8.0, atol=0.7)
    assert np.array_equal(rear_res.new, front_res.new)                          # one table, one answer
    change = (rear_res.new / rear_res.old - 1.0) * 100.0
    assert (change[seen] > 1.5).all() and (change[seen] < 4.7).all()            # it follows the front, which needs more
    assert rear_res.follows_other[seen].all() and not front_res.follows_other[seen].any()
    assert not any("different table" in n for n in res.notes)
    assert any("fuels both cylinders from one VE table" in n for n in res.notes)
    # the text of a rear cell says whose readings set it
    r, c = (int(v[0]) for v in np.nonzero(seen))
    said = " ".join(explain.cell_explanation(rear_res, r, c, res.settings, front_res))
    assert "This table fuels the front cylinder too" in said and "follows the cylinder that needs more" in said
    # the saved tune: veTable carries the answer, ve2Table is exactly what it was
    saved = tn.with_tables({cyl: cr.new for cyl, cr in res.cylinders.items()})
    assert np.array_equal(saved.array("ve2Table"), np.round(front, 1))
    assert np.allclose(saved.array("veTable"), np.round(rear_res.new, 1), atol=0.051)
    assert saved.constant("ve2Table").inner == tn.msq.constant("ve2Table").inner


def test_with_one_table_the_richer_cylinder_does_not_lean_the_other(tmp_path):
    # the mirror image: the rear needs 5 % more, the front reads 6 % rich.  The table follows the rear, and the
    # front stays rich rather than the rear going lean on the front's word.
    tn = _single_table_tune()
    res = A.analyze(tn, [_single_table_ride(tmp_path, 1.05, 0.94)], Settings())
    rear_res, front_res = res.cylinders[REAR], res.cylinders[FRONT]
    seen = np.isfinite(front_res.measured_pct) & np.isfinite(rear_res.measured_pct)
    change = (rear_res.new / rear_res.old - 1.0) * 100.0
    assert (change[seen] > 2.0).all() and np.array_equal(rear_res.new, front_res.new)
    assert not rear_res.follows_other[seen].any() and front_res.follows_other[seen].all()


def test_with_one_table_a_cylinder_without_a_wideband_leaves_the_table_to_the_other(tmp_path):
    # the three real single-table logs on file have no usable front wideband: correcting the table from the rear
    # sensor is the right thing there, and the reader is told that this is what happened
    tn = _single_table_tune()
    res = A.analyze(tn, [_single_table_ride(tmp_path, 0.92, 1.04, front_wideband=False)], Settings())
    rear_res = res.cylinders[REAR]
    seen = np.isfinite(rear_res.measured_pct)
    change = (rear_res.new / rear_res.old - 1.0) * 100.0
    assert (change[seen] < -5.0).all()
    assert np.array_equal(res.cylinders[FRONT].new, rear_res.new)
    assert any("front cylinder has no usable wideband data" in n and "corrected from the other cylinder's readings alone" in n
               for n in res.notes)
    assert not any("different table" in n for n in res.notes)


def test_with_one_table_a_cell_set_by_hand_stays_as_set(tmp_path):
    # the one table is the rear's to set by hand: a cell kept by hand is not raised again for the front, and a
    # choice stored for the front (from a session written before) changes nothing
    tn = _single_table_tune()
    log = _single_table_ride(tmp_path, 0.92, 1.04)
    plain = A.analyze(tn, [log], Settings())
    kept = A.analyze(tn, [log], Settings(), overrides={(REAR, 3, 3): (A.KEEP, 1.0), (FRONT, 2, 2): (A.KEEP, 1.0)})
    assert kept.cylinders[REAR].new[3, 3] == kept.cylinders[REAR].old[3, 3] == kept.cylinders[FRONT].new[3, 3]
    assert kept.cylinders[REAR].new[2, 2] == plain.cylinders[REAR].new[2, 2] != plain.cylinders[REAR].old[2, 2]


def test_the_command_line_writes_one_table_once(tmp_path, capsys):
    rear, front = synth.base_tables()
    text = synth.make_msq(rear, front).replace('"Separate Tables"', '"Single Table"')
    tune_path = tmp_path / "bike.msq"
    tune_path.write_bytes(text.encode("latin-1"))
    log = _single_table_ride(tmp_path, 0.92, 1.04)
    out = tmp_path / "out"
    assert tune_analyze.main(["--tune", str(tune_path), "--out", str(out), log.path]) == 0
    names = sorted(os.listdir(out))
    assert [n for n in names if n.endswith("paste.txt")] == ["bike - rear VE paste.txt"]
    saved = Msq.from_file(str(out / "bike - analyzed.msq"))
    assert np.array_equal(saved.array("ve2Table"), np.round(front, 1))
    assert (saved.array("veTable") > np.round(rear, 1)).sum() >= 40


def test_with_one_table_a_cell_only_one_cylinder_saw_follows_that_cylinder(tmp_path):
    # Where one cylinder has no data in a cell there is one witness, and the table follows it either way, as with
    # one wideband.  ("The cylinder that needs more" would have let a cylinder without any data hold the table
    # up: the rear's wideband dead above 3000 RPM, the front reading 6 % rich there, and nothing would move.)
    rear, front = synth.base_tables()
    tn = _single_table_tune()
    t, cols = synth.simulate(synth.grid_plan(seconds=3.0), rear, front, {REAR: _flat(0.92), FRONT: _flat(0.94)})
    high = cols["RPM"] > 3250
    cols["Rear Lambda"] = np.where(high, 0.0, cols["Rear Lambda"])       # no reading from the rear sensor up there
    cols["wb1isValid"] = np.where(high, 0.0, 1.0)
    res = A.analyze(tn, [mlg.read_mlg(_write(tmp_path, "ride.mlg", cols, t))], Settings())
    rear_res, front_res = res.cylinders[REAR], res.cylinders[FRONT]
    assert np.array_equal(rear_res.new, front_res.new)
    change = (rear_res.new / rear_res.old - 1.0) * 100.0
    alone = (rear_res.status == A.UNVISITED) & np.isfinite(front_res.measured_pct)
    assert alone.sum() >= 14 and (change[alone] < -3.0).all()            # the front's -6 %, at the share its data earns
    assert (rear_res.follows_other[alone] == A.FOLLOWS_ONLY).all()
    both = np.isfinite(rear_res.measured_pct) & np.isfinite(front_res.measured_pct)
    assert both.sum() >= 20 and (change[both] > -6.2).all() and (change[both] < -3.0).all()   # the front needs more: -6, not -8
    r, c = (int(v[0]) for v in np.nonzero(alone))
    said = " ".join(explain.cell_explanation(rear_res, r, c, res.settings, front_res))
    assert "has no data of its own here, so the table follows the front cylinder's readings" in said
    assert "keeps the tune's value" not in said


def test_with_one_table_the_reader_is_told_how_far_apart_the_cylinders_are(tmp_path):
    # the table can be right for one of them only: the tuner must see that the other runs rich by the difference
    tn = _single_table_tune()
    res = A.analyze(tn, [_single_table_ride(tmp_path, 0.92, 1.04)], Settings())
    said = [n for n in res.notes if "more than 3 % apart" in n]
    assert len(said) == 1 and "up to 13 %" in said[0] and "the other one runs rich by that difference" in said[0]
    # two cylinders that ask for the same get no such note
    same = A.analyze(tn, [_single_table_ride(tmp_path, 1.05, 1.04)], Settings())
    assert not any("apart" in n for n in same.notes)


def test_with_one_table_the_front_view_says_why_a_cell_is_not_what_its_readings_ask(tmp_path):
    tn = _single_table_tune()
    log = _single_table_ride(tmp_path, 1.05, 0.94)
    res = A.analyze(tn, [log], Settings())
    front_res, rear_res = res.cylinders[FRONT], res.cylinders[REAR]
    said = " ".join(explain.cell_explanation(front_res, 3, 3, res.settings, rear_res))
    assert "This table fuels the rear cylinder too, and its readings ask for more fuel here" in said
    kept = A.analyze(tn, [log], Settings(), overrides={(REAR, 3, 3): (A.KEEP, 1.0)})
    said = " ".join(explain.cell_explanation(kept.cylinders[FRONT], 3, 3, kept.settings, kept.cylinders[REAR]))
    assert "this cell was set by hand in the Rear view" in said


def test_with_one_table_the_verdict_speaks_of_one_table(tmp_path):
    # "Rear cylinder: 56 cells change ... Front cylinder: 56 cells change ..." read as two tables being changed
    tn = _single_table_tune()
    res = A.analyze(tn, [_single_table_ride(tmp_path, 0.92, 1.04)], Settings())
    lines = explain.summary_lines(res)
    assert lines[1].startswith("VE table (one for both cylinders): 56 cells change (+")
    assert lines[2].startswith("Rear cylinder's readings: 56 trusted") and lines[3].startswith("Front cylinder's readings: 56 trusted")
    assert not any("cylinder:" in line for line in lines)
    # a tune with its two tables in use keeps a line per table
    two = A.analyze(_tune(), [_single_table_ride(tmp_path, 0.92, 1.04)], Settings())
    assert explain.summary_lines(two)[1].startswith("Rear cylinder: ") and explain.summary_lines(two)[2].startswith("Front cylinder: ")


def test_a_laptop_log_across_two_power_ons_meets_the_cards_two_files(tmp_path):
    # TunerStudio keeps logging while the key is cycled; the SD card starts a new file at each power-on.  The
    # ECU clock starts over inside the laptop's log, and such a log was not looked at at all: both of the card's
    # files were counted on top of it.
    t1, c1 = _ride(seconds=3.0)
    t2, c2 = _ride(seconds=3.0, error=0.95, seed=5)
    first = _with_ecu_clock(t1, c1, power_on=1_790_000_000, uptime0=1000.0)
    second = _with_ecu_clock(t2, c2, power_on=1_790_000_900, uptime0=3.0)
    both = {k: np.concatenate([first[k], second[k]]) for k in first}
    t_both = np.concatenate([t1, t1[-1] + 0.02 + t2])
    laptop = mlg.read_mlg(_write(tmp_path, "laptop.mlg", both, t_both, channels=RIDE_CHANNELS))
    cards = []
    for name, t, cols in (("card 1.mlg", t1, first), ("card 2.mlg", t2, second)):
        slow = {k: v[::2] for k, v in cols.items()}
        slow["Time"] = cols["Uptime"][::2] + (t[::2] % 1.0)
        path = str(tmp_path / name)
        synth.write_mlg(path, RIDE_CHANNELS, slow, t[::2], onboard=True)
        cards.append(mlg.read_mlg(path))
    assert len(rides.signatures(laptop)) == 2 and len(rides.signatures(cards[0])) == 1
    alone = A.analyze(_tune(), [laptop], Settings())
    for logs in ([laptop] + cards, cards + [laptop]):
        res = A.analyze(_tune(), logs, Settings())
        assert all(card.elsewhere is not None and card.elsewhere.mean() > 0.97 for card in cards) and laptop.elsewhere is None
        for cyl in (REAR, FRONT):
            assert res.cylinders[cyl].samples_seconds == pytest.approx(alone.cylinders[cyl].samples_seconds, rel=0.01)
            assert np.array_equal(res.cylinders[cyl].stats.visits, alone.cylinders[cyl].stats.visits)
        assert len([n for n in res.notes if "recorded the same" in n]) == 2
    # the card's first file is no recording of the second power-on, whatever seconds the two clocks share
    assert rides.same_ride(cards[0], cards[1]) is None


def test_a_hole_in_one_log_leaves_the_other_logs_records_of_it_in(tmp_path):
    # the laptop was unplugged for the middle third of the ride: only the card recorded it, so it counts.  (The
    # shared stretch was taken as one span from its first to its last second, which dropped the hole from both.)
    t, cols = _ride(seconds=4.0)
    cols = _with_ecu_clock(t, cols)
    n = t.size
    keep = np.r_[0:n // 3, 2 * n // 3:n]
    laptop = mlg.read_mlg(_write(tmp_path, "laptop.mlg", {k: v[keep] for k, v in cols.items()}, t[keep], channels=RIDE_CHANNELS))
    slow = {k: v[::2] for k, v in cols.items()}
    slow["Time"] = 1000.0 + t[::2]
    path = str(tmp_path / "card.mlg")
    synth.write_mlg(path, RIDE_CHANNELS, slow, t[::2], onboard=True)
    card = mlg.read_mlg(path)
    whole = A.analyze(_tune(), [card], Settings()).cylinders[REAR].samples_seconds
    res = A.analyze(_tune(), [laptop, card], Settings())
    assert 0.6 < card.elsewhere.mean() < 0.72
    assert res.cylinders[REAR].samples_seconds == pytest.approx(whole, rel=0.06)


def test_a_second_three_logs_hold_stays_in_one_of_them(tmp_path):
    # which of two logs keeps a shared second is the same in every pair they are in, so no second is left out
    # of all three
    t, cols = _ride(seconds=3.0)
    cols = _with_ecu_clock(t, cols)
    logs = []
    for name, step in (("a.mlg", 1), ("b.mlg", 2), ("c.mlg", 3)):
        part = {k: v[::step] for k, v in cols.items()}
        logs.append(mlg.read_mlg(_write(tmp_path, name, part, t[::step], channels=RIDE_CHANNELS)))
    alone = A.analyze(_tune(), [logs[0]], Settings())
    for order in ([0, 1, 2], [2, 1, 0], [1, 2, 0]):
        res = A.analyze(_tune(), [logs[i] for i in order], Settings())
        assert logs[0].elsewhere is None and logs[1].elsewhere.mean() > 0.97 and logs[2].elsewhere.mean() > 0.97
        assert res.cylinders[REAR].samples_seconds == pytest.approx(alone.cylinders[REAR].samples_seconds, rel=0.01)
