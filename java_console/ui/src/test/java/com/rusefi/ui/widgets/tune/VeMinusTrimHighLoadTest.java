package com.rusefi.ui.widgets.tune;

import com.rusefi.ini.reader.IniParsingException;
import com.rusefi.ui.widgets.tune.VeCellNeed.Look;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.RPM_BINS;
import static com.rusefi.ui.widgets.tune.VeTrimRide.FRONT;
import static com.rusefi.ui.widgets.tune.VeTrimRide.REAR;
import static org.junit.jupiter.api.Assertions.*;

/**
 * A learned trim that takes fuel out ("minus trim") at high load, in a session that keeps the ECU's suspend armed
 * ([tag:ve_keep_armed]). Live tuning's need F is the VE that is right without the trim ([tag:ve_trim_floor]), so a cell
 * whose VE is right by itself is done and gets no fuel, while the wideband reads lean by the trim for as long as the
 * engine stays there: closed loop and trim learning are off until after Stop, so nothing takes the trim back.
 * <p>
 * These tests assert what live tuning does now. At high load that is a fault: it breaks the owner's rule that a lean
 * reading there gets fuel ([tag:ve_reversion_adds_fuel]), so a fix changes what they expect. The tests named "recordOf"
 * only pin what is next to it, below high load and with a trim that adds fuel, so that it does not change unnoticed;
 * they say nothing about right or wrong.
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
    /** The minus trims; the last one is as far as a remove limit (ltft_maxRemove) of 15 % lets them go. */
    private static final double[] MINUS = {-0.05, -0.125, -0.15};

    /** This trim in every cell of the high-load rows, or of the rows below them. */
    private static double[][] trims(double trim, boolean highLoad) {
        double[][] trims = new double[LOADS.length][RPM_BINS.length];
        for (int row = 0; row < trims.length; row++) {
            Arrays.fill(trims[row], row >= HIGH == highLoad ? trim : 0);
        }
        return trims;
    }

    /**
     * An engine whose tune has closed loop, trim learning and "Suspend corrections after VE edits" on, with the limits
     * the tab ships with and its clear of old trims on.
     * @param off the true VE over the table's, minus 1: above 0 for a table that is lean by itself
     */
    private static VeLiveDyno dyno(double off, double[][] rear, double[][] front) throws IniParsingException {
        VeLiveDyno dyno = new VeLiveDyno(1, (c, rpm, load) -> 1 + off, 0.3, true, RPM_BINS, LOADS);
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
        /** Whether the red card's guard found the cylinder lean at some moment. */
        final boolean[] warned = new boolean[2];
        /** The VE values the cell had, the one of Start first. */
        final List<List<Double>> ve = new ArrayList<>();
        final List<VeCellProposal> cell = new ArrayList<>();
        final VeLiveDyno dyno;

        Held(VeLiveDyno dyno) {
            this.dyno = dyno;
        }

        void look(double rpm, double load) {
            for (int c = 0; c < 2; c++) {
                end[c] = dyno.pointError(c, rpm, load);
                least[c] = Math.min(least[c], end[c]);
                most[c] = Math.max(most[c], end[c]);
                warned[c] |= dyno.guard.lean(c, dyno.newestFrame);
            }
        }

        String text() {
            return "end " + Arrays.toString(end) + " least " + Arrays.toString(least) + " most " + Arrays.toString(most)
                + " VE " + ve + " " + dyno.writer.message();
        }
    }

    /**
     * A session of {@link #SECONDS} at one cell, after 3 s there.
     * <p>
     * The suspend is armed already when the run begins, as it is for 20 s after any VE edit. On the real ECU a
     * high-load row has the trims as they were learned some time before: an engine waits for Start at idle, never at
     * high load, and from Start on the session keeps learning off. Without it the 3 s before Start are 3 s at the very
     * cell with closed loop and learning on, in which the simulated ECU takes most of the trim back, and the fault does
     * not show ({@link #atTheCellWithLearningOnTheSimulatedEcuTakesTheTrimBackBeforeStart}).
     */
    private static Held hold(double off, double trim, int row) throws IniParsingException {
        VeLiveDyno dyno = dyno(off, trims(trim, row >= HIGH), trims(trim, row >= HIGH));
        dyno.suspendedUntil = VeLiveDyno.SUSPEND_SECONDS;
        VeLiveDyno.Scenario there = dyno.holdOwn(row, COL);
        dyno.run(there, 3);
        dyno.startLive();
        Held held = new Held(dyno);
        for (double end = dyno.time + SECONDS; dyno.time < end - 1e-9; ) {
            dyno.run(there, LOOK);
            held.look(RPM_BINS[COL], LOADS[row]);
        }
        for (int c = 0; c < 2; c++) {
            held.ve.add(dyno.history()[c][row][COL]);
            held.cell.add(dyno.session.proposal(c, row, COL));
        }
        assertKept(dyno);
        return held;
    }

    /**
     * The session ran all the time and kept the suspend all the time; nothing moved a trim since Start. The light-load
     * row is left out: a ride starts there with learning on, which goes on until the session's first keep-armed write.
     */
    private static void assertKept(VeLiveDyno dyno) {
        assertTrue(dyno.writer.active(), dyno.writer.message());
        assertFalse(dyno.keepArmedWrites.isEmpty());
        assertEquals(0, dyno.lapsedSeconds, 1e-9, "the suspend never ran out");
        assertTrue(dyno.trimWrites.isEmpty(), "no trim is cleared");
        for (int c = 0; c < 2; c++) {
            for (int row = PART_LOAD; row < LOADS.length; row++) {
                assertArrayEquals(dyno.flash[c][row], dyno.trims[c][row], 0, "the ECU learned no trim since Start");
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
        for (int c = 0; c < 2; c++) {
            assertEquals(1, held.ve.get(c).size(), at + held.text());
            assertEquals(trim, held.least[c], 1e-6, at + held.text());
            assertEquals(trim, held.most[c], 1e-6, at + held.text());
            assertEquals(1, held.cell.get(c).factor, 0.006, at + "F says that the VE is right");
            assertEquals(VeCellProposal.Status.WITHIN_DEADBAND, held.cell.get(c).status, at);
            assertEquals("Done - move on", box(held, c, row), at);
        }
    }

    @Test
    void aRightCellAtHighLoadStaysShortByItsMinusTrimForAWholeMinute() throws IniParsingException {
        for (int row : new int[]{HIGH, TOP}) {
            for (double trim : MINUS) {
                Held held = hold(0, trim, row);
                assertNothingWrittenAndOffByTheTrim(held, trim, row);
                for (int c = 0; c < 2; c++) {
                    // The reading is 5, 14 and 18 % lean: only the last one is over the red card's 15 %.
                    assertEquals(trim == -0.15, held.warned[c], at(0, trim, row));
                    assertNull(held.dyno.session.noMoreFuel(c, row, COL), "nothing says that no fuel is added");
                }
            }
        }
    }

    /** What the comment at {@link #hold} says about the simulated ECU: 3 s with learning on hide most of the fault. */
    @Test
    void atTheCellWithLearningOnTheSimulatedEcuTakesTheTrimBackBeforeStart() throws IniParsingException {
        VeLiveDyno dyno = dyno(0, trims(-0.125, true), trims(-0.125, true));
        dyno.run(dyno.holdOwn(HIGH, COL), 3);
        for (int c = 0; c < 2; c++) {
            assertEquals(-0.04, dyno.trims[c][HIGH][COL], 0.02);
            assertEquals(-0.125, dyno.trims[c][TOP][COL], 1e-9, "a cell the engine was not at");
        }
    }

    /** A cell too lean by itself gets the fuel its VE lacks, is done then, and stays short by the whole trim. */
    @Test
    void aLeanCellAtHighLoadGetsFuelAndEndsShortByItsWholeMinusTrim() throws IniParsingException {
        for (int row : new int[]{HIGH, TOP}) {
            for (double trim : MINUS) {
                for (double off : new double[]{0.03, 0.06}) {
                    Held held = hold(off, trim, row);
                    String at = at(off, trim, row) + held.text();
                    assertEquals(1, held.dyno.session.writes, at);
                    for (int c = 0; c < 2; c++) {
                        assertEquals(2, held.ve.get(c).size(), at);
                        assertEquals(1 + off, held.ve.get(c).get(1) / held.ve.get(c).get(0), 0.002, at);
                        assertEquals(trim, held.end[c], 0.002, at);
                        assertEquals("Done - move on", box(held, c, row), at);
                    }
                }
            }
        }
    }

    /**
     * A cell too rich by itself: the trim floor ([tag:ve_trim_floor]) lets the VE go at most 2 % ahead of the trim.
     * With a trim of -5 % fuel comes out down to that floor and the cell ends 2 % short; with a larger one nothing is
     * written and the cell stays short by what its own extra fuel leaves of the trim.
     */
    @Test
    void aRichCellAtHighLoadEndsShortByWhatTheTrimFloorAllowsOrItsOwnFuelLeaves() throws IniParsingException {
        for (int row : new int[]{HIGH, TOP}) {
            for (double off : new double[]{-0.04, -0.08}) {
                Held written = hold(off, -0.05, row);
                String at = at(off, -0.05, row) + written.text();
                for (int c = 0; c < 2; c++) {
                    List<Double> ve = written.ve.get(c);
                    assertTrue(ve.size() > 1 && ve.get(ve.size() - 1) < ve.get(0), at);
                    assertEquals(-0.02, written.end[c], 0.002, at);
                    assertEquals(row == TOP ? "Trim -5 % holds it - Move trims" : "Trim -5 % holds it - move on",
                        box(written, c, row), at);
                }
            }
            double[] short4 = {-0.089, -0.115};
            double[] short8 = {-0.049, -0.076};
            String[] trims = {"-13", "-15"};
            for (int i = 0; i < trims.length; i++) {
                double trim = MINUS[i + 1];
                for (double off : new double[]{-0.04, -0.08}) {
                    Held held = hold(off, trim, row);
                    String at = at(off, trim, row) + held.text();
                    assertEquals(0, held.dyno.ecu.edits, at);
                    for (int c = 0; c < 2; c++) {
                        assertEquals((1 + trim) / (1 + off) - 1, held.end[c], 1e-6, at);
                        assertEquals(off == -0.04 ? short4[i] : short8[i], held.end[c], 0.0006, at);
                        assertEquals("Trim " + trims[i] + " % holds it - " + (row == TOP ? "Move trims" : "move on"),
                            box(held, c, row), at);
                    }
                }
            }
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
     * Both cylinders over {@link #RIDDEN}, twice, with a trim of -12.5 % on the rear's high-load cells only. Here the
     * suspend is not armed before Start: the engine waits for Start at light load with closed loop and learning on, as
     * on the dyno, which leaves the trims of the high-load cells as they are.
     * @param from the seconds of the ride from which on {@link Held} looks at the fuel
     */
    private static Held ride(double off, double from) throws IniParsingException {
        VeLiveDyno dyno = dyno(off, trims(-0.125, true), trims(0, true));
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

    /** Every cell right by itself: the ride writes nothing, and the rear is short by its trim wherever it goes. */
    @Test
    void aRideOverRightCellsAtHighLoadLeavesTheCylinderWithTheMinusTrimShortEverywhere() throws IniParsingException {
        Held held = ride(0, 0);
        assertEquals(0, held.dyno.ecu.edits, held.text());
        assertEquals(-0.125, held.least[REAR], 1e-6, held.text());
        assertEquals(-0.125, held.most[REAR], 1e-6, held.text());
        assertEquals(0, held.least[FRONT], 1e-6, held.text());
        assertEquals(0, held.most[FRONT], 1e-6, held.text());
        for (int[] cell : RIDDEN) {
            for (int c = 0; c < 2; c++) {
                assertEquals(VeCellProposal.Status.WITHIN_DEADBAND,
                    held.dyno.session.proposal(c, cell[0], cell[1]).status,
                    "cylinder " + c + " cell " + Arrays.toString(cell));
            }
        }
    }

    /**
     * Both tables 5 % lean: both cylinders get that 5 %. The front, without a trim, is on target in the second round;
     * the rear's VE is as right and it stays short by its trim in every cell and between them.
     */
    @Test
    void aRideOverLeanCellsAtHighLoadPutsOneCylinderOnTargetAndLeavesTheOneWithTheMinusTrimShort()
            throws IniParsingException {
        Held held = ride(0.05, ROUND);
        assertEquals(-0.125, held.least[REAR], 0.01, held.text());
        assertEquals(-0.125, held.most[REAR], 0.01, held.text());
        assertEquals(0, held.least[FRONT], 0.01, held.text());
        assertEquals(0, held.most[FRONT], 0.01, held.text());
        for (int[] cell : RIDDEN) {
            String at = "cell " + Arrays.toString(cell) + ": ";
            for (int c = 0; c < 2; c++) {
                assertTrue(held.dyno.history()[c][cell[0]][cell[1]].size() > 1, at + "the VE was written");
                // cellError leaves the trim out: the VE by itself is right in both.
                assertEquals(0, held.dyno.cellError(c, cell[0], cell[1]), 0.01, at + "cylinder " + c);
            }
        }
    }

    /**
     * [tag:ve_trim_floor] Only a record of what happens below high load, not a statement that it is wrong: whether part
     * load is meant to change is not decided. A right cell stays short by its trim here too, without a red card; a rich
     * one is taken to at most 5 % ahead of its trim, where high load allows 2 %.
     */
    @Test
    void recordOfPartLoadARightCellStaysShortByItsMinusTrimToo() throws IniParsingException {
        for (double trim : MINUS) {
            Held held = hold(0, trim, PART_LOAD);
            assertNothingWrittenAndOffByTheTrim(held, trim, PART_LOAD);
            assertFalse(held.warned[REAR] || held.warned[FRONT], "no red card below high load");
        }
        Held lean = hold(0.06, -0.125, PART_LOAD);
        Held rich = hold(-0.08, -0.05, PART_LOAD);
        Held held = hold(-0.08, -0.125, PART_LOAD);
        assertEquals(0, held.dyno.ecu.edits, held.text());
        for (int c = 0; c < 2; c++) {
            assertEquals(-0.125, lean.end[c], 0.002, lean.text());
            assertEquals(-0.05, rich.end[c], 0.002, rich.text());
            assertEquals(-0.049, held.end[c], 0.0006, held.text());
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
                for (double off : new double[]{0.06, -0.08}) {
                    Held held = hold(off, trim, row);
                    String at = at(off, trim, row) + held.text();
                    assertEquals(1, held.dyno.session.writes, at);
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
     * @param judge gets what the cards say over the last 25 s, each text once: the readings come after the settling
     */
    private static void pane(double rearTrim, int row, int col, PaneJudge judge) throws Exception, IniParsingException {
        VeTrimRide.on(0, 2, ride -> {
            ride.rig.ecu.trims = new double[][][]{VeAutotuneTestModel.trims(rearTrim), VeAutotuneTestModel.trims(0)};
            ride.rig.ecu.keepArmedTaken = () -> { };
            ride.start();
            ride.hold(row, col, 5);
            List<List<String>> cards = Arrays.asList(new ArrayList<>(), new ArrayList<>());
            for (int i = 0; i < 250; i++) {
                ride.hold(row, col, VeAutotunePane.TEST_FRAME_SECONDS);
                ride.rig.pane.showStatus();
                for (int table = 0; table < 2; table++) {
                    String card = ride.rig.pane.statusStrip.textForUnitTest(table);
                    if (!cards.get(table).contains(card)) {
                        cards.get(table).add(card);
                    }
                }
            }
            ride.upToDate();
            ride.rig.pane.showCockpit();
            assertTrue(ride.rig.pane.liveActive(), ride.rig.pane.liveState.getText());
            assertTrue(ride.rig.ecu.keepArmedWrites >= 5, "the session keeps the suspend");
            assertEquals("Live tuning: 0 cells changed. Accel enrichment, closed loop and trim learning stay off until "
                + "about 20 s after Stop: open the throttle gently.", ride.rig.pane.liveState.getText());
            assertEquals(0, ride.rig.ecu.edits, "no VE write");
            assertEquals(VeAutotuneTestModel.REAR_VE, ride.ve(REAR, row, col), 1e-9);
            assertEquals(rearTrim, ride.rig.ecu.trims[REAR][row][col], 1e-9, "no trim is cleared");
            judge.of(ride, cards);
        }, VeTrimRide.With.LEARNING);
    }

    private interface PaneJudge {
        void of(VeTrimRide ride, List<List<String>> cards);
    }

    /** The cell counts as Done, and the box, its line and the hover text say so with the trim beside it. */
    private static void assertDone(VeTrimRide ride, int row, int col, String trim, String tenths) {
        VeTableCells.Source source = ride.rig.pane.tableView.cells().source();
        assertEquals(Look.DONE, ride.look(REAR, row, col));
        assertEquals("2 done, 0 still off", ride.counts());
        assertEquals("Done - move on", VeCockpit.cellStatus(source, REAR, row, col).text);
        List<String> boxes = new ArrayList<>();
        for (VeCellTarget.Target box : ride.rig.pane.cockpit.target.targets()) {
            boxes.add(box.status + ": " + box.detail);
        }
        assertEquals(Collections.singletonList("Both done - move on: Average on target · band ± 2 % · ECU trim "
            + trim + " %"), boxes);
        String hover = ride.hover(REAR, row, col);
        assertTrue(hover.startsWith("Done: reads within ± 2 % AFR error of its target without the ECU's trim, so it "
            + "is left alone; none added so far. VE 50.0; ECU trim " + tenths + " % stays; "), hover);
    }

    /** At -5 and -12.5 % the card says how lean the cylinder reads, and nothing on the screen asks for anything. */
    @Test
    void atHighLoadTheTabSaysDoneMoveOnWhileTheCardReadsLeanByTheMinusTrim() throws Exception, IniParsingException {
        double[] trims = {-0.05, -0.125};
        String[] cards = {"5 % lean, learning", "14 % lean, learning"};
        String[] named = {"-5", "-13"};
        String[] tenths = {"-5.0", "-12.5"};
        for (int i = 0; i < trims.length; i++) {
            int n = i;
            pane(trims[n], PANE_HIGH, PANE_COL, (ride, seen) -> {
                assertEquals(Collections.singletonList(cards[n]), seen.get(REAR));
                assertEquals(Collections.singletonList("on target, learning"), seen.get(FRONT));
                assertDone(ride, PANE_HIGH, PANE_COL, named[n], tenths[n]);
            });
        }
    }

    /** At -15 % the red card says that fuel is added. None is, for as long as the engine stays there. */
    @Test
    void atHighLoadTheRedCardSaysFuelIsAddedAtAMinusTrimOfFifteenWhileNoneIs() throws Exception, IniParsingException {
        pane(-0.15, PANE_HIGH, PANE_COL, (ride, seen) -> {
            assertEquals(Collections.singletonList("LEAN at high load: adding fuel. Back off the throttle."),
                seen.get(REAR));
            assertEquals(Collections.singletonList("on target, learning"), seen.get(FRONT));
            VeStatus.Line card = ride.rig.pane.cylinderLine(REAR);
            assertEquals(VeStatus.Level.DANGER, card.level);
            assertDone(ride, PANE_HIGH, PANE_COL, "-15", "-15.0");
        });
    }

    /**
     * The tab below high load, without a red card: only a record, as
     * {@link #recordOfPartLoadARightCellStaysShortByItsMinusTrimToo}.
     */
    @Test
    void recordOfPartLoadTheTabSaysDoneBesideALeanCard() throws Exception, IniParsingException {
        pane(-0.15, PANE_PART_LOAD, PANE_PART_LOAD_COL, (ride, seen) -> {
            assertEquals(Collections.singletonList("18 % lean, learning"), seen.get(REAR));
            assertDone(ride, PANE_PART_LOAD, PANE_PART_LOAD_COL, "-15", "-15.0");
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
            pane(trims[n], PANE_HIGH, PANE_COL, (ride, seen) -> {
                assertEquals(Collections.singletonList(cards[n]), seen.get(REAR));
                assertDone(ride, PANE_HIGH, PANE_COL, named[n], named[n] + ".0");
            });
        }
    }
}
