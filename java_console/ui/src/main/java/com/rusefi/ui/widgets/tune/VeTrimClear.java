package com.rusefi.ui.widgets.tune;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;

/**
 * [tag:ve_lean_rescue] Carries out the rich-only trim clear that {@link VeLeanRescue} decides, for one live session, on
 * one thread (the EDT in the console): read that table's trims; set every cell of the plan to exactly 0 in the ECU's
 * RAM, one request per cell, in the plan's order ({@link VeLeanRescue#plan}: the square at the point first); read them
 * back; send the ECU's own save command once. It never writes a VE, a positive value or any value but 0, and never a
 * cell the read did not show negative. It plans nothing unless the read is proven to be the trims the ECU keeps, or
 * the engine has run, on this connection ({@link VeApplySequence.Ecu#trimsLoadProven}): stored trims that land later could make a planned cell
 * positive.
 * <p>
 * Adding fuel through VE writes never waits for any of this: a step goes out only while no VE upload waits
 * ({@link Facts#uploadWaits}), and the trim read gives way between its pieces. Once an upload waits, no further cell is
 * written; the read-back and the save wait for the link, at most {@link #STEP_WAIT_SECONDS}. A step goes out only while
 * its facts hold, asked fresh before each: the setting on and live tuning writing, the engine running (not for the
 * read-back), the run of the ECU it began on ([tag:ve_same_run]). While the tune learns trims, a cell gets its 0 only
 * while the read it was planned from is fresh enough ({@link #fresh}) that the ECU's own learning cannot have raised
 * the cell to 0 or above. A cell write still waiting on the link is decided again on the link's thread right before it
 * goes out ({@link VeApplySequence.Ecu#zeroTrimCell}): it is not sent after Stop or the setting going off
 * ({@link #stop}, called at once), once the newest frame does not show the engine running
 * ({@link Facts#runningOnLink}), once the read is too old for it, or once the console may not write or that run of
 * the ECU is over. A lost link, a restart of the ECU, Stop or an engine stop ends the clear where it is, and no cell
 * is written later; the next decision reads afresh. As long as the ECU runs on, every such state only adds fuel. Its
 * flash still holds the old trims, so the save stays owed however the clear ended ([tag:ve_trim_clear_save_owed],
 * {@link VeTrimClearSave}).
 * Read-back decides cell by cell: at or above
 * {@link VeLeanRescue#CLEAR_BELOW} is cleared (the ECU's own learning may have moved it); a written cell that still
 * holds its old value shows that the ECU does not take trim writes, and the rescue is off until the next Start. The
 * only memory that decides anything is the cool-down (when each table's last clear began) and that "off"; the
 * records of the clears are kept for Details and decide nothing.
 * <p>
 * [tag:ve_trim_clear_loop_off] A clear that began on {@link VeLeanRescue#triggersLoopOff} counts on the ECU learning
 * nothing from before its read until after its last cell write: the firmware leaves every trim as it is while closed
 * loop does not correct (long_term_fuel_trim.cpp {@code learn}). If it could learn in between, a planned cell may have
 * grown above 0 within milliseconds (the short-term trim comes back at its old value, up to +25 %), and its 0 would
 * take fuel out. The newest frame alone cannot rule that out, as closed loop may come back after it. So each cell write
 * needs both, on this thread and again on the link's thread right before it goes out: the time until which the ECU
 * cannot learn, as known when the read was asked for ({@link Facts#learnsNothingUntil}) and never moved later during the
 * clear; and no frame since then that shows anything but closed loop held off, nor a gap ({@link #MAX_FRAME_GAP}), up to
 * the newest one ({@link Facts#learnsNothingOnLink}). The read's age does not matter then. Where one of them fails no
 * further cell is written, and the next decision reads afresh.
 */
final class VeTrimClear {
    /** The read-back and the save wait at most this long for the link. */
    static final double STEP_WAIT_SECONDS = 5;
    /** A read or the save the ECU never answers ends the clear after this long. */
    static final double NO_ANSWER_SECONDS = 10;
    /** A cell write the ECU does not answer within this long ends the writing; the read-back decides. */
    static final double CELL_NO_ANSWER_SECONDS = 1;
    /** While the tune learns trims, a cell gets its 0 only from a read asked for at most this long ago. */
    static final double MAX_READ_AGE = 0.5;
    /**
     * While the ECU learns trims, how fast it can raise one: toward its short-term trim, which the firmware clamps to
     * at most +25 % (MAX_ADJ in closed_loop_fuel_cell.cpp), with a time constant of at least 1 s (getIntegratorGain
     * in long_term_fuel_trim.cpp).
     */
    static final double MAX_CORRECTION = 0.25;
    static final double LEARN_TIME_CONSTANT = 1;
    /**
     * While the tune learns trims, the time a cell write may take from the last check of its read's age, on the link's
     * thread, to the ECU's RAM: a write goes out only while the read stays fresh for this long after.
     */
    static final double LINK_SLACK = 0.15;
    /**
     * [tag:ve_trim_clear_loop_off] In a clear with closed loop held off, two frames further apart than this are a gap:
     * as long as live data counts as fresh. Longer than {@link VeLeanRescue#MAX_FRAME_GAP}: the trim read and the cell
     * writes use the link between two polls, and a slow link needs about a second for the read alone.
     */
    static final double MAX_FRAME_GAP = LiveChannelFeed.STALE_MILLIS / 1000.0;

    /** The facts each step is decided from, asked fresh. */
    interface Facts {
        /** The setting is on and live tuning writes, and closed loop is not held off for the session. */
        boolean on();

        /** [tag:ve_trim_clear_loop_off] The setting is on and live tuning writes, also while closed loop is held off. */
        default boolean onLoopOff() {
            return false;
        }

        /**
         * [tag:ve_trim_clear_loop_off] Until when, on the session's clock, the ECU learns no trim whatever happens, as
         * known now: the end of the suspend that a write it took is known to hold, or infinity while closed loop is off
         * in the tune it runs. NaN where nothing says so.
         */
        default double learnsNothingUntil() {
            return Double.NaN;
        }

        /**
         * [tag:ve_trim_clear_loop_off] Asked on the link's thread right before a cell write goes out, besides
         * {@link #runningOnLink}: the newest frame is not older than {@link #MAX_FRAME_GAP}, and the tune in the ECU's
         * RAM still has the settings that {@code until} counts on.
         * @param until what {@link #learnsNothingUntil} said when the read was asked for
         */
        default boolean learnsNothingOnLink(double until) {
            return false;
        }

        /** Fresh live data shows the engine running. */
        boolean running();

        /** The ECU learns trims with this tune: a trim can rise between the read and the write. */
        boolean learns();

        /** A VE upload is on its way or a richer write is due: it goes first. Asked on this thread. */
        boolean uploadWaits();

        /**
         * Asked on the link's thread right before a cell write goes out: the newest frame is fresh and shows the
         * engine running.
         */
        boolean runningOnLink();

        /** The console may change the ECU now; not while a remote owner holds the link. */
        default boolean editsAllowed() {
            return true;
        }

        /** {@link #uploadWaits} for a read on the link, asked between its pieces on the link's thread. */
        default java.util.function.BooleanSupplier giveWay() {
            return this::uploadWaits;
        }
    }

    enum Step {
        IDLE, READING, WRITING, CHECKING, SAVING
    }

    /** What one clear did, for the line and Details. */
    static final class Record {
        final int table;
        /** The trims' bank, counted from 1. */
        final int bank;
        final String cylinder;
        /** When it began, on the wall clock, for Details. */
        final long wallMillis;
        /** The short-term trim the ECU added, as a fraction, and where (table axis units). */
        final double stft;
        final double rpm;
        final double load;
        final String loadUnit;
        /**
         * [tag:ve_trim_clear_loop_off] How lean the cylinder read when it began with closed loop held off, as a fraction;
         * NaN for a clear that began on the short-term trim.
         */
        final double lean;
        /** The cells to clear, the most negative first. */
        final List<VeLeanRescue.Cell> planned = new ArrayList<>();
        /** The first cells of the plan whose write went out (acknowledged, refused or not answered). */
        int sent;
        /** Of those, the ECU acknowledged this many. */
        int written;
        /** The one whose answer never came, or -1. */
        int unanswered = -1;
        int cleared;
        boolean checked;
        /** The trims were read after it ended ({@link VeTrimClear#trimsRead}). */
        private boolean readSince;
        boolean refused;
        boolean saveSent;
        @Nullable
        Boolean saved;
        /** [tag:ve_trim_clear_save_owed] The ECU restarted before the save, and its old trims are back. */
        boolean lost;
        /** Why it ended before its last step, or null. */
        @Nullable
        String ended;

        Record(int table, int bank, String cylinder, long wallMillis, double stft, double rpm, double load,
               String loadUnit) {
            this(table, bank, cylinder, wallMillis, stft, rpm, load, loadUnit, Double.NaN);
        }

        Record(int table, int bank, String cylinder, long wallMillis, double stft, double rpm, double load,
               String loadUnit, double lean) {
            this.lean = lean;
            this.table = table;
            this.bank = bank;
            this.cylinder = cylinder;
            this.wallMillis = wallMillis;
            this.stft = stft;
            this.rpm = rpm;
            this.load = load;
            this.loadUnit = loadUnit;
        }

        /** The cell's 0 went out. */
        boolean sent(int row, int col) {
            for (int i = 0; i < sent; i++) {
                VeLeanRescue.Cell cell = planned.get(i);
                if (cell.row == row && cell.col == col) {
                    return true;
                }
            }
            return false;
        }

        /**
         * A 0 went out and the trims were not read since: the read-back failed, or Stop, a pause or a lost link came
         * before it. Whether the ECU took it is not known.
         */
        boolean unread() {
            return sent > 0 && !checked && !readSince;
        }

        /** It began with closed loop held off ({@link VeLeanRescue#triggersLoopOff}). */
        boolean loopOff() {
            return !Double.isNaN(lean);
        }

        /** The most negative trim of the cells sent, as a fraction. */
        double largest() {
            double largest = 0;
            for (int i = 0; i < sent && i < planned.size(); i++) {
                largest = Math.min(largest, planned.get(i).old);
            }
            return largest;
        }
    }

    private final VeApplySequence.Ecu ecu;
    private final Facts facts;
    private final DoubleSupplier clock;
    private final java.util.function.LongSupplier wallClock;
    /** Each read-back, with when it was asked for: the session counts it as a trim read. */
    private final ReadBack readBack;
    /** A clear that planned cells ended. */
    private final Consumer<Record> done;
    /** [tag:ve_trim_clear_save_owed] The save owed, which outlives this session. */
    private final VeTrimClearSave save;
    private final List<Record> records = new ArrayList<>();
    private final double[] lastBegun;
    @Nullable
    private String off;
    /** The newest read of a clear gave no trims, or none to clear: no fuel comes from a clear until one does. */
    private boolean nothingRead;
    private Step step = Step.IDLE;
    /** Counts requests, so that only the newest answer counts. */
    private int request;
    /** The cell write that may still go out on the link; 0 for none. Read on the link's thread. */
    private volatile int mayGo;
    /** A request is out and not answered. */
    private boolean waiting;
    private double askedAt = Double.NaN;
    private double dueAt = Double.NaN;
    /** When the read the plan comes from was asked for. */
    private double readAt = Double.NaN;
    /** [tag:ve_trim_clear_loop_off] {@link Facts#learnsNothingUntil} when that read was asked for. */
    private double learnsNothingUntil = Double.NaN;
    /** [tag:ve_trim_clear_loop_off] The frames of a clear with closed loop held off, and their breaks before the read. */
    @Nullable
    private VeLeanRescue frames;
    private int breaksBefore;
    /** [tag:ve_same_run] The run of the ECU the clear began on: every step of it is for that one alone. */
    @Nullable
    private Object connection;
    private int restarts;
    @Nullable
    private Record record;
    private int next;

    /** The session counts the read-back as a fresh trim read. */
    interface ReadBack {
        void read(double[][][] trims, double requestedAt);
    }

    /**
     * @param clock the live session's clock; also read on the link's thread
     * @param wallClock milliseconds of the wall clock, for the time Details shows
     */
    VeTrimClear(VeApplySequence.Ecu ecu, int tables, Facts facts, DoubleSupplier clock,
                java.util.function.LongSupplier wallClock, ReadBack readBack, Consumer<Record> done) {
        this(ecu, tables, facts, clock, wallClock, readBack, done,
            new VeTrimClearSave(ecu, clock, new VeTrimClearSave.Facts() {
            }));
    }

    /** @param save the save its zeros owe the ECU, also after this session */
    VeTrimClear(VeApplySequence.Ecu ecu, int tables, Facts facts, DoubleSupplier clock,
                java.util.function.LongSupplier wallClock, ReadBack readBack, Consumer<Record> done,
                VeTrimClearSave save) {
        this.save = save;
        this.ecu = ecu;
        this.facts = facts;
        this.clock = clock;
        this.wallClock = wallClock;
        this.readBack = readBack;
        this.done = done;
        lastBegun = new double[tables];
        java.util.Arrays.fill(lastBegun, Double.NEGATIVE_INFINITY);
    }

    boolean busy() {
        return step != Step.IDLE;
    }

    /**
     * [tag:ve_keep_armed] A clear runs that a keep-armed write waits for. Not one that counts on closed loop held off:
     * the suspend holds it off, so that write goes on.
     */
    boolean holdsLink() {
        return busy() && !(record != null && record.loopOff());
    }

    Step step() {
        return step;
    }

    /**
     * [tag:ve_trim_clear_loop_off] A clear may begin now as soon as the frames call for one: the setting is on, live
     * tuning writes, the ECU takes trim writes, the last clear read trims to clear, and either closed loop shows an old
     * trim up or it is held off and known to stay so.
     */
    boolean ready() {
        return !stuck() && (facts.on() || loopOffReady());
    }

    /** The ECU refused a trim write, or the last clear read no trims to clear. */
    boolean stuck() {
        return off != null || nothingRead;
    }

    private boolean loopOffReady() {
        // NaN compares false: nothing says that the ECU learns nothing.
        return facts.onLoopOff() && now() <= facts.learnsNothingUntil();
    }

    /** Why no clear runs until the next Start, or null. */
    @Nullable
    String off() {
        return off;
    }

    /** The clears of this session that planned cells, oldest first. */
    List<Record> records() {
        return Collections.unmodifiableList(records);
    }

    /** A clear of this session sent a 0 for the table's cell; whether the ECU took it is not said. */
    boolean sent(int table, int row, int col) {
        return records.stream().anyMatch(clear -> clear.table == table && clear.sent(row, col));
    }

    /** The trims were read, whoever asked: they show what every clear that has ended did. */
    void trimsRead() {
        for (Record clear : records) {
            clear.readSince |= clear != record;
        }
    }

    /** {@link Record#unread} for any clear of the session: the trims read last may be from before it. */
    boolean unread() {
        return records.stream().anyMatch(Record::unread);
    }

    /** {@link Record#unread} for a clear that sent a 0 for the table's cell: its trim is not known. */
    boolean unread(int table, int row, int col) {
        return records.stream().anyMatch(clear -> clear.table == table && clear.unread() && clear.sent(row, col));
    }

    /** When the table's last clear began, on the samples' clock; negative infinity before any. */
    double lastBegun(int table) {
        return lastBegun[table];
    }

    private double now() {
        return clock.getAsDouble();
    }

    /**
     * How old the read a cell that held {@code old} was planned from may be when its 0 is sent. Without trim learning
     * the ECU cannot move a trim: any age. While it learns: at most {@link #MAX_READ_AGE}, and young enough that its
     * learning at the fastest rate the firmware allows cannot have raised the cell to 0 by {@link #LINK_SLACK} later.
     */
    static double maxReadAge(double old, boolean learns) {
        if (!learns) {
            return Double.POSITIVE_INFINITY;
        }
        return Math.min(MAX_READ_AGE, LEARN_TIME_CONSTANT * -old / (MAX_CORRECTION - old)) - LINK_SLACK;
    }

    /** Whether a cell that held {@code old} when read may still get its 0 from a read this old ({@link #maxReadAge}). */
    static boolean fresh(double old, double readAge, boolean learns) {
        return readAge <= maxReadAge(old, learns);
    }

    /**
     * Begins a clear of the first table whose frames call for one ({@link VeLeanRescue#triggers}, or
     * {@link VeLeanRescue#triggersLoopOff} while the ECU learns nothing), unless a clear runs, the rescue is off, the
     * setting is off or a VE upload waits.
     * @param writable whether live tuning writes the table
     * @return whether one began
     */
    boolean maybeBegin(VeLeanRescue frames, List<VeAutotune> tunes, java.util.function.IntPredicate writable) {
        if (busy() || off != null) {
            return false;
        }
        boolean on = facts.on();
        boolean loopOff = loopOffReady();
        if (!on && !loopOff || facts.uploadWaits()) {
            return false;
        }
        for (int t = 0; t < tunes.size(); t++) {
            VeLeanRescue.Sample newest = frames.newest(t);
            if (newest == null || !writable.test(t)) {
                continue;
            }
            if (on && VeLeanRescue.triggers(frames.samples(t), lastBegun[t])) {
                begin(t, tunes.get(t), newest);
                return true;
            }
            if (loopOff && VeLeanRescue.clearsLoopOffAt(tunes.get(t), newest)
                    && VeLeanRescue.triggersLoopOff(frames.samples(t), lastBegun[t])) {
                begin(t, tunes.get(t), newest, frames, VeLeanRescue.leanLoopOff(frames.samples(t)));
                return true;
            }
        }
        return false;
    }

    /**
     * Begins a clear of the table: reads the trims first. The caller decided it ({@link VeLeanRescue#triggers}) with
     * the facts holding and no upload waiting.
     * @param at the newest sample, for where the point is
     */
    void begin(int table, VeAutotune tune, VeLeanRescue.Sample at) {
        begin(table, tune, at, null, Double.NaN);
    }

    /**
     * @param loopOff the frames that say closed loop is held off, for a clear that counts on it; else null
     * @param lean how lean the cylinder reads, for such a clear; else NaN
     */
    private void begin(int table, VeAutotune tune, VeLeanRescue.Sample at, @Nullable VeLeanRescue loopOff,
                       double lean) {
        if (busy() || off != null) {
            return;
        }
        lastBegun[table] = at.time;
        connection = ecu.connection();
        restarts = ecu.restarts();
        record = new Record(table, tune.trimBank, VeTableView.cylinderName(tune.ve.title), wallClock.getAsLong(),
            at.stft, at.x, at.y, tune.loadUnit, lean);
        Record clear = record;
        // [tag:ve_trim_clear_loop_off] Before the read goes out, and not asked again during the clear.
        frames = loopOff;
        breaksBefore = loopOff == null ? 0 : loopOff.loopOffBreaks();
        learnsNothingUntil = loopOff == null ? Double.NaN : facts.learnsNothingUntil();
        step = Step.READING;
        int id = ask();
        readAt = askedAt;
        ecu.readTrims(read -> {
            if (id == request) {
                waiting = false;
                planned(clear, tune, at, read);
            }
        }, facts.giveWay());
    }

    /** The setting is on and live tuning writes, for the running clear's kind. */
    private boolean on() {
        return record.loopOff() ? facts.onLoopOff() : facts.on();
    }

    /**
     * [tag:ve_trim_clear_loop_off] The ECU has learned nothing since before the running clear's read and cannot until
     * {@link #LINK_SLACK} from now, as far as the time and the frames say; asked on this thread.
     */
    private boolean learnedNothing() {
        return now() <= learnsNothingUntil - LINK_SLACK && frames.loopOffBreaks() == breaksBefore;
    }

    private int ask() {
        waiting = true;
        askedAt = now();
        return ++request;
    }

    private void planned(Record clear, VeAutotune tune, VeLeanRescue.Sample at, @Nullable double[][][] read) {
        int bank = clear.bank;
        boolean fits = read != null && read != VeApplySequence.Ecu.GAVE_WAY && bank >= 1 && bank <= read.length
            && read[bank - 1].length == tune.ve.y.length && read[bank - 1].length > 0
            && read[bank - 1][0].length == tune.ve.x.length;
        if (read != VeApplySequence.Ecu.GAVE_WAY) {
            nothingRead = !fits;
        }
        // Stored trims that may still land later could make a planned cell positive: no plan from such a read.
        if (!fits || lost() != null || !on() || !facts.running() || !ecu.trimsLoadProven(read)) {
            // Nothing was written: nothing to say.
            reset();
            return;
        }
        clear.planned.addAll(VeLeanRescue.plan(read[bank - 1], tune.ve, at.x, at.y));
        if (clear.planned.isEmpty()) {
            nothingRead = true;
            reset();
            return;
        }
        records.add(clear);
        step = Step.WRITING;
        next = 0;
        writeNext();
    }

    private void writeNext() {
        Record clear = record;
        if (next >= clear.planned.size()) {
            check();
            return;
        }
        String lost = lost();
        if (lost != null) {
            end(lost);
            return;
        }
        if (!on()) {
            end(NOT_WRITING);
            return;
        }
        if (!facts.running()) {
            end(ENGINE_STOPPED);
            return;
        }
        if (facts.uploadWaits()) {
            clear.ended = "a VE write needed the link";
            check();
            return;
        }
        if (clear.loopOff() && !learnedNothing()) {
            clear.ended = LOOP_MAY_BE_BACK;
            check();
            return;
        }
        // The next cell in the plan's order that may still get its 0 from this read; a more negative one may where a
        // less negative one may not any more. With closed loop held off the ECU learns nothing: the read's age is free.
        boolean learns = !clear.loopOff() && facts.learns();
        double age = now() - readAt;
        int fresh = next;
        while (fresh < clear.planned.size() && !fresh(clear.planned.get(fresh).old, age, learns)) {
            fresh++;
        }
        if (fresh == clear.planned.size()) {
            clear.ended = "the trims read were too old for the other cells";
            check();
            return;
        }
        clear.planned.add(next, clear.planned.remove(fresh));
        VeLeanRescue.Cell cell = clear.planned.get(next);
        VeLtftTrims.ZeroCell bytes = ecu.zeroCell(clear.bank, cell.row, cell.col);
        if (bytes == null) {
            clear.ended = "this ECU's trims cannot be written";
            check();
            return;
        }
        int id = ask();
        mayGo = id;
        int index = next;
        // Decided again on the link's thread right before it goes out: Stop and the setting through mayGo, the engine
        // by the newest frame, the read's age by the clock. The ECU's run and the console's permission to write are
        // asked there too ([tag:ve_same_run]).
        double deadline = clear.loopOff() ? learnsNothingUntil - LINK_SLACK : readAt + maxReadAge(cell.old, learns);
        double until = learnsNothingUntil;
        int breaks = breaksBefore;
        VeLeanRescue loopOff = frames;
        VeTrimClearSave.Zero zero = save.asked(clear, cell);
        ecu.zeroTrimCell(bytes, () -> mayGo == id && facts.runningOnLink() && clock.getAsDouble() <= deadline
                && (loopOff == null || loopOff.loopOffBreaks() == breaks && facts.learnsNothingOnLink(until)), ok -> {
            zero.answered(ok);
            if (id != request) {
                if (ok != null && clear.sent <= index) {
                    // It was on its way when Stop ended the clear, and went out all the same.
                    clear.sent = index + 1;
                    clear.written += ok ? 1 : 0;
                }
                return;
            }
            waiting = false;
            mayGo = 0;
            if (ok == null) {
                String over = lost();
                clear.ended = over != null ? over : !on() ? NOT_WRITING : !facts.running() ? ENGINE_STOPPED
                    : !facts.editsAllowed() ? NOT_ALLOWED : clear.loopOff() ? LOOP_MAY_BE_BACK
                    : "a trim write was held back: it waited on the link too long";
                check();
                return;
            }
            clear.sent = index + 1;
            next = index + 1;
            if (!ok) {
                clear.ended = "the ECU did not acknowledge a trim write";
                check();
            } else {
                clear.written++;
                writeNext();
            }
        });
    }

    /** Why a clear ended before its last cell, for Details: also in Tuning's Manual write mode. */
    static final String NOT_WRITING = "live tuning stopped or paused, or the setting was switched off";
    private static final String ENGINE_STOPPED = "the engine stopped";
    /** A remote owner of the ECU took the link while a trim write waited for it. */
    static final String NOT_ALLOWED = "tune changes are not allowed now";
    /** [tag:ve_trim_clear_loop_off] The same for a clear with closed loop held off. */
    static final String LOOP_MAY_BE_BACK = "the ECU's closed loop may be back, or live data was missing, so the other "
        + "cells need a new read";

    /** The read-back, once the link is free. */
    private void check() {
        if (record.sent == 0) {
            end(record.ended);
            return;
        }
        step = Step.CHECKING;
        dueAt = now();
        tryCheck();
    }

    private void tryCheck() {
        Record clear = record;
        String lost = lost();
        if (lost != null) {
            end(lost + BEFORE_READ_BACK);
            return;
        }
        if (!(now() - dueAt <= STEP_WAIT_SECONDS)) {
            end("the read-back could not go out: VE writes kept the link busy");
            return;
        }
        if (facts.uploadWaits()) {
            return;
        }
        int id = ask();
        double asked = askedAt;
        ecu.readTrims(read -> {
            if (id != request) {
                return;
            }
            waiting = false;
            if (read == VeApplySequence.Ecu.GAVE_WAY) {
                // Stopped for a VE upload before it read anything: it goes out again once the link is free.
                return;
            }
            checked(clear, read, asked);
        }, facts.giveWay());
    }

    private static final String BEFORE_READ_BACK = " before the read-back";

    private void checked(Record clear, @Nullable double[][][] read, double asked) {
        String lost = lost();
        if (lost != null) {
            // Trims of another run say nothing of what the ECU did with the zeros.
            end(lost + BEFORE_READ_BACK);
            return;
        }
        if (read == null || clear.bank > read.length) {
            end("the read-back failed");
            return;
        }
        clear.checked = true;
        double[][] trims = read[clear.bank - 1];
        // A late load of the stored trims brings the old values back too: only a proven load shows a refusal.
        boolean loaded = ecu.trimLoad(read) == VeLtftTrims.Load.LOADED;
        boolean oldBack = false;
        for (int i = 0; i < clear.sent; i++) {
            VeLeanRescue.Cell cell = clear.planned.get(i);
            double value = trims[cell.row][cell.col];
            if (value >= VeLeanRescue.CLEAR_BELOW) {
                clear.cleared++;
            } else if (i != clear.unanswered && Math.abs(value - cell.old) < 1e-6) {
                oldBack = true;
            }
        }
        clear.refused = oldBack && loaded;
        save.readBack(clear, trims);
        readBack.read(read, asked);
        if (clear.refused) {
            off = String.format(Locale.ROOT, "%s: the ECU did not take the clear of an old trim near %s, so old "
                + "trims are not cleared again until the next Start.", clear.cylinder, where(clear));
            end(null);
            return;
        }
        if (oldBack && clear.ended == null) {
            clear.ended = "the ECU may have loaded its stored trims meanwhile";
        }
        if (clear.cleared == 0) {
            end(null);
            return;
        }
        step = Step.SAVING;
        dueAt = now();
        trySave();
    }

    private void trySave() {
        Record clear = record;
        String lost = lost();
        if (lost != null) {
            end(lost + " before the save");
            return;
        }
        if (!on() || !facts.running()) {
            end("live tuning stopped or paused, the setting was switched off or the engine stopped before the save");
            return;
        }
        if (save.afterBurn()) {
            end("the save follows the burn of the trims moved into the VE");
            return;
        }
        if (!(now() - dueAt <= STEP_WAIT_SECONDS)) {
            end("the save could not go out: VE writes kept the link busy");
            return;
        }
        if (facts.uploadWaits() || !save.maySend()) {
            return;
        }
        int id = ask();
        clear.saveSent = true;
        save.send(ok -> {
            if (id != request) {
                return;
            }
            waiting = false;
            clear.saved = ok;
            end(null);
        });
    }

    /**
     * Goes on with a step that waits for the link, holds back a cell write still waiting on the link once it may no
     * longer go out, and ends a clear the ECU never answers.
     */
    void tick() {
        double now = now();
        if (step == Step.IDLE) {
            return;
        }
        if (waiting) {
            if (step == Step.WRITING) {
                VeLeanRescue.Cell cell = record.planned.get(next);
                if (mayGo != 0 && !(on() && facts.running() && lost() == null && (record.loopOff() ? learnedNothing()
                        : fresh(cell.old, now - readAt, facts.learns())))) {
                    mayGo = 0;
                }
                if (now - askedAt > CELL_NO_ANSWER_SECONDS) {
                    // It may have reached the ECU: the read-back decides, the cell is not judged as refused.
                    request++;
                    waiting = false;
                    mayGo = 0;
                    record.unanswered = next;
                    record.sent = next + 1;
                    record.ended = "the ECU did not answer a trim write";
                    check();
                }
                return;
            }
            if (now - askedAt > NO_ANSWER_SECONDS) {
                request++;
                waiting = false;
                if (record != null && records.contains(record)) {
                    end("the ECU did not answer");
                } else {
                    nothingRead = true;
                    reset();
                }
            }
            return;
        }
        if (step == Step.CHECKING) {
            tryCheck();
        } else if (step == Step.SAVING) {
            trySave();
        }
    }

    /** Stop or a lost session: the clear ends where it is; an answer still on its way is not waited for. */
    void stop() {
        mayGo = 0;
        if (step != Step.IDLE) {
            request++;
            waiting = false;
            if (record != null && records.contains(record)) {
                end("live tuning stopped");
            } else {
                reset();
            }
        }
    }

    private void end(@Nullable String why) {
        Record clear = record;
        if (clear != null && clear.ended == null) {
            clear.ended = why;
        }
        reset();
        if (clear != null && records.contains(clear)) {
            done.accept(clear);
        }
    }

    private void reset() {
        step = Step.IDLE;
        record = null;
        frames = null;
        waiting = false;
        mayGo = 0;
    }

    /** [tag:ve_same_run] Why the ECU's run this clear began on is over, as Details says it; null while it lasts. */
    @Nullable
    private String lost() {
        Object current = ecu.connection();
        return current == null || current != connection ? "the link to the ECU was lost"
            : ecu.restarts() != restarts ? "the ECU restarted" : null;
    }

    /** "5500 rpm, 98 kPa". */
    static String where(Record clear) {
        return String.format(Locale.ROOT, "%.0f rpm, %s %s", clear.rpm,
            VeLimits.number(Math.round(clear.load * 10) / 10.0), clear.loadUnit);
    }

    /** "-18 %", one decimal below 10 %. */
    static String percent(double fraction) {
        double percent = fraction * 100;
        double shown = Math.abs(percent) < 10 ? Math.round(percent * 10) / 10.0 : Math.round(percent);
        return VeLimits.number(shown) + " %";
    }

    /** [tag:ve_trim_clear_save_owed] In {@link #line} until the ECU took the save. */
    static final String NOT_SAVED = " Not saved in the ECU yet: leave the ignition on.";

    /**
     * The calm line after a clear: which cylinder, how many trims were cleared, where, the largest, what the ECU's
     * short-term trim was adding to make up for them, or with closed loop held off how lean the cylinder read; and that
     * the ECU was asked to keep them and there is nothing to do, or that the save is still to come.
     */
    static String line(Record clear) {
        String count = clear.cleared == clear.planned.size() ? String.valueOf(clear.cleared)
            : clear.cleared + " of " + clear.planned.size();
        boolean saved = Boolean.TRUE.equals(clear.saved);
        String text = String.format(Locale.ROOT, "%s: cleared %s old ECU %s near %s (largest %s); %s. This only adds "
                + (saved || clear.cleared == 0 ? "fuel; nothing to do." : "fuel."), clear.cylinder, count,
            clear.planned.size() == 1 ? "trim" : "trims", where(clear), percent(clear.largest()), clear.loopOff()
                ? "the cylinder read " + percent(clear.lean) + " lean there"
                : "the ECU's short-term trim was adding +" + percent(clear.stft) + " to make up for them");
        if (clear.cleared > 0 && clear.cleared < clear.planned.size()) {
            text += " The rest follow by themselves if needed.";
        }
        if (clear.cleared > 0) {
            text += saved ? " The ECU was asked to save them." : NOT_SAVED;
        }
        return text;
    }

    /**
     * One entry of Details per clear, with what the newest read shows of its cells now.
     * @param now the bank's trims as last read, or null
     */
    static String detail(Record clear, @Nullable double[][] now) {
        String time = new java.text.SimpleDateFormat("HH:mm:ss", Locale.ROOT)
            .format(new java.util.Date(clear.wallMillis));
        StringBuilder text = new StringBuilder(String.format(Locale.ROOT, "%s %s near %s: %s; %d %s below "
                + "-0.5 %% (largest %s), %d written", time, clear.cylinder, where(clear),
            clear.loopOff() ? "read " + percent(clear.lean) + " lean" : "ECU adding +" + percent(clear.stft),
            clear.planned.size(), clear.planned.size() == 1 ? "trim" : "trims", percent(largestPlanned(clear)),
            clear.written));
        if (clear.unanswered >= 0) {
            text.append(", 1 not answered");
        }
        text.append(!clear.checked ? "; not read back" : clear.refused ? "; read back: the ECU kept the old value"
            : "; read back: " + clear.cleared + " cleared");
        text.append(clear.lost ? "; not saved before the ECU restarted" : !clear.saveSent ? "; not saved"
            : Boolean.TRUE.equals(clear.saved) ? "; save asked for" : "; save asked for, not confirmed");
        if (clear.ended != null) {
            text.append(" (").append(clear.ended).append(')');
        }
        String nowText = nowText(clear, now);
        if (nowText != null) {
            text.append(". Now: ").append(nowText);
        }
        StringBuilder cells = new StringBuilder();
        for (VeLeanRescue.Cell cell : clear.planned) {
            String at = Double.isFinite(cell.rpm) && Double.isFinite(cell.load)
                ? VeLimits.number(cell.rpm) + "/" + VeLimits.number(cell.load)
                : "row " + (cell.row + 1) + " column " + (cell.col + 1);
            cells.append(cells.length() == 0 ? "" : ", ").append(at).append(' ').append(percent(cell.old));
        }
        return text.append(". Cells (rpm/").append(clear.loadUnit).append("): ").append(cells).toString();
    }

    /** What the newest read shows of the cells a clear sent a 0 to; null when it sent none or nothing was read. */
    @Nullable
    static String nowText(Record clear, @Nullable double[][] now) {
        if (clear.sent == 0 || now == null) {
            return null;
        }
        int back = clear.sent - stillClear(clear, now);
        double largest = 0;
        for (int i = 0; i < clear.sent; i++) {
            VeLeanRescue.Cell cell = clear.planned.get(i);
            if (cell.row >= now.length || cell.col >= now[cell.row].length) {
                return null;
            }
            largest = Math.min(largest, now[cell.row][cell.col]);
        }
        if (back == 0) {
            return clear.sent + " of " + clear.sent + " still at 0 or above -0.5 %";
        }
        return String.format(Locale.ROOT, "%d of %d back below -0.5 %% (largest %s): the ECU did not keep the clear",
            back, clear.sent, percent(largest));
    }

    /** How many of the cells a clear sent a 0 to are at or above -0.5 % in this read of the bank. */
    static int stillClear(Record clear, double[][] now) {
        int count = 0;
        for (int i = 0; i < clear.sent; i++) {
            VeLeanRescue.Cell cell = clear.planned.get(i);
            count += cell.row < now.length && cell.col < now[cell.row].length
                && now[cell.row][cell.col] >= VeLeanRescue.CLEAR_BELOW ? 1 : 0;
        }
        return count;
    }

    private static double largestPlanned(Record clear) {
        double largest = 0;
        for (VeLeanRescue.Cell cell : clear.planned) {
            largest = Math.min(largest, cell.old);
        }
        return largest;
    }
}
