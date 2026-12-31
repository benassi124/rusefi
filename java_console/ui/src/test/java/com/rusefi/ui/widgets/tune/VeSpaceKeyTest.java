package com.rusefi.ui.widgets.tune;

import com.opensr5.ini.IniFileModel;
import com.rusefi.ini.reader.IniParsingException;
import org.junit.jupiter.api.Test;

import javax.accessibility.AccessibleAction;
import javax.swing.*;
import java.awt.*;
import java.awt.event.KeyEvent;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static com.rusefi.ui.widgets.tune.VeAutotuneTestModel.frame;
import static org.junit.jupiter.api.Assertions.*;

/**
 * [tag:ve_space_key] A tap on the space bar never stops or starts live tuning and never writes, burns or discards; the
 * buttons keep Alt and their letter, their place in the Tab order and what a screen reader presses.
 */
class VeSpaceKeyTest {
    private static final boolean METRIC = true;

    /** A live session that has written, so that Restore and Burn have something to do. */
    private static VeAutotuneLivePaneTest.Rig live(IniFileModel ini) {
        VeAutotuneLivePaneTest.Rig rig = new VeAutotuneLivePaneTest.Rig(ini, VeAutotuneTestModel.image(METRIC), null);
        Map<String, Double> lean = frame(METRIC, 2000, 50, 1.08, 1.08);
        rig.frames(lean, 1);
        rig.pane.start.doClick();
        rig.frames(lean, 12);
        assertTrue(rig.pane.liveActive());
        assertTrue(rig.ecu.edits > 0, "live tuning wrote");
        return rig;
    }

    /** The key at the component that has the keyboard, looked up and run as Swing does; true when it did something. */
    private static boolean key(JComponent at, int code, boolean release) {
        KeyStroke key = KeyStroke.getKeyStroke(code, 0, release);
        Object name = at.getInputMap(JComponent.WHEN_FOCUSED).get(key);
        Action action = name == null ? null : at.getActionMap().get(name);
        return action != null && SwingUtilities.notifyAction(action, key, new KeyEvent(at,
            release ? KeyEvent.KEY_RELEASED : KeyEvent.KEY_PRESSED, 0, 0, code, KeyEvent.CHAR_UNDEFINED), at, 0);
    }

    private static boolean tap(JComponent at, int code) {
        boolean pressed = key(at, code, false);
        return key(at, code, true) || pressed;
    }

    /** Alt and the button's letter, wherever the keyboard is in the window. */
    private static void altLetter(JButton button) {
        InputMap map = button.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW);
        for (boolean release : new boolean[]{false, true}) {
            KeyStroke key = Arrays.stream(map.allKeys()).filter(k -> k.getKeyCode() == button.getMnemonic()
                && k.getModifiers() != 0 && k.isOnKeyRelease() == release).findFirst().get();
            button.getActionMap().get(map.get(key)).actionPerformed(new java.awt.event.ActionEvent(button, 0, ""));
        }
    }

    /** Every button of the row that starts, stops, writes, burns or discards. */
    private static List<JButton> acting(VeAutotunePane pane) {
        return Arrays.asList(pane.start, pane.preview, pane.apply, pane.burn, pane.restore, pane.reset, pane.moveTrims);
    }

    /** Counts the presses of a button in place of what it does. */
    private static int[] counted(JButton button) {
        int[] pressed = {0};
        Arrays.stream(button.getActionListeners()).forEach(button::removeActionListener);
        button.addActionListener(e -> pressed[0]++);
        button.setEnabled(true);
        return pressed;
    }

    @Test
    void theSpaceBarNeitherStopsNorStartsLiveTuning() throws Exception, IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.ini();
        SwingUtilities.invokeAndWait(() -> {
            VeAutotuneLivePaneTest.Rig rig = live(ini);
            assertFalse(tap(rig.pane.start, KeyEvent.VK_SPACE), "no key of the button's own");
            assertTrue(rig.pane.liveActive(), "a tap on the space bar leaves the session alone");
            assertEquals("Stop", rig.pane.start.getText());

            altLetter(rig.pane.start);
            assertFalse(rig.pane.liveActive(), "Alt+S stops");

            rig = new VeAutotuneLivePaneTest.Rig(ini, VeAutotuneTestModel.image(METRIC), null);
            rig.frames(frame(METRIC, 2000, 50, 1.0, 1.0), 1);
            tap(rig.pane.start, KeyEvent.VK_SPACE);
            assertFalse(rig.pane.liveActive(), "nor does it start: the tab opens with the keyboard at Start");
            altLetter(rig.pane.start);
            assertTrue(rig.pane.liveActive(), "Alt+S starts");
        });
    }

    @Test
    void theSpaceBarPressesNothingThatWritesOrDiscards() throws Exception, IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.ini();
        VeTestFonts.inTheConsole(() -> {
            VeAutotunePane pane = live(ini).pane;
            // A change of the theme gives the buttons the look's own keys again.
            SwingUtilities.updateComponentTreeUI(pane);
            for (JButton button : acting(pane)) {
                int[] pressed = counted(button);
                tap(button, KeyEvent.VK_SPACE);
                assertEquals(0, pressed[0], button.getText());
                if (button != pane.moveTrims) {
                    altLetter(button);
                    assertEquals(1, pressed[0], button.getText() + " with Alt and its letter");
                    pressed[0] = 0;
                }
                tap(button, KeyEvent.VK_ENTER);
                assertEquals(1, pressed[0], button.getText() + " with Enter, reached with Tab");
            }
            for (JButton button : new JButton[]{pane.howItWorks, pane.details}) {
                int[] pressed = counted(button);
                tap(button, KeyEvent.VK_SPACE);
                assertEquals(1, pressed[0], button.getText() + " only shows something");
            }
        });
    }

    @Test
    void aClickLeavesTheKeyboardWhereItWasAndTabStillReachesEveryButton() throws Exception, IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.ini();
        SwingUtilities.invokeAndWait(() -> {
            VeAutotunePane pane = live(ini).pane;
            Container row = pane.start.getParent().getParent();
            int buttons = 0;
            for (Component group : row.getComponents()) {
                for (Component child : ((Container) group).getComponents()) {
                    if (child instanceof JButton) {
                        buttons++;
                        assertFalse(((JButton) child).isRequestFocusEnabled(), ((JButton) child).getText());
                        assertTrue(child.isFocusable(), ((JButton) child).getText());
                    }
                }
            }
            assertEquals(9, buttons, "the whole row");
        });
    }

    @Test
    void aScreenReaderFindsAndPressesStop() throws Exception, IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.ini();
        SwingUtilities.invokeAndWait(() -> {
            VeAutotuneLivePaneTest.Rig rig = live(ini);
            assertEquals("Stop live tuning", rig.pane.start.getAccessibleContext().getAccessibleName());
            AccessibleAction action = rig.pane.start.getAccessibleContext().getAccessibleAction();
            assertEquals(1, action.getAccessibleActionCount());
            assertTrue(action.doAccessibleAction(0));
            assertFalse(rig.pane.liveActive());
            assertEquals("Start live tuning", rig.pane.start.getAccessibleContext().getAccessibleName());
        });
    }

    /** A click on Start takes the keyboard from no field, so a limit typed there counts without losing it. */
    @Test
    void aFilterLimitTypedBeforeAClickOnStartOrPreviewCounts() throws Exception, IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.ini();
        SwingUtilities.invokeAndWait(() -> {
            for (boolean live : new boolean[]{true, false}) {
                VeAutotuneLivePaneTest.Rig rig = new VeAutotuneLivePaneTest.Rig(ini, VeAutotuneTestModel.image(METRIC),
                    null);
                rig.frames(frame(METRIC, 2000, 50, 1.0, 1.0), 1);
                VeAutotunePane pane = rig.pane;
                VeFilterRow filter = pane.checks.get(0);
                JTextField typed = ((JSpinner.DefaultEditor) filter.limit.getEditor()).getTextField();
                typed.setText("63");
                assertNotEquals(63, filter.limit(), 1e-9, "typed, not taken yet");
                (live ? pane.start : pane.preview).doClick();
                assertEquals(63, filter.limit(), 1e-9);

                (live ? pane.start : pane.preview).doClick();
                typed.setText("warm");
                (live ? pane.start : pane.preview).doClick();
                assertEquals(63, filter.limit(), 1e-9);
                assertEquals("63", typed.getText(), "what is no number gives way to the limit in force");
            }
        });
    }

    /** Details and How it works leave a preview running: it learns by the limit the field shows. */
    @Test
    void aFilterLimitTypedBeforeAClickOnAnyOtherButtonCounts() throws Exception, IniParsingException {
        IniFileModel ini = VeAutotuneTestModel.ini();
        SwingUtilities.invokeAndWait(() -> {
            VeAutotuneLivePaneTest.Rig rig = new VeAutotuneLivePaneTest.Rig(ini, VeAutotuneTestModel.image(METRIC),
                null);
            Map<String, Double> slow = frame(METRIC, 2000, 50, 1.0, 1.0);
            rig.frames(slow, 1);
            VeAutotunePane pane = rig.pane;
            int[] opened = {0};
            pane.openDetails = () -> opened[0]++;
            pane.preview.doClick();
            rig.frames(slow, 3);
            assertTrue(pane.engine.passedSeconds > 1, "the preview learns: " + pane.engine.passedSeconds);
            VeFilterRow filter = pane.checks.get(0);
            assertTrue(filter.limit() < 2000, "a limit on the engine speed");
            JTextField typed = ((JSpinner.DefaultEditor) filter.limit.getEditor()).getTextField();
            int limit = 3000;
            for (JButton button : new JButton[]{pane.details, pane.howItWorks}) {
                typed.setText(String.valueOf(++limit));
                button.doClick();
                assertEquals(limit, filter.limit(), 1e-9, button.getText());
                // The readings under way when the button was pressed still count.
                rig.frames(slow, 2);
                double learned = pane.engine.passedSeconds;
                rig.frames(slow, 5);
                assertEquals(learned, pane.engine.passedSeconds, 1e-9, button.getText() + ": too slow to learn");
            }
            assertEquals(1, opened[0]);
            for (JButton button : acting(pane)) {
                VeFilterRow row = pane.checks.get(0);
                ((JSpinner.DefaultEditor) row.limit.getEditor()).getTextField().setText(String.valueOf(++limit));
                button.setEnabled(true);
                button.doClick();
                assertEquals(limit, row.limit(), 1e-9, button.getText());
            }
        });
    }
}
