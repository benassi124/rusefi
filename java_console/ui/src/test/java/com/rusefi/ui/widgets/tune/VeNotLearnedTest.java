package com.rusefi.ui.widgets.tune;

import com.opensr5.ConfigurationImage;
import com.opensr5.ini.DialogModel;
import com.opensr5.ini.GroupMenuModel;
import com.opensr5.ini.IniFileMetaInfoImpl;
import com.opensr5.ini.IniFileModel;
import com.opensr5.ini.MenuItem;
import com.opensr5.ini.MenuModel;
import com.opensr5.ini.RawIniFile;
import com.opensr5.ini.SubMenuModel;
import com.rusefi.core.preferences.storage.Node;
import com.rusefi.ini.reader.IniFileReaderUtil;
import com.rusefi.ini.reader.IniParsingException;
import org.junit.jupiter.api.Test;

import java.awt.*;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;

import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.frame;
import static org.junit.jupiter.api.Assertions.*;

/** [tag:ve_not_learned_note] A VE table that cannot be learned: the screen says why and what to do about it. */
class VeNotLearnedTest {
    private static final boolean METRIC = true;
    private static final int REAR = 0;
    private static final int FRONT = 1;
    private static final String BANK = "Front VE Table is not learned: cylinder 2 is on fuel bank 1, but the table "
        + "follows wideband 2. To fix it: stop live tuning and the engine, make sure wideband 2 is in cylinder 2's "
        + "exhaust, set cylinder 2 to bank 2 in Tuning (Fuel, \"Cylinder bank selection\"), press Burn to ECU. Old "
        + "bank 2 trims can then act on this cylinder, so load it gently at first and watch its AFR. If you have no "
        + "wideband 2, leave it: the cylinder cannot be learned.";
    private static final String UNITS = "%s VE Table is not learned: the load was outside the table for at least half "
        + "of the run, so load reading and table may use different units. Hold a load inside the table for a few "
        + "seconds while live tuning or Preview only runs, and it learns again. If it does not: stop live tuning and "
        + "the engine, then check \"Override VE table load axis\" on the VE table page in Tuning. If that is right, "
        + "press Reset data.";
    private static final String REFUSED =
        "No VE table can be learned with this tune. Press Details to see why and what to do.";

    private interface OnRig {
        void run(VeAutotuneLivePaneTest.Rig rig);
    }

    private static void onRig(IniFileModel ini, ConfigurationImage image, OnRig test) throws Exception {
        onRig(ini, image, 12, test);
    }

    private static void onRig(IniFileModel ini, ConfigurationImage image, int font, OnRig test) throws Exception {
        VeTestFonts.inTheConsole(false, font, () -> test.run(rig(ini, image)));
    }

    private static VeAutotuneLivePaneTest.Rig rig(IniFileModel ini, ConfigurationImage image) {
        VeAutotuneLivePaneTest.Rig rig = new VeAutotuneLivePaneTest.Rig(ini, image, null, new Node());
        rig.pane.liveChooser = VeLiveWindow.EVERY_TABLE;
        rig.pane.statusClock = () -> rig.time;
        return rig;
    }

    /** @param banks per cylinder its fuel bank, 1 or 2 */
    private static ConfigurationImage banks(int... banks) {
        ConfigurationImage image = VeAutotuneTestModel.image(METRIC);
        setBanks(image, banks);
        return image;
    }

    private static void setBanks(ConfigurationImage image, int... banks) {
        for (int cylinder = 0; cylinder < banks.length; cylinder++) {
            image.getContent()[141 + cylinder] = (byte) (banks[cylinder] - 1);
        }
    }

    private static Map<String, Double> lean() {
        return frame(METRIC, 2000, 50, 1.08, 1.08);
    }

    /** Far above the table's highest load. */
    private static Map<String, Double> offTheTable() {
        return frame(METRIC, 2000, 400, 1.0, 1.0);
    }

    private static void show(VeAutotuneLivePaneTest.Rig rig, Map<String, Double> frame, double seconds) {
        rig.frames(frame, seconds);
        rig.pane.showStatus();
    }

    private static String note(VeAutotuneLivePaneTest.Rig rig) {
        return rig.pane.notLearnedArea.text();
    }

    private static void unitsStop(VeAutotuneLivePaneTest.Rig rig, boolean stopped) {
        rig.pane.tunesForUnitTest().forEach(tune -> tune.unitsMismatch = stopped);
    }

    /** The tuner sets this in Tuning, and the tab hears of it. */
    private static void set(VeAutotuneLivePaneTest.Rig rig, Consumer<ConfigurationImage> setting) {
        assertTrue(rig.ecu.edit(setting));
        rig.pane.refresh();
    }

    private static double front(VeAutotuneLivePaneTest.Rig rig) {
        return new VeAutotune(rig.ini, rig.ecu.ram, rig.ini.getVeAnalyzeMaps().get(1)).ve.values[1][1];
    }

    /** The cylinder's card names the reason, and its hover text has what to do. */
    @Test
    void theCardNamesTheReason() throws Exception, IniParsingException {
        onRig(VeAutotuneTestModel.ini(), banks(1, 1), rig -> {
            show(rig, lean(), 1);
            VeStatus.Line front = rig.pane.cylinderLine(FRONT);
            assertEquals("not learned: cylinder is on another fuel bank", front.text);
            assertEquals(BANK, front.detail);
            assertEquals(VeStatus.Level.ACTION, front.level);
            assertNull(rig.pane.tunesForUnitTest().get(REAR).stopReason());
            assertFalse(rig.pane.cylinderLine(REAR).text.contains("not learned"));
            rig.pane.tunesForUnitTest().get(REAR).unitsMismatch = true;
            VeStatus.Line rear = rig.pane.cylinderLine(REAR);
            assertEquals("not learned: load was outside the table", rear.text);
            assertEquals(String.format(UNITS, "Rear"), rear.detail);
        });
        // Two maps for the rear table, then the front one with the correction of bank 1.
        onRig(VeAutotuneTestModel.oldMapsIni(true), VeAutotuneTestModel.image(METRIC), rig -> {
            show(rig, lean(), 1);
            int front = rig.pane.tunesForUnitTest().size() - 1;
            assertEquals(VeRejectReason.CHANNELS_UNMATCHED, rig.pane.tunesForUnitTest().get(front).reason);
            assertEquals("not learned: wideband and trims do not match", rig.pane.cylinderLine(front).text);
            assertEquals(rig.pane.tunesForUnitTest().get(front).stopMessage(), note(rig));
        });
    }

    /** What to do stands under the table before Start, in a preview, while live, and after Stop. */
    @Test
    void whatToDoStandsUnderTheTable() throws Exception, IniParsingException {
        onRig(VeAutotuneTestModel.ini(), banks(1, 1), rig -> {
            show(rig, lean(), 1);
            assertNoted(rig, "before Start");
            rig.pane.preview.doClick();
            show(rig, lean(), 1);
            assertNoted(rig, "in a preview");
            rig.pane.preview.doClick();
            double rear = rig.rear(1, 1);
            rig.pane.start.doClick();
            show(rig, lean(), 12);
            assertTrue(rig.pane.liveActive(), rig.notes.toString());
            assertNoted(rig, "live");
            assertTrue(rig.rear(1, 1) > rear, "the other table is tuned");
            assertEquals(VeAutotuneTestModel.FRONT_VE, front(rig), 1e-9, "this one is not written");
            rig.pane.start.doClick();
            show(rig, lean(), 1);
            assertFalse(rig.pane.liveActive());
            assertNoted(rig, "after Stop");
        });
    }

    private static void assertNoted(VeAutotuneLivePaneTest.Rig rig, String when) {
        assertEquals(BANK, note(rig), when);
        // In a space of its own: it takes no line from the messages above it.
        assertFalse(rig.pane.messageArea.text().contains("not learned"), when);
        assertTrue(rig.pane.detailsText().contains(BANK), when);
    }

    @Test
    void nothingStandsThereWhileEveryTableCanBeLearned() throws Exception, IniParsingException {
        onRig(VeAutotuneTestModel.ini(), VeAutotuneTestModel.image(METRIC), rig -> {
            show(rig, lean(), 1);
            assertEquals("", note(rig));
            size(rig.pane, 1350, 643);
            assertEquals(0, rig.pane.notLearnedArea.getHeight());
        });
    }

    @Test
    void everyTableHasItsOwnLines() throws Exception, IniParsingException {
        onRig(VeAutotuneTestModel.ini(), VeAutotuneTestModel.image(METRIC), rig -> {
            unitsStop(rig, true);
            show(rig, lean(), 0.1);
            assertEquals(String.format(UNITS, "Rear") + "\n\n" + String.format(UNITS, "Front"), note(rig));
        });
    }

    /** Half of the run off the table stops both tables; a load held on it while live lifts the stop. */
    @Test
    void aLoadInsideTheTableLiftsTheUnitsStop() throws Exception, IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.ini();
        onRig(ini, VeAutotuneTestModel.shapedVe(VeAutotuneTestModel.image(METRIC)), rig -> {
            size(rig.pane, 1350, 643);
            show(rig, offTheTable(), 0.5);
            rig.pane.start.doClick();
            show(rig, offTheTable(), 6);
            assertTrue(rig.pane.liveActive(), rig.notes.toString());
            assertTrue(note(rig).startsWith(String.format(UNITS, "Rear")), note(rig));
            size(rig.pane, 1350, 643);
            int height = rig.pane.notLearnedArea.getHeight();
            assertTrue(height > 0);
            // At 2000 rpm and 50 kPa the frame's VE is the table's own, and the cells around are not alike.
            show(rig, lean(), 3);
            assertEquals("", note(rig));
            assertFalse(rig.pane.cylinderLine(REAR).text.contains("not learned"));
            assertFalse(rig.pane.cylinderLine(FRONT).text.contains("not learned"));
            size(rig.pane, 1350, 643);
            assertEquals(height, rig.pane.notLearnedArea.getHeight(), "its room stays, so the table does not move");
        });
    }

    /** With nothing running, Start is refused; Preview only lifts the stop, and Start then works. */
    @Test
    void previewLiftsTheUnitsStopWhereStartIsRefused() throws Exception, IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.ini();
        onRig(ini, VeAutotuneTestModel.shapedVe(VeAutotuneTestModel.image(METRIC)), rig -> {
            unitsStop(rig, true);
            show(rig, lean(), 3);
            assertNotEquals("", note(rig), "nothing runs, so nothing is measured");
            rig.pane.start.doClick();
            assertFalse(rig.pane.liveActive());
            assertEquals(REFUSED, rig.notes.get(rig.notes.size() - 1));
            assertTrue(rig.pane.detailsText().contains(String.format(UNITS, "Front")), rig.pane.detailsText());
            rig.pane.preview.doClick();
            show(rig, lean(), 3);
            assertEquals("", note(rig));
            rig.pane.start.doClick();
            assertTrue(rig.pane.liveActive(), rig.notes.toString());
        });
    }

    /**
     * On a flat VE table a held load proves nothing. Stop, which burns, and then Reset data makes the table learn
     * again, and a changed load axis setting does too.
     */
    @Test
    void theOtherWaysOutOfTheUnitsStop() throws Exception, IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.ini();
        for (boolean setting : new boolean[]{false, true}) {
            onRig(ini, VeAutotuneTestModel.image(METRIC), rig -> {
                List<ConfigurationImage> burned = new ArrayList<>();
                rig.ecu.burner = burned::add;
                rig.pane.resetConfirm = (parent, text) -> true;
                show(rig, lean(), 1);
                rig.pane.start.doClick();
                show(rig, lean(), 12);
                double tuned = rig.rear(1, 1);
                assertTrue(tuned > VeAutotuneTestModel.REAR_VE);
                unitsStop(rig, true);
                show(rig, lean(), 3);
                assertNotEquals("", note(rig));
                rig.pane.start.doClick();
                show(rig, lean(), 1);
                assertFalse(burned.isEmpty(), "Stop burned what live tuning wrote");
                assertArrayEquals(rig.ecu.ram.getContent(), burned.get(burned.size() - 1).getContent());
                assertNotEquals("", note(rig));
                if (setting) {
                    set(rig, image -> image.getContent()[138] = 2);
                } else {
                    rig.pane.reset.doClick();
                }
                show(rig, lean(), 1);
                assertEquals("", note(rig));
                assertEquals(tuned, rig.rear(1, 1), 1e-9, "the VE stays as it was tuned");
                rig.pane.start.doClick();
                assertTrue(rig.pane.liveActive(), rig.notes.toString());
            });
        }
    }

    /** Stop, then the setting, as the note says: the note goes, and Start tunes both cylinders. */
    @Test
    void theBankSettingMakesTheTableLearn() throws Exception, IniParsingException {
        onRig(VeAutotuneTestModel.ini(), banks(1, 1), rig -> {
            show(rig, lean(), 1);
            rig.pane.start.doClick();
            show(rig, lean(), 2);
            rig.pane.start.doClick();
            show(rig, lean(), 1);
            size(rig.pane, 1350, 643);
            assertTrue(noteShows(rig.pane));
            set(rig, image -> setBanks(image, 1, 2));
            show(rig, lean(), 1);
            assertEquals("", note(rig));
            size(rig.pane, 1350, 643);
            assertEquals(0, rig.pane.notLearnedArea.getHeight(), "its lines go back to the table");
            rig.pane.start.doClick();
            assertTrue(rig.pane.liveActive(), rig.notes.toString());
            show(rig, lean(), 12);
            assertTrue(front(rig) > VeAutotuneTestModel.FRONT_VE, "tuned now");
        });
    }

    /** Set while live tuning runs, the table stays unwritten until the next Start, and the card says so. */
    @Test
    void theBankSettingWhileLiveWaitsForTheNextStart() throws Exception, IniParsingException {
        onRig(VeAutotuneTestModel.ini(), banks(1, 1), rig -> {
            show(rig, lean(), 1);
            rig.pane.start.doClick();
            show(rig, lean(), 2);
            set(rig, image -> setBanks(image, 1, 2));
            show(rig, lean(), 12);
            assertEquals("", note(rig));
            assertTrue(rig.pane.liveActive(), rig.notes.toString());
            assertEquals("not tuned in this session: Stop, then Start", rig.pane.cylinderLine(FRONT).text);
            assertEquals(VeAutotuneTestModel.FRONT_VE, front(rig), 1e-9, "not written");
        });
    }

    /** With one wideband the other cylinder's table waits for no sensor: the checks pass, and the card folds. */
    @Test
    void aMissingWidebandOfABlockedTableIsNoCheck() throws Exception, IniParsingException {
        Map<String, Double> one = frame(METRIC, 2000, 60, 1.0, 1.0);
        one.remove("lambdaValue2");
        one.remove("veAnalyzeAfrLambda2");
        one.remove("afr2GasolineScale");
        onRig(VeAutotuneTestModel.ini(), banks(1, 1), rig -> {
            show(rig, one, 6);
            String checks = rig.pane.introCard.textForUnitTest();
            assertTrue(checks.contains("Done: Wideband ready: Rear."), checks);
            assertTrue(rig.pane.introCard.isFolded(), checks);
            assertEquals(BANK, note(rig));
        });
        // The cylinder that can be learned is still asked for, by its name alone.
        Map<String, Double> none = new HashMap<>(one);
        none.remove("lambdaValue");
        none.remove("veAnalyzeAfrLambda1");
        none.remove("afrGasolineScale");
        onRig(VeAutotuneTestModel.ini(), banks(1, 1), rig -> {
            show(rig, none, 6);
            String checks = rig.pane.introCard.textForUnitTest();
            assertTrue(checks.contains("To do: Wideband not ready: Rear. Wait for it to warm up, or check the sensor."),
                checks);
            assertFalse(rig.pane.introCard.isFolded(), checks);
        });
        // Both can be learned, or neither: both are asked for.
        for (ConfigurationImage image : new ConfigurationImage[]{VeAutotuneTestModel.image(METRIC), banks(2, 1)}) {
            onRig(VeAutotuneTestModel.ini(), image, rig -> {
                show(rig, one, 6);
                String checks = rig.pane.introCard.textForUnitTest();
                assertTrue(checks.contains("To do: Wideband not ready: Front. Wait for it to warm up, or check the "
                    + "sensor."), checks);
                show(rig, frame(METRIC, 2000, 60, 1.0, 1.0), 6);
                checks = rig.pane.introCard.textForUnitTest();
                assertTrue(checks.contains("Done: Both widebands read."), checks);
            });
        }
    }

    /** Start refused as no table can be learned: one short sentence, and Details has the reason of each. */
    @Test
    void startSaysWhereTheReasonsAre() throws Exception, IniParsingException {
        onRig(VeAutotuneTestModel.ini(), banks(2, 1), rig -> {
            show(rig, lean(), 1);
            rig.pane.start.doClick();
            assertFalse(rig.pane.liveActive());
            assertEquals(REFUSED, rig.notes.get(rig.notes.size() - 1));
            assertEquals("Details...", rig.pane.details.getText());
            String details = rig.pane.detailsText();
            assertTrue(details.contains(BANK), details);
            assertTrue(details.contains("Rear VE Table is not learned: cylinder 1 is on fuel bank 2, but the table "
                + "follows wideband 1. "), details);
        });
    }

    /** The bike has one wideband, and the table that is not learned follows that one: there is another way out. */
    @Test
    void aTableOfTheOnlyWidebandIsNotToldToStayUnlearned() throws Exception, IniParsingException {
        onRig(VeAutotuneTestModel.ini(), banks(2, 2), rig -> {
            Map<String, Double> one = frame(METRIC, 2000, 60, 1.0, 1.0);
            one.remove("lambdaValue2");
            one.remove("veAnalyzeAfrLambda2");
            one.remove("afr2GasolineScale");
            show(rig, one, 1);
            String note = note(rig);
            assertTrue(note.startsWith("Rear VE Table is not learned: cylinder 1 is on fuel bank 2, but the table "
                + "follows wideband 1. "), note);
            assertTrue(note.endsWith(" If you have no wideband 1, leave it: the cylinder cannot be learned."), note);
        });
    }

    /** The notes name pages, settings and buttons as the shared INI template and the console spell them. */
    @Test
    void theNamesInTheNotesAreTheConsoles() throws Exception, IniParsingException {
        IniFileModel ini;
        try (InputStream input = VeNotLearnedTest.class.getResourceAsStream("/26october.ini")) {
            RawIniFile raw = IniFileReaderUtil.read(input, "26october.ini");
            ini = IniFileReaderUtil.readIniFile(raw, "26october.ini", new IniFileMetaInfoImpl(raw));
        }
        assertEquals(Collections.singletonList("Cylinder bank selection"), pages(ini, "Fuel", "cylinderBankSelect"));
        assertTrue(BANK.contains("Tuning (Fuel, \"Cylinder bank selection\")"));
        List<String> names = new ArrayList<>();
        for (DialogModel dialog : ini.getDialogs().values()) {
            for (DialogModel.Field field : dialog.getFields()) {
                if ("veOverrideMode".equals(field.getKey())) {
                    names.add(field.getUiName());
                }
            }
        }
        assertFalse(names.isEmpty());
        names.forEach(name -> assertEquals("Override VE table load axis", name));
        assertTrue(UNITS.contains("\"Override VE table load axis\""));
        assertEquals("Burn to ECU", TuningToolbarWidget.BURN);
        onRig(VeAutotuneTestModel.ini(), banks(1, 1), rig -> {
            assertEquals("Reset data", rig.pane.reset.getText());
            assertEquals("Preview only", rig.pane.preview.getText());
        });
    }

    /** The pages of this menu whose key is that one. */
    private static List<String> pages(IniFileModel ini, String menu, String key) {
        List<String> names = new ArrayList<>();
        for (MenuModel each : ini.getMenus()) {
            if (each.getName().replace("&", "").equals(menu)) {
                for (MenuItem item : each.getItems()) {
                    collect(item, key, names);
                }
            }
        }
        return names;
    }

    private static void collect(MenuItem item, String key, List<String> names) {
        if (item instanceof GroupMenuModel) {
            ((GroupMenuModel) item).getItems().forEach(each -> collect(each, key, names));
        } else if (item instanceof SubMenuModel && key.equals(((SubMenuModel) item).getKey())) {
            names.add(((SubMenuModel) item).getName());
        }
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

    /** The rows of the table that show whole. */
    private static int rows(VeAutotunePane pane) {
        VeCellGrid grid = pane.tableView.shownGrids().get(0);
        int rows = 0;
        while (grid.getHeight() >= grid.heightFor(rows + 1)) {
            rows++;
        }
        return rows;
    }

    private static boolean cut(VeMessageArea area) {
        List<String> lines = area.wrapped(area.getFontMetrics(area.getFont()), Math.max(1, area.getWidth()));
        return lines.get(lines.size() - 1).endsWith(VeMessageArea.MORE);
    }

    private static boolean noteShows(VeAutotunePane pane) {
        return pane.notLearnedArea.isVisible() && pane.notLearnedArea.getHeight() > 0;
    }

    private interface AtStage {
        void check(VeAutotunePane pane, String stage, String at);
    }

    /**
     * One table cannot be learned, or both: the checks before Start with the whole checklist and without, live, and
     * after Stop.
     * @param screen the font's size, the pane's width and height, and how many tables have a note
     */
    private static void stages(int[] screen, AtStage check) throws Exception, IniParsingException {
        onRig(VeAutotuneTestModel.ini(), banks(1, 1), screen[0], rig -> {
            VeAutotunePane pane = rig.pane;
            rig.ecu.burner = burned -> { };
            pane.tableView.extraColumnsForUnitTest = 24 - (pane.tableView.grids.get(0).table.getColumnCount() - 1);
            for (String stage : new String[]{CHECKLIST, "before Start", "live", RESULT, "after Stop"}) {
                // With both tables stopped no Start is possible: the rear one stops for the look at the pane only.
                pane.tunesForUnitTest().get(REAR).unitsMismatch = false;
                if (stage.equals("before Start")) {
                    pane.introCard.hide.doClick();
                } else if (stage.equals("live") || stage.equals(RESULT)) {
                    pane.start.doClick();
                } else if (stage.equals("after Stop")) {
                    pane.resultCard.ok.doClick();
                }
                show(rig, frame(METRIC, 2000, 50, 1.3, 1.3), stage.equals("live") ? 12 : 1);
                pane.refresh();
                pane.tunesForUnitTest().get(REAR).unitsMismatch = screen[3] == 2;
                pane.showStatus();
                size(pane, screen[1], screen[2]);
                String at = Arrays.toString(screen) + ", " + stage + ", " + shows(pane) + ", " + rows(pane) + " rows";
                assertEquals(stage.equals("live"), pane.liveActive(), at);
                assertEquals(stage.equals(CHECKLIST), pane.introCard.isVisible(), at);
                assertEquals(stage.equals(RESULT), pane.resultCard.isVisible(), at);
                assertEquals((screen[3] == 2 ? String.format(UNITS, "Rear") + "\n\n" : "") + BANK, note(rig), at);
                check.check(pane, stage, at);
            }
        });
    }

    private static final String CHECKLIST = "checklist";
    private static final String RESULT = "result card";

    /**
     * What holds in any font: the note shows whole and leaves the table two rows, or it does not show and takes
     * nothing from the table, which can have fewer rows by itself.
     */
    private static void assertRowsKept(VeAutotunePane pane, String at) {
        int rows = rows(pane);
        if (noteShows(pane)) {
            VeMessageArea area = pane.notLearnedArea;
            assertFalse(cut(area), at);
            assertEquals(area.getPreferredSize().height, area.getHeight(), at);
            assertTrue(rows >= VeAutotunePane.FEW_ROWS, at);
            return;
        }
        // The same pane without a note, and without the lines that one had.
        pane.notLearnedNote.setText("");
        pane.notLearnedArea.setKeepsHeight(true);
        size(pane, pane.getWidth(), pane.getHeight());
        assertEquals(rows(pane), rows, at + ", without a note");
    }

    /**
     * Where the note would take the table's last rows, it takes none: on a low screen, and where the notes of both
     * tables are long. The hover text and Details have them.
     */
    @Test
    void onALowScreenTheTableKeepsItsRows() throws Exception, IniParsingException {
        for (int[] screen : new int[][]{{12, 827, 355, 1}, {12, 780, 355, 1}, {18, 1256, 532, 1}, {18, 1342, 580, 1},
            {12, 700, 500, 1}, {12, 1000, 480, 1}, {9, 1200, 327, 1}, {18, 700, 860, 2}}) {
            stages(screen, (pane, stage, at) -> {
                assertFalse(noteShows(pane), at);
                assertRowsKept(pane, at);
            });
        }
    }

    /** Where there is room the note shows whole, and the table keeps two rows with it. */
    @Test
    void inALargerPaneTheNoteShowsWhole() throws Exception, IniParsingException {
        for (int[] screen : new int[][]{{12, 1000, 640, 1}, {12, 700, 760, 1}, {12, 827, 700, 1}, {12, 1264, 595, 1},
            {12, 1350, 643, 1}, {12, 1580, 760, 1}, {18, 1900, 1000, 1}, {12, 700, 760, 2}, {12, 600, 840, 2}}) {
            stages(screen, (pane, stage, at) -> {
                assertTrue(noteShows(pane) || openChecklist(pane, stage), at);
                assertTrue(rows(pane) >= VeAutotunePane.FEW_ROWS, at);
                assertRowsKept(pane, at);
            });
        }
    }

    private static boolean openChecklist(VeAutotunePane pane, String stage) {
        return stage.equals(CHECKLIST) && !pane.introCard.isFolded();
    }

    /**
     * Large letters on a wide screen: in some fonts the open checklist alone leaves the table one row, with a note or
     * without. The note takes none of it then, and it shows as soon as the checklist is gone.
     */
    @Test
    void withLargeLettersTheOpenChecklistCanKeepTheNoteAway() throws Exception, IniParsingException {
        stages(new int[]{18, 1900, 900, 1}, (pane, stage, at) -> {
            assertTrue(openChecklist(pane, stage) || noteShows(pane) && rows(pane) >= VeAutotunePane.FEW_ROWS, at);
            assertRowsKept(pane, at);
        });
    }

    /** Two notes in a narrow pane take many lines: all of them show, or none, and the table keeps its two rows. */
    @Test
    void theNotesOfBothTablesAreNeverCut() throws Exception, IniParsingException {
        for (int font : new int[]{12, 18}) {
            onRig(VeAutotuneTestModel.ini(), banks(2, 1), font, rig -> {
                VeAutotunePane pane = rig.pane;
                pane.introCard.hide.doClick();
                show(rig, lean(), 1);
                int shown = 0;
                for (int height = 500; height <= 1300; height += 50) {
                    size(pane, 600, height);
                    String at = font + ": 600 x " + height + ", " + shows(pane) + ", " + rows(pane) + " rows";
                    if (noteShows(pane)) {
                        shown++;
                        assertTrue(rows(pane) >= VeAutotunePane.FEW_ROWS, at);
                        VeMessageArea area = pane.notLearnedArea;
                        String text = String.join(" ", area.wrapped(area.getFontMetrics(area.getFont()),
                            area.getWidth())).replace(VeMessageArea.NO_BREAK, ' ');
                        assertEquals(note(rig).replace("\n\n", " "), text, at);
                        assertEquals(area.getPreferredSize().height, area.getHeight(), at);
                    }
                    assertTrue(noteShows(pane) || font > 12 || height < 900, at);
                }
                assertTrue(shown > 0, font + ": it shows somewhere");
            });
        }
    }

    /**
     * [tag:ve_arrangement_choice] The note comes and goes, for one table or both: the cockpit stays where it is in
     * every size of the pane, and where the note shows, the table has its two rows.
     */
    @Test
    void theNoteMovesNoCards() throws Exception, IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.ini();
        Set<String> arrangements = new TreeSet<>();
        for (int font : new int[]{12, 18}) {
            onRig(ini, VeAutotuneTestModel.image(METRIC), font, rig -> {
                VeAutotunePane pane = rig.pane;
                pane.tableView.extraColumnsForUnitTest = 24 - (pane.tableView.grids.get(0).table.getColumnCount() - 1);
                pane.introCard.hide.doClick();
                show(rig, lean(), 1);
                pane.start.doClick();
                show(rig, lean(), 2);
                int shown = 0;
                for (int width = 600; width <= 1900; width += 130) {
                    for (int height = 340; height <= 1000; height += 60) {
                        String good = null;
                        for (int stopped = 0; stopped <= 3; stopped++) {
                            boolean one = stopped == 1 || stopped == 2;
                            pane.tunesForUnitTest().get(REAR).unitsMismatch = stopped == 2;
                            pane.tunesForUnitTest().get(FRONT).unitsMismatch = one;
                            pane.showStatus();
                            size(pane, width, height);
                            String at = font + ": " + width + " x " + height + ", " + stopped;
                            good = good == null ? shows(pane) : good;
                            assertEquals(good, shows(pane), at);
                            if (stopped > 0 && noteShows(pane)) {
                                shown++;
                                assertTrue(rows(pane) >= VeAutotunePane.FEW_ROWS, at + ": " + rows(pane));
                            }
                        }
                        arrangements.add(good);
                    }
                }
                assertTrue(shown > 50, "" + shown);
            });
        }
        assertEquals(3, arrangements.size(), arrangements.toString());
    }
}
