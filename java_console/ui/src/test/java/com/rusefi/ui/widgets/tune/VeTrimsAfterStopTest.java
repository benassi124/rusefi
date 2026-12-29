package com.rusefi.ui.widgets.tune;

import com.rusefi.ini.reader.IniParsingException;
import com.rusefi.ui.widgets.tune.VeCellNeed.Look;
import org.junit.jupiter.api.Test;

import static com.rusefi.ui.widgets.tune.VeTrimRide.REAR;
import static org.junit.jupiter.api.Assertions.*;

/**
 * [tag:ve_after_stop] Live tuning judges a cell by the VE alone: the trims the ECU has learned are not part of it. After
 * Stop the screen judges it the same way, as the next Start does; a preview counts the trims in, as Apply moves them.
 */
class VeTrimsAfterStopTest {
    /** {trims in %, "Leave alone within" in %}, the counts live, and the counts in a preview after Stop. */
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
    void theCountsStayAtStopAndAtTheNextStart() throws Exception, IniParsingException {
        for (Object[] c : CASES) {
            VeTrimRide.on((Double) c[0], (Double) c[1], ride -> {
                String at = "trims " + c[0] + " %, band " + c[1] + " %";
                ride.start();
                ride.ride();
                ride.upToDate();
                assertEquals(c[2], ride.counts(), at + ": live");
                ride.stop();
                assertEquals(c[2], ride.counts(), at + ": after Stop");
                ride.start();
                assertEquals(c[2], ride.counts(), at + ": the next Start");
                ride.stop();
                ride.rig.pane.preview.doClick();
                ride.upToDate();
                assertEquals(c[3], ride.counts(), at + ": a preview");
                ride.rig.pane.preview.doClick();
                ride.upToDate();
                assertEquals(c[3], ride.counts(), at + ": the preview paused");
                ride.start();
                assertEquals(c[2], ride.counts(), at + ": Start after the preview");
            });
        }
    }

    /** A cell whose VE is right: its hover text says that it is done, and the next Start leaves it alone. */
    @Test
    void theHoverTextNamesNoChangeTheNextStartDoesNotMake() throws Exception, IniParsingException {
        for (double trim : new double[]{8, -8}) {
            VeTrimRide.on(trim, 2, ride -> {
                ride.start();
                ride.ride();
                ride.stop();
                assertEquals(54, ride.ve(REAR, 1, 1), 1e-9);
                assertEquals(Look.DONE, ride.look(REAR, 1, 1));
                String says = "Done: reads within ± 2 % AFR error of its target without the ECU's trim, so it is left "
                    + "alone; 8 % added so far.";
                assertTrue(ride.hover(REAR, 1, 1).contains(says), ride.hover(REAR, 1, 1));
                ride.start();
                ride.hold(1, 1, 20);
                assertEquals(54, ride.ve(REAR, 1, 1), 1e-9, "the next Start leaves the cell alone");
            });
        }
    }
}
