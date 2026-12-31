package com.rusefi.ui.widgets.tune;

import com.opensr5.ini.IniFileMetaInfoImpl;
import com.opensr5.ini.IniFileModel;
import com.opensr5.ini.RawIniFile;
import com.rusefi.core.preferences.storage.Node;
import com.rusefi.ini.reader.IniFileReaderUtil;
import com.rusefi.ini.reader.IniParsingException;
import com.rusefi.ui.widgets.tune.VeCellNeed.Look;
import com.rusefi.ui.widgets.tune.VeTableCells.View;
import org.junit.jupiter.api.Test;

import javax.swing.*;
import javax.swing.plaf.FontUIResource;
import java.awt.*;
import java.awt.event.MouseEvent;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.frame;
import static org.junit.jupiter.api.Assertions.*;

/**
 * [tag:ve_joint_table] Both in the To do view: one table for both cylinders where two do not fit. When it shows, what
 * its cells say and look like, and that nothing takes it for one of the tune's tables.
 */
class VeJointTableTest {
    private static final boolean METRIC = true;
    private static final int REAR = 0;
    private static final int FRONT = 1;
    private static final int BOTH = 2;
    private static final int GAP = 12;
    private static final double NONE = Double.NaN;

    /** Cells {row, col} of {@link #mixed}, named by what the joint table says there. */
    private static final int[] NO_DATA = {0, 1};
    private static final int[] DONE = {2, 2};
    private static final int[] R_LEAN = {1, 1};
    private static final int[] F_RICH = {0, 4};
    private static final int[] BOTH_REAR_FURTHER = {3, 0};
    private static final int[] BOTH_RIDE = {1, 3};
    private static final int[] R_NO_DATA = {3, 2};
    private static final int[] HATCHED = {3, 4};

    private static VeTableViewTest.Fake fake() {
        try {
            return new VeTableViewTest.Fake();
        } catch (IniParsingException e) {
            throw new AssertionError(e);
        }
    }

    /** Readings in the middle of a cell for each cylinder with a lambda. */
    private static void feed(VeTableViewTest.Fake fake, int[] cell, double rear, double front, int frames) {
        Map<String, Double> frame = frame(METRIC, VeAutotuneTestModel.RPM_BINS[cell[1]],
            VeAutotuneTestModel.LOAD_BINS_KPA[cell[0]], Double.isNaN(rear) ? 1 : rear, Double.isNaN(front) ? 1 : front);
        for (int i = 0; i < frames; i++) {
            for (int t = 0; t < 2; t++) {
                VeAutotune tune = fake.tunes.get(t);
                if (!Double.isNaN(t == REAR ? rear : front)) {
                    assertTrue(tune.sample(frame, true), () -> "rejected: " + tune.reason);
                }
            }
        }
    }

    /** One cell of every kind. */
    private static VeTableViewTest.Fake mixed() {
        VeTableViewTest.Fake fake = fake();
        int full = VeAutotuneTestModel.FULL_FRAMES;
        feed(fake, DONE, 1, 1, full);
        feed(fake, R_LEAN, 1.1, 1, full);
        feed(fake, F_RICH, 1, 0.93, full);
        feed(fake, BOTH_REAR_FURTHER, 0.9, 1.06, full);
        // Enough to be listed, too few for a number.
        feed(fake, BOTH_RIDE, 1.04, 1.04, 3);
        feed(fake, R_NO_DATA, NONE, 1, full);
        feed(fake, HATCHED, 1, 1, full);
        fake.tunes.get(FRONT).setLocked(HATCHED[0], HATCHED[1], true);
        return fake;
    }

    private static VeTableView view(VeTableViewTest.Fake fake) {
        return VeTableViewTest.view(fake, new Node(), new VeTableViewTest.Clock());
    }

    /** An area with room for one table at its smallest, not for two. */
    private static void small(VeTableView view) {
        Dimension one = view.grids.get(0).readable();
        area(view, one.width, one.height);
    }

    /** Lays the view out so that its tables have exactly this room, below the choices and the legend. */
    private static void area(VeTableView view, int width, int height) {
        view.setSize(width, height);
        view.setSize(width, height + view.choicesHeight() + ((BorderLayout) view.getLayout()).getVgap());
        VeTableViewTest.layout(view);
        assertEquals(new Dimension(width, height), view.area.getSize());
    }

    /** The joint table of this tune in the To do view. */
    private static VeTableView joint(VeTableViewTest.Fake fake) {
        VeTableView view = view(fake);
        small(view);
        view.views.get(View.TODO).doClick();
        small(view);
        view.refresh();
        assertTrue(view.showsJoint(), "the joint table shows");
        return view;
    }

    private static String shows(VeTableView view) {
        assertEquals(1, Arrays.stream(view.cylinders).filter(AbstractButton::isSelected).count());
        String tables = "";
        for (VeCellGrid grid : view.grids) {
            tables += grid.isVisible() ? grid.name + " " : "";
        }
        boolean one = view.joint != null && view.joint.isVisible();
        assertEquals(one, view.showsJoint());
        return tables + (one ? "joint " : "") + "at " + view.shown() + ", "
            + (view.cylinders[BOTH].isSelected() ? "Both" : "one") + (view.cylinders[BOTH].isEnabled() ? "" : ", Both off");
    }

    @Test
    void inToDoBothIsAlwaysOnAndTheOtherViewsKeepTheirRule() throws Exception {
        VeTableViewTest.onEdt(() -> {
            Node settings = new Node();
            VeTableView view = VeTableViewTest.view(fake(), settings, new VeTableViewTest.Clock());
            view.cylinders[BOTH].doClick();
            small(view);
            assertEquals("Rear at 0, one, Both off", shows(view));
            for (int i = 0; i < 2; i++) {
                view.views.get(View.TODO).doClick();
                // At once, before the next layout: what follows the click asks for the tables shown.
                assertEquals("joint at -1, Both", shows(view));
                VeTableViewTest.layout(view);
                assertEquals("joint at -1, Both", shows(view));
                assertEquals(new Rectangle(view.area.getSize()), view.joint.getBounds(), "in the room of one table");
                assertEquals(VeTableView.BOTH, settings.getProperty(VeTableView.CYLINDERS_KEY));
                for (View other : View.values()) {
                    if (other != View.TODO) {
                        view.views.get(other).doClick();
                        assertEquals("Rear at 0, one, Both off", shows(view), other.label);
                        assertTrue(VeHoverTextTest.read(view.cylinders[BOTH].getToolTipText())
                            .startsWith("Both tables do not fit"));
                        assertEquals(VeTableView.BOTH, settings.getProperty(VeTableView.CYLINDERS_KEY));
                    }
                }
            }
            // The choice of the tuner, also after a restart.
            view.views.get(View.TODO).doClick();
            VeTableView again = VeTableViewTest.view(fake(), settings, new VeTableViewTest.Clock());
            small(again);
            assertEquals("joint at -1, Both", shows(again));
            // One cylinder stays a choice.
            again.cylinders[FRONT].doClick();
            small(again);
            assertEquals("Front at 1, one", shows(again));
            again.cylinders[BOTH].doClick();
            small(again);
            assertEquals("joint at -1, Both", shows(again));
        });
    }

    @Test
    void twoTablesThatFitShowAsInTheOtherViews() throws Exception {
        VeTableViewTest.onEdt(() -> {
            VeTableView view = joint(fake());
            Dimension one = view.grids.get(0).readable();
            area(view, 2 * one.width + GAP, one.height);
            assertEquals("Rear Front at -1, Both", shows(view));
            assertTrue(view.sideBySide());
            area(view, one.width, 2 * one.height + GAP);
            assertEquals("Rear Front at -1, Both", shows(view));
            assertFalse(view.sideBySide());
            area(view, one.width, 2 * one.height + GAP - 1);
            assertEquals("joint at -1, Both", shows(view));
            assertFalse(view.sideBySide());
            // Smaller than one table: it scrolls, as one table does.
            area(view, one.width / 2, one.height / 2);
            assertEquals("joint at -1, Both", shows(view));
        });
    }

    /** Drag the window over every size: which tables show follows from the size alone, and the bar above never moves. */
    @Test
    void theSizeAloneSaysWhichTablesShow() throws Exception {
        VeTableViewTest.onEdt(() -> {
            VeTableView view = joint(mixed());
            Dimension one = view.grids.get(0).readable();
            int both = 0;
            int joint = 0;
            int bar = view.choicesHeight();
            for (int height : new int[]{one.height, one.height + 60, 2 * one.height + GAP + bar + 10}) {
                java.util.Map<Integer, String> growing = new java.util.HashMap<>();
                for (int pass = 0; pass < 2; pass++) {
                    int from = one.width - 30;
                    int to = 2 * one.width + GAP + 40;
                    for (int i = from; i <= to; i++) {
                        int width = pass == 0 ? i : to + from - i;
                        view.setSize(width, height);
                        VeTableViewTest.layout(view);
                        view.refresh();
                        String first = shows(view) + " " + view.area.getBounds();
                        VeTableViewTest.layout(view);
                        view.refresh();
                        assertEquals(first, shows(view) + " " + view.area.getBounds(), "settled at " + width);
                        String before = growing.put(width, first);
                        assertTrue(before == null || before.equals(first), width + ": " + before + ", then " + first);
                        both += view.showsJoint() ? 0 : 1;
                        joint += view.showsJoint() ? 1 : 0;
                    }
                }
            }
            assertTrue(both > 50 && joint > 50, both + " and " + joint);
        });
    }

    /** The choices and the legend take the same room with the joint table as with two, so neither moves the other. */
    @Test
    void theBarIsTheSameWithTheJointTable() throws Exception {
        VeTableViewTest.onEdt(() -> {
            VeTableView view = joint(fake());
            int choices = view.choicesWidth();
            int legend = view.widestLegendForUnitTest();
            int height = view.choicesHeight();
            assertEquals(VeTableView.JOINT_CAPTION, view.caption.getText());
            Dimension one = view.grids.get(0).readable();
            area(view, one.width, 2 * one.height + GAP);
            view.refresh();
            assertFalse(view.showsJoint());
            assertEquals("AFR error, % (+ = lean)", view.caption.getText());
            assertEquals(choices, view.choicesWidth());
            assertEquals(legend, view.widestLegendForUnitTest());
            assertEquals(height, view.choicesHeight());
            // As a tune without a joint table has it: the arrangements of the other screens stay.
            VeTableViewTest.Fake other = fake();
            other.tunes.get(FRONT).ve.y[3] = 95.0;
            VeTableView today = view(other);
            today.setView(View.TODO);
            assertNull(today.joint);
            assertEquals(today.choicesWidth(), choices);
            assertEquals(today.widestLegendForUnitTest(), legend);
        });
    }

    private static void assertNoJoint(VeTableViewTest.Fake fake, String what) {
        VeTableView view = view(fake);
        view.setView(View.TODO);
        small(view);
        assertNull(view.joint, what);
        assertFalse(view.showsJoint(), what);
        assertEquals("Rear at 0, one, Both off", shows(view), what);
    }

    @Test
    void tablesOfOtherCellsHaveNoJointTable() throws Exception {
        VeTableViewTest.onEdt(() -> {
            VeTableViewTest.Fake loads = fake();
            loads.tunes.get(FRONT).ve.y[3] = 95.0;
            assertNoJoint(loads, "another load");
            VeTableViewTest.Fake speeds = fake();
            speeds.tunes.get(FRONT).ve.x[0] = 900.0;
            assertNoJoint(speeds, "another speed");
            assertNoJoint(new VeTableViewTest.Fake(VeAutotuneTestModel.frontLoadIni("TPSValue")), "another load channel");
            // The rear table of these ECUs shows the front one's channel in the unit chosen: the same load.
            assertEquals("veTableYAxisDisplay", fake().tunes.get(REAR).ve.yChannel);
            assertEquals("veTableYAxis", fake().tunes.get(FRONT).ve.yChannel);
            assertNotNull(view(fake()).joint);
            assertNotNull(view(new VeTableViewTest.Fake(VeAutotuneTestModel.frontLoadIni("veTableYAxisDisplay"))).joint);

            VeTableViewTest.Fake one = fake();
            one.tunes.remove(FRONT);
            VeTableView view = view(one);
            view.setView(View.TODO);
            small(view);
            assertNull(view.joint);
            assertEquals(REAR, view.shown());
            view.setSource(null);
            assertNull(view.joint);
        });
    }

    @Test
    void theLoadChannelBehindTheShownOneOfAnIni() throws Exception, IniParsingException {
        try (InputStream input = VeJointTableTest.class.getResourceAsStream("/26october.ini")) {
            RawIniFile raw = IniFileReaderUtil.read(input, "26october.ini");
            IniFileModel ini = IniFileReaderUtil.readIniFile(raw, "26october.ini", new IniFileMetaInfoImpl(raw));
            assertEquals("veTableYAxis", VeMapChannels.shownChannel(ini, "veTableYAxisDisplay"));
            assertEquals("veTableYAxis", VeMapChannels.shownChannel(ini, "veTableYAxis"));
            assertEquals("afrTableYAxis", VeMapChannels.shownChannel(ini, "afrTableYAxisDisplay"));
            assertEquals("noSuchChannel", VeMapChannels.shownChannel(ini, "noSuchChannel"));
        }
        IniFileModel ini = VeAutotuneTestModel.ini();
        assertEquals("veAnalyzeAfrLambda1", VeMapChannels.shownChannel(ini, "veAnalyzeAfrLambda1"), "one of two channels");
    }

    private static String cell(VeTableView view, int[] cell) {
        return view.joint.cellText(cell[0], cell[1]);
    }

    private static Color colour(VeTableView view, int[] cell) {
        return view.joint.cellColour(cell[0], cell[1]);
    }

    private static String name(VeTableView view, int[] cell) {
        return VeCellGridLookTest.name(view.joint, cell[0], cell[1]);
    }

    /** Letters, colours and words of one cell of every kind, against the looks of the two tables. */
    @Test
    void eachCellSaysWhichCylinderNeedsWork() throws Exception {
        for (boolean dark : new boolean[]{false, true}) {
            VeCellGridLookTest.withTheme(dark, () -> {
                VeTableView view = joint(mixed());
                VeTableCells.Table rear = view.cells().tables[REAR];
                VeTableCells.Table front = view.cells().tables[FRONT];
                Color plain = CalibrationColorPalette.middle();

                assertEquals(Look.DONE, rear.need[2][2].look);
                assertEquals(Look.DONE, front.need[2][2].look);
                assertEquals("", cell(view, DONE));
                assertEquals(VeCellGrid.toDoColour(Look.DONE, 0), colour(view, DONE));
                assertEquals("Both done", name(view, DONE));

                assertEquals(Look.STILL_OFF, rear.need[1][1].look);
                assertEquals("R", cell(view, R_LEAN));
                assertEquals(VeCellGrid.toDoColour(Look.STILL_OFF, rear.error[1][1]), colour(view, R_LEAN));
                assertEquals("Rear needs work, still off", name(view, R_LEAN));

                assertEquals(Look.STILL_OFF, front.need[0][4].look);
                assertEquals("F", cell(view, F_RICH));
                assertEquals(VeCellGrid.toDoColour(Look.STILL_OFF, front.error[0][4]), colour(view, F_RICH));
                assertNotEquals(colour(view, R_LEAN), colour(view, F_RICH));
                assertEquals("Front needs work, still off", name(view, F_RICH));

                assertTrue(rear.error[3][0] < 0 && front.error[3][0] > 0);
                assertTrue(-rear.error[3][0] > front.error[3][0]);
                assertEquals("R F", cell(view, BOTH_REAR_FURTHER));
                assertEquals(VeCellGrid.toDoColour(Look.STILL_OFF, rear.error[3][0]), colour(view, BOTH_REAR_FURTHER));
                assertEquals("Rear and Front need work, still off", name(view, BOTH_REAR_FURTHER));

                assertEquals(Look.RIDE_MORE, rear.need[1][3].look);
                assertEquals("R F", cell(view, BOTH_RIDE));
                assertEquals(VeCellGrid.dataFill(), colour(view, BOTH_RIDE));
                assertEquals("Rear and Front need work, ride more", name(view, BOTH_RIDE));

                assertEquals(Look.NO_DATA, rear.need[3][2].look);
                assertEquals(Look.DONE, front.need[3][2].look);
                assertEquals("R", cell(view, R_NO_DATA));
                assertEquals(VeCellGrid.dataFill(), colour(view, R_NO_DATA));

                assertEquals("", cell(view, NO_DATA));
                assertEquals(plain, colour(view, NO_DATA));
                assertEquals("No data yet", name(view, NO_DATA));

                assertEquals(Look.CANNOT, front.need[3][4].look);
                assertEquals("", cell(view, HATCHED));
                assertEquals(plain, colour(view, HATCHED));
                assertEquals("Cannot be tuned now", name(view, HATCHED));
            });
        }
    }

    /**
     * No number stands beside the letters, so a small error has the colour of 3 %, by which it does not look like a cell
     * to ride more; a cylinder's own table keeps the colour of its number.
     */
    @Test
    void aSmallErrorHasAColourOfItsOwnInTheJointTable() throws Exception {
        int[] lean = {3, 1};
        int[] rich = {1, 2};
        int[] more = {2, 3};
        for (boolean dark : new boolean[]{false, true}) {
            VeCellGridLookTest.withTheme(dark, () -> {
                VeTableViewTest.Fake fake = fake();
                feed(fake, lean, 1.006, 1, VeAutotuneTestModel.FULL_FRAMES);
                feed(fake, rich, 1, 0.992, VeAutotuneTestModel.FULL_FRAMES);
                feed(fake, more, 1.1, 1, VeAutotuneTestModel.FULL_FRAMES);
                VeTableView view = joint(fake);
                double[] errors = {view.cells().tables[REAR].error[3][1], view.cells().tables[FRONT].error[1][2],
                    view.cells().tables[REAR].error[2][3]};
                assertEquals(0.6, errors[0], 0.1);
                assertEquals(-0.8, errors[1], 0.1);
                assertEquals("R", cell(view, lean));
                assertEquals("F", cell(view, rich));
                assertEquals(VeCellGrid.toDoColour(Look.STILL_OFF, 3), colour(view, lean));
                assertEquals(VeCellGrid.toDoColour(Look.STILL_OFF, -3), colour(view, rich));
                assertEquals(VeCellGrid.toDoColour(Look.STILL_OFF, errors[2]), colour(view, more), "a larger one its own");
                assertNotEquals(colour(view, lean), colour(view, more));

                view.cylinders[REAR].doClick();
                small(view);
                view.refresh();
                assertEquals(VeCellGrid.toDoColour(Look.STILL_OFF, errors[0]), view.grids.get(REAR).cellColour(3, 1));
                view.cylinders[FRONT].doClick();
                small(view);
                view.refresh();
                assertEquals(VeCellGrid.toDoColour(Look.STILL_OFF, errors[1]), view.grids.get(FRONT).cellColour(1, 2));
                assertNotEquals(VeCellGrid.toDoColour(Look.STILL_OFF, errors[0]),
                    VeCellGrid.toDoColour(Look.STILL_OFF, 3));
            });
        }
    }

    private static BufferedImage paint(VeCellGrid grid, int[] cell, Dimension size) {
        return VeCellGridLookTest.paintCell(grid, cell[0], cell[1], size);
    }

    /** Done and hatched cells are those of one cylinder's table; letters stand alone in the middle of a plain cell. */
    @Test
    void aCellIsPaintedAsTheLegendShowsItWithoutAnyOtherMark() throws Exception {
        for (boolean dark : new boolean[]{false, true}) {
            VeCellGridLookTest.withTheme(dark, () -> {
                VeTableViewTest.Fake fake = mixed();
                VeTableView view = joint(fake);
                VeCellGrid rear = view.grids.get(REAR);
                Dimension size = new Dimension(2 * rear.minColumn, 2 * rear.minRow);
                assertTrue(VeCellGridLookTest.same(paint(rear, DONE, size), paint(view.joint, DONE, size)),
                    "the done look of a table");
                VeTableViewTest.Fake locked = fake();
                locked.tunes.get(REAR).setLocked(HATCHED[0], HATCHED[1], true);
                VeTableView today = view(locked);
                today.setView(View.TODO);
                BufferedImage hatched = paint(today.grids.get(REAR), HATCHED, size);
                BufferedImage joint = paint(view.joint, HATCHED, size);
                int half = size.width / 2;
                assertTrue(VeCellGridLookTest.same(hatched.getSubimage(half, 0, half, size.height),
                    joint.getSubimage(half, 0, half, size.height)), "the hatch of a table");
                assertFalse(VeCellGridLookTest.same(hatched, joint), "without its padlock");
                assertEquals(0, VeCellGridLookTest.others(paint(view.joint, NO_DATA, size),
                    CalibrationColorPalette.middle()), "blank");

                // A write, a change since Start, a touched mark, a limit and a fill circle leave no trace on the letters.
                for (int[] cell : new int[][]{R_LEAN, F_RICH, BOTH_REAR_FURTHER, BOTH_RIDE, R_NO_DATA, DONE, NO_DATA}) {
                    BufferedImage before = paint(view.joint, cell, size);
                    for (VeTableCells.Table table : view.cells().tables) {
                        table.sinceStart = true;
                        table.change[cell[0]][cell[1]] = 5;
                        table.writtenAt[cell[0]][cell[1]] = 1000;
                        if (cell != DONE) {
                            table.marks[cell[0]][cell[1]] = 1 << VeTableCells.Mark.LIMITED.ordinal()
                                | 1 << VeTableCells.Mark.TOUCHED.ordinal();
                            table.builds[cell[0]][cell[1]] = true;
                            table.fill[cell[0]][cell[1]] = 0.5;
                        }
                    }
                    assertTrue(VeCellGridLookTest.same(before, paint(view.joint, cell, size)), Arrays.toString(cell));
                    int shownRow = 3 - cell[0];
                    assertTrue(view.joint.markBoxForUnitTest(shownRow, cell[1] + 1).isEmpty());
                    if (!cell(view, cell).isEmpty()) {
                        assertCentred(before, colour(view, cell), Arrays.toString(cell));
                    }
                }
            });
        }
    }

    /** Ink only around the middle: as much room left as right and above as below, and none of it at the edges. */
    private static void assertCentred(BufferedImage cell, Color background, String what) {
        int left = cell.getWidth();
        int right = -1;
        int top = cell.getHeight();
        int bottom = -1;
        for (int y = 0; y < cell.getHeight(); y++) {
            for (int x = 0; x < cell.getWidth(); x++) {
                if (cell.getRGB(x, y) != background.getRGB()) {
                    left = Math.min(left, x);
                    right = Math.max(right, x);
                    top = Math.min(top, y);
                    bottom = Math.max(bottom, y);
                }
            }
        }
        assertTrue(right > left && bottom - top > 5, what + ": letters");
        assertEquals(left, cell.getWidth() - 1 - right, 3, what + ": in the middle");
        assertEquals(top, cell.getHeight() - 1 - bottom, 5, what + ": in the middle of its height");
    }

    private static final double[] ERRORS = {-30, -12, -10, -5, -3, -2, -0.5, 0.5, 2, 3, 5, 10, 12, 45};

    /** Bold, whole and as large as a number is, at the smallest cell and grown, in narrow and wide fonts. */
    @Test
    void theLettersReadAtTheSmallestCellInAnyFont() throws Exception {
        for (boolean dark : new boolean[]{false, true}) {
            VeCellGridLookTest.withTheme(dark, () -> {
                for (double error : ERRORS) {
                    Color cell = VeCellGrid.toDoColour(Look.STILL_OFF, error);
                    assertTrue(VeTableViewTest.contrast(cell, CalibrationColorPalette.foreground(cell)) >= 4.5,
                        "at " + error);
                }
                assertTrue(VeTableViewTest.contrast(VeCellGrid.dataFill(),
                    CalibrationColorPalette.foreground(VeCellGrid.dataFill())) >= 4.5);
                Font base = UIManager.getFont("Table.font");
                for (double width : new double[]{0.85, 1, 1.15, 1.3}) {
                    for (float scale : new float[]{1, 1.5f}) {
                        FontUIResource font = new FontUIResource(base.deriveFont(base.getSize2D() * scale)
                            .deriveFont(AffineTransform.getScaleInstance(width, 1)));
                        Object table = UIManager.put("Table.font", font);
                        try {
                            VeTableView view = joint(mixed());
                            Dimension one = view.grids.get(0).readable();
                            for (Dimension room : new Dimension[]{one, new Dimension(one.width + 200, one.height + 60),
                                new Dimension(one.width * 3 / 2, 2 * one.height)}) {
                                area(view, room.width, room.height);
                                assertTrue(view.showsJoint());
                                assertLettersFit(view, "x" + width + " at " + scale + " in " + room);
                            }
                        } finally {
                            UIManager.put("Table.font", table);
                        }
                    }
                }
            });
        }
    }

    private static void assertLettersFit(VeTableView view, String at) {
        VeCellGrid grid = view.joint;
        VeCellGrid rear = view.grids.get(REAR);
        for (int[] cell : new int[][]{R_LEAN, F_RICH, BOTH_REAR_FURTHER, BOTH_RIDE}) {
            int shownRow = 3 - cell[0];
            JLabel label = (JLabel) grid.table.prepareRenderer(grid.table.getCellRenderer(shownRow, cell[1] + 1),
                shownRow, cell[1] + 1);
            Rectangle room = grid.table.getCellRect(shownRow, cell[1] + 1, false);
            assertTrue(label.getFont().isBold(), at);
            assertEquals(SwingConstants.CENTER, label.getHorizontalAlignment());
            int edge = VeCellMarks.edge(grid.unit());
            FontMetrics metrics = label.getFontMetrics(label.getFont());
            assertTrue(metrics.stringWidth(label.getText()) <= room.width - 2 * edge, at + ": " + label.getText());
            assertTrue(metrics.getAscent() <= room.height, at);
            assertTrue(label.getFont().getSize2D() >= grid.table.getFont().getSize2D(), at + ": no smaller than a number");
            assertTrue(VeTableViewTest.contrast(label.getForeground(), label.getBackground()) >= 4.5, at);
            // The axis keeps its place at the right.
            JLabel load = (JLabel) grid.table.prepareRenderer(grid.table.getCellRenderer(shownRow, 0), shownRow, 0);
            assertEquals(SwingConstants.RIGHT, load.getHorizontalAlignment());
        }
        assertEquals(rear.minColumn, grid.minColumn);
        assertEquals(rear.minRow, grid.minRow);
    }

    /** Cut or partly under the load axis, a cell shows no letters, as a table shows no number there. */
    @Test
    void aCutColumnShowsNoLetters() throws Exception {
        VeTableViewTest.onEdt(() -> {
            VeTableView view = joint(mixed());
            Dimension one = view.grids.get(0).readable();
            area(view, one.width - view.joint.minColumn / 2, one.height + 40);
            JTable table = view.joint.table;
            assertFalse(view.joint.shownWhole(5));
            assertEquals("", ((JLabel) table.prepareRenderer(table.getCellRenderer(3, 5), 3, 5)).getText());
            assertEquals("R", ((JLabel) table.prepareRenderer(table.getCellRenderer(2, 2), 2, 2)).getText());
        });
    }

    /** One cell once, whatever it says of the two cylinders. */
    @Test
    void theLegendCountsEveryCellOnceAndExplainsTheLetters() throws Exception {
        VeTableViewTest.onEdt(() -> {
            VeTableView view = joint(mixed());
            assertEquals("Cannot be tuned now 1", view.needLegend.get(Look.CANNOT).getText());
            assertTrue(view.lettersLegend.isVisible());
            assertEquals("needs work", view.lettersLegend.getText());
            assertEquals("R or F needs work", view.lettersLegend.getAccessibleContext().getAccessibleName());
            assertEquals("A letter names the cylinder that still needs work: R for Rear, F for Front. Green: both are "
                + "done.", view.lettersLegend.getToolTipText());
            for (JLabel mark : view.legend.values()) {
                assertFalse(mark.isVisible(), "no mark of a table: " + mark.getText());
            }
            assertFalse(view.changedLegend.isVisible());
            assertFalse(view.changeKey.isVisible());
            // Two tables, or one: no letters to explain.
            area(view, 3000, 1000);
            assertFalse(view.showsJoint());
            view.refresh();
            assertFalse(view.lettersLegend.isVisible());
            assertEquals("Cannot be tuned now 1", view.needLegend.get(Look.CANNOT).getText());
            small(view);
            assertTrue(view.lettersLegend.isVisible());
            view.views.get(View.VE).doClick();
            assertFalse(view.lettersLegend.isVisible());
            view.setSource(null);
            assertFalse(view.lettersLegend.isVisible());
        });
    }

    /** The legend's row of a laptop's pane holds the five looks and the letters, each whole. */
    @Test
    void theLettersStayInTheLegendRow() throws Exception {
        VeCellGridLookTest.withTheme(false, () -> {
            VeTableView view = joint(mixed());
            // The small test tables fit side by side in this width: the height keeps them from it.
            area(view, 939, view.grids.get(0).readable().height - 10);
            JLabel cannot = view.needLegend.get(Look.CANNOT);
            cannot.setText("Cannot be tuned now 384");
            VeTableViewTest.layout(view);
            assertTrue(view.showsJoint());
            List<JLabel> labels = new ArrayList<>(view.needLegend.values());
            labels.add(view.lettersLegend);
            int right = 0;
            for (JLabel label : labels) {
                assertTrue(label.isVisible());
                assertEquals(label.getPreferredSize(), label.getSize(), label.getText());
                assertTrue(label.getX() >= right && label.getX() + label.getWidth() <= view.legendPanel.getWidth(),
                    label.getText() + " " + label.getBounds());
                assertTrue(label.getY() + label.getHeight() <= view.legendPanel.getHeight(), label.getText());
                right = label.getX() + label.getWidth();
            }
        });
    }

    private static String tip(Action action) {
        return String.valueOf(action.getValue(Action.SHORT_DESCRIPTION));
    }

    /** Lock, Unlock, L and Clear marks act on one table: off on the joint one, whatever is selected where. */
    @Test
    void nothingIsLockedOrClearedOnTheJointTable() throws Exception {
        VeTableViewTest.onEdt(() -> {
            VeTableViewTest.Fake fake = mixed();
            VeTableView view = view(fake);
            small(view);
            // Selected in the rear table before.
            view.grids.get(REAR).table.changeSelection(2, 2, false, false);
            assertTrue(view.lock.isEnabled());
            String clear = tip(view.clearMarks);
            view.views.get(View.TODO).doClick();
            small(view);
            for (int i = 0; i < 2; i++) {
                assertTrue(view.showsJoint());
                for (Action action : new Action[]{view.lock, view.unlock}) {
                    assertFalse(action.isEnabled());
                    assertEquals("Choose Rear or Front to lock cells", tip(action));
                }
                for (Action action : new Action[]{view.clearMarks, view.clearAllMarks}) {
                    assertFalse(action.isEnabled());
                    assertEquals("Choose Rear or Front to clear marks", tip(action));
                }
                assertFalse(view.lockButton.isEnabled());
                assertEquals("Choose Rear or Front to lock cells", view.lockButton.getToolTipText());
                assertEquals("Choose Rear or Front to lock cells",
                    view.lockButton.getAccessibleContext().getAccessibleDescription(), "a screen reader");
                boolean[] asked = new boolean[1];
                view.clearConfirm = (parent, text) -> asked[0] = true;
                view.marksCleared = cells -> asked[0] = true;
                // Also where something runs them all the same: the key L runs an action that is off. Each alone, on the
                // state it would change in the cell selected in the rear table.
                fake.tunes.get(REAR).setLocked(1, 1, true);
                view.joint.table.getActionMap().get("veLock").actionPerformed(null);
                assertTrue(fake.tunes.get(REAR).isLocked(1, 1), "L unlocks no hidden cell");
                view.unlock.actionPerformed(null);
                assertTrue(fake.tunes.get(REAR).isLocked(1, 1), "nor does Unlock");
                fake.tunes.get(REAR).setLocked(1, 1, false);
                view.joint.table.getActionMap().get("veLock").actionPerformed(null);
                assertFalse(fake.tunes.get(REAR).isLocked(1, 1), "L locks no hidden cell");
                view.lock.actionPerformed(null);
                assertFalse(fake.tunes.get(REAR).isLocked(1, 1), "nor does Lock");
                view.clearMarks.actionPerformed(null);
                view.clearAllMarks.actionPerformed(null);
                assertFalse(asked[0]);
                assertFalse(fake.tunes.get(FRONT).isLocked(1, 1));
                assertTrue(fake.tunes.get(FRONT).isLocked(HATCHED[0], HATCHED[1]));
                // The second time with a selection in the joint table, and after a write.
                view.joint.table.changeSelection(2, 2, false, false);
                fake.stamp++;
                view.refresh();
            }
            view.cylinders[REAR].doClick();
            small(view);
            assertTrue(view.lock.isEnabled(), "the rear table's own selection again");
            assertEquals("null", tip(view.lock));
            assertEquals(VeLiveWindow.html(VeTableView.lockTip()), view.lockButton.getToolTipText());
            assertEquals(VeTableView.lockTip(), view.lockButton.getAccessibleContext().getAccessibleDescription());
            assertTrue(view.clearMarks.isEnabled() && view.clearAllMarks.isEnabled());
            assertEquals(clear, tip(view.clearMarks));
            view.lockButton.doClick();
            assertTrue(fake.tunes.get(REAR).isLocked(1, 1));
        });
    }

    /** Both cylinders' states, one under the other; the same for a screen reader. */
    @Test
    void theHoverTextSaysBothStates() throws Exception {
        VeTableViewTest.onEdt(() -> {
            VeTableView view = joint(mixed());
            VeCellGrid grid = view.joint;
            for (int[] cell : new int[][]{R_LEAN, BOTH_RIDE, NO_DATA, HATCHED}) {
                String rear = view.grids.get(REAR).describe(3 - cell[0], cell[1] + 1, "\n");
                String front = view.grids.get(FRONT).describe(3 - cell[0], cell[1] + 1, "\n");
                assertEquals("Rear - " + rear + "\nFront - " + front, grid.describe(3 - cell[0], cell[1] + 1, "\n"));
            }
            Rectangle at = grid.table.getCellRect(2, 2, true);
            String tip = grid.table.getToolTipText(new MouseEvent(grid.table, MouseEvent.MOUSE_MOVED, 0, 0,
                at.x + 5, at.y + 5, 0, false));
            assertTrue(tip.contains("<br>Front - Done: reads within "), tip);
            String read = VeHoverTextTest.read(tip);
            assertTrue(read.startsWith("Rear - Needs about 10 % more fuel"), read);
            assertEquals("Load 50 kPa", grid.describe(2, 0, "\n"));
            assertEquals("Rear and Front VE table", grid.table.getAccessibleContext().getAccessibleName());
            assertEquals("Columns are RPM, rows are load in kPa. A letter names the cylinder that still needs work. "
                + "Arrows move, Tab leaves the table.", grid.table.getAccessibleContext().getAccessibleDescription());
        });
    }

    /** The result card's cells of either cylinder, each once; the tuner's choice stays. */
    @Test
    void showOutlinesTheCellsOfEitherCylinder() throws Exception {
        VeTableViewTest.onEdt(() -> {
            VeTableView view = view(mixed());
            small(view);
            assertEquals(REAR, view.shown());
            List<List<int[]>> cells = Arrays.asList(Arrays.asList(R_LEAN, BOTH_REAR_FURTHER),
                Arrays.asList(F_RICH, BOTH_REAR_FURTHER));
            view.showCells(cells);
            small(view);
            view.showOutlined();
            assertEquals("joint at -1, Both", shows(view));
            assertEquals(3, view.joint.outlined().size());
            for (int[] cell : new int[][]{R_LEAN, BOTH_REAR_FURTHER, F_RICH}) {
                assertTrue(view.joint.outlined().stream().anyMatch(o -> Arrays.equals(o, cell)), Arrays.toString(cell));
            }
            // Only Front has some: with Both chosen no table gives way to another, here and back in the other views.
            view.showCells(Arrays.asList(Collections.emptyList(), Collections.singletonList(F_RICH)));
            small(view);
            assertEquals("joint at -1, Both", shows(view));
            assertEquals(1, view.joint.outlined().size());
            view.views.get(View.VE).doClick();
            assertEquals("Rear at 0, one, Both off", shows(view));
            view.clearOutline();
            assertTrue(view.joint.outlined().isEmpty());
        });
    }

    /** The outlined cell that is out of view is scrolled to in the joint table too. */
    @Test
    void showScrollsTheJointTable() throws Exception {
        VeTableViewTest.onEdt(() -> {
            VeTableView view = joint(mixed());
            area(view, view.grids.get(0).readable().width - 2 * view.joint.minColumn,
                view.joint.heightFor(2));
            JTable table = view.joint.table;
            assertFalse(table.getVisibleRect().contains(table.getCellRect(3, 5, true)));
            view.showCells(Arrays.asList(Collections.emptyList(), Collections.singletonList(new int[]{0, 4})));
            view.showOutlined();
            assertTrue(table.getVisibleRect().contains(table.getCellRect(3, 5, true)), "" + table.getVisibleRect());
        });
    }

    private static BufferedImage picture(VeCellGrid grid) {
        BufferedImage image = new BufferedImage(grid.table.getWidth(), grid.table.getHeight(),
            BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            grid.table.paint(g);
        } finally {
            g.dispose();
        }
        return image;
    }

    /** The ring, the four cells it feeds, the outline of Show and the lit headings are there, and no letter is covered. */
    @Test
    void theTracerAndTheOutlineLeaveTheLettersReadable() throws Exception {
        VeTableViewTest.onEdt(() -> {
            VeTableView view = joint(mixed());
            Dimension one = view.grids.get(0).readable();
            area(view, one.width + 200, one.height + 60);
            VeCellGrid grid = view.joint;
            BufferedImage plain = picture(grid);
            view.setPoints(frame(METRIC, 2000, 50, 1.0, 1.0));
            assertArrayEquals(new int[]{1, 1, 1, 1}, grid.fedCells());
            view.showCells(Arrays.asList(Collections.singletonList(R_LEAN), Collections.singletonList(R_LEAN)));
            BufferedImage traced = picture(grid);
            Rectangle cell = grid.table.getCellRect(2, 2, false);
            Rectangle letters = grid.valueBoxForUnitTest(2, 2);
            assertTrue(cell.contains(letters) && letters.height > 5);
            int changed = 0;
            for (int y = cell.y; y < cell.y + cell.height; y++) {
                for (int x = cell.x; x < cell.x + cell.width; x++) {
                    if (letters.contains(x, y)) {
                        assertEquals(plain.getRGB(x, y), traced.getRGB(x, y), "a letter's pixel at " + x + "," + y);
                    } else {
                        changed += plain.getRGB(x, y) != traced.getRGB(x, y) ? 1 : 0;
                    }
                }
            }
            assertTrue(changed > 50, "ring and outline: " + changed);
            view.steadyPoints(Collections.singletonList(new VeAutotuneFrame(1, frame(METRIC, 2000, 50, 1.0, 1.0), true, true)));
            view.light(true);
            assertArrayEquals(new int[]{1, 1}, grid.runningForUnitTest());
            assertArrayEquals(new int[]{1, 1}, view.grids.get(FRONT).runningForUnitTest());
            view.light(false);
            assertArrayEquals(new int[]{-1, -1}, grid.runningForUnitTest());
        });
    }

    /** Which parts of the joint table were asked to repaint. */
    private static final class Repaints extends RepaintManager {
        private final JTable table;
        final List<Rectangle> asked = new ArrayList<>();

        Repaints(JTable table) {
            this.table = table;
        }

        @Override
        public void addDirtyRegion(JComponent c, int x, int y, int w, int h) {
            if (c == table) {
                asked.add(new Rectangle(x, y, w, h));
            }
        }
    }

    /** A change of either table repaints its cell alone, and only when the joint cell reads another way. */
    @Test
    void onlyCellsThatReadAnotherWayAreRepainted() throws Exception {
        VeTableViewTest.onEdt(() -> {
            VeTableViewTest.Fake fake = mixed();
            VeTableView view = joint(fake);
            JTable table = view.joint.table;
            Repaints repaints = new Repaints(table);
            RepaintManager own = RepaintManager.currentManager(table);
            RepaintManager.setCurrentManager(repaints);
            try {
                view.refresh();
                assertEquals(Collections.emptyList(), repaints.asked);
                // The front cylinder's cell alone.
                fake.tunes.get(FRONT).setLocked(HATCHED[0], HATCHED[1], false);
                fake.stamp++;
                view.refresh();
                assertEquals("Both done", name(view, HATCHED));
                assertEquals(Collections.singletonList(table.getCellRect(0, 5, true)), repaints.asked);
                repaints.asked.clear();
                // One cylinder gets done: a letter goes, the colour of the other one stays.
                assertEquals("R F", cell(view, BOTH_RIDE));
                Color colour = colour(view, BOTH_RIDE);
                feed(fake, BOTH_RIDE, 1, NONE, 3 * VeAutotuneTestModel.FULL_FRAMES);
                view.cells().invalidate();
                view.refresh();
                assertEquals("F", cell(view, BOTH_RIDE));
                assertEquals(colour, colour(view, BOTH_RIDE));
                assertEquals(Collections.singletonList(table.getCellRect(3 - BOTH_RIDE[0], BOTH_RIDE[1] + 1, true)),
                    repaints.asked);
                repaints.asked.clear();
                // A write changes the VE: the letters stay as they are.
                fake.live = true;
                fake.sinceStart = new double[2][4][5];
                view.refresh();
                repaints.asked.clear();
                fake.tunes.get(REAR).ve.values[R_LEAN[0]][R_LEAN[1]] = 52.5;
                fake.stamp++;
                view.refresh();
                assertTrue(view.cells().written(REAR, R_LEAN[0], R_LEAN[1]) > 0);
                assertEquals("R", cell(view, R_LEAN));
                assertEquals(Collections.emptyList(), repaints.asked);
            } finally {
                RepaintManager.setCurrentManager(own);
            }
        });
    }

    /** What changed while another view or two tables showed is there when the joint table comes back. */
    @Test
    void theJointTableIsUpToDateWhenItComesBack() throws Exception {
        VeTableViewTest.onEdt(() -> {
            VeTableViewTest.Fake fake = fake();
            VeTableView view = joint(fake);
            assertEquals("", cell(view, R_LEAN));
            view.views.get(View.VE).doClick();
            feed(fake, R_LEAN, 1.1, 1, VeAutotuneTestModel.FULL_FRAMES);
            view.cells().invalidate();
            view.refresh();
            view.views.get(View.TODO).doClick();
            assertEquals("R", cell(view, R_LEAN));
            area(view, 3000, 1000);
            fake.tunes.get(REAR).setLocked(R_LEAN[0], R_LEAN[1], true);
            view.cells().invalidate();
            view.refresh();
            small(view);
            assertEquals("Cannot be tuned now", name(view, R_LEAN));
        });
    }

    private static final VeBothCells.Cylinders NOTHING_WAITS = new VeBothCells.Cylinders() {
        @Override
        public boolean writing() {
            return true;
        }

        @Override
        public String lasting(int table) {
            return null;
        }
    };

    /** The clock of the cell box. */
    private double seconds;

    private String box(VeTableView view, int[] cell) {
        if (cell != null) {
            view.steadyPoints(Collections.emptyList());
            view.steadyPoints(Collections.singletonList(new VeAutotuneFrame(1, frame(METRIC,
                VeAutotuneTestModel.RPM_BINS[cell[1]], VeAutotuneTestModel.LOAD_BINS_KPA[cell[0]], 1.0, 1.0), true, true)));
        }
        String names = "";
        for (VeCellGrid grid : view.boxGrids(NOTHING_WAITS, seconds)) {
            names += grid.name;
        }
        return names;
    }

    /**
     * The cell box shows one cylinder: the first with work left, and it changes over only with the cell, or once that
     * one needed no work for a moment.
     */
    @Test
    void theBoxNamesTheCylinderWithWorkLeft() throws Exception {
        VeTableViewTest.onEdt(() -> {
            VeTableViewTest.Fake fake = mixed();
            VeTableView view = joint(fake);
            assertEquals("Rear", box(view, null), "no point yet");
            assertEquals("Rear", box(view, R_LEAN));
            assertEquals("Front", box(view, F_RICH));
            assertEquals("Front", box(view, F_RICH), "stays");
            assertEquals("Rear", box(view, DONE));
            assertEquals("Rear", box(view, BOTH_REAR_FURTHER));
            assertEquals("Rear", box(view, NO_DATA));
            assertEquals("Rear", box(view, BOTH_RIDE));
            // The front cylinder gets a number first: the box does not run after it.
            feed(fake, BOTH_RIDE, NONE, 1.1, VeAutotuneTestModel.FULL_FRAMES);
            assertEquals("Rear", box(view, BOTH_RIDE));
            // Done here, without waiting for the table's next refresh: the front one still needs work.
            feed(fake, BOTH_RIDE, 1, NONE, 3 * VeAutotuneTestModel.FULL_FRAMES);
            assertEquals(VeCellProposal.Status.WITHIN_DEADBAND, fake.proposal(REAR, 1, 3).status);
            assertEquals("Rear", box(view, BOTH_RIDE), "not with one reading");
            seconds += VeTableView.BOX_STAYS_SECONDS - 0.1;
            assertEquals("Rear", box(view, BOTH_RIDE));
            seconds += 0.1;
            assertEquals("Front", box(view, BOTH_RIDE));
            seconds += 60;
            assertEquals("Front", box(view, BOTH_RIDE), "stays");
            assertEquals("Rear", box(view, DONE), "another cell starts at the first again");
            assertEquals("Rear", box(view, BOTH_REAR_FURTHER));
            fake.tunes.get(REAR).setLocked(BOTH_REAR_FURTHER[0], BOTH_REAR_FURTHER[1], true);
            assertEquals("Front", box(view, BOTH_REAR_FURTHER), "at once from one that cannot be tuned");
            assertEquals("Rear", box(view, DONE));
            assertEquals("Rear", box(view, null));

            area(view, 3000, 1000);
            assertEquals("RearFront", box(view, null), "two tables, two boxes");
            small(view);
            view.cylinders[FRONT].doClick();
            small(view);
            assertEquals("Front", box(view, R_LEAN));
        });
    }

    /** Both cylinders are done and not done by turns, twice a second: the box stays, and follows what lasts. */
    @Test
    void theBoxFollowsNoDoneCellThatComesAndGoes() throws Exception {
        VeTableViewTest.onEdt(() -> {
            VeTableViewTest.Fake fake = mixed();
            // {table, done or not}
            VeAutotune[][] tunes = {{fake.tunes.get(REAR), mixed().tunes.get(REAR)},
                {fake.tunes.get(FRONT), mixed().tunes.get(FRONT)}};
            for (int t = 0; t < 2; t++) {
                feed(fake, BOTH_REAR_FURTHER, t == REAR ? 1 : NONE, t == FRONT ? 1 : NONE,
                    20 * VeAutotuneTestModel.FULL_FRAMES);
            }
            VeTableView view = joint(fake);
            assertEquals("", cell(view, BOTH_REAR_FURTHER), "both done");
            fake.tunes.set(REAR, tunes[REAR][1]);
            assertEquals("Rear", box(view, BOTH_REAR_FURTHER));
            for (int i = 1; i < 40; i++) {
                fake.tunes.set(REAR, tunes[REAR][i % 2]);
                fake.tunes.set(FRONT, tunes[FRONT][1 - i % 2]);
                seconds += 0.5;
                assertEquals("Rear", box(view, BOTH_REAR_FURTHER), "step " + i);
            }
            fake.tunes.set(REAR, tunes[REAR][0]);
            fake.tunes.set(FRONT, tunes[FRONT][1]);
            String shown = "";
            for (int i = 0; i < 5; i++) {
                shown += box(view, BOTH_REAR_FURTHER) + " ";
                seconds += 0.5;
            }
            assertEquals("Rear Rear Rear Rear Front ", shown, "2 s after Rear last needed work");
        });
    }

    /** Asked for the tables shown, the view names the tune's own, and each table keeps its place. */
    @Test
    void theJointTableIsNoneOfTheTunesTables() throws Exception {
        VeTableViewTest.onEdt(() -> {
            VeTableView view = joint(mixed());
            assertEquals(2, view.tableCount());
            assertFalse(view.grids.contains(view.joint));
            assertEquals(view.grids, view.shownGrids());
            assertEquals(-1, view.joint.index);
            assertEquals(2, view.cells().tables.length);
            assertEquals("Rear", view.cylinders[REAR].getText());
        });
    }
}
