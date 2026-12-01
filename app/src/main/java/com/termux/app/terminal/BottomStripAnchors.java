package com.termux.app.terminal;

/**
 * Which view the bottom edge of the terminal and of the tab panel is anchored to.
 *
 * <p>A value, not a side effect, and deliberately free of any Android type: the terminal window is
 * a {@code RelativeLayout} whose two topmost children are the tab panel and the terminal pager, the
 * pager declared <em>after</em> the panel and therefore painting on top of it. Anchoring both to
 * the same bottom strip is therefore not a redundancy but a defect — the terminal covers the tab
 * panel outright — and it is invisible in the default "tabs at top" arrangement, so only the "tabs
 * at bottom" setting exposes it.
 */
public final class BottomStripAnchors {

    /** Returned for a view that claims no bottom edge, i.e. the tab panel at the top. */
    public static final int NO_BOTTOM_EDGE = 0;

    private BottomStripAnchors() {}

    /**
     * The bottom edges of the terminal and of the tab panel, as {@code [pager, tabs]}.
     *
     * <p>With the tab panel at the top it owns the top edge, so the terminal stops at the bottom
     * strip directly.
     *
     * @param tabsAtBottom whether the tab panel is configured to sit at the bottom.
     * @param tabStripId id of the tab panel view.
     * @param bottomStripId id of the view currently forming the bottom strip — the extra-keys panel,
     *                      or the input panel while it has taken the extra keys' place.
     * @return {@code [pager, tabs]}, with {@link #NO_BOTTOM_EDGE} for a view that has no bottom edge.
     */
    public static int[] pagerAndTabs(boolean tabsAtBottom, int tabStripId, int bottomStripId) {
        return pagerAndTabs(tabsAtBottom, false, tabStripId, bottomStripId);
    }

    /**
     * The same decision with the tab panel's over-terminal mode taken into account.
     *
     * <p>An over-terminal panel is not part of the vertical stack: the terminal runs all the way
     * down to the bottom strip and the strip is painted on top of it. When the tabs are at the
     * bottom, they therefore share the bottom strip's edge with the terminal instead of pushing
     * it up. This is the one arrangement where the two views deliberately coincide on that edge;
     * they no longer overlap as siblings with the terminal declared above, because the strip is
     * drawn after the pager.</p>
     *
     * @param tabsAtBottom whether the tab panel is configured to sit at the bottom.
     * @param overTerminal whether the tab panel floats over the terminal.
     * @param tabStripId id of the tab panel view.
     * @param bottomStripId id of the view currently forming the bottom strip.
     * @return {@code [pager, tabs]}, with {@link #NO_BOTTOM_EDGE} for a view that has no bottom edge.
     */
    public static int[] pagerAndTabs(boolean tabsAtBottom, boolean overTerminal, int tabStripId,
                                     int bottomStripId) {
        if (!tabsAtBottom)
            return new int[]{bottomStripId, NO_BOTTOM_EDGE};
        if (overTerminal)
            return new int[]{bottomStripId, bottomStripId};
        return new int[]{tabStripId, bottomStripId};
    }
}
