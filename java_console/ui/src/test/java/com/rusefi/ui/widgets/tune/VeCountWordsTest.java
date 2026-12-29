package com.rusefi.ui.widgets.tune;

import com.opensr5.ConfigurationImage;
import com.opensr5.ini.IniFileModel;
import com.rusefi.core.preferences.storage.Node;
import com.rusefi.ini.reader.IniParsingException;
import org.junit.jupiter.api.Test;

import javax.swing.JLabel;
import javax.swing.SwingUtilities;
import java.awt.Component;
import java.awt.Rectangle;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.frame;
import static org.junit.jupiter.api.Assertions.*;

/**
 * [tag:ve_cell_need] The counts on the screen use the To do view's words, from its looks, and every number shows once:
 * the table shown under the cell box, the other one under the tables, and none of them twice in the legend.
 */
class VeCountWordsTest {
    private static final int REAR = 0;
    private static final int FRONT = 1;
    private static final int BOTH = 2;
    private static final String[] NAMES = {"Rear", "Front"};

    private interface OnRig {
        void run(VeAutotuneLivePaneTest.Rig rig);
    }

    private static void onRig(OnRig test) throws Exception, IniParsingException {
        onRig(VeAutotuneTestModel.ini(), VeAutotuneTestModel.image(true), test);
    }

    private static void onRig(IniFileModel ini, ConfigurationImage image, OnRig test) throws Exception {
        VeTestFonts.inTheConsole(() -> {
            VeAutotuneLivePaneTest.Rig rig = new VeAutotuneLivePaneTest.Rig(ini, image, null, new Node());
            rig.pane.statusClock = () -> rig.time;
            show(rig, REAR);
            test.run(rig);
        });
    }

    /** Presses a cylinder button and lays the pane out on a wide screen, where both tables fit. */
    private static void show(VeAutotuneLivePaneTest.Rig rig, int button) {
        rig.pane.tableView.cylinders[button].doClick();
        layout(rig);
        assertEquals(button == BOTH ? -1 : button, rig.pane.tableView.shown());
        refresh(rig);
    }

    private static void layout(VeAutotuneLivePaneTest.Rig rig) {
        rig.pane.setSize(1900, 1200);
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

    private static Map<String, Double> lean() {
        return frame(true, 2000, 50, 1.08, 1.04);
    }

    private static void start(VeAutotuneLivePaneTest.Rig rig) {
        rig.pane.start.doClick();
        assertTrue(rig.pane.liveActive(), rig.notes.toString());
    }

    private static void stop(VeAutotuneLivePaneTest.Rig rig) {
        rig.pane.start.doClick();
        assertFalse(rig.pane.liveActive());
    }

    /** A session with done, changed and hardly measured cells in both tables. */
    private static void ride(VeAutotuneLivePaneTest.Rig rig) {
        rig.frames(lean(), 1);
        start(rig);
        rig.frames(lean(), 6);
        rig.frames(frame(true, 3000, 70, 1.0, 1.0), 3);
        refresh(rig);
        // Until the rear cell has data worth listing; the front one reads on its target.
        for (int i = 0; i < 40 && open(rig) == 0; i++) {
            rig.frames(frame(true, 4000, 50, 1.06, 1.0), 0.1);
            refresh(rig);
        }
        assertTrue(open(rig) > 0);
    }

    /** The rear table's cells that have data and need more. */
    private static int open(VeAutotuneLivePaneTest.Rig rig) {
        return count(rig, REAR, VeCellNeed.Look.STILL_OFF) + count(rig, REAR, VeCellNeed.Look.RIDE_MORE);
    }

    private static int count(VeAutotuneLivePaneTest.Rig rig, int table, VeCellNeed.Look look) {
        return rig.pane.tableView.cells().count(table, look);
    }

    private static String counts(VeAutotuneLivePaneTest.Rig rig, int... tables) {
        StringBuilder text = new StringBuilder();
        for (VeCellNeed.Look look : new VeCellNeed.Look[]{VeCellNeed.Look.DONE, VeCellNeed.Look.STILL_OFF,
            VeCellNeed.Look.RIDE_MORE, VeCellNeed.Look.NO_DATA}) {
            int sum = 0;
            for (int table : tables) {
                sum += count(rig, table, look);
            }
            text.append(text.length() == 0 ? "" : " · ").append(look.label).append(' ').append(sum);
        }
        return text.toString();
    }

    private static String cockpit(VeAutotuneLivePaneTest.Rig rig) {
        return rig.pane.cockpit.countsForUnitTest().replace('\u00a0', ' ');
    }

    /** "Front: 40 done, 0 still off, 28 ride more", from the table's looks. */
    private static String line(VeAutotuneLivePaneTest.Rig rig, int table) {
        return NAMES[table] + ": " + count(rig, table, VeCellNeed.Look.DONE) + " done, "
            + count(rig, table, VeCellNeed.Look.STILL_OFF) + " still off, "
            + count(rig, table, VeCellNeed.Look.RIDE_MORE) + " ride more";
    }

    private static String stoppedLine(VeAutotuneLivePaneTest.Rig rig, int table) {
        return line(rig, table) + ", " + count(rig, table, VeCellNeed.Look.NO_DATA) + " no data yet";
    }

    @Test
    void theCountsUnderTheCellBoxUseTheToDoWords() throws Exception, IniParsingException {
        onRig(rig -> {
            ride(rig);
            assertTrue(count(rig, REAR, VeCellNeed.Look.DONE) > 0 && count(rig, REAR, VeCellNeed.Look.NO_DATA) > 0,
                cockpit(rig));
            assertEquals(counts(rig, REAR), cockpit(rig));
            show(rig, FRONT);
            assertEquals(counts(rig, FRONT), cockpit(rig));
            assertNotEquals(counts(rig, REAR), cockpit(rig), "the two tables differ here");
            show(rig, BOTH);
            assertEquals(counts(rig, REAR, FRONT), cockpit(rig), "both tables together");
        });
    }

    /** While live the line under the tables gives the cylinders that the counts under the cell box do not. */
    @Test
    void whileLiveTheLineBelowGivesOnlyTheOtherCylinder() throws Exception, IniParsingException {
        onRig(rig -> {
            ride(rig);
            assertEquals(line(rig, FRONT) + ".", rig.pane.sessionArea.text());
            show(rig, FRONT);
            assertEquals(line(rig, REAR) + ".", rig.pane.sessionArea.text());
            show(rig, BOTH);
            assertEquals(line(rig, REAR) + "; " + line(rig, FRONT) + ".", rig.pane.sessionArea.text());
            // The Rear and Front buttons have how many cells changed; Details says it in words.
            assertTrue(rig.pane.liveState.getText().matches("Live tuning: [1-9]\\d* cells? changed\\."),
                rig.pane.liveState.getText());
            assertTrue(rig.pane.detailsText().contains(rig.pane.liveState.getText()));
        });
    }

    /** The button's own listeners bring the line along: no refresh in between. */
    @Test
    void theLineFollowsTheCylinderButtonAtOnce() throws Exception, IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.ini();
        VeAutotuneLivePaneTest.Rig[] rig = new VeAutotuneLivePaneTest.Rig[1];
        SwingUtilities.invokeAndWait(() -> {
            rig[0] = new VeAutotuneLivePaneTest.Rig(ini, VeAutotuneTestModel.image(true), null, new Node());
            show(rig[0], REAR);
            ride(rig[0]);
            assertTrue(rig[0].pane.sessionArea.text().startsWith("Front: "), rig[0].pane.sessionArea.text());
            rig[0].pane.tableView.cylinders[FRONT].doClick();
            layout(rig[0]);
        });
        SwingUtilities.invokeAndWait(() -> assertTrue(rig[0].pane.sessionArea.text().startsWith("Rear: "),
            rig[0].pane.sessionArea.text()));
    }

    /** What else live tuning says stays, below the counts, so that the counts stay where they are. */
    @Test
    void whatElseLiveTuningSaysStaysBelowTheCounts() throws Exception, IniParsingException {
        onRig(rig -> {
            ride(rig);
            assertEquals(VeLiveWriter.State.RUNNING, rig.pane.writer.state());
            rig.ecu.manual = true;
            rig.context.tuneWriteSettings.setManual(true);
            rig.frames(lean(), 2);
            refresh(rig);
            assertNotEquals(VeLiveWriter.State.RUNNING, rig.pane.writer.state(), "it waits");
            String[] lines = rig.pane.sessionArea.text().split("\n");
            assertEquals(2, lines.length, rig.pane.sessionArea.text());
            assertEquals(line(rig, FRONT) + ".", lines[0]);
            assertTrue(lines[1].startsWith(rig.pane.writer.message()), lines[1]);
            assertEquals(rig.pane.liveState.getText(), lines[1]);
        });
    }

    /** [tag:ve_changed_count] A write on its way to the ECU says nothing of its own there: no line comes and goes. */
    @Test
    void aWriteOnItsWayAddsNoLine() throws Exception, IniParsingException {
        onRig(rig -> {
            rig.ecu.link = new VeApplySequenceTest.FakeEcu.Link(0.5, () -> rig.time);
            rig.frames(lean(), 1);
            start(rig);
            int[] counted = new int[1];
            assertTrue(writesSeen(rig, lean(), () -> {
                String text = rig.pane.sessionArea.text();
                // Until a cell has data worth a word.
                if (!text.equals("No data yet.") || counted[0] > 0) {
                    assertEquals(line(rig, FRONT) + ".", text);
                    counted[0]++;
                }
            }) > 1);
            assertTrue(counted[0] > 0);
        });
        // With one table there is no line at all.
        onRig(VeAutotuneTestModel.oneTableIni(), VeAutotuneTestModel.image(true), rig -> {
            rig.ecu.link = new VeApplySequenceTest.FakeEcu.Link(0.5, () -> rig.time);
            Map<String, Double> frame = frame(true, 3000, 70, 1.08, 1.0);
            rig.frames(frame, 1);
            start(rig);
            rig.frames(frame, 1);
            assertTrue(writesSeen(rig, frame, () -> assertEquals("", rig.pane.sessionArea.text().trim())) > 0);
        });
    }

    /** Runs live tuning on this frame over a slow link, with the check at every frame; the writes that went out. */
    private static int writesSeen(VeAutotuneLivePaneTest.Rig rig, Map<String, Double> frame, Runnable check) {
        int writes = 0;
        VeLiveWriter.State before = VeLiveWriter.State.RUNNING;
        for (int i = 0; i < 120; i++) {
            rig.frames(frame, VeAutotunePane.TEST_FRAME_SECONDS);
            refresh(rig);
            VeLiveWriter.State state = rig.pane.writer.state();
            assertTrue(state == VeLiveWriter.State.RUNNING || state == VeLiveWriter.State.UPLOADING, state.toString());
            writes += state == VeLiveWriter.State.UPLOADING && before != state ? 1 : 0;
            before = state;
            check.run();
            // Details has the sentence throughout.
            assertTrue(rig.pane.liveState.getText().matches("Live tuning: \\d+ cells? changed\\."),
                rig.pane.liveState.getText());
            assertTrue(rig.pane.detailsText().contains(rig.pane.liveState.getText()));
        }
        return writes;
    }

    /** A cell held for exhaust reversion has data and the To do view lists it: the line counts it as well. */
    @Test
    void aCellHeldForReversionIsData() throws Exception, IniParsingException {
        onRig(rig -> {
            rig.frames(lean(), 1);
            start(rig);
            refresh(rig);
            assertEquals("No data yet.", rig.pane.sessionArea.text());
            // Clean rich readings and as many flagged ones at 90 kPa, a warning row: neither is trusted to lean the cell.
            VeAutotune rear = rig.pane.tunesForUnitTest().get(REAR);
            Map<String, Double> rich = frame(true, 2000, 90, 0.95, 0.95);
            for (int i = 0; i < 20; i++) {
                rear.learn(rich, rich.get("veAnalyzeAfrLambda1"), rich.get("lambdaValue"), null, null, i < 10, true,
                    VeAutotunePane.TEST_FRAME_SECONDS);
            }
            assertEquals(VeCellProposal.Status.REVERSION_HELD, rear.proposal(3, 1).status);
            refresh(rig);
            assertEquals(1, open(rig), "the only cell with data");
            assertEquals(counts(rig, REAR), cockpit(rig));
            show(rig, FRONT);
            assertEquals(line(rig, REAR) + ".", rig.pane.sessionArea.text());
        });
    }

    @Test
    void afterStopTheCellsStateWaitsForTheResultCardToClose() throws Exception, IniParsingException {
        onRig(rig -> {
            ride(rig);
            stop(rig);
            assertFalse(rig.pane.sessionArea.text().contains("Now: "), "at once: " + rig.pane.sessionArea.text());
            refresh(rig);
            assertTrue(rig.pane.resultCard.isVisible());
            String area = rig.pane.sessionArea.text();
            assertTrue(area.startsWith("Stopped. This session: Rear: "), area);
            assertFalse(area.contains("Now: ") || area.contains("done"), "the card has the counts: " + area);

            rig.pane.howItWorks.doClick();
            assertFalse(rig.pane.resultCard.isVisible(), "the checklist goes first");
            assertTrue(rig.pane.sessionArea.text().endsWith("\nNow: " + stoppedLine(rig, FRONT) + "."),
                rig.pane.sessionArea.text());
            rig.pane.howItWorks.doClick();
            assertTrue(rig.pane.resultCard.isVisible());
            assertEquals(area, rig.pane.sessionArea.text());

            rig.pane.resultCard.ok.doClick();
            assertEquals(area + "\nNow: " + stoppedLine(rig, FRONT) + ".", rig.pane.sessionArea.text(), "at once");
            show(rig, FRONT);
            assertEquals(area + "\nNow: " + stoppedLine(rig, REAR) + ".", rig.pane.sessionArea.text());
            show(rig, BOTH);
            assertEquals(area + "\nNow: " + stoppedLine(rig, REAR) + "; " + stoppedLine(rig, FRONT) + ".",
                rig.pane.sessionArea.text());
        });
    }

    /** The preview's line says how many cells Apply would change in both tables: no other place has that number. */
    @Test
    void aPreviewSaysWhatApplyWouldChange() throws Exception, IniParsingException {
        onRig(rig -> {
            rig.frames(lean(), 0.2);
            assertEquals("No data yet.", rig.pane.sessionArea.text());
            rig.pane.preview.doClick();
            assertTrue(rig.pane.collect.isSelected());
            rig.frames(lean(), VeAutotuneTestModel.FULL_FRAMES * 0.1 + 1);
            refresh(rig);
            assertEquals("Rear: 1 would change; Front: 1 would change, " + line(rig, FRONT).substring("Front: ".length())
                + ".", rig.pane.sessionArea.text());
        });
    }

    /** A tune with one VE table: the counts under the cell box have everything, and only the legend how many changed. */
    @Test
    void oneTableNeedsNoLineBelow() throws Exception, IniParsingException {
        onRig(VeAutotuneTestModel.oneTableIni(), VeAutotuneTestModel.image(true), rig -> {
            rig.ecu.manual = true;
            rig.frames(frame(true, 3000, 70, 1.0, 1.0), 1);
            start(rig);
            rig.frames(frame(true, 3000, 70, 1.0, 1.0), 3);
            refresh(rig);
            assertEquals(counts(rig, REAR), cockpit(rig));
            assertFalse(rig.pane.sessionArea.text().contains("done"), rig.pane.sessionArea.text());
            assertTrue(rig.pane.tableView.changedLegend.getText().matches("Changed \\d+"),
                rig.pane.tableView.changedLegend.getText());
        });
    }

    /** The session area keeps one height from before Start until the result card is closed. */
    @Test
    void theAreaUnderTheTableKeepsItsHeight() throws Exception, IniParsingException {
        onRig(rig -> {
            rig.frames(lean(), 1);
            int height = areaHeight(rig);
            ride0(rig);
            assertEquals(height, areaHeight(rig), "live");
            stop(rig);
            refresh(rig);
            assertEquals(height, areaHeight(rig), "stopped");
            rig.pane.resultCard.ok.doClick();
            assertEquals(height, areaHeight(rig), "with the cells' state");
        });
    }

    private static void ride0(VeAutotuneLivePaneTest.Rig rig) {
        start(rig);
        rig.frames(frame(true, 3000, 70, 1.0, 1.0), 3);
        rig.frames(lean(), 3);
        refresh(rig);
    }

    private static int areaHeight(VeAutotuneLivePaneTest.Rig rig) {
        layout(rig);
        assertTrue(rig.pane.sessionArea.getHeight() > 0);
        return rig.pane.sessionArea.getHeight();
    }

    private static final Pattern NUMBER = Pattern.compile("(.*\\D)?(\\d+)");

    /** A number of the counts line or of the Rear and Front buttons shows there only; every other mark has its own. */
    @Test
    void theLegendRepeatsNoNumber() throws Exception, IniParsingException {
        onRig(rig -> {
            rig.pane.tableView.setView(VeTableCells.View.TODO);
            ride(rig);
            VeTableView view = rig.pane.tableView;
            for (VeCellNeed.Look look : VeCellNeed.Look.values()) {
                JLabel label = view.needLegend.get(look);
                assertTrue(label.isVisible(), look.label);
                assertEquals(look == VeCellNeed.Look.CANNOT ? look.label + " " + count(rig, REAR, look) : look.label,
                    label.getText());
            }
            assertTrue(view.changedLegend.isVisible());
            assertEquals("Changed", view.changedLegend.getText());
            assertEquals("Just written", view.legend.get(VeTableCells.Mark.WRITTEN).getText());
            view.setView(VeTableCells.View.VE);
            assertTrue(view.legend.get(VeTableCells.Mark.DONE).isVisible());
            assertEquals("Done", view.legend.get(VeTableCells.Mark.DONE).getText());
            for (VeTableCells.Mark mark : new VeTableCells.Mark[]{VeTableCells.Mark.TOUCHED,
                VeTableCells.Mark.LIMITED, VeTableCells.Mark.SESSION_LIMIT, VeTableCells.Mark.HELD,
                VeTableCells.Mark.LOCKED}) {
                Matcher number = NUMBER.matcher(view.legend.get(mark).getText());
                assertTrue(number.matches(), view.legend.get(mark).getText());
                assertEquals(view.cells().count(REAR, mark), Integer.parseInt(number.group(2)));
            }
        });
    }

    /** "Just written" is the last label and the legend starts at the left: it comes and goes and moves nothing. */
    @Test
    void justWrittenMovesNothing() throws Exception, IniParsingException {
        onRig(rig -> {
            for (VeTableCells.View option : VeTableCells.View.values()) {
                rig.pane.tableView.setView(option);
                for (int width : new int[]{1010, 1350, 1900}) {
                    legendStays(rig, width, option.label + " at " + width);
                }
            }
            // Where the choices and a full legend just fit in one row, the caption gives the legend its room.
            rig.pane.tableView.setView(VeTableCells.View.TODO);
            everyMark(rig.pane.tableView);
            legendStays(rig, narrowestOneRow(rig), "one row");
        });
    }

    /** Every mark the To do view can show, each number with three digits. */
    private static void everyMark(VeTableView view) {
        for (VeCellNeed.Look look : VeCellNeed.Look.values()) {
            JLabel label = view.needLegend.get(look);
            label.setVisible(true);
            label.setText(label.getText().replaceAll("\\d+$", "888"));
        }
        for (VeTableCells.Mark mark : VeTableCells.Mark.values()) {
            JLabel label = view.legend.get(mark);
            label.setVisible(mark != VeTableCells.Mark.DONE);
            label.setText(label.getText().replaceAll("\\d+$", "888"));
        }
        view.changedLegend.setVisible(true);
    }

    /** The narrowest pane that has the choices and the legend in one row, in the font of the test machine. */
    private static int narrowestOneRow(VeAutotuneLivePaneTest.Rig rig) {
        int two = 1010;
        int one = 8000;
        assertFalse(oneRow(rig, two));
        assertTrue(oneRow(rig, one));
        while (one - two > 1) {
            int width = (one + two) / 2;
            if (oneRow(rig, width)) {
                one = width;
            } else {
                two = width;
            }
        }
        return one;
    }

    private static boolean oneRow(VeAutotuneLivePaneTest.Rig rig, int width) {
        rig.pane.setSize(width, 1200);
        VeTableViewTest.layout(rig.pane);
        return rig.pane.tableView.legendPanel.getY() == rig.pane.tableView.choices.getY();
    }

    private static void legendStays(VeAutotuneLivePaneTest.Rig rig, int width, String where) {
        VeTableView view = rig.pane.tableView;
        JLabel written = view.legend.get(VeTableCells.Mark.WRITTEN);
        assertSame(written, view.legendPanel.getComponent(view.legendPanel.getComponentCount() - 1), "last");
        view.changedLegend.setVisible(true);
        view.legend.get(VeTableCells.Mark.LOCKED).setVisible(true);
        Rectangle[][] places = new Rectangle[2][];
        for (int i = 0; i < 2; i++) {
            written.setVisible(i == 1);
            rig.pane.setSize(width, 1200);
            VeTableViewTest.layout(rig.pane);
            int labels = view.legendPanel.getComponentCount() - 1;
            places[i] = new Rectangle[labels + 1 + view.choices.getComponentCount()];
            for (int c = 0; c < labels; c++) {
                places[i][c] = place(rig, view.legendPanel.getComponent(c));
            }
            places[i][labels] = place(rig, view.choices);
            for (int c = 0; c < view.choices.getComponentCount(); c++) {
                places[i][labels + 1 + c] = place(rig, view.choices.getComponent(c));
            }
        }
        assertArrayEquals(places[0], places[1], where);
        int first = Integer.MAX_VALUE;
        for (int c = 0; c < view.legendPanel.getComponentCount() - 1; c++) {
            first = places[1][c].width > 0 ? Math.min(first, places[1][c].x) : first;
        }
        int left = SwingUtilities.convertPoint(view.legendPanel, 0, 0, rig.pane).x;
        assertTrue(first - left <= 12, where + ": starts at the left, " + (first - left));
        assertTrue(written.getX() + written.getWidth() <= view.legendPanel.getWidth(), where + ": whole");
    }

    /** Where the component is in the pane; empty while it does not show. */
    private static Rectangle place(VeAutotuneLivePaneTest.Rig rig, Component part) {
        return part.isVisible() ? SwingUtilities.convertRectangle(part.getParent(), part.getBounds(), rig.pane)
            : new Rectangle();
    }
}
