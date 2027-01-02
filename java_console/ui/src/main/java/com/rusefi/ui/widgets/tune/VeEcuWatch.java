package com.rusefi.ui.widgets.tune;

import com.opensr5.ini.IniFileModel;
import com.rusefi.core.SensorCentral;
import com.rusefi.core.SensorSubscription;
import org.jetbrains.annotations.Nullable;

import javax.swing.SwingUtilities;
import java.nio.charset.StandardCharsets;

/**
 * [tag:ve_trim_debt_ecu] Which ECU a connection leads to. The firmware adds up its chip's unique id once at power-up
 * and sends the sum with the live data: it stays the same over every link, with every tune and after a firmware update.
 * One poll of a connection is enough, so the channel is asked for only until then; the poll before may be of another
 * ECU, so no value that is there already counts.
 */
final class VeEcuWatch {
    static final String SERIAL = "mcuSerial";

    private static final class Told {
        final Object link;
        final String id;

        Told(Object link, String id) {
            this.link = link;
            this.id = id;
        }
    }

    private final Runnable whenTold;
    @Nullable
    private volatile Told told;
    /** The connection whose polls are listened to. */
    @Nullable
    private Object asked;
    @Nullable
    private SensorCentral.ResponseListenerToken token;

    /** @param whenTold runs on the EDT once a connection's ECU told who it is */
    VeEcuWatch(Runnable whenTold) {
        this.whenTold = whenTold;
    }

    /**
     * The ECU on this connection; {@link VeTrimDebts#UNNAMED} when it tells none, null until it told. On the EDT.
     * @param ini the INI this connection reads its live data by; null while it has none
     */
    @Nullable
    String id(Object link, @Nullable IniFileModel ini) {
        Told known = told;
        if (known != null && known.link == link) {
            return known.id;
        }
        if (ini == null) {
            return null;
        }
        if (VeMapChannels.declared(ini, SERIAL) == null) {
            return VeTrimDebts.UNNAMED;
        }
        if (asked != link) {
            stop();
            asked = link;
            SensorCentral sensors = SensorCentral.getInstance();
            token = sensors.addListener(
                () -> poll(link, sensors.getOutputChannelMap().getOrDefault(SERIAL, Double.NaN)),
                new SensorSubscription(SERIAL));
        }
        return null;
    }

    /** A live poll of this connection, on the connection thread. */
    void poll(Object link, double serial) {
        Told known = told;
        if (known != null && known.link == link) {
            return;
        }
        told = new Told(link, name(serial));
        SwingUtilities.invokeLater(() -> {
            if (asked == link) {
                stop();
            }
            whenTold.run();
        });
    }

    /** Only a hash is kept. 0 and no value are an ECU that tells none. */
    static String name(double serial) {
        if (Double.isNaN(serial) || serial == 0) {
            return VeTrimDebts.UNNAMED;
        }
        // The console reads 32 bits as a signed number; the ECU means an unsigned one.
        return VeCellMemory.hash("mcu", Long.toString((long) serial & 0xFFFFFFFFL).getBytes(StandardCharsets.US_ASCII));
    }

    void stop() {
        if (token != null) {
            token.remove();
            token = null;
        }
        asked = null;
    }
}
