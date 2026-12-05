package com.termux.terminal;

/**
 * No-op counterpart of the Perfetto/atrace wrapper.
 *
 * <p>This source set is selected for normal builds. It deliberately has no imports and no
 * {@code android.os.Trace} references, so the tracing implementation is not compiled into APKs
 * unless Gradle is configured with {@code -PtermuxTerminalTrace=true}.</p>
 *
 * <p>Tag constants are empty here because nothing consumes them in a no-op build. Keeping the
 * same names lets every call site compile unchanged against either implementation.</p>
 */
public final class TerminalTrace {

    public static final boolean ENABLED = false;

    // View / input.
    public static final String TAG_VIEW_DRAW = "";
    public static final String TAG_VIEW_SCREEN_UPDATE = "";
    public static final String TAG_VIEW_REPAINT = "";
    public static final String TAG_VIEW_UPDATE_SIZE = "";
    public static final String TAG_VIEW_LAYOUT = "";
    public static final String TAG_VIEW_TOUCH = "";
    public static final String TAG_VIEW_KEY = "";
    public static final String TAG_VIEW_SCROLLBAR = "";
    public static final String TAG_VIEW_SELECTION = "";

    // Renderer.
    public static final String TAG_RENDER_FRAME = "";
    public static final String TAG_RENDER_BACKGROUND = "";
    public static final String TAG_RENDER_VISUAL_BACKGROUND = "";
    public static final String TAG_RENDER_VISUAL_MINIFONT = "";
    public static final String TAG_RENDER_MINIFONT = "";
    public static final String TAG_RENDER_RUN_BACKGROUND = "";
    public static final String TAG_RENDER_RUN_TEXT = "";
    public static final String TAG_RENDER_CACHE = "";

    // Emulator / session.
    public static final String TAG_EMULATOR_APPEND = "";
    public static final String TAG_EMULATOR_RESIZE = "";
    public static final String TAG_SESSION_OUTPUT = "";
    public static final String TAG_SESSION_UPDATE_SIZE = "";
    public static final String TAG_SESSION_NOTIFY = "";

    // Overview snapshots and raster lanes.
    public static final String TAG_SNAPSHOT_CAPTURE = "";
    public static final String TAG_PREVIEW_RENDER = "";
    public static final String TAG_PREVIEW_LANE = "";
    public static final String TAG_FRAME_LANE = "";
    public static final String TAG_FRAME_RENDER_FIRST = "";
    public static final String TAG_OVERVIEW_CARD_SNAPSHOT = "";
    public static final String TAG_OVERVIEW_CARD_RENDER = "";
    public static final String TAG_OVERVIEW_TEXT_CHANGED = "";

    // Counters. Names are stable so Perfetto queries survive code changes.
    public static final String COUNTER_RENDER_ROWS = "";
    public static final String COUNTER_RENDER_RUNS = "";
    public static final String COUNTER_RENDER_COLUMNS = "";
    public static final String COUNTER_RENDER_CACHE_HITS = "";
    public static final String COUNTER_RENDER_CACHE_MISSES = "";
    public static final String COUNTER_RENDER_CACHE_ROWS = "";
    public static final String COUNTER_RENDER_FULL_FRAMES = "";
    public static final String COUNTER_RENDER_PARTIAL_FRAMES = "";
    public static final String COUNTER_RENDER_FULL_FRAME_REASON = "";
    public static final String COUNTER_RENDER_DIRTY_ROWS = "";
    public static final String COUNTER_RENDER_CACHE_RECORDS = "";
    public static final String COUNTER_RENDER_DIRECT_ROWS = "";
    public static final String COUNTER_RENDER_CACHE_FILL_DEFERRED = "";
    public static final String COUNTER_RENDER_MINIFONT_ROWS = "";
    public static final String COUNTER_RENDER_MINIFONT_GLYPHS = "";
    public static final String COUNTER_RENDER_VISUAL_RUN_BUILDS = "";
    public static final String COUNTER_RENDER_VISUAL_RUNS_REUSED = "";
    public static final String COUNTER_RENDER_TEXT_RUNS_SKIPPED = "";
    public static final String COUNTER_RENDER_TEXT_RUNS_DRAWN = "";
    public static final String COUNTER_RENDER_TEXT_RUNS_MERGED = "";
    public static final String COUNTER_RENDER_TEXT_PICTURE_HITS = "";
    public static final String COUNTER_RENDER_TEXT_PICTURE_RECORDS = "";
    public static final String COUNTER_RENDER_MINIFONT_STATE_BEGINS = "";
    public static final String COUNTER_RENDER_MINIFONT_STATE_REUSES = "";
    public static final String COUNTER_RENDER_VISUAL_RUN_CACHE_HITS = "";
    public static final String COUNTER_RENDER_VISUAL_RUN_CACHE_MISSES = "";
    public static final String COUNTER_RENDER_VISUAL_RUN_CACHE_RECORDS = "";

    private TerminalTrace() {
    }

    /** No-op: tracing is compiled out of this build. */
    public static boolean beginSection(String tag) {
        return false;
    }

    /** No-op: tracing is compiled out of this build. */
    public static void endSection(boolean started) {
    }

    /** No-op: tracing is compiled out of this build. */
    public static void counter(String name, long value) {
    }
}
