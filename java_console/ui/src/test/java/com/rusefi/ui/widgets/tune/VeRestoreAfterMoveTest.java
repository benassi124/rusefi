package com.rusefi.ui.widgets.tune;

import com.opensr5.ConfigurationImage;
import com.rusefi.core.preferences.storage.Node;
import com.rusefi.ini.reader.IniParsingException;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Map;

import static com.rusefi.ui.widgets.tune.VeStartFuelRide.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * [tag:ve_restore_after_move] Restore starting VE after a session, once Apply to ECU or Move trims moved the ECU's
 * learned trims into the VE and cleared them: the fuel of every cell against Start, both cylinders.
 */
class VeRestoreAfterMoveTest {
    private static final int[][] CELLS = {SESSION, PREVIEW, NEVER, HIGH};
    private static final String TRIMS_IN = "The starting VE comes back with the learned trims already moved in, so fuel is "
        + "as at Start. Undo in Tuning further back would bring back a VE without the trims.";
    private static final String BACK = "The starting VE is back in the ECU. Live tuning stopped.";
    private static final String TRIMS_BACK = "The ECU holds the learned trims again that were moved into the VE, so the "
        + "starting VE is written back without them: fuel is as at Start.";
    private static final String NEEDS_TRIMS = "Some cells count on trims the ECU learned since: they run leaner if it is "
        + "switched off before it has saved them.";
    private static final String OTHER_ECU = "Nothing was restored: live tuning started again or the ECU changed. Press "
        + "Restore starting VE again.";

    private static final String ADJUSTED = "The starting VE is written back, adjusted for the trims the ECU learned since: "
        + "fuel is as at Start.";
    /** The cells the ECU has a trim in, for a ride where it has none elsewhere; the last two are never ridden. */
    private static final int[][] TRIMMED = {SESSION, PREVIEW, {2, 1}, {2, 3}, {3, 1}, HIGH};

    /** Trims about this large, in percent, in {@link #TRIMMED} alone. */
    private static double[][][] few(double percent) {
        double[][][] trims = trims(0);
        for (int i = 0; i < TRIMMED.length; i++) {
            trims[REAR][TRIMMED[i][0]][TRIMMED[i][1]] = percent / 100 + 0.00073 * i;
            trims[FRONT][TRIMMED[i][0]][TRIMMED[i][1]] = percent / 100 + 0.00073 * i + 0.00031;
        }
        return trims;
    }

    /** A session that rides {@link #TRIMMED} but the last two, and stays live. */
    private static void rideMost(VeStartFuelRide ride) {
        ride.hold(NEVER, 2);
        ride.start();
        for (int i = 0; i < TRIMMED.length - 2; i++) {
            ride.hold(TRIMMED[i], 25);
        }
        ride.need[REAR][SESSION[0]][SESSION[1]] *= 1.03;
        ride.need[FRONT][SESSION[0]][SESSION[1]] *= 1.03;
        ride.hold(SESSION, 25);
        ride.hold(NEVER, 1);
    }

    /** What the tab says of the move's record. */
    private static String record(VeStartFuelRide ride) {
        return plain(ride.rig.pane.applyState.getText());
    }

    private static boolean recorded(VeStartFuelRide ride) {
        return !ride.settings.getChild(VeTrimDebt.NODE).getConfig().isEmpty();
    }

    /** The tab's live line. */
    private static String says(VeStartFuelRide ride) {
        return plain(ride.rig.pane.liveState.getText());
    }

    private static void restored(VeStartFuelRide ride, double trim) {
        ride.restore();
        ride.assertFuelOfStart(trim + " %");
        for (int table = 0; table < 2; table++) {
            for (int[] cell : CELLS) {
                assertEquals(0, ride.percent(table, cell), 0.15);
            }
        }
        assertEquals(TRIMS_IN + "  " + BACK, says(ride));
    }

    @Test
    void theFuelAfterApplyAndRestore() throws Exception, IniParsingException {
        for (double trim : new double[]{8, -8}) {
            VeStartFuelRide.on(trims(trim), ride -> {
                ride.session();
                ride.apply();
                assertEquals(1, ride.rig.ecu.resets, "the trims are cleared");
                assertEquals(0, ride.percent(REAR, NEVER), 0.15, "Apply itself keeps the fuel");
                restored(ride, trim);
                assertTrue(ride.asked.isEmpty(), "the engine is stopped");
            });
        }
    }

    @Test
    void theFuelAfterMoveTrimsAndRestore() throws Exception, IniParsingException {
        for (double trim : new double[]{8, -8}) {
            VeStartFuelRide.on(trims(trim), ride -> {
                ride.session();
                ride.moveTrims();
                assertEquals(1, ride.rig.ecu.resets, "the trims are cleared");
                assertEquals(0, ride.percent(REAR, NEVER), 0.15, "the move itself keeps the fuel");
                restored(ride, trim);
                assertTrue(ride.asked.isEmpty(), "the engine is stopped");
            });
        }
    }

    /** On a running engine the question counts the cells the session and Apply gave fuel, not every cell with a trim. */
    @Test
    void theQuestionCountsOnlyTheCellsThatGetLess() throws Exception, IniParsingException {
        for (double trim : new double[]{8, -8}) {
            VeStartFuelRide.on(trims(trim), ride -> {
                ride.session();
                ride.apply();
                ride.hold(NEVER, 2);
                ConfigurationImage before = ride.rig.ecu.ram.clone();
                ride.restore();
                int cells = 0;
                double largest = 0;
                for (int table = 0; table < 2; table++) {
                    for (int row = 0; row < ROWS; row++) {
                        for (int col = 0; col < COLS; col++) {
                            double cut = 1 - ride.ve(table, row, col) / veIn(before, table, row, col);
                            cells += cut > 1e-9 ? 1 : 0;
                            largest = Math.max(largest, cut);
                        }
                    }
                }
                assertTrue(cells >= 4 && cells < 2 * ROWS * COLS / 2, "the ridden cells and their neighbours: " + cells);
                assertEquals(Arrays.asList(VeLiveWindow.restoreQuestion(cells, largest, true, "")), ride.asked);
                assertEquals(veIn(before, REAR, NEVER[0], NEVER[1]), ride.ve(REAR, NEVER), 1e-9);
                ride.assertFuelOfStart("the engine runs");
            });
        }
    }

    /** The fuel of Start holds the trim a cell had at Start, not the one that was moved. */
    @Test
    void whatTheEcuLearnedBetweenStopAndApplyIsNotCountedIn() throws Exception, IniParsingException {
        VeStartFuelRide.on(trims(8), ride -> {
            ride.session();
            ride.learned(NEVER, 0.12);
            ride.learned(HIGH, -0.03);
            ride.apply();
            assertTrue(ride.ve(REAR, NEVER) > 54.5, "the trim of now is moved");
            ride.restore();
            ride.assertFuelOfStart("learned before Apply");
            assertEquals(54, ride.ve(REAR, NEVER), 0.15, "8 %, not 12 %");
        });
    }

    @Test
    void aSecondApplyAfterTheEcuLearnedAgain() throws Exception, IniParsingException {
        for (double trim : new double[]{8, -8}) {
            VeStartFuelRide.on(trims(trim), ride -> {
                ride.session();
                ride.apply();
                ride.learned(NEVER, 0.05);
                ride.learned(HIGH, -0.03);
                ride.need[REAR][PREVIEW[0]][PREVIEW[1]] *= 1.05;
                ride.need[FRONT][PREVIEW[0]][PREVIEW[1]] *= 1.05;
                ride.apply();
                assertEquals(2, ride.rig.ecu.resets);
                assertEquals(0, ride.rig.ecu.trims[REAR][NEVER[0]][NEVER[1]], 0);
                ride.restore();
                ride.assertFuelOfStart(trim + " %, after two moves");
            });
        }
    }

    /** The trims the ECU learned since the move count on top of what Restore writes. */
    @Test
    void whatTheEcuLearnedSinceTheMoveIsTakenOff() throws Exception, IniParsingException {
        VeStartFuelRide.on(trims(8), ride -> {
            ride.session();
            ride.apply();
            ride.learned(NEVER, 0.04);
            ride.learned(HIGH, -0.05);
            ride.restore();
            ride.assertFuelOfStart("learned since");
            ride.keyCycle();
            ride.assertFuelOfStart("its trims are saved with the Burn");
        });
    }

    /** What was not known at Start: the stored trims landed only once the engine ran, after the session. */
    @Test
    void trimsThatWereNotReadAtStartAreTheMovedOnes() throws Exception, IniParsingException {
        double[][][] stored = trims(8);
        VeStartFuelRide.on(VeApplySequenceTest.FakeEcu.copy(stored), ride -> {
            ride.load.put(VeLtftTrims.LOAD_PENDING, 0.0);
            ride.load.put(VeLtftTrims.LOAD_ERROR, 1.0);
            ride.load.put(VeLtftTrims.SD_PRESENT, 1.0);
            ride.load.put(VeLtftTrims.HITS, 0.0);
            ride.noteFuel();
            double[][][] fuel = ride.startFuel;
            ride.rig.ecu.trims = trims(0);
            ride.restarts(ride.rig.ecu.working);
            ride.rig.ecu.trims = trims(0);
            ride.rig.pane.refresh();
            ride.engineStops();
            ride.rig.pane.start.doClick();
            assertTrue(ride.rig.pane.liveActive(), says(ride));
            ride.rig.pane.start.doClick();
            assertFalse(ride.rig.pane.liveActive());
            ride.rig.ecu.trims = VeApplySequenceTest.FakeEcu.copy(stored);
            ride.hold(NEVER, 5);
            ride.moveTrims();
            assertEquals(54, ride.ve(REAR, NEVER), 0.15);
            ride.learned(NEVER, 0.04);
            ride.hold(NEVER, 3);
            ride.engineStops();
            ride.startFuel = fuel;
            ride.restore();
            ride.assertFuelOfStart("the moved trims count");
        });
    }

    /** With "Apply Correction" off at Start the trims were no part of the fuel: Restore writes the starting VE. */
    @Test
    void trimsTheEcuDidNotApplyAtStartAreNoPartOfItsFuel() throws Exception, IniParsingException {
        VeStartFuelRide.on(trims(8), false, new Node(), ride -> {
            byte[] start = ride.rig.ecu.ram.getRange(18, 80);
            ride.session();
            ride.rig.ecu.edit(image -> image.getContent()[139] |= 4);
            ride.engineStops();
            ride.hold(NEVER, 2);
            ride.moveTrims();
            assertEquals(54, ride.ve(REAR, NEVER), 0.15);
            ride.restore();
            assertArrayEquals(start, ride.rig.ecu.ram.getRange(18, 80));
            ride.assertFuelOfStart("no trims at Start");
        });
    }

    /** "Apply Correction" switched off after the move: the VE alone gives the fuel of Start. */
    @Test
    void theCorrectionSwitchedOffAfterTheMove() throws Exception, IniParsingException {
        VeStartFuelRide.on(trims(8), ride -> {
            ride.session();
            ride.moveTrims();
            ride.learned(NEVER, 0.04);
            ride.rig.ecu.edit(image -> image.getContent()[139] &= ~4);
            ride.engineStops();
            ride.restore();
            ride.assertFuelOfStart("no trims now");
        });
    }

    /** A large negative trim at high load that Apply cleared but left out of the VE starved the cell: it stays out. */
    @Test
    void aLargeNegativeTrimLeftOutStaysOut() throws Exception, IniParsingException {
        VeStartFuelRide.on(with(trims(8), HIGH, -0.2), ride -> {
            ride.session();
            ride.apply();
            assertEquals(50, ride.ve(REAR, HIGH), 1e-9, "left out: the cell gets more fuel than before");
            ride.restore();
            assertEquals(50, ride.ve(REAR, HIGH), 1e-9, "never its fuel of Start, 20 % less");
            assertEquals(60, ride.ve(FRONT, HIGH), 1e-9);
            assertEquals(TRIMS_IN.replace("as at Start.", "as at Start, or richer where an old negative trim was cleared.")
                + "  " + BACK, says(ride));
            for (int table = 0; table < 2; table++) {
                for (int row = 0; row < ROWS; row++) {
                    for (int col = 0; col < COLS; col++) {
                        if (row != HIGH[0] || col != HIGH[1]) {
                            ride.assertFuelOfStart("every other cell", table, row, col);
                        }
                    }
                }
            }
        });
    }

    /** The tuner had it folded into the VE all the same: it is part of the fuel then. */
    @Test
    void aLargeNegativeTrimTheTunerFoldedIsCountedIn() throws Exception, IniParsingException {
        VeStartFuelRide.on(with(trims(8), HIGH, -0.2), ride -> {
            ride.session();
            ride.rig.fold = true;
            ride.moveTrims();
            assertEquals(40, ride.ve(REAR, HIGH), 1e-9);
            ride.restore();
            ride.assertFuelOfStart("folded");
        });
    }

    /**
     * A negative trim cleared by hand that still reads zero at the move is not brought back; a positive one is part of the
     * fuel.
     */
    @Test
    void trimsClearedByHandBeforeTheMove() throws Exception, IniParsingException {
        VeStartFuelRide.on(with(trims(8), NEVER, -0.09), ride -> {
            ride.session();
            ride.learned(NEVER, 0);
            ride.learned(HIGH, 0);
            ride.apply();
            ride.restore();
            assertEquals(50, ride.ve(REAR, NEVER), 1e-9, "the negative trim stays out");
            ride.assertFuelOfStart("positive", REAR, HIGH[0], HIGH[1]);
            ride.assertFuelOfStart("not cleared", REAR, PREVIEW[0], PREVIEW[1]);
        });
    }

    /** Apply was not burned and the ECU restarts: its flash holds the VE of the session and the old trims. */
    @Test
    void aRestartWithoutABurn() throws Exception, IniParsingException {
        VeStartFuelRide.on(trims(8), ride -> {
            byte[] start = ride.rig.ecu.ram.getRange(18, 80);
            ride.session();
            ride.apply();
            ride.keyCycle();
            assertEquals(0, ride.percent(REAR, NEVER), 0.01);
            assertTrue(ride.percent(REAR, SESSION) > 3, "what the session burned");
            assertEquals(VeTrimDebtCheck.BELONG, record(ride));
            ride.restore();
            assertArrayEquals(start, ride.rig.ecu.ram.getRange(18, 80), "the VE of Start, to the byte");
            ride.assertFuelOfStart("the trims are back");
            assertEquals(TRIMS_BACK + "  " + BACK, says(ride));
            ride.keyCycle();
            ride.assertFuelOfStart("burned");
            assertEquals(1, ride.rig.ecu.resets, "the trims belong to this VE: nothing clears them");
        });
    }

    /**
     * Not burned either, but the ECU saved its cleared trims by itself: after the restart its old VE runs without the
     * trims, and Restore brings the fuel of Start back all the same.
     */
    @Test
    void aRestartAfterTheEcuSavedTheClearedTrims() throws Exception, IniParsingException {
        for (double trim : new double[]{8, -8}) {
            VeStartFuelRide.on(trims(trim), ride -> {
                ride.session();
                ride.apply();
                ride.flashTrims = trims(0);
                ride.keyCycle();
                assertEquals(trim > 0 ? -7.5 : 8.5, ride.percent(REAR, NEVER), 0.3, "the VE runs without its trims");
                ride.restore();
                ride.assertFuelOfStart(trim + " %");
                ride.keyCycle();
                ride.assertFuelOfStart(trim + " %, burned");
            });
        }
    }

    /**
     * The session tuned exactly the trims into the VE, the usual case where the ECU's trims were right: what Restore
     * writes then is the VE Apply started from. It holds the trims all the same.
     */
    @Test
    void theSessionTunedJustTheTrimsIntoTheVe() throws Exception, IniParsingException {
        int[][] ridden = {SESSION, {1, 3}, {2, 1}, {2, 3}, {3, 2}, {3, 4}};
        double[][][] trims = trims(0);
        for (int i = 0; i < ridden.length; i++) {
            trims[REAR][ridden[i][0]][ridden[i][1]] = 0.0803 + i * 0.00011;
            trims[FRONT][ridden[i][0]][ridden[i][1]] = 0.0797 - i * 0.00011;
        }
        VeStartFuelRide.on(trims, ride -> {
            for (int table = 0; table < 2; table++) {
                ride.need[table][SESSION[0]][SESSION[1]] = ride.fuel(table, SESSION[0], SESSION[1]);
                ride.need[table][PREVIEW[0]][PREVIEW[1]] = ride.fuel(table, PREVIEW[0], PREVIEW[1]);
            }
            ride.hold(NEVER, 2);
            ride.start();
            for (int[] cell : ridden) {
                ride.hold(cell, 25);
            }
            ride.stop();
            byte[] tuned = ride.rig.ecu.ram.getRange(18, 80);
            ride.storesTrims = false;
            ride.moveTrims();
            assertEquals(8, ride.percent(REAR, SESSION), 0.3, "the trim counted twice, as after every session");
            ride.restore();
            assertArrayEquals(tuned, ride.rig.ecu.ram.getRange(18, 80), "the trim-free VE of the move's record");
            ride.assertFuelOfStart("restored");
            assertEquals("", debtLine(ride), "it is not said to run without its trims");
            ride.keyCycle();
            ride.hold(NEVER, 3);
            ride.assertFuelOfStart("the old trims are back on a VE that holds them, and cleared");
            assertEquals(2, ride.rig.ecu.resets);
        });
    }

    /** Undo in Tuning before the ECU took Restore's write: nothing of it counts, and the next press is as good. */
    @Test
    void aRestoreTheEcuNeverTook() throws Exception, IniParsingException {
        VeStartFuelRide.on(trims(8), ride -> {
            ride.session();
            ride.apply();
            ConfigurationImage applied = ride.rig.ecu.working.clone();
            ride.rig.ecu.upload = false;
            ride.pressRestore();
            assertEquals(VeLiveWriter.State.RESTORING, ride.rig.pane.writer.state());
            assertEquals(TRIMS_IN + "  Restoring the starting VE.", says(ride));
            ride.undoTo(applied);
            assertEquals(VeLiveWriter.State.STOPPED, ride.rig.pane.writer.state());
            assertTrue(says(ride).startsWith("Live tuning stopped: the VE tables were changed outside live tuning"),
                "nothing says that fuel is as at Start: " + says(ride));
            ride.rig.ecu.upload = true;
            ride.restore();
            ride.assertFuelOfStart("the second press");
            ride.keyCycle();
            ride.assertFuelOfStart("burned");
        });
    }

    /** Tuning sends its tune to the restarted ECU, which loaded the old trims: they count twice until Restore. */
    @Test
    void theTrimsAreBackOnTheAppliedVe() throws Exception, IniParsingException {
        VeStartFuelRide.on(trims(8), ride -> {
            byte[] start = ride.rig.ecu.ram.getRange(18, 80);
            ride.session();
            ride.apply();
            ride.restarts(ride.rig.ecu.working.clone());
            assertEquals(8, ride.percent(REAR, NEVER), 0.3, "twice");
            ride.restore();
            assertArrayEquals(start, ride.rig.ecu.ram.getRange(18, 80), "the VE of Start, to the byte");
            ride.assertFuelOfStart("trims back");
            assertEquals(TRIMS_BACK + "  " + BACK, says(ride));
            ride.keyCycle();
            ride.assertFuelOfStart("burned");
            assertEquals(1, ride.rig.ecu.resets, "the trims belong to this VE: nothing clears them");
        });
    }

    /** What becomes of a Restore that was pressed while the old trims count on top of the moved ones. */
    private enum Then {
        /** The ECU never took it, and it was undone. */
        NOT_TAKEN,
        /** Tuning held it back in Manual write mode, and it was undone. */
        MANUAL,
        /** The ECU took it, and one Undo in Tuning brought the VE of the move back. */
        TAKEN
    }

    /**
     * The ECU has the old trims on a VE that holds them, and Restore's VE goes away again: the move's record is still
     * there, so a Burn and a key cycle clear those trims, as without the press.
     */
    @Test
    void theRecordOutlastsARestoreThatIsUndone() throws Exception, IniParsingException {
        for (double trim : new double[]{8, -8}) {
            for (Then then : Then.values()) {
                String at = trim + " %, " + then;
                VeStartFuelRide.on(trims(trim), ride -> {
                    ride.session();
                    ride.apply();
                    ride.restarts(ride.rig.ecu.working.clone());
                    assertEquals(trim, ride.percent(REAR, NEVER), 0.4, at + ": twice");
                    pressAndUndo(ride, then, at);
                    assertEquals(trim, ride.percent(REAR, NEVER), 0.4, at + ": twice again");
                    ride.burn();
                    ride.keyCycle();
                    ride.hold(NEVER, 3);
                    assertEquals(0, ride.percent(REAR, NEVER), 0.15, at + ": the old trims are cleared");
                    assertEquals(0, ride.percent(REAR, HIGH), 0.15, at);
                    assertEquals(2, ride.rig.ecu.resets, at);
                });
            }
        }
    }

    /** What follows an Undo of Restore while the old trims are back, until the VE is burned. */
    private enum Later {
        /** One cell is edited. */
        EDIT,
        /** The VE is burned, then one cell is edited. */
        BURN_AND_EDIT,
        /** One Undo more, back to a VE that was burned with the trims in. */
        ANOTHER_UNDO,
        /** No edit: the whole table was scaled by hand before Restore. */
        SCALED_BEFORE,
        /** The Undo, an edit and the Burn, all with the tab hidden. */
        HIDDEN,
        /** The same, and the edit changes the whole table. */
        HIDDEN_WHOLE_TABLE,
        /** The same, and the tab is on screen again before the Burn. */
        SHOWN_AGAIN,
        /** No Undo: a tune with that VE, changed in every cell, is loaded from a file. */
        LOADED_TUNE,
        /** The console starts again before the edit. */
        CONSOLE_RESTART,
        /** Restore was followed by another session, which is undone too. */
        ANOTHER_SESSION
    }

    /** By hand, in Tuning: the whole VE table times this, or its first cell alone. The tab has not looked yet. */
    private static void edit(VeStartFuelRide ride, double scale, boolean table) {
        ride.rig.ecu.edit(image -> {
            for (int at = 18; at < (table ? 98 : 20); at += 2) {
                short value = image.getByteBuffer(at, 2).getShort();
                image.getByteBuffer(at, 2).putShort((short) Math.round(value * scale));
            }
        });
    }

    /**
     * An Undo of Restore brings back a VE that holds the trims, and so does every VE made from it: once such a VE is
     * burned, the old trims a key cycle loads are cleared.
     */
    @Test
    void aVeMadeAfterAnUndoOfRestoreHoldsTheTrims() throws Exception, IniParsingException {
        for (double trim : new double[]{8, -8}) {
            for (Later later : Later.values()) {
                VeStartFuelRide.on(trims(trim), ride -> {
                    String at = trim + " %, " + later;
                    ride.storesTrims = false;
                    ride.session();
                    double[][][] right = ride.startFuel;
                    ride.apply();
                    ConfigurationImage applied = ride.rig.ecu.working.clone();
                    if (later == Later.ANOTHER_UNDO) {
                        ride.burn();
                        edit(ride, 1.01, false);
                        ride.engineStops();
                    } else if (later == Later.SCALED_BEFORE) {
                        edit(ride, 1.02, true);
                        ride.engineStops();
                    }
                    ConfigurationImage before = ride.rig.ecu.working.clone();
                    ride.restarts(before.clone());
                    ride.restore();
                    if (later == Later.HIDDEN || later == Later.HIDDEN_WHOLE_TABLE || later == Later.SHOWN_AGAIN) {
                        ride.rig.time += 60;
                        ride.rig.ecu.edit(image -> System.arraycopy(before.getContent(), 0, image.getContent(), 0,
                            before.getContent().length));
                        edit(ride, 1.02, later != Later.HIDDEN);
                        if (later == Later.SHOWN_AGAIN) {
                            ride.engineStops();
                        }
                        ride.rig.ecu.burner.accept(ride.rig.ecu.working.clone());
                        ride.rig.time += 60;
                        ride.engineStops();
                    } else if (later == Later.LOADED_TUNE) {
                        ride.rig.context.setTuneReviewInProgress(true);
                        ride.engineStops();
                        ConfigurationImage file = before.clone();
                        for (int cell = 18; cell < 98; cell += 2) {
                            short value = file.getByteBuffer(cell, 2).getShort();
                            file.getByteBuffer(cell, 2).putShort((short) Math.round(value * 1.02));
                        }
                        ride.rig.ecu.edit(image -> System.arraycopy(file.getContent(), 0, image.getContent(), 0,
                            file.getContent().length));
                        ride.rig.context.setTuneReviewInProgress(false);
                        ride.engineStops();
                        ride.burn();
                    } else {
                        if (later == Later.ANOTHER_SESSION) {
                            ConfigurationImage restored = ride.rig.ecu.working.clone();
                            rideMost(ride);
                            ride.stop();
                            ride.undoTo(restored);
                        }
                        ride.undoTo(before);
                        if (later == Later.ANOTHER_UNDO) {
                            ride.undoTo(applied);
                        } else if (later == Later.CONSOLE_RESTART) {
                            ride.rig.pane.storedDebt = VeTrimDebt.load(ride.settings.getChild(VeTrimDebt.NODE));
                            ride.rig.time += 60;
                        } else if (later == Later.BURN_AND_EDIT) {
                            ride.burn();
                        }
                        if (later != Later.ANOTHER_UNDO && later != Later.SCALED_BEFORE) {
                            edit(ride, 1.02, false);
                            ride.engineStops();
                        }
                        ride.burn();
                    }
                    ride.keyCycle();
                    ride.hold(NEVER, 3);
                    ride.startFuel = right;
                    double scale = later == Later.SCALED_BEFORE || later == Later.HIDDEN_WHOLE_TABLE
                        || later == Later.SHOWN_AGAIN || later == Later.LOADED_TUNE ? 2 : 0;
                    assertEquals(scale, ride.percent(REAR, NEVER), 0.2, at + ": once");
                    assertEquals(scale, ride.percent(REAR, HIGH), 0.2, at + ": once");
                    assertTrue(VeTrimMove.nearZero(ride.rig.ecu.trims), at + ": the old trims are cleared");
                });
            }
        }
    }

    /** The link drops and comes back; the ECU runs on. */
    private static void relink(VeStartFuelRide ride) {
        ride.rig.disconnect();
        ride.rig.pane.refresh();
        ride.rig.ecu.connection = new Object();
        ride.rig.link();
        ride.rig.context.fireConfigImageChanged(ride.rig.ecu.working);
        ride.rig.pane.refresh();
        ride.engineStops();
        ride.hold(NEVER, 3);
        ride.engineStops();
    }

    /**
     * Restore is undone, that VE burned, and Restore's VE brought back by a Redo. The ECU's flash holds the VE with the
     * trims in, so a new link that finds the trims on Restore's leaves the record: the next key cycle clears them. Once
     * Restore's VE is burned too, nothing is owed.
     */
    @Test
    void aRedoOfRestoreLeavesTheVeWithTheTrimsInFlash() throws Exception, IniParsingException {
        for (double trim : new double[]{8, -8}) {
            for (boolean burned : new boolean[]{false, true}) {
                VeStartFuelRide.on(trims(trim), ride -> {
                    String at = trim + " %" + (burned ? ", burned" : "");
                    ride.storesTrims = false;
                    ride.session();
                    double[][][] right = ride.startFuel;
                    ride.apply();
                    ConfigurationImage applied = ride.rig.ecu.working.clone();
                    ride.restarts(applied.clone());
                    ride.restore();
                    ConfigurationImage restored = ride.rig.ecu.working.clone();
                    ride.undoTo(applied);
                    ride.burn();
                    ride.undoTo(restored);
                    if (burned) {
                        ride.burn();
                    }
                    relink(ride);
                    assertEquals(VeTrimDebtCheck.BELONG, record(ride), at);
                    assertEquals(!burned, recorded(ride), at + ": the record");
                    ride.keyCycle();
                    ride.hold(NEVER, 3);
                    ride.startFuel = right;
                    assertEquals(0, ride.percent(REAR, NEVER), 0.2, at + ": once");
                    assertEquals(0, ride.percent(REAR, HIGH), 0.2, at + ": once");
                    assertEquals(burned ? 1 : 2, ride.rig.ecu.resets, at + ": the old trims are cleared");
                });
            }
        }
    }

    /**
     * Two moves whose clears the ECU never saved, and a key cycle to the first moved VE, which the second trims belong
     * to. After a Start there the second moved VE comes back, from a file: it holds those trims, so nothing says all is
     * well.
     */
    @Test
    void theNewerMovedVeComesBackAfterAStart() throws Exception, IniParsingException {
        for (double trim : new double[]{8, -8}) {
            for (boolean burned : new boolean[]{false, true}) {
                VeStartFuelRide.on(trims(trim), ride -> {
                    String at = trim + " %" + (burned ? ", burned" : "");
                    ride.storesTrims = false;
                    ride.session();
                    ride.apply();
                    ride.burn();
                    ride.keyCycle();
                    ride.hold(NEVER, 3);
                    double[][][] second = trims(trim / 2);
                    second[REAR][0][0] += 0.0031;
                    ride.rig.ecu.trims = VeApplySequenceTest.FakeEcu.copy(second);
                    ride.flashTrims = VeApplySequenceTest.FakeEcu.copy(second);
                    ride.hold(NEVER, 2);
                    ride.engineStops();
                    ride.noteFuel();
                    double[][][] right = ride.startFuel;
                    ride.moveTrims();
                    ConfigurationImage newer = ride.rig.ecu.working.clone();
                    ride.keyCycle();
                    ride.hold(NEVER, 3);
                    ride.start();
                    ride.hold(NEVER, 1);
                    ride.stop();
                    ride.undoTo(newer);
                    if (burned) {
                        ride.burn();
                    }
                    ride.restarts(newer.clone());
                    ride.hold(NEVER, 3);
                    ride.startFuel = right;
                    assertEquals(burned ? 0 : trim / 2, ride.percent(REAR, NEVER), 0.4, at);
                    assertTrue(record(ride).contains(burned ? "already contains them" : "cannot tell"),
                        at + record(ride));
                });
            }
        }
    }

    /** The same after a move whose clear the ECU did not carry out: no Burn before it is finished or taken back. */
    @Test
    void theRecordOfAHalfDoneMoveOutlastsARestoreThatIsUndone() throws Exception, IniParsingException {
        for (Then then : Then.values()) {
            VeStartFuelRide.on(trims(8), ride -> {
                ride.session();
                ride.rig.ecu.resetClears = false;
                halfDone(ride);
                ride.rig.ecu.resetClears = true;
                assertEquals(8, ride.percent(REAR, NEVER), 0.3, then + ": twice");
                pressAndUndo(ride, then, then.toString());
                assertEquals(8, ride.percent(REAR, NEVER), 0.3, then + ": twice again");
                assertEquals(then == Then.TAKEN, ride.rig.pane.burn.isEnabled(), then + ": Burn");
                if (then == Then.TAKEN) {
                    ride.burn();
                }
                ride.keyCycle();
                ride.hold(NEVER, 3);
                assertEquals(0, ride.percent(REAR, NEVER), 0.15, then + ": key cycle");
                assertEquals(0, ride.percent(REAR, HIGH), 0.15, then + ": key cycle");
            });
        }
    }

    /**
     * The next session on this connection tunes the VE without the trims, so most cells that have one come near the VE
     * with the trims in. It holds none all the same: the ones the next key cycle loads stay, also in the cells it left out,
     * and also when another cell was edited by hand before that session, or after it with the tab hidden.
     */
    @Test
    void aSessionAfterRestoreKeepsTheTrims() throws Exception, IniParsingException {
        for (double trim : new double[]{8, 5, -8}) {
            VeStartFuelRide.on(few(trim), ride -> {
                ride.session();
                ride.apply();
                ride.restarts(ride.rig.ecu.working.clone());
                ride.restore();
                assertTrue(recorded(ride), "for an Undo");
                if (trim == 5) {
                    ride.rig.ecu.edit(image -> image.getByteBuffer(18, 2).putShort((short) 520));
                    ride.engineStops();
                }
                rideMost(ride);
                ride.stop();
                ride.engineStops();
                if (trim != 5) {
                    ride.rig.time += 60;
                    edit(ride, 1.02, false);
                    ride.rig.ecu.burner.accept(ride.rig.ecu.working.clone());
                    ride.rig.time += 60;
                    ride.engineStops();
                }
                assertEquals(0, ride.percent(REAR, HIGH), 1e-9, trim + " %: not ridden");
                ride.noteFuel();
                for (int i = 0; i < 2; i++) {
                    ride.keyCycle();
                    ride.hold(NEVER, 3);
                    for (int[] cell : TRIMMED) {
                        assertEquals(0, ride.percent(REAR, cell), 1e-9, trim + " %, key cycle " + i);
                        assertEquals(0, ride.percent(FRONT, cell), 1e-9, trim + " %, key cycle " + i);
                    }
                    assertEquals(1, ride.rig.ecu.resets, "nothing clears them");
                    assertEquals(VeTrimDebtCheck.BELONG, record(ride));
                    assertFalse(recorded(ride), "nothing is owed");
                }
            });
        }
    }

    /** The same VE typed or scaled in Tuning, with no Start: the tab cannot tell, says so, and clears nothing. */
    @Test
    void aVeScaledByHandAfterRestoreKeepsTheTrims() throws Exception, IniParsingException {
        for (double trim : new double[]{8, -8}) {
            VeStartFuelRide.on(trims(trim), ride -> {
                ride.session();
                ride.apply();
                ride.restarts(ride.rig.ecu.working.clone());
                ride.restore();
                ride.rig.ecu.edit(image -> {
                    for (int at = 18; at < 98; at += 2) {
                        image.getByteBuffer(at, 2).putShort((short) Math.round(500 * (1 + trim / 100)));
                    }
                });
                ride.engineStops();
                ride.burn();
                ride.noteFuel();
                ride.keyCycle();
                ride.hold(NEVER, 3);
                ride.assertFuelOfStart(trim + " %");
                assertEquals(1, ride.rig.ecu.resets);
                assertTrue(record(ride).contains("it cannot tell whether they add fuel twice"), record(ride));
            });
        }
    }

    /**
     * The move is undone before the old trims come back, so Restore only takes the session's changes back. An Undo of
     * it brings the session's VE, which the trims belong to: they stay.
     */
    @Test
    void anUndoOfRestoreToTheVeFromBeforeTheMove() throws Exception, IniParsingException {
        for (double trim : new double[]{8, -8}) {
            VeStartFuelRide.on(trims(trim), ride -> {
                ride.session();
                ride.engineStops();
                ConfigurationImage tuned = ride.rig.ecu.working.clone();
                ride.noteFuel();
                double[][][] right = ride.startFuel;
                ride.moveTrims();
                ride.undoTo(tuned);
                oldTrimsAreBack(ride);
                ride.engineStops();
                ride.restore();
                ride.undoTo(tuned);
                ride.burn();
                ride.keyCycle();
                ride.hold(NEVER, 3);
                ride.startFuel = right;
                ride.assertFuelOfStart(trim + " %");
                assertEquals(1, ride.rig.ecu.resets, trim + " %: nothing clears them");
            });
        }
    }

    /**
     * The whole table was scaled by hand before Restore, and is scaled the same way after it. So it equals the VE from
     * before Restore in every cell without a trim. It holds none of the trims all the same, and they stay.
     */
    @Test
    void theSameScaleBeforeAndAfterRestoreKeepsTheTrims() throws Exception, IniParsingException {
        for (double trim : new double[]{8, -8}) {
            for (boolean hidden : new boolean[]{false, true}) {
                VeStartFuelRide.on(few(trim), ride -> {
                    String at = trim + " %" + (hidden ? ", hidden" : "");
                    ride.session();
                    ride.moveTrims();
                    edit(ride, 1.02, true);
                    ride.engineStops();
                    ride.restarts(ride.rig.ecu.working.clone());
                    ride.restore();
                    edit(ride, 1.02, true);
                    if (hidden) {
                        ride.rig.ecu.burner.accept(ride.rig.ecu.working.clone());
                        ride.rig.time += 60;
                    } else {
                        ride.engineStops();
                        ride.burn();
                    }
                    ride.keyCycle();
                    ride.hold(NEVER, 3);
                    assertEquals(2, ride.percent(REAR, NEVER), 1e-9, at);
                    for (int[] cell : TRIMMED) {
                        assertEquals(2, ride.percent(REAR, cell), 0.2, at);
                        assertEquals(2, ride.percent(FRONT, cell), 0.2, at);
                    }
                    assertEquals(1, ride.rig.ecu.resets, at + ": nothing clears them");
                });
            }
        }
    }

    /**
     * Restore's Burn failed, and the ignition goes off during the next session: the ECU's flash still holds the applied VE
     * and the old trims, so the record that finds them on it outlasts that Start.
     */
    @Test
    void theAppliedVeIsStillBurnedWhenTheNextSessionStarts() throws Exception, IniParsingException {
        for (double trim : new double[]{8, -8}) {
            VeStartFuelRide.on(trims(trim), ride -> {
                reportsItsLoad(ride);
                ride.session();
                ride.storesTrims = false;
                ride.apply();
                ride.burn();
                oldTrimsAreBack(ride);
                ride.engineStops();
                java.util.function.Consumer<ConfigurationImage> burner = ride.rig.ecu.burner;
                ride.rig.ecu.burner = image -> { };
                ride.pressRestore();
                assertEquals(TRIMS_BACK + "  " + BACK, says(ride));
                double[][][] first = ride.startFuel;
                ride.hold(NEVER, 2);
                ride.start();
                ride.hold(NEVER, 2);
                ride.rig.ecu.burner = burner;
                ride.keyCycle();
                ride.hold(NEVER, 3);
                ride.startFuel = first;
                assertEquals(0, ride.percent(REAR, NEVER), 0.15, trim + " %: once");
                assertEquals(0, ride.percent(REAR, HIGH), 0.15, trim + " %: once");
                assertEquals(2, ride.rig.ecu.resets, "the old trims are cleared");
            });
        }
    }

    /**
     * The ECU restarts in a session after Restore, and the VE with the trims in was never burned: the stopped session's
     * words tell of the lost cells and of no trim move. After an Undo of Restore the move is lost with them.
     */
    @Test
    void theEcuRestartsInTheNextSession() throws Exception, IniParsingException {
        for (boolean sameLink : new boolean[]{true, false}) {
            for (boolean undone : new boolean[]{false, true}) {
                VeStartFuelRide.on(trims(8), ride -> {
                    String at = (sameLink ? "the same link" : "a new link") + (undone ? ", undone" : "");
                    reportsItsLoad(ride);
                    ride.session();
                    ride.storesTrims = false;
                    ride.apply();
                    ConfigurationImage applied = ride.rig.ecu.working.clone();
                    ride.restarts(applied.clone());
                    ride.restore();
                    if (undone) {
                        ride.undoTo(applied);
                    }
                    ride.hold(NEVER, 2);
                    ride.start();
                    ride.hold(SESSION, 20);
                    if (sameLink) {
                        ride.up = 0;
                        ride.load.put(VeLtftTrims.LOAD_PENDING, 1.0);
                        ride.hold(NEVER, 1);
                    } else {
                        ride.rig.disconnect();
                        ride.rig.pane.refresh();
                        ride.rig.ecu.connection = new Object();
                        ride.rig.ecu.ram = ride.flash.clone();
                        ride.rig.ecu.trims = VeApplySequenceTest.FakeEcu.copy(ride.flashTrims);
                        ride.rig.link();
                        ride.rig.ecu.working = ride.flash.clone();
                        ride.rig.context.fireConfigImageChanged(ride.rig.ecu.working);
                        ride.rig.pane.tickLive(ride.rig.time);
                    }
                    String text = plain(ride.rig.pane.liveState.getText());
                    assertFalse(ride.rig.pane.liveActive(), at + ": " + text);
                    assertEquals(undone && sameLink, text.startsWith(VeAutotunePane.RESTARTED_MOVE), at + ": " + text);
                    assertEquals(!undone && sameLink, text.startsWith(VeAutotunePane.RESTARTED), at + ": " + text);
                    assertEquals(!undone && !sameLink, text.contains("cells not burned yet are gone"),
                        at + ": " + text);
                });
            }
        }
    }

    /** The session changed most cells by far more than their trims: one Undo of Restore still brings a VE that holds them. */
    @Test
    void anUndoOfRestoreAfterAWideSession() throws Exception, IniParsingException {
        for (double trim : new double[]{3, -3}) {
            VeStartFuelRide.on(few(trim), ride -> {
                for (int table = 0; table < 2; table++) {
                    for (int[] cell : TRIMMED) {
                        ride.need[table][cell[0]][cell[1]] = ride.fuel(table, cell[0], cell[1]) * 1.2;
                    }
                }
                rideMost(ride);
                ride.stop();
                ride.moveTrims();
                ConfigurationImage moved = ride.rig.ecu.working.clone();
                ride.restarts(moved.clone());
                assertEquals(trim, ride.percent(REAR, HIGH), 0.5, "twice");
                ride.restore();
                ride.undoTo(moved);
                ride.burn();
                ride.keyCycle();
                ride.hold(NEVER, 3);
                assertEquals(0, ride.percent(REAR, HIGH), 0.15, trim + " %: once");
                assertEquals(2, ride.rig.ecu.resets, trim + " %: the old trims are cleared");
            });
        }
    }

    /**
     * Restore wrote the VE for the old trims, and the tuner clears them after it: Start writes none of them into the VE
     * again, and nothing says that a Redo would bring them back.
     */
    @Test
    void trimsClearedByHandAfterRestore() throws Exception, IniParsingException {
        for (double trim : new double[]{8, -8}) {
            for (boolean keyCycle : new boolean[]{false, true}) {
                VeStartFuelRide.on(trims(trim), ride -> {
                    String at = trim + " %" + (keyCycle ? ", key cycle" : "");
                    ride.session();
                    ride.apply();
                    ride.restarts(ride.rig.ecu.working.clone());
                    ride.restore();
                    byte[] restored = ride.rig.ecu.ram.getContent().clone();
                    ride.flashTrims = trims(0);
                    if (keyCycle) {
                        ride.keyCycle();
                    } else {
                        ride.rig.ecu.trims = trims(0);
                        ride.engineStops();
                    }
                    assertEquals("", debtLine(ride), at);
                    assertFalse(record(ride).startsWith(VeTrimDebtCheck.LOST), at + ": " + record(ride));
                    ride.start();
                    ride.engineStops();
                    assertArrayEquals(restored, ride.rig.ecu.ram.getContent(), at + ": Start moves nothing");
                    ride.assertFuelOfStart(at);
                });
            }
        }
    }

    /** A move that wrote nothing leaves the trims with their VE: Start settles that too, so Stop burns the session. */
    @Test
    void aSessionAfterAMoveThatChangedNothing() throws Exception, IniParsingException {
        VeStartFuelRide.on(trims(8), ride -> {
            ride.hold(NEVER, 2);
            ride.engineStops();
            ride.rig.ecu.editsAllowed = false;
            ride.rig.pane.moveTrims.doClick();
            ride.engineStops();
            assertTrue(ride.rig.pane.sequence.changedNothing(), ride.rig.pane.sequence.message());
            ride.rig.ecu.editsAllowed = true;
            ride.hold(NEVER, 2);
            ride.start();
            assertFalse(VeTrimDebt.load(ride.settings.getChild(VeTrimDebt.NODE)).moving, "over, and saved so");
            ride.stop();
            ride.session();
            assertArrayEquals(ride.rig.ecu.ram.getContent(), ride.flash.getContent(), "burned");
            ride.keyCycle();
            ride.hold(NEVER, 3);
            assertEquals(0, ride.rig.ecu.resets, "nothing clears the trims");
            assertFalse(recorded(ride), "nothing is owed");
        });
    }

    private static void pressAndUndo(VeStartFuelRide ride, Then then, String at) {
        ConfigurationImage before = ride.rig.ecu.working.clone();
        ride.rig.ecu.upload = then != Then.NOT_TAKEN;
        ride.rig.ecu.manual = then == Then.MANUAL;
        ride.pressRestore();
        assertEquals(then == Then.TAKEN ? VeLiveWriter.State.RESTORED : VeLiveWriter.State.RESTORING,
            ride.rig.pane.writer.state(), at);
        ride.undoTo(before);
        ride.rig.ecu.upload = true;
        ride.rig.ecu.manual = false;
        ride.undoTo(before);
        assertArrayEquals(before.getContent(), ride.rig.ecu.ram.getContent(), at);
        if (then != Then.TAKEN) {
            assertFalse(says(ride).contains("as at Start"), says(ride));
        }
    }

    /**
     * The ECU restarts and loads its old trims while Restore's question is open: the VE worked out for the cleared ones
     * would count them twice, so nothing is written, and the next press goes by the trims it has then.
     */
    @Test
    void theEcuRestartsWhileTheQuestionIsOpen() throws Exception, IniParsingException {
        for (double[][][] trims : new double[][][][]{with(trims(8), NEVER, -0.04), with(trims(8), NEVER, -0.09), trims(-8)}) {
            for (boolean sameLink : new boolean[]{false, true}) {
                VeStartFuelRide.on(trims, ride -> {
                    String at = trims[REAR][NEVER[0]][NEVER[1]] + (sameLink ? ", the same link" : ", a new link");
                    reportsItsLoad(ride);
                    ride.session();
                    ride.apply();
                    ride.hold(NEVER, 2);
                    byte[][] atAnswer = {null};
                    ride.rig.whileAsked = () -> {
                        restart(ride, sameLink);
                        atAnswer[0] = ride.rig.ecu.ram.getContent().clone();
                    };
                    ride.rig.pane.restore.doClick();
                    assertEquals(1, ride.asked.size(), at);
                    assertTrue(says(ride).startsWith(OTHER_ECU), at + ": " + says(ride));
                    ride.engineStops();
                    assertArrayEquals(atAnswer[0], ride.rig.ecu.ram.getContent(), at + ": nothing is written");
                    ride.restore();
                    ride.assertFuelOfStart(at + ": the second press");
                    ride.keyCycle();
                    ride.hold(NEVER, 3);
                    ride.assertFuelOfStart(at + ": burned");
                });
            }
        }
    }

    /** The same while the trims are read for Restore: what was read is of before the restart. */
    @Test
    void theEcuRestartsWhileTheTrimsAreRead() throws Exception, IniParsingException {
        for (double trim : new double[]{8, -8}) {
            for (boolean sameLink : new boolean[]{false, true}) {
                VeStartFuelRide.on(trims(trim), ride -> {
                    String at = trim + " %" + (sameLink ? ", the same link" : ", a new link");
                    reportsItsLoad(ride);
                    ride.session();
                    ride.apply();
                    ride.rig.ecu.holdStartRead = true;
                    ride.rig.pane.restore.doClick();
                    java.util.function.Consumer<double[][][]> answer = ride.rig.ecu.heldStartRead;
                    assertNotNull(answer, at);
                    ride.rig.ecu.holdStartRead = false;
                    restart(ride, sameLink);
                    ride.engineStops();
                    byte[] now = ride.rig.ecu.ram.getContent().clone();
                    answer.accept(trims(0));
                    ride.engineStops();
                    assertArrayEquals(now, ride.rig.ecu.ram.getContent(), at + ": nothing is written");
                    assertTrue(says(ride).startsWith(OTHER_ECU), at + ": " + says(ride));
                    ride.restore();
                    ride.assertFuelOfStart(at + ": the second press");
                });
            }
        }
    }

    /**
     * The same while Restore's VE is on its way, with Tuning sending it to the restarted ECU: it holds the old trims, so
     * the check of the move's record clears them.
     */
    @Test
    void theEcuRestartsWhileTheVeIsOnItsWay() throws Exception, IniParsingException {
        for (double trim : new double[]{8, -8}) {
            for (boolean sameLink : new boolean[]{false, true}) {
                VeStartFuelRide.on(trims(trim), ride -> {
                    String at = trim + " %" + (sameLink ? ", the same link" : ", a new link");
                    reportsItsLoad(ride);
                    ride.session();
                    ride.storesTrims = false;
                    ride.apply();
                    ride.rig.ecu.upload = false;
                    ride.pressRestore();
                    ride.rig.ecu.upload = true;
                    if (sameLink) {
                        restart(ride, true);
                    } else {
                        ride.restarts(ride.rig.ecu.working.clone());
                    }
                    ride.engineStops();
                    ride.engineStops();
                    assertEquals(VeLiveWriter.State.RESTORED, ride.rig.pane.writer.state(), at);
                    assertEquals(2, ride.rig.ecu.resets, at + ": the old trims are cleared");
                    ride.assertFuelOfStart(at);
                    ride.keyCycle();
                    ride.hold(NEVER, 3);
                    ride.assertFuelOfStart(at + ": burned");
                });
            }
        }
    }

    /**
     * The same on a new link where Tuning takes the tune the ECU runs: Restore's VE never goes out there, so nothing counts
     * twice once the record's check is done.
     */
    @Test
    void aNewLinkDropsTheVeOnItsWay() throws Exception, IniParsingException {
        for (double trim : new double[]{8, -8}) {
            for (boolean burned : new boolean[]{false, true}) {
                VeStartFuelRide.on(trims(trim), ride -> {
                    String at = trim + " %" + (burned ? ", Apply burned" : "");
                    ride.session();
                    ride.storesTrims = false;
                    ride.apply();
                    if (burned) {
                        ride.burn();
                    }
                    ride.rig.ecu.upload = false;
                    ride.pressRestore();
                    assertEquals(VeLiveWriter.State.RESTORING, ride.rig.pane.writer.state(), at);
                    ride.keyCycle();
                    ride.hold(NEVER, 3);
                    ride.rig.ecu.upload = true;
                    ride.engineStops();
                    assertEquals(VeLiveWriter.State.STOPPED, ride.rig.pane.writer.state(), at);
                    assertArrayEquals(ride.flash.getContent(), ride.rig.ecu.ram.getContent(), at + ": nothing is written");
                    assertFalse(says(ride).contains("as at Start"), says(ride));
                    assertEquals(0, ride.percent(REAR, NEVER), 0.15, at + ": once");
                    assertEquals(0, ride.percent(REAR, HIGH), 0.15, at + ": once");
                });
            }
        }
    }

    /** The session itself went while the trims were read: nothing is left to restore. */
    @Test
    void theSessionGoesWhileTheTrimsAreRead() throws Exception, IniParsingException {
        VeStartFuelRide.on(trims(8), ride -> {
            ride.session();
            ride.apply();
            byte[] applied = ride.rig.ecu.ram.getContent().clone();
            ride.rig.ecu.holdStartRead = true;
            ride.rig.pane.restore.doClick();
            ride.rig.ecu.holdStartRead = false;
            ride.rig.pane.writer = null;
            ride.rig.ecu.heldStartRead.accept(trims(0));
            ride.engineStops();
            assertArrayEquals(applied, ride.rig.ecu.ram.getContent());
            assertEquals(OTHER_ECU, says(ride));
        });
    }

    /** The ECU says that its stored trims are loaded, and how long it is up. */
    private static void reportsItsLoad(VeStartFuelRide ride) {
        ride.load.put(VeLtftTrims.LOAD_PENDING, 0.0);
        ride.load.put(VeLtftTrims.LOAD_ERROR, 0.0);
        ride.load.put(VeLtftTrims.SD_PRESENT, 1.0);
        ride.load.put(VeLtftTrims.HITS, 0.0);
    }

    /** The ECU holds the old trims again, and the live data showed no restart. */
    private static void oldTrimsAreBack(VeStartFuelRide ride) {
        ride.rig.ecu.trims = VeApplySequenceTest.FakeEcu.copy(ride.flashTrims);
        ride.hold(NEVER, 1);
    }

    /**
     * The ECU restarts with its burned tune, or with the tune the console sent on a link that outlives it: the console
     * opens that one again once the live data shows the restart ([tag:ve_ecu_restart]).
     */
    private static void restart(VeStartFuelRide ride, boolean sameLink) {
        if (sameLink) {
            ride.rig.ecu.trims = VeApplySequenceTest.FakeEcu.copy(ride.flashTrims);
            boolean[] closed = {false};
            ride.rig.pane.reopenLink = () -> {
                ride.rig.disconnect();
                closed[0] = true;
                return true;
            };
            ride.up = 0;
            ride.hold(NEVER, VeAutotunePane.TEST_FRAME_SECONDS);
            assertTrue(closed[0], "the restart is seen");
            if (ride.rig.ecu.upload) {
                ride.rig.ecu.ram = ride.rig.ecu.working.clone();
            }
            ride.rig.reconnect();
            ride.hold(NEVER, 1);
        } else {
            ride.restarts(ride.flash.clone());
        }
    }

    /** No trim of Start is in what Restore writes: nothing says that one is. */
    @Test
    void withoutTrimsAtStartTheStartingVeComesBack() throws Exception, IniParsingException {
        VeStartFuelRide.on(trims(0), ride -> {
            byte[] start = ride.rig.ecu.ram.getRange(18, 80);
            ride.session();
            ride.learned(NEVER, 0.08);
            ride.moveTrims();
            assertEquals(54, ride.ve(REAR, NEVER), 0.15);
            ride.restore();
            assertArrayEquals(start, ride.rig.ecu.ram.getRange(18, 80));
            assertEquals(BACK, says(ride));
        });
        VeStartFuelRide.on(with(trims(0), HIGH, -0.2), ride -> {
            byte[] start = ride.rig.ecu.ram.getRange(18, 80);
            ride.session();
            ride.apply();
            ride.restore();
            assertArrayEquals(start, ride.rig.ecu.ram.getRange(18, 80), "the large negative trim stays out");
            assertEquals("The starting VE is written back: fuel is as at Start, or richer where an old negative trim was "
                + "cleared.  " + BACK, says(ride));
        });
    }

    /**
     * A trim the ECU learned upwards since the move is taken out of the VE. The ECU may hold it in its RAM only: lost,
     * that cell runs leaner than at Start, so the line says it, and the Burn's line says when the ECU saves.
     */
    @Test
    void trimsTheEcuLearnedSinceMayBeLost() throws Exception, IniParsingException {
        for (double learned : new double[]{0.06, 0.004, -0.05}) {
            for (boolean stores : new boolean[]{true, false}) {
                VeStartFuelRide.on(trims(8), ride -> {
                    String at = learned + (stores ? " saved" : " lost");
                    ride.session();
                    ride.apply();
                    ride.storesTrims = stores;
                    ride.learned(NEVER, learned);
                    ride.restore();
                    ride.assertFuelOfStart(at);
                    assertEquals(TRIMS_IN + (learned == 0.06 ? " " + NEEDS_TRIMS : "") + "  " + BACK, says(ride), at);
                    String burned = plain(ride.rig.pane.applyState.getText());
                    assertTrue(burned.startsWith("Burned, and the ECU was asked to save its learned trims over the ones moved "
                        + "into the VE. It saves them only when it may write its storage: with an SD card, after USB is "
                        + "unplugged with the ignition on."), burned);
                    ride.keyCycle();
                    ride.hold(NEVER, 3);
                    assertEquals(stores ? 0 : -100 * learned / (1 + learned), ride.percent(REAR, NEVER), 0.15, at);
                });
            }
        }
        VeStartFuelRide.on(trims(0), ride -> {
            ride.session();
            ride.learned(HIGH, 0.08);
            ride.moveTrims();
            ride.learned(NEVER, 0.03);
            ride.restore();
            ride.assertFuelOfStart("no trims at Start");
            assertEquals(NEEDS_TRIMS + "  " + BACK, says(ride));
        });
    }

    /** The same with the old trims back: a restart leaves them, and takes only what the ECU learned on top. */
    @Test
    void trimsTheEcuLearnedOnTheOldOnesMayBeLost() throws Exception, IniParsingException {
        for (double trim : new double[]{8, -8}) {
            for (double learned : new double[]{0.06, 0, -0.05}) {
                VeStartFuelRide.on(trims(trim), ride -> {
                    String at = trim + " %, " + learned;
                    ride.session();
                    ride.apply();
                    ride.storesTrims = false;
                    ride.restarts(ride.rig.ecu.working.clone());
                    double old = ride.rig.ecu.trims[REAR][NEVER[0]][NEVER[1]];
                    ride.learned(NEVER, old + learned);
                    ride.restore();
                    ride.assertFuelOfStart(at);
                    assertEquals(TRIMS_BACK + (learned > 0 ? " " + NEEDS_TRIMS : "") + "  " + BACK, says(ride), at);
                    ride.keyCycle();
                    ride.hold(NEVER, 3);
                    assertEquals(100 * ((1 + old) / (1 + old + learned) - 1), ride.percent(REAR, NEVER), 0.15, at);
                });
            }
        }
    }

    /** No trim of Start is in the VE written, and yet it is not the VE of Start: the line says why. */
    @Test
    void trimsLearnedSinceChangeTheVeWritten() throws Exception, IniParsingException {
        for (double learned : new double[]{-0.05, 0.004, 0.03}) {
            VeStartFuelRide.on(trims(0), ride -> {
                byte[] start = ride.rig.ecu.ram.getRange(18, 80);
                ride.session();
                ride.learned(HIGH, 0.08);
                ride.moveTrims();
                ride.learned(NEVER, learned);
                ride.restore();
                assertFalse(Arrays.equals(start, ride.rig.ecu.ram.getRange(18, 80)));
                ride.assertFuelOfStart(learned + " learned");
                assertEquals((learned == 0.03 ? NEEDS_TRIMS : ADJUSTED) + "  " + BACK, says(ride));
            });
        }
    }

    /**
     * Start could not read the trims, and live tuning's first read could: those are the trims of Start, not the ones the
     * ECU learned until the move. A read after the link was lost tells nothing about Start.
     */
    @Test
    void theFirstReadOfTheSessionStandsForStartsOwn() throws Exception, IniParsingException {
        for (double trim : new double[]{8, -8}) {
            for (boolean linkLost : new boolean[]{false, true}) {
                VeStartFuelRide.on(trims(trim), ride -> {
                    String at = trim + (linkLost ? " %, link lost" : " %");
                    // Learning and closed loop on: live tuning reads the trims again and again.
                    ride.rig.ecu.edit(image -> {
                        image.getContent()[139] |= 8;
                        image.getContent()[140] |= 2;
                    });
                    ride.hold(NEVER, 2);
                    ride.rig.ecu.readWorks = false;
                    ride.start();
                    int reads = ride.rig.ecu.reads;
                    if (linkLost) {
                        ride.hold(SESSION, 1);
                        ride.rig.disconnect();
                        ride.rig.pane.refresh();
                        ride.hold(SESSION, 1);
                        ride.learned(NEVER, 0.05);
                        ride.rig.ecu.connection = new Object();
                        ride.rig.link();
                        ride.rig.pane.refresh();
                    }
                    ride.rig.ecu.readWorks = true;
                    ride.hold(SESSION, 20);
                    assertTrue(ride.rig.ecu.reads > reads, at + ": read while live");
                    ride.learned(NEVER, 0.02);
                    ride.hold(SESSION, 8);
                    ride.stop();
                    ride.moveTrims();
                    ride.restore();
                    if (linkLost) {
                        assertEquals(51, ride.ve(REAR, NEVER), 0.15, at + ": the moved trim");
                    } else {
                        ride.assertFuelOfStart(at);
                    }
                });
            }
        }
    }

    /**
     * Start could not read the trims, and live tuning's first read is out when the ECU restarts: answered while the ECU
     * loads its stored trims, before the tab's next look, its zeros are not the trims of Start.
     */
    @Test
    void aReadWhileTheEcuLoadsIsNotTheOneOfStart() throws Exception, IniParsingException {
        for (double trim : new double[]{8, -8}) {
            VeStartFuelRide.on(trims(trim), ride -> {
                reportsItsLoad(ride);
                ride.rig.ecu.edit(image -> {
                    image.getContent()[139] |= 8;
                    image.getContent()[140] |= 2;
                });
                ride.hold(NEVER, 2);
                ride.rig.ecu.readWorks = false;
                ride.start();
                ride.rig.ecu.readWorks = true;
                ride.rig.ecu.holdStartRead = true;
                for (int i = 0; i < 400 && ride.rig.ecu.heldStartRead == null; i++) {
                    ride.hold(NEVER, VeAutotunePane.TEST_FRAME_SECONDS);
                }
                ride.rig.ecu.holdStartRead = false;
                assertNotNull(ride.rig.ecu.heldStartRead);
                assertTrue(ride.rig.pane.liveActive());
                ride.up = 0;
                ride.load.put(VeLtftTrims.LOAD_PENDING, 1.0);
                Map<String, Double> frame = VeAutotuneTestModel.frame(true, 4000, 50, 1, 1);
                frame.putAll(ride.load);
                frame.put(VeLtftTrims.UPTIME, 0.0);
                ride.rig.pane.showFrame(frame);
                ride.rig.ecu.heldStartRead.accept(trims(0));
                ride.hold(NEVER, 1);
                assertFalse(ride.rig.pane.liveActive(), "the restart ends the session");
                ride.load.put(VeLtftTrims.LOAD_PENDING, 0.0);
                ride.hold(NEVER, 4);
                // [tag:ve_same_run] A move waits until the console has read the tune of the ECU that restarted again.
                ride.rig.ecu.connection = new Object();
                ride.hold(NEVER, 4);
                ride.moveTrims();
                if (ride.rig.pane.restore.isEnabled()) {
                    ride.restore();
                }
                ride.assertFuelOfStart(trim + " %");
            });
        }
    }

    /**
     * [tag:ve_ecu_restart] The Burn of a move went to an ECU that just restarted: it runs the VE from before the move
     * with its trims, and the record does not take the moved VE for burned.
     */
    @Test
    void aBurnOfTheRestartedEcuDoesNotCountForTheMove() throws Exception, IniParsingException {
        for (double trim : new double[]{8, -8}) {
            VeStartFuelRide.on(trims(trim), ride -> {
                reportsItsLoad(ride);
                ride.hold(NEVER, 2);
                ride.noteFuel();
                ConfigurationImage before = ride.flash.clone();
                ride.storesTrims = false;
                ride.moveTrims();
                ride.rig.ecu.burner = image -> ride.rig.context.publishTuneBurn(image.clone());
                ride.rig.pane.burn.doClick();
                VeTrimDebt record = VeTrimDebt.load(ride.settings.getChild(VeTrimDebt.NODE));
                assertTrue(record.saved && record.burned().size() == 1, trim + " %: so it seems");
                assertFalse(ride.rig.pane.burnArea.text().contains("not burned yet"), ride.rig.pane.burnArea.text());

                ride.rig.pane.reopenLink = () -> {
                    ride.rig.disconnect();
                    return true;
                };
                ride.up = 0;
                ride.hold(NEVER, VeAutotunePane.TEST_FRAME_SECONDS);
                record = VeTrimDebt.load(ride.settings.getChild(VeTrimDebt.NODE));
                assertFalse(record.saved, trim + " %");
                ride.restarts(before);
                ride.hold(NEVER, 3);
                ride.engineStops();
                ride.assertFuelOfStart(trim + " %");
                assertEquals(1, ride.rig.ecu.resets, trim + " %: the trims stay");
                record = VeTrimDebt.load(ride.settings.getChild(VeTrimDebt.NODE));
                assertTrue(record == null || record.burned().isEmpty(), trim + " %");
            });
        }
    }

    /**
     * [tag:ve_ecu_restart] Where the console does not open the link again by itself, a restart before or during Restore
     * leaves the ECU alone: the VE to write would go by a tune the ECU does not run. On the next link Restore works.
     */
    @Test
    void theEcuRestartsOnALinkThatStays() throws Exception, IniParsingException {
        for (String when : new String[]{"before the press", "while the trims are read", "while the question is open"}) {
            VeStartFuelRide.on(trims(-8), ride -> {
                reportsItsLoad(ride);
                ride.session();
                ride.storesTrims = false;
                ride.apply();
                ride.hold(NEVER, 2);
                Runnable restart = () -> {
                    ride.rig.ecu.trims = VeApplySequenceTest.FakeEcu.copy(ride.flashTrims);
                    ride.up = 0;
                    ride.hold(NEVER, 1);
                };
                byte[] applied = ride.rig.ecu.ram.getContent().clone();
                if (when.equals("before the press")) {
                    restart.run();
                    ride.rig.pane.restore.doClick();
                } else if (when.equals("while the trims are read")) {
                    ride.rig.ecu.holdStartRead = true;
                    ride.rig.pane.restore.doClick();
                    ride.rig.ecu.holdStartRead = false;
                    restart.run();
                    ride.rig.ecu.heldStartRead.accept(trims(0));
                } else {
                    ride.rig.whileAsked = restart;
                    ride.rig.pane.restore.doClick();
                    assertEquals(1, ride.asked.size());
                }
                ride.hold(NEVER, 3);
                assertArrayEquals(applied, ride.rig.ecu.ram.getContent(), when);
                String text = says(ride);
                assertTrue(text.startsWith(VeAutotunePane.OLD_TUNE) || text.startsWith(OTHER_ECU)
                    && text.endsWith(VeAutotunePane.OLD_TUNE), when + ": " + text);
                assertFalse(ride.rig.pane.burn.isEnabled(), when);

                ride.rig.whileAsked = null;
                ride.rig.reconnect();
                ride.hold(NEVER, 1);
                assertFalse(says(ride).contains(VeAutotunePane.OLD_TUNE), when + ": " + says(ride));
                ride.engineStops();
                ride.restore();
                ride.assertFuelOfStart(when);
            });
        }
    }

    /** The question on a running engine says that the trims come on top. */
    @Test
    void theTrimsAreBackAndTheEngineRuns() throws Exception, IniParsingException {
        VeStartFuelRide.on(trims(8), ride -> {
            ride.session();
            ride.apply();
            ride.restarts(ride.rig.ecu.working.clone());
            ride.hold(NEVER, 3);
            ride.restore();
            assertEquals(1, ride.asked.size());
            assertTrue(ride.asked.get(0).startsWith("The engine is running. Restoring gives 40 cells less VE than the ECU "
                + "runs now, up to "), ride.asked.get(0));
            assertTrue(ride.asked.get(0).endsWith(" % less. The ECU holds the learned trims from before they were moved "
                + "into the VE, and they count on top. Restore?"), ride.asked.get(0));
            ride.assertFuelOfStart("trims back");
        });
    }

    /**
     * What Restore burned holds the moved trims: the cleared ones are saved with it, or, where the ECU does not save
     * them, the old ones that a key cycle brings back are cleared.
     */
    @Test
    void aKeyCycleAfterRestoreCountsTheTrimsOnce() throws Exception, IniParsingException {
        for (boolean burned : new boolean[]{false, true}) {
            for (boolean stores : new boolean[]{true, false}) {
                for (double trim : new double[]{8, -8}) {
                    String when = (burned ? "Apply burned, " : "Apply not burned, ") + (stores ? "" : "not ") + "saved, "
                        + trim + " %";
                    VeStartFuelRide.on(trims(trim), ride -> {
                        ride.session();
                        ride.storesTrims = stores;
                        ride.apply();
                        if (burned) {
                            ride.burn();
                        }
                        int saves = ride.rig.ecu.saves;
                        ride.restore();
                        assertTrue(ride.rig.ecu.saves > saves, when + ": Restore's Burn has the ECU save its trims");
                        ride.keyCycle();
                        ride.hold(NEVER, 3);
                        ride.assertFuelOfStart(when);
                        assertEquals(stores ? 1 : 2, ride.rig.ecu.resets, when);
                        ride.keyCycle();
                        ride.hold(NEVER, 3);
                        ride.assertFuelOfStart(when + ", once more");
                    });
                }
            }
        }
    }

    /** No read, no write: the text that is there, and the next press is as good. */
    @Test
    void trimsThatCannotBeReadAtRestore() throws Exception, IniParsingException {
        VeStartFuelRide.on(trims(8), ride -> {
            ride.session();
            ride.apply();
            byte[] applied = ride.rig.ecu.ram.getContent().clone();
            ride.rig.ecu.readWorks = false;
            ride.pressRestore();
            assertArrayEquals(applied, ride.rig.ecu.ram.getContent());
            assertTrue(says(ride).startsWith("The ECU's learned trims could not be read, so it is unknown which starting VE "
                + "gives the fuel of Start. Nothing was written. Check the connection, then press Restore starting VE "
                + "again."), says(ride));
            ride.rig.ecu.readWorks = true;
            ride.restore();
            ride.assertFuelOfStart("the second press");
        });
    }

    /** Stored trims that may still land would count on top of a VE written for cleared ones. */
    @Test
    void trimsTheEcuStillLoads() throws Exception, IniParsingException {
        VeStartFuelRide.on(trims(8), ride -> {
            ride.load.put(VeLtftTrims.LOAD_PENDING, 0.0);
            ride.load.put(VeLtftTrims.LOAD_ERROR, 0.0);
            ride.load.put(VeLtftTrims.SD_PRESENT, 1.0);
            ride.load.put(VeLtftTrims.HITS, 0.0);
            ride.session();
            ride.apply();
            ConfigurationImage applied = ride.rig.ecu.working.clone();
            ride.load.put(VeLtftTrims.LOAD_PENDING, 1.0);
            ride.restarts(applied);
            ride.rig.ecu.trims = trims(0);
            ride.pressRestore();
            assertArrayEquals(applied.getContent(), ride.rig.ecu.ram.getContent());
            assertTrue(says(ride).startsWith(VeAutotunePane.STILL_LOADING), says(ride));
            // The ECU gave up its wait: the trims it shows are proven once the engine ran.
            ride.load.put(VeLtftTrims.LOAD_PENDING, 0.0);
            ride.load.put(VeLtftTrims.LOAD_ERROR, 1.0);
            ride.engineStops();
            ride.pressRestore();
            assertArrayEquals(applied.getContent(), ride.rig.ecu.ram.getContent());
            assertTrue(says(ride).startsWith(VeAutotunePane.RUN_FIRST), says(ride));
            ride.rig.ecu.trims = VeApplySequenceTest.FakeEcu.copy(ride.flashTrims);
            ride.hold(NEVER, 4);
            ride.engineStops();
            ride.restore();
            ride.assertFuelOfStart("they landed");
        });
    }

    /**
     * While the ECU loads its stored trims every frame voids what was read: Restore says that it loads, not that the ECU
     * changed. Without a move the starting VE needs no trims: it is written, whatever loads while the question is open.
     */
    @Test
    void restoreIsPressedWhileTheEcuLoads() throws Exception, IniParsingException {
        for (boolean moved : new boolean[]{true, false}) {
            VeStartFuelRide.on(trims(8), ride -> {
                reportsItsLoad(ride);
                byte[] start = ride.rig.ecu.ram.getRange(18, 80);
                ride.session();
                if (moved) {
                    ride.apply();
                }
                byte[] before = ride.rig.ecu.ram.getRange(18, 80);
                ride.up = 0;
                ride.load.put(VeLtftTrims.LOAD_PENDING, 1.0);
                ride.rig.reconnect();
                ride.hold(NEVER, 1);
                ride.rig.whileAsked = () -> ride.hold(NEVER, 1);
                ride.rig.ecu.holdStartRead = true;
                ride.rig.pane.restore.doClick();
                ride.rig.ecu.holdStartRead = false;
                ride.hold(NEVER, 1);
                assertEquals(moved, ride.rig.ecu.heldStartRead != null);
                if (moved) {
                    ride.load.put(VeLtftTrims.LOAD_PENDING, 0.0);
                    ride.hold(NEVER, VeAutotunePane.TEST_FRAME_SECONDS);
                    ride.rig.ecu.heldStartRead.accept(ride.rig.ecu.trims);
                    ride.hold(NEVER, 1);
                }
                assertEquals(moved ? 0 : 1, ride.asked.size());
                assertArrayEquals(moved ? before : start, ride.rig.ecu.ram.getRange(18, 80));
                assertTrue(says(ride).startsWith(moved ? VeAutotunePane.STILL_LOADING : BACK), says(ride));
            });
        }
    }

    /** The ECU did not clear the trims: they still belong to the VE of Start, and the half-done move ends with Restore. */
    @Test
    void aMoveThatStoppedBeforeTheClear() throws Exception, IniParsingException {
        VeStartFuelRide.on(trims(8), ride -> {
            byte[] start = ride.rig.ecu.ram.getRange(18, 80);
            ride.session();
            ride.rig.ecu.resetClears = false;
            halfDone(ride);
            ride.rig.ecu.resetClears = true;
            assertEquals(8, ride.percent(REAR, NEVER), 0.3, "the trims count twice");
            ride.restore();
            assertArrayEquals(start, ride.rig.ecu.ram.getRange(18, 80));
            ride.assertFuelOfStart("not cleared");
            ride.keyCycle();
            ride.assertFuelOfStart("burned");
        });
    }

    /** The trims are cleared, but the moved VE did not go out: negative ones are missing in the in-between VE. */
    @Test
    void aMoveThatStoppedAfterTheClear() throws Exception, IniParsingException {
        for (boolean stores : new boolean[]{true, false}) {
            VeStartFuelRide.on(trims(-8), ride -> {
                ride.session();
                ride.storesTrims = stores;
                ride.rig.ecu.editsAllowed = false;
                halfDone(ride);
                ride.rig.ecu.editsAllowed = true;
                assertEquals(0, ride.rig.ecu.trims[REAR][NEVER[0]][NEVER[1]], 0, "cleared");
                assertEquals(0, ride.rig.ecu.saves);
                ride.restore();
                ride.assertFuelOfStart("half done");
                assertEquals(1, ride.rig.ecu.saves, "Restore's Burn has the ECU save the cleared trims");
                VeLiveSession session = ride.rig.pane.writer.session;
                assertTrue(session.tunes.contains(ride.rig.pane.tunesForUnitTest().get(REAR)), "the tables show the session");
                assertEquals(0, session.changedCells(), "no change since Start: the lower VE is the trims'");
                ride.keyCycle();
                ride.hold(NEVER, 3);
                ride.assertFuelOfStart("burned, " + (stores ? "" : "not ") + "saved");
                assertEquals(stores ? 1 : 2, ride.rig.ecu.resets, "old trims that come back are cleared");
            });
        }
    }

    private static void halfDone(VeStartFuelRide ride) {
        ride.engineStops();
        ride.rig.pane.moveTrims.doClick();
        for (int i = 0; i < 40 && ride.rig.pane.sequence.busy(); i++) {
            ride.engineStops();
        }
        assertEquals(VeApplySequence.Phase.FAILED, ride.rig.pane.sequence.phase());
        assertFalse(ride.rig.pane.sequence.changedNothing(), ride.rig.pane.sequence.message());
    }

    /** A move that changed nothing in the ECU leaves Restore as it was. */
    @Test
    void aMoveThatChangedNothing() throws Exception, IniParsingException {
        VeStartFuelRide.on(trims(8), ride -> {
            byte[] start = ride.rig.ecu.ram.getRange(18, 80);
            ride.session();
            ride.engineStops();
            ride.rig.ecu.editsAllowed = false;
            ride.rig.pane.moveTrims.doClick();
            ride.engineStops();
            assertTrue(ride.rig.pane.sequence.changedNothing(), ride.rig.pane.sequence.message());
            ride.rig.ecu.editsAllowed = true;
            ride.pressRestore();
            assertArrayEquals(start, ride.rig.ecu.ram.getRange(18, 80));
            ride.assertFuelOfStart("no move");
            assertTrue(says(ride).startsWith(BACK), says(ride));
        });
    }

    /** Without a move Restore writes the starting VE to the byte, also when the ECU only learned on after Stop. */
    @Test
    void withoutAMoveTheStartingVeComesBack() throws Exception, IniParsingException {
        VeStartFuelRide.on(trims(8), ride -> {
            byte[] start = ride.rig.ecu.ram.getRange(18, 80);
            ride.session();
            ride.learned(NEVER, 0.1);
            ride.engineStops();
            ride.restore();
            assertArrayEquals(start, ride.rig.ecu.ram.getRange(18, 80));
        });
    }

    /** Start itself moved the trims, and the ECU learned and Apply moved again after the session. */
    @Test
    void aMoveByStartAndOneAfterTheSession() throws Exception, IniParsingException {
        VeStartFuelRide.on(trims(8), ride -> {
            ride.hold(NEVER, 2);
            ride.engineStops();
            ConfigurationImage before = ride.rig.ecu.working.clone();
            ride.moveTrims();
            ride.undoTo(before);
            // The trims are gone from both: Start finishes the move first.
            ride.rig.pane.start.doClick();
            ride.engineStops();
            assertTrue(ride.rig.pane.liveActive(), says(ride));
            assertEquals(54, ride.ve(REAR, NEVER), 0.15);
            ride.noteFuel();
            ride.hold(SESSION, 20);
            ride.hold(NEVER, 1);
            ride.stop();
            ride.learned(NEVER, 0.05);
            ride.learned(HIGH, -0.04);
            ride.apply();
            ride.restore();
            ride.assertFuelOfStart("after both");
            ride.keyCycle();
            ride.assertFuelOfStart("burned");
        });
    }

    /** Restore is offered exactly while the ECU does not hold what it would write. */
    @Test
    void whenRestoreIsOffered() throws Exception, IniParsingException {
        VeStartFuelRide.on(trims(8), ride -> {
            ride.hold(NEVER, 2);
            ride.start();
            ride.stop();
            assertFalse(ride.rig.pane.restore.isEnabled(), "the session changed nothing");
            ConfigurationImage before = ride.rig.ecu.working.clone();
            ride.moveTrims();
            assertFalse(ride.rig.pane.restore.isEnabled(), "the moved VE is the starting VE with the trims in");
            ride.undoTo(before);
            assertTrue(ride.rig.pane.restore.isEnabled(), "undone, the cells run without their trims");
            ride.restore();
            ride.assertFuelOfStart("after Undo");
            assertFalse(ride.rig.pane.restore.isEnabled(), "restored");
        });
    }

    /** The button says what it writes: the VE of Start, or since a move the fuel of Start. */
    @Test
    void whatTheButtonSaysItDoes() throws Exception, IniParsingException {
        VeStartFuelRide.on(trims(8), ride -> {
            assertEquals(VeAutotunePane.RESTORE_TIP, tip(ride), "before any session");
            ride.session();
            assertEquals("Writes the VE from the start of live tuning back to the ECU.", tip(ride));
            ride.engineStops();
            ride.rig.ecu.editsAllowed = false;
            ride.rig.pane.moveTrims.doClick();
            ride.engineStops();
            assertEquals(VeAutotunePane.RESTORE_TIP, tip(ride), "that move changed nothing");
            ride.rig.ecu.editsAllowed = true;
            ride.moveTrims();
            assertEquals("Brings back the fuel from the start of live tuning. The learned trims moved into the VE since "
                + "are counted in.", tip(ride));
            ride.start();
            assertEquals(VeAutotunePane.RESTORE_TIP, tip(ride), "this session started with them in the VE");
        });
    }

    private static String tip(VeStartFuelRide ride) {
        return plain(ride.rig.pane.restore.getToolTipText());
    }

    /** The ECU restarted, its trims cannot be read, and Tuning sent it the moved VE: they may be back on top of it. */
    @Test
    void restoreIsOfferedWhileTheTrimsAreNotKnown() throws Exception, IniParsingException {
        VeStartFuelRide.on(trims(-8), ride -> {
            ride.hold(NEVER, 2);
            ride.start();
            ride.stop();
            ride.moveTrims();
            assertFalse(ride.rig.pane.restore.isEnabled());
            ride.rig.ecu.readWorks = false;
            ride.restarts(ride.rig.ecu.working.clone());
            assertEquals(-8, ride.percent(REAR, NEVER), 0.3, "twice");
            assertTrue(ride.rig.pane.restore.isEnabled());
            ride.rig.ecu.readWorks = true;
            ride.restore();
            ride.assertFuelOfStart("read at the press");
        });
    }

    /** Undo in Tuning from the restored VE: first the applied VE, further back one without the trims, which is said. */
    @Test
    void undoAfterRestore() throws Exception, IniParsingException {
        VeStartFuelRide.on(trims(8), ride -> {
            ride.session();
            ConfigurationImage ridden = ride.rig.ecu.working.clone();
            ride.apply();
            ConfigurationImage applied = ride.rig.ecu.working.clone();
            ride.restore();
            ride.undoTo(applied);
            assertEquals(0, ride.percent(REAR, NEVER), 0.15);
            assertEquals("", debtLine(ride));
            ride.undoTo(ridden);
            assertEquals(-7.5, ride.percent(REAR, NEVER), 0.3);
            assertEquals(VeTrimDebtCheck.LOST, debtLine(ride));
        });
    }

    /** The rear's status line about moved trims that the ECU's VE does not hold; empty for none. */
    private static String debtLine(VeStartFuelRide ride) {
        String detail = ride.rig.pane.cylinderLine(REAR).detail;
        return VeTrimDebtCheck.LOST.equals(detail) ? detail : "";
    }
}
