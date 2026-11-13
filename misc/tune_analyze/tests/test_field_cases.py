"""Cases that real Impact ECU files brought up: SD-card logs, torn records, copies, odd tunes, limits."""
import shutil

import numpy as np
import pytest

import synth
from ta import analyze as A
from ta import mlg, tune as tune_mod
from ta.evidence import build_trace
from ta.explain import cell_explanation, summary_lines, usable_seconds, usable_text
from ta.msq import Msq, MsqError
from ta.settings import Settings
from ta.tune import FRONT, REAR


def _flat(value):
    return lambda rpm, load: np.full(np.shape(rpm), value)


def _tune(rear=None, front=None, extra=""):
    base_rear, base_front = synth.base_tables()
    rear = base_rear if rear is None else rear
    front = base_front if front is None else front
    return tune_mod.tune_from_msq(Msq(synth.make_msq(rear, front, extra=extra)))


def _log(tmp_path, cols, t, name="log.mlg", channels=None, **kw):
    path = str(tmp_path / name)
    synth.write_mlg(path, channels or synth.CHANNELS, cols, t, **kw)
    return path


# ---- logs from the ECU's SD card ---------------------------------------------------------------------------------------
def test_sd_card_log_runs_on_the_ecu_clock(tmp_path):
    # the ECU writes 25 records a second to its card while a laptop polls it over USB 15 times a second:
    # "outputRequestPeriod" then describes the laptop, and the ECU's own Time channel is the clock of the records
    rear, front = synth.base_tables()
    t, cols = synth.simulate(synth.grid_plan(seconds=3.0), rear, front, {REAR: _flat(1.05), FRONT: _flat(1.0)}, rate=25.0)
    cols["Time"] = 250.0 + t
    cols["outputRequestPeriod"] = np.full(t.size, 66000.0)
    log = mlg.read_mlg(_log(tmp_path, cols, t, onboard=True))
    assert log.variant == "onboard"
    assert log.rate_hz == pytest.approx(25.0, abs=0.5)
    assert log.duration == pytest.approx(t[-1], rel=0.01)
    res = A.analyze(_tune(), [log], Settings())
    assert np.nanmedian(res.cylinders[REAR].measured_pct) == pytest.approx(5.0, abs=0.5)
    # the same ride logged by TunerStudio credits the same seconds to every cell
    cols["outputRequestPeriod"] = np.full(t.size, 40000.0)
    ts_log = mlg.read_mlg(_log(tmp_path, cols, t, name="ts.mlg"))
    ref = A.analyze(_tune(), [ts_log], Settings())
    assert np.abs(res.cylinders[REAR].stats.seconds - ref.cylinders[REAR].stats.seconds).max() < 0.15


def test_sd_card_log_with_a_pause_in_the_ecu_clock(tmp_path):
    t = np.arange(0, 8.0, 0.04)
    cols = {name: np.zeros(t.size) for name, *_ in synth.CHANNELS}
    cols["RPM"] = np.full(t.size, 2000.0)
    clock = 100.0 + t
    clock[100:] += 30.0                               # the logger stood still for half a minute
    cols["Time"] = clock
    log = mlg.read_mlg(_log(tmp_path, cols, t, onboard=True))
    assert log.segments == [(0, 100), (100, t.size)]
    assert log.duration == pytest.approx(t[-1] - 0.04, abs=0.1)


@pytest.mark.parametrize("tail", ["blank", "older"])
def test_sd_card_file_ends_where_the_recording_ends(tmp_path, tail):
    # the card file is pre-allocated: after the last record it holds zeros, or what an older recording left there
    n_real = 300
    t = np.arange(0, 16.0, 0.04)
    cols = {name: np.zeros(t.size) for name, *_ in synth.CHANNELS}
    cols["RPM"] = np.full(t.size, 2000.0)
    cols["Time"] = 250.0 + t
    if tail == "blank":
        for name in cols:
            cols[name][n_real:] = 0.0
    else:
        cols["Time"][n_real:] = 12.0 + t[n_real:] - t[n_real]
    log = mlg.read_mlg(_log(tmp_path, cols, t, onboard=True))
    assert log.n == n_real
    assert log.duration == pytest.approx(n_real * 0.04, abs=0.1)
    assert any("after the end of the recording" in w for w in log.warnings)


# ---- damaged and repeated logs -------------------------------------------------------------------------------------------
def test_torn_records_do_not_cut_a_log_to_pieces(tmp_path):
    rear, front = synth.base_tables()
    t, cols = synth.simulate(synth.grid_plan(seconds=3.0), rear, front, {REAR: _flat(1.05), FRONT: _flat(1.0)})
    path = _log(tmp_path, cols, t)
    clean = mlg.read_mlg(path)
    stride = clean.records.dtype.itemsize
    data = bytearray(open(path, "rb").read())
    begin = len(data) - clean.n * stride
    torn = list(range(7, clean.n, 23))                # one record in 23 has a byte from another sample in it
    rpm_at = clean.records.dtype.fields[f"f{clean.field_of('RPM').index}"][1]
    for i in torn:
        data[begin + i * stride + rpm_at] ^= 0x5A     # the high byte of RPM: thousands of RPM off
    bad = str(tmp_path / "torn.mlg")
    open(bad, "wb").write(bytes(data))
    log = mlg.read_mlg(bad)
    assert log.torn == torn
    assert len(log.segments) == 1
    # a torn record carries the values of the record before it, and is never used as a sample
    assert np.array_equal(log.get("RPM")[torn], clean.get("RPM")[[i - 1 for i in torn]])
    tn = _tune()
    tr = build_trace(log, tn, Settings())
    assert not tr.usable(REAR)[torn].any()
    res, ref = A.analyze(tn, [log], Settings()), A.analyze(tn, [clean], Settings())
    assert res.cylinders[REAR].samples_seconds > 0.9 * ref.cylinders[REAR].samples_seconds
    both = (res.cylinders[REAR].status == A.TRUSTED) & (ref.cylinders[REAR].status == A.TRUSTED)
    assert both.mean() > 0.85
    assert np.abs(res.cylinders[REAR].change_pct[both] - ref.cylinders[REAR].change_pct[both]).max() < 0.5


def test_the_same_recording_twice_counts_once(tmp_path):
    rear, front = synth.base_tables()
    t, cols = synth.simulate(synth.grid_plan(seconds=3.0), rear, front, {REAR: _flat(1.05), FRONT: _flat(1.0)})
    path = _log(tmp_path, cols, t, name="ride.mlg")
    copy = str(tmp_path / "ride (1).mlg")
    shutil.copyfile(path, copy)
    a, b = mlg.read_mlg(path), mlg.read_mlg(copy)
    assert a.fingerprint == b.fingerprint
    tn = _tune()
    once, twice = A.analyze(tn, [a], Settings()), A.analyze(tn, [a, b], Settings())
    assert len(twice.traces) == 1
    assert np.array_equal(once.cylinders[REAR].new, twice.cylinders[REAR].new)
    assert np.array_equal(once.cylinders[REAR].stats.visits, twice.cylinders[REAR].stats.visits)
    assert any("same recording" in n for n in twice.notes)
    # another ride is another recording
    t2, cols2 = synth.simulate(synth.grid_plan(seconds=3.0), rear, front, {REAR: _flat(1.05), FRONT: _flat(1.0)}, seed=2)
    other = mlg.read_mlg(_log(tmp_path, cols2, t2, name="other.mlg"))
    assert other.fingerprint != a.fingerprint
    assert len(A.analyze(tn, [a, other], Settings()).traces) == 2


# ---- tunes ---------------------------------------------------------------------------------------------------------------
def test_tune_with_an_empty_text_constant_loads():
    tn = _tune(extra='<constant name="vehicleName"></constant>\r\n<constant digits="1" name="displacement" units="ci"></constant>\r\n')
    assert tn.facts["vehicle"] == ""
    assert np.isnan(tn.facts["displacement_ci"])
    assert FRONT in tn.ve


def test_tune_written_by_the_console_with_empty_tags():
    # the rusEFI console writes a constant without a value as an empty tag and text without quotes;
    # the empty tag must not swallow the constant that follows it
    rear, front = synth.base_tables()
    text = synth.make_msq(rear, front, extra='<constant name="vehicleName"/>\n<constant name="engineCode">VVT</constant>\n')
    text = text.replace('<constant name="useSecondVeTable">"Separate Tables"',
                        '<constant name="scriptCurveName1"/>\n<constant name="scriptCurveName2"/>\n'
                        '<constant name="useSecondVeTable">"Single Table"')
    text = text.replace('<constant cols="8" digits="1" name="veTable"', '<constant name="scriptTableName1"/>\n'
                        '<constant cols="8" digits="1" name="veTable"')
    msq = Msq(text)
    assert msq.string("vehicleName") == "" and msq.string("engineCode") == "VVT"
    assert msq.string("useSecondVeTable") == "Single Table"
    assert msq.constant("scriptCurveName1").empty_tag and not msq.constant("veTable").empty_tag
    tn = tune_mod.tune_from_msq(msq)
    assert np.allclose(tn.ve[REAR].values, rear) and not tn.separate_front
    # writing the tables back touches nothing else, and an empty tag cannot be written to
    out = tn.with_tables({REAR: rear + 1.0})
    assert [n for n in msq.names() if msq.constant(n).inner != out.constant(n).inner] == ["veTable"]
    with pytest.raises(MsqError):
        msq.patched({"vehicleName": "bike"})


def test_tune_whose_front_table_was_never_filled_in(tmp_path):
    rear, front = synth.base_tables()
    tn = _tune(front=np.zeros(front.shape))
    assert tn.cylinders == [REAR] and not tn.separate_front
    assert any("front VE table" in w for w in tn.warnings)
    t, cols = synth.simulate(synth.grid_plan(seconds=3.0), rear, front, {REAR: _flat(1.05), FRONT: _flat(1.0)})
    res = A.analyze(tn, [mlg.read_mlg(_log(tmp_path, cols, t))], Settings())
    assert list(res.cylinders) == [REAR]
    assert np.nanmedian(res.cylinders[REAR].measured_pct) == pytest.approx(5.0, abs=0.5)


def test_cells_that_hold_zero_are_left_alone(tmp_path):
    rear, front = synth.base_tables()
    holed = front.copy()
    holed[-1, :] = 0.0                                # a top row nobody ever filled in
    holed[2, 3] = 0.0
    tn = _tune(front=holed)
    assert any("hold zero" in w for w in tn.warnings)
    t, cols = synth.simulate(synth.grid_plan(seconds=3.0), rear, front, {REAR: _flat(1.05), FRONT: _flat(1.04)})
    with np.errstate(all="raise"):
        res = A.analyze(tn, [mlg.read_mlg(_log(tmp_path, cols, t))], Settings())
    cr = res.cylinders[FRONT]
    dead = holed == 0
    assert np.isfinite(cr.new).all() and np.isfinite(cr.change_pct).all() and np.isfinite(cr.shape_pct).all()
    assert (cr.new[dead] == 0).all() and (cr.status[dead] == A.UNVISITED).all()
    live = ~dead & (cr.status == A.TRUSTED)
    assert live.sum() > 30 and np.median(cr.change_pct[live]) == pytest.approx(3.4, abs=0.8)
    assert np.isfinite(res.cylinders[REAR].new).all() and np.isfinite(res.cylinders[REAR].split_pct[~dead]).any()
    for r in range(holed.shape[0]):
        for c in range(holed.shape[1]):
            assert all(cell_explanation(cr, r, c, res.settings, res.cylinders[REAR]))


def test_a_datalog_is_not_a_tune(tmp_path):
    rear, front = synth.base_tables()
    t, cols = synth.simulate([(3000, 55, 2.0)], rear, front, {REAR: _flat(1.0), FRONT: _flat(1.0)})
    with pytest.raises(MsqError, match="datalog"):
        tune_mod.load_tune(_log(tmp_path, cols, t))


# ---- how far and how soon a cell moves -------------------------------------------------------------------------------------
def test_short_unconfirmed_visits_are_thin(tmp_path):
    rear, front = synth.base_tables()
    row, s = synth.LOAD_BINS.index(55), Settings()
    error = {REAR: _flat(1.08), FRONT: _flat(1.0)}

    def analysed(plan, name):
        t, cols = synth.simulate(plan, rear, front, error)
        return A.analyze(_tune(), [mlg.read_mlg(_log(tmp_path, cols, t, name=name))], s).cylinders[REAR]

    short = [(rpm, 55, 1.5) for rpm in synth.RPM_BINS]
    one = analysed(short, "one.mlg")
    secs = one.stats.seconds[row]
    assert (secs > s.min_seconds).all() and (secs < s.single_pass_seconds).all()
    assert (one.status[row] == A.THIN).all() and (one.reason[row] == "thin").all()
    # a thin cell moves, but by half of what a trusted one would
    assert np.median(one.change_pct[row]) == pytest.approx(8.0 * 0.4, abs=0.8)
    assert "thin" in " ".join(cell_explanation(one, row, 2, s)).lower()
    # the same short visit made twice confirms itself
    two = analysed(short + short, "two.mlg")
    assert (two.stats.visits[row] >= 2).all() and (two.status[row] == A.TRUSTED).all()
    assert np.median(two.change_pct[row]) > 6.0
    # and one steady hold of a few seconds needs no second pass
    held = analysed([(rpm, 55, 4.0) for rpm in synth.RPM_BINS], "held.mlg")
    assert (held.status[row] == A.TRUSTED).all()


def test_the_largest_change_is_the_same_both_ways(tmp_path):
    # rear table 20 % too rich, front 20 % too lean, and the tuner allows 10 % in one go
    rear, front = synth.base_tables()
    t, cols = synth.simulate(synth.grid_plan(), rear, front, {REAR: _flat(0.80), FRONT: _flat(1.20)})
    s = Settings(max_change_pct=10.0)
    res = A.analyze(_tune(), [mlg.read_mlg(_log(tmp_path, cols, t))], s)
    r, c = 3, 4
    for cyl, sign in ((REAR, -1.0), (FRONT, +1.0)):
        cr = res.cylinders[cyl]
        trusted = cr.status == A.TRUSTED
        assert trusted.mean() > 0.9 and cr.limited[trusted].all()
        assert (np.abs(cr.change_pct) <= 10.0 + 0.11).all()
        # taking the readings in full gives exactly the limit, in percent, whichever way it points
        forced = A.redecide(res, overrides={(cyl, r, c): (A.USE_MEASURED, 1.0)}).cylinders[cyl]
        assert forced.change_pct[r, c] == pytest.approx(sign * 10.0, abs=0.11)
        assert "largest change allowed" in " ".join(cell_explanation(cr, r, c, s))
    lines = summary_lines(res)
    assert "at the largest change allowed" in lines[1] and "log again" in lines[-1]
    # with room to move nothing is marked
    free = A.analyze(_tune(), [mlg.read_mlg(_log(tmp_path, cols, t))], Settings())
    assert not free.cylinders[REAR].limited.any() and len(summary_lines(free)) == 3


def test_one_dead_wideband_does_not_hide_the_other(tmp_path):
    # the rear sensor reports nothing (exactly zero) although its valid flag stays up, as on SD-card logs
    rear, front = synth.base_tables()
    t, cols = synth.simulate(synth.grid_plan(seconds=3.0), rear, front, {REAR: _flat(1.0), FRONT: _flat(1.05)})
    cols["Rear Lambda"] = np.zeros(t.size)
    tn = _tune()
    log = mlg.read_mlg(_log(tmp_path, cols, t))
    tr = build_trace(log, tn, Settings())
    secs = tr.gate_seconds(REAR)
    assert secs["used"] == 0 and secs["range"] < 1.0           # not "too rich for the sensor"
    assert secs["wideband"] > 0.8 * log.duration
    res = A.analyze(tn, [log], Settings())
    used = usable_seconds(res)
    assert used[REAR] == 0 and used[FRONT] > 60
    assert "rear 0 s" in usable_text(res) and "front" in usable_text(res)
    assert "rear 0 s" in summary_lines(res)[0]
    assert (res.cylinders[FRONT].status == A.TRUSTED).mean() > 0.9


def test_settings_that_cannot_be_used_are_refused():
    assert Settings().problems() == []
    assert Settings(prior_sigma_pct=0.0).problems()
    assert Settings(lambda_min=1.7).problems()
    assert Settings(max_change_pct=150.0).problems()
    assert Settings(thin_share=-0.1).problems()
    # a session file with a damaged value falls back to the default for it
    loaded = Settings.from_dict({"ripple_limit_pct": "4,5", "skip_overrun": "maybe", "min_seconds": 0.8, "gone": 1})
    assert loaded.ripple_limit_pct == Settings().ripple_limit_pct and loaded.skip_overrun is False
    assert loaded.min_seconds == 0.8
