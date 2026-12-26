package com.termux.view;

import android.graphics.Color;
import android.os.SystemClock;
import android.view.Choreographer;

import androidx.annotation.NonNull;

import com.termux.terminal.TerminalSession;

/**
 * Smoothly moves an OSC 9;4 progress band between successive states.
 *
 * <p>The transition owns only the values a renderer needs: the fill's start and end fractions,
 * its RGB and a visibility multiplier. A renderer feeds every new state with
 * {@link #setTarget}, then reads the interpolated values while drawing. {@code NONE} does not
 * move the existing band; it only fades it out, so a disappearing status line does not collapse
 * to zero width first. When a visible state follows {@code NONE}, the band fades in while moving
 * to its new fill position.</p>
 *
 * <p>The transition starts from the values currently on screen when it is retargeted mid-flight,
 * which keeps frequent OSC 9;4 updates from snapping. A {@link Choreographer} frame callback is
 * used only as a frame pump; the actual interpolation is based on elapsed time, independently of
 * the system animator duration scale.</p>
 */
public final class ProgressTransition {

    /** Duration of one previous-to-next transition. */
    public static final long DURATION_MS = 200L;

    private static final float INDETERMINATE_START = 0.15f;
    private static final float INDETERMINATE_END = 0.85f;

    private final Runnable mInvalidate;
    private final Choreographer.FrameCallback mFrameCallback = this::onFrame;
    private boolean mFramePosted;

    private int mTargetState = TerminalSession.GHOSTTY_PROGRESS_STATE_NONE;
    private int mTargetValue = -1;
    private int mTargetColor;
    private boolean mTargetVisible;

    private float mFromStart;
    private float mFromEnd;
    private int mFromColor;
    private float mFromAlpha;
    private float mToStart;
    private float mToEnd;
    private int mToColor;
    private float mToAlpha;

    private float mStart;
    private float mEnd;
    private int mColor;
    private float mAlpha;

    private long mStartTime;
    private long mDurationMs = DURATION_MS;
    private boolean mAnimating;

    public ProgressTransition(@NonNull Runnable invalidate) {
        mInvalidate = invalidate;
    }

    /**
     * Move toward a new progress state.
     *
     * @param state   one of the {@code TerminalSession.GHOSTTY_PROGRESS_STATE_*} values
     * @param value   percent for a determinate state, negative for indeterminate
     * @param color   RGB of the target ink; the renderer composites it with its own surface
     * @param visible false to fade the current band out without moving it
     */
    public void setTarget(int state, int value, int color, boolean visible) {
        setTarget(state, value, color, visible, DURATION_MS);
    }

    /**
     * Move toward a new progress state over an explicit duration.
     *
     * <p>Overview transitions use this to make the band's fade cover exactly one half of the
     * flight instead of the default duration. Every other caller keeps the shared duration.</p>
     */
    public void setTarget(int state, int value, int color, boolean visible, long durationMs) {
        final boolean nextVisible = visible
            && state != TerminalSession.GHOSTTY_PROGRESS_STATE_NONE;
        // A settled transition already displays its target: the common steady-state frame
        // returns before reading the clock or running update() at all.
        final int settledColor = nextVisible ? color & 0x00FFFFFF : mColor;
        if (!mAnimating && mTargetVisible == nextVisible
                && sameTarget(state, value, settledColor, nextVisible)) {
            return;
        }

        final long now = SystemClock.uptimeMillis();
        update(now);

        final int nextColor = nextVisible ? color & 0x00FFFFFF : mColor;
        if (mTargetVisible == nextVisible
                && sameTarget(state, value, nextColor, nextVisible)) {
            return;
        }

        setTargetSnapshot(state, value, nextColor, nextVisible);

        if (sameValues()) {
            snapToTarget();
            return;
        }
        mDurationMs = Math.max(0L, durationMs);
        mStartTime = now;
        mAnimating = true;
        postFrame();
    }

    private void setTargetSnapshot(int state, int value, int nextColor, boolean nextVisible) {
        mTargetState = state;
        mTargetValue = value;
        mTargetColor = nextColor;
        mTargetVisible = nextVisible;

        mFromStart = mStart;
        mFromEnd = mEnd;
        mFromColor = mColor;
        mFromAlpha = mAlpha;
        if (nextVisible) {
            setVisibleTarget(state, value, nextColor);
        } else {
            setHiddenTarget();
        }
    }

    private boolean sameTarget(int state, int value, int color, boolean visible) {
        if (!visible) {
            return true;
        }
        return mTargetState == state
            && mTargetValue == value
            && mTargetColor == color;
    }

    private void setVisibleTarget(int state, int value, int color) {
        final boolean indeterminate =
            state == TerminalSession.GHOSTTY_PROGRESS_STATE_INDETERMINATE || value < 0;
        mToStart = indeterminate ? INDETERMINATE_START : 0f;
        mToEnd = indeterminate ? INDETERMINATE_END
            : Math.min(100, Math.max(0, value)) / 100f;
        mToColor = color;
        mToAlpha = 1f;
    }

    private void setHiddenTarget() {
        mToStart = mStart;
        mToEnd = mEnd;
        mToColor = mColor;
        mToAlpha = 0f;
    }

    /**
     * Copy another transition, including any flight still in progress. A transition ghost uses
     * this so it continues the motion it was cloned from instead of freezing half way through it.
     */
    public void copyFrom(@NonNull ProgressTransition source) {
        copyStateFrom(source);
        mInvalidate.run();
    }

    /**
     * Mirror another transition only when its trajectory changed since the last copy.
     *
     * <p>A mirrored transition advances on its own frame callback from the same start time,
     * duration and endpoints, so repeated copies of an unchanged trajectory would only churn
     * Choreographer callbacks. A new target, snap or restart changes the trajectory signature
     * and is copied in full.</p>
     *
     * @return true when this transition changed and needs a repaint
     */
    public boolean syncFrom(@NonNull ProgressTransition source) {
        if (!differsFrom(source)) {
            return false;
        }
        copyStateFrom(source);
        return true;
    }

    private boolean differsFrom(@NonNull ProgressTransition other) {
        return Float.compare(mFromStart, other.mFromStart) != 0
            || Float.compare(mFromEnd, other.mFromEnd) != 0
            || mFromColor != other.mFromColor
            || Float.compare(mFromAlpha, other.mFromAlpha) != 0
            || Float.compare(mToStart, other.mToStart) != 0
            || Float.compare(mToEnd, other.mToEnd) != 0
            || mToColor != other.mToColor
            || Float.compare(mToAlpha, other.mToAlpha) != 0
            || mTargetState != other.mTargetState
            || mTargetValue != other.mTargetValue
            || mTargetColor != other.mTargetColor
            || mTargetVisible != other.mTargetVisible
            || mStartTime != other.mStartTime
            || mDurationMs != other.mDurationMs
            || mAnimating != other.mAnimating;
    }

    private void copyStateFrom(@NonNull ProgressTransition source) {
        final long now = SystemClock.uptimeMillis();
        source.update(now);
        mFromStart = source.mFromStart;
        mFromEnd = source.mFromEnd;
        mFromColor = source.mFromColor;
        mFromAlpha = source.mFromAlpha;
        mToStart = source.mToStart;
        mToEnd = source.mToEnd;
        mToColor = source.mToColor;
        mToAlpha = source.mToAlpha;
        mStart = source.mStart;
        mEnd = source.mEnd;
        mColor = source.mColor;
        mAlpha = source.mAlpha;
        mTargetState = source.mTargetState;
        mTargetValue = source.mTargetValue;
        mTargetColor = source.mTargetColor;
        mTargetVisible = source.mTargetVisible;
        mStartTime = source.mStartTime;
        mDurationMs = source.mDurationMs;
        mAnimating = source.mAnimating;
        cancelFrame();
        if (mAnimating) {
            postFrame();
        }
    }

    /**
     * Jump to a state without interpolating from the values currently on screen. Used when the
     * surface changes pages and the previous page's band must not bleed into the new one.
     */
    public void snapTo(int state, int value, int color, boolean visible) {
        final long now = SystemClock.uptimeMillis();
        update(now);

        final boolean nextVisible = visible
            && state != TerminalSession.GHOSTTY_PROGRESS_STATE_NONE;
        final int nextColor = nextVisible ? color & 0x00FFFFFF : mColor;
        setTargetSnapshot(state, value, nextColor, nextVisible);
        snapToTarget();
        mInvalidate.run();
    }

    /**
     * Advance the transition once so a draw can read several fields from the same instant.
     * The individually updating getters below each advance on their own for callers that sample
     * a single field (or tests); drawers sample visibility, both fractions and the colour together
     * and must not pay four clock reads and four interpolations per frame (or mix two instants).
     */
    public void updateNow() {
        if (mAnimating) {
            update(SystemClock.uptimeMillis());
        }
    }

    /** Visibility after the last {@link #updateNow()} (or getter) call. */
    public float currentVisibility() {
        return mAlpha;
    }

    /** Fill start fraction after the last {@link #updateNow()} (or getter) call. */
    public float currentStartFraction() {
        return mStart;
    }

    /** Fill end fraction after the last {@link #updateNow()} (or getter) call. */
    public float currentEndFraction() {
        return mEnd;
    }

    /** Fill RGB after the last {@link #updateNow()} (or getter) call. */
    public int currentColor() {
        return mColor;
    }

    /** Current visibility multiplier, 0 when the band is fully gone. */
    public float visibility() {
        update(SystemClock.uptimeMillis());
        return mAlpha;
    }

    /** Current left edge of the fill as a fraction of the surface width. */
    public float startFraction() {
        update(SystemClock.uptimeMillis());
        return mStart;
    }

    /** Current right edge of the fill as a fraction of the surface width. */
    public float endFraction() {
        update(SystemClock.uptimeMillis());
        return mEnd;
    }

    /** Current fill RGB. */
    public int color() {
        update(SystemClock.uptimeMillis());
        return mColor;
    }

    private void update(long now) {
        if (!mAnimating) {
            return;
        }
        final float elapsed = mDurationMs <= 0L
            ? 1f
            : (now - mStartTime) / (float) mDurationMs;
        final float raw = Math.max(0f, Math.min(1f, elapsed));
        final float t = raw * raw * (3f - 2f * raw);
        mStart = mFromStart + (mToStart - mFromStart) * t;
        mEnd = mFromEnd + (mToEnd - mFromEnd) * t;
        mColor = ColorBlend.blend(mFromColor, mToColor, t);
        mAlpha = mFromAlpha + (mToAlpha - mFromAlpha) * t;
        if (raw >= 1f) {
            snapToTarget();
        }
    }

    private void snapToTarget() {
        mStart = mToStart;
        mEnd = mToEnd;
        mColor = mToColor;
        mAlpha = mToAlpha;
        mAnimating = false;
        cancelFrame();
    }

    private boolean sameValues() {
        return Float.compare(mFromStart, mToStart) == 0
            && Float.compare(mFromEnd, mToEnd) == 0
            && mFromColor == mToColor
            && Float.compare(mFromAlpha, mToAlpha) == 0;
    }

    private void onFrame(long frameTimeNanos) {
        mFramePosted = false;
        if (!mAnimating) {
            return;
        }
        update(SystemClock.uptimeMillis());
        mInvalidate.run();
        if (mAnimating) {
            postFrame();
        }
    }

    private void postFrame() {
        if (!mFramePosted) {
            mFramePosted = true;
            Choreographer.getInstance().postFrameCallback(mFrameCallback);
        }
    }

    private void cancelFrame() {
        if (mFramePosted) {
            mFramePosted = false;
            Choreographer.getInstance().removeFrameCallback(mFrameCallback);
        }
    }

}
