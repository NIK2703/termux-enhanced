package com.termux.app.terminal;

/**
 * Decides the target visibility for a text-input-panel toggle signal.
 *
 * <p>{@code TermuxActivity.dispatchTouchEvent} dismisses the input panel on touch-up for a press
 * on the extra-keys row, before that press reaches the pressed button's click handler. A toggle
 * signal bound to such a button would then see the panel as closed and immediately reopen it,
 * which made the signal unable to close an open panel. For a press that started on the row the
 * visibility captured on touch-down is authoritative; every other caller (keyboard shortcut,
 * delayed macro, programmatic action) uses the live state.</p>
 */
public final class InputPanelTogglePressPolicy {

    private InputPanelTogglePressPolicy() {}

    /**
     * @param pressStartedOnExtraKeys whether the press that delivered the signal started on the
     *                                bottom extra-keys row
     * @param panelVisibleAtPressDown whether the input panel was visible when that press began
     * @param panelVisibleNow         whether the input panel is visible when the signal runs
     * @return whether the panel should be visible after the toggle
     */
    public static boolean targetVisibility(boolean pressStartedOnExtraKeys,
                                           boolean panelVisibleAtPressDown,
                                           boolean panelVisibleNow) {
        final boolean visibleBeforeToggle = pressStartedOnExtraKeys
                ? panelVisibleAtPressDown : panelVisibleNow;
        return !visibleBeforeToggle;
    }
}
