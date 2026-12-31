package com.rusefi.ui.widgets.tune;

import com.rusefi.ini.reader.IniParsingException;
import org.junit.jupiter.api.Test;

import javax.swing.*;

import static com.rusefi.ui.widgets.tune.VeStartFuelRide.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * [tag:ve_restore_after_move] What the tab says of the cells and the data once a move of the learned trims cleared them
 * after a session ([tag:ve_after_stop], [tag:ve_locked_fit]), and once Restore starting VE wrote a VE that is not the
 * one of Start.
 */
class VeRestoreAfterMoveTextsTest {
    /** 70 kPa, 2000 RPM: locked; it needs 4 % more fuel than at Start. */
    private static final int[] LOCKED = {2, 1};
    private static final String RESTORED = "VE cells were restored: they and the cells around them lost their data; the "
        + "rest is kept.";

    private interface Move {
        void run(VeStartFuelRide ride);
    }

    private static final Move[] MOVES = {VeStartFuelRide::apply, VeStartFuelRide::moveTrims};

    private static void lock(VeStartFuelRide ride) {
        VeTableView view = ride.rig.pane.tableView;
        for (int table = 0; table < 2; table++) {
            JTable grid = view.grids.get(table).table;
            grid.changeSelection(grid.getRowCount() - 1 - LOCKED[0], LOCKED[1] + 1, false, false);
            view.lock.actionPerformed(null);
            assertTrue(ride.rig.pane.tunesForUnitTest().get(table).isLocked(LOCKED[0], LOCKED[1]));
            ride.need[table][LOCKED[0]][LOCKED[1]] *= 1.04;
        }
    }

    private static VeTableCells.Source source(VeStartFuelRide ride) {
        VeAutotunePane pane = ride.rig.pane;
        pane.tableView.cells().invalidate();
        pane.refresh();
        pane.tableView.refresh();
        pane.showSession(true);
        return pane.tableView.cells().source();
    }

    /** The cell box: its state, and its line. */
    private static String box(VeStartFuelRide ride, int[] cell) {
        VeTableCells.Source source = source(ride);
        String line = VeCockpit.detail(source, REAR, cell[0], cell[1], VeTableCells.View.VE);
        return VeCockpit.cellStatus(source, REAR, cell[0], cell[1]).text + (line.isEmpty() ? "" : ": " + line);
    }

    /** Preview only, held at this cell. */
    private static void collect(VeStartFuelRide ride, int[] cell) {
        ride.rig.pane.preview.doClick();
        assertTrue(ride.rig.pane.collect.isSelected());
        ride.hold(cell, 8);
        ride.rig.pane.preview.doClick();
        ride.hold(NEVER, 1);
    }

    private static void type(VeStartFuelRide ride, int[] cell, double ve) {
        for (int table = 0; table < 2; table++) {
            VeAutotune tune = ride.rig.pane.tunesForUnitTest().get(table);
            ride.rig.ecu.edit(image -> tune.writeVe(image, cell[0], cell[1], ve));
        }
        ride.engineStops();
        assertEquals(ve, ride.ve(REAR, cell), 1e-9);
    }

    /** Data collected after the move: the line says that the VE was restored, not edited, and an edit is still one. */
    @Test
    void theDataLineSaysThatTheVeWasRestored() throws Exception, IniParsingException {
        for (double trim : new double[]{8, -8}) {
            for (Move move : MOVES) {
                VeStartFuelRide.on(trims(trim), ride -> {
                    ride.session();
                    move.run(ride);
                    collect(ride, SESSION);
                    ride.restore();
                    assertEquals(trim < 0 ? 46 : 54, ride.ve(REAR, SESSION), 0.15, "not the 50.0 of Start");
                    assertEquals(RESTORED, ride.rig.pane.dataState.getText(), trim + " %");
                    type(ride, SESSION, 51);
                    assertEquals("VE cells were edited in Tuning: 18 cells around them lost their data; the rest is kept.",
                        ride.rig.pane.dataState.getText(), trim + " %");
                });
            }
        }
    }

    /** The move read the tables again: no view compares with Start any more, and none names a trim that was cleared. */
    @Test
    void theTablesStartAnewWithTheMove() throws Exception, IniParsingException {
        for (double trim : new double[]{8, -8}) {
            for (Move move : MOVES) {
                VeStartFuelRide.on(trims(trim), ride -> {
                    ride.session();
                    assertTrue(box(ride, SESSION).contains("ECU trim"), box(ride, SESSION));
                    assertTrue(source(ride).sinceStart(REAR, SESSION[0], SESSION[1]) > 0.05);
                    assertTrue(ride.rig.pane.resultCard.isVisible());
                    move.run(ride);
                    noData(ride, trim + " %, moved");
                    ride.restore();
                    noData(ride, trim + " %, restored");
                    ride.start();
                    assertEquals(0, source(ride).sinceStart(REAR, SESSION[0], SESSION[1]), 1e-9);
                    ride.hold(SESSION, 20);
                    double added = ride.need[REAR][SESSION[0]][SESSION[1]] / ride.startFuel[REAR][SESSION[0]][SESSION[1]] - 1;
                    assertEquals(added, source(ride).sinceStart(REAR, SESSION[0], SESSION[1]), 0.003,
                        "the next session counts from the VE Restore wrote");
                });
            }
        }
    }

    private static void noData(VeStartFuelRide ride, String when) {
        VeTableCells.Source source = source(ride);
        assertEquals("Done 0 · Still off 0 · Ride more 0 · No data yet 20", plain(ride.rig.pane.cockpit.countsForUnitTest()), when);
        assertFalse(ride.rig.pane.resultCard.isVisible(), when);
        for (int table = 0; table < 2; table++) {
            for (int row = 0; row < ROWS; row++) {
                for (int col = 0; col < COLS; col++) {
                    assertTrue(Double.isNaN(source.sinceStart(table, row, col)), when);
                    assertEquals(0, source.lastTrim(table, row, col), when);
                    assertEquals("", ride.rig.pane.tableView.textForUnitTest(table, VeTableCells.View.CHANGE, row, col),
                        when);
                }
            }
        }
    }

    /** The locked cell's line: the trim the ECU has now, and the VE that gives the fuel it needs with that trim. */
    @Test
    void theLockedCellNamesTheVeThatFitsNow() throws Exception, IniParsingException {
        for (double trim : new double[]{8, -8}) {
            VeStartFuelRide.on(trims(trim), ride -> {
                String at = trim + " %";
                ride.hold(NEVER, 2);
                lock(ride);
                ride.start();
                ride.hold(LOCKED, 8);
                ride.stop();
                String own = trim < 0 ? "-7.8 %" : "+8.2 %";
                assertEquals("Locked: Reads 4.0 % lean · VE 52.0 would fit · ECU trim " + own, box(ride, LOCKED), at);
                ride.moveTrims();
                assertEquals("Locked", box(ride, LOCKED), at + ": the tables start anew");
                collect(ride, LOCKED);
                ride.learned(LOCKED, 0.03);
                ride.engineStops();
                // Its data was measured without that trim; the VE that fits holds as much less.
                String fits = trim < 0 ? "46.5" : "54.6";
                assertTrue(box(ride, LOCKED).contains("VE " + fits + " would fit, now "), box(ride, LOCKED));
                assertTrue(box(ride, LOCKED).endsWith("ECU trim +3 %"), box(ride, LOCKED));
                ride.restore();
                ride.assertFuelOfStart(at);
                double restored = trim < 0 ? 44.7 : 52.5;
                assertEquals(restored, ride.ve(REAR, LOCKED), 1e-9, at);
                assertEquals("Locked: VE " + fits + " would fit, now " + restored + " · measured before the edit",
                    box(ride, LOCKED), at);
                collect(ride, LOCKED);
                ride.engineStops();
                assertEquals("Locked: Reads " + (trim < 0 ? "4.1" : "4.0") + " % lean · VE " + fits + " would fit, now "
                    + restored + " · ECU trim +3 %", box(ride, LOCKED), at);
                type(ride, LOCKED, Double.parseDouble(fits));
                assertEquals(4, ride.percent(REAR, LOCKED), 0.15, "typed in, the cell has the fuel it needs");
            });
        }
    }

    /**
     * The move stopped after the clear and wrote no VE, so the tables still show the session. The trims are read again,
     * or cannot be read: either way no cell goes by the ones that were cleared.
     */
    @Test
    void theStoppedSessionDropsTheTrimsTheMoveCleared() throws Exception, IniParsingException {
        for (boolean reads : new boolean[]{true, false}) {
            VeStartFuelRide.on(trims(-8), ride -> {
                ride.hold(NEVER, 2);
                lock(ride);
                ride.start();
                ride.hold(LOCKED, 8);
                ride.hold(SESSION, 20);
                ride.hold(HIGH, 1);
                ride.stop();
                assertTrue(box(ride, SESSION).endsWith("ECU trim -7.9 %"), box(ride, SESSION));
                assertEquals("Locked: Reads 4.0 % lean · VE 52.0 would fit · ECU trim -7.8 %", box(ride, LOCKED));
                ride.engineStops();
                ride.rig.ecu.editsAllowed = false;
                ride.rig.pane.moveTrims.doClick();
                assertEquals(VeApplySequence.Phase.FAILED, ride.rig.pane.sequence.phase());
                assertEquals(1, ride.rig.ecu.resets, "the trims are cleared");
                assertTrue(ride.rig.pane.writer.session.tunes.contains(ride.rig.pane.tunesForUnitTest().get(REAR)));
                assertNull(ride.rig.pane.trimsForUnitTest(), "none are known until the next read");
                assertFalse(box(ride, SESSION).contains("ECU trim"), box(ride, SESSION));
                assertTrue(box(ride, LOCKED).contains(VeTableCells.TRIM_UNKNOWN), box(ride, LOCKED));
                ride.rig.ecu.readWorks = reads;
                ride.hold(NEVER, 1);
                ride.engineStops();
                assertEquals(reads, ride.rig.pane.trimsForUnitTest() != null);
                assertFalse(box(ride, SESSION).contains("ECU trim"), box(ride, SESSION));
                assertEquals(0, source(ride).lastTrim(REAR, NEVER[0], NEVER[1]));
                assertEquals(!reads, box(ride, LOCKED).contains(VeTableCells.TRIM_UNKNOWN), box(ride, LOCKED));
                assertFalse(box(ride, LOCKED).contains("-7.8"), box(ride, LOCKED));
                ride.rig.ecu.editsAllowed = true;
                ride.rig.ecu.readWorks = true;
                ride.engineStops();
                assertTrue(ride.rig.pane.restore.isEnabled());
                ride.restore();
                ride.assertFuelOfStart("read again: " + reads);
            });
        }
    }

    /**
     * The trims were moved before Start, the ECU did not save the cleared ones, and a restart brings them back below the
     * stopped session's cells: the check clears them, and no cell goes by them then, also where the read after it fails.
     */
    @Test
    void theStoppedSessionDropsTheTrimsTheCheckCleared() throws Exception, IniParsingException {
        for (boolean reads : new boolean[]{true, false}) {
            VeStartFuelRide.on(trims(-8), ride -> {
                ride.storesTrims = false;
                ride.hold(NEVER, 2);
                ride.moveTrims();
                ride.start();
                ride.hold(SESSION, 20);
                ride.stop();
                ride.engineStops();
                assertEquals(1, ride.rig.ecu.resets, "moved before Start");
                assertFalse(box(ride, SESSION).contains("ECU trim"), box(ride, SESSION));
                int saves = ride.rig.ecu.saves;
                ride.rig.ecu.link = new VeApplySequenceTest.FakeEcu.Link(0.5, () -> ride.rig.time);
                ride.keyCycle();
                assertTrue(box(ride, SESSION).contains("ECU trim"), "they are back: " + box(ride, SESSION));
                for (int i = 0; i < 100 && ride.rig.ecu.saves == saves; i++) {
                    ride.rig.time += 0.1;
                    ride.rig.ecu.pump(ride.rig.time);
                    ride.rig.pane.tickDebt(ride.rig.time);
                }
                assertEquals(VeTrimDebtCheck.Phase.SAVING, ride.rig.pane.debtCheck.phase());
                ride.rig.ecu.readWorks = reads;
                ride.engineStops();
                ride.engineStops();
                assertEquals(2, ride.rig.ecu.resets, "the old trims were back, and are cleared");
                assertTrue(ride.rig.pane.writer.session.tunes.contains(ride.rig.pane.tunesForUnitTest().get(REAR)));
                assertEquals(reads, ride.rig.pane.trimsForUnitTest() != null);
                assertFalse(box(ride, SESSION).contains("ECU trim"), box(ride, SESSION));
                assertEquals(0, source(ride).lastTrim(REAR, NEVER[0], NEVER[1]));
            });
        }
    }
}
