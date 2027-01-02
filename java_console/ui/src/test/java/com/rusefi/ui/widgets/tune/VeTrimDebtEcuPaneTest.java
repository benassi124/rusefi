package com.rusefi.ui.widgets.tune;

import com.opensr5.ConfigurationImage;
import com.opensr5.ini.IniFileModel;
import com.rusefi.core.preferences.storage.Node;
import com.rusefi.ini.reader.IniParsingException;
import com.rusefi.ui.widgets.tune.VeAutotuneLivePaneTest.Rig;
import org.junit.jupiter.api.Test;

import javax.swing.JTable;
import javax.swing.SwingUtilities;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.frame;
import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.trims;
import static org.junit.jupiter.api.Assertions.*;

/** [tag:ve_trim_debt_ecu] Two ECUs with the same firmware and VE tables on one console, one after the other. */
class VeTrimDebtEcuPaneTest {
    private static final boolean METRIC = true;
    private static final String A = "a";
    private static final String B = "b";
    private static final double[][][] OLD = {VeTrimDebtTest.learned(0.04), VeTrimDebtTest.learned(-0.02)};
    private static final double[][][] OTHER = {VeTrimDebtTest.learned(0.07), VeTrimDebtTest.learned(0.03)};
    private static final double[][][] ZEROS = {trims(0), trims(0)};
    /** Where the test tune's VE tables sit: {offset, size}. */
    private static final int[][] LAYOUT = {{18, 40}, {58, 40}};

    private interface Body {
        void run() throws Exception, IniParsingException;
    }

    private static void onEdt(Body body) throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            try {
                body.run();
            } catch (Exception | IniParsingException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    /** The tune both ECUs may have. */
    private static ConfigurationImage tune() {
        return VeAutotuneTestModel.ltftCorrecting(VeAutotuneTestModel.image(METRIC));
    }

    /** The same with this VE in the first cell of the rear table. */
    private static ConfigurationImage tune(double firstVe) {
        ConfigurationImage tune = tune();
        tune.getByteBuffer(LAYOUT[0][0], 2).putShort((short) Math.round(firstVe * 10));
        return tune;
    }

    /** The console starts, or starts again, with this ECU on the link, its engine stopped and the ignition on. */
    private static Rig console(Node settings, String id, ConfigurationImage tune, double[][][] trims)
            throws IniParsingException {
        return console(settings, id, tune, trims, VeAutotuneTestModel.ini());
    }

    private static Rig console(Node settings, String id, ConfigurationImage tune, double[][][] trims,
                               IniFileModel ini) {
        Rig rig = new Rig(ini, tune, VeApplySequenceTest.FakeEcu.copy(trims), settings);
        rig.ecu.burner = burned -> rig.context.publishTuneBurn(burned.clone());
        connects(rig, id, tune, trims);
        return rig;
    }

    /** This ECU is on the link now, with this tune and these trims, its engine stopped and the ignition on. */
    private static void connects(Rig rig, String id, ConfigurationImage tune, double[][][] trims) {
        links(rig, id, tune, trims);
        rig.stopped();
        rig.pane.refresh();
    }

    /** The same before any live data. */
    private static void links(Rig rig, String id, ConfigurationImage tune, double[][][] trims) {
        rig.disconnect();
        rig.pane.refresh();
        linksUnseen(rig, id, tune, trims);
        rig.pane.refresh();
    }

    /** The same while the tab does not look: it sees neither the link that goes nor the next one. */
    private static void linksUnseen(Rig rig, String id, ConfigurationImage tune, double[][][] trims) {
        rig.disconnect();
        rig.ecu.id = id;
        rig.ecu.ram = tune.clone();
        rig.ecu.working = tune.clone();
        rig.ecu.trims = VeApplySequenceTest.FakeEcu.copy(trims);
        rig.link();
        rig.ecu.connection = rig.context.getBinaryProtocol();
        rig.context.fireConfigImageChanged(rig.ecu.working);
    }

    /** The tab shows again, or for the first time; the test ticks it itself. */
    private static void shows(Rig rig) {
        rig.pane.showingChanged(true);
        rig.pane.timer.stop();
    }

    /** Tuning's own Burn: it does not ask the tab. */
    private static void tuningBurns(Rig rig) {
        rig.context.publishTuneBurn(rig.ecu.ram.clone());
    }

    /** An edit in Tuning, sent to the ECU at once. */
    private static void tuningEdits(Rig rig, double firstVe) {
        rig.ecu.ram.getByteBuffer(LAYOUT[0][0], 2).putShort((short) Math.round(firstVe * 10));
        rig.ecu.working = rig.ecu.ram.clone();
        rig.context.fireConfigImageChanged(rig.ecu.working);
    }

    private static void tellsUnseen(Rig rig, String id) {
        rig.ecu.id = id;
        rig.pane.ecuTold();
    }

    private static void movesItsTrims(Rig rig) {
        rig.pane.moveTrims.doClick();
        assertEquals(VeApplySequence.Phase.APPLIED, rig.pane.sequence.phase(), rig.notes.toString());
        rig.stopped();
        rig.pane.refresh();
    }

    /** The move stops with the in-between VE in the ECU's RAM and its trims there still. */
    private static void movesItsTrimsHalf(Rig rig) {
        rig.ecu.resetAnswers = false;
        rig.pane.moveTrims.doClick();
        rig.time += VeTrimMove.SECONDS + 1;
        rig.pane.tickApply(rig.time);
        assertEquals(VeApplySequence.Phase.FAILED, rig.pane.sequence.phase());
        rig.ecu.resetAnswers = true;
        rig.ecu.trims = VeApplySequenceTest.FakeEcu.copy(OLD);
        rig.stopped();
        rig.pane.refresh();
    }

    private static VeTrimDebt.Check checked(Rig rig) {
        return rig.pane.debtCheck == null ? null : rig.pane.debtCheck.result();
    }

    private static VeTrimDebt recordOf(Node settings, String id) {
        return new VeTrimDebts(settings).load(id);
    }

    /** A copied tune with its trims cleared is the VE from before the move without its trims. */
    @Test
    void aFinishedMoveOfOneBikeIsNotWrittenIntoAnother() throws Exception {
        onEdt(() -> {
            Rig rig = console(new Node(), A, tune(), OLD);
            movesItsTrims(rig);
            assertEquals(52, rig.rear(1, 1), 1e-9);

            connects(rig, B, tune(), ZEROS);
            int edits = rig.ecu.edits;
            assertNull(rig.pane.debtCheck);
            rig.pane.start.doClick();
            assertTrue(rig.pane.liveActive(), rig.notes.toString());
            assertEquals(edits, rig.ecu.edits);
            assertEquals(50, rig.rear(1, 1), 1e-9);
        });
    }

    @Test
    void anUnfinishedMoveOfOneBikeDoesNotBlockTheOther() throws Exception {
        onEdt(() -> {
            Rig rig = console(new Node(), A, tune(), OLD);
            movesItsTrimsHalf(rig);
            assertFalse(rig.pane.burn.isEnabled());

            ConfigurationImage half = rig.ecu.ram.clone();
            List<ConfigurationImage> burned = new ArrayList<>();
            rig.ecu.burner = image -> {
                burned.add(image);
                rig.context.publishTuneBurn(image.clone());
            };
            connects(rig, B, tune(47), ZEROS);
            assertNull(rig.pane.debtCheck);
            assertEquals("", rig.pane.applyState.getText());
            assertTrue(rig.pane.burn.isEnabled());
            assertTrue(rig.pane.burnAdvice().endsWith(VeAutotunePane.BURN_TO_KEEP), rig.pane.burnAdvice());
            rig.pane.start.doClick();
            assertTrue(rig.pane.liveActive(), rig.notes.toString());
            rig.pane.start.doClick();
            rig.pane.tickLive(rig.time);
            assertEquals(1, burned.size(), "Stop burns");

            connects(rig, A, half, OLD);
            assertEquals(VeTrimDebt.Check.UNFINISHED, checked(rig));
            assertFalse(rig.pane.burn.isEnabled());
            assertTrue(rig.pane.burnAdvice().endsWith(VeAutotunePane.FINISH_FIRST), rig.pane.burnAdvice());
        });
    }

    /** The first bike's save did not land: its old trims are back on the burned VE that holds them. */
    @Test
    void aBurnOnAnotherBikeKeepsWhatIsKnownOfTheFirst() throws Exception {
        onEdt(() -> {
            Rig rig = console(new Node(), A, tune(), OLD);
            movesItsTrims(rig);
            rig.pane.burn.doClick();
            ConfigurationImage burned = rig.ecu.ram.clone();
            int resets = rig.ecu.resets;

            connects(rig, B, tune(47), OTHER);
            rig.pane.burn.doClick();
            assertEquals(resets, rig.ecu.resets);
            int saves = rig.ecu.saves;
            connects(rig, A, burned, OLD);
            assertEquals(VeTrimDebt.Check.CLEAR, checked(rig));
            assertEquals(resets + 1, rig.ecu.resets);
            assertEquals(saves + 1, rig.ecu.saves);
        });
    }

    @Test
    void aMoveOnAnotherBikeKeepsTheRecordOfTheFirst() throws Exception {
        onEdt(() -> {
            Node settings = new Node();
            Rig rig = console(settings, A, tune(), OLD);
            movesItsTrims(rig);
            rig.pane.burn.doClick();
            ConfigurationImage burned = rig.ecu.ram.clone();

            connects(rig, B, tune(47), OTHER);
            movesItsTrims(rig);
            rig.pane.burn.doClick();
            int resets = rig.ecu.resets;
            assertEquals(OTHER[0][0][0], recordOf(settings, B).flashTrims[0][0][0], 1e-6);
            assertNull(recordOf(settings, B).back(OLD), "the first bike's trims are no earlier ones of this one");
            assertEquals(OLD[0][0][0], recordOf(settings, A).flashTrims[0][0][0], 1e-6);
            assertNull(recordOf(settings, VeTrimDebts.UNNAMED));
            connects(rig, A, burned, OLD);
            assertEquals(VeTrimDebt.Check.CLEAR, checked(rig));
            assertEquals(resets + 1, rig.ecu.resets);
        });
    }

    @Test
    void aBurnDoesNotMakeAnotherFirmwaresRecordThisEcus() throws Exception {
        onEdt(() -> {
            Node made = new Node();
            movesItsTrims(console(made, "", tune(), OLD));
            Node settings = new Node();
            Node node = settings.getChild(VeTrimDebt.NODE);
            VeTrimDebt.load(made.getChild(VeTrimDebt.NODE)).save(node, "rusEFI made up other firmware", LAYOUT);
            Map<String, Object> before = new HashMap<>(node.getConfig());

            Rig rig = console(settings, "", tune(47), ZEROS);
            rig.pane.burn.doClick();
            assertEquals(before, node.getConfig());
        });
    }

    /** The working tune's VE of the session before is another bike's. */
    @Test
    void restoreIsOffOnAnotherBike() throws Exception {
        onEdt(() -> {
            Rig rig = new Rig(VeAutotuneTestModel.ini(), VeAutotuneTestModel.image(METRIC), null);
            rig.ecu.id = A;
            rig.pane.refresh();
            Map<String, Double> lean = frame(METRIC, 2000, 50, 1.08, 1.08);
            rig.frames(lean, 1);
            rig.pane.start.doClick();
            rig.frames(lean, 12);
            rig.pane.start.doClick();
            assertTrue(rig.pane.restore.isEnabled());
            ConfigurationImage tuned = rig.ecu.ram.clone();
            assertTrue(rig.rear(1, 1) > 53);

            ConfigurationImage other = VeAutotuneTestModel.image(METRIC);
            other.getByteBuffer(LAYOUT[0][0], 2).putShort((short) 470);
            connects(rig, B, other, ZEROS);
            assertFalse(rig.pane.restore.isEnabled());
            assertFalse(rig.pane.detailsText().contains("or Restore starting VE"), rig.pane.detailsText());
            assertEquals(47, rig.rear(0, 0), 1e-9);

            connects(rig, A, tuned, ZEROS);
            assertTrue(rig.pane.restore.isEnabled());
            rig.pane.restore.doClick();
            assertEquals(50, rig.rear(1, 1), 1e-9);
        });
    }

    /**
     * [tag:ve_ecu_restart] The first bike restarted right after a Burn: whether that Burn is in its flash is told by
     * the tune it comes up with, not by the tune of the bike that is on the link next.
     */
    @Test
    void aDoubtfulBurnIsNotJudgedByAnotherBikesTune() throws Exception {
        onEdt(() -> {
            Rig rig = console(new Node(), A, tune(), OLD);
            movesItsTrims(rig);
            up(rig, 100);
            rig.pane.burn.doClick();
            ConfigurationImage burned = rig.ecu.ram.clone();
            int resets = rig.ecu.resets;
            restarts(rig);
            assertTrue(rig.pane.storedDebt.burnIsUnsure());

            connects(rig, B, tune(47), OTHER);
            connects(rig, A, burned, OLD);
            assertEquals(VeTrimDebt.Check.CLEAR, checked(rig));
            assertEquals(resets + 1, rig.ecu.resets);
        });
    }

    private static void up(Rig rig, double seconds) {
        Map<String, Double> frame = frame(METRIC, 0, 100, 1.0, 1.0);
        frame.put("TPSValue", 0.0);
        frame.put(VeLtftTrims.UPTIME, seconds);
        rig.frames(frame, VeAutotunePane.TEST_FRAME_SECONDS);
    }

    /** The live data shows a restart, and the console closes the connection. */
    private static void restarts(Rig rig) {
        rig.pane.reopenLink = () -> {
            rig.disconnect();
            return true;
        };
        up(rig, 1);
        rig.pane.refresh();
    }

    /** The first bike's save of its cleared trims got no answer before the other bike came. */
    @Test
    void aSaveOnItsWaySaysNothingOnAnotherBike() throws Exception {
        onEdt(() -> {
            Node settings = new Node();
            Rig rig = console(settings, A, tune(), OLD);
            movesItsTrims(rig);
            rig.ecu.saveAnswers = false;
            rig.pane.burn.doClick();
            assertEquals(1, rig.ecu.saves);

            connects(rig, B, tune(47), OTHER);
            rig.pane.tickDebt(rig.time + VeApplySequence.ANSWER_SECONDS + 1);
            assertEquals("", rig.pane.applyState.getText());
            assertFalse(recordOf(settings, A).saved, "its save is still to come");
        });
    }

    /**
     * [tag:ve_ecu_restart] The ECU restarted before it answered the save: it loads its old trims, so nobody waits for
     * that answer any more, and no line asks for another Burn.
     */
    @Test
    void aSaveOnItsWaySaysNothingAfterARestart() throws Exception {
        for (boolean opens : new boolean[]{true, false}) {
            onEdt(() -> {
                Rig rig = console(new Node(), A, tune(), OLD);
                movesItsTrims(rig);
                up(rig, 100);
                String moved = rig.pane.applyState.getText();
                rig.ecu.saveAnswers = false;
                rig.pane.burn.doClick();
                assertEquals(1, rig.ecu.saves);
                if (opens) {
                    restarts(rig);
                } else {
                    up(rig, 1);
                }
                rig.pane.tickDebt(rig.time + VeApplySequence.ANSWER_SECONDS + 1);
                assertEquals(moved, rig.pane.applyState.getText(), "opens " + opens);
            });
        }
    }

    /** The VE tables' bytes, in the record's order. */
    private static byte[][] ve(ConfigurationImage tune) {
        byte[][] ve = new byte[LAYOUT.length][];
        for (int t = 0; t < LAYOUT.length; t++) {
            ve[t] = Arrays.copyOfRange(tune.getContent(), LAYOUT[t][0], LAYOUT[t][0] + LAYOUT[t][1]);
        }
        return ve;
    }

    private static void tellsItsName(Rig rig, String id) {
        rig.ecu.id = id;
        rig.pane.refresh();
    }

    private static String last(List<String> notes) {
        return notes.isEmpty() ? "" : notes.get(notes.size() - 1);
    }

    @Test
    void theRecordFollowsTheEcuOverItsLinks() throws Exception {
        onEdt(() -> {
            Rig rig = console(new Node(), A, tune(), OLD);
            movesItsTrims(rig);
            rig.pane.burn.doClick();
            VeTrimDebt record = rig.pane.storedDebt;
            connects(rig, A, rig.ecu.ram.clone(), ZEROS);
            assertSame(record, rig.pane.storedDebt);
            assertEquals(VeTrimDebt.Check.NOT_BACK, checked(rig));
            VeTrimDebtCheck check = rig.pane.debtCheck;
            rig.stopped();
            rig.pane.refresh();
            assertSame(check, rig.pane.debtCheck, "once per connection");
        });
    }

    /** The tune of a new link is there before its first live data, which tells who the ECU is. */
    @Test
    void untilTheEcuToldWhoItIsNothingIsDoneWithARecord() throws Exception {
        onEdt(() -> {
            Node settings = new Node();
            Rig rig = console(settings, A, tune(), OLD);
            movesItsTrimsHalf(rig);
            int edits = rig.ecu.edits;
            int resets = rig.ecu.resets;
            Map<String, Object> stored = new HashMap<>(settings.getChild(VeTrimDebts.NODE).getChild(A).getConfig());

            connects(rig, null, rig.ecu.ram.clone(), OLD);
            assertNull(rig.pane.debtCheck);
            assertFalse(rig.pane.burn.isEnabled(), "as on the link before");
            assertFalse(rig.pane.moveTrims.isEnabled());
            rig.pane.start.doClick();
            assertFalse(rig.pane.liveActive());
            assertEquals("No live data from the ECU. Wait for live data, then start.", last(rig.notes));
            assertEquals(edits, rig.ecu.edits);
            assertEquals(resets, rig.ecu.resets);
            assertEquals(stored, settings.getChild(VeTrimDebts.NODE).getChild(A).getConfig());

            tellsItsName(rig, A);
            assertEquals(VeTrimDebt.Check.UNFINISHED, checked(rig));
            rig.pane.start.doClick();
            assertEquals(VeApplySequence.Phase.APPLIED, rig.pane.sequence.phase(), rig.notes.toString());
            assertEquals(52, rig.rear(1, 1), 1e-9);
        });
    }

    /** A Burn never waits for the ECU's name; what it says of the trims does. */
    @Test
    void aBurnBeforeTheEcuToldWhoItIsCountsForItsRecordOnly() throws Exception {
        for (String told : new String[]{A, B, null}) {
            onEdt(() -> {
                Node settings = new Node();
                Rig rig = console(settings, A, tune(), OLD);
                movesItsTrims(rig);
                ConfigurationImage moved = rig.ecu.ram.clone();
                connects(rig, null, moved, ZEROS);
                rig.pane.burn.doClick();
                assertEquals(VeAutotunePane.BURNED, rig.pane.burnState.getText());
                assertTrue(recordOf(settings, A).burned().isEmpty());
                if (told == null) {
                    // The link went before the ECU told: whose Burn it was is never known.
                    connects(rig, A, moved, ZEROS);
                } else {
                    tellsItsName(rig, told);
                }
                assertEquals(A.equals(told), recordOf(settings, A).containsTrims(ve(moved)), told);
                assertNull(recordOf(settings, B));
            });
        }
    }

    /**
     * The tab is hidden while the ECU, or another one, comes back with a moved VE, and Tuning burns it. The console
     * closes without the tab shown again, and the next key cycle brings the old trims back: they are in that VE.
     */
    @Test
    void aBurnUnderAHiddenTabCountsOnceTheEcuToldWhoItIs() throws Exception {
        for (String next : new String[]{A, B}) {
            // [tag:ve_ecu_restart] Woken by the Burn, or closed, when it only hears of it.
            for (boolean open : new boolean[]{true, false}) {
                onEdt(() -> {
                    Node settings = new Node();
                    Rig rig = console(settings, B, tune(47), OTHER);
                    movesItsTrims(rig);
                    ConfigurationImage moved = rig.ecu.ram.clone();
                    connects(rig, A, tune(), OLD);
                    movesItsTrims(rig);
                    moved = next.equals(A) ? rig.ecu.ram.clone() : moved;

                    rig.pane.displayable = () -> open;
                    rig.pane.showingChanged(false);
                    linksUnseen(rig, null, moved, ZEROS);
                    tuningBurns(rig);
                    assertEquals(open, rig.pane.timer.isRunning());
                    tellsUnseen(rig, next);
                    timerLooks(rig);
                    assertTrue(recordOf(settings, next).containsTrims(ve(moved)), next);
                    assertTrue(recordOf(settings, next.equals(A) ? B : A).burned().isEmpty());

                    rig.pane.displayabilityLost(false);
                    rig = console(settings, next, moved, next.equals(A) ? OLD : OTHER);
                    assertEquals(VeTrimDebt.Check.CLEAR, checked(rig), next);
                    assertEquals(1, rig.ecu.resets);
                });
            }
        }
    }

    /**
     * The next ECU has other firmware, and the hidden tab still works with the tables of the first one: that ECU's
     * record is taken, and the Burn entered, once the tab shows and has the tune, however early the name came.
     */
    @Test
    void aBurnUnderAHiddenTabCountsForAnEcuWithOtherFirmware() throws Exception {
        for (boolean frontFirst : new boolean[]{false, true}) {
            for (boolean told : new boolean[]{true, false}) {
                onEdt(() -> {
                    String at = "frontFirst " + frontFirst + ", told " + told;
                    Node settings = new Node();
                    IniFileModel other = VeAutotuneTestModel.otherFirmwareIni(frontFirst);
                    Rig rig = console(settings, B, tune(47), OTHER, other);
                    movesItsTrims(rig);
                    ConfigurationImage moved = rig.ecu.ram.clone();
                    byte[][] ve = ve(moved);
                    byte[][] burned = frontFirst ? new byte[][]{ve[1], ve[0]} : ve;
                    rig.pane.displayabilityLost(false);

                    rig = console(settings, A, tune(), OLD);
                    rig.pane.showingChanged(false);
                    rig.linkIni = other;
                    linksUnseen(rig, null, moved, ZEROS);
                    tuningBurns(rig);
                    if (told) {
                        tellsUnseen(rig, B);
                    }
                    assertFalse(recordOf(settings, B).containsTrims(burned), at);
                    shows(rig);
                    tellsItsName(rig, B);
                    assertTrue(recordOf(settings, B).containsTrims(burned), at);
                    connects(rig, B, moved, OTHER);
                    assertEquals(VeTrimDebt.Check.CLEAR, checked(rig), at);
                });
            }
        }
    }

    /** A tab that looks does not see the next link at once either. */
    @Test
    void aBurnCountsBeforeTheTabSawTheLink() throws Exception {
        onEdt(() -> {
            Node settings = new Node();
            Rig rig = console(settings, A, tune(), OLD);
            movesItsTrims(rig);
            ConfigurationImage moved = rig.ecu.ram.clone();
            linksUnseen(rig, null, moved, ZEROS);
            tuningBurns(rig);
            tellsUnseen(rig, A);
            assertTrue(recordOf(settings, A).containsTrims(ve(moved)));
        });
    }

    /** With another tune, live tuning ends as for any other tune, also where the name comes before the tab looks. */
    @Test
    void aTabThatLooksSeesTheTuneOfAnotherEcuFirst() throws Exception {
        onEdt(() -> {
            Rig rig = wroteLive(new ArrayList<>());
            linksUnseen(rig, B, tune(47), ZEROS);
            tellsUnseen(rig, B);
            assertTrue(rig.pane.liveActive());
            rig.pane.refresh();
            assertFalse(rig.pane.liveActive());
            assertTrue(rig.pane.liveState.getText().startsWith(VeAutotunePane.CHANGED_OUTSIDE),
                rig.pane.liveState.getText());
        });
    }

    /** The same where the ECU's record is one of an older console, without a name: it takes that first. */
    @Test
    void aBurnUnderAHiddenTabCountsForAnOldRecordToo() throws Exception {
        onEdt(() -> {
            Node settings = new Node();
            ConfigurationImage moved = movedBefore(settings, false);
            Rig rig = console(settings, B, tune(47), ZEROS);
            rig.pane.displayable = () -> true;
            rig.pane.showingChanged(false);
            linksUnseen(rig, null, moved, ZEROS);
            tuningBurns(rig);
            tellsUnseen(rig, A);
            timerLooks(rig);
            assertTrue(recordOf(settings, A).containsTrims(ve(moved)));
            rig.pane.displayabilityLost(false);
            rig = console(settings, A, moved, OLD);
            assertEquals(VeTrimDebt.Check.CLEAR, checked(rig));
        });
    }

    /**
     * [tag:ve_ecu_restart] The ECU restarted with a Burn in doubt, and before the tab saw the tune it came up with,
     * Tuning burned another VE with the trims in and changed it once more: what was burned is in the flash, not what
     * the tab finds when it shows again.
     */
    @Test
    void aBurnUnderAHiddenTabSettlesTheDoubtOfTheOneBefore() throws Exception {
        for (boolean told : new boolean[]{true, false}) {
            onEdt(() -> {
                Node settings = new Node();
                Rig rig = console(settings, A, tune(), OLD);
                movesItsTrims(rig);
                up(rig, 100);
                rig.pane.burn.doClick();
                ConfigurationImage moved = rig.ecu.ram.clone();
                restarts(rig);
                assertTrue(rig.pane.storedDebt.burnIsUnsure());

                rig.pane.showingChanged(false);
                linksUnseen(rig, null, moved, ZEROS);
                tuningEdits(rig, 53);
                byte[][] burned = ve(rig.ecu.ram);
                tuningBurns(rig);
                if (told) {
                    tellsUnseen(rig, A);
                }
                tuningEdits(rig, 54);
                shows(rig);
                tellsItsName(rig, A);
                assertTrue(recordOf(settings, A).containsTrims(burned), "told " + told);
            });
        }
    }

    /**
     * [tag:ve_ecu_restart] The Burn of a move was lost to a restart, the tab is hidden, and the tuner loads the moved
     * VE into the ECU's RAM again: its flash holds the old VE, which needs the trims that came back.
     */
    @Test
    void theMovedVeLoadedAgainUnderAHiddenTabIsNotBurned() throws Exception {
        for (boolean told : new boolean[]{true, false}) {
            onEdt(() -> {
                String at = "told " + told;
                Node settings = new Node();
                Rig rig = console(settings, A, tune(), OLD);
                movesItsTrims(rig);
                up(rig, 100);
                rig.pane.burn.doClick();
                ConfigurationImage moved = rig.ecu.ram.clone();
                restarts(rig);
                assertTrue(rig.pane.storedDebt.burnIsUnsure(), at);
                rig.pane.showingChanged(true);
                rig.pane.showingChanged(false);
                timerLooks(rig);
                assertTrue(rig.pane.timer.isRunning(), at + ", what the Burn did is not known yet");
                int resets = rig.ecu.resets;
                int saves = rig.ecu.saves;

                linksUnseen(rig, told ? A : null, tune(), OLD);
                timerLooks(rig);
                assertEquals(!told, rig.pane.timer.isRunning(), at);
                rig.ecu.working = moved.clone();
                rig.ecu.ram = moved.clone();
                rig.context.fireConfigImageChanged(rig.ecu.working);
                timerLooks(rig);
                if (!told) {
                    tellsUnseen(rig, A);
                    timerLooks(rig);
                    assertFalse(rig.pane.timer.isRunning(), at);
                }
                assertFalse(rig.pane.storedDebt.burnIsUnsure(), at);
                assertFalse(recordOf(settings, A).containsTrims(ve(moved)), at);
                shows(rig);
                rig.stopped();
                rig.pane.refresh();
                assertEquals(VeTrimDebt.Check.UNKNOWN, checked(rig), at);
                assertEquals(resets, rig.ecu.resets, at);
                assertEquals(saves, rig.ecu.saves, at);
            });
        }
    }

    /** A look of the tab's own timer: none where the hidden tab rests. */
    private static void timerLooks(Rig rig) {
        rig.time += VeAutotunePane.TEST_FRAME_SECONDS;
        if (rig.pane.timer.isRunning()) {
            rig.pane.refresh();
        }
    }

    /**
     * [tag:ve_ecu_restart] The same with the tab hidden right after the Burn, before any live data could show that
     * restart: it looks on. The next live data shows it, or the link goes first.
     */
    @Test
    void theMovedVeLoadedAgainUnderATabHiddenAtOnceIsNotBurned() throws Exception {
        for (boolean shows : new boolean[]{true, false}) {
            onEdt(() -> {
                String at = "shows " + shows;
                Node settings = new Node();
                Rig rig = console(settings, A, tune(), OLD);
                movesItsTrims(rig);
                up(rig, 100);
                rig.pane.reopenLink = () -> {
                    rig.disconnect();
                    return true;
                };
                rig.pane.burn.doClick();
                ConfigurationImage moved = rig.ecu.ram.clone();
                int resets = rig.ecu.resets;
                int saves = rig.ecu.saves;
                rig.pane.showingChanged(true);
                rig.pane.showingChanged(false);
                timerLooks(rig);
                assertTrue(rig.pane.timer.isRunning(), at + ", no live data since the Burn");
                if (shows) {
                    up(rig, 1);
                } else {
                    rig.disconnect();
                }
                timerLooks(rig);
                assertEquals(shows, rig.pane.storedDebt.burnIsUnsure());
                assertTrue(rig.pane.timer.isRunning(), at + ", the next link tells");

                linksUnseen(rig, A, tune(), OLD);
                timerLooks(rig);
                assertFalse(rig.pane.timer.isRunning(), at);
                rig.ecu.working = moved.clone();
                rig.ecu.ram = moved.clone();
                rig.context.fireConfigImageChanged(rig.ecu.working);
                timerLooks(rig);
                assertFalse(recordOf(settings, A).containsTrims(ve(moved)), at);
                shows(rig);
                rig.stopped();
                rig.pane.refresh();
                assertEquals(VeTrimDebt.Check.UNKNOWN, checked(rig), at);
                assertEquals(resets, rig.ecu.resets, at);
                assertEquals(saves, rig.ecu.saves, at);
            });
        }
    }

    /** Tuning burned the moved VE while the tab rested: it looks until live data confirms that, or shows a restart. */
    @Test
    void theMovedVeLoadedAgainAfterTuningsBurnIsNotBurned() throws Exception {
        for (boolean restarts : new boolean[]{true, false}) {
            onEdt(() -> {
                Node settings = new Node();
                Rig rig = console(settings, A, tune(), OLD);
                rig.pane.displayable = () -> true;
                movesItsTrims(rig);
                up(rig, 100);
                rig.pane.reopenLink = () -> {
                    rig.disconnect();
                    return true;
                };
                ConfigurationImage moved = rig.ecu.ram.clone();
                rig.pane.showingChanged(true);
                rig.pane.showingChanged(false);
                assertFalse(rig.pane.timer.isRunning());
                tuningBurns(rig);
                timerLooks(rig);
                assertTrue(rig.pane.timer.isRunning());
                up(rig, restarts ? 1 : 101);
                timerLooks(rig);
                assertEquals(restarts, rig.pane.timer.isRunning());
                if (restarts) {
                    linksUnseen(rig, A, tune(), OLD);
                    timerLooks(rig);
                    assertFalse(rig.pane.timer.isRunning());
                    rig.ecu.working = moved.clone();
                    rig.ecu.ram = moved.clone();
                    rig.context.fireConfigImageChanged(rig.ecu.working);
                    timerLooks(rig);
                }
                assertEquals(!restarts, recordOf(settings, A).containsTrims(ve(moved)));

                rig.pane.displayabilityLost(false);
                rig.pane.displayable = () -> false;
                tuningBurns(rig);
                assertFalse(rig.pane.timer.isRunning(), "a tab that was closed does not look");
            });
        }
    }

    /** [tag:ve_ecu_restart] Whatever comes next, a hidden tab that looks for a Burn comes to rest again. */
    @Test
    void aTabThatLooksForABurnComesToRest() throws Exception {
        for (String next : new String[]{"live data", "same tune", "no name", "other tune", "other ECU",
            "other firmware"}) {
            onEdt(() -> {
                Node settings = new Node();
                Rig rig = console(settings, A, tune(), OLD);
                movesItsTrims(rig);
                rig.pane.burn.doClick();
                ConfigurationImage moved = rig.ecu.ram.clone();
                rig.pane.showingChanged(true);
                rig.pane.showingChanged(false);
                timerLooks(rig);
                assertTrue(rig.pane.timer.isRunning(), next);
                if (next.equals("live data")) {
                    rig.stopped();
                } else {
                    rig.disconnect();
                    timerLooks(rig);
                    assertTrue(rig.pane.timer.isRunning(), next + ": the link may come back");
                    if (next.equals("other firmware")) {
                        rig.linkIni = VeAutotuneTestModel.otherFirmwareIni(false);
                    }
                    linksUnseen(rig, next.equals("no name") ? VeTrimDebts.UNNAMED : next.equals("other ECU") ? B : A,
                        next.equals("other tune") || next.equals("other firmware") ? tune(47) : moved, ZEROS);
                }
                timerLooks(rig);
                assertFalse(rig.pane.timer.isRunning(), next);
                // The tune of another ECU, or read with other firmware, says nothing of this Burn.
                assertEquals(!next.equals("other tune"), recordOf(settings, A).containsTrims(ve(moved)), next);
            });
        }
        onEdt(() -> {
            Rig rig = console(new Node(), A, tune(), ZEROS, VeAutotuneTestModel.brokenIni());
            assertTrue(rig.pane.tunesForUnitTest().isEmpty());
            rig.pane.displayable = () -> true;
            rig.pane.showingChanged(false);
            tuningBurns(rig);
            assertTrue(rig.pane.timer.isRunning());
            timerLooks(rig);
            assertFalse(rig.pane.timer.isRunning(), "without tables no live data is asked for");
        });
        onEdt(() -> {
            // A restart took the Burn back, and the next link has other firmware and has not read the tune yet.
            Rig rig = console(new Node(), A, tune(), ZEROS);
            up(rig, 100);
            rig.pane.burn.doClick();
            restarts(rig);
            rig.pane.showingChanged(true);
            rig.pane.showingChanged(false);
            assertTrue(rig.pane.timer.isRunning());
            rig.linkIni = VeAutotuneTestModel.otherFirmwareIni(false);
            linksUnseen(rig, A, tune(), ZEROS);
            rig.ecu.ram = null;
            timerLooks(rig);
            rig.ecu.ram = tune();
            timerLooks(rig);
            assertFalse(rig.pane.timer.isRunning());
        });
    }

    /**
     * [tag:ve_ecu_restart] Where the console does not open the link again, its copy of the tune is from before the
     * restart: only the next link's tune tells what the Burn did.
     */
    @Test
    void theOldTuneOnALinkThatStaysSettlesNoBurn() throws Exception {
        for (boolean landed : new boolean[]{true, false}) {
            onEdt(() -> {
                Node settings = new Node();
                Rig rig = console(settings, A, tune(), OLD);
                movesItsTrims(rig);
                up(rig, 100);
                rig.pane.burn.doClick();
                ConfigurationImage moved = rig.ecu.ram.clone();
                rig.pane.reopenLink = () -> false;
                for (double seconds : new double[]{1, 2, 3}) {
                    up(rig, seconds);
                    rig.pane.refresh();
                    assertTrue(rig.pane.storedDebt.burnIsUnsure(), "up " + seconds);
                }
                links(rig, A, landed ? moved : tune(), OLD);
                assertFalse(rig.pane.storedDebt.burnIsUnsure());
                assertEquals(landed, recordOf(settings, A).containsTrims(ve(moved)));
            });
        }
    }

    /** Another ECU with a copied tune has no locks of the first one, also where no reading has to go. */
    @Test
    void theLocksOfOneEcuAreNotShownForAnotherOne() throws Exception {
        for (boolean hides : new boolean[]{false, true}) {
            onEdt(() -> {
                Rig rig = console(new Node(), A, tune(), ZEROS);
                locks(rig);
                List<VeAutotune> tables = rig.pane.tunesForUnitTest();
                VeCellGrid grid = rig.pane.tableView.grids.get(0);
                int row = grid.table.getRowCount() - 1;
                assertEquals("Unlock", rig.pane.tableView.lockButton.getText());
                assertTrue(grid.describe(row, 1, " ").contains("ocked"), grid.describe(row, 1, " "));
                if (hides) {
                    rig.pane.showingChanged(false);
                    linksUnseen(rig, B, tune(), ZEROS);
                    shows(rig);
                } else {
                    links(rig, null, tune(), ZEROS);
                    assertTrue(isLocked(rig), "no name yet");
                    tellsItsName(rig, B);
                }
                assertEquals(tables, rig.pane.tunesForUnitTest(), "the tables stay");
                assertFalse(isLocked(rig), "hides " + hides);
                assertEquals("Lock cells", rig.pane.tableView.lockButton.getText());
                assertFalse(grid.describe(row, 1, " ").contains("ocked"), grid.describe(row, 1, " "));
                locks(rig);
                links(rig, B, tune(), ZEROS);
                assertTrue(isLocked(rig), "its own stay");
            });
        }
    }

    /**
     * [tag:ve_ecu_restart] A hidden tab looks at the next link for a Burn in doubt: the Burn landed, and the check of
     * the record clears the old trims that came back. Its answers come between two looks.
     */
    @Test
    void theCheckAHiddenTabStartedIsTakenIn() throws Exception {
        onEdt(() -> {
            Node settings = new Node();
            Rig rig = console(settings, A, tune(), OLD);
            movesItsTrims(rig);
            up(rig, 100);
            rig.pane.burn.doClick();
            ConfigurationImage moved = rig.ecu.ram.clone();
            int resets = rig.ecu.resets;
            int saves = rig.ecu.saves;
            restarts(rig);
            rig.pane.showingChanged(true);
            rig.pane.showingChanged(false);
            linksUnseen(rig, null, moved, OLD);
            timerLooks(rig);
            up(rig, 20);
            rig.ecu.holdStartRead = true;
            tellsUnseen(rig, A);
            timerLooks(rig);
            assertFalse(rig.pane.storedDebt.burnIsUnsure());
            assertTrue(rig.pane.debtCheck.busy());
            assertTrue(rig.pane.timer.isRunning());
            rig.ecu.holdStartRead = false;
            rig.ecu.heldStartRead.accept(VeApplySequenceTest.FakeEcu.copy(rig.ecu.trims));
            assertEquals(VeTrimDebt.Check.CLEAR, checked(rig));
            assertEquals(resets + 1, rig.ecu.resets);
            assertEquals(saves + 1, rig.ecu.saves);
            timerLooks(rig);
            assertTrue(recordOf(settings, A).saved);
            assertFalse(rig.pane.timer.isRunning());
        });
    }

    /**
     * [tag:ve_ecu_restart] The tuner stopped the session himself and its Burn landed. Then he moved the trims, burned
     * nothing, and the ECU restarts.
     */
    @Test
    void aRestartAfterAStoppedSessionLosesTheMoveAlone() throws Exception {
        onEdt(() -> {
            Rig rig = wroteLive(new ArrayList<>());
            rig.pane.start.doClick();
            rig.pane.tickLive(rig.time);
            ConfigurationImage burned = rig.ecu.ram.clone();
            rig.ecu.trims = VeApplySequenceTest.FakeEcu.copy(OLD);
            rig.stopped();
            rig.pane.refresh();
            up(rig, 99);
            for (int i = 0; i < 2; i++) {
                movesItsTrims(rig);
                up(rig, 100);
                restarts(rig);
                links(rig, A, burned, OLD);
                assertEquals("The ECU restarted, so it runs the burned VE and its stored learned trims again, without "
                    + "the trim move that was not burned. With the engine stopped, press Move trims or Start to finish "
                    + "the move.", rig.pane.liveState.getText());
                rig.stopped();
                rig.pane.refresh();
            }
        });
    }

    /**
     * [tag:ve_burn] The link goes while Stop's Burn still waits for the last write, and the next one leads to an ECU
     * that runs the VE the Burn is owed for: the same one, or another one with a copy of the tune.
     */
    @Test
    void aBurnOwedOverALostLinkWaitsForTheEcusName() throws Exception {
        for (boolean hides : new boolean[]{false, true}) {
            for (String told : new String[]{A, B, null}) {
                onEdt(() -> {
                    String at = "told " + told + ", hides " + hides;
                    List<ConfigurationImage> burned = new ArrayList<>();
                    Rig rig = wroteLive(burned);
                    stopsWithAWriteOut(rig);
                    if (hides) {
                        rig.pane.showingChanged(false);
                    }
                    assertEquals(0, burned.size(), at);

                    links(rig, null, rig.ecu.working.clone(), ZEROS);
                    waits(rig, VeAutotunePane.BURN_WAITS_SECONDS - 0.2);
                    assertEquals(0, burned.size(), at);
                    if (told != null) {
                        tellsItsName(rig, told);
                        assertEquals(told.equals(A) ? 1 : 0, burned.size(), at);
                    }
                    waits(rig, 1);
                    assertEquals(B.equals(told) ? 0 : 1, burned.size(), at);
                });
            }
        }
    }

    /** A live session on {@link #A} that changed cells, on a console whose Burns come here. */
    private static Rig wroteLive(List<ConfigurationImage> burned) throws IniParsingException {
        Rig rig = console(new Node(), A, tune(), ZEROS);
        rig.ecu.burner = image -> {
            burned.add(image);
            rig.context.publishTuneBurn(image.clone());
        };
        Map<String, Double> lean = frame(METRIC, 2000, 50, 1.08, 1.08);
        rig.frames(lean, 1);
        rig.pane.start.doClick();
        assertTrue(rig.pane.liveActive(), rig.notes.toString());
        rig.frames(lean, 12);
        assertTrue(rig.rear(1, 1) > 53);
        rig.pane.refresh();
        return rig;
    }

    /** Live tuning stops with a write on its way, which its Burn waits for. */
    private static void stopsWithAWriteOut(Rig rig) {
        rig.ecu.upload = false;
        for (int i = 0; i < 120 && !rig.pane.writer.inFlight(); i++) {
            rig.frames(frame(METRIC, 3000, 70, 1.08, 1.08), VeAutotunePane.TEST_FRAME_SECONDS);
        }
        assertTrue(rig.pane.writer.inFlight());
        rig.pane.start.doClick();
        assertFalse(rig.pane.liveActive());
        rig.ecu.upload = true;
    }

    /** The refresh timer goes on, without live data. */
    private static void waits(Rig rig, double seconds) {
        for (double t = 0; t < seconds - 1e-9; t += VeAutotunePane.TEST_FRAME_SECONDS) {
            rig.time += VeAutotunePane.TEST_FRAME_SECONDS;
            rig.pane.refresh();
        }
    }

    /** Readings that take fuel out of this cell of the first ECU; nothing is written yet. */
    private static Rig previewed(String id) throws IniParsingException {
        Rig rig = console(new Node(), id, tune(), ZEROS);
        locks(rig);
        rides(rig);
        return rig;
    }

    private static void rides(Rig rig) {
        rig.pane.collect.setSelected(true);
        rig.frames(frame(METRIC, 2000, 50, 0.9, 0.9), 12);
        rig.pane.collect.setSelected(false);
        assertTrue(hasReadings(rig));
    }

    private static boolean hasReadings(Rig rig) {
        return rig.pane.tunesForUnitTest().get(0).seconds(1, 1) > 5;
    }

    private static void locks(Rig rig) {
        JTable grid = rig.pane.tableView.grids.get(0).table;
        grid.changeSelection(grid.getRowCount() - 1, 1, false, false);
        rig.pane.tableView.lock.actionPerformed(null);
        assertTrue(isLocked(rig));
    }

    private static boolean isLocked(Rig rig) {
        return rig.pane.tunesForUnitTest().get(0).isLocked(0, 0);
    }

    private static String dataLine(Rig rig) {
        return VeWordingTest.unstamped(rig.pane.dataState.getText());
    }

    /** One ECU keeps its readings and locks over every link, whoever looks and however late it tells its name. */
    @Test
    void oneEcuKeepsItsReadingsOverItsLinks() throws Exception {
        for (String id : new String[]{A, VeTrimDebts.UNNAMED}) {
            onEdt(() -> {
                Rig rig = previewed(id);
                for (boolean hides : new boolean[]{false, true, true, false}) {
                    for (boolean late : new boolean[]{false, true}) {
                        if (hides) {
                            rig.pane.showingChanged(false);
                            linksUnseen(rig, late ? null : id, tune(), ZEROS);
                            shows(rig);
                        } else {
                            links(rig, late ? null : id, tune(), ZEROS);
                        }
                        tellsItsName(rig, id);
                        rig.stopped();
                        rig.pane.refresh();
                        assertTrue(hasReadings(rig), id + ", hides " + hides + ", late " + late);
                        assertTrue(isLocked(rig));
                        assertFalse(dataLine(rig).contains("cleared"), dataLine(rig));
                    }
                }
            });
        }
    }

    /** Where one of the two tells no name, nothing says that they are two. */
    @Test
    void readingsStayWhereOneSideHasNoName() throws Exception {
        for (String[] ids : new String[][]{{VeTrimDebts.UNNAMED, A}, {A, VeTrimDebts.UNNAMED}}) {
            onEdt(() -> {
                Rig rig = previewed(ids[0]);
                links(rig, ids[1], tune(), ZEROS);
                rig.pane.refresh();
                assertTrue(hasReadings(rig), Arrays.toString(ids));
                assertTrue(isLocked(rig));
            });
        }
        onEdt(() -> {
            Rig rig = previewed(A);
            links(rig, VeTrimDebts.UNNAMED, tune(), ZEROS);
            links(rig, B, tune(), ZEROS);
            assertFalse(hasReadings(rig), "the one before it that has a name is another one");

            rig = previewed(A);
            connects(rig, VeTrimDebts.UNNAMED, tune(47), ZEROS);
            assertFalse(hasReadings(rig), "another tune");
            rides(rig);
            links(rig, B, tune(47), ZEROS);
            assertTrue(hasReadings(rig), "these are from an ECU without a name");
        });
    }

    /** An Apply or a move that is on its way works with the first ECU's tables: they stay until it has ended. */
    @Test
    void nothingGoesWhileAMoveStillRuns() throws Exception {
        onEdt(() -> {
            Rig rig = console(new Node(), A, tune(), OLD);
            rig.ecu.holdStartRead = true;
            rig.pane.moveTrims.doClick();
            rig.ecu.heldStartRead.accept(VeApplySequenceTest.FakeEcu.copy(OLD));
            links(rig, null, rig.ecu.working.clone(), ZEROS);
            // The move's own timer has not looked since.
            VeAutotuneTestModel.collect(rig.pane, frame(METRIC, 2000, 50, 0.9, 0.9), 100);
            List<VeAutotune> tables = rig.pane.tunesForUnitTest();
            tellsItsName(rig, B);
            assertTrue(rig.pane.sequence.busy(), rig.notes.toString());
            assertTrue(hasReadings(rig));
            assertEquals(tables, rig.pane.tunesForUnitTest());
            rig.pane.tickApply(rig.time);
            assertFalse(rig.pane.sequence.busy());
            rig.pane.refresh();
            assertFalse(hasReadings(rig));
            assertEquals(VeAutotunePane.ANOTHER_ECU_DATA, dataLine(rig));
        });
    }

    /** Another ECU with another tune is ridden before it told its name: by then the readings are its own. */
    @Test
    void theReadingsTakenBeforeTheNameStay() throws Exception {
        onEdt(() -> {
            Rig rig = previewed(A);
            links(rig, null, tune(47), ZEROS);
            assertFalse(hasReadings(rig));
            locks(rig);
            rides(rig);
            tellsItsName(rig, B);
            assertTrue(hasReadings(rig));
            assertTrue(isLocked(rig));
            links(rig, A, tune(47), ZEROS);
            assertFalse(hasReadings(rig), "and now they are known to be");
        });
    }

    /** The console just started, and the first live data comes in before the ECU's name. */
    @Test
    void theFirstNameClearsNothing() throws Exception {
        onEdt(() -> {
            Rig rig = new Rig(VeAutotuneTestModel.ini(), tune(), VeApplySequenceTest.FakeEcu.copy(ZEROS), new Node());
            links(rig, null, tune(), ZEROS);
            rides(rig);
            tellsItsName(rig, A);
            assertTrue(hasReadings(rig));
            assertEquals("", rig.pane.dataState.getText());
        });
    }

    /** The second ECU runs the same tune, and never ran in the cell where the first one was rich. */
    @Test
    void theReadingsOfOneEcuAreNotForAnotherOne() throws Exception {
        for (boolean hides : new boolean[]{false, true}) {
            onEdt(() -> {
                Rig rig = previewed(A);
                if (hides) {
                    rig.pane.showingChanged(false);
                    linksUnseen(rig, B, tune(), ZEROS);
                    shows(rig);
                } else {
                    links(rig, null, tune(), ZEROS);
                    tellsItsName(rig, B);
                }
                assertFalse(hasReadings(rig), "hides " + hides);
                assertFalse(isLocked(rig));
                assertEquals(VeAutotunePane.ANOTHER_ECU_DATA, dataLine(rig));
                Map<String, Double> idle = frame(METRIC, 1000, 30, 1, 1);
                rig.frames(idle, 1);
                rig.pane.start.doClick();
                assertTrue(rig.pane.liveActive(), rig.notes.toString());
                rig.frames(idle, 5);
                assertEquals(50, rig.rear(1, 1), 1e-9);
            });
        }
    }

    /** The second ECU came after a restart of the first one, with the VE that was burned in it. */
    @Test
    void aRestartOfTheFirstEcuDoesNotKeepItsReadingsForTheSecond() throws Exception {
        for (boolean late : new boolean[]{false, true}) {
            onEdt(() -> {
                Rig rig = wroteLive(new ArrayList<>());
                rig.ecu.burner = image -> { };
                rig.pane.start.doClick();
                rig.pane.tickLive(rig.time);
                locks(rig);
                rides(rig);
                up(rig, 100);
                restarts(rig);
                rig.pane.showingChanged(false);
                linksUnseen(rig, null, tune(47), ZEROS);
                if (!late) {
                    tellsUnseen(rig, B);
                }
                shows(rig);
                assertEquals(late, isLocked(rig), "a restart keeps them until the ECU tells its name");
                assertEquals(late, rig.pane.liveState.getText().startsWith("The ECU restarted"),
                    rig.pane.liveState.getText());
                tellsItsName(rig, B);
                assertEquals(late ? VeAutotunePane.ANOTHER_ECU_DATA
                    : "Collected data cleared: connected to an ECU with another tune.", dataLine(rig));
                assertFalse(hasReadings(rig), "late " + late);
                assertFalse(isLocked(rig));
            });
        }
    }

    /** What the tab says of a damaged record is worth more than that the readings are gone. */
    @Test
    void theWarningOfADamagedRecordStaysWhereTheReadingsGo() throws Exception {
        onEdt(() -> {
            Node settings = new Node();
            settings.getChild(VeTrimDebts.NODE).getChild(B).setProperty("version", "?");
            Rig rig = console(settings, A, tune(), ZEROS);
            rides(rig);
            links(rig, null, tune(), ZEROS);
            tellsItsName(rig, B);
            assertFalse(hasReadings(rig));
            assertTrue(dataLine(rig).startsWith("A saved note about the ECU's learned trims could not be read."),
                dataLine(rig));
        });
    }

    /** Live tuning ends on the other ECU: the line of live tuning says why, the line of the data that it is gone. */
    @Test
    void theEndOfTheSessionIsSaidWhereItsReadingsGo() throws Exception {
        onEdt(() -> {
            Rig rig = wroteLive(new ArrayList<>());
            links(rig, null, rig.ecu.ram.clone(), ZEROS);
            assertTrue(rig.pane.liveActive());
            tellsItsName(rig, B);
            rig.stopped();
            rig.pane.refresh();
            assertFalse(rig.pane.liveActive());
            assertTrue(rig.pane.liveState.getText().startsWith("Live tuning stopped: another ECU is connected."),
                rig.pane.liveState.getText());
            assertFalse(hasReadings(rig));
            assertEquals(VeAutotunePane.ANOTHER_ECU_DATA, dataLine(rig));
        });
    }

    /** [tag:ve_burn] Only a Burn that is owed over a lost link waits for the name, and the button's goes before it. */
    @Test
    void aBurnAskedForOnThisLinkDoesNotWaitForTheEcusName() throws Exception {
        for (boolean owed : new boolean[]{false, true}) {
            onEdt(() -> {
                List<ConfigurationImage> burned = new ArrayList<>();
                Rig rig = wroteLive(burned);
                if (owed) {
                    stopsWithAWriteOut(rig);
                }
                links(rig, null, rig.ecu.working.clone(), ZEROS);
                assertEquals(0, burned.size());
                if (owed) {
                    rig.pane.burn.doClick();
                } else {
                    rig.pane.start.doClick();
                    assertFalse(rig.pane.liveActive());
                }
                rig.pane.tickLive(rig.time);
                assertEquals(1, burned.size(), "owed " + owed);
                tellsItsName(rig, A);
                waits(rig, VeAutotunePane.BURN_WAITS_SECONDS + 0.2);
                assertEquals(1, burned.size(), "owed " + owed);
            });
        }
    }

    /** The preview is of this ECU, and the link was lost between it and Apply, which would move the trims too. */
    @Test
    void applyMovesNoTrimsBeforeTheEcuToldWhoItIs() throws Exception {
        onEdt(() -> {
            Rig rig = console(new Node(), A, tune(), OLD);
            rig.pane.chooser = (parent, initial, planFor) -> initial;
            rig.pane.preview.doClick();
            rig.frames(frame(METRIC, 2000, 50, 1.08, 1.08), 12);
            rig.pane.preview.doClick();
            connects(rig, null, tune(), OLD);
            int edits = rig.ecu.edits;
            rig.pane.apply.doClick();
            assertEquals(VeAutotunePane.NO_LIVE_DATA, rig.pane.applyState.getText());
            assertEquals(edits, rig.ecu.edits);
            assertEquals(0, rig.ecu.resets);

            tellsItsName(rig, A);
            rig.pane.apply.doClick();
            assertEquals(VeApplySequence.Phase.APPLIED, rig.pane.sequence.phase(), rig.notes.toString());
            assertEquals(1, rig.ecu.resets);
        });
    }

    /** The button is still on from the look before the other bike's link. */
    @Test
    void restorePressedRightAfterAnotherBikeCameDoesNothing() throws Exception {
        onEdt(() -> {
            Rig rig = new Rig(VeAutotuneTestModel.ini(), VeAutotuneTestModel.image(METRIC), null);
            rig.ecu.id = A;
            rig.pane.refresh();
            Map<String, Double> lean = frame(METRIC, 2000, 50, 1.08, 1.08);
            rig.frames(lean, 1);
            rig.pane.start.doClick();
            rig.frames(lean, 12);
            rig.pane.start.doClick();
            rig.stopped();
            assertTrue(rig.pane.restore.isEnabled());
            linksUnseen(rig, B, rig.ecu.ram.clone(), ZEROS);
            int edits = rig.ecu.edits;
            assertTrue(rig.pane.restore.isEnabled());
            rig.pane.restore.doClick();
            assertEquals(edits, rig.ecu.edits);
            rig.pane.refresh();
            assertFalse(rig.pane.restore.isEnabled());
        });
    }

    /** The move's last answer came right before the other bike, and no look at it in between. */
    @Test
    void aMoveThatEndedUnseenIsEnteredForItsOwnBike() throws Exception {
        onEdt(() -> {
            Node settings = new Node();
            Rig rig = console(settings, B, tune(47), OTHER);
            movesItsTrims(rig);
            rig.pane.storedDebt.moving = true;
            new VeTrimDebts(settings).save(rig.pane.storedDebt);
            ConfigurationImage half = rig.ecu.ram.clone();

            connects(rig, A, tune(), OLD);
            rig.ecu.holdStartRead = true;
            rig.pane.moveTrims.doClick();
            for (Consumer<double[][][]> read; (read = rig.ecu.heldStartRead) != null; ) {
                rig.ecu.heldStartRead = null;
                read.accept(VeApplySequenceTest.FakeEcu.copy(rig.ecu.trims));
            }
            rig.ecu.holdStartRead = false;
            assertEquals(VeApplySequence.Phase.APPLIED, rig.pane.sequence.phase(), rig.notes.toString());
            assertTrue(recordOf(settings, A).moving, "nobody looked");

            links(rig, B, half, ZEROS);
            rig.pane.tickApply(rig.time);
            assertFalse(recordOf(settings, A).moving);
            assertTrue(recordOf(settings, B).moving);
        });
    }

    /**
     * [tag:ve_restore_after_move] The link stays without a name for longer than a look may take, and the tune changed
     * meanwhile: nobody saw where its VE came from.
     */
    @Test
    void whatTheTuneDidBeforeTheEcuToldWhoItIsWasNotWatched() throws Exception {
        for (double seconds : new double[]{0.5, 2}) {
            onEdt(() -> {
                Rig rig = console(new Node(), A, tune(), OLD);
                movesItsTrims(rig);
                VeTrimDebt record = rig.pane.storedDebt;
                record.belongTo(ve(rig.ecu.ram));
                links(rig, null, rig.ecu.ram.clone(), ZEROS);
                waits(rig, seconds / 2);
                scales(rig, 1.1);
                waits(rig, seconds / 2);
                tellsItsName(rig, A);
                assertEquals(seconds > 1, record.unburned(), seconds + " s");
            });
        }
    }

    /** A hand edit of the whole VE, sent to the ECU at once. */
    private static void scales(Rig rig, double factor) {
        for (int[] table : LAYOUT) {
            for (int at = table[0]; at < table[0] + table[1]; at += 2) {
                short ve = rig.ecu.ram.getByteBuffer(at, 2).getShort();
                rig.ecu.ram.getByteBuffer(at, 2).putShort((short) Math.round(ve * factor));
            }
        }
        rig.ecu.working = rig.ecu.ram.clone();
        rig.context.fireConfigImageChanged(rig.ecu.working);
    }

    /**
     * [tag:ve_restore_after_move] Restore's write was on its way when the link was lost, and the next ECU runs just
     * that VE: what Restore does to the first one's record it does not do to this one's.
     */
    @Test
    void aRestoreOnItsWaySaysNothingOfAnotherBikesTrims() throws Exception, IniParsingException {
        for (boolean late : new boolean[]{false, true}) {
            VeStartFuelRide.on(VeStartFuelRide.trims(8), ride -> {
                Rig rig = ride.rig;
                rig.ecu.id = A;
                rig.pane.refresh();
                ride.session();
                ride.apply();
                VeTrimDebt own = VeTrimDebt.load(ride.settings.getChild(VeTrimDebts.NODE).getChild(A));
                own.ecu = B;
                new VeTrimDebts(ride.settings).save(own);
                Map<String, Object> before = new HashMap<>(
                    ride.settings.getChild(VeTrimDebts.NODE).getChild(B).getConfig());
                rig.ecu.upload = false;
                ride.pressRestore();
                assertEquals(VeLiveWriter.State.RESTORING, rig.pane.writer.state());
                rig.ecu.upload = true;

                // No live data yet: the record's check waits for it.
                links(rig, late ? null : B, rig.ecu.working.clone(), ZEROS);
                tellsItsName(rig, B);
                assertEquals(VeLiveWriter.State.RESTORED, rig.pane.writer.state());
                assertEquals(before, ride.settings.getChild(VeTrimDebts.NODE).getChild(B).getConfig(), "late " + late);
            });
        }
    }

    /**
     * [tag:ve_ecu_restart] On a link the console does not open again the ECU restarted after the Burn, before it told
     * who it is: it may have burned the VE it came up with.
     */
    @Test
    void aBurnBeforeTheRestartOfAnEcuWithoutANameYetIsNotEntered() throws Exception {
        onEdt(() -> {
            Node settings = new Node();
            Rig rig = console(settings, A, tune(), OLD);
            movesItsTrims(rig);
            ConfigurationImage moved = rig.ecu.ram.clone();
            connects(rig, null, moved, ZEROS);
            rig.pane.reopenLink = () -> false;
            up(rig, 100);
            rig.pane.burn.doClick();
            up(rig, 1);
            tellsItsName(rig, A);
            assertFalse(recordOf(settings, A).containsTrims(ve(moved)));
        });
    }

    /**
     * [tag:ve_ecu_restart] The Burn of a move and the save of the cleared trims were answered by an ECU that just
     * restarted: once that shows, nothing says that both were done.
     */
    @Test
    void theWordOfTheRestartedEcuOnTheSaveIsTakenBack() throws Exception {
        for (boolean opens : new boolean[]{true, false}) {
            onEdt(() -> {
                Rig rig = console(new Node(), A, tune(), OLD);
                movesItsTrims(rig);
                up(rig, 100);
                rig.pane.burn.doClick();
                assertEquals(VeAutotunePane.SAVED, rig.pane.applyState.getText());
                if (opens) {
                    restarts(rig);
                } else {
                    rig.pane.reopenLink = () -> false;
                    up(rig, 1);
                    rig.pane.refresh();
                }
                assertFalse(rig.pane.storedDebt.saved);
                assertEquals("", rig.pane.applyState.getText(), "opens " + opens);
                if (opens) {
                    connects(rig, A, tune(), OLD);
                    assertEquals(VeTrimDebtCheck.BELONG, rig.pane.applyState.getText());
                }
            });
        }
    }

    /**
     * [tag:ve_ecu_restart] The tune an ECU came up with tells what became of the Burns in doubt. It is read before the
     * ECU tells who it is: it is kept for that, and the line on the lost move is right at once.
     */
    @Test
    void theTuneAfterARestartSettlesADoubtOnceTheEcuToldWhoItIs() throws Exception {
        for (boolean landed : new boolean[]{true, false}) {
            onEdt(() -> {
                Node settings = new Node();
                Rig rig = console(settings, A, tune(), OLD);
                movesItsTrims(rig);
                up(rig, 100);
                rig.pane.start.doClick();
                assertTrue(rig.pane.liveActive(), rig.notes.toString());
                rig.pane.refresh();
                rig.pane.burn.doClick();
                ConfigurationImage burned = rig.ecu.ram.clone();
                restarts(rig);
                assertTrue(rig.pane.storedDebt.burnIsUnsure());

                links(rig, null, landed ? burned : tune(), OLD);
                assertTrue(rig.pane.storedDebt.burnIsUnsure(), "no one says yet that it is the same ECU");
                assertEquals(!landed, rig.pane.liveState.getText().startsWith(VeAutotunePane.RESTARTED_MOVE),
                    rig.pane.liveState.getText());
                tellsItsName(rig, A);
                assertFalse(rig.pane.storedDebt.burnIsUnsure());
                assertEquals(landed, rig.pane.storedDebt.containsTrims(ve(burned)));
                VeTrimDebt saved = recordOf(settings, A);
                assertEquals(landed, saved.containsTrims(ve(burned)));
                assertEquals(landed ? 1 : 0, saved.burned().size(), "only the VE that was read");
            });
        }
    }

    /**
     * [tag:ve_ecu_restart] The ECU on the link after a restart told already that it is another one: nothing of the
     * first one's data and locks stays for it, also where only VE cells differ.
     */
    @Test
    void theDataOfARestartedEcuIsNotKeptForAnotherOne() throws Exception {
        for (String next : new String[]{A, B}) {
            onEdt(() -> {
                Rig rig = console(new Node(), A, tune(), ZEROS);
                rig.pane.collect.setSelected(true);
                JTable grid = rig.pane.tableView.grids.get(0).table;
                grid.changeSelection(grid.getRowCount() - 1, 1, false, false);
                rig.pane.tableView.lock.actionPerformed(null);
                Map<String, Double> lean = frame(METRIC, 2000, 50, 1.08, 1.08);
                lean.put(VeLtftTrims.UPTIME, 100.0);
                rig.frames(lean, 5);
                restarts(rig);
                links(rig, next, tune(47), ZEROS);
                assertEquals(A.equals(next), rig.pane.tunesForUnitTest().get(0).isLocked(0, 0), "locked on " + next);
                String text = VeWordingTest.unstamped(rig.pane.dataState.getText());
                assertEquals(A.equals(next) ? VeAutotunePane.RESTARTED_VE_DATA
                    : "Collected data cleared: connected to an ECU with another tune.", text);
            });
        }
    }

    /** Live tuning's writes stay in memory until its end: here another bike's connection ends it. */
    @Test
    void whatLiveTuningWroteStaysWithItsBike() throws Exception {
        onEdt(() -> {
            Node settings = new Node();
            Rig rig = console(settings, A, tune(), OLD);
            movesItsTrims(rig);
            Map<String, Double> lean = frame(METRIC, 2000, 50, 1.08, 1.08);
            rig.frames(lean, 1);
            rig.pane.start.doClick();
            assertTrue(rig.pane.liveActive(), rig.notes.toString());
            rig.frames(lean, 12);
            byte[][] written = ve(rig.ecu.ram);
            assertTrue(rig.rear(1, 1) > 53);
            assertNull(recordOf(settings, A).writtenVe(), "in memory only");

            connects(rig, B, tune(47), OTHER);
            assertFalse(rig.pane.liveActive());
            assertArrayEquals(written, recordOf(settings, A).writtenVe());
            assertNull(recordOf(settings, B));
            assertNull(rig.pane.storedDebt);
        });
    }

    /** A session goes on over a new link where the ECU runs the same tune, but not on another ECU. */
    @Test
    void liveTuningEndsOnAnotherBikeWithTheSameTune() throws Exception {
        onEdt(() -> {
            Rig rig = console(new Node(), A, tune(), ZEROS);
            rig.pane.start.doClick();
            assertTrue(rig.pane.liveActive(), rig.notes.toString());
            connects(rig, null, tune(), ZEROS);
            assertTrue(rig.pane.liveActive(), "nothing says that it is another one");
            tellsItsName(rig, A);
            assertTrue(rig.pane.liveActive());

            connects(rig, null, tune(), ZEROS);
            assertTrue(rig.pane.liveActive());
            tellsItsName(rig, B);
            assertFalse(rig.pane.liveActive());
            assertFalse(rig.pane.collect.isSelected());
            assertTrue(rig.pane.liveState.getText().startsWith("Live tuning stopped: another ECU is connected."),
                rig.pane.liveState.getText());
            assertFalse(rig.pane.restore.isEnabled());
            rig.pane.start.doClick();
            assertTrue(rig.pane.liveActive(), rig.notes.toString());
        });
    }

    @Test
    void aLateAnswerOfTheFirstBikesCheckDoesNothingToTheSecond() throws Exception {
        onEdt(() -> {
            Rig rig = console(new Node(), A, tune(), OLD);
            movesItsTrims(rig);
            rig.pane.burn.doClick();
            ConfigurationImage burned = rig.ecu.ram.clone();
            int resets = rig.ecu.resets;
            int saves = rig.ecu.saves;
            rig.ecu.holdStartRead = true;
            connects(rig, A, burned, OLD);
            VeTrimDebtCheck check = rig.pane.debtCheck;
            assertTrue(check.busy());
            rig.ecu.holdStartRead = false;
            Consumer<double[][][]> late = rig.ecu.heldStartRead;

            connects(rig, B, tune(47), OTHER);
            assertFalse(check.busy(), "it is over before its answer comes");
            late.accept(VeApplySequenceTest.FakeEcu.copy(OLD));
            rig.pane.refresh();
            assertEquals(resets, rig.ecu.resets);
            assertEquals(saves, rig.ecu.saves);
            assertEquals("", rig.pane.applyState.getText());
            assertNull(rig.pane.debtCheck);
        });
    }

    /** The first bike's move is done, and its sequence is still the last one when the other's record is in hand. */
    @Test
    void aMoveDoneOnOneBikeDoesNotFinishTheOthers() throws Exception {
        onEdt(() -> {
            Node settings = new Node();
            Rig rig = console(settings, B, tune(47), OLD);
            movesItsTrimsHalf(rig);
            ConfigurationImage half = rig.ecu.ram.clone();
            connects(rig, A, tune(), OTHER);
            movesItsTrims(rig);
            assertFalse(recordOf(settings, A).moving);

            connects(rig, B, half, OLD);
            rig.pane.tickApply(rig.time);
            assertTrue(rig.pane.storedDebt.moving);
            assertTrue(recordOf(settings, B).moving);
            assertEquals(VeTrimDebt.Check.UNFINISHED, checked(rig));
        });
    }

    /** One ECU's record that cannot be read is dropped when that ECU is on the link, and no other. */
    @Test
    void aDamagedRecordIsItsEcusAlone() throws Exception {
        onEdt(() -> {
            Node settings = new Node();
            Rig rig = console(settings, A, tune(), OLD);
            movesItsTrims(rig);
            settings.getChild(VeTrimDebts.NODE).getChild(B).setProperty("version", "?");
            String damaged = "A saved note about the ECU's learned trims could not be read.";

            rig = console(settings, A, rig.ecu.ram.clone(), ZEROS);
            assertFalse(rig.pane.dataState.getText().contains(damaged));
            assertNotNull(rig.pane.storedDebt);
            connects(rig, B, tune(47), ZEROS);
            assertTrue(rig.pane.dataState.getText().contains(damaged), rig.pane.dataState.getText());
            assertFalse(new VeTrimDebts(settings).damaged(B));
            assertNotNull(recordOf(settings, A));
        });
    }

    /** The record that names no ECU cannot be read: it is dropped as the console starts, before any table is there. */
    @Test
    void aDamagedRecordWithoutAnEcusNameIsSaidOnce() throws Exception {
        for (String id : new String[]{VeTrimDebts.UNNAMED, A}) {
            onEdt(() -> {
                Node settings = new Node();
                settings.getChild(VeTrimDebt.NODE).setProperty("version", 99);
                Rig rig = console(settings, id, tune(), ZEROS);
                assertEquals("A saved note about the ECU's learned trims could not be read. If an Apply moved them "
                    + "into the VE before, check the trims in Tuning before running the engine under load.",
                    rig.pane.dataState.getText(), id);
                assertTrue(unnamed(settings).isEmpty(), id);
                rides(rig);
                rig.pane.start.doClick();
                assertEquals("", rig.pane.dataState.getText(), id);

                rig = console(settings, id, tune(), ZEROS);
                assertEquals("", rig.pane.dataState.getText(), id);
            });
        }
    }

    /** What an older console left: a move of {@link #OLD} on an ECU whose name it did not ask for. */
    private static ConfigurationImage movedBefore(Node settings, boolean burns) throws IniParsingException {
        Rig rig = console(settings, VeTrimDebts.UNNAMED, tune(), OLD);
        movesItsTrims(rig);
        if (burns) {
            rig.pane.burn.doClick();
        }
        assertEquals(burns, rig.pane.storedDebt.owesNothing());
        return rig.ecu.ram.clone();
    }

    private static Map<String, Object> unnamed(Node settings) {
        return new HashMap<>(settings.getChild(VeTrimDebt.NODE).getConfig());
    }

    @Test
    void anOldRecordMovesToTheEcuThatHoldsItsTrims() throws Exception {
        onEdt(() -> {
            Node settings = new Node();
            ConfigurationImage burned = movedBefore(settings, true);
            Rig rig = console(settings, A, burned, OLD);
            assertEquals(VeTrimDebt.Check.CLEAR, checked(rig));
            assertEquals(1, rig.ecu.resets);
            assertEquals(1, rig.ecu.saves);
            assertTrue(unnamed(settings).isEmpty());
            assertTrue(recordOf(settings, A).saved);
            assertTrue(recordOf(settings, A).copiedTo.isEmpty());
        });
    }

    /** The finished tune of the first bike was loaded into the second, which is on the link first. */
    @Test
    void anEcuThatOnlyRunsTheMovedVeTakesACopyAndLeavesTheRecordToTheOneWithTheTrims() throws Exception {
        onEdt(() -> {
            Node settings = new Node();
            ConfigurationImage burned = movedBefore(settings, true);
            Map<String, Object> old = unnamed(settings);
            Rig rig = console(settings, B, burned, ZEROS);
            assertEquals(VeTrimDebt.Check.NOT_BACK, checked(rig));
            assertNotNull(recordOf(settings, B));
            Map<String, Object> left = unnamed(settings);
            assertEquals(B, left.remove("copied_to"));
            assertEquals(old, left);

            connects(rig, A, burned, OLD);
            assertEquals(VeTrimDebt.Check.CLEAR, checked(rig));
            assertEquals(1, rig.ecu.resets);
            assertTrue(unnamed(settings).isEmpty());
            assertNotNull(recordOf(settings, A));
            assertNotNull(recordOf(settings, B));
        });
    }

    /** A copy that is settled is not taken again, and its original goes once the trims show whose it is. */
    @Test
    void anEcuTakesOneCopyOnly() throws Exception {
        onEdt(() -> {
            Node settings = new Node();
            ConfigurationImage burned = movedBefore(settings, true);
            console(settings, A, burned, ZEROS);
            assertTrue(new VeTrimDebts(settings).clear(A));
            Rig rig = console(settings, A, burned, ZEROS);
            assertNull(recordOf(settings, A));
            assertNull(rig.pane.debtCheck);
            assertFalse(unnamed(settings).isEmpty());

            connects(rig, A, burned, OLD);
            assertEquals(VeTrimDebt.Check.CLEAR, checked(rig));
            assertTrue(unnamed(settings).isEmpty());
        });
    }

    /** Its own copy tells the same as the original: that one stays, with what it learned since. */
    @Test
    void anOwnRecordThatTellsTheSameStays() throws Exception {
        onEdt(() -> {
            Node settings = new Node();
            ConfigurationImage burned = movedBefore(settings, true);
            Rig rig = console(settings, A, burned, ZEROS);
            VeTrimDebt own = rig.pane.storedDebt;
            connects(rig, A, burned, OLD);
            assertSame(own, rig.pane.storedDebt);
            assertEquals(VeTrimDebt.Check.CLEAR, checked(rig));
            assertTrue(unnamed(settings).isEmpty());
        });
    }

    @Test
    void anOldRecordStaysWhereItIsWithoutProof() throws Exception {
        ConfigurationImage[] tunes = {tune(47), tune()};
        double[][][][] trims = {ZEROS, OTHER};
        for (int i = 0; i < tunes.length; i++) {
            int at = i;
            onEdt(() -> {
                Node settings = new Node();
                movedBefore(settings, false);
                Map<String, Object> old = unnamed(settings);
                Rig rig = console(settings, A, tunes[at], trims[at]);
                assertNull(rig.pane.debtCheck);
                assertEquals("", rig.pane.applyState.getText());
                assertTrue(rig.pane.burn.isEnabled());
                rig.pane.burn.doClick();
                assertEquals(old, unnamed(settings));
                assertNull(recordOf(settings, A));
            });
        }
    }

    /**
     * The starting VE without trims is what a move that was never burned leaves after a key cycle, and what every new
     * bike with that tune has: only the first is a reason to take the record.
     */
    @Test
    void theStartingTuneWithoutTrimsTellsOnlyOfAMoveThatWasNotBurned() throws Exception {
        for (boolean burns : new boolean[]{true, false}) {
            onEdt(() -> {
                Node settings = new Node();
                movedBefore(settings, burns);
                Rig rig = console(settings, A, tune(), ZEROS);
                assertEquals(burns ? null : VeTrimDebt.Check.LOST, checked(rig));
                assertEquals(burns, recordOf(settings, A) == null);
                rig.pane.start.doClick();
                assertTrue(rig.pane.liveActive(), rig.notes.toString());
                assertEquals(burns ? 50 : 52, rig.rear(1, 1), 1e-9);
            });
        }
    }

    /** What an own record still owes is not lost to an old one that only the VE speaks for. */
    @Test
    void anOwnRecordIsReplacedOnlyOnceItOwesNothing() throws Exception {
        for (boolean owes : new boolean[]{true, false}) {
            onEdt(() -> {
                Node settings = new Node();
                ConfigurationImage burned = movedBefore(settings, true);
                Map<String, Object> old = unnamed(settings);
                Rig rig = console(settings, A, tune(47), OTHER);
                movesItsTrims(rig);
                if (!owes) {
                    rig.pane.burn.doClick();
                    // The next live data confirms the Burn.
                    rig.stopped();
                }
                assertEquals(!owes, rig.pane.storedDebt.owesNothing());
                connects(rig, A, burned, ZEROS);
                assertEquals((owes ? OTHER : OLD)[0][0][0], recordOf(settings, A).flashTrims[0][0][0], 1e-6);
                assertEquals(owes, old.equals(unnamed(settings)));
            });
        }
    }

    /** A read that was out before the own record's check began proves the old record meanwhile: that check is over. */
    @Test
    void theCheckOfAReplacedRecordEnds() throws Exception {
        onEdt(() -> {
            Node settings = new Node();
            movedBefore(settings, true);
            Rig rig = console(settings, A, tune(47), OTHER);
            movesItsTrims(rig);
            rig.pane.burn.doClick();
            // The next live data confirms the Burn.
            rig.stopped();
            ConfigurationImage burned = rig.ecu.ram.clone();
            rig.ecu.holdStartRead = true;
            links(rig, A, burned, OLD);
            Consumer<double[][][]> read = rig.ecu.heldStartRead;
            rig.stopped();
            rig.pane.refresh();
            VeTrimDebtCheck check = rig.pane.debtCheck;
            assertTrue(check.busy());
            assertNotSame(read, rig.ecu.heldStartRead);
            rig.ecu.holdStartRead = false;
            read.accept(VeApplySequenceTest.FakeEcu.copy(OLD));
            assertEquals(OLD[0][0][0], recordOf(settings, A).flashTrims[0][0][0], 1e-6);
            assertFalse(check.busy());
            assertNotSame(check, rig.pane.debtCheck);
            assertTrue(unnamed(settings).isEmpty());
        });
    }

    /** The trims could not be read before; the read of Start itself shows whose unfinished move this is. */
    @Test
    void startFinishesAnOldMoveThatItsOwnReadProves() throws Exception {
        onEdt(() -> {
            Node settings = new Node();
            Rig before = console(settings, VeTrimDebts.UNNAMED, tune(), OLD);
            movesItsTrimsHalf(before);
            ConfigurationImage edited = before.ecu.ram.clone();
            edited.getByteBuffer(LAYOUT[0][0], 2).putShort((short) 611);

            Rig rig = console(settings, B, tune(47), ZEROS);
            rig.ecu.readWorks = false;
            connects(rig, A, edited, OLD);
            assertNull(recordOf(settings, A));
            rig.ecu.readWorks = true;
            rig.confirmAnswer = true;
            rig.pane.start.doClick();
            assertEquals(VeAutotunePane.OVERWRITE, rig.confirmText);
            assertEquals(VeApplySequence.Phase.APPLIED, rig.pane.sequence.phase(), rig.notes.toString());
            assertEquals(52, rig.rear(1, 1), 1e-9);
            assertTrue(unnamed(settings).isEmpty());
            assertFalse(recordOf(settings, A).moving);
        });
    }
}
