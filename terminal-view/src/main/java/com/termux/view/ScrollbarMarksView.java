package com.termux.view;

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
 * <p>It is a separate view from {@link TerminalView} on purpose: new output moves
 * the marks, and invalidating this narrow strip must not repaint the terminal
 * text underneath. The thumb is a later sibling in the layout, so it always
 * paints above these marks without any culling during a drag.</p>
 */
public final class ScrollbarMarksView extends View {

    private static final float MARKER_LENGTH_DP = 12f;
    private static final float MARKER_THICKNESS_DP = 1f;
    /**
     * 80% transparent (20% opaque): the mark uses the terminal text colour, so its alpha is
     * independent of the scrollbar fill and of the controls-transparency setting.
     */
    private static final int MARKER_ALPHA = 0x33;

    private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float[] mPoints = new float[0];
    private int mPointCount;

    private PromptMarksSnapshot mMarks = PromptMarksSnapshot.empty();
    private int mThumbHeightPx;
    private int mMarkerColor;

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
    public void setMarks(@Nullable PromptMarksSnapshot marks, int thumbHeightPx, int markColor) {
        PromptMarksSnapshot nextMarks = marks == null ? PromptMarksSnapshot.empty() : marks;
        int nextMarkerColor = markerColorFor(markColor);
        if (mMarks == nextMarks
            && mThumbHeightPx == thumbHeightPx
            && mMarkerColor == nextMarkerColor) {
            return;
        }

        boolean needsRebuild = mMarks != nextMarks || mThumbHeightPx != thumbHeightPx;
        mMarks = nextMarks;
        mThumbHeightPx = thumbHeightPx;
        mMarkerColor = nextMarkerColor;
        if (needsRebuild) {
            rebuildPoints();
        }
        invalidate();
    }

    public void clear() {
        setMarks(PromptMarksSnapshot.empty(), mThumbHeightPx, 0);
    }

    private static int markerColorFor(int baseColor) {
        if (Color.alpha(baseColor) == 0) {
            return 0;
        }
        return Color.argb(MARKER_ALPHA,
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
        float restHeight = Math.min(mThumbHeightPx, viewHeight);
        if (rowCount == 0 || transcriptRows <= 0 || restHeight <= 0f || getWidth() <= 0) {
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
                effectiveRow, transcriptRows, screenRows, viewHeight, restHeight);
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
