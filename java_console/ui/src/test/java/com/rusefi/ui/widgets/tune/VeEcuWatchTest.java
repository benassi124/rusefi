package com.rusefi.ui.widgets.tune;

import com.opensr5.ini.IniFileModel;
import com.rusefi.core.SensorCentral;
import com.rusefi.ini.reader.IniParsingException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.swing.SwingUtilities;
import java.lang.reflect.InvocationTargetException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/** [tag:ve_trim_debt_ecu] The console knows an ECU by its chip, over every link and with every tune. */
class VeEcuWatchTest {
    private static final int CHANNELS_SIZE = 2500;
    private int told;
    private final VeEcuWatch watch = new VeEcuWatch(() -> told++);

    @AfterEach
    void stopListening() {
        watch.stop();
        SensorCentral.getInstance().reset();
    }

    /** The ECU answers a live poll. */
    private static void polls(IniFileModel ini, int serial) throws InterruptedException, InvocationTargetException {
        ByteBuffer answer = ByteBuffer.allocate(CHANNELS_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        // The first byte is the response code.
        answer.putInt(1 + VeAutotuneTestModel.SERIAL_OFFSET, serial);
        SensorCentral.getInstance().grabSensorValues(answer.array(), ini, null);
        SwingUtilities.invokeAndWait(() -> { });
    }

    private static boolean asked() {
        return SensorCentral.getInstance().getOutputChannelDemand().getChannels()
            .contains(VeEcuWatch.SERIAL.toLowerCase(Locale.US));
    }

    @Test
    void theFirstPollOfALinkTellsWhichEcuItLeadsTo() throws Exception, IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.serialIni();
        Object link = new Object();
        polls(ini, 11);
        assertNull(watch.id(link, null), "the link has not said which firmware runs there");
        assertFalse(asked());
        assertNull(watch.id(link, ini), "the value that is there already may be another ECU's");
        assertTrue(asked());
        assertNull(watch.id(link, ini));

        polls(ini, 22);
        assertEquals(VeEcuWatch.name(22), watch.id(link, ini));
        assertEquals(1, told);
        assertFalse(asked(), "one poll is enough");
        polls(ini, 33);
        assertEquals(VeEcuWatch.name(22), watch.id(link, ini));
        assertEquals(1, told);

        Object next = new Object();
        assertNull(watch.id(next, ini), "the next link has to tell for itself");
        assertTrue(asked());
        polls(ini, 33);
        assertEquals(VeEcuWatch.name(33), watch.id(next, ini));
        assertFalse(asked());
    }

    @Test
    void aLateAnswerOfALinkSaysNothingOfTheNextOne() throws Exception, IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.serialIni();
        Object link = new Object();
        Object next = new Object();
        assertNull(watch.id(link, ini));
        assertNull(watch.id(next, ini));
        watch.poll(link, 11);
        SwingUtilities.invokeAndWait(() -> { });
        assertNull(watch.id(next, ini));
        assertTrue(asked());
        polls(ini, 22);
        assertEquals(VeEcuWatch.name(22), watch.id(next, ini));
    }

    @Test
    void afterStopNobodyListens() throws Exception, IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.serialIni();
        Object link = new Object();
        assertNull(watch.id(link, ini));
        watch.stop();
        assertFalse(asked());
        polls(ini, 11);
        assertEquals(0, told);
        assertNull(watch.id(link, ini), "asked again");
        polls(ini, 11);
        assertEquals(VeEcuWatch.name(11), watch.id(link, ini));
    }

    @Test
    void firmwareThatDoesNotTellItsChipHasNoName() throws Exception, IniParsingException {
        assertEquals(VeTrimDebts.UNNAMED, watch.id(new Object(), VeAutotuneTestModel.ini()));
        assertFalse(asked());
        IniFileModel ini = VeAutotuneTestModel.serialIni();
        Object link = new Object();
        assertNull(watch.id(link, ini));
        polls(ini, 0);
        assertEquals(VeTrimDebts.UNNAMED, watch.id(link, ini));
        assertEquals(VeTrimDebts.UNNAMED, VeEcuWatch.name(Double.NaN));
    }

    /** The name is a key in the settings file: the chip's number is not in it. */
    @Test
    void theNameIsTheSameHoweverTheNumberIsRead() throws Exception, IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.serialIni();
        Object link = new Object();
        assertNull(watch.id(link, ini));
        polls(ini, 0xFFFFFFFB);
        assertEquals(VeEcuWatch.name(4294967291.0), watch.id(link, ini));
        assertEquals(VeEcuWatch.name(4294967291.0), VeEcuWatch.name(-5));
        assertNotEquals(VeEcuWatch.name(1), VeEcuWatch.name(2));
        assertNotEquals(VeEcuWatch.name(2147483647.0), VeEcuWatch.name(-2147483648.0));
        assertTrue(VeEcuWatch.name(123456789).matches("[0-9a-f]+"), VeEcuWatch.name(123456789));
        assertFalse(VeEcuWatch.name(123456789).contains("123456789"));
    }
}
