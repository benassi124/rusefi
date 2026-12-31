package com.rusefi.ui.widgets.tune;

import com.rusefi.ini.reader.IniParsingException;
import com.rusefi.ui.widgets.tune.VeTableCells.View;
import org.junit.jupiter.api.Test;

import javax.swing.*;
import javax.swing.plaf.FontUIResource;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;

import static com.rusefi.ui.widgets.tune.VeTrimRide.REAR;
import static org.junit.jupiter.api.Assertions.*;

/**
 * [tag:ve_line_font] The line under the cell is bold where it fits, else smaller and plain, else without its last part.
 * The numbers in it change many times a minute, so it goes by the widest they can get: at each size of the column a
 * line keeps its font and its parts while only its numbers change.
 */
class VeLineFontTest {
    /** The trims a done cell's line names, in percent; 0 for none. */
    private static final double[] TRIMS = {0, -8, 8, -3.4, -12};
    /** The target the AFR error view's bracket counts from: AFR, lambda, and 0 for the VE view, which has none. */
    private static final double[] TARGETS = {0, 14, 1};

    /** A done cell's line at this average, + for lean. */
    private static String done(double average, double trim, double target) {
        return "Average " + off(average) + " · band ± 2 %" + bracket(average, target) + trim(trim);
    }

    private static String off(double percent) {
        return Math.abs(percent) < 0.05 ? "on target"
            : String.format(Locale.ROOT, "%.1f %% %s", Math.abs(percent), percent < 0 ? "rich" : "lean");
    }

    private static String bracket(double percent, double target) {
        return target == 0 ? "" : " · " + VeTableCells.afrText(percent, target);
    }

    private static String trim(double percent) {
        return percent == 0 ? "" : " · ECU trim " + (percent < 0 ? "-" : "+") + VeTableCells.amount(percent) + " %";
    }

    /** Every line a done cell shows while its average wanders over its whole band. */
    private static List<String> doneLines(double trim, double target) {
        List<String> lines = new ArrayList<>();
        for (int tenths = -19; tenths <= 19; tenths++) {
            lines.add(done(tenths / 10.0, trim, target));
        }
        return lines;
    }

    /** The other lines with moving numbers, each as they change; between less and more fuel stand other words. */
    private static Map<String, List<String>> otherLines(double target) {
        Map<String, List<String>> lines = new LinkedHashMap<>();
        for (int sign : new int[]{-1, 1}) {
            String which = (sign < 0 ? "less" : "more") + " fuel, target " + target;
            for (int tenths = 5; tenths < 99; tenths += 3) {
                double percent = sign * tenths / 10.0;
                lines.computeIfAbsent("Wants, " + which, key -> new ArrayList<>()).add(String.format(Locale.ROOT,
                    "Wants %+.1f %% · data %d %%", percent, 10 + tenths % 90) + bracket(percent, target));
                lines.computeIfAbsent("Measured, " + which, key -> new ArrayList<>()).add(String.format(Locale.ROOT,
                    "Measured %+.1f %% · more data first", percent) + bracket(percent, target));
            }
        }
        for (int data = 10; data < 100; data++) {
            lines.computeIfAbsent("Collecting, target " + target, key -> new ArrayList<>()).add("Collecting · data "
                + data + " %" + bracket((data % 19 - 9) / 3.0, target));
        }
        return lines;
    }

    /** A locked cell's line as its reading wanders, in every form with a VE that would fit. */
    private static Map<String, List<String>> lockedLines() {
        Map<String, List<String>> lines = new LinkedHashMap<>();
        for (double trim : new double[]{0, -8}) {
            for (boolean loop : new boolean[]{false, true}) {
                for (String held : new String[]{"", ", now 60.0"}) {
                    List<String> same = lines.computeIfAbsent("Locked, trim " + trim + ", closed loop " + loop + held,
                        key -> new ArrayList<>());
                    for (int tenths = -98; tenths <= 98; tenths += 3) {
                        String reads = off(tenths / 10.0);
                        same.add((loop ? VeTableCells.capital(reads) + " without closed loop" : "Reads " + reads)
                            + String.format(Locale.ROOT, " · VE %.1f would fit", 60 + 0.06 * tenths) + held
                            + trim(trim));
                    }
                    if (held.isEmpty()) {
                        same.add((loop ? "On target without closed loop" : "Reads on target") + " · this VE fits"
                            + trim(trim));
                    }
                }
            }
        }
        return lines;
    }

    private static VeCellAim aim() {
        return VeCellAim.of(VeCellAim.Axis.rpm(new Double[]{1000.0, 1500.0, 2000.0, 2500.0}, 4),
            VeCellAim.Axis.load(new Double[]{30.0, 40.0, 50.0}, 3, "kPa", 1), 1650, 37);
    }

    /** The column's cell box on a pane so high that the column is this many tenths larger. */
    private static VeCellTarget box(int tenths) {
        VeCockpit column = new VeCockpit(new VeStatusStrip());
        column.cylinders.setRows(Arrays.asList("Front", "Rear"));
        show(column.target, "Wants +1.0 %", false);
        column.setWide(true);
        float unit = VeCellTarget.unit();
        int height = Math.round((VeCockpit.GROWS_FROM + VeCockpit.GROWN_STEP * tenths) * unit);
        column.growFor(Math.round(1904 * unit), height, wide -> true);
        assertEquals(1 + tenths / 10f, column.grown(), 0.001);
        column.setSize(column.columnWidth(), height);
        column.doLayout();
        assertTrue(column.target.getWidth() > 0 && column.target.getHeight() > 0);
        return column.target;
    }

    /** @param other the line speaks of the other cylinder's cell */
    private static void show(VeCellTarget box, String line, boolean other) {
        VeCellTarget.Target target = new VeCellTarget.Target(other ? "Rear" : "", aim(), "+1.0", null, VeCockpit.DONE,
            VeStatus.Level.WORKING, line);
        box.show(!other ? target : target.forBoth(new VeBothCells.Words("Rear done, Front not done", "Front not done",
            VeStatus.Level.IDLE, line), "Front"));
    }

    private static Graphics2D paint(VeCellTarget box) {
        Graphics2D g = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB).createGraphics();
        box.paint(g);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        return g;
    }

    /** The font and the parts of the line as painted last, without its numbers and what stands for them. */
    private static String look(VeCellTarget box) {
        assertEquals(1, box.detailTextsForUnitTest().size());
        assertEquals(1, box.detailFontsForUnitTest().size());
        Font font = box.detailFontsForUnitTest().get(0);
        return (font.isBold() ? "bold " : "plain ") + font.getSize2D() + ": " + box.detailTextsForUnitTest().get(0)
            .replaceAll("(?i)on target", "0.0 % off").replaceAll("rich|lean", "off").replaceAll("[+-]?[0-9]+", "0")
            .replace("this VE fits", "VE 0.0 would fit");
    }

    /** One font and the same parts for all of these lines, at each size of the column. */
    private static void assertSteady(String what, Collection<String> lines, boolean other) {
        for (int tenths = 0; tenths <= VeCockpit.GROWN_MOST; tenths++) {
            VeCellTarget box = box(tenths);
            Set<String> looks = new TreeSet<>();
            for (String line : lines) {
                show(box, line, other);
                paint(box).dispose();
                looks.add(look(box));
            }
            assertEquals(1, looks.size(), what + ", " + box.getWidth() + " px at 1." + tenths + ": " + looks);
        }
    }

    /** In the machine's own look, and in the console's with its own font and with those the tab is read in. */
    private static void inEachFont(Consumer<String> check) throws Exception {
        SwingUtilities.invokeAndWait(() -> check.accept("the machine's look, "));
        VeTestFonts.inTheConsole(() -> {
            check.accept("the console's font, ");
            for (String family : new String[]{"Open Sans", "Segoe UI", "DejaVu Sans"}) {
                for (int size : new int[]{12, 15}) {
                    if (VeTestFonts.installed(family)) {
                        Object own = UIManager.put("defaultFont",
                            new FontUIResource(new Font(family, Font.PLAIN, size)));
                        try {
                            assertEquals(family, VeStatusStrip.Row.base().getFamily());
                            check.accept(family + " " + size + ", ");
                        } finally {
                            UIManager.put("defaultFont", own);
                        }
                    }
                }
            }
        });
    }

    /** With and without a trim, in the VE view and in the AFR error view. */
    @Test
    void aDoneCellsLineKeepsItsFontWhileTheAverageWanders() throws Exception {
        inEachFont(font -> {
            for (double trim : TRIMS) {
                for (double target : TARGETS) {
                    assertSteady(font + "trim " + trim + ", target " + target, doneLines(trim, target), false);
                }
            }
        });
    }

    @Test
    void theOtherLinesKeepTheirFontWhileTheirNumbersChange() throws Exception {
        inEachFont(font -> {
            for (double target : TARGETS) {
                otherLines(target).forEach((what, lines) -> assertSteady(font + what, lines, false));
            }
            lockedLines().forEach((what, lines) -> assertSteady(font + what, lines, false));
            otherLines(0).forEach((what, lines) -> assertSteady(font + "other cylinder, " + what, lines, true));
        });
    }

    /** Every digit of one width, so that the widest a line is measured as is one that comes. */
    private static boolean evenDigits(FontMetrics metrics) {
        for (char digit = '1'; digit <= '9'; digit++) {
            if (metrics.charWidth(digit) != metrics.charWidth('0')) {
                return false;
            }
        }
        return true;
    }

    /** No line gets small without need: it is bold wherever the widest that comes of it fits. */
    @Test
    void theLineIsBoldWhereverItStaysInTheBox() throws Exception {
        Set<Boolean> seen = new TreeSet<>();
        inEachFont(font -> {
            Map<String, List<String>> all = lockedLines();
            all.putAll(otherLines(0));
            for (double trim : TRIMS) {
                for (double target : TARGETS) {
                    all.put("trim " + trim + ", target " + target, doneLines(trim, target));
                }
            }
            all.forEach((what, lines) -> {
                for (int tenths = 0; tenths <= VeCockpit.GROWN_MOST; tenths++) {
                    VeCellTarget box = box(tenths);
                    Font bold = VeCellTarget.derived(VeCellTarget.derived(box.grownFont(), Font.PLAIN,
                        box.grownFont().getSize2D() * VeCellTarget.LINE_SCALE), Font.BOLD);
                    int widest = 0;
                    for (String line : lines) {
                        show(box, line, false);
                        Graphics2D g = paint(box);
                        FontMetrics metrics = g.getFontMetrics(bold);
                        g.dispose();
                        if (!evenDigits(metrics)) {
                            return;
                        }
                        widest = Math.max(widest, metrics.stringWidth(box.detailTextsForUnitTest().get(0)));
                    }
                    boolean fits = widest <= box.getWidth() - box.getInsets().left - box.getInsets().right;
                    assertEquals(fits, box.detailFontsForUnitTest().get(0).isBold(), font + what + ", " + box.getWidth()
                        + " px, " + widest + " needed");
                    seen.add(fits);
                }
            });
        });
        assertTrue(seen.isEmpty() || seen.size() == 2, "bold and small lines were seen: " + seen);
    }

    /** The real pane on a point held on a done cell, whose lines are the ones the tests above paint. */
    @Test
    void thePanesOwnBoxKeepsTheFont() throws Exception, IniParsingException {
        for (View view : new View[]{View.VE, View.ERROR}) {
            VeTrimRide.on(-8, 2, ride -> {
                VeAutotunePane pane = ride.rig.pane;
                pane.tableView.setView(view);
                pane.tableView.cylinders[REAR].doClick();
                pane.tableView.extraColumnsForUnitTest = 24 - VeTrimRide.COLS;
                List<String> known = doneLines(-8, view == View.VE ? 0 : 1);
                ride.start();
                ride.hold(1, 1, 20);
                for (int[] size : new int[][]{{1350, 643}, {1904, 955}}) {
                    pane.setSize(Math.round(size[0] * VeCellTarget.unit()), Math.round(size[1] * VeCellTarget.unit()));
                    for (int pass = 0; pass < 3; pass++) {
                        VeTableViewTest.layout(pane);
                    }
                    Set<String> looks = new TreeSet<>();
                    Set<String> lines = new LinkedHashSet<>();
                    VeCellTarget box = pane.cockpit.target;
                    for (int i = 0; i < 600; i++) {
                        ride.reads = i < 300 ? 0.985 : 1.015;
                        ride.hold(1, 1, 0.2);
                        pane.showCockpit();
                        assertEquals(1, box.targets().size());
                        lines.add(box.targets().get(0).detail);
                        paint(box).dispose();
                        looks.add(look(box));
                    }
                    String at = view + ", pane " + size[0] + ": ";
                    assertTrue(known.containsAll(lines), at + lines);
                    assertTrue(lines.size() > 4 && lines.contains(done(0, -8, view == View.VE ? 0 : 1)), at + lines);
                    assertEquals(1, looks.size(), at + looks);
                }
            });
        }
    }
}
