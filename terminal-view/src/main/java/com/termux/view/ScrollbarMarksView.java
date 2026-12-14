package com.termux.view;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.Nullable;

import com.termux.terminal.PromptMarksSnapshot;

/**
 * Non-interactive overlay that paints OSC 133 prompt starts as short ticks on
 * the scrollbar track.
 *
 * <p>The ticks are a miniature of the whole transcript: one row-to-pixel scale
 * covers retained history and the live screen, so the distance between two
 * ticks matches the number of output rows between their prompts. The thumb has
 * a fixed height and is independent of these ticks.</p>
 *
 * <p>It is a separate view from {@link TerminalView} on purpose: new output
 * changes the snapshot, and invalidating this narrow strip must not repaint the
 * terminal text underneath. The thumb is a later sibling in the layout, so it
 * always paints above these marks without any culling during a drag.</p>
 */
public final class ScrollbarMarksView extends View {

    private static final float MARKER_LENGTH_DP = 12f;
    private static final float MARKER_THICKNESS_DP = 1f;
    /**
     * Idle marks are 80% transparent (20% opaque). While the thumb is being dragged they
     * become 50% transparent (50% opaque), so the mark under the handle is easier to read.
     * The mark uses the terminal text colour, so its alpha is independent of the scrollbar
     * fill and of the controls-transparency setting.
     */
    private static final int MARKER_ALPHA_IDLE = 0x33;
    private static final int MARKER_ALPHA_DRAGGING = 0x80;
    /** Matches the prompt-label fade so the ticks and their labels move together. */
    private static final long MARKER_ALPHA_FADE_DURATION_MS = 180L;

    private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float[] mPoints = new float[0];
    private int mPointCount;

    private PromptMarksSnapshot mMarks = PromptMarksSnapshot.empty();
    private int mMarkerBaseColor;
    private int mMarkerColor;
    private float mMarkerAlpha = MARKER_ALPHA_IDLE;
    @Nullable
    private ValueAnimator mMarkerAlphaAnimator;
    private boolean mDragging;

    private final float mMarkerLengthPx;

    public ScrollbarMarksView(Context context) {
        this(context, null);
    }

    public ScrollbarMarksView(Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public ScrollbarMarksView(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        float density = getResources().getDisplayMetrics().density;
        mMarkerLengthPx = MARKER_LENGTH_DP * density;
        mPaint.setStyle(Paint.Style.STROKE);
        mPaint.setStrokeCap(Paint.Cap.ROUND);
        mPaint.setStrokeWidth(MARKER_THICKNESS_DP * density);
        setWillNotDraw(false);
        setClickable(false);
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    /**
     * Publishes a new mark snapshot. The view invalidates only when content or
     * geometry changed, so scrolling the thumb or repainting text does not cause
     * mark damage.
     */
    public void setMarks(@Nullable PromptMarksSnapshot marks, int markColor) {
        PromptMarksSnapshot nextMarks = marks == null ? PromptMarksSnapshot.empty() : marks;
        int nextMarkerColor = markerColorFor(markColor, Math.round(mMarkerAlpha));
        if (mMarks == nextMarks && mMarkerBaseColor == markColor
                && mMarkerColor == nextMarkerColor) {
            return;
        }

        boolean needsRebuild = mMarks != nextMarks;
        mMarks = nextMarks;
        mMarkerBaseColor = markColor;
        mMarkerColor = nextMarkerColor;
        if (needsRebuild) {
            rebuildPoints();
        }
        invalidate();
    }

    /** Fades the marks between the idle 20% opacity and the 50% opacity used while dragging. */
    void setDragging(boolean dragging) {
        if (mDragging == dragging) {
            return;
        }
        mDragging = dragging;
        animateMarkerAlpha(dragging ? MARKER_ALPHA_DRAGGING : MARKER_ALPHA_IDLE);
    }

    private void animateMarkerAlpha(float target) {
        cancelMarkerAlphaAnimator();
        if (mMarkerAlpha == target) {
            return;
        }
        ValueAnimator animator = ValueAnimator.ofFloat(mMarkerAlpha, target);
        animator.setDuration(MARKER_ALPHA_FADE_DURATION_MS);
        animator.addUpdateListener(animation -> {
            mMarkerAlpha = (float) animation.getAnimatedValue();
            mMarkerColor = markerColorFor(mMarkerBaseColor, Math.round(mMarkerAlpha));
            invalidate();
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (mMarkerAlphaAnimator == animation) {
                    mMarkerAlphaAnimator = null;
                }
            }
        });
        mMarkerAlphaAnimator = animator;
        animator.start();
    }

    private void cancelMarkerAlphaAnimator() {
        if (mMarkerAlphaAnimator == null) {
            return;
        }
        mMarkerAlphaAnimator.removeAllUpdateListeners();
        mMarkerAlphaAnimator.removeAllListeners();
        mMarkerAlphaAnimator.cancel();
        mMarkerAlphaAnimator = null;
    }

    /** Immediately drops drag emphasis when the owning terminal detaches mid-drag. */
    void resetForDetach() {
        cancelMarkerAlphaAnimator();
        mDragging = false;
        mMarkerAlpha = MARKER_ALPHA_IDLE;
        mMarkerColor = markerColorFor(mMarkerBaseColor, Math.round(mMarkerAlpha));
        invalidate();
    }

    public void clear() {
        setMarks(PromptMarksSnapshot.empty(), 0);
    }

    private static int markerColorFor(int baseColor, int alpha) {
        if (Color.alpha(baseColor) == 0) {
            return 0;
        }
        return Color.argb(Math.max(0, Math.min(255, alpha)),
            Color.red(baseColor),
            Color.green(baseColor),
            Color.blue(baseColor));
    }

    private void rebuildPoints() {
        mPointCount = 0;
        int rowCount = mMarks.getRowCount();
        int transcriptRows = mMarks.getTranscriptRows();
        int screenRows = mMarks.getScreenRows();
        float viewHeight = getHeight();
        if (rowCount == 0 || transcriptRows <= 0 || screenRows <= 0
            || viewHeight <= 0f || getWidth() <= 0) {
            return;
        }

        int required = rowCount * 4;
        if (mPoints.length < required) {
            mPoints = new float[required];
        }

        float centerX = getWidth() / 2f;
        float halfLength = mMarkerLengthPx / 2f;
        // Keep the round stroke caps inside the track at both ends instead of
        // letting the topmost/bottommost tick clip against the view edge.
        float inset = Math.min(mPaint.getStrokeWidth() / 2f, viewHeight / 2f);
        int rowOffset = mMarks.getRowOffset();
        int points = 0;
        for (int index = 0; index < rowCount; index++) {
            int effectiveRow = mMarks.getRow(index) + rowOffset;
            float y = ScrollbarMarksGeometry.markerY(
                effectiveRow, transcriptRows, screenRows, viewHeight);
            if (Float.isNaN(y)) {
                continue;
            }
            y = Math.max(inset, Math.min(viewHeight - inset, y));
            mPoints[points++] = centerX - halfLength;
            mPoints[points++] = y;
            mPoints[points++] = centerX + halfLength;
            mPoints[points++] = y;
        }
        mPointCount = points;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        rebuildPoints();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        resetForDetach();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (mPointCount == 0 || Color.alpha(mMarkerColor) == 0) {
            return;
        }
        mPaint.setColor(mMarkerColor);
        canvas.drawLines(mPoints, 0, mPointCount, mPaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        // Marks are decoration. Even if a future listener is attached, never
        // steal a gesture from the terminal, pager, or thumb.
        return false;
    }
}
