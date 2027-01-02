package com.rusefi.ui.widgets.tune;

import com.opensr5.ConfigurationImage;
import com.opensr5.ini.ExpressionEvaluator;
import com.opensr5.ini.IniFileModel;
import com.opensr5.ini.TableModel;
import com.opensr5.ini.VeAnalyzeFilter;
import com.opensr5.ini.VeAnalyzeMap;
import com.rusefi.binaryprotocol.BinaryProtocol;
import com.rusefi.binaryprotocol.IoHelper;
import com.rusefi.core.OutputChannelSnapshot;
import com.rusefi.core.SensorCentral;
import com.rusefi.core.SensorSubscription;
import com.rusefi.core.preferences.storage.Node;
import com.rusefi.io.LinkManager;
import com.rusefi.io.tcp.TcpConnector;
import com.rusefi.ui.UIContext;
import com.rusefi.util.RestorePointStore;
import org.jetbrains.annotations.Nullable;

import javax.swing.*;
import javax.swing.filechooser.FileNameExtensionFilter;
import java.awt.*;
import java.awt.event.HierarchyEvent;
import java.awt.event.KeyEvent;
import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Displays live filter results and a correction preview for each active VE table.
 * While the tab is visible, every ECU frame is stamped when it arrives and queued; the timer hands them all,
 * in order, to one {@link VeAutotuneEngine} that judges each operating point once the wideband has seen it.
 * Hiding the tab, lost data and a reconnect to the same ECU with the same tune pause collection until data comes again.
 * A change of the tune keeps the data as {@link VeTuneChange} says; edited VE cells lose theirs with their neighbours.
 * Apply asks with a {@link VeApplyWindow}, then a {@link VeApplySequence} writes the new VE through Tuning as one
 * undoable edit; with learned trims it moves them into the VE with the engine stopped ([tag:ve_trim_move]). The record
 * of the move ({@link VeTrimDebt}) decides what a Burn, a reconnect and the next Start or Apply do about the trims.
 * <p>
 * Start asks nothing ([tag:ve_start_at_once]): a {@link VeLiveWriter} writes due cells of every table that can be learned
 * while the engine runs. The ECU's learned trims stay and are counted ([tag:ve_trim_floor]); only a move the
 * record says is owed is finished first. Moving the trims into the VE is the tuner's own act with the engine stopped.
 * Its own writes do not count as a tune change here; any other change of the tune stops it.
 * <p>
 * The change limits and the high-load start are the operator's {@link VeLimits}, saved with the console's preferences
 * and edited in a {@link VeLimitsPanel}; they cannot change while live tuning writes.
 */
public final class VeAutotunePane extends JPanel {
    /** The console preferences node this pane keeps its settings in. */
    public static final String SETTINGS_NODE = "ve_autotune";
    private final UIContext context;
    private final Node settings;
    /** Writes the console's preferences to disk, so that what changed survives a crash or power loss. */
    private final Runnable saveSettings;
    /** The limits in force: every table, plan, live session and text uses these. */
    VeLimits limits;
    final VeLimitsPanel limitsPanel;
    /** The Settings line naming the limits in force. */
    final JLabel limitsLine = new JLabel();
    /** What the pane as a whole waits for; the status lines show it while there is no cylinder. */
    final JLabel status = new JLabel();
    /** Whether data is collected now: Preview only and live tuning switch it. */
    final JToggleButton.ToggleButtonModel collect = new JToggleButton.ToggleButtonModel();
    static final String START = "Start live tuning";
    static final String STOP = "Stop";
    static final String PREVIEW = "Preview only";
    static final String PAUSE_PREVIEW = "Pause preview";
    /** The main button: starts live tuning at once, and stops it while it runs ([tag:ve_start_at_once]). */
    final JButton start = new JButton(START);
    /** Collects and proposes without writing, for Apply. */
    final JButton preview = new JButton(PREVIEW);
    final JButton apply = new JButton("Apply to ECU...");
    final JButton restore = new JButton("Restore starting VE");
    static final String RESET = "Reset data";
    final JButton reset = new JButton(RESET);
    /** The tuner's own move of the learned trims into the VE, with the engine stopped ([tag:ve_trim_left_out]). */
    final JButton moveTrims = new JButton(MOVE_TRIMS);
    final JButton details = new JButton("Details...");
    final JButton howItWorks = new JButton("How it works");
    /** What live tuning does now, or did last. */
    final JLabel liveState = new JLabel();
    /** [tag:ve_lean_rescue] The calm line after a trim clear, or why trims are not cleared until the next Start. */
    final JLabel trimClearState = new JLabel();
    /** One card per cylinder: is it working, is anything wrong, what to do, its AFR or lambda against the target. */
    final VeStatusStrip statusStrip = new VeStatusStrip();
    /** RPM and load, the cylinder cards, the cell target box and the cell counts: right of the table or above it. */
    final VeCockpit cockpit = new VeCockpit(statusStrip);
    /** The cells' counts of the cylinders the cockpit does not count, and whether the VE still needs a Burn. */
    final JLabel sessionLine = new JLabel(" ");
    /** What {@link #sessionArea} shows of {@link #liveState} and {@link #sessionLine}, set in one step. */
    private final JLabel sessionShown = new JLabel();
    /**
     * Below the table, each on a line of its own: while live tuning runs the counts of the cylinder the cockpit does not
     * count, then live tuning's own state; else its state (the session's result) first and the counts second
     * ({@link #showSessionArea}).
     */
    final VeMessageArea sessionArea = new VeMessageArea(1, sessionShown);
    /** [tag:ve_burn] The console's own Burn, from this tab. */
    final JButton burn = new JButton(TuningToolbarWidget.BURN);
    /** [tag:ve_burn] What is not burned yet, or {@link #BURNED}. */
    final JLabel burnState = new JLabel();
    /** {@link #burnState} on a line of its own above the session's, larger and bold; its line is always kept. */
    final VeMessageArea burnArea = new VeMessageArea(1, burnState);
    final VeMessageArea messageArea;
    /** The session line above the other messages. */
    private final JPanel messages = new JPanel(new Stacked());
    /** The table, the cockpit, the checklist and the messages, placed by {@link Body}. */
    final JPanel body = new JPanel(new Body());
    /** The buttons above everything. */
    private JComponent actionsRow;
    /**
     * Done, changing and collecting cells per table by the proposals alone ({@link Preview#proposal}), from the last
     * count of the session line, for tests, the recorded runs among them; the screen shows {@link #lookCounts}. Null
     * without tables.
     */
    @Nullable
    private int[][] cellCounts;
    /**
     * [tag:ve_cell_need] The counts shown: cells per table and {@link VeCellNeed.Look}, by its ordinal; counted and null
     * with {@link #cellCounts}.
     */
    @Nullable
    private int[][] lookCounts;
    /** [tag:ve_joint_table] Of the same cells, each once for both tables; null where the tune has no joint table. */
    @Nullable
    private int[] jointCounts;
    final VeSettingsSection settingsSection;
    final VeIntroCard introCard;
    /** [tag:ve_result_card] Above the table after Stop, where the checklist stands; it waits while that one shows. */
    final VeResultCard resultCard;
    /** [tag:ve_result_card] The result of the session the Stop button ended last, until its card closes. */
    @Nullable
    private VeSessionResult result;
    /** [tag:ve_result_card] Runs at the start of each step of the card; tests let it throw. */
    @Nullable
    Runnable resultFailsForTests;
    static final String RESULT_FAILED = "VE Autotune: the result card failed.";
    /** [tag:ve_session_report] What Save report saves of {@link #result}'s session; null for none, or after a fault. */
    @Nullable
    private VeSessionReport report;
    /** [tag:ve_session_report] Runs before each step of the report; tests let it throw. */
    @Nullable
    Runnable reportFailsForTests;
    static final String REPORT_FAILED = "VE Autotune: the report failed.";
    static final String REPORT_CANCELLED = "No report was saved.";
    static final String REPORT_ENDED_START = "Live tuning did not start. Press Start again.";
    /** Save report ended a Start that waited, none was pressed since, and the line that says so is still to come. */
    private boolean reportEndedStart;
    /** The folder of the last report saved, until the console closes. */
    @Nullable
    private File reportFolder;
    /** Asks where the report goes, from the name offered; null for nowhere. Tests answer themselves. */
    Function<String, File> reportFile = this::chooseReportFile;
    VeLiveWindow.Confirm reportReplace = (parent, text) -> JOptionPane.showConfirmDialog(parent, text,
        VeResultCard.SAVE, JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE) == JOptionPane.YES_OPTION;
    /** Writes the report on a thread of its own: a slow disk holds up neither the screen nor live tuning. */
    Executor reportWork = work -> new Thread(work, "ve-report").start();
    /** The last session collected for Apply (Preview only), not live. */
    private boolean previewed;
    /**
     * [tag:ve_start_at_once] A live session was started since the console opened, so the checklist has done its job. A
     * preview does not count: who presses Start after one still has to know what the card says.
     */
    private boolean sessionStarted;
    /** The operator closed the checklist, or opened it with How it works. */
    private Boolean introWanted;
    /** The VE that was burned last, as far as this pane knows; null when not known yet. */
    @Nullable
    private byte[][] burnedVe;
    /**
     * {@link #burnedVe} comes from a Burn, and the ECU has run this tab's tune since; false while it is the VE read when
     * connecting, which may hold changes the ECU never burned, and after a connection to an ECU with another tune.
     */
    private boolean burnSeen;
    /** [tag:ve_burn] The ECU's RAM as the console knew it last, also while the link is away. */
    @Nullable
    private ConfigurationImage lastRam;
    /**
     * [tag:ve_burn] The tune with a live write that was on its way when an edit or Undo took its place: the ECU may run
     * it, and its answer is still out. Null once {@link #lastRam} tells.
     */
    @Nullable
    private ConfigurationImage replacedWrite;
    /** The connection {@link #replacedWrite} went out on; null when it was gone already. */
    @Nullable
    private Object replacedOn;
    private final List<VeStatus.Steady> steadies = new ArrayList<>();
    private long sessionCountsAt;
    @Nullable
    private List<Object> sessionShownFor;
    @Nullable
    private VeDetailsWindow detailsWindow;
    /** A test without a screen counts the presses instead. */
    Runnable openDetails = this::showDetails;
    /** [tag:ve_start_at_once] The full text on what Start does, opened from the card. */
    @Nullable
    private VeDetailsWindow whatStartDoesWindow;
    /** The learned trims are read this often during live tuning while the ECU learns them. */
    static final double LIVE_TRIM_SECONDS = 5;
    /** A leaner write that waits for the trims asks again at most this often. */
    static final double LIVE_TRIM_WANTED_SECONDS = 0.5;
    /** A trim read without an answer for this long is given up, and a new one may go out. */
    static final double LIVE_TRIM_STUCK_SECONDS = 3;
    /** Cells per bank that may differ after a reconnect: the ECU learns only where it runs. */
    static final double SAME_TRIM_AFTER_RECONNECT = 0.02;
    /** accelEnrichmentMode's MAP prediction, which the ECU's tuning detector leaves on. */
    private static final double ACCEL_MAP_PREDICTION = 2;
    /** Follows the tab's own title on its label while live tuning runs, so it shows from every tab. */
    static final String LIVE_TAB_MARKER = " - LIVE";
    VeLiveWriter writer;
    private VeLiveGuard guard;
    /** [tag:ve_lean_rescue] The rich-only trim clear's frames; null outside live tuning. */
    @Nullable
    private VeLeanRescue rescue;
    /** The live session's trim clears; null outside live tuning. */
    @Nullable
    VeTrimClear trimClear;
    /** Why the rich-only trim clear cannot run with this INI, checked when the tables are read; null when it can. */
    @Nullable
    private String rescueUnavailable;
    /**
     * [tag:ve_lean_rescue] For the link's thread, which decides a trim cell write right before it goes out: the newest
     * frame shows the engine running, and when it came on {@link #wallClock}.
     */
    private volatile boolean frameRunning;
    private volatile long frameMillis = Long.MIN_VALUE / 2;
    /** [tag:ve_same_run] Tuning's Manual write mode, for the link's thread, which may not read the setting itself. */
    private volatile boolean manualNow;
    /** The newest clear's line shows until this time on {@link #liveClock}. */
    private double trimClearShownUntil = Double.NEGATIVE_INFINITY;
    /** The newest clear's line, or "". */
    private String trimClearLine = "";
    /** The clear that line is of, said again each time it shows: its save may come later; null for another line. */
    @Nullable
    private VeTrimClear.Record trimClearShown;
    /** The run of the ECU that line is about: after a restart it may not be true any more. */
    @Nullable
    private EcuRun trimClearRun;
    /** A clear's line stays this long. */
    static final double TRIM_CLEAR_SHOW_SECONDS = 30;
    /**
     * When the operator's newest edit of the working tune came during live tuning, on {@link #liveClock}, until the
     * ECU holds the working tune; NaN otherwise.
     */
    private double editSentAt = Double.NaN;
    /** A data line ("Collected data kept: ...", "Collected data cleared: ...", hand edits) stays this long. */
    static final double DATA_LINE_SHOW_SECONDS = 30;
    /** Per table whether live tuning writes it, while the learned trims are moved first; null otherwise. */
    @Nullable
    private boolean[] livePending;
    VeLiveWindow.Chooser liveChooser = VeLiveWindow.EVERY_TABLE;
    VeLiveWindow.Confirm confirm = VeLiveWindow.CONFIRM_DIALOG;
    /** Asks before Restore takes fuel out of a running engine. */
    VeLiveWindow.Confirm restoreConfirm = VeLiveWindow.RESTORE_DIALOG;
    /** The newest frame handed to the engine; points from then on run whatever the ECU's RAM holds now. */
    private double newestFrame = Double.NaN;
    private double nextTrimRead;
    /** After a reconnect the trims are compared with the ones before. */
    private boolean liveTrimCheck;
    /** [tag:ve_ecu_restart] The uptime the ECU told last before that reconnect; NaN where it tells none. */
    private double uptimeBefore = Double.NaN;
    private boolean liveTrimReading;
    /** The engine ran since the trims were last read outside live tuning ({@link #trimsAfterRun}). */
    private boolean ranSinceTrimRead;
    /** [tag:ve_trim_load] The engine has run on this connection, and the trims were not read since. */
    private boolean runReadDue;
    /**
     * [tag:ve_trim_load] {@link VeLtftTrims.Proof#restarts} the newest read of {@link #readTrims} answers for; another
     * count now means that the ECU restarted since ({@link #restartReadDue}).
     */
    private int restartsRead;
    /** When the last live trim read went out; NaN before any. */
    private double liveTrimAskedAt = Double.NaN;
    /**
     * [tag:ve_locked_fit] The time of the first frame after the newest read of the trims, on the frames' clock; NaN until
     * it comes.
     */
    private double trimsReadAt = Double.NaN;
    /**
     * [tag:ve_locked_fit] After a trim read, readings of a cell, or outside live tuning a running engine, over this long
     * may have changed the trim the ECU learns there: twice as long as the time between two reads, so that one of them
     * may be put off.
     */
    private static final double LEARNED_ON_SECONDS = 2 * LIVE_TRIM_SECONDS;
    /**
     * [tag:ve_locked_fit] For how many seconds in all the engine ran, or may have run between two frames far apart,
     * less the time a live session is known to have kept the ECU's suspend ([tag:ve_keep_armed]): a trim read says what
     * the ECU has until this went on by {@link #LEARNED_ON_SECONDS}.
     */
    private double engineRan;
    /** When an engine run without live data was last counted, on {@link #liveClock}; NaN while live data counts it. */
    private double ranUnseenAt = Double.NaN;
    /** When the newest frame was counted, on {@link #liveClock}: a hidden tab takes none while the engine runs on. */
    private double ranSeenAt = Double.NaN;
    /**
     * [tag:ve_keep_armed] Until when the ECU suspends, as known at the newest count of {@link #engineRan}; NaN for not.
     */
    private double suspendedUntil = Double.NaN;
    /** {@link #engineRan} at the newest read of {@link #trims}. */
    private double trimsReadAtRun;
    /**
     * [tag:ve_locked_fit] A read of the ECU's learned trims for the lines of locked cells ({@link #readLockedTrims}),
     * newer than {@link #trims}; null when there is none. After Stop what the views show of the session's other cells
     * goes by it too ({@link #newerTrims}, [tag:ve_after_stop]), and so does what the texts say of the session's trim
     * clears ({@link #newestTrims}); nothing that learns, writes, plans or moves does.
     */
    @Nullable
    private LockedTrims lockedTrims;
    /** When the newest of these reads was asked for, on {@link #liveClock}. */
    private double lockedTrimsAskedAt = Double.NEGATIVE_INFINITY;
    /** Counts these reads, so that only the newest answer counts, and none that an own read of the pane overtook. */
    private int lockedTrimsAsk;

    /** What {@link #readLockedTrims} read, and from which run of the ECU. */
    private static final class LockedTrims {
        final double[][][] read;
        final Object connection;
        final int restarts;
        /** {@link #engineRan} when it was asked for. */
        final double atRun;

        LockedTrims(double[][][] read, Object connection, int restarts, double atRun) {
            this.read = read;
            this.connection = connection;
            this.restarts = restarts;
            this.atRun = atRun;
        }
    }
    /** Counts live trim reads, so that only the newest answer counts. */
    private int liveTrimAsk;
    /**
     * [tag:ve_trim_floor] A VE upload waits or is on its way: a live trim read on the link stops between its pieces,
     * so that adding fuel never queues behind more than one piece of it. Written on the EDT, read on the link thread.
     */
    private volatile boolean liveUploadWaits;
    /** The newest live trim read failed or came too late to count; false when reads were only put off for writes. */
    private boolean liveTrimFailed;
    /** The working tune before live tuning's newest write, while the ECU's RAM may still hold it. */
    @Nullable
    private ConfigurationImage beforeLiveWrite;
    /**
     * The tables took a VE from elsewhere since live tuning stopped: a hand edit, Undo, an Apply, another tune. When the
     * VE the session wrote last comes back after that, it is one more edit and no write of the session's.
     */
    private boolean editedAfterStop;
    /**
     * Restore starting VE was sent for tables read again since Start: they take the next change of the VE as an edit,
     * and it is Restore's where it brings that VE.
     */
    private boolean restoreComes;
    /** What each connection proved about the load of the ECU's stored trims ([tag:ve_trim_load]). */
    private final VeLtftTrims.Proof loadProof = new VeLtftTrims.Proof();
    /**
     * [tag:ve_ecu_restart] Closes a connection on which the ECU restarted and has the console connect again; false
     * where the console does not do that by itself. Tests set their own.
     */
    BooleanSupplier reopenLink = this::reopenStaleLink;
    /** [tag:ve_ecu_restart] The Burns no later live frame has confirmed yet; null while there is none. */
    @Nullable
    private BurnDoubt burnDoubt;
    /** [tag:ve_ecu_restart] The VE of a Burn that {@link #takeBurnBack} took back, until the tune is read again. */
    @Nullable
    private byte[][] burnTakenBack;
    /**
     * [tag:ve_trim_load] The ECU loaded its stored trims during the session, and no read of them was answered since: no
     * fuel comes out, and the line does not count the time as one in which the ECU did not answer.
     */
    private boolean loadedReadDue;
    /**
     * [tag:ve_trim_load] The connection on which Start waits for the ECU's stored trims, as there is a record of a move
     * of the trims; null while none does.
     */
    @Nullable
    private Object startWaits;
    /** The tune it was pressed with. */
    @Nullable
    private ConfigurationImage startWaitsTune;
    /**
     * The last Start went on by itself after such a wait: what stops it is said in the line, without a window. Start's
     * one question ({@link #OVERWRITE}) can still come then: it is that press's, a few seconds later, and without a yes
     * nothing is written.
     */
    private boolean startWaited;
    /** [tag:ve_trim_load] A frame said that the ECU still loads its stored trims, and none since that it is done. */
    private boolean framesLoading;
    /** RPM of every live poll, for the move's engine check; started once the tab first shows. */
    final VeEngineWatch engineWatch = new VeEngineWatch(System::currentTimeMillis);
    /** The ECU restarted or its learned trims came back during the session: they may add to the VE again. */
    private boolean trimsReturned;
    /** What the last Apply did or waits for; also why an Apply was refused. */
    final JLabel applyState = new JLabel();
    /** What happened to the collected data at the last change of the tune or the connection. */
    final JLabel dataState = new JLabel();
    /**
     * A fact that explains what the operator sees, never a problem, on a line of its own: the tune's temperature
     * enrichment that live tuning keeps on top ([tag:ve_effective_target]).
     */
    final JLabel noteState = new JLabel();
    /**
     * [tag:ve_start_at_once] While a session runs with closed loop on and the suspend setting off: what to do for dyno
     * tuning, on a line of its own. The card says it before Start; a tuner can miss or hide that.
     */
    final JLabel closedLoopNote = new JLabel();
    /** The same as {@link #noteState} for live data that arrives slowly, on a line of its own. */
    final JLabel slowState = new JLabel();
    /** [tag:restore_points] The copy of the tune from the last Start may not have been saved, or empty; on its own line. */
    final JLabel copyState = new JLabel();
    /** [tag:ve_not_learned_note] Why each table that cannot be learned is not, and what to do; empty for none. */
    final JLabel notLearnedNote = new JLabel();
    /**
     * That text under the other messages, in a space of its own: it can stand there for good (a bike with one
     * wideband), and must neither cut them short nor be cut by them. {@link Body} leaves it out where the table is
     * short of rows. Else it shows whole: in a narrow pane both tables' reasons need more lines than other messages.
     */
    final VeMessageArea notLearnedArea = new VeMessageArea(0, NOT_LEARNED_LINES, notLearnedNote);
    /** Far more than both reasons need: whether they have room is for {@link Body} to say. */
    private static final int NOT_LEARNED_LINES = 40;
    /**
     * The tune's temperature enrichment as the screen shows it, latched against flicker ({@link VeEnrichment#next}):
     * the card, the message, What Start does and the Details window all follow this one.
     */
    private VeEnrichment shownEnrichment = VeEnrichment.NONE;
    /** How fast live frames arrive while the tab collects. */
    private final VeFrameRate frameRate = new VeFrameRate();
    /** The console records a full data log now; tests set their own. */
    java.util.function.BooleanSupplier fullLog = this::recordsFullLog;
    /** The INI name of the setting whose change cleared the data last, for the Details window; null for none. */
    @Nullable
    private String clearedField;
    /** Reset data asks first when the data holds more steady seconds than this. */
    static final double RESET_ASK_SECONDS = 30;
    static final String RESET_QUESTION = "Discard all collected data? It cannot be brought back.";
    VeLiveWindow.Confirm resetConfirm = (parent, text) -> JOptionPane.showConfirmDialog(parent, text, "Reset data",
        JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE) == JOptionPane.YES_OPTION;
    /** The VE tables were edited outside VE Autotune and the ECU's RAM may not hold that yet. */
    private boolean editPending;
    /** The saved records of moved learned trims, one per ECU. */
    private final VeTrimDebts debts;
    /** [tag:ve_trim_debt_ecu] Tells which ECU is connected, for {@link LiveEcu#id}. */
    private final VeEcuWatch ecuWatch = new VeEcuWatch(this::ecuTold);
    /** [tag:ve_trim_debt_ecu] The ECU {@link #storedDebt} is about: the one connected last that told who it is. */
    private String debtEcu = VeTrimDebts.UNNAMED;
    /** The connection {@link #takeEcu} took {@link #debtEcu} on. */
    @Nullable
    private Object debtEcuOn;
    /** [tag:ve_trim_debt_ecu] The ECU the collected data and the locks are from, as far as one of their ECUs told. */
    private String dataEcu = VeTrimDebts.UNNAMED;
    /** [tag:ve_trim_debt_ecu] What happened on {@link #untoldOn} before {@link #takeEcu} took its ECU, in order. */
    private final List<Runnable> untold = new ArrayList<>();
    @Nullable
    private Object untoldOn;
    /** The record of the last move of learned trims into the VE of {@link #debtEcu}, saved with the preferences. */
    @Nullable
    VeTrimDebt storedDebt;
    /** The record a new move replaced, put back when the move stops before it changes anything. */
    @Nullable
    private VeTrimDebt beforeMove;
    @Nullable
    VeTrimDebtCheck debtCheck;
    /** The connection the last check of {@link #storedDebt} ran on. */
    @Nullable
    private Object debtCheckConnection;
    /** A check started and its end is not taken in yet ({@link #debtChecked}). */
    private boolean debtCheckRuns;
    /**
     * A check that failed asks again on this connection, but not before {@link #debtRetryAt}, or once the ECU has loaded
     * its stored trims when it failed for that.
     */
    @Nullable
    private Object debtRetryOn;
    private double debtRetryAt;
    /**
     * [tag:ve_trim_load] The VE the ECU held when the check of {@link #storedDebt} was first asked on
     * {@link #debtVeOn}, kept until a check there has a result; null when there is none, or when the VE changed by
     * anything but live tuning's own writes.
     */
    @Nullable
    private byte[][] debtVe;
    /** The working tune's VE that live tuning's writes made of {@link #debtVe}. */
    @Nullable
    private byte[][] debtVeNow;
    @Nullable
    private Object debtVeOn;
    /** The record whose cleared trims the ECU is asked to save after a Burn; null when none is. */
    @Nullable
    private VeTrimDebt savingDebt;
    private int debtSave;
    private double debtSaveDeadline = Double.POSITIVE_INFINITY;
    /**
     * The VE of live tuning's last confirmed write, or the one it started from; null before the first live tuning, kept
     * after Stop for Restore and a late confirmation.
     */
    @Nullable
    private byte[][] liveVe;
    /**
     * A rebuild of the tables under a live session that goes on ({@link #carryLive}): {@link #restart} leaves the
     * session, its guards and the trims as they are.
     */
    private boolean carrying;
    /** [tag:ve_keep_armed] The tune's "Suspend corrections after VE edits" at Start of the live session. */
    private boolean liveDetectorOn;
    /**
     * A tune review was open in Tuning during the live session, until a refresh after it closed: a VE that changes then
     * is the reviewed tune Tuning adopted, also where the review's end came before that refresh.
     */
    private boolean reviewSeen;
    /** [tag:ve_locked_fit] The same whether live tuning runs or not. */
    private boolean loadSeen;
    /** The VE from before Start moved the learned trims, and those trims; null when Start moved none. */
    @Nullable
    private byte[][] liveTrimFreeVe;
    @Nullable
    private double[][][] liveMovedTrims;
    /** The ECU's learned trims when live writing began; null when none are counted. */
    @Nullable
    private double[][][] liveStartTrims;
    /**
     * [tag:ve_restore_after_move] The sets of learned trims that moves before Start, or Start's own, put into the VE of
     * Start and that the ECU's flash may still hold, newest first. Kept here: the check after a restart that finds them
     * on the VE they belong to ends the record.
     */
    private List<double[][][]> startHolds = Collections.emptyList();
    /** The connection of Start: on another one they may be back. */
    @Nullable
    private Object startHoldsOn;
    /** The newest Start finished a move of the learned trims first: the ECU added none when its session began. */
    private boolean startCleared;
    /** [tag:ve_trim_load] {@link #liveStartTrims} may be from before the stored trims landed. */
    private boolean startedBeforeRun;
    /** Start's own read of the trims failed: the session's first good read on that connection stands for it. */
    private boolean startTrimsDue;
    /** Frames waiting for the timer; the oldest are dropped if the EDT stalls. */
    static final int QUEUE_CAPACITY = 4096;
    /** {@link #showFrame} test frames are this far apart, as one per timer tick. */
    static final double TEST_FRAME_SECONDS = 0.1;

    /**
     * [tag:ve_both_done] A reason from the frames of the moment keeps a cylinder from learning only once it stood this
     * long without a break, in seconds. A wideband may drop out for a second and come back, and right after a write a
     * reading may name the new VE for one frame: neither is a reason to leave the cell, and the band must not flash.
     */
    static final double LASTING_SECONDS = 3;
    /** [tag:ve_keep_armed] The ECU's channel that says whether it suspends its corrections now. */
    static final String TUNING_NOW = "isTuningNow";
    /** The built-in checks: what the latest frame shows and where collected time went; for the Details window. */
    final JLabel builtIn = new JLabel();
    /** The tables of every cylinder, with their views, marks and locks. */
    final VeTableView tableView;
    final List<VeFilterRow> checks = new ArrayList<>();
    private final List<Preview> previews = new ArrayList<>();
    private final Set<String> channels = new LinkedHashSet<>();
    /** The refresh timer: frames in, live tuning ticks; package-private for tests. */
    final javax.swing.Timer timer = new javax.swing.Timer(100, e -> refresh());
    private SensorCentral.ResponseListenerToken listener;
    /** The link {@link #listener} was added on. */
    @Nullable
    private BinaryProtocol listenerLink;
    final BlockingQueue<VeAutotuneFrame> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final FrameClock clock = new FrameClock();
    private double testTime;
    private long lastFrame;
    VeAutotuneEngine engine;
    private ConfigurationImage baseline;
    private BinaryProtocol protocol;
    /**
     * [tag:ve_autotune_new_link] The last link the tables were read on or kept for. Unlike {@link #protocol} it stays
     * when the tables are read again while no link is up, so another link after that is still a new link.
     */
    @Nullable
    private BinaryProtocol tuneLink;
    /**
     * The link whose own tune became the baseline before Tuning adopted it as the working tune; until then the
     * working tune differing from the baseline is not an edit.
     */
    @Nullable
    private BinaryProtocol adopting;
    private IniFileModel ini;
    /** The latest live frame, empty while there is none. */
    private Map<String, Double> latest = Collections.emptyMap();
    /**
     * [tag:ve_trim_load] The newest frame of {@link #loadFrameConnection}, for the trim load check also while the
     * tables' feed waits for a write: a connection's load channels only move on (pending to done or failed, hits up).
     */
    private Map<String, Double> loadFrame = Collections.emptyMap();
    @Nullable
    private Object loadFrameConnection;
    /** The connection {@link #trims} were read on. */
    @Nullable
    private Object trimsOn;
    /** {@link VeLtftTrims.Proof#restarts} when {@link #trims} were read. */
    private int trimsRestarts;
    /** The ECU's learned trims per bank from the last read, null when none are counted or the read failed. */
    @Nullable
    private double[][][] trims;
    /** Counts trim reads so an answer for an older tune is dropped. */
    private int trimRead;
    /** Counts Apply's own trim reads; non-zero {@link #applyReading} while one is out. */
    private int applyRead;
    boolean applyReading;
    /** The {@link #applyRead} of Start's own trim read. */
    private int startRead;
    /** The {@link #applyRead} of the trim read of Restore starting VE. */
    private int restoreRead;
    /** The question of Restore starting VE is open. */
    private boolean restoreAsks;
    VeApplySequence sequence;
    private VeApplySequence.Ecu ecu = new LiveEcu();
    VeApplyWindow.Chooser chooser = VeApplyWindow.DIALOG;
    /** Reviews the tuner's own move of the learned trims: per table nothing, then the fold; null cancels. */
    VeApplyWindow.Chooser moveChooser = VeApplyWindow.MOVE_DIALOG;
    /** The title of the window that says why an action was refused: Apply's or live tuning's. */
    private String refusalTitle = VeApplyWindow.TITLE;
    /** Shows why an action was refused, in a window titled {@link #refusalTitle()}. */
    Consumer<String> notifier = text -> JOptionPane.showMessageDialog(this, text, refusalTitle,
        JOptionPane.INFORMATION_MESSAGE);
    /**
     * What the operator was told last about live tuning or Restore (a refusal, a cancel, what Restore does); it stays
     * above live tuning's own state until the next action.
     */
    @Nullable
    private String liveNote;
    /** [tag:ve_session_report] What came of Save report, after {@link #liveNote}; it goes with the next note. */
    @Nullable
    private String reportNote;
    /** [tag:restore_points] Keeps the tune at every running Start; null keeps none, as in tests. */
    @Nullable
    VeStartCopy startCopy;
    /** The Starts that asked for a copy; only the newest one's answer shows. */
    private int startCopies;
    /** Runs the apply sequence also while the tab is hidden, so Tuning's Write and Burn reach it. */
    private final javax.swing.Timer applyTimer = new javax.swing.Timer(200, e -> tickApply());
    /**
     * [tag:ve_cell_marks] The touched marks kept between sessions, per ECU, in the settings; display only: nothing here
     * reads them to learn, decide, limit or write. Done is this session's own judgement and is not kept.
     */
    final VeCellMemory marks;
    /** [tag:ve_cell_marks] The marks' times and the pace of their saves, epoch milliseconds; tests set their own. */
    java.util.function.LongSupplier marksClock = System::currentTimeMillis;

    /** A pane whose settings are not saved. */
    public VeAutotunePane(UIContext context) {
        this(context, new Node());
    }

    VeAutotunePane(UIContext context, Node settings) {
        this(context, settings, () -> {
        });
    }

    /**
     * @param settings where the limits are saved and read from, as the console's other preferences
     * @param saveSettings writes the preferences to disk; run whenever this pane changed them
     */
    public VeAutotunePane(UIContext context, Node settings, Runnable saveSettings) {
        super(new BorderLayout(com.formdev.flatlaf.util.UIScale.scale(VeCockpit.GAP),
            com.formdev.flatlaf.util.UIScale.scale(VeCockpit.GAP)));
        this.context = context;
        this.settings = settings;
        this.saveSettings = saveSettings;
        manualNow = context.tuneWriteSettings.isManual();
        context.tuneWriteSettings.addListener(() -> manualNow = context.tuneWriteSettings.isManual());
        marks = new VeCellMemory(settings);
        limits = VeLimits.load(settings);
        debts = new VeTrimDebts(settings);
        loadDebt();
        limitsPanel = new VeLimitsPanel(limits, VeLimits.damaged(settings), this::setLimits);
        tableView = new VeTableView(settings, saveSettings);
        settingsSection = new VeSettingsSection(settings, saveSettings, limitsPanel, limitsLine);
        // [tag:ve_lean_rescue] Switched off: a trim write still waiting on the link is not sent any more.
        settingsSection.rescue.addItemListener(e -> {
            if (!settingsSection.rescue.isSelected() && trimClear != null) {
                trimClear.stop();
            }
        });
        introCard = new VeIntroCard(settings, saveSettings, () -> {
            introWanted = false;
            showIntro();
        });
        introCard.whatStartDoes.addActionListener(e -> showWhatStartDoes());
        introCard.foldChanged = this::nameHowItWorks;
        resultCard = new VeResultCard(this::closeResult, () -> reportGuarded(this::saveReport), this::showResultCells);
        resultCard.setVisible(false);
        // [tag:ve_readout_smoothing] Display only: it acts at once, also while live tuning writes, and starts fresh.
        settingsSection.readout.addItemListener(e -> {
            for (Preview preview : previews) {
                preview.readout.setMode(readoutMode());
            }
            showStatus();
        });
        settingsSection.toggled = this::showIntro;
        settingsSection.kept = this::keptForBody;
        // [tag:ve_wait_for_warm] The setting acts on the frames that come after it changes; it is locked while live
        // tuning writes, so a session keeps the value it started with.
        settingsSection.waitForWarm.addItemListener(e -> {
            if (engine != null) {
                engine.waitForWarm = waitForWarmOn();
            }
            if (!previews.isEmpty() && !latest.isEmpty()) {
                shownEnrichment = shownEnrichment.next(previews.get(0).tune.enrichment(latest)
                    .withWaitSetting(waitForWarmOn()));
            }
            showStatus();
        });
        // [tag:ve_fixed_status_height] Live tuning's state and the cells' state: the lines a running session needs
        // are kept from the start, and no line that goes moves the table. What moves it at Stop is the result card, which
        // opens above it ([tag:ve_result_card]).
        sessionArea.setReservedLines(SESSION_LINES);
        sessionArea.setKeepsHeight(true);
        // [tag:ve_fixed_status_height] No line kept free here: the session area keeps the two that a session needs,
        // so the table keeps its rows on a low screen; once a message came its lines stay at this width.
        messageArea = new VeMessageArea(0, trimClearState, applyState, dataState, noteState, closedLoopNote,
            slowState, copyState);
        messageArea.setKeepsHeight(true);
        messageArea.setOwnLine(trimClearState);
        messageArea.setOwnLine(noteState);
        messageArea.setOwnLine(closedLoopNote);
        messageArea.setOwnLine(slowState);
        messageArea.setOwnLine(copyState);
        notLearnedArea.setKeepsHeight(true);
        int border = com.formdev.flatlaf.util.UIScale.scale(VeCockpit.GAP);
        setBorder(BorderFactory.createEmptyBorder(border, border, border, border));
        actionsRow = actions();
        add(actionsRow, BorderLayout.NORTH);
        burnArea.setTextStyle(Font.BOLD, BURN_LINE_SCALE);
        messages.add(burnArea);
        messages.add(sessionArea);
        messages.add(messageArea);
        messages.add(notLearnedArea);
        body.add(cockpit);
        body.add(introCard);
        body.add(resultCard);
        body.add(tableView);
        body.add(messages);
        add(body, BorderLayout.CENTER);
        add(settingsSection, BorderLayout.SOUTH);
        // The target box, the counts and the session line follow the tables shown and their view at once, also without
        // new data: a view may show other tables ([tag:ve_joint_table]).
        List<AbstractButton> choices = new ArrayList<>(Arrays.asList(tableView.cylinders));
        choices.addAll(tableView.views.values());
        for (AbstractButton button : choices) {
            button.addActionListener(e -> SwingUtilities.invokeLater(() -> {
                showSession(false);
                showCockpit();
            }));
        }
        restore.setEnabled(false);
        showLimitsLine();
        showIntro();
        collect.addItemListener(e -> {
            if (collect.isSelected()) {
                // Collecting outside live tuning is a preview for Apply.
                previewed = !liveActive() && livePending == null;
                // [tag:ve_result_card] Preview only; a live Start passes here too and closes it itself anyway.
                closeResult();
            }
            updateButtons();
            if (!collect.isSelected() && !liveActive()) {
                readTrims();
            }
            updateApply();
        });
        start.addActionListener(e -> {
            takeTypedFilters();
            if (startReading()) {
                return;
            }
            // [tag:ve_result_line] Start also ends the data line of the last tune change; Stop only the results.
            actionStarted(!liveActive());
            if (liveActive()) {
                // Stop ends collecting and writing together.
                collect.setSelected(false);
                stopLive();
            } else {
                // A preview running now pauses first.
                collect.setSelected(false);
                startLive();
            }
        });
        preview.addActionListener(e -> {
            takeTypedFilters();
            if (startReading()) {
                // [tag:ve_start_at_once] The last press wins, and this one asks for no writing.
                dropStartRead();
                updateButtons();
                updateApply();
            }
            startWaits = null;
            setLiveNote(null);
            if (!liveActive() && livePending == null) {
                collect.setSelected(!collect.isSelected());
            }
        });
        restore.addActionListener(e -> {
            takeTypedFilters();
            actionStarted(false);
            restoreStart();
        });
        context.addTuneBurnTakenListener(this::onBurned);
        burn.addActionListener(e -> {
            takeTypedFilters();
            if (!burning() && !tuneUnread()) {
                burnTune();
            }
        });
        reset.addActionListener(e -> {
            takeTypedFilters();
            actionStarted(true);
            resetData();
        });
        apply.addActionListener(e -> {
            takeTypedFilters();
            actionStarted(false);
            applyChanges();
        });
        moveTrims.addActionListener(e -> {
            takeTypedFilters();
            actionStarted(false);
            moveTrimsPressed();
        });
        tableView.marksCleared = cells -> {
            actionStarted(false);
            setLiveNote(marksClearedText(cells));
        };
        details.addActionListener(e -> {
            takeTypedFilters();
            openDetails.run();
        });
        howItWorks.addActionListener(e -> {
            takeTypedFilters();
            // [tag:ve_checklist_fold] The folded card says nothing of how it works: it opens instead of going away.
            introWanted = !introCard.isVisible() || introCard.isFolded();
            introCard.open(true);
            showIntro();
        });
        updateButtons();
        updateApply();
        addHierarchyListener(e -> {
            if ((e.getChangeFlags() & HierarchyEvent.SHOWING_CHANGED) != 0) {
                showingChanged(isShowing());
            }
            if ((e.getChangeFlags() & HierarchyEvent.DISPLAYABILITY_CHANGED) != 0 && !isDisplayable()) {
                Window window = SwingUtilities.getWindowAncestor(this);
                displayabilityLost(window != null && window.isVisible());
            }
        });
    }

    /**
     * The tab showed or was hidden; tests call it, as the pane never shows headless. Hiding the tab is no Stop: live
     * tuning, and a Start that waits for the move of the learned trims, go on exactly as on the tab. Otherwise a hidden
     * pane rests, and a preview's collecting goes on when the tab shows again.
     */
    void showingChanged(boolean showing) {
        hidden = !showing;
        if (showing) {
            engineWatch.start();
            // Before anything is said of a cell: also where no frame comes, without a link or with an edit to write.
            countUnseenRun();
            refresh();
            timer.start();
        } else {
            cockpit.target.setGliding(false);
            restIfHiddenAndIdle();
        }
    }

    /** The tab is hidden; false until it is first hidden. */
    private boolean hidden;

    /** Live tuning writes or waits to begin, so the pane keeps taking frames and ticking also while hidden. */
    private boolean tunesLive() {
        return liveActive() || livePending != null;
    }

    /**
     * [tag:ve_start_at_once] Start waits for its own trim read: a press meanwhile does nothing, as the next one would be
     * Stop. The read of Move trims or Apply is another one ({@link #applyReading}): Start then says why it cannot start.
     */
    private boolean startReading() {
        return applyReading && startRead == applyRead;
    }

    /** [tag:ve_start_at_once] Drops the Start that waits for its trim read: the answer still out counts no more. */
    private void dropStartRead() {
        applyRead++;
        applyReading = false;
    }

    /**
     * A hidden pane that does not tune live (also once live tuning ended while hidden, for any reason) stops its
     * timer and takes no frames until the tab shows again; a Start that waits for its trim read keeps it going. A Burn
     * that Stop still owes goes out first, one in doubt is settled first, and a check of the learned trims that started
     * is taken in first.
     */
    private void restIfHiddenAndIdle() {
        if (restsHidden()) {
            timer.stop();
            removeListener();
        }
    }

    /** The tab is hidden and does not look at the ECU or its tune until it shows again. */
    private boolean restsHidden() {
        return hidden && !tunesLive() && !startReading() && startWaits == null && !burnDue && burnWaits == null
            && !clearSave.owes() && !burnInDoubt() && !debtCheckRuns;
    }

    /**
     * [tag:ve_ecu_restart] A live frame confirms a Burn, or only the tune the ECU came up with tells what it did. Later
     * its RAM may hold that VE again, loaded or typed in and not burned, so a hidden tab looks until it has seen one of
     * the two. Without tables no frame comes, and a tab that was closed does not look.
     */
    private boolean burnInDoubt() {
        return burnDoubt != null && timer.isRunning() && !previews.isEmpty() || burnTakenBack != null
            || storedDebt != null && storedDebt.burnIsUnsure();
    }

    /**
     * The tab's title label carries {@link #LIVE_TAB_MARKER} while live tuning runs or waits to begin; the tab's own
     * title stays the key. The label is the tab component, or the first label inside it.
     */
    private void showTabMarker() {
        if (!(getParent() instanceof JTabbedPane)) {
            return;
        }
        JTabbedPane tabs = (JTabbedPane) getParent();
        int index = tabs.indexOfComponent(this);
        JLabel label = index < 0 ? null : firstLabel(tabs.getTabComponentAt(index));
        if (label == null) {
            return;
        }
        String title = tabs.getTitleAt(index) + (tunesLive() ? LIVE_TAB_MARKER : "");
        if (!title.equals(label.getText())) {
            label.setText(title);
        }
    }

    @Nullable
    private static JLabel firstLabel(@Nullable Component component) {
        if (component instanceof JLabel) {
            return (JLabel) component;
        }
        if (component instanceof Container) {
            for (Component child : ((Container) component).getComponents()) {
                JLabel label = firstLabel(child);
                if (label != null) {
                    return label;
                }
            }
        }
        return null;
    }

    static final String REVIEW_PAUSE = VeLiveWriter.REVIEW_PAUSE;
    /** The data line after a loaded tune ended live tuning. */
    static final String TUNE_LOADED_DATA = "Collected data cleared: a tune was loaded in Tuning.";
    static final String TUNE_LOADED = "Live tuning stopped: a tune was loaded in Tuning. Press Start to tune on from "
        + "it.";
    static final String ANOTHER_ECU = "Live tuning stopped: another ECU is connected.";
    static final String ANOTHER_ECU_DATA = "Collected data cleared: another ECU is connected.";
    static final String STRUCTURAL = "Live tuning stopped: %s changed in the tune, so the VE cells no longer mean what "
        + "they meant at Start. Press Start to tune on from here.";
    static final String TRIMS_COUNTED_CHANGED = "Live tuning stopped: the tune changed whether the ECU adds its "
        + "learned trims to the fuel, which live tuning counted from Start. Press Start to tune on from here.";
    static final String SUSPEND_CHANGED = "Live tuning stopped: the tune changed \"Suspend corrections after VE "
        + "edits\", which live tuning kept from Start. Press Start to tune on from here.";
    static final String CONSOLE_CLOSED = "the console closed";
    static final String TAB_CLOSED = "the VE Autotune tab was closed";
    /** Whether the pane is in a window now; tests, where the pane never is, say so themselves. */
    BooleanSupplier displayable = this::isDisplayable;

    /**
     * The pane left its window; tests call it, as the pane is never in one headless. A window that is no longer open
     * is being disposed (Exit hides the console's window, then disposes it, before the console saves its preferences
     * and exits): live tuning ends now, as Stop ends it. In a window that stays open the pane is being moved, as a tab
     * dragged to a new place is taken out and put back at once: live tuning goes on, unless the pane is still out of
     * every window once that is done.
     *
     * @param windowOpen the window the pane was in is still open
     */
    void displayabilityLost(boolean windowOpen) {
        if (!windowOpen) {
            closed(CONSOLE_CLOSED);
            return;
        }
        SwingUtilities.invokeLater(() -> {
            if (!displayable.getAsBoolean()) {
                closed(TAB_CLOSED);
            }
        });
    }

    /**
     * Ends live tuning as Stop does, drops a Start that waits for the move, and rests. A Burn that Stop still owes is
     * dropped: the ECU's flash keeps the VE it had, and the console's exit question offers the Burn. Burning here, ahead
     * of a save the ECU has not answered, could put a lowered VE under the old trims
     * ([tag:ve_trim_clear_save_owed]).
     */
    private void closed(String why) {
        hidden = true;
        burnDue = false;
        burnWaits = null;
        flushMarks();
        if (liveActive()) {
            liveNote = null;
            collect.setSelected(false);
            endLive("Live tuning stopped: " + why + ".");
        } else if (livePending != null) {
            // The move of the learned trims goes on; live writing does not begin.
            livePending = null;
            setLiveNote("Live tuning did not start: " + why + ".");
            updateButtons();
            updateApply();
        } else if (startReading()) {
            dropStartRead();
            setLiveNote("Live tuning did not start: " + why + ".");
            updateButtons();
            updateApply();
        }
        clearSave.last();
        ecuWatch.stop();
        timer.stop();
        removeListener();
        cockpit.target.setGliding(false);
    }

    /** The pane takes live frames now. */
    boolean listensForTests() {
        return listener != null;
    }

    /**
     * The operator changed the limits. While live tuning writes the panel lets only the leave-alone band change; the
     * session keeps the limits of its Start, and the band counts at once through the tables ([tag:ve_band_live]).
     */
    private void setLimits(VeLimits limits) {
        this.limits = limits;
        saving(settings, () -> limits.save(settings));
        for (Preview preview : previews) {
            preview.tune.setLimits(limits);
            preview.tune.setBandInForce(limits.doneWithinPercent);
        }
        tableView.refresh();
        showLimitsLine();
        updateApply();
    }

    private void showLimitsLine() {
        // The leave-alone band always, the default too ([tag:ve_autotune_done_within]).
        limitsLine.setText("Limits: " + limits.stepText() + "; " + limits.sessionText() + limits.doneWithinText() + ".");
        limitsLine.setToolTipText(VeLiveWindow.html("A cell's fuel changes once it has enough steady data, by at most "
            + limits.stepText() + ", and over one session by at most " + limits.sessionText() + ". A cell that reads "
            + "closer to its target than ± " + VeLimits.number(limits.doneWithinPercent) + " % AFR error is not "
            + "corrected and shows as done. Open Settings to change these limits or the band."));
    }

    /** [tag:ve_space_key] A click takes the keyboard from no field: a filter's limit still being typed counts here. */
    private void takeTypedFilters() {
        for (VeFilterRow check : checks) {
            check.takeTyped();
        }
    }

    /** The actions: one primary button, the others quieter, in two groups; How it works and Details at the right. */
    private JComponent actions() {
        start.putClientProperty(com.formdev.flatlaf.FlatClientProperties.STYLE_CLASS, "primary");
        start.setFont(start.getFont().deriveFont(Font.BOLD));
        start.setMnemonic(KeyEvent.VK_S);
        // [tag:ve_start_at_once] Start and Stop are one button and Stop burns: the second click of a double-click counts
        // for nothing.
        start.setMultiClickThreshhold(500);
        preview.setMnemonic(KeyEvent.VK_P);
        apply.setMnemonic(KeyEvent.VK_Y);
        restore.setMnemonic(KeyEvent.VK_R);
        burn.setMnemonic(KeyEvent.VK_B);
        reset.setMnemonic(KeyEvent.VK_D);
        details.setMnemonic(KeyEvent.VK_I);
        howItWorks.setMnemonic(KeyEvent.VK_W);
        preview.setToolTipText(VeLiveWindow.html("Collects data and shows the proposed VE without writing anything. "
            + "Apply to ECU writes it afterwards."));
        restore.setToolTipText(VeLiveWindow.html(RESTORE_TIP));
        burn.setToolTipText(VeLiveWindow.html(BURN_TIP));
        reset.setToolTipText(VeLiveWindow.html("Discards all collected data; the VE stays as it is."));
        details.setToolTipText(VeLiveWindow.html("For experts: time not learned per reason, channels used, data per "
            + "table, and every message in full."));
        howItWorks.setToolTipText(VeLiveWindow.html("Shows the checklist before a session and how to ride."));
        // How it works is a quiet link-like button; Details keeps its frame, as before.
        howItWorks.putClientProperty("JButton.buttonType", "borderless");
        for (AbstractButton quiet : new AbstractButton[]{preview, apply, burn, restore, reset, moveTrims, details}) {
            // Disabled ones read as disabled also on the dark theme ([style]Button.veAction there).
            quiet.putClientProperty(com.formdev.flatlaf.FlatClientProperties.STYLE_CLASS, "veAction");
        }
        // [tag:ve_space_key] A tap on the space bar must not stop or start live tuning, nor write, burn or discard. A
        // click leaves the keyboard where it was, but it reaches these buttons in other ways too: Alt with the letter,
        // the tab opened from one that had it, a dialog or a card that closes, a button or field that goes off. So the
        // space bar does nothing at them; Alt with the letter, Tab with Enter and a screen reader's press stay.
        for (AbstractButton acting : new AbstractButton[]{start, preview, apply, burn, restore, reset, moveTrims}) {
            acting.getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0), "none");
            acting.getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0, true), "none");
            acting.setRequestFocusEnabled(false);
        }
        howItWorks.setRequestFocusEnabled(false);
        details.setRequestFocusEnabled(false);
        int gap = com.formdev.flatlaf.util.UIScale.scale(VeCockpit.GAP);
        JPanel actions = new JPanel(new BorderLayout(gap, 0));
        // Wraps, so that a button the row has no room for (Move trims at 150 % on 1280 x 720) goes to a second line
        // instead of being cut off.
        JPanel left = new JPanel(new com.rusefi.ui.util.WrapLayout(FlowLayout.LEADING, gap, 0));
        left.add(start);
        left.add(preview);
        // Twice the gap between collecting and what changes the ECU's VE afterwards.
        left.add(Box.createHorizontalStrut(0));
        left.add(apply);
        left.add(burn);
        left.add(restore);
        left.add(reset);
        left.add(moveTrims);
        JPanel right = new JPanel(new FlowLayout(FlowLayout.TRAILING, gap, 0));
        right.add(howItWorks);
        right.add(details);
        actions.add(left, BorderLayout.CENTER);
        actions.add(right, BorderLayout.EAST);
        return actions;
    }

    /** The cards are over the table at full width, the rest of the cockpit a narrow column beside it. */
    boolean cockpitLow() {
        return cockpit.isSide();
    }

    /** The pane shows the cockpit as a column at the right of the table now; else as a strip above it. */
    boolean cockpitWide() {
        return cockpit.isWide();
    }

    /**
     * Wide: the cockpit column takes the body's full height at the right, the table area all room left of it, the
     * checklist above the table and the messages under it. Narrow: the cockpit as a strip, then the checklist, then the
     * table, full width. The pane is wide only when the column leaves the table every column without scrolling sideways
     * and has the height for its live numbers, cards, target box and counts whole ([tag:ve_cockpit_column_floor]). The
     * messages always sit below the table: they grow downwards into the table's room, so the
     * table's top edge never moves when a message appears, changes or goes. The checklist never covers the choices nor,
     * where there is room for both, the table's axis and first row: with less room than it needs it scrolls inside. The
     * result card stands where the checklist does, never beside it, scrolls inside the same way, and takes no part in
     * the choice of the arrangement ([tag:ve_result_card]). {@link #pick} makes that choice.
     */
    private final class Body implements LayoutManager {
        /**
         * The width the table needs to show every column: the shown tables', else the last tables', else a usual
         * 24-column table's, so that connecting does not switch the arrangement.
         */
        private int tableWidth = Math.round(TYPICAL_TABLE_WIDTH * VeCellTarget.unit());
        /** What {@link #pick} says: the cockpit is the column at the right of the table. */
        private boolean wide;
        /** The cards are over the table at full width, the rest of the cockpit a narrow column beside it. */
        private boolean low;
        /** Then the choices do not fit beside that column: they are above both. */
        private boolean across;
        /** The table has fewer than {@link #FEW_ROWS} rows: see there. */
        private boolean tight;
        /** The height the arrangement leaves for the choices and the table while the messages say little. */
        private int tableSpace;
        /** [tag:ve_not_learned_note] The pane is low: beside the column or under the strip it has few rows. */
        private boolean fewRows;

        @Override
        public void addLayoutComponent(String name, Component comp) {
        }

        @Override
        public void removeLayoutComponent(Component comp) {
        }

        @Override
        public Dimension preferredLayoutSize(Container parent) {
            Dimension table = tableView.getPreferredSize();
            Dimension side = cockpit.getPreferredSize();
            int intro = introCard.isVisible() ? introCard.getPreferredSize().height : 0;
            int gap = com.formdev.flatlaf.util.UIScale.scale(VeCockpit.GAP);
            // [tag:ve_result_card] Never both: the card waits for the checklist.
            intro += resultCard.isVisible() ? resultCard.getPreferredSize().height : 0;
            int below = messages.getPreferredSize().height;
            return cockpit.isWide()
                ? new Dimension(table.width + gap + side.width, Math.max(side.height, intro + table.height + gap + below))
                : new Dimension(Math.max(table.width, side.width), side.height + gap + intro + table.height + gap
                + below);
        }

        @Override
        public Dimension minimumLayoutSize(Container parent) {
            return new Dimension(0, 0);
        }

        @Override
        public void layoutContainer(Container parent) {
            int width = parent.getWidth();
            int height = parent.getHeight();
            int gap = com.formdev.flatlaf.util.UIScale.scale(VeCockpit.GAP);
            // Close under the table, and close under the strip: on a low screen every row of the table counts.
            int small = com.formdev.flatlaf.util.UIScale.scale(VeCockpit.SMALL);
            pick(width, height);
            cockpit.setArrangement(wide, low);
            tableView.setTight(tight);
            int side = cockpit.columnWidth();
            // The column takes the body's full height; the messages stay under the table.
            int messagesWidth = wide ? Math.max(0, width - side - gap) : width;
            giveLines(messagesWidth, width);
            int messagesHeight = messagesHeight(messagesWidth);
            int above = Math.max(0, height - messagesHeight - small);
            messages.setBounds(0, above + small, messagesWidth, messagesHeight);
            int left = width;
            int y = 0;
            // The choices' height where they are above the narrow column too and not in the table's own view.
            int choices = 0;
            if (!across) {
                tableView.takeBar();
            }
            if (wide) {
                cockpit.setBounds(width - side, 0, side, height);
                left = Math.max(0, width - side - gap);
            } else if (low) {
                if (statusStrip.getParent() != body) {
                    // First, so that in the lowest pane the cards lie over the messages and not under them.
                    body.add(statusStrip, 0);
                }
                int cards = statusStrip.getPreferredSize().height;
                statusStrip.setBounds(0, 0, width, cards);
                y = cards + small;
                if (across) {
                    JComponent bar = tableView.bar();
                    if (bar.getParent() != body) {
                        body.add(bar);
                    }
                    choices = bar.getPreferredSize().height;
                    bar.setBounds(0, y, width, choices);
                    y += choices + tableView.choicesGap();
                }
                int column = cockpit.sideWidth();
                cockpit.setBounds(width - column, y, column, Math.max(0, above - y));
                left = Math.max(0, width - column - gap);
            } else {
                int strip = cockpit.getPreferredSize().height;
                cockpit.setBounds(0, 0, width, strip);
                y = strip + small;
            }
            // What the table's own view needs for its choices, if it has them, and its first row.
            int firstRow = tableView.heightFor(ROWS_UNDER_CHECKLIST) - (across ? choices + tableView.choicesGap() : 0);
            if (introCard.isVisible()) {
                // The checklist takes what the table's choices and first row leave; short of that, it keeps its
                // caption row with Hide and a line, and the table keeps at least its choices.
                int room = above - y - gap - firstRow;
                int intro = Math.min(introCard.heightFor(left), room);
                if (intro < introCard.getMinimumSize().height) {
                    // No room for both: before a session the checklist matters more than an empty table's first
                    // row, so it takes all but the choices.
                    intro = Math.min(introCard.heightFor(left), above - y - gap - tableView.choicesHeight()
                        + choices);
                }
                intro = Math.max(0, intro);
                introCard.setBounds(0, y, left, intro);
                y += intro + gap;
            }
            if (resultCard.isVisible()) {
                // [tag:ve_result_card] The card takes what the table's choices and first row leave, and never less than
                // its title row and one line: the rest of its text scrolls. The table gets all that is left.
                int room = Math.max(0, above - y - gap);
                int card = Math.min(room, Math.min(resultCard.heightFor(left), Math.max(
                    resultCard.getMinimumSize().height, room - firstRow)));
                resultCard.setBounds(0, y, left, card);
                y += card + gap;
            }
            tableView.setBounds(0, y, left, Math.max(0, above - y));
        }

        /**
         * [tag:ve_arrangement_choice] Where the cockpit goes in a body of this size. The choice follows from the pane's
         * size, the font and its scale, the tables, and how high the actions and the Settings are; never from what
         * shows now, what the cards and messages say or how many cells are counted. An arrangement picked by its own
         * looks undoes itself at the next layout, and the cards would jump while live data comes in. So every measure
         * here is that of the arrangement asked about, whichever shows.
         */
        private void pick(int width, int height) {
            int gap = com.formdev.flatlaf.util.UIScale.scale(VeCockpit.GAP);
            int small = com.formdev.flatlaf.util.UIScale.scale(VeCockpit.SMALL);
            readTableWidth();
            // The column gives the table the room it needs, down to its narrowest.
            cockpit.setRoom(width - gap - tableWidth);
            cockpit.setStripRoom(width);
            wide = VeCockpit.wideFor(VeAutotunePane.this.getWidth())
                && tableWidth <= width - cockpit.columnWidth() - gap && height >= cockpit.columnFloor(false);
            low = false;
            across = false;
            tight = false;
            int above = height - leastMessages() - small;
            if (wide) {
                tableSpace = above;
                // In a small font only: in others the column alone asks for a higher pane than that.
                fewRows = above < tableView.heightFor(LOW_ROWS, width - cockpit.columnWidth() - gap, false);
                return;
            }
            int stripSpace = above - cockpit.stripHeightWithCards() - small;
            int lowSpace = above - statusStrip.inlineHeight() - small;
            int beside = width - cockpit.sideWidth() - gap;
            // Low as well as narrow: the strip would leave the table only a few rows. The cards then take the full
            // width over the table with one sentence line, where every problem fits whole, and the live numbers, the
            // target box and the counts a narrow column beside the table.
            // [tag:ve_sentence_lines] In a font whose problems need more lines the strip takes the table's room: the
            // caption of the choices then gives way, as it does wherever their row is short.
            int choices = tableView.usualChoicesWidth(statusStrip.stripLines() <= VeStatusStrip.SENTENCE_LINES);
            fewRows = stripSpace < tableView.heightFor(LOW_ROWS, width, false);
            low = fewRows && lowSpace > stripSpace
                && lowSpace >= cockpit.sideFloor() && beside >= choices;
            across = beside < tableView.leastChoicesWidth();
            boolean tables = tableView.readableWidth() > 0;
            if (!low && tables && statusStrip.inlineReadsWhole()
                && stripSpace < tableView.heightFor(FEW_ROWS, width, false)) {
                // [tag:ve_few_rows] Also where only the live numbers have room beside the table, if that leaves it a
                // row, and in a pane so low that the strip would cut the cards.
                low = lowSpace >= tableView.heightFor(1, across ? width : beside, true)
                    || height < cockpit.stripHeightWithCards();
            }
            across &= low;
            tableSpace = low ? lowSpace : stripSpace;
            tight = tables && tableSpace < tableView.heightFor(FEW_ROWS, tableRoom(width), false);
        }

        /** The width of the choices where the cockpit is no column at the right. */
        private int tableRoom(int width) {
            return low && !across ? Math.max(0, width - cockpit.sideWidth()
                - com.formdev.flatlaf.util.UIScale.scale(VeCockpit.GAP)) : width;
        }

        /** [tag:ve_few_rows] The messages keep lines free only where the table has rows enough without them. */
        private void giveLines(int messagesWidth, int width) {
            int kept = messagesHeight(messagesWidth, true) - leastMessages();
            boolean gives = !wide && tableSpace - kept < tableView.heightFor(FEW_ROWS, tableRoom(width), tight);
            for (VeMessageArea area : new VeMessageArea[]{burnArea, sessionArea, messageArea}) {
                area.setGivesWay(gives);
            }
            // [tag:ve_not_learned_note] Where the note shows, the table keeps two rows, also under a card over it. Low,
            // it never does; so this width is the table's too.
            int card = introCard.isVisible() ? introCard.heightFor(messagesWidth)
                : resultCard.isVisible() ? resultCard.heightFor(messagesWidth) : 0;
            int note = notLearnedArea.heightAt(messagesWidth, true)
                + (card > 0 ? card + com.formdev.flatlaf.util.UIScale.scale(VeCockpit.GAP) : 0);
            notLearnedArea.setVisible(!fewRows && tableSpace - kept - note >= tableView.heightFor(FEW_ROWS,
                messagesWidth, false));
        }

        /** The messages' height at this width with the lines they keep free, or without. */
        private int messagesHeight(int width, boolean kept) {
            return burnArea.heightAt(width, kept) + sessionArea.heightAt(width, kept)
                + messageArea.heightAt(width, kept);
        }

        /** The height the messages always take. */
        private int leastMessages() {
            return burnArea.leastHeight() + sessionArea.leastHeight() + messageArea.leastHeight();
        }

        /**
         * [tag:ve_grown_column] Whether the table keeps beside a column this wide what it has beside the usual one:
         * every column of cells whole, both cylinders side by side, and both one above the other. Those hang on single
         * lines of text only in a pane just high enough for them ({@link #stackedFrom}): elsewhere no line counts.
         * @param width  the body's
         * @param height the pane's
         */
        private boolean keepsTables(int width, int height, int column) {
            readTableWidth();
            int beside = width - com.formdev.flatlaf.util.UIScale.scale(VeCockpit.GAP);
            int usual = beside - VeCockpit.widest(0);
            int left = beside - column;
            int both = tableView.sideBySideWidth();
            if (left < tableWidth || usual >= both && left < both) {
                return false;
            }
            return both == 0 || left >= both || height < stackedFrom(usual, false) || height >= stackedFrom(left, true);
        }

        /**
         * The pane height from which two tables stand one above the other beside the column, this wide: with the fewest
         * lines of text around them, or with the most, whatever they say now. The legend takes a line of its own where
         * it does not fit beside the choices, the session's result a third one where it is long for the width, and a
         * message one more. The actions and the folded Settings have one line each.
         */
        private int stackedFrom(int width, boolean most) {
            int small = com.formdev.flatlaf.util.UIScale.scale(VeCockpit.SMALL);
            int lines = !most ? SESSION_LINES : 1 + Math.max(SESSION_LINES, sessionArea.wrapped(longestSession(),
                sessionArea.getFontMetrics(sessionArea.getFont()), width).size());
            Insets insets = getInsets();
            return insets.top + start.getPreferredSize().height + 2 * ((BorderLayout) getLayout()).getVgap()
                + tableView.stackedHeight(tableView.oneRowWidths()[most ? 1 : 0] > width) + small
                + burnArea.getFontMetrics(burnArea.getFont()).getHeight()
                + lines * sessionArea.getFontMetrics(sessionArea.getFont()).getHeight()
                + settingsSection.getPreferredSize().height + insets.bottom;
        }

        private void readTableWidth() {
            if (tableView.readableWidth() > 0) {
                tableWidth = tableView.readableWidth();
            }
        }

        /** The messages' height when they wrap at this width. */
        private int messagesHeight(int width) {
            if (messages.getWidth() != width) {
                messages.setSize(width, messages.getHeight());
                messages.doLayout();
            }
            return messages.getPreferredSize().height;
        }

        /**
         * The least height of the body: the cockpit (column, strip, or cards and column) whole, the messages, and
         * beside or under a strip the table's choices with its first row, and above that the result card's least height
         * while it shows. The column runs beside the messages. [tag:ve_arrangement_choice] It is that of the
         * arrangement the body has at this height, not of the one it has now.
         * @param most the body's height with the open Settings shut out
         */
        int floor(int width, int most) {
            int gap = com.formdev.flatlaf.util.UIScale.scale(VeCockpit.GAP);
            int small = com.formdev.flatlaf.util.UIScale.scale(VeCockpit.SMALL);
            int result = resultCard.isVisible() ? resultCard.getMinimumSize().height + gap : 0;
            pick(width, most);
            if (wide) {
                return Math.max(cockpit.columnFloor(keepsTarget()), messagesHeight(Math.max(0, width
                    - cockpit.columnWidth() - gap), true) + small + tableView.heightFor(ROWS_UNDER_CHECKLIST,
                    width - cockpit.columnWidth() - gap, false) + result);
            }
            int below = messagesHeight(width, true) + small;
            boolean over = width - cockpit.sideWidth() - gap < tableView.leastChoicesWidth();
            int choices = over ? tableView.choicesHeight(width, true) + tableView.choicesGap() : 0;
            int table = tableView.heightFor(ROWS_UNDER_CHECKLIST, over ? width : width - cockpit.sideWidth() - gap,
                over);
            int least = statusStrip.inlineHeight() + small + Math.max(cockpit.sideFloor() + choices, table + result)
                + below;
            pick(width, least);
            return low ? least : cockpit.stripHeightWithCards() + small + tableView.heightFor(ROWS_UNDER_CHECKLIST,
                width, false) + result + below;
        }
    }

    /**
     * [tag:ve_grown_column] The column's size first: what the open Settings leave the rest is counted with it. Open
     * Settings take the height it grows by: the column has its usual size then.
     */
    @Override
    public void doLayout() {
        Insets insets = getInsets();
        cockpit.growFor(getWidth(), settingsSection.isOpen() ? 0 : getHeight(), column -> ((Body) body.getLayout())
            .keepsTables(getWidth() - insets.left - insets.right, getHeight(), column));
        super.doLayout();
    }

    /** One below the other, each at full width and as high as it asks. */
    private static final class Stacked implements LayoutManager {
        @Override
        public void addLayoutComponent(String name, Component comp) {
        }

        @Override
        public void removeLayoutComponent(Component comp) {
        }

        @Override
        public Dimension preferredLayoutSize(Container parent) {
            Dimension size = new Dimension();
            for (Component child : parent.getComponents()) {
                if (!child.isVisible()) {
                    continue;
                }
                Dimension each = child.getPreferredSize();
                size.width = Math.max(size.width, each.width);
                size.height += each.height;
            }
            return size;
        }

        @Override
        public Dimension minimumLayoutSize(Container parent) {
            return preferredLayoutSize(parent);
        }

        @Override
        public void layoutContainer(Container parent) {
            int y = 0;
            for (Component child : parent.getComponents()) {
                if (!child.isVisible()) {
                    continue;
                }
                int height = child.getPreferredSize().height;
                child.setBounds(0, y, parent.getWidth(), height);
                y += height;
            }
        }
    }

    /** A 24-column VE table's readable width at 100 %, until the pane has tables of its own. */
    static final int TYPICAL_TABLE_WIDTH = 939;

    /**
     * Below this many rows of the table under the strip, a narrow pane that is also low puts the cards over it. Counted
     * in readable rows under the header row alone, so it includes what the RPM name's own row once took.
     */
    static final int LOW_ROWS = 7;

    /**
     * [tag:ve_few_rows] With fewer rows than these left for the table in a pane that is not wide, everything but Stop,
     * the cylinder cards, the live numbers and the messages gives way to the rows: the strip to the cards over the
     * table also where the choices do not fit beside the narrow column, the legend's own row, and the lines that the
     * messages keep free.
     */
    static final int FEW_ROWS = 2;

    /** Rows of the table that stay in view under the checklist; it scrolls inside rather than cover them. */
    static final int ROWS_UNDER_CHECKLIST = 1;

    /**
     * The height the pane keeps for everything but the open Settings: its border, the buttons, the body's floor and the
     * Settings line. Open Settings give way to it, so that no cylinder card is ever cut and the target box stays
     * ([tag:ve_cockpit_column_floor]).
     */
    int keptForBody() {
        Insets insets = getInsets();
        int vgap = ((BorderLayout) getLayout()).getVgap();
        int others = insets.top + actionsRow.getPreferredSize().height + 2 * vgap + insets.bottom;
        return others + ((Body) body.getLayout()).floor(getWidth() - insets.left - insets.right,
            getHeight() - others - settingsSection.headerHeight());
    }

    /**
     * The checklist shows before the first session until hidden, and whenever How it works asks for it. Open Settings
     * hide it unless asked for: on a small screen both together leave no room for the table.
     */
    private void showIntro() {
        boolean show = introWanted != null ? introWanted
            : !sessionStarted && !VeIntroCard.hidden(settings) && !settingsSection.isOpen();
        if (introCard.isVisible() != show) {
            introCard.setVisible(show);
            revalidate();
            repaint();
        }
        nameHowItWorks();
        showResult();
        // Where the result card gives way to the checklist the cells' counts come back under the tables.
        showSession(false);
    }

    private void nameHowItWorks() {
        howItWorks.getAccessibleContext().setAccessibleName(introCard.isVisible() && !introCard.isFolded()
            ? "Hide how it works" : "Show how it works");
    }

    /**
     * [tag:ve_result_card] A step of the card. Whatever it throws drops the card and goes to the log: live tuning, the
     * Burn and the tables go on as without it.
     */
    private void guarded(Runnable step) {
        try {
            if (resultFailsForTests != null) {
                resultFailsForTests.run();
            }
            step.run();
        } catch (RuntimeException e) {
            result = null;
            report = null;
            showCard(false);
            try {
                tableView.clearOutline();
            } catch (RuntimeException again) {
                e.addSuppressed(again);
            }
            errorLog.accept(RESULT_FAILED, e);
        }
    }

    private void showCard(boolean show) {
        if (resultCard.isVisible() != show) {
            resultCard.setVisible(show);
            revalidate();
            repaint();
        }
    }

    /** [tag:ve_result_card] Stop pressed: the session's result, from what its summary counted. The next refresh shows it. */
    private void openResult() {
        guarded(() -> {
            VeLiveSession session = writer.session;
            int tables = session.tunes.size();
            String[] names = new String[tables];
            boolean[] chosen = new boolean[tables];
            boolean[][][] atLimit = new boolean[tables][][];
            double[][][] stillOff = new double[tables][][];
            boolean any = false;
            for (int t = 0; t < tables; t++) {
                VeAutotune tune = session.tunes.get(t);
                names[t] = VeTableView.cylinderName(tune.ve.title);
                chosen[t] = session.writable(t);
                any |= chosen[t];
                atLimit[t] = new boolean[tune.ve.y.length][tune.ve.x.length];
                stillOff[t] = new double[tune.ve.y.length][tune.ve.x.length];
            }
            for (VeLiveSession.LimitCell limit : session.limitCells()) {
                atLimit[limit.table][limit.row][limit.col] = true;
                stillOff[limit.table][limit.row][limit.col] = VeTableCells.stillOffError(session.tunes.get(limit.table),
                    limit.row, limit.col, limit.cell);
            }
            result = any ? new VeSessionResult(names, chosen, atLimit, stillOff) : null;
            report = null;
            if (any) {
                reportGuarded(() -> report = new VeSessionReport(session, ecu.connection(), marksClock.getAsLong(),
                    now(), Locale.getDefault(Locale.Category.FORMAT)));
            }
        });
    }

    /** [tag:ve_result_card] Counts again from the cells the table holds now, and shows or hides the card. */
    private void showResult() {
        guarded(() -> {
            VeTableCells cells = tableView.cells();
            if (result != null && cells != null) {
                VeCellNeed.Look[][][] looks = new VeCellNeed.Look[cells.tables.length][][];
                boolean[] learnable = new boolean[looks.length];
                for (int t = 0; t < looks.length; t++) {
                    VeCellNeed[][] need = cells.tables[t].need;
                    looks[t] = new VeCellNeed.Look[need.length][];
                    for (int row = 0; row < need.length; row++) {
                        looks[t][row] = new VeCellNeed.Look[need[row].length];
                        for (int col = 0; col < need[row].length; col++) {
                            looks[t][row][col] = need[row][col].look;
                        }
                    }
                    learnable[t] = previews.get(t).tune.stopMessage() == null;
                }
                result.update(looks, learnable, linkProblem == null && !tuneUnread());
                resultCard.setResult(result);
                reportGuarded(() -> takeReport(cells));
                resultCard.save.setEnabled(report != null && report.ready());
            }
            showCard(resultShows());
        });
    }

    /** [tag:ve_session_report] A fault costs the report alone: the card stays, and its Save report goes off. */
    private void reportGuarded(Runnable step) {
        try {
            if (reportFailsForTests != null) {
                reportFailsForTests.run();
            }
            step.run();
        } catch (RuntimeException e) {
            report = null;
            errorLog.accept(REPORT_FAILED, e);
        }
    }

    /**
     * [tag:ve_session_report] Takes the report again until nothing of its session is on its way any more: the last
     * write confirmed, the last readings judged and in the cells. It ends before that with the connection, with a
     * restart of the ECU, at an edit, which is none of the session's, and at the latest at {@link
     * VeSessionReport#until}, as without frames the last readings are never judged.
     */
    private void takeReport(VeTableCells cells) {
        if (report == null || report.settled() || writer == null || writer.session != report.session) {
            return;
        }
        boolean over = editedAfterStop || now() > report.until;
        if (!over) {
            report.take(cells, result);
        }
        Object connection = ecu.connection();
        if (over || connection == null || connection != report.connection || oldTune()
                || !writer.inFlight() && (engine == null || !engine.collectingPending()) && cells.current()) {
            report.settle();
        }
    }

    /**
     * [tag:ve_session_report] Save report pressed. Live data and the Burn go on under its windows, and whatever closes
     * the card meanwhile, the report asked for is the one that is saved. What came of it stands in the live line, not
     * in a window, which could cover a session that runs by then.
     */
    private void saveReport() {
        VeSessionReport saving = report;
        if (saving == null || !saving.ready() || startReading()) {
            return;
        }
        // A Start that waits for the ECU's trims must not begin under the window, where Stop cannot be pressed.
        reportEndedStart |= startWaits != null;
        startWaits = null;
        setLiveNote(null);
        File chosen = reportFile.apply(saving.fileName());
        File file = chosen == null || chosen.getName().toLowerCase(Locale.ROOT).endsWith(VeSessionReport.EXTENSION)
            ? chosen : new File(chosen.getParentFile(), chosen.getName() + VeSessionReport.EXTENSION);
        if (file != null && file.isDirectory()) {
            tellReport(reportNotSaved(file));
            return;
        }
        if (file == null || file.exists() && !reportReplace.confirm(this, file.getName()
                + " already exists. Replace it?")) {
            tellReport(REPORT_CANCELLED);
            return;
        }
        reportWork.execute(() -> {
            Exception failure = null;
            try {
                saving.write(file);
            } catch (IOException | RuntimeException e) {
                failure = e;
            }
            Exception failed = failure;
            SwingUtilities.invokeLater(() -> reportSaved(file, failed));
        });
    }

    @Nullable
    VeSessionReport reportForUnitTest() {
        return report;
    }

    private void reportSaved(File file, @Nullable Exception failure) {
        if (failure == null) {
            reportFolder = file.getParentFile();
            tellReport("Report saved: " + file.getName() + ".");
        } else {
            errorLog.accept("VE Autotune: the report was not saved", failure);
            tellReport(reportNotSaved(file));
        }
    }

    private static String reportNotSaved(File file) {
        return "The report was not saved: " + file.getName() + ". If it is open in another program, close it there, or "
            + "choose another name or folder.";
    }

    /** What is said already came after the press of Save report, so it stays, and this comes after it. */
    private void tellReport(String text) {
        String line = reportEndedStart ? text + " " + REPORT_ENDED_START : text;
        reportEndedStart = false;
        reportNote = reportNote == null ? line : reportNote + "  " + line;
        showLive();
    }

    @Nullable
    private File chooseReportFile(String name) {
        JFileChooser chooser = reportChooser(name);
        return chooser.showSaveDialog(this) == JFileChooser.APPROVE_OPTION ? chooser.getSelectedFile() : null;
    }

    /** The folder of the tune files is only looked up: Tuning goes on opening in the one it used last. */
    JFileChooser reportChooser(String name) {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle(VeResultCard.SAVE);
        chooser.setFileFilter(new FileNameExtensionFilter("Spreadsheet files (.csv)", "csv"));
        if (reportFolder == null) {
            TuneFileFolder.openIn(chooser);
        } else {
            chooser.setCurrentDirectory(reportFolder);
        }
        chooser.setSelectedFile(new File(chooser.getCurrentDirectory(), name));
        return chooser;
    }

    /** [tag:ve_result_card] The card shows, or will at the next refresh; the counts under the tables then wait. */
    private boolean resultShows() {
        return result != null && result.shows() && !introCard.isVisible();
    }

    /** [tag:ve_result_card] Closes the card for good. */
    private void closeResult() {
        guarded(() -> {
            if (result != null) {
                result = null;
                report = null;
                tableView.clearOutline();
                showResult();
                showSession(false);
            }
        });
    }

    /** [tag:ve_result_card] Outlines this line's cells in the To do view. */
    private void showResultCells(VeSessionResult.Line line) {
        guarded(() -> {
            if (result == null) {
                return;
            }
            List<List<int[]>> cells = new ArrayList<>();
            for (int t = 0; t < tableView.tableCount(); t++) {
                cells.add(result.cells(line, t));
            }
            tableView.showCells(cells);
            // After the layout that showCells asked for: a table that did not show has no size before it.
            SwingUtilities.invokeLater(() -> guarded(() -> {
                tableView.showOutlined();
                showCockpit();
            }));
        });
    }

    private void showDetails() {
        if (detailsWindow == null) {
            detailsWindow = new VeDetailsWindow(SwingUtilities.getWindowAncestor(this), VeDetailsWindow.TITLE,
                this::detailsText);
        }
        detailsWindow.open();
    }

    /** [tag:ve_start_at_once] Read only and beside the tab: Stop can always be pressed while it is open. */
    private void showWhatStartDoes() {
        if (whatStartDoesWindow == null) {
            whatStartDoesWindow = new VeDetailsWindow(SwingUtilities.getWindowAncestor(this),
                introCard.whatStartDoes.getText(), this::whatStartDoesText);
        }
        whatStartDoesWindow.open();
    }

    private void unsubscribe() {
        collect.setSelected(false);
        removeListener();
    }

    private void removeListener() {
        if (listener != null) {
            listener.remove();
            listener = null;
        }
        queue.clear();
        lastFrame = 0;
    }

    /** The same firmware: the tables, fields and channels of the collected data still apply. */
    private boolean sameIni(@Nullable IniFileModel model) {
        return ini != null && model != null && (ini == model
            || ini.getSignature() != null && ini.getSignature().equals(model.getSignature()));
    }

    /** Everything collected is dropped and the tables are read again from this tune. */
    private void restart(@Nullable BinaryProtocol bp, @Nullable IniFileModel model, @Nullable ConfigurationImage image,
                         @Nullable String why) {
        flaggedFuelHeld = Collections.emptyList();
        editedAfterStop |= !carrying;
        // The session's VE stays in the working tune, so Restore stays available as long as the INI is the same.
        boolean keep = writer != null && sameIni(model);
        if (!carrying) {
            endLive(CHANGED_OUTSIDE, keep);
        }
        if (!keep && writer != null) {
            // Without the session its last message stays as a note.
            String last = writer.message();
            writer = null;
            setLiveNote(last);
        }
        if (!carrying) {
            guard = null;
            rescue = null;
            if (trimClear != null) {
                trimClear.stop();
            }
        }
        if (!keep) {
            // The session is gone: its clear's line goes with it (Details keeps the clears until the next Start).
            trimClearLine = "";
            trimClearShownUntil = Double.NEGATIVE_INFINITY;
            trimClearState.setText("");
        }
        unsubscribe();
        protocol = bp;
        if (bp != null) {
            tuneLink = bp;
        }
        adopting = null;
        ini = model;
        baseline = image == null ? null : image.clone();
        editPending = false;
        if (why != null || !previews.isEmpty() || !dataState.getText().equals(NOTE_UNREADABLE)) {
            // The first tables leave a warning of the console's start: nobody has seen it yet.
            showDataLine(why, false);
        }
        configure();
    }

    /**
     * {@link #restart} where the tune stays the ECU's (the same INI): a table read again with the same name and axes
     * keeps each cell's record of fuel added on flagged readings ([tag:ve_flagged_fuel_excess]), whatever its VE
     * values now. That fuel is still in the table, also after Apply, a trim move or an edit; keeping the record errs
     * toward keeping fuel. From the tables held over a rebuild without any table ({@link #flaggedFuelHeld}) a table
     * takes the record only if its VE values equal the held table's exactly: only the same tune came back.
     */
    private void restartKeepingFlaggedFuel(@Nullable BinaryProtocol bp, @Nullable IniFileModel model,
                                           @Nullable ConfigurationImage image, @Nullable String why) {
        boolean same = sameIni(model);
        boolean held = previews.isEmpty();
        List<VeAutotune> before = held ? flaggedFuelHeld : tunes();
        restart(bp, model, image, why);
        if (same && !held && why == null) {
            // The tab wrote the tables itself: its line says "Applied", not that the data was cleared.
            for (Preview preview : previews) {
                VeAutotune old = namesake(before, preview.tune);
                if (old != null) {
                    preview.tune.clearedByRereading(old);
                }
            }
        }
        if (same) {
            carryFlaggedFuel(held ? sameVe(before) : before);
            // Read again without a tune (no tables): the next rebuild with the same INI carries from these.
            flaggedFuelHeld = previews.isEmpty() ? before : Collections.emptyList();
        }
    }

    /**
     * [tag:ve_flagged_fuel_excess] The tables whose record of fuel added on flagged readings a rebuild with the same INI
     * read again without any table: the next one carries from them into each table of the same VE values, and drops
     * them once it reads any table.
     */
    private List<VeAutotune> flaggedFuelHeld = Collections.emptyList();

    /** The tables of {@code held} whose namesake now shown has exactly their VE values. */
    private List<VeAutotune> sameVe(List<VeAutotune> held) {
        List<VeAutotune> same = new ArrayList<>();
        for (Preview preview : previews) {
            VeAutotune old = namesake(held, preview.tune);
            if (old != null && Arrays.deepEquals(old.ve.values, preview.tune.ve.values)) {
                same.add(old);
            }
        }
        return same;
    }

    /**
     * [tag:ve_flagged_fuel_excess] Each table now shown that is another object than its namesake in {@code from}, with
     * the same axes, takes that one's record of fuel added on flagged readings.
     */
    private void carryFlaggedFuel(List<VeAutotune> from) {
        for (Preview preview : previews) {
            VeAutotune old = namesake(from, preview.tune);
            if (old != null && old != preview.tune) {
                preview.tune.restoreFlaggedFuel(old.flaggedFuel());
            }
        }
    }

    /** The table of {@code tunes} with the name and axes of {@code tune}, or null. */
    @Nullable
    private static VeAutotune namesake(List<VeAutotune> tunes, VeAutotune tune) {
        for (VeAutotune old : tunes) {
            if (old.ve.field.getName().equals(tune.ve.field.getName()) && Arrays.equals(old.ve.x, tune.ve.x)
                    && Arrays.equals(old.ve.y, tune.ve.y)) {
                return old;
            }
        }
        return null;
    }

    /**
     * [tag:ve_flagged_fuel_excess] The Apply whose plan the record of fuel added on flagged readings takes in once its
     * sequence reaches {@link VeApplySequence.Phase#APPLIED}, and that sequence; null when none waits.
     */
    @Nullable
    private VeApplyPlan flaggedFuelPlan;
    @Nullable
    private VeApplySequence flaggedFuelSequence;

    /**
     * [tag:ve_flagged_fuel_excess] The record follows an Apply only once the ECU holds it: an Apply that fails, is
     * undone in Tuning before the ECU holds it, or still waits (Manual write mode) leaves the record as it was.
     */
    private void recordFlaggedFuelOnceApplied() {
        if (flaggedFuelPlan == null) {
            return;
        }
        if (sequence != flaggedFuelSequence || sequence.phase() == VeApplySequence.Phase.FAILED) {
            flaggedFuelPlan = null;
            flaggedFuelSequence = null;
        } else if (sequence.phase() == VeApplySequence.Phase.APPLIED) {
            VeApplyPlan plan = flaggedFuelPlan;
            flaggedFuelPlan = null;
            flaggedFuelSequence = null;
            recordAppliedFlaggedFuel(plan);
        }
    }

    /**
     * [tag:ve_flagged_fuel_excess] Apply wrote {@code plan}: the tables read again after it record the fuel its own
     * additions from flagged readings added.
     */
    private void recordAppliedFlaggedFuel(VeApplyPlan plan) {
        for (Preview preview : previews) {
            for (VeApplyPlan.Table table : plan.tables) {
                if (namesake(Collections.singletonList(table.tune), preview.tune) != null) {
                    table.recordFlaggedFuel(preview.tune);
                }
            }
        }
    }

    /**
     * Stores in {@code trimFree}, the VE from before Start moved the learned trims ({@link #liveTrimFreeVe}), the hand
     * edit of cell {@code cell} of {@code image}: its value divided by 1 + the trim moved for the cell, on the VE grid
     * as the move computed it ([tag:ve_trim_move]); its raw value when that trim is unknown.
     */
    private void trimFree(VeAutotune tune, byte[] trimFree, ConfigurationImage image, int cell, int at, int size) {
        int offset = tune.ve.field.getOffset();
        int cols = tune.ve.x.length;
        int row = cell / cols;
        int col = cell % cols;
        int bank = tune.trimBank;
        double[][] trims = liveMovedTrims != null && bank >= 1 && bank <= liveMovedTrims.length
            ? liveMovedTrims[bank - 1] : null;
        if (trims == null || row >= trims.length || trims[row] == null || col >= trims[row].length
                || !(trims[row][col] > -1)) {
            System.arraycopy(image.getContent(), offset + at, trimFree, at, size);
            return;
        }
        ConfigurationImage scratch = image.clone();
        tune.writeVe(scratch, row, col, tune.withoutTrim(tune.readVe(image, row, col), trims[row][col]));
        System.arraycopy(scratch.getContent(), offset + at, trimFree, at, size);
    }

    /**
     * The working tune changed outside live tuning's own writes. Data survives settings that cannot change what a VE
     * cell needs ({@link VeTuneChange}); edited VE cells lose theirs with their neighbours; anything else drops it all.
     * A live session goes on over all of that, from its VE at Start, except where its cells no longer mean what they
     * meant at Start ({@link #structuralEnd}) or Tuning loaded a tune.
     */
    private void tuneChanged(@Nullable BinaryProtocol bp, IniFileModel model, ConfigurationImage image) {
        if (liveActive() && Double.isNaN(editSentAt)) {
            // Tuning sends the edit to the ECU now; until the ECU holds it live tuning waits for it. The time it has
            // runs from the first edit the ECU does not hold yet: further edits meanwhile do not start it again.
            editSentAt = now();
        }
        List<String> names = new ArrayList<>();
        List<String> targets = new ArrayList<>();
        List<String> axes = new ArrayList<>();
        for (Preview preview : previews) {
            names.add(preview.tune.ve.field.getName());
            TableModel ve = ini.getTable(preview.tune.map.getTableName());
            if (ve != null) {
                axes.add(ve.getXBinsConstant());
                axes.add(ve.getYBinsConstant());
            }
            TableModel target = ini.getTable(preview.tune.map.getLambdaTargetTableName());
            if (target != null) {
                targets.add(target.getZBinsConstant());
            }
        }
        writeReplaced();
        ConfigurationImage seen = baseline;
        if (liveActive() && writer.holdsLastWrite(image)
                && !Arrays.deepEquals(writer.session.veBytes(image), writer.session.veBytes(baseline))) {
            if (bp != protocol) {
                // The pane takes a live write only on the link it went out on.
                endLive(CHANGED_OUTSIDE);
            } else {
                // The session's own write came with this change, before the tables took it: it is no edit of the VE.
                seen = baseline.clone();
                writer.session.restore(seen, writer.session.veBytes(image));
            }
        }
        VeTuneChange change = VeTuneChange.of(ini, names, targets, axes, seen, image);
        if (liveActive() && change.veChanged) {
            // [tag:ve_burn] A Burn that the Stop before this session still owes was asked for the VE before.
            burnDue = false;
        }
        if (liveActive() && change.veChanged && (reviewSeen || context.isTuneReviewInProgress())) {
            // The VE came from a file: the session's start and limits say nothing about it, and Restore would write
            // the old start over the loaded tune. The session is gone; only why it ended stays.
            endLive(TUNE_LOADED);
            writer = null;
            setLiveNote(TUNE_LOADED);
            restartKeepingFlaggedFuel(bp, model, image, TUNE_LOADED_DATA);
            return;
        }
        if (change.clearedBy != null) {
            clearedField = change.clearedField;
            if (liveActive()) {
                String end = structuralEnd(change, model, image);
                if (end == null) {
                    carryLive(bp, model, image, change);
                    return;
                }
                endLive(end);
            }
            restartKeepingFlaggedFuel(bp, model, image, change.displayUnitsOnly()
                ? "Collected data cleared: the display units changed (" + change.clearedBy + "), so the data is "
                + "collected again in the new units."
                : clearedText(change));
            return;
        }
        // A setting of the keep list or a byte no setting uses: the session and the data go on.
        boolean live = liveActive();
        baseline = image.clone();
        beforeLiveWrite = null;
        ini = model;
        if (change.keptGroups.contains(VeTuneChange.TARGET_TABLE)) {
            for (Preview preview : previews) {
                preview.tune.targetEdited(model, image);
            }
        }
        if (!change.veChanged) {
            List<String> others = new ArrayList<>(change.keptGroups);
            boolean target = others.remove(VeTuneChange.TARGET_TABLE);
            if (!others.isEmpty()) {
                showDataLine("Collected data kept: only " + String.join(", ", others) + " changed, which "
                    + "does not change what the VE needs." + (target ? " " + TARGET_TOO : ""), true);
            } else if (target) {
                showDataLine(TARGET_KEPT, true);
            }
            return;
        }
        int cleared = handEditedCells(image, live);
        // The VE that Restore starting VE put back, into tables read again since Start: nobody edited it in Tuning.
        boolean restored = !live && restoreComes && writer != null && writer.holdsLastWrite(image);
        restoreComes = false;
        if (restored) {
            // Often a whole ride's cells: most of the cells around them hold no data since the tables were read again.
            if (hasData()) {
                showDataLine("VE cells were restored: they and the cells around them lost their data; the rest is "
                    + "kept.", true);
            }
            return;
        }
        showDataLine(String.format(Locale.ROOT, "VE cells were edited in Tuning: %d %s around them lost %s data; "
            + "the rest is kept.", cleared, cleared == 1 ? "cell" : "cells", cleared == 1 ? "its" : "their")
            + (live ? " Live tuning goes on." : ""), true);
    }

    /** The data line after a target-table edit that keeps the data. */
    static final String TARGET_KEPT = "Collected data kept: the target table changed. Each reading was judged against "
        + "the target the ECU had at that moment.";
    /** The same, after the line of other settings that changed with it. */
    static final String TARGET_TOO = "The target table changed too. Each reading was judged against the target the ECU "
        + "had at that moment.";

    /** The data line of an event, shown until this time on {@link #liveClock}. */
    private double dataLineShownUntil = Double.NEGATIVE_INFINITY;
    /** The data line that goes at {@link #dataLineShownUntil}; other lines stay. */
    private String timedDataLine = "";

    /**
     * Shows what an event did to the collected data for {@link #DATA_LINE_SHOW_SECONDS}; a new event replaces it.
     * @param text null or "" for none
     * @param event a new event: its time counts also when the line reads the same; else only a new line counts
     */
    private void showDataLine(@Nullable String text, boolean event) {
        String line = text == null ? "" : stamped(text);
        if (event || !line.equals(dataState.getText())) {
            dataLineShownUntil = now() + DATA_LINE_SHOW_SECONDS;
            timedDataLine = line;
        }
        dataState.setText(line);
    }

    /** [tag:ve_result_line] The start of a data line that says the collected data is gone. */
    static final String CLEARED = "Collected data cleared";

    /**
     * [tag:ve_result_line] A data line that says the collected data is gone says when, on the clock of the marks:
     * "Collected data cleared at 08:47: ..."; it goes at the next Start live tuning or Reset data at the latest.
     */
    private String stamped(String text) {
        if (!text.startsWith(CLEARED + ": ")) {
            return text;
        }
        return CLEARED + " at " + clockTime(marksClock.getAsLong()) + text.substring(CLEARED.length());
    }

    /** The time of day as the data line gives it: "08:47". */
    static String clockTime(long millis) {
        return java.time.format.DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
            .format(java.time.Instant.ofEpochMilli(millis).atZone(java.time.ZoneId.systemDefault()));
    }

    /** The event's data line goes once its time is up. */
    private void expireDataLine() {
        if (!timedDataLine.isEmpty() && timedDataLine.equals(dataState.getText()) && now() >= dataLineShownUntil) {
            dataState.setText("");
            timedDataLine = "";
        }
    }

    private static String clearedText(VeTuneChange change) {
        return "Collected data cleared: " + change.clearedBy + " changed in the tune, and that can change what the VE "
            + "needs.";
    }

    /**
     * VE cells edited in Tuning (by hand or Undo): they and their neighbours lose their data. A live session takes the
     * edited VE as what the ECU is to hold, the edited cells starting from the operator's value; the record of live
     * writes ({@link #liveWrote}) does not count the edit as one.
     * @return the cells that lost their data
     */
    private int handEditedCells(ConfigurationImage image, boolean live) {
        return handEditedCells(image, live, false);
    }

    /**
     * [tag:ve_locked_fit] Before an edit clears their readings: every locked cell with an error number keeps the VE that
     * fits it, for the operator who is typing it in. A tune loaded in Tuning is no edit: then none stays. Display only,
     * so a failure stops no edit.
     */
    private void keepLockedFits() {
        boolean loaded = loadSeen || context.isTuneReviewInProgress();
        Cells source = new Cells();
        try {
            for (int t = 0; t < previews.size(); t++) {
                VeAutotune tune = previews.get(t).tune;
                for (int row = 0; row < tune.ve.y.length; row++) {
                    for (int col = 0; col < tune.ve.x.length; col++) {
                        if (!tune.isLocked(row, col)) {
                            continue;
                        }
                        double trim = source.ecuTrim(t, row, col);
                        VeAutotune.LockedFit fit = tune.lockedFit(row, col, trim, limits);
                        if (loaded || fit != null) {
                            tune.keepFit(row, col, loaded ? Double.NaN : fit.ve, trim);
                        }
                    }
                }
            }
        } catch (RuntimeException e) {
            // The box then has no number to keep; the edit goes on.
        }
    }

    /** @param readFromImage the tables were just read again from {@code image} ({@link #carryLive}) */
    private int handEditedCells(ConfigurationImage image, boolean live, boolean readFromImage) {
        editedAfterStop |= !live;
        keepLockedFits();
        byte[][] before = live ? writer.tookEdit(image) : null;
        byte[][] now = live ? writer.session.veBytes(image) : null;
        // What the tables hold: a live write still on its way reaches them once the ECU's RAM holds it.
        byte[][] held = before != null && !readFromImage ? writer.withoutFlight(before) : null;
        // Only the cells the operator changed (they differ from what the writer expected) count as edited.
        ConfigurationImage edited = image;
        if (before != null && now != null && liveVe != null && liveVe.length == now.length) {
            edited = held == null || held.length != now.length ? image : image.clone();
            for (int t = 0; t < now.length; t++) {
                VeAutotune tune = writer.session.tunes.get(t);
                int cells = tune.ve.y.length * tune.ve.x.length;
                if (liveVe[t] == null || liveVe[t].length != now[t].length || before[t] == null
                        || before[t].length != now[t].length || now[t].length % cells != 0) {
                    continue;
                }
                int size = now[t].length / cells;
                int offset = tune.ve.field.getOffset();
                for (int at = 0; at < now[t].length; at += size) {
                    if (!Arrays.equals(Arrays.copyOfRange(now[t], at, at + size),
                            Arrays.copyOfRange(before[t], at, at + size))) {
                        System.arraycopy(now[t], at, liveVe[t], at, size);
                        if (liveTrimFreeVe != null && t < liveTrimFreeVe.length && liveTrimFreeVe[t] != null
                                && liveTrimFreeVe[t].length == now[t].length) {
                            // Restore's other VE keeps the hand edit's fuel as well: it is written only while the ECU
                            // holds the moved trims again, so it holds the operator's value without that trim.
                            trimFree(tune, liveTrimFreeVe[t], image, at / size, at, size);
                        }
                    } else if (edited != image && held[t] != null && held[t].length == now[t].length) {
                        // Not the operator's cell: the tables keep it as the ECU holds it.
                        System.arraycopy(held[t], at, edited.getContent(), offset + at, size);
                    }
                }
            }
        }
        int cleared = 0;
        for (Preview preview : previews) {
            cleared += preview.tune.handEdited(edited);
        }
        tableView.refresh();
        editPending = true;
        return cleared;
    }

    /**
     * Why a change of the tune that clears the data also ends the live session: the session's cells no longer mean
     * what they meant at Start (the VE tables' axes or size, the fuel algorithm, the VE load axis), or a fact the
     * session fixed at Start flipped (whether the ECU counts its trims, its "Suspend corrections after VE edits").
     * Null when the session goes on.
     */
    @Nullable
    private String structuralEnd(VeTuneChange change, IniFileModel model, ConfigurationImage image) {
        if (change.structuralBy != null) {
            return String.format(STRUCTURAL, change.structuralBy);
        }
        if (VeLtftTrims.correctionEnabled(model, image) != writer.session.trimsCounted()) {
            return TRIMS_COUNTED_CHANGED;
        }
        Double detector = VeAutotune.setting(model, image, "isTuningDetectorEnabled");
        if ((detector != null && detector >= 0.5) != liveDetectorOn) {
            return SUSPEND_CHANGED;
        }
        return null;
    }

    /**
     * A setting changed that clears the collected data, and the live session goes on: the tables are read again from
     * this tune, and the session keeps its VE at Start, limits, Change %, Restore, counts, trims and keep-armed
     * cadence, and collecting stays on.
     */
    private void carryLive(@Nullable BinaryProtocol bp, IniFileModel model, ConfigurationImage image,
                           VeTuneChange change) {
        VeLiveWriter live = writer;
        List<VeAutotune> before = live.session.tunes;
        String text = "Collected data cleared: " + change.clearedBy + " changed in the tune. Live tuning goes on; the "
            + "starting VE and limits are kept.";
        // The live data goes on over the rebuild: the newest frame stays shown, and the new engine takes the old one's
        // history (not learned), so the tables neither wait as after a pause nor read as just started.
        List<VeAutotuneFrame> history = engine == null ? Collections.emptyList() : engine.historyFrames();
        Map<String, Double> shown = latest;
        long shownAt = lastFrame;
        carrying = true;
        try {
            restartKeepingFlaggedFuel(bp, model, image, text);
        } finally {
            carrying = false;
        }
        latest = shown;
        lastFrame = shownAt;
        List<VeAutotune> after = tunes();
        if (!live.session.retable(after)) {
            // Not the same tables any more (another table is in use): the session cannot go on.
            guard = null;
            rescue = null;
            if (trimClear != null) {
                trimClear.stop();
            }
            showDataLine(clearedText(change), true);
            endLive(String.format(STRUCTURAL, "which VE tables are used"));
            showStatus();
            return;
        }
        guard = new VeLiveGuard(after, limits);
        rescue = new VeLeanRescue(ini, after);
        if (engine != null) {
            for (VeAutotuneFrame frame : history) {
                engine.add(new VeAutotuneFrame(frame.time, frame.values, false, frame.filtersPass));
                guard.add(frame, engine.liveHeld, engine.liveAfterStart, engine.liveWideband);
                rescue.add(frame, engine.liveWideband);
            }
            for (Preview preview : previews) {
                preview.update(latest);
            }
        }
        beforeLiveWrite = null;
        if (change.veChanged) {
            handEditedCells(image, true, true);
            showDataLine(text, true);
        }
        collect.setSelected(true);
        updateButtons();
        updateApply();
        showStatus();
    }

    /** The same ECU with the same tune is back: the data stays, and collecting goes on if it was chosen. */
    private void reconnected(BinaryProtocol bp, IniFileModel model) {
        removeListener();
        resetReadouts();
        boolean first = protocol == null;
        protocol = bp;
        tuneLink = bp;
        ini = model;
        if (liveActive()) {
            // The writer decides whether writing may go on. The trims are read again at once and compared with the
            // last read: a starting VE that holds moved trims must not meet them again, and trims that came back
            // otherwise stop the session's removals ([tag:ve_trim_floor]).
            liveTrimCheck = trimsCounted() && VeLtftTrims.of(ini) != null;
            uptimeBefore = VeAutotuneFrame.value(loadFrame, VeLtftTrims.UPTIME);
            // The ECU may have loaded other trims since: a read from here on tells nothing about Start.
            startTrimsDue = false;
            if (trimsCounted()) {
                // A read of the connection before counts no more: leaner writes wait for one on this connection.
                feedTrims(null, now());
            }
        } else {
            // The ECU may have restarted with other trims.
            readTrims();
            if (!first && engine != null && engine.collectedSeconds > 0) {
                showDataLine("Connected again to the ECU with the same tune: the collected data is kept"
                    + (collect.isSelected() ? ", and collecting goes on." : "."), true);
            }
        }
    }

    private boolean hasData() {
        return engine != null && engine.collectedSeconds > 0;
    }

    private boolean matches(ConfigurationImage image) {
        return baseline != null && image != null && Arrays.equals(baseline.getContent(), image.getContent());
    }

    void refresh() {
        boolean review = context.isTuneReviewInProgress();
        if (review && liveActive()) {
            reviewSeen = true;
        }
        loadSeen |= review;
        refreshState();
        if (!review) {
            reviewSeen = false;
            loadSeen = false;
        }
        marksTick();
        if (marksFlushPending) {
            marksFlushPending = false;
            flushMarks();
        }
        // Live writes, locks and limits change cells also without a new frame.
        tableView.refresh();
        showResult();
        restIfHiddenAndIdle();
    }

    private void refreshState() {
        BinaryProtocol bp = context.getBinaryProtocol();
        IniFileModel model = context.iniFileState.getIniFileModel();
        ConfigurationImage image = context.getCurrentConfigurationImage();
        boolean linked = !context.isOfflineMode() && bp != null && !bp.isClosed();
        if (burnDoubt != null && linked && burnDoubt.on != ecu.connection() && sameIni(model)
                && bp.getControllerConfiguration() != null) {
            // [tag:ve_ecu_restart] The connection ended before a live frame confirmed the Burn.
            takeBurnBack();
        }
        if (sequence != null && sequence.tuneChanged(image)) {
            showApplyState();
        }
        if (storedDebt != null && storedDebt.burnIsUnsure() && linked && bp != tuneLink) {
            byte[][] flash = veBytes(bp.getControllerConfiguration());
            if (flash != null) {
                whenKnown(() -> flashHolds(flash));
            }
        }
        if (burnTakenBack != null && linked && bp != tuneLink && bp.getControllerConfiguration() != null) {
            if (Arrays.deepEquals(veBytes(bp.getControllerConfiguration()), burnTakenBack)) {
                // [tag:ve_ecu_restart] The ECU came up with the VE of that Burn: it landed, only no frame told so.
                burnedVe = burnTakenBack;
                burnSeen = true;
                if (sequence != null && !sequence.movesTrims()) {
                    sequence.burned(bp.getControllerConfiguration());
                    showApplyState();
                }
            }
            burnTakenBack = null;
        }
        if (writer != null && !editedAfterStop && ini == model && bp == protocol && baseline != null && image != null
                && !matches(image) && writer.holdsLastWrite(image) && sameOutsideVe(image, baseline)) {
            // Live tuning's own write: the tables take it once the ECU's RAM holds it.
            beforeLiveWrite = baseline;
            baseline = image.clone();
        } else if (!sameIni(model) || baseline == null || image == null || previews.isEmpty() && !matches(image)) {
            if (!sameIni(model)) {
                forgetLocks();
                burnedVe = null;
                // Another firmware's tune says nothing of a Burn before it.
                burnDoubt = null;
                burnTakenBack = null;
            }
            // Apply and the trim move come here (the tables are read again): the same INI keeps the record of fuel
            // added on flagged readings ([tag:ve_flagged_fuel_excess]).
            restartKeepingFlaggedFuel(bp, model, image, ini != null && model != null && !sameIni(model) && hasData()
                ? "Collected data cleared: the ECU runs other firmware (INI signature changed)." : null);
        } else if (linked && bp != tuneLink && tuneLink != null && bp.getControllerConfiguration() == null) {
            // [tag:ve_autotune_new_link] The new link has not read the ECU's tune yet, and Tuning adopts it only
            // after that: the working tune says nothing about the new ECU. Decide once the link has it.
            tickLive(now());
            return;
        } else if (linked && bp != tuneLink && tuneLink != null && !ramMatches(bp.getControllerConfiguration())) {
            // Only the same ECU with the same tune keeps the data; another tune is not an edit made here. After a
            // restart it is the same ECU, without what was not burned ([tag:ve_ecu_restart]): the locks stay.
            boolean restarted = loadProof.restartedOn(tuneLink) && !otherEcu() && !otherEcusData();
            if (!restarted) {
                forgetLocks();
            }
            ConfigurationImage ram = bp.getControllerConfiguration();
            String lost = restarted ? goneWithRestart(ram) : liveActive() ? lostWithRestart() : null;
            // [tag:ve_burn] The ECU may still run cells its flash lacks: the VE burned last goes on to tell.
            burnSeen = false;
            // A Burn that Stop or Restore still owes was for the ECU as it was.
            burnDue = false;
            if (restarted && !previews.isEmpty() && sameOutsideVe(ram, baseline)) {
                takeRestartedVe(bp, model, ram);
            } else {
                restart(bp, model, ram, !hasData() ? null : restarted ? RESTARTED_DATA
                    : "Collected data cleared: connected to an ECU with another tune.");
            }
            if (writer != null) {
                if (lost != null) {
                    endedByRestart = true;
                    writer.stop(lost);
                }
                stopOnOtherTune = true;
                showLive();
            }
            adopting = matches(image) ? null : bp;
        } else {
            if (adopting != null && (adopting != bp || matches(image))) {
                adopting = null;
            }
            if (adopting != null && !matches(image) && Arrays.equals(image.getContent(),
                    bp.getControllerConfiguration() == null ? null : bp.getControllerConfiguration().getContent())) {
                // Tuning kept its own tune and sent it to the ECU instead of adopting the ECU's.
                adopting = null;
                restart(bp, model, image, dataState.getText().isEmpty() ? null : dataState.getText());
            } else if (adopting == null && !matches(image) && sequence != null && sequence.wrote(image)
                    && sameOutsideVe(image, baseline)) {
                // [tag:ve_trim_move] a later write of the move: the tables are read again, as after Apply.
                restartKeepingFlaggedFuel(bp, model, image, null);
            } else if (adopting == null && !matches(image)) {
                tuneChanged(bp, model, image);
            }
            if (linked && bp != protocol && sameIni(model)) {
                reconnected(bp, model);
            }
        }
        tickDebt(now());
        if (previews.isEmpty()) {
            linkProblem = null;
            showStatus();
            tickLive(now());
            return;
        }
        if (!linked || !ramMatches(bp.getControllerConfiguration())) {
            // Collecting stays chosen and goes on by itself once the ECU runs the working tune again.
            removeListener();
            linkProblem = !linked ? NOT_CONNECTED : context.tuneWriteSettings.isManual() ? NOT_WRITTEN : NOT_SENT;
            if (liveActive()) {
                showFrames(Collections.emptyList());
            } else {
                showFrame(Collections.emptyMap());
            }
            if (linked) {
                countUnseenRun();
                if (context.tuneWriteSettings.isManual()) {
                    // Else Tuning is about to send the edit, and a read would go out ahead of it.
                    readLockedTrims();
                }
            } else {
                // The gap between the frames counts all of it.
                ranUnseenAt = Double.NaN;
            }
            status.setText(linkProblem);
            showStatus();
            tickLive(now());
            return;
        }
        linkProblem = null;
        editSentAt = Double.NaN;
        if (editPending) {
            // Frames still queued may have run before the ECU's RAM took the edit.
            if (!queue.isEmpty()) {
                drainFrames();
            }
            double since = Double.isNaN(newestFrame) ? Double.NEGATIVE_INFINITY : newestFrame;
            previews.forEach(p -> p.tune.editReached(since));
            editPending = false;
        }
        if (listener == null) {
            // Copy only this poll's resolved values on the connection thread, stamped with the time the ECU
            // data was taken. Missing channels must never fall back to cached readings from an earlier frame
            // or connection.
            String[] names = channels.toArray(new String[0]);
            SensorCentral sensors = SensorCentral.getInstance();
            listenerLink = context.getBinaryProtocol();
            listener = sensors.addListener(() -> {
                OutputChannelSnapshot snapshot = sensors.getCurrentSnapshot();
                double time = clock.time(snapshot == null ? 0 : snapshot.getSampledAtMillis(), System.nanoTime());
                Map<String, Double> frame = new HashMap<>();
                for (String name : names) {
                    frame.put(name, sensors.getOutputChannelMap().getOrDefault(name, Double.NaN));
                }
                offer(queue, new VeAutotuneFrame(time, frame, false, false));
            }, new SensorSubscription(names));
        }
        drainFrames();
        tickLive(now());
    }

    /**
     * The ECU's RAM holds the working tune; during live tuning also while it is still taking the newest write: each
     * VE byte is the one before or after it.
     */
    private boolean ramMatches(@Nullable ConfigurationImage ram) {
        if (matches(ram)) {
            return true;
        }
        if (writer == null || beforeLiveWrite == null || ram == null || !sameOutsideVe(ram, baseline)) {
            return false;
        }
        byte[] now = ram.getContent();
        byte[] after = baseline.getContent();
        byte[] before = beforeLiveWrite.getContent();
        if (before.length != now.length) {
            return false;
        }
        for (int i = 0; i < now.length; i++) {
            if (now[i] != after[i] && now[i] != before[i]) {
                return false;
            }
        }
        return true;
    }

    /** The two images differ at most in the VE tables. */
    private boolean sameOutsideVe(ConfigurationImage a, @Nullable ConfigurationImage b) {
        if (b == null || a.getSize() != b.getSize()) {
            return false;
        }
        byte[] x = a.getContent().clone();
        byte[] y = b.getContent().clone();
        for (Preview preview : previews) {
            int offset = preview.tune.ve.field.getOffset();
            int size = preview.tune.ve.field.getSize();
            Arrays.fill(x, offset, offset + size, (byte) 0);
            Arrays.fill(y, offset, offset + size, (byte) 0);
        }
        return Arrays.equals(x, y);
    }

    /**
     * Frame times in seconds. A direct link is stamped on arrival; relayed remote samples carry the owner's
     * acquisition time, which network delays and bursts do not shift. A change of clock, or the owner's clock
     * stepping back, starts again after a pause the engine treats as a gap.
     */
    static final class FrameClock {
        static final double RESTART_PAUSE = 1;
        private boolean started;
        private boolean remote;
        /** Reading of the current clock (ms or ns) at {@link #start}. */
        private long base;
        private double start;
        private double last;

        synchronized double time(long sampledAtMillis, long nanos) {
            boolean sampled = sampledAtMillis > 0;
            long reading = sampled ? sampledAtMillis : nanos;
            double since = !started || sampled != remote ? Double.NaN
                : sampled ? (reading - base) / 1e3 : (reading - base) / 1e9;
            if (!(start + since >= last - RESTART_PAUSE)) {
                start = started ? last + RESTART_PAUSE : 0;
                base = reading;
                remote = sampled;
                started = true;
                since = 0;
            }
            double time = start + since;
            last = Math.max(last, time);
            return time;
        }
    }

    /** Keeps the newest frames when the queue is full. */
    static void offer(BlockingQueue<VeAutotuneFrame> queue, VeAutotuneFrame frame) {
        while (!queue.offer(frame)) {
            queue.poll();
        }
    }

    /** Hands every queued frame to the engine, or reports stale data. */
    void drainFrames() {
        List<VeAutotuneFrame> frames = new ArrayList<>();
        queue.drainTo(frames);
        if (!frames.isEmpty()) {
            showFrames(frames);
        } else if (wallClock.getAsLong() - lastFrame > LiveChannelFeed.STALE_MILLIS) {
            showFrames(Collections.emptyList());
        }
    }

    /** The tables cannot be read from this INI and tune; the reason is for the log ({@link #errorLog}). */
    static final String UNREADABLE = "VE Autotune cannot read this tune. Check the INI and the tune.";

    private void configure() {
        // [tag:ve_result_card] New tables: the card's cells are gone.
        closeResult();
        cellCounts = null;
        lookCounts = null;
        jointCounts = null;
        limitsPanel.setTable(null);
        tableView.setSource(null);
        checks.clear();
        settingsSection.setFilters(checks);
        previews.clear();
        steadies.clear();
        statusStrip.setRows(Collections.emptyList());
        channels.clear();
        engine = null;
        builtIn.setText("");
        collect.setEnabled(false);
        apply.setEnabled(false);
        status.setText(NO_TUNE);
        if (ini == null || baseline == null) {
            showStatus();
            return;
        }
        String unsupported = VeAutotune.unsupportedFirmware(ini);
        if (unsupported != null) {
            status.setText(unsupported);
            showStatus();
            return;
        }
        try {
            Set<String> seen = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            for (VeAnalyzeMap map : ini.getVeAnalyzeMaps()) {
                if (Boolean.TRUE.equals(ExpressionEvaluator.evaluateBooleanExpression(map.getActiveCondition(), ini, baseline))
                        && seen.add(map.getTableName())) {
                    previews.add(new Preview(new VeAutotune(ini, baseline, map), previews.size()));
                }
            }
            if (previews.isEmpty()) {
                status.setText(NO_MAPS);
                showStatus();
                return;
            }
            List<VeAutotune> tunes = new ArrayList<>();
            List<String> names = new ArrayList<>();
            for (Preview preview : previews) {
                tunes.add(preview.tune);
                names.add(VeTableView.cylinderName(preview.tune.ve.title));
                steadies.add(new VeStatus.Steady());
            }
            statusStrip.setRows(names);
            if (burnedVe == null) {
                // The tune as read when connecting stands for the burned one.
                burnedVe = veBytes(baseline);
                burnSeen = false;
            }
            for (VeAutotune tune : tunes) {
                tune.setLimits(limits);
                tune.setBandInForce(limits.doneWithinPercent);
            }
            useMarks(tunes);
            limitsPanel.setTable(tunes.get(0));
            tableView.setSource(new Cells());
            engine = new VeAutotuneEngine(ini, tunes);
            engine.waitForWarm = waitForWarmOn();
            engine.channels(channels);
            VeLeanRescue rescueCheck = new VeLeanRescue(ini, tunes);
            rescueCheck.channels(channels);
            rescueUnavailable = rescueCheck.unavailable;
            channels.add("RPMValue");
            channels.add("TPSValue");
            for (String name : VeLtftTrims.LOAD_CHANNELS) {
                if (VeMapChannels.declared(ini, name) != null) {
                    channels.add(name);
                }
            }
            // [tag:ve_keep_armed] The keep-armed line reads the ECU's own word; a name the INI lacks would make every
            // poll read every channel.
            if (VeMapChannels.declared(ini, TUNING_NOW) != null) {
                channels.add(TUNING_NOW);
            }
            readTrims();
            seen.clear();
            for (VeAnalyzeFilter filter : ini.getVeAnalyzeFilters()) {
                if (seen.add(filter.getName())) {
                    VeFilterRow row = new VeFilterRow(filter, ini, settings, change -> saving(settings, change));
                    if (row.limit != null) {
                        channels.add(filter.getOutputChannel());
                    }
                    checks.add(row);
                }
            }
            settingsSection.setFilters(checks);
        } catch (RuntimeException ex) {
            previews.clear();
            steadies.clear();
            statusStrip.setRows(Collections.emptyList());
            limitsPanel.setTable(null);
            engine = null;
            tableView.setSource(null);
            status.setText(UNREADABLE);
            errorLog.accept(UNREADABLE, ex);
        }
        showStatus();
        revalidate();
        repaint();
    }

    /**
     * One frame as if the timer handed it over {@link #TEST_FRAME_SECONDS} after the previous one; an empty
     * frame stands for lost data. Tests feed frames this way.
     */
    void showFrame(Map<String, Double> frame) {
        if (frame.isEmpty()) {
            testTime += 1;
            showFrames(Collections.emptyList());
        } else {
            testTime += TEST_FRAME_SECONDS;
            showFrames(Collections.singletonList(new VeAutotuneFrame(testTime, frame, false, false)));
        }
    }

    /** The next test frame comes this much later than usual: a pause in the live data, for tests. */
    void pauseForUnitTest(double seconds) {
        testTime += seconds;
    }

    /** Frames in arrival order; none means the data went stale. */
    void showFrames(List<VeAutotuneFrame> frames) {
        if (previews.isEmpty()) {
            return;
        }
        Map<String, Double> latest = frames.isEmpty() ? Collections.emptyMap() : frames.get(frames.size() - 1).values;
        this.latest = latest;
        shownEnrichment = latest.isEmpty() ? VeEnrichment.NONE
            : shownEnrichment.next(previews.get(0).tune.enrichment(latest).withWaitSetting(engine.waitForWarm));
        if (!frames.isEmpty()) {
            lastFrame = wallClock.getAsLong();
            frameMillis = lastFrame;
            frameRunning = latest.getOrDefault(VeSampleGates.RPM, Double.NaN) >= VeLeanRescue.MIN_RPM;
            // [tag:ve_trim_load] Frames the listener of the link before still holds say nothing about this connection.
            if (listener == null || listenerLink == context.getBinaryProtocol()) {
                loadFrame = latest;
                loadFrameConnection = ecu.connection();
                for (VeAutotuneFrame frame : frames) {
                    if (loadProof.frame(frame, loadFrameConnection)) {
                        engineHasRun();
                    }
                    if (burnDoubt != null && frame.time > burnDoubt.until
                            && !loadProof.restartedOn(loadFrameConnection)) {
                        // The ECU runs on: nothing is in doubt any more. The tune of another connection was seen before
                        // its first frame, and settled it (refreshState).
                        burnDoubt = null;
                    }
                }
            }
            trimsAfterRun(latest.getOrDefault("RPMValue", Double.NaN));
        }
        if (frames.isEmpty() || !collect.isSelected()) {
            frameRate.reset();
        }
        for (VeAutotuneFrame frame : frames) {
            trimsLoading(frame);
            engine.add(new VeAutotuneFrame(frame.time, frame.values, collect.isSelected(), filtersPass(frame.values)));
            if (collect.isSelected()) {
                frameRate.add(frame.time);
            }
            countEngineRun(frame);
            newestFrame = frame.time;
            if (Double.isNaN(trimsReadAt)) {
                trimsReadAt = frame.time;
            }
            if (guard != null) {
                guard.add(frame, engine.liveHeld, engine.liveAfterStart, engine.liveWideband);
            }
            if (rescue != null) {
                rescue.add(frame, engine.liveWideband);
            }
            feedReadouts(frame);
        }
        if (frames.isEmpty()) {
            resetReadouts();
        } else {
            readLockedTrims();
        }
        boolean pass = !latest.isEmpty();
        for (VeFilterRow check : checks) {
            pass &= check.update(latest);
        }
        boolean valid = false;
        for (Preview preview : previews) {
            valid |= preview.update(latest);
        }
        bothCylinders.count();
        tableView.steadyPoints(frames);
        tableView.setPoints(latest);
        tableView.refresh();
        // Without data collecting stays chosen and goes on once data comes back.
        collect.setEnabled(liveActive() || collect.isSelected() || !latest.isEmpty());
        VeRejectReason live = engine.liveReason;
        status.setText(latest.isEmpty() ? "Waiting for live data" : !pass ? "Filtered"
            : !valid ? (live != null ? live.text : "Invalid readings")
            : collect.isSelected() ? "Collecting" : "Ready");
        builtIn.setText(builtInText(latest.isEmpty(), live));
        updateApply();
        showStatus();
    }

    /**
     * [tag:ve_readout_smoothing] Each drained frame's reading, as the card would show it, into its card's smoother; a
     * reading that is missing or not ready yet is left out. Display only: nothing that learns reads the smoothers.
     */
    private void feedReadouts(VeAutotuneFrame frame) {
        for (int t = 0; t < previews.size(); t++) {
            Preview preview = previews.get(t);
            double shown = widebandReady(t) ? preview.tune.shownReading(frame.values) : Double.NaN;
            preview.readout.add(frame.time, shown);
            preview.calm.add(frame.time, shown);
        }
    }

    private boolean widebandReady(int t) {
        return engine == null || t >= engine.liveWideband.length || engine.liveWideband[t] == null;
    }

    /** [tag:ve_readout_smoothing] The cards' numbers start again from the next reading. */
    private void resetReadouts() {
        for (Preview preview : previews) {
            preview.readout.reset();
            preview.calm.reset();
        }
    }

    private VeReadoutSmoother.Mode readoutMode() {
        return (VeReadoutSmoother.Mode) settingsSection.readout.getSelectedItem();
    }

    private boolean filtersPass(Map<String, Double> frame) {
        boolean pass = true;
        for (VeFilterRow check : checks) {
            pass &= check.passes(frame);
        }
        return pass;
    }

    String builtInText(boolean noData, @Nullable VeRejectReason live) {
        StringBuilder text = new StringBuilder("<html>Built-in checks: ")
            .append(noData ? "no live data" : live == null ? "pass" : live.text);
        List<String> unavailable = engine.unavailable();
        if (!unavailable.isEmpty()) {
            text.append("<br>Not available with this firmware or tune: ").append(String.join(", ", unavailable));
        }
        if (engine.collectedSeconds > 0) {
            // [tag:ve_lug_filter] Lugging readings are a reason of the tables: listed as the other filters, not steady.
            double[] seconds = engine.rejectSeconds.clone();
            seconds[VeRejectReason.LUGGING.ordinal()] += engine.luggingSeconds;
            text.append(String.format(Locale.ROOT, "<br>Collected %.0f s, steady %.0f s", engine.collectedSeconds,
                Math.max(0, engine.passedSeconds - engine.luggingSeconds)));
            List<VeRejectReason> reasons = new ArrayList<>(Arrays.asList(VeRejectReason.values()));
            reasons.removeIf(r -> seconds[r.ordinal()] <= 0);
            reasons.sort((a, b) -> Double.compare(seconds[b.ordinal()], seconds[a.ordinal()]));
            String separator = "<br>";
            for (VeRejectReason reason : reasons) {
                text.append(String.format(Locale.ROOT, "%s%s: %.1f s", separator, reason.text,
                    seconds[reason.ordinal()]));
                separator = "; ";
            }
        }
        return text.append("</html>").toString();
    }

    /** After Pause, points still waiting for their wideband reading are learned first, so Apply waits for them. */
    private void updateApply() {
        boolean busyLive = liveActive() || livePending != null;
        settingsSection.setLocked(busyLive ? VeLimitsPanel.LOCKED : null, checks);
        String why = applyBlocked();
        apply.setEnabled(why == null);
        apply.setToolTipText(VeLiveWindow.html(why == null ? "Writes the VE the preview proposes to the ECU. A window "
            + "shows what changes first." : why));
        preview.setEnabled(!busyLive && (collect.isSelected() || collect.isEnabled()));
        preview.setToolTipText(VeLiveWindow.html(busyLive ? "Live tuning is running. Press Stop first."
            : !preview.isEnabled() ? "No live data from the ECU yet." : "Collects data and shows the proposed VE "
            + "without writing anything. Apply to ECU writes it afterwards."));
        String moveWhy = moveTrimsBlocked();
        moveTrims.setEnabled(moveWhy == null);
        // Shown only while the ECU has learned trims the console can clear and live tuning does not run, and Restore
        // only once there was a session: the buttons stay on one line where room is short (1280 x 720 at 150 %).
        moveTrims.setVisible(!liveActive() && livePending == null && movableTrims());
        restore.setVisible(writer != null);
        moveTrims.setToolTipText(VeLiveWindow.html(MOVE_WHEN + (moveWhy == null ? "" : " " + moveWhy)));
        start.setToolTipText(VeLiveWindow.html(liveActive() ? "Stops live tuning at once and burns the tune to "
            + "the ECU: every unburned change, not only the VE." : "Starts live tuning at once. It writes the VE to "
            + "the ECU while the engine runs."));
    }

    /** The ECU has learned trims that the console can show and clear. */
    private boolean movableTrims() {
        return trimsCounted() && ini != null && VeLtftTrims.of(ini) != null && VeLtftTrims.resetCommand(ini) != null
            && anyTrim(trims);
    }

    static final String MOVE_TRIMS = "Move trims...";
    /** {@link #MOVE_TRIMS} as texts name it. */
    static final String MOVE_TRIMS_BUTTON = "Move trims";
    /** When the tuner moves the trims: one sentence, the button's tooltip. */
    static final String MOVE_WHEN = "Moves the ECU's learned trims into the VE with the engine stopped: use it before "
        + "live tuning for trims learned on the road; after live tuning the trims left are mostly the ECU taking out "
        + "hot-air or warm-up enrichment, and moving them makes live tuning put that fuel back.";

    /**
     * Why the tuner's move of the learned trims cannot run now, or null: it needs the ECU connected with the working
     * tune, the engine stopped, learned trims in the ECU, and no live tuning.
     */
    @Nullable
    String moveTrimsBlocked() {
        if (liveActive() || livePending != null) {
            return "Live tuning is running: it counts the trims and leaves them where they are. Press Stop first.";
        }
        if (applyReading || sequence != null && sequence.busy() || debtCheck != null && debtCheck.busy()) {
            return "The learned trims are being moved or read. Wait until that is done.";
        }
        if (!trimsCounted() || ini == null || VeLtftTrims.of(ini) == null || VeLtftTrims.resetCommand(ini) == null) {
            return "The ECU does not add learned trims that the console can show and clear.";
        }
        if (!anyTrim(trims)) {
            return "The ECU has no learned trims to move.";
        }
        String blocker = trimMoveBlocker();
        if (blocker != null) {
            return blocker.isEmpty() ? "No live data from the ECU yet." : blocker;
        }
        if (!engineStopped()) {
            return "Stop the engine and leave the ignition on first.";
        }
        // Last: it compares the tune images.
        String problem = editProblem();
        return problem == null ? null : problem.replace(", then apply.", ", then move them.")
            .replace("then apply.", "then move them.");
    }

    /** The tuner pressed Move trims: read the trims, review the move, then move them ([tag:ve_trim_move]). */
    private void moveTrimsPressed() {
        String problem = moveTrimsBlocked();
        if (problem != null) {
            refuse(problem);
            return;
        }
        ConfigurationImage reviewed = baseline;
        applyState.setText("Reading the ECU's learned trims...");
        int id = ++applyRead;
        applyReading = true;
        updateApply();
        ecu.readTrims(read -> {
            if (id != applyRead) {
                return;
            }
            applyReading = false;
            updateApply();
            if (baseline != reviewed) {
                refuse("The tune changed while the trims were read. Nothing changed; move them again.");
                return;
            }
            showTrims(read);
            if (read == null) {
                refuse("The ECU's learned trims could not be read. Nothing changed. Check the connection, then move "
                    + "them again.");
                return;
            }
            if (trimsLoaded(read)) {
                chooseMove(reviewed, read);
            }
        });
    }

    private void chooseMove(ConfigurationImage reviewed, double[][][] bankTrims) {
        VeTrimDebt resumed = resumable(bankTrims);
        if (resumed != null) {
            resume(resumed, false, null, bankTrims);
            return;
        }
        boolean[] initial = new boolean[previews.size() + 1];
        VeApplyPlan first = plan(reviewed, bankTrims, initial);
        String problem = first.refusal != null ? first.refusal + " Nothing changed."
            : !first.movesTrims ? "The ECU has no learned trims to move. Nothing changed." : trimProblem(reviewed);
        if (problem != null) {
            refuse(forMoveButton(problem));
            return;
        }
        // After live tuning the trims left are mostly the ECU taking out warm-up fuel: the window says so first.
        VeApplyWindow.Chooser moveWindow = moveChooser == VeApplyWindow.MOVE_DIALOG
            ? VeApplyWindow.moveDialog(writer != null) : moveChooser;
        EcuRun run = new EcuRun();
        boolean[] chosen = moveWindow.choose(this, initial, selected -> {
            // The move learns nothing: only the fold is the tuner's choice.
            boolean[] none = new boolean[previews.size() + 1];
            none[previews.size()] = selected.length > previews.size() && selected[previews.size()];
            return plan(reviewed, bankTrims, none);
        });
        if (chosen == null) {
            applyState.setText("Nothing changed.");
            return;
        }
        boolean[] none = new boolean[previews.size() + 1];
        none[previews.size()] = chosen.length > previews.size() && chosen[previews.size()];
        VeApplyPlan plan = plan(reviewed, bankTrims, none);
        problem = baseline != reviewed ? "The tune changed while the window was open. Nothing changed; move them again."
            : !run.lasts() ? ECU_CHANGED : moveTrimsBlocked();
        if (problem == null) {
            problem = trimProblem(reviewed);
        }
        if (problem != null) {
            refuse(forMoveButton(problem));
            return;
        }
        noteStartFuel(bankTrims, plan);
        startMove(plan.movePlan(bankTrims), newRecord(plan, bankTrims), 0, false, false, leftOutNote(plan), true);
        if (sequence.phase() != VeApplySequence.Phase.FAILED) {
            baseline = null;
            refresh();
        }
    }

    /** Also for the moment until a new connection's ECU told who it is ([tag:ve_trim_debt_ecu]). */
    static final String NO_LIVE_DATA = "No live data from the ECU. Connect it and wait for live data.";

    /** Why Apply to ECU cannot run now, or null. */
    @Nullable
    String applyBlocked() {
        if (liveActive() || livePending != null) {
            return "Live tuning writes the VE itself while it runs; Apply to ECU is for a preview.";
        }
        if (applyReading) {
            return "Reading the ECU's learned trims...";
        }
        if (unfinishedMove() && !collect.isSelected() && engine != null) {
            // [tag:ve_trim_move] Apply finishes it.
            return null;
        }
        if (!previewed) {
            return "Apply to ECU writes what a preview found. Press Preview only and ride first.";
        }
        if (collect.isSelected()) {
            return "Press Pause preview first.";
        }
        if (engine == null || !collect.isEnabled()) {
            return NO_LIVE_DATA;
        }
        if (engine.collectingPending()) {
            return "Waiting for the last readings of the preview.";
        }
        if (previews.stream().noneMatch(p -> p.tune.ready())) {
            return "No cell has enough data to change yet. Go on with the preview.";
        }
        return null;
    }

    /** Seam: the ECU the apply sequence and trim reads talk to. */
    /** The connected ECU as the console has it, for tests of what it answers without a link. */
    VeApplySequence.Ecu liveEcuForUnitTest() {
        return new LiveEcu();
    }

    void setEcuForUnitTest(VeApplySequence.Ecu ecu) {
        this.ecu = ecu;
        clearSave = clearSave();
    }

    private List<VeAutotune> tunes() {
        List<VeAutotune> tunes = new ArrayList<>();
        previews.forEach(p -> tunes.add(p.tune));
        return tunes;
    }

    /** For tests: the tables' objects, in tab order. */
    /** For tests: per table the cockpit's counts (done, changing, needs more data); null with no tables. */
    int[][] cellCountsForUnitTest() {
        return cellCounts;
    }

    @Nullable
    int[][] lookCountsForUnitTest() {
        return lookCounts;
    }

    List<VeAutotune> tunesForUnitTest() {
        return tunes();
    }

    /** The learned trims the preview, Apply and Move trims go by. */
    @Nullable
    double[][][] trimsForUnitTest() {
        return trims;
    }

    /**
     * For tests: the running session is one whose Start moved these learned trims into the VE, and {@code trimFree} is
     * the VE from before the move, in {@link VeLiveSession#veBytes} order.
     */
    void trimFreeStartForUnitTest(byte[][] trimFree, double[][][] moved) {
        liveTrimFreeVe = trimFree;
        liveMovedTrims = moved;
        startCleared = true;
    }

    /** The ECU adds learned trims to the fuel, so Apply must move them. */
    private boolean trimsCounted() {
        return ini != null && baseline != null && VeLtftTrims.correctionEnabled(ini, baseline);
    }

    /**
     * Once the engine stops after it ran, outside live tuning, the trims it learned meanwhile are read, so that Move
     * trims and the views see the ones the ECU has now; also once it has run on a connection whose trims may have been
     * read before the stored ones landed ({@link #engineHasRun}), and once after a restart ({@link #restartReadDue}).
     */
    private void trimsAfterRun(double rpm) {
        if (rpm > 0) {
            ranSinceTrimRead = true;
        }
        boolean stopped = rpm == 0 && ranSinceTrimRead;
        boolean restarted = restartReadDue();
        if ((stopped || runReadDue || restarted) && !liveActive() && livePending == null && trimsCounted()
                && !applyReading && (sequence == null || !sequence.busy())
                && (debtCheck == null || !debtCheck.busy())) {
            // [tag:ve_trim_load] After a load that timed out the stored trims may land later still: the read shows in the
            // views, but it does not count as read since the restart ({@link #trimsHere}) until the engine has run.
            boolean early = !stopped && !runReadDue && beforeRun();
            if (stopped) {
                ranSinceTrimRead = false;
            }
            runReadDue = false;
            readTrims(!early);
        }
    }

    /**
     * [tag:ve_trim_load] The ECU restarted since the trims were last asked for, and its newest frame does not say that it
     * still loads the stored ones: they are read once more. Where a check of an owed move is due, that comes first: it
     * may clear the trims, and they are read after it.
     */
    private boolean restartReadDue() {
        return restartsRead != loadProof.restarts() && ecu.connection() != null
            && ecu.connection() == loadFrameConnection && !loadPending() && VeLtftTrims.of(ini) != null
            && !debtCheckDue(now());
    }

    /** [tag:ve_trim_load] The newest frame of this connection says that the ECU still loads its stored trims. */
    private boolean loadPending() {
        return ecu.connection() == loadFrameConnection
            && VeAutotuneFrame.value(loadFrame, VeLtftTrims.LOAD_PENDING) >= 0.5;
    }

    /**
     * [tag:ve_trim_load] The engine has run on this connection: the stored trims have landed. Reads from before may not
     * show them, so the trims are read once more, and a check of an owed move that could not tell yet runs again.
     */
    private void engineHasRun() {
        if (!trimsCounted() || !(VeAutotuneFrame.value(loadFrame, VeLtftTrims.LOAD_ERROR) >= 0.5)) {
            // The firmware does not say, or its load did not time out: no read is in doubt.
            return;
        }
        runReadDue = true;
        if (debtCheck != null && debtCheck.waitsForRun()) {
            debtCheckConnection = null;
        }
    }

    /**
     * [tag:ve_trim_load] The ECU applies no trims while it loads its stored ones: a reading from then says what a cell
     * needs without them. It may add fuel at once, but once a negative trim is back it would take out what the trim
     * already does. So at the end of the load the cells that took such readings lose their data, as after a hand edit.
     */
    private void trimsLoading(VeAutotuneFrame frame) {
        double pending = frame.get(VeLtftTrims.LOAD_PENDING);
        if (pending >= 0.5) {
            framesLoading = trimsCounted();
        } else if (framesLoading && pending < 0.5) {
            framesLoading = false;
            previews.forEach(p -> p.tune.trimsLoaded(frame.time));
        }
    }

    /**
     * [tag:ve_trim_load] A read of the trims now says nothing about the stored ones: the ECU still loads them, or gave
     * up and the engine has not run since.
     */
    private boolean trimsLanding() {
        return beforeRun() || trimsCounted() && loadPending();
    }

    /** [tag:ve_trim_load] A read of the trims now may be from before the stored ones landed. */
    private boolean beforeRun() {
        return trimsCounted() && (loadNotReported() || loadProof.beforeRun(loadFrame, ecu.connection()));
    }

    /** [tag:ve_trim_load] The firmware reports the load, but no frame of this connection has come yet. */
    private boolean loadNotReported() {
        Object connection = ecu.connection();
        return connection != null && connection != loadFrameConnection
            && !Double.isNaN(VeAutotuneFrame.value(loadFrame, VeLtftTrims.LOAD_ERROR));
    }

    /**
     * [tag:ve_trim_load] The trims last read, unless they are of a connection before or from before the ECU restarted on
     * this one: those say nothing about its load now.
     */
    @Nullable
    private double[][][] trimsHere() {
        return trimsOn == ecu.connection() && trimsRestarts == loadProof.restarts() ? trims : null;
    }

    /**
     * [tag:ve_restore_after_move] A move of the learned trims, or the check of an owed one, cleared the ECU's trims or may
     * have: until they are read again none are known, neither for Restore starting VE nor for the cells of the stopped
     * session. A Start that finishes a move begins its session with reads of its own.
     */
    private void trimsWereCleared() {
        if (liveActive() || livePending != null) {
            return;
        }
        trims = null;
        previews.forEach(p -> p.tune.setTrims(null));
        dropLockedTrims();
        if (writer != null) {
            feedTrims(null, now());
        }
    }

    /** The trims just came from the ECU as it runs now. */
    private void trimsReadHere() {
        trimsOn = ecu.connection();
        trimsRestarts = loadProof.restarts();
        trimsReadAt = Double.NaN;
        trimsReadAtRun = engineRan;
        dropLockedTrims();
    }

    /** [tag:ve_locked_fit] The pane's own trims are read, or about to be: the locked cells go by them. */
    private void dropLockedTrims() {
        lockedTrims = null;
        lockedTrimsAsk++;
        lockedTrimsAskedAt = now();
    }

    /**
     * [tag:ve_locked_fit] Adds the time since the frame before to {@link #engineRan} when the engine ran at either end of
     * it, or when it is so long that a run in between went unseen.
     */
    private void countEngineRun(VeAutotuneFrame frame) {
        double now = now();
        double since = Double.isNaN(ranUnseenAt) ? frame.time - newestFrame : now - ranUnseenAt;
        ranUnseenAt = Double.NaN;
        ranSeenAt = now;
        engineWatch.takeRan();
        countEngineRun(since, !(VeAutotuneFrame.value(frame.values, VeSampleGates.RPM) == 0), now);
    }

    /**
     * [tag:ve_locked_fit] The same without a frame: while the ECU does not run the working tune yet (a VE typed in
     * Manual write mode waits there for as long as the operator likes, and the engine runs on), and for the time a
     * hidden tab rested. The first of these counts goes back to the newest frame. An engine that stood at the count
     * before and that no live poll showed running since has learned nothing, however long that was.
     */
    private void countUnseenRun() {
        double now = now();
        double since = now - (Double.isNaN(ranUnseenAt) ? ranSeenAt : ranUnseenAt);
        ranUnseenAt = now;
        boolean stood = !engineWatch.takeRan() && !engineRuns;
        countEngineRun(stood ? 0 : since, !stood && !engineWatch.stopped(), now);
    }

    private void countEngineRun(double since, boolean runs, double now) {
        // What kept the ECU's suspend until now had to be known at the count before.
        if (since > 0 && (runs || engineRuns || since > LEARNED_ON_SECONDS) && !(now <= suspendedUntil)) {
            engineRan += since;
        }
        engineRuns = runs;
        suspendedUntil = keptArmed() ? writer.keepArmed().tookAt() + VeKeepArmed.SUSPEND_SECONDS : Double.NaN;
    }

    /** The newest of these counts shows the engine running. */
    private boolean engineRuns;

    /**
     * [tag:ve_locked_fit] Live tuning reads the trims itself, while the ECU learns them ({@link #readTrimsLive}). A
     * session that keeps the ECU's suspend does not: the ECU learns again only once the suspend ran out, in Manual
     * write mode for one, and then the locked cells go by {@link #engineRan} as outside a session.
     */
    private boolean readsTrimsLive() {
        return liveActive() && trimsLearn();
    }

    /**
     * [tag:ve_locked_fit] Outside a live session the ECU goes on learning trims for as long as the engine runs, in one
     * that keeps its suspend once that ran out, and the VE that would fit a locked cell counts on the trim there: they
     * are read again each {@link #LIVE_TRIM_SECONDS} of such a run, for the lines of the locked cells; what a stopped
     * session's other cells show follows ({@link #newerTrims}). The preview, Apply and Move trims keep the trims of the
     * pane's own reads, whose rules they were made for. No read without a locked cell, on a hidden or closed tab, for a
     * tune that learns no trims or whose trims say nothing about the VE's cells, or while anything else works with the
     * ECU; one on the link stops between its pieces once Tuning has an edit or live tuning an upload to send.
     */
    private void readLockedTrims() {
        double readAtRun = lockedTrims != null ? lockedTrims.atRun : trimsReadAtRun;
        boolean live = liveActive();
        if (engineRan - readAtRun < LIVE_TRIM_SECONDS || now() - lockedTrimsAskedAt < LIVE_TRIM_SECONDS
                || hidden || readsTrimsLive() || livePending != null || !tuneLearnsTrims() || !trimsFitVe()
                || VeLtftTrims.of(ini) == null || ecu.connection() == null || runReadDue || loadPending()
                || beforeRun() || restartReadDue()
                || applyReading || sequence != null && sequence.busy() || debtCheck != null && debtCheck.busy()
                || debtCheckDue(now()) || trimClear != null && trimClear.busy() || writer != null && writer.inFlight()
                || live && liveUploadWaits || burnDue || burning() || ecu.burnRunning() || !anyLocked()) {
            return;
        }
        lockedTrimsAskedAt = now();
        int id = ++lockedTrimsAsk;
        Object connection = ecu.connection();
        int restarts = loadProof.restarts();
        double atRun = engineRan;
        ConfigurationImage tune = ecu.working();
        ecu.readTrims(read -> {
            if (id != lockedTrimsAsk || readsTrimsLive()) {
                return;
            }
            if (read == VeApplySequence.Ecu.GAVE_WAY) {
                lockedTrimsAskedAt = now() - LIVE_TRIM_SECONDS + LIVE_TRIM_WANTED_SECONDS;
            } else if (read != null) {
                lockedTrims = new LockedTrims(read, connection, restarts, atRun);
                if (trimClear != null) {
                    // [tag:ve_lean_rescue] Like any other read, it shows what the session's clears did.
                    trimClear.trimsRead();
                }
                tableView.takeCellsAgain();
            }
        }, () -> live && liveUploadWaits || ecu.working() != tune);
    }

    /** Some cell whose trim could be known is locked. */
    private boolean anyLocked() {
        for (Preview preview : previews) {
            VeAutotune tune = preview.tune;
            for (int row = 0; tune.reportsAppliedTrim() && row < tune.ve.y.length; row++) {
                for (int col = 0; col < tune.ve.x.length; col++) {
                    if (tune.isLocked(row, col)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * [tag:ve_locked_fit] The trim the ECU has in a cell now, as a fraction; NaN where it is not known. It is known
     * where the ECU applies none, or where the trims were read since its stored ones landed ([tag:ve_trim_load]),
     * belong to the VE's own load ([tag:ve_trim_other_load]) and count in the readings, and the ECU cannot have learned
     * on for long since: while live tuning reads them itself by the readings of the cell since the read, else by the
     * time the engine ran, with or without readings the tab learns. Without a connection the ones last read are the
     * ones the ECU has.
     */
    private double trimNow(VeAutotune tune, int row, int col) {
        if (!trimsCounted()) {
            return 0;
        }
        Object connection = ecu.connection();
        if (!tune.reportsAppliedTrim() || !trimsFitVe()
                || connection != null && (runReadDue || loadPending() || beforeRun())) {
            return Double.NaN;
        }
        if (lockedTrims != null && !readsTrimsLive()) {
            double[][] bank = bankOf(lockedTrims.read, tune);
            return bank == null || connection != null && (lockedTrims.connection != connection
                || lockedTrims.restarts != loadProof.restarts()) || engineRan - lockedTrims.atRun > LEARNED_ON_SECONDS
                ? Double.NaN : bank[row][col];
        }
        boolean learnedOn = readsTrimsLive() ? tune.leanLastData(row, col) - trimsReadAt > LEARNED_ON_SECONDS
            : tuneLearnsTrims() && engineRan - trimsReadAtRun > LEARNED_ON_SECONDS;
        return !tune.hasTrims() || connection != null && trimsHere() == null || learnedOn ? Double.NaN : tune.trim(row, col);
    }

    /** The trims of the table's bank, or null where they are not of its size. */
    @Nullable
    private static double[][] bankOf(@Nullable double[][][] read, VeAutotune tune) {
        int bank = tune.trimBank;
        return read != null && bank >= 1 && bank <= read.length && read[bank - 1].length == tune.ve.y.length
            && read[bank - 1][0].length == tune.ve.x.length ? read[bank - 1] : null;
    }

    /**
     * [tag:ve_after_stop] The table's trims of the read for the locked cells' lines, where that is the newest: the trim
     * a session's other cells name, and after its Stop the one that may hold them. Null where the tab's own read is
     * newer.
     */
    @Nullable
    private double[][] newerTrims(VeAutotune tune) {
        return lockedTrims == null || readsTrimsLive() ? null : bankOf(lockedTrims.read, tune);
    }

    /** [tag:ve_after_stop] The newest read of the ECU's trims, whichever it is; for the texts that say what it shows. */
    @Nullable
    private double[][][] newestTrims() {
        return lockedTrims == null || readsTrimsLive() ? trims : lockedTrims.read;
    }

    /** Reads the learned trims for the preview; Apply reads them again. */
    void readTrims() {
        readTrims(true);
    }

    /** @param counts the answer counts as read since the ECU last restarted ({@link #trimsHere}) */
    private void readTrims(boolean counts) {
        if (carrying) {
            // The live session's trims stay: a read on its way still lands.
            previewTrims(trims);
            return;
        }
        int id = ++trimRead;
        keepTrimsAfterStop();
        trims = null;
        dropLockedTrims();
        previews.forEach(p -> p.tune.setTrims(null));
        // While an Apply is under way the ECU's trims are about to be cleared; they are read again once it is done.
        if (!trimsCounted() || previews.isEmpty() || VeLtftTrims.of(ini) == null
                || sequence != null && sequence.busy() || debtCheck != null && debtCheck.busy()) {
            return;
        }
        if (!loadPending()) {
            // [tag:ve_trim_load] Asked once per restart, whatever the answer; a read during the load does not count.
            restartsRead = loadProof.restarts();
        }
        ecu.readTrims(read -> {
            if (id == trimRead) {
                if (counts) {
                    trimsReadHere();
                }
                previewTrims(read);
                clearsSeen();
            }
        });
    }

    /**
     * [tag:ve_after_stop] A stopped session's cells go by the trims read last until others are read: they are kept in
     * the session before the tab lets go of them for a read that may fail.
     */
    private void keepTrimsAfterStop() {
        double[][][] last = lockedTrims != null ? lockedTrims.read : trims;
        if (last != null && writer != null && !liveActive()) {
            feedTrims(last, now());
        }
    }

    private void showTrims(@Nullable double[][][] read) {
        if (read == null) {
            keepTrimsAfterStop();
        }
        trimsReadHere();
        previewTrims(read);
        clearsSeen();
    }

    /** [tag:ve_lean_rescue] {@link #trims} was read just now: it shows what the session's clears did. */
    private void clearsSeen() {
        if (trims != null && trimClear != null) {
            trimClear.trimsRead();
        }
        whenKnown(this::ecuTrimsSeen);
    }

    /** [tag:ve_trim_debt_ecu] What the trims read last say, once it is known whose they are. */
    private void ecuTrimsSeen() {
        if (trimsHere() != null && !loadPending() && !beforeRun() && clearedHere()) {
            clearSave.trimsRead(trims);
        }
        takeUnnamed();
    }

    private void previewTrims(@Nullable double[][][] read) {
        trims = read;
        for (Preview preview : previews) {
            // The preview shows what Apply's default plan writes ([tag:ve_trim_left_out]).
            preview.tune.setTrims(bankOf(read, preview.tune), baseline == null ? Double.NaN : removeLimit(baseline));
        }
        updateApply();
    }

    /** Why the tune cannot be edited for Apply now, or null. */
    @Nullable
    private String editProblem() {
        String limitsProblem = limitsPanel.problem();
        if (limitsProblem != null) {
            return limitsProblem;
        }
        if (context.isTuneReviewInProgress()) {
            return "A tune review is open in Tuning. Finish it, then apply.";
        }
        if (!context.isRemoteTuningAllowed() || !context.getLinkManager().canEditRemoteTune()) {
            return "This remote session may not change the tune. Ask the ECU owner to allow tuning, then apply.";
        }
        BinaryProtocol bp = context.getBinaryProtocol();
        if (context.isOfflineMode() || bp == null || bp.isClosed() || bp != protocol) {
            return "The ECU is not connected. Connect it, then apply.";
        }
        if (oldTune()) {
            return OLD_TUNE;
        }
        if (!matches(bp.getControllerConfiguration()) || !matches(context.getCurrentConfigurationImage())) {
            return context.tuneWriteSettings.isManual()
                ? "The ECU does not run the working tune: it was not written to it. Press Write to ECU in Tuning, then apply."
                : "The ECU does not run the working tune yet. Wait for Tuning to send it, then apply.";
        }
        return null;
    }

    /** [tag:ve_ecu_restart] The ECU restarted on this connection: the console's copy of its tune is old. */
    private boolean oldTune() {
        return loadProof.restartedOn(ecu.connection());
    }

    /** Fresh live data shows RPM 0: nothing is learned and no fuel is burned ([tag:ve_trim_move]). */
    boolean engineStopped() {
        return !latest.isEmpty() && wallClock.getAsLong() - lastFrame <= LiveChannelFeed.STALE_MILLIS
            && latest.getOrDefault("RPMValue", Double.NaN) == 0;
    }

    /** Fresh live data shows the engine turning. */
    boolean engineRunning() {
        return !latest.isEmpty() && wallClock.getAsLong() - lastFrame <= LiveChannelFeed.STALE_MILLIS
            && latest.getOrDefault("RPMValue", Double.NaN) > 0;
    }

    /** Why the learned trims cannot be moved now, or null. */
    @Nullable
    private String trimProblem(ConfigurationImage image) {
        if (context.getLinkManager().isRemoteSupportOperator()) {
            return "Apply has to move and clear the ECU's learned trims, and a remote session cannot clear them. Ask "
                + "the ECU owner to apply, or turn off Apply Correction under Long term fuel trim in Tuning.";
        }
        if (!VeLtftTrims.veUsesFuelingLoad(ini, image)) {
            return "The VE table uses another load (VE override) than the learned trims, so a cell's trim belongs to "
                + "another operating point and cannot be moved into it. Turn off Apply Correction under Long term fuel trim in Tuning to "
                + "apply.";
        }
        if (context.tuneWriteSettings.isManual()) {
            return VeApplySequence.MANUAL + ", then apply.";
        }
        if (oldTune()) {
            return OLD_TUNE;
        }
        if (!ecuKnown()) {
            return NO_LIVE_DATA;
        }
        return engineStopped() ? null : VeApplySequence.stopEngine(false);
    }

    /**
     * [tag:ve_ecu_restart] Why Start, Apply, a trim move, Restore and the Burn do nothing on a connection the console
     * could not open again: they go by its copy of the ECU's RAM, but the ECU runs its burned VE instead, and clearing
     * the trims on that one could run it lean.
     */
    static final String OLD_TUNE = "The ECU restarted, so the tune the console read from it may be old. Reconnect to "
        + "the ECU, then try again.";

    /** A text written for Apply, worded for the Move trims button. */
    private static String forMoveButton(String problem) {
        return problem.replace(VeApplySequence.stopEngine(false),
                VeApplySequence.stopEngine(VeApplySequence.MOVE_OR_APPLY))
            .replace("then apply", "then move them").replace("to apply.", "to move them.");
    }

    /** {@link #trimProblem} worded for live tuning's Start. */
    @Nullable
    private String liveTrimProblem(ConfigurationImage image) {
        String problem = trimProblem(image);
        return problem == null ? null : problem.equals(VeApplySequence.stopEngine(false))
            ? VeApplySequence.stopEngine(true) : forStart(problem);
    }

    /** A text written for Apply, worded for live tuning's Start. */
    static String forStart(String text) {
        return text.replace("then apply", "then start").replace("to apply.", "to start.");
    }

    /** Says why Apply to ECU did nothing. */
    private void refuse(String text) {
        applyState.setText(text);
        openSettingsFor(text);
        refusalTitle = VeApplyWindow.TITLE;
        notifier.accept(text);
    }

    /** Says why live tuning or Restore starting VE did nothing. */
    private void refuseLive(String text) {
        setLiveNote(text);
        openSettingsFor(text);
        refusalTitle = VeLiveWindow.TITLE;
        if (!startWaited) {
            notifier.accept(text);
        }
    }

    /** The title of the last refusal's window. */
    String refusalTitle() {
        return refusalTitle;
    }

    /**
     * [tag:ve_result_line] The operator starts an action in the pane (Start live tuning, Stop, Apply, Restore, Move
     * trims, Reset data, Clear marks): the result lines of earlier actions go, and the action writes its own. These
     * are {@link #liveNote} (refusals, cancels, what Restore did not do), {@link #applyState} unless an Apply or a move
     * is still busy and says how far it is, and with {@code dataToo} (Start and Reset data) the data line of the last
     * tune change ({@link #dataState}).
     */
    private void actionStarted(boolean dataToo) {
        if (sequence == null || !sequence.busy()) {
            applyState.setText("");
        }
        if (dataToo) {
            showDataLine(null, true);
        }
        startWaits = null;
        startWaited = false;
        setLiveNote(null);
    }

    /** [tag:ve_result_line] Clear marks' own line: it clears touched marks only. */
    static String marksClearedText(int cells) {
        return cells == 0 ? "No touched marks to clear." : "Touched marks cleared on " + cells
            + (cells == 1 ? " cell." : " cells.");
    }

    /** Says this about live tuning until the next action; null drops what was said. */
    private void setLiveNote(@Nullable String note) {
        liveNote = note;
        reportNote = null;
        showLive();
    }

    /** The notes, then live tuning's own state. */
    private void showLive() {
        liveState.setText(noteAnd(writer == null ? "" : liveText(true)));
        liveShown = noteAnd(writer == null ? "" : liveText(false));
        showSessionArea();
    }

    private String noteAnd(String state) {
        String text = "";
        for (String part : new String[]{liveNote, reportNote, state}) {
            if (part != null && !part.isEmpty()) {
                text += text.isEmpty() ? part : "  " + part;
            }
        }
        return text;
    }

    /** {@link #liveState} as {@link #sessionArea} shows it. */
    private String liveShown = "";

    /** While live tuning runs the counts come first, so that a message that comes or goes moves none of them. */
    private void showSessionArea() {
        boolean live = writer != null && writer.active();
        String counts = sessionLine.getText().trim();
        String first = live ? counts : liveShown;
        String second = live ? liveShown : counts;
        String text = first.isEmpty() || second.isEmpty() ? first + second : first + "\n" + second;
        if (!text.equals(sessionShown.getText())) {
            sessionShown.setText(text);
        }
        sessionArea.setReserveText(comingText());
    }

    /**
     * [tag:ve_fixed_status_height] The longest text to come, so that the area keeps its lines and moves no table: while
     * live tuning writes, what its state and the session line would say right after Stop now; while the result card
     * shows, the session line that comes back when it closes; empty otherwise. With both cylinders in the line,
     * whichever table shows. The card itself, which opens above the table, does move it ([tag:ve_result_card]).
     */
    private String comingText() {
        if (writer == null || !writer.active()) {
            return resultShows() ? liveShown + "\n" + cellsText(true, null, -1) : "";
        }
        StringBuilder text = new StringBuilder("Stopped. ").append(THIS_SESSION).append(summary(true));
        if (burnRefused() && unburned()) {
            text.append(' ').append(burnAdvice()).append(", or Restore starting VE.");
            String keyCycle = keyCycle();
            if (keyCycle != null) {
                text.append(' ').append(keyCycle);
            }
        }
        return text.append('\n').append(cellsText(true, null, -1)).toString();
    }

    /** The longest {@link #comingText} in the usual case, with the limits set: every cell at its session limit. */
    private String longestSession() {
        List<String> changes = new ArrayList<>();
        List<String> cells = new ArrayList<>();
        for (Preview preview : previews) {
            String name = VeTableView.cylinderName(preview.tune.ve.title);
            int all = preview.tune.ve.x.length * preview.tune.ve.y.length;
            int[] counts = new int[VeCellNeed.Look.values().length];
            Arrays.fill(counts, all);
            changes.add(VeLiveSession.changedText(name, all, 0.5, all, limits));
            cells.add(name + ": " + String.join(", ", countTexts(counts, true)));
        }
        return "Stopped. " + THIS_SESSION + String.join("; ", changes) + ".\n" + NOW + String.join("; ", cells) + ".";
    }

    /** An entry in Settings that is not valid blocked the action: Settings opens to show it. */
    private void openSettingsFor(String text) {
        if (limitsPanel.problem() != null && text.startsWith(VeLimitsPanel.FIX)) {
            settingsSection.openAtLimits();
        }
    }

    private void applyChanges() {
        if (applyReading) {
            applyState.setText("Reading the ECU's learned trims...");
            return;
        }
        if (sequence != null && sequence.busy()) {
            refuse("The last Apply is still in progress: " + sequence.message());
            return;
        }
        if (debtCheck != null && debtCheck.busy()) {
            refuse("The ECU's learned trims are being checked: " + debtCheck.message());
            return;
        }
        String problem = editProblem();
        if (problem == null && (collect.isSelected() || engine == null || engine.collectingPending())) {
            problem = "Pause collection and wait a moment for the last readings, then apply.";
        }
        if (problem == null && !unfinishedMove() && previews.stream().noneMatch(p -> p.tune.ready())) {
            problem = NO_DATA;
        }
        if (problem == null && trimsCounted() && (VeLtftTrims.of(ini) == null || VeLtftTrims.resetCommand(ini) == null)) {
            problem = "The ECU adds learned trims to the fuel, but this firmware cannot show or clear them, so Apply "
                + "cannot move them into the VE. Turn off Apply Correction under Long term fuel trim in Tuning to apply.";
        }
        if (problem != null) {
            refuse(problem);
            return;
        }
        ConfigurationImage reviewed = baseline;
        if (!trimsCounted()) {
            chooseAndApply(reviewed, null);
            return;
        }
        applyState.setText("Reading the ECU's learned trims...");
        int id = ++applyRead;
        applyReading = true;
        updateApply();
        ecu.readTrims(read -> {
            if (id != applyRead) {
                return;
            }
            applyReading = false;
            updateApply();
            if (baseline != reviewed) {
                refuse("The tune changed while the trims were read. Nothing changed; apply again.");
                return;
            }
            showTrims(read);
            if (read == null) {
                refuse("The ECU's learned trims could not be read, so Apply is not safe now. Nothing changed. Check "
                    + "the connection, then apply again.");
                return;
            }
            if (!trimsLoaded(read)) {
                return;
            }
            VeTrimDebt resumed = resumable(read);
            if (resumed != null) {
                resume(resumed, false, null, read);
            } else if (previews.stream().noneMatch(p -> p.tune.ready())) {
                refuse(NO_DATA);
            } else {
                chooseAndApply(reviewed, read);
            }
        });
    }

    static final String NO_DATA = "No cell has enough data to change yet. Collect more, then apply.";

    /**
     * @param selected per table whether the ride data may change it; one more element, when there, says whether large
     *                 negative high-load trims are folded into the VE as well ([tag:ve_trim_left_out])
     */
    private VeApplyPlan plan(ConfigurationImage image, @Nullable double[][][] bankTrims, boolean[] selected) {
        boolean fold = selected.length > previews.size() && selected[previews.size()];
        return new VeApplyPlan(image, tunes(), bankTrims, selected, limits, fold, removeLimit(image));
    }

    /** The largest trim the ECU may take out, as a fraction: the tune's limit, at most the firmware's. */
    private double removeLimit(ConfigurationImage image) {
        Double percent = ini == null ? null : VeAutotune.setting(ini, image, "ltft_maxRemove");
        return percent == null || !(percent > 0) ? VeApplyPlan.FIRMWARE_REMOVE_LIMIT
            : Math.min(percent / 100, VeApplyPlan.FIRMWARE_REMOVE_LIMIT);
    }

    private void chooseAndApply(ConfigurationImage reviewed, @Nullable double[][][] bankTrims) {
        // The last element is the fold of large negative high-load trims, not ticked by default.
        boolean[] all = new boolean[previews.size() + 1];
        Arrays.fill(all, 0, previews.size(), true);
        VeApplyPlan first = plan(reviewed, bankTrims, all);
        if (first.refusal != null) {
            refuse(first.refusal + " Nothing changed.");
            return;
        }
        String engineProblem = first.movesTrims ? trimProblem(reviewed) : null;
        if (engineProblem != null) {
            refuse(engineProblem);
            return;
        }
        EcuRun run = new EcuRun();
        boolean[] chosen = chooser.choose(this, all, selected -> plan(reviewed, bankTrims, selected));
        if (chosen == null) {
            applyState.setText("Apply cancelled. Nothing changed.");
            return;
        }
        // The dialog was open for a while: check everything again.
        String problem = baseline != reviewed ? "The tune changed while the Apply window was open. Nothing changed; "
            + "apply again." : !(bankTrims == null ? run.sameLink() : run.lasts()) ? ECU_CHANGED : editProblem();
        VeApplyPlan plan = plan(reviewed, bankTrims, chosen);
        if (problem == null && !plan.learnsAnything()) {
            problem = "No chosen table has a cell to change. Nothing changed.";
        }
        if (problem == null && plan.movesTrims) {
            problem = trimProblem(reviewed);
        }
        if (problem != null) {
            refuse(problem);
            return;
        }
        expectMarks(plan, reviewed);
        if (plan.movesTrims) {
            noteStartFuel(bankTrims, plan);
            startMove(plan.movePlan(bankTrims), newRecord(plan, bankTrims), plan.learnedCells(), false, false);
        } else {
            sequence = new VeApplySequence(plan, ecu);
            sequence.start(now());
            plainApplied();
            showApplyState();
            if (sequence.busy()) {
                applyTimer.start();
            }
        }
        if (sequence.phase() == VeApplySequence.Phase.FAILED) {
            marks.dropExpected();
        }
        if (sequence.phase() != VeApplySequence.Phase.FAILED) {
            // A new pass needs new data on the new tables.
            baseline = null;
            refresh();
            flaggedFuelPlan = plan;
            flaggedFuelSequence = sequence;
            recordFlaggedFuelOnceApplied();
        }
    }

    /**
     * The one clock of live tuning: ticks, Start and the trim reads' times all come from it, so that a read's age is
     * measured on the clock the session runs on ([tag:ve_trim_floor]). Tests and the picture maker set their own.
     */
    java.util.function.DoubleSupplier liveClock = () -> System.nanoTime() / 1e9;
    /**
     * The wall clock that tells fresh live data from stale ({@link LiveChannelFeed#STALE_MILLIS}), in milliseconds;
     * tests set their own so that a pause of the test machine does not make their frames stale.
     */
    java.util.function.LongSupplier wallClock = System::currentTimeMillis;

    private double now() {
        return liveClock.getAsDouble();
    }

    /** The record of a new move: it replaces the one before, and carries over trims flash may still hold. */
    private VeTrimDebt newRecord(VeApplyPlan plan, double[][][] bankTrims) {
        return VeTrimDebt.next(fittingDebt(), plan.oldBytes(), bankTrims, plan.newBytes(), plan.bridgeBytes());
    }

    /** The record in hand when it is about this ECU with this firmware and these VE tables, else null. */
    @Nullable
    private VeTrimDebt fittingDebt() {
        return ecuKnown() ? lastDebt() : null;
    }

    /**
     * [tag:ve_trim_debt_ecu] The same, and also until the ECU of a new connection told who it is: for what must stay as
     * careful in that moment as it was on the connection before, and changes neither the ECU nor the record.
     */
    @Nullable
    private VeTrimDebt lastDebt() {
        return storedDebt != null && ini != null && ini.getSignature() != null && !otherEcu()
            && storedDebt.fits(ini.getSignature(), veLayout()) ? storedDebt : null;
    }

    /** [tag:ve_trim_debt_ecu] {@link #storedDebt} is the connected ECU's; without a connection, the last one's. */
    private boolean ecuKnown() {
        return ecu.connection() == null || debtEcu.equals(ecu.id());
    }

    /** [tag:ve_trim_debt_ecu] The connected ECU told that it is not the one {@link #storedDebt} is about. */
    private boolean otherEcu() {
        String id = ecu.connection() == null ? null : ecu.id();
        return id != null && !id.equals(debtEcu);
    }

    /** The live data told who the connected ECU is; tests call it, as their ECU sends none. */
    void ecuTold() {
        takeEcu();
        takeData();
    }

    /** [tag:ve_trim_debt_ecu] The connected ECU told that the collected data and the locks are another one's. */
    private boolean otherEcusData() {
        String id = ecu.connection() == null ? null : ecu.id();
        return id != null && !id.equals(VeTrimDebts.UNNAMED) && !dataEcu.equals(VeTrimDebts.UNNAMED)
            && !id.equals(dataEcu);
    }

    /**
     * [tag:ve_trim_debt_ecu] The readings of one ECU say nothing of another one that runs the same tune, and would take
     * fuel out of cells it never ran in: they go, and the locks, as for an ECU with another tune. Where one of the two
     * tells no name, nothing says that they are two. Called only where nothing else works with the tables.
     */
    private void takeData() {
        if (ecu.connection() == null || !ecuKnown() || tuneUnread()) {
            return;
        }
        if (otherEcusData()) {
            forgetLocks();
            // [tag:ve_result_card] The session was the other one's too, also where its readings are gone already.
            closeResult();
            if (hasData()) {
                String said = dataState.getText();
                restart(protocol, ini, context.getCurrentConfigurationImage(), ANOTHER_ECU_DATA);
                if (said.equals(NOTE_UNREADABLE)) {
                    dataState.setText(said);
                }
            } else {
                tableView.unlockShown();
            }
        }
        if (!debtEcu.equals(VeTrimDebts.UNNAMED)) {
            dataEcu = debtEcu;
        }
    }

    private void forgetLocks() {
        tableView.forgetLocks();
        dataEcu = VeTrimDebts.UNNAMED;
    }

    /**
     * [tag:ve_trim_debt_ecu] Takes the record of the connected ECU in hand, once that ECU told who it is. A tab that
     * looks sees the tune of another ECU first. One that rests hidden is only here for what waits, and does without,
     * but not with other firmware: the tab still has the tables of the one before, and that ECU's record fits its own.
     * The record in hand before is saved under its own ECU first, with what live tuning's writes added to it in memory
     * only. Then comes what happened on this connection meanwhile.
     */
    private void takeEcu() {
        Object connection = ecu.connection();
        String id = connection == null ? null : ecu.id();
        boolean other = id != null && !id.equals(debtEcu);
        if (id == null || other && (sequence != null && sequence.busy()
                || tuneUnread() && !(restsHidden() && sameIni(context.iniFileState.getIniFileModel())))) {
            return;
        }
        if (other) {
            if (moveRecord != null) {
                moveEnded();
            }
            if (liveActive()) {
                // It runs the same tune, but the readings, the trims and the zeros of the clears are not its own.
                endLive(ANOTHER_ECU);
                collect.setSelected(false);
            }
            storeWritten();
            dropDebtCheck();
            savingDebt = null;
            debtSave++;
            debtSaveDeadline = Double.POSITIVE_INFINITY;
            restoreRecord = null;
            // [tag:ve_burn] A Burn that Stop or Restore still owes is for the ECU before.
            burnDue = false;
            // What the last move or Apply did, or what is left to do, is about the ECU before.
            applyState.setText("");
            debtEcu = id;
            loadDebt();
        }
        if (other || debtEcuOn != connection) {
            debtEcuOn = connection;
            takeUnnamed();
        }
        List<Runnable> entries = untoldOn == connection ? new ArrayList<>(untold) : Collections.emptyList();
        untold.clear();
        entries.forEach(Runnable::run);
    }

    /**
     * [tag:ve_trim_debt_ecu] Does this for the connected ECU now, or once {@link #takeEcu} took it. Live tuning's
     * writes and Burns never wait for that, only what the record says of them; on another connection it is dropped.
     */
    private void whenKnown(Runnable entry) {
        takeEcu();
        if (ecuKnown()) {
            entry.run();
            return;
        }
        if (untoldOn != ecu.connection()) {
            untold.clear();
            untoldOn = ecu.connection();
        }
        untold.add(entry);
    }

    /** Reads the saved record of {@link #debtEcu}. */
    private void loadDebt() {
        storedDebt = debts.load(debtEcu);
        if (debts.damaged(debtEcu)) {
            forgetDebt();
            dataState.setText(NOTE_UNREADABLE);
        }
    }

    private static final String NOTE_UNREADABLE = "A saved note about the ECU's learned trims could not be read. If an "
        + "Apply moved them into the VE before, check the trims in Tuning before running the engine under load.";

    /** [tag:ve_trim_debt_ecu] Another record is in hand: the check of the one before is over, and this one is due. */
    private void dropDebtCheck() {
        if (debtCheck != null) {
            if (debtCheck.message().equals(applyState.getText())) {
                applyState.setText("");
            }
            debtCheck.cancel();
            debtCheck = null;
        }
        debtCheckRuns = false;
        debtCheckConnection = null;
        debtRetryOn = null;
        debtVe = null;
    }

    /**
     * [tag:ve_trim_debt_ecu] The record that names no ECU, of an older console or of an ECU that tells none, may be the
     * connected ECU's. Its trims prove that: the record moves to it. A VE that only the move made does not, as another
     * ECU may run a copy of the tune: this ECU takes a copy, once, and the record stays for the one that holds the
     * trims. Without either it stays as it is, and says nothing here. A record of its own is replaced only when nothing
     * waits on it and it does not tell the same.
     */
    private void takeUnnamed() {
        byte[][] ve = ini == null || debtEcu.equals(VeTrimDebts.UNNAMED) || ecu.connection() == null || !ecuKnown()
            || sequence != null && sequence.busy() ? null : veBytes(ecu.ram());
        VeTrimDebt old = ve == null ? null : debts.load(VeTrimDebts.UNNAMED);
        if (old == null || !old.fits(ini.getSignature(), veLayout())) {
            return;
        }
        double[][][] read = trimsHere();
        double[][][] kept = read == null || loadPending() || beforeRun() ? null : read;
        boolean proven = read != null && old.back(read) != null;
        if (!proven && (old.copiedTo.contains(debtEcu) || !old.ranOn(ve, kept))) {
            return;
        }
        VeTrimDebt own = fittingDebt();
        boolean ownTells = own != null && (proven ? own.back(read) != null : own.ranOn(ve, kept));
        if (!ownTells) {
            if (storedDebt != null && !storedDebt.owesNothing()) {
                return;
            }
            VeTrimDebt taken = debts.load(VeTrimDebts.UNNAMED);
            taken.ecu = debtEcu;
            taken.copiedTo.clear();
            debts.save(taken);
            dropDebtCheck();
            storedDebt = taken;
            old.copiedTo.add(debtEcu);
        }
        if (proven ? debts.clear(VeTrimDebts.UNNAMED) : debts.save(old)) {
            saveSettings.run();
        }
    }

    /** [tag:ve_ecu_restart] The ECU came up with this VE: what became of the Burns in doubt is known. */
    private void flashHolds(byte[][] ve) {
        if (storedDebt != null && storedDebt.burnIsUnsure()) {
            storedDebt.flashHolds(ve);
            storeDebt(storedDebt);
        }
    }

    /**
     * [tag:ve_trim_move] Runs a move of learned trims into the VE, recorded first as unfinished, so that a STOP or a
     * console restart leaves the record that Start or Apply finishes it from.
     */
    private void startMove(VeTrimMove.Plan move, VeTrimDebt record, int cells, boolean live, boolean overwrite) {
        startMove(move, record, cells, live, overwrite, null, false);
    }

    /** What the finished move says of the cells it left out of the fold ([tag:ve_trim_left_out]); null for none. */
    @Nullable
    static String leftOutNote(VeApplyPlan plan) {
        int cells = plan.leftOutCells();
        return cells == 0 ? null : String.format(Locale.ROOT, "%d high-load %s kept %s VE and now %s up to %s %% "
            + "more fuel: tune %s live.", cells, cells == 1 ? "cell" : "cells", cells == 1 ? "its" : "their",
            cells == 1 ? "gets" : "get", VeLimits.number(Math.round(plan.leftOutGainPercent() * 10) / 10.0),
            cells == 1 ? "it" : "them");
    }

    /**
     * @param note said once the move is done, or null
     * @param fromButton the Move trims button started it: its texts name that button
     */
    private void startMove(VeTrimMove.Plan move, VeTrimDebt record, int cells, boolean live, boolean overwrite,
                           @Nullable String note, boolean fromButton) {
        beforeMove = record != storedDebt ? fittingDebt() : null;
        moveRecord = record;
        record.moving = true;
        storeDebt(record);
        debtCheck = null;
        debtCheckRuns = false;
        debtCheckConnection = ecu.connection();
        sequence = new VeApplySequence(move, cells, live, overwrite, ecu).note(note);
        if (fromButton) {
            sequence.fromMoveButton();
        }
        sequence.start(now());
        moveEnded();
        showApplyState();
        if (sequence.busy()) {
            applyTimer.start();
        }
    }

    /** The session whose fuel of Start the move that runs now noted; null when none runs or it was noted before. */
    @Nullable
    private VeLiveSession startFuelNoted;
    /** What the move that runs now began with; null once it ended. */
    @Nullable
    private VeTrimDebt moveRecord;

    /**
     * [tag:ve_restore_after_move] A move of the learned trims begins while Restore starting VE is still offered for the
     * session before: the trims that were part of the fuel of Start are cleared from here on, so Restore counts them in.
     * Noted once: a later move clears trims the ECU learned since, which are no part of that fuel.
     * @param read the ECU's trims right before the move
     * @param plan what the move does, for the trims it leaves out; null when it finishes a recorded one
     */
    private void noteStartFuel(double[][][] read, @Nullable VeApplyPlan plan) {
        if (writer == null || writer.session.fuelAtStart != null) {
            return;
        }
        VeLiveSession session = writer.session;
        session.fuelAtStart = new VeStartFuel(session.tunes, session.startVe(), trimsAtStart(), read,
            (table, row, col) -> plan != null && plan.leavesOut(table, row, col), this::clearedLive);
        startFuelNoted = session;
    }

    /** [tag:ve_restore_after_move] Per bank, the trims the ECU added at Start; null where no read tells. */
    @Nullable
    private double[][][] trimsAtStart() {
        if (!writer.session.trimsCounted() || startCleared || !startHolds.isEmpty() && !anyTrim(liveStartTrims)) {
            // Whatever a read at Start may have missed is in the VE of Start already.
            return new double[0][][];
        }
        // [tag:ve_trim_load] Zeros read before the engine had run may miss the stored trims: they count as not read.
        return startedBeforeRun && !anyTrim(liveStartTrims) ? null : liveStartTrims;
    }

    private boolean clearedLive(int table, int row, int col) {
        return trimClear != null && trimClear.sent(table, row, col);
    }

    /**
     * [tag:ve_restore_after_move] The fuel of Start while the ECU holds trims again that are in the VE of Start; null
     * where it holds none of them.
     */
    @Nullable
    private VeStartFuel returnedFuel(double[][][] now) {
        return startHolds.stream().filter(held -> VeTrimMove.back(held, now)).findFirst()
            .map(back -> VeStartFuel.returned(writer.session.tunes, writer.session.startVe(), trimsAtStart(), back,
                this::clearedLive)).orElse(null);
    }

    /** A move that reached DONE: the trims in the ECU's RAM are cleared on this connection, the record says so. */
    private void moveEnded() {
        VeTrimDebt moved = moveRecord;
        if (!sequence.busy() && sequence.movesTrims() && moveRecord != null) {
            boolean nothing = sequence.phase() == VeApplySequence.Phase.FAILED && sequence.changedNothing();
            if (nothing && startFuelNoted != null) {
                startFuelNoted.fuelAtStart = null;
            } else if (!nothing && writer != null && writer.session.fuelAtStart != null) {
                writer.session.fuelAtStart.moved(moveRecord.flashTrims);
            }
            startFuelNoted = null;
            moveRecord = null;
            if (!nothing) {
                trimsWereCleared();
            }
        }
        if (beforeMove != null && !sequence.busy()) {
            if (sequence.phase() == VeApplySequence.Phase.FAILED && sequence.changedNothing()) {
                // Its facts (which VE is burned, which trims flash may hold) are still the ones that count.
                storeDebt(beforeMove);
            }
            beforeMove = null;
        }
        // [tag:ve_trim_debt_ecu] The record in hand is still the move's: takeEcu comes here before it takes another.
        if (sequence.movesTrims() && sequence.phase() == VeApplySequence.Phase.APPLIED && moved != null
                && storedDebt.moving) {
            storedDebt.moving = false;
            storedDebt.saved = false;
            storeDebt(storedDebt);
            debtCheck = VeTrimDebtCheck.moved(storedDebt, ecu, this::veBytes);
            debtCheckConnection = ecu.connection();
        }
    }

    /** An Apply without trims landed: the record follows the VE it wrote ({@link VeTrimDebt#wrote}). */
    private void plainApplied() {
        VeApplyPlan plan = sequence.plain();
        if (plan != null && sequence.phase() == VeApplySequence.Phase.APPLIED) {
            whenKnown(() -> {
                VeTrimDebt debt = fittingDebt();
                if (debt != null) {
                    debt.wrote(plan.oldBytes(), plan.newBytes());
                    storeDebt(debt);
                }
            });
        }
    }

    /**
     * Live tuning's own write of this VE landed in the ECU: the record follows it ({@link VeTrimDebt#wrote}). Kept in
     * memory only; Stop, a Burn and the end of an Apply save the record.
     */
    private void liveWrote(@Nullable byte[][] after) {
        if (after != null) {
            whenKnown(() -> recordLiveWrite(after));
        }
    }

    private void recordLiveWrite(byte[][] after) {
        if (restoreRecord != null && writer != null) {
            Consumer<byte[][]> record = restoreRecord;
            restoreRecord = null;
            record.accept(after);
            liveVe = after;
            return;
        }
        if (liveVe == null || Arrays.deepEquals(after, liveVe)) {
            return;
        }
        VeTrimDebt debt = fittingDebt();
        if (debt != null) {
            debt.wrote(liveVe, after);
        }
        liveVe = after;
    }

    /** The move was not finished, or undone after it finished: there is a record for Start or Apply to finish. */
    private boolean unfinishedMove() {
        VeTrimDebt debt = fittingDebt();
        return debt != null && debt.moving && trimsCounted();
    }

    /**
     * S6 of the move ([tag:ve_trim_move]): the record this press finishes, from the trims read now; null when there is
     * none. Otherwise a fresh plan from the VE and trims the ECU runs now keeps the present fuel; its record replaces
     * this one only once it is stored, and carries over the trims flash may still hold ({@link #newRecord}).
     */
    @Nullable
    private VeTrimDebt resumable(double[][][] read) {
        byte[][] ve = veBytes(ecu.ram());
        VeTrimDebt debt = fittingDebt();
        return debt != null && ve != null && VeTrimDebt.resumes(debt.check(ve, read)) ? debt : null;
    }

    /**
     * Finishes the recorded move; asks first when the VE tables were changed outside it.
     * @param read the ECU's trims now
     */
    private void resume(VeTrimDebt record, boolean live, @Nullable boolean[] chosen, double[][][] read) {
        Consumer<String> refusal = live ? this::refuseLive : this::refuse;
        String problem = context.getLinkManager().isRemoteSupportOperator() ? "Moving the learned trims is not offered "
            + "in a remote session. Ask the ECU owner to finish it." : context.tuneWriteSettings.isManual()
            ? VeApplySequence.MANUAL + "." : oldTune() ? OLD_TUNE
            : engineStopped() ? null : VeApplySequence.stopEngine(live);
        if (problem != null) {
            refusal.accept(problem);
            return;
        }
        VeTrimMove.Plan move = recordPlan(record);
        boolean overwrite = move.classify(ecu.ram(), ecu.working()) == VeTrimMove.Ve.OTHER;
        EcuRun run = new EcuRun();
        if (overwrite && !confirm.confirm(this, OVERWRITE)) {
            refusal.accept("Nothing changed.");
            return;
        }
        if (!run.lasts()) {
            refusal.accept(ECU_CHANGED);
            return;
        }
        noteStartFuel(read, null);
        startMove(move, record, 0, live, overwrite);
        if (sequence.phase() == VeApplySequence.Phase.FAILED) {
            refusal.accept(sequence.message());
            return;
        }
        livePending = chosen;
        showTabMarker();
        baseline = null;
        refresh();
        maybeBeginLive(now());
    }

    /** The record's move on this tune's VE tables. */
    private VeTrimMove.Plan recordPlan(VeTrimDebt record) {
        int[] offsets = new int[previews.size()];
        int[] cellSizes = new int[previews.size()];
        for (int i = 0; i < previews.size(); i++) {
            offsets[i] = previews.get(i).tune.ve.field.getOffset();
            cellSizes[i] = previews.get(i).tune.ve.field.getType().getStorageSize();
        }
        return record.plan(offsets, cellSizes);
    }

    static final String OVERWRITE = "Moving the learned trims into the VE did not finish, and the VE tables were "
        + "changed since. Finishing it writes the VE with the trims in over those changes. Cancel changes nothing.";

    /** {offset, size} of every VE table, in the tables' order. */
    private int[][] veLayout() {
        int[][] layout = new int[previews.size()][];
        for (int i = 0; i < previews.size(); i++) {
            VeAutotune tune = previews.get(i).tune;
            layout[i] = new int[]{tune.ve.field.getOffset(), tune.ve.field.getSize()};
        }
        return layout;
    }

    @Nullable
    private byte[][] veBytes(@Nullable ConfigurationImage image) {
        if (image == null || previews.isEmpty()) {
            return null;
        }
        byte[][] bytes = new byte[previews.size()][];
        for (int i = 0; i < previews.size(); i++) {
            VeAutotune tune = previews.get(i).tune;
            if (image.getSize() < tune.ve.field.getOffset() + tune.ve.field.getSize()) {
                return null;
            }
            bytes[i] = tune.veBytes(image);
        }
        return bytes;
    }

    /** Runs a change of these preferences and writes them to disk when it changed anything. */
    private void saving(Node node, Runnable change) {
        Map<String, Object> before = new HashMap<>(node.getConfig());
        change.run();
        if (!before.equals(node.getConfig())) {
            saveSettings.run();
        }
    }

    /**
     * Saves the record, so that a console restart does not forget it. [tag:ve_trim_debt_ecu] A new one is about the ECU
     * connected now; one that says which ECU and firmware it is about stays that one's, whatever is connected.
     */
    private void storeDebt(VeTrimDebt debt) {
        if (!debt.stamped() && ini != null && ini.getSignature() != null) {
            debt.stamp(debtEcu, ini.getSignature(), veLayout());
        }
        if (debt.stamped() && debts.save(debt)) {
            saveSettings.run();
        }
        if (!debt.stamped() || debt.ecu.equals(debtEcu)) {
            storedDebt = debt;
        }
    }

    /** Looks at the tune closer together than this miss no step a person makes. */
    private static final double WATCHED_SECONDS = 1;
    /** When {@link #tickDebt} last looked at the working tune. */
    private double debtLookedAt = Double.NEGATIVE_INFINITY;

    /**
     * While no move runs, checks on every new connection what the record says ([tag:ve_trim_move]). Needs live data,
     * to know that the ECU has loaded its stored trims.
     */
    void tickDebt(double now) {
        takeEcu();
        takeData();
        // A hidden tab does not look at the tune, and a tune that was loaded may come from anywhere.
        VeTrimDebt record = fittingDebt();
        byte[][] working = record == null ? null : veBytes(ecu.working());
        if (working != null) {
            record.sees(working, !loadSeen && now - debtLookedAt < WATCHED_SECONDS);
        }
        if (ecuKnown()) {
            debtLookedAt = now;
        }
        if (savingDebt != null && now > debtSaveDeadline) {
            // The link answers nothing while an earlier request holds it.
            debtSaved(debtSave, false);
        }
        if (debtCheck != null) {
            debtCheck.tick(now);
            if (debtCheckRuns && !debtCheck.busy()) {
                // The ECU's answers come between two looks: a check that ended by then is taken in here.
                debtCheckRuns = false;
                debtChecked();
            }
        }
        if (!debtVeHolds()) {
            debtVe = null;
        }
        if (!ecuKnown() || !debtCheckDue(now) || restoreRuns()) {
            return;
        }
        debtCheckConnection = ecu.connection();
        debtRetryOn = debtCheckConnection;
        debtRetryAt = now + VeApplySequence.ANSWER_SECONDS;
        if (debtVe == null) {
            keepDebtVe();
        }
        debtCheck = new VeTrimDebtCheck(storedDebt, ecu, ram -> ram != null && debtVeHolds() ? debtVe : veBytes(ram));
        debtCheckRuns = true;
        debtCheck.start(now, beforeRun());
        applyState.setText(debtCheck.message());
        if (!debtCheck.busy()) {
            debtCheckRuns = false;
            debtChecked();
        }
    }

    /**
     * [tag:ve_trim_load] Live tuning adds fuel while the check waits for its answer, or asks again: the trims came with
     * the VE of now, and what the session writes on it holds as much of them ({@link VeTrimDebt#wrote}).
     */
    private void keepDebtVe() {
        byte[][] ram = veBytes(ecu.ram());
        byte[][] working = veBytes(ecu.working());
        if (ram == null || working == null) {
            return;
        }
        if (!Arrays.deepEquals(ram, working)) {
            // Only live tuning's write on its way may lie between the two, not an edit of the tuner's.
            if (!liveActive() || !writer.inFlight() || !writer.holdsLastWrite(ecu.working())) {
                return;
            }
            ConfigurationImage taken = ecu.working().clone();
            writer.restoreLastTaken(taken);
            if (!Arrays.deepEquals(ram, veBytes(taken))) {
                return;
            }
        }
        debtVe = ram;
        debtVeNow = working;
        debtVeOn = ecu.connection();
    }

    /** The working tune's VE is {@link #debtVe} with nothing but live tuning's own writes on it. */
    private boolean debtVeHolds() {
        return debtVe != null && debtVeOn == ecu.connection()
            && Arrays.deepEquals(debtVeNow, veBytes(ecu.working()));
    }

    /**
     * [tag:ve_restore_after_move] Restore reads the trims, asks, or its VE is on its way: the check of an owed move
     * waits, as it may clear the trims that VE is for.
     */
    private boolean restoreRuns() {
        return applyReading && restoreRead == applyRead || restoreAsks || restoring();
    }

    /** The record is to be checked on this connection now. */
    private boolean debtCheckDue(double now) {
        Object connection = ecu.connection();
        // [tag:ve_ecu_restart] On an old copy of the VE the check could clear trims the ECU's VE does not hold.
        return !(sequence != null && sequence.busy() || lastDebt() == null || connection == null || oldTune()
            || connection == debtCheckConnection || loadNotReported()
            || connection == debtRetryOn && (debtCheck != null && debtCheck.waitsForLoad()
            ? ecu.trimLoad(null) == VeLtftTrims.Load.PENDING : now < debtRetryAt)
            || previews.isEmpty() || latest.isEmpty() || !trimsCounted() || VeLtftTrims.of(ini) == null
            || VeLtftTrims.resetCommand(ini) == null
            || VeLtftTrims.load(latest, null) == VeLtftTrims.Load.PENDING
            || debtCheck != null && debtCheck.busy());
    }

    private void debtChecked() {
        applyState.setText(debtCheck.message());
        if (storedDebt != null && storedDebt.settled(debtCheck.result())) {
            forgetDebt();
        } else if (storedDebt != null) {
            storeDebt(storedDebt);
        }
        if (debtCheck.phase() == VeTrimDebtCheck.Phase.FAILED) {
            // Asked again, on this connection or the next.
            debtCheckConnection = null;
        } else {
            debtRetryOn = null;
            if (debtCheck.result() != null) {
                debtVe = null;
            }
        }
        if (debtCheck.waitsForRun() && !beforeRun()) {
            // The engine ran while the answer was on its way.
            debtCheckConnection = null;
        }
        if (debtCheck.result() == VeTrimDebt.Check.CLEAR && liveActive()) {
            // [tag:ve_trim_floor] The trims the session holds are the ones just cleared: no removal counts on them.
            feedTrims(null, now());
            runReadDue = true;
        }
        if (debtCheck.result() == VeTrimDebt.Check.CLEAR) {
            trimsWereCleared();
        }
        showBurn();
        readTrims();
    }

    /** The ECU took a burn packet after the last write of this image, which Tuning knows, not this tab. */
    private void onBurned(ConfigurationImage burned) {
        burnLink = null;
        Object connection = ecu.connection() == null ? tuneLink : ecu.connection();
        if (loadProof.restartedOn(connection)) {
            // [tag:ve_ecu_restart] The ECU burned the tune it came up with, not this one.
            showBurn();
            return;
        }
        if (burnDoubt == null) {
            burnDoubt = new BurnDoubt();
        }
        burnDoubt.until = newestQueued();
        burnDoubt.on = connection;
        if (hidden && !timer.isRunning() && displayable.getAsBoolean()) {
            // A Burn from Tuning under a tab that rests: it looks until the doubt is over.
            countUnseenRun();
            timer.start();
        }
        if (sequence != null && !sequence.movesTrims()) {
            sequence.burned(burned);
            showApplyState();
        }
        byte[][] burnedNow = veBytes(burned);
        if (burnedNow != null) {
            if (!Arrays.deepEquals(burnedNow, burnedVe) && clearedHere()) {
                clearSave.burned();
            }
            burnedVe = burnedNow;
            burnSeen = true;
            showSession(true);
            if (writer != null) {
                showLive();
            }
        }
        boolean lastWrite = burnedNow != null && writer != null && writer.holdsLastWrite(burned);
        // The VE is taken out of it when it is entered: until then the tab may have the tables of other firmware.
        ConfigurationImage image = burned.clone();
        whenKnown(() -> recordBurned(veBytes(image), lastWrite));
    }

    /** @param lastWrite live tuning's newest write is burned, before its confirmation was taken in or after */
    private void recordBurned(@Nullable byte[][] ve, boolean lastWrite) {
        VeTrimDebt debt = fittingDebt();
        if (debt == null || ve == null) {
            // Nothing recorded, or only of another firmware.
            return;
        }
        if (lastWrite) {
            recordLiveWrite(ve);
        }
        if (burnDoubt != null) {
            burnDoubt.of(debt);
        }
        debt.burned(ve);
        storeDebt(debt);
        // [tag:ve_trim_load] Never while a load of the old trims may still land: it would be saved with them.
        if (sequence != null && sequence.busy() || debtCheck == null || !debtCheck.mayStillOwe()
                || debtCheckConnection != ecu.connection() || ecu.trimLoad(null) != VeLtftTrims.Load.LOADED
                || !debt.savesAfterBurn(ve)) {
            return;
        }
        // The burned VE contains the moved trims, cleared in the ECU's RAM since: its trims now are saved over them.
        int id = ++debtSave;
        savingDebt = debt;
        debtSaveDeadline = now() + VeApplySequence.ANSWER_SECONDS;
        long zeros = clearSave.count();
        EcuRun run = new EcuRun();
        ecu.saveTrims(ok -> {
            // [tag:ve_same_run] The word of an ECU that restarted since, or of another one, saves nothing of these.
            boolean counts = ok && run.lasts();
            if (counts) {
                clearSave.saved(zeros, run.connection, run.restarts);
            }
            debtSaved(id, counts);
        });
    }

    /** The ECU took the command that saves an earlier run's cleared trims, or did not answer it in time. */
    private void debtSaved(int id, boolean ok) {
        VeTrimDebt debt = savingDebt;
        if (id != debtSave || debt == null) {
            return;
        }
        debtSave++;
        savingDebt = null;
        debtSaveDeadline = Double.POSITIVE_INFINITY;
        debt.saved = ok;
        if (debt == storedDebt) {
            storeDebt(debt);
        }
        applyState.setText(ok ? SAVED : "Burned, but the ECU did not take the command to save its learned trims over "
            + "the moved ones. Press " + TuningToolbarWidget.BURN + " on this tab again to retry: until then a key cycle "
            + "brings the old trims back on top of the VE.");
        showBurn();
    }

    /** The ECU's RAM holds no moved trim any more, but may hold trims learned since: those belong to the new VE. */
    static final String SAVED = "Burned, and the ECU was asked to save its learned trims over the ones moved into the "
        + "VE. It saves them only when it may write its storage: with an SD card, after USB is unplugged with the "
        + "ignition on. If a key cycle brings the moved trims back, connect again: they are cleared on a VE that "
        + "already contains them.";

    /** Drops all collected data; asks first when there is much of it. */
    private void resetData() {
        if (engine != null && engine.passedSeconds > RESET_ASK_SECONDS && !resetConfirm.confirm(this,
                RESET_QUESTION)) {
            return;
        }
        endLive("Live tuning stopped: the collected data was reset.");
        restartKeepingFlaggedFuel(protocol, ini, context.getCurrentConfigurationImage(), "Collected data reset.");
        refresh();
    }

    /** Called by the apply timer; tests call it with their own clock. */
    void tickApply(double now) {
        if (sequence == null) {
            applyTimer.stop();
            return;
        }
        boolean wasBusy = sequence.busy();
        sequence.tick(now);
        moveEnded();
        if (wasBusy) {
            plainApplied();
        }
        recordFlaggedFuelOnceApplied();
        if (wasBusy && sequence.phase() == VeApplySequence.Phase.FAILED) {
            // [tag:ve_cell_marks] No value of that Apply counts as the tool's write any more.
            marks.dropExpected();
        }
        if (wasBusy) {
            // [tag:ve_result_line] The timer runs only while the sequence is busy: a finished Apply's line, gone at
            // the next action, does not come back.
            showApplyState();
        }
        if (wasBusy && !sequence.busy() && !liveActive()) {
            readTrims();
        }
        maybeBeginLive(now);
        showSession(false);
        if (!sequence.busy()) {
            applyTimer.stop();
        }
    }

    private void tickApply() {
        tickApply(now());
    }

    private void showApplyState() {
        applyState.setText(sequence == null ? "" : applyText(sequence.message()));
    }

    /**
     * {@link VeApplySequence#MOVED_FOR_LIVE} only while live tuning waits for the engine to start; a finished move
     * says only {@link #MOVED} once live tuning runs, as the session line then says what the Burn is for.
     */
    private String applyText(String text) {
        if (!text.equals(VeApplySequence.MOVED_FOR_LIVE)) {
            return liveActive() && sequence.movesTrims() && sequence.phase() == VeApplySequence.Phase.APPLIED ? MOVED
                : text;
        }
        if (liveActive() && writer.session.writes == 0 && ecu.engineStopped()) {
            return text;
        }
        return MOVED;
    }

    /** A live session may still write, now or after a pause. */
    boolean liveActive() {
        return writer != null && writer.active();
    }

    /**
     * While live tuning or a preview collects, the column keeps its target box even with Settings open: the floor that
     * Settings give way to grows by it ([tag:ve_cockpit_column_floor]).
     */
    boolean keepsTarget() {
        return liveActive() || collect.isSelected();
    }

    private boolean keptTarget;

    /**
     * Restore starting VE has nothing to write: the working tune holds the starting VE; [tag:ve_restore_after_move] after
     * a move that came after Start, and where the trims of one before it are back, the VE that gives the fuel of Start
     * with the trims last read, if they are known.
     * @param fuel {@link #fuelOfStart}
     */
    private boolean holdsFuelOfStart(@Nullable VeStartFuel fuel) {
        ConfigurationImage working = ecu.working();
        if (fuel == null || working == null) {
            return writer.session.holdsStart(working);
        }
        double[][][] now = trimsCounted() ? trimsHere() : null;
        return (now != null || !trimsCounted())
            && Arrays.deepEquals(writer.session.veBytes(working), fuel.ve(working, now, null).bytes);
    }

    /** [tag:ve_restore_after_move] What Restore goes by with the trims last read; null for the VE of Start. */
    @Nullable
    private VeStartFuel fuelOfStart() {
        VeStartFuel fuel = writer.session.fuelAtStart;
        double[][][] now = trimsCounted() ? trimsHere() : null;
        return fuel != null || now == null || liveTrimFreeVe != null ? fuel : returnedFuel(now);
    }

    static final String RESTORE_TIP = "Writes the VE from the start of live tuning back to the ECU.";
    /** [tag:ve_restore_after_move] The same where the ECU holds trims again that were moved before Start. */
    static final String RESTORE_FUEL_TIP = "Brings back the fuel from the start of live tuning.";
    /** [tag:ve_restore_after_move] The same once a move of the learned trims came after Start. */
    static final String RESTORE_MOVED_TIP = RESTORE_FUEL_TIP + " The learned trims moved into the VE since are counted "
        + "in.";

    /**
     * [tag:ve_trim_debt_ecu] The ECU of the last session is connected, or none: another one, or one that did not tell
     * yet, does not get that session's starting VE.
     */
    private boolean sessionEcuHere() {
        return ecu.connection() == null || ecuKnown() && debtEcu.equals(sessionEcu);
    }

    private void updateButtons() {
        if (keptTarget != keepsTarget()) {
            keptTarget = keepsTarget();
            revalidate();
        }
        start.setText(liveActive() ? STOP : START);
        start.getAccessibleContext().setAccessibleName(liveActive() ? "Stop live tuning" : "Start live tuning");
        preview.setText(collect.isSelected() && !liveActive() ? PAUSE_PREVIEW : PREVIEW);
        VeStartFuel fuel = writer == null ? null : fuelOfStart();
        restore.setEnabled(writer != null && writer.state() != VeLiveWriter.State.RESTORING
            && writer.state() != VeLiveWriter.State.RESTORED && !holdsFuelOfStart(fuel) && !tuneUnread()
            && sessionEcuHere());
        String tip = VeLiveWindow.html(fuel == null ? RESTORE_TIP
            : writer.session.fuelAtStart != null ? RESTORE_MOVED_TIP : RESTORE_FUEL_TIP);
        if (!tip.equals(restore.getToolTipText())) {
            restore.setToolTipText(tip);
        }
        showTabMarker();
    }

    /**
     * [tag:ve_trim_load] Whether trims read now are the ones the ECU keeps, for the move, the check of the record and
     * the save after a Burn: a read showed them landed, or the engine has run on this connection. Without live data it
     * cannot tell yet, which counts as still loading.
     */
    VeLtftTrims.Load trimLoad(@Nullable double[][][] read) {
        Object connection = ecu.connection();
        return connection == null || connection != loadFrameConnection ? VeLtftTrims.Load.PENDING
            : loadProof.load(loadFrame, read, connection);
    }

    /**
     * [tag:ve_trim_load] {@link #trimLoad(double[][][])} for a press that would write the VE on these trims: before the
     * engine has run an ECU without an SD card proves nothing either, unless the user accepted the risk.
     */
    private VeLtftTrims.Load trimLoadToWrite(@Nullable double[][][] read) {
        VeLtftTrims.Load load = trimLoad(read);
        return load == VeLtftTrims.Load.LOADED && beforeRun() && !loadProof.accepted(ecu.connection())
            ? VeLtftTrims.Load.UNPROVEN : load;
    }

    /** [tag:ve_trim_load] The ECU may not have loaded its stored trims yet, and nothing shows it before the engine runs. */
    static final String RUN_FIRST = "Nothing changed. Let the engine run for a few seconds with this tab open, stop it, "
        + "leave the ignition on, then try again.";
    /** Said while the ECU still loads its stored trims. */
    static final String STILL_LOADING = "The ECU is still loading its learned trims. Wait a few seconds, then try "
        + "again.";
    /** [tag:ve_trim_load] The same where Start waits for them ({@link #startAfterLoad}). */
    static final String START_WAITS = "The ECU is still loading its learned trims. Start goes on by itself once they "
        + "are loaded.";
    static final String START_NOT_WAITING = "Live tuning did not start: the ECU connection or the tune changed. Press "
        + "Start again.";
    /** [tag:ve_ecu_restart] Start in the moment in which the live data shows the restart. */
    static final String TUNE_READ_AGAIN = "The ECU restarted, so the console reads its tune again. Press Start once "
        + "that is done.";
    /** [tag:ve_trim_load] Start has a move to finish, and the engine has not run since the ECU started. */
    static final String MOVE_WAITS_FOR_RUN = "Nothing changed. Start first has to finish an earlier move of the learned "
        + "trims into the VE, and the ECU may not have loaded its stored trims yet. With this tab open, let the engine "
        + "idle for a few seconds, stop it, leave the ignition on, then press Start again.";

    /**
     * For Move trims and Apply: false after saying why, when the ECU may still load old trims later and the user does not
     * go on.
     */
    private boolean trimsLoaded(@Nullable double[][][] read) {
        VeLtftTrims.Load load = trimLoadToWrite(read);
        if (load == VeLtftTrims.Load.PENDING) {
            refuse(STILL_LOADING);
            return false;
        }
        if (load == VeLtftTrims.Load.UNPROVEN) {
            EcuRun run = new EcuRun();
            if (!confirm.confirm(this, VeLiveWindow.UNPROVEN)) {
                refuse(RUN_FIRST);
                return false;
            }
            if (!run.lasts()) {
                refuse(ECU_CHANGED);
                return false;
            }
            loadProof.accept(ecu.connection());
        }
        return true;
    }

    /**
     * [tag:ve_checklist_fold] Start first has to finish an earlier move of the learned trims ({@link #resumable}). It
     * refuses that with the engine running, and with any record of a move it waits while the ECU still loads its stored
     * trims ({@link #startAfterLoad}). Without trims read the record alone says whether the move is unfinished.
     */
    private boolean moveOwed() {
        VeTrimDebt debt = trimsCounted() ? fittingDebt() : null;
        return debt != null && (loadPending() || (trims == null ? debt.moving : trimStateProblem() != null));
    }

    /**
     * Why live tuning cannot start now, or null. What the trims Start reads may still say against it is
     * {@link #moveOwed}'s.
     */
    @Nullable
    private String liveProblem() {
        if (applyReading || sequence != null && sequence.busy() || livePending != null
                || debtCheck != null && debtCheck.busy()) {
            return "The learned trims are being moved or read. Wait until that is done, then start.";
        }
        if (engine == null || previews.isEmpty()) {
            return status.getText();
        }
        String problem = editProblem();
        if (problem != null) {
            return problem.replace(", then apply", ", then start").replace("apply.", "start.");
        }
        if (context.getLinkManager().isRemoteSupportOperator()) {
            return "Live tuning writes to a running engine, so it is not offered in a remote session. Ask the ECU "
                + "owner to run it.";
        }
        if (context.tuneWriteSettings.isManual()) {
            return "Live tuning needs automatic writes. Switch Tuning to automatic write mode, then start.";
        }
        if (latest.isEmpty() || !ecuKnown()) {
            return "No live data from the ECU. Wait for live data, then start.";
        }
        if (previews.stream().noneMatch(p -> p.tune.stopMessage() == null)) {
            return NOTHING_TO_LEARN;
        }
        if (trimsCounted() && VeLtftTrims.of(ini) == null) {
            return "The ECU adds learned trims to the fuel, but this firmware cannot show them, so live tuning cannot "
                + "count them. Turn off Apply Correction under Long term fuel trim in Tuning to start.";
        }
        return null;
    }

    /** [tag:ve_not_learned_note] Details has every table's reason, also where the note has no room under the table. */
    static final String NOTHING_TO_LEARN = "No VE table can be learned with this tune. Press Details to see why and "
        + "what to do.";

    private void startLive() {
        reportEndedStart = false;
        if (restartSeen() && !oldTune()) {
            refuseLive(TUNE_READ_AGAIN);
            return;
        }
        String problem = liveProblem();
        if (problem != null) {
            refuseLive(problem);
            return;
        }
        ConfigurationImage reviewed = baseline;
        if (!trimsCounted()) {
            chooseLive(reviewed, null, Double.NaN);
            return;
        }
        setLiveNote("Reading the ECU's learned trims...");
        int id = ++applyRead;
        startRead = id;
        applyReading = true;
        updateApply();
        double askedAt = now();
        Object connection = ecu.connection();
        boolean loading = loadPending();
        ecu.readTrims(answer -> {
            if (id != applyRead) {
                return;
            }
            applyReading = false;
            updateApply();
            if (baseline != reviewed) {
                refuseLive("The tune changed while the trims were read. Nothing changed; start again.");
                return;
            }
            // [tag:ve_trim_load] A read that met the load says nothing about the stored trims: the session starts
            // without one and reads them once the load is over. Only with a record of a move they are needed first:
            // they tell whether it is owed.
            boolean loads = loading || loadPending();
            double[][][] read = loads ? null : answer;
            showTrims(read);
            if (loads && fittingDebt() != null) {
                waitForLoad(connection, reviewed);
                return;
            }
            runReadDue |= loads;
            // Only a move the record says is owed needs this read; without one the session starts and takes no fuel
            // out until a read comes ([tag:ve_trim_floor]).
            if (read == null && fittingDebt() != null) {
                refuseLive("The ECU's learned trims could not be read, so the trim move that is still owed cannot be "
                    + "finished now. Nothing changed. Check the connection, then start again.");
                return;
            }
            if (startTrimsLoaded(read, connection, reviewed)) {
                chooseLive(reviewed, read, askedAt);
            }
        });
    }

    /**
     * [tag:ve_trim_load] Whether Start may go on with these trims; it never asks. Only a record of a move of the trims
     * needs them loaded: every other Start goes on, and the session takes no fuel out until the engine has run.
     * @param connection the one Start was pressed on
     * @param tune the tune it was pressed with
     */
    private boolean startTrimsLoaded(@Nullable double[][][] read, Object connection, ConfigurationImage tune) {
        VeLtftTrims.Load load = trimLoadToWrite(read);
        if (fittingDebt() == null || load == VeLtftTrims.Load.LOADED) {
            return true;
        }
        if (load == VeLtftTrims.Load.UNPROVEN && resumable(read) == null) {
            return true;
        }
        // In the line only: no window about the load of the trims.
        if (load == VeLtftTrims.Load.PENDING) {
            waitForLoad(connection, tune);
        } else {
            setLiveNote(MOVE_WAITS_FOR_RUN);
        }
        return false;
    }

    /** [tag:ve_trim_load] Start goes on by itself once the ECU's stored trims are there ({@link #startAfterLoad}). */
    private void waitForLoad(Object connection, ConfigurationImage tune) {
        startWaits = connection;
        startWaitsTune = tune;
        setLiveNote(START_WAITS);
    }

    /**
     * Presses Start again once the load it waits for is over and the check of the record, which comes first; another
     * connection, tune or action ends the wait. The trims Start then reads say whether the move is owed: only that
     * needs the engine stopped.
     */
    private void startAfterLoad() {
        if (startWaits == null) {
            return;
        }
        if (startWaits != ecu.connection() || startWaitsTune != baseline) {
            startWaits = null;
            setLiveNote(START_NOT_WAITING);
        } else if (trimLoad(null) != VeLtftTrims.Load.PENDING && !(debtCheck != null && debtCheck.busy())
                && !debtCheckDue(now())) {
            startWaits = null;
            startWaited = true;
            startLive();
        }
    }

    /** What the text of What Start does says about the trims read ([tag:ve_trim_floor]). */
    private VeLiveWindow.Trims startTrims(@Nullable double[][][] read) {
        if (!trimsCounted()) {
            return VeLiveWindow.Trims.NONE;
        }
        if (read == null || trimLoad(read) == VeLtftTrims.Load.PENDING
                || !anyTrim(read) && trimsFitVe() && beforeRun()) {
            // [tag:ve_trim_load] Zeros read before the engine has run may miss the stored trims: they count as not read.
            return VeLiveWindow.Trims.UNREAD;
        }
        return anyTrim(read) ? VeLiveWindow.Trims.LEARNED : VeLiveWindow.Trims.NONE;
    }

    private static boolean anyTrim(@Nullable double[][][] trims) {
        return trims != null && Arrays.stream(trims).flatMap(Arrays::stream).flatMapToDouble(Arrays::stream)
            .anyMatch(t -> Math.abs(t) > VeApplyPlan.NO_TRIM);
    }

    /**
     * The ECU learns trims during the session: correction, long-term learning and closed loop all on, and the session
     * does not keep the ECU's suspend armed ([tag:ve_keep_armed_learns_no_trims]).
     */
    private boolean trimsLearn() {
        return VeKeepArmed.learnsTrims(tuneLearnsTrims(), keepsArmed());
    }

    /** The tune lets the ECU learn trims: correction, long-term learning and closed loop all on. */
    private boolean tuneLearnsTrims() {
        if (!trimsCounted()) {
            return false;
        }
        Double learning = VeAutotune.setting(ini, baseline, "ltft_enabled");
        Double closedLoop = VeAutotune.setting(ini, baseline, "fuelClosedLoopCorrectionEnabled");
        return (learning == null || learning >= 0.5) && (closedLoop == null || closedLoop >= 0.5);
    }

    /**
     * Every table that can be learned, then the session. The ECU's learned trims stay where they are and the session
     * counts them ([tag:ve_trim_floor]); Start only finishes a move the record says is owed, with the engine stopped.
     * @param askedAt when the trims were asked for, on {@link #liveClock}; NaN when none were read
     */
    private void chooseLive(ConfigurationImage reviewed, @Nullable double[][][] bankTrims, double askedAt) {
        VeTrimDebt resumed = bankTrims == null ? null : resumable(bankTrims);
        boolean movesTrims = resumed != null;
        String engineProblem = movesTrims ? liveTrimProblem(reviewed) : null;
        if (engineProblem != null) {
            refuseLive(engineProblem);
            return;
        }
        List<String> titles = new ArrayList<>();
        boolean[] initial = new boolean[previews.size()];
        for (int i = 0; i < previews.size(); i++) {
            VeAutotune tune = previews.get(i).tune;
            titles.add(tune.stopMessage() == null ? tune.ve.title : tune.ve.title + " (not learned: " + tune.stopMessage() + ")");
            initial[i] = tune.stopMessage() == null;
        }
        boolean[] chosen = liveChooser.choose(this, titles, initial, startText(bankTrims, resumed != null));
        if (chosen == null) {
            setLiveNote("Live tuning cancelled. Nothing changed.");
            return;
        }
        // A test's chooser may have changed the tune: check everything again.
        String problem = baseline != reviewed ? "The tune changed while the window was open. Nothing changed; start "
            + "again." : liveProblem();
        if (problem == null && movesTrims) {
            problem = liveTrimProblem(reviewed);
        }
        if (problem != null) {
            refuseLive(problem);
            return;
        }
        boolean any = false;
        for (boolean table : chosen) {
            any |= table;
        }
        if (!any) {
            refuseLive("Choose at least one table to tune live. Nothing changed.");
            return;
        }
        if (resumed != null) {
            liveTrimFreeVe = resumed.trimFreeVe;
            liveMovedTrims = resumed.flashTrims;
            resume(resumed, true, chosen, bankTrims);
            return;
        }
        liveTrimFreeVe = null;
        liveMovedTrims = null;
        settleAtStart(bankTrims);
        beginLive(chosen, now(), bankTrims, askedAt);
    }

    /**
     * [tag:ve_restore_after_move] Start finds the moved trims on a VE they belong to: that settles the move. The
     * session may bring the VE near the moved one, and the record would take it for one that holds those trims and have
     * them cleared. The record stays at least until the check of a new connection ({@link #debtChecked}): the ECU's
     * flash may hold a VE with the trims in, and so does the one that Undo brings back.
     */
    private void settleAtStart(@Nullable double[][][] read) {
        VeTrimDebt record = fittingDebt();
        byte[][] ve = veBytes(ecu.ram());
        if (record == null || ve == null || read == null || !VeTrimDebt.belong(record.check(ve, read))) {
            return;
        }
        record.startsOn(ve, read);
        storeDebt(record);
    }

    /** Nothing is owed any more. */
    private void forgetDebt() {
        if (debts.clear(debtEcu)) {
            saveSettings.run();
        }
        storedDebt = null;
    }

    /**
     * The full text on what a Start does now.
     * @param bankTrims the ECU's learned trims, null when none were read
     * @param finishes Start first finishes an earlier move of them
     */
    private String startText(@Nullable double[][][] bankTrims, boolean finishes) {
        VeAutotune first = previews.get(0).tune;
        // [tag:ve_warning_rows_text] The lean sentence names the load of the first table's warning rows.
        // [tag:ve_lug_filter] And the lugging filter's zone, where the first table's load is MAP.
        String text = VeLiveWindow.withLugFilter(VeLiveWindow.withWarningLoad(VeLiveWindow.text(limits,
            first.highLoadFrom(limits), startTrims(bankTrims), writer != null, finishes, trimsLearn(),
            closedLoopDuringWrites(), clearsTrims(), keepsArmed() ? suspended() : null,
            VeKeepArmed.learnsAfterStop(tuneLearnsTrims(), keepsArmed()), trimLoad(), shownEnrichment.startSentence()),
            first.warningLoad(limits)), first.lugSentence(limits));
        return loopHeldOff() ? VeLiveWindow.withLoopOff(text) : text;
    }

    /**
     * [tag:ve_start_at_once] The text of the window "What Start does"; empty without VE tables. It asks for the move Start
     * would finish as Start does, not {@link #unfinishedMove}: after an Undo the record can say "not moving" while Start
     * still finishes the move.
     */
    String whatStartDoesText() {
        double[][][] read = trimsHere();
        return previews.isEmpty() ? "" : startText(read, read != null && resumable(read) != null);
    }

    /** Live writing begins once the learned trims are in the VE and cleared. */
    private void maybeBeginLive(double now) {
        if (livePending == null || sequence == null || sequence.busy()) {
            return;
        }
        if (!matches(context.getCurrentConfigurationImage())) {
            // The rest of the VE may have landed since the last refresh: the session starts from the tables as they are.
            refreshState();
        }
        boolean[] chosen = livePending;
        livePending = null;
        if (sequence.phase() == VeApplySequence.Phase.APPLIED && engine != null) {
            // The trims shown may be from before the move: the session's first live read counts.
            beginLive(chosen, now, null, Double.NaN);
            showApplyState();
        } else {
            setLiveNote("Live tuning did not start: " + sequence.message());
            updateApply();
            showTabMarker();
        }
    }

    /**
     * @param startTrims the trims read at Start, the session's first read; null when none were read
     * @param askedAt when they were asked for, on {@link #liveClock}
     */
    private void beginLive(boolean[] chosen, double now, @Nullable double[][][] startTrims, double askedAt) {
        // [tag:ve_trim_clear_save_owed] The Burn of a Stop that only waits for the trims' save still goes.
        burnDue &= !Double.isNaN(burnWaitsSince) && owedVeHere();
        List<VeAutotune> tunes = tunes();
        writer = new VeLiveWriter(new VeLiveSession(tunes, chosen, baseline, limits, trimsCounted()), ecu);
        editedAfterStop = false;
        writer.keepArmed(VeKeepArmed.of(tunes, keepArmedFacts()));
        writer.session.learnsAfterStop = VeKeepArmed.learnsAfterStop(tuneLearnsTrims(), keepsArmed());
        if (!trimsFitVe()) {
            // [tag:ve_trim_other_load] Known from the tune: no trim read is needed for the session to count the trims.
            for (int t = 0; t < tunes.size(); t++) {
                writer.session.trimsOnOtherLoad(t, trimsLearn());
            }
        }
        liveVe = veBytes(baseline);
        VeTrimDebt record = fittingDebt();
        startHolds = record == null || liveVe == null ? Collections.emptyList() : record.heldBy(liveVe);
        startHoldsOn = ecu.connection();
        restoreRecord = null;
        liveDetectorOn = detectorOn();
        reviewSeen = false;
        editSentAt = Double.NaN;
        // The data line said what happened to the data before; the session starts from what is collected now.
        showDataLine(null, true);
        endedByRestart = false;
        sessionVeOn = null;
        stopOnOtherTune = false;
        guard = new VeLiveGuard(tunes, limits);
        resetReadouts();
        startTrimClear(tunes);
        beforeLiveWrite = null;
        liveTrimCheck = false;
        trimsReturned = false;
        liveStartTrims = trimsCounted() ? trims : null;
        startCleared = liveTrimFreeVe != null;
        startedBeforeRun = beforeRun();
        startTrimsDue = trimsCounted() && trims == null && !startCleared;
        loadedReadDue = false;
        nextTrimRead = now + LIVE_TRIM_SECONDS;
        writer.start(now);
        keepStartCopy();
        writer.session.at(now);
        if (startTrims != null && !Double.isNaN(askedAt)) {
            feedTrims(startTrims, askedAt);
        }
        // [tag:ve_start_at_once] Here, not where collecting begins: a preview collects too and leaves the card.
        sessionStarted = true;
        if (introCard.isFolded()) {
            // [tag:ve_checklist_fold] A line that says to press Start has done its job, also where How it works opened it.
            introWanted = null;
        }
        if (introWanted == null) {
            showIntro();
        }
        previewed = false;
        collect.setSelected(true);
        setLiveNote(null);
        updateButtons();
        updateApply();
        showSession(false);
        // [tag:ve_result_card] A session starts: the last session's card has done its job.
        closeResult();
    }

    /** [tag:restore_points] From now on every Start that leads to a running session keeps the tune in this store. */
    public void keepCopiesIn(RestorePointStore store) {
        startCopy = new VeStartCopy(store);
    }

    /**
     * [tag:restore_points] A session runs from now on: keeps the tune it starts from, {@link #baseline}, before its
     * first live write can go out. Nothing here waits for the file, and nothing thrown reaches the session.
     */
    private void keepStartCopy() {
        if (startCopy == null || !writer.active()) {
            return;
        }
        int start = ++startCopies;
        try {
            copyState.setText("");
            startCopy.keep(baseline, context.getWorkingSecondaryTunePages(), ini, saved -> {
                // A late answer for an earlier Start says nothing about the last one.
                if (!saved && start == startCopies) {
                    copyState.setText(VeStartCopy.FAILED);
                }
            });
        } catch (RuntimeException | Error e) {
            errorLog.accept("The copy of the tune at Start failed", e);
            copyState.setText(VeStartCopy.FAILED);
        }
    }

    /** Stop pressed: writing ends at once, and the tune is burned, whatever the not-burned line says ([tag:ve_burn]). */
    private void stopLive() {
        liveNote = null;
        endLive("Stopped.");
        // [tag:ve_trim_clear_save_owed] Its Burn waits its own time: the session may have cleared more trims.
        burnWaitsSince = Double.NaN;
        oweBurn();
        burnWhenTaken();
        // [tag:ve_result_card] Last: the Burn is asked for by now, and goes out after the last write.
        openResult();
        showSession(false);
    }

    /**
     * Whether the VE can be burned as it is now: not while a move of the trims into it is half done. Only a record of
     * this firmware and these VE tables counts, also while the tune counts no trims ([tag:ve_trim_move]).
     */
    private boolean burnRefused() {
        VeTrimDebt debt = lastDebt();
        return debt != null && debt.moving;
    }

    /**
     * [tag:ve_burn] The connected ECU's tune is not read yet, or this tab has not seen it, or Tuning has not taken it
     * in: the working tune may be the one of the ECU before, which no write and no Burn of this tab may send
     * ([tag:ve_autotune_new_link]).
     */
    private boolean tuneUnread() {
        BinaryProtocol bp = context.getBinaryProtocol();
        return ecu.connection() != null && (ecu.ram() == null || bp != null && bp != tuneLink
            || !ecu.tuneTakenIn());
    }

    /**
     * [tag:ve_burn] Stop, or Restore with no session live, still owes its Burn: it waits for the last write, and until
     * the connected ECU's tune is read.
     */
    private boolean burnDue;
    /** The connection the Burn is owed on, and the VE it is owed for; null where the ECU's tune was not there. */
    @Nullable
    private Object owedOn;
    @Nullable
    private byte[][] owedVe;
    /** The VE the ECU's RAM held then: without the last write where that was still on its way. */
    @Nullable
    private byte[][] owedRam;

    private void oweBurn() {
        burnDue = true;
        owedOn = tuneUnread() ? null : ecu.connection();
        owedVe = veBytes(ecu.working());
        owedRam = veBytes(ecu.ram());
    }

    /**
     * The working tune holds the VE the Burn is owed for, or it cannot tell. Over a new link Tuning takes in what the
     * ECU holds: the same ECU may lack the last write, or a part of it; one that restarted runs its burned VE again, and
     * there is nothing to burn.
     */
    private boolean owedVeHere() {
        byte[][] now = veBytes(ecu.working());
        if (owedOn == null || Arrays.deepEquals(owedVe, now)) {
            return true;
        }
        return owedOn != ecu.connection() && (now == null || ecu.connection() != null && eitherOf(now, owedVe, owedRam));
    }

    /** Each byte of the VE is the one of a or of b. */
    private static boolean eitherOf(byte[][] now, @Nullable byte[][] a, @Nullable byte[][] b) {
        if (a == null || b == null || a.length != now.length || b.length != now.length) {
            return false;
        }
        for (int t = 0; t < now.length; t++) {
            if (a[t].length != now[t].length || b[t].length != now[t].length) {
                return false;
            }
            for (int i = 0; i < now[t].length; i++) {
                if (now[t][i] != a[t][i] && now[t][i] != b[t][i]) {
                    return false;
                }
            }
        }
        return true;
    }

    /** The Burn that Stop or Restore owes waits for a write on its way: not for one that Manual write mode holds back. */
    private boolean writeBeforeBurn() {
        return writer != null && writer.inFlight() && (restoring() || !ecu.manualWrite());
    }

    /** The connection a Burn of this tab is out on; null while none is. */
    @Nullable
    private Object burnLink;
    /** The console's message log; tests set their own. */
    Consumer<String> messageLog = text -> com.rusefi.core.MessagesCentral.getInstance().postMessage(VeAutotunePane.class,
        text);

    /** The console's log file, for what the screen does not say. */
    java.util.function.BiConsumer<String, Throwable> errorLog =
        com.devexperts.logging.Logging.getLogging(VeAutotunePane.class)::error;

    private boolean burning() {
        return burnLink != null && burnLink == ecu.connection();
    }

    /**
     * [tag:ve_burn] No burn runs any more, but how the one this tab waits for ended never came: it counts as not burned,
     * and the button and Stop burn again.
     */
    private void freeLostBurn() {
        if (burnLink != null && !ecu.burnRunning()) {
            burnLink = null;
            messageLog.accept(BURN_UNKNOWN);
        }
    }

    /**
     * The connection on which a Burn this tab was asked for waits until the one that runs is through, or for the ECU's
     * trim save ({@link #trimSaveFirst}); else null.
     */
    @Nullable
    private Object burnWaits;

    /** [tag:ve_burn] The Burn that waited for another one, which may have sent nothing, or for the ECU's trim save. */
    private void burnAfterOther() {
        if (burnWaits == null || ecu.burnRunning()) {
            return;
        }
        boolean sameLink = burnWaits == ecu.connection();
        burnWaits = null;
        if (sameLink) {
            burnTune();
        } else {
            messageLog.accept("VE Autotune: not burned. The ECU connection changed while another burn was running.");
        }
    }

    /**
     * [tag:ve_burn] Burns through the console's Burn. The operator's Stop, a Restore with no session live and the tab's
     * button do this, and nothing else; none of them asks whether the tab counts anything as not burned. That it landed
     * comes as {@link #onBurned}; a failure only goes to the message log, and the not-burned line stays as it is.
     */
    private void burnTune() {
        if (burnRefused() || oldTune()) {
            return;
        }
        if (ecu.burnRunning() || trimSaveFirst(false)) {
            burnWaits = ecu.connection();
            return;
        }
        burnNow();
    }

    /**
     * {@link #burnTune} once nothing goes before it. It burns the working tune, so it is every Burn asked for so far:
     * only one that a stopped session's or Restore's last write still keeps waiting goes out after it.
     */
    private void burnNow() {
        burnWaits = null;
        burnDue &= writeBeforeBurn() && !writer.active();
        burnLink = ecu.connection();
        ecu.burn(why -> {
            burnLink = null;
            messageLog.accept("VE Autotune: not burned. " + why);
            showBurn();
        });
        showBurn();
    }

    /**
     * [tag:ve_burn] The Burn that Stop or Restore owes, once the connected ECU's tune is read, no write is on its way,
     * no Burn of this tab runs and the save that trim clears owe went first ({@link #trimSaveFirst}). Stop burns as well
     * where the ECU never took the last write, and does not wait for one that Manual write mode holds back: a Burn sends
     * the working tune itself. An edit, Undo or a loaded tune that changes the VE meanwhile drops the Burn: it was asked
     * for the VE before. Live tuning's own writes in a session started meanwhile do not ({@link #tuneChanged} tells).
     */
    private void burnWhenTaken() {
        if (burnDue && !liveActive() && !owedVeHere()) {
            burnDue = false;
        }
        if (burnDue && owedOn != null && ecu.connection() == null) {
            // The link went meanwhile: the Burn waits for the next one, and there its full time for the trims' save.
            burnWaitsSince = Double.NaN;
            return;
        }
        // [tag:ve_trim_debt_ecu] On another connection it waits until the ECU told that it is the one it is owed to.
        if (!burnDue || writer == null || tuneUnread() || oldTune() || burning() || writeBeforeBurn()
                || trimSaveFirst(owedOn != ecu.connection() && !ecuKnown())) {
            return;
        }
        burnDue = false;
        if (burnRefused() || ecu.burnRunning()) {
            burnTune();
        } else {
            burnNow();
        }
        restIfHiddenAndIdle();
    }

    /**
     * [tag:ve_trim_clear_save_owed] A Burn of this tab waits at most this long for the answer to the save that trim
     * clears owe. Both go over the link one after the other, so a save asked for before the Burn is sent before it,
     * also where its answer comes later.
     */
    static final double BURN_WAITS_SECONDS = 3;
    /** Since when a Burn waits for that save, or for the ECU's name; NaN while none does. */
    private double burnWaitsSince = Double.NaN;

    /**
     * [tag:ve_trim_clear_save_owed] The save goes before the burn: old trims in the ECU's flash are safe on the VE its
     * flash holds, not on one that live tuning lowered while they were 0 in its RAM. Trims moved into the VE are the
     * other way round: there the VE is burned first ({@link #movedUnburned}).
     * @param nameFirst the ECU has to tell its name before; both have the same time
     */
    private boolean trimSaveFirst(boolean nameFirst) {
        if (Double.isNaN(burnWaitsSince)) {
            if (!nameFirst && !trimSaveOwed()) {
                return false;
            }
            burnWaitsSince = now();
            clearSave.hurry();
            clearSave.tick();
        }
        if ((nameFirst || trimSaveOwed()) && now() - burnWaitsSince <= BURN_WAITS_SECONDS) {
            return true;
        }
        burnWaitsSince = Double.NaN;
        return false;
    }

    private boolean trimSaveOwed() {
        return clearSave.owes() && clearedHere() && ecu.connection() != null && !movedUnburned();
    }

    /** Cells whose VE is not burned, as {@link #burnState} counts them; 0 where nothing may be burned now. */
    private int unburnedCells;

    /** [tag:ve_burn] The not-burned line with the whole explanation behind it, its colour and the button. */
    private void showBurn() {
        boolean halfDone = burnRefused();
        boolean refused = halfDone || oldTune();
        double[] change = unburned() && !refused ? unburnedChange() : null;
        unburnedCells = change == null ? 0 : (int) change[0];
        String text = unburnedCells > 0 ? unburnedLine(unburnedCells, liveActive())
            : burnedVe != null && burnSeen && !refused && !restoring() ? BURNED : "";
        if (!text.equals(burnState.getText())) {
            burnState.setText(text);
        }
        String tip = unburnedCells > 0 ? VeLiveWindow.html(unburnedAdvice()) : null;
        if (!Objects.equals(tip, burnTip)) {
            burnTip = tip;
            burnArea.setFixedToolTip(tip);
        }
        burnArea.setOwnForeground(unburnedCells > 0 && engineStopped()
            ? VeStatusStrip.foreground(VeStatus.Level.ACTION) : null);
        burn.setEnabled(mayBurn());
        String why = VeLiveWindow.html(halfDone ? halfDoneMove() : refused ? OLD_TUNE : BURN_TIP);
        if (!why.equals(burn.getToolTipText())) {
            burn.setToolTipText(why);
        }
    }

    /** Why the button is off while a move of the trims is half done, in the session line's words. */
    private String halfDoneMove() {
        String text = moveRuns() ? MOVING : FINISH_FIRST;
        return Character.toUpperCase(text.charAt(0)) + text.substring(1) + ".";
    }

    private boolean moveRuns() {
        return sequence != null && sequence.busy() && sequence.movesTrims();
    }

    /** Restore's write is on its way: the ECU may still run a live write that Restore dropped, which no Burn holds. */
    private boolean restoring() {
        return writer != null && writer.state() == VeLiveWriter.State.RESTORING;
    }

    /**
     * [tag:ve_burn] What the button needs: the ECU connected, its tune read and taken in and not from before a restart
     * ([tag:ve_ecu_restart]), no Burn running, and no half-done move of the trims. Never what the line says: that only
     * compares VE tables, and may be wrong about the ECU's flash.
     */
    private boolean mayBurn() {
        return ecu.connection() != null && !tuneUnread() && veBytes(ecu.working()) != null && !burning()
            && !ecu.burnRunning() && !burnRefused() && !oldTune();
    }

    @Nullable
    private String burnTip;

    /** In the message log when no burn runs any more, but nobody told this tab how the one it asked for ended. */
    static final String BURN_UNKNOWN = "VE Autotune: it is not known whether the ECU took the burn. The changes still "
        + "count as not burned.";

    /** What to do about the VE not burned, what switching the ignition off does, and older changes, in full. */
    private String unburnedAdvice() {
        String advice = burnAdvice();
        // What Restore writes holds the moved trims as well, moved by Start or since ([tag:ve_restore_after_move]):
        // it is no way around the Burn then either.
        boolean restorable = writer != null && !writer.active() && writer.state() == VeLiveWriter.State.STOPPED
            && liveTrimFreeVe == null && !advice.endsWith(BURN_BEFORE_OFF) && sessionEcuHere();
        String keyCycle = keyCycle();
        return advice + (restorable ? ", or Restore starting VE." : ".") + (keyCycle == null ? "" : " " + keyCycle);
    }

    /** After a Burn, until a later write: this and nothing more. */
    static final String BURNED = "Burned";
    static final float BURN_LINE_SCALE = 1.15f;
    static final String BURN_TIP = "Burns the tune to the ECU, as the same button in Tuning does: every unburned change, "
        + "not only the VE. Live tuning goes on meanwhile.";

    /** @param live live tuning runs, so Stop burns as well */
    static String unburnedLine(int cells, boolean live) {
        return cells + (cells == 1 ? " cell" : " cells") + " not burned yet. " + (live ? "Stop or "
            + TuningToolbarWidget.BURN + (cells == 1 ? " keeps it." : " keeps them.") : "Press "
            + TuningToolbarWidget.BURN + (cells == 1 ? " to keep it." : " to keep them."));
    }

    /** The cell box's band while the engine is stopped. */
    static String burnNow(int cells) {
        return "Burn now: " + cells + (cells == 1 ? " cell" : " cells") + " not burned";
    }

    private void endLive(String why) {
        endLive(why, true);
    }

    /** @param restorable Restore starting VE stays available afterwards */
    private void endLive(String why, boolean restorable) {
        if (!liveActive()) {
            return;
        }
        if (writer.keepArmed() != null) {
            writer.keepArmed().ended(now());
        }
        // [tag:ve_changed_count] The session's result, said again from what the tables hold while a write that was
        // on its way at Stop still lands (liveText).
        stopWhy = why;
        stopNamesSession = true;
        stopRestorable = restorable;
        stopOnOtherTune = false;
        stopText = stoppedText();
        writer.stop(stopText);
        // [tag:ve_lean_rescue] A trim write still waiting on the link is not sent any more.
        if (trimClear != null) {
            trimClear.stop();
        }
        storeWritten();
        flushMarks();
        showLive();
        updateButtons();
        updateApply();
        showSession(false);
    }

    /** Why a session ended: the tune, read or edited, holds a VE that is not the session's. */
    static final String CHANGED_OUTSIDE = "Live tuning stopped: the tune changed outside live tuning.";
    /** [tag:ve_changed_count] After the count of the cells a session changed: the VE has none, or not all, of them. */
    static final String CHANGES_GONE = " The VE no longer holds these changes.";
    static final String CHANGES_PARTLY_GONE = " The VE no longer holds all of these changes.";

    /** Why the newest session ended, and whether Restore stays, for {@link #stoppedText}. */
    private String stopWhy = "";
    private boolean stopRestorable;
    /** Since the session ended, a new link brought an ECU with another tune. */
    private boolean stopOnOtherTune;
    /** {@link #stoppedText} says {@link #THIS_SESSION} before the result: not where the session ended by itself. */
    private boolean stopNamesSession = true;
    /** The writer's message the pane gave at the end; another message (a later abort) is the writer's own. */
    @Nullable
    private String stopText;

    /** [tag:ve_changed_count] "Stopped. This session: Rear: 21 cells changed, largest -24.3 %; ..." now. */
    private String stoppedText() {
        return stopWhy + " " + (stopNamesSession ? THIS_SESSION : "") + summary(stopRestorable);
    }

    /** Saves the VE live tuning wrote last with the record, once writing ends; also when another ECU ended it. */
    private void storeWritten() {
        if (storedDebt != null && storedDebt.stamped()) {
            storeDebt(storedDebt);
        }
    }

    /**
     * What the session changed. Whether that still needs a Burn is said when shown ({@link #liveText}), except where
     * the session ends with the INI: then only Undo brings the VE back.
     */
    private String summary(boolean restorable) {
        String tables = String.join("; ", writer.session.summary()) + ".";
        ConfigurationImage working = ecu.working();
        int changed = writer.session.changedCells();
        boolean holdsStart = writer.session.holdsStart(working);
        if (changed > 0 && working != null && (holdsStart || stopOnOtherTune
                || stopWhy.equals(CHANGED_OUTSIDE))) {
            // [tag:ve_changed_count] Never "Nothing was changed." beside a count of changed cells: what happened since.
            int held = writer.session.heldChanges(working);
            if (held < changed) {
                tables += held == 0 ? CHANGES_GONE : CHANGES_PARTLY_GONE;
            }
        }
        if (holdsStart) {
            // Start's move of the learned trims did change the VE.
            return tables + (liveTrimFreeVe != null || changed > 0 ? "" : clearedTrims() ? ONLY_TRIMS_CLEARED
                : trimClear != null && trimClear.unread() ? TRIMS_MAYBE_CLEARED : " Nothing was changed.");
        }
        if (restorable) {
            return tables;
        }
        // The tables are read anew with another INI: the tab's own Burn does not know this VE any more.
        return tables + " " + (burnRefused() ? burnAdvice() : NOT_BURNED + " press " + TuningToolbarWidget.BURN
            + " in Tuning to keep it") + (liveTrimFreeVe != null ? "." : ", or Undo in Tuning.");
    }

    /** [tag:ve_lean_rescue] After a session whose only change was a trim clear, instead of "Nothing was changed.". */
    static final String ONLY_TRIMS_CLEARED = " Old ECU trims were cleared.";

    /** The same where a clear's zeros went out and the trims were not read since ({@link VeTrimClear.Record#unread}). */
    static final String TRIMS_MAYBE_CLEARED = " Old ECU trims may have been cleared: they were not read back.";

    /** [tag:ve_lean_rescue] A clear of the session set trims of the ECU to 0, as its read-back or a later read shows. */
    private boolean clearedTrims() {
        if (trimClear == null) {
            return false;
        }
        for (VeTrimClear.Record clear : trimClear.records()) {
            double[][] bank = clear.checked ? null : bankRead(clear);
            if (clear.cleared > 0 || bank != null && VeTrimClear.stillClear(clear, bank) > 0) {
                return true;
            }
        }
        return false;
    }

    /** The clear's bank in the newest read, null where it was not read since the clear's zeros went out. */
    @Nullable
    private double[][] bankRead(VeTrimClear.Record clear) {
        double[][][] read = newestTrims();
        return read == null || clear.unread() || clear.bank < 1 || clear.bank > read.length ? null
            : read[clear.bank - 1];
    }

    /** What the not-burned line asks for, from the record ([tag:ve_trim_move]). */
    String burnAdvice() {
        if (burnRefused()) {
            return NOT_BURNED + " " + (moveRuns() ? MOVING : FINISH_FIRST);
        }
        byte[][] working = veBytes(ecu.working());
        VeTrimDebt debt = lastDebt();
        return NOT_BURNED + " " + (debt != null && !debt.moving && !debt.saved && working != null
            && debt.holdsTrims(working) ? BURN_BEFORE_OFF : BURN_TO_KEEP);
    }

    /**
     * Restore starting VE brings back the fuel of Start. When Start moved learned trims into the VE and the ECU holds
     * those trims again (it restarted and loaded them), that is the VE from before they were moved; otherwise the
     * starting VE, which holds them. Never both: when the trims cannot tell which, nothing is written.
     * <p>
     * [tag:ve_restore_after_move] After a move that came after Start, and where the ECU holds trims again that are in
     * the starting VE, it is the VE that gives that fuel with the trims the ECU has now ({@link VeStartFuel}).
     */
    private void restoreStart() {
        // [tag:ve_trim_debt_ecu] The button is off for another ECU, unless its link came after the last look.
        if (writer == null || tuneUnread()) {
            return;
        }
        if (oldTune()) {
            refuseLive(OLD_TUNE);
            return;
        }
        if (applyReading || sequence != null && sequence.busy() || debtCheck != null && debtCheck.busy()) {
            refuseLive("The ECU's learned trims are being read or cleared now. Wait until that is done, then press Restore "
                + "starting VE again.");
            return;
        }
        boolean moved = liveTrimFreeVe != null && liveMovedTrims != null;
        VeStartFuel fuel = writer.session.fuelAtStart;
        if (!trimsCounted() || VeLtftTrims.of(ini) == null
                || fuel == null && !moved && !trimsReturned && !heldMayBeBack()) {
            if (fuel != null) {
                // The ECU adds no trims now: the VE alone gives the fuel.
                restoreFuel(fuel, null, null);
            } else {
                restoreWith(null, null, null);
            }
            return;
        }
        setLiveNote("Reading the ECU's learned trims to choose the starting VE...");
        int id = ++applyRead;
        restoreRead = id;
        applyReading = true;
        updateApply();
        VeLiveWriter asked = writer;
        EcuRun run = new EcuRun();
        boolean loading = loadPending();
        ecu.readTrims(read -> {
            if (id != applyRead) {
                return;
            }
            applyReading = false;
            if (writer != asked || tuneUnread() || !run.lasts()) {
                // What was read, or the session itself, is of before; an ECU that loads its stored trims voids every read.
                setLiveNote(loading ? STILL_LOADING : OTHER_ECU);
                updateButtons();
                updateApply();
                return;
            }
            if (read == null) {
                refuseLive("The ECU's learned trims could not be read, so it is unknown which starting VE gives the fuel of "
                    + "Start. Nothing was written. Check the connection, then press Restore starting VE again.");
                updateApply();
                return;
            }
            showTrims(read);
            String unknown = "Nothing was written: the ECU's learned trims are not the ones it had at Start, so neither "
                + "the starting VE nor the VE from before the trims were moved is known to give the fuel of Start; one "
                + "of them could count trims twice. The ECU may have restarted and loaded old trims. Check the trims "
                + "in Tuning, clear them if they are already in the VE, then press Restore starting VE again.";
            // The same classification as the move ([tag:ve_trim_move]).
            VeTrimMove.Trims state = moved ? VeTrimMove.trims(liveMovedTrims, read, true) : null;
            VeStartFuel returned = fuel == null ? returnedFuel(read) : null;
            // [tag:ve_trim_load] Stored trims that land after this read would count on top of the VE written for it.
            VeLtftTrims.Load load = fuel == null && startHolds.isEmpty() ? VeLtftTrims.Load.LOADED
                : trimLoadToWrite(read);
            boolean waits = fuel != null || returned != null || state == VeTrimMove.Trims.MOVED
                || !moved && !clearsHeldLater();
            if (load == VeLtftTrims.Load.PENDING || load == VeLtftTrims.Load.UNPROVEN && waits) {
                refuseLive(load == VeLtftTrims.Load.PENDING ? STILL_LOADING : RUN_FIRST);
            } else if (fuel != null) {
                restoreFuel(fuel, read, run);
            } else if (state == VeTrimMove.Trims.MOVED) {
                restoreWith(liveTrimFreeVe, read, run);
            } else if (returned != null) {
                restoreFuel(returned, read, run);
            } else if (state == VeTrimMove.Trims.CLEAR || moved && !trimsReturned && !otherOldTrims(read)
                    || !moved && (!trimsReturned || load == VeLtftTrims.Load.UNPROVEN || liveStartTrims == null
                    || sameTrims(withClearedTrims(liveStartTrims, read), read))) {
                // Without a restart the starting VE comes back as if no trims had been read. So it does where the
                // stored ones may still land: the read says nothing of them, and neither does the line.
                restoreWith(null, moved || trimsReturned && load == VeLtftTrims.Load.LOADED ? read : null, run);
            } else {
                refuseLive(unknown);
            }
            updateApply();
        });
    }

    /**
     * [tag:ve_restore_after_move] The ECU may hold trims again that are in the VE of Start: this is not the connection
     * of Start, so it may have restarted, also where Tuning sent it the session's VE again; or the trims last read show
     * them. A restart that the live data proved is {@link #trimsReturned}.
     */
    private boolean heldMayBeBack() {
        return !startHolds.isEmpty() && (ecu.connection() != startHoldsOn || fuelOfStart() != null);
    }

    /**
     * [tag:ve_restore_after_move] Where old trims land on the VE of Start after Restore wrote it, the check of the
     * move's record clears them: the record knows that VE as one with these trims in, and it is burned, before or by
     * Restore, which leaves the Burn to the tuner while live tuning runs.
     */
    private boolean clearsHeldLater() {
        VeTrimDebt record = fittingDebt();
        byte[][] ve = writer.session.startVe();
        return record != null && !record.heldBy(ve).isEmpty() && (!liveActive() || record.containsTrims(ve));
    }

    /**
     * How many cells Restore would give less fuel than the ECU runs now, and the largest cut as a fraction.
     * @param bytes what Restore writes instead of the starting VE, or null for it
     */
    private double[] restoreCut(@Nullable byte[][] bytes) {
        ConfigurationImage now = ecu.ram() != null ? ecu.ram() : ecu.working();
        if (now == null || writer == null) {
            return new double[]{0, 0};
        }
        ConfigurationImage restored = now.clone();
        if (bytes == null) {
            writer.session.restore(restored);
        } else {
            writer.session.restore(restored, bytes);
        }
        int cells = 0;
        double largest = 0;
        for (VeAutotune tune : writer.session.tunes) {
            Double[][] before = com.opensr5.ConfigurationImageGetterSetter.getArrayValues(tune.ve.field, now);
            Double[][] after = com.opensr5.ConfigurationImageGetterSetter.getArrayValues(tune.ve.field, restored);
            for (int row = 0; row < before.length; row++) {
                for (int col = 0; col < before[row].length; col++) {
                    if (before[row][col] > 0 && after[row][col] < before[row][col] - 1e-9) {
                        cells++;
                        largest = Math.max(largest, 1 - after[row][col] / before[row][col]);
                    }
                }
            }
        }
        return new double[]{cells, largest};
    }

    /** The trims are old ones the ECU's flash holds from an earlier Apply, other than the ones Start moved. */
    private boolean otherOldTrims(double[][][] read) {
        VeTrimDebt debt = fittingDebt();
        return debt != null && !VeTrimMove.nearZero(read) && VeTrimMove.same(debt.flashTrims, read)
            && !VeTrimMove.same(liveMovedTrims, read);
    }

    private static final String TRIMS_IN = "The starting VE comes back with the learned trims already moved in, so fuel is "
        + "as at Start";
    private static final String NOT_RESTORED = "Tuning takes no edits now (a tune review or a firmware update), so the "
        + "starting VE was not written back. Try again when that is done.";
    private static final String UNDO_FURTHER = " Undo in Tuning further back would bring back a VE without the trims.";
    /** Restore read the trims, or asked, before the ECU or the session changed. */
    private static final String OTHER_ECU = "Nothing was restored: live tuning started again or the ECU changed. Press "
        + "Restore starting VE again.";
    /** The VE Restore writes is not the one of Start, though it holds none of its trims. */
    static final String ADJUSTED = "The starting VE is written back, adjusted for the trims the ECU learned since: fuel "
        + "is as at Start.";
    /** The VE Restore writes gives the fuel of Start with trims that only the ECU's RAM may hold yet. */
    static final String COUNTS_ON_TRIMS = "Some cells count on trims the ECU learned since: they run leaner if it is "
        + "switched off before it has saved them.";

    /**
     * [tag:ve_same_run] One run of the ECU as the console sees it: the connection, and the restarts the ECU showed on
     * it when this was made. What was read, asked for or answered in a window then holds for that run alone.
     * Another connection may be another ECU, and after a restart the same one runs its burned VE and its stored trims
     * again. So a trim clear, a trim save and a keep-armed write carry the run they were asked for: it is asked once
     * more on the link's thread right before they go out, and an answer that comes when it is over counts as none.
     * After every question and window the run of before it must still last. Made on the EDT; {@link #lasts} on any
     * thread. A restart counts from the first live frame that shows it, so one that no frame has shown yet is not seen.
     */
    private final class EcuRun {
        private final Object connection;
        private final int restarts = loadProof.restarts();

        EcuRun() {
            this(ecu.connection());
        }

        EcuRun(@Nullable Object connection) {
            this.connection = connection;
        }

        boolean lasts() {
            return sameLink() && loadProof.restarts() == restarts;
        }

        /** The same connection, whatever the ECU did on it: enough where no trims decide. */
        boolean sameLink() {
            return ecu.connection() == connection;
        }
    }

    /** [tag:ve_same_run] Said where a question or a window was answered for an ECU that is not the same any more. */
    static final String ECU_CHANGED = "The ECU was disconnected or restarted while the window was open. Nothing "
        + "changed; try again.";

    /** [tag:ve_restore_after_move] What the record of the move says once the ECU holds Restore's VE; null for nothing. */
    @Nullable
    private Consumer<byte[][]> restoreRecord;

    /**
     * [tag:ve_restore_after_move] Restores the fuel of Start after a move that came after Start, or where the trims of
     * one before it are back.
     * @param read the ECU's trims now; null when it adds none
     * @param run since when {@code read} holds; null without trims
     */
    private void restoreFuel(VeStartFuel fuel, @Nullable double[][][] read, @Nullable EcuRun run) {
        ConfigurationImage working = ecu.working();
        if (working == null) {
            refuseLive(NOT_RESTORED);
            return;
        }
        VeTrimDebt record = fittingDebt();
        double[][][] recorded = read == null || record == null ? null : record.back(read);
        // A check that found the trims on the VE they belong to ends the record.
        double[][][] back = recorded != null || read == null ? recorded : fuel.back(read);
        VeStartFuel.Ve ve = fuel.ve(working, read, back);
        byte[][] before = veBytes(working);
        String richer = ve.richer ? ", or richer where an old negative trim was cleared." : ".";
        String text = back != null ? "The ECU holds the learned trims again that were moved into the VE, so the starting VE "
            + "is written back without them: fuel is as at Start" + richer
            : ve.trimsIn ? TRIMS_IN + richer + UNDO_FURTHER
            : ve.richer ? "The starting VE is written back: fuel is as at Start" + richer
            : !ve.ofStart && !ve.needsTrims ? ADJUSTED
            // Live tuning's own state says it.
            : null;
        if (ve.needsTrims) {
            text = text == null ? COUNTS_ON_TRIMS : text + " " + COUNTS_ON_TRIMS;
        }
        // The record of the move stays until the ECU holds the VE: a write it never takes, or an Undo, leaves the VE with
        // the trims in, and trims that come back on it once burned count twice.
        restoreWith(ve.bytes, false, back != null ? VeLiveWindow.TRIMS_BACK : "", text, run,
            landed -> {
                storeRestored(fuel, landed, back, before, read != null);
                if (run != null && !run.lasts()) {
                    // The ECU restarted while the VE was on its way: old trims may be back on it.
                    debtCheckConnection = null;
                }
            });
    }

    /**
     * [tag:ve_restore_after_move] The ECU holds the VE that {@link #restoreFuel} wrote: the record says of it what it
     * says when Start made the move.
     * @param back the moved trims the ECU holds, which belong to {@code ve}; null when {@code ve} has them in
     * @param before the VE the ECU ran until then
     * @param counted the ECU adds its trims, and {@code ve} fits the ones it has
     */
    private void storeRestored(VeStartFuel fuel, byte[][] ve, @Nullable double[][][] back, byte[][] before,
                               boolean counted) {
        ConfigurationImage working = ecu.working();
        writer.session.restoredTo(ve, working);
        VeTrimDebt record = fittingDebt();
        if (record == null) {
            return;
        }
        if (back != null) {
            record.restoredFor(back, ve, before);
            storeDebt(record);
            return;
        }
        storeDebt(record.restored(ve, fuel.ve(working, record.flashTrims, null).bytes));
        if (counted && (debtCheck == null || !debtCheck.busy())) {
            // Whatever the flash holds, the trims in the ECU's RAM are the ones this VE is for: its Burn saves them.
            debtCheck = VeTrimDebtCheck.moved(storedDebt, ecu, this::veBytes);
            debtCheckRuns = false;
            debtCheckConnection = ecu.connection();
        }
    }

    /**
     * @param trimFree the VE from before Start moved the trims, written because the ECU holds them again; null for the
     *                 starting VE
     * @param run since when {@code read} holds; null without a read
     */
    private void restoreWith(@Nullable byte[][] trimFree, @Nullable double[][][] read, @Nullable EcuRun run) {
        String text;
        if (trimFree != null) {
            text = "The ECU holds the learned trims that Start moved into the VE again (it restarted and loaded them), "
                + "so the VE from before they were moved is written back: fuel is as at Start.";
        } else if (liveTrimFreeVe != null) {
            text = TRIMS_IN + "." + UNDO_FURTHER;
        } else if (read != null && liveStartTrims != null && !sameTrims(liveStartTrims, read)) {
            // [tag:ve_lean_rescue] Only negative trims that now read 0 differ, which only adds fuel.
            text = "The ECU's learned trims are as they were at Start, apart from old negative trims that are now "
                + "cleared, so with the starting VE fuel is as at Start or richer.";
        } else if (read != null) {
            text = "The ECU's learned trims are as they were at Start, so with the starting VE fuel is as at Start.";
        } else {
            // Live tuning's own state says it.
            text = null;
        }
        restoreWith(trimFree, trimFree != null, trimFree != null ? VeLiveWindow.START_TRIMS_BACK : "", text, run, null);
    }

    /**
     * @param bytes what is written, or null for the starting VE
     * @param back it is the VE from before Start moved the trims, and the ECU holds those again
     * @param trims what the question says of them
     * @param text what the live line says once it is sent
     * @param run since when the trims hold that the VE is for; null when no trims decide
     * @param record told of the VE once the ECU holds it; null for nothing
     */
    private void restoreWith(@Nullable byte[][] bytes, boolean back, String trims, @Nullable String text,
                             @Nullable EcuRun run, @Nullable Consumer<byte[][]> record) {
        restoreRecord = null;
        String done = back
            ? "The VE from before the learned trims were moved is back in the ECU, and the ECU holds those trims "
            + "again, so fuel is as at Start. Live tuning stopped."
            : "The starting VE is back in the ECU. Live tuning stopped.";
        // Decided from what the ECU runs and the live data now: unless the engine is shown stopped, a cut in fuel is
        // said and asked.
        double[] cut = restoreCut(bytes);
        if (cut[0] > 0 && !engineStopped()) {
            VeLiveWriter asked = writer;
            EcuRun before = run != null ? run : new EcuRun();
            restoreAsks = true;
            boolean yes = restoreConfirm.confirm(this, VeLiveWindow.restoreQuestion((int) cut[0], cut[1],
                engineRunning(), trims));
            restoreAsks = false;
            if (!yes) {
                setLiveNote("Nothing was restored.");
                return;
            }
            // While the question was open, live data kept coming: what was asked must still hold. An ECU that restarted
            // may have loaded other trims than the ones the VE is for ([tag:ve_restore_after_move]); where no trims
            // decide, only another link counts.
            boolean same = (run == null ? before.sameLink() : before.lasts()) && !oldTune();
            double[] now = writer == asked && !tuneUnread() && same ? restoreCut(bytes) : null;
            if (now == null || now[0] > cut[0] || now[1] > cut[1] + 1e-9) {
                setLiveNote(now == null ? OTHER_ECU : "Nothing was restored: live tuning added fuel while the question "
                    + "was open, so Restore would take out more than it said. Press Restore starting VE again.");
                updateButtons();
                return;
            }
        }
        boolean live = liveActive();
        if (!writer.restore(now(), bytes, done)) {
            refuseLive(NOT_RESTORED);
            return;
        }
        restoreRecord = record;
        // The stopped session's own write once more; tables read again since Start take it as an edit.
        editedAfterStop &= !writer.session.tunes.equals(tunes());
        restoreComes = editedAfterStop;
        // [tag:ve_result_card] Restore was sent: the result is taken back.
        closeResult();
        // [tag:ve_burn] With no session live the VE brought back is burned once the ECU took it.
        burnDue = false;
        if (!live) {
            oweBurn();
        }
        VeTrimDebt debt = back ? fittingDebt() : null;
        if (debt != null && debt.burned().isEmpty() && debt.settled(VeTrimDebt.Check.BELONG)) {
            // The ECU runs the VE the trims belong to, and no VE that contains them was burned: nothing is owed.
            forgetDebt();
        }
        restoreNote = text;
        setLiveNote(text);
        updateButtons();
        updateApply();
        showSession(false);
    }

    /** What the line says of the fuel once Restore was sent; it goes when the ECU never takes that VE. */
    @Nullable
    private String restoreNote;

    static final String NO_TUNE = "Not connected: connect the ECU. VE Autotune starts once Tuning has read its tune.";
    static final String NO_MAPS = "This tune has no VE table to learn: the INI names no active VE analysis map.";
    static final String NOT_CONNECTED = "Not connected: connect the ECU.";
    static final String NOT_SENT = "The ECU does not run the working tune yet: wait for Tuning to send it.";
    static final String NOT_WRITTEN = "The ECU does not run the working tune: press Write to ECU in Tuning.";
    static final String NOT_BURNED = "Not burned yet:";
    /** What keeps the VE written, in the console's own button name. */
    static final String BURN_TO_KEEP = "press " + TuningToolbarWidget.BURN + " to keep it";
    /**
     * The same when the VE holds moved learned trims whose clear is not saved: the ECU may save the cleared trims by
     * itself while it learns, and after a key cycle the burned VE then runs without them.
     */
    static final String BURN_BEFORE_OFF = "press " + TuningToolbarWidget.BURN + " before switching off: "
        + "the learned trims were moved into this VE and cleared";
    /** The same while the move runs. */
    static final String MOVING = "moving the learned trims into the VE is under way: wait until it is done, then press "
        + TuningToolbarWidget.BURN;
    /**
     * The same while moving the learned trims did not finish: a burned VE that contains them and the stored trims back
     * after a key cycle would count them twice until the record's check clears them.
     */
    static final String FINISH_FIRST = "moving the learned trims into the VE did not finish: finish it first (engine "
        + "stopped, ignition on, press " + MOVE_TRIMS_BUTTON + ", Start live tuning or " + VeApplyWindow.APPLY
        + " again), then press "
        + TuningToolbarWidget.BURN;
    /** The status lines that say something is wrong: the instruction comes first, so that it shows also when cut. */
    static final String LEAN_ADDING = "LEAN at high load: adding fuel. Back off the throttle.";
    static final String LEAN_NO_MORE = "LEAN at high load, no more fuel here: end the pull now.";
    /** The whole message behind {@link #LEAN_NO_MORE}, with the reason. */
    static final String LEAN_NO_MORE_DETAIL = "LEAN at high load and no more fuel here (%s). End the pull now.";
    /** The headline of {@link #TRIMS_CHANGED}'s stop. */
    static final String TRIMS_CHANGED_LINE = "trims changed: fuel is only added now. Check the trims.";
    /** The status lines' clock in seconds; tests set their own. */
    java.util.function.DoubleSupplier statusClock = this::now;
    /** Why the ECU's data cannot be used now (not connected, tune not sent), or null. */
    @Nullable
    private String linkProblem;

    /** Puts each cylinder's status line, or what the pane waits for, on screen; also the checklist and counts. */
    void showStatus() {
        if (carrying) {
            // The tables are read again for a live session that goes on: they show once it holds them.
            return;
        }
        expireDataLine();
        String moved = applyState.getText();
        if (sequence != null && (moved.equals(VeApplySequence.MOVED_FOR_LIVE) || moved.startsWith(MOVED))) {
            showApplyState();
        }
        if (previews.isEmpty()) {
            statusStrip.showGeneral(generalLine(status.getText()));
        } else {
            double time = statusClock.getAsDouble();
            for (int t = 0; t < previews.size(); t++) {
                VeStatus.Line line = steadies.get(t).update(cylinderLine(t), time);
                Preview preview = previews.get(t);
                VeStatusStrip.Reading reading = cardReading(preview, preview.readout);
                statusStrip.show(t, onTarget(preview, line, reading), reading);
            }
        }
        showSession(false);
        showCockpit();
        if (introCard.isVisible()) {
            List<VeIntroCard.Item> items = checklist();
            introCard.show(items, startFacts());
            // [tag:ve_checklist_fold] Never while live tuning runs: the card would move the table. While Start or Apply
            // reads the trims the card stays as it is: Start refuses then, but no check has failed.
            if (liveActive() || !applyReading) {
                introCard.fold(liveActive() ? null : collect.isSelected() ? VeIntroCard.previewReady(items.size())
                    : VeIntroCard.ready(items.size()), liveProblem() == null && !moveOwed(),
                    statusClock.getAsDouble());
            }
        }
        showNotes();
    }

    private VeStatusStrip.Reading cardReading(Preview preview, VeReadoutSmoother readout) {
        return reading(preview.tune, latest.isEmpty(), shownEnrichment, readout.shown(preview.tune.measured));
    }

    /** [tag:ve_card_on_target] The card's line with whether the cylinder is on target, or how far off it is. */
    private VeStatus.Line onTarget(Preview preview, VeStatus.Line line, VeStatusStrip.Reading reading) {
        // With the smoothing Off the printed number swings with every reading: the calmed one tells.
        VeStatusStrip.Reading calm = preview.readout.mode() == VeReadoutSmoother.Mode.OFF
            ? cardReading(preview, preview.calm) : reading;
        boolean ready = widebandReady(preview.index);
        double off = ready ? calm.off() : Double.NaN;
        double beyond = VeStatus.OnTarget.beyond(ready ? exactlyOff(preview) : Double.NaN, off,
            need -> preview.tune.doneWithinAt(latest, need, limits));
        return preview.onTarget.update(line, off, beyond, newestFrame);
    }

    /**
     * How far the calmed reading is from the target the learning aims at in this frame, neither rounded; NaN without
     * one of them. The target the card shows takes up a temperature correction later and in steps
     * ({@link VeEnrichment#next}).
     */
    private double exactlyOff(Preview preview) {
        VeAutotune tune = preview.tune;
        if (!(tune.measured > 0 && tune.desired > 0)) {
            return Double.NaN;
        }
        VeReadoutSmoother readout = preview.readout.mode() == VeReadoutSmoother.Mode.OFF ? preview.calm
            : preview.readout;
        double calmed = readout.calmed(tune.measured);
        double now = (calmed > 3) == (tune.measured > 3) ? calmed : tune.measured;
        return now / tune.enrichment.effective(tune.desired) - 1;
    }

    /**
     * [tag:ve_start_at_once] What the card says before Start; empty without VE tables, where nothing can start and the
     * card needs its room for the checklist. Moving trims that a session counts already would count them twice, so that
     * line goes at Start; with an unfinished move the cylinder cards say what to do.
     */
    private List<String> startFacts() {
        if (previews.isEmpty()) {
            return Collections.emptyList();
        }
        return VeStartLines.facts(movableTrims() && !liveActive() && livePending == null && trimsFitVe()
            && !unfinishedMove(), keepsArmed() && (closedLoopOn() || tuneLearnsTrims()), VeStartLines.target(tunes()));
    }

    /**
     * The tune's temperature enrichment while live tuning runs or the checklist shows, closed loop left on while live
     * tuning runs, and slow live data while the tab collects: plain facts in the message lines, never a problem, and
     * nothing waits for them. Under them, why a table is not learned ([tag:ve_not_learned_note]).
     */
    private void showNotes() {
        String enrichment = !previews.isEmpty() && !latest.isEmpty() && (liveActive() || introCard.isVisible())
            ? shownEnrichment.message(closedLoopOn(), liveActive()) : "";
        if (!enrichment.equals(noteState.getText())) {
            noteState.setText(enrichment);
        }
        String closedLoop = liveActive() && closedLoopDuringWrites() ? VeStartLines.CLOSED_LOOP_NOTE : "";
        if (!closedLoop.equals(closedLoopNote.getText())) {
            closedLoopNote.setText(closedLoop);
        }
        // The log state only when the line shows: SensorLogger's check waits while a log row is written.
        String slow = collect.isSelected() && !latest.isEmpty() && frameRate.slow()
            ? frameRate.text(fullLog.getAsBoolean()) : "";
        if (!slow.equals(slowState.getText())) {
            slowState.setText(slow);
        }
        String notLearned = previews.stream().map(p -> p.tune.stopMessage()).filter(java.util.Objects::nonNull)
            .collect(java.util.stream.Collectors.joining("\n\n"));
        if (!notLearned.equals(notLearnedNote.getText())) {
            notLearnedNote.setText(notLearned);
            if (!collect.isSelected()) {
                // The tuner put it right with nothing running: the lines it had go back to the table.
                notLearnedArea.setKeepsHeight(true);
            }
        }
    }

    /**
     * The console records a full data log now: it asks for every channel, so every poll reads all of them and comes
     * every 100 ms. A log of a profile's signals asks for those by name.
     */
    private boolean recordsFullLog() {
        return context.sensorLogger.isLoggingEveryChannel();
    }

    /** The ECU's closed loop is on in the tune, so its correction shows the enrichment live tuning keeps on top. */
    private boolean closedLoopOn() {
        if (ini == null || baseline == null) {
            return false;
        }
        Double closedLoop = VeAutotune.setting(ini, baseline, "fuelClosedLoopCorrectionEnabled");
        return closedLoop != null && closedLoop >= 0.5;
    }

    /** The INI reports the tune's closed loop setting and it is off; not when the INI does not report it. */
    private boolean closedLoopOffInTune() {
        if (ini == null || baseline == null) {
            return false;
        }
        Double closedLoop = VeAutotune.setting(ini, baseline, "fuelClosedLoopCorrectionEnabled");
        return closedLoop != null && closedLoop < 0.5;
    }

    /**
     * RPM and load of the table shown, the cell target of each table shown, and their cells' counts: the sum of two
     * tables, or each cell once where one table stands for both ([tag:ve_joint_table]), with the one box its cell needs.
     */
    void showCockpit() {
        int shown = Math.max(0, Math.min(tableView.shown(), previews.size() - 1));
        VeAutotune tune = previews.isEmpty() ? null : previews.get(shown).tune;
        boolean data = tune != null && !latest.isEmpty();
        cockpit.showLive(data ? latest.getOrDefault("RPMValue", Double.NaN) : Double.NaN,
            data ? tune.ve.yValue(latest) : Double.NaN, tune == null ? "" : tune.loadUnit,
            tune == null ? 1 : tune.ve.yRatio);
        // [tag:ve_autotune_done_within] The band at the target under the engine, beside its entry.
        limitsPanel.showTarget(data ? tune.desired : Double.NaN);
        List<VeCellGrid> grids = tableView.shownGrids();
        VeCellAim notRunning = notRunning();
        cockpit.target.show(VeCockpit.targets(tableView.boxGrids(bothCylinders, statusClock.getAsDouble()),
            tableView.grids, tableView.cells(), notRunning, unburnedCells > 0 && engineStopped()
                ? burnNow(unburnedCells) : "", bothCylinders));
        cockpit.target.setGliding(boxGlides());
        // [tag:ve_running_heading] Of the cell the box names, at the same moment, and none where it names none.
        tableView.light(notRunning == null);
        int[][] counts = lookCounts;
        if (counts == null || grids.isEmpty()) {
            cockpit.showCounts(null);
            return;
        }
        if (tableView.showsJoint()) {
            cockpit.showCounts(jointCounts);
            return;
        }
        int[] sum = new int[VeCellNeed.Look.values().length];
        for (VeCellGrid grid : grids) {
            if (grid.index < counts.length) {
                for (int i = 0; i < sum.length; i++) {
                    sum[i] += counts[grid.index][i];
                }
            }
        }
        cockpit.showCounts(sum);
    }

    /**
     * The cell target box glides ({@link VeCellTarget#setGliding}) only while the tab shows, live data is fresh and the
     * tab collects or tunes live: hidden, without data, after Stop, a lost link or a closed window no timer of it runs.
     */
    private boolean boxGlides() {
        return !hidden && !latest.isEmpty() && wallClock.getAsLong() - lastFrame <= LiveChannelFeed.STALE_MILLIS
            && (liveActive() || collect.isSelected());
    }

    /**
     * [tag:ve_engine_stopped] Fresh live data shows the engine not running (RPM 0, or below the lowest RPM learned):
     * the aim the cell box and the cards say at once; null while it runs or without fresh data.
     */
    @Nullable
    private VeCellAim notRunning() {
        if (latest.isEmpty() || wallClock.getAsLong() - lastFrame > LiveChannelFeed.STALE_MILLIS) {
            return null;
        }
        return VeCellAim.notRunning(latest.getOrDefault("RPMValue", Double.NaN));
    }

    /** What the pane waits for, in a status line: its first sentence, with all of it behind. */
    static VeStatus.Line generalLine(String text) {
        int end = text.indexOf(". ");
        return end < 0 ? new VeStatus.Line(VeStatus.Level.ACTION, text)
            : new VeStatus.Line(VeStatus.Level.ACTION, text.substring(0, end + 1), text);
    }

    /**
     * [tag:ve_both_done] A table that waits for its wideband, the one rule for its card and for the cell box's words of
     * the other cylinder. The wait for the wideband lasts while the engine runs, whatever else passes meanwhile; below
     * the running RPM (cranking included) the RPM reason shows, as with a stopped engine. Not in a gap of the live
     * data: the wideband's ready time counts again after it, so it says nothing of the sensor.
     */
    private boolean widebandWaits(int t) {
        VeRejectReason reason = previews.get(t).tune.reason;
        return engine != null && t < engine.liveWideband.length
            && engine.liveWideband[t] == VeRejectReason.WIDEBAND_NOT_READY && engineRunning()
            && latest.getOrDefault(VeSampleGates.RPM, Double.NaN) >= VeSampleGates.MIN_RPM
            && reason != VeRejectReason.NO_RPM && reason != VeRejectReason.STARTING
            && reason != VeRejectReason.DATA_GAP;
    }

    /** The first sample filter that blocks the latest frame, in words; null for none. */
    @Nullable
    private String blockingFilter() {
        for (VeFilterRow check : checks) {
            if (!check.passes(latest)) {
                return check.blockedText();
            }
        }
        return null;
    }

    /** [tag:ve_both_done] {@link VeBothCells.Cylinders#lasting} of this table. */
    @Nullable
    String lastingForTests(int t) {
        return bothCylinders.lasting(t);
    }

    /** A wideband channel that gives no number, on the card and in the cell box's line of the other cylinder. */
    static final String NO_WIDEBAND = "no wideband reading: check the sensor";
    /**
     * [tag:ve_both_done] A table live tuning does not write although it can be learned now: the cell box's line of the
     * other cylinder, and the start of its own card, which says the way out.
     */
    static final String NOT_IN_SESSION = "not tuned in this session";

    private final BothCylinders bothCylinders = new BothCylinders();

    /**
     * [tag:ve_both_done] What the cell box asks of a whole cylinder, by the card's own rules and words
     * ({@link #cylinderLine}) but without its 0.5 s filter: a reason from the frames of the moment counts once it stood
     * for {@link #LASTING_SECONDS} ({@link Preview#blockedSince}); the session's and the table's own count at once.
     */
    private final class BothCylinders implements VeBothCells.Cylinders {
        @Override
        public boolean writing() {
            return liveActive() && writer.state() != VeLiveWriter.State.PAUSED && collect.isSelected();
        }

        @Nullable
        @Override
        public String lasting(int t) {
            if (!liveActive()) {
                return null;
            }
            VeAutotune tune = previews.get(t).tune;
            if (tune.stopMessage() == null
                    && (!writer.session.tunes.contains(tune) || !writer.session.writable(t))) {
                // A table that cannot be learned is not writable either: its own reason comes below.
                return NOT_IN_SESSION;
            }
            double since = previews.get(t).blockedSince;
            // The rounding of the clock's seconds takes no refresh away.
            return tune.stopMessage() != null || statusClock.getAsDouble() - since >= LASTING_SECONDS - 1e-6
                ? momentReason(t) : null;
        }

        /**
         * With each refresh, live or not: since when a reason of the moment keeps each table from learning. Another
         * such reason goes on counting, a refresh without one starts from zero again.
         */
        void count() {
            double now = statusClock.getAsDouble();
            for (int t = 0; t < previews.size(); t++) {
                Preview preview = previews.get(t);
                if (momentReason(t) == null) {
                    preview.blockedSince = Double.NaN;
                } else if (!(preview.blockedSince <= now)) {
                    preview.blockedSince = now;
                }
            }
        }

        /** Why the newest frame teaches this table nothing, unless holding the point cures it; else null. */
        @Nullable
        private String momentReason(int t) {
            if (latest.isEmpty() || previews.get(t).valid) {
                return null;
            }
            VeAutotune tune = previews.get(t).tune;
            VeRejectReason reason = tune.reason;
            if (reason == VeRejectReason.FUEL_CUT || reason == VeRejectReason.IGNITION_CUT) {
                // Before the wideband, which reads free air in a cut and counts as not ready then. Only the cuts: a
                // wideband that is really dead stays the reason while the throttle, the load or the RPM moves.
                return null;
            }
            if (tune.stopMessage() == null && widebandWaits(t)) {
                return lowerFirst(VeRejectReason.WIDEBAND_NOT_READY.text);
            }
            if (reason == null || VeBothCells.holdCures(reason)) {
                return null;
            }
            if (reason == VeRejectReason.ECU_VE_MISMATCH && writer != null
                    && writer.state() == VeLiveWriter.State.UPLOADING) {
                // The ECU runs the new VE already; the tab's table takes it once the write is confirmed. No writer
                // before the first Start.
                return null;
            }
            if (reason == VeRejectReason.NO_LAMBDA) {
                return NO_WIDEBAND;
            }
            String filter = reason == VeRejectReason.FILTERED ? blockingFilter() : null;
            return filter != null ? filter : lowerFirst(reason.text);
        }
    }

    /** One cylinder's line before the anti-flicker: danger, then what the operator must do, then why it waits. */
    VeStatus.Line cylinderLine(int t) {
        Preview preview = previews.get(t);
        VeAutotune tune = preview.tune;
        VeStatus.Line lean = leanWarning(t);
        if (lean != null) {
            return lean;
        }
        String trimState = trimStateProblem();
        if (trimState != null) {
            return new VeStatus.Line(trimState.equals(UNFINISHED_NOT_LEAN) ? VeStatus.Level.ACTION
                : VeStatus.Level.DANGER, trimState.equals(VeTrimDebtCheck.LOST) ? "the VE runs without its learned trims"
                : "moving the learned trims did not finish", trimState);
        }
        boolean session = liveActive() && writer.session.tunes.contains(tune);
        // A table left out at Start is not written: it does not learn live.
        boolean live = session && writer.session.writable(t);
        if (live) {
            String removalStop = writer.session.removalStop(t);
            if (removalStop != null) {
                return new VeStatus.Line(VeStatus.Level.DANGER, TRIMS_CHANGED_LINE, removalStop);
            }
        }
        String stop = tune.stopMessage();
        if (stop != null) {
            return new VeStatus.Line(VeStatus.Level.ACTION, notLearned(tune.stopReason()), stop);
        }
        if (linkProblem != null) {
            return new VeStatus.Line(VeStatus.Level.ACTION, linkProblem);
        }
        if (liveActive() && writer.state() == VeLiveWriter.State.PAUSED) {
            return new VeStatus.Line(VeStatus.Level.ACTION, "paused: see the message below", writer.message());
        }
        if (livePending != null) {
            return engineStopped() ? new VeStatus.Line(VeStatus.Level.WAITING, "waiting: moving the learned trims into "
                + "the VE") : new VeStatus.Line(VeStatus.Level.ACTION, STOP_ENGINE, VeApplySequence.stopEngine(true));
        }
        if (liveActive() && !live) {
            return new VeStatus.Line(VeStatus.Level.IDLE, NOT_IN_SESSION + ": Stop, then Start");
        }
        if (liveActive() && writer.session.writes == 0 && sequence != null && sequence.movesTrims()
                && sequence.phase() == VeApplySequence.Phase.APPLIED && engineStopped()) {
            return new VeStatus.Line(VeStatus.Level.ACTION, "trims moved: start the engine",
                VeApplySequence.MOVED_FOR_LIVE);
        }
        if (!collect.isSelected()) {
            String idle = sessionIndex(tune) >= 0 ? "stopped"
                : previewed && hasData() ? "preview paused" : "ready: press Start live tuning";
            return new VeStatus.Line(VeStatus.Level.IDLE, idle);
        }
        if (latest.isEmpty()) {
            return new VeStatus.Line(VeStatus.Level.WAITING, "waiting for live data");
        }
        VeCellAim notRunning = notRunning();
        if (notRunning != null) {
            // [tag:ve_engine_stopped] Never "learning", never the steady filter's "conditions keep changing": the real
            // reason, at once. Display only: the engine judges the same frames as before.
            return VeStatus.Line.atOnce(VeStatus.Level.WAITING, "waiting: " + lowerFirst(notRunning.stateText()));
        }
        if (!preview.valid) {
            VeRejectReason reason = tune.reason;
            if (widebandWaits(t)) {
                return new VeStatus.Line(VeStatus.Level.WAITING,
                    "waiting: " + lowerFirst(VeRejectReason.WIDEBAND_NOT_READY.text));
            }
            if (reason == VeRejectReason.NO_LAMBDA) {
                return new VeStatus.Line(VeStatus.Level.ACTION, NO_WIDEBAND);
            }
            String filter = reason == VeRejectReason.FILTERED ? blockingFilter() : null;
            if (filter != null) {
                return new VeStatus.Line(VeStatus.Level.WAITING, "waiting: " + filter);
            }
            if (reason == VeRejectReason.DATA_GAP && frameRate.slow()) {
                // Slow data: a single lost poll is a pause already, and "paused" alone would contradict the line
                // that says how many frames a second arrive.
                return new VeStatus.Line(VeStatus.Level.WAITING, SLOW_GAP);
            }
            String why = "waiting: " + (reason == null ? "readings not usable" : lowerFirst(reason.text));
            // A cut and an enrichment set readings aside from their first frame: never "learning" meanwhile.
            return reason == VeRejectReason.FUEL_CUT || reason == VeRejectReason.IGNITION_CUT
                || reason == VeRejectReason.ACCEL_ENRICHMENT ? VeStatus.Line.atOnce(VeStatus.Level.WAITING, why)
                : new VeStatus.Line(VeStatus.Level.WAITING, why);
        }
        return learningLine(live, tune.readingEdge);
    }

    /**
     * A cylinder's line while its readings are learned; [tag:ve_range_edge] where the latest reading is further off
     * than one reading measures, it says so, and why the fuel moves in steps.
     * @param edge {@link VeAutotune#readingEdge}
     */
    static VeStatus.Line learningLine(boolean live, int edge) {
        String learning = live ? "learning" : "learning (preview, nothing is written)";
        if (edge == 0) {
            return new VeStatus.Line(VeStatus.Level.WORKING, learning);
        }
        double far = (edge < 0 ? VeCellStatistics.FACTOR_MIN : VeCellStatistics.FACTOR_MAX) * 100 - 100;
        // What the limit is on: the fuel the cell needs, the wideband together with the ECU's own corrections, in the
        // tooltip's words. look-3: not the working colour, which reads as fine from across the room; the level drives
        // only the card's colour, icon and spoken word.
        return new VeStatus.Line(VeStatus.Level.ACTION, learning + (live ? ": " + FAR_OFF_LIVE : ": " + FAR_OFF),
            "This cell needs more than " + VeTableCells.amount(far) + " % " + (far < 0 ? "less" : "more")
                + " fuel, further from its target than one reading measures, so each reading counts at that edge and "
                + "the fuel is corrected in steps. " + FAR_OFF_ADVICE);
    }

    /** [tag:ve_range_edge] What to do about a mixture far off, in the far-off card's detail (screen-2). */
    static final String FAR_OFF_ADVICE = "If the fuel here was right before, check the wideband and its wiring first.";

    /** [tag:ve_range_edge] The card's words for a reading further off than one reading measures. */
    static final String FAR_OFF = "mixture far off";
    static final String FAR_OFF_LIVE = FAR_OFF + ", corrected in steps";

    static final String STOP_ENGINE = "stop the engine, leave the ignition on";
    /** The card while slow live data had a short pause. */
    static final String SLOW_GAP = "waiting: a short pause in the slow live data";

    /** After a move for live tuning, once the engine runs or live tuning is not waiting for it. */
    static final String MOVED = VeApplySequence.MOVED_ONLY;
    /** The status line of an unfinished move that leaves no cell leaner than before it and than planned. */
    static final String UNFINISHED_NOT_LEAN = "Moving the learned trims into the VE did not finish; every cell gets at "
        + "least the fuel from before it began or the planned fuel. With the engine stopped and the ignition on, press "
        + MOVE_TRIMS_BUTTON + ", Start live tuning or " + VeApplyWindow.APPLY + " again to finish.";

    /** What keeps the learned trims from being moved now, said first; "" without fresh live data. */
    @Nullable
    private String trimMoveBlocker() {
        if (context.getLinkManager().isRemoteSupportOperator()) {
            return "Moving the learned trims is not offered in a remote session. Ask the ECU owner to move them.";
        }
        if (context.tuneWriteSettings.isManual()) {
            return VeApplySequence.MANUAL + ", then move them.";
        }
        return latest.isEmpty() || wallClock.getAsLong() - lastFrame > LiveChannelFeed.STALE_MILLIS || !ecuKnown() ? ""
            : null;
    }

    /**
     * [tag:ve_trim_move] What the record says about the VE and the trims in the ECU now, from the last read: an
     * unfinished move, or the VE from before the move without its trims (an Undo after it); null otherwise.
     */
    @Nullable
    private String trimStateProblem() {
        byte[][] ve = veBytes(ecu.ram());
        VeTrimDebt debt = fittingDebt();
        if (debt == null || trims == null || ve == null || sequence != null && sequence.busy() || !trimsCounted()) {
            return null;
        }
        VeTrimDebt.Check check = debt.check(ve, trims);
        if (check != VeTrimDebt.Check.UNFINISHED) {
            return check == VeTrimDebt.Check.LOST ? VeTrimDebtCheck.LOST : null;
        }
        // Lean only where a raised cell holds its old value with the trims cleared, or a lowered cell its target with
        // the trims on top.
        VeTrimMove.Plan move = recordPlan(debt);
        boolean cleared = VeTrimMove.trims(move.trims, trims, true) == VeTrimMove.Trims.CLEAR;
        return move.someCell(ve, cleared ? move.old : move.target, move.between) ? VeTrimDebtCheck.UNFINISHED
            : UNFINISHED_NOT_LEAN;
    }

    /** A long time off the table stops it as well, also on a right tune: the card says only what is sure. */
    static String notLearned(VeRejectReason stop) {
        return "not learned: " + (stop == VeRejectReason.UNITS_MISMATCH ? "load was outside the table"
            : lowerFirst(stop.text));
    }

    /** The sentence with its first letter in lower case, unless it starts with a word in capitals such as "ECU". */
    static String lowerFirst(String text) {
        if (text.isEmpty() || text.length() > 1 && Character.isUpperCase(text.charAt(1))) {
            return text;
        }
        return Character.toLowerCase(text.charAt(0)) + text.substring(1);
    }

    /** "λ 0.98   target 1.00", or AFR when the tune shows AFR; empty without a reading. */
    static String lambdaText(VeAutotune tune, boolean noData) {
        return reading(tune, noData).text();
    }

    /**
     * The measured AFR or lambda and the target, as the tune shows them; {@link VeStatusStrip.Reading#NONE} without.
     * While the tune adds fuel for temperature, the target is the one live tuning aims at, target / (IAT x CLT), with
     * where it comes from ([tag:ve_effective_target]).
     */
    static VeStatusStrip.Reading reading(VeAutotune tune, boolean noData) {
        return reading(tune, noData, tune.enrichment);
    }

    /**
     * The same with the enrichment as the screen shows it. The effective target is worked out from the table's value as
     * shown, so that the card's numbers add up for a reader who checks them.
     */
    static VeStatusStrip.Reading reading(VeAutotune tune, boolean noData, VeEnrichment enrichment) {
        return reading(tune, noData, enrichment, tune.measured);
    }

    /**
     * The same with the big number as {@code shown}: [tag:ve_readout_smoothing] the card's calmed value, in the units of
     * the reading; whether there is a reading, and its unit, come from the reading itself.
     */
    static VeStatusStrip.Reading reading(VeAutotune tune, boolean noData, VeEnrichment enrichment, double shown) {
        if (noData || !(tune.measured > 0)) {
            return VeStatusStrip.Reading.NONE;
        }
        boolean afr = tune.measured > 3;
        String format = afr ? "%.1f" : "%.2f";
        String unit = afr ? "AFR" : "λ";
        String now = String.format(Locale.ROOT, format, (shown > 3) == afr ? shown : tune.measured);
        if (!(tune.desired > 0)) {
            return new VeStatusStrip.Reading(unit, now, "");
        }
        String target = String.format(Locale.ROOT, format, tune.desired);
        if (!enrichment.shown()) {
            return new VeStatusStrip.Reading(unit, now, target);
        }
        return new VeStatusStrip.Reading(unit, now,
            String.format(Locale.ROOT, format, enrichment.effective(Double.parseDouble(target))),
            enrichment.origin(target), enrichment.originShort(target));
    }

    /** The checklist before a session: each item says what is fine or what to do. */
    List<VeIntroCard.Item> checklist() {
        List<VeIntroCard.Item> items = new ArrayList<>();
        boolean linked = !previews.isEmpty() && linkProblem == null;
        items.add(linked ? new VeIntroCard.Item(true, "ECU connected, and it runs the working tune.")
            : new VeIntroCard.Item(false, previews.isEmpty() ? status.getText() : linkProblem));
        boolean data = linked && !latest.isEmpty();
        VeFilterRow coolant = null;
        for (VeFilterRow check : checks) {
            if (check.limit != null && "Coolant".equals(VeFilterRow.plainName(check.rule))) {
                coolant = check;
            }
        }
        if (coolant != null) {
            double now = latest.getOrDefault(coolant.rule.getOutputChannel(), Double.NaN);
            items.add(!data || !Double.isFinite(now) ? new VeIntroCard.Item(false, "Engine warm: no coolant reading yet.")
                : coolant.passes(latest) ? new VeIntroCard.Item(true, "Engine warm (coolant " + VeFilterRow.number(now)
                + " " + coolant.unit.getText() + ").")
                : new VeIntroCard.Item(false, "Warm the engine up: " + coolant.blockedText() + "."));
        }
        // [tag:ve_not_learned_note] A table that cannot be learned waits for no wideband, and may have none.
        boolean some = previews.stream().anyMatch(p -> p.tune.stopMessage() == null);
        List<String> ready = new ArrayList<>();
        List<String> notReady = new ArrayList<>();
        for (int t = 0; t < previews.size(); t++) {
            VeAutotune tune = previews.get(t).tune;
            if (some && tune.stopMessage() != null) {
                continue;
            }
            boolean reads = data && engine != null && engine.liveWideband[t] == null && tune.measured > 0;
            (reads ? ready : notReady).add(VeTableView.cylinderName(tune.ve.title));
        }
        items.add(!data ? new VeIntroCard.Item(false, "Widebands: no live data yet.")
            : notReady.isEmpty() ? new VeIntroCard.Item(true, ready.size() < previews.size() ? "Wideband ready: "
            + String.join(", ", ready) + "." : previews.size() == 2 ? "Both widebands read." : "The wideband reads.")
            : new VeIntroCard.Item(false, "Wideband not ready: " + String.join(", ", notReady)
            + ". Wait for it to warm up, or check the sensor."));
        boolean readings = data && Double.isFinite(latest.getOrDefault("RPMValue", Double.NaN))
            && Double.isFinite(latest.getOrDefault("TPSValue", Double.NaN));
        items.add(readings ? new VeIntroCard.Item(true, "RPM and throttle readings are there.")
            : new VeIntroCard.Item(false, data ? "No RPM or throttle reading: check those sensors."
            : "RPM and throttle: no live data yet."));
        if (context.tuneWriteSettings.isManual()) {
            items.add(VeIntroCard.Item.setting("Needs you: " + VeApplySequence.MANUAL + ", then start."));
        }
        if (closedLoopDuringWrites()) {
            items.add(VeIntroCard.Item.setting(VeStartLines.CLOSED_LOOP_ITEM));
        }
        String blocked = null;
        for (VeFilterRow check : checks) {
            if (blocked == null && !check.passes(latest)) {
                blocked = check.blockedText();
            }
        }
        items.add(data && blocked == null ? new VeIntroCard.Item(true, "Sample filters pass.")
            : new VeIntroCard.Item(false, !data ? "Sample filters: no live data yet."
            : "Sample filters block now: " + blocked + "."));
        return items;
    }

    /**
     * The session's counts per cylinder and whether the VE still needs a Burn; at most twice a second.
     * @param now count at once, as after a write or a reset
     */
    void showSession(boolean now) {
        showBurn();
        long millis = System.currentTimeMillis();
        List<Object> state = sessionState();
        // The cockpit's counts follow the box at once (sessionText counts them); [tag:ve_changed_count] counts in
        // running text change at most once a second.
        String text = sessionText();
        if (!now && state.equals(sessionShownFor) && millis - sessionCountsAt < SESSION_COUNTS_MILLIS) {
            return;
        }
        sessionCountsAt = millis;
        sessionShownFor = state;
        if (!text.equals(sessionLine.getText())) {
            sessionLine.setText(text);
        }
        showSessionArea();
    }

    /**
     * [tag:ve_fixed_status_height] Lines kept for live tuning's state and the cells' state: the result or the live
     * line with its keep-armed sentence, and the counts.
     */
    static final int SESSION_LINES = 2;

    /** The session line's counts change at most this often while nothing else it shows changes. */
    static final long SESSION_COUNTS_MILLIS = 1000;

    /**
     * What the session line depends on besides the counts of a running collection: start, stop, a confirmed write,
     * Undo, Restore, reset, Burn, the connection, the table shown and the result card. A change shows at once.
     */
    private List<Object> sessionState() {
        return Arrays.asList(writer, writer == null ? null : writer.active(), writer == null ? null : writer.state(),
            writer == null ? 0 : writer.session.writes, linkProblem, unburned(), previewed, collect.isSelected(),
            sequence == null ? null : sequence.phase(), baseline, burnedVe, engine, tableView.shown(), resultShows(),
            // The Burn advice follows the record, which a move's end changes after its phase ([tag:ve_trim_move]).
            storedDebt == null ? null : storedDebt.moving, storedDebt == null ? null : storedDebt.saved);
    }

    String sessionText() {
        if (previews.isEmpty()) {
            cellCounts = null;
            lookCounts = null;
            jointCounts = null;
            return " ";
        }
        boolean any = false;
        int[][] counted = new int[previews.size()][3];
        int[][] looks = new int[previews.size()][VeCellNeed.Look.values().length];
        int[] wouldChange = new int[previews.size()];
        Cells source = new Cells();
        VeTableCells table = tableView.cells();
        VeJointNeed.Counts joint = tableView.joint == null ? null : new VeJointNeed.Counts(table.tables[0].rows,
            table.tables[0].cols);
        for (int t = 0; t < previews.size(); t++) {
            VeAutotune tune = previews.get(t).tune;
            int session = sessionIndex(tune);
            for (int row = 0; row < tune.ve.y.length; row++) {
                for (int col = 0; col < tune.ve.x.length; col++) {
                    // The proposal the cell box shows, so that the counts never lag it.
                    VeCellProposal cell = source.proposal(t, row, col);
                    VeCellNeed.Look look = table.need(t, row, col, cell).look;
                    looks[t][look.ordinal()]++;
                    if (joint != null) {
                        joint.add(t, row, col, look, VeTableCells.error(tune, row, col, cell));
                    }
                    boolean changes = cell.status == VeCellProposal.Status.UPDATED
                        || cell.status == VeCellProposal.Status.LIMITED;
                    boolean low = cell.status == VeCellProposal.Status.LOW_DATA;
                    if (session < 0 && changes) {
                        wouldChange[t]++;
                    }
                    // A cell with hardly any data is no data yet, as the table lists it; one held for reversion has it.
                    any |= session >= 0 && Math.abs(writer.session.fuelChange(session, row, col)) > 1e-9 || changes
                        || cell.status == VeCellProposal.Status.SESSION_LIMIT || look == VeCellNeed.Look.DONE
                        || (low || cell.status == VeCellProposal.Status.REVERSION_HELD)
                        && look != VeCellNeed.Look.NO_DATA;
                    counted[t][0] += cell.status == VeCellProposal.Status.WITHIN_DEADBAND ? 1 : 0;
                    // [tag:ve_fill_mark] A removal the session refuses changes nothing.
                    counted[t][1] += VeCockpit.changes(cell) && !VeTableCells.removalRefused(source, t, cell) ? 1 : 0;
                    counted[t][2] += low ? 1 : 0;
                }
            }
            if (session >= 0) {
                wouldChange[t] = -1;
            }
        }
        cellCounts = counted;
        lookCounts = looks;
        jointCounts = joint == null ? null : joint.looks;
        boolean stopped = writer != null && !writer.active();
        String text = stopped && resultShows() ? "" : any ? cellsText(stopped, wouldChange, alone()) : "No data yet.";
        // Once live tuning stopped, its own line says it, with Restore as the other way.
        if (burnRefused() && unburned() && !stopped) {
            // [tag:ve_burn] A half-done move is finished first; otherwise the not-burned line above says it.
            text += (text.isEmpty() ? "" : "    ") + burnAdvice() + ".";
        }
        return text.isEmpty() ? " " : text;
    }

    /**
     * [tag:ve_cell_need] "Front: 40 done, 0 still off, 28 ride more.": the last counts, in the To do view's words. A
     * table that shows alone is left out, because the cockpit counts it; with both shown the cockpit has their sum, or
     * each cell once where one table stands for both ([tag:ve_joint_table]), and this line each cylinder's own. So each
     * number shows once.
     * @param stopped     as after Stop: with the cells that have no data yet, as the result card has them
     * @param wouldChange per table: the cells Apply would change, said of every table; negative or null in a session
     * @param alone       the table that shows alone; negative where both or the joint one show, and for the longest text
     */
    private String cellsText(boolean stopped, @Nullable int[] wouldChange, int alone) {
        List<String> parts = new ArrayList<>();
        for (int t = 0; lookCounts != null && t < lookCounts.length; t++) {
            List<String> counts = new ArrayList<>();
            if (wouldChange != null && wouldChange[t] >= 0) {
                counts.add(wouldChange[t] + " would change");
            }
            if (t != alone) {
                counts.addAll(countTexts(lookCounts[t], stopped));
            }
            if (!counts.isEmpty()) {
                parts.add(VeTableView.cylinderName(previews.get(t).tune.ve.title) + ": " + String.join(", ", counts));
            }
        }
        return parts.isEmpty() ? "" : (stopped ? NOW : "") + String.join("; ", parts) + ".";
    }

    /** "40 done", "0 still off", ...: the cells per {@link VeCellNeed.Look}, by its ordinal. */
    private static List<String> countTexts(int[] cells, boolean withoutDataToo) {
        List<String> texts = new ArrayList<>();
        for (VeCellNeed.Look look : VeCellNeed.COUNTED) {
            if (withoutDataToo || look != VeCellNeed.Look.NO_DATA) {
                texts.add(cells[look.ordinal()] + " " + look.label.toLowerCase(Locale.ROOT));
            }
        }
        return texts;
    }

    /** The table that shows alone, or -1. */
    private int alone() {
        List<VeCellGrid> shown = tableView.shownGrids();
        return shown.size() == 1 ? shown.get(0).index : -1;
    }

    /** [tag:ve_changed_count] Before the cells' state after Stop, below the session's result. */
    static final String NOW = "Now: ";
    /** [tag:ve_changed_count] Before the session's result after it ended. */
    static final String THIS_SESSION = "This session: ";

    /**
     * The working VE differs from the one burned last. [tag:ve_burn] After a Burn also where only the ECU's VE does: an
     * Undo that Manual write mode holds back, or that has not reached the ECU yet.
     */
    private boolean unburned() {
        byte[][] working = veBytes(context.getCurrentConfigurationImage());
        if (burnedVe == null || working == null) {
            return false;
        }
        if (!Arrays.deepEquals(working, burnedVe)) {
            return true;
        }
        if (!burnSeen) {
            return false;
        }
        lookAtRam();
        return notBurned(lastRam) || notBurned(replacedWrite);
    }

    private boolean notBurned(@Nullable ConfigurationImage image) {
        byte[][] ve = veBytes(image);
        return ve != null && !Arrays.deepEquals(ve, burnedVe);
    }

    private void lookAtRam() {
        ConfigurationImage ram = ecu.ram();
        if (ram != null) {
            lastRam = ram;
            if (replacedOn != ecu.connection()) {
                // Read anew on another connection.
                replacedWrite = null;
            }
        }
    }

    /**
     * [tag:ve_burn] The working tune changes from outside while a live write is on its way. The link's thread takes its
     * jobs in order: once it is past this one, the write was answered, or never sent, and the console's copy of the RAM
     * tells what the ECU runs. Where the link went meanwhile nothing tells until it is back.
     */
    private void writeReplaced() {
        if (!burnSeen || writer == null || !writer.inFlight() || restoring()) {
            return;
        }
        ConfigurationImage write = baseline;
        Object link = ecu.connection();
        replacedWrite = write;
        replacedOn = link;
        context.getLinkManager().submit(() -> SwingUtilities.invokeLater(() -> {
            if (replacedWrite == write && link != null && link == ecu.connection()) {
                replacedWrite = null;
            }
        }));
    }

    /** Everything an expert may want to know, for the Details window. */
    String detailsText() {
        StringBuilder text = new StringBuilder();
        text.append("Messages\n");
        if (unburnedCells > 0) {
            text.append("  ").append(burnState.getText()).append('\n').append("  ").append(unburnedAdvice()).append('\n');
        }
        for (JLabel label : new JLabel[]{liveState, trimClearState, applyState, dataState, noteState, closedLoopNote,
                slowState, copyState}) {
            String plain = VeMessageArea.plain(label.getText());
            if (!plain.isEmpty()) {
                text.append("  ").append(plain).append('\n');
            }
        }
        if (writer != null) {
            int writes = writer.session.writes;
            text.append("  Live tuning wrote ").append(writes).append(writes == 1 ? " time" : " times")
                .append(" this session\n");
        }
        if (!previews.isEmpty()) {
            text.append("\nFuel for temperature\n  ").append(latest.isEmpty() ? "No live data yet."
                : shownEnrichment.details()).append('\n');
        }
        text.append(trimClearDetails());
        text.append("\nStatus\n");
        for (int t = 0; t < previews.size(); t++) {
            VeStatus.Line line = previews.get(t).onTarget.shown();
            String name = VeTableView.cylinderName(previews.get(t).tune.ve.title);
            // A detail is a sentence of its own; the short line follows the level after a comma.
            text.append("  ").append(name).append(": ").append(line == null ? "" : line.detail == null
                ? line.level.spoken + ", " + line.text : line.level.spoken + ". " + line.detail).append('\n');
            text.append("  ").append(name).append(" readings: ")
                .append(VeMessageArea.plain(previews.get(t).readings.getText())).append('\n');
        }
        if (previews.isEmpty()) {
            text.append("  ").append(status.getText()).append('\n');
        }
        text.append("\n").append(VeMessageArea.plain(builtIn.getText().replace("<br>", "\n  "))).append('\n');
        text.append("\nData per table\n");
        for (Preview preview : previews) {
            VeAutotune tune = preview.tune;
            int cells = 0;
            double seconds = 0;
            for (int row = 0; row < tune.ve.y.length; row++) {
                for (int col = 0; col < tune.ve.x.length; col++) {
                    double s = tune.seconds(row, col);
                    if (s > 0) {
                        cells++;
                        seconds += s;
                    }
                }
            }
            text.append(String.format(Locale.ROOT, "  %s: %d cells with data, %.1f s of steady data in all\n",
                tune.ve.title, cells, seconds));
            if (tune.reversionLearnedSeconds > 0) {
                // [tag:ve_reversion_adds_fuel] Why a high-load area may turn rich at low RPM.
                text.append(String.format(Locale.ROOT, "  %s: %.1f s of lean readings "
                    + VeLimits.warningFrom(tune.warningLoad(limits)).replace("%", "%%") + " looked like exhaust reversion and were learned all the same, so they can add fuel there\n",
                    tune.ve.title, tune.reversionLearnedSeconds));
            }
            String fed = flaggedFuelDetails(tune);
            if (fed != null) {
                text.append(fed).append('\n');
            }
            String looked = reversionLookDetails(tune);
            if (looked != null) {
                text.append(looked).append('\n');
            }
            // [tag:ve_range_edge] Cells further off than one reading measures, and how far at least.
            String far = VeTableCells.farOffDetails(new Cells(), previews.indexOf(preview));
            if (far != null) {
                text.append(far).append('\n');
            }
        }
        if (clearedField != null) {
            text.append("\nSetting whose change cleared the data last\n  ").append(clearedField).append('\n');
        }
        text.append("\nChannels used\n  ").append(String.join(", ", channels)).append('\n');
        if (ini != null && !ini.getVeAnalyzeOptions().isEmpty()) {
            text.append("\nINI options\n  ").append(String.join(", ", ini.getVeAnalyzeOptions())).append('\n');
        }
        return text.toString();
    }

    /**
     * [tag:ve_flagged_fuel_excess] The Details line for the cells that hold fuel added where readings looked like
     * exhaust reversion, and the largest such share; null when none does.
     */
    @Nullable
    static String flaggedFuelDetails(VeAutotune tune) {
        List<String> cells = new ArrayList<>();
        double largest = 1;
        String unit = tune.loadUnit.isEmpty() ? "" : " " + tune.loadUnit;
        double grid = tune.grid();
        for (int row = 0; row < tune.ve.y.length; row++) {
            for (int col = 0; col < tune.ve.x.length; col++) {
                double ratio = tune.flaggedFuel(row, col);
                // Listed only where that fuel is more than one grid step of the table's VE now.
                double fuel = tune.ve.values[row][col] * (1 - 1 / ratio);
                if (ratio > 1 && fuel > grid + 1e-9) {
                    cells.add(VeLimits.number(tune.ve.y[row], tune.ve.yRatio) + unit + " "
                        + VeLimits.number(tune.ve.x[col]) + " RPM");
                    largest = Math.max(largest, ratio);
                }
            }
        }
        if (cells.isEmpty()) {
            return null;
        }
        return String.format(Locale.ROOT, "  %s: fuel added where readings looked like exhaust reversion in %s "
            + "(largest +%.1f %%) keeps fuel in the cells next to it as far as it explains a rich reading there",
            tune.ve.title, String.join(", ", cells), (largest - 1) * 100);
    }

    /**
     * [tag:ve_reversion_below_warning_rows] The Details line for the cells of which at least
     * {@link VeAutotune#FLAGGED_NOTE_SHARE} of the readings looked like exhaust reversion and were learned all the
     * same, each with that share; null when none is.
     */
    @Nullable
    static String reversionLookDetails(VeAutotune tune) {
        List<String> cells = new ArrayList<>();
        String unit = tune.loadUnit.isEmpty() ? "" : " " + tune.loadUnit;
        for (int row = 0; row < tune.ve.y.length; row++) {
            for (int col = 0; col < tune.ve.x.length; col++) {
                double share = tune.flaggedShare(row, col);
                if (share >= VeAutotune.FLAGGED_NOTE_SHARE) {
                    cells.add(Math.round(share * 100) + " % of the readings of "
                        + VeLimits.number(tune.ve.y[row], tune.ve.yRatio) + unit + " "
                        + VeLimits.number(tune.ve.x[col]) + " RPM");
                }
            }
        }
        if (cells.isEmpty()) {
            return null;
        }
        return "  " + tune.ve.title + ": " + String.join(", ", cells) + " look like exhaust reversion; fuel added "
            + "there may be too much";
    }

    /** Called by the refresh timer; tests call it with their own clock. */
    void tickLive(double now) {
        restartSeen();
        reconnected();
        startAfterLoad();
        freeLostBurn();
        if (!burnDue && burnWaits == null) {
            // The Burn that waited was dropped: the next one waits anew.
            burnWaitsSince = Double.NaN;
        }
        burnAfterOther();
        if (writer == null) {
            // [tag:ve_burn] Another tune took the session's place: nothing of it is left to burn.
            burnDue = false;
            clearSave.tick();
            showTrimClear(now);
            showBurn();
            marksTick();
            return;
        }
        if (writer.active()) {
            // A wideband that does not read makes only its cylinder wait: nothing is learned from it, and its table is
            // written again the moment it reads.
            if (trimsCounted() && VeLtftTrims.load(latest, trims) == VeLtftTrims.Load.PENDING) {
                // The ECU loads its stored trims now: a trim read before may be overwritten at any moment. They are
                // read as soon as that is over.
                feedTrims(null, now);
                runReadDue = true;
                loadedReadDue = true;
            }
            // On a new link whose frames say that the ECU restarted: it loads its stored trims, or could not, and
            // nothing compared them. A link that was only lost is no restart: before its first frame nothing is known,
            // and a load may have failed long before, where the uptime went on.
            trimsReturned |= liveTrimCheck && !loadNotReported() && trimsLanding()
                && !(VeAutotuneFrame.value(loadFrame, VeLtftTrims.UPTIME) >= uptimeBefore);
        }
        boolean wasActive = writer.active();
        String lost = wasActive ? lostWithRestart() : null;
        int writes = writer.session.writes;
        boolean restoring = writer.state() == VeLiveWriter.State.RESTORING;
        List<VeAutotune> written = writer.session.tunes;
        Double[][][] beforeTick = cellValues(written);
        // Frames that arrived before the ECU's RAM was read are handed over first: they may be older than a write it
        // now holds.
        if (writer.active() || !tuneUnread()) {
            // [tag:ve_trim_load] Fuel is only added until the stored trims were read after their load, until the engine
            // has run where the load timed out, unless they show, and while a check of an owed move may clear them.
            writer.session.waitsForRun(writer.active()
                && (trimsLanding() || loadedReadDue || debtCheck != null && debtCheck.busy()));
            // [tag:ve_burn] Once stopped, whether the ECU took the last write shows only when its tune is read.
            boolean debtVeHeld = debtVeHolds();
            writer.tick(now, () -> {
                if (!queue.isEmpty()) {
                    drainFrames();
                }
                return newestFrame;
            }, engine == null ? writer.everyTable(Double.NaN) : engine.judgedTimes(), liveHold(now));
            if (debtVeHeld) {
                // Nothing but this tick can have changed the VE since: live tuning's own write.
                debtVeNow = veBytes(ecu.working());
            }
        }
        // [tag:ve_trim_floor] After the writes of this tick, so that a read never goes out ahead of one, and a read
        // already on the link gives way to an upload that waits.
        boolean uploadWaits = uploadWaitsNow();
        liveUploadWaits = uploadWaits;
        if (writer.active()) {
            readTrimsLive(now, uploadWaits);
        }
        tickTrimClear(now, uploadWaits);
        clearSave.tick();
        showTrimClear(now);
        if (restoring && writer.state() == VeLiveWriter.State.RESTORED) {
            // [tag:ve_flagged_fuel_excess] Tables read again since Start take the record of Start back too.
            carryFlaggedFuel(writer.session.tunes);
        }
        if (writer.session.writes != writes || restoring && writer.state() == VeLiveWriter.State.RESTORED) {
            liveWrote(veBytes(ecu.ram()));
        }
        if (writer.session.writes != writes) {
            // [tag:ve_cell_marks] Live tuning's own write landed: its cells are touched with their new values.
            markWritten(written, beforeTick);
        }
        boolean endedItself = wasActive && !writer.active();
        if (endedItself) {
            if (lost != null) {
                // Tuning took the restarted ECU's tune before this look at it: nobody edited or undid anything.
                endedByRestart = true;
                writer.stop(lost);
            } else if (writer.session.holdsStart(ecu.working())) {
                // [tag:ve_changed_count] Undo brought the starting VE back: the result is said again from what the
                // tables hold once they are read again (liveText), as after Stop, so it never says "1 cell changed"
                // beside "Nothing was changed.".
                stopWhy = writer.message();
                stopNamesSession = false;
                stopRestorable = true;
                stopText = stoppedText();
                writer.stop(stopText);
            } else {
                writer.stop(writer.message() + " " + summary(true));
            }
            storeWritten();
        }
        if (restoring && !writer.inFlight() && writer.state() != VeLiveWriter.State.RESTORED) {
            // [tag:ve_burn] The ECU never took Restore's write: there is nothing of it to burn.
            burnDue = false;
            restoreRecord = null;
            if (Objects.equals(liveNote, restoreNote)) {
                liveNote = null;
            }
        }
        burnWhenTaken();
        showLive();
        updateButtons();
        updateApply();
        showSession(false);
        marksTick();
        if (endedItself) {
            // [tag:ve_cell_marks] As on Stop: the marks the session's end dropped are saved at once, here and once more
            // after the tables were read again (refresh), where an Undo drops them.
            marksFlushPending = true;
            flushMarks();
        }
    }

    /** [tag:ve_cell_marks] Live tuning ended by itself: the next refresh saves the marks at once. */
    private boolean marksFlushPending;

    /** [tag:ve_cell_marks] Every cell's VE of these tables, as they hold it now. */
    private static Double[][][] cellValues(List<VeAutotune> tunes) {
        Double[][][] values = new Double[tunes.size()][][];
        for (int t = 0; t < tunes.size(); t++) {
            Double[][] table = tunes.get(t).ve.values;
            values[t] = new Double[table.length][];
            for (int row = 0; row < table.length; row++) {
                values[t][row] = table[row].clone();
            }
        }
        return values;
    }

    /** [tag:ve_cell_marks] The cells of {@code tunes} that differ from {@code before} were written by live tuning. */
    private void markWritten(List<VeAutotune> tunes, Double[][][] before) {
        long millis = marksClock.getAsLong();
        for (int t = 0; t < tunes.size() && t < before.length; t++) {
            VeAutotune tune = tunes.get(t);
            for (int row = 0; row < tune.ve.values.length && row < before[t].length; row++) {
                for (int col = 0; col < tune.ve.values[row].length && col < before[t][row].length; col++) {
                    if (!tune.ve.values[row][col].equals(before[t][row][col])) {
                        marks.wrote(tune.ve.field.getName(), row, col, tune.ve.values[row][col], millis);
                    }
                }
            }
        }
    }

    /**
     * [tag:ve_cell_marks] The marks of the ECU the tables come from: an ECU of another identity puts the marks of the
     * one before away first.
     */
    private void useMarks(List<VeAutotune> tunes) {
        String ecu = VeCellMemory.identity(ini, baseline);
        long millis = marksClock.getAsLong();
        if (!ecu.equals(marks.ecu())) {
            flushMarks();
        }
        for (VeAutotune tune : tunes) {
            marks.use(ecu, tune.ve.field.getName(), doubles(tune.ve.x), doubles(tune.ve.y), millis);
        }
    }

    private static double[] doubles(Double[] values) {
        double[] result = new double[values.length];
        for (int i = 0; i < values.length; i++) {
            result[i] = values[i];
        }
        return result;
    }

    /**
     * [tag:ve_cell_marks] Apply is about to write this plan from {@code image}: a cell that then holds the planned value
     * is VE Autotune's write.
     */
    private void expectMarks(VeApplyPlan plan, ConfigurationImage image) {
        ConfigurationImage after = image.clone();
        plan.write(after);
        for (VeApplyPlan.Table table : plan.tables) {
            Double[][] before = com.opensr5.ConfigurationImageGetterSetter.getArrayValues(table.tune.ve.field, image);
            Double[][] now = com.opensr5.ConfigurationImageGetterSetter.getArrayValues(table.tune.ve.field, after);
            for (int row = 0; row < now.length; row++) {
                for (int col = 0; col < now[row].length; col++) {
                    if (!now[row][col].equals(before[row][col])) {
                        marks.expect(table.tune.ve.field.getName(), row, col, now[row][col]);
                    }
                }
            }
        }
    }

    /**
     * [tag:ve_cell_marks] Checks every cell's mark against its VE now, and saves the marks at most every
     * {@link VeCellMemory#SAVE_MILLIS} when one was added or dropped. Display only: it reads the tables and changes
     * nothing they learn or propose.
     */
    void marksTick() {
        if (previews.isEmpty()) {
            return;
        }
        long millis = marksClock.getAsLong();
        for (Preview preview : previews) {
            VeAutotune tune = preview.tune;
            String field = tune.ve.field.getName();
            for (int row = 0; row < tune.ve.y.length; row++) {
                for (int col = 0; col < tune.ve.x.length; col++) {
                    marks.check(field, row, col, tune.ve.values[row][col], millis);
                }
            }
        }
        if (marks.save(millis, false)) {
            saveSettings.run();
        }
    }

    /**
     * [tag:ve_cell_marks] Saves the marks now when one was added or dropped: on Stop, Clear marks, close and before
     * another ECU.
     */
    private void flushMarks() {
        if (marks.save(marksClock.getAsLong(), true)) {
            saveSettings.run();
        }
    }

    /**
     * [tag:ve_keep_armed] The status line's sentence while live tuning keeps the ECU's suspend. It says the corrections
     * stay off only with evidence: the ECU took a write that touched the rear table within the last 20 s, or says
     * itself that it suspends. Without, it says how long live tuning has not reached the ECU there.
     * @param off what the tune's setting turns off in this tune
     * @param tuningNow the ECU's {@code isTuningNow} where it reports it, else null
     * @param sinceTook seconds since the newest write to the rear table the ECU took went out
     *                  ({@link VeKeepArmed#tookAt}); NaN for none
     * @param sinceStart seconds since the session started; NaN before it
     * @param linkLost [tag:ve_keep_armed_after_stop] the link is lost, or no fresh live data shows the engine running
     *                 or stopped: nothing can be sent
     * @param engineStopped fresh live data shows the engine stopped: nothing is sent, on purpose
     */
    static String keptOffLine(VeLiveWindow.Suspended off, @Nullable Double tuningNow, double sinceTook,
                              double sinceStart, boolean linkLost, boolean engineStopped) {
        if (off.none()) {
            return "";
        }
        boolean took = sinceTook <= VeKeepArmed.SUSPEND_SECONDS;
        if (linkLost || engineStopped) {
            // [tag:ve_keep_armed_after_stop] The suspend ends about 20 s after the last write whatever Stop does: no
            // promise about Stop. Off for now while there is evidence; then a lost link says it has not reached the
            // ECU, and a stopped engine, to which nothing is sent on purpose, says nothing.
            if (tuningNow != null && !(tuningNow < 0.5) || took && tuningNow == null) {
                return VeLiveWindow.offForNow(off);
            }
            if (took) {
                return sinceTook >= NOT_SUSPENDED_AFTER_SECONDS ? NOT_SUSPENDED : "";
            }
            if (engineStopped || Double.isNaN(sinceTook) && !(sinceStart >= NOT_SUSPENDED_AFTER_SECONDS)) {
                return "";
            }
            return VeLiveWindow.notReached(off, sinceTook);
        }
        if (tuningNow != null) {
            if (!(tuningNow < 0.5)) {
                return VeLiveWindow.keptOffShort(off);
            }
            if (took) {
                return sinceTook >= NOT_SUSPENDED_AFTER_SECONDS ? NOT_SUSPENDED : "";
            }
        }
        if (took) {
            return VeLiveWindow.keptOffShort(off);
        }
        if (Double.isNaN(sinceTook) && !(sinceStart >= NOT_SUSPENDED_AFTER_SECONDS)) {
            // The first keep-armed write goes out at Start: its answer is a moment away.
            return "";
        }
        return VeLiveWindow.notReached(off, sinceTook);
    }

    /** [tag:ve_keep_armed] After the ECU took a keep-armed write it reports the suspend within this long. */
    static final double NOT_SUSPENDED_AFTER_SECONDS = 3;
    static final String NOT_SUSPENDED = "The ECU says its corrections are not paused, even though live tuning keeps "
        + "sending it the rear VE table.";

    /**
     * Live tuning's state, and once it stopped what an unfinished move of the trims asks before a Burn.
     * @param changedToo [tag:ve_changed_count] with the count of the changed cells while live tuning writes, for
     *                   Details; under the tables it stays out: the Rear and Front buttons have it
     */
    private String liveText(boolean changedToo) {
        StringBuilder text = new StringBuilder();
        // Fuel only added for lack of trims comes first, ahead of the counts.
        String unread = writer.active() ? trimsUnread(writer.session, liveTrimFailed) : null;
        if (unread != null) {
            text.append(unread);
        }
        VeLiveWriter.State state = writer.state();
        String message = writer.message();
        if (state == VeLiveWriter.State.STOPPED && message.equals(stopText)) {
            // [tag:ve_changed_count] A write on its way at Stop counts once the ECU took it, here as in the key-off
            // sentence.
            message = stoppedText();
        }
        // A write on its way (UPLOADING) keeps the sentence of RUNNING.
        if (changedToo || state != VeLiveWriter.State.RUNNING && state != VeLiveWriter.State.UPLOADING) {
            sentence(text, message);
        }
        if (!writer.active() && oldTune() && !OLD_TUNE.equals(liveNote)) {
            sentence(text, endedByRestart ? RECONNECT_FIRST : OLD_TUNE);
        }
        // [tag:ve_burn] A half-done move is finished first; otherwise the not-burned line above says it.
        boolean unburned = burnRefused() && state != VeLiveWriter.State.RESTORING && unburned();
        if (!writer.active() && unburned) {
            // Where Start made the half-done move, the starting VE holds its trims as well: Restore is no way around it.
            // One made since ends with Restore ([tag:ve_restore_after_move]).
            String advice = burnAdvice();
            text.append(' ').append(advice).append(state == VeLiveWriter.State.RESTORED || liveTrimFreeVe != null
                ? "." : ", or Restore starting VE.");
        }
        String keyCycle = unburned ? keyCycle() : null;
        if (keyCycle != null) {
            text.append(' ').append(keyCycle);
        }
        VeKeepArmed keep = writer.keepArmed();
        // [tag:ve_keep_armed] With the tune's setting on, every session keeps the suspend armed (see VeLiveWindow.text):
        // what it turns off has no other sentence.
        if (keptArmed()) {
            // [tag:ve_keep_armed] Where the ECU reports it, its own word: suspended, or not although it took a write.
            Double reported = tuningNowReported() ? latest.get(TUNING_NOW) : null;
            // Without fresh live data that shows the engine running or stopped nothing is sent, as on a lost link.
            String line = keptOffLine(suspended(), reported, now() - keep.tookAt(), now() - keep.firstTick(),
                ecu.connection() == null || !engineRunning() && !engineStopped(), engineStopped());
            sentence(text, line);
        } else if (!writer.active() && keep != null && keepsArmed()) {
            // [tag:ve_keep_armed_after_stop] The sentence names the tool's last write that changed the rear table: a
            // Restore the ECU took starts the ECU's 20 s anew; else Stop, where the ECU took a rear-table write in the
            // 20 s before it. A restart of the ECU ended the session and its suspend.
            String back = writer.state() == VeLiveWriter.State.RESTORED && keep.restoreTouchedRear()
                ? VeLiveWindow.comeBackAfterRestore(suspended())
                : !endedByRestart && keep.endedAt() - keep.tookAt() <= VeKeepArmed.SUSPEND_SECONDS
                ? VeLiveWindow.comeBack(suspended()) : "";
            if (!back.isEmpty()) {
                text.append(' ').append(back);
            }
        }
        return text.toString();
    }

    private static void sentence(StringBuilder text, String sentence) {
        text.append(text.length() == 0 || sentence.isEmpty() ? "" : " ").append(sentence);
    }

    /**
     * What switching the ignition off before Burn does: the ECU then runs the VE its flash holds ({@link #burnedVe}),
     * so every cell whose working VE differs from it changes back, whichever session or move changed it. Null when
     * none differs.
     */
    @Nullable
    private String keyCycle() {
        double[] change = unburnedChange();
        return change == null ? null : keyCycle((int) change[0], change[1], burnAdvice().endsWith(BURN_BEFORE_OFF),
            !burnSeen);
    }

    /**
     * The cells whose VE in the ECU differs from the burned one, and the largest fuel added over it as a fraction; null
     * when that cannot be told. A live write still on its way counts once the ECU took it, but after a Burn
     * ([tag:ve_burn]) at once where nothing else is unburned: the ECU may hold it already, the flash does not. The same
     * for what only the ECU still runs ({@link #unburned}).
     */
    @Nullable
    private double[] unburnedChange() {
        ConfigurationImage working = ecu.working();
        if (burnedVe == null || working == null || burnedVe.length != previews.size()) {
            return null;
        }
        ConfigurationImage sent = working;
        if (writer != null) {
            // [tag:ve_changed_count] What the ECU holds: a live write still on its way counts once the ECU took it,
            // as the tables and the live line count it.
            byte[][] bytes = writer.session.veBytes(working);
            if (bytes != null) {
                working = working.clone();
                writer.session.restore(working, writer.withoutFlight(bytes));
            }
        }
        double[] change = changeFromBurned(working);
        if (burnSeen) {
            lookAtRam();
            for (ConfigurationImage image : new ConfigurationImage[]{sent, lastRam, replacedWrite}) {
                if (change != null && change[0] == 0 && image != null) {
                    change = changeFromBurned(image);
                }
            }
        }
        return change;
    }

    /** The cells of this tune whose VE differs from the burned one, and the largest fuel added, as above. */
    @Nullable
    private double[] changeFromBurned(ConfigurationImage working) {
        return changeFrom(burnedVe, working);
    }

    /** The same from any VE; null where it is not known or does not fit the tables. */
    @Nullable
    private double[] changeFrom(@Nullable byte[][] ve, ConfigurationImage working) {
        if (ve == null || ve.length != previews.size()) {
            return null;
        }
        ConfigurationImage from = working.clone();
        int cells = 0;
        double added = 0;
        for (int i = 0; i < previews.size(); i++) {
            com.opensr5.ini.field.ArrayIniField field = previews.get(i).tune.ve.field;
            if (ve[i] == null || working.getSize() < field.getOffset() + ve[i].length) {
                return null;
            }
            System.arraycopy(ve[i], 0, from.getContent(), field.getOffset(), ve[i].length);
            Double[][] now = com.opensr5.ConfigurationImageGetterSetter.getArrayValues(field, working);
            Double[][] then = com.opensr5.ConfigurationImageGetterSetter.getArrayValues(field, from);
            for (int row = 0; row < now.length; row++) {
                for (int col = 0; col < now[row].length; col++) {
                    if (Math.abs(now[row][col] - then[row][col]) > 1e-9) {
                        cells++;
                        if (then[row][col] > 0) {
                            added = Math.max(added, now[row][col] / then[row][col] - 1);
                        }
                    }
                }
            }
        }
        return new double[]{cells, added};
    }

    /** {@link #keyCycle(int, double, boolean, boolean)} after a Burn seen on this connection, with no move owed. */
    @Nullable
    static String keyCycle(int cells, double added) {
        return keyCycle(cells, added, false, false);
    }

    /**
     * [tag:ve_changed_count] "Switching the ignition off before Burn puts the burned VE back in N cells (this and
     * earlier sessions), up to y % less fuel where fuel was added.": the cells counted differ
     * from the BURNED tune, not from Start, so the number is not the session line's "changed".
     * @param added the largest fuel added over the burned VE, as a fraction
     * @param moved the VE holds moved trims whose clear may be saved by itself: the cells get up to that much less
     *              only where it was
     * @param sinceConnect the burned VE is the one read when connecting, not one burned on this connection: older
     *                     changes that were never burned are undone too, and are not counted
     */
    @Nullable
    static String keyCycle(int cells, double added, boolean moved, boolean sinceConnect) {
        if (cells == 0) {
            return null;
        }
        double less = (1 - 1 / (1 + added)) * 100;
        String upTo = VeLimits.number(Math.round(less * 10) / 10.0);
        String noun = cells == 1 ? "cell" : "cells";
        if (moved) {
            return "Switching the ignition off before Burn brings back the old VE at " + cells + " " + noun
                + (less >= 0.05 ? "; where the ECU already saved the cleared trims, " + (cells == 1 ? "it gets" : "they "
                + "get") + " up to " + upTo + " % less fuel." : ".");
        }
        // Short: after Stop it shares the lines kept for live tuning's state ([tag:ve_fixed_status_height]).
        String text = sinceConnect
            ? "Switching the ignition off before Burn puts back the VE read at connect in " + cells + " " + noun
            + " (changed since the console connected)"
            : "Switching the ignition off before Burn puts the burned VE back in " + cells + " " + noun
            + " (this and earlier sessions)";
        text += less >= 0.05 ? ", up to " + upTo + " % less fuel where fuel was added" : "";
        return text + (sinceConnect ? ", and undoes any older unburned change." : ".");
    }

    /**
     * Why leaner writes wait for the trims, first in the session line ([tag:ve_trim_floor]); null while none does.
     * {@link #TRIMS_OTHER_LOAD} while a table takes no fuel out because its VE uses another load than the trims (VE
     * override) and the INI does not report the trim the ECU applies ([tag:ve_trim_other_load]); else per table whose
     * trims do not match its cells {@link #TRIMS_NO_FIT}, and for tables whose trims were not read for a while
     * {@link #TRIMS_UNREAD} when the read failed or came late, {@link #TRIMS_PUT_OFF} when reads were put off for
     * writes that add fuel. A table is named when not every table of the session is said.
     * @param failed the newest read failed or came too late to count
     */
    @Nullable
    static String trimsUnread(VeLiveSession session, boolean failed) {
        double longest = Double.NaN;
        List<String> unread = new ArrayList<>();
        List<String> noFit = new ArrayList<>();
        boolean otherLoad = false;
        int tables = 0;
        for (int t = 0; t < session.tunes.size(); t++) {
            if (!session.writable(t)) {
                continue;
            }
            tables++;
            String name = VeTableView.cylinderName(session.tunes.get(t).ve.title);
            if (session.trimsMismatch(t)) {
                noFit.add(name);
                continue;
            }
            if (session.otherLoadUncounted(t)) {
                otherLoad = true;
                continue;
            }
            double seconds = session.trimsUnreadSeconds(t);
            if (Double.isFinite(seconds)) {
                unread.add(name);
                if (!(seconds <= longest)) {
                    longest = seconds;
                }
            }
        }
        if (otherLoad) {
            return TRIMS_OTHER_LOAD;
        }
        if (unread.isEmpty() && noFit.isEmpty()) {
            return null;
        }
        List<String> parts = new ArrayList<>();
        if (!noFit.isEmpty()) {
            parts.add(String.format(Locale.ROOT, TRIMS_NO_FIT, String.join(" and ", noFit)));
        }
        if (!unread.isEmpty()) {
            String text = String.format(Locale.ROOT, failed ? TRIMS_UNREAD : TRIMS_PUT_OFF,
                Math.max(1, Math.round(longest)));
            parts.add(unread.size() == tables ? text
                : String.join(" and ", unread) + ": " + Character.toLowerCase(text.charAt(0)) + text.substring(1));
        }
        return String.join(" ", parts);
    }

    static final String TRIMS_UNREAD = "Trims not read for %d s (the ECU did not answer in time): fuel is only added, "
        + "none taken out.";
    /** The reads were put off, because writes that add fuel go first on the link. */
    static final String TRIMS_PUT_OFF = "Trims not read for %d s while fuel is added: none is taken out until they are.";
    /** The trims of these tables cannot be matched to their cells (another size or bank). */
    static final String TRIMS_NO_FIT = "%s: the learned trims do not match this VE table, so fuel is only added there.";
    /**
     * The VE override puts the VE on another load than the trims, so a cell's trim belongs to another point, and the
     * INI does not report the trim the ECU applies ([tag:ve_trim_other_load]).
     */
    static final String TRIMS_OTHER_LOAD = "The VE uses another load than the learned trims (VE override): fuel is "
        + "only added now.";

    /**
     * [tag:ve_trim_other_load] Where the ECU keeps the trims it adds, against the VE's load, for What Start does: on
     * another load only where it adds them; there counted only where the INI reports the trim it applies.
     */
    private VeLiveWindow.TrimLoad trimLoad() {
        if (!trimsCounted() || trimsFitVe()) {
            return VeLiveWindow.TrimLoad.VE;
        }
        for (Preview preview : previews) {
            if (!preview.tune.reportsAppliedTrim()) {
                return VeLiveWindow.TrimLoad.OTHER_UNCOUNTED;
            }
        }
        return VeLiveWindow.TrimLoad.OTHER;
    }

    /** The trims' cells are the VE's cells: no VE override puts the VE on another load ([tag:ve_trim_floor]). */
    private boolean trimsFitVe() {
        return ini == null || baseline == null || VeLtftTrims.veUsesFuelingLoad(ini, baseline);
    }

    /** Why a lean reading gets no fuel while warm-up enrichment holds the readings ([tag:ve_wait_for_warm]). */
    static final String LEAN_WHY_WARM_UP = "warm-up enrichment is on: nothing is learned until it ends";
    /** Why a lean reading gets no fuel while a sample filter of the INI blocks the readings. */
    static final String LEAN_WHY_FILTERED = "a sample filter of the tune blocks these readings";
    /** Why a lean reading gets no fuel while the lock rule holds it back beside locked cells ([tag:ve_locked_share]). */
    static final String LEAN_WHY_ON_LOCKED = "the reading sits on locked cells";

    /**
     * The cylinder of table t runs lean at high load: it gets more fuel and writing goes on. Said more strongly when the
     * cell there cannot get more fuel now, also while warm-up enrichment or a sample filter of the INI holds the
     * readings, as nothing is learned then, and while the reading sits too much on locked cells to add fuel beside them
     * ([tag:ve_locked_share]). Null while it does not.
     */
    @Nullable
    VeStatus.Line leanWarning(int t) {
        if (guard == null || writer == null || t >= writer.session.tunes.size() || !guard.lean(t, newestFrame)) {
            return null;
        }
        if (engine != null && t < engine.liveWideband.length && engine.liveWideband[t] != null) {
            // No reading now: nothing says fuel is being added on it.
            return null;
        }
        int[] cell = guard.leanCell(t);
        VeRejectReason held = engine == null ? null : engine.liveReason;
        String why = !writer.active() ? "live tuning stopped"
            : writer.state() == VeLiveWriter.State.PAUSED ? "writing is paused"
            : held == VeRejectReason.WARM_UP ? LEAN_WHY_WARM_UP
            : held == VeRejectReason.FILTERED ? LEAN_WHY_FILTERED
            : writer.session.noMoreFuel(t, cell[0], cell[1]);
        if (why == null && guard.leanHeldByLocks(t)) {
            why = LEAN_WHY_ON_LOCKED;
        }
        if (why == null) {
            why = leanByLeftTrim(t, cell[0], cell[1]);
        }
        return why == null ? new VeStatus.Line(VeStatus.Level.DANGER, LEAN_ADDING)
            : new VeStatus.Line(VeStatus.Level.DANGER, LEAN_NO_MORE, String.format(Locale.ROOT, LEAN_NO_MORE_DETAIL, why));
    }

    /** Why a lean reading gets no fuel where only the ECU's learned trim makes it lean ([tag:ve_trim_clear_loop_off]). */
    static final String LEAN_WHY_TRIM = "the ECU's learned trim takes %s %% out here";

    /**
     * [tag:ve_trim_clear_loop_off] A richer write of no more than this is not worth saying "adding fuel" for where the
     * trim makes the cylinder lean: it can end a reading just above {@link VeLiveGuard#LEAN_SHARE}, but the cylinder
     * stays lean by nearly the whole trim, so the card still says to end the pull.
     */
    static final double SMALL_WRITE = 0.04;

    /**
     * [tag:ve_trim_clear_loop_off] {@link #LEAN_WHY_TRIM} where no fuel that takes the lean away is coming to the cell:
     * without the ECU's trim its cylinder reads about right ({@link VeLiveGuard#rightWithoutTrim}), so no more than a
     * small write will follow, and no trim clear can take the trim away. Null where that fuel is coming, or the VE
     * makes it lean too: a cell that was right until now gets its richer write only once its average has followed.
     */
    @Nullable
    private String leanByLeftTrim(int t, int row, int col) {
        VeAutotune tune = writer.session.tunes.get(t);
        double trim = tune.appliedTrim(latest);
        if (trimClearReady(t) || !(trim <= VeLeanRescue.MAX_APPLIED_TRIM)) {
            return null;
        }
        VeCellProposal cell = writer.session.proposal(t, row, col);
        if (cell.newVe > cell.oldVe * (1 + SMALL_WRITE) || !guard.rightWithoutTrim(t)) {
            return null;
        }
        return String.format(Locale.ROOT, LEAN_WHY_TRIM, VeTableCells.amount(-trim * 100));
    }

    /** [tag:ve_trim_clear_loop_off] A trim clear of the session's table can begin as soon as the frames call for one. */
    private boolean trimClearReady(int t) {
        return trimClear != null && writer.session.writable(t) && trimClear.ready() && rescueBlocked() == null;
    }

    /**
     * The live session's index of the table while the views show that session: while it runs, and after it stopped
     * until a preview starts; else -1.
     */
    private int sessionIndex(VeAutotune tune) {
        if (writer == null || !liveActive() && previewed) {
            return -1;
        }
        return writer.session.tunes.indexOf(tune);
    }

    /**
     * [tag:ve_ecu_restart] Acts on a restart the live data proves by now, once: before anything of this tick or of
     * Start goes to the ECU. The connection is closed and opened again, so that the tune the ECU runs is read; where
     * the console does not do that by itself the session ends here.
     * @return whether one was proven since the last look
     */
    private boolean restartSeen() {
        if (!queue.isEmpty() && listenerLink == context.getBinaryProtocol()) {
            drainFrames();
        }
        if (!loadProof.takeRestart(ecu.connection())) {
            return false;
        }
        // The stored trims are back, whatever the session or a check of an owed move knew of them.
        trimsReturned = true;
        debtCheckConnection = null;
        // [tag:ve_trim_debt_ecu] What waited for the ECU's name was of the run before.
        untold.clear();
        if (savingDebt != null) {
            // The restarted ECU has the old trims to save: its answer says nothing of the cleared ones.
            savingDebt = null;
            debtSave++;
            debtSaveDeadline = Double.POSITIVE_INFINITY;
        }
        takeBurnBack();
        if (reopenLink.getAsBoolean()) {
            return true;
        }
        burnDue = false;
        if (liveActive()) {
            // [tag:ve_keep_armed] The restart ended the ECU's suspend: nothing comes back after this Stop.
            endedByRestart = true;
            VeTrimDebt record = lastDebt();
            endLive(record != null && record.unburned() ? RESTARTED_MOVE : RESTARTED);
        } else {
            setLiveNote(OLD_TUNE);
        }
        return true;
    }

    /** [tag:ve_ecu_restart] Nothing confirmed the Burns in doubt: the next connection's tune tells what they did. */
    private void takeBurnBack() {
        if (burnDoubt != null) {
            burnTakenBack = burnedVe;
            burnDoubt.takeBack();
            burnDoubt = null;
        }
    }

    /** [tag:ve_ecu_restart] What was refused because of the old tune is not refused on another connection. */
    private void reconnected() {
        if (oldTune()) {
            return;
        }
        if (OLD_TUNE.equals(liveNote)) {
            setLiveNote(null);
        }
        if (OLD_TUNE.equals(applyState.getText())) {
            applyState.setText("");
        }
    }

    private boolean reopenStaleLink() {
        return reopen(context.getLinkManager());
    }

    /**
     * [tag:ve_ecu_restart] Closes the connection and connects again now, not at the console's next retry, unless the
     * console or the user acted first.
     * @return false, with nothing done, where the console does not open a lost connection again by itself
     */
    static boolean reopen(LinkManager link) {
        BinaryProtocol stale = link.getBinaryProtocol();
        // A lost TCP connection stays lost until the user connects again.
        if (stale == null || !link.isAutoReconnectPending() || TcpConnector.isTcpPort(link.getLastTriedPort())) {
            return false;
        }
        stale.close();
        link.execute(() -> {
            if (link.getBinaryProtocol() == stale && link.isAutoReconnectPending()) {
                link.restart();
            }
        });
        return true;
    }

    /**
     * [tag:ve_ecu_restart] What was known as burned before a Burn. The console sends a write or a Burn again until the
     * ECU answers, so one that just restarted may take it, and burns the tune it came up with. Until a later live frame
     * shows that the ECU ran on, such a Burn proves nothing.
     */
    private final class BurnDoubt {
        private final byte[][] ve = burnedVe;
        private final boolean seen = burnSeen;
        @Nullable
        private VeTrimDebt debt;
        private List<String> debtBurned;
        private boolean debtSaved;
        /** The newest frame that may be from before the last of these Burns, and the connection of that Burn. */
        private double until;
        @Nullable
        private Object on;

        /** These Burns are about to be entered in this record. */
        private void of(VeTrimDebt record) {
            if (debt != record) {
                debt = record;
                debtBurned = new ArrayList<>(record.burned());
                debtSaved = record.saved;
            }
        }

        private void takeBack() {
            burnedVe = ve;
            burnSeen = seen;
            if (sequence != null) {
                sequence.burnLost();
            }
            if (VeApplySequence.BURNED.equals(applyState.getText()) || SAVED.equals(applyState.getText())) {
                applyState.setText("");
            }
            if (debt != null && debt == storedDebt) {
                debt.burnUnsure(debtBurned, debtSaved);
                storeDebt(debt);
            }
        }
    }

    /** The time of the newest live frame, taken in or not. */
    private double newestQueued() {
        double newest = Double.isNaN(newestFrame) ? Double.NEGATIVE_INFINITY : newestFrame;
        for (VeAutotuneFrame frame : queue) {
            newest = Math.max(newest, frame.time);
        }
        return newest;
    }

    /**
     * [tag:ve_ecu_restart] What the tune read after a restart lacks of the VE the ECU had before, for the live line;
     * null where there was no session or its cells are all there.
     */
    @Nullable
    private String goneWithRestart(ConfigurationImage ram) {
        if (writer == null) {
            return null;
        }
        if (liveActive()) {
            String lost = lostWithRestart();
            return lost == null ? RESTARTED : lost;
        }
        double[] change = changeFrom(veBytes(baseline), ram);
        int cells = change == null ? 0 : (int) change[0];
        if (cells == 0) {
            return null;
        }
        VeTrimDebt record = lastDebt();
        // Not where an earlier restart ended the session: the tune was read since.
        boolean ended = endedByRestart && sessionVeOn == tuneLink;
        return record != null && record.unburned(veBytes(ram)) ? ended ? RESTARTED_MOVE : RESTARTED_LATER_MOVE
            : ended ? restartedUnburned(cells) : "The " + runsBurned(cells);
    }

    /**
     * [tag:ve_ecu_restart] The ECU restarted and lost no more than VE cells that were not burned: as after an edit in
     * Tuning those and the cells around them lose their data, and all others keep it. Only the session ends.
     */
    private void takeRestartedVe(BinaryProtocol bp, IniFileModel model, ConfigurationImage ram) {
        if (liveActive()) {
            endLive(CHANGED_OUTSIDE);
            collect.setSelected(false);
        }
        removeListener();
        resetReadouts();
        protocol = bp;
        tuneLink = bp;
        ini = model;
        baseline = ram.clone();
        beforeLiveWrite = null;
        if (hasData()) {
            showDataLine(RESTARTED_VE_DATA, true);
        }
        handEditedCells(ram, false);
        readTrims();
    }

    static final String RESTARTED_DATA = "Collected data cleared: the ECU restarted and runs the burned tune again.";
    static final String RESTARTED_VE_DATA = "The ECU restarted: the VE cells that changed back and the cells around "
        + "them lost their data; the rest is kept.";
    /** The ECU restarted, and only other settings than the VE were lost, or its tune cannot be read yet. */
    static final String RESTARTED = "Live tuning stopped: the ECU restarted, so it runs the burned tune again. Tune "
        + "changes not burned yet are gone. Press Start to go on.";
    /** [tag:ve_ecu_restart] After the text of a session on a connection the console could not open again. */
    static final String RECONNECT_FIRST = "Reconnect to the ECU first.";
    /** {@link #RESTARTED} while a move of the trims into the VE was not burned: that is undone too. */
    static final String RESTARTED_MOVE = "Live tuning stopped: the ECU restarted, so it runs the burned VE and its "
        + "stored learned trims again, without the live changes and without the trim move that was not burned. With "
        + "the engine stopped, press " + MOVE_TRIMS_BUTTON + " or Start to finish the move.";

    /** {@link #RESTARTED_MOVE} for a move that came after the session had ended. */
    static final String RESTARTED_LATER_MOVE = "The ECU restarted, so it runs the burned VE and its stored learned "
        + "trims again, without the trim move that was not burned. With the engine stopped, press "
        + MOVE_TRIMS_BUTTON + " or Start to finish the move.";

    /** The connection on which the ECU's RAM last held the VE of the running session. */
    @Nullable
    private Object sessionVeOn;

    /**
     * Called while a session runs, on every look at the ECU. Words only: the ECU is back on a new connection and runs
     * not the session's VE but the one burned last, so it restarted and the cells that were not burned are gone. Null
     * where that is not so, or not told apart from a write that was lost with the link; also with a move of the learned
     * trims into the VE that was not burned, whose end has more to say. After a restart the live data proved
     * ([tag:ve_ecu_restart]) the tune read tells, whatever is known as burned.
     */
    @Nullable
    private String lostWithRestart() {
        ConfigurationImage ram = ecu.ram();
        Object connection = ecu.connection();
        if (connection == null || ram == null) {
            return null;
        }
        if (writer.holdsLastWrite(ram)) {
            sessionVeOn = connection;
            return null;
        }
        VeTrimDebt record = lastDebt();
        boolean unburnedMove = record != null && record.unburned(veBytes(ram));
        ConfigurationImage before = ram.clone();
        writer.restoreLastTaken(before);
        if (connection != sessionVeOn && loadProof.restartedOn(sessionVeOn)) {
            double[] gone = unburnedMove ? null : changeFrom(veBytes(ram), before);
            return unburnedMove ? RESTARTED_MOVE
                : gone == null || gone[0] == 0 ? RESTARTED : restartedUnburned((int) gone[0]);
        }
        if (sessionVeOn == null || connection == sessionVeOn || burnedVe == null || liveMovedTrims != null
                || unburnedMove || !Arrays.deepEquals(veBytes(ram), burnedVe)
                || burnedVe.length != previews.size()) {
            return null;
        }
        double[] change = changeFromBurned(before);
        return change == null || change[0] == 0 ? null : restartedUnburned((int) change[0]);
    }

    /** The end of a session whose ECU restarted and runs the VE burned last. */
    static String restartedUnburned(int cells) {
        return "Live tuning stopped: the " + runsBurned(cells);
    }

    private static String runsBurned(int cells) {
        return "ECU restarted, so it runs the burned VE again. The " + cells
            + (cells == 1 ? " cell not burned yet is" : " cells not burned yet are") + " gone. Press Start to go on.";
    }

    /** The tune's "Suspend corrections after VE edits" (the ECU's tuning detector); null where it cannot be read. */
    @Nullable
    private Double tuningDetector() {
        return ini == null || baseline == null ? null : VeAutotune.setting(ini, baseline, "isTuningDetectorEnabled");
    }

    /** [tag:ve_wait_for_warm] The setting: learn nothing while the tune's warm-up enrichment is on. */
    boolean waitForWarmOn() {
        return settingsSection.waitForWarm.isSelected();
    }

    /**
     * [tag:ve_keep_armed] What keeps the ECU's tuning detector suspending needs of the pane, read fresh on every tick:
     * the tune's setting, a running engine, and no trim move, check or clear on the link.
     */
    private VeKeepArmed.Facts keepArmedFacts() {
        return new VeKeepArmed.Facts() {
            /**
             * [tag:ve_keep_armed] Nothing to keep off, nothing sent: where the setting turns off nothing the tune has
             * on, the writes would change nothing in the ECU. The texts still follow {@link #keepsArmed()}.
             */
            @Override
            public boolean detectorOn() {
                return VeAutotunePane.this.detectorOn() && !suspended().none();
            }

            @Override
            public boolean engineRunning() {
                return VeAutotunePane.this.engineRunning();
            }

            @Override
            public boolean linkFree() {
                // A tune review: Tuning checks that the ECU's RAM does not change under it.
                return !(sequence != null && sequence.busy() || debtCheck != null && debtCheck.busy()
                    || trimClear != null && trimClear.holdsLink() || context.isTuneReviewInProgress());
            }
        };
    }

    /** [tag:ve_keep_armed] The tune's "Suspend corrections after VE edits" is on. */
    private boolean detectorOn() {
        Double detector = tuningDetector();
        return detector != null && detector >= 0.5;
    }

    /**
     * [tag:ve_keep_armed] A session started now keeps the ECU's suspend: the detector is on, a rear table is there on
     * the settings page, and it is no remote-support session (which never sends a keep-armed write).
     */
    private boolean keepsArmed() {
        return detectorOn() && !context.getLinkManager().isRemoteSupportOperator()
            && VeKeepArmed.of(tunes(), null) != null;
    }

    /** [tag:ve_keep_armed] Live tuning keeps the ECU's suspend from Start to Stop: the session runs, detector on. */
    private boolean keptArmed() {
        return writer != null && writer.active() && writer.keepArmed() != null && keepsArmed();
    }

    /** [tag:ve_keep_armed] The session ended because the ECU restarted, which ended its suspend too. */
    private boolean endedByRestart;

    /**
     * [tag:ve_keep_armed] What the tune's "Suspend corrections after VE edits" turns off in this tune: only what the
     * tune has on, and nothing whose setting the INI lacks.
     */
    private VeLiveWindow.Suspended suspended() {
        return new VeLiveWindow.Suspended(aeSuspended(), closedLoopOn(), settingOn("ltft_enabled"),
            settingOn("coastingFuelCutEnabled"));
    }

    /** The tune has this setting, and it is on. */
    private boolean settingOn(String name) {
        if (ini == null || baseline == null) {
            return false;
        }
        Double value = VeAutotune.setting(ini, baseline, name);
        return value != null && value >= 0.5;
    }

    /**
     * [tag:ve_keep_armed] The ECU's {@code isTuningNow} says whether it suspends: the firmware updates it only where
     * closed loop or the overrun fuel cut is on in the tune (closed_loop_fuel.cpp, dfco.cpp), else it keeps its last
     * value.
     */
    private boolean tuningNowReported() {
        if (ini == null || baseline == null) {
            return false;
        }
        Double closedLoop = VeAutotune.setting(ini, baseline, "fuelClosedLoopCorrectionEnabled");
        Double overrunCut = VeAutotune.setting(ini, baseline, "coastingFuelCutEnabled");
        return closedLoop != null && closedLoop >= 0.5 || overrunCut != null && overrunCut >= 0.5;
    }

    /** With these settings each live write switches the ECU's TPS or Lua accel enrichment off for a while. */
    private boolean aeSuspended() {
        if (ini == null || baseline == null) {
            return false;
        }
        Double detector = VeAutotune.setting(ini, baseline, "isTuningDetectorEnabled");
        Double mode = VeAutotune.setting(ini, baseline, "accelEnrichmentMode");
        return detector != null && detector >= 0.5 && mode != null && Math.abs(mode - ACCEL_MAP_PREDICTION) > 0.5;
    }

    /** Closed loop stays on while live tuning writes: the ECU's tuning detector is off. */
    private boolean closedLoopDuringWrites() {
        if (ini == null || baseline == null) {
            return false;
        }
        Double detector = VeAutotune.setting(ini, baseline, "isTuningDetectorEnabled");
        Double closedLoop = VeAutotune.setting(ini, baseline, "fuelClosedLoopCorrectionEnabled");
        return detector != null && detector < 0.5 && closedLoop != null && closedLoop >= 0.5;
    }

    /** [tag:ve_trim_floor] A VE write is on its way or a richer one is due now: it goes first. */
    private boolean uploadWaitsNow() {
        return writer != null && writer.active() && (writer.inFlight()
            || engine != null && writer.richerDue(now(), engine.judgedTimes()));
    }

    /** [tag:ve_lean_rescue] The setting: clear old ECU trims that starve a lean cylinder. */
    boolean rescueOn() {
        return settingsSection.rescue.isSelected();
    }

    /** The tune's closed loop, and its "Suspend corrections after VE edits". */
    private static final String CLOSED_LOOP_SETTING = "fuelClosedLoopCorrectionEnabled";
    private static final String DETECTOR_SETTING = "isTuningDetectorEnabled";
    /**
     * [tag:ve_trim_clear_loop_off] The suspend counts as over this long before its 20 s are up: for the time a write
     * needs to reach the ECU, and for two clocks. A kept session renews it every
     * {@link VeKeepArmed#KEEP_ARMED_SECONDS}, so a clear has far more time than it needs.
     */
    static final double SUSPEND_MARGIN_SECONDS = 2;

    /** The image holds this setting, and it is on, or off; false where the INI or the image has no such setting. */
    private static boolean settingIs(@Nullable IniFileModel ini, @Nullable ConfigurationImage image, String name,
                                     boolean on) {
        Double value = ini == null || image == null ? null : VeAutotune.setting(ini, image, name);
        return value != null && value >= 0.5 == on;
    }

    /** A new session's trim clears: none is carried over from an earlier session. */
    private void startTrimClear(List<VeAutotune> tunes) {
        if (trimClear != null) {
            trimClear.stop();
        }
        rescue = new VeLeanRescue(ini, tunes);
        VeLiveWriter session = writer;
        IniFileModel model = ini;
        clearSave.sessionStarts(clearedHere());
        clearedFirmware = ini.getSignature();
        sessionEcu = debtEcu;
        trimClearShown = null;
        trimClearLine = "";
        trimClearShownUntil = Double.NEGATIVE_INFINITY;
        trimClear = new VeTrimClear(ecu, tunes.size(), new VeTrimClear.Facts() {
            /**
             * [tag:ve_keep_armed_learns_no_trims] A clear that begins on the short-term trim does not run in a session
             * that keeps the suspend armed: there the ECU's closed loop corrects only while the suspend has lapsed, and
             * then it learns trims again, so a clear planned from a read could take fuel out of a trim that grew
             * meanwhile. Such a session clears old trims while the suspend holds ({@link #onLoopOff}).
             */
            @Override
            public boolean on() {
                return onLoopOff() && !keptArmed();
            }

            @Override
            public boolean onLoopOff() {
                // In Tuning's Manual write mode nothing goes out by itself. In the other pauses the suspend is still
                // kept, so the ECU takes no trim back, and a lean cylinder gets its fuel all the same.
                return rescueOn() && writer == session && writer.active() && !ecu.manualWrite()
                    && !context.isTuneReviewInProgress()
                    && !(sequence != null && sequence.busy() || debtCheck != null && debtCheck.busy());
            }

            /**
             * [tag:ve_trim_clear_loop_off] The settings are read from the ECU's RAM, not from the tune shown: an edit
             * on its way there does not count yet.
             */
            @Override
            public double learnsNothingUntil() {
                ConfigurationImage ram = ecu.ram();
                if (settingIs(model, ram, CLOSED_LOOP_SETTING, false)) {
                    return Double.POSITIVE_INFINITY;
                }
                return keptArmed() && settingIs(model, ram, DETECTOR_SETTING, true)
                    ? writer.keepArmed().tookAt() + VeKeepArmed.SUSPEND_SECONDS - SUSPEND_MARGIN_SECONDS : Double.NaN;
            }

            @Override
            public boolean learnsNothingOnLink(double until) {
                // The link's thread alone changes this copy of the ECU's RAM, so an edit sent before now is in it.
                ConfigurationImage ram = ecu.ram();
                return wallClock.getAsLong() - frameMillis <= VeTrimClear.MAX_FRAME_GAP * 1000
                    && (settingIs(model, ram, CLOSED_LOOP_SETTING, false)
                    || Double.isFinite(until) && settingIs(model, ram, DETECTOR_SETTING, true));
            }

            @Override
            public boolean running() {
                return engineRunning() && latest.getOrDefault(VeSampleGates.RPM, Double.NaN) >= VeLeanRescue.MIN_RPM;
            }

            @Override
            public boolean runningOnLink() {
                return frameRunning && wallClock.getAsLong() - frameMillis <= LiveChannelFeed.STALE_MILLIS;
            }

            @Override
            public boolean learns() {
                return trimsLearn();
            }

            @Override
            public boolean editsAllowed() {
                return context.getLinkManager().canEditRemoteTune();
            }

            @Override
            public boolean uploadWaits() {
                return writer == session && uploadWaitsNow();
            }

            @Override
            public java.util.function.BooleanSupplier giveWay() {
                return () -> liveUploadWaits;
            }
        }, this::now, wallClock, (read, asked) -> {
            if (writer != session) {
                return;
            }
            // As the session's own reads ([tag:ve_trim_floor]): the cleared cells count from this read on.
            boolean loading = VeLtftTrims.load(latest, read) == VeLtftTrims.Load.PENDING;
            feedTrims(loading ? null : read, asked);
            if (trims == null || !Arrays.deepEquals(trims, read)) {
                showTrims(read);
            }
            clearsSeen();
        }, clear -> {
            // The line shows for a while; Details keeps it, and why no clear runs until the next Start.
            String line = clear.refused ? trimClear.off() : clear.cleared > 0 ? VeTrimClear.line(clear) : null;
            if (line != null) {
                trimClearLine = line;
                trimClearShown = clear.refused ? null : clear;
                trimClearRun = new EcuRun();
                trimClearShownUntil = now() + TRIM_CLEAR_SHOW_SECONDS;
            }
            showTrimClear(now());
        }, clearSave);
        showTrimClear(now());
    }

    /**
     * Ends a clear whose session stopped, lets a waiting step go out, and begins a clear where a cylinder is starved
     * ({@link VeLeanRescue#triggers}); never while a VE upload waits.
     */
    private void tickTrimClear(double now, boolean uploadWaits) {
        if (trimClear == null) {
            return;
        }
        if (!writer.active() && trimClear.busy()) {
            trimClear.stop();
        }
        trimClear.tick();
        if (rescue != null && rescueBlocked() == null && !uploadWaits && !liveTrimReading) {
            trimClear.maybeBegin(rescue, writer.session.tunes, writer.session::writable);
        }
    }

    /** [tag:ve_trim_clear_save_owed] The save that trim clears owe the ECU; it outlives their sessions. */
    private VeTrimClearSave clearSave = clearSave();
    /** The firmware of the ECU whose trims were cleared: another one is not asked to save them. */
    @Nullable
    private String clearedFirmware;
    /** [tag:ve_trim_debt_ecu] The ECU of the last session, whose trims were cleared; null before the first. */
    @Nullable
    private String sessionEcu;

    private VeTrimClearSave clearSave() {
        return new VeTrimClearSave(ecu, this::now, new VeTrimClearSave.Facts() {
            @Override
            public boolean ready() {
                return ecu.connection() == loadFrameConnection && !latest.isEmpty() && !loadPending();
            }

            @Override
            public boolean free() {
                // What Manual write mode holds back does not go out by itself, so nothing waits for it.
                return ecuKnown() && clearedHere() && (ecu.manualWrite()
                    || !uploadWaitsNow() && !(writer != null && writer.inFlight()))
                    && !(sequence != null && sequence.busy() || debtCheck != null && debtCheck.busy())
                    && savingDebt == null;
            }

            @Override
            public boolean afterBurn() {
                return movedUnburned();
            }

            @Override
            public boolean clearRuns() {
                return trimClear != null && trimClear.busy();
            }

            @Override
            public int restarts() {
                return loadProof.restarts();
            }

            @Override
            public boolean clears() {
                return rescueOn();
            }

            @Override
            public boolean live() {
                return liveActive();
            }

            @Override
            public java.util.function.BooleanSupplier giveWay() {
                return () -> liveUploadWaits;
            }
        });
    }

    /** The ECU whose trims the session cleared is connected, as far as it told who it is ([tag:ve_trim_debt_ecu]). */
    private boolean clearedHere() {
        String id = ecu.connection() == null ? null : ecu.id();
        return ini != null && Objects.equals(clearedFirmware, ini.getSignature())
            && (id == null || id.equals(sessionEcu));
    }

    /**
     * [tag:ve_trim_move] The ECU's trims were moved into a VE that is not burned yet. Saved now, a key cycle would bring
     * the VE from before the move without its trims; the save follows that burn.
     */
    private boolean movedUnburned() {
        VeTrimDebt debt = lastDebt();
        byte[][] working = debt == null ? null : veBytes(ecu.working());
        return debt != null && (debt.moving || debt.burned().isEmpty() && working != null && debt.holdsTrims(working));
    }

    /** Why the rich-only trim clear cannot run now, apart from the setting and the frames; null when it can. */
    @Nullable
    private String rescueBlocked() {
        if (rescueUnavailable != null) {
            return "Off: " + rescueUnavailable;
        }
        if (!trimsCounted()) {
            return "Not needed: the ECU adds no learned trims to the fuel.";
        }
        if (VeLtftTrims.of(ini) == null) {
            return "Off: this firmware does not show its learned trims to the console.";
        }
        if (!trimsFitVe()) {
            return "Off: the VE uses another load than the learned trims (VE override).";
        }
        if (context.getLinkManager().isRemoteSupportOperator()) {
            return "Off: not in a remote session.";
        }
        if (sequence != null && sequence.busy() || debtCheck != null && debtCheck.busy()) {
            return "Waiting: the learned trims are being moved or checked.";
        }
        if (VeLtftTrims.load(latest, trims) == VeLtftTrims.Load.PENDING) {
            return "Waiting: the ECU is loading its stored trims.";
        }
        if (!ecu.trimsLoadProven(trimsHere())) {
            // [tag:ve_trim_load] Stored trims that land later could make a cell positive that read negative: they have
            // landed once a read showed them, or the engine has run.
            return "Waiting: old trims can be cleared once the engine has run for a few seconds.";
        }
        return null;
    }

    /**
     * The last clear's line for a while. [tag:ve_trim_clear_save_owed] A save that is late, or trims that came back, are
     * said for as long as that lasts; the clear's own line says that it is not saved yet.
     */
    private void showTrimClear(double now) {
        String text = trimClear != null && now < trimClearShownUntil ? trimClearLine : "";
        if (!text.isEmpty() && trimClearShown != null) {
            text = trimClearRun != null && trimClearRun.lasts() ? VeTrimClear.line(trimClearShown) : "";
        }
        String note = clearedHere() ? clearSave.note() : null;
        if (note != null && !(note.equals(VeTrimClearSave.NOT_YET) && text.endsWith(VeTrimClear.NOT_SAVED))) {
            text = note;
        }
        if (!text.equals(trimClearState.getText())) {
            trimClearState.setText(text);
        }
    }

    /** The trim clear's part of Details: whether it can run, the session's clears, the largest negative trims now. */
    private String trimClearDetails() {
        StringBuilder text = new StringBuilder("\n").append(VeSettingsSection.RESCUE_TEXT).append(" (only adds fuel)\n  ");
        String blocked = rescueBlocked();
        // Where the line says the clear is off for good, nothing waits, so no cuts it would wait for are listed.
        boolean off = true;
        if (!rescueOn()) {
            text.append("Off: the setting is off.");
        } else if (blocked != null && !blocked.startsWith("Waiting")) {
            text.append(blocked);
        } else if (blocked != null) {
            off = false;
            text.append(blocked);
        } else if (trimClear != null && trimClear.off() != null) {
            off = false;
            text.append("Off until the next Start: ").append(trimClear.off());
        } else if (loopHeldOff()) {
            // [tag:ve_trim_clear_loop_off] The clear goes by the wideband. An INI that does not report the closed loop
            // setting says nothing about it, so the first line needs the setting read as off.
            off = false;
            text.append(closedLoopOffInTune() ? VeLiveWindow.CLEAR_ON_NO_CLOSED_LOOP : VeLiveWindow.CLEAR_ON_KEPT);
        } else {
            off = false;
            text.append(String.format(Locale.ROOT, "On while live tuning writes: clears an old negative trim when the "
                    + "ECU's short-term trim adds %s %% or more over a long-term trim of %s %% or less for %s s, with "
                    + "closed loop correcting, no cut for %s s and the cylinder not reading rich.",
                VeLimits.number(VeLeanRescue.MIN_STFT * 100), VeLimits.number(VeLeanRescue.MAX_APPLIED_TRIM * 100),
                VeLimits.number(VeLeanRescue.HOLD_SECONDS), VeLimits.number(VeLeanRescue.LOOK_BACK_SECONDS)));
        }
        if (!off && rescue != null && !rescue.cutChannels.isEmpty()) {
            text.append("\n  Cuts it waits for: ").append(VeLeanRescue.cutNames(rescue.cutChannels));
        }
        // The state's own sentence where it names closed loop itself.
        String closedLoop = closedLoopState();
        text.append("\n  ").append(closedLoop.startsWith("Closed loop") || closedLoop.startsWith("After")
            || closedLoop.startsWith("From Start") ? closedLoop : "Closed loop: " + closedLoop);
        List<VeTrimClear.Record> clears = trimClear == null ? Collections.emptyList() : trimClear.records();
        text.append("\n  Clears this session: ").append(clears.isEmpty() ? "none" : String.valueOf(clears.size()));
        if (!clears.isEmpty()) {
            text.append(" (kept until the next Start, also over a key cycle with the console left open; \"Now\" is "
                + "what the newest read of the trims shows)");
        }
        for (VeTrimClear.Record clear : clears) {
            text.append("\n  ").append(VeTrimClear.detail(clear, bankRead(clear)));
        }
        text.append("\n  Largest negative trims in the ECU now (read at every connect and during live tuning): ")
            .append(trimClear != null && trimClear.unread() ? "not read since the last clear." : largestNegativeTrims())
            .append('\n');
        return text.toString();
    }

    /** What the ECU's closed loop does while live tuning writes, as the tune has it; no advice either way. */
    String closedLoopState() {
        if (keepsArmed()) {
            // [tag:ve_keep_armed] Live tuning keeps the suspend from Start to Stop; closed loop off keeps its own line.
            String kept = VeLiveWindow.keptOff(suspended(), clearsTrims());
            return closedLoopOn() ? kept : "Closed loop: off in the tune, so its trims do not move.\n  " + kept;
        }
        return closedLoopState(closedLoopDuringWrites(), correctionsPaused(), closedLoopOn(), clearsTrims());
    }

    /** {@link #closedLoopState()} from the tune's states; that old trims wait only where they would be cleared. */
    static String closedLoopState(boolean duringWrites, boolean paused, boolean closedLoopOn, boolean clearsTrims) {
        if (duringWrites) {
            return VeLiveWindow.CLOSED_LOOP_ON;
        }
        if (paused) {
            return VeLiveWindow.CORRECTIONS_PAUSED + (clearsTrims ? VeLiveWindow.NOT_CLEARED : "") + ".";
        }
        return closedLoopOn ? "on, as the tune has it." : "off in the tune, so its trims do not move.";
    }

    /** Per table the three most negative trims of the last read, with where they are. */
    private String largestNegativeTrims() {
        double[][][] read = newestTrims();
        if (read == null) {
            return "not read.";
        }
        List<String> parts = new ArrayList<>();
        for (Preview preview : previews) {
            VeAutotune tune = preview.tune;
            int bank = tune.trimBank;
            if (bank < 1 || bank > read.length || read[bank - 1].length != tune.ve.y.length) {
                continue;
            }
            double[][] bankTrims = read[bank - 1];
            List<int[]> cells = new ArrayList<>();
            for (int row = 0; row < tune.ve.y.length; row++) {
                for (int col = 0; col < tune.ve.x.length && col < bankTrims[row].length; col++) {
                    if (bankTrims[row][col] < VeLeanRescue.CLEAR_BELOW) {
                        cells.add(new int[]{row, col});
                    }
                }
            }
            cells.sort((a, b) -> Double.compare(bankTrims[a[0]][a[1]], bankTrims[b[0]][b[1]]));
            StringBuilder part = new StringBuilder(VeTableView.cylinderName(tune.ve.title)).append(' ');
            if (cells.isEmpty()) {
                part.append("none below -0.5 %");
            }
            for (int i = 0; i < Math.min(3, cells.size()); i++) {
                int[] cell = cells.get(i);
                part.append(i == 0 ? "" : ", ").append(String.format(Locale.ROOT, "%s at %s rpm / %s %s",
                    VeTrimClear.percent(bankTrims[cell[0]][cell[1]]), VeLimits.number(tune.ve.x[cell[1]]),
                    VeLimits.number(tune.ve.y[cell[0]]), tune.loadUnit));
            }
            parts.add(part.toString());
        }
        return parts.isEmpty() ? "none." : String.join("; ", parts) + ".";
    }

    /** The tuning detector switches closed loop and trim learning off for 20 s after every change. */
    private boolean correctionsPaused() {
        if (ini == null || baseline == null) {
            return false;
        }
        Double detector = VeAutotune.setting(ini, baseline, "isTuningDetectorEnabled");
        return detector != null && detector >= 0.5 && closedLoopOn();
    }

    /**
     * [tag:ve_trim_clear_loop_off] In a session that starts now the ECU's closed loop is held off: by the tune, or by the
     * suspend the session keeps.
     */
    private boolean loopHeldOff() {
        return closedLoopOffInTune() || keepsArmed();
    }

    /** [tag:ve_lean_rescue] Old trims that starve a cylinder can be cleared in a session that starts now. */
    private boolean clearsTrims() {
        String blocked = rescueBlocked();
        return rescueOn() && (blocked == null || blocked.startsWith("Waiting"));
    }

    /** Why live writing waits now, or null. */
    @Nullable
    private String liveHold(double now) {
        if (context.isTuneReviewInProgress()) {
            // Tuning takes no edit while the review is open.
            return REVIEW_PAUSE;
        }
        if (sequence != null && sequence.busy()) {
            return "Paused: " + sequence.message();
        }
        if (NOT_SENT.equals(linkProblem) && now - editSentAt <= VeLiveWriter.CONFIRM_SECONDS) {
            // The ECU does not run the operator's newest edit yet because Tuning still sends it: no live data counts
            // meanwhile, and nothing restarted. As long as a write has to arrive.
            return VeLiveWriter.EDIT_IN_TRANSIT;
        }
        // After a reconnect, while the ECU loads its stored trims and while an owed move is checked only leaner writes
        // wait, as no trim read counts then ([tag:ve_trim_floor]); adding fuel never waits for the trims.
        if (latest.isEmpty()) {
            return "Paused: waiting for live data.";
        }
        return null;
    }

    /**
     * During live tuning the trims are read when a leaner write waits for them ([tag:ve_trim_floor]), every
     * {@link #LIVE_TRIM_SECONDS} while the ECU learns them, after a reconnect, and once the engine has run on a connection
     * whose stored trims may have landed late ([tag:ve_trim_load]; none is read before that), and after a trim clear
     * that was not read back ([tag:ve_lean_rescue]), each at most every
     * {@link #LIVE_TRIM_WANTED_SECONDS}. None is asked for while a write is on its way or a richer one is due, as it
     * would share the link with the upload; a read already on the link gives way between its pieces
     * ({@link #liveUploadWaits}). A session whose starting VE holds moved trims stops when the trims after a reconnect
     * differ from before.
     * @param uploadWaits a write is on its way or a richer one is due now
     */
    private void readTrimsLive(double now, boolean uploadWaits) {
        if (!trimsCounted() || sequence != null && sequence.busy() || VeLtftTrims.of(ini) == null) {
            return;
        }
        if (trimsLanding()) {
            // [tag:ve_trim_load] A read now may miss the stored trims; the check after a reconnect waits too.
            return;
        }
        if (runReadDue && (debtCheck != null && debtCheck.busy() || debtCheckDue(now))) {
            // The check of an owed move may clear the trims: the read comes after it.
            return;
        }
        // [tag:ve_lean_rescue] A trim clear reads the trims itself and feeds its read-back; one read at a time.
        if (trimClear != null && trimClear.busy()) {
            return;
        }
        if (liveTrimReading && !(now - liveTrimAskedAt >= LIVE_TRIM_STUCK_SECONDS)) {
            return;
        }
        boolean wanted = false;
        for (int t = 0; t < writer.session.tunes.size(); t++) {
            wanted |= writer.session.wantsTrims(t);
        }
        // [tag:ve_lean_rescue] A clear that was not read back: until a read, no trim of its cells is known.
        wanted |= trimClear != null && trimClear.unread();
        boolean check = liveTrimCheck && ecu.connection() != null;
        boolean soon = now - liveTrimAskedAt < LIVE_TRIM_WANTED_SECONDS;
        boolean ran = runReadDue;
        if (!((check || wanted || ran) && !soon) && (!trimsLearn() || now < nextTrimRead)) {
            return;
        }
        if (uploadWaits) {
            // Put off for adding fuel, not failed: the line says so.
            liveTrimFailed = false;
            return;
        }
        nextTrimRead = now + LIVE_TRIM_SECONDS;
        liveTrimReading = true;
        liveTrimAskedAt = now;
        int id = ++liveTrimAsk;
        int tunesRead = trimRead;
        double[][][] before = trims;
        VeLiveWriter reading = writer;
        ecu.readTrims(read -> {
            if (id != liveTrimAsk) {
                return;
            }
            liveTrimReading = false;
            if (tunesRead != trimRead || writer != reading) {
                return;
            }
            if (read == VeApplySequence.Ecu.GAVE_WAY) {
                // It stopped for a VE upload: neither a failure nor a read; the next one goes out when the link is free.
                liveTrimFailed = false;
                return;
            }
            liveTrimFailed = read == null || !(now() - now <= VeLiveSession.TRIM_DECIDE_SECONDS);
            // A read while the ECU still loads its stored trims tells nothing about them.
            boolean loading = VeLtftTrims.load(latest, read) == VeLtftTrims.Load.PENDING;
            loadedReadDue &= loading;
            feedTrims(loading ? null : read, now);
            if (read == null) {
                return;
            }
            trimsReadHere();
            if (startTrimsDue && !loading) {
                startTrimsDue = false;
                liveStartTrims = read;
            }
            if (ran) {
                runReadDue = false;
                if (startedBeforeRun) {
                    // Restore compares with the trims the engine first ran on, not with the ones from before they landed.
                    startedBeforeRun = false;
                    liveStartTrims = read;
                }
            }
            if (check) {
                liveTrimCheck = false;
                // A negative trim that now reads 0 does not count as changed ([tag:ve_lean_rescue]).
                boolean same = before == null || sameTrims(withClearedTrims(before, read), read);
                if (!same && liveMovedTrims != null) {
                    trimsReturned = true;
                    endLive("Live tuning stopped: after the reconnect the ECU's learned trims differ from before; it "
                        + "may have restarted and loaded old trims. Check the trims in Tuning, then press Start again.");
                } else if (!same) {
                    for (int t = 0; t < writer.session.tunes.size(); t++) {
                        writer.session.stopTakingOut(t, TRIMS_CHANGED, TRIMS_CHANGED_ADVICE);
                    }
                }
            }
            if (before == null || !Arrays.deepEquals(before, read)) {
                showTrims(read);
            }
            clearsSeen();
        }, () -> liveUploadWaits);
    }

    /**
     * The trims as read, asked for at {@code requestedAt}, for every table of the live session: its bank; a failed
     * read; or, where the trims cannot be matched to the table's cells, none that ever counts (no fuel is then taken
     * out of it). Under a VE override no read counts: the session counts the trims the ECU applied to the readings
     * ([tag:ve_trim_other_load]).
     */
    private void feedTrims(@Nullable double[][][] read, double requestedAt) {
        boolean learns = trimsLearn();
        boolean sameLoad = trimsFitVe();
        for (int t = 0; t < writer.session.tunes.size(); t++) {
            VeAutotune tune = writer.session.tunes.get(t);
            if (!sameLoad) {
                // [tag:ve_trim_other_load] A trim cell belongs to another operating point: whatever was read.
                writer.session.trimsOnOtherLoad(t, learns);
                continue;
            }
            int bank = tune.trimBank;
            boolean fits = read != null && bank >= 1 && bank <= read.length
                && read[bank - 1].length == tune.ve.y.length && read[bank - 1][0].length == tune.ve.x.length;
            if (fits) {
                writer.session.trimsRead(t, read[bank - 1], requestedAt, learns);
            } else if (read != null) {
                writer.session.trimsDoNotFit(t, learns);
            } else {
                writer.session.trimsRead(t, null, requestedAt, learns);
            }
        }
    }

    /** Why a session over counted trims takes no more fuel out after a reconnect brought other trims. */
    static final String TRIMS_CHANGED = "after the reconnect the ECU's learned trims differ from before: it may have "
        + "loaded old trims, so a cell live tuning took fuel out of may now run short by its trim";
    static final String TRIMS_CHANGED_ADVICE = "Check the trims in Tuning, then press Start again.";

    /**
     * [tag:ve_lean_rescue] With the rich-only trim clear on, {@code base} with every cell that held a negative trim
     * and now reads 0 taken as read: such a cell only gets more fuel than before, whoever cleared it. Decided from the
     * two reads alone; with the setting off, {@code base} as it is.
     */
    double[][][] withClearedTrims(double[][][] base, double[][][] read) {
        if (!rescueOn()) {
            return base;
        }
        double[][][] copy = new double[base.length][][];
        for (int bank = 0; bank < base.length; bank++) {
            copy[bank] = new double[base[bank].length][];
            for (int row = 0; row < base[bank].length; row++) {
                copy[bank][row] = base[bank][row].clone();
                for (int col = 0; col < base[bank][row].length; col++) {
                    if (bank < read.length && row < read[bank].length && col < read[bank][row].length
                            && base[bank][row][col] < VeLeanRescue.CLEAR_BELOW
                            && Math.abs(read[bank][row][col]) <= SAME_TRIM_AFTER_RECONNECT) {
                        copy[bank][row][col] = read[bank][row][col];
                    }
                }
            }
        }
        return copy;
    }

    /** About the same trims, but for a few cells per bank the ECU learned since. */
    static boolean sameTrims(double[][][] before, double[][][] after) {
        if (after.length < before.length) {
            return false;
        }
        for (int bank = 0; bank < before.length; bank++) {
            int fresh = 0;
            for (int row = 0; row < before[bank].length; row++) {
                for (int col = 0; col < before[bank][row].length; col++) {
                    if (!(Math.abs(after[bank][row][col] - before[bank][row][col]) <= SAME_TRIM_AFTER_RECONNECT)) {
                        fresh++;
                    }
                }
            }
            if (fresh > VeTrimMove.FRESH_CELLS) {
                return false;
            }
        }
        return true;
    }

    /** The connected ECU through Tuning and the connection thread; answers come back on the EDT. */
    private final class LiveEcu implements VeApplySequence.Ecu {
        @Override
        public boolean edit(Consumer<ConfigurationImage> edit) {
            return context.applyTuneEdit(edit);
        }

        @Override
        public boolean edit(Consumer<ConfigurationImage> edit, Object group) {
            return context.applyTuneEdit(edit, group);
        }

        @Override
        public ConfigurationImage working() {
            return context.getCurrentConfigurationImage();
        }

        @Nullable
        private BinaryProtocol live() {
            BinaryProtocol bp = context.getBinaryProtocol();
            return context.isOfflineMode() || bp == null || bp.isClosed() ? null : bp;
        }

        @Override
        public ConfigurationImage ram() {
            BinaryProtocol bp = live();
            return bp == null ? null : bp.getControllerConfiguration();
        }

        @Override
        public Object connection() {
            return live();
        }

        @Nullable
        @Override
        public String id() {
            BinaryProtocol bp = live();
            return bp == null ? null : ecuWatch.id(bp, bp.getIniFileNullable());
        }

        @Override
        public int restarts() {
            return loadProof.restarts();
        }

        @Override
        public boolean oldTune() {
            return VeAutotunePane.this.oldTune();
        }

        /**
         * [tag:ve_same_run] Asked on the link's thread right before a trim cell write or a keep-armed write goes out:
         * no Manual write mode, tune review or remote owner forbids it since it was asked for. The trims' reset and
         * save do not ask this: they finish what is begun, and stopping between the two halves of a move leaves the
         * fuel wrong.
         */
        private boolean mayWrite() {
            return !manualNow && !context.isTuneReviewInProgress() && context.getLinkManager().canEditRemoteTune();
        }

        @Override
        public void burn(Consumer<String> failed) {
            context.burnTune(failed);
        }

        @Override
        public boolean tuneTakenIn() {
            return context.isTuneTakenIn();
        }

        @Override
        public boolean burnRunning() {
            return context.isTuneBurnRunning();
        }

        @Override
        public boolean manualWrite() {
            return context.tuneWriteSettings.isManual();
        }

        @Override
        public boolean engineStopped() {
            return engineWatch.started() ? engineWatch.stopped() : VeAutotunePane.this.engineStopped();
        }

        @Override
        public void readTrims(Consumer<double[][][]> result) {
            readTrims(result, () -> false);
        }

        @Override
        public void readTrims(Consumer<double[][][]> result, java.util.function.BooleanSupplier giveWay) {
            BinaryProtocol bp = live();
            IniFileModel model = context.iniFileState.getIniFileModel();
            VeLtftTrims ltft = model == null ? null : VeLtftTrims.of(model);
            ConfigurationImage main = bp == null ? null : bp.getControllerConfiguration();
            if (bp == null || ltft == null) {
                result.accept(null);
                return;
            }
            // [tag:image_byte_order] a secondary page has the byte order of the main page
            java.nio.ByteOrder order = main != null ? main.getByteOrder() : model.getByteOrder();
            int piece = model.getBlockingFactor();
            context.getLinkManager().submit(() -> {
                double[][][] trims;
                try {
                    byte[] data = VeLtftTrims.readGivingWay((offset, size) -> bp.readFromPage(ltft.page, offset, size),
                        ltft.offset, ltft.size, piece > 0 ? piece : ltft.size, giveWay);
                    trims = data == VeLtftTrims.GAVE_WAY_BYTES ? GAVE_WAY : ltft.parse(data, order);
                } catch (RuntimeException e) {
                    trims = null;
                }
                double[][][] read = trims;
                // [tag:ve_same_run] The trims of a link that is gone are none. A restart is the caller's to judge:
                // while a load waits every frame counts as one, and the read says that it waits.
                SwingUtilities.invokeLater(() -> result.accept(live() == bp ? read : null));
            });
        }

        @Override
        public VeLtftTrims.Load trimLoad(@Nullable double[][][] read) {
            return VeAutotunePane.this.trimLoad(read);
        }

        @Override
        public boolean trimsLoadProven(@Nullable double[][][] read) {
            Object connection = connection();
            return connection != null && connection == loadFrameConnection
                && loadProof.proven(loadFrame, read, connection);
        }

        @Nullable
        @Override
        public VeLtftTrims.ZeroCell zeroCell(int bank, int row, int col) {
            BinaryProtocol bp = live();
            IniFileModel model = context.iniFileState.getIniFileModel();
            VeLtftTrims ltft = model == null ? null : VeLtftTrims.of(model);
            ConfigurationImage main = bp == null ? null : bp.getControllerConfiguration();
            java.nio.ByteOrder order = main != null ? main.getByteOrder() : model == null ? null : model.getByteOrder();
            return ltft == null || order == null ? null : ltft.zeroCell(bank, row, col, order);
        }

        @Override
        public void resetTrims(Consumer<Boolean> result) {
            BinaryProtocol bp = live();
            IniFileModel model = context.iniFileState.getIniFileModel();
            byte[] command = model == null ? null : VeLtftTrims.resetCommand(model);
            if (bp == null || command == null) {
                result.accept(false);
                return;
            }
            byte[] payload = Arrays.copyOfRange(command, 1, command.length);
            EcuRun run = new EcuRun(bp);
            context.getLinkManager().submit(() -> {
                // The ECU answers OK whatever the command did; the trims are read back to confirm it.
                boolean ok;
                try {
                    ok = run.lasts() && IoHelper.checkResponseCode(bp.executeCommand((char) (command[0] & 0xFF),
                        payload, VeLtftTrims.RESET_COMMAND));
                } catch (RuntimeException e) {
                    ok = false;
                }
                boolean answer = ok;
                SwingUtilities.invokeLater(() -> result.accept(answer && run.lasts()));
            });
        }

        /**
         * [tag:ve_lean_rescue] One chunk write of zero bytes to one trim cell, sent once on the link: no retry, and a
         * failure does not close the link (the burn path's write retries until it gives up and closes it).
         */
        @Override
        public void zeroTrimCell(VeLtftTrims.ZeroCell cell, java.util.function.BooleanSupplier stillWanted,
                                 Consumer<Boolean> result) {
            BinaryProtocol bp = live();
            if (bp == null || context.getLinkManager().isRemoteSupportOperator()) {
                result.accept(false);
                return;
            }
            EcuRun run = new EcuRun(bp);
            context.getLinkManager().submit(() -> {
                if (!run.lasts() || !mayWrite() || !stillWanted.getAsBoolean()) {
                    // Another link or a restart, a write no longer allowed, Stop, the engine stopping or a read grown
                    // too old while it waited on the link: not sent.
                    SwingUtilities.invokeLater(() -> result.accept(null));
                    return;
                }
                boolean ok;
                try {
                    byte[] packet = com.rusefi.io.commands.WriteCommand.getWritePacket(bp, cell.bytes, 0, cell.offset,
                        cell.bytes.length, cell.page);
                    byte[] response = bp.executeCommand(com.rusefi.config.generated.Integration.TS_CHUNK_WRITE_COMMAND,
                        packet, "clear trim");
                    ok = IoHelper.checkResponseCode(response) && response.length == 1;
                } catch (RuntimeException e) {
                    ok = false;
                }
                boolean answer = ok;
                SwingUtilities.invokeLater(() -> result.accept(answer));
            });
        }

        /**
         * [tag:ve_keep_armed] One chunk write of the bytes the console's copy of the ECU's RAM holds, sent once on the
         * link, as {@link #zeroTrimCell}: no retry, and a refused or lost answer does not close the link (a send that
         * fails while the link is put back in step does, see {@link #inStep}). It passes the console's
         * copy of the RAM and its burn flag by: the bytes are already there. Without an answer in
         * {@link VeKeepArmed#ANSWER_MILLIS} it puts the link back in step before the link is free
         * ({@link #inStep}).
         */
        @Override
        public void keepArmed(int offset, byte[] bytes, java.util.function.BooleanSupplier stillWanted,
                              Consumer<VeKeepArmed.Answer> result) {
            BinaryProtocol bp = live();
            if (bp == null || context.getLinkManager().isRemoteSupportOperator()) {
                result.accept(null);
                return;
            }
            byte[] sent = bytes.clone();
            EcuRun run = new EcuRun(bp);
            context.getLinkManager().submit(() -> {
                // On the link's thread, which alone changes the console's copy of the RAM: the bytes sent are the ones
                // it holds now.
                ConfigurationImage ram = bp.getControllerConfiguration();
                if (!run.lasts() || !mayWrite() || !stillWanted.getAsBoolean() || bp.isClosed() || ram == null
                        || ram.getSize() < offset + sent.length
                        || !Arrays.equals(ram.getRange(offset, sent.length), sent)) {
                    SwingUtilities.invokeLater(() -> result.accept(null));
                    return;
                }
                VeKeepArmed.Answer answer;
                try {
                    byte[] packet = com.rusefi.io.commands.WriteCommand.getWritePacket(bp, sent, 0, offset,
                        sent.length, 0);
                    byte[] response = bp.executeCommand(com.rusefi.config.generated.Integration.TS_CHUNK_WRITE_COMMAND,
                        packet, "keep tuning detector armed", VeKeepArmed.ANSWER_MILLIS);
                    // An answer of other than one byte is a stale one to something else: the write's own is still due.
                    answer = response == null || response.length != 1
                        ? inStep(bp, offset, sent.length, System.currentTimeMillis()) : VeKeepArmed.Answer.of(response);
                } catch (RuntimeException e) {
                    answer = VeKeepArmed.Answer.UNANSWERED;
                }
                VeKeepArmed.Answer said = answer;
                SwingUtilities.invokeLater(() -> result.accept(run.lasts() ? said : null));
            });
        }

        /**
         * [tag:ve_keep_armed_in_step] After a keep-armed write got no answer in {@link VeKeepArmed#ANSWER_MILLIS}, on
         * the link's thread before anything else may use the link: a request that sends nothing else would read the
         * write's late answer as its own (the link drops pending bytes only before it sends). This sends one page
         * read of the keep-armed cell itself, whose answer is longer than any chunk write's, and reads answers until
         * its own came or {@link VeKeepArmed#IN_STEP_MILLIS} are up. The ECU answers in order: a one-byte answer before
         * it is the write's late one, and once the read's own answer is in nothing older is still on its way. The page
         * read is read-only and changes nothing in the ECU (the CRC check would run the firmware's configuration
         * wizard). Time up without the read's answer: the link is stalled, as for any request of the console after its
         * time; a one-byte answer read meanwhile stands, else the try counts as not taken. A closed stream ends the wait
         * at once, and a send or read that fails closes the stream, as the console does for its own requests
         * ({@code BinaryProtocol.doExecute}): a link whose send failed is not in step, and a closed one reconnects.
         * @param from when the answer time ran out, or a stale answer came: the time to put the link in step counts
         *             from then
         * @return what the ECU said to the keep-armed write
         */
        private VeKeepArmed.Answer inStep(BinaryProtocol bp, int offset, int size, long from) {
            char read = com.rusefi.config.generated.Integration.TS_READ_COMMAND;
            com.rusefi.io.IoStream stream = bp.getStream();
            byte[] request = BinaryProtocol.getFullRequest((byte) read, bp.smartPacketPrefix(0, offset, size));
            VeKeepArmed.Answer late = VeKeepArmed.Answer.UNANSWERED;
            try (com.rusefi.io.OwnerMutationGate.Permit ignored =
                     context.getLinkManager().enterBinaryCommandForDispatch(null, read)) {
                if (stream.isClosed()) {
                    return late;
                }
                stream.sendPacket(request);
                while (System.currentTimeMillis() - from < VeKeepArmed.IN_STEP_MILLIS) {
                    byte[] packet;
                    synchronized (stream.getIoLock()) {
                        packet = stream.getDataBuffer().getPacket(VeKeepArmed.IN_STEP_MILLIS,
                            "keep tuning detector armed: in step", from);
                    }
                    if (packet == null) {
                        if (stream.isClosed()) {
                            return late;
                        }
                        continue;
                    }
                    if (packet.length == size + 1) {
                        // The read's own answer: the link is in step.
                        return late;
                    }
                    if (packet.length == 1 && late == VeKeepArmed.Answer.UNANSWERED) {
                        // The ECU answers in order: the first one-byte answer is the write's, a later one the read's.
                        late = VeKeepArmed.Answer.of(packet);
                    }
                }
            } catch (java.io.IOException e) {
                stream.close();
                return VeKeepArmed.Answer.UNANSWERED;
            } catch (RuntimeException e) {
                return VeKeepArmed.Answer.UNANSWERED;
            }
            // A one-byte answer read meanwhile was the ECU's word to the write.
            return late;
        }

        /**
         * [tag:ve_trim_clear_save_owed] The save command, sent once on the link in its turn, so it is ahead of a Burn
         * asked for after it. Only the ECU's own OK counts: the console's text command queue would send it over
         * whatever link is up by then, and confirms it also where the link closed without an answer.
         */
        @Override
        public void saveTrims(Consumer<Boolean> result) {
            BinaryProtocol bp = live();
            if (bp == null) {
                result.accept(false);
                return;
            }
            EcuRun run = new EcuRun(bp);
            context.getLinkManager().submit(() -> {
                boolean ok = false;
                try {
                    if (run.lasts()) {
                        byte[] response = bp.executeCommand(com.rusefi.config.generated.Integration.TS_EXECUTE,
                            BinaryProtocol.getTextCommandBytesOnlyText(VeLtftTrims.SAVE_COMMAND), "save trims");
                        ok = IoHelper.checkResponseCode(response) && response.length == 1;
                    }
                } catch (RuntimeException e) {
                    ok = false;
                }
                boolean answer = ok;
                SwingUtilities.invokeLater(() -> result.accept(answer && run.lasts()));
            });
        }
    }

    /** Settings key prefix of a sample filter's limit, followed by the filter's INI name. */
    static final String FILTER_KEY = VeFilterRow.KEY;

    /** A finite number, or NaN for a missing or damaged one. */
    static double savedNumber(@Nullable String text) {
        if (text == null) {
            return Double.NaN;
        }
        try {
            double value = Double.parseDouble(text);
            return Double.isFinite(value) ? value : Double.NaN;
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }

    private final class Preview {
        final VeAutotune tune;
        private final int index;
        /** The latest readings with the channels' names, for the Details window. */
        final JLabel readings = new JLabel();
        /** The latest frame could be learned from. */
        boolean valid;
        /** [tag:ve_both_done] Since when, on {@link #statusClock}, a reason of the moment stands; NaN for none. */
        double blockedSince = Double.NaN;
        /** [tag:ve_readout_smoothing] The card's calmed big number. */
        final VeReadoutSmoother readout = new VeReadoutSmoother(readoutMode());
        /** The same number calmed as in Normal, whatever the setting, for {@link #onTarget}. */
        final VeReadoutSmoother calm = new VeReadoutSmoother(VeReadoutSmoother.Mode.NORMAL);
        /** [tag:ve_card_on_target] Whether the card is green, and what it adds to "learning". */
        final VeStatus.OnTarget onTarget = new VeStatus.OnTarget();

        Preview(VeAutotune tune, int index) {
            this.tune = tune;
            this.index = index;
            readings.setText(tune.stopMessage());
        }

        boolean update(Map<String, Double> frame) {
            valid = !frame.isEmpty() && tune.preview(frame, engine.liveReason, engine.liveWideband[index]);
            String stop = tune.stopMessage();
            if (stop != null) {
                readings.setText(stop);
            } else if (frame.isEmpty()) {
                readings.setText("Waiting for " + tune.map.getLambdaChannel() + " and "
                    + tune.map.getEgoCorrectionChannel());
            } else {
                // While the tune adds fuel for temperature, the target live tuning aims at as well; while the readings
                // are held for warm-up enrichment nothing is aimed at, so the target alone ([tag:ve_wait_for_warm]).
                String aims = shownEnrichment.shown() && !shownEnrichment.waiting() && tune.desired > 0
                    ? String.format(Locale.ROOT, " (aims at %.3f)", shownEnrichment.effective(tune.desired)) : "";
                readings.setText(String.format(Locale.ROOT, "%s  %.3f     Target  %.3f%s     EGO  %.1f%%     %s",
                    tune.map.getLambdaChannel(), tune.measured, tune.desired, aims, tune.ego,
                    valid ? "" : tune.reason.text));
            }
            return valid;
        }

        /**
         * What the cell offers, for every view, count, list and text. [tag:ve_after_stop] While the views show the live
         * session ({@link #sessionIndex}), after its Stop too, as live tuning judges it: the ECU's learned trims are not
         * part of what the cell needs. Else as Apply's plan has it, which moves those trims into the VE.
         */
        VeCellProposal proposal(int row, int col) {
            int session = sessionIndex(tune);
            if (session < 0) {
                return tune.shownProposal(row, col);
            }
            return liveActive() ? writer.session.shownProposal(session, row, col)
                : writer.session.stoppedProposal(session, row, col, newerTrims(tune));
        }
    }

    /** The tables' cells as the table view shows them. */
    private final class Cells implements VeTableCells.Source {
        @Override
        public int count() {
            return previews.size();
        }

        @Override
        public VeAutotune tune(int table) {
            return previews.get(table).tune;
        }

        @Override
        public VeCellProposal proposal(int table, int row, int col) {
            return previews.get(table).proposal(row, col);
        }

        @Override
        public double sinceStart(int table, int row, int col) {
            int session = sessionIndex(tune(table));
            return session < 0 ? Double.NaN : writer.session.fuelChange(session, row, col);
        }

        @Override
        public boolean live() {
            return liveActive();
        }

        @Override
        public VeLimits limits() {
            return limits;
        }

        @Override
        public boolean handEdited(int table, int row, int col) {
            int session = sessionIndex(tune(table));
            return session >= 0 && writer.session.handEdited(session, row, col);
        }

        @Override
        public boolean takesNoFuelOut(int table) {
            int session = sessionIndex(tune(table));
            return session >= 0 && writer.session.removalStop(session) != null;
        }

        /** The session's own table only: {@link #sessionIndex} finds one it does not write as well. */
        @Override
        public boolean notChosen(int table) {
            int session = liveActive() ? writer.session.tunes.indexOf(tune(table)) : -1;
            return session >= 0 && !writer.session.writable(session);
        }

        @Override
        public double dueShare(int table, int row, int col) {
            int session = sessionIndex(tune(table));
            return liveActive() && session >= 0 ? writer.session.dueShare(session, row, col) : Double.NaN;
        }

        @Override
        public double ecuTrim(int table, int row, int col) {
            return clearUnread(table, row, col) ? Double.NaN : trimNow(tune(table), row, col);
        }

        @Override
        public double lastTrim(int table, int row, int col) {
            VeAutotune tune = tune(table);
            double[][] bank = newerTrims(tune);
            int session = sessionIndex(tune);
            if (clearUnread(table, row, col)) {
                return 0;
            }
            if (bank == null && session >= 0) {
                bank = writer.session.lastTrims(session);
            }
            return bank == null ? tune.trim(row, col) : bank[row][col];
        }

        /** [tag:ve_lean_rescue] A clear sent this cell a 0, and no trims were read since: its trim is not known. */
        private boolean clearUnread(int table, int row, int col) {
            int session = trimClear == null ? -1 : sessionIndex(tune(table));
            return session >= 0 && trimClear.unread(session, row, col);
        }

        @Override
        public double leftTrim(int table, int row, int col) {
            int session = trimsCounted() && loopHeldOff() ? sessionIndex(tune(table)) : -1;
            // A clear that waits for a moment only, and Stop, change nothing here ([tag:ve_after_stop]).
            if (session < 0 || clearsTrims() && trimClear != null && !trimClear.stuck()
                    && writer.session.writable(session)) {
                return 0;
            }
            // [tag:ve_trim_other_load] On another load no read tells the cell's trim, only its own readings.
            double trim = trimsOnOtherLoad() ? tune(table).floorAppliedTrim(row, col) : lastTrim(table, row, col);
            // Within the band the cylinder still reads on target with it.
            return trim <= VeLeanRescue.MAX_APPLIED_TRIM
                && 1 / (1 + trim) - 1 > tune(table).doneWithin(row, 1, limits) ? trim : 0;
        }

        @Override
        public boolean leftTrimComesBack(int table, int row, int col) {
            int session = sessionIndex(tune(table));
            return trimsOnOtherLoad() || session >= 0 && (writer.session.ecuRelearns(session, row, col)
                || writer.session.relearnsAfterStop(session, row, col));
        }

        @Override
        public boolean trimsOnOtherLoad() {
            return trimsCounted() && !trimsFitVe();
        }

        @Override
        public boolean closedLoopOn() {
            return VeAutotunePane.this.closedLoopOn();
        }

        @Override
        public boolean anyHandEdited() {
            for (int table = 0; table < count(); table++) {
                if (sessionIndex(tune(table)) >= 0) {
                    return writer.session.anyHandEdited();
                }
            }
            return false;
        }

        @Override
        public long stamp() {
            // A preview after a stopped session shows the preview's proposal instead of the session.
            return (writer == null ? 0 : 31L * System.identityHashCode(writer) + writer.session.writes
                + (previewed ? 1L << 40 : 0)) + 1009L * marks.version();
        }

        @Override
        public VeCellMemory.Mark remembered(int table, int row, int col) {
            VeAutotune tune = tune(table);
            return marks.at(tune.ve.field.getName(), row, col, tune.ve.values[row][col]);
        }

        @Override
        public int clearMarks(int table, @Nullable List<int[]> cells) {
            int cleared = marks.clear(tune(table).ve.field.getName(), cells);
            flushMarks();
            return cleared;
        }
    }

    /** The readings line of one table, for tests. */
    String readingsForUnitTest(int table) {
        return previews.get(table).readings.getText();
    }
}
