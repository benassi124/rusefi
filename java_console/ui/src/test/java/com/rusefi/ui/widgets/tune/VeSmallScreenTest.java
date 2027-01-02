package com.rusefi.ui.widgets.tune;

import com.opensr5.ini.IniFileModel;
import com.rusefi.core.preferences.storage.Node;
import com.rusefi.ini.reader.IniParsingException;
import org.junit.jupiter.api.Test;

import javax.swing.*;
import java.awt.*;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.frame;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The VE Autotune tab on small screens and in low windows, while live tuning runs: where the cylinders' cards are, and
 * what the VE table keeps. The font's size is the console's own, set as its font scale sets it: 12 at 100 %, 18 at
 * 150 %.
 */
class VeSmallScreenTest {
    private static final int REAR = 0;
    /** The tab on a 1280 x 720 screen: with the console at 150 %, and with 150 % set in Windows. */
    private static final int[] CONSOLE_150 = {18, 1256, 532};
    private static final int[] WINDOWS_150 = {12, 827, 355};

    private static IniFileModel ini(boolean both) {
        try {
            return both ? VeAutotuneTestModel.ini() : VeAutotuneTestModel.oneTableIni();
        } catch (IniParsingException e) {
            throw new AssertionError(e);
        }
    }

    /** The test's small tables, which take live data, counted as wide as tables of this many columns. */
    private static VeAutotuneLivePaneTest.Rig rig(int columns, boolean both) {
        VeAutotuneLivePaneTest.Rig rig = new VeAutotuneLivePaneTest.Rig(ini(both), VeAutotuneTestModel.image(true),
            null, new Node());
        rig.pane.statusClock = () -> rig.time;
        rig.pane.tableView.extraColumnsForUnitTest = columns
            - (rig.pane.tableView.grids.get(0).table.getColumnCount() - 1);
        rig.pane.introCard.setVisible(false);
        rig.frames(lean(rig), 1);
        return rig;
    }

    private static Map<String, Double> lean(VeAutotuneLivePaneTest.Rig rig) {
        Map<String, Double> frame = frame(true, 2001, 50, 1.08, 1.08);
        frame.put("currentVe", rig.rear(1, 1));
        return frame;
    }

    /** Live tuning runs, and the rear cylinder's card warns. */
    private static void goLive(VeAutotuneLivePaneTest.Rig rig) {
        rig.pane.start.doClick();
        assertTrue(rig.pane.liveActive(), "" + rig.notes);
        rig.frames(lean(rig), 2);
        for (int i = 0; i < 20 && rig.pane.statusStrip.rows.get(REAR).level != VeStatus.Level.DANGER; i++) {
            atFullLoad(rig, 0.5);
        }
        assertEquals(VeStatus.Level.DANGER, rig.pane.statusStrip.rows.get(REAR).level);
    }

    private static void atFullLoad(VeAutotuneLivePaneTest.Rig rig, double seconds) {
        Map<String, Double> frame = frame(true, 3000, 90, 1.25, 1.0);
        frame.put("currentVe", rig.rear(3, 2));
        rig.frames(frame, seconds);
    }

    private static void layoutOnce(Component c) {
        c.doLayout();
        if (c instanceof Container) {
            for (Component child : ((Container) c).getComponents()) {
                layoutOnce(child);
            }
        }
    }

    private static void size(VeAutotunePane pane, int width, int height) {
        pane.setSize(width, height);
        for (int i = 0; i < 4; i++) {
            layoutOnce(pane);
        }
    }

    private static String shows(VeAutotunePane pane) {
        return pane.cockpitWide() ? "column" : pane.cockpitLow() ? "low" : "strip";
    }

    /** How often the cards move in this many layouts of a pane that keeps its size, live data coming in between. */
    private static int moves(VeAutotuneLivePaneTest.Rig rig, int layouts) {
        int moves = 0;
        for (int i = 0; i < layouts; i++) {
            String before = shows(rig.pane);
            atFullLoad(rig, 0.1);
            layoutOnce(rig.pane);
            moves += before.equals(shows(rig.pane)) ? 0 : 1;
        }
        return moves;
    }

    /** The rows of the table that show whole. */
    private static int rows(VeAutotunePane pane) {
        VeCellGrid grid = pane.tableView.shownGrids().get(0);
        int rows = 0;
        while (grid.getHeight() >= grid.heightFor(rows + 1)) {
            rows++;
        }
        return rows;
    }

    private static int scaled(int pixels) {
        return Math.round(pixels * VeCellTarget.unit());
    }

    private static Rectangle in(VeAutotunePane pane, Component c) {
        return SwingUtilities.convertRectangle(c.getParent(), c.getBounds(), pane);
    }

    /** Inside the pane and every part around it, and as high as it needs. */
    private static void assertWhole(VeAutotunePane pane, Component c, String what) {
        Rectangle shown = new Rectangle(0, 0, pane.getWidth(), pane.getHeight());
        for (Component at = c; at != pane; at = at.getParent()) {
            shown = shown.intersection(in(pane, at));
        }
        assertEquals(in(pane, c), shown, what + " is cut");
        assertTrue(c.getHeight() >= c.getPreferredSize().height, what + ": " + c.getHeight() + " high, needs "
            + c.getPreferredSize().height);
    }

    private static void assertCardsWhole(VeAutotunePane pane, String at) {
        for (int i = 0; i < pane.statusStrip.shownRowsForUnitTest(); i++) {
            assertWhole(pane, pane.statusStrip.rows.get(i), at + ", " + shows(pane) + ": card " + i);
        }
    }

    /** Everything the pane shows has its own place. */
    private static void assertNothingCovered(VeAutotunePane pane, String at) {
        List<Component> parts = new ArrayList<>(Arrays.asList(pane.start, pane.reset, pane.details, pane.cockpit.rpm,
            pane.cockpit.load, pane.cockpit.counts, pane.cockpit.target, pane.tableView.choices,
            pane.tableView.legendPanel, pane.burnArea, pane.sessionArea, pane.messageArea,
            pane.settingsSection.toggle));
        for (int i = 0; i < pane.statusStrip.shownRowsForUnitTest(); i++) {
            parts.add(pane.statusStrip.rows.get(i));
        }
        parts.addAll(pane.tableView.shownGrids());
        for (int i = 0; i < parts.size(); i++) {
            for (int k = i + 1; k < parts.size(); k++) {
                Component one = parts.get(i);
                Component other = parts.get(k);
                if (one.isVisible() && other.isVisible()) {
                    assertFalse(in(pane, one).intersects(in(pane, other)), at + ": " + one.getClass() + " "
                        + in(pane, one) + " over " + other.getClass() + " " + in(pane, other));
                }
            }
        }
    }

    /** The longest warnings on both cards, whole. */
    private static void warn(VeAutotunePane pane, String at) {
        String[] warnings = {VeAutotunePane.LEAN_NO_MORE, VeAutotunePane.TRIMS_CHANGED_LINE};
        for (int i = 0; i < pane.statusStrip.shownRowsForUnitTest(); i++) {
            VeStatusStrip.Row row = pane.statusStrip.rows.get(i);
            row.show(new VeStatus.Line(VeStatus.Level.DANGER, warnings[i]), new VeStatusStrip.Reading("AFR", "15.4",
                "12.7"));
            layoutOnce(row);
            VeAutotuneScreenTest.assertWhole(row, at);
        }
    }

    /** In a pane wide enough for the column and low, live data comes in and the cards stay where they are, whole. */
    @Test
    void theCardsStayInTheirPlaceWhileLiveTuningRuns() throws Exception {
        for (int size : new int[]{12, 15, 18}) {
            VeTestFonts.inTheConsole(false, size, () -> {
                for (int[] tables : new int[][]{{16, 2}, {24, 2}, {24, 1}}) {
                    VeAutotuneLivePaneTest.Rig rig = rig(tables[0], tables[1] == 2);
                    goLive(rig);
                    Set<String> seen = new HashSet<>();
                    for (int height = 280; height <= 480; height += 10) {
                        size(rig.pane, scaled(1600), scaled(height));
                        String at = size + " px, " + tables[1] + " x " + tables[0] + " columns, " + rig.pane.getSize();
                        assertEquals(0, moves(rig, 6), at);
                        assertCardsWhole(rig.pane, at);
                        seen.add(shows(rig.pane));
                    }
                    assertTrue(seen.contains("column") && seen.contains("low"), size + " px: " + seen);
                }
            });
        }
    }

    /**
     * [tag:ve_arrangement_choice] At every size of the pane there is one arrangement, whichever showed before, and the
     * cards are whole in it wherever the pane has the height for them.
     */
    @Test
    void everySizeHasOneArrangement() throws Exception {
        for (int size : new int[]{12, 15, 18}) {
            VeTestFonts.inTheConsole(false, size, () -> {
                for (int[] tables : new int[][]{{16, 2}, {24, 2}, {24, 1}}) {
                    VeAutotuneLivePaneTest.Rig rig = rig(tables[0], tables[1] == 2);
                    goLive(rig);
                    Set<String> seen = new HashSet<>();
                    for (int width = 800; width <= 2600; width += 300) {
                        for (int height = 240; height <= 1000; height += 60) {
                            seen.add(assertOneArrangement(rig.pane, width, height, size + " px, " + tables[1] + " x "
                                + tables[0] + " columns, " + width + "x" + height));
                        }
                    }
                    assertEquals(new HashSet<>(Arrays.asList("column", "low", "strip")), seen);
                }
            });
        }
    }

    private static String assertOneArrangement(VeAutotunePane pane, int width, int height, String at) {
        String shown = null;
        // A column, the cards over the table, and a strip with the table's rows below it.
        for (int[] before : new int[][]{{2600, 1000}, {scaled(1050), scaled(340)}, {scaled(900), scaled(900)}}) {
            size(pane, before[0], before[1]);
            pane.setSize(width, height);
            // The buttons wrap at their new width first, which sets the height that is left.
            layoutOnce(pane);
            for (int i = 0; i < 3; i++) {
                layoutOnce(pane);
                shown = shown == null ? shows(pane) : shown;
                assertEquals(shown, shows(pane), at + ", from " + before[0] + "x" + before[1] + ", layout " + i);
            }
        }
        int cards = pane.statusStrip.inlineReadsWhole() ? pane.statusStrip.inlineHeight()
            : pane.cockpit.stripHeightWithCards();
        if (pane.body.getHeight() >= cards) {
            assertCardsWhole(pane, at);
        }
        return shown;
    }

    /** [tag:ve_arrangement_choice] What the choice is made with is the same in every arrangement. */
    @Test
    void whatPicksAnArrangementDoesNotDependOnTheOneThatShows() throws Exception {
        for (int size : new int[]{12, 15, 18}) {
            VeTestFonts.inTheConsole(false, size, () -> {
                for (int columns : new int[]{16, 24}) {
                    VeAutotuneLivePaneTest.Rig rig = rig(columns, true);
                    VeAutotunePane pane = rig.pane;
                    List<Integer> column = measures(pane, 1600, 640, "column", size);
                    assertEquals(pane.statusStrip.columnHeight(), pane.statusStrip.getPreferredSize().height,
                        "as the column shows them");
                    assertEquals(column, measures(pane, 1600, 340, "low", size));
                    pane.tableView.grids.get(0).table.changeSelection(2, 2, false, false);
                    assertEquals("Lock cells", pane.tableView.lockButton.getText());
                    pane.tableView.lockButton.doClick();
                    assertEquals("Unlock", pane.tableView.lockButton.getText());
                    assertEquals(column, measures(pane, 1600, 340, "low", size), "a locked cell is selected");
                    pane.tableView.lockButton.doClick();
                    goLive(rig);
                    assertEquals(column, measures(pane, 1600, 340, "low", size), "counts on the cylinders' buttons");
                    assertEquals(column, measures(pane, 1600, 640, "column", size));
                }
            });
        }
    }

    private static List<Integer> measures(VeAutotunePane pane, int width, int height, String shows, int size) {
        size(pane, scaled(width), scaled(height));
        assertEquals(shows, shows(pane), size + " px, " + pane.getSize());
        return Arrays.asList(pane.cockpit.columnFloor(false), pane.cockpit.columnFloor(true),
            pane.cockpit.columnWidth(), pane.cockpit.sideWidth(), pane.cockpit.sideFloor(),
            pane.cockpit.stripHeightWithCards(), pane.statusStrip.columnHeight(), pane.statusStrip.inlineHeight(),
            pane.tableView.usualChoicesWidth(true), pane.tableView.leastChoicesWidth(),
            pane.tableView.heightFor(7, scaled(1000), false), pane.tableView.heightFor(2, scaled(1000), true));
    }

    /**
     * [tag:ve_few_rows] On a 1280 x 720 screen at 150 % the table keeps two whole rows while live tuning runs, under
     * whole warnings, and nothing lies over anything else.
     */
    @Test
    void onASmallScreenTheTableKeepsTwoRows() throws Exception {
        for (int[] screen : new int[][]{CONSOLE_150, WINDOWS_150}) {
            for (boolean dark : new boolean[]{false, true}) {
                VeTestFonts.inTheConsole(dark, screen[0], () -> {
                    for (int columns : new int[]{16, 24}) {
                        for (boolean both : new boolean[]{true, false}) {
                            VeAutotuneLivePaneTest.Rig rig = rig(columns, both);
                            VeAutotunePane pane = rig.pane;
                            String at = screen[1] + "x" + screen[2] + ", " + columns + " columns, " + (both ? 2 : 1)
                                + " tables";
                            size(pane, screen[1], screen[2]);
                            assertEquals("low", shows(pane), at);
                            assertTrue(rows(pane) >= 2, at + " before Start: " + rows(pane));
                            goLive(rig);
                            size(pane, screen[1], screen[2]);
                            assertEquals("low", shows(pane), at);
                            assertTrue(rows(pane) >= 2, at + ": " + rows(pane));
                            assertSmallScreen(pane, at);
                            // A message takes its lines and gives them back: none is kept free here.
                            pane.applyState.setText("The ECU did not confirm the last write. Live tuning tries again.");
                            size(pane, screen[1], screen[2]);
                            assertWhole(pane, pane.messageArea, at + ": the message");
                            assertSmallScreen(pane, at + ", with a message");
                            pane.applyState.setText("");
                            size(pane, screen[1], screen[2]);
                            assertTrue(rows(pane) >= 2, at + " after a message: " + rows(pane));
                        }
                    }
                });
            }
        }
    }

    private static void assertSmallScreen(VeAutotunePane pane, String at) {
        warn(pane, at);
        assertCardsWhole(pane, at);
        assertWhole(pane, pane.start, at + ": Stop");
        assertWhole(pane, pane.cockpit.rpm, at + ": RPM");
        assertWhole(pane, pane.cockpit.load, at + ": load");
        assertWhole(pane, pane.burnArea, at + ": the burn line");
        assertWhole(pane, pane.sessionArea, at + ": the session's lines");
        if (pane.cockpit.counts.isVisible()) {
            assertWhole(pane, pane.cockpit.counts, at + ": the counts");
        }
        for (JToggleButton view : pane.tableView.views.values()) {
            Rectangle button = in(pane, view);
            assertTrue(new Rectangle(0, 0, pane.getWidth(), pane.getHeight()).contains(button), at + ": " + button);
            assertTrue(button.height >= view.getFontMetrics(view.getFont()).getHeight(), at + ": " + button);
        }
        Rectangle lock = in(pane, pane.tableView.lockButton);
        assertTrue(lock.x + lock.width <= pane.getWidth(), at + ": " + lock);
        assertNothingCovered(pane, at);
    }

    /** Every sentence a card says, the longest of each kind. */
    private static List<VeStatus.Line> sentences() {
        List<VeStatus.Line> lines = new ArrayList<>();
        List<String> waiting = new ArrayList<>(Arrays.asList(VeStatus.CHANGING, "waiting for live data",
            VeAutotunePane.SLOW_GAP, "waiting: moving the learned trims into the VE", "waiting: readings not usable",
            "waiting: coolant below 60 C", "waiting: throttle change above 50 %/s"));
        for (VeRejectReason reason : VeRejectReason.values()) {
            waiting.add("waiting: " + VeAutotunePane.lowerFirst(reason.text));
        }
        for (double rpm : new double[]{0, 300}) {
            waiting.add("waiting: " + VeAutotunePane.lowerFirst(VeCellAim.notRunning(rpm).stateText()));
        }
        for (String sentence : waiting) {
            lines.add(new VeStatus.Line(VeStatus.Level.WAITING, sentence));
        }
        for (boolean live : new boolean[]{true, false}) {
            String learning = VeAutotunePane.learningLine(live, 0).text;
            lines.add(VeAutotunePane.learningLine(live, 0));
            lines.add(new VeStatus.Line(VeStatus.Level.WORKING, "on target, " + learning));
            for (String far : new String[]{"88 % rich, ", "88 % lean, ", "0.8 % lean, "}) {
                lines.add(new VeStatus.Line(VeStatus.Level.OFF_TARGET, far + learning));
            }
            lines.add(VeAutotunePane.learningLine(live, -1));
            lines.add(VeAutotunePane.learningLine(live, 1));
        }
        for (String sentence : new String[]{"stopped", "preview paused", "ready: press Start live tuning",
            VeAutotunePane.NOT_IN_SESSION + ": Stop, then Start"}) {
            lines.add(new VeStatus.Line(VeStatus.Level.IDLE, sentence));
        }
        for (String sentence : new String[]{VeAutotunePane.NO_WIDEBAND, VeAutotunePane.STOP_ENGINE,
            VeAutotunePane.NOT_CONNECTED, "paused: see the message below", "trims moved: start the engine",
            "moving the learned trims did not finish"}) {
            lines.add(new VeStatus.Line(VeStatus.Level.ACTION, sentence));
        }
        for (VeRejectReason stop : new VeRejectReason[]{VeRejectReason.BANK_MISMATCH, VeRejectReason.CHANNELS_UNMATCHED,
            VeRejectReason.UNITS_MISMATCH}) {
            lines.add(new VeStatus.Line(VeStatus.Level.ACTION, VeAutotunePane.notLearned(stop)));
        }
        for (String sentence : PROBLEMS) {
            lines.add(new VeStatus.Line(VeStatus.Level.DANGER, sentence));
        }
        return lines;
    }

    private static final String[] PROBLEMS = {VeAutotunePane.LEAN_ADDING, VeAutotunePane.LEAN_NO_MORE,
        VeAutotunePane.TRIMS_CHANGED_LINE, "the VE runs without its learned trims",
        "moving the learned trims did not finish"};
    private static final VeStatusStrip.Reading LEAN = new VeStatusStrip.Reading("AFR", "15.4", "12.7");

    private static List<String> drawn(VeStatusStrip.Row row) {
        return row.text.wrapped(row.text.getFontMetrics(row.text.getFont()), row.text.getWidth());
    }

    private static boolean cut(VeStatusStrip.Row row) {
        List<String> lines = drawn(row);
        return lines.get(lines.size() - 1).endsWith(VeMessageArea.MORE);
    }

    /**
     * [tag:ve_few_rows] Whatever the cards say on a small screen, the table stays where it is and keeps two rows. Only
     * a waiting line is ever cut there, and the hover text has all of it.
     */
    @Test
    void noSentenceOfACardMovesTheTable() throws Exception {
        for (int[] screen : new int[][]{WINDOWS_150, {12, 780, 355}, CONSOLE_150}) {
            VeTestFonts.inTheConsole(false, screen[0], () -> {
                VeAutotuneLivePaneTest.Rig rig = rig(24, true);
                VeAutotunePane pane = rig.pane;
                goLive(rig);
                size(pane, screen[1], screen[2]);
                if (!VeTestFonts.noWiderThanOnWindows(VeStatusStrip.Row.base()) && !"low".equals(shows(pane))) {
                    return;
                }
                assertEquals("low", shows(pane), pane.getSize() + "");
                int top = in(pane, pane.tableView.shownGrids().get(0)).y;
                boolean longer = false;
                for (int card = 0; card < 2; card++) {
                    for (VeStatus.Line line : sentences()) {
                        VeStatusStrip.Row row = pane.statusStrip.rows.get(card);
                        pane.statusStrip.show(card, line, LEAN);
                        size(pane, screen[1], screen[2]);
                        String at = pane.getSize() + ", card " + card + ": " + line;
                        assertEquals("low", shows(pane), at);
                        assertEquals(top, in(pane, pane.tableView.shownGrids().get(0)).y, at);
                        assertTrue(rows(pane) >= 2, at + ": " + rows(pane));
                        assertCardsWhole(pane, at);
                        if (cut(row)) {
                            longer = true;
                            assertEquals(VeStatus.Level.WAITING, line.level, at + ": " + drawn(row));
                            String whole = VeLiveWindow.html(VeStatusStrip.capital(line.text));
                            assertEquals(whole, row.text.getToolTipText(), at);
                            assertEquals(whole, row.getToolTipText(), at);
                        }
                    }
                }
                assertTrue(longer || screen[1] != 827 || !VeTestFonts.noWiderThanOnWindows(VeStatusStrip.Row.base()),
                    "a sentence longer than the card was checked");
            });
        }
    }

    /**
     * Over the table no sentence that says something is wrong or asks for something is cut: not the problems beside
     * longer names, and not the two longest instructions, which make the card higher.
     */
    @Test
    void noWarningIsCutOverTheTable() throws Exception {
        for (int size : new int[]{12, 15, 18}) {
            VeTestFonts.inTheConsole(false, size, () -> {
                for (String[] names : new String[][]{{"Rear", "Front"}, {"Cylinder 1", "Cylinder 2"},
                    {"Rear cylinder", "Front cylinder"}}) {
                    VeAutotuneLivePaneTest.Rig rig = rig(24, true);
                    VeAutotunePane pane = rig.pane;
                    goLive(rig);
                    pane.statusStrip.setRows(Arrays.asList(names));
                    int low = 0;
                    for (int width = 700; width <= 1240; width += 12) {
                        for (int card = 0; card < 2; card++) {
                            pane.statusStrip.show(card, new VeStatus.Line(VeStatus.Level.WAITING, VeStatus.CHANGING),
                                LEAN);
                        }
                        size(pane, scaled(width), scaled(355));
                        if (!"low".equals(shows(pane))) {
                            continue;
                        }
                        low++;
                        for (String problem : PROBLEMS) {
                            assertWarningWhole(pane, new VeStatus.Line(VeStatus.Level.DANGER, problem));
                        }
                        for (String todo : new String[]{VeAutotunePane.NOT_SENT, VeAutotunePane.NOT_WRITTEN}) {
                            assertWarningWhole(pane, new VeStatus.Line(VeStatus.Level.ACTION, todo));
                        }
                    }
                    assertTrue(low > 0, size + " px, " + names[0]);
                }
            });
        }
    }

    private static void assertWarningWhole(VeAutotunePane pane, VeStatus.Line line) {
        for (int card = 0; card < 2; card++) {
            pane.statusStrip.show(card, line, LEAN);
        }
        size(pane, pane.getWidth(), pane.getHeight());
        for (int card = 0; card < 2; card++) {
            VeStatusStrip.Row row = pane.statusStrip.rows.get(card);
            assertFalse(cut(row), pane.getSize() + ", " + row.name.getText() + ": " + drawn(row));
            assertWhole(pane, row, pane.getSize() + ", " + row.name.getText() + ": " + line);
        }
    }

    /** [tag:ve_few_rows] The counts give way where the narrow column has no height for them: whole or not there. */
    @Test
    void theCountsAreWholeOrNotThere() throws Exception {
        VeTestFonts.inTheConsole(false, 12, () -> {
            VeAutotuneLivePaneTest.Rig rig = rig(24, true);
            VeAutotunePane pane = rig.pane;
            goLive(rig);
            pane.applyState.setText("The ECU did not confirm the last write.");
            boolean shown = false;
            boolean hidden = false;
            for (int height = 330; height <= 400; height += 5) {
                size(pane, 827, height);
                if (!"low".equals(shows(pane))) {
                    continue;
                }
                if (pane.cockpit.counts.isVisible()) {
                    shown = true;
                    assertWhole(pane, pane.cockpit.counts, "827x" + height + ": the counts");
                } else {
                    hidden = true;
                }
                if (height == 335 && VeTestFonts.noWiderThanOnWindows(VeStatusStrip.Row.base())) {
                    assertFalse(pane.cockpit.counts.isVisible(), "827x335");
                }
            }
            assertTrue(shown, "with the height for them");
            // A wider font keeps the strip in the lowest of these panes.
            assertTrue(hidden || !VeTestFonts.noWiderThanOnWindows(VeStatusStrip.Row.base()), "without it");
        });
    }

    /** At this size the cards stay over the table and leave it its rows, before Start and once cells have changed. */
    @Test
    void theTableKeepsItsRowsAtStart() throws Exception {
        VeTestFonts.inTheConsole(false, 18, () -> {
            VeAutotuneLivePaneTest.Rig rig = rig(24, true);
            size(rig.pane, 1342, 580);
            String before = shows(rig.pane);
            assertTrue(rows(rig.pane) >= 3, before + " " + rows(rig.pane));
            goLive(rig);
            size(rig.pane, 1342, 580);
            assertEquals(before, shows(rig.pane));
            assertTrue(rows(rig.pane) >= 3, before + " " + rows(rig.pane));
            if (VeTestFonts.noWiderThanOnWindows(VeStatusStrip.Row.base())) {
                assertEquals("low", before);
            }
            assertSmallScreen(rig.pane, "1342x580");
        });
    }

    /**
     * [tag:ve_few_rows] A pane with rows enough keeps the legend, the higher choices and the lines of the messages; one
     * made larger gets them back.
     */
    @Test
    void theLegendAndTheChoicesComeBackWithTheRoom() throws Exception {
        VeTestFonts.inTheConsole(false, 12, () -> {
            VeAutotuneLivePaneTest.Rig rig = rig(24, true);
            goLive(rig);
            VeTableView view = rig.pane.tableView;
            size(rig.pane, 827, 355);
            assertFalse(view.legendPanel.isVisible());
            assertNotSame(view, view.bar().getParent(), "the choices are above the narrow column too");
            int low = view.choices.getHeight();
            size(rig.pane, 827, 700);
            assertEquals("strip", shows(rig.pane));
            assertTrue(view.legendPanel.isVisible());
            assertSame(view, view.bar().getParent());
            assertTrue(view.choices.getHeight() >= low);
            assertEquals(view.choices.getPreferredSize().height, view.choices.getHeight());
            assertTrue(rig.pane.cockpit.counts.isVisible());
        });
    }

    /** Open Settings scroll: the cards, the live numbers and a row of the table stay in one arrangement. */
    @Test
    void openSettingsKeepOneArrangementToo() throws Exception {
        for (int size : new int[]{12, 18}) {
            VeTestFonts.inTheConsole(false, size, () -> {
                VeAutotuneLivePaneTest.Rig rig = rig(24, true);
                goLive(rig);
                rig.pane.settingsSection.setOpen(true);
                for (int width : new int[]{827, 1000, 1300, 1600}) {
                    for (int height = 340; height <= 1000; height += 30) {
                        String at = size + " px, " + width + "x" + height;
                        size(rig.pane, scaled(width), scaled(height));
                        assertEquals(0, moves(rig, 4), at);
                        assertCardsWhole(rig.pane, at);
                    }
                }
            });
        }
    }
}
