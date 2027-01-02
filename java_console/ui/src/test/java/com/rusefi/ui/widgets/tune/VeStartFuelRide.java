package com.rusefi.ui.widgets.tune;

import com.opensr5.ConfigurationImage;
import com.opensr5.ini.IniFileModel;
import com.rusefi.core.preferences.storage.Node;
import com.rusefi.ini.reader.IniParsingException;

import javax.swing.SwingUtilities;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.frame;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The real pane on an engine whose ECU learned a trim in every cell before Start. A cell's fuel is VE x (1 + trim); the
 * lambda of every frame follows from it and the fuel the cell needs. The ECU has a flash for the tune and one for the
 * trims, so a key cycle brings back what was burned and saved. It learns only what a test says ({@link #learned}).
 */
final class VeStartFuelRide {
    static final int REAR = 0;
    static final int FRONT = 1;
    static final int ROWS = VeAutotuneTestModel.LOAD_BINS_KPA.length;
    static final int COLS = VeAutotuneTestModel.RPM_BINS.length;
    /** The VE tables' grid. */
    static final double GRID = 0.1;
    /**
     * 50 kPa, 2000 RPM: the session rides it. It needs 6 % more fuel than at Start, or 16 % where its trim takes fuel
     * out, as a session tunes the VE without the trims.
     */
    static final int[] SESSION = {1, 1};
    /** 70 kPa, 3000 RPM: the preview rides it. It needs 5 % more fuel than at Start. */
    static final int[] PREVIEW = {2, 2};
    /** 50 kPa, 4000 RPM: no ride changes it. */
    static final int[] NEVER = {1, 3};
    /** 90 kPa, 4000 RPM, high load: never ridden. */
    static final int[] HIGH = {3, 3};
    private static final double DT = VeAutotunePane.TEST_FRAME_SECONDS;

    final VeAutotuneLivePaneTest.Rig rig;
    final Node settings;
    ConfigurationImage flash;
    double[][][] flashTrims;
    int burns;
    /** The ECU writes its trims to flash when asked; else, as with USB holding the SD card, it does not. */
    boolean storesTrims = true;
    private int savesSeen;
    final double[][][] need = new double[2][ROWS][COLS];
    /** Every cell's fuel at Start ({@link #start}). */
    double[][][] startFuel;
    /** The questions of Restore, in order. */
    final List<String> asked = new ArrayList<>();
    /** What every frame says about the ECU's load of its stored trims; empty for a firmware that does not say. */
    final Map<String, Double> load = new java.util.HashMap<>();
    private int steps;
    /** What the ECU says of the time since its power-up, in seconds; goes back to 0 with a restart. */
    double up;

    interface Body {
        void run(VeStartFuelRide ride) throws Exception, IniParsingException;
    }

    /** Trims about this large, in percent, in every cell of both banks, no two the same, as learned ones are. */
    static double[][][] trims(double percent) {
        double[][][] trims = {VeAutotuneTestModel.trims(percent / 100), VeAutotuneTestModel.trims(percent / 100)};
        for (int bank = 0; bank < 2 && percent != 0; bank++) {
            for (int row = 0; row < ROWS; row++) {
                for (int col = 0; col < COLS; col++) {
                    trims[bank][row][col] += 0.000137 * (row * COLS + col) + 0.0000311 * bank;
                }
            }
        }
        return trims;
    }

    static void on(double[][][] trims, Body body) throws Exception, IniParsingException {
        on(trims, true, new Node(), body);
    }

    /** @param applied the tune has "Apply Correction" on: the ECU counts its trims in the fuel */
    static void on(double[][][] trims, boolean applied, Node settings, Body body)
            throws Exception, IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.suspendSettingsIni();
        SwingUtilities.invokeAndWait(() -> {
            try {
                body.run(new VeStartFuelRide(ini, trims, applied, settings));
            } catch (Exception | IniParsingException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private VeStartFuelRide(IniFileModel ini, double[][][] trims, boolean applied, Node settings) {
        ConfigurationImage image = VeAutotuneTestModel.image(true);
        if (applied) {
            image = VeAutotuneTestModel.ltftCorrecting(image);
        }
        image = VeAutotuneTestModel.suspendSettings(image, false, false, false, 0, false);
        VeLimits.DEFAULTS.save(settings);
        this.settings = settings;
        rig = new VeAutotuneLivePaneTest.Rig(ini, image, trims, settings);
        flash = image.clone();
        flashTrims = VeApplySequenceTest.FakeEcu.copy(trims);
        rig.pane.statusClock = () -> rig.time;
        rig.pane.wallClock = () -> Math.round(rig.time * 1000);
        rig.confirmAnswer = true;
        rig.ecu.running = true;
        rig.ecu.burner = burned -> {
            burns++;
            flash = burned;
            rig.context.publishTuneBurn(burned.clone());
        };
        rig.pane.chooser = (parent, initial, planFor) -> initial;
        VeLiveWindow.Confirm restore = rig.pane.restoreConfirm;
        rig.pane.restoreConfirm = (parent, text) -> {
            asked.add(text);
            return restore.confirm(parent, text);
        };
        for (int table = 0; table < 2; table++) {
            for (int row = 0; row < ROWS; row++) {
                for (int col = 0; col < COLS; col++) {
                    need[table][row][col] = fuel(table, row, col);
                }
            }
            need[table][SESSION[0]][SESSION[1]] *= trims[table][SESSION[0]][SESSION[1]] < 0 ? 1.16 : 1.06;
            need[table][PREVIEW[0]][PREVIEW[1]] *= 1.05;
        }
        rig.pane.refresh();
    }

    double ve(int table, int[] cell) {
        return ve(table, cell[0], cell[1]);
    }

    double ve(int table, int row, int col) {
        return veIn(rig.ecu.ram, table, row, col);
    }

    static double veIn(ConfigurationImage image, int table, int row, int col) {
        return image.getByteBuffer(at(table, row, col), 2).getShort() / 10.0;
    }

    private static int at(int table, int row, int col) {
        return (table == REAR ? 18 : 58) + (row * COLS + col) * 2;
    }

    /** The tune in the ECU has "Apply Correction" on. */
    private boolean applied() {
        return (rig.ecu.ram.getContent()[139] & 4) != 0;
    }

    private double trim(int table, int row, int col) {
        // The tune's fuel bank of the cylinder, 0 or 1 as stored.
        return applied() ? rig.ecu.trims[rig.ecu.ram.getContent()[141 + table]][row][col] : 0;
    }

    double fuel(int table, int row, int col) {
        return ve(table, row, col) * (1 + trim(table, row, col));
    }

    /** The cell's fuel now against Start, in percent. */
    double percent(int table, int[] cell) {
        return 100 * (fuel(table, cell[0], cell[1]) / startFuel[table][cell[0]][cell[1]] - 1);
    }

    /** Every cell of both cylinders has the fuel it had at Start, as near as the VE table's grid allows. */
    void assertFuelOfStart(String when) {
        for (int table = 0; table < 2; table++) {
            for (int row = 0; row < ROWS; row++) {
                for (int col = 0; col < COLS; col++) {
                    assertFuelOfStart(when, table, row, col);
                }
            }
        }
    }

    void assertFuelOfStart(String when, int table, int row, int col) {
        assertEquals(startFuel[table][row][col] / (1 + trim(table, row, col)), ve(table, row, col), GRID / 2 + 1e-6,
            when + ": table " + table + " row " + row + " column " + col + " fuel " + fuel(table, row, col)
                + " at Start " + startFuel[table][row][col]);
    }

    private void show(Map<String, Double> frame) {
        up += DT;
        frame.putAll(load);
        if (!load.isEmpty()) {
            frame.put(VeLtftTrims.UPTIME, up);
        }
        rig.pane.showFrame(frame);
        rig.time += DT;
        rig.ecu.pump(rig.time);
        rig.pane.tickLive(rig.time);
        rig.pane.tickApply(rig.time);
        rig.pane.tickDebt(rig.time);
        if (++steps % 5 == 0) {
            rig.pane.refresh();
        }
        if (rig.ecu.saves != savesSeen) {
            savesSeen = rig.ecu.saves;
            if (storesTrims) {
                flashTrims = VeApplySequenceTest.FakeEcu.copy(rig.ecu.trims);
            }
        }
    }

    /** The engine held at a cell. */
    void hold(int[] cell, double seconds) {
        rig.ecu.running = true;
        for (double t = 0; t < seconds - 1e-9; t += DT) {
            Map<String, Double> frame = frame(true, VeAutotuneTestModel.RPM_BINS[cell[1]],
                VeAutotuneTestModel.LOAD_BINS_KPA[cell[0]],
                need[REAR][cell[0]][cell[1]] / fuel(REAR, cell[0], cell[1]),
                need[FRONT][cell[0]][cell[1]] / fuel(FRONT, cell[0], cell[1]));
            frame.put("currentVe", ve(REAR, cell));
            frame.put("ve2value", ve(FRONT, cell));
            frame.put("ltftCorrecting", applied() ? 1.0 : 0.0);
            frame.put("ltftCorrection1", 100 * trim(REAR, cell[0], cell[1]));
            frame.put("ltftCorrection2", 100 * trim(FRONT, cell[0], cell[1]));
            show(frame);
        }
    }

    /** The engine stands with the ignition on; the tab reads the trims again then. */
    void engineStops() {
        rig.ecu.running = false;
        for (int i = 0; i < 20; i++) {
            Map<String, Double> frame = frame(true, 0, 100, 1, 1);
            frame.put("TPSValue", 0.0);
            frame.put("ltftCorrecting", applied() ? 1.0 : 0.0);
            show(frame);
        }
        rig.pane.refresh();
    }

    /** Start live tuning, with every cell's fuel of that moment noted. */
    void start() {
        noteFuel();
        rig.pane.start.doClick();
        assertTrue(rig.pane.liveActive(), rig.notes + " " + rig.pane.liveState.getText());
    }

    /** Every cell's fuel now is the one of Start. */
    void noteFuel() {
        startFuel = new double[2][ROWS][COLS];
        for (int table = 0; table < 2; table++) {
            for (int row = 0; row < ROWS; row++) {
                for (int col = 0; col < COLS; col++) {
                    startFuel[table][row][col] = fuel(table, row, col);
                }
            }
        }
    }

    void stop() {
        rig.pane.start.doClick();
        assertFalse(rig.pane.liveActive());
        hold(NEVER, 1);
        rig.pane.refresh();
    }

    /** Start, a ride at one cell that needs more fuel, Stop. */
    void session() {
        hold(NEVER, 2);
        start();
        hold(SESSION, 20);
        hold(NEVER, 1);
        stop();
        assertTrue(ve(REAR, SESSION) > 51, "the session added fuel: " + ve(REAR, SESSION));
    }

    /** What the ECU learned: this trim, as a fraction, in the cell of both banks. */
    void learned(int[] cell, double trim) {
        rig.ecu.trims[REAR][cell[0]][cell[1]] = trim;
        rig.ecu.trims[FRONT][cell[0]][cell[1]] = trim;
    }

    /** Preview only, and a ride at one cell. */
    void collect() {
        rig.pane.preview.doClick();
        hold(PREVIEW, 25);
        rig.pane.preview.doClick();
        hold(NEVER, 2);
    }

    /** Preview only, a ride at one cell, and Apply to ECU with the engine stopped. */
    void apply() {
        collect();
        engineStops();
        assertTrue(rig.pane.apply.isEnabled(), rig.pane.applyBlocked());
        rig.pane.apply.doClick();
        engineStops();
        assertEquals(VeApplySequence.Phase.APPLIED, rig.pane.sequence.phase(), rig.notes.toString());
    }

    /** Move trims with the engine stopped. */
    void moveTrims() {
        engineStops();
        assertTrue(rig.pane.moveTrims.isEnabled(), rig.pane.moveTrimsBlocked());
        rig.pane.moveTrims.doClick();
        engineStops();
        assertEquals(VeApplySequence.Phase.APPLIED, rig.pane.sequence.phase(), rig.notes.toString());
    }

    /** Presses Restore starting VE, and what comes of it. */
    void pressRestore() {
        assertTrue(rig.pane.restore.isEnabled());
        rig.pane.restore.doClick();
        if (rig.ecu.running) {
            hold(NEVER, 1);
        } else {
            engineStops();
        }
    }

    /** Restore starting VE, which the ECU takes and Tuning burns. */
    void restore() {
        pressRestore();
        assertEquals(VeLiveWriter.State.RESTORED, rig.pane.writer.state(), rig.pane.liveState.getText());
        assertArrayEquals(rig.ecu.ram.getContent(), flash.getContent(), "burned");
    }

    void burn() {
        rig.pane.burn.doClick();
        engineStops();
        assertArrayEquals(rig.ecu.ram.getContent(), flash.getContent(), "burned");
    }

    /** Undo in Tuning back to this tune. */
    void undoTo(ConfigurationImage before) {
        rig.ecu.edit(image -> System.arraycopy(before.getContent(), 0, image.getContent(), 0,
            before.getContent().length));
        engineStops();
    }

    /** The ignition goes off and on: the ECU runs what its flash holds, and Tuning takes that tune. */
    void keyCycle() {
        restarts(flash.clone());
    }

    /** The ECU restarts with its stored trims; Tuning ends up with this working tune in it. */
    void restarts(ConfigurationImage working) {
        rig.disconnect();
        rig.pane.refresh();
        rig.ecu.connection = new Object();
        rig.ecu.ram = working.clone();
        rig.ecu.working = working.clone();
        rig.ecu.trims = VeApplySequenceTest.FakeEcu.copy(flashTrims);
        up = 0;
        rig.link();
        rig.context.fireConfigImageChanged(rig.ecu.working);
        rig.pane.refresh();
        engineStops();
    }

    /** The link drops and comes back under an ECU that runs on: VE, trims and uptime are what they were. */
    void linkDrops() {
        rig.disconnect();
        rig.pane.refresh();
        rig.ecu.connection = new Object();
        rig.link();
        rig.context.fireConfigImageChanged(rig.ecu.working);
        rig.pane.refresh();
    }

    /** A line of the tab as plain text. */
    static String plain(String text) {
        return VeMessageArea.plain(text).replace('\u00a0', ' ').replace('\n', ' ');
    }

    /** The same trim in both banks' cell, others as they are. */
    static double[][][] with(double[][][] trims, int[] cell, double trim) {
        double[][][] copy = Arrays.stream(trims).map(bank -> Arrays.stream(bank).map(double[]::clone)
            .toArray(double[][]::new)).toArray(double[][][]::new);
        copy[REAR][cell[0]][cell[1]] = trim;
        copy[FRONT][cell[0]][cell[1]] = trim;
        return copy;
    }
}
