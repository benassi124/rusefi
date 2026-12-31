package com.rusefi.ui.widgets.tune;

import com.rusefi.ini.reader.IniParsingException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.trims;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [tag:ve_lean_rescue] A trim clear that ends without the ECU's save. The clear at the lean cell also sets the trims of its neighbours to 0,
 * and one of them had a minus trim that was right: its VE is rich by itself. Live tuning takes that fuel out of the VE,
 * Stop burns it, and the next key cycle loads the trims the ECU's flash holds.
 */
class VeTrimClearUnsavedTest {
    private static final int REAR = VeTrimRide.REAR;
    /** 4000 rpm, 90 kPa: its VE is right, so its trim makes it lean. */
    private static final int ROW = 3;
    private static final int COL = 3;
    /** 5000 rpm, 90 kPa: its VE is rich by the trim, so with the trim its fuel is right. */
    private static final int NEXT = 4;
    private static final double TRIM = -0.125;
    /** Seconds per piece on the ECU's link: a read takes four. */
    private static final double PIECE = 0.05;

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

    /** The engine at the lean cell until the clear is in this step, with this many cells written. */
    private static void until(VeTrimRide ride, VeTrimClear.Step step, int written) {
        for (int i = 0; i < 200 && !(ride.rig.pane.trimClear.step() == step
                && ride.rig.ecu.trimWrites.size() >= written); i++) {
            ride.hold(ROW, COL, VeAutotunePane.TEST_FRAME_SECONDS);
        }
        assertEquals(step, ride.rig.pane.trimClear.step());
        assertEquals(0, ride.rig.ecu.saves);
    }

    /** Live tuning at the neighbour, which runs rich without its trim, and Stop, which burns. */
    private static void tunesTheNeighbourAndStops(VeTrimRide ride) {
        ride.hold(ROW, NEXT, 25);
        assertEquals(VeAutotuneTestModel.REAR_VE * (1 + TRIM), ride.ve(REAR, ROW, NEXT), 0.3, "live tuning took it out");
        assertEquals(1, ride.lambda(REAR, ROW, NEXT), 0.01, "right without its trim");
        int burns = ride.burns;
        ride.stop();
        ride.hold(ROW, COL, 1);
        assertEquals(burns + 1, ride.burns);
    }

    private static void assertLeanAfterAKeyCycle(VeTrimRide ride, String at) {
        assertEquals(0, ride.rig.ecu.saves, at + "never saved");
        ride.keyCycle();
        assertEquals(TRIM, ride.rig.ecu.trims[REAR][ROW][NEXT], 0, at);
        assertEquals(1 / (1 + TRIM), ride.lambda(REAR, ROW, NEXT), 0.01, at);
    }

    /** Stop between the cell writes and the save; a second Start on the same power-up tunes the neighbour. */
    @Test
    void stopBeforeTheSaveLeavesTheNeighbourLeanAfterAKeyCycle() throws Exception, IniParsingException {
        for (VeTrimClear.Step step : new VeTrimClear.Step[]{VeTrimClear.Step.WRITING, VeTrimClear.Step.CHECKING}) {
            on(ride -> {
                until(ride, step, step == VeTrimClear.Step.WRITING ? 5 : 9);
                ride.stop();
                ride.hold(ROW, COL, 1);
                start(ride);
                tunesTheNeighbourAndStops(ride);
                assertLeanAfterAKeyCycle(ride, "Stop while " + step + ": ");
            });
        }
    }

    /**
     * The same with closed loop correcting all the time: the clear that goes by the short-term trim ends the same way.
     */
    @Test
    void withClosedLoopOnStopBeforeTheSaveLeavesTheNeighbourLeanAfterAKeyCycle() throws Exception, IniParsingException {
        on(ride -> {
            ride.correctionLimit = 0.25;
            until(ride, VeTrimClear.Step.CHECKING, 9);
            assertFalse(ride.rig.pane.trimClear.records().get(0).loopOff());
            ride.stop();
            ride.hold(ROW, COL, 1);
            start(ride);
            tunesTheNeighbourAndStops(ride);
            assertLeanAfterAKeyCycle(ride, "closed loop on, Stop while CHECKING: ");
        }, VeTrimRide.With.CLOSED_LOOP);
    }

    /** The read-back fails: the clear ends there, and the session goes on. */
    @Test
    void aFailedReadBackLeavesTheNeighbourLeanAfterAKeyCycle() throws Exception, IniParsingException {
        on(ride -> {
            until(ride, VeTrimClear.Step.WRITING, 1);
            ride.rig.ecu.readWorks = false;
            ride.hold(ROW, COL, 2);
            assertFalse(ride.rig.pane.trimClear.busy());
            assertEquals("the read-back failed", ride.rig.pane.trimClear.records().get(0).ended);
            ride.rig.ecu.readWorks = true;
            tunesTheNeighbourAndStops(ride);
            assertLeanAfterAKeyCycle(ride, "read-back failed: ");
        });
    }

    /**
     * A VE write that comes due while the cells are written and that the ECU takes 6 s for: the read-back waits for the
     * link for 5 s and then never goes out.
     */
    @Test
    void aSlowVeWriteBeforeTheReadBackLeavesTheNeighbourLeanAfterAKeyCycle() throws Exception, IniParsingException {
        on(ride -> {
            VeAutotunePane pane = ride.rig.pane;
            ride.hold(ROW, COL, 1.2);
            // The front turns lean by its VE, so its write comes due while the rear's trims are cleared.
            ride.needs[VeTrimRide.FRONT][ROW][COL] = 1.12;
            until(ride, VeTrimClear.Step.WRITING, 1);
            ride.rig.ecu.upload = false;
            ride.hold(ROW, COL, 6);
            VeTrimClear.Record clear = pane.trimClear.records().get(0);
            assertEquals("a VE write needed the link", clear.ended);
            assertFalse(clear.checked);
            assertFalse(pane.trimClear.busy());
            assertEquals(0, ride.rig.ecu.trims[REAR][ROW][NEXT], 0, "the neighbour's trim was among the cells written");
            ride.rig.ecu.upload = true;
            ride.rig.ecu.write();
            tunesTheNeighbourAndStops(ride);
            assertLeanAfterAKeyCycle(ride, "read-back held back: ");
        });
    }

    /** The same VE write a moment later: the read-back is through, and the save waits for 5 s and never goes out. */
    @Test
    void aSlowVeWriteBeforeTheSaveLeavesTheNeighbourLeanAfterAKeyCycle() throws Exception, IniParsingException {
        on(ride -> {
            VeAutotunePane pane = ride.rig.pane;
            VeApplySequenceTest.FakeEcu ecu = ride.rig.ecu;
            ecu.link = null;
            ecu.afterTrimWrite = () -> ecu.holdReads = true;
            until(ride, VeTrimClear.Step.CHECKING, 9);
            ecu.upload = false;
            ride.needs[VeTrimRide.FRONT][ROW][COL] = 1.12;
            for (int i = 0; i < 80 && !pane.writer.inFlight(); i++) {
                ride.hold(ROW, COL, VeAutotunePane.TEST_FRAME_SECONDS);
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
            ecu.upload = true;
            ecu.write();
            tunesTheNeighbourAndStops(ride);
            assertLeanAfterAKeyCycle(ride, "save held back: ");
        });
    }
}
