package com.rusefi.ui.widgets.tune;

import com.opensr5.ConfigurationImage;
import com.opensr5.ini.IniFileModel;
import com.rusefi.core.preferences.storage.Node;
import com.rusefi.ini.reader.IniParsingException;
import org.junit.jupiter.api.Test;

import javax.swing.*;
import java.awt.*;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.frame;
import static org.junit.jupiter.api.Assertions.*;

/**
 * [tag:ve_checklist_fold] The Before you start card is one line once every check passes, and the full list while one
 * fails, while the tuner wants to read it, and until the checks have passed once.
 */
class VeChecklistFoldTest {
    private static final String READY = "Ready: all 5 checks pass. Press Start live tuning.";
    private static final String PREVIEW =
        "Preview runs: all 5 checks pass. It writes nothing. Press Start live tuning to tune.";
    private static final double FRAME = VeAutotunePane.TEST_FRAME_SECONDS;

    private interface OnRig {
        void run(VeAutotuneLivePaneTest.Rig rig);
    }

    private static void onRig(OnRig test) throws Exception, IniParsingException {
        onRig(VeAutotuneTestModel.ini(), VeAutotuneTestModel.image(true), new Node(), test);
    }

    private static void onRig(IniFileModel ini, ConfigurationImage image, Node settings, OnRig test)
        throws Exception {
        onRig(ini, image, null, settings, test);
    }

    /** @param trims the ECU's learned trims, for a tune that adds them to the fuel */
    private static void onRig(IniFileModel ini, ConfigurationImage image, double[][][] trims, Node settings,
                              OnRig test) throws Exception {
        VeTestFonts.inTheConsole(() -> {
            VeAutotuneLivePaneTest.Rig rig = new VeAutotuneLivePaneTest.Rig(ini, image, trims, settings);
            rig.pane.statusClock = () -> rig.time;
            // The console draws the tab on a timer; here only the frames draw it.
            assertTrue(card(rig).isVisible());
            test.run(rig);
        });
    }

    private static VeIntroCard card(VeAutotuneLivePaneTest.Rig rig) {
        return rig.pane.introCard;
    }

    private static Map<String, Double> good() {
        return frame(true, 2000, 50, 1.0, 1.0);
    }

    /** A reading that is gone: one check fails. */
    private static Map<String, Double> noThrottle() {
        Map<String, Double> frame = good();
        frame.remove("TPSValue");
        return frame;
    }

    private static Map<String, Double> cold() {
        Map<String, Double> frame = good();
        frame.put("coolant", 40.0);
        return frame;
    }

    private static void show(VeAutotuneLivePaneTest.Rig rig, Map<String, Double> frame, double seconds) {
        rig.frames(frame, seconds);
        rig.pane.showStatus();
    }

    private static void folded(VeAutotuneLivePaneTest.Rig rig) {
        // The widebands count as read after about a second of data.
        show(rig, good(), 4);
        assertTrue(card(rig).isFolded(), card(rig).textForUnitTest());
    }

    private static void sized(VeAutotuneLivePaneTest.Rig rig, int width, int height) {
        rig.pane.setSize(width, height);
        for (int pass = 0; pass < 3; pass++) {
            VeTableViewTest.layout(rig.pane);
        }
    }

    /** The components of the card a screen reader and the Tab key can reach, in the order they stand in it. */
    private static List<String> reachable(Container in) {
        List<String> names = new ArrayList<>();
        for (Component child : in.getComponents()) {
            if (!child.isVisible()) {
                continue;
            }
            // Not the arrows of the scroll bar.
            if (child instanceof AbstractButton && !(child.getParent() instanceof JScrollBar)) {
                names.add(((AbstractButton) child).getText());
            }
            if (child instanceof Container) {
                names.addAll(reachable((Container) child));
            }
        }
        return names;
    }

    /** It opens as the full list and folds after every check has passed for two seconds without a break. */
    @Test
    void itFoldsAfterTheChecksHavePassedForTwoSeconds() throws Exception, IniParsingException {
        onRig(rig -> {
            VeIntroCard card = card(rig);
            assertFalse(card.isFolded(), "no data yet");
            assertTrue(card.scroll.isVisible());
            assertTrue(card.textForUnitTest().contains("To do: "), card.textForUnitTest());
            assertFalse(card.foldButton.isVisible(), "nothing to fold");
            show(rig, cold(), 5);
            assertFalse(card.isFolded(), "one check fails");
            show(rig, good(), 1.5);
            assertFalse(card.textForUnitTest().contains("To do: "), card.textForUnitTest());
            assertFalse(card.isFolded(), "not at once");
            assertFalse(card.foldButton.isVisible());
            show(rig, good(), 1);
            assertTrue(card.isFolded());
            assertTrue(card.isVisible());
            assertEquals(READY, card.readyLine.getText());
            assertTrue(card.readyLine.isVisible());
            assertNotNull(card.readyLine.getIcon(), "the green tick");
            assertEquals(READY, card.readyLine.getAccessibleContext().getAccessibleName());
            assertFalse(card.scroll.isVisible());
            assertFalse(card.caption.isVisible());
            assertEquals(Arrays.asList("Show the checks", "Hide"), reachable(card));
        });
    }

    /** The number is that of the list: a tune without the coolant filter has a check less. */
    @Test
    void theLineCountsTheChecksOfTheList() throws Exception, IniParsingException {
        onRig(rig -> {
            folded(rig);
            assertEquals(5, card(rig).textForUnitTest().split("\n").length);
        });
        onRig(VeAutotuneTestModel.noCoolantFilterIni(), VeAutotuneTestModel.image(true), new Node(), rig -> {
            folded(rig);
            assertEquals(4, card(rig).textForUnitTest().split("\n").length, card(rig).textForUnitTest());
            assertEquals("Ready: all 4 checks pass. Press Start live tuning.", card(rig).readyLine.getText());
            rig.pane.preview.doClick();
            show(rig, good(), FRAME);
            assertEquals("Preview runs: all 4 checks pass. It writes nothing. Press Start live tuning to tune.",
                card(rig).readyLine.getText());
        });
    }

    /** A check that failed for a second opens the full list again. */
    @Test
    void itOpensAfterACheckHasFailedForASecond() throws Exception, IniParsingException {
        onRig(rig -> {
            folded(rig);
            show(rig, noThrottle(), 0.6);
            assertTrue(card(rig).isFolded(), "not at once");
            show(rig, noThrottle(), 0.7);
            assertFalse(card(rig).isFolded());
            assertTrue(card(rig).scroll.isVisible());
            assertTrue(card(rig).textForUnitTest().contains("To do: No RPM or throttle reading: check those sensors."),
                card(rig).textForUnitTest());
            assertFalse(card(rig).readyLine.isVisible());
            show(rig, good(), 3);
            assertTrue(card(rig).isFolded(), "and folds again");
        });
    }

    /** A reading that comes and goes neither opens nor folds the card. */
    @Test
    void aReadingThatComesAndGoesFlapsNothing() throws Exception, IniParsingException {
        onRig(rig -> {
            folded(rig);
            for (int i = 0; i < 20; i++) {
                show(rig, i % 2 == 0 ? noThrottle() : good(), 0.5);
                assertTrue(card(rig).isFolded(), "half seconds " + i);
            }
            show(rig, noThrottle(), 2);
            assertFalse(card(rig).isFolded());
            for (int i = 0; i < 20; i++) {
                show(rig, i % 2 == 0 ? good() : noThrottle(), i % 2 == 0 ? 1.5 : 0.2);
                assertFalse(card(rig).isFolded(), "half seconds " + i);
            }
        });
    }

    /**
     * What happened while the card did not show is not known: where the checks do not pass at the first look back the
     * line goes at once, and where they pass it stays, so that the table does not move.
     */
    @Test
    void theLineIsTrueAtTheFirstLookBack() throws Exception, IniParsingException {
        onRig(rig -> {
            folded(rig);
            rig.pane.settingsSection.setOpen(true);
            assertFalse(card(rig).isVisible());
            show(rig, good(), 20);
            rig.pane.settingsSection.setOpen(false);
            assertTrue(card(rig).isVisible());
            for (int i = 0; i < 30; i++) {
                show(rig, good(), FRAME);
                assertTrue(card(rig).isFolded(), "frame " + i);
            }

            rig.pane.settingsSection.setOpen(true);
            show(rig, cold(), 20);
            rig.pane.settingsSection.setOpen(false);
            show(rig, cold(), FRAME);
            assertFalse(card(rig).isFolded(), "the engine cooled down meanwhile");
            assertFalse(card(rig).foldButton.isVisible());
            show(rig, good(), 1.5);
            assertFalse(card(rig).isFolded(), "it folds after two seconds, as ever");
            show(rig, good(), 1);
            assertTrue(card(rig).isFolded());

            card(rig).hide.doClick();
            show(rig, cold(), 20);
            rig.pane.howItWorks.doClick();
            show(rig, cold(), FRAME);
            assertFalse(card(rig).foldButton.isVisible(), "nothing to fold");
        });
        onRig(rig -> {
            // Checks that passed before the gap and after it have not passed for two seconds without a break.
            show(rig, cold(), 4);
            show(rig, good(), 1.5);
            assertFalse(card(rig).isFolded());
            card(rig).setVisible(false);
            show(rig, good(), 5);
            card(rig).setVisible(true);
            show(rig, good(), 1.5);
            assertFalse(card(rig).isFolded());
            show(rig, good(), 1);
            assertTrue(card(rig).isFolded());
        });
    }

    /** Opened by hand it stays open, also when a check fails and passes again, until the same button folds it. */
    @Test
    void openedByHandItStaysOpen() throws Exception, IniParsingException {
        onRig(rig -> {
            folded(rig);
            VeIntroCard card = card(rig);
            assertEquals("Show the checks", card.foldButton.getText());
            // Who speaks to the button says what stands on it.
            assertEquals("Show the checks", card.foldButton.getAccessibleContext().getAccessibleName());
            card.foldButton.doClick();
            assertFalse(card.isFolded(), "at once");
            assertEquals("Fold the checks", card.foldButton.getText());
            assertEquals("Fold the checks", card.foldButton.getAccessibleContext().getAccessibleName());
            assertTrue(card.foldButton.isVisible());
            assertEquals(Arrays.asList("What Start does", "Don't show again", "Fold the checks", "Hide"),
                reachable(card));
            show(rig, good(), 5);
            assertFalse(card.isFolded());
            show(rig, noThrottle(), 2);
            assertFalse(card.foldButton.isVisible(), "nothing to fold while a check fails");
            show(rig, good(), 5);
            assertFalse(card.isFolded());
            card.foldButton.doClick();
            assertTrue(card.isFolded(), "at once");
            show(rig, good(), 1);
            assertTrue(card.isFolded());
        });
    }

    /** All of its content is one click away, and the button keeps its place, so the focus and the mouse stay on it. */
    @Test
    void theOpenCardIsTheWholeCard() throws Exception, IniParsingException {
        onRig(rig -> {
            show(rig, good(), 1);
            sized(rig, 1350, 900);
            String facts = card(rig).factsForUnitTest();
            int height = card(rig).getHeight();
            assertFalse(facts.isEmpty());
            folded(rig);
            sized(rig, 1350, 900);
            Rectangle hide = SwingUtilities.convertRectangle(card(rig).hide.getParent(), card(rig).hide.getBounds(),
                card(rig));
            assertTrue(card(rig).getHeight() < height / 2, card(rig).getHeight() + " of " + height);
            card(rig).foldButton.doClick();
            sized(rig, 1350, 900);
            assertEquals(height, card(rig).getHeight());
            assertEquals(facts, card(rig).factsForUnitTest());
            assertTrue(card(rig).whatStartDoes.isVisible() && card(rig).dontShow.isVisible());
            assertEquals(hide.x, SwingUtilities.convertRectangle(card(rig).hide.getParent(), card(rig).hide.getBounds(),
                card(rig)).x);
        });
    }

    @Test
    void hideAndDoNotShowAgainKeepWorking() throws Exception, IniParsingException {
        Node settings = new Node();
        IniFileModel ini = VeAutotuneTestModel.ini();
        onRig(ini, VeAutotuneTestModel.image(true), settings, rig -> {
            folded(rig);
            card(rig).hide.doClick();
            assertFalse(card(rig).isVisible());
            show(rig, noThrottle(), 3);
            assertFalse(card(rig).isVisible(), "for good");
            rig.pane.howItWorks.doClick();
            assertTrue(card(rig).isVisible());
            assertFalse(card(rig).isFolded());
            card(rig).dontShow.doClick();
            assertTrue(VeIntroCard.hidden(settings));
        });
        VeTestFonts.inTheConsole(() -> assertFalse(new VeAutotuneLivePaneTest.Rig(ini, VeAutotuneTestModel.image(true),
            null, settings).pane.introCard.isVisible()));
    }

    /** How it works shows the whole card, never the line alone. */
    @Test
    void howItWorksOpensTheWholeCard() throws Exception, IniParsingException {
        onRig(rig -> {
            folded(rig);
            assertEquals("Show how it works", rig.pane.howItWorks.getAccessibleContext().getAccessibleName());
            rig.pane.howItWorks.doClick();
            assertTrue(card(rig).isVisible());
            assertFalse(card(rig).isFolded());
            assertEquals("Hide how it works", rig.pane.howItWorks.getAccessibleContext().getAccessibleName());
            show(rig, good(), 5);
            assertFalse(card(rig).isFolded(), "it stays open");
            rig.pane.howItWorks.doClick();
            assertFalse(card(rig).isVisible());
            rig.pane.howItWorks.doClick();
            assertTrue(card(rig).isVisible());
            assertFalse(card(rig).isFolded());
        });
    }

    /** "Don't show again" is for the next time: How it works opens the line that still shows, and it stays open. */
    @Test
    void howItWorksOpensTheLineAfterDoNotShowAgain() throws Exception, IniParsingException {
        onRig(rig -> {
            show(rig, good(), 1);
            card(rig).dontShow.doClick();
            assertTrue(card(rig).isVisible());
            folded(rig);
            rig.pane.howItWorks.doClick();
            assertTrue(card(rig).isVisible());
            assertFalse(card(rig).isFolded());
            show(rig, good(), 3);
            assertTrue(card(rig).isVisible() && !card(rig).isFolded());
            rig.pane.start.doClick();
            assertTrue(rig.pane.liveActive(), rig.notes.toString());
            assertTrue(card(rig).isVisible() && !card(rig).isFolded(), "asked for: Start leaves it");
        });
    }

    /** The line is true: a preview writes nothing, and in Manual write mode nothing can start. */
    @Test
    void theLineIsTrueInAPreviewAndInManualWriteMode() throws Exception, IniParsingException {
        onRig(rig -> {
            folded(rig);
            rig.pane.preview.doClick();
            assertTrue(rig.pane.collect.isSelected());
            show(rig, good(), FRAME);
            assertTrue(card(rig).isFolded());
            assertEquals(PREVIEW, card(rig).readyLine.getText());
            rig.pane.preview.doClick();
            show(rig, good(), FRAME);
            assertEquals(READY, card(rig).readyLine.getText());

            rig.context.tuneWriteSettings.setManual(true);
            show(rig, good(), FRAME);
            assertFalse(card(rig).isFolded(), "at once: a setting does not come and go like a reading");
            assertTrue(card(rig).textForUnitTest().contains("To do: Needs you: "), card(rig).textForUnitTest());
            show(rig, good(), 5);
            assertFalse(card(rig).isFolded());
            rig.context.tuneWriteSettings.setManual(false);
            show(rig, good(), 3);
            assertTrue(card(rig).isFolded());
        });
    }

    /** Where Start would refuse for another reason than a check, the line does not call it ready. */
    @Test
    void theLineNeverSaysReadyWhereStartRefuses() throws Exception, IniParsingException {
        onRig(rig -> {
            folded(rig);
            rig.pane.limitsPanel.fields[0].setText("no number");
            rig.pane.limitsPanel.fields[0].postActionEvent();
            assertNotNull(rig.pane.limitsPanel.problem());
            show(rig, good(), 1.5);
            assertFalse(card(rig).isFolded());
            rig.pane.start.doClick();
            assertFalse(rig.pane.liveActive());
        });
        ConfigurationImage tune = VeAutotuneTestModel.ltftCorrecting(VeAutotuneTestModel.image(true));
        // The learned trims were moved into the VE and Tuning's Undo took them out again: Start has to move them once
        // more, which it does with the engine stopped only.
        onRig(VeAutotuneTestModel.ini(), tune, learned(), new Node(), rig -> {
            move(rig);
            assertEquals(VeApplySequence.Phase.APPLIED, rig.pane.sequence.phase(), rig.pane.applyState.getText());
            rig.ecu.undoTo(tune);
            rig.context.fireConfigImageChanged(rig.ecu.working);
            rig.pane.refresh();
            assertStartRefuses(rig, good(), VeApplySequence.stopEngine(true));
        });
        // A move that stopped half way, and trims that cannot be read since: the note of the move says enough.
        Node settings = new Node();
        onRig(VeAutotuneTestModel.ini(), tune, learned(), settings, rig -> {
            rig.ecu.resetAnswers = false;
            move(rig);
            rig.stopped();
            rig.disconnect();
            rig.pane.tickApply(rig.time + 60);
            assertEquals(VeApplySequence.Phase.FAILED, rig.pane.sequence.phase(), rig.pane.applyState.getText());
        });
        onRig(VeAutotuneTestModel.ini(), tune, learned(), settings, rig -> {
            rig.ecu.readWorks = false;
            rig.pane.readTrims();
            assertStartRefuses(rig, good(), "The ECU's learned trims could not be read, so the trim move that is still "
                + "owed cannot be finished now. Nothing changed. Check the connection, then start again.");
        });
        // The ECU still loads its stored trims, and a note says that they were moved.
        onRig(VeAutotuneTestModel.ini(), tune, learned(), new Node(), rig -> {
            move(rig);
            Map<String, Double> loading = good();
            loading.put(VeLtftTrims.LOAD_PENDING, 1.0);
            assertStartRefuses(rig, loading, VeAutotunePane.START_WAITS);
            // Another action ends that wait; else Start would go on by itself.
            rig.pane.reset.doClick();
            show(rig, good(), 4);
            assertFalse(rig.pane.liveActive());
            assertTrue(card(rig).isFolded(), card(rig).textForUnitTest());
        });
    }

    private static double[][][] learned() {
        return new double[][][]{VeAutotuneTestModel.trims(0.04), VeAutotuneTestModel.trims(-0.02)};
    }

    /** Presses Move trims with the engine stopped; it runs again after that. */
    private static void move(VeAutotuneLivePaneTest.Rig rig) {
        rig.ecu.running = false;
        rig.stopped();
        assertNull(rig.pane.moveTrimsBlocked());
        rig.pane.moveTrims.doClick();
        rig.stopped();
        rig.ecu.running = true;
    }

    /** Every check of the list passes for long enough and the card stays the full list, as Start says no. */
    private static void assertStartRefuses(VeAutotuneLivePaneTest.Rig rig, Map<String, Double> frame, String why) {
        for (int i = 0; i < 10; i++) {
            show(rig, frame, 1);
            assertFalse(card(rig).isFolded(), "second " + i + ", " + why);
        }
        assertFalse(card(rig).textForUnitTest().contains("To do: "), card(rig).textForUnitTest());
        rig.pane.start.doClick();
        assertFalse(rig.pane.liveActive());
        assertTrue(rig.pane.liveState.getText().contains(why), rig.pane.liveState.getText());
    }

    /**
     * A read of the learned trims, by Start or by Apply, is no failed check: the line stays while it is out, however
     * slow the link is, and the table does not move.
     */
    @Test
    void theLineStaysWhileTheTrimsAreRead() throws Exception, IniParsingException {
        ConfigurationImage tune = VeAutotuneTestModel.ltftCorrecting(VeAutotuneTestModel.image(true));
        for (boolean start : new boolean[]{true, false}) {
            onRig(VeAutotuneTestModel.ini(), tune, learned(), new Node(), rig -> {
                folded(rig);
                rig.pane.preview.doClick();
                show(rig, good(), VeAutotuneTestModel.FULL_FRAMES * FRAME + 1);
                rig.pane.preview.doClick();
                show(rig, good(), 1);
                assertTrue(card(rig).isFolded());
                assertTrue(rig.pane.apply.isEnabled());
                sized(rig, 1350, 900);
                int top = rig.pane.tableView.getY();
                rig.ecu.holdStartRead = true;
                (start ? rig.pane.start : rig.pane.apply).doClick();
                assertNotNull(rig.ecu.heldStartRead);
                for (int i = 0; i < 40; i++) {
                    show(rig, good(), FRAME);
                    sized(rig, 1350, 900);
                    assertTrue(card(rig).isFolded(), "frame " + i);
                    assertEquals(READY, card(rig).readyLine.getText());
                    assertEquals(top, rig.pane.tableView.getY(), "frame " + i);
                }
                rig.ecu.holdStartRead = false;
                rig.ecu.heldStartRead.accept(start ? learned() : null);
                show(rig, good(), FRAME);
                assertEquals(start, rig.pane.liveActive(), rig.notes.toString());
                assertEquals(!start, card(rig).isVisible());
                assertEquals(!start, card(rig).isFolded() && card(rig).isVisible());
                show(rig, good(), 3);
                assertEquals(!start, card(rig).isFolded() && card(rig).isVisible());
            });
        }
    }

    /** The table moves with the card before Start only: while live tuning runs the card neither folds nor opens. */
    @Test
    void nothingFoldsOrOpensWhileLiveTuningRuns() throws Exception, IniParsingException {
        onRig(rig -> {
            folded(rig);
            rig.pane.start.doClick();
            assertTrue(rig.pane.liveActive(), rig.notes.toString());
            assertFalse(card(rig).isVisible(), "Start closes it");
            rig.pane.howItWorks.doClick();
            assertStays(rig, "opened while live");
        });
        onRig(rig -> {
            // How it works opened it before Start: then it stays through Start, as asked for.
            card(rig).hide.doClick();
            rig.pane.howItWorks.doClick();
            show(rig, good(), 3);
            assertFalse(card(rig).isFolded());
            rig.pane.start.doClick();
            assertTrue(rig.pane.liveActive(), rig.notes.toString());
            assertTrue(card(rig).isVisible());
            assertStays(rig, "open since before Start");
        });
        onRig(rig -> {
            // The same, folded by hand: the line has done its job.
            card(rig).hide.doClick();
            rig.pane.howItWorks.doClick();
            show(rig, good(), 4);
            assertTrue(card(rig).foldButton.isVisible());
            card(rig).foldButton.doClick();
            assertTrue(card(rig).isFolded());
            rig.pane.start.doClick();
            assertTrue(rig.pane.liveActive(), rig.notes.toString());
            assertFalse(card(rig).isVisible());
        });
    }

    private static void assertStays(VeAutotuneLivePaneTest.Rig rig, String what) {
        show(rig, good(), FRAME);
        sized(rig, 1350, 900);
        assertFalse(card(rig).isFolded(), what);
        assertFalse(card(rig).foldButton.isVisible(), what + ": no fold, the line would not be true");
        // A message under the table may take of its height at the bottom; its top is the card's.
        Rectangle place = card(rig).getBounds();
        int top = rig.pane.tableView.getY();
        for (Map<String, Double> frame : Arrays.asList(good(), noThrottle(), good())) {
            for (int i = 0; i < 4; i++) {
                show(rig, frame, 1);
                sized(rig, 1350, 900);
                assertFalse(card(rig).isFolded(), what);
                assertEquals(place, card(rig).getBounds(), what);
                assertEquals(top, rig.pane.tableView.getY(), what);
            }
        }
        assertTrue(rig.pane.liveActive());
    }

    /** Rows of the first table that show whole. */
    private static int rows(VeAutotuneLivePaneTest.Rig rig) {
        VeTableView view = rig.pane.tableView;
        // [tag:ve_joint_table] In the To do view it stands in the first table's place where two do not fit.
        JTable table = (view.showsJoint() ? view.joint : view.grids.get(0)).table;
        Rectangle shown = table.getVisibleRect();
        int rows = 0;
        for (int row = 0; row < table.getRowCount(); row++) {
            rows += shown.contains(table.getCellRect(row, 1, false)) ? 1 : 0;
        }
        return rows;
    }

    /**
     * The point of the fold: on a laptop screen all 16 rows of a large table show whole under the line, in the
     * console's font on Windows and the one like it; in any other font the line costs a row or two and the list more.
     */
    @Test
    void everyRowShowsUnderTheLineOnALaptopScreen() throws Exception, IniParsingException {
        IniFileModel ini = VeResultCardPaneTest.largeIni();
        for (String family : new String[]{"Segoe UI", "Open Sans", null}) {
            if (family != null && !VeTestFonts.installed(family)) {
                continue;
            }
            VeTestFonts.inTheConsole(() -> {
                String[] keys = {"Label.font", "Button.font", "CheckBox.font", "ToggleButton.font", "Table.font",
                    "TableHeader.font"};
                try {
                    for (String key : keys) {
                        UIManager.put(key, family == null ? null
                            : new javax.swing.plaf.FontUIResource(family, Font.PLAIN, 12));
                    }
                    laptop(ini, family);
                } finally {
                    for (String key : keys) {
                        UIManager.put(key, null);
                    }
                }
            });
        }
    }

    private static void laptop(IniFileModel ini, String family) {
        VeAutotuneLivePaneTest.Rig rig = new VeAutotuneLivePaneTest.Rig(ini, VeResultCardPaneTest.largeTune(), null,
            new Node());
        rig.pane.statusClock = () -> rig.time;
        show(rig, VeResultCardPaneTest.large(), 4);
        VeIntroCard card = card(rig);
        assertTrue(card.isFolded(), card.textForUnitTest());
        for (VeTableCells.View view : VeTableCells.View.values()) {
            rig.pane.tableView.setView(view);
            for (int[] size : new int[][]{{1350, 643}, {1900, 940}}) {
                sized(rig, size[0], size[1]);
                String at = family + ", " + view.label + " at " + size[0] + "x" + size[1];
                int folded = rows(rig);
                assertEquals(card.heightFor(card.getWidth()), card.getHeight(), at);
                assertTrue(card.readyLine.getWidth() >= card.readyLine.getPreferredSize().width, at + ": the line");
                card.open(true);
                sized(rig, size[0], size[1]);
                int open = rows(rig);
                card.setVisible(false);
                sized(rig, size[0], size[1]);
                int without = rows(rig);
                card.setVisible(true);
                card.open(false);
                if (family != null || size[1] > 900) {
                    assertEquals(16, folded, at);
                }
                assertTrue(folded >= without - 2, at + ": " + folded + " of " + without);
                assertTrue(open < folded || size[1] > 900, at + ": " + open + " under the list, " + folded);
            }
        }
    }
}
