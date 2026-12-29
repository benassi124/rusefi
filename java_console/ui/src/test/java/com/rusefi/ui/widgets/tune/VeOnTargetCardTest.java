package com.rusefi.ui.widgets.tune;

import com.opensr5.ConfigurationImage;
import com.opensr5.ini.IniFileModel;
import com.rusefi.core.preferences.storage.Node;
import com.rusefi.ini.reader.IniParsingException;
import org.junit.jupiter.api.Test;

import javax.swing.SwingUtilities;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.STOICH_AFR;
import static org.junit.jupiter.api.Assertions.*;

/**
 * [tag:ve_card_on_target] A learning cylinder's card is green with a tick only while its reading is on target, by the
 * band the tab uses for Done; else it is plain and says how far off it is. The numbers in the sentence are the ones the
 * card prints, and neither the colour nor the sentence flickers at the band's edge.
 */
class VeOnTargetCardTest {
    private static final boolean METRIC = true;
    private static final int REAR = 0;
    private static final int FRONT = 1;
    /** Below the rows where lean is warned of, and in them. */
    private static final double LOW_KPA = 50;
    private static final double HIGH_KPA = 90;
    private static final String PREVIEW = "learning (preview, nothing is written)";

    /** The pane on its own clock, with an AFR display and the leave-alone band at 5 %. */
    private static final class Card {
        final VeAutotuneLivePaneTest.Rig rig;
        final VeAutotunePane pane;
        /** Frames a second. */
        final int rate;
        double time;
        private ConfigurationImage ram;
        private final VeAutotune[] running = new VeAutotune[2];

        Card(IniFileModel ini, int rate) {
            this(ini, rate, VeReadoutSmoother.Mode.NORMAL);
        }

        Card(IniFileModel ini, int rate, VeReadoutSmoother.Mode smoothing) {
            Node settings = new Node();
            VeLimits.DEFAULTS.withDoneWithin(5).save(settings);
            settings.setProperty(VeSettingsSection.READOUT_KEY, smoothing.stored());
            ConfigurationImage image = VeAutotuneTestModel.image(METRIC, false);
            rig = new VeAutotuneLivePaneTest.Rig(ini, image, null, settings);
            pane = rig.pane;
            pane.statusClock = () -> rig.time;
            this.rate = rate;
            assertEquals(5, pane.limits.doneWithinPercent, 1e-9);
        }

        /** The same with a tune that shows lambda; the target and the readings are lambda then too. */
        static Map<String, Double> lambda(double kpa, double target, double rear, double front) {
            Map<String, Double> frame = VeAutotuneTestModel.frame(METRIC, 2500, kpa, rear, front);
            frame.put("targetLambda", target);
            return frame;
        }

        static Map<String, Double> frame(double kpa, double target, double rear, double front) {
            Map<String, Double> frame = VeAutotuneTestModel.frame(METRIC, 2500, kpa, rear / STOICH_AFR,
                front / STOICH_AFR);
            frame.put("targetLambda", target / STOICH_AFR);
            frame.put("veAnalyzeAfrLambda1", rear);
            frame.put("veAnalyzeAfrLambda2", front);
            return frame;
        }

        void show(Map<String, Double> frame) {
            time += 1.0 / rate;
            rig.time = time;
            follow(frame);
            pane.showFrames(Collections.singletonList(new VeAutotuneFrame(time, frame, false, false)));
            rig.ecu.pump(time);
            pane.tickLive(time);
            pane.tickApply(time);
        }

        /** The ECU runs the VE that live tuning wrote, and reports it. */
        private void follow(Map<String, Double> frame) {
            if (ram != rig.ecu.ram) {
                ram = rig.ecu.ram;
                for (int t = 0; t < running.length; t++) {
                    running[t] = new VeAutotune(rig.ini, ram, rig.ini.getVeAnalyzeMaps().get(t));
                }
            }
            for (int t = 0; t < running.length; t++) {
                VeAutotune.Grid ve = running[t].ve;
                frame.put(t == REAR ? "currentVe" : "ve2value", TableRebin.lookup(ve.x, ve.y, ve.values,
                    frame.get("RPMValue"), frame.get("MAPValue")));
            }
        }

        void run(Map<String, Double> frame, double seconds) {
            for (int i = 0; i < Math.round(seconds * rate); i++) {
                show(frame);
            }
        }

        void run(double kpa, double target, double rear, double front, double seconds) {
            run(frame(kpa, target, rear, front), seconds);
        }

        /** Collecting without writing. */
        Card preview() {
            run(LOW_KPA, 14.0, 14.0, 14.0, 1);
            pane.preview.doClick();
            assertTrue(pane.collect.isSelected());
            return this;
        }

        Card live() {
            run(LOW_KPA, 14.0, 14.0, 14.0, 1);
            pane.start.doClick();
            assertTrue(pane.liveActive(), rig.notes.toString());
            return this;
        }

        VeStatusStrip.Row row(int t) {
            return pane.statusStrip.rows.get(t);
        }

        String text(int t) {
            return pane.statusStrip.textForUnitTest(t);
        }

        VeStatus.Level level(int t) {
            return pane.statusStrip.levelForUnitTest(t);
        }

        void green(int t, String said) {
            assertEquals(said, text(t));
            assertEquals(VeStatus.Level.WORKING, level(t), said);
            looks(t);
        }

        void plain(int t, String said) {
            assertEquals(said, text(t));
            assertEquals(VeStatus.Level.OFF_TARGET, level(t), said);
            looks(t);
        }

        /** The icon, its tooltip, the colours and the spoken name all say the same level. */
        private void looks(int t) {
            VeStatusStrip.Row row = row(t);
            VeStatus.Level level = level(t);
            assertEquals(level.spoken, row.icon.getToolTipText());
            assertEquals(level, ((VeStatusStrip.LevelIcon) row.icon.getIcon()).levelForUnitTest());
            assertEquals(VeStatusStrip.foreground(level), row.measured.getForeground());
            String name = row.getAccessibleContext().getAccessibleName();
            assertTrue(name.contains(": " + level.spoken + ": " + text(t) + ", " + row.reading.unit + " "), name);
        }
    }

    private static void test(CardTest test) throws Exception, IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.ini();
        SwingUtilities.invokeAndWait(() -> test.run(ini));
    }

    private interface CardTest {
        void run(IniFileModel ini);
    }

    @Test
    void theCardIsGreenOnTargetAndPlainOffIt() throws Exception, IniParsingException {
        test(ini -> {
            Card card = new Card(ini, 10).live();
            card.run(LOW_KPA, 14.0, 14.0, 13.0, 4);
            card.green(REAR, "on target, learning");
            card.plain(FRONT, "7 % rich, learning");
            card.run(LOW_KPA, 14.0, 14.9, 13.6, 4);
            card.plain(REAR, "6 % lean, learning");
            card.green(FRONT, "on target, learning");
            assertFalse(VeStatus.Level.OFF_TARGET.spoken.equals(VeStatus.Level.WORKING.spoken));
        });
    }

    /** The rows where lean is warned of count lean as off from 0.5 % on; rich there, and lean below, keep the band. */
    @Test
    void leanAtHighLoadIsOffTargetMuchSooner() throws Exception, IniParsingException {
        test(ini -> {
            Card card = new Card(ini, 10).preview();
            card.run(HIGH_KPA, 12.8, 12.9, 12.7, 4);
            card.plain(REAR, "0.8 % lean, " + PREVIEW);
            card.green(FRONT, "on target, " + PREVIEW);
            card.run(LOW_KPA, 12.8, 12.9, 12.7, 4);
            card.green(REAR, "on target, " + PREVIEW);
            card.run(HIGH_KPA, 12.8, 12.8, 13.1, 4);
            card.green(REAR, "on target, " + PREVIEW);
            card.plain(FRONT, "2 % lean, " + PREVIEW);
        });
    }

    /**
     * A tenth of AFR or a hundredth of lambda is more than the 0.5 % at high load: a lean reading that prints as its
     * target is off target all the same. The card then has no share to give.
     */
    @Test
    void whatTheRoundedNumbersHideIsNotGreen() throws Exception, IniParsingException {
        test(ini -> {
            // Target, reading, and what the two print as; lambda below 3.
            double[][] lean = {{0.8551, 0.8649, 0.86, 0.86}, {0.8571, 0.8648, 0.86, 0.86}, {12.751, 12.849, 12.8, 12.8},
                {12.76, 12.84, 12.8, 12.8}};
            for (double[] c : lean) {
                boolean afr = c[0] > 3;
                Card card = new Card(ini, 10).preview();
                Map<String, Double> on = afr ? Card.frame(HIGH_KPA, c[0], c[0], c[0])
                    : Card.lambda(HIGH_KPA, c[0], c[0], c[0]);
                card.run(on, 5);
                card.green(REAR, "on target, " + PREVIEW);
                Map<String, Double> off = afr ? Card.frame(HIGH_KPA, c[0], c[1], c[0])
                    : Card.lambda(HIGH_KPA, c[0], c[1], c[0]);
                card.run(off, 3);
                assertEquals(String.format(Locale.ROOT, afr ? "AFR %.1f   target %.1f" : "λ %.2f   target %.2f", c[3],
                    c[2]), card.row(REAR).reading.text());
                card.plain(REAR, PREVIEW);
                card.green(FRONT, "on target, " + PREVIEW);
                card.run(on, 5);
                card.green(REAR, "on target, " + PREVIEW);
            }
        });
    }

    /**
     * The learning divides the target by this frame's temperature corrections. The number on the card shows them from
     * 0.5 % on only and then follows in steps, which is as much as the 0.5 % that count as lean at high load, so the
     * colour goes by the target the learning aims at.
     */
    @Test
    void theColourGoesByTheTargetTheLearningAimsAt() throws Exception, IniParsingException {
        test(ini -> {
            // Intake air correction at first and then, target, reading; what the two print as and how lean it is, %.
            double[][] cases = {{1, 1, 12.8, 12.84, 12.8, 12.8, 0.31}, {1.0049, 1.0049, 12.8, 12.84, 12.8, 12.8, 0.80},
                {1.004, 1.004, 12.8, 12.84, 12.8, 12.8, 0.71}, {1.04, 1.0424, 12.8, 12.345, 12.3, 12.3, 0.53},
                {0.9951, 0.9951, 12.751, 12.84, 12.8, 12.8, 0.20}};
            for (double[] c : cases) {
                String at = Arrays.toString(c);
                assertEquals(c[6], (c[3] / (c[2] / c[1]) - 1) * 100, 0.01, at);
                Card card = new Card(ini, 10).preview();
                card.run(warmAir(c[0], c[2], c[2] / c[0]), 5);
                card.green(REAR, "on target, " + PREVIEW);
                card.run(warmAir(c[1], c[2], c[3]), 4);
                assertEquals(String.format(Locale.ROOT, "AFR %.1f   target %.1f", c[4], c[5]),
                    card.row(REAR).reading.text(), at);
                if (c[6] > 0.5) {
                    card.plain(REAR, PREVIEW);
                } else {
                    card.green(REAR, "on target, " + PREVIEW);
                }
                card.green(FRONT, "on target, " + PREVIEW);
                card.run(warmAir(c[1], c[2], c[2] / c[1]), 5);
                card.green(REAR, "on target, " + PREVIEW);
            }
        });
    }

    /** At high load with this intake air correction; the front cylinder reads the target the learning aims at. */
    private static Map<String, Double> warmAir(double correction, double target, double rear) {
        Map<String, Double> frame = Card.frame(HIGH_KPA, target, rear, target / correction);
        frame.put("running_intakeTemperatureCoefficient", correction);
        frame.put("totalFuelCorrection", correction);
        return frame;
    }

    /** Off target most of the time, however short it dips inside: a green card turns plain and stays so. */
    @Test
    void aReadingThatIsOffMostOfTheTimeIsNotGreen() throws Exception, IniParsingException {
        test(ini -> {
            // kPa, target, the reading off target and for how long, the one on target and for how long.
            double[][] swings = {{HIGH_KPA, 12.8, 12.9, 1.5, 12.8, 0.5}, {HIGH_KPA, 12.8, 13.4, 0.9, 12.8, 0.5},
                {LOW_KPA, 14.0, 14.8, 1.5, 14.6, 0.5}, {LOW_KPA, 14.0, 15.6, 0.9, 14.0, 0.5},
                {LOW_KPA, 14.0, 12.4, 0.9, 14.0, 0.5}};
            for (int rate : new int[]{10, 25}) {
                for (double[] c : swings) {
                    String at = Arrays.toString(c) + ", " + rate + "/s";
                    Card card = new Card(ini, rate).preview();
                    card.run(c[0], c[1], c[1], c[1], 5);
                    card.green(REAR, "on target, " + PREVIEW);
                    double from = card.time;
                    double plain = Double.NaN;
                    while (card.time - from < 60) {
                        boolean off = (card.time - from) % (c[3] + c[5]) < c[3];
                        card.run(c[0], c[1], off ? c[2] : c[4], c[1], 1.0 / rate);
                        if (card.level(REAR) == VeStatus.Level.OFF_TARGET && Double.isNaN(plain)) {
                            plain = card.time - from;
                        }
                        assertTrue(Double.isNaN(plain) || card.level(REAR) == VeStatus.Level.OFF_TARGET,
                            at + ": green again");
                    }
                    assertTrue(plain <= 6, at + ": plain after " + plain + " s");
                }
            }
        });
    }

    /**
     * The load wanders over the edge between an ordinary row and one where lean is warned of (70 and 90 kPa): 4 %
     * lean is on target in the one and off in the other, and the card goes by where the engine is most of the time.
     */
    @Test
    void theLoadAtTheEdgeOfHighLoadKeepsNoGreen() throws Exception, IniParsingException {
        test(ini -> {
            for (int rate : new int[]{10, 25}) {
                Card card = new Card(ini, rate).preview();
                double[] rows = VeAutotuneTestModel.LOAD_BINS_KPA;
                double edge = (rows[rows.length - 2] + rows[rows.length - 1]) / 2;
                card.run(edge, 12.8, 12.8, 12.8, 5);
                card.green(REAR, "on target, " + PREVIEW);
                Random random = new Random(11);
                double from = card.time;
                while (card.time - from < 10 && card.level(REAR) != VeStatus.Level.OFF_TARGET) {
                    card.run(edge + 1 + 1.5 * random.nextGaussian(), 12.8, 13.3, 12.8, 1.0 / rate);
                }
                assertTrue(card.time - from < 8, rate + "/s: green after " + (card.time - from) + " s");
            }
        });
    }

    private static double off(VeStatusStrip.Reading reading) {
        return 100 * (Double.parseDouble(reading.now) / Double.parseDouble(reading.target) - 1);
    }

    /**
     * The share follows from the two numbers on the same card: exactly in the frame the card turns plain and once they
     * stood for a second; in between it changes at most once a second, whatever the reading and the target do.
     */
    @Test
    void theSentenceAgreesWithTheNumbersOnTheCard() throws Exception, IniParsingException {
        test(ini -> {
            for (VeReadoutSmoother.Mode smoothing : new VeReadoutSmoother.Mode[]{VeReadoutSmoother.Mode.NORMAL,
                VeReadoutSmoother.Mode.STRONG}) {
                agrees(new Card(ini, 25, smoothing).live());
            }
        });
    }

    private static void agrees(Card card) {
        Random random = new Random(3);
        int plain = 0;
        int stood = 0;
        int same = 25;
        VeStatus.Level before = null;
        String last = "";
        String numbers = "";
        for (int i = 0; i < 25 * 120; i++) {
            double target = 14.0 - 0.5 * Math.sin(i / 200.0);
            card.show(Card.frame(LOW_KPA, target, 14.0 + 1.4 * Math.sin(i / 300.0) + 0.1 * random.nextGaussian(),
                12.9));
            VeStatusStrip.Reading reading = card.row(REAR).reading;
            stood = reading.text().equals(numbers) ? stood + 1 : 0;
            numbers = reading.text();
            if (card.level(REAR) == VeStatus.Level.OFF_TARGET) {
                double off = off(reading);
                String text = card.text(REAR);
                if ((stood >= 25 || before != VeStatus.Level.OFF_TARGET) && Math.abs(off) >= 1) {
                    assertEquals(String.format(Locale.ROOT, "%.0f %% %s, learning", Math.abs(off), off < 0 ? "rich"
                        : "lean"), text, numbers);
                    plain++;
                }
                if (before == VeStatus.Level.OFF_TARGET && !text.equals(last)) {
                    assertTrue(same >= 24, "a sentence stays a second: " + last + ", " + text);
                    same = 0;
                } else {
                    same = before == VeStatus.Level.OFF_TARGET ? same + 1 : 0;
                }
                last = text;
            }
            before = card.level(REAR);
        }
        assertTrue(plain > 50, "off target for a while: " + plain);
    }

    /** Colour, icon, sentence and spoken word change in one frame, and green never stands beside another sentence. */
    @Test
    void everythingChangesTogether() throws Exception, IniParsingException {
        test(ini -> {
            Card card = new Card(ini, 25).live();
            Set<VeStatus.Level> seen = new HashSet<>();
            for (int i = 0; i < 25 * 60; i++) {
                card.show(Card.frame(LOW_KPA, 14.0, 14.0 + 1.5 * Math.sin(i / 60.0), 14.0));
                boolean green = card.level(REAR) == VeStatus.Level.WORKING;
                assertEquals(green, card.text(REAR).equals("on target, learning"), card.text(REAR));
                card.looks(REAR);
                seen.add(card.level(REAR));
            }
            assertEquals(new HashSet<>(Arrays.asList(VeStatus.Level.WORKING, VeStatus.Level.OFF_TARGET)), seen);
        });
    }

    /** Before the reading has been on target for {@link VeStatus.OnTarget#PROVEN_SECONDS} nothing says that it is. */
    @Test
    void greenWaitsUntilTheReadingHasProvenIt() throws Exception, IniParsingException {
        test(ini -> {
            Card card = new Card(ini, 10).live();
            card.run(LOW_KPA, 14.0, 13.0, 12.0, 4);
            card.run(LOW_KPA, 14.0, 13.6, 14.0, 1.9);
            card.plain(REAR, "3 % rich, learning");
            card.plain(FRONT, "learning");
            // The calmed number needs a moment to get there.
            card.run(LOW_KPA, 14.0, 13.6, 14.0, 1);
            card.green(REAR, "on target, learning");
            card.green(FRONT, "on target, learning");
        });
    }

    /** Every reason to set readings aside keeps its own card; coming back, a reading off target never starts green. */
    @Test
    void nothingButLearningIsEverGreen() throws Exception, IniParsingException {
        test(ini -> {
            String[][] reasons = {{"fuelCutReason", "waiting: fuel cut"}, {"sparkCutReason", "waiting: ignition cut"},
                {"tpsAccelFuel", "waiting: acceleration enrichment"}};
            for (String[] reason : reasons) {
                Card card = new Card(ini, 10).live();
                card.run(LOW_KPA, 14.0, 14.0, 14.0, 4);
                card.green(REAR, "on target, learning");
                Map<String, Double> aside = Card.frame(LOW_KPA, 14.0, 14.0, 14.0);
                aside.put(reason[0], 4.0);
                for (int i = 0; i < 40; i++) {
                    card.show(aside);
                    assertEquals(reason[1], card.text(REAR), "on target or not");
                    assertEquals(VeStatus.Level.WAITING, card.level(REAR));
                }
                Map<String, Double> rich = Card.frame(LOW_KPA, 14.0, 12.6, 14.0);
                rich.put(reason[0], 4.0);
                card.run(rich, 0.8);
                for (int i = 0; i < 60; i++) {
                    card.run(LOW_KPA, 14.0, 12.6, 14.0, 0.1);
                    assertNotEquals(VeStatus.Level.WORKING, card.level(REAR), card.text(REAR));
                }
                card.plain(REAR, "10 % rich, learning");
                card.green(FRONT, "on target, learning");
            }
            for (double rpm : new double[]{0, 400}) {
                Card card = new Card(ini, 10).live();
                card.run(LOW_KPA, 14.0, 14.0, 14.0, 4);
                Map<String, Double> slow = Card.frame(LOW_KPA, 14.0, 14.0, 14.0);
                slow.put("RPMValue", rpm);
                for (int i = 0; i < 40; i++) {
                    card.show(slow);
                    assertEquals(VeStatus.Level.WAITING, card.level(REAR), card.text(REAR));
                    assertFalse(card.text(REAR).contains("on target"), card.text(REAR));
                }
            }
        });
    }

    /** A reading at the edge of what one reading measures, a lost reading and a lost link keep today's words. */
    @Test
    void farOffAndLostReadingsNeverSayOnTarget() throws Exception, IniParsingException {
        test(ini -> {
            Card card = new Card(ini, 10).live();
            card.run(LOW_KPA, 14.0, 14.0, 8.5, 5);
            assertEquals("learning: " + VeAutotunePane.FAR_OFF_LIVE, card.text(FRONT));
            assertEquals(VeStatus.Level.ACTION, card.level(FRONT));
            card.run(LOW_KPA, 14.0, 13.0, 14.0, 5);
            card.plain(REAR, "7 % rich, learning");
            card.green(FRONT, "on target, learning");
            for (int i = 0; i < 20; i++) {
                card.time += 0.1;
                card.rig.time = card.time;
                card.pane.showFrames(Collections.emptyList());
                assertNotEquals(VeStatus.Level.WORKING, card.level(REAR), "no green on the way to waiting");
                assertFalse(card.text(REAR).contains("rich") || card.text(FRONT).contains("on target"),
                    "nothing is said of a reading that is not there");
            }
            assertEquals("waiting for live data", card.text(REAR));
            card.run(LOW_KPA, 14.0, 14.0, 14.0, 1.5);
            assertNotEquals(VeStatus.Level.WORKING, card.level(REAR), "proven anew: " + card.text(REAR));
        });
    }

    /** The red card comes on the very frame the guard reports, from a green card and from a plain one. */
    @Test
    void theRedLeanCardComesAsEarlyAsTheGuardReportsIt() throws Exception, IniParsingException {
        test(ini -> {
            for (double before : new double[]{12.8, 12.0}) {
                for (int rate : new int[]{10, 25}) {
                    Card card = new Card(ini, rate).live();
                    card.run(HIGH_KPA, 12.8, before, 12.8, 5);
                    if (before == 12.8) {
                        card.green(REAR, "on target, learning");
                    } else {
                        card.plain(REAR, "6 % rich, learning");
                    }
                    double from = card.time;
                    double red = Double.NaN;
                    for (int i = 0; i < 3 * rate; i++) {
                        card.run(HIGH_KPA, 12.8, 15.5, 12.8, 1.0 / rate);
                        VeStatus.Line raw = card.pane.cylinderLine(REAR);
                        if (raw.level == VeStatus.Level.DANGER) {
                            red = Double.isNaN(red) ? card.time : red;
                            assertEquals(raw.text, card.text(REAR));
                            assertEquals(VeStatus.Level.DANGER, card.level(REAR));
                        } else {
                            assertNotEquals(VeStatus.Level.DANGER, card.level(REAR));
                        }
                    }
                    assertTrue(red - from >= VeLiveGuard.LEAN_SECONDS && red - from <= VeLiveGuard.LEAN_SECONDS
                        + 2.0 / rate, "red after " + (red - from) + " s");
                }
            }
        });
    }

    /** What the Details window says is what the card says. */
    @Test
    void theDetailsWindowSaysTheSame() throws Exception, IniParsingException {
        test(ini -> {
            Card card = new Card(ini, 10).live();
            card.run(LOW_KPA, 14.0, 14.0, 13.0, 4);
            String details = card.pane.detailsText();
            assertTrue(details.contains("Rear: Working, on target, learning\n"), details);
            assertTrue(details.contains("Front: Not on target yet, 7 % rich, learning\n"), details);
        });
    }

    /** With the smoothing Off the big number shows every reading; the colour and the share stay calm all the same. */
    @Test
    void theCardStaysCalmWithTheSmoothingOff() throws Exception, IniParsingException {
        test(ini -> {
            Card card = new Card(ini, 25, VeReadoutSmoother.Mode.OFF).live();
            Random random = new Random(5);
            Set<String> numbers = new HashSet<>();
            int changes = 0;
            String last = "";
            for (int i = 0; i < 25 * 30; i++) {
                card.show(Card.frame(LOW_KPA, 14.0, 13.0 + 0.2 * random.nextGaussian(), 14.0));
                if (i > 25 * 4) {
                    assertEquals(VeStatus.Level.OFF_TARGET, card.level(REAR), "7 % rich, however it swings");
                    numbers.add(card.row(REAR).reading.now);
                    changes += card.text(REAR).equals(last) ? 0 : 1;
                    last = card.text(REAR);
                }
            }
            assertTrue(numbers.size() > 5, "every reading shows: " + numbers);
            assertTrue(changes <= 13, "calm: " + changes + " sentences in 26 s");
        });
    }

    /**
     * Ten minutes at the edge of the band, through the smoothing the card's number goes through: how often the colour
     * and the sentence change. Below high load the edge is 5 %, at high load 0.5 % lean. In AFR and in lambda, whose
     * last digit is worth more, and with targets that the display rounds.
     */
    @Test
    void neitherColourNorSentenceFlickersAtTheEdge() {
        // Target, band, the middle of the swing on the band's edge.
        double[][] places = {{14.0, 0.05, 14.7}, {14.0, 0.05, 13.3}, {12.8, 0.005, 12.86}, {12.751, 0.005, 12.815},
            {1.0, 0.05, 1.05}, {0.9549, 0.05, 1.0026}, {0.86, 0.005, 0.8643}, {0.8551, 0.005, 0.8594}};
        // Swing in AFR, its period in seconds, noise (one standard deviation) in AFR; in lambda the same share.
        double[][] swings = {{0, 1, 0.05}, {0, 1, 0.1}, {0, 1, 0.2}, {0.15, 0.5, 0.05}, {0.2, 1, 0.05}, {0.2, 2, 0.05},
            {0.3, 2, 0.05}, {0.4, 3, 0.1}};
        StringBuilder all = new StringBuilder();
        double colours = 0;
        double overLimit = 0;
        for (double[] place : places) {
            for (int rate : new int[]{10, 25}) {
                for (double[] swing : swings) {
                    double[] perMinute = changes(place, swing, rate);
                    all.append(String.format(Locale.ROOT, "target %.4g edge %.1f %% %d/s swing %.2f/%.1f s noise %.2f: "
                        + "%.1f colours, %.1f sentences a minute%n", place[0], place[1] * 100, rate, swing[0], swing[1],
                        swing[2], perMinute[0], perMinute[1]));
                    colours = Math.max(colours, perMinute[0]);
                    // A steady reading with noise is calm, in lambda a little less: its last digit is worth more. A
                    // swing of a point and more, a second or two each way, is followed.
                    double limit = swing[0] > 0 ? 60 : place[0] > 3 ? 40 : 45;
                    overLimit = Math.max(overLimit, perMinute[1] - limit);
                }
            }
        }
        assertTrue(colours <= 2, "colour changes a minute: " + colours + "\n" + all);
        assertTrue(overLimit <= 0, "sentences a minute over their limit: " + overLimit + "\n" + all);
    }

    /** Changes a minute of {colour, sentence} over ten minutes. */
    private static double[] changes(double[] place, double[] swing, int rate) {
        VeReadoutSmoother smoother = new VeReadoutSmoother(VeReadoutSmoother.Mode.NORMAL);
        VeStatus.OnTarget card = new VeStatus.OnTarget();
        VeStatus.Line learning = VeAutotunePane.learningLine(true, 0);
        Random random = new Random(7);
        VeStatus.Line last = null;
        int colours = 0;
        int sentences = 0;
        int minutes = 10;
        for (int i = 0; i < minutes * 60 * rate; i++) {
            double time = i / (double) rate;
            boolean afr = place[0] > 3;
            double read = place[2] + (swing[0] * Math.sin(2 * Math.PI * time / swing[1]) + swing[2]
                * random.nextGaussian()) / (afr ? 1 : STOICH_AFR);
            smoother.add(time, read);
            String format = afr ? "%.1f" : "%.2f";
            VeStatusStrip.Reading reading = new VeStatusStrip.Reading(afr ? "AFR" : "λ",
                String.format(Locale.ROOT, format, smoother.shown(read)), String.format(Locale.ROOT, format, place[0]));
            double beyond = VeStatus.OnTarget.beyond(smoother.calmed(read) / place[0] - 1, reading.off(),
                off -> off > 0 ? place[1] : 0.05);
            VeStatus.Line line = card.update(learning, reading.off(), beyond, time);
            if (last != null && time > 5) {
                colours += line.level == last.level ? 0 : 1;
                sentences += line.text.equals(last.text) ? 0 : 1;
            }
            last = line;
        }
        return new double[]{colours / (double) minutes, sentences / (double) minutes};
    }
}
