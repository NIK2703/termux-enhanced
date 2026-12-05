package com.termux.terminal;

import android.os.Build;
import android.os.Trace;

/**
 * Perfetto/atrace wrappers for the Java terminal path.
 *
 * <p>This source set is compiled only when Gradle is configured with
 * {@code -PtermuxTerminalTrace=true}. Normal builds use the no-op implementation from
 * {@code src/noTrace/java}, so this tracing implementation and its imports are not part of a
 * normal build.</p>
 *
 * <p>Always pair {@link #beginSection(String)} with {@link #endSection(boolean)} in a
 * {@code finally} block. The boolean return value is {@code false} when tracing is disabled, so
 * the no-op path does not call {@link Trace#endSection()} and cannot unbalance an outer
 * section.</p>
 */
public final class TerminalTrace {

    public static final boolean ENABLED = true;

    // View / input.
    public static final String TAG_VIEW_DRAW = "termux.view.draw";
    public static final String TAG_VIEW_SCREEN_UPDATE = "termux.view.screenUpdate";
    public static final String TAG_VIEW_REPAINT = "termux.view.repaint";
    public static final String TAG_VIEW_UPDATE_SIZE = "termux.view.updateSize";
    public static final String TAG_VIEW_LAYOUT = "termux.view.layout";
    public static final String TAG_VIEW_TOUCH = "termux.view.touch";
    public static final String TAG_VIEW_KEY = "termux.view.key";
    public static final String TAG_VIEW_SCROLLBAR = "termux.view.scrollbar";
    public static final String TAG_VIEW_SELECTION = "termux.view.selection";

    // Renderer.
    public static final String TAG_RENDER_FRAME = "termux.render.frame";
    public static final String TAG_RENDER_BACKGROUND = "termux.render.background";
    public static final String TAG_RENDER_VISUAL_BACKGROUND = "termux.render.visualBackground";
    public static final String TAG_RENDER_VISUAL_MINIFONT = "termux.render.visualMinifont";
    public static final String TAG_RENDER_MINIFONT = "termux.render.minifont";
    public static final String TAG_RENDER_RUN_BACKGROUND = "termux.render.runBackground";
    public static final String TAG_RENDER_RUN_TEXT = "termux.render.runText";
    public static final String TAG_RENDER_CACHE = "termux.render.cache";

    // Emulator / session.
    public static final String TAG_EMULATOR_APPEND = "termux.emulator.append";
    public static final String TAG_EMULATOR_RESIZE = "termux.emulator.resize";
    public static final String TAG_SESSION_OUTPUT = "termux.session.output";
    public static final String TAG_SESSION_UPDATE_SIZE = "termux.session.updateSize";
    public static final String TAG_SESSION_NOTIFY = "termux.session.notify";

    // Overview snapshots and raster lanes.
    public static final String TAG_SNAPSHOT_CAPTURE = "termux.snapshot.capture";
    public static final String TAG_PREVIEW_RENDER = "termux.preview.render";
    public static final String TAG_PREVIEW_LANE = "termux.preview.lane";
    public static final String TAG_FRAME_LANE = "termux.frame.lane";
    public static final String TAG_FRAME_RENDER_FIRST = "termux.frame.renderFirst";
    public static final String TAG_OVERVIEW_CARD_SNAPSHOT = "termux.overview.cardSnapshot";
    public static final String TAG_OVERVIEW_CARD_RENDER = "termux.overview.cardRender";
    public static final String TAG_OVERVIEW_TEXT_CHANGED = "termux.overview.textChanged";

    // Counters. Names are stable so Perfetto queries survive code changes.
    public static final String COUNTER_RENDER_ROWS = "termux.render.rows";
    public static final String COUNTER_RENDER_RUNS = "termux.render.runs";
    public static final String COUNTER_RENDER_COLUMNS = "termux.render.columns";
    public static final String COUNTER_RENDER_CACHE_HITS = "termux.render.cacheHits";
    public static final String COUNTER_RENDER_CACHE_MISSES = "termux.render.cacheMisses";
    public static final String COUNTER_RENDER_CACHE_ROWS = "termux.render.cacheRows";
    public static final String COUNTER_RENDER_FULL_FRAMES = "termux.render.fullFrames";
    public static final String COUNTER_RENDER_PARTIAL_FRAMES = "termux.render.partialFrames";
    public static final String COUNTER_RENDER_FULL_FRAME_REASON = "termux.render.fullFrameReason";
    public static final String COUNTER_RENDER_DIRTY_ROWS = "termux.render.dirtyRows";
    public static final String COUNTER_RENDER_CACHE_RECORDS = "termux.render.cacheRecords";
    public static final String COUNTER_RENDER_DIRECT_ROWS = "termux.render.directRows";
    public static final String COUNTER_RENDER_CACHE_FILL_DEFERRED = "termux.render.cacheFillDeferred";
    public static final String COUNTER_RENDER_MINIFONT_ROWS = "termux.render.minifontRows";
    public static final String COUNTER_RENDER_MINIFONT_GLYPHS = "termux.render.minifontGlyphs";
    public static final String COUNTER_RENDER_VISUAL_RUN_BUILDS = "termux.render.visualRunBuilds";
    public static final String COUNTER_RENDER_VISUAL_RUNS_REUSED = "termux.render.visualRunsReused";
    public static final String COUNTER_RENDER_TEXT_RUNS_SKIPPED = "termux.render.textRunsSkipped";
    public static final String COUNTER_RENDER_TEXT_RUNS_DRAWN = "termux.render.textRunsDrawn";
    public static final String COUNTER_RENDER_TEXT_RUNS_MERGED = "termux.render.textRunsMerged";
    public static final String COUNTER_RENDER_TEXT_PICTURE_HITS = "termux.render.textPictureHits";
    public static final String COUNTER_RENDER_TEXT_PICTURE_RECORDS =
        "termux.render.textPictureRecords";
    public static final String COUNTER_RENDER_MINIFONT_STATE_BEGINS =
        "termux.render.minifontStateBegins";
    public static final String COUNTER_RENDER_MINIFONT_STATE_REUSES =
        "termux.render.minifontStateReuses";
    public static final String COUNTER_RENDER_VISUAL_RUN_CACHE_HITS =
        "termux.render.visualRunCacheHits";
    public static final String COUNTER_RENDER_VISUAL_RUN_CACHE_MISSES =
        "termux.render.visualRunCacheMisses";
    public static final String COUNTER_RENDER_VISUAL_RUN_CACHE_RECORDS =
        "termux.render.visualRunCacheRecords";

    private TerminalTrace() {
    }

    /**
     * Start a synchronous Perfetto slice on the calling thread.
     *
     * @return {@code true} when a slice was started; pass it to {@link #endSection(boolean)}.
     */
    public static boolean beginSection(String tag) {
        if (!ENABLED) return false;
        Trace.beginSection(tag);
        return true;
    }

    /** End a slice previously started by {@link #beginSection(String)}. */
    public static void endSection(boolean started) {
        if (started) Trace.endSection();
    }

    /** Record a numeric counter for the current tracing session. */
    public static void counter(String name, long value) {
        if (!ENABLED || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return;
        Trace.setCounter(name, value);
    }
}
