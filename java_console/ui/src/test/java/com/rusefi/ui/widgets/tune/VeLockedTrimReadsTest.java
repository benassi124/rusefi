package com.rusefi.ui.widgets.tune;

import com.opensr5.ConfigurationImage;
import com.opensr5.ini.IniFileModel;
import com.rusefi.core.preferences.storage.Node;
import com.rusefi.ini.reader.IniParsingException;
import org.junit.jupiter.api.Test;

import javax.swing.JTable;
import javax.swing.SwingUtilities;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.frame;
import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.trims;
import static org.junit.jupiter.api.Assertions.*;

/**
 * [tag:ve_locked_fit] The VE a locked cell names counts on the trim the ECU has there. Outside a live session the ECU goes
 * on learning that trim for as long as the engine runs, so the tab reads the trims again and again for that line, and
 * for nothing else.
 */
class VeLockedTrimReadsTest {
    private static final boolean METRIC = true;
    private static final int REAR = 0;
    private static final int ROW = 1;
    private static final int COL = 1;
    private static final String UNKNOWN = "ECU trim not known";
    /** A VE a line names, or the one the cell holds. */
    private static final Pattern NAMED = Pattern.compile("(?:VE ([0-9.]+) (?:would fit|fits)|this VE fits)");
    /** The firmware's default time constants of the long-term trims for idle and cruise, in seconds. */
    private static final double IDLE = 3000;
    private static final double CRUISE = 300;

    private interface OnRig {
        void run(VeAutotuneLivePaneTest.Rig rig);
    }

    /**
     * The engine held on cell 1/1 of the rear table, with the firmware's closed loop: the short-term correction walks
     * toward the target at its default rate up to 5 %, and the long-term trim of the cell learns toward it as
     * LongTermFuelTrim::learn does (at the middle of a cell its weight is 1).
     */
    private static final class Engine {
        private static final double SHORT_LIMIT = 0.05;
        private static final double SHORT_SECONDS = 30;
        private static final double SHORT_ERROR = 0.1;
        private static final double SHORT_DEADBAND = 0.005;
        private static final double LEARN_DEADBAND = 0.005;
        final VeAutotuneLivePaneTest.Rig rig;
        /** The VE that would be right without any correction. */
        final double truth;
        final double learnSeconds;
        double correction;
        /** Until when the ECU suspends closed loop and learning; NaN where it never does. */
        private double suspendedUntil = Double.NaN;
        private byte[] held;
        private int steps;

        Engine(VeAutotuneLivePaneTest.Rig rig, double truth, double learnSeconds) {
            this.rig = rig;
            this.truth = truth;
            this.learnSeconds = learnSeconds;
        }

        /**
         * From here on with the firmware's suspend: for 20 s after a write that touches the VE, one that keeps it armed
         * included, it corrects and learns nothing, and then goes on with the correction it had.
         */
        Engine suspending() {
            suspendedUntil = rig.time;
            held = rig.ecu.ram.getContent().clone();
            rig.ecu.keepArmedTaken = () -> suspendedUntil = rig.time + VeKeepArmed.SUSPEND_SECONDS;
            return this;
        }

        /** The ECU's RAM holds the working tune; else the pane gets no frame, and only its timer runs. */
        private boolean written() {
            return Arrays.equals(rig.ecu.ram.getContent(), rig.ecu.working.getContent());
        }

        /** The cell's VE in the ECU's RAM. */
        double ve() {
            return rig.ecu.ram.getByteBuffer(18 + (ROW * VeAutotuneTestModel.RPM_BINS.length + COL) * 2, 2).getShort() / 10.0;
        }

        double trim() {
            return rig.ecu.trims[0][ROW][COL];
        }

        void run(double seconds, Runnable each) {
            for (double t = 0; t < seconds - 1e-9; t += VeAutotunePane.TEST_FRAME_SECONDS) {
                step();
                if (++steps % 5 == 0) {
                    rig.pane.refresh();
                }
                each.run();
            }
        }

        private void step() {
            double dt = VeAutotunePane.TEST_FRAME_SECONDS;
            if (held != null && !Arrays.equals(held, rig.ecu.ram.getContent())) {
                held = rig.ecu.ram.getContent().clone();
                suspendedUntil = rig.time + VeKeepArmed.SUSPEND_SECONDS;
            }
            if (rig.time < suspendedUntil) {
                show(0, dt);
                return;
            }
            double lambda = truth / (ve() * (1 + trim()) * (1 + correction));
            if (Math.abs(lambda - 1) > SHORT_DEADBAND) {
                correction += Math.signum(lambda - 1) * SHORT_ERROR * dt / SHORT_SECONDS;
                correction = Math.max(-SHORT_LIMIT, Math.min(SHORT_LIMIT, correction));
            }
            if (Math.abs(correction) >= LEARN_DEADBAND) {
                double learned = trim() + dt / learnSeconds * (correction - trim());
                rig.ecu.trims[0][ROW][COL] = learned;
                rig.ecu.trims[1][ROW][COL] = learned;
            }
            show(correction, dt);
        }

        /** The tab is hidden outside live tuning: it takes no frame, and its timer stands. */
        private boolean hidden;

        /** The engine runs and learns for so long while the tab is hidden; the frames' clock runs on with it. */
        void runHidden(double seconds) {
            hidden = true;
            for (double t = 0; t < seconds - 1e-9; t += VeAutotunePane.TEST_FRAME_SECONDS) {
                step();
            }
            hidden = false;
            rig.pane.pauseForUnitTest(seconds);
        }

        /** The engine stands with the ignition on, seen by the frames and by every live poll. */
        void stand(double seconds) {
            for (double t = 0; t < seconds - 1e-9; t += VeAutotunePane.TEST_FRAME_SECONDS) {
                Map<String, Double> frame = frame(METRIC, 0, 100, 1, 1);
                frame.put("TPSValue", 0.0);
                rig.pane.engineWatch.poll(0);
                rig.frames(frame, VeAutotunePane.TEST_FRAME_SECONDS);
                if (++steps % 5 == 0) {
                    rig.pane.refresh();
                }
            }
        }

        private void show(double correction, double dt) {
            if (hidden || !written()) {
                rig.time += dt;
                return;
            }
            // The rig scales the reading of this cell from the VE at the start to the one in the ECU.
            double read = truth / (VeAutotuneTestModel.REAR_VE * (1 + trim()) * (1 + correction));
            Map<String, Double> frame = frame(METRIC, 2000, 50, read, read);
            for (String channel : new String[]{"Gego", "egoCorrectionForVeAnalyze", "egoCorrectionForVeAnalyze2"}) {
                frame.put(channel, 100 * (1 + correction));
            }
            frame.put("stftCorrection1", 100 * correction);
            frame.put("stftCorrection2", 100 * correction);
            frame.put("ltftCorrecting", 1.0);
            frame.put("ltftCorrection1", 100 * trim());
            frame.put("ltftCorrection2", 100 * trim());
            rig.frames(frame, dt);
        }

        /** What is wrong with the line of the locked cell now, or null. */
        String wrong(String line) {
            Matcher named = NAMED.matcher(line);
            if (!named.find()) {
                return null;
            }
            double ve = named.group(1) == null ? ve() : Double.parseDouble(named.group(1));
            double right = truth / (1 + trim());
            // 0.2 %, and half a step of the table's grid.
            return Math.abs(ve - right) <= 0.002 * right + 0.05 + 1e-9 ? null
                : String.format(Locale.ROOT, "%s, right %.2f", line, right);
        }
    }

    /** A tune that learns trims, with the setting "Suspend corrections after VE edits" on or off. */
    private static void onRig(boolean suspend, boolean learning, boolean lock, OnRig test) throws Exception,
            IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.suspendSettingsIni();
        ConfigurationImage image = VeAutotuneTestModel.suspendSettings(
            VeAutotuneTestModel.ltftCorrecting(VeAutotuneTestModel.image(METRIC)), suspend, true, false, 0, learning);
        SwingUtilities.invokeAndWait(() -> {
            VeAutotuneLivePaneTest.Rig rig = new VeAutotuneLivePaneTest.Rig(ini, image,
                new double[][][]{trims(0), trims(0)}, new Node());
            rig.pane.resetConfirm = (parent, text) -> true;
            rig.choice = new boolean[]{true, false};
            rig.pane.tableView.cylinders[REAR].doClick();
            lock(rig, lock);
            test.run(rig);
        });
    }

    private static void lock(VeAutotuneLivePaneTest.Rig rig, boolean on) {
        VeTableView view = rig.pane.tableView;
        JTable grid = view.grids.get(REAR).table;
        grid.changeSelection(grid.getRowCount() - 1 - ROW, COL + 1, false, false);
        (on ? view.lock : view.unlock).actionPerformed(null);
        assertEquals(on, rig.pane.tunesForUnitTest().get(REAR).isLocked(ROW, COL));
    }

    private static String box(VeAutotuneLivePaneTest.Rig rig) {
        return VeCockpit.detail(rig.pane.tableView.cells().source(), REAR, ROW, COL, VeTableCells.View.VE);
    }

    private static final String PREVIEW = "Preview only";
    private static final String STOPPED = "after Stop";

    /** Into a running preview, or through a short session and its Stop. */
    private static void begin(Engine engine, String when) {
        VeAutotuneLivePaneTest.Rig rig = engine.rig;
        engine.run(0.5, () -> {
        });
        if (when.equals(PREVIEW)) {
            rig.pane.preview.doClick();
            assertTrue(rig.pane.collect.isSelected());
            engine.run(4, () -> {
            });
            return;
        }
        rig.pane.start.doClick();
        assertTrue(rig.pane.liveActive(), rig.notes.toString());
        engine.run(6, () -> {
        });
        rig.pane.start.doClick();
        assertFalse(rig.pane.liveActive());
    }

    /**
     * The ECU learns on under a locked cell that is off, for 5 minutes and for half an hour. The line names a VE nearly
     * all the time, and every VE it names is right for the trim the ECU has at that moment.
     */
    @Test
    void theVeNamedIsRightWhileTheEcuLearnsOn() throws Exception, IniParsingException {
        List<String> wrong = Collections.synchronizedList(new ArrayList<>());
        for (boolean suspend : new boolean[]{false, true}) {
            for (String when : new String[]{PREVIEW, STOPPED}) {
                for (double[] c : new double[][]{{46, CRUISE, 30}, {54, CRUISE, 5}, {46, IDLE, 5}}) {
                    onRig(suspend, true, true, rig -> {
                        String at = when + ", suspend " + suspend + ", needs " + c[0] + ", learns in " + c[1] + " s: ";
                        Engine engine = new Engine(rig, c[0], c[1]);
                        begin(engine, when);
                        int[] frames = new int[3];
                        String[] first = new String[1];
                        for (int minutes = 5; minutes <= c[2]; minutes += 25) {
                            engine.run(60 * (minutes == 5 ? 5 : 25), () -> {
                                String line = box(rig);
                                frames[0]++;
                                frames[1] += NAMED.matcher(line).find() ? 0 : 1;
                                String fault = engine.wrong(line);
                                if (fault != null) {
                                    frames[2]++;
                                    first[0] = first[0] == null ? fault : first[0];
                                }
                            });
                            String line = box(rig);
                            if (!NAMED.matcher(line).find()) {
                                wrong.add(at + "after " + minutes + " min no VE: " + line);
                            }
                            if (engine.wrong(line) != null) {
                                wrong.add(at + "after " + minutes + " min " + engine.wrong(line));
                            }
                        }
                        assertTrue(Math.abs(engine.trim()) > (c[1] == IDLE ? 0.004 : 0.03), at + "the ECU learned " + engine.trim());
                        if (frames[2] > 0) {
                            wrong.add(at + frames[2] + " of " + frames[0] + " frames name a wrong VE, first " + first[0]);
                        }
                        if (frames[1] > 0.01 * frames[0]) {
                            wrong.add(at + "no VE in " + frames[1] + " of " + frames[0] + " frames");
                        }
                    });
                }
            }
        }
        assertEquals(Collections.emptyList(), wrong, () -> "\n" + String.join("\n", wrong));
    }

    /** Typed in with that trim left where it is the VE puts the cell on target, closed loop or not. */
    @Test
    void typedInTheVeReadsOnTarget() throws Exception, IniParsingException {
        for (String when : new String[]{PREVIEW, STOPPED}) {
            onRig(true, true, true, rig -> {
                Engine engine = new Engine(rig, 46, CRUISE);
                begin(engine, when);
                engine.run(300, () -> {
                });
                Matcher named = NAMED.matcher(box(rig));
                assertTrue(named.find(), box(rig));
                double ve = Double.parseDouble(named.group(1));
                rig.ecu.edit(image -> rig.pane.tunesForUnitTest().get(REAR).writeVe(image, ROW, COL, ve));
                rig.pane.refresh();
                double lambda = engine.truth / (rig.rear(ROW, COL) * (1 + engine.trim()));
                assertEquals(1, lambda, 0.002 + 0.05 / ve, when + ": typed " + ve + " with trim " + engine.trim());
            });
        }
    }

    private static void manual(VeAutotuneLivePaneTest.Rig rig, boolean on) {
        rig.ecu.manual = on;
        rig.context.tuneWriteSettings.setManual(on);
        rig.pane.refresh();
    }

    /** Runs on and notes every line that names a wrong VE; most lines name one. */
    private static void rightFor(Engine engine, double seconds, String at, List<String> wrong) {
        int[] frames = new int[3];
        String[] first = new String[1];
        engine.run(seconds, () -> {
            String line = box(engine.rig);
            frames[0]++;
            frames[1] += NAMED.matcher(line).find() ? 0 : 1;
            String fault = engine.wrong(line);
            if (fault != null) {
                frames[2]++;
                first[0] = first[0] == null ? fault : first[0];
            }
        });
        if (frames[2] > 0) {
            wrong.add(at + ": " + frames[2] + " of " + frames[0] + " frames name a wrong VE, first " + first[0]
                + ", last " + engine.wrong(box(engine.rig)));
        }
        if (frames[1] > 0.02 * frames[0]) {
            wrong.add(at + ": no VE in " + frames[1] + " of " + frames[0] + " frames");
        }
    }

    /** The VE the line names, typed in with the trims left alone. */
    private static void typeNamed(Engine engine, String at, List<String> wrong) {
        Matcher named = NAMED.matcher(box(engine.rig));
        if (!named.find() || named.group(1) == null) {
            wrong.add(at + ": " + box(engine.rig));
            return;
        }
        double ve = Double.parseDouble(named.group(1));
        engine.rig.ecu.edit(image -> engine.rig.pane.tunesForUnitTest().get(REAR).writeVe(image, ROW, COL, ve));
        double lambda = engine.truth / (ve * (1 + engine.trim()));
        if (Math.abs(lambda - 1) > 0.002 + 0.05 / ve) {
            wrong.add(String.format(Locale.ROOT, "%s: typed %.1f with trim %.1f %% runs %.1f %% lean", at, ve,
                100 * engine.trim(), 100 * (lambda - 1)));
        }
    }

    /**
     * Live tuning pauses in Manual write mode and sends nothing: the suspend it kept runs out, and the ECU learns
     * again. The line follows that, and goes on so in Auto, also with the VE it named typed in.
     */
    @Test
    void theVeNamedIsRightThroughAPauseInManual() throws Exception, IniParsingException {
        List<String> wrong = Collections.synchronizedList(new ArrayList<>());
        for (boolean suspend : new boolean[]{true, false}) {
            onRig(suspend, true, true, rig -> {
                String at = "suspend " + suspend;
                Engine engine = new Engine(rig, 46, CRUISE);
                if (suspend) {
                    engine.suspending();
                }
                engine.run(0.5, () -> {
                });
                rig.pane.start.doClick();
                assertTrue(rig.pane.liveActive(), rig.notes.toString());
                engine.run(10, () -> {
                });
                rightFor(engine, 60, at + ", Auto", wrong);
                manual(rig, true);
                rightFor(engine, 600, at + ", Manual", wrong);
                assertTrue(engine.trim() < -0.03, at + ": the ECU learned " + engine.trim());
                assertTrue(rig.pane.liveActive());
                manual(rig, false);
                rightFor(engine, 330, at + ", Auto again", wrong);
                typeNamed(engine, at, wrong);
                rig.pane.refresh();
                rightFor(engine, 300, at + ", typed in", wrong);
                assertTrue(rig.pane.liveActive());
            });
        }
        assertEquals(Collections.emptyList(), wrong, () -> "\n" + String.join("\n", wrong));
    }

    /**
     * A session that keeps the ECU's suspend sends no trim read for a locked cell: the ECU learns nothing. Once the
     * suspend can have run out the trims are read, every {@link VeAutotunePane#LIVE_TRIM_SECONDS}, and no more once
     * live tuning keeps it again.
     */
    @Test
    void aKeptSessionReadsNoTrimsUntilTheSuspendCanHaveRunOut() throws Exception, IniParsingException {
        onRig(true, true, true, rig -> {
            Engine engine = new Engine(rig, 46, CRUISE).suspending();
            engine.run(0.5, () -> {
            });
            rig.pane.start.doClick();
            assertTrue(rig.pane.liveActive(), rig.notes.toString());
            Runnable nothing = () -> {
            };
            engine.run(1, nothing);
            assertEquals(0, reads(rig, () -> engine.run(300, nothing)), "live");
            assertTrue(rig.ecu.keepArmedWrites >= 50, rig.ecu.keepArmedWrites + " keep-armed writes");
            manual(rig, true);
            assertEquals(0, reads(rig, () -> engine.run(15, nothing)), "it still holds");
            engine.run(5, nothing);
            int paused = reads(rig, () -> engine.run(60, nothing));
            assertTrue(paused >= 11 && paused <= 12, "in Manual: " + paused);
            manual(rig, false);
            engine.run(10, nothing);
            assertEquals(0, reads(rig, () -> engine.run(300, nothing)), "live again");
            assertNull(engine.wrong(box(rig)));
        });
    }

    /** Typed in Manual and not written yet, a VE elsewhere keeps the live data out; the ECU still runs and learns. */
    @Test
    void theVeNamedIsRightWhileAnEditIsNotWritten() throws Exception, IniParsingException {
        List<String> wrong = Collections.synchronizedList(new ArrayList<>());
        for (boolean suspend : new boolean[]{false, true}) {
            for (String when : new String[]{PREVIEW, STOPPED, "live"}) {
                onRig(suspend, true, true, rig -> {
                    String at = when + ", suspend " + suspend;
                    Engine engine = new Engine(rig, 46, CRUISE);
                    if (suspend) {
                        engine.suspending();
                    }
                    if (when.equals("live")) {
                        engine.run(0.5, () -> {
                        });
                        rig.pane.start.doClick();
                        engine.run(10, () -> {
                        });
                    } else {
                        begin(engine, when);
                    }
                    engine.run(10, () -> {
                    });
                    manual(rig, true);
                    rig.ecu.edit(image -> rig.pane.tunesForUnitTest().get(REAR).writeVe(image, 3, 3, 60));
                    rig.pane.refresh();
                    assertEquals(VeAutotunePane.NOT_WRITTEN, rig.pane.status.getText());
                    rightFor(engine, 600, at + ", not written", wrong);
                    assertTrue(engine.trim() < -0.03, at + ": the ECU learned " + engine.trim());
                    typeNamed(engine, at, wrong);
                    rig.pane.refresh();
                    // Write to ECU.
                    rig.ecu.ram = rig.ecu.working.clone();
                    rig.pane.refresh();
                    rightFor(engine, 60, at + ", written", wrong);
                });
            }
        }
        assertEquals(Collections.emptyList(), wrong, () -> "\n" + String.join("\n", wrong));
    }

    /** The first look at the tab again, before the ECU has the edit: Manual write mode, or Auto about to send. */
    private static final String[] BACK = {"Manual, the engine runs", "Manual, the engine stands", "Auto", "no link"};

    /**
     * A hidden tab rests outside live tuning: the operator types a VE in Tuning while the engine runs on for minutes in
     * the locked cell. Back on the tab no line names a VE by the trim from before, not at the first look, not while the
     * edit waits, not once it is written, and not where the link went meanwhile.
     */
    @Test
    void theRunOfAHiddenTabCounts() throws Exception, IniParsingException {
        List<String> wrong = Collections.synchronizedList(new ArrayList<>());
        for (String when : new String[]{PREVIEW, STOPPED}) {
            for (String back : BACK) {
                onRig(false, true, true, rig -> {
                    String at = when + ", " + back;
                    Engine engine = new Engine(rig, 46, CRUISE);
                    begin(engine, when);
                    engine.run(10, () -> {
                    });
                    assertTrue(NAMED.matcher(box(rig)).find(), at + ": " + box(rig));
                    manual(rig, back.startsWith("Manual"));
                    rig.pane.showingChanged(false);
                    if (!back.equals("no link")) {
                        rig.ecu.edit(image -> rig.pane.tunesForUnitTest().get(REAR).writeVe(image, 3, 3, 60));
                    }
                    engine.runHidden(600);
                    assertTrue(engine.trim() < -0.03, at + ": the ECU learned " + engine.trim());
                    if (back.equals("no link")) {
                        rig.disconnect();
                    }
                    if (back.endsWith("stands")) {
                        rig.pane.engineWatch.poll(0);
                    }
                    rig.pane.showingChanged(true);
                    look(engine, at + ", at the first look", wrong);
                    if (back.equals("no link")) {
                        for (int i = 0; i < 100; i++) {
                            rig.time += 0.5;
                            rig.pane.refresh();
                            look(engine, at + ", later", wrong);
                        }
                        if (!box(rig).equals(UNKNOWN)) {
                            wrong.add(at + ", in the end: " + box(rig));
                        }
                        return;
                    }
                    if (back.endsWith("stands")) {
                        for (int i = 0; i < 100; i++) {
                            rig.time += 0.5;
                            rig.pane.engineWatch.poll(0);
                            rig.pane.refresh();
                            look(engine, at + ", waiting", wrong);
                        }
                    } else {
                        engine.run(back.equals("Auto") ? 1 : 30, () -> look(engine, at + ", waiting", wrong));
                    }
                    // Write to ECU, or Tuning's own send.
                    rig.ecu.ram = rig.ecu.working.clone();
                    rig.pane.refresh();
                    engine.run(30, () -> look(engine, at + ", written", wrong));
                    assertTrue(NAMED.matcher(box(rig)).find(), at + ", in the end: " + box(rig));
                });
            }
        }
        assertEquals(Collections.emptyList(), wrong, () -> "\n" + String.join("\n", wrong));
    }

    /**
     * The engine stands and the operator looks elsewhere, to type the VE of the line in for one: the engine learned
     * nothing meanwhile, so the line keeps its VE, however long and often, with the ignition on and after key off. No
     * read is made for it.
     */
    @Test
    void aLookElsewhereWithTheEngineOffKeepsTheVeNamed() throws Exception, IniParsingException {
        List<String> wrong = Collections.synchronizedList(new ArrayList<>());
        for (String when : new String[]{PREVIEW, STOPPED}) {
            for (boolean link : new boolean[]{true, false}) {
                for (double[] looks : new double[][]{{1}, {30}, {600}, {2, 2, 2, 2, 2, 2}, {30, 30}}) {
                    onRig(false, true, true, rig -> {
                        String at = when + ", link " + link + ", looks " + Arrays.toString(looks);
                        Engine engine = new Engine(rig, 46, CRUISE);
                        begin(engine, when);
                        engine.run(10, () -> {
                        });
                        engine.stand(20);
                        String line = box(rig);
                        assertTrue(NAMED.matcher(line).find(), at + ": " + line);
                        assertNull(engine.wrong(line), at);
                        if (!link) {
                            rig.disconnect();
                            for (int i = 0; i < 100; i++) {
                                rig.time += 0.2;
                                rig.pane.refresh();
                            }
                            assertEquals(line, box(rig), at + ": on the tab");
                        }
                        int reads = rig.ecu.reads;
                        for (double seconds : looks) {
                            rig.pane.showingChanged(false);
                            rig.time += seconds;
                            rig.pane.pauseForUnitTest(seconds);
                            if (link) {
                                rig.pane.engineWatch.poll(0);
                            }
                            rig.pane.showingChanged(true);
                            if (!line.equals(box(rig))) {
                                wrong.add(at + ": " + box(rig));
                            }
                            if (link) {
                                engine.stand(1);
                            } else {
                                rig.time += 1;
                                rig.pane.refresh();
                            }
                            if (!line.equals(box(rig))) {
                                wrong.add(at + ", a second later: " + box(rig));
                            }
                        }
                        if (rig.ecu.reads != reads) {
                            wrong.add(at + ": " + (rig.ecu.reads - reads) + " reads");
                        }
                    });
                }
            }
        }
        assertEquals(Collections.emptyList(), wrong, () -> "\n" + String.join("\n", wrong));
    }

    /**
     * The engine stands as the operator leaves the tab, then starts, learns, and may stand again: every live poll
     * tells, so no line names a VE by the trim from before, with and without a link by the time the tab shows again.
     */
    @Test
    void anEngineThatStartedWhileTheTabWasHiddenCounts() throws Exception, IniParsingException {
        for (String when : new String[]{PREVIEW, STOPPED}) {
            for (boolean link : new boolean[]{true, false}) {
                for (boolean stands : new boolean[]{true, false}) {
                    onRig(false, true, true, rig -> {
                        String at = when + ", link " + link + ", stands again " + stands;
                        Engine engine = new Engine(rig, 46, CRUISE);
                        begin(engine, when);
                        engine.run(10, () -> {
                        });
                        engine.stand(20);
                        assertTrue(NAMED.matcher(box(rig)).find(), at + ": " + box(rig));
                        rig.pane.showingChanged(false);
                        rig.pane.engineWatch.poll(0);
                        rig.pane.engineWatch.poll(900);
                        engine.runHidden(300);
                        assertTrue(engine.trim() < -0.01, at + ": the ECU learned " + engine.trim());
                        if (stands) {
                            rig.pane.engineWatch.poll(0);
                        }
                        if (!link) {
                            rig.disconnect();
                        }
                        rig.pane.showingChanged(true);
                        assertEquals(UNKNOWN, box(rig), at);
                        if (link) {
                            engine.run(10, () -> assertNull(engine.wrong(box(rig)), at));
                            assertTrue(NAMED.matcher(box(rig)).find(), at + ": " + box(rig));
                        }
                    });
                }
            }
        }
    }

    /** [tag:ve_ecu_restart] Tuning's Burn has a hidden tab look again: the engine stood for as long as it rested. */
    @Test
    void aBurnUnderAHiddenTabCountsNoRunOfAnEngineThatStood() throws Exception, IniParsingException {
        onRig(false, true, true, rig -> {
            Engine engine = new Engine(rig, 46, CRUISE);
            begin(engine, PREVIEW);
            engine.run(10, () -> {
            });
            engine.stand(20);
            String line = box(rig);
            assertTrue(NAMED.matcher(line).find(), line);
            rig.pane.displayable = () -> true;
            rig.pane.showingChanged(false);
            rig.time += 300;
            rig.pane.pauseForUnitTest(300);
            rig.pane.engineWatch.poll(0);
            rig.context.publishTuneBurn(rig.ecu.ram.clone());
            assertTrue(rig.pane.timer.isRunning());
            engine.stand(1);
            assertFalse(rig.pane.timer.isRunning());
            assertEquals(line, box(rig));
        });
    }

    /** Notes a wrong VE of the line, each place once. */
    private static void look(Engine engine, String at, List<String> wrong) {
        String fault = engine.wrong(box(engine.rig));
        if (fault != null && wrong.stream().noneMatch(said -> said.startsWith(at + ": "))) {
            wrong.add(at + ": " + fault);
        }
    }

    /** With an edit not written the trims are read as with live data: not while the engine stands, nor on failure. */
    @Test
    void whileAnEditIsNotWrittenTheReadsGoByTheEngine() throws Exception, IniParsingException {
        onRig(false, true, true, rig -> {
            Engine engine = new Engine(rig, 46, CRUISE);
            begin(engine, PREVIEW);
            manual(rig, true);
            rig.ecu.edit(image -> rig.pane.tunesForUnitTest().get(REAR).writeVe(image, 3, 3, 60));
            rig.pane.refresh();
            int runs = reads(rig, () -> engine.run(60, () -> {
            }));
            assertTrue(runs >= 11 && runs <= 12, "the engine runs: " + runs);
            rig.pane.engineWatch.poll(0);
            engine.run(1, () -> rig.pane.engineWatch.poll(0));
            assertEquals(0, reads(rig, () -> engine.run(60, () -> rig.pane.engineWatch.poll(0))), "the engine stands");
            assertTrue(NAMED.matcher(box(rig)).find(), box(rig));
            rig.pane.engineWatch.poll(2000);
            rig.ecu.readWorks = false;
            engine.run(12, () -> {
            });
            engine.run(60, () -> assertEquals(UNKNOWN, box(rig), "no read answers"));
            rig.ecu.readWorks = true;
            engine.run(6, () -> {
            });
            assertTrue(NAMED.matcher(box(rig)).find(), box(rig));
            assertNull(engine.wrong(box(rig)));
        });
    }

    /** Where the read fails the trim is not known once the engine ran on; a later read brings the VE back. */
    @Test
    void noVeWhereTheReadsFail() throws Exception, IniParsingException {
        for (boolean suspend : new boolean[]{false, true}) {
            for (String when : new String[]{PREVIEW, STOPPED}) {
                onRig(suspend, true, true, rig -> {
                    String at = when + ", suspend " + suspend;
                    Engine engine = new Engine(rig, 46, CRUISE);
                    begin(engine, when);
                    engine.run(10, () -> {
                    });
                    assertTrue(NAMED.matcher(box(rig)).find(), at + ": " + box(rig));
                    rig.ecu.readWorks = false;
                    engine.run(17, () -> {
                    });
                    engine.run(60, () -> assertEquals(UNKNOWN, box(rig), at));
                    rig.ecu.readWorks = true;
                    engine.run(6, () -> {
                    });
                    assertTrue(NAMED.matcher(box(rig)).find(), at + ", read again: " + box(rig));
                    assertNull(engine.wrong(box(rig)), at);
                });
            }
        }
    }

    private static int reads(VeAutotuneLivePaneTest.Rig rig, Runnable during) {
        int before = rig.ecu.reads;
        during.run();
        return rig.ecu.reads - before;
    }

    /**
     * The trims are read for a locked cell only, while the engine runs and the tune learns trims, every
     * {@link VeAutotunePane#LIVE_TRIM_SECONDS}; not on a hidden or closed tab, nor without a connection.
     */
    @Test
    void theTrimsAreReadOnlyForALockedCell() throws Exception, IniParsingException {
        for (String when : new String[]{PREVIEW, STOPPED}) {
            onRig(false, true, false, rig -> {
                Engine engine = new Engine(rig, 46, CRUISE);
                begin(engine, when);
                Runnable minute = () -> engine.run(60, () -> {
                });
                assertEquals(0, reads(rig, minute), when + ", no cell locked");
                lock(rig, true);
                int locked = reads(rig, minute);
                assertTrue(locked >= 11 && locked <= 12, when + ", a cell locked: " + locked);
                rig.stopped();
                assertEquals(0, reads(rig, () -> {
                    for (int i = 0; i < 100; i++) {
                        rig.stopped();
                    }
                }), when + ", the engine stands");
                lock(rig, false);
                assertEquals(0, reads(rig, minute), when + ", unlocked again");
                lock(rig, true);
                rig.pane.showingChanged(false);
                assertEquals(0, reads(rig, minute), when + ", another tab in front");
                rig.pane.showingChanged(true);
                assertTrue(reads(rig, minute) >= 11, when + ", the tab in front again");
                rig.disconnect();
                assertEquals(0, reads(rig, minute), when + ", no connection");
            });
            onRig(false, false, true, rig -> {
                Engine engine = new Engine(rig, 46, 1e9);
                begin(engine, when);
                assertEquals(0, reads(rig, () -> engine.run(60, () -> {
                })), when + ", a tune that learns no trims");
                assertTrue(NAMED.matcher(box(rig)).find(), box(rig));
            });
        }
    }

    /** Other work with the ECU comes first: the read of Start, a Burn, and an edit that Tuning sends meanwhile. */
    @Test
    void theReadGivesWayToOtherWork() throws Exception, IniParsingException {
        onRig(false, true, true, rig -> {
            Engine engine = new Engine(rig, 46, CRUISE);
            begin(engine, PREVIEW);
            Runnable minute = () -> engine.run(60, () -> {
            });
            // The answer of Start's one read stays out.
            rig.ecu.holdStartRead = true;
            rig.pane.start.doClick();
            assertNotNull(rig.ecu.heldStartRead);
            assertEquals(0, reads(rig, minute), "Start reads the trims");
            rig.ecu.holdStartRead = false;
            rig.ecu.heldStartRead.accept(VeApplySequenceTest.FakeEcu.copy(rig.ecu.trims));
            rig.pane.start.doClick();
            assertFalse(rig.pane.liveActive(), "started and stopped again");
            // A read on the link when the tuner types: it gives way and brings no trims; the next one does.
            rig.ecu.holdReads = true;
            engine.run(6, () -> {
            });
            assertNotNull(rig.ecu.heldRead, "a read is on the link");
            rig.ecu.edit(image -> rig.pane.tunesForUnitTest().get(REAR).writeVe(image, 3, 3, 60));
            assertTrue(rig.ecu.heldGiveWay.getAsBoolean(), "an edit waits for the link");
            rig.ecu.answerHeldRead();
            rig.ecu.holdReads = false;
            assertEquals(1, reads(rig, () -> engine.run(1, () -> {
            })), "asked again soon");
        });
    }

    /**
     * These reads serve the locked cell's line, and after Stop the trim that a session's other cells name or that holds
     * them ({@link VeTrimsAfterStopPaneTest}). Where no cell is held, every number of every cell in every view, the
     * counts, Apply's plan and its button are the same as with an ECU that answers none of them.
     */
    @Test
    void nothingElseChangesWithTheseReads() throws Exception, IniParsingException {
        for (String when : new String[]{PREVIEW, STOPPED}) {
            List<List<String>> seen = new ArrayList<>();
            for (boolean answers : new boolean[]{true, false}) {
                onRig(false, true, true, rig -> {
                    List<String> all = new ArrayList<>();
                    // The trims the tab starts with.
                    rig.ecu.trims = new double[][][]{trims(0.04), trims(0.04)};
                    rig.pane.readTrims();
                    Engine engine = new Engine(rig, 46, CRUISE);
                    begin(engine, when);
                    rig.ecu.readWorks = answers;
                    for (int i = 0; i < 8; i++) {
                        engine.run(15, () -> {
                        });
                        all.add(everything(rig));
                    }
                    assertEquals(answers, NAMED.matcher(box(rig)).find(), when + ": " + box(rig));
                    if (answers) {
                        assertTrue(Math.abs(engine.trim() - 0.04) > 0.01, "the ECU learned on: " + engine.trim());
                    }
                    seen.add(all);
                });
            }
            assertEquals(seen.get(1), seen.get(0), when);
        }
    }

    private static String everything(VeAutotuneLivePaneTest.Rig rig) {
        StringBuilder text = new StringBuilder();
        List<VeAutotune> tunes = rig.pane.tunesForUnitTest();
        VeTableCells cells = rig.pane.tableView.cells();
        for (int t = 0; t < tunes.size(); t++) {
            VeAutotune tune = tunes.get(t);
            for (int row = 0; row < tune.ve.y.length; row++) {
                for (int col = 0; col < tune.ve.x.length; col++) {
                    text.append(t).append(' ').append(row).append('/').append(col).append(':');
                    for (VeTableCells.View view : VeTableCells.View.values()) {
                        text.append(' ').append(rig.pane.tableView.textForUnitTest(t, view, row, col));
                    }
                    text.append(" trim ").append(tune.trim(row, col));
                    text.append(' ').append(VeCockpit.cellStatus(cells.source(), t, row, col).text);
                    if (!tune.isLocked(row, col)) {
                        text.append(' ').append(cells.sentence(t, row, col));
                    }
                    text.append('\n');
                }
            }
        }
        VeApplyPlan plan = new VeApplyPlan(rig.ecu.working(), tunes, rig.pane.trimsForUnitTest(), new boolean[]{true, true},
            tunes.get(0).limits());
        for (VeApplyPlan.Table table : plan.tables) {
            text.append(java.util.Arrays.deepToString(table.newValues)).append(table.learned).append('\n');
        }
        return text.append(rig.pane.sessionText()).append(rig.pane.apply.isEnabled()).append(rig.pane.applyBlocked())
            .append(rig.pane.applyState.getText()).append(rig.pane.moveTrims.isEnabled())
            .append(rig.pane.dataState.getText()).append(rig.pane.liveState.getText()).toString();
    }
}
