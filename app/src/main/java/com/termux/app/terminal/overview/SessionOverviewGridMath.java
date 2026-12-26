package com.termux.app.terminal.overview;

import com.termux.view.FiniteMath;

/**
 * Pure geometry for the all-sessions overview.
 *
 * <p>The architecture is deliberately not expressed in rows. A layout is a list of card slots plus
 * the union of the occupied slots ({@code contentBounds}). Centring, scrolling and structural
 * animations consume only those rectangles; the number of rows is a derived detail used only by
 * the compatibility fields below and by tests. Card sizing remains a separate policy: the current
 * policy uses two columns and a two-row page, but callers never branch on a row count.</p>
 *
 * <p>Everything is in pixels. No Android classes are referenced so the geometry can be property
 * tested for any session count, column count, card aspect and window shape.</p>
 */
public final class SessionOverviewGridMath {

    private SessionOverviewGridMath() {}

    /** Column count chosen by the current card-sizing policy. */
    public static final int COLUMNS = 2;

    /** Visible rows used by the current card-sizing policy. */
    public static final int VISIBLE_ROWS = 2;

    /** One card's rectangle in content coordinates, before the view adds its padding. */
    public static final class Slot {
        public final int left;
        public final int top;
        public final int right;
        public final int bottom;

        Slot(int left, int top, int right, int bottom) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }

        public int width() {
            return Math.max(0, right - left);
        }

        public int height() {
            return Math.max(0, bottom - top);
        }

        public float centerX() {
            return (left + right) / 2f;
        }

        public float centerY() {
            return (top + bottom) / 2f;
        }

        Slot translated(int dx, int dy) {
            return new Slot(left + dx, top + dy, right + dx, bottom + dy);
        }
    }

    /**
     * Immutable result of one layout pass. Rows and columns are published as derived metadata;
     * consumers that centre or animate cards must use {@link #slot(int)} / {@link #contentHeight}.
     */
    public static final class Layout {
        public final int sessionCount;
        public final int columns;
        /** Derived: ceil(sessionCount / columns). Not used for centring or transitions. */
        public final int rows;
        public final int gap;
        /** Larger breathing space above the first row and below the last row, in pixels. */
        public final int outerGap;
        public final int availableWidth;
        /** Keyboard-stable height used to size cards. */
        public final int availableHeight;
        /** Height actually visible right now; centring uses this, not {@link #availableHeight}. */
        public final int visibleHeight;
        public final int cardWidth;
        public final int cardHeight;
        /** Width of the union of occupied slots. */
        public final int contentWidth;
        /** Height of the union of occupied slots, without outer gutters. */
        public final int contentHeight;
        public final int gridWidth;
        /** Scrollable content height, including both outer gutters when it overflows. */
        public final int gridHeight;
        /** Left edge of the occupied bounds in content coordinates. */
        public final int left;
        /** Top edge of the occupied bounds in content coordinates. */
        public final int top;
        public final int emptySlots;

        private final Slot[] slots;

        Layout(int sessionCount, int columns, int rows, int gap, int outerGap,
               int availableWidth, int availableHeight, int visibleHeight,
               int contentWidth, int contentHeight,
               int cardWidth, int cardHeight,
               int gridWidth, int gridHeight, int left, int top, Slot[] slots) {
            this.sessionCount = sessionCount;
            this.columns = columns;
            this.rows = rows;
            this.gap = gap;
            this.outerGap = outerGap;
            this.availableWidth = availableWidth;
            this.availableHeight = availableHeight;
            this.visibleHeight = visibleHeight;
            this.contentWidth = contentWidth;
            this.contentHeight = contentHeight;
            this.cardWidth = cardWidth;
            this.cardHeight = cardHeight;
            this.gridWidth = gridWidth;
            this.gridHeight = gridHeight;
            this.left = left;
            this.top = top;
            this.slots = slots;
            this.emptySlots = Math.max(0, columns * rows - sessionCount);
        }

        public boolean hasCards() {
            if (sessionCount <= 0 || cardWidth <= 0 || cardHeight <= 0
                    || slots.length != sessionCount) {
                return false;
            }
            for (Slot slot : slots) {
                if (slot == null) {
                    return false;
                }
            }
            return true;
        }

        /** True when the occupied content plus its outer gutters needs scrolling. */
        public boolean isScrollable() {
            return gridHeight > visibleHeight;
        }

        /** Logical slot for a card index, before RTL mirroring. */
        public Slot slot(int index) {
            if (index < 0 || index >= slots.length) {
                return null;
            }
            return slots[index];
        }

        /**
         * Visual left edge of a slot. RTL mirrors each rectangle inside the available width, so a
         * single centred card stays exactly where it was.
         */
        public int visualLeft(int index, boolean rtl) {
            final Slot slot = slot(index);
            if (slot == null) {
                return 0;
            }
            return rtl ? availableWidth - slot.right : slot.left;
        }

        public float centerX(int index, boolean rtl) {
            final Slot slot = slot(index);
            if (slot == null) {
                return 0f;
            }
            return rtl ? availableWidth - slot.centerX() : slot.centerX();
        }

        public float centerY(int index) {
            final Slot slot = slot(index);
            return slot == null ? 0f : slot.centerY();
        }

        public int slotCount() {
            return slots.length;
        }
    }

    private static Layout degenerateLayout(int sessionCount, int columns, GridMetrics metrics) {
        return buildLayout(sessionCount, columns, metrics.gap, metrics.outerGap,
                metrics.sideGap, metrics.safeWidth, metrics.safeHeight, 0, 0);
    }

    /**
     * Place already-sized cards. Both public overloads end here so the gap rules cannot drift
     * apart. The only row arithmetic is local to slot generation; nothing downstream reads it.
     */
    public static Layout buildLayout(int sessionCount, int columns, int gap, int outerGap,
                                     int availableWidth, int availableHeight,
                                     int cardWidth, int cardHeight) {
        // A negative side gap keeps the historical centring for callers that do not opt into a
        // separate screen-edge inset.
        return buildLayout(sessionCount, columns, gap, outerGap, -1,
                availableWidth, availableHeight, cardWidth, cardHeight);
    }

    static Layout buildLayout(int sessionCount, int columns, int gap, int outerGap, int sideGap,
                              int availableWidth, int availableHeight,
                              int cardWidth, int cardHeight) {
        final int safeWidth = Math.max(0, availableWidth);
        final int safeHeight = Math.max(0, availableHeight);
        final boolean hasSideGap = sideGap >= 0;
        final int safeSideGap = Math.max(0, sideGap);
        final Slot[] slots = new Slot[Math.max(0, sessionCount)];
        if (hasInvalidCardSize(sessionCount, columns, cardWidth, cardHeight)) {
            final int derivedColumns = sessionCount > 0 ? Math.max(0, columns) : 0;
            final int derivedRows = sessionCount > 0 && derivedColumns > 0
                    ? (sessionCount + derivedColumns - 1) / derivedColumns : 0;
            return new Layout(sessionCount, derivedColumns, derivedRows, gap, outerGap,
                    safeWidth, safeHeight, safeHeight, 0, 0,
                    Math.max(0, cardWidth), Math.max(0, cardHeight),
                    0, 0, 0, 0, new Slot[0]);
        }

        int contentWidth = 0;
        int contentHeight = 0;
        for (int i = 0; i < sessionCount; i++) {
            final int row = i / columns;
            final int column = i % columns;
            final int leadingLeft = column * (cardWidth + gap);
            final int leadingTop = row * (cardHeight + gap);
            final Slot slot = new Slot(leadingLeft, leadingTop,
                    leadingLeft + cardWidth, leadingTop + cardHeight);
            slots[i] = slot;
            contentWidth = Math.max(contentWidth, slot.right);
            contentHeight = Math.max(contentHeight, slot.bottom);
        }

        // Centre the union of occupied slots, not a reserved full grid. A single card therefore
        // lands in the middle of the viewport on both axes without a special case. The side gap
        // is a floor for that centring: a full-width row gets exactly the configured screen-edge
        // inset, while a narrower row stays centred instead of being pushed to the left.
        // A policy that supplies cards wider than the viewport must not centre them into a
        // negative left edge; keep the first column reachable instead.
        final int centeredLeft = (safeWidth - contentWidth) / 2;
        final int roomForCentring = Math.max(0, safeWidth - contentWidth);
        final int dx;
        if (hasSideGap) {
            dx = Math.max(0,
                    Math.min(Math.max(centeredLeft, safeSideGap), roomForCentring));
        } else {
            dx = Math.max(0, centeredLeft);
        }
        final int top;
        final int gridHeight;
        if (contentHeight + outerGap * 2 <= safeHeight) {
            top = Math.max(0, (safeHeight - contentHeight) / 2);
            gridHeight = safeHeight;
        } else {
            top = outerGap;
            gridHeight = contentHeight + outerGap * 2;
        }
        for (int i = 0; i < slots.length; i++) {
            slots[i] = slots[i].translated(dx, top);
        }

        final int derivedRows = (sessionCount + columns - 1) / columns;
        return new Layout(sessionCount, columns, derivedRows, gap, outerGap,
                safeWidth, safeHeight, safeHeight,
                contentWidth, contentHeight, cardWidth, cardHeight,
                contentWidth, gridHeight, dx, top, slots);
    }

    /** Recompute only the vertical placement for the viewport that is actually visible. */
    public static Layout recenter(Layout layout, int visibleHeightPx) {
        if (!layout.hasCards()) {
            return layout;
        }
        final int visibleHeight = Math.max(0, visibleHeightPx);
        final int top;
        final int gridHeight;
        if (layout.contentHeight + layout.outerGap * 2 <= visibleHeight) {
            top = Math.max(0, (visibleHeight - layout.contentHeight) / 2);
            gridHeight = visibleHeight;
        } else {
            top = layout.outerGap;
            gridHeight = layout.contentHeight + layout.outerGap * 2;
        }
        if (layout.top == top && layout.gridHeight == gridHeight
                && layout.visibleHeight == visibleHeight) {
            return layout;
        }
        final int dy = top - layout.top;
        final Slot[] slots = new Slot[layout.slots.length];
        for (int i = 0; i < slots.length; i++) {
            slots[i] = layout.slots[i].translated(0, dy);
        }
        return new Layout(layout.sessionCount, layout.columns, layout.rows,
                layout.gap, layout.outerGap,
                layout.availableWidth, layout.availableHeight, visibleHeight,
                layout.contentWidth, layout.contentHeight,
                layout.cardWidth, layout.cardHeight,
                layout.gridWidth, gridHeight, layout.left, top, slots);
    }

    /**
     * Largest card that fits one visible slot under the current column/row policy.
     *
     * <p>Stretch mode fills this size; the natural-metric path uses it as the outer bound for a
     * fitted raster. The size depends only on the supplied viewport, so a viewport that rotates
     * can recompute it from its new measured dimensions instead of reusing the old slot.</p>
     *
     * @return packed {@code {width, height}}; an axis is zero when the viewport cannot fit a card
     *         on that axis. {@link #computeFill} returns an empty layout when either is zero.
     */
    public static int[] fillCardSize(int availableWidth, int availableHeight,
                                     int gap, int outerGap) {
        return fillCardSize(availableWidth, availableHeight, gap, outerGap,
                Math.max(1, gap));
    }

    /**
     * Same as {@link #fillCardSize(int, int, int, int)} with an explicit screen-edge inset.
     *
     * <p>{@code sideGap} is used once on the left and once on the right; {@code gap} remains the
     * distance between neighbouring columns. Passing the gap for both is the historical
     * behaviour and is what the four-argument overload does.</p>
     */
    public static int[] fillCardSize(int availableWidth, int availableHeight,
                                     int gap, int outerGap, int sideGap) {
        final GridMetrics metrics = new GridMetrics(availableWidth, availableHeight,
                gap, outerGap, sideGap);
        final int minVisibleHeight = verticalInset(metrics.gap, metrics.outerGap);
        final int totalHorizontalInset =
                horizontalInset(COLUMNS, metrics.gap, metrics.sideGap);
        final int cardWidth = (metrics.safeWidth - totalHorizontalInset) / COLUMNS;
        final int cardHeight = (metrics.safeHeight - minVisibleHeight) / VISIBLE_ROWS;
        return new int[]{Math.max(0, cardWidth), Math.max(0, cardHeight)};
    }

    /**
     * Fill every visible slot with the largest card the policy allows.
     *
     * <p>Stretch mode uses this instead of an externally supplied exact size. The grid therefore
     * derives its cards from the dimensions of the layout pass it is currently measuring, not
     * from a previous orientation. Extra rows keep the same card size and become scrollable.</p>
     */
    public static Layout computeFill(int sessionCount, int availableWidth, int availableHeight,
                                     int gap, int outerGap) {
        return computeFill(sessionCount, availableWidth, availableHeight,
                gap, outerGap, Math.max(1, gap));
    }

    public static Layout computeFill(int sessionCount, int availableWidth, int availableHeight,
                                     int gap, int outerGap, int sideGap) {
        final int[] card = fillCardSize(availableWidth, availableHeight, gap, outerGap, sideGap);
        return compute(sessionCount, availableWidth, availableHeight,
                gap, outerGap, sideGap, card[0], card[1]);
    }

    /** Place an already-known exact card size; no aspect arithmetic or rounding happens. */
    public static Layout compute(int sessionCount, int availableWidth, int availableHeight,
                                 int gap, int cardWidth, int cardHeight) {
        return compute(sessionCount, availableWidth, availableHeight,
                gap, gap, cardWidth, cardHeight);
    }

    public static Layout compute(int sessionCount, int availableWidth, int availableHeight,
                                 int gap, int outerGap, int cardWidth, int cardHeight) {
        return compute(sessionCount, availableWidth, availableHeight, gap, outerGap,
                Math.max(1, gap), cardWidth, cardHeight);
    }

    public static Layout compute(int sessionCount, int availableWidth, int availableHeight,
                                 int gap, int outerGap, int sideGap,
                                 int cardWidth, int cardHeight) {
        final GridMetrics metrics = new GridMetrics(availableWidth, availableHeight,
                gap, outerGap, sideGap);
        final int columns = COLUMNS;
        final int totalHorizontalInset =
                horizontalInset(columns, metrics.gap, metrics.sideGap);
        final int minVisibleHeight = verticalInset(metrics.gap, metrics.outerGap);
        if (sessionCount <= 0 || metrics.safeWidth <= totalHorizontalInset
                || metrics.safeHeight <= minVisibleHeight || cardWidth <= 0 || cardHeight <= 0) {
            return degenerateLayout(sessionCount, columns, metrics);
        }
        // Trim an oversized exact card instead of shrinking the gutters. Both axes shrink by the
        // same factor so the preview keeps its aspect.
        final int maxCardWidth = (metrics.safeWidth - totalHorizontalInset) / columns;
        if (maxCardWidth < 1) {
            return degenerateLayout(sessionCount, columns, metrics);
        }
        int width = cardWidth;
        int height = cardHeight;
        if (width > maxCardWidth) {
            final float trim = (float) maxCardWidth / width;
            height = Math.max(1, (int) Math.floor(height * trim));
            width = maxCardWidth;
        }
        return buildLayout(sessionCount, columns, metrics.gap, metrics.outerGap,
                metrics.sideGap, metrics.safeWidth, metrics.safeHeight, width, height);
    }

    /** Compute card size and placement from a content-area aspect ratio. */
    public static Layout compute(int sessionCount, int availableWidth, int availableHeight, int gap) {
        return compute(sessionCount, availableWidth, availableHeight, gap, gap, 0d);
    }

    public static Layout compute(int sessionCount, int availableWidth, int availableHeight,
                                 int gap, double cardAspect) {
        return compute(sessionCount, availableWidth, availableHeight, gap, gap, cardAspect);
    }

    public static Layout compute(int sessionCount, int availableWidth, int availableHeight,
                                 int gap, int outerGap, double cardAspect) {
        return compute(sessionCount, availableWidth, availableHeight, gap, outerGap,
                Math.max(1, gap), cardAspect);
    }

    public static Layout compute(int sessionCount, int availableWidth, int availableHeight,
                                 int gap, int outerGap, int sideGap, double cardAspect) {
        final GridMetrics metrics = new GridMetrics(availableWidth, availableHeight,
                gap, outerGap, sideGap);
        final int columns = COLUMNS;
        if (isDegenerate(sessionCount, metrics.safeWidth, metrics.safeHeight)) {
            return degenerateLayout(sessionCount, columns, metrics);
        }
        final double aspect = isValidAspect(cardAspect)
                ? cardAspect
                : (double) metrics.safeWidth / metrics.safeHeight;
        final int totalGapX = horizontalInset(columns, metrics.gap, metrics.sideGap);
        final int totalGapYVisible = verticalInset(metrics.gap, metrics.outerGap);
        if (metrics.safeWidth <= totalGapX || metrics.safeHeight <= totalGapYVisible) {
            return degenerateLayout(sessionCount, columns, metrics);
        }
        final double maxCardWidthByWidth = (metrics.safeWidth - totalGapX) / (double) columns;
        final double maxCardWidthByHeight =
                ((metrics.safeHeight - totalGapYVisible) / (double) VISIBLE_ROWS) * aspect;
        int cardWidth = Math.max(0,
                (int) Math.floor(Math.min(maxCardWidthByWidth, maxCardWidthByHeight)));
        int cardHeight = (int) Math.floor(cardWidth / aspect);
        if (cardWidth > 0 && cardHeight == 0) {
            cardHeight = 1;
            cardWidth = Math.min(cardWidth, Math.max(1, (int) Math.floor(aspect)));
        }
        if (metrics.safeWidth - columns * cardWidth < totalGapX) {
            cardWidth = Math.max(1, (metrics.safeWidth - totalGapX) / columns);
            cardHeight = Math.max(1, (int) Math.floor(cardWidth / aspect));
        }
        return buildLayout(sessionCount, columns, metrics.gap, metrics.outerGap,
                metrics.sideGap, metrics.safeWidth, metrics.safeHeight, cardWidth, cardHeight);
    }

    /** Clamped frame and gutter inputs shared by the card-size and layout formulas. */
    private static final class GridMetrics {
        final int safeWidth;
        final int safeHeight;
        final int gap;
        final int sideGap;
        final int outerGap;

        GridMetrics(int availableWidth, int availableHeight, int gap, int outerGap, int sideGap) {
            this.safeWidth = Math.max(0, availableWidth);
            this.safeHeight = Math.max(0, availableHeight);
            this.gap = Math.max(1, gap);
            this.sideGap = Math.max(0, sideGap);
            this.outerGap = Math.max(0, outerGap);
        }
    }

    /** Horizontal room consumed by both screen-edge insets and the gaps between columns. */
    private static int horizontalInset(int columns, int effectiveGap, int effectiveSideGap) {
        return effectiveSideGap * 2 + effectiveGap * (columns - 1);
    }

    /** Vertical room reserved for the gaps between visible rows and both outer gutters. */
    private static int verticalInset(int effectiveGap, int effectiveOuter) {
        return effectiveGap * (VISIBLE_ROWS - 1) + effectiveOuter * 2;
    }

    private static boolean hasInvalidCardSize(int sessionCount, int columns,
                                              int cardWidth, int cardHeight) {
        return sessionCount <= 0 || columns <= 0 || cardWidth <= 0 || cardHeight <= 0;
    }

    private static boolean isDegenerate(int sessionCount, int width, int height) {
        return sessionCount <= 0 || width <= 0 || height <= 0;
    }

    private static boolean isValidAspect(double aspect) {
        return aspect > 0 && FiniteMath.isFinite(aspect);
    }
}
