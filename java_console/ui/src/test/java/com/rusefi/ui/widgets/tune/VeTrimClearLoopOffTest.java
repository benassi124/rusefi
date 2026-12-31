package com.rusefi.ui.widgets.tune;

import com.rusefi.ini.reader.IniParsingException;
import org.junit.jupiter.api.Test;

import javax.swing.JTable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.UnaryOperator;

import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.RPM_BINS;
import static com.rusefi.ui.widgets.tune.VeTrimRide.REAR;
import static org.junit.jupiter.api.Assertions.*;

/**
 * [tag:ve_trim_clear_loop_off] The clear of old trims while the ECU's closed loop is held off: when it begins, and that
 * its 0 never takes fuel out. The danger is a trim that grew above 0 between the read and the write, which the ECU can
 * do only once closed loop is back. What the clear does for the fuel is in {@link VeMinusTrimHighLoadTest}.
 */
class VeTrimClearLoopOffTest {
    // --- The trigger ---

    private static final double NEVER = Double.NEGATIVE_INFINITY;
    /** The newest frame is at 13 s. */
    private static final double NOW = 13;

    /** 3 s of frames that trigger, with a change applied to the frames of the last {@code seconds}. */
    private static List<VeLeanRescue.Sample> frames(double seconds, UnaryOperator<VeLeanRescue.Sample> change) {
        List<VeLeanRescue.Sample> frames = new ArrayList<>();
        for (int i = 0; i <= 30; i++) {
            VeLeanRescue.Sample sample = sample(10 + i * 0.1, true, false, true, false, -0.15, 1.17, 5000);
            frames.add(sample.time >= NOW - seconds - 1e-9 ? change.apply(sample) : sample);
        }
        return frames;
    }

    private static VeLeanRescue.Sample sample(double time, boolean running, boolean correcting, boolean loopOff,
                                              boolean cut, double applied, double ratio, double rpm) {
        return new VeLeanRescue.Sample(time, running, correcting, loopOff, cut, 0, applied, ratio, rpm, 90);
    }

    private static boolean triggers(double seconds, UnaryOperator<VeLeanRescue.Sample> change) {
        return VeLeanRescue.triggersLoopOff(frames(seconds, change), NEVER);
    }

    @Test
    void itBeginsWhereACylinderReadsLeanUnderAMinusTrimWithClosedLoopHeldOff() {
        assertTrue(triggers(0, s -> s));
        assertTrue(VeLeanRescue.triggersLoopOff(frames(0, s -> s), NOW - 3));
        assertFalse(VeLeanRescue.triggersLoopOff(frames(0, s -> s), NOW - 2.9), "the last clear 2.9 s ago");
        assertFalse(VeLeanRescue.triggers(frames(0, s -> s), NEVER), "the other trigger needs closed loop");
        assertFalse(triggers(0, s -> sample(s.time, false, false, true, false, -0.15, 1.17, 5000)), "not running");
        assertFalse(triggers(0, s -> sample(s.time, true, true, false, false, -0.15, 1.17, 5000)), "correcting");
        assertFalse(triggers(0, s -> sample(s.time, true, false, false, false, -0.15, 1.17, 5000)), "state unknown");
        assertFalse(triggers(0, s -> sample(s.time, true, false, true, false, -0.019, 1.17, 5000)), "trim -1.9 %");
        assertFalse(triggers(0, s -> sample(s.time, true, false, true, false, Double.NaN, 1.17, 5000)), "no trim");
        assertFalse(triggers(0, s -> sample(s.time, true, false, true, true, -0.15, 1.17, 5000)), "a cut");
        assertFalse(triggers(0, s -> sample(s.time, true, false, true, false, -0.15, Double.NaN, 5000)), "no wideband");
        assertFalse(triggers(0, s -> sample(s.time, true, false, true, false, -0.15, 1.17, Double.NaN)), "no RPM");
        List<VeLeanRescue.Sample> gap = frames(0, s -> s);
        gap.removeIf(s -> s.time > 11.5 && s.time < 11.75);
        assertFalse(VeLeanRescue.triggersLoopOff(gap, NEVER), "a gap in the frames");
    }

    /** 2 % lean is enough; the upper limit counts the reading without the trim, so -25 % is in and free air is out. */
    @Test
    void theReadingIsBoundedWithoutTheTrim() {
        assertFalse(triggers(3, s -> sample(s.time, true, false, true, false, -0.05, 1.019, 5000)));
        assertTrue(triggers(3, s -> sample(s.time, true, false, true, false, -0.05, 1.02, 5000)));
        assertTrue(triggers(3, s -> sample(s.time, true, false, true, false, -0.25, 1 / 0.75, 5000)), "right at -25 %");
        assertTrue(triggers(3, s -> sample(s.time, true, false, true, false, -0.25, 1.06 / 0.75, 5000)), "6 % lean too");
        assertTrue(triggers(3, s -> sample(s.time, true, false, true, false, -0.02, 1.32, 5000)));
        assertFalse(triggers(3, s -> sample(s.time, true, false, true, false, -0.02, 1.34, 5000)));
        // Free air: the sensor's upper clamp of about lambda 1.9 at a target of 0.9.
        assertFalse(triggers(3, s -> sample(s.time, true, false, true, false, -0.25, 2.1, 5000)));
    }

    /**
     * Only the two states live tuning can vouch for count as held off; every other one, an unknown one and a gap breaks
     * the run of frames that a clear counts on.
     */
    @Test
    void everyFrameThatDoesNotSayHeldOffBreaksTheRun() throws IniParsingException {
        VeLiveDyno dyno = new VeLiveDyno(1, (c, rpm, load) -> 1, 0.3, true);
        VeLeanRescue rescue = new VeLeanRescue(dyno.ini, dyno.tunes);
        double time = 5;
        for (double state : new double[]{2, 1, 2}) {
            rescue.add(frame(time += 0.1, state), new VeRejectReason[2]);
            assertTrue(rescue.newest(0).loopOff, "state " + state);
            assertFalse(rescue.newest(0).correcting);
        }
        int breaks = rescue.loopOffBreaks();
        rescue.add(frame(time += 1.5, 2), new VeRejectReason[2]);
        assertEquals(breaks, rescue.loopOffBreaks(), "1.5 s is no gap");
        for (double state : new double[]{0, 3, 4, 5, 6, Double.NaN}) {
            rescue.add(frame(time += 0.1, state), new VeRejectReason[2]);
            assertFalse(rescue.newest(0).loopOff, "state " + state);
            assertEquals(++breaks, rescue.loopOffBreaks(), "state " + state);
            rescue.add(frame(time += 0.1, 2), new VeRejectReason[2]);
            assertEquals(breaks, rescue.loopOffBreaks());
        }
        rescue.add(frame(time + 1.51, 2), new VeRejectReason[2]);
        assertEquals(++breaks, rescue.loopOffBreaks(), "a gap");
    }

    private static VeAutotuneFrame frame(double time, double state) {
        java.util.Map<String, Double> values = VeAutotuneTestModel.rescueFrame(2000, 50, 1.0, 1.0);
        if (Double.isNaN(state)) {
            values.remove(VeLeanRescue.CORRECTION_STATE);
        } else {
            values.put(VeLeanRescue.CORRECTION_STATE, state);
        }
        return new VeAutotuneFrame(time, values, true, true);
    }

    // --- A 0 never takes fuel out ---

    /** The least minus trim that lets a clear begin: closed loop raises it above 0 the fastest. */
    private static final double SMALL = -0.025;
    private static final int ROW = 3;
    private static final int COL = 2;

    /**
     * A kept session held at a right cell with {@link #SMALL} trims, whose clears wait for {@code autoTrigger}. Every
     * short-term trim stands at +25 %, where the firmware clamps it: it comes back at that value together with closed
     * loop, and the simulated ECU then learns at high load with the shortest time constant the firmware has, 1 s.
     */
    private static VeLiveDyno kept() throws IniParsingException {
        VeLiveDyno dyno = new VeLiveDyno(1, (c, rpm, load) -> 1, 0.3, true);
        dyno.limit(VeLimits.DEFAULTS);
        dyno.detector = true;
        dyno.closedLoop = true;
        dyno.rescue = true;
        dyno.trims = new double[][][]{VeAutotuneTestModel.trims(SMALL), VeAutotuneTestModel.trims(0)};
        dyno.suspendedUntil = VeLiveDyno.SUSPEND_SECONDS;
        dyno.autoTrigger = false;
        dyno.run(VeLiveDyno.hold(ROW, COL), 1);
        for (double[] regions : dyno.integrators) {
            Arrays.fill(regions, 0.25);
        }
        dyno.startLive();
        dyno.run(VeLiveDyno.hold(ROW, COL), 3);
        assertTrue(dyno.writer.keepArmed().tookAt() >= dyno.startedAt, "the ECU took a write since Start");
        return dyno;
    }

    private static void run(VeLiveDyno dyno, double seconds) {
        dyno.run(VeLiveDyno.hold(ROW, COL), seconds);
    }

    /** From now on the ECU takes no keep-armed write: its suspend runs out 20 s after the one it took last. */
    private static double suspendRunsOut(VeLiveDyno dyno) {
        dyno.keepArmedFails = true;
        run(dyno, 0.2);
        return dyno.writer.keepArmed().tookAt() + VeLiveDyno.SUSPEND_SECONDS;
    }

    private static void until(VeLiveDyno dyno, double time) {
        run(dyno, time - dyno.time);
    }

    /** The clears may begin now, and one does within half a second. */
    private static void clearBegins(VeLiveDyno dyno) {
        dyno.autoTrigger = true;
        for (int i = 0; i < 25 && !dyno.clear.busy(); i++) {
            run(dyno, 0.02);
        }
        assertTrue(dyno.clear.busy());
    }

    /** Every write set a trim to 0 that took fuel out at that moment. */
    private static void assertOnlyAddedFuel(VeLiveDyno dyno) {
        for (double[] write : dyno.trimWrites) {
            assertEquals(0, write[3], 0);
            assertTrue(write[4] < 0, "a 0 over a trim of " + write[4]);
        }
    }

    private static double trimNow(VeLiveDyno dyno) {
        return dyno.trims[REAR][ROW][COL];
    }

    /** The suspend runs out while the answer to the read is on its way: no cell is written from it. */
    @Test
    void aSuspendThatLapsesBetweenTheReadAndTheWrite() throws IniParsingException {
        VeLiveDyno dyno = kept();
        double end = suspendRunsOut(dyno);
        until(dyno, end - VeAutotunePane.SUSPEND_MARGIN_SECONDS - 0.5);
        dyno.trimReadTakes = 3;
        clearBegins(dyno);
        double asked = dyno.time;
        until(dyno, asked + 2.9);
        assertFalse(dyno.suspended());
        assertEquals(VeTrimClear.Step.READING, dyno.clear.step());
        assertTrue(trimNow(dyno) > 0, "the trim has grown above 0 when the answer comes: " + trimNow(dyno));
        run(dyno, 5);
        assertTrue(dyno.trimWrites.isEmpty(), "nothing was written");
        assertEquals(VeTrimClear.LOOP_MAY_BE_BACK, dyno.clear.records().get(0).ended);
        assertEquals(1, dyno.clear.records().size(), "and no clear begins without the suspend");
        // The same with a write that waits for the link when the time is up.
        VeLiveDyno waiting = kept();
        until(waiting, suspendRunsOut(waiting) - VeAutotunePane.SUSPEND_MARGIN_SECONDS - 0.3);
        waiting.trimWriteWaits = 0.9;
        clearBegins(waiting);
        run(waiting, 8);
        assertTrue(waiting.trimWrites.isEmpty());
        assertEquals(VeTrimClear.LOOP_MAY_BE_BACK, waiting.clear.records().get(0).ended);
        // Within its last two seconds the suspend starts no clear either.
        VeLiveDyno late = kept();
        until(late, suspendRunsOut(late) - VeAutotunePane.SUSPEND_MARGIN_SECONDS + 0.05);
        late.autoTrigger = true;
        run(late, 8);
        assertTrue(late.clear.records().isEmpty());
        assertTrue(late.trimWrites.isEmpty());
    }

    /**
     * The suspend runs out while the cells are written one by one: the last ones are not sent. The last 2 s of the
     * suspend stay free, the time a slow write may need to reach the ECU.
     */
    @Test
    void aSuspendThatLapsesDuringTheWrites() throws IniParsingException {
        VeLiveDyno dyno = kept();
        double end = suspendRunsOut(dyno);
        until(dyno, end - VeAutotunePane.SUSPEND_MARGIN_SECONDS - 1.5);
        dyno.trimWriteWaits = 0.3;
        dyno.trimWriteTakes = 0.05;
        clearBegins(dyno);
        VeTrimClear.Record clear = null;
        while (dyno.time < end + 6) {
            int written = dyno.trimWrites.size();
            run(dyno, 0.02);
            if (dyno.trimWrites.size() > written) {
                assertTrue(dyno.time < end - 2 + 0.05, "written at " + dyno.time);
            }
            clear = dyno.clear.records().isEmpty() ? null : dyno.clear.records().get(0);
        }
        assertNotNull(clear);
        assertTrue(clear.written >= 2 && clear.written < clear.planned.size(), clear.written + " written");
        assertEquals(clear.written, clear.cleared, "what was written is read back and saved");
        assertEquals(VeTrimClear.LOOP_MAY_BE_BACK, clear.ended);
        assertOnlyAddedFuel(dyno);
        assertEquals(clear.written, dyno.trimWrites.size());
    }

    /**
     * Closed loop comes back in the middle of the writes although the time says that the suspend holds (the ECU does
     * something the console does not know of): the first frame that shows it ends the clear.
     */
    @Test
    void aFrameWithClosedLoopCorrectingEndsTheClear() throws IniParsingException {
        VeLiveDyno dyno = kept();
        dyno.trimWriteWaits = 0.3;
        clearBegins(dyno);
        while (dyno.trimWrites.size() < 2) {
            run(dyno, 0.02);
        }
        dyno.keepArmedFails = true;
        dyno.suspendedUntil = dyno.time;
        run(dyno, 0.2);
        assertTrue(trimNow(dyno) >= 0);
        run(dyno, 10);
        assertEquals(2, dyno.trimWrites.size());
        assertEquals(VeTrimClear.LOOP_MAY_BE_BACK, dyno.clear.records().get(0).ended);
        assertOnlyAddedFuel(dyno);
    }

    /**
     * The live data stops while the trims are read and the first write waits for the link: after 1.5 s without a frame no
     * cell is written, however long the suspend still holds; before that one is. Once data comes again the next decision
     * reads afresh and clears the block.
     */
    @Test
    void aFrameFeedThatStopsEndsTheClearAndTheNextOneReadsAfresh() throws IniParsingException {
        VeLiveDyno dyno = kept();
        dyno.trimReadTakes = 0.9;
        dyno.trimWriteWaits = 0.7;
        clearBegins(dyno);
        dyno.framesPaused = true;
        run(dyno, 5);
        assertTrue(dyno.trimWrites.isEmpty(), "none on old live data");
        assertEquals("the ECU's closed loop may be back, or live data was missing, so the other cells need a new read",
            dyno.clear.records().get(0).ended);
        dyno.framesPaused = false;
        dyno.trimReadTakes = 0;
        dyno.trimWriteWaits = 0.1;
        run(dyno, 8);
        assertEquals(2, dyno.clear.records().size());
        VeTrimClear.Record second = dyno.clear.records().get(1);
        assertNull(second.ended);
        assertEquals(second.planned.size(), second.cleared);
        assertEquals(second.planned.size(), dyno.trimWrites.size());
        assertOnlyAddedFuel(dyno);
        VeLiveDyno sooner = kept();
        sooner.trimReadTakes = 0.9;
        sooner.trimWriteWaits = 0.4;
        clearBegins(sooner);
        sooner.framesPaused = true;
        run(sooner, 5);
        assertEquals(1, sooner.trimWrites.size(), "one 1.3 s after the last frame, none 1.7 s after it");
        // The feed stops and the suspend runs out with it, unseen: nothing is written after the 20 s.
        VeLiveDyno blind = kept();
        double end = suspendRunsOut(blind);
        until(blind, end - VeAutotunePane.SUSPEND_MARGIN_SECONDS - 0.6);
        blind.trimWriteWaits = 0.4;
        clearBegins(blind);
        blind.framesPaused = true;
        until(blind, end + 0.5);
        assertTrue(trimNow(blind) > 0, "" + trimNow(blind));
        run(blind, 8);
        assertOnlyAddedFuel(blind);
        assertTrue(blind.trimWrites.size() <= 1, blind.trimWrites.size() + " written");
    }

    /** A slow clear does not let the suspend run out: the keep-armed writes go on while it runs. */
    @Test
    void aSlowClearKeepsTheSuspend() throws IniParsingException {
        VeLiveDyno dyno = kept();
        dyno.trimWriteWaits = 0.8;
        clearBegins(dyno);
        int kept = dyno.keepArmedWrites.size();
        run(dyno, 12);
        assertTrue(dyno.keepArmedWrites.size() >= kept + 2);
        assertEquals(0, dyno.lapsedSeconds, 1e-9);
        assertOnlyAddedFuel(dyno);
        assertTrue(dyno.trimWrites.size() >= 12, dyno.trimWrites.size() + " written");
    }

    /**
     * A session that does not keep the suspend, on a tune with it on: the ECU's own 20 s after a VE edit are no reason
     * for this clear, as nothing renews them. Such a session exists only where the tune has no rear table on the
     * settings page ({@link VeKeepArmed#of}).
     */
    @Test
    void aSessionThatDoesNotKeepTheSuspendDoesNotClearDuringIt() throws IniParsingException {
        VeLiveDyno dyno = kept();
        dyno.writer.stop("Stopped.");
        dyno.keepArmed = false;
        dyno.suspendedUntil = dyno.time + 15;
        dyno.startLive();
        dyno.autoTrigger = true;
        run(dyno, 14);
        assertTrue(dyno.clear.records().isEmpty());
        assertTrue(dyno.trimWrites.isEmpty());
    }

    // --- The same in the tab: what the link's thread asks right before a write ---

    private static final int PANE_ROW = 3;
    private static final int PANE_COL = 3;
    /** Bits of byte 140 in the test tune's settings. */
    private static final int DETECTOR = 1;
    private static final int CLOSED_LOOP = 2;

    private interface Meanwhile {
        void happens(VeTrimRide ride);
    }

    /**
     * A kept session in the tab with a trim cell's write waiting on the link; {@code meanwhile} happens, then the write
     * gets the link.
     */
    private static void onTheLink(boolean sent, String what, Meanwhile meanwhile) throws Exception,
            IniParsingException {
        VeTrimRide.on(0, 2, ride -> {
            ride.rig.ecu.trims = new double[][][]{VeAutotuneTestModel.trims(-0.10), VeAutotuneTestModel.trims(0)};
            ride.rig.ecu.keepArmedTaken = () -> { };
            ride.start();
            ride.rig.ecu.holdTrimWrites = true;
            for (int i = 0; i < 60 && ride.rig.ecu.heldTrimWrites.isEmpty(); i++) {
                ride.hold(PANE_ROW, PANE_COL, VeAutotunePane.TEST_FRAME_SECONDS);
            }
            assertEquals(1, ride.rig.ecu.heldTrimWrites.size(), "a cell write waits on the link");
            meanwhile.happens(ride);
            ride.rig.ecu.releaseTrimWrite();
            assertEquals(sent ? 1 : 0, ride.rig.ecu.trimWrites.size(), what);
            assertEquals(sent ? 0 : 1, ride.rig.ecu.trimWritesHeldBack, what);
        }, VeTrimRide.With.LEARNING, VeTrimRide.With.RESCUE);
    }

    private static void show(VeTrimRide ride, Double state) {
        java.util.Map<String, Double> frame = VeAutotuneTestModel.rescueFrame(4000, 90, 1.1, 1.0);
        if (state == null) {
            frame.remove(VeLeanRescue.CORRECTION_STATE);
        } else {
            frame.put(VeLeanRescue.CORRECTION_STATE, state);
        }
        ride.rig.pane.showFrame(frame);
    }

    private static void ramSetting(VeTrimRide ride, int bit, boolean on) {
        byte[] ram = ride.rig.ecu.ram.getContent();
        ram[140] = (byte) (on ? ram[140] | bit : ram[140] & ~bit);
    }

    /** No tick comes between what happens and the write: only the question on the link's thread can hold it back. */
    @Test
    void theLinksThreadHoldsAWriteBack() throws Exception, IniParsingException {
        onTheLink(true, "nothing happens", ride -> { });
        onTheLink(true, "a frame with the suspend", ride -> show(ride, 2.0));
        onTheLink(false, "a frame with closed loop correcting", ride -> show(ride, 0.0));
        onTheLink(false, "a correcting frame, then a suspended one", ride -> {
            show(ride, 0.0);
            show(ride, 2.0);
        });
        onTheLink(false, "a frame that does not say", ride -> show(ride, null));
        onTheLink(false, "a frame with the crank delay", ride -> show(ride, 4.0));
        onTheLink(true, "no frame for 1.4 s", ride -> ride.rig.time += 1.4);
        onTheLink(false, "no frame for 1.6 s", ride -> ride.rig.time += 1.6);
        onTheLink(false, "the suspend switched off in the ECU", ride -> ramSetting(ride, DETECTOR, false));
        onTheLink(true, "closed loop switched off in the ECU", ride -> ramSetting(ride, CLOSED_LOOP, false));
        onTheLink(false, "the setting switched off", ride -> ride.rig.pane.settingsSection.rescue.setSelected(false));
        onTheLink(false, "Stop", ride -> ride.rig.pane.start.doClick());
        onTheLink(false, "18 s later, with live data", ride -> {
            for (int i = 0; i < 180; i++) {
                ride.rig.time += 0.1;
                show(ride, 2.0);
            }
        });
    }

    /**
     * A tune with closed loop off: the ECU never takes a trim back, no suspend is needed, and the clear works. Switched
     * on in the ECU before a write gets the link, closed loop holds that write back.
     */
    @Test
    void withClosedLoopOffInTheTuneTheClearWorksUntilItIsSwitchedOn() throws Exception, IniParsingException {
        for (boolean switchedOn : new boolean[]{false, true}) {
            for (boolean detector : new boolean[]{true, false}) {
                javax.swing.SwingUtilities.invokeAndWait(() -> {
                    try {
                        closedLoopOff(switchedOn, detector);
                    } catch (IniParsingException e) {
                        throw new IllegalStateException(e);
                    }
                });
            }
        }
    }

    /** A tune with closed loop off, and rear trims of -10 %; no session yet. */
    private static VeAutotuneLivePaneTest.Rig loopOffRig(boolean detector) throws IniParsingException {
        VeAutotuneLivePaneTest.Rig rig = new VeAutotuneLivePaneTest.Rig(VeAutotuneTestModel.rescueSuspendIni(),
            VeAutotuneTestModel.suspendSettings(VeAutotuneTestModel.ltftCorrecting(VeAutotuneTestModel.image(true)),
                detector, false, false, 0, true), new double[][][]{VeAutotuneTestModel.trims(-0.10),
            VeAutotuneTestModel.trims(0)}, new com.rusefi.core.preferences.storage.Node());
        rig.ecu.running = true;
        rig.ecu.keepArmedTaken = () -> { };
        rig.pane.wallClock = () -> Math.round(rig.time * 1000);
        return rig;
    }

    /** The rear reads lean by its trim of -10 %. */
    private static java.util.Map<String, Double> loopOffFrame() {
        java.util.Map<String, Double> frame = VeAutotuneTestModel.rescueFrame(2000, 50, 1 / 0.9, 1.0);
        frame.put(VeLeanRescue.CORRECTION_STATE, VeLeanRescue.STATE_OFF_IN_TUNE);
        frame.put("ltftCorrecting", 1.0);
        frame.put("ltftCorrection1", -10.0);
        return frame;
    }

    private static void closedLoopOff(boolean switchedOn, boolean detector) throws IniParsingException {
        VeAutotuneLivePaneTest.Rig rig = loopOffRig(detector);
        java.util.Map<String, Double> frame = loopOffFrame();
        rig.frames(frame, 1);
        rig.pane.start.doClick();
        assertTrue(rig.pane.liveActive(), rig.notes.toString());
        assertTrue(rig.windowText.contains(VeLiveWindow.CLEARS_TRIMS_LOOP_OFF), rig.windowText);
        assertFalse(rig.windowText.contains(VeLiveWindow.CLEARS_TRIMS), rig.windowText);
        String details = rig.pane.detailsText();
        assertTrue(details.contains("\n  " + VeLiveWindow.CLEAR_ON_NO_CLOSED_LOOP + "\n"), details);
        rig.ecu.holdTrimWrites = true;
        for (int i = 0; i < 60 && rig.ecu.heldTrimWrites.isEmpty(); i++) {
            rig.frames(frame, VeAutotunePane.TEST_FRAME_SECONDS);
        }
        assertEquals(1, rig.ecu.heldTrimWrites.size(), "a cell write waits on the link");
        if (switchedOn) {
            rig.ecu.ram.getContent()[140] |= CLOSED_LOOP;
            rig.ecu.releaseTrimWrite();
            assertTrue(rig.ecu.trimWrites.isEmpty(), "closed loop is on in the ECU now");
            return;
        }
        rig.ecu.holdTrimWrites = false;
        rig.ecu.releaseTrimWrite();
        rig.frames(frame, 1);
        assertEquals(16, rig.ecu.trimWrites.size());
        assertEquals(1, rig.ecu.saves);
        assertEquals(0, rig.ecu.edits, "no VE write");
    }

    /**
     * A slow link: the trim read takes 1.2 s and no frame comes meanwhile, nor for 0.4 s while a cell write waits. The
     * suspend holds by its time, so the block is cleared, by the first clear.
     */
    @Test
    void aReadOf1200MillisecondsClears() throws Exception, IniParsingException {
        VeTrimRide.on(0, 2, ride -> {
            ride.rig.ecu.trims = new double[][][]{VeAutotuneTestModel.trims(-0.10), VeAutotuneTestModel.trims(0)};
            ride.rig.ecu.keepArmedTaken = () -> { };
            ride.start();
            ride.rig.ecu.holdReads = true;
            for (int i = 0; i < 60 && ride.rig.ecu.heldRead == null; i++) {
                ride.hold(PANE_ROW, PANE_COL, VeAutotunePane.TEST_FRAME_SECONDS);
            }
            assertNotNull(ride.rig.ecu.heldRead, "the clear's read is on the link");
            ride.rig.time += 1.2;
            ride.rig.ecu.holdReads = false;
            ride.rig.ecu.holdTrimWrites = true;
            ride.rig.ecu.answerHeldRead();
            for (int i = 0; i < 9; i++) {
                assertEquals(1, ride.rig.ecu.heldTrimWrites.size(), i + " written");
                ride.rig.time += i == 4 ? 0.4 : 0;
                ride.rig.ecu.releaseTrimWrite();
                ride.hold(PANE_ROW, PANE_COL, VeAutotunePane.TEST_FRAME_SECONDS);
            }
            assertEquals(9, ride.rig.ecu.trimWrites.size());
            assertEquals(1, ride.rig.pane.trimClear.records().size());
            VeTrimClear.Record clear = ride.rig.pane.trimClear.records().get(0);
            assertNull(clear.ended);
            assertEquals(9, clear.cleared);
        }, VeTrimRide.With.LEARNING, VeTrimRide.With.RESCUE);
    }

    /**
     * A clear slower than 5 s on the one link that everything shares: the tab sends its keep-armed write meanwhile, so
     * the suspend holds.
     */
    @Test
    void aSlowClearInTheTabKeepsTheSuspend() throws Exception, IniParsingException {
        VeTrimRide.on(0, 2, ride -> {
            ride.rig.ecu.trims = new double[][][]{VeAutotuneTestModel.trims(-0.10), VeAutotuneTestModel.trims(0)};
            ride.rig.ecu.keepArmedTaken = () -> { };
            ride.start();
            ride.rig.ecu.link = new VeApplySequenceTest.FakeEcu.Link(0.4, () -> ride.rig.time);
            for (int i = 0; i < 60 && !ride.rig.pane.trimClear.busy(); i++) {
                ride.hold(PANE_ROW, PANE_COL, VeAutotunePane.TEST_FRAME_SECONDS);
            }
            assertTrue(ride.rig.pane.trimClear.busy());
            int before = ride.rig.ecu.keepArmedWrites;
            double from = ride.rig.time;
            int during = 0;
            while (ride.rig.pane.trimClear.busy()) {
                // Counted while the clear still runs: the step that ends it may send one as well.
                during = ride.rig.ecu.keepArmedWrites - before;
                ride.hold(PANE_ROW, PANE_COL, VeAutotunePane.TEST_FRAME_SECONDS);
            }
            assertTrue(ride.rig.time - from > 5, "the clear took " + (ride.rig.time - from) + " s");
            assertTrue(during > 0, "a keep-armed write goes out during the clear");
            assertEquals(9, ride.rig.pane.trimClear.records().get(0).cleared);
        }, VeTrimRide.With.LEARNING, VeTrimRide.With.RESCUE);
    }

    // --- Tuning's Manual write mode ---

    private static final String PAUSED = "Paused: Tuning is in Manual write mode";

    /** Nothing goes out in Manual write mode, though the suspend of a kept session still holds; in Auto the clear runs. */
    @Test
    void inManualWriteModeAKeptSessionClearsNothing() throws Exception, IniParsingException {
        VeTrimRide.on(0, 2, ride -> {
            ride.rig.ecu.keepArmedTaken = () -> { };
            ride.start();
            ride.hold(PANE_ROW, PANE_COL, 3);
            assertTrue(ride.rig.ecu.keepArmedWrites >= 1, "the suspend is armed");
            ride.rig.ecu.manual = true;
            ride.hold(PANE_ROW, PANE_COL, 0.2);
            ride.rig.ecu.trims = new double[][][]{VeAutotuneTestModel.trims(-0.10), VeAutotuneTestModel.trims(0)};
            ride.hold(PANE_ROW, PANE_COL, 12);
            ride.upToDate();
            assertTrue(ride.rig.pane.liveState.getText().contains(PAUSED), ride.rig.pane.liveState.getText());
            assertTrue(ride.rig.ecu.trimWrites.isEmpty());
            assertEquals(0, ride.rig.ecu.saves);
            ride.rig.ecu.manual = false;
            ride.hold(PANE_ROW, PANE_COL, 5);
            assertEquals(9, ride.rig.ecu.trimWrites.size());
            assertEquals(1, ride.rig.ecu.saves);
        }, VeTrimRide.With.LEARNING, VeTrimRide.With.RESCUE);
    }

    /** The same with closed loop off in the tune, where no suspend is needed, and with the switch during the writes. */
    @Test
    void inManualWriteModeATuneWithClosedLoopOffClearsNothing() throws Exception, IniParsingException {
        for (boolean detector : new boolean[]{true, false}) {
            javax.swing.SwingUtilities.invokeAndWait(() -> {
                try {
                    manualWithClosedLoopOff(detector);
                } catch (IniParsingException e) {
                    throw new IllegalStateException(e);
                }
            });
        }
    }

    private static void manualWithClosedLoopOff(boolean detector) throws IniParsingException {
        VeAutotuneLivePaneTest.Rig rig = loopOffRig(detector);
        java.util.Map<String, Double> frame = loopOffFrame();
        java.util.Map<String, Double> right = VeAutotuneTestModel.rescueFrame(2000, 50, 1.0, 1.0);
        right.put(VeLeanRescue.CORRECTION_STATE, VeLeanRescue.STATE_OFF_IN_TUNE);
        rig.frames(right, 1);
        rig.pane.start.doClick();
        rig.frames(right, 3);
        rig.ecu.manual = true;
        rig.frames(frame, 10);
        assertTrue(rig.pane.liveState.getText().contains(PAUSED), rig.pane.liveState.getText());
        assertTrue(rig.ecu.trimWrites.isEmpty());
        assertEquals(0, rig.ecu.saves);
        // In Auto the clear begins; Manual again with two cells written and the third waiting for the link.
        rig.ecu.manual = false;
        rig.ecu.holdTrimWrites = true;
        for (int i = 0; i < 60 && rig.ecu.heldTrimWrites.isEmpty(); i++) {
            rig.frames(frame, VeAutotunePane.TEST_FRAME_SECONDS);
        }
        rig.ecu.releaseTrimWrite();
        rig.ecu.releaseTrimWrite();
        assertEquals(1, rig.ecu.heldTrimWrites.size());
        rig.ecu.manual = true;
        rig.frames(frame, VeAutotunePane.TEST_FRAME_SECONDS);
        rig.ecu.releaseTrimWrite();
        rig.frames(frame, 5);
        assertEquals(2, rig.ecu.trimWrites.size());
        assertEquals(1, rig.pane.trimClear.records().size());
        assertEquals("live tuning stopped or paused, or the setting was switched off",
            rig.pane.trimClear.records().get(0).ended);
        assertEquals(2, rig.pane.trimClear.records().get(0).cleared, "read back");
        // [tag:ve_trim_clear_save_owed] The save of the two written changes no tune: it goes out in Manual too.
        assertEquals(1, rig.ecu.saves);
        rig.ecu.manual = false;
        rig.ecu.holdTrimWrites = false;
        rig.frames(frame, 5);
        assertEquals(16, rig.ecu.trimWrites.size(), "in Auto the rest follows");
        assertEquals(2, rig.ecu.saves);
    }

    // --- A clear that was not read back ---

    private static String details(VeTrimRide ride) {
        String details = ride.rig.pane.detailsText();
        return details.substring(details.indexOf("\n" + VeSettingsSection.RESCUE_TEXT));
    }

    private static String box(VeTrimRide ride) {
        VeTableCells.Source source = ride.rig.pane.tableView.cells().source();
        return VeCockpit.cellStatus(source, REAR, PANE_ROW, PANE_COL).text + ": "
            + VeCockpit.detail(source, REAR, PANE_ROW, PANE_COL, VeTableCells.View.VE);
    }

    /** What the tab says while a clear's zeros are in the ECU and no trims were read since: nothing it does not know. */
    private static void assertSaysNotRead(VeTrimRide ride, String at) {
        String details = details(ride);
        // [tag:ve_trim_clear_save_owed] The save goes out all the same.
        assertTrue(details.contains("; not read back; save asked for ("), at + details);
        assertFalse(details.contains("Now: "), at + details);
        assertFalse(details.contains("did not keep the clear"), at + details);
        assertTrue(details.contains("during live tuning): not read since the last clear.\n"), at + details);
        assertEquals("Done - move on: Average on target · band ± 2 %", box(ride), at);
        assertFalse(ride.hover(REAR, PANE_ROW, PANE_COL).contains("ECU trim"),
            at + ride.hover(REAR, PANE_ROW, PANE_COL));
    }

    private static String stopped(VeTrimRide ride) {
        ride.upToDate();
        String text = ride.rig.pane.liveState.getText();
        return text.substring(text.indexOf("Front: ")).split(" Accel ")[0];
    }

    private static void clearing(Meanwhile body, VeTrimRide.With... with) throws Exception, IniParsingException {
        List<VeTrimRide.With> all = new ArrayList<>(Arrays.asList(with));
        all.add(VeTrimRide.With.RESCUE);
        VeTrimRide.on(0, 2, ride -> {
            ride.rig.ecu.keepArmedTaken = () -> { };
            ride.rig.ecu.trims = new double[][][]{VeAutotuneTestModel.trims(-0.15), VeAutotuneTestModel.trims(0)};
            ride.start();
            // Manual write mode keeps the clear away until the cell is done under its trim.
            ride.rig.ecu.manual = true;
            ride.hold(PANE_ROW, PANE_COL, 15);
            ride.upToDate();
            assertTrue(ride.hover(REAR, PANE_ROW, PANE_COL).contains("ECU trim -15.0 %"),
                ride.hover(REAR, PANE_ROW, PANE_COL));
            assertTrue(ride.rig.ecu.trimWrites.isEmpty());
            ride.rig.ecu.manual = false;
            body.happens(ride);
        }, all.toArray(new VeTrimRide.With[0]));
    }

    /** The read-back fails: the tab claims nothing until a read, which it asks for by itself, shows what the ECU has. */
    @Test
    void aFailedReadBackClaimsNothingUntilTheTrimsAreRead() throws Exception, IniParsingException {
        for (boolean readAgain : new boolean[]{false, true}) {
            clearing(ride -> {
                VeApplySequenceTest.FakeEcu ecu = ride.rig.ecu;
                ecu.afterTrimWrite = () -> ecu.readWorks = false;
                for (int i = 0; i < 60 && ride.rig.pane.trimClear.records().isEmpty(); i++) {
                    ride.hold(PANE_ROW, PANE_COL, VeAutotunePane.TEST_FRAME_SECONDS);
                }
                ride.hold(PANE_ROW, PANE_COL, 3);
                ride.upToDate();
                assertEquals(9, ecu.trimWrites.size());
                assertSaysNotRead(ride, "live: ");
                ecu.readWorks = readAgain;
                int reads = ecu.reads;
                ride.hold(PANE_ROW, PANE_COL, 3);
                ride.upToDate();
                if (readAgain) {
                    assertEquals(reads + 1, ecu.reads, "one good read is enough");
                    String details = details(ride);
                    assertTrue(details.contains("; not read back; save asked for (the read-back failed). Now: 9 of 9 "
                        + "still at 0 or above -0.5 %."), details);
                    assertFalse(details.contains("not read since the last clear"), details);
                    assertEquals("Done - move on: Average on target · band ± 2 %", box(ride));
                }
                ride.stop();
                assertEquals("Front: no cell changed." + (readAgain ? " Old ECU trims were cleared."
                    : " Old ECU trims may have been cleared: they were not read back."), stopped(ride));
                if (!readAgain) {
                    assertSaysNotRead(ride, "after Stop: ");
                }
            });
        }
    }

    /**
     * [tag:ve_locked_fit] The read-back failed, and the engine runs on after Stop. With a locked cell and a tune that
     * learns trims the tab reads the trims again for that cell's line, and every text about the clear goes by that read.
     */
    @Test
    void aReadForALockedCellShowsWhatTheClearDid() throws Exception, IniParsingException {
        for (boolean kept : new boolean[]{true, false}) {
            clearing(ride -> {
                VeApplySequenceTest.FakeEcu ecu = ride.rig.ecu;
                JTable grid = ride.rig.pane.tableView.grids.get(REAR).table;
                grid.changeSelection(grid.getRowCount() - 1, 1 + 4, false, false);
                ride.rig.pane.tableView.lock.actionPerformed(null);
                for (int row = 0; row < VeTrimRide.ROWS; row++) {
                    for (int col = 0; col < VeTrimRide.COLS; col++) {
                        ecu.trims[REAR][row][col] = row == 0 || col < 2 ? -0.02 : -0.15;
                    }
                }
                ecu.trimWritesHold = kept;
                ecu.afterTrimWrite = () -> ecu.readWorks = false;
                ride.hold(PANE_ROW, PANE_COL, 8);
                ride.stop();
                assertSaysNotRead(ride, "after Stop: ");
                assertEquals("Front: no cell changed. Old ECU trims may have been cleared: they were not read back.",
                    stopped(ride));
                ecu.readWorks = true;
                int reads = ecu.reads;
                ride.hold(PANE_ROW, PANE_COL, 12);
                ride.upToDate();
                assertTrue(ecu.reads > reads, "read for the locked cell, the engine still runs");
                String details = details(ride);
                assertFalse(details.contains("not read since the last clear"), details);
                assertTrue(details.contains(kept ? "Now: 9 of 9 still at 0 or above -0.5 %."
                    : "Now: 9 of 9 back below -0.5 % (largest -15 %): the ECU did not keep the clear."), details);
                String largest = details.substring(details.indexOf("Largest negative trims"));
                assertTrue(largest.contains(kept ? ": Rear -2 % at " : ": Rear -15 % at "), largest);
                assertEquals("Front: no cell changed. " + (kept ? "Old ECU trims were cleared." : "Nothing was changed."),
                    stopped(ride));
                assertEquals(kept ? "Done - move on: Average on target · band ± 2 %" : "Trim -15 % holds it - Move trims: "
                    + "Average on target · band ± 2 % · ECU trim -15 %", box(ride));
                assertEquals(!kept, ride.hover(REAR, PANE_ROW, PANE_COL).contains("ECU trim -15.0 %"),
                    ride.hover(REAR, PANE_ROW, PANE_COL));
            }, VeTrimRide.With.LEARNING);
        }
    }

    /**
     * Stop while the cells are written on a slow link: the write on its way still lands and counts, and the line says
     * what may have happened until the trims are read, here once the engine stands.
     */
    @Test
    void aStopDuringTheWritesClaimsNothingUntilTheTrimsAreRead() throws Exception, IniParsingException {
        clearing(ride -> {
            VeApplySequenceTest.FakeEcu ecu = ride.rig.ecu;
            ecu.link = new VeApplySequenceTest.FakeEcu.Link(0.25, () -> ride.rig.time);
            for (int i = 0; i < 100 && ecu.trimWrites.size() < 3; i++) {
                ride.hold(PANE_ROW, PANE_COL, VeAutotunePane.TEST_FRAME_SECONDS);
            }
            assertEquals(3, ecu.trimWrites.size());
            ride.rig.pane.start.doClick();
            assertFalse(ride.rig.pane.liveActive());
            ride.hold(PANE_ROW, PANE_COL, 2);
            ride.upToDate();
            assertEquals(4, ecu.trimWrites.size(), "the one on its way at Stop");
            assertEquals(4, ride.rig.pane.trimClear.records().get(0).sent);
            assertSaysNotRead(ride, "after Stop: ");
            assertEquals("Front: no cell changed. Old ECU trims may have been cleared: they were not read back.",
                stopped(ride));
            ecu.link = null;
            ride.engineStops();
            assertTrue(details(ride).contains("Now: 4 of 4 still at 0 or above -0.5 %."), details(ride));
            assertEquals("Front: no cell changed. Old ECU trims were cleared.", stopped(ride));
        });
    }

    /** An ECU that acknowledges the writes and keeps its trims: read back, so nothing was changed, for sure. */
    @Test
    void aRefusedClearChangedNothing() throws Exception, IniParsingException {
        clearing(ride -> {
            ride.rig.ecu.trimWritesHold = false;
            ride.hold(PANE_ROW, PANE_COL, 6);
            assertEquals(9, ride.rig.ecu.trimWrites.size());
            ride.stop();
            assertEquals("Front: no cell changed. Nothing was changed.", stopped(ride));
        });
    }
}
