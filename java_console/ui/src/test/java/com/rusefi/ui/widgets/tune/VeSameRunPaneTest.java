package com.rusefi.ui.widgets.tune;

import com.opensr5.ConfigurationImage;
import com.rusefi.ini.reader.IniParsingException;
import org.junit.jupiter.api.Test;

import javax.swing.JButton;
import javax.swing.SwingUtilities;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.frame;
import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.trims;
import static org.junit.jupiter.api.Assertions.*;

/**
 * [tag:ve_same_run] The ECU is on another link, or restarted on the one there is, while a question or a window of the
 * tab is open or while an answer is on its way: the refresh timer keeps ticking under a window, so the tab sees it.
 */
class VeSameRunPaneTest {
    private static final boolean METRIC = true;
    private static final double[][][] ZEROS = {trims(0), trims(0)};

    private static final String CHANGED = "The ECU was disconnected or restarted while the window was open. Nothing "
        + "changed; try again.";

    private static final String OLD_TUNE = "The ECU restarted, so the tune the console read from it may be old. "
        + "Reconnect to the ECU, then try again.";

    /** What happens to the ECU meanwhile. */
    private enum Change {
        NEW_LINK, RESTART
    }

    private static Map<String, Double> stopped(double up) {
        Map<String, Double> stopped = frame(METRIC, 0, 100, 1.0, 1.0);
        stopped.put("TPSValue", 0.0);
        stopped.put(VeLtftTrims.UPTIME, up);
        return stopped;
    }

    private static void happens(Change change, VeAutotuneLivePaneTest.Rig rig, Map<String, Double> frame) {
        if (change == Change.NEW_LINK) {
            rig.ecu.connection = new Object();
        }
        frame.put(VeLtftTrims.UPTIME, 1.0);
        rig.pane.showFrame(frame);
    }

    /** An ECU that counts these trims, with the engine stopped and the ignition on. */
    private static VeAutotuneLivePaneTest.Rig rig(double[][][] trims) {
        try {
            ConfigurationImage image = VeAutotuneTestModel.image(METRIC);
            VeAutotuneLivePaneTest.Rig rig = new VeAutotuneLivePaneTest.Rig(VeAutotuneTestModel.ini(),
                trims == null ? image : VeAutotuneTestModel.ltftCorrecting(image), trims);
            rig.pane.showFrame(stopped(100));
            return rig;
        } catch (IniParsingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static double[][][] some() {
        return new double[][][]{trims(0.04), trims(-0.02)};
    }

    private static String last(List<String> notes) {
        return notes.isEmpty() ? "" : notes.get(notes.size() - 1);
    }

    private static void onEdt(Consumer<Change> test) throws Exception {
        for (Change change : Change.values()) {
            SwingUtilities.invokeAndWait(() -> test.accept(change));
        }
    }

    @Test
    void whileTheWindowOfMoveTrimsIsOpen() throws Exception {
        onEdt(change -> {
            VeAutotuneLivePaneTest.Rig rig = rig(some());
            VeApplyWindow.Chooser chooser = rig.pane.moveChooser;
            rig.pane.moveChooser = (parent, initial, planFor) -> {
                happens(change, rig, stopped(1));
                return chooser.choose(parent, initial, planFor);
            };
            rig.pane.moveTrims.doClick();
            assertEquals(0, rig.ecu.resets + rig.ecu.edits, change.toString());
            assertEquals(CHANGED, last(rig.notes));
        });
    }

    @Test
    void whileTheWindowOfApplyIsOpen() throws Exception {
        for (boolean trims : new boolean[]{true, false}) {
            onEdt(change -> {
                VeAutotuneLivePaneTest.Rig rig = rig(trims ? some() : null);
                VeAutotuneTestModel.collect(rig.pane, frame(METRIC, 2000, 50, 1.1, 1.1),
                    VeAutotuneTestModel.FULL_FRAMES);
                rig.pane.collect.setSelected(false);
                for (int i = 0; i < 10; i++) {
                    rig.pane.showFrame(stopped(100));
                }
                rig.pane.chooser = (parent, initial, planFor) -> {
                    happens(change, rig, stopped(1));
                    return initial;
                };
                rig.pane.apply.doClick();
                String at = change + (trims ? ", with trims " : ", without trims ") + rig.notes;
                assertEquals(0, rig.ecu.resets, at);
                assertEquals(0, rig.ecu.edits, at);
                // No trims decide the plan without them, but its VE is from before the restart.
                assertEquals(trims || change == Change.NEW_LINK ? CHANGED : OLD_TUNE, last(rig.notes), at);
            });
        }
    }

    /** Each frame of a load counts as a restart, but the ECU did not restart: a plan without trims goes on. */
    @Test
    void whileTheEcuLoadsUnderTheWindowOfApply() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            VeAutotuneLivePaneTest.Rig rig = rig(null);
            VeAutotuneTestModel.collect(rig.pane, frame(METRIC, 2000, 50, 1.1, 1.1), VeAutotuneTestModel.FULL_FRAMES);
            rig.pane.collect.setSelected(false);
            for (int i = 0; i < 10; i++) {
                rig.pane.showFrame(stopped(100));
            }
            rig.pane.chooser = (parent, initial, planFor) -> {
                Map<String, Double> loading = stopped(101);
                loading.put(VeLtftTrims.LOAD_PENDING, 1.0);
                rig.pane.showFrame(loading);
                return initial;
            };
            rig.pane.apply.doClick();
            assertTrue(rig.ecu.edits > 0, rig.notes.toString());
        });
    }

    @Test
    void whileTheQuestionOfTheLoadIsOpen() throws Exception {
        onEdt(change -> {
            VeAutotuneLivePaneTest.Rig rig = rig(some());
            rig.ecu.loads = rig.pane::trimLoad;
            rig.ecu.connection = new Object();
            rig.ecu.trims = VeApplySequenceTest.FakeEcu.copy(ZEROS);
            Map<String, Double> boot = VeAutotuneLivePaneTest.boot();
            boot.put(VeLtftTrims.UPTIME, 100.0);
            rig.pane.showFrame(boot);
            assertEquals(VeLtftTrims.Load.UNPROVEN, rig.pane.trimLoad(ZEROS));
            boolean[] asked = {false};
            rig.pane.confirm = (parent, text) -> {
                assertEquals(VeLiveWindow.UNPROVEN, text);
                asked[0] = true;
                happens(change, rig, VeAutotuneLivePaneTest.boot());
                return true;
            };
            rig.pane.moveTrims.doClick();
            assertTrue(asked[0], change + " " + rig.notes);
            assertEquals(0, rig.ecu.resets + rig.ecu.edits);
            assertEquals(CHANGED, last(rig.notes));
            // The risk was accepted for the ECU of before, not for the one of now.
            assertEquals(VeLtftTrims.Load.UNPROVEN, rig.pane.trimLoad(ZEROS), change.toString());
        });
    }

    @Test
    void whileTheQuestionOfAnOwedMoveIsOpen() throws Exception {
        onEdt(change -> {
            VeAutotuneLivePaneTest.Rig rig = rig(some());
            rig.ecu.resetAnswers = false;
            rig.pane.moveTrims.doClick();
            assertEquals(1, rig.ecu.resets, rig.notes.toString());
            rig.time += VeTrimMove.SECONDS + 1;
            rig.pane.tickApply(rig.time);
            assertEquals(VeApplySequence.Phase.FAILED, rig.pane.sequence.phase());
            rig.ecu.resetAnswers = true;
            // A cell is edited by hand, so finishing the move asks.
            int cell = VeOldLimits.tune(new VeAutotune(rig.ini, rig.ecu.ram, rig.ini.getVeAnalyzeMaps().get(0)))
                .ve.field.getOffset();
            rig.ecu.edit(image -> image.getContent()[cell] += 30);
            rig.pane.refresh();
            rig.pane.showFrame(stopped(130));
            int edits = rig.ecu.edits;
            rig.pane.confirm = (parent, text) -> {
                assertEquals(VeAutotunePane.OVERWRITE, text);
                happens(change, rig, stopped(1));
                return true;
            };
            rig.pane.moveTrims.doClick();
            assertEquals(edits, rig.ecu.edits, change.toString());
            assertEquals(CHANGED, last(rig.notes));
        });
    }

    @Test
    void whileTheQuestionOfRestoreIsOpenWithoutTrims() throws Exception {
        onEdt(change -> {
            VeAutotuneLivePaneTest.Rig rig = rig(null);
            Map<String, Double> lean = frame(METRIC, 2000, 50, 1.08, 1.08);
            rig.frames(lean, 1);
            double before = rig.rear(1, 1);
            rig.pane.start.doClick();
            rig.frames(lean, 12);
            assertTrue(rig.rear(1, 1) > before + 1);
            double written = rig.rear(1, 1);
            rig.whileAsked = () -> happens(change, rig, frame(METRIC, 2000, 50, 1.08, 1.08));
            rig.pane.restore.doClick();
            String text = rig.pane.liveState.getText();
            rig.frames(lean, 0.2);
            assertTrue(rig.rear(1, 1) >= written, "the starting VE is not written to the ECU of now");
            assertTrue(text.contains("Nothing was restored: live tuning started again or the ECU changed. Press "
                + "Restore starting VE again."), change + ": " + text);
        });
    }

    @Test
    void aBurnsSaveOfTheTrimsWhoseEcuRestartedBeforeTheAnswer() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            VeAutotuneLivePaneTest.Rig rig = rig(some());
            rig.pane.moveTrims.doClick();
            assertEquals(VeApplySequence.Phase.APPLIED, rig.pane.sequence.phase(), rig.pane.applyState.getText());
            rig.ecu.holdSaves = true;
            rig.context.publishTuneBurn(rig.ecu.working.clone());
            assertEquals(1, rig.ecu.saves);
            happens(Change.RESTART, rig, stopped(1));
            rig.ecu.releaseSave();
            // The trims the ECU has since are the ones its flash held.
            assertTrue(rig.pane.applyState.getText().startsWith("Burned, but the ECU did not take the command to save "
                + "its learned trims over the moved ones."), rig.pane.applyState.getText());
        });
    }

    @Test
    void aMoveAfterTheEcuRestartedOnItsLink() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            VeAutotuneLivePaneTest.Rig rig = rig(some());
            happens(Change.RESTART, rig, stopped(1));
            assertFalse(rig.pane.moveTrims.isEnabled());
            assertEquals(OLD_TUNE, rig.pane.moveTrimsBlocked());
            rig.pane.tickLive(rig.time);
            assertEquals(OLD_TUNE, rig.pane.liveState.getText());

            // On a new link the console has read the ECU's tune again.
            happens(Change.NEW_LINK, rig, stopped(5));
            rig.pane.tickLive(rig.time);
            assertEquals("", rig.pane.liveState.getText());
            rig.pane.moveTrims.doClick();
            assertEquals(1, rig.ecu.resets, rig.notes.toString());
            assertTrue(rig.ecu.edits > 0);
        });
    }

    /**
     * [tag:ve_ecu_restart] A move stopped with the in-between VE in the ECU's RAM, and the ECU restarted on a link that
     * stays: it runs its burned VE with its stored trims, so finishing the move would clear trims that VE needs.
     */
    @Test
    void anOwedMoveIsNotFinishedOnceTheEcuRestartedOnItsLink() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            for (int button = 0; button < 3; button++) {
                for (boolean pressedBefore : new boolean[]{false, true}) {
                    VeAutotuneLivePaneTest.Rig rig = rig(some());
                    byte[] old = rig.ecu.ram.getContent().clone();
                    rig.ecu.resetAnswers = false;
                    rig.pane.moveTrims.doClick();
                    rig.time += VeTrimMove.SECONDS + 1;
                    rig.pane.tickApply(rig.time);
                    assertEquals(VeApplySequence.Phase.FAILED, rig.pane.sequence.phase());
                    assertFalse(Arrays.equals(old, rig.ecu.ram.getContent()), "the in-between VE is in the RAM");
                    rig.ecu.resetAnswers = true;
                    rig.pane.showFrame(stopped(130));
                    JButton[] buttons = {rig.pane.moveTrims, rig.pane.apply, rig.pane.start};
                    JButton pressed = buttons[button];
                    String at = pressed.getText() + (pressedBefore ? ", its read is out" : ", pressed after it");
                    assertTrue(pressed.isEnabled(), at);
                    int edits = rig.ecu.edits;
                    rig.notes.clear();
                    if (pressedBefore) {
                        rig.ecu.holdStartRead = true;
                        pressed.doClick();
                        rig.ecu.holdStartRead = false;
                    }
                    happens(Change.RESTART, rig, stopped(1));
                    rig.pane.tickLive(rig.time);
                    if (pressedBefore) {
                        rig.ecu.heldStartRead.accept(some());
                    } else if (pressed == rig.pane.moveTrims) {
                        assertFalse(pressed.isEnabled(), at);
                        assertEquals(OLD_TUNE, rig.pane.moveTrimsBlocked(), at);
                    } else {
                        pressed.doClick();
                    }
                    if (pressedBefore || pressed != rig.pane.moveTrims) {
                        assertEquals(OLD_TUNE, last(rig.notes), at);
                    }
                    assertEquals(1, rig.ecu.resets, at);
                    assertEquals(edits, rig.ecu.edits, at);
                    assertFalse(rig.pane.liveActive(), at);

                    // It stays owed, and is finished once the ECU's tune is read again.
                    rig.reconnect();
                    rig.pane.showFrame(stopped(5));
                    rig.pane.tickLive(rig.time);
                    pressed.doClick();
                    assertEquals(2, rig.ecu.resets, at + ": " + rig.notes);
                }
            }
        });
    }
}
