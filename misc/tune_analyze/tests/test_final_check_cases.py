"""Cases the final check of the second review brought up.  Each test says what went wrong before."""
import os

import numpy as np
import pytest

import synth
from ta import analyze as A
from ta import explain, export, mlg, tune as tune_mod
from ta.evidence import build_trace
from ta.explain import cell_explanation
from ta.msq import Msq
from ta.settings import Settings
from ta.tune import FRONT, REAR

ROW = {load: i for i, load in enumerate(synth.LOAD_BINS)}
COL = {rpm: i for i, rpm in enumerate(synth.RPM_BINS)}


def _flat(value):
    return lambda rpm, load: np.full(np.shape(rpm), value)


def _analyze(tmp_path, tables, error, plan=None, settings=None, **kw):
    tn = tune_mod.tune_from_msq(Msq(synth.make_msq(*tables)), str(tmp_path / "tune.msq"))
    t, cols = synth.simulate(plan or synth.grid_plan(), *tables, error, **kw)
    path = str(tmp_path / "log.mlg")
    synth.write_mlg(path, synth.CHANNELS, cols, t)
    return A.analyze(tn, [mlg.read_mlg(path)], settings or Settings())


def _rough(rpm, load, by, cyl=REAR, lean=1.0):
    """Readings of one table node that jump about by ``by`` (as a fraction, evenly both ways) around ``lean``."""
    def scatter(c, r, ld, rng):
        here = (c == cyl) & (np.abs(r - rpm) < 40) & (np.abs(ld - load) < 2)
        return np.where(here, lean * (1.0 + rng.uniform(-by, by, np.size(r))), 1.0)
    return scatter


# ---- the readings of a flagged cell hold a fill back, they never push it ---------------------------------------------------
def test_a_false_lean_reading_that_also_jumps_about_gains_no_fuel(tmp_path):
    # The tune is right.  With the throttle closed air reaches the rear sensor: it reads 20 % lean in the 20 and
    # 30 kPa rows, and above 2750 RPM that false reading also jumps about.  Where it was steady the cylinder
    # comparison held the cell.  Where it jumped, the cell was flagged as noisy first, the comparison never saw
    # it, and its fill was lifted to the rich edge of its own readings: 14 % more fuel on a reading the app had
    # just declined to believe and that the other cylinder contradicted (160 such cells in 61 real runs).
    rear, front = synth.base_tables()

    def air(cyl, rpm, load, rng):
        fooled = (cyl == REAR) & (load < 35)
        jumpy = fooled & (rpm > 2750)
        factor = np.where(fooled, 1.20, 1.0)
        return np.where(jumpy, factor * (1.0 + rng.uniform(-0.075, 0.075, np.size(rpm))), factor)

    res = _analyze(tmp_path, (rear, front), {REAR: _flat(1.0), FRONT: _flat(1.0)}, contaminate=air,
                   coast=lambda rpm, load: load < 35)
    cr = res.cylinders[REAR]
    closed_rows = slice(0, 2)
    noisy = cr.status[closed_rows] == A.NOISY
    assert noisy.sum() >= 4 and (cr.status[closed_rows] == A.DISAGREE).sum() >= 4       # both kinds are in the ride
    assert cr.measured_pct[closed_rows][noisy].min() > 12.0                              # the readings do ask for fuel
    assert cr.change_pct[closed_rows].max() < 0.3                                        # and none of it is given
    assert (cr.also_suspect[closed_rows] & noisy).any()                                  # the comparison's word counts


def test_one_noisy_cell_that_reads_lean_among_cells_on_target_stays(tmp_path):
    # no second cylinder to compare with: one cell reads 30 % lean and jumps about, its eight neighbours read on
    # target.  The neighbours' fill (no change) was overruled by the cell's own rich edge: +26 %.
    rear, front = synth.base_tables()
    r, c = ROW[55], COL[2500]
    res = _analyze(tmp_path, (rear, front), {REAR: _flat(1.0), FRONT: _flat(1.0)},
                   settings=Settings(cross_check=False), contaminate=_rough(2500, 55, 0.075, lean=1.30))
    cr = res.cylinders[REAR]
    assert cr.status[r, c] == A.NOISY and cr.measured_pct[r, c] > 20.0
    assert abs(cr.change_pct[r, c]) < 0.3
    assert cr.fill_lower[r, c] <= cr.old[r, c] <= cr.fill_upper[r, c]                    # the tune's value is always allowed
    # with neighbours that DO ask for fuel the cell goes with them, as far as its own readings allow at most (its
    # scatter is even and the engine under power, so since the late check that is its median, not its rich edge)
    lean = _analyze(tmp_path, (rear, front), {REAR: _flat(1.10), FRONT: _flat(1.0)},
                    settings=Settings(cross_check=False), contaminate=_rough(2500, 55, 0.075, lean=1.30))
    cl = lean.cylinders[REAR]
    assert cl.status[r, c] == A.NOISY
    around = np.delete(cl.change_pct[r - 1:r + 2, c - 1:c + 2].ravel(), 4)
    assert around.min() > 5.0 and 5.0 < cl.change_pct[r, c] <= around.max() + 0.6


def test_rough_but_honest_readings_do_not_cost_a_cell_its_fuel(tmp_path):
    # The tune has a real bump in one cell and it is right.  The cell runs rough: its readings scatter evenly
    # around the target, enough to be flagged as noisy.  Its fill was the smooth surface through the VALUES of
    # the cells around it, which passes far below a bump, and the old bracket let it pull the cell down to the
    # rich edge of the scatter: 4 to 7 % of fuel out of a cell whose median read on target (85 real cells).
    rear, front = synth.base_tables()
    r, c = ROW[40], COL[2000]
    rear[r, c] = round(rear[r, c] * 1.14, 1)
    res = _analyze(tmp_path, (rear, front), {REAR: _flat(1.0), FRONT: _flat(1.0)}, contaminate=_rough(2000, 40, 0.10))
    cr = res.cylinders[REAR]
    assert cr.status[r, c] == A.NOISY and str(cr.reason[r, c]) == "ripple"
    assert abs(cr.measured_pct[r, c]) < 1.5
    # The bare surface passes 5 % and more below the bump.  Since the late check a noisy cell between believed
    # cells is held to the corrections those cells got (here none), so not even the fill takes fuel out.
    assert abs(cr.span_low_pct[r, c]) < 1.0 and abs(cr.span_high_pct[r, c]) < 1.0
    assert abs(cr.filled_ve[r, c] - cr.old[r, c]) < 0.6
    assert abs(cr.change_pct[r, c]) < 0.6                                # a table step or two, where it was 4 to 7 %
    said = " ".join(cell_explanation(cr, r, c, res.settings, res.cylinders[FRONT]))
    assert "held to that" in said


def test_a_noisy_cell_still_loses_what_its_neighbours_and_its_own_readings_both_object_to(tmp_path):
    # the other side of the rule: the whole table is 10 % rich and one cell runs rough.  Its neighbours lose
    # their fuel, its own median says the same, so the cell goes with them - no further than its own median asks
    rear, front = synth.base_tables()
    r, c = ROW[55], COL[3000]
    res = _analyze(tmp_path, (rear, front), {REAR: _flat(0.90), FRONT: _flat(1.0)}, contaminate=_rough(3000, 55, 0.10))
    cr = res.cylinders[REAR]
    assert cr.status[r, c] == A.NOISY
    around = np.delete(cr.change_pct[r - 1:r + 2, c - 1:c + 2].ravel(), 4)
    assert around.max() < -6.0
    assert around.min() - 0.6 <= cr.change_pct[r, c] < -4.0
    assert cr.new[r, c] >= cr.fill_lower[r, c] - 0.06


def _simulated(plan=None, error=None, **kw):
    rear, front = synth.base_tables()
    return synth.simulate(plan or synth.grid_plan(seconds=3.0), rear, front,
                          error or {REAR: _flat(1.0), FRONT: _flat(1.0)}, **kw)


def _write(tmp_path, name, cols, t, channels=None, **kw):
    path = str(tmp_path / name)
    os.makedirs(os.path.dirname(path), exist_ok=True)
    synth.write_mlg(path, channels or synth.CHANNELS, cols, t, **kw)
    return path


def _tune():
    rear, front = synth.base_tables()
    return tune_mod.tune_from_msq(Msq(synth.make_msq(rear, front)))


# ---- closed throttle ---------------------------------------------------------------------------------------------------------
def test_idling_while_the_bike_rolls_is_closed_throttle_although_the_ecu_sets_no_flag(tmp_path):
    # The ECU sets neither idle flag while the bike rolls with the engine at idle speed (clutch in, coasting to
    # a stop).  With believed flags that running counted as "throttle not closed" although the hand was off the
    # grip and the plate at rest: idle cells fell under the 70 % share, dropped out of the cylinder comparison
    # and were used for its "under power" baseline instead.
    plan = [(1000.0, 30.0, 20.0), (3000.0, 55.0, 6.0), (1000.0, 30.0, 20.0), (3500.0, 70.0, 6.0)]
    t, cols = _simulated(plan=plan, coast=lambda rpm, load: load < 35)
    rolling = (cols["veTableYAxis"] < 35) & (t > 30.0)             # the second idle: no flag from the ECU
    cols["Idle: idling"] = np.where(rolling, 0.0, cols["Idle: idling"])
    cols["Idle: coasting"] = np.where(rolling, 0.0, cols["Idle: coasting"])
    log = mlg.read_mlg(_write(tmp_path, "roll.mlg", cols, t))
    tr = build_trace(log, _tune(), Settings())
    assert not any("flags are not usable" in n for n in tr.notes)       # the flags are believed, as they should be
    closed = tr.idle | tr.coast
    at_rest = (cols["veTableYAxis"] < 35) & (cols["RPM"] < 1100)
    assert closed[at_rest].mean() > 0.97                                # the second idle counts as the first does
    assert closed[cols["veTableYAxis"] > 50].mean() < 0.01


# ---- one ride recorded twice ---------------------------------------------------------------------------------------------------
RIDE_CHANNELS = synth.CHANNELS + [("Uptime", "sec", "u32", 1.0, 0.0), ("rtcUnixEpochTime", "", "u32", 1.0, 0.0),
                                  ("mcuSerial", "", "u32", 1.0, 0.0), ("Fuel: Injection counter", "", "u32", 1.0, 0.0)]


def _two_recordings(tmp_path, calendar):
    """One ride as the laptop logged it (50 records a second) and as the SD card did (25); ``calendar(uptime)``
    is what the ECU's calendar clock shows."""
    t, cols = _simulated(plan=synth.grid_plan(seconds=4.0), error={REAR: _flat(1.05), FRONT: _flat(1.0)})
    uptime = np.floor(1000.0 + t)
    cols = dict(cols)
    cols["Uptime"] = uptime
    cols["rtcUnixEpochTime"] = calendar(uptime)
    cols["mcuSerial"] = np.full(t.size, 1688111224.0)
    cols["Fuel: Injection counter"] = np.floor(np.concatenate([[0.0], np.cumsum(cols["RPM"][:-1] / 60.0 * np.diff(t))]) + 500.0)
    laptop = mlg.read_mlg(_write(tmp_path, "laptop.mlg", cols, t, channels=RIDE_CHANNELS))
    slow = {k: v[::2] for k, v in cols.items()}
    slow["Time"] = 1000.0 + t[::2]
    card = mlg.read_mlg(_write(tmp_path, "card.mlg", slow, t[::2], channels=RIDE_CHANNELS, onboard=True))
    return laptop, card


@pytest.mark.parametrize("how", ["set during the ride", "corrected during the ride"])
def test_a_calendar_clock_that_is_set_during_the_ride_does_not_hide_the_second_recording(tmp_path, how):
    # The moment of power-on was taken as the median of calendar clock minus uptime.  With the clock set half way
    # through, that median fell on either side in the two recordings (or on the never-set default), they looked
    # like two power-ons, and the whole ride was counted twice without a word.
    before = 343_500_000.0 if how == "set during the ride" else 1_790_000_000.0 - 3600.0
    laptop, card = _two_recordings(tmp_path, lambda uptime: np.where(uptime < 1100.0, before, 1_790_000_000.0) + uptime)
    alone = A.analyze(_tune(), [laptop], Settings())
    both = A.analyze(_tune(), [laptop, card], Settings())
    assert card.elsewhere is not None and card.elsewhere.mean() > 0.97
    assert both.cylinders[REAR].samples_seconds == pytest.approx(alone.cylinders[REAR].samples_seconds, rel=0.01)
    assert any("recorded the same" in n for n in both.notes)


# ---- choices that do not fit the table, and copies in folders of the same name ---------------------------------------------------
def test_a_choice_for_a_cell_the_table_does_not_have_is_no_choice(tmp_path):
    # a session saved with a 16 x 24 table and opened with a tune of 7 x 8: IndexError, and in the app no message
    t, cols = _simulated(error={REAR: _flat(1.05), FRONT: _flat(1.0)})
    log = mlg.read_mlg(_write(tmp_path, "ride.mlg", cols, t))
    plain = A.analyze(_tune(), [log], Settings())
    res = A.analyze(_tune(), [log], Settings(), overrides={(REAR, 15, 23): (A.KEEP, 1.0), (REAR, 2, 2): (A.KEEP, 1.0),
                                                           (FRONT, 40, 1): (A.USE_MEASURED, 0.5)})
    assert res.cylinders[REAR].new[2, 2] == res.cylinders[REAR].old[2, 2]
    kept = np.ones(plain.cylinders[REAR].new.shape, dtype=bool)
    kept[2, 2] = False
    assert np.array_equal(res.cylinders[REAR].new[kept], plain.cylinders[REAR].new[kept])
    assert np.array_equal(res.cylinders[FRONT].new, plain.cylinders[FRONT].new)
    assert "table" in export.text_report(res, {(REAR, 15, 23): (A.KEEP, 1.0)}).lower()        # the report still writes


def test_copies_in_folders_of_the_same_name_are_told_apart_by_their_paths(tmp_path):
    t, cols = _simulated()
    one = mlg.read_mlg(_write(tmp_path, "a/logs/ride.mlg", cols, t))
    two = mlg.read_mlg(_write(tmp_path, "b/logs/ride.mlg", cols, t))
    _kept, notes = A.unique_logs([one, two])
    assert len(notes) == 1 and str(tmp_path / "a" / "logs" / "ride.mlg") in notes[0] and str(tmp_path / "b" / "logs" / "ride.mlg") in notes[0]


# ---- one VE table for both cylinders ---------------------------------------------------------------------------------------------
def _one_table(tmp_path, edit=None):
    rear, front = synth.base_tables()
    tn = tune_mod.tune_from_msq(Msq(synth.make_msq(rear, front).replace('"Separate Tables"', '"Single Table"')))
    t, cols = synth.simulate(synth.grid_plan(seconds=3.0), rear, front, {REAR: _flat(1.0), FRONT: _flat(1.15)})
    if edit is not None:
        edit(t, cols)
    return tn, mlg.read_mlg(_write(tmp_path, "ride.mlg", cols, t))


def test_with_one_table_a_choice_that_cannot_be_honoured_does_not_shut_the_other_cylinder_out(tmp_path):
    # The table is right for the rear; the front needs 15 % more.  In one cell the rear wideband gave nothing,
    # and a session holds "Use the readings" for that rear cell.  The choice has nothing to work with and is
    # not applied, but the cell still counted as set by hand: the table kept the tune's value there, a pit of
    # 12 % in the row for a front cylinder with trusted readings saying it was lean.
    r, c = ROW[70], COL[3000]

    def rear_dropout(t, cols):
        here = (np.abs(cols["RPM"] - 3000) < 300) & (np.abs(cols["veTableYAxis"] - 70) < 9)
        cols["Rear Lambda"] = np.where(here, 0.0, cols["Rear Lambda"])
        cols["wb1isValid"] = np.where(here, 0.0, 1.0)

    tn, log = _one_table(tmp_path, rear_dropout)
    plain = A.analyze(tn, [log], Settings())
    assert not np.isfinite(plain.cylinders[REAR].measured_pct[r, c]) and plain.cylinders[FRONT].measured_pct[r, c] > 12.0
    assert plain.cylinders[REAR].change_pct[r, c] > 9.0                              # one witness: the table follows it
    stale = {(REAR, r, c): (A.USE_MEASURED, 1.0)}
    res = A.analyze(tn, [log], Settings(), overrides=stale)
    assert not A.mode_available(res.cylinders[REAR], r, c, A.USE_MEASURED)
    assert res.cylinders[REAR].new[r, c] == plain.cylinders[REAR].new[r, c]
    said = " ".join(cell_explanation(res.cylinders[FRONT], r, c, res.settings, res.cylinders[REAR]))
    assert "set by hand" not in said


def test_with_one_table_the_share_slider_scales_the_change_of_the_shared_table(tmp_path):
    # "Apply 50 % of the change" in the Rear view swapped the cell over to the rear cylinder's OWN correction
    # (none here) instead of half of the change the table gets for the front
    tn, log = _one_table(tmp_path)
    r, c = ROW[55], COL[2500]
    full = A.analyze(tn, [log], Settings()).cylinders[REAR]
    assert full.change_pct[r, c] > 9.0
    half = A.analyze(tn, [log], Settings(), overrides={(REAR, r, c): (A.AUTO, 0.5)})
    for cyl in (REAR, FRONT):
        got = half.cylinders[cyl]
        assert got.new[r, c] == pytest.approx(full.old[r, c] + 0.5 * (full.new[r, c] - full.old[r, c]), abs=0.06)
    assert np.array_equal(half.cylinders[REAR].new, half.cylinders[FRONT].new)


# ---- what a log is told about --------------------------------------------------------------------------------------------------
def test_a_blend_in_the_third_table_is_taken_out_of_the_logged_ve_too(tmp_path):
    # only veBlendOutput 1 and 2 were looked at: a blend from table 3 or 4 went whole into the recommendation
    t, cols = _simulated()
    cols["veBlendOutput 3"] = np.where(cols["RPM"] > 3250, 6.0, 0.0)
    factor = 1.0 + cols["veBlendOutput 3"] / 100.0
    cols["Fuel: Rear VE"] = cols["Fuel: Rear VE"] * factor
    cols["ve2value"] = cols["ve2value"] * factor
    channels = synth.CHANNELS + [("veBlendOutput 3", "%", "i16", 0.01, 0.0)]
    res = A.analyze(_tune(), [mlg.read_mlg(_write(tmp_path, "blend.mlg", cols, t, channels=channels))], Settings())
    for cyl in (REAR, FRONT):
        assert np.abs(res.cylinders[cyl].change_pct).max() < 0.5
    assert any("VE blend tables were at work" in n for n in res.notes)


def test_a_log_in_which_the_ecu_knew_the_phase_for_part_of_the_ride_says_so(tmp_path):
    # with the phase known for a part only, the swing was measured for some cells and silently not for the rest
    t, cols = _simulated()
    cols["sync: We Know Engine Phase"] = (t < 0.45 * t[-1]).astype(float)
    channels = synth.CHANNELS + [("sync: We Know Engine Phase", "", "u8", 1.0, 0.0)]
    res = A.analyze(_tune(), [mlg.read_mlg(_write(tmp_path, "part.mlg", cols, t, channels=channels))], Settings())
    said = [n for n in res.notes if "knew the engine phase for only" in n]
    assert len(said) == 1 and "not checked for the rest" in said[0]
    whole = A.analyze(_tune(), [mlg.read_mlg(_write(tmp_path, "whole.mlg", cols, t))], Settings())
    assert not any("knew the engine phase" in n for n in whole.notes)


# ---- the command line, and where the time went ---------------------------------------------------------------------------------
def test_the_command_line_says_when_a_log_carries_another_tune(tmp_path, capsys):
    # with logs that carry different tunes the corrected tune was built on the first log's tune, and nothing said
    # that another log had run a different one (the desktop app did say it)
    import tune_analyze

    rear, front = synth.base_tables()
    timing = '<constant digits="1" name="ignitionTiming" units="deg">{}</constant>'
    info = '"rusEFI test.hd81"' + chr(10) + '"Capture Date: Mon Jan 01 00:00:00 PST 2026"' + chr(10)
    t, cols = _simulated(error={REAR: _flat(1.05), FRONT: _flat(1.0)})
    monday = _write(tmp_path, "monday.mlg", cols, t, info=info + synth.make_msq(rear, front, extra=timing.format("10.0")) + chr(0))
    t2, cols2 = _simulated(error={REAR: _flat(1.05), FRONT: _flat(1.0)}, seed=7)
    tuesday = _write(tmp_path, "tuesday.mlg", cols2, t2, info=info + synth.make_msq(rear, front, extra=timing.format("14.0")) + chr(0))
    assert tune_analyze.main([monday, tuesday]) == 0
    out = capsys.readouterr().out
    assert ("tuesday.mlg carries a tune of its own that differs from the tune in use (monday.mlg) in 1 setting "
            "(ignitionTiming), not in the VE tables") in out
    assert "monday.mlg carries a tune of its own" not in out


def test_where_the_time_went_adds_up_to_what_was_recorded(tmp_path):
    # a record stands for no more than three usual steps: the time inside a longer pause was in no line at all,
    # so the lines summed to less than the seconds "recorded" shown beside them
    t, cols = _simulated()
    cols = dict(cols)
    cols["outputRequestPeriod"] = cols["outputRequestPeriod"].copy()
    cols["outputRequestPeriod"][100::100] = 0.15e6                         # every 2 s one record came 0.15 s late
    res = A.analyze(_tune(), [mlg.read_mlg(_write(tmp_path, "pause.mlg", cols, t))], Settings())
    late = t.size // 100
    rows = dict(explain.gate_breakdown(res, REAR))
    assert 0.07 * late < rows["Pauses between records"] < 0.11 * late      # 0.15 s less the three steps a record stands for
    assert sum(rows.values()) == pytest.approx(res.traces[0].log.duration, abs=0.5)
    whole = A.analyze(_tune(), [mlg.read_mlg(_write(tmp_path, "whole.mlg", _simulated()[1], t))], Settings())
    assert "Pauses between records" not in dict(explain.gate_breakdown(whole, REAR))
