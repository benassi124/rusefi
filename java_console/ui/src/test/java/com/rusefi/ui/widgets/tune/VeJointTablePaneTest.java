package com.rusefi.ui.widgets.tune;

import com.opensr5.ini.IniFileModel;
import com.rusefi.core.preferences.storage.Node;
import com.rusefi.ini.reader.IniParsingException;
import com.rusefi.ui.widgets.tune.VeCellNeed.Look;
import com.rusefi.ui.widgets.tune.VeTableCells.View;
import org.junit.jupiter.api.Test;

import javax.swing.SwingUtilities;
import java.awt.Dimension;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.frame;
import static org.junit.jupiter.api.Assertions.*;

/**
 * [tag:ve_joint_table] The joint table in the pane: the counts, the lines, the cell box, the headings and the result
 * card's Show follow it, and what live tuning writes does not.
 */
class VeJointTablePaneTest {
    private static final boolean METRIC = true;
    private static final int REAR = 0;
    private static final int FRONT = 1;
    private static final int BOTH = 2;

    private interface OnRig {
        void run(VeAutotuneLivePaneTest.Rig rig);
    }

    private static void onRig(OnRig test) throws Exception, IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.ini();
        VeTestFonts.inTheConsole(() -> test.run(joint(ini, new Node())));
    }

    /** A pane too narrow for two tables, in the To do view with Both chosen. */
    private static VeAutotuneLivePaneTest.Rig joint(IniFileModel ini, Node settings) {
        VeAutotuneLivePaneTest.Rig rig = new VeAutotuneLivePaneTest.Rig(ini, VeAutotuneTestModel.image(METRIC), null,
            settings);
        rig.pane.statusClock = () -> rig.time;
        rig.pane.tableView.cylinders[BOTH].doClick();
        rig.pane.tableView.setView(View.TODO);
        for (int width = 1000; width >= 400 && !rig.pane.tableView.showsJoint(); width -= 50) {
            layout(rig, width, 600);
        }
        assertTrue(rig.pane.tableView.showsJoint(), "two tables do not fit");
        return rig;
    }

    private static void layout(VeAutotuneLivePaneTest.Rig rig, int width, int height) {
        rig.pane.setSize(width, height);
        for (int pass = 0; pass < 3; pass++) {
            VeTableViewTest.layout(rig.pane);
        }
    }

    /** What the pane's timer does, with the looks taken again: the stored ones may be 200 ms old. */
    private static void refresh(VeAutotuneLivePaneTest.Rig rig) {
        rig.pane.tableView.cells().invalidate();
        rig.pane.refresh();
        rig.pane.showStatus();
        rig.pane.showSession(true);
    }

    private static void start(VeAutotuneLivePaneTest.Rig rig) {
        rig.frames(at(1.0, 1.0), 1);
        rig.pane.start.doClick();
        assertTrue(rig.pane.liveActive(), rig.notes.toString());
    }

    /** At 2000 rpm and 50 kPa, below the rows where nobody is asked to hold. */
    private static Map<String, Double> at(double rear, double front) {
        return frame(METRIC, 2000, 50, rear, front);
    }

    /** Cells done in both, in one, still off and hardly measured. */
    private static void ride(VeAutotuneLivePaneTest.Rig rig) {
        start(rig);
        rig.frames(at(1.0, 1.0), 6);
        rig.frames(frame(METRIC, 3000, 70, 1.0, 1.12), 3);
        rig.frames(frame(METRIC, 4000, 50, 1.12, 1.0), 2);
        refresh(rig);
    }

    private static String cockpit(VeAutotuneLivePaneTest.Rig rig) {
        return rig.pane.cockpit.countsForUnitTest().replace('\u00a0', ' ');
    }

    /** The tables' looks taken cell by cell: "Done 2 · Still off 1 · ...", and those that cannot be tuned. */
    private static int[] jointLooks(VeAutotuneLivePaneTest.Rig rig) {
        int[] counts = new int[Look.values().length];
        VeTableCells.Table rear = rig.pane.tableView.cells().tables[REAR];
        VeTableCells.Table front = rig.pane.tableView.cells().tables[FRONT];
        for (int row = 0; row < rear.rows; row++) {
            for (int col = 0; col < rear.cols; col++) {
                counts[VeJointNeed.of(rear.need[row][col].look, rear.error[row][col], front.need[row][col].look,
                    front.error[row][col]).look.ordinal()]++;
            }
        }
        return counts;
    }

    private static String line(VeAutotuneLivePaneTest.Rig rig, int table) {
        VeTableCells cells = rig.pane.tableView.cells();
        return rig.pane.tableView.grids.get(table).name + ": " + cells.count(table, Look.DONE) + " done, "
            + cells.count(table, Look.STILL_OFF) + " still off, " + cells.count(table, Look.RIDE_MORE) + " ride more";
    }

    /** Every cell once under the cell box, and each cylinder's own numbers under the table. */
    @Test
    void theCountsTakeEachCellOnce() throws Exception, IniParsingException {
        onRig(rig -> {
            ride(rig);
            VeTableCells cells = rig.pane.tableView.cells();
            int[] looks = jointLooks(rig);
            assertEquals("Done " + looks[0] + " · Still off " + looks[1] + " · Ride more " + looks[2] + " · No data yet "
                + looks[3], cockpit(rig));
            assertEquals(20, Arrays.stream(looks).sum());
            assertTrue(looks[0] > 0 && looks[2] > 0, cockpit(rig));
            assertTrue(looks[0] < cells.count(REAR, Look.DONE) && looks[0] < cells.count(FRONT, Look.DONE),
                "done only where both are");
            assertEquals(line(rig, REAR) + "; " + line(rig, FRONT) + ".", rig.pane.sessionArea.text());
            assertEquals("Cannot be tuned now " + looks[4],
                rig.pane.tableView.needLegend.get(Look.CANNOT).getText());

            // Two tables again: their sum, as in the other views.
            layout(rig, 1900, 1200);
            assertFalse(rig.pane.tableView.showsJoint());
            refresh(rig);
            assertTrue(cockpit(rig).startsWith("Done " + (cells.count(REAR, Look.DONE) + cells.count(FRONT, Look.DONE))
                + " · "), cockpit(rig));
            assertEquals(line(rig, REAR) + "; " + line(rig, FRONT) + ".", rig.pane.sessionArea.text());
        });
    }

    @Test
    void theCountsTipNamesTheJointTable() {
        assertTrue(VeCockpit.COUNTS_TIP.startsWith("Cells of the table shown, both tables in the Both view, by what they "
            + "still need; where one table stands for both cylinders each cell counts once, Done where both are done. The "
            + "To do view shows which."), VeCockpit.COUNTS_TIP);
    }

    private static VeCellTarget.Target box(VeAutotuneLivePaneTest.Rig rig) {
        assertEquals(1, rig.pane.cockpit.target.targets().size());
        return rig.pane.cockpit.target.targets().get(0);
    }

    private static boolean done(VeAutotuneLivePaneTest.Rig rig, int table) {
        return rig.pane.tableView.cells().source().proposal(table, 1, 1).status
            == VeCellProposal.Status.WITHIN_DEADBAND;
    }

    /**
     * One box, for the cylinder with work left: it changes over once that one was done for a moment, in which it asks to
     * hold for the other one, then says that both are.
     */
    @Test
    void theBoxFollowsTheCylinderWithWorkLeft() throws Exception, IniParsingException {
        onRig(rig -> {
            start(rig);
            assertEquals("Rear", box(rig).name);
            boolean changedOver = false;
            double neededWork = rig.time;
            for (int i = 0; i < 400 && !(done(rig, REAR) && done(rig, FRONT)); i++) {
                rig.frames(at(1.0, done(rig, REAR) ? 1.0 : 1.12), VeAutotunePane.TEST_FRAME_SECONDS);
                rig.pane.refresh();
                rig.pane.showStatus();
                if (done(rig, REAR) && !done(rig, FRONT)) {
                    boolean over = rig.time - neededWork >= VeTableView.BOX_STAYS_SECONDS - 1e-6;
                    changedOver |= over;
                    assertEquals(over ? "Front" : "Rear", box(rig).name, rig.time - neededWork + " s after Rear's work");
                    if (!over) {
                        assertEquals("Rear done - hold for Front", box(rig).status);
                    }
                } else if (!done(rig, REAR)) {
                    neededWork = rig.time;
                    assertEquals("Rear", box(rig).name, "it does not run after the other one");
                }
                assertEquals(1, box(rig).aim.row());
            }
            assertTrue(changedOver);
            assertTrue(done(rig, REAR) && done(rig, FRONT));
            assertEquals("Front", box(rig).name, "stays with the cell");
            assertEquals(VeBothCells.BOTH_DONE, box(rig).status);
            // Away and back: the first one again.
            rig.frames(frame(METRIC, 4000, 90, 1.0, 1.0), 3);
            rig.frames(at(1.0, 1.0), 3);
            assertEquals("Rear", box(rig).name);
            assertEquals(VeBothCells.BOTH_DONE, box(rig).status);
        });
    }

    private static String letters(VeAutotuneLivePaneTest.Rig rig) {
        return rig.pane.tableView.joint.cellText(1, 1);
    }

    /** The pane's timer after each frame, for this long. */
    private static void ride(VeAutotuneLivePaneTest.Rig rig, Map<String, Double> frame, double seconds,
                             Runnable eachFrame) {
        for (double end = rig.time + seconds; rig.time < end - 1e-6; ) {
            rig.frames(frame, VeAutotunePane.TEST_FRAME_SECONDS);
            refresh(rig);
            eachFrame.run();
        }
    }

    /**
     * A cylinder whose wideband is dead keeps its letter, and the box goes to the other one: that one's data, and once
     * it is done to move on and why, as its own table says it.
     */
    @Test
    void theBoxPassesOverADeadWideband() throws Exception, IniParsingException {
        onRig(first -> {
            IniFileModel ini = first.ini;
            for (int dead : new int[]{REAR, FRONT}) {
                VeAutotuneLivePaneTest.Rig rig = joint(ini, new Node());
                start(rig);
                Map<String, Double> frame = at(1.0, 1.0);
                frame.put(dead == REAR ? "wb1isValid" : "wb2isValid", 0.0);
                String[] names = {"Rear", "Front"};
                int good = 1 - dead;
                double from = rig.time;
                ride(rig, frame, 12, () -> {
                    String where = names[dead] + " dead for " + (rig.time - from) + " s";
                    if (rig.time - from > VeAutotunePane.LASTING_SECONDS + VeAutotunePane.TEST_FRAME_SECONDS) {
                        assertEquals(names[good], box(rig).name, where);
                    }
                });
                assertEquals("wideband not ready", rig.pane.lastingForTests(dead));
                assertTrue(done(rig, good) && !done(rig, dead));
                assertEquals(names[dead].substring(0, 1), letters(rig), "it still needs work");
                assertEquals(names[good] + " done - move on", box(rig).status);
                assertEquals(names[dead] + ": wideband not ready", box(rig).detail);
                VeCellTarget.Target joint = box(rig);
                rig.pane.tableView.cylinders[good].doClick();
                layout(rig, rig.pane.getWidth(), 600);
                rig.pane.showCockpit();
                assertFalse(rig.pane.tableView.showsJoint());
                assertEquals(joint.name + joint.status + joint.detail,
                    box(rig).name + box(rig).status + box(rig).detail, "as its own table says it");
            }
        });
    }

    /** A cylinder that has reached its session limit needs no more riding: the box goes to the one that does. */
    @Test
    void theBoxLeavesACylinderAtItsSessionLimit() throws Exception, IniParsingException {
        onRig(rig -> {
            start(rig);
            int[] frontAlone = new int[1];
            ride(rig, at(1.35, 1.14), 12, () -> {
                Look rear = rig.pane.tableView.cells().tables[REAR].need[1][1].look;
                if (rear == Look.CANNOT && letters(rig).equals("F")) {
                    frontAlone[0]++;
                    assertEquals("Front", box(rig).name, "at once");
                    assertFalse(box(rig).status.contains("move on"), box(rig).status);
                }
            });
            assertEquals(Look.CANNOT, rig.pane.tableView.cells().tables[REAR].need[1][1].look);
            assertTrue(frontAlone[0] >= 3, "" + frontAlone[0]);
            assertEquals("", letters(rig));
            assertEquals("Front", box(rig).name, "stays with the cell");
        });
    }

    /** How often the box changed over within one cell, how soon after another, and how often each cylinder got done. */
    private static final class Changes {
        int count;
        double soonest = Double.POSITIVE_INFINITY;
        final int[] done = new int[2];
    }

    /** Two minutes in one cell with readings that wander by some per cent around the target, or do not. */
    private static Changes noisy(IniFileModel ini, double rearNoise, double frontNoise) {
        VeAutotuneLivePaneTest.Rig rig = joint(ini, new Node());
        start(rig);
        Random random = new Random(7);
        double[] noise = {rearNoise, frontNoise};
        double[] off = new double[2];
        boolean[] was = new boolean[2];
        String[] shown = {box(rig).name};
        double[] changedAt = {Double.NEGATIVE_INFINITY};
        Changes changes = new Changes();
        for (int i = 0; i < 1200; i++) {
            for (int t = 0; t < 2; t++) {
                off[t] += -0.02 * off[t] + 0.2 * noise[t] * random.nextGaussian();
            }
            ride(rig, at(1 + off[REAR], 1 + off[FRONT]), VeAutotunePane.TEST_FRAME_SECONDS, () -> {
                for (int t = 0; t < 2; t++) {
                    boolean done = done(rig, t);
                    changes.done[t] += done && !was[t] ? 1 : 0;
                    was[t] = done;
                }
                if (!box(rig).name.equals(shown[0])) {
                    changes.count++;
                    changes.soonest = Math.min(changes.soonest, rig.time - changedAt[0]);
                    changedAt[0] = rig.time;
                    shown[0] = box(rig).name;
                }
            });
        }
        return changes;
    }

    /** What a cylinder needs comes and goes many times in one cell: the box does not run back and forth with it. */
    @Test
    void theBoxDoesNotRunBackAndForthOnNoisyReadings() throws Exception, IniParsingException {
        onRig(first -> {
            Changes rear = noisy(first.ini, 0.06, 0);
            assertTrue(rear.done[REAR] >= 10, "Rear got done " + rear.done[REAR] + " times");
            assertTrue(rear.count <= 1, "changed over " + rear.count + " times");
            Changes front = noisy(first.ini, 0, 0.06);
            assertTrue(front.done[FRONT] >= 10, "Front got done " + front.done[FRONT] + " times");
            assertTrue(front.count <= 1, "changed over " + front.count + " times");
            // Both by turns: seldom, and never at once after another.
            Changes both = noisy(first.ini, 0.06, 0.06);
            assertTrue(both.done[REAR] >= 10 && both.done[FRONT] >= 10, Arrays.toString(both.done));
            assertTrue(both.count <= 6, "changed over " + both.count + " times");
            assertTrue(both.soonest >= VeTableView.BOX_STAYS_SECONDS - 1e-6, both.soonest + " s after another");
        });
    }

    @Test
    void theHeadingsOfTheRunningCellAreLit() throws Exception, IniParsingException {
        onRig(rig -> {
            rig.frames(at(1.0, 1.0), 2);
            assertArrayEquals(new int[]{1, 1}, rig.pane.tableView.joint.runningForUnitTest());
            assertArrayEquals(new int[]{1, 1, 1, 1}, rig.pane.tableView.joint.fedCells());
            rig.stopped();
            assertArrayEquals(new int[]{-1, -1}, rig.pane.tableView.joint.runningForUnitTest());
        });
    }

    /** A click on a view changes which tables show: the counts, the box and the line follow without new data. */
    @Test
    void theViewButtonsBringEverythingAlong() throws Exception, IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.ini();
        VeAutotuneLivePaneTest.Rig[] rigs = new VeAutotuneLivePaneTest.Rig[1];
        String[] joint = new String[1];
        SwingUtilities.invokeAndWait(() -> {
            rigs[0] = joint(ini, new Node());
            ride(rigs[0]);
            joint[0] = cockpit(rigs[0]) + rigs[0].pane.sessionArea.text();
            rigs[0].pane.tableView.views.get(View.VE).doClick();
        });
        SwingUtilities.invokeAndWait(() -> {
            VeTableCells cells = rigs[0].pane.tableView.cells();
            assertEquals(REAR, rigs[0].pane.tableView.shown());
            assertTrue(cockpit(rigs[0]).startsWith("Done " + cells.count(REAR, Look.DONE) + " · "), cockpit(rigs[0]));
            assertEquals(line(rigs[0], FRONT) + ".", rigs[0].pane.sessionArea.text());
            rigs[0].pane.tableView.views.get(View.TODO).doClick();
        });
        SwingUtilities.invokeAndWait(() ->
            assertEquals(joint[0], cockpit(rigs[0]) + rigs[0].pane.sessionArea.text()));
    }

    private static String outlined(VeCellGrid grid) {
        List<String> cells = new ArrayList<>();
        for (int[] cell : grid.outlined()) {
            cells.add(cell[0] + "/" + cell[1]);
        }
        return cells.toString();
    }

    /** Show outlines a cell of the joint table when it is on either cylinder's list, and keeps Both chosen. */
    @Test
    void showOutlinesOnTheJointTable() throws Exception, IniParsingException {
        onRig(rig -> {
            ride(rig);
            rig.pane.start.doClick();
            assertFalse(rig.pane.liveActive());
            refresh(rig);
            rig.pane.tableView.setView(View.VE);
            javax.swing.JButton show = rig.pane.resultCard.showButtons.get(VeSessionResult.Line.DONE);
            assertTrue(show.isEnabled());
            show.doClick();
            VeTableView view = rig.pane.tableView;
            // In a low font the result card leaves room for both tables: then lower, until they do not fit.
            int height = 600;
            do {
                layout(rig, rig.pane.getWidth(), height);
                height -= 10;
            } while (!view.showsJoint() && height > 400);
            assertTrue(view.showsJoint(), "two tables do not fit");
            List<int[]> rear = view.grids.get(REAR).outlined();
            List<int[]> front = view.grids.get(FRONT).outlined();
            assertNotEquals(outlined(view.grids.get(REAR)), outlined(view.grids.get(FRONT)));
            String joint = outlined(view.joint);
            for (List<int[]> list : Arrays.asList(rear, front)) {
                for (int[] cell : list) {
                    assertTrue(joint.contains(cell[0] + "/" + cell[1]), joint);
                }
            }
            assertEquals(view.joint.outlined().size(), view.joint.outlined().stream().map(Arrays::toString).distinct()
                .count(), "each once");
            assertTrue(view.joint.outlined().size() < rear.size() + front.size());
            rig.pane.resultCard.ok.doClick();
            assertEquals("[]", outlined(view.joint));
        });
    }

    /** Dragged with live data over widths and heights, the pane settles at once, at the same tables both ways. */
    @Test
    void draggingTheWindowNeverFlaps() throws Exception, IniParsingException {
        onRig(rig -> {
            ride(rig);
            assertTrue(drag(rig, 450, 1150, 14, 600, 600) >= 2);
        });
        // The usual 24 x 16 tables: side by side, one above the other, beside the cockpit's column and below its strip.
        VeTestFonts.inTheConsole(() -> {
            VeAutotuneLivePaneTest.Rig rig = new VeAutotuneLivePaneTest.Rig(VeCockpitTest.bigIni(),
                VeCockpitTest.bigImage(), null, new Node());
            rig.pane.tableView.setView(View.TODO);
            rig.pane.introCard.setVisible(false);
            rig.frames(frame(METRIC, 2000, 50, 1.0, 1.0), 1);
            assertEquals(1, rig.pane.cockpit.target.targets().size());
            Dimension one = rig.pane.tableView.grids.get(0).readable();
            assertTrue(drag(rig, 2 * one.width + 200, 2 * one.width + 700, 23, 900, 900) >= 2);
            assertTrue(drag(rig, one.width + 400, one.width + 400, 11, 2 * one.height, 2 * one.height + 350) >= 2);
            assertTrue(drag(rig, one.width + 30, one.width + 30, 11, 2 * one.height + 200, 2 * one.height + 500) >= 2);
            // Where the column just fits beside the tables: two cell boxes do not push it away and themselves with it.
            for (View view : new View[]{View.TODO, View.VE}) {
                rig.pane.tableView.setView(view);
                drag(rig, one.width + 290, one.width + 380, 6, 2 * one.height + 260, 2 * one.height + 260);
            }
        });
    }

    /**
     * Grows the pane from one size to the other and shrinks it again, by turns along the side that differs.
     * @return how often one table for both gave way to two or back
     */
    private static int drag(VeAutotuneLivePaneTest.Rig rig, int from, int to, int step, int low, int high) {
        java.util.Map<Integer, String> growing = new java.util.HashMap<>();
        int switches = 0;
        Boolean before = null;
        int length = Math.max(to - from, high - low) / step;
        for (int i = 0; i <= 2 * length; i++) {
            int at = (i <= length ? i : 2 * length - i) * step;
            int width = Math.min(to, from + at);
            int height = Math.min(high, low + at);
            settle(rig, width, height);
            settle(rig, width, height);
            String first = tables(rig);
            settle(rig, width, height);
            assertEquals(first, tables(rig), "settled at " + width + " x " + height);
            String other = growing.put(at, first);
            assertTrue(other == null || other.equals(first), width + " x " + height + ": " + other + ", then " + first);
            boolean joint = rig.pane.tableView.showsJoint();
            switches += before != null && before != joint ? 1 : 0;
            before = joint;
        }
        return switches;
    }

    private static String tables(VeAutotuneLivePaneTest.Rig rig) {
        VeTableView view = rig.pane.tableView;
        return "shown " + view.shown() + (view.showsJoint() ? " as one" : "") + " in " + view.getBounds() + ", "
            + view.area.getBounds();
    }

    private static void settle(VeAutotuneLivePaneTest.Rig rig, int width, int height) {
        layout(rig, width, height);
        rig.pane.showCockpit();
    }

    /** What live tuning learns, writes and holds is the same whichever tables show. */
    @Test
    void theJointTableChangesNothingLiveTuningDoes() throws Exception, IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.ini();
        VeTestFonts.inTheConsole(() -> {
            String[] runs = new String[2];
            for (int i = 0; i < 2; i++) {
                VeAutotuneLivePaneTest.Rig rig = joint(ini, new Node());
                if (i == 1) {
                    rig.pane.tableView.setView(View.VE);
                    rig.pane.tableView.cylinders[REAR].doClick();
                }
                start(rig);
                for (int step = 0; step < 6; step++) {
                    rig.frames(frame(METRIC, 1500 + 500 * step, 45 + 6 * step, 1.09 - 0.03 * step, 0.95 + 0.03 * step), 2);
                    refresh(rig);
                }
                StringBuilder run = new StringBuilder(rig.events.toString());
                for (VeAutotune tune : rig.pane.tunesForUnitTest()) {
                    run.append(Arrays.deepToString(tune.ve.values));
                }
                runs[i] = run.append(Arrays.toString(rig.ecu.working.getContent())).toString();
            }
            assertTrue(runs[0].contains("@"), "it wrote");
            assertEquals(runs[1], runs[0]);
        });
    }
}
