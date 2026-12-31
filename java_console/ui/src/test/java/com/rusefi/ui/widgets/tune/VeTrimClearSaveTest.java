package com.rusefi.ui.widgets.tune;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.trims;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** [tag:ve_trim_clear_save_owed] What is owed, without a pane; {@link VeTrimClearUnsavedTest} has the engine's side. */
class VeTrimClearSaveTest {
    private static final int CELLS = 9;
    private double time;
    private int restarts;
    private final List<Consumer<Boolean>> answers = new ArrayList<>();
    private VeApplySequenceTest.FakeEcu ecu;
    private VeTrimClearSave save;

    @BeforeEach
    void setUp() {
        ecu = new VeApplySequenceTest.FakeEcu(VeAutotuneTestModel.image(true), new double[][][]{trims(0), trims(0)}) {
            @Override
            public void saveTrims(Consumer<Boolean> result) {
                saves++;
                answers.add(result);
            }
        };
        save = new VeTrimClearSave(ecu, () -> time, new VeTrimClearSave.Facts() {
            @Override
            public int restarts() {
                return restarts;
            }
        });
    }

    /** A clear of {@link #CELLS} cells whose zeros the ECU took. */
    private VeTrimClear.Record cleared() {
        VeTrimClear.Record clear = new VeTrimClear.Record(0, 1, "Rear", 0, Double.NaN, 4000, 90, "kPa", 0.14);
        for (int i = 0; i < CELLS; i++) {
            zero(clear, i / 3, i % 3, true);
        }
        return clear;
    }

    private void zero(VeTrimClear.Record clear, int row, int col, Boolean answer) {
        VeLeanRescue.Cell cell = new VeLeanRescue.Cell(row, col, -0.125, 4000, 90);
        clear.planned.add(cell);
        save.asked(clear, cell).answered(answer);
    }

    private void at(double time) {
        this.time = time;
        save.tick();
    }

    /** A 0 that was never sent owes nothing; one the ECU refused or did not answer may have arrived. */
    @Test
    void aZeroThatMayHaveGoneOutIsOwedItsSave() {
        VeTrimClear.Record clear = new VeTrimClear.Record(0, 1, "Rear", 0, Double.NaN, 4000, 90, "kPa", 0.14);
        zero(clear, 0, 0, null);
        assertFalse(save.owes());
        zero(clear, 0, 1, false);
        at(0);
        assertEquals(1, ecu.saves);
        answers.get(0).accept(true);
        assertFalse(save.owes());
        assertTrue(clear.saved);
        save.asked(clear, new VeLeanRescue.Cell(0, 2, -0.125, 4000, 90));
        at(0.9);
        assertEquals(1, ecu.saves, "its answer may still come");
        at(1.1);
        assertEquals(2, ecu.saves);
    }

    /** A 0 that goes out while the save is on its way needs another one; the clear before it is saved. */
    @Test
    void aZeroAfterTheSaveWentOutIsStillOwed() {
        VeTrimClear.Record first = cleared();
        at(0);
        VeTrimClear.Record second = cleared();
        answers.get(0).accept(true);
        assertTrue(first.saved);
        assertNull(second.saved);
        assertTrue(save.owes());
        at(0.1);
        answers.get(1).accept(true);
        assertTrue(second.saved);
        assertFalse(save.owes());
    }

    /** The answer to a save that was given up counts: the ECU took it after the zeros. */
    @Test
    void aLateAnswerStillCounts() {
        VeTrimClear.Record clear = cleared();
        at(0);
        at(3.6);
        assertEquals(VeTrimClearSave.NOT_SAVED, save.note());
        at(8.5);
        assertEquals(1, ecu.saves);
        at(8.7);
        assertEquals(2, ecu.saves);
        answers.get(0).accept(true);
        assertTrue(clear.saved);
        assertNull(save.note());
        at(100);
        assertEquals(2, ecu.saves);
    }

    /** The answer from before a restart says nothing of zeros written after it. */
    @Test
    void anAnswerCountsOnlyForItsOwnRunOfTheEcu() {
        cleared();
        at(0);
        restarts++;
        VeTrimClear.Record later = cleared();
        answers.get(0).accept(true);
        assertNull(later.saved);
        assertTrue(save.owes());
    }

    /**
     * A save sent after a restart covers the zeros of this run of the ECU, not those from before it: whether they are
     * still there only a read tells, and here the old trims are back.
     */
    @Test
    void aSaveCoversOnlyTheZerosOfItsOwnRunOfTheEcu() {
        VeTrimClear.Record first = cleared();
        save.burned();
        restarts++;
        VeTrimClear.Record second = cleared();
        save.send(ok -> { });
        answers.get(0).accept(true);
        assertTrue(second.saved);
        assertNull(first.saved);
        assertTrue(save.owes());
        ecu.trims[0] = trims(-0.125);
        at(10);
        assertTrue(first.lost);
        assertFalse(save.owes());
        assertEquals(1, ecu.saves);
        assertNotNull(save.note());
    }

    /**
     * Back on another connection, the trims read decide: most cells still at 0 are zeros in the ECU's RAM although it
     * learned one since; most cells back are the trims of its flash although that one held a 0 in one of them.
     */
    @Test
    void mostCellsSayWhetherTheZerosAreStillThere() {
        for (boolean restarted : new boolean[]{false, true}) {
            setUp();
            answers.clear();
            VeTrimClear.Record clear = cleared();
            ecu.trims[0] = trims(restarted ? -0.1 : 0);
            ecu.trims[0][1][1] = restarted ? 0 : -0.03;
            ecu.connection = new Object();
            at(10);
            assertEquals(restarted ? 0 : 1, ecu.saves);
            assertEquals(restarted, clear.lost);
            assertEquals(!restarted, save.owes());
            assertNull(save.note(), "the VE in flash is the one from before");
        }
    }

    /** Stored trims may still land: the read is repeated, and no save goes out until the load is proven. */
    @Test
    void withoutAProvenLoadNothingIsSavedAfterAReconnect() {
        cleared();
        ecu.connection = new Object();
        ecu.load = VeLtftTrims.Load.UNPROVEN;
        for (int i = 0; i <= 200; i++) {
            at(10 + i * 0.1);
        }
        assertEquals(0, ecu.saves);
        assertTrue(ecu.reads >= 4 && ecu.reads <= 6, ecu.reads + " reads in 20 s");
        ecu.load = VeLtftTrims.Load.LOADED;
        at(36);
        assertEquals(1, ecu.saves);
    }

    /** A session on an ECU with other firmware: the zeros went to another ECU, which is not here to save them. */
    @Test
    void anotherFirmwareOwesNothing() {
        cleared();
        save.sessionStarts(true);
        assertTrue(save.owes());
        save.sessionStarts(false);
        assertFalse(save.owes());
        at(10);
        assertEquals(0, ecu.saves);
    }
}
