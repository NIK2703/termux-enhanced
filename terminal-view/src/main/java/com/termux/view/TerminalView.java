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
import android.text.TextUtils;
import android.util.AttributeSet;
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
import android.view.accessibility.AccessibilityManager;
import android.view.autofill.AutofillManager;
import android.view.autofill.AutofillValue;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.OverScroller;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import com.termux.terminal.KeyHandler;
import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalConstants;
import com.termux.terminal.TerminalColors;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TextStyle;

import com.termux.view.textselection.TextSelectionCursorController;

import java.lang.reflect.Method;

/** View displaying and interacting with a {@link TerminalSession}. */
public final class TerminalView extends View {

    /** The currently displayed terminal session, whose emulator is {@link #mEmulator}. */
    public TerminalSession mTermSession;
    /** Our terminal emulator whose session is {@link #mTermSession}. */
    public TerminalEmulator mEmulator;

    public TerminalRenderer mRenderer;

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
     * Terminal background transparency in percent: 0 = opaque (the device wallpaper is not
     * shown behind the terminal), 50 = maximum transparency.
     *
     * The value lives here rather than only in {@link TerminalRenderer} because both
     * {@link #setTextSizeDp(int)} and {@link #setTypeface(Typeface)} construct a brand new
     * renderer — a pinch-zoom or a font change would otherwise silently drop the setting.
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

    int[] mDefaultSelectors = new int[]{-1,-1,-1,-1};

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

    final OverScroller mScroller;

    /** What was left in from scrolling movement. Shared px accumulator for finger drag and mouse wheel. */
    float mScrollRemainder;

    // ── Fling physics in pixel space, rendered in whole glyph rows ──
    //
    // The OverScroller axis is PIXELS (0 = bottom of the screen, negative = into history),
    // so the fling obeys the exact system physics (SplineOverScroller, SCROLL_FRICTION,
    // real px/s velocities). Only the output is quantized to rows via pxToRows().
    // mTopRow remains the source of truth for the position; the px axis exists only
    // for the duration of a fling and is derived from mTopRow on start.

    /** Currently posted fling animation frame. */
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

    /** Last fling position in whole rows (px axis / row height), used in delta mode. */
    private int mFlingLastRowPx;

    /**
     * Output shift already folded into the fling's px axis, in px (0 or negative).
     *
     * <p>{@code mTopRow} is an <em>address</em> whose origin is the live bottom: when the program
     * prints N lines, every old row's address moves N rows deeper into history
     * ({@code mTopRow -= N} keeps the same text on screen). The fling, however, is a single
     * absolute {@link OverScroller} whose bounds were snapshotted at gesture start, so an address
     * that stays put while output arrives silently loses N rows of travel: the fling lands N rows
     * short of the end it was heading for.</p>
     *
     * <p>The fix is to move <em>both</em> sides by the same amount: this field accumulates the
     * shift in the scroller's own px space, and {@code mTopRow} is moved by the same number of
     * rows in {@link #anchorFlingToContent(int)}. {@code diff = newRow - mTopRow} is therefore
     * unchanged by output, so the scroller never fights the compensation, and the frozen
     * {@code minPx} becomes correct again — in the shifted axis the oldest line is always at
     * {@code -T0 * rowHeight}. Only applied while the fling heads into history: the other end, the
     * live bottom, is anchored to "now", not to content, and must NOT recede.</p>
     */
    private float mFlingAnchorShiftPx;

    /** True when the current fling ends exactly at an edge (then no tail-cut, land precisely). */
    private boolean mFlingEndsAtEdge;

    /** Integer lower bound of the current fling's pixel axis, or 0 when no fling is running. */
    private int mFlingMinPx;

    /** True once the edge glow absorbed the fling impact (prevents repeated absorbs). */
    private boolean mFlingAbsorbedAtEdge;

    /** Raw gesture-space velocity of the current fling (px/s). */
    private float mFlingRawVelocity;

    /** Minimum fling velocity from ViewConfiguration. */
    private int mMinFlingVelocity;

    /** Maximum fling velocity (gesture px/s): the system value, no boost factor. */
    private float mMaxFlingVelocity;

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

    /** Finish a fling early once it slows below this many rows/s: the remaining travel is
     *  on the order of a row, but the quantized steps become individually visible. */
    private static final float FLING_TAIL_ROWS_PER_SEC = 4f;

    /** Max synthetic wheel/key rows emitted per animation frame in delta (mouse tracking) mode. */
    private static final int FLING_DELTA_MAX_ROWS_PER_FRAME = 8;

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
    private int mScrollAxis = SCROLL_AXIS_UNDECIDED;
    /** Touch position captured at {@link #onDown(float, float)} to measure total displacement. */
    private float mScrollDownX;
    private float mScrollDownY;
    /** Minimum total displacement (px) before the scroll axis is locked. */
    private final int mScrollAxisSlop;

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
    /** Sentinel for "no scrollbar thumb was painted", used by {@link #mLastThumbTop}. */
    public static final int NO_THUMB = Integer.MIN_VALUE;

    /** Whether the user is currently dragging the scrollbar thumb. */
    private boolean mScrollbarDragging;
    /** Finger Y of the previous drag event (incremental delta tracking). */
    private float mScrollbarDragStartRawY;

    /** Paint for the scrollbar track (a thin vertical strip). */
    private final Paint mScrollbarTrackPaint;
    /** Paint for the draggable thumb. */
    private final Paint mScrollbarThumbPaint;
    /** Paint for the thumb while being dragged (brighter). */
    private final Paint mScrollbarThumbActivePaint;
    /** Paint for the thumb outline in resting state (coloured with the active colour). */
    private final Paint mScrollbarThumbStrokePaint;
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
    /**
     * Background of the thumb View. The View keeps the rest height and the drawable paints the
     * squashed capsule inside it, so a pull repaints the thumb without relayouting the pager.
     */
    private final ScrollbarThumbDrawable mScrollbarThumbDrawable = new ScrollbarThumbDrawable();

    /** If non-zero, this is the last unicode code point received if that was a combining character. */
    int mCombiningAccent;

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
                // mScrollRemainder is deliberately NOT reset here: system lists keep their
                // sub-pixel position across gestures, and the leftover is always < 1 row.
                // It is only dropped when the geometry changes (zoom, session, cancel) — see
                // stopFlingAndClear().
                releaseOverdrag();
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
                mClient.onSingleTapUp(event);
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
                if (!resolveScrollAxisFromEvent(e)) {
                    return true; // not enough movement to decide yet
                }
                // Horizontal axis: session paging belongs to the ViewPager2 — ignore here.
                if (mScrollAxis == SCROLL_AXIS_HORIZONTAL) {
                    return true;
                }
                // Claim the gesture: stop ViewPager2 from paging sessions while we scroll
                // the terminal history vertically.
                requestParentDisallowIntercept(true);
                scrolledWithFinger = true;
                // Elastic over-drag: the drag is offered to the rubber band first. It takes
                // either all of it (the finger is pushing past a boundary, or further out on
                // an already-held pull → restY == 0) or just the part that pays a held pull
                // back; the surplus is what actually becomes rows.
                final float scrollY = distanceY + mScrollRemainder;
                final float restY = ELASTIC_OVERDRAG_ENABLED ? applyOverdrag(scrollY) : scrollY;
                int deltaRows = splitScrollPx(restY);
                doScroll(e, deltaRows);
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
                interruptFlingForNewTouch();
                scrolledWithFinger = false;
                mOverdragEngaged = false;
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
                    startTextSelectionMode(event);
                }
            }

            @Override
            public void onCancel(MotionEvent event) {
                stopFlingAndClear();
                releaseOverdrag();
                scrolledWithFinger = false;
                mScrollAxis = SCROLL_AXIS_UNDECIDED;
                requestParentDisallowIntercept(false);
            }
        });
        mScroller = new OverScroller(context);
        // No overscroll "bounce"/edge-glow: scrolling decelerates via spline and stops hard at the edges.
        setOverScrollMode(View.OVER_SCROLL_NEVER);
        AccessibilityManager am = (AccessibilityManager) context.getSystemService(Context.ACCESSIBILITY_SERVICE);
        mAccessibilityEnabled = am.isEnabled();
        ViewConfiguration vc = ViewConfiguration.get(context);
        mScrollAxisSlop = vc.getScaledTouchSlop();
        mMinFlingVelocity = vc.getScaledMinimumFlingVelocity();
        // System maximum: fling physics now runs in px/s, so no boost factor is needed.
        // (GestureDetector already clamps to this value; this is just a belt-and-braces clamp.)
        mMaxFlingVelocity = vc.getScaledMaximumFlingVelocity();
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
     * Attach a {@link TerminalSession} to this view.
     *
     * @param session the session this view will display.
     */
    public boolean attachSession(TerminalSession session) {
        if (session == mTermSession) {
            return false;
        }
        stopFlingAndClear();
        mTopRow = 0;

        mTermSession = session;
        mEmulator = null;
        if (mRenderer != null) {
            mRenderer.clearRowCache();
        }
        mCombiningAccent = 0;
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
        int rowsInHistory = mEmulator.getScreen().getActiveTranscriptRows();
        if (mTopRow < -rowsInHistory) {
            mTopRow = -rowsInHistory;
        }

        skipScrolling = updateScrollAnchor(rowsInHistory, skipScrolling);
        scrollToBottomIfFollowing(skipScrolling);

        mEmulator.clearScrollCounter();

        // Invariant: the elastic over-drag may only exist while mTopRow sits exactly on a
        // boundary. If the buffer changed under us (transcript cleared, alternate buffer,
        // session switch) the screen is no longer against the edge it was pulled from.
        if (shouldResetOverdrag()) {
            resetOverdrag();
        }

        repaintAfterUpdate();
        // setContentDescription() materializes the whole visible screen as a String on every frame,
        // which is >1 MB/s of garbage during streaming output. Throttle it: TalkBack reading 4 times
        // a second is more than enough.
        if (mAccessibilityEnabled) {
            updateContentDescriptionIfNeeded();
        }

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
            mTopRow = fingerYtoTopRowCentered(mScrollbarDragStartRawY);
            mEmulator.setAutoScrollDisabled(mTopRow != 0);
            return true;
        }
        if (isFlingActive()) {
            // During a fling the OverScroller owns mTopRow exclusively (runFlingFrame applies
            // absolute row targets), so the follow-text branch below must not move it on its own —
            // that would fight the scroller and jitter. The compensation is still applied, but to
            // BOTH sides at once (anchorFlingToContent), so the fling does not fly over buffer
            // addresses that the output renumbered underneath it and land `rowShift` rows short
            // of the end it was heading for.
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
                mTopRow = -rowsInHistory;
                return true;
            }
            return skipScrolling;
        }
        mTopRow -= rowShift;
        decrementYTextSelectionCursors(rowShift);
        return true;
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
        mTopRow = 0;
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
        invalidate(left, top, getWidth(), bottom);
    }

    /**
     * E2/E3: mark every visible row whose pixel band intersects {@code [yTop, yBottom)} (view
     * coordinates) dirty, so the next partial repaint re-renders them instead of skipping them as
     * "content unchanged".
     *
     * <p>Needed for damage that is not caused by a content change: the scrollbar thumb moving,
     * the cursor blinking ({@link #invalidateRowRange(int, int)}). The rows themselves did not
     * change, but the pixels on top of them did.</p>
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
        int last = mTopRow + (int) Math.ceil((yBottom - offset) / lineSpacing);
        final int minRow = Math.max(mTopRow, -screen.getActiveTranscriptRows());
        final int maxRow = mTopRow + rows - 1;
        if (first < minRow) {
            first = minRow;
        }
        if (last > maxRow) {
            last = maxRow;
        }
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
     * Invalidate the full-width pixel band covering external rows [first, last], clamped to
     * visible rows.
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
        first = Math.max(first, visTop);
        last = Math.min(last, visBottom);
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
        int left = (int) Math.floor(col * cellWidth + mGridOffsetX);
        // Cover up to two cells so a block cursor over a wide (wcwidth==2) char is fully included.
        int right = (int) Math.ceil((col + 2) * cellWidth + mGridOffsetX);
        int top = rowToPixelTop(extRow);
        int bottom = rowToPixelTop(extRow + 1);
        left = Math.max(0, left);
        top = Math.max(0, top);
        right = Math.min(right, getWidth());
        bottom = Math.min(bottom, getHeight());
        if (left >= right || top >= bottom) {
            return;
        }
        // E2: the cursor is not part of the row's content, so the buffer does not consider it
        // dirty. Without this mark render() would skip the row and the cursor would never blink.
        mEmulator.getScreen().markRowDirty(extRow);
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
        mRenderer = new TerminalRenderer(textSizeDp, density,
                mRenderer == null ? Typeface.MONOSPACE : mRenderer.mTypeface);
        mRenderer.setBackgroundTransparencyPercent(mBackgroundTransparencyPercent);
        updateSize();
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
        mRenderer = new TerminalRenderer(textSize, mRenderer == null ? Typeface.MONOSPACE : mRenderer.mTypeface);
        mRenderer.setBackgroundTransparencyPercent(mBackgroundTransparencyPercent);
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
        mRenderer = previous.isDpTextSize()
                ? new TerminalRenderer(previous.mTextSizeDp, previous.mDensity, newTypeface)
                : new TerminalRenderer(previous.mTextSizePx, newTypeface);
        mRenderer.setBackgroundTransparencyPercent(mBackgroundTransparencyPercent);
        updateSize();
        invalidate();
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
        return mFlingRunnable != null && !mScroller.isFinished();
    }

    private void stopFlingAnimation() {
        if (mFlingRunnable != null) {
            removeCallbacks(mFlingRunnable);
            mFlingRunnable = null;
        }
        mScroller.forceFinished(true);
        mFlingRawVelocity = 0f;
        mFlingDeltaMode = false;
        mFlingLastRowPx = 0;
        mFlingAnchorShiftPx = 0;
        mFlingEndsAtEdge = false;
        mFlingMinPx = 0;
        mFlingAbsorbedAtEdge = false;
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
        mScrollRemainder = 0f;
    }

    /**
     * Hand the sub-row leftover of the fling's pixel axis over to the shared drag accumulator, so
     * a finger that picks up where a fling stopped continues from the exact pixel the fling was
     * on. System lists never lose sub-pixel position between gestures; we cannot render the
     * leftover, but we do not have to throw it away either.
     */
    private void captureFlingRemainder() {
        if (mFlingDeltaMode) {
            return;
        } // delta mode has no absolute position to derive it from
        final float rowHeight = visualRowHeight();
        if (rowHeight <= 0f) {
            return;
        }
        // The remainder belongs to the content axis, not to the raw scroller axis.
        final float currPx = mScroller.getCurrY() + mFlingAnchorShiftPx;
        mScrollRemainder = currPx - pxToRows(currPx, rowHeight) * rowHeight;
    }

    /**
     * Fold {@code rowShift} rows of new output into an in-flight fling: move the viewport and the
     * fling's row target by the same amount, so the fling keeps flying over the <em>content</em>
     * instead of over buffer addresses that the output just renumbered.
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
        final float rowHeight = visualRowHeight();
        if (rowHeight <= 0f) {
            return;
        }
        final int transcriptRows = mEmulator.getScreen().getActiveTranscriptRows();
        final int newTop = Math.max(-transcriptRows, mTopRow - rowShift);
        final int applied = mTopRow - newTop; // rows the viewport really moved (clamped)
        if (applied <= 0) {
            return;
        }
        mTopRow = newTop;
        mFlingAnchorShiftPx -= applied * rowHeight;
    }

    private void interruptFlingForNewTouch() {
        if (!isFlingActive()) {
            return;
        }
        captureFlingRemainder();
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

    private void decideScrollAxis(float velocityX, float velocityY) {
        if (mScrollAxis != SCROLL_AXIS_UNDECIDED) {
            return;
        }
        mScrollAxis = Math.abs(velocityY) >= Math.abs(velocityX)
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
        final float rawVelocity = clampFlingVelocity(velocityY);
        MotionEvent newFlingEvent = MotionEvent.obtain(e);
        stopFlingAnimation();
        if (Math.abs(rawVelocity) < mMinFlingVelocity) {
            newFlingEvent.recycle();
            return true;
        }
        final float rowHeight = visualRowHeight();
        if (rowHeight <= 0f) {
            newFlingEvent.recycle();
            return true;
        }
        // The fling runs on a PIXEL axis (0 = bottom, negative = into history) so that the
        // OverScroller applies the exact system physics to real px/s velocities; rows are
        // derived only when frames are applied in runFlingFrame(). Distances therefore match
        // system scrolling and are independent of the font size.
        boolean mouseTracking = mEmulator.isMouseTrackingActive();
        // Mouse tracking AND the alternate buffer both mean the application owns the scroll
        // position: there is no transcript row to map the fling onto, the view can only stream
        // relative rows to it (wheel events with mouse tracking, arrow keys otherwise). Both
        // therefore run on the delta axis; doScroll() picks the right channel per row.
        final boolean appScrolled = mouseTracking || mEmulator.isAlternateBufferActive();
        int startPx;
        int minPx;
        int maxPx;
        if (appScrolled) {
            startPx = 0;
            minPx = -FLING_DELTA_AXIS_LIMIT_PX;
            maxPx = FLING_DELTA_AXIS_LIMIT_PX;
        } else {
            int transcriptRows = mEmulator.getScreen().getActiveTranscriptRows();
            if (transcriptRows <= 0) {
                newFlingEvent.recycle();
                return true;
            }
            startPx = flingPxForRow(Math.min(0, Math.max(-transcriptRows, mTopRow)), rowHeight);
            minPx = flingPxForRow(-transcriptRows, rowHeight);
            maxPx = 0;
        }
        mFlingDeltaMode = appScrolled;
        mFlingMinPx = minPx;
        mFlingLastRowPx = pxToRows(startPx, rowHeight);
        mFlingAnchorShiftPx = 0;
        mFlingRawVelocity = rawVelocity;
        mFlingEvent = newFlingEvent;
        mScroller.fling(0, startPx, 0, -Math.round(rawVelocity), 0, 0, minPx, maxPx);
        int finalPx = mScroller.getFinalY();
        mFlingEndsAtEdge = finalPx == minPx || finalPx == maxPx;
        mFlingAbsorbedAtEdge = false;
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
        if (flingChannelChanged()) {
            stopFlingAnimation();
            return;
        }
        boolean more = mScroller.computeScrollOffset();
        final float rowHeight = visualRowHeight();
        final int currPx = mScroller.getCurrY();
        // Content axis, not the raw scroller axis: every row of output that arrived since the
        // gesture started is folded in here (and into mTopRow), so the row target follows the text.
        final float posPx = currPx + mFlingAnchorShiftPx;
        final int newRow = computeFlingRow(currPx, posPx, rowHeight);
        final int diff = computeFlingDelta(newRow);
        if (diff != 0) {
            doScroll(mFlingEvent, diff);
        }

        if (shouldAbsorbFlingImpact()) {
            absorbFlingImpact();
        }

        if (!more) {
            captureFlingRemainder();
            stopFlingAnimation();
            return;
        }
        // Tail-cut: below ~FLING_TAIL_ROWS_PER_SEC rows/s the remaining travel is on the
        // order of a row, but the quantized steps become individually visible ("staircase"
        // tail). Skip the cut when the fling ends at an edge, so it lands exactly on the
        // boundary (the spline edge deceleration is the desired finish there).
        // getCurrVelocity() is a norm on current Android; take the magnitude anyway so the
        // threshold can never silently become direction-dependent.
        if (!mFlingEndsAtEdge
                && Math.abs(mScroller.getCurrVelocity()) < FLING_TAIL_ROWS_PER_SEC * rowHeight) {
            captureFlingRemainder();
            stopFlingAnimation();
            return;
        }
        postOnAnimation(mFlingRunnable);
    }

    private boolean flingChannelChanged() {
        // The delivery channel must not change mid-flight: a fling that started streaming
        // relative rows to the application cannot continue once the application turns mouse
        // tracking off or leaves the alternate buffer, because its rows would suddenly start
        // moving mTopRow instead of being forwarded to it.
        boolean appScrolled = mEmulator.isMouseTrackingActive() || mEmulator.isAlternateBufferActive();
        return appScrolled != mFlingDeltaMode;
    }

    private int computeFlingRow(int currPx, float posPx, float rowHeight) {
        if (mFlingDeltaMode) {
            return pxToRows(posPx, rowHeight);
        }
        final int transcriptRows = mEmulator.getScreen().getActiveTranscriptRows();
        return flingRowAt(currPx, posPx, rowHeight, mFlingMinPx, -transcriptRows);
    }

    private int computeFlingDelta(int newRow) {
        if (!mFlingDeltaMode) {
            // Absolute mapping: the fractional remainder lives inside the scroller,
            // so no quantization error accumulates across frames.
            return newRow - mTopRow;
        }
        int diff = newRow - mFlingLastRowPx;
        mFlingLastRowPx = newRow;
        // Rate-limit synthetic wheel events: one frame must not burst a huge batch
        // into the terminal application (tracking stays absolute, events are capped).
        return Math.max(-FLING_DELTA_MAX_ROWS_PER_FRAME, Math.min(FLING_DELTA_MAX_ROWS_PER_FRAME, diff));
    }

    private boolean shouldAbsorbFlingImpact() {
        return ELASTIC_OVERDRAG_ENABLED && !mFlingDeltaMode && !mFlingAbsorbedAtEdge;
    }

    private void absorbFlingImpact() {
        // The fling ran into a boundary with velocity left over. Turn that impact into an
        // over-drag proportional to it and spring straight back, so a hard flick visibly
        // slams the screen against its limit instead of being swallowed by a hard stop.
        // getCurrVelocity() is a NORM (always >= 0), so the direction comes from the gesture
        // velocity the fling was launched with. mTopRow is the truth for "are we actually on
        // the boundary".
        float v = mScroller.getCurrVelocity();
        if (v <= mMinFlingVelocity) {
            return;
        }
        final int transcriptRows = mEmulator.getScreen().getActiveTranscriptRows();
        // Only the edge the fling is pushing AGAINST may absorb it: a fling leaving the
        // bottom towards history is still sitting on mTopRow == 0 for its first frame
        // (the sub-row delta rounds to 0), and must not read as an impact on the bottom.
        final boolean intoHistory = mFlingRawVelocity >= 0f;
        final boolean atEdge = intoHistory
                ? mTopRow <= -transcriptRows
                : mTopRow >= 0;
        if (atEdge) {
            absorbIntoOverdrag(intoHistory ? 1 : -1, v);
            mFlingAbsorbedAtEdge = true;
        }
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

    /**
     * Quantize a pixel position on the fling axis to whole rows. Truncation toward zero
     * matches the drag path's {@code (int) (distanceY / visualRowHeight())}: the fractional
     * part stays inside the scroller and never accumulates error.
     */
    private static int pxToRows(float px, float rowHeight) {
        return rowHeight > 0f ? (int) (px / rowHeight) : 0;
    }

    /**
     * Pixel position of a row address on the fling axis.
     *
     * <p>Floor, not round. With the stretched grid the row pitch is fractional, so rounding can
     * put the position up to half a pixel above the row it belongs to; truncation toward zero in
     * {@link #pxToRows} would then report the next row towards the live bottom. At the top of
     * history the same rounding also makes the bound shallower than the real edge.</p>
     */
    static int flingPxForRow(int row, float rowHeight) {
        if (!(rowHeight > 0f) || !FiniteMath.isFinite(rowHeight)) {
            return 0;
        }
        return (int) Math.floor((double) row * rowHeight);
    }

    /**
     * Row address for one fling frame.
     *
     * <p>The scroller runs on integer pixels while the stretched grid's pitch is fractional, so
     * its bound can sit a fraction of a row above the mathematical edge. Dividing that integer by
     * the pitch then lands just short of an integer row and truncation reports the row before the
     * top. The fling stops there and the elastic over-drag never sees an impact. When the
     * scroller is exactly on the top bound the content is on that edge by definition, so return
     * the edge row instead of trusting the quotient.</p>
     *
     * <p>The live bottom needs no equivalent branch: its bound is exactly 0, and
     * {@link #pxToRows} maps 0 to row 0.</p>
     */
    static int flingRowAt(int scrollerPx, float contentPx, float rowHeight,
                          int minScrollerPx, int minRow) {
        if (scrollerPx <= minScrollerPx) {
            return minRow;
        }
        return pxToRows(contentPx, rowHeight);
    }

    private boolean isMouseScrollEvent(MotionEvent event) {
        return mEmulator.isMouseTrackingActive() && event.isFromSource(InputDevice.SOURCE_MOUSE);
    }

    /** @return {@code false} when the movement is still too small to pick an axis. */
    private boolean resolveScrollAxisFromEvent(MotionEvent event) {
        if (mScrollAxis != SCROLL_AXIS_UNDECIDED) {
            return true;
        }
        float totalX = Math.abs(event.getX() - mScrollDownX);
        float totalY = Math.abs(event.getY() - mScrollDownY);
        if (totalX < mScrollAxisSlop && totalY < mScrollAxisSlop) {
            return false;
        }
        mScrollAxis = totalY >= totalX ? SCROLL_AXIS_VERTICAL : SCROLL_AXIS_HORIZONTAL;
        return true;
    }

    private boolean scrollOneRow(boolean up) {
        final int oldTopRow = mTopRow;
        mTopRow = Math.min(0, Math.max(-(mEmulator.getScreen().getActiveTranscriptRows()),
                mTopRow + (up ? -1 : 1)));
        return mTopRow != oldTopRow;
    }

    /**
     * Perform one step of a scroll for the emulator's current mode.
     *
     * @return {@code -1} when the step did not touch the transcript (mouse or alternate buffer),
     *         {@code 0} when it targeted the transcript but the clamp kept it in place, and
     *         {@code 1} when the visible rows actually moved.
     */
    private int scrollOneRowForMode(MotionEvent event, boolean up, boolean mouseTracking, boolean alternateBuffer) {
        if (mouseTracking) {
            sendMouseEventCode(event, up ? TerminalEmulator.MOUSE_WHEELUP_BUTTON : TerminalEmulator.MOUSE_WHEELDOWN_BUTTON, true);
            return -1;
        }
        if (alternateBuffer) {
            // Send up and down key events for scrolling, which is what some terminals do to make scroll work in
            // e.g. less, which shifts to the alt screen without mouse handling.
            handleKeyCode(up ? KeyEvent.KEYCODE_DPAD_UP : KeyEvent.KEYCODE_DPAD_DOWN, 0);
            return -1;
        }
        // At either end of the transcript the clamp makes the whole wheel/drag delta a
        // no-op. Repainting then would only redraw identical pixels, so only a real row
        // change counts as a scroll.
        return scrollOneRow(up) ? 1 : 0;
    }

    /** Perform a scroll, either from dragging the screen or by scrolling a mouse wheel. */
    void doScroll(MotionEvent event, int rowsDown) {
        boolean up = rowsDown < 0;
        int amount = Math.abs(rowsDown);
        if (amount == 0 || mEmulator == null) {
            return;
        }
        notifyUserInteraction();
        boolean scrolled = false;
        boolean scrolledRows = false;
        // These flags describe the emulator mode for the whole gesture. Scrolling only writes to
        // the pty (or changes mTopRow), so they cannot change between iterations of this loop.
        final boolean mouseTracking = mEmulator.isMouseTrackingActive();
        final boolean alternateBuffer = mEmulator.isAlternateBufferActive();
        for (int i = 0; i < amount; i++) {
            int rowResult = scrollOneRowForMode(event, up, mouseTracking, alternateBuffer);
            if (rowResult >= 0) {
                scrolledRows = true;
                scrolled |= rowResult > 0;
            }
        }
        if (scrolledRows) {
            // While the user is scrolled up, follow the text instead of the buffer:
            // onScreenUpdated() compensates mTopRow for the rows shifted out of the transcript
            // when it grows past the limit. Re-enable auto-scrolling at the bottom. One update
            // for the whole batch instead of one per row.
            mEmulator.setAutoScrollDisabled(mTopRow != 0);
        }
        // B6: a single invalidate (and a single awakenScrollBars) for the whole batch — previously
        // each of the ~mRows iterations (PageUp/PageDown, wheel macro) called invalidate() separately.
        if (scrolled) {
            // Start the worker request before the next draw. If the matching viewport is already
            // published by then, the frame paints in the same vsync instead of holding the old
            // frame for one callback.
            mEmulator.ensureViewportTopRow(mTopRow);
            awakenScrollBars();
            updateScrollbarThumbView();
            invalidate();
        }
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        if (mEmulator != null && event.isFromSource(InputDevice.SOURCE_MOUSE) && event.getAction() == MotionEvent.ACTION_SCROLL) {
            float axis = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
            if (axis == 0f) {
                return true;
            }

            // The wheel distance itself is applied immediately, exactly like a system list: in
            // pixels, through the same px -> rows quantization the finger-drag path uses, so
            // fractional deltas (precision touchpads) accumulate in the shared remainder instead
            // of being dropped.
            float px = -axis * mWheelScrollFactorPx + mScrollRemainder;
            int deltaRows = splitScrollPx(px);
            if (deltaRows != 0) {
                doScroll(event, deltaRows);
            }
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

    /**
     * The rubber band, straight from the shared model: {@code f(x) = M·sin((π/2)·x/L)} with
     * {@code M} = 20 % of the height snapped to whole rows and {@code L} derived from it.
     * Sign-preserving, clamped to {@code ±M}.
     */
    private float dampedOverdrag(float rawPx) {
        return ElasticOverdrag.damp(rawPx, getHeight(), overdragUnitPx());
    }

    private void setOverdragRaw(float rawPx) {
        if (!FiniteMath.isFinite(rawPx)) {
            rawPx = 0f;
        }
        rawPx = ElasticOverdrag.clampRaw(rawPx, getHeight(), overdragUnitPx());
        mOverdragRawPx = rawPx;
        final int px = Math.round(dampedOverdrag(rawPx));
        if (px == mOverdragPx) {
            return;
        }
        mOverdragPx = px;
        // The thumb's height is a function of this displacement, so it follows the spring for
        // free.
        updateScrollbarThumbView();
        // The offset moves every row AND vacates a strip at the edge, so a partial repaint is
        // not applicable here — a full frame is what doScroll() pays for an ordinary scroll too.
        invalidate();
    }

    /** True when the elastic over-drag may engage at all. */
    private boolean canOverdrag() {
        if (mEmulator == null || mRenderer == null) {
            return false;
        }
        if (mScrollbarDragging || isSelectingText()) {
            return false;
        }
        // Both mean the application owns the scroll position: there is no transcript to pull
        // against.
        if (mEmulator.isMouseTrackingActive() || mEmulator.isAlternateBufferActive()) {
            return false;
        }
        return mEmulator.getScreen().getActiveTranscriptRows() > 0;
    }

    private boolean isAtHistoryTop() {
        return mTopRow <= -mEmulator.getScreen().getActiveTranscriptRows();
    }

    private boolean isAtLiveBottom() {
        return mTopRow >= 0;
    }

    /**
     * Offer {@code dy} px of vertical drag to the rubber band and return what is left for real
     * scrolling.
     *
     * @param dy signed scroll delta in {@code onScroll} terms: {@code < 0} moves into history.
     *           Already includes {@link #mScrollRemainder}.
     * @return the part of {@code dy} that must still become rows; {@code 0} when the rubber band
     *         took all of it.
     */
    private float applyOverdrag(float dy) {
        if (!canOverdrag() || !FiniteMath.isFinite(dy)) {
            return dy;
        }
        // Axis of the pull: p > 0 = past the TOP of history, p < 0 = past the live BOTTOM.
        // distanceY is "distance scrolled", i.e. the negated finger movement, hence the sign flip.
        final float p = -dy;
        final float raw = mOverdragRawPx;
        final float target;        // new raw travel
        float rest = 0f;           // what survives as real scroll (in dy units)

        if (raw == 0f) {
            // Not pulling yet. The drag is split exactly at the boundary: the part that reaches
            // it still scrolls, the surplus starts the pull. Without the split a fast swipe would
            // hand its whole delta to doScroll(), which clamps at the edge, and lose up to one
            // event's worth of travel before the band picked the motion up — a visible hitch.
            rest = overdragBoundaryRest(p);
            if (Float.isNaN(rest)) {
                return dy; // ordinary scroll: the band is not involved
            }
            target = p + rest;
        } else if ((p > 0f) == (raw > 0f)) {
            target = raw + p;      // the finger is pulling further out over the same edge
        } else {
            // Returning: the first px pay the held travel back (in RAW space, so the finger
            // retraces the very same curve it stretched — position stays continuous), and only
            // the surplus becomes rows.
            final float returned = Math.min(Math.abs(raw), Math.abs(p));
            target = (raw > 0f) ? raw - returned : raw + returned;
            rest = dy + (raw > 0f ? -returned : returned);
        }

        // The finger takes the band away from the animations: otherwise they would keep writing
        // raw in parallel with it.
        cancelOverdragAnimators();
        mOverdragDragging = true;
        setOverdragRaw(target);
        // "Engaged" means stretched *right now*, not merely touched: a finger that pulled out and
        // came back to the boundary ends with raw == 0 and keeps its fling, which is the
        // ordinary-scroll case.
        mOverdragEngaged = mOverdragRawPx != 0f;
        return rest;
    }

    /**
     * Raw travel left after a drag crosses a transcript boundary, in {@code dy} units.
     *
     * @return the part of {@code p} that stays as real scroll, or {@link Float#NaN} when the drag
     *         has not reached an edge yet.
     */
    private float overdragBoundaryRest(float p) {
        if (p == 0f) {
            return Float.NaN;
        }
        final float ls = visualRowHeight();
        if (p > 0f) {
            final float toEdge = (mTopRow + mEmulator.getScreen().getActiveTranscriptRows()) * ls;
            return p > toEdge ? -toEdge : Float.NaN;
        }
        final float toEdge = -mTopRow * ls;
        return -p > toEdge ? toEdge : Float.NaN;
    }

    /**
     * A scroll impulse (a fling) hit a boundary. Convert the impact into a proportional
     * over-drag and release it immediately, so a hard flick slams the screen against its limit
     * instead of dying in a hard stop.
     *
     * @param edgeSign {@code +1} = top of history, {@code -1} = live bottom. Same sign as the
     *                 gesture velocity ({@code velocityY > 0} = into history).
     * @param velocity impact speed in px/s (magnitude; it is a norm, always {@code >= 0}).
     */
    private void absorbIntoOverdrag(int edgeSign, float velocity) {
        if (!canOverdrag() || !FiniteMath.isFinite(velocity)) {
            return;
        }
        // Thresholding, capping and the px/s -> dp/s conversion all happen inside the shared
        // model, so this surface answers a given gesture exactly as the session pager does, on
        // any screen density.
        if (!(ElasticOverdrag.absorbVelocity(velocity, mDensity) > 0f)) {
            releaseOverdrag();
            return;
        }
        // The impulse -> how far it stretches the band, AND how fast it gets there. The fly-out
        // starts at the very speed the content crossed the boundary with and is stopped by the
        // band alone, so a harder flick flies out faster as well as further — it is not a
        // one-frame jump to the peak.
        final ElasticOverdrag.Impact impact =
                ElasticOverdrag.impact(velocity, getHeight(), overdragUnitPx(), mDensity);
        startOverdragImpact(mOverdragRawPx, edgeSign, impact);
    }

    /**
     * Play the fly-out half of an impact: the band being stretched by the impulse that arrived,
     * sample by sample, at the speed that impulse actually had — then hand the stretch to the
     * return spring. Writing the peak in one frame is what made the bounce read wrong: only the
     * return was animated, so the outbound leg had no speed of its own.
     *
     * @param baseRaw  raw travel already held (a spring may have been interrupted mid-flight).
     * @param edgeSign {@code +1} = top of history, {@code -1} = live bottom.
     */
    private void startOverdragImpact(float baseRaw, int edgeSign, ElasticOverdrag.Impact impact) {
        cancelOverdragAnimators();
        if (impact == null || impact.durationMs <= 0L || !(impact.peakTravelPx() > 0f)) {
            setOverdragRaw(baseRaw);
            releaseOverdrag();
            return;
        }
        ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(impact.durationMs);
        // Linear: the samples ARE the timing. Any easing here would re-shape the motion the
        // integration just produced, i.e. undo the very thing this exists for.
        animator.setInterpolator(ElasticOverdrag.LINEAR);
        animator.addUpdateListener(animation -> {
            float progress = (Float) animation.getAnimatedValue();
            if (FiniteMath.isFinite(progress)) {
                setOverdragRaw(baseRaw + edgeSign * impact.travelAt(progress));
            }
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                mOverdragImpact = null;
                // The band is loaded — now release it. The spring starts from the peak the
                // fly-out actually reached, so the two halves meet exactly.
                releaseOverdrag();
            }
        });
        mOverdragImpact = animator;
        animator.start();
    }

    /** Finger lifted or gesture cancelled: spring whatever is held back to the boundary. */
    private void releaseOverdrag() {
        mOverdragDragging = false;
        if (mOverdragSpring != null) {
            return;
        }    // already on its way home
        if (mOverdragImpact != null) {
            return;
        }    // still being stretched; it will release itself
        final float raw = mOverdragRawPx;
        if (raw == 0f) {
            return;
        }
        startOverdragSpring(raw);
        // Safety net for invariant (3): if no path ever drove this to 0, one frame later this
        // will. It is posted (not run inline) because onFling can still be dispatched after
        // onUp and may legitimately keep the spring alive.
        removeCallbacks(mOverdragSettleRunnable);
        post(mOverdragSettleRunnable);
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
        if (!FiniteMath.isFinite(fromRaw) || fromRaw == 0f) {
            setOverdragRaw(0f);
            return;
        }
        ValueAnimator animator = ValueAnimator.ofFloat(fromRaw, 0f);
        animator.setDuration(ElasticOverdrag.SPRING_DURATION_MS);
        animator.setInterpolator(ElasticOverdrag.SPRING);
        animator.addUpdateListener(animation -> {
            float value = (Float) animation.getAnimatedValue();
            if (FiniteMath.isFinite(value)) {
                setOverdragRaw(value);
            }
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                mOverdragSpring = null;
                setOverdragRaw(0f);
            }
        });
        mOverdragSpring = animator;
        animator.start();
    }

    /** Quantize {@code px} of scroll into whole rows, leaving the sub-row part in {@link #mScrollRemainder}. */
    private int splitScrollPx(float px) {
        final float rowHeight = visualRowHeight();
        if (rowHeight <= 0f) {
            return 0;
        }
        int deltaRows = (int) (px / rowHeight);
        mScrollRemainder = px - deltaRows * rowHeight;
        return deltaRows;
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
        if (mOverdragSpring != null || mOverdragImpact != null || mOverdragDragging) {
            return;
        }
        if (mOverdragRawPx != 0f || mOverdragPx != 0) {
            resetOverdrag();
        }
    }

    // ── Interactive scrollbar helpers ──

    /** Check if a horizontal coordinate falls inside the scrollbar touch region. */
    private boolean isInScrollbarRegion(float x) {
        return x >= (getWidth() - mScrollbarWidth);
    }

    /** Check if a touch point is on or near the scrollbar thumb (within touch slop). */
    private boolean isOnThumb(float x, float y) {
        if (!isInScrollbarRegion(x)) {
            return false;
        }
        int range = getScrollbarRange();
        if (range <= 0) {
            return false;
        }
        RectF thumb = computeThumbRect();
        return y >= (thumb.top - mScrollbarThumbTouchSlop)
            && y <= (thumb.bottom + mScrollbarThumbTouchSlop);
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

    /**
     * Return the rectangle (in view coordinates) where the scrollbar thumb sits.
     * The track occupies the full view height; the thumb is positioned proportionally.
     */
    private RectF computeThumbRect() {
        int range = getScrollbarRange();
        if (range <= 0) {
            mThumbRect.setEmpty();
            return mThumbRect;
        }

        final float viewW = getWidth();
        final float viewH = getHeight();
        final float trackLeft = viewW - mScrollbarWidth;
        final float thumbW = mScrollbarWidth - 4; // 2px inset on each side

        // Fixed handle at rest; an over-drag squashes it toward a circle. The squash follows
        // the visible displacement, so it shares the band's cap and spring.
        final float restH = ScrollbarThumbGeometry.restHeight(mScrollbarThumbSizePx, viewH);
        final float diameter = ScrollbarThumbGeometry.circleDiameter(thumbW, restH);
        final float squash = ScrollbarThumbGeometry.squashFraction(mOverdragPx, maxOverdragPx());
        final float thumbH = ScrollbarThumbGeometry.height(restH, diameter, squash);

        float scrollFraction = (range + mTopRow) / (float) range; // 1 at bottom, 0 at top
        float thumbTop = ScrollbarThumbGeometry.top(scrollFraction, viewH, thumbH);

        mThumbRect.set(trackLeft + 2, thumbTop, trackLeft + 2 + thumbW, thumbTop + thumbH);
        return mThumbRect;
    }

    /**
     * Map a finger Y coordinate to the {@link #mTopRow} value, keeping the thumb
     * CENTRE glued under the finger (the user grabs the thumb by its centre, so the
     * centre — not the thumb's top edge — tracks the finger). Clamped to
     * [-getScrollbarRange(), 0].
     */
    private int fingerYtoTopRowCentered(float fingerY) {
        int range = getScrollbarRange();
        if (range <= 0) {
            return 0;
        }

        float viewH = getHeight();
        // A grab resets the over-drag, so the mapping always starts from the rest height.
        float thumbH = ScrollbarThumbGeometry.restHeight(mScrollbarThumbSizePx, viewH);
        float maxOffset = Math.max(viewH - thumbH, 1f);
        float center = fingerY - thumbH / 2f;
        float scrollFraction = clamp01(center / maxOffset);
        return (int) (scrollFraction * range - range);
    }

    @Override
    @SuppressLint("ClickableViewAccessibility")
    @TargetApi(23)
    public boolean onTouchEvent(MotionEvent event) {
        // A touch is not yet known to be a terminal gesture on ACTION_DOWN: the same gesture may
        // become a ViewPager2 session swipe, which reveals (or keeps) the overlay strip. Wait for
        // the release, which a pager swipe never delivers to this view (it gets ACTION_CANCEL), so
        // only a tap or a terminal scroll dismisses the strip here.
        if (event.getActionMasked() == MotionEvent.ACTION_UP) {
            notifyUserInteraction();
        }
        if (mEmulator == null) {
            // The placeholder ("new session") page hosts an intentionally unbound TerminalView
            // (no session yet). A bound view clears the parent ViewPager2's
            // requestDisallowInterceptTouchEvent(true) flag on ACTION_DOWN (see onDown), which is
            // what lets a horizontal session swipe be paged. The unbound view never reaches the
            // recognizer, so after a background→resume the leftover disallow flag would stick and
            // the right-swipe would just edge-overscroll instead of paging to the placeholder.
            // Reset it here for ACTION_DOWN so the placeholder page stays swipeable.
            if (event.getAction() == MotionEvent.ACTION_DOWN) {
                requestParentDisallowIntercept(false);
            }
            stopFlingAndClear();
            return true;
        }
        final int action = event.getAction();

        // ── Scrollbar drag handling ──
        // While dragging we consume all events; once the drag ends, the
        // gesture recognizer gets nothing so it won't interpret the
        // scrollbar gesture as a terminal scroll or long-press.
        if (isSinglePointerTerminalTouch(event) && handleScrollbarTouch(event, action)) {
            return true;
        }

        if (isSelectingText()) {
            updateFloatingToolbarVisibility(event);
            mGestureRecognizer.onTouchEvent(event);
            return true;
        }
        if (event.isFromSource(InputDevice.SOURCE_MOUSE) && handleMouseTouch(event, action)) {
            return true;
        }

        mGestureRecognizer.onTouchEvent(event);
        return true;
    }

    private boolean isSinglePointerTerminalTouch(MotionEvent event) {
        return !isSelectingText()
                && !event.isFromSource(InputDevice.SOURCE_MOUSE)
                && event.getPointerCount() == 1;
    }

    /** @return {@code true} when the scrollbar consumed the event. */
    private boolean handleScrollbarTouch(MotionEvent event, int action) {
        if (mScrollbarDragging) {
            switch (action) {
                case MotionEvent.ACTION_MOVE:
                    dragScrollbarTo(event.getY());
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    endScrollbarDrag();
                    return true;
                default:
                    return false;
            }
        }
        if (action == MotionEvent.ACTION_DOWN && isOnThumb(event.getX(), event.getY())) {
            beginScrollbarDrag(event.getY());
            return true;
        }
        return false;
    }

    private void dragScrollbarTo(float fingerY) {
        if (getScrollbarRange() <= 0) {
            return;
        }
        // Absolute mapping: lock the thumb centre to the current finger position. Identical to
        // the old incremental delta while the range is stable, but also stays glued to the finger
        // when the transcript grows under us — onScreenUpdated() recomputes mTopRow the same way
        // for held, stationary drags.
        mScrollbarDragStartRawY = fingerY;
        mTopRow = fingerYtoTopRowCentered(fingerY);
        // Ask the worker for this viewport before the invalidate below, so the drag can draw the
        // matching frame in the same vsync when the worker is keeping up.
        mEmulator.ensureViewportTopRow(mTopRow);
        notifyUserInteraction();
        // Same rule as scrollUp(): scrolled away from the bottom disables follow-to-bottom;
        // reaching the bottom again re-enables it. Without this the emulator still thinks
        // auto-scroll is on and new lines snap the view back to the bottom mid-drag.
        mEmulator.setAutoScrollDisabled(mTopRow != 0);
        updateScrollbarThumbView();
        invalidate();
    }

    private void endScrollbarDrag() {
        mScrollbarDragging = false;
        requestParentDisallowIntercept(false);
        updateScrollbarThumbView();
        invalidate();
    }

    private void beginScrollbarDrag(float fingerY) {
        stopFlingAndClear();
        // The handle maps the drag through its rest height, so drop a held pull first.
        // The content is already at the boundary, so it does not jump.
        resetOverdrag();
        requestParentDisallowIntercept(true);
        mScrollbarDragging = true;
        // Don't jump the thumb: grab the centre and map it straight to mTopRow,
        // so the thumb stays under the finger and new output doesn't slide it.
        mScrollbarDragStartRawY = fingerY;
        updateScrollbarThumbView();
        invalidate();
    }

    /** @return {@code true} when the mouse event must not reach the gesture recognizer. */
    private boolean handleMouseTouch(MotionEvent event, int action) {
        if (event.isButtonPressed(MotionEvent.BUTTON_SECONDARY)) {
            if (action == MotionEvent.ACTION_DOWN) {
                showContextMenu();
            }
            return true;
        }
        if (event.isButtonPressed(MotionEvent.BUTTON_TERTIARY)) {
            pastePrimaryClipboard();
            return false;
        }
        if (mEmulator.isMouseTrackingActive()) { // BUTTON_PRIMARY.
            switch (action) {
                case MotionEvent.ACTION_DOWN:
                case MotionEvent.ACTION_UP:
                    sendMouseEventCode(event, TerminalEmulator.MOUSE_LEFT_BUTTON, action == MotionEvent.ACTION_DOWN);
                    break;
                case MotionEvent.ACTION_MOVE:
                    sendMouseEventCode(event, TerminalEmulator.MOUSE_LEFT_BUTTON_MOVED, true);
                    break;
                default:
                    break;
            }
        }
        return false;
    }

    /** Paste the primary clipboard item, if the platform exposes one. */
    private void pastePrimaryClipboard() {
        ClipboardManager clipboardManager = (ClipboardManager) getContext().getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboardManager == null) {
            return;
        }
        ClipData clipData = clipboardManager.getPrimaryClip();
        if (clipData == null) {
            return;
        }
        ClipData.Item clipItem = clipData.getItemAt(0);
        if (clipItem == null) {
            return;
        }
        CharSequence text = clipItem.coerceToText(getContext());
        if (!TextUtils.isEmpty(text)) {
            mEmulator.paste(text.toString());
        }
    }

    @Override
    public boolean onKeyPreIme(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            cancelRequestAutoFill();
            if (isSelectingText()) {
                stopTextSelectionMode();
                return true;
            } else if (mClient.shouldBackButtonBeMappedToEscape()) {
                switch (event.getAction()) {
                    case KeyEvent.ACTION_DOWN:
                        return onKeyDown(keyCode, event);
                    case KeyEvent.ACTION_UP:
                        return onKeyUp(keyCode, event);
                    default: break;
                }
            }
        } else if (mClient.shouldUseCtrlSpaceWorkaround() &&
                   keyCode == KeyEvent.KEYCODE_SPACE && event.isCtrlPressed()) {
            /* ctrl+space does not work on some ROMs without this workaround.
               However, this breaks it on devices where it works out of the box. */
            return onKeyDown(keyCode, event);
        }
        return super.onKeyPreIme(keyCode, event);
    }

    /**
     * Key presses in software keyboards will generally NOT trigger this listener, although some
     * may elect to do so in some situations. Do not rely on this to catch software key presses.
     * Gboard calls this when shouldEnforceCharBasedInput() is disabled (InputType.TYPE_NULL) instead
     * of calling commitText(), with deviceId=-1. However, Hacker's Keyboard, OpenBoard, LG Keyboard
     * call commitText().
     *
     * This function may also be called directly without android calling it, like by
     * `TerminalExtraKeys` which generates a KeyEvent manually which uses {@link KeyCharacterMap#VIRTUAL_KEYBOARD}
     * as the device (deviceId=-1), as does Gboard. That would normally use mappings defined in
     * `/system/usr/keychars/Virtual.kcm`. You can run `dumpsys input` to find the `KeyCharacterMapFile`
     * used by virtual keyboard or hardware keyboard. Note that virtual keyboard device is not the
     * same as software keyboard, like Gboard, etc. Its a fake device used for generating events and
     * for testing.
     *
     * We handle shift key in `commitText()` to convert codepoint to uppercase case there with a
     * call to {@link Character#toUpperCase(int)}, but here we instead rely on getUnicodeChar() for
     * conversion of keyCode, for both hardware keyboard shift key (via effectiveMetaState) and
     * `mClient.readShiftKey()`, based on value in kcm files. This may result in different
     * behaviour depending on keyboard and android kcm files set for the InputDevice for the event
     * passed to this function. This will likely be an issue for non-english languages since
     * `Virtual.kcm` in english only by default or at least in AOSP.
     *
     * For fn key on hardware keyboard, android checks kcm files for hardware keyboards, which is
     * `Generic.kcm` by default, unless a vendor specific one is defined. The event passed will have
     * {@link KeyEvent#META_FUNCTION_ON} set. If the kcm file only defines a single character or unicode
     * code point `\\uxxxx`, then only one event is passed with that value. However, if kcm defines
     * a `fallback` key for fn or others, like `key DPAD_UP { ... fn: fallback PAGE_UP }`, then
     * android will first pass an event with original key `DPAD_UP` and {@link KeyEvent#META_FUNCTION_ON}
     * set. But this function will not consume it and android will pass another event with `PAGE_UP`
     * and {@link KeyEvent#META_FUNCTION_ON} not set, which will be consumed.
     *
     * Now there are some other issues as well, firstly ctrl and alt flags are not passed to
     * `getUnicodeChar()`, so modified key values in kcm are not used. Secondly, if the kcm file
     * for other modifiers like shift or fn define a non-alphabet, like { fn: '\u0015' } to act as
     * DPAD_LEFT, the `getUnicodeChar()` will correctly return `21` as the code point but action will
     * not happen because the `handleKeyCode()` function that transforms DPAD_LEFT to `\033[D`
     * escape sequence for the terminal to perform the left action would not be called since its
     * called before `getUnicodeChar()` and terminal will instead get `21 0x15 Negative Acknowledgement`.
     * The solution to such issues is calling `getUnicodeChar()` before the call to `handleKeyCode()`
     * if user has defined a custom kcm file, like done in POC mentioned in #2237. Note that
     * Hacker's Keyboard calls `commitText()` so don't test fn/shift with it for this function.
     * https://github.com/termux/termux-app/pull/2237
     * https://github.com/agnostic-apollo/termux-app/blob/terminal-code-point-custom-mapping/terminal-view/src/main/java/com/termux/view/TerminalView.java
     *
     * Key Character Map (kcm) and Key Layout (kl) files info:
     * https://source.android.com/devices/input/key-character-map-files
     * https://source.android.com/devices/input/key-layout-files
     * https://source.android.com/devices/input/keyboard-devices
     * AOSP kcm and kl files:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/data/keyboards
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/packages/InputDevices/res/raw
     *
     * KeyCodes:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/core/java/android/view/KeyEvent.java
     * https://cs.android.com/android/platform/superproject/+/master:frameworks/native/include/android/keycodes.h
     *
     * `dumpsys input`:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/services/inputflinger/reader/EventHub.cpp;l=1917
     *
     * Loading of keymap:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/services/inputflinger/reader/EventHub.cpp;l=1644
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/libs/input/Keyboard.cpp;l=41
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/libs/input/InputDevice.cpp
     * OVERLAY keymaps for hardware keyboards may be combined as well:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/libs/input/KeyCharacterMap.cpp;l=165
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/libs/input/KeyCharacterMap.cpp;l=831
     *
     * Parse kcm file:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/libs/input/KeyCharacterMap.cpp;l=727
     * Parse key value:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/libs/input/KeyCharacterMap.cpp;l=981
     *
     * `KeyEvent.getUnicodeChar()`
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/core/java/android/view/KeyEvent.java;l=2716
     * https://cs.android.com/android/platform/superproject/+/master:frameworks/base/core/java/android/view/KeyCharacterMap.java;l=368
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/core/jni/android_view_KeyCharacterMap.cpp;l=117
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/native/libs/input/KeyCharacterMap.cpp;l=231
     *
     * Keyboard layouts advertised by applications, like for hardware keyboards via #ACTION_QUERY_KEYBOARD_LAYOUTS
     * Config is stored in `/data/system/input-manager-state.xml`
     * https://github.com/ris58h/custom-keyboard-layout
     * Loading from apps:
     * https://cs.android.com/android/platform/superproject/+/master:frameworks/base/services/core/java/com/android/server/input/InputManagerService.java;l=1221
     * Set:
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/core/java/android/hardware/input/InputManager.java;l=89
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/core/java/android/hardware/input/InputManager.java;l=543
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:packages/apps/Settings/src/com/android/settings/inputmethod/KeyboardLayoutDialogFragment.java;l=167
     * https://cs.android.com/android/platform/superproject/+/master:frameworks/base/services/core/java/com/android/server/input/InputManagerService.java;l=1385
     * https://cs.android.com/android/platform/superproject/+/master:frameworks/base/services/core/java/com/android/server/input/PersistentDataStore.java
     * Get overlay keyboard layout
     * https://cs.android.com/android/platform/superproject/+/master:frameworks/base/services/core/java/com/android/server/input/InputManagerService.java;l=2158
     * https://cs.android.com/android/platform/superproject/+/android-11.0.0_r40:frameworks/base/services/core/jni/com_android_server_input_InputManagerService.cpp;l=616
     */
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (mEmulator == null) {
            return true;
        }
        notifyUserInteraction();
        if (isSelectingText()) {
            stopTextSelectionMode();
        }

        if (mClient.onKeyDown(keyCode, event, mTermSession)) {
            invalidate();
            return true;
        } else if (event.isSystem() && (!mClient.shouldBackButtonBeMappedToEscape() || keyCode != KeyEvent.KEYCODE_BACK)) {
            return super.onKeyDown(keyCode, event);
        } else if (event.getAction() == KeyEvent.ACTION_MULTIPLE && keyCode == KeyEvent.KEYCODE_UNKNOWN) {
            mTermSession.write(event.getCharacters());
            return true;
        } else if (keyCode == KeyEvent.KEYCODE_LANGUAGE_SWITCH) {
            return super.onKeyDown(keyCode, event);
        }
        return handleKeyDownCharacter(keyCode, event);
    }

    /** Resolve the modifier state and send the character produced by this key. */
    private boolean handleKeyDownCharacter(int keyCode, KeyEvent event) {
        final int metaState = event.getMetaState();
        final boolean controlDown = event.isCtrlPressed() || mClient.readControlKey();
        final boolean leftAltDown = (metaState & KeyEvent.META_ALT_LEFT_ON) != 0 || mClient.readAltKey();
        final boolean shiftDown = event.isShiftPressed() || mClient.readShiftKey();
        return sendKeyEventCharacter(keyCode, event, controlDown, leftAltDown, shiftDown);
    }

    private boolean sendKeyEventCharacter(int keyCode, KeyEvent event, boolean controlDown,
                                          boolean leftAltDown, boolean shiftDown) {
        int keyMod = buildKeyMod(event, controlDown, leftAltDown, shiftDown);
        // https://github.com/termux/termux-app/issues/731
        if (!event.isFunctionPressed() && handleKeyCode(keyCode, keyMod)) {
            return true;
        }

        // Read once: the extra-keys Fn button is one-shot, and the value is needed both for the
        // character lookup below and for the modifier set handed to the client.
        final boolean fnDown = mClient.readFnKey();
        final int effectiveMetaState = buildEffectiveMetaState(event, shiftDown, fnDown);
        int result = event.getUnicodeChar(effectiveMetaState);
        if (result == 0) {
            return false;
        }

        int oldCombiningAccent = mCombiningAccent;
        if ((result & KeyCharacterMap.COMBINING_ACCENT) != 0) {
            if (mCombiningAccent != 0)
            {
                inputCodePoint(event.getDeviceId(), mCombiningAccent, controlDown, leftAltDown, shiftDown, fnDown);
            }
            mCombiningAccent = result & KeyCharacterMap.COMBINING_ACCENT_MASK;
        } else {
            if (mCombiningAccent != 0) {
                int combinedChar = KeyCharacterMap.getDeadChar(mCombiningAccent, result);
                if (combinedChar > 0) {
                    result = combinedChar;
                }
                mCombiningAccent = 0;
            }
            inputCodePoint(event.getDeviceId(), result, controlDown, leftAltDown, shiftDown, fnDown);
        }

        if (mCombiningAccent != oldCombiningAccent) {
            invalidate();
        }

        return true;
    }

    private static int buildKeyMod(KeyEvent event, boolean controlDown, boolean leftAltDown, boolean shiftDown) {
        int keyMod = 0;
        if (controlDown) {
            keyMod |= KeyHandler.KEYMOD_CTRL;
        }
        if (event.isAltPressed() || leftAltDown) {
            keyMod |= KeyHandler.KEYMOD_ALT;
        }
        if (shiftDown) {
            keyMod |= KeyHandler.KEYMOD_SHIFT;
        }
        if (event.isNumLockOn()) {
            keyMod |= KeyHandler.KEYMOD_NUM_LOCK;
        }
        return keyMod;
    }

    private static int buildEffectiveMetaState(KeyEvent event, boolean shiftDown, boolean fnDown) {
        // Clear Ctrl since we handle that ourselves.
        int bitsToClear = KeyEvent.META_CTRL_MASK;
        final boolean rightAltDownFromEvent = (event.getMetaState() & KeyEvent.META_ALT_RIGHT_ON) != 0;
        if (!rightAltDownFromEvent) {
            // Let right Alt/Alt Gr be used to compose characters. Use left alt to send to
            // terminal (e.g. Left Alt+B to jump back a word), so remove it.
            bitsToClear |= KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON;
        }
        int effectiveMetaState = event.getMetaState() & ~bitsToClear;
        if (shiftDown) {
            effectiveMetaState |= KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON;
        }
        if (fnDown) {
            effectiveMetaState |= KeyEvent.META_FUNCTION_ON;
        }
        return effectiveMetaState;
    }

    /**
     * Input a code point, resolving the modifier state for it first.
     *
     * <p>The extra-keys Ctrl/Alt/Shift/Fn buttons are one-shot, so each of them is read exactly
     * once per code point here and the result is handed to
     * {@link TerminalViewClient#onCodePoint(int, boolean, boolean, boolean, boolean, TerminalSession)}.
     * That is the only chance the client gets to see them: a read clears the button, so a client
     * that read them itself would see them already spent.
     *
     * @param controlDownFromEvent Ctrl from the key event (or a committed control character).
     * @param leftAltDownFromEvent Left Alt from the key event.
     * @param shiftDownFromEvent Shift as already resolved by the caller — it is read (and spent) by
     *                           {@link #onKeyDown} and by the IME text path before reaching here.
     * @param fnDownFromEvent Fn as already resolved by the caller, for the same reason.
     */
    public void inputCodePoint(int eventSource, int codePoint, boolean controlDownFromEvent, boolean leftAltDownFromEvent,
                               boolean shiftDownFromEvent, boolean fnDownFromEvent) {
        if (mTermSession == null) {
            return;
        }
        notifyUserInteraction();

        // Ensure cursor is shown when a key is pressed down like long hold on (arrow) keys
        showCursorForInput();

        final boolean controlDown = controlDownFromEvent || mClient.readControlKey();
        final boolean altDown = leftAltDownFromEvent || mClient.readAltKey();
        final boolean shiftDown = shiftDownFromEvent || mClient.readShiftKey();
        final boolean fnDown = fnDownFromEvent || mClient.readFnKey();

        if (mClient.onCodePoint(codePoint, controlDown, altDown, shiftDown, fnDown, mTermSession)) {
            return;
        }

        if (controlDown) {
            codePoint = mapControlCodePoint(codePoint);
        }

        if (codePoint <= -1) {
            return;
        }
        // If not virtual or soft keyboard.
        if (eventSource > KEY_EVENT_SOURCE_SOFT_KEYBOARD) {
            codePoint = normalizeKeyboardCodePoint(codePoint);
        }
        // If left alt, send escape before the code point to make e.g. Alt+B and Alt+F work in readline:
        mTermSession.writeCodePoint(altDown, codePoint);
    }

    /**
     * Work around bluetooth keyboards sending funny unicode characters instead of the more normal
     * ones from ASCII that terminal programs expect - the desire to input the original characters
     * should be low.
     */
    private static int normalizeKeyboardCodePoint(int codePoint) {
        switch (codePoint) {
            case 0x02DC: // SMALL TILDE.
                return 0x007E; // TILDE (~).
            case 0x02CB: // MODIFIER LETTER GRAVE ACCENT.
                return 0x0060; // GRAVE ACCENT (`).
            case 0x02C6: // MODIFIER LETTER CIRCUMFLEX ACCENT.
                return 0x005E; // CIRCUMFLEX ACCENT (^).
            default:
                return codePoint;
        }
    }

    /** Map a printable code point to the C0 code Ctrl+key should send. */
    private static int mapControlCodePoint(int codePoint) {
        if (codePoint >= 'a' && codePoint <= 'z') {
            return codePoint - 'a' + 1;
        }
        if (codePoint >= 'A' && codePoint <= 'Z') {
            return codePoint - 'A' + 1;
        }
        return mapControlSymbol(codePoint);
    }

    private static int mapControlSymbol(int codePoint) {
        if (codePoint == ' ' || codePoint == '2') {
            return 0;
        }
        if (codePoint == '/') {
            // "Ctrl-/ sends 0x1f which is equivalent of Ctrl-_ since the days of VT102"
            // - http://apple.stackexchange.com/questions/24261/how-do-i-send-c-that-is-control-slash-to-the-terminal
            return TerminalConstants.Ascii.C0_MAX;
        }
        if (codePoint >= '3' && codePoint <= '7') {
            // '3'..'7' map to 27..31, same as '['..'_'.
            return codePoint - 24;
        }
        if (codePoint >= '[' && codePoint <= '_') {
            return codePoint - 64;
        }
        if (codePoint == '8') {
            return TerminalConstants.Ascii.DEL;
        }
        return codePoint;
    }

    /** Ensure cursor is shown when a key is pressed down like long hold on (arrow) keys. */
    private void showCursorForInput() {
        if (mEmulator != null) {
            mEmulator.setCursorBlinkState(true);
        }
    }

    /** Input the specified keyCode if applicable and return if the input was consumed. */
    public boolean handleKeyCode(int keyCode, int keyMod) {
        // Ensure cursor is shown when a key is pressed down like long hold on (arrow) keys
        if (mEmulator != null)
        {
            mEmulator.setCursorBlinkState(true);
        }

        if (handleKeyCodeAction(keyCode, keyMod))
        {
            return true;
        }

        TerminalEmulator term = mTermSession.getEmulator();
        String code = KeyHandler.getCode(keyCode, keyMod, term.isCursorKeysApplicationMode(), term.isKeypadApplicationMode());
        if (code == null) {
            return false;
        }
        mTermSession.write(code);
        return true;
    }

    public boolean handleKeyCodeAction(int keyCode, int keyMod) {
        boolean shiftDown = (keyMod & KeyHandler.KEYMOD_SHIFT) != 0;

        switch (keyCode) {
            case KeyEvent.KEYCODE_PAGE_UP:
            case KeyEvent.KEYCODE_PAGE_DOWN:
                // shift+page_up and shift+page_down should scroll scrollback history instead of
                // scrolling command history or changing pages
                if (shiftDown) {
                    long time = SystemClock.uptimeMillis();
                    MotionEvent motionEvent = MotionEvent.obtain(time, time, MotionEvent.ACTION_DOWN, 0, 0, 0);
                    doScroll(motionEvent, keyCode == KeyEvent.KEYCODE_PAGE_UP ? -mEmulator.mRows : mEmulator.mRows);
                    motionEvent.recycle();
                    return true;
                }
                break;
            default: break;
        }

       return false;
    }

    /**
     * Called when a key is released in the view.
     *
     * @param keyCode The keycode of the key which was released.
     * @param event   A {@link KeyEvent} describing the event.
     * @return Whether the event was handled.
     */
    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        // Do not return for KEYCODE_BACK and send it to the client since user may be trying
        // to exit the activity.
        if (mEmulator == null && keyCode != KeyEvent.KEYCODE_BACK) {
            return true;
        }

        if (mClient.onKeyUp(keyCode, event)) {
            invalidate();
            return true;
        } else if (event.isSystem()) {
            return super.onKeyUp(keyCode, event);
        }

        return true;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        updateSize();
        updateScrollbarThumbView();
    }

    /**
     * Publish this view's geometry to the attached session's pty again, even though neither the view
     * nor the session's emulator changed in the meantime.
     *
     * <p>Needed because the pty size belongs to the <em>session</em>, not to the window that shows
     * it. One session can be on screen in two views at once — the app's full-screen window and the
     * bubble's window, which is a second instance of the same activity — and each reports its own
     * size; the pty keeps whichever was written last. The window that comes back to the front has
     * normally not been laid out again (same view, same size), so {@link #onSizeChanged} never fires
     * and nothing re-reports it, while {@link #updateSize()}'s check compares against the
     * <em>session's</em> emulator, which the other window has meanwhile resized. The visible result
     * is a terminal left rendering at the other window's geometry.
     *
     * <p>Idempotent and free when nothing changed: {@link #updateSize()} only reaches the pty when
     * the size it computes differs from the session emulator's, so calling this on every resume
     * costs one comparison in the common case.
     *
     * <p>No-op when this view does not hold {@link #setSizeAuthority(boolean) size authority}: a
     * page landing under an unchanged index must not override the surface that currently owns the
     * session's grid.
     */
    public void reassertSessionSize() {
        if (mTermSession == null) {
            return;
        }
        if (!mSizeAuthority) {
            return;
        }
        // A view that has not been laid out yet has no meaningful column/row count to report, and a
        // renderer without font metrics would make the divisions inside updateSize() absurd.
        if (getWidth() == 0 || getHeight() == 0) {
            return;
        }
        if (mRenderer == null || mRenderer.mFontWidth <= 0 || mRenderer.mFontLineSpacing <= 0) {
            return;
        }
        updateSize();
        // updateSize() can clamp mTopRow here, outside onSizeChanged()/attachSession().
        updateScrollbarThumbView();
    }

    /** Check if the terminal size in rows and columns should be updated. */
    public void updateSize() {
        int viewWidth = getWidth();
        int viewHeight = getHeight();
        if (!canUpdateSize(viewWidth, viewHeight)) {
            return;
        }

        // The renderer keeps the raster metrics in pixels, but exposes both units in one value.
        // Read them once so the column/row arithmetic, the pty size and the grid offsets below
        // cannot drift into different units.
        final RasterMetrics metrics = resolveRasterMetrics();
        if (!hasUsableMetrics(metrics)) {
            return;
        }

        // Set to 80 and 24 if you want to enable vttest.
        int newColumns = TerminalGridGeometry.columnsForWidth(viewWidth, metrics.fontWidth);
        int newRows = TerminalGridGeometry.rowsForHeight(viewHeight, metrics.lineSpacing,
                metrics.lineSpacingAndAscent);

        final boolean sizeChanged = mEmulator == null
            || newColumns != mEmulator.mColumns || newRows != mEmulator.mRows;
        // Remember where we were: for a LIVE resize of the same session this keeps the viewport
        // stable instead of jumping to the bottom; after attachSession() this is 0 and the queued
        // restore below overrides it.
        final int previousTopRow = mTopRow;
        if (sizeChanged) {
            applyEmulatorSizeChange(newColumns, newRows, metrics, previousTopRow);
        }

        // Fill mode stretches the integer grid over the whole view; otherwise keep the historical
        // natural layout. Both modes use the same visual origin (top-left) so touch, damage and
        // rendering share one mapping. The natural fallback still leaves the vertical leftover at
        // the bottom and centres the horizontal leftover, exactly as before the option existed.
        //
        // The horizontal leftover is derived from the column count the renderer will actually lay
        // the row out with — mEmulator.mColumns — not from the one just computed for the pty.
        // The two differ whenever this view does not hold size authority (the bubble window, or an
        // offscreen pager page, resized the session), and placing the grid for a count the renderer
        // does not use is what let the grid and the painted area disagree.
        final int layoutColumns = (mEmulator != null) ? mEmulator.mColumns : newColumns;
        final int layoutRows = (mEmulator != null) ? mEmulator.mRows : newRows;
        final int gridChanges = applyGridGeometry(viewWidth, viewHeight, layoutColumns, layoutRows,
                metrics.fontWidth, metrics.lineSpacing);

        // One invalidate for every reason: a geometry change, a mode switch or an offset change
        // all mean "the surface no longer matches the layout", and a full repaint repairs it.
        if (sizeChanged || gridChanges != 0) {
            invalidate();
        }
    }

    private boolean canUpdateSize(int viewWidth, int viewHeight) {
        return viewWidth != 0 && viewHeight != 0 && mTermSession != null;
    }

    private static boolean hasUsableMetrics(RasterMetrics metrics) {
        return metrics.fontWidth > 0f && metrics.lineSpacing > 0;
    }

    private RasterMetrics resolveRasterMetrics() {
        final TerminalMetrics metrics = mRenderer.getMetrics();
        if (metrics != null) {
            return new RasterMetrics(metrics.fontWidthPx, metrics.lineSpacingPx,
                    metrics.lineSpacingAndAscentPx, metrics.cellWidthPx());
        }
        return new RasterMetrics(mRenderer.getFontWidth(), mRenderer.getFontLineSpacing(),
                mRenderer.mFontLineSpacingAndAscent, (int) mRenderer.getFontWidth());
    }

    private void applyEmulatorSizeChange(int newColumns, int newRows, RasterMetrics metrics,
                                         int previousTopRow) {
        stopFlingAndClear();
        // TerminalSession.updateSize() is not free: it issues JNI.setPtyWindowSize (an ioctl on
        // the pty) unconditionally. On a pager (re)bind mEmulator is null here — attachSession()
        // has just dropped it — while the session's OWN emulator is already the right size, so
        // without this check every page bind pays for an ioctl that changes nothing. That bind
        // is not a rare event: the trailing placeholder is re-armed one frame after a commit,
        // i.e. inside the settle of the swipe that opened the tab. TerminalEmulator.resize()
        // already early-outs on an unchanged size, so skipping the call is behaviour-preserving.
        final TerminalEmulator sessionEmulator = mTermSession.getEmulator();
        if (sessionEmulator == null) {
            // initializeEmulator(): the fork of the shell process. It creates the pty rather than
            // claiming one, so it is never gated — refusing it leaves the session with no pty.
            mTermSession.updateSize(newColumns, newRows, metrics.cellWidthPx, metrics.lineSpacing);
        } else if (mSizeAuthority
                && !sessionEmulator.hasSize(newColumns, newRows, metrics.cellWidthPx, metrics.lineSpacing)) {
            // A claim on a session this view does not own. Skipped while another page or window is
            // the one presenting it, so the view renders the session as it is until it is
            // handed the session, which republishes.
            mTermSession.updateSize(newColumns, newRows, metrics.cellWidthPx, metrics.lineSpacing);
        }
        mEmulator = mTermSession.getEmulator();
        // The source view is handed over: this client is shared by every pager page, so a
        // handler that means "the emulator that just appeared" must act on THIS view, never on
        // the activity's selected one — see TerminalViewClient#onEmulatorSet.
        mClient.onEmulatorSet(this);

        if (mTerminalCursorBlinkerRunnable != null)
        {
            mTerminalCursorBlinkerRunnable.setEmulator(mEmulator);
        }

        int liveRows = mEmulator.getScreen().getActiveTranscriptRows();
        mTopRow = Math.max(-liveRows, Math.min(0, previousTopRow));
        // A pager (re)bind queued a per-session scroll position — it wins over the
        // carry-over above.
        consumePendingScrollRestore();
        scrollTo(0, 0);
    }

    private int applyGridGeometry(int viewWidth, int viewHeight, int layoutColumns, int layoutRows,
                                  float fontWidth, int fontLineSpacing) {
        final TerminalGridGeometry.FillGeometry fill = mStretchGlyphGrid
            ? TerminalGridGeometry.fill(viewWidth, viewHeight, layoutColumns, layoutRows,
                fontWidth, fontLineSpacing)
            : null;

        final boolean stretching = fill != null;
        final float newVisualCellWidth = stretching ? fill.cellWidth : fontWidth;
        final float newVisualRowHeight = stretching ? fill.rowHeight : fontLineSpacing;
        final float newGridScaleX = stretching ? fill.scaleX : 1f;
        final float newGridScaleY = stretching ? fill.scaleY : 1f;
        final float newGridOffsetX = stretching
                ? 0f
                : Math.round(Math.max(0f, (viewWidth - layoutColumns * fontWidth) / 2f));
        final float newGridOffsetY = 0f;

        final boolean modeChanged = stretching != mUseVisualGrid;
        final boolean scaleChanged = gridScaleChanged(newVisualCellWidth, newVisualRowHeight,
                newGridScaleX, newGridScaleY);
        final boolean gridOffsetChanged = gridOffsetChanged(newGridOffsetX, newGridOffsetY);

        mUseVisualGrid = stretching;
        mVisualCellWidth = newVisualCellWidth;
        mVisualRowHeight = newVisualRowHeight;
        mGridScaleX = newGridScaleX;
        mGridScaleY = newGridScaleY;
        mGridOffsetX = newGridOffsetX;
        mGridOffsetY = newGridOffsetY;

        resetMotionForGeometryChange(scaleChanged, modeChanged);
        return gridChangeFlags(modeChanged, scaleChanged, gridOffsetChanged);
    }

    private boolean gridScaleChanged(float cellWidth, float rowHeight, float scaleX, float scaleY) {
        return cellWidth != mVisualCellWidth
            || rowHeight != mVisualRowHeight
            || scaleX != mGridScaleX
            || scaleY != mGridScaleY;
    }

    private boolean gridOffsetChanged(float offsetX, float offsetY) {
        return offsetX != mGridOffsetX || offsetY != mGridOffsetY;
    }

    private void resetMotionForGeometryChange(boolean scaleChanged, boolean modeChanged) {
        if (!scaleChanged && !modeChanged) {
            return;
        }
        // A fling position is stored in the old row pitch. Rebasing it at the new pitch keeps
        // the content anchored instead of letting it jump; an over-drag is also a distance in
        // old rows, so drop it rather than applying it at the wrong scale.
        if (mFlingRawVelocity > 0f || !mScroller.isFinished()) {
            stopFlingAndClear();
        }
        if (mOverdragRawPx != 0f || mOverdragPx != 0) {
            resetOverdrag();
        }
    }

    private static int gridChangeFlags(boolean modeChanged, boolean scaleChanged, boolean offsetChanged) {
        return (modeChanged ? GRID_CHANGE_MODE : 0)
            | (scaleChanged ? GRID_CHANGE_SCALE : 0)
            | (offsetChanged ? GRID_CHANGE_OFFSET : 0);
    }

    /** Raster metrics resolved once per {@link #updateSize()} so all callers use the same units. */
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

    private static final int GRID_CHANGE_MODE = 1;
    private static final int GRID_CHANGE_SCALE = 2;
    private static final int GRID_CHANGE_OFFSET = 4;

    @Override
    protected void onDraw(Canvas canvas) {
        if (mEmulator == null) {
            // Use the static COLOR_SCHEME's default background as a placeholder while no emulator
            // is attached. This avoids a hardcoded 0XFF000000 being shown during the gap between
            // activity recreation (recreate / system day-night swap) and session reattachment,
            // which would otherwise flash black independent of the current night mode.
            //
            // The placeholder matches the configured transparency too, so enabling the wallpaper
            // never flashes a solid colour over it on every recreate.
            final int placeholderBg = TerminalColors.COLOR_SCHEME.mDefaultColors[TextStyle.COLOR_INDEX_BACKGROUND];
            final int alpha = Math.round(255f * (100 - mBackgroundTransparencyPercent) / 100f);
            canvas.drawColor(alpha >= 255 ? placeholderBg : ((placeholderBg & 0x00FFFFFF) | (alpha << 24)),
                PorterDuff.Mode.SRC);
        } else {
            int[] sel = mDefaultSelectors;
            if (mTextSelectionCursorController != null) {
                mTextSelectionCursorController.getSelectors(sel);
            }

            // The framework clips the canvas to the invalidated region. If that region covers the
            // whole view this is a full repaint; otherwise a partial (dirty-rows) repaint. Using the
            // clip as the source of truth is safe: if the clip is looser than expected we simply
            // render a few extra rows, never produce artifacts.
            //
            // The renderer's per-row skip additionally needs to know that the surface outside the
            // clip already holds the correct terminal content (mPixelsValid). Until the view has
            // done a true full-frame repaint at least once since the last structural event, the
            // outside rows may not hold valid pixels at all (e.g. first frame on a newly paged-in
            // pager page, transparent-scheme change, post-attach before a full draw) and skipping
            // them would leave them transparent/black. In that case we ask the renderer to draw
            // every visible row and schedule a full invalidate so the next frame is a true
            // full-clip draw that validates the rest.
            boolean hasClip = canvas.getClipBounds(mClipBounds);
            boolean isFullClip = isFullRepaintOrNoClip(hasClip);
            // A requested full-width row band that arrives horizontally clipped means an ancestor
            // cut part of every dirty row out of this frame. Treat the surface as unknown: draw
            // all visible rows inside the clip (the renderer then leaves the dirty set alone) and
            // request the missing side bands, so the partial frame cannot validate stale pixels.
            if (isClippedFullWidthDamage(isFullClip)) {
                mPixelsValid = false;
            }
            mPendingFullWidthDamage = false;
            Rect dirtyRect = dirtyRectFor(isFullClip);
            // With the surface still "unknown" this frame painted every visible row, but only
            // inside the clip. Whatever the clip left out still holds the pixels of an older
            // frame, and nothing else will come for it: no program output, no cursor blink, no
            // user interaction. A plain invalidate() cannot do that job — the next frame is
            // clipped exactly like this one for as long as an ancestor keeps part of the view
            // off-screen (the tab pager translates its RecyclerView while a tab settles, and its
            // overscroll spring can hold a few pixels afterwards), and a request dropped for being
            // off-screen is never retried. Losing the per-row skip meanwhile is the correct
            // degradation: dirtyRect stays null, so every visible row is drawn — same pixels, just
            // no optimization.
            boolean needUncoveredRecovery = needsUncoveredRecovery(isFullClip);
            // C1: keep mTopRow inside the live buffer before drawing — the emulator may have
            // switched to the alternate screen or cleared the transcript since the last
            // onScreenUpdated(), and render() would otherwise read rows below the history
            // (IllegalArgumentException from externalToInternalRow).
            final int minTopRow = -mEmulator.getScreen().getActiveTranscriptRows();
            if (mTopRow < minTopRow) {
                mTopRow = minTopRow;
            }
            // The Ghostty worker owns the visible viewport. Ask it for the rows this frame is
            // about to read; while a request is in flight the adapter serves the overlap it has.
            mEmulator.ensureViewportTopRow(mTopRow);
            final int publishedTopRow = mEmulator.getPublishedTopRow();
            final boolean viewportPending = !mEmulator.hasCurrentPublishedViewport(mTopRow);
            int renderTopRow = mTopRow;
            if (viewportPending) {
                if (publishedTopRow == Integer.MIN_VALUE) {
                    // No screen has been published yet. There are no rows to hold on to.
                    return;
                }
                // Drawing the old snapshot at the new mTopRow would read every newly exposed
                // edge row as blank, which is the black band that used to sit at the top or
                // bottom during a scroll. Redraw the snapshot at its own top row instead and
                // let the frame callback invalidate us when the requested viewport arrives.
                renderTopRow = publishedTopRow;
                dirtyRect = null;
            }

            // The renderer works in natural font coordinates; the canvas scale maps its output
            // onto the visual grid. xOffset, yOffset and viewWidth stay natural, while the
            // dirty rectangle stays in view coordinates and the renderer maps it with the
            // visual row pitch in stretched mode.
            final float naturalXOffset = mGridOffsetX / mGridScaleX;
            final float naturalYOffset = glyphYOffset() / mGridScaleY
                - mRenderer.mFontLineSpacingAndAscent;
            // Ceil, not round: in fill mode this is the natural width of the grid, and rounding
            // down would make the renderer's right-edge clip a fraction of a pixel short of the
            // view. The extra sub-pixel is clipped by the canvas and keeps the last cell intact.
            final int naturalViewWidth = mGridScaleX == 1f
                ? getWidth() : (int) Math.ceil(getWidth() / mGridScaleX);
            mRenderer.render(mEmulator, canvas, renderTopRow, sel[0], sel[1], sel[2], sel[3],
                naturalXOffset, naturalYOffset, naturalViewWidth, dirtyRect,
                mPixelsValid, true, mGridScaleX, mGridScaleY, mUseVisualGrid);
            // A full-clip frame really did paint every visible row — the surface now holds the
            // correct pixels for them, so the next partial repaint can safely skip non-dirty rows.
            // It is also the only moment it's safe to drop the dirty set wholesale: rows outside a
            // partial clip keep their bits so they get redrawn on the next full reveal. The
            // renderer already cleared per-row bits as each row was drawn.
            if (isFullClip) {
                mPixelsValid = true;
                mUncoveredRecoveryClip.setEmpty();
                mEmulator.getScreen().clearDirtyState();
            }

            // Text selection handles are only meaningful on a full repaint: while selecting,
            // repaintAfterUpdate() forces full repaints (and invalidateCursorCell() falls back to a
            // full invalidate), so renderTextSelection() would never have a partial clip anyway.
            if (dirtyRect == null) {
                renderTextSelection();
            }

            // The scrollbar track sits on the full-width right edge, and invalidateRowRange() uses
            // invalidate(0, top, getWidth(), bottom) — a full-width band. That band always covers the
            // scrollbar zone, and render() fills it with the background color, wiping any scrollbar
            // pixels in it. So drawScrollbar() must run on every frame (even partial ones) to restore
            // the thumb; gating it to full repaints would gouge the thumb out on each partial repaint.
            drawScrollbar(canvas);

            if (needUncoveredRecovery) {
                requestUncoveredRegion(mClipBounds);
            }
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
        return (isFullClip || !mPixelsValid) ? null : mClipBounds;
    }

    private boolean needsUncoveredRecovery(boolean isFullClip) {
        return !isFullClip && !mPixelsValid;
    }

    /**
     * Ask the framework to repaint the part of this view that {@code clip} left out, so that a
     * frame drawn into a partial clip cannot leave the rest of the surface holding an older
     * frame's pixels.
     *
     * <p>The request is dropped when a frame arrives whose clip is identical to the one the
     * previous request was made for: the view is then clipped in exactly the same way by
     * something outside its control, asking again would produce another identical frame, and
     * the per-row skip is simply given up ({@link #mPixelsValid} stays false, which costs a
     * few extra row draws per frame and nothing else). A clip that <em>does</em> change —
     * the pager settling, the view being scrolled or re-laid-out — re-arms the
     * request, and the next frame covers strictly more of the view.</p>
     *
     * <p>Note this deliberately does not call {@link #invalidate()}: that would clear
     * {@link #mPixelsValid} (correctly, for a full repaint) but also re-arm this bookkeeping,
     * so the two requests would chase each other. Partial invalidations leave the rest of the
     * surface alone, which is exactly what is being asked for here.</p>
     */
    private void requestUncoveredRegion(Rect clip) {
        if (mUncoveredRecoveryClip.equals(clip)) {
            return;
        }
        mUncoveredRecoveryClip.set(clip);
        final int width = getWidth();
        final int height = getHeight();
        // The complement of the clip inside the view bounds, as up to four full-length bands.
        // They may overlap at the corners, which is harmless: invalidation regions are unioned
        // anyway.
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
        updateScrollbarThumbView();
        // The thumb View invalidates itself; only the fallback canvas needs a full repaint.
        if (mScrollbarThumbView == null) {
            invalidate();
        }
    }

    /** Sets the sibling View that carries the thumb shadow; null restores the canvas thumb. */
    public void setScrollbarThumbView(@Nullable View scrollbarThumbView) {
        if (mScrollbarThumbView == scrollbarThumbView) {
            return;
        }
        if (mScrollbarThumbView != null) {
            mScrollbarThumbView.setVisibility(View.INVISIBLE);
        }
        mScrollbarThumbView = scrollbarThumbView;
        if (scrollbarThumbView != null) {
            mScrollbarThumbDrawable.coloursChanged();
            scrollbarThumbView.setBackground(mScrollbarThumbDrawable);
            scrollbarThumbView.setClickable(false);
            scrollbarThumbView.setFocusable(false);
            scrollbarThumbView.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO);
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

    /** Positions the thumb View to match the canvas thumb's rect. */
    private void updateScrollbarThumbView() {
        final View thumb = mScrollbarThumbView;
        if (thumb == null) {
            return;
        }
        if (!hasThumbGeometry(thumb)) {
            hideThumb(thumb);
            return;
        }

        final RectF thumbRect = computeThumbRect();
        final float viewHeight = getHeight();
        // The box stays at the rest height; only the capsule and its outline shrink, so a pull
        // never triggers a pager layout.
        final float restHeight = ScrollbarThumbGeometry.restHeight(
            mScrollbarThumbSizePx, viewHeight);
        final int width = Math.round(thumbRect.width());
        final int boxHeight = Math.round(restHeight);
        if (!hasVisibleThumbSize(width, boxHeight, thumbRect)) {
            hideThumb(thumb);
            return;
        }

        applyThumbLayoutParams(thumb, width, boxHeight);

        // Glue the box to the end the pull came from: the top box already starts at 0, and the
        // bottom box must stay at the bottom edge while the capsule shrinks inside it.
        final boolean anchoredToBottom = mOverdragPx < 0;
        final float boxTop = anchoredToBottom ? viewHeight - restHeight : thumbRect.top;
        mScrollbarThumbDrawable.setDragging(mScrollbarDragging);
        mScrollbarThumbDrawable.setShape(Math.round(thumbRect.height()), anchoredToBottom);

        final float left = getX() + thumbRect.left;
        final float top = getY() + boxTop;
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

    private static boolean hasVisibleThumbSize(int width, int boxHeight, RectF thumbRect) {
        return width > 0 && boxHeight > 0 && thumbRect.height() > 0f;
    }

    private static void hideThumb(View thumb) {
        if (thumb.getVisibility() != View.INVISIBLE) {
            thumb.setVisibility(View.INVISIBLE);
        }
    }

    private static void showThumb(View thumb) {
        if (thumb.getVisibility() != View.VISIBLE) {
            thumb.setVisibility(View.VISIBLE);
        }
    }

    private static void applyThumbLayoutParams(View thumb, int width, int boxHeight) {
        final ViewGroup.LayoutParams params = thumb.getLayoutParams();
        if (params == null) {
            thumb.setLayoutParams(new ViewGroup.LayoutParams(width, boxHeight));
            return;
        }
        if (params.width != width || params.height != boxHeight) {
            params.width = width;
            params.height = boxHeight;
            thumb.setLayoutParams(params);
        }
    }

    /**
     * Background of {@link #mScrollbarThumbView}. The View keeps its rest height; this drawable
     * reports only the capsule as its bounds, so the shadow follows the squash without a layout.
     * GradientDrawable's fill/stroke inset and outline alpha are kept, matching the old thumb.
     */
    private final class ScrollbarThumbDrawable extends GradientDrawable {
        private final Rect mFullBounds = new Rect();
        /** Current capsule height in px; one pixel above the circle diameter at full squash. */
        private int mShapeHeight;
        /** True while the capsule is pressed against the bottom end of the track. */
        private boolean mAnchoredToBottom;
        /** Mirrors the enclosing drag state; the fill/stroke colours change with it. */
        private boolean mDragging;

        /** Switch between the resting and the active colour set. */
        void setDragging(boolean dragging) {
            if (dragging == mDragging) {
                return;
            }
            mDragging = dragging;
            coloursChanged();
        }

        /** Repaint the capsule and rebuild the shadow, whose alpha follows the fill. */
        void coloursChanged() {
            setColor(scrollbarThumbFillColor());
            setStroke(mDragging ? 0
                : Math.max(1, Math.round(mScrollbarThumbStrokePaint.getStrokeWidth())),
                scrollbarThumbStrokeColor());
            invalidateOutline();
        }

        /**
         * Set the capsule geometry. Deliberately a no-op when nothing changed: the drag updates
         * the shape on every whole-pixel step, and an unchanged shape must not invalidate.
         */
        void setShape(int heightPx, boolean anchoredToBottom) {
            if (heightPx == mShapeHeight && anchoredToBottom == mAnchoredToBottom) {
                return;
            }
            mShapeHeight = heightPx;
            mAnchoredToBottom = anchoredToBottom;
            applyShapeBounds();
            invalidateSelf();
            invalidateOutline();
        }

        @Override
        public void setBounds(int left, int top, int right, int bottom) {
            final int width = right - left;
            final boolean widthChanged = mFullBounds.width() != width;
            mFullBounds.set(left, top, right, bottom);
            // The radius follows the View width, as it did when the whole View was the capsule.
            if (widthChanged) {
                setCornerRadius(Math.max(0, width) / 2f);
            }
            applyShapeBounds();
            invalidateOutline();
        }

        /** Replaces the framework's full-View bounds with the capsule's current rectangle. */
        private void applyShapeBounds() {
            final int height = Math.min(mShapeHeight, mFullBounds.height());
            if (height <= 0) {
                super.setBounds(0, 0, 0, 0);
                return;
            }
            final int top = mAnchoredToBottom ? mFullBounds.bottom - height : mFullBounds.top;
            super.setBounds(mFullBounds.left, top, mFullBounds.right, top + height);
        }

        private void invalidateOutline() {
            if (getCallback() instanceof View) {
                ((View) getCallback()).invalidateOutline();
            }
        }
        private ScrollbarThumbDrawable() {}
    }

    /** Whether the finger is on the thumb; cleared by our own ACTION_UP, so read it before that. */
    public boolean isScrollbarDragging() {
        return mScrollbarDragging;
    }

    /**
     * Draw the interactive scrollbar thumb on the right edge of the view. The thumb colour is
     * pre-computed by the app layer, falling back to a scheme-derived computation when the
     * setter has not been called yet (e.g. before the activity fully wires up).
     */
    private void drawScrollbar(Canvas canvas) {
        // The real thumb View owns drawing in this mode.
        if (mScrollbarThumbView != null) {
            clearThumbExtent();
            return;
        }
        int range = getScrollbarRange();
        if (range <= 0) {
            // E3: no thumb was painted, so a later thumb-only repaint has no old position to
            // restore. Record that explicitly rather than leaving a stale rect behind.
            clearThumbExtent();
            return;
        }

        RectF thumbRect = computeThumbRect();
        if (thumbRect.width() <= 0 || thumbRect.height() <= 0) {
            clearThumbExtent();
            return;
        }
        // F3: on a partial frame the canvas is clipped, and a clip that does not reach the thumb
        // means nothing was painted here — yet the position used to be recorded anyway. The next
        // invalidateScrollbarBand() then saw "same top/bottom" and returned early, leaving the
        // pixels of the *older* position on screen with nothing scheduled to replace them: a
        // ghost thumb that survived until the next full frame (i.e. indefinitely in follow-text
        // mode, where E1 draws no full frames at all).
        //
        // quickReject() is the exact test: true when the shape cannot intersect the clip.
        if (canvas.quickReject(thumbRect, Canvas.EdgeType.AA)) {
            return;
        }

        // E3: remember where the thumb landed. Rounded *outward* so the saved band never cuts
        // into a row the anti-aliased edge of the thumb touched.
        mLastThumbTop = (int) Math.floor(thumbRect.top);
        mLastThumbBottom = (int) Math.ceil(thumbRect.bottom);

        int color = scrollbarThumbFillColor();

        Paint paint = mScrollbarDragging ? mScrollbarThumbActivePaint : mScrollbarThumbPaint;
        paint.setColor(color);
        // Follow the smaller side so the handle stays a capsule; at full squash the straight
        // side is one pixel.
        float radius = ScrollbarThumbGeometry.cornerRadius(
            thumbRect.width(), thumbRect.height());
        canvas.drawRoundRect(thumbRect, radius, radius, paint);

        if (!mScrollbarDragging) {
            mScrollbarThumbStrokePaint.setColor(scrollbarThumbStrokeColor());
            canvas.drawRoundRect(thumbRect, radius, radius, mScrollbarThumbStrokePaint);
        }
    }

    private int scrollbarThumbFillColor() {
        if (mScrollbarColorsSet) {
            return mScrollbarDragging ? mScrollbarActiveColor : mScrollbarInactiveColor;
        }
        return fallbackScrollbarColor(mScrollbarDragging ? 0x1F : 0x0D);
    }

    private int scrollbarThumbStrokeColor() {
        return mScrollbarColorsSet ? mScrollbarActiveColor : fallbackScrollbarColor(0x1F);
    }

    /** Fallback: derive a scrollbar colour from the terminal scheme background on-the-fly (old behaviour). */
    private static int fallbackScrollbarColor(int alpha) {
        int bg = TerminalColors.COLOR_SCHEME.mDefaultColors[TextStyle.COLOR_INDEX_BACKGROUND];
        boolean isLight = TerminalColors.getPerceivedBrightnessOfColor(bg) >= TerminalColors.LIGHT_BACKGROUND_BRIGHTNESS_THRESHOLD;
        int base = isLight ? 0x000000 : 0xFFFFFF;
        return (alpha << 24) | base;
    }

    /** Forget the last painted thumb extent ({@link #NO_THUMB}) so a later repaint restores nothing. */
    private void clearThumbExtent() {
        mLastThumbTop = NO_THUMB;
        mLastThumbBottom = NO_THUMB;
    }

    /** Clamp {@code fraction} into {@code [0, 1]}. */
    private static float clamp01(float fraction) {
        if (fraction < 0f) {
            return 0f;
        }
        if (fraction > 1f) {
            return 1f;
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
        if (cx > mEmulator.mColumns) {
            cx = mEmulator.mColumns;
        }
        return Math.round(cx * visualCellWidth() + mGridOffsetX);
    }

    public int getPointY(int cy) {
        return Math.round((cy - mTopRow) * visualRowHeight() + glyphYOffset());
    }

    public int getTopRow() {
        return mTopRow;
    }

    public void setTopRow(int mTopRow) {
        this.mTopRow = mTopRow;
        updateScrollbarThumbView();
    }

    /** @return number of active transcript rows of the attached emulator, or 0. */
    public int getScrollTranscriptRows() {
        return (mEmulator == null) ? 0 : mEmulator.getScreen().getActiveTranscriptRows();
    }

    /**
     * Bounds the scrollbar thumb would occupy in this view for {@code emulator}'s transcript and
     * the given scroll position, in this view's coordinates.
     *
     * <p>The view's own emulator is not touched: this lets a closing overview resolve the
     * destination thumb of a page that is not bound yet, using the same size, density and
     * scrollbar geometry the page will have after it lands. The proportional remap of
     * {@link #applyScrollRestore(int, int)} is applied when the saved transcript size differs
     * from the live one, so the result matches the thumb after the page restores its scroll
     * position. Pass {@code 0} for {@code savedTranscriptRows} when {@code topRow} is already
     * live.</p>
     *
     * @return false when the emulator has no transcript to scroll or this view has no size.
     */
    public boolean computeScrollbarThumbBounds(@Nullable TerminalEmulator emulator,
                                               int topRow, int savedTranscriptRows,
                                               @NonNull RectF out) {
        out.setEmpty();
        if (emulator == null || getWidth() <= 0 || getHeight() <= 0) {
            return false;
        }
        final int liveRows = emulator.getScreen().getActiveTranscriptRows();
        if (liveRows <= 0) {
            return false;
        }

        final int row = resolveRestoredTopRow(topRow, savedTranscriptRows, liveRows);
        final float viewWidth = getWidth();
        final float viewHeight = getHeight();
        final float trackLeft = viewWidth - mScrollbarWidth;
        final float thumbWidth = mScrollbarWidth - 4; // 2px inset on each side
        final float restHeight = ScrollbarThumbGeometry.restHeight(
                mScrollbarThumbSizePx, viewHeight);
        final float scrollFraction = (liveRows + row) / (float) liveRows;
        final float thumbTop = ScrollbarThumbGeometry.top(
                scrollFraction, viewHeight, restHeight);
        out.set(trackLeft + 2, thumbTop, trackLeft + 2 + thumbWidth, thumbTop + restHeight);
        return !out.isEmpty();
    }

    /**
     * Queue a scroll position to be restored as soon as the emulator and the view
     * size are ready. Safe to call before attach/layout: the value is applied in
     * updateSize() when the emulator is (re)created. Applying is idempotent.
     *
     * @param topRow               saved mTopRow (0 = follow bottom, negative = scrolled up).
     * @param savedTranscriptRows  activeTranscriptRows() at save time; when the live
     *                             transcript size differs at restore time (reflow / more
     *                             output since), the position is remapped proportionally.
     */
    public void queueScrollRestore(int topRow, int savedTranscriptRows) {
        if (mEmulator != null && getWidth() > 0 && getHeight() > 0) {
            applyScrollRestore(topRow, savedTranscriptRows);
        } else {
            mHasPendingScrollRestore = true;
            mPendingRestoreTopRow = topRow;
            mPendingRestoreTranscriptRows = savedTranscriptRows;
        }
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
        if (mEmulator == null) {
            return;
        }
        int liveRows = mEmulator.getScreen().getActiveTranscriptRows();
        if (liveRows <= 0 || topRow >= 0) {
            // Empty transcript (fresh session after a process death degrades here)
            // or the saved position was "follow the bottom": nothing to restore.
            mTopRow = 0;
            mEmulator.setAutoScrollDisabled(false);
            updateScrollbarThumbView();
            return;
        }
        mTopRow = resolveRestoredTopRow(topRow, savedTranscriptRows, liveRows);
        // Same contract as doScroll(): scrolled away from the bottom disables
        // follow-to-bottom so incoming output does not snap the restored position.
        mEmulator.setAutoScrollDisabled(mTopRow != 0);
        updateScrollbarThumbView();
        invalidate();
    }

    /**
     * Map a stored scroll position onto the live transcript, the exact rule used by
     * {@link #applyScrollRestore(int, int)}. A different transcript size keeps the same relative
     * depth in the history, so the thumb lands where the restored view will show it.
     */
    private static int resolveRestoredTopRow(int topRow, int savedTranscriptRows, int liveRows) {
        if (liveRows <= 0 || topRow >= 0) {
            return 0;
        }
        int target;
        if (savedTranscriptRows > 0 && savedTranscriptRows != liveRows) {
            // Proportional remap: keep the same relative depth in the history.
            float fraction = (savedTranscriptRows + topRow) / (float) savedTranscriptRows; // 1 = bottom
            fraction = clamp01(fraction);
            target = Math.round(fraction * liveRows) - liveRows;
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

    /**
     * Bounds of the glyph grid painted by this view, in view coordinates.
     *
     * <p>This excludes the terminal-background margins around the grid. Use it whenever terminal
     * pixels are compared with, or animated into, a preview that has the grid's aspect ratio.
     * Returns false and empties {@code out} when there is no emulator or no usable font metrics.</p>
     */
    public boolean getTerminalContentBounds(Rect out) {
        if (mEmulator == null || mRenderer == null) {
            out.setEmpty();
            return false;
        }
        return terminalContentBounds(mEmulator.mColumns, mEmulator.mRows,
                visualCellWidth(), visualRowHeight(),
                mGridOffsetX, glyphYOffset(), out);
    }

    /**
     * Bounds of a resting glyph grid with the given columns/rows, using this view's current
     * renderer metrics. Unlike {@link #getTerminalContentBounds(Rect)} this does not read the
     * attached emulator, so it can describe the normal terminal grid while the session still
     * carries the overview grid, or the target session's grid while another page is active.
     * The overview closing flight uses it to target the grid the target page will have after
     * the expansion, before that page is bound.
     *
     * <p>The grid is laid out exactly as {@link #updateSize()} lays out the attached one: it
     * covers the whole view in stretched-grid mode, otherwise it is horizontally centered for
     * {@code columns} and pinned to the top edge. The current {@code mGridOffsetX} is
     * deliberately not reused because it belongs to the attached emulator, whose column count
     * may be the overview one.</p>
     */
    public boolean getTerminalContentBoundsForGrid(int columns, int rows, Rect out) {
        if (mRenderer == null || columns <= 0 || rows <= 0) {
            out.setEmpty();
            return false;
        }
        final float fontWidth = mRenderer.getFontWidth();
        final float lineSpacing = mRenderer.getFontLineSpacing();
        if (mStretchGlyphGrid) {
            final TerminalGridGeometry.FillGeometry fill = TerminalGridGeometry.fill(
                getWidth(), getHeight(), columns, rows, fontWidth, lineSpacing);
            if (fill != null) {
                return terminalContentBounds(columns, rows, fill.cellWidth, fill.rowHeight,
                    0f, 0f, out);
            }
        }
        final float gridLeft = Math.round(Math.max(0f, (getWidth() - columns * fontWidth) / 2f));
        return terminalContentBounds(columns, rows, fontWidth, lineSpacing, gridLeft, 0f, out);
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

    @RequiresApi(api = Build.VERSION_CODES.O)
    private synchronized void resetAutoFill() {
        mAutoFillType = AUTOFILL_TYPE_NONE;
        mAutoFillImportance = IMPORTANT_FOR_AUTOFILL_NO;
        mAutoFillHints = new String[0];
    }

    public AutofillManager getAutoFillManagerService() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return null;
        }

        try {
            Context context = getContext();
            if (context == null) {
                return null;
            }
            return context.getSystemService(AutofillManager.class);
        } catch (Exception e) {
            mClient.logStackTraceWithMessage(LOG_TAG, "Failed to get AutofillManager service", e);
            return null;
        }
    }

    public boolean isAutoFillEnabled() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return false;
        }

        try {
            AutofillManager autofillManager = getAutoFillManagerService();
            return autofillManager != null && autofillManager.isEnabled();
        } catch (Exception e) {
            mClient.logStackTraceWithMessage(LOG_TAG, "Failed to check if Autofill is enabled", e);
            return false;
        }
    }

    public synchronized void requestAutoFillUsername() {
        requestAutoFill(
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ? new String[]{View.AUTOFILL_HINT_USERNAME} :
                null);
    }

    public synchronized void requestAutoFillPassword() {
        requestAutoFill(
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ? new String[]{View.AUTOFILL_HINT_PASSWORD} :
            null);
    }

    public synchronized void requestAutoFill(String[] autoFillHints) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        if (autoFillHints == null || autoFillHints.length < 1) {
            return;
        }

        try {
            AutofillManager autofillManager = getAutoFillManagerService();
            if (autofillManager != null && autofillManager.isEnabled()) {
                mAutoFillType = AUTOFILL_TYPE_TEXT;
                mAutoFillImportance = IMPORTANT_FOR_AUTOFILL_YES;
                mAutoFillHints = autoFillHints;
                autofillManager.requestAutofill(this);
            }
        } catch (Exception e) {
            mClient.logStackTraceWithMessage(LOG_TAG, "Failed to request Autofill", e);
        }
    }

    public synchronized void cancelRequestAutoFill() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        if (mAutoFillType == AUTOFILL_TYPE_NONE) {
            return;
        }

        try {
            AutofillManager autofillManager = getAutoFillManagerService();
            if (autofillManager != null && autofillManager.isEnabled()) {
                resetAutoFill();
                autofillManager.cancel();
            }
        } catch (Exception e) {
            mClient.logStackTraceWithMessage(LOG_TAG, "Failed to cancel Autofill request", e);
        }
    }

    /**
     * Set terminal cursor blinker rate. It must be between {@link #TERMINAL_CURSOR_BLINK_RATE_MIN}
     * and {@link #TERMINAL_CURSOR_BLINK_RATE_MAX}, otherwise it will be disabled.
     *
     * The {@link #setTerminalCursorBlinkerState(boolean, boolean)} must be called after this
     * for changes to take effect if not disabling.
     *
     * @param blinkRate The value to set.
     * @return Returns {@code true} if setting blinker rate was successfully set, otherwise [@code false}.
     */
    public synchronized boolean setTerminalCursorBlinkerRate(int blinkRate) {
        boolean result;

        if (blinkRate != 0 && (blinkRate < TERMINAL_CURSOR_BLINK_RATE_MIN || blinkRate > TERMINAL_CURSOR_BLINK_RATE_MAX)) {
            mClient.logError(LOG_TAG, "The cursor blink rate must be in between " + TERMINAL_CURSOR_BLINK_RATE_MIN + "-" + TERMINAL_CURSOR_BLINK_RATE_MAX + ": " + blinkRate);
            mTerminalCursorBlinkerRate = 0;
            result = false;
        } else {
            mClient.logVerbose(LOG_TAG, "Setting cursor blinker rate to " + blinkRate);
            mTerminalCursorBlinkerRate = blinkRate;
            result = true;
        }

        if (mTerminalCursorBlinkerRate == 0) {
            mClient.logVerbose(LOG_TAG, "Cursor blinker disabled");
            stopTerminalCursorBlinker();
        }

        return result;
    }

    /**
     * Sets whether cursor blinker should be started or stopped. Cursor blinker will only be
     * started if {@link #mTerminalCursorBlinkerRate} does not equal 0 and is between
     * {@link #TERMINAL_CURSOR_BLINK_RATE_MIN} and {@link #TERMINAL_CURSOR_BLINK_RATE_MAX}.
     *
     * This should be called when the view holding this activity is resumed or stopped so that
     * cursor blinker does not run when activity is not visible. If you call this on onResume()
     * to start cursor blinking, then ensure that {@link #mEmulator} is set, otherwise wait for the
     * {@link TerminalViewClient#onEmulatorSet(TerminalView)} event after calling {@link #attachSession(TerminalSession)}
     * for the first session added in the activity since blinking will not start if {@link #mEmulator}
     * is not set, like if activity is started again after exiting it with double back press. Do not
     * call this directly after {@link #attachSession(TerminalSession)} since {@link #updateSize()}
     * may return without setting {@link #mEmulator} since width/height may be 0. Its called again in
     * {@link #onSizeChanged(int, int, int, int)}. Calling on onResume() if emulator is already set
     * is necessary, since onEmulatorSet() may not be called after activity is started after device
     * display timeout with double tap and not power button.
     *
     * It should also be called on the
     * {@link com.termux.terminal.TerminalSessionClient#onTerminalCursorStateChange(boolean)}
     * callback when cursor is enabled or disabled so that blinker is disabled if cursor is not
     * to be shown. It should also be checked if activity is visible if blinker is to be started
     * before calling this.
     *
     * It should also be called after terminal is reset with {@link TerminalSession#reset()} in case
     * cursor blinker was disabled before reset due to call to
     * {@link com.termux.terminal.TerminalSessionClient#onTerminalCursorStateChange(boolean)}.
     *
     * How cursor blinker starting works is by registering a {@link Runnable} with the looper of
     * the main thread of the app which when run, toggles the cursor blinking state and re-registers
     * itself to be called with the delay set by {@link #mTerminalCursorBlinkerRate}. When cursor
     * blinking needs to be disabled, we just cancel any callbacks registered.
     *
     * Note that when moving cursor in text editors like nano, the cursor state is quickly
     * toggled `-> off -> on`, which would call this very quickly sequentially. So that if cursor
     * is moved 2 or more times quickly, like long hold on arrow keys, it would trigger
     * `-> off -> on -> off -> on -> ...`, and the "on" callback at index 2 is automatically
     * cancelled by next "off" callback at index 3 before getting a chance to be run. We don't
     * start the blinking with a delay to immediately show cursor in case it was previously not
     * visible.
     *
     * @param start If cursor blinker should be started or stopped.
     * @param startOnlyIfCursorEnabled If set to {@code true}, then it will also be checked if the
     *                                 cursor is even enabled by {@link TerminalEmulator} before
     *                                 starting the cursor blinker.
     */
    public synchronized void setTerminalCursorBlinkerState(boolean start, boolean startOnlyIfCursorEnabled) {
        stopTerminalCursorBlinker();

        if (mEmulator == null) {
            return;
        }

        mEmulator.setCursorBlinkingEnabled(false);

        // The cursor visibility/shape may have just changed (DECSET 25 hide/show, DECSCUSR) with no
        // cell content change, so dirty-row tracking would not repaint it. Redraw the cursor cell so
        // a hidden cursor is erased and a shown one appears even when blinking is disabled.
        invalidateCursorCell();

        if (start) {
            if (mTerminalCursorBlinkerRate < TERMINAL_CURSOR_BLINK_RATE_MIN || mTerminalCursorBlinkerRate > TERMINAL_CURSOR_BLINK_RATE_MAX)
            {
                return;
            }
            else if (startOnlyIfCursorEnabled && ! mEmulator.isCursorEnabled()) {
                return;
            }

            if (mTerminalCursorBlinkerHandler == null)
            {
                mTerminalCursorBlinkerHandler = new Handler(Looper.getMainLooper());
            }
            mTerminalCursorBlinkerRunnable = new TerminalCursorBlinkerRunnable(mEmulator, mTerminalCursorBlinkerRate);
            mEmulator.setCursorBlinkingEnabled(true);
            mTerminalCursorBlinkerRunnable.run();
        }
    }

    private void stopTerminalCursorBlinker() {
        if (mTerminalCursorBlinkerHandler != null && mTerminalCursorBlinkerRunnable != null) {
            mTerminalCursorBlinkerHandler.removeCallbacks(mTerminalCursorBlinkerRunnable);
        }
    }

    private class TerminalCursorBlinkerRunnable implements Runnable {

        private TerminalEmulator mEmulator;
        private final int mBlinkRate;

        // Initialize with false so that initial blink state is visible after toggling
        boolean mCursorVisible = false;

        public TerminalCursorBlinkerRunnable(TerminalEmulator emulator, int blinkRate) {
            mEmulator = emulator;
            mBlinkRate = blinkRate;
        }

        public void setEmulator(TerminalEmulator emulator) {
            mEmulator = emulator;
        }

        public void run() {
            try {
                if (mEmulator != null) {
                    // Toggle the blink state, then invalidate so onDraw() -> render() asks
                    // TerminalEmulator.shouldCursorBeVisible() whether to draw the cursor.
                    mCursorVisible = !mCursorVisible;
                    mEmulator.setCursorBlinkState(mCursorVisible);
                    invalidateCursorCell();
                }
            } finally {
                // Reschedule only while blinking is still meant to be active. Previously this
                // re-posted unconditionally, so stopTerminalCursorBlinker() (which only removes
                // pending callbacks) could not stop an already-running iteration — the runnable
                // would re-arm itself forever, even after onDetachedFromWindow().
                if (mEmulator != null && mEmulator.isCursorBlinkingEnabled())
                {
                    mTerminalCursorBlinkerHandler.postDelayed(this, mBlinkRate);
                }
            }
        }
    }

    /** Lazily create the text-selection cursor controller and register its touch-mode listener. */
    TextSelectionCursorController getTextSelectionCursorController() {
        if (mTextSelectionCursorController == null) {
            mTextSelectionCursorController = new TextSelectionCursorController(this);

            final ViewTreeObserver observer = getViewTreeObserver();
            if (observer != null) {
                observer.addOnTouchModeChangeListener(mTextSelectionCursorController);
            }
        }

        return mTextSelectionCursorController;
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
        if (mTextSelectionCursorController != null) {
            return mTextSelectionCursorController.isActive();
        } else {
            return false;
        }
    }

    /**
     * Tint the terminal text-selection drag handles to {@code color} so they match the active
     * colour scheme, mirroring the input-panel selection handles.
     */
    public void setTextSelectionHandleColor(int color) {
        getTextSelectionCursorController().setHandleColor(color);
    }

    /**
     * Tint the text-selection ActionMode CAB bar and its title text to {@code bgColor} /
     * {@code textColor} so they match the active colour scheme.
     */
    public void setTextSelectionActionModeColors(int bgColor, int textColor) {
        getTextSelectionCursorController().setActionModeColors(bgColor, textColor);
    }

    /** Get the selected text stored before "MORE" button was pressed on the context menu. */
    @Nullable
    public String getStoredSelectedText() {
        return mTextSelectionCursorController != null ? mTextSelectionCursorController.getStoredSelectedText() : null;
    }

    /** Unset the selected text stored before "MORE" button was pressed on the context menu. */
    public void unsetStoredSelectedText() {
        if (mTextSelectionCursorController != null) {
            mTextSelectionCursorController.unsetStoredSelectedText();
        }
    }

    private ActionMode getTextSelectionActionMode() {
        if (mTextSelectionCursorController != null) {
            return mTextSelectionCursorController.getActionMode();
        } else {
            return null;
        }
    }

    public void startTextSelectionMode(MotionEvent event) {
        stopFlingAndClear();

        if (!requestFocus()) {
            return;
        }

        showTextSelectionCursors(event);
        mClient.copyModeChanged(isSelectingText());

        invalidate();
    }

    public void stopTextSelectionMode() {
        if (hideTextSelectionCursors()) {
            mClient.copyModeChanged(isSelectingText());
            invalidate();
        }
    }

    private void decrementYTextSelectionCursors(int decrement) {
        if (mTextSelectionCursorController != null) {
            mTextSelectionCursorController.decrementYTextSelectionCursors(decrement);
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();

        if (mTextSelectionCursorController != null) {
            getViewTreeObserver().addOnTouchModeChangeListener(mTextSelectionCursorController);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();

        // Stop the cursor blinker so it does not keep rescheduling itself via its runnable's
        // finally block after the view has been torn down.
        stopTerminalCursorBlinker();

        stopFlingAndClear();
        // A detached view can no longer be sprung back, and the displacement must not survive
        // into the next attachment (the pager rebinds these views across sessions).
        resetOverdrag();
        if (mRenderer != null) {
            mRenderer.clearRowCache();
        }

        if (mTextSelectionCursorController != null) {
            // Might solve the following exception
            // android.view.WindowLeaked: Activity com.termux.app.TermuxActivity has leaked window android.widget.PopupWindow
            stopTextSelectionMode();

            getViewTreeObserver().removeOnTouchModeChangeListener(mTextSelectionCursorController);
            mTextSelectionCursorController.onDetached();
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

    @RequiresApi(api = Build.VERSION_CODES.M)
    private void showFloatingToolbar() {
        if (getTextSelectionActionMode() != null) {
            int delay = ViewConfiguration.getDoubleTapTimeout();
            postDelayed(mShowFloatingToolbar, delay);
        }
    }

    @RequiresApi(api = Build.VERSION_CODES.M)
    void hideFloatingToolbar() {
        if (getTextSelectionActionMode() != null) {
            removeCallbacks(mShowFloatingToolbar);
            getTextSelectionActionMode().hide(-1);
        }
    }

    public void updateFloatingToolbarVisibility(MotionEvent event) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && getTextSelectionActionMode() != null) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_MOVE:
                    hideFloatingToolbar();
                    break;
                case MotionEvent.ACTION_UP:  // fall through
                case MotionEvent.ACTION_CANCEL:
                    showFloatingToolbar();
                    break;
                default: break;
            }
        }
    }

    /** Listener for screen update events. */
    public interface OnScreenUpdateListener {
        void onScreenUpdated();
    }

    private OnScreenUpdateListener mOnScreenUpdateListener;

    public void setOnScreenUpdateListener(@Nullable OnScreenUpdateListener listener) {
        mOnScreenUpdateListener = listener;
    }

}
