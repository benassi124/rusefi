package com.rusefi.ui.widgets.tune;

import com.opensr5.ConfigurationImage;
import com.opensr5.ConfigurationImageGetterSetter;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * [tag:ve_restore_after_move] The fuel every cell had at Start, once a move of the ECU's learned trims into the VE
 * (Apply to ECU, Move trims) began after the session. Restore starting VE brings back that fuel, not the VE of Start: the
 * move clears the trims that were part of the fuel of Start, so that VE alone would run every cell off by its trim. The
 * same where the VE of Start holds trims of a move before it, and a restart of the ECU brought those back
 * ({@link #returned}): on top of that VE they count twice.
 * <p>
 * Per cell, with s the VE at Start, a the trim the ECU had then and t the one it has when Restore is pressed, the VE is
 * s x (1 + a) / (1 + t). So it holds the trims of Start while they are cleared, is the VE of Start again when the ECU
 * restarted and loaded them, and stays right after more moves, or when the ECU learned between Stop and the move or since.
 * <p>
 * A negative trim of Start that was cleared without going into the VE is not counted in: one the move left out
 * ([tag:ve_trim_left_out]), one live tuning cleared ([tag:ve_lean_rescue]), or one cleared by hand that still reads zero
 * right before the move. Such a cell never gets less than s, so Restore does not bring back what starved it. One cleared
 * by hand that the ECU learned again by then counts as at Start: two reads cannot tell it from one the ECU learned away.
 */
final class VeStartFuel {
    /** Says whether something holds for a cell of a table, in the session's order. */
    interface Cell {
        boolean test(int table, int row, int col);
    }

    private final List<VeAutotune> tunes;
    private final byte[][] startVe;
    /** Per table, the trim a cell had at Start, as a fraction. */
    private final double[][][] startTrim;
    /** Per table, the cells that never get less than their VE at Start. */
    private final boolean[][][] atLeastStart;
    /** The trims each move since Start put into the VE, oldest first: a restart of the ECU may load them again. */
    private final List<double[][][]> moved = new ArrayList<>();
    /** {@link #returned} made it: a cell that has its fuel of Start keeps the VE it has. */
    private boolean keepsVe;
    /** {@link #returned} left out a trim that live tuning cleared. */
    private boolean clearedOut;
    /** The newest answer of {@link #ve} and the trims it is for: asked again on every look at the buttons. */
    @Nullable
    private Ve newest;
    @Nullable
    private double[][][] newestFor;
    @Nullable
    private double[][][] newestKept;

    /**
     * @param startVe the VE tables at Start, in the order of {@code tunes}
     * @param atStart per bank, the trims the ECU added at Start; null where no read tells: the ones of the move count
     * @param before per bank, the ECU's trims right before the first move after Start
     * @param leftOut the move clears the cell's trim without putting it into the VE
     * @param cleared live tuning cleared the cell's trim during the session
     */
    VeStartFuel(List<VeAutotune> tunes, byte[][] startVe, @Nullable double[][][] atStart, double[][][] before,
                Cell leftOut, Cell cleared) {
        this.tunes = new ArrayList<>(tunes);
        this.startVe = startVe;
        startTrim = new double[tunes.size()][][];
        atLeastStart = new boolean[tunes.size()][][];
        for (int t = 0; t < tunes.size(); t++) {
            VeAutotune tune = tunes.get(t);
            startTrim[t] = new double[tune.ve.y.length][tune.ve.x.length];
            atLeastStart[t] = new boolean[tune.ve.y.length][tune.ve.x.length];
            for (int row = 0; row < tune.ve.y.length; row++) {
                for (int col = 0; col < tune.ve.x.length; col++) {
                    double last = trim(before, tune, row, col);
                    double first = atStart == null ? last : trim(atStart, tune, row, col);
                    startTrim[t][row][col] = first;
                    // The ECU's reset and a clear set exactly zero, which a trim it learned practically never is: one
                    // cleared by hand and learned again since is not seen here.
                    boolean gone = Math.abs(last) <= VeApplyPlan.NO_TRIM
                        || cleared.test(t, row, col) && last > first + VeTrimMove.SAME_TRIM;
                    atLeastStart[t][row][col] = first < 0 && (gone || leftOut.test(t, row, col));
                }
            }
        }
    }

    /**
     * The VE of Start holds trims of a move before it, and the ECU has them again. A negative trim that it had learned
     * anew by Start and live tuning cleared is not counted in: the cell gets the fuel the VE of Start gives without it.
     * @param atStart per bank, the trims the ECU added at Start
     * @param back the moved trims the ECU holds again
     * @param cleared live tuning cleared the cell's trim during the session
     */
    static VeStartFuel returned(List<VeAutotune> tunes, byte[][] startVe, double[][][] atStart, double[][][] back,
                                Cell cleared) {
        Cell none = (table, row, col) -> false;
        VeStartFuel fuel = new VeStartFuel(tunes, startVe, atStart, atStart, none, none);
        for (int t = 0; t < fuel.startTrim.length; t++) {
            for (int row = 0; row < fuel.startTrim[t].length; row++) {
                for (int col = 0; col < fuel.startTrim[t][row].length; col++) {
                    if (fuel.startTrim[t][row][col] < 0 && cleared.test(t, row, col)) {
                        fuel.startTrim[t][row][col] = 0;
                        fuel.clearedOut = true;
                    }
                }
            }
        }
        fuel.moved(back);
        fuel.keepsVe = true;
        return fuel;
    }

    private static double trim(double[][][] trims, VeAutotune tune, int row, int col) {
        int bank = tune.trimBank - 1;
        return bank >= 0 && bank < trims.length && row < trims[bank].length && col < trims[bank][row].length
            ? trims[bank][row][col] : 0;
    }

    /** A move put these trims into the VE, or began to. */
    void moved(double[][][] trims) {
        moved.add(trims);
    }

    /** A smaller trim, as a fraction, is not worth a word when the ECU may lose it. */
    static final double COUNTED_TRIM = 0.005;

    /** VE tables that give the fuel of Start. */
    static final class Ve {
        /** In the tables' order. */
        final byte[][] bytes;
        /** Some cell gets more fuel than at Start: its negative trim of Start is not counted in. */
        final boolean richer;
        /** Some cell holds its trim of Start. */
        final boolean trimsIn;
        /**
         * Some cell gets less VE for a trim the ECU learned since the move ({@link #COUNTED_TRIM}), also on top of a moved
         * one it holds again: with what a restart leaves of it, less fuel than at Start.
         */
        final boolean needsTrims;
        /** It is the VE of Start. */
        final boolean ofStart;

        Ve(byte[][] bytes, boolean richer, boolean trimsIn, boolean needsTrims, boolean ofStart) {
            this.bytes = bytes;
            this.richer = richer;
            this.trimsIn = trimsIn;
            this.needsTrims = needsTrims;
            this.ofStart = ofStart;
        }
    }

    /**
     * @param image any image of this tune, for its layout; for {@link #returned} the one the ECU runs
     * @param now per bank, the ECU's trims; null when it adds none
     * @param kept the moved trims the ECU holds again, which a restart leaves it; null for none
     */
    Ve ve(ConfigurationImage image, @Nullable double[][][] now, @Nullable double[][][] kept) {
        if (newest != null && newestFor == now && newestKept == kept) {
            return newest;
        }
        byte[][] bytes = new byte[tunes.size()][];
        boolean richer = clearedOut;
        boolean trimsIn = false;
        boolean needsTrims = false;
        for (int t = 0; t < bytes.length; t++) {
            VeAutotune tune = tunes.get(t);
            ConfigurationImage scratch = image.clone();
            Double[][] runs = ConfigurationImageGetterSetter.getArrayValues(tune.ve.field, image);
            System.arraycopy(startVe[t], 0, scratch.getContent(), tune.ve.field.getOffset(), startVe[t].length);
            Double[][] start = ConfigurationImageGetterSetter.getArrayValues(tune.ve.field, scratch);
            for (int row = 0; row < start.length; row++) {
                for (int col = 0; col < start[row].length; col++) {
                    double trim = now == null ? 0 : trim(now, tune, row, col);
                    double keptTrim = kept == null ? 0 : trim(kept, tune, row, col);
                    double value = value(t, row, col, start[row][col], trim);
                    if (keepsVe
                            && tune.withOtherTrim(runs[row][col], trim, startTrim[t][row][col]) == start[row][col]) {
                        // Moved again it is the VE of Start: two roundings to the grid can lie a step apart.
                        value = runs[row][col];
                    }
                    richer |= atLeastStart[t][row][col] && value > withTrim(t, row, col, start[row][col], trim);
                    trimsIn |= value != start[row][col] && value(t, row, col, start[row][col], 0) != start[row][col];
                    needsTrims |= trim - keptTrim > COUNTED_TRIM
                        && value < value(t, row, col, start[row][col], keptTrim);
                    if (value != start[row][col]) {
                        tune.writeVe(scratch, row, col, value);
                    }
                }
            }
            bytes[t] = tune.veBytes(scratch);
        }
        newest = new Ve(bytes, richer, trimsIn, needsTrims, Arrays.deepEquals(bytes, startVe));
        newestFor = now;
        newestKept = kept;
        return newest;
    }

    /** What gives a cell its fuel of Start while the ECU adds this trim. */
    private double withTrim(int table, int row, int col, double start, double trim) {
        return tunes.get(table).withOtherTrim(start, startTrim[table][row][col], trim);
    }

    /** {@link #withTrim}, but at least the VE of Start where the cell never gets less. */
    private double value(int table, int row, int col, double start, double trim) {
        double value = withTrim(table, row, col, start, trim);
        return atLeastStart[table][row][col] ? Math.max(value, start) : value;
    }

    /** The moved trims the ECU holds, still or again after a restart; null when it holds none of them. */
    @Nullable
    double[][][] back(double[][][] now) {
        for (int i = moved.size() - 1; i >= 0; i--) {
            if (VeTrimMove.back(moved.get(i), now)) {
                return moved.get(i);
            }
        }
        return null;
    }
}
