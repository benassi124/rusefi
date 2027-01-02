package com.rusefi.ui.widgets.tune;

import com.opensr5.ConfigurationImage;
import com.opensr5.ini.IniFileModel;
import com.rusefi.core.preferences.storage.Node;
import com.rusefi.ini.reader.IniParsingException;
import com.rusefi.ui.widgets.tune.VeCellNeed.Look;

import javax.swing.JTable;
import javax.swing.SwingUtilities;
import java.awt.Rectangle;
import java.awt.event.MouseEvent;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.frame;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The real pane on an engine whose ECU has learned trims: held at one cell after the other, both cylinders read what
 * the VE in the ECU, the cell's trim and the closed loop make of it. Live tuning tunes the VE without the trims, so the
 * ECU is on target at the end of a ride only while the trims are not counted.
 */
final class VeTrimRide {
    static final int REAR = 0;
    static final int FRONT = 1;
    static final int ROWS = VeAutotuneTestModel.LOAD_BINS_KPA.length;
    static final int COLS = VeAutotuneTestModel.RPM_BINS.length;
    /** The cells {@link #ride} holds: {row, column}. */
    static final int[][] RIDDEN = {{0, 1}, {0, 2}, {1, 1}, {1, 2}, {1, 3}, {2, 2}};
    /** The VE those cells need, against the one they start with: lean, rich and right ones. */
    private static final double[] NEEDS = {1.06, 0.94, 1.08, 1.0, 0.95, 1.04};
    private static final double SECONDS_PER_CELL = 14;

    final VeAutotuneLivePaneTest.Rig rig;
    /** Else the ECU's corrections are held, as the writes hold them. */
    private final boolean closedLoop;
    /** The frames say what holds the closed loop off ({@link With#RESCUE}). */
    private final boolean rescue;
    private final double[] correction = new double[2];
    /** What both widebands read against what the engine burns: leaner above 1. */
    double reads = 1;
    /** How far the ECU's closed loop goes either way ({@link With#CLOSED_LOOP}). */
    double correctionLimit = 0.05;
    /** Per table, row and column, the VE the cell needs over {@link #right}: 1 unless a test says otherwise. */
    final double[][][] needs = new double[2][ROWS][COLS];
    /** What the ECU's flash holds, once {@link #keepsFlash} was called: the tune last burned and the trims last saved. */
    ConfigurationImage flash;
    double[][][] flashTrims;
    int burns;
    /**
     * The ECU writes its trims to flash when it takes the save command; else it says so and does not, as with USB
     * holding the SD card they are kept on.
     */
    boolean storesTrims = true;
    /** Channels every frame shows besides the usual ones. */
    final Map<String, Double> channels = new java.util.HashMap<>();
    private int steps;

    interface Body {
        void run(VeTrimRide ride) throws Exception, IniParsingException;
    }

    /** What is not as usual: the ECU counts its trims, learns none and holds its closed loop. */
    enum With {
        /** The ECU corrects with its closed loop all the time, the session included. */
        CLOSED_LOOP,
        /** "Apply Correction" is off: the ECU keeps its trims and does not count them in the fuel. */
        TRIMS_NOT_COUNTED,
        /** The tune lets the ECU learn its trims. */
        LEARNING,
        /** [tag:ve_trim_other_load] A VE override: the VE runs on another load than the trims. */
        OTHER_LOAD,
        /** [tag:ve_trim_clear_loop_off] The INI and the frames have the channels that a clear of old trims needs. */
        RESCUE,
        /** The setting "Clear old ECU trims that starve a lean cylinder" is off. */
        RESCUE_OFF,
        /** [tag:ve_trim_debt_ecu] The ECU says who it is: "a". */
        NAMED
    }

    /** A pane with this trim in every cell of the ECU and this "Leave alone within" band, both in percent. */
    static void on(double trim, double band, Body body, With... with) throws Exception, IniParsingException {
        SwingUtilities.invokeAndWait(() -> {
            try {
                onThisThread(trim, band, body, with);
            } catch (Exception | IniParsingException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    /** {@link #on} for a caller on the event thread. */
    static void onThisThread(double trim, double band, Body body, With... with) throws Exception, IniParsingException {
        List<With> withs = Arrays.asList(with);
        body.run(new VeTrimRide(withs.contains(With.RESCUE) ? VeAutotuneTestModel.rescueSuspendIni()
            : VeAutotuneTestModel.suspendSettingsIni(), trim / 100, band, withs));
    }

    private VeTrimRide(IniFileModel ini, double trim, double band, List<With> with) {
        closedLoop = with.contains(With.CLOSED_LOOP);
        rescue = with.contains(With.RESCUE);
        ConfigurationImage image = VeAutotuneTestModel.image(true);
        if (!with.contains(With.TRIMS_NOT_COUNTED)) {
            image = VeAutotuneTestModel.ltftCorrecting(image);
        }
        image = VeAutotuneTestModel.suspendSettings(image, !closedLoop, true, false, 0,
            with.contains(With.LEARNING));
        if (with.contains(With.OTHER_LOAD)) {
            image.getContent()[138] = 2;
        }
        Node settings = new Node();
        VeLimits.DEFAULTS.save(settings);
        settings.setProperty(VeLimits.DONE_WITHIN_KEY, String.valueOf(band));
        settings.setProperty(VeLimits.DONE_WITHIN_MARKER_KEY, "true");
        if (with.contains(With.RESCUE_OFF)) {
            settings.setProperty(VeSettingsSection.RESCUE_KEY, "false");
        }
        rig = new VeAutotuneLivePaneTest.Rig(ini, image,
            new double[][][]{VeAutotuneTestModel.trims(trim), VeAutotuneTestModel.trims(trim)}, settings);
        rig.pane.statusClock = () -> rig.time;
        if (with.contains(With.NAMED)) {
            rig.ecu.id = "a";
            rig.pane.refresh();
        }
        if (rescue) {
            rig.pane.wallClock = () -> Math.round(rig.time * 1000);
        }
        rig.pane.resetConfirm = (parent, text) -> true;
        rig.ecu.running = true;
        for (double[][] table : needs) {
            for (double[] row : table) {
                Arrays.fill(row, 1);
            }
        }
    }

    /** From now on a Burn and a save of the trims reach the ECU's flash, for {@link #keyCycle}. */
    void keepsFlash() {
        flash = rig.ecu.ram.clone();
        flashTrims = VeApplySequenceTest.FakeEcu.copy(rig.ecu.trims);
        rig.ecu.burner = burned -> {
            burns++;
            rig.ecu.log.add("burn");
            flash = burned;
            rig.context.publishTuneBurn(burned.clone());
        };
        rig.ecu.savesTrims = () -> {
            if (storesTrims) {
                flashTrims = VeApplySequenceTest.FakeEcu.copy(rig.ecu.trims);
            }
        };
    }

    /** The ignition goes off and on: the ECU runs the tune and the trims its flash holds, on a new connection. */
    void keyCycle() {
        rig.disconnect();
        rig.pane.refresh();
        rig.ecu.link = null;
        rig.ecu.connection = new Object();
        rig.ecu.ram = flash.clone();
        rig.ecu.working = flash.clone();
        rig.ecu.trims = VeApplySequenceTest.FakeEcu.copy(flashTrims);
        Arrays.fill(correction, 0);
        rig.link();
        rig.context.fireConfigImageChanged(rig.ecu.working);
        rig.pane.refresh();
        engineStops();
    }

    /** The link is gone; the ECU keeps its power. */
    void linkLost() {
        rig.disconnect();
        rig.ecu.link = null;
        rig.pane.refresh();
    }

    /** The ECU is back on another connection with what its RAM held. */
    void linkBack() {
        rig.ecu.connection = new Object();
        rig.link();
        rig.pane.refresh();
    }

    /** Lambda over target the cylinder runs at in this cell with what the ECU's RAM holds, without closed loop. */
    double lambda(int table, int row, int col) {
        boolean applied = (rig.ecu.ram.getContent()[139] & 4) != 0;
        return needs[table][row][col] * right(table, row, col)
            / (ve(table, row, col) * (1 + (applied ? rig.ecu.trims[table][row][col] : 0)));
    }

    private static double startingVe(int table) {
        return table == REAR ? VeAutotuneTestModel.REAR_VE : VeAutotuneTestModel.FRONT_VE;
    }

    /** The VE that puts a cell on target without any correction. */
    static double right(int table, int row, int col) {
        for (int i = 0; i < RIDDEN.length; i++) {
            if (RIDDEN[i][0] == row && RIDDEN[i][1] == col) {
                return startingVe(table) * NEEDS[i];
            }
        }
        return startingVe(table);
    }

    /** The VE a cell has in the ECU. */
    double ve(int table, int row, int col) {
        return rig.ecu.ram.getByteBuffer((table == REAR ? 18 : 58) + (row * COLS + col) * 2, 2).getShort() / 10.0;
    }

    /** The engine held at a cell. */
    void hold(int row, int col, double seconds) {
        for (double t = 0; t < seconds - 1e-9; t += VeAutotunePane.TEST_FRAME_SECONDS) {
            step(row, col);
            if (++steps % 5 == 0) {
                rig.pane.refresh();
            }
        }
    }

    private void step(int row, int col) {
        double dt = VeAutotunePane.TEST_FRAME_SECONDS;
        boolean applied = (rig.ecu.ram.getContent()[139] & 4) != 0;
        double[] lambda = new double[2];
        double[] trim = new double[2];
        for (int table = 0; table < 2; table++) {
            trim[table] = applied ? rig.ecu.trims[table][row][col] : 0;
            lambda[table] = reads * needs[table][row][col] * right(table, row, col)
                / (ve(table, row, col) * (1 + trim[table]) * (1 + correction[table]));
            if (closedLoop && Math.abs(lambda[table] - 1) > 0.005) {
                correction[table] = Math.max(-correctionLimit,
                    Math.min(correctionLimit, correction[table] + Math.signum(lambda[table] - 1) * 0.1 * dt / 5));
            }
        }
        Map<String, Double> frame = frame(true, VeAutotuneTestModel.RPM_BINS[col], VeAutotuneTestModel.LOAD_BINS_KPA[row],
            lambda[REAR], lambda[FRONT]);
        frame.put("currentVe", ve(REAR, row, col));
        frame.put("ve2value", ve(FRONT, row, col));
        frame.put("Gego", 100 * (1 + correction[REAR]));
        frame.put("egoCorrectionForVeAnalyze", 100 * (1 + correction[REAR]));
        frame.put("egoCorrectionForVeAnalyze2", 100 * (1 + correction[FRONT]));
        frame.put("stftCorrection1", 100 * correction[REAR]);
        frame.put("stftCorrection2", 100 * correction[FRONT]);
        frame.put("ltftCorrecting", applied ? 1.0 : 0.0);
        frame.put("ltftCorrection1", 100 * trim[REAR]);
        frame.put("ltftCorrection2", 100 * trim[FRONT]);
        if (rescue) {
            // The session keeps the suspend armed; before Start and after Stop closed loop may run.
            frame.put(VeLeanRescue.CORRECTION_STATE, !closedLoop && rig.pane.liveActive()
                ? VeLeanRescue.STATE_SUSPENDED : 0);
            frame.put("isLaunchCondition", 0.0);
        }
        show(frame, dt);
    }

    private void show(Map<String, Double> frame, double dt) {
        frame.putAll(channels);
        rig.pane.showFrame(frame);
        rig.time += dt;
        rig.ecu.pump(rig.time);
        rig.pane.tickLive(rig.time);
        rig.pane.tickApply(rig.time);
    }

    /** The engine idles at a cell that is not one of the ridden ones. */
    void idle(double seconds) {
        hold(0, 0, seconds);
    }

    /** The engine stands with the ignition on; the tab reads the trims again then. */
    void engineStops() {
        rig.ecu.running = false;
        Map<String, Double> frame = frame(true, 0, 100, 1, 1);
        frame.put("TPSValue", 0.0);
        for (int i = 0; i < 20; i++) {
            show(frame, VeAutotunePane.TEST_FRAME_SECONDS);
            rig.pane.refresh();
        }
        upToDate();
    }

    void engineRuns() {
        rig.ecu.running = true;
        idle(1);
    }

    void ride() {
        for (int[] cell : RIDDEN) {
            hold(cell[0], cell[1], SECONDS_PER_CELL);
        }
        idle(2);
    }

    void start() {
        idle(1);
        rig.pane.start.doClick();
        assertTrue(rig.pane.liveActive(), rig.notes.toString());
        upToDate();
    }

    void stop() {
        rig.pane.start.doClick();
        assertFalse(rig.pane.liveActive());
        upToDate();
    }

    /** What the pane's timers do, with the looks taken again: the stored ones may be 200 ms old. */
    void upToDate() {
        rig.pane.tableView.cells().invalidate();
        rig.pane.refresh();
        rig.pane.showStatus();
        rig.pane.tableView.refresh();
        rig.pane.showSession(true);
    }

    Look look(int table, int row, int col) {
        return rig.pane.tableView.cells().tables[table].need[row][col].look;
    }

    /** "8 done, 0 still off" over both cylinders, from the tables' cells. */
    String counts() {
        int done = 0;
        int off = 0;
        for (int table = 0; table < 2; table++) {
            for (int row = 0; row < ROWS; row++) {
                for (int col = 0; col < COLS; col++) {
                    done += look(table, row, col) == Look.DONE ? 1 : 0;
                    off += look(table, row, col) == Look.STILL_OFF ? 1 : 0;
                }
            }
        }
        return done + " done, " + off + " still off";
    }

    /** The hover text of a cell, as plain text. */
    String hover(int table, int row, int col) {
        JTable grid = rig.pane.tableView.grids.get(table).table;
        Rectangle cell = grid.getCellRect(grid.getRowCount() - 1 - row, col + 1, false);
        return VeMessageArea.plain(grid.getToolTipText(new MouseEvent(grid, MouseEvent.MOUSE_MOVED, 0, 0,
            cell.x + cell.width / 2, cell.y + cell.height / 2, 0, false)));
    }
}
