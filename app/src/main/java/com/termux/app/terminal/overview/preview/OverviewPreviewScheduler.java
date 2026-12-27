package com.termux.app.terminal.overview.preview;

import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.widget.ScrollView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.terminal.ScreenSnapshot;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalRenderSnapshot;
import com.termux.terminal.TerminalSession;
import com.termux.view.KittyImageFrame;
import com.termux.view.TerminalImageCache;
import com.termux.view.TerminalPreviewRenderer;
import com.termux.view.TerminalPreviewRenderer.GridRaster;
import com.termux.app.terminal.overview.SessionOverviewCardView;
import com.termux.app.terminal.overview.SessionOverviewGridView;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Owns the per-card preview pipeline: dirty marking, viewport requests, throttling and the
 * raster completion hand-off.
 *
 * <p>The rasterizer is shared with the flight-frame path, so it is injected instead of owned.
 * The scheduler never blocks on a transition; it simply leaves the dirty flags for the next
 * request.</p>
 */
public final class OverviewPreviewScheduler {

    public interface Host {
        @NonNull
        List<SessionOverviewCardView.Card> cards();

        boolean isShowing();

        boolean isActivityStopped();

        /** True while a closing card or closing transition must keep the thumbnails frozen. */
        boolean isPreviewBlocked();

        @Nullable
        SessionOverviewCardView.Card addTabFlightCard();

        @Nullable
        SessionOverviewGridView grid();

        @Nullable
        ScrollView scrollView();

        int cardWidth();

        int cardHeight();

        long previewIntervalMs();

        @Nullable
        GridRaster gridRaster();

        int previewTextSizeDp();

        float previewDensity();

        @NonNull
        Typeface previewTypeface();

        boolean stretchGlyphGridEnabled();

        int backgroundTransparency();

        int scrollTopRow(@NonNull com.termux.terminal.TerminalSession session);
    }

    private final SessionOverviewRasterizer mRasterizer;
    private final Host mHost;
    private final int[] mVisibleChildRange = new int[2];
    private final int[] mPreviewSize = new int[2];
    /**
     * Decode listeners registered on session image caches. A thumbnail can become ready long
     * after the preview that requested it was submitted, so the card must be marked dirty again
     * and re-requested instead of waiting for the next unrelated terminal output.
     */
    private final Map<TerminalSession, Runnable> mImageListeners = new HashMap<>();

    public OverviewPreviewScheduler(@NonNull SessionOverviewRasterizer rasterizer, @NonNull Host host) {
        mRasterizer = rasterizer;
        mHost = host;
    }

    /**
     * Mark every card for a full preview repaint.
     *
     * <p>This is used for geometry, palette, configuration and session-list changes. Content
     * updates use the much narrower {@code onSessionTextChanged} path instead. Each card still
     * owns its own request, throttle and raster job; this only marks the state that changed.</p>
     */
    public void scheduleAll() {
        final SessionOverviewGridView grid = mHost.grid();
        if (!mHost.isShowing() || mHost.isActivityStopped() || grid == null) {
            return;
        }
        for (SessionOverviewCardView.Card card : mHost.cards()) {
            card.render.previewDirty = true;
        }
        requestVisible();
    }

    /** Ask every dirty card that intersects the viewport to schedule its own raster. */
    public void requestVisible() {
        final SessionOverviewGridView grid = mHost.grid();
        final ScrollView scrollView = mHost.scrollView();
        final boolean hostReady = mHost.isShowing() && !mHost.isActivityStopped();
        final boolean gridReady = grid != null && scrollView != null;
        final boolean sizeReady = mHost.cardWidth() > 0 && mHost.cardHeight() > 0;
        if (!hostReady || !gridReady || !sizeReady) {
            return;
        }
        // A layout/scroll can land in the tap-to-flight gap. Do not swap a thumbnail under the
        // closing flight; the next output or the post-flight schedule picks it up.
        if (mHost.isPreviewBlocked()) {
            return;
        }
        final List<SessionOverviewCardView.Card> cards = mHost.cards();
        final int count = Math.min(cards.size(), grid.getChildCount());
        if (count == 0) {
            return;
        }
        final int scrollY = scrollView.getScrollY();
        final int viewportHeight = scrollView.getHeight();
        grid.getVisibleChildRange(scrollY, viewportHeight, mVisibleChildRange);
        final int first = Math.min(count, mVisibleChildRange[0]);
        final int end = Math.min(count, mVisibleChildRange[1]);
        for (int i = first; i < end; i++) {
            request(cards.get(i));
        }
    }

    /**
     * Schedule one card's next preview. This is the only entry point that submits preview work;
     * it never touches another card.
     */
    public void request(@NonNull SessionOverviewCardView.Card card) {
        final SessionOverviewGridView grid = mHost.grid();
        if (!isHostReady(grid) || !isCardEligible(card)) {
            return;
        }
        if (card.render.previewInFlight) {
            card.render.previewPending = true;
            return;
        }
        if (!isVisibleNow(card, grid, mHost.scrollView())) {
            return;
        }

        final TerminalEmulator emulator = card.model.session.getEmulator();
        if (emulator == null) {
            clearPreview(card);
            return;
        }
        submitPreview(card, emulator);
    }

    private boolean isHostReady(SessionOverviewGridView grid) {
        return mHost.isShowing() && !mHost.isActivityStopped() && grid != null;
    }

    private boolean isCardEligible(SessionOverviewCardView.Card card) {
        return card.render.previewDirty
            && mHost.cards().contains(card)
            && !card.render.closing
            && card != mHost.addTabFlightCard()
            && !mHost.isPreviewBlocked();
    }

    private void clearPreview(SessionOverviewCardView.Card card) {
        card.views.preview.setImageDrawable(null);
        releaseBuffers(card);
        card.render.previewDirty = false;
    }

    private void submitPreview(SessionOverviewCardView.Card card, TerminalEmulator emulator) {
        final long now = SystemClock.uptimeMillis();
        final long delay = SessionOverviewPreviewThrottle.remainingDelayMs(
                card.render.previewLastSubmitMs, now, mHost.previewIntervalMs());
        if (delay > 0L) {
            postRetry(card, delay);
            return;
        }

        final int textSizeDp = mHost.previewTextSizeDp();
        final float density = mHost.previewDensity();
        final Typeface typeface = mHost.previewTypeface();
        final boolean stretch = mHost.stretchGlyphGridEnabled();
        if (!resolvePreviewBitmapSize(card, emulator, stretch)) {
            return;
        }
        final int bitmapWidth = mPreviewSize[0];
        final int bitmapHeight = mPreviewSize[1];

        final int backgroundTransparency = mHost.backgroundTransparency();
        // Keep 8-bit channels: RGB_565 turns neutral greys green. See
        // TerminalPreviewRenderer.BITMAP_CONFIG.
        final Bitmap target = obtainBack(card, bitmapWidth, bitmapHeight,
                TerminalPreviewRenderer.BITMAP_CONFIG);
        if (target == null) {
            return;
        }

        final int topRow = mHost.scrollTopRow(card.model.session);
        final TerminalRenderSnapshot snapshot =
                TerminalFrameSource.captureSnapshotOrNull(emulator, topRow);
        if (snapshot == null) {
            // The emulator may have been resized between the size read and the copy. The next
            // output/layout callback will request again.
            return;
        }

        final ScreenSnapshot imageSnapshot = emulator.getPublishedSnapshot();
        final KittyImageFrame images = imageCacheFor(card.model.session)
            .snapshotFrame(imageSnapshot, Math.max(bitmapWidth, bitmapHeight));

        card.render.previewDirty = false;
        card.render.previewPending = false;
        card.render.previewInFlight = true;
        card.render.pendingGridColumns = snapshot.getColumns();
        card.render.pendingGridRows = snapshot.getRows();
        card.render.previewLastSubmitMs = now;
        final int generation = ++card.render.previewGeneration;
        final boolean submitted = mRasterizer.submitPreview(snapshot, target, textSizeDp, density,
                typeface, backgroundTransparency, stretch, images, generation,
                completedGeneration -> onRendered(card, target, completedGeneration));
        if (!submitted) {
            // Release the in-flight flag so a later request is not blocked forever; keep the
            // dirty flag so the next pass retries instead of showing an unrendered buffer.
            card.render.previewInFlight = false;
            card.render.previewDirty = true;
            ++card.render.previewGeneration;
        }
    }

    /**
     * Bitmap width for one card preview.
     *
     * <p>Option off keeps the historical natural-metric bitmap, which the centred ImageView
     * draws at 1:1. Option on paints into the actual card rectangle so the preview can fill both
     * axes. The preview view is preferred over the cached card size because a layout pass can
     * have measured the card before the controller's listener runs.</p>
     */
    @Nullable
    private GridRaster naturalPreviewRaster(boolean stretch, @Nullable TerminalEmulator emulator) {
        if (stretch || emulator == null) {
            return null;
        }
        return mHost.gridRaster();
    }

    private int previewBitmapWidth(@NonNull SessionOverviewCardView.Card card,
                                   @Nullable TerminalEmulator emulator, boolean stretch) {
        final GridRaster raster = naturalPreviewRaster(stretch, emulator);
        if (raster != null) {
            return raster.widthFor(emulator.mColumns);
        }
        final int viewWidth = card.views.preview.getWidth();
        return viewWidth > 0 ? viewWidth : mHost.cardWidth();
    }

    /** Height counterpart of {@link #previewBitmapWidth}. */
    private int previewBitmapHeight(@NonNull SessionOverviewCardView.Card card,
                                    @Nullable TerminalEmulator emulator, boolean stretch) {
        final GridRaster raster = naturalPreviewRaster(stretch, emulator);
        if (raster != null) {
            return raster.heightFor(emulator.mRows);
        }
        final int viewHeight = card.views.preview.getHeight();
        return viewHeight > 0 ? viewHeight : mHost.cardHeight();
    }

    /**
     * Resolve both bitmap axes into {@link #mPreviewSize}. Returns false when either axis is
     * non-positive, which means the card has not been laid out yet.
     */
    private boolean resolvePreviewBitmapSize(@NonNull SessionOverviewCardView.Card card,
                                             @Nullable TerminalEmulator emulator,
                                             boolean stretch) {
        final int width = previewBitmapWidth(card, emulator, stretch);
        final int height = previewBitmapHeight(card, emulator, stretch);
        mPreviewSize[0] = width;
        mPreviewSize[1] = height;
        return width > 0 && height > 0;
    }

    /**
     * Render one card synchronously. The opening/closing flight and the add-button morph need
     * the pixels before the next animation frame, so they cannot wait for the throttled queue.
     */
    public boolean renderNow(@NonNull SessionOverviewCardView.Card card, int textSizeDp,
                      @NonNull Typeface typeface) {
        final TerminalEmulator emulator = card.model.session.getEmulator();
        if (emulator == null) {
            clearPreview(card);
            return false;
        }

        // Option off: the raster fixes the natural bitmap rectangle and the centred ImageView
        // draws it at 1:1, never stretching it to the card edges. Option on: the bitmap is the
        // card rectangle and the renderer applies the same independent-axis grid mapping as the
        // live terminal. Neither path uses width-derived textScaleX or fractional glyph sizes,
        // which is what produced hairline gaps between neighbouring cells.
        final boolean stretch = mHost.stretchGlyphGridEnabled();
        if (!resolvePreviewBitmapSize(card, emulator, stretch)) {
            return false;
        }
        final int bitmapWidth = mPreviewSize[0];
        final int bitmapHeight = mPreviewSize[1];

        final int backgroundTransparency = mHost.backgroundTransparency();
        // Same 8-bit format as the async path: RGB_565 gives light greys a green cast.
        final Bitmap.Config bitmapConfig = TerminalPreviewRenderer.BITMAP_CONFIG;
        final Bitmap oldBitmap = card.render.bitmap;
        if (needsNewBitmap(oldBitmap, bitmapWidth, bitmapHeight, bitmapConfig)) {
            card.render.bitmap = Bitmap.createBitmap(bitmapWidth, bitmapHeight, bitmapConfig);
        }
        final boolean newBitmap = oldBitmap != card.render.bitmap;

        final int topRow = mHost.scrollTopRow(card.model.session);
        final ScreenSnapshot imageSnapshot = emulator.getPublishedSnapshot();
        final KittyImageFrame images = imageCacheFor(card.model.session)
            .snapshotFrame(imageSnapshot, Math.max(bitmapWidth, bitmapHeight));
        // Off: one uniform scale into the exact natural grid bitmap, which the centred
        // ImageView draws at 1:1. On: the same independent-axis visual mapping as the live
        // stretched terminal, into the card rectangle. Neither path changes the pty grid.
        TerminalPreviewRenderer.renderDpPreview(emulator, card.render.bitmap, textSizeDp,
                mHost.previewDensity(), typeface, topRow, backgroundTransparency, stretch, images);
        card.render.previewGridColumns = emulator.getColumns();
        card.render.previewGridRows = emulator.getRows();
        // Keep the old preview visible until the replacement has been fully rendered. Clearing
        // the ImageView first would expose a blank card for a frame whenever the grid aspect
        // changes, for example after closing the active session.
        // setImageBitmap() creates a new BitmapDrawable even for the same Bitmap, so only do it
        // when the bitmap object actually changed. Most repaints reuse the bitmap and only need
        // an invalidation.
        attachBitmap(card, newBitmap);
        if (newBitmap && oldBitmap != null) {
            recycle(oldBitmap);
        }
        card.render.previewDirty = false;
        return true;
    }

    private static void attachBitmap(SessionOverviewCardView.Card card, boolean newBitmap) {
        // Keep the old preview visible until the replacement has been fully rendered. Clearing
        // the ImageView first would expose a blank card for a frame whenever the grid aspect
        // changes, for example after closing the active session.
        // setImageBitmap() creates a new BitmapDrawable even for the same Bitmap, so only do it
        // when the bitmap object actually changed. Most repaints reuse the bitmap and only need
        // an invalidation.
        if (!card.render.bitmapAttached || newBitmap) {
            card.views.preview.setImageBitmap(card.render.bitmap);
            card.render.bitmapAttached = true;
        } else {
            card.views.preview.invalidate();
        }
    }

    private static boolean needsNewBitmap(@Nullable Bitmap oldBitmap, int width, int height,
                                          Bitmap.Config config) {
        if (oldBitmap == null) {
            return true;
        }
        if (oldBitmap.getWidth() != width || oldBitmap.getHeight() != height) {
            return true;
        }
        return oldBitmap.getConfig() != config;
    }

    /** Mark a stale bitmap dirty after a layout pass; the throttle agent reuses this flag. */
    public void markResizedDirty() {
        final boolean stretch = mHost.stretchGlyphGridEnabled();
        for (SessionOverviewCardView.Card card : mHost.cards()) {
            final Bitmap bitmap = card.render.bitmap;
            final TerminalEmulator emulator = card.model.session.getEmulator();
            // Off: the bitmap is the exact natural-metric grid, not the view rectangle. A
            // smaller session is centred in its card by the ImageView, so comparing it to the
            // view size would mark every such card dirty on every pass. On: the bitmap is the
            // card rectangle, so both axes have to match the current view.
            if (!resolvePreviewBitmapSize(card, emulator, stretch)) {
                continue;
            }
            final int width = mPreviewSize[0];
            final int height = mPreviewSize[1];
            final boolean sizeMismatch = bitmap == null
                    || bitmap.getWidth() != width || bitmap.getHeight() != height;
            final boolean gridMismatch = emulator != null
                    && (card.render.previewGridColumns != emulator.getColumns()
                        || card.render.previewGridRows != emulator.getRows());
            if (sizeMismatch || gridMismatch) {
                card.render.previewDirty = true;
            }
            // A centered ImageView draws an oversized stale bitmap cropped to its centre, which
            // reads as a small part of the terminal stretched over the card. Hide that stale
            // surface until the correctly sized preview lands; a legacy bitmap that still fits
            // the card stays visible to avoid a blank flash on unrelated changes.
            if (stretch && sizeMismatch && card.render.bitmapAttached) {
                card.views.preview.setImageDrawable(null);
                card.render.bitmapAttached = false;
            }
        }
    }

    private void onRendered(@NonNull SessionOverviewCardView.Card card, @NonNull Bitmap target,
                            int generation) {
        if (!mHost.cards().contains(card) || card.render.previewGeneration != generation) {
            discardRendered(card, target);
            return;
        }

        // The ghost still holds the old front bitmap. Recycle the finished back buffer and
        // keep the card untouched until the morph has landed.
        if (card == mHost.addTabFlightCard()) {
            discardRendered(card, target);
            return;
        }

        // A layout or grid change while the raster was running makes this result stale. Never
        // attach it over the card (its dimensions and the emulator grid it painted must still
        // match); keep the old front and schedule a fresh render instead.
        final TerminalEmulator emulator = card.model.session.getEmulator();
        final boolean current = isRenderedPreviewCurrent(card, target, emulator);
        if (!current) {
            card.render.previewDirty = true;
            discardRendered(card, target);
            if (card.render.previewPending) {
                card.render.previewPending = false;
            }
            request(card);
            return;
        }

        final Bitmap oldFront = card.render.bitmap;
        card.render.bitmap = target;
        card.render.previewGridColumns = card.render.pendingGridColumns;
        card.render.previewGridRows = card.render.pendingGridRows;
        card.render.previewBack = card.render.previewSpare;
        card.render.previewSpare = oldFront;
        card.render.previewInFlight = false;
        attachBitmap(card, oldFront != target);
        if (card.render.previewPending || card.render.previewDirty) {
            card.render.previewPending = false;
            request(card);
        }
    }

    private boolean isRenderedPreviewCurrent(@NonNull SessionOverviewCardView.Card card,
                                             @NonNull Bitmap target,
                                             @Nullable TerminalEmulator emulator) {
        if (emulator == null) {
            return false;
        }
        if (card.render.pendingGridColumns != emulator.getColumns()
                || card.render.pendingGridRows != emulator.getRows()) {
            return false;
        }
        if (!resolvePreviewBitmapSize(card, emulator,
                mHost.stretchGlyphGridEnabled())) {
            return false;
        }
        return target.getWidth() == mPreviewSize[0] && target.getHeight() == mPreviewSize[1];
    }

    private static void discardRendered(@NonNull SessionOverviewCardView.Card card,
                                        @NonNull Bitmap target) {
        card.render.previewInFlight = false;
        if (card.render.previewBack == target) {
            card.render.previewBack = null;
        }
        recycle(target);
    }

    /** A scroll asks only the visible dirty cards to schedule their own raster. */
    public void onScrolled() {
        if (!mHost.isShowing() || mHost.isActivityStopped() || mHost.grid() == null) {
            return;
        }
        requestVisible();
    }

    private static boolean isVisibleNow(@NonNull SessionOverviewCardView.Card card,
                                        @Nullable SessionOverviewGridView grid,
                                        @Nullable ScrollView scrollView) {
        if (grid == null || scrollView == null) {
            return false;
        }
        return isVisible(card, grid, scrollView.getScrollY(), scrollView.getHeight(),
                grid.getTop());
    }

    /**
     * Whether a card intersects the actual overview viewport.
     *
     * <p>A card without bounds has not been through the current layout pass yet. It is skipped
     * here; the grid's layout-change listener issues another request as soon as the pass assigns
     * real bounds.</p>
     */
    private static boolean isVisible(@NonNull SessionOverviewCardView.Card card,
                                     @Nullable SessionOverviewGridView grid,
                                     int scrollY, int viewportHeight, int gridTop) {
        if (grid == null) {
            return true;
        }
        if (card.views.root.getWidth() <= 0 || card.views.root.getHeight() <= 0) {
            return false;
        }
        return SessionOverviewPreviewThrottle.isVisible(
                gridTop + card.views.root.getTop(), gridTop + card.views.root.getBottom(),
                scrollY, viewportHeight);
    }

    /**
     * Post one throttled retry for a card. At most one retry is pending per card, and the
     * Runnable is kept on the card so output bursts do not allocate a new lambda every pass.
     */
    private void postRetry(@NonNull SessionOverviewCardView.Card card, long delayMs) {
        final SessionOverviewGridView grid = mHost.grid();
        if (card.render.previewRetryPosted || grid == null) {
            return;
        }
        card.render.previewRetryPosted = true;
        if (card.render.previewRetryRunnable == null) {
            card.render.previewRetryRunnable = () -> {
                card.render.previewRetryPosted = false;
                if (mHost.cards().contains(card)) {
                    request(card);
                }
            };
        }
        grid.postDelayed(card.render.previewRetryRunnable, delayMs);
    }

    /** Cancel one card's pending throttle retry; the Runnable is kept for reuse. */
    public void cancelRetry(@NonNull SessionOverviewCardView.Card card) {
        card.render.previewRetryPosted = false;
        final SessionOverviewGridView grid = mHost.grid();
        if (grid != null && card.render.previewRetryRunnable != null) {
            grid.removeCallbacks(card.render.previewRetryRunnable);
        }
    }

    /**
     * Release the scheduler state owned by one card. Stops observing the card's session only when
     * no other live card still displays that session.
     */
    public void releaseCard(@NonNull SessionOverviewCardView.Card card) {
        cancelRetry(card);
        final TerminalSession session = card.model.session;
        for (SessionOverviewCardView.Card other : mHost.cards()) {
            if (other != card && other.model.session == session) {
                return;
            }
        }
        stopObservingSession(session);
    }

    public void cancelAllRetries(@NonNull List<SessionOverviewCardView.Card> cards) {
        for (SessionOverviewCardView.Card card : cards) {
            cancelRetry(card);
        }
        stopObservingAllSessions();
    }

    /** Detach every image-cache decode listener owned by this scheduler. */
    public void stopObservingAllSessions() {
        if (mImageListeners.isEmpty()) {
            return;
        }
        for (Map.Entry<TerminalSession, Runnable> entry : mImageListeners.entrySet()) {
            TerminalImageCache.forSession(entry.getKey()).removeListener(entry.getValue());
        }
        mImageListeners.clear();
    }

    /**
     * Session-scoped image cache shared with the live terminal. Since decoded thumbnails arrive
     * asynchronously, the card is marked dirty when one lands so the next request draws it.
     */
    @NonNull
    private TerminalImageCache imageCacheFor(@NonNull TerminalSession session) {
        final TerminalImageCache cache = TerminalImageCache.forSession(session);
        if (mImageListeners.get(session) == null) {
            final Runnable listener = () -> onSessionImagesDecoded(session);
            mImageListeners.put(session, listener);
            cache.addListener(listener);
        }
        return cache;
    }

    private void onSessionImagesDecoded(@NonNull TerminalSession session) {
        for (SessionOverviewCardView.Card card : mHost.cards()) {
            if (card.model.session == session) {
                card.render.previewDirty = true;
                request(card);
            }
        }
    }

    private void stopObservingSession(@NonNull TerminalSession session) {
        final Runnable listener = mImageListeners.remove(session);
        if (listener != null) {
            TerminalImageCache.forSession(session).removeListener(listener);
        }
    }

    /** Select the offscreen buffer for the next render. It is never the bitmap on screen. */
    @Nullable
    private static Bitmap obtainBack(@NonNull SessionOverviewCardView.Card card, int width, int height,
                                     @NonNull Bitmap.Config config) {
        final Bitmap back = card.render.previewBack;
        if (back != null && !back.isRecycled()
                && back.getWidth() == width && back.getHeight() == height
                && back.getConfig() == config) {
            return back;
        }
        if (back != null && !back.isRecycled()) {
            recycle(back);
        }
        try {
            final Bitmap allocated = Bitmap.createBitmap(width, height, config);
            card.render.previewBack = allocated;
            return allocated;
        } catch (OutOfMemoryError ignored) {
            card.render.previewBack = null;
            return null;
        }
    }

    /** Drop every buffer a card owns, keeping the in-flight back buffer for its completion. */
    public static void releaseBuffers(@NonNull SessionOverviewCardView.Card card) {
        final Bitmap front = card.render.bitmap;
        final Bitmap back = card.render.previewBack;
        final Bitmap spare = card.render.previewSpare;
        card.render.bitmap = null;
        card.render.bitmapAttached = false;
        card.render.previewBack = null;
        card.render.previewSpare = null;
        card.render.previewGridColumns = -1;
        card.render.previewGridRows = -1;
        card.render.pendingGridColumns = -1;
        card.render.pendingGridRows = -1;
        // An in-flight raster owns `back` until its completion runs on the main thread. The
        // generation bump makes that completion discard it and recycle it safely.
        recycle(front);
        if (spare != front) {
            recycle(spare);
        }
        if (!card.render.previewInFlight && back != front && back != spare) {
            recycle(back);
        }
        card.render.previewInFlight = false;
        card.render.previewPending = false;
    }

    private static void recycle(@Nullable Bitmap bitmap) {
        if (bitmap != null && !bitmap.isRecycled()) {
            bitmap.recycle();
        }
    }

}
