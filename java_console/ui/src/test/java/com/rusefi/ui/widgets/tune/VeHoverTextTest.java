package com.rusefi.ui.widgets.tune;

import com.opensr5.ini.IniFileModel;
import com.rusefi.core.preferences.storage.Node;
import com.rusefi.ini.reader.IniParsingException;
import org.junit.jupiter.api.Test;

import javax.swing.JComponent;
import javax.swing.JTable;
import javax.swing.JToolTip;
import javax.swing.UIManager;
import javax.swing.plaf.FontUIResource;
import javax.swing.plaf.basic.BasicHTML;
import javax.swing.text.BadLocationException;
import javax.swing.text.Document;
import javax.swing.text.View;
import java.awt.Component;
import java.awt.Container;
import java.awt.Font;
import java.awt.Rectangle;
import java.awt.event.MouseEvent;
import java.util.Collections;
import java.util.Set;
import java.util.TreeSet;

import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.frame;
import static org.junit.jupiter.api.Assertions.*;

/** The hover text of a VE table's cell: whole on a laptop's screen, however long its sentences are. */
class VeHoverTextTest {
    private static final int BOTH = 2;

    private static JToolTip shown(String html) {
        JToolTip tip = new JToolTip();
        tip.setTipText(html);
        return tip;
    }

    /** The words on the screen, with one space between any two. */
    static String read(String html) {
        Document document = ((View) shown(html).getClientProperty(BasicHTML.propertyKey)).getDocument();
        try {
            return words(document.getText(0, document.getLength()));
        } catch (BadLocationException e) {
            throw new AssertionError(e);
        }
    }

    private static String words(String text) {
        return text.replace('\u00a0', ' ').replaceAll("\\s+", " ").trim();
    }

    private static String tip(VeCellGrid grid, int shownRow, int column) {
        Rectangle at = grid.table.getCellRect(shownRow, column, true);
        JTable table = grid.table;
        return table.getToolTipText(new MouseEvent(table, MouseEvent.MOUSE_MOVED, 0, 0, at.x + 2, at.y + 2, 0, false));
    }

    /**
     * The tip says every word of the cell, no wider than about 520 pixels at 100 %, and only as wide as its longest
     * line where that is less.
     * @return the width it would have on one line each
     */
    private static int assertReadable(VeCellGrid grid, int shownRow, int column) {
        String tip = tip(grid, shownRow, column);
        String text = grid.describe(shownRow, column, "\n");
        assertEquals(words(text), read(tip));
        int most = Math.round(560 * VeCellTarget.unit());
        int width = shown(tip).getPreferredSize().width;
        assertTrue(width <= most, width + " of " + most + ": " + text);
        int natural = shown("<html>" + text.replace("<", "&lt;").replace("\n", "<br>") + "</html>")
            .getPreferredSize().width;
        // A little below 520, where the font's own rounding can go either way.
        int narrow = Math.round(500 * VeCellTarget.unit());
        if (natural < narrow) {
            assertEquals(natural, width, 2, "no wider than its words: " + text);
        } else {
            assertTrue(width >= narrow, width + ": " + text);
        }
        return natural;
    }

    /** Through a session until a cell reaches its limit, whose sentence is the longest; also at 150 %. */
    @Test
    void noHoverTextRunsOffALaptopScreen() throws Exception, IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.ini();
        VeTestFonts.inTheConsole(() -> {
            Font own = UIManager.getFont("Label.font");
            for (float scale : new float[]{1, 1.5f}) {
                Object before = UIManager.put("defaultFont", new FontUIResource(own.deriveFont(own.getSize2D() * scale)));
                try {
                    assertEquals(own.getSize2D() * scale, UIManager.getFont("ToolTip.font").getSize2D(), 1.01 * scale);
                    session(ini);
                } finally {
                    UIManager.put("defaultFont", before);
                }
            }
        });
    }

    /** Every other hover text of the tab: a long one wraps, on each part of it and in each state. */
    @Test
    void noOtherHoverTextIsOneLongLine() throws Exception, IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.ini();
        VeTestFonts.inTheConsole(() -> {
            Node settings = new Node();
            VeLimits.DEFAULTS.withDoneWithin(5).save(settings);
            VeAutotuneLivePaneTest.Rig rig = new VeAutotuneLivePaneTest.Rig(ini, VeAutotuneTestModel.image(true),
                null, settings);
            VeTableView view = rig.pane.tableView;
            Set<String> lines = new TreeSet<>();
            Set<String> wrapped = new TreeSet<>();
            for (boolean live : new boolean[]{false, true}) {
                if (live) {
                    rig.pane.showFrame(frame(true, 2000, 50, 1, 1));
                    rig.pane.start.doClick();
                    assertTrue(rig.pane.liveActive(), rig.notes.toString());
                }
                for (int[] size : new int[][]{{2600, 1400}, {900, tooLowForBoth(rig, 900)}}) {
                    for (VeTableCells.View shown : VeTableCells.View.values()) {
                        rig.pane.setSize(size[0], size[1]);
                        view.cylinders[BOTH].setEnabled(true);
                        view.cylinders[BOTH].doClick();
                        view.views.get(shown).doClick();
                        VeTableViewTest.layout(rig.pane);
                        rig.pane.refresh();
                        view.refresh();
                        collect(rig.pane, lines, wrapped);
                    }
                }
            }
            view.cylinders[0].doClick();
            VeTableViewTest.layout(rig.pane);
            view.grids.get(0).table.changeSelection(1, 1, false, false);
            collect(rig.pane, lines, wrapped);
            assertEquals(Collections.emptySet(), lines);
            for (String words : new String[]{VeTableView.TOUCHED_TIP, VeTableView.CHANGED_TIP,
                VeTableView.RIDE_MORE_TIP, VeTableView.lockTip(),
                "Select cells in a table first. " + VeTableView.lockTip()}) {
                assertTrue(wrapped.contains(words(words)), words + " of " + wrapped);
            }
            assertTrue(wrapped.stream().anyMatch(words -> words.startsWith("Both tables do not fit readably here")),
                wrapped.toString());
        });
    }

    /** The greatest height up to 700 at which a pane this wide has no room for both tables, whatever the font. */
    private static int tooLowForBoth(VeAutotuneLivePaneTest.Rig rig, int width) {
        rig.pane.tableView.setView(VeTableCells.View.VE);
        for (int height = 700; height > 400; height -= 10) {
            rig.pane.setSize(width, height);
            VeTableViewTest.layout(rig.pane);
            if (!rig.pane.tableView.cylinders[BOTH].isEnabled()) {
                return height;
            }
        }
        throw new AssertionError("both tables fit at every height");
    }

    /** The plain hover texts longer than a wrapped one is wide, and the words of the wrapped ones. */
    private static void collect(Component part, Set<String> lines, Set<String> wrapped) {
        String tip = part instanceof JComponent ? ((JComponent) part).getToolTipText() : null;
        if (tip != null && tip.startsWith("<html>")) {
            wrapped.add(read(tip));
            assertTrue(shown(tip).getPreferredSize().width <= 750 * VeCellTarget.unit(), tip);
        } else if (tip != null && tip.length() > 120) {
            lines.add(tip);
        }
        if (part instanceof Container) {
            for (Component child : ((Container) part).getComponents()) {
                collect(child, lines, wrapped);
            }
        }
    }

    private static void session(IniFileModel ini) {
        VeAutotuneLivePaneTest.Rig rig = new VeAutotuneLivePaneTest.Rig(ini, VeAutotuneTestModel.image(true), null,
            new Node());
        VeTableView view = rig.pane.tableView;
        view.cylinders[BOTH].doClick();
        view.setView(VeTableCells.View.TODO);
        rig.frames(frame(true, 2000, 50, 1, 1), 1);
        rig.pane.start.doClick();
        assertTrue(rig.pane.liveActive(), rig.notes.toString());
        int widest = 0;
        int narrowest = Integer.MAX_VALUE;
        for (int i = 0; i < 30; i++) {
            rig.frames(frame(true, 2000, 50, 1.35, 1.14), 0.4);
            view.cells().invalidate();
            rig.pane.refresh();
            for (VeCellGrid grid : new VeCellGrid[]{view.grids.get(0), view.grids.get(1), view.joint}) {
                grid.table.setSize(grid.table.getPreferredSize());
                grid.table.doLayout();
                for (int[] cell : new int[][]{{2, 2}, {0, 1}, {2, 0}}) {
                    int width = assertReadable(grid, cell[0], cell[1]);
                    widest = Math.max(widest, width);
                    narrowest = Math.min(narrowest, width);
                }
            }
        }
        assertTrue(widest > 1366 * VeCellTarget.unit(), "a sentence longer than the screen was seen: " + widest);
        assertTrue(narrowest < 150 * VeCellTarget.unit(), "and a short one: " + narrowest);
    }

    /** A reading at the edge of what is measured has "<" before its number: it is read, not taken for a tag. */
    @Test
    void signsAreReadAsTheyAre() throws Exception {
        VeTestFonts.inTheConsole(() -> {
            VeTableViewTest.Fake fake;
            try {
                fake = new VeTableViewTest.Fake();
            } catch (IniParsingException e) {
                throw new AssertionError(e);
            }
            VeAutotune rear = fake.tunes.get(0);
            for (int i = 0; i < VeAutotuneTestModel.FULL_FRAMES; i++) {
                rear.sample(frame(true, 2000, 50, 0.6, 1), true);
            }
            VeTableView view = VeTableViewTest.view(fake, new Node(), new VeTableViewTest.Clock());
            VeTableViewTest.layout(view);
            VeCellGrid grid = view.grids.get(0);
            grid.table.setSize(grid.table.getPreferredSize());
            grid.table.doLayout();
            String text = grid.describe(2, 2, "\n");
            assertTrue(text.contains("(<-"), text);
            assertReadable(grid, 2, 2);
            assertTrue(read(tip(grid, 2, 2)).contains("(<-"), read(tip(grid, 2, 2)));
        });
    }
}
