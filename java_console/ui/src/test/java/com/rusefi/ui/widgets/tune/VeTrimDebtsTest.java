package com.rusefi.ui.widgets.tune;

import com.rusefi.core.preferences.storage.Node;
import org.junit.jupiter.api.Test;

import java.beans.XMLDecoder;
import java.beans.XMLEncoder;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import static com.rusefi.ui.widgets.tune.VeTrimDebts.UNNAMED;
import static org.junit.jupiter.api.Assertions.*;

/** [tag:ve_trim_debt_ecu] Where the records of the ECUs are kept, next to the one record older consoles know. */
class VeTrimDebtsTest {
    private static final String SIGNATURE = "rusEFI test";
    private static final int[][] LAYOUT = {{18, 3}, {58, 3}};
    private static final byte[][] TRIM_FREE = {{1, 2, 3}, {4, 5, 6}};
    private static final byte[][] MOVED = {{2, 2, 3}, {4, 6, 6}};
    private static final byte[][] BURNED = {{2, 2, 3}, {4, 6, 7}};
    private static final double[][][] OLD = {VeTrimDebtTest.learned(0.04), VeTrimDebtTest.learned(-0.02)};
    private static final String A = "a";
    private static final String B = "b";

    /** The settings file of a console that knows one record only, with a move done, burned and saved. */
    private static final String OLDER_CONSOLES_FILE = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
        + "<java version=\"21.0.13.1\" class=\"java.beans.XMLDecoder\">\n"
        + " <object class=\"java.util.HashMap\">\n"
        + "  <void method=\"put\">\n"
        + "   <string>collect</string>\n"
        + "   <string>true</string>\n"
        + "  </void>\n"
        + "  <void method=\"put\">\n"
        + "   <string>ltft_debt</string>\n"
        + "   <object class=\"com.rusefi.core.preferences.storage.Node\" id=\"Node0\">\n"
        + "    <void property=\"config\">\n"
        + put("tables", "18:3,58:3")
        + put("bridge_ve", "AgIDBAYG")
        + put("signature", "rusEFI test")
        + put("saved", "true")
        + put("moved_ve", "AgIDBAYG")
        + put("trims_shape", "2x4x5")
        + put("version", "2")
        + put("moving", "false")
        + put("trim_free_ve", "AQIDBAUG")
        + put("flash_trims", "StojPYvdIz3L4CM9C+QjPUvnIz2L6iM9y+0jPQvxIz1M9CM9jPcjPcz6Iz0M/iM9TAEkPYwEJD3MByQ9DQskPU0O"
            + "JD2NESQ9zRQkPQ0YJD2L3aO8C+SjvIvqo7wL8aO8jPejvAz+o7yMBKS8DQukvI0RpLwNGKS8jh6kvA4lpLyOK6S8DjKkvI84pLwPP6S8"
            + "j0WkvBBMpLyQUqS8EFmkvA==")
        + put("burned", "96c4e4f0b7f92f8d4b480bf388851f70dbdd18fd03c772c913c62624b7d4df7f")
        + "    </void>\n"
        + "    <void property=\"prefix\">\n"
        + "     <string>ltft_debt</string>\n"
        + "    </void>\n"
        + "   </object>\n"
        + "  </void>\n"
        + " </object>\n"
        + "</java>\n";

    private static String put(String key, String value) {
        return "     <void method=\"put\">\n      <string>" + key + "</string>\n      <string>" + value
            + "</string>\n     </void>\n";
    }

    private static VeTrimDebt record(String ecu) {
        VeTrimDebt debt = new VeTrimDebt(TRIM_FREE, OLD, MOVED, null);
        debt.burned(BURNED);
        debt.saved = true;
        debt.stamp(ecu, SIGNATURE, LAYOUT);
        return debt;
    }

    /** The settings as they come back from the console's settings file. */
    @SuppressWarnings("unchecked")
    private static Node fromFile(String text) {
        try (XMLDecoder decoder = new XMLDecoder(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)))) {
            Node settings = new Node();
            settings.setConfig((Map<String, Object>) decoder.readObject());
            return settings;
        }
    }

    private static String toFile(Node settings) {
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        try (XMLEncoder encoder = new XMLEncoder(file)) {
            encoder.writeObject(new HashMap<>(settings.getConfig()));
        }
        return new String(file.toByteArray(), StandardCharsets.UTF_8);
    }

    @Test
    void everyEcuHasItsOwnRecord() {
        Node settings = new Node();
        VeTrimDebts debts = new VeTrimDebts(settings);
        for (String ecu : new String[]{UNNAMED, A, B}) {
            assertNull(debts.load(ecu));
            assertFalse(debts.damaged(ecu));
            assertFalse(debts.clear(ecu));
        }
        assertTrue(settings.getConfig().isEmpty(), "a look leaves nothing behind");

        VeTrimDebt ofA = record(A);
        assertTrue(debts.save(ofA));
        assertFalse(debts.save(ofA), "nothing new to write to disk");
        assertNull(debts.load(UNNAMED));
        assertNull(debts.load(B));
        ofA.moving = true;
        assertTrue(debts.save(ofA));
        assertTrue(debts.save(record(B)));
        assertTrue(debts.save(record(UNNAMED)));

        assertTrue(debts.load(A).moving);
        assertFalse(debts.load(B).moving);
        for (String ecu : new String[]{UNNAMED, A, B}) {
            assertEquals(ecu, debts.load(ecu).ecu, "saved again, it stays with its ECU");
            assertTrue(debts.load(ecu).fits(SIGNATURE, LAYOUT));
        }
        assertTrue(debts.clear(A));
        assertFalse(debts.clear(A));
        assertNull(debts.load(A));
        assertNotNull(debts.load(B));
        assertNotNull(debts.load(UNNAMED));
        assertTrue(debts.clear(UNNAMED));
        assertFalse(debts.clear(UNNAMED));
        assertNull(debts.load(UNNAMED));
        assertFalse(debts.damaged(UNNAMED));
        assertNotNull(debts.load(B));
    }

    @Test
    void aRecordThatCannotBeReadIsDamagedForItsEcuOnly() {
        Node settings = new Node();
        VeTrimDebts debts = new VeTrimDebts(settings);
        debts.save(record(A));
        debts.save(record(B));
        settings.getChild(VeTrimDebts.NODE).getChild(A).setProperty("moved_ve", "x,y");
        assertTrue(debts.damaged(A));
        assertNull(debts.load(A));
        assertFalse(debts.damaged(B));
        assertFalse(debts.damaged(UNNAMED));
        assertTrue(debts.save(record(A)), "a new record takes its place");
        assertFalse(debts.damaged(A));

        // Something else than a record where one belongs.
        settings.getChild(VeTrimDebts.NODE).setProperty(A, "text");
        assertTrue(debts.damaged(A));
        assertNull(debts.load(A));
        assertTrue(debts.save(record(A)));
        assertNotNull(debts.load(A));
        settings.getChild(VeTrimDebts.NODE).setProperty(A, "text");
        assertTrue(debts.clear(A));
        assertFalse(debts.damaged(A));

        settings.setProperty(VeTrimDebts.NODE, "text");
        assertNull(debts.load(B));
        assertFalse(debts.clear(B));
        assertTrue(debts.save(record(B)));
        assertNotNull(debts.load(B));
        settings.setProperty(VeTrimDebt.NODE, "text");
        assertTrue(debts.damaged(UNNAMED));
        assertTrue(debts.save(record(UNNAMED)));
        assertNotNull(debts.load(UNNAMED));
    }

    /** What the console kept before it told ECUs apart is the record of the ECU that tells no name. */
    @Test
    void anOlderConsolesRecordIsRead() {
        Node settings = fromFile(OLDER_CONSOLES_FILE);
        VeTrimDebts debts = new VeTrimDebts(settings);
        assertFalse(debts.damaged(UNNAMED));
        VeTrimDebt old = debts.load(UNNAMED);
        assertNotNull(old);
        assertTrue(old.fits(SIGNATURE, LAYOUT));
        assertArrayEquals(TRIM_FREE, old.trimFreeVe);
        assertArrayEquals(MOVED, old.movedVe);
        assertTrue(old.containsTrims(BURNED));
        assertTrue(old.saved);
        assertFalse(old.moving);
        assertTrue(old.copiedTo.isEmpty());
        assertEquals(VeTrimDebt.Check.CLEAR, old.check(BURNED, OLD));
        assertNull(debts.load(A));
        assertFalse(debts.save(old), "nothing about it changes");
    }

    /** An older console reads and writes the one record it knows and leaves the others where they are. */
    @Test
    void anOlderConsoleReadsTheFileOfThisOne() {
        Node settings = new Node();
        VeTrimDebts debts = new VeTrimDebts(settings);
        VeTrimDebt old = record(UNNAMED);
        debts.save(old);
        assertEquals(fromFile(OLDER_CONSOLES_FILE).getChild(VeTrimDebt.NODE).getConfig(),
            settings.getChild(VeTrimDebt.NODE).getConfig(), "the format is the one it writes itself");

        old.copiedTo.add(A);
        debts.save(old);
        debts.save(record(A));
        Map<String, Object> kept = new HashMap<>(settings.getChild(VeTrimDebt.NODE).getConfig());
        assertEquals(A, kept.remove("copied_to"));
        assertEquals(fromFile(OLDER_CONSOLES_FILE).getChild(VeTrimDebt.NODE).getConfig(), kept,
            "one more property, which it does not look at");

        // It reads the file, drops its own record and writes everything back.
        Node older = fromFile(toFile(settings));
        assertNotNull(VeTrimDebt.load(older.getChild(VeTrimDebt.NODE)));
        VeTrimDebt.clear(older.getChild(VeTrimDebt.NODE));
        VeTrimDebts again = new VeTrimDebts(fromFile(toFile(older)));
        assertNull(again.load(UNNAMED));
        assertFalse(again.damaged(UNNAMED));
        assertTrue(again.load(A).containsTrims(BURNED));
        assertEquals(A, again.load(A).ecu);
    }

    /** Who took a copy is remembered over a restart of the console and stays with the record Restore makes of it. */
    @Test
    void theRecordKeepsWhoTookACopy() {
        Node settings = new Node();
        VeTrimDebts debts = new VeTrimDebts(settings);
        VeTrimDebt old = record(UNNAMED);
        old.copiedTo.add(A);
        old.copiedTo.add(B);
        debts.save(old);
        VeTrimDebt loaded = new VeTrimDebts(fromFile(toFile(settings))).load(UNNAMED);
        assertEquals(old.copiedTo, loaded.copiedTo);
        VeTrimDebt restored = loaded.startingWith(BURNED, OLD, MOVED);
        assertEquals(old.copiedTo, restored.copiedTo);
        assertTrue(restored.fits(SIGNATURE, LAYOUT));
        assertEquals(UNNAMED, restored.ecu);
    }
}
