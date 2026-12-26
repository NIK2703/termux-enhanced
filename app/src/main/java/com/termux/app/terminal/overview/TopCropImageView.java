package com.termux.app.terminal.overview;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.util.AttributeSet;
import android.widget.ImageView;

import androidx.annotation.Nullable;

import com.termux.app.terminal.shared.FloatingShadow;

/**
 * ImageView that fills its width without stretching and keeps the image's top edge visible.
 *
 * <p>A terminal thumbnail has a well-defined aspect ratio. When its rectangle is shorter than the
 * bitmap, the old {@code fitXY} scaled both axes and distorted the glyphs; when it was taller, the
 * remaining space was spread around the image. This view instead scales the bitmap only by width:
 * the top edge stays pinned to the view's top, a shorter image leaves the bottom empty, and a
 * taller image is clipped at the bottom. The overview uses the same rule for rendered previews and
 * for the terminal frames that fly in and out of the grid, so the hand-off between them cannot
 * change the glyph aspect ratio or move the first row.</p>
 *
 * <p>When the stretched-glyph-grid setting is on, the resting preview is painted with the same
 * independent-axis stretch as the live terminal. The flight frame is rendered the same way and
 * this view stretches it into the card rectangle, so the combined mapping is identical at the
 * card endpoint and becomes the live terminal mapping at the terminal endpoint.</p>
 *
 * <p>The view clips its own drawing rectangle and relies on its rounded outline for the card
 * corners, because the ghost layer deliberately does not clip its children. A frame that must
 * paint the card stroke outside its bounds disables both view-level clips and clips only the image
 * to the rounded shape before drawing the stroke past the preview edge.</p>
 */
public final class TopCropImageView extends ImageView {

    private final Matrix mScaleMatrix = new Matrix();
    /** Reused bounds for the rectangular clip; flying ghosts resize every animation frame. */
    private final Rect mClipRect = new Rect();
    private boolean mSkipClipBounds;
    /** Cover the view instead of width-filling it; used by the square add-button source. */
    private boolean mCenterCrop;
    /** Scale both axes independently so the terminal grid fills the whole view. */
    private boolean mStretchToFill;
    /** Optional card outline drawn over the frame while it is flying. */
    private final Paint mBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float mBorderWidth;
    private float mBorderRadius;
    private int mBorderColor;
    private float mBorderAlpha;
    /**
     * Paint the flight stroke around the outside of this view, matching a resting card whose
     * stroke ring grows past the preview. The image is clipped manually instead.
     */
    private boolean mOutsideBorder;
    /** Reused rounded clip for the image when the view outline no longer clips it. */
    private final Path mImageClipPath = new Path();
    /** Dimensions and radius that currently describe {@link #mImageClipPath}. */
    private int mImageClipWidth = -1;
    private int mImageClipHeight = -1;
    private float mImageClipRadius = -1f;

    public TopCropImageView(Context context) {
        this(context, null);
    }

    public TopCropImageView(Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public TopCropImageView(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        setScaleType(ScaleType.MATRIX);
    }

    @Override
    public void setImageDrawable(@Nullable Drawable drawable) {
        super.setImageDrawable(drawable);
        updateScaleMatrix();
    }

    /**
     * Disable the explicit clip rectangle and rely on {@code clipToOutline} alone. Needed when a
     * flight ghost must cast an elevation shadow: {@code setClipBounds} clips the shadow to the
     * view's own bounds, hiding everything outside it.
     */
    public void setSkipClipBounds(boolean skip) {
        if (mSkipClipBounds == skip) {
            return;
        }
        mSkipClipBounds = skip;
        if (skip) {
            setClipBounds(null);
        }
        else if (getWidth() > 0 && getHeight() > 0) {
            setClipBounds(widthBounds());
        }
    }

    /**
     * Fill the whole view instead of width-filling and top-cropping. The add-button morph starts
     * from a square source, so a width-filled portrait terminal would leave a transparent strip
     * at the bottom until the frame reaches the terminal's own aspect. Cover-scaling keeps the
     * square filled with undistorted glyphs and converges to an exact fit at the target rect.
     */
    public void setCenterCrop(boolean centerCrop) {
        if (mCenterCrop == centerCrop) {
            return;
        }
        mCenterCrop = centerCrop;
        updateScaleMatrix();
    }

    /**
     * Fill both axes independently. This is the card-side counterpart of the live terminal's
     * stretched glyph grid: the frame bitmap is already painted with independent-axis scaling,
     * and this matrix carries it into the current flight rectangle without changing the
     * combined column and row pitch.
     */
    public void setStretchToFill(boolean stretchToFill) {
        if (mStretchToFill == stretchToFill) {
            return;
        }
        mStretchToFill = stretchToFill;
        updateScaleMatrix();
    }

    private Rect widthBounds() {
        mClipRect.set(0, 0, getWidth(), getHeight());
        return mClipRect;
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        setClipBounds(!mSkipClipBounds && width > 0 && height > 0
                ? widthBounds() : null);
        updateScaleMatrix();
    }

    /** Refresh the image matrix when a live source changed its intrinsic size. */
    public void refreshDrawableGeometry() {
        updateScaleMatrix();
    }

    /**
     * Recompute the fill matrix after the drawable or the view bounds changed.
     *
     * <p>{@link ImageView} in {@code MATRIX} mode draws the drawable at its intrinsic size and then
     * applies this matrix. The default width-fill path has deliberately no vertical component and
     * no centring translation: a taller image is cut off at the bottom, and a shorter one stays at
     * the top. The stretched-glyph-grid path uses independent x/y scales instead; center-crop
     * remains the special add-button mapping and takes precedence.</p>
     */
    /** Both the drawable and the padded view area must have a positive size. */
    private static boolean hasDrawableSize(int drawableWidth, int availableWidth, int availableHeight) {
        return drawableWidth > 0 && availableWidth > 0 && availableHeight > 0;
    }

    private void updateScaleMatrix() {
        // The ImageView constructor can call setImageDrawable() through an android:src attribute
        // before this subclass's field initializer has run. There is no image content to size yet
        // at that point; the normal setImageDrawable()/onSizeChanged() path will update it later.
        if (mScaleMatrix == null) {
            return;
        }

        final Drawable drawable = getDrawable();
        final int drawableWidth = drawable != null ? drawable.getIntrinsicWidth() : -1;
        final int drawableHeight = drawable != null ? drawable.getIntrinsicHeight() : -1;
        final int availableWidth = Math.max(0,
                getWidth() - getPaddingLeft() - getPaddingRight());
        final int availableHeight = Math.max(0,
                getHeight() - getPaddingTop() - getPaddingBottom());
        if (!hasDrawableSize(drawableWidth, availableWidth, availableHeight)) {
            mScaleMatrix.reset();
            setImageMatrix(mScaleMatrix);
            return;
        }
        if (mCenterCrop && drawableHeight > 0) {
            final float scale = Math.max(availableWidth / (float) drawableWidth,
                    availableHeight / (float) drawableHeight);
            final float dx = (availableWidth - drawableWidth * scale) / 2f;
            final float dy = (availableHeight - drawableHeight * scale) / 2f;
            mScaleMatrix.setScale(scale, scale);
            mScaleMatrix.postTranslate(dx, dy);
            setImageMatrix(mScaleMatrix);
            return;
        }
        if (mStretchToFill && drawableHeight > 0) {
            mScaleMatrix.setScale(
                    availableWidth / (float) drawableWidth,
                    availableHeight / (float) drawableHeight);
            setImageMatrix(mScaleMatrix);
            return;
        }

        final float scale = (float) availableWidth / drawableWidth;
        mScaleMatrix.setScale(scale, scale);
        setImageMatrix(mScaleMatrix);
    }

    /**
     * Draw this frame's stroke outside its bounds, like a resting card whose reserved ring puts
     * the stroke past the preview edge. The rounded image clip moves into {@link #onDraw}, so
     * the view outline and clip bounds must stop trimming the outer half of the stroke.
     */
    public void enableOutsideBorder() {
        if (mOutsideBorder) {
            return;
        }
        mOutsideBorder = true;
        setSkipClipBounds(true);
        setClipToOutline(false);
        invalidate();
    }

    public void setFlightBorder(float width, int color, float radius, float alpha) {
        width = Math.max(0f, width);
        radius = Math.max(0f, radius);
        alpha = Math.max(0f, Math.min(1f, alpha));
        if (mBorderWidth == width && mBorderRadius == radius
                && mBorderColor == color && mBorderAlpha == alpha) {
            return;
        }
        mBorderWidth = width;
        mBorderRadius = radius;
        mBorderColor = color;
        mBorderAlpha = alpha;
        mBorderPaint.setStyle(Paint.Style.STROKE);
        mBorderPaint.setStrokeWidth(width);
        mBorderPaint.setColor(FloatingShadow.withAlphaFraction(color, alpha));
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        final int width = getWidth();
        final int height = getHeight();
        if (mOutsideBorder) {
            // The view outline no longer clips this child. Keep the image itself rounded with
            // the same radius the resting preview uses, then draw the stroke past the bounds.
            if (width > 0 && height > 0) {
                final float radius = Math.max(0f, mBorderRadius);
                if (mImageClipWidth != width || mImageClipHeight != height
                        || Float.compare(mImageClipRadius, radius) != 0) {
                    mImageClipWidth = width;
                    mImageClipHeight = height;
                    mImageClipRadius = radius;
                    mImageClipPath.reset();
                    mImageClipPath.addRoundRect(0f, 0f, width, height,
                            radius, radius, Path.Direction.CW);
                }
                final int save = canvas.save();
                canvas.clipPath(mImageClipPath);
                super.onDraw(canvas);
                canvas.restoreToCount(save);
            }
        } else {
            super.onDraw(canvas);
        }
        if (mBorderWidth <= 0f || mBorderAlpha <= 0f
                || width <= mBorderWidth || height <= mBorderWidth) {
            return;
        }
        final float inset = mBorderWidth / 2f;
        if (mOutsideBorder) {
            // Same geometry as SessionOverviewCardView: the stroke starts at the preview edge
            // and its outer edge is one full stroke width beyond it.
            final float radius = Math.max(0f, mBorderRadius + inset);
            canvas.drawRoundRect(-inset, -inset, width + inset, height + inset,
                    radius, radius, mBorderPaint);
        } else {
            final float radius = Math.max(0f, mBorderRadius - inset);
            canvas.drawRoundRect(inset, inset, width - inset, height - inset,
                    radius, radius, mBorderPaint);
        }
    }
}
