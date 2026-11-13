"""Cases the late check (an independent check of the fixes made after the final check) brought up.  Each test
says what went wrong before; ids D1-D5, W1, W2 are the check's own."""
import numpy as np

import synth
from ta import analyze as A
from ta import mlg, tune as tune_mod
from ta.explain import cell_explanation
from ta.msq import Msq
from ta.settings import Settings
from ta.tune import FRONT, REAR

ROW = {load: i for i, load in enumerate(synth.LOAD_BINS)}
COL = {rpm: i for i, rpm in enumerate(synth.RPM_BINS)}
BARE = synth.ECU_FLAGS + (synth.GRIP,)          # a reduced channel set: no idling / coasting flags, no grip


def _flat(value):
    return lambda rpm, load: np.full(np.shape(rpm), value)


def _tune(tmp_path, tables, single=False):
    text = synth.make_msq(*tables)
    if single:
        text = text.replace('"Separate Tables"', '"Single Table"')
    return tune_mod.tune_from_msq(Msq(text), str(tmp_path / "tune.msq"))


def _log(tmp_path, tables, error, name="log.mlg", plan=None, drop=(), **kw):
    t, cols = synth.simulate(plan or synth.grid_plan(), *tables, error, **kw)
    path = str(tmp_path / name)
    synth.write_mlg(path, [ch for ch in synth.CHANNELS if ch[0] not in drop], cols, t)
    return mlg.read_mlg(path)


def _rough(rpm, load, by, cyl=REAR, lean=1.0):
    """Readings of one table node that jump about by ``by`` (as a fraction, evenly both ways) around ``lean``."""
    def scatter(c, r, ld, rng):
        here = (c == cyl) & (np.abs(r - rpm) < 40) & (np.abs(ld - load) < 2)
        return np.where(here, lean * (1.0 + rng.uniform(-by, by, np.size(r))), 1.0)
    return scatter


def _around(values, r, c):
    return np.delete(values[r - 1:r + 2, c - 1:c + 2].ravel(), 4)


# ---- D1: a rough but honest cell under power ---------------------------------------------------------------------------------
def test_a_rough_but_honest_cell_under_power_closes_with_its_neighbours(tmp_path):
    # The whole table is 15 % lean.  One cell runs rough: its readings scatter evenly (+/-10 %) about what the
    # engine needs, enough to be flagged as noisy.  Its gain was capped at the rich edge of its readings, which
    # for even scatter lies 0.84 sigma below the median: the cell stayed leaner than its neighbours however often
    # it was logged (5 to 13 % after three rides in the late check's simulations, full load included).
    rear, front = synth.base_tables()
    r, c = ROW[70], COL[3000]
    res = A.analyze(_tune(tmp_path, (rear, front)),
                    [_log(tmp_path, (rear, front), {REAR: _flat(1.15), FRONT: _flat(1.15)},
                          contaminate=_rough(3000, 70, 0.10))], Settings())
    cr = res.cylinders[REAR]
    around = _around(cr.change_pct, r, c)
    assert cr.status[r, c] == A.NOISY and str(cr.reason[r, c]) == "ripple"
    assert around.min() > 10.0
    assert cr.change_pct[r, c] > around.min() - 1.5                     # the rich edge stopped it 3 % short
    assert bool(cr.even_scatter[r, c]) and bool(cr.gain_by_median[r, c])
    said = " ".join(cell_explanation(cr, r, c, res.settings, res.cylinders[FRONT]))
    assert "scatter evenly" in said and "the most fuel the cell can need" not in said

    # The same rough cell at closed throttle, where air at the sensor can be at work: its rich edge still caps it.
    r, c = ROW[30], COL[3000]
    closed = A.analyze(_tune(tmp_path, (rear, front)),
                       [_log(tmp_path, (rear, front), {REAR: _flat(1.15), FRONT: _flat(1.15)}, name="closed.mlg",
                             contaminate=_rough(3000, 30, 0.10), coast=lambda rpm, load: load < 35)], Settings())
    cc = closed.cylinders[REAR]
    assert cc.status[r, c] == A.NOISY and not bool(cc.even_scatter[r, c])
    assert cc.change_pct[r, c] < _around(cc.change_pct, r, c).min() - 1.5


# ---- D2: one table for both cylinders, a misfire ------------------------------------------------------------------------------
def _far_lean(cells, cyl=FRONT, factor=2.0):
    """``cyl``'s wideband reads far lean at the given table nodes: a misfire there."""
    def contaminate(c, r, ld, rng):
        here = np.zeros(np.size(r), dtype=bool)
        for rpm, load in cells:
            here |= (np.abs(r - rpm) < 40) & (np.abs(ld - load) < 2)
        return np.where(here & (c == cyl), factor, 1.0)
    return contaminate


def test_with_one_table_a_cylinder_that_misfires_in_a_cell_keeps_its_say_there(tmp_path):
    # One table for both cylinders; the rear is 10 % rich everywhere, the front is fuelled right.  In three cells
    # the front's wideband reads far lean (a misfire), which leaves it next to no usable data there.  It had no
    # say in those cells, so the table followed the rear and lost 9 % of its fuel exactly where the front
    # misfires, and nowhere else.
    rear, front = synth.base_tables()
    cells = [(2000, 40), (2500, 40), (3000, 40)]
    res = A.analyze(_tune(tmp_path, (rear, front), single=True),
                    [_log(tmp_path, (rear, front), {REAR: _flat(0.90), FRONT: _flat(1.0)}, contaminate=_far_lean(cells))],
                    Settings())
    rr, ff = res.cylinders[REAR], res.cylinders[FRONT]
    assert np.abs(rr.change_pct).max() < 0.6                           # the table follows the front everywhere
    for rpm, load in cells:
        r, c = ROW[load], COL[rpm]
        assert ff.reason[r, c] == "lean_out" and not np.isfinite(ff.measured_pct[r, c])
        assert rr.follows_other[r, c] == A.FOLLOWS_HELD
        said = " ".join(cell_explanation(rr, r, c, res.settings, ff))
        assert "may be a misfire" in said and "not leaned on the other cylinder's readings" in said
    assert A.wideband_reads(ff, res.settings)


def test_with_one_table_a_dead_input_still_has_no_say(tmp_path):
    # The other side of D2: the front input reads free air, except for a few stray in-range seconds in two
    # cells.  Such a wideband reads no mixture, its far-lean cells are no misfire, and the table is corrected
    # from the rear (54 of the 56 cells) - and a note says why.
    rear, front = synth.base_tables()

    def dead(c, r, ld, rng):
        stray = (np.abs(ld - 20) < 2) & ((np.abs(r - 1000) < 40) | (np.abs(r - 1500) < 40))
        return np.where((c == FRONT) & ~stray, 3.0, 1.0)

    res = A.analyze(_tune(tmp_path, (rear, front), single=True),
                    [_log(tmp_path, (rear, front), {REAR: _flat(0.90), FRONT: _flat(1.0)}, contaminate=dead)],
                    Settings())
    rr, ff = res.cylinders[REAR], res.cylinders[FRONT]
    assert ff.samples_seconds > 0 and not A.wideband_reads(ff, res.settings)
    assert (rr.change_pct < -6.0).sum() >= 54
    said = [n for n in res.notes if "gave usable readings in only" in n]
    assert len(said) == 1 and "front cylinder's wideband" in said[0] and "from the rear cylinder's readings" in said[0]


# ---- D3 / D4: logs that cannot tell whether the throttle was closed -----------------------------------------------------------
def test_a_coast_down_logged_without_throttle_state_is_not_taken_for_power(tmp_path):
    # D3.  Two logs: one with the ECU's flags (part throttle, 30 to 55 kPa, 1000 to 2500 RPM), one without flags
    # or grip (a coast-down at 20 and 30 kPa, 3000 to 5000 RPM) in which both sensors read 15 % lean along the
    # 20 kPa row while the tune is right: air at the sensors.  The stand-in for the throttle state was the low
    # 40 % of speed x load among all visited cells; it called 20 kPa at 4000 and 5000 RPM "power", believed the
    # lean reading the row shared and added 13 % of fuel there.
    rear, front = synth.base_tables()
    part = [(rpm, load, 4.0) for load in (30, 40, 55) for rpm in (1000, 1500, 2000, 2500)]
    down = [(rpm, load, 4.0) for load in (20, 30) for rpm in (3000, 3500, 4000, 5000)]

    def air(c, r, ld, rng):
        return np.where(np.abs(ld - 20) < 2, 1.15, 1.0)

    right = {REAR: _flat(1.0), FRONT: _flat(1.0)}
    logs = [_log(tmp_path, (rear, front), right, name="flags.mlg", plan=part),
            _log(tmp_path, (rear, front), right, name="bare.mlg", plan=down, contaminate=air, drop=BARE)]
    res = A.analyze(_tune(tmp_path, (rear, front)), logs, Settings())
    for cyl in (REAR, FRONT):
        cr = res.cylinders[cyl]
        for rpm in (3000, 3500, 4000, 5000):
            r, c = ROW[20], COL[rpm]
            assert cr.measured_pct[r, c] > 12.0 and cr.change_pct[r, c] < 1.0
    said = [n for n in res.notes if "cannot be told" in n]
    assert len(said) == 1 and said[0].startswith("bare.mlg: ")


def test_a_full_load_row_logged_without_throttle_state_is_power(tmp_path):
    # D4.  A dyno session logged with a reduced channel set (no flags, no grip), the 85 and 100 kPa rows only.  A
    # real lean stripe at 100 kPa, 1000 to 2000 RPM, read alike by both sensors, was "the low end of speed and
    # load" of that log, taken for closed-throttle running, and left 15 % lean.  Nothing said that the log could
    # not tell the throttle state.
    rear, front = synth.base_tables()
    plan = [(rpm, load, 4.0) for load in (85, 100) for rpm in synth.RPM_BINS]

    def stripe(rpm, load):
        return np.where((np.asarray(load) > 95) & (np.asarray(rpm) < 2250), 1.15, 1.0)

    res = A.analyze(_tune(tmp_path, (rear, front)),
                    [_log(tmp_path, (rear, front), {REAR: stripe, FRONT: stripe}, plan=plan, drop=BARE)], Settings())
    for cyl in (REAR, FRONT):
        cr = res.cylinders[cyl]
        for rpm in (1000, 1500, 2000):
            assert cr.change_pct[ROW[100], COL[rpm]] > 9.0
    said = [n for n in res.notes if "cannot be told" in n]
    assert len(said) == 1 and "neither the ECU's idling / coasting flags nor a grip position" in said[0]


# ---- D5: a noisy cell between believed cells -----------------------------------------------------------------------------------
def test_a_noisy_cell_over_a_real_dip_of_the_tune_is_not_filled(tmp_path):
    # The tune is right and has a real dip of 8 % in one cell.  That cell reads 30 % lean and jumps about (air at
    # the sensor); its eight neighbours read on target.  Its fill was the smooth surface through the neighbours'
    # VALUES, which passes 8 % above the dip, and the lean readings agreed: 9 % more fuel that nobody measured.
    rear, front = synth.base_tables()
    r, c = ROW[55], COL[2500]
    rear[r, c] = round(rear[r, c] * 0.92, 1)
    noisy = _rough(2500, 55, 0.075, lean=1.30)
    res = A.analyze(_tune(tmp_path, (rear, front)),
                    [_log(tmp_path, (rear, front), {REAR: _flat(1.0), FRONT: _flat(1.0)}, contaminate=noisy)],
                    Settings(cross_check=False))
    cr = res.cylinders[REAR]
    assert cr.status[r, c] == A.NOISY and cr.measured_pct[r, c] > 20.0
    assert abs(cr.change_pct[r, c]) < 0.6
    assert abs(cr.span_low_pct[r, c]) < 1.0 and abs(cr.span_high_pct[r, c]) < 1.0
    assert "held to that" in " ".join(cell_explanation(cr, r, c, res.settings))

    # where the neighbours do need fuel, the cell goes with them, inside the corrections they got
    lean = A.analyze(_tune(tmp_path, (rear, front)),
                     [_log(tmp_path, (rear, front), {REAR: _flat(1.10), FRONT: _flat(1.0)}, name="lean.mlg",
                           contaminate=noisy)], Settings(cross_check=False))
    cl = lean.cylinders[REAR]
    assert _around(cl.change_pct, r, c).min() > 6.0
    assert cl.span_low_pct[r, c] - 0.6 <= cl.change_pct[r, c] <= cl.span_high_pct[r, c] + 0.6


# ---- W1 / W2: does the text say what was done ----------------------------------------------------------------------------------
def test_a_gain_stopped_by_the_median_share_is_not_called_the_rich_edge(tmp_path):
    # W1.  A noisy cell at closed throttle with one second of data: its median, at the share that little data
    # supports, asks for less fuel than its rich edge does, and that is what stops it.  The text called that
    # number "their rich edge", two sentences after quoting the rich edge as a different number.
    rear, front = synth.base_tables()
    r, c = ROW[30], COL[3000]
    plan = [(rpm, load, 1.0 if (rpm, load) == (3000, 30) else 4.0) for (rpm, load, _secs) in synth.grid_plan()]
    res = A.analyze(_tune(tmp_path, (rear, front)),
                    [_log(tmp_path, (rear, front), {REAR: _flat(1.25), FRONT: _flat(1.25)}, plan=plan,
                          coast=lambda rpm, load: load < 35, contaminate=_rough(3000, 30, 0.12))],
                    Settings(cross_check=False))
    cr = res.cylinders[REAR]
    assert cr.status[r, c] == A.NOISY and cr.filled_ve[r, c] > cr.fill_upper[r, c]     # the neighbours ask for more
    assert cr.new[r, c] < cr.filled_ve[r, c] - 0.5
    said = " ".join(cell_explanation(cr, r, c, res.settings))
    assert f"their median, at the share its data supports, asks for {cr.fill_upper[r, c]:.1f}" in said
    assert "their rich edge asks for" not in said
    assert bool(cr.gain_by_median[r, c])


def test_with_one_table_a_share_of_a_change_from_the_front_still_says_where_it_comes_from(tmp_path):
    # W2.  One table, the front needs 15 % more than the rear.  "Apply 50 %" on a rear cell takes half of the
    # change the table gets for the front (right), but the Rear view then dropped the sentence saying that the
    # table follows the front: readings on target, then "81.9 becomes 86.8", and nothing said why.
    rear, front = synth.base_tables()
    r, c = ROW[55], COL[2500]
    res = A.analyze(_tune(tmp_path, (rear, front), single=True),
                    [_log(tmp_path, (rear, front), {REAR: _flat(1.0), FRONT: _flat(1.15)}, plan=synth.grid_plan(seconds=3.0))],
                    Settings(), overrides={(REAR, r, c): (A.AUTO, 0.5)})
    cr, other = res.cylinders[REAR], res.cylinders[FRONT]
    said = " ".join(cell_explanation(cr, r, c, res.settings, other, override=(A.AUTO, 0.5)))
    assert "The table follows the cylinder that needs more" in said
    # the follows sentence names the value the table follows in full, the choice sentence the half taken
    assert f"needs more: {float(other.own_new[r, c]):.1f}." in said
    assert f"applied at 50 %: {cr.old[r, c]:.1f} becomes {cr.new[r, c]:.1f}." in said
