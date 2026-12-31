package com.rusefi.ui.widgets.tune;

import com.rusefi.ini.reader.IniParsingException;
import com.rusefi.ui.widgets.tune.VeCellNeed.Look;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;

import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.RPM_BINS;
import static com.rusefi.ui.widgets.tune.VeTrimRide.FRONT;
import static com.rusefi.ui.widgets.tune.VeTrimRide.REAR;
import static org.junit.jupiter.api.Assertions.*;

/**
 * A learned trim that takes fuel out ("minus trim") in a session that keeps the ECU's suspend armed
 * ([tag:ve_keep_armed]). Live tuning's need F is the VE that is right without the trim ([tag:ve_trim_floor]), so a cell
 * whose VE is right by itself gets no richer VE, while the cylinder runs lean by the trim, and the ECU takes no trim
 * back before Stop. The clear of old trims ([tag:ve_trim_clear_loop_off]) sets such trims to 0: the VE stays right, at
 * high load the lean reading gets its fuel ([tag:ve_reversion_adds_fuel]), and below high load the same.
 * <p>
 * The tests named "recordOf" only pin what is next to it, a trim that adds fuel, so that it does not change unnoticed;
 * they say nothing about right or wrong. What makes a clear safe is tested in {@link VeTrimClearLoopOffTest}.
 */
class VeMinusTrimHighLoadTest {
    /**
     * Load breakpoints with two high-load rows (from 75 kPa), where lean readings are warned of: in the top one the ECU
     * gives no trim back by itself ({@link VeLiveSession#ecuRelearns}), in the one below it can.
     */
    private static final double[] LOADS = {40, 60, 80, 95};
    private static final int LIGHT = 0;
    private static final int PART_LOAD = 1;
    private static final int HIGH = 2;
    private static final int TOP = 3;
    private static final int COL = 2;
    private static final double SECONDS = 60;
    /** The steps {@link #hold} looks at the fuel in. */
    private static final double LOOK = 0.1;
    /**
     * The minus trims: up to a remove limit (ltft_maxRemove) of 15 %, and the largest the firmware can hold. At -25 %
     * a right cell reads 1.33 times its target, more than free air's limit on the other trigger.
     */
    private static final double[] MINUS = {-0.05, -0.125, -0.15, -0.25};
    /** The fuel counts as right within this. */
    private static final double RIGHT = 0.02;

    /** This trim in every cell of the high-load rows, or of the rows below them. */
    private static double[][] trims(double trim, boolean highLoad) {
        double[][] trims = new double[LOADS.length][RPM_BINS.length];
        for (int row = 0; row < trims.length; row++) {
            Arrays.fill(trims[row], row >= HIGH == highLoad ? trim : 0);
        }
        return trims;
    }

    /** {@link #dyno(VeLiveDyno.Truth, double[][], double[][])} whose whole table is off by the same share. */
    private static VeLiveDyno dyno(double off, double[][] rear, double[][] front) throws IniParsingException {
        return dyno((c, rpm, load) -> 1 + off, rear, front);
    }

    /**
     * An engine whose tune has closed loop, trim learning and "Suspend corrections after VE edits" on, with the limits
     * the tab ships with and its clear of old trims on.
     * @param truth the true VE over the table's: above 1 for a table that is lean by itself
     */
    private static VeLiveDyno dyno(VeLiveDyno.Truth truth, double[][] rear, double[][] front)
            throws IniParsingException {
        VeLiveDyno dyno = new VeLiveDyno(1, truth, 0.3, true, RPM_BINS, LOADS);
        dyno.limit(VeLimits.DEFAULTS);
        dyno.detector = true;
        dyno.closedLoop = true;
        dyno.learning = true;
        dyno.rescue = true;
        dyno.trims = new double[][][]{rear, front};
        return dyno;
    }

    /** What a hold measured, per cylinder. */
    private static final class Held {
        /** The fuel over what the engine needs, minus 1: the least and the most over the hold, and at its end. */
        final double[] least = {Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY};
        final double[] most = {Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY};
        final double[] end = new double[2];
        /** Seconds from the first look until the fuel was within {@link #RIGHT} for good, and until it was not lean. */
        final double[] rightAfter = new double[2];
        final double[] leanFor = new double[2];
        /** For how many seconds the fuel was rich by more than {@link #RIGHT}. */
        final double[] richSeconds = new double[2];
        /** The red card's guard found the cylinder lean at some moment, and at the last one. */
        final boolean[] warned = new boolean[2];
        final boolean[] warnedAtEnd = new boolean[2];
        /** The VE values the cell had, the one of Start first. */
        final List<List<Double>> ve = new ArrayList<>();
        final List<VeCellProposal> cell = new ArrayList<>();
        final VeLiveDyno dyno;
        private final double from;

        Held(VeLiveDyno dyno) {
            this.dyno = dyno;
            from = dyno.time;
        }

        void look(double rpm, double load) {
            for (int c = 0; c < 2; c++) {
                end[c] = dyno.pointError(c, rpm, load);
                least[c] = Math.min(least[c], end[c]);
                most[c] = Math.max(most[c], end[c]);
                rightAfter[c] = Math.abs(end[c]) > RIGHT + 1e-3 ? dyno.time - from : rightAfter[c];
                leanFor[c] = end[c] < -RIGHT - 1e-3 ? dyno.time - from : leanFor[c];
                richSeconds[c] += end[c] > RIGHT + 1e-3 ? LOOK : 0;
                warnedAtEnd[c] = dyno.guard.lean(c, dyno.newestFrame);
                warned[c] |= warnedAtEnd[c];
            }
        }

        /** Holds this point for these seconds, looking all the time. */
        void hold(double rpm, double load, double seconds) {
            for (double until = dyno.time + seconds; dyno.time < until - 1e-9; ) {
                dyno.run(t -> new double[]{rpm, load, 30, 0}, LOOK);
                look(rpm, load);
            }
        }

        String text() {
            return "end " + Arrays.toString(end) + " least " + Arrays.toString(least) + " most " + Arrays.toString(most)
                + " right after " + Arrays.toString(rightAfter) + " lean for " + Arrays.toString(leanFor) + " VE " + ve
                + " " + dyno.trimWrites.size() + " trim writes, " + dyno.writer.message();
        }
    }

    /**
     * The dyno at one cell, 3 s before Start and just started.
     * <p>
     * The suspend is armed already when the run begins, as it is for 20 s after any VE edit. On the real ECU a
     * high-load row has the trims as they were learned some time before: an engine waits for Start at idle, never at
     * high load, and from Start on the session keeps learning off. Without it the 3 s before Start are 3 s at the very
     * cell with closed loop and learning on, in which the simulated ECU takes most of the trim back, and nothing is left
     * to test ({@link #atTheCellWithLearningOnTheSimulatedEcuTakesTheTrimBackBeforeStart}).
     */
    private static VeLiveDyno started(VeLiveDyno dyno, int row) {
        dyno.suspendedUntil = VeLiveDyno.SUSPEND_SECONDS;
        dyno.run(dyno.holdOwn(row, COL), 3);
        dyno.startLive();
        return dyno;
    }

    /** A session of {@link #SECONDS} at one cell. */
    private static Held hold(double off, double trim, int row) throws IniParsingException {
        return hold(dyno(off, trims(trim, row >= HIGH), trims(trim, row >= HIGH)), row);
    }

    private static Held hold(VeLiveDyno dyno, int row) {
        Held held = new Held(started(dyno, row));
        held.hold(RPM_BINS[COL], LOADS[row], SECONDS);
        for (int c = 0; c < 2; c++) {
            held.ve.add(dyno.history()[c][row][COL]);
            held.cell.add(dyno.session.proposal(c, row, COL));
        }
        assertKept(dyno);
        return held;
    }

    /**
     * The session ran all the time and kept the suspend all the time, so nothing but a clear moved a trim since Start;
     * every clear wrote only 0 and only over a minus trim. The light-load row is left out: a ride starts there with
     * learning on, which goes on until the session's first keep-armed write.
     */
    private static void assertKept(VeLiveDyno dyno) {
        assertTrue(dyno.writer.active(), dyno.writer.message());
        assertFalse(dyno.keepArmedWrites.isEmpty());
        assertEquals(0, dyno.lapsedSeconds, 1e-9, "the suspend never ran out");
        boolean[][][] cleared = new boolean[2][LOADS.length][RPM_BINS.length];
        for (double[] write : dyno.trimWrites) {
            assertEquals(0, write[3], 0, "only ever 0");
            assertTrue(write[4] < VeLeanRescue.CLEAR_BELOW, "only over a minus trim: " + write[4]);
            cleared[(int) write[0] - 1][(int) write[1]][(int) write[2]] = true;
        }
        for (VeTrimClear.Record clear : dyno.clear.records()) {
            assertNull(clear.ended);
            assertEquals(clear.planned.size(), clear.cleared);
            assertEquals(Boolean.TRUE, clear.saved);
        }
        for (int c = 0; c < 2; c++) {
            for (int row = PART_LOAD; row < LOADS.length; row++) {
                for (int col = 0; col < RPM_BINS.length; col++) {
                    if (cleared[c][row][col]) {
                        assertEquals(0, dyno.trims[c][row][col], 0);
                    } else {
                        assertEquals(dyno.trimsAtStart[c][row][col], dyno.trims[c][row][col], 0,
                            "the ECU learned no trim since Start");
                    }
                }
            }
        }
    }

    /** No trim is below -0.5 % in the 4 x 4 block around the cell, cylinder by cylinder. */
    private static void assertBlockCleared(VeLiveDyno dyno, int row, String at) {
        for (int c = 0; c < 2; c++) {
            for (int r = Math.max(0, row - 1); r <= Math.min(LOADS.length - 1, row + 1); r++) {
                for (int col = COL - 1; col <= COL + 1; col++) {
                    assertTrue(dyno.trims[c][r][col] >= VeLeanRescue.CLEAR_BELOW, at + "row " + r + " column " + col
                        + ": " + dyno.trims[c][r][col]);
                }
            }
        }
    }

    private static String at(double off, double trim, int row) {
        return "table " + off + " trim " + trim + " at " + LOADS[row] + " kPa: ";
    }

    /** The cell's status in the target box. */
    private static String box(Held held, int table, int row) {
        VeTableCells cells = VeTestCells.of(held.dyno.session, VeLimits.DEFAULTS);
        return VeCockpit.cellStatus(cells.source(), table, row, COL).text;
    }

    /** No VE write for the whole hold, and the fuel off by the trim, no more and no less, at every moment of it. */
    private static void assertNothingWrittenAndOffByTheTrim(Held held, double trim, int row) {
        String at = at(0, trim, row);
        assertEquals(0, held.dyno.ecu.edits, at + held.text());
        assertEquals(0, held.dyno.session.writes, at);
        assertTrue(held.dyno.trimWrites.isEmpty(), at + "no trim is cleared");
        for (int c = 0; c < 2; c++) {
            assertEquals(1, held.ve.get(c).size(), at + held.text());
            assertEquals(trim, held.least[c], 1e-6, at + held.text());
            assertEquals(trim, held.most[c], 1e-6, at + held.text());
            assertEquals(1, held.cell.get(c).factor, 0.006, at + "F says that the VE is right");
            assertEquals(VeCellProposal.Status.WITHIN_DEADBAND, held.cell.get(c).status, at);
        }
    }

    /**
     * A right cell: the trims around it are cleared as soon as 2 s of frames show it lean, its VE is never written, and
     * from then on its fuel is right. At -25 % too.
     */
    @Test
    void aRightCellIsRightWithinThreeSecondsAndItsVeIsNeverWritten() throws IniParsingException {
        for (int row : new int[]{PART_LOAD, HIGH, TOP}) {
            for (double trim : MINUS) {
                Held held = hold(0, trim, row);
                String at = at(0, trim, row) + held.text();
                assertEquals(0, held.dyno.ecu.edits, at);
                assertBlockCleared(held.dyno, row, at);
                for (int c = 0; c < 2; c++) {
                    assertEquals(trim, held.least[c], 1e-6, at + "lean by the trim until then");
                    assertTrue(held.rightAfter[c] <= 2.5, at);
                    assertEquals(0, held.end[c], 1e-6, at);
                    assertEquals(0, held.most[c], 1e-6, at + "never rich");
                    assertEquals("Done - move on", box(held, c, row), at);
                    // The reading is 5, 14, 18 and 33 % lean: the last two are over the red card's 15 %.
                    assertEquals(row >= HIGH && trim <= -0.15, held.warned[c], at);
                    assertFalse(held.warnedAtEnd[c], at);
                }
            }
        }
    }

    /** What the comment at {@link #started} says about the simulated ECU: 3 s with learning on hide most of the trim. */
    @Test
    void atTheCellWithLearningOnTheSimulatedEcuTakesTheTrimBackBeforeStart() throws IniParsingException {
        VeLiveDyno dyno = dyno(0, trims(-0.125, true), trims(-0.125, true));
        dyno.run(dyno.holdOwn(HIGH, COL), 3);
        for (int c = 0; c < 2; c++) {
            assertEquals(-0.04, dyno.trims[c][HIGH][COL], 0.02);
            assertEquals(-0.125, dyno.trims[c][TOP][COL], 1e-9, "a cell the engine was not at");
        }
    }

    /** A cell too lean by itself gets the fuel its VE lacks by one VE write, and what the trim takes by the clear. */
    @Test
    void aLeanCellGetsItsFuelByOneVeWriteAndTheTrimIsCleared() throws IniParsingException {
        for (int row : new int[]{PART_LOAD, HIGH, TOP}) {
            for (double trim : MINUS) {
                for (double off : new double[]{0.03, 0.06}) {
                    Held held = hold(off, trim, row);
                    String at = at(off, trim, row) + held.text();
                    assertEquals(1, held.dyno.session.writes, at);
                    assertBlockCleared(held.dyno, row, at);
                    for (int c = 0; c < 2; c++) {
                        assertEquals(2, held.ve.get(c).size(), at);
                        assertEquals(1 + off, held.ve.get(c).get(1) / held.ve.get(c).get(0), 0.002, at);
                        assertTrue(held.rightAfter[c] <= 2.5, at);
                        assertEquals(0, held.end[c], 0.002, at);
                        assertTrue(held.most[c] <= 0.002, at + "never rich");
                        assertEquals("Done - move on", box(held, c, row), at);
                    }
                }
            }
        }
    }

    /**
     * A cell too rich by itself: once its minus trims are cleared it runs rich by what its VE has too much, for as long
     * as live tuning needs to take that out, about a second. With a trim of -5 % the VE first goes one step ahead of the
     * trim ([tag:ve_trim_floor]); the cylinder then reads lean by that step, so the trims are cleared all the same, and
     * the VE follows to the right value.
     */
    @Test
    void aRichCellEndsRightAndIsRichForAMomentAfterTheClear() throws IniParsingException {
        for (int row : new int[]{PART_LOAD, HIGH, TOP}) {
            for (double trim : MINUS) {
                for (double off : new double[]{-0.04, -0.08}) {
                    Held held = hold(off, trim, row);
                    String at = at(off, trim, row) + held.text();
                    assertBlockCleared(held.dyno, row, at);
                    for (int c = 0; c < 2; c++) {
                        List<Double> ve = held.ve.get(c);
                        assertEquals(1 + off, ve.get(ve.size() - 1) / ve.get(0), 0.003, at);
                        assertEquals(0, held.end[c], 0.003, at);
                        assertTrue(held.most[c] <= 1 / (1 + off) - 1 + 1e-6, at + "never richer than its VE is");
                        assertTrue(held.rightAfter[c] <= 5, at);
                        assertTrue(held.rightAfter[c] - held.leanFor[c] <= (trim == -0.05 ? 5 : 1), at);
                        assertEquals("Done - move on", box(held, c, row), at);
                    }
                }
            }
        }
    }

    /**
     * The setting "Clear old ECU trims that starve a lean cylinder" off: no trim is written, and the right cell stays
     * lean by its trim. {@link #withTheSettingOffTheTabNamesTheTrim} has what the tab says then.
     */
    @Test
    void withTheSettingOffNoTrimIsWrittenAndTheCellStaysLeanByIt() throws IniParsingException {
        for (int row : new int[]{PART_LOAD, HIGH, TOP}) {
            VeLiveDyno dyno = dyno(0, trims(-0.15, row >= HIGH), trims(-0.15, row >= HIGH));
            dyno.rescueSetting = false;
            Held held = hold(dyno, row);
            assertNothingWrittenAndOffByTheTrim(held, -0.15, row);
        }
    }

    /** The high-load cells of {@link #ride}, {row, col}: each is beside the one before it, and the round closes. */
    private static final int[][] RIDDEN = {{HIGH, 1}, {TOP, 1}, {TOP, 2}, {TOP, 3}, {HIGH, 3}, {HIGH, 2}};
    private static final double HOLD = 5;
    private static final double SWEEP = 1.5;
    private static final double ROUND = RIDDEN.length * (HOLD + SWEEP);
    /** Seconds at light load before the ride: 3 before Start and 2 after it. */
    private static final double BEFORE = 5;

    /**
     * Both cylinders over {@link #RIDDEN}, twice, with these trims on the high-load cells. Here the
     * suspend is not armed before Start: the engine waits for Start at light load with closed loop and learning on, as
     * on the dyno, which leaves the trims of the high-load cells as they are.
     * @param from the seconds of the ride from which on {@link Held} looks at the fuel
     */
    private static Held ride(double off, double rear, double front, double from) throws IniParsingException {
        VeLiveDyno dyno = dyno(off, trims(rear, true), trims(front, true));
        VeLiveDyno.Scenario light = dyno.holdOwn(LIGHT, 1);
        dyno.run(light, 3);
        dyno.startLive();
        dyno.run(light, BEFORE - 3);
        VeLiveDyno.Scenario ride = t -> {
            double at = (t - BEFORE) % ROUND;
            int index = Math.min(RIDDEN.length - 1, (int) (at / (HOLD + SWEEP)));
            int[] here = RIDDEN[index];
            int[] next = RIDDEN[(index + 1) % RIDDEN.length];
            double share = Math.min(1, Math.max(0, at - index * (HOLD + SWEEP) - HOLD) / SWEEP);
            return new double[]{RPM_BINS[here[1]] + share * (RPM_BINS[next[1]] - RPM_BINS[here[1]]),
                LOADS[here[0]] + share * (LOADS[next[0]] - LOADS[here[0]]), 30, 0};
        };
        Held held = new Held(dyno);
        while (dyno.time < BEFORE + 2 * ROUND - LOOK) {
            dyno.run(ride, LOOK);
            double[] point = ride.at(dyno.time);
            if (dyno.time >= BEFORE + from) {
                held.look(point[0], point[1]);
            }
        }
        assertKept(dyno);
        return held;
    }

    /**
     * Every cell right by itself, both cylinders with minus trims of their own: no VE is written, and in the first round
     * already each cylinder is right from the third cell on; the second round is right everywhere.
     */
    @Test
    void aRideOverRightCellsPutsBothCylindersOnTargetWithoutAVeWrite() throws IniParsingException {
        for (double front : new double[]{0, -0.15}) {
            Held all = ride(0, -0.125, front, 0);
            assertEquals(0, all.dyno.ecu.edits, all.text());
            assertTrue(all.rightAfter[REAR] <= 2 * (HOLD + SWEEP) + 2.5, all.text());
            assertTrue(all.rightAfter[FRONT] <= 2 * (HOLD + SWEEP) + 2.5, all.text());
            assertTrue(all.most[REAR] <= 1e-6 && all.most[FRONT] <= 1e-6, all.text());
            Held second = ride(0, -0.125, front, ROUND);
            for (int c = 0; c < 2; c++) {
                assertEquals(0, second.least[c], 0.005, second.text());
                assertEquals(0, second.most[c], 0.005, second.text());
                for (int[] cell : RIDDEN) {
                    assertEquals(VeCellProposal.Status.WITHIN_DEADBAND,
                        second.dyno.session.proposal(c, cell[0], cell[1]).status,
                        "cylinder " + c + " cell " + Arrays.toString(cell));
                }
            }
        }
    }

    /** Both tables 5 % lean, the rear with minus trims on top: both are on target in the second round. */
    @Test
    void aRideOverLeanCellsPutsBothCylindersOnTarget() throws IniParsingException {
        Held held = ride(0.05, -0.125, 0, ROUND);
        for (int c = 0; c < 2; c++) {
            assertEquals(0, held.least[c], 0.01, held.text());
            assertEquals(0, held.most[c], 0.01, held.text());
            for (int[] cell : RIDDEN) {
                String at = "cell " + Arrays.toString(cell) + " cylinder " + c;
                assertTrue(held.dyno.history()[c][cell[0]][cell[1]].size() > 1, at + ": the VE was written");
                assertEquals(0, held.dyno.cellError(c, cell[0], cell[1]), 0.01, at);
            }
        }
    }

    /**
     * What the clear costs: the cells of the next RPM column are rich by themselves, and their minus trim is right for
     * them. The clear at the first cell takes those trims too, so the next cell is rich by what its VE has too much when
     * the engine gets there, until live tuning has taken that out: a little over two seconds.
     */
    @Test
    void aNeighbourWhoseMinusTrimWasRightIsRichUntilItsVeFollows() throws IniParsingException {
        double[] trims = {-0.05, -0.125, -0.15};
        for (double trim : trims) {
            double next = RPM_BINS[COL + 1];
            VeLiveDyno dyno = started(dyno((c, rpm, load) -> 1 + trim * Math.min(1, Math.max(0,
                (rpm - RPM_BINS[COL]) / (next - RPM_BINS[COL]))), trims(trim, true), trims(trim, true)), HIGH);
            Held first = new Held(dyno);
            first.hold(RPM_BINS[COL], LOADS[HIGH], 30);
            Held there = new Held(dyno);
            there.hold(next, LOADS[HIGH], 30);
            for (int c = 0; c < 2; c++) {
                String at = "trim " + trim + ": " + there.text();
                assertEquals(0, first.end[c], 1e-6, at);
                assertEquals(1 / (1 + trim) - 1, there.most[c], 1e-3, at);
                assertTrue(there.rightAfter[c] <= 3, at);
                assertTrue(there.least[c] >= -0.003, at + "never lean");
                assertEquals(0, there.end[c], 0.003, at);
            }
            assertKept(dyno);
        }
    }

    /**
     * After Stop closed loop and trim learning come back: the fuel without them (VE and long-term trim) stays right, and
     * the ECU learns no new minus trim, at a right cell and at one whose VE live tuning changed.
     */
    @Test
    void afterStopTheFuelStaysRightAndNoMinusTrimComesBack() throws IniParsingException {
        for (double off : new double[]{0, 0.06, -0.08}) {
            VeLiveDyno dyno = started(dyno(off, trims(-0.125, true), trims(-0.125, true)), HIGH);
            dyno.run(dyno.holdOwn(HIGH, COL), 40);
            assertKept(dyno);
            dyno.writer.stop("Stopped.");
            Held held = new Held(dyno);
            held.hold(RPM_BINS[COL], LOADS[HIGH], 140);
            assertFalse(dyno.suspended());
            for (int c = 0; c < 2; c++) {
                assertEquals(0, held.least[c], 0.005, "table " + off + ": " + held.text());
                assertEquals(0, held.most[c], 0.005, "table " + off + ": " + held.text());
                assertEquals(0, dyno.trims[c][HIGH][COL], 0.005, "table " + off);
            }
        }
    }

    /**
     * A minus trim that was right: the fuel is right and the VE rich by the trim. The tab takes its one step ahead of the
     * trim ([tag:ve_trim_floor]: 2 % at high load, 5 % below), which makes the cylinder lean by that step and so sets off
     * the clear itself. The cell is then rich by the trim less the step, for the second or so until its VE follows.
     */
    @Test
    void aTrimThatWasRightIsClearedByTheTabsOwnStepAndTheCellIsRichForAMoment() throws IniParsingException {
        for (int row : new int[]{PART_LOAD, HIGH, TOP}) {
            double step = row >= HIGH ? VeTrimFloor.STEP_AHEAD_HIGH_LOAD : VeTrimFloor.STEP_AHEAD;
            for (double trim : new double[]{-0.05, -0.125, -0.15}) {
                Held held = hold(trim, trim, row);
                String at = at(trim, trim, row) + held.text();
                for (int c = 0; c < 2; c++) {
                    assertEquals(-step, held.least[c], 0.002, at);
                    // The VE is rounded up to the table's grid.
                    assertEquals((1 - step) / (1 + trim) - 1, held.most[c], 0.003, at);
                    assertTrue(held.richSeconds[c] <= 1.6, at + Arrays.toString(held.richSeconds));
                    assertTrue(held.rightAfter[c] <= 5, at);
                    assertEquals(0, held.end[c], 0.005, at);
                    assertEquals(0, held.dyno.trims[c][row][COL], 0, at);
                    assertEquals("Done - move on", box(held, c, row), at);
                }
            }
        }
    }

    /** A second session after the first, with a ride at light load between them: right from its first moment on. */
    @Test
    void aSecondStartFindsTheFuelRight() throws IniParsingException {
        VeLiveDyno dyno = started(dyno(0, trims(-0.125, true), trims(-0.125, true)), HIGH);
        dyno.run(dyno.holdOwn(HIGH, COL), 30);
        dyno.writer.stop("Stopped.");
        dyno.run(dyno.holdOwn(LIGHT, 1), 60);
        int cleared = dyno.trimWrites.size();
        dyno.startLive();
        dyno.run(dyno.holdOwn(LIGHT, 1), 3);
        Held held = new Held(dyno);
        held.hold(RPM_BINS[COL], LOADS[HIGH], 30);
        assertEquals(0, dyno.ecu.edits, held.text());
        assertEquals(cleared, dyno.trimWrites.size(), "nothing left to clear");
        for (int c = 0; c < 2; c++) {
            assertEquals(0, held.least[c], 0.005, held.text());
            assertEquals(0, held.most[c], 0.005, held.text());
        }
    }

    /**
     * Restore starting VE after a session that cleared trims, with no trim moved: the ECU runs the VE of Start without
     * the trims that took fuel out, so no cell gets less fuel than at Start.
     */
    @Test
    void restoreStartingVeAfterAClearIsNeverLeanerThanAtStart() throws IniParsingException {
        for (double off : new double[]{0, 0.06, -0.08}) {
            VeLiveDyno dyno = dyno(off, trims(-0.125, true), trims(-0.125, true));
            double[][][] atStart = new double[2][LOADS.length][RPM_BINS.length];
            for (int c = 0; c < 2; c++) {
                for (int row = 0; row < LOADS.length; row++) {
                    for (int col = 0; col < RPM_BINS.length; col++) {
                        atStart[c][row][col] = dyno.pointError(c, RPM_BINS[col], LOADS[row]);
                    }
                }
            }
            started(dyno, HIGH);
            dyno.run(dyno.holdOwn(HIGH, COL), 30);
            dyno.writer.stop("Stopped.");
            if (off != 0) {
                assertTrue(dyno.writer.restore(dyno.time));
                // Before the suspend runs out: the ECU has learned nothing since.
                dyno.run(dyno.holdOwn(HIGH, COL), 5);
            }
            for (int c = 0; c < 2; c++) {
                for (int row = PART_LOAD; row < LOADS.length; row++) {
                    for (int col = 0; col < RPM_BINS.length; col++) {
                        assertTrue(dyno.pointError(c, RPM_BINS[col], LOADS[row]) >= atStart[c][row][col] - 1e-6,
                            "table " + off + " row " + row + " column " + col);
                    }
                }
                assertEquals(1 / (1 + off) - 1, dyno.pointError(c, RPM_BINS[COL], LOADS[HIGH]), 1e-3, "the VE of Start");
            }
        }
    }

    /** Apply after a session that cleared trims: it has nothing to move into the cell and leaves its VE right. */
    @Test
    void applyAfterAClearLeavesTheCellRight() throws IniParsingException {
        for (double off : new double[]{0, 0.06, -0.08}) {
            VeLiveDyno dyno = started(dyno(off, trims(-0.125, true), trims(-0.125, true)), HIGH);
            dyno.run(dyno.holdOwn(HIGH, COL), 30);
            dyno.writer.stop("Stopped.");
            for (boolean fold : new boolean[]{false, true}) {
                VeApplyPlan plan = new VeApplyPlan(dyno.ecu.ram, dyno.tunes, dyno.trims, new boolean[]{true, true},
                    VeLimits.DEFAULTS, fold, 0.15);
                com.opensr5.ConfigurationImage image = dyno.ecu.ram.clone();
                plan.write(image);
                for (int c = 0; c < 2; c++) {
                    assertEquals(dyno.trueVe(c, RPM_BINS[COL], LOADS[HIGH]), dyno.tunes.get(c).readVe(image, HIGH, COL),
                        0.2, "table " + off + " fold " + fold);
                }
            }
        }
    }

    /**
     * Only a record of what a trim that adds fuel does, at high load and below: a right cell gets no write and stays
     * rich by the trim; a lean and a rich one get the VE that is right by itself and end rich by the trim.
     */
    @Test
    void recordOfAPlusTrimTheCellEndsRichByTheTrim() throws IniParsingException {
        for (int row : new int[]{PART_LOAD, HIGH, TOP}) {
            for (double trim : new double[]{0.05, 0.10}) {
                Held right = hold(0, trim, row);
                assertNothingWrittenAndOffByTheTrim(right, trim, row);
                for (int c = 0; c < 2; c++) {
                    assertEquals("Done - move on", box(right, c, row), at(0, trim, row));
                }
                for (double off : new double[]{0.06, -0.08}) {
                    Held held = hold(off, trim, row);
                    String at = at(off, trim, row) + held.text();
                    assertEquals(1, held.dyno.session.writes, at);
                    assertTrue(held.dyno.trimWrites.isEmpty(), at);
                    for (int c = 0; c < 2; c++) {
                        assertEquals(trim, held.end[c], 0.002, at);
                        assertEquals("Done - move on", box(held, c, row), at);
                    }
                }
            }
        }
    }

    // --- The tab as the operator sees it ---

    /** The high-load cell of the pane's small tables: 4000 rpm, 90 kPa. */
    private static final int PANE_HIGH = 3;
    private static final int PANE_COL = 3;
    /** A cell below high load that is right by itself: 5000 rpm, 50 kPa. */
    private static final int PANE_PART_LOAD = 1;
    private static final int PANE_PART_LOAD_COL = 4;

    /**
     * The pane in a kept session on an engine whose VE is right in this cell: the rear's trims are {@code rearTrim} and
     * the front has none. The engine idles at Start, then holds the cell for 30 s.
     * @param judge gets what the cards say over the first 5 s and over the 25 s after them, each text once
     */
    private static void pane(double rearTrim, int row, int col, PaneJudge judge, VeTrimRide.With... with)
            throws Exception, IniParsingException {
        pane(rearTrim, row, col, ride -> { }, judge, with);
    }

    /** @param before what is different on this ECU, before Start */
    private static void pane(double rearTrim, int row, int col, Consumer<VeTrimRide> before, PaneJudge judge,
                             VeTrimRide.With... with) throws Exception, IniParsingException {
        List<VeTrimRide.With> all = new ArrayList<>(Arrays.asList(with));
        all.add(VeTrimRide.With.LEARNING);
        VeTrimRide.on(0, 2, ride -> {
            ride.rig.ecu.trims = new double[][][]{VeAutotuneTestModel.trims(rearTrim), VeAutotuneTestModel.trims(0)};
            ride.rig.ecu.keepArmedTaken = () -> { };
            before.accept(ride);
            ride.start();
            List<List<String>> first = cards(ride, row, col, 5);
            List<List<String>> then = cards(ride, row, col, 25);
            ride.upToDate();
            ride.rig.pane.showCockpit();
            assertTrue(ride.rig.pane.liveActive(), ride.rig.pane.liveState.getText());
            assertTrue(ride.rig.ecu.keepArmedWrites >= 5, "the session keeps the suspend");
            assertEquals((ride.rig.ecu.readWorks ? "" : "Trims not read for 30 s while fuel is added: none is taken out "
                + "until they are. ") + "Live tuning: 0 cells changed. Accel enrichment, closed loop and trim learning "
                + "stay off until about 20 s after Stop: open the throttle gently.", ride.rig.pane.liveState.getText());
            assertEquals(0, ride.rig.ecu.edits, "no VE write");
            assertEquals(VeAutotuneTestModel.REAR_VE, ride.ve(REAR, row, col), 1e-9);
            assertEquals(Look.DONE, ride.look(REAR, row, col));
            assertEquals("2 done, 0 still off", ride.counts());
            judge.of(ride, first, then);
        }, all.toArray(new VeTrimRide.With[0]));
    }

    private interface PaneJudge {
        void of(VeTrimRide ride, List<List<String>> first, List<List<String>> then);
    }

    /** What each cylinder's card says while the engine holds the cell for these seconds. */
    private static List<List<String>> cards(VeTrimRide ride, int row, int col, double seconds) {
        List<List<String>> cards = Arrays.asList(new ArrayList<>(), new ArrayList<>());
        for (int i = 0; i < Math.round(seconds / VeAutotunePane.TEST_FRAME_SECONDS); i++) {
            ride.hold(row, col, VeAutotunePane.TEST_FRAME_SECONDS);
            ride.rig.pane.showStatus();
            for (int table = 0; table < 2; table++) {
                String card = ride.rig.pane.statusStrip.textForUnitTest(table);
                if (!cards.get(table).contains(card)) {
                    cards.get(table).add(card);
                }
            }
        }
        return cards;
    }

    private static List<String> boxes(VeTrimRide ride) {
        List<String> boxes = new ArrayList<>();
        for (VeCellTarget.Target box : ride.rig.pane.cockpit.target.targets()) {
            boxes.add(box.status + ": " + box.detail);
        }
        return boxes;
    }

    /** Details, the part about the clear of old trims. */
    private static String clearDetails(VeTrimRide ride) {
        String details = ride.rig.pane.detailsText();
        return details.substring(details.indexOf("\n" + VeSettingsSection.RESCUE_TEXT));
    }

    /**
     * The clear on the screen, in a kept session on an INI with the channels it needs: the card is on target from a few
     * seconds on, the box says done, the line says what was cleared and why, and no VE was written. At -15 % the red
     * card says "adding fuel" until then, which is true.
     */
    @Test
    void theTabClearsTheTrimsAndTheCardIsOnTarget() throws Exception, IniParsingException {
        double[] trims = {-0.05, -0.125, -0.15, -0.25};
        String[] largest = {"-5", "-12", "-15", "-25"};
        String[] lean = {"5.3", "14", "18", "33"};
        for (int i = 0; i < trims.length; i++) {
            int n = i;
            pane(trims[n], PANE_HIGH, PANE_COL, (ride, first, then) -> {
                assertEquals(trims[n] <= -0.15, first.get(REAR).contains(VeAutotunePane.LEAN_ADDING),
                    first.toString());
                assertFalse(first.get(REAR).contains(VeAutotunePane.LEAN_NO_MORE), first.toString());
                assertEquals(Collections.singletonList("on target, learning"), then.get(REAR));
                assertEquals(Collections.singletonList("on target, learning"), then.get(FRONT));
                assertEquals(Collections.singletonList("Both done - move on: Average on target · band ± 2 %"),
                    boxes(ride));
                assertEquals(0, ride.rig.ecu.trims[REAR][PANE_HIGH][PANE_COL], 0);
                assertEquals(9, ride.rig.ecu.trimWrites.size(), "the block, clipped at the table's edges");
                assertEquals("Rear: cleared 9 old ECU trims near 4000 rpm, 90 kPa (largest " + largest[n] + " %); the "
                    + "cylinder read " + lean[n] + " % lean there. This only adds fuel; nothing to do. The ECU was asked "
                    + "to save them.", ride.rig.pane.trimClearState.getText());
                String details = clearDetails(ride);
                assertTrue(details.contains("\n  " + VeLiveWindow.CLEAR_ON_KEPT + "\n  Cuts it waits for: "), details);
                assertTrue(details.contains("Rear near 4000 rpm, 90 kPa: read " + lean[n] + " % lean; 9 trims below "
                    + "-0.5 % (largest " + largest[n] + " %), 9 written; read back: 9 cleared; save asked for. Now: 9 of "
                    + "9 still at 0 or above -0.5 %."), details);
                assertTrue(ride.rig.windowText.contains(VeLiveWindow.CLEARS_TRIMS_LOOP_OFF), ride.rig.windowText);
                assertTrue(ride.rig.windowText.contains(VeLiveWindow.TRIMS_KEPT_CLEARED), ride.rig.windowText);
                ride.stop();
                String after = ride.rig.pane.liveState.getText();
                assertTrue(after.contains("no cell changed. " + VeAutotunePane.ONLY_TRIMS_CLEARED.trim()), after);
                assertFalse(after.contains("Nothing was changed"), after);
            }, VeTrimRide.With.RESCUE);
        }
    }

    /** What the tab says of a trim that no clear can take away: the card, its hover text and the box name it. */
    private static void assertNamesTheTrim(VeTrimRide ride, List<List<String>> cards, String card, String trim) {
        assertEquals(Collections.singletonList(card), cards.get(REAR));
        assertEquals(Collections.singletonList("on target, learning"), cards.get(FRONT));
        assertTrue(ride.rig.ecu.trimWrites.isEmpty(), "no trim is cleared");
        assertEquals(Collections.singletonList("Trim " + trim + " % holds it - Move trims: Average on target · band "
            + "± 2 % · ECU trim " + trim + " %"), boxes(ride));
        ride.stop();
        String after = ride.rig.pane.liveState.getText();
        assertTrue(after.contains("Nothing was changed."), after);
        assertFalse(after.contains(VeAutotunePane.ONLY_TRIMS_CLEARED), after);
    }

    private static void assertRedCardNamesTheTrim(VeTrimRide ride, String amount) {
        VeStatus.Line card = ride.rig.pane.cylinderLine(REAR);
        assertEquals(VeStatus.Level.DANGER, card.level);
        assertEquals(VeAutotunePane.LEAN_NO_MORE, card.text);
        assertEquals("LEAN at high load and no more fuel here (the ECU's learned trim takes " + amount + " % out here). "
            + "End the pull now.", card.detail);
    }

    /** With the setting off no fuel is coming, and the tab does not say so: it names the trim. */
    @Test
    void withTheSettingOffTheTabNamesTheTrim() throws Exception, IniParsingException {
        pane(-0.15, PANE_HIGH, PANE_COL, (ride, first, then) -> {
            assertFalse(first.get(REAR).contains(VeAutotunePane.LEAN_ADDING), first.toString());
            assertRedCardNamesTheTrim(ride, "15");
            assertTrue(clearDetails(ride).contains("\n  Off: the setting is off.\n"), clearDetails(ride));
            assertFalse(ride.rig.windowText.contains(VeLiveWindow.CLEARS_TRIMS_LOOP_OFF), ride.rig.windowText);
            assertTrue(ride.rig.windowText.contains(VeLiveWindow.TRIMS_KEPT), ride.rig.windowText);
            assertNamesTheTrim(ride, then, VeAutotunePane.LEAN_NO_MORE, "-15");
        }, VeTrimRide.With.RESCUE, VeTrimRide.With.RESCUE_OFF);
        pane(-0.125, PANE_HIGH, PANE_COL, (ride, first, then) ->
            assertNamesTheTrim(ride, then, "14 % lean, learning", "-13"),
            VeTrimRide.With.RESCUE, VeTrimRide.With.RESCUE_OFF);
    }

    /** The same on an INI without the channels the clear needs, and below high load, where no card is red. */
    @Test
    void onAnIniWithoutTheChannelsTheTabNamesTheTrim() throws Exception, IniParsingException {
        pane(-0.15, PANE_HIGH, PANE_COL, (ride, first, then) -> {
            assertFalse(first.get(REAR).contains(VeAutotunePane.LEAN_ADDING), first.toString());
            assertRedCardNamesTheTrim(ride, "15");
            assertTrue(clearDetails(ride).contains("\n  Off: the INI does not report " + VeLeanRescue.CORRECTION_STATE),
                clearDetails(ride));
            assertNamesTheTrim(ride, then, VeAutotunePane.LEAN_NO_MORE, "-15");
        });
        pane(-0.05, PANE_HIGH, PANE_COL, (ride, first, then) ->
            assertNamesTheTrim(ride, then, "5 % lean, learning", "-5"));
        pane(-0.15, PANE_PART_LOAD, PANE_PART_LOAD_COL, (ride, first, then) ->
            assertNamesTheTrim(ride, then, "18 % lean, learning", "-15"));
    }

    /**
     * An ECU that takes no trim write, one whose trims cannot be read, and a VE override: the red card says "adding
     * fuel" at most until the first clear has failed, then it names the trim.
     */
    @Test
    void whereNoClearCanRunTheRedCardNamesTheTrim() throws Exception, IniParsingException {
        pane(-0.15, PANE_HIGH, PANE_COL, ride -> {
            ride.rig.ecu.trimWritesHold = false;
            ride.rig.ecu.trimWritesAnswer = false;
        }, (ride, first, then) -> {
            assertRedCardNamesTheTrim(ride, "15");
            assertEquals(Collections.singletonList(VeAutotunePane.LEAN_NO_MORE), then.get(REAR));
            assertTrue(clearDetails(ride).contains("\n  Off until the next Start: "), clearDetails(ride));
            assertTrue(boxes(ride).get(0).startsWith("Trim -15 % holds it - Move trims: "), boxes(ride).toString());
        }, VeTrimRide.With.RESCUE);
        pane(-0.15, PANE_HIGH, PANE_COL, ride -> ride.rig.ecu.readWorks = false, (ride, first, then) -> {
            assertRedCardNamesTheTrim(ride, "15");
            assertEquals(Collections.singletonList(VeAutotunePane.LEAN_NO_MORE), then.get(REAR));
            assertTrue(ride.rig.ecu.trimWrites.isEmpty());
        }, VeTrimRide.With.RESCUE);
        pane(-0.15, PANE_HIGH, PANE_COL, (ride, first, then) -> {
            assertFalse(first.get(REAR).contains(VeAutotunePane.LEAN_ADDING), first.toString());
            assertRedCardNamesTheTrim(ride, "15");
            assertEquals(Collections.singletonList(VeAutotunePane.LEAN_NO_MORE), then.get(REAR));
            assertTrue(ride.rig.ecu.trimWrites.isEmpty());
            // Move trims refuses a VE override, so the box does not send there.
            assertEquals(Collections.singletonList("Trim -15 % holds it - move on: Average on target · band ± 2 %"),
                boxes(ride));
        }, VeTrimRide.With.RESCUE, VeTrimRide.With.OTHER_LOAD);
    }

    /**
     * No clear can run, and a cell that was right for 30 s reads 15 % leaner by its VE. Its richer write comes once its
     * average has followed, so the red card says "adding fuel" until then: the trim is not what makes it lean.
     */
    @Test
    void aLeanReadingThatTheTrimDoesNotExplainSaysAddingFuel() throws Exception, IniParsingException {
        for (double trim : new double[]{-0.025, -0.05, -0.125}) {
            VeTrimRide.on(0, 2, ride -> {
                ride.rig.ecu.trims = new double[][][]{VeAutotuneTestModel.trims(trim), VeAutotuneTestModel.trims(0)};
                ride.rig.ecu.keepArmedTaken = () -> { };
                ride.start();
                ride.hold(PANE_HIGH, PANE_COL, 30);
                double before = ride.ve(REAR, PANE_HIGH, PANE_COL);
                List<String> red = redTexts(ride, 40, () -> 1.15, () -> ride.ve(REAR, PANE_HIGH, PANE_COL) > before);
                assertEquals(Collections.singletonList(VeAutotunePane.LEAN_ADDING), red, "trim " + trim);
                assertTrue(ride.ve(REAR, PANE_HIGH, PANE_COL) > 1.05 * before,
                    before + " -> " + ride.ve(REAR, PANE_HIGH, PANE_COL));
                assertTrue(ride.rig.ecu.trimWrites.isEmpty());
            }, VeTrimRide.With.LEARNING, VeTrimRide.With.RESCUE, VeTrimRide.With.RESCUE_OFF);
        }
    }

    /**
     * The rear's red card texts while the engine holds the cell, a text again only after another one.
     *
     * @param reads how lean the cylinder reads by its VE, asked for each frame
     * @param end stops before the time is over
     */
    private static List<String> redTexts(VeTrimRide ride, double seconds, DoubleSupplier reads, BooleanSupplier end) {
        List<String> red = new ArrayList<>();
        long frames = Math.round(seconds / VeAutotunePane.TEST_FRAME_SECONDS);
        for (int i = 0; i < frames && !end.getAsBoolean(); i++) {
            ride.reads = reads.getAsDouble();
            ride.hold(PANE_HIGH, PANE_COL, VeAutotunePane.TEST_FRAME_SECONDS);
            VeStatus.Line card = ride.rig.pane.leanWarning(REAR);
            if (card != null && !end.getAsBoolean() && (red.isEmpty() || !red.get(red.size() - 1).equals(card.text))) {
                red.add(card.text);
            }
        }
        return red;
    }

    /** A right cell under a trim that stays, with readings that scatter by 3 %: the red card keeps its words. */
    @Test
    void theRedCardNamesTheTrimWithoutFlicker() throws Exception, IniParsingException {
        for (int seed = 1; seed <= 5; seed++) {
            Random random = new Random(seed);
            VeTrimRide.on(0, 2, ride -> {
                ride.rig.ecu.trims = new double[][][]{VeAutotuneTestModel.trims(-0.15), VeAutotuneTestModel.trims(0)};
                ride.rig.ecu.keepArmedTaken = () -> { };
                ride.start();
                List<String> red = redTexts(ride, 33, () -> 1 + 0.03 * random.nextGaussian(), () -> false);
                assertTrue(red.size() <= 2, red.toString());
                assertEquals(VeAutotunePane.LEAN_NO_MORE, red.get(red.size() - 1));
            }, VeTrimRide.With.LEARNING, VeTrimRide.With.RESCUE, VeTrimRide.With.RESCUE_OFF);
        }
    }

    /**
     * No clear can run, the VE is a little lean on top of the trim, and the acceleration enrichment of a long pull
     * keeps the readings from teaching: nothing is written for 40 s, and the red card keeps its words although the
     * readings scatter by 3 %.
     */
    @Test
    void aVeThatIsALittleLeanTooDoesNotFlipTheRedCardsWords() throws Exception, IniParsingException {
        for (double trim : new double[]{-0.125, -0.15}) {
            for (double lean : new double[]{1.03, 1.04, 1.05}) {
                for (int seed = 1; seed <= 3; seed++) {
                    Random random = new Random(seed);
                    String at = "trim " + trim + ", " + lean + ", seed " + seed + ": ";
                    noClear(trim, ride -> {
                        ride.channels.put("tpsAccelFuel", 1.0);
                        List<String> red = redTexts(ride, 40, () -> lean + 0.03 * random.nextGaussian(), () -> false);
                        assertEquals(0, ride.rig.ecu.edits, at + "no VE write");
                        assertFalse(red.isEmpty(), at);
                        assertTrue(red.size() <= 4, at + red.size() + " texts in 40 s: " + red);
                    });
                }
            }
        }
    }

    /** A live session on an ECU with this trim in the rear cylinder's cells, which no clear takes away. */
    private static void noClear(double trim, VeTrimRide.Body body) throws Exception, IniParsingException {
        VeTrimRide.on(0, 2, ride -> {
            ride.rig.ecu.trims = new double[][][]{VeAutotuneTestModel.trims(trim), VeAutotuneTestModel.trims(0)};
            ride.rig.ecu.keepArmedTaken = () -> { };
            ride.start();
            body.run(ride);
        }, VeTrimRide.With.LEARNING, VeTrimRide.With.RESCUE, VeTrimRide.With.RESCUE_OFF);
    }

    /** The tune's fuel for the air's temperature, as every frame shows it from now on. */
    private static void airCorrection(VeTrimRide ride, double iat) {
        ride.channels.put(VeMapChannels.IAT_COEFFICIENT, iat);
        ride.channels.put("totalFuelCorrection", iat);
    }

    /**
     * [tag:ve_effective_target] Whether the VE is right without the trim goes by the target live tuning aims at. Where
     * the air's temperature takes fuel out (IAT 0.95, 0.90) a right cell reads 5 and 11 % over the target table without the
     * trim, and no fuel is coming for it.
     */
    @Test
    void anIatCorrectionThatTakesFuelOutPromisesNoFuelToARightCell() throws Exception, IniParsingException {
        for (double iat : new double[]{0.95, 0.90}) {
            noClear(-0.15, ride -> {
                airCorrection(ride, iat);
                List<String> red = redTexts(ride, 30, () -> 1 / iat, () -> false);
                assertEquals(0, ride.rig.ecu.edits, "right: no VE write");
                assertEquals(Collections.singletonList(VeAutotunePane.LEAN_NO_MORE), red, "IAT " + iat);
                assertRedCardNamesTheTrim(ride, "15");
            });
        }
    }

    /** With IAT 1.04 a cell whose VE is 7 % lean reads 3 % over the target table without the trim: its fuel is coming. */
    @Test
    void anIatCorrectionThatAddsFuelDoesNotHideThatFuelIsComing() throws Exception, IniParsingException {
        noClear(-0.15, ride -> {
            airCorrection(ride, 1.04);
            double before = ride.ve(REAR, PANE_HIGH, PANE_COL);
            List<String> red = redTexts(ride, 30, () -> 1.07 / 1.04, () -> ride.ve(REAR, PANE_HIGH, PANE_COL) > before);
            assertEquals(Collections.singletonList(VeAutotunePane.LEAN_ADDING), red);
            assertTrue(ride.ve(REAR, PANE_HIGH, PANE_COL) > 1.05 * before,
                before + " -> " + ride.ve(REAR, PANE_HIGH, PANE_COL));
        });
    }

    /** The tab with a trim that adds fuel, a record as {@link #recordOfAPlusTrimTheCellEndsRichByTheTrim}. */
    @Test
    void recordOfAPlusTrimTheTabSaysDoneBesideARichCard() throws Exception, IniParsingException {
        double[] trims = {0.05, 0.10};
        String[] cards = {"5 % rich, learning", "9 % rich, learning"};
        String[] named = {"+5", "+10"};
        for (int i = 0; i < trims.length; i++) {
            int n = i;
            pane(trims[n], PANE_HIGH, PANE_COL, (ride, first, then) -> {
                assertEquals(Collections.singletonList(cards[n]), then.get(REAR));
                assertTrue(ride.rig.ecu.trimWrites.isEmpty());
                assertEquals(Collections.singletonList("Both done - move on: Average on target · band ± 2 % · ECU trim "
                    + named[n] + " %"), boxes(ride));
                String hover = ride.hover(REAR, PANE_HIGH, PANE_COL);
                assertTrue(hover.startsWith("Done: reads within ± 2 % AFR error of its target without the ECU's trim, so "
                    + "it is left alone; none added so far. VE 50.0; ECU trim " + named[n] + ".0 % stays; "), hover);
            }, VeTrimRide.With.RESCUE);
        }
    }
}
