package com.rusefi.ui.widgets.tune;

import com.rusefi.core.preferences.storage.Node;
import org.jetbrains.annotations.Nullable;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;

/**
 * What the console must remember about learned trims that were moved into the VE and cleared in the ECU's RAM while its
 * flash may still hold them: they come back at the next key cycle, on top of a VE that already contains them. Saved
 * with the console's preferences, so that a console restart does not forget it; one record per ECU
 * ({@link VeTrimDebts}), bounded in size.
 * <p>
 * The trims belong to {@link #trimFreeVe}, the VE from before they were moved; {@link #movedVe} is the VE they were
 * moved into. A VE burned since contains them when it comes from the moved VE (in most cells the move changed, near
 * the moved value: {@link #derivedFrom}) and no cell the in-between VE raises is back at its trim-free value
 * ({@link #burned}, kept as digests). The in-between VE written before the trims are cleared ({@link #bridgeVe}) holds the positive
 * ones, so it and VEs that come from it the same way count as containing them. A trim-free VE edited by hand does not.
 * VE Autotune's own later writes on top of a VE that holds them are followed exactly ({@link #wrote}), however far
 * live tuning or an Apply moves the cells.
 * The record is also the move itself ([tag:ve_trim_move]): while {@link #moving}, Start or Apply finishes it with the
 * same plan. On a connection, after a Burn and on Start or Apply the ECU's VE and trims decide ({@link #check}), for
 * this console run and after a restart alike.
 */
final class VeTrimDebt {
    static final String NODE = "ltft_debt";
    /** Burned VEs remembered; older ones are dropped. */
    static final int MAX_BURNED = 8;
    /** Trim sets of earlier moves carried over; older ones are dropped. */
    static final int MAX_EARLIER = 3;
    private static final String VERSION = "2";

    /** What the ECU's VE and trims say. */
    enum Check {
        /** A move began and did not finish: Start or Apply finishes it. */
        UNFINISHED,
        /** The trims cannot be recognised as the old ones ({@link VeTrimMove#stored}): nothing is cleared. */
        NOT_BACK,
        /** The trim-free VE with the trims cleared (an Undo, or an early save): Start or Apply writes the moved VE. */
        LOST,
        /** The old trims on the VE they belong to: fuel is as before they were moved. */
        BELONG,
        /** The old trims, or those of an earlier move, came back on a burned VE that already contains them. */
        CLEAR,
        /** Old trims on a VE edited from the trim-free one, and none that contains them burned: nothing is owed. */
        NEVER_BURNED,
        /** The old trims on a VE the console does not know: it cannot tell whether they count twice. */
        UNKNOWN
    }

    /** [tag:ve_trim_debt_ecu] The ECU this record is about; the node it is saved in says so ({@link VeTrimDebts}). */
    String ecu = VeTrimDebts.UNNAMED;
    /**
     * [tag:ve_trim_debt_ecu] Of a record without an ECU's name: the ECUs that took a copy of it. An older console does
     * not read this, and drops it when it saves the record.
     */
    final List<String> copiedTo = new ArrayList<>();
    /** The firmware and VE table layout ({offset, size} per table) of the ECU ({@link #stamp}); null before. */
    @Nullable
    private String signature;
    @Nullable
    private int[][] tables;
    final byte[][] trimFreeVe;
    /** The VE of the Apply or live Start that moved the trims into it, in {@link #trimFreeVe} order. */
    final byte[][] movedVe;
    /** The in-between VE of that Apply or Start: in every cell the larger of the trim-free and the moved value. */
    final byte[][] bridgeVe;
    /** The trims the ECU's flash holds as far as the console knows, per bank, as fractions. */
    final double[][][] flashTrims;
    /**
     * Trims earlier moves put into the VE {@link #trimFreeVe} comes from, newest first, which the ECU's flash may still
     * hold: the save of their clear is not proven to have landed.
     */
    private final List<double[][][]> earlierTrims = new ArrayList<>();
    private final List<String> burned = new ArrayList<>();
    /** {@link #burned} without the VEs of {@link #burnUnsure}; null while all are sure. Not saved: then all stay. */
    @Nullable
    private List<String> surelyBurned;
    /**
     * The newest VE that VE Autotune itself wrote on top of one that holds the trims ({@link #wrote}), in
     * {@link #trimFreeVe} order; null before.
     */
    @Nullable
    private byte[][] writtenVe;
    /** The ECU took the command to save the cleared trims after a VE that contains them was burned. */
    boolean saved;
    /** The move began and has not reached DONE. */
    boolean moving;
    /**
     * [tag:ve_restore_after_move] The ECU holds moved trims again and they belong to this VE, which Restore wrote for
     * them or live tuning started on; it goes along with live tuning's writes and with edits of some cells
     * ({@link #sees}). Null while there is none. A VE made from it does not hold the trims, however near to the moved
     * one it comes, and trims that are gone from it were cleared by hand, not by the move.
     */
    @Nullable
    private byte[][] ownVe;
    /** {@link #ownVe} is for the trims of an earlier move: {@link #trimFreeVe} and a VE made from it hold those. */
    private boolean ownEarlier;
    /**
     * The VE the last look found, made from {@link #ownVe} in steps the tab saw; null when it is another one, such as
     * the one an Undo of Restore brings back. Not saved: nobody saw what came between.
     */
    @Nullable
    private byte[][] madeVe;

    /** @param bridgeVe the in-between VE, or null when it is the moved one */
    VeTrimDebt(byte[][] trimFreeVe, double[][][] flashTrims, byte[][] movedVe, @Nullable byte[][] bridgeVe) {
        this.trimFreeVe = trimFreeVe;
        this.flashTrims = flashTrims;
        this.movedVe = movedVe;
        this.bridgeVe = bridgeVe != null ? bridgeVe : movedVe;
    }

    /**
     * The record of a new move. It replaces {@code earlier}; when the VE it starts from contains the earlier move's
     * trims, those may still be in flash, so they are carried over with the ones the earlier record carries: their
     * return counts twice there as well. When the new move starts from the same VE (that move stopped before a write),
     * only the ones the earlier record carries are.
     */
    static VeTrimDebt next(@Nullable VeTrimDebt earlier, byte[][] trimFreeVe, double[][][] flashTrims, byte[][] movedVe,
            @Nullable byte[][] bridgeVe) {
        VeTrimDebt debt = new VeTrimDebt(trimFreeVe, flashTrims, movedVe, bridgeVe);
        boolean holds = earlier != null && earlier.holdsTrims(trimFreeVe);
        if (holds) {
            debt.earlierTrims.add(earlier.flashTrims);
        }
        if (holds || earlier != null && Arrays.deepEquals(trimFreeVe, earlier.trimFreeVe)) {
            debt.earlierTrims.addAll(earlier.earlierTrims);
        }
        while (debt.earlierTrims.size() > MAX_EARLIER) {
            debt.earlierTrims.remove(debt.earlierTrims.size() - 1);
        }
        return debt;
    }

    List<String> burned() {
        return Collections.unmodifiableList(burned);
    }

    /**
     * A VE was burned; it is remembered when it contains the trims ({@link #holdsTrims}) in every cell the in-between
     * VE raises. A cell there still at its trim-free value (an upload that landed in part) would lose its positive trim
     * when the trims are cleared; in the VE VE Autotune last wrote ({@link #wrote}), which landed whole, such a cell is
     * the value it chose with the trims cleared. Any other VE burned replaces the remembered ones in flash, so they are
     * forgotten. Whatever became of the Burns before ({@link #burnUnsure}), this one is in flash now.
     */
    void burned(byte[][] ve) {
        if (surelyBurned != null) {
            flashHolds(ve);
            return;
        }
        if (!holdsTrims(ve)) {
            burned.clear();
            return;
        }
        boolean written = writtenVe != null && Arrays.deepEquals(ve, writtenVe);
        for (int table = 0; table < ve.length && !written; table++) {
            int size = cellSize(table);
            for (int at = 0; at + size <= ve[table].length; at += size) {
                long free = value(trimFreeVe[table], at, size);
                if (value(bridgeVe[table], at, size) != free && value(ve[table], at, size) == free) {
                    burned.clear();
                    return;
                }
            }
        }
        String digest = digest(ve);
        burned.remove(digest);
        burned.add(digest);
        while (burned.size() > MAX_BURNED) {
            burned.remove(0);
        }
    }

    /**
     * [tag:ve_ecu_restart] The last VEs {@link #burned} may not be in flash: a restarted ECU may have got their Burns.
     * They stay remembered, and with them the ones from before that they replaced, until {@link #flashHolds} tells.
     * @param before {@link #burned()} before them
     */
    void burnUnsure(List<String> before, boolean savedBefore) {
        List<String> unsure = new ArrayList<>(burned);
        unsure.removeAll(before);
        burned.clear();
        burned.addAll(before);
        burned.addAll(unsure);
        while (burned.size() > MAX_BURNED) {
            burned.remove(0);
        }
        saved = savedBefore;
        surelyBurned = new ArrayList<>(before);
    }

    /** {@link #burnUnsure}, and no tune was read since. */
    boolean burnIsUnsure() {
        return surelyBurned != null;
    }

    /** The ECU came up with this VE after {@link #burnUnsure}: whatever became of the Burns, it is in flash. */
    void flashHolds(byte[][] ve) {
        burned.clear();
        burned.addAll(surelyBurned);
        surelyBurned = null;
        burned(ve);
    }

    /**
     * VE Autotune's own confirmed write outside a move (live tuning, an Apply without trims, Restore of the starting
     * VE) turned {@code before} into {@code after}: when {@code before} holds the trims, so does {@code after}, however
     * far the write moved the cells. The trim-free VE never does. Neither does a VE written on {@link #ownVe}.
     */
    void wrote(byte[][] before, byte[][] after) {
        if (ownVe != null && fits(after) && Arrays.deepEquals(before, ownVe)) {
            belongTo(after);
        } else if (madeVe != null && fits(after) && Arrays.deepEquals(before, madeVe)) {
            madeVe = copy(after);
        } else if (!moving && holdsTrims(before) && !Arrays.deepEquals(after, trimFreeVe) && fits(after)) {
            writtenVe = copy(after);
        }
    }

    @Nullable
    byte[][] writtenVe() {
        return writtenVe;
    }

    /** The trims this record tells of, its own or an earlier move's, that the ECU holds now; null for none. */
    @Nullable
    double[][][] back(double[][][] read) {
        if (VeTrimMove.back(flashTrims, read)) {
            return flashTrims;
        }
        return earlierTrims.stream().filter(earlier -> VeTrimMove.back(earlier, read)).findFirst().orElse(null);
    }

    /**
     * [tag:ve_restore_after_move] Restore starting VE, after a move that came after Start, gave the ECU {@code ve}, the
     * starting VE with the trims in: it holds them as the moved VE does, so its Burn has the ECU save the cleared trims,
     * and old ones that come back on it count twice. An unfinished move ends with it.
     * @param free the VE that gives the same fuel with {@link #flashTrims} on top
     * @return the record from now on: this one, or, where {@code ve} is the VE this one knows as trim-free (the session
     *         wrote just the trims), one that began at Start
     */
    VeTrimDebt restored(byte[][] ve, byte[][] free) {
        moving = false;
        if (!Arrays.deepEquals(ve, trimFreeVe)) {
            writtenVe = copy(ve);
            return this;
        }
        return startingWith(free, flashTrims, ve);
    }

    /**
     * [tag:ve_restore_after_move] A record as if the move had been made at Start: {@code trims} belong to {@code free} and
     * are in {@code holding}. It keeps the burned VEs and the other trims flash may hold.
     */
    VeTrimDebt startingWith(byte[][] free, double[][][] trims, byte[][] holding) {
        VeTrimDebt debt = new VeTrimDebt(free, trims, holding, null);
        debt.stamp(ecu, signature, tables);
        debt.copiedTo.addAll(copiedTo);
        Stream.concat(Collections.singleton(flashTrims).stream(), earlierTrims.stream())
            .filter(earlier -> earlier != trims).limit(MAX_EARLIER).forEach(debt.earlierTrims::add);
        debt.burned.addAll(burned);
        debt.saved = saved;
        return debt;
    }

    /**
     * [tag:ve_restore_after_move] Restore wrote {@code ve} for {@code trims}, which the ECU holds again. All the record
     * knows of the move stays: an Undo of Restore brings back a VE that holds the trims.
     * @param before the VE the ECU ran until then
     */
    void restoredFor(double[][][] trims, byte[][] ve, byte[][] before) {
        if (trims != flashTrims && !earlierTrims.contains(trims)) {
            earlierTrims.add(0, trims);
            while (earlierTrims.size() > MAX_EARLIER) {
                earlierTrims.remove(earlierTrims.size() - 1);
            }
        }
        if (holdsTrims(before)) {
            writtenVe = copy(before);
        }
        belongTo(ve);
        ownEarlier = trims != flashTrims;
    }

    /** [tag:ve_restore_after_move] Live tuning starts on {@code ve} with {@code trims}, which belong to it. */
    void startsOn(byte[][] ve, double[][][] trims) {
        belongTo(ve);
        ownEarlier &= !VeTrimMove.stored(flashTrims, trims);
    }

    /** [tag:ve_restore_after_move] The trims the ECU holds belong to this VE: the move is over. */
    void belongTo(byte[][] ve) {
        moving = false;
        ownVe = copy(ve);
        madeVe = ownVe;
    }

    /**
     * [tag:ve_restore_after_move] The working tune has this VE. An Undo of Restore ends {@link #madeVe}, a Redo brings
     * it back. A VE that is like neither, as after a hand edit of the whole table, comes from the one seen before it.
     * @param watched the tab saw every step since the last look; false when it was hidden, a tune was loaded or the
     *                console restarted
     */
    void sees(byte[][] ve, boolean watched) {
        if (ownVe == null || Arrays.deepEquals(ve, madeVe) || !fits(ve)) {
            return;
        }
        if (belongsTo(ve)) {
            belongTo(ve);
        } else {
            madeVe = watched && madeVe != null && !madeWithTrims(ve) ? copy(ve) : null;
        }
    }

    /** The VE is {@link #ownVe}, or has more of it than of a VE that holds the trims. */
    private boolean belongsTo(byte[][] ve) {
        return ownVe != null && fits(ve)
            && (Arrays.deepEquals(ve, ownVe) || !madeWithTrims(ve) && hasMostOf(ownVe, movedVe, ve, false));
    }

    /**
     * In the cells the move changed, the VE has more of the moved VE, or of the newest one with the trims in, than of
     * {@link #ownVe}. The other cells hold no trims, whatever a hand edit made of them. Where {@link #ownVe} is for the
     * trims of an earlier move, the VE from before the last move holds those as well ({@link #ownEarlier}).
     */
    private boolean madeWithTrims(byte[][] ve) {
        return hasMostOf(movedVe, ownVe, ve, true) || writtenVe != null && hasMostOf(writtenVe, ownVe, ve, true)
            || ownEarlier && hasMostOf(trimFreeVe, ownVe, ve, false);
    }

    /**
     * In more than half of the cells where the two sources differ, the VE has exactly the value of the first.
     * @param movedOnly only the cells the move changed count
     */
    private boolean hasMostOf(byte[][] source, byte[][] other, byte[][] ve, boolean movedOnly) {
        int differ = 0;
        int same = 0;
        for (int table = 0; table < ve.length; table++) {
            int size = cellSize(table);
            for (int at = 0; at + size <= ve[table].length; at += size) {
                long value = value(source[table], at, size);
                if (value != value(other[table], at, size) && (!movedOnly || moveChanged(table, at, size))) {
                    differ++;
                    same += value(ve[table], at, size) == value ? 1 : 0;
                }
            }
        }
        return same * 2 > differ;
    }

    /** The move changed this cell. */
    private boolean moveChanged(int table, int at, int size) {
        return value(movedVe[table], at, size) != value(trimFreeVe[table], at, size);
    }

    /** The newest VE holds the moved trims, and no VE that does was burned. */
    boolean unburned() {
        return burned.isEmpty() && madeVe == null;
    }

    /**
     * {@link #unburned}, while Burns are in doubt ({@link #burnUnsure}) as the VE that the ECU came up with tells.
     * @param flash that VE
     */
    boolean unburned(byte[][] flash) {
        return surelyBurned == null ? unburned() : !holdsTrims(flash) && madeVe == null;
    }

    /** The VE has the trim-free VE's layout. */
    private boolean fits(byte[][] ve) {
        if (ve.length != trimFreeVe.length) {
            return false;
        }
        for (int table = 0; table < ve.length; table++) {
            if (ve[table].length != trimFreeVe[table].length) {
                return false;
            }
        }
        return true;
    }

    private static byte[][] copy(byte[][] ve) {
        byte[][] copy = new byte[ve.length][];
        for (int table = 0; table < ve.length; table++) {
            copy[table] = ve[table].clone();
        }
        return copy;
    }

    /** A burned VE that contains the trims. */
    boolean containsTrims(byte[][] ve) {
        return burned.contains(digest(ve));
    }

    /**
     * The VE comes from the moved VE or the in-between one, not from the trim-free one: it holds trims. Later changes of
     * the moved cells keep it so; a hand edit of the trim-free VE does not. When no cell goes up, the in-between VE is
     * the trim-free one, which does not hold them. The VE VE Autotune last wrote on top of one that holds them
     * ({@link #wrote}) holds them too, and so does one that comes from it the same way.
     */
    boolean holdsTrims(byte[][] ve) {
        if (belongsTo(ve) || Arrays.deepEquals(ve, madeVe)) {
            return false;
        }
        return derivedFrom(ve, movedVe) || !Arrays.deepEquals(bridgeVe, trimFreeVe) && Arrays.deepEquals(ve, bridgeVe)
            || derivedFrom(ve, bridgeVe)
            || writtenVe != null && (Arrays.deepEquals(ve, writtenVe) || derivedFrom(ve, writtenVe));
    }

    /**
     * [tag:ve_restore_after_move] The moved trims in this VE that the ECU's flash may still hold, newest first; none
     * where the VE holds none.
     */
    List<double[][][]> heldBy(byte[][] ve) {
        List<double[][][]> held = new ArrayList<>();
        if (holdsTrims(ve)) {
            held.add(flashTrims);
            held.addAll(earlierTrims);
        }
        return held;
    }

    /**
     * In most cells where {@code source} differs from the trim-free VE, the VE is closer to the source value than to the
     * trim-free one and within twice the move from the source value: the moved value, or one live tuning or a hand edit
     * changed since. A VE from before the move, or another tune, is not, unless it fuels like the source there.
     */
    private boolean derivedFrom(byte[][] ve, byte[][] source) {
        int[] cells = cells(ve, source);
        return cells[2] * 2 > cells[0];
    }

    /** At least half of the cells the moved and the in-between VE change still hold their trim-free value. */
    private boolean fromTrimFree(byte[][] ve) {
        int[] moved = cells(ve, movedVe);
        int[] bridge = cells(ve, bridgeVe);
        return !Arrays.deepEquals(ve, bridgeVe) && moved[1] * 2 >= moved[0] && bridge[1] * 2 >= bridge[0];
    }

    /**
     * {cells where {@code source} differs from the trim-free VE, of them those where {@code ve} holds the trim-free
     * value, those where it comes from the source ({@link #derivedFrom})}; all zero when the layouts differ. With an
     * {@link #ownVe} only the cells the move changed count: the newest VE with the trims in may be one scaled by hand
     * before Restore, and the same scale on {@link #ownVe} gives its values everywhere else.
     */
    private int[] cells(byte[][] ve, byte[][] source) {
        int[] cells = new int[3];
        if (ve.length != trimFreeVe.length || ve.length != source.length) {
            return cells;
        }
        for (int table = 0; table < ve.length; table++) {
            if (ve[table].length != trimFreeVe[table].length || ve[table].length != source[table].length) {
                return new int[3];
            }
            int size = cellSize(table);
            for (int at = 0; at + size <= ve[table].length; at += size) {
                long free = value(trimFreeVe[table], at, size);
                long moved = value(source[table], at, size);
                long now = value(ve[table], at, size);
                if (moved != free && (ownVe == null || moveChanged(table, at, size))) {
                    cells[0]++;
                    if (now == free) {
                        cells[1]++;
                    } else if (Math.abs(now - moved) < Math.abs(now - free)
                            && Math.abs(now - moved) <= 2 * Math.abs(moved - free)) {
                        cells[2]++;
                    }
                }
            }
        }
        return cells;
    }

    /** Bytes per VE cell: the trims have the VE tables' shape ({@link VeApplyPlan} refuses others), else 1. */
    private int cellSize(int table) {
        int count = flashTrims[0].length * flashTrims[0][0].length;
        int bytes = trimFreeVe[table].length;
        return count > 0 && bytes >= count && bytes % count == 0 ? bytes / count : 1;
    }

    /** A cell as the ECU stores it: unsigned, little endian; for a positive float the bits order like the values. */
    private static long value(byte[] table, int at, int size) {
        long value = 0;
        for (int i = size - 1; i >= 0; i--) {
            value = value << 8 | table[at + i] & 0xFF;
        }
        return value;
    }

    /**
     * The VE is one this record knows: the trim-free one, the moved one, the in-between one, the one VE Autotune
     * last wrote ({@link #wrote}) or a burned one that contains the trims.
     */
    boolean knows(byte[][] ve) {
        return Arrays.deepEquals(ve, trimFreeVe) || Arrays.deepEquals(ve, movedVe) || Arrays.deepEquals(ve, bridgeVe)
            || writtenVe != null && Arrays.deepEquals(ve, writtenVe) || Arrays.deepEquals(ve, ownVe)
            || containsTrims(ve);
    }

    /**
     * @param ve the VE tables the ECU's RAM holds, in {@link #tables} order
     * @param trims the trims the ECU holds now, proven loaded
     */
    Check check(byte[][] ve, double[][][] trims) {
        // A power-up loads the last save, which may lag the trims read when they were moved.
        boolean back = VeTrimMove.stored(flashTrims, trims);
        boolean trimFree = Arrays.deepEquals(ve, trimFreeVe);
        if (back && containsTrims(ve)) {
            // A key cycle on a burned VE that contains them counts them twice, finished move or not.
            return Check.CLEAR;
        }
        boolean earlierBack = earlierTrims.stream().anyMatch(earlier -> VeTrimMove.stored(earlier, trims));
        boolean own = belongsTo(ve);
        if (own && (back || earlierBack)) {
            return Check.BELONG;
        }
        if (!back && earlierBack) {
            // Every VE this record knows comes from one that contains the earlier trims, but only a burned one that
            // contains its own holds them in every cell they raise, and is in flash, where the cleared trims are saved.
            return containsTrims(ve) ? Check.CLEAR : Check.UNKNOWN;
        }
        // [tag:ve_trim_move] Resumed only where the move's decision goes on: trims moved or strictly cleared.
        VeTrimMove.Trims move = VeTrimMove.trims(flashTrims, trims, true);
        if (moving && (move == VeTrimMove.Trims.CLEAR || move == VeTrimMove.Trims.MOVED && !trimFree)) {
            return Check.UNFINISHED;
        }
        if (move == VeTrimMove.Trims.CLEAR && trimFree && !Arrays.deepEquals(ve, movedVe)
                && !own && !VeTrimMove.nearZero(flashTrims)) {
            return Check.LOST;
        }
        if (!back) {
            return Check.NOT_BACK;
        }
        if (earlierBack) {
            // This move was made with earlier trims back on a VE that contains them: they do not belong there.
            return containsTrims(ve) ? Check.CLEAR : Check.UNKNOWN;
        }
        if (trimFree) {
            return Check.BELONG;
        }
        return burned.isEmpty() && fromTrimFree(ve) ? Check.NEVER_BURNED : Check.UNKNOWN;
    }

    /** The ECU holds the old trims and runs a VE without them. */
    static boolean belong(Check check) {
        return check == Check.BELONG || check == Check.NEVER_BURNED;
    }

    /**
     * After a check: trims that belong to the VE end a move. The record goes, unless it carries earlier trims or, on
     * {@link #ownVe}, a burned VE with the trims in, which the next key cycle brings back.
     */
    boolean settled(Check check) {
        if (!belong(check)) {
            return false;
        }
        moving = false;
        return earlierTrims.isEmpty() && (ownVe == null || burned.isEmpty());
    }

    /** Start or Apply finishes this move, or writes its VE again after it was undone. */
    static boolean resumes(Check check) {
        return check == Check.UNFINISHED || check == Check.LOST;
    }

    /** After a Burn of this VE, with the trims in the ECU's RAM known cleared, the ECU saves them. */
    boolean savesAfterBurn(byte[][] ve) {
        return !moving && holdsTrims(ve);
    }

    /** The move as the sequence runs it. */
    VeTrimMove.Plan plan(int[] offsets, int[] cellSizes) {
        return new VeTrimMove.Plan(trimFreeVe, bridgeVe, movedVe, flashTrims, offsets, cellSizes);
    }

    /** The record is about an ECU with this firmware and these VE tables. */
    boolean fits(@Nullable String signature, int[][] tables) {
        return this.signature != null && this.signature.equals(signature) && Arrays.deepEquals(this.tables, tables);
    }

    /**
     * [tag:ve_trim_debt_ecu] The ECU runs a VE that only this move, a Burn after it or VE Autotune's writes on it made,
     * or the VE from before a move that was not burned, without its trims. A copied tune looks the same, so this proves
     * less than the trims do ({@link #back}). A VE that is only near one of them proves nothing: live tuning takes
     * another ECU there from the same starting VE. Neither does the VE from before once the move was burned: the ECU
     * comes up with the burned one, and what runs without trims is a new ECU with the starting tune.
     * @param trims the trims the ECU keeps now; null while they are not known
     */
    boolean ranOn(byte[][] ve, @Nullable double[][][] trims) {
        if (!fits(ve)) {
            return false;
        }
        if (Arrays.deepEquals(ve, trimFreeVe) || Arrays.deepEquals(ve, ownVe)) {
            return trims != null && burned.isEmpty() && resumes(check(ve, trims));
        }
        int[] cellSizes = new int[ve.length];
        for (int table = 0; table < ve.length; table++) {
            cellSizes[table] = cellSize(table);
        }
        VeTrimMove.Ve kind = plan(new int[ve.length], cellSizes).kind(ve);
        return kind == VeTrimMove.Ve.TARGET || kind == VeTrimMove.Ve.BETWEEN || moving && kind == VeTrimMove.Ve.MIXED
            || containsTrims(ve) || writtenVe != null && Arrays.deepEquals(ve, writtenVe);
    }

    /**
     * [tag:ve_trim_debt_ecu] The move is done, a VE with the trims in was burned and the ECU was asked to save the
     * cleared trims: nothing waits on this record, so another one of the same ECU may take its place.
     */
    boolean owesNothing() {
        return !moving && saved && !burned.isEmpty();
    }

    static String digest(byte[][] ve) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            for (byte[] table : ve) {
                sha.update(ByteBuffer.allocate(4).putInt(table.length).array());
                sha.update(table);
            }
            StringBuilder text = new StringBuilder();
            for (byte b : sha.digest()) {
                text.append(String.format("%02x", b & 0xFF));
            }
            return text.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The record says which ECU, firmware and VE tables it is about. */
    boolean stamped() {
        return signature != null;
    }

    /** [tag:ve_trim_debt_ecu] Once, when the record is made: it never becomes another ECU's or firmware's. */
    void stamp(String ecu, @Nullable String signature, @Nullable int[][] tables) {
        this.ecu = ecu;
        this.signature = signature;
        this.tables = tables;
    }

    /** Saves the record for the ECU with this firmware and VE table layout. */
    void save(Node node, String signature, int[][] tables) {
        stamp(ecu, signature, tables);
        saveTo(node);
    }

    /** Saves a {@link #stamped} record. */
    void saveTo(Node node) {
        node.getConfig().clear();
        node.setProperty("version", VERSION);
        node.setProperty("signature", signature);
        StringBuilder layout = new StringBuilder();
        int size = 0;
        for (int[] table : tables) {
            layout.append(layout.length() == 0 ? "" : ",").append(table[0]).append(':').append(table[1]);
            size += table[1];
        }
        node.setProperty("tables", layout.toString());
        node.setProperty("trim_free_ve", encode(trimFreeVe, size));
        node.setProperty("moved_ve", encode(movedVe, size));
        node.setProperty("bridge_ve", encode(bridgeVe, size));
        if (writtenVe != null) {
            node.setProperty("written_ve", encode(writtenVe, size));
        }
        int banks = flashTrims.length;
        int rows = flashTrims[0].length;
        int cols = flashTrims[0][0].length;
        node.setProperty("trims_shape", banks + "x" + rows + "x" + cols);
        node.setProperty("flash_trims", encode(flashTrims, banks * rows * cols));
        if (!earlierTrims.isEmpty()) {
            List<String> sets = new ArrayList<>();
            for (double[][][] earlier : earlierTrims) {
                sets.add(encode(earlier, banks * rows * cols));
            }
            node.setProperty("earlier_trims", String.join(",", sets));
        }
        node.setProperty("burned", String.join(",", burned));
        node.setProperty("saved", saved);
        node.setProperty("moving", moving);
        if (ownVe != null) {
            node.setProperty("own_ve", encode(ownVe, size));
            node.setProperty("own_earlier", ownEarlier);
        }
        if (!copiedTo.isEmpty()) {
            node.setProperty("copied_to", String.join(",", copiedTo));
        }
    }

    private static String encode(double[][][] trims, int count) {
        ByteBuffer buffer = ByteBuffer.allocate(count * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (double[][] bank : trims) {
            for (double[] row : bank) {
                for (double trim : row) {
                    buffer.putFloat((float) trim);
                }
            }
        }
        return Base64.getEncoder().encodeToString(buffer.array());
    }

    /** The trims of an encoded set, or null when it does not fit the shape or a trim is not plausible. */
    @Nullable
    private static double[][][] decode(String text, int banks, int rows, int cols) {
        byte[] raw = Base64.getDecoder().decode(text.getBytes(StandardCharsets.US_ASCII));
        if (banks <= 0 || rows <= 0 || cols <= 0 || raw.length != banks * rows * cols * 4) {
            return null;
        }
        ByteBuffer buffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        double[][][] trims = new double[banks][rows][cols];
        for (double[][] bank : trims) {
            for (double[] row : bank) {
                for (int col = 0; col < cols; col++) {
                    row[col] = buffer.getFloat();
                    if (!(Math.abs(row[col]) <= VeLtftTrims.MAX_TRIM)) {
                        return null;
                    }
                }
            }
        }
        return trims;
    }

    private static String encode(byte[][] tables, int size) {
        ByteBuffer ve = ByteBuffer.allocate(size);
        for (byte[] table : tables) {
            ve.put(table);
        }
        return Base64.getEncoder().encodeToString(ve.array());
    }

    /** The tables of an encoded VE, or null when it does not fit the layout. */
    @Nullable
    private static byte[][] decode(String text, int[][] tables, int size) {
        byte[] ve = Base64.getDecoder().decode(text.getBytes(StandardCharsets.US_ASCII));
        if (ve.length != size) {
            return null;
        }
        byte[][] result = new byte[tables.length][];
        int at = 0;
        for (int i = 0; i < tables.length; i++) {
            result[i] = Arrays.copyOfRange(ve, at, at + tables[i][1]);
            at += tables[i][1];
        }
        return result;
    }

    static void clear(Node node) {
        node.getConfig().clear();
    }

    /** True when the node holds something that {@link #load} cannot read. */
    static boolean damaged(Node node) {
        return !node.getConfig().isEmpty() && load(node) == null;
    }

    /** The saved record, or null when there is none or it cannot be read. */
    @Nullable
    static VeTrimDebt load(Node node) {
        try {
            if (!VERSION.equals(node.getProperty("version", null))) {
                return null;
            }
            String signature = node.getProperty("signature", null);
            if (signature == null) {
                return null;
            }
            String[] parts = node.getProperty("tables").split(",");
            int[][] tables = new int[parts.length][];
            int size = 0;
            for (int i = 0; i < parts.length; i++) {
                String[] pair = parts[i].split(":");
                tables[i] = new int[]{Integer.parseInt(pair[0]), Integer.parseInt(pair[1])};
                if (tables[i][0] < 0 || tables[i][1] <= 0) {
                    return null;
                }
                size += tables[i][1];
            }
            byte[][] trimFree = decode(node.getProperty("trim_free_ve"), tables, size);
            byte[][] moved = decode(node.getProperty("moved_ve"), tables, size);
            String bridgeText = node.getProperty("bridge_ve", null);
            byte[][] bridge = bridgeText == null ? null : decode(bridgeText, tables, size);
            if (trimFree == null || moved == null || bridgeText != null && bridge == null) {
                return null;
            }
            String[] shape = node.getProperty("trims_shape").split("x");
            int banks = Integer.parseInt(shape[0]);
            int rows = Integer.parseInt(shape[1]);
            int cols = Integer.parseInt(shape[2]);
            double[][][] trims = decode(node.getProperty("flash_trims"), banks, rows, cols);
            if (trims == null) {
                return null;
            }
            VeTrimDebt debt = new VeTrimDebt(trimFree, trims, moved, bridge);
            String writtenText = node.getProperty("written_ve", null);
            if (writtenText != null) {
                debt.writtenVe = decode(writtenText, tables, size);
                if (debt.writtenVe == null) {
                    return null;
                }
            }
            String earlierText = node.getProperty("earlier_trims", null);
            for (String set : earlierText == null ? new String[0] : earlierText.split(",")) {
                double[][][] earlier = decode(set, banks, rows, cols);
                if (earlier == null || debt.earlierTrims.size() == MAX_EARLIER) {
                    return null;
                }
                debt.earlierTrims.add(earlier);
            }
            debt.signature = signature;
            debt.tables = tables;
            String burned = node.getProperty("burned");
            for (String digest : burned.isEmpty() ? new String[0] : burned.split(",")) {
                if (!digest.matches("[0-9a-f]{64}")) {
                    return null;
                }
                debt.burned.add(digest);
            }
            while (debt.burned.size() > MAX_BURNED) {
                debt.burned.remove(0);
            }
            debt.saved = node.getBoolProperty("saved");
            debt.moving = node.getBoolProperty("moving");
            String ownText = node.getProperty("own_ve", null);
            if (ownText != null) {
                debt.ownVe = decode(ownText, tables, size);
                if (debt.ownVe == null) {
                    return null;
                }
                debt.ownEarlier = node.getBoolProperty("own_earlier", false);
            }
            String copied = node.getProperty("copied_to", null);
            if (copied != null) {
                debt.copiedTo.addAll(Arrays.asList(copied.split(",")));
            }
            return debt;
        } catch (RuntimeException e) {
            return null;
        }
    }
}
