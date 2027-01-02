package com.rusefi.ui.widgets.tune;

import com.opensr5.ConfigurationImage;
import com.rusefi.core.preferences.storage.Node;
import org.junit.jupiter.api.Test;

import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.trims;
import static org.junit.jupiter.api.Assertions.*;

/** The record of cleared trims a console restart must not forget, and its check on the next connection. */
class VeTrimDebtTest {
    private static final String SIGNATURE = "rusEFI test";
    private static final int[][] LAYOUT = {{18, 3}, {58, 3}};
    private static final byte[][] TRIM_FREE = {{1, 2, 3}, {4, 5, 6}};
    /** The VE the trims were moved into. */
    private static final byte[][] MOVED = {{2, 2, 3}, {4, 6, 6}};
    /** A VE that holds the trims and was burned: the moved one with one more cell changed. */
    private static final byte[][] BURNED = {{2, 2, 3}, {4, 6, 7}};
    private static final double[][][] OLD = {learned(0.04), learned(-0.02)};

    /**
     * Learned trims of about {@code trim} as the firmware leaves them: float32, each cell its own value (a few
     * millionths apart), so that they tell the moved trims from learned ones ({@link VeTrimMove#stored}).
     */
    static double[][] learned(double trim) {
        double[][] trims = trims(trim);
        int cell = 0;
        for (double[] row : trims) {
            for (int col = 0; col < row.length; col++) {
                row[col] = (float) (trim + Math.copySign(3.1e-6 * ++cell, trim));
            }
        }
        return trims;
    }

    private static VeTrimDebt debt() {
        VeTrimDebt debt = new VeTrimDebt(TRIM_FREE, OLD, MOVED, null);
        debt.burned(BURNED);
        return debt;
    }

    @Test
    void theRecordComesBackAfterARestartAndADamagedOneIsDropped() {
        Node node = new Node();
        VeTrimDebt debt = debt();
        debt.saved = true;
        debt.save(node, SIGNATURE, LAYOUT);
        VeTrimDebt loaded = VeTrimDebt.load(node);
        assertNotNull(loaded);
        assertTrue(loaded.fits(SIGNATURE, LAYOUT));
        assertFalse(loaded.fits("rusEFI other", LAYOUT));
        assertFalse(loaded.fits(SIGNATURE, new int[][]{{18, 3}}));
        assertArrayEquals(TRIM_FREE, loaded.trimFreeVe);
        assertArrayEquals(MOVED, loaded.movedVe);
        // Float32, as the ECU keeps them: bit for bit.
        assertEquals(OLD[0][2][3], loaded.flashTrims[0][2][3], 0);
        assertEquals(OLD[1][0][0], loaded.flashTrims[1][0][0], 0);
        assertEquals(debt.burned(), loaded.burned());
        assertTrue(loaded.saved);
        assertFalse(VeTrimDebt.damaged(node));

        for (String key : new String[]{"trim_free_ve", "moved_ve", "flash_trims", "burned", "tables", "trims_shape", "version"}) {
            Node broken = new Node();
            debt.save(broken, SIGNATURE, LAYOUT);
            broken.setProperty(key, "x,y");
            assertNull(VeTrimDebt.load(broken), key);
            assertTrue(VeTrimDebt.damaged(broken), key);
        }
        assertNull(VeTrimDebt.load(new Node()));
        assertFalse(VeTrimDebt.damaged(new Node()), "nothing saved is not damaged");
    }

    @Test
    void whatIsStoredIsBounded() {
        VeTrimDebt debt = debt();
        for (int i = 0; i < 3 * VeTrimDebt.MAX_BURNED; i++) {
            debt.burned(new byte[][]{{2, 2, 3}, {4, 6, (byte) i}});
        }
        assertEquals(VeTrimDebt.MAX_BURNED, debt.burned().size());
        assertFalse(debt.containsTrims(BURNED), "the oldest burned VEs are dropped");
        assertTrue(debt.containsTrims(new byte[][]{{2, 2, 3}, {4, 6, (byte) (3 * VeTrimDebt.MAX_BURNED - 1)}}));
        debt.burned(TRIM_FREE);
        assertFalse(debt.containsTrims(TRIM_FREE), "the VE the trims belong to never contains them");
        Node node = new Node();
        debt.save(node, SIGNATURE, LAYOUT);
        int size = 0;
        for (Object value : node.getConfig().values()) {
            size += value.toString().length();
        }
        assertTrue(size < 2000, size + " characters");
    }

    @Test
    void theTrimsAreClearedOnlyOnAVeThatContainsThem() {
        VeTrimDebt debt = debt();
        assertEquals(VeTrimDebt.Check.CLEAR, debt.check(BURNED, VeApplySequenceTest.FakeEcu.copy(OLD)));
        assertEquals(VeTrimDebt.Check.BELONG, debt.check(TRIM_FREE, OLD));
        assertEquals(VeTrimDebt.Check.UNKNOWN, debt.check(new byte[][]{{7, 7, 7}, {7, 7, 7}}, OLD));
        assertEquals(VeTrimDebt.Check.NOT_BACK, debt.check(BURNED, new double[][][]{trims(0), trims(0)}));
        assertEquals(VeTrimDebt.Check.NOT_BACK, debt.check(BURNED, new double[][][]{trims(0.04), trims(0.01)}));
        // The VE they belong to with the trims cleared: the ECU saved the cleared trims before a VE with them was burned.
        assertEquals(VeTrimDebt.Check.LOST, debt.check(TRIM_FREE, new double[][][]{trims(0), trims(0)}));
        // Read back through the console's x 100 percent they are the old ones; trims near them are not.
        double[][][] readBack = VeApplySequenceTest.FakeEcu.copy(OLD);
        for (double[][] bank : readBack) {
            for (double[] row : bank) {
                for (int col = 0; col < row.length; col++) {
                    row[col] = (double) (float) (row[col] * 100) / 100;
                }
            }
        }
        assertEquals(VeTrimDebt.Check.CLEAR, debt.check(BURNED, readBack));
        assertEquals(VeTrimDebt.Check.NOT_BACK, debt.check(BURNED, new double[][][]{learned(0.043), learned(-0.018)}));
    }

    @Test
    void withoutABurnedVeThatContainsThemOldTrimsCannotCountTwice() {
        VeTrimDebt debt = new VeTrimDebt(TRIM_FREE, OLD, MOVED, null);
        byte[][] tweaked = {{1, 2, 9}, {4, 5, 6}};
        assertEquals(VeTrimDebt.Check.NEVER_BURNED, debt.check(tweaked, OLD));
        assertEquals(VeTrimDebt.Check.BELONG, debt.check(TRIM_FREE, OLD));
        // The moved VE in RAM under the old trims counts them twice now, burned or not; so may a VE that is neither
        // the trim-free one nor edited from it, burned by another tool.
        assertEquals(VeTrimDebt.Check.UNKNOWN, debt.check(new byte[][]{{7, 7, 7}, {7, 7, 7}}, OLD));
        assertEquals(VeTrimDebt.Check.UNKNOWN, debt.check(MOVED, OLD));
        assertEquals(VeTrimDebt.Check.UNKNOWN, debt.check(new byte[][]{{3, 2, 3}, {4, 6, 6}}, OLD));
        // A hand-edited trim-free VE burned is no VE that contains them.
        debt.burned(tweaked);
        assertEquals(VeTrimDebt.Check.NEVER_BURNED, debt.check(tweaked, OLD));
        debt.burned(BURNED);
        assertEquals(VeTrimDebt.Check.UNKNOWN, debt.check(tweaked, OLD));
    }

    @Test
    void aVeEditedByHandFromTheTrimFreeOneNeverCountsAsContainingTheTrims() {
        VeTrimDebt debt = debt();
        // Restore brought the trim-free VE back, one cell was tweaked by hand and burned.
        byte[][] tweaked = {{1, 2, 9}, {4, 5, 6}};
        debt.burned(tweaked);
        assertFalse(debt.containsTrims(tweaked));
        assertFalse(debt.containsTrims(BURNED), "the flash holds the tweaked VE now");
        assertFalse(debt.knows(tweaked));
        assertEquals(VeTrimDebt.Check.NEVER_BURNED, debt.check(tweaked, OLD), "its trims are never cleared");
        // Half of the moved bytes back at their trim-free value is not enough either.
        byte[][] half = {{1, 2, 3}, {4, 6, 6}};
        debt.burned(half);
        assertFalse(debt.containsTrims(half));
        assertEquals(VeTrimDebt.Check.NEVER_BURNED, debt.check(half, OLD));
        // A VE live tuning changed further from the moved one still contains them.
        byte[][] further = {{3, 2, 3}, {4, 6, 6}};
        debt.burned(further);
        assertEquals(VeTrimDebt.Check.CLEAR, debt.check(further, OLD));
        assertTrue(debt.knows(MOVED));
        assertTrue(debt.knows(TRIM_FREE));
    }

    @Test
    void aNewApplyTakesTheRecordOverOnlyWhileTheResetIsStillInTheEcusRam() {
        // The same ECU, still running a burned VE with the cleared trims: its flash may still hold the old ones.
        Rig same = new Rig(new double[][][]{trims(0), trims(0)});
        same.check.start(0);
        assertEquals(VeTrimDebt.Check.NOT_BACK, same.check.result());
        assertTrue(same.check.mayStillOwe());
        // Trims learned since: the firmware has saved those, so the flash holds them and not the old ones.
        Rig relearned = new Rig(new double[][][]{trims(0.03), trims(0.01)});
        relearned.check.start(0);
        assertEquals(VeTrimDebt.Check.NOT_BACK, relearned.check.result());
        assertFalse(relearned.check.mayStillOwe());
        assertEquals(VeTrimDebtCheck.NOT_BACK, relearned.check.message());
        // Another ECU with the same firmware: a VE the record does not know.
        Rig other = new Rig(new double[][][]{trims(0), trims(0)});
        other.ramVe = new byte[][]{{7, 7, 7}, {7, 7, 7}};
        other.check.start(0);
        assertEquals(VeTrimDebt.Check.NOT_BACK, other.check.result());
        assertFalse(other.check.mayStillOwe());
        // Old trims cleared just now.
        Rig cleared = new Rig(VeApplySequenceTest.FakeEcu.copy(OLD));
        cleared.check.start(0);
        assertTrue(cleared.check.mayStillOwe());
    }

    /** Checks run against a fake ECU whose RAM VE the test picks. */
    private static final class Rig {
        final VeApplySequenceTest.FakeEcu ecu;
        final VeTrimDebt debt;
        byte[][] ramVe = BURNED;
        /** The resets and saves whose answer the test gives, whatever happened to the link meanwhile. */
        final List<Consumer<Boolean>> held = new ArrayList<>();
        boolean holdResets;
        boolean holdSaveAnswers;
        VeTrimDebtCheck check;

        Rig(double[][][] trims) {
            this(trims, debt());
        }

        Rig(double[][][] trims, VeTrimDebt debt) {
            this.debt = debt;
            ecu = new VeApplySequenceTest.FakeEcu(new ConfigurationImage(new byte[4], ByteOrder.LITTLE_ENDIAN), trims) {
                @Override
                public void resetTrims(Consumer<Boolean> result) {
                    if (holdResets) {
                        resets++;
                        Rig.this.held.add(result);
                    } else {
                        super.resetTrims(result);
                    }
                }

                @Override
                public void saveTrims(Consumer<Boolean> result) {
                    if (holdSaveAnswers) {
                        saves++;
                        Rig.this.held.add(result);
                    } else {
                        super.saveTrims(result);
                    }
                }
            };
            check = new VeTrimDebtCheck(debt, ecu, image -> image == null ? null : ramVe);
        }
    }

    @Test
    void oldTrimsOnABurnedVeThatContainsThemAreClearedAndSaved() {
        Rig rig = new Rig(VeApplySequenceTest.FakeEcu.copy(OLD));
        rig.check.start(0);
        assertEquals(VeTrimDebtCheck.Phase.DONE, rig.check.phase());
        assertEquals(VeTrimDebt.Check.CLEAR, rig.check.result());
        assertEquals(1, rig.ecu.resets);
        assertEquals(1, rig.ecu.saves);
        assertTrue(rig.debt.saved);
        assertTrue(rig.check.mayStillOwe());
        assertEquals("The ECU had loaded its old learned trims again on a burned VE that already contains them. "
            + VeTrimDebtCheck.CLEARED_ALL + " The ECU was asked to save the cleared trims.", rig.check.message());
    }

    /** The save command is refused: this tab's Burn asks again, Tuning's sends nothing where nothing was written. */
    @Test
    void aRefusedSaveOfTheClearedTrimsNamesThisTabsBurn() {
        Rig rig = new Rig(VeApplySequenceTest.FakeEcu.copy(OLD));
        rig.ecu.saveWorks = false;
        rig.check.start(0);
        assertFalse(rig.debt.saved);
        assertTrue(rig.check.mayStillOwe());
        assertEquals("The ECU had loaded its old learned trims again on a burned VE that already contains them. "
            + VeTrimDebtCheck.CLEARED_ALL + " The ECU did not take the command to save them: press Burn to ECU on "
            + "this tab to try again.", rig.check.message());
    }

    @Test
    void zeroTrimsWhileTheEcuMayStillLoadItsStoredOnesSettleNothing() {
        Rig pending = new Rig(new double[][][]{trims(0), trims(0)});
        pending.ecu.load = VeLtftTrims.Load.PENDING;
        pending.check.start(0);
        // Checked again once the ECU has loaded them.
        assertEquals(VeTrimDebtCheck.Phase.FAILED, pending.check.phase());
        assertNull(pending.check.result());
        assertEquals(0, pending.ecu.resets);
        assertEquals("The ECU is still loading its stored learned trims. They are checked once it has them.",
            pending.check.message());
        Rig unproven = new Rig(new double[][][]{trims(0), trims(0)});
        unproven.ecu.load = VeLtftTrims.Load.UNPROVEN;
        unproven.check.start(0, true);
        // Checked again once the engine has run; what is owed stays.
        assertEquals(VeTrimDebtCheck.Phase.DONE, unproven.check.phase());
        assertNull(unproven.check.result());
        assertFalse(unproven.check.mayStillOwe());
        assertEquals(0, unproven.ecu.resets);
        assertEquals("An earlier Apply moved learned trims into the VE. The ECU's learned trims are checked once the "
            + "engine has run for a few seconds with this tab open.", unproven.check.message());
        assertTrue(unproven.check.waitsForRun());
        assertFalse(pending.check.waitsForRun());
    }

    /** [tag:ve_trim_load] Zeros asked for before the engine ran may miss the stored trims, whenever they arrive. */
    @Test
    void anAnswerAskedForBeforeTheRunIsNotJudged() throws Exception, com.rusefi.ini.reader.IniParsingException {
        double[][][] zeros = {trims(0), trims(0)};
        Rig rig = new Rig(VeApplySequenceTest.FakeEcu.copy(zeros));
        rig.ecu.load = VeLtftTrims.Load.UNPROVEN;
        rig.ecu.holdStartRead = true;
        rig.check.start(0, true);
        rig.ecu.load = VeLtftTrims.Load.LOADED;
        rig.ecu.heldStartRead.accept(VeApplySequenceTest.FakeEcu.copy(zeros));
        assertEquals(VeTrimDebtCheck.Phase.DONE, rig.check.phase());
        assertNull(rig.check.result());
        assertFalse(rig.check.mayStillOwe());
        assertTrue(rig.check.waitsForRun());

        Rig back = new Rig(VeApplySequenceTest.FakeEcu.copy(OLD));
        back.ecu.holdStartRead = true;
        back.check.start(0, true);
        back.ecu.holdStartRead = false;
        back.ecu.heldStartRead.accept(VeApplySequenceTest.FakeEcu.copy(OLD));
        assertEquals(VeTrimDebt.Check.CLEAR, back.check.result());
        assertFalse(back.check.waitsForRun());

        // In the tab: the engine runs while the answer is on its way, so the check runs again.
        com.opensr5.ini.IniFileModel ini = VeAutotuneTestModel.ini();
        javax.swing.SwingUtilities.invokeAndWait(() -> {
            VeAutotuneLivePaneTest.Rig tab = new VeAutotuneLivePaneTest.Rig(ini,
                VeAutotuneTestModel.ltftCorrecting(VeAutotuneTestModel.image(true)), VeApplySequenceTest.FakeEcu.copy(OLD));
            tab.ecu.loads = tab.pane::trimLoad;
            tab.stopped();
            tab.pane.moveTrims.doClick();
            assertEquals(VeApplySequence.Phase.APPLIED, tab.pane.sequence.phase(), tab.pane.applyState.getText());
            tab.context.publishTuneBurn(tab.ecu.working.clone());
            int resets = tab.ecu.resets;
            tab.ecu.connection = new Object();
            tab.frames(VeAutotuneLivePaneTest.boot(), 0.3);
            tab.ecu.holdStartRead = true;
            tab.pane.refresh();
            VeTrimDebtCheck first = tab.pane.debtCheck;
            assertTrue(first.busy(), tab.pane.applyState.getText());
            Consumer<double[][][]> answer = tab.ecu.heldStartRead;
            tab.frames(VeAutotuneLivePaneTest.gaveUp(VeAutotuneTestModel.frame(true, 1000, 30, 1, 1)), 2.3);
            tab.ecu.holdStartRead = false;
            answer.accept(VeApplySequenceTest.FakeEcu.copy(zeros));
            assertTrue(first.waitsForRun());
            tab.ecu.trims = VeApplySequenceTest.FakeEcu.copy(OLD);
            tab.pane.refresh();
            tab.pane.refresh();
            assertNotSame(first, tab.pane.debtCheck, "a second check");
            assertEquals(VeTrimDebt.Check.CLEAR, tab.pane.debtCheck.result(), tab.pane.applyState.getText());
            assertEquals(resets + 1, tab.ecu.resets);
        });
    }

    @Test
    void trimsThatBelongToTheVeInTheEcuOrToAnUnknownVeAreLeftAlone() {
        Rig belong = new Rig(VeApplySequenceTest.FakeEcu.copy(OLD));
        belong.ramVe = TRIM_FREE;
        belong.check.start(0);
        assertEquals(VeTrimDebt.Check.BELONG, belong.check.result());
        assertEquals(0, belong.ecu.resets);
        assertEquals(0, belong.ecu.saves);
        assertTrue(belong.check.message().contains("Nothing was changed."), belong.check.message());

        Rig unknown = new Rig(VeApplySequenceTest.FakeEcu.copy(OLD));
        unknown.ramVe = new byte[][]{{7, 7, 7}, {7, 7, 7}};
        unknown.check.start(0);
        assertEquals(VeTrimDebt.Check.UNKNOWN, unknown.check.result());
        assertFalse(unknown.check.mayStillOwe());
        assertEquals(0, unknown.ecu.resets);
        assertTrue(unknown.check.message().contains("cannot tell whether they add fuel twice"),
            unknown.check.message());

        Rig cleared = new Rig(new double[][][]{trims(0), trims(0)});
        cleared.check.start(0);
        assertEquals(VeTrimDebt.Check.NOT_BACK, cleared.check.result());
        assertEquals(0, cleared.ecu.resets);
        assertTrue(cleared.check.message().endsWith("The cleared trims are saved after the next Burn to ECU on this tab."),
            cleared.check.message());
    }

    /** A Burn of the VE the trims belong to saves nothing, so the text does not promise it. */
    @Test
    void notBackOnTheTrimFreeVeDoesNotPromiseASaveAfterBurn() {
        double[][][] fresh = {trims(0), trims(0)};
        fresh[0][3][4] = 0.012;
        Rig rig = new Rig(fresh);
        rig.ramVe = TRIM_FREE;
        rig.check.start(0);
        assertEquals(VeTrimDebt.Check.NOT_BACK, rig.check.result());
        assertEquals(VeTrimDebtCheck.NOT_BACK, rig.check.message());
    }

    /** Moved trims that are all zero or clamped cannot be recognised: the text says to check them. */
    @Test
    void notBackWithFewTellingCellsSaysToCheckTheTrims() {
        double[][][] clamped = {trims(0), trims(-0.15)};
        clamped[0][1][1] = -0.15;
        Rig rig = new Rig(VeApplySequenceTest.FakeEcu.copy(clamped), new VeTrimDebt(TRIM_FREE, clamped, MOVED, null));
        rig.debt.burned(BURNED);
        rig.check.start(0);
        assertEquals(VeTrimDebt.Check.NOT_BACK, rig.check.result());
        assertEquals(VeTrimDebtCheck.NOT_BACK + VeTrimDebtCheck.CHECK_TRIMS, rig.check.message());
        assertEquals(0, rig.ecu.resets);
        // Cleared trims say nothing about the old ones being back.
        Rig cleared = new Rig(new double[][][]{trims(0), trims(0)}, new VeTrimDebt(TRIM_FREE, clamped, MOVED, null));
        cleared.debt.burned(BURNED);
        cleared.check.start(0);
        assertFalse(cleared.check.message().contains(VeTrimDebtCheck.CHECK_TRIMS), cleared.check.message());
    }

    @Test
    void clearedTrimsOnTheVeTheyBelongToAreReportedAsLost() {
        Rig lost = new Rig(new double[][][]{trims(0), trims(0)});
        lost.ramVe = TRIM_FREE;
        lost.check.start(0);
        assertEquals(VeTrimDebt.Check.LOST, lost.check.result());
        assertFalse(lost.check.mayStillOwe());
        assertEquals(0, lost.ecu.resets);
        assertEquals(0, lost.ecu.saves);
        assertEquals(VeTrimDebtCheck.LOST, lost.check.message());
    }

    @Test
    void failuresSayWhatToCheckAndClearNothingElse() {
        Rig unreadable = new Rig(VeApplySequenceTest.FakeEcu.copy(OLD));
        unreadable.ecu.readWorks = false;
        unreadable.check.start(0);
        assertEquals(VeTrimDebtCheck.Phase.FAILED, unreadable.check.phase());
        assertEquals(0, unreadable.ecu.resets);

        Rig notCleared = new Rig(VeApplySequenceTest.FakeEcu.copy(OLD));
        notCleared.ecu.resetClears = false;
        notCleared.check.start(0);
        assertEquals(VeTrimDebtCheck.Phase.FAILED, notCleared.check.phase());
        assertEquals(0, notCleared.ecu.saves, "nothing is saved while the old trims are still there");
        assertTrue(notCleared.check.message().contains("could not be confirmed cleared"), notCleared.check.message());

        Rig lost = new Rig(VeApplySequenceTest.FakeEcu.copy(OLD));
        lost.holdResets = true;
        lost.check.start(0);
        assertEquals(VeTrimDebtCheck.Phase.RESETTING, lost.check.phase());
        lost.ecu.connection = null;
        lost.check.tick(1);
        assertEquals(VeTrimDebtCheck.Phase.FAILED, lost.check.phase());
        lost.held.get(0).accept(true);
        assertEquals(VeTrimDebtCheck.Phase.FAILED, lost.check.phase(), "a late answer is ignored");
        assertEquals(0, lost.ecu.saves);

        Rig silent = new Rig(VeApplySequenceTest.FakeEcu.copy(OLD));
        silent.holdResets = true;
        silent.check.start(0);
        silent.check.tick(VeApplySequence.ANSWER_SECONDS + 1);
        assertEquals(VeTrimDebtCheck.Phase.FAILED, silent.check.phase());
        assertEquals("The ECU did not answer while its learned trims were checked. Check the connection; they are checked "
            + "again.", silent.check.message());
    }

    /** The check's read of the trims is out when this happens to the ECU or its link; then the read answers. */
    private static Rig readAnsweredAfter(Consumer<VeApplySequenceTest.FakeEcu> change) {
        Rig rig = new Rig(VeApplySequenceTest.FakeEcu.copy(OLD));
        rig.ecu.holdStartRead = true;
        rig.check.start(0);
        rig.ecu.holdStartRead = false;
        change.accept(rig.ecu);
        rig.ecu.heldStartRead.accept(VeApplySequenceTest.FakeEcu.copy(OLD));
        return rig;
    }

    /** [tag:ve_same_run] An answer of the link before is not judged on the ECU of now. */
    @Test
    void aReadAnsweredOnceAnotherLinkIsUp() {
        Rig rig = readAnsweredAfter(ecu -> ecu.connection = new Object());
        assertEquals(0, rig.ecu.resets);
        assertEquals(VeTrimDebtCheck.Phase.FAILED, rig.check.phase());
        assertEquals("The connection to the ECU was lost while its learned trims were checked. They are checked again "
            + "once it is back.", rig.check.message());
        assertFalse(rig.check.waitsForLoad());
    }

    /** [tag:ve_same_run] The trims read are of the power-up before: the ECU may have loaded others since. */
    @Test
    void aReadAnsweredOnceTheEcuRestarted() {
        Rig rig = readAnsweredAfter(ecu -> ecu.restarts++);
        assertEquals(0, rig.ecu.resets);
        assertEquals(VeTrimDebtCheck.Phase.FAILED, rig.check.phase());
        assertEquals("The ECU restarted while its learned trims were checked. They are checked again.",
            rig.check.message());
        assertFalse(rig.check.waitsForLoad());
    }

    /** [tag:ve_same_run] The clear is out when the ECU restarts. */
    @Test
    void aRestartWhileTheClearIsOut() {
        for (VeLtftTrims.Load load : new VeLtftTrims.Load[]{VeLtftTrims.Load.LOADED, VeLtftTrims.Load.PENDING}) {
            Rig rig = new Rig(VeApplySequenceTest.FakeEcu.copy(OLD));
            rig.holdResets = true;
            rig.check.start(0);
            rig.ecu.restarts++;
            rig.ecu.load = load;
            rig.check.tick(1);
            assertEquals(VeTrimDebtCheck.Phase.FAILED, rig.check.phase());
            boolean loading = load == VeLtftTrims.Load.PENDING;
            String text = loading
                ? "The ECU is still loading its stored learned trims. They are checked once it has them."
                : "The ECU restarted while its learned trims were checked. They are checked again.";
            assertEquals(text, rig.check.message());
            assertEquals(loading, rig.check.waitsForLoad());
            rig.held.get(0).accept(true);
            assertEquals(VeTrimDebtCheck.Phase.FAILED, rig.check.phase(), "a late answer is ignored");
            assertEquals(text, rig.check.message());
            // Once the load is through the check runs again, on the trims the ECU has now.
            rig.ecu.load = VeLtftTrims.Load.LOADED;
            rig.holdResets = false;
            rig.check = new VeTrimDebtCheck(rig.debt, rig.ecu, image -> rig.ramVe);
            rig.check.start(20);
            assertEquals(VeTrimDebtCheck.Phase.DONE, rig.check.phase());
            assertEquals(VeTrimDebt.Check.CLEAR, rig.check.result());
        }
    }

    /**
     * [tag:ve_same_run] Each step after the read: the clear, the read that confirms it or the save is out when the ECU
     * is on another link, or restarted. Its good answer comes before any tick saw that: the check goes no step on.
     */
    @Test
    void anAnswerOfTheRunBeforeTakesNoStepOn() {
        VeTrimDebtCheck.Phase[] steps = {VeTrimDebtCheck.Phase.RESETTING, VeTrimDebtCheck.Phase.CONFIRMING,
            VeTrimDebtCheck.Phase.SAVING};
        for (VeTrimDebtCheck.Phase step : steps) {
            for (boolean restart : new boolean[]{false, true}) {
                String at = step + (restart ? ", restarted" : ", another link");
                Rig rig = new Rig(VeApplySequenceTest.FakeEcu.copy(OLD));
                rig.holdResets = true;
                rig.holdSaveAnswers = true;
                rig.check.start(0);
                rig.ecu.holdStartRead = true;
                double[][][] cleared = {trims(0), trims(0)};
                if (step != VeTrimDebtCheck.Phase.RESETTING) {
                    rig.held.get(0).accept(true);
                }
                if (step == VeTrimDebtCheck.Phase.SAVING) {
                    rig.ecu.heldStartRead.accept(cleared);
                }
                assertEquals(step, rig.check.phase(), at);
                int sent = rig.ecu.reads + rig.ecu.resets + rig.ecu.saves;
                if (restart) {
                    rig.ecu.restarts++;
                } else {
                    rig.ecu.connection = new Object();
                }
                if (step == VeTrimDebtCheck.Phase.CONFIRMING) {
                    rig.ecu.heldStartRead.accept(cleared);
                } else {
                    rig.held.get(rig.held.size() - 1).accept(true);
                }
                assertEquals(sent, rig.ecu.reads + rig.ecu.resets + rig.ecu.saves, at);
                assertEquals(VeTrimDebtCheck.Phase.FAILED, rig.check.phase(), at);
                assertEquals(restart ? "The ECU restarted while its learned trims were checked. They are checked again."
                    : "The connection to the ECU was lost while its learned trims were checked. They are checked again "
                    + "once it is back.", rig.check.message(), at);
                assertFalse(rig.debt.saved, at);
            }
        }
    }

    /** [tag:ve_same_run] What was cleared in the RAM went with the restart: a Burn has nothing to save. */
    @Test
    void aRestartAfterTheTrimsWereCleared() {
        Rig rig = new Rig(VeApplySequenceTest.FakeEcu.copy(OLD));
        rig.check.start(0);
        assertTrue(rig.check.mayStillOwe());
        VeTrimDebtCheck moved = VeTrimDebtCheck.moved(rig.debt, rig.ecu, image -> rig.ramVe);
        assertTrue(moved.mayStillOwe());
        rig.ecu.restarts++;
        assertFalse(rig.check.mayStillOwe());
        assertFalse(moved.mayStillOwe());
    }

    /** The in-between VE of a split move: the moved value where it is higher, the trim-free one where it is lower. */
    private static final byte[][] BRIDGE = {{2, 2, 3}, {4, 5, 6}};

    @Test
    void theInBetweenVeIsKnownCountsAsContainingTheTrimsOnceBurnedAndIsKeptOverARestart() {
        VeTrimDebt debt = new VeTrimDebt(TRIM_FREE, OLD, MOVED, BRIDGE);
        assertTrue(debt.knows(BRIDGE));
        assertTrue(debt.holdsTrims(BRIDGE));
        // Burned: it holds the positive trims, so old trims on it are cleared like on any VE that contains them.
        debt.burned(BRIDGE);
        assertTrue(debt.containsTrims(BRIDGE));
        assertEquals(VeTrimDebt.Check.CLEAR, debt.check(BRIDGE, OLD));
        Node node = new Node();
        debt.save(node, SIGNATURE, LAYOUT);
        VeTrimDebt loaded = VeTrimDebt.load(node);
        assertNotNull(loaded);
        assertArrayEquals(BRIDGE, loaded.bridgeVe);
        assertTrue(loaded.containsTrims(BRIDGE));
        node.setProperty("bridge_ve", "x,y");
        assertNull(VeTrimDebt.load(node));
        // A move in one step has the moved VE as its in-between one.
        Node single = new Node();
        debt().save(single, SIGNATURE, LAYOUT);
        assertArrayEquals(MOVED, VeTrimDebt.load(single).bridgeVe);
    }

    @Test
    void anInBetweenVeEditedByHandStillHoldsTheTrimsWhenMostTrimsAreNegative() {
        byte[][] trimFree = {{10, 10, 10}, {10, 10, 10}};
        // Two cells go up (positive trims), four go down: the in-between VE keeps the trim-free value in those four.
        byte[][] moved = {{12, 8, 8}, {8, 8, 12}};
        byte[][] bridge = {{12, 10, 10}, {10, 10, 12}};
        byte[][] edited = {{12, 10, 10}, {10, 11, 12}};
        VeTrimDebt debt = new VeTrimDebt(trimFree, OLD, moved, bridge);
        assertTrue(debt.holdsTrims(edited));
        debt.burned(edited);
        assertTrue(debt.containsTrims(edited));
        assertEquals(VeTrimDebt.Check.CLEAR, debt.check(edited, OLD), "its positive trims are not counted twice");
        // Unburned it is not known either: the old trims on it may count twice.
        VeTrimDebt unburned = new VeTrimDebt(trimFree, OLD, moved, bridge);
        assertEquals(VeTrimDebt.Check.UNKNOWN, unburned.check(edited, OLD));
        // The trim-free VE edited by hand still does not hold them.
        byte[][] tweaked = {{10, 10, 10}, {10, 11, 10}};
        assertFalse(debt.holdsTrims(tweaked));
        assertEquals(VeTrimDebt.Check.NEVER_BURNED, unburned.check(tweaked, OLD));
    }

    @Test
    void aMoveThatDidNotFinishIsResumedAndNothingElseIs() {
        double[][][] clear = {trims(0), trims(0)};
        VeTrimDebt debt = new VeTrimDebt(TRIM_FREE, OLD, MOVED, BRIDGE);
        debt.moving = true;
        // [tag:ve_trim_move] Every state a stopped move leaves with the trims moved or cleared.
        assertEquals(VeTrimDebt.Check.UNFINISHED, debt.check(BRIDGE, OLD));
        assertEquals(VeTrimDebt.Check.UNFINISHED, debt.check(BRIDGE, clear));
        assertEquals(VeTrimDebt.Check.UNFINISHED, debt.check(MOVED, OLD));
        assertEquals(VeTrimDebt.Check.UNFINISHED, debt.check(TRIM_FREE, clear));
        assertEquals(VeTrimDebt.Check.UNFINISHED, debt.check(BURNED, clear), "a hand edit: Start asks first");
        // Nothing done yet, or other trims: a fresh plan.
        assertEquals(VeTrimDebt.Check.BELONG, debt.check(TRIM_FREE, OLD));
        assertEquals(VeTrimDebt.Check.NOT_BACK, debt.check(BRIDGE, new double[][][]{trims(0.1), trims(0)}));
        assertFalse(debt.savesAfterBurn(BRIDGE), "no save while the move runs or stopped");
        assertTrue(VeTrimDebt.resumes(VeTrimDebt.Check.UNFINISHED));
        assertTrue(VeTrimDebt.resumes(VeTrimDebt.Check.LOST));
        assertFalse(VeTrimDebt.resumes(VeTrimDebt.Check.NOT_BACK));

        Node node = new Node();
        debt.save(node, SIGNATURE, LAYOUT);
        VeTrimDebt loaded = VeTrimDebt.load(node);
        assertTrue(loaded.moving, "a console restart keeps the unfinished move");
        VeTrimMove.Plan plan = loaded.plan(new int[]{18, 58}, new int[]{1, 1});
        assertArrayEquals(BRIDGE, plan.between);
        assertArrayEquals(MOVED, plan.target);
        assertArrayEquals(TRIM_FREE, plan.old);

        debt.moving = false;
        assertEquals(VeTrimDebt.Check.NOT_BACK, debt.check(MOVED, clear));
        assertEquals(VeTrimDebt.Check.LOST, debt.check(TRIM_FREE, clear), "an Undo after the move");
        assertTrue(debt.savesAfterBurn(MOVED));
        assertTrue(debt.savesAfterBurn(BRIDGE));
        assertFalse(debt.savesAfterBurn(TRIM_FREE));
    }

    @Test
    void theCheckLeavesAnUnfinishedMoveAloneAndSaysHowToFinishIt() {
        VeTrimDebt moving = new VeTrimDebt(TRIM_FREE, OLD, MOVED, BRIDGE);
        moving.moving = true;
        Rig stopped = new Rig(VeApplySequenceTest.FakeEcu.copy(OLD), moving);
        stopped.ramVe = BRIDGE;
        stopped.check.start(0);
        assertEquals(VeTrimDebt.Check.UNFINISHED, stopped.check.result());
        assertEquals(0, stopped.ecu.resets);
        assertEquals(0, stopped.ecu.saves);
        assertEquals(VeTrimDebtCheck.UNFINISHED, stopped.check.message());

        Rig cleared = new Rig(new double[][][]{trims(0), trims(0)}, new VeTrimDebt(TRIM_FREE, OLD, MOVED, BRIDGE));
        cleared.ramVe = BRIDGE;
        cleared.check.start(0);
        assertEquals(VeTrimDebt.Check.NOT_BACK, cleared.check.result());
        assertTrue(cleared.check.mayStillOwe(), "the cleared trims are still to be saved after a Burn");
    }

    /**
     * S7: the stored trims back after a key cycle on a burned VE that contains them count twice, also while the move
     * did not finish (the operator burned the target that had landed after a stop): they are cleared at any RPM.
     */
    @Test
    void anUnfinishedMoveWhoseVeWasBurnedHasItsReturnedTrimsCleared() {
        VeTrimDebt debt = new VeTrimDebt(TRIM_FREE, OLD, MOVED, BRIDGE);
        debt.moving = true;
        assertEquals(VeTrimDebt.Check.UNFINISHED, debt.check(MOVED, OLD), "not burned: Start finishes it");
        debt.burned(MOVED);
        assertEquals(VeTrimDebt.Check.CLEAR, debt.check(MOVED, OLD));
        Rig rig = new Rig(VeApplySequenceTest.FakeEcu.copy(OLD), debt);
        rig.ramVe = MOVED;
        rig.ecu.running = true;
        rig.check.start(0);
        assertEquals(VeTrimDebt.Check.CLEAR, rig.check.result());
        assertEquals(1, rig.ecu.resets);
        assertEquals(1, rig.ecu.saves);
        // With the trims cleared on the target, Start ends the record's move at once.
        assertEquals(VeTrimDebt.Check.UNFINISHED, debt.check(MOVED, new double[][][]{trims(0), trims(0)}));
    }

    /**
     * A second move from the VE the first one moved its trims into replaces the record. Until the first clear is
     * saved, the ECU's flash may still hold the first trims: after a key cycle they count twice on every VE that
     * comes from the first move, and are cleared there too.
     */
    @Test
    void aChainedMoveCarriesOverTheTrimsFlashMayStillHold() {
        double[][][] second = {learned(0.03), learned(0.01)};
        byte[][] target2 = {{3, 2, 3}, {4, 7, 6}};
        VeTrimDebt first = new VeTrimDebt(TRIM_FREE, OLD, MOVED, BRIDGE);
        first.burned(MOVED);
        assertEquals(VeTrimDebt.Check.NOT_BACK, new VeTrimDebt(MOVED, second, target2, null).check(target2, OLD),
            "without the earlier trims the record would miss them");

        VeTrimDebt chained = VeTrimDebt.next(first, MOVED, second, target2, null);
        chained.burned(target2);
        assertEquals(VeTrimDebt.Check.CLEAR, chained.check(target2, OLD));
        // The first move's target contains them, but this record does not know it as burned: it cannot tell.
        assertEquals(VeTrimDebt.Check.UNKNOWN, chained.check(MOVED, OLD));
        assertEquals(VeTrimDebt.Check.UNKNOWN, chained.check(new byte[][]{{9, 9, 9}, {9, 9, 9}}, OLD));
        // The second trims keep their own rules.
        assertEquals(VeTrimDebt.Check.CLEAR, chained.check(target2, second));
        assertEquals(VeTrimDebt.Check.BELONG, chained.check(MOVED, second));

        Node node = new Node();
        chained.save(node, SIGNATURE, LAYOUT);
        VeTrimDebt loaded = VeTrimDebt.load(node);
        assertEquals(VeTrimDebt.Check.CLEAR, loaded.check(target2, OLD), "kept over a console restart");
        node.setProperty("earlier_trims", "x,y");
        assertNull(VeTrimDebt.load(node));

        // A move from the VE the first trims belong to does not carry them: there they are no double count.
        VeTrimDebt fresh = VeTrimDebt.next(first, TRIM_FREE, second, target2, null);
        assertNotEquals(VeTrimDebt.Check.CLEAR, fresh.check(TRIM_FREE, OLD));

        // The chained move stopped before a write: the ECU runs its start VE with the second trims, which belong
        // there. The check keeps the record for the first trims, and so does the record of the next move from there.
        chained.moving = true;
        assertEquals(VeTrimDebt.Check.BELONG, chained.check(MOVED, second));
        assertFalse(chained.settled(VeTrimDebt.Check.BELONG), "the first trims may still be in flash");
        assertFalse(chained.moving);
        byte[][] target3 = {{3, 3, 3}, {4, 7, 6}};
        VeTrimDebt again = VeTrimDebt.next(chained, MOVED, second, target3, null);
        again.burned(target3);
        assertEquals(VeTrimDebt.Check.CLEAR, again.check(target3, OLD));
        assertTrue(first.settled(VeTrimDebt.Check.BELONG), "without earlier trims nothing is owed");
        assertFalse(first.settled(VeTrimDebt.Check.UNKNOWN));
    }

    private static final byte[][] VE0 = {{10, 10, 10}, {10, 10, 10}};
    private static final byte[][] VE1 = {{11, 12, 10}, {9, 11, 10}};
    private static final byte[][] VE2 = {{12, 13, 10}, {9, 12, 10}};
    private static final byte[][] VE3 = {{13, 14, 10}, {9, 13, 10}};
    private static final double[][][] T1 = {learned(0.04), learned(-0.02)};
    private static final double[][][] T2 = {learned(0.03), learned(0.01)};
    private static final double[][][] T3 = {learned(0.02), learned(0.015)};

    /**
     * Only a VE that holds the moved values counts as containing the trims. A VE from before an earlier move of the
     * chain, or another tune, differs from the trim-free VE as well, but holds hardly any moved value: burned, it is
     * not remembered, no save is sent after its Burn, and trims on it are never cleared.
     */
    @Test
    void anOlderOrAForeignVeBurnedIsNotTakenForOneThatContainsTheTrims() {
        VeTrimDebt second = VeTrimDebt.next(new VeTrimDebt(VE0, T1, VE1, null), VE1, T2, VE2, null);
        assertFalse(second.holdsTrims(VE0));
        assertFalse(second.savesAfterBurn(VE0));
        second.burned(VE0);
        assertFalse(second.containsTrims(VE0));
        assertNotEquals(VeTrimDebt.Check.CLEAR, second.check(VE0, T1), "the first trims belong to that VE");
        assertNotEquals(VeTrimDebt.Check.CLEAR, second.check(VE0, T2));

        VeTrimDebt debt = new VeTrimDebt(TRIM_FREE, OLD, MOVED, null);
        byte[][] foreign = {{7, 7, 7}, {7, 7, 7}};
        assertFalse(debt.holdsTrims(foreign));
        assertFalse(debt.savesAfterBurn(foreign));
        debt.burned(foreign);
        assertFalse(debt.containsTrims(foreign));
        assertEquals(VeTrimDebt.Check.UNKNOWN, debt.check(foreign, OLD));
        // The moved VE itself and VEs live tuning changed further since still do, every moved cell changed included;
        // a VE far beyond the moved one does not.
        assertTrue(second.holdsTrims(VE2));
        assertTrue(second.holdsTrims(new byte[][]{{13, 13, 10}, {9, 12, 10}}));
        assertTrue(second.holdsTrims(VE3));
        assertFalse(second.holdsTrims(new byte[][]{{15, 16, 10}, {9, 15, 10}}));
    }

    /**
     * Three moves on one day with USB held: no save of a clear lands, so the flash holds the trims the second move
     * moved (saved by the firmware while riding before that day). Back on the burned VE of the third move they count
     * twice and are cleared; so are the first move's.
     */
    @Test
    void aChainOfThreeMovesCarriesEveryTrimSetFlashMayStillHold() {
        VeTrimDebt first = new VeTrimDebt(VE0, T1, VE1, null);
        VeTrimDebt second = VeTrimDebt.next(first, VE1, T2, VE2, null);
        VeTrimDebt third = VeTrimDebt.next(second, VE2, T3, VE3, null);
        third.burned(VE3);
        assertEquals(VeTrimDebt.Check.CLEAR, third.check(VE3, T2));
        assertEquals(VeTrimDebt.Check.CLEAR, third.check(VE3, T1));
        assertEquals(VeTrimDebt.Check.CLEAR, third.check(VE3, T3));
        assertFalse(third.settled(VeTrimDebt.Check.BELONG));

        Node node = new Node();
        third.save(node, SIGNATURE, LAYOUT);
        VeTrimDebt loaded = VeTrimDebt.load(node);
        assertNotNull(loaded);
        assertEquals(VeTrimDebt.Check.CLEAR, loaded.check(VE3, T2), "kept over a console restart");
        assertEquals(VeTrimDebt.Check.CLEAR, loaded.check(VE3, T1));

        // Bounded: the oldest carried set goes.
        VeTrimDebt chain = third;
        byte[][] from = VE3;
        for (int move = 0; move <= VeTrimDebt.MAX_EARLIER; move++) {
            byte[][] to = {{(byte) (from[0][0] + 1), (byte) (from[0][1] + 1), 10}, {9, (byte) (from[1][1] + 1), 10}};
            chain = VeTrimDebt.next(chain, from, new double[][][]{learned(0.011 + move * 0.001), learned(0.012)}, to,
                null);
            from = to;
        }
        chain.burned(from);
        assertNotEquals(VeTrimDebt.Check.CLEAR, chain.check(from, T3));
        Node bounded = new Node();
        chain.save(bounded, SIGNATURE, LAYOUT);
        assertNotNull(VeTrimDebt.load(bounded));
    }

    /**
     * The ECU saves its trims every 1000 learning hits, not at power-off, and loads them bit for bit: a key cycle
     * loads the moved trims or an older save of them, in which every cell not learned since holds exactly its moved
     * value. Three such cells that tell are enough; a trim learned since practically never hits the moved value.
     */
    @Test
    void storedTrimsAreRecognisedByCellsThatHoldExactlyTheirMovedTrim() {
        VeTrimDebt debt = debt();
        double[][][] lagging = VeApplySequenceTest.FakeEcu.copy(OLD);
        lagging[1][2][3] = -0.01;
        lagging[0][3][1] = 0.03;
        assertFalse(VeTrimMove.same(OLD, lagging));
        assertEquals(VeTrimDebt.Check.CLEAR, debt.check(BURNED, lagging));
        assertEquals(VeTrimDebt.Check.BELONG, debt.check(TRIM_FREE, lagging));

        // An older save, or the old trims back and learned over since: three cells never visited are enough.
        double[][][] learnedOver = scattered(11);
        for (int cell = 0; cell < 3; cell++) {
            learnedOver[cell % 2][cell][cell] = OLD[cell % 2][cell][cell];
        }
        assertEquals(VeTrimDebt.Check.CLEAR, debt.check(BURNED, learnedOver));
        learnedOver[0][0][0] = (float) (OLD[0][0][0] + 1e-5);
        assertEquals(VeTrimDebt.Check.NOT_BACK, debt.check(BURNED, learnedOver), "two cells are not enough");

        // Cells that say nothing: about zero, clamped at a limit or typed in (on a 0.1 % step), or shared.
        double[][][] few = {trims(0), trims(0.2)};
        few[0][0][0] = (float) 0.0371;
        few[0][1][2] = (float) -0.0518;
        few[1][3][4] = (float) -0.15;
        VeTrimDebt sparse = new VeTrimDebt(TRIM_FREE, few, MOVED, null);
        sparse.burned(BURNED);
        assertEquals(VeTrimDebt.Check.CLEAR, sparse.check(BURNED, VeApplySequenceTest.FakeEcu.copy(few)));
        double[][][] oneLearned = VeApplySequenceTest.FakeEcu.copy(few);
        oneLearned[0][1][2] = (float) -0.0262;
        assertEquals(VeTrimDebt.Check.NOT_BACK, sparse.check(BURNED, oneLearned), "with fewer, all that tell");
        // Only clamped, zero and shared trims: nothing tells, so they are never recognised.
        double[][][] silent = {trims(0), trims(0.2)};
        silent[1][3][4] = (float) -0.15;
        VeTrimDebt mute = new VeTrimDebt(TRIM_FREE, silent, MOVED, null);
        mute.burned(BURNED);
        assertEquals(VeTrimDebt.Check.NOT_BACK, mute.check(BURNED, VeApplySequenceTest.FakeEcu.copy(silent)));
        assertEquals(VeTrimDebt.Check.NOT_BACK, debt.check(BURNED, new double[][][]{trims(0.04), trims(-0.02)}),
            "trims clamped where the moved ones were about the same");
        assertEquals(VeTrimDebt.Check.NOT_BACK, debt.check(BURNED, new double[][][]{trims(0), trims(0)}));
    }

    /**
     * Learned trims as the firmware keeps them: float32, each cell its own value. Seeded, about 1 % to 20 %, both
     * signs.
     */
    static double[][][] scattered(long seed) {
        java.util.Random random = new java.util.Random(seed);
        double[][][] trims = {trims(0), trims(0)};
        for (double[][] bank : trims) {
            for (double[] row : bank) {
                for (int col = 0; col < row.length; col++) {
                    row[col] = (float) ((random.nextBoolean() ? 1 : -1) * (0.01 + 0.19 * random.nextDouble()));
                }
            }
        }
        return trims;
    }

    /**
     * The firmware's LTFT integrates toward the short-term trim while the fuel is STFT x LTFT, so a trim settles at
     * about half of the correction needed. After a move the VE holds the moved trim; what is left is as large as that
     * trim, and the trims learned on the burned VE settle at about half of the moved ones, or larger where the moved
     * ones had not settled. Those honest trims are never taken for the old ones back, at any RPM.
     */
    @Test
    void trimsLearnedOnTheBurnedVeAfterTheMoveAreLeftAlone() {
        double[][][] moved = scattered(5);
        VeTrimDebt debt = new VeTrimDebt(TRIM_FREE, moved, MOVED, null);
        debt.burned(BURNED);
        java.util.Random random = new java.util.Random(6);
        for (int run = 0; run < 50; run++) {
            double[][][] honest = VeApplySequenceTest.FakeEcu.copy(moved);
            for (double[][] bank : honest) {
                for (double[] row : bank) {
                    for (int col = 0; col < row.length; col++) {
                        row[col] = (float) (row[col] * (0.5 + 0.5 * random.nextDouble()));
                    }
                }
            }
            assertEquals(VeTrimDebt.Check.NOT_BACK, debt.check(BURNED, honest), "run " + run);
        }
        double[][][] half = VeApplySequenceTest.FakeEcu.copy(moved);
        for (double[][] bank : half) {
            for (double[] row : bank) {
                for (int col = 0; col < row.length; col++) {
                    row[col] = (float) (row[col] / 2);
                }
            }
        }
        Rig rig = new Rig(half, debt);
        rig.ecu.running = true;
        rig.check.start(0);
        assertEquals(0, rig.ecu.resets);
        assertEquals(VeTrimDebtCheck.NOT_BACK, rig.check.message());
    }

    /**
     * A burned VE on which the in-between upload landed only in part (a link drop, then Tuning adopted the ECU's RAM)
     * still holds raised cells at their old value: the trims back on it belong there. The move is finished by Start,
     * never cleared at any RPM, also with a richer hand edit on top. The whole in-between VE does count.
     */
    @Test
    void aBurnedVeWithThePartlyLandedInBetweenVeKeepsItsTrimsForTheMoveToFinish() {
        byte[][] trimFree = {{10, 10, 10}, {10, 10, 10}};
        byte[][] moved = {{12, 12, 12}, {12, 8, 8}};
        byte[][] bridge = {{12, 12, 12}, {12, 10, 10}};
        byte[][] partial = {{12, 12, 12}, {10, 10, 10}};
        VeTrimDebt debt = new VeTrimDebt(trimFree, OLD, moved, bridge);
        debt.moving = true;
        assertTrue(debt.holdsTrims(partial), "most of it comes from the in-between VE");
        debt.burned(partial);
        assertFalse(debt.containsTrims(partial));
        assertEquals(VeTrimDebt.Check.UNFINISHED, debt.check(partial, OLD));
        Rig rig = new Rig(VeApplySequenceTest.FakeEcu.copy(OLD), debt);
        rig.ramVe = partial;
        rig.ecu.running = true;
        rig.check.start(0);
        assertEquals(VeTrimDebt.Check.UNFINISHED, rig.check.result());
        assertEquals(0, rig.ecu.resets, "a cell at its old value would lose its positive trim");
        byte[][] richer = {{12, 12, 13}, {10, 10, 10}};
        debt.burned(richer);
        assertEquals(VeTrimDebt.Check.UNFINISHED, debt.check(richer, OLD));
        debt.burned(bridge);
        assertEquals(VeTrimDebt.Check.CLEAR, debt.check(bridge, OLD));
    }

    /**
     * A move whose trims and corrections only take fuel out has the trim-free VE as its in-between VE. That VE does not
     * hold the trims: burning it (after an Undo) sends no save and is not remembered, and the trims on it belong.
     */
    @Test
    void aMoveThatOnlyTakesFuelOutDoesNotCountTheTrimFreeVeAsHoldingTheTrims() {
        double[][][] negative = {learned(-0.03), learned(-0.02)};
        byte[][] moved = {{9, 9, 9}, {9, 9, 9}};
        VeTrimDebt debt = new VeTrimDebt(VE0, negative, moved, VE0);
        assertFalse(debt.holdsTrims(VE0));
        assertFalse(debt.savesAfterBurn(VE0));
        assertTrue(debt.holdsTrims(moved));
        assertEquals(VeTrimDebt.Check.BELONG, debt.check(VE0, negative));
        debt.burned(VE0);
        assertFalse(debt.containsTrims(VE0));
        assertEquals(VeTrimDebt.Check.BELONG, debt.check(VE0, negative));
        // A new move from there carries nothing.
        VeTrimDebt next = VeTrimDebt.next(debt, VE0, T2, VE2, null);
        assertEquals(VeTrimDebt.Check.NOT_BACK, next.check(VE2, negative));
    }

    /** A burn of a VE that does not hold the trims replaces the remembered ones in flash. */
    @Test
    void aVeBurnedOverTheOneThatContainsTheTrimsIsForgotten() {
        VeTrimDebt debt = new VeTrimDebt(VE0, T1, VE1, null);
        debt.burned(VE1);
        assertTrue(debt.containsTrims(VE1));
        debt.burned(VE0);
        assertFalse(debt.containsTrims(VE1));
        // VE1 written to RAM again over the flash VE0: the trims are not cleared, nor saved.
        assertEquals(VeTrimDebt.Check.UNKNOWN, debt.check(VE1, T1));
        Rig rig = new Rig(VeApplySequenceTest.FakeEcu.copy(T1), debt);
        rig.ramVe = VE1;
        rig.check.start(0);
        assertEquals(0, rig.ecu.resets);
        assertEquals(0, rig.ecu.saves);
    }

    /**
     * [tag:ve_ecu_restart] A restarted ECU may have got the last Burn: both VEs count as burned until the tune it came
     * up with is read. Only the one in flash may have the old trims cleared and saved.
     */
    @Test
    void theTuneAfterARestartTellsWhichBurnLanded() {
        for (boolean landed : new boolean[]{false, true}) {
            VeTrimDebt debt = new VeTrimDebt(VE0, T1, VE1, null);
            List<String> before = new ArrayList<>(debt.burned());
            debt.burned(VE1);
            debt.saved = true;
            debt.burnUnsure(before, false);
            assertFalse(debt.saved);
            assertTrue(debt.burnIsUnsure());
            assertEquals(VeTrimDebt.Check.CLEAR, debt.check(VE1, T1));
            debt.flashHolds(landed ? VE1 : VE0);
            assertFalse(debt.burnIsUnsure());
            assertEquals(landed ? VeTrimDebt.Check.CLEAR : VeTrimDebt.Check.UNKNOWN, debt.check(VE1, T1));

            // The Burn in doubt took VE1 out of flash.
            VeTrimDebt undone = new VeTrimDebt(VE0, T1, VE1, null);
            undone.burned(VE1);
            before = new ArrayList<>(undone.burned());
            undone.burned(VE0);
            undone.burnUnsure(before, true);
            assertTrue(undone.saved);
            assertEquals(VeTrimDebt.Check.CLEAR, undone.check(VE1, T1));
            undone.flashHolds(landed ? VE0 : VE1);
            assertEquals(landed ? VeTrimDebt.Check.UNKNOWN : VeTrimDebt.Check.CLEAR, undone.check(VE1, T1));
        }
    }

    /**
     * Earlier trims back count twice only where the VE holds them in every cell they raise and is in flash: on a VE of
     * the chained move that is known but not burned, they are neither cleared nor saved.
     */
    @Test
    void earlierTrimsOnAKnownVeThatIsNotBurnedAreLeftAlone() {
        VeTrimDebt second = VeTrimDebt.next(new VeTrimDebt(VE0, T1, VE1, null), VE1, T2, VE2, null);
        assertTrue(second.knows(VE2));
        assertEquals(VeTrimDebt.Check.UNKNOWN, second.check(VE2, T1));
        Rig rig = new Rig(VeApplySequenceTest.FakeEcu.copy(T1), second);
        rig.ramVe = VE2;
        rig.check.start(0);
        assertEquals(0, rig.ecu.resets);
        assertEquals(0, rig.ecu.saves);
        second.burned(VE2);
        assertEquals(VeTrimDebt.Check.CLEAR, second.check(VE2, T1));
    }

    /**
     * A move made with the earlier move's trims back on the VE that contains them (a late load) records them as its
     * own. On that VE they do not belong: the check never says so, and the record stays.
     */
    @Test
    void earlierTrimsTakenByANewMoveAreNeverSaidToBelongToItsStartVe() {
        VeTrimDebt first = new VeTrimDebt(VE0, T1, VE1, null);
        first.burned(VE1);
        assertEquals(VeTrimDebt.Check.CLEAR, first.check(VE1, T1));
        VeTrimDebt second = VeTrimDebt.next(first, VE1, T1, VE2, null);
        VeTrimDebt.Check check = second.check(VE1, T1);
        assertEquals(VeTrimDebt.Check.UNKNOWN, check);
        assertFalse(second.settled(check));
        second.burned(VE2);
        assertEquals(VeTrimDebt.Check.CLEAR, second.check(VE2, T1));
    }

    /** One VE table of 16 cells as the ECU stores them: U16, little endian. */
    private static byte[][] u16(int[] raw) {
        byte[] bytes = new byte[raw.length * 2];
        for (int i = 0; i < raw.length; i++) {
            bytes[2 * i] = (byte) raw[i];
            bytes[2 * i + 1] = (byte) (raw[i] >> 8);
        }
        return new byte[][]{bytes};
    }

    /** Eight trims in the first two rows of a 4 x 4 bank, each its own float32 value. */
    private static double[][][] eight(float... values) {
        double[][][] trims = new double[1][4][4];
        for (int i = 0; i < values.length; i++) {
            trims[0][i / 4][i % 4] = values[i];
        }
        return trims;
    }

    private static int[] moved(int[] ve, double[][][] trims) {
        int[] moved = new int[ve.length];
        for (int i = 0; i < ve.length; i++) {
            moved[i] = (int) Math.round(ve[i] * (1 + trims[0][i / 4][i % 4]));
        }
        return moved;
    }

    private static int[] larger(int[] a, int[] b) {
        int[] larger = new int[a.length];
        for (int i = 0; i < a.length; i++) {
            larger[i] = Math.max(a[i], b[i]);
        }
        return larger;
    }

    /** {@code by} more in the first {@code cells} cells, as live tuning adds fuel where the engine ran. */
    private static int[] plus(int[] ve, int cells, int by) {
        int[] more = ve.clone();
        for (int i = 0; i < cells; i++) {
            more[i] += by;
        }
        return more;
    }

    private static int[] flat(int value) {
        int[] ve = new int[16];
        java.util.Arrays.fill(ve, value);
        return ve;
    }

    private static final double[][][] SMALL = eight(0.0031234f, -0.0042345f, 0.0053456f, 0.0064567f, -0.0035678f,
        0.0046789f, 0.0027891f, -0.0048912f);

    /**
     * Small trims (0.27 % to 0.65 %, 2 to 3 LSB of a VE of 50.0) moved by Start, then live tuning adds 3 % in five of
     * the eight trim cells: far beyond the move, so values alone no longer tell that the VE holds the trims. The record
     * follows VE Autotune's own write: its Burn is remembered and saves the cleared trims, the old trims back on it
     * after a key cycle are cleared; a few hand edits on top keep that.
     */
    @Test
    void aVeLiveTuningWroteFarFromTheMoveStillHoldsTheTrims() {
        int[] free = flat(500);
        int[] moved = moved(free, SMALL);
        int[] live = plus(moved, 5, 15);
        VeTrimDebt debt = VeTrimDebt.next(null, u16(free), SMALL, u16(moved), u16(larger(free, moved)));
        assertNull(debt.writtenVe(), "a new record starts without one");
        assertFalse(debt.holdsTrims(u16(live)), "values alone do not tell");
        debt.moving = true;
        debt.wrote(u16(moved), u16(live));
        assertNull(debt.writtenVe(), "not while the move runs");
        debt.moving = false;
        debt.wrote(u16(moved), u16(live));

        assertTrue(debt.holdsTrims(u16(live)));
        assertTrue(debt.savesAfterBurn(u16(live)));
        assertTrue(debt.knows(u16(live)), "the reset in RAM on it is still owed a save");
        debt.burned(u16(live));
        assertTrue(debt.containsTrims(u16(live)));
        assertEquals(VeTrimDebt.Check.CLEAR, debt.check(u16(live), SMALL));

        int[] edited = live.clone();
        edited[0] += 3;
        edited[6] -= 2;
        edited[12] += 20;
        assertTrue(debt.holdsTrims(u16(edited)), "a few hand edits on top");
        debt.burned(u16(edited));
        assertEquals(VeTrimDebt.Check.CLEAR, debt.check(u16(edited), SMALL));

        assertFalse(debt.holdsTrims(u16(free)), "the trim-free VE");
        assertFalse(debt.holdsTrims(u16(flat(470))), "another tune, leaner");
        assertFalse(debt.holdsTrims(u16(flat(600))), "another tune, far richer");
        debt.wrote(u16(live), u16(free));
        assertArrayEquals(u16(live), debt.writtenVe(), "the trim-free VE never becomes the written VE");
        debt.wrote(u16(flat(470)), u16(flat(480)));
        assertArrayEquals(u16(live), debt.writtenVe(), "nor one written on top of a VE that does not hold them");

        Node node = new Node();
        debt.save(node, SIGNATURE, new int[][]{{18, 32}});
        VeTrimDebt loaded = VeTrimDebt.load(node);
        assertNotNull(loaded);
        assertArrayEquals(u16(live), loaded.writtenVe(), "kept over a console restart");
        assertTrue(loaded.holdsTrims(u16(live)));
        node.setProperty("written_ve", "x,y");
        assertNull(VeTrimDebt.load(node));

        // Live tuning took a raised cell back to its trim-free value: its own choice, not an upload that landed in part.
        int[] back = live.clone();
        back[2] = free[2];
        debt.wrote(u16(live), u16(back));
        debt.burned(u16(back));
        assertTrue(debt.containsTrims(u16(back)));
        int[] editedBack = back.clone();
        editedBack[12] += 5;
        debt.burned(u16(editedBack));
        assertFalse(debt.containsTrims(u16(editedBack)), "edited since: the cell may be a part that did not land");
    }

    /**
     * The in-between VE raises a U16 cell across a multiple of 256 (500 = 0x01F4 to 517 = 0x0205). A burned VE whose
     * cell shares only one byte with its trim-free value is not back at that value: its Burn is remembered. Only the
     * cell exactly at its trim-free value is an upload that landed in part.
     */
    @Test
    void aCellSharingOneByteWithItsTrimFreeValueIsNotTakenForAPartOfTheUploadThatDidNotLand() {
        double[][][] trims = eight(0.0341234f, -0.0042345f, 0.0053456f, 0.0064567f, -0.0035678f, 0.0046789f,
            0.0027891f, -0.0048912f);
        int[] free = flat(500);
        int[] moved = moved(free, trims);
        assertEquals(517, moved[0]);
        int[] bridge = larger(free, moved);
        VeTrimDebt debt = VeTrimDebt.next(null, u16(free), trims, u16(moved), u16(bridge));

        int[] highByte = bridge.clone();
        highByte[0] = 0x01FF;
        assertTrue(debt.holdsTrims(u16(highByte)));
        debt.burned(u16(highByte));
        assertTrue(debt.containsTrims(u16(highByte)), "only the high byte is the trim-free one");

        int[] lowByte = bridge.clone();
        lowByte[0] = 0x02F4;
        assertTrue(debt.holdsTrims(u16(lowByte)));
        debt.burned(u16(lowByte));
        assertTrue(debt.containsTrims(u16(lowByte)), "only the low byte is the trim-free one");

        int[] back = bridge.clone();
        back[0] = free[0];
        assertTrue(debt.holdsTrims(u16(back)));
        debt.burned(u16(back));
        assertFalse(debt.containsTrims(u16(back)), "the cell is at its trim-free value");
    }

    /** VE Autotune's writes after a move that only takes fuel out: the trim-free VE still never holds the trims. */
    @Test
    void writesAfterAMoveThatOnlyTakesFuelOutKeepTheTrimFreeVeApart() {
        double[][][] negative = eight(-0.0131234f, -0.0142345f, -0.0153456f, -0.0164567f, -0.0135678f, -0.0146789f,
            -0.0127891f, -0.0148912f);
        int[] free = flat(500);
        int[] moved = moved(free, negative);
        VeTrimDebt debt = VeTrimDebt.next(null, u16(free), negative, u16(moved), u16(free));
        int[] live = plus(moved, 5, 40);
        debt.wrote(u16(moved), u16(live));
        assertTrue(debt.holdsTrims(u16(live)));
        debt.wrote(u16(live), u16(free));
        assertFalse(debt.holdsTrims(u16(free)));
        assertFalse(debt.savesAfterBurn(u16(free)));
        debt.burned(u16(free));
        assertEquals(VeTrimDebt.Check.BELONG, debt.check(u16(free), negative));
    }

    /**
     * Start moves trims, live tuning adds 5 % in five of the eight trim cells, a second Start moves the trims learned
     * since from that VE. No save landed: after a key cycle the first trims come back on the burned VE of the second
     * move and are cleared. An older VE of the chain still does not hold the second trims.
     */
    @Test
    void aSecondMoveFromALiveTunedVeCarriesTheFirstTrims() {
        double[][][] first = eight(0.0131234f, -0.0142345f, 0.0153456f, 0.0164567f, -0.0135678f, 0.0146789f,
            0.0127891f, -0.0148912f);
        double[][][] second = eight(0.0021234f, -0.0032345f, 0.0023456f, 0.0024567f, -0.0025678f, 0.0026789f,
            0.0027891f, -0.0028912f);
        int[] start = flat(500);
        int[] moved = moved(start, first);
        VeTrimDebt record = VeTrimDebt.next(null, u16(start), first, u16(moved), u16(larger(start, moved)));
        int[] live = plus(moved, 5, 25);
        record.wrote(u16(moved), u16(live));
        int[] moved2 = moved(live, second);
        VeTrimDebt next = VeTrimDebt.next(record, u16(live), second, u16(moved2), u16(larger(live, moved2)));
        assertNull(next.writtenVe(), "a new record starts without one");
        next.burned(u16(moved2));
        assertEquals(VeTrimDebt.Check.CLEAR, next.check(u16(moved2), first));
        assertEquals(VeTrimDebt.Check.CLEAR, next.check(u16(moved2), second));

        int[] live2 = plus(moved2, 5, 25);
        next.wrote(u16(moved2), u16(live2));
        next.burned(u16(live2));
        assertEquals(VeTrimDebt.Check.CLEAR, next.check(u16(live2), first));
        assertFalse(next.holdsTrims(u16(live)), "the VE the second trims belong to");
        assertFalse(next.holdsTrims(u16(moved)), "an older VE of the chain");
        assertFalse(next.holdsTrims(u16(start)));
    }

    private static byte[][] ve(int... cells) {
        byte[][] ve = {new byte[3], new byte[3]};
        for (int i = 0; i < cells.length; i++) {
            ve[i / 3][i % 3] = (byte) cells[i];
        }
        return ve;
    }

    /**
     * [tag:ve_restore_after_move] Restore wrote a VE for trims that came back. A VE holds them when it was made from
     * the one before Restore, not when it was made from Restore's, however near to the moved VE it comes; seen step by
     * step, or by what it has of the two. Over a console restart too.
     */
    @Test
    void theVeRestoreWroteForReturnedTrimsHoldsNone() {
        double[][][] cleared = {new double[8][8], new double[8][8]};
        byte[][] free = ve(50, 50, 50, 50, 50, 50);
        byte[][] moved = ve(54, 54, 54, 54, 54, 54);
        byte[][] before = ve(54, 54, 54, 54, 54, 60);
        VeTrimDebt debt = new VeTrimDebt(free, OLD, moved, null);
        assertEquals(VeTrimDebt.Check.LOST, debt.check(free, cleared));
        debt.restoredFor(OLD, free, before);
        for (int i = 0; i < 2; i++) {
            assertEquals(VeTrimDebt.Check.BELONG, debt.check(free, OLD));
            assertEquals(VeTrimDebt.Check.NOT_BACK, debt.check(free, cleared), "cleared by hand");
            assertFalse(debt.holdsTrims(ve(50, 50, 50, 50, 54, 54)), "some cells edited");
            assertTrue(debt.holdsTrims(before), "an Undo");
            assertTrue(debt.holdsTrims(ve(54, 54, 54, 54, 50, 50)), "an Undo and an edit");
            assertTrue(debt.holdsTrims(ve(55, 55, 55, 55, 55, 61)), "nobody saw how it was made");
            debt.sees(free, false);
            byte[][] scaled = ve(55, 55, 55, 55, 55, 55);
            debt.sees(scaled, true);
            assertFalse(debt.holdsTrims(scaled), "seen as made from Restore's");
            debt.burned(scaled);
            assertEquals(Collections.emptyList(), debt.burned());
            assertEquals(VeTrimDebt.Check.UNKNOWN, debt.check(scaled, OLD));
            debt.sees(before, true);
            debt.sees(scaled, true);
            assertTrue(debt.holdsTrims(scaled), "seen as made from the one before Restore");
            debt.burned(scaled);
            assertEquals(VeTrimDebt.Check.CLEAR, debt.check(scaled, OLD));
            debt.sees(free, true);
            debt.sees(scaled, false);
            assertTrue(debt.holdsTrims(scaled), "the tab was hidden");
            debt.sees(free, true);
            debt.burned(free);
            Node node = new Node();
            debt.save(node, SIGNATURE, LAYOUT);
            debt = VeTrimDebt.load(node);
            assertNotNull(debt);
            node.setProperty("own_ve", "x");
            assertTrue(VeTrimDebt.damaged(node));
        }
    }

    /** Live tuning on the VE the trims belong to: they belong to each VE it writes, up to the moved one itself. */
    @Test
    void whatLiveTuningWritesOnTheVeOfTheTrimsHoldsNone() {
        VeTrimDebt debt = new VeTrimDebt(ve(50, 50, 50, 50, 50, 50), OLD, ve(54, 54, 54, 54, 54, 54), null);
        debt.moving = true;
        debt.belongTo(ve(50, 50, 50, 50, 50, 50));
        assertFalse(debt.moving, "the move is over");
        int[] cells = {50, 50, 50, 50, 50, 50};
        for (int i = 0; i < 6; i++) {
            byte[][] written = ve(cells);
            cells[i] = 54;
            debt.wrote(written, ve(cells));
            debt.burned(ve(cells));
            assertEquals(Collections.emptyList(), debt.burned());
            assertEquals(VeTrimDebt.Check.BELONG, debt.check(ve(cells), OLD));
        }
        // The same in one step, from a VE that a hand edit of the whole table, one cell or half the cells made of it.
        for (byte[][] edited : new byte[][][]{ve(51, 51, 51, 51, 51, 51), ve(52, 50, 50, 50, 50, 50),
            ve(50, 50, 50, 54, 54, 54)}) {
            debt.belongTo(ve(50, 50, 50, 50, 50, 50));
            debt.sees(edited, true);
            debt.wrote(edited, ve(54, 54, 54, 54, 54, 54));
            assertFalse(debt.holdsTrims(ve(54, 54, 54, 54, 54, 54)));
            debt.burned(ve(54, 54, 54, 54, 54, 54));
            assertEquals(Collections.emptyList(), debt.burned());
        }
        // Burned with one cell edited on top, before the tab has seen it.
        debt.belongTo(ve(54, 54, 54, 54, 52, 52));
        debt.burned(ve(55, 54, 54, 54, 52, 52));
        assertEquals(Collections.emptyList(), debt.burned());
    }

    /**
     * Live tuning took most cells of the moved VE back to the values of Start before Restore. It wrote that VE on top
     * of one that holds the trims, so it holds them too, also when an Undo of Restore brings it back.
     */
    @Test
    void theVeFromBeforeRestoreMayHaveMostOfTheRestoredOne() {
        byte[][] before = ve(50, 50, 50, 50, 54, 54);
        VeTrimDebt debt = new VeTrimDebt(ve(50, 50, 50, 50, 50, 50), OLD, ve(54, 54, 54, 54, 54, 54), null);
        debt.wrote(ve(54, 54, 54, 54, 54, 54), before);
        debt.restoredFor(OLD, ve(50, 50, 50, 50, 50, 50), before);
        assertFalse(debt.holdsTrims(ve(50, 50, 50, 50, 50, 50)));
        debt.sees(before, true);
        assertTrue(debt.holdsTrims(before));
    }

    /**
     * Two cells had trims. The others show nothing of them: neither a session's values there, which the moved VE has
     * and Restore's has not, nor a scale by hand made both before Restore and after it.
     */
    @Test
    void onlyTheCellsTheMoveChangedTellOfTheTrims() {
        byte[][] start = ve(50, 50, 50, 50, 50, 50);
        byte[][] tuned = ve(50, 50, 53, 53, 53, 53);
        byte[][] moved = ve(54, 54, 53, 53, 53, 53);
        for (byte[][] seen : new byte[][][]{tuned, ve(51, 51, 54, 54, 54, 54)}) {
            VeTrimDebt debt = new VeTrimDebt(tuned, OLD, moved, null);
            debt.restoredFor(OLD, start, ve(55, 55, 54, 54, 54, 54));
            assertTrue(debt.knows(start));
            debt.sees(seen, true);
            assertFalse(debt.holdsTrims(seen));
            debt.wrote(seen, moved);
            assertFalse(debt.holdsTrims(moved), "live tuning brought it there");
        }
    }

    /**
     * Restore wrote the VE for the trims of the first of two moves, which had trims in other cells. The VE from between
     * the moves holds the first ones, though it is Restore's in all cells the second move changed.
     */
    @Test
    void theVeBetweenTwoMovesHoldsTheFirstTrims() {
        byte[][] start = ve(50, 50, 50, 50, 50, 50);
        byte[][] between = ve(54, 54, 54, 54, 50, 50);
        byte[][] second = ve(54, 54, 54, 54, 54, 54);
        VeTrimDebt debt = VeTrimDebt.next(new VeTrimDebt(start, T1, between, null), between, T2, second, null);
        debt.restoredFor(T1, start, second);
        assertEquals(VeTrimDebt.Check.BELONG, debt.check(start, T1));
        debt.sees(between, true);
        assertEquals(VeTrimDebt.Check.UNKNOWN, debt.check(between, T1));
    }

    private static final int[][] LAYOUT_WIDE = {{18, 8}, {58, 8}};

    /** Two tables whose first cells have these values; the others have 50. */
    private static byte[][] wide(int... cells) {
        byte[][] ve = new byte[2][8];
        for (byte[] table : ve) {
            Arrays.fill(table, (byte) 50);
            for (int i = 0; i < cells.length; i++) {
                table[i] = (byte) cells[i];
            }
        }
        return ve;
    }

    /**
     * The same where the first move changed 2 cells and the second 6 others: the VE from between the moves is Restore's
     * in nearly every cell. It holds the first trims all the same, also with another cell edited and after a console
     * restart. Restore's own VE holds none.
     */
    @Test
    void theVeBetweenASmallMoveAndALargeOneHoldsTheFirstTrims() {
        for (int moved : new int[]{54, 46}) {
            byte[][] start = wide();
            byte[][] between = wide(moved);
            byte[][] second = wide(moved, moved, moved, moved);
            byte[][] edited = wide(moved);
            edited[0][7] = 51;
            VeTrimDebt debt = VeTrimDebt.next(new VeTrimDebt(start, T1, between, null), between, T2, second, null);
            debt.restoredFor(T1, start, second);
            for (int i = 0; i < 2; i++) {
                for (byte[][] ve : new byte[][][]{between, edited}) {
                    for (boolean watched : new boolean[]{true, false}) {
                        debt.sees(start, true);
                        assertEquals(VeTrimDebt.Check.BELONG, debt.check(start, T1), moved + ", Restore's");
                        debt.sees(ve, watched);
                        assertEquals(VeTrimDebt.Check.UNKNOWN, debt.check(ve, T1), moved + ", between the moves");
                        assertEquals(VeTrimDebt.Check.BELONG, debt.check(start, T1), moved + ", Restore's still");
                    }
                }
                Node node = new Node();
                debt.save(node, SIGNATURE, LAYOUT_WIDE);
                debt = VeTrimDebt.load(node);
                assertNotNull(debt);
            }
        }
    }

    /**
     * After such a Restore live tuning starts on the VE from between the moves with the second trims, which belong to
     * it. A VE made from that one holds none of them.
     */
    @Test
    void aStartWithTheSecondTrimsMakesThemTheOnesThatBelong() {
        byte[][] between = wide(54);
        byte[][] second = wide(54, 54, 54, 54);
        byte[][] edited = wide(54);
        edited[0][7] = 51;
        VeTrimDebt debt = VeTrimDebt.next(new VeTrimDebt(wide(), T1, between, null), between, T2, second, null);
        debt.restoredFor(T1, wide(), second);
        debt.sees(between, true);
        assertEquals(VeTrimDebt.Check.BELONG, debt.check(between, T2));
        debt.startsOn(between, T2);
        debt.wrote(between, wide(55, 50, 50, 50, 55, 55, 55, 55));
        debt.sees(edited, true);
        debt.wrote(edited, second);
        assertFalse(debt.holdsTrims(second), "live tuning brought it there");
    }

    /** With a VE that holds the trims in flash the record outlasts the check that finds them on Restore's. */
    @Test
    void theRecordStaysWhileFlashHoldsAVeWithTheTrimsIn() {
        for (int moved : new int[]{54, 46}) {
            byte[][] start = wide();
            byte[][] after = wide(moved, moved, moved, moved);
            VeTrimDebt debt = new VeTrimDebt(start, OLD, after, null);
            debt.restoredFor(OLD, start, after);
            assertTrue(debt.settled(VeTrimDebt.Check.BELONG), moved + ": none burned");
            debt.sees(after, true);
            debt.burned(after);
            debt.sees(start, true);
            assertEquals(VeTrimDebt.Check.BELONG, debt.check(start, OLD));
            assertFalse(debt.settled(VeTrimDebt.Check.BELONG), moved + ": burned with the trims in");
            debt.burned(start);
            assertTrue(debt.settled(VeTrimDebt.Check.BELONG), moved + ": Restore's burned");
        }
    }

    /**
     * Two moves; live tuning starts on the VE the second trims belong to. The second moved VE still holds them, also
     * with no VE burned, and the first trims stay known.
     */
    @Test
    void aStartOnTheVeOfTheSecondTrimsKeepsWhatIsKnownOfTheMoves() {
        VeTrimDebt debt = VeTrimDebt.next(VeTrimDebt.next(null, VE0, T1, VE1, null), VE1, T2, VE2, null);
        assertEquals(VeTrimDebt.Check.UNKNOWN, debt.check(VE2, T2));
        debt.belongTo(VE1);
        assertEquals(VeTrimDebt.Check.BELONG, debt.check(VE1, T2));
        assertEquals(VeTrimDebt.Check.UNKNOWN, debt.check(VE2, T2));
        debt.burned(VE2);
        assertEquals(VeTrimDebt.Check.CLEAR, debt.check(VE2, T2));
        assertEquals(VeTrimDebt.Check.CLEAR, debt.check(VE2, T1));
    }

    /** [tag:ve_restore_after_move] The trims a VE holds: the move's own, then the ones of the move before. */
    @Test
    void whichTrimsAVeHolds() {
        double[][][] newer = {learned(0.06), learned(-0.01)};
        byte[][] twice = {{5, 2, 3}, {4, 9, 6}};
        VeTrimDebt first = debt();
        assertEquals(Collections.singletonList(OLD), first.heldBy(MOVED));
        assertEquals(Collections.emptyList(), first.heldBy(TRIM_FREE));
        VeTrimDebt second = VeTrimDebt.next(first, MOVED, newer, twice, null);
        assertEquals(Arrays.asList(newer, OLD), second.heldBy(twice));
    }

    /** A record made from one that carries all the earlier trims it may still loads. */
    @Test
    void earlierTrimsStayBoundedWhenRestoreMakesTheRecord() {
        VeTrimDebt chain = new VeTrimDebt(VE0, T1, VE1, null);
        byte[][] from = VE1;
        for (int move = 0; move < VeTrimDebt.MAX_EARLIER; move++) {
            byte[][] to = {{(byte) (from[0][0] + 1), (byte) (from[0][1] + 1), 10}, {9, (byte) (from[1][1] + 1), 10}};
            chain = VeTrimDebt.next(chain, from, new double[][][]{learned(0.011 + move * 0.001), learned(0.012)}, to, null);
            from = to;
        }
        Node node = new Node();
        chain.startingWith(VE0, T3, VE1).save(node, SIGNATURE, LAYOUT);
        assertNotNull(VeTrimDebt.load(node));
        node.getConfig().clear();
        chain.restoredFor(T3, VE0, VE1);
        chain.save(node, SIGNATURE, LAYOUT);
        VeTrimDebt loaded = VeTrimDebt.load(node);
        assertNotNull(loaded);
        assertEquals(VeTrimDebt.Check.BELONG, loaded.check(VE0, T3), "trims this record did not know");
    }

    /** [tag:ve_trim_debt_ecu] The VE alone may show that an ECU made this move: a copied tune shows the same. */
    @Test
    void aVeThatOnlyTheMoveMadeSaysThatTheEcuRanIt() {
        double[][][] clear = {trims(0), trims(0)};
        double[][][] own = {learned(0.05), learned(0.05)};
        byte[][] mixed = {{10, 12, 10}, {10, 10, 10}};
        byte[][] near = {{11, 13, 10}, {9, 11, 10}};
        VeTrimDebt debt = new VeTrimDebt(VE0, T1, VE1, new byte[][]{{11, 12, 10}, {10, 11, 10}});
        debt.moving = true;
        for (double[][][] trims : new double[][][][]{null, clear, own}) {
            assertTrue(debt.ranOn(VE1, trims));
            assertTrue(debt.ranOn(debt.bridgeVe, trims), "a move that stopped in between");
            assertTrue(debt.ranOn(mixed, trims), "a write that landed in part");
            assertFalse(debt.ranOn(near, trims), "live tuning takes any ECU there from the same start");
            assertFalse(debt.ranOn(new byte[][]{{7, 7, 7}, {7, 7, 7}}, trims));
            assertFalse(debt.ranOn(new byte[][]{{11, 12, 10}}, trims), "other VE tables");
        }
        debt.moving = false;
        assertTrue(debt.ranOn(debt.bridgeVe, null));
        assertFalse(debt.ranOn(mixed, clear), "a finished move left no part of a write");
        debt.wrote(VE1, near);
        assertTrue(debt.ranOn(near, null), "live tuning's own last VE");
        byte[][] later = {{11, 14, 10}, {9, 11, 10}};
        assertFalse(debt.ranOn(later, null));
        debt.burned(later);
        assertTrue(debt.ranOn(later, null), "burned by this tab");
    }

    /** [tag:ve_trim_debt_ecu] The VE from before says it only without its trims, and only while flash has no other. */
    @Test
    void theVeFromBeforeAMoveSaysItOnlyWithoutTrimsAndUnburned() {
        double[][][] clear = {trims(0), trims(0)};
        VeTrimDebt debt = new VeTrimDebt(VE0, T1, VE1, null);
        assertTrue(debt.ranOn(VE0, clear));
        assertFalse(debt.ranOn(VE0, null), "its trims are not known");
        assertFalse(debt.ranOn(VE0, new double[][][]{learned(0.05), learned(0.05)}), "an ECU with trims of its own");
        debt.moving = true;
        assertTrue(debt.ranOn(VE0, clear));
        debt.moving = false;
        debt.burned(VE1);
        assertFalse(debt.ranOn(VE0, clear), "a new ECU with the starting tune");
    }

    /** [tag:ve_trim_debt_ecu] A record makes room for another one only once its ECU has nothing left to do. */
    @Test
    void aRecordOwesNothingOnceItsVeIsBurnedAndItsTrimsAreSaved() {
        VeTrimDebt debt = new VeTrimDebt(VE0, T1, VE1, null);
        debt.moving = true;
        assertFalse(debt.owesNothing());
        debt.moving = false;
        assertFalse(debt.owesNothing());
        debt.saved = true;
        assertFalse(debt.owesNothing(), "the next power-up brings the VE from before without its trims");
        debt.burned(VE1);
        assertTrue(debt.owesNothing());
        debt.saved = false;
        assertFalse(debt.owesNothing(), "the next power-up brings the trims back");
        debt.saved = true;
        debt.moving = true;
        assertFalse(debt.owesNothing());
    }

    /** [tag:ve_ecu_restart] While a Burn is in doubt, the VE the ECU came up with says what flash holds. */
    @Test
    void theVeAfterARestartSaysWhetherTheMoveWasBurned() {
        VeTrimDebt debt = new VeTrimDebt(VE0, T1, VE1, null);
        assertTrue(debt.unburned(VE0));
        assertTrue(debt.unburned(VE1), "in RAM only");
        List<String> before = new ArrayList<>(debt.burned());
        debt.burned(VE1);
        assertFalse(debt.unburned(VE0));
        debt.burnUnsure(before, false);
        assertTrue(debt.unburned(VE0));
        assertFalse(debt.unburned(VE1));
    }

    /** [tag:ve_trim_debt_ecu] The record is not the one in hand any more, on the same link and in the same run. */
    @Test
    void aCancelledCheckDoesNothingWithALateAnswer() {
        Rig rig = new Rig(VeApplySequenceTest.FakeEcu.copy(OLD));
        rig.ecu.holdStartRead = true;
        rig.check.start(0);
        assertTrue(rig.check.busy());
        rig.check.cancel();
        assertFalse(rig.check.busy());
        rig.ecu.holdStartRead = false;
        rig.ecu.heldStartRead.accept(VeApplySequenceTest.FakeEcu.copy(OLD));
        assertEquals(0, rig.ecu.resets);
        assertNull(rig.check.result());
        assertFalse(rig.check.mayStillOwe());

        Rig cleared = new Rig(VeApplySequenceTest.FakeEcu.copy(OLD));
        cleared.holdResets = true;
        cleared.check.start(0);
        assertEquals(VeTrimDebtCheck.Phase.RESETTING, cleared.check.phase());
        cleared.check.cancel();
        cleared.held.get(0).accept(true);
        assertEquals(0, cleared.ecu.saves);
        assertFalse(cleared.debt.saved);
        assertFalse(cleared.check.mayStillOwe());
    }
}
