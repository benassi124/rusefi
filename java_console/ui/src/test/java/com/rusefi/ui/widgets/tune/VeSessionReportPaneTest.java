package com.rusefi.ui.widgets.tune;

import com.opensr5.ConfigurationImage;
import com.rusefi.core.preferences.storage.PersistentConfiguration;
import com.rusefi.ini.reader.IniParsingException;
import com.rusefi.ui.widgets.tune.VeAutotuneLivePaneTest.Rig;
import com.rusefi.ui.widgets.tune.VeSessionReportTest.Sheet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.swing.*;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.rusefi.ui.widgets.tune.VeResultCardPaneTest.*;
import static org.junit.jupiter.api.Assertions.*;

/** [tag:ve_session_report] Save report on the card after Stop: what it saves, when it can, and what it leaves alone. */
class VeSessionReportPaneTest {
    private static final int REAR = 0;
    private static final String NAME = "ve-report_";

    @TempDir
    Path folder;
    /** What the file thread has to do; a test runs it itself. */
    private final List<Runnable> work = new ArrayList<>();
    private final List<String> offered = new ArrayList<>();
    private final List<String> errors = new ArrayList<>();

    /** {@code test} on the EDT, with a rig whose Save report answers with this name in {@link #folder}. */
    private Rig rig(String answer, OnRig test) throws Exception, IniParsingException {
        Rig[] made = new Rig[1];
        onRig(rig -> {
            made[0] = rig;
            answers(rig, answer);
            test.run(rig);
        });
        return made[0];
    }

    private void answers(Rig rig, String answer) {
        rig.pane.reportWork = work::add;
        rig.pane.errorLog = (text, e) -> errors.add(text);
        rig.pane.reportFile = name -> {
            offered.add(name);
            return answer == null ? null : folder.resolve(answer).toFile();
        };
        rig.pane.reportReplace = (parent, text) -> {
            throw new AssertionError(text);
        };
    }

    /** The folder chosen is gone by now: nothing can be written there. */
    private void intoNoFolder(Rig rig) {
        rig.pane.reportFile = name -> folder.resolve("gone").resolve("a.csv").toFile();
    }

    private static void edt(Rig rig, OnRig step) throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            try {
                step.run(rig);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
    }

    /** The file thread's turn, off the EDT. */
    private void writes() {
        assertEquals(1, work.size());
        work.remove(0).run();
    }

    private List<String> files() throws IOException {
        try (Stream<Path> files = Files.list(folder)) {
            return files.map(file -> file.getFileName().toString()).sorted().collect(Collectors.toList());
        }
    }

    private String file(String name) throws IOException {
        return new String(Files.readAllBytes(folder.resolve(name)), StandardCharsets.UTF_8);
    }

    private static boolean canSave(Rig rig) {
        refresh(rig);
        return shows(rig) && rig.pane.resultCard.save.isEnabled();
    }

    private static Sheet sheet(Rig rig) {
        return Sheet.of(rig.pane.reportForUnitTest().text());
    }

    private static List<String> cell11(Sheet sheet) {
        return sheet.row("Rear", "50", "2000");
    }

    private static String says(Rig rig) {
        return rig.pane.liveState.getText();
    }

    /** Stop, and what was on its way then is in. */
    private static void stopAndSettle(Rig rig) {
        stop(rig);
        rig.frames(onTarget(), 2);
        assertTrue(canSave(rig), says(rig));
    }

    /** At Stop the last write is sent, and the ECU has not taken it. */
    private static void stopWithAWriteOnItsWay(Rig rig) {
        rig.frames(at(1.08, 1.0), 1);
        start(rig);
        rig.ecu.upload = false;
        for (int i = 0; i < 100 && !rig.pane.writer.inFlight(); i++) {
            rig.frames(at(1.08, 1.0), 0.1);
        }
        assertTrue(rig.pane.writer.inFlight());
        stop(rig);
        assertTrue(shows(rig));
        rig.frames(onTarget(), 2);
        assertFalse(canSave(rig), "the write may still land");
    }

    @Test
    void savesTheSession() throws Exception, IniParsingException {
        List<String> expected = new ArrayList<>();
        Rig rig = rig("a.csv", r -> {
            assertFalse(r.pane.resultCard.save.isEnabled());
            double[][] start = ve(r);
            rideToTheLimit(r, 1.3);
            assertFalse(canSave(r), "while live");
            stopAndSettle(r);
            r.pane.resultCard.save.doClick();
            assertEquals(Collections.emptyList(), files(), "the press itself writes nothing");
            VeTableCells.Table shown = r.pane.tableView.cells().tables[REAR];
            double[][] end = ve(r);
            assertTrue(end[1][1] > start[1][1] + 1);
            Sheet sheet = sheet(r);
            for (int row = 0; row < shown.rows; row++) {
                for (int col = 0; col < shown.cols; col++) {
                    List<String> line = sheet.rows.get(1 + row * shown.cols + col);
                    assertEquals("Rear", line.get(0));
                    assertEquals(start[row][col], sheet.number(line, VeSessionReportTest.START_VE), 0.051);
                    assertEquals(end[row][col], sheet.number(line, VeSessionReportTest.END_VE), 0.051);
                    assertEquals(shown.error[row][col], sheet.number(line, VeSessionReportTest.ERROR), 0.051);
                    assertEquals(shown.need[row][col].look.label, line.get(VeSessionReportTest.STATE));
                }
            }
            assertEquals("Still off", cell11(sheet).get(VeSessionReportTest.STATE));
            assertEquals(VeSessionReport.AT_LIMIT, cell11(sheet).get(VeSessionReportTest.NOTE));
            expected.add(r.pane.reportForUnitTest().text());
        });
        writes();
        assertEquals(Collections.singletonList("a.csv"), files());
        assertEquals(expected.get(0), file("a.csv"));
        edt(rig, r -> {
            assertTrue(says(r).startsWith("Report saved: a.csv."), says(r));
            assertTrue(canSave(r), "it can be saved again");
        });
        assertEquals(1, offered.size());
        assertTrue(offered.get(0).startsWith(NAME) && offered.get(0).endsWith(".csv"), offered.get(0));
        assertEquals(Collections.emptyList(), errors);
    }

    /** The computer's region, as it is set when Stop is pressed, says how its spreadsheet program reads numbers. */
    @Test
    void theNumbersAreWrittenAsTheComputerDoes() throws Exception, IniParsingException {
        Locale before = Locale.getDefault(Locale.Category.FORMAT);
        try {
            for (Locale region : new Locale[]{Locale.GERMANY, Locale.US}) {
                Locale.setDefault(Locale.Category.FORMAT, region);
                rig("a.csv", rig -> {
                    rideToTheLimit(rig, 1.3);
                    stopAndSettle(rig);
                    boolean comma = region == Locale.GERMANY;
                    assertTrue(rig.pane.reportForUnitTest().text().startsWith(comma ? "sep=;\r\n" : "sep=,\r\n"));
                    assertEquals(comma ? "50,0" : "50.0", cell11(sheet(rig)).get(VeSessionReportTest.START_VE));
                });
            }
        } finally {
            Locale.setDefault(Locale.Category.FORMAT, before);
        }
    }

    private static double[][] ve(Rig rig) {
        VeTableCells.Table table = rig.pane.tableView.cells().tables[REAR];
        double[][] ve = new double[table.rows][table.cols];
        for (int row = 0; row < table.rows; row++) {
            for (int col = 0; col < table.cols; col++) {
                ve[row][col] = rig.rear(row, col);
            }
        }
        return ve;
    }

    /** The ECU takes the last write after Stop: that is the end VE, and the Burn that waited for it goes out once. */
    @Test
    void theLastWriteOnItsWayCounts() throws Exception, IniParsingException {
        rig("a.csv", rig -> {
            List<ConfigurationImage> burns = new ArrayList<>();
            rig.ecu.burner = burns::add;
            double start = rig.rear(1, 1);
            stopWithAWriteOnItsWay(rig);
            assertEquals(0, burns.size());
            List<String> before = cell11(sheet(rig));
            assertEquals(start, sheet(rig).number(before, VeSessionReportTest.END_VE), 0.051);
            assertEquals(VeSessionReport.UNCONFIRMED, before.get(VeSessionReportTest.NOTE));
            int edits = rig.ecu.edits;
            rig.ecu.ram = rig.ecu.working.clone();
            rig.frames(onTarget(), 0.2);
            assertTrue(canSave(rig));
            List<String> after = cell11(sheet(rig));
            assertEquals(rig.rear(1, 1), sheet(rig).number(after, VeSessionReportTest.END_VE), 0.051);
            assertTrue(rig.rear(1, 1) > start + 1);
            assertEquals("", after.get(VeSessionReportTest.ERROR), "its data starts again with the new VE");
            assertEquals("", after.get(VeSessionReportTest.NOTE));
            assertEquals(1, burns.size());
            assertEquals(edits, rig.ecu.edits);
        });
    }

    /** The ECU never says that it took the last write. */
    @Test
    void aWriteWithoutAnAnswerHasANote() throws Exception, IniParsingException {
        rig("a.csv", rig -> {
            double start = rig.rear(1, 1);
            stopWithAWriteOnItsWay(rig);
            rig.frames(onTarget(), VeSessionReport.SETTLE_SECONDS);
            assertTrue(canSave(rig), says(rig));
            List<String> row = cell11(sheet(rig));
            assertEquals(start, sheet(rig).number(row, VeSessionReportTest.END_VE), 0.051);
            assertEquals(VeSessionReport.UNCONFIRMED, row.get(VeSessionReportTest.NOTE));
            assertEquals("", sheet(rig).row("Front", "50", "2000").get(VeSessionReportTest.NOTE),
                "the write was to the rear table alone");
        });
    }

    /** Neither a VE typed in while live nor a setting that clears the data moves the start of the session. */
    @Test
    void theStartVeIsTheOneOfStart() throws Exception, IniParsingException {
        rig("a.csv", rig -> {
            rig.frames(at(1.08, 1.0), 1);
            start(rig);
            rig.frames(at(1.08, 1.0), 12);
            rig.ecu.edit(image -> rig.pane.tunesForUnitTest().get(REAR).writeVe(image, 1, 1, 56));
            refresh(rig);
            rig.frames(onTarget(), 2);
            rig.ecu.edit(VeAutotuneLivePaneTest::otherTargetLoad);
            refresh(rig);
            rig.frames(onTarget(), 2);
            assertTrue(rig.pane.liveActive(), says(rig));
            stopAndSettle(rig);
            List<String> row = cell11(sheet(rig));
            assertEquals(Arrays.asList("50.0", "56.0", "12.0", ""),
                row.subList(VeSessionReportTest.START_VE, VeSessionReportTest.ERROR + 1), "and its data is cleared");
            assertEquals(VeSessionReport.BY_HAND, row.get(VeSessionReportTest.NOTE));
        });
    }

    /** What the ECU had at Stop, and a note: with the link gone nothing tells whether it took the last write. */
    @Test
    void aLostLinkEndsTheWait() throws Exception, IniParsingException {
        for (String lost : new String[]{"link", "another link", "restart"}) {
            rig("a.csv", rig -> {
                double start = rig.rear(1, 1);
                stopWithAWriteOnItsWay(rig);
                if (lost.equals("link")) {
                    rig.disconnect();
                } else if (lost.equals("another link")) {
                    // The console was quicker than the tab's next look.
                    rig.ecu.connection = new Object();
                    rig.link();
                } else {
                    // Over TCP the link stays when the ECU restarts.
                    rig.pane.reopenLink = () -> false;
                    rig.frames(running(100), 0.2);
                    rig.frames(running(1), 0.2);
                }
                assertTrue(canSave(rig), lost);
                String text = rig.pane.reportForUnitTest().text();
                List<String> row = cell11(sheet(rig));
                assertEquals(start, sheet(rig).number(row, VeSessionReportTest.END_VE), 0.051);
                assertEquals(VeSessionReport.UNCONFIRMED, row.get(VeSessionReportTest.NOTE));
                rig.ecu.ram = rig.ecu.working.clone();
                reconnect(rig);
                rig.frames(onTarget(), 1);
                assertTrue(canSave(rig), says(rig));
                assertEquals(text, rig.pane.reportForUnitTest().text(), "it is done");
            });
        }
    }

    /** Without frames the readings of the last moments are never judged. */
    @Test
    void theWaitHasAnEnd() throws Exception, IniParsingException {
        rig("a.csv", rig -> {
            rideToTheLimit(rig, 1.3);
            stop(rig);
            assertTrue(rig.pane.engine.collectingPending());
            assertFalse(canSave(rig));
            rig.time += VeSessionReport.SETTLE_SECONDS - 0.1;
            assertFalse(canSave(rig));
            rig.time += 0.2;
            assertTrue(canSave(rig), says(rig));
            assertEquals(VeSessionReport.AT_LIMIT, cell11(sheet(rig)).get(VeSessionReportTest.NOTE));
        });
    }

    /** The last reading is judged, but the tables take it a moment later: the report waits for that. */
    @Test
    void theLastReadingsAreIn() throws Exception, IniParsingException {
        rig("a.csv", rig -> {
            rig.pane.tableView.setClockForTests(() -> Math.round(rig.time * 1000));
            rideToTheLimit(rig, 1.3);
            stop(rig);
            while (rig.pane.engine.collectingPending()) {
                assertFalse(canSave(rig), "not judged yet");
                rig.frames(at(1.3, 1.0), VeAutotunePane.TEST_FRAME_SECONDS);
            }
            rig.pane.refresh();
            assertFalse(rig.pane.resultCard.save.isEnabled(), "not in the cells yet");
            List<String> before = cell11(sheet(rig));
            rig.time += VeTableCells.RECOMPUTE_MILLIS / 1000.0;
            rig.pane.refresh();
            assertTrue(rig.pane.resultCard.save.isEnabled(), says(rig));
            List<String> row = cell11(sheet(rig));
            VeTableCells.Table shown = rig.pane.tableView.cells().tables[REAR];
            assertEquals(shown.error[1][1], sheet(rig).number(row, VeSessionReportTest.ERROR), 0.051);
            assertEquals(rig.pane.tunesForUnitTest().get(REAR).secondsSinceChange(1, 1),
                sheet(rig).number(row, VeSessionReportTest.SECONDS), 0.051);
            assertNotEquals(before, row);
        });
    }

    /** None of it is the session's: the report stays as it was, on the card that stays too. */
    @Test
    void nothingLaterGetsIn() throws Exception, IniParsingException {
        rig("a.csv", rig -> {
            rideToTheLimit(rig, 1.3);
            stopAndSettle(rig);
            String text = rig.pane.reportForUnitTest().text();
            Map<String, Runnable> later = new LinkedHashMap<>();
            later.put("frames", () -> rig.frames(at(0.8, 0.8), 3));
            later.put("a burn", () -> rig.context.publishTuneBurn(rig.ecu.working.clone()));
            later.put("a lock", () -> rig.pane.tunesForUnitTest().get(REAR).setLocked(1, 1, true));
            later.put("an edit", () -> rig.ecu.edit(image ->
                rig.pane.tunesForUnitTest().get(REAR).writeVe(image, 1, 1, 40)));
            later.put("a lost link", rig::disconnect);
            later.put("the same ECU", () -> reconnect(rig));
            later.forEach((what, step) -> {
                step.run();
                assertTrue(canSave(rig), what + ": " + says(rig));
                assertEquals(text, rig.pane.reportForUnitTest().text(), what);
            });
            assertEquals(40, rig.rear(1, 1), 0.051);
        });
    }

    /** An edit before the report is done ends it with what the session left. */
    @Test
    void anEditRightAfterStopStaysOut() throws Exception, IniParsingException {
        rig("a.csv", rig -> {
            rideToTheLimit(rig, 1.3);
            stop(rig);
            assertFalse(canSave(rig));
            String text = rig.pane.reportForUnitTest().text();
            rig.ecu.edit(image -> rig.pane.tunesForUnitTest().get(REAR).writeVe(image, 1, 1, 40));
            assertTrue(canSave(rig), says(rig));
            assertEquals(text, rig.pane.reportForUnitTest().text());
        });
    }

    @Test
    void cancelSavesNothing() throws Exception, IniParsingException {
        Rig rig = rig(null, r -> {
            rideToTheLimit(r, 1.3);
            stopAndSettle(r);
            r.pane.resultCard.save.doClick();
            assertTrue(says(r).startsWith("No report was saved."), says(r));
            assertTrue(canSave(r));
        });
        Files.write(folder.resolve("a.csv"), new byte[]{1});
        List<String> asked = new ArrayList<>();
        edt(rig, r -> {
            answers(r, "a.csv");
            r.pane.reportReplace = (parent, text) -> {
                asked.add(text);
                return false;
            };
            r.pane.resultCard.save.doClick();
            assertTrue(says(r).startsWith("No report was saved."), says(r));
        });
        assertEquals(Collections.singletonList("a.csv already exists. Replace it?"), asked);
        assertEquals(Collections.emptyList(), work);
        assertEquals(Collections.singletonList("a.csv"), files());
        assertEquals(1, Files.size(folder.resolve("a.csv")));
        edt(rig, r -> {
            r.pane.reportReplace = (parent, text) -> true;
            r.pane.resultCard.save.doClick();
        });
        writes();
        assertTrue(file("a.csv").startsWith("sep="));
    }

    /** A file cannot take the place of a folder, so there is nothing to ask. */
    @Test
    void aFolderOfThatNameIsNotReplaced() throws Exception, IniParsingException {
        Files.write(Files.createDirectory(folder.resolve("a.csv")).resolve("kept"), new byte[]{1});
        rig("a", r -> {
            rideToTheLimit(r, 1.3);
            stopAndSettle(r);
            r.pane.resultCard.save.doClick();
            assertTrue(says(r).startsWith("The report was not saved: a.csv. If it is open in another program, close it "
                + "there, or choose another name or folder."), says(r));
            assertTrue(canSave(r));
        });
        assertEquals(Collections.emptyList(), work);
        assertEquals(Collections.singletonList("a.csv"), files());
        assertTrue(Files.exists(folder.resolve("a.csv").resolve("kept")));
    }

    /** What is said while a slow disk still writes the file is newer than the press of Save report. */
    @Test
    void aLineThatCameMeanwhileStays() throws Exception, IniParsingException {
        for (boolean fails : new boolean[]{false, true}) {
            Rig rig = rig("a.csv", r -> {
                rideToTheLimit(r, 1.3);
                stopAndSettle(r);
                if (fails) {
                    intoNoFolder(r);
                }
                r.pane.resultCard.save.doClick();
                r.pane.tableView.marksCleared.accept(0);
                assertTrue(says(r).startsWith("No touched marks to clear."), says(r));
            });
            writes();
            edt(rig, r -> {
                assertTrue(says(r).startsWith("No touched marks to clear.  "
                    + (fails ? "The report was not saved: a.csv. " : "Report saved: a.csv.")), says(r));
                r.pane.tableView.marksCleared.accept(0);
                assertFalse(says(r).contains("a.csv"), "until the next action: " + says(r));
            });
        }
    }

    /** Save report again while a slow disk still writes the first file: each of the two has its line. */
    @Test
    void twoReportsAtOnceHaveALineEach() throws Exception, IniParsingException {
        Rig rig = rig("a.csv", r -> {
            rideToTheLimit(r, 1.3);
            stopAndSettle(r);
            r.pane.resultCard.save.doClick();
            answers(r, "b.csv");
            r.pane.resultCard.save.doClick();
        });
        assertEquals(2, work.size());
        for (Runnable write : work) {
            write.run();
        }
        edt(rig, r -> assertTrue(says(r).startsWith("Report saved: a.csv.  Report saved: b.csv."), says(r)));
        assertEquals(Arrays.asList("a.csv", "b.csv"), files());
    }

    /** The ECU restarts meanwhile on a link that stays: that is said once, and goes with the next link as ever. */
    @Test
    void theLineOfARestartStaysAndGoes() throws Exception, IniParsingException {
        Rig rig = rig("a.csv", r -> {
            rideToTheLimit(r, 1.3);
            stopAndSettle(r);
            r.pane.reopenLink = () -> false;
            r.frames(running(100), 0.2);
            r.pane.resultCard.save.doClick();
            r.frames(running(1), 0.2);
        });
        writes();
        edt(rig, r -> {
            assertTrue(says(r).startsWith(VeAutotunePane.OLD_TUNE + "  Report saved: a.csv."), says(r));
            assertEquals(says(r).indexOf(VeAutotunePane.OLD_TUNE), says(r).lastIndexOf(VeAutotunePane.OLD_TUNE));
            reconnect(r);
            r.frames(running(2), 0.2);
            assertFalse(says(r).contains(VeAutotunePane.OLD_TUNE), says(r));
        });
    }

    /** The ending comes by itself, and the folder holds until the console closes; the one of the tune files stays. */
    @Test
    void theNameGetsItsEndingAndTheFolderIsKept() throws Exception, IniParsingException {
        String tuneFolder = tuneFolder();
        Rig rig = rig("my ride", r -> {
            rideToTheLimit(r, 1.3);
            stopAndSettle(r);
            JFileChooser chooser = r.pane.reportChooser("x.csv");
            assertEquals("Save report", chooser.getDialogTitle());
            assertEquals("Spreadsheet files (.csv)", chooser.getFileFilter().getDescription());
            assertEquals("x.csv", chooser.getSelectedFile().getName());
            assertNotEquals(folder.toFile().getCanonicalFile(), chooser.getCurrentDirectory().getCanonicalFile());
            r.pane.resultCard.save.doClick();
        });
        writes();
        assertEquals(Collections.singletonList("my ride.csv"), files());
        edt(rig, r -> {
            assertTrue(says(r).startsWith("Report saved: my ride.csv."), says(r));
            File directory = r.pane.reportChooser("x.csv").getCurrentDirectory();
            assertEquals(folder.toFile().getCanonicalFile(), directory.getCanonicalFile());
            answers(r, "B.CSV");
            r.pane.resultCard.save.doClick();
        });
        writes();
        assertTrue(files().contains("B.CSV"), files().toString());
        assertEquals(tuneFolder, tuneFolder());
    }

    private static String tuneFolder() {
        return PersistentConfiguration.getConfig().getRoot().getProperty("tune_file_folder", "");
    }

    @Test
    void aFailedSaveSaysSoAndLeavesNothing() throws Exception, IniParsingException {
        Rig rig = rig(null, r -> {
            intoNoFolder(r);
            rideToTheLimit(r, 1.3);
            stopAndSettle(r);
            r.pane.resultCard.save.doClick();
        });
        writes();
        assertEquals(Collections.emptyList(), files());
        edt(rig, r -> {
            assertTrue(says(r).startsWith("The report was not saved: a.csv. If it is open in another program, close it "
                + "there, or choose another name or folder."), says(r));
            assertTrue(canSave(r), "the card and the report stay");
            assertEquals(Collections.singletonList("VE Autotune: the report was not saved"), errors);
            assertEquals(Collections.emptyList(), r.notes, "no window");
            answers(r, "a.csv");
            r.pane.resultCard.save.doClick();
        });
        writes();
        assertEquals(Collections.singletonList("a.csv"), files());
    }

    @Test
    void theFileHasItsOwnThread() throws Exception, IniParsingException {
        Rig[] made = new Rig[1];
        onRig(rig -> made[0] = rig);
        CountDownLatch done = new CountDownLatch(1);
        boolean[] edt = new boolean[1];
        edt(made[0], rig -> {
            rig.pane.reportWork.execute(() -> {
                edt[0] = SwingUtilities.isEventDispatchThread();
                done.countDown();
            });
            assertTrue(done.await(20, TimeUnit.SECONDS), "the EDT does not hold it up, nor it the EDT");
        });
        assertFalse(edt[0]);
    }

    /** The report goes with the card. */
    @Test
    void noReportWithoutACard() throws Exception, IniParsingException {
        for (String closed : new String[]{"OK", "Preview", "Restore", "Start", "Reset", "other tables"}) {
            rig("a.csv", rig -> {
                rideToTheLimit(rig, 1.3);
                stopAndSettle(rig);
                if (closed.equals("OK")) {
                    rig.pane.resultCard.ok.doClick();
                } else if (closed.equals("Preview")) {
                    rig.pane.preview.doClick();
                } else if (closed.equals("Restore")) {
                    rig.pane.restore.doClick();
                } else if (closed.equals("Start")) {
                    start(rig);
                } else if (closed.equals("Reset")) {
                    rig.pane.reset.doClick();
                } else {
                    rig.ecu.edit(VeAutotuneLivePaneTest::otherTargetLoad);
                }
                refresh(rig);
                assertFalse(shows(rig), closed);
                assertNull(rig.pane.reportForUnitTest(), closed);
                rig.pane.resultCard.save.doClick();
                assertEquals(Collections.emptyList(), offered, closed);
            });
        }
        onTrims(rig -> {
            answers(rig, "a.csv");
            rig.frames(at(1.08, 1.0), 1);
            start(rig);
            rig.frames(at(1.08, 1.0), 5);
            stopAndSettle(rig);
            rig.stopped();
            rig.pane.moveTrims.doClick();
            refresh(rig);
            assertFalse(shows(rig));
            assertNull(rig.pane.reportForUnitTest(), "the VE has the trims in it now");
        });
    }

    private static Map<String, Double> running(double seconds) {
        Map<String, Double> frame = new HashMap<>(onTarget());
        frame.put(VeLtftTrims.UPTIME, seconds);
        return frame;
    }

    /** Only Stop opens the card: a session that ends by itself, as with a restart of the ECU, has no report. */
    @Test
    void noReportWhereTheSessionEndsByItself() throws Exception, IniParsingException {
        for (String end : new String[]{"restart", "restart over TCP", "start VE again"}) {
            rig("a.csv", rig -> {
                rig.frames(running(100), 1);
                ConfigurationImage first = rig.ecu.working.clone();
                start(rig);
                rig.frames(at(1.08, 1.0), 12);
                assertTrue(rig.pane.liveActive());
                if (end.equals("start VE again")) {
                    rig.ecu.edit(image -> System.arraycopy(first.getContent(), 0, image.getContent(), 0,
                        first.getContent().length));
                } else {
                    rig.pane.reopenLink = () -> {
                        if (end.equals("restart")) {
                            rig.disconnect();
                        }
                        return end.equals("restart");
                    };
                    rig.frames(running(1), 0.3);
                }
                refresh(rig);
                if (end.equals("restart")) {
                    rig.ecu.ram = first;
                    rig.ecu.working = first.clone();
                    reconnect(rig);
                }
                assertFalse(rig.pane.liveActive(), end);
                assertFalse(shows(rig), end);
                assertNull(rig.pane.reportForUnitTest(), end);
            });
        }
    }

    /** The ECU restarts after Stop, before or after its Burn: the report is still of what the session left. */
    @Test
    void aRestartAfterStopChangesNothing() throws Exception, IniParsingException {
        for (boolean burned : new boolean[]{true, false}) {
            rig("a.csv", rig -> {
                rig.frames(running(100), 1);
                ConfigurationImage first = rig.ecu.working.clone();
                start(rig);
                rig.frames(at(1.08, 1.0), 12);
                stopAndSettle(rig);
                rig.frames(running(120), 0.3);
                String text = rig.pane.reportForUnitTest().text();
                double end = rig.rear(1, 1);
                rig.pane.reopenLink = () -> {
                    rig.disconnect();
                    return true;
                };
                rig.frames(running(1), 0.3);
                assertTrue(canSave(rig), says(rig));
                assertEquals(text, rig.pane.reportForUnitTest().text());
                if (!burned) {
                    rig.ecu.ram = first;
                    rig.ecu.working = first.clone();
                }
                reconnect(rig);
                rig.frames(running(2), 1);
                assertTrue(canSave(rig), says(rig));
                assertEquals(text, rig.pane.reportForUnitTest().text());
                assertEquals(end, sheet(rig).number(cell11(sheet(rig)), VeSessionReportTest.END_VE), 0.051);
            });
        }
    }

    /** [tag:ve_start_at_once] A session must not begin under the file window, where nobody can press Stop. */
    @Test
    void saveReportEndsAStartThatWaits() throws Exception, IniParsingException {
        for (boolean pressed : new boolean[]{true, false}) {
            onTrims(rig -> {
                answers(rig, null);
                startWaits(rig);
                if (pressed) {
                    rig.pane.reportFile = name -> {
                        loaded(rig);
                        assertFalse(rig.pane.liveActive(), "under the window");
                        return null;
                    };
                    rig.pane.resultCard.save.doClick();
                }
                loaded(rig);
                assertEquals(!pressed, rig.pane.liveActive(), says(rig));
            });
        }
    }

    /** The ECU loads its trims, Start waits for them, and the card of the session before still shows. */
    private static void startWaits(Rig rig) {
        // The trims were moved into the VE, and an Undo after the session takes that back: the move is owed.
        ConfigurationImage first = rig.ecu.working.clone();
        rig.stopped();
        rig.pane.moveTrims.doClick();
        rig.frames(at(1.08, 1.0), 1);
        start(rig);
        rig.frames(at(1.08, 1.0), 5);
        stopAndSettle(rig);
        rig.ecu.undoTo(first);
        rig.context.fireConfigImageChanged(rig.ecu.working);
        rig.ecu.running = false;
        rig.ecu.loads = rig.pane::trimLoad;
        rig.ecu.connection = new Object();
        rig.frames(VeStartAtOnceTest.loads(1, true), 0.3);
        refresh(rig);
        rig.pane.start.doClick();
        assertTrue(says(rig).startsWith(VeAutotunePane.START_WAITS), says(rig));
        rig.frames(VeStartAtOnceTest.loads(1, true), 0.3);
        assertTrue(canSave(rig), says(rig));
    }

    /** Whatever comes of the report, its line says that the Start that waited is over. */
    @Test
    void theLineSaysThatTheStartEnded() throws Exception, IniParsingException {
        for (String line : new String[]{"Report saved: a.csv.", "The report was not saved: a.csv. ",
            "No report was saved."}) {
            boolean cancelled = line.startsWith("No");
            Rig[] made = new Rig[1];
            onTrims(rig -> {
                made[0] = rig;
                answers(rig, cancelled ? null : "a.csv");
                if (line.startsWith("The")) {
                    intoNoFolder(rig);
                }
                startWaits(rig);
                rig.pane.resultCard.save.doClick();
            });
            if (!cancelled) {
                writes();
            }
            edt(made[0], rig -> {
                assertTrue(says(rig).startsWith(line), says(rig));
                assertTrue(says(rig).contains(" Live tuning did not start. Press Start again."), says(rig));
                // Only the save that ended it says so.
                answers(rig, null);
                rig.pane.resultCard.save.doClick();
                assertTrue(says(rig).startsWith("No report was saved."), says(rig));
                assertFalse(says(rig).contains("did not start"), says(rig));
            });
        }
    }

    /** Start was pressed again while a slow disk still wrote the file, and live tuning runs. */
    @Test
    void aStartPressedSinceIsNotSaidToHaveEnded() throws Exception, IniParsingException {
        Rig[] made = new Rig[1];
        onTrims(rig -> {
            made[0] = rig;
            answers(rig, "a.csv");
            startWaits(rig);
            rig.pane.resultCard.save.doClick();
            loaded(rig);
            start(rig);
        });
        writes();
        edt(made[0], rig -> {
            assertTrue(rig.pane.liveActive());
            assertTrue(says(rig).startsWith("Report saved: a.csv."), says(rig));
            assertFalse(says(rig).contains("did not start"), says(rig));
        });
    }

    /** [tag:ve_start_at_once] Start reads the trims, and goes on: the next press of its button would be Stop. */
    @Test
    void saveReportDoesNothingWhileStartReadsTheTrims() throws Exception, IniParsingException {
        onTrims(rig -> {
            answers(rig, "a.csv");
            rig.frames(at(1.08, 1.0), 1);
            start(rig);
            rig.frames(at(1.08, 1.0), 5);
            stopAndSettle(rig);
            rig.ecu.holdStartRead = true;
            rig.pane.start.doClick();
            assertNotNull(rig.ecu.heldStartRead);
            assertTrue(canSave(rig), says(rig));
            rig.pane.resultCard.save.doClick();
            assertEquals(Collections.emptyList(), offered);
            assertEquals(Collections.emptyList(), work);
            assertTrue(says(rig).startsWith("Reading the ECU's learned trims..."), says(rig));
            rig.ecu.heldStartRead.accept(VeApplySequenceTest.FakeEcu.copy(rig.ecu.trims));
            assertTrue(rig.pane.liveActive(), rig.notes.toString());
        });
    }

    private static void loaded(Rig rig) {
        for (int i = 0; i < 20; i++) {
            rig.frames(VeStartAtOnceTest.loads(1, false), 0.2);
            refresh(rig);
        }
    }

    /** Whatever happens under the window: the report asked for is saved, and nothing is written or burned for it. */
    @Test
    void theWindowHoldsNothingUp() throws Exception, IniParsingException {
        List<String> expected = new ArrayList<>();
        Rig rig = rig("a.csv", r -> {
            List<ConfigurationImage> burns = new ArrayList<>();
            r.ecu.burner = burns::add;
            rideToTheLimit(r, 1.3);
            stopAndSettle(r);
            assertEquals(1, burns.size());
            expected.add(r.pane.reportForUnitTest().text());
            int edits = r.ecu.edits;
            r.pane.reportFile = name -> {
                r.frames(onTarget(), 1);
                refresh(r);
                assertEquals(edits, r.ecu.edits);
                r.pane.resultCard.ok.doClick();
                start(r);
                r.frames(at(1.1, 1.0), 3);
                return folder.resolve("a.csv").toFile();
            };
            r.pane.resultCard.save.doClick();
            assertTrue(r.pane.liveActive());
            assertEquals(1, burns.size());
        });
        writes();
        assertEquals(expected.get(0), file("a.csv"), "the session of the card, not the one that runs");
        edt(rig, r -> {
            assertTrue(r.pane.liveActive());
            assertNull(r.pane.reportForUnitTest());
            stopAndSettle(r);
            assertNotEquals(expected.get(0), r.pane.reportForUnitTest().text(), "the next session's");
        });
    }

    /** A fault in the report costs the report: the card stays, and so do Stop, its Burn and the next Start. */
    @Test
    void aFaultCostsTheReportAlone() throws Exception, IniParsingException {
        for (boolean atSave : new boolean[]{false, true}) {
            errors.clear();
            rig("a.csv", rig -> {
                List<ConfigurationImage> burns = new ArrayList<>();
                rig.ecu.burner = burns::add;
                Runnable fails = () -> {
                    throw new IllegalStateException("test");
                };
                rig.pane.reportFailsForTests = atSave ? null : fails;
                rideToTheLimit(rig, 1.3);
                stop(rig);
                rig.frames(onTarget(), 2);
                assertEquals(atSave, canSave(rig));
                if (atSave) {
                    rig.pane.reportFailsForTests = fails;
                    rig.pane.resultCard.save.doClick();
                }
                assertFalse(canSave(rig));
                assertTrue(shows(rig), "the card stays");
                assertEquals(Arrays.asList(VeAutotunePane.REPORT_FAILED), new ArrayList<>(
                    new java.util.LinkedHashSet<>(errors)));
                assertEquals(1, burns.size());
                start(rig);
                assertFalse(shows(rig));
            });
        }
    }
}
