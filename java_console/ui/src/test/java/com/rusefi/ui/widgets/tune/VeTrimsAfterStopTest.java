package com.rusefi.ui.widgets.tune;

import com.rusefi.ini.reader.IniParsingException;
import com.rusefi.ui.widgets.tune.VeCellNeed.Look;
import org.junit.jupiter.api.Test;

import static com.rusefi.ui.widgets.tune.VeTrimRide.REAR;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Live tuning judges a cell by the VE alone: the trims the ECU has learned are not part of it. After Stop the screen
 * counts those trims in, and cells that were done read as off by them, though the next Start changes nothing there.
 */
class VeTrimsAfterStopTest {
    /** {trims in %, "Leave alone within" in %}, the counts live, and the counts after Stop. */
    private static final Object[][] CASES = {
        {8.0, 2.0, "12 done, 0 still off", "0 done, 12 still off"},
        {-3.0, 2.0, "12 done, 0 still off", "0 done, 12 still off"},
        // Live tuning holds the cells it would make leaner under a negative trim, so those four are not done.
        {-8.0, 2.0, "8 done, 4 still off", "0 done, 12 still off"},
        {8.0, 5.0, "12 done, 0 still off", "2 done, 10 still off"},
        {-3.0, 5.0, "12 done, 0 still off", "10 done, 2 still off"},
        {-8.0, 5.0, "12 done, 0 still off", "0 done, 12 still off"},
    };

    @Test
    void theCountsFallAtStopAndTheNextStartBringsThemBack() throws Exception, IniParsingException {
        for (Object[] c : CASES) {
            VeTrimRide.on((Double) c[0], (Double) c[1], ride -> {
                String at = "trims " + c[0] + " %, band " + c[1] + " %";
                ride.start();
                ride.ride();
                ride.upToDate();
                assertEquals(c[2], ride.counts(), at + ": live");
                ride.stop();
                assertEquals(c[3], ride.counts(), at + ": after Stop");
                ride.start();
                assertEquals(c[2], ride.counts(), at + ": the next Start");
            });
        }
    }

    /** A cell whose VE is right: its hover text says that a new Start changes it, and the new Start does not. */
    @Test
    void theHoverTextNamesAChangeTheNextStartDoesNotMake() throws Exception, IniParsingException {
        for (double trim : new double[]{8, -8}) {
            VeTrimRide.on(trim, 2, ride -> {
                ride.start();
                ride.ride();
                ride.stop();
                assertEquals(54, ride.ve(REAR, 1, 1), 1e-9);
                assertEquals(Look.STILL_OFF, ride.look(REAR, 1, 1));
                String says = trim > 0 ? "Needs about 7.4 % less fuel; a new Start takes out 7.4 %; 8 % added so far."
                    : "Needs about 8.7 % more fuel; a new Start adds 8.7 %; 8 % added so far.";
                assertTrue(ride.hover(REAR, 1, 1).contains(says), ride.hover(REAR, 1, 1));
                ride.start();
                ride.hold(1, 1, 20);
                assertEquals(54, ride.ve(REAR, 1, 1), 1e-9, "the next Start leaves the cell alone");
            });
        }
    }
}
