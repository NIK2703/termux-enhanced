package com.termux.terminal;

/**
 * Immutable snapshot of the terminal grid geometry shared by the Canvas renderer and the
 * optional native renderer.
 *
 * <p>Java remains authoritative for columns/rows, pty size and visual layout. The native
 * renderer receives this snapshot instead of deriving its own grid from font metrics. The
 * {@link #generation} changes whenever any geometry field changes (or the snapshot is attached
 * to a different session), so native can discard cached layout-dependent state.</p>
 */
public final class TerminalLayout {

    /** Monotonic layout identity; zero until the first snapshot is published. */
    public final long generation;

    /** Grid size. These are the column/row counts the pty was sized for. */
    public final int columns;
    public final int rows;

    /** Rasterisation font size in whole pixels and display density for dp lookups. */
    public final int textSizePx;
    public final float density;

    /** Natural font metrics, before any stretched-grid visual transform. */
    public final float naturalCellWidthPx;
    public final int naturalRowHeightPx;
    public final int ascentPx;
    public final int lineSpacingAndAscentPx;

    /** View size in physical pixels. */
    public final int viewWidthPx;
    public final int viewHeightPx;

    /** Visual grid metrics, identical to the Canvas path's current layout. */
    public final float visualCellWidthPx;
    public final float visualRowHeightPx;
    public final float gridOriginXPx;
    public final float gridOriginYPx;
    public final float scaleX;
    public final float scaleY;

    /** Baseline offset from the top of a visual row, in view pixels. */
    public final float baselineOffsetPx;

    /** True when the natural grid is stretched over the full view. */
    public final boolean stretched;

    public TerminalLayout(
        long generation,
        int columns,
        int rows,
        int textSizePx,
        float density,
        float naturalCellWidthPx,
        int naturalRowHeightPx,
        int ascentPx,
        int lineSpacingAndAscentPx,
        int viewWidthPx,
        int viewHeightPx,
        float visualCellWidthPx,
        float visualRowHeightPx,
        float gridOriginXPx,
        float gridOriginYPx,
        float scaleX,
        float scaleY,
        float baselineOffsetPx,
        boolean stretched
    ) {
        this.generation = generation;
        this.columns = columns;
        this.rows = rows;
        this.textSizePx = textSizePx;
        this.density = density;
        this.naturalCellWidthPx = naturalCellWidthPx;
        this.naturalRowHeightPx = naturalRowHeightPx;
        this.ascentPx = ascentPx;
        this.lineSpacingAndAscentPx = lineSpacingAndAscentPx;
        this.viewWidthPx = viewWidthPx;
        this.viewHeightPx = viewHeightPx;
        this.visualCellWidthPx = visualCellWidthPx;
        this.visualRowHeightPx = visualRowHeightPx;
        this.gridOriginXPx = gridOriginXPx;
        this.gridOriginYPx = gridOriginYPx;
        this.scaleX = scaleX;
        this.scaleY = scaleY;
        this.baselineOffsetPx = baselineOffsetPx;
        this.stretched = stretched;
    }

    /**
     * Returns a copy with a new identity generation, preserving every geometry field.
     */
    public TerminalLayout withGeneration(long newGeneration) {
        return new TerminalLayout(
            newGeneration,
            columns,
            rows,
            textSizePx,
            density,
            naturalCellWidthPx,
            naturalRowHeightPx,
            ascentPx,
            lineSpacingAndAscentPx,
            viewWidthPx,
            viewHeightPx,
            visualCellWidthPx,
            visualRowHeightPx,
            gridOriginXPx,
            gridOriginYPx,
            scaleX,
            scaleY,
            baselineOffsetPx,
            stretched
        );
    }

    /**
     * Returns true when every field except {@link #generation} is identical.
     *
     * <p>Uses exact float comparisons deliberately: the layout is derived deterministically on
     * the UI thread and must not force a native rebuild for a one-ulp recomputation.</p>
     */
    public boolean sameLayout(TerminalLayout other) {
        if (other == null) {
            return false;
        }
        return columns == other.columns
            && rows == other.rows
            && textSizePx == other.textSizePx
            && Float.compare(density, other.density) == 0
            && Float.compare(naturalCellWidthPx, other.naturalCellWidthPx) == 0
            && naturalRowHeightPx == other.naturalRowHeightPx
            && ascentPx == other.ascentPx
            && lineSpacingAndAscentPx == other.lineSpacingAndAscentPx
            && viewWidthPx == other.viewWidthPx
            && viewHeightPx == other.viewHeightPx
            && Float.compare(visualCellWidthPx, other.visualCellWidthPx) == 0
            && Float.compare(visualRowHeightPx, other.visualRowHeightPx) == 0
            && Float.compare(gridOriginXPx, other.gridOriginXPx) == 0
            && Float.compare(gridOriginYPx, other.gridOriginYPx) == 0
            && Float.compare(scaleX, other.scaleX) == 0
            && Float.compare(scaleY, other.scaleY) == 0
            && Float.compare(baselineOffsetPx, other.baselineOffsetPx) == 0
            && stretched == other.stretched;
    }
}
