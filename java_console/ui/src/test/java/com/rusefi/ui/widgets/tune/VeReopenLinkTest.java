package com.rusefi.ui.widgets.tune;

import com.rusefi.binaryprotocol.BinaryProtocol;
import com.rusefi.io.LinkManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** [tag:ve_ecu_restart] The connection on which the ECU restarted is closed only where the console opens it again. */
class VeReopenLinkTest {
    private final LinkManager link = mock(LinkManager.class);
    private final BinaryProtocol stale = mock(BinaryProtocol.class);

    @BeforeEach
    void connected() {
        when(link.getBinaryProtocol()).thenReturn(stale);
        when(link.isAutoReconnectPending()).thenReturn(true);
        when(link.getLastTriedPort()).thenReturn("SocketCAN");
    }

    /** What is left to do on the link's own thread. */
    private Runnable reopens() {
        assertTrue(VeAutotunePane.reopen(link));
        verify(stale).close();
        verify(link, never()).restart();
        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
        verify(link).execute(task.capture());
        return task.getValue();
    }

    private void leavesItAlone() {
        assertFalse(VeAutotunePane.reopen(link));
        verify(stale, never()).close();
        verify(link, never()).execute(any());
        verify(link, never()).restart();
    }

    @Test
    void theLinkIsClosedAndOpenedAgainAtOnce() {
        reopens().run();
        verify(link).restart();
    }

    @Test
    void aLinkOpenedMeanwhileStays() {
        Runnable task = reopens();
        when(link.getBinaryProtocol()).thenReturn(mock(BinaryProtocol.class));
        task.run();
        verify(link, never()).restart();
    }

    @Test
    void aDisconnectByTheUserMeanwhileStays() {
        Runnable task = reopens();
        when(link.isAutoReconnectPending()).thenReturn(false);
        task.run();
        verify(link, never()).restart();
    }

    @Test
    void aTcpLinkIsNotClosed() {
        when(link.getLastTriedPort()).thenReturn("29001");
        leavesItAlone();
    }

    @Test
    void aLinkTheConsoleDoesNotOpenAgainIsNotClosed() {
        when(link.isAutoReconnectPending()).thenReturn(false);
        leavesItAlone();
    }

    @Test
    void withoutALinkThereIsNothingToOpen() {
        when(link.getBinaryProtocol()).thenReturn(null);
        leavesItAlone();
    }
}
