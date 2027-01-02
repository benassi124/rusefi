package com.rusefi.ui.widgets.tune;

import com.rusefi.core.preferences.storage.Node;
import com.rusefi.ui.util.WrapLayout;
import com.rusefi.ui.widgets.SegmentedControl;
import org.jetbrains.annotations.Nullable;

import javax.swing.*;
import java.awt.*;
import java.awt.event.ActionEvent;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * VE Autotune's tables: which cylinder (Rear, Front or Both), which view (VE, Change %, AFR error, Data, To do), a legend of the cell
 * marks with their counts, and locking of cells. Both cylinders sit side by side when every value stays readable,
 * one above the other when the height allows it, and otherwise Both is unavailable and says why. The choices are
 * saved with the pane's settings. [tag:ve_joint_table] In the To do view one joint table stands for both cylinders where
 * two do not fit, so there Both is always available for two tables whose cells are alike. Locks are kept per table until
 * the console closes or {@link #forgetLocks} (an ECU with another tune or other firmware); they act at once, also while
 * live tuning writes.
 */
final class VeTableView extends JPanel {
    /** The Data view's tooltip: whose data its seconds count. */
    static final String DATA_TIP = "Seconds of steady running each cell collected, a changed cell's"
        + VeTableCells.SINCE_CHANGE;
    static final String CYLINDERS_KEY = "table_cylinders";
    static final String VIEW_KEY = "table_view";
    static final String BOTH = "both";
    private static final int GAP = 12;

    private final Node settings;
    private final Runnable save;
    private LongSupplier clock;
    @Nullable
    private VeTableCells cells;
    final List<VeCellGrid> grids = new ArrayList<>();
    /** [tag:ve_joint_table] One table for both cylinders, never one of {@link #grids}; null where their cells differ. */
    @Nullable
    VeCellGrid joint;
    /** Locked cells per VE field, kept across a new set of tables of the same tune. */
    private final Map<String, boolean[][]> locks = new HashMap<>();
    final JToggleButton[] cylinders = {segment("Rear"), segment("Front"),
        segment("Both")};
    private final SegmentedControl cylinderSwitch = new SegmentedControl(cylinders);
    final Map<VeTableCells.View, JToggleButton> views = new EnumMap<>(VeTableCells.View.class);
    /** What the values of the view mean, with their unit. */
    final JLabel caption = new JLabel() {
        /** [tag:ve_joint_table] As wide with the joint table as with two, so that which one shows moves no table. */
        @Override
        public Dimension getPreferredSize() {
            Dimension size = super.getPreferredSize();
            if (joint != null && view == VeTableCells.View.TODO) {
                FontMetrics metrics = getFontMetrics(getFont());
                size.width += Math.max(metrics.stringWidth(JOINT_CAPTION), metrics.stringWidth(TO_DO_CAPTION))
                    - metrics.stringWidth(getText());
            }
            return size;
        }
    };
    final Action lock = new AbstractAction("Lock cells") {
        @Override
        public void actionPerformed(ActionEvent e) {
            lock(true);
        }
    };
    final Action unlock = new AbstractAction("Unlock") {
        @Override
        public void actionPerformed(ActionEvent e) {
            lock(false);
        }
    };
    final JButton lockButton = new JButton(lock);
    /** [tag:ve_cell_marks] The context menu's item for the selected cells. */
    static final String CLEAR_MARKS = "Clear touched marks";
    /** [tag:ve_cell_marks] The context menu's item for every cell of the tables shown. */
    static final String CLEAR_ALL_MARKS = "Clear all touched marks\u2026";
    /**
     * [tag:ve_cell_marks] Clears the touched marks of the selected cells, or with none selected of every cell of the
     * tables shown after a question that names the count. The VE stays as it is; Done is this session's judgement and
     * goes with Reset data, not here. In the tables' context menu: the choices row has no room for another button.
     */
    final Action clearMarks = new AbstractAction(CLEAR_MARKS) {
        @Override
        public void actionPerformed(ActionEvent e) {
            clearMarks(false);
        }
    };
    /** [tag:ve_cell_marks] Every cell of the tables shown, after a question that names the count. */
    final Action clearAllMarks = new AbstractAction(CLEAR_ALL_MARKS) {
        @Override
        public void actionPerformed(ActionEvent e) {
            clearMarks(true);
        }
    };
    /** Asks before every mark of the tables shown is cleared; tests answer themselves. */
    VeLiveWindow.Confirm clearConfirm = (parent, text) -> JOptionPane.showConfirmDialog(parent, text, CLEAR_MARKS,
        JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE) == JOptionPane.YES_OPTION;
    final Map<VeTableCells.Mark, JLabel> legend = new EnumMap<>(VeTableCells.Mark.class);
    /**
     * The legend of the thin frame of a cell whose fuel changed since Start. The Rear and Front buttons have the number,
     * the done cells among them too; a tune with one VE table has no such buttons, so the number stands here.
     */
    final JLabel changedLegend = new LegendLabel(CHANGED, VeCellMarks.changedIcon());
    /** The Change % view's two-sided scale: "Less fuel", the colours from orange through 0 to blue, "more fuel". */
    final JLabel changeKey = new LegendLabel(LESS_FUEL, new ScaleIcon());
    static final String CHANGED = "Changed";
    /** [tag:ve_cell_need] The To do view's five looks, in place of the scale's key; the cockpit counts the cells. */
    final Map<VeCellNeed.Look, JLabel> needLegend = new EnumMap<>(VeCellNeed.Look.class);
    /** From when a cell is listed as one to ride more, of the tooltips of {@link #needLegend}. */
    static final String RIDE_MORE_TIP = "Needs more steady data before it is done. A cell is listed here once it has a "
        + "quarter of the data it needs, and with less when VE Autotune changed it or it is at high load.";
    static final String NO_DATA_TIP = "Little or no steady data: less than a quarter of what the cell needs.";
    /** Why a cell is hatched. */
    static final String CANNOT_TIP = "Locked, in the lugging corner with no data, at its session limit, or its table "
        + "is not being tuned.";
    /** [tag:ve_joint_table] What the letters of the joint table say, as its cells show them; shown with it only. */
    final JLabel lettersLegend = new LegendLabel(NEEDS_WORK, new LettersIcon());
    static final String NEEDS_WORK = "needs work";
    /** From the left, with {@link VeTableCells.Mark#WRITTEN} last: the mark that comes and goes moves no other. */
    final JPanel legendPanel = new JPanel(new WrapLayout(FlowLayout.LEADING, 6, 0));
    final JPanel area = new JPanel(new Arrangement());
    /** Says in the empty area where the tables come from, quietly, while there are none. */
    final JLabel placeholder = new JLabel(PLACEHOLDER, SwingConstants.CENTER);
    static final String PLACEHOLDER = "The VE table appears here once Tuning has read the tune.";
    /** The choices and the legend above the tables. */
    private final JComponent bar;
    /** Cylinders, view, caption and the lock. */
    final JPanel choices;
    private VeTableCells.View view;
    /** The saved choice: a cylinder's index or {@link #BOTH}. */
    private String choice;
    /** What the area shows: a cylinder's index, or -1 for both. */
    private int shown;
    /** Both sit side by side; else one above the other. */
    private boolean sideBySide;
    /** The grid whose selection the lock acts on. */
    @Nullable
    private VeCellGrid active;

    VeTableView(Node settings, Runnable save) {
        this(settings, save, System::currentTimeMillis);
    }

    VeTableView(Node settings, Runnable save, LongSupplier clock) {
        super(new BorderLayout(0, 4));
        this.settings = settings;
        this.save = save;
        this.clock = clock;
        view = savedView(settings.getProperty(VIEW_KEY, null));
        choice = savedCylinders(settings.getProperty(CYLINDERS_KEY, null));
        ButtonGroup cylinderGroup = new ButtonGroup();
        for (int i = 0; i < cylinders.length; i++) {
            String value = i == 2 ? BOTH : Integer.toString(i);
            leaveKeyboard(cylinders[i]);
            cylinderGroup.add(cylinders[i]);
            cylinders[i].addActionListener(e -> choose(value));
        }
        cylinders[2].getAccessibleContext().setAccessibleName("Both cylinders");
        ButtonGroup viewGroup = new ButtonGroup();
        List<JToggleButton> viewButtons = new ArrayList<>();
        for (VeTableCells.View option : VeTableCells.View.values()) {
            JToggleButton button = segment(option.label);
            viewGroup.add(button);
            button.addActionListener(e -> setView(option));
            leaveKeyboard(button);
            views.put(option, button);
            viewButtons.add(button);
        }
        views.get(VeTableCells.View.VE).setToolTipText("The VE that is in the ECU, or will be after Apply");
        setTip(views.get(VeTableCells.View.CHANGE), "How much each cell's fuel changed since Start, or would "
            + "change with Apply: blue and + for more fuel, orange and - for less");
        views.get(VeTableCells.View.ERROR).setToolTipText(ERROR_TIP);
        views.get(VeTableCells.View.DATA).setToolTipText(DATA_TIP);
        views.get(view).setSelected(true);
        setTip(lockButton, lockTip());
        // Disabled reads as disabled also on the dark theme, as the pane's other quiet buttons ([style]Button.veAction).
        lockButton.putClientProperty(com.formdev.flatlaf.FlatClientProperties.STYLE_CLASS, "veAction");
        // [tag:ve_arrangement_choice] As wide as its text: "Unlock" in the look's least width would count as wider.
        lockButton.putClientProperty(com.formdev.flatlaf.FlatClientProperties.MINIMUM_WIDTH, 0);
        leaveKeyboard(lockButton);
        lock.setEnabled(false);
        unlock.setEnabled(false);
        setTip(changedLegend, CHANGED_TIP);
        changedLegend.setVisible(false);
        changeKey.setHorizontalTextPosition(SwingConstants.LEADING);
        setTip(changeKey, CHANGE_KEY_TIP);
        changeKey.getAccessibleContext().setAccessibleName(LESS_FUEL + " to " + MORE_FUEL);
        changeKey.setVisible(false);
        legendPanel.add(changeKey);
        for (VeCellNeed.Look look : VeCellNeed.Look.values()) {
            JLabel label = new LegendLabel(look.label, VeCellMarks.icon(look));
            needLegend.put(look, label);
            legendPanel.add(label);
            label.setVisible(false);
        }
        setTip(needLegend.get(VeCellNeed.Look.RIDE_MORE), RIDE_MORE_TIP);
        setTip(needLegend.get(VeCellNeed.Look.NO_DATA), NO_DATA_TIP);
        setTip(needLegend.get(VeCellNeed.Look.CANNOT), CANNOT_TIP);
        legendPanel.add(lettersLegend);
        lettersLegend.setVisible(false);
        for (VeTableCells.Mark mark : VeTableCells.Mark.values()) {
            if (mark == VeTableCells.Mark.WRITTEN) {
                legendPanel.add(changedLegend);
            }
            JLabel label = new LegendLabel(legendText(mark.label, 0, numbered(mark)), VeCellMarks.icon(mark));
            setTip(label, markTip(mark));
            legend.put(mark, label);
            legendPanel.add(label);
            label.setVisible(false);
        }
        // One row when the choices and the whole legend fit, else two; marks coming and going never change that.
        choices = new JPanel(new ChoicesLayout());
        SegmentedControl viewSwitch = new SegmentedControl(viewButtons.toArray(new JToggleButton[0]));
        cylinderSwitch.setLayout(new SegmentRow());
        viewSwitch.setLayout(new SegmentRow());
        choices.add(cylinderSwitch);
        choices.add(viewSwitch);
        choices.add(caption);
        choices.add(lockButton);
        bar = new Bar(choices, legendPanel);
        add(bar, BorderLayout.NORTH);
        add(area, BorderLayout.CENTER);
        setSource(null);
    }

    /**
     * [tag:ve_arrow_keys] A click on this button leaves the keyboard in a table that has it, so the arrows go on there.
     * From anywhere else it takes the keyboard: a limit being typed in a field counts then, and Enter presses no Stop.
     */
    private void leaveKeyboard(AbstractButton button) {
        // The pointer comes and the press begins before the look asks whether the button may have the keyboard.
        button.getModel().addChangeListener(e -> button.setRequestFocusEnabled(withKeyboard() == null));
    }

    /**
     * A segment of the shared control whose text stays readable while it is not chosen; only a segment that cannot be
     * chosen keeps the faint text, so the two look different.
     */
    static JToggleButton segment(String text) {
        JToggleButton button = SegmentedControl.segment(text);
        // A segment that cannot be chosen (Both on a narrow pane) fades further, also on the dark theme
        // ([style]ToggleButton.veSegment).
        button.putClientProperty(com.formdev.flatlaf.FlatClientProperties.STYLE_CLASS, "veSegment");
        // The shared control paints every unchosen segment faint whenever it sets its look.
        button.addPropertyChangeListener("foreground", e -> readable(button));
        readable(button);
        // [tag:ve_arrow_keys] The look's own arrows only light the next segment: the switch would name a view or a
        // cylinder that does not show.
        for (String key : new String[]{"LEFT", "UP", "RIGHT", "DOWN"}) {
            int by = "LEFT".equals(key) || "UP".equals(key) ? -1 : 1;
            button.getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke(key), key);
            button.getActionMap().put(key, new AbstractAction() {
                @Override
                public void actionPerformed(ActionEvent e) {
                    step(button, by);
                }
            });
        }
        return button;
    }

    /** Chooses the segment beside this one, as a click does, and gives it the keyboard; nothing at the end. */
    private static void step(JToggleButton from, int by) {
        Container row = from.getParent();
        int place = row.getComponentZOrder(from) + by;
        if (place < 0 || place >= row.getComponentCount() || !row.getComponent(place).isEnabled()) {
            return;
        }
        JToggleButton next = (JToggleButton) row.getComponent(place);
        next.requestFocusInWindow();
        next.doClick(0);
    }

    private static void readable(JToggleButton button) {
        Color text = UIManager.getColor("Label.foreground");
        if (!button.isSelected() && text != null && !text.equals(button.getForeground())) {
            button.setForeground(text);
        }
    }

    /** The longest hover text that stays one line: about as wide as {@link VeLiveWindow#html} wraps a longer one. */
    static final int LONGEST_LINE = 120;

    /**
     * Sets a part's hover text, wrapped where it is long; a screen reader gets the words alone. Each by itself: a
     * button's action changes the hover text and leaves the words of a screen reader.
     */
    private static void setTip(JComponent part, @Nullable String text) {
        String tip = text == null || text.length() <= LONGEST_LINE ? text : VeLiveWindow.html(text);
        if (!java.util.Objects.equals(tip, part.getToolTipText())) {
            part.setToolTipText(tip);
        }
        if (!java.util.Objects.equals(text, part.getAccessibleContext().getAccessibleDescription())) {
            part.getAccessibleContext().setAccessibleDescription(text);
        }
    }

    static String lockTip() {
        return "Keep the VE of the selected cells as it is (key L). Locks last until the console closes, or until an "
            + "ECU with another tune or other firmware is connected. Loading a tune into Tuning keeps them.";
    }

    static String markTip(VeTableCells.Mark mark) {
        return markTip(mark, VeLimits.DEFAULTS);
    }

    /** @param limits the done tolerance comes from them ([tag:ve_autotune_done_within]) */
    static String markTip(VeTableCells.Mark mark, VeLimits limits) {
        return markTip(mark, limits, null);
    }

    /**
     * @param table the table shown, whose first warning row names the load ([tag:ve_warning_rows_text]); null names the
     * MAP value of the limits
     */
    static String markTip(VeTableCells.Mark mark, VeLimits limits, @Nullable VeAutotune table) {
        switch (mark) {
            case TOUCHED:
                return TOUCHED_TIP;
            case DONE:
                double within = limits.doneWithinPercent;
                double deadband = VeAutotune.DEADBAND * 100;
                return "Done: reads within ± " + VeLimits.number(within) + " % AFR error of its target, so it is left "
                    + "alone" + (within > deadband + 1e-9 ? "; " + VeLimits.warningFrom(VeLimits.warningLoad(table,
                    limits)) + ", a lean cell only within ± "
                    + VeLimits.number(deadband) + " %" : "");
            case LIMITED:
                return "Limited: needs more change than one update may make, or the ECU's trim holds it; points up "
                    + "for more fuel, down for less";
            case SESSION_LIMIT:
                return "Session limit: the cell's fuel changed as far as one session may";
            case HELD:
                // [tag:ve_reversion_adds_fuel] True for every kind of held cell; the cell's own tooltip says which.
                return "Held: exhaust reversion keeps fuel from being taken out here; point at the cell to see why";
            case LOCKED:
                return "Locked: the cell keeps its VE";
            default:
                return "Just written to the ECU: a solid frame that fades. Then the cell shows whether it is done or "
                    + "changed since Start";
        }
    }

    static VeTableCells.View savedView(@Nullable String saved) {
        for (VeTableCells.View option : VeTableCells.View.values()) {
            if (option.key.equals(saved)) {
                return option;
            }
        }
        return VeTableCells.View.VE;
    }

    static String savedCylinders(@Nullable String saved) {
        return "0".equals(saved) || "1".equals(saved) ? saved : BOTH;
    }

    /** "Rear" or "Front" from the table's title, else the title. */
    static String cylinderName(String title) {
        String lower = title.toLowerCase(Locale.ROOT);
        if (lower.contains("rear")) {
            return "Rear";
        }
        if (lower.contains("front")) {
            return "Front";
        }
        return title;
    }

    VeTableCells.View view() {
        return view;
    }

    /** In milliseconds, for the tables there are too. */
    void setClockForTests(LongSupplier clock) {
        this.clock = clock;
    }

    @Nullable
    VeTableCells cells() {
        return cells;
    }

    /** What the cells go by changed: they are taken again at the next refresh, where there are tables. */
    void takeCellsAgain() {
        if (cells != null) {
            cells.invalidate();
        }
    }

    int tableCount() {
        return grids.size();
    }

    /** New tables: locks kept for this tune apply to them again. Null shows none. */
    void setSource(@Nullable VeTableCells.Source source) {
        grids.clear();
        area.removeAll();
        active = null;
        alone = 0;
        joint = null;
        jointShows = false;
        cells = source == null || source.count() == 0 ? null : new VeTableCells(source,
            () -> clock.getAsLong());
        if (cells != null) {
            for (int t = 0; t < source.count(); t++) {
                VeAutotune tune = source.tune(t);
                boolean[][] kept = locks.get(tune.ve.field.getName());
                if (kept != null && kept.length == tune.ve.y.length && kept[0].length == tune.ve.x.length) {
                    for (int row = 0; row < kept.length; row++) {
                        for (int col = 0; col < kept[row].length; col++) {
                            if (kept[row][col]) {
                                tune.setLocked(row, col, true);
                            }
                        }
                    }
                }
                VeCellGrid grid = new VeCellGrid(cells, t, cylinderName(tune.ve.title), lock, unlock, clearMarks, clearAllMarks);
                grid.setView(view);
                grid.table.addFocusListener(new FocusAdapter() {
                    @Override
                    public void focusGained(FocusEvent e) {
                        active = grid;
                        updateLock();
                    }
                });
                grid.table.getSelectionModel().addListSelectionListener(e -> {
                    active = grid;
                    updateLock();
                });
                grid.table.getColumnModel().getSelectionModel().addListSelectionListener(e -> {
                    active = grid;
                    updateLock();
                });
                grids.add(grid);
                area.add(grid);
            }
            if (grids.size() == 2) {
                cylinders[0].setText(grids.get(0).name);
                cylinders[1].setText(grids.get(1).name);
                addJoint(source.tune(0), source.tune(1));
            }
        }
        if (cells == null) {
            area.add(placeholder);
        }
        // Without tables there is no legend: its row would only take height from the checklist above.
        ((Bar) bar).setLegendRow(cells != null);
        showChangeKey();
        cylinderSwitch.setVisible(grids.size() > 1);
        lockButton.setVisible(cells != null);
        updateLock();
        refresh();
        area.revalidate();
        area.repaint();
    }

    /** [tag:ve_joint_table] Only for two tables whose cells are alike and whose names two letters tell apart. */
    private void addJoint(VeAutotune first, VeAutotune second) {
        String one = grids.get(0).name;
        String other = grids.get(1).name;
        if (!first.ve.sameCells(second.ve) || !first.loadUnit.equals(second.loadUnit)
            || !VeJointNeed.tellApart(one, other)) {
            return;
        }
        joint = VeCellGrid.joint(cells, one, other, lock, unlock, clearMarks, clearAllMarks);
        joint.showTitle(false);
        joint.setVisible(false);
        area.add(joint);
        String[] letters = VeJointNeed.letters(one, other);
        setTip(lettersLegend, "A letter names the cylinder that still needs work: " + letters[1] + " for " + one
            + ", " + letters[2] + " for " + other + ". Green: both are done.");
        lettersLegend.getAccessibleContext().setAccessibleName(letters[1] + " or " + letters[2] + " " + NEEDS_WORK);
    }

    /** The text of stored cell [row][col] in a view, taken fresh, for tests. */
    String textForUnitTest(int table, VeTableCells.View view, int row, int col) {
        cells.invalidate();
        refresh();
        return cells.tables[table].text(view, row, col);
    }

    /** Another ECU's tune: no lock carries over. */
    void forgetLocks() {
        locks.clear();
    }

    /** [tag:ve_trim_debt_ecu] {@link #forgetLocks} where the tables on the screen stay for the other ECU. */
    void unlockShown() {
        if (cells == null) {
            return;
        }
        for (VeCellGrid grid : grids) {
            VeAutotune tune = cells.source().tune(grid.index);
            for (int row = 0; row < tune.ve.y.length; row++) {
                for (int col = 0; col < tune.ve.x.length; col++) {
                    if (tune.isLocked(row, col)) {
                        tune.setLocked(row, col, false);
                    }
                }
            }
        }
        cells.invalidate();
        refresh();
        updateLock();
    }

    /** The running point of every table, from the newest frame; an empty frame clears it. */
    void setPoints(Map<String, Double> frame) {
        long now = clock.getAsLong();
        for (VeCellGrid grid : grids) {
            VeAutotune tune = cells.source().tune(grid.index);
            double rpm = frame.isEmpty() ? Double.NaN : tune.ve.xValue(frame);
            double load = frame.isEmpty() ? Double.NaN : tune.ve.yValue(frame);
            grid.setPoint(rpm, load, now);
            if (joint != null && grid.index == 0) {
                joint.setPoint(rpm, load, now);
            }
        }
    }

    /**
     * Every frame of a batch for the cell target box's steadied point, on the frames' own clock; no frames (stale data)
     * clears it.
     */
    void steadyPoints(List<VeAutotuneFrame> frames) {
        for (VeCellGrid grid : grids) {
            if (frames.isEmpty()) {
                grid.clearSteadyPoint();
                continue;
            }
            VeAutotune tune = cells.source().tune(grid.index);
            for (VeAutotuneFrame frame : frames) {
                grid.steadyPoint(frame.time, tune.ve.xValue(frame.values), tune.ve.yValue(frame.values));
            }
        }
    }

    /**
     * [tag:ve_running_heading] The headings of the cell the box names stand out in every table, or in none.
     * @param on false where the box names no cell
     */
    void light(boolean on) {
        for (VeCellGrid grid : grids) {
            grid.light(on ? grid.steadyAim() : VeCellAim.NONE);
        }
        if (joint != null) {
            joint.light(on ? grids.get(0).steadyAim() : VeCellAim.NONE);
        }
    }

    /** Takes what changed and repaints only those cells; the legend and the caption follow. */
    void refresh() {
        if (cells == null) {
            caption.setText("");
            for (JLabel label : legend.values()) {
                label.setVisible(false);
            }
            changedLegend.setVisible(false);
            for (JLabel label : needLegend.values()) {
                label.setVisible(false);
            }
            lettersLegend.setVisible(false);
            return;
        }
        boolean scale = cells.refresh((table, row, col) -> {
            grids.get(table).cellChanged(row, col);
            if (jointShows) {
                joint.cellChanged(row, col);
            }
        });
        if (scale) {
            for (VeCellGrid grid : grids) {
                grid.recolour();
                grid.table.repaint();
            }
        }
        updateLegend();
        showCaption();
        showCylinderCounts();
    }

    private void showCaption() {
        boolean proposes = false;
        for (VeTableCells.Table table : cells.tables) {
            proposes |= table.proposes;
        }
        String text = jointShows ? JOINT_CAPTION
            : captionText(view, cells.tables[0].sinceStart, proposes, cells.source().anyHandEdited());
        if (!text.equals(caption.getText())) {
            caption.setText(text);
        }
    }

    /**
     * [tag:ve_changed_count] The Rear and Front buttons carry the count of cells changed this session ("Rear · 21",
     * the name alone at 0), so that the table not shown is not missed; a table written just now shows its button's
     * text bold for as long as its cells keep the just-written frame.
     */
    private void showCylinderCounts() {
        if (grids.size() != 2 || cells == null) {
            return;
        }
        for (int t = 0; t < 2; t++) {
            int changed = changedThisSession(cells, t);
            String name = grids.get(t).name;
            String text = cylinderButtonText(name, changed);
            if (!text.equals(cylinders[t].getText())) {
                cylinders[t].setText(text);
            }
            setTip(cylinders[t], changed > 0 ? changed + (changed == 1 ? " cell" : " cells") + " of the " + name
                + " table changed in this session (the VE differs from Start)" : null);
            boolean fresh = cells.count(t, VeTableCells.Mark.WRITTEN) > 0;
            java.awt.Font font = cylinders[t].getFont();
            if (font != null && font.isBold() != fresh) {
                cylinders[t].setFont(font.deriveFont(fresh ? java.awt.Font.BOLD : java.awt.Font.PLAIN));
            }
        }
    }

    /** [tag:ve_changed_count] "Rear · 21"; the name alone at 0. */
    static String cylinderButtonText(String name, int changed) {
        return changed > 0 ? name + VeCockpit.PARTS + changed : name;
    }

    /** [tag:ve_changed_count] Cells whose VE differs from Start in this session; 0 outside a session. */
    static int changedThisSession(VeTableCells cells, int table) {
        VeTableCells.Table data = cells.tables[table];
        int changed = 0;
        for (int row = 0; row < data.rows; row++) {
            for (int col = 0; col < data.cols; col++) {
                double since = cells.source().sinceStart(table, row, col);
                if (Double.isFinite(since) && Math.abs(since) > 1e-9) {
                    changed++;
                }
            }
        }
        return changed;
    }

    /**
     * A little wider than its text measures: on a screen that scales what is painted the text comes out some pixels
     * wider, and a label of the measured width would then cut its end.
     */
    private static final class LegendLabel extends JLabel {
        LegendLabel(String text, Icon icon) {
            super(text, icon, SwingConstants.LEADING);
        }

        @Override
        public Dimension getPreferredSize() {
            Dimension size = super.getPreferredSize();
            size.width = loose(size.width);
            return size;
        }

        private static int loose(int width) {
            return width + width / 32 + 1;
        }

        /** Its width with a three-digit count, where it has one. */
        int widest() {
            String text = getText();
            int digits = text.length() - text.replaceAll("[0-9]+$", "").length();
            return loose(super.getPreferredSize().width
                + (digits == 0 ? 0 : Math.max(0, 3 - digits) * getFontMetrics(getFont()).charWidth('0')));
        }
    }

    /** The cockpit counts the done cells; how many were just written says nothing. */
    private static boolean numbered(VeTableCells.Mark mark) {
        return mark != VeTableCells.Mark.DONE && mark != VeTableCells.Mark.WRITTEN;
    }

    /** A number that shows elsewhere on the screen is left out, so that each shows once. */
    private static String legendText(String label, int count, boolean numbered) {
        return numbered ? label + " " + count : label;
    }

    /**
     * The marks of the tables shown, with their count where no other place has it; a mark no cell has is left out, so no
     * legend shows without any.
     */
    private void updateLegend() {
        if (cells == null) {
            return;
        }
        List<VeCellGrid> shownGrids = shownGrids();
        VeAutotune shownTable = shownGrids.isEmpty() ? null : cells.source().tune(shownGrids.get(0).index);
        for (VeTableCells.Mark mark : VeTableCells.Mark.values()) {
            int count = 0;
            for (VeCellGrid grid : grids) {
                if (grid.isVisible()) {
                    count += cells.count(grid.index, mark);
                }
            }
            JLabel label = legend.get(mark);
            setTip(label, markTip(mark, cells.source().limits(), shownTable));
            String text = legendText(mark.label, count, numbered(mark));
            if (!text.equals(label.getText())) {
                label.setText(text);
            }
            // [tag:ve_cell_need] The To do view's own "Done" counts the same cells.
            boolean show = count > 0 && !(mark == VeTableCells.Mark.DONE && view == VeTableCells.View.TODO);
            if (label.isVisible() != show) {
                label.setVisible(show);
            }
        }
        int changed = 0;
        for (VeCellGrid grid : grids) {
            if (grid.isVisible()) {
                changed += grid.changedCount();
            }
        }
        String text = legendText(CHANGED, changed, grids.size() != 2);
        if (!text.equals(changedLegend.getText())) {
            changedLegend.setText(text);
        }
        if (changedLegend.isVisible() != (changed > 0)) {
            changedLegend.setVisible(changed > 0);
        }
        for (Map.Entry<VeCellNeed.Look, JLabel> entry : needLegend.entrySet()) {
            // [tag:ve_joint_table] Its tables do not show: the joint table counts each cell once.
            int count = jointShows ? joint.count(entry.getKey()) : 0;
            for (VeCellGrid grid : grids) {
                if (grid.isVisible()) {
                    count += cells.count(grid.index, entry.getKey());
                }
            }
            JLabel label = entry.getValue();
            String look = legendText(entry.getKey().label, count, entry.getKey() == VeCellNeed.Look.CANNOT);
            if (!look.equals(label.getText())) {
                label.setText(look);
            }
            if (label.isVisible() != (view == VeTableCells.View.TODO)) {
                label.setVisible(view == VeTableCells.View.TODO);
            }
        }
        if (lettersLegend.isVisible() != jointShows) {
            lettersLegend.setVisible(jointShows);
        }
    }

    static final String LESS_FUEL = "Less fuel";
    static final String MORE_FUEL = "more fuel";
    /** The AFR error view's button: what the number is, and its colours as the Change % view's button names them. */
    static final String ERROR_TIP = VeLiveWindow.html("How far each cell still reads from its target, in per cent: "
        + "blue and + reads lean and needs more fuel, orange and - reads rich; the plain cell colour inside the "
        + "leave-alone band, blank until the cell has enough data, and after a change until it has enough data "
        + "since the change. " + VeTableCells.AFR_ERROR_EDGE + " " + VeTableCells.AFR_ERROR_MEANS);

    static final String CHANGE_KEY_TIP = "Change %: orange cells get less fuel, blue cells more; the stronger the "
        + "colour, the larger the change. Grey: no change.";

    /** The Change % view's colours from the most fuel taken out, through no change, to the most added; then "more fuel". */
    private final class ScaleIcon implements Icon {
        private static final int BAR = 48;
        private static final int GAP = 4;

        @Override
        public void paintIcon(Component c, Graphics g, int x, int y) {
            int width = com.formdev.flatlaf.util.UIScale.scale(BAR);
            int height = Math.max(4, getIconHeight() - com.formdev.flatlaf.util.UIScale.scale(4));
            int top = y + (getIconHeight() - height) / 2;
            for (int i = 0; i < width; i++) {
                double value = VeCellGrid.CHANGE_FULL * (2.0 * i / Math.max(1, width - 1) - 1);
                g.setColor(VeCellGrid.colour(VeTableCells.View.CHANGE, value, 0, 0));
                g.fillRect(x + i, top, 1, height);
            }
            g.setColor(TuningStyle.muted());
            g.drawRect(x, top, width - 1, height - 1);
            g.setColor(c.getForeground());
            g.setFont(c.getFont());
            FontMetrics metrics = g.getFontMetrics();
            g.drawString(MORE_FUEL, x + width + com.formdev.flatlaf.util.UIScale.scale(GAP),
                y + (getIconHeight() - metrics.getHeight()) / 2 + metrics.getAscent());
        }

        @Override
        public int getIconWidth() {
            return com.formdev.flatlaf.util.UIScale.scale(BAR + GAP) + changeKey.getFontMetrics(changeKey.getFont())
                .stringWidth(MORE_FUEL);
        }

        @Override
        public int getIconHeight() {
            return changeKey.getFontMetrics(changeKey.getFont()).getHeight();
        }
    }

    /**
     * [tag:ve_joint_table] The two letters as the joint table writes them, each in a cell of its own: "R" and "F"
     * together in one cell say that both need work.
     */
    private final class LettersIcon implements Icon {
        @Override
        public void paintIcon(Component c, Graphics g, int x, int y) {
            if (joint == null) {
                return;
            }
            Graphics2D g2 = (Graphics2D) g.create();
            String[] letters = VeJointNeed.letters(grids.get(0).name, grids.get(1).name);
            g2.setFont(c.getFont().deriveFont(Font.BOLD));
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            FontMetrics metrics = g2.getFontMetrics();
            int side = getIconHeight();
            for (int i = 0; i < 2; i++) {
                int left = x + i * (side + com.formdev.flatlaf.util.UIScale.scale(LETTERS_GAP));
                g2.setColor(VeCellGrid.dataFill());
                g2.fillRect(left, y, side, side);
                g2.setColor(TuningStyle.muted());
                g2.drawRect(left, y, side - 1, side - 1);
                g2.setColor(CalibrationColorPalette.foreground(VeCellGrid.dataFill()));
                g2.drawString(letters[i + 1], left + (side - metrics.stringWidth(letters[i + 1])) / 2,
                    y + (side - metrics.getHeight()) / 2 + metrics.getAscent());
            }
            g2.dispose();
        }

        @Override
        public int getIconWidth() {
            return 2 * getIconHeight() + com.formdev.flatlaf.util.UIScale.scale(LETTERS_GAP);
        }

        @Override
        public int getIconHeight() {
            return lettersLegend.getFontMetrics(lettersLegend.getFont()).getHeight();
        }
    }

    private static final int LETTERS_GAP = 2;

    /** The To do view's caption: the only numbers there. */
    private static final String TO_DO_CAPTION = "AFR error, % (+ = lean)";
    /** [tag:ve_joint_table] In its place with the joint table, which shows no numbers. */
    static final String JOINT_CAPTION = "Both cylinders";

    /** The Change % view's caption adds this while the session has cells the operator edited by hand. */
    static final String HAND_EDITED_NOTE = "cells you edited by hand count from your value";

    static final String CHANGED_TIP = "Changed: a thin dotted frame, on a cell whose fuel changed since Start. A cell "
        + "that is done shows its done mark instead and still counts as changed; in the Change % view the colour shows it";

    /**
     * @param sinceStart the views show a live session
     * @param proposes outside a session, Apply would change some cell
     */
    static String captionText(VeTableCells.View view, boolean sinceStart, boolean proposes) {
        return captionText(view, sinceStart, proposes, false);
    }

    /** @param handEdited the live session has cells the operator edited by hand */
    static String captionText(VeTableCells.View view, boolean sinceStart, boolean proposes, boolean handEdited) {
        switch (view) {
            case CHANGE:
                return sinceStart ? "Fuel change since Start, %" + (handEdited ? " (" + HAND_EDITED_NOTE + ")" : "")
                    : "Fuel change Apply would make, %";
            case ERROR:
            case TODO:
                return TO_DO_CAPTION;
            case DATA:
                return "Steady data since each cell's last change, seconds";
            default:
                return sinceStart || !proposes ? "VE in the ECU now" : "VE after Apply";
        }
    }

    /** Every caption but the one with {@link #HAND_EDITED_NOTE}. */
    private static final String[] USUAL_CAPTIONS = Arrays.stream(VeTableCells.View.values()).flatMap(view ->
        java.util.stream.Stream.of(captionText(view, true, true), captionText(view, false, true),
            captionText(view, false, false))).toArray(String[]::new);

    void setView(VeTableCells.View view) {
        this.view = view;
        views.get(view).setSelected(true);
        settings.setProperty(VIEW_KEY, view.key);
        save.run();
        for (VeCellGrid grid : grids) {
            grid.setView(view);
        }
        showChangeKey();
        // [tag:ve_joint_table] Which tables show can change with the view, and what follows the view asks at once.
        arrange();
        refresh();
        area.revalidate();
    }

    /** The scale shows with the Change % view's colours only. */
    private void showChangeKey() {
        boolean show = view == VeTableCells.View.CHANGE && !grids.isEmpty();
        if (changeKey.isVisible() != show) {
            changeKey.setVisible(show);
        }
    }

    private void choose(String value) {
        choice = value;
        settings.setProperty(CYLINDERS_KEY, value);
        save.run();
        area.revalidate();
        area.repaint();
    }

    /** The table that shows while Both is chosen and does not fit: the rear one, or the one with the cells to show. */
    private int alone;

    /**
     * [tag:ve_result_card] Switches to the To do view and outlines these cells, one list of stored {row, col} per table;
     * selects nothing. A table that shows alone gives way to the other one only when it has none of the cells. The
     * tables are laid out later: then {@link #showOutlined} scrolls.
     */
    void showCells(List<List<int[]>> cells) {
        setView(VeTableCells.View.TODO);
        for (VeCellGrid grid : grids) {
            grid.outline(cells.get(grid.index));
        }
        if (joint != null) {
            joint.outline(either(cells.get(0), cells.get(1)));
        }
        int other = 1 - shown;
        if (shown >= 0 && grids.size() == 2 && cells.get(shown).isEmpty() && !cells.get(other).isEmpty()) {
            if (BOTH.equals(choice)) {
                alone = other;
                area.revalidate();
            } else {
                choose(String.valueOf(other));
            }
        }
    }

    /** The cells of the first list, then those of the second that are not in it. */
    private static List<int[]> either(List<int[]> first, List<int[]> second) {
        List<int[]> cells = new ArrayList<>(first);
        for (int[] cell : second) {
            if (first.stream().noneMatch(listed -> Arrays.equals(listed, cell))) {
                cells.add(cell);
            }
        }
        return cells;
    }

    /** [tag:ve_result_card] Brings an outlined cell into view in each table shown; once the tables are laid out. */
    void showOutlined() {
        for (VeCellGrid grid : jointShows ? Collections.singletonList(joint) : shownGrids()) {
            grid.showOutlined();
        }
    }

    /** [tag:ve_result_card] No cell is outlined any more. */
    void clearOutline() {
        for (VeCellGrid grid : grids) {
            grid.outline(Collections.emptyList());
        }
        if (joint != null) {
            joint.outline(Collections.emptyList());
        }
    }

    /** What the area shows: a cylinder's index, or -1 for both. */
    int shown() {
        return shown;
    }

    boolean sideBySide() {
        return sideBySide;
    }

    /** [tag:ve_joint_table] One table stands for both cylinders now. */
    boolean showsJoint() {
        return jointShows;
    }

    /** The table whose cell the box shows with the joint table, and that cell; -1 for none. */
    private int box = -1;
    private int boxRow = -1;
    private int boxCol = -1;
    /** When the box last showed the table that {@link VeJointNeed#box} names. */
    private double boxFits;
    /**
     * A done cell's box changes over to the other table once that one is to show for this long: with noisy readings both
     * cylinders can be done and not done by turns, several times a second. Until then it speaks for the other one too
     * ([tag:ve_both_done]).
     */
    static final double BOX_STAYS_SECONDS = 2;

    /**
     * The tables whose cell the cell box shows: those shown, and one of the two while the joint table shows
     * ([tag:ve_joint_table], {@link VeJointNeed#box}), from the cells as they are now.
     * @param waiting knows which table learns nothing whatever is held
     * @param now     seconds of the clock that {@code waiting} counts by
     */
    List<VeCellGrid> boxGrids(VeBothCells.Cylinders waiting, double now) {
        if (!jointShows) {
            box = -1;
            return shownGrids();
        }
        VeCellAim aim = grids.get(0).steadyAim();
        if (aim.hasPoint()) {
            VeCellNeed.Look[] looks = new VeCellNeed.Look[2];
            double[] errors = new double[2];
            for (int t = 0; t < 2; t++) {
                VeCellProposal cell = cells.source().proposal(t, aim.row(), aim.column());
                looks[t] = cells.need(t, aim.row(), aim.column(), cell).look;
                errors[t] = VeTableCells.error(cells.source().tune(t), aim.row(), aim.column(), cell);
            }
            int idle = (waiting.lasting(0) != null ? 1 : 0) | (waiting.lasting(1) != null ? 2 : 0);
            int shown = aim.row() == boxRow && aim.column() == boxCol ? box : -1;
            int next = VeJointNeed.of(looks[0], errors[0], looks[1], errors[1]).box(shown, idle);
            // The rounding of the clock's seconds takes no refresh away.
            if (shown < 0 || next == shown || looks[shown] != VeCellNeed.Look.DONE
                    || now - boxFits >= BOX_STAYS_SECONDS - 1e-6) {
                box = next;
                boxFits = now;
            }
            boxRow = aim.row();
            boxCol = aim.column();
        }
        return Collections.singletonList(grids.get(Math.max(0, box)));
    }

    /**
     * The width one table needs to show every value without scrolling sideways, with room for its own scroll bar
     * when the height is short; 0 without tables.
     */
    int readableWidth() {
        Insets insets = area.getInsets();
        return grids.isEmpty() ? 0 : grids.get(0).readableWithScrollBar() + insets.left + insets.right
            + extraColumnsForUnitTest * grids.get(0).minColumn;
    }

    /** The width both tables need side by side to show every value; 0 without two tables. */
    int sideBySideWidth() {
        Insets insets = area.getInsets();
        return grids.size() != 2 ? 0 : 2 * grids.get(0).readable().width + GAP + insets.left + insets.right;
    }

    /** The height one table above the other needs, the legend beside the choices or below; 0 without two tables. */
    int stackedHeight(boolean legendBelow) {
        Insets insets = area.getInsets();
        return grids.size() != 2 ? 0 : ((Bar) bar).height(!legendBelow) + ((BorderLayout) getLayout()).getVgap()
            + insets.top + 2 * grids.get(0).readable().height + GAP + insets.bottom;
    }

    /** The width that puts the legend beside the choices; 0 without tables. */
    private int oneRowWidth() {
        return grids.isEmpty() ? 0 : choicesWidth() + ((Bar) bar).widestLegend();
    }

    /**
     * [tag:ve_grown_column] The least and the most that {@link #oneRowWidth} is in this font, whatever the caption, the
     * counts on the cylinders' buttons and the lock button say, so that nothing taken from it moves with them; zeros
     * without tables. Without {@link #HAND_EDITED_NOTE}, the rare caption that is by far the longest.
     */
    int[] oneRowWidths() {
        int[] widths = {oneRowWidth(), oneRowWidth()};
        if (!grids.isEmpty()) {
            anyText(widths, caption, Font.PLAIN, captionWidth(), USUAL_CAPTIONS);
            anyText(widths, lockButton, Font.PLAIN, textWidth(lockButton, Font.PLAIN),
                (String) lock.getValue(Action.NAME), (String) unlock.getValue(Action.NAME));
            cylinderTexts(widths);
        }
        return widths;
    }

    private static int textWidth(AbstractButton button, int style) {
        return button.getFontMetrics(button.getFont().deriveFont(style)).stringWidth(button.getText());
    }

    /** Takes the text a part has now, this wide, out of both widths; the shortest and the longest of these come in. */
    private static void anyText(int[] widths, JComponent part, int style, int now, String... texts) {
        FontMetrics metrics = part.getFontMetrics(part.getFont().deriveFont(style));
        int least = Integer.MAX_VALUE;
        int most = 0;
        for (String text : texts) {
            least = Math.min(least, metrics.stringWidth(text));
            most = Math.max(most, metrics.stringWidth(text));
        }
        widths[0] += least - now;
        widths[1] += most - now;
    }

    /** Columns a test's small table counts as having in addition, to stand for a usual 24-column one. */
    int extraColumnsForUnitTest;

    /**
     * The width the choices need on their row, without the "To do" button: the button takes part in no decision about
     * the arrangement, the caption makes room for it ({@link ChoicesLayout}).
     */
    int choicesWidth() {
        return choices.getPreferredSize().width - views.get(VeTableCells.View.TODO).getPreferredSize().width;
    }

    /** The part of {@link #choicesWidth} the caption gives way with ({@link ChoicesLayout}). */
    int captionWidth() {
        return caption.isVisible() ? caption.getPreferredSize().width : 0;
    }

    /** The width of the legend with every mark, for tests. */
    int widestLegendForUnitTest() {
        return ((Bar) bar).widestLegend();
    }

    /**
     * [tag:ve_arrangement_choice] {@link #choicesWidth} before any count stands on the cylinders' buttons, whatever
     * they say now: an arrangement picked by it stays while the counts grow.
     * @param withCaption with the VE view's, whichever view shows
     */
    int usualChoicesWidth(boolean withCaption) {
        return bareChoices()[0] + (withCaption ? caption.getFontMetrics(caption.getFont()).stringWidth(captionText(
            VeTableCells.View.VE, true, true)) : 0);
    }

    /** The width every button of the choices needs whatever the counts on them say; the caption has given way. */
    int leastChoicesWidth() {
        return bareChoices()[1] + views.get(VeTableCells.View.TODO).getPreferredSize().width;
    }

    /** The least and the most that {@link #choicesWidth} is without the caption. */
    private int[] bareChoices() {
        int now = choicesWidth() - captionWidth();
        int[] widths = {now, now};
        anyText(widths, lockButton, Font.PLAIN, textWidth(lockButton, Font.PLAIN), (String) lock.getValue(Action.NAME),
            (String) unlock.getValue(Action.NAME));
        widths[0] = widths[1];
        cylinderTexts(widths);
        return widths;
    }

    /** Takes the cylinders' buttons out of both widths; their names come in, alone and with the most counts. */
    private void cylinderTexts(int[] widths) {
        for (VeCellGrid grid : grids.size() == 2 ? grids : Collections.<VeCellGrid>emptyList()) {
            JToggleButton button = cylinders[grid.index];
            // A segment keeps the room of its bold text.
            anyText(widths, button, Font.BOLD, textWidth(button, Font.BOLD), grid.name,
                cylinderButtonText(grid.name, grid.table.getRowCount() * grid.table.getColumnCount()));
        }
    }

    /** The segments of a switch side by side, as high as the switch: lower than usual where the rows are few. */
    private static final class SegmentRow extends FlowLayout {
        SegmentRow() {
            super(FlowLayout.LEFT, 0, 0);
        }

        @Override
        public void layoutContainer(Container target) {
            super.layoutContainer(target);
            Insets insets = target.getInsets();
            for (Component segment : target.getComponents()) {
                segment.setBounds(segment.getX(), insets.top, segment.getWidth(), Math.max(0, target.getHeight()
                    - insets.top - insets.bottom));
            }
        }
    }

    /** The choices in one row. Where the row is narrower than they are, only the caption gives way and ends in "...". */
    private final class ChoicesLayout extends FlowLayout {
        ChoicesLayout() {
            super(FlowLayout.LEADING, 8, 0);
        }

        @Override
        public void layoutContainer(Container target) {
            Dimension wanted = preferredLayoutSize(target);
            int missing = Math.max(0, wanted.width - target.getWidth());
            if (missing == 0 && wanted.height <= target.getHeight()) {
                super.layoutContainer(target);
                return;
            }
            Insets insets = target.getInsets();
            int height = target.getHeight() - insets.top - insets.bottom;
            int x = insets.left + getHgap();
            for (Component part : target.getComponents()) {
                if (!part.isVisible()) {
                    continue;
                }
                Dimension size = part.getPreferredSize();
                int width = part == caption ? Math.max(0, size.width - missing) : size.width;
                int high = Math.min(height, size.height);
                part.setBounds(x, insets.top + (height - high) / 2, width, high);
                x += width + getHgap();
            }
        }
    }

    /** The height of the choices and the legend above the tables. */
    int choicesHeight() {
        return bar.getPreferredSize().height;
    }

    /** The height that shows the choices, the RPM axis and this many rows of one table whole. */
    int heightFor(int rows) {
        return heightFor(rows, bar.getPreferredSize().height);
    }

    private int heightFor(int rows, int choices) {
        if (grids.isEmpty()) {
            return choices;
        }
        Insets insets = area.getInsets();
        return choices + choicesGap() + insets.top + grids.get(0).heightFor(rows) + insets.bottom;
    }

    /** [tag:ve_arrangement_choice] {@link #heightFor(int)} at this width, tight or not, whatever shows now. */
    int heightFor(int rows, int width, boolean tight) {
        return heightFor(rows, choicesHeight(width, tight));
    }

    /** {@link #choicesHeight()} at this width, tight or not, whatever shows now and whatever the texts say. */
    int choicesHeight(int width, boolean tight) {
        return ((Bar) bar).height(grids.isEmpty() || oneRowWidths()[1] <= width, tight);
    }

    /** The space between the choices and the table. */
    int choicesGap() {
        return ((BorderLayout) getLayout()).getVgap();
    }

    /**
     * [tag:ve_few_rows] With only a few rows of the table in view its legend gives way to them where it has a row of
     * its own, and the choices are no higher than the buttons beside them. The cells' hover texts still say all of it.
     */
    void setTight(boolean tight) {
        ((Bar) bar).setTight(tight);
    }

    /**
     * The choices and the legend, for the pane to place across the table and what stands beside it; {@link #takeBar}
     * brings them back above the table alone.
     */
    JComponent bar() {
        return bar;
    }

    void takeBar() {
        if (bar.getParent() != this) {
            add(bar, BorderLayout.NORTH, 0);
        }
    }

    /** The tables the area shows now, in their order: one, or both in the "Both" view. */
    List<VeCellGrid> shownGrids() {
        List<VeCellGrid> shown = new ArrayList<>();
        for (VeCellGrid grid : grids) {
            if (this.shown < 0 || grid.index == this.shown) {
                shown.add(grid);
            }
        }
        return shown;
    }

    private void lock(boolean on) {
        VeCellGrid grid = active;
        // [tag:ve_joint_table] Not on the joint table, also where a key asks for it: which cylinder is meant?
        // [tag:ve_arrow_keys] Nor on a table that is not on the screen: nobody sees what is selected there.
        if (grid == null || cells == null || jointShows || !grid.isVisible()) {
            return;
        }
        VeAutotune tune = cells.source().tune(grid.index);
        boolean[][] kept = locks.computeIfAbsent(tune.ve.field.getName(),
            name -> new boolean[tune.ve.y.length][tune.ve.x.length]);
        for (int[] cell : grid.selectedCells()) {
            tune.setLocked(cell[0], cell[1], on);
            kept[cell[0]][cell[1]] = on;
        }
        cells.invalidate();
        refresh();
        updateLock();
    }

    /** [tag:ve_cell_marks] The legend's tooltip of {@link VeTableCells.Mark#TOUCHED}. */
    static final String TOUCHED_TIP = "Touched: VE Autotune changed this cell and it still holds that value. Touched "
        + "stays between sessions, per ECU, while the cell's VE is unchanged; any other change of the cell drops its "
        + "mark. Done is this session's own judgement of its data. A cell that is done, or that changed since Start, "
        + "shows that mark instead and does not count here.";
    /** [tag:ve_cell_marks] Clear touched marks' tooltip. */
    static final String CLEAR_MARKS_TIP = VeLiveWindow.html("Clears the touched marks of the selected cells. The VE "
        + "stays as it is, and the marks never hold a correction back.");
    /** [tag:ve_cell_marks] Clear all touched marks' tooltip. */
    static final String CLEAR_ALL_MARKS_TIP = VeLiveWindow.html("Clears the touched marks of every cell shown, after "
        + "a question. The VE stays as it is.");

    /**
     * [tag:ve_cell_marks] The question before every touched mark of the tables shown is cleared.
     * @param count   the cells that hold one
     * @param corners those of them that show it ([tag:ve_one_mark])
     */
    static String clearQuestion(int count, int corners, String tables) {
        return String.format(Locale.ROOT, "Clear the touched marks of %d %s in the %s %s? %sThe VE stays as it is.",
            count, count == 1 ? "cell" : "cells", tables, tables.contains(" and ") ? "tables" : "table",
            corners < count ? "Cells that are done or changed since Start show no corner and count here too. " : "");
    }

    /** [tag:ve_cell_marks] Touched cells of the table now, with those that show another mark in its place. */
    int markedCount(int table) {
        return cells == null ? 0 : cells.countRemembered(table);
    }

    private void clearMarks(boolean all) {
        if (cells == null || jointShows) {
            return;
        }
        VeCellGrid grid = active;
        List<int[]> selected = !all && grid != null && grid.isVisible() ? grid.selectedCells() : new ArrayList<>();
        int cleared = 0;
        if (!selected.isEmpty()) {
            cleared = cells.source().clearMarks(grid.index, selected);
        } else {
            int count = 0;
            int corners = 0;
            List<String> names = new ArrayList<>();
            for (VeCellGrid shownGrid : shownGrids()) {
                count += markedCount(shownGrid.index);
                corners += cells.count(shownGrid.index, VeTableCells.Mark.TOUCHED);
                names.add(shownGrid.name.isEmpty() ? "shown" : shownGrid.name);
            }
            if (count == 0) {
                // As on a selection: the line says there was none to clear.
                marksCleared.accept(0);
                return;
            }
            if (!clearConfirm.confirm(this, clearQuestion(count, corners, String.join(" and ", names)))) {
                return;
            }
            for (VeCellGrid shownGrid : shownGrids()) {
                cleared += cells.source().clearMarks(shownGrid.index, null);
            }
        }
        cells.invalidate();
        refresh();
        marksCleared.accept(cleared);
    }

    /** [tag:ve_result_line] Clear marks ran: how many cells lost a mark, for the pane's result line. */
    java.util.function.IntConsumer marksCleared = cells -> {
    };

    /** Lock is offered while a selected cell on the screen is unlocked, Unlock while one is locked. */
    private void updateLock() {
        boolean anyUnlocked = false;
        boolean anyLocked = false;
        if (active != null && cells != null && !jointShows && active.isVisible()) {
            VeAutotune tune = cells.source().tune(active.index);
            for (int[] cell : active.selectedCells()) {
                if (tune.isLocked(cell[0], cell[1])) {
                    anyLocked = true;
                } else {
                    anyUnlocked = true;
                }
            }
        }
        lock.setEnabled(anyUnlocked);
        unlock.setEnabled(anyLocked);
        lockButton.setAction(anyLocked && !anyUnlocked ? unlock : lock);
        // [tag:ve_joint_table] These four act on one table: on the joint one they are off and say where they work.
        String choose = jointShows ? String.format(CHOOSE, grids.get(0).name, grids.get(1).name) : null;
        String toLock = jointShows ? choose + "lock cells" : null;
        lock.putValue(Action.SHORT_DESCRIPTION, toLock);
        unlock.putValue(Action.SHORT_DESCRIPTION, toLock);
        clearMarks.setEnabled(!jointShows);
        clearAllMarks.setEnabled(!jointShows);
        clearMarks.putValue(Action.SHORT_DESCRIPTION, jointShows ? choose + "clear marks" : CLEAR_MARKS_TIP);
        clearAllMarks.putValue(Action.SHORT_DESCRIPTION, jointShows ? choose + "clear marks" : CLEAR_ALL_MARKS_TIP);
        setTip(lockButton, jointShows ? toLock : anyUnlocked || anyLocked ? lockTip()
            : "Select cells in a table first. " + lockTip());
    }

    private static final String CHOOSE = "Choose %s or %s to ";

    /**
     * The choices on the left and the legend on the right in one row, or the legend in a second row when the widest
     * legend (every mark shown) does not fit beside the choices: the height depends on the width only, and without
     * tables there is no legend row. The "To do" button takes no part in that.
     */
    private final class Bar extends JPanel {
        private final JComponent choices;
        private final JPanel legend;
        /** False while there are no tables: the legend then keeps no row of its own. */
        private boolean legendRow = true;
        /** See {@link VeTableView#setTight}. */
        private boolean tight;

        Bar(JComponent choices, JPanel legend) {
            super(null);
            this.choices = choices;
            this.legend = legend;
            add(choices);
            add(legend);
        }

        /** Every mark shown, with a three-digit count where it has one, in the view whose labels are the widest. */
        private int widestLegend() {
            int hgap = ((FlowLayout) legend.getLayout()).getHgap();
            int marks = hgap;
            int looks = 0;
            int letters = 0;
            // What the To do view leaves out for its looks: the scale's key and the done mark.
            int others = 0;
            for (Component component : legend.getComponents()) {
                LegendLabel mark = (LegendLabel) component;
                int width = mark.widest() + hgap;
                if (needLegend.containsValue(mark)) {
                    looks += width;
                } else if (mark == lettersLegend) {
                    letters = joint == null ? 0 : width;
                } else if (mark == changeKey || mark == VeTableView.this.legend.get(VeTableCells.Mark.DONE)) {
                    others += width;
                } else {
                    marks += width;
                }
            }
            // [tag:ve_joint_table] The joint table has the looks and its letters, and no marks beside them.
            return Math.max(marks + Math.max(looks, others), hgap + looks + letters);
        }

        /**
         * The labels that show, in one line, and the just-written mark also while it does not, because it comes and goes:
         * the layout's own preferred width is that of its rows now.
         */
        private int shownLegend() {
            int hgap = ((FlowLayout) legend.getLayout()).getHgap();
            int width = hgap;
            for (Component label : legend.getComponents()) {
                if (label.isVisible() || label == VeTableView.this.legend.get(VeTableCells.Mark.WRITTEN)) {
                    width += label.getPreferredSize().width + hgap;
                }
            }
            return width;
        }

        void setLegendRow(boolean legendRow) {
            if (this.legendRow != legendRow) {
                this.legendRow = legendRow;
                revalidate();
            }
        }

        void setTight(boolean tight) {
            if (this.tight != tight) {
                this.tight = tight;
                revalidate();
            }
        }

        private boolean oneRow(int width) {
            return !legendRow || oneRowWidth() <= width;
        }

        private int rowHeight(boolean tight) {
            int height = Math.max(choices.getPreferredSize().height, legendHeight());
            if (tight) {
                Insets insets = cylinderSwitch.getInsets();
                height = Math.min(height, Math.max(legendHeight(), insets.top + lockButton.getPreferredSize().height
                    + insets.bottom));
            }
            return height;
        }

        /** The legend's own row, when it has one: as high as its marks, not as the choices. */
        private int legendHeight() {
            int height = 0;
            for (Component mark : legend.getComponents()) {
                height = Math.max(height, mark.getPreferredSize().height);
            }
            return height;
        }

        @Override
        public Dimension getPreferredSize() {
            int width = getParent() == null || getParent().getWidth() <= 0 ? choices.getPreferredSize().width
                + widestLegend() : getParent().getWidth();
            return new Dimension(width, height(oneRow(width), tight));
        }

        private int height(boolean oneRow) {
            return height(oneRow, false);
        }

        private int height(boolean oneRow, boolean tight) {
            return oneRow || tight ? rowHeight(tight) : rowHeight(false) + 4 + legendHeight();
        }

        @Override
        public Dimension getMinimumSize() {
            return getPreferredSize();
        }

        @Override
        public void doLayout() {
            int width = getWidth();
            int row = rowHeight(tight);
            int left = Math.min(width, choices.getPreferredSize().width);
            boolean oneRow = oneRow(width);
            if (oneRow) {
                // The caption gives way before a mark is pushed out, by the "To do" button's width at most.
                left = Math.min(width, Math.max(choicesWidth(), Math.min(left, width - shownLegend())));
            }
            choices.setBounds(0, 0, left, row);
            legend.setVisible(oneRow || !tight);
            if (oneRow) {
                legend.setBounds(left, 0, width - left, row);
            } else {
                legend.setBounds(0, row + 4, width, legendHeight());
            }
            choices.doLayout();
            legend.doLayout();
        }
    }

    /** The joint table shows ([tag:ve_joint_table]): {@link #shown} is -1 as with two tables. */
    private boolean jointShows;

    /** Which tables show in the area as it is; before its first layout that one says it. */
    private void arrange() {
        Insets insets = area.getInsets();
        if (!grids.isEmpty() && area.getWidth() > 0 && area.getHeight() > 0) {
            arrange(area.getWidth() - insets.left - insets.right, area.getHeight() - insets.top - insets.bottom);
        }
    }

    /**
     * Which tables show in this room: the chosen cylinder, or both side by side when each stays readable at half the
     * width, or one above the other when each does at half the height. Else the joint table in the To do view, and in
     * the other views the first table with Both unavailable. It follows from the room, the choice and the view alone.
     * @return what {@link #shown} says
     */
    private int arrange(int width, int height) {
        String why = null;
        boolean side = false;
        if (grids.size() == 2) {
            Dimension one = grids.get(0).readable();
            side = 2 * one.width + GAP <= width && one.height <= height;
            boolean stacked = one.width <= width && 2 * one.height + GAP <= height;
            if (!side && !stacked) {
                why = String.format(Locale.ROOT, "Both tables do not fit readably here: side by side they need "
                        + "%d x %d pixels, one above the other %d x %d; there are %d x %d. Make the window larger.",
                    2 * one.width + GAP, one.height, one.width, 2 * one.height + GAP, width, height);
            }
        }
        // [tag:ve_joint_table] In the To do view Both always works for two tables whose cells are alike.
        boolean one = why != null && joint != null && view == VeTableCells.View.TODO;
        boolean both = BOTH.equals(choice) && grids.size() == 2 && (why == null || one);
        shown = both ? -1 : BOTH.equals(choice) ? alone : Math.min(Integer.parseInt(choice), grids.size() - 1);
        sideBySide = both && side;
        cylinders[2].setEnabled(grids.size() == 2 && (why == null || one));
        setTip(cylinders[2], one ? JOINT_TIP : why != null ? why : "Both cylinders, side by side when every value "
            + "stays readable, else one above the other");
        if (grids.size() > 1) {
            cylinders[both ? 2 : shown].setSelected(true);
        }
        VeCellGrid typing = withKeyboard();
        boolean moved = show(joint, both && one);
        for (VeCellGrid grid : grids) {
            grid.showTitle(both);
            moved |= show(grid, both ? !one : grid.index == shown);
        }
        if (moved) {
            if (jointShows != (both && one)) {
                jointShows = both && one;
                if (jointShows) {
                    // It is kept up to date only while it shows.
                    joint.recolour();
                }
                showCaption();
            }
            // Lock cells acts on a table that shows only.
            updateLock();
            updateLegend();
            if (typing != null && !typing.isVisible()) {
                // [tag:ve_arrow_keys] Else another control gets the keyboard, and the next arrow is for that one.
                VeCellGrid next = jointShows ? joint : shownGrids().get(0);
                next.takeCellOf(typing);
                keyboardTo.accept(next);
            }
        }
        return shown;
    }

    /** The table that shows and has the keyboard. */
    @Nullable
    private VeCellGrid withKeyboard() {
        if (joint != null && joint.isVisible() && joint.table.isFocusOwner()) {
            return joint;
        }
        for (VeCellGrid grid : grids) {
            if (grid.isVisible() && grid.table.isFocusOwner()) {
                return grid;
            }
        }
        return null;
    }

    /** Gives a table the keyboard; tests, which have no screen, only note which. */
    java.util.function.Consumer<VeCellGrid> keyboardTo = grid -> grid.table.requestFocusInWindow();

    /** @return whether that changed it */
    private static boolean show(@Nullable VeCellGrid grid, boolean visible) {
        if (grid == null || grid.isVisible() == visible) {
            return false;
        }
        grid.setVisible(visible);
        return true;
    }

    /** [tag:ve_joint_table] The Both button's tooltip in the To do view where two tables do not fit. */
    static final String JOINT_TIP = "Both cylinders in one table: green where both are done, else a letter for each one "
        + "that still needs work";

    /**
     * Places the tables that {@link VeTableView#arrange(int, int)} shows, and says where the tables come from while
     * there are none.
     */
    private final class Arrangement implements LayoutManager {
        @Override
        public void addLayoutComponent(String name, Component comp) {
        }

        @Override
        public void removeLayoutComponent(Component comp) {
        }

        @Override
        public Dimension preferredLayoutSize(Container parent) {
            if (grids.isEmpty()) {
                return new Dimension(0, 0);
            }
            Dimension one = grids.get(0).readable();
            if (shown >= 0 || jointShows) {
                return one;
            }
            return sideBySide ? new Dimension(2 * one.width + GAP, one.height)
                : new Dimension(one.width, 2 * one.height + GAP);
        }

        @Override
        public Dimension minimumLayoutSize(Container parent) {
            return new Dimension(0, 0);
        }

        @Override
        public void layoutContainer(Container parent) {
            Insets insets = parent.getInsets();
            int width = parent.getWidth() - insets.left - insets.right;
            int height = parent.getHeight() - insets.top - insets.bottom;
            if (grids.isEmpty()) {
                // Taken again here, so it follows a theme change.
                placeholder.setForeground(TuningStyle.muted());
                // Whole or not at all: where the checklist takes the room, a cut line would only look broken.
                placeholder.setVisible(height >= placeholder.getPreferredSize().height);
                placeholder.setBounds(insets.left, insets.top, width, Math.min(height,
                    placeholder.getPreferredSize().height * 4));
                return;
            }
            int index = arrange(width, height);
            if (jointShows) {
                joint.setBounds(insets.left, insets.top, width, height);
                return;
            }
            boolean both = index < 0;
            if (both && sideBySide) {
                int half = (width - GAP) / 2;
                grids.get(0).setBounds(insets.left, insets.top, half, height);
                grids.get(1).setBounds(insets.left + half + GAP, insets.top, width - half - GAP, height);
            } else if (both) {
                int half = (height - GAP) / 2;
                grids.get(0).setBounds(insets.left, insets.top, width, half);
                grids.get(1).setBounds(insets.left, insets.top + half + GAP, width, height - half - GAP);
            } else if (index >= 0 && index < grids.size()) {
                grids.get(index).setBounds(insets.left, insets.top, width, height);
            }
        }
    }
}
