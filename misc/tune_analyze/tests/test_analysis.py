"""The analysis against synthetic engines whose real VE is known."""
import numpy as np
import pytest

import synth
from ta import analyze as A
from ta import mlg, surface, tune as tune_mod
from ta.cells import weighted_quantile
from ta.evidence import build_trace
from ta.msq import Msq
from ta.settings import Settings
from ta.tune import FRONT, REAR


def _session(tmp_path, error, plan=None, name="log.mlg", tables=None, **kw):
    rear, front = tables if tables is not None else synth.base_tables()
    tn = tune_mod.tune_from_msq(Msq(synth.make_msq(rear, front)), str(tmp_path / "tune.msq"))
    t, cols = synth.simulate(plan or synth.grid_plan(), rear, front, error, **kw)
    path = str(tmp_path / name)
    synth.write_mlg(path, synth.CHANNELS, cols, t)
    return tn, mlg.read_mlg(path)


def _flat(value):
    return lambda rpm, load: np.full(np.shape(rpm), value)


def test_recovers_a_known_error(tmp_path):
    # rear table 8 % low everywhere (engine reads lean), front 5 % high
    tn, log = _session(tmp_path, {REAR: _flat(1.08), FRONT: _flat(0.95)})
    res = A.analyze(tn, [log], Settings())
    rear, front = res.cylinders[REAR], res.cylinders[FRONT]
    assert (rear.status == A.TRUSTED).mean() > 0.9
    assert np.nanmedian(rear.measured_pct) == pytest.approx(8.0, abs=0.4)
    assert np.nanmedian(front.measured_pct) == pytest.approx(-5.0, abs=0.4)
    # most of the correction is applied after one pass, none of it overshoots
    ch = rear.change_pct[rear.status == A.TRUSTED]
    assert ch.min() > 5.0 and ch.max() < 8.6


def test_closed_loop_trim_is_part_of_the_error(tmp_path):
    # the ECU was already adding 5 % fuel on the rear: reading on target still means the table is 5 % low
    tn, log = _session(tmp_path, {REAR: _flat(1.05), FRONT: _flat(1.0)}, stft=(5.0, 0.0))
    res = A.analyze(tn, [log], Settings())
    assert np.nanmedian(res.cylinders[REAR].measured_pct) == pytest.approx(5.0, abs=0.4)
    assert abs(np.nanmedian(res.cylinders[FRONT].measured_pct)) < 0.4


@pytest.mark.parametrize("kind,scale,transform,stored", [
    ("f32", 100.0, -1.0, lambda pct: pct),              # TunerStudio: the multiplier, shown as percent around zero
    ("f32", 1.0, 0.0, lambda pct: 1 + pct / 100),       # SD-card log: the bare multiplier
    ("f32", 100.0, 0.0, lambda pct: 100 + pct),         # rusEFI console log: percent around 100
    ("i16", 0.01, 0.0, lambda pct: pct),                # older firmware: percent around zero as an integer
])
def test_trim_is_read_right_however_the_log_stores_it(tmp_path, kind, scale, transform, stored):
    rear, front = synth.base_tables()
    tn = tune_mod.tune_from_msq(Msq(synth.make_msq(rear, front)))
    t, cols = synth.simulate(synth.grid_plan(seconds=3.0), rear, front, {REAR: _flat(1.05), FRONT: _flat(0.97)}, stft=(5.0, -3.0))
    channels = []
    for ch in synth.CHANNELS:
        if ch[0].startswith(("STFT: Bank", "LTFT: Bank")):
            pct = cols[ch[0]]
            cols[ch[0]] = stored(pct)
            ch = (ch[0], ch[1], kind, scale, transform)
        channels.append(ch)
    path = str(tmp_path / "trim.mlg")
    synth.write_mlg(path, channels, cols, t)
    res = A.analyze(tn, [mlg.read_mlg(path)], Settings())
    # the ECU added 5 % on the rear and took 3 % off the front, and both wideband readings came out on target
    assert np.nanmedian(res.cylinders[REAR].measured_pct) == pytest.approx(5.0, abs=0.4)
    assert np.nanmedian(res.cylinders[FRONT].measured_pct) == pytest.approx(-3.0, abs=0.4)


def test_injected_fuel_reveals_a_trim_the_log_does_not_record(tmp_path):
    # long-term trim adds 4 % on the rear but the log has no channel for it (as on SD-card logs)
    rear, front = synth.base_tables()
    tn = tune_mod.tune_from_msq(Msq(synth.make_msq(rear, front)))
    t, cols = synth.simulate(synth.grid_plan(seconds=3.0), rear, front, {REAR: _flat(1.04), FRONT: _flat(1.0)})
    cols["Rear Lambda"] = cols["Rear Lambda"] / 1.04             # the hidden 4 % of fuel puts the reading on target
    cols["Fuel: running"] = np.full(t.size, 10.0)                # mg
    cols["injectionMass 1"] = np.full(t.size, 0.010 * 1.04)      # g
    cols["injectionMass 2"] = 0.010 * cols["ve2value"] / cols["Fuel: Rear VE"]
    channels = [c for c in synth.CHANNELS if not c[0].startswith("LTFT")] + [
        ("Fuel: running", "mg", "f32", 1.0, 0.0), ("injectionMass 1", "g", "f32", 1.0, 0.0), ("injectionMass 2", "g", "f32", 1.0, 0.0)]
    path = str(tmp_path / "hidden.mlg")
    synth.write_mlg(path, channels, cols, t)
    res = A.analyze(tn, [mlg.read_mlg(path)], Settings())
    assert np.nanmedian(res.cylinders[REAR].measured_pct) == pytest.approx(4.0, abs=0.4)
    assert abs(np.nanmedian(res.cylinders[FRONT].measured_pct)) < 0.4
    assert any("injected fuel" in n for n in res.notes)


def test_delay_puts_the_reading_in_the_right_cell(tmp_path):
    # the error exists only above 3250 rpm; a sweep through it must not smear it into the cells below
    def step(rpm, load):
        return np.where(rpm > 3250, 1.12, 1.0)

    plan = [(1500, 55, 1.0)] + [(r, 55, 0.6) for r in range(1600, 5000, 100)]
    tn, log = _session(tmp_path, {REAR: step, FRONT: _flat(1.0)}, plan=plan, rate=100.0)
    s = Settings(min_seconds=0.3, steady_rpm=400, steady_rpm_pct=20)
    res = A.analyze(tn, [log], s)
    m = res.cylinders[REAR].measured_pct[synth.LOAD_BINS.index(55)]
    assert abs(m[synth.RPM_BINS.index(2500)]) < 1.0
    assert m[synth.RPM_BINS.index(4000)] == pytest.approx(12.0, abs=1.0)
    # without the delay model the boundary cell is contaminated by the neighbouring regime
    wrong = A.analyze(tn, [log], Settings(min_seconds=0.3, steady_rpm=400, steady_rpm_pct=20, delay_cycles=0.0, delay_lag_s=0.0))
    w = wrong.cylinders[REAR].measured_pct[synth.LOAD_BINS.index(55)]
    assert abs(w[synth.RPM_BINS.index(3500)] - 12.0) > abs(m[synth.RPM_BINS.index(3500)] - 12.0) - 0.5


def test_gates(tmp_path):
    rear, front = synth.base_tables()
    tn = tune_mod.tune_from_msq(Msq(synth.make_msq(rear, front)))
    t, cols = synth.simulate([(3000, 55, 30.0)], rear, front, {REAR: _flat(1.0), FRONT: _flat(1.0)}, warm_up_s=6.0)
    cols["Fuel: Cut Code"][(t > 12) & (t < 13)] = 3
    cols["Fuel: TPS AE Active"][(t > 20) & (t < 20.2)] = 1
    cols["Fuel: CLT correction"][t > 26] = 1.10
    path = str(tmp_path / "gates.mlg")
    synth.write_mlg(path, synth.CHANNELS, cols, t)
    s = Settings()
    tr = build_trace(mlg.read_mlg(path), tn, s)
    used = tr.usable(REAR)
    assert not used[t < 6.0].any()                                   # wideband warming up
    assert not used[(t > 6.0) & (t < 6.0 + s.wideband_settle_s - 0.2)].any()
    assert not used[(t > 12) & (t < 13 + s.cut_recovery_s - 0.1)].any()   # fuel cut and its recovery
    assert not used[(t > 20) & (t < 20.2 + s.accel_recovery_s - 0.05)].any()
    assert not used[t > 26.2].any()                                  # warm-up enrichment
    assert used[(t > 15) & (t < 19)].all()
    secs = tr.gate_seconds(REAR)
    assert secs["used"] > 10 and secs["cut"] > 2 and secs["wideband"] > 6 and secs["cold"] > 3


def test_noisy_cells_are_flagged_and_fill_stays_inside_readings(tmp_path):
    # air reaches the rear sensor at light load: reads lean in bursts
    def air(cyl, rpm, load, rng):
        hit = (cyl == REAR) & (load < 35) & (rng.random(rpm.size) < 0.45)
        return np.where(hit, 1.0 + rng.uniform(0.05, 0.30, rpm.size), 1.0)

    tn, log = _session(tmp_path, {REAR: _flat(1.0), FRONT: _flat(1.0)}, contaminate=air, rate=100.0)
    res = A.analyze(tn, [log], Settings(cross_check=False))
    rear = res.cylinders[REAR]
    light = np.asarray(synth.LOAD_BINS)[:, None] * np.ones((1, len(synth.RPM_BINS))) < 35
    assert (rear.status[light] == A.NOISY).mean() > 0.8
    assert (rear.status[~light & (np.asarray(synth.LOAD_BINS)[:, None] * np.ones((1, len(synth.RPM_BINS))) > 45)] == A.TRUSTED).mean() > 0.9
    # a plain average would add 7 % fuel there (0.45 x 17.5 %); the recommendation must not
    assert rear.change_pct[light].max() < 1.5
    assert abs(rear.change_pct[light].mean()) < 0.6
    # and never leaves the bracket its own readings span
    flagged = rear.status == A.NOISY
    assert (rear.new[flagged] <= rear.fill_upper[flagged] + 0.06).all()
    assert (rear.new[flagged] >= rear.fill_lower[flagged] - 0.06).all()
    assert res.cylinders[FRONT].counts()[A.NOISY] == 0


def test_far_lean_time_flags_a_cell(tmp_path):
    # misfire: a quarter of the time the sensor sees unburned charge and reads off the scale
    def misfire(cyl, rpm, load, rng):
        hit = (cyl == REAR) & (load < 25) & (rng.random(rpm.size) < 0.25)
        return np.where(hit, 2.2, 1.0)

    tn, log = _session(tmp_path, {REAR: _flat(0.90), FRONT: _flat(1.0)}, contaminate=misfire, rate=100.0,
                       plan=synth.grid_plan(seconds=6.0))
    res = A.analyze(tn, [log], Settings(cross_check=False))
    rear = res.cylinders[REAR]
    row = synth.LOAD_BINS.index(20)
    assert (rear.reason[row] == "lean_out").mean() > 0.7
    assert (rear.stats.lean_share[row] > 0.08).all()
    # the cell is really 10 % rich; the answer must never be more fuel
    assert rear.change_pct[row].max() <= 0.05


@pytest.mark.parametrize("rate", [100.0, 15.0])
def test_reading_that_swings_with_the_cycle_is_not_believed(tmp_path, rate):
    # reversion at light load: the rear reading swings +/-6 % once per engine cycle, the front +/-3 %; the mean
    # of the swing is on target, so neither the median nor a lean-tail test has anything to catch
    def swing(cyl, rpm, load):
        return np.where(load < 35, 0.06 if cyl == REAR else 0.03, 0.0)

    tn, log = _session(tmp_path, {REAR: _flat(1.0), FRONT: _flat(1.0)}, swing=swing, rate=rate,
                       plan=synth.grid_plan(seconds=6.0))
    res = A.analyze(tn, [log], Settings(cross_check=False))
    load = np.asarray(synth.LOAD_BINS)[:, None] * np.ones((1, len(synth.RPM_BINS)))
    light, heavy = load < 35, load > 45
    for cyl, amp in ((REAR, 6.0), (FRONT, 3.0)):
        cr = res.cylinders[cyl]
        assert (cr.reason[light] == "cycle_swing").mean() > 0.85
        assert np.nanmedian(cr.stats.cycle_amp[light]) * 100 == pytest.approx(amp, abs=1.0)
        # under power the reading is flat through the cycle and nothing is flagged
        assert np.nanmax(cr.stats.cycle_amp[heavy]) * 100 < 1.0
        assert (cr.status[heavy] == A.TRUSTED).mean() > 0.9
        # a flagged cell is never moved further than its own readings ask for
        flagged = cr.reason == "cycle_swing"
        assert (cr.new[flagged] <= cr.fill_upper[flagged] + 0.06).all()
        assert (cr.new[flagged] >= cr.fill_lower[flagged] - 0.06).all()


def test_no_fuel_is_added_to_a_cell_that_reads_lean_by_contamination(tmp_path):
    # the whole rear table is 6 % low, so trusted cells gain fuel; at light load the reading also swings with the
    # cycle, and there the neighbours' gain must not be handed on
    def swing(cyl, rpm, load):
        return np.where((cyl == REAR) & (load < 35), 0.06, 0.0)

    tn, log = _session(tmp_path, {REAR: _flat(1.06), FRONT: _flat(1.0)}, swing=swing, rate=100.0,
                       plan=synth.grid_plan(seconds=6.0))
    res = A.analyze(tn, [log], Settings(cross_check=False))
    cr = res.cylinders[REAR]
    flagged = cr.reason == "cycle_swing"
    assert flagged.sum() >= 12
    assert (cr.new[flagged] <= cr.old[flagged] + 0.06).all()
    trusted = cr.status == A.TRUSTED
    assert np.median(cr.change_pct[trusted]) > 4.0
    # a tuner who knows better can still take the readings or the neighbours' value for a cell
    r, c = map(int, np.argwhere(flagged)[0])
    forced = A.redecide(res, overrides={(REAR, r, c): (A.FILL, 1.0)}).cylinders[REAR]
    assert forced.new[r, c] > cr.old[r, c] + 1.0


def test_log_without_engine_phase_still_analyses(tmp_path):
    rear, front = synth.base_tables()
    tn = tune_mod.tune_from_msq(Msq(synth.make_msq(rear, front)))
    t, cols = synth.simulate(synth.grid_plan(), rear, front, {REAR: _flat(1.05), FRONT: _flat(1.0)})
    channels = [c for c in synth.CHANNELS if c[0] not in ("Sync: TDC Engine Phase", synth.GRIP) + synth.ECU_FLAGS]
    path = str(tmp_path / "nophase.mlg")
    synth.write_mlg(path, channels, cols, t)
    res = A.analyze(tn, [mlg.read_mlg(path)], Settings())
    rear_res = res.cylinders[REAR]
    assert np.isnan(rear_res.stats.cycle_amp).all() and np.isnan(rear_res.stats.coast_share).all()
    assert (rear_res.status == A.TRUSTED).mean() > 0.9
    assert any("engine-phase" in n for n in res.notes)


def test_coasting_can_be_left_out(tmp_path):
    rear, front = synth.base_tables()
    tn = tune_mod.tune_from_msq(Msq(synth.make_msq(rear, front)))
    t, cols = synth.simulate(synth.grid_plan(), rear, front, {REAR: _flat(1.05), FRONT: _flat(1.0)})
    cols["Idle: coasting"] = (cols["veTableYAxis"] < 25).astype(float)
    path = str(tmp_path / "coast.mlg")
    synth.write_mlg(path, synth.CHANNELS, cols, t)
    log = mlg.read_mlg(path)
    row = synth.LOAD_BINS.index(20)
    kept = A.analyze(tn, [log], Settings()).cylinders[REAR]
    assert (kept.status[row] == A.TRUSTED).mean() > 0.8 and np.nanmin(kept.stats.coast_share[row]) > 0.9
    dropped = A.analyze(tn, [log], Settings(skip_overrun=True)).cylinders[REAR]
    assert (dropped.status[row] == A.UNVISITED).all()
    assert (dropped.status[synth.LOAD_BINS.index(55)] == A.TRUSTED).mean() > 0.9


def _diluted_rear(tmp_path, flags="ecu", baked=1.25):
    """Steady dilution of the rear sensor with the throttle closed: it reads 25 % lean, quietly, so noise cannot
    catch it.  A previous auto-tune has already answered it with fuel (``baked``), which is how the table looks
    in the field.  ``flags``: "ecu" = the ECU's idling / coasting flags are in the log, "noise" = they are there
    but toggle at random as in SD-card logs, "grip" = only the grip position, "none" = neither."""
    rear, front = synth.base_tables()
    light = np.asarray(synth.LOAD_BINS) < 35
    rear_tuned = rear.copy()
    rear_tuned[light] *= baked

    def table_error(rpm, load):
        return np.where(load < 35, 1 / baked, 1.0)                    # the engine really needs the original table

    def air(cyl, rpm, load, rng):
        return np.where((cyl == REAR) & (load < 35), 1.25, 1.0)

    tables = (np.round(rear_tuned, 1), front)
    tn = tune_mod.tune_from_msq(Msq(synth.make_msq(*tables)), str(tmp_path / "tune.msq"))
    t, cols = synth.simulate(synth.grid_plan(), *tables, {REAR: table_error, FRONT: _flat(1.0)}, contaminate=air,
                             coast=lambda rpm, load: load < 35)
    drop = {"ecu": (), "noise": (), "grip": synth.ECU_FLAGS, "none": synth.ECU_FLAGS + (synth.GRIP,)}[flags]
    if flags == "noise":
        rng = np.random.default_rng(5)
        for name in synth.ECU_FLAGS:
            cols[name] = rng.integers(0, 2, t.size).astype(float)
    channels = [c for c in synth.CHANNELS if c[0] not in drop]
    path = str(tmp_path / "diluted.mlg")
    synth.write_mlg(path, channels, cols, t)
    return tn, mlg.read_mlg(path), rear, rear_tuned, light


def test_cross_check_blames_the_cylinder_that_claims_more_air(tmp_path):
    tn, log, rear, rear_tuned, light = _diluted_rear(tmp_path)
    s = Settings()
    res = A.analyze(tn, [log], s)
    r = res.cylinders[REAR]
    assert abs(np.nanmedian(r.measured_pct[light])) < 1.0             # the readings look perfect...
    assert (r.status[light] == A.DISAGREE).mean() > 0.9               # ...but the two cylinders cannot both be right
    assert np.nanmedian(r.split_pct[light]) == pytest.approx(25.0, abs=3.0)
    assert (res.cylinders[FRONT].status == A.DISAGREE).sum() == 0
    assert np.abs(r.change_pct[light]).max() < 0.05                   # held by default
    # mirroring the front recovers the table the engine needs
    mirrored = A.redecide(res, s=Settings(disagree_mirror=True))
    assert np.allclose(mirrored.cylinders[REAR].new[light], rear[light], rtol=0.03)
    # and a single cell can be mirrored by hand
    one = A.redecide(res, overrides={(REAR, 0, 2): (A.MIRROR, 1.0)})
    assert one.cylinders[REAR].new[0, 2] == pytest.approx(rear[0, 2], rel=0.03)
    assert one.cylinders[REAR].new[0, 3] == pytest.approx(rear_tuned[0, 3], abs=0.06)


@pytest.mark.parametrize("flags", ["noise", "grip"])
def test_cross_check_reads_a_closed_throttle_from_the_grip(tmp_path, flags):
    # logs from the ECU's SD card carry idling / coasting flags that toggle at random; the grip position against
    # the tune's idle threshold says the same thing as good flags would
    tn, log, _rear, _tuned, light = _diluted_rear(tmp_path, flags=flags)
    res = A.analyze(tn, [log], Settings())
    r = res.cylinders[REAR]
    assert np.nanmin(r.stats.coast_share[light] + r.stats.idle_share[light]) > 0.9
    assert np.nanmax((r.stats.coast_share + r.stats.idle_share)[~light]) < 0.1
    assert (r.status[light] == A.DISAGREE).mean() > 0.9
    assert (r.status[~light] == A.DISAGREE).sum() == 0
    assert any("not usable" in n for n in res.notes) == (flags == "noise")


def test_a_suspect_cell_that_reads_rich_still_loses_fuel(tmp_path):
    # an earlier auto-tune put 40 % into the rear table where the diluted sensor only reads 25 % lean: the
    # rear now reads 11 % rich there.  It is still the suspect, but a fooled sensor errs lean, so the mixture is
    # at least that rich and the fuel its own readings object to comes out
    tn, log, _rear, _tuned, light = _diluted_rear(tmp_path, baked=1.40)
    res = A.analyze(tn, [log], Settings())
    r = res.cylinders[REAR]
    assert (r.status[light] == A.DISAGREE).mean() > 0.9
    flagged = (r.status == A.DISAGREE) & light[:, None]
    assert np.nanmedian(r.measured_pct[flagged]) == pytest.approx(-10.7, abs=1.0)
    assert -11.0 < np.median(r.change_pct[flagged]) < -7.0
    assert (r.new[flagged] <= r.old[flagged]).all()
    from ta.explain import cell_explanation
    row, col = map(int, np.argwhere(flagged)[0])
    assert "taken out" in " ".join(cell_explanation(r, row, col, res.settings, res.cylinders[FRONT]))
    # keeping the tune's value is still one click away
    kept = A.redecide(res, overrides={(REAR, row, col): (A.KEEP, 1.0)}).cylinders[REAR]
    assert kept.new[row, col] == pytest.approx(r.old[row, col])


def test_cross_check_without_the_ecu_flags_looks_where_little_exhaust_flows(tmp_path):
    # an older log has neither the idling / coasting channels nor a grip position: the low end of speed x load
    # stands in for them
    tn, log, _rear, _tuned, light = _diluted_rear(tmp_path, flags="none")
    res = A.analyze(tn, [log], Settings())
    r = res.cylinders[REAR]
    assert np.isnan(r.stats.coast_share).all()
    assert (r.status[light] == A.DISAGREE).mean() > 0.6
    assert (r.status[~light] == A.DISAGREE).sum() == 0
    assert (res.cylinders[FRONT].status == A.DISAGREE).sum() == 0


def test_cross_check_leaves_tables_that_differ_under_power_alone(tmp_path):
    # the two cylinders of a V-twin breathe differently where the pipes work: here the rear needs 20 % more than
    # the front from 3000 rpm up at 55 kPa and above, the tables already say so, and both sensors read on target
    rear, front = synth.base_tables()
    load = np.asarray(synth.LOAD_BINS, float)[:, None] * np.ones((1, len(synth.RPM_BINS)))
    rpm = np.asarray(synth.RPM_BINS, float)[None, :] * np.ones((len(synth.LOAD_BINS), 1))
    power = (load >= 55) & (rpm >= 3000)
    rear_real = np.round(np.where(power, rear * 1.20, rear), 1)
    tn, log = _session(tmp_path, {REAR: _flat(1.0), FRONT: _flat(1.0)}, tables=(rear_real, front),
                       coast=lambda rpm, load: load < 35)
    res = A.analyze(tn, [log], Settings())
    for cyl in (REAR, FRONT):
        cr = res.cylinders[cyl]
        assert (cr.status == A.DISAGREE).sum() == 0
        assert (cr.status[power] == A.TRUSTED).mean() > 0.9
        assert np.abs(cr.change_pct[power]).max() < 1.0
    # the gap is still shown for the tuner to look at
    assert np.nanmedian(res.cylinders[REAR].split_pct[power]) > 10.0


def test_overrides_and_scale(tmp_path):
    tn, log = _session(tmp_path, {REAR: _flat(1.10), FRONT: _flat(1.0)})
    res = A.analyze(tn, [log], Settings())
    r, c = 3, 4
    full = res.cylinders[REAR]
    kept = A.redecide(res, overrides={(REAR, r, c): (A.KEEP, 1.0)}).cylinders[REAR]
    assert kept.new[r, c] == pytest.approx(full.old[r, c])
    forced = A.redecide(res, overrides={(REAR, r, c): (A.USE_MEASURED, 1.0)}).cylinders[REAR]
    assert forced.new[r, c] == pytest.approx(full.old[r, c] * (1 + full.measured_pct[r, c] / 100), abs=0.06)
    half = A.redecide(res, overrides={(REAR, r, c): (A.AUTO, 0.5)}).cylinders[REAR]
    assert half.new[r, c] == pytest.approx((full.old[r, c] + full.new[r, c]) / 2, abs=0.06)
    filled = A.redecide(res, overrides={(REAR, r, c): (A.FILL, 1.0)}).cylinders[REAR]
    # the neighbours all moved about 9 %, so a fill lands near them
    assert filled.new[r, c] == pytest.approx(full.new[r, c], rel=0.03)


def test_replay_prefix_only_knows_the_past(tmp_path):
    tn, log = _session(tmp_path, {REAR: _flat(1.06), FRONT: _flat(1.0)})
    s = Settings()
    traces = [build_trace(log, tn, s)]
    half = A.analyze_traces(tn, traces, s, until=(0, float(log.time[-1]) / 2))
    full = A.analyze_traces(tn, traces, s)
    assert 0 < (half.cylinders[REAR].status != A.UNVISITED).sum() < (full.cylinders[REAR].status != A.UNVISITED).sum()
    assert half.cylinders[REAR].samples_seconds < full.cylinders[REAR].samples_seconds


def test_log_rate_does_not_change_the_answer(tmp_path):
    slow_tune, slow = _session(tmp_path, {REAR: _flat(1.07), FRONT: _flat(1.0)}, rate=15.0, name="slow.mlg")
    _fast_tune, fast = _session(tmp_path, {REAR: _flat(1.07), FRONT: _flat(1.0)}, rate=100.0, name="fast.mlg")
    a = A.analyze(slow_tune, [slow], Settings()).cylinders[REAR]
    b = A.analyze(slow_tune, [fast], Settings()).cylinders[REAR]
    both = (a.status == A.TRUSTED) & (b.status == A.TRUSTED)
    assert both.mean() > 0.9
    assert np.abs(a.stats.seconds[both] - b.stats.seconds[both]).max() < 0.8
    assert np.abs(a.change_pct[both] - b.change_pct[both]).max() < 1.0


def test_table_written_during_the_log_is_handled(tmp_path):
    # live tuning: halfway through, the ECU's table is raised 10 %.  Referred to the loaded tune the engine
    # still needs the same table, so the answer must not depend on what the ECU held at each moment.
    rear, front = synth.base_tables()
    tn = tune_mod.tune_from_msq(Msq(synth.make_msq(rear, front)))
    plan = synth.grid_plan(seconds=3.0) * 2
    t, cols = synth.simulate(plan, rear, front, {REAR: _flat(1.10), FRONT: _flat(1.0)})
    late = t > t[-1] / 2
    cols["Fuel: Rear VE"] = np.where(late, cols["Fuel: Rear VE"] * 1.10, cols["Fuel: Rear VE"])
    cols["Rear Lambda"] = np.where(late, cols["Rear Lambda"] / 1.10, cols["Rear Lambda"])     # more fuel, richer reading
    path = str(tmp_path / "live.mlg")
    synth.write_mlg(path, synth.CHANNELS, cols, t)
    res = A.analyze(tn, [mlg.read_mlg(path)], Settings())
    assert np.nanmedian(res.cylinders[REAR].measured_pct) == pytest.approx(10.0, abs=0.8)
    assert any("different table" in n for n in res.notes)


def test_fill_follows_a_plane_and_spread_fades():
    rpm, load = np.asarray(synth.RPM_BINS, float), np.asarray(synth.LOAD_BINS, float)
    plane = np.exp(4.0 + 0.0001 * rpm[None, :] + 0.004 * load[:, None])
    holes = np.zeros(plane.shape, dtype=bool)
    holes[2:4, 3:5] = True
    spoiled = np.where(holes, plane * 1.4, plane)
    out = surface.fill_cells(spoiled, holes, np.ones(plane.shape), rpm, load, tension=0.0)
    assert np.allclose(out[holes], plane[holes], rtol=0.01)
    assert np.array_equal(out[~holes], spoiled[~holes])

    corr = np.zeros(plane.shape)
    known = np.zeros(plane.shape)
    corr[3, 4], known[3, 4] = 0.10, 1.0
    field = surface.spread_corrections(corr, known, rpm, load, reach=1.0)
    assert field[3, 4] == pytest.approx(0.10)
    assert 0.0 < field[3, 5] < 0.10 and field[3, 7] < field[3, 5]
    assert np.array_equal(surface.spread_corrections(corr, known, rpm, load, reach=0.0), corr)


def test_weighted_quantile():
    v = np.array([1.0, 2.0, 3.0, 4.0])
    assert weighted_quantile(v, np.ones(4), 0.5)[0] == pytest.approx(2.5)
    assert weighted_quantile(v, np.array([1, 1, 1, 100.0]), 0.5)[0] > 3.5
    assert np.isnan(weighted_quantile(np.zeros(0), np.zeros(0), 0.5)[0])
