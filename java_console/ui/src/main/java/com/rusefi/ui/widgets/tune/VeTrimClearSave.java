package com.rusefi.ui.widgets.tune;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;

/**
 * [tag:ve_trim_clear_save_owed] The ECU's save of its trims that the clears of {@link VeTrimClear} owe: from the first
 * 0 that may have gone out until the ECU took a save command sent after the last one. While the ECU's RAM holds the
 * zeros and its flash the old trims, live tuning may lower the VE of a cell whose minus trim was right; with that VE
 * burned, the next key cycle brings the old trim back on top of it, and the cylinder runs lean by the whole trim. Old
 * trims on the old VE are safe, and so are zeros on either VE, so the save goes before the burn.
 * <p>
 * Every way a clear can end leaves the save owed: a failed or late read-back, Stop, a pause, an engine stop, the
 * setting switched off, a lost link. It outlives the clear and the session, and goes out as soon as the link is free,
 * live or not, in Manual write mode too: it changes no tune. It never holds back a VE write. An ECU that does not
 * answer is asked again, each time after twice as long, up to {@link #MAX_RETRY_SECONDS}.
 * <p>
 * [tag:ve_trim_load] A save sent while the ECU may not have loaded its stored trims would wipe them. So it goes out only
 * on the power-up the zeros were written on (the same connection, and no restart seen on it); on any other the trims
 * are read first, and only a proven load counts ({@link VeApplySequence.Ecu#trimsLoadProven}). Where that read still
 * shows the zeros they are in the ECU's RAM or already saved, and the save goes out. Where the old trims are back there
 * is nothing left to save, and {@link #note} says so if the VE in flash was changed meanwhile.
 */
final class VeTrimClearSave {
    /** A command the ECU has not answered by then counts as not taken; an answer that comes later still counts. */
    static final double NO_ANSWER_SECONDS = 3.5;
    /** After the first try the ECU did not answer; twice as long after each further one. */
    static final double RETRY_SECONDS = 5;
    static final double MAX_RETRY_SECONDS = 60;
    /** The save normally follows the last 0 within a second: {@link #note} says nothing of it that long. */
    static final double NOTE_AFTER_SECONDS = 1;

    /** Asked fresh before each step. */
    interface Facts {
        /** Fresh live data of this connection says that the ECU does not load its stored trims now. */
        default boolean ready() {
            return true;
        }

        /** No VE write goes first, and nothing else works with the trims. */
        default boolean free() {
            return true;
        }

        /** [tag:ve_trim_move] Trims were moved into a VE that is not burned yet: the save follows that burn. */
        default boolean afterBurn() {
            return false;
        }

        /** A clear runs: it sends the save itself. */
        default boolean clearRuns() {
            return false;
        }

        /** How often the ECU was seen to restart ({@link VeLtftTrims.Proof#restarts}). */
        default int restarts() {
            return 0;
        }

        /** The operator lets live tuning clear old trims: it clears the ones that came back. */
        default boolean clears() {
            return true;
        }

        /** A session runs: the button reads Stop, so no text says to press Start. */
        default boolean live() {
            return false;
        }

        /** For the read after a restart or a reconnect, asked on the link's thread. */
        default BooleanSupplier giveWay() {
            return () -> false;
        }
    }

    /** A 0 that may have gone out and is not saved. */
    final class Zero {
        private final VeTrimClear.Record clear;
        private final VeLeanRescue.Cell cell;
        private final long number;
        private final double askedAt;
        /** The power-up it was written on. */
        @Nullable
        private Object connection;
        private int restarts;
        /** Not known yet whether it went out. */
        private boolean open = true;

        private Zero(VeTrimClear.Record clear, VeLeanRescue.Cell cell) {
            this.clear = clear;
            this.cell = cell;
            number = ++count;
            askedAt = clock.getAsDouble();
            connection = ecu.connection();
            restarts = facts.restarts();
        }

        /** What the ECU said to it; null when it was not sent after all. */
        void answered(@Nullable Boolean ok) {
            open = false;
            if (ok == null) {
                owed.remove(this);
            }
        }

        private boolean here() {
            return connection == ecu.connection() && restarts == facts.restarts();
        }

        private boolean sameRun(Zero other) {
            return connection == other.connection && restarts == other.restarts;
        }
    }

    private final VeApplySequence.Ecu ecu;
    private final DoubleSupplier clock;
    private final Facts facts;
    private final List<Zero> owed = new ArrayList<>();
    /** The zeros asked for so far; a save covers those up to its own count. */
    private long count;
    /** The newest save command, and whether its answer is still to come. */
    private int sends;
    private boolean waiting;
    private double sentAt;
    private int fails;
    private double nextTry = Double.NEGATIVE_INFINITY;
    private int looks;
    private boolean looking;
    private double lookedAt;
    private double nextLook = Double.NEGATIVE_INFINITY;
    /** Since when no clear runs while the save is owed. */
    private double owedAlone = Double.NaN;
    /** The VE in the ECU's flash was changed while the save was owed. */
    private boolean burnedWithout;
    /** The zeros whose old trims came back on such a VE. */
    private final List<Zero> back = new ArrayList<>();

    VeTrimClearSave(VeApplySequence.Ecu ecu, DoubleSupplier clock, Facts facts) {
        this.ecu = ecu;
        this.clock = clock;
        this.facts = facts;
    }

    /** A 0 is about to go to the link: from now on the save is owed, unless it was not sent after all. */
    Zero asked(VeTrimClear.Record clear, VeLeanRescue.Cell cell) {
        Zero zero = new Zero(clear, cell);
        owed.add(zero);
        return zero;
    }

    /** The read-back of this clear: a cell that holds its old trim has nothing to save. */
    void readBack(VeTrimClear.Record clear, double[][] trims) {
        owed.removeIf(zero -> zero.clear == clear
            && Math.abs(trims[zero.cell.row][zero.cell.col] - zero.cell.old) < 1e-6);
    }

    boolean owes() {
        return !owed.isEmpty();
    }

    /** No save is on its way, and one may go out as far as the ECU and the link are concerned. */
    boolean maySend() {
        return !waiting && ecu.connection() != null && facts.ready() && facts.free() && !facts.afterBurn();
    }

    /** {@link Facts#afterBurn}. */
    boolean afterBurn() {
        return facts.afterBurn();
    }

    /** The zeros asked for so far, for a save someone else sends; {@link #saved} once the ECU took it. */
    long count() {
        return count;
    }

    /** Sends the save now. */
    void send(Consumer<Boolean> told) {
        int id = ++sends;
        long covers = count;
        Object connection = ecu.connection();
        int restarts = facts.restarts();
        waiting = true;
        sentAt = clock.getAsDouble();
        owed.forEach(zero -> zero.clear.saveSent = true);
        ecu.saveTrims(ok -> {
            // Also an answer that comes after the next try went out: the ECU took a save after those zeros.
            boolean newest = waiting && id == sends;
            if (newest) {
                waiting = false;
            }
            if (Boolean.TRUE.equals(ok)) {
                saved(covers, connection, restarts);
            } else if (newest) {
                failed();
            }
            told.accept(ok);
        });
    }

    /** The ECU took a save sent on this connection when {@link #count} was {@code covers}. */
    void saved(long covers, @Nullable Object connection, int restarts) {
        List<Zero> done = new ArrayList<>();
        for (Zero zero : owed) {
            if (zero.number <= covers && zero.connection == connection && zero.restarts == restarts) {
                done.add(zero);
            }
        }
        owed.removeAll(done);
        for (Zero zero : done) {
            if (owed.stream().noneMatch(other -> other.clear == zero.clear)) {
                zero.clear.saveSent = true;
                zero.clear.saved = true;
            }
        }
        settled();
    }

    private void settled() {
        if (owed.isEmpty()) {
            fails = 0;
            nextTry = Double.NEGATIVE_INFINITY;
            owedAlone = Double.NaN;
            burnedWithout = false;
        }
    }

    private void failed() {
        nextTry = clock.getAsDouble() + Math.min(MAX_RETRY_SECONDS, RETRY_SECONDS * Math.pow(2, Math.min(fails, 10)));
        fails++;
    }

    /** A burn waits for the save, so the next try does not. */
    void hurry() {
        nextTry = Double.NEGATIVE_INFINITY;
        nextLook = Double.NEGATIVE_INFINITY;
    }

    /** The tab closes: one last try, also ahead of the link's other work. */
    void last() {
        if (owes() && !waiting && ecu.connection() != null && facts.ready() && !facts.afterBurn() && allHere()) {
            send(ok -> { });
        }
    }

    /** The VE in the ECU's flash is another one from now on. */
    void burned() {
        burnedWithout |= owes();
    }

    /**
     * A new session, which clears trims that came back itself where the operator lets it.
     * @param sameFirmware the ECU has the firmware of the one the zeros went to; else they are another ECU's
     */
    void sessionStarts(boolean sameFirmware) {
        if (!sameFirmware || facts.clears()) {
            back.clear();
        }
        if (!sameFirmware) {
            owed.clear();
            settled();
        }
    }

    /** Sends the save once it may go out, and gives up waiting for an answer that does not come. */
    void tick() {
        double now = clock.getAsDouble();
        for (Zero zero : owed) {
            // It may have reached the ECU.
            zero.open &= now - zero.askedAt <= VeTrimClear.CELL_NO_ANSWER_SECONDS;
        }
        if (waiting && now - sentAt > NO_ANSWER_SECONDS) {
            waiting = false;
            failed();
        }
        if (looking && now - lookedAt > VeTrimClear.NO_ANSWER_SECONDS) {
            looking = false;
            looks++;
        }
        if (!owes()) {
            settled();
            return;
        }
        if (facts.clearRuns()) {
            owedAlone = Double.NaN;
            return;
        }
        if (Double.isNaN(owedAlone)) {
            owedAlone = now;
        }
        if (!maySend() || owed.stream().anyMatch(zero -> zero.open)) {
            return;
        }
        if (!allHere()) {
            look(now);
        }
        if (owes() && allHere() && now >= nextTry) {
            send(ok -> { });
        }
    }

    private boolean allHere() {
        return owed.stream().allMatch(Zero::here);
    }

    /** Reads the trims of an ECU that is back on another connection, or that restarted, and decides what is owed. */
    private void look(double now) {
        if (looking || now < nextLook) {
            return;
        }
        looking = true;
        lookedAt = now;
        int id = ++looks;
        Object connection = ecu.connection();
        int restarts = facts.restarts();
        ecu.readTrims(read -> {
            if (id != looks) {
                return;
            }
            looking = false;
            if (read == VeApplySequence.Ecu.GAVE_WAY) {
                return;
            }
            if (read == null || connection != ecu.connection() || restarts != facts.restarts()
                    || !ecu.trimsLoadProven(read)) {
                nextLook = clock.getAsDouble() + RETRY_SECONDS;
                return;
            }
            while (!allHere()) {
                decide(read);
            }
            settled();
        }, facts.giveWay());
    }

    /**
     * For the zeros of one power-up before this one. The ECU learns only where the engine runs, so most of them still
     * show where it did not restart; after a restart most show the trims its flash holds.
     */
    private void decide(double[][][] read) {
        Zero first = owed.stream().filter(zero -> !zero.here()).findFirst().get();
        List<Zero> run = new ArrayList<>();
        for (Zero zero : owed) {
            if (zero.sameRun(first)) {
                run.add(zero);
            }
        }
        if (mostClear(run, read)) {
            for (Zero zero : run) {
                zero.connection = ecu.connection();
                zero.restarts = facts.restarts();
            }
            hurry();
            return;
        }
        owed.removeAll(run);
        run.forEach(zero -> zero.clear.lost = true);
        if (burnedWithout) {
            back.addAll(run);
        }
    }

    /** The trims were read, whoever asked: old ones that came back may be gone again. */
    void trimsRead(double[][][] read) {
        if (mostClear(back, read)) {
            back.clear();
        }
    }

    private static boolean mostClear(List<Zero> zeros, double[][][] read) {
        int clear = 0;
        for (Zero zero : zeros) {
            clear += value(read, zero) >= VeLeanRescue.CLEAR_BELOW ? 1 : 0;
        }
        return clear * 2 >= zeros.size();
    }

    private static double value(double[][][] read, Zero zero) {
        int bank = zero.clear.bank - 1;
        return bank < read.length && zero.cell.row < read[bank].length && zero.cell.col < read[bank][zero.cell.row].length
            ? read[bank][zero.cell.row][zero.cell.col] : Double.NaN;
    }

    static final String NOT_YET = "The cleared ECU trims are not saved yet: leave the ignition on.";
    static final String NOT_SAVED = "The ECU has not confirmed that it saved the cleared trims. Leave the ignition on: the "
        + "tab asks again by itself.";
    /** After {@link #NOT_SAVED} once the VE was burned without it. */
    static final String IF_SWITCHED_OFF = " If you must switch off, stay off high load afterwards: the old trims may be "
        + "back, and the engine can run up to %s lean with them.";
    static final String CAME_BACK = "The ECU restarted before it saved the cleared trims: the old ones are back, and the "
        + "engine can run up to %s lean with them. ";
    /** After {@link #CAME_BACK}, by {@link Facts#clears}; the last two while a session runs ({@link Facts#live}). */
    static final String START_CLEARS = "Stay off high load and press Start: live tuning clears them again where a "
        + "cylinder reads lean.";
    static final String SWITCH_ON = "Stay off high load, switch on \"" + VeSettingsSection.RESCUE_TEXT
        + "\" and press Start.";
    static final String LIVE_CLEARS = "Stay off high load: live tuning clears them again where a cylinder reads lean.";
    static final String LIVE_SWITCH_ON = "Stay off high load and switch on \"" + VeSettingsSection.RESCUE_TEXT + "\".";

    /** What the tab says of a save that is late, or of old trims that came back; null for nothing. */
    @Nullable
    String note() {
        if (owes() && (fails > 0 || clock.getAsDouble() - owedAlone > NOTE_AFTER_SECONDS)) {
            if (burnedWithout) {
                return NOT_SAVED + String.format(Locale.ROOT, IF_SWITCHED_OFF, lean(owed));
            }
            return fails > 0 ? NOT_SAVED : NOT_YET;
        }
        return back.isEmpty() ? null : String.format(Locale.ROOT, CAME_BACK, lean(back))
            + (facts.live() ? facts.clears() ? LIVE_CLEARS : LIVE_SWITCH_ON : facts.clears() ? START_CLEARS : SWITCH_ON);
    }

    /** How lean the largest of the old trims makes a cylinder whose VE is right. */
    private static String lean(List<Zero> zeros) {
        double largest = 0;
        for (Zero zero : zeros) {
            largest = Math.min(largest, zero.cell.old);
        }
        return Math.round((1 / (1 + largest) - 1) * 100) + " %";
    }
}
