"""How single samples are weighed and read: cases a review of the evidence stage brought up."""
import numpy as np
import pytest

import synth
from ta import analyze as A
from ta import mlg, tune as tune_mod
from ta.evidence import build_trace
from ta.msq import Msq
from ta.settings import Settings
from ta.tune import FRONT, REAR


def _flat(value):
    return lambda rpm, load: np.full(np.shape(rpm), value)


def _tune(extra=""):
    rear, front = synth.base_tables()
    return tune_mod.tune_from_msq(Msq(synth.make_msq(rear, front, extra=extra)))


def _read(tmp_path, cols, t, name="log.mlg", channels=None):
    path = str(tmp_path / name)
    synth.write_mlg(path, channels or synth.CHANNELS, cols, t)
    return mlg.read_mlg(path)


@pytest.mark.parametrize("rate", [100.0, 15.0])
@pytest.mark.parametrize("share,flagged", [(0.012, False), (0.045, True)])
def test_far_lean_time_is_counted_as_it_is(tmp_path, rate, share, flagged):
    # the rear misfires now and then: for that share of the time its wideband reads off the scale.  The cell's
    # far-lean share must be that share, not several times it, at any logging rate
    def misfire(cyl, rpm, load, rng):
        return np.where((cyl == REAR) & (rng.random(rpm.size) < share), 2.3, 1.0)

    rear, front = synth.base_tables()
    t, cols = synth.simulate([(3000, 55, 90.0)], rear, front, {REAR: _flat(1.0), FRONT: _flat(1.0)},
                             contaminate=misfire, rate=rate)
    res = A.analyze(_tune(), [_read(tmp_path, cols, t)], Settings())
    r, c = synth.LOAD_BINS.index(55), synth.RPM_BINS.index(3000)
    cr = res.cylinders[REAR]
    assert cr.stats.lean_share[r, c] == pytest.approx(share, rel=0.35)
    assert (cr.reason[r, c] == "lean_out") == flagged
    # the readings that are not far lean still say what the mixture is
    assert abs(cr.measured_pct[r, c]) < 0.5
    assert res.cylinders[FRONT].stats.lean_share[r, c] == 0.0 and res.cylinders[FRONT].status[r, c] == A.TRUSTED


def test_a_change_of_logging_rate_does_not_change_the_weights(tmp_path):
    # TunerStudio polls faster once the engine is off: 25 s of fast records after a ride logged at 15 a second
    rear, front = synth.base_tables()
    t, cols = synth.simulate(synth.grid_plan(seconds=3.0), rear, front, {REAR: _flat(1.05), FRONT: _flat(1.0)}, rate=15.0)
    ride = _read(tmp_path, cols, t, name="ride.mlg")
    t_tail = t[-1] + np.arange(1, 5001) / 200.0
    both = {}
    for name, v in cols.items():
        tail = np.full(t_tail.size, 0.0 if name == "RPM" else v[-1])
        both[name] = np.concatenate([v, tail])
    both["Time"] = np.concatenate([t, t_tail])
    both["outputRequestPeriod"] = np.concatenate([cols["outputRequestPeriod"], np.full(t_tail.size, 5000.0)])
    with_tail = _read(tmp_path, both, both["Time"], name="tail.mlg")
    assert with_tail.rate_hz > 100                                  # the tail sets the log's typical rate
    a = A.analyze(_tune(), [ride], Settings()).cylinders[REAR]
    b = A.analyze(_tune(), [with_tail], Settings()).cylinders[REAR]
    assert np.abs(a.stats.seconds - b.stats.seconds).max() < 0.05
    assert np.array_equal(a.status, b.status) and np.abs(a.new - b.new).max() < 0.06


@pytest.mark.parametrize("rate", [100.0, 15.0])
def test_noise_reads_the_same_at_any_logging_rate(tmp_path, rate):
    # 3 % of sensor noise is 3 % of ripple whether the log has 100 records a second or 15
    rear, front = synth.base_tables()
    t, cols = synth.simulate(synth.grid_plan(seconds=8.0), rear, front, {REAR: _flat(1.0), FRONT: _flat(1.0)},
                             rate=rate, noise=0.03)
    res = A.analyze(_tune(), [_read(tmp_path, cols, t)], Settings())
    ripple = res.cylinders[REAR].stats.ripple
    assert np.nanmedian(ripple) * 100 == pytest.approx(3.0, rel=0.12)


def test_a_slow_log_names_the_speeds_where_the_swing_cannot_be_seen(tmp_path):
    # at 15 records a second the logger meets the same crank angle every time near 1800 and 3600 RPM
    rear, front = synth.base_tables()
    for rate, expected in ((15.0, True), (100.0, False)):
        t, cols = synth.simulate(synth.grid_plan(seconds=3.0), rear, front, {REAR: _flat(1.0), FRONT: _flat(1.0)}, rate=rate)
        res = A.analyze(_tune(), [_read(tmp_path, cols, t, name=f"r{rate:.0f}.mlg")], Settings())
        said = [n for n in res.notes if "records a second" in n]
        assert bool(said) == expected
        if expected:
            assert "1800" in said[0] and "3600" in said[0] and "5400" not in said[0]     # the ride never went that fast


def test_ve_blend_tables_are_not_a_table_error(tmp_path):
    # above 3250 RPM a blend table adds 8 % to the VE; the engine needs exactly that and reads on target
    rear, front = synth.base_tables()
    t, cols = synth.simulate(synth.grid_plan(seconds=3.0), rear, front, {REAR: _flat(1.0), FRONT: _flat(1.0)})
    blend = np.where(cols["RPM"] > 3250, 8.0, 0.0)
    cols["veBlendOutput 1"] = blend
    for name in ("Fuel: Rear VE", "ve2value"):
        cols[name] = cols[name] * (1.0 + blend / 100.0)
    channels = synth.CHANNELS + [("veBlendOutput 1", "%", "i16", 0.01, 0.0)]
    res = A.analyze(_tune(), [_read(tmp_path, cols, t, channels=channels)], Settings())
    for cyl in (REAR, FRONT):
        cr = res.cylinders[cyl]
        assert np.nanmax(np.abs(cr.measured_pct)) < 0.6 and np.abs(cr.change_pct).max() < 0.5
    assert any("VE blend" in n for n in res.notes)
    assert not any("different table" in n for n in res.notes)
    assert min(res.traces[0].tune_match.values()) > 0.9


def test_trims_follow_the_bank_the_tune_puts_a_cylinder_on(tmp_path):
    # both cylinders on bank 1: one closed loop trims both.  Both tables are 5 % rich, the loop sits at -5 %
    # and both sensors read on target; the log's bank 2 channel shows nothing because bank 2 fuels nothing
    extra = ('<constant digits="0" name="cylinderBankSelect1">1.0</constant>\r\n'
             '<constant digits="0" name="cylinderBankSelect2">1.0</constant>\r\n')
    tn = _tune(extra)
    assert tn.facts["bank"] == {REAR: 1, FRONT: 1}
    rear, front = synth.base_tables()
    t, cols = synth.simulate(synth.grid_plan(seconds=3.0), rear, front, {REAR: _flat(0.95), FRONT: _flat(0.95)}, stft=(-5.0, -5.0))
    cols["STFT: Bank 2"] = np.zeros(t.size)
    res = A.analyze(tn, [_read(tmp_path, cols, t)], Settings())
    assert np.nanmedian(res.cylinders[REAR].measured_pct) == pytest.approx(-5.0, abs=0.4)
    assert np.nanmedian(res.cylinders[FRONT].measured_pct) == pytest.approx(-5.0, abs=0.4)
    assert any("bank 1" in n for n in res.notes)
    # the usual tune (each cylinder on its own bank) reads the front from bank 2 and says nothing
    usual = A.analyze(_tune(), [_read(tmp_path, cols, t, name="usual.mlg")], Settings())
    assert abs(np.nanmedian(usual.cylinders[FRONT].measured_pct)) < 0.4
    assert not any("bank" in n for n in usual.notes)


def test_the_throttle_step_setting_does_what_it_says(tmp_path):
    # the load rises 11 kPa in half a second and stays; how long after that the data counts again depends on
    # whether 11 kPa is a throttle step, which is what the setting decides
    rear, front = synth.base_tables()
    t, cols = synth.simulate([(3000, 40, 5.0), (3000, 51, 5.0)], rear, front, {REAR: _flat(1.0), FRONT: _flat(1.0)}, rate=100.0)
    log = _read(tmp_path, cols, t)
    tn = _tune()
    settled = float(t[np.flatnonzero(cols["veTableYAxis"] >= 50.99)[0]])

    def first_used(step_load):
        # the throttle-movement rule is switched off here: it would hide what the load rule does
        tr = build_trace(log, tn, Settings(step_load=step_load, steady_tps=0.0))
        return float(t[np.flatnonzero(tr.usable(REAR) & (t > settled))[0]] - settled)

    small, usual, large = first_used(5.0), first_used(10.0), first_used(20.0)
    assert small > usual + 0.15 and usual > large + 0.1
