package com.rusefi.ui.widgets.tune;

import com.opensr5.ini.IniFileModel;
import com.rusefi.core.preferences.storage.Node;
import com.rusefi.ini.reader.IniParsingException;
import org.junit.jupiter.api.Test;

import javax.swing.*;
import java.awt.*;
import java.util.Map;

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
        rig.frames(lean(), 1);
        return rig;
    }

    private static Map<String, Double> lean() {
        return frame(true, 2000, 50, 1.08, 1.08);
    }

    /** Live tuning runs, and the rear cylinder's card warns. */
    private static void goLive(VeAutotuneLivePaneTest.Rig rig) {
        rig.pane.start.doClick();
        assertTrue(rig.pane.liveActive(), "" + rig.notes);
        rig.frames(lean(), 2);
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

    /** In a pane wide enough for the column and low the cards jump between the column and the top. */
    @Test
    void theCardsJumpWhileLiveTuningRuns() throws Exception {
        for (int size : new int[]{12, 15, 18}) {
            VeTestFonts.inTheConsole(false, size, () -> {
                for (int columns : new int[]{16, 24}) {
                    VeAutotuneLivePaneTest.Rig rig = rig(columns, true);
                    goLive(rig);
                    int jumping = 0;
                    for (int height = 280; height <= 430; height += 10) {
                        size(rig.pane, scaled(1600), scaled(height));
                        jumping += moves(rig, 6) > 0 ? 1 : 0;
                    }
                    assertTrue(jumping >= 5, size + " px, " + columns + " columns: " + jumping);
                }
            });
        }
    }

    /** On a 1280 x 720 screen at 150 % the table shows no row while live tuning runs. */
    @Test
    void theTableHasNoRowOnASmallScreen() throws Exception {
        for (int[] screen : new int[][]{CONSOLE_150, WINDOWS_150}) {
            VeTestFonts.inTheConsole(false, screen[0], () -> {
                if (!VeTestFonts.noWiderThanOnWindows(VeStatusStrip.Row.base())) {
                    return;
                }
                for (int columns : new int[]{16, 24}) {
                    VeAutotuneLivePaneTest.Rig rig = rig(columns, true);
                    goLive(rig);
                    size(rig.pane, screen[1], screen[2]);
                    assertEquals(0, rows(rig.pane), screen[1] + "x" + screen[2] + " " + shows(rig.pane));
                }
            });
        }
    }

    /** At this size the cards leave the table's rows before Start, and take them once cells have been changed. */
    @Test
    void theCardsTakeTheTablesRowsAtStart() throws Exception {
        VeTestFonts.inTheConsole(false, 18, () -> {
            if (!VeTestFonts.noWiderThanOnWindows(VeStatusStrip.Row.base())) {
                return;
            }
            VeAutotuneLivePaneTest.Rig rig = rig(24, true);
            size(rig.pane, 1342, 580);
            assertEquals("low", shows(rig.pane));
            int before = rows(rig.pane);
            goLive(rig);
            size(rig.pane, 1342, 580);
            assertEquals("strip", shows(rig.pane));
            assertTrue(rows(rig.pane) < before, before + " rows, then " + rows(rig.pane));
        });
    }
}
