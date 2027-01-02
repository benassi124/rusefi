package com.rusefi.ui.widgets.tune;

import com.opensr5.ConfigurationImage;
import com.opensr5.ini.IniFileModel;
import com.rusefi.binaryprotocol.BinaryProtocol;
import com.rusefi.config.generated.Integration;
import com.rusefi.ini.reader.IniParsingException;
import com.rusefi.io.ConnectionStatusLogic;
import com.rusefi.io.LinkConnector;
import com.rusefi.io.OwnerMutationGate;
import com.rusefi.ui.UIContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.swing.SwingUtilities;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * [tag:ve_same_run] What the tab itself asks of the ECU ({@code LiveEcu}: the trim save, the trim reset, a trim cell's
 * zero, the keep-armed write and the trim read) on the real link of the console, whose ECU is
 * {@link VeKeepArmedLinkTest.EcuStream}. The test holds the link's thread while the ECU, the link or a permission
 * changes, as a slow request ahead of it does.
 */
class VeSendGateTest {
    private static final boolean METRIC = true;

    private UIContext context;
    private IniFileModel ini;
    private ConfigurationImage ram;
    private VeAutotunePane pane;
    private VeApplySequence.Ecu live;
    private VeKeepArmed keep;
    private final List<VeKeepArmedLinkTest.EcuStream> streams = new ArrayList<>();
    /** The link the console uses now, and its ECU. */
    private volatile BinaryProtocol protocol;
    private VeKeepArmedLinkTest.EcuStream stream;
    private OwnerMutationGate.Lease lease;

    @BeforeEach
    void connect() throws Exception, IniParsingException {
        ini = VeAutotuneTestModel.ini();
        ConfigurationImage image = VeAutotuneTestModel.image(METRIC);
        ram = image.clone();
        context = new UIContext();
        link();
        context.getLinkManager().setConnector(new LinkConnector() {
            @Override
            public void connectAndReadConfiguration(BinaryProtocol.Arguments arguments,
                                                    ConnectionStatusLogic.Listener listener) {
            }

            /** As the console's connector does: over the link there is when the command queue gets to it. */
            @Override
            public void send(String command, boolean fireEvent) throws InterruptedException {
                protocol.doSend(command, fireEvent);
            }

            @Override
            public BinaryProtocol getBinaryProtocol() {
                return protocol;
            }
        });
        context.iniFileState.setIniFileModelForTest(ini);
        keep = VeKeepArmed.of(Collections.singletonList(VeOldLimits.tune(new VeAutotune(ini, image,
            ini.getVeAnalyzeMaps().get(0)))), null);
        SwingUtilities.invokeAndWait(() -> {
            context.fireConfigImageChanged(image);
            pane = new VeAutotunePane(context, VeOldLimits.node());
            live = pane.liveEcuForUnitTest();
            pane.refresh();
            pane.showFrame(frame(100));
        });
    }

    /** The ECU is on a new link from now on; the stream of the one before stays open. */
    private void link() {
        VeKeepArmedLinkTest.EcuStream next = new VeKeepArmedLinkTest.EcuStream();
        streams.add(next);
        stream = next;
        protocol = new BinaryProtocol(context.getLinkManager(), next) {
            @Override
            public ConfigurationImage getControllerConfiguration() {
                return ram;
            }

            @Override
            public IniFileModel getIniFileNullable() {
                return ini;
            }

            @Override
            public IniFileModel getIniFile() {
                return ini;
            }

            @Override
            public boolean isSinglePageController() {
                return false;
            }
        };
    }

    @AfterEach
    void closeLinks() {
        if (lease != null) {
            lease.close();
        }
        for (VeKeepArmedLinkTest.EcuStream each : streams) {
            each.replies.shutdownNow();
            each.close();
        }
        context.getLinkManager().COMMUNICATION_EXECUTOR.shutdownNow();
    }

    /** The engine stands with the ignition on; the ECU is up for so many seconds. */
    private static Map<String, Double> frame(double up) {
        Map<String, Double> frame = VeAutotuneTestModel.frame(METRIC, 0, 100, 1.0, 1.0);
        frame.put("TPSValue", 0.0);
        frame.put(VeLtftTrims.UPTIME, up);
        return frame;
    }

    /** The ECU restarts on a link that outlives it: its uptime goes back. */
    private void ecuRestarts() {
        pane.showFrame(frame(1));
    }

    private void remoteLease() {
        try {
            lease = context.getLinkManager().acquireOwnerMutationLease(protocol.getConnectionGeneration(), 5,
                TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * What the ECU answers to a request that waited for the link while something changed; "none" for the answer that
     * says nothing was sent (null).
     */
    private <T> Object asked(Consumer<Consumer<T>> request, Runnable change) throws Exception {
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch busy = new CountDownLatch(1);
        context.getLinkManager().submit(() -> {
            held.countDown();
            try {
                busy.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(held.await(30, TimeUnit.SECONDS), "the link's thread is held");
        CompletableFuture<Object> answer = new CompletableFuture<>();
        SwingUtilities.invokeAndWait(() -> {
            request.accept(said -> answer.complete(said == null ? "none" : said));
            change.run();
        });
        busy.countDown();
        return answer.get(30, TimeUnit.SECONDS);
    }

    /** As {@link #asked}, where the change comes after the ECU's answer and before the tab hears it. */
    private <T> Object answered(Consumer<Consumer<T>> request, Runnable change) throws Exception {
        CompletableFuture<Object> answer = new CompletableFuture<>();
        SwingUtilities.invokeAndWait(() -> {
            request.accept(said -> answer.complete(said == null ? "none" : said));
            // The answers wait for this thread until the change is through.
            CountDownLatch linkFree = new CountDownLatch(1);
            context.getLinkManager().submit(linkFree::countDown);
            try {
                assertTrue(linkFree.await(30, TimeUnit.SECONDS), "the link is done");
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            change.run();
        });
        return answer.get(30, TimeUnit.SECONDS);
    }

    private void zero(Consumer<Boolean> result) {
        live.zeroTrimCell(live.zeroCell(1, 0, 0), () -> true, result);
    }

    private void keepArmed(Consumer<VeKeepArmed.Answer> result) {
        live.keepArmed(keep.offset, ram.getRange(keep.offset, keep.size), () -> true, result);
    }

    private void readTrims(Consumer<double[][][]> result) {
        live.readTrims(result);
    }

    private static long saves(VeKeepArmedLinkTest.EcuStream stream) {
        synchronized (stream.requests) {
            return stream.requests.stream().filter(r -> (char) r[2] == Integration.TS_EXECUTE
                && new String(Arrays.copyOfRange(r, 3, r.length - 4), StandardCharsets.US_ASCII)
                .equals(VeLtftTrims.SAVE_COMMAND)).count();
        }
    }

    /** The console's text command on a closed link is confirmed although no ECU heard it. */
    @Test
    void aClosedLinkConfirmsASaveNobodyAnswered() throws Exception {
        List<String> confirmed = Collections.synchronizedList(new ArrayList<>());
        context.getCommandQueue().addListener(confirmed::add);
        stream.close();
        protocol.doSend(VeLtftTrims.SAVE_COMMAND, true);
        assertEquals(Collections.singletonList(VeLtftTrims.SAVE_COMMAND), confirmed);
        assertTrue(stream.requests.isEmpty(), "nothing was sent");
    }

    @Test
    void aSaveWhoseLinkClosedWhileItWaited() throws Exception {
        assertEquals(false, asked(live::saveTrims, stream::close), "the save stays owed");
        assertEquals(0, saves(stream), "nothing was sent");
    }

    @Test
    void aSaveAskedOnOneLinkWhileAnotherIsUpWhenItsTurnComes() throws Exception {
        VeKeepArmedLinkTest.EcuStream before = stream;
        // Another text command is ahead of it.
        Object said = asked((Consumer<Boolean> result) -> {
            context.getCommandQueue().write("writeconfig", 3000);
            waitForText();
            live.saveTrims(result);
        }, this::link);
        assertEquals(false, said, "the save stays owed");
        assertEquals(0, saves(before), "the link before is not used any more");
        assertEquals(0, saves(stream), "another ECU is told nothing");
    }

    /** The command queue has handed its first command to the link of now. */
    private void waitForText() {
        java.util.concurrent.ThreadPoolExecutor thread =
            (java.util.concurrent.ThreadPoolExecutor) context.getLinkManager().COMMUNICATION_EXECUTOR;
        for (int i = 0; i < 3000 && thread.getQueue().isEmpty(); i++) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
        assertFalse(thread.getQueue().isEmpty(), "the command ahead waits for the link");
    }

    @Test
    void aSaveTheEcuAnswersWithAnError() throws Exception {
        stream.script.add(new long[]{0, Integration.TS_RESPONSE_UNRECOGNIZED_COMMAND});
        assertEquals(false, asked(live::saveTrims, () -> {
        }), "the save stays owed");
        assertEquals(1, saves(stream), "sent once: who owes the save asks again");
    }

    @Test
    void aSaveOnItsOwnLinkIsSentOnceAndTheEcusOkCounts() throws Exception {
        assertEquals(true, asked(live::saveTrims, () -> {
        }));
        assertEquals(1, saves(stream));
        assertEquals(1, stream.requests.size());
    }

    @Test
    void aSaveThatWaitsWhileTheEcuRestarts() throws Exception {
        assertEquals(false, asked(live::saveTrims, this::ecuRestarts), "the save stays owed");
        assertEquals(0, saves(stream), "not sent: the ECU has other trims now");
    }

    /** The ECU's OK reached the console, and before the tab hears it the link or the ECU is not the same any more. */
    @Test
    void anOkToASaveHeardWhenItsRunIsOver() throws Exception {
        assertEquals(false, answered(live::saveTrims, this::ecuRestarts), "a restart");
        assertEquals(1, saves(stream));
        assertEquals(false, answered(live::saveTrims, this::link), "another link");
        assertEquals(0, saves(stream));
        assertEquals(false, answered(live::saveTrims, stream::close), "a closed link");
        assertEquals(1, saves(stream));
    }

    /** Neither waits for the write mode or a review: a save changes no tune, and a reset ends what is begun. */
    @Test
    void aSaveAndAResetGoOutInManualWriteModeAndDuringAReview() throws Exception {
        assertEquals(true, asked(live::saveTrims, () -> context.tuneWriteSettings.setManual(true)));
        assertEquals(true, asked(live::resetTrims, () -> context.setTuneReviewInProgress(true)));
        assertEquals(2, stream.requests.size());
    }

    /** A remote owner has the link: the console may not send, so nothing was saved or cleared. */
    @Test
    void aSaveAndAResetThatWaitWhileARemoteOwnerTakesTheLink() throws Exception {
        assertEquals(false, asked(live::saveTrims, this::remoteLease));
        lease.close();
        assertEquals(false, asked(live::resetTrims, this::remoteLease));
        assertTrue(stream.requests.isEmpty(), "nothing was sent");
    }

    @Test
    void aResetThatWaitsWhileTheEcuRestarts() throws Exception {
        assertEquals(false, asked(live::resetTrims, this::ecuRestarts));
        assertTrue(stream.requests.isEmpty(), "not sent: the ECU runs its burned VE again, which may need its trims");
    }

    @Test
    void aResetThatWaitsWhileAnotherLinkComesUp() throws Exception {
        VeKeepArmedLinkTest.EcuStream before = stream;
        assertEquals(false, asked(live::resetTrims, this::link));
        assertEquals(0, before.requests.size(), "the link before is not used any more");
        assertEquals(0, stream.requests.size());
    }

    @Test
    void aResetOnItsOwnLinkIsSentOnce() throws Exception {
        assertEquals(true, asked(live::resetTrims, () -> {
        }));
        assertEquals(1, stream.requests.size());
    }

    /** A zero that waited for the link while this happened: how often it was sent, and the answer. */
    private void zeroSent(int sent, Object answer, Runnable change) throws Exception {
        VeKeepArmedLinkTest.EcuStream asked = stream;
        assertEquals(answer, asked(this::zero, change));
        assertEquals(sent, asked.count(Integration.TS_CHUNK_WRITE_COMMAND));
        assertTrue(asked == stream || stream.requests.isEmpty(), "nothing on another link");
    }

    @Test
    void aTrimZeroWithNothingChangedIsSentOnce() throws Exception {
        zeroSent(1, true, () -> {
        });
    }

    @Test
    void aTrimZeroThatWaitsWhileManualWriteModeIsSwitchedOn() throws Exception {
        zeroSent(0, "none", () -> context.tuneWriteSettings.setManual(true));
    }

    @Test
    void aTrimZeroThatWaitsWhileATuneReviewOpens() throws Exception {
        zeroSent(0, "none", () -> context.setTuneReviewInProgress(true));
    }

    @Test
    void aTrimZeroThatWaitsWhileARemoteOwnerTakesTheLink() throws Exception {
        zeroSent(0, "none", this::remoteLease);
    }

    @Test
    void aTrimZeroThatWaitsWhileTheEcuRestarts() throws Exception {
        // The stored trims are back, positive ones too.
        zeroSent(0, "none", this::ecuRestarts);
    }

    @Test
    void aTrimZeroThatWaitsWhileAnotherLinkComesUp() throws Exception {
        zeroSent(0, "none", this::link);
    }

    /** A zero that went out may have landed, whatever happened since: it is never taken for one not sent. */
    @Test
    void aZeroThatWasSentStaysSentWhenItsRunIsOver() throws Exception {
        assertEquals(true, answered(this::zero, this::ecuRestarts));
        assertEquals(true, answered(this::zero, this::link));
        stream.answer = Integration.TS_RESPONSE_CRC_FAILURE;
        assertEquals(false, answered(this::zero, this::link));
    }

    /** As {@link #zeroSent}, for the keep-armed write. */
    private void keepArmedSent(int sent, Object answer, Runnable change) throws Exception {
        VeKeepArmedLinkTest.EcuStream asked = stream;
        assertEquals(answer, asked(this::keepArmed, change));
        assertEquals(sent, asked.count(Integration.TS_CHUNK_WRITE_COMMAND));
        assertTrue(asked == stream || stream.requests.isEmpty(), "nothing on another link");
    }

    @Test
    void aKeepArmedWriteWithNothingChangedIsSentOnce() throws Exception {
        keepArmedSent(1, VeKeepArmed.Answer.TAKEN, () -> {
        });
    }

    @Test
    void aKeepArmedWriteThatWaitsWhileManualWriteModeIsSwitchedOn() throws Exception {
        keepArmedSent(0, "none", () -> context.tuneWriteSettings.setManual(true));
    }

    @Test
    void aKeepArmedWriteThatWaitsWhileATuneReviewOpens() throws Exception {
        keepArmedSent(0, "none", () -> context.setTuneReviewInProgress(true));
    }

    @Test
    void aKeepArmedWriteThatWaitsWhileARemoteOwnerTakesTheLink() throws Exception {
        // No try without an answer: nothing was sent.
        keepArmedSent(0, "none", this::remoteLease);
    }

    @Test
    void aKeepArmedWriteThatWaitsWhileTheEcuRestarts() throws Exception {
        // The bytes are of the VE from before the restart.
        keepArmedSent(0, "none", this::ecuRestarts);
    }

    @Test
    void aKeepArmedWriteThatWaitsWhileAnotherLinkComesUp() throws Exception {
        keepArmedSent(0, "none", this::link);
    }

    @Test
    void aKeepArmedAnswerHeardAfterTheEcuRestarted() throws Exception {
        assertEquals("none", answered(this::keepArmed, this::ecuRestarts), "the restart ended the ECU's suspend");
        assertEquals(1, stream.count(Integration.TS_CHUNK_WRITE_COMMAND));
    }

    @Test
    void aKeepArmedAnswerHeardOnAnotherLink() throws Exception {
        assertEquals("none", answered(this::keepArmed, this::link));
    }

    @Test
    void aTrimReadHeardOnAnotherLink() throws Exception {
        assertEquals("none", answered(this::readTrims, this::link), "not the trims of the ECU of now");
    }

    /** Each frame of a load that waits counts as a restart, and the read still says that the load waits. */
    @Test
    void aTrimReadWhileTheEcuStillLoadsItsTrimsArrives() throws Exception {
        assertNotEquals("none", answered(this::readTrims, () -> {
            Map<String, Double> loading = frame(101);
            loading.put(VeLtftTrims.LOAD_PENDING, 1.0);
            pane.showFrame(loading);
        }));
    }
}
