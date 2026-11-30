package com.termux.app.terminal;

/**
 * Decides which swipe gestures stay on the input-panel toggle button while the quick-action row
 * exists.
 *
 * <p>With "Additional input panel buttons" enabled, the paste and attach actions belong to the
 * visible row, so their hidden swipes must not fire even when the panel is closed and the row is
 * not on screen. The history swipe is the exception: it stays available while the panel is
 * closed, because the row is only shown with the open panel. Disabling the row preference brings
 * all swipes back as the fallback.</p>
 */
public final class InputPanelToggleGesturePolicy {

    private InputPanelToggleGesturePolicy() {}

    /**
     * Whether an upward swipe on the toggle should open the message-history popup.
     *
     * @param panelOpen          whether the input panel was open when the gesture started
     * @param quickActionsEnabled whether the additional action buttons are enabled
     */
    public static boolean handlesHistorySwipe(boolean panelOpen, boolean quickActionsEnabled) {
        return !panelOpen || !quickActionsEnabled;
    }

    /**
     * Whether downward (clipboard) and leftward (attach file) swipes on the toggle should still
     * run. They are disabled for as long as the quick-action row preference is on, regardless of
     * the panel state, so the hidden gesture cannot duplicate a visible button.
     */
    public static boolean handlesPasteAndAttachSwipes(boolean quickActionsEnabled) {
        return !quickActionsEnabled;
    }
}
