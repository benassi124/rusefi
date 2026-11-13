"""Cases a second review of the evidence stage brought up, each with what went wrong before it was fixed:
VE blends with another table loaded, the closed throttle (flags that are never set, a missing flag, cruise
control), channel names of newer and older firmware, and the note about a slow log's blind engine speeds."""
import numpy as np
import pytest

import synth
from ta import analyze as A
from ta import mlg, tune as tune_mod
from ta.channels import discover
from ta.evidence import (GATE_KEY, PLATE_REST_MARGIN, build_trace, closed_throttle, cycle_swing_note,
                         logged_ve_holds_blend)
from ta.msq import Msq
from ta.settings import Settings
from ta.tune import FRONT, REAR, Table2D

RPM_BINS = np.asarray(synth.RPM_BINS, dtype=float)
LOAD_BINS = np.asarray(synth.LOAD_BINS, dtype=float)
HIGH = RPM_BINS > 3250                              # the table columns a blend acts on in these cases
BLEND = ("veBlendOutput 1", "%", "i16", 0.01, 0.0)


def _flat(value):
    return lambda rpm, load: np.full(np.shape(rpm), value)


def _tune(rear_scale=1.0, front_scale=None):
    rear, front = synth.base_tables()
    front_scale = rear_scale if front_scale is None else front_scale
    return tune_mod.tune_from_msq(Msq(synth.make_msq(np.round(rear * rear_scale, 1), np.round(front * front_scale, 1))))


def _read(tmp_path, cols, t, name="log.mlg", channels=None, **kw):
    path = str(tmp_path / name)
    synth.write_mlg(path, channels or synth.CHANNELS, cols, t, **kw)
    return mlg.read_mlg(path)


def _notes(res, word):
    return [n for n in res.notes if word in n]


# ---- VE blend tables -------------------------------------------------------------------------------------------------
def _blended_ride(tmp_path, factor, front_too=True, name="blend.mlg", plan=None):
    """The ECU ran the base tables with a VE blend on top (``factor(t, rpm, load)``) and both sensors read on
    target: nothing in those tables is wrong, whatever tune is loaded into the analyzer afterwards."""
    rear, front = synth.base_tables()
    t, cols = synth.simulate(plan or synth.grid_plan(seconds=3.0), rear, front, {REAR: _flat(1.0), FRONT: _flat(1.0)})
    f = factor(t, cols["RPM"], cols["veTableYAxis"])
    cols["veBlendOutput 1"] = (f - 1.0) * 100.0
    cols["Fuel: Rear VE"] = cols["Fuel: Rear VE"] * f
    if front_too:
        cols["ve2value"] = cols["ve2value"] * f
    return _read(tmp_path, cols, t, name=name, channels=synth.CHANNELS + [BLEND])


def _above_3250(blend):
    return lambda t, rpm, load: np.where(rpm > 3250, blend, 1.0)


def _no_blend(t, rpm, load):
    return np.ones(t.size)


LOADED = {"the whole table x1.01": 1.01, "the whole table x1.05": 1.05,
          "the blended columns x1.03": np.where(HIGH, 1.03, 1.0)[None, :],
          "the blended columns x1.10": np.where(HIGH, 1.10, 1.0)[None, :]}


@pytest.mark.parametrize("blend", [0.92, 1.08])
@pytest.mark.parametrize("loaded", list(LOADED))
def test_a_blend_is_taken_out_whatever_table_is_loaded(tmp_path, blend, loaded):
    # Before: the blend's share came out of the logged VE only if the loaded table matched the ECU's to 0.5 VE.
    # With any other table loaded (a later revision, a rescale, an edit where the blend acts) the whole blend
    # landed in the recommendation, about -6 % in trusted cells with a -8 % blend, and no note spoke of a blend.
    tn = _tune(LOADED[loaded])
    with_blend = A.analyze(tn, [_blended_ride(tmp_path, _above_3250(blend))], Settings())
    plain = A.analyze(tn, [_blended_ride(tmp_path, _no_blend, name="plain.mlg")], Settings())
    for cyl in (REAR, FRONT):
        got, want = with_blend.cylinders[cyl], plain.cylinders[cyl]
        # the same ride without a blend gets the same table (to a step of the table)
        assert np.abs(got.new / want.new - 1.0).max() < 0.004
        assert np.array_equal(got.status, want.status)
    said = _notes(with_blend, "VE blend tables were at work")
    assert len(said) == 1 and "on the rear and front VE" in said[0]
    assert not _notes(plain, "VE blend")
    # a tune that is not the ECU's is still reported as such, against the lookup with the blend on it
    assert max(with_blend.traces[0].tune_match.values()) < 0.7 and _notes(with_blend, "different table")


def test_the_blend_decision_asks_what_no_table_difference_can_explain(tmp_path):
    # A +8 % blend above 3250 RPM, and the loaded tune has just those columns raised 10 %.  The plain slope of
    # ln(logged VE / lookup) on ln(blend) is negative here, because the edit sits exactly where the blend acts:
    # a decision by that slope alone would leave the blend in the table.  With the part a table difference can
    # explain taken out first, the logged VE is seen to step with the blend.
    log = _blended_ride(tmp_path, _above_3250(1.08))
    tn = _tune(LOADED["the blended columns x1.10"])
    cm = discover(log)
    rpm, load = cm.get(log, "rpm"), cm.get(log, "load")
    lookup = tn.ve[REAR].interp(rpm, load)
    logged, factor = cm.get(log, "ve_1"), 1.0 + cm.get(log, "ve_blend_1") / 100.0
    plain_slope = np.polyfit(np.log(factor), np.log(logged / lookup), 1)[0]
    assert plain_slope < 0.0
    rf, cf = tn.ve[REAR].frac_index(rpm, load)
    assert logged_ve_holds_blend(logged, lookup, factor, rpm >= 500, rf, cf, tn.shape)
    # and a logged VE that ignores the blend is told apart with the same table loaded
    assert not logged_ve_holds_blend(logged / factor, lookup, factor, rpm >= 500, rf, cf, tn.shape)


def test_a_small_blend_against_tables_that_differ_everywhere():
    # A 2 % blend that comes in with the cam near 2900 RPM, and a loaded tune up to 5 % off the ECU's in every cell
    # (another revision of the tune).  The plain slope of ln(logged VE / lookup) on ln(blend) is then noise: it
    # comes out anywhere from -0.3 to +3.8 over these rides although the logged VE holds the blend in all of them.
    # Inside the table's cells the logged VE is still seen to follow the blend, and where it cannot be seen the
    # blend is taken to be in it.
    rear, _front = synth.base_tables()
    plain_says_no = told_apart = 0
    for seed in range(12):
        rng = np.random.default_rng(seed)
        n = 3000
        rpm = np.clip(3000 + np.cumsum(rng.normal(0, 25, n)), 1000, 5000)
        load = np.clip(55 + np.cumsum(rng.normal(0, 0.6, n)), 20, 100)
        factor = 1.0 - 0.02 * np.clip((rpm - 2900.0) / 150.0, 0.0, 1.0)
        tune = Table2D("veTable", rear * (1.0 + rng.uniform(-0.05, 0.05, rear.shape)), RPM_BINS, LOAD_BINS)
        lookup = tune.interp(rpm, load)
        logged = np.round(Table2D("veTable", rear, RPM_BINS, LOAD_BINS).interp(rpm, load) * factor * (1.0 + rng.normal(0, 0.003, n)), 1)
        rf, cf = tune.frac_index(rpm, load)
        plain_says_no += np.polyfit(np.log(factor), np.log(logged / lookup), 1)[0] < 0.35
        assert logged_ve_holds_blend(logged, lookup, factor, np.ones(n, bool), rf, cf, rear.shape)
        if 0.05 < np.mean(factor < 1.0) < 0.95:         # the cam went both ways during the ride: there is something to see
            told_apart += not logged_ve_holds_blend(logged / factor, lookup, factor, np.ones(n, bool), rf, cf, rear.shape)
    assert plain_says_no >= 2 and told_apart >= 5


def test_a_logged_ve_that_does_not_move_with_the_blend_is_left_alone(tmp_path):
    # The blend acts on the rear only: the front's logged VE stays the plain table.  Before, with another table
    # loaded, neither cylinder was touched and the rear took the whole blend; taking it out of both would be as
    # wrong for the front.  The note says which cylinder was treated how.
    tn = _tune(1.05)
    res = A.analyze(tn, [_blended_ride(tmp_path, _above_3250(0.92), front_too=False)], Settings())
    plain = A.analyze(tn, [_blended_ride(tmp_path, _no_blend, name="plain.mlg")], Settings())
    for cyl in (REAR, FRONT):
        assert np.abs(res.cylinders[cyl].new / plain.cylinders[cyl].new - 1.0).max() < 0.004
    said = _notes(res, "VE blend tables were at work")
    assert len(said) == 1 and "taken out of the logged rear VE" in said[0] and "front VE does not move with the blend" in said[0]


@pytest.mark.parametrize("front_too", [True, False])
def test_a_blend_that_follows_the_table_grid(tmp_path, front_too):
    # A blend rising from nothing at the 3000 column to +8 % at the 3500 column looks just like another table,
    # so nothing is left once a table difference is taken out.  The logged VE is then taken to hold the blend,
    # unless it plainly does not from one table node to the next (a front VE the blend does not act on), and
    # that with a rescaled tune (x1.03) loaded as with a matching one.
    ramp = lambda t, rpm, load: 1.0 + 0.08 * np.clip((rpm - 3000.0) / 500.0, 0.0, 1.0)  # noqa: E731
    tn = _tune(1.03)
    res = A.analyze(tn, [_blended_ride(tmp_path, ramp, front_too=front_too)], Settings())
    plain = A.analyze(tn, [_blended_ride(tmp_path, _no_blend, name="plain.mlg")], Settings())
    for cyl in (REAR, FRONT):
        assert np.abs(res.cylinders[cyl].new / plain.cylinders[cyl].new - 1.0).max() < 0.004
    said = _notes(res, "VE blend tables were at work")[0]
    assert ("on the rear and front VE" in said) == front_too and ("front VE does not move" in said) == (not front_too)


def test_the_rear_logged_ve_is_not_judged_from_node_to_node(tmp_path):
    # The one case no log can settle: a blend that sits on the table's own columns, and a loaded tune raised on
    # just those columns by more than half the blend (+8 % blend, columns x1.10).  From node to node that looks
    # exactly like a logged VE without the blend.  For the rear cylinder the firmware is known to log the VE
    # after its blend tables, so the rear is not asked that way and gets the same table as without a blend.
    # The front's VE comes from code that is not public: there the nodes decide, here wrongly, and the note
    # says what was done and asks to check.
    ramp = lambda t, rpm, load: 1.0 + 0.08 * np.clip((rpm - 3000.0) / 500.0, 0.0, 1.0)  # noqa: E731
    tn = _tune(np.where(RPM_BINS >= 3500, 1.10, 1.0)[None, :])
    res = A.analyze(tn, [_blended_ride(tmp_path, ramp)], Settings())
    plain = A.analyze(tn, [_blended_ride(tmp_path, _no_blend, name="plain.mlg")], Settings())
    assert np.abs(res.cylinders[REAR].new / plain.cylinders[REAR].new - 1.0).max() < 0.004
    said = _notes(res, "VE blend tables were at work")[0]
    assert "taken out of the logged rear VE" in said and "front VE does not move with the blend" in said
    assert "Check the corrections where the blend acts" in said


def test_a_blend_that_never_moves_is_taken_to_be_in_the_logged_ve(tmp_path):
    # +5 % in every record, tune x1.03 loaded: nothing in the log can tell a blend that is always there from a
    # table that differs.  The firmware computes the logged VE after its blend tables, so it is taken to hold
    # it.  Before, the blend stayed in and the recommendation came out about 4 % high.
    tn = _tune(1.03)
    res = A.analyze(tn, [_blended_ride(tmp_path, lambda t, rpm, load: np.full(t.size, 1.05))], Settings())
    plain = A.analyze(tn, [_blended_ride(tmp_path, _no_blend, name="plain.mlg")], Settings())
    for cyl in (REAR, FRONT):
        assert np.abs(res.cylinders[cyl].new / plain.cylinders[cyl].new - 1.0).max() < 0.004
    assert "x1.05 on the rear and front VE" in _notes(res, "VE blend tables were at work")[0]


def test_a_blend_that_never_moves_is_settled_by_the_ecus_own_table(tmp_path):
    # +6 % in every record and a front VE channel that does not hold the blend: nothing moves, so how the logged
    # VE moves cannot tell.  With the ECU's own tune loaded the fit can: the logged front VE is the plain lookup
    # to the last digit.  Taking it to hold the blend removed 6 % from a front table that was right.
    tn = _tune(1.0)
    always = lambda t, rpm, load: np.full(t.size, 1.06)         # noqa: E731
    res = A.analyze(tn, [_blended_ride(tmp_path, always, front_too=False)], Settings())
    plain = A.analyze(tn, [_blended_ride(tmp_path, _no_blend, name="plain.mlg")], Settings())
    for cyl in (REAR, FRONT):
        assert np.abs(res.cylinders[cyl].new / plain.cylinders[cyl].new - 1.0).max() < 0.004
    assert "the logged front VE does not move with the blend" in _notes(res, "VE blend tables were at work")[0]
    # with another table loaded neither lookup fits, and the fit is not asked: the logged VE is taken to hold it
    other = A.analyze(_tune(1.03), [_blended_ride(tmp_path, always, name="both.mlg")], Settings())
    assert "x1.06 on the rear and front VE" in _notes(other, "VE blend tables were at work")[0]


# ---- closed throttle -------------------------------------------------------------------------------------------------
def _closed(log, tn=None):
    """closed_throttle() on a log: (coasting, idling, notes, rpm, load as logged)."""
    cm = discover(log)
    notes = []
    rpm = cm.get(log, "rpm")
    coast, idle = closed_throttle(log, cm, tn or _tune(), rpm, Settings(), notes)
    return coast, idle, notes, rpm, cm.get(log, "load")


def _ride(tmp_path, plan=None, coast=None, cruise=None, drop=(), change=None, name="ride.mlg", rate=50.0):
    rear, front = synth.base_tables()
    t, cols = synth.simulate(plan or synth.grid_plan(seconds=3.0), rear, front, {REAR: _flat(1.0), FRONT: _flat(1.0)},
                             coast=coast, cruise=cruise, rate=rate)
    if change is not None:
        change(t, cols)
    return _read(tmp_path, cols, t, name=name, channels=[c for c in synth.CHANNELS if c[0] not in drop])


def _light(rpm, load):
    return load < 35


def _stuck(t, cols):
    for name in synth.ECU_FLAGS:
        cols[name] = np.zeros(t.size)


def test_flags_that_are_never_set_are_not_believed(tmp_path):
    # SD-card logs of one firmware line carry idling / coasting flags that are simply never set.  They do not
    # toggle, so they passed for states: no closed-throttle running was recognised (248 s of idling in one
    # real log), the comparison of the cylinders was silently off for those cells, and nothing said so.
    log = _ride(tmp_path, coast=_light, change=_stuck)
    coast, idle, notes, rpm, load = _closed(log)
    closed = coast | idle
    assert closed[load < 34].mean() > 0.98 and not closed[load > 36].any()
    assert idle[(load < 34) & (rpm < 1200)].all() and coast[(load < 34) & (rpm > 1500)].all()
    assert len(notes) == 1 and "not usable" in notes[0] and "set in only 0 %" in notes[0]
    assert "a grip position under 2 % with the throttle plate at rest is taken as a closed throttle" in notes[0]
    # and the analysis sees the closed-throttle cells again
    share = A.closed_share(A.analyze(_tune(), [log], Settings()).cylinders[REAR].stats)
    assert np.nanmin(share[LOAD_BINS < 35]) > 0.9 and np.nanmax(share[LOAD_BINS > 35]) < 0.1


def test_idling_comes_from_the_grip_when_the_log_has_only_the_coasting_flag(tmp_path):
    # Logs of the 2025 firmware lines have "Idle: coasting" but no "Idle: idling".  The one flag was taken as
    # it was and idling stayed unknown, although the grip position was in the log (33 real logs).
    log = _ride(tmp_path, coast=_light, drop=("Idle: idling",))
    coast, idle, notes, rpm, load = _closed(log)
    assert idle is not None and idle[(load < 34) & (rpm < 1200)].all() and not idle[load > 36].any()
    assert coast[(load < 34) & (rpm > 1500)].all() and not (coast & idle).any()
    assert notes == []
    # a coasting flag that is never set while the bike plainly coasts is not believed either
    log = _ride(tmp_path, coast=_light, drop=("Idle: idling",), change=_stuck, name="stuck.mlg")
    coast, idle, notes, rpm, load = _closed(log)
    assert coast[(load < 34) & (rpm > 1800)].all() and "coasting flag is not usable" in notes[0]


def _cruise(rpm, load):
    return (load > 50) & (load < 60) & (rpm > 2750)       # the 55 kPa row from 3000 RPM up


@pytest.mark.parametrize("flags", ["ecu", "noise", "none"])
def test_cruise_control_is_not_a_closed_throttle(tmp_path, flags):
    # On cruise control the rider's hand is off the grip while the ECU holds the plate open.  A grip at rest
    # was taken for a closed throttle (and the ECU's own coasting flag is set, it looks at the grip too): on a
    # real ride 610 s of steady cruise at 16 % throttle counted as coasting, 36 of 41 cells as closed-throttle
    # cells, and the setting that leaves coasting out threw 95 % of the ride away.
    def change(t, cols):
        if flags == "noise":                    # as in logs from the SD card: the grip has to decide
            rng = np.random.default_rng(5)
            for name in synth.ECU_FLAGS:
                cols[name] = rng.integers(0, 2, t.size).astype(float)

    log = _ride(tmp_path, coast=lambda rpm, load: load < 25, cruise=_cruise, change=change,
                drop=synth.ECU_FLAGS if flags == "none" else ())
    coast, idle, notes, rpm, load = _closed(log)
    on_cruise = (np.abs(load - 55) < 1) & (rpm > 2900)
    assert on_cruise.sum() > 500 and not (coast | idle)[on_cruise].any()
    assert (coast | idle)[load < 24].mean() > 0.98
    res = A.analyze(_tune(), [log], Settings())
    share = A.closed_share(res.cylinders[REAR].stats)
    row, cols_ = int(np.argmax(LOAD_BINS == 55)), RPM_BINS >= 3000
    assert np.nanmax(share[row, cols_]) < 0.05 and np.nanmin(share[LOAD_BINS < 25]) > 0.9
    # leaving closed-throttle coasting out drops the coasting and keeps the cruise
    kept = A.analyze(_tune(), [log], Settings(skip_overrun=True)).cylinders[REAR]
    assert (kept.status[row, cols_] == A.TRUSTED).all()
    assert (kept.status[0, RPM_BINS >= 1500] == A.UNVISITED).all()


def test_the_plate_may_sit_three_points_above_its_rest(tmp_path):
    # Measured on the real logs: coasting keeps the plate within 3 points of where it idles, light cruise
    # control starts 3 to 6 points up.  Two stretches with the grip at rest and the ECU's coasting flag set:
    # one with the plate 2 points above its rest, one 4 points above.
    assert PLATE_REST_MARGIN == 3.0
    plan = [(1000, 30, 20.0), (2500, 25, 10.0), (2600, 40, 10.0), (3000, 70, 5.0)]

    def change(t, cols):
        hand_off = cols["veTableYAxis"] < 45
        cols[synth.GRIP] = np.where(hand_off, 0.0, cols[synth.GRIP])
        cols["TPS"] = np.where(cols["veTableYAxis"] < 32, synth.PLATE_REST, cols["TPS"])
        cols["TPS"] = np.where(np.abs(cols["veTableYAxis"] - 25) < 1, synth.PLATE_REST + 2.0, cols["TPS"])
        cols["TPS"] = np.where(np.abs(cols["veTableYAxis"] - 40) < 1, synth.PLATE_REST + 4.0, cols["TPS"])
        cols["Idle: coasting"] = (hand_off & (cols["RPM"] >= 1250)).astype(float)
        cols["Idle: idling"] = (hand_off & (cols["RPM"] < 1250)).astype(float)

    coast, idle, notes, rpm, load = _closed(_ride(tmp_path, plan=plan, change=change))
    assert coast[np.abs(load - 25) < 0.5].all() and not coast[np.abs(load - 40) < 0.5].any()
    assert idle[(rpm < 1100) & (load < 31)].all() and notes == []


def test_the_plate_rest_is_found_in_a_log_without_an_idle(tmp_path):
    # A stretch of motorway on cruise control with two short moments of coasting and no idle (the card starts
    # a new file every eleven minutes).  The plate's rest is then its low end: the 2nd percentile.  The 10th
    # would sit in the cruise here, as it did in all four real logs of this kind, and the cruise would count
    # as a closed throttle again.
    plan = [(3200, 55, 60.0), (2800, 20, 4.0), (3200, 55, 60.0), (2600, 20, 4.0), (3200, 55, 60.0)]
    log = _ride(tmp_path, plan=plan, coast=lambda rpm, load: load < 25, cruise=lambda rpm, load: load > 50,
                drop=synth.ECU_FLAGS)
    coast, idle, notes, rpm, load = _closed(log)
    assert float(np.percentile(discover(log).get(log, "tps"), 10)) > 20.0         # the 10th percentile is cruise
    assert not coast[load > 50].any() and coast[load < 24].mean() > 0.98 and not idle.any()


def test_a_grip_that_never_reads_closed_is_not_believed(tmp_path):
    # A grip sensor resting at 3 % against an idle threshold of 2 %: it never reads closed, although the engine
    # idles for half a minute with the plate at rest.  The flags are used if they are good; with no flags the
    # log cannot say, which is better than "the throttle was never closed" (only a load of 60 kPa and up then
    # counts as running under power).
    plan = [(1000, 30, 30.0)] + synth.grid_plan(seconds=2.0)

    def offset(t, cols):
        cols[synth.GRIP] = cols[synth.GRIP] + 3.0

    coast, idle, notes, rpm, load = _closed(_ride(tmp_path, plan=plan, coast=_light, change=offset))
    assert len(notes) == 1 and "hardly ever reads under 2 %" in notes[0] and "not used to tell a closed throttle" in notes[0]
    assert idle[(load < 34) & (rpm < 1200)].all() and coast[(load < 34) & (rpm > 1500)].all()
    coast, idle, notes, rpm, load = _closed(_ride(tmp_path, plan=plan, coast=_light, change=offset, drop=synth.ECU_FLAGS, name="bare.mlg"))
    assert coast is None and idle is None and len(notes) == 1 and "hardly ever reads under 2 %" in notes[0]
    # since the late check that one note also says what follows (it said "no grip position" for a log that has one)
    assert "the log has no idling / coasting flags" in notes[0] and "cannot be told" in notes[0]
    assert "nor a grip position" not in notes[0]


# ---- channel names ---------------------------------------------------------------------------------------------------
MASTER_NAMES = {"Fuel: TPS AE Active": "Fuel: TPS AE: Active", "wb1isValid": "WBO1: isValid", "wb2isValid": "WBO2: isValid"}
MASTER_EXTRA = [("Fuel: TPS AE _ms or fraction", "ms/frac", "i16", 1 / 300, 0.0), ("Fuel Wall: correction", "mg", "f32", 1.0, 0.0),
                ("injectionMass 1", "g", "f32", 1.0, 0.0), ("WBO1: Pump duty", "%", "u8", 1.0, 0.0),
                ("WBO2: Pump duty", "%", "u8", 1.0, 0.0), ("VVT: vvtOutput", "%", "u8", 0.5, 0.0)]


def _master_log(tmp_path, name="master.mlg"):
    """One long hold logged by rusEFI master of late October 2026, with something for every gate to catch."""
    rear, front = synth.base_tables()
    t, cols = synth.simulate([(3000, 55, 45.0)], rear, front, {REAR: _flat(1.0), FRONT: _flat(1.0)})
    cols["wb1isValid"] = np.where((t > 8) & (t < 10), 0.0, 1.0)                 # the reading itself stays plausible
    cols["Fuel: TPS AE _ms or fraction"] = np.where((t > 16) & (t < 16.2), 1.2, 0.0)
    cols["injectionMass 1"] = np.full(t.size, 0.010)
    cols["Fuel Wall: correction"] = np.where((t > 24) & (t < 24.5), 0.5, 0.0)     # 5 % of the 10 mg injected
    cols["WBO1: Pump duty"] = np.where((t > 32) & (t < 33), 100.0, 50.0)          # pinned rich, reading 0.90 all the same
    cols["WBO2: Pump duty"] = np.full(t.size, 50.0)
    cols["VVT: vvtOutput"] = np.where(t > 40, 30.0, 0.0)
    channels = []
    for ch in synth.CHANNELS:
        new = MASTER_NAMES.get(ch[0], ch[0])
        cols[new] = cols[ch[0]]
        channels.append((new,) + tuple(ch[1:]))
    return t, _read(tmp_path, cols, t, name=name, channels=channels + MASTER_EXTRA)


def test_master_firmware_names_bind_and_their_gates_work(tmp_path):
    # rusEFI master renamed these channels in October 2026.  The roles stayed unbound and their gates were
    # silently off: with the same roles unbound the reference ride gave a front cell 16 % leaner, as "Trusted".
    t, log = _master_log(tmp_path)
    tr = build_trace(log, _tune(), Settings())
    cm = tr.channels
    assert {r: cm.name(r) for r in ("ae_active", "ae_fuel", "wall_corr", "wb_valid_1", "wb_valid_2", "wb_pump_1", "wb_pump_2", "vvt")} == {
        "ae_active": "Fuel: TPS AE: Active", "ae_fuel": "Fuel: TPS AE _ms or fraction", "wall_corr": "Fuel Wall: correction",
        "wb_valid_1": "WBO1: isValid", "wb_valid_2": "WBO2: isValid", "wb_pump_1": "WBO1: Pump duty",
        "wb_pump_2": "WBO2: Pump duty", "vvt": "VVT: vvtOutput"}
    gate = tr.gate[REAR]

    def gates(lo, hi):
        return {GATE_KEY.get(int(g), "used") for g in np.unique(gate[(t > lo) & (t < hi)])}

    assert gates(8.2, 9.8) == {"wideband"}              # the valid flag
    assert gates(16.05, 16.6) == {"accel"}              # enrichment fuel, with nothing in the "active" flag
    assert gates(24.05, 24.9) == {"accel"}              # wall film
    assert gates(32.1, 32.9) == {"range"}               # pump duty
    assert gates(13.5, 15.5) == {"used"} and tr.vvt_on[t > 41].all() and not tr.vvt_on[t < 39].any()
    assert (tr.gate[FRONT][(t > 32.1) & (t < 32.9)] == 0).all()        # the front's own sensor was fine
    assert not [n for n in tr.notes if "pump duty" in n or "wall-film" in n or "acceleration-enrichment" in n]


@pytest.mark.parametrize("name,role", [("Fuel: TPS AE add fuel ms", "ae_fuel"), ("Fuel: TPS AE (ms or fraction)", "ae_fuel"),
                                       ("Fuel: TPS acceleration add fuel ms", "ae_fuel")])
def test_enrichment_fuel_of_every_firmware_line_gates(tmp_path, name, role):
    # lts-25jersey logs call the enrichment fuel "Fuel: TPS AE add fuel ms" and the console writes master's name
    # with brackets: the role stayed unbound, and enrichment was gated by its flag alone, which drops before
    # the fuel does (3.6 s of 760 s slipped through on a real log).
    rear, front = synth.base_tables()
    t, cols = synth.simulate([(3000, 55, 20.0)], rear, front, {REAR: _flat(1.0), FRONT: _flat(1.0)})
    cols[name] = np.where((t > 10) & (t < 10.3), 2.0, 0.0)
    tr = build_trace(_read(tmp_path, cols, t, channels=synth.CHANNELS + [(name, "ms", "i16", 1 / 300, 0.0)]), _tune(), Settings())
    assert tr.channels.name(role) == name
    assert not tr.usable(REAR)[(t > 10.02) & (t < 10.7)].any() and tr.usable(REAR)[(t > 5) & (t < 9)].all()


def test_an_enrichment_channel_that_rests_above_zero_is_not_read_as_enrichment(tmp_path):
    # "ms or fraction": should a firmware ever log a multiplier there (1.0 at rest), "above zero" would call the
    # whole ride enrichment and nothing would be left.  Such a channel is set aside, and the log says so.
    rear, front = synth.base_tables()
    t, cols = synth.simulate([(3000, 55, 20.0)], rear, front, {REAR: _flat(1.0), FRONT: _flat(1.0)})
    cols["Fuel: TPS AE _ms or fraction"] = np.ones(t.size)
    tr = build_trace(_read(tmp_path, cols, t, channels=synth.CHANNELS + [MASTER_EXTRA[0]]), _tune(), Settings())
    assert tr.gate_seconds(REAR)["used"] > 15 and tr.gate_seconds(REAR)["accel"] == 0
    assert len([n for n in tr.notes if "above zero in 100 % of the running data" in n]) == 1


def test_the_resync_counter_of_sd_card_logs_splits_the_cycle_fold(tmp_path):
    # Logs from the SD card and the console write "sync: Phase Re-Sync Counter" with a hyphen; TunerStudio
    # drops it.  Unbound, the readings from before and after a 360 degree re-sync were folded together, and a
    # swing that is +/-6 % in each half cancels out.
    rear, front = synth.base_tables()
    t, cols = synth.simulate([(2000, 30, 40.0)], rear, front, {REAR: _flat(1.0), FRONT: _flat(1.0)},
                             swing=lambda cyl, rpm, load: np.full(np.shape(rpm), 0.06))
    late = t > 20
    cols["Sync: TDC Engine Phase"] = (cols["Sync: TDC Engine Phase"] + np.where(late, 360.0, 0.0)) % 720.0
    cols["sync: Phase Re-Sync Counter"] = late.astype(float)
    log = _read(tmp_path, cols, t, channels=synth.CHANNELS + [("sync: Phase Re-Sync Counter", "cnt", "u8", 1.0, 0.0)])
    res = A.analyze(_tune(), [log], Settings())
    assert res.traces[0].channels.name("phase_resync") == "sync: Phase Re-Sync Counter"
    r, c = synth.LOAD_BINS.index(30), synth.RPM_BINS.index(2000)
    assert res.cylinders[REAR].stats.cycle_amp[r, c] * 100 == pytest.approx(6.0, abs=1.0)


def test_the_engine_phase_of_older_firmware_is_used(tmp_path):
    # Firmware of 2025 called the phase channel "Sync: Engine Phase" and its flag "sync: Known Engine Phase".
    # Unbound, the swing of the reading was not measured on those logs at all.
    rear, front = synth.base_tables()
    t, cols = synth.simulate([(2000, 30, 30.0)], rear, front, {REAR: _flat(1.0), FRONT: _flat(1.0)},
                             swing=lambda cyl, rpm, load: np.full(np.shape(rpm), 0.06))
    cols["Sync: Engine Phase"] = cols["Sync: TDC Engine Phase"]
    cols["sync: Known Engine Phase"] = np.ones(t.size)
    channels = [(("Sync: Engine Phase",) + tuple(c[1:])) if c[0] == "Sync: TDC Engine Phase" else c for c in synth.CHANNELS]
    log = _read(tmp_path, cols, t, channels=channels + [("sync: Known Engine Phase", "", "u8", 1.0, 0.0)])
    res = A.analyze(_tune(), [log], Settings())
    r, c = synth.LOAD_BINS.index(30), synth.RPM_BINS.index(2000)
    assert res.cylinders[REAR].stats.cycle_amp[r, c] * 100 == pytest.approx(6.0, abs=1.0)
    assert not _notes(res, "engine-phase")


def test_a_log_without_a_gate_channel_says_so_once(tmp_path):
    # A gate whose channel is not in the log is off, and nothing said so: without the pump duty a reading the
    # sensor has pinned at its rich limit (0.70 to 0.75) goes into the cells as a reading.
    rear, front = synth.base_tables()
    t, cols = synth.simulate([(3000, 55, 20.0)], rear, front, {REAR: _flat(1.0), FRONT: _flat(1.0)})

    def gate_notes(log):
        return [n for n in build_trace(log, _tune(), Settings()).notes if "pump duty" in n or "wall-film" in n or "enrichment" in n]

    # the plain test log: an enrichment flag, but no pump duty and no wall film
    said = gate_notes(_read(tmp_path, cols, t))
    assert len(said) == 1
    assert said[0].startswith("no wideband pump duty: a reading stuck at the sensor's rich limit is recognised only below "
                              "lambda 0.70")
    assert "no usable wall-film channel" in said[0] and "acceleration" not in said[0]
    # no enrichment channel of either kind
    bare = [c for c in synth.CHANNELS if c[0] != "Fuel: TPS AE Active"]
    said = gate_notes(_read(tmp_path, cols, t, name="bare.mlg", channels=bare))
    assert len(said) == 1
    assert "no acceleration-enrichment or wall-film channel: tip-ins are recognised from throttle and load movement alone" in said[0]
    # a log from the SD card never has the pump duty: said once, as a fact about such logs
    cols["Time"] = 250.0 + t
    cols["Fuel: TPS acceleration add fuel ms"] = np.zeros(t.size)
    cols["Fuel: wall correction"] = np.zeros(t.size)
    cols["injectionMass 1"] = np.full(t.size, 0.010)
    card = bare + [("Fuel: TPS acceleration add fuel ms", "ms", "i16", 1 / 300, 0.0), ("Fuel: wall correction", "mg", "f32", 1.0, 0.0),
                   ("injectionMass 1", "g", "f32", 1.0, 0.0)]
    log = _read(tmp_path, cols, t, name="card.mlg", channels=card, onboard=True)
    assert log.variant == "onboard"
    assert gate_notes(log) == ["no wideband pump duty (logs from the SD card never have it): a reading stuck at the sensor's "
                               "rich limit is recognised only below lambda 0.70"]


# ---- the note about a slow log's blind engine speeds -------------------------------------------------------------------
def test_engine_off_records_do_not_hide_the_blind_speed_note(tmp_path):
    # TunerStudio polls about ten times faster while the engine is off.  With enough of those records before a
    # ride logged at 15 a second, the median step of the whole log was the fast one and the note was not written.
    rear, front = synth.base_tables()
    t, cols = synth.simulate(synth.grid_plan(seconds=3.0), rear, front, {REAR: _flat(1.0), FRONT: _flat(1.0)}, rate=15.0)
    n_off = int(150.0 * 175.0)
    t_off = np.arange(n_off) / 175.0
    both = {}
    for name, v in cols.items():
        head = np.full(n_off, 1e6 / 175.0) if name == "outputRequestPeriod" else np.zeros(n_off) if name in (
            "RPM", "Rear Lambda", "Front Lambda", "wb1isValid", "wb2isValid") else np.full(n_off, v[0])
        both[name] = np.concatenate([head, v])
    both["Time"] = np.concatenate([t_off, t + t_off[-1] + 1.0 / 175.0])
    log = _read(tmp_path, both, both["Time"])
    assert log.rate_hz > 100                            # the engine-off records set the log's typical rate
    said = _notes(A.analyze(_tune(), [log], Settings()), "records a second")
    assert len(said) == 1 and "logged at 15 records a second" in said[0] and "near 1800, 3600 RPM" in said[0]


def test_every_blind_speed_that_was_ridden_is_named(tmp_path):
    # Only the first three were named: at 10 records a second a swing at 4800 RPM is as invisible as at 1200.
    rear, front = synth.base_tables()
    t, cols = synth.simulate(synth.grid_plan(seconds=3.0), rear, front, {REAR: _flat(1.0), FRONT: _flat(1.0)}, rate=10.0)
    said = _notes(A.analyze(_tune(), [_read(tmp_path, cols, t)], Settings()), "records a second")
    assert len(said) == 1 and "not at all near 1200, 2400, 3600, 4800 RPM, where" in said[0]
    # more than four: the first and their spacing
    assert "not at all near 1200 RPM and every 1200 RPM above that, where" in cycle_swing_note(0.1, 1000.0, 7000.0, True)
    # a blind speed counts when the ride came within 150 RPM of it (there more than half of a swing is hidden)
    said = cycle_swing_note(1 / 15.0, 2000.0, 3460.0, True)
    assert "near 3600 RPM" in said and "1800" not in said
    assert cycle_swing_note(1 / 15.0, 2000.0, 3400.0, True) is None
    assert cycle_swing_note(1 / 50.0, 1000.0, 6500.0, True) is None        # fast enough


def test_a_log_too_slow_for_the_cycle_fold_says_that_nothing_was_measured(tmp_path):
    # Below 8 records a second the fold never has the four readings within half a second it needs, so the swing
    # is not measured at any speed; the note still said "measured less surely" and named three speeds.
    rear, front = synth.base_tables()
    t, cols = synth.simulate(synth.grid_plan(seconds=6.0), rear, front, {REAR: _flat(1.0), FRONT: _flat(1.0)}, rate=5.0)
    res = A.analyze(_tune(), [_read(tmp_path, cols, t)], Settings())
    assert np.isnan(res.cylinders[REAR].stats.cycle_amp).all()
    assert _notes(res, "swing") == _notes(res, "logged at 5 records a second: that is too slow to measure the swing of the reading")
    assert len(_notes(res, "swing")) == 1 and not _notes(res, "less surely")


def test_a_ride_without_a_known_engine_phase_says_that_nothing_was_measured(tmp_path):
    # An engine that ran without the ECU knowing which of its two revolutions it was in (the phase flag off but
    # for a moment at the start): the fold has no reading, and four real logs like it said nothing about it.
    rear, front = synth.base_tables()
    t, cols = synth.simulate(synth.grid_plan(seconds=3.0), rear, front, {REAR: _flat(1.0), FRONT: _flat(1.0)})
    cols["sync: We Know Engine Phase"] = (t < 0.2).astype(float)
    log = _read(tmp_path, cols, t, channels=synth.CHANNELS + [("sync: We Know Engine Phase", "", "u8", 1.0, 0.0)])
    res = A.analyze(_tune(), [log], Settings())
    assert np.isnan(res.cylinders[REAR].stats.cycle_amp).all()
    said = _notes(res, "swing")
    assert len(said) == 1 and "the ECU did not know the engine phase in this log" in said[0] and "could not be measured" in said[0]
