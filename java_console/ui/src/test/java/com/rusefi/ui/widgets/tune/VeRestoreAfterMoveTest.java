package com.rusefi.ui.widgets.tune;

import com.rusefi.ini.reader.IniParsingException;
import org.junit.jupiter.api.Test;

import static com.rusefi.ui.widgets.tune.VeStartFuelRide.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Restore starting VE after a session, once Apply to ECU or Move trims moved the ECU's learned trims into the VE and
 * cleared them: the fuel of every cell against Start, both cylinders.
 */
class VeRestoreAfterMoveTest {
    private static final int[][] CELLS = {SESSION, PREVIEW, NEVER, HIGH};

    /**
     * Wrong: Restore writes the VE of Start as it was, but the trims that made up the fuel of Start are cleared by now.
     * With trims of +8 % every cell ends about 7.5 % lean against Start, with -8 % about 8.5 % rich, whether it was
     * ridden or not, and that is burned. It has to bring back the fuel of Start.
     */
    private static void restored(VeStartFuelRide ride, double trim) {
        ride.restore();
        for (int table = 0; table < 2; table++) {
            for (int[] cell : CELLS) {
                assertEquals(table == REAR ? 50 : 60, ride.ve(table, cell), 1e-9);
                assertEquals(trim > 0 ? -7.5 : 8.5, ride.percent(table, cell), 0.15);
            }
        }
        assertEquals("The starting VE is back in the ECU. Live tuning stopped.",
            plain(ride.rig.pane.liveState.getText()));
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
}
