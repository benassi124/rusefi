package com.rusefi.ui.widgets.tune;

import com.rusefi.ini.reader.IniParsingException;
import com.rusefi.ui.widgets.tune.VeTableCells.View;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static com.rusefi.ui.widgets.tune.VeTrimRide.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * [tag:ve_after_stop] While live tuning runs, the wideband reads the VE with the ECU's learned trim on top, and Done
 * judges the VE alone: the card may say "8 % rich, learning" over a done cell. The cell's box and hover text name the
 * trim then as they do after Stop.
 */
class VeTrimNamedLivePaneTest {
    private static final String DONE = "Average on target · band ± 2 %";
    private static final String TRIM = " · ECU trim ";
    private static final String JUDGED = "Done: reads within ± 2 % AFR error of its target";

    /** Both cylinders at a cell that needs 8 % more fuel, until it is done. */
    private static void done(VeTrimRide ride) {
        done(ride, VeCockpit.DONE, VeCockpit.DONE);
    }

    /** {@link #done(VeTrimRide)}, and what the box of each cylinder's cell says of it. */
    private static void done(VeTrimRide ride, String rear, String front) {
        ride.start();
        ride.hold(1, 1, 20);
        ride.upToDate();
        assertEquals(VeCellNeed.Look.DONE, ride.look(REAR, 1, 1));
        assertEquals(VeCellNeed.Look.DONE, ride.look(FRONT, 1, 1));
        assertEquals(rear, status(ride, REAR));
        assertEquals(front, status(ride, FRONT));
    }

    private static String status(VeTrimRide ride, int table) {
        return VeCockpit.cellStatus(ride.rig.pane.tableView.cells().source(), table, 1, 1).text;
    }

    private static String line(VeTrimRide ride, int table) {
        return VeCockpit.detail(ride.rig.pane.tableView.cells().source(), table, 1, 1, View.VE);
    }

    /** The cell's line and hover text name this trim, or none for "". */
    private static void assertNamed(VeTrimRide ride, int table, String trim, String at) {
        assertEquals(DONE + (trim.isEmpty() ? "" : TRIM + trim + " %"), line(ride, table), at);
        String hover = ride.hover(table, 1, 1);
        assertTrue(hover.startsWith(JUDGED + (trim.isEmpty() ? "" : " without the ECU's trim")
            + ", so it is left alone; "), at + hover);
        assertEquals(!trim.isEmpty(), hover.contains("; ECU trim " + trim + ".0 % stays; "), at + hover);
        assertEquals(!trim.isEmpty(), hover.contains("ECU trim"), at + hover);
    }

    /**
     * The card reads the wideband; the done cell under it says what is on top of its VE, live and after Stop alike. Where
     * a minus trim stays that keeps the cylinder lean, the box says so in place of "Done"
     * ([tag:ve_trim_clear_loop_off]).
     */
    @Test
    void aDoneCellNamesTheTrimTheWidebandReadsOnTop() throws Exception, IniParsingException {
        double[] trims = {8, -8, 0};
        String[] named = {"+8", "-8", ""};
        String[] cards = {"7 % rich, learning", "9 % lean, learning", "on target, learning"};
        for (With[] with : new With[][]{{}, {With.LEARNING}}) {
            for (int i = 0; i < trims.length; i++) {
                int n = i;
                String at = trims[n] + " %, " + Arrays.toString(with) + ": ";
                String box = trims[n] >= 0 ? VeCockpit.DONE
                    : with.length == 0 ? "Trim -8 % holds it - Move trims" : "Trim -8 % holds it - move on";
                VeTrimRide.on(trims[n], 2, ride -> {
                    done(ride, box, box);
                    assertEquals(cards[n], ride.rig.pane.statusStrip.textForUnitTest(REAR), at);
                    int reads = ride.rig.ecu.reads;
                    ride.hold(1, 1, 12);
                    ride.upToDate();
                    if (with.length == 0) {
                        assertEquals(reads, ride.rig.ecu.reads, at + "nothing is read for the name");
                    }
                    for (int table = 0; table < 2; table++) {
                        assertNamed(ride, table, named[n], at + "live ");
                    }
                    ride.stop();
                    for (int table = 0; table < 2; table++) {
                        assertEquals(box, status(ride, table), at + "after Stop");
                        assertNamed(ride, table, named[n], at + "after Stop ");
                    }
                }, with);
            }
        }
    }

    /** Where the cylinder reads within "Leave alone within" with its trim, the card is on target and the box says done. */
    @Test
    void aTrimWithinTheBandLeavesTheCellDone() throws Exception, IniParsingException {
        VeTrimRide.on(-3, 5, ride -> {
            done(ride);
            assertEquals("on target, learning", ride.rig.pane.statusStrip.textForUnitTest(REAR));
            assertTrue(line(ride, REAR).endsWith(TRIM + "-3 %"), line(ride, REAR));
            ride.stop();
            assertEquals(VeCockpit.DONE, status(ride, REAR));
        });
        VeTrimRide.on(-6, 5, ride -> done(ride, "Trim -6 % holds it - Move trims", "Trim -6 % holds it - Move trims"));
    }

    /** A trim that is not on top of the VE, or that no read can match to the cell, is not named. */
    @Test
    void aTrimThatDoesNotCountHereIsNotNamed() throws Exception, IniParsingException {
        for (With with : new With[]{With.TRIMS_NOT_COUNTED, With.OTHER_LOAD}) {
            VeTrimRide.on(8, 2, ride -> {
                done(ride);
                assertNamed(ride, REAR, "", with + ": ");
                ride.stop();
                assertNamed(ride, REAR, "", with + ", after Stop: ");
            }, with);
        }
    }

    /** Only what Done says needs the trim beside it: a cell that is not done names none while live tuning runs. */
    @Test
    void onlyADoneCellNamesItLive() throws Exception, IniParsingException {
        VeTrimRide.on(8, 2, ride -> {
            ride.start();
            List<String> seen = new ArrayList<>();
            for (int i = 0; i < 200 && !status(ride, REAR).equals(VeCockpit.DONE); i++) {
                assertFalse(line(ride, REAR).contains("trim"), line(ride, REAR));
                assertFalse(ride.hover(REAR, 1, 1).contains("trim"), ride.hover(REAR, 1, 1));
                if (!seen.contains(status(ride, REAR))) {
                    seen.add(status(ride, REAR));
                }
                ride.hold(1, 1, VeAutotunePane.TEST_FRAME_SECONDS);
            }
            assertTrue(seen.containsAll(Arrays.asList(VeCockpit.NO_DATA, VeCockpit.COLLECTING, VeCockpit.MORE_NEXT)),
                seen.toString());
            assertNamed(ride, REAR, "+8", "done ");
        });
    }

    @Test
    void eachCylinderNamesItsOwnTrim() throws Exception, IniParsingException {
        VeTrimRide.on(0, 2, ride -> {
            ride.rig.ecu.trims = new double[][][]{VeAutotuneTestModel.trims(0.08), VeAutotuneTestModel.trims(-0.04)};
            done(ride, VeCockpit.DONE, "Trim -4 % holds it - Move trims");
            assertNamed(ride, REAR, "+8", "rear ");
            assertNamed(ride, FRONT, "-4", "front ");
            ride.rig.pane.tableView.cylinders[2].doClick();
            ride.rig.pane.setSize(1580, 760);
            for (int pass = 0; pass < 3; pass++) {
                VeTableViewTest.layout(ride.rig.pane);
            }
            ride.hold(1, 1, 1);
            ride.rig.pane.showCockpit();
            List<String> boxes = new ArrayList<>();
            for (VeCellTarget.Target box : ride.rig.pane.cockpit.target.targets()) {
                boxes.add(box.status + ": " + box.detail);
            }
            // The front cylinder reads lean there by its trim, so there is no "Both done".
            assertEquals(Arrays.asList("Rear done, Front not done: " + DONE + TRIM + "+8 %",
                "Trim -4 % holds it - Move trims: " + DONE + TRIM + "-4 %"), boxes);
        });
    }

    /**
     * The name is of the newest good read: it stands still from frame to frame while reads come and go, also while one
     * is on the link and where they fail, and moves once with the read that brings another trim.
     */
    @Test
    void theNameMovesOnlyWithTheTrim() throws Exception, IniParsingException {
        VeTrimRide.on(8, 2, ride -> {
            VeApplySequenceTest.FakeEcu ecu = ride.rig.ecu;
            done(ride);
            List<String> named = Collections.singletonList("+8 %");
            int reads = ecu.reads;
            assertEquals(named, namesOver(ride, 2 * VeAutotunePane.LIVE_TRIM_SECONDS + 1), "good reads");
            assertTrue(ecu.reads >= reads + 2);
            ecu.holdReads = true;
            assertEquals(named, namesOver(ride, VeAutotunePane.LIVE_TRIM_SECONDS + 1), "a read on the link");
            assertNotNull(ecu.heldRead);
            ecu.holdReads = false;
            ecu.answerHeldRead();
            ecu.readWorks = false;
            reads = ecu.reads;
            assertEquals(named, namesOver(ride, 2 * VeAutotunePane.LIVE_TRIM_SECONDS + 1), "failed reads");
            assertTrue(ecu.reads >= reads + 2);
            ecu.trims = new double[][][]{VeAutotuneTestModel.trims(0.05), VeAutotuneTestModel.trims(0.05)};
            assertEquals(named, namesOver(ride, 1), "not read yet");
            ecu.readWorks = true;
            assertEquals(Arrays.asList("+8 %", "+5 %"), namesOver(ride, 2 * VeAutotunePane.LIVE_TRIM_SECONDS + 1),
                "the ECU learned on");
        }, With.LEARNING, With.CLOSED_LOOP);
    }

    /** The trims the rear cell names over so many seconds at it, "" for none, one after the other. */
    private static List<String> namesOver(VeTrimRide ride, double seconds) {
        List<String> names = new ArrayList<>();
        for (double t = 0; t < seconds; t += VeAutotunePane.TEST_FRAME_SECONDS) {
            ride.hold(1, 1, VeAutotunePane.TEST_FRAME_SECONDS);
            assertEquals(VeCockpit.DONE, status(ride, REAR));
            String line = line(ride, REAR);
            int at = line.indexOf(TRIM);
            String name = at < 0 ? "" : line.substring(at + TRIM.length());
            if (names.isEmpty() || !names.get(names.size() - 1).equals(name)) {
                names.add(name);
            }
        }
        return names;
    }

    /** With no good read since Start no trim is named, until one comes. */
    @Test
    void aTrimThatCouldNotBeReadIsNotNamed() throws Exception, IniParsingException {
        VeTrimRide.on(8, 2, ride -> {
            ride.rig.ecu.readWorks = false;
            done(ride);
            assertEquals(Collections.singletonList(""), namesOver(ride, 1));
            assertFalse(ride.hover(REAR, 1, 1).contains("trim"), ride.hover(REAR, 1, 1));
            ride.rig.ecu.readWorks = true;
            assertEquals(Arrays.asList("", "+8 %"), namesOver(ride, VeAutotunePane.LIVE_TRIM_SECONDS + 1));
        }, With.LEARNING, With.CLOSED_LOOP);
    }

    /** A link that comes back leaves the name as it is, or moves it with other trims: once, by the read after it. */
    @Test
    void aReconnectKeepsTheNameUntilTheTrimsAreRead() throws Exception, IniParsingException {
        for (double trim : new double[]{0.08, 0.05}) {
            VeTrimRide.on(8, 2, ride -> {
                done(ride);
                ride.rig.disconnect();
                ride.upToDate();
                assertNamed(ride, REAR, "+8", "no link ");
                ride.rig.ecu.trims = new double[][][]{VeAutotuneTestModel.trims(trim), VeAutotuneTestModel.trims(trim)};
                ride.rig.ecu.connection = new Object();
                ride.rig.link();
                List<String> names = namesOver(ride, 3);
                assertTrue(ride.rig.pane.liveActive(), ride.rig.pane.liveState.getText());
                assertEquals(trim == 0.08 ? Collections.singletonList("+8 %") : Arrays.asList("+8 %", "+5 %"), names);
            });
        }
    }
}
