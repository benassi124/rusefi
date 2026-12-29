package com.rusefi.ui.widgets.tune;

import com.opensr5.ConfigurationImage;
import com.opensr5.ini.IniFileModel;
import com.rusefi.core.preferences.storage.Node;
import com.rusefi.ini.reader.IniParsingException;
import org.junit.jupiter.api.Test;

import javax.swing.*;
import java.awt.*;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.frame;
import static org.junit.jupiter.api.Assertions.*;

/**
 * [tag:ve_locked_fit] A locked cell says which VE would fit its readings, for an operator who types it in by hand:
 * where the box and the table say it, that the engine reads on target once it is typed in and the ECU's trims stay as
 * they are, that without trims it is the VE the tab writes in the same cell unlocked, and how long the number stays after
 * an edit cleared the readings. Display only.
 */
class VeLockedFitTest {
    private static final boolean METRIC = true;
    private static final int REAR = 0;
    private static final int ROW = 1;
    private static final int COL = 1;
    /** The test tables' warning row, 90 kPa: lean readings get fuel there also where they are flagged. */
    private static final int HIGH_ROW = 3;
    private static final String KEPT = " · measured before the edit";
    /** The line of a locked cell whose VE runs on another load than the trims, for as long as the tune has it so. */
    private static final String OTHER_LOAD = "No VE to type: the trims use another load";
    private static final String UNKNOWN = "ECU trim not known";

    private static VeAutotune rear() throws IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.ini();
        VeAutotune tune = new VeAutotune(ini, VeAutotuneTestModel.image(METRIC), ini.getVeAnalyzeMaps().get(0));
        tune.setLimits(VeLimits.DEFAULTS);
        return tune;
    }

    private static void feed(VeAutotune tune, double lambda, int frames) {
        for (int i = 0; i < frames; i++) {
            assertTrue(tune.sample(frame(METRIC, 2000, 50, lambda, lambda), true), () -> "rejected: " + tune.reason);
        }
    }

    private static VeAutotune locked(double lambda) throws IniParsingException {
        VeAutotune tune = rear();
        tune.setLocked(ROW, COL, true);
        feed(tune, lambda, VeAutotuneTestModel.FULL_FRAMES);
        return tune;
    }

    private static String line(VeAutotune tune, VeTableCells.View view) {
        VeTableCells cells = VeTestCells.of(VeLimits.DEFAULTS, tune);
        assertEquals(VeCockpit.LOCKED, VeCockpit.cellStatus(cells.source(), 0, ROW, COL).text, "the status stays");
        return VeCockpit.detail(cells.source(), 0, ROW, COL, view);
    }

    private static String line(VeAutotune tune) {
        return line(tune, VeTableCells.View.VE);
    }

    /** What the hover text adds to a locked cell's own sentence. */
    private static String hover(VeAutotune tune) {
        String sentence = VeTestCells.of(VeLimits.DEFAULTS, tune).sentence(0, ROW, COL);
        String own = "Locked: live tuning and Apply leave this cell's VE as it is until you unlock it, the console closes, "
            + "or until an ECU with another tune or other firmware is connected.";
        assertTrue(sentence.startsWith(own), sentence);
        return sentence.substring(own.length()).trim();
    }

    @Test
    void aLockedCellSaysTheVeThatWouldFitInEveryView() throws IniParsingException {
        String[][] cases = {{"0.894", "Reads 10.6 % rich · VE 44.7 would fit"}, {"1.08", "Reads 8.0 % lean · VE 54.0 would fit"},
            // 50.0 on a grid of 0.1: the VE that is there.
            {"1.0004", "Reads on target · this VE fits"}, {"0.9991", "Reads 0.1 % rich · this VE fits"},
            {"1.002", "Reads 0.2 % lean · VE 50.1 would fit"}};
        for (String[] c : cases) {
            VeAutotune tune = locked(Double.parseDouble(c[0]));
            assertEquals(c[1] + ".", hover(tune));
            for (VeTableCells.View view : VeTableCells.View.values()) {
                // Without the AFR difference the AFR error view adds to other lines: it belongs to that view's own number.
                assertEquals(c[1], line(tune, view), view.label);
            }
        }
    }

    /** Beyond what one reading measures the cell is at least that far off: no VE follows from that. */
    @Test
    void noVeWhereTheReadingSaysAtLeastThisFar() throws IniParsingException {
        assertEquals("Reads more than 30 % rich", line(locked(0.6)));
        assertEquals("Reads more than 30 % rich.", hover(locked(0.6)));
        assertEquals("Reads more than 45 % lean", line(locked(1.6)));
    }

    @Test
    void nothingWithoutEnoughDataNorOnACellThatIsNotLocked() throws IniParsingException {
        VeAutotune tune = rear();
        tune.setLocked(ROW, COL, true);
        assertEquals("", line(tune));
        assertEquals("", hover(tune));
        feed(tune, 0.9, 4);
        assertEquals("", line(tune), "too little for an error number");
        feed(tune, 0.9, 1);
        assertEquals("Reads 10.0 % rich · VE 45.0 would fit", line(tune), "the first number");
        tune.setLocked(ROW, COL, false);
        VeTableCells free = VeTestCells.of(VeLimits.DEFAULTS, tune);
        assertFalse(VeCockpit.detail(free.source(), 0, ROW, COL, VeTableCells.View.VE).contains("fit"));
        assertFalse(free.sentence(0, ROW, COL).contains("fit"));
    }

    /** Where the table ends the VE ends too, as every write does. */
    @Test
    void theVeStaysInsideTheTablesOwnBounds() throws IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.ini();
        ConfigurationImage image = VeAutotuneTestModel.image(METRIC);
        rear().writeVe(image, ROW, COL, 950);
        VeAutotune tune = new VeAutotune(ini, image, ini.getVeAnalyzeMaps().get(0));
        tune.setLimits(VeLimits.DEFAULTS);
        tune.setLocked(ROW, COL, true);
        Map<String, Double> frame = frame(METRIC, 2000, 50, 1.2, 1.2);
        frame.put("currentVe", 950.0);
        for (int i = 0; i < VeAutotuneTestModel.FULL_FRAMES; i++) {
            tune.sample(frame, true);
        }
        assertEquals("Reads 20.0 % lean · VE 999.0 would fit", line(tune));
    }

    /**
     * Outside a session, against the VE Apply writes in the same cell unlocked: the same VE while the ECU has no trims.
     * With trims Apply moves them in and clears them, and the VE named here leaves them where they are: the fuel is the
     * same.
     */
    @Test
    void theVeIsTheOneApplyWritesUnlocked() throws IniParsingException {
        for (double trim : TRIMS) {
            for (double off : new double[]{0.88, 0.97, 1.03, 1.12}) {
                VeAutotune[] twins = {rear(), rear()};
                for (VeAutotune tune : twins) {
                    tune.setTrims(VeAutotuneTestModel.trims(trim));
                }
                twins[1].setLocked(ROW, COL, true);
                for (VeAutotune tune : twins) {
                    feed(tune, trimmed(50, off, trim), VeAutotuneTestModel.FULL_FRAMES);
                }
                VeCellProposal free = twins[0].proposal(ROW, COL);
                String text = line(twins[1]);
                String at = "trim " + trim + ", off " + off + ": " + text + ", written " + free.newVe;
                assertEquals(VeCellProposal.Status.UPDATED, free.status, at);
                double named = named(text);
                if (trim == 0) {
                    assertEquals(VeTableCells.veText(free.newVe), VeTableCells.veText(named), at);
                }
                // Each rounded to the grid of 0.1 once.
                assertEquals(free.newVe, named * (1 + trim), 0.05 + 0.05 * (1 + trim) + 1e-9, at);
                assertEquals(50 * off, named, 0.05 + 1e-9, at);
            }
        }
    }

    // ---- with the trims the ECU has ----

    /** None, and the ones a tester's ECU had: a fuel trim that stays in the ECU whatever VE is typed in. */
    private static final double[] TRIMS = {0, 0.04, -0.03, -0.10, -0.20};

    /** A frame whose widebands read this lambda while the ECU applies this trim to both cylinders, at 2000 rpm. */
    private static Map<String, Double> trimmed(double kpa, double lambda, double trim) {
        Map<String, Double> frame = frame(METRIC, 2000, kpa, lambda, lambda);
        frame.put("ltftCorrecting", 1.0);
        frame.put("ltftCorrection1", 100 * trim);
        frame.put("ltftCorrection2", 100 * trim);
        return frame;
    }

    private static void feed(VeAutotune tune, Map<String, Double> frame, int frames) {
        for (int i = 0; i < frames; i++) {
            assertTrue(tune.sample(frame, true), () -> "rejected: " + tune.reason);
        }
    }

    private static final String NAMES = ".*VE ([0-9.]+) (?:would fit|fits).*";

    /** The VE a line names. */
    private static double named(String line) {
        assertTrue(line.matches(NAMES), line);
        return Double.parseDouble(line.replaceAll(NAMES, "$1"));
    }

    /** The last part of a line, for a trim large enough to name. */
    private static String part(double trim) {
        return Math.abs(trim) < 0.005 ? "" : VeCockpit.PARTS + "ECU trim " + (trim < 0 ? "-" : "+")
            + VeTableCells.amount(100 * trim) + " %";
    }

    /** The cells of one table as a preview, or in a live session that writes it. */
    private static VeTableCells cells(VeAutotune tune, boolean live) {
        return live ? VeTestCells.of(new VeLiveSession(Collections.singletonList(tune), new boolean[]{true},
            VeAutotuneTestModel.image(METRIC), VeLimits.DEFAULTS, true), VeLimits.DEFAULTS)
            : VeTestCells.of(VeLimits.DEFAULTS, tune);
    }

    /** The box's line of the locked cell in this row, the same in every view and at the end of the hover text. */
    private static String line(VeAutotune tune, int row, boolean live) {
        VeTableCells cells = cells(tune, live);
        String line = VeCockpit.detail(cells.source(), 0, row, COL, VeTableCells.View.VE);
        for (VeTableCells.View view : VeTableCells.View.values()) {
            assertEquals(line, VeCockpit.detail(cells.source(), 0, row, COL, view), view.label);
        }
        assertTrue(cells.sentence(0, row, COL).endsWith(line.isEmpty() ? "connected." : " " + line + "."),
            cells.sentence(0, row, COL));
        return line;
    }

    /** The number the VE view shows in the cell. */
    private static String shownVe(VeAutotune tune, int row, boolean live) {
        VeTableCells cells = cells(tune, live);
        cells.refresh((table, r, c) -> { });
        return cells.tables[0].text(VeTableCells.View.VE, row, COL);
    }

    /**
     * A line as it reads beside this number of the VE view: "this VE" only where that is the VE the cell holds. "VE after
     * Apply" has the trims moved into the VE, so there the line names the VE the cell holds, also after another one, and
     * says of the VE typed in that it fits.
     */
    private static String beside(String shown, double holds, String line) {
        String ve = VeTableCells.veText(holds);
        return shown.equals(ve) ? line : line.replace("this VE fits", "VE " + ve + " fits").replace(
            "VE " + ve + " would fit", "VE " + ve + " fits").replace("would fit", "would fit, now " + ve);
    }

    /**
     * Before Start the VE view shows the VE after Apply, with the trims moved into it: 45.0 where the cell holds 50.0
     * with a trim of -10 %. "This VE" beside that number would be read as the 45.0, which runs 10 % lean typed in; and a
     * VE that would fit beside that same number, or one below it for a lean cell, would seem to be there already.
     */
    @Test
    void theVeTheCellHoldsIsNamedWhereTheTableShowsAnotherOne() throws IniParsingException {
        Object[][] cases = {{-0.10, 1.0, "45.0", "Reads on target · VE 50.0 fits · ECU trim -10 %",
            "Reads on target · this VE fits · ECU trim -10 %"},
            {0.10, 1.10, "55.0", "Reads 10.0 % lean · VE 55.0 would fit, now 50.0 · ECU trim +10 %",
                "Reads 10.0 % lean · VE 55.0 would fit · ECU trim +10 %"},
            {-0.10, 0.90, "45.0", "Reads 10.0 % rich · VE 45.0 would fit, now 50.0 · ECU trim -10 %",
                "Reads 10.0 % rich · VE 45.0 would fit · ECU trim -10 %"},
            {0.10, 1.05, "55.0", "Reads 5.0 % lean · VE 52.5 would fit, now 50.0 · ECU trim +10 %",
                "Reads 5.0 % lean · VE 52.5 would fit · ECU trim +10 %"},
            {0.0, 1.10, "50.0", "Reads 10.0 % lean · VE 55.0 would fit", "Reads 10.0 % lean · VE 55.0 would fit"}};
        for (Object[] c : cases) {
            double trim = (Double) c[0];
            String at = "trim " + trim + ", lambda " + c[1];
            VeAutotune tune = rear();
            tune.setTrims(VeAutotuneTestModel.trims(trim), VeApplyPlan.FIRMWARE_REMOVE_LIMIT);
            tune.setLocked(ROW, COL, true);
            feed(tune, trimmed(50, (Double) c[1], trim), VeAutotuneTestModel.FULL_FRAMES);
            assertEquals(c[2], shownVe(tune, ROW, false), at + ", the VE after Apply");
            assertEquals(c[3], line(tune, ROW, false), at);
            assertEquals("50.0", shownVe(tune, ROW, true), at + ", the VE in the ECU");
            assertEquals(c[4], line(tune, ROW, true), at + ", live");
        }
    }

    /** The number kept through an edit names the VE the cell holds in the same way. */
    @Test
    void theKeptNumberNamesTheVeTheCellHolds() throws Exception, IniParsingException {
        for (String when : WHEN) {
            onTrims(VeAutotuneTestModel.ini(), VeAutotuneTestModel.image(METRIC), 0.10, rig -> {
                collect(rig, when, trimmed(50, 1.10, 0.10), 4);
                type(rig, ROW, COL, 52);
                assertEquals("VE 55.0 would fit" + (when.equals("before Start") ? ", now 52.0" : "") + KEPT, box(rig),
                    when);
                type(rig, ROW, COL, 55);
                assertEquals((when.equals("before Start") ? "VE 55.0 fits" : "VE 55.0 would fit") + KEPT, box(rig),
                    when + ", typed in");
            });
        }
    }

    /**
     * With closed loop on the wideband may read on target while the cell is off: the line says what the cell reads
     * without it. With closed loop off it is what the wideband reads.
     */
    @Test
    void withClosedLoopOnTheLineSaysWhatTheCellReadsWithoutIt() throws Exception, IniParsingException {
        String[][] cases = {{"0.85", "0", "Reads 15.0 % rich · VE 42.5 would fit",
            "15.0 % rich without closed loop · VE 42.5 would fit"},
            {"1.1", "0", "Reads 10.0 % lean · VE 55.0 would fit",
                "10.0 % lean without closed loop · VE 55.0 would fit"},
            {"1.0", "0", "Reads on target · this VE fits", "On target without closed loop · this VE fits"},
            {"0.85", "-0.10", "Reads 15.0 % rich · VE 42.5 would fit · ECU trim -10 %",
                "15.0 % rich without closed loop · VE 42.5 would fit · ECU trim -10 %"}};
        for (boolean loop : new boolean[]{false, true}) {
            for (String[] c : cases) {
                double needs = Double.parseDouble(c[0]);
                double trim = Double.parseDouble(c[1]);
                onTrims(VeAutotuneTestModel.suspendSettingsIni(), VeAutotuneTestModel.suspendSettings(
                    VeAutotuneTestModel.image(METRIC), false, loop, false, 0, false), trim, rig -> {
                    // The wideband on target: closed loop makes up for the rest.
                    Map<String, Double> frame = trimmed(50, loop ? 1 : needs, trim);
                    if (loop) {
                        for (String channel : new String[]{"Gego", "egoCorrectionForVeAnalyze",
                            "egoCorrectionForVeAnalyze2"}) {
                            frame.put(channel, 100 * needs);
                        }
                    }
                    collect(rig, "live", frame, 4);
                    assertEquals(c[loop ? 3 : 2], box(rig), "closed loop " + loop + ", needs " + needs + ", trim " + trim);
                });
            }
        }
        onTrims(VeAutotuneTestModel.suspendSettingsIni(), VeAutotuneTestModel.suspendSettings(
            VeAutotuneTestModel.image(METRIC), false, true, false, 0, false), 0, rig -> {
            collect(rig, "live", trimmed(50, 0.6, 0), 4);
            assertEquals("More than 30 % rich without closed loop", box(rig));
        });
    }

    /**
     * [tag:ve_trim_left_out] The hover text of a locked cell whose large negative trim Apply clears without moving it says
     * that the cell is locked, and what brings live tuning there: it never writes a locked cell.
     */
    @Test
    void theHoverOfALockedCellWithALeftOutTrimSaysLocked() throws IniParsingException {
        for (boolean lock : new boolean[]{true, false}) {
            VeAutotune tune = rear();
            tune.setTrims(VeAutotuneTestModel.trims(-0.20), VeApplyPlan.FIRMWARE_REMOVE_LIMIT);
            tune.setLocked(HIGH_ROW, COL, lock);
            feed(tune, trimmed(90, 1.0, -0.20), VeAutotuneTestModel.FULL_FRAMES);
            String own = "Apply clears the learned trim of -20 % here without moving it into the VE (a large trim at high load "
                + "may be wrong), so the cell gets 25 % more fuel until you ";
            String sentence = cells(tune, false).sentence(0, HIGH_ROW, COL);
            if (lock) {
                assertEquals("Locked. " + own + "unlock it and tune it live. Reads on target · this VE fits · ECU trim -20 %.",
                    sentence);
            } else {
                assertTrue(sentence.startsWith(own + "tune it live."), sentence);
            }
        }
    }

    /**
     * What the wideband reads against the target with the trims as they are, and the VE that brings it there while they
     * stay: one basis, outside a session and in one, at low load and in the warning row, where Apply leaves a trim this
     * large out of the VE ([tag:ve_trim_left_out]).
     */
    @Test
    void theLineGoesByTheTrimsAsTheyAre() throws IniParsingException {
        assertTrue(VeApplyPlan.isLeftOut(-0.20, true, VeApplyPlan.FIRMWARE_REMOVE_LIMIT), "Apply leaves it out at 90 kPa");
        Object[][] cases = {{0.0, 0.95, "Reads 5.0 % rich · VE 47.5 would fit"},
            {0.0, 1.0, "Reads on target · this VE fits"},
            {0.04, 1.0, "Reads on target · this VE fits · ECU trim +4 %"},
            {0.04, 0.96, "Reads 4.0 % rich · VE 48.0 would fit · ECU trim +4 %"},
            {-0.03, 1.02, "Reads 2.0 % lean · VE 51.0 would fit · ECU trim -3 %"},
            {-0.10, 1.0, "Reads on target · this VE fits · ECU trim -10 %"},
            {-0.10, 1.02, "Reads 2.0 % lean · VE 51.0 would fit · ECU trim -10 %"},
            {-0.10, 0.95, "Reads 5.0 % rich · VE 47.5 would fit · ECU trim -10 %"},
            {-0.20, 1.0, "Reads on target · this VE fits · ECU trim -20 %"},
            {-0.20, 1.04, "Reads 4.0 % lean · VE 52.0 would fit · ECU trim -20 %"},
            {-0.025, 1.0, "Reads on target · this VE fits · ECU trim -2.5 %"},
            {0.005, 1.0, "Reads on target · this VE fits · ECU trim +0.5 %"},
            {0.004, 1.0, "Reads on target · this VE fits"}, {-0.004, 1.0, "Reads on target · this VE fits"}};
        List<String> wrong = new ArrayList<>();
        for (boolean live : new boolean[]{false, true}) {
            for (int row : new int[]{ROW, HIGH_ROW}) {
                for (Object[] c : cases) {
                    double trim = (Double) c[0];
                    VeAutotune tune = rear();
                    tune.setTrims(VeAutotuneTestModel.trims(trim), VeApplyPlan.FIRMWARE_REMOVE_LIMIT);
                    tune.setLocked(row, COL, true);
                    feed(tune, trimmed(VeAutotuneTestModel.LOAD_BINS_KPA[row], (Double) c[1], trim),
                        VeAutotuneTestModel.FULL_FRAMES);
                    String line = line(tune, row, live);
                    if (!beside(shownVe(tune, row, live), 50, (String) c[2]).equals(line)) {
                        wrong.add((live ? "live" : "preview") + ", row " + row + ", trim " + trim + ", lambda " + c[1] + ": "
                            + line);
                    }
                }
            }
        }
        assertEquals(Collections.emptyList(), wrong);
    }

    /**
     * The number is right as it is used: on the simulated engine, with the ECU's trims left in place, the VE the line
     * names is typed into the cell, and the engine then runs on its target to half a step of the table's grid. Before
     * Start, live and after Stop; without closed loop, with a short-term one, and with the ECU's own, which learns the
     * trims: for that one the VE is a resting point, so once its short-term correction starts afresh nothing moves away.
     */
    @Test
    void theEngineRunsOnTargetWithTheVeTypedInAndTheTrimsLeft() throws IniParsingException {
        List<String> wrong = new ArrayList<>();
        int run = 0;
        for (int row : new int[]{ROW, HIGH_ROW}) {
            for (double trim : TRIMS) {
                for (double off : new double[]{0.94, 1.0, 1.05}) {
                    for (int loop = 0; loop < 3; loop++) {
                        String when = new String[]{"preview", "live", "after Stop"}[run++ % 3];
                        String at = when + ", row " + row + ", trim " + trim + ", reads " + off
                            + new String[]{", open loop", ", closed loop", ", learning loop"}[loop];
                        VeLiveDyno dyno = new VeLiveDyno(5, (c, rpm, load) -> off * (1 + trim), 0.3);
                        dyno.limit(VeLimits.DEFAULTS);
                        dyno.noise = 0;
                        dyno.trims = new double[][][]{VeAutotuneTestModel.trims(trim), VeAutotuneTestModel.trims(trim)};
                        dyno.stft = loop == 1;
                        dyno.closedLoop = loop == 2;
                        VeAutotune tune = dyno.tunes.get(REAR);
                        tune.setLocked(row, COL, true);
                        VeLiveDyno.Scenario hold = VeLiveDyno.hold(row, COL);
                        if (!when.equals("preview")) {
                            dyno.startLive();
                        }
                        dyno.run(hold, 6);
                        if (when.equals("after Stop")) {
                            dyno.writer.stop("Stopped.");
                        }
                        // As the pane reads them.
                        tune.setTrims(dyno.ramTrims()[REAR], VeApplyPlan.FIRMWARE_REMOVE_LIMIT);
                        String line = VeCockpit.detail((when.equals("live") ? VeTestCells.of(dyno.session, VeLimits.DEFAULTS)
                            : VeTestCells.of(VeLimits.DEFAULTS, tune)).source(), REAR, row, COL, VeTableCells.View.VE);
                        double old = tune.ve.values[row][COL];
                        double typed = line.contains("this VE fits") ? old : named(line);
                        if (dyno.writer != null) {
                            dyno.writer.stop("Stopped.");
                        }
                        dyno.ecu.uploadDelay = 0;
                        dyno.ecu.edit(image -> tune.writeVe(image, row, COL, typed));
                        if (loop == 2) {
                            // The trims stay as they were read; the short-term correction starts afresh once the
                            // wideband sees the new fuel.
                            dyno.flash = dyno.ramTrims();
                            dyno.keyCycle(2);
                        }
                        dyno.run(hold, 5);
                        double error = dyno.pointError(REAR, VeAutotuneTestModel.RPM_BINS[COL],
                            VeAutotuneTestModel.LOAD_BINS_KPA[row]);
                        // Half a step of the grid, and for a loop that corrects what its deadband leaves.
                        double within = 0.05 / typed + (loop == 0 ? 1e-6 : VeLiveDyno.STFT_DEADBAND);
                        if (!(Math.abs(error) <= within)) {
                            wrong.add(String.format(Locale.ROOT, "%s: VE %.1f, \"%s\": %.1f %% %s", at, old, line,
                                Math.abs(error) * 100, error < 0 ? "lean" : "rich"));
                        }
                    }
                }
            }
        }
        assertEquals(Collections.emptyList(), wrong, () -> "\n" + String.join("\n", wrong));
    }

    // ---- lean readings at high load that are flagged for exhaust reversion ----

    private static void flagged(VeAutotune tune, double lambda, double trim, int frames) {
        Map<String, Double> frame = trimmed(90, lambda, trim);
        for (int i = 0; i < frames; i++) {
            tune.learn(frame, lambda, lambda, null, null, true, true, VeAutotune.NOMINAL_FRAME_SECONDS);
        }
    }

    /**
     * [tag:ve_reversion_adds_fuel] In a warning row the tab adds fuel on flagged lean readings too: a locked cell there
     * goes by them where they ask for more than its clean ones, under the conditions the tab has.
     */
    @Test
    void aFlaggedLeanCellAtHighLoadNeverReadsOnTarget() throws IniParsingException {
        List<String> wrong = new ArrayList<>();
        for (boolean live : new boolean[]{false, true}) {
            for (double trim : new double[]{0, 0.04, -0.10}) {
                for (double clean : new double[]{1.0, 1.02, 0.97, Double.NaN}) {
                    VeAutotune[] twins = {rear(), rear()};
                    twins[1].setLocked(HIGH_ROW, COL, true);
                    for (VeAutotune tune : twins) {
                        tune.setTrims(VeAutotuneTestModel.trims(trim), VeApplyPlan.FIRMWARE_REMOVE_LIMIT);
                        if (!Double.isNaN(clean)) {
                            feed(tune, trimmed(90, clean, trim), 20);
                        }
                        // They ask for 10 % more than the VE in the table, which is what the tab goes by.
                        flagged(tune, 1.10 / (1 + trim), trim, 30);
                    }
                    VeCellProposal free = twins[0].proposal(HIGH_ROW, COL, trim, false, true);
                    assertTrue(VeAutotune.addsFuel(free), "the tab adds fuel: " + free.status + " " + free.newVe);
                    double reads = free.factor / (1 + trim);
                    String expected = beside(shownVe(twins[1], HIGH_ROW, live), 50, String.format(Locale.ROOT,
                        "Reads %.1f %% lean · VE %s would fit%s", (reads - 1) * 100,
                        VeTableCells.veText(Math.rint(500 * reads) / 10), part(trim)));
                    String line = line(twins[1], HIGH_ROW, live);
                    if (!expected.equals(line)) {
                        wrong.add((live ? "live" : "preview") + ", trim " + trim + ", clean " + clean + ": " + line
                            + ", the tab writes " + free.newVe + ", expected " + expected);
                    }
                    if (trim == 0 && !Double.isNaN(clean)) {
                        assertEquals(free.newVe, Math.rint(500 * reads) / 10, 1e-9, "all of the need: the data is enough");
                    }
                }
            }
        }
        assertEquals(Collections.emptyList(), wrong, () -> "\n" + String.join("\n", wrong));
    }

    /** Where the tab adds nothing on them the clean readings are what the cell goes by. */
    @Test
    void flaggedReadingsTheTabAddsNothingOnChangeNothing() throws IniParsingException {
        // Too few of them, lean by less than the 1 % that counts as done there, or no more lean than the clean ones.
        Object[][] cases = {{1.0, 1.10, 4, "Reads on target · this VE fits"}, {1.0, 1.008, 15, "Reads on target · this VE fits"},
            {1.06, 1.03, 30, "Reads 6.0 % lean · VE 53.0 would fit"}, {0.96, 0.90, 5, "Reads 4.0 % rich · VE 48.0 would fit"}};
        for (Object[] c : cases) {
            VeAutotune tune = rear();
            tune.setLocked(HIGH_ROW, COL, true);
            feed(tune, trimmed(90, (Double) c[0], 0), VeAutotuneTestModel.FULL_FRAMES);
            flagged(tune, (Double) c[1], 0, (Integer) c[2]);
            assertEquals(c[3], line(tune, HIGH_ROW, false), "clean " + c[0] + ", flagged " + c[1]);
            assertEquals(c[3], line(tune, HIGH_ROW, true), "clean " + c[0] + ", flagged " + c[1]);
        }
    }

    /**
     * The flagged readings run lean only by what the ECU's trim takes out: the tab adds nothing on them, and holds the
     * cell for reversion. The clean ones read on target; that the VE fits is not said.
     */
    @Test
    void aCellHeldForReversionThatReadsOnTargetIsNotSaidToFit() throws IniParsingException {
        for (double trim : new double[]{0, -0.10}) {
            VeAutotune[] twins = {rear(), rear()};
            twins[1].setLocked(HIGH_ROW, COL, true);
            for (VeAutotune tune : twins) {
                tune.setTrims(VeAutotuneTestModel.trims(trim), VeApplyPlan.FIRMWARE_REMOVE_LIMIT);
                feed(tune, trimmed(90, 1.0, trim), 20);
                flagged(tune, 0.99 / (1 + trim), trim, 30);
            }
            assertEquals(VeCellProposal.Status.REVERSION_HELD, twins[0].proposal(HIGH_ROW, COL).status);
            for (boolean live : new boolean[]{false, true}) {
                assertEquals("Reads on target" + part(trim), line(twins[1], HIGH_ROW, live));
            }
        }
    }

    /**
     * [tag:ve_kept_data_never_holds_fuel] A written cell in a warning row that is then locked: what it kept from before
     * the write asks for fuel, which the tab would add, while the readings since say on target; and the other way round.
     */
    @Test
    void aWrittenCellAtHighLoadGoesByWhicheverOfItsDataAsksForMoreFuel() throws IniParsingException {
        for (boolean live : new boolean[]{false, true}) {
            VeAutotune[] twins = {rear(), rear()};
            for (VeAutotune tune : twins) {
                feed(tune, trimmed(90, 1.12, 0), VeAutotuneTestModel.FULL_FRAMES);
                ConfigurationImage written = VeAutotuneTestModel.image(METRIC);
                tune.writeVe(written, HIGH_ROW, COL, 51);
                assertEquals(1, tune.reloadVe(written, 100).size());
                Map<String, Double> since = trimmed(90, 1.0, 0);
                since.put("currentVe", 51.0);
                for (int i = 0; i < 6; i++) {
                    assertTrue(tune.learn(since, 1.0, 1.0, null, null, false, true, VeAutotune.NOMINAL_FRAME_SECONDS,
                        101 + i * VeAutotune.NOMINAL_FRAME_SECONDS), () -> "rejected: " + tune.reason);
                }
            }
            twins[1].setLocked(HIGH_ROW, COL, true);
            VeCellProposal free = twins[0].proposal(HIGH_ROW, COL, 0, false, !live);
            assertTrue(VeAutotune.addsFuel(free), "the tab adds fuel: " + free.status + " " + free.newVe);
            String line = line(twins[1], HIGH_ROW, live);
            assertEquals(String.format(Locale.ROOT, "Reads %.1f %% lean · VE %s would fit", free.needPercent,
                VeTableCells.veText(Math.rint(510 * free.factor) / 10)), line);
        }
    }

    // ---- where no VE follows from a rich reading ----

    /** Set aside for exhaust reversion from 40 % of the cell's data on: the tab takes no fuel out, and no VE is named. */
    @Test
    void aRichCellHeldForReversionNamesNoVe() throws IniParsingException {
        for (double trim : new double[]{0, -0.10}) {
            for (int[] c : new int[][]{{15, 12, 0}, {15, 8, 1}}) {
                VeAutotune[] twins = {rear(), rear()};
                twins[1].setLocked(HIGH_ROW, COL, true);
                for (VeAutotune tune : twins) {
                    tune.setTrims(VeAutotuneTestModel.trims(trim), VeApplyPlan.FIRMWARE_REMOVE_LIMIT);
                    feed(tune, trimmed(90, 0.95, trim), c[0]);
                    flagged(tune, 0.80, trim, c[1]);
                }
                assertEquals(c[2] == 0, twins[0].proposal(HIGH_ROW, COL).status == VeCellProposal.Status.REVERSION_HELD);
                for (boolean live : new boolean[]{false, true}) {
                    assertEquals("Reads 5.0 % rich" + (c[2] == 0 ? "" : " · VE 47.5 would fit") + part(trim),
                        line(twins[1], HIGH_ROW, live));
                }
            }
        }
    }

    /**
     * [tag:ve_flagged_fuel_excess] Next to fuel added on flagged readings: no VE where that fuel explains the rich
     * reading, and the smaller removal the tab makes where it reads richer than that.
     */
    @Test
    void aRichCellNextToFlaggedFuelLosesOnlyWhatThatDoesNotExplain() throws IniParsingException {
        for (double trim : new double[]{0, -0.10, 0.04}) {
            for (Object[] c : new Object[][]{{0.985, "Reads 1.5 % rich"}, {0.94, "Reads 6.0 % rich · VE 47.9 would fit"}}) {
                VeAutotune[] twins = {rear(), rear()};
                twins[1].setLocked(HIGH_ROW, COL, true);
                for (VeAutotune tune : twins) {
                    tune.setTrims(VeAutotuneTestModel.trims(trim));
                    tune.flaggedFuelSent(HIGH_ROW, COL + 1, 50, 51, Double.NaN);
                    feed(tune, trimmed(90, (Double) c[0], trim), VeAutotuneTestModel.FULL_FRAMES);
                }
                if (trim == 0) {
                    assertEquals((Double) c[0] < 0.95 ? 47.9 : 50, twins[0].proposal(HIGH_ROW, COL).newVe, 1e-9, "the tab");
                }
                for (boolean live : new boolean[]{false, true}) {
                    assertEquals(beside(shownVe(twins[1], HIGH_ROW, live), 50, c[1] + part(trim)),
                        line(twins[1], HIGH_ROW, live), "trim " + trim);
                }
            }
        }
    }

    /**
     * On the simulated engine, noise and closed loop included: the same ride twice, once with the cell locked. At the
     * moment live tuning first writes the free cell, the locked one names that VE.
     */
    @Test
    void theVeIsTheOneLiveTuningWritesUnlocked() throws IniParsingException {
        for (boolean closedLoop : new boolean[]{false, true}) {
            for (double truth : new double[]{0.90, 0.96, 1.05, 1.12}) {
                String at = "truth " + truth + (closedLoop ? ", closed loop: " : ": ");
                VeLiveDyno[] dynos = new VeLiveDyno[2];
                List<double[]> writes = new ArrayList<>();
                Map<Integer, String> lines = new TreeMap<>();
                for (int i = 0; i < 2; i++) {
                    VeLiveDyno dyno = new VeLiveDyno(5, (c, rpm, load) -> truth, 0.3);
                    dyno.limit(VeLimits.DEFAULTS);
                    dyno.stft = closedLoop;
                    dynos[i] = dyno;
                    VeLiveDyno.Scenario hold = VeLiveDyno.hold(0, 0);
                    if (i == 0) {
                        dyno.onWrite = write -> {
                            if (write[1] == REAR && write[2] == 0 && write[3] == 0) {
                                writes.add(write);
                            }
                        };
                    } else {
                        dyno.tunes.get(REAR).setLocked(0, 0, true);
                    }
                    dyno.run(hold, 2);
                    dyno.startLive();
                    for (int tick = 0; tick < 400 && (i == 1 ? tick <= writes.size() * 400 : writes.isEmpty()); tick++) {
                        dyno.run(hold, VeLiveDyno.TICK);
                        if (i == 1 && dyno.time <= writes.get(0)[0] + 1e-6) {
                            lines.put(tick, VeCockpit.detail(VeTestCells.of(dyno.session, VeLimits.DEFAULTS).source(), REAR, 0,
                                0, VeTableCells.View.VE));
                        }
                    }
                }
                assertFalse(writes.isEmpty(), at + "the free cell was written");
                assertFalse(lines.isEmpty(), at);
                String last = new ArrayList<>(lines.values()).get(lines.size() - 1);
                double written = writes.get(0)[5];
                double named = Double.parseDouble(last.replaceAll(".* VE ([0-9.]+) would fit", "$1"));
                // The write lies up to one tick after the line, so a few noisy readings: at most one step of the grid.
                assertEquals(written, named, 0.1 + 1e-9, at + last);
                assertTrue(last.contains(truth < 1 ? " % rich · " : " % lean · "), at + last);
                assertEquals(writes.get(0)[4], dynos[1].tunes.get(REAR).ve.values[0][0], 1e-9,
                    at + "nothing is written into the locked cell");
            }
        }
    }

    // ---- the number stays while the operator types ----

    private interface OnRig {
        void run(VeAutotuneLivePaneTest.Rig rig);
    }

    /** Collected 8 % lean at cell 1/1 of both tables, which is locked in the rear one; live or as a preview. */
    private static void onLocked(boolean live, OnRig test) throws Exception, IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.ini();
        SwingUtilities.invokeAndWait(() -> {
            VeAutotuneLivePaneTest.Rig rig = new VeAutotuneLivePaneTest.Rig(ini, VeAutotuneTestModel.image(METRIC), null,
                new Node());
            rig.pane.resetConfirm = (parent, text) -> true;
            VeTableView view = rig.pane.tableView;
            view.cylinders[REAR].doClick();
            lock(rig, ROW, COL, true);
            rig.frames(lean(), 0.3);
            if (live) {
                rig.choice = new boolean[]{true, false};
                rig.pane.start.doClick();
                assertTrue(rig.pane.liveActive(), rig.notes.toString());
            } else {
                rig.pane.preview.doClick();
                assertTrue(rig.pane.collect.isSelected());
            }
            rig.frames(lean(), 4);
            assertEquals("Reads 8.0 % lean · VE 54.0 would fit", box(rig));
            test.run(rig);
        });
    }

    private static Map<String, Double> lean() {
        return frame(METRIC, 2000, 50, 1.08, 1.08);
    }

    private static void lock(VeAutotuneLivePaneTest.Rig rig, int row, int col, boolean on) {
        VeTableView view = rig.pane.tableView;
        JTable grid = view.grids.get(REAR).table;
        grid.changeSelection(grid.getRowCount() - 1 - row, col + 1, false, false);
        (on ? view.lock : view.unlock).actionPerformed(null);
        assertEquals(on, rig.pane.tunesForUnitTest().get(REAR).isLocked(row, col));
    }

    /** The line of the cell box for the locked cell, which the hover text ends with too. */
    private static String box(VeAutotuneLivePaneTest.Rig rig) {
        VeTableCells cells = rig.pane.tableView.cells();
        String line = VeCockpit.detail(cells.source(), REAR, ROW, COL, VeTableCells.View.VE);
        assertTrue(cells.sentence(REAR, ROW, COL).endsWith(line.isEmpty() ? "connected." : " " + line + "."),
            cells.sentence(REAR, ROW, COL));
        assertEquals(VeCockpit.LOCKED, VeCockpit.cellStatus(cells.source(), REAR, ROW, COL).text);
        return line;
    }

    /** The operator types a VE in Tuning. */
    private static void type(VeAutotuneLivePaneTest.Rig rig, int row, int col, double ve) {
        rig.ecu.edit(image -> rig.pane.tunesForUnitTest().get(REAR).writeVe(image, row, col, ve));
        rig.pane.refresh();
        assertEquals(ve, rig.pane.tunesForUnitTest().get(REAR).ve.values[row][col], 1e-9, "the tables took the edit");
    }

    @Test
    void theNumberStaysWhileTheOperatorTypesAndGivesWayToANewOne() throws Exception, IniParsingException {
        for (boolean live : new boolean[]{false, true}) {
            onLocked(live, rig -> {
                VeAutotune tune = rig.pane.tunesForUnitTest().get(REAR);
                // Step by step up to the number.
                for (double ve : new double[]{51, 52.5, 54}) {
                    type(rig, ROW, COL, ve);
                    assertEquals(0, tune.proposal(ROW, COL).weight, 0, "the edit cleared the readings");
                    assertEquals("VE 54.0 would fit" + KEPT, box(rig), "typed " + ve);
                    for (VeTableCells.View view : VeTableCells.View.values()) {
                        assertEquals("VE 54.0 would fit" + KEPT, VeCockpit.detail(rig.pane.tableView.cells().source(), REAR,
                            ROW, COL, view), view.label);
                    }
                }
                // The first new readings give no number yet; then the new one replaces it for good.
                boolean kept = false;
                for (int i = 0; i < 100 && box(rig).endsWith(KEPT); i++) {
                    rig.frames(lean(), VeAutotunePane.TEST_FRAME_SECONDS);
                    double weight = tune.proposal(ROW, COL).weight;
                    kept |= weight > 0 && box(rig).endsWith(KEPT);
                    assertEquals(weight < VeAutotune.MIN_WEIGHT, box(rig).endsWith(KEPT), box(rig) + ", weight " + weight);
                }
                assertTrue(kept, "shown while the first readings come in");
                assertEquals("Reads on target · this VE fits", box(rig));
                type(rig, ROW, COL, 60);
                assertEquals("VE 54.0 would fit" + KEPT, box(rig), "the newest number is the one kept");
            });
        }
    }

    /** An edit beside a locked cell clears its readings too. */
    @Test
    void anEditBesideTheCellKeepsItsNumber() throws Exception, IniParsingException {
        onLocked(false, rig -> {
            type(rig, ROW + 1, COL, 55);
            assertEquals(0, rig.pane.tunesForUnitTest().get(REAR).proposal(ROW, COL).weight, 0);
            assertEquals("VE 54.0 would fit" + KEPT, box(rig));
            assertEquals("", VeCockpit.detail(rig.pane.tableView.cells().source(), REAR, ROW, COL + 1,
                VeTableCells.View.VE), "a cell that is not locked keeps none");
        });
    }

    /** Kept for the operator's eyes: nothing learns, writes or counts from it. */
    @Test
    void theKeptNumberCountsForNothing() throws Exception, IniParsingException {
        onLocked(true, rig -> {
            type(rig, ROW, COL, 52);
            assertEquals("VE 54.0 would fit" + KEPT, box(rig));
            VeAutotune tune = rig.pane.tunesForUnitTest().get(REAR);
            VeCellProposal cell = rig.pane.tableView.cells().source().proposal(REAR, ROW, COL);
            assertEquals(VeCellProposal.Status.LOCKED, cell.status);
            assertEquals(52, cell.newVe, 0);
            assertTrue(Double.isNaN(VeTableCells.error(tune, ROW, COL, cell)), "no error number");
            rig.pane.tableView.cells().invalidate();
            rig.pane.tableView.refresh();
            VeTableCells.Table table = rig.pane.tableView.cells().tables[REAR];
            assertEquals("", table.text(VeTableCells.View.ERROR, ROW, COL));
            assertEquals("", table.text(VeTableCells.View.TODO, ROW, COL));
            // The engine stands: whatever live tuning does in ten seconds, the cell keeps the operator's value.
            int edits = rig.ecu.edits;
            rig.frames(frame(METRIC, 0, 100, 1.0, 1.0), 10);
            assertEquals(edits, rig.ecu.edits, "nothing is written");
            assertEquals(52, rig.rear(ROW, COL), 1e-9);
        });
    }

    @Test
    void theKeptNumberGoesOnUnlockAndResetData() throws Exception, IniParsingException {
        onLocked(false, rig -> {
            type(rig, ROW, COL, 52);
            assertEquals("VE 54.0 would fit" + KEPT, box(rig));
            lock(rig, ROW, COL, false);
            assertFalse(rig.pane.tableView.cells().sentence(REAR, ROW, COL).contains("fit"));
            lock(rig, ROW, COL, true);
            assertEquals("", box(rig), "locked again it starts without one");
        });
        onLocked(false, rig -> {
            type(rig, ROW, COL, 52);
            rig.pane.collect.setSelected(false);
            assertEquals("VE 54.0 would fit" + KEPT, box(rig));
            rig.pane.reset.doClick();
            assertTrue(rig.pane.tunesForUnitTest().get(REAR).isLocked(ROW, COL), "the lock stays");
            assertEquals("", box(rig));
        });
    }

    @Test
    void theKeptNumberGoesWithAnotherTuneOrAChangedAxis() throws Exception, IniParsingException {
        onLocked(false, rig -> {
            type(rig, ROW, COL, 52);
            assertEquals("VE 54.0 would fit" + KEPT, box(rig));
            // The last RPM breakpoint of the rear table.
            rig.ecu.edit(image -> image.getByteBuffer(8, 2).putShort((short) 5200));
            rig.pane.refresh();
            assertEquals(5200, rig.pane.tunesForUnitTest().get(REAR).ve.x[4], 1e-9, "the axis moved");
            assertEquals("", VeCockpit.detail(rig.pane.tableView.cells().source(), REAR, ROW, COL, VeTableCells.View.VE));
        });
        // A tune loaded in Tuning is no edit, whether the tab sees its VE during the review or right after it.
        for (boolean during : new boolean[]{true, false}) {
            onLocked(false, rig -> {
                type(rig, ROW, COL, 52);
                rig.context.setTuneReviewInProgress(true);
                rig.pane.refresh();
                assertEquals("VE 54.0 would fit" + KEPT, box(rig), "a review alone changes nothing");
                rig.context.setTuneReviewInProgress(during);
                type(rig, ROW, COL, 47);
                assertEquals("", box(rig), "during " + during);
                rig.context.setTuneReviewInProgress(false);
                rig.pane.refresh();
                rig.frames(lean(), 4);
                assertTrue(box(rig).startsWith("Reads "), box(rig));
                double fits = Double.parseDouble(box(rig).replaceAll(".* VE ([0-9.]+) would fit", "$1"));
                type(rig, ROW, COL, 50);
                assertEquals("VE " + VeTableCells.veText(fits) + " would fit" + KEPT, box(rig), "an edit after it");
            });
        }
    }

    // ---- on the pane, with the ECU's trims ----

    private interface OnTrimmedRig {
        void run(VeAutotuneLivePaneTest.Rig rig);
    }

    /** A pane whose ECU holds these trims, cell 1/1 locked in the rear table. */
    private static void onTrims(IniFileModel ini, ConfigurationImage image, double trim, OnTrimmedRig test) throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            VeAutotuneLivePaneTest.Rig rig = new VeAutotuneLivePaneTest.Rig(ini, VeAutotuneTestModel.ltftCorrecting(image),
                new double[][][]{VeAutotuneTestModel.trims(trim), VeAutotuneTestModel.trims(trim)}, new Node());
            rig.pane.resetConfirm = (parent, text) -> true;
            rig.pane.tableView.cylinders[REAR].doClick();
            lock(rig, ROW, COL, true);
            test.run(rig);
        });
    }

    /** Collects at the locked cell outside live tuning, live, or live and then stopped. */
    private static void collect(VeAutotuneLivePaneTest.Rig rig, String when, Map<String, Double> frame, double seconds) {
        rig.frames(frame, 0.3);
        if (when.equals("before Start")) {
            rig.pane.preview.doClick();
        } else {
            rig.choice = new boolean[]{true, false};
            rig.pane.start.doClick();
            assertTrue(rig.pane.liveActive(), rig.notes.toString());
        }
        rig.frames(frame, seconds);
        if (when.equals("after Stop")) {
            rig.pane.start.doClick();
            assertFalse(rig.pane.liveActive());
            rig.frames(frame, 0.3);
        }
    }

    private static final String[] WHEN = {"before Start", "live", "after Stop"};

    /**
     * The number typed in on the pane, before Start, live and after Stop, with the ECU's trims left where they are: the
     * wideband then reads on target and the line says so. The AFR error view's own number counts the trims while live
     * ([tag:ve_done_measured]); the last part of the line says why the two differ.
     */
    @Test
    void onThePaneTheVeTypedInReadsOnTargetWithTheTrimsLeft() throws Exception, IniParsingException {
        List<String> wrong = new ArrayList<>();
        for (double trim : TRIMS) {
            for (String when : WHEN) {
                for (Object[] c : new Object[][]{{0.95, "Reads 5.0 % rich · VE 47.5 would fit"},
                    {1.04, "Reads 4.0 % lean · VE 52.0 would fit"}, {1.0, "Reads on target · this VE fits"}}) {
                    onTrims(VeAutotuneTestModel.ini(), VeAutotuneTestModel.image(METRIC), trim, rig -> {
                        String at = when + ", trim " + trim + ", reads " + c[0] + ": ";
                        Map<String, Double> frame = trimmed(50, (Double) c[0], trim);
                        collect(rig, when, frame, 4);
                        String line = box(rig);
                        if (!(beside(rig.pane.tableView.textForUnitTest(REAR, VeTableCells.View.VE, ROW, COL), 50, (String) c[1])
                            + part(trim)).equals(line)) {
                            wrong.add(at + line);
                        }
                        double typed = line.contains("this VE") ? 50 : named(line);
                        type(rig, ROW, COL, typed);
                        if (typed != 50) {
                            if (!beside(rig.pane.tableView.textForUnitTest(REAR, VeTableCells.View.VE, ROW, COL), typed,
                                "VE " + VeTableCells.veText(typed) + " would fit" + KEPT).equals(box(rig))) {
                                wrong.add(at + "kept: " + box(rig));
                            }
                        }
                        if (!rig.pane.collect.isSelected()) {
                            rig.pane.preview.doClick();
                        }
                        rig.frames(frame, 4);
                        if (!(beside(rig.pane.tableView.textForUnitTest(REAR, VeTableCells.View.VE, ROW, COL), typed,
                            "Reads on target · this VE fits") + part(trim)).equals(box(rig))) {
                            wrong.add(at + "after VE " + typed + ": " + box(rig));
                        }
                        double counted = rig.pane.liveActive() ? 100 * trim : 0;
                        assertEquals(VeTableCells.errorText(counted), rig.pane.tableView.textForUnitTest(REAR,
                            VeTableCells.View.ERROR, ROW, COL), at + "the AFR error view's own number");
                    });
                }
            }
        }
        assertEquals(Collections.emptyList(), wrong, () -> "\n" + String.join("\n", wrong));
    }

    /**
     * A trim is or may be in the ECU and its value is not known: no reading against the target follows from what is
     * measured, and no VE is named. The read of the trims failed; the ECU does not say which trim it applied to a
     * reading; or the VE runs on another load than the trims ([tag:ve_trim_other_load]), which no read changes, so the
     * line gives that reason.
     */
    @Test
    void noVeWhereTheTrimIsNotKnown() throws Exception, IniParsingException {
        Map<String, Double> frame = trimmed(50, 1.0, -0.10);
        for (String when : WHEN) {
            onTrims(VeAutotuneTestModel.ini(), VeAutotuneTestModel.image(METRIC), -0.10, rig -> {
                rig.ecu.readWorks = false;
                rig.pane.readTrims();
                collect(rig, when, frame, 4);
                assertEquals(UNKNOWN, box(rig), when);
                type(rig, ROW, COL, 51);
                assertEquals("", box(rig), when + ": an edit keeps no number either");
                rig.ecu.readWorks = true;
                rig.stopped();
                if (!rig.pane.collect.isSelected()) {
                    rig.pane.preview.doClick();
                }
                rig.frames(frame, 6);
                // 51 typed in where 50 was on target.
                assertEquals(beside(rig.pane.tableView.textForUnitTest(REAR, VeTableCells.View.VE, ROW, COL), 51,
                    "Reads 2.0 % rich · VE 50.0 would fit · ECU trim -10 %"), box(rig), when + ": once they are read");
            });
            ConfigurationImage override = VeAutotuneTestModel.image(METRIC);
            override.getContent()[138] = 2;
            onTrims(VeAutotuneTestModel.ini(), override, -0.10, rig -> {
                collect(rig, when, frame, 4);
                assertEquals(OTHER_LOAD, box(rig), when + ", VE override");
                rig.stopped();
                rig.pane.readTrims();
                assertEquals(OTHER_LOAD, box(rig), when + ", VE override, the trims read once more");
            });
            onTrims(VeAutotuneTestModel.noAppliedTrimIni(), VeAutotuneTestModel.image(METRIC), -0.10, rig -> {
                collect(rig, when, frame, 4);
                assertEquals(UNKNOWN, box(rig), when + ", applied trim not reported");
            });
        }
    }

    /**
     * Where the ECU goes on learning in a cell its trim there moves away from the one read: with the engine running the
     * tab reads the trims on and on for a locked cell, live or not, and names no VE where those reads fail.
     */
    @Test
    void noVeWhereTheEcuMayHaveLearnedOnSinceTheTrimsWereRead() throws Exception, IniParsingException {
        onTrims(VeAutotuneTestModel.ini(), VeAutotuneTestModel.image(METRIC), 0, rig -> {
            collect(rig, "before Start", trimmed(50, 1.0, 0), 4);
            assertEquals("Reads on target · this VE fits", box(rig));
            // The ECU learns 8 % out here while the wideband stays on target.
            rig.ecu.trims = new double[][][]{VeAutotuneTestModel.trims(-0.08), VeAutotuneTestModel.trims(-0.08)};
            rig.frames(trimmed(50, 1.0, -0.08), 20);
            assertEquals("Reads on target · this VE fits · ECU trim -8 %", box(rig));
            // The reads fail from here on.
            rig.ecu.readWorks = false;
            rig.frames(trimmed(50, 1.0, -0.08), 20);
            assertEquals(UNKNOWN, box(rig), "reads failing");
            // Read again once the engine stops, and the number is there for the operator who types with it standing.
            rig.ecu.readWorks = true;
            rig.stopped();
            assertTrue(box(rig).endsWith(" · ECU trim -8 %"), box(rig));
            assertTrue(box(rig).startsWith("Reads "), box(rig));
        });
        onTrims(VeAutotuneTestModel.ini(), VeAutotuneTestModel.image(METRIC), 0, rig -> {
            collect(rig, "live", trimmed(50, 1.0, 0), 4);
            rig.ecu.trims = new double[][][]{VeAutotuneTestModel.trims(-0.08), VeAutotuneTestModel.trims(-0.08)};
            rig.frames(trimmed(50, 1.0, -0.08), 30);
            assertTrue(box(rig).endsWith(" · ECU trim -8 %"), "live tuning reads them on and on: " + box(rig));
            // The reads fail from here on.
            rig.ecu.readWorks = false;
            rig.frames(trimmed(50, 1.0, -0.08), 20);
            assertEquals(UNKNOWN, box(rig), "live, reads failing");
        });
    }

    /** With the ECU's trim correction off no trim counts: the number is there although no trim was ever read. */
    @Test
    void trimsTheEcuDoesNotApplyHoldNothingBack() throws Exception, IniParsingException {
        onLocked(true, rig -> {
            rig.frames(lean(), 30);
            assertEquals("Reads 8.0 % lean · VE 54.0 would fit", box(rig));
        });
    }

    // ---- in the box ----

    /**
     * Short of room the line first loses the words that carry nothing, then the ECU's trim, then the reading; the VE
     * itself is never cut, nor the VE the cell holds taken off it.
     */
    @Test
    void aNarrowBoxKeepsTheVe() {
        JLabel label = new JLabel();
        FontMetrics metrics = label.getFontMetrics(label.getFont());
        String[][] cases = {{"Reads 10.7 % rich · VE 64.6 would fit · ECU trim -10 %",
            "10.7 % rich · VE 64.6 would fit · ECU trim -10 %", "10.7 % rich · VE 64.6 would fit", "VE 64.6 would fit"},
            {"Reads 0.2 % lean · this VE fits · ECU trim +4 %", "0.2 % lean · this VE fits · ECU trim +4 %",
                "0.2 % lean · this VE fits", "this VE fits"},
            {"Reads on target · VE 80.8 fits · ECU trim -10 %", "On target · VE 80.8 fits · ECU trim -10 %",
                "On target · VE 80.8 fits", "VE 80.8 fits"},
            {"Reads 10.0 % lean · VE 55.0 would fit, now 50.0 · ECU trim +10 %",
                "10.0 % lean · VE 55.0 would fit, now 50.0 · ECU trim +10 %", "10.0 % lean · VE 55.0 would fit, now 50.0",
                "VE 55.0 would fit, now 50.0"},
            {"15.0 % rich without closed loop · VE 42.5 would fit · ECU trim -10 %",
                "15.0 % rich · VE 42.5 would fit · ECU trim -10 %", "15.0 % rich · VE 42.5 would fit", "VE 42.5 would fit"},
            {"On target without closed loop · this VE fits", "On target · this VE fits", "this VE fits"},
            {"Reads more than 30 % rich · ECU trim -2.5 %", "More than 30 % rich · ECU trim -2.5 %", "More than 30 % rich"},
            {"More than 30 % rich without closed loop", "More than 30 % rich"},
            {"Reads 5.0 % rich · ECU trim -10 %", "5.0 % rich · ECU trim -10 %", "5.0 % rich"}, {"ECU trim not known"},
            {OTHER_LOAD},
            {"VE 64.6 would fit · measured before the edit", "VE 64.6 would fit · before the edit", "VE 64.6 would fit"},
            {"VE 64.6 would fit, now 50.0 · measured before the edit", "VE 64.6 would fit, now 50.0 · before the edit",
                "VE 64.6 would fit, now 50.0"}};
        for (String[] shorter : cases) {
            for (String shown : shorter) {
                assertEquals(shown, VeCellTarget.fitted(shorter[0], metrics, metrics.stringWidth(shown)), shown);
            }
            for (int i = 1; i < shorter.length; i++) {
                assertEquals(shorter[i], VeCellTarget.fitted(shorter[0], metrics, metrics.stringWidth(shorter[i - 1]) - 1));
            }
        }
    }
}
