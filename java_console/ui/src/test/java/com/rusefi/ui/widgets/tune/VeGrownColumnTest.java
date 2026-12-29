package com.rusefi.ui.widgets.tune;

import com.opensr5.ini.IniFileModel;
import com.rusefi.core.preferences.storage.Node;
import com.rusefi.ini.reader.IniParsingException;
import org.junit.jupiter.api.Test;

import javax.swing.*;
import javax.swing.plaf.FontUIResource;
import java.awt.*;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.frame;
import static org.junit.jupiter.api.Assertions.*;

/**
 * [tag:ve_grown_column] The live numbers' column on a larger pane: everything in it grows together, with the pane's
 * size alone, and the table pays for none of it. Sizes are the pane's at the console's 100 %.
 */
class VeGrownColumnTest {
    private static final int REAR = 0;
    private static final int BOTH = 2;
    /** The tab's share of a 1366 x 768 and of a 1920 x 1080 screen. */
    private static final int[] SMALL = {1350, 643};
    private static final int[] LARGE = {1904, 955};

    private static IniFileModel ini() {
        try {
            return VeAutotuneTestModel.ini();
        } catch (IniParsingException e) {
            throw new AssertionError(e);
        }
    }

    /** The test's small tables, which take the live data, counted as wide as the usual 24 columns. */
    private static VeAutotuneLivePaneTest.Rig rig() {
        VeAutotuneLivePaneTest.Rig rig = new VeAutotuneLivePaneTest.Rig(ini(), VeAutotuneTestModel.image(true), null,
            new Node());
        rig.pane.statusClock = () -> rig.time;
        rig.pane.tableView.extraColumnsForUnitTest = 24
            - (rig.pane.tableView.grids.get(0).table.getColumnCount() - 1);
        return rig;
    }

    /** Two tables of 24 x 16 cells, as in the usual tune. */
    private static VeAutotunePane bigPane() {
        VeAutotunePane pane = new VeAutotuneLivePaneTest.Rig(VeCockpitTest.bigIni(), VeCockpitTest.bigImage(), null,
            new Node()).pane;
        pane.introCard.setVisible(false);
        pane.tableView.setView(VeTableCells.View.TODO);
        size(pane, SMALL);
        pane.tableView.cylinders[BOTH].doClick();
        return pane;
    }

    private static int scaled(int pixels) {
        return Math.round(pixels * VeCellTarget.unit());
    }

    private static void size(VeAutotunePane pane, int... size) {
        layout(pane, scaled(size[0]), scaled(size[1]));
    }

    private static void layout(VeAutotunePane pane, int width, int height) {
        pane.setSize(width, height);
        for (int pass = 0; pass < 3; pass++) {
            VeTableViewTest.layout(pane);
        }
    }

    /**
     * In the console's light look, at 100 % and as a 150 % font scale gives it: its own font, and where it is installed
     * the one in which a table of 24 columns leaves the column its room from the width of a 1366 x 768 screen on.
     */
    private static void atBothScales(Runnable check) throws Exception {
        VeTestFonts.inTheConsole(() -> {
            for (String family : new String[]{null, "Open Sans"}) {
                if (family != null && !VeTestFonts.installed(family)) {
                    continue;
                }
                for (float scale : new float[]{1, 1.5f}) {
                    Font own = UIManager.getFont("Label.font");
                    Font font = (family == null ? own : new Font(family, Font.PLAIN, own.getSize()))
                        .deriveFont(own.getSize2D() * scale);
                    withFont(font, check);
                }
            }
        });
    }

    /** Every font of the console from this one, as its font scale sets them. */
    private static void withFont(Font font, Runnable check) {
        Object own = UIManager.put("defaultFont", new FontUIResource(font));
        try {
            assertEquals(font.getSize2D(), UIManager.getFont("Label.font").getSize2D(), 0.01);
            assertEquals(font.getSize2D(), UIManager.getFont("ToggleButton.font").getSize2D(), 0.01);
            check.run();
        } finally {
            UIManager.put("defaultFont", own);
        }
    }

    /** How much larger than usual each kind of word and number in the column is. */
    private static Map<String, Float> sizes(VeAutotunePane pane) {
        float base = VeStatusStrip.Row.base().getSize2D();
        VeStatusStrip.Row row = pane.statusStrip.rows.get(REAR);
        Map<String, Float> sizes = new LinkedHashMap<>();
        sizes.put("reading", row.measured.getFont().getSize2D() / VeStatusStrip.READING_SCALE / base);
        sizes.put("target", row.target.getFont().getSize2D() / VeStatusStrip.TARGET_SCALE_COLUMN / base);
        sizes.put("caption", row.targetCaption.getFont().getSize2D() / base);
        sizes.put("sentence", row.text.getFont().getSize2D() / VeStatusStrip.SENTENCE_SCALE / base);
        sizes.put("name", row.name.getFont().getSize2D() / VeStatusStrip.NAME_SCALE / base);
        sizes.put("rpm", pane.cockpit.rpm.value.getFont().getSize2D() / VeCockpit.LIVE_SCALE / base);
        sizes.put("cell box", pane.cockpit.target.grownFont().getSize2D() / base);
        sizes.put("counts", pane.cockpit.counts.getFont().getSize2D() / VeCockpit.COUNTS_SCALE / base);
        return sizes;
    }

    private static void everythingIs(double grown, VeAutotunePane pane, String where) {
        assertEquals(grown, pane.cockpit.grown(), 0.001, where);
        sizes(pane).forEach((what, size) -> assertEquals(grown, size, 0.01, where + ": " + what));
    }

    /** Nothing changes on a 1366 x 768 screen; on a 1920 x 1080 one everything is 40 % larger. */
    @Test
    void theNumbersAreLargerOnALargerPaneAllTogether() throws Exception {
        atBothScales(() -> {
            VeAutotunePane pane = rig().pane;
            size(pane, SMALL);
            assertEquals(1, pane.cockpit.grown(), 0.001, "1366 x 768");
            if (pane.cockpitWide()) {
                everythingIs(1, pane, "1366 x 768");
                assertTrue(pane.cockpit.getWidth() <= scaled(VeCockpit.WIDTH), "as wide as usual");
            } else {
                assertNotEquals("Open Sans", VeStatusStrip.Row.base().getFamily());
            }
            size(pane, LARGE);
            everythingIs(1.4, pane, "1920 x 1080");
            assertTrue(pane.cockpit.getWidth() > scaled(VeCockpit.WIDTH), "wider: " + pane.cockpit.getWidth());
            Font font = VeStatusStrip.Row.base();
            if (VeTestFonts.noWiderThanOnWindows(font) || "Open Sans".equals(font.getFamily())) {
                assertEquals(scaled(VeCockpit.WIDTH + 100), pane.cockpit.getWidth(), "and by as much as asked");
            }
            float before = 1;
            Set<Float> steps = new HashSet<>();
            for (int height = 600; height <= 1300; height += 10) {
                size(pane, LARGE[0], height);
                float grown = pane.cockpit.grown();
                everythingIs(grown, pane, "height " + height);
                assertTrue(grown >= before, height + ": a higher pane never shows them smaller");
                before = grown;
                steps.add(grown);
            }
            assertEquals(5, steps.size(), "from as usual to 40 % larger in steps: " + steps);
            // Narrow: the strip and the cards over the table stay as they are, however high the pane.
            for (int height : new int[]{500, 660, 1300}) {
                size(pane, 1010, height);
                assertFalse(pane.cockpitWide());
                assertEquals(1, pane.cockpit.grown(), 0.001);
                assertEquals(VeStatusStrip.Row.base().getSize2D() * VeStatusStrip.SENTENCE_SCALE,
                    pane.statusStrip.rows.get(REAR).text.getFont().getSize2D(), 0.01, "strip at " + height);
            }
        });
    }

    private static int wholeRows(VeCellGrid grid) {
        Rectangle shown = grid.table.getVisibleRect();
        int whole = 0;
        for (int row = 0; row < grid.table.getRowCount(); row++) {
            Rectangle cell = grid.table.getCellRect(row, 1, false);
            whole += cell.y >= shown.y && cell.y + cell.height <= shown.y + shown.height ? 1 : 0;
        }
        return whole;
    }

    private static boolean sideways(VeCellGrid grid) {
        return ((JScrollPane) SwingUtilities.getAncestorOfClass(JScrollPane.class, grid.table))
            .getHorizontalScrollBar().isVisible();
    }

    /** What the pane shows of the tables: where, how many rows whole, and whether one scrolls sideways. */
    private static List<Object> tables(VeAutotunePane pane, List<Integer> rows) {
        VeTableView view = pane.tableView;
        List<Object> shown = new ArrayList<>();
        shown.add(pane.cockpitWide() ? "column" : pane.cockpitLow() ? "low" : "strip");
        List<VeCellGrid> grids = view.showsJoint() ? Collections.singletonList(view.joint) : view.shownGrids();
        shown.add(view.showsJoint() ? "one for both" : grids.size() < 2 ? "one" : grids.get(0).getY()
            == grids.get(1).getY() ? "side by side" : "one above the other");
        for (VeCellGrid grid : grids) {
            shown.add(sideways(grid) ? "sideways" : "");
            rows.add(wholeRows(grid));
        }
        return shown;
    }

    /**
     * The same tables, all as whole as with the usual column, at this size in pixels.
     * @return what the pane shows
     */
    private static List<Object> costsNothing(VeAutotunePane pane, int width, int height) {
        List<Integer> usualRows = new ArrayList<>();
        pane.cockpit.mostGrownForUnitTest = 0;
        layout(pane, width, height);
        List<Object> usual = tables(pane, usualRows);
        pane.cockpit.mostGrownForUnitTest = VeCockpit.GROWN_MOST;
        layout(pane, width, height);
        String where = width + " x " + height + " " + pane.tableView.view() + " " + pane.cockpit.grown();
        List<Integer> rows = new ArrayList<>();
        assertEquals(usual, tables(pane, rows), where);
        for (int i = 0; i < rows.size(); i++) {
            assertTrue(rows.get(i) >= usualRows.get(i), where + ": " + rows + " rows, not " + usualRows);
        }
        return usual;
    }

    /** Never a row less, never another arrangement and never a table that scrolls because the column is larger. */
    @Test
    void theTablePaysForNoneOfIt() throws Exception {
        VeTestFonts.inTheConsole(() -> {
            VeAutotunePane pane = bigPane();
            Set<Object> arrangements = new HashSet<>();
            int sizes = 0;
            int grown = 0;
            for (VeTableCells.View view : new VeTableCells.View[]{VeTableCells.View.TODO, VeTableCells.View.VE}) {
                pane.tableView.setView(view);
                for (int width = 1080; width <= 2700; width += 108) {
                    for (int height = 643; height <= 1400; height += 63) {
                        arrangements.add(costsNothing(pane, scaled(width), scaled(height)));
                        sizes++;
                        grown += pane.cockpit.grown() > 1 ? 1 : 0;
                    }
                }
            }
            assertTrue(grown > sizes / 2, "the column grew at " + grown + " of " + sizes);
            assertTrue(arrangements.size() >= 4, "every arrangement was seen: " + arrangements);
        });
    }

    /**
     * Where the legend just fits beside the choices next to the usual column, and the pane is just high enough for one
     * table above the other: the legend on a line of its own would take the second table away. In every view, whose
     * captions differ in length.
     */
    @Test
    void theLegendKeepsItsPlaceAndBothTheirs() throws Exception {
        VeTestFonts.inTheConsole(() -> {
            VeAutotunePane pane = bigPane();
            int[] legend = pane.tableView.oneRowWidths();
            assertTrue(legend[0] < legend[1], "the captions differ: " + java.util.Arrays.toString(legend));
            for (VeTableCells.View view : VeTableCells.View.values()) {
                if (view == VeTableCells.View.TODO) {
                    // It has one table for both where two do not fit.
                    continue;
                }
                pane.tableView.setView(view);
                int from = legend[0] + scaled(VeCockpit.WIDTH);
                // Any wider and the two tables fit side by side.
                int to = Math.min(legend[1] + scaled(VeCockpit.WIDTH + 140), pane.tableView.sideBySideWidth()
                    + scaled(VeCockpit.WIDTH));
                int lowest = lowestForBoth(pane, to);
                int seen = 0;
                for (int width = from; width <= to; width += scaled(12)) {
                    for (int height = lowest - scaled(4); height <= lowest + scaled(28); height += scaled(8)) {
                        seen += costsNothing(pane, width, height).contains("one above the other") ? 1 : 0;
                    }
                }
                assertTrue(seen > 0, view + " from " + from + " to " + to + " x " + lowest);
            }
        });
    }

    /**
     * A lean pull to the session limit makes the text under the tables longer, a line more in less width: where both
     * tables stay beside the usual column, they stay beside a larger one, from Start to the limit and after Stop.
     */
    @Test
    void bothTablesStayWhenAPullReachesTheSessionLimit() throws Exception {
        VeTestFonts.inTheConsole(() -> {
            for (String family : new String[]{"Open Sans", "Segoe UI", "DejaVu Sans"}) {
                if (VeTestFonts.installed(family)) {
                    withFont(new Font(family, Font.PLAIN, 12), () -> bothStayAtTheSessionLimit(family));
                }
            }
        });
    }

    private static void bothStayAtTheSessionLimit(String family) {
        VeAutotuneLivePaneTest.Rig rig = new VeAutotuneLivePaneTest.Rig(VeCockpitTest.bigIni(),
            VeCockpitTest.bigImage(), null, new Node());
        VeAutotunePane pane = rig.pane;
        pane.introCard.setVisible(false);
        pane.tableView.setView(VeTableCells.View.VE);
        layout(pane, 1700, 1100);
        pane.tableView.cylinders[BOTH].doClick();
        int lowest = lowestForBoth(pane, 1700);
        Set<Float> grown = new HashSet<>();
        Set<Integer> lines = new HashSet<>();
        rig.frames(big(3000, 50, 1.0), 1);
        pane.start.doClick();
        for (int stage = 0; stage < 5; stage++) {
            if (stage == 4) {
                pane.start.doClick();
                pane.resultCard.setVisible(false);
            }
            // Riding, then leaner and leaner at two loads.
            rig.frames(big(3000 + 500 * stage, 50 + 10 * stage, stage == 0 ? 1.0 : 1.6), stage == 4 ? 1 : 30);
            assertEquals(stage < 4, pane.liveActive(), rig.notes.toString());
            for (int width = 1400; width <= 2040; width += 32) {
                for (int height = lowest - 4; height <= lowest + 40; height += 4) {
                    if (costsNothing(pane, width, height).contains("one above the other")) {
                        grown.add(pane.cockpit.grown());
                        lines.add(pane.sessionArea.shownLines());
                    }
                }
            }
        }
        String text = pane.sessionArea.text();
        assertTrue(text.split("at the session limit", -1).length == 3, "both cylinders reached it: " + text);
        assertTrue(grown.size() > 1, family + ": beside the usual column and larger ones: " + grown);
        assertTrue(lines.size() > 1, family + ": the text took a line more: " + lines);
    }

    private static Map<String, Double> big(double rpm, double load, double lambda) {
        Map<String, Double> frame = new HashMap<>(frame(true, rpm, load, lambda, 1.0));
        frame.put("veTableYAxis", load);
        return frame;
    }

    /**
     * A wider pane shows the numbers smaller at one place only: where the two tables come to stand side by side beside
     * the usual column, and not yet beside a larger one. A line of text costs the second table nothing in a pane lower
     * than it needs or a few lines higher.
     */
    @Test
    void aWiderPaneShowsTheNumbersSmallerOnlyForTwoTablesSideBySide() throws Exception {
        VeTestFonts.inTheConsole(() -> {
            for (String family : new String[]{"Open Sans", "Segoe UI", "DejaVu Sans"}) {
                if (VeTestFonts.installed(family)) {
                    withFont(new Font(family, Font.PLAIN, 12), () -> smallerOnlySideBySide(family));
                }
            }
        });
    }

    private static void smallerOnlySideBySide(String family) {
        VeAutotunePane pane = bigPane();
        VeTableView view = pane.tableView;
        view.setView(VeTableCells.View.VE);
        // The widest pane without the two side by side: there the legend stands beside the choices.
        int stacked = lowestForBoth(pane, view.sideBySideWidth() + VeCockpit.WIDTH);
        // The legend's line, a third one of the session's text and a message.
        int lines = 4 * view.getFontMetrics(view.getFont()).getHeight() + 4;
        for (int height : new int[]{850, stacked - 2, stacked + lines, 1300}) {
            int falls = 0;
            float before = 1;
            for (int width = 1250; width <= 2760; width += 10) {
                layout(pane, width, height);
                float grown = pane.cockpit.grown();
                if (grown < before) {
                    falls++;
                    // The pane's two borders and the gap beside the column.
                    int usual = width - VeCockpit.WIDTH - 3 * VeCockpit.GAP;
                    assertTrue(usual >= view.sideBySideWidth() && usual - 10 < view.sideBySideWidth(),
                        family + ", " + width + " x " + height + ": " + before + ", then " + grown);
                }
                before = grown;
            }
            assertEquals(1, falls, family + " at " + height);
            assertEquals(height == 850 ? 1.2 : 1.4, before, 0.001, family + " at " + height + ": back to the largest");
        }
    }

    /** The lowest pane this wide that shows one table above the other beside the usual column. */
    private static int lowestForBoth(VeAutotunePane pane, int width) {
        pane.cockpit.mostGrownForUnitTest = 0;
        for (int height = scaled(800); height < scaled(1400); height += 2) {
            layout(pane, width, height);
            if (tables(pane, new ArrayList<>()).contains("one above the other")) {
                pane.cockpit.mostGrownForUnitTest = VeCockpit.GROWN_MOST;
                return height;
            }
        }
        throw new AssertionError("two tables never fit at " + width);
    }

    /** All 16 rows beside the larger numbers. */
    @Test
    void theWholeTableShowsBesideTheLargerNumbers() throws Exception {
        VeTestFonts.inTheConsole(() -> {
            VeAutotunePane pane = bigPane();
            for (int[] size : new int[][]{{1500, 800}, {1600, 850}, LARGE, {1900, 1000}, {2560, 1300}}) {
                size(pane, size);
                List<Integer> rows = new ArrayList<>();
                List<Object> shown = tables(pane, rows);
                String where = size[0] + " x " + size[1] + ": " + shown;
                assertTrue(pane.cockpit.grown() > 1, where);
                assertFalse(shown.contains("sideways"), where);
                rows.forEach(whole -> assertEquals(16, whole.intValue(), where));
            }
        });
    }

    private static void leanAtFullLoad(VeAutotuneLivePaneTest.Rig rig) {
        for (int i = 0; i < 20 && rig.pane.statusStrip.rows.get(REAR).level != VeStatus.Level.DANGER; i++) {
            Map<String, Double> wot = frame(true, 3000, 90, 1.25, 1.0);
            wot.put("currentVe", rig.rear(3, 2));
            wot.put("ve2value", VeOldLimits.tune(new VeAutotune(ini(), rig.ecu.ram,
                ini().getVeAnalyzeMaps().get(1))).ve.values[3][2]);
            rig.frames(wot, 0.5);
        }
        assertEquals(VeStatus.Level.DANGER, rig.pane.statusStrip.rows.get(REAR).level);
    }

    private static void usual(VeAutotunePane pane, int[] size, String where) {
        assertEquals(1, pane.cockpit.grown(), 0, where);
        assertTrue(size == SMALL || pane.cockpitWide(), where + ": a column");
        if (pane.cockpitWide()) {
            everythingIs(1, pane, where);
        }
    }

    /**
     * The size follows the pane and whether the Settings are open: not the data, the view, the cylinders or the result.
     */
    @Test
    void nothingShownChangesTheSize() throws Exception {
        atBothScales(() -> {
            for (int[] size : new int[][]{SMALL, {1600, 850}, LARGE}) {
                VeAutotuneLivePaneTest.Rig rig = rig();
                VeAutotunePane pane = rig.pane;
                Map<String, Float> grown = new LinkedHashMap<>();
                // The width while there is a column: in a wide font a low pane has none.
                Map<String, Integer> widths = new LinkedHashMap<>();
                java.util.function.Consumer<String> look = state -> {
                    size(pane, size);
                    grown.put(state, pane.cockpit.grown());
                    if (pane.cockpitWide()) {
                        widths.put(state, pane.cockpit.getWidth());
                    }
                };
                look.accept("nothing yet");
                rig.frames(frame(true, 2000, 50, 1.08, 1.08), 1);
                look.accept("data");
                pane.start.doClick();
                rig.frames(frame(true, 2000, 50, 1.08, 1.0), 2);
                assertTrue(pane.liveActive(), rig.notes.toString());
                look.accept("learning");
                for (VeTableCells.View view : VeTableCells.View.values()) {
                    pane.tableView.setView(view);
                    look.accept(view.label);
                }
                pane.tableView.cylinders[BOTH].doClick();
                look.accept("both");
                leanAtFullLoad(rig);
                look.accept("LEAN");
                pane.settingsSection.setOpen(true);
                for (int cylinder : new int[]{BOTH, REAR}) {
                    pane.tableView.cylinders[cylinder].doClick();
                    for (VeTableCells.View view : VeTableCells.View.values()) {
                        pane.tableView.setView(view);
                        size(pane, size);
                        usual(pane, size, "Settings open, " + view.label);
                        rig.frames(frame(true, 2000, 50, 1.08, 1.0), 0.5);
                        pane.showCockpit();
                        size(pane, size);
                        usual(pane, size, "Settings open and data, " + view.label);
                    }
                }
                pane.settingsSection.setOpen(false);
                look.accept("Settings folded again");
                pane.start.doClick();
                pane.tableView.cells().invalidate();
                pane.refresh();
                assertTrue(pane.resultCard.isVisible());
                look.accept("result");
                String where = size[0] + " x " + size[1] + ": ";
                assertEquals(1, new HashSet<>(grown.values()).size(), where + grown);
                assertTrue(new HashSet<>(widths.values()).size() <= 1, where + widths);
                assertTrue(size == SMALL || widths.size() == grown.size(), where + "always a column: " + widths);
            }
        });
    }

    private static int settingsShown(VeAutotunePane pane) {
        return pane.settingsSection.content.getParent().getParent().getHeight();
    }

    /** Open Settings show as much as beside the usual column, and take it at once. */
    @Test
    void theOpenSettingsHaveTheRoomTheNumbersGrewBy() throws Exception {
        atBothScales(() -> {
            for (int[] size : new int[][]{SMALL, {1600, 850}, LARGE, {1900, 1100}}) {
                int[] shown = new int[2];
                for (int i = 0; i < 2; i++) {
                    VeAutotuneLivePaneTest.Rig rig = rig();
                    VeAutotunePane pane = rig.pane;
                    if (i == 1) {
                        pane.cockpit.mostGrownForUnitTest = 0;
                    }
                    rig.frames(frame(true, 2000, 50, 1.08, 1.08), 1);
                    pane.start.doClick();
                    rig.frames(frame(true, 2000, 50, 1.08, 1.08), 1);
                    size(pane, size);
                    assertEquals(i == 0 && size != SMALL, pane.cockpit.grown() > 1, size[0] + " x " + size[1]);
                    pane.settingsSection.setOpen(true);
                    VeTableViewTest.layout(pane);
                    shown[i] = settingsShown(pane);
                    size(pane, size);
                    assertEquals(shown[i], settingsShown(pane), "at once");
                }
                assertTrue(shown[1] > 0);
                assertEquals(shown[1], shown[0], size[0] + " x " + size[1]);
            }
        });
    }

    /**
     * The counts keep the lines they once took: none of the larger words may stay behind as an empty line when the
     * column is the usual one again, with the Settings open or in a small window, since the cell box would pay for it.
     */
    @Test
    void theUsualColumnIsTheSameAfterTheLargerOne() throws Exception {
        atBothScales(() -> {
            for (boolean live : new boolean[]{false, true}) {
                List<List<String>> seen = new ArrayList<>();
                for (int most : new int[]{0, VeCockpit.GROWN_MOST}) {
                    VeAutotuneLivePaneTest.Rig rig = rig();
                    VeAutotunePane pane = rig.pane;
                    pane.cockpit.mostGrownForUnitTest = most;
                    rig.frames(frame(true, 2000, 50, 1.08, 1.08), 1);
                    if (live) {
                        pane.start.doClick();
                        rig.frames(frame(true, 2000, 50, 1.08, 1.08), 1);
                    }
                    size(pane, LARGE);
                    assertEquals(most > 0, pane.cockpit.grown() > 1);
                    List<String> heights = new ArrayList<>();
                    for (int times = 1; times <= 3; times++) {
                        pane.settingsSection.setOpen(true);
                        size(pane, LARGE);
                        heights.add("Settings open, " + times + ": " + countsAndBox(pane));
                        pane.settingsSection.setOpen(false);
                        size(pane, LARGE);
                    }
                    for (int height : new int[]{660, 643, 580, 570, 560}) {
                        size(pane, SMALL[0] + 16, height);
                        heights.add("then " + height + " high: " + countsAndBox(pane));
                    }
                    seen.add(heights);
                }
                assertEquals(String.join("\n", seen.get(0)), String.join("\n", seen.get(1)), "live tuning " + live);
            }
        });
    }

    private static String countsAndBox(VeAutotunePane pane) {
        assertEquals(1, pane.cockpit.grown(), 0.001);
        return "counts " + pane.cockpit.counts.getHeight() + ", box " + (pane.cockpit.target.isVisible()
            ? pane.cockpit.target.getHeight() : 0);
    }

    /** With the Settings open and folded, one and two cell boxes, the warning on a card: all of the column shows. */
    @Test
    void nothingInTheLargerColumnIsCut() throws Exception {
        atBothScales(() -> {
            VeAutotuneLivePaneTest.Rig rig = rig();
            VeAutotunePane pane = rig.pane;
            rig.frames(frame(true, 2000, 50, 1.08, 1.08), 1);
            pane.start.doClick();
            rig.frames(frame(true, 2000, 50, 1.08, 1.08), 2);
            leanAtFullLoad(rig);
            Set<Float> steps = new HashSet<>();
            Set<Integer> boxes = new HashSet<>();
            for (int cylinder : new int[]{REAR, BOTH}) {
                pane.tableView.cylinders[cylinder].doClick();
                for (boolean open : new boolean[]{false, true}) {
                    pane.settingsSection.setOpen(open);
                    for (int height : new int[]{643, 765, 800, 825, 850, 885, 945, 955, 1100, 1300}) {
                        for (int width : new int[]{1500, 1904, 2560}) {
                            size(pane, width, height);
                            pane.showCockpit();
                            size(pane, width, height);
                            String where = width + " x " + height + (open ? ", Settings open" : "") + ", "
                                + pane.cockpit.grown() + ": ";
                            assertTrue(pane.cockpitWide(), where);
                            steps.add(pane.cockpit.grown());
                            boxes.add(pane.cockpit.target.targets().size());
                            for (VeStatusStrip.Row row : pane.statusStrip.rows) {
                                whole(pane, row, where + "a card");
                                assertTrue(row.getHeight() >= row.getPreferredSize().height, where + "a card");
                                VeAutotuneScreenTest.assertWhole(row, where);
                            }
                            for (JComponent part : new JComponent[]{pane.cockpit.rpm, pane.cockpit.load,
                                pane.cockpit.counts}) {
                                whole(pane, part, where + part.getAccessibleContext().getAccessibleName());
                                assertTrue(part.getHeight() >= part.getPreferredSize().height, where);
                            }
                            assertTrue(pane.cockpit.target.isVisible(), where + "the cell box stays");
                            whole(pane, pane.cockpit.target, where + "the cell box");
                            assertTrue(pane.cockpit.target.getHeight() >= Math.floor(VeCockpit.MIN_TARGET_HEIGHT
                                * pane.cockpit.grown() * VeCellTarget.unit()), where + pane.cockpit.target.getHeight());
                        }
                    }
                }
            }
            assertEquals(5, steps.size(), "every step was seen: " + steps);
            assertEquals(2, boxes.size(), "one box and two were seen: " + boxes);
        });
    }

    /**
     * The engine speed and a load of three digits beside or under their captions, the cylinder's name beside its AFR:
     * no word runs into another one at any step, in any font. A column narrower than usual holds the words of the fonts
     * of Windows and of Open Sans only.
     */
    @Test
    void theLargerWordsNeverRunIntoEachOther() throws Exception {
        VeTestFonts.inTheConsole(() -> {
            for (String family : new String[]{"Open Sans", "Segoe UI", "DejaVu Sans", Font.DIALOG}) {
                if (!VeTestFonts.installed(family)) {
                    continue;
                }
                for (int size = 12; size <= 18; size += 3) {
                    withFont(new Font(family, Font.PLAIN, size), () -> noWordRunsIntoAnother(family + " "
                        + VeStatusStrip.Row.base().getSize2D()));
                }
            }
        });
    }

    private static void noWordRunsIntoAnother(String font) {
        VeAutotuneLivePaneTest.Rig rig = rig();
        VeAutotunePane pane = rig.pane;
        rig.frames(frame(true, 2000, 50, 1.0, 1.0), 1);
        Set<Float> steps = new HashSet<>();
        for (int width = 1250; width <= 2610; width += 34) {
            for (int height : new int[]{643, 765, 825, 885, 955}) {
                size(pane, width, height);
                boolean whole = pane.cockpit.getWidth() >= scaled(VeCockpit.WIDTH);
                assertTrue(whole || pane.cockpit.grown() == 1, "larger only at its whole width");
                if (!pane.cockpitWide() || !whole && !font.startsWith("Open Sans")
                        && !VeTestFonts.noWiderThanOnWindows(VeStatusStrip.Row.base())) {
                    continue;
                }
                String where = font + ", " + width + " x " + height + ", " + pane.cockpit.grown() + ", column "
                    + pane.cockpit.getWidth() + ": ";
                steps.add(pane.cockpit.grown());
                pane.cockpit.showLive(13500, 101, "kPa", 1);
                boolean beside = besideIn(pane.cockpit, pane.cockpit.rpm, "88888")
                    && besideIn(pane.cockpit, pane.cockpit.load, "888.8");
                for (VeCockpit.Tile tile : new VeCockpit.Tile[]{pane.cockpit.rpm, pane.cockpit.load}) {
                    tile.doLayout();
                    assertEquals(beside, tile.caption.getY() > tile.value.getY(), where + "beside where it has room");
                    Rectangle caption = ink(tile.caption);
                    Rectangle value = ink(tile.value);
                    Rectangle unit = ink(tile.unit);
                    String numbers = where + caption + value + unit;
                    assertFalse(caption.intersects(value), numbers);
                    assertTrue(tile.unit.getText().isEmpty() || value.x + value.width <= unit.x, numbers);
                    assertTrue(new Rectangle(tile.getSize()).contains(caption.union(value)), numbers);
                }
                VeStatusStrip.Row row = pane.statusStrip.rows.get(REAR);
                row.show(new VeStatus.Line(VeStatus.Level.WORKING, "on target, learning"),
                    new VeStatusStrip.Reading("AFR", "14.1", "14.0"));
                row.doLayout();
                if (whole) {
                    Rectangle name = ink(row.name);
                    Rectangle reading = ink(row.measured);
                    assertTrue(row.name.getWidth() >= name.width, where + "the whole name");
                    assertTrue(name.x + name.width < reading.x, where + name + reading);
                    assertTrue(reading.x + reading.width <= ink(row.unit).x, where + reading);
                    assertTrue(row.unit.getX() + ink(row.unit).width < ink(row.target).x, where + reading);
                    assertTrue(ink(row.targetCaption).x > row.unit.getX() + ink(row.unit).width, where);
                }
            }
        }
        assertEquals(5, steps.size(), font + ": every step was seen: " + steps);
    }

    /** Whether the caption has room beside the widest number and the unit, when there is one. */
    private static boolean besideIn(VeCockpit cockpit, VeCockpit.Tile tile, String widest) {
        tile.doLayout();
        Insets insets = tile.getInsets();
        int right = tile.unit.getText().isEmpty() ? tile.getWidth() - insets.right : tile.unit.getX()
            - Math.round(VeCockpit.SMALL * cockpit.grown() * VeCellTarget.unit());
        return ink(tile.caption).width + gap(cockpit)
            + tile.value.getFontMetrics(tile.value.getFont()).stringWidth(widest) <= right - insets.left;
    }

    /** The caption stands beside the number only where a gap is left between it and the widest number. */
    @Test
    void aCaptionBesideItsNumberKeepsAGap() throws Exception {
        atBothScales(() -> {
            VeAutotunePane pane = rig().pane;
            for (int[] size : new int[][]{SMALL, LARGE}) {
                size(pane, size);
                pane.cockpit.showLive(88888, 888.8, "kPa", 1);
                for (VeCockpit.Tile tile : new VeCockpit.Tile[]{pane.cockpit.rpm, pane.cockpit.load}) {
                    int width = 1;
                    while (!tile.holdsBoth(width)) {
                        width++;
                    }
                    tile.inline = true;
                    tile.setSize(width, tile.getPreferredSize().height);
                    tile.doLayout();
                    Rectangle caption = ink(tile.caption);
                    Rectangle value = ink(tile.value);
                    int gap = value.x - caption.x - caption.width;
                    assertTrue(gap >= gap(pane.cockpit), gap + " px at " + pane.cockpit.grown() + ": " + caption
                        + value);
                }
            }
        });
    }

    private static int gap(VeCockpit cockpit) {
        return Math.round(2 * cockpit.grown() * VeCellTarget.unit());
    }

    /**
     * The box grows less in width than its words do. Where the engine is, the status and the cell's line are written
     * whole at every step wherever the box of the usual size writes them whole.
     */
    @Test
    void theGrownBoxCutsNoWordsThatTheUsualOneShows() throws Exception {
        VeTestFonts.inTheConsole(() -> {
            for (String family : new String[]{"Open Sans", "Segoe UI", "DejaVu Sans", Font.DIALOG}) {
                if (!VeTestFonts.installed(family)) {
                    continue;
                }
                for (int size = 12; size <= 18; size += 3) {
                    withFont(new Font(family, Font.PLAIN, size), () -> noWordsCutByGrowing(family + " "
                        + VeStatusStrip.Row.base().getSize2D()));
                }
            }
        });
    }

    private static void noWordsCutByGrowing(String font) {
        VeCellAim.Axis rpm = VeCellAim.Axis.rpm(new Double[]{1000.0, 3000.0, 6500.0}, 3);
        VeCellAim.Axis load = VeCellAim.Axis.load(new Double[]{30.0, 60.0, 100.0}, 3, "kPa", 1);
        double[][] points = {{7000, 105}, {7000, 60}, {3000, 20}, {500, 20}, {2000, 60}, {3000, 80}, {3000, 60}};
        String[] statuses = {VeCockpit.DONE, VeCockpit.NO_DATA, VeCockpit.LIMIT, VeCockpit.SESSION_LIMIT_STATUS,
            VeCockpit.NO_FUEL_OUT_STATUS, VeCockpit.HELD_BY_CORRECTION, VeCockpit.TRIMS_UNREAD,
            VeCockpit.TRIMS_MISMATCH, VeCockpit.CHANGING_WITH_START, "Trim -15 % holds it - Move trims"};
        String[] lines = {VeCockpit.INSIDE_BAND, "Wants +12.5 % \u00b7 data 100 % \u00b7 (0.45 AFR)",
            "Session limit, still 19 % lean - Stop, then Start", "Average on target \u00b7 band \u00b1 0.5 %"};
        int whole = 0;
        for (int i = 0; i < Math.max(points.length, statuses.length); i++) {
            VeCellTarget.Target target = new VeCellTarget.Target("Rear", VeCellAim.of(rpm, load,
                points[i % points.length][0], points[i % points.length][1]), "101.0", Color.GRAY, statuses[i],
                VeStatus.Level.WAITING, lines[i % lines.length]);
            List<String> usual = null;
            for (int step = 0; step <= VeCockpit.GROWN_MOST; step++) {
                VeCellTarget box = new VeCellTarget();
                box.setGrown(1 + step / 10f);
                // What the column keeps free at its sides.
                box.setSize(VeCockpit.widest(step) - scaled(2 * VeCockpit.GAP + 2), scaled(380));
                box.show(target);
                box.paint(new java.awt.image.BufferedImage(1, 1, java.awt.image.BufferedImage.TYPE_INT_RGB)
                    .createGraphics());
                List<String> words = new ArrayList<>(box.stateWordsForUnitTest());
                words.addAll(box.statusTextsForUnitTest());
                words.addAll(box.detailTextsForUnitTest());
                assertEquals(3, words.size());
                usual = usual == null ? words : usual;
                for (int at = 0; at < words.size(); at++) {
                    if (!usual.get(at).endsWith("...")) {
                        whole++;
                        String where = font + ", step " + step + ": " + words.get(at);
                        assertFalse(words.get(at).endsWith("..."), where);
                        assertTrue(at > 0 || words.get(at).equals(usual.get(at)), where + ", where the engine is");
                    }
                }
            }
        }
        assertTrue(whole >= 100, font + ": " + whole);
    }

    /** Where a label's words are: from its left or its right edge, as wide as the font draws them. */
    private static Rectangle ink(JLabel label) {
        int width = label.getFontMetrics(label.getFont()).stringWidth(label.getText());
        boolean right = label.getHorizontalAlignment() == SwingConstants.TRAILING;
        return new Rectangle(right ? label.getX() + label.getWidth() - label.getInsets().right - width : label.getX(),
            label.getY(), width, label.getHeight());
    }

    /**
     * [tag:ve_sentence_lines] What a card says while it learns, the longer words of the preview included, reads whole
     * in the column at every size of it.
     */
    @Test
    void theSentencesOfThePreviewShowWholeInTheColumn() throws Exception {
        VeTestFonts.inTheConsole(() -> {
            for (String family : new String[]{"DejaVu Sans", "Open Sans", "Segoe UI", Font.DIALOG}) {
                if (!VeTestFonts.installed(family)) {
                    continue;
                }
                for (int size = 12; size <= 18; size += 3) {
                    withFont(new Font(family, Font.PLAIN, size), () -> everyLearningSentenceFits(family + " "
                        + VeStatusStrip.Row.base().getSize2D()));
                }
            }
        });
    }

    private static void everyLearningSentenceFits(String font) {
        VeAutotuneLivePaneTest.Rig rig = rig();
        VeAutotunePane pane = rig.pane;
        rig.frames(frame(true, 2000, 50, 1.0, 1.0), 1);
        pane.preview.doClick();
        rig.frames(frame(true, 2000, 50, 1.0, 1.0), 4);
        VeStatusStrip.Row row = pane.statusStrip.rows.get(REAR);
        String onTarget = "on target, learning (preview, nothing is written)";
        Set<Float> steps = new HashSet<>();
        for (int width : new int[]{1500, 1600, 1904}) {
            for (int height : new int[]{643, 700, 765, 825, 850, 885, 955}) {
                size(pane, width, height);
                String where = font + ", " + width + " x " + height + ", " + pane.cockpit.grown();
                assertEquals(onTarget, row.sentence.getText(), where);
                if (!pane.cockpitWide()) {
                    continue;
                }
                steps.add(pane.cockpit.grown());
                VeAutotuneScreenTest.assertWhole(row, where);
                String shown = row.sentence.getText();
                for (String text : new String[]{"0.5 % lean, " + VeAutotunePane.learningLine(false, 0).text,
                    VeAutotunePane.learningLine(false, 1).text, VeAutotunePane.learningLine(true, 1).text}) {
                    row.sentence.setText(text);
                    VeAutotuneScreenTest.assertWhole(row, where);
                }
                row.sentence.setText(shown);
            }
        }
        assertTrue(steps.size() >= 4, font + ": " + steps);
    }

    private static void whole(VeAutotunePane pane, Component part, String what) {
        Rectangle all = SwingUtilities.convertRectangle(part.getParent(), part.getBounds(), pane);
        Rectangle shown = new Rectangle(0, 0, pane.getWidth(), pane.getHeight());
        for (Component at = part; at != pane; at = at.getParent()) {
            shown = shown.intersection(SwingUtilities.convertRectangle(at.getParent(), at.getBounds(), pane));
        }
        assertEquals(all, shown, what + " shows whole");
    }

    /** Dragged through all sizes and back, one layout settles it, and a size shows the same whichever way it came. */
    @Test
    void draggingTheWindowNeverSwapsTheSizeBackAndForth() throws Exception {
        VeTestFonts.inTheConsole(() -> {
            VeAutotunePane pane = bigPane();
            Map<Integer, String> growing = new HashMap<>();
            int steps = 180;
            int changes = 0;
            for (int i = 0; i <= 2 * steps; i++) {
                int at = i <= steps ? i : 2 * steps - i;
                int width = 1200 + 8 * at;
                int height = 640 + 4 * at;
                pane.setSize(scaled(width), scaled(height));
                VeTableViewTest.layout(pane);
                float first = pane.cockpit.grown();
                VeTableViewTest.layout(pane);
                VeTableViewTest.layout(pane);
                String settled = pane.cockpit.grown() + ", column " + pane.cockpit.getBounds() + ", table "
                    + pane.tableView.getBounds();
                assertEquals(first, pane.cockpit.grown(), 0, width + " x " + height + ": at once");
                VeTableViewTest.layout(pane);
                assertEquals(settled, pane.cockpit.grown() + ", column " + pane.cockpit.getBounds() + ", table "
                    + pane.tableView.getBounds(), width + " x " + height + ": and stays");
                String other = growing.put(at, settled);
                assertTrue(other == null || other.equals(settled), width + " x " + height + ": " + other + ", then "
                    + settled);
                changes += other == null && at > 0 && !growing.get(at - 1).startsWith(settled.substring(0, 3)) ? 1 : 0;
            }
            assertTrue(changes >= 4, "it grew on the way: " + changes);
        });
    }

    /**
     * [tag:ve_label_spare] At a display scale of 125 % to 200 % Java draws the words a little wider than they measure:
     * the target, the cylinder's name, RPM and load have that room in every arrangement and at every size.
     */
    @Test
    void theNumbersAndTheNameHaveRoomForWhatAScaledDisplayDraws() throws Exception {
        List<String> families = new ArrayList<>();
        for (String family : new String[]{"Open Sans", "Segoe UI", "DejaVu Sans", Font.DIALOG}) {
            if (VeTestFonts.installed(family)) {
                families.add(family);
            }
        }
        VeTestFonts.inTheConsole(() -> {
            for (String family : families) {
                for (int size = 12; size <= 24; size += 3) {
                    withFont(new Font(family, Font.PLAIN, size), () -> {
                        String font = family + " " + VeStatusStrip.Row.base().getSize2D();
                        everyLabelHasRoom(font);
                        everyNumberHasRoom(font);
                    });
                }
            }
        });
    }

    /** In the column at each of its sizes, in the strip, and over the table. */
    private static void everyLabelHasRoom(String font) {
        for (int step = 0; step <= VeCockpit.GROWN_MOST + 2; step++) {
            boolean column = step <= VeCockpit.GROWN_MOST;
            VeStatusStrip.Row row = new VeStatusStrip.Row("Front");
            row.setGrown(column ? 1 + step / 10f : 1);
            row.setHorizontal(!column);
            row.setInline(step > VeCockpit.GROWN_MOST + 1);
            row.setSize(scaled(column ? VeCockpit.WIDTH + step * VeCockpit.GROWN_WIDTH - 40 : 520), 200);
            row.show(new VeStatus.Line(VeStatus.Level.WORKING, "on target, learning"),
                new VeStatusStrip.Reading("AFR", "14.1", "14.0"));
            row.doLayout();
            for (JLabel label : new JLabel[]{row.target, row.targetCaption, row.name}) {
                String where = font + ", step " + step + ": " + label.getText();
                roomForDrawn(label, where);
                assertTrue(label.getX() + label.getWidth() <= row.getWidth(), where + ": in the card");
            }
        }
    }

    /** RPM and load, in the strip and in the column at each of its sizes. */
    private static void everyNumberHasRoom(String font) {
        VeAutotuneLivePaneTest.Rig rig = rig();
        VeAutotunePane pane = rig.pane;
        rig.frames(frame(true, 2000, 50, 1.0, 1.0), 1);
        Set<Object> seen = new HashSet<>();
        for (int width = 1200; width <= 1904; width += 20) {
            size(pane, width, 1300);
            if (!seen.add(pane.cockpitWide() ? (Object) pane.cockpit.grown() : "strip")) {
                continue;
            }
            pane.cockpit.showLive(12800, 188.8, "kPa", 1);
            for (VeCockpit.Tile tile : new VeCockpit.Tile[]{pane.cockpit.rpm, pane.cockpit.load}) {
                tile.doLayout();
                for (JLabel label : new JLabel[]{tile.caption, tile.value, tile.unit}) {
                    String where = font + ", " + pane.cockpit.grown() + ": " + label.getText();
                    roomForDrawn(label, where);
                    assertTrue(label.getX() + label.getWidth() <= tile.getWidth(), where + ": in the tile");
                }
            }
        }
        assertEquals(6, seen.size(), font + ": the strip and every step: " + seen);
    }

    private static void roomForDrawn(JLabel label, String where) {
        if (!label.isVisible() || label.getText().isEmpty()) {
            return;
        }
        FontMetrics metrics = label.getFontMetrics(label.getFont());
        int measured = metrics.stringWidth(label.getText());
        Insets insets = label.getInsets();
        // Drawn from where the measured text starts to the label's right edge.
        int room = label.getHorizontalAlignment() == SwingConstants.TRAILING ? measured + insets.right
            : label.getWidth() - insets.left;
        for (double display : new double[]{1.25, 1.5, 1.75, 2}) {
            double drawn = label.getFont().getStringBounds(label.getText(), new java.awt.font.FontRenderContext(
                java.awt.geom.AffineTransform.getScaleInstance(display, display), true, false)).getWidth();
            assertTrue(drawn <= room, where + " at " + display + ": " + drawn + " in " + room);
        }
    }
}
