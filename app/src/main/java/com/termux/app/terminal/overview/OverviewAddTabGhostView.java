package com.termux.app.terminal.overview;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import com.termux.app.terminal.shared.FloatingShadow;

/**
 * Full-screen, non-interactive ghost for button and card morphs.
 *
 * <p>One container draws the whole morph: the button's exact fill and stroke, a "+" icon whose
 * size and colour the caller can animate, and an optional direct copy of the real card that fades
 * in. The card copy is ordinary views, not a bitmap, so the preview keeps the same raster the live
 * card owns and the tab title does not need a second layout pass. The view's outline follows the
 * current rounded rectangle, so the platform elevation shadow follows the morphing shape instead
 * of staying a hard rectangle. Besides the add-session flight, the same paint stack lets the
 * tab-strip "+" acquire the overview "+" colour, opacity and shadow on its way to the corner.</p>
 */
public final class OverviewAddTabGhostView extends FrameLayout {

    private final Paint mFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mRect = new RectF();
    private final Path mClipPath = new Path();
    private boolean mClipPathValid;
    private float mClipLeft;
    private float mClipTop;
    private float mClipRight;
    private float mClipBottom;
    private float mClipRadius;

    private float mRadius;
    private int mFillColor = Color.TRANSPARENT;
    private float mPlusAlpha;
    private float mContentAlpha;
    private int mStrokeColor = Color.TRANSPARENT;
    private float mStrokeWidthPx;
    @Nullable private View mCardContent;
    private boolean mContentAlphaApplied;
    private float mAppliedContentAlpha;
    private boolean mContentTransformApplied;
    private float mContentScaleX;
    private float mContentScaleY;
    private float mContentTranslationX;
    private float mContentTranslationY;
    @Nullable private Drawable mPlusIcon;
    private float mPlusIconSizePx;
    private boolean mPlusBoundsValid;
    private int mPlusBoundsLeft;
    private int mPlusBoundsTop;
    private int mPlusBoundsRight;
    private int mPlusBoundsBottom;
    private boolean mPlusAlphaApplied;
    private int mAppliedPlusAlpha;
    private int mShadowElevationPx;
    private int mShadowColor = Color.TRANSPARENT;
    private boolean mShadowApplied;
    private int mAppliedShadowColor;
    private float mAppliedShadowElevationPx;

    public OverviewAddTabGhostView(@NonNull Context context) {
        super(context);
        OverviewGhostStyle.configureNonInteractive(this);
        mStrokePaint.setStyle(Paint.Style.STROKE);
        setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                if (mRect.width() <= 0f || mRect.height() <= 0f) {
                    outline.setEmpty();
                    return;
                }
                final float radius = Math.min(mRadius,
                        Math.min(mRect.width(), mRect.height()) / 2f);
                outline.setRoundRect(
                        Math.round(mRect.left), Math.round(mRect.top),
                        Math.round(mRect.right), Math.round(mRect.bottom), radius);
            }
        });
    }

    /** Set the current frame. No allocation, just field updates + invalidate. */
    public void setFlightFrame(float left, float top, float right, float bottom,
                               float radius, int fillColor,
                               float plusAlpha, float contentAlpha) {
        final float nextRadius = Math.max(0f, radius);
        final float nextPlusAlpha = SessionOverviewTransitionMath.clamp01(plusAlpha);
        final float nextContentAlpha = SessionOverviewTransitionMath.clamp01(contentAlpha);
        final boolean outlineChanged =
                Float.compare(mRect.left, left) != 0
                || Float.compare(mRect.top, top) != 0
                || Float.compare(mRect.right, right) != 0
                || Float.compare(mRect.bottom, bottom) != 0
                || Float.compare(mRadius, nextRadius) != 0;
        final boolean contentChanged = mFillColor != fillColor
                || Float.compare(mPlusAlpha, nextPlusAlpha) != 0
                || Float.compare(mContentAlpha, nextContentAlpha) != 0;
        mRect.set(left, top, right, bottom);
        mRadius = nextRadius;
        mFillColor = fillColor;
        mPlusAlpha = nextPlusAlpha;
        mContentAlpha = nextContentAlpha;
        if (outlineChanged) {
            // The shadow outline has to follow the morphing shape, not the full-screen bounds.
            invalidateOutline();
        }
        if (outlineChanged || contentChanged) {
            invalidate();
        }
    }

    /** The button's stroke at the start, the card's stroke at the end. */
    public void setStroke(float widthPx, int color) {
        final float nextWidth = Math.max(0f, widthPx);
        if (Float.compare(mStrokeWidthPx, nextWidth) == 0 && mStrokeColor == color) {
            return;
        }
        mStrokeWidthPx = nextWidth;
        mStrokeColor = color;
        mStrokePaint.setStrokeWidth(nextWidth);
        invalidate();
    }

    /**
     * Install the direct card copy. The caller gives it the card's measured size; this container
     * scales that copy into the current morph rectangle on every frame.
     */
    public void setCardContent(@Nullable View content) {
        if (mCardContent == content) {
            return;
        }
        if (mCardContent != null && mCardContent.getParent() == this) {
            removeView(mCardContent);
        }
        mCardContent = content;
        mContentAlphaApplied = false;
        mContentTransformApplied = false;
        if (content != null) {
            OverviewGhostStyle.configureNonInteractive(content);
            content.setPivotX(0f);
            content.setPivotY(0f);
            if (content.getLayoutParams() != null) {
                addView(content, content.getLayoutParams());
            } else {
                addView(content);
            }
        }
        invalidate();
    }

    public void clearCardContent() {
        setCardContent(null);
    }

    /**
     * Start with the add button's exact elevation and shadow colour. The outline is already the
     * source circle, so the first frame matches the real button.
     */
    public void setFlightShadow(int elevationPx, int shadowColor) {
        mShadowElevationPx = Math.max(0, elevationPx);
        mShadowColor = shadowColor;
        applyShadow(1f);
    }

    /** Fade the button shadow out as the card takes over. */
    public void setShadowAlpha(float alpha) {
        applyShadow(SessionOverviewTransitionMath.clamp01(alpha));
    }

    private void applyShadow(float alpha) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // API 28+ supports an independent shadow colour; keep the elevation and fade alpha.
            final int color = FloatingShadow.withAlphaFraction(mShadowColor, alpha);
            final float elevation = mShadowElevationPx;
            if (mShadowApplied && mAppliedShadowColor == color
                    && Float.compare(mAppliedShadowElevationPx, elevation) == 0) {
                return;
            }
            mShadowApplied = true;
            mAppliedShadowColor = color;
            mAppliedShadowElevationPx = elevation;
            FloatingShadow.setShadowColors(this, color);
            setElevation(elevation);
        } else {
            // Older platforms ignore the shadow colour. Lowering the elevation is the only way
            // to make the platform shadow disappear.
            final float elevation = mShadowElevationPx * alpha;
            if (mShadowApplied
                    && Float.compare(mAppliedShadowElevationPx, elevation) == 0) {
                return;
            }
            mShadowApplied = true;
            mAppliedShadowElevationPx = elevation;
            setElevation(elevation);
        }
    }

    /** Set the "+" glyph; unlike the card copy, its size is independent of the flight frame. */
    public void setPlusIcon(@Nullable Drawable icon, float sizePx) {
        final float nextSize = Math.max(1f, sizePx);
        if (mPlusIcon != icon || Float.compare(mPlusIconSizePx, nextSize) != 0) {
            mPlusIcon = icon;
            mPlusIconSizePx = nextSize;
            mPlusBoundsValid = false;
            mPlusAlphaApplied = false;
        }
        invalidate();
    }

    @Override
    protected void dispatchDraw(@NonNull Canvas canvas) {
        if (mRect.isEmpty() || mRect.width() <= 0f || mRect.height() <= 0f) {
            super.dispatchDraw(canvas);
            return;
        }

        final float radius = Math.min(mRadius, Math.min(mRect.width(), mRect.height()) / 2f);
        mFillPaint.setColor(mFillColor);
        canvas.drawRoundRect(mRect, radius, radius, mFillPaint);

        if (mCardContent != null && mContentAlpha > 0f) {
            layoutContentInFrame();
            if (!mContentAlphaApplied
                    || Float.compare(mAppliedContentAlpha, mContentAlpha) != 0) {
                mCardContent.setAlpha(mContentAlpha);
                mContentAlphaApplied = true;
                mAppliedContentAlpha = mContentAlpha;
            }
            if (!mClipPathValid
                    || Float.compare(mClipLeft, mRect.left) != 0
                    || Float.compare(mClipTop, mRect.top) != 0
                    || Float.compare(mClipRight, mRect.right) != 0
                    || Float.compare(mClipBottom, mRect.bottom) != 0
                    || Float.compare(mClipRadius, radius) != 0) {
                mClipPath.reset();
                mClipPath.addRoundRect(mRect, radius, radius, Path.Direction.CW);
                mClipPathValid = true;
                mClipLeft = mRect.left;
                mClipTop = mRect.top;
                mClipRight = mRect.right;
                mClipBottom = mRect.bottom;
                mClipRadius = radius;
            }
            canvas.save();
            canvas.clipPath(mClipPath);
            super.dispatchDraw(canvas);
            canvas.restore();
        }

        drawStroke(canvas, radius);
        drawPlus(canvas);
    }

    /** Place the card copy at its natural size, then scale it into the current flight frame. */
    private void layoutContentInFrame() {
        final View content = mCardContent;
        if (content == null || content.getWidth() <= 0 || content.getHeight() <= 0) {
            return;
        }
        final float scaleX = mRect.width() / content.getWidth();
        final float scaleY = mRect.height() / content.getHeight();
        final float translationX = mRect.left;
        final float translationY = mRect.top;
        if (!mContentTransformApplied
                || Float.compare(mContentScaleX, scaleX) != 0
                || Float.compare(mContentScaleY, scaleY) != 0
                || Float.compare(mContentTranslationX, translationX) != 0
                || Float.compare(mContentTranslationY, translationY) != 0) {
            content.setScaleX(scaleX);
            content.setScaleY(scaleY);
            content.setTranslationX(translationX);
            content.setTranslationY(translationY);
            mContentTransformApplied = true;
            mContentScaleX = scaleX;
            mContentScaleY = scaleY;
            mContentTranslationX = translationX;
            mContentTranslationY = translationY;
        }
    }

    private void drawPlus(@NonNull Canvas canvas) {
        final Drawable plus = mPlusIcon;
        if (plus == null || mPlusAlpha <= 0f) {
            return;
        }
        final int size = Math.max(1, Math.round(mPlusIconSizePx));
        final float cx = mRect.centerX();
        final float cy = mRect.centerY();
        final int left = Math.round(cx - size / 2f);
        final int top = Math.round(cy - size / 2f);
        final int right = left + size;
        final int bottom = top + size;
        if (!mPlusBoundsValid || mPlusBoundsLeft != left || mPlusBoundsTop != top
                || mPlusBoundsRight != right || mPlusBoundsBottom != bottom) {
            plus.setBounds(left, top, right, bottom);
            mPlusBoundsValid = true;
            mPlusBoundsLeft = left;
            mPlusBoundsTop = top;
            mPlusBoundsRight = right;
            mPlusBoundsBottom = bottom;
        }
        final int alpha = Math.round(mPlusAlpha * 255f);
        if (!mPlusAlphaApplied || mAppliedPlusAlpha != alpha) {
            plus.setAlpha(alpha);
            mPlusAlphaApplied = true;
            mAppliedPlusAlpha = alpha;
        }
        plus.draw(canvas);
    }

    /**
     * The button's GradientDrawable stroke is clipped to its oval, so only the inner half is
     * visible. Inset by half the width to reproduce that on the ghost and to match
     * {@link SessionOverviewCardView}, which also draws its stroke fully inside the card outline.
     */
    private void drawStroke(@NonNull Canvas canvas, float radius) {
        if (mStrokeWidthPx <= 0f || Color.alpha(mStrokeColor) == 0
                || mRect.width() <= mStrokeWidthPx || mRect.height() <= mStrokeWidthPx) {
            return;
        }
        final float inset = mStrokeWidthPx / 2f;
        final float strokeRadius = Math.max(0f, radius - inset);
        mStrokePaint.setColor(mStrokeColor);
        canvas.drawRoundRect(
                mRect.left + inset, mRect.top + inset,
                mRect.right - inset, mRect.bottom - inset,
                strokeRadius, strokeRadius, mStrokePaint);
    }
}
