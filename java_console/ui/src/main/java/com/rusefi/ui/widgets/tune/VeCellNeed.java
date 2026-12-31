package com.rusefi.ui.widgets.tune;

import org.jetbrains.annotations.Nullable;

/**
 * [tag:ve_cell_need] What a cell still needs, for the To do view, its counts and the result card. Display only: nothing
 * here learns, writes or holds a change back. The caller passes the proposal it has; asking the table for another one
 * can move its done hold ([tag:ve_done_hold]).
 */
final class VeCellNeed {
    enum Look {
        /** The status is "within the band", as the done mark says it. */
        DONE("Done"),
        /** Has a number outside its band: the AFR error view's. */
        STILL_OFF("Still off"),
        /** Has data worth more riding ({@link #enough}), and no number outside its band. */
        RIDE_MORE("Ride more"),
        /** No data, or so little in a cell nothing else speaks for that riding there was only passing by. */
        NO_DATA("No data yet"),
        CANNOT("Cannot be tuned now");

        final String label;

        Look(String label) {
            this.label = label;
        }
    }

    /**
     * The looks that every count on the screen names, in this order and in these words: under the cell box, under the
     * tables and on the result card. The legend counts the cells that cannot be tuned now.
     */
    static final Look[] COUNTED = {Look.DONE, Look.STILL_OFF, Look.RIDE_MORE, Look.NO_DATA};

    /** Why a cell cannot be tuned now. */
    enum Why { LOCKED, TABLE_NOT_LEARNED, TABLE_NOT_CHOSEN, SESSION_LIMIT, LUGGING }

    final Look look;
    /** Null unless {@link Look#CANNOT}. */
    @Nullable
    final Why why;

    private VeCellNeed(Look look, @Nullable Why why) {
        this.look = look;
        this.why = why;
    }

    private static final VeCellNeed DONE = new VeCellNeed(Look.DONE, null);
    private static final VeCellNeed STILL_OFF = new VeCellNeed(Look.STILL_OFF, null);
    private static final VeCellNeed RIDE_MORE = new VeCellNeed(Look.RIDE_MORE, null);
    /** No data yet, or little. */
    static final VeCellNeed NONE = new VeCellNeed(Look.NO_DATA, null);
    private static final VeCellNeed LOCKED = new VeCellNeed(Look.CANNOT, Why.LOCKED);
    private static final VeCellNeed TABLE_NOT_LEARNED = new VeCellNeed(Look.CANNOT, Why.TABLE_NOT_LEARNED);
    private static final VeCellNeed TABLE_NOT_CHOSEN = new VeCellNeed(Look.CANNOT, Why.TABLE_NOT_CHOSEN);
    private static final VeCellNeed SESSION_LIMIT = new VeCellNeed(Look.CANNOT, Why.SESSION_LIMIT);
    private static final VeCellNeed LUGGING = new VeCellNeed(Look.CANNOT, Why.LUGGING);

    /** The tooltip's sentence for a table the live session does not write. */
    static final String NOT_CHOSEN = "This table is not tuned in this session.";

    /** For tests: runs inside the judgement, where a failure must stop nothing; null otherwise. */
    @Nullable
    static Runnable failForTests;

    /**
     * One shared object per look and reason, so {@code ==} compares. Never asks for a proposal; a failure gives
     * {@link #NONE}, so that it stops no Start, write, Stop or burn.
     * @param cell   the proposal of the cell that the caller has
     * @param enough the cell has, or had since its data last started again, the data to be listed: {@link
     *               VeTableCells#need} keeps it, so that a cell at the edge does not flip between two looks
     */
    static VeCellNeed of(VeTableCells.Source source, int table, int row, int col, VeCellProposal cell,
                         boolean enough) {
        try {
            if (failForTests != null) {
                failForTests.run();
            }
            return judge(source, table, row, col, cell, enough);
        } catch (RuntimeException e) {
            return NONE;
        }
    }

    /** The part of the data a cell's change needs, in percent, from which the cell is listed for that data alone. */
    static final int LISTED_PERCENT = 25;

    /** The cell has a quarter of the data its change needs, the number the cell box shows. */
    static boolean enough(VeTableCells.Source source, int table, int row, int col, VeCellProposal cell) {
        return VeTableCells.dataPercent(source, table, row, col, cell) >= LISTED_PERCENT;
    }

    /** The first that fits. */
    private static VeCellNeed judge(VeTableCells.Source source, int table, int row, int col, VeCellProposal cell,
                                    boolean enough) {
        if (cell.status == VeCellProposal.Status.WITHIN_DEADBAND) {
            return DONE;
        }
        if (cell.status == VeCellProposal.Status.LOCKED) {
            return LOCKED;
        }
        VeAutotune tune = source.tune(table);
        if (tune.stopMessage() != null) {
            return TABLE_NOT_LEARNED;
        }
        boolean live = source.live();
        if (live && source.notChosen(table)) {
            return TABLE_NOT_CHOSEN;
        }
        if (live && cell.status == VeCellProposal.Status.SESSION_LIMIT && !VeCockpit.lastStep(cell)) {
            return SESSION_LIMIT;
        }
        if (cell.status == VeCellProposal.Status.NO_DATA) {
            // [tag:ve_lug_filter] Only without data: a cell that took data before the filter came on shows it.
            return tune.lugOnly(row, col) ? LUGGING : NONE;
        }
        double error = VeTableCells.error(tune, row, col, cell);
        // [tag:ve_autotune_done_within] The number shown against the band that holds for it; no number is never off.
        if (Math.abs(error) >= tune.doneWithin(row, error / 100, source.limits()) * 100) {
            return STILL_OFF;
        }
        // [tag:ve_autotune_guarded_rows] High load as the done rule has it: the rows where lean readings are warned of.
        return enough || changed(source, table, row, col) || tune.guardedRows(source.limits())[row] ? RIDE_MORE : NONE;
    }

    /** The tab changed the cell since Start, or before and it still holds that value ([tag:ve_cell_marks]). */
    private static boolean changed(VeTableCells.Source source, int table, int row, int col) {
        return Math.abs(source.sinceStart(table, row, col)) > 1e-9 || source.remembered(table, row, col) != null;
    }

    /**
     * The tooltip's lead sentence for a table that is not tuned, or null. After {@link Why#TABLE_NOT_CHOSEN} only the
     * cell's place may follow: the cell's own sentence names an update that never comes.
     */
    @Nullable
    String lead(VeAutotune tune) {
        return why == Why.TABLE_NOT_CHOSEN ? NOT_CHOSEN : why == Why.TABLE_NOT_LEARNED ? tune.stopMessage() : null;
    }
}
