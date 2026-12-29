package com.rusefi.ui.widgets.tune;

import com.opensr5.ConfigurationImage;
import com.opensr5.ini.IniFileModel;
import com.rusefi.ini.reader.IniParsingException;
import org.junit.jupiter.api.Test;

import javax.swing.SwingUtilities;
import java.util.Locale;
import java.util.Map;

import static com.rusefi.ui.widgets.tune.VeAutotuneLivePaneTest.setRear;
import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.frame;
import static org.junit.jupiter.api.Assertions.*;

/**
 * After Stop the VE of the tune changes to another one and back to exactly the one live tuning wrote last: by hand in
 * Tuning, by Undo, by an Apply that is taken back or by a tune that is loaded. Or the tables are read again after Stop,
 * and Restore starting VE brings back the VE from Start.
 */
class VeTypedBackAfterStopTest {
    private static final boolean METRIC = true;
    private static final int REAR = 0;

    /** A step the tuner takes; the test runs its assertions on the event thread. */
    private interface OnRig {
        void run(VeAutotuneLivePaneTest.Rig rig) throws Exception, IniParsingException;
    }

    /** The engine at cell 1/1, whose VE at the start (50.0) reads this times the target. */
    private static void ride(VeAutotuneLivePaneTest.Rig rig, double lambda, double seconds) {
        Map<String, Double> frame = frame(METRIC, 2000, 50, lambda, lambda);
        for (double t = 0; t < seconds - 1e-9; t += VeAutotunePane.TEST_FRAME_SECONDS) {
            rig.frames(frame, VeAutotunePane.TEST_FRAME_SECONDS);
            rig.pane.refresh();
        }
    }

    /** A session took cell 1/1 from 50.0 to 54.0 and was stopped. */
    private static void afterStop(OnRig test) throws Exception, IniParsingException {
        afterStop(1.08, 54.0, test);
    }

    private static void afterStop(double lambda, double ve, OnRig test) throws Exception, IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.ini();
        SwingUtilities.invokeAndWait(() -> {
            VeAutotuneLivePaneTest.Rig rig = new VeAutotuneLivePaneTest.Rig(ini, VeAutotuneTestModel.image(METRIC), null);
            ride(rig, lambda, 1);
            rig.pane.start.doClick();
            assertTrue(rig.pane.liveActive(), rig.notes.toString());
            ride(rig, lambda, 12);
            rig.pane.start.doClick();
            ride(rig, lambda, 0.5);
            assertFalse(rig.pane.liveActive());
            assertVe(rig, ve, ve, "after Stop");
            try {
                test.run(rig);
            } catch (Exception | IniParsingException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    /** The cell's VE in the ECU, and the one the tab's table, its VE view and its proposals go by. */
    private static void assertVe(VeAutotuneLivePaneTest.Rig rig, double ecu, double tab, String at) {
        assertEquals(ecu, rig.rear(1, 1), 1e-9, at + ": the ECU");
        assertEquals(tab, rig.pane.tunesForUnitTest().get(REAR).ve.values[1][1], 1e-9, at + ": the tab's table");
        assertEquals(String.format(Locale.ROOT, "%.1f", tab),
            rig.pane.tableView.textForUnitTest(REAR, VeTableCells.View.VE, 1, 1), at + ": the VE view");
    }

    private static void type(VeAutotuneLivePaneTest.Rig rig, double ve) {
        rig.ecu.edit(image -> setRear(image, 1, 1, ve));
        rig.pane.refresh();
    }

    /** This whole tune comes back, as with Undo in Tuning or a tune loaded there. */
    private static void bringBack(VeAutotuneLivePaneTest.Rig rig, ConfigurationImage tune) {
        rig.ecu.edit(image -> System.arraycopy(tune.getContent(), 0, image.getContent(), 0, tune.getContent().length));
        rig.pane.refresh();
    }

    /** The tab goes on with the 60.0 typed in between, also in the next session, which then learns nothing there. */
    @Test
    void theTabKeepsTheValueTypedInBetween() throws Exception, IniParsingException {
        for (boolean undo : new boolean[]{false, true}) {
            afterStop(rig -> {
                String at = undo ? "Undo" : "typed";
                ConfigurationImage before = rig.ecu.working.clone();
                type(rig, 60);
                assertVe(rig, 60.0, 60.0, at + ", 60");
                if (undo) {
                    bringBack(rig, before);
                } else {
                    type(rig, 54);
                }
                assertVe(rig, 54.0, 60.0, at + ", back at 54");
                rig.pane.start.doClick();
                assertTrue(rig.pane.liveActive(), rig.notes.toString());
                ride(rig, 1.08, 5);
                assertVe(rig, 54.0, 60.0, at + ", the next session");
                assertEquals(0, rig.pane.tunesForUnitTest().get(REAR).hits(1, 1), at + ": every reading is refused");
            });
        }
    }

    /**
     * With a value close to it in between the readings are taken, on the wrong table: the cell holds 54.0 and needs
     * 54.5, and the next session first takes fuel out of it.
     */
    @Test
    void theNextStartTakesFuelOutOfACellThatNeedsMore() throws Exception, IniParsingException {
        afterStop(rig -> {
            type(rig, 53);
            type(rig, 54);
            assertVe(rig, 54.0, 53.0, "back at 54");
            rig.pane.start.doClick();
            assertTrue(rig.pane.liveActive(), rig.notes.toString());
            double lowest = Double.POSITIVE_INFINITY;
            for (int i = 0; i < 60; i++) {
                ride(rig, 1.09, 0.25);
                lowest = Math.min(lowest, rig.rear(1, 1));
            }
            assertEquals(53.5, lowest, 1e-9, "the lowest VE the session wrote");
        });
    }

    /** An Apply after Stop, taken back with Undo. */
    @Test
    void theTabKeepsWhatAnApplyWroteThatIsTakenBack() throws Exception, IniParsingException {
        afterStop(rig -> {
            ConfigurationImage before = rig.ecu.working.clone();
            double applied = applyMore(rig);
            bringBack(rig, before);
            assertVe(rig, 54.0, applied, "taken back");
        });
    }

    /** A preview at cell 1/1 that asks for more fuel, and its Apply. */
    private static double applyMore(VeAutotuneLivePaneTest.Rig rig) {
        rig.pane.preview.doClick();
        ride(rig, 1.12, 25);
        rig.pane.preview.doClick();
        // The preview's last readings come in while the engine stands.
        for (int i = 0; i < 10; i++) {
            rig.stopped();
            rig.pane.refresh();
        }
        rig.pane.chooser = (parent, initial, planFor) -> initial;
        assertTrue(rig.pane.apply.isEnabled(), rig.pane.applyBlocked());
        rig.pane.apply.doClick();
        rig.pane.refresh();
        double applied = rig.rear(1, 1);
        assertTrue(applied > 55, "applied " + applied);
        assertVe(rig, applied, applied, "applied");
        return applied;
    }

    private static void resetData(VeAutotuneLivePaneTest.Rig rig) {
        rig.pane.resetConfirm = (parent, text) -> true;
        rig.pane.reset.doClick();
        rig.pane.refresh();
    }

    private static void restore(VeAutotuneLivePaneTest.Rig rig, String at) {
        rig.pane.restore.doClick();
        rig.pane.refresh();
        ride(rig, 1.08, 0.5);
        assertEquals(VeLiveWriter.State.RESTORED, rig.pane.writer.state(), at);
    }

    /**
     * Reset data and Apply read the tables again after Stop. Restore starting VE brings the VE from Start back to the
     * ECU, and the tab goes on with the one before it, also in the next session, which then learns nothing there.
     */
    @Test
    void theTabKeepsTheOldVeOnceTheTablesWereReadAgain() throws Exception, IniParsingException {
        for (boolean applied : new boolean[]{false, true}) {
            afterStop(rig -> {
                String at = applied ? "Apply, then Restore" : "Reset data, then Restore";
                double held = 54.0;
                if (applied) {
                    held = applyMore(rig);
                } else {
                    resetData(rig);
                }
                restore(rig, at);
                assertVe(rig, 50.0, held, at);
                rig.pane.start.doClick();
                assertTrue(rig.pane.liveActive(), rig.notes.toString());
                ride(rig, 1.0, 5);
                assertVe(rig, 50.0, held, at + ", the next session");
                assertEquals(0, rig.pane.tunesForUnitTest().get(REAR).hits(1, 1), at + ": every reading is refused");
            });
        }
    }

    /**
     * A session took fuel out, 50.0 to 49.2, and after Reset data Restore starting VE brings the 50.0 back. The cell needs
     * 50.3, and the next session, on the table of the 49.2, first takes fuel out of it.
     */
    @Test
    void theNextStartAfterResetDataAndRestoreTakesFuelOut() throws Exception, IniParsingException {
        afterStop(0.984, 49.2, rig -> {
            resetData(rig);
            restore(rig, "restored");
            assertVe(rig, 50.0, 49.2, "restored");
            rig.pane.start.doClick();
            assertTrue(rig.pane.liveActive(), rig.notes.toString());
            double lowest = Double.POSITIVE_INFINITY;
            for (int i = 0; i < 60; i++) {
                ride(rig, 1.006, 0.25);
                lowest = Math.min(lowest, rig.rear(1, 1));
            }
            assertEquals(49.5, lowest, 1e-9, "the lowest VE the session wrote");
        });
    }

    /** A tune with another VE and another setting is loaded, and the 54.0 is typed in. */
    @Test
    void theTabKeepsTheVeOfALoadedTune() throws Exception, IniParsingException {
        afterStop(rig -> {
            rig.ecu.edit(image -> {
                setRear(image, 1, 1, 60);
                VeAutotuneLivePaneTest.otherTargetLoad(image);
            });
            rig.pane.refresh();
            assertVe(rig, 60.0, 60.0, "loaded");
            type(rig, 54);
            assertVe(rig, 54.0, 60.0, "back at 54");
        });
    }

    /** The ECU comes back with another tune, and the tuner loads the one from before. */
    @Test
    void theTabKeepsTheVeOfAnEcuThatCameBackWithAnotherTune() throws Exception, IniParsingException {
        afterStop(rig -> {
            ConfigurationImage before = rig.ecu.working.clone();
            rig.disconnect();
            rig.pane.refresh();
            rig.ecu.connection = new Object();
            rig.ecu.ram = rig.ecu.ram.clone();
            setRear(rig.ecu.ram, 1, 1, 60);
            rig.link();
            rig.pane.refresh();
            rig.ecu.working = rig.ecu.ram.clone();
            rig.context.fireConfigImageChanged(rig.ecu.working);
            rig.pane.refresh();
            assertVe(rig, 60.0, 60.0, "another tune");
            bringBack(rig, before);
            assertVe(rig, 54.0, 60.0, "loaded back");
        });
    }

    /**
     * Restore starting VE writes after Stop too, and the tables take that at once, also after a hand edit. Undone and
     * redone in Tuning the starting VE comes back once more.
     */
    @Test
    void theTabKeepsTheVeOfARestoreThatIsUndoneAndRedone() throws Exception, IniParsingException {
        for (boolean edited : new boolean[]{false, true}) {
            afterStop(rig -> {
                String at = edited ? "after a hand edit" : "right after Stop";
                if (edited) {
                    type(rig, 60);
                }
                ConfigurationImage before = rig.ecu.working.clone();
                double held = rig.rear(1, 1);
                restore(rig, at);
                assertVe(rig, 50.0, 50.0, at + ", restored");
                ConfigurationImage restored = rig.ecu.working.clone();
                bringBack(rig, before);
                assertVe(rig, held, held, at + ", Restore undone");
                bringBack(rig, restored);
                assertVe(rig, 50.0, held, at + ", Restore redone");
            });
        }
    }
}
