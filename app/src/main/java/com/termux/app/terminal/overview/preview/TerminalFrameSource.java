package com.termux.app.terminal.overview.preview;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.terminal.ScreenSnapshot;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalRenderSnapshot;
import com.termux.terminal.TerminalSession;
import com.termux.view.KittyImageFrame;
import com.termux.view.TerminalImageCache;
import com.termux.view.TerminalPreviewRenderer;

/**
 * A fixed-size terminal raster that stays in sync with its emulator while a transition is on
 * screen.
 *
 * <p>The first frame is painted synchronously in the constructor so the flight never starts with
 * an empty bitmap. Later repaints are submitted to the frame raster lane as immutable
 * {@link TerminalRenderSnapshot}s captured on the main thread; the expensive
 * {@link TerminalPreviewRenderer} work happens off main. Three buffers rotate so the bitmap being
 * sampled by RenderThread is never the one being painted: {@code mFront} is drawn, {@code mBack}
 * is the raster target (or in flight), and {@code mSpare} is the retired front. No bitmap is
 * allocated per frame and no PTY is resized.</p>
 */
public final class TerminalFrameSource {

    public interface TopRowProvider {
        int getTopRow();
    }

    @NonNull
    private final TerminalSession mSession;
    @NonNull
    private final SessionOverviewRasterizer mRasterizer;
    @NonNull
    private final TopRowProvider mTopRowProvider;
    private final int mWidth;
    private final int mHeight;
    private int mTextSizeDp;
    private float mDensity;
    @NonNull
    private final Typeface mTypeface;
    private final int mBackgroundTransparencyPercent;
    /**
     * Kitty bitmaps for this session, shared with the live view through the session cache.
     * Image ids are session-local, so the cache is looked up by session, never global.
     */
    @NonNull
    private final TerminalImageCache mImageCache;
    /** True on the live-terminal side of a flight, where the grid fills the whole bitmap. */
    private boolean mStretchToFill;
    /**
     * Card preview raster size used on the card side of a stretched flight. A positive value
     * makes the frame paint a resting card preview into the top-left rectangle of that size;
     * zero keeps the full live-terminal raster.
     */
    private int mStretchedPreviewTargetWidth;
    private int mStretchedPreviewTargetHeight;

    /** Bitmap currently handed to Canvas; only main reads it, RenderThread may still sample it. */
    @Nullable
    private Bitmap mFront;
    /** Offscreen raster target, owned by a background job while {@link #mInFlight}. */
    @Nullable
    private Bitmap mBack;
    /** Retired front, reused as the next back buffer once RenderThread has moved on. */
    @Nullable
    private Bitmap mSpare;
    /**
     * Render viewport dimensions of the content currently in {@link #mFront}. They change when
     * a card-side raster lands, independently of the fixed bitmap allocation size.
     */
    private int mFrontRenderWidth;
    private int mFrontRenderHeight;
    private final Rect mDrawRect = new Rect();
    @NonNull
    private final Paint mAlphaPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);

    @Nullable
    private Runnable mInvalidationCallback;
    private boolean mDirty = true;
    private boolean mInFlight;
    private boolean mReleased;
    private int mGeneration;

    private int mLastTopRow = Integer.MIN_VALUE;
    private int mLastCursorRow = Integer.MIN_VALUE;
    private int mLastCursorCol = Integer.MIN_VALUE;
    private boolean mLastCursorVisible;
    private int mLastColumns = Integer.MIN_VALUE;
    private int mLastRows = Integer.MIN_VALUE;

    public TerminalFrameSource(@NonNull TerminalSession session,
                        @NonNull SessionOverviewRasterizer rasterizer,
                        int width, int height,
                        int textSizeDp, float density, @NonNull Typeface typeface,
                        int backgroundTransparencyPercent, boolean stretchToFill,
                        int stretchedPreviewTargetWidth, int stretchedPreviewTargetHeight,
                        @NonNull TopRowProvider topRowProvider) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("Terminal frame must have a positive size");
        }
        mSession = session;
        mRasterizer = rasterizer;
        mWidth = width;
        mHeight = height;
        mTextSizeDp = textSizeDp;
        mDensity = density;
        mTypeface = typeface;
        mBackgroundTransparencyPercent = backgroundTransparencyPercent;
        mStretchToFill = stretchToFill;
        setStretchedPreviewTargetSize(stretchedPreviewTargetWidth, stretchedPreviewTargetHeight);
        mTopRowProvider = topRowProvider;
        mImageCache = TerminalImageCache.forSession(session);
        // Flight frames use the same 8-bit format as resting cards: RGB_565 would tint their
        // light greys green and the colour would pop when the frame lands.
        mFront = Bitmap.createBitmap(width, height, TerminalPreviewRenderer.BITMAP_CONFIG);
        mBack = Bitmap.createBitmap(width, height, TerminalPreviewRenderer.BITMAP_CONFIG);
        mFrontRenderWidth = currentRenderWidth();
        mFrontRenderHeight = currentRenderHeight();
        renderFirstFrameSynchronously();
    }

    public int getWidth() {
        return mWidth;
    }

    public int getHeight() {
        return mHeight;
    }

    /**
     * Geometry of the content currently in the front buffer. It is the card preview rectangle on
     * the card side of a stretched flight and the full live frame on the terminal side. The
     * drawable reports this as its intrinsic size so the image view maps exactly that rectangle
     * into the flight bounds without resampling the card preview through the larger allocation.
     */
    public int getFrontRenderWidth() {
        return mFrontRenderWidth;
    }

    public int getFrontRenderHeight() {
        return mFrontRenderHeight;
    }

    /**
     * Change the glyph pitch used by the next raster. The bitmap stays the same size; only the
     * number of visible cells and their scale change.
     *
     * <p>Changing the pitch is a render-configuration change, not terminal output. Any raster
     * already in flight was submitted with the old configuration and is invalidated so it can
     * never become the front buffer after the hand-off.</p>
     */
    public void setTextSizeDp(int textSizeDp, float density) {
        if (mReleased || textSizeDp == mTextSizeDp && Float.compare(density, mDensity) == 0) {
            return;
        }
        mTextSizeDp = textSizeDp;
        mDensity = density;
        onRenderConfigChanged();
    }

    /**
     * Switch the frame between the card-side width-fit and the live-terminal fill mapping.
     * Called at the font hand-off, when the flight stops matching the card and starts matching
     * the stretched terminal view.
     */
    public void setStretchToFill(boolean stretchToFill) {
        if (mReleased || stretchToFill == mStretchToFill) {
            return;
        }
        mStretchToFill = stretchToFill;
        onRenderConfigChanged();
    }

    /**
     * Set the card preview raster size used by the card side of a stretched flight. Zero returns
     * to the full live-terminal raster. A changed size invalidates any raster already in flight
     * and marks the frame dirty; callers that switch sides mid-flight also request a synchronous
     * repaint so the new geometry is active before the next animation frame is drawn.
     */
    public void setStretchedPreviewTarget(int targetWidth, int targetHeight) {
        if (mReleased) {
            return;
        }
        final int width = mStretchedPreviewTargetWidth;
        final int height = mStretchedPreviewTargetHeight;
        setStretchedPreviewTargetSize(targetWidth, targetHeight);
        if (width != mStretchedPreviewTargetWidth || height != mStretchedPreviewTargetHeight) {
            onRenderConfigChanged();
        }
    }

    /**
     * Invalidate an in-flight raster after a configuration change and request a repaint.
     *
     * <p>The generation bump is separate from {@link #markDirty()} because the dirty flag may
     * already be set from terminal output while a raster with the previous configuration is
     * still running. The completion checks the generation and discards that result.</p>
     */
    private void onRenderConfigChanged() {
        if (mReleased) {
            return;
        }
        mGeneration++;
        markDirty();
    }

    private void setStretchedPreviewTargetSize(int targetWidth, int targetHeight) {
        final boolean usable = targetWidth > 0 && targetHeight > 0;
        mStretchedPreviewTargetWidth = usable ? targetWidth : 0;
        mStretchedPreviewTargetHeight = usable ? targetHeight : 0;
    }

    /** True while the requested raster is a resting card preview rather than the live view. */
    private boolean isCardFrame() {
        return mStretchToFill
                && mStretchedPreviewTargetWidth > 0 && mStretchedPreviewTargetHeight > 0;
    }

    /** Render width of the requested frame; the bitmap allocation always stays live-sized. */
    private int currentRenderWidth() {
        return isCardFrame() ? mStretchedPreviewTargetWidth : mWidth;
    }

    private int currentRenderHeight() {
        return isCardFrame() ? mStretchedPreviewTargetHeight : mHeight;
    }

    /** True while the frame paints the live-terminal fill mapping instead of width-fit. */
    public boolean isStretchToFill() {
        return mStretchToFill;
    }

    public boolean isOpaque() {
        return mBackgroundTransparencyPercent == 0;
    }

    public void setInvalidationCallback(@Nullable Runnable callback) {
        mInvalidationCallback = callback;
    }

    /** Mark the raster stale after terminal output or another emulator change. */
    public void markDirty() {
        if (mReleased || mDirty) {
            return;
        }
        mDirty = true;
        final Runnable callback = mInvalidationCallback;
        if (callback != null) {
            callback.run();
        }
    }

    /**
     * Compare the cheap transient emulator state that can change without a text callback:
     * cursor blink, cursor position and the terminal grid size. The scroll position is read from
     * the owning terminal view through {@link TopRowProvider}.
     */
    public void syncTransientState() {
        if (mReleased) {
            return;
        }
        final TerminalEmulator emulator = mSession.getEmulator();
        if (emulator == null) {
            return;
        }

        final int topRow = mTopRowProvider.getTopRow();
        final boolean cursorChanged = emulator.getCursorRow() != mLastCursorRow
                || emulator.getCursorCol() != mLastCursorCol
                || emulator.shouldCursorBeVisible() != mLastCursorVisible;
        final boolean sizeChanged = emulator.mColumns != mLastColumns || emulator.mRows != mLastRows;
        if (topRow != mLastTopRow || cursorChanged || sizeChanged) {
            markDirty();
        }
    }

    public void draw(@NonNull Canvas canvas) {
        draw(canvas, 255);
    }

    /**
     * Paint the front raster at {@code alpha}. The add-button hand-off crossfades the source button
     * into the terminal through {@link android.widget.ImageView#setImageAlpha(int)}, which reaches
     * this drawable as {@code Drawable.setAlpha()}. The terminal view itself still owns its own
     * alpha; this only affects the drawable copy used by a flight.
     */
    public void draw(@NonNull Canvas canvas, int alpha) {
        if (alpha <= 0 || mReleased || mFront == null || mFront.isRecycled()) {
            return;
        }
        renderIfDirty();
        // Match the filtering of the BitmapDrawable used by resting cards, otherwise the
        // downscaled glyphs would visibly change at the opening and closing hand-offs.
        final Bitmap front = mFront;
        mAlphaPaint.setAlpha(alpha);
        // A card-side raster occupies only the top-left preview rectangle of the live-sized
        // allocation. Draw that rectangle 1:1 at the drawable origin; the drawable reports the
        // same dimensions as its intrinsic size, so TopCropImageView maps it directly into the
        // flight bounds and the card endpoint uses an identity matrix with no second resample.
        mDrawRect.set(0, 0, mFrontRenderWidth, mFrontRenderHeight);
        canvas.drawBitmap(front, mDrawRect, mDrawRect, mAlphaPaint);
    }

    /**
     * Paint the opening frame on main. A flight must never start blank, and this one frame is
     * cheap enough to do inline; every later repaint is asynchronous.
     */
    private void renderFirstFrameSynchronously() {
        final boolean cardFrame = isCardFrame();
        final int cardWidth = cardFrame ? mStretchedPreviewTargetWidth : 0;
        final int cardHeight = cardFrame ? mStretchedPreviewTargetHeight : 0;
        final int renderWidth = cardFrame ? cardWidth : mWidth;
        final int renderHeight = cardFrame ? cardHeight : mHeight;
        mFrontRenderWidth = renderWidth;
        mFrontRenderHeight = renderHeight;
        final TerminalEmulator emulator = mSession.getEmulator();
        if (emulator == null || mFront == null) {
            return;
        }
        final int topRow = mTopRowProvider.getTopRow();
        final ScreenSnapshot imageSnapshot = emulator.getPublishedSnapshot();
        final KittyImageFrame images =
            mImageCache.snapshotFrame(imageSnapshot, Math.max(mWidth, mHeight));
        try {
            TerminalPreviewRenderer.renderDpForFlight(emulator, mFront, mTextSizeDp,
                    mDensity, mTypeface, topRow, mBackgroundTransparencyPercent,
                    mStretchToFill, cardWidth, cardHeight, images);
        } catch (RuntimeException ignored) {
            // A terminal that cannot be drawn leaves the freshly allocated bitmap blank.
        }
        recordTransientState(emulator, topRow);
        mDirty = false;
    }

    /**
     * Replace the front raster synchronously using the current configuration.
     *
     * <p>Used at the flight's midpoint, where the card-side preview becomes the live terminal
     * frame (or the reverse on opening). Rendering that switch asynchronously would leave the
     * previous side's bitmap in front for a frame or more while its intrinsic geometry already
     * belongs to the other side, which is exactly the stale-card-frame flash. The old generation
     * is invalidated first, so any raster still in flight is discarded on completion.</p>
     */
    public void renderCurrentSynchronously() {
        if (mReleased) {
            return;
        }
        final TerminalEmulator emulator = mSession.getEmulator();
        if (emulator == null) {
            return;
        }
        final int topRow = mTopRowProvider.getTopRow();
        final TerminalRenderSnapshot snapshot;
        try {
            snapshot = TerminalRenderSnapshot.capture(emulator, topRow);
        } catch (RuntimeException ignored) {
            return;
        }
        final Bitmap target = obtainSynchronousTarget();
        if (target == null) {
            return;
        }
        final boolean targetWasBack = target == mBack;
        final boolean targetWasSpare = target == mSpare;
        final boolean targetWasCreated = !targetWasBack && !targetWasSpare;
        final ScreenSnapshot imageSnapshot = emulator.getPublishedSnapshot();
        final KittyImageFrame images =
            mImageCache.snapshotFrame(imageSnapshot, Math.max(mWidth, mHeight));
        final boolean cardFrame = isCardFrame();
        final int cardWidth = cardFrame ? mStretchedPreviewTargetWidth : 0;
        final int cardHeight = cardFrame ? mStretchedPreviewTargetHeight : 0;
        final int renderWidth = cardFrame ? cardWidth : mWidth;
        final int renderHeight = cardFrame ? cardHeight : mHeight;
        try {
            TerminalPreviewRenderer.renderDpForFlight(snapshot, target, mTextSizeDp,
                    mDensity, mTypeface, snapshot.getTopRow(),
                    mBackgroundTransparencyPercent, mStretchToFill,
                    cardWidth, cardHeight, images);
        } catch (RuntimeException ignored) {
            if (targetWasCreated) {
                recycleBitmap(target);
            }
            return;
        }
        // Cancel any raster submitted with the previous configuration before swapping the front.
        mGeneration++;
        final Bitmap oldFront = mFront;
        mFront = target;
        if (targetWasBack) {
            mBack = mSpare;
            mSpare = oldFront;
        } else {
            // The in-flight back (if any) stays owned by its job; a spare target is now the front.
            mSpare = oldFront;
        }
        mFrontRenderWidth = renderWidth;
        mFrontRenderHeight = renderHeight;
        recordTransientState(emulator, topRow);
        mDirty = false;
        final Runnable callback = mInvalidationCallback;
        if (callback != null) {
            callback.run();
        }
    }

    /**
     * Choose an offscreen bitmap for the synchronous midpoint raster. Never returns the bitmap
     * currently displayed or the target of an in-flight job.
     */
    @Nullable
    private Bitmap obtainSynchronousTarget() {
        if (!mInFlight) {
            if (isBackReusable() && mBack != mFront) {
                return mBack;
            }
            if (canRecycleBack()) {
                recycleBitmap(mBack);
            }
            mBack = null;
        }
        if (mSpare != null && mSpare != mFront && mSpare != mBack) {
            if (!mSpare.isRecycled() && matchesBackSize(mSpare)) {
                return mSpare;
            }
            recycleBitmap(mSpare);
            mSpare = null;
        }
        try {
            return Bitmap.createBitmap(mWidth, mHeight, TerminalPreviewRenderer.BITMAP_CONFIG);
        } catch (OutOfMemoryError ignored) {
            return null;
        }
    }

    /** Capture one snapshot on main and hand it to the frame raster lane. */
    private void renderIfDirty() {
        if (!mDirty || mInFlight || mReleased) {
            return;
        }
        final TerminalEmulator emulator = mSession.getEmulator();
        if (emulator == null) {
            return;
        }
        final Bitmap target = obtainBack();
        if (target == null) {
            return;
        }

        final int topRow = mTopRowProvider.getTopRow();
        final TerminalRenderSnapshot snapshot;
        try {
            snapshot = TerminalRenderSnapshot.capture(emulator, topRow);
        } catch (RuntimeException ignored) {
            // The emulator may have been resized between the geometry read and the copy. Keep the
            // dirty flag; the next output or layout callback requests another snapshot.
            return;
        }
        final ScreenSnapshot imageSnapshot = emulator.getPublishedSnapshot();
        final KittyImageFrame images =
            mImageCache.snapshotFrame(imageSnapshot, Math.max(mWidth, mHeight));
        recordTransientState(emulator, topRow);
        mDirty = false;
        mInFlight = true;
        final int generation = ++mGeneration;
        final boolean cardFrame = isCardFrame();
        final int cardWidth = cardFrame ? mStretchedPreviewTargetWidth : 0;
        final int cardHeight = cardFrame ? mStretchedPreviewTargetHeight : 0;
        final int renderWidth = cardFrame ? cardWidth : mWidth;
        final int renderHeight = cardFrame ? cardHeight : mHeight;
        mRasterizer.submitFrame(snapshot, target, mTextSizeDp, mDensity, mTypeface,
                mBackgroundTransparencyPercent, mStretchToFill,
                cardWidth, cardHeight, images, generation,
                completedGeneration -> onFrameRendered(target, completedGeneration,
                        renderWidth, renderHeight));
    }

    /** Select an offscreen buffer that is neither the bitmap on screen nor already in flight. */
    @Nullable
    private Bitmap obtainBack() {
        final Bitmap reusable = takeReusableBack();
        if (reusable != null) {
            return reusable;
        }
        recycleStaleSpare();
        try {
            mBack = Bitmap.createBitmap(mWidth, mHeight, TerminalPreviewRenderer.BITMAP_CONFIG);
            return mBack;
        } catch (OutOfMemoryError ignored) {
            mBack = null;
            return null;
        }
    }

    @Nullable
    private Bitmap takeReusableBack() {
        if (isBackReusable()) {
            return mBack;
        }
        if (canRecycleBack()) {
            recycleBitmap(mBack);
        }
        if (canAdoptSpare()) {
            mBack = mSpare;
            mSpare = null;
            return mBack;
        }
        return null;
    }

    private boolean isBackReusable() {
        return mBack != null && !mBack.isRecycled() && matchesBackSize(mBack);
    }

    private boolean canRecycleBack() {
        return mBack != null && !mBack.isRecycled() && mBack != mFront && mBack != mSpare;
    }

    private boolean canAdoptSpare() {
        return mSpare != null && !mSpare.isRecycled() && matchesBackSize(mSpare);
    }

    private void recycleStaleSpare() {
        if (mSpare != null && !mSpare.isRecycled()) {
            recycleBitmap(mSpare);
        }
    }

    private boolean matchesBackSize(@NonNull Bitmap bitmap) {
        return bitmap.getWidth() == mWidth && bitmap.getHeight() == mHeight
                && bitmap.getConfig() == TerminalPreviewRenderer.BITMAP_CONFIG;
    }

    /** Called on main when the background raster has finished. Rotate buffers and redraw. */
    private void onFrameRendered(@NonNull Bitmap target, int generation,
                                 int renderWidth, int renderHeight) {
        if (mReleased) {
            if (target != mFront && target != mSpare && target != mBack) {
                recycleBitmap(target);
            }
            return;
        }
        if (generation != mGeneration || mBack != target || mFront == target) {
            if (target == mBack && mInFlight) {
                // The in-flight job finished with a superseded configuration or content. Release
                // the in-flight slot so the latest state can be submitted; the bitmap itself stays
                // reusable as the back buffer because no front or spare aliases it.
                mInFlight = false;
                if (mDirty) {
                    renderIfDirty();
                }
            } else if (target != mFront && target != mSpare && target != mBack) {
                recycleBitmap(target);
            }
            return;
        }
        final Bitmap oldFront = mFront;
        mFront = target;
        mFrontRenderWidth = renderWidth;
        mFrontRenderHeight = renderHeight;
        mBack = mSpare;
        mSpare = oldFront;
        mInFlight = false;
        final Runnable callback = mInvalidationCallback;
        if (callback != null) {
            callback.run();
        }
    }

    private void recordTransientState(@NonNull TerminalEmulator emulator, int topRow) {
        mLastTopRow = topRow;
        mLastCursorRow = emulator.getCursorRow();
        mLastCursorCol = emulator.getCursorCol();
        mLastCursorVisible = emulator.shouldCursorBeVisible();
        mLastColumns = emulator.mColumns;
        mLastRows = emulator.mRows;
    }

    public void release() {
        if (mReleased) {
            return;
        }
        mReleased = true;
        mInvalidationCallback = null;
        recycleBitmap(mFront);
        mFront = null;
        if (!mInFlight) {
            recycleBitmap(mBack);
            recycleBitmap(mSpare);
        } else if (mSpare != mBack) {
            // The in-flight target is owned by the raster job. Its completion sees mReleased and
            // recycles it; the retired front is safe to release here.
            recycleBitmap(mSpare);
        }
        mBack = null;
        mSpare = null;
    }

    private static void recycleBitmap(@Nullable Bitmap bitmap) {
        if (bitmap != null && !bitmap.isRecycled()) {
            bitmap.recycle();
        }
    }
}
