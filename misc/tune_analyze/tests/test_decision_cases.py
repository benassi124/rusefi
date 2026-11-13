"""What is done with a cell once its statistics are known: cases a review of the decision stage brought up."""
import numpy as np
import pytest

import synth
from ta import analyze as A
from ta import mlg, surface, tune as tune_mod
from ta.explain import cell_explanation
from ta.msq import Msq
from ta.settings import Settings
from ta.tune import FRONT, REAR


def _flat(value):
    return lambda rpm, load: np.full(np.shape(rpm), value)


def _run(tmp_path, tables, error, name="log.mlg", settings=None, **kw):
    tn = tune_mod.tune_from_msq(Msq(synth.make_msq(*tables)))
    t, cols = synth.simulate(synth.grid_plan(), *tables, error, **kw)
    path = str(tmp_path / name)
    synth.write_mlg(path, synth.CHANNELS, cols, t)
    return A.analyze(tn, [mlg.read_mlg(path)], settings or Settings())


def _one_cell(r, c, factor):
    """An error function that is ``factor`` at one table node and 1 elsewhere (bilinear between nodes)."""
    table = np.ones((len(synth.LOAD_BINS), len(synth.RPM_BINS)))
    table[r, c] = factor
    return lambda rpm, load: synth._interp(table, np.asarray(rpm, float), np.asarray(load, float))


@pytest.mark.parametrize("pit,needs", [(0.85, 0.85), (1.15, 1.16)])
def test_a_fill_never_moves_a_cell_against_its_own_steady_readings(tmp_path, pit, needs):
    # The tune has a dent (or a bump) in one cell, and the engine wants that cell further out still.  Its steady
    # readings say so; its neighbours, all on target, say nothing is wrong around it.  The surface through the
    # neighbours would undo the dent, the opposite of what the cell's own sensor asks for.
    rear, front = synth.base_tables()
    r, c = 3, 4
    dented = rear.copy()
    dented[r, c] = round(rear[r, c] * pit, 1)
    res = _run(tmp_path, (dented, front), {REAR: _one_cell(r, c, needs), FRONT: _flat(1.0)})
    cr = res.cylinders[REAR]
    assert cr.status[r, c] == A.SHAPE and cr.measured_pct[r, c] == pytest.approx((needs - 1) * 100, abs=1.5)
    surface_value = cr.filled_ve[r, c]
    assert (surface_value - cr.old[r, c]) * (needs - 1) < 0          # the surface points the other way
    assert cr.new[r, c] == pytest.approx(cr.old[r, c], abs=0.06)     # ... so the cell is left where it is
    words = " ".join(cell_explanation(cr, r, c, res.settings))
    assert "other way" in words and "stays at" in words
    # every other cell is untouched by this
    others = np.ones(cr.old.shape, dtype=bool)
    others[r, c] = False
    assert np.abs(cr.change_pct[others]).max() < 1.0


def test_a_fill_goes_as_far_as_the_cell_s_own_readings_and_no_further(tmp_path):
    # the tune has a dent of 25 % in one cell and the engine wants 12 % back: the surface would give all 25
    rear, front = synth.base_tables()
    r, c = 3, 4
    dented = rear.copy()
    dented[r, c] = round(rear[r, c] * 0.75, 1)
    res = _run(tmp_path, (dented, front), {REAR: _one_cell(r, c, 1.12), FRONT: _flat(1.0)})
    cr = res.cylinders[REAR]
    assert cr.status[r, c] == A.SHAPE
    assert cr.filled_ve[r, c] > cr.old[r, c] * 1.2
    assert cr.old[r, c] * 1.07 < cr.new[r, c] <= cr.old[r, c] * 1.125
    assert "stops where they do" in " ".join(cell_explanation(cr, r, c, res.settings))
    # asking for the fill by hand gives the fill that is published for the cell, without the limit the cell's own
    # readings put on it.  That fill is the surface held to the largest change allowed in one go: here the
    # surface asks for a third more and the limit is 30 %
    forced = A.redecide(res, overrides={(REAR, r, c): (A.FILL, 1.0)}).cylinders[REAR]
    assert forced.new[r, c] == pytest.approx(cr.filled_ve[r, c], abs=0.06)
    assert cr.filled_ve[r, c] == pytest.approx(cr.old[r, c] * 1.30, abs=0.06)


def test_no_fill_of_the_analyzer_goes_past_the_largest_change(tmp_path):
    rear, front = synth.base_tables()
    r, c = 3, 4
    dented = rear.copy()
    dented[r, c] = round(rear[r, c] * 0.6, 1)                        # a dent of 40 %
    res = _run(tmp_path, (dented, front), {REAR: _one_cell(r, c, 1.6), FRONT: _flat(1.0)}, settings=Settings(max_change_pct=20.0))
    cr = res.cylinders[REAR]
    assert cr.change_pct[r, c] <= 20.0 + 0.2
    assert np.abs(cr.change_pct).max() <= 20.0 + 0.2


def test_explanations_follow_the_user_s_choice(tmp_path):
    rear, front = synth.base_tables()
    res = _run(tmp_path, (rear, front), {REAR: _flat(1.10), FRONT: _flat(1.0)})
    r, c = 3, 4
    plain = cell_explanation(res.cylinders[REAR], r, c, res.settings)
    assert any("Trusted." in x for x in plain)
    for mode, word in ((A.KEEP, "keep the tune's value"), (A.USE_MEASURED, "own readings in full"),
                       (A.FILL, "fill this cell"), (A.MIRROR, "other cylinder")):
        ov = {(REAR, r, c): (mode, 1.0)}
        cr = A.redecide(res, overrides=ov).cylinders[REAR]
        words = cell_explanation(cr, r, c, res.settings, res.cylinders[FRONT], ov[(REAR, r, c)])
        assert word in words[-1] and f"{cr.new[r, c]:.1f}" in words[-1]
        assert not any("of the measured correction is applied" in x for x in words)       # no longer what happens
    half = {(REAR, r, c): (A.AUTO, 0.5)}
    cr = A.redecide(res, overrides=half).cylinders[REAR]
    assert "applied at 50 %" in cell_explanation(cr, r, c, res.settings, None, half[(REAR, r, c)])[-1]
    # following the analyzer in full is no choice worth a sentence
    assert cell_explanation(res.cylinders[REAR], r, c, res.settings, None, (A.AUTO, 1.0)) == plain


def test_cylinders_are_not_compared_without_running_under_power(tmp_path):
    # only idle and closed-throttle cells were ridden, and the rear sensor is diluted in all of them.  Taking the
    # "normal" relation from those cells would make the healthy cylinder the suspect; with no data under power
    # there is nothing to compare against, and the analyzer says so instead
    rear, front = synth.base_tables()
    tn = tune_mod.tune_from_msq(Msq(synth.make_msq(rear, front)))
    plan = synth.grid_plan(loads=[20, 30])

    def air(cyl, rpm, load, rng):
        return np.where(cyl == REAR, 1.25, 1.0)

    t, cols = synth.simulate(plan, rear, front, {REAR: _flat(1.0), FRONT: _flat(1.0)}, contaminate=air,
                             coast=lambda rpm, load: load < 35)
    path = str(tmp_path / "closed.mlg")
    synth.write_mlg(path, synth.CHANNELS, cols, t)
    res = A.analyze(tn, [mlg.read_mlg(path)], Settings())
    assert res.cross.common_cells >= 12 and res.cross.reference_cells == 0
    for cyl in (REAR, FRONT):
        assert (res.cylinders[cyl].status == A.DISAGREE).sum() == 0
        assert np.isnan(res.cylinders[cyl].split_pct).all()
    assert any("not compared" in n for n in res.notes)
    # with the rest of the table ridden as well the comparison is made, and it blames the right cylinder
    t, cols = synth.simulate(synth.grid_plan(), rear, front, {REAR: _flat(1.0), FRONT: _flat(1.0)},
                             contaminate=lambda cyl, rpm, load, rng: np.where((cyl == REAR) & (load < 35), 1.25, 1.0),
                             coast=lambda rpm, load: load < 35)
    path = str(tmp_path / "all.mlg")
    synth.write_mlg(path, synth.CHANNELS, cols, t)
    full = A.analyze(tn, [mlg.read_mlg(path)], Settings())
    assert full.cross.reference_cells >= 20 and abs(full.cross.baseline_pct) < 5.0
    assert (full.cylinders[REAR].status == A.DISAGREE).sum() >= 12
    assert (full.cylinders[FRONT].status == A.DISAGREE).sum() == 0
    assert not any("not compared" in n for n in full.notes)


def test_a_wideband_that_reads_off_everywhere_is_pointed_out(tmp_path):
    # the front sensor reads 25 % lean in every cell: indistinguishable from a table that is 25 % lean, but the
    # two cylinders then seem to breathe a quarter apart under power, and that is worth a line
    rear, front = synth.base_tables()
    res = _run(tmp_path, (rear, front), {REAR: _flat(1.0), FRONT: _flat(1.0)},
               contaminate=lambda cyl, rpm, load, rng: np.where(cyl == FRONT, 1.25, 1.0), coast=lambda rpm, load: load < 35)
    assert res.cross.baseline_pct == pytest.approx(21.0, abs=4.0)
    assert any("one wideband may be reading off" in n for n in res.notes)


def test_neighbour_median_matches_the_plain_definition():
    rng = np.random.default_rng(3)
    for _ in range(20):
        field = rng.normal(size=(7, 9))
        known = rng.random((7, 9)) < 0.6
        fast = surface.neighbour_median(field, known, min_neighbours=3)
        for r in range(7):
            for c in range(9):
                vals = [field[rr, cc] for rr in range(max(r - 1, 0), min(r + 2, 7)) for cc in range(max(c - 1, 0), min(c + 2, 9))
                        if (rr, cc) != (r, c) and known[rr, cc]]
                if len(vals) >= 3:
                    assert fast[r, c] == pytest.approx(float(np.median(vals)))
                else:
                    assert np.isnan(fast[r, c])
