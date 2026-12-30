package com.termux.view;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.RectF;

import androidx.annotation.Nullable;

import com.termux.terminal.TerminalSession;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * S4 minimal CanvasScene replayer.
 *
 * <p>Reads the versioned display list directly from a native-endian direct {@link ByteBuffer}
 * without JNI and replays it through {@link Canvas#drawRect} and
 * {@link Canvas#drawBitmap(Bitmap, Rect, RectF, Paint)}. All paints, rects, parser state and
 * bitmap caches are reused across frames; only the cold path creates atlas/Kitty bitmaps and
 * copies their immutable pixels from native.</p>
 */
final class CanvasSceneRenderer {

    /** Cold-path bitmap source for one scene namespace (live presenter or preview context). */
    interface SceneBitmapSource {
        long bitmapInfo(int kind, long id, int generation);

        long copyBitmap(int kind, long id, int generation, ByteBuffer dst);
    }

    private static final class SessionBitmapSource implements SceneBitmapSource {
        final TerminalSession owner;

        SessionBitmapSource(TerminalSession owner) {
            this.owner = owner;
        }

        @Override
        public long bitmapInfo(int kind, long id, int generation) {
            return owner.sceneBitmapInfo(kind, id, generation);
        }

        @Override
        public long copyBitmap(int kind, long id, int generation, ByteBuffer dst) {
            return owner.sceneCopyBitmap(kind, id, generation, dst);
        }
    }

    private SessionBitmapSource mLiveSource;

    private static final int SCENE_MAGIC = 0x53435854;
    private static final int SCENE_VERSION = 3;
    private static final int HEADER_SIZE = 104;
    private static final int FILL_SIZE = 24;
    private static final int GLYPH_SIZE = 44;
    private static final int IMAGE_SIZE = 48;
    private static final int CLIP_SIZE = 16;
    private static final int TILE_SIZE = 32;

    private static final int FLAG_FULL = 1;
    private static final int FLAG_HAS_CLIP = 2;
    private static final int FLAG_HAS_IMAGES = 4;
    private static final int FLAG_HAS_TILES = 8;
    private static final int VALID_FLAGS =
        FLAG_FULL | FLAG_HAS_CLIP | FLAG_HAS_IMAGES | FLAG_HAS_TILES;

    private static final int FILL_LAYER_BASE = 0;
    private static final int FILL_LAYER_CELL = 1;
    private static final int FILL_LAYER_CURSOR = 2;
    private static final int FILL_LAYER_DECO = 3;

    private static final int GLYPH_FLAG_COLOR = 1;

    private static final int BITMAP_KIND_ATLAS = 0;
    private static final int BITMAP_KIND_IMAGE = 1;
    private static final int BITMAP_KIND_TILE = 2;

    private static final int MAX_ATLAS_PAGES = 128;
    private static final int ATLAS_PAGE_BYTES = 256 * 256 * 4;
    private static final int MAX_IMAGE_CACHE = 32;
    private static final int MAX_TILE_CACHE = 256;
    private static final int TILE_TABLE_SIZE = MAX_TILE_CACHE * 2;
    private static final int FILTER_CACHE_SIZE = 1024;
    private static final int MAX_SANE_COUNT = 2_000_000;

    private final Paint mFillPaint = new Paint();
    private final Paint mBaseFillPaint = new Paint();
    private final Paint mGlyphPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint mImagePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint mTilePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Rect mSrcRect = new Rect();
    private final RectF mDstRect = new RectF();
    private final Rect mClipBounds = new Rect();
    private boolean mHasCull;
    private float mCullLeft;
    private float mCullTop;
    private float mCullRight;
    private float mCullBottom;
    private boolean mFillPaintColorValid;
    private int mFillPaintColor;
    private boolean mBaseFillPaintColorValid;
    private int mBaseFillPaintColor;
    private boolean mGlyphFilterSet;
    private boolean mGlyphFilterIsColor;
    private int mGlyphFilterColor;

    private static final int FILTER_FULL_PROBE_LIMIT = 32;
    private final int[] mFilterKeys = new int[FILTER_CACHE_SIZE];
    private final boolean[] mFilterUsed = new boolean[FILTER_CACHE_SIZE];
    private final PorterDuffColorFilter[] mFilterValues =
        new PorterDuffColorFilter[FILTER_CACHE_SIZE];
    private int mFilterCount;

    private final Bitmap[] mAtlasBitmaps = new Bitmap[MAX_ATLAS_PAGES + 1];
    private final int[] mAtlasGenerations = new int[MAX_ATLAS_PAGES + 1];
    private final int[] mFramePageMaxGeneration = new int[MAX_ATLAS_PAGES + 1];
    private final int[] mFrameUsedPages = new int[MAX_ATLAS_PAGES + 1];
    private final int[] mFrameUsedPageGenerations = new int[MAX_ATLAS_PAGES + 1];
    private final boolean[] mFramePageUsed = new boolean[MAX_ATLAS_PAGES + 1];

    private final long[] mImageKeys = new long[MAX_IMAGE_CACHE];
    private final Bitmap[] mImageBitmaps = new Bitmap[MAX_IMAGE_CACHE];
    private final boolean[] mImageUsed = new boolean[MAX_IMAGE_CACHE];
    private final int[] mImageUseStamp = new int[MAX_IMAGE_CACHE];
    private final long[] mFrameImageKeys = new long[MAX_IMAGE_CACHE + 1];
    private int mImageCount;
    private int mImageClock;

    private final long[] mTileKeys = new long[MAX_TILE_CACHE];
    private final Bitmap[] mTileBitmaps = new Bitmap[MAX_TILE_CACHE];
    private final boolean[] mTileUsed = new boolean[MAX_TILE_CACHE];
    private final int[] mTileUseStamp = new int[MAX_TILE_CACHE];
    /** Open-addressed key -> tile slot + 1 index so draw lookups stay O(1) per tile. */
    private final int[] mTileTable = new int[TILE_TABLE_SIZE];
    private final long[] mFrameTileKeys = new long[MAX_TILE_CACHE + 1];
    private int mTileCount;
    private int mTileClock;

    @Nullable
    private ByteBuffer mScratch;
    @Nullable
    private byte[] mPremultiplyScratch;
    private boolean mColdLoadDeferred;
    /** Valid scene slot rejected only because it lags the expected layout/font/config/viewport. */
    private boolean mStaleScene;
    private int mLastFillCount;
    private int mLastGlyphCount;
    private int mLastImageCount;
    private int mLastClipCount;
    private int mLastTileCount;
    /** Live TerminalView retains a copy of the last fully rendered scene as a no-blank fallback. */
    private boolean mRetainLastScene;
    private ByteBuffer mLastGoodScene;
    private boolean mLastGoodSceneAvailable;
    private int mLastGoodFillCount;
    private int mLastGoodGlyphCount;
    private int mLastGoodImageCount;
    private int mLastGoodClipCount;
    private int mLastGoodTileCount;
    private int mLastGoodFillsOffset;
    private int mLastGoodGlyphsOffset;
    private int mLastGoodImagesOffset;
    private int mLastGoodClipsOffset;
    private int mLastGoodTilesOffset;
    private boolean mLastGoodHasClip;
    private float mLastGoodClipLeft;
    private float mLastGoodClipTop;
    private float mLastGoodClipRight;
    private float mLastGoodClipBottom;

    CanvasSceneRenderer() {
        mBaseFillPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC));
        mFillPaint.setStyle(Paint.Style.FILL);
        mBaseFillPaint.setStyle(Paint.Style.FILL);
    }

    void setRetainLastScene(boolean retain) {
        mRetainLastScene = retain;
        if (!retain) {
            mLastGoodScene = null;
            mLastGoodSceneAvailable = false;
        }
    }

    /** Drop session-scoped bitmap references when this view binds another session. */
    void clearCaches() {
        mColdLoadDeferred = false;
        mStaleScene = false;
        mLastGoodScene = null;
        mLastGoodSceneAvailable = false;
        for (int i = 0; i <= MAX_ATLAS_PAGES; i++) {
            mAtlasBitmaps[i] = null;
            mAtlasGenerations[i] = 0;
        }
        for (int i = 0; i < MAX_IMAGE_CACHE; i++) {
            mImageKeys[i] = 0L;
            mImageBitmaps[i] = null;
            mImageUsed[i] = false;
            mImageUseStamp[i] = 0;
        }
        mImageCount = 0;
        mImageClock = 0;
        for (int i = 0; i < MAX_TILE_CACHE; i++) {
            mTileKeys[i] = 0L;
            mTileBitmaps[i] = null;
            mTileUsed[i] = false;
            mTileUseStamp[i] = 0;
        }
        java.util.Arrays.fill(mTileTable, 0);
        mTileCount = 0;
        mTileClock = 0;
    }

    /**
     * Validate and replay one scene. Returns false before touching the canvas when the header is
     * malformed or belongs to another layout/font/config generation, so the caller can draw a
     * placeholder and request a fresh scene without using a second renderer.
     */
    boolean render(
        Canvas canvas,
        ByteBuffer buffer,
        int expectedWidth,
        int expectedHeight,
        long expectedLayoutGeneration,
        long expectedFontRevision,
        long expectedConfigGeneration,
        long expectedStateRevision,
        int expectedViewportTopRow,
        TerminalSession liveSession,
        float contentTranslateY
    ) {
        if (liveSession == null) {
            return false;
        }
        if (mLiveSource == null || mLiveSource.owner != liveSession) {
            mLiveSource = new SessionBitmapSource(liveSession);
        }
        return render(canvas, buffer, expectedWidth, expectedHeight,
            expectedLayoutGeneration, expectedFontRevision, expectedConfigGeneration,
            expectedStateRevision, expectedViewportTopRow, mLiveSource, contentTranslateY);
    }

    /** Replay a scene using an explicit cold-path bitmap source (live or preview). */
    boolean render(
        Canvas canvas,
        ByteBuffer buffer,
        int expectedWidth,
        int expectedHeight,
        long expectedLayoutGeneration,
        long expectedFontRevision,
        long expectedConfigGeneration,
        long expectedStateRevision,
        int expectedViewportTopRow,
        SceneBitmapSource source,
        float contentTranslateY
    ) {
        mColdLoadDeferred = false;
        mStaleScene = false;
        if (canvas == null || buffer == null || source == null) {
            return false;
        }
        if (buffer.capacity() < HEADER_SIZE) {
            return false;
        }
        if (buffer.order() != ByteOrder.nativeOrder()) {
            buffer.order(ByteOrder.nativeOrder());
        }
        if (buffer.getInt(0) != SCENE_MAGIC) {
            return false;
        }
        if ((buffer.getShort(4) & 0xFFFF) != SCENE_VERSION) {
            return false;
        }
        final int flags = buffer.getShort(6) & 0xFFFF;
        if ((flags & FLAG_FULL) == 0 || (flags & ~VALID_FLAGS) != 0) {
            return false;
        }
        final int width = buffer.getInt(24);
        final int height = buffer.getInt(28);
        if (width <= 0 || height <= 0) {
            return false;
        }
        if (width != expectedWidth || height != expectedHeight) {
            // The layout for this viewport changed and its replacement scene is still being built.
            mStaleScene = true;
            return false;
        }
        final int fillCount = buffer.getInt(32);
        final int glyphCount = buffer.getInt(36);
        final int imageCount = buffer.getInt(40);
        final int clipCount = buffer.getInt(44);
        final int tileCount = buffer.getInt(84);
        final int damageLeft = buffer.getInt(88);
        final int damageTop = buffer.getInt(92);
        final int damageRight = buffer.getInt(96);
        final int damageBottom = buffer.getInt(100);
        if (!validCount(fillCount) || !validCount(glyphCount)
                || !validCount(imageCount) || !validCount(clipCount)
                || !validCount(tileCount)) {
            return false;
        }
        if (damageLeft < 0 || damageTop < 0 || damageRight < damageLeft
                || damageBottom < damageTop || damageRight > width || damageBottom > height) {
            return false;
        }
        if (((flags & FLAG_HAS_IMAGES) != 0) != (imageCount > 0)
                || ((flags & FLAG_HAS_CLIP) != 0) != (clipCount > 0)
                || ((flags & FLAG_HAS_TILES) != 0) != (tileCount > 0)) {
            return false;
        }
        if (buffer.getLong(48) != expectedLayoutGeneration
                || buffer.getLong(56) != expectedFontRevision
                || buffer.getLong(64) != expectedConfigGeneration
                || (expectedStateRevision >= 0L
                    && buffer.getLong(72) != expectedStateRevision)
                || buffer.getInt(80) != expectedViewportTopRow) {
            // A structurally valid scene for an older publication; keep the previous frame
            // visible until the matching scene arrives instead of clearing to background.
            mStaleScene = true;
            return false;
        }
        final long totalBytes = HEADER_SIZE
            + (long) fillCount * FILL_SIZE
            + (long) glyphCount * GLYPH_SIZE
            + (long) imageCount * IMAGE_SIZE
            + (long) clipCount * CLIP_SIZE
            + (long) tileCount * TILE_SIZE;
        if (totalBytes > buffer.capacity()) {
            return false;
        }
        final int fillsOffset = HEADER_SIZE;
        final int glyphsOffset = fillsOffset + fillCount * FILL_SIZE;
        final int imagesOffset = glyphsOffset + glyphCount * GLYPH_SIZE;
        final int clipsOffset = imagesOffset + imageCount * IMAGE_SIZE;
        final int tilesOffset = clipsOffset + clipCount * CLIP_SIZE;
        if (!validateGeometry(buffer, fillsOffset, fillCount, glyphsOffset, glyphCount,
                imagesOffset, imageCount, clipsOffset, clipCount, tilesOffset, tileCount)) {
            return false;
        }
        final boolean hasClip = clipCount > 0 && (flags & FLAG_HAS_CLIP) != 0;
        float clipLeft = 0f;
        float clipTop = 0f;
        float clipRight = 0f;
        float clipBottom = 0f;
        boolean clipVisible = true;
        if (clipCount > 0) {
            // The content clip is in scene coordinates and is installed after the over-drag
            // translation, so it must neither be pre-clamped to the view nor include that
            // translation; Canvas clips the translated result to the view itself.
            for (int i = 0; i < clipCount; i++) {
                final int offset = clipsOffset + i * CLIP_SIZE;
                final float x = buffer.getFloat(offset);
                final float y = buffer.getFloat(offset + 4);
                final float w = buffer.getFloat(offset + 8);
                final float h = buffer.getFloat(offset + 12);
                if (!(w > 0f) || !(h > 0f)) {
                    clipVisible = false;
                    break;
                }
                if (i == 0) {
                    clipLeft = x;
                    clipTop = y;
                    clipRight = x + w;
                    clipBottom = y + h;
                } else {
                    if (x > clipLeft) clipLeft = x;
                    if (y > clipTop) clipTop = y;
                    if (x + w < clipRight) clipRight = x + w;
                    if (y + h < clipBottom) clipBottom = y + h;
                }
            }
            if (clipVisible && (!(clipRight > clipLeft) || !(clipBottom > clipTop))) {
                clipVisible = false;
            }
        }
        mLastFillCount = fillCount;
        mLastGlyphCount = glyphCount;
        mLastImageCount = imageCount;
        mLastClipCount = clipCount;
        mLastTileCount = tileCount;
        if (!clipVisible) {
            // The content clip is empty, but a full scene still owns the frame background:
            // leaving the canvas untouched would keep pixels from the previous frame.
            drawFillLayer(canvas, buffer, fillsOffset, fillCount, FILL_LAYER_BASE, true);
            return true;
        }

        // Cull scene ops against the view clip (passed in scene coordinates by undoing the
        // over-drag translation) so a cursor-blink or scrollbar damage rect does not replay
        // thousands of off-screen quads. The base fill always runs, and a fully clipped frame
        // skips cold atlas/image loads as well.
        mHasCull = canvas.getClipBounds(mClipBounds);
        if (mHasCull) {
            mCullLeft = mClipBounds.left;
            mCullRight = mClipBounds.right;
            mCullTop = mClipBounds.top - contentTranslateY;
            mCullBottom = mClipBounds.bottom - contentTranslateY;
            boolean cullEmpty = mCullLeft >= mCullRight || mCullTop >= mCullBottom;
            if (!cullEmpty && hasClip) {
                final float interLeft = Math.max(clipLeft, mCullLeft);
                final float interTop = Math.max(clipTop, mCullTop);
                final float interRight = Math.min(clipRight, mCullRight);
                final float interBottom = Math.min(clipBottom, mCullBottom);
                cullEmpty = interLeft >= interRight || interTop >= interBottom;
            }
            if (cullEmpty) {
                drawFillLayer(canvas, buffer, fillsOffset, fillCount, FILL_LAYER_BASE, true);
                return true;
            }
        }

        if (!prepareAtlasPages(buffer, glyphsOffset, glyphCount, source)
                || !prepareImageBitmaps(buffer, imagesOffset, imageCount, source)
                || !prepareTileBitmaps(buffer, tilesOffset, tileCount, source)) {
            return false;
        }

        drawScene(canvas, buffer, source,
            fillsOffset, fillCount, glyphsOffset, glyphCount, imagesOffset, imageCount,
            tilesOffset, tileCount,
            contentTranslateY, hasClip, clipLeft, clipTop, clipRight, clipBottom);
        final boolean fullClip = !mHasCull
            || (mClipBounds.left <= 0 && mClipBounds.top <= 0
                && mClipBounds.right >= expectedWidth && mClipBounds.bottom >= expectedHeight);
        if (mRetainLastScene && fullClip) {
            retainLastScene(buffer, totalBytes, fillsOffset, fillCount, glyphsOffset, glyphCount,
                imagesOffset, imageCount, clipsOffset, clipCount, tilesOffset, tileCount,
                hasClip, clipLeft, clipTop, clipRight, clipBottom);
        }
        return true;
    }

    private void retainLastScene(
        ByteBuffer buffer, long totalBytes,
        int fillsOffset, int fillCount,
        int glyphsOffset, int glyphCount,
        int imagesOffset, int imageCount,
        int clipsOffset, int clipCount,
        int tilesOffset, int tileCount,
        boolean hasClip, float clipLeft, float clipTop, float clipRight, float clipBottom
    ) {
        if (totalBytes <= 0L || totalBytes > Integer.MAX_VALUE) {
            return;
        }
        final int bytes = (int) totalBytes;
        if (mLastGoodScene == null || mLastGoodScene.capacity() < bytes) {
            mLastGoodScene = ByteBuffer.allocate(bytes);
        }
        final ByteBuffer dst = mLastGoodScene;
        dst.clear();
        dst.limit(bytes);
        final ByteBuffer src = buffer.duplicate();
        src.order(ByteOrder.nativeOrder());
        src.clear();
        src.limit(bytes);
        dst.put(src);
        dst.flip();
        mLastGoodFillCount = fillCount;
        mLastGoodGlyphCount = glyphCount;
        mLastGoodImageCount = imageCount;
        mLastGoodClipCount = clipCount;
        mLastGoodTileCount = tileCount;
        mLastGoodFillsOffset = fillsOffset;
        mLastGoodGlyphsOffset = glyphsOffset;
        mLastGoodImagesOffset = imagesOffset;
        mLastGoodClipsOffset = clipsOffset;
        mLastGoodTilesOffset = tilesOffset;
        mLastGoodHasClip = hasClip;
        mLastGoodClipLeft = clipLeft;
        mLastGoodClipTop = clipTop;
        mLastGoodClipRight = clipRight;
        mLastGoodClipBottom = clipBottom;
        mLastGoodSceneAvailable = true;
    }

    /**
     * Replay the last fully rendered scene. Used when a newer scene cannot be prepared (cold
     * bitmap load deferred while the scene thread is building, or a stale slot after resize), so
     * onDraw never records an empty display list and the previous frame stays on screen.
     */
    boolean drawLastScene(Canvas canvas, float contentTranslateY) {
        if (!mLastGoodSceneAvailable || mLastGoodScene == null || canvas == null) {
            return false;
        }
        mColdLoadDeferred = false;
        mStaleScene = false;
        mHasCull = canvas.getClipBounds(mClipBounds);
        if (mHasCull) {
            mCullLeft = mClipBounds.left;
            mCullRight = mClipBounds.right;
            mCullTop = mClipBounds.top - contentTranslateY;
            mCullBottom = mClipBounds.bottom - contentTranslateY;
        }
        drawScene(canvas, mLastGoodScene, null,
            mLastGoodFillsOffset, mLastGoodFillCount,
            mLastGoodGlyphsOffset, mLastGoodGlyphCount,
            mLastGoodImagesOffset, mLastGoodImageCount,
            mLastGoodTilesOffset, mLastGoodTileCount,
            contentTranslateY, mLastGoodHasClip,
            mLastGoodClipLeft, mLastGoodClipTop, mLastGoodClipRight, mLastGoodClipBottom);
        return true;
    }

    private static boolean validCount(int count) {
        return count >= 0 && count <= MAX_SANE_COUNT;
    }

    private static boolean isFinite(float value) {
        return (Float.floatToIntBits(value) & 0x7f800000) != 0x7f800000;
    }

    private static boolean validRectFloats(ByteBuffer buffer, int offset) {
        final float x = buffer.getFloat(offset);
        final float y = buffer.getFloat(offset + 4);
        final float w = buffer.getFloat(offset + 8);
        final float h = buffer.getFloat(offset + 12);
        return isFinite(x) && isFinite(y) && isFinite(w) && isFinite(h)
            && isFinite(x + w) && isFinite(y + h);
    }

    private static boolean validUvFloats(ByteBuffer buffer, int offset) {
        return isFinite(buffer.getFloat(offset))
            && isFinite(buffer.getFloat(offset + 4))
            && isFinite(buffer.getFloat(offset + 8))
            && isFinite(buffer.getFloat(offset + 12));
    }

    private static boolean validateGeometry(
        ByteBuffer buffer,
        int fillsOffset, int fillCount,
        int glyphsOffset, int glyphCount,
        int imagesOffset, int imageCount,
        int clipsOffset, int clipCount,
        int tilesOffset, int tileCount
    ) {
        for (int i = 0; i < fillCount; i++) {
            if (!validRectFloats(buffer, fillsOffset + i * FILL_SIZE)) {
                return false;
            }
        }
        for (int i = 0; i < glyphCount; i++) {
            final int offset = glyphsOffset + i * GLYPH_SIZE;
            if (!validRectFloats(buffer, offset) || !validUvFloats(buffer, offset + 16)) {
                return false;
            }
        }
        for (int i = 0; i < imageCount; i++) {
            final int offset = imagesOffset + i * IMAGE_SIZE;
            if (!validRectFloats(buffer, offset) || !validUvFloats(buffer, offset + 16)) {
                return false;
            }
        }
        for (int i = 0; i < clipCount; i++) {
            if (!validRectFloats(buffer, clipsOffset + i * CLIP_SIZE)) {
                return false;
            }
        }
        for (int i = 0; i < tileCount; i++) {
            final int offset = tilesOffset + i * TILE_SIZE;
            if (!validRectFloats(buffer, offset)) {
                return false;
            }
            if (buffer.getInt(offset + 16) == 0
                    || buffer.getInt(offset + 24) != 0
                    || buffer.getInt(offset + 28) != 0) {
                return false;
            }
        }
        return true;
    }

    private void drawScene(
        Canvas canvas,
        ByteBuffer buffer,
        SceneBitmapSource source,
        int fillsOffset,
        int fillCount,
        int glyphsOffset,
        int glyphCount,
        int imagesOffset,
        int imageCount,
        int tilesOffset,
        int tileCount,
        float contentTranslateY,
        boolean hasClip,
        float clipLeft,
        float clipTop,
        float clipRight,
        float clipBottom
    ) {
        // The base fill owns the whole view, including the letterbox, so it is never clipped or
        // translated, matching the full-frame background fill before the grid clip.
        drawFillLayer(canvas, buffer, fillsOffset, fillCount, FILL_LAYER_BASE, true);
        final boolean translated = contentTranslateY != 0f;
        final boolean saved = translated || hasClip;
        try {
            if (saved) {
                canvas.save();
            }
            if (translated) {
                canvas.translate(0f, contentTranslateY);
            }
            // Content clip = the full-frame grid clip: one row of vertical slack,
            // the natural/visual grid right edge, and the grid origin as the left edge. It is
            // installed after the overdrag translate so it moves with the grid.
            if (hasClip) {
                canvas.clipRect(clipLeft, clipTop, clipRight, clipBottom);
            }
            drawImageLayer(canvas, buffer, imagesOffset, imageCount, 0);
            // Cell/selection and block-cursor backgrounds replace the translucent base fill
            // (SRC), matching opaque text/cursor paints; SRC_OVER here would
            // compose alpha twice (2A-A^2) whenever background transparency is configured.
            drawFillLayer(canvas, buffer, fillsOffset, fillCount, FILL_LAYER_CELL, true);
            drawImageLayer(canvas, buffer, imagesOffset, imageCount, 1);
            drawFillLayer(canvas, buffer, fillsOffset, fillCount, FILL_LAYER_CURSOR, true);
            drawTiles(canvas, buffer, tilesOffset, tileCount);
            drawGlyphs(canvas, buffer, source, glyphsOffset, glyphCount);
            drawFillLayer(canvas, buffer, fillsOffset, fillCount, FILL_LAYER_DECO, false);
        } finally {
            if (saved) {
                canvas.restore();
            }
        }
        // above_text images are painted after the grid clip is restored; each image
        // is already geometrically clipped to the cell grid by the scene producer.
        if (imageCount > 0) {
            boolean restored = false;
            try {
                if (translated) {
                    canvas.save();
                    restored = true;
                    canvas.translate(0f, contentTranslateY);
                }
                drawImageLayer(canvas, buffer, imagesOffset, imageCount, 2);
            } finally {
                if (restored) {
                    canvas.restore();
                }
            }
        }
    }

    private boolean isCulled(float x, float y, float w, float h) {
        if (!mHasCull) {
            return false;
        }
        return x + w <= mCullLeft || x >= mCullRight
            || y + h <= mCullTop || y >= mCullBottom;
    }

    private void drawFillLayer(Canvas canvas, ByteBuffer buffer, int fillsOffset, int fillCount,
                               int layer, boolean srcMode) {
        final Paint paint = srcMode ? mBaseFillPaint : mFillPaint;
        for (int i = 0; i < fillCount; i++) {
            final int offset = fillsOffset + i * FILL_SIZE;
            if (buffer.getInt(offset + 20) != layer) {
                continue;
            }
            final float x = buffer.getFloat(offset);
            final float y = buffer.getFloat(offset + 4);
            final float w = buffer.getFloat(offset + 8);
            final float h = buffer.getFloat(offset + 12);
            if (!(w > 0f) || !(h > 0f)) {
                continue;
            }
            if (layer != FILL_LAYER_BASE && isCulled(x, y, w, h)) {
                continue;
            }
            final int color = buffer.getInt(offset + 16);
            if (srcMode) {
                if (!mBaseFillPaintColorValid || mBaseFillPaintColor != color) {
                    mBaseFillPaint.setColor(color);
                    mBaseFillPaintColor = color;
                    mBaseFillPaintColorValid = true;
                }
            } else if (!mFillPaintColorValid || mFillPaintColor != color) {
                mFillPaint.setColor(color);
                mFillPaintColor = color;
                mFillPaintColorValid = true;
            }
            canvas.drawRect(x, y, x + w, y + h, paint);
        }
    }

    private void drawTiles(Canvas canvas, ByteBuffer buffer, int tilesOffset, int tileCount) {
        for (int i = 0; i < tileCount; i++) {
            final int offset = tilesOffset + i * TILE_SIZE;
            final float x = buffer.getFloat(offset);
            final float y = buffer.getFloat(offset + 4);
            final float w = buffer.getFloat(offset + 8);
            final float h = buffer.getFloat(offset + 12);
            if (!(w > 0f) || !(h > 0f) || isCulled(x, y, w, h)) {
                continue;
            }
            final int tileId = buffer.getInt(offset + 16);
            final int generation = buffer.getInt(offset + 20);
            final Bitmap bitmap = findTileBitmap(tileId, generation);
            if (bitmap == null) {
                continue;
            }
            // Tiles are integer-aligned premultiplied RGBA rows, so draw 1:1 without a source
            // rect (the tile bitmap is exactly w x h pixels) and let the content clip apply.
            canvas.drawBitmap(bitmap, x, y, mTilePaint);
        }
    }

    private void drawGlyphs(Canvas canvas, ByteBuffer buffer, SceneBitmapSource source,
                            int glyphsOffset, int glyphCount) {
        for (int i = 0; i < glyphCount; i++) {
            final int offset = glyphsOffset + i * GLYPH_SIZE;
            final int page = buffer.getShort(offset + 36) & 0xFFFF;
            if (page <= 0 || page > MAX_ATLAS_PAGES) {
                continue;
            }
            final Bitmap bitmap = mAtlasBitmaps[page];
            if (bitmap == null) {
                continue;
            }
            final float x = buffer.getFloat(offset);
            final float y = buffer.getFloat(offset + 4);
            final float w = buffer.getFloat(offset + 8);
            final float h = buffer.getFloat(offset + 12);
            if (!(w > 0f) || !(h > 0f) || isCulled(x, y, w, h)) {
                continue;
            }
            if (!setSourceRect(bitmap,
                buffer.getFloat(offset + 16), buffer.getFloat(offset + 20),
                buffer.getFloat(offset + 24), buffer.getFloat(offset + 28))) {
                continue;
            }
            mDstRect.set(x, y, x + w, y + h);
            final int flags = buffer.getShort(offset + 38) & 0xFFFF;
            if ((flags & GLYPH_FLAG_COLOR) != 0) {
                if (!mGlyphFilterSet || !mGlyphFilterIsColor) {
                    mGlyphPaint.setColorFilter(null);
                    mGlyphFilterSet = true;
                    mGlyphFilterIsColor = true;
                }
            } else {
                final int argb = buffer.getInt(offset + 32);
                if (!mGlyphFilterSet || mGlyphFilterIsColor || mGlyphFilterColor != argb) {
                    mGlyphPaint.setColorFilter(colorFilterFor(argb));
                    mGlyphFilterSet = true;
                    mGlyphFilterIsColor = false;
                    mGlyphFilterColor = argb;
                }
            }
            canvas.drawBitmap(bitmap, mSrcRect, mDstRect, mGlyphPaint);
        }
    }

    private void drawImageLayer(Canvas canvas, ByteBuffer buffer,
                                int imagesOffset, int imageCount, int layer) {
        for (int i = 0; i < imageCount; i++) {
            final int offset = imagesOffset + i * IMAGE_SIZE;
            if (buffer.getInt(offset + 40) != layer) {
                continue;
            }
            final float x = buffer.getFloat(offset);
            final float y = buffer.getFloat(offset + 4);
            final float w = buffer.getFloat(offset + 8);
            final float h = buffer.getFloat(offset + 12);
            if (!(w > 0f) || !(h > 0f) || isCulled(x, y, w, h)) {
                continue;
            }
            final int imageId = buffer.getInt(offset + 32);
            final int generation = buffer.getInt(offset + 36);
            // prepareImageBitmaps has already ensured every referenced key is resident, so the
            // draw pass is lookup-only and never performs JNI or cache eviction mid-frame.
            final Bitmap bitmap = findImageBitmap(imageId, generation);
            if (bitmap == null) {
                continue;
            }
            if (!setSourceRect(bitmap,
                buffer.getFloat(offset + 16), buffer.getFloat(offset + 20),
                buffer.getFloat(offset + 24), buffer.getFloat(offset + 28))) {
                continue;
            }
            mDstRect.set(x, y, x + w, y + h);
            canvas.drawBitmap(bitmap, mSrcRect, mDstRect, mImagePaint);
        }
    }

    private boolean setSourceRect(Bitmap bitmap, float u0, float v0, float u1, float v1) {
        final int bitmapWidth = bitmap.getWidth();
        final int bitmapHeight = bitmap.getHeight();
        int left = Math.round(u0 * bitmapWidth);
        int top = Math.round(v0 * bitmapHeight);
        int right = Math.round(u1 * bitmapWidth);
        int bottom = Math.round(v1 * bitmapHeight);
        if (left < 0) left = 0;
        if (top < 0) top = 0;
        if (right > bitmapWidth) right = bitmapWidth;
        if (bottom > bitmapHeight) bottom = bitmapHeight;
        if (right <= left || bottom <= top) {
            return false;
        }
        mSrcRect.set(left, top, right, bottom);
        return true;
    }

    private PorterDuffColorFilter colorFilterFor(int argb) {
        final int mask = FILTER_CACHE_SIZE - 1;
        final int home = ((argb * 0x9E3779B1) >>> 24) & mask;
        int slot = home;
        final int maxProbe = mFilterCount < FILTER_CACHE_SIZE
            ? FILTER_CACHE_SIZE : FILTER_FULL_PROBE_LIMIT;
        for (int probe = 0; probe < maxProbe; probe++) {
            if (!mFilterUsed[slot]) {
                mFilterUsed[slot] = true;
                mFilterCount++;
                mFilterKeys[slot] = argb;
                final PorterDuffColorFilter filter =
                    new PorterDuffColorFilter(argb, PorterDuff.Mode.SRC_IN);
                mFilterValues[slot] = filter;
                return filter;
            }
            if (mFilterKeys[slot] == argb) {
                return mFilterValues[slot];
            }
            slot = (slot + 1) & mask;
        }
        // The bounded cache is full of other active truecolor glyph colours. Evict the home slot
        // instead of scanning all entries; an evicted colour re-allocates only if it is used
        // again, so ordinary terminal palettes never allocate in onDraw.
        mFilterKeys[home] = argb;
        final PorterDuffColorFilter filter =
            new PorterDuffColorFilter(argb, PorterDuff.Mode.SRC_IN);
        mFilterValues[home] = filter;
        return filter;
    }

    /** True when the last failed render skipped a cold bitmap load because the scene thread was busy. */
    boolean consumeColdLoadDeferral() {
        final boolean deferred = mColdLoadDeferred;
        mColdLoadDeferred = false;
        return deferred;
    }

    /** True when the last failed render rejected a valid older scene (layout/font/config/viewport). */
    boolean consumeStaleSceneFailure() {
        final boolean stale = mStaleScene;
        mStaleScene = false;
        return stale;
    }

    /** Cold-path diagnostics for the view-owned atlas/Kitty/filter caches. Never called from onDraw. */
    String debugInfo() {
        int atlasBitmaps = 0;
        for (int i = 1; i <= MAX_ATLAS_PAGES; i++) {
            if (mAtlasBitmaps[i] != null) {
                atlasBitmaps++;
            }
        }
        int imageBitmaps = 0;
        for (int i = 0; i < MAX_IMAGE_CACHE; i++) {
            if (mImageUsed[i]) {
                imageBitmaps++;
            }
        }
        int tileBitmaps = 0;
        for (int i = 0; i < MAX_TILE_CACHE; i++) {
            if (mTileUsed[i]) {
                tileBitmaps++;
            }
        }
        return "sceneRenderer atlasBitmaps=" + atlasBitmaps
            + " imageBitmaps=" + imageBitmaps
            + " tileBitmaps=" + tileBitmaps
            + " filterEntries=" + mFilterCount
            + " coldDeferred=" + mColdLoadDeferred
            + " lastFills=" + mLastFillCount
            + " lastGlyphs=" + mLastGlyphCount
            + " lastImages=" + mLastImageCount
            + " lastClips=" + mLastClipCount
            + " lastTiles=" + mLastTileCount;
    }

    /**
     * Scan the glyph array once to find the highest atlas generation referenced for each page,
     * then load every used page at most once this frame. A page's pixels are append-only, so a
     * later generation contains every earlier glyph's texels.
     */
    private boolean prepareAtlasPages(ByteBuffer buffer, int glyphsOffset, int glyphCount,
                                      SceneBitmapSource source) {
        int usedPageCount = 0;
        for (int i = 0; i < glyphCount; i++) {
            final int offset = glyphsOffset + i * GLYPH_SIZE;
            final int page = buffer.getShort(offset + 36) & 0xFFFF;
            if (page <= 0 || page > MAX_ATLAS_PAGES) {
                continue;
            }
            final float x = buffer.getFloat(offset);
            final float y = buffer.getFloat(offset + 4);
            final float w = buffer.getFloat(offset + 8);
            final float h = buffer.getFloat(offset + 12);
            if (!(w > 0f) || !(h > 0f) || isCulled(x, y, w, h)) {
                continue;
            }
            final int generation = buffer.getInt(offset + 40);
            if (!mFramePageUsed[page]) {
                mFramePageUsed[page] = true;
                mFrameUsedPages[usedPageCount++] = page;
                mFramePageMaxGeneration[page] = generation;
            } else if ((generation & 0xFFFFFFFFL)
                    > (mFramePageMaxGeneration[page] & 0xFFFFFFFFL)) {
                mFramePageMaxGeneration[page] = generation;
            }
        }
        // Clear the per-frame bookkeeping for every referenced page before any load can bail out
        // early (scene thread busy), so a deferred load never leaves stale used flags behind.
        for (int i = 0; i < usedPageCount; i++) {
            final int page = mFrameUsedPages[i];
            mFrameUsedPageGenerations[i] = mFramePageMaxGeneration[page];
            mFramePageUsed[page] = false;
            mFramePageMaxGeneration[page] = 0;
        }
        for (int i = 0; i < usedPageCount; i++) {
            final int page = mFrameUsedPages[i];
            final int generation = mFrameUsedPageGenerations[i];
            final Bitmap cached = mAtlasBitmaps[page];
            if (cached == null
                    || (generation & 0xFFFFFFFFL) > (mAtlasGenerations[page] & 0xFFFFFFFFL)) {
                loadAtlasPage(source, page, generation);
                final Bitmap loaded = mAtlasBitmaps[page];
                if (loaded == null
                        || (generation & 0xFFFFFFFFL) > (mAtlasGenerations[page] & 0xFFFFFFFFL)) {
                    return false;
                }
            }
        }
        return true;
    }

    private boolean prepareImageBitmaps(ByteBuffer buffer, int imagesOffset, int imageCount,
                                        SceneBitmapSource source) {
        // Collect the distinct image keys first. A scene needing more images than the bounded
        // LRU can hold fails the frame instead of reloading/evicting bitmaps mid-draw, so
        // drawImageLayer only ever hits resident entries and performs no JNI.
        int uniqueCount = 0;
        for (int i = 0; i < imageCount; i++) {
            final int offset = imagesOffset + i * IMAGE_SIZE;
            final float x = buffer.getFloat(offset);
            final float y = buffer.getFloat(offset + 4);
            final float w = buffer.getFloat(offset + 8);
            final float h = buffer.getFloat(offset + 12);
            if (!(w > 0f) || !(h > 0f) || isCulled(x, y, w, h)) {
                continue;
            }
            final long key = ((buffer.getInt(offset + 32) & 0xFFFFFFFFL) << 32)
                | (buffer.getInt(offset + 36) & 0xFFFFFFFFL);
            boolean seen = false;
            for (int k = 0; k < uniqueCount; k++) {
                if (mFrameImageKeys[k] == key) {
                    seen = true;
                    break;
                }
            }
            if (seen) {
                continue;
            }
            if (uniqueCount >= MAX_IMAGE_CACHE) {
                return false;
            }
            mFrameImageKeys[uniqueCount++] = key;
        }
        for (int k = 0; k < uniqueCount; k++) {
            final long key = mFrameImageKeys[k];
            final int imageId = (int) (key >>> 32);
            final int generation = (int) key;
            if (imageBitmapFor(source, imageId, generation) == null) {
                return false;
            }
        }
        return true;
    }

    private boolean prepareTileBitmaps(ByteBuffer buffer, int tilesOffset, int tileCount,
                                       SceneBitmapSource source) {
        int uniqueCount = 0;
        for (int i = 0; i < tileCount; i++) {
            final int offset = tilesOffset + i * TILE_SIZE;
            final float x = buffer.getFloat(offset);
            final float y = buffer.getFloat(offset + 4);
            final float w = buffer.getFloat(offset + 8);
            final float h = buffer.getFloat(offset + 12);
            if (!(w > 0f) || !(h > 0f) || isCulled(x, y, w, h)) {
                continue;
            }
            final long key = ((buffer.getInt(offset + 16) & 0xFFFFFFFFL) << 32)
                | (buffer.getInt(offset + 20) & 0xFFFFFFFFL);
            boolean seen = false;
            for (int k = 0; k < uniqueCount; k++) {
                if (mFrameTileKeys[k] == key) {
                    seen = true;
                    break;
                }
            }
            if (seen) {
                continue;
            }
            if (uniqueCount >= MAX_TILE_CACHE) {
                return false;
            }
            mFrameTileKeys[uniqueCount++] = key;
        }
        for (int k = 0; k < uniqueCount; k++) {
            final long key = mFrameTileKeys[k];
            final int tileId = (int) (key >>> 32);
            final int generation = (int) key;
            final Bitmap bitmap = tileBitmapFor(source, tileId, generation);
            if (bitmap == null) {
                return false;
            }
        }
        // Native tiles are integer-aligned row rectangles; every resident
        // bitmap must match its quad's dimensions exactly or drawTiles would
        // paint at a different size than the scene validated.
        for (int i = 0; i < tileCount; i++) {
            final int offset = tilesOffset + i * TILE_SIZE;
            final float x = buffer.getFloat(offset);
            final float y = buffer.getFloat(offset + 4);
            final float w = buffer.getFloat(offset + 8);
            final float h = buffer.getFloat(offset + 12);
            if (!(w > 0f) || !(h > 0f) || isCulled(x, y, w, h)) {
                continue;
            }
            if (w != (float) (int) w || h != (float) (int) h
                    || w > 16384f || h > 4096f) {
                return false;
            }
            final Bitmap bitmap = findTileBitmap(
                buffer.getInt(offset + 16), buffer.getInt(offset + 20));
            if (bitmap == null
                    || bitmap.getWidth() != (int) w
                    || bitmap.getHeight() != (int) h) {
                return false;
            }
        }
        return true;
    }

    private static long tileKey(int tileId, int generation) {
        return ((tileId & 0xFFFFFFFFL) << 32) | (generation & 0xFFFFFFFFL);
    }

    private static int tileHash(long key) {
        int hash = (int) (key ^ (key >>> 32));
        hash ^= hash >>> 16;
        hash *= 0x7feb352d;
        hash ^= hash >>> 15;
        return hash & (TILE_TABLE_SIZE - 1);
    }

    private int findTileIndex(long key) {
        int pos = tileHash(key);
        while (true) {
            final int entry = mTileTable[pos];
            if (entry == 0) {
                return -1;
            }
            final int slot = entry - 1;
            if (mTileUsed[slot] && mTileKeys[slot] == key) {
                return slot;
            }
            pos = (pos + 1) & (TILE_TABLE_SIZE - 1);
        }
    }

    private void insertTileTable(int slot) {
        int pos = tileHash(mTileKeys[slot]);
        while (mTileTable[pos] != 0) {
            pos = (pos + 1) & (TILE_TABLE_SIZE - 1);
        }
        mTileTable[pos] = slot + 1;
    }

    private void rebuildTileTable() {
        java.util.Arrays.fill(mTileTable, 0);
        for (int i = 0; i < MAX_TILE_CACHE; i++) {
            if (mTileUsed[i]) {
                insertTileTable(i);
            }
        }
    }

    @Nullable
    private Bitmap findTileBitmap(int tileId, int generation) {
        final int slot = findTileIndex(tileKey(tileId, generation));
        if (slot < 0) {
            return null;
        }
        mTileUseStamp[slot] = nextTileStamp();
        return mTileBitmaps[slot];
    }

    @Nullable
    private Bitmap tileBitmapFor(SceneBitmapSource source, int tileId, int generation) {
        final long key = tileKey(tileId, generation);
        final int existing = findTileIndex(key);
        if (existing >= 0) {
            mTileUseStamp[existing] = nextTileStamp();
            return mTileBitmaps[existing];
        }
        int slot = -1;
        for (int i = 0; i < MAX_TILE_CACHE; i++) {
            if (!mTileUsed[i]) {
                slot = i;
                break;
            }
        }
        final Bitmap loaded = loadTile(source, tileId, generation);
        if (loaded == null) {
            return null;
        }
        boolean evicted = false;
        if (slot < 0) {
            int oldest = Integer.MAX_VALUE;
            for (int i = 0; i < MAX_TILE_CACHE; i++) {
                if (mTileUseStamp[i] < oldest) {
                    oldest = mTileUseStamp[i];
                    slot = i;
                }
            }
            evicted = true;
        }
        if (slot < 0) {
            return loaded;
        }
        if (!mTileUsed[slot]) {
            mTileCount++;
        }
        mTileUsed[slot] = true;
        mTileKeys[slot] = key;
        mTileBitmaps[slot] = loaded;
        mTileUseStamp[slot] = nextTileStamp();
        if (evicted) {
            rebuildTileTable();
        } else {
            insertTileTable(slot);
        }
        return loaded;
    }

    private int nextTileStamp() {
        if (++mTileClock < 0) {
            for (int i = 0; i < MAX_TILE_CACHE; i++) {
                mTileUseStamp[i] = 0;
            }
            mTileClock = 1;
        }
        return mTileClock;
    }

    @Nullable
    private Bitmap loadTile(SceneBitmapSource source, int tileId, int generation) {
        final long packedInfo = source.bitmapInfo(
            BITMAP_KIND_TILE, tileId & 0xFFFFFFFFL, generation);
        if (packedInfo == -1L) {
            mColdLoadDeferred = true;
            return null;
        }
        if (packedInfo <= 0L) {
            return null;
        }
        final int width = (int) (packedInfo >>> 32);
        final int height = (int) packedInfo;
        if (width <= 0 || height <= 0) {
            return null;
        }
        final long bytesLong = (long) width * height * 4L;
        if (bytesLong <= 0L || bytesLong > Integer.MAX_VALUE) {
            return null;
        }
        final int bytes = (int) bytesLong;
        ensureScratch(bytes);
        final ByteBuffer scratch = mScratch;
        if (scratch == null) {
            return null;
        }
        scratch.clear();
        scratch.position(0);
        final long packed = source.copyBitmap(
            BITMAP_KIND_TILE, tileId & 0xFFFFFFFFL, generation, scratch);
        if (packed == -1L) {
            mColdLoadDeferred = true;
            return null;
        }
        if (packed <= 0L) {
            return null;
        }
        final int copiedWidth = (int) (packed >>> 32);
        final int copiedHeight = (int) packed;
        if (copiedWidth <= 0 || copiedHeight <= 0) {
            return null;
        }
        final long copiedBytesLong = (long) copiedWidth * copiedHeight * 4L;
        if (copiedBytesLong > scratch.capacity()) {
            return null;
        }
        scratch.position(0);
        final Bitmap bitmap;
        try {
            bitmap = Bitmap.createBitmap(copiedWidth, copiedHeight, Bitmap.Config.ARGB_8888);
            bitmap.copyPixelsFromBuffer(scratch);
        } catch (RuntimeException error) {
            return null;
        }
        // Native tiles are already premultiplied RGBA8, matching Android's ARGB_8888 buffer.
        return bitmap;
    }

    private void loadAtlasPage(SceneBitmapSource source, int page, int generation) {
        if (source == null) {
            return;
        }
        ensureScratch(ATLAS_PAGE_BYTES);
        final ByteBuffer scratch = mScratch;
        if (scratch == null) {
            return;
        }
        scratch.clear();
        scratch.position(0);
        final long packed = source.copyBitmap(
            BITMAP_KIND_ATLAS, page & 0xFFFFFFFFL, generation, scratch);
        if (packed == -1L) {
            mColdLoadDeferred = true;
            return;
        }
        if (packed <= 0L) {
            return;
        }
        final int width = (int) (packed >>> 32);
        final int height = (int) packed;
        if (width <= 0 || height <= 0) {
            return;
        }
        final long bytes = (long) width * height * 4L;
        if (bytes > scratch.capacity()) {
            return;
        }
        scratch.position(0);
        final Bitmap bitmap;
        try {
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            bitmap.copyPixelsFromBuffer(scratch);
        } catch (RuntimeException error) {
            return;
        }
        // HWUI may still reference the previous immutable page from an in-flight display list;
        // drop the Java reference and let GC reclaim it instead of recycling immediately.
        mAtlasBitmaps[page] = bitmap;
        mAtlasGenerations[page] = generation;
    }

    @Nullable
    private Bitmap findImageBitmap(int imageId, int generation) {
        final long key = ((imageId & 0xFFFFFFFFL) << 32) | (generation & 0xFFFFFFFFL);
        for (int i = 0; i < MAX_IMAGE_CACHE; i++) {
            if (mImageUsed[i] && mImageKeys[i] == key) {
                mImageUseStamp[i] = nextImageStamp();
                return mImageBitmaps[i];
            }
        }
        return null;
    }

    @Nullable
    private Bitmap imageBitmapFor(SceneBitmapSource source, int imageId, int generation) {
        final long key = ((imageId & 0xFFFFFFFFL) << 32) | (generation & 0xFFFFFFFFL);
        int slot = -1;
        for (int i = 0; i < MAX_IMAGE_CACHE; i++) {
            if (mImageUsed[i] && mImageKeys[i] == key) {
                mImageUseStamp[i] = nextImageStamp();
                return mImageBitmaps[i];
            }
            if (!mImageUsed[i] && slot < 0) {
                slot = i;
            }
        }
        final Bitmap loaded = loadImage(source, imageId, generation);
        if (loaded == null) {
            return null;
        }
        if (slot < 0) {
            int oldest = Integer.MAX_VALUE;
            for (int i = 0; i < MAX_IMAGE_CACHE; i++) {
                if (mImageUseStamp[i] < oldest) {
                    oldest = mImageUseStamp[i];
                    slot = i;
                }
            }
        }
        if (slot < 0) {
            return loaded;
        }
        if (!mImageUsed[slot]) {
            mImageCount++;
        }
        mImageUsed[slot] = true;
        mImageKeys[slot] = key;
        mImageBitmaps[slot] = loaded;
        mImageUseStamp[slot] = nextImageStamp();
        return loaded;
    }

    private int nextImageStamp() {
        if (++mImageClock < 0) {
            for (int i = 0; i < MAX_IMAGE_CACHE; i++) {
                mImageUseStamp[i] = 0;
            }
            mImageClock = 1;
        }
        return mImageClock;
    }

    @Nullable
    private Bitmap loadImage(SceneBitmapSource source, int imageId, int generation) {
        final long packedInfo = source.bitmapInfo(
            BITMAP_KIND_IMAGE, imageId & 0xFFFFFFFFL, generation);
        if (packedInfo == -1L) {
            mColdLoadDeferred = true;
            return null;
        }
        if (packedInfo <= 0L) {
            return null;
        }
        final int width = (int) (packedInfo >>> 32);
        final int height = (int) packedInfo;
        if (width <= 0 || height <= 0) {
            return null;
        }
        final long bytesLong = (long) width * height * 4L;
        if (bytesLong <= 0L || bytesLong > Integer.MAX_VALUE) {
            return null;
        }
        final int bytes = (int) bytesLong;
        ensureScratch(bytes);
        ensurePremultiplyScratch(bytes);
        final ByteBuffer scratch = mScratch;
        final byte[] pixels = mPremultiplyScratch;
        if (scratch == null || pixels == null) {
            return null;
        }
        scratch.clear();
        scratch.position(0);
        final long packed = source.copyBitmap(
            BITMAP_KIND_IMAGE, imageId & 0xFFFFFFFFL, generation, scratch);
        if (packed == -1L) {
            mColdLoadDeferred = true;
            return null;
        }
        if (packed <= 0L) {
            return null;
        }
        final int copiedWidth = (int) (packed >>> 32);
        final int copiedHeight = (int) packed;
        if (copiedWidth <= 0 || copiedHeight <= 0) {
            return null;
        }
        final long copiedBytesLong = (long) copiedWidth * copiedHeight * 4L;
        if (copiedBytesLong > scratch.capacity() || copiedBytesLong > pixels.length) {
            return null;
        }
        final int copiedBytes = (int) copiedBytesLong;
        scratch.position(0);
        scratch.get(pixels, 0, copiedBytes);
        premultiplyRgba(pixels, copiedBytes);
        scratch.position(0);
        scratch.put(pixels, 0, copiedBytes);
        scratch.position(0);
        final Bitmap bitmap;
        try {
            bitmap = Bitmap.createBitmap(copiedWidth, copiedHeight, Bitmap.Config.ARGB_8888);
            bitmap.copyPixelsFromBuffer(scratch);
        } catch (RuntimeException error) {
            return null;
        }
        return bitmap;
    }

    /** Native Kitty payloads are straight RGBA8; Android's ARGB_8888 buffer is premultiplied. */
    private static void premultiplyRgba(byte[] pixels, int byteCount) {
        for (int i = 0; i < byteCount; i += 4) {
            final int alpha = pixels[i + 3] & 0xFF;
            if (alpha == 255) {
                continue;
            }
            if (alpha == 0) {
                pixels[i] = 0;
                pixels[i + 1] = 0;
                pixels[i + 2] = 0;
                continue;
            }
            final int r = pixels[i] & 0xFF;
            final int g = pixels[i + 1] & 0xFF;
            final int b = pixels[i + 2] & 0xFF;
            pixels[i] = (byte) ((r * alpha + 127) / 255);
            pixels[i + 1] = (byte) ((g * alpha + 127) / 255);
            pixels[i + 2] = (byte) ((b * alpha + 127) / 255);
        }
    }

    private void ensureScratch(int bytes) {
        if (mScratch == null || mScratch.capacity() < bytes) {
            mScratch = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
        }
    }

    private void ensurePremultiplyScratch(int bytes) {
        if (mPremultiplyScratch == null || mPremultiplyScratch.length < bytes) {
            mPremultiplyScratch = new byte[bytes];
        }
    }
}
