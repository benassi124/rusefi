package com.rusefi.ui.widgets.tune;

import com.formdev.flatlaf.FlatClientProperties;
import com.opensr5.ini.IniFileModel;
import com.rusefi.core.preferences.storage.Node;
import com.rusefi.ini.reader.IniParsingException;
import org.junit.jupiter.api.Test;

import javax.swing.*;
import javax.swing.plaf.FontUIResource;
import javax.swing.table.JTableHeader;
import java.awt.*;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;

import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.frame;
import static org.junit.jupiter.api.Assertions.*;

/**
 * [tag:ve_running_heading] The RPM and the load heading of the cell the box names stand out in the tables: which cell,
 * when, how it reads in both themes and in any font, and that a refresh repaints nothing that did not change.
 */
class VeRunningHeadingTest {
    private static final boolean METRIC = true;
    private static final int REAR = 0;
    private static final int[] NONE = {-1, -1};

    private static VeTableView rear() {
        try {
            VeTableView view = VeTableViewTest.view(new VeTableViewTest.Fake(), new Node(), new VeTableViewTest.Clock());
            view.cylinders[REAR].doClick();
            return view;
        } catch (IniParsingException e) {
            throw new AssertionError(e);
        }
    }

    /** The tables laid out, their headings too: without a window the scroll pane leaves those without a size. */
    private static void layout(VeTableView view) {
        VeTableViewTest.layout(view);
        for (VeCellGrid grid : view.grids) {
            JTableHeader header = grid.table.getTableHeader();
            header.setSize(grid.table.getWidth(), header.getPreferredSize().height);
        }
    }

    private static VeCellAim at(VeCellGrid grid, int row, int col) {
        grid.clearSteadyPoint();
        grid.steadyPoint(1, VeAutotuneTestModel.RPM_BINS[col], VeAutotuneTestModel.LOAD_BINS_KPA[row]);
        VeCellAim aim = grid.steadyAim();
        assertEquals(row, aim.row());
        assertEquals(col, aim.column());
        return aim;
    }

    private static BufferedImage paint(JComponent component) {
        BufferedImage image = new BufferedImage(component.getWidth(), component.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            component.paint(g);
        } finally {
            g.dispose();
        }
        return image;
    }

    /** The number of pixels of this colour in this part of the picture. */
    private static int count(BufferedImage image, Rectangle part, Color colour) {
        int count = 0;
        for (int y = part.y; y < part.y + part.height; y++) {
            for (int x = part.x; x < part.x + part.width; x++) {
                count += (image.getRGB(x, y) & 0xFFFFFF) == (colour.getRGB() & 0xFFFFFF) ? 1 : 0;
            }
        }
        return count;
    }

    /** Whether the pictures differ outside this part. */
    private static boolean differsOutside(BufferedImage a, BufferedImage b, Rectangle part) {
        for (int y = 0; y < a.getHeight(); y++) {
            for (int x = 0; x < a.getWidth(); x++) {
                if (!part.contains(x, y) && a.getRGB(x, y) != b.getRGB(x, y)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static double luminance(Color c) {
        double[] linear = new double[3];
        int[] channels = {c.getRed(), c.getGreen(), c.getBlue()};
        for (int i = 0; i < 3; i++) {
            double v = channels[i] / 255.0;
            linear[i] = v <= 0.04045 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4);
        }
        return 0.2126 * linear[0] + 0.7152 * linear[1] + 0.0722 * linear[2];
    }

    @Test
    void theTwoHeadingsAreWhiteOnTheBlueOfStartInBothThemes() throws Exception {
        for (boolean dark : new boolean[]{false, true}) {
            VeCellGridLookTest.withTheme(dark, () -> {
                String theme = dark ? "dark" : "light";
                JButton start = new JButton("Start");
                start.putClientProperty(FlatClientProperties.STYLE_CLASS, "primary");
                Color blue = start.getBackground();
                assertEquals(blue, VeCellGrid.runningColour(), theme);
                double contrast = 1.05 / (luminance(blue) + 0.05);
                assertTrue(contrast > 4.4, theme + ": white reads on it, " + contrast);
                VeTableView view = rear();
                VeCellGrid grid = view.grids.get(REAR);
                view.setSize(1200, 700);
                layout(view);
                JTable table = grid.table;
                JTableHeader header = table.getTableHeader();
                BufferedImage plainTable = paint(table);
                BufferedImage plainHeader = paint(header);
                Rectangle everyHeading = new Rectangle(header.getSize());
                assertEquals(0, count(plainHeader, everyHeading, blue), theme + ": no point, no blue");
                for (VeTableCells.View shown : VeTableCells.View.values()) {
                    view.setView(shown);
                    BufferedImage before = paint(table);
                    grid.light(at(grid, 2, 3));
                    Rectangle rpm = header.getHeaderRect(4);
                    BufferedImage litHeader = paint(header);
                    assertTrue(count(litHeader, rpm, blue) > rpm.width * rpm.height / 2, theme + ": 4000 on blue");
                    assertTrue(count(litHeader, rpm, Color.WHITE) > 5, theme + ": in white");
                    assertFalse(differsOutside(plainHeader, litHeader, rpm), theme + ": no other heading changes");
                    Rectangle load = table.getCellRect(table.getRowCount() - 1 - 2, 0, true);
                    BufferedImage litTable = paint(table);
                    assertTrue(count(litTable, load, blue) > load.width * load.height / 2, theme + ": 70 on blue");
                    assertTrue(count(litTable, load, Color.WHITE) > 5, theme + ": in white");
                    assertFalse(differsOutside(before, litTable, load), theme + ": nothing else changes");
                    grid.light(VeCellAim.NONE);
                }
                view.setView(VeTableCells.View.VE);
                Rectangle nowhere = new Rectangle();
                assertFalse(differsOutside(plainHeader, paint(header), nowhere), theme + ": as before");
                assertFalse(differsOutside(plainTable, paint(table), nowhere), theme + ": as before");
            });
        }
    }

    /** Scrolled sideways, the load axis stays at the left edge: its heading is the one that shows, so it stands out. */
    @Test
    void theFixedLoadAxisShowsItToo() throws Exception {
        VeCellGridLookTest.withTheme(false, () -> {
            VeTableView view = rear();
            VeCellGrid grid = view.grids.get(REAR);
            view.setSize(grid.readable().width / 2 + 60, 700);
            layout(view);
            JTable table = grid.table;
            table.scrollRectToVisible(new Rectangle(table.getWidth() - 1, 0, 1, 1));
            Rectangle visible = table.getVisibleRect();
            assertTrue(visible.x > 0, "scrolled sideways");
            grid.light(at(grid, 1, 4));
            BufferedImage image = paint(table);
            Rectangle load = table.getCellRect(table.getRowCount() - 1 - 1, 0, true);
            load.x = visible.x;
            assertTrue(count(image, load, VeCellGrid.runningColour()) > load.width * load.height / 2, "50 on blue");
            assertTrue(count(image, load, Color.WHITE) > 5);
            Rectangle other = table.getCellRect(table.getRowCount() - 1 - 2, 0, true);
            other.x = visible.x;
            assertEquals(0, count(image, other, VeCellGrid.runningColour()));
        });
    }

    /** Every heading, bold, whole in the room it has without: at the readable size and grown, in narrow and wide fonts. */
    @Test
    void everyBoldHeadingFits() throws Exception {
        VeCellGridLookTest.withTheme(false, () -> {
            Font base = UIManager.getFont("Table.font");
            for (double width : new double[]{0.85, 1, 1.15, 1.3}) {
                for (float scale : new float[]{1, 1.5f}) {
                    FontUIResource font = new FontUIResource(base.deriveFont(base.getSize2D() * scale)
                        .deriveFont(AffineTransform.getScaleInstance(width, 1)));
                    Object table = UIManager.put("Table.font", font);
                    Object header = UIManager.put("TableHeader.font", font);
                    try {
                        VeTableView view = rear();
                        VeCellGrid grid = view.grids.get(REAR);
                        for (Dimension room : new Dimension[]{new Dimension(grid.readable().width + 4, 300),
                            new Dimension(1100, 500), new Dimension(1900, 1000)}) {
                            view.setSize(room);
                            layout(view);
                            String at = "x" + width + " at " + scale + " in " + room.width;
                            fits(grid, at);
                        }
                    } finally {
                        UIManager.put("Table.font", table);
                        UIManager.put("TableHeader.font", header);
                    }
                }
            }
        });
    }

    private static void fits(VeCellGrid grid, String at) {
        JTable table = grid.table;
        for (int col = 0; col < VeAutotuneTestModel.RPM_BINS.length; col++) {
            for (int row = 0; row < VeAutotuneTestModel.LOAD_BINS_KPA.length; row++) {
                grid.light(at(grid, row, col));
                Component rpm = table.getColumnModel().getColumn(col + 1).getHeaderRenderer()
                    .getTableCellRendererComponent(table, table.getColumnName(col + 1), false, false, -1, col + 1);
                whole((JLabel) rpm, table.getColumnModel().getColumn(col + 1).getWidth(), at);
                readable(rpm.getFont(), table.getTableHeader().getFont(), at);
                int shownRow = table.getRowCount() - 1 - row;
                Component load = table.prepareRenderer(table.getCellRenderer(shownRow, 0), shownRow, 0);
                whole((JLabel) load, table.getCellRect(shownRow, 0, false).width, at);
                Font bold = load.getFont();
                grid.light(VeCellAim.NONE);
                readable(bold, table.prepareRenderer(table.getCellRenderer(shownRow, 0), shownRow, 0).getFont(), at);
            }
        }
        grid.light(VeCellAim.NONE);
    }

    /** A bold heading may be smaller than the plain one to stay whole, and never much. */
    private static void readable(Font bold, Font plain, String at) {
        assertTrue(bold.getSize2D() >= 0.75f * plain.getSize2D(), at + ": " + bold.getSize2D() + " for "
            + plain.getSize2D());
    }

    private static void whole(JLabel label, int width, String at) {
        assertFalse(label.getText().trim().isEmpty());
        assertTrue(label.getFont().isBold(), at + ": " + label.getText() + " bold");
        assertTrue(label.getPreferredSize().width <= width, at + ": " + label.getText() + " whole, "
            + label.getPreferredSize().width + " in " + width);
    }

    /** Which parts of a component were asked to repaint. */
    private static final class Repaints extends RepaintManager {
        final List<String> asked = new ArrayList<>();

        @Override
        public void addDirtyRegion(JComponent c, int x, int y, int w, int h) {
            asked.add((c instanceof JTableHeader ? "rpm" : c instanceof JTable ? "table" : c.getClass().getSimpleName())
                + " " + x + "," + y + " " + w + "x" + h);
        }
    }

    private static String part(String what, Rectangle part) {
        return what + " " + part.x + "," + part.y + " " + part.width + "x" + part.height;
    }

    @Test
    void onlyTheHeadingsThatChangeAreRepaintedAndOnlyThen() throws Exception {
        VeTableViewTest.onEdt(() -> {
            VeTableView view = rear();
            VeCellGrid grid = view.grids.get(REAR);
            view.setSize(1200, 700);
            layout(view);
            JTable table = grid.table;
            JTableHeader header = table.getTableHeader();
            Repaints repaints = new Repaints();
            RepaintManager own = RepaintManager.currentManager(table);
            RepaintManager.setCurrentManager(repaints);
            try {
                grid.light(at(grid, 1, 1));
                assertEquals(java.util.Arrays.asList(part("table", table.getCellRect(2, 0, true)),
                    part("rpm", header.getHeaderRect(2))), repaints.asked);
                repaints.asked.clear();
                for (int i = 0; i < 100; i++) {
                    grid.light(at(grid, 1, 1));
                }
                assertEquals(java.util.Collections.emptyList(), repaints.asked, "the same cell");
                grid.light(at(grid, 1, 2));
                assertEquals(java.util.Arrays.asList(part("rpm", header.getHeaderRect(2)),
                    part("rpm", header.getHeaderRect(3))), repaints.asked, "another speed only");
                repaints.asked.clear();
                grid.light(at(grid, 3, 2));
                assertEquals(java.util.Arrays.asList(part("table", table.getCellRect(2, 0, true)),
                    part("table", table.getCellRect(0, 0, true))), repaints.asked, "another load only");
                repaints.asked.clear();
                grid.light(VeCellAim.NONE);
                assertEquals(2, repaints.asked.size(), repaints.asked.toString());
                grid.light(VeCellAim.NONE);
                assertEquals(2, repaints.asked.size(), "still no point");
            } finally {
                RepaintManager.setCurrentManager(own);
            }
        });
    }

    private static void assertLit(VeAutotuneLivePaneTest.Rig rig, int[] expected, String what) {
        for (VeCellGrid grid : rig.pane.tableView.grids) {
            assertArrayEquals(expected, grid.runningForUnitTest(), what + ", table " + grid.index);
        }
    }

    /** The headings follow the box: the same cell at the same moment, and none where the box names none. */
    @Test
    void theHeadingsAreThoseOfTheCellTheBoxNames() throws Exception, IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.ini();
        SwingUtilities.invokeAndWait(() -> {
            VeAutotuneLivePaneTest.Rig rig = new VeAutotuneLivePaneTest.Rig(ini, VeAutotuneTestModel.image(METRIC), null);
            assertLit(rig, NONE, "before any data");
            rig.frames(frame(METRIC, 2000, 50, 1.0, 1.0), 1);
            assertLit(rig, new int[]{1, 1}, "at 2000 rpm and 50 kPa");
            for (VeTableCells.View view : VeTableCells.View.values()) {
                rig.pane.tableView.setView(view);
                assertLit(rig, new int[]{1, 1}, view.label);
            }
            // A step: at every frame the headings are those of the box, which trails the ring.
            boolean trailed = false;
            for (int i = 0; i < 20; i++) {
                rig.frames(frame(METRIC, 4000, 90, 1.0, 1.0), VeAutotunePane.TEST_FRAME_SECONDS);
                VeCellGrid grid = rig.pane.tableView.grids.get(REAR);
                VeCellAim box = rig.pane.cockpit.target.targets().get(0).aim;
                assertLit(rig, new int[]{box.row(), box.column()}, "frame " + i);
                trailed |= grid.aim().row() != box.row() || grid.aim().column() != box.column();
            }
            assertTrue(trailed, "the calm crosshair takes a moment");
            assertLit(rig, new int[]{3, 3}, "and arrives");
            rig.stopped();
            assertLit(rig, NONE, "the engine stopped");
            rig.frames(frame(METRIC, 2000, 50, 1.0, 1.0), 1);
            assertLit(rig, new int[]{1, 1}, "it runs again");
            rig.pane.showFrames(java.util.Collections.emptyList());
            assertTrue(rig.pane.cockpit.target.targets().stream().noneMatch(t -> t.aim.hasPoint()));
            assertLit(rig, NONE, "no live data");
        });
    }
}
