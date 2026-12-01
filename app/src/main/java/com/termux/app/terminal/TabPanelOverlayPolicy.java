package com.termux.app.terminal;

/**
 * Timing and geometry decisions for the over-terminal tab panel.
 *
 * <p>Kept free of Android types so the two things that are easy to get wrong — when a pager
 * callback is a real scroll and how far the floating controls have to rise — can be pinned by
 * plain JVM tests.</p>
 */
public final class TabPanelOverlayPolicy {

    /** How long the strip stays visible after the last interaction or pager scroll. */
    public static final long AUTO_HIDE_DELAY_MS = 1_500L;

    /** Fade-in and rise duration. */
    public static final long FADE_IN_MS = 180L;

    /** Fade-out and settle-back duration. */
    public static final long FADE_OUT_MS = 220L;

    private TabPanelOverlayPolicy() {}

    /**
     * Whether a pager scroll callback actually moved the page.
     *
     * <p>ViewPager2 dispatches {@code onPageScrolled} on layout and when its current item is
     * re-applied, with the same position and offset it already reported. Those callbacks must not
     * reveal the strip: it would appear every time the activity is laid out.</p>
     */
    public static boolean isScrollSample(int previousPosition, float previousOffset,
                                         int position, float offset) {
        return position != previousPosition || Float.compare(offset, previousOffset) != 0;
    }

    /**
     * The distance the floating controls rise when the strip is at the bottom.
     *
     * @param tabPanelHeightPx       measured height of the tab panel.
     * @param tabPanelBottomMarginPx layout margin below the panel, if any.
     */
    public static int liftPx(int tabPanelHeightPx, int tabPanelBottomMarginPx) {
        return Math.max(0, tabPanelHeightPx) + Math.max(0, tabPanelBottomMarginPx);
    }

    /**
     * The effective lift: only a visible over-terminal strip at the bottom lifts anything.
     * A top strip is already at the terminal's edge and needs no movement.
     */
    public static int liftPx(boolean overTerminal, boolean tabsAtBottom, boolean visible,
                             int tabPanelHeightPx, int tabPanelBottomMarginPx) {
        if (!overTerminal || !tabsAtBottom || !visible) return 0;
        return liftPx(tabPanelHeightPx, tabPanelBottomMarginPx);
    }
}
