package com.rusefi.ui.widgets.tune;

import com.opensr5.ConfigurationImage;
import com.opensr5.ini.IniFileModel;
import com.rusefi.ini.reader.IniParsingException;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.frame;
import static org.junit.jupiter.api.Assertions.*;

/** [tag:ve_cell_need] Which of the five looks of the To do view a cell has, for every status and state. */
class VeCellNeedTest {
    private static final boolean METRIC = true;
    /** 50 kPa, 2000 rpm: a light-load cell. */
    private static final int ROW = 1;
    private static final int COL = 1;
    /** 90 kPa: a row where lean readings are warned of. */
    private static final int WARNING_ROW = 3;
    private static final VeLimits BAND_TWO = VeOldLimits.LIMITS.withDoneWithin(2);
    private static final VeLimits BAND_FIVE = VeOldLimits.LIMITS.withDoneWithin(5);

    private static VeAutotune rear(ConfigurationImage image) {
        try {
            IniFileModel ini = VeAutotuneTestModel.ini();
            return new VeAutotune(ini, image, ini.getVeAnalyzeMaps().get(0));
        } catch (IniParsingException e) {
            throw new AssertionError(e);
        }
    }

    /** One table whose every cell is the proposal given; asking it for one is an error unless a test hands it out. */
    private static class One implements VeTableCells.Source {
        final VeAutotune tune;
        VeLimits limits;
        boolean live;
        boolean notChosen;
        RuntimeException failure;
        /** The fuel change since Start of every cell, as a fraction. */
        double changed;
        /** Every cell holds a touched mark. */
        boolean touched;
        /** What every cell offers; null where asking for it is an error. */
        VeCellProposal offered;

        One(VeLimits limits) {
            this(limits, VeAutotuneTestModel.image(METRIC));
        }

        One(VeLimits limits, ConfigurationImage image) {
            tune = rear(image);
            limit(limits);
        }

        void limit(VeLimits limits) {
            this.limits = limits;
            tune.setLimits(limits);
        }

        @Override
        public int count() {
            return 1;
        }

        @Override
        public VeAutotune tune(int table) {
            return tune;
        }

        @Override
        public VeCellProposal proposal(int table, int row, int col) {
            if (offered == null) {
                throw new AssertionError("the classifier asks for no proposal");
            }
            return offered;
        }

        @Override
        public double sinceStart(int table, int row, int col) {
            return live ? changed : Double.NaN;
        }

        @Override
        public VeCellMemory.Mark remembered(int table, int row, int col) {
            return touched ? new VeCellMemory.Mark() : null;
        }

        @Override
        public boolean live() {
            return live;
        }

        @Override
        public VeLimits limits() {
            return limits;
        }

        @Override
        public long stamp() {
            return 0;
        }

        @Override
        public boolean notChosen(int table) {
            if (failure != null) {
                throw failure;
            }
            return notChosen;
        }

        VeCellNeed need(int row, VeCellProposal cell) {
            return VeCellNeed.of(this, 0, row, COL, cell, VeCellNeed.enough(this, 0, row, COL, cell));
        }

        VeCellNeed need(VeCellProposal cell) {
            return need(ROW, cell);
        }

        /** The look of a cell of the table as it is, with its own proposal. */
        VeCellNeed real(int row, int col) {
            VeCellProposal cell = tune.proposal(row, col);
            return VeCellNeed.of(this, 0, row, col, cell, VeCellNeed.enough(this, 0, row, col, cell));
        }
    }

    private static final double WEIGHT = VeAutotune.FULL_WEIGHT;
    private static final double LITTLE = VeAutotune.MIN_WEIGHT / 2;

    private static VeCellProposal cell(VeCellProposal.Status status, double weight, double need, double newVe) {
        return new VeCellProposal(status, 1 + need / 100, 0.01, weight, weight * 0.04, 0, need, 50, 0, 50, false,
            newVe, need, false);
    }

    private static VeCellProposal cell(VeCellProposal.Status status, double need) {
        return cell(status, WEIGHT, need, 50);
    }

    private static void assertLook(VeCellNeed.Look look, VeCellNeed.Why why, VeCellNeed need, String what) {
        assertEquals(look, need.look, what);
        assertEquals(why, need.why, what);
    }

    private static void assertLook(VeCellNeed.Look look, VeCellNeed need, String what) {
        assertLook(look, null, need, what);
    }

    /** The table of the looks: {@code off} a number outside the band, {@code left} a step still to go. */
    private static VeCellNeed.Look expected(VeCellProposal.Status status, boolean live, boolean notChosen, boolean off,
                                            boolean left) {
        switch (status) {
            case WITHIN_DEADBAND:
                return VeCellNeed.Look.DONE;
            case LOCKED:
                return VeCellNeed.Look.CANNOT;
            case NO_DATA:
                return live && notChosen ? VeCellNeed.Look.CANNOT : VeCellNeed.Look.NO_DATA;
            case SESSION_LIMIT:
                if (live && (notChosen || !left)) {
                    return VeCellNeed.Look.CANNOT;
                }
                return off ? VeCellNeed.Look.STILL_OFF : VeCellNeed.Look.RIDE_MORE;
            case LOW_DATA:
            case UPDATED:
            case LIMITED:
            case REVERSION_HELD:
                if (live && notChosen) {
                    return VeCellNeed.Look.CANNOT;
                }
                return off ? VeCellNeed.Look.STILL_OFF : VeCellNeed.Look.RIDE_MORE;
            default:
                throw new AssertionError("a status without a look: " + status);
        }
    }

    private static void checkEveryStatus() {
        for (VeCellProposal.Status status : VeCellProposal.Status.values()) {
            for (boolean live : new boolean[]{false, true}) {
                for (boolean notChosen : new boolean[]{false, true}) {
                    for (double need : new double[]{4, -4, 1, Double.NaN}) {
                        for (boolean left : new boolean[]{false, true}) {
                            One one = new One(BAND_TWO);
                            one.live = live;
                            one.notChosen = notChosen;
                            String what = status + " live " + live + " not chosen " + notChosen + " needs " + need
                                + " step left " + left;
                            VeCellNeed found = one.need(cell(status, WEIGHT, need, left ? 51 : 50));
                            VeCellNeed.Look look = expected(status, live, notChosen, Math.abs(need) == 4, left);
                            VeCellNeed.Why why = look != VeCellNeed.Look.CANNOT ? null
                                : status == VeCellProposal.Status.LOCKED ? VeCellNeed.Why.LOCKED
                                : notChosen ? VeCellNeed.Why.TABLE_NOT_CHOSEN : VeCellNeed.Why.SESSION_LIMIT;
                            assertLook(look, why, found, what);
                            assertSame(found, one.need(cell(status, WEIGHT, need, left ? 51 : 50)), "one object each");
                        }
                    }
                }
            }
        }
    }

    @Test
    void everyStatusHasExactlyOneLook() {
        checkEveryStatus();
    }

    /** The source of {@link #checkEveryStatus} throws an AssertionError when it is asked for a proposal. */
    @Test
    void itNeverAsksForAProposal() {
        One one = new One(BAND_TWO);
        assertThrows(AssertionError.class, () -> one.proposal(0, ROW, COL));
        checkEveryStatus();
    }

    @Test
    void doneComesFirst() {
        One one = new One(BAND_TWO);
        assertLook(VeCellNeed.Look.DONE, one.need(cell(VeCellProposal.Status.WITHIN_DEADBAND, 1)), "done");
        one.live = true;
        one.notChosen = true;
        assertLook(VeCellNeed.Look.DONE, one.need(cell(VeCellProposal.Status.WITHIN_DEADBAND, 1)),
            "done in a table the session does not write");
        assertLook(VeCellNeed.Look.DONE, one.need(cell(VeCellProposal.Status.WITHIN_DEADBAND, -2.5).heldDone()),
            "a held Done");
    }

    @Test
    void aHoldIsNeverACannot() {
        One one = new One(BAND_TWO);
        one.live = true;
        for (VeCellProposal.TrimHold hold : VeCellProposal.TrimHold.values()) {
            for (VeCellProposal.Status status : Arrays.asList(VeCellProposal.Status.LIMITED,
                VeCellProposal.Status.UPDATED)) {
                assertLook(VeCellNeed.Look.STILL_OFF, one.need(cell(status, WEIGHT, -4, 49).unread(hold)),
                    status + " " + hold);
            }
            assertLook(VeCellNeed.Look.STILL_OFF, one.need(cell(VeCellProposal.Status.UPDATED, WEIGHT, -4, 49)
                .heldByTrim(hold, 50, -0.04, true)), "held by the trim: " + hold);
        }
        One noFuelOut = new One(BAND_TWO) {
            @Override
            public boolean takesNoFuelOut(int table) {
                return true;
            }
        };
        noFuelOut.live = true;
        assertLook(VeCellNeed.Look.STILL_OFF, noFuelOut.need(cell(VeCellProposal.Status.UPDATED, WEIGHT, -4, 49)),
            "no more fuel taken out");
        assertLook(VeCellNeed.Look.STILL_OFF, one.need(cell(VeCellProposal.Status.REVERSION_HELD, -4)), "held");
    }

    @Test
    void theSessionLimitIsHatchedOnlyWhileLiveAndWithNothingLeftToSend() {
        One one = new One(BAND_TWO);
        VeCellProposal at = cell(VeCellProposal.Status.SESSION_LIMIT, WEIGHT, 12, 50);
        VeCellProposal lastStep = cell(VeCellProposal.Status.SESSION_LIMIT, WEIGHT, 12, 52);
        assertLook(VeCellNeed.Look.STILL_OFF, one.need(at), "not live");
        one.live = true;
        assertLook(VeCellNeed.Look.CANNOT, VeCellNeed.Why.SESSION_LIMIT, one.need(at), "live");
        assertLook(VeCellNeed.Look.STILL_OFF, one.need(lastStep), "the last step is still to go");
    }

    @Test
    void theBandDecidesStillOff() {
        VeCellProposal.Status low = VeCellProposal.Status.LOW_DATA;
        One two = new One(BAND_TWO);
        One five = new One(BAND_FIVE);
        assertLook(VeCellNeed.Look.STILL_OFF, two.need(cell(low, 3)), "+3.0 % at band 2");
        assertLook(VeCellNeed.Look.RIDE_MORE, five.need(cell(low, 3)), "+3.0 % at band 5");
        assertLook(VeCellNeed.Look.RIDE_MORE, five.need(cell(low, -4.9)), "-4.9 % at band 5");
        assertLook(VeCellNeed.Look.STILL_OFF, five.need(cell(low, -5)), "-5.0 % at band 5");
        for (One one : Arrays.asList(two, five)) {
            assertLook(VeCellNeed.Look.STILL_OFF, one.need(WARNING_ROW, cell(low, 1)), "lean at high load");
            assertLook(VeCellNeed.Look.RIDE_MORE, one.need(WARNING_ROW, cell(low, -1)), "rich at high load");
        }
    }

    @Test
    void tooLittleDataIsRideMore() {
        One one = new One(BAND_TWO);
        assertLook(VeCellNeed.Look.RIDE_MORE, one.need(cell(VeCellProposal.Status.LOW_DATA, LITTLE, 12, 50)),
            "no number yet");
    }

    /** Under a quarter of the data the change needs (10 samples from 3 % off, else 25) a cell reads as without data. */
    @Test
    void aBrushedCellIsNoDataYet() {
        VeCellProposal.Status low = VeCellProposal.Status.LOW_DATA;
        One one = new One(BAND_FIVE);
        for (boolean live : new boolean[]{false, true}) {
            one.live = live;
            assertLook(VeCellNeed.Look.NO_DATA, one.need(cell(low, 0.1, Double.NaN, 50)), "hardly any");
            assertLook(VeCellNeed.Look.NO_DATA, one.need(cell(low, 2.4, 12, 50)), "24 % of 10");
            assertLook(VeCellNeed.Look.RIDE_MORE, one.need(cell(low, 2.5, 12, 50)), "25 % of 10");
            assertLook(VeCellNeed.Look.NO_DATA, one.need(cell(low, 6.2, 1, 50)), "24 % of 25");
            assertLook(VeCellNeed.Look.RIDE_MORE, one.need(cell(low, 6.25, 1, 50)), "25 % of 25");
            assertSame(VeCellNeed.NONE, one.need(cell(low, 2.4, 12, 50)), "one object each");
        }
    }

    /** A number outside the band counts however little data it rests on. */
    @Test
    void aBrushedCellOutsideItsBandCounts() {
        One two = new One(BAND_TWO);
        VeCellProposal off = cell(VeCellProposal.Status.LOW_DATA, VeAutotune.MIN_WEIGHT, 2.5, 50);
        assertFalse(VeCellNeed.enough(two, 0, ROW, COL, off), "20 % of its data");
        assertLook(VeCellNeed.Look.STILL_OFF, two.need(off), "2.5 % off at band 2");
        assertLook(VeCellNeed.Look.NO_DATA, new One(BAND_FIVE).need(off), "and inside a band of 5");
    }

    /** Once the tab changed the cell, in this session or before, it counts. */
    @Test
    void aBrushedCellTheTabChangedCounts() {
        One one = new One(BAND_FIVE);
        VeCellProposal little = cell(VeCellProposal.Status.LOW_DATA, 1, Double.NaN, 50);
        assertLook(VeCellNeed.Look.NO_DATA, one.need(little), "never changed");
        one.touched = true;
        assertLook(VeCellNeed.Look.RIDE_MORE, one.need(little), "touched before");
        one.touched = false;
        one.live = true;
        assertLook(VeCellNeed.Look.NO_DATA, one.need(little), "a session that did not change it");
        for (double changed : new double[]{0.012, -0.012}) {
            one.changed = changed;
            assertLook(VeCellNeed.Look.RIDE_MORE, one.need(little), "changed since Start by " + changed);
        }
    }

    /** The rows where a lean reading is warned of, as Done's narrow band goes by, whatever the setting says. */
    @Test
    void aBrushedHighLoadCellCounts() {
        VeCellProposal little = cell(VeCellProposal.Status.LOW_DATA, 1, Double.NaN, 50);
        One one = new One(BAND_FIVE);
        assertLook(VeCellNeed.Look.RIDE_MORE, one.need(WARNING_ROW, little), "90 kPa");
        VeLimits raised = BAND_FIVE.withHighLoadKpa(95);
        one.limit(raised);
        assertFalse(one.tune.highLoadRows(raised)[WARNING_ROW], "its change limits start higher");
        assertTrue(one.tune.guardedRows(raised)[WARNING_ROW]);
        assertLook(VeCellNeed.Look.RIDE_MORE, one.need(WARNING_ROW, little), "90 kPa, high load set to start at 95");
        assertLook(VeCellNeed.Look.NO_DATA, one.need(ROW, little), "50 kPa");
        assertLook(VeCellNeed.Look.NO_DATA, one.need(WARNING_ROW, cell(VeCellProposal.Status.NO_DATA, 0, Double.NaN,
            50)), "a high-load cell without any data");
    }

    private static VeTableCells.Table taken(VeTableCells cells) {
        cells.invalidate();
        cells.refresh((table, row, col) -> { });
        return cells.tables[0];
    }

    /** A cell that reads as without data shows no data circle either; the box goes on saying how much there is. */
    @Test
    void aBrushedCellShowsNoDataCircle() {
        One one = new One(BAND_FIVE);
        one.offered = cell(VeCellProposal.Status.LOW_DATA, 2.4, 12, 50);
        VeTableCells.Table table = taken(new VeTableCells(one, () -> 0));
        assertSame(VeCellNeed.NONE, table.need[ROW][COL]);
        assertFalse(table.builds[ROW][COL], "no circle");
        assertEquals(0, table.fill[ROW][COL], 0);
        assertTrue(table.builds[WARNING_ROW][COL], "a high-load cell keeps its empty circle");
        assertEquals("Collecting · data 24 %", VeCockpit.detail(one, 0, ROW, COL, VeTableCells.View.VE));
        assertEquals(VeCockpit.COLLECTING, VeCockpit.cellStatus(one, 0, ROW, COL).text);
        one.offered = cell(VeCellProposal.Status.LOW_DATA, 2.5, 12, 50);
        table = taken(new VeTableCells(one, () -> 0));
        assertTrue(table.builds[ROW][COL]);
        assertEquals(0.25, table.fill[ROW][COL], 0);
    }

    /**
     * What a cell needs follows its estimate (10 samples from 3 % off, else 25), so near 3 % the same data is now over
     * a quarter, now under it. A cell that counted goes on counting until its data starts again.
     */
    @Test
    void aCellThatCountedDoesNotFlipBackWhileItsDataLasts() throws IniParsingException {
        One one = new One(BAND_FIVE);
        VeCellProposal over = cell(VeCellProposal.Status.LOW_DATA, 4, 3.1, 50);
        VeCellProposal under = cell(VeCellProposal.Status.LOW_DATA, 4, 2.9, 50);
        VeAutotuneTestModel.feed(one.tune, frame(METRIC, 2000, 50, 1.03, 1.03), 4);
        VeTableCells cells = new VeTableCells(one, () -> 0);
        one.offered = under;
        assertEquals(VeCellNeed.Look.NO_DATA, taken(cells).need[ROW][COL].look, "16 %");
        assertEquals(VeCellNeed.Look.NO_DATA, cells.need(0, ROW, COL, under).look);
        one.offered = over;
        assertEquals(VeCellNeed.Look.RIDE_MORE, taken(cells).need[ROW][COL].look, "40 %");
        for (int i = 0; i < 3; i++) {
            one.offered = i % 2 == 0 ? under : over;
            assertEquals(VeCellNeed.Look.RIDE_MORE, taken(cells).need[ROW][COL].look, "it counted, look " + i);
            assertEquals(VeCellNeed.Look.RIDE_MORE, cells.need(0, ROW, COL, one.offered).look, "so do the counts");
            assertTrue(cells.tables[0].builds[ROW][COL], "and its circle stays");
        }
        // The data starts again: a hand edit of the cell clears it.
        ConfigurationImage edited = VeAutotuneTestModel.image(METRIC);
        one.tune.writeVe(edited, ROW, COL, 58);
        assertTrue(one.tune.handEdited(edited) > 0);
        one.offered = under;
        assertEquals(VeCellNeed.Look.NO_DATA, cells.need(0, ROW, COL, under).look, "before the table looks again");
        assertEquals(VeCellNeed.Look.NO_DATA, taken(cells).need[ROW][COL].look, "its data started again");
    }

    /**
     * A written cell keeps data and has no reading since the write: 0 seconds, as after its data was cleared. Once it is,
     * the first reading is one of riding past.
     */
    @Test
    void aClearedCellIsNotRememberedAsHavingData() throws IniParsingException {
        One one = new One(BAND_FIVE);
        VeAutotuneTestModel.feed(one.tune, frame(METRIC, 2000, 50, 1.03, 1.03), VeAutotuneTestModel.FULL_FRAMES);
        ConfigurationImage written = VeAutotuneTestModel.image(METRIC);
        one.tune.writeVe(written, ROW, COL, 51.5);
        assertEquals(1, one.tune.reloadVe(written, 100).size());
        VeTableCells cells = new VeTableCells(one, () -> 0);
        one.offered = one.tune.proposal(ROW, COL);
        assertTrue(one.offered.weight > 0);
        assertEquals(0, one.tune.secondsSinceChange(ROW, COL), 0);
        assertEquals(VeCellNeed.Look.RIDE_MORE, taken(cells).need[ROW][COL].look, "the data it kept");
        assertEquals(VeCellNeed.Look.RIDE_MORE, taken(cells).need[ROW][COL].look, "and at the next look");

        // Restore starting VE: the cell's data goes with the value.
        assertEquals(1, one.tune.reloadVe(VeAutotuneTestModel.image(METRIC), 200, false).size());
        one.offered = one.tune.proposal(ROW, COL);
        assertEquals(0, one.offered.weight, 0);
        assertEquals(VeCellNeed.Look.NO_DATA, taken(cells).need[ROW][COL].look);
        Map<String, Double> reading = frame(METRIC, 2000, 50, 1.03, 1.03);
        assertTrue(one.tune.learn(reading, 1.03, 1.03, null, null, false, true, VeAutotune.NOMINAL_FRAME_SECONDS, 201),
            () -> "rejected: " + one.tune.reason);
        one.offered = one.tune.proposal(ROW, COL);
        assertTrue(one.offered.weight > 0);
        assertEquals(VeCellNeed.Look.NO_DATA, cells.need(0, ROW, COL, one.offered).look, "the counts");
        assertEquals(VeCellNeed.Look.NO_DATA, taken(cells).need[ROW][COL].look, "one reading");
        assertFalse(cells.tables[0].builds[ROW][COL], "no circle");
    }

    /** The same for a number that comes back inside the band while the data is still under a quarter. */
    @Test
    void aCellThatWasStillOffDoesNotTurnBlank() {
        One one = new One(BAND_TWO);
        VeTableCells cells = new VeTableCells(one, () -> 0);
        one.offered = cell(VeCellProposal.Status.LOW_DATA, 5.5, 2.1, 50);
        assertEquals(VeCellNeed.Look.STILL_OFF, taken(cells).need[ROW][COL].look, "22 % of its data");
        one.offered = cell(VeCellProposal.Status.LOW_DATA, 5.5, 1.9, 50);
        assertEquals(VeCellNeed.Look.RIDE_MORE, taken(cells).need[ROW][COL].look);
    }

    @Test
    void aThrowGivesNoData() {
        One one = new One(BAND_TWO);
        one.live = true;
        one.failure = new IllegalStateException("no session");
        assertSame(VeCellNeed.NONE, one.need(cell(VeCellProposal.Status.UPDATED, 4)));
        assertLook(VeCellNeed.Look.NO_DATA, VeCellNeed.NONE, "none");
    }

    /** Cell 2/0's whole box lies in the lugging corner: 800 rpm (up to 1200) at 65 kPa (from 55 up to 75). */
    private static ConfigurationImage lugging() {
        return VeAutotuneTestModel.withBins(VeAutotuneTestModel.image(METRIC), new double[]{800, 1200, 2000, 3000, 4000},
            new double[]{30, 55, 65, 75});
    }

    @Test
    void theLuggingCornerIsHatchedOnlyWithoutData() {
        One empty = new One(BAND_TWO, lugging());
        assertLook(VeCellNeed.Look.CANNOT, VeCellNeed.Why.LUGGING, empty.real(2, 0), "no data, filter on");
        assertNull(empty.real(2, 0).lead(empty.tune), "today's text already names the filter");
        empty.limit(BAND_TWO.withoutLugFilter());
        assertLook(VeCellNeed.Look.NO_DATA, empty.real(2, 0), "no data, filter off");

        VeAutotuneTestModel.feed(empty.tune, frame(METRIC, 800, 65, 1.08, 1.08), VeAutotuneTestModel.FULL_FRAMES);
        assertLook(VeCellNeed.Look.STILL_OFF, empty.real(2, 0), "data, filter off");
        empty.limit(BAND_TWO);
        assertTrue(empty.tune.lugOnly(2, 0));
        assertLook(VeCellNeed.Look.STILL_OFF, empty.real(2, 0), "the filter came on after the data was taken");
    }

    @Test
    void aTableWithAStopMessageIsHatched() {
        One one = new One(BAND_TWO);
        one.tune.setLocked(0, 0, true);
        assertLook(VeCellNeed.Look.NO_DATA, one.real(1, 1), "it can learn");
        one.tune.unitsMismatch = true;
        assertLook(VeCellNeed.Look.CANNOT, VeCellNeed.Why.TABLE_NOT_LEARNED, one.real(1, 1), "it cannot");
        assertLook(VeCellNeed.Look.CANNOT, VeCellNeed.Why.LOCKED, one.real(0, 0), "locked");
        assertNotNull(one.tune.stopMessage());
        assertEquals(one.tune.stopMessage(), one.real(1, 1).lead(one.tune));
        one.live = true;
        one.notChosen = true;
        assertLook(VeCellNeed.Look.CANNOT, VeCellNeed.Why.TABLE_NOT_LEARNED, one.real(1, 1), "its own reason first");
    }

    @Test
    void theWords() {
        String[] labels = {"Done", "Still off", "Ride more", "No data yet", "Cannot be tuned now"};
        List<VeCellNeed.Look> looks = Arrays.asList(VeCellNeed.Look.values());
        for (int i = 0; i < labels.length; i++) {
            assertEquals(labels[i], looks.get(i).label);
        }
        assertEquals(labels.length, looks.size());
        assertEquals("This table is not tuned in this session.", VeCellNeed.NOT_CHOSEN);
        One one = new One(BAND_TWO);
        one.live = true;
        assertNull(one.need(cell(VeCellProposal.Status.LOCKED, 4)).lead(one.tune), "the padlock says it");
        assertNull(one.need(cell(VeCellProposal.Status.SESSION_LIMIT, 4)).lead(one.tune));
        assertNull(one.need(cell(VeCellProposal.Status.UPDATED, 4)).lead(one.tune));
        one.notChosen = true;
        assertEquals(VeCellNeed.NOT_CHOSEN, one.need(cell(VeCellProposal.Status.UPDATED, 4)).lead(one.tune));
    }
}
