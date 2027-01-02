package com.rusefi.ui.widgets.tune;

import com.opensr5.ConfigurationImage;
import com.rusefi.ini.reader.IniParsingException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.trims;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [tag:ve_trim_clear_save_owed] A trim clear that ends before the ECU's save. The clear at the lean cell also sets the
 * trims of its neighbours to 0, and one of them had a minus trim that was right: its VE is rich by itself. Live tuning
 * takes that fuel out of the VE, Stop burns it, and the next key cycle loads the trims the ECU's flash holds: with the
 * old trim that neighbour runs 14 % lean. So the save stays owed however the clear ended, and goes before the burn.
 */
class VeTrimClearUnsavedTest {
    private static final int REAR = VeTrimRide.REAR;
    private static final int FRONT = VeTrimRide.FRONT;
    /** 4000 rpm, 90 kPa: its VE is right, so its trim makes it lean. */
    private static final int ROW = 3;
    private static final int COL = 3;
    /** 5000 rpm, 90 kPa: its VE is rich by the trim, so with the trim its fuel is right. */
    private static final int NEXT = 4;
    private static final double TRIM = -0.125;
    /** Seconds per piece on the ECU's link: a read takes four. */
    private static final double PIECE = 0.05;
    private static final double FRAME = VeAutotunePane.TEST_FRAME_SECONDS;

    private static final String NOT_YET = "The cleared ECU trims are not saved yet: leave the ignition on.";
    private static final String NOT_SAVED = "The ECU has not confirmed that it saved the cleared trims. Leave the ignition "
        + "on: the tab asks again by itself.";
    private static final String NOT_SAVED_BURNED = NOT_SAVED + " If you must switch off, stay off high load afterwards: "
        + "the old trims may be back, and the engine can run up to 14 % lean with them.";
    private static final String CAME_BACK = "The ECU restarted before it saved the cleared trims: the old ones are back, "
        + "and the engine can run up to 14 % lean with them. Stay off high load";
    private static final String CLEARED_AT_START = CAME_BACK + " and press Start: live tuning clears them again where a "
        + "cylinder reads lean.";
    private static final String SETTING_OFF = CAME_BACK + ", switch on \"Clear old ECU trims that starve a lean "
        + "cylinder\" and press Start.";
    private static final String CLEARED_LIVE = CAME_BACK + ": live tuning clears them again where a cylinder reads lean.";
    private static final String SETTING_OFF_LIVE = CAME_BACK + " and switch on \"Clear old ECU trims that starve a lean "
        + "cylinder\".";

    /** What ends the clear before its save. */
    private interface Ending {
        void happens(VeTrimRide ride) throws Exception;
    }

    private static void on(Ending body, VeTrimRide.With... with) throws Exception, IniParsingException {
        List<VeTrimRide.With> all = new ArrayList<>(Arrays.asList(with));
        all.add(VeTrimRide.With.RESCUE);
        VeTrimRide.on(0, 2, ride -> {
            double[][] rear = trims(0);
            for (int row = 1; row < VeTrimRide.ROWS; row++) {
                Arrays.fill(rear[row], 2, VeTrimRide.COLS, TRIM);
            }
            ride.rig.ecu.trims = new double[][][]{rear, trims(0)};
            ride.needs[REAR][ROW][NEXT] = 1 + TRIM;
            ride.keepsFlash();
            ride.rig.ecu.keepArmedTaken = () -> { };
            assertEquals(1, ride.lambda(REAR, ROW, NEXT), 1e-9, "right with its trim");
            start(ride);
            body.happens(ride);
        }, all.toArray(new VeTrimRide.With[0]));
    }

    /** Start, whose own read of the trims answers at once; from then on every request takes its time on the link. */
    private static void start(VeTrimRide ride) {
        ride.rig.ecu.link = null;
        ride.start();
        ride.rig.ecu.link = new VeApplySequenceTest.FakeEcu.Link(PIECE, () -> ride.rig.time);
    }

    /** Start pressed now, without the second {@link #start} idles before it. */
    private static void startAtOnce(VeTrimRide ride) {
        ride.rig.ecu.link = null;
        ride.rig.pane.start.doClick();
        assertTrue(ride.rig.pane.liveActive());
    }

    /** The engine at the lean cell until the clear is in this step, with this many cells written. */
    private static void until(VeTrimRide ride, VeTrimClear.Step step, int written) {
        for (int i = 0; i < 200 && !(ride.rig.pane.trimClear.step() == step
                && ride.rig.ecu.trimWrites.size() >= written); i++) {
            ride.hold(ROW, COL, FRAME);
        }
        assertEquals(step, ride.rig.pane.trimClear.step());
    }

    /** Live tuning at the neighbour, which runs rich without its trim. */
    private static void tunesTheNeighbour(VeTrimRide ride) {
        ride.hold(ROW, NEXT, 25);
        assertEquals(VeAutotuneTestModel.REAR_VE * (1 + TRIM), ride.ve(REAR, ROW, NEXT), 0.3, "live tuning took it out");
        assertEquals(1, ride.lambda(REAR, ROW, NEXT), 0.01, "right without its trim");
    }

    /** The same, and Stop, which burns. */
    private static void tunesTheNeighbourAndStops(VeTrimRide ride) {
        tunesTheNeighbour(ride);
        int burns = ride.burns;
        ride.stop();
        ride.hold(ROW, COL, 1);
        assertEquals(burns + 1, ride.burns);
    }

    /** The ECU's flash holds the zeros with the VE that goes with them. */
    private static void assertRightAfterAKeyCycle(VeTrimRide ride, String at) {
        assertEquals("", note(ride), at);
        ride.keyCycle();
        assertEquals(0, ride.rig.ecu.trims[REAR][ROW][NEXT], 0, at);
        assertEquals(1, ride.lambda(REAR, ROW, NEXT), 0.01, at);
        assertEquals("", note(ride), at);
    }

    /** What the tab says of the save; the clear's own line does not count. */
    private static String note(VeTrimRide ride) {
        String text = ride.rig.pane.trimClearState.getText();
        return text.startsWith("Rear: cleared") || text.startsWith("Front: cleared") ? "" : text;
    }

    private static List<String> savesAndBurns(VeTrimRide ride) {
        List<String> order = new ArrayList<>(ride.rig.ecu.log);
        order.removeIf(entry -> !entry.equals("save") && !entry.equals("burn"));
        return order;
    }

    // --- Every way a clear can end before its save ---

    /** Stop between the cell writes and the save; a second Start on the same power-up tunes the neighbour. */
    @Test
    void stopBeforeTheSaveSavesBeforeItBurns() throws Exception, IniParsingException {
        for (VeTrimClear.Step step : new VeTrimClear.Step[]{VeTrimClear.Step.WRITING, VeTrimClear.Step.CHECKING}) {
            on(ride -> {
                String at = "Stop while " + step + ": ";
                until(ride, step, step == VeTrimClear.Step.WRITING ? 5 : 9);
                assertEquals(0, ride.rig.ecu.saves, at);
                ride.stop();
                assertEquals(0, ride.burns, at + "the burn waits for the save");
                ride.hold(ROW, COL, 1);
                assertEquals(Arrays.asList("save", "burn"), savesAndBurns(ride), at);
                start(ride);
                tunesTheNeighbourAndStops(ride);
                assertRightAfterAKeyCycle(ride, at);
            });
        }
    }

    /**
     * The same with closed loop correcting all the time: the clear that goes by the short-term trim ends the same way.
     */
    @Test
    void withClosedLoopOnStopBeforeTheSaveSavesBeforeItBurns() throws Exception, IniParsingException {
        on(ride -> {
            ride.correctionLimit = 0.25;
            until(ride, VeTrimClear.Step.CHECKING, 9);
            assertFalse(ride.rig.pane.trimClear.records().get(0).loopOff());
            ride.stop();
            ride.hold(ROW, COL, 1);
            assertEquals(Arrays.asList("save", "burn"), savesAndBurns(ride));
            start(ride);
            tunesTheNeighbourAndStops(ride);
            assertRightAfterAKeyCycle(ride, "closed loop on, Stop while CHECKING: ");
        }, VeTrimRide.With.CLOSED_LOOP);
    }

    /** The read-back fails: the clear ends there, the save goes out all the same, and the session goes on. */
    @Test
    void aFailedReadBackStillSaves() throws Exception, IniParsingException {
        on(ride -> {
            until(ride, VeTrimClear.Step.WRITING, 1);
            ride.rig.ecu.readWorks = false;
            ride.hold(ROW, COL, 2);
            assertFalse(ride.rig.pane.trimClear.busy());
            assertEquals("the read-back failed", ride.rig.pane.trimClear.records().get(0).ended);
            assertEquals(1, ride.rig.ecu.saves);
            ride.rig.ecu.readWorks = true;
            tunesTheNeighbourAndStops(ride);
            assertRightAfterAKeyCycle(ride, "read-back failed: ");
        });
    }

    /**
     * A VE write that comes due while the cells are written and that the ECU takes 6 s for: the read-back waits for the
     * link for 5 s and then never goes out. The save goes once the write is through, not before.
     */
    @Test
    void aSlowVeWriteBeforeTheReadBackStillSaves() throws Exception, IniParsingException {
        on(ride -> {
            VeAutotunePane pane = ride.rig.pane;
            ride.hold(ROW, COL, 1.2);
            // The front turns lean by its VE, so its write comes due while the rear's trims are cleared.
            ride.needs[FRONT][ROW][COL] = 1.12;
            until(ride, VeTrimClear.Step.WRITING, 1);
            ride.rig.ecu.upload = false;
            ride.hold(ROW, COL, 7);
            VeTrimClear.Record clear = pane.trimClear.records().get(0);
            assertEquals("a VE write needed the link", clear.ended);
            assertFalse(clear.checked);
            assertFalse(pane.trimClear.busy());
            assertEquals(0, ride.rig.ecu.trims[REAR][ROW][NEXT], 0, "the neighbour's trim was among the cells written");
            assertEquals(0, ride.rig.ecu.saves, "never ahead of a VE write");
            assertEquals(NOT_YET, note(ride));
            ride.rig.ecu.upload = true;
            ride.rig.ecu.write();
            ride.hold(ROW, COL, 0.5);
            assertEquals(1, ride.rig.ecu.saves);
            tunesTheNeighbourAndStops(ride);
            assertRightAfterAKeyCycle(ride, "read-back held back: ");
        });
    }

    /** The same VE write a moment later: the read-back is through, and the save waits for 5 s and does not go out. */
    @Test
    void aSlowVeWriteBeforeTheSaveOnlyDelaysIt() throws Exception, IniParsingException {
        on(ride -> {
            VeAutotunePane pane = ride.rig.pane;
            VeApplySequenceTest.FakeEcu ecu = ride.rig.ecu;
            ecu.link = null;
            ecu.afterTrimWrite = () -> ecu.holdReads = true;
            until(ride, VeTrimClear.Step.CHECKING, 9);
            ecu.upload = false;
            ride.needs[FRONT][ROW][COL] = 1.12;
            for (int i = 0; i < 80 && !pane.writer.inFlight(); i++) {
                ride.hold(ROW, COL, FRAME);
            }
            assertTrue(pane.writer.inFlight());
            // The read's last piece was on the link when the write came due: it answers, and does not give way.
            ecu.holdReads = false;
            ecu.heldRead.accept(VeApplySequenceTest.FakeEcu.copy(ecu.trims));
            assertEquals(VeTrimClear.Step.SAVING, pane.trimClear.step());
            ride.hold(ROW, COL, 6);
            VeTrimClear.Record clear = pane.trimClear.records().get(0);
            assertEquals("the save could not go out: VE writes kept the link busy", clear.ended);
            assertEquals(9, clear.cleared);
            String cleared = "Rear: cleared 9 old ECU trims near 4000 rpm, 90 kPa (largest -12 %); the cylinder read "
                + "14 % lean there. This only adds fuel";
            assertEquals(cleared + ". Not saved in the ECU yet: leave the ignition on.", pane.trimClearState.getText());
            assertEquals(0, ecu.saves);
            ecu.upload = true;
            ecu.write();
            ride.hold(ROW, COL, 0.5);
            assertEquals(1, ecu.saves);
            assertEquals(cleared + "; nothing to do. The ECU was asked to save them.", pane.trimClearState.getText());
            tunesTheNeighbourAndStops(ride);
            assertRightAfterAKeyCycle(ride, "save held back: ");
        });
    }

    /** The save is on its way at Stop: it is not sent again, and the burn waits for its answer. */
    @Test
    void stopWaitsForASaveOnItsWay() throws Exception, IniParsingException {
        on(ride -> {
            VeApplySequenceTest.FakeEcu ecu = ride.rig.ecu;
            ecu.holdSaves = true;
            until(ride, VeTrimClear.Step.SAVING, 9);
            ride.stop();
            ride.hold(ROW, COL, 1);
            assertEquals(1, ecu.saves);
            assertEquals(0, ride.burns);
            ecu.releaseSave();
            ride.hold(ROW, COL, FRAME);
            assertEquals(1, ride.burns);
            assertEquals(1, ecu.saves);
            assertTrue(ride.rig.pane.trimClear.records().get(0).saved);
            ecu.holdSaves = false;
            start(ride);
            tunesTheNeighbourAndStops(ride);
            assertRightAfterAKeyCycle(ride, "Stop while SAVING: ");
        });
    }

    /** The engine stops in the middle of the clear, with the ignition on: the save goes out with the engine stopped. */
    @Test
    void anEngineStopStillSaves() throws Exception, IniParsingException {
        on(ride -> {
            until(ride, VeTrimClear.Step.WRITING, 5);
            ride.engineStops();
            assertFalse(ride.rig.pane.trimClear.busy());
            assertEquals(1, ride.rig.ecu.saves);
            ride.engineRuns();
            tunesTheNeighbourAndStops(ride);
            assertRightAfterAKeyCycle(ride, "engine stop: ");
        });
    }

    /** The setting is switched off in the middle of the clear: no cell is written any more, the save goes out. */
    @Test
    void switchedOffItStillSaves() throws Exception, IniParsingException {
        on(ride -> {
            until(ride, VeTrimClear.Step.WRITING, 5);
            ride.rig.pane.settingsSection.rescue.doClick();
            assertFalse(ride.rig.pane.rescueOn());
            int written = ride.rig.ecu.trimWrites.size();
            ride.hold(ROW, COL, 1);
            assertTrue(ride.rig.ecu.trimWrites.size() <= written + 1);
            assertEquals(1, ride.rig.ecu.saves);
            tunesTheNeighbourAndStops(ride);
            assertRightAfterAKeyCycle(ride, "setting off: ");
        });
    }

    /** Tuning goes to Manual write mode in the middle of the clear: the save changes no tune and goes out. */
    @Test
    void inManualWriteModeItStillSaves() throws Exception, IniParsingException {
        on(ride -> {
            until(ride, VeTrimClear.Step.WRITING, 5);
            ride.rig.ecu.manual = true;
            ride.hold(ROW, COL, 1);
            assertFalse(ride.rig.pane.trimClear.busy());
            assertEquals(1, ride.rig.ecu.saves);
            ride.rig.ecu.manual = false;
            tunesTheNeighbourAndStops(ride);
            assertRightAfterAKeyCycle(ride, "Manual write mode: ");
        });
    }

    /** Both cylinders: the first clear is saved, the second ends with Stop, and Stop saves for that one. */
    @Test
    void ofTwoClearsTheSecondIsStillOwedItsSave() throws Exception, IniParsingException {
        on(ride -> {
            VeApplySequenceTest.FakeEcu ecu = ride.rig.ecu;
            for (int row = 1; row < VeTrimRide.ROWS; row++) {
                Arrays.fill(ecu.trims[1][row], 2, VeTrimRide.COLS, TRIM);
            }
            ride.flashTrims = VeApplySequenceTest.FakeEcu.copy(ecu.trims);
            ride.needs[FRONT][ROW][NEXT] = 1 + TRIM;
            for (int i = 0; i < 400 && ecu.saves == 0; i++) {
                ride.hold(ROW, COL, FRAME);
            }
            ride.hold(ROW, COL, 2 * PIECE);
            until(ride, VeTrimClear.Step.WRITING, 14);
            List<VeTrimClear.Record> clears = ride.rig.pane.trimClear.records();
            assertEquals(2, clears.size());
            assertTrue(clears.get(0).table != clears.get(1).table);
            assertTrue(clears.get(0).saved);
            assertNull(clears.get(1).saved);
            assertEquals(1, ecu.saves);
            ride.stop();
            ride.hold(ROW, COL, 1);
            assertTrue(clears.get(1).saved);
            assertEquals(Arrays.asList("save", "save", "burn"), savesAndBurns(ride));
            start(ride);
            ride.hold(ROW, COL, 5);
            ride.hold(ROW, NEXT, 25);
            ride.stop();
            ride.hold(ROW, COL, 1);
            ride.keyCycle();
            for (int table = 0; table < 2; table++) {
                assertEquals(1, ride.lambda(table, ROW, NEXT), 0.01, "table " + table);
                assertEquals(1, ride.lambda(table, ROW, COL), 0.01, "table " + table);
            }
        });
    }

    /** An ECU that keeps its old trims has nothing to save. */
    @Test
    void anEcuThatRefusesTheZerosOwesNothing() throws Exception, IniParsingException {
        on(ride -> {
            ride.rig.ecu.trimWritesHold = false;
            ride.hold(ROW, COL, 5);
            assertTrue(ride.rig.pane.trimClear.records().get(0).refused);
            assertEquals(0, ride.rig.ecu.saves);
            ride.stop();
            assertEquals(1, ride.burns, "and the burn waits for nothing");
        });
    }

    // --- An ECU that does not take the save ---

    /**
     * The ECU never answers the save, or refuses it: Stop burns after 3 s at the latest, the tab says so and asks again,
     * each time later, until the ECU takes it.
     */
    @Test
    void withoutAnAnswerStopBurnsAfterThreeSecondsAndTheSaveStaysOwed() throws Exception, IniParsingException {
        for (boolean refused : new boolean[]{false, true}) {
            on(ride -> {
                VeApplySequenceTest.FakeEcu ecu = ride.rig.ecu;
                ecu.saveAnswers = refused;
                ecu.saveWorks = false;
                until(ride, VeTrimClear.Step.CHECKING, 9);
                ride.hold(ROW, COL, 15);
                tunesTheNeighbour(ride);
                ride.upToDate();
                assertEquals(NOT_SAVED, note(ride));
                int before = ecu.saves;
                ride.stop();
                ride.hold(ROW, COL, 2.8);
                assertEquals(0, ride.burns);
                assertEquals(before + 1, ecu.saves, "asked once more for the burn");
                ride.hold(ROW, COL, 0.4);
                assertEquals(1, ride.burns);
                assertEquals(NOT_SAVED_BURNED, note(ride));
                ride.engineStops();
                before = ecu.saves;
                ride.hold(ROW, COL, 600);
                assertTrue(ecu.saves - before >= 9 && ecu.saves - before <= 14, (ecu.saves - before) + " in 10 min");
                assertEquals(NOT_SAVED_BURNED, note(ride));
                ecu.saveAnswers = true;
                ecu.saveWorks = true;
                ride.hold(ROW, COL, 65);
                assertRightAfterAKeyCycle(ride, "no answer: ");
            });
        }
    }

    /** The save the ECU did not answer stays owed over a second Start, and goes out while that session runs. */
    @Test
    void aSecondStartStillOwesTheSave() throws Exception, IniParsingException {
        on(ride -> {
            ride.rig.ecu.saveAnswers = false;
            until(ride, VeTrimClear.Step.WRITING, 5);
            ride.stop();
            ride.hold(ROW, COL, 5);
            start(ride);
            ride.hold(ROW, COL, 1);
            assertEquals(NOT_SAVED, note(ride));
            ride.rig.ecu.saveAnswers = true;
            tunesTheNeighbour(ride);
            assertEquals("", note(ride));
            assertTrue(ride.rig.pane.liveActive());
            ride.stop();
            ride.hold(ROW, COL, 1);
            assertRightAfterAKeyCycle(ride, "second Start: ");
        });
    }

    /** With the tab hidden after Stop, the save the ECU did not answer still goes out; then the tab rests. */
    @Test
    void aHiddenTabStillSaves() throws Exception, IniParsingException {
        on(ride -> {
            ride.rig.ecu.saveAnswers = false;
            until(ride, VeTrimClear.Step.WRITING, 5);
            ride.stop();
            ride.hold(ROW, COL, 4);
            ride.rig.pane.showingChanged(false);
            ride.hold(ROW, COL, 10);
            assertTrue(ride.rig.pane.listensForTests());
            ride.rig.ecu.saveAnswers = true;
            ride.hold(ROW, COL, 30);
            ride.rig.pane.refresh();
            assertEquals(0, ride.flashTrims[REAR][ROW][NEXT], 0);
            assertFalse(ride.rig.pane.listensForTests());
        });
    }

    // --- Another power-up, another connection ---

    /** The link is lost in the middle of the clear and comes back without a restart: a read shows the zeros. */
    @Test
    void afterALostLinkTheSaveGoesOutOnTheNextOne() throws Exception, IniParsingException {
        on(ride -> {
            until(ride, VeTrimClear.Step.WRITING, 5);
            ride.linkLost();
            ride.hold(ROW, COL, 3);
            assertEquals(0, ride.rig.ecu.saves);
            assertEquals(NOT_YET, note(ride));
            ride.linkBack();
            int reads = ride.rig.ecu.reads;
            ride.hold(ROW, COL, 1);
            assertEquals(1, ride.rig.ecu.saves);
            assertTrue(ride.rig.ecu.reads > reads);
            assertTrue(ride.rig.ecu.log.lastIndexOf("save") > ride.rig.ecu.log.indexOf("read"));
            assertTrue(ride.rig.pane.liveActive());
            tunesTheNeighbourAndStops(ride);
            assertRightAfterAKeyCycle(ride, "link lost: ");
        });
    }

    /**
     * The ECU restarts between the zeros and the save. While it loads its stored trims a save would wipe them: none goes
     * out. Then the old trims are back, on the VE from before: there is nothing to save and nothing to say. The session
     * goes on, so the lean cylinder has them cleared once more, and that is saved.
     */
    @Test
    void afterARestartNothingIsSavedOverTheStoredTrims() throws Exception, IniParsingException {
        on(ride -> {
            VeApplySequenceTest.FakeEcu ecu = ride.rig.ecu;
            until(ride, VeTrimClear.Step.WRITING, 5);
            double[][][] stored = ride.flashTrims;
            ride.channels.put(VeLtftTrims.LOAD_PENDING, 1.0);
            ecu.load = VeLtftTrims.Load.PENDING;
            // Until the load is through, the ECU's RAM has no trims.
            ride.flashTrims = new double[][][]{trims(0), trims(0)};
            ride.keyCycle();
            ride.hold(ROW, COL, 5);
            assertEquals(0, ecu.saves, "the ECU still loads its trims");
            ecu.trims = VeApplySequenceTest.FakeEcu.copy(stored);
            ride.channels.put(VeLtftTrims.LOAD_PENDING, 0.0);
            ecu.load = VeLtftTrims.Load.LOADED;
            ride.hold(ROW, COL, 0.5);
            assertEquals(0, ecu.saves, "nothing to save");
            assertEquals("", note(ride));
            assertEquals(1, ride.lambda(REAR, ROW, NEXT), 0.01);
            assertTrue(ride.rig.pane.detailsText().contains("; not saved before the ECU restarted ("));
            assertTrue(ride.rig.pane.liveActive());
            int cleared = ecu.trimWrites.size();
            ride.hold(ROW, COL, 5);
            assertTrue(ecu.trimWrites.size() > cleared);
            assertEquals(1, ecu.saves);
            assertEquals("save", ecu.log.get(ecu.log.size() - 1));
            assertEquals(1, ride.lambda(REAR, ROW, COL), 0.01, "no longer lean");
        });
    }

    /** The same after a burn that had to go without the save: the tab says what the engine runs on now. */
    @Test
    void trimsThatComeBackOnABurnedVeAreSaid() throws Exception, IniParsingException {
        on(ride -> {
            comeBackOnABurnedVe(ride);
            int saves = ride.rig.ecu.saves;
            ride.hold(ROW, COL, 5);
            assertEquals(saves, ride.rig.ecu.saves);
            assertEquals(1 / (1 + TRIM), ride.lambda(REAR, ROW, NEXT), 0.01, "lean: the save never came");
            assertEquals(CLEARED_AT_START, note(ride));
            start(ride);
            assertEquals("", note(ride));
            ride.hold(ROW, NEXT, 10);
            assertEquals(1, ride.lambda(REAR, ROW, NEXT), 0.02, "as said");
        });
    }

    /** The save never came, the VE was burned without it, and a key cycle brought the old trims back. */
    private static void comeBackOnABurnedVe(VeTrimRide ride) {
        ride.rig.ecu.saveAnswers = false;
        until(ride, VeTrimClear.Step.CHECKING, 9);
        ride.hold(ROW, COL, 2);
        tunesTheNeighbour(ride);
        ride.stop();
        ride.hold(ROW, COL, 4);
        assertEquals(1, ride.burns);
        ride.keyCycle();
        ride.rig.ecu.saveAnswers = true;
    }

    /** Another ECU with the same firmware on the link, with another VE and no trims, its engine stopped. */
    private static void anotherEcu(VeTrimRide ride) {
        ConfigurationImage tune = VeAutotuneTestModel.suspendSettings(VeAutotuneTestModel.ltftCorrecting(
            VeAutotuneTestModel.image(true)), true, true, false, 0, false);
        tune.getByteBuffer(18, 2).putShort((short) 470);
        onTheLink(ride, "b", tune, new double[][][]{trims(0), trims(0)});
    }

    private static void onTheLink(VeTrimRide ride, String id, ConfigurationImage tune, double[][][] trims) {
        VeApplySequenceTest.FakeEcu ecu = ride.rig.ecu;
        ride.linkLost();
        ecu.id = id;
        ecu.ram = tune.clone();
        ecu.working = tune.clone();
        ecu.trims = VeApplySequenceTest.FakeEcu.copy(trims);
        ecu.connection = new Object();
        ride.rig.link();
        ride.rig.context.fireConfigImageChanged(ecu.working);
        ride.rig.pane.refresh();
        ride.engineStops();
    }

    /**
     * [tag:ve_trim_debt_ecu] The link is lost in the middle of the clear, and another bike with the same firmware is on
     * the next one: it has no trims either, which says nothing about the first one's.
     */
    @Test
    void theOwedSaveIsNotSentToAnotherEcu() throws Exception, IniParsingException {
        on(ride -> {
            until(ride, VeTrimClear.Step.WRITING, 5);
            ConfigurationImage tune = ride.rig.ecu.ram.clone();
            double[][][] cleared = VeApplySequenceTest.FakeEcu.copy(ride.rig.ecu.trims);
            anotherEcu(ride);
            assertEquals(0, ride.rig.ecu.saves);
            assertEquals("", note(ride));
            onTheLink(ride, "a", tune, cleared);
            assertEquals(1, ride.rig.ecu.saves, "back with its zeros");
        }, VeTrimRide.With.NAMED);
    }

    /** [tag:ve_trim_debt_ecu] The first bike's flash still holds the VE its old trims are right on. */
    @Test
    void aBurnOnAnotherBikeIsNoneOnTheFirst() throws Exception, IniParsingException {
        on(ride -> {
            until(ride, VeTrimClear.Step.WRITING, 5);
            ConfigurationImage flash = ride.flash;
            anotherEcu(ride);
            ride.rig.pane.burn.doClick();
            assertEquals(1, ride.burns);
            onTheLink(ride, "a", flash, ride.flashTrims);
            ride.hold(ROW, COL, 2);
            assertEquals("", note(ride));
        }, VeTrimRide.With.NAMED);
    }

    /**
     * [tag:ve_trim_debt_ecu] The link is lost while Stop's burn waits for the save, and the ECU tells who it is some
     * time after the next one came: both go out then, the save first.
     */
    @Test
    void aBurnThatWaitsForTheEcusNameStillComesAfterTheSave() throws Exception, IniParsingException {
        on(ride -> {
            ride.rig.ecu.saveAnswers = false;
            until(ride, VeTrimClear.Step.CHECKING, 9);
            ride.hold(ROW, COL, 2);
            tunesTheNeighbour(ride);
            ride.stop();
            assertEquals(0, ride.burns);
            ConfigurationImage tune = ride.rig.ecu.ram.clone();
            double[][][] cleared = VeApplySequenceTest.FakeEcu.copy(ride.rig.ecu.trims);
            ride.rig.ecu.saveAnswers = true;
            ride.rig.ecu.log.clear();
            onTheLink(ride, null, tune, cleared);
            assertEquals(new ArrayList<>(), savesAndBurns(ride));
            ride.rig.ecu.id = "a";
            ride.hold(ROW, COL, 1);
            assertEquals(Arrays.asList("save", "burn"), savesAndBurns(ride));
        }, VeTrimRide.With.NAMED);
    }

    /** [tag:ve_trim_debt_ecu] The trims read from another bike do not end what the tab says about the first one's. */
    @Test
    void theNoteOfTrimsThatCameBackStaysWithItsEcu() throws Exception, IniParsingException {
        on(ride -> {
            comeBackOnABurnedVe(ride);
            ride.hold(ROW, COL, 2);
            assertEquals(CLEARED_AT_START, note(ride));
            ConfigurationImage tune = ride.rig.ecu.ram.clone();
            double[][][] old = VeApplySequenceTest.FakeEcu.copy(ride.rig.ecu.trims);
            anotherEcu(ride);
            assertEquals("", note(ride));
            onTheLink(ride, "a", tune, old);
            assertEquals(1 / (1 + TRIM), ride.lambda(REAR, ROW, NEXT), 0.01, "still lean");
            assertEquals(CLEARED_AT_START, note(ride));
        }, VeTrimRide.With.NAMED);
    }

    /**
     * Restore starting VE and its burn put the neighbour right again with its old trim; the cell that needs no trim
     * stays as lean as the note says. Restored while the save was still owed, before the key cycle, it is the same.
     */
    @Test
    void afterRestoringTheStartTheNoteIsStillTrue() throws Exception, IniParsingException {
        for (boolean before : new boolean[]{false, true}) {
            on(ride -> {
                ride.rig.ecu.saveAnswers = false;
                until(ride, VeTrimClear.Step.CHECKING, 9);
                ride.hold(ROW, COL, 2);
                tunesTheNeighbour(ride);
                ride.stop();
                ride.hold(ROW, COL, 4);
                assertEquals(1, ride.burns);
                if (!before) {
                    ride.keyCycle();
                    ride.hold(ROW, COL, 2);
                    assertEquals(CLEARED_AT_START, note(ride));
                }
                ride.rig.pane.restore.doClick();
                ride.hold(ROW, COL, 5);
                assertEquals(2, ride.burns);
                if (before) {
                    ride.keyCycle();
                    ride.hold(ROW, COL, 2);
                }
                String at = "restored " + (before ? "before" : "after") + " the key cycle";
                assertEquals(1, ride.lambda(REAR, ROW, NEXT), 0.01, at);
                assertEquals(1 / (1 + TRIM), ride.lambda(REAR, ROW, COL), 0.01, at);
                assertEquals(CLEARED_AT_START, note(ride), at);
            });
        }
    }

    /**
     * With the setting off a Start clears nothing: the note says to switch it on, and stays until that was done. While
     * the session runs it does not say to press Start: the button reads Stop.
     */
    @Test
    void withTheSettingOffTheNoteSaysToSwitchItOn() throws Exception, IniParsingException {
        on(ride -> {
            comeBackOnABurnedVe(ride);
            ride.rig.pane.settingsSection.rescue.setSelected(false);
            ride.hold(ROW, COL, 2);
            assertEquals(SETTING_OFF, note(ride));
            start(ride);
            ride.hold(ROW, NEXT, 10);
            assertEquals(1 / (1 + TRIM), ride.lambda(REAR, ROW, NEXT), 0.02, "this Start cleared nothing");
            assertEquals(SETTING_OFF_LIVE, note(ride));
            ride.rig.pane.settingsSection.rescue.setSelected(true);
            ride.hold(ROW, NEXT, FRAME);
            assertEquals(CLEARED_LIVE, note(ride));
            ride.rig.pane.settingsSection.rescue.setSelected(false);
            ride.stop();
            ride.hold(ROW, COL, 2);
            assertEquals(SETTING_OFF, note(ride));
            ride.rig.pane.settingsSection.rescue.setSelected(true);
            ride.hold(ROW, COL, 1);
            assertEquals(CLEARED_AT_START, note(ride));
            start(ride);
            assertEquals("", note(ride));
            ride.hold(ROW, NEXT, 10);
            assertEquals(1, ride.lambda(REAR, ROW, NEXT), 0.02, "as said");
        });
    }

    /** The same, and the tuner clears the trims elsewhere: once they are read again the note goes. */
    @Test
    void theNoteGoesOnceTheTrimsAreGone() throws Exception, IniParsingException {
        on(ride -> {
            ride.rig.ecu.saveAnswers = false;
            until(ride, VeTrimClear.Step.CHECKING, 9);
            ride.hold(ROW, COL, 2);
            tunesTheNeighbour(ride);
            ride.stop();
            ride.hold(ROW, COL, 4);
            ride.keyCycle();
            ride.hold(ROW, COL, 2);
            assertTrue(note(ride).startsWith("The ECU restarted before it saved the cleared trims"), note(ride));
            ride.engineStops();
            assertTrue(note(ride).startsWith("The ECU restarted before it saved the cleared trims"), note(ride));
            ride.rig.ecu.trims = new double[][][]{trims(0), trims(0)};
            ride.engineRuns();
            ride.engineStops();
            assertEquals("", note(ride));
        });
    }

    /**
     * The read that a reconnect makes the save wait for stops between its pieces once live tuning has a write to send:
     * on a slow link no VE write waits longer than three pieces, whenever in that read it falls due. The cylinder gets
     * lean by its VE when the link is lost, so the write is due soon after the ECU is back.
     */
    @Test
    void theReadAfterAReconnectGivesWayToAVeWrite() throws Exception, IniParsingException {
        double slow = 0.25;
        for (int lost = 12; lost <= 22; lost++) {
            double seconds = lost * FRAME;
            on(ride -> {
                until(ride, VeTrimClear.Step.WRITING, 5);
                ride.linkLost();
                ride.needs[REAR][ROW][COL] = 1.12;
                ride.hold(ROW, COL, seconds);
                VeApplySequenceTest.FakeEcu.Link link = new VeApplySequenceTest.FakeEcu.Link(slow, () -> ride.rig.time);
                ride.rig.ecu.link = link;
                ride.linkBack();
                ride.hold(ROW, COL, 12);
                assertFalse(link.uploads.isEmpty());
                for (double[] upload : link.uploads) {
                    assertTrue(upload[1] - upload[0] <= 3 * slow + 1e-6, "link lost for " + seconds + " s: a VE write waited "
                        + (upload[1] - upload[0]) + " s");
                }
            });
        }
    }

    // --- The burn ---

    /** Stop with a VE write on its way as well: that lands first, then the save, then the burn. */
    @Test
    void aVeWriteOnItsWayAtStopStillGoesFirst() throws Exception, IniParsingException {
        on(ride -> {
            VeApplySequenceTest.FakeEcu ecu = ride.rig.ecu;
            ride.hold(ROW, COL, 1.2);
            ride.needs[FRONT][ROW][COL] = 1.12;
            until(ride, VeTrimClear.Step.WRITING, 1);
            ecu.upload = false;
            for (int i = 0; i < 80 && !ride.rig.pane.writer.inFlight(); i++) {
                ride.hold(ROW, COL, FRAME);
            }
            assertTrue(ride.rig.pane.writer.inFlight());
            assertEquals(0, ecu.saves);
            ride.stop();
            ride.hold(ROW, COL, 1);
            assertEquals(new ArrayList<String>(), savesAndBurns(ride), "both wait for the write");
            ecu.upload = true;
            ecu.write();
            ride.hold(ROW, COL, 1);
            assertEquals(Arrays.asList("save", "burn"), savesAndBurns(ride));
            assertTrue(ride.ve(FRONT, ROW, COL) > VeAutotuneTestModel.FRONT_VE);
            assertTrue(ride.flash.getContent().length > 0 && Arrays.equals(ride.flash.getContent(),
                ecu.ram.getContent()), "the burn has the write");
        });
    }

    /** The link is gone for good, or the console closed, right after the burn: the save was answered before it. */
    @Test
    void aLinkLostRightAfterTheBurnIsHarmless() throws Exception, IniParsingException {
        on(ride -> {
            VeApplySequenceTest.FakeEcu ecu = ride.rig.ecu;
            ride.hold(ROW, COL, 4);
            tunesTheNeighbour(ride);
            // A last clear at another cell, which Stop ends.
            ecu.trims[REAR][1][1] = TRIM;
            ride.flashTrims[REAR][1][1] = TRIM;
            int written = ecu.trimWrites.size();
            for (int i = 0; i < 200 && ecu.trimWrites.size() == written; i++) {
                ride.hold(1, 1, FRAME);
            }
            int burns = ride.burns;
            ride.rig.pane.start.doClick();
            for (int i = 0; i < 100 && ride.burns == burns; i++) {
                ride.hold(1, 1, FRAME);
            }
            assertEquals(burns + 1, ride.burns);
            assertEquals(0, ride.flashTrims[REAR][1][1], 0, "saved before the burn");
            assertRightAfterAKeyCycle(ride, "link lost after the burn: ");
        });
    }

    /** "Burn to ECU" on the tab waits for the save as well, live too. */
    @Test
    void theBurnButtonWaitsForTheSave() throws Exception, IniParsingException {
        on(ride -> {
            VeApplySequenceTest.FakeEcu ecu = ride.rig.ecu;
            ecu.holdSaves = true;
            until(ride, VeTrimClear.Step.SAVING, 9);
            ride.rig.pane.burn.doClick();
            ride.hold(ROW, COL, 1);
            assertEquals(0, ride.burns);
            ecu.releaseSave();
            ride.hold(ROW, COL, FRAME);
            assertEquals(Arrays.asList("save", "burn"), savesAndBurns(ride));
            assertTrue(ride.rig.pane.liveActive());
            // Without an answer it goes after 3 s here too.
            ecu.holdSaves = false;
            ecu.saveAnswers = false;
            ecu.trims[REAR][ROW][COL] = TRIM;
            ride.hold(ROW, COL, 12);
            assertEquals(18, ecu.trimWrites.size() + 8, "one cell to clear");
            ride.rig.pane.burn.doClick();
            ride.hold(ROW, COL, 2.8);
            assertEquals(1, ride.burns);
            ride.hold(ROW, COL, 0.4);
            assertEquals(2, ride.burns);
        });
    }

    /**
     * Start pressed while the burn of Stop waits for the save: that burn still goes, once, when the save is answered or
     * 3 s after that Stop, with what live tuning wrote meanwhile, and the new session runs on.
     */
    @Test
    void aStartWhileTheBurnWaitsKeepsTheBurn() throws Exception, IniParsingException {
        for (boolean answered : new boolean[]{false, true}) {
            on(ride -> {
                String at = answered ? "answered: " : "silent: ";
                VeApplySequenceTest.FakeEcu ecu = ride.rig.ecu;
                ecu.saveAnswers = answered;
                ecu.holdSaves = answered;
                until(ride, VeTrimClear.Step.WRITING, 1);
                ride.needs[FRONT][ROW][COL] = 1.2;
                until(ride, VeTrimClear.Step.CHECKING, 9);
                ride.stop();
                ride.hold(ROW, COL, 0.3);
                int edits = ecu.edits;
                startAtOnce(ride);
                ride.hold(ROW, COL, 2.5);
                assertEquals(0, ride.burns, at);
                assertTrue(ecu.edits > edits, at + "live tuning wrote the front's VE");
                if (answered) {
                    ecu.releaseSave();
                    ecu.holdSaves = false;
                }
                ride.hold(ROW, COL, answered ? 0.15 : 0.5);
                assertEquals(1, ride.burns, at);
                assertTrue(ride.rig.pane.liveActive(), at);
                ride.hold(ROW, COL, 10);
                assertEquals(1, ride.burns, at);
                assertTrue(ride.rig.pane.liveActive(), at);
                ecu.saveAnswers = true;
                ride.hold(ROW, COL, 12);
                tunesTheNeighbourAndStops(ride);
                assertRightAfterAKeyCycle(ride, at);
            });
        }
    }

    /**
     * The same, and the new session clears another trim before the burn went: the burn waits for that save too, but not
     * past the 3 s after Stop.
     */
    @Test
    void aClearOfTheNewSessionDoesNotHoldTheBurnLonger() throws Exception, IniParsingException {
        on(ride -> {
            VeApplySequenceTest.FakeEcu ecu = ride.rig.ecu;
            ecu.holdSaves = true;
            until(ride, VeTrimClear.Step.CHECKING, 9);
            ride.stop();
            double stopped = ride.rig.time;
            ecu.trims[REAR][ROW][COL] = TRIM;
            startAtOnce(ride);
            int written = ecu.trimWrites.size();
            for (int i = 0; i < 25 && ecu.trimWrites.size() == written; i++) {
                ride.hold(ROW, COL, FRAME);
            }
            assertEquals(written + 1, ecu.trimWrites.size(), "a second clear");
            assertTrue(ride.rig.time - stopped < 2.9, "within the 3 s: " + (ride.rig.time - stopped));
            assertEquals(0, ride.burns);
            // The answer to the first save, which the new zero came after.
            ecu.releaseSave();
            ecu.holdSaves = true;
            while (ride.rig.time - stopped < 2.85) {
                ride.hold(ROW, COL, FRAME);
                assertEquals(0, ride.burns, "at " + (ride.rig.time - stopped));
            }
            ride.hold(ROW, COL, 0.4);
            assertEquals(1, ride.burns);
            ecu.holdSaves = false;
            while (!ecu.heldSaves.isEmpty()) {
                ecu.releaseSave();
            }
            ride.hold(ROW, COL, 10);
            assertEquals(1, ride.burns);
            tunesTheNeighbourAndStops(ride);
            assertRightAfterAKeyCycle(ride, "a clear of the new session: ");
        });
    }

    /**
     * A second Stop within the wait of the first: its burn waits its own 3 s, for the save of the trims the short
     * session cleared too, and it is the only one.
     */
    @Test
    void aSecondStopWaitsItsOwnTime() throws Exception, IniParsingException {
        for (boolean answered : new boolean[]{false, true}) {
            on(ride -> {
                String at = answered ? "answered: " : "silent: ";
                VeApplySequenceTest.FakeEcu ecu = ride.rig.ecu;
                ecu.holdSaves = true;
                until(ride, VeTrimClear.Step.CHECKING, 9);
                ride.stop();
                double stopped = ride.rig.time;
                ecu.trims[REAR][ROW][COL] = TRIM;
                startAtOnce(ride);
                int written = ecu.trimWrites.size();
                for (int i = 0; i < 25 && ecu.trimWrites.size() == written; i++) {
                    ride.hold(ROW, COL, FRAME);
                }
                assertEquals(written + 1, ecu.trimWrites.size(), at + "a second clear");
                ride.stop();
                double second = ride.rig.time;
                assertTrue(second - stopped > 1 && second - stopped < 2.9, at + (second - stopped));
                if (answered) {
                    ecu.releaseSave();
                    for (int i = 0; i < 25 && ecu.heldSaves.isEmpty(); i++) {
                        ride.hold(ROW, COL, FRAME);
                    }
                    assertEquals(0, ride.burns, at + "the last zero is not saved yet");
                    ecu.releaseSave();
                    ride.hold(ROW, COL, 2 * FRAME);
                    assertEquals(1, ride.burns, at);
                    assertEquals(0, ride.flashTrims[REAR][ROW][COL], 0, at);
                } else {
                    ride.hold(ROW, COL, 2.8);
                    assertEquals(0, ride.burns, at);
                    ride.hold(ROW, COL, 0.4);
                    assertEquals(1, ride.burns, at);
                }
                ride.hold(ROW, COL, 10);
                assertEquals(1, ride.burns, at);
            });
        }
    }

    /**
     * The link goes while the burn of Stop waits for the save. No burn goes into the dead link, which would refuse it:
     * the same ECU gets its one burn once it is back, after the save or 3 s later. One that was switched off and on
     * meanwhile runs its burned VE again, and gets none.
     */
    @Test
    void aBurnThatWaitsOutlivesTheLink() throws Exception, IniParsingException {
        for (String back : new String[]{"answers", "silent", "key cycle"}) {
            on(ride -> {
                List<String> refused = burnsOnlyOverALink(ride);
                VeApplySequenceTest.FakeEcu ecu = ride.rig.ecu;
                ecu.saveAnswers = false;
                until(ride, VeTrimClear.Step.CHECKING, 9);
                ride.hold(ROW, COL, 2);
                tunesTheNeighbour(ride);
                ride.stop();
                ride.hold(ROW, COL, 1);
                ride.linkLost();
                ride.hold(ROW, COL, 10);
                assertEquals(0, ride.burns, back);
                ecu.saveAnswers = !back.equals("silent");
                if (back.equals("key cycle")) {
                    ride.keyCycle();
                } else {
                    ride.linkBack();
                }
                if (back.equals("silent")) {
                    ride.hold(ROW, COL, 2.8);
                    assertEquals(0, ride.burns, back + ": its full time on the new link");
                    ride.hold(ROW, COL, 0.5);
                    assertEquals(1, ride.burns, back);
                }
                ride.hold(ROW, COL, 10);
                assertEquals(back.equals("key cycle") ? 0 : 1, ride.burns, back);
                assertEquals(new ArrayList<String>(), refused, back);
                if (back.equals("answers")) {
                    assertEquals("save", savesAndBurns(ride).get(savesAndBurns(ride).size() - 2), "the save goes first");
                    assertRightAfterAKeyCycle(ride, "link lost while the burn waits: ");
                }
            });
        }
    }

    /** [tag:ve_trim_debt_ecu] The same wait, and another bike with a copy of the tune comes on the next link. */
    @Test
    void aBurnThatWaitsIsNotSentToAnotherEcu() throws Exception, IniParsingException {
        for (String next : new String[]{"a", "b"}) {
            on(ride -> {
                VeApplySequenceTest.FakeEcu ecu = ride.rig.ecu;
                ecu.saveAnswers = false;
                until(ride, VeTrimClear.Step.CHECKING, 9);
                ride.hold(ROW, COL, 2);
                tunesTheNeighbour(ride);
                ride.stop();
                ride.hold(ROW, COL, 1);
                int saves = ecu.saves;
                onTheLink(ride, next, ecu.ram.clone(), VeApplySequenceTest.FakeEcu.copy(ecu.trims));
                ride.hold(ROW, COL, 10);
                assertEquals(next.equals("a") ? 1 : 0, ride.burns, next);
                assertEquals(next.equals("a"), ecu.saves > saves, next);
            }, VeTrimRide.With.NAMED);
        }
    }

    /** As Tuning does, the ECU's burner refuses without a link; what it refused. */
    private static List<String> burnsOnlyOverALink(VeTrimRide ride) {
        List<String> refused = new ArrayList<>();
        java.util.function.Consumer<com.opensr5.ConfigurationImage> burner = ride.rig.ecu.burner;
        ride.rig.ecu.burner = burned -> {
            if (ride.rig.ecu.connection == null) {
                refused.add("burn at " + ride.rig.time);
            } else {
                burner.accept(burned);
            }
        };
        return refused;
    }

    /**
     * [tag:ve_burn] The last VE write is lost with the link, so the ECU is back without it: Tuning takes in what the ECU
     * holds, and that is still the VE of the session, which its flash lacks. It gets the burn.
     */
    @Test
    void anEcuWithoutTheLastWriteStillGetsTheBurn() throws Exception, IniParsingException {
        on(ride -> {
            List<String> refused = burnsOnlyOverALink(ride);
            VeApplySequenceTest.FakeEcu ecu = ride.rig.ecu;
            ride.hold(ROW, COL, 4);
            tunesTheNeighbour(ride);
            ride.needs[FRONT][ROW][NEXT] = 1.12;
            ecu.upload = false;
            for (int i = 0; i < 80 && !ride.rig.pane.writer.inFlight(); i++) {
                ride.hold(ROW, NEXT, FRAME);
            }
            assertTrue(ride.rig.pane.writer.inFlight());
            ride.rig.pane.start.doClick();
            ride.hold(ROW, NEXT, 0.5);
            assertEquals(0, ride.burns);
            ride.linkLost();
            ride.hold(ROW, NEXT, 12);
            ecu.upload = true;
            assertFalse(Arrays.equals(ecu.working.getContent(), ecu.ram.getContent()));
            ecu.connection = new Object();
            ecu.working = ecu.ram.clone();
            ride.rig.link();
            ride.rig.context.fireConfigImageChanged(ecu.working);
            ride.rig.pane.refresh();
            ride.hold(ROW, NEXT, 10);
            assertEquals(1, ride.burns);
            assertEquals(new ArrayList<String>(), refused);
            assertRightAfterAKeyCycle(ride, "last write lost: ");
        });
    }

    /** An edit of the VE in the new session drops the burn that still waits, as after a Stop alone. */
    @Test
    void anEditInTheNewSessionDropsTheBurnThatWaits() throws Exception, IniParsingException {
        on(ride -> {
            VeApplySequenceTest.FakeEcu ecu = ride.rig.ecu;
            ecu.saveAnswers = false;
            until(ride, VeTrimClear.Step.CHECKING, 9);
            ride.stop();
            start(ride);
            ride.hold(ROW, COL, 0.5);
            ecu.link = null;
            ecu.edit(image -> image.getByteBuffer(18, 2).putShort((short) 555));
            ride.rig.context.fireConfigImageChanged(ecu.working);
            ride.rig.pane.refresh();
            ride.hold(ROW, COL, 10);
            assertTrue(ride.rig.pane.liveActive());
            assertEquals(0, ride.burns);
        });
    }

    /** Stop and the tab's button, in either order, while the save is owed: one burn has everything. */
    @Test
    void stopAndTheButtonBurnOnce() throws Exception, IniParsingException {
        for (boolean answered : new boolean[]{false, true}) {
            for (int order = 0; order < (answered ? 4 : 3); order++) {
                int n = order;
                on(ride -> {
                    String at = (answered ? "answered, " : "silent, ")
                        + new String[]{"Stop, then Burn", "Burn, then Stop", "Stop, Start, then Burn",
                            "Burn, the answer, Stop at once"}[n];
                    VeApplySequenceTest.FakeEcu ecu = ride.rig.ecu;
                    ecu.saveAnswers = answered;
                    ecu.holdSaves = answered;
                    until(ride, VeTrimClear.Step.CHECKING, 9);
                    if (n == 1 || n == 3) {
                        ride.rig.pane.burn.doClick();
                    } else {
                        ride.stop();
                    }
                    ride.hold(ROW, COL, 0.5);
                    if (n == 3) {
                        ecu.releaseSave();
                        ecu.holdSaves = false;
                        ride.stop();
                        assertEquals(1, ride.burns, at);
                        ride.hold(ROW, COL, 15);
                        assertEquals(1, ride.burns, at);
                        return;
                    }
                    if (n == 1) {
                        ride.stop();
                    } else if (n == 2) {
                        start(ride);
                    }
                    if (n != 1) {
                        assertTrue(ride.rig.pane.burn.isEnabled(), at);
                        ride.rig.pane.burn.doClick();
                    }
                    ride.hold(ROW, COL, 0.5);
                    assertEquals(0, ride.burns, at);
                    if (answered) {
                        ecu.releaseSave();
                        ecu.holdSaves = false;
                    }
                    ride.hold(ROW, COL, 15);
                    assertEquals(1, ride.burns, at);
                });
            }
        }
    }

    /**
     * The button's burn goes while the last write of Stop is still on its way: Stop's own burn follows that write. In
     * Manual write mode nothing waits for a write that is held back, as the burn sends it: one burn there.
     */
    @Test
    void theButtonsBurnLeavesTheOneThatWaitsForAWrite() throws Exception, IniParsingException {
        for (boolean manual : new boolean[]{false, true}) {
            on(ride -> {
                VeApplySequenceTest.FakeEcu ecu = ride.rig.ecu;
                ecu.saveAnswers = false;
                ride.hold(ROW, COL, 1.2);
                ride.needs[FRONT][ROW][COL] = 1.12;
                until(ride, VeTrimClear.Step.WRITING, 1);
                ecu.upload = false;
                for (int i = 0; i < 80 && !ride.rig.pane.writer.inFlight(); i++) {
                    ride.hold(ROW, COL, FRAME);
                }
                ride.stop();
                ecu.manual = manual;
                assertTrue(ride.rig.pane.writer.inFlight());
                ride.rig.pane.burn.doClick();
                ride.hold(ROW, COL, 3.3);
                assertEquals(1, ride.burns, "manual " + manual);
                ecu.upload = true;
                ecu.manual = false;
                ecu.write();
                ride.hold(ROW, COL, 5);
                assertEquals(manual ? 1 : 2, ride.burns, "manual " + manual);
            });
        }
    }

    /** The same in a session started meanwhile, with a live write on its way: the button's burn has the VE of Stop. */
    @Test
    void theButtonsBurnInTheNewSessionIsTheOneOfStopToo() throws Exception, IniParsingException {
        on(ride -> {
            VeApplySequenceTest.FakeEcu ecu = ride.rig.ecu;
            ecu.saveAnswers = false;
            until(ride, VeTrimClear.Step.WRITING, 1);
            ride.needs[FRONT][ROW][COL] = 1.2;
            until(ride, VeTrimClear.Step.CHECKING, 9);
            ride.stop();
            double stopped = ride.rig.time;
            startAtOnce(ride);
            ecu.upload = false;
            for (int i = 0; i < 25 && !ride.rig.pane.writer.inFlight(); i++) {
                ride.hold(ROW, COL, FRAME);
            }
            assertTrue(ride.rig.pane.writer.inFlight());
            assertTrue(ride.rig.time - stopped < 2.9, "within the 3 s: " + (ride.rig.time - stopped));
            ride.rig.pane.burn.doClick();
            assertEquals(0, ride.burns);
            ride.hold(ROW, COL, stopped + 3.3 - ride.rig.time);
            assertEquals(1, ride.burns);
            assertTrue(ride.rig.pane.writer.inFlight());
            ecu.upload = true;
            ecu.write();
            ride.hold(ROW, COL, 5);
            assertEquals(1, ride.burns);
        });
    }

    /** An edit of the VE drops the burn that waits; the next Stop waits its own time. */
    @Test
    void aDroppedBurnTakesNoTimeFromTheNextOne() throws Exception, IniParsingException {
        on(ride -> {
            VeApplySequenceTest.FakeEcu ecu = ride.rig.ecu;
            ecu.saveAnswers = false;
            until(ride, VeTrimClear.Step.CHECKING, 9);
            ride.stop();
            ride.hold(ROW, COL, 1);
            ecu.link = null;
            ecu.edit(image -> image.getByteBuffer(18, 2).putShort((short) 555));
            ride.rig.context.fireConfigImageChanged(ecu.working);
            ride.rig.pane.refresh();
            ride.hold(ROW, COL, 10);
            assertEquals(0, ride.burns, "dropped");
            start(ride);
            ride.hold(ROW, COL, 2);
            ride.stop();
            ride.hold(ROW, COL, 2.8);
            assertEquals(0, ride.burns);
            ride.hold(ROW, COL, 0.4);
            assertEquals(1, ride.burns);
        });
    }

    /** Restore starting VE after Stop burns too: after the save. */
    @Test
    void restoreBurnsAfterTheSave() throws Exception, IniParsingException {
        on(ride -> {
            VeApplySequenceTest.FakeEcu ecu = ride.rig.ecu;
            ecu.saveAnswers = false;
            until(ride, VeTrimClear.Step.CHECKING, 9);
            ride.hold(ROW, COL, 2);
            tunesTheNeighbour(ride);
            ride.stop();
            ride.hold(ROW, COL, 4);
            assertEquals(1, ride.burns);
            ecu.saveAnswers = true;
            ecu.holdSaves = true;
            ecu.log.clear();
            ride.rig.pane.restore.doClick();
            ride.hold(ROW, COL, 1);
            assertEquals(1, ride.burns);
            assertEquals(VeAutotuneTestModel.REAR_VE, ride.ve(REAR, ROW, NEXT), 0.05);
            ecu.releaseSave();
            ride.hold(ROW, COL, FRAME);
            assertEquals(Arrays.asList("save", "burn"), savesAndBurns(ride));
        });
    }

    /**
     * [tag:ve_trim_move] Learned trims were moved into the VE and that VE is not burned yet: saved first, a key cycle
     * would bring the old VE back without its trims. There the burn goes first and the save follows it.
     */
    @Test
    void movedTrimsAreBurnedBeforeTheSave() throws Exception, IniParsingException {
        VeTrimRide.on(8, 2, ride -> {
            VeApplySequenceTest.FakeEcu ecu = ride.rig.ecu;
            ride.keepsFlash();
            ecu.keepArmedTaken = () -> { };
            ride.idle(3);
            ride.engineStops();
            ride.rig.pane.moveTrims.doClick();
            ride.engineStops();
            assertEquals(0, ecu.trims[REAR][ROW][COL], 0, ride.rig.pane.applyState.getText());
            assertEquals(VeAutotuneTestModel.REAR_VE * 1.08, ride.ve(REAR, ROW, COL), 0.1);
            for (int row = 1; row < VeTrimRide.ROWS; row++) {
                Arrays.fill(ecu.trims[REAR][row], 2, VeTrimRide.COLS, TRIM);
            }
            for (double[] row : ride.needs[REAR]) {
                Arrays.fill(row, 1.08);
            }
            ride.engineRuns();
            ride.start();
            ride.hold(ROW, COL, 10);
            assertEquals(9, ecu.trimWrites.size());
            assertEquals(0, ecu.saves, "flash holds the VE without the moved trims");
            assertEquals("the save follows the burn of the trims moved into the VE",
                ride.rig.pane.trimClear.records().get(0).ended);
            ride.stop();
            ride.hold(ROW, COL, 1);
            assertEquals(Arrays.asList("burn", "save"), savesAndBurns(ride), "one save for both");
            ride.keyCycle();
            assertEquals(0, ecu.trims[REAR][ROW][COL], 0);
            assertEquals(1, ride.lambda(REAR, ROW, COL), 0.01);
        }, VeTrimRide.With.RESCUE);
    }

    /**
     * The line of a saved clear stays 30 s, but not over a restart of the ECU: whether it kept the zeros is not known
     * then. Here it said that it takes the save and did not write it, as with USB holding its SD card.
     */
    @Test
    void theLineOfASavedClearEndsWithARestart() throws Exception, IniParsingException {
        on(ride -> {
            ride.storesTrims = false;
            until(ride, VeTrimClear.Step.CHECKING, 9);
            ride.hold(ROW, COL, 1);
            assertTrue(ride.rig.pane.trimClearState.getText().endsWith("nothing to do. The ECU was asked to save them."),
                ride.rig.pane.trimClearState.getText());
            ride.keyCycle();
            assertEquals(TRIM, ride.rig.ecu.trims[REAR][ROW][NEXT], 0);
            assertEquals("", ride.rig.pane.trimClearState.getText());
            assertTrue(ride.rig.pane.detailsText().contains("Now: 9 of 9 back below -0.5 % (largest -12 %): the ECU did not "
                + "keep the clear"));
        });
    }

    /** The console closes in the middle of a clear: one last try, as nothing asks again. The VE is not burned. */
    @Test
    void closingTheTabTriesTheSaveOnce() throws Exception, IniParsingException {
        on(ride -> {
            until(ride, VeTrimClear.Step.WRITING, 5);
            ride.rig.ecu.link = null;
            ride.rig.pane.displayabilityLost(false);
            assertFalse(ride.rig.pane.liveActive());
            assertEquals(1, ride.rig.ecu.saves);
            assertEquals(0, ride.burns);
        });
    }
}
