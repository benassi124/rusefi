package com.rusefi.ui.widgets.tune;

import com.rusefi.ini.reader.IniParsingException;
import com.rusefi.ui.widgets.tune.VeCellNeed.Look;
import com.rusefi.ui.widgets.tune.VeTableCells.View;
import org.junit.jupiter.api.Test;

import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JTable;
import javax.swing.SwingUtilities;
import java.awt.FontMetrics;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static com.rusefi.ui.widgets.tune.VeTrimRide.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * [tag:ve_after_stop] From Stop until a preview starts every view, count, list and text of the tab judges a cell as live
 * tuning did and as the next Start does, whatever trims the ECU has learned.
 */
class VeTrimsAfterStopPaneTest {
    private static final double[] TRIMS = {8, -3, -8};
    private static final double[] BANDS = {2, 5};
    /** At high load, where lean readings are warned of. */
    private static final int HIGH_LOAD = 3;
    private static final String TRIM_LINE = " · ECU trim ";

    private static String at(double trim, double band, With... with) {
        return "trims " + trim + " %, band " + band + " %, " + Arrays.toString(with) + ": ";
    }

    /** A session over the ridden cells and one at high load. */
    private static void session(VeTrimRide ride) {
        ride.start();
        ride.ride();
        ride.hold(HIGH_LOAD, 1, 14);
        ride.idle(1);
        ride.upToDate();
    }

    private static VeTableCells cells(VeTrimRide ride) {
        return ride.rig.pane.tableView.cells();
    }

    private static String box(VeTrimRide ride) {
        return ride.rig.pane.cockpit.countsForUnitTest().replace('\u00a0', ' ');
    }

    /** What each view, the list and the cell box say of every cell. */
    private static List<String> shown(VeTrimRide ride, View... views) {
        List<String> shown = new ArrayList<>();
        for (int table = 0; table < 2; table++) {
            for (int row = 0; row < ROWS; row++) {
                for (int col = 0; col < COLS; col++) {
                    StringBuilder cell = new StringBuilder(table + "/" + row + "/" + col + " " + ride.look(table, row, col)
                        + " marks " + cells(ride).tables[table].marks[row][col]);
                    for (View view : views) {
                        cell.append(" ").append(view).append(" ")
                            .append(ride.rig.pane.tableView.textForUnitTest(table, view, row, col));
                    }
                    shown.add(cell + " box " + VeCockpit.cellStatus(cells(ride).source(), table, row, col).text + ", "
                        + VeCockpit.detail(cells(ride).source(), table, row, col, View.ERROR));
                }
            }
        }
        return shown;
    }

    /** {@link #shown} but for the trims the lines name at their ends. */
    private static List<String> withoutTrims(List<String> shown) {
        List<String> without = new ArrayList<>();
        for (String cell : shown) {
            int trim = cell.indexOf(TRIM_LINE);
            without.add(trim < 0 ? cell : cell.substring(0, trim));
        }
        return without;
    }

    private static List<String> cellsOf(VeTrimRide ride, int table, Look... looks) {
        List<String> cells = new ArrayList<>();
        for (int row = 0; row < ROWS; row++) {
            for (int col = 0; col < COLS; col++) {
                if (Arrays.asList(looks).contains(ride.look(table, row, col))) {
                    cells.add(row + "/" + col);
                }
            }
        }
        return cells;
    }

    private static int[] counts(VeTrimRide ride) {
        int[] counts = new int[4];
        for (int table = 0; table < 2; table++) {
            counts[2 * table] = cellsOf(ride, table, Look.DONE).size();
            counts[2 * table + 1] = cellsOf(ride, table, Look.STILL_OFF).size();
        }
        return counts;
    }

    private static String card(VeTrimRide ride) {
        return ride.rig.pane.resultCard.textForUnitTest();
    }

    /** Every view, the box, the counts and the card over Stop, the card's OK and the next Start. */
    @Test
    void everythingStaysAsItWasLive() throws Exception, IniParsingException {
        for (With[] with : new With[][]{{}, {With.CLOSED_LOOP}, {With.LEARNING}, {With.TRIMS_NOT_COUNTED}}) {
            for (double band : BANDS) {
                for (double trim : TRIMS) {
                    String at = at(trim, band, with);
                    VeTrimRide.on(trim, band, ride -> {
                        session(ride);
                        List<String> live = shown(ride, View.values());
                        List<String> judged = shown(ride, View.ERROR, View.TODO, View.DATA, View.VE);
                        String box = box(ride);
                        int[][] looks = ride.rig.pane.lookCountsForUnitTest();
                        int[] counts = counts(ride);
                        assertTrue(counts[0] > 0 && counts[2] > 0, at + Arrays.toString(counts));

                        ride.stop();
                        assertEquals(live, shown(ride, View.values()), at + "after Stop");
                        assertEquals(box, box(ride), at + "after Stop");
                        assertArrayEquals(looks, ride.rig.pane.lookCountsForUnitTest(), at + "after Stop");
                        assertTrue(ride.rig.pane.resultCard.isVisible());
                        assertTrue(card(ride).contains("\nDone: Rear " + counts[0] + ", Front " + counts[2] + ".\n"),
                            at + card(ride));
                        assertEquals(counts[1] + counts[3] > 0, card(ride).contains("Rear " + counts[1] + ", Front "
                            + counts[3] + ". No data yet:"), at + card(ride));

                        ride.rig.pane.resultCard.ok.doClick();
                        ride.upToDate();
                        assertEquals(live, shown(ride, View.values()), at + "after OK");
                        assertEquals(box, box(ride), at + "after OK");
                        assertTrue(ride.rig.pane.sessionText().startsWith("Now: Front: " + counts[2] + " done, "
                            + counts[3] + " still off, "), at + ride.rig.pane.sessionText());

                        ride.start();
                        assertEquals(judged, shown(ride, View.ERROR, View.TODO, View.DATA, View.VE), at + "the next Start");
                        assertEquals(box, box(ride), at + "the next Start");
                    }, with);
                }
            }
        }
    }

    /** Without trims in the ECU the cells are what Apply's plan has, in every value a view or text takes from them. */
    @Test
    void withoutTrimsTheJudgementIsTheOneOfApply() throws Exception, IniParsingException {
        for (double band : BANDS) {
            for (With[] with : new With[][]{{}, {With.CLOSED_LOOP}, {With.LEARNING}}) {
                VeTrimRide.on(0, band, ride -> {
                    session(ride);
                    // Cells with little data, one lean and one rich.
                    ride.hold(0, 3, 3);
                    ride.stop();
                    for (int table = 0; table < 2; table++) {
                        VeAutotune tune = cells(ride).source().tune(table);
                        for (int row = 0; row < ROWS; row++) {
                            for (int col = 0; col < COLS; col++) {
                                assertEquals(values(tune.shownProposal(row, col)),
                                    values(cells(ride).source().proposal(table, row, col)), row + "/" + col);
                                assertFalse(ride.hover(table, row, col).contains("trim"), ride.hover(table, row, col));
                            }
                        }
                    }
                }, with);
            }
        }
    }

    private static String values(VeCellProposal cell) {
        return cell.status + " " + cell.oldVe + " " + cell.newVe + " " + cell.offeredPercent + " " + cell.wantedPercent + " "
            + cell.needPercent + " " + cell.trim + " " + cell.weight + " " + cell.checking + " " + cell.trimHold;
    }

    /** The joint To do view takes each cell once from both tables: its counts stay too. */
    @Test
    void theJointToDoViewStaysAsItWasLive() throws Exception, IniParsingException {
        for (double trim : TRIMS) {
            VeTestFonts.inTheConsole(() -> {
                try {
                    VeTrimRide.onThisThread(trim, 2, VeTrimsAfterStopPaneTest::joint);
                } catch (Exception | IniParsingException e) {
                    throw new IllegalStateException(e);
                }
            });
        }
    }

    private static void joint(VeTrimRide ride) {
        VeTableView view = ride.rig.pane.tableView;
        view.cylinders[2].doClick();
        view.setView(View.TODO);
        for (int width = 1000; width >= 400 && !view.showsJoint(); width -= 50) {
            layout(ride, width);
        }
        assertTrue(view.showsJoint(), "two tables do not fit");
        session(ride);
        String live = box(ride);
        int done = cellsOf(ride, REAR, Look.DONE).size();
        assertTrue(live.startsWith("Done " + done + " · Still off "), live);
        ride.stop();
        layout(ride, ride.rig.pane.getWidth());
        ride.upToDate();
        assertTrue(view.showsJoint());
        assertEquals(live, box(ride), "after Stop");
        ride.rig.pane.resultCard.ok.doClick();
        ride.upToDate();
        assertEquals(live, box(ride), "after OK");
        assertTrue(ride.rig.pane.sessionText().startsWith("Now: Rear: " + done + " done, "), ride.rig.pane.sessionText());
        ride.start();
        assertEquals(live, box(ride), "the next Start");
    }

    private static void layout(VeTrimRide ride, int width) {
        ride.rig.pane.setSize(width, 600);
        for (int pass = 0; pass < 3; pass++) {
            VeTableViewTest.layout(ride.rig.pane);
        }
    }

    /** Show outlines the cells that were done live, and those that were still off. */
    @Test
    void showOutlinesTheCellsLiveTuningHadDone() throws Exception, IniParsingException {
        for (double trim : TRIMS) {
            VeTrimRide.on(trim, 2, ride -> {
                session(ride);
                List<List<String>> live = new ArrayList<>();
                for (int table = 0; table < 2; table++) {
                    live.add(cellsOf(ride, table, Look.DONE));
                    live.add(cellsOf(ride, table, Look.STILL_OFF, Look.RIDE_MORE));
                }
                ride.stop();
                VeSessionResult.Line[] lines = {VeSessionResult.Line.DONE, VeSessionResult.Line.MORE_TIME};
                for (int i = 0; i < lines.length; i++) {
                    JButton show = ride.rig.pane.resultCard.showButtons.get(lines[i]);
                    boolean any = !live.get(i).isEmpty() || !live.get(2 + i).isEmpty();
                    assertEquals(any, show.isVisible() && show.isEnabled(), trim + " " + lines[i]);
                    if (any) {
                        show.doClick();
                        assertEquals(live.get(i), outlined(ride, REAR), trim + " " + lines[i]);
                        assertEquals(live.get(2 + i), outlined(ride, FRONT), trim + " " + lines[i]);
                    }
                }
            });
        }
    }

    private static List<String> outlined(VeTrimRide ride, int table) {
        List<String> cells = new ArrayList<>();
        for (int[] cell : ride.rig.pane.tableView.grids.get(table).outlined()) {
            cells.add(cell[0] + "/" + cell[1]);
        }
        return cells;
    }

    /** The hover text and the box of a done cell name the trim the wideband reads on top, and no change of a Start. */
    @Test
    void aDoneCellNamesTheTrimTheWidebandReadsToo() throws Exception, IniParsingException {
        VeTrimRide.on(8, 2, ride -> {
            session(ride);
            String line = "Average on target · band ± 2 % · ECU trim +8 %";
            assertEquals(line, line(ride, 1, 1));
            String hover = ride.hover(REAR, 1, 1);
            ride.stop();
            assertEquals(line, line(ride, 1, 1));
            assertEquals(hover, ride.hover(REAR, 1, 1), "as it was live");
            assertTrue(hover.startsWith("Done: reads within ± 2 % AFR error of its target without the ECU's trim, so it "
                + "is left alone; 8 % added so far."), hover);
            assertTrue(hover.contains("; ECU trim +8.0 % stays; "), hover);
            assertFalse(hover.contains("Start adds") || hover.contains("Start takes") || hover.contains("moves into"),
                hover);

            ride.rig.pane.preview.doClick();
            ride.upToDate();
            hover = ride.hover(REAR, 1, 1);
            assertTrue(hover.startsWith("Needs about 7.4 % less fuel; Apply takes out 7.4 %."), hover);
            assertTrue(hover.contains("; learned trim +8.0 % moves into the VE; "), hover);
            assertFalse(ride.rig.pane.resultCard.isVisible());
        });
        // With closed loop on or off, a trim that is not counted is not on top of anything.
        VeTrimRide.on(8, 2, ride -> {
            session(ride);
            assertEquals("Average on target · band ± 2 %", line(ride, 1, 1));
            assertFalse(ride.hover(REAR, 1, 1).contains("trim"), ride.hover(REAR, 1, 1));
            ride.stop();
            assertEquals("Average on target · band ± 2 %", line(ride, 1, 1));
            assertFalse(ride.hover(REAR, 1, 1).contains("trim"), ride.hover(REAR, 1, 1));
        }, With.TRIMS_NOT_COUNTED);
    }

    private static String line(VeTrimRide ride, int row, int col) {
        return VeCockpit.detail(cells(ride).source(), REAR, row, col, View.VE);
    }

    /** The change a hover text names after "a new Start" is the one the next Start makes. */
    @Test
    void aNewStartDoesWhatTheHoverTextSays() throws Exception, IniParsingException {
        String[] says = {
            "Needs about 5 % less fuel; a new Start takes out 5 %; none added so far. VE 50.0, after Start 47.5 (-5.0 % ",
            "Needs about 5 % less fuel; a new Start takes out 5 %; none added so far. VE 50.0, after Start 47.5 (-5.0 % ",
            "Needs about 5 % less fuel, but the ECU's trim already takes 8 % out here, so a new Start takes out 1.8 %; "
                + "none added so far. VE 50.0, after Start 49.1 (-1.8 % "};
        double[] after = {47.5, 47.5, 49.1};
        for (int i = 0; i < TRIMS.length; i++) {
            int n = i;
            VeTrimRide.on(TRIMS[n], 2, ride -> {
                ride.start();
                ride.hold(1, 3, 2);
                ride.stop();
                assertTrue(ride.hover(REAR, 1, 3).startsWith(says[n]), ride.hover(REAR, 1, 3));
                assertEquals(50, ride.ve(REAR, 1, 3), 1e-9);
                ride.start();
                ride.hold(1, 3, 12);
                assertEquals(after[n], ride.ve(REAR, 1, 3), 1e-9);
            });
        }
    }

    /**
     * [tag:ve_trim_floor] A cell the ECU's trim holds back: the next Start holds it too, and it goes on once the ECU gave
     * the trim back, which the tab sees when it reads the trims again.
     */
    @Test
    void aCellHeldByATrimMovesOnceTheEcuGaveItBack() throws Exception, IniParsingException {
        for (With[] with : new With[][]{{}, {With.LEARNING}, {With.LEARNING, With.CLOSED_LOOP}}) {
            VeTrimRide.on(-8, 2, ride -> {
                session(ride);
                assertEquals(49.1, ride.ve(REAR, 1, 3), 1e-9);
                ride.stop();
                String held = "Held: the ECU's trim already takes 8 % out here. ";
                assertTrue(ride.hover(REAR, 1, 3).startsWith(held + (with.length > 0
                    ? "A new Start takes more out once the ECU gives it back."
                    : "The ECU does not give this trim back by itself here, so the VE stays up to 5 % ahead of the trim "
                    + "(2 % at high load) until the trims are moved with the engine stopped.")), ride.hover(REAR, 1, 3));
                assertTrue(ride.hover(REAR, 1, 3).contains("; ECU trim -8.0 % stays; "), ride.hover(REAR, 1, 3));
                int[] counts = counts(ride);
                assertEquals(2, counts[1]);

                ride.rig.ecu.trims = new double[][][]{VeAutotuneTestModel.trims(-0.01), VeAutotuneTestModel.trims(-0.01)};
                ride.engineStops();
                assertArrayEquals(counts, counts(ride), "the same cells are off");
                assertTrue(ride.hover(REAR, 1, 3).startsWith("Needs about 3.3 % less fuel; a new Start takes out 3.3 %; "
                    + "1.8 % taken out so far."), ride.hover(REAR, 1, 3));
                ride.engineRuns();
                ride.start();
                assertArrayEquals(counts, counts(ride), "the next Start");
                ride.hold(1, 3, 12);
                assertEquals(47.5, ride.ve(REAR, 1, 3), 1e-9);
            }, with);
        }
    }

    /** Trims that could not be read since Start hold every leaner VE back; the next Start does the same. */
    @Test
    void trimsThatCouldNotBeReadHoldFuelBackToo() throws Exception, IniParsingException {
        VeTrimRide.on(8, 2, ride -> {
            ride.rig.ecu.readWorks = false;
            session(ride);
            assertEquals(50, ride.ve(REAR, 1, 3), 1e-9);
            String says = "Needs about 5 % less fuel, but no fuel is taken out until the ECU's learned trims are read; none "
                + "added so far.";
            assertTrue(ride.hover(REAR, 1, 3).startsWith(says), ride.hover(REAR, 1, 3));
            List<String> live = shown(ride, View.values());
            ride.stop();
            assertTrue(ride.hover(REAR, 1, 3).startsWith(says), ride.hover(REAR, 1, 3));
            assertEquals(live, shown(ride, View.values()));
        });
    }

    /**
     * The ECU learns on after Stop: with a locked cell the tab reads the trims again for that cell's line, and every
     * other cell names the trim of the same read. These trims hold no cell, so the judgement stays; nothing is read for
     * the names alone.
     */
    @Test
    void theTrimNamedIsTheOneLastRead() throws Exception, IniParsingException {
        for (boolean lock : new boolean[]{true, false}) {
            VeTrimRide.on(8, 2, ride -> {
                session(ride);
                if (lock) {
                    lock(ride);
                }
                ride.stop();
                String done = "Average on target · band ± 2 %";
                assertEquals(done + " · ECU trim +8 %", line(ride, 1, 1));
                List<String> judged = withoutTrims(shown(ride, View.values()));
                int reads = ride.rig.ecu.reads;

                learned(ride, 0.03);
                ride.idle(VeAutotunePane.LIVE_TRIM_SECONDS + 1);
                ride.upToDate();
                assertEquals(lock, ride.rig.ecu.reads > reads);
                assertNamed(ride, lock ? 3 : 8, done);

                // A look at the tab after ten minutes on another one: the read before is the newest until the next one.
                learned(ride, 0.002);
                ride.rig.pane.showingChanged(false);
                ride.rig.pane.pauseForUnitTest(600);
                ride.rig.pane.showingChanged(true);
                ride.upToDate();
                assertNamed(ride, lock ? 3 : 8, done);
                ride.idle(VeAutotunePane.LIVE_TRIM_SECONDS + 1);
                ride.upToDate();
                assertNamed(ride, lock ? 0 : 8, done);
                assertEquals(judged, withoutTrims(shown(ride, View.values())));
                assertEquals(lock, ride.rig.ecu.reads > reads);
            }, With.LEARNING);
        }
    }

    /**
     * The ECU learns on after Stop and the tab reads the trims for a locked cell: a cell that a trim holds, or that the
     * new one holds, goes by that read in the tables, the counts, its box and its hover text, as the next Start does.
     */
    @Test
    void aHeldCellGoesByTheTrimReadLast() throws Exception, IniParsingException {
        VeTrimRide.on(-8, 2, ride -> {
            session(ride);
            lock(ride);
            ride.stop();
            assertEquals("Trim -8 % holds it - move on", status(ride, 1, 3));
            assertTrue(ride.hover(REAR, 1, 3).startsWith("Held: the ECU's trim already takes 8 % out here. A new Start "
                + "takes more out once the ECU gives it back."), ride.hover(REAR, 1, 3));
            assertTrue(marked(ride, 1, 3));
            assertEquals(0, changing(ride));
            int[] counts = counts(ride);
            String box = box(ride);
            String card = card(ride);

            learned(ride, -0.01);
            ride.idle(VeAutotunePane.LIVE_TRIM_SECONDS + 1);
            ride.rig.pane.tableView.refresh();
            assertFalse(marked(ride, 1, 3), "the table follows the read by itself");
            ride.upToDate();
            assertEquals(VeCockpit.CHANGING_WITH_START, status(ride, 1, 3));
            assertEquals("Wants -3.3 % · data 100 %", line(ride, 1, 3));
            String hover = ride.hover(REAR, 1, 3);
            assertTrue(hover.startsWith("Needs about 3.3 % less fuel; a new Start takes out 3.3 %; 1.8 % taken out so "
                + "far."), hover);
            assertTrue(hover.contains("VE 49.1, after Start 47.5 (-3.3 % fuel); "), hover);
            assertTrue(hover.contains("; ECU trim -1.0 % stays; "), hover);
            assertFalse(hover.contains("8.0 %"), hover);
            assertEquals("Average on target · band ± 2 % · ECU trim -1 %", line(ride, 1, 1));
            assertEquals(2, changing(ride));
            assertArrayEquals(counts, counts(ride), "the same cells are off");
            assertEquals(box, box(ride));
            assertEquals(card, card(ride));

            ride.start();
            assertEquals(2, changing(ride), "the next Start");
            assertArrayEquals(counts, counts(ride), "the next Start");
            ride.hold(1, 3, 12);
            assertEquals(47.5, ride.ve(REAR, 1, 3), 1e-9);
        }, With.LEARNING);
        VeTrimRide.on(-3, 2, ride -> {
            ride.start();
            ride.hold(1, 3, 2);
            lock(ride);
            ride.stop();
            assertTrue(ride.hover(REAR, 1, 3).startsWith("Needs about 5 % less fuel; a new Start takes out 5 %; "),
                ride.hover(REAR, 1, 3));
            learned(ride, -0.08);
            ride.idle(VeAutotunePane.LIVE_TRIM_SECONDS + 1);
            ride.upToDate();
            String hover = ride.hover(REAR, 1, 3);
            assertTrue(hover.startsWith("Needs about 5 % less fuel, but the ECU's trim already takes 8 % out here, so "
                + "a new Start takes out 1.8 %; "), hover);
            assertTrue(hover.contains("; ECU trim -8.0 % stays; "), hover);
            ride.start();
            ride.hold(1, 3, 12);
            assertEquals(49.1, ride.ve(REAR, 1, 3), 1e-9);
        }, With.LEARNING);
    }

    private static String status(VeTrimRide ride, int row, int col) {
        return VeCockpit.cellStatus(cells(ride).source(), REAR, row, col).text;
    }

    /** The rear cell shows the mark of a limit in the tables. */
    private static boolean marked(VeTrimRide ride, int row, int col) {
        return cells(ride).tables[REAR].has(row, col, VeTableCells.Mark.LIMITED);
    }

    /** Rear cells that the next update or the next Start changes. */
    private static int changing(VeTrimRide ride) {
        return ride.rig.pane.cellCountsForUnitTest()[REAR][1];
    }

    /**
     * While the tab reads the trims again after Stop, and where that read fails, the cells go by the ones read before:
     * the trim a done cell names stays, and a cell that a trim holds stays held.
     */
    @Test
    void theTrimsReadBeforeStayUntilOthersAreRead() throws Exception, IniParsingException {
        for (boolean lock : new boolean[]{false, true}) {
            VeTrimRide.on(-8, 2, ride -> {
                VeApplySequenceTest.FakeEcu ecu = ride.rig.ecu;
                session(ride);
                if (lock) {
                    lock(ride);
                }
                ride.stop();
                assertGoesBy(ride, 8);

                learned(ride, -0.02);
                ecu.holdStartRead = true;
                ride.engineStops();
                assertNotNull(ecu.heldStartRead);
                assertGoesBy(ride, 8);
                ecu.heldStartRead.accept(ecu.trims);
                ecu.holdStartRead = false;
                assertGoesBy(ride, 2);
                assertTrue(ride.rig.pane.moveTrims.isEnabled());
                ecu.readWorks = false;
                int reads = ecu.reads;
                ride.rig.pane.moveTrims.doClick();
                assertTrue(ecu.reads > reads);
                assertGoesBy(ride, 2);
                ecu.readWorks = true;

                // The newest read is the one that counts, for a locked cell or not, when the next one fails.
                learned(ride, -0.01);
                ride.engineRuns();
                ride.idle(VeAutotunePane.LIVE_TRIM_SECONDS + 1);
                int newest = lock ? 1 : 2;
                assertGoesBy(ride, newest);
                ecu.readWorks = false;
                reads = ecu.reads;
                ride.engineStops();
                assertTrue(ecu.reads > reads);
                assertGoesBy(ride, newest);
            }, With.LEARNING);
        }
    }

    /** A done cell names this trim, and it holds the cell at 4000 rpm and 50 kPa where it is as large as that. */
    private static void assertGoesBy(VeTrimRide ride, int percent) {
        ride.upToDate();
        assertEquals("Average on target · band ± 2 %" + TRIM_LINE + "-" + percent + " %", line(ride, 1, 1));
        String hover = ride.hover(REAR, 1, 1);
        assertTrue(hover.contains(" without the ECU's trim, so it is left alone; "), hover);
        assertTrue(hover.contains("; ECU trim -" + percent + ".0 % stays; "), hover);
        assertEquals(percent == 8 ? "Trim -8 % holds it - move on" : VeCockpit.CHANGING_WITH_START, status(ride, 1, 3));
        hover = ride.hover(REAR, 1, 3);
        assertTrue(hover.contains("; ECU trim -" + percent + ".0 % stays; "), hover);
    }

    /** Locks a cell of the rear table with no readings. */
    private static void lock(VeTrimRide ride) {
        JTable grid = ride.rig.pane.tableView.grids.get(REAR).table;
        grid.changeSelection(grid.getRowCount() - 1 - HIGH_LOAD, 1 + 3, false, false);
        ride.rig.pane.tableView.lock.actionPerformed(null);
    }

    private static void learned(VeTrimRide ride, double trim) {
        ride.rig.ecu.trims = new double[][][]{VeAutotuneTestModel.trims(trim), VeAutotuneTestModel.trims(trim)};
    }

    /** @param percent the trim a done cell names, 0 for none */
    private static void assertNamed(VeTrimRide ride, int percent, String done) {
        assertEquals(done + (percent == 0 ? "" : TRIM_LINE + "+" + percent + " %"), line(ride, 1, 1));
        String hover = ride.hover(REAR, 1, 1);
        assertTrue(hover.startsWith("Done: reads within ± 2 % AFR error of its target"
            + (percent == 0 ? "" : " without the ECU's trim") + ", so it is left alone; "), hover);
        assertEquals(percent != 0, hover.contains("; ECU trim +" + percent + ".0 % stays; "), hover);
        assertEquals(percent != 0, hover.contains("ECU trim"), hover);
    }

    /** A narrow box leaves the trim out first, then the AFR difference, then "Average". */
    @Test
    void aNarrowBoxDropsTheTrimFirst() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            JLabel label = new JLabel();
            FontMetrics metrics = label.getFontMetrics(label.getFont());
            String[] shorter = {"Average on target · band ± 2 % · (0.000 λ) · ECU trim +8 %",
                "Average on target · band ± 2 % · (0.000 λ)", "Average on target · band ± 2 %", "on target · band ± 2 %"};
            for (int i = 1; i < shorter.length; i++) {
                assertEquals(shorter[i], VeCellTarget.fitted(shorter[0], metrics, metrics.stringWidth(shorter[i])));
            }
        });
    }

    /** A lost link, its return with the trims read again and an engine that stops change nothing of the judgement. */
    @Test
    void theLinkAndTheEngineMayStop() throws Exception, IniParsingException {
        for (double trim : TRIMS) {
            VeTrimRide.on(trim, 2, ride -> {
                session(ride);
                String live = box(ride);
                List<String> cells = shown(ride, View.values());
                ride.stop();
                ride.rig.disconnect();
                ride.upToDate();
                assertEquals(live, box(ride), trim + ": no link");
                assertEquals(cells, shown(ride, View.values()), trim + ": no link");
                ride.rig.ecu.connection = new Object();
                ride.rig.link();
                ride.idle(3);
                ride.upToDate();
                assertEquals(live, box(ride), trim + ": the link is back");
                assertEquals(cells, shown(ride, View.values()), trim + ": the link is back");
                ride.engineStops();
                assertEquals(live, box(ride), trim + ": the engine stopped");
                assertEquals(cells, shown(ride, View.values()), trim + ": the engine stopped");
                ride.engineRuns();
                ride.start();
                assertEquals(live, box(ride), trim + ": the next Start");
            });
        }
    }

    /** A band or a step the operator sets after Stop counts at once, as it does for the next Start. */
    @Test
    void theLimitsCountAsTheyAreSetAfterStop() throws Exception, IniParsingException {
        VeTrimRide.on(8, 2, ride -> {
            ride.start();
            ride.hold(1, 3, 2);
            ride.stop();
            assertTrue(ride.hover(REAR, 1, 3).contains("a new Start takes out 5 %;"), ride.hover(REAR, 1, 3));
            // The leaner step at high load may not be the larger one, so it goes first.
            ride.rig.pane.limitsPanel.fields[VeLimits.Setting.STEP_LEANER_HIGH_LOAD.ordinal()].setText("4");
            ride.rig.pane.limitsPanel.fields[VeLimits.Setting.STEP.ordinal()].setText("4");
            ride.upToDate();
            assertTrue(ride.hover(REAR, 1, 3).contains("a new Start takes out 4 %;"), ride.hover(REAR, 1, 3));
        });
        VeTrimRide.on(-8, 2, ride -> {
            session(ride);
            ride.stop();
            assertEquals(2, counts(ride)[1]);
            List<String> stillOff = cellsOf(ride, REAR, Look.STILL_OFF);
            ride.rig.pane.limitsPanel.doneWithin.setText("4");
            ride.upToDate();
            int[] wider = counts(ride);
            assertEquals(0, wider[1], "3.3 % rich is inside 4 %");
            for (String cell : stillOff) {
                String[] at = cell.split("/");
                String hover = ride.hover(REAR, Integer.parseInt(at[0]), Integer.parseInt(at[1]));
                assertTrue(hover.startsWith("Done"), hover);
            }
            ride.start();
            assertArrayEquals(wider, counts(ride));
        });
    }

    /** Edited in Tuning after Stop a cell starts again; those not beside it keep their judgement, and Start agrees. */
    @Test
    void aCellEditedInTuningStartsAgain() throws Exception, IniParsingException {
        for (double trim : TRIMS) {
            VeTrimRide.on(trim, 2, ride -> {
                session(ride);
                ride.stop();
                List<String> done = cellsOf(ride, REAR, Look.DONE);
                assertTrue(done.remove("0/1"));
                List<String> front = cellsOf(ride, FRONT, Look.DONE);
                ride.rig.ecu.edit(image -> VeAutotuneLivePaneTest.setRear(image, 0, 1, 60));
                ride.upToDate();
                assertNotEquals(Look.DONE, ride.look(REAR, 0, 1));
                assertFalse(ride.hover(REAR, 0, 1).contains("Needs"), ride.hover(REAR, 0, 1));
                assertTrue(done.containsAll(cellsOf(ride, REAR, Look.DONE)), "no other cell becomes done");
                assertTrue(cellsOf(ride, REAR, Look.DONE).contains("2/2"));
                assertEquals(front, cellsOf(ride, FRONT, Look.DONE));
                String box = box(ride);
                ride.start();
                assertEquals(box, box(ride), "the next Start");
            });
        }
    }

    /** Restore starting VE empties the cells the session changed; the others stay done, and Start agrees. */
    @Test
    void afterRestoreTheCellsAreJudgedAsTheNextStartDoes() throws Exception, IniParsingException {
        for (double trim : TRIMS) {
            VeTrimRide.on(trim, 2, ride -> {
                session(ride);
                ride.stop();
                ride.rig.pane.restore.doClick();
                ride.idle(0.5);
                ride.upToDate();
                assertEquals(VeLiveWriter.State.RESTORED, ride.rig.pane.writer.state());
                assertEquals(50, ride.ve(REAR, 1, 1), 1e-9);
                assertEquals(Look.NO_DATA, ride.look(REAR, 1, 1));
                assertEquals(Look.DONE, ride.look(REAR, 1, 2), "never changed");
                String box = box(ride);
                ride.start();
                assertEquals(box, box(ride), "the next Start");
            });
        }
    }

    /** Reset data and Apply end what the views show of the session: from there on they are Apply's plan. */
    @Test
    void resetDataAndApplyEndTheSessionsView() throws Exception, IniParsingException {
        for (boolean apply : new boolean[]{false, true}) {
            VeTrimRide.on(8, 2, ride -> {
                session(ride);
                ride.stop();
                if (apply) {
                    // Apply writes what a preview found, so one is pressed first.
                    assertFalse(ride.rig.pane.apply.isEnabled());
                    ride.rig.pane.preview.doClick();
                    ride.rig.pane.preview.doClick();
                    ride.engineStops();
                    ride.rig.pane.chooser = (parent, initial, planFor) -> initial;
                    assertTrue(ride.rig.pane.apply.isEnabled(), ride.rig.pane.applyBlocked());
                    ride.rig.pane.apply.doClick();
                    ride.engineStops();
                    assertEquals(54, ride.ve(REAR, 1, 1), 0.1, "50 with the trim and the data folded in");
                } else {
                    ride.rig.pane.reset.doClick();
                }
                ride.upToDate();
                assertArrayEquals(new int[4], counts(ride));
                ride.engineRuns();
                ride.rig.pane.preview.doClick();
                ride.hold(1, 2, 8);
                ride.upToDate();
                String hover = ride.hover(REAR, 1, 2);
                assertFalse(hover.contains("Start"), hover);
                if (!apply) {
                    assertTrue(hover.startsWith("Needs about 7.4 % less fuel; Apply takes out 7.4 %."), hover);
                }
            });
        }
    }
}
