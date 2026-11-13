"""Decisions: cases the second review brought up.  Each test says what went wrong before."""
import numpy as np
import pytest

import synth
from ta import analyze as A
from ta import export, mlg, tune as tune_mod
from ta.explain import cell_explanation
from ta.msq import Msq
from ta.settings import Settings
from ta.tune import FRONT, REAR

ROW = {load: i for i, load in enumerate(synth.LOAD_BINS)}
COL = {rpm: i for i, rpm in enumerate(synth.RPM_BINS)}


def _flat(value):
    return lambda rpm, load: np.full(np.shape(rpm), value)


def _table_error(factors):
    """Real VE over table VE, given per table node (bilinear in between, as the ECU reads its table)."""
    table = np.asarray(factors, dtype=float)
    return lambda rpm, load: synth._interp(table, np.asarray(rpm, float), np.asarray(load, float))


def _ones():
    return np.ones((len(synth.LOAD_BINS), len(synth.RPM_BINS)))


def _analyze(tmp_path, tables, error, plan=None, settings=None, name="log.mlg", edit=None, **kw):
    tn = tune_mod.tune_from_msq(Msq(synth.make_msq(*tables)), str(tmp_path / "tune.msq"))
    t, cols = synth.simulate(plan or synth.grid_plan(), *tables, error, **kw)
    if edit is not None:
        edit(t, cols)
    path = str(tmp_path / name)
    synth.write_mlg(path, synth.CHANNELS, cols, t)
    return A.analyze(tn, [mlg.read_mlg(path)], settings or Settings())


def _at(rpm, load, cyl=REAR, share=1.0):
    """A contamination that makes ``cyl`` read off the scale for ``share`` of the time at one table node."""
    def misfire(c, r, ld, rng):
        here = (c == cyl) & (np.abs(r - rpm) < 40) & (np.abs(ld - load) < 2)
        return np.where(here & (rng.random(np.size(r)) < share), 2.4, 1.0)
    return misfire


# ---- a cell with next to no usable data of its own ------------------------------------------------------------------------
@pytest.mark.parametrize("share,least", [(0.6, 0.6), (0.15, 2.0)])
def test_a_misfiring_cell_without_usable_data_keeps_the_tune(tmp_path, share, least):
    # The tune is exactly right, and stands 12 % above its neighbours in one cell.  The rear misfires there, which
    # leaves less usable data than the least a cell needs.  The cell was filled from the surface through its
    # neighbours with nothing of its own to hold that in check, and lost a tenth of its fuel.
    rear, front = synth.base_tables()
    r, c = ROW[55], COL[3000]
    rear[r, c] = round(rear[r, c] * 1.12, 1)
    res = _analyze(tmp_path, (rear, front), {REAR: _flat(1.0), FRONT: _flat(1.0)},
                   settings=Settings(min_seconds=least), contaminate=_at(3000, 55, share=share))
    cr = res.cylinders[REAR]
    assert cr.stats.seconds[r, c] < least and cr.stats.lean_share[r, c] > 0.05
    assert cr.status[r, c] == A.NOISY and cr.reason[r, c] == "lean_out"
    assert cr.new[r, c] == cr.old[r, c]
    # The surface through the neighbours' values passes far below the bump.  Since the late check the fill of a
    # flagged cell between believed cells is held to the corrections those cells got (none here), so even the
    # fill leaves the bump alone; the case where the fill does take fuel out follows below.
    assert abs(cr.filled_ve[r, c] - cr.old[r, c]) < 0.6
    words = " ".join(cell_explanation(cr, r, c, res.settings))
    assert "too little to say" in words and "Left at the tune's value" in words
    assert "no reading" not in words and "0 passes" not in words
    assert np.abs(cr.change_pct).max() < 0.5                           # and nothing else moved either


@pytest.mark.parametrize("share,least", [(0.6, 0.6), (0.15, 2.0)])
def test_a_misfiring_cell_without_usable_data_keeps_the_tune_while_its_neighbours_lose_fuel(tmp_path, share, least):
    # The same misfire in a table that is 10 % rich everywhere: every neighbour loses its fuel, and the fill
    # (held to the corrections they got) would take the cell down with them.  Nobody measured the cell: a
    # misfire is no reason to take fuel out of it, so it keeps the tune's value.
    rear, front = synth.base_tables()
    r, c = ROW[55], COL[3000]
    res = _analyze(tmp_path, (rear, front), {REAR: _flat(0.90), FRONT: _flat(1.0)},
                   settings=Settings(min_seconds=least), contaminate=_at(3000, 55, share=share))
    cr = res.cylinders[REAR]
    assert cr.stats.seconds[r, c] < least and cr.status[r, c] == A.NOISY and cr.reason[r, c] == "lean_out"
    around = np.delete(cr.change_pct[r - 1:r + 2, c - 1:c + 2].ravel(), 4)
    assert around.max() < -6.0                                         # the neighbours lose their fuel
    assert cr.filled_ve[r, c] < cr.old[r, c] * 0.95                    # what the fill would have made of the cell
    assert cr.new[r, c] == cr.old[r, c]


# ---- data taken beside a cell ----------------------------------------------------------------------------------------------
def test_data_taken_beside_a_cell_is_thin_data(tmp_path):
    # The engine is never at the 85 or the 100 kPa row: it is held half way between them.  Every sample supports
    # both rows at half weight, so both gathered seconds and were "Trusted" at full strength, and what one row
    # needed was credited to the other in full.
    rear, front = synth.base_tables()
    plan = synth.grid_plan(loads=[20, 30, 40, 55, 70]) + [(rpm, 92.5, 6.0) for rpm in synth.RPM_BINS]
    factors = _ones()
    factors[ROW[85]] = 0.88                                             # the 85 kPa row is 12 % rich, WOT is right
    res = _analyze(tmp_path, (rear, front), {REAR: _table_error(factors), FRONT: _flat(1.0)}, plan=plan)
    cr = res.cylinders[REAR]
    top = [ROW[85], ROW[100]]
    assert (cr.stats.seconds[top] > 1.5).all() and (cr.stats.core_seconds[top] < 0.6).all()
    assert (cr.status[top] == A.THIN).all()
    words = " ".join(cell_explanation(cr, ROW[100], COL[3000], res.settings))
    assert "beside it" in words
    # the row that was right loses half of what it lost before
    assert cr.change_pct[ROW[100]].min() > -3.0
    # rows the engine was held at are trusted as before
    assert (cr.status[ROW[55]] == A.TRUSTED).all() and (cr.stats.core_seconds[ROW[55]] > 2.0).all()


# ---- "does not fit its neighbours" -----------------------------------------------------------------------------------------
@pytest.mark.parametrize("feature", ["wot_row", "column", "block"])
def test_a_reading_shared_by_its_neighbours_is_not_a_misfit(tmp_path, feature):
    # A whole row, a column or a block that reads 15 % lean on steady sensors is a feature of the engine.  The
    # median of the eight neighbours outvoted it (two in the row against three in the next one), every cell of
    # it was flagged, and it was left lean pass after pass.
    rear, front = synth.base_tables()
    factors = _ones()
    if feature == "wot_row":
        factors[ROW[100], :] = 1.15
    elif feature == "column":
        factors[:, COL[3000]] = 1.15
    else:
        factors[ROW[55]:ROW[70] + 1, COL[2500]:COL[3000] + 1] = 1.15
    res = _analyze(tmp_path, (rear, front), {REAR: _table_error(factors), FRONT: _table_error(factors)})
    cr = res.cylinders[REAR]
    odd = factors > 1.1
    assert (cr.status[odd] == A.TRUSTED).all()
    assert cr.change_pct[odd].min() > 10.0 and np.abs(cr.change_pct[~odd]).max() < 1.0


def test_a_lone_cell_and_a_pair_are_still_misfits(tmp_path):
    rear, front = synth.base_tables()
    factors = _ones()
    factors[ROW[40], COL[2000]] = 1.18                                  # alone
    factors[ROW[70], COL[3500]] = factors[ROW[70], COL[4000]] = 1.18    # a pair
    res = _analyze(tmp_path, (rear, front), {REAR: _table_error(factors), FRONT: _flat(1.0)})
    cr = res.cylinders[REAR]
    assert (cr.status[factors > 1.1] == A.SHAPE).all()
    assert np.abs(cr.change_pct).max() < 1.0                            # neither its sensor nor its neighbours win
    words = " ".join(cell_explanation(cr, ROW[40], COL[2000], res.settings))
    assert "18 % more fuel than the readings of the cells around it" in words and "no more than one" in words


def test_the_best_measured_cell_of_a_region_that_is_off_everywhere_is_no_misfit(tmp_path):
    # Every cell reads 25 % lean.  One cell has half a minute of data in six passes, its neighbours 0.7 s each of
    # scattered readings.  The misfit test compared corrections weighted by each cell's own confidence, so the
    # one cell that was measured well stood out from its thinly measured neighbours and was held back to a
    # quarter of what it needed.
    rear, front = synth.base_tables()
    res = _analyze(tmp_path, (rear, front), {REAR: _flat(1.25), FRONT: _flat(1.25)})
    st = res.cylinders[REAR].stats
    r, c = ROW[55], COL[3000]
    st.seconds[:], st.spread[:], st.visits[:] = 0.7, 0.08, 1
    st.seconds[r, c], st.spread[r, c], st.visits[r, c] = 30.0, 0.005, 6
    conf = A.confidence(st, res.settings)
    assert conf[r, c] > 0.9 and conf[r, c + 1] < 0.55                   # which is what set the old test off
    cr = A.decide(res.tune, REAR, st, res.settings)
    assert cr.status[r, c] == A.TRUSTED
    assert cr.change_pct[r, c] > 20.0
    assert (cr.status == A.SHAPE).sum() == 0


def test_a_lean_row_at_closed_throttle_is_not_waved_through(tmp_path):
    # Both sensors are fooled alike along the lowest load row, with the throttle closed: the cylinder comparison
    # cannot see it.  A lean reading shared along a row is what air at the sensors looks like there, so the
    # allowance for shared readings is not made, and no fuel is added.
    rear, front = synth.base_tables()

    def air(cyl, rpm, load, rng):
        return np.where(load < 25, 1.15, 1.0)

    res = _analyze(tmp_path, (rear, front), {REAR: _flat(1.0), FRONT: _flat(1.0)}, contaminate=air,
                   coast=lambda rpm, load: load < 25)
    for cyl in (REAR, FRONT):
        cr = res.cylinders[cyl]
        low = cr.status[ROW[20]]
        assert (low == A.SHAPE).mean() > 0.7, low
        assert cr.change_pct[ROW[20]].max() < 1.0
        assert "shape_low_flow" in set(cr.reason[ROW[20]])
    words = " ".join(cell_explanation(res.cylinders[REAR], ROW[20], COL[3000], res.settings))
    assert "closed-throttle running" in words
    # the same row reading RICH is believed: nothing known makes a wideband read rich
    def rich(cyl, rpm, load, rng):
        return np.where(load < 25, 0.87, 1.0)
    res = _analyze(tmp_path, (rear, front), {REAR: _flat(1.0), FRONT: _flat(1.0)}, contaminate=rich, name="rich.mlg",
                   coast=lambda rpm, load: load < 25)
    assert (res.cylinders[REAR].status[ROW[20]] == A.TRUSTED).all()
    assert res.cylinders[REAR].change_pct[ROW[20]].max() < -8.0


# ---- a choice that cannot be honoured --------------------------------------------------------------------------------------
def test_a_choice_with_nothing_to_work_with_is_not_claimed(tmp_path):
    # Only the rear half of the table is ridden, so the cylinders are compared nowhere near (1000, 100).  "Mirror
    # the other cylinder" and "Use the readings" were recorded there and the text said they had been applied.
    rear, front = synth.base_tables()
    res = _analyze(tmp_path, (rear, front), {REAR: _flat(1.05), FRONT: _flat(1.0)},
                   plan=synth.grid_plan(loads=[40, 55, 70]))
    cr = res.cylinders[REAR]
    r, c = ROW[100], COL[1000]
    assert not A.mode_available(cr, r, c, A.MIRROR) and not A.mode_available(cr, r, c, A.USE_MEASURED)
    assert A.mode_available(cr, r, c, A.FILL) and A.mode_available(cr, r, c, A.KEEP)
    assert A.mode_available(cr, ROW[55], COL[3000], A.USE_MEASURED)
    for mode, why in ((A.MIRROR, "no readings here to set it from"), (A.USE_MEASURED, "no usable readings here")):
        over = {(REAR, r, c): (mode, 1.0)}
        again = A.redecide(res, overrides=over).cylinders[REAR]
        assert np.array_equal(again.new, cr.new)
        words = " ".join(cell_explanation(again, r, c, res.settings, override=over[(REAR, r, c)]))
        assert why in words and "the analyzer's own value stands" in words and "You chose" not in words
    # the report says the same about such a cell
    report = export.text_report(A.redecide(res, overrides={(REAR, r, c): (A.MIRROR, 1.0)}), {(REAR, r, c): (A.MIRROR, 1.0)})
    assert "Cells set by hand (1" in report and "nothing here to do it with" in report


def test_the_report_names_the_cells_set_by_hand(tmp_path):
    rear, front = synth.base_tables()
    res = _analyze(tmp_path, (rear, front), {REAR: _flat(1.05), FRONT: _flat(1.0)})
    over = {(REAR, ROW[55], COL[3000]): (A.KEEP, 1.0), (FRONT, ROW[40], COL[2000]): (A.USE_MEASURED, 0.5)}
    report = export.text_report(A.redecide(res, overrides=over), over)
    assert "Cells set by hand (2" in report
    assert "Rear  3000 RPM   55: kept at the tune's value" in report
    assert "Front  2000 RPM   40: set from its own readings, applied at 50 %" in report
    assert "Cells set by hand" not in export.text_report(res)


def test_in_full_held_to_the_largest_change_says_so(tmp_path):
    # one cell reads 50 % lean; "Use the readings ... in full" gives 30 %, the largest change, without a word
    rear, front = synth.base_tables()
    factors = _ones()
    r, c = ROW[55], COL[3000]
    factors[r, c] = 1.5
    res = _analyze(tmp_path, (rear, front), {REAR: _table_error(factors), FRONT: _flat(1.0)},
                   settings=Settings(lambda_max=1.9))
    over = (A.USE_MEASURED, 1.0)
    cr = A.redecide(res, overrides={(REAR, r, c): over}).cylinders[REAR]
    assert cr.new[r, c] == pytest.approx(cr.old[r, c] * 1.30, abs=0.06)
    words = " ".join(cell_explanation(cr, r, c, res.settings, override=over))
    assert "in full" in words and "largest change allowed in one go (30 %)" in words and "stops at that limit" in words


def test_a_fill_by_hand_is_held_to_the_largest_change(tmp_path):
    rear, front = synth.base_tables()
    r, c = ROW[55], COL[3000]
    rear[r, c] = round(rear[r, c] * 0.6, 1)                             # a pit of 40 % in the tune
    res = _analyze(tmp_path, (rear, front), {REAR: _flat(1.0), FRONT: _flat(1.0)},
                   plan=synth.grid_plan(loads=[20, 30, 40, 70, 85, 100]) + [(rpm, 55, 4.0) for rpm in synth.RPM_BINS if rpm != 3000])
    over = (A.FILL, 1.0)
    cr = A.redecide(res, overrides={(REAR, r, c): over}).cylinders[REAR]
    assert cr.new[r, c] == pytest.approx(cr.old[r, c] * 1.30, abs=0.06)
    assert cr.new[r, c] == pytest.approx(cr.filled_ve[r, c], abs=0.06)  # the fill that is shown is the fill that is given
    assert "held to the largest change" in " ".join(cell_explanation(cr, r, c, res.settings, override=over))


# ---- the cylinder comparison says what it measures ---------------------------------------------------------------------------
def test_the_cylinder_comparison_is_worded_against_the_normal_relation(tmp_path):
    # The front table is 15 % below the rear under power, as this engine needs, and equal to it at closed
    # throttle.  The text said "18 % more air than the rear cylinder's" for a cell where both imply the same air.
    rear, front = synth.base_tables()
    front = np.round(rear * 0.85, 1)
    light = np.asarray(synth.LOAD_BINS) < 35
    front[light] = rear[light]
    res = _analyze(tmp_path, (rear, front), {REAR: _flat(1.0), FRONT: _flat(1.0)}, coast=lambda rpm, load: load < 35)
    cr = res.cylinders[FRONT]
    r, c = ROW[20], COL[2500]
    assert cr.status[r, c] == A.DISAGREE and cr.baseline_pct == pytest.approx(-15.0, abs=1.0)
    words = " ".join(cell_explanation(cr, r, c, res.settings, other=res.cylinders[REAR]))
    assert "than the two cylinders normally differ by" in words
    assert "under power the front cylinder's readings imply 15 % less air than the rear's" in words
    assert "not how the two tables stand to each other under power" in words
    assert "more air than the rear cylinder's at the same speed and load" not in words


def test_a_short_idle_log_says_that_the_cylinders_were_not_compared(tmp_path):
    # three idle cells, the rear reading 25 % lean: +20 % went into "Trusted" cells and no note said that the
    # check which would have caught it had nothing to compare with (the note needed four common cells)
    rear, front = synth.base_tables()

    def air(cyl, rpm, load, rng):
        return np.where(cyl == REAR, 1.25, 1.0)

    plan = [(1000, 30, 6.0), (1500, 30, 6.0), (1000, 40, 6.0)]
    res = _analyze(tmp_path, (rear, front), {REAR: _flat(1.0), FRONT: _flat(1.0)}, plan=plan, contaminate=air,
                   coast=lambda rpm, load: np.ones(np.shape(rpm), bool))
    assert res.cross.common_cells == 3 and res.cross.reference_cells == 0
    assert any("the two cylinders were not compared" in n for n in res.notes)
    assert res.notes[0].startswith("the two cylinders were not compared")          # what the analysis found comes first


# ---- blending into cells that were not measured -----------------------------------------------------------------------------
def test_blending_gives_an_unmeasured_cell_a_share_and_never_more(tmp_path):
    rng = np.random.default_rng(3)
    rear, front = synth.base_tables()
    factors = _ones()
    ridden = np.zeros(factors.shape, dtype=bool)
    ridden[ROW[40]:ROW[70] + 1, COL[1500]:COL[4000] + 1] = True
    factors[ridden] = 1.0 + rng.normal(0.0, 0.06, int(ridden.sum()))
    plan = [(rpm, load, 4.0) for load in (40, 55, 70) for rpm in synth.RPM_BINS[1:7]]
    for reach in (0.7, 1.2, 1.5):
        res = _analyze(tmp_path, (rear, front), {REAR: _table_error(factors), FRONT: _flat(1.0)}, plan=plan,
                       settings=Settings(blend_reach=reach, max_change_pct=5.0), name=f"b{reach}.mlg")
        cr = res.cylinders[REAR]
        known = np.isin(cr.status, (A.TRUSTED, A.THIN))
        blended = (cr.status == A.UNVISITED) & (np.abs(cr.change_pct) > 0.05)
        assert blended.sum() > 5
        assert cr.change_pct[blended].max() <= cr.change_pct[known].max() + 0.2
        assert cr.change_pct[blended].min() >= cr.change_pct[known].min() - 0.2
        assert np.abs(cr.change_pct).max() <= 5.0 + 0.1                # the largest change holds for a blend too
        r, c = np.argwhere(blended)[0]
        words = " ".join(cell_explanation(cr, int(r), int(c), res.settings))
        assert "takes a share of the corrections measured next to it" in words
        assert "keeps the tune's value" not in words


# ---- what a pass is ---------------------------------------------------------------------------------------------------------
def test_a_stretch_of_unusable_data_inside_one_stay_is_not_a_second_pass(tmp_path):
    # the engine sits at one node for 12 s; for 2 s in the middle acceleration enrichment is active.  That was
    # counted as two passes, which made a single unconfirmed stay "confirmed"
    rear, front = synth.base_tables()

    def enrich(t, cols):
        cols["Fuel: TPS AE Active"] = ((t > 5.5) & (t < 7.0)).astype(float)

    one = _analyze(tmp_path, (rear, front), {REAR: _flat(1.05), FRONT: _flat(1.0)}, plan=[(3000, 55, 12.0)], edit=enrich)
    r, c = ROW[55], COL[3000]
    st = one.cylinders[REAR].stats
    assert st.seconds[r, c] > 6.0 and st.visits[r, c] == 1
    # leaving for another node and coming back is a second pass
    two = _analyze(tmp_path, (rear, front), {REAR: _flat(1.05), FRONT: _flat(1.0)}, name="two.mlg",
                   plan=[(3000, 55, 5.0), (4000, 85, 3.0), (3000, 55, 5.0)])
    assert two.cylinders[REAR].stats.visits[r, c] == 2


# ---- the noise limit in use --------------------------------------------------------------------------------------------------
def test_a_log_that_is_noisy_throughout_says_which_noise_limit_was_used(tmp_path):
    rear, front = synth.base_tables()
    res = _analyze(tmp_path, (rear, front), {REAR: _flat(1.0), FRONT: _flat(1.0)}, noise=0.045,
                   plan=synth.grid_plan(seconds=8.0))
    cr = res.cylinders[REAR]
    assert cr.ripple_limit_pct > res.settings.ripple_limit_pct + 1.0
    said = [n for n in res.notes if "noisy all through" in n]
    assert said and f"{cr.ripple_limit_pct:.1f} % for the rear cylinder" in said[0] and "instead of the 5 % that is set" in said[0]
    quiet = _analyze(tmp_path, (rear, front), {REAR: _flat(1.0), FRONT: _flat(1.0)}, name="quiet.mlg")
    assert not any("noisy all through" in n for n in quiet.notes)


# ---- small things ------------------------------------------------------------------------------------------------------------
def test_the_largest_change_is_printed_as_it_was_set(tmp_path):
    from ta.explain import summary_lines
    rear, front = synth.base_tables()
    res = _analyze(tmp_path, (rear, front), {REAR: _flat(1.2), FRONT: _flat(1.0)}, settings=Settings(max_change_pct=7.5))
    assert any("(7.5 %)" in line for line in summary_lines(res))


def test_an_unusable_setting_does_not_reset_the_others():
    saved = Settings(max_change_pct=10.0, min_seconds=2.0, cross_check=False).to_dict()
    saved["thin_share"] = 1.5                                           # not a share
    saved["steady_rpm"] = "fast"                                        # not a number
    dropped = []
    s = Settings.from_dict(saved, dropped)
    assert (s.max_change_pct, s.min_seconds, s.cross_check) == (10.0, 2.0, False)
    assert s.thin_share == Settings().thin_share and s.steady_rpm == Settings().steady_rpm
    assert sorted(dropped) == ["steady_rpm", "thin_share"] and not s.problems()
    # two values that are only wrong together: the later one gives way
    both = Settings().to_dict()
    both.update(lambda_min=1.7)
    again, lost = Settings.from_dict(both, dropped := []), dropped
    assert not again.problems() and lost == ["lambda_min"]
