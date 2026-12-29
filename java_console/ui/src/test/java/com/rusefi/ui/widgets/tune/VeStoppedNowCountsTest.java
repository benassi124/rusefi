package com.rusefi.ui.widgets.tune;

import com.opensr5.ConfigurationImage;
import com.opensr5.ini.IniFileModel;
import com.rusefi.core.preferences.storage.Node;
import com.rusefi.ini.reader.IniParsingException;
import org.junit.jupiter.api.Test;

import javax.swing.SwingUtilities;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.frame;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [tag:ve_changed_count] screen-6: after Stop the counts under the cell box (the table shown) and the "Now:" line (the
 * other one) count a cell as done exactly when the table marks it Done. Display only.
 */
class VeStoppedNowCountsTest {
    private static final boolean METRIC = true;
    private static final int COL = 1;

    /** A pane with the owner's default limits. */
    private static VeAutotuneLivePaneTest.Rig rig(IniFileModel ini) {
        Node settings = new Node();
        VeLimits.DEFAULTS.save(settings);
        VeAutotuneLivePaneTest.Rig rig = new VeAutotuneLivePaneTest.Rig(ini, VeAutotuneTestModel.image(METRIC), null,
            settings);
        rig.pane.resetConfirm = (parent, text) -> true;
        return rig;
    }

    /** The counts per table, {done, still off, ride more, no data yet}: the rear one shows, so the line has the front. */
    private static List<int[]> nowCounts(VeAutotuneLivePaneTest.Rig rig) {
        assertEquals(0, rig.pane.tableView.shown());
        String text = rig.pane.sessionText();
        rig.pane.showCockpit();
        String box = rig.pane.cockpit.countsForUnitTest().replace('\u00a0', ' ');
        List<int[]> counts = new ArrayList<>();
        counts.add(numbers("Done (\\d+) · Still off (\\d+) · Ride more (\\d+) · No data yet (\\d+)", box));
        counts.add(numbers("Now: Front: (\\d+) done, (\\d+) still off, (\\d+) ride more, (\\d+) no data yet\\.", text));
        return counts;
    }

    private static int[] numbers(String pattern, String text) {
        Matcher m = Pattern.compile(pattern).matcher(text);
        assertTrue(m.matches(), text);
        return new int[]{Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)),
            Integer.parseInt(m.group(4))};
    }

    /** The legend's Done count of the table, from the cells as they are now. */
    private static int legendDone(VeAutotuneLivePaneTest.Rig rig, int table) {
        rig.pane.tableView.cells().invalidate();
        rig.pane.tableView.textForUnitTest(table, VeTableCells.View.VE, 0, 0);
        return rig.pane.tableView.cells().count(table, VeTableCells.Mark.DONE);
    }

    /** Both tables: the line's "done" is the legend's Done; returns the line. */
    private static String agrees(VeAutotuneLivePaneTest.Rig rig, String state) {
        assertFalse(rig.pane.liveActive(), state);
        // The line waits for the result card to close.
        rig.pane.resultCard.ok.doClick();
        List<int[]> counts = nowCounts(rig);
        String now = rig.pane.cockpit.countsForUnitTest() + "; " + rig.pane.sessionText();
        int[] done = {legendDone(rig, 0), legendDone(rig, 1)};
        String what = state + ": " + now + " legend Done " + done[0] + "/" + done[1];
        System.out.println(what);
        assertEquals(done[0], counts.get(0)[0], what);
        assertEquals(done[1], counts.get(1)[0], what);
        return what;
    }

    /** Started and stopped: the session is there and writes no more. */
    private static void startAndStop(VeAutotuneLivePaneTest.Rig rig) {
        rig.frames(frame(METRIC, 2000, 50, 1.0, 1.0), 0.05);
        rig.pane.start.doClick();
        assertTrue(rig.pane.liveActive(), "started");
        rig.pane.start.doClick();
        assertFalse(rig.pane.liveActive(), "stopped");
    }

    /**
     * The rear 90 kPa cell read right, got 6 % more fuel, then {@code since} readings at {@code sinceLambda} of the new
     * fuel; the kept data, rescaled by the change, ask for fuel out.
     */
    private static void written(VeAutotuneLivePaneTest.Rig rig, int since, double sinceLambda) {
        VeAutotune tune = rig.pane.tunesForUnitTest().get(0);
        ConfigurationImage working = rig.ecu.working.clone();
        double[] time = {100};
        int row = VeReversionHighLoadTest.HIGH_ROW;
        double right = tune.ve.values[row][COL];
        VeKeptDataRemovalTest.feed(tune, row, COL, right, 40, true, time);
        double added = Math.round(right * 1.06 * 10) / 10.0;
        tune.writeVe(working, row, COL, added);
        assertEquals(1, tune.reloadVe(working, time[0]).size());
        VeKeptDataRemovalTest.feed(tune, row, COL, added * sinceLambda, since, true, time);
    }

    /** Live tuning holds the engine on target between rows, then Stop: cells read inside the band are Done. */
    @Test
    void afterStopOnTargetTheLineCountsTheLegendsDone() throws Exception, IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.ini();
        SwingUtilities.invokeAndWait(() -> {
            VeAutotuneLivePaneTest.Rig rig = rig(ini);
            Map<String, Double> between = frame(METRIC, 2500, 60, 1.0, 1.0);
            rig.frames(between, 1);
            rig.pane.start.doClick();
            assertTrue(rig.pane.liveActive());
            rig.frames(between, 20);
            rig.frames(frame(METRIC, 2500, 56, 1.0, 1.0), 20);
            rig.pane.start.doClick();
            String what = agrees(rig, "on target");
            assertTrue(legendDone(rig, 0) > 0, what);
        });
    }

    /**
     * The state of [tag:ve_removal_waits_for_since_write] after Stop: a removal that waits is not Done in the table, so
     * not done on the line either, also with the readings since the change on target. It counts as still off once those
     * readings measure it outside its band, else as one to ride more.
     */
    @Test
    void afterStopACheckedCellIsDoneOnTheLineOnlyWhereTheTableMarksItDone() throws Exception, IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.ini();
        int row = VeReversionHighLoadTest.HIGH_ROW;
        Set<String> seen = new TreeSet<>();
        for (double sinceLambda : new double[]{1.05, 1.02, 1.01, 1.0}) {
            for (int since : new int[]{2, 4, 8, 12, 20, 40}) {
                SwingUtilities.invokeAndWait(() -> {
                    VeAutotuneLivePaneTest.Rig rig = rig(ini);
                    startAndStop(rig);
                    written(rig, since, sinceLambda);
                    VeTableCells.Source source = rig.pane.tableView.cells().source();
                    VeCellProposal cell = source.proposal(0, row, COL);
                    String state = String.format(java.util.Locale.ROOT, "lambda %.2f, %d since: %s checking %b, "
                        + "build-up %s, box '%s'", sinceLambda, since, cell.status, cell.checking,
                        VeTableCells.buildUp(source, 0, row, COL, cell),
                        VeCockpit.detail(source, 0, row, COL, VeTableCells.View.CHANGE));
                    agrees(rig, state);
                    if (cell.checking && cell.status != VeCellProposal.Status.WITHIN_DEADBAND) {
                        int[] rear = nowCounts(rig).get(0);
                        assertEquals(0, rear[0], state);
                        boolean measured = VeTableCells.buildUp(source, 0, row, COL, cell)
                            == VeTableCells.BuildUp.MEASURED;
                        assertEquals(measured ? 1 : 0, rear[1], state);
                        assertEquals(measured ? 0 : 1, rear[2], state);
                        seen.add(measured ? "still off" : "ride more");
                    }
                });
            }
        }
        assertEquals("[ride more, still off]", seen.toString());
    }
}
