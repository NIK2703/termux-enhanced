package com.termux.view;

import java.util.Arrays;
import java.util.Locale;

/**
 * Opt-in profiler for the Java emoji rendering path.
 *
 * <p>Every timed section is a nested scope identified by one of the category constants. A scope
 * records both its inclusive time (including nested scopes) and its self time (excluding them),
 * so a report shows both the cost of a whole path and the leaf operation that actually spends
 * the time. The profiler tracks one fixed-depth stack and preallocated arrays: enabling it
 * performs no allocations, and disabled calls return immediately without calling
 * {@link System#nanoTime()}.</p>
 *
 * <p>The renderer owns one instance; profiling is always active and never changes rendered
 * pixels. Counters are updated unconditionally.</p>
 */
final class EmojiRenderProfiler {

    // Whole-path scopes (parents).
    static final int ROW_BUILD = 0;
    static final int VISUAL_SPAN_BUILD = 1;
    static final int VISUAL_GROUP = 2;
    static final int VISUAL_BATCH_SETUP = 3;
    static final int VISUAL_LEGACY = 4;
    static final int NATURAL_GROUP = 5;
    static final int NATURAL_BATCH_SETUP = 6;
    static final int NATURAL_LEGACY = 7;
    static final int ROW_PICTURE_RECORD = 8;
    static final int CACHE_CALL = 9;
    static final int CACHE_PROMOTE = 10;
    static final int CACHE_REPLAY = 11;

    // Leaf operations.
    static final int CLUSTER_SPAN = 12;
    static final int VISUAL_LEGACY_MEASURE = 13;
    static final int VISUAL_LEGACY_DRAW = 14;
    static final int VISUAL_LEGACY_DECOR = 15;
    static final int NATURAL_LEGACY_MEASURE = 16;
    static final int NATURAL_LEGACY_DRAW = 17;
    static final int NATURAL_LEGACY_DECOR = 18;
    static final int CACHE_LOOKUP = 19;
    static final int CACHE_RECORD = 20;
    static final int CACHE_SHAPE = 21;
    static final int CACHE_SHAPE_EXTRACT = 22;
    static final int CACHE_MEASURE = 23;
    static final int CACHE_REPLAY_PREP = 24;
    static final int CACHE_CANVAS_TRANSFORM = 25;
    static final int CACHE_DRAW_GLYPHS = 26;
    static final int ROW_RESOLVE_MERGE = 27;
    static final int VISUAL_BATCH_PLAN = 28;
    static final int ROW_SCAN_DECODE = 29;
    static final int CATEGORY_COUNT = 30;

    private static final String[] NAMES = {
        "row_build",
        "visual_span_build",
        "visual_group",
        "visual_batch_setup",
        "visual_legacy",
        "natural_group",
        "natural_batch_setup",
        "natural_legacy",
        "row_picture_record",
        "cache_call",
        "cache_promote",
        "cache_replay",
        "cluster_span",
        "visual_legacy_measure",
        "visual_legacy_draw",
        "visual_legacy_decor",
        "natural_legacy_measure",
        "natural_legacy_draw",
        "natural_legacy_decor",
        "cache_lookup",
        "cache_record",
        "cache_shape",
        "cache_shape_extract",
        "cache_measure",
        "cache_replay_prep",
        "cache_canvas_transform",
        "cache_draw_glyphs",
        "row_resolve_merge",
        "visual_batch_plan",
        "row_scan_decode",
    };

    static final int COUNTER_FRAMES = 0;
    static final int COUNTER_EMOJI_CELLS = 1;
    static final int COUNTER_EMOJI_RUNS = 2;
    static final int COUNTER_VISUAL_FRAGMENTS = 3;
    static final int COUNTER_NATURAL_FRAGMENTS = 4;
    static final int COUNTER_VISUAL_LEGACY_SPANS = 5;
    static final int COUNTER_NATURAL_LEGACY_RUNS = 6;
    static final int COUNTER_ROW_PICTURE_VETOES = 7;
    static final int COUNTER_VISUAL_BATCHES = 8;
    static final int COUNTER_VISUAL_BATCH_REJECTS = 9;
    static final int COUNTER_EMOJI_MEASURE_SKIPS = 10;
    static final int COUNTER_VISUAL_ROW_CACHE_HITS = 11;
    static final int COUNTER_VISUAL_ROW_CACHE_MISSES = 12;
    static final int COUNTER_VISUAL_GAP_SPANS = 13;
    static final int COUNTER_VISUAL_DRAW_CALLS = 14;
    static final int COUNTER_VISUAL_DRAW_GLYPHS = 15;
    static final int COUNTER_VISUAL_SEGMENTS = 16;
    static final int COUNTER_VISUAL_ROW_BUILDS = 17;
    static final int COUNTER_VISUAL_DRAW_ROWS = 18;
    static final int COUNTER_VISUAL_PROMOTIONS = 19;
    static final int COUNTER_BREAK_STYLE = 20;
    static final int COUNTER_BREAK_EFFECT = 21;
    static final int COUNTER_BREAK_COLOR = 22;
    static final int COUNTER_BREAK_GAP = 23;
    static final int COUNTER_BREAK_NONBATCHABLE = 24;
    static final int COUNTER_BREAK_CHAR_LIMIT = 25;
    static final int COUNTER_BREAK_FRAGMENT_LIMIT = 26;
    static final int COUNTER_FONT_CHANGES_INSIDE_FRAGMENT = 27;
    static final int COUNTER_FONT_CHANGES_BETWEEN_FRAGMENTS = 28;
    static final int COUNTER_VISUAL_SHAPE_JOBS_QUEUED = 29;
    static final int COUNTER_VISUAL_SHAPE_JOBS_DEFERRED = 30;
    static final int COUNTER_VISUAL_SHAPE_JOBS_DROPPED = 31;
    static final int COUNTER_VISUAL_SHAPE_JOBS_COMPLETED = 32;
    static final int COUNTER_VISUAL_SHAPE_RESULTS_STALE = 33;
    static final int COUNTER_COUNT = 34;

    private static final String[] COUNTER_NAMES = {
        "frames",
        "emoji_cells",
        "emoji_runs",
        "visual_batch_fragments",
        "natural_batch_fragments",
        "visual_legacy_spans",
        "natural_legacy_runs",
        "row_picture_vetoes",
        "visual_batches",
        "visual_batch_rejects",
        "emoji_measure_skips",
        "visual_row_cache_hits",
        "visual_row_cache_misses",
        "visual_gap_spans",
        "visual_draw_calls",
        "visual_draw_glyphs",
        "visual_segments",
        "visual_row_builds",
        "visual_draw_rows",
        "visual_promotions",
        "break_style",
        "break_effect",
        "break_color",
        "break_gap",
        "break_nonbatchable",
        "break_char_limit",
        "break_fragment_limit",
        "font_changes_inside_fragment",
        "font_changes_between_fragments",
        "visual_shape_jobs_queued",
        "visual_shape_jobs_deferred",
        "visual_shape_jobs_dropped",
        "visual_shape_jobs_completed",
        "visual_shape_results_stale",
    };

    private static final int MAX_DEPTH = 32;

    private final long[] mCount = new long[CATEGORY_COUNT];
    private final long[] mInclusive = new long[CATEGORY_COUNT];
    private final long[] mSelf = new long[CATEGORY_COUNT];
    private final long[] mMax = new long[CATEGORY_COUNT];
    private final long[] mCounters = new long[COUNTER_COUNT];

    private final int[] mStackCategory = new int[MAX_DEPTH];
    private final long[] mStackStart = new long[MAX_DEPTH];
    private final long[] mStackChildNanos = new long[MAX_DEPTH];
    private int mDepth;
    /** Guards the counters/categories that the background cache thread updates directly. */
    private final Object mAsyncLock = new Object();

    void reset() {
        synchronized (mAsyncLock) {
            Arrays.fill(mCount, 0L);
            Arrays.fill(mInclusive, 0L);
            Arrays.fill(mSelf, 0L);
            Arrays.fill(mMax, 0L);
            Arrays.fill(mCounters, 0L);
            mDepth = 0;
        }
    }

    /**
     * Begin a timed scope. Returns a token that must be passed to {@link #end(int)} or
     * {@link #cancel(int)}. Returns {@code -1} when the fixed depth is exceeded.
     */
    int begin(int category) {
        final int depth = mDepth;
        if (depth >= MAX_DEPTH) {
            return -1;
        }
        mStackCategory[depth] = category;
        mStackStart[depth] = System.nanoTime();
        mStackChildNanos[depth] = 0L;
        mDepth = depth + 1;
        return depth;
    }

    void end(int token) {
        if (token < 0 || token != mDepth - 1) {
            return;
        }
        final long elapsed = Math.max(0L, System.nanoTime() - mStackStart[token]);
        final int category = mStackCategory[token];
        mDepth = token;
        if (token > 0) {
            mStackChildNanos[token - 1] += elapsed;
        }
        final long self = Math.max(0L, elapsed - mStackChildNanos[token]);
        mCount[category]++;
        mInclusive[category] += elapsed;
        mSelf[category] += self;
        if (elapsed > mMax[category]) {
            mMax[category] = elapsed;
        }
    }

    /** Pop a scope without recording it, for a pre-started scope whose row turned out empty. */
    void cancel(int token) {
        if (token < 0 || token != mDepth - 1) {
            return;
        }
        mDepth = token;
    }

    /** True when a scope of {@code category} is currently on the stack. */
    boolean isActive(int category) {
        for (int i = mDepth - 1; i >= 0; i--) {
            if (mStackCategory[i] == category) {
                return true;
            }
        }
        return false;
    }

    /**
     * Record a scope that finished on the background cache thread. The render-thread timed
     * scopes use separate categories, so they need no lock; the async categories, async
     * counters and reset/report synchronize on {@code mAsyncLock}.
     */
    void addAsync(int category, long calls, long inclusiveNanos, long selfNanos, long maxNanos) {
        if (calls <= 0L) {
            return;
        }
        synchronized (mAsyncLock) {
            mCount[category] += calls;
            mInclusive[category] += inclusiveNanos;
            mSelf[category] += selfNanos;
            if (maxNanos > mMax[category]) {
                mMax[category] = maxNanos;
            }
        }
    }

    /** Update a counter owned by the background cache thread. */
    void addAsyncCounter(int counter, long amount) {
        if (amount == 0L) {
            return;
        }
        synchronized (mAsyncLock) {
            mCounters[counter] += amount;
        }
    }

    void addCounter(int counter, long amount) {
        mCounters[counter] += amount;
    }

    void increment(int counter) {
        mCounters[counter]++;
    }

    /**
     * Format the collected statistics. Only called on demand, so building the report string may
     * allocate. Categories are ordered by self time, which points at the operation that actually
     * burns CPU rather than at its enclosing path.
     */
    String report(String cacheStats) {
        synchronized (mAsyncLock) {
            return reportLocked(cacheStats);
        }
    }

    private String reportLocked(String cacheStats) {
        final int[] order = new int[CATEGORY_COUNT];
        int used = 0;
        long selfTotal = 0L;
        for (int i = 0; i < CATEGORY_COUNT; i++) {
            if (mCount[i] > 0L) {
                order[used++] = i;
                selfTotal += mSelf[i];
            }
        }
        // Insertion sort: at most 30 entries, no allocation.
        for (int i = 1; i < used; i++) {
            final int key = order[i];
            long keySelf = mSelf[key];
            int j = i - 1;
            while (j >= 0 && mSelf[order[j]] < keySelf) {
                order[j + 1] = order[j];
                j--;
            }
            order[j + 1] = key;
        }

        final StringBuilder out = new StringBuilder(1024);
        out.append("EmojiRenderProfiler (always on)\n");
        out.append("counters:");
        for (int i = 0; i < COUNTER_COUNT; i++) {
            if (i > 0) {
                out.append(',');
            }
            out.append(' ').append(COUNTER_NAMES[i]).append('=').append(mCounters[i]);
        }
        out.append('\n');
        out.append("operations (sorted by self time; incl includes nested scopes):\n");
        out.append(String.format(Locale.US,
            "  %-28s %8s %11s %11s %11s %11s %7s%n",
            "name", "calls", "incl_ms", "self_ms", "avg_us", "max_us", "self%"));
        for (int i = 0; i < used; i++) {
            final int c = order[i];
            final long count = mCount[c];
            final double inclusiveMs = mInclusive[c] / 1_000_000.0;
            final double selfMs = mSelf[c] / 1_000_000.0;
            final double avgUs = (double) mInclusive[c] / count / 1_000.0;
            final double maxUs = mMax[c] / 1_000.0;
            final double share = selfTotal > 0L ? (mSelf[c] * 100.0) / selfTotal : 0.0;
            out.append(String.format(Locale.US,
                "  %-28s %8d %11.3f %11.3f %11.2f %11.2f %6.1f%%%n",
                NAMES[c], count, inclusiveMs, selfMs, avgUs, maxUs, share));
        }
        if (used == 0) {
            out.append("  (no samples)\n");
        }
        if (cacheStats != null) {
            out.append("cache: ").append(cacheStats).append('\n');
        }
        return out.toString();
    }
}
