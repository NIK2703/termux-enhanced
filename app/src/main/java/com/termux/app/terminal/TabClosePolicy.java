package com.termux.app.terminal;

import com.termux.app.TermuxAppConstants;

/**
 * Pure policy for the tab-close lifecycle. The controller owns the Android views and animators;
 * this class owns the decisions that can be checked without a device or a layout pass.
 */
final class TabClosePolicy {

    enum CloseMode {
        /** The committed strip fits and is centred: fade in place, then close the gap. */
        FITTED_CENTERED,
        /** The strip overflows: fade, then collapse the closing slot frame by frame. */
        WIDTH_COLLAPSE,
        /** The view was not laid out yet; remove it without an animation. */
        IMMEDIATE
    }

    enum ChangingAction {
        /** Replace the transition so a running width reflow cannot keep suppressing layout. */
        DISABLE_REPLACE,
        /** Turn CHANGING off without cutting off a running heir selection animation. */
        DISABLE_TYPE_ONLY,
        /** Turn CHANGING on without replacing the transition that is already running. */
        ENABLE_TYPE_ONLY,
        /** No close or open owns the row; restore normal CHANGING. */
        ENABLE
    }

    static final long FADE_MS = 100L;
    static final long SETTLE_MS = TermuxAppConstants.TabStrip.REFLOW_DURATION_MS;

    private TabClosePolicy() {}

    /**
     * Choose the geometry once, from the committed visible state.
     *
     * @param startWidth     drawn width of the closing view, or 0 before its first layout
     * @param centeredFitted true when the last live layout fits AND is centred
     * @param ltr            true when the child order is left-to-right
     */
    static CloseMode resolveCloseMode(int startWidth, boolean centeredFitted, boolean ltr) {
        if (startWidth <= 0) return CloseMode.IMMEDIATE;
        if (centeredFitted && ltr) return CloseMode.FITTED_CENTERED;
        return CloseMode.WIDTH_COLLAPSE;
    }

    /**
     * The single CHANGING decision for an open or a close.
     *
     * <p>A frozen overview and any width-driven owner outrank everything: the row must be laid
     * out live and must not animate a simultaneous reflow. Otherwise a fitted close allows only
     * its heir's already-running type animation, while a fitted close in its fade phase keeps
     * CHANGING off.</p>
     */
    static ChangingAction changingAction(boolean frozen, boolean widthOwner,
                                         boolean heirActive, boolean fittedOwner) {
        if (frozen || widthOwner) return ChangingAction.DISABLE_REPLACE;
        if (heirActive) return ChangingAction.ENABLE_TYPE_ONLY;
        if (fittedOwner) return ChangingAction.DISABLE_TYPE_ONLY;
        return ChangingAction.ENABLE;
    }

    /** A fitted close may animate its heir only when no width-driven owner needs live layout. */
    static boolean heirTransitionAllowed(boolean frozen, boolean widthOwner) {
        return !frozen && !widthOwner;
    }
}
