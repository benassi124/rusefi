package com.rusefi.ui.widgets.tune;

import com.opensr5.ini.IniFileModel;
import com.rusefi.core.preferences.storage.Node;
import com.rusefi.ini.reader.IniParsingException;
import org.junit.jupiter.api.Test;

import javax.swing.AbstractButton;
import javax.swing.JComponent;
import javax.swing.JTable;
import javax.swing.JTextField;
import javax.swing.JToggleButton;
import javax.swing.JViewport;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;
import java.awt.Component;
import java.awt.DefaultKeyboardFocusManager;
import java.awt.Dimension;
import java.awt.EventQueue;
import java.awt.KeyboardFocusManager;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.Toolkit;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.frame;
import static org.junit.jupiter.api.Assertions.*;

/**
 * [tag:ve_arrow_keys] The keys that move about a VE table: they select cells and do nothing else, and the framed cell
 * is the one on the screen that L and Lock cells act on.
 */
class VeArrowKeysTest {
    private static final boolean METRIC = true;
    private static final int REAR = 0;
    private static final int FRONT = 1;
    private static final int BOTH = 2;
    private static final int GAP = 12;
    private static final String[] MOVES = {"UP", "DOWN", "LEFT", "RIGHT", "KP_UP", "KP_DOWN", "KP_LEFT", "KP_RIGHT",
        "HOME", "END", "PAGE_UP", "PAGE_DOWN"};

    /** The key as Swing looks it up for the component that has the keyboard, its parents after it. */
    private static boolean press(JComponent at, String key) {
        KeyStroke stroke = KeyStroke.getKeyStroke(key);
        return SwingUtilities.processKeyBindings(new KeyEvent(at, KeyEvent.KEY_PRESSED, 0, stroke.getModifiers(),
            stroke.getKeyCode(), KeyEvent.CHAR_UNDEFINED));
    }

    /** The cell with the frame, "row/column" as shown; column 0 is the load axis. */
    private static String at(JTable table) {
        return table.getSelectionModel().getLeadSelectionIndex() + "/"
            + table.getColumnModel().getSelectionModel().getLeadSelectionIndex();
    }

    private interface OnView {
        void run(VeTableView view, VeTableViewTest.Fake fake, VeTableViewTest.Clock clock);
    }

    /** With the rear cylinder's table chosen. */
    private static void inBothThemes(OnView check) throws Exception, IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.ini();
        for (boolean dark : new boolean[]{false, true}) {
            VeCellGridLookTest.withTheme(dark, () -> {
                VeTableViewTest.Fake fake = new VeTableViewTest.Fake(ini);
                VeTableViewTest.Clock clock = new VeTableViewTest.Clock();
                VeTableView view = VeTableViewTest.view(fake, new Node(), clock);
                view.cylinders[REAR].doClick();
                check.run(view, fake, clock);
            });
        }
    }

    /** Room for one table at its smallest, not for two. */
    private static void roomForOne(VeTableView view) {
        Dimension one = view.grids.get(REAR).readable();
        view.setSize(one.width, one.height + view.choicesHeight() + view.choicesGap());
        VeTableViewTest.layout(view);
    }

    private static VeCellGrid sideways(VeTableView view) {
        VeCellGrid grid = view.grids.get(REAR);
        view.setSize(grid.readable().width / 2 + 40, 900);
        VeTableViewTest.layout(view);
        VeTableViewTest.layout(view);
        assertTrue(grid.table.getWidth() > grid.table.getParent().getWidth(), "it scrolls sideways");
        return grid;
    }

    /** Room for about one row: the table scrolls. */
    private static VeCellGrid lowView(VeTableView view) {
        VeCellGrid grid = view.grids.get(REAR);
        view.setSize(900, view.getPreferredSize().height - 3 * grid.minRow);
        VeTableViewTest.layout(view);
        return grid;
    }

    private static int locked(VeAutotune tune) {
        int locked = 0;
        for (int row = 0; row < 4; row++) {
            for (int col = 0; col < 5; col++) {
                locked += tune.isLocked(row, col) ? 1 : 0;
            }
        }
        return locked;
    }

    @Test
    void upIsMoreLoadRightIsMoreRpmAndTheEdgesHold() throws Exception, IniParsingException {
        inBothThemes((view, fake, clock) -> {
            VeCellGrid grid = view.grids.get(REAR);
            JTable table = grid.table;
            table.changeSelection(2, 2, false, false);
            assertTrue(grid.describe(2, 2, " ").endsWith("2000 rpm, 50 kPa."), grid.describe(2, 2, " "));
            String[][] steps = {{"UP", "1/2"}, {"UP", "0/2"}, {"UP", "0/2"}, {"LEFT", "0/1"}, {"LEFT", "0/1"},
                {"DOWN", "1/1"}, {"DOWN", "2/1"}, {"DOWN", "3/1"}, {"DOWN", "3/1"}, {"RIGHT", "3/2"}, {"RIGHT", "3/3"},
                {"RIGHT", "3/4"}, {"RIGHT", "3/5"}, {"RIGHT", "3/5"}};
            for (String[] step : steps) {
                assertTrue(press(table, step[0]));
                assertEquals(step[1], at(table), step[0]);
                assertEquals(1, grid.selectedCells().size(), "one cell");
            }
        });
    }

    @Test
    void shiftSelectsMoreAndLLocksThem() throws Exception, IniParsingException {
        inBothThemes((view, fake, clock) -> {
            VeCellGrid grid = view.grids.get(REAR);
            grid.table.changeSelection(2, 2, false, false);
            press(grid.table, "shift UP");
            press(grid.table, "shift RIGHT");
            assertEquals(4, grid.selectedCells().size());
            press(grid.table, "L");
            for (int row = 0; row < 4; row++) {
                for (int col = 0; col < 5; col++) {
                    assertEquals((row == 1 || row == 2) && (col == 1 || col == 2),
                        fake.tunes.get(REAR).isLocked(row, col), row + "/" + col);
                }
            }
            assertEquals(0, locked(fake.tunes.get(FRONT)));
            press(grid.table, "LEFT");
            assertEquals(1, grid.selectedCells().size(), "an arrow alone is back at one cell");
        });
    }

    @Test
    void homeAndEndStayInTheRowAsInTuning() throws Exception, IniParsingException {
        inBothThemes((view, fake, clock) -> {
            JTable table = view.grids.get(REAR).table;
            table.changeSelection(1, 3, false, false);
            String[][] steps = {{"HOME", "1/1"}, {"END", "1/5"}, {"ctrl HOME", "0/5"}, {"ctrl END", "3/5"}};
            for (String[] step : steps) {
                press(table, step[0]);
                assertEquals(step[1], at(table), step[0]);
            }
            table.changeSelection(1, 3, false, false);
            press(table, "shift HOME");
            assertEquals("1/1", at(table));
            assertArrayEquals(new int[]{1}, table.getSelectedRows());
            assertArrayEquals(new int[]{1, 2, 3}, table.getSelectedColumns());
        });
    }

    /** The look's Ctrl with an arrow moves the frame alone: L would lock a cell beside it. */
    @Test
    void noKeyTakesTheFrameOffTheCellsThatLLocks() throws Exception, IniParsingException {
        inBothThemes((view, fake, clock) -> {
            VeCellGrid grid = view.grids.get(REAR);
            JTable table = grid.table;
            // A change of the theme gives the table the look's own keys again.
            SwingUtilities.updateComponentTreeUI(view);
            for (String with : new String[]{"", "shift ", "ctrl ", "shift ctrl "}) {
                for (String key : MOVES) {
                    table.changeSelection(1, 2, false, false);
                    press(table, with + key);
                    assertTrue(table.isCellSelected(table.getSelectionModel().getLeadSelectionIndex(),
                        table.getColumnModel().getSelectionModel().getLeadSelectionIndex()), with + key + " to "
                        + at(table));
                    if (!with.contains("shift")) {
                        assertEquals(1, grid.selectedCells().size(), with + key);
                    }
                }
            }
            String[][] steps = {{"ctrl RIGHT", "1/3"}, {"ctrl KP_DOWN", "2/3"}, {"ctrl LEFT", "2/2"},
                {"ctrl LEFT", "2/1"}, {"ctrl LEFT", "2/1"}, {"ctrl KP_UP", "1/1"}, {"ctrl SPACE", "1/1"},
                {"ctrl BACK_SLASH", "1/1"}};
            table.changeSelection(1, 2, false, false);
            for (String[] step : steps) {
                press(table, step[0]);
                assertEquals(step[1], at(table), step[0]);
                assertEquals(1, grid.selectedCells().size(), step[0]);
            }
            press(table, "shift ctrl RIGHT");
            assertEquals(2, grid.selectedCells().size(), "as with Shift alone");
            press(table, "ctrl RIGHT");
            press(table, "L");
            assertEquals("1/3", at(table));
            assertTrue(fake.tunes.get(REAR).isLocked(2, 2), "the cell with the frame");
            assertEquals(1, locked(fake.tunes.get(REAR)));
        });
    }

    @Test
    void scrolledSidewaysTheCellIsNeverUnderTheLoadAxis() throws Exception, IniParsingException {
        inBothThemes((view, fake, clock) -> {
            VeCellGrid grid = sideways(view);
            JTable table = grid.table;
            table.changeSelection(0, 1, false, false);
            for (String key : new String[]{"RIGHT", "RIGHT", "RIGHT", "RIGHT", "LEFT", "LEFT", "LEFT", "LEFT", "END",
                "HOME"}) {
                press(table, key);
                assertTrue(grid.shownWhole(table.getSelectedColumn()), key + " to " + at(table) + " in "
                    + table.getVisibleRect());
            }
            assertEquals(0, table.getVisibleRect().x, "and the first column at the start");
        });
    }

    /** As when the tuner clicks: a cell half under the axis is selected where it is. */
    @Test
    void aClickMovesNothingUnderThePointer() throws Exception, IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.ini();
        VeCellGrid[] made = new VeCellGrid[1];
        Rectangle[] before = new Rectangle[1];
        VeTableViewTest.onEdt(() -> {
            VeTableView view = VeTableViewTest.view(new VeTableViewTest.Fake(ini), new Node(),
                new VeTableViewTest.Clock());
            view.cylinders[REAR].doClick();
            made[0] = sideways(view);
            JTable table = made[0].table;
            table.changeSelection(0, 5, false, false);
            before[0] = table.getVisibleRect();
            // The look's own click needs a screen: this stands for it, inside a mouse event as there.
            table.addMouseListener(new MouseAdapter() {
                @Override
                public void mouseEntered(MouseEvent e) {
                    table.changeSelection(table.rowAtPoint(e.getPoint()), table.columnAtPoint(e.getPoint()), false,
                        false);
                }
            });
        });
        EventQueue queue = Toolkit.getDefaultToolkit().getSystemEventQueue();
        Point axis = new Point(before[0].x + 20, 5);
        queue.postEvent(new MouseEvent(made[0].table, MouseEvent.MOUSE_ENTERED, 1, 0, axis.x, axis.y, 0, false));
        VeTableViewTest.onEdt(() -> {
            assertNotEquals("0/5", at(made[0].table), "it selected");
            assertEquals(before[0], made[0].table.getVisibleRect());
        });
    }

    /** The view had followed the engine away from the selected cell, which is at the edge. */
    @Test
    void atTheEdgeAKeyHoldsTheViewAsAnyOther() throws Exception, IniParsingException {
        inBothThemes((view, fake, clock) -> {
            JTable table = lowView(view).table;
            table.changeSelection(0, 2, false, false);
            Rectangle selected = table.getCellRect(0, 2, true);
            assertTrue(table.getVisibleRect().contains(selected));
            clock.now += VeCellGrid.HAND_SCROLL_MILLIS;
            view.setPoints(frame(METRIC, 2000, 30, 1.0, 1.0));
            assertFalse(table.getVisibleRect().contains(selected), "the engine runs at the other end");

            press(table, "UP");
            assertEquals("0/2", at(table), "the edge holds");
            assertTrue(table.getVisibleRect().contains(selected), "the key brings the cell back");
            clock.now += VeCellGrid.HAND_SCROLL_MILLIS - 1;
            view.setPoints(frame(METRIC, 2000, 31, 1.0, 1.0));
            assertTrue(table.getVisibleRect().contains(selected), "and it stays for a while");
            clock.now++;
            view.setPoints(frame(METRIC, 2000, 30, 1.0, 1.0));
            assertFalse(table.getVisibleRect().contains(selected), "then the view follows again");
        });
    }

    /** Swing shows it with Ctrl+F1; that the next key closes it needs a screen. */
    @Test
    void theHoverTextOfTheCellWithTheFrameNeedsNoPointer() throws Exception, IniParsingException {
        inBothThemes((view, fake, clock) -> {
            VeCellGrid grid = view.grids.get(REAR);
            JTable table = grid.table;
            VeTableViewTest.layout(view);
            assertNull(table.getToolTipText(), "no cell yet");
            table.changeSelection(1, 2, false, false);
            press(table, "DOWN");
            Rectangle cell = table.getCellRect(2, 2, true);
            assertEquals(table.getToolTipText(new MouseEvent(table, MouseEvent.MOUSE_MOVED, 0, 0, cell.x + 2,
                cell.y + 2, 0, false)), table.getToolTipText());
            assertTrue(VeHoverTextTest.read(table.getToolTipText()).endsWith("2000 rpm, 50 kPa."),
                table.getToolTipText());
            press(table, "shift RIGHT");
            assertTrue(VeHoverTextTest.read(table.getToolTipText()).endsWith("3000 rpm, 50 kPa."),
                "of several the one with the frame: " + table.getToolTipText());
        });
    }

    @Test
    void theSelectionStaysWhileCellsChangeAndViewsSwitch() throws Exception, IniParsingException {
        inBothThemes((view, fake, clock) -> {
            VeCellGrid grid = view.grids.get(REAR);
            grid.table.changeSelection(1, 3, false, false);
            press(grid.table, "shift RIGHT");
            fake.feed(2000, 50, 1.1);
            fake.stamp++;
            view.setPoints(frame(METRIC, 2000, 50, 1.1, 1.1));
            view.refresh();
            for (VeTableCells.View shown : VeTableCells.View.values()) {
                view.views.get(shown).doClick();
                assertEquals(2, grid.selectedCells().size(), shown.name());
                assertEquals("1/4", at(grid.table), shown.name());
            }
        });
    }

    @Test
    void withBothTheKeysStayInOneTable() throws Exception, IniParsingException {
        inBothThemes((view, fake, clock) -> {
            view.cylinders[BOTH].doClick();
            Dimension one = view.grids.get(REAR).readable();
            VeTableViewTest.area(view, 2 * one.width + GAP, one.height);
            assertTrue(view.sideBySide());
            JTable rear = view.grids.get(REAR).table;
            rear.changeSelection(1, 5, false, false);
            press(rear, "RIGHT");
            assertEquals("1/5", at(rear));
            assertTrue(view.grids.get(FRONT).selectedCells().isEmpty());
        });
    }

    private static JToggleButton lit(JToggleButton[] segments) {
        return Arrays.stream(segments).filter(JToggleButton::isSelected).findFirst().get();
    }

    /** From Java 9 on the look has arrows of its own on these buttons: they light one and choose nothing. */
    @Test
    void theSwitchesShowWhatTheyLight() throws Exception, IniParsingException {
        inBothThemes((view, fake, clock) -> {
            roomForOne(view);
            JToggleButton[] views = view.views.values().toArray(new JToggleButton[0]);
            views[0].doClick();
            // A change of the theme gives the buttons the look's own keys again.
            SwingUtilities.updateComponentTreeUI(view);
            for (String key : new String[]{"RIGHT", "DOWN", "LEFT", "UP"}) {
                JToggleButton from = lit(views);
                press(from, key);
                assertTrue(view.views.get(view.view()).isSelected(), key + " lit " + lit(views).getText()
                    + " and shows " + view.view());
                assertNotSame(from, lit(views), key);
            }
            for (int i = 0; i < views.length + 2; i++) {
                press(lit(views), "RIGHT");
            }
            assertSame(views[views.length - 1], lit(views), "the end holds");
            assertTrue(view.views.get(view.view()).isSelected());
            views[0].doClick();
            roomForOne(view);
            assertFalse(view.cylinders[BOTH].isEnabled(), "no arrow chooses it");
            int[] shown = {FRONT, FRONT, REAR, REAR};
            String[] keys = {"RIGHT", "RIGHT", "LEFT", "LEFT"};
            for (int i = 0; i < keys.length; i++) {
                press(lit(view.cylinders), keys[i]);
                roomForOne(view);
                assertEquals(shown[i], view.shown(), keys[i]);
                assertSame(view.cylinders[shown[i]], lit(view.cylinders), keys[i]);
                assertTrue(view.grids.get(shown[i]).isVisible());
            }
        });
    }

    /** The start of a click: then the look asks whether the button may have the keyboard. */
    private static boolean takesKeyboard(AbstractButton button) {
        button.getModel().setArmed(true);
        button.getModel().setArmed(false);
        return button.isRequestFocusEnabled();
    }

    /** From a field it takes it, so that a limit being typed there counts, and from Stop, which Enter would press. */
    @Test
    void aClickAboveTheTableLeavesTheKeyboardInTheTableOnly() throws Exception, IniParsingException {
        inBothThemes((view, fake, clock) -> {
            List<AbstractButton> above = new ArrayList<>(view.views.values());
            above.addAll(Arrays.asList(view.cylinders));
            above.add(view.lockButton);
            view.cylinders[BOTH].doClick();
            JTable rear = view.grids.get(REAR).table;
            rear.changeSelection(1, 3, false, false);
            for (AbstractButton button : above) {
                for (JTable table : new JTable[]{rear, view.grids.get(FRONT).table}) {
                    withKeyboardAt(table, () -> assertFalse(takesKeyboard(button), button.getText()));
                    withKeyboardAt(new JTextField(), () -> assertTrue(takesKeyboard(button), button.getText()));
                }
                assertTrue(button.isFocusable(), "Tab still reaches it");
            }
            roomForOne(view);
            view.views.get(VeTableCells.View.TODO).doClick();
            assertTrue(view.showsJoint());
            withKeyboardAt(view.joint.table,
                () -> assertFalse(takesKeyboard(view.views.get(VeTableCells.View.VE))));
        });
    }

    /** A cell selected in Rear, then Front chosen: nobody sees that cell. */
    @Test
    void lockCellsActsOnlyOnATableOnTheScreen() throws Exception, IniParsingException {
        inBothThemes((view, fake, clock) -> {
            roomForOne(view);
            view.grids.get(REAR).table.changeSelection(1, 3, false, false);
            assertTrue(view.lockButton.isEnabled());
            view.cylinders[FRONT].doClick();
            roomForOne(view);
            assertFalse(view.grids.get(REAR).isVisible());
            assertFalse(view.lockButton.isEnabled());
            view.lock.actionPerformed(null);
            assertEquals(0, locked(fake.tunes.get(REAR)) + locked(fake.tunes.get(FRONT)));
            view.cylinders[REAR].doClick();
            roomForOne(view);
            assertTrue(view.lockButton.isEnabled(), "its cell is still selected");
            view.lockButton.doClick();
            assertTrue(fake.tunes.get(REAR).isLocked(2, 2));
            assertEquals("Unlock", view.lockButton.getText());

            // The window gets smaller, and the table with the selected cell has no room any more.
            Dimension one = view.grids.get(REAR).readable();
            VeTableViewTest.area(view, 2 * one.width + GAP, one.height);
            view.cylinders[BOTH].doClick();
            VeTableViewTest.area(view, 2 * one.width + GAP, one.height);
            assertTrue(view.sideBySide());
            view.grids.get(FRONT).table.changeSelection(0, 1, false, false);
            assertTrue(view.lockButton.isEnabled());
            assertEquals("Lock cells", view.lockButton.getText());
            VeTableViewTest.area(view, one.width, one.height);
            assertEquals(REAR, view.shown());
            assertFalse(view.lockButton.isEnabled());
            view.unlock.actionPerformed(null);
            view.lock.actionPerformed(null);
            assertEquals(1, locked(fake.tunes.get(REAR)), "as it was");
            assertEquals(0, locked(fake.tunes.get(FRONT)));
        });
    }

    /** The check with the keyboard at this component: without a screen no component can have it. */
    private static void withKeyboardAt(Component owner, Runnable check) {
        KeyboardFocusManager.setCurrentKeyboardFocusManager(new DefaultKeyboardFocusManager() {
            @Override
            public Component getFocusOwner() {
                return owner;
            }
        });
        try {
            check.run();
        } finally {
            KeyboardFocusManager.setCurrentKeyboardFocusManager(null);
        }
    }

    /**
     * In a narrow window the table that comes has the cell of the one that goes, but need not show it: the first L only
     * brings it in sight.
     */
    @Test
    void lOnACellThatCameOutOfSight() throws Exception, IniParsingException {
        inBothThemes((view, fake, clock) -> {
            view.keyboardTo = grid -> { };
            JTable rear = sideways(view).table;
            rear.changeSelection(1, 1, false, false);
            press(rear, "END");
            withKeyboardAt(rear, () -> {
                view.cylinders[FRONT].doClick();
                VeTableViewTest.layout(view);
                VeTableViewTest.layout(view);
            });
            VeCellGrid front = view.grids.get(FRONT);
            assertEquals("1/5", at(front.table));
            assertEquals(0, front.table.getVisibleRect().x);
            assertFalse(front.shownWhole(5), "nobody sees it");
            press(front.table, "L");
            assertEquals(0, locked(fake.tunes.get(FRONT)));
            assertTrue(front.shownWhole(5));
            press(front.table, "L");
            assertTrue(fake.tunes.get(FRONT).isLocked(2, 4));
            assertEquals(1, locked(fake.tunes.get(FRONT)));
        });
    }

    /** The view followed the engine to the other end: L brings the cell back for a while, as an arrow does. */
    @Test
    void lOnACellTheEngineLeftOutOfSight() throws Exception, IniParsingException {
        inBothThemes((view, fake, clock) -> {
            JTable table = lowView(view).table;
            VeAutotune rear = fake.tunes.get(REAR);
            table.changeSelection(0, 2, false, false);
            Rectangle selected = table.getCellRect(0, 2, true);
            for (boolean locks : new boolean[]{true, false}) {
                clock.now += VeCellGrid.HAND_SCROLL_MILLIS;
                view.setPoints(frame(METRIC, 2000, 30, 1.0, 1.0));
                assertFalse(table.getVisibleRect().intersects(selected));
                press(table, "L");
                assertEquals(!locks, rear.isLocked(3, 1), "nobody saw it");
                assertEquals("0/2", at(table));
                clock.now += VeCellGrid.HAND_SCROLL_MILLIS - 1;
                view.setPoints(frame(METRIC, 2000, 31, 1.0, 1.0));
                assertTrue(table.getVisibleRect().contains(selected), "it stays for a while");
                press(table, "L");
                assertEquals(locks, rear.isLocked(3, 1));
            }
            assertEquals(0, locked(rear));

            // With Ctrl+A some selected cell is in sight wherever the view is; the button locks without a look.
            clock.now += VeCellGrid.HAND_SCROLL_MILLIS;
            view.setPoints(frame(METRIC, 2000, 30, 1.0, 1.0));
            assertFalse(table.getVisibleRect().intersects(selected));
            view.lockButton.doClick();
            assertTrue(rear.isLocked(3, 1));
            assertFalse(table.getVisibleRect().intersects(selected));
            press(table, "ctrl A");
            press(table, "L");
            assertEquals(20, locked(rear));
        });
    }

    /** A second Ctrl+click took the cell out of the selection and left the frame on it: L brings a selected one. */
    @Test
    void lWithTheFrameOffTheSelection() throws Exception, IniParsingException {
        inBothThemes((view, fake, clock) -> {
            JTable table = sideways(view).table;
            JViewport port = (JViewport) table.getParent();
            table.changeSelection(1, 1, false, false);
            table.changeSelection(2, 5, true, false);
            table.changeSelection(2, 5, true, false);
            assertEquals("2/5", at(table));
            assertFalse(table.isCellSelected(2, 5));
            assertEquals(1, view.grids.get(REAR).selectedCells().size());
            port.setViewPosition(new Point(table.getWidth() - port.getWidth(), 0));
            press(table, "L");
            assertEquals(0, locked(fake.tunes.get(REAR)));
            assertTrue(view.grids.get(REAR).shownWhole(1));
            assertEquals("2/5", at(table));
            press(table, "L");
            assertTrue(fake.tunes.get(REAR).isLocked(2, 0));
            assertEquals(1, locked(fake.tunes.get(REAR)));
        });
    }

    /** A cell cut at the edge of the view, or by the load axis, is in sight as long as its middle is. */
    @Test
    void lOnACellPartlyOutOfSight() throws Exception, IniParsingException {
        inBothThemes((view, fake, clock) -> {
            JTable table = sideways(view).table;
            VeAutotune rear = fake.tunes.get(REAR);
            JViewport port = (JViewport) table.getParent();
            int axis = table.getColumnModel().getColumn(0).getWidth();
            for (int column : new int[]{1, 5}) {
                table.changeSelection(1, column, false, false);
                Rectangle cell = table.getCellRect(1, column, true);
                for (int third = 1; third <= 2; third++) {
                    String at = "column " + column + ", " + third + "/3 out of sight";
                    int out = cell.width * third / 3;
                    int x = column == 1 ? cell.x - axis + out : cell.x + cell.width - port.getWidth() - out;
                    int before = locked(rear);
                    port.setViewPosition(new Point(x, 0));
                    assertEquals(x, table.getVisibleRect().x, at);
                    press(table, "L");
                    assertEquals(third == 1, locked(rear) != before, at);
                    assertEquals(third == 1, table.getVisibleRect().x == x, at);
                }
            }
        });
    }

    /** In a small window the To do view has another table; Rear and Front are two tables in every window. */
    @Test
    void theTableThatComesHasTheKeyboardOfTheOneThatGoes() throws Exception, IniParsingException {
        inBothThemes((view, fake, clock) -> {
            List<String> given = new ArrayList<>();
            view.keyboardTo = grid -> given.add(grid.name);
            view.cylinders[BOTH].doClick();
            roomForOne(view);
            VeCellGrid rear = view.grids.get(REAR);
            VeCellGrid front = view.grids.get(FRONT);
            JTable joint = view.joint.table;
            rear.table.changeSelection(1, 3, false, false);
            withKeyboardAt(rear.table, () -> view.views.get(VeTableCells.View.TODO).doClick());
            assertTrue(view.showsJoint());
            assertEquals(Collections.singletonList("Rear and Front"), given);
            assertEquals("1/3", at(joint), "the arrows go on from the same cell");
            assertEquals(1, view.joint.selectedCells().size());
            assertFalse(view.lockButton.isEnabled());
            press(joint, "RIGHT");
            press(joint, "L");
            assertEquals("1/4", at(joint));

            withKeyboardAt(joint, () -> view.views.get(VeTableCells.View.VE).doClick());
            assertEquals(Arrays.asList("Rear and Front", "Rear"), given);
            assertEquals("1/3", at(rear.table), "its own cell is still selected");
            assertEquals(0, locked(fake.tunes.get(REAR)) + locked(fake.tunes.get(FRONT)));

            withKeyboardAt(rear.table, () -> {
                view.cylinders[FRONT].doClick();
                roomForOne(view);
            });
            assertEquals(Arrays.asList("Rear and Front", "Rear", "Front"), given);
            assertEquals("1/3", at(front.table));
            press(front.table, "L");
            assertEquals(0, locked(fake.tunes.get(REAR)));
            assertTrue(fake.tunes.get(FRONT).isLocked(2, 2), "the cell with the frame, in the table that shows");

            // No table had it, or the table that has it stays: nobody takes it from where it is.
            view.cylinders[REAR].doClick();
            roomForOne(view);
            withKeyboardAt(rear.table, () -> view.views.get(VeTableCells.View.DATA).doClick());
            withKeyboardAt(view.lockButton, () -> {
                view.cylinders[FRONT].doClick();
                roomForOne(view);
            });
            VeTableViewTest.area(view, 2 * rear.readable().width + GAP, rear.readable().height);
            withKeyboardAt(front.table, () -> {
                view.cylinders[BOTH].doClick();
                VeTableViewTest.area(view, 2 * rear.readable().width + GAP, rear.readable().height);
            });
            assertTrue(view.sideBySide());
            assertEquals(3, given.size(), given.toString());
        });
    }

    /** The selected cell that goes along is no move by hand: the view does not wait for five seconds. */
    @Test
    void theTableThatComesFollowsTheEngineAtOnce() throws Exception, IniParsingException {
        inBothThemes((view, fake, clock) -> {
            view.cylinders[BOTH].doClick();
            VeCellGrid rear = view.grids.get(REAR);
            view.setSize(rear.readable().width, view.heightFor(2));
            VeTableViewTest.layout(view);
            rear.table.changeSelection(0, 2, false, false);
            view.keyboardTo = grid -> { };
            withKeyboardAt(rear.table, () -> view.views.get(VeTableCells.View.TODO).doClick());
            VeTableViewTest.layout(view);
            assertTrue(view.showsJoint());
            JTable joint = view.joint.table;
            assertEquals("0/2", at(joint));
            Rectangle running = joint.getCellRect(3, 2, true);
            assertFalse(joint.getVisibleRect().contains(running), joint.getVisibleRect() + " " + running);
            view.setPoints(frame(METRIC, 2000, 30, 1.0, 1.0));
            assertTrue(joint.getVisibleRect().contains(running), joint.getVisibleRect() + " " + running);
        });
    }

    /** Every key that moves, also with Shift and Ctrl, in both tables and the joint one, while live tuning runs. */
    @Test
    void noKeyThatMovesWritesLocksOrStops() throws Exception, IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.ini();
        VeTestFonts.inTheConsole(() -> {
            VeAutotuneLivePaneTest.Rig rig = new VeAutotuneLivePaneTest.Rig(ini, VeAutotuneTestModel.image(METRIC),
                null);
            Map<String, Double> lean = frame(METRIC, 2000, 50, 1.08, 1.08);
            rig.frames(lean, 1);
            rig.pane.start.doClick();
            VeTableView view = rig.pane.tableView;
            VeCellGrid rear = view.grids.get(REAR);
            rear.table.changeSelection(1, 3, false, false);
            rig.frames(lean, 12);
            assertTrue(rig.ecu.edits > 0, "live tuning wrote");
            assertSame(rear, view.grids.get(REAR), "its own writes make no new tables");
            assertEquals("1/3", at(rear.table), "nor do they move the cell");
            int edits = rig.ecu.edits;
            byte[] working = rig.ecu.working.getContent().clone();
            byte[] ram = rig.ecu.ram.getContent().clone();
            for (VeCellGrid grid : new VeCellGrid[]{rear, view.grids.get(FRONT), view.joint}) {
                for (String with : new String[]{"", "shift ", "ctrl ", "shift ctrl "}) {
                    for (String key : MOVES) {
                        assertTrue(press(grid.table, with + key), with + key);
                    }
                }
                // No number is typed into this table.
                withKeyboardAt(grid.table, () -> {
                    SwingUtilities.processKeyBindings(new KeyEvent(grid.table, KeyEvent.KEY_PRESSED, 0, 0,
                        KeyEvent.VK_5, '5'));
                    SwingUtilities.processKeyBindings(new KeyEvent(grid.table, KeyEvent.KEY_TYPED, 0, 0,
                        KeyEvent.VK_UNDEFINED, '5'));
                    press(grid.table, "F2");
                    press(grid.table, "DELETE");
                });
                assertFalse(grid.table.isEditing());
            }
            rig.pane.refresh();
            assertTrue(rig.pane.liveActive());
            assertEquals(edits, rig.ecu.edits);
            assertArrayEquals(working, rig.ecu.working.getContent());
            assertArrayEquals(ram, rig.ecu.ram.getContent());
            for (VeAutotune tune : rig.pane.tunesForUnitTest()) {
                assertEquals(0, locked(tune));
            }
        });
    }
}
