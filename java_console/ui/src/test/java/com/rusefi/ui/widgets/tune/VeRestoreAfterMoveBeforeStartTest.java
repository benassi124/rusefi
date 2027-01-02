package com.rusefi.ui.widgets.tune;

import com.opensr5.ConfigurationImage;
import com.rusefi.ini.reader.IniParsingException;
import org.junit.jupiter.api.Test;

import static com.rusefi.ui.widgets.tune.VeStartFuelRide.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * [tag:ve_restore_after_move] The learned trims were moved into the VE before Start, and a restart of the ECU brings
 * them back with the VE from before the move: the fuel of every cell after Restore starting VE against Start, both
 * cylinders.
 */
class VeRestoreAfterMoveBeforeStartTest {
    private static final String BACK = "The starting VE is back in the ECU. Live tuning stopped.";
    private static final String TRIMS_BACK = "The ECU holds the learned trims again that were moved into the VE, so "
        + "the starting VE is written back without them: fuel is as at Start.";

    private static final String OTHER_TRIMS = "Nothing was written: the ECU's learned trims are not the ones it had at "
        + "Start";

    private interface Case {
        void run(VeStartFuelRide ride, String when);
    }

    /** Both signs of the trims, with and without what newer firmware says of the load of its stored trims. */
    private static void each(Case test) throws Exception, IniParsingException {
        for (double trim : new double[]{-8, 8}) {
            for (boolean reports : new boolean[]{false, true}) {
                VeStartFuelRide.on(trims(trim), ride -> {
                    if (reports) {
                        reportsItsLoad(ride);
                    }
                    ride.hold(NEVER, 2);
                    test.run(ride, trim + " %" + (reports ? ", reported" : ""));
                });
            }
        }
    }

    private static void reportsItsLoad(VeStartFuelRide ride) {
        ride.load.put(VeLtftTrims.LOAD_PENDING, 0.0);
        ride.load.put(VeLtftTrims.LOAD_ERROR, 0.0);
        ride.load.put(VeLtftTrims.SD_PRESENT, 1.0);
        ride.load.put(VeLtftTrims.HITS, 0.0);
    }

    /** The tab's live line. */
    private static String says(VeStartFuelRide ride) {
        return plain(ride.rig.pane.liveState.getText());
    }

    /** Live tuning starts and rides one cell. */
    private static void startAndRide(VeStartFuelRide ride) {
        ride.start();
        ride.hold(SESSION, 20);
        ride.hold(NEVER, 1);
        assertTrue(ride.percent(REAR, SESSION) > 3, "the session added fuel");
    }

    /** What the ECU learned after the move is part of the fuel of Start; flash does not hold it. */
    private static void learnsALittle(VeStartFuelRide ride) {
        ride.learned(NEVER, 0.02);
        ride.learned(HIGH, -0.03);
    }

    /** More cells than may have changed where trims count as the same ({@link VeTrimMove#FRESH_CELLS}). */
    private static void learnsInFourCells(VeStartFuelRide ride) {
        ride.learned(NEVER, 0.05);
        ride.learned(HIGH, 0.03);
        ride.learned(PREVIEW, -0.02);
        ride.learned(new int[]{0, 0}, 0.04);
    }

    /** The ECU restarts on a link that outlives it, and the console opens that one again. */
    private static void restartsOnTheLink(VeStartFuelRide ride) {
        ride.rig.ecu.trims = VeApplySequenceTest.FakeEcu.copy(ride.flashTrims);
        ride.rig.pane.reopenLink = () -> {
            ride.rig.disconnect();
            return true;
        };
        ride.up = 0;
        ride.hold(NEVER, VeAutotunePane.TEST_FRAME_SECONDS);
        ride.keyCycle();
    }

    /** Every cell of both cylinders has the fuel of Start, with the old trims in the ECU. */
    private static void assertFuelWithTrims(VeStartFuelRide ride, String when) {
        for (int table = 0; table < 2; table++) {
            for (int row = 0; row < ROWS; row++) {
                for (int col = 0; col < COLS; col++) {
                    String at = when + ": table " + table + " row " + row + " column " + col;
                    assertEquals(0, ride.percent(table, new int[]{row, col}), 0.2, at);
                    assertEquals(ride.flashTrims[table][row][col], ride.rig.ecu.trims[table][row][col], 1e-9, at);
                }
            }
        }
    }

    /** Restore in a session that is live, which leaves the Burn to the tuner. */
    private static void restoresLive(VeStartFuelRide ride, String when) {
        ride.pressRestore();
        assertTrue(says(ride).startsWith(TRIMS_BACK) && says(ride).endsWith(BACK), says(ride));
        assertFuelWithTrims(ride, when);
        assertFalse(ride.rig.pane.restore.isEnabled(), when);
    }

    /** Restore gives the fuel of Start, and so does the ECU after one more key cycle. */
    private static void restores(VeStartFuelRide ride, String when) {
        ride.restore();
        assertFuelWithTrims(ride, when);
        assertTrue(says(ride).startsWith(TRIMS_BACK) && says(ride).endsWith(BACK), says(ride));
        assertFalse(ride.rig.pane.restore.isEnabled(), when);
        ride.keyCycle();
        ride.hold(NEVER, 2);
        assertFuelWithTrims(ride, when + ", burned");
        assertFalse(ride.rig.pane.restore.isEnabled(), when + ", burned");
    }

    private static byte[] ve(VeStartFuelRide ride) {
        return ride.rig.ecu.ram.getRange(18, 80);
    }

    /** The move was not burned, the ECU learned a little more, and a key cycle ends the session. */
    @Test
    void aKeyCycleBringsTheTrimsBack() throws Exception, IniParsingException {
        each((ride, when) -> {
            ride.moveTrims();
            learnsALittle(ride);
            startAndRide(ride);
            ride.keyCycle();
            assertEquals(-2, ride.percent(REAR, NEVER), 0.2, when + ": what it had learned is gone");
            ride.hold(NEVER, 2);
            assertEquals(VeLiveWindow.html(VeAutotunePane.RESTORE_FUEL_TIP), ride.rig.pane.restore.getToolTipText());
            restores(ride, when);
        });
    }

    /** Nothing else changed: the ECU has the fuel of Start already. */
    @Test
    void theFuelOfStartIsThereAfterTheKeyCycle() throws Exception, IniParsingException {
        each((ride, when) -> {
            ride.moveTrims();
            startAndRide(ride);
            ride.keyCycle();
            assertFuelWithTrims(ride, when);
            assertFalse(ride.rig.pane.restore.isEnabled(), when);
        });
    }

    /** The tab could not read the trims after the key cycle: the press reads them. */
    @Test
    void theTrimsAreNotKnownBeforeThePress() throws Exception, IniParsingException {
        each((ride, when) -> {
            byte[] before = ve(ride);
            ride.moveTrims();
            startAndRide(ride);
            ride.rig.ecu.readWorks = false;
            ride.keyCycle();
            ride.hold(NEVER, 2);
            ride.rig.ecu.readWorks = true;
            ride.pressRestore();
            assertEquals(0, ride.asked.size(), "no cell gets less: " + ride.asked);
            assertArrayEquals(before, ve(ride), when);
            assertFuelWithTrims(ride, when);
        });
    }

    /** Tuning sends the restarted ECU the VE of the session, over trims that count twice there. */
    @Test
    void theRestartedEcuGetsTheVeOfTheSession() throws Exception, IniParsingException {
        each((ride, when) -> {
            ride.moveTrims();
            startAndRide(ride);
            ride.restarts(ride.rig.ecu.working.clone());
            ride.hold(NEVER, 1);
            assertTrue(ride.rig.pane.liveActive(), when);
            restoresLive(ride, when);
        });
    }

    /** The same, and the session has changed nothing yet: the VE is the one of Start, its fuel was not. */
    @Test
    void theRestartedEcuGetsTheVeOfStart() throws Exception, IniParsingException {
        each((ride, when) -> {
            ride.moveTrims();
            byte[] start = ve(ride);
            ride.start();
            ride.hold(NEVER, 1);
            ride.restarts(ride.rig.ecu.working.clone());
            ride.hold(NEVER, 1);
            assertArrayEquals(start, ve(ride), when);
            assertEquals(100 * ride.flashTrims[REAR][NEVER[0]][NEVER[1]], ride.percent(REAR, NEVER), 0.2, when);
            restoresLive(ride, when);
        });
    }

    /** [tag:ve_ecu_restart] The same restart, proven by the live data. */
    @Test
    void aProvenRestartBringsTheTrimsBack() throws Exception, IniParsingException {
        for (double trim : new double[]{-8, 8}) {
            VeStartFuelRide.on(trims(trim), ride -> {
                reportsItsLoad(ride);
                ride.hold(NEVER, 2);
                ride.moveTrims();
                learnsALittle(ride);
                startAndRide(ride);
                restartsOnTheLink(ride);
                ride.hold(NEVER, 2);
                assertEquals(-2, ride.percent(REAR, NEVER), 0.2, trim + " %");
                restores(ride, trim + " %");
            });
        }
    }

    /** The ECU learned after a first move, and a second one took that in; its flash still holds the first trims. */
    @Test
    void twoMovesBeforeStart() throws Exception, IniParsingException {
        for (boolean burned : new boolean[]{false, true}) {
            each((ride, when) -> {
                ride.storesTrims = !burned;
                ride.moveTrims();
                if (burned) {
                    ride.burn();
                }
                ride.hold(NEVER, 2);
                ride.learned(NEVER, 0.05);
                ride.learned(HIGH, -0.04);
                ride.moveTrims();
                startAndRide(ride);
                ride.keyCycle();
                ride.hold(NEVER, 2);
                restores(ride, when + ", the first one burned: " + burned);
            });
        }
    }

    /** Start itself finished the move, and the ECU learned a little since the key cycle. */
    @Test
    void startMadeTheMove() throws Exception, IniParsingException {
        each((ride, when) -> {
            ConfigurationImage before = ride.rig.ecu.working.clone();
            ride.moveTrims();
            byte[] start = ve(ride);
            ride.undoTo(before);
            ride.rig.pane.start.doClick();
            ride.engineStops();
            assertTrue(ride.rig.pane.liveActive(), says(ride));
            assertArrayEquals(start, ve(ride), when);
            ride.noteFuel();
            ride.hold(SESSION, 20);
            ride.hold(NEVER, 1);
            ride.keyCycle();
            ride.learned(HIGH, 0.1);
            ride.hold(NEVER, 2);
            ride.restore();
            for (int table = 0; table < 2; table++) {
                assertEquals(0, ride.percent(table, NEVER), 0.2, when);
                assertEquals(0, ride.percent(table, SESSION), 0.2, when);
                assertEquals(0, ride.percent(table, HIGH), 0.2, when);
            }
        });
    }

    /** A large negative trim that the move left out: the cell ran without it at Start. */
    @Test
    void aTrimTheMoveLeftOut() throws Exception, IniParsingException {
        VeStartFuelRide.on(with(trims(-8), HIGH, -0.2), ride -> {
            ride.hold(NEVER, 2);
            ride.moveTrims();
            assertEquals(50, ride.ve(REAR, HIGH), 1e-9);
            startAndRide(ride);
            ride.keyCycle();
            ride.hold(NEVER, 2);
            assertEquals(-20, ride.percent(REAR, HIGH), 0.1);
            restores(ride, "left out");
        });
    }

    /** Both cylinders are on fuel bank 1, so only the rear's VE is learned. */
    @Test
    void oneTrimBankForBothCylinders() throws Exception, IniParsingException {
        for (double trim : new double[]{-8, 8}) {
            VeStartFuelRide.on(new double[][][]{trims(trim)[REAR], trims(0)[FRONT]}, ride -> {
                ride.rig.ecu.edit(image -> image.getContent()[142] = 0);
                ride.flash = ride.rig.ecu.working.clone();
                ride.rig.pane.refresh();
                ride.hold(NEVER, 2);
                ride.moveTrims();
                assertEquals(60 * (1 + trim / 100), ride.ve(FRONT, NEVER), 0.3, "moved into both");
                startAndRide(ride);
                ride.restarts(ride.rig.ecu.working.clone());
                ride.hold(NEVER, 2);
                assertEquals(trim, ride.percent(FRONT, NEVER), 0.3);
                restoresLive(ride, trim + " %");
            });
        }
    }

    /**
     * [tag:ve_trim_load] Start read zeros before the engine had run on that connection: nobody knows whether the stored
     * trims were there. The ones moved before Start are in its VE already and are not counted in again.
     */
    @Test
    void theTrimsAtStartAreNotKnown() throws Exception, IniParsingException {
        for (double trim : new double[]{-8, 8}) {
            for (boolean movedAgain : new boolean[]{false, true}) {
                VeStartFuelRide.on(trims(trim), ride -> {
                    String when = trim + " %, moved again: " + movedAgain;
                    reportsItsLoad(ride);
                    ride.hold(NEVER, 2);
                    ride.moveTrims();
                    byte[] start = ve(ride);
                    double[][][] stored = ride.flashTrims;
                    ride.flashTrims = trims(0);
                    ride.load.put(VeLtftTrims.LOAD_ERROR, 1.0);
                    ride.restarts(ride.rig.ecu.working.clone());
                    ride.start();
                    ride.flashTrims = stored;
                    ride.keyCycle();
                    ride.hold(NEVER, 3);
                    assertEquals(0, ride.percent(REAR, NEVER), 0.2, when);
                    if (movedAgain) {
                        ride.moveTrims();
                        assertArrayEquals(start, ve(ride), when);
                    }
                    assertFalse(ride.rig.pane.restore.isEnabled(), when);
                });
            }
        }
    }

    /** The trims were moved, a session added fuel, and the ECU restarted with its old trims on what Tuning sent it. */
    private static void sessionThenOldTrims(VeStartFuelRide ride) {
        ride.moveTrims();
        learnsALittle(ride);
        startAndRide(ride);
        ride.restarts(ride.rig.ecu.working.clone());
        ride.hold(NEVER, 1);
    }

    private static void assertNothingWritten(VeStartFuelRide ride, byte[] before, String line, String when) {
        assertArrayEquals(before, ve(ride), when + ": nothing is written");
        assertTrue(says(ride).startsWith(line), when + ": " + says(ride));
    }

    /** No read, no write; the next press is as good. */
    @Test
    void theTrimsCannotBeRead() throws Exception, IniParsingException {
        each((ride, when) -> {
            sessionThenOldTrims(ride);
            byte[] before = ve(ride);
            ride.rig.ecu.readWorks = false;
            ride.pressRestore();
            assertNothingWritten(ride, before, "The ECU's learned trims could not be read, so it is unknown which "
                + "starting VE gives the fuel of Start. Nothing was written.", when);
            ride.rig.ecu.readWorks = true;
            restoresLive(ride, when);
        });
    }

    /** [tag:ve_trim_load] Stored trims that may still land would count on top of the VE of Start. */
    @Test
    void theEcuMayStillLoadItsTrims() throws Exception, IniParsingException {
        for (double trim : new double[]{-8, 8}) {
            VeStartFuelRide.on(trims(trim), ride -> {
                String when = trim + " %";
                reportsItsLoad(ride);
                ride.hold(NEVER, 2);
                ride.moveTrims();
                startAndRide(ride);
                ride.load.put(VeLtftTrims.LOAD_PENDING, 1.0);
                ride.restarts(ride.rig.ecu.working.clone());
                ride.rig.ecu.trims = trims(0);
                byte[] before = ve(ride);
                ride.pressRestore();
                assertNothingWritten(ride, before, VeAutotunePane.STILL_LOADING, when);
                // The ECU gave up its wait: the trims it shows are proven once the engine ran.
                ride.load.put(VeLtftTrims.LOAD_PENDING, 0.0);
                ride.load.put(VeLtftTrims.LOAD_ERROR, 1.0);
                ride.engineStops();
                ride.pressRestore();
                assertNothingWritten(ride, before, VeAutotunePane.RUN_FIRST, when);
                ride.rig.ecu.trims = VeApplySequenceTest.FakeEcu.copy(ride.flashTrims);
                ride.hold(NEVER, 4);
                restoresLive(ride, when + ": they landed");
            });
        }
    }

    /** [tag:ve_same_run] What was read, or asked, is of the ECU before its restart. */
    @Test
    void theEcuRestartsBeforeTheVeIsWritten() throws Exception, IniParsingException {
        String changed = "Nothing was restored: live tuning started again or the ECU changed.";
        for (boolean asked : new boolean[]{false, true}) {
            each((ride, when) -> {
                String at = when + (asked ? ", during the question" : ", during the read");
                sessionThenOldTrims(ride);
                ConfigurationImage session = ride.rig.ecu.working.clone();
                // The ECU has saved the cleared trims by the restart.
                double[][][] old = ride.flashTrims;
                if (asked) {
                    ride.rig.whileAsked = () -> {
                        ride.flashTrims = trims(0);
                        ride.restarts(session);
                    };
                    ride.rig.pane.restore.doClick();
                    assertEquals(1, ride.asked.size(), at);
                } else {
                    ride.rig.ecu.holdStartRead = true;
                    ride.rig.pane.restore.doClick();
                    ride.rig.ecu.holdStartRead = false;
                    ride.flashTrims = trims(0);
                    ride.restarts(session);
                    ride.rig.ecu.heldStartRead.accept(old);
                }
                assertNothingWritten(ride, session.getRange(18, 80), changed, at);
            });
        }
    }

    /** The ECU saved the cleared trims: the VE of Start comes back to the byte, whatever the ECU learned since. */
    @Test
    void theTrimsDoNotComeBack() throws Exception, IniParsingException {
        each((ride, when) -> {
            ride.moveTrims();
            byte[] start = ve(ride);
            ride.burn();
            startAndRide(ride);
            ride.stop();
            ride.keyCycle();
            ride.hold(NEVER, 2);
            learnsInFourCells(ride);
            assertEquals(VeLiveWindow.html(VeAutotunePane.RESTORE_TIP), ride.rig.pane.restore.getToolTipText(), when);
            ride.restore();
            assertArrayEquals(start, ve(ride), when);
            assertEquals(BACK, says(ride), when);
            assertEquals(5, ride.percent(REAR, NEVER), 0.1, when);
        });
    }

    /** The move was burned and the save of its clear never landed: the check after the key cycle clears the trims. */
    @Test
    void theClearWasNeverSaved() throws Exception, IniParsingException {
        each((ride, when) -> {
            ride.storesTrims = false;
            ride.moveTrims();
            byte[] start = ve(ride);
            ride.burn();
            startAndRide(ride);
            ride.stop();
            ride.keyCycle();
            ride.hold(NEVER, 2);
            assertEquals(0, ride.rig.ecu.trims[REAR][NEVER[0]][NEVER[1]], 1e-9, when + ": cleared");
            ride.restore();
            assertArrayEquals(start, ve(ride), when);
            ride.assertFuelOfStart(when);
        });
    }

    /**
     * The same, but the check could not read the trims: it is due again while Restore reads them or asks, or while its
     * VE is on its way. That VE is for trims that the ECU still has then.
     */
    @Test
    void theCheckWaitsForRestore() throws Exception, IniParsingException {
        for (String during : new String[]{"read", "question", "write"}) {
            each((ride, when) -> {
                String at = when + ", during the " + during;
                ride.storesTrims = false;
                ride.moveTrims();
                ride.burn();
                startAndRide(ride);
                ride.stop();
                ride.rig.ecu.readWorks = false;
                ride.keyCycle();
                ride.hold(NEVER, 1);
                ride.rig.ecu.readWorks = true;
                int resets = ride.rig.ecu.resets;
                if (during.equals("write")) {
                    // The check is due 10 s after it failed, 3 s of which are over.
                    ride.hold(NEVER, 6);
                    ride.rig.ecu.upload = false;
                    ride.rig.pane.restore.doClick();
                    ride.hold(NEVER, 2);
                    ride.rig.ecu.ram = ride.rig.ecu.working.clone();
                    ride.rig.ecu.upload = true;
                    ride.hold(NEVER, 1);
                } else if (during.equals("question")) {
                    ride.rig.whileAsked = () -> ride.hold(NEVER, VeApplySequence.ANSWER_SECONDS + 1);
                    ride.restore();
                    assertEquals(1, ride.asked.size(), at);
                } else {
                    ride.rig.ecu.holdStartRead = true;
                    ride.rig.pane.restore.doClick();
                    ride.rig.ecu.holdStartRead = false;
                    double[][][] read = VeApplySequenceTest.FakeEcu.copy(ride.rig.ecu.trims);
                    ride.hold(NEVER, VeApplySequence.ANSWER_SECONDS + 1);
                    ride.rig.ecu.heldStartRead.accept(read);
                    ride.hold(NEVER, 1);
                }
                assertFuelWithTrims(ride, at);
                assertEquals(resets, ride.rig.ecu.resets, at);
                ride.hold(NEVER, VeApplySequence.ANSWER_SECONDS + 1);
                assertFuelWithTrims(ride, at + ", checked");
                ride.keyCycle();
                ride.hold(NEVER, 2);
                assertFuelWithTrims(ride, at + ", burned");
            });
        }
    }

    /** Another move came after the session, and the trims of the one before Start are back. */
    @Test
    void aMoveBeforeTheSessionAndOneAfterIt() throws Exception, IniParsingException {
        each((ride, when) -> {
            ride.storesTrims = false;
            ride.moveTrims();
            ride.burn();
            ride.learned(NEVER, 0.02);
            startAndRide(ride);
            ride.stop();
            ride.learned(HIGH, -0.03);
            ride.moveTrims();
            ride.keyCycle();
            ride.hold(NEVER, 2);
            ride.restore();
            assertFuelWithTrims(ride, when);
        });
    }

    /** Without a move before Start the starting VE comes back at once, without a read of the trims. */
    @Test
    void withoutAMoveNothingIsRead() throws Exception, IniParsingException {
        each((ride, when) -> {
            byte[] start = ve(ride);
            startAndRide(ride);
            ride.stop();
            int reads = ride.rig.ecu.reads;
            ride.rig.pane.restore.doClick();
            assertEquals(reads, ride.rig.ecu.reads, when);
            assertArrayEquals(start, ve(ride), when);
        });
    }

    /** Both signs of the trims, on an ECU that gave up its wait for the stored ones, as at most power-ups. */
    private static void eachGaveUp(Case test) throws Exception, IniParsingException {
        for (double trim : new double[]{-8, 8}) {
            VeStartFuelRide.on(trims(trim), ride -> {
                reportsItsLoad(ride);
                ride.load.put(VeLtftTrims.LOAD_ERROR, 1.0);
                ride.hold(NEVER, 5);
                test.run(ride, trim + " %");
            });
        }
    }

    /** Live tuning starts on the VE with the moved trims in and takes fuel out of one cell. */
    private static void startAndTakeFuelOut(VeStartFuelRide ride) {
        ride.start();
        for (int table = 0; table < 2; table++) {
            ride.need[table][SESSION[0]][SESSION[1]] = 0.93 * ride.fuel(table, SESSION[0], SESSION[1]);
        }
        ride.hold(SESSION, 30);
        ride.hold(NEVER, 1);
        for (int table = 0; table < 2; table++) {
            assertTrue(ride.percent(table, SESSION) < -4, "fuel came out: " + ride.percent(table, SESSION));
        }
    }

    /** The link drops under an ECU that runs on: it has the VE and the trims it had. */
    private static void losesTheLink(VeStartFuelRide ride) {
        double[][][] stored = ride.flashTrims;
        ride.flashTrims = VeApplySequenceTest.FakeEcu.copy(ride.rig.ecu.trims);
        ride.restarts(ride.rig.ecu.working.clone());
        ride.flashTrims = stored;
    }

    /** Restore writes the VE of Start at once. */
    private static void restoresTheVe(VeStartFuelRide ride, byte[] start, String when) {
        ride.pressRestore();
        assertArrayEquals(start, ve(ride), when + ": " + says(ride));
        assertEquals(BACK, says(ride), when);
    }

    /** The stored trims land on the VE of Start, and the record's check clears them; the same after a key cycle. */
    private static void landsAndGoes(VeStartFuelRide ride, double[][][] stored, byte[] start, String when) {
        ride.rig.ecu.trims = VeApplySequenceTest.FakeEcu.copy(stored);
        ride.hold(NEVER, 1);
        assertEquals(stored[REAR][NEVER[0]][NEVER[1]], ride.rig.ecu.trims[REAR][NEVER[0]][NEVER[1]], 1e-9, when);
        ride.hold(NEVER, 3);
        assertArrayEquals(start, ve(ride), when);
        assertTrue(VeTrimMove.nearZero(ride.rig.ecu.trims), when + ": " + ride.rig.pane.applyState.getText());
        ride.assertFuelOfStart(when);
        ride.keyCycle();
        ride.hold(NEVER, 4);
        assertArrayEquals(start, ve(ride), when + ", key cycle");
        ride.assertFuelOfStart(when + ", key cycle");
    }

    /**
     * The ECU restarts with this working tune and shows no trims: the stored ones land once the engine runs.
     * @return the stored ones
     */
    private static double[][][] restartsBeforeItsTrims(VeStartFuelRide ride, ConfigurationImage working) {
        double[][][] stored = ride.flashTrims;
        ride.flashTrims = trims(0);
        ride.restarts(working.clone());
        ride.flashTrims = stored;
        return stored;
    }

    /** Nothing can have brought the moved trims back. */
    @Test
    void inTheSameRunOfTheEcuRestoreWaitsForNoTrims() throws Exception, IniParsingException {
        for (boolean stopped : new boolean[]{false, true}) {
            each((ride, when) -> {
                String at = when + ", stopped: " + stopped;
                ride.moveTrims();
                byte[] start = ve(ride);
                ride.burn();
                startAndTakeFuelOut(ride);
                if (stopped) {
                    ride.stop();
                }
                ride.rig.ecu.readWorks = false;
                int reads = ride.rig.ecu.reads;
                ride.rig.pane.restore.doClick();
                assertEquals(reads, ride.rig.ecu.reads, at);
                assertArrayEquals(start, ve(ride), at);
                ride.assertFuelOfStart(at);
            });
        }
    }

    /** The ECU restarted under the link of Start, which no live data proves: the trims read since show it. */
    @Test
    void theTrimsLastReadShowThemBack() throws Exception, IniParsingException {
        for (double trim : new double[]{-8, 8}) {
            VeStartFuelRide.on(trims(trim), ride -> {
                ride.hold(NEVER, 2);
                ride.storesTrims = false;
                ride.moveTrims();
                ride.burn();
                startAndRide(ride);
                ride.stop();
                ride.rig.ecu.trims = VeApplySequenceTest.FakeEcu.copy(ride.flashTrims);
                ride.engineStops();
                assertEquals(trim, ride.percent(REAR, NEVER), 0.2);
                ride.restore();
                assertFuelWithTrims(ride, trim + " %");
            });
        }
    }

    /** Tuning sent the restarted ECU the VE of the session, and no read has told of its trims since: they are back. */
    @Test
    void theTrimsWereNotReadSinceTheRestart() throws Exception, IniParsingException {
        for (boolean readOnce : new boolean[]{false, true}) {
            each((ride, when) -> {
                String at = when + ", read once: " + readOnce;
                ride.moveTrims();
                startAndRide(ride);
                ride.rig.ecu.readWorks = readOnce;
                ride.restarts(ride.rig.ecu.working.clone());
                ride.hold(NEVER, 1);
                assertTrue(ride.rig.pane.liveActive(), at);
                ride.rig.ecu.readWorks = false;
                // As after the check of an owed move.
                ride.rig.pane.readTrims();
                assertNull(ride.rig.pane.trimsForUnitTest(), at);
                byte[] before = ve(ride);
                ride.pressRestore();
                assertNothingWritten(ride, before, "The ECU's learned trims could not be read", at);
                ride.rig.ecu.readWorks = true;
                restoresLive(ride, at);
            });
        }
    }

    /** The same after the link dropped with the engine stopped: no trims are back, though the load proves nothing. */
    @Test
    void afterALostLinkRestoreWaitsForNoEngine() throws Exception, IniParsingException {
        eachGaveUp((ride, when) -> {
            ride.moveTrims();
            byte[] start = ve(ride);
            ride.burn();
            startAndTakeFuelOut(ride);
            ride.stop();
            ride.engineStops();
            losesTheLink(ride);
            restoresTheVe(ride, start, when);
            ride.assertFuelOfStart(when);
        });
    }

    /**
     * The link drops in a session without moved trims, and the ECU runs on and learns on: no trims can have come back,
     * also where the load at its power-up failed.
     */
    @Test
    void aLinkLostInASessionIsNoRestart() throws Exception, IniParsingException {
        for (boolean running : new boolean[]{true, false}) {
            for (boolean learns : new boolean[]{true, false}) {
                Case test = (ride, when) -> {
                    String at = when + ", running: " + running + ", learns: " + learns;
                    byte[] start = ve(ride);
                    startAndRide(ride);
                    if (learns) {
                        learnsInFourCells(ride);
                    } else {
                        ride.rig.ecu.readWorks = false;
                    }
                    if (!running) {
                        ride.engineStops();
                    }
                    ride.linkDrops();
                    if (!running) {
                        ride.engineStops();
                    }
                    ride.hold(NEVER, 4);
                    assertTrue(ride.rig.pane.liveActive(), at);
                    int reads = ride.rig.ecu.reads;
                    ride.rig.pane.restore.doClick();
                    assertEquals(reads, ride.rig.ecu.reads, at);
                    assertArrayEquals(start, ve(ride), at + ": " + says(ride));
                };
                each(test);
                eachGaveUp(test);
            }
        }
    }

    /** The ECU restarts while the link is lost, which its uptime tells: it has older trims again than at Start. */
    @Test
    void aRestartWhileTheLinkIsLostIsSeen() throws Exception, IniParsingException {
        eachGaveUp((ride, when) -> {
            learnsInFourCells(ride);
            startAndRide(ride);
            ride.restarts(ride.rig.ecu.working.clone());
            ride.hold(NEVER, 4);
            assertTrue(ride.rig.pane.liveActive(), when);
            byte[] before = ve(ride);
            ride.pressRestore();
            assertNothingWritten(ride, before, OTHER_TRIMS, when);
        });
    }

    /**
     * [tag:ve_trim_load] A key cycle, and the engine has not run since, so the stored trims may still land. The VE of
     * Start goes back at once, and the record's check clears the old trims once they are on it.
     */
    @Test
    void oldTrimsThatLandOnTheVeOfStart() throws Exception, IniParsingException {
        for (boolean burned : new boolean[]{true, false}) {
            for (boolean saves : new boolean[]{true, false}) {
                eachGaveUp((ride, when) -> {
                    String at = when + ", burned before Start: " + burned + ", the ECU saves its trims: " + saves;
                    ride.storesTrims = false;
                    ride.moveTrims();
                    byte[] start = ve(ride);
                    if (burned) {
                        ride.burn();
                    }
                    startAndTakeFuelOut(ride);
                    if (burned) {
                        ride.stop();
                    }
                    double[][][] stored = restartsBeforeItsTrims(ride, ride.flash);
                    ride.storesTrims = saves;
                    restoresTheVe(ride, start, at);
                    assertArrayEquals(start, ride.flash.getRange(18, 80), at + ": burned");
                    landsAndGoes(ride, stored, start, at);
                });
            }
        }
    }

    /** The same in a session that goes on after the restart: the VE of Start was burned before. */
    @Test
    void oldTrimsThatLandOnTheVeOfStartUnderASession() throws Exception, IniParsingException {
        eachGaveUp((ride, when) -> {
            ride.storesTrims = false;
            ride.moveTrims();
            byte[] start = ve(ride);
            ride.burn();
            startAndTakeFuelOut(ride);
            double[][][] stored = restartsBeforeItsTrims(ride, ride.rig.ecu.working);
            assertTrue(ride.rig.pane.liveActive(), when);
            ride.storesTrims = true;
            restoresTheVe(ride, start, when);
            landsAndGoes(ride, stored, start, when);
        });
    }

    /** A restart that the live data proved, of an ECU that had learned on by Start and saved that. */
    @Test
    void aProvenRestartBeforeTheTrimsLand() throws Exception, IniParsingException {
        eachGaveUp((ride, when) -> {
            ride.moveTrims();
            byte[] start = ve(ride);
            ride.burn();
            learnsInFourCells(ride);
            startAndTakeFuelOut(ride);
            ride.stop();
            double[][][] stored = VeApplySequenceTest.FakeEcu.copy(ride.rig.ecu.trims);
            ride.flashTrims = trims(0);
            restartsOnTheLink(ride);
            ride.flashTrims = stored;
            restoresTheVe(ride, start, when);
            ride.rig.ecu.trims = VeApplySequenceTest.FakeEcu.copy(stored);
            ride.hold(NEVER, 4);
            assertArrayEquals(start, ve(ride), when);
            ride.assertFuelOfStart(when);
        });
    }

    /** The same where Start itself made the move, also where the session goes on. */
    @Test
    void oldTrimsThatLandAfterAMoveByStart() throws Exception, IniParsingException {
        for (boolean goesOn : new boolean[]{false, true}) {
            eachGaveUp((ride, when) -> {
                String at = when + ", the session goes on: " + goesOn;
                ConfigurationImage free = ride.rig.ecu.working.clone();
                ride.storesTrims = false;
                ride.moveTrims();
                byte[] start = ve(ride);
                ride.undoTo(free);
                ride.rig.pane.start.doClick();
                ride.engineStops();
                assertTrue(ride.rig.pane.liveActive(), says(ride));
                ride.noteFuel();
                ride.hold(SESSION, 20);
                double[][][] stored = restartsBeforeItsTrims(ride, goesOn ? ride.rig.ecu.working : ride.flash);
                assertEquals(goesOn, ride.rig.pane.liveActive(), at);
                ride.pressRestore();
                assertArrayEquals(start, ve(ride), at + ": " + says(ride));
                if (!goesOn) {
                    ride.storesTrims = true;
                    landsAndGoes(ride, stored, start, at);
                }
            });
        }
    }

    /**
     * The stored trims came back on the VE they belong to, which ended the record. At the next power-up nothing would
     * clear them on the VE of Start, so Restore waits for them.
     */
    @Test
    void withoutARecordRestoreWaitsForTheEngine() throws Exception, IniParsingException {
        eachGaveUp((ride, when) -> {
            ride.moveTrims();
            learnsALittle(ride);
            startAndRide(ride);
            ride.keyCycle();
            ride.hold(NEVER, 3);
            assertNull(ride.rig.pane.storedDebt, when);
            double[][][] stored = restartsBeforeItsTrims(ride, ride.flash);
            byte[] before = ve(ride);
            ride.pressRestore();
            assertNothingWritten(ride, before, VeAutotunePane.RUN_FIRST, when);
            ride.rig.ecu.trims = VeApplySequenceTest.FakeEcu.copy(stored);
            ride.hold(NEVER, 4);
            restores(ride, when);
        });
    }
}
