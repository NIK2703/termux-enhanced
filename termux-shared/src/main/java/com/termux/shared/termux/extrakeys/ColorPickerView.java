package com.termux.shared.termux.extrakeys;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * A standard HSV color picker: a saturation/value square above a hue bar. The view owns only the
 * drawing and touch state; the surrounding dialog adds the hex field and preview swatch.
 */
public class ColorPickerView extends View {

    /** Called whenever a touch changes the selected color. */
    public interface OnColorChangedListener {
        void onColorChanged(int color);
    }

    private static final float DEFAULT_WIDTH_DP = 240f;
    private static final float DEFAULT_HEIGHT_DP = 220f;
    private static final float HUE_BAR_HEIGHT_DP = 24f;
    private static final float HUE_GAP_DP = 16f;
    private static final float MARKER_RADIUS_DP = 8f;
    private static final float CORNER_RADIUS_DP = 4f;

    private static final int[] HUE_COLORS = {
        Color.RED, Color.YELLOW, Color.GREEN, Color.CYAN, Color.BLUE, Color.MAGENTA, Color.RED
    };

    private static final int REGION_NONE = 0;
    private static final int REGION_SATURATION_VALUE = 1;
    private static final int REGION_HUE = 2;

    private final float mDensity;
    private final Paint mSvBasePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mSvSaturationPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mSvValuePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mHuePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mMarkerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mSvRect = new RectF();
    private final RectF mHueRect = new RectF();

    private float mHue;
    private float mSaturation;
    private float mValue;
    private int mColor;
    private int mActiveRegion = REGION_NONE;
    @Nullable
    private OnColorChangedListener mListener;

    public ColorPickerView(Context context) {
        this(context, null);
    }

    public ColorPickerView(Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public ColorPickerView(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        mDensity = getResources().getDisplayMetrics().density;

        mSvBasePaint.setStyle(Paint.Style.FILL);
        mSvSaturationPaint.setStyle(Paint.Style.FILL);
        mSvValuePaint.setStyle(Paint.Style.FILL);
        mHuePaint.setStyle(Paint.Style.FILL);
        mMarkerPaint.setStyle(Paint.Style.STROKE);
        setFocusable(true);
    }

    /** Set the current color without notifying the listener. */
    public void setColor(int color) {
        final float[] hsv = new float[3];
        Color.colorToHSV(color, hsv);
        mHue = hsv[0];
        mSaturation = hsv[1];
        mValue = hsv[2];
        mColor = Color.HSVToColor(new float[]{mHue, mSaturation, mValue});
        invalidate();
    }

    /** @return The currently selected opaque color. */
    public int getColor() {
        return mColor;
    }

    public void setOnColorChangedListener(@Nullable OnColorChangedListener listener) {
        mListener = listener;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        setMeasuredDimension(
                resolveSize(Math.round(DEFAULT_WIDTH_DP * mDensity), widthMeasureSpec),
                resolveSize(Math.round(DEFAULT_HEIGHT_DP * mDensity), heightMeasureSpec));
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);

        final float markerRadius = MARKER_RADIUS_DP * mDensity;
        final float left = getPaddingLeft() + markerRadius;
        final float right = w - getPaddingRight() - markerRadius;
        final float top = getPaddingTop() + markerRadius;
        final float bottom = h - getPaddingBottom() - markerRadius;
        final float hueHeight = HUE_BAR_HEIGHT_DP * mDensity;
        final float gap = HUE_GAP_DP * mDensity;

        final float availableWidth = Math.max(0f, right - left);
        final float availableHeight = Math.max(0f, bottom - top - hueHeight - gap);
        final float side = Math.min(availableWidth, availableHeight);
        final float svLeft = left + (availableWidth - side) / 2f;

        mSvRect.set(svLeft, top, svLeft + side, top + side);
        final float hueTop = mSvRect.bottom + gap;
        mHueRect.set(left, hueTop, right, hueTop + hueHeight);

        mSvSaturationPaint.setShader(new LinearGradient(
                mSvRect.left, mSvRect.top, mSvRect.right, mSvRect.top,
                Color.WHITE, Color.TRANSPARENT, Shader.TileMode.CLAMP));
        mSvValuePaint.setShader(new LinearGradient(
                mSvRect.left, mSvRect.top, mSvRect.left, mSvRect.bottom,
                Color.TRANSPARENT, Color.BLACK, Shader.TileMode.CLAMP));
        mHuePaint.setShader(new LinearGradient(
                mHueRect.left, mHueRect.top, mHueRect.right, mHueRect.top,
                HUE_COLORS, null, Shader.TileMode.CLAMP));
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);
        if (mSvRect.isEmpty() || mSvRect.width() <= 0f || mSvRect.height() <= 0f) {
            return;
        }

        mSvBasePaint.setColor(Color.HSVToColor(new float[]{mHue, 1f, 1f}));
        canvas.drawRect(mSvRect, mSvBasePaint);
        canvas.drawRect(mSvRect, mSvSaturationPaint);
        canvas.drawRect(mSvRect, mSvValuePaint);

        if (!mHueRect.isEmpty()) {
            final float corner = CORNER_RADIUS_DP * mDensity;
            canvas.drawRoundRect(mHueRect, corner, corner, mHuePaint);
        }

        final float markerRadius = MARKER_RADIUS_DP * mDensity;
        final float satX = mSvRect.left + mSaturation * mSvRect.width();
        final float valueY = mSvRect.top + (1f - mValue) * mSvRect.height();
        drawMarker(canvas, satX, valueY, markerRadius);

        if (!mHueRect.isEmpty()) {
            final float hueX = mHueRect.left + (mHue / 360f) * mHueRect.width();
            drawMarker(canvas, hueX, mHueRect.centerY(), markerRadius + 2f * mDensity);
        }
    }

    private void drawMarker(@NonNull Canvas canvas, float x, float y, float radius) {
        mMarkerPaint.setStrokeWidth(3f * mDensity);
        mMarkerPaint.setColor(Color.BLACK);
        canvas.drawCircle(x, y, radius, mMarkerPaint);
        mMarkerPaint.setStrokeWidth(1.5f * mDensity);
        mMarkerPaint.setColor(Color.WHITE);
        canvas.drawCircle(x, y, radius, mMarkerPaint);
    }

    @Override
    public boolean onTouchEvent(@NonNull MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                final float x = event.getX();
                final float y = event.getY();
                if (mSvRect.contains(x, y)) {
                    mActiveRegion = REGION_SATURATION_VALUE;
                } else if (mHueRect.contains(x, y)) {
                    mActiveRegion = REGION_HUE;
                } else {
                    return false;
                }
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                updateFromTouch(x, y);
                return true;
            case MotionEvent.ACTION_MOVE:
                if (mActiveRegion != REGION_NONE) {
                    updateFromTouch(event.getX(), event.getY());
                    return true;
                }
                return false;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (mActiveRegion != REGION_NONE) {
                    mActiveRegion = REGION_NONE;
                    if (getParent() != null) {
                        getParent().requestDisallowInterceptTouchEvent(false);
                    }
                    return true;
                }
                return false;
            default:
                return super.onTouchEvent(event);
        }
    }

    private void updateFromTouch(float x, float y) {
        if (mActiveRegion == REGION_SATURATION_VALUE) {
            if (mSvRect.width() <= 0f || mSvRect.height() <= 0f) {
                return;
            }
            mSaturation = clamp((x - mSvRect.left) / mSvRect.width(), 0f, 1f);
            mValue = clamp(1f - (y - mSvRect.top) / mSvRect.height(), 0f, 1f);
        } else if (mActiveRegion == REGION_HUE) {
            if (mHueRect.width() <= 0f) {
                return;
            }
            mHue = clamp((x - mHueRect.left) / mHueRect.width(), 0f, 1f) * 360f;
            if (mHue >= 360f) {
                mHue = 359.999f;
            }
        } else {
            return;
        }
        final int color = Color.HSVToColor(new float[]{mHue, mSaturation, mValue});
        final boolean changed = color != mColor;
        mColor = color;
        invalidate();
        if (changed && mListener != null) {
            mListener.onColorChanged(color);
        }
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }
}
