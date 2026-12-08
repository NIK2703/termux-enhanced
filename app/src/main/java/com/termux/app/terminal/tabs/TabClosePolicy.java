package com.termux.app.terminal.tabs;

/**
 * Pure policy for the tab-close lifecycle. The controller owns the Android views and animators;
 * this class owns the decisions that can be checked without a device or a layout pass.
 */
public final class TabClosePolicy {

    public enum CloseMode {
        /** The committed strip fits and is centred: fade in place, then close the gap. */
        FITTED_CENTERED,
        /** The strip overflows: fade, then collapse the closing slot frame by frame. */
        WIDTH_COLLAPSE,
        /** The view was not laid out yet; remove it without an animation. */
        IMMEDIATE
    }

    public enum ChangingAction {
        /** Replace the transition so a running width reflow cannot keep suppressing layout. */
        DISABLE_REPLACE,
        /** Turn CHANGING off without cutting off a running heir selection animation. */
        DISABLE_TYPE_ONLY,
        /** No close or open owns the row; restore normal CHANGING. */
        ENABLE
    }

    public static final long FADE_MS = 100L;

    private TabClosePolicy() {}

    /**
     * Choose the geometry once, from the committed visible state.
     *
     * @param startWidth     drawn width of the closing view, or 0 before its first layout
     * @param centeredFitted true when the last live layout fits AND is centred
     * @param ltr            true when the child order is left-to-right
     */
    public static CloseMode resolveCloseMode(int startWidth, boolean centeredFitted, boolean ltr) {
        if (startWidth <= 0) {
            return CloseMode.IMMEDIATE;
        }
        if (centeredFitted && ltr) {
            return CloseMode.FITTED_CENTERED;
        }
        return CloseMode.WIDTH_COLLAPSE;
    }

    /**
     * The single CHANGING decision for an open or a close.
     *
     * <p>A frozen overview and any width-driven owner outrank everything: the row must be laid
     * out live and must not animate a simultaneous reflow. Otherwise a fitted close keeps
     * CHANGING off for its own fade/gap phase.</p>
     */
    public static ChangingAction changingAction(boolean frozen, boolean widthOwner,
                                         boolean fittedOwner) {
        if (frozen || widthOwner) {
            return ChangingAction.DISABLE_REPLACE;
        }
        if (fittedOwner) {
            return ChangingAction.DISABLE_TYPE_ONLY;
        }
        return ChangingAction.ENABLE;
    }

    /**
     * Whether a selection change may animate its title shift and close fade while a geometry
     * owner is running. Width-driven owners and open animations need the row to land live.
     * Centralised here so the populate and selection paths cannot drift apart.
     */
    public static boolean selectionAnimationAllowed(boolean frozen, boolean suppressed,
                                             boolean geometryOwner) {
        return !frozen && !suppressed && !geometryOwner;
    }
}
