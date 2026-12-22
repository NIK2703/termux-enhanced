package com.termux.view;

/**
 * Typography-independent caches shared by renderer configurations that live on one thread.
 *
 * <p>A {@link TerminalView} owns one set for its live renderers; each preview raster thread owns
 * one set for its preview renderers. Renderers on different threads never share a set because the
 * caches are not thread-safe. Entries are keyed by the complete typography/paint configuration, so
 * a set can survive font size and typeface changes; {@link #clearFrontCaches()} drops the
 * configuration-direct-mapped front references while keeping the bounded advance and paint tables,
 * and {@link #trim()} releases everything under memory pressure or on view detach.</p>
 */
final class RendererCacheSet {
    final RunAdvanceCache runAdvances = new RunAdvanceCache();
    final VisualShapedGlyphCache.FrontCache visualFront = new VisualShapedGlyphCache.FrontCache();
    final EmojiBatchShapedCache.FrontCache emojiFront = new EmojiBatchShapedCache.FrontCache();
    final VectorPaintPool vectorPaints = new VectorPaintPool();

    /** Drop shaped-run front references that no longer match the active renderer configuration. */
    void clearFrontCaches() {
        visualFront.clear();
        emojiFront.clear();
    }

    /** Release every shared cache entry, its tables and pooled objects. */
    void trim() {
        runAdvances.release();
        visualFront.release();
        emojiFront.release();
        vectorPaints.release();
    }
}
