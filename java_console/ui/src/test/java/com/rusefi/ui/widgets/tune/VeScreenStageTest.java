package com.rusefi.ui.widgets.tune;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The screen stage's texts: what the legend, the menus and the cards say. Display only: nothing here learns, decides
 * or writes.
 */
class VeScreenStageTest {
    /**
     * [tag:ve_one_mark] A cell shows one of Just written, Done, Changed and Touched: every one of their tooltips in the
     * legend says what shows in place of the others, and what each counts.
     */
    @Test
    void theTipsOfTheMarksSayThatACellShowsOneOfThem() {
        String touched = VeTableView.TOUCHED_TIP;
        assertTrue(touched.endsWith(" A cell that is done, or that changed since Start, shows that mark instead and does "
            + "not count here."), touched);
        assertTrue(touched.contains("Done is this session's own judgement of its data. "), touched);
        assertEquals("Changed: a thin dotted frame, on a cell whose fuel changed since Start. A cell that is done shows "
            + "its done mark instead and still counts as changed; in the Change % view the colour shows it",
            VeTableView.CHANGED_TIP);
        assertEquals("Just written to the ECU: a solid frame that fades. Then the cell shows whether it is done or changed "
            + "since Start", VeTableView.markTip(VeTableCells.Mark.WRITTEN));
    }

    /** [tag:ve_one_mark] The question names the cells that show no corner only when there are some. */
    @Test
    void theClearQuestionSaysThatCellsWithoutACornerCountToo() {
        assertEquals("Clear the touched marks of 3 cells in the Rear table? The VE stays as it is.",
            VeTableView.clearQuestion(3, 3, "Rear"));
        assertEquals("Clear the touched marks of 3 cells in the Rear and Front tables? Cells that are done or changed "
            + "since Start show no corner and count here too. The VE stays as it is.",
            VeTableView.clearQuestion(3, 1, "Rear and Front"));
    }

    /** [tag:ve_cell_marks] screen-7: the tables' context menu names what its items clear. */
    @Test
    void theMenuItemsSayTheyClearTouchedMarks() {
        VeTableView view = new VeTableView(new com.rusefi.core.preferences.storage.Node(), () -> {
        });
        assertEquals("Clear touched marks", VeTableView.CLEAR_MARKS);
        assertEquals("Clear all touched marks\u2026", VeTableView.CLEAR_ALL_MARKS);
        assertEquals(VeTableView.CLEAR_MARKS, view.clearMarks.getValue(javax.swing.Action.NAME));
        assertEquals(VeTableView.CLEAR_ALL_MARKS, view.clearAllMarks.getValue(javax.swing.Action.NAME));
    }

    /**
     * [tag:ve_range_edge] screen-2: the far-off card's detail (Details, the icon's tooltip, the screen reader) names
     * what to do, in one sentence after what it says now. Its level, so its colour, and its words stay.
     */
    @Test
    void theFarOffCardsDetailNamesWhatToDo() {
        String advice = " If the fuel here was right before, check the wideband and its wiring first.";
        for (boolean live : new boolean[]{true, false}) {
            for (int edge : new int[]{-1, 1}) {
                VeStatus.Line line = VeAutotunePane.learningLine(live, edge);
                String what = "live " + live + ", edge " + edge + ": " + line.detail;
                assertEquals(VeStatus.Level.ACTION, line.level, what);
                assertEquals(live ? "learning: mixture far off, corrected in steps"
                    : "learning (preview, nothing is written): mixture far off", line.text, what);
                assertTrue(line.detail.endsWith("the fuel is corrected in steps." + advice), what);
                assertEquals(line.detail.indexOf(advice), line.detail.lastIndexOf(advice), what);
            }
        }
        assertEquals(VeStatus.Level.WORKING, VeAutotunePane.learningLine(true, 0).level);
        assertEquals(null, VeAutotunePane.learningLine(true, 0).detail);
    }

    /** screen-3: a difference that rounds to zero has no sign in the AFR bracket, as the per cent before it has none. */
    @Test
    void aZeroAfrDifferenceHasNoSign() {
        assertEquals("0.0 % (0.00 AFR)", VeTableCells.errorText(-0.03, 14.7));
        assertEquals("0.0 % (0.00 AFR)", VeTableCells.errorText(0.02, 14.7));
        assertEquals("0.0 % (0.000 λ)", VeTableCells.errorText(-0.03, 1.0));
        assertEquals("0.0 % (0.000 λ)", VeTableCells.errorText(0.02, 1.0));
        assertEquals("(0.00 AFR)", VeTableCells.afrText(-0.01, 14.7));
        // Not zero: the sign stays.
        assertEquals("0.0 % (-0.01 AFR)", VeTableCells.errorText(-0.04, 14.7));
        assertEquals("+3.1 % (+0.45 AFR)", VeTableCells.errorText(3.1, 14.6));
        assertEquals("(<-0.300 λ)", VeTableCells.afrText(-30, 1.0, -1));
        assertEquals("(>+6.62 AFR)", VeTableCells.afrText(45, 14.7, 1));
    }

    /**
     * screen-5: where both pairs of limits are equal the limits name no high load, so the Start window names where it
     * starts with the high-load cell it speaks of; where they differ, beside the limits as before.
     */
    @Test
    void theStartWindowNamesHighLoadWhereItSpeaksOfIt() {
        String equal = VeLiveWindow.text(VeLimits.DEFAULTS, "from 75 kPa", false, false, false, false);
        assertTrue(equal.contains("Over one session a cell's fuel moves at most +50 % / -50 % per session from the "
            + "fuel at Start. Locked cells are never written."), equal);
        assertTrue(equal.contains("so a high-load cell (from 75 kPa) can get up to 50 % richer per update"), equal);
        assertTrue(!equal.contains("High load: "), equal);
        String differ = VeLiveWindow.text(VeOldLimits.LIMITS, "from 75 kPa", false, false, false, false);
        assertTrue(differ.contains("(+30 % / -6 % at high load) from the fuel at Start. High load: from 75 kPa. "
            + "Locked cells are never written."), differ);
        assertTrue(differ.contains("so a high-load cell can get up to "), differ);
    }

    /**
     * screen-5 on a table whose load is in percent (throttle position and the like): with the default limits, which
     * name no high load, the high-load start "from 70 %" goes into the exhaust paragraph as an argument of the format,
     * never into its pattern.
     */
    @Test
    void aPercentLoadWithTheDefaultLimitsNamesHighLoadInTheStartWindowsText() {
        String equal = VeLiveWindow.text(VeLimits.DEFAULTS, "from 70 %", false, false, false, false);
        assertTrue(equal.contains("An exhaust leak or exhaust reversion reads as false lean, so a high-load cell "
            + "(from 70 %) can get up to 50 % richer per update and 50 % richer per session from a false reading. "
            + "Check the exhaust for leaks."), equal);
        assertTrue(!equal.contains("High load: "), equal);
        // Where the limits name high load the start stands beside the limits, outside the pattern.
        String differ = VeLiveWindow.text(VeOldLimits.LIMITS, "from 70 %", false, false, false, false);
        assertTrue(differ.contains(" High load: from 70 %. Locked cells are never written."), differ);
    }
}

