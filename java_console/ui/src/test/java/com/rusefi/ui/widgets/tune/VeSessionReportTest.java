package com.rusefi.ui.widgets.tune;

import com.opensr5.ConfigurationImage;
import com.opensr5.ini.IniFileModel;
import com.rusefi.ini.reader.IniParsingException;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** [tag:ve_session_report] The text of the report, read back the way a spreadsheet program reads it, and its file. */
class VeSessionReportTest {
    private static final boolean METRIC = true;
    private static final int REAR = 0;
    private static final int FRONT = 1;
    private static final List<String> HEADER = Arrays.asList("Cylinder", "Load (kPa)", "RPM", "Start VE", "End VE",
        "Change %", "AFR error % (+ lean)", "Data seconds", "State", "Note");
    private static final int CYLINDER = 0;
    private static final int LOAD = 1;
    private static final int RPM = 2;
    static final int START_VE = 3;
    static final int END_VE = 4;
    private static final int CHANGE = 5;
    static final int ERROR = 6;
    static final int SECONDS = 7;
    static final int STATE = 8;
    static final int NOTE = 9;

    /**
     * A file as Excel and LibreOffice read it on a computer with this list separator and decimal mark: a first line
     * "sep=X" sets the separator and is no row; a field in quotes may hold anything; a number has the computer's
     * decimal mark, and digits with a point in them are a date where the mark is a comma.
     */
    static final class Sheet {
        final List<List<String>> rows = new ArrayList<>();
        private final char decimal;

        Sheet(String text, char listSeparator, char decimal) {
            this.decimal = decimal;
            char separator = listSeparator;
            int from = 0;
            if (text.startsWith("sep=")) {
                separator = text.charAt(4);
                from = text.indexOf('\n') + 1;
            }
            List<String> row = new ArrayList<>();
            StringBuilder field = new StringBuilder();
            boolean quoted = false;
            for (int i = from; i < text.length(); i++) {
                char c = text.charAt(i);
                if (quoted) {
                    if (c != '"') {
                        field.append(c);
                    } else if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
                        field.append(c);
                        i++;
                    } else {
                        quoted = false;
                    }
                } else if (c == '"' && field.length() == 0) {
                    quoted = true;
                } else if (c == separator || c == '\n') {
                    row.add(field.toString());
                    field.setLength(0);
                    if (c == '\n') {
                        rows.add(row);
                        row = new ArrayList<>();
                    }
                } else if (c != '\r') {
                    field.append(c);
                }
            }
            assertEquals(0, field.length() + row.size(), "the last line ends");
        }

        /** On the computer the report was made for. */
        static Sheet of(String text) {
            boolean comma = text.startsWith("sep=;");
            return new Sheet(text, comma ? ';' : ',', comma ? ',' : '.');
        }

        List<String> row(String cylinder, String load, String rpm) {
            List<List<String>> found = rows.stream()
                .filter(row -> row.subList(0, 3).equals(Arrays.asList(cylinder, load, rpm)))
                .collect(Collectors.toList());
            assertEquals(1, found.size(), cylinder + " " + load + " " + rpm);
            return found.get(0);
        }

        /** NaN for an empty cell. */
        double number(List<String> row, int column) {
            String text = row.get(column);
            if (text.isEmpty()) {
                return Double.NaN;
            }
            assertTrue(text.matches("-?\\d+(" + (decimal == ',' ? "," : "\\.") + "\\d+)?"), "no number: " + text);
            return Double.parseDouble(text.replace(decimal, '.'));
        }
    }

    private static final class Made {
        final ConfigurationImage image;
        final VeLiveSession session;
        final VeTableCells cells;
        final VeSessionResult result;
        final boolean[][][] atLimit;

        Made(IniFileModel ini, ConfigurationImage image, boolean... chosen) {
            this.image = image;
            List<VeAutotune> tunes = ini.getVeAnalyzeMaps().stream().map(map -> new VeAutotune(ini, image, map))
                .collect(Collectors.toList());
            session = new VeLiveSession(tunes, chosen, image, VeLimits.DEFAULTS);
            cells = VeTestCells.stopped(session, VeLimits.DEFAULTS);
            cells.refresh((table, row, col) -> { });
            atLimit = new boolean[tunes.size()][][];
            for (int t = 0; t < atLimit.length; t++) {
                atLimit[t] = new boolean[cells.tables[t].rows][cells.tables[t].cols];
            }
            result = new VeSessionResult(new String[tunes.size()], chosen, atLimit, new double[tunes.size()][][]);
        }

        VeSessionReport report(Locale region) {
            return new VeSessionReport(session, null, 0, 0, region);
        }

        String text(Locale region) {
            VeSessionReport report = report(region);
            report.take(cells, result);
            return report.text();
        }

        Sheet sheet() {
            return Sheet.of(text(Locale.US));
        }
    }

    private static Made made() throws IniParsingException {
        return new Made(VeAutotuneTestModel.ini(), VeAutotuneTestModel.image(METRIC), true, true);
    }

    @Test
    void aLinePerCellOfEveryTable() throws IniParsingException {
        Made made = made();
        made.session.tunes.get(REAR).ve.values[1][1] = 52.5;
        made.cells.tables[REAR].error[1][1] = 2.44;
        made.cells.tables[REAR].seconds[1][1] = 12.04;
        Sheet sheet = made.sheet();
        assertEquals(HEADER, sheet.rows.get(0));
        int cells = VeAutotuneTestModel.LOAD_BINS_KPA.length * VeAutotuneTestModel.RPM_BINS.length;
        assertEquals(1 + 2 * cells, sheet.rows.size());
        int line = 1;
        for (String cylinder : new String[]{"Rear", "Front"}) {
            for (double load : VeAutotuneTestModel.LOAD_BINS_KPA) {
                for (double rpm : VeAutotuneTestModel.RPM_BINS) {
                    List<String> row = sheet.rows.get(line++);
                    assertEquals(HEADER.size(), row.size());
                    assertEquals(cylinder, row.get(CYLINDER));
                    assertEquals(load, sheet.number(row, LOAD), 1e-9);
                    assertEquals(rpm, sheet.number(row, RPM), 1e-9);
                }
            }
        }
        assertEquals(Arrays.asList("Rear", "50", "2000", "50.0", "52.5", "5.0", "2.4", "12.0", "No data yet", ""),
            sheet.row("Rear", "50", "2000"));
        assertEquals(Arrays.asList("Front", "50", "2000", "60.0", "60.0", "0.0", "", "0.0", "No data yet", ""),
            sheet.row("Front", "50", "2000"), "no error known: an empty cell, never 0");
    }

    @Test
    void onlyTheTablesOfTheSession() throws IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.ini();
        for (int only : new int[]{REAR, FRONT}) {
            Made made = new Made(ini, VeAutotuneTestModel.image(METRIC), only == REAR, only == FRONT);
            List<List<String>> rows = made.sheet().rows;
            assertEquals(Collections.singletonList(only == REAR ? "Rear" : "Front"), rows.subList(1, rows.size())
                .stream().map(row -> row.get(CYLINDER)).distinct().collect(Collectors.toList()));
        }
    }

    /** The change of a cell edited by hand counts from the hand's value elsewhere; the report shows the VE at Start. */
    @Test
    void aCellEditedByHandKeepsItsStartVe() throws IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.ini();
        Made made = new Made(ini, VeAutotuneTestModel.image(METRIC), true, true);
        VeAutotune rear = made.session.tunes.get(REAR);
        byte[][] before = {rear.veBytes(made.image), made.session.tunes.get(FRONT).veBytes(made.image)};
        ConfigurationImage edited = made.image.clone();
        rear.writeVe(edited, 1, 1, 55);
        made.session.handEdited(before, edited);
        rear.ve.values[1][1] = 55.0;
        assertTrue(made.session.handEdited(REAR, 1, 1));
        assertEquals(0, made.session.fuelChange(REAR, 1, 1), 1e-9, "what the table's Change % says");
        Sheet sheet = made.sheet();
        List<String> row = sheet.row("Rear", "50", "2000");
        assertEquals(Arrays.asList("50.0", "55.0", "10.0"), row.subList(START_VE, CHANGE + 1));
        assertEquals(VeSessionReport.BY_HAND, row.get(NOTE));
        assertEquals("", sheet.row("Front", "50", "2000").get(NOTE));
    }

    @Test
    void statesAndNotes() throws IniParsingException {
        Made made = made();
        made.session.tunes.get(REAR).setLocked(0, 0, true);
        made.cells.invalidate();
        made.cells.refresh((table, row, col) -> { });
        made.atLimit[REAR][1][1] = true;
        made.cells.tables[REAR].edge[1][1] = 1;
        made.cells.tables[REAR].error[1][1] = 45;
        made.cells.tables[FRONT].edge[0][0] = -1;
        made.cells.tables[FRONT].error[0][0] = -30;
        made.cells.tables[FRONT].edge[1][1] = 1;
        for (Locale region : new Locale[]{Locale.US, Locale.GERMANY}) {
            Sheet sheet = Sheet.of(made.text(region));
            assertEquals("Locked", sheet.row("Rear", "30", "1000").get(STATE));
            assertEquals("", sheet.row("Rear", "30", "1000").get(NOTE));
            assertEquals("No data yet", sheet.row("Front", "30", "1000").get(STATE));
            assertEquals("error is at least this much", sheet.row("Front", "30", "1000").get(NOTE));
            assertEquals("", sheet.row("Front", "50", "2000").get(NOTE), "no error, so nothing to say of it");
            assertEquals("at the session limit at Stop; error is at least this much",
                sheet.row("Rear", "50", "2000").get(NOTE));
        }
        assertTrue(made.text(Locale.GERMANY).contains("\"at the session limit at Stop; error is at least this much\""),
            "in quotes, as it has the separator in it");
    }

    @Test
    void aTextWithASeparatorOrAQuoteStaysOneField() throws IniParsingException {
        VeSessionReport point = made().report(Locale.US);
        VeSessionReport comma = made().report(Locale.GERMANY);
        assertEquals("\"VE, \"\"main\"\"\"", point.field("VE, \"main\""));
        assertEquals("VE, main", comma.field("VE, main"));
        assertEquals("VE; main", point.field("VE; main"));
        for (VeSessionReport report : new VeSessionReport[]{point, comma}) {
            for (String text : new String[]{"VE, \"main\"", "VE; main", "\"", "two\nlines", ""}) {
                String line = report.field(text) + (report == comma ? ";" : ",") + "50\r\n";
                Sheet sheet = new Sheet(line, report == comma ? ';' : ',', report == comma ? ',' : '.');
                assertEquals(Collections.singletonList(Arrays.asList(text, "50")), sheet.rows);
            }
        }
    }

    @Test
    void noMinusZeroAndNoNumberWithoutOne() throws IniParsingException {
        Made made = made();
        made.cells.tables[REAR].error[1][1] = -0.04;
        made.cells.tables[REAR].error[1][2] = Double.POSITIVE_INFINITY;
        made.cells.tables[REAR].error[1][3] = -12.25;
        made.session.tunes.get(REAR).ve.values[1][1] = 49.99;
        Sheet sheet = made.sheet();
        assertEquals("0.0", sheet.row("Rear", "50", "2000").get(ERROR));
        assertEquals("0.0", sheet.row("Rear", "50", "2000").get(CHANGE));
        assertEquals("", sheet.row("Rear", "50", "3000").get(ERROR));
        assertEquals(-12.25, sheet.number(sheet.row("Rear", "50", "4000"), ERROR), 0.051);
    }

    /**
     * Regions that write a decimal comma and ones that write a point, on computers whose list separator is the usual
     * one of the region or not: the same rows, and every number is a number.
     */
    @Test
    void everyComputerReadsTheSame() throws IniParsingException {
        Made made = made();
        double value = -30;
        for (VeTableCells.Table table : made.cells.tables) {
            for (int row = 0; row < table.rows; row++) {
                for (int col = 0; col < table.cols; col++) {
                    table.error[row][col] = value += 1.7;
                    table.seconds[row][col] = Math.abs(value) * 50;
                }
            }
        }
        made.session.tunes.get(FRONT).ve.values[2][2] = 63.4;
        Sheet expected = new Sheet(made.text(Locale.US), ',', '.');
        Locale swiss = new Locale("de", "CH");
        Locale[] regions = {Locale.US, Locale.UK, swiss, Locale.GERMANY, Locale.FRANCE, new Locale("nl", "NL"),
            new Locale("pt", "BR"), new Locale("ru", "RU")};
        for (Locale region : regions) {
            boolean comma = !Arrays.asList(Locale.US, Locale.UK, swiss).contains(region);
            String text = made.text(region);
            assertTrue(text.startsWith(comma ? "sep=;\r\n" : "sep=,\r\n"), region + ": " + text.substring(0, 8));
            for (char list : new char[]{',', ';', '\t'}) {
                Sheet sheet = new Sheet(text, list, comma ? ',' : '.');
                assertEquals(expected.rows.size(), sheet.rows.size(), region.toString());
                assertEquals(HEADER, sheet.rows.get(0));
                for (int i = 1; i < sheet.rows.size(); i++) {
                    List<String> row = sheet.rows.get(i);
                    assertEquals(HEADER.size(), row.size(), region + ": " + row);
                    for (int column : new int[]{LOAD, RPM, START_VE, END_VE, CHANGE, ERROR, SECONDS}) {
                        assertEquals(expected.number(expected.rows.get(i), column), sheet.number(row, column), 1e-9,
                            region + ": " + row);
                    }
                }
            }
            // A program that knows no "sep=" line shows it as a row of its own, and the rest as it should be.
            Sheet plain = new Sheet(text.substring(text.indexOf('\n') + 1), comma ? ';' : ',', comma ? ',' : '.');
            assertEquals(HEADER, plain.rows.get(0));
        }
    }

    @Test
    void theLoadHasItsUnit() throws IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.percentLoadIni();
        Made percent = new Made(ini, VeAutotuneLivePaneTest.otherLoad(ini), true, true);
        assertEquals("%", percent.session.tunes.get(REAR).loadUnit);
        assertEquals("Load (%)", percent.sheet().rows.get(0).get(LOAD));
        Made psi = new Made(VeAutotuneTestModel.ini(), VeAutotuneTestModel.image(!METRIC), true, true);
        Sheet sheet = psi.sheet();
        assertEquals("Load (psi)", sheet.rows.get(0).get(LOAD));
        assertEquals(50 * VeAutotuneTestModel.KPA_TO_PSI, sheet.number(sheet.rows.get(6), LOAD), 0.006);
    }

    @Test
    void theNameHasTheTimeOfStop() throws IniParsingException {
        long stop = LocalDateTime.of(2026, 3, 4, 17, 5, 9).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        for (Locale region : new Locale[]{Locale.US, Locale.GERMANY}) {
            assertEquals("ve-report_2026-03-04_17-05-09.csv",
                new VeSessionReport(made().session, null, stop, 0, region).fileName());
        }
    }

    private static List<String> names(Path folder) throws IOException {
        try (Stream<Path> files = Files.list(folder)) {
            return files.map(file -> file.getFileName().toString()).sorted().collect(Collectors.toList());
        }
    }

    @Test
    void nothingIsWrittenBeforeItIsReady(@TempDir Path folder) throws IniParsingException, IOException {
        Made made = made();
        File file = folder.resolve("a.csv").toFile();
        VeSessionReport report = made.report(Locale.US);
        assertFalse(report.ready());
        assertThrows(IllegalStateException.class, () -> report.write(file));
        report.settle();
        assertFalse(report.ready(), "no text");
        assertThrows(IllegalStateException.class, () -> report.write(file));
        assertEquals(Collections.emptyList(), names(folder));

        VeSessionReport taken = made.report(Locale.US);
        taken.take(made.cells, made.result);
        assertFalse(taken.ready(), "it may still change");
        assertThrows(IllegalStateException.class, () -> taken.write(file));
        taken.settle();
        assertTrue(taken.ready());
        taken.write(file);
        assertEquals(Collections.singletonList("a.csv"), names(folder));
        assertEquals(taken.text(), new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
    }

    /** A file is there whole or not at all, and the one it was to take the place of stays. */
    @Test
    void aFailedWriteLeavesEverythingAsItWas(@TempDir Path folder) throws IniParsingException, IOException {
        Made made = made();
        VeSessionReport report = made.report(Locale.US);
        report.take(made.cells, made.result);
        report.settle();
        assertThrows(IOException.class, () -> report.write(folder.resolve("gone").resolve("a.csv").toFile()));
        assertEquals(Collections.emptyList(), names(folder));
        // A folder that is not empty cannot be replaced by a file, whatever the computer.
        Path taken = Files.createDirectory(folder.resolve("a.csv"));
        Files.write(taken.resolve("kept"), new byte[]{1});
        assertThrows(IOException.class, () -> report.write(taken.toFile()));
        assertEquals(Collections.singletonList("a.csv"), names(folder));
        assertEquals(Collections.singletonList("kept"), names(taken));

        Path old = folder.resolve("b.csv");
        Files.write(old, new byte[]{1, 2, 3});
        report.write(old.toFile());
        assertEquals(report.text(), new String(Files.readAllBytes(old), StandardCharsets.UTF_8), "replaced");
    }

    private static VeSessionReport ready() throws IniParsingException {
        Made made = made();
        VeSessionReport report = made.report(Locale.US);
        report.take(made.cells, made.result);
        report.settle();
        return report;
    }

    /** Whoever can read a file made the usual way there can read the report, a new one and one that replaces it. */
    @Test
    void theReportHasTheRightsOfAnyNewFile(@TempDir Path folder) throws IniParsingException, IOException {
        Assumptions.assumeTrue(Files.getFileStore(folder).supportsFileAttributeView("posix"), "no POSIX rights here");
        Path plain = Files.write(folder.resolve("plain"), new byte[]{1});
        File file = folder.resolve("a.csv").toFile();
        for (String at : new String[]{"new", "replaced"}) {
            ready().write(file);
            assertEquals(Files.getPosixFilePermissions(plain), Files.getPosixFilePermissions(file.toPath()), at);
        }
    }

    /** One that another report is being written to, or that a console left behind when it ended. */
    @Test
    void anotherReportsPartFileIsLeftAlone(@TempDir Path folder) throws IniParsingException, IOException {
        Path other = Files.write(folder.resolve(".ve-report_1.tmp"), new byte[]{1, 2, 3});
        VeSessionReport report = ready();
        report.write(folder.resolve("a.csv").toFile());
        assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(other));
        assertEquals(Arrays.asList(".ve-report_1.tmp", "a.csv"), names(folder));
        assertEquals(report.text(), new String(Files.readAllBytes(folder.resolve("a.csv")), StandardCharsets.UTF_8));
    }

    /** Written over the old one, a file would be half a report while it is written, and after a fault. */
    @Test
    void theFileIsPutThereInOneStep(@TempDir Path folder) throws IniParsingException, IOException {
        Made made = made();
        VeSessionReport report = made.report(Locale.US);
        report.take(made.cells, made.result);
        report.settle();
        Path file = folder.resolve("a.csv");
        Files.write(file, new byte[]{1, 2, 3});
        Path other = folder.resolve("other name");
        try {
            Files.createLink(other, file);
        } catch (IOException | UnsupportedOperationException e) {
            Assumptions.assumeTrue(false, "no second name for a file on this disk");
        }
        report.write(file.toFile());
        assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(other), "the old file was not written to");
        assertEquals(Arrays.asList("a.csv", "other name"), names(folder));
    }

    /** What the file tells is the engine's tables and nothing about the tuner, the computer or the ECU. */
    @Test
    void nothingButTheTables() throws IniParsingException {
        String text = made().text(Locale.US);
        assertTrue(StandardCharsets.US_ASCII.newEncoder().canEncode(text), text);
        List<List<String>> rows = Sheet.of(text).rows;
        for (List<String> row : rows.subList(1, rows.size())) {
            assertTrue(Arrays.asList("Rear", "Front").contains(row.get(CYLINDER)), row.toString());
            assertEquals("No data yet", row.get(STATE));
            assertEquals("", row.get(NOTE));
        }
    }
}
