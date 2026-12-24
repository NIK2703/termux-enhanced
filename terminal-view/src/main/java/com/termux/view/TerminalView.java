package com.termux.view;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.text.Layout;
import android.text.SpannableString;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.AttributeSet;
import android.util.SparseArray;
import android.util.TypedValue;
import android.view.ActionMode;
import android.view.HapticFeedbackConstants;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.animation.DecelerateInterpolator;
import android.view.accessibility.AccessibilityManager;
import android.view.autofill.AutofillManager;
import android.view.autofill.AutofillValue;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import com.termux.terminal.GhosttyScrollEvent;
import com.termux.terminal.KeyHandler;
import com.termux.terminal.PromptMarksSnapshot;
import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalConstants;
import com.termux.terminal.TerminalColors;
import com.termux.terminal.ScreenSnapshot;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalInputItem;
import com.termux.terminal.TerminalRow;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TextStyle;
import com.termux.terminal.ViewportLinkSnapshot;

import com.termux.view.support.AospFlingScroller;
import com.termux.view.support.QuantizedScroll;
import com.termux.view.textselection.TextSelectionCursorController;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/** View displaying and interacting with a {@link TerminalSession}. */
public final class TerminalView extends View {

    /** The currently displayed terminal session, whose emulator is {@link #mEmulator}. */
    public TerminalSession mTermSession;
    /** Our terminal emulator whose session is {@link #mTermSession}. */
    public TerminalEmulator mEmulator;

    public TerminalRenderer mRenderer;

    /**
     * Typography-independent caches shared by this view's current renderer; UI thread only.
     * Allocated on the first real renderer so placeholder and not-yet-bound pages do not pay for
     * the fixed cache tables. The previous renderer configuration is not retained: its row
     * pictures, visual runs and frame buffers are released when the font configuration changes.
     */
    private RendererCacheSet mRendererCaches;

    /**
     * Whether this view may publish its own geometry to {@link #mTermSession}'s pty.
     *
     * <p>The pty size belongs to the SESSION, the geometry to the WINDOW, and one session can be on
     * screen in several views at once — {@code JNI.setPtyWindowSize} has no idea who is asking, last
     * writer wins. Without a rule every bound view claims its session on every layout, so a window
     * that is not even on screen resizes the terminal the visible one is showing.
     *
     * <p>Only a view presenting its session in a foreground window may publish, and that cannot be
     * decided from inside the view: ViewPager2 keeps neighbouring pages attached and translates them
     * off-screen, so {@code isShown()} is true for exactly the views to exclude. Defaults to
     * {@code true} so a consumer with no notion of selection keeps the old behaviour.
     */
    private boolean mSizeAuthority = true;

    /**
     * Declare whether this view owns {@link #mTermSession}'s pty geometry.
     *
     * <p>Taking authority publishes the size at once rather than waiting for the next layout: the
     * session may still carry another window's geometry, and this view is now the one on screen.
     * Idempotent, and free when the size already matches.
     */
    public void setSizeAuthority(boolean authority) {
        if (mSizeAuthority == authority) {
            return;
        }
        mSizeAuthority = authority;
        // Rising edge only: releasing must write nothing, which is the point of the flag.
        if (authority) {
            updateSize();
        }
    }

    /**
     * Take size authority and reassert this view's geometry in a single pass.
     *
     * <p>Equivalent to {@link #setSizeAuthority(boolean) setSizeAuthority(true)} followed by
     * {@link #reassertSessionSize()}, but a rising edge runs the geometry pass once instead of
     * twice. Used on every pager landing, so the duplicate pass is on the swipe's settle frame.
     */
    public void claimSessionSize() {
        mSizeAuthority = true;
        reassertSessionSize();
    }

    /**
     * Terminal background transparency in percent: 0 = opaque (the device wallpaper is not
     * shown behind the terminal), 50 = maximum transparency.
     *
     * The value lives here rather than only in {@link TerminalRenderer} because replacing a
     * renderer during a pinch-zoom or a font change would otherwise silently drop the setting.
     */
    private int mBackgroundTransparencyPercent = 0;

    /** True when the user asked the glyph grid to fill the whole view. Off by default. */
    private boolean mStretchGlyphGrid;

    /**
     * Visual metrics of the glyph grid in view coordinates.
     *
     * <p>The renderer keeps the natural font metrics (advance and line spacing). In fill mode the
     * view stretches the integer column/row grid to {@code viewWidth/columns} by
     * {@code viewHeight/rows}. Every view-space operation (touch, selection, cursor invalidation,
     * scroll and fling) uses these values, while the pty keeps the natural cell size.</p>
     */
    private float mVisualCellWidth = 0f;
    private float mVisualRowHeight = 0f;
    private float mGridScaleX = 1f;
    private float mGridScaleY = 1f;
    /** Grid the current view geometry was built for. Published frames change this, not layout. */
    private int mLayoutColumns = -1;
    private int mLayoutRows = -1;
    /**
     * True in fill mode, where the renderer draws box/block glyphs from per-row visual cells
     * instead of the scaled text pass. The natural fallback keeps the historical path.
     */
    private boolean mUseVisualGrid;

    /**
     * Horizontal pixel offset of the glyph grid in view coordinates.
     *
     * <p>Fill mode pins this to zero. The natural fallback centres the grid horizontally.</p>
     */
    float mGridOffsetX = 0f;
    /**
     * Vertical pixel offset of the glyph grid in view coordinates, excluding the elastic
     * over-drag. Both modes pin the visual grid's top edge to zero.
     */
    float mGridOffsetY = 0f;

    public TerminalViewClient mClient;

    private TextSelectionCursorController mTextSelectionCursorController;

    private Handler mTerminalCursorBlinkerHandler;
    private TerminalCursorBlinkerRunnable mTerminalCursorBlinkerRunnable;
    private int mTerminalCursorBlinkerRate;
    private boolean mCursorInvisibleIgnoreOnce;
    public static final int TERMINAL_CURSOR_BLINK_RATE_MIN = 100;
    public static final int TERMINAL_CURSOR_BLINK_RATE_MAX = 2000;

    /** The top row of text to display. Ranges from -activeTranscriptRows to 0. */
    int mTopRow;

    /** One scroll sent to the worker that has not returned its route yet. */
    private static final class PendingWorkerScroll {
        final int previousTopRow;
        final int appliedRows;
        final int rowsDown;

        PendingWorkerScroll(int previousTopRow, int appliedRows, int rowsDown) {
            this.previousTopRow = previousTopRow;
            this.appliedRows = appliedRows;
            this.rowsDown = rowsDown;
        }
    }

    /**
     * Routed scrolls in flight, in send order. Every result is reconciled, not just the newest:
     * if the worker switches from transcript scrolling to mouse/alternate-buffer input mid-drag,
     * the optimistic rows from earlier requests still have to be removed.
     */
    private final ArrayList<PendingWorkerScroll> mWorkerScrollRequests = new ArrayList<>();

    // ── Deferred scroll-position restore ────────────────────────────────
    /**
     * Pending scroll restore, queued while the emulator / view size are not ready
     * yet (view just (re)bound by the pager). Consumed exactly once in updateSize()
     * when the emulator is (re)set. Applying is idempotent.
     */
    private boolean mHasPendingScrollRestore = false;
    private int mPendingRestoreTopRow = 0;
    private int mPendingRestoreTranscriptRows = 0;

    /** Reusable clip-bounds probe used in {@link #onDraw} to detect the dirty region. */
    private final Rect mClipBounds = new Rect();

    /** Last rendered cursor position (external row / column) for cursor-move dirty expansion. */
    private int mLastCursorRow = Integer.MIN_VALUE;
    private int mLastCursorCol = -1;

    /**
     * E1a: internal (ring) row index of the top visible line as of the last repaint.
     *
     * <p>{@link #mTopRow} is an <em>address</em>, not content: while the user is scrolled into
     * history {@link #onScreenUpdated} compensates incoming output with {@code mTopRow -= rowShift}
     * at the exact moment the ring advances by {@code rowShift}, so the internal row under every
     * pixel is unchanged and nothing needs redrawing. Comparing {@code mTopRow} directly (the old
     * full-repaint condition) reported "scrolled" and forced a full frame per output chunk. The
     * anchor is stable under that compensation and moves for every other kind of scroll: output at
     * the live bottom, snap-to-bottom, wheel, fling, scrollbar drag, buffer switch.</p>
     */
    private int mLastAnchorRow = Integer.MIN_VALUE;

    /**
     * Whether the surface region outside the current invalidation rect can be trusted to already
     * hold the correct terminal pixels. The renderer's per-row skip relies on this to avoid
     * re-drawing every visible row on every frame.
     *
     * <p>Set to {@code false} on every event that may make the canvas forget the previous frame
     * (session attach/detach, size change, view attach, window visibility becoming visible,
     * text-size/typeface change, transparency change, and any explicit {@code invalidate()}
     * outside the row-anchor path). Set to {@code true} only after a frame that demonstrably
     * covered the entire view, i.e. a full-repaint draw — partial draws don't validate the
     * rows outside the clip, so the flag stays {@code false} until a real full-frame draw
     * happens.</p>
     */
    private boolean mPixelsValid = false;

    /**
     * Whether this view's window currently has focus. Mirrors the flag handed to
     * {@link TerminalRenderer#setFocused(boolean)}: the unfocused cursor is a hollow block that
     * skips the blink repaint, and every newly built renderer has to inherit the current state.
     */
    private boolean mWindowFocused = true;

    /**
     * Whether a full-width row damage rectangle is waiting for a frame.
     *
     * <p>Kept separately from the clip because an ancestor can clip the requested rectangle
     * before {@link #onDraw} sees it: the pager translates a page while a swipe settles and its
     * overscroll spring can hold it a few pixels off-screen. If that happens, only part of every
     * dirty row is painted. The frame must then be treated as an unknown surface, so the dirty
     * bits survive and the clipped bands are re-requested instead of being left stale.</p>
     */
    private boolean mPendingFullWidthDamage = false;

    /**
     * Clip bounds of the last frame that arrived while {@link #mPixelsValid} was still
     * {@code false}, i.e. the last one that did not cover the whole view. Empty means no recovery
     * request is outstanding.
     *
     * <p>Used to detect "another frame arrived, clipped exactly like the previous one": the request
     * for the uncovered part of the view is then dropped, because it cannot possibly help. That is
     * what bounds the recovery — not a retry count, which would be spent by frames that by
     * construction can never be full, leaving the surface half-stale forever.</p>
     */
    private final Rect mUncoveredRecoveryClip = new Rect();

    @Override
    public void invalidate() {
        // A full invalidate is the framework's promise to repaint the whole view, so the
        // previous-frame content is no longer trustworthy. (Partial invalidates leave the rest
        // of the surface intact and do not affect this flag.)
        mPixelsValid = false;
        mPendingFullWidthDamage = false;
        // A full invalidate supersedes any outstanding request for the uncovered part: it already
        // covers it, so the recovery bookkeeping starts over (and the next partial frame must ask
        // again rather than assume the request is still pending).
        mUncoveredRecoveryClip.setEmpty();
        super.invalidate();
    }

    /** B6: reusable output buffer for {@link #getColumnAndRow(MotionEvent, boolean, int[])} so the
     * frequent touch paths (mouse-wheel tracking, text-selection start) don't allocate an int[2]
     * on every call. Single-threaded (main/UI thread) use only. */
    private final int[] mScratchColumnAndRow = new int[2];

    float mScaleFactor = 1.f;
    final GestureAndScaleRecognizer mGestureRecognizer;

    /** Keep track of where mouse touch event started which we report as mouse scroll. */
    private int mMouseScrollStartX = -1;
    private int mMouseScrollStartY = -1;
    /** Keep track of the time when a touch event leading to sending mouse scroll events started. */
    private long mMouseStartDownTime = -1;

    final AospFlingScroller mScroller;

    /** Shared quantized scroll accumulator for finger drag, mouse wheel and fling frames. */
    final QuantizedScroll mScroll = new QuantizedScroll();

    // ── Fling physics in pixel space, rendered in whole glyph rows ──
    //
    // The AOSP spline axis is a displacement axis in PIXELS (positive = towards the live bottom),
    // so the fling obeys the exact AOSP physics (SplineOverScroller, SCROLL_FRICTION, real px/s
    // velocities). Each frame's displacement goes through the same quantized accumulator as drag
    // and wheel; mTopRow remains the only visible position.

    /**
     * Currently posted fling animation frame. Non-null for the whole fling session, until
     * {@link #stopFlingAnimation()} clears it, so it is also the authoritative active check.
     */
    private Runnable mFlingRunnable;

    /** MotionEvent copy used during fling (for mouse wheel coordinates). */
    private MotionEvent mFlingEvent;

    /**
     * True when the fling streams RELATIVE rows to the application instead of moving
     * {@code mTopRow}: mouse tracking (wheel events) and the alternate buffer (arrow keys).
     * In both cases the application owns the scroll position, so the fling runs on a delta
     * axis whose absolute position is meaningless — only frame-to-frame deltas are emitted.
     */
    private boolean mFlingDeltaMode;

    /**
     * Bounded grace window that keeps the heavy renderer caches on after the last vertical
     * gesture scroll step or fling frame. It covers the final frame and the scroll-bar fade
     * after the producing gesture state has cleared. Only vertical finger drags and their
     * fling inertia arm it: scrollbar thumb drags, wheel/key scrolls and programmatic jumps
     * never enable the heavy caches.
     */
    private long mHeavyCacheUntilMs;
    /**
     * Longest trailing animation is the platform scrollbar delay plus fade; the elastic spring
     * (280 ms) and prompt-label fade (180 ms) are shorter. Keep a small guard on top so the
     * last fade frame never races the deadline.
     */
    private static final long HEAVY_CACHE_GRACE_MS =
        ViewConfiguration.getScrollDefaultDelay()
            + ViewConfiguration.getScrollBarFadeDuration() + 100L;

    /**
     * True from the first dispatched finger-scroll step until the finger gesture ends, so every
     * frame drawn while the finger owns the scroll (even between drag events) takes the caches.
     */
    private boolean mFingerScrollSessionActive;

    /** Last scroller displacement (px) already fed into {@link #mScroll}. */
    private int mFlingLastPx;

    /** True when friction is 0, i.e. the fling keeps constant velocity with no decay. */
    private boolean mFlingFrictionless;

    /** Start time of the last constant-velocity segment, in uptime milliseconds. */
    private long mFlingFrictionlessLastTimeMs;

    /** Fractional pixel displacement left over by a constant-velocity frame. */
    private float mFlingFrictionlessPx;

    /** Whole rows owed to an app-scrolled (delta) fling after per-frame rate limiting. */
    private int mFlingPendingRows;

    /** Effective fling velocity of the current fling (px/s, after conversion from dp/s). */
    private float mFlingRawVelocity;

    /** Minimum fling velocity from ViewConfiguration. */
    private int mMinFlingVelocity;

    /** Platform maximum fling velocity from ViewConfiguration, px/s. */
    private float mMaxFlingVelocity;

    /** Platform fling friction from ViewConfiguration, used when the client has no override. */
    private float mScrollFriction;

    /** Pixels per mouse-wheel axis unit, system-calibrated (ViewConfiguration). */
    private float mWheelScrollFactorPx;

    /**
     * Elastic over-drag: accumulated (undamped) finger travel past a boundary, in px.
     *
     * <p>Sign convention: <b>positive = pulled past the TOP of history</b> (the grid is shifted
     * DOWN), <b>negative = past the live BOTTOM</b> (shifted UP). That is deliberately the sign
     * of the gesture velocity ({@code velocityY > 0} = into history), so the drag channel, the
     * fling absorb and {@link #mOverdragRawPx} all share one sign — the drag's
     * {@code distanceY} is the one that has to be negated (it is "distance scrolled", so it has
     * the opposite sign to the finger's own velocity).</p>
     */
    private float mOverdragRawPx;

    /**
     * The displacement actually applied to the glyph grid — whole pixels, same sign as
     * {@link #mOverdragRawPx}. Whole pixels because a fractional grid offset gives the adjacent
     * rows' background rects a fractional shared edge, which anti-aliases into visible hairline
     * seams (the same reason the horizontal grid offset is snapped in {@code updateSize()}).
     */
    private int mOverdragPx;

    /** True while the finger is holding a pull (set on the first pull, cleared on release). */
    private boolean mOverdragDragging;

    /**
     * True when the band is actually stretched at the moment the finger lets go.
     *
     * <p>Used to swallow the fling {@code onFling()} would otherwise launch: a finger released
     * while the rubber band is pulled must not hand its velocity to the scroller as well. The
     * band is already holding that energy and is about to give it back as the return, so a
     * scroller started here would be a <em>second, independent</em> motion layered on top of the
     * spring — the content would shoot off and then glide back, which is precisely the unwanted
     * impulse. Ordinary scrolling (raw == 0 at release) is untouched and keeps its fling.</p>
     *
     * <p>Set by {@link #applyOverdrag(float)} on every scroll event and cleared on the next
     * {@code onDown()}, deliberately <em>not</em> by {@code releaseOverdrag()}: the fling can be
     * dispatched after the up event.</p>
     */
    private boolean mOverdragEngaged;

    @Nullable
    private ValueAnimator mOverdragSpring;
    /** The fly-out of a fling impact (the band being stretched); null unless one is running. */
    private ValueAnimator mOverdragImpact;

    /** Display density, resolved once — every dp constant above is scaled with it. */
    private final float mDensity;

    /** Deferred {@link #settleOverdragNow()}: the "never displaced while idle" safety net. */
    private final Runnable mOverdragSettleRunnable = this::settleOverdragNow;

    /** Max synthetic wheel/key rows emitted per animation frame in delta (mouse tracking) mode. */
    private static final int FLING_DELTA_MAX_ROWS_PER_FRAME = 8;

    /**
     * Supported range of the user-configured fling speed (dp/s) and friction. The preference
     * layer clamps to the same range; these guards keep a non-conforming client from feeding a
     * bad value to the platform scroller.
     */
    private static final float MIN_FLING_VELOCITY_DP_PER_SEC = 5000f;
    private static final float MAX_FLING_VELOCITY_DP_PER_SEC = 20000f;
    private static final float MIN_FLING_FRICTION = 0f;
    private static final float MAX_FLING_FRICTION = 0.05f;

    /** Cap on the delta-mode backlog so a janked frame cannot turn into a long constant tail. */
    private static final int FLING_DELTA_MAX_PENDING_ROWS = FLING_DELTA_MAX_ROWS_PER_FRAME * 2;

    /**
     * Half-range of the px axis a delta (app-scrolled) fling runs on. There is no content edge
     * to clamp to, so this is only a guard against overflow, not a scroll limit: the physical
     * fling distance tops out near 30k px (at the maximum fling velocity on a xxxhdpi screen),
     * i.e. ~3% of this value. It must NEVER be lowered into the reach of the physics: hitting
     * the range makes OverScroller clamp the end position *and* shorten the duration to match
     * (SplineOverScroller#adjustDuration), so the harder the flick, the shorter the glide —
     * which reads as "the fling stopped the instant I lifted my finger".
     */
    private static final int FLING_DELTA_AXIS_LIMIT_PX = 1_000_000;

    // ── Elastic over-drag of the vertical (history) scroll ───────────────────────────────────
    //
    // Full rationale: docs/elastic-terminal-overdrag-design.md.
    // This is the vertical counterpart of PagerOverscrollController: against either end of the
    // scroll range (mTopRow == 0 live bottom, mTopRow == -transcriptRows top of history) the
    // content follows the finger with a damped response and springs back on release.
    // The displacement is applied in GLYPH space (an additive offset on the glyph grid), never
    // as a view translation — see glyphYOffset().
    //
    // The PHYSICS is not here: both this and the pager call into ElasticOverdrag, so the pull
    // curve, the cap (a third of the surface) and the return spring are literally the same
    // object on both surfaces. This class only decides where the displacement goes and how the
    // gesture is measured.

    /** Master switch for the elastic over-drag. */
    private static final boolean ELASTIC_OVERDRAG_ENABLED = true;

    /**
     * Axis lock for the current finger gesture. Once the dominant direction is decided by the
     * first significant displacement, it is locked until the next {@code ACTION_DOWN} so an
     * accidental tilt cannot be reinterpreted as a horizontal ViewPager2 session swipe (or vice
     * versa). The terminal only ever scrolls vertically (history); a horizontal-dominant gesture
     * is left to the ViewPager2 pager.
     */
    private static final int SCROLL_AXIS_UNDECIDED = 0;
    private static final int SCROLL_AXIS_VERTICAL = 1;
    private static final int SCROLL_AXIS_HORIZONTAL = 2;
    /**
     * How much one axis must dominate the other before a gesture locks to it. Without a margin
     * a near-horizontal pager swipe whose first slop-crossing move tilts slightly vertical can
     * lock the terminal to vertical scrolling, claim the gesture from ViewPager2 and enable the
     * heavy caches during what was meant to be a page swipe.
     */
    private static final float SCROLL_AXIS_DOMINANCE = 1.25f;
    private int mScrollAxis = SCROLL_AXIS_UNDECIDED;
    /** Touch position captured at {@link #onDown(float, float)} to measure total displacement. */
    private float mScrollDownX;
    private float mScrollDownY;
    /** Minimum total displacement (px) before the scroll axis is locked. */
    private final int mScrollAxisSlop;
    /** Vertical scroll delta received while the axis was still undecided. */
    private float mPendingScrollY;
    /** True until the first vertical drag delta has had the touch slop subtracted. */
    private boolean mScrollSlopPending;

    // ── Long-press arrow gestures ───────────────────────────────────────────────────────────
    //
    // When the client enables the gesture, a long press alone still starts text selection, but
    // only when the finger is lifted without moving by one step. Dragging after recognition
    // sends arrow keys instead: one arrow per horizontal step when horizontal wins, or per
    // vertical step when vertical wins. The first axis to reach its own step locks the gesture,
    // so a diagonal drag cannot alternate between two arrows.

    private static final int LONG_PRESS_AXIS_NONE = 0;
    private static final int LONG_PRESS_AXIS_HORIZONTAL = 1;
    private static final int LONG_PRESS_AXIS_VERTICAL = 2;
    /** True between a recognized long press and its release. */
    private boolean mLongPressArrowGesture;
    /** Finger position captured when the long press was recognized. */
    private float mLongPressAnchorX;
    private float mLongPressAnchorY;
    /** Distance in pixels the finger must travel per left/right arrow. */
    private float mLongPressArrowHorizontalStepPx;
    /** Distance in pixels the finger must travel per up/down arrow. */
    private float mLongPressArrowVerticalStepPx;
    /** Direction family locked by the first full-step displacement. */
    private int mLongPressArrowAxis = LONG_PRESS_AXIS_NONE;
    /** Last signed number of steps emitted along the locked axis. */
    private int mLongPressArrowStep;
    /** True once at least one arrow was sent; release then keeps the drag instead of selecting. */
    private boolean mLongPressArrowSent;
    /** True while a long press with the arrow gesture disabled drags the selection end handle. */
    private boolean mLongPressSelectionDrag;

    // ── Long-press application mouse drag ────────────────────────────────────────────────────
    //
    // When the option is enabled and an application captures the mouse (for example opencode's
    // TUI with 1003/1006), a long press plus drag past touch slop feeds a left-button mouse drag
    // to the application: press at the long-press cell, motion while dragging, release on lift.
    // Lifting without dragging keeps the terminal's own text selection. A plain touch drag
    // scrolls the viewport via wheel events, so this is the gesture terminal UIs use for their
    // own drag selection.

    /** True after a long press while waiting to see whether the finger drags or lifts. */
    private boolean mLongPressMouseDragPending;
    /** True once the pending long press turned into an application mouse drag. */
    private boolean mLongPressMouseDragActive;
    private float mLongPressMouseAnchorX;
    private float mLongPressMouseAnchorY;
    /** Zero-based cell of the long press, used for the synthetic mouse press. */
    private int mLongPressMouseAnchorColumn;
    private int mLongPressMouseAnchorRow;
    /** Zero-based cell of the latest drag/lift, used for a cancel release. */
    private int mLongPressMouseLastColumn;
    private int mLongPressMouseLastRow;

    // ── Interactive scrollbar (draggable thumb) ──

    /** Width of the interactive scrollbar touch region in pixels. */
    private final int mScrollbarWidth;
    /** Fixed scrollbar thumb height in dp. */
    private static final int SCROLLBAR_THUMB_SIZE_DP = 64;
    /** Scrollbar thumb height in pixels (inited once from {@link #SCROLLBAR_THUMB_SIZE_DP}). */
    private final int mScrollbarThumbSizePx;
    /** Radius for the rounded corners of the scrollbar track and thumb. */
    private static final int SCROLLBAR_CORNER_RADIUS = 12;
    /** Extra touch tolerance (px) around the thumb on each side for finger targeting. */
    private final int mScrollbarThumbTouchSlop;
    /** Deadband that keeps finger jitter around one mark from repeating its tick. */
    private static final float SCROLLBAR_MARK_REARM_DP = 4f;
    /** Sentinel for "no scrollbar thumb was painted", used by {@link #mLastThumbTop}. */
    public static final int NO_THUMB = Integer.MIN_VALUE;

    /** Whether the user is currently dragging the scrollbar thumb. */
    private boolean mScrollbarDragging;
    /** Thumb-centre Y used for the active drag: the raw finger position. */
    private float mScrollbarDragCenterY;
    /** Y of the mark that last fired feedback, so jitter around one mark does not repeat it. */
    private float mScrollbarLastFeedbackMarkY = Float.NaN;
    /** True once the finger has left the last feedback mark far enough to arm another tick. */
    private boolean mScrollbarMarkFeedbackArmed;
    /** Distance the finger must leave the last mark before that mark can tick again. */
    private final float mScrollbarMarkRearmPx;

    /** Font size of the prompt previews shown beside the marks during a drag. */
    private static final float PROMPT_LABEL_TEXT_SIZE_SP = 12f;
    /** Backing padding is 1.5x the original 12 dp / 5 dp. */
    private static final float PROMPT_LABEL_PADDING_HORIZONTAL_DP = 18f;
    private static final float PROMPT_LABEL_PADDING_VERTICAL_DP = 7.5f;
    private static final float PROMPT_LABEL_SCROLLBAR_GAP_DP = 2f;
    /** A prompt label wraps to a second line before it is truncated and faded. */
    private static final int PROMPT_LABEL_MAX_LINES = 2;
    /** Base opacity of the label backing before the drag fade is applied at draw time. */
    private static final int PROMPT_LABEL_BACKGROUND_ALPHA = 0xE6;
    /** Time for the label layer to reach full opacity when a thumb drag starts, or zero when it ends. */
    private static final long PROMPT_LABEL_FADE_DURATION_MS = 180L;
    /** Inactive labels stay at 50% opacity; the label under the handle is fully opaque. */
    private static final float PROMPT_LABEL_INACTIVE_ALPHA = 0.5f;
    /** Cross-fade when the handle moves from one label to the next. */
    private static final long PROMPT_LABEL_EMPHASIS_FADE_DURATION_MS = 80L;
    private static final float PROMPT_LABEL_EMPHASIS_EPSILON = 0.002f;
    /** Margin between a prompt label backing and the left screen edge. */
    private static final float PROMPT_LABEL_SCREEN_MARGIN_DP = 8f;
    /** Upper bound on previews painted per frame; dense histories cannot show thousands. */
    private static final int PROMPT_LABEL_MAX_COUNT = 64;
    private static final int PROMPT_LABEL_MAX_SOURCE_CHARS = 512;
    /** 0 when the prompt labels are hidden, 1 when they are fully visible. */
    private float mPromptLabelVisibility;
    @Nullable
    private ValueAnimator mPromptLabelFadeAnimator;
    private final TextPaint mPromptLabelTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Paint.FontMetrics mPromptLabelFontMetrics = new Paint.FontMetrics();
    /** Interspersed top/bottom pairs of already placed labels, in pixels. */
    private final float[] mPromptLabelOccupied = new float[PROMPT_LABEL_MAX_COUNT * 2];
    private int mPromptLabelOccupiedCount;
    /** Prompt text keyed by the mark's index in the published prompt list. */
    private final SparseArray<String> mPromptLabelCache = new SparseArray<>();
    private long mPromptLabelCacheGeneration = Long.MIN_VALUE;
    private int mPromptLabelCacheColumns = -1;
    /** Snapshot the label cache was last validated against; used to keep stable marks. */
    @Nullable
    private PromptMarksSnapshot mPromptLabelCacheSnapshot;
    /** Visible labels for the current snapshot and view geometry, in top-down order. */
    private final ArrayList<PromptLabel> mPromptLabels = new ArrayList<>();
    /** Per-label emphasis in [0, 1]; 1 is fully opaque, 0 is the 50% inactive level. */
    private final float[] mPromptLabelEmphasis = new float[PROMPT_LABEL_MAX_COUNT];
    private final float[] mPromptLabelEmphasisStart = new float[PROMPT_LABEL_MAX_COUNT];
    private int mPromptLabelActiveIndex = -1;
    @Nullable
    private ValueAnimator mPromptLabelEmphasisAnimator;
    @Nullable
    private PromptMarksSnapshot mPromptLabelLayoutSnapshot;
    private int mPromptLabelLayoutWidth = -1;
    private int mPromptLabelLayoutHeight = -1;
    private int mPromptLabelLayoutColumns = -1;
    private int mPromptLabelLayoutBackgroundColor;
    private float mPromptLabelLayoutRight;
    private float mPromptLabelLayoutMaxWidth;
    /** Projected mark Y coordinates for the current snapshot and view height. */
    private float[] mScrollbarMarkProjection = new float[0];
    private int mScrollbarMarkProjectionCount;
    @Nullable
    private PromptMarksSnapshot mScrollbarMarkProjectionSnapshot;
    private int mScrollbarMarkProjectionHeight = -1;
    private final float mPromptLabelTextSizePx;
    private final float mPromptLabelPaddingHorizontalPx;
    private final float mPromptLabelPaddingVerticalPx;
    private final float mPromptLabelScrollbarGapPx;
    private final float mPromptLabelScreenMarginPx;

    /** Paint for the scrollbar track (a thin vertical strip). */
    private final Paint mScrollbarTrackPaint;
    /** OSC 8 link underline, tinted with the cell foreground like the Compose renderer. */
    private final Paint mOsc8UnderlinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private int mOsc8UnderlinePaintColor;
    private boolean mOsc8UnderlinePaintColorSet;
    /**
     * Alpha for the top-edge progress fill. This strip is drawn over the terminal grid, so keep
     * it half transparent; the status-bar version in the window background stays opaque.
     */
    private static final int PROGRESS_STRIP_FILL_ALPHA = 0x80;
    /** OSC 9;4 progress strip painted along the top edge, like the Compose terminal pane. */
    private final Paint mProgressFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Last colour pushed into the progress-strip fill paint, to skip per-frame setColor(). */
    private int mProgressFillPaintColor;
    private boolean mProgressFillPaintColorSet;
    /** The strip height is a dp constant; resolve it once instead of every frame. */
    private final float mProgressStripHeight;
    /** Smooths colour, fill position and fade for the top-edge strip. */
    private final ProgressTransition mProgressTransition =
        new ProgressTransition(this::invalidateProgressStrip);
    /**
     * Whether the top-edge progress strip is drawn. The activity disables it when the system
     * status bar is visible and paints the same progress into the window background instead.
     */
    private boolean mDrawProgressStrip = true;
    /** Kitty image bitmaps, decoded lazily from the published snapshot. */
    private TerminalImageCache mImageCache;
    /** Reusable image pass; bound only on frames that carry Kitty placements. */
    private final KittyImageLayer mKittyImageLayer = new KittyImageLayer();
    private final Runnable mImageDecodeInvalidation = this::postInvalidateOnAnimation;
    /**
     * Image storage generation last accounted for by a repaint.
     *
     * <p>Image mutations do not mark text rows dirty: a newly transmitted image can arrive with
     * every cell unchanged, and deleting one leaves unchanged blank cells behind. The row-dirty
     * path would then repaint the title line but not the image layer, so slides look empty until
     * some unrelated full repaint happens. The storage generation is the authoritative signal
     * that the image layer changed; compare it here and damage the whole view, because a
     * placement can cover any part of the grid.</p>
     */
    private long mLastImageStorageGeneration;
    /** Paint for the draggable thumb. */
    private final Paint mScrollbarThumbPaint;
    /** Paint for the thumb while being dragged (brighter). */
    private final Paint mScrollbarThumbActivePaint;
    /** Paint for the thumb outline in resting state (coloured with the active colour). */
    private final Paint mScrollbarThumbStrokePaint;
    /** Last colours pushed into the three scrollbar paints, to skip per-frame setColor(). */
    private int mScrollbarThumbPaintColor;
    private boolean mScrollbarThumbPaintColorSet;
    private int mScrollbarThumbActivePaintColor;
    private boolean mScrollbarThumbActivePaintColorSet;
    private int mScrollbarThumbStrokePaintColor;
    private boolean mScrollbarThumbStrokePaintColorSet;
    /** Cached fallback thumb base colour and the scheme background it was derived from. */
    private int mFallbackScrollbarBackgroundColor;
    private int mFallbackScrollbarBaseColor;
    private boolean mFallbackScrollbarBaseColorSet;
    /** B7: reusable scrollbar-thumb rectangle — avoids allocating a new {@link RectF} every frame
     * (drawScrollbar + isOnThumb both used to construct one per call). */
    private final RectF mThumbRect = new RectF();
    /**
     * E3: vertical extent of the thumb as it was last painted, in view coordinates
     * ({@link #NO_THUMB} when the last frame had no thumb). A thumb-only repaint has to restore
     * the terminal content the *old* thumb covered, not just paint the new one — the thumb is an
     * overlay drawn on top of glyphs, so without this the previous thumb leaves a smear.
     */
    private int mLastThumbTop = NO_THUMB;
    private int mLastThumbBottom = NO_THUMB;
    /**
     * Pre-computed scrollbar thumb colours, applied once when the alpha preference changes
     * (or the colour scheme changes) rather than recomputed on every frame. Initialized with
     * the hardcoded defaults (~5% / ~12%) so a fresh install without the preference set still
     * renders correctly.
     */
    private int mScrollbarInactiveColor = 0x0D000000;
    private int mScrollbarActiveColor   = 0x1F000000;
    /** True once {@link #setScrollbarColors(int, int)} has been called. */
    private boolean mScrollbarColorsSet;
    /** Optional thumb View for platform elevation; null keeps the canvas thumb. */
    @Nullable private View mScrollbarThumbView;
    /** Optional overlay that paints OSC 133 prompt marks beside the thumb. */
    @Nullable private ScrollbarMarksView mScrollbarMarksView;
    /**
     * Background of the thumb View. The View spans the track and the drawable paints the
     * fixed-height capsule at the computed top, so a pull repaints the thumb without relayouting
     * the pager.
     */
    private final ScrollbarThumbDrawable mScrollbarThumbDrawable = new ScrollbarThumbDrawable();
    /** Optional scroll-to-bottom button laid over the scrollbar track. */
    @Nullable private View mScrollToBottomButton;
    /** Optional input-panel toggle the scroll-to-bottom button shares a horizontal line with. */
    @Nullable private View mScrollToBottomAnchorView;
    private final View.OnLayoutChangeListener mScrollToBottomAnchorLayoutListener =
            (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) ->
                    refreshScrollToBottomButtonPosition();
    /** Whether the scroll-to-bottom button is logically shown (its fade target is 1). */
    private boolean mScrollToBottomButtonShown;
    @Nullable private ValueAnimator mScrollToBottomButtonFadeAnimator;
    @Nullable private GradientDrawable mScrollToBottomButtonBackground;
    private final int[] mScrollToBottomLocation = new int[2];
    private final int[] mScrollToBottomParentLocation = new int[2];
    /** Fade time for the scrollbar's scroll-to-bottom button. */
    private static final long SCROLL_TO_BOTTOM_BUTTON_FADE_DURATION_MS = 180L;
    /**
     * Fallback vertical centre of the input-panel toggle: its 46dp height and 6dp bottom
     * margin put its centre 29dp above the bottom strip the pager ends on.
     */
    private static final float SCROLL_TO_BOTTOM_BUTTON_HEIGHT_DP = 40f;
    private static final float SCROLL_TO_BOTTOM_ANCHOR_CENTER_DP = 29f;

    /** If non-zero, this is the last unicode code point received if that was a combining character. */
    int mCombiningAccent;
    /** Key codes whose press went through the Kitty encoder; only these get release events. */
    private final Set<Integer> mKittyPressedKeys = new HashSet<>();

    /** Flipped to {@link #AUTOFILL_TYPE_TEXT} for a request, back by {@link #resetAutoFill()}. */
    @RequiresApi(api = Build.VERSION_CODES.O)
    private int mAutoFillType = AUTOFILL_TYPE_NONE;

    /** Flipped to {@link #IMPORTANT_FOR_AUTOFILL_YES} for a request, back by {@link #resetAutoFill()}. */
    @RequiresApi(api = Build.VERSION_CODES.O)
    private int mAutoFillImportance = IMPORTANT_FOR_AUTOFILL_NO;

    /** The hints in flight for a request; cleared by {@link #resetAutoFill()}. */
    private String[] mAutoFillHints = new String[0];

    private final boolean mAccessibilityEnabled;

    /** Throttle {@link #setContentDescription(CharSequence)} to once per this interval. */
    private static final long A11Y_DESCRIPTION_INTERVAL_MS = 1000L;
    private long mLastA11yDescriptionMs = -1;

    /** The {@link KeyEvent} is generated from a virtual keyboard, like manually with the {@link KeyEvent#KeyEvent(int, int)} constructor. */
    public final static int KEY_EVENT_SOURCE_VIRTUAL_KEYBOARD = KeyCharacterMap.VIRTUAL_KEYBOARD; // -1

    /** The {@link KeyEvent} is generated from a non-physical device, like if 0 value is returned by {@link KeyEvent#getDeviceId()}. */
    public final static int KEY_EVENT_SOURCE_SOFT_KEYBOARD = 0;

    private static final String LOG_TAG = "TerminalView";

    public TerminalView(Context context, AttributeSet attributes) { // NO_UCD (unused code)
        super(context, attributes);
        mGestureRecognizer = new GestureAndScaleRecognizer(context, new GestureAndScaleRecognizer.Listener() {

            boolean scrolledWithFinger;

            @Override
            public boolean onUp(MotionEvent event) {
                // mScroll's remainder is deliberately NOT reset here: system lists keep their
                // sub-pixel position across gestures, and the leftover is always < 1 row.
                // It is only dropped when the geometry changes (zoom, session, cancel) — see
                // stopFlingAndClear().
                releaseOverdrag();
                mPendingScrollY = 0f;
                mScrollSlopPending = false;
                mFingerScrollSessionActive = false;
                if (mEmulator != null && mEmulator.isMouseTrackingActive() && !event.isFromSource(InputDevice.SOURCE_MOUSE) && !isSelectingText() && !scrolledWithFinger) {
                    sendMouseEventCode(event, TerminalEmulator.MOUSE_LEFT_BUTTON, true);
                    sendMouseEventCode(event, TerminalEmulator.MOUSE_LEFT_BUTTON, false);
                    return true;
                }
                scrolledWithFinger = false;
                mScrollAxis = SCROLL_AXIS_UNDECIDED;
                requestParentDisallowIntercept(false);
                return false;
            }

            @Override
            public boolean onSingleTapUp(MotionEvent event) {
                if (mEmulator == null) {
                    return true;
                }

                if (isSelectingText()) {
                    stopTextSelectionMode();
                    return true;
                }
                requestFocus();
                // Let the host handle links and show the keyboard first. A prompt click runs
                // afterwards so a tap on the prompt still opens the IME when it was hidden.
                if (mClient.onSingleTapUp(event)) {
                    return true;
                }
                if (tryPromptClick(event)) {
                    return true;
                }
                return true;
            }

            @Override
            public boolean onScroll(MotionEvent e, float distanceX, float distanceY) {
                if (mEmulator == null) {
                    return true;
                }
                if (isMouseScrollEvent(e)) {
                    // If moving with mouse pointer while pressing button, report that instead of scroll.
                    // This means that we never report moving with button press-events for touch input,
                    // since we cannot just start sending these events without a starting press event,
                    // which we do not do for touch input, only mouse in onTouchEvent().
                    sendMouseEventCode(e, TerminalEmulator.MOUSE_LEFT_BUTTON_MOVED, true);
                    return true;
                }
                interruptFlingForNewTouch();
                // GestureDetector starts calling onScroll only after the touch slop is crossed,
                // but its first distance includes that slop travel. AOSP lists (AbsListView,
                // ScrollView, RecyclerView) subtract the slop from the first drag delta so the
                // content does not jump on gesture start. Keep deltas that arrived while the
                // axis was still undecided so no movement is lost before the subtraction.
                float scrollDeltaY = mPendingScrollY + distanceY;
                if (!resolveScrollAxisFromEvent(e)) {
                    mPendingScrollY = scrollDeltaY;
                    return true; // not enough movement to decide yet
                }
                mPendingScrollY = 0f;
                // Horizontal axis: session paging belongs to the ViewPager2 — ignore here.
                if (mScrollAxis == SCROLL_AXIS_HORIZONTAL) {
                    mScrollSlopPending = false;
                    // A touch that caught an active fling but resolved horizontal is paging,
                    // not terminal scroll; drop any fling-handoff session.
                    mFingerScrollSessionActive = false;
                    return true;
                }
                if (mScrollSlopPending) {
                    mScrollSlopPending = false;
                    scrollDeltaY = QuantizedScroll.subtractTouchSlop(
                            scrollDeltaY, mScrollAxisSlop);
                }
                if (scrollDeltaY == 0f) {
                    return true;
                }
                // Claim the gesture: stop ViewPager2 from paging sessions while we scroll
                // the terminal history vertically.
                requestParentDisallowIntercept(true);
                scrolledWithFinger = true;
                // Finger scroll owns every rendered frame until release; the last step's
                // pending flag covers the final frame if it is drawn after onUp.
                mFingerScrollSessionActive = true;
                // Elastic over-drag: the drag is offered to the rubber band first. It takes
                // either all of it (the finger is pushing past a boundary, or further out on
                // an already-held pull → restY == 0) or just the part that pays a held pull
                // back; the surplus is what actually becomes rows.
                final float scrollY = scrollDeltaY + mScroll.remainderPx();
                final float restY = ELASTIC_OVERDRAG_ENABLED ? applyOverdrag(scrollY) : scrollY;
                int deltaRows = splitScrollPx(restY);
                doScroll(e, deltaRows);
                clampScrollRemainderAtBounds();
                return true;
            }

            @Override
            public boolean onScale(float focusX, float focusY, float scale) {
                if (mEmulator == null || isSelectingText()) {
                    return true;
                }
                stopFlingAndClear();
                mScaleFactor *= scale;
                mScaleFactor = mClient.onScale(mScaleFactor);
                return true;
            }

            @Override
            public boolean onFling(final MotionEvent e2, float velocityX, float velocityY) {
                if (mEmulator == null) {
                    return true;
                }
                scrolledWithFinger = true;
                // Released while the band was stretched: no fling. The gesture's motion is
                // already stored in the band and is about to come back as the return, so
                // starting a scroller here would add a second motion on top of it. The content
                // simply goes back from wherever the finger left it. A release at raw == 0 (i.e.
                // ordinary scrolling, including a flick that merely *ends* at the boundary) is
                // unaffected and keeps its momentum exactly as before.
                if (ELASTIC_OVERDRAG_ENABLED && mOverdragEngaged) {
                    return true;
                }
                return startFling(e2, velocityX, velocityY);
            }

            @Override
            public boolean onDown(float x, float y) {
                // Catch the fling without dropping cache admission: the finger takes over the
                // active scroll session and the trailing grace window stays armed.
                final boolean caughtActiveFling = isFlingActive();
                interruptFlingForNewTouch();
                clearLongPressArrowGesture();
                clearLongPressSelectionDrag();
                clearLongPressMouseDrag();
                scrolledWithFinger = false;
                mFingerScrollSessionActive = caughtActiveFling;
                mOverdragEngaged = false;
                mPendingScrollY = 0f;
                mScrollSlopPending = true;
                mScrollAxis = SCROLL_AXIS_UNDECIDED;
                mScrollDownX = x;
                mScrollDownY = y;
                requestParentDisallowIntercept(false);
                return false;
            }

            @Override
            public boolean onDoubleTap(MotionEvent event) {
                if (mEmulator == null) {
                    return false;
                }
                requestFocus();
                return mClient.onDoubleTap(event);
            }

            @Override
            public void onLongPress(MotionEvent event) {
                if (mGestureRecognizer.isInProgress()) {
                    return;
                }
                stopFlingAndClear();
                if (mClient.onLongPress(event)) {
                    return;
                }
                if (!isSelectingText()) {
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                    if (mClient.shouldSendArrowsOnLongPressDrag()) {
                        beginLongPressArrowGesture(event);
                    } else if (mClient.shouldUseMouseTrackingSelection()
                            && isMouseTrackingActiveForTouch()) {
                        beginLongPressMouseDrag(event);
                    } else {
                        requestParentDisallowIntercept(true);
                        startTextSelectionMode(event);
                        if (isSelectingText()) {
                            mLongPressSelectionDrag = true;
                        } else {
                            requestParentDisallowIntercept(false);
                        }
                    }
                }
            }

            @Override
            public void onLongPressMove(MotionEvent event) {
                if (mLongPressMouseDragPending || mLongPressMouseDragActive) {
                    handleLongPressMouseDragMove(event);
                    return;
                }
                if (mLongPressSelectionDrag) {
                    if (event.getPointerCount() != 1) {
                        clearLongPressSelectionDrag();
                        return;
                    }
                    if (mTextSelectionCursorController != null) {
                        mTextSelectionCursorController.moveLongPressHandleDrag(event);
                    }
                    return;
                }
                handleLongPressArrowMove(event);
            }

            @Override
            public void onLongPressUp(MotionEvent event) {
                if (mLongPressMouseDragPending || mLongPressMouseDragActive) {
                    finishLongPressMouseDrag(event);
                    return;
                }
                if (mLongPressSelectionDrag) {
                    mLongPressSelectionDrag = false;
                    if (mTextSelectionCursorController != null) {
                        mTextSelectionCursorController.endLongPressGesture(event);
                    }
                    requestParentDisallowIntercept(false);
                    return;
                }
                finishLongPressArrowGesture(event);
            }

            @Override
            public void onCancel(MotionEvent event) {
                stopFlingAndClear();
                releaseOverdrag();
                scrolledWithFinger = false;
                mPendingScrollY = 0f;
                mScrollSlopPending = false;
                mScrollAxis = SCROLL_AXIS_UNDECIDED;
                clearLongPressArrowGesture();
                clearLongPressSelectionDrag();
                clearLongPressMouseDrag();
                requestParentDisallowIntercept(false);
            }
        });
        mScroller = new AospFlingScroller(context);
        // Platform edge glow is disabled; our own elastic overdrag handles the boundary instead.
        setOverScrollMode(View.OVER_SCROLL_NEVER);
        AccessibilityManager am = (AccessibilityManager) context.getSystemService(Context.ACCESSIBILITY_SERVICE);
        mAccessibilityEnabled = am.isEnabled();
        ViewConfiguration vc = ViewConfiguration.get(context);
        mScrollAxisSlop = vc.getScaledTouchSlop();
        mMinFlingVelocity = vc.getScaledMinimumFlingVelocity();
        // Base system values: the client may configure the fling speed and friction.
        mMaxFlingVelocity = vc.getScaledMaximumFlingVelocity();
        mScrollFriction = ViewConfiguration.getScrollFriction();
        // getScaledVerticalScrollFactor() only exists since API 26; calling it unguarded throws
        // NoSuchMethodError while inflating TerminalView on older devices.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            mWheelScrollFactorPx = vc.getScaledVerticalScrollFactor();
        } else {
            mWheelScrollFactorPx = getLegacyWheelScrollFactor(context);
        }

        mDensity = context.getResources().getDisplayMetrics().density;

        // Interactive scrollbar paint
        mScrollbarWidth = (int) dpToPx(24f, mDensity);
        mScrollbarThumbSizePx = (int) dpToPx(SCROLLBAR_THUMB_SIZE_DP, mDensity);
        mScrollbarThumbTouchSlop = ViewConfiguration.get(context).getScaledTouchSlop() + 8;
        mScrollbarTrackPaint = filledPaint(0x33FFFFFF);
        mScrollbarThumbPaint = filledPaint(0x88FFFFFF);
        mScrollbarThumbActivePaint = filledPaint(0xBBFFFFFF);
        mScrollbarThumbStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        mScrollbarThumbStrokePaint.setStyle(Paint.Style.STROKE);
        mScrollbarThumbStrokePaint.setStrokeWidth(0.5f * mDensity);
        mScrollbarThumbStrokePaint.setColor(0xBBFFFFFF);

        mPromptLabelTextSizePx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP, PROMPT_LABEL_TEXT_SIZE_SP,
            context.getResources().getDisplayMetrics());
        mPromptLabelPaddingHorizontalPx = dpToPx(PROMPT_LABEL_PADDING_HORIZONTAL_DP, mDensity);
        mPromptLabelPaddingVerticalPx = dpToPx(PROMPT_LABEL_PADDING_VERTICAL_DP, mDensity);
        mPromptLabelScrollbarGapPx = dpToPx(PROMPT_LABEL_SCROLLBAR_GAP_DP, mDensity);
        mPromptLabelScreenMarginPx = dpToPx(PROMPT_LABEL_SCREEN_MARGIN_DP, mDensity);
        mProgressStripHeight = Math.max(2f, dpToPx(3f, mDensity));
        mScrollbarMarkRearmPx = dpToPx(SCROLLBAR_MARK_REARM_DP, mDensity);
        mPromptLabelTextPaint.setTextSize(mPromptLabelTextSizePx);
        mPromptLabelTextPaint.setTypeface(Typeface.MONOSPACE);
    }

    /**
     * System wheel scroll factor for API < 26, where the vertical/horizontal split accessors do
     * not exist. API 25 has the hidden legacy method; older releases only expose the theme's
     * preferred list item height, which is what AndroidX uses as its fallback as well.
     */
    private static float getLegacyWheelScrollFactor(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
            try {
                Method method = ViewConfiguration.class.getDeclaredMethod("getScaledScrollFactor");
                return (Integer) method.invoke(ViewConfiguration.get(context));
            } catch (ReflectiveOperationException ignored) {
                // Fall through to the theme attribute below.
            }
        }
        TypedValue value = new TypedValue();
        if (context.getTheme().resolveAttribute(android.R.attr.listPreferredItemHeight, value, true)) {
            return value.getDimension(context.getResources().getDisplayMetrics());
        }
        return 0f;
    }

    /** Density-independent pixels to physical pixels, rounded to nearest. */
    private static int dpToPx(float dp, float density) {
        return (int) (dp * density + 0.5f);
    }

    /** An anti-aliased {@link Paint} pre-filled with {@code color}. */
    private static Paint filledPaint(int color) {
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(color);
        return paint;
    }

    /** @param client the client for communication between {@link TerminalView} and its owner. */
    public void setTerminalViewClient(TerminalViewClient client) {
        this.mClient = client;
    }

    /** Report that the user touched, typed into or scrolled the terminal. */
    private void notifyUserInteraction() {
        if (mClient != null) {
            mClient.onUserInteraction();
        }
    }

    /**
     * Shrinks the decoded Kitty bitmaps and drops raw payloads under memory pressure. The cache
     * is only trimmed to a quarter of its budget instead of cleared: the images visible right now
     * are the most recently used entries, so they survive and the terminal does not blink. Native
     * is asked for one coalesced full resend so any dropped payload can still come back.
     */
    public void trimImageCache() {
        trimDecodedImageCache();
        if (mEmulator != null) {
            mEmulator.trimImagePayloads();
        }
    }

    /**
     * Shrinks decoded Kitty bitmaps without dropping raw payloads. Used when the activity goes to
     * the background: the LRU keeps the most recent (visible) frames and releases older ones.
     */
    public void trimDecodedImageCache() {
        if (mImageCache != null) {
            mImageCache.trimToSize(TerminalImageCache.DEFAULT_MAX_BYTES / 4);
        }
    }

    /**
     * Bind the session-scoped decoded-image cache. The live view and the overview cards share one
     * instance per session, so a payload is decoded once per target size and every bitmap counts
     * against one budget.
     */
    private void bindImageCache(@Nullable TerminalSession session) {
        final TerminalImageCache cache =
            session == null ? null : TerminalImageCache.forSession(session);
        if (cache == mImageCache) {
            return;
        }
        if (mImageCache != null) {
            mImageCache.removeListener(mImageDecodeInvalidation);
        }
        mImageCache = cache;
        if (cache != null) {
            cache.addListener(mImageDecodeInvalidation);
            session.setImageAnimationEnabled(getWindowVisibility() == VISIBLE);
        }
    }

    /**
     * Attach a {@link TerminalSession} to this view.
     *
     * @param session the session this view will display.
     */
    public boolean attachSession(TerminalSession session) {
        if (session == mTermSession) {
            return false;
        }
        cancelPendingWorkerScroll();
        stopFlingAndClear();
        mTopRow = 0;

        mTermSession = session;
        mEmulator = null;
        // A recycled page must not show the previous session's strip. Hide it now and let the
        // first draw fade the new session's progress in; snapping straight to the new value
        // would make the strip appear without the overview/status-bar transition.
        resetProgressTransition();
        bindImageCache(session);
        mLastImageStorageGeneration = 0;
        if (mRenderer != null) {
            mRenderer.clearRowCache();
        }
        mCombiningAccent = 0;
        mKittyPressedKeys.clear();
        mPromptLabelCache.clear();
        mPromptLabelCacheGeneration = Long.MIN_VALUE;
        mPromptLabelCacheColumns = -1;
        mPromptLabelCacheSnapshot = null;
        mPromptLabelLayoutSnapshot = null;
        mPromptLabels.clear();
        resetPromptLabelEmphasis();
        mScrollbarMarkProjectionSnapshot = null;
        mScrollbarMarkProjectionCount = 0;
        mScrollbarMarkProjectionHeight = -1;
        mLastCursorRow = Integer.MIN_VALUE;
        mLastCursorCol = -1;
        // E1a: the anchor belongs to a specific buffer — a value carried over from the previous
        // session would compare against a different ring and could mask a needed repaint.
        mLastAnchorRow = Integer.MIN_VALUE;
        // E3: same reasoning for the scrollbar thumb — an extent from the previous session would
        // make the first thumb-only repaint of this one restore the wrong rows.
        clearThumbExtent();

        updateSize();

        // System scrollbar is disabled — we draw our own interactive thumb.
        setVerticalScrollBarEnabled(false);
        updateScrollbarThumbView();
        updateScrollbarMarks();

        return true;
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        // Guard against a null client (e.g. an as-yet-unbound placeholder page that briefly gains
        // IME focus). Returning null tells the IME there is no input target, which is safe.
        if (mClient == null) {
            return null;
        }
        // Ensure that inputType is only set if TerminalView is selected view with the keyboard and
        // an alternate view is not selected, like an EditText. This is necessary if an activity is
        // initially started with the alternate view or if activity is returned to from another app
        // and the alternate view was the one selected the last time.
        if (mClient.isTerminalViewSelected()) {
            if (mClient.shouldEnforceCharBasedInput()) {
                // Some keyboards seems do not reset the internal state on TYPE_NULL.
                // Affects mostly Samsung stock keyboards.
                // https://github.com/termux/termux-app/issues/686
                // However, this is not a valid value as per AOSP since `InputType.TYPE_CLASS_*` is
                // not set and it logs a warning:
                // W/InputAttributes: Unexpected input class: inputType=0x00080090 imeOptions=0x02000000
                // https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:packages/inputmethods/LatinIME/java/src/com/android/inputmethod/latin/InputAttributes.java;l=79
                outAttrs.inputType = InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
            } else {
                // Using InputType.NULL is the most correct input type and avoids issues with other hacks.
                //
                // Previous keyboard issues:
                // https://github.com/termux/termux-packages/issues/25
                // https://github.com/termux/termux-app/issues/87.
                // https://github.com/termux/termux-app/issues/126.
                // https://github.com/termux/termux-app/issues/137 (japanese chars and TYPE_NULL).
                outAttrs.inputType = InputType.TYPE_NULL;
            }
        } else {
            // Corresponds to android:inputType="text"
            outAttrs.inputType =  InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_NORMAL;
        }

        // Note that IME_ACTION_NONE cannot be used as that makes it impossible to input newlines using the on-screen
        // keyboard on Android TV (see https://github.com/termux/termux-app/issues/221).
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN;

        return new BaseInputConnection(this, true) {

            @Override
            public boolean finishComposingText() {
                super.finishComposingText();

                sendTextToTerminal(getEditable());
                getEditable().clear();
                return true;
            }

            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                super.commitText(text, newCursorPosition);

                if (mEmulator == null) {
                    return true;
                }

                Editable content = getEditable();
                sendTextToTerminal(content);
                content.clear();
                return true;
            }

            @Override
            public boolean deleteSurroundingText(int leftLength, int rightLength) {
                // The stock Samsung keyboard with 'Auto check spelling' enabled sends leftLength > 1.
                KeyEvent deleteKey = new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL);
                for (int i = 0; i < leftLength; i++) {
                    sendKeyEvent(deleteKey);
                }
                return super.deleteSurroundingText(leftLength, rightLength);
            }

            private int codePointAt(CharSequence text, int index) {
                char first = text.charAt(index);
                if (!Character.isHighSurrogate(first)) {
                    return first;
                }
                if (index + 1 < text.length()) {
                    return Character.toCodePoint(first, text.charAt(index + 1));
                }
                // At end of string, with no low surrogate following the high:
                return TerminalEmulator.UNICODE_REPLACEMENT_CHAR;
            }

            void sendTextToTerminal(CharSequence text) {
                stopTextSelectionMode();
                // Read the extra-keys Shift state once for the whole text: it is one-shot, so
                // reading it per character would only ever uppercase the first one. The value is
                // also handed on to inputCodePoint, which is where the client sees the modifier set.
                final boolean shiftDown = mClient.readShiftKey();
                final int textLengthInChars = text.length();
                for (int i = 0; i < textLengthInChars; i++) {
                    int codePoint = codePointAt(text, i);
                    if (codePoint > Character.MAX_VALUE) {
                        i++;
                    }

                    // Check onKeyDown() for details.
                    if (shiftDown)
                    {
                        codePoint = Character.toUpperCase(codePoint);
                    }

                    boolean ctrlHeld = codePoint <= TerminalConstants.Ascii.C0_MAX && codePoint != TerminalConstants.Ascii.ESC;
                    if (ctrlHeld) {
                        codePoint = remapControlCodePoint(codePoint);
                    }

                    inputCodePoint(KEY_EVENT_SOURCE_SOFT_KEYBOARD, codePoint, ctrlHeld, false, shiftDown, false);
                }
            }

        };
    }

    @Override
    protected int computeVerticalScrollRange() {
        return mEmulator == null ? 1 : mEmulator.getScreen().getActiveRows();
    }

    @Override
    protected int computeVerticalScrollExtent() {
        return mEmulator == null ? 1 : mEmulator.mRows;
    }

    @Override
    protected int computeVerticalScrollOffset() {
        return mEmulator == null ? 1 : mEmulator.getScreen().getActiveRows() + mTopRow - mEmulator.mRows;
    }

    public void onScreenUpdated() {
        onScreenUpdated(false);
    }

    public void onScreenUpdated(boolean skipScrolling) {
        if (mEmulator == null) {
            return;
        }
        // The worker publishes a resized frame after the pty request. Rebuild the view geometry
        // for that published grid now; otherwise the renderer would draw the new column count
        // with the old cell width/offset until some unrelated layout pass happened to run.
        if (mEmulator.mColumns != mLayoutColumns || mEmulator.mRows != mLayoutRows) {
            updateSize();
        }
        int rowsInHistory = mEmulator.getScreen().getActiveTranscriptRows();
        if (mTopRow < -rowsInHistory) {
            reanchorTopRow(-rowsInHistory);
        }

        skipScrolling = updateScrollAnchor(rowsInHistory, skipScrolling);
        scrollToBottomIfFollowing(skipScrolling);
        syncSelectionViewportFromWorker();

        mEmulator.clearScrollCounter();

        // Invariant: the elastic over-drag may only exist while mTopRow sits exactly on a
        // boundary. If the buffer changed under us (transcript cleared, alternate buffer,
        // session switch) the screen is no longer against the edge it was pulled from.
        if (shouldResetOverdrag()) {
            resetOverdrag();
        }

        boolean selectionVisibilityChanged = false;
        if (mTextSelectionCursorController != null) {
            boolean wasActive = mTextSelectionCursorController.isActive();
            boolean changed = mTextSelectionCursorController.onScreenUpdated();
            boolean nowActive = mTextSelectionCursorController.isActive();
            if (changed || wasActive != nowActive) {
                if (mClient != null) mClient.copyModeChanged(nowActive);
                selectionVisibilityChanged = true;
            }
        }
        repaintAfterUpdate();
        if (selectionVisibilityChanged) {
            invalidate();
        }
        if (imageStorageChangedSinceLastRepaint()) {
            invalidate();
        }
        // setContentDescription() materializes the whole visible screen as a String on every frame,
        // which is >1 MB/s of garbage during streaming output. Throttle it: TalkBack reading 4 times
        // a second is more than enough.
        if (mAccessibilityEnabled) {
            updateContentDescriptionIfNeeded();
        }
        updateScrollbarMarks();

        if (mOnScreenUpdateListener != null) {
            mOnScreenUpdateListener.onScreenUpdated();
        }
    }

    /**
     * Re-anchor the view after new output, before the dirty rows are repainted.
     *
     * <p>Keeps {@code mTopRow} steady while the user holds the scrollbar, follows the text
     * during a fling, and compensates for transcript rows shifted out while scrolled up in
     * history or selecting text.</p>
     *
     * @return the effective {@code skipScrolling} flag.
     */
    private boolean updateScrollAnchor(int rowsInHistory, boolean skipScrolling) {
        if (mTopRow == 0) {
            return true;
        }
        if (mScrollbarDragging) {
            // While the user holds the scrollbar thumb, do NOT anchor the view to
            // incoming output: the auto-scroll-disabled branch below would shift
            // mTopRow by the scroll counter and slide the thumb out from under the
            // finger (drift). Keep mTopRow locked to the finger position so the thumb
            // stays put and new lines simply scroll under it.
            mTopRow = fingerYtoTopRowCentered(mScrollbarDragCenterY);
            mScroll.clear();
            mEmulator.setAutoScrollDisabled(mTopRow != 0);
            return true;
        }
        if (isFlingActive()) {
            // During a fling runFlingFrame applies the scroller's quantized row deltas, so the
            // follow-text branch below must not move mTopRow on its own — that would fight the
            // fling and jitter. The compensation is still applied for a fling into history
            // (anchorFlingToContent), so it keeps flying over the content instead of over buffer
            // addresses that the output renumbered underneath it.
            final int rowShift = mEmulator.getScrollCounter();
            if (rowShift != 0 && !mFlingDeltaMode) {
                anchorFlingToContent(rowShift);
            }
            return true;
        }
        if (isSelectingText() || mEmulator.isAutoScrollDisabled()) {
            return adjustSelectionScroll(rowsInHistory, skipScrolling);
        }
        return skipScrolling;
    }

    private boolean adjustSelectionScroll(int rowsInHistory, boolean skipScrolling) {
        int rowShift = mEmulator.getScrollCounter();
        if (-mTopRow + rowShift > rowsInHistory) {
            // .. unless we're hitting the end of history transcript, in which
            // case we abort text selection and scroll to end.
            if (isSelectingText()) {
                stopTextSelectionMode();
            }
            if (mEmulator.isAutoScrollDisabled()) {
                reanchorTopRow(-rowsInHistory);
                return true;
            }
            return skipScrolling;
        }
        if (rowShift != 0) {
            reanchorTopRow(mTopRow - rowShift);
        }
        return true;
    }

    /**
     * While a selection is active the worker owns the viewport whenever it autoscrolls a
     * gesture or a dragged handle. Adopt the viewport top row from the published snapshot so
     * {@link #mTopRow} and the next renderer frame agree with the worker.
     */
    private void syncSelectionViewportFromWorker() {
        if (mEmulator == null || !isSelectingText() || !mWorkerScrollRequests.isEmpty()) {
            return;
        }
        int publishedTopRow = mEmulator.getPublishedTopRow();
        if (publishedTopRow == Integer.MIN_VALUE || publishedTopRow == mTopRow) {
            return;
        }
        cancelPendingWorkerScroll();
        setTopRowDirect(publishedTopRow);
        mEmulator.setAutoScrollDisabled(mTopRow != 0);
        updateScrollbarThumbView();
    }

    private void scrollToBottomIfFollowing(boolean skipScrolling) {
        if (skipScrolling || mTopRow == 0) {
            return;
        }
        if (mTopRow < -3) {
            // Awaken scroll bars only if scrolling a noticeable amount
            // - we do not want visible scroll bars during normal typing
            // of one row at a time.
            awakenScrollBars();
        }
        setTopRowDirect(0);
    }

    private boolean shouldResetOverdrag() {
        return mOverdragPx != 0 && !isAtLiveBottom() && !isAtHistoryTop();
    }

    private void updateContentDescriptionIfNeeded() {
        long now = SystemClock.uptimeMillis();
        if (now - mLastA11yDescriptionMs < A11Y_DESCRIPTION_INTERVAL_MS) {
            return;
        }
        mLastA11yDescriptionMs = now;
        setContentDescription(getText());
    }

    /**
     * Consume an image-storage generation change that the row-dirty path cannot see.
     *
     * <p>A full repaint is the safe damage here: placements may be under or over text, may span
     * the whole grid, and the image cache has to decode the new pixels before the layer can draw
     * them. Image generations change only when the image set or its contents change, not on
     * ordinary scrolling, which already repaints the affected rows.</p>
     */
    private boolean imageStorageChangedSinceLastRepaint() {
        ScreenSnapshot snapshot = mEmulator.getPublishedSnapshot();
        final long generation = snapshot != null ? snapshot.getImageStorageGeneration() : 0;
        if (generation == mLastImageStorageGeneration) {
            return false;
        }
        mLastImageStorageGeneration = generation;
        return true;
    }

    /**
     * Choose between a full and a partial (dirty-rows) repaint after the emulator changed, and
     * invalidate accordingly.
     *
     * <p>A full repaint is required when the <em>content anchor</em> moved (E1a: the internal row
     * under the top visible line), when a selection or scrollbar drag is in progress, or when the
     * buffer flagged everything dirty (resize, buffer switch, color reset). Otherwise only the
     * rows the buffer marked dirty — plus the old/new cursor rows if the cursor moved — are
     * invalidated.</p>
     */
    private void repaintAfterUpdate() {
        updateScrollbarThumbView();
        TerminalBuffer screen = mEmulator.getScreen();

        // Thread-safety note: the dirty-state writer (mEmulator.append(), invoked only from
        // TerminalSession.MainThreadHandler.handleMessage()) and the reader (this method plus
        // TerminalRenderer.render(), both on the main thread) execute on the same (main) thread:
        // TerminalSession is always constructed on the main thread, so its mMainThreadHandler binds
        // to the main Looper, and no other code path calls append(). No synchronization is needed.
        // The only off-main dirty write is the one-shot cold-start emulator init
        // (initSessionEmulatorOnBackgroundThread → updateSize → initializeEmulator →
        // TerminalEmulator.<init> → reset → markAllDirty; at that point mEmulator == null so the
        // resize() branch is unreachable off-main), which happens-before any rendering via the
        // runOnUiThread pager sync. If append() ever moves off the main thread, the dirty set must
        // be read atomically (or fall back to a full invalidate) — note that E2 no longer clears it
        // here: it is cleared by render() once the pixels are actually on the canvas.

        // Cursor external row equals the screen-relative row (screen rows map to external 0..mRows-1).
        int cursorExtRow = mEmulator.getCursorRow();
        int cursorCol = mEmulator.getCursorCol();
        boolean cursorMoved = cursorExtRow != mLastCursorRow || cursorCol != mLastCursorCol;
        int prevCursorExtRow = mLastCursorRow;
        mLastCursorRow = cursorExtRow;
        mLastCursorCol = cursorCol;

        // E1a: compare content, not addresses.
        final int activeTranscript = screen.getActiveTranscriptRows();

        if (requiresFullRepaint(screen, activeTranscript)) {
            // Full repaint. render() drops the dirty state itself (including mAllDirty) once the
            // frame is on the canvas.
            invalidate();
            return;
        }

        // A cursor move with no cell change (e.g. arrow keys) still needs the old cursor cell
        // erased and the new one drawn. E2: the cursor is not part of a row's *content*, so it is
        // not covered by the buffer's dirty bits — mark the two rows here instead.
        if (cursorMoved) {
            markCursorRowsDirty(screen, prevCursorExtRow, cursorExtRow);
        }

        // E2: walk the visible rows and collect the ones that really changed. The old code kept a
        // single [first,last] *range*, which turns "the program touched row 0 and row 47" (every
        // full-screen TUI: htop, top, progress bars) into 48 rows of work.
        //
        // F2: the range is only used to size the *damage rectangle*. The rows are passed to
        // invalidateRowRange() with markRows=false so the sparse dirty set survives.
        int visTop = Math.max(mTopRow, -activeTranscript);
        int visBottom = Math.min(mTopRow + mEmulator.mRows - 1, mEmulator.mRows - 1);
        int first = Integer.MAX_VALUE;
        int last = Integer.MIN_VALUE;
        for (int row = visTop; row <= visBottom; row++) {
            if (screen.isRowDirty(row)) {
                first = Math.min(first, row);
                last = row;
            }
        }

        if (first > last) {
            // E1: nothing visible changed — this is the ordinary case while the user is scrolled
            // into history and output keeps arriving (follow-text keeps every pixel in place).
            //
            // E3: the transcript still grew, so the scrollbar thumb moved. It is the only thing on
            // screen that did, and no row invalidation would reach it, so damage its strip
            // explicitly. render() draws no rows here and returns that strip to the background
            // colour; drawScrollbar() then repaints the thumb on top.
            invalidateScrollbarBand();
            return;
        }
        // Indic/Bengali shaped clusters can paint into E(r), one row above and below their own
        // band, and the old overflow has to be cleared when a neighbour changes. Mark the
        // overflow neighbours of every originally dirty visible row without cascading: the
        // ascending pass only reaches rows below the scan cursor, the descending pass only rows
        // above it. Sparse dirty intervals stay sparse.
        final int overflowRows = TerminalRenderer.GLYPH_OVERFLOW_ROWS;
        for (int row = visTop; row <= visBottom; row++) {
            if (screen.isRowDirty(row)) {
                for (int d = 1; d <= overflowRows; d++) {
                    if (row - d >= visTop) {
                        screen.markRowDirty(row - d);
                    }
                }
            }
        }
        for (int row = visBottom; row >= visTop; row--) {
            if (screen.isRowDirty(row)) {
                for (int d = 1; d <= overflowRows; d++) {
                    if (row + d <= visBottom) {
                        screen.markRowDirty(row + d);
                    }
                }
            }
        }
        first = Math.max(visTop, first - overflowRows);
        last = Math.min(visBottom, last + overflowRows);
        // F2: a moved thumb has to mark its own rows (it is an overlay, and a row the renderer
        // skips as "clean" keeps the thumb's *previous* pixels on top of it).
        // invalidateScrollbarBand() is self-guarding: when the thumb has not moved it
        // returns without touching anything, so this costs one rect comparison per frame.
        invalidateScrollbarBand();
        invalidateRowRange(first, last, false);
    }

    /**
     * Decide whether this update needs a full repaint and keep the tracked anchor row current.
     *
     * <p>A full repaint is required when the content anchor moved, when a selection or scrollbar
     * drag is in progress, or when the buffer flagged everything dirty (resize, buffer switch,
     * color reset).</p>
     */
    private boolean requiresFullRepaint(TerminalBuffer screen, int activeTranscript) {
        if (mTopRow < -activeTranscript) {
            // onScreenUpdated() clamps, but a buffer switch can outrun it; onDraw() clamps again.
            return true;
        }
        final int anchor = screen.externalToInternalRow(Math.max(mTopRow, -activeTranscript));
        final boolean anchorChanged = anchor != mLastAnchorRow;
        mLastAnchorRow = anchor;
        return anchorChanged || isSelectingText() || mScrollbarDragging || screen.isAllDirty();
    }

    private static void markCursorRowsDirty(TerminalBuffer screen, int prevCursorExtRow, int cursorExtRow) {
        if (prevCursorExtRow != Integer.MIN_VALUE) {
            screen.markRowDirty(prevCursorExtRow);
        }
        screen.markRowDirty(cursorExtRow);
    }

    /**
     * E3: invalidate only the rows the scrollbar thumb actually occupies, when the visible rows
     * are all unchanged but the scroll position or the transcript length moved the thumb.
     *
     * <p>The damaged rect is the union of the thumb's previous and its new position, and the rows
     * it covers are marked dirty so {@code render()} redraws them. That marking is what makes the
     * repaint safe: the thumb is an <em>overlay</em> — the glyph grid spans the full view width
     * ({@code columns = width / fontWidth}), so the rightmost characters sit underneath it. A
     * "clear the strip and repaint the thumb" shortcut would therefore shave those characters off
     * every row; only re-rendering the rows puts them back.</p>
     */
    private void invalidateScrollbarBand() {
        // The thumb View handles its own invalidation.
        if (mScrollbarThumbView != null) {
            return;
        }
        // No history → drawScrollbar() draws nothing, so there is no thumb to keep alive.
        if (mEmulator == null || getWidth() <= 0 || getScrollbarRange() <= 0) { return; }
        final int left = Math.max(0, getWidth() - mScrollbarWidth);
        if (left >= getWidth()) {
            return;
        }

        RectF now = computeThumbRect();
        int top = (int) Math.floor(now.top);
        int bottom = (int) Math.ceil(now.bottom);
        if (mLastThumbTop != NO_THUMB) {
            // E3: if the thumb has not moved since the last frame there is nothing to restore — the
            // band is exactly where it was and the content under it is still correct. Without
            // this guard we would mark-and-repaint the thumb's rows on *every* output chunk
            // while the user is scrolled into history and the transcript is already full,
            // churning partial frames for a thumb that is sitting still.
            if (mLastThumbTop == top && mLastThumbBottom == bottom) {
                return;
            }
            // The old thumb's pixels are still on the canvas and have to be replaced by content.
            top = Math.min(top, mLastThumbTop);
            bottom = Math.max(bottom, mLastThumbBottom);
        } else {
            // First frame with a thumb: it appeared out of nowhere, so nothing to restore — but
            // the strip it lands on must still be repainted, and there is no old position to
            // bound that with, so take the whole track.
            top = 0;
            bottom = getHeight();
        }
        top = Math.max(0, Math.min(top, getHeight()));
        bottom = Math.max(0, Math.min(bottom, getHeight()));
        if (top >= bottom) {
            return;
        }

        markRowsIntersectingDirty(top, bottom);
        // A row repainted only in the narrow scrollbar strip still has to redraw the glyph
        // overflow of its neighbours inside that strip, so widen the damage vertically to the
        // overflow envelope of the rows markRowsIntersectingDirty just marked.
        int damageTop = top;
        int damageBottom = bottom;
        final float rowHeight = visualRowHeight();
        if (rowHeight > 0f) {
            final int overflowRows = TerminalRenderer.GLYPH_OVERFLOW_ROWS;
            final float offset = glyphYOffset();
            final int minRow = Math.max(mTopRow, -mEmulator.getScreen().getActiveTranscriptRows());
            final int maxRow = mTopRow + mEmulator.mRows - 1;
            int firstRow = mTopRow + (int) Math.floor((top - offset) / rowHeight) - overflowRows;
            int lastRow = mTopRow
                + (int) Math.floor((Math.max(top, bottom - 1) - offset) / rowHeight)
                + overflowRows;
            if (firstRow < minRow) {
                firstRow = minRow;
            }
            if (lastRow > maxRow) {
                lastRow = maxRow;
            }
            if (firstRow <= lastRow) {
                damageTop = Math.max(0, Math.min(getHeight(), rowToPixelTop(firstRow)));
                damageBottom = Math.max(0, Math.min(getHeight(), rowToPixelTop(lastRow + 1)));
            }
        }
        invalidate(left, damageTop, getWidth(), damageBottom);
    }

    /**
     * E2/E3: mark every visible row whose pixel band intersects {@code [yTop, yBottom)} (view
     * coordinates), plus the {@link TerminalRenderer#GLYPH_OVERFLOW_ROWS} overflow neighbours,
     * dirty so the next partial repaint re-renders them instead of skipping them as
     * "content unchanged".
     *
     * <p>Needed for damage that is not caused by a content change: the scrollbar thumb moving,
     * the cursor blinking ({@link #invalidateRowRange(int, int)}). The rows themselves did not
     * change, but the pixels on top of them did — and repainting one row clears the overflow of
     * its neighbours in that strip.</p>
     */
    private void markRowsIntersectingDirty(int yTop, int yBottom) {
        if (mEmulator == null || mRenderer == null) {
            return;
        }
        final float lineSpacing = visualRowHeight();
        if (lineSpacing <= 0f) {
            return;
        }
        final TerminalBuffer screen = mEmulator.getScreen();
        final int rows = mEmulator.mRows;
        final float offset = glyphYOffset();
        int first = mTopRow + (int) Math.floor((yTop - offset) / lineSpacing);
        int last = mTopRow
            + (int) Math.floor((Math.max(yTop, yBottom - 1) - offset) / lineSpacing);
        final int minRow = Math.max(mTopRow, -screen.getActiveTranscriptRows());
        final int maxRow = mTopRow + rows - 1;
        final int overflowRows = TerminalRenderer.GLYPH_OVERFLOW_ROWS;
        first = Math.max(minRow, first - overflowRows);
        last = Math.min(maxRow, last + overflowRows);
        for (int row = first; row <= last; row++) {
            screen.markRowDirty(row);
        }
    }

    /** Visual width of one glyph cell in view coordinates. */
    private float visualCellWidth() {
        if (mVisualCellWidth > 0f) {
            return mVisualCellWidth;
        }
        return mRenderer != null ? mRenderer.mFontWidth : 0f;
    }

    /** Visual height of one glyph row in view coordinates. */
    private float visualRowHeight() {
        if (mUseVisualGrid && mRenderer != null) {
            return mRenderer.scaledRowHeight(mGridScaleY);
        }
        if (mVisualRowHeight > 0f) {
            return mVisualRowHeight;
        }
        return mRenderer != null ? mRenderer.mFontLineSpacing : 0f;
    }

    /**
     * Vertical offset of the visual glyph grid, including the elastic over-drag.
     *
     * <p>This is the ONE place the over-drag enters the rendering, and it is the whole point of
     * doing the effect in glyph space: the renderer receives the same natural top edge and the
     * same scale, so invalidation and painting stay bit-exact even while the grid is displaced
     * and new output is arriving. A {@code translationY} would instead invalidate the band at the
     * un-shifted position and let the framework transform the damage — the two disagree by the
     * pull on every frame.</p>
     */
    private float glyphYOffset() {
        return mGridOffsetY + mOverdragPx;
    }

    /**
     * View-y of the top edge of an external row.
     *
     * <p>The visual grid starts at {@link #glyphYOffset()} and advances by
     * {@link #visualRowHeight()}. This is the same band the renderer draws after its natural
     * transform is scaled, so touch mapping and damage stay aligned with the visible cells.</p>
     */
    private int rowToPixelTop(int externalRow) {
        return Math.round(glyphYOffset()
            + (externalRow - mTopRow) * visualRowHeight());
    }

    /**
     * Draws synthetic underlines for OSC 8 links. Termux-ghostty does this in its render planner;
     * the Canvas path has no row-plan object, so the line is painted over the already rendered
     * row. Cells that already carry a real underline are skipped to avoid a double line.
     */
    private void drawOsc8Underlines(Canvas canvas, int renderTopRow, Rect dirtyRect) {
        if (mTermSession == null || mEmulator == null || mRenderer == null) {
            return;
        }
        ViewportLinkSnapshot links = mTermSession.getGhosttyViewportLinks();
        int segmentCount = links.getSegmentCount();
        if (segmentCount == 0) {
            return;
        }
        // The underlines belong to the frame they were published with. Do not paint them over a
        // newer grid: the tap path rejects the same mismatch, so a stale underline would be a
        // target that opens nothing (or, worse, a different URL).
        ScreenSnapshot published = mEmulator.getPublishedSnapshot();
        if (published == null || !links.isCompatibleWith(published) || links.getTopRow() != renderTopRow) {
            return;
        }
        final float cellWidth = visualCellWidth();
        final float rowHeight = visualRowHeight();
        if (cellWidth <= 0f || rowHeight <= 0f) {
            return;
        }
        final int columns = Math.min(mEmulator.mColumns, links.getColumns());
        final int rows = mEmulator.mRows;
        final int[] palette = mEmulator.getPalette();
        final float thickness = Math.max(1f, mRenderer.mTextSizePx / 14f);
        final float halfThickness = Math.max(1f, thickness * 0.5f);
        final float gridOffsetX = mGridOffsetX;
        final float gridTop = glyphYOffset();
        // Adjacent segments usually share a row. getLineOrBlank() still does a snapshot
        // generation check and a row-cache lookup on every call, so remember the last row
        // instead of repeating it for each segment on the same line.
        TerminalRow lastRow = null;
        int lastAbsoluteRow = Integer.MIN_VALUE;
        for (int index = 0; index < segmentCount; index++) {
            ViewportLinkSnapshot.Segment segment = links.getSegment(index);
            final int absoluteRow = links.getTopRow() + segment.getRow();
            int screenRow = absoluteRow - renderTopRow;
            if (screenRow < 0 || screenRow >= rows) {
                continue;
            }
            int start = Math.max(0, segment.getStartColumn());
            int end = Math.min(columns, segment.getEndColumnExclusive());
            if (start >= end) {
                continue;
            }
            float left = gridOffsetX + start * cellWidth;
            float right = gridOffsetX + end * cellWidth;
            float bottom = gridTop + (screenRow + 1) * rowHeight - halfThickness;
            float top = bottom - thickness;
            // A partial repaint only needs underlines inside the dirty clip; clean segments
            // already have their pixels on screen, matching Ghostty's dirty-gated highlighter.
            // The canvas clips the same region, so skipping them changes no visible pixel.
            if (dirtyRect != null && (right <= dirtyRect.left || left >= dirtyRect.right
                    || bottom <= dirtyRect.top || top >= dirtyRect.bottom)) {
                continue;
            }
            final TerminalRow row;
            if (absoluteRow == lastAbsoluteRow) {
                row = lastRow;
            } else {
                row = mEmulator.getLineOrBlank(absoluteRow);
                lastRow = row;
                lastAbsoluteRow = absoluteRow;
            }
            long style = row.getStyle(start);
            int effect = TextStyle.decodeEffect(style);
            if ((effect & TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE) != 0) {
                continue;
            }
            int color = TextStyle.decodeForeColor(style);
            if ((color & TerminalConstants.TRUECOLOR_ALPHA_MASK) != TerminalConstants.TRUECOLOR_ALPHA_MASK) {
                if ((effect & (TextStyle.CHARACTER_ATTRIBUTE_BOLD
                    | TextStyle.CHARACTER_ATTRIBUTE_BLINK)) != 0
                    && color >= 0 && color < 8) {
                    color += 8;
                }
                if (color < 0 || color >= palette.length) {
                    continue;
                }
                color = palette[color];
            }
            if (!mOsc8UnderlinePaintColorSet || mOsc8UnderlinePaintColor != color) {
                mOsc8UnderlinePaint.setColor(color);
                mOsc8UnderlinePaintColor = color;
                mOsc8UnderlinePaintColorSet = true;
            }
            canvas.drawRect(left, top, right, bottom, mOsc8UnderlinePaint);
        }
    }

    /** Feed this view's session progress into the transition. */
    private void updateProgressTransition() {
        final int state;
        final int value;
        final int color;
        if (mTermSession == null) {
            state = TerminalSession.GHOSTTY_PROGRESS_STATE_NONE;
            value = -1;
            color = 0;
        } else {
            state = mTermSession.getGhosttyProgressState();
            value = mTermSession.getGhosttyProgressValue();
            final TerminalColors colors = mTermSession.getEmulator() == null
                ? null : mTermSession.getEmulator().mColors;
            color = TerminalColors.getProgressColor(state, colors);
        }
        final boolean visible =
            mDrawProgressStrip && state != TerminalSession.GHOSTTY_PROGRESS_STATE_NONE;
        mProgressTransition.setTarget(state, value, color, visible);
    }

    /**
     * Hide the strip without animating the old fill into a newly bound session. The next draw
     * targets the new session and fades it in from this hidden state.
     */
    private void resetProgressTransition() {
        mProgressTransition.snapTo(
            TerminalSession.GHOSTTY_PROGRESS_STATE_NONE, -1, 0, false);
    }

    /**
     * Draws the OSC 9;4 progress strip along the top edge. The Compose app renders this as a
     * {@code LinearProgressIndicator} over the terminal; the Canvas path has no such view, so the
     * same three pixel strip is painted here. Only the filled part is drawn — the unfilled track
     * stays clear so the terminal shows through. An unknown value is shown as an indeterminate
     * band, matching the Compose fallback.
     */
    private void drawTerminalProgress(Canvas canvas) {
        updateProgressTransition();

        mProgressTransition.updateNow();
        final float visibility = mProgressTransition.currentVisibility();
        final float width = getWidth();
        if (visibility <= 0f || width <= 0f) {
            return;
        }
        final float height = mProgressStripHeight;
        final float left = width * mProgressTransition.currentStartFraction();
        final float right = width * mProgressTransition.currentEndFraction();
        if (right > left) {
            final int progressColor = mProgressTransition.currentColor();
            final int fillColor = (progressColor & 0x00FFFFFF)
                | (Math.round(PROGRESS_STRIP_FILL_ALPHA * visibility) << 24);
            if (!mProgressFillPaintColorSet || mProgressFillPaintColor != fillColor) {
                mProgressFillPaint.setColor(fillColor);
                mProgressFillPaintColor = fillColor;
                mProgressFillPaintColorSet = true;
            }
            canvas.drawRect(left, 0f, right, height, mProgressFillPaint);
        }
    }

    /**
     * Invalidate the full-width pixel band covering external rows [first, last] plus their
     * vertical glyph-overflow envelope, clamped to visible rows.
     *
     * @param markRows F2: when true every row of the band is (re-)marked dirty. That collapses
     *                 the sparse dirty set E2 maintains into its bounding box — the rows *between*
     *                 two changed rows would be repainted although nothing in them changed, which
     *                 is exactly what E2 exists to prevent. The single caller
     *                 ({@link #repaintAfterUpdate()}) passes false: it only needs the band as a
     *                 damage rectangle and has already established which rows are dirty. Whatever
     *                 genuinely needs rows repainted marks them itself or forces a full repaint;
     *                 the renderer's {@code forceDraw} fallback covers the residual case of a clip
     *                 in which no row is dirty at all.
     */
    private void invalidateRowRange(int first, int last, boolean markRows) {
        if (mEmulator == null || mRenderer == null) { invalidate();
            return; }
        int visTop = mTopRow;
        int visBottom = mTopRow + mEmulator.mRows - 1;
        if (last < visTop || first > visBottom) {
            return;
        }
        final int overflowRows = TerminalRenderer.GLYPH_OVERFLOW_ROWS;
        first = Math.max(visTop, Math.max(first, visTop) - overflowRows);
        last = Math.min(visBottom, Math.min(last, visBottom) + overflowRows);
        if (markRows) {
            markRowsDirty(first, last);
        }
        invalidatePixelBand(rowToPixelTop(first), rowToPixelTop(last + 1));
    }

    private void markRowsDirty(int first, int last) {
        TerminalBuffer screen = mEmulator.getScreen();
        for (int row = first; row <= last; row++) {
            screen.markRowDirty(row);
        }
    }

    private void invalidatePixelBand(int top, int bottom) {
        top = Math.max(top, 0);
        bottom = Math.min(bottom, getHeight());
        if (top >= bottom) {
            return;
        }
        mPendingFullWidthDamage = true;
        invalidate(0, top, getWidth(), bottom);
    }

    /** Invalidate only the cell(s) holding the cursor (used by the cursor blinker). */
    private void invalidateCursorCell() {
        if (mEmulator == null || mRenderer == null) { invalidate();
            return; }
        // A selection drag or scrollbar drag already repaints the whole affected region, so
        // forcing a full invalidate() here would thrash the dirty-rect optimization on every
        // blink tick. The blinker cannot reliably stop during those gestures anyway, so skip it.
        if (isSelectingText() || mScrollbarDragging) { return; }
        int col = mEmulator.getCursorCol();
        int extRow = mEmulator.getCursorRow();
        final float cellWidth = visualCellWidth();
        // The renderer back-shifts the cursor onto the wide glyph's first cell when the terminal
        // cursor sits on a wide character tail (Ghostty addCursor), so the painted block can start
        // one column to the left of getCursorCol(). Damage one extra cell on both sides; the
        // rectangle is still only a few cells wide at blink rate.
        int left = (int) Math.floor((col - 1) * cellWidth + mGridOffsetX);
        int right = (int) Math.ceil((col + 2) * cellWidth + mGridOffsetX);
        final int overflowRows = TerminalRenderer.GLYPH_OVERFLOW_ROWS;
        int top = rowToPixelTop(extRow - overflowRows);
        int bottom = rowToPixelTop(extRow + 1 + overflowRows);
        left = Math.max(0, left);
        top = Math.max(0, top);
        right = Math.min(right, getWidth());
        bottom = Math.min(bottom, getHeight());
        if (left >= right || top >= bottom) {
            return;
        }
        // E2: the cursor is not part of the row's content, so the buffer does not consider it
        // dirty. Without this mark render() would skip the row and the cursor would never blink.
        // The same overflow envelope applies to the neighbouring rows whose glyphs may extend
        // into the cursor's band, so they are repainted along with the cursor row.
        final int minRow = Math.max(mTopRow, -mEmulator.getScreen().getActiveTranscriptRows());
        final int maxRow = Math.min(mTopRow + mEmulator.mRows - 1, mEmulator.mRows - 1);
        markRowsDirty(Math.max(minRow, extRow - overflowRows),
            Math.min(maxRow, extRow + overflowRows));
        invalidate(left, top, right, bottom);
    }

    /** Drop the stored selection text once the {@link TextSelectionCursorController#ACTION_MORE}
     *  context menu has been closed. */
    public void onContextMenuClosed(Menu menu) {
        unsetStoredSelectedText();
    }

    /**
     * Sets the text size from a density-independent value.
     *
     * <p>This is the entry point used by the app. The renderer converts the dp value to pixels
     * exactly once; the pager, settings and overview never carry a pixel font size.</p>
     *
     * <p>Identity early-out: a {@link TerminalRenderer} is a pure function of (typeface, dp size,
     * density), and the pager re-applies the configured size on <em>every</em> page bind. The
     * density is part of the comparison because the activity handles density changes without
     * recreating, so the same dp must rebuild when the display density changes.</p>
     *
     * @param textSizeDp the new font size in dp
     */
    public void setTextSizeDp(int textSizeDp) {
        if (textSizeDp <= 0) {
            return;
        }
        final float density = getResources().getDisplayMetrics().density;
        if (mRenderer != null && mRenderer.hasTextSizeDp(textSizeDp, density)) {
            return;
        }
        final Typeface typeface = mRenderer == null ? Typeface.MONOSPACE : mRenderer.mTypeface;
        clearRendererFrontCaches();
        replaceRenderer(newRendererDp(textSizeDp, density, typeface));
        updateSize();
    }

    /** Create a dp renderer wired to this view's shared caches. */
    private TerminalRenderer newRendererDp(int textSizeDp, float density, Typeface typeface) {
        return new TerminalRenderer(textSizeDp, density, typeface, rendererCaches());
    }

    /** Create a legacy-pixel renderer wired to this view's shared caches. */
    private TerminalRenderer newRendererPx(int textSizePx, Typeface typeface) {
        return new TerminalRenderer(textSizePx, typeface, rendererCaches());
    }

    private RendererCacheSet rendererCaches() {
        RendererCacheSet caches = mRendererCaches;
        if (caches == null) {
            caches = new RendererCacheSet();
            mRendererCaches = caches;
        }
        return caches;
    }

    private void clearRendererFrontCaches() {
        if (mRendererCaches != null) {
            mRendererCaches.clearFrontCaches();
        }
    }

    /**
     * Sets the text size in pixels.
     *
     * <p>Legacy API kept for Termux:Float and external consumers. Termux itself calls
     * {@link #setTextSizeDp(int)}.</p>
     *
     * @param textSize the new font size, in pixels
     * @deprecated use {@link #setTextSizeDp(int)} so the size follows the display density
     */
    @Deprecated
    public void setTextSize(int textSize) {
        if (mRenderer != null && mRenderer.hasTextSizePx(textSize)) {
            return;
        }
        final Typeface typeface = mRenderer == null ? Typeface.MONOSPACE : mRenderer.mTypeface;
        clearRendererFrontCaches();
        replaceRenderer(newRendererPx(textSize, typeface));
        updateSize();
    }

    /**
     * Sets the typeface, which in turn sets the number of rows and columns.
     *
     * <p>Identity early-out, for the same reason as {@link #setTextSize}: the pager calls this on
     * every page bind through {@code checkForFontAndColorsForView()}, and the typeface it passes is
     * a <em>cached</em> instance, so an unchanged typeface can be recognised by reference. A genuine
     * font change still rebuilds. The {@code invalidate()} below is deliberately not repeated on the
     * early-out path: nothing that was drawn needs repainting if the typeface did not change, and
     * the one caller that does need a repaint asks for it itself.
     */
    public void setTypeface(Typeface newTypeface) {
        // A view bound to no session — the pager's trailing placeholder page — has no renderer yet:
        // the renderer is built here and in setTextSizeDp(), and that page is never given a text size
        // (it paints one scheme-coloured rectangle, see onDraw's mEmulator == null branch). There is
        // therefore no size to build one from, and dereferencing mRenderer.mTextSizePx below would be a
        // NullPointerException. When its slot is rebound to a real session, onBindViewHolder()
        // calls setTextSizeDp() first (which builds the renderer) and checkForFontAndColorsForView()
        // after it, so the typeface is applied for real on that bind.
        if (mRenderer == null) {
            return;
        }
        if (mRenderer.mTypeface == newTypeface) {
            return;
        }
        final TerminalRenderer previous = mRenderer;
        final boolean dp = previous.isDpTextSize();
        clearRendererFrontCaches();
        final TerminalRenderer next = dp
                ? newRendererDp(previous.mTextSizeDp, previous.mDensity, newTypeface)
                : newRendererPx(previous.mTextSizePx, newTypeface);
        replaceRenderer(next);
        updateSize();
        invalidate();
    }

    private void replaceRenderer(TerminalRenderer next) {
        if (mRenderer == next) {
            return;
        }
        // The previous renderer has no other owner; dropping the field releases its row/visual
        // tables together with the renderer. Clearing them first would only scan dead tables on
        // every font-size change.
        mRenderer = next;
        // Restore state owned by the view rather than the renderer configuration. Order matters:
        // applying transparency may clear the restored renderer's row cache if alpha changed.
        next.setBackgroundTransparencyPercent(mBackgroundTransparencyPercent);
        next.setFocused(mWindowFocused);
    }

    /**
     * Release cached row pictures and shared renderer caches under memory pressure. Settings and
     * the active session are untouched; the next frame rebuilds the caches lazily.
     */
    public void trimRendererCaches() {
        if (mRenderer != null) {
            mRenderer.trimRendererCaches();
        }
        if (mRendererCaches != null) {
            mRendererCaches.trim();
        }
    }

    /**
     * Stretch the integer glyph grid over the whole view.
     *
     * <p>Off is the historical layout: the grid keeps its natural cell size, the horizontal
     * leftover is centred and the vertical leftover stays below the bottom row. On is a visual
     * transform only — the pty keeps the same columns/rows and natural cell size.</p>
     */
    public void setStretchGlyphGrid(boolean stretch) {
        if (mStretchGlyphGrid == stretch) {
            return;
        }
        mStretchGlyphGrid = stretch;
        // A detached page has no grid to lay out yet; attachSession()/updateSize() will pick the
        // setting up when it is bound. Updating a detached page here would attach its emulator as
        // a side effect of a settings change.
        if (mEmulator != null && mRenderer != null) {
            updateSize();
        }
    }

    /**
     * Show the real device wallpaper through the terminal background.
     *
     * <p>Only the terminal's <em>own</em> alpha changes here; making the wallpaper actually
     * visible also requires the hosting window to be a wallpaper target
     * ({@code FLAG_SHOW_WALLPAPER}) with a translucent surface, which is the activity's job.
     *
     * @param percent 0 = opaque (wallpaper disabled), 50 = maximum transparency.
     */
    public void setBackgroundTransparencyPercent(int percent) {
        if (percent < 0) {
            percent = 0;
        }
        if (percent > 100) {
            percent = 100;
        }
        if (mBackgroundTransparencyPercent == percent) {
            return;
        }
        mBackgroundTransparencyPercent = percent;
        if (mRenderer != null) {
            mRenderer.setBackgroundTransparencyPercent(percent);
        }
        // Full invalidate: the alpha of the whole surface changes, and a partial repaint would
        // leave the previous frame's pixels around the dirty rect.
        invalidate();
    }

    /**
     * Enable or disable the OSC 9;4 strip painted at the top edge of this view.
     *
     * <p>The activity disables it while the system status bar is visible, because the progress is
     * then painted into the status bar as part of the window background. In fullscreen the status
     * bar is gone, so the strip is the only surface left and stays enabled.</p>
     */
    public void setDrawProgressStrip(boolean draw) {
        if (mDrawProgressStrip == draw) {
            return;
        }
        mDrawProgressStrip = draw;
        // Start the fade even when the overview currently covers this view. The transition is
        // time-based, so it reaches the hidden state without needing a draw behind the backdrop.
        updateProgressTransition();
        invalidate();
    }

    /** Repaint only the top progress strip while its transition animates. */
    private void invalidateProgressStrip() {
        final int width = getWidth();
        if (width <= 0) {
            invalidate();
            return;
        }
        final float height = Math.max(2f, dpToPx(3f, getResources().getDisplayMetrics().density));
        invalidate(0, 0, width, (int) Math.ceil(height));
    }

    @Override
    public boolean onCheckIsTextEditor() {
        return true;
    }

    @Override
    public boolean isOpaque() {
        // With an opaque background the renderer really does fill every pixel of the view, so
        // the view is a full occluder. With wallpaper transparency it is not, and claiming
        // otherwise lets the framework's overdraw / transparent-region logic treat translucent
        // pixels as solid.
        return mBackgroundTransparencyPercent == 0;
    }

    /**
     * Get the zero indexed column and row of the terminal view for the
     * position of the event.
     *
     * @param event The event with the position to get the column and row for.
     * @param relativeToScroll If true the column number will take the scroll
     * position into account. E.g. if scrolled 3 lines up and the event
     * position is in the top left, column will be -3 if relativeToScroll is
     * true and 0 if relativeToScroll is false.
     * @return Array with the column and row.
     */
    public int[] getColumnAndRow(MotionEvent event, boolean relativeToScroll) {
        final int[] out = new int[2];
        getColumnAndRow(event, relativeToScroll, out);
        return out;
    }

    /** B6: allocation-free variant of {@link #getColumnAndRow(MotionEvent, boolean)} — writes the
     * result into {@code out} (length >= 2) instead of allocating a new array. Preferred on hot
     * touch paths (mouse-wheel tracking, text-selection start) via the reusable {@link #mScratchColumnAndRow}. */
    public void getColumnAndRow(MotionEvent event, boolean relativeToScroll, int[] out) {
        out[0] = (int) ((event.getX() - mGridOffsetX) / visualCellWidth());
        // Through glyphYOffset(), so a touch still hits the row it visually lands on while the
        // grid is displaced (selection and mouse reporting stay correct).
        out[1] = (int) ((event.getY() - glyphYOffset()) / visualRowHeight());
        if (relativeToScroll) {
            out[1] += mTopRow;
        }
    }

    /**
     * The external row of the top line the last frame was actually painted at.
     *
     * <p>This is the same choice {@link #onDraw} makes: while a viewport request is pending the
     * renderer paints the old published snapshot at its own top row, otherwise the requested
     * {@link #mTopRow} is current. Every coordinate that is compared with a published snapshot
     * (OSC 8 hit-testing, the regex fallback, underlines) must use this row, not {@link #mTopRow}
     * alone.</p>
     */
    public int getRenderedTopRow() {
        int topRow = mTopRow;
        if (mEmulator == null) {
            return topRow;
        }
        final int minTopRow = -mEmulator.getScreen().getActiveTranscriptRows();
        if (topRow < minTopRow) {
            topRow = minTopRow;
        }
        final int publishedTopRow = mEmulator.getPublishedTopRow();
        if (publishedTopRow == Integer.MIN_VALUE) {
            return topRow;
        }
        return mEmulator.hasCurrentPublishedViewport(topRow) ? topRow : publishedTopRow;
    }

    /**
     * Column and absolute external row of a touch on the grid that is currently painted.
     * Unlike {@link #getColumnAndRow(MotionEvent, boolean)} this uses
     * {@link #getRenderedTopRow()} instead of the pending {@link #mTopRow} address.
     */
    public void getColumnAndRowForRenderedGrid(MotionEvent event, int[] out) {
        getColumnAndRow(event, false, out);
        out[1] += getRenderedTopRow();
    }

    /**
     * Routes a single tap to the shell when the cursor is on a prompt that
     * advertises OSC 133 click handling. Only taps at or below the current
     * prompt are taken: earlier scrollback rows keep URL/selection behavior.
     */
    private boolean tryPromptClick(MotionEvent event) {
        if (mTermSession == null || mEmulator == null) {
            return false;
        }
        if (mEmulator.isMouseTrackingActive() || !mEmulator.isPromptClickActive()) {
            return false;
        }
        // The client runs first and consumes a link tap it handled. Do not repeat the OSC 8
        // hit-test here: a disabled link-click setting returns false from the client, and the
        // prompt would otherwise ignore taps on any text that happens to be a link.
        getColumnAndRowForRenderedGrid(event, mScratchColumnAndRow);
        int column = mScratchColumnAndRow[0];
        final int row = mScratchColumnAndRow[1];
        final int promptStartRow = mEmulator.getPromptStartRow();
        // At a prompt the input owns everything from the prompt start to the bottom
        // of the active screen; command output is above the prompt start. Clicks in
        // that area go to the shell, which validates them. External row 0 is the
        // active screen top regardless of how far the viewport is scrolled.
        final int activeBottomRow = mEmulator.mRows - 1;
        if (column < 0 || row < promptStartRow || row > activeBottomRow) {
            return false;
        }
        // A tap past the last glyph means "end of this line", not a miss.
        if (column >= mEmulator.mColumns) {
            column = mEmulator.mColumns - 1;
        }

        mTermSession.sendPromptClick(column, row);
        return true;
    }

    /**
     * Returns the OSC 8 URL covering the touched cell, or {@code null}.
     *
     * <p>The published link snapshot is viewport-relative. It is only used while it describes
     * exactly the frame the view painted: same publication, top row, grid size and column count.
     * A stale link snapshot (for example the window between a synchronous resize and the next
     * worker publication) must not be hit-tested against the new grid, otherwise a tap lands on
     * an unrelated URL and the scrollback/live decision flips.</p>
     */
    @Nullable
    public String getOsc8LinkAt(@NonNull MotionEvent event) {
        return getOsc8LinkAt(event, null);
    }

    /**
     * Variant of {@link #getOsc8LinkAt(MotionEvent)} that also reports the tapped link's absolute
     * terminal row. Rows below zero are transcript rows (scrollback); rows at or above zero are
     * on the live screen. The caller uses this to distinguish a scrollback link from a link on
     * the visible screen without repeating the snapshot lookup.
     *
     * @param outAbsoluteRow optional one-element array receiving the absolute row when a link is
     *                       found. Left untouched when the tap misses a link.
     */
    @Nullable
    public String getOsc8LinkAt(@NonNull MotionEvent event, @Nullable int[] outAbsoluteRow) {
        if (mTermSession == null || mEmulator == null) {
            return null;
        }
        ViewportLinkSnapshot links = mTermSession.getGhosttyViewportLinks();
        if (links.getSegmentCount() == 0 || visualCellWidth() <= 0f || visualRowHeight() <= 0f) {
            return null;
        }
        ScreenSnapshot published = mEmulator.getPublishedSnapshot();
        if (published == null || !links.isCompatibleWith(published)) {
            return null;
        }
        getColumnAndRow(event, false, mScratchColumnAndRow);
        final int absoluteRow = links.getTopRow() + mScratchColumnAndRow[1];
        ViewportLinkSnapshot.Segment segment =
            links.findAt(absoluteRow, mScratchColumnAndRow[0]);
        if (segment == null) {
            return null;
        }
        if (outAbsoluteRow != null && outAbsoluteRow.length > 0) {
            outAbsoluteRow[0] = absoluteRow;
        }
        return segment.getUrl();
    }

    /** Session currently painted by this view. */
    @Nullable
    public TerminalSession getTermSession() {
        return mTermSession;
    }

    /** Send a single mouse event code to the terminal. */
    void sendMouseEventCode(MotionEvent e, int button, boolean pressed) {
        getColumnAndRow(e, false, mScratchColumnAndRow);
        int x = mScratchColumnAndRow[0] + 1;
        int y = mScratchColumnAndRow[1] + 1;
        if (pressed && (button == TerminalEmulator.MOUSE_WHEELDOWN_BUTTON || button == TerminalEmulator.MOUSE_WHEELUP_BUTTON)) {
            if (mMouseStartDownTime == e.getDownTime()) {
                x = mMouseScrollStartX;
                y = mMouseScrollStartY;
            } else {
                mMouseStartDownTime = e.getDownTime();
                mMouseScrollStartX = x;
                mMouseScrollStartY = y;
            }
        }
        mEmulator.sendMouseEvent(button, x, y, pressed);
    }

    // ── Fling / impulse scroll helpers ──

    private boolean isFlingActive() {
        return mFlingRunnable != null;
    }

    private void stopFlingAnimation() {
        if (mFlingRunnable != null) {
            removeCallbacks(mFlingRunnable);
            mFlingRunnable = null;
        }
        mScroller.forceFinished(true);
        mFlingRawVelocity = 0f;
        mFlingDeltaMode = false;
        mFlingLastPx = 0;
        mFlingFrictionless = false;
        mFlingFrictionlessLastTimeMs = 0L;
        mFlingFrictionlessPx = 0f;
        mFlingPendingRows = 0;
        recycleFlingEvent();
    }

    /**
     * Stop the fling and drop every piece of gesture state, including the sub-row scroll
     * accumulator. Used when the geometry or the context changes and a leftover pixel remainder
     * would be meaningless: pinch zoom (row height changes), session switch, cancel, scrollbar
     * thumb drag.
     */
    private void stopFlingAndClear() {
        stopFlingAnimation();
        mScroll.clear();
        mFingerScrollSessionActive = false;
        mHeavyCacheUntilMs = 0L;
    }

    /**
     * Abort an in-flight terminal scroll/fling when the window loses focus or becomes hidden and
     * the normal ACTION_CANCEL/ACTION_UP may never arrive. Leaves no admission flag or parent
     * intercept lock behind for the next visible frame or gesture.
     */
    private void cancelInterruptedScroll() {
        stopFlingAndClear();
        releaseOverdrag();
        mScrollAxis = SCROLL_AXIS_UNDECIDED;
        mPendingScrollY = 0f;
        mScrollSlopPending = false;
        mGestureRecognizer.reset();
        requestParentDisallowIntercept(false);
    }

    /**
     * Fold {@code rowShift} rows of new output into an in-flight fling: move the viewport by the
     * same amount the content addresses moved, so the fling keeps flying over the <em>content</em>
     * instead of over buffer addresses that the output just renumbered. The scroller keeps its
     * displacement axis; subsequent frames apply their row delta to the already-shifted
     * {@code mTopRow}, so the target follows the text automatically.
     *
     * <p>Only done while the fling heads INTO HISTORY. The two ends of the scroll range are
     * anchored differently and no single absolute axis can serve both: the top of the history is
     * anchored to content (the oldest line stays the oldest line, its address just gets deeper),
     * the live bottom is anchored to "now" (it is the newest row, wherever that is). So a fling
     * towards the bottom must keep following the output and is left alone — that is also what
     * makes it reach the bottom.</p>
     */
    private void anchorFlingToContent(int rowShift) {
        if (rowShift <= 0) {
            return;
        }
        // mFlingRawVelocity > 0 == into history.
        if (mFlingRawVelocity <= 0f) {
            return;
        }
        final int transcriptRows = mEmulator.getScreen().getActiveTranscriptRows();
        final int newTop = Math.max(-transcriptRows, mTopRow - rowShift);
        final int applied = mTopRow - newTop; // rows the viewport really moved (clamped)
        if (applied <= 0) {
            return;
        }
        mTopRow = newTop;
        clampScrollRemainderAtBounds();
    }

    private void interruptFlingForNewTouch() {
        if (!isFlingActive()) {
            return;
        }
        stopFlingAnimation();
    }

    private float clampFlingVelocity(float velocity) {
        if (velocity > mMaxFlingVelocity) {
            return mMaxFlingVelocity;
        }
        if (velocity < -mMaxFlingVelocity) {
            return -mMaxFlingVelocity;
        }
        return velocity;
    }

    private float getFlingVelocityScale() {
        final float dpPerSec = mClient != null ? mClient.getFlingVelocityDpPerSec() : 0f;
        if (!FiniteMath.isFinite(dpPerSec) || dpPerSec <= 0f) {
            return 1f;
        }
        if (!(mMaxFlingVelocity > 0f) || !(mDensity > 0f)) {
            return 1f;
        }
        final float clampedDpPerSec = Math.max(MIN_FLING_VELOCITY_DP_PER_SEC,
                Math.min(MAX_FLING_VELOCITY_DP_PER_SEC, dpPerSec));
        final float targetPxPerSec = clampedDpPerSec * mDensity;
        final float scale = targetPxPerSec / mMaxFlingVelocity;
        return FiniteMath.isFinite(scale) && scale > 0f ? scale : 1f;
    }

    /**
     * Effective friction coefficient: negative/invalid selects the platform default, 0 means no
     * resistance, and positive values are clamped to the supported range.
     */
    private float getFlingFriction() {
        final float friction = mClient != null ? mClient.getFlingFriction() : -1f;
        if (!FiniteMath.isFinite(friction) || friction < 0f) {
            return mScrollFriction;
        }
        return Math.max(MIN_FLING_FRICTION, Math.min(MAX_FLING_FRICTION, friction));
    }

    private void decideScrollAxis(float velocityX, float velocityY) {
        if (mScrollAxis != SCROLL_AXIS_UNDECIDED) {
            return;
        }
        final float absX = Math.abs(velocityX);
        final float absY = Math.abs(velocityY);
        // Only a clearly vertical flick belongs to the terminal; diagonal flicks stay with the
        // horizontal pager instead of being claimed on a tie.
        mScrollAxis = absY > absX * SCROLL_AXIS_DOMINANCE
                ? SCROLL_AXIS_VERTICAL : SCROLL_AXIS_HORIZONTAL;
    }

    private void recycleFlingEvent() {
        if (mFlingEvent != null) {
            mFlingEvent.recycle();
            mFlingEvent = null;
        }
    }

    private boolean startFling(MotionEvent e, float velocityX, float velocityY) {
        if (mEmulator == null) {
            return true;
        }
        decideScrollAxis(velocityX, velocityY);
        if (mScrollAxis == SCROLL_AXIS_HORIZONTAL) {
            stopFlingAndClear();
            return true;
        }
        // System behaviour (AbsListView / RecyclerView / ScrollView): use the new gesture's
        // velocity as-is and throw the interrupted fling's residual away. Any "carry-over"
        // is already physically in that number, because VelocityTracker measures the absolute
        // speed of the finger — a finger chasing the moving content reports its speed.
        final float rawVelocity = clampFlingVelocity(velocityY) * getFlingVelocityScale();
        if (!FiniteMath.isFinite(rawVelocity)) {
            return true;
        }
        MotionEvent newFlingEvent = MotionEvent.obtain(e);
        stopFlingAnimation();
        // A fling owns mTopRow from here on. Drop a drag result that is still in flight and
        // reassert the current row, otherwise its callback could move the viewport mid-fling.
        cancelPendingWorkerScroll();
        mEmulator.ensureViewportTopRow(mTopRow);
        if (Math.abs(rawVelocity) < mMinFlingVelocity) {
            newFlingEvent.recycle();
            return true;
        }
        final float rowHeight = visualRowHeight();
        if (rowHeight <= 0f) {
            newFlingEvent.recycle();
            return true;
        }
        mScroll.sanitizeRemainder(rowHeight);
        // The AOSP spline scroller runs on a pixel displacement axis
        // starting at 0: positive moves towards the live bottom, negative into history. The
        // quantizer only maps those pixel steps to whole rows; it never supplies a continuous
        // position to the renderer or changes the scroller trajectory. The user speed setting
        // (dp/s) is converted to a multiplier of the platform maximum, while the friction
        // setting is passed directly to AospFlingScroller#setFriction.
        final boolean appScrolled = mEmulator.isMouseTrackingActive()
                || mEmulator.isAlternateBufferActive();
        int minPx;
        int maxPx;
        if (appScrolled) {
            // The application owns the content offset, so there is no row edge to stop at.
            minPx = -FLING_DELTA_AXIS_LIMIT_PX;
            maxPx = FLING_DELTA_AXIS_LIMIT_PX;
        } else {
            final int transcriptRows = mEmulator.getScreen().getActiveTranscriptRows();
            if (transcriptRows <= 0) {
                newFlingEvent.recycle();
                return true;
            }
            final int topRow = clampTopRow(mTopRow);
            final int rowsToHistoryTop = topRow + transcriptRows;
            final int rowsToLiveBottom = -topRow;
            final float remainderPx = mScroll.remainderPx();
            minPx = QuantizedScroll.flingMinPx(rowsToHistoryTop, rowHeight, remainderPx);
            maxPx = QuantizedScroll.flingMaxPx(rowsToLiveBottom, rowHeight, remainderPx);
            if (minPx > 0) {
                minPx = 0;
            }
            if (maxPx < 0) {
                maxPx = 0;
            }
        }
        mFlingDeltaMode = appScrolled;
        mFlingLastPx = 0;
        mFlingFrictionless = false;
        mFlingFrictionlessLastTimeMs = 0L;
        mFlingFrictionlessPx = 0f;
        mFlingPendingRows = 0;
        mFlingRawVelocity = rawVelocity;
        mFlingEvent = newFlingEvent;
        // Friction 0 means no resistance at all: the spline formulas require a positive
        // friction, so that case runs a constant-velocity frame loop instead.
        final float friction = getFlingFriction();
        if (friction <= 0f) {
            mFlingFrictionless = true;
            mFlingFrictionlessLastTimeMs = SystemClock.uptimeMillis();
        } else {
            mScroller.setFriction(friction);
            mScroller.fling(0, -Math.round(rawVelocity), minPx, maxPx);
        }
        mFlingRunnable = new Runnable() {
            @Override
            public void run() {
                runFlingFrame();
            }
        };
        postOnAnimation(mFlingRunnable);
        return true;
    }

    private void runFlingFrame() {
        if (mEmulator == null || mFlingEvent == null) {
            stopFlingAnimation();
            return;
        }
        final boolean appScrolled = mEmulator.isMouseTrackingActive()
                || mEmulator.isAlternateBufferActive();
        if (appScrolled != mFlingDeltaMode) {
            stopFlingAnimation();
            return;
        }
        final float rowHeight = visualRowHeight();
        if (rowHeight <= 0f) {
            stopFlingAnimation();
            return;
        }
        final boolean more;
        final int deltaPx;
        if (mFlingFrictionless) {
            // Friction 0: constant velocity, no decay. Only the fractional pixel remainder
            // carries between frames; hitting an edge or a new touch still stops the fling.
            final long now = SystemClock.uptimeMillis();
            final long elapsedMs = Math.max(0L, now - mFlingFrictionlessLastTimeMs);
            mFlingFrictionlessLastTimeMs = now;
            final float exactDeltaPx = mFlingFrictionlessPx
                    - mFlingRawVelocity * (elapsedMs / 1000f);
            if (!FiniteMath.isFinite(exactDeltaPx)) {
                stopFlingAnimation();
                return;
            }
            deltaPx = (int) exactDeltaPx;
            mFlingFrictionlessPx = exactDeltaPx - deltaPx;
            more = true;
        } else {
            more = mScroller.computeScrollOffset();
            final int currPx = mScroller.getCurrY();
            deltaPx = currPx - mFlingLastPx;
            mFlingLastPx = currPx;
        }
        // AOSP list flings cap one frame's pixel delta to a screen height. A dropped frame
        // must not skip several screens or throw a huge overshoot into the band at once.
        final int maxFrameDeltaPx = Math.max(1, getHeight() - 1);
        final int frameDeltaPx = Math.max(-maxFrameDeltaPx,
                Math.min(maxFrameDeltaPx, deltaPx));
        if (mFlingFrictionless && frameDeltaPx != deltaPx) {
            mFlingFrictionlessPx = 0f;
        }
        // One AOSP pixel-frame displacement -> quantized whole rows. The unfinished part stays
        // in the shared accumulator, exactly like drag and wheel input.
        final int rows = mScroll.step(frameDeltaPx, rowHeight);

        if (mFlingDeltaMode) {
            mFlingPendingRows = Math.max(-FLING_DELTA_MAX_PENDING_ROWS,
                    Math.min(FLING_DELTA_MAX_PENDING_ROWS, mFlingPendingRows + rows));
            final int emit = Math.max(-FLING_DELTA_MAX_ROWS_PER_FRAME,
                    Math.min(FLING_DELTA_MAX_ROWS_PER_FRAME, mFlingPendingRows));
            if (emit != 0) {
                mFlingPendingRows -= emit;
                doRoutedScroll(mFlingEvent, emit, true, 0);
            }
            if (more || mFlingPendingRows != 0) {
                postOnAnimation(mFlingRunnable);
            } else {
                stopFlingAnimation();
            }
            return;
        }

        final int transcriptRows = mEmulator.getScreen().getActiveTranscriptRows();
        final int targetUnclamped = mTopRow + rows;
        final int targetRow = clampTopRow(targetUnclamped, transcriptRows);
        final int appliedRows = targetRow - mTopRow;
        final int overshootRows = targetUnclamped - targetRow;
        if (appliedRows != 0) {
            doRoutedScroll(mFlingEvent, appliedRows, false, transcriptRows);
        }
        clampScrollRemainderAtBounds(transcriptRows);

        // AOSP list flings stop when trackMotionScroll hits the end and hand the remaining
        // distance/velocity to the edge effect (AbsListView#FlingRunnable -> edgeReached).
        // A real hit is an overshoot past the row bound, or a still-running scroller pushing
        // outward while the edge row is already shown. A fling that naturally finishes on the
        // edge (!more, no overshoot) must not absorb its stale last velocity.
        final boolean atEdge = isFlingAtEdge(transcriptRows);
        final boolean reachedEdge = overshootRows != 0
                || (atEdge && more && frameDeltaPx != 0);
        if (reachedEdge) {
            if (ELASTIC_OVERDRAG_ENABLED) {
                absorbFlingImpact(overshootRows, rowHeight, more);
            }
            stopFlingAnimation();
            return;
        }
        if (!more) {
            stopFlingAnimation();
            return;
        }
        postOnAnimation(mFlingRunnable);
    }

    private boolean isFlingAtEdge(int transcriptRows) {
        if (mFlingDeltaMode) {
            return false;
        }
        if (mFlingRawVelocity > 0f) {
            return mTopRow <= -transcriptRows;
        }
        return mTopRow >= 0;
    }

    private void absorbFlingImpact(int overshootRows, float rowHeight, boolean more) {
        // The fling ran into a boundary with displacement and/or velocity left over. Feed both
        // into the over-drag band, then let it spring straight back like the list edge effect.
        final boolean intoHistory = mFlingRawVelocity >= 0f;
        final int edgeSign = intoHistory ? 1 : -1;
        final float overshootRaw = -overshootRows * rowHeight;
        final float velocity;
        if (!more) {
            velocity = 0f;
        } else if (mFlingFrictionless) {
            velocity = Math.abs(mFlingRawVelocity);
        } else {
            velocity = mScroller.getCurrVelocity();
        }
        absorbIntoOverdrag(edgeSign, velocity, overshootRaw);
    }

    /**
     * Map a C0 control code to the letter that, sent with Ctrl held, produces it (Ctrl-M = CR).
     * The AOSP keyboard sends {@code \n} as text when Enter is pressed; a terminal expects CR.
     */
    private static int remapControlCodePoint(int codePoint) {
        final int control = codePoint == '\n' ? '\r' : codePoint;
        switch (control) {
            case 31:
                return '_';
            case 30:
                return '^';
            case 29:
                return ']';
            case 28:
                return '\\';
            default:
                return control + 96;
        }
    }

    private boolean isMouseScrollEvent(MotionEvent event) {
        return mEmulator.isMouseTrackingActive() && event.isFromSource(InputDevice.SOURCE_MOUSE);
    }

    /** @return {@code false} when the movement is still too small or too diagonal to pick an axis. */
    private boolean resolveScrollAxisFromEvent(MotionEvent event) {
        if (mScrollAxis != SCROLL_AXIS_UNDECIDED) {
            return true;
        }
        float totalX = Math.abs(event.getX() - mScrollDownX);
        float totalY = Math.abs(event.getY() - mScrollDownY);
        if (totalY >= mScrollAxisSlop && totalY > totalX * SCROLL_AXIS_DOMINANCE) {
            mScrollAxis = SCROLL_AXIS_VERTICAL;
        } else if (totalX >= mScrollAxisSlop && totalX > totalY * SCROLL_AXIS_DOMINANCE) {
            mScrollAxis = SCROLL_AXIS_HORIZONTAL;
        }
        return mScrollAxis != SCROLL_AXIS_UNDECIDED;
    }

    private int clampTopRow(int topRow) {
        if (mEmulator == null) {
            return topRow;
        }
        return clampTopRow(topRow, mEmulator.getScreen().getActiveTranscriptRows());
    }

    private static int clampTopRow(int topRow, int transcriptRows) {
        return Math.min(0, Math.max(-transcriptRows, topRow));
    }

    /** Move the viewport outside a scroll step: clear any fling and sub-row remainder. */
    private void setTopRowDirect(int topRow) {
        stopFlingAndClear();
        mTopRow = topRow;
    }

    /** Re-anchor the viewport after output/geometry changes, dropping only outward remainder. */
    private void reanchorTopRow(int topRow) {
        mTopRow = topRow;
        clampScrollRemainderAtBounds();
    }

    private void cancelPendingWorkerScroll() {
        // Drop in-flight results without sending another worker request.
        mWorkerScrollRequests.clear();
    }

    /**
     * Sends one scroll to the worker. The worker predrains output queued before the input, picks
     * mouse / alternate-buffer / transcript from the live modes, and returns that route. Every
     * result is reconciled in order, so a fast drag or fling cannot leave optimistic transcript
     * movement behind when the worker actually routed a step to the pty.
     */
    private void routeScrollThroughWorker(MotionEvent event, int rowsDown, int previousTopRow,
                                          int appliedRows) {
        if (mTermSession == null || mEmulator == null) {
            return;
        }
        final PendingWorkerScroll request = new PendingWorkerScroll(previousTopRow, appliedRows, rowsDown);
        mWorkerScrollRequests.add(request);
        final GhosttyScrollEvent scrollEvent = new GhosttyScrollEvent(
            rowsDown,
            event.getX() - mGridOffsetX,
            event.getY() - glyphYOffset(),
            Math.max(1, getWidth()),
            Math.max(1, getHeight()),
            Math.max(1, Math.round(visualCellWidth())),
            Math.max(1, Math.round(visualRowHeight())),
            0);
        mTermSession.sendGhosttyScrollEventAwaitingRoute(scrollEvent).whenComplete((route, error) ->
            post(() -> applyWorkerScrollRoute(request, route == null
                ? GhosttyScrollEvent.ROUTE_VIEWPORT : route, error != null)));
    }

    private void applyWorkerScrollRoute(PendingWorkerScroll request, int route, boolean failed) {
        if (!mWorkerScrollRequests.remove(request)) {
            return; // The request was canceled by a session/geometry/scrollbar change.
        }
        if (mEmulator == null) {
            mWorkerScrollRequests.clear();
            return;
        }
        final int oldTopRow = mTopRow;
        int adjustment = 0;
        if (failed || route == GhosttyScrollEvent.ROUTE_VIEWPORT) {
            // The optimistic move is already applied unless local mode said mouse/alternate.
            // In that case apply the transcript move now that the worker chose it.
            if (request.appliedRows == 0) {
                adjustment = request.rowsDown;
            }
        } else {
            // The worker sent a mouse event or alternate-buffer keys. Undo exactly the
            // optimistic transcript rows this request added, leaving later requests and output
            // compensation in place.
            adjustment = -request.appliedRows;
        }
        final int resolvedTopRow = clampTopRow(mTopRow + adjustment);
        if (resolvedTopRow != oldTopRow) {
            // Selection rows are content coordinates. A route reconciliation only moves the
            // viewport, so the selected text must stay under the handles; transcript growth is
            // compensated separately by adjustSelectionScroll().
            mTopRow = resolvedTopRow;
            clampScrollRemainderAtBounds();
        }
        mEmulator.setAutoScrollDisabled(mTopRow != 0);
        updateScrollbarThumbView();
        if (resolvedTopRow != oldTopRow) {
            awakenScrollBars();
            invalidate();
        }
    }

    /**
     * Perform a scroll, either from dragging the screen, a fling frame, or a mouse wheel.
     *
     * <p>The Ghostty worker decides the route after output queued before the input has been
     * parsed; the view keeps its optimistic {@link #mTopRow} for smoothness and reconciles it
     * when the route comes back. Fling frames use the same route; the OverScroller still owns
     * frame targets and live-output anchoring.</p>
     */
    void doScroll(MotionEvent event, int rowsDown) {
        if (rowsDown == 0 || mEmulator == null) {
            return;
        }
        final boolean appScrolled = mEmulator.isMouseTrackingActive()
                || mEmulator.isAlternateBufferActive();
        final int transcriptRows = appScrolled ? 0
                : mEmulator.getScreen().getActiveTranscriptRows();
        doRoutedScroll(event, rowsDown, appScrolled, transcriptRows);
    }

    private void doRoutedScroll(MotionEvent event, int rowsDown,
                                boolean appScrolled, int transcriptRows) {
        if (rowsDown != 0 && (mFingerScrollSessionActive || isFlingActive())) {
            // Only vertical finger drags and their fling inertia extend the grace window,
            // covering the final frame and scroll-bar fade that outlive the gesture. Wheel,
            // PgUp/PgDn and other non-gesture scrolls never arm the heavy caches.
            armHeavyRendererCacheFrame();
        }
        notifyUserInteraction();
        // Keep the transcript responsive for the common case, then let the worker make the
        // authoritative mouse / alternate-buffer / transcript decision. The route result tells
        // this path whether the optimistic move has to be kept, applied, or undone.
        final int previousTopRow = mTopRow;
        boolean scrolled = false;
        if (!appScrolled) {
            mTopRow = clampTopRow(mTopRow + rowsDown, transcriptRows);
            scrolled = mTopRow != previousTopRow;
            // While the user is scrolled up, follow the text instead of the buffer:
            // onScreenUpdated() compensates mTopRow for the rows shifted out of the transcript
            // when it grows past the limit. Re-enable auto-scrolling at the bottom.
            mEmulator.setAutoScrollDisabled(mTopRow != 0);
        }
        if (scrolled) {
            awakenScrollBars();
            updateScrollbarThumbView();
            invalidate();
        }
        routeScrollThroughWorker(event, rowsDown, previousTopRow, mTopRow - previousTopRow);
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        // Wheel input is applied directly to the scroll offset, as in AOSP lists
        // (AbsListView/ScrollView/RecyclerView onGenericMotionEvent); it never starts a fling.
        if (this.mEmulator != null && event.isFromSource(InputDevice.SOURCE_MOUSE)
                && event.getAction() == MotionEvent.ACTION_SCROLL) {
            final float axis = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
            if (axis == 0.0f) {
                return true;
            }
            // AOSP lists run their scroller against an absolute offset, so the next scroller
            // frame replaces the wheel's shift. Here frames are relative deltas that would add
            // up with the wheel; stopping the fling gives the wheel the same single-owner result.
            if (mFlingRunnable != null) {
                stopFlingAnimation();
            }
            // The quantizer consumes the same pixel displacement AOSP would put into scrollY.
            final float px = (-axis * this.mWheelScrollFactorPx) + mScroll.remainderPx();
            final int deltaRows = splitScrollPx(px);
            if (deltaRows != 0) {
                doScroll(event, deltaRows);
            }
            clampScrollRemainderAtBounds();
            return true;
        }
        return false;
    }

    // ── Elastic over-drag of the vertical scroll (glyph space) ───────────────────────────────
    //
    // Design: docs/elastic-terminal-overdrag-design.md.
    //
    // Three invariants, the same ones that keep PagerOverscrollController fail-safe:
    //   1. finite      — the raw accumulator is clamped, damp() on a finite argument is finite;
    //   2. bounded     — |mOverdragPx| <= maxOverdragPx() (20 % of the view height, snapped to
    //                    whole glyph rows);
    //   3. never displaced while idle — after any gesture the offset is exactly 0, guaranteed by
    //      the spring's onAnimationEnd plus the posted settleOverdragNow() safety net.
    // Worst case on an arithmetic mistake is therefore a MISSING animation, never a screen that
    // stays pulled off its boundary.

    /**
     * The quantum the over-drag is measured in: the glyph row height. The cap becomes a whole
     * number of rows, so at full stretch the transcript is displaced by an exact number of rows
     * (no half-cut row at the extreme), and the fling impulse — which is measured in rows — is
     * converted back to px through the very same number. 0 before the renderer exists, which the
     * shared model reads as "no quantum".
     */
    private float overdragUnitPx() {
        return visualRowHeight();
    }

    /** Upper bound of the over-drag in px: 20 % of the view height, as whole glyph rows. */
    private float maxOverdragPx() {
        return ElasticOverdrag.maxPull(getHeight(), overdragUnitPx());
    }

    private float dampedOverdrag(float rawPx) {
        return ElasticOverdrag.damp(rawPx, getHeight(), overdragUnitPx());
    }

    public void setOverdragRaw(float rawPx) {
        if (!FiniteMath.isFinite(rawPx)) {
            rawPx = 0.0f;
        }
        float rawPx2 = ElasticOverdrag.clampRaw(rawPx, getHeight(), overdragUnitPx());
        this.mOverdragRawPx = rawPx2;
        int px = Math.round(dampedOverdrag(rawPx2));
        if (px == this.mOverdragPx) {
            return;
        }
        this.mOverdragPx = px;
        updateScrollbarThumbView();
        invalidate();
    }

    private boolean canOverdrag() {
        return (this.mEmulator == null || this.mRenderer == null || this.mScrollbarDragging || isSelectingText() || this.mEmulator.isMouseTrackingActive() || this.mEmulator.isAlternateBufferActive() || this.mEmulator.getScreen().getActiveTranscriptRows() <= 0) ? false : true;
    }

    private boolean isAtHistoryTop() {
        return this.mTopRow <= (-this.mEmulator.getScreen().getActiveTranscriptRows());
    }

    private boolean isAtLiveBottom() {
        return mTopRow >= 0;
    }

    public float applyOverdrag(float dy) {
        float target;
        if (!canOverdrag() || !FiniteMath.isFinite(dy)) {
            return dy;
        }
        float p = -dy;
        float raw = this.mOverdragRawPx;
        float rest = 0.0f;
        if (raw == 0.0f) {
            rest = overdragBoundaryRest(p);
            if (Float.isNaN(rest)) {
                return dy;
            }
            target = p + rest;
        } else {
            if ((p > 0.0f) == (raw > 0.0f)) {
                target = raw + p;
            } else {
                float returned = Math.min(Math.abs(raw), Math.abs(p));
                target = raw > 0.0f ? raw - returned : raw + returned;
                rest = dy + (raw > 0.0f ? -returned : returned);
            }
        }
        cancelOverdragAnimators();
        this.mOverdragDragging = true;
        setOverdragRaw(target);
        this.mOverdragEngaged = this.mOverdragRawPx != 0.0f;
        return rest;
    }

    private float overdragBoundaryRest(float p) {
        if (p == 0.0f) {
            return Float.NaN;
        }
        float ls = visualRowHeight();
        if (p > 0.0f) {
            float toEdge = (this.mTopRow + this.mEmulator.getScreen().getActiveTranscriptRows()) * ls;
            if (p > toEdge) {
                return -toEdge;
            }
            return Float.NaN;
        }
        float toEdge2 = (-this.mTopRow) * ls;
        if ((-p) > toEdge2) {
            return toEdge2;
        }
        return Float.NaN;
    }

    private void absorbIntoOverdrag(int edgeSign, float velocity, float extraRaw) {
        if (!canOverdrag() || !FiniteMath.isFinite(velocity) || !FiniteMath.isFinite(extraRaw)) {
            return;
        }
        final float unitPx = overdragUnitPx();
        final float baseRaw = ElasticOverdrag.clampRaw(
                this.mOverdragRawPx + extraRaw, getHeight(), unitPx);
        if (ElasticOverdrag.absorbVelocity(velocity, this.mDensity) <= 0.0f) {
            if (baseRaw != this.mOverdragRawPx) {
                setOverdragRaw(baseRaw);
            }
            releaseOverdrag();
            return;
        }
        ElasticOverdrag.Impact impact = ElasticOverdrag.impact(
                velocity, getHeight(), unitPx, this.mDensity);
        startOverdragImpact(baseRaw, edgeSign, impact);
    }

    private void startOverdragImpact(float baseRaw, int edgeSign, ElasticOverdrag.Impact impact) {
        cancelOverdragAnimators();
        if (impact == null || impact.durationMs <= 0 || impact.peakTravelPx() <= 0.0f) {
            setOverdragRaw(baseRaw);
            releaseOverdrag();
            return;
        }
        ValueAnimator animator = ValueAnimator.ofFloat(0.0f, 1.0f);
        animator.setDuration(impact.durationMs);
        animator.setInterpolator(ElasticOverdrag.LINEAR);
        animator.addUpdateListener(animation -> {
            float progress = ((Float) animation.getAnimatedValue()).floatValue();
            if (FiniteMath.isFinite(progress)) {
                setOverdragRaw(baseRaw + (edgeSign * impact.travelAt(progress)));
            }
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation2) {
                TerminalView.this.mOverdragImpact = null;
                TerminalView.this.releaseOverdrag();
            }
        });
        this.mOverdragImpact = animator;
        animator.start();
    }

    public void releaseOverdrag() {
        this.mOverdragDragging = false;
        if (this.mOverdragSpring != null || this.mOverdragImpact != null) {
            return;
        }
        float raw = this.mOverdragRawPx;
        if (raw == 0.0f) {
            return;
        }
        startOverdragSpring(raw);
        removeCallbacks(this.mOverdragSettleRunnable);
        post(this.mOverdragSettleRunnable);
    }

    /** Drop any held over-drag right now, without animating. */
    private void resetOverdrag() {
        cancelOverdragAnimators();
        mOverdragDragging = false;
        mOverdragEngaged = false;
        removeCallbacks(mOverdragSettleRunnable);
        setOverdragRaw(0f);
    }

    private void startOverdragSpring(float fromRaw) {
        cancelOverdragAnimators();
        if (!FiniteMath.isFinite(fromRaw) || fromRaw == 0.0f) {
            setOverdragRaw(0.0f);
            return;
        }
        ValueAnimator animator = ValueAnimator.ofFloat(fromRaw, 0.0f);
        animator.setDuration(280L);
        animator.setInterpolator(ElasticOverdrag.SPRING);
        animator.addUpdateListener(animation -> {
            float value = ((Float) animation.getAnimatedValue()).floatValue();
            if (FiniteMath.isFinite(value)) {
                setOverdragRaw(value);
            }
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation2) {
                TerminalView.this.mOverdragSpring = null;
                TerminalView.this.setOverdragRaw(0.0f);
            }
        });
        this.mOverdragSpring = animator;
        animator.start();
    }

    public int splitScrollPx(float px) {
        return mScroll.quantizeTotal(px, visualRowHeight());
    }

    /** Drop a remainder that points outward at a transcript edge, like AOSP clamping offset. */
    private void clampScrollRemainderAtBounds() {
        if (mEmulator == null) {
            return;
        }
        if (mEmulator.isMouseTrackingActive() || mEmulator.isAlternateBufferActive()) {
            return;
        }
        clampScrollRemainderAtBounds(mEmulator.getScreen().getActiveTranscriptRows());
    }

    private void clampScrollRemainderAtBounds(int transcriptRows) {
        mScroll.clampAtBoundaries(mTopRow, -transcriptRows, 0);
    }

    /** Ask the parent (if any) to allow or disallow intercepting this touch gesture. */
    private void requestParentDisallowIntercept(boolean disallow) {
        if (getParent() != null) {
            getParent().requestDisallowInterceptTouchEvent(disallow);
        }
    }

    /** Stop both the fly-out and the return. */
    private void cancelOverdragAnimators() {
        cancelOverdragSpring();
        cancelOverdragImpact();
    }

    private void cancelOverdragSpring() {
        cancelAnimator(mOverdragSpring);
        mOverdragSpring = null;
        // Raw is left exactly where the animation froze it, and since the spring animates raw
        // (not the displacement) a pull that interrupts the bounce simply continues from there —
        // no re-seeding, no second source of truth.
    }

    private void cancelOverdragImpact() {
        cancelAnimator(mOverdragImpact);
        mOverdragImpact = null;
    }

    /**
     * Unhook a running over-drag animator and cancel it. Unhook first: cancel() delivers
     * onAnimationEnd too, which would snap the screen back to the boundary mid-gesture (spring)
     * or release into a second motion (impact) while whatever is taking over — a finger, or a
     * second harder impact — is already driving raw.
     */
    private static void cancelAnimator(@Nullable ValueAnimator animator) {
        if (animator == null) {
            return;
        }
        animator.removeAllUpdateListeners();
        animator.removeAllListeners();
        animator.cancel();
    }

    private void settleOverdragNow() {
        if (this.mOverdragSpring == null && this.mOverdragImpact == null && !this.mOverdragDragging) {
            if (this.mOverdragRawPx != 0.0f || this.mOverdragPx != 0) {
                resetOverdrag();
            }
        }
    }

    private boolean isInScrollbarRegion(float x) {
        return x >= ((float) (getWidth() - this.mScrollbarWidth));
    }

    private boolean isOnThumb(float x, float y) {
        if (!isInScrollbarRegion(x)) {
            return false;
        }
        int range = getScrollbarRange();
        if (range <= 0) {
            return false;
        }
        RectF thumb = computeThumbRect();
        return y >= thumb.top - ((float) this.mScrollbarThumbTouchSlop) && y <= thumb.bottom + ((float) this.mScrollbarThumbTouchSlop);
    }

    /**
     * Compute the vertical range (in rows) the scrollbar can cover.
     * Returns 0 when there is nothing to scroll.
     */
    private int getScrollbarRange() {
        if (mEmulator == null) {
            return 0;
        }
        return mEmulator.getScreen().getActiveTranscriptRows();
    }

    private RectF computeThumbRect() {
        int range = getScrollbarRange();
        if (range <= 0) {
            this.mThumbRect.setEmpty();
            return this.mThumbRect;
        }
        float viewW = getWidth();
        float viewH = getHeight();
        float trackLeft = viewW - this.mScrollbarWidth;
        float thumbW = this.mScrollbarWidth - 4;
        float restH = ScrollbarThumbGeometry.restHeight(mScrollbarThumbSizePx, viewH);
        float diameter = ScrollbarThumbGeometry.circleDiameter(thumbW, restH);
        float squash = ScrollbarThumbGeometry.squashFraction(this.mOverdragPx, maxOverdragPx());
        float thumbH = ScrollbarThumbGeometry.height(restH, diameter, squash);
        // (float) is load-bearing: int/int would truncate every in-history position to 0,
        // pinning the thumb to the top until mTopRow reaches exactly 0 at the live bottom.
        float scrollFraction = (range + this.mTopRow) / (float) range;
        float thumbTop = ScrollbarThumbGeometry.top(scrollFraction, viewH, thumbH);
        this.mThumbRect.set(trackLeft + 2.0f, thumbTop, trackLeft + 2.0f + thumbW, thumbTop + thumbH);
        return this.mThumbRect;
    }

    private int fingerYtoTopRowCentered(float fingerY) {
        int range = getScrollbarRange();
        if (range <= 0) {
            return 0;
        }
        float viewH = getHeight();
        float thumbH = ScrollbarThumbGeometry.restHeight(mScrollbarThumbSizePx, viewH);
        float maxOffset = Math.max(viewH - thumbH, 1.0f);
        float center = fingerY - (thumbH / 2.0f);
        float scrollFraction = clamp01(center / maxOffset);
        // Rounding, not truncation: a negative float cast to int rounds toward zero, which
        // moved the top row by up to one row and made some prompt-marks land one row off
        // centre while their neighbours landed correctly.
        return Math.round(scrollFraction * range) - range;
    }

    @Override
    @SuppressLint({"ClickableViewAccessibility"})
    @TargetApi(23)
    public boolean onTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == 1) {
            notifyUserInteraction();
        }
        if (this.mEmulator == null) {
            if (event.getAction() == 0) {
                requestParentDisallowIntercept(false);
            }
            stopFlingAndClear();
            return true;
        }
        int action = event.getAction();
        if (isSinglePointerTerminalTouch(event) && handleScrollbarTouch(event, action)) {
            return true;
        }
        if (isSelectingText()) {
            updateFloatingToolbarVisibility(event);
            this.mGestureRecognizer.onTouchEvent(event);
            return true;
        }
        if (event.isFromSource(8194) && handleMouseTouch(event, action)) {
            return true;
        }
        this.mGestureRecognizer.onTouchEvent(event);
        return true;
    }

    private boolean isSinglePointerTerminalTouch(MotionEvent event) {
        return (isSelectingText() || event.isFromSource(8194) || event.getPointerCount() != 1) ? false : true;
    }

    /** Extend the heavy-cache grace window for this scroll frame and its trailing animation. */
    private void armHeavyRendererCacheFrame() {
        mHeavyCacheUntilMs = SystemClock.uptimeMillis() + HEAVY_CACHE_GRACE_MS;
    }

    /**
     * Whether this rendered frame should use the renderer's heavy caches (row pictures, shaped
     * glyph runs and emoji batches). They are enabled only for vertical gesture scrolling:
     * the finger-scroll session, its fling inertia, and the trailing grace window armed by
     * those steps. Scrollbar thumb drags, wheel/key scrolls and programmatic jumps never
     * enable them, nor do public render paths.
     */
    private boolean shouldUseHeavyRendererCachesForFrame() {
        if (mEmulator == null
                || !(mFingerScrollSessionActive || isFlingActive()
                    || SystemClock.uptimeMillis() < mHeavyCacheUntilMs)) {
            return false;
        }
        return mClient == null || mClient.shouldEnableHeavyScrollCaches(mTermSession);
    }

    private boolean handleScrollbarTouch(MotionEvent event, int action) {
        if (this.mScrollbarDragging) {
            switch (action) {
                case 1:
                case 3:
                    endScrollbarDrag();
                    break;
                case 2:
                    dragScrollbarTo(event.getY());
                    break;
            }
            return true;
        }
        if (action == 0 && isOnThumb(event.getX(), event.getY())) {
            beginScrollbarDrag(event.getY());
            return true;
        }
        return false;
    }

    private void dragScrollbarTo(float fingerY) {
        if (getScrollbarRange() <= 0) {
            return;
        }
        // Absolute mapping: lock the thumb centre to the finger. While the range is stable this is
        // identical to an incremental delta, but it also stays glued to the finger when the
        // transcript grows under us — onScreenUpdated() recomputes mTopRow from the same centre
        // for held, stationary drags. Marks only provide haptic feedback; they never pull the thumb.
        float previousCenterY = mScrollbarDragCenterY;
        mScrollbarDragCenterY = fingerY;
        mTopRow = fingerYtoTopRowCentered(mScrollbarDragCenterY);
        mScroll.clear();
        performScrollbarMarkFeedback(previousCenterY, mScrollbarDragCenterY);
        // Ask the worker for this viewport before the invalidate below, so the drag can draw the
        // matching frame in the same vsync when the worker is keeping up.
        mEmulator.ensureViewportTopRow(mTopRow);
        notifyUserInteraction();
        // Same rule as scrollUp(): scrolled away from the bottom disables follow-to-bottom;
        // reaching the bottom again re-enables it. Without this the emulator still thinks
        // auto-scroll is on and new lines snap the view back to the bottom mid-drag.
        mEmulator.setAutoScrollDisabled(mTopRow != 0);
        updateScrollbarThumbView();
        updatePromptLabelEmphasis(true);
        invalidate();
    }

    /**
     * Fires the soft mark tick when the thumb centre crosses a prompt mark.
     *
     * <p>Marks are a miniature of the whole transcript, so their Y coordinates are fixed while
     * the finger moves. The thumb is not pulled towards them; crossing one only produces the same
     * feedback as hovering a session-overview card. The finger is clamped to the thumb-centre
     * travel, and the last ticked mark is only re-armed after the finger leaves a small deadband:
     * jitter around one mark does not repeat, while crossing it back in the other direction does
     * tick again.</p>
     */
    private void performScrollbarMarkFeedback(float previousCenterY, float centerY) {
        if (mTermSession == null || previousCenterY == centerY) {
            return;
        }
        int viewHeight = getHeight();
        if (viewHeight <= 0) {
            return;
        }
        PromptMarksSnapshot snapshot = mTermSession.getGhosttyPromptMarks();
        if (snapshot.getRowCount() == 0
                || snapshot.getTranscriptRows() <= 0
                || snapshot.getScreenRows() <= 0) {
            return;
        }
        float thumbHeight = ScrollbarThumbGeometry.restHeight(mScrollbarThumbSizePx, viewHeight);
        float minCenter = Math.min(thumbHeight / 2f, viewHeight / 2f);
        float maxCenter = Math.max(viewHeight - thumbHeight / 2f, minCenter);
        float previous = Math.max(minCenter, Math.min(maxCenter, previousCenterY));
        float current = Math.max(minCenter, Math.min(maxCenter, centerY));
        if (previous == current) {
            return;
        }

        ensureScrollbarMarkProjection(snapshot, viewHeight);
        float min = Math.min(previous, current);
        float max = Math.max(previous, current);
        float nearestY = Float.NaN;
        float nearestDistance = Float.MAX_VALUE;
        for (int index = 0; index < mScrollbarMarkProjectionCount; index++) {
            float markY = mScrollbarMarkProjection[index];
            if (Float.isNaN(markY) || markY < min || markY > max) {
                continue;
            }
            float distance = Math.abs(markY - current);
            if (distance < nearestDistance) {
                nearestDistance = distance;
                nearestY = markY;
            }
        }

        boolean tick = false;
        if (!Float.isNaN(nearestY)) {
            boolean sameMark = !Float.isNaN(mScrollbarLastFeedbackMarkY)
                && Math.abs(nearestY - mScrollbarLastFeedbackMarkY) < 0.5f;
            if (!sameMark || mScrollbarMarkFeedbackArmed) {
                mScrollbarLastFeedbackMarkY = nearestY;
                mScrollbarMarkFeedbackArmed = false;
                tick = true;
            }
        }
        if (tick && (mClient == null || mClient.shouldHapticOnScrollbarMark())) {
            TerminalHapticFeedback.performTick(this);
        }
        // Arm only after the current move has been classified, so leaving a mark never
        // produces a second tick for the segment that starts on that mark.
        if (!Float.isNaN(mScrollbarLastFeedbackMarkY)
                && Math.abs(current - mScrollbarLastFeedbackMarkY) >= mScrollbarMarkRearmPx) {
            mScrollbarMarkFeedbackArmed = true;
        }
    }

    private void resetScrollbarMarkFeedback() {
        mScrollbarLastFeedbackMarkY = Float.NaN;
        mScrollbarMarkFeedbackArmed = false;
    }

    /** Projects the immutable mark rows once per snapshot and track height. */
    private void ensureScrollbarMarkProjection(PromptMarksSnapshot snapshot, int viewHeight) {
        if (mScrollbarMarkProjectionSnapshot == snapshot
                && mScrollbarMarkProjectionHeight == viewHeight) {
            return;
        }
        int rowCount = snapshot.getRowCount();
        if (mScrollbarMarkProjection.length < rowCount) {
            mScrollbarMarkProjection = new float[rowCount];
        }
        int transcriptRows = snapshot.getTranscriptRows();
        int screenRows = snapshot.getScreenRows();
        int rowOffset = snapshot.getRowOffset();
        for (int index = 0; index < rowCount; index++) {
            int effectiveRow = snapshot.getRow(index) + rowOffset;
            mScrollbarMarkProjection[index] = ScrollbarMarksGeometry.markerY(
                effectiveRow, transcriptRows, screenRows, viewHeight);
        }
        mScrollbarMarkProjectionCount = rowCount;
        mScrollbarMarkProjectionSnapshot = snapshot;
        mScrollbarMarkProjectionHeight = viewHeight;
    }

    /**
     * Paints the text of the prompt behind each visible mark while the thumb is being dragged.
     *
     * <p>Labels are placed to the left of the track, centred on their mark. They are drawn as part
     * of the terminal canvas rather than in the narrow marks overlay: a drag already triggers a
     * full grid repaint, and labels need far more width than the 24 dp track. Dense histories
     * cannot fit one line per mark, so labels are laid out from the top down and overlapping ones
     * are skipped. The chosen set depends only on the snapshot, never on the thumb position:
     * scrolling the handle does not reshuffle the visible labels.</p>
     *
     * <p>Only the text of the last label at or above the handle is fully opaque; the other texts
     * stay at 50% opacity. That label marks the command whose output is currently being viewed.
     * The text emphasis cross-fades when the handle moves between labels, while every backing
     * keeps the same layer opacity so the row of labels does not flicker as a whole.</p>
     *
     * <p>The layout and the per-label background paint are immutable while the snapshot and
     * view geometry stay unchanged, so the fade animation, text emphasis and thumb movement only
     * change the paint alpha.</p>
     */
    private void drawScrollbarPromptLabels(Canvas canvas) {
        if (mPromptLabelVisibility <= 0f || mTermSession == null || mEmulator == null) {
            return;
        }
        int viewWidth = getWidth();
        int viewHeight = getHeight();
        int columns = mEmulator.mColumns;
        if (viewWidth <= 0 || viewHeight <= 0 || columns <= 0) {
            return;
        }
        PromptMarksSnapshot snapshot = mTermSession.getGhosttyPromptMarks();
        int rowCount = snapshot.getRowCount();
        int transcriptRows = snapshot.getTranscriptRows();
        int screenRows = snapshot.getScreenRows();
        if (rowCount == 0 || transcriptRows <= 0 || screenRows <= 0) {
            return;
        }

        float labelRight = viewWidth - mScrollbarWidth - mPromptLabelScrollbarGapPx;
        float maxLabelWidth = labelRight - mPromptLabelScreenMarginPx;
        if (maxLabelWidth <= mPromptLabelPaddingHorizontalPx * 2f) {
            return;
        }

        final int textColor =
            mEmulator.mColors.mCurrentColors[TextStyle.COLOR_INDEX_FOREGROUND];
        final int backgroundColor = labelBackgroundColor(
            mEmulator.mColors.mCurrentColors[TextStyle.COLOR_INDEX_BACKGROUND]);
        ensurePromptLabelLayout(snapshot, viewWidth, viewHeight, columns, labelRight,
            maxLabelWidth, backgroundColor);
        if (mPromptLabels.isEmpty()) {
            return;
        }

        int baseAlpha = scaledPromptLabelAlpha(255);
        if (baseAlpha <= 0) {
            return;
        }
        for (int index = 0; index < mPromptLabels.size(); index++) {
            PromptLabel label = mPromptLabels.get(index);
            float emphasis = Math.max(0f, Math.min(1f, mPromptLabelEmphasis[index]));
            float opacity = PROMPT_LABEL_INACTIVE_ALPHA
                + (1f - PROMPT_LABEL_INACTIVE_ALPHA) * emphasis;
            int textAlpha = Math.round(baseAlpha * opacity);
            if (textAlpha <= 0) {
                continue;
            }
            // Each label owns its background paint and text paint copy: the fill colour is set
            // once at layout time and the alpha is pushed only when the layer fade changes, so
            // a steady frame performs no Paint setters at all.
            int backgroundAlpha = scaledPromptLabelAlpha(label.backgroundColorAlpha);
            if (label.appliedBackgroundAlpha != backgroundAlpha) {
                label.backgroundPaint.setAlpha(backgroundAlpha);
                label.appliedBackgroundAlpha = backgroundAlpha;
            }
            canvas.drawRoundRect(label.left, label.top, label.right, label.bottom,
                label.cornerRadius, label.cornerRadius, label.backgroundPaint);
            TextPaint textPaint = label.textPaint;
            if (!label.textStyleApplied) {
                textPaint.setColor(textColor);
                textPaint.setAlpha(textAlpha);
                label.appliedTextColor = textColor;
                label.appliedTextAlpha = textAlpha;
                label.textStyleApplied = true;
            } else {
                if (label.appliedTextColor != textColor) {
                    textPaint.setColor(textColor);
                    label.appliedTextColor = textColor;
                }
                if (label.appliedTextAlpha != textAlpha) {
                    textPaint.setAlpha(textAlpha);
                    label.appliedTextAlpha = textAlpha;
                }
            }
            canvas.save();
            canvas.translate(label.textX, label.baselineOffset);
            label.textLayout.draw(canvas);
            canvas.restore();
        }
    }

    /**
     * Rebuilds the deterministic label list when its inputs change. The background colour is the
     * stable base colour (including its fixed 0xE6 alpha), not the animated draw alpha.
     */
    private void ensurePromptLabelLayout(PromptMarksSnapshot snapshot, int viewWidth, int viewHeight,
                                         int columns, float labelRight, float maxLabelWidth,
                                         int backgroundColor) {
        if (ensurePromptLabelCache(snapshot, columns)) {
            mPromptLabelLayoutSnapshot = null;
        }
        if (mPromptLabelLayoutSnapshot == snapshot
                && mPromptLabelLayoutWidth == viewWidth
                && mPromptLabelLayoutHeight == viewHeight
                && mPromptLabelLayoutColumns == columns
                && mPromptLabelLayoutBackgroundColor == backgroundColor
                && mPromptLabelLayoutRight == labelRight
                && mPromptLabelLayoutMaxWidth == maxLabelWidth) {
            return;
        }
        mPromptLabelLayoutSnapshot = snapshot;
        mPromptLabelLayoutWidth = viewWidth;
        mPromptLabelLayoutHeight = viewHeight;
        mPromptLabelLayoutColumns = columns;
        mPromptLabelLayoutBackgroundColor = backgroundColor;
        mPromptLabelLayoutRight = labelRight;
        mPromptLabelLayoutMaxWidth = maxLabelWidth;

        mPromptLabels.clear();
        mPromptLabelOccupiedCount = 0;
        mPromptLabelTextPaint.getFontMetrics(mPromptLabelFontMetrics);

        ensureScrollbarMarkProjection(snapshot, viewHeight);
        int rowOffset = snapshot.getRowOffset();
        int rowCount = snapshot.getRowCount();
        for (int index = 0; index < rowCount
                && mPromptLabels.size() < PROMPT_LABEL_MAX_COUNT; index++) {
            float markY = mScrollbarMarkProjection[index];
            if (Float.isNaN(markY) || promptLabelCenterAlreadyOccupied(markY)) {
                continue;
            }
            int cacheKey = index;
            int effectiveRow = snapshot.getRow(index) + rowOffset;
            PromptLabel label = buildScrollbarPromptLabel(cacheKey, effectiveRow,
                markY, labelRight, maxLabelWidth, viewHeight, columns, backgroundColor);
            if (label != null) {
                mPromptLabels.add(label);
            }
        }
        resetPromptLabelEmphasisForLayout();
    }

    /**
     * A label centered at {@code centerY} always covers that center. If the center is already
     * inside an occupied label's overlap core, the new label is guaranteed to be rejected by
     * {@link #promptLabelOverlaps}. Check this before extracting and laying out its text.
     */
    private boolean promptLabelCenterAlreadyOccupied(float centerY) {
        for (int index = 0; index < mPromptLabelOccupiedCount; index++) {
            float top = mPromptLabelOccupied[index * 2];
            float bottom = mPromptLabelOccupied[index * 2 + 1];
            if (centerY > top && centerY < bottom) {
                return true;
            }
        }
        return false;
    }

    /** Builds one cached preview label if it does not collide with an already placed label. */
    @Nullable
    private PromptLabel buildScrollbarPromptLabel(int cacheKey, int effectiveRow, float markY,
                                                  float labelRight, float maxLabelWidth,
                                                  float viewHeight, int columns,
                                                  int backgroundColor) {
        String text = promptLabelText(cacheKey, effectiveRow, columns);
        if (text == null) {
            return null;
        }
        float maxTextWidth = maxLabelWidth - mPromptLabelPaddingHorizontalPx * 2f;
        TextPaint textPaint = new TextPaint(mPromptLabelTextPaint);
        StaticLayout textLayout = buildPromptLabelText(text, maxTextWidth, textPaint);
        if (textLayout == null) {
            return null;
        }
        float labelHeight = textLayout.getHeight() + mPromptLabelPaddingVerticalPx * 2f;
        if (labelHeight > viewHeight) {
            return null;
        }

        float top = markY - labelHeight / 2f;
        top = Math.max(0f, Math.min(viewHeight - labelHeight, top));
        float bottom = top + labelHeight;
        if (promptLabelOverlaps(top, bottom)) {
            return null;
        }

        float textWidth = widestPromptLabelLine(textLayout);
        float labelWidth = Math.min(maxLabelWidth,
            textWidth + mPromptLabelPaddingHorizontalPx * 2f);
        float left = labelRight - labelWidth;
        if (left < 0f) {
            return null;
        }

        float baseline = top + mPromptLabelPaddingVerticalPx - mPromptLabelFontMetrics.ascent;
        int pair = mPromptLabelOccupiedCount * 2;
        mPromptLabelOccupied[pair] = top;
        mPromptLabelOccupied[pair + 1] = bottom;
        mPromptLabelOccupiedCount++;
        return new PromptLabel(textLayout, textPaint, markY, left, top, labelRight, bottom,
            left + mPromptLabelPaddingHorizontalPx, baseline, backgroundColor);
    }

    /**
     * Returns a layout of {@code source} wrapped to at most {@link #PROMPT_LABEL_MAX_LINES}
     * lines. If it still does not fit, the longest fitting prefix is used and its last visible
     * code points fade instead of ending in an ellipsis.
     */
    @Nullable
    private StaticLayout buildPromptLabelText(String source, float maxTextWidth,
                                              TextPaint textPaint) {
        StaticLayout full = buildPromptLabelTextLayout(
            source, maxTextWidth, PROMPT_LABEL_MAX_LINES + 1, textPaint);
        if (full.getLineCount() <= PROMPT_LABEL_MAX_LINES) {
            return full;
        }

        // The layout stops at the first overflowing line, so its last line end is exactly the
        // longest prefix that still fits the allowed number of lines.
        int end = full.getLineEnd(PROMPT_LABEL_MAX_LINES - 1);
        if (end > 0 && end < source.length()
                && Character.isHighSurrogate(source.charAt(end - 1))
                && Character.isLowSurrogate(source.charAt(end))) {
            end--;
        }
        while (end > 0 && Character.isWhitespace(source.charAt(end - 1))) {
            end--;
        }
        if (end <= 0) {
            return null;
        }
        SpannableString faded = new SpannableString(source.substring(0, end));
        TextFade.fadeTail(faded, faded.length());
        return buildPromptLabelTextLayout(faded, maxTextWidth, PROMPT_LABEL_MAX_LINES,
            textPaint);
    }

    private float widestPromptLabelLine(StaticLayout layout) {
        float width = 0f;
        for (int line = 0; line < layout.getLineCount(); line++) {
            width = Math.max(width, layout.getLineWidth(line));
        }
        return width;
    }

    private StaticLayout buildPromptLabelTextLayout(CharSequence text, float maxWidthPx,
                                                    int maxLines, TextPaint textPaint) {
        final int width = Math.max(1, (int) Math.ceil(maxWidthPx));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return StaticLayout.Builder.obtain(
                    text, 0, text.length(), textPaint, width)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setIncludePad(false)
                .setLineSpacing(0f, 1f)
                .setEllipsize(null)
                .setMaxLines(maxLines)
                .build();
        }
        return new StaticLayout(text, textPaint, width,
            Layout.Alignment.ALIGN_NORMAL, 1f, 0f, false);
    }

    /** Returns true when the new label would overlap an existing one by more than allowed. */
    private boolean promptLabelOverlaps(float top, float bottom) {
        for (int index = 0; index < mPromptLabelOccupiedCount; index++) {
            float otherTop = mPromptLabelOccupied[index * 2];
            float otherBottom = mPromptLabelOccupied[index * 2 + 1];
            if (top < otherBottom && bottom > otherTop) {
                return true;
            }
        }
        return false;
    }

    @Nullable
    private String promptLabelText(int cacheKey, int effectiveRow, int columns) {
        String cached = mPromptLabelCache.get(cacheKey);
        if (cached != null) {
            return cached.isEmpty() ? null : cached;
        }
        String selected = readPromptLabelText(effectiveRow, columns);
        mPromptLabelCache.put(cacheKey, selected);
        return selected.isEmpty() ? null : selected;
    }

    /** Reads and normalizes the label source text for one prompt row. */
    private String readPromptLabelText(int effectiveRow, int columns) {
        String selected = mTermSession.getPromptLabelText(effectiveRow);
        if (selected == null) {
            selected = mTermSession.getSelectedText(
                0, effectiveRow, Math.max(0, columns - 1), effectiveRow);
        }
        if (selected != null) {
            selected = selected.trim();
            if (selected.length() > PROMPT_LABEL_MAX_SOURCE_CHARS) {
                selected = selected.substring(0, PROMPT_LABEL_MAX_SOURCE_CHARS);
            }
        }
        return selected == null ? "" : selected;
    }

    /**
     * The newest prompt mark is the live prompt, so its row text can change while the user
     * types without changing the prompt-mark generation. Re-read just that mark when a drag
     * starts; finalized marks stay cached. The layout is rebuilt only when its text changed.
     */
    private void refreshNewestPromptLabel() {
        if (mTermSession == null || mEmulator == null) {
            return;
        }
        PromptMarksSnapshot snapshot = mTermSession.getGhosttyPromptMarks();
        int count = snapshot.getRowCount();
        int columns = mEmulator.mColumns;
        if (count == 0 || columns <= 0
                || snapshot.getGeneration() != mPromptLabelCacheGeneration
                || columns != mPromptLabelCacheColumns) {
            return;
        }
        int key = count - 1;
        String cached = mPromptLabelCache.get(key);
        if (cached == null) {
            return;
        }
        int effectiveRow = snapshot.getRow(key) + snapshot.getRowOffset();
        String fresh = readPromptLabelText(effectiveRow, columns);
        if (!fresh.equals(cached)) {
            mPromptLabelCache.put(key, fresh);
            mPromptLabelLayoutSnapshot = null;
        }
    }

    /**
     * Returns true when the prompt text cache was invalidated or validated for a new snapshot
     * generation or column count. Reflow can change the text on a row without changing the mark
     * set. Across a new prompt generation, labels for already-finalized marks can be kept when
     * their absolute screen row is unchanged; the newest old mark is dropped because it was the
     * live prompt and its text may have changed while the user was typing or wrapping it.
     */
    private boolean ensurePromptLabelCache(PromptMarksSnapshot snapshot, int columns) {
        long generation = snapshot.getGeneration();
        if (generation == mPromptLabelCacheGeneration && columns == mPromptLabelCacheColumns) {
            mPromptLabelCacheSnapshot = snapshot;
            return false;
        }
        if (columns == mPromptLabelCacheColumns) {
            retainPromptLabelsForNewSnapshot(snapshot, generation);
        } else {
            mPromptLabelCache.clear();
        }
        mPromptLabelCacheGeneration = generation;
        mPromptLabelCacheColumns = columns;
        mPromptLabelCacheSnapshot = snapshot;
        return true;
    }

    private void retainPromptLabelsForNewSnapshot(PromptMarksSnapshot snapshot, long generation) {
        PromptMarksSnapshot previous = mPromptLabelCacheSnapshot;
        if (previous == null || mPromptLabelCacheGeneration == Long.MIN_VALUE) {
            mPromptLabelCache.clear();
            return;
        }
        int previousCount = previous.getRowCount();
        int newCount = snapshot.getRowCount();
        int addedCount = newCount - previousCount;
        // Keep entries only when the generation advanced once per appended mark. Reset,
        // scrollback trim, alt-screen switches and state restores bump generation extra or
        // change the mark list independently, so they must clear the cache.
        if (addedCount <= 0 || generation - mPromptLabelCacheGeneration != addedCount) {
            mPromptLabelCache.clear();
            return;
        }
        // A mark's absolute screen row is stable across output growth:
        // fill-time row + row offset + transcript rows.
        long previousBase = (long) previous.getRowOffset() + previous.getTranscriptRows();
        long newBase = (long) snapshot.getRowOffset() + snapshot.getTranscriptRows();
        int lastPreviousIndex = previousCount - 1;
        for (int i = mPromptLabelCache.size() - 1; i >= 0; i--) {
            int key = mPromptLabelCache.keyAt(i);
            boolean keep = key >= 0 && key < newCount && key < lastPreviousIndex
                && (long) previous.getRow(key) + previousBase
                    == (long) snapshot.getRow(key) + newBase;
            if (!keep) {
                mPromptLabelCache.removeAt(i);
            }
        }
    }

    private int labelBackgroundColor(int color) {
        return Color.argb(PROMPT_LABEL_BACKGROUND_ALPHA,
            Color.red(color), Color.green(color), Color.blue(color));
    }

    private int scaledPromptLabelAlpha(int alpha) {
        return Math.round(alpha * mPromptLabelVisibility);
    }

    private void updatePromptLabelEmphasis(boolean animate) {
        int target = findActivePromptLabelIndex();
        if (target == mPromptLabelActiveIndex) {
            if (!animate) {
                setPromptLabelEmphasisImmediately(target);
            }
            return;
        }
        mPromptLabelActiveIndex = target;
        animatePromptLabelEmphasisTo(target, animate);
    }

    /**
     * Returns the last visible label at or above the handle centre, or -1 when no label is
     * painted.
     *
     * <p>A label marks the prompt line where a command starts, and that command's output runs
     * below it. The output currently being viewed is therefore the one started by the latest
     * prompt at or above the handle, not the label that happens to be nearest to it: a label
     * just below the handle belongs to the next command, whose output has not been reached yet.
     * Labels are laid out top-down and dense marks are skipped, so the latest painted label
     * above the handle is the best available match. At the top of history every label can be
     * below the handle; the first label is then the command that owns the visible output.</p>
     */
    private int findActivePromptLabelIndex() {
        int count = mPromptLabels.size();
        if (count == 0 || mEmulator == null || getHeight() <= 0 || getScrollbarRange() <= 0) {
            return -1;
        }
        RectF thumbRect = computeThumbRect();
        if (thumbRect.isEmpty() || thumbRect.height() <= 0f) {
            return -1;
        }
        float center = (thumbRect.top + thumbRect.bottom) / 2f;
        int activeIndex = -1;
        float activeMarkY = -Float.MAX_VALUE;
        int firstIndex = -1;
        float firstMarkY = Float.MAX_VALUE;
        for (int index = 0; index < count; index++) {
            float markY = mPromptLabels.get(index).markY;
            if (Float.isNaN(markY)) {
                continue;
            }
            if (markY <= center && markY > activeMarkY) {
                activeMarkY = markY;
                activeIndex = index;
            }
            if (markY < firstMarkY) {
                firstMarkY = markY;
                firstIndex = index;
            }
        }
        return activeIndex >= 0 ? activeIndex : firstIndex;
    }

    private void resetPromptLabelEmphasisForLayout() {
        cancelPromptLabelEmphasisAnimator();
        for (int index = 0; index < PROMPT_LABEL_MAX_COUNT; index++) {
            mPromptLabelEmphasis[index] = 0f;
        }
        mPromptLabelActiveIndex = findActivePromptLabelIndex();
        if (mPromptLabelActiveIndex >= 0) {
            mPromptLabelEmphasis[mPromptLabelActiveIndex] = 1f;
        }
    }

    private void resetPromptLabelEmphasis() {
        cancelPromptLabelEmphasisAnimator();
        for (int index = 0; index < PROMPT_LABEL_MAX_COUNT; index++) {
            mPromptLabelEmphasis[index] = 0f;
        }
        mPromptLabelActiveIndex = -1;
        invalidate();
    }

    private void setPromptLabelEmphasisImmediately(int activeIndex) {
        int count = mPromptLabels.size();
        for (int index = 0; index < count; index++) {
            mPromptLabelEmphasis[index] = index == activeIndex ? 1f : 0f;
        }
    }

    private void animatePromptLabelEmphasisTo(int target, boolean animate) {
        cancelPromptLabelEmphasisAnimator();
        int count = mPromptLabels.size();
        if (!animate || count == 0 || !isAttachedToWindow()) {
            setPromptLabelEmphasisImmediately(target);
            invalidate();
            return;
        }

        System.arraycopy(mPromptLabelEmphasis, 0, mPromptLabelEmphasisStart, 0, count);
        if (target < 0 && !hasAnyPromptLabelEmphasis()) {
            return;
        }

        ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(PROMPT_LABEL_EMPHASIS_FADE_DURATION_MS);
        animator.addUpdateListener(animation -> {
            float fraction = (float) animation.getAnimatedValue();
            for (int index = 0; index < count; index++) {
                float targetValue = index == target ? 1f : 0f;
                mPromptLabelEmphasis[index] = mPromptLabelEmphasisStart[index]
                    + (targetValue - mPromptLabelEmphasisStart[index]) * fraction;
            }
            invalidate();
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (mPromptLabelEmphasisAnimator == animation) {
                    setPromptLabelEmphasisImmediately(target);
                    mPromptLabelEmphasisAnimator = null;
                    invalidate();
                }
            }
        });
        mPromptLabelEmphasisAnimator = animator;
        animator.start();
    }

    private boolean hasAnyPromptLabelEmphasis() {
        int count = mPromptLabels.size();
        for (int index = 0; index < count; index++) {
            if (mPromptLabelEmphasis[index] > PROMPT_LABEL_EMPHASIS_EPSILON) {
                return true;
            }
        }
        return false;
    }

    private void cancelPromptLabelEmphasisAnimator() {
        if (mPromptLabelEmphasisAnimator == null) {
            return;
        }
        mPromptLabelEmphasisAnimator.removeAllUpdateListeners();
        mPromptLabelEmphasisAnimator.removeAllListeners();
        mPromptLabelEmphasisAnimator.cancel();
        mPromptLabelEmphasisAnimator = null;
    }

    private static final class PromptLabel {
        final StaticLayout textLayout;
        /** This label's own paint copy, so per-label colour/alpha caches stay isolated. */
        final TextPaint textPaint;
        /** Background paint carrying this label's fill colour for its whole lifetime. */
        final Paint backgroundPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        /** Base backing alpha before the drag visibility fade is applied. */
        final int backgroundColorAlpha;
        /** Projected Y of the prompt mark this label is centred on. */
        final float markY;
        final float left;
        final float top;
        final float right;
        final float bottom;
        /** Fully rounded pill radius: half the shorter side, which is the label height. */
        final float cornerRadius;
        final float textX;
        /** Draw-time translate y: places the first line baseline at the label baseline. */
        final float baselineOffset;
        /** Last alpha pushed into the background paint, to skip repeated setters. */
        int appliedBackgroundAlpha = -1;
        /** Last text colour/alpha pushed into the label's paint, to skip repeated setters. */
        int appliedTextColor;
        int appliedTextAlpha;
        boolean textStyleApplied;

        PromptLabel(StaticLayout textLayout, TextPaint textPaint, float markY, float left,
                    float top, float right, float bottom, float textX, float baseline,
                    int backgroundColor) {
            this.textLayout = textLayout;
            this.textPaint = textPaint;
            this.markY = markY;
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
            this.cornerRadius = Math.min(right - left, bottom - top) / 2f;
            this.textX = textX;
            this.baselineOffset = baseline - textLayout.getLineBaseline(0);
            this.backgroundColorAlpha = Color.alpha(backgroundColor);
            this.backgroundPaint.setStyle(Paint.Style.FILL);
            this.backgroundPaint.setColor(backgroundColor);
        }
    }

    private void endScrollbarDrag() {
        mScrollbarDragging = false;
        resetScrollbarMarkFeedback();
        requestParentDisallowIntercept(false);
        animatePromptLabelVisibility(0f);
        updateScrollbarMarks();
        updateScrollbarThumbView();
        invalidate();
    }

    private void beginScrollbarDrag(float fingerY) {
        cancelPendingWorkerScroll();
        stopFlingAndClear();
        resetOverdrag();
        requestParentDisallowIntercept(true);
        this.mScrollbarDragging = true;
        this.mScrollbarDragCenterY = fingerY;
        refreshNewestPromptLabel();
        resetScrollbarMarkFeedback();
        animatePromptLabelVisibility(1f);
        updateScrollbarMarks();
        updateScrollbarThumbView();
        updatePromptLabelEmphasis(mPromptLabelVisibility > 0f);
        invalidate();
    }

    /** Fades the prompt labels in when a drag starts and back out to full transparency when it ends. */
    private void animatePromptLabelVisibility(float target) {
        cancelAnimator(mPromptLabelFadeAnimator);
        mPromptLabelFadeAnimator = null;
        if (mPromptLabelVisibility == target) {
            return;
        }
        ValueAnimator animator = ValueAnimator.ofFloat(mPromptLabelVisibility, target);
        animator.setDuration(PROMPT_LABEL_FADE_DURATION_MS);
        animator.addUpdateListener(animation -> {
            mPromptLabelVisibility = (float) animation.getAnimatedValue();
            invalidate();
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (mPromptLabelFadeAnimator == animation) {
                    mPromptLabelFadeAnimator = null;
                    if (target <= 0f) {
                        resetPromptLabelEmphasis();
                    }
                }
            }
        });
        mPromptLabelFadeAnimator = animator;
        animator.start();
    }

    private boolean handleMouseTouch(MotionEvent event, int action) {
        if (event.isButtonPressed(2)) {
            if (action == 0) {
                showContextMenu();
                return true;
            }
            return true;
        }
        if (event.isButtonPressed(4)) {
            pastePrimaryClipboard();
            return false;
        }
        if (this.mEmulator.isMouseTrackingActive()) {
            switch (action) {
                case 0:
                case 1:
                    sendMouseEventCode(event, 0, action == 0);
                    return false;
                case 2:
                    sendMouseEventCode(event, 32, true);
                    return false;
                default:
                    return false;
            }
        }
        return false;
    }

    private void pastePrimaryClipboard() {
        ClipData clipData;
        ClipData.Item clipItem;
        ClipboardManager clipboardManager = (ClipboardManager) getContext().getSystemService("clipboard");
        if (clipboardManager == null || (clipData = clipboardManager.getPrimaryClip()) == null || (clipItem = clipData.getItemAt(0)) == null) {
            return;
        }
        CharSequence text = clipItem.coerceToText(getContext());
        if (!TextUtils.isEmpty(text)) {
            this.mEmulator.paste(text.toString());
        }
    }

    @Override
    public boolean onKeyPreIme(int keyCode, KeyEvent event) {
        if (keyCode == 4) {
            cancelRequestAutoFill();
            if (isSelectingText()) {
                stopTextSelectionMode();
                return true;
            }
            if (this.mClient.shouldBackButtonBeMappedToEscape()) {
                switch (event.getAction()) {
                    case 0:
                        return onKeyDown(keyCode, event);
                    case 1:
                        return onKeyUp(keyCode, event);
                }
            }
        } else if (this.mClient.shouldUseCtrlSpaceWorkaround() && keyCode == 62 && event.isCtrlPressed()) {
            return onKeyDown(keyCode, event);
        }
        return super.onKeyPreIme(keyCode, event);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (this.mEmulator == null) {
            return true;
        }
        notifyUserInteraction();
        if (isSelectingText()) {
            stopTextSelectionMode();
        }
        if (this.mClient.onKeyDown(keyCode, event, this.mTermSession)) {
            invalidate();
            return true;
        }
        if (event.isSystem() && (!this.mClient.shouldBackButtonBeMappedToEscape() || keyCode != 4)) {
            return super.onKeyDown(keyCode, event);
        }
        if (event.getAction() == 2 && keyCode == 0) {
            this.mTermSession.write(event.getCharacters());
            return true;
        }
        if (keyCode == 204) {
            return super.onKeyDown(keyCode, event);
        }
        int action = event.getRepeatCount() > 0
                ? TerminalInputItem.ACTION_REPEAT
                : TerminalInputItem.ACTION_PRESS;
        return handleKeyDownCharacter(keyCode, event, action);
    }

    private boolean handleKeyDownCharacter(int keyCode, KeyEvent event, int action) {
        int metaState = event.getMetaState();
        boolean controlDown = event.isCtrlPressed() || this.mClient.readControlKey();
        boolean leftAltDown = (metaState & 16) != 0 || this.mClient.readAltKey();
        boolean shiftDown = event.isShiftPressed() || this.mClient.readShiftKey();
        return sendKeyEventCharacter(keyCode, event, controlDown, leftAltDown, shiftDown, action);
    }

    private boolean sendKeyEventCharacter(int keyCode, KeyEvent event, boolean controlDown,
                                          boolean leftAltDown, boolean shiftDown, int action) {
        int keyMod = buildKeyMod(event, controlDown, leftAltDown, shiftDown);
        if (!event.isFunctionPressed() && handleKeyCode(keyCode, keyMod, action)) {
            return true;
        }
        boolean fnDown = this.mClient.readFnKey();
        int effectiveMetaState = buildEffectiveMetaState(event, shiftDown, fnDown);
        int result = event.getUnicodeChar(effectiveMetaState);
        if (result == 0) {
            return false;
        }
        int oldCombiningAccent = this.mCombiningAccent;
        if ((result & Integer.MIN_VALUE) != 0) {
            if (this.mCombiningAccent != 0) {
                inputCodePoint(event.getDeviceId(), this.mCombiningAccent, controlDown, leftAltDown, shiftDown, fnDown);
            }
            this.mCombiningAccent = result & Integer.MAX_VALUE;
        } else {
            if (this.mCombiningAccent != 0) {
                int combinedChar = KeyCharacterMap.getDeadChar(this.mCombiningAccent, result);
                if (combinedChar > 0) {
                    result = combinedChar;
                }
                this.mCombiningAccent = 0;
            }
            int unshifted = event.getUnicodeChar(0);
            if (unshifted == 0) {
                unshifted = result;
            }
            inputCodePoint(event.getDeviceId(), result, controlDown, leftAltDown, shiftDown, fnDown,
                    keyCode, keyMod, action, unshifted);
        }
        if (this.mCombiningAccent != oldCombiningAccent) {
            invalidate();
            return true;
        }
        return true;
    }

    private static int buildKeyMod(KeyEvent event, boolean controlDown, boolean leftAltDown, boolean shiftDown) {
        int keyMod = 0;
        if (controlDown) {
            keyMod = 0 | 1073741824;
        }
        if (event.isAltPressed() || leftAltDown) {
            keyMod |= Integer.MIN_VALUE;
        }
        if (shiftDown) {
            keyMod |= 536870912;
        }
        if (event.isNumLockOn()) {
            keyMod |= 268435456;
        }
        return keyMod;
    }

    private static int buildEffectiveMetaState(KeyEvent event, boolean shiftDown, boolean fnDown) {
        int bitsToClear = 28672;
        boolean rightAltDownFromEvent = (event.getMetaState() & 32) != 0;
        if (!rightAltDownFromEvent) {
            bitsToClear = 28672 | 18;
        }
        int effectiveMetaState = event.getMetaState() & (bitsToClear ^ (-1));
        if (shiftDown) {
            effectiveMetaState |= 65;
        }
        if (fnDown) {
            effectiveMetaState |= 8;
        }
        return effectiveMetaState;
    }

    public void inputCodePoint(int eventSource, int codePoint, boolean controlDownFromEvent, boolean leftAltDownFromEvent, boolean shiftDownFromEvent, boolean fnDownFromEvent) {
        inputCodePoint(eventSource, codePoint, controlDownFromEvent, leftAltDownFromEvent,
                shiftDownFromEvent, fnDownFromEvent, 0, 0, TerminalInputItem.ACTION_PRESS, 0);
    }

    private void inputCodePoint(int eventSource, int codePoint, boolean controlDownFromEvent,
                                boolean leftAltDownFromEvent, boolean shiftDownFromEvent,
                                boolean fnDownFromEvent, int keyCode, int keyMod, int action,
                                int unshiftedCodepoint) {
        String str;
        if (this.mTermSession == null) {
            return;
        }
        notifyUserInteraction();
        showCursorForInput();
        boolean controlDown = controlDownFromEvent || this.mClient.readControlKey();
        boolean altDown = leftAltDownFromEvent || this.mClient.readAltKey();
        boolean shiftDown = shiftDownFromEvent || this.mClient.readShiftKey();
        boolean fnDown = fnDownFromEvent || this.mClient.readFnKey();
        if (this.mClient.onCodePoint(codePoint, controlDown, altDown, shiftDown, fnDown, this.mTermSession)) {
            return;
        }
        if (keyCode != 0 && this.mTermSession.isKittyKeyboardExplicit()
                && this.mTermSession.getKittyKeyboardFlags() != 0) {
            String keyText = null;
            if (codePoint >= 0 && !controlDown && !altDown && !Character.isISOControl(codePoint)) {
                keyText = new String(Character.toChars(codePoint));
            }
            boolean sent = this.mTermSession.sendInputSequence(Collections.singletonList(
                    TerminalInputItem.key(keyCode, keyMod, action, unshiftedCodepoint, keyText)));
            if (sent) {
                mKittyPressedKeys.add(keyCode);
                return;
            }
        }
        if (controlDown) {
            codePoint = mapControlCodePoint(codePoint);
        }
        if (codePoint <= -1) {
            return;
        }
        if (eventSource > 0) {
            codePoint = normalizeKeyboardCodePoint(codePoint);
        }
        if (altDown) {
            str = "\u001b" + new String(Character.toChars(codePoint));
        } else {
            str = new String(Character.toChars(codePoint));
        }
        String text = str;
        if (!this.mTermSession.sendInputSequence(Collections.singletonList(TerminalInputItem.text(text)))) {
            this.mTermSession.writeCodePoint(altDown, codePoint);
        }
    }

    private static int normalizeKeyboardCodePoint(int codePoint) {
        switch (codePoint) {
            case 710:
                return 94;
            case 715:
                return 96;
            case 732:
                return 126;
            default:
                return codePoint;
        }
    }

    private static int mapControlCodePoint(int codePoint) {
        if (codePoint >= 97 && codePoint <= 122) {
            return (codePoint - 97) + 1;
        }
        if (codePoint >= 65 && codePoint <= 90) {
            return (codePoint - 65) + 1;
        }
        return mapControlSymbol(codePoint);
    }

    private static int mapControlSymbol(int codePoint) {
        if (codePoint == 32 || codePoint == 50) {
            return 0;
        }
        if (codePoint == 47) {
            return 31;
        }
        if (codePoint >= 51 && codePoint <= 55) {
            return codePoint - 24;
        }
        if (codePoint >= 91 && codePoint <= 95) {
            return codePoint - 64;
        }
        if (codePoint == 56) {
            return 127;
        }
        return codePoint;
    }

    /** Ensure cursor is shown when a key is pressed down like long hold on (arrow) keys. */
    private void showCursorForInput() {
        if (mEmulator != null) {
            mEmulator.setCursorBlinkState(true);
        }
    }

    public boolean handleKeyCode(int keyCode, int keyMod) {
        return handleKeyCode(keyCode, keyMod, TerminalInputItem.ACTION_PRESS);
    }

    public boolean handleKeyCode(int keyCode, int keyMod, int action) {
        return handleKeyCode(keyCode, keyMod, action, false);
    }

    /**
     * Sends one key code. {@code syntheticTap} is used by the long-press arrow gesture: it has
     * no matching physical key-up, so a Kitty press is paired with an immediate release instead
     * of being remembered in {@link #mKittyPressedKeys}.
     */
    private boolean handleKeyCode(int keyCode, int keyMod, int action, boolean syntheticTap) {
        if (this.mEmulator != null) {
            this.mEmulator.setCursorBlinkState(true);
        }
        if (handleKeyCodeAction(keyCode, keyMod)) {
            return true;
        }
        TerminalEmulator term = this.mTermSession.getEmulator();
        String code = KeyHandler.getCode(keyCode, keyMod, term.isCursorKeysApplicationMode(), term.isKeypadApplicationMode(), this.mTermSession.getKittyKeyboardFlags());
        if (code == null) {
            return false;
        }
        // Ctrl+Space is encoded by KeyHandler as NUL; the native Kitty encoder still needs the
        // unshifted codepoint to produce the right key code.
        int unshifted = keyCode == KeyEvent.KEYCODE_SPACE ? ' ' : 0;
        if (!this.mTermSession.sendInputSequence(Collections.singletonList(
                TerminalInputItem.key(keyCode, keyMod, action, unshifted, null)))) {
            this.mTermSession.write(code);
            return true;
        }
        if (this.mTermSession.isKittyKeyboardExplicit()
                && this.mTermSession.getKittyKeyboardFlags() != 0) {
            if (syntheticTap) {
                int kittyFlags = this.mTermSession.getKittyKeyboardFlags();
                if (reportsKeyRelease(keyCode, kittyFlags)) {
                    this.mTermSession.sendInputSequence(Collections.singletonList(
                            TerminalInputItem.key(keyCode, keyMod, TerminalInputItem.ACTION_RELEASE,
                                    unshifted, null)));
                }
            } else {
                mKittyPressedKeys.add(keyCode);
            }
        }
        return true;
    }

    public boolean handleKeyCodeAction(int keyCode, int keyMod) {
        boolean shiftDown = (keyMod & 536870912) != 0;
        switch (keyCode) {
            case 92:
            case 93:
                if (shiftDown) {
                    long time = SystemClock.uptimeMillis();
                    MotionEvent motionEvent = MotionEvent.obtain(time, time, 0, 0.0f, 0.0f, 0);
                    doScroll(motionEvent, keyCode == 92 ? -this.mEmulator.mRows : this.mEmulator.mRows);
                    motionEvent.recycle();
                    return true;
                }
                return false;
            default:
                return false;
        }
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (this.mEmulator == null && keyCode != 4) {
            return true;
        }
        boolean kittyPressed = mKittyPressedKeys.remove(keyCode);
        if (this.mClient.onKeyUp(keyCode, event)) {
            invalidate();
            return true;
        }
        if (event.isSystem()) {
            return super.onKeyUp(keyCode, event);
        }
        if (this.mTermSession != null && kittyPressed
                && this.mTermSession.isKittyKeyboardExplicit()) {
            int kittyFlags = this.mTermSession.getKittyKeyboardFlags();
            if (reportsKeyRelease(keyCode, kittyFlags)) {
                boolean controlDown = event.isCtrlPressed() || this.mClient.readControlKey();
                boolean leftAltDown = (event.getMetaState() & 16) != 0 || this.mClient.readAltKey();
                boolean shiftDown = event.isShiftPressed() || this.mClient.readShiftKey();
                int keyMod = buildKeyMod(event, controlDown, leftAltDown, shiftDown);
                int unshifted = event.getUnicodeChar(0);
                this.mTermSession.sendInputSequence(Collections.singletonList(
                        TerminalInputItem.key(keyCode, keyMod, TerminalInputItem.ACTION_RELEASE,
                                unshifted, null)));
            }
        }
        return true;
    }

    /**
     * Kitty only reports releases when event types are enabled, and keeps Enter, Tab and
     * Backspace out of release reporting until "report all keys as escape" is set.
     */
    private static boolean reportsKeyRelease(int keyCode, int kittyFlags) {
        if ((kittyFlags & KeyHandler.KITTY_KEYBOARD_FLAG_REPORT_EVENT_TYPES) == 0) {
            return false;
        }
        if ((kittyFlags & KeyHandler.KITTY_KEYBOARD_FLAG_REPORT_ALL_KEYS_AS_ESCAPE) != 0) {
            return true;
        }
        return keyCode != KeyEvent.KEYCODE_ENTER
                && keyCode != KeyEvent.KEYCODE_DPAD_CENTER
                && keyCode != KeyEvent.KEYCODE_TAB
                && keyCode != KeyEvent.KEYCODE_DEL;
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        if (changed) {
            refreshScrollToBottomButtonPosition();
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        updateSize();
        updateScrollbarThumbView();
        updateScrollbarMarks();
    }

    public void reassertSessionSize() {
        if (this.mTermSession == null || !this.mSizeAuthority || getWidth() == 0 || getHeight() == 0 || this.mRenderer == null || this.mRenderer.mFontWidth <= 0.0f || this.mRenderer.mFontLineSpacing <= 0) {
            return;
        }
        // Reasserting on every landing only needs to touch the overlay when the geometry really
        // changed: an unchanged page would otherwise rebuild its scrollbar thumb/marks
        // synchronously before the pager draws the settled frame.
        if (!updateSizeInternal(false)) {
            return;
        }
        updateScrollbarThumbView();
        updateScrollbarMarks();
    }

    public void updateSize() {
        updateSizeInternal(true);
    }

    /**
     * @param refreshMarks refresh the prompt-mark overlay even when the grid did not change;
     *                     public {@link #updateSize()} keeps its unconditional refresh.
     * @return true when the session's requested grid or this view's grid geometry changed.
     */
    private boolean updateSizeInternal(boolean refreshMarks) {
        int viewWidth = getWidth();
        int viewHeight = getHeight();
        if (!canUpdateSize(viewWidth, viewHeight)) {
            return false;
        }
        RasterMetrics metrics = resolveRasterMetrics();
        if (!hasUsableMetrics(metrics)) {
            return false;
        }
        int newColumns = TerminalGridGeometry.columnsForWidth(viewWidth, metrics.fontWidth);
        int newRows = TerminalGridGeometry.rowsForHeight(viewHeight, metrics.lineSpacing, metrics.lineSpacingAndAscent);
        // mEmulator.mColumns/mRows describe the published frame, not the pty request. The view may
        // already have asked the session for this grid while the worker is still producing it, so
        // compare against the session's requested size here.
        final int previousTopRow = this.mTopRow;
        boolean sizeClaimsChanged = this.mEmulator == null
            || (this.mSizeAuthority && !this.mTermSession.hasSize(newColumns, newRows, metrics.cellWidthPx, metrics.lineSpacing));
        if (sizeClaimsChanged) {
            applyEmulatorSizeChange(newColumns, newRows, metrics, previousTopRow);
        }
        int layoutColumns = this.mEmulator != null ? this.mEmulator.mColumns : newColumns;
        int layoutRows = this.mEmulator != null ? this.mEmulator.mRows : newRows;
        int gridChanges = applyGridGeometry(viewWidth, viewHeight, layoutColumns, layoutRows, metrics.fontWidth, metrics.lineSpacing);
        this.mLayoutColumns = layoutColumns;
        this.mLayoutRows = layoutRows;
        final boolean changed = sizeClaimsChanged || gridChanges != 0;
        if (changed) {
            invalidate();
        }
        if (refreshMarks) {
            updateScrollbarMarks();
        }
        return changed;
    }

    private boolean canUpdateSize(int viewWidth, int viewHeight) {
        return (viewWidth == 0 || viewHeight == 0 || this.mTermSession == null) ? false : true;
    }

    private static boolean hasUsableMetrics(RasterMetrics metrics) {
        return metrics.fontWidth > 0f && metrics.lineSpacing > 0;
    }

    private RasterMetrics resolveRasterMetrics() {
        TerminalMetrics metrics = this.mRenderer.getMetrics();
        if (metrics != null) {
            return new RasterMetrics(metrics.fontWidthPx, metrics.lineSpacingPx, metrics.lineSpacingAndAscentPx, metrics.cellWidthPx());
        }
        return new RasterMetrics(this.mRenderer.getFontWidth(), this.mRenderer.getFontLineSpacing(), this.mRenderer.mFontLineSpacingAndAscent, (int) this.mRenderer.getFontWidth());
    }

    private void applyEmulatorSizeChange(int newColumns, int newRows, RasterMetrics metrics, int previousTopRow) {
        stopFlingAndClear();
        // updateSize() is idempotent for an already-requested grid, so this never re-sends the
        // same pty resize while the worker is still publishing the frame for it.
        this.mTermSession.updateSize(newColumns, newRows, metrics.cellWidthPx, metrics.lineSpacing);
        this.mEmulator = this.mTermSession.getEmulator();
        if (this.mEmulator == null) {
            // The session is closing or its backend could not be initialized; there is no
            // published frame to measure or scroll.
            return;
        }
        this.mClient.onEmulatorSet(this);
        if (this.mTerminalCursorBlinkerRunnable != null) {
            this.mTerminalCursorBlinkerRunnable.setEmulator(this.mEmulator);
        }
        int liveRows = this.mEmulator.getScreen().getActiveTranscriptRows();
        this.mTopRow = Math.max(-liveRows, Math.min(0, previousTopRow));
        consumePendingScrollRestore();
        scrollTo(0, 0);
    }

    private int applyGridGeometry(int viewWidth, int viewHeight, int layoutColumns, int layoutRows, float fontWidth, int fontLineSpacing) {
        TerminalGridGeometry.FillGeometry fillGeometryFill;
        float fRound;
        if (this.mStretchGlyphGrid) {
            fillGeometryFill = TerminalGridGeometry.fill(viewWidth, viewHeight, layoutColumns, layoutRows, fontWidth, fontLineSpacing);
        } else {
            fillGeometryFill = null;
        }
        TerminalGridGeometry.FillGeometry fill = fillGeometryFill;
        boolean stretching = fill != null;
        float newVisualCellWidth = stretching ? fill.cellWidth : fontWidth;
        float newVisualRowHeight = stretching ? fill.rowHeight : fontLineSpacing;
        float newGridScaleX = stretching ? fill.scaleX : 1.0f;
        float newGridScaleY = stretching ? fill.scaleY : 1.0f;
        if (stretching) {
            fRound = 0.0f;
        } else {
            fRound = Math.round(Math.max(0.0f, (viewWidth - (layoutColumns * fontWidth)) / 2.0f));
        }
        float newGridOffsetX = fRound;
        boolean modeChanged = stretching != this.mUseVisualGrid;
        boolean scaleChanged = gridScaleChanged(newVisualCellWidth, newVisualRowHeight, newGridScaleX, newGridScaleY);
        boolean gridOffsetChanged = gridOffsetChanged(newGridOffsetX, 0.0f);
        this.mUseVisualGrid = stretching;
        this.mVisualCellWidth = newVisualCellWidth;
        this.mVisualRowHeight = newVisualRowHeight;
        this.mGridScaleX = newGridScaleX;
        this.mGridScaleY = newGridScaleY;
        this.mGridOffsetX = newGridOffsetX;
        this.mGridOffsetY = 0.0f;
        resetMotionForGeometryChange(scaleChanged, modeChanged);
        return gridChangeFlags(modeChanged, scaleChanged, gridOffsetChanged);
    }

    private boolean gridScaleChanged(float cellWidth, float rowHeight, float scaleX, float scaleY) {
        return (cellWidth == this.mVisualCellWidth && rowHeight == this.mVisualRowHeight && scaleX == this.mGridScaleX && scaleY == this.mGridScaleY) ? false : true;
    }

    private boolean gridOffsetChanged(float offsetX, float offsetY) {
        return (offsetX == this.mGridOffsetX && offsetY == this.mGridOffsetY) ? false : true;
    }

    private void resetMotionForGeometryChange(boolean scaleChanged, boolean modeChanged) {
        if (!scaleChanged && !modeChanged) {
            return;
        }
        cancelPendingWorkerScroll();
        stopFlingAndClear();
        if (this.mOverdragRawPx != 0.0f || this.mOverdragPx != 0) {
            resetOverdrag();
        }
    }

    private static int gridChangeFlags(boolean modeChanged, boolean scaleChanged, boolean offsetChanged) {
        return (modeChanged ? 1 : 0) | (scaleChanged ? 2 : 0) | (offsetChanged ? 4 : 0);
    }

    private static final class RasterMetrics {
        final float fontWidth;
        final int lineSpacing;
        final int lineSpacingAndAscent;
        final int cellWidthPx;

        RasterMetrics(float fontWidth, int lineSpacing, int lineSpacingAndAscent, int cellWidthPx) {
            this.fontWidth = fontWidth;
            this.lineSpacing = lineSpacing;
            this.lineSpacingAndAscent = lineSpacingAndAscent;
            this.cellWidthPx = cellWidthPx;
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (this.mEmulator == null) {
            int placeholderBg = TerminalColors.COLOR_SCHEME.mDefaultColors[257];
            int alpha = Math.round((255.0f * (100 - this.mBackgroundTransparencyPercent)) / 100.0f);
            canvas.drawColor(alpha >= 255 ? placeholderBg : (placeholderBg & 16777215) | (alpha << 24), PorterDuff.Mode.SRC);
            return;
        }
        boolean hasClip = canvas.getClipBounds(this.mClipBounds);
        boolean isFullClip = isFullRepaintOrNoClip(hasClip);
        if (isClippedFullWidthDamage(isFullClip)) {
            this.mPixelsValid = false;
        }
        this.mPendingFullWidthDamage = false;
        Rect dirtyRect = dirtyRectFor(isFullClip);
        boolean needUncoveredRecovery = needsUncoveredRecovery(isFullClip);
        int minTopRow = -this.mEmulator.getScreen().getActiveTranscriptRows();
        if (this.mTopRow < minTopRow) {
            reanchorTopRow(minTopRow);
        }
        if (mWorkerScrollRequests.isEmpty()) {
            this.mEmulator.ensureViewportTopRow(this.mTopRow);
        }
        int publishedTopRow = this.mEmulator.getPublishedTopRow();
        boolean viewportPending = !this.mEmulator.hasCurrentPublishedViewport(this.mTopRow);
        int renderTopRow = this.mTopRow;
        if (viewportPending) {
            if (publishedTopRow == Integer.MIN_VALUE) {
                return;
            }
            renderTopRow = publishedTopRow;
            dirtyRect = null;
        }
        float naturalXOffset = this.mGridOffsetX / this.mGridScaleX;
        float naturalYOffset = (glyphYOffset() / this.mGridScaleY) - this.mRenderer.mFontLineSpacingAndAscent;
        int naturalViewWidth = this.mGridScaleX == 1.0f ? getWidth() : (int) Math.ceil(getWidth() / this.mGridScaleX);
        ScreenSnapshot imageSnapshot = this.mEmulator.getPublishedSnapshot();
        final TerminalImageCache imageCache = mImageCache;
        if (imageCache != null) {
            imageCache.update(imageSnapshot);
        }
        KittyImageLayer imageLayer = null;
        if (imageCache != null && imageSnapshot != null
                && imageSnapshot.getImageCount() > 0) {
            mKittyImageLayer.bind(imageSnapshot, imageCache.bitmapProvider());
            imageLayer = mKittyImageLayer;
        }
        try {
            this.mRenderer.renderForTerminalView(this.mEmulator, canvas, renderTopRow, naturalXOffset, naturalYOffset, naturalViewWidth, dirtyRect, this.mPixelsValid, true, this.mGridScaleX, this.mGridScaleY, this.mUseVisualGrid, imageLayer, true, shouldUseHeavyRendererCachesForFrame());
        } finally {
            if (imageLayer != null) {
                mKittyImageLayer.unbind();
            }
        }
        drawOsc8Underlines(canvas, renderTopRow, dirtyRect);
        if (isFullClip) {
            this.mPixelsValid = true;
            this.mUncoveredRecoveryClip.setEmpty();
            this.mEmulator.getScreen().clearDirtyState();
        }
        if (dirtyRect == null) {
            renderTextSelection();
        }
        drawScrollbar(canvas);
        drawTerminalProgress(canvas);
        drawScrollbarPromptLabels(canvas);
        if (needUncoveredRecovery) {
            requestUncoveredRegion(this.mClipBounds);
        }
    }

    private boolean isFullRepaintOrNoClip(boolean hasClip) {
        return !hasClip || isFullRepaint(mClipBounds);
    }

    private boolean isClippedFullWidthDamage(boolean isFullClip) {
        return TerminalRenderer.fullWidthDamageWasClipped(isFullClip, mPendingFullWidthDamage,
                mClipBounds.left, mClipBounds.right, getWidth());
    }

    private Rect dirtyRectFor(boolean isFullClip) {
        if (isFullClip || !this.mPixelsValid) {
            return null;
        }
        return this.mClipBounds;
    }

    private boolean needsUncoveredRecovery(boolean isFullClip) {
        return (isFullClip || this.mPixelsValid) ? false : true;
    }

    private void requestUncoveredRegion(Rect clip) {
        if (this.mUncoveredRecoveryClip.equals(clip)) {
            return;
        }
        this.mUncoveredRecoveryClip.set(clip);
        int width = getWidth();
        int height = getHeight();
        if (clip.left > 0) {
            invalidate(0, 0, Math.min(clip.left, width), height);
        }
        if (clip.top > 0) {
            invalidate(0, 0, width, Math.min(clip.top, height));
        }
        if (clip.right < width) {
            invalidate(Math.max(clip.right, 0), 0, width, height);
        }
        if (clip.bottom < height) {
            invalidate(0, Math.max(clip.bottom, 0), width, height);
        }
    }

    private boolean isFullRepaint(Rect clip) {
        return clip.left <= 0 && clip.top <= 0 && clip.right >= getWidth() && clip.bottom >= getHeight();
    }

    /**
     * Push pre-computed scrollbar thumb colours (already alpha-blended against the appropriate
     * dark/light base) from the settings/app layer. Called once when the alpha preference changes
     * or the colour scheme is applied — the colour is computed ONE time, not on every frame.
     */
    public void setScrollbarColors(int inactiveColor, int activeColor) {
        mScrollbarInactiveColor = inactiveColor;
        mScrollbarActiveColor = activeColor;
        mScrollbarColorsSet = true;
        // The fill alpha also drives the shadow outline, so the capsule and shadow both change.
        mScrollbarThumbDrawable.coloursChanged();
        updateScrollToBottomButtonAppearance();
        updateScrollbarThumbView();
        updateScrollbarMarks();
        // The thumb View invalidates itself; only the fallback canvas needs a full repaint.
        if (mScrollbarThumbView == null) {
            invalidate();
        }
    }

    public void setScrollbarThumbView(@Nullable View scrollbarThumbView) {
        if (this.mScrollbarThumbView == scrollbarThumbView) {
            return;
        }
        if (this.mScrollbarThumbView != null) {
            this.mScrollbarThumbView.setVisibility(4);
        }
        this.mScrollbarThumbView = scrollbarThumbView;
        if (scrollbarThumbView != null) {
            this.mScrollbarThumbDrawable.coloursChanged();
            scrollbarThumbView.setBackground(this.mScrollbarThumbDrawable);
            scrollbarThumbView.setClickable(false);
            scrollbarThumbView.setFocusable(false);
            scrollbarThumbView.setImportantForAccessibility(2);
        }
        clearThumbExtent();
        updateScrollbarThumbView();
        invalidate();
    }

    /** Returns the thumb View, or null when the thumb is canvas-drawn. */
    @Nullable
    public View getScrollbarThumbView() {
        return mScrollbarThumbView;
    }

    /** Returns the scroll-to-bottom button View, or null before the pager binds this page. */
    @Nullable
    public View getScrollToBottomButtonView() {
        return mScrollToBottomButton;
    }

    /**
     * Attach the scrollbar's scroll-to-bottom button. The button is a sibling View so it can
     * share the thumb's elevation shadow; this view owns its position, visibility and tap.
     */
    public void setScrollToBottomButtonView(@Nullable View scrollToBottomButton) {
        if (mScrollToBottomButton == scrollToBottomButton) {
            return;
        }
        cancelScrollToBottomButtonFadeAnimator();
        if (mScrollToBottomButton != null) {
            mScrollToBottomButton.setOnClickListener(null);
            mScrollToBottomButton.setVisibility(View.INVISIBLE);
            mScrollToBottomButton.setAlpha(0f);
            mScrollToBottomButton.setClickable(false);
        }
        mScrollToBottomButtonShown = false;
        mScrollToBottomButton = scrollToBottomButton;
        mScrollToBottomButtonBackground = null;
        if (scrollToBottomButton != null) {
            applyScrollToBottomButtonLayoutParams(scrollToBottomButton);
            GradientDrawable capsule = new GradientDrawable();
            capsule.setShape(GradientDrawable.RECTANGLE);
            mScrollToBottomButtonBackground = capsule;
            scrollToBottomButton.setBackground(capsule);
            scrollToBottomButton.setVisibility(View.INVISIBLE);
            scrollToBottomButton.setAlpha(0f);
            scrollToBottomButton.setFocusable(false);
            scrollToBottomButton.setOnClickListener(v -> scrollToBottom());
            scrollToBottomButton.setClickable(false);
            updateScrollToBottomButtonAppearance();
        }
        updateScrollToBottomButton();
    }

    /**
     * Anchor the scroll-to-bottom button's vertical centre to {@code anchorView}, so it stays on
     * the same horizontal line as the input-panel toggle while that control moves.
     */
    public void setScrollToBottomAnchorView(@Nullable View anchorView) {
        if (mScrollToBottomAnchorView == anchorView) {
            return;
        }
        if (mScrollToBottomAnchorView != null) {
            mScrollToBottomAnchorView.removeOnLayoutChangeListener(
                    mScrollToBottomAnchorLayoutListener);
        }
        mScrollToBottomAnchorView = anchorView;
        if (anchorView != null && isAttachedToWindow()) {
            anchorView.addOnLayoutChangeListener(mScrollToBottomAnchorLayoutListener);
        }
        updateScrollToBottomButtonPosition();
    }

    /** Re-align the scroll-to-bottom button after its anchor moved (for example a tab-panel lift). */
    public void refreshScrollToBottomButtonPosition() {
        View button = mScrollToBottomButton;
        if (button != null && button.getVisibility() == View.VISIBLE) {
            updateScrollToBottomButtonPosition();
        }
    }

    private void applyScrollToBottomButtonLayoutParams(@NonNull View button) {
        int width = Math.max(0, mScrollbarWidth - 4);
        int height = Math.max(0, Math.round(dpToPx(SCROLL_TO_BOTTOM_BUTTON_HEIGHT_DP, mDensity)));
        ViewGroup.LayoutParams params = button.getLayoutParams();
        if (params == null) {
            button.setLayoutParams(new ViewGroup.LayoutParams(width, height));
        } else if (params.width != width || params.height != height) {
            params.width = width;
            params.height = height;
            button.setLayoutParams(params);
        }
    }

    private void updateScrollToBottomButtonAppearance() {
        View button = mScrollToBottomButton;
        GradientDrawable background = mScrollToBottomButtonBackground;
        if (button == null || background == null) {
            return;
        }
        float width = Math.max(0, mScrollbarWidth - 4);
        background.setCornerRadius(width / 2f);
        int fill = mScrollbarColorsSet ? mScrollbarInactiveColor : fallbackScrollbarColor(13);
        int stroke = mScrollbarColorsSet ? mScrollbarActiveColor : fallbackScrollbarColor(31);
        int strokePx = Math.max(1, Math.round(mScrollbarThumbStrokePaint.getStrokeWidth()));
        background.setColor(fill);
        background.setStroke(strokePx, stroke);
        button.invalidateOutline();
    }

    private void updateScrollToBottomButtonPosition() {
        View button = mScrollToBottomButton;
        if (button == null || !(button.getParent() instanceof View)
                || button.getParent() != getParent()) {
            return;
        }
        View parent = (View) button.getParent();
        if (parent.getWidth() <= 0 || parent.getHeight() <= 0) {
            return;
        }
        // Same horizontal placement as the resting thumb: right inset of the scrollbar track.
        float x = getX() + getWidth() - mScrollbarWidth + 2f;
        float centerY = computeScrollToBottomButtonCenterYInParent(parent);
        int buttonHeight = Math.max(0, Math.round(dpToPx(SCROLL_TO_BOTTOM_BUTTON_HEIGHT_DP, mDensity)));
        float y = centerY - buttonHeight / 2f;
        if (button.getX() != x) {
            button.setX(x);
        }
        if (button.getY() != y) {
            button.setY(y);
        }
    }

    /** Centre Y of the scroll-to-bottom button in its parent's coordinates. */
    private float computeScrollToBottomButtonCenterYInParent(@NonNull View parent) {
        View anchor = mScrollToBottomAnchorView;
        if (anchor != null && anchor.getVisibility() != View.GONE
                && anchor.getHeight() > 0 && parent.isAttachedToWindow()) {
            anchor.getLocationInWindow(mScrollToBottomLocation);
            parent.getLocationInWindow(mScrollToBottomParentLocation);
            return mScrollToBottomLocation[1] + anchor.getHeight() / 2f
                    - mScrollToBottomParentLocation[1];
        }
        float centerY = parent.getHeight()
                - dpToPx(SCROLL_TO_BOTTOM_ANCHOR_CENTER_DP, mDensity);
        if (anchor != null) {
            // A GONE toggle keeps its last resting layout slot; still follow the tab-strip
            // lift so the button does not sink under the over-terminal strip.
            centerY += anchor.getTranslationY();
        }
        return centerY;
    }

    /**
     * Bounds, in this view's coordinates, where the scroll-to-bottom button would sit for a
     * scroll position, or false when that position keeps the button hidden. Mirrors the live
     * visibility rule so an overview closing flight can land on a session whose page is not
     * bound yet.
     */
    public boolean computeScrollToBottomButtonBounds(@Nullable TerminalEmulator emulator,
                                                    int topRow, int savedTranscriptRows,
                                                    @NonNull Rect out) {
        out.setEmpty();
        if (emulator == null || getWidth() <= 0 || getHeight() <= 0
                || !(getParent() instanceof View)) {
            return false;
        }
        final View parent = (View) getParent();
        if (parent.getWidth() <= 0 || parent.getHeight() <= 0) {
            return false;
        }
        final RectF thumbRect = new RectF();
        if (!computeScrollbarThumbBounds(emulator, topRow, savedTranscriptRows, thumbRect)) {
            return false;
        }
        final float thumbHeight = thumbRect.height();
        if (!(thumbHeight > 0f && getHeight() - thumbRect.bottom > thumbHeight)) {
            return false;
        }
        final int width = Math.max(0, mScrollbarWidth - 4);
        final int height = Math.max(0, Math.round(dpToPx(SCROLL_TO_BOTTOM_BUTTON_HEIGHT_DP, mDensity)));
        if (width <= 0 || height <= 0) {
            return false;
        }
        final float left = getX() + getWidth() - mScrollbarWidth + 2f - getLeft();
        final float top = computeScrollToBottomButtonCenterYInParent(parent)
                - height / 2f - getTop();
        out.set(Math.round(left), Math.round(top),
                Math.round(left) + width, Math.round(top) + height);
        return !out.isEmpty();
    }

    private void updateScrollToBottomButton() {
        View button = mScrollToBottomButton;
        if (button == null) {
            return;
        }
        boolean show = false;
        if (mEmulator != null && getWidth() > 0 && getHeight() > 0
                && getParent() != null && button.getParent() == getParent()) {
            int range = getScrollbarRange();
            if (range > 0) {
                RectF thumbRect = computeThumbRect();
                float thumbHeight = thumbRect.height();
                float gapBelowThumb = getHeight() - thumbRect.bottom;
                show = thumbHeight > 0f && gapBelowThumb > thumbHeight;
            }
        }
        setScrollToBottomButtonShown(show);
    }

    private void setScrollToBottomButtonShown(boolean show) {
        if (mScrollToBottomButtonShown == show) {
            return;
        }
        mScrollToBottomButtonShown = show;
        View button = mScrollToBottomButton;
        if (button == null) {
            return;
        }
        cancelScrollToBottomButtonFadeAnimator();
        float start = button.getAlpha();
        float target = show ? 1f : 0f;
        if (show) {
            updateScrollToBottomButtonPosition();
            button.setVisibility(View.VISIBLE);
            button.setClickable(true);
        } else {
            button.setClickable(false);
        }
        if (start == target) {
            button.setAlpha(target);
            if (!show) {
                button.setVisibility(View.INVISIBLE);
            }
            return;
        }
        ValueAnimator animator = ValueAnimator.ofFloat(start, target);
        animator.setDuration(SCROLL_TO_BOTTOM_BUTTON_FADE_DURATION_MS);
        animator.setInterpolator(new DecelerateInterpolator());
        animator.addUpdateListener(animation -> {
            if (mScrollToBottomButtonFadeAnimator == animation) {
                button.setAlpha((float) animation.getAnimatedValue());
            }
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (mScrollToBottomButtonFadeAnimator != animation) {
                    return;
                }
                mScrollToBottomButtonFadeAnimator = null;
                button.setAlpha(target);
                if (!mScrollToBottomButtonShown) {
                    button.setVisibility(View.INVISIBLE);
                }
            }
        });
        mScrollToBottomButtonFadeAnimator = animator;
        animator.start();
    }

    private void cancelScrollToBottomButtonFadeAnimator() {
        ValueAnimator animator = mScrollToBottomButtonFadeAnimator;
        if (animator == null) {
            return;
        }
        mScrollToBottomButtonFadeAnimator = null;
        cancelAnimator(animator);
    }

    /** Returns the prompt-mark overlay, or null before the pager binds this terminal page. */
    @Nullable
    public ScrollbarMarksView getScrollbarMarksView() {
        return mScrollbarMarksView;
    }

    /**
     * Copies the prompt-mark state for {@code session} into {@code target}. The overview
     * transition uses this to build a ghost from the same snapshot, colour and drag emphasis as
     * the live strip without exposing the mark view's internal state.
     */
    public void copyScrollbarMarksTo(@NonNull TerminalSession session,
                                     @NonNull ScrollbarMarksView target) {
        TerminalEmulator emulator = session.getEmulator();
        int markColor = emulator != null
            ? emulator.mColors.mCurrentColors[TextStyle.COLOR_INDEX_FOREGROUND]
            : scrollbarMarksBaseColor();
        target.setMarks(session.getGhosttyPromptMarks(), markColor);
        target.setDragging(mScrollbarDragging);
    }

    /**
     * Attaches the non-interactive overlay that paints OSC 133 prompt marks.
     * The overlay is a sibling of the thumb in the page layout; it deliberately
     * does not live inside this view so mark damage never repaints the grid.
     */
    public void setScrollbarMarksView(@Nullable ScrollbarMarksView scrollbarMarksView) {
        mScrollbarMarksView = scrollbarMarksView;
        updateScrollbarMarks();
    }

    /** Repaint the mark overlay from the last accepted session publication. */
    public void updateScrollbarMarks() {
        ScrollbarMarksView marks = mScrollbarMarksView;
        if (marks == null) {
            return;
        }
        marks.setDragging(mScrollbarDragging);
        if (mTermSession == null) {
            marks.clear();
            return;
        }
        PromptMarksSnapshot snapshot = mTermSession.getGhosttyPromptMarks();
        marks.setMarks(snapshot, scrollbarMarksBaseColor());
    }

    /** Refresh the mark overlay and repaint any prompt labels currently shown during a drag. */
    public void refreshScrollbarMarks() {
        updateScrollbarMarks();
        if (mPromptLabelVisibility > 0f) {
            invalidate();
        }
    }

    /**
     * Prompt marks use the terminal text colour of the active colour scheme. No contrast
     * fallback: the scheme's foreground is what the user sees as text, so the marks follow it.
     */
    private int scrollbarMarksBaseColor() {
        TerminalEmulator emulator = mEmulator;
        if (emulator != null) {
            return emulator.mColors.mCurrentColors[TextStyle.COLOR_INDEX_FOREGROUND];
        }
        return TerminalColors.COLOR_SCHEME.mDefaultColors[TextStyle.COLOR_INDEX_FOREGROUND];
    }

    private void updateScrollbarThumbView() {
        updateScrollToBottomButton();
        View thumb = this.mScrollbarThumbView;
        if (thumb == null) {
            return;
        }
        if (!hasThumbGeometry(thumb)) {
            hideThumb(thumb);
            return;
        }
        RectF thumbRect = computeThumbRect();
        float viewHeight = getHeight();
        int width = Math.round(thumbRect.width());
        if (!hasVisibleThumbSize(width, Math.round(viewHeight), thumbRect)) {
            hideThumb(thumb);
            return;
        }
        // Let the page own the View's height (match_parent). An explicit height equal to the
        // current track was one layout pass behind after the keyboard hid: the drawable was
        // clipped at the old window bottom until something forced a second measure pass.
        applyThumbLayoutParams(thumb, width);
        this.mScrollbarThumbDrawable.setDragging(this.mScrollbarDragging);
        this.mScrollbarThumbDrawable.setShape(
            Math.round(thumbRect.top), Math.round(thumbRect.height()));
        float left = getX() + thumbRect.left;
        float top = getY();
        if (thumb.getX() != left) {
            thumb.setX(left);
        }
        if (thumb.getY() != top) {
            thumb.setY(top);
        }
        showThumb(thumb);
    }

    private boolean hasThumbGeometry(View thumb) {
        return mEmulator != null && getWidth() > 0 && getHeight() > 0
                && getScrollbarRange() > 0 && thumb.getParent() == getParent();
    }

    private static boolean hasVisibleThumbSize(int width, int trackHeight, RectF thumbRect) {
        return width > 0 && trackHeight > 0 && thumbRect.height() > 0f;
    }

    private static void hideThumb(View thumb) {
        if (thumb.getVisibility() != 4) {
            thumb.setVisibility(4);
        }
    }

    private static void showThumb(View thumb) {
        if (thumb.getVisibility() != 0) {
            thumb.setVisibility(0);
        }
    }

    private static void applyThumbLayoutParams(View thumb, int width) {
        ViewGroup.LayoutParams params = thumb.getLayoutParams();
        if (params == null) {
            thumb.setLayoutParams(new ViewGroup.LayoutParams(
                width, ViewGroup.LayoutParams.MATCH_PARENT));
        } else if (params.width != width
            || params.height != ViewGroup.LayoutParams.MATCH_PARENT) {
            params.width = width;
            params.height = ViewGroup.LayoutParams.MATCH_PARENT;
            thumb.setLayoutParams(params);
        }
    }

    private final class ScrollbarThumbDrawable extends GradientDrawable {
        private final Rect mFullBounds;
        private int mShapeTop;
        private int mShapeHeight;
        private boolean mDragging;

        void setDragging(boolean dragging) {
            if (dragging == this.mDragging) {
                return;
            }
            this.mDragging = dragging;
            coloursChanged();
        }

        void coloursChanged() {
            setColor(TerminalView.this.scrollbarThumbFillColor());
            setStroke(this.mDragging ? 0 : Math.max(1, Math.round(TerminalView.this.mScrollbarThumbStrokePaint.getStrokeWidth())), TerminalView.this.scrollbarThumbStrokeColor());
            invalidateOutline();
        }

        void setShape(int topPx, int heightPx) {
            if (topPx == this.mShapeTop && heightPx == this.mShapeHeight) {
                return;
            }
            this.mShapeTop = topPx;
            this.mShapeHeight = heightPx;
            applyShapeBounds();
            invalidateSelf();
            invalidateOutline();
        }

        @Override
        public void setBounds(int left, int top, int right, int bottom) {
            int width = right - left;
            boolean widthChanged = this.mFullBounds.width() != width;
            this.mFullBounds.set(left, top, right, bottom);
            if (widthChanged) {
                setCornerRadius(Math.max(0, width) / 2.0f);
            }
            applyShapeBounds();
            invalidateOutline();
        }

        private void applyShapeBounds() {
            int height = Math.min(this.mShapeHeight, this.mFullBounds.height());
            if (height <= 0) {
                super.setBounds(0, 0, 0, 0);
            } else {
                int top = Math.max(this.mFullBounds.top,
                    Math.min(this.mFullBounds.bottom - height, this.mFullBounds.top + this.mShapeTop));
                super.setBounds(this.mFullBounds.left, top, this.mFullBounds.right, top + height);
            }
        }

        private void invalidateOutline() {
            if (getCallback() instanceof View) {
                ((View) getCallback()).invalidateOutline();
            }
        }

        private ScrollbarThumbDrawable() {
            this.mFullBounds = new Rect();
        }
    }

    /** Whether the finger is on the thumb; cleared by our own ACTION_UP, so read it before that. */
    public boolean isScrollbarDragging() {
        return mScrollbarDragging;
    }

    private void drawScrollbar(Canvas canvas) {
        if (this.mScrollbarThumbView != null) {
            clearThumbExtent();
            return;
        }
        int range = getScrollbarRange();
        if (range <= 0) {
            clearThumbExtent();
            return;
        }
        RectF thumbRect = computeThumbRect();
        if (thumbRect.width() <= 0.0f || thumbRect.height() <= 0.0f) {
            clearThumbExtent();
            return;
        }
        if (canvas.quickReject(thumbRect, Canvas.EdgeType.AA)) {
            return;
        }
        this.mLastThumbTop = (int) Math.floor(thumbRect.top);
        this.mLastThumbBottom = (int) Math.ceil(thumbRect.bottom);
        int color = scrollbarThumbFillColor();
        final Paint paint;
        if (this.mScrollbarDragging) {
            if (!mScrollbarThumbActivePaintColorSet
                    || mScrollbarThumbActivePaintColor != color) {
                this.mScrollbarThumbActivePaint.setColor(color);
                mScrollbarThumbActivePaintColor = color;
                mScrollbarThumbActivePaintColorSet = true;
            }
            paint = this.mScrollbarThumbActivePaint;
        } else {
            if (!mScrollbarThumbPaintColorSet || mScrollbarThumbPaintColor != color) {
                this.mScrollbarThumbPaint.setColor(color);
                mScrollbarThumbPaintColor = color;
                mScrollbarThumbPaintColorSet = true;
            }
            paint = this.mScrollbarThumbPaint;
        }
        float radius = ScrollbarThumbGeometry.cornerRadius(thumbRect.width(), thumbRect.height());
        canvas.drawRoundRect(thumbRect, radius, radius, paint);
        if (!this.mScrollbarDragging) {
            final int strokeColor = scrollbarThumbStrokeColor();
            if (!mScrollbarThumbStrokePaintColorSet
                    || mScrollbarThumbStrokePaintColor != strokeColor) {
                this.mScrollbarThumbStrokePaint.setColor(strokeColor);
                mScrollbarThumbStrokePaintColor = strokeColor;
                mScrollbarThumbStrokePaintColorSet = true;
            }
            canvas.drawRoundRect(thumbRect, radius, radius, this.mScrollbarThumbStrokePaint);
        }
    }

    public int scrollbarThumbFillColor() {
        if (this.mScrollbarColorsSet) {
            return this.mScrollbarDragging ? this.mScrollbarActiveColor : this.mScrollbarInactiveColor;
        }
        return fallbackScrollbarColor(this.mScrollbarDragging ? 31 : 13);
    }

    public int scrollbarThumbStrokeColor() {
        return this.mScrollbarColorsSet ? this.mScrollbarActiveColor : fallbackScrollbarColor(31);
    }

    private int fallbackScrollbarColor(int alpha) {
        final int bg = TerminalColors.COLOR_SCHEME.mDefaultColors[257];
        if (!mFallbackScrollbarBaseColorSet || mFallbackScrollbarBackgroundColor != bg) {
            // The scheme background only changes on a theme/scheme swap. Computing its
            // perceived brightness costs three Math.pow() calls, so keep the derived base
            // colour until the background actually changes.
            mFallbackScrollbarBaseColor =
                TerminalColors.getPerceivedBrightnessOfColor(bg) >= 130 ? 0 : 16777215;
            mFallbackScrollbarBackgroundColor = bg;
            mFallbackScrollbarBaseColorSet = true;
        }
        return (alpha << 24) | mFallbackScrollbarBaseColor;
    }

    private void clearThumbExtent() {
        this.mLastThumbTop = Integer.MIN_VALUE;
        this.mLastThumbBottom = Integer.MIN_VALUE;
    }

    private static float clamp01(float fraction) {
        if (fraction < 0.0f) {
            return 0.0f;
        }
        if (fraction > 1.0f) {
            return 1.0f;
        }
        return fraction;
    }

    public TerminalSession getCurrentSession() {
        return mTermSession;
    }

    private CharSequence getText() {
        return mEmulator.getScreen().getSelectedText(0, mTopRow, mEmulator.mColumns, mTopRow + mEmulator.mRows);
    }

    public int getCursorX(float x) {
        return (int) ((x - mGridOffsetX) / visualCellWidth());
    }

    public int getCursorY(float y) {
        // glyphYOffset(), so the mapping stays the inverse of getPointY() while the grid is
        // displaced by the elastic over-drag (selection and the band are mutually exclusive,
        // so in practice the extra term is only ever non-zero during a spring-back).
        return (int) (((y - glyphYOffset()) / visualRowHeight()) + mTopRow);
    }

    public int getPointX(int cx) {
        if (cx > this.mEmulator.mColumns) {
            cx = this.mEmulator.mColumns;
        }
        return Math.round((cx * visualCellWidth()) + this.mGridOffsetX);
    }

    public int getPointY(int cy) {
        return Math.round(((cy - this.mTopRow) * visualRowHeight()) + glyphYOffset());
    }

    /** View-y of the top edge of an external row when {@code topRow} is painted at the top. */
    public int getPointYForTopRow(int cy, int topRow) {
        return Math.round(((cy - topRow) * visualRowHeight()) + glyphYOffset());
    }

    /** Visual width of one glyph cell in view coordinates. */
    public float getVisualCellWidth() {
        return visualCellWidth();
    }

    /** Column of a horizontal view coordinate, without clamping. */
    public int getColumnForX(float x) {
        float cellWidth = visualCellWidth();
        if (cellWidth <= 0f) {
            return 0;
        }
        return (int) ((x - mGridOffsetX) / cellWidth);
    }

    /** External row of a vertical view coordinate, relative to the painted viewport top. */
    public int getExternalRowForY(float y) {
        float rowHeight = visualRowHeight();
        if (rowHeight <= 0f) {
            return getRenderedTopRow();
        }
        return getRenderedTopRow() + (int) ((y - glyphYOffset()) / rowHeight);
    }

    public int getTopRow() {
        return mTopRow;
    }

    public void setTopRow(int mTopRow) {
        cancelPendingWorkerScroll();
        setTopRowDirect(mTopRow);
        updateScrollbarThumbView();
    }

    /** Jump to the live bottom, re-enable auto-scroll and clear any scroll motion in flight. */
    public void scrollToBottom() {
        if (mEmulator == null) {
            return;
        }
        if (mScrollbarDragging) {
            endScrollbarDrag();
        }
        cancelPendingWorkerScroll();
        stopFlingAndClear();
        resetOverdrag();
        setTopRowDirect(0);
        mEmulator.ensureViewportTopRow(0);
        mEmulator.setAutoScrollDisabled(false);
        updateScrollbarThumbView();
        updateScrollbarMarks();
        invalidate();
    }

    /** Scrolls to the previous OSC 133 prompt, if the shell reports prompts. */
    public void scrollToPreviousPrompt() {
        scrollToPrompt(-1);
    }

    /** Scrolls to the next OSC 133 prompt, or to the live prompt at the bottom. */
    public void scrollToNextPrompt() {
        scrollToPrompt(1);
    }

    private void scrollToPrompt(int delta) {
        TerminalSession session = mTermSession;
        if (session == null) {
            return;
        }

        cancelPendingWorkerScroll();
        stopFlingAndClear();
        session.scrollToPromptAwaitingTopRow(delta).whenComplete((topRow, error) ->
            post(() -> {
                if (error != null || topRow == null || mEmulator == null || mTermSession != session) {
                    return;
                }
                final int resolvedTopRow = clampTopRow(topRow);
                if (resolvedTopRow == mTopRow) {
                    return;
                }
                // Selection rows are content coordinates. Moving the viewport changes where they
                // are painted, not which cells they cover, so do not shift the handles here.
                cancelPendingWorkerScroll();
                setTopRowDirect(resolvedTopRow);
                mEmulator.setAutoScrollDisabled(mTopRow != 0);
                updateScrollbarThumbView();
                awakenScrollBars();
                invalidate();
            }));
    }

    public int getScrollTranscriptRows() {
        if (this.mEmulator == null) {
            return 0;
        }
        return this.mEmulator.getScreen().getActiveTranscriptRows();
    }

    public boolean computeScrollbarThumbBounds(@Nullable TerminalEmulator emulator, int topRow, int savedTranscriptRows, @NonNull RectF out) {
        int liveRows;
        out.setEmpty();
        if (emulator == null || getWidth() <= 0 || getHeight() <= 0 || (liveRows = emulator.getScreen().getActiveTranscriptRows()) <= 0) {
            return false;
        }
        int row = resolveRestoredTopRow(topRow, savedTranscriptRows, liveRows);
        float viewWidth = getWidth();
        float viewHeight = getHeight();
        float trackLeft = viewWidth - this.mScrollbarWidth;
        float thumbWidth = this.mScrollbarWidth - 4;
        float restHeight = ScrollbarThumbGeometry.restHeight(mScrollbarThumbSizePx, viewHeight);
        float scrollFraction = (liveRows + row) / (float) liveRows;
        float thumbTop = ScrollbarThumbGeometry.top(scrollFraction, viewHeight, restHeight);
        out.set(trackLeft + 2.0f, thumbTop, trackLeft + 2.0f + thumbWidth, thumbTop + restHeight);
        return !out.isEmpty();
    }

    public void queueScrollRestore(int topRow, int savedTranscriptRows) {
        cancelPendingWorkerScroll();
        if (this.mEmulator != null && getWidth() > 0 && getHeight() > 0) {
            applyScrollRestore(topRow, savedTranscriptRows);
            return;
        }
        this.mHasPendingScrollRestore = true;
        this.mPendingRestoreTopRow = topRow;
        this.mPendingRestoreTranscriptRows = savedTranscriptRows;
    }

    private void consumePendingScrollRestore() {
        if (!mHasPendingScrollRestore) {
            return;
        }
        mHasPendingScrollRestore = false;
        int row = mPendingRestoreTopRow;
        int rows = mPendingRestoreTranscriptRows;
        mPendingRestoreTopRow = 0;
        mPendingRestoreTranscriptRows = 0;
        applyScrollRestore(row, rows);
    }

    private void applyScrollRestore(int topRow, int savedTranscriptRows) {
        cancelPendingWorkerScroll();
        stopFlingAndClear();
        if (this.mEmulator == null) {
            return;
        }
        int liveRows = this.mEmulator.getScreen().getActiveTranscriptRows();
        if (liveRows <= 0 || topRow >= 0) {
            this.mTopRow = 0;
            this.mEmulator.setAutoScrollDisabled(false);
            updateScrollbarThumbView();
        } else {
            this.mTopRow = resolveRestoredTopRow(topRow, savedTranscriptRows, liveRows);
            this.mEmulator.setAutoScrollDisabled(this.mTopRow != 0);
            updateScrollbarThumbView();
            invalidate();
        }
    }

    private static int resolveRestoredTopRow(int topRow, int savedTranscriptRows, int liveRows) {
        int target;
        if (liveRows <= 0 || topRow >= 0) {
            return 0;
        }
        if (savedTranscriptRows > 0 && savedTranscriptRows != liveRows) {
            float fraction = (savedTranscriptRows + topRow) / (float) savedTranscriptRows;
            target = Math.round(clamp01(fraction) * liveRows) - liveRows;
        } else {
            target = topRow;
        }
        return Math.max(-liveRows, Math.min(0, target));
    }

    public float getGridOffsetX() {
        return mGridOffsetX;
    }

    public float getGridOffsetY() {
        return mGridOffsetY;
    }

    public boolean getTerminalContentBounds(Rect out) {
        if (this.mEmulator == null || this.mRenderer == null) {
            out.setEmpty();
            return false;
        }
        return terminalContentBounds(this.mEmulator.mColumns, this.mEmulator.mRows, visualCellWidth(), visualRowHeight(), this.mGridOffsetX, glyphYOffset(), out);
    }

    public boolean getTerminalContentBoundsForGrid(int columns, int rows, Rect out) {
        TerminalGridGeometry.FillGeometry fill;
        if (this.mRenderer == null || columns <= 0 || rows <= 0) {
            out.setEmpty();
            return false;
        }
        float fontWidth = this.mRenderer.getFontWidth();
        float lineSpacing = this.mRenderer.getFontLineSpacing();
        if (this.mStretchGlyphGrid && (fill = TerminalGridGeometry.fill(getWidth(), getHeight(), columns, rows, fontWidth, lineSpacing)) != null) {
            return terminalContentBounds(columns, rows, fill.cellWidth, fill.rowHeight, 0.0f, 0.0f, out);
        }
        float gridLeft = Math.round(Math.max(0.0f, (getWidth() - (columns * fontWidth)) / 2.0f));
        return terminalContentBounds(columns, rows, fontWidth, lineSpacing, gridLeft, 0.0f, out);
    }

    /** Shared geometry pass for the current grid and a hypothetical resting grid. */
    private boolean terminalContentBounds(int columns, int rows,
                                          float fontWidth, float lineSpacing,
                                          float gridLeft, float gridTop, Rect out) {
        return TerminalGridGeometry.visibleBounds(getWidth(), getHeight(),
                columns, rows, fontWidth, lineSpacing, gridLeft, gridTop, out);
    }

    /** Committed Autofill value is written to the terminal, then the flag is reset. */
    @RequiresApi(api = Build.VERSION_CODES.O)
    @Override
    public void autofill(AutofillValue value) {
        if (value.isText()) {
            mTermSession.write(value.getTextValue().toString());
        }

        resetAutoFill();
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    @Override
    public int getAutofillType() {
        return mAutoFillType;
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    @Override
    public String[] getAutofillHints() {
        return mAutoFillHints;
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    @Override
    public AutofillValue getAutofillValue() {
        return AutofillValue.forText("");
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    @Override
    public int getImportantForAutofill() {
        return mAutoFillImportance;
    }

    @RequiresApi(api = 26)
    private synchronized void resetAutoFill() {
        this.mAutoFillType = 0;
        this.mAutoFillImportance = 2;
        this.mAutoFillHints = new String[0];
    }

    public AutofillManager getAutoFillManagerService() {
        if (Build.VERSION.SDK_INT < 26) {
            return null;
        }
        try {
            Context context = getContext();
            if (context == null) {
                return null;
            }
            return (AutofillManager) context.getSystemService(AutofillManager.class);
        } catch (Exception e) {
            this.mClient.logStackTraceWithMessage("TerminalView", "Failed to get AutofillManager service", e);
            return null;
        }
    }

    public boolean isAutoFillEnabled() {
        if (Build.VERSION.SDK_INT < 26) {
            return false;
        }
        try {
            AutofillManager autofillManager = getAutoFillManagerService();
            if (autofillManager != null) {
                if (autofillManager.isEnabled()) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            this.mClient.logStackTraceWithMessage("TerminalView", "Failed to check if Autofill is enabled", e);
            return false;
        }
    }

    public synchronized void requestAutoFillUsername() {
        requestAutoFill(Build.VERSION.SDK_INT >= 26 ? new String[]{"username"} : null);
    }

    public synchronized void requestAutoFillPassword() {
        requestAutoFill(Build.VERSION.SDK_INT >= 26 ? new String[]{"password"} : null);
    }

    public synchronized void requestAutoFill(String[] autoFillHints) {
        if (Build.VERSION.SDK_INT < 26 || autoFillHints == null || autoFillHints.length < 1) {
            return;
        }
        try {
            AutofillManager autofillManager = getAutoFillManagerService();
            if (autofillManager != null && autofillManager.isEnabled()) {
                this.mAutoFillType = 1;
                this.mAutoFillImportance = 1;
                this.mAutoFillHints = autoFillHints;
                autofillManager.requestAutofill(this);
            }
        } catch (Exception e) {
            this.mClient.logStackTraceWithMessage("TerminalView", "Failed to request Autofill", e);
        }
    }

    public synchronized void cancelRequestAutoFill() {
        if (Build.VERSION.SDK_INT < 26 || this.mAutoFillType == 0) {
            return;
        }
        try {
            AutofillManager autofillManager = getAutoFillManagerService();
            if (autofillManager != null && autofillManager.isEnabled()) {
                resetAutoFill();
                autofillManager.cancel();
            }
        } catch (Exception e) {
            this.mClient.logStackTraceWithMessage("TerminalView", "Failed to cancel Autofill request", e);
        }
    }

    public synchronized boolean setTerminalCursorBlinkerRate(int blinkRate) {
        boolean result;
        if (blinkRate != 0 && (blinkRate < 100 || blinkRate > 2000)) {
            this.mClient.logError("TerminalView", "The cursor blink rate must be in between 100-2000: " + blinkRate);
            this.mTerminalCursorBlinkerRate = 0;
            result = false;
        } else {
            this.mClient.logVerbose("TerminalView", "Setting cursor blinker rate to " + blinkRate);
            this.mTerminalCursorBlinkerRate = blinkRate;
            result = true;
        }
        if (this.mTerminalCursorBlinkerRate == 0) {
            this.mClient.logVerbose("TerminalView", "Cursor blinker disabled");
            stopTerminalCursorBlinker();
        }
        return result;
    }

    public synchronized void setTerminalCursorBlinkerState(boolean start, boolean startOnlyIfCursorEnabled) {
        stopTerminalCursorBlinker();
        if (this.mEmulator == null) {
            return;
        }
        this.mEmulator.setCursorBlinkingEnabled(false);
        invalidateCursorCell();
        if (!start || this.mTerminalCursorBlinkerRate < 100 || this.mTerminalCursorBlinkerRate > 2000) {
            return;
        }
        if (startOnlyIfCursorEnabled && !this.mEmulator.isCursorEnabled()) {
            return;
        }
        if (this.mTerminalCursorBlinkerHandler == null) {
            this.mTerminalCursorBlinkerHandler = new Handler(Looper.getMainLooper());
        }
        this.mTerminalCursorBlinkerRunnable = new TerminalCursorBlinkerRunnable(this.mEmulator, this.mTerminalCursorBlinkerRate);
        this.mEmulator.setCursorBlinkingEnabled(true);
        this.mTerminalCursorBlinkerRunnable.run();
    }

    private void stopTerminalCursorBlinker() {
        if (mTerminalCursorBlinkerHandler != null && mTerminalCursorBlinkerRunnable != null) {
            mTerminalCursorBlinkerHandler.removeCallbacks(mTerminalCursorBlinkerRunnable);
        }
    }

    private class TerminalCursorBlinkerRunnable implements Runnable {
        private TerminalEmulator mEmulator;
        private final int mBlinkRate;
        boolean mCursorVisible = false;

        public TerminalCursorBlinkerRunnable(TerminalEmulator emulator, int blinkRate) {
            this.mEmulator = emulator;
            this.mBlinkRate = blinkRate;
        }

        public void setEmulator(TerminalEmulator emulator) {
            this.mEmulator = emulator;
        }

        @Override
        public void run() {
            try {
                if (this.mEmulator != null) {
                    this.mCursorVisible = !this.mCursorVisible;
                    this.mEmulator.setCursorBlinkState(this.mCursorVisible);
                    // An unfocused window draws the hollow cursor regardless of the blink phase,
                    // so ticking the worker state is enough; repainting that cell would redraw
                    // identical pixels every interval while another window owns focus.
                    if (TerminalView.this.mWindowFocused) {
                        TerminalView.this.invalidateCursorCell();
                    }
                }
            } finally {
                if (this.mEmulator != null && this.mEmulator.isCursorBlinkingEnabled()
                        && TerminalView.this.mWindowFocused) {
                    TerminalView.this.mTerminalCursorBlinkerHandler.postDelayed(this, this.mBlinkRate);
                }
            }
        }
    }

    TextSelectionCursorController getTextSelectionCursorController() {
        if (this.mTextSelectionCursorController == null) {
            this.mTextSelectionCursorController = new TextSelectionCursorController(this);
            ViewTreeObserver observer = getViewTreeObserver();
            if (observer != null) {
                observer.addOnTouchModeChangeListener(this.mTextSelectionCursorController);
            }
        }
        return this.mTextSelectionCursorController;
    }

    private void showTextSelectionCursors(MotionEvent event) {
        getTextSelectionCursorController().show(event);
    }

    private boolean hideTextSelectionCursors() {
        return getTextSelectionCursorController().hide();
    }

    private void renderTextSelection() {
        if (mTextSelectionCursorController != null)
        {
            mTextSelectionCursorController.render();
        }
    }

    public boolean isSelectingText() {
        if (this.mTextSelectionCursorController != null) {
            return this.mTextSelectionCursorController.isActive();
        }
        return false;
    }

    public void setTextSelectionHandleColor(int color) {
        getTextSelectionCursorController().setHandleColor(color);
    }

    public void setTextSelectionActionModeColors(int bgColor, int textColor) {
        getTextSelectionCursorController().setActionModeColors(bgColor, textColor);
    }

    @Nullable
    public String getStoredSelectedText() {
        if (this.mTextSelectionCursorController != null) {
            return this.mTextSelectionCursorController.getStoredSelectedText();
        }
        return null;
    }

    /** Unset the selected text stored before "MORE" button was pressed on the context menu. */
    public void unsetStoredSelectedText() {
        if (mTextSelectionCursorController != null) {
            mTextSelectionCursorController.unsetStoredSelectedText();
        }
    }

    public ActionMode getTextSelectionActionMode() {
        if (this.mTextSelectionCursorController != null) {
            return this.mTextSelectionCursorController.getActionMode();
        }
        return null;
    }

    /**
     * Arms the long-press arrow gesture at the position where the press was recognized.
     *
     * <p>Text selection is deliberately deferred: it only starts on release when the finger
     * never travelled a full arrow step. Moving by a step turns the same held gesture into
     * arrow-key input instead.</p>
     */
    private void beginLongPressArrowGesture(MotionEvent event) {
        // The held gesture now belongs to the terminal, not to the session pager. Without this
        // the ViewPager2 would intercept the first horizontal move after the long press and
        // cancel the stream, so dragging left/right to send arrows would page sessions instead.
        requestParentDisallowIntercept(true);
        mLongPressArrowGesture = true;
        mLongPressAnchorX = event.getX();
        mLongPressAnchorY = event.getY();
        int horizontalStepDp = mClient != null
            ? mClient.getLongPressArrowDragHorizontalStepDp() : 16;
        int verticalStepDp = mClient != null
            ? mClient.getLongPressArrowDragVerticalStepDp() : 16;
        mLongPressArrowHorizontalStepPx =
            Math.max(1f, dpToPx(Math.max(1, horizontalStepDp), mDensity));
        mLongPressArrowVerticalStepPx =
            Math.max(1f, dpToPx(Math.max(1, verticalStepDp), mDensity));
        mLongPressArrowAxis = LONG_PRESS_AXIS_NONE;
        mLongPressArrowStep = 0;
        mLongPressArrowSent = false;
    }

    private void clearLongPressArrowGesture() {
        mLongPressArrowGesture = false;
        mLongPressArrowAxis = LONG_PRESS_AXIS_NONE;
        mLongPressArrowStep = 0;
        mLongPressArrowSent = false;
    }

    /** Drops the selection-handle drag owned by a long press with the arrow gesture disabled. */
    private void clearLongPressSelectionDrag() {
        if (!mLongPressSelectionDrag) {
            return;
        }
        mLongPressSelectionDrag = false;
        if (mTextSelectionCursorController != null) {
            mTextSelectionCursorController.cancelLongPressDrag();
        }
    }

    private boolean isMouseTrackingActiveForTouch() {
        return mEmulator != null && mEmulator.isMouseTrackingActive();
    }

    /** Arms the application mouse-drag alternative to native selection under mouse tracking. */
    private void beginLongPressMouseDrag(MotionEvent event) {
        requestParentDisallowIntercept(true);
        mLongPressMouseDragPending = true;
        mLongPressMouseDragActive = false;
        mLongPressMouseAnchorX = event.getX();
        mLongPressMouseAnchorY = event.getY();
        getColumnAndRow(event, false, mScratchColumnAndRow);
        mLongPressMouseAnchorColumn = mScratchColumnAndRow[0];
        mLongPressMouseAnchorRow = mScratchColumnAndRow[1];
        mLongPressMouseLastColumn = mLongPressMouseAnchorColumn;
        mLongPressMouseLastRow = mLongPressMouseAnchorRow;
    }

    private void handleLongPressMouseDragMove(MotionEvent event) {
        if (event.getPointerCount() != 1 || !isMouseTrackingActiveForTouch()) {
            clearLongPressMouseDrag();
            requestParentDisallowIntercept(false);
            return;
        }
        if (mLongPressMouseDragPending) {
            float dx = event.getX() - mLongPressMouseAnchorX;
            float dy = event.getY() - mLongPressMouseAnchorY;
            if (Math.max(Math.abs(dx), Math.abs(dy)) < mScrollAxisSlop) {
                return;
            }
            mLongPressMouseDragPending = false;
            mLongPressMouseDragActive = true;
            // Ghostty encodes this press from the long-press cell; opencode's TUI starts its own
            // drag selection on the following motion events with the left button held.
            mEmulator.sendMouseEvent(TerminalEmulator.MOUSE_LEFT_BUTTON,
                mLongPressMouseAnchorColumn + 1, mLongPressMouseAnchorRow + 1, true);
        }
        getColumnAndRow(event, false, mScratchColumnAndRow);
        mLongPressMouseLastColumn = mScratchColumnAndRow[0];
        mLongPressMouseLastRow = mScratchColumnAndRow[1];
        sendMouseEventCode(event, TerminalEmulator.MOUSE_LEFT_BUTTON_MOVED, true);
    }

    private void finishLongPressMouseDrag(MotionEvent event) {
        if (mLongPressMouseDragPending) {
            mLongPressMouseDragPending = false;
            requestParentDisallowIntercept(false);
            // Lifting without dragging keeps the terminal's own text selection gesture.
            startTextSelectionMode(event);
            if (isSelectingText() && mTextSelectionCursorController != null) {
                mTextSelectionCursorController.endLongPressGesture(event);
            }
            return;
        }
        mLongPressMouseDragActive = false;
        getColumnAndRow(event, false, mScratchColumnAndRow);
        mLongPressMouseLastColumn = mScratchColumnAndRow[0];
        mLongPressMouseLastRow = mScratchColumnAndRow[1];
        sendMouseEventCode(event, TerminalEmulator.MOUSE_LEFT_BUTTON_MOVED, true);
        sendMouseEventCode(event, TerminalEmulator.MOUSE_LEFT_BUTTON, false);
        requestParentDisallowIntercept(false);
    }

    /** Drops a long-press mouse drag, releasing the button if the press already reached the app. */
    private void clearLongPressMouseDrag() {
        boolean wasActive = mLongPressMouseDragActive;
        mLongPressMouseDragPending = false;
        mLongPressMouseDragActive = false;
        if (wasActive && mEmulator != null) {
            mEmulator.sendMouseEvent(TerminalEmulator.MOUSE_LEFT_BUTTON,
                mLongPressMouseLastColumn + 1, mLongPressMouseLastRow + 1, false);
        }
    }

    /**
     * Sends one arrow for every horizontal or vertical step in dp the finger crossed in the
     * locked direction.
     *
     * <p>Each axis has its own step distance. The first axis to reach its step locks the
     * gesture; when both cross on the same event, the one with the larger fraction of its step
     * wins. The other axis is ignored until the finger is lifted so a diagonal drag cannot
     * produce two conflicting arrows.</p>
     */
    private void handleLongPressArrowMove(MotionEvent event) {
        if (!mLongPressArrowGesture) {
            return;
        }
        if (event.getPointerCount() != 1) {
            clearLongPressArrowGesture();
            return;
        }
        float horizontalStepSize = mLongPressArrowHorizontalStepPx;
        float verticalStepSize = mLongPressArrowVerticalStepPx;
        if (horizontalStepSize <= 0f || verticalStepSize <= 0f) {
            return;
        }
        float dx = event.getX() - mLongPressAnchorX;
        float dy = event.getY() - mLongPressAnchorY;
        if (mLongPressArrowAxis == LONG_PRESS_AXIS_NONE) {
            boolean horizontalReady = Math.abs(dx) >= horizontalStepSize;
            boolean verticalReady = Math.abs(dy) >= verticalStepSize;
            if (!horizontalReady && !verticalReady) {
                return;
            }
            if (horizontalReady && verticalReady) {
                mLongPressArrowAxis =
                    Math.abs(dx) / horizontalStepSize >= Math.abs(dy) / verticalStepSize
                        ? LONG_PRESS_AXIS_HORIZONTAL : LONG_PRESS_AXIS_VERTICAL;
            } else {
                mLongPressArrowAxis = horizontalReady
                    ? LONG_PRESS_AXIS_HORIZONTAL : LONG_PRESS_AXIS_VERTICAL;
            }
        }

        boolean horizontal = mLongPressArrowAxis == LONG_PRESS_AXIS_HORIZONTAL;
        float offset = horizontal ? dx : dy;
        float stepSize = horizontal ? horizontalStepSize : verticalStepSize;
        int step = (int) (offset / stepSize);
        int delta = step - mLongPressArrowStep;
        if (delta == 0) {
            return;
        }
        int keyCode;
        if (horizontal) {
            keyCode = delta > 0 ? KeyEvent.KEYCODE_DPAD_RIGHT : KeyEvent.KEYCODE_DPAD_LEFT;
        } else {
            keyCode = delta > 0 ? KeyEvent.KEYCODE_DPAD_DOWN : KeyEvent.KEYCODE_DPAD_UP;
        }
        int count = Math.abs(delta);
        for (int index = 0; index < count; index++) {
            handleKeyCode(keyCode, 0, TerminalInputItem.ACTION_PRESS, true);
        }
        if (mClient == null || mClient.shouldHapticOnLongPressArrowStep()) {
            TerminalHapticFeedback.performTick(this);
        }
        mLongPressArrowStep = step;
        mLongPressArrowSent = true;
    }

    /** Falls back to text selection on release only when the drag never sent an arrow. */
    private void finishLongPressArrowGesture(MotionEvent event) {
        // The lift can be the first event that reports a full step displacement on a quick
        // flick, so give it the same chance to turn into an arrow as an ordinary move.
        handleLongPressArrowMove(event);
        boolean shouldSelectText = mLongPressArrowGesture && !mLongPressArrowSent;
        clearLongPressArrowGesture();
        // The terminal no longer owns the touch stream: a new gesture must be able to page
        // sessions again (the disallow flag is also reset by the next ACTION_DOWN).
        requestParentDisallowIntercept(false);
        if (shouldSelectText) {
            startTextSelectionMode(event);
            if (isSelectingText() && mTextSelectionCursorController != null) {
                mTextSelectionCursorController.endLongPressGesture(event);
            }
        }
    }

    public void startTextSelectionMode(MotionEvent event) {
        stopFlingAndClear();

        if (!requestFocus()) {
            return;
        }

        showTextSelectionCursors(event);
        if (isSelectingText()) {
            if (mClient != null) mClient.copyModeChanged(true);
            invalidate();
        }
    }

    public void stopTextSelectionMode() {
        if (hideTextSelectionCursors()) {
            if (mClient != null) mClient.copyModeChanged(isSelectingText());
            invalidate();
        }
    }

    /** Notify the host and schedule a repaint after the controller closed itself. */
    public void onTextSelectionVisibilityChanged() {
        if (mClient != null) {
            mClient.copyModeChanged(isSelectingText());
        }
        invalidate();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();

        if (mScrollToBottomAnchorView != null) {
            mScrollToBottomAnchorView.addOnLayoutChangeListener(
                    mScrollToBottomAnchorLayoutListener);
        }
        updateScrollbarThumbView();
        if (mImageCache != null) {
            mImageCache.addListener(mImageDecodeInvalidation);
        }
        setImageAnimationActive(getWindowVisibility() == VISIBLE);
        if (mTextSelectionCursorController != null) {
            getViewTreeObserver().addOnTouchModeChangeListener(mTextSelectionCursorController);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (mWindowFocused == hasWindowFocus) {
            return;
        }
        mWindowFocused = hasWindowFocus;
        if (mRenderer != null) {
            mRenderer.setFocused(hasWindowFocus);
        }
        if (!hasWindowFocus) {
            // A gesture interrupted by a focus change may never deliver ACTION_CANCEL/ACTION_UP.
            // Drop any in-flight fling and finger-scroll admission so heavy caches cannot stay
            // enabled while the view is unfocused.
            cancelInterruptedScroll();
            // Ghostty cancels the blink timer while unfocused: the hollow block is static, so
            // waking the main thread and the worker for a hidden phase would only burn battery.
            if (mTerminalCursorBlinkerHandler != null && mTerminalCursorBlinkerRunnable != null) {
                mTerminalCursorBlinkerHandler.removeCallbacks(mTerminalCursorBlinkerRunnable);
            }
            invalidateCursorCell();
            return;
        }
        if (mEmulator != null && mTerminalCursorBlinkerRunnable != null
                && mTerminalCursorBlinkerHandler != null
                && mEmulator.isCursorBlinkingEnabled()) {
            // Ghostty shows the focused cursor immediately and restarts the blink interval from
            // the beginning, so sync the runnable's own phase and reschedule its next tick.
            mTerminalCursorBlinkerRunnable.mCursorVisible = true;
            mEmulator.setCursorBlinkState(true);
            mTerminalCursorBlinkerHandler.removeCallbacks(mTerminalCursorBlinkerRunnable);
            mTerminalCursorBlinkerHandler.postDelayed(mTerminalCursorBlinkerRunnable,
                mTerminalCursorBlinkerRunnable.mBlinkRate);
        }
        invalidateCursorCell();
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility != VISIBLE) {
            // Backgrounding mid-gesture can swallow the cancel/up event; clear the finger-scroll
            // flag and any running fling so no hidden or stale frame takes the heavy caches.
            cancelInterruptedScroll();
        }
        setImageAnimationActive(visibility == VISIBLE);
    }

    /**
     * Start or stop Kitty animation ticks for this terminal. The worker keeps the Ghostty image
     * clock running only while the terminal is actually visible; a background terminal must not
     * wake its worker every animation frame.
     */
    private void setImageAnimationActive(boolean active) {
        TerminalSession session = mTermSession;
        if (session != null) {
            session.setImageAnimationEnabled(active);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (mScrollToBottomAnchorView != null) {
            mScrollToBottomAnchorView.removeOnLayoutChangeListener(
                    mScrollToBottomAnchorLayoutListener);
        }
        stopTerminalCursorBlinker();
        stopFlingAndClear();
        resetOverdrag();
        boolean wasDragging = mScrollbarDragging;
        mScrollbarDragging = false;
        mScrollbarDragCenterY = 0f;
        resetScrollbarMarkFeedback();
        clearLongPressArrowGesture();
        clearLongPressSelectionDrag();
        clearLongPressMouseDrag();
        mGestureRecognizer.reset();
        mScrollAxis = SCROLL_AXIS_UNDECIDED;
        requestParentDisallowIntercept(false);
        ScrollbarMarksView marks = mScrollbarMarksView;
        if (marks != null) {
            marks.resetForDetach();
        }
        if (wasDragging) {
            updateScrollbarThumbView();
        }
        cancelAnimator(mPromptLabelFadeAnimator);
        mPromptLabelFadeAnimator = null;
        mPromptLabelVisibility = 0f;
        resetPromptLabelEmphasis();
        cancelScrollToBottomButtonFadeAnimator();
        mScrollToBottomButtonShown = false;
        if (mScrollToBottomButton != null) {
            mScrollToBottomButton.setVisibility(View.INVISIBLE);
            mScrollToBottomButton.setAlpha(0f);
            mScrollToBottomButton.setClickable(false);
        }
        if (this.mRenderer != null) {
            this.mRenderer.trimRendererCaches();
        }
        if (this.mRendererCaches != null) {
            this.mRendererCaches.trim();
        }
        if (mImageCache != null) {
            mImageCache.removeListener(mImageDecodeInvalidation);
        }
        setImageAnimationActive(false);
        if (this.mTextSelectionCursorController != null) {
            stopTextSelectionMode();
            getViewTreeObserver().removeOnTouchModeChangeListener(this.mTextSelectionCursorController);
            this.mTextSelectionCursorController.onDetached();
        }
    }

    @RequiresApi(api = Build.VERSION_CODES.M)
    private void showFloatingToolbar() {
        if (getTextSelectionActionMode() != null) {
            int delay = ViewConfiguration.getDoubleTapTimeout();
            postDelayed(mShowFloatingToolbar, delay);
        }
    }

    @RequiresApi(api = 23)
    void hideFloatingToolbar() {
        if (getTextSelectionActionMode() != null) {
            removeCallbacks(this.mShowFloatingToolbar);
            getTextSelectionActionMode().hide(-1L);
        }
    }

    public void updateFloatingToolbarVisibility(MotionEvent event) {
        if (Build.VERSION.SDK_INT >= 23 && getTextSelectionActionMode() != null) {
            switch (event.getActionMasked()) {
                case 1:
                case 3:
                    showFloatingToolbar();
                    break;
                case 2:
                    hideFloatingToolbar();
                    break;
            }
        }
    }

    /** Hide the selection action mode after {@link ViewConfiguration#getDoubleTapTimeout()}. */
    private final Runnable mShowFloatingToolbar = new Runnable() {
        @RequiresApi(api = Build.VERSION_CODES.M)
        @Override
        public void run() {
            if (getTextSelectionActionMode() != null) {
                getTextSelectionActionMode().hide(0);
            }
        }
    };

    /** Listener for screen update events. */
    public interface OnScreenUpdateListener {
        void onScreenUpdated();
    }

    private OnScreenUpdateListener mOnScreenUpdateListener;

    public void setOnScreenUpdateListener(@Nullable OnScreenUpdateListener listener) {
        mOnScreenUpdateListener = listener;
    }
}
