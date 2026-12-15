package com.termux.app.terminal.tabs;

/**
 * Pure width policy for the tab strip. The controller owns the measured title and the views;
 * this class owns the arithmetic that must stay identical between selected and inactive states.
 *
 * <p>A tab is frozen at its selected-state width. The inactive state keeps the same outer width
 * and reclaims the close footprint through the title slot or through the root gravity, so
 * selecting a tab never changes its width.</p>
 */
public final class TabWidthPolicy {

    private TabWidthPolicy() {}

    /** Title content width used by the stable outer width. Truncated titles use the base cap. */
    public static int contentWidth(boolean truncated, int naturalWidthPx, int baseMaxWidthPx) {
        if (truncated) {
            return Math.max(0, baseMaxWidthPx);
        }
        return Math.max(0, Math.min(naturalWidthPx, baseMaxWidthPx));
    }

    /** Outer width of a tab, excluding its trailing layout margin. */
    public static int stableWidth(int padStartPx, int padEndPx, int gapPx, int closeWidthPx,
                           int contentWidthPx) {
        return Math.max(0, padStartPx) + Math.max(0, contentWidthPx)
                + Math.max(0, gapPx) + Math.max(0, closeWidthPx)
                + Math.max(0, padEndPx);
    }

    /**
     * Title width in the selected state. A truncated title includes the close gap because its
     * close button has no start margin; a short title keeps its natural width and the gap is
     * carried by the close button's margin.
     */
    public static int selectedTitleWidth(boolean truncated, int contentWidthPx,
                                  int baseMaxWidthPx, int gapPx) {
        if (!truncated) {
            return Math.max(0, contentWidthPx);
        }
        return Math.max(0, baseMaxWidthPx) + Math.max(0, gapPx);
    }

    /**
     * Title width in the inactive state. A truncated title fills the whole inner width; a short
     * title keeps its natural width and is centred by the root's horizontal gravity.
     */
    public static int inactiveTitleWidth(boolean truncated, int stableWidthPx, int padStartPx,
                                  int contentWidthPx) {
        if (!truncated) {
            return Math.max(0, contentWidthPx);
        }
        return Math.max(0, stableWidthPx - 2 * Math.max(0, padStartPx));
    }

    /**
     * Leading footprint of the command-status bookend when an inactive tab shows one.
     *
     * <p>It mirrors the close button's slot: the same outer padding, a slot as wide as the
     * close button, and the same gap before the title. The dot is centred inside that slot by
     * the drawable metrics, so its visible ink and its padding match the cross glyph on the
     * other side instead of merely matching the outer dimensions.</p>
     */
    public static int statusFootprint(int padEndPx, int slotWidthPx, int gapPx) {
        return Math.max(0, padEndPx) + Math.max(0, slotWidthPx) + Math.max(0, gapPx);
    }

    /** Physical start of a status-aware inactive title. It is anchored to the dot's gap. */
    public static int statusTitleStart(boolean rtl, int stableWidthPx, int statusFootprintPx,
                                       int titleWidthPx) {
        if (rtl) {
            return Math.max(0, stableWidthPx - Math.max(0, statusFootprintPx)
                    - Math.max(0, titleWidthPx));
        }
        return Math.max(0, statusFootprintPx);
    }

    /** Start margin of the close button in the selected state. */
    public static int selectedCloseMargin(boolean truncated, int gapPx) {
        return truncated ? 0 : Math.max(0, gapPx);
    }

    /**
     * Centred offset of the title+close group inside the content box. Unlike
     * {@link #titleStart}, this keeps a negative result: when the group is wider than the
     * content, the real LinearLayout shifts it left (LTR) so its children overflow both edges.
     */
    public static int groupOffset(int stableWidthPx, int padStartPx, int padEndPx,
                                  int titleWidthPx, int closeMarginPx, int closeWidthPx,
                                  boolean closeVisible) {
        final int contentWidth = Math.max(0, stableWidthPx
                - Math.max(0, padStartPx) - Math.max(0, padEndPx));
        final int groupWidth = Math.max(0, titleWidthPx)
                + (closeVisible
                        ? Math.max(0, closeMarginPx) + Math.max(0, closeWidthPx)
                        : 0);
        return (contentWidth - groupWidth) / 2;
    }

    /** Physical left edge of the title for a pre-computed centred {@code offsetPx}. */
    public static int titleStartFromOffset(boolean rtl, int stableWidthPx, int padStartPx,
                                           int offsetPx, int titleWidthPx) {
        final int padStart = Math.max(0, padStartPx);
        if (rtl) {
            return Math.max(0, stableWidthPx - padStart - offsetPx
                    - Math.max(0, titleWidthPx));
        }
        return padStart + offsetPx;
    }

    /**
     * Physical left edge of the title inside a fixed-width tab.
     *
     * <p>The root centres its children as a group. Selected short titles include the close
     * footprint in that group; inactive titles leave it out and centre alone. The result is used
     * by the selection animation, so it must agree with the real layout in both directions.</p>
     */
    public static int titleStart(boolean rtl, int stableWidthPx, int padStartPx, int padEndPx,
                          int titleWidthPx, int closeMarginPx, int closeWidthPx,
                          boolean closeVisible) {
        final int titleWidth = Math.max(0, titleWidthPx);
        final int offset = Math.max(0, groupOffset(stableWidthPx, padStartPx, padEndPx,
                titleWidth, closeMarginPx, closeWidthPx, closeVisible));
        return titleStartFromOffset(rtl, stableWidthPx, padStartPx, offset, titleWidth);
    }

    /**
     * All per-state title values in one immutable result. The controller stores these in its
     * render state and both the live selection and the swipe interpolation read the same
     * numbers instead of rebuilding the formula with slightly different arguments.
     */
    public static final class Geometry {
        public final boolean truncated;
        public final int stableWidth;
        public final int contentWidth;
        public final int selectedTitleWidth;
        public final int inactiveTitleWidth;
        public final int selectedCloseMargin;
        public final int selectedTitleStart;
        public final int inactiveTitleStart;

        Geometry(boolean truncated, int stableWidth, int contentWidth,
                 int selectedTitleWidth, int inactiveTitleWidth, int selectedCloseMargin,
                 int selectedTitleStart, int inactiveTitleStart) {
            this.truncated = truncated;
            this.stableWidth = stableWidth;
            this.contentWidth = contentWidth;
            this.selectedTitleWidth = selectedTitleWidth;
            this.inactiveTitleWidth = inactiveTitleWidth;
            this.selectedCloseMargin = selectedCloseMargin;
            this.selectedTitleStart = selectedTitleStart;
            this.inactiveTitleStart = inactiveTitleStart;
        }

        public int desiredTitleWidth(boolean closeVisible) {
            return closeVisible ? selectedTitleWidth : inactiveTitleWidth;
        }
    }

    /**
     * Resolve every width/start value from the measured title and the current strip metrics.
     * {@code rtl} only affects the physical start; the widths are direction-independent.
     */
    public static Geometry measure(boolean rtl, boolean truncated, int naturalWidthPx,
                            int baseMaxWidthPx, int padStartPx, int padEndPx,
                            int gapPx, int closeWidthPx) {
        return measure(rtl, truncated, naturalWidthPx, baseMaxWidthPx, padStartPx, padEndPx,
                gapPx, closeWidthPx, false);
    }

    /**
     * Resolve the same geometry, optionally with the command-status bookend occupying the
     * leading edge of an inactive tab.
     *
     * <p>The status-aware inactive title keeps the selected width. That makes the bookend the
     * only moving part: the title slides between the dot and the close without a second
     * truncation cut, and the tab's outer width is still the frozen selected width.</p>
     */
    public static Geometry measure(boolean rtl, boolean truncated, int naturalWidthPx,
                            int baseMaxWidthPx, int padStartPx, int padEndPx,
                            int gapPx, int closeWidthPx, boolean statusVisible) {
        final int contentWidth = contentWidth(truncated, naturalWidthPx, baseMaxWidthPx);
        final int stableWidth = stableWidth(padStartPx, padEndPx, gapPx, closeWidthPx,
                contentWidth);
        final int selectedTitleWidth = selectedTitleWidth(truncated, contentWidth,
                baseMaxWidthPx, gapPx);
        final int inactiveTitleWidth = statusVisible
                ? selectedTitleWidth
                : inactiveTitleWidth(truncated, stableWidth, padStartPx, contentWidth);
        final int selectedCloseMargin = selectedCloseMargin(truncated, gapPx);
        // Without a status the inactive state mirrors padStart on both sides. With a status the
        // title sits after the close-width bookend and keeps the selected width.
        final int selectedTitleStart = titleStart(rtl, stableWidth, padStartPx, padEndPx,
                selectedTitleWidth, selectedCloseMargin, closeWidthPx, true);
        final int inactiveTitleStart = statusVisible
                ? statusTitleStart(rtl, stableWidth,
                        statusFootprint(padEndPx, closeWidthPx, gapPx), inactiveTitleWidth)
                : titleStart(rtl, stableWidth, padStartPx, padStartPx,
                        inactiveTitleWidth, 0, closeWidthPx, false);
        return new Geometry(truncated, stableWidth, contentWidth, selectedTitleWidth,
                inactiveTitleWidth, selectedCloseMargin, selectedTitleStart,
                inactiveTitleStart);
    }
}
