package com.termux.terminal;

import androidx.annotation.Nullable;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.CharBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.nio.ShortBuffer;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;

public final class ScreenSnapshot extends NativeSnapshotBuffer {

    public static final int DEFAULT_CAPACITY_BYTES = 2 * 1024 * 1024;

    private static final int BACKING_NONE = 0;
    private static final int BACKING_JAVA = 1;
    private static final int BACKING_NATIVE = 2;
    private static final RowSnapshot[] EMPTY_ROWS = new RowSnapshot[0];
    private static final int[] EMPTY_INTS = new int[0];
    private static final ImagePlacement[] EMPTY_PLACEMENTS = new ImagePlacement[0];
    private static final ImagePayload[] EMPTY_PAYLOADS = new ImagePayload[0];

    /**
     * Bounded content-addressed identity table for native snapshot rows.
     *
     * <p>The native serializer already computes a 64-bit FNV content hash for every row. A
     * generation that changes on every dirty-row parse forces renderer caches to rebuild lines
     * that merely scrolled to another viewport slot or were re-sent unchanged. Interning by hash
     * and then confirming an exact content match gives equal rows the same stable identity while
     * keeping a theoretical 64-bit hash collision from aliasing two different lines. Only the
     * most recent {@code 64 * 4} distinct rows are remembered; replacing old entries keeps memory
     * bounded and never affects correctness because an evicted content simply receives a fresh
     * identity.</p>
     */
    private static final class RowContentIdentityCache {
        private static final int BUCKET_COUNT = 64;
        private static final int BUCKET_SIZE = 4;
        private static final int BUCKET_MASK = BUCKET_COUNT - 1;
        private static final int SLOT_COUNT = BUCKET_COUNT * BUCKET_SIZE;
        private static final Object LOCK = new Object();
        private static final Entry[] ENTRIES = new Entry[SLOT_COUNT];
        private static final byte[] NEXT_SLOT = new byte[BUCKET_COUNT];

        private static final class Entry {
            long hash;
            long identity;
            int charsUsed;
            int columns;
            boolean lineWrap;
            boolean hasCellLayout;
            char[] text = new char[0];
            long[] style = new long[0];
            int[] underlineColor = new int[0];
            short[] cellTextLength = new short[0];
            byte[] cellDisplayWidth = new byte[0];
        }

        private RowContentIdentityCache() {}

        static long intern(RowSnapshot row, long hash) {
            final int bucket = (int) ((hash ^ (hash >>> 32)) & BUCKET_MASK);
            final int base = bucket * BUCKET_SIZE;
            synchronized (LOCK) {
                for (int i = 0; i < BUCKET_SIZE; i++) {
                    Entry entry = ENTRIES[base + i];
                    if (entry != null && entry.hash == hash && sameContent(entry, row)) {
                        return entry.identity;
                    }
                }
                int slot = -1;
                for (int i = 0; i < BUCKET_SIZE; i++) {
                    if (ENTRIES[base + i] == null) {
                        slot = base + i;
                        break;
                    }
                }
                if (slot < 0) {
                    final int offset = NEXT_SLOT[bucket] & (BUCKET_SIZE - 1);
                    NEXT_SLOT[bucket] = (byte) ((offset + 1) & (BUCKET_SIZE - 1));
                    slot = base + offset;
                }
                Entry entry = ENTRIES[slot];
                if (entry == null) {
                    entry = new Entry();
                    ENTRIES[slot] = entry;
                }
                // Share the process-wide row-generation counter with setJava()/_markMutated()
                // so snapshot interning and Java-side row mutations can never mint the same
                // numeric identity for two different rows.
                store(entry, row, hash, NEXT_ROW_GENERATION.getAndIncrement());
                return entry.identity;
            }
        }

        private static boolean sameContent(Entry entry, RowSnapshot row) {
            if (entry.charsUsed != row.mCharsUsed || entry.columns != row.mColumns
                    || entry.lineWrap != row.mLineWrap
                    || entry.hasCellLayout != row.mHasCellLayout) {
                return false;
            }
            final int chars = row.mCharsUsed;
            for (int i = 0; i < chars; i++) {
                if (entry.text[i] != row.mText[i]) {
                    return false;
                }
            }
            final int columns = row.mColumns;
            for (int i = 0; i < columns; i++) {
                if (entry.style[i] != row.mStyle[i]
                        || entry.underlineColor[i] != row.mUnderlineColor[i]) {
                    return false;
                }
            }
            if (row.mHasCellLayout) {
                for (int i = 0; i < columns; i++) {
                    if (entry.cellTextLength[i] != row.mCellTextLength[i]
                            || entry.cellDisplayWidth[i] != row.mCellDisplayWidth[i]) {
                        return false;
                    }
                }
            }
            return true;
        }

        private static void store(Entry entry, RowSnapshot row, long hash, long identity) {
            entry.hash = hash;
            entry.identity = identity;
            entry.charsUsed = row.mCharsUsed;
            entry.columns = row.mColumns;
            entry.lineWrap = row.mLineWrap;
            entry.hasCellLayout = row.mHasCellLayout;
            final int chars = row.mCharsUsed;
            final int columns = row.mColumns;
            if (entry.text.length < chars) {
                entry.text = new char[chars];
            }
            if (chars > 0) {
                System.arraycopy(row.mText, 0, entry.text, 0, chars);
            }
            if (entry.style.length < columns) {
                entry.style = new long[columns];
                entry.underlineColor = new int[columns];
            }
            if (columns > 0) {
                System.arraycopy(row.mStyle, 0, entry.style, 0, columns);
                System.arraycopy(row.mUnderlineColor, 0, entry.underlineColor, 0, columns);
            }
            if (row.mHasCellLayout) {
                if (entry.cellTextLength.length < columns) {
                    entry.cellTextLength = new short[columns];
                    entry.cellDisplayWidth = new byte[columns];
                }
                if (columns > 0) {
                    System.arraycopy(row.mCellTextLength, 0, entry.cellTextLength, 0, columns);
                    System.arraycopy(row.mCellDisplayWidth, 0, entry.cellDisplayWidth, 0, columns);
                }
            }
        }
    }

    /**
     * Snapshot v5. The image section carries the live image-id inventory (v4), and row payloads
     * now omit the derivable cell-text-start array and omit the cell layout entirely for rows
     * whose cells are all one character wide and one display column wide. The magic is bumped so
     * a stale native library is rejected instead of being parsed with the wrong row layout.
     */
    private static final int NATIVE_SNAPSHOT_MAGIC = 0x54475836;
    private static final int NATIVE_PALETTE_LENGTH = TextStyle.NUM_INDEXED_COLORS;
    private static final int SNAPSHOT_FLAG_FULL_REBUILD = 1;
    /** Per-row header flag bits. */
    private static final int NATIVE_ROW_FLAG_LINE_WRAP = 1;
    private static final int NATIVE_ROW_FLAG_CELL_LAYOUT = 1 << 1;
    static final int SNAPSHOT_METADATA_PALETTE = 1;
    static final int SNAPSHOT_METADATA_RENDER = 1 << 1;
    static final int SNAPSHOT_METADATA_MODE_BITS = 1 << 2;
    static final int SNAPSHOT_METADATA_IMAGES = 1 << 3;
    public static final int SNAPSHOT_METADATA_SELECTION = 1 << 4;

    public static final int SELECTION_FLAG_PRESENT = 1 << 0;
    public static final int SELECTION_FLAG_RECTANGLE = 1 << 1;
    public static final int SELECTION_FLAG_REVERSED = 1 << 2;
    public static final int SELECTION_FLAG_HAS_ENDPOINTS = 1 << 3;

    public static final int SELECTION_STATE_AUTOSCROLL_MASK = 0x3;
    public static final int SELECTION_AUTOSCROLL_NONE = 0;
    public static final int SELECTION_AUTOSCROLL_UP = 1;
    public static final int SELECTION_AUTOSCROLL_DOWN = 2;

    /** Placement record on the wire: 17 fixed u32/i32/u64 fields + layer byte + z + tail pad. */
    private static final int IMAGE_PLACEMENT_BYTES = 88;
    /** Payload record: image id, format, width, height, generation, offset, length. */
    private static final int IMAGE_PAYLOAD_RECORD_BYTES = 32;

    private static final AtomicLong NEXT_ROW_GENERATION = new AtomicLong(1);

    private ByteBuffer mBuffer;
    private ByteBuffer mCachedBuffer;
    private final int[] mPalette = new int[TextStyle.NUM_INDEXED_COLORS];
    private RowSnapshot[] mRowsData = EMPTY_ROWS;
    private int[] mDirtyRows = EMPTY_INTS;
    private int mBacking = BACKING_NONE;
    private int mTopRow;
    private int mRows;
    private int mColumns;
    private int mRequiredBytes;
    private boolean mFullRebuild;
    private int mDirtyRowCount;
    private int mMetadataFlags;
    private long mFrameSequence;

    // Metadata for rendering
    private int mCursorCol;
    private int mCursorRow;
    private boolean mCursorEnabled;
    private boolean mCursorVisible;
    private int mCursorStyle;
    private boolean mReverseVideo;
    private int mModeBits;

    // Selection state (last applied selection block; retained when a partial frame omits it).
    private long mSelectionRevision;
    private int mSelectionFlags;
    private int mSelectionGestureState;
    private int mSelectionAnchorCol = -1;
    private int mSelectionAnchorRow = -1;
    private int mSelectionFocusCol = -1;
    private int mSelectionFocusRow = -1;
    private int mSelectionRowCount;
    private int[] mSelectionStartCols = EMPTY_INTS;
    private int[] mSelectionEndCols = EMPTY_INTS;

    // Kitty image state.
    private int mImageCount;
    private long mPlacementsGeneration;
    private long mImageInventoryGeneration;
    private boolean mImageInventoryValid;
    private int mLiveImageCount;
    /** Sorted ids currently held by the active screen's Kitty image storage. */
    private int[] mLiveImageIds = EMPTY_INTS;
    private ImagePlacement[] mImagePlacements = EMPTY_PLACEMENTS;
    /** payload records carried by the current native snapshot (new or changed images only). */
    private ImagePayload[] mImagePayloads = EMPTY_PAYLOADS;
    private int mImagePayloadCount;
    /** Transient view over the payload pixel bytes of the current native snapshot. */
    @Nullable
    private ByteBuffer mImagePayloadSection;
    @Nullable
    private KittyImagePayloadStore mPayloadStore;

    public ScreenSnapshot() {
        this(DEFAULT_CAPACITY_BYTES);
    }

    public ScreenSnapshot(int capacityBytes) {
        if (capacityBytes <= 0) {
            throw new IllegalArgumentException("capacityBytes must be > 0");
        }

        mBuffer = ByteBuffer.allocateDirect(capacityBytes).order(ByteOrder.nativeOrder());
    }

    /**
     * Drops all buffers and row/image arrays owned by this snapshot. Only called once the
     * snapshot is no longer readable (a closed session/worker), never on a live frame.
     */
    void release() {
        // Allocate a private empty buffer rather than sharing one static mutable ByteBuffer:
        // callers may still clear()/duplicate the buffer of a released snapshot.
        mBuffer = ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder());
        mCachedBuffer = null;
        mRowsData = EMPTY_ROWS;
        mDirtyRows = EMPTY_INTS;
        mBacking = BACKING_NONE;
        mTopRow = 0;
        mRows = 0;
        mColumns = 0;
        mRequiredBytes = 0;
        mFullRebuild = false;
        mDirtyRowCount = 0;
        mMetadataFlags = 0;
        mFrameSequence = 0;
        mSelectionRevision = 0;
        mSelectionFlags = 0;
        mSelectionGestureState = 0;
        mSelectionAnchorCol = -1;
        mSelectionAnchorRow = -1;
        mSelectionFocusCol = -1;
        mSelectionFocusRow = -1;
        mSelectionRowCount = 0;
        mSelectionStartCols = EMPTY_INTS;
        mSelectionEndCols = EMPTY_INTS;
        mImageCount = 0;
        mPlacementsGeneration = 0;
        mImageInventoryGeneration = 0;
        mImageInventoryValid = false;
        mLiveImageCount = 0;
        mLiveImageIds = EMPTY_INTS;
        mImagePlacements = EMPTY_PLACEMENTS;
        mImagePayloads = EMPTY_PAYLOADS;
        mImagePayloadCount = 0;
        mImagePayloadSection = null;
        mPayloadStore = null;
    }

    public void ensureCapacity(int minCapacity) {
        if (minCapacity <= 0) {
            throw new IllegalArgumentException("minCapacity must be > 0");
        }
        if (mBuffer.capacity() >= minCapacity) {
            return;
        }
        int newCapacity = Math.max(minCapacity, mBuffer.capacity() * 2);
        mBuffer = ByteBuffer.allocateDirect(newCapacity).order(ByteOrder.nativeOrder());
        mCachedBuffer = null;
    }

    ByteBuffer getBuffer() {
        return mBuffer;
    }

    void beginJavaSnapshot(int topRow, int rows, int columns) {
        if (rows < 0) {
            throw new IllegalArgumentException("rows must be >= 0");
        }
        if (columns < 0) {
            throw new IllegalArgumentException("columns must be >= 0");
        }

        ensureRowCapacity(rows);
        mBacking = BACKING_JAVA;
        mTopRow = topRow;
        mRows = rows;
        mColumns = columns;
        mRequiredBytes = 0;
        mFullRebuild = true;
        mDirtyRowCount = 0;
        mMetadataFlags = 0;
        mFrameSequence = 0;
        mSelectionRevision = 0;
        mSelectionFlags = 0;
        mSelectionGestureState = 0;
        mSelectionAnchorCol = -1;
        mSelectionAnchorRow = -1;
        mSelectionFocusCol = -1;
        mSelectionFocusRow = -1;
        mSelectionRowCount = 0;
    }

    void finishJavaSnapshot() {
        mRequiredBytes = 0;
    }

    void markNativeSnapshot(int requiredBytes) {
        if (requiredBytes < 0) {
            throw new IllegalArgumentException("requiredBytes must be >= 0");
        }
        if (requiredBytes > mBuffer.capacity()) {
            throw new IllegalStateException("Native snapshot exceeds direct buffer capacity: required=" + requiredBytes + ", capacity=" + mBuffer.capacity());
        }

        mBacking = BACKING_NATIVE;
        mRequiredBytes = requiredBytes;
        parseNativeSnapshot();
    }

    void copyPalette(int[] palette) {
        if (palette == null) {
            throw new IllegalArgumentException("palette must not be null");
        }
        if (palette.length < mPalette.length) {
            throw new IllegalArgumentException("palette length must be >= " + mPalette.length);
        }

        System.arraycopy(palette, 0, mPalette, 0, mPalette.length);
        mMetadataFlags |= SNAPSHOT_METADATA_PALETTE;
    }

    void setRow(int rowIndex, char[] text, int charsUsed, long[] style, boolean lineWrap) {
        if (rowIndex < 0 || rowIndex >= mRows) {
            throw new IllegalArgumentException("rowIndex out of range: " + rowIndex);
        }

        mRowsData[rowIndex].setJava(text, charsUsed, style, mColumns, lineWrap);
    }

    public void setMetadata(int cursorCol, int cursorRow, boolean cursorVisible, int cursorStyle, boolean reverseVideo) {
        mCursorCol = cursorCol;
        mCursorRow = cursorRow;
        mCursorEnabled = cursorVisible;
        mCursorVisible = cursorVisible;
        mCursorStyle = cursorStyle;
        mReverseVideo = reverseVideo;
        mMetadataFlags |= SNAPSHOT_METADATA_RENDER;
    }

    public void setModeBits(int modeBits) {
        mModeBits = modeBits;
        mMetadataFlags |= SNAPSHOT_METADATA_MODE_BITS;
    }

    void applyCursorBlinkState(boolean cursorBlinkingEnabled, boolean cursorBlinkState) {
        mCursorVisible = mCursorEnabled && (!cursorBlinkingEnabled || cursorBlinkState);
    }

    public int getCursorCol() {
        return mCursorCol;
    }

    public int getCursorRow() {
        return mCursorRow;
    }

    public boolean isCursorVisible() {
        return mCursorVisible;
    }

    public boolean isCursorEnabled() {
        return mCursorEnabled;
    }

    public int getCursorStyle() {
        return mCursorStyle;
    }

    public boolean isReverseVideo() {
        return mReverseVideo;
    }

    public int getModeBits() {
        return mModeBits;
    }

    public boolean isCursorKeysApplicationMode() {
        return (mModeBits & GhosttyNative.MODE_CURSOR_KEYS_APPLICATION) != 0;
    }

    public boolean isKeypadApplicationMode() {
        return (mModeBits & GhosttyNative.MODE_KEYPAD_APPLICATION) != 0;
    }

    public boolean isMouseTrackingActive() {
        return (mModeBits & GhosttyNative.MODE_MOUSE_TRACKING) != 0;
    }

    public boolean isAlternateBufferActive() {
        return (mModeBits & GhosttyNative.MODE_ALTERNATE_BUFFER) != 0;
    }

    public boolean hasPaletteUpdate() {
        return (mMetadataFlags & SNAPSHOT_METADATA_PALETTE) != 0;
    }

    public boolean hasRenderMetadataUpdate() {
        return (mMetadataFlags & SNAPSHOT_METADATA_RENDER) != 0;
    }

    public boolean hasModeBitsUpdate() {
        return (mMetadataFlags & SNAPSHOT_METADATA_MODE_BITS) != 0;
    }

    public boolean hasImageUpdate() {
        return (mMetadataFlags & SNAPSHOT_METADATA_IMAGES) != 0;
    }

    public long getSelectionRevision() {
        return mSelectionRevision;
    }

    public boolean hasSelection() {
        return (mSelectionFlags & SELECTION_FLAG_PRESENT) != 0;
    }

    public boolean hasSelectionEndpoints() {
        return (mSelectionFlags & SELECTION_FLAG_HAS_ENDPOINTS) != 0;
    }

    public boolean isSelectionRectangle() {
        return (mSelectionFlags & SELECTION_FLAG_RECTANGLE) != 0;
    }

    public boolean isSelectionReversed() {
        return (mSelectionFlags & SELECTION_FLAG_REVERSED) != 0;
    }

    public int getSelectionAnchorCol() {
        return mSelectionAnchorCol;
    }

    public int getSelectionAnchorRow() {
        return mSelectionAnchorRow;
    }

    public int getSelectionFocusCol() {
        return mSelectionFocusCol;
    }

    public int getSelectionFocusRow() {
        return mSelectionFocusRow;
    }

    public int getSelectionAutoscroll() {
        return mSelectionGestureState & SELECTION_STATE_AUTOSCROLL_MASK;
    }

    public int getSelectionRangeStart(int viewportRow) {
        if (viewportRow < 0 || viewportRow >= mSelectionRowCount || !hasSelection()) {
            return -1;
        }
        return mSelectionStartCols[viewportRow];
    }

    /** Inclusive end column of the selection on viewport row {@code viewportRow}, or -1. */
    public int getSelectionRangeEnd(int viewportRow) {
        if (viewportRow < 0 || viewportRow >= mSelectionRowCount || !hasSelection()) {
            return -1;
        }
        return mSelectionEndCols[viewportRow];
    }

    /**
     * True when this native snapshot carried an images section. The section is authoritative:
     * when absent, the previously applied placements and payloads stay valid.
     */
    public boolean hasImageSection() {
        return (mMetadataFlags & SNAPSHOT_METADATA_IMAGES) != 0;
    }

    public int getImageCount() {
        return mImageCount;
    }

    /** Monotonic generation of the applied placement list. Changes on any visible reposition. */
    public long getPlacementsGeneration() {
        return mPlacementsGeneration;
    }

    /** @deprecated use {@link #getPlacementsGeneration()}; kept for older call sites. */
    @Deprecated
    public long getImageStorageGeneration() {
        return mPlacementsGeneration;
    }

    public ImagePlacement getImagePlacement(int index) {
        if (index < 0 || index >= mImageCount) {
            throw new IllegalArgumentException("image index out of range: " + index);
        }
        return mImagePlacements[index];
    }

    /**
     * Generation of the live image-id inventory carried by the last applied images section.
     * Changes when an image is added to or removed from native storage (animations and placement
     * moves keep it stable unless the id set itself changes).
     */
    public long getImageInventoryGeneration() {
        return mImageInventoryGeneration;
    }

    /**
     * True once an images section carrying the live-id inventory has been applied. A later
     * snapshot may omit the images section because the state did not change; the inventory
     * retained here is still authoritative.
     */
    public boolean hasImageInventory() {
        return mImageInventoryValid;
    }

    /** Number of image ids currently held by native image storage (including scrollback). */
    public int getLiveImageCount() {
        return mLiveImageCount;
    }

    public int getLiveImageId(int index) {
        if (index < 0 || index >= mLiveImageCount) {
            throw new IllegalArgumentException("live image index out of range: " + index);
        }
        return mLiveImageIds[index];
    }

    /** True while the image id is still present in native storage, even if not visible. */
    public boolean isLiveImage(int imageId) {
        return mImageInventoryValid
            && mLiveImageCount > 0
            && Arrays.binarySearch(mLiveImageIds, 0, mLiveImageCount, imageId) >= 0;
    }

    public int getImagePayloadCount() {
        return mImagePayloadCount;
    }

    public ImagePayload getImagePayload(int index) {
        if (index < 0 || index >= mImagePayloadCount) {
            throw new IllegalArgumentException("payload index out of range: " + index);
        }
        return mImagePayloads[index];
    }

    /** Transient payload pixel view; only valid until the next native fill. */
    @Nullable
    ByteBuffer getImagePayloadSection() {
        return mImagePayloadSection;
    }

    void setPayloadStore(@Nullable KittyImagePayloadStore store) {
        mPayloadStore = store;
    }

    /** Decoded payload bytes for the given image generation, or {@code null} when not available. */
    @Nullable
    public KittyImagePayloadStore.Payload getImagePayload(int imageId, long imageGeneration) {
        return mPayloadStore == null ? null : mPayloadStore.get(imageId, imageGeneration);
    }

    /**
     * Monotonic generation of the raw payload store this snapshot reads from. Decoded-bitmap
     * caches compare it together with {@link #getPlacementsGeneration()}: a payload can arrive
     * later than its placement without moving the placement generation.
     */
    public long getImagePayloadGeneration() {
        return mPayloadStore == null ? 0L : mPayloadStore.getChangeGeneration();
    }

    public boolean hasJavaBacking() {
        return mBacking == BACKING_JAVA;
    }

    public boolean hasNativeBacking() {
        return mBacking == BACKING_NATIVE;
    }

    public int getTopRow() {
        return mTopRow;
    }

    public int getRows() {
        return mRows;
    }

    public int getColumns() {
        return mColumns;
    }

    public int getRequiredBytes() {
        return mRequiredBytes;
    }

    public int getCapacityBytes() {
        return mBuffer.capacity();
    }

    public boolean isFullRebuild() {
        return mFullRebuild;
    }

    public FrameUpdateKind getUpdateKind() {
        if (mFullRebuild) {
            return FrameUpdateKind.FULL;
        }
        if (mDirtyRowCount > 0 || mMetadataFlags != 0) {
            return FrameUpdateKind.ROWS;
        }
        return FrameUpdateKind.UNCHANGED;
    }

    public int getDirtyRowCount() {
        return mDirtyRowCount;
    }

    public int getDirtyRow(int index) {
        if (index < 0 || index >= mDirtyRowCount) {
            throw new IllegalArgumentException("dirty row index out of range: " + index);
        }

        return mDirtyRows[index];
    }

    public long getFrameSequence() {
        return mFrameSequence;
    }

    public int getPaletteColor(int index) {
        if (index < 0 || index >= mPalette.length) {
            throw new IllegalArgumentException("index out of range: " + index);
        }

        return mPalette[index];
    }

    public RowSnapshot getRow(int rowIndex) {
        if (rowIndex < 0 || rowIndex >= mRows) {
            throw new IllegalArgumentException("rowIndex out of range: " + rowIndex);
        }

        return mRowsData[rowIndex];
    }

    /**
     * Whether every visible row snapshot has the column count declared by this snapshot.
     *
     * <p>Partial native snapshots only overwrite dirty rows. If the grid width changed while a
     * reused snapshot still held rows from the previous width, the untouched rows do not match
     * the new header. Copying such a snapshot into a render cache would throw later while
     * painting, so callers check this before treating a snapshot as a complete frame.</p>
     */
    public boolean hasConsistentRowColumns() {
        if (mRows < 0 || mColumns < 0) {
            return false;
        }
        if (mRowsData.length < mRows) {
            return false;
        }
        for (int rowIndex = 0; rowIndex < mRows; rowIndex++) {
            RowSnapshot row = mRowsData[rowIndex];
            if (row == null || row.getColumns() != mColumns) {
                return false;
            }
        }
        return true;
    }

    public ByteBuffer duplicateBuffer() {
        if (mCachedBuffer == null) {
            mCachedBuffer = mBuffer.duplicate().order(ByteOrder.nativeOrder());
        }
        return mCachedBuffer;
    }

    void setFrameSequence(long frameSequence) {
        mFrameSequence = frameSequence;
    }

    void copyFrom(ScreenSnapshot source) {
        if (source == null) {
            throw new IllegalArgumentException("source must not be null");
        }

        copyCompleteFrameStateFrom(source);
        for (int rowIndex = 0; rowIndex < source.mRows; rowIndex++) {
            copyRowFrom(source, rowIndex, rowIndex);
        }
    }

    void copyPersistentMetadataFrom(ScreenSnapshot source) {
        if (source == null) {
            throw new IllegalArgumentException("source must not be null");
        }

        System.arraycopy(source.mPalette, 0, mPalette, 0, mPalette.length);
        mCursorCol = source.mCursorCol;
        mCursorRow = source.mCursorRow;
        mCursorEnabled = source.mCursorEnabled;
        mCursorVisible = source.mCursorVisible;
        mCursorStyle = source.mCursorStyle;
        mReverseVideo = source.mReverseVideo;
        mModeBits = source.mModeBits;
        copySelectionFrom(source);
    }

    private void copySelectionFrom(ScreenSnapshot source) {
        mSelectionRevision = source.mSelectionRevision;
        mSelectionFlags = source.mSelectionFlags;
        mSelectionGestureState = source.mSelectionGestureState;
        mSelectionAnchorCol = source.mSelectionAnchorCol;
        mSelectionAnchorRow = source.mSelectionAnchorRow;
        mSelectionFocusCol = source.mSelectionFocusCol;
        mSelectionFocusRow = source.mSelectionFocusRow;
        if (!source.hasSelection()) {
            mSelectionRowCount = 0;
            return;
        }
        ensureSelectionRangeCapacity(source.mSelectionRowCount);
        mSelectionRowCount = source.mSelectionRowCount;
        if (mSelectionRowCount > 0) {
            System.arraycopy(source.mSelectionStartCols, 0, mSelectionStartCols, 0, mSelectionRowCount);
            System.arraycopy(source.mSelectionEndCols, 0, mSelectionEndCols, 0, mSelectionRowCount);
        }
    }

    private void ensureSelectionRangeCapacity(int count) {
        if (mSelectionStartCols.length >= count) {
            return;
        }
        mSelectionStartCols = new int[count];
        mSelectionEndCols = new int[count];
    }

    void copyFrameStateFrom(ScreenSnapshot source) {
        if (source == null) {
            throw new IllegalArgumentException("source must not be null");
        }

        ensureRowCapacity(source.mRows);
        copyDirtyRowsMetadataFrom(source);
        mBacking = source.mBacking;
        mTopRow = source.mTopRow;
        mRows = source.mRows;
        mColumns = source.mColumns;
        mRequiredBytes = 0;
        mFrameSequence = source.mFrameSequence;
        mMetadataFlags = source.mMetadataFlags;

        if ((source.mMetadataFlags & SNAPSHOT_METADATA_PALETTE) != 0) {
            System.arraycopy(source.mPalette, 0, mPalette, 0, mPalette.length);
        }
        if ((source.mMetadataFlags & SNAPSHOT_METADATA_RENDER) != 0) {
            mCursorCol = source.mCursorCol;
            mCursorRow = source.mCursorRow;
            mCursorEnabled = source.mCursorEnabled;
            mCursorVisible = source.mCursorVisible;
            mCursorStyle = source.mCursorStyle;
            mReverseVideo = source.mReverseVideo;
        }
        if ((source.mMetadataFlags & SNAPSHOT_METADATA_MODE_BITS) != 0) {
            mModeBits = source.mModeBits;
        }
        if ((source.mMetadataFlags & SNAPSHOT_METADATA_SELECTION) != 0) {
            copySelectionFrom(source);
        }
        if ((source.mMetadataFlags & SNAPSHOT_METADATA_IMAGES) != 0) {
            copyPlacementsFrom(source);
        } else if (mImageCount > 0) {
            // No images section: the previous placement list and payload store stay valid. Mark
            // the metadata so downstream code still knows an image layer exists.
            mMetadataFlags |= SNAPSHOT_METADATA_IMAGES;
        }
    }

    /**
     * Replace the visible placement list from a snapshot that carried an images section.
     *
     * <p>Pixel payloads are not copied here: {@link RenderFrameCache} hands the new payload
     * records to the session-scoped {@link KittyImagePayloadStore} right after this frame is
     * applied, so the reused staging pixel bytes are never retained by the render cache.</p>
     */
    private void copyPlacementsFrom(ScreenSnapshot source) {
        mImageCount = source.mImageCount;
        mPlacementsGeneration = source.mPlacementsGeneration;
        mImageInventoryGeneration = source.mImageInventoryGeneration;
        mImageInventoryValid = source.mImageInventoryValid;
        mLiveImageCount = source.mLiveImageCount;
        ensureLiveImageCapacity(mLiveImageCount);
        if (mLiveImageCount > 0) {
            System.arraycopy(source.mLiveImageIds, 0, mLiveImageIds, 0, mLiveImageCount);
        }
        ensureImageCapacity(mImageCount);
        if (mImageCount > 0) {
            System.arraycopy(source.mImagePlacements, 0, mImagePlacements, 0, mImageCount);
        } else {
            mImagePlacements = new ImagePlacement[0];
        }
    }

    void copyRowFrom(ScreenSnapshot source, int rowIndex) {
        copyRowFrom(source, rowIndex, rowIndex);
    }

    void copyRowFrom(ScreenSnapshot source, int sourceRowIndex, int targetRowIndex) {
        if (source == null) {
            throw new IllegalArgumentException("source must not be null");
        }
        if (sourceRowIndex < 0 || sourceRowIndex >= source.mRows) {
            throw new IllegalArgumentException("sourceRowIndex out of range: " + sourceRowIndex);
        }
        if (targetRowIndex < 0 || targetRowIndex >= source.mRows) {
            throw new IllegalArgumentException("targetRowIndex out of range: " + targetRowIndex);
        }

        ensureRowCapacity(source.mRows);
        RowSnapshot sourceRow = source.mRowsData[sourceRowIndex];
        RowSnapshot targetRow = mRowsData[targetRowIndex];
        if (sourceRow == targetRow) {
            // A row copied onto itself must keep its precomputed native summaries; beginNative()
            // clears them before the copy would read them back.
            return;
        }
        if (sourceRow.mHasCellLayout) {
            targetRow.beginNative(sourceRow.mCharsUsed, sourceRow.mColumns, sourceRow.mLineWrap, true);
            if (sourceRow.mCharsUsed > 0) {
                System.arraycopy(sourceRow.mText, 0, targetRow.mText, 0, sourceRow.mCharsUsed);
            }
            if (sourceRow.mColumns > 0) {
                System.arraycopy(sourceRow.mStyle, 0, targetRow.mStyle, 0, sourceRow.mColumns);
                System.arraycopy(sourceRow.mUnderlineColor, 0, targetRow.mUnderlineColor, 0, sourceRow.mColumns);
                System.arraycopy(sourceRow.mCellTextStart, 0, targetRow.mCellTextStart, 0, sourceRow.mColumns);
                System.arraycopy(sourceRow.mCellTextLength, 0, targetRow.mCellTextLength, 0, sourceRow.mColumns);
                System.arraycopy(sourceRow.mCellDisplayWidth, 0, targetRow.mCellDisplayWidth, 0, sourceRow.mColumns);
            }
            targetRow.mContentGeneration = sourceRow.mContentGeneration;
            targetRow.mContentHash = sourceRow.mContentHash;
            targetRow.mComplexCellLayout = sourceRow.mComplexCellLayout;
            targetRow.mBlankAndUniform = sourceRow.mBlankAndUniform;
            targetRow.mStyleUniformFrom = sourceRow.mStyleUniformFrom;
            return;
        }
        if (sourceRow.mNativeSummariesValid) {
            // Simple native row: one character per column, so no cell-layout arrays travel or
            // need copying. The native summaries were computed during validation.
            targetRow.beginNative(sourceRow.mCharsUsed, sourceRow.mColumns, sourceRow.mLineWrap, false);
            if (sourceRow.mCharsUsed > 0) {
                System.arraycopy(sourceRow.mText, 0, targetRow.mText, 0, sourceRow.mCharsUsed);
            }
            if (sourceRow.mColumns > 0) {
                System.arraycopy(sourceRow.mStyle, 0, targetRow.mStyle, 0, sourceRow.mColumns);
                System.arraycopy(sourceRow.mUnderlineColor, 0, targetRow.mUnderlineColor, 0, sourceRow.mColumns);
            }
            targetRow.mContentGeneration = sourceRow.mContentGeneration;
            targetRow.mContentHash = sourceRow.mContentHash;
            targetRow.mComplexCellLayout = false;
            targetRow.mBlankAndUniform = sourceRow.mBlankAndUniform;
            targetRow.mStyleUniformFrom = sourceRow.mStyleUniformFrom;
            return;
        }

        targetRow.setJava(sourceRow.mText, sourceRow.mCharsUsed, sourceRow.mStyle, sourceRow.mColumns, sourceRow.mLineWrap);
        if (sourceRow.mColumns > 0) {
            targetRow.ensureUnderlineColorCapacity(sourceRow.mColumns);
            System.arraycopy(sourceRow.mUnderlineColor, 0, targetRow.mUnderlineColor, 0, sourceRow.mColumns);
        }
        targetRow.mContentGeneration = sourceRow.mContentGeneration;
        targetRow.mContentHash = sourceRow.mContentHash;
    }

    private void copyCompleteFrameStateFrom(ScreenSnapshot source) {
        ensureRowCapacity(source.mRows);
        copyDirtyRowsMetadataFrom(source);
        copyPersistentMetadataFrom(source);
        mBacking = source.mBacking;
        mTopRow = source.mTopRow;
        mRows = source.mRows;
        mColumns = source.mColumns;
        mRequiredBytes = 0;
        mFrameSequence = source.mFrameSequence;
        mMetadataFlags = source.mMetadataFlags;
        if ((source.mMetadataFlags & SNAPSHOT_METADATA_IMAGES) != 0) {
            copyPlacementsFrom(source);
        }
        // A full frame without an images section preserves the previous placements. Native
        // resets/alternate-screen switches always send an empty section, so a genuine clear is
        // never mistaken for "unchanged".
    }

    private void copyDirtyRowsMetadataFrom(ScreenSnapshot source) {
        mFullRebuild = source.mFullRebuild;
        mDirtyRowCount = source.mDirtyRowCount;
        ensureDirtyRowCapacity(mDirtyRowCount);
        if (mDirtyRowCount > 0) {
            System.arraycopy(source.mDirtyRows, 0, mDirtyRows, 0, mDirtyRowCount);
        }
    }

    private void parseNativeSnapshot() {
        if (mRequiredBytes == 0) {
            ensureRowCapacity(mRows);
            mFullRebuild = false;
            mDirtyRowCount = 0;
            mMetadataFlags = 0;
            return;
        }

        ByteBuffer buffer = duplicateBuffer();
        buffer.position(0);
        buffer.limit(mRequiredBytes);

        // One set of typed views over the native-order backing bytes, reused for every row.
        // Only their positions move; creating a fresh view per row used to allocate five
        // temporary buffer objects for each dirty row of every frame.
        final ByteBuffer viewSource = buffer.duplicate().order(ByteOrder.nativeOrder());
        final ShortBuffer shortView = viewSource.asShortBuffer();
        final IntBuffer intView = viewSource.asIntBuffer();
        final LongBuffer longView = viewSource.asLongBuffer();
        final CharBuffer charView = viewSource.asCharBuffer();

        int magic = buffer.getInt();
        if (magic != NATIVE_SNAPSHOT_MAGIC) {
            throw new IllegalStateException("Unexpected native snapshot magic: 0x" + Integer.toHexString(magic));
        }

        int topRow = buffer.getInt();
        int rows = buffer.getInt();
        int columns = buffer.getInt();
        int flags = buffer.getInt();
        int dirtyRowCount = buffer.getInt();
        int metadataFlags = buffer.getInt();

        if (rows < 0) {
            throw new IllegalStateException("rows must be >= 0");
        }
        if (columns < 0) {
            throw new IllegalStateException("columns must be >= 0");
        }
        if (dirtyRowCount < 0 || dirtyRowCount > rows) {
            throw new IllegalStateException("Unexpected dirty row count: " + dirtyRowCount + " rows=" + rows);
        }

        int unknownMetadataFlags = metadataFlags & ~(SNAPSHOT_METADATA_PALETTE | SNAPSHOT_METADATA_RENDER | SNAPSHOT_METADATA_MODE_BITS | SNAPSHOT_METADATA_IMAGES | SNAPSHOT_METADATA_SELECTION);
        if (unknownMetadataFlags != 0) {
            throw new IllegalStateException("Unexpected native metadata flags: 0x" + Integer.toHexString(unknownMetadataFlags));
        }

        mTopRow = topRow;
        mRows = rows;
        mColumns = columns;
        mFullRebuild = (flags & SNAPSHOT_FLAG_FULL_REBUILD) != 0;
        mDirtyRowCount = dirtyRowCount;
        mMetadataFlags = metadataFlags;
        ensureRowCapacity(rows);
        ensureDirtyRowCapacity(dirtyRowCount);

        if ((metadataFlags & SNAPSHOT_METADATA_PALETTE) != 0) {
            for (int i = 0; i < NATIVE_PALETTE_LENGTH; i++) {
                mPalette[i] = buffer.getInt();
            }
        }

        if ((metadataFlags & SNAPSHOT_METADATA_RENDER) != 0) {
            mCursorCol = buffer.getInt();
            mCursorRow = buffer.getInt();
            mCursorStyle = buffer.getInt();
            mCursorEnabled = buffer.getInt() != 0;
            mCursorVisible = mCursorEnabled;
            mReverseVideo = buffer.getInt() != 0;
        }

        if ((metadataFlags & SNAPSHOT_METADATA_MODE_BITS) != 0) {
            mModeBits = buffer.getInt();
        }

        for (int i = 0; i < dirtyRowCount; i++) {
            int dirtyRow = buffer.getInt();
            if (dirtyRow < 0 || dirtyRow >= rows) {
                throw new IllegalStateException("Dirty row out of range: " + dirtyRow + " rows=" + rows);
            }
            mDirtyRows[i] = dirtyRow;
        }

        int payloadRowCount = mFullRebuild ? rows : dirtyRowCount;
        for (int payloadIndex = 0; payloadIndex < payloadRowCount; payloadIndex++) {
            int rowIndex = mFullRebuild ? payloadIndex : mDirtyRows[payloadIndex];

            // Align buffer position to 8-byte boundary at the start of every row.
            // The native Zig serializer pads each row start to an 8-byte boundary
            // so that all typed view buffers (IntBuffer, LongBuffer, etc.) are
            // aligned relative to the absolute backing direct-buffer address,
            // preventing SIGBUS on ARM and slow byte-by-byte fallbacks on all arches.
            buffer.position((buffer.position() + 7) & ~7);

            int charsUsed = buffer.getInt();
            int rowFlags = buffer.getInt();
            long contentHash = buffer.getLong();
            if (charsUsed < 0) {
                throw new IllegalStateException("charsUsed must be >= 0");
            }
            final int unknownRowFlags = rowFlags
                & ~(NATIVE_ROW_FLAG_LINE_WRAP | NATIVE_ROW_FLAG_CELL_LAYOUT);
            if (unknownRowFlags != 0) {
                throw new IllegalStateException("Unexpected native row flags: 0x"
                    + Integer.toHexString(unknownRowFlags));
            }
            final boolean lineWrap = (rowFlags & NATIVE_ROW_FLAG_LINE_WRAP) != 0;
            final boolean hasCellLayout = (rowFlags & NATIVE_ROW_FLAG_CELL_LAYOUT) != 0;

            RowSnapshot row = mRowsData[rowIndex];
            row.beginNative(charsUsed, columns, lineWrap, hasCellLayout);
            row.mContentHash = contentHash;

            if (hasCellLayout) {
                // Cell lengths (u16 array, 2-byte aligned) then display widths (u8 array).
                // Cell text starts are no longer on the wire: Zig writes cells sequentially,
                // so validateNativeRow derives start[0]=0, start[i]=start[i-1]+length[i-1]
                // in the same pass that validates the ranges.
                int lengthBytePos = buffer.position();
                shortView.position(lengthBytePos >>> 1);
                shortView.get(row.mCellTextLength, 0, columns);
                buffer.position(lengthBytePos + columns * 2);

                buffer.get(row.mCellDisplayWidth, 0, columns);

                // Align buffer position to 8-byte boundary before the styles array.
                buffer.position((buffer.position() + 7) & ~7);
            } else {
                if (charsUsed != columns) {
                    throw new IllegalStateException("Simple native row " + rowIndex
                        + " has charsUsed=" + charsUsed + " columns=" + columns);
                }
            }

            // Bulk read contiguous Cell Styles (u64 array, 8-byte aligned).
            int styleBytePos = buffer.position();
            longView.position(styleBytePos >>> 3);
            longView.get(row.mStyle, 0, columns);
            buffer.position(styleBytePos + columns * 8);

            // Bulk read contiguous Cell Underline Colours (u32 array, 4-byte aligned).
            int underlineBytePos = buffer.position();
            intView.position(underlineBytePos >>> 2);
            intView.get(row.mUnderlineColor, 0, columns);
            buffer.position(underlineBytePos + columns * 4);

            // Bulk read UTF-16 characters (u16 array, 2-byte aligned).
            int textBytePos = buffer.position();
            charView.position(textBytePos >>> 1);
            charView.get(row.mText, 0, charsUsed);
            buffer.position(textBytePos + charsUsed * 2);

            // Validate cell layout bounds and derive the renderer summaries from this walk,
            // so the main-thread row copy does not have to scan text/style/underline again.
            if (hasCellLayout) {
                validateNativeRow(rowIndex, charsUsed, columns, row);
            } else {
                validateSimpleNativeRow(rowIndex, charsUsed, columns, row);
            }
            // Assign the content-addressed identity only after the whole row is in place; the
            // identity is shared by equal content across viewport slots and across frames.
            row.mContentGeneration = RowContentIdentityCache.intern(row, contentHash);
        }

        mImagePayloadCount = 0;
        mImagePayloadSection = null;
        if ((metadataFlags & SNAPSHOT_METADATA_SELECTION) != 0) {
            parseSelectionSection(buffer);
        }
        if ((metadataFlags & SNAPSHOT_METADATA_IMAGES) != 0) {
            parseImageSection(buffer);
        }
        // Without an images section the previous placements and payloads are kept verbatim.
    }

    private void parseSelectionSection(ByteBuffer buffer) {
        buffer.position((buffer.position() + 7) & ~7);
        if (buffer.remaining() < 36) {
            throw new IllegalStateException("Truncated selection section: remaining=" + buffer.remaining());
        }
        long revision = buffer.getLong();
        int flags = buffer.getInt();
        int gestureState = buffer.getInt();
        int anchorCol = buffer.getInt();
        int anchorRow = buffer.getInt();
        int focusCol = buffer.getInt();
        int focusRow = buffer.getInt();
        int rowCount = buffer.getInt();
        if (rowCount < 0 || rowCount > mRows) {
            throw new IllegalStateException("Invalid selection row count: " + rowCount + " rows=" + mRows);
        }
        if ((long) rowCount * 8L > buffer.remaining()) {
            throw new IllegalStateException("Selection ranges exceed snapshot bytes: rows=" + rowCount);
        }
        if ((flags & SELECTION_FLAG_PRESENT) == 0) {
            buffer.position(buffer.position() + rowCount * 8);
            rowCount = 0;
        } else {
            ensureSelectionRangeCapacity(rowCount);
            for (int i = 0; i < rowCount; i++) {
                mSelectionStartCols[i] = buffer.getInt();
                mSelectionEndCols[i] = buffer.getInt();
            }
        }
        mSelectionRevision = revision;
        mSelectionFlags = flags;
        mSelectionGestureState = gestureState;
        mSelectionAnchorCol = anchorCol;
        mSelectionAnchorRow = anchorRow;
        mSelectionFocusCol = focusCol;
        mSelectionFocusRow = focusRow;
        mSelectionRowCount = rowCount;
    }

    private void parseImageSection(ByteBuffer buffer) {
        buffer.position((buffer.position() + 7) & ~7);
        int placementCount = buffer.getInt();
        int payloadCount = buffer.getInt();
        long placementsGeneration = buffer.getLong();
        long inventoryGeneration = buffer.getLong();
        int liveImageCount = buffer.getInt();
        // Reserved/padding word; keep the section layout 8-byte aligned.
        buffer.getInt();
        if (placementCount < 0) {
            throw new IllegalStateException("Invalid image placement count: " + placementCount);
        }
        if (payloadCount < 0) {
            throw new IllegalStateException("Invalid image payload count: " + payloadCount);
        }
        if (liveImageCount < 0) {
            throw new IllegalStateException("Invalid live image count: " + liveImageCount);
        }

        // Guard against corrupt counts before allocating: each record has a fixed wire size and
        // must fit in the bytes that remain. No artificial 4096 limit is imposed.
        long headerBytes = (long) placementCount * IMAGE_PLACEMENT_BYTES
            + (long) payloadCount * IMAGE_PAYLOAD_RECORD_BYTES
            + (long) liveImageCount * Integer.BYTES;
        if (headerBytes > buffer.remaining()) {
            throw new IllegalStateException("Image section counts exceed snapshot bytes: placements="
                + placementCount + " payloads=" + payloadCount + " live=" + liveImageCount
                + " remaining=" + buffer.remaining());
        }

        mImageCount = placementCount;
        mPlacementsGeneration = placementsGeneration;
        mImageInventoryGeneration = inventoryGeneration;
        mImageInventoryValid = true;
        ensureImageCapacity(placementCount);
        for (int i = 0; i < placementCount; i++) {
            int imageId = buffer.getInt();
            int placementId = buffer.getInt();
            long imageGeneration = buffer.getLong();
            int x = buffer.getInt();
            int y = buffer.getInt();
            int cols = buffer.getInt();
            int rows = buffer.getInt();
            int offsetX = buffer.getInt();
            int offsetY = buffer.getInt();
            int destWidth = buffer.getInt();
            int destHeight = buffer.getInt();
            int sourceX = buffer.getInt();
            int sourceY = buffer.getInt();
            int sourceWidth = buffer.getInt();
            int sourceHeight = buffer.getInt();
            int imageWidth = buffer.getInt();
            int imageHeight = buffer.getInt();
            int pixelFormat = buffer.getInt();
            int layer = buffer.get() & 0xFF;
            buffer.position(buffer.position() + 3);
            int z = buffer.getInt();
            // Tail padding to sizeof(SnapshotImagePlacement).
            buffer.getInt();
            mImagePlacements[i] = new ImagePlacement(imageId, placementId, imageGeneration,
                x, y, cols, rows, offsetX, offsetY, destWidth, destHeight,
                sourceX, sourceY, sourceWidth, sourceHeight, imageWidth, imageHeight,
                pixelFormat, layer, z);
        }

        ensurePayloadCapacity(payloadCount);
        for (int i = 0; i < payloadCount; i++) {
            int imageId = buffer.getInt();
            int transportFormat = buffer.getInt();
            int width = buffer.getInt();
            int height = buffer.getInt();
            long imageGeneration = buffer.getLong();
            int offsetInSection = buffer.getInt();
            int length = buffer.getInt();
            mImagePayloads[i] = new ImagePayload(imageId, imageGeneration, transportFormat,
                width, height, offsetInSection, length);
        }
        mImagePayloadCount = payloadCount;

        mLiveImageCount = liveImageCount;
        ensureLiveImageCapacity(liveImageCount);
        for (int i = 0; i < liveImageCount; i++) {
            mLiveImageIds[i] = buffer.getInt();
        }
        if (liveImageCount > 1) {
            Arrays.sort(mLiveImageIds, 0, liveImageCount);
        }

        buffer.position((buffer.position() + 7) & ~7);
        int pixelBytes = buffer.remaining();
        if (pixelBytes > 0) {
            ByteBuffer source = buffer.slice();
            source.order(ByteOrder.nativeOrder());
            mImagePayloadSection = source;
        }
        for (int i = 0; i < payloadCount; i++) {
            ImagePayload payload = mImagePayloads[i];
            if (payload.offsetInSection < 0 || payload.length < 0
                || (long) payload.offsetInSection + payload.length > pixelBytes) {
                // Corrupt record: drop it instead of failing the whole frame. Native will resend
                // the image the next time the payload store asks for it.
                GhosttyLog.warn("Dropping out-of-range image payload id=" + payload.imageId
                    + " offset=" + payload.offsetInSection + " length=" + payload.length
                    + " bytes=" + pixelBytes);
                mImagePayloads[i] = new ImagePayload(payload.imageId, payload.imageGeneration,
                    payload.transportFormat, payload.width, payload.height, 0, 0);
            }
        }
    }

    private void ensureImageCapacity(int count) {
        if (mImagePlacements.length >= count) {
            return;
        }
        mImagePlacements = new ImagePlacement[count];
    }

    private void ensureLiveImageCapacity(int count) {
        if (mLiveImageIds.length >= count) {
            return;
        }
        mLiveImageIds = new int[count];
    }

    private void ensurePayloadCapacity(int count) {
        if (mImagePayloads.length >= count) {
            return;
        }
        mImagePayloads = new ImagePayload[count];
    }

    private void ensureRowCapacity(int rows) {
        if (mRowsData.length >= rows) {
            return;
        }

        RowSnapshot[] newRowsData = new RowSnapshot[rows];
        System.arraycopy(mRowsData, 0, newRowsData, 0, mRowsData.length);
        for (int i = mRowsData.length; i < rows; i++) {
            newRowsData[i] = new RowSnapshot();
        }
        mRowsData = newRowsData;
    }

    private void ensureDirtyRowCapacity(int dirtyRowCount) {
        if (mDirtyRows.length >= dirtyRowCount) {
            return;
        }

        mDirtyRows = new int[dirtyRowCount];
    }

    /**
     * Validate a complex native cell layout and populate the renderer summaries on {@code row}:
     * whether any column is more than one character wide or occupies a display width other than
     * one, whether every cell is a space under one style/underline colour, and the first column
     * of the uniform style/underline suffix. Reconstructs {@code cellTextStart} from the
     * sequential cell lengths on the wire; never reads it from the snapshot bytes.
     */
    private void validateNativeRow(int rowIndex, int charsUsed, int columns, RowSnapshot row) {
        final int[] cellTextStart = row.mCellTextStart;
        final short[] cellTextLength = row.mCellTextLength;
        final byte[] cellDisplayWidth = row.mCellDisplayWidth;
        final char[] text = row.mText;
        final long[] style = row.mStyle;
        final int[] underlineColor = row.mUnderlineColor;
        boolean complex = false;
        boolean blankAndUniform = true;
        int styleUniformFrom = 0;
        long previousStyle = 0;
        int previousUnderline = 0;
        int textStart = 0;
        for (int column = 0; column < columns; column++) {
            final int textLength = cellTextLength[column] & 0xFFFF;
            final int displayWidth = cellDisplayWidth[column] & 0xFF;
            if (displayWidth > 2) {
                throw new IllegalStateException("Native row " + rowIndex + " column " + column
                    + " has invalid displayWidth=" + displayWidth);
            }
            // Native layout invariant: an empty/zero-width cell (wide spacer) carries no text,
            // and every visible cell carries at least one char. Enforcing it here keeps the
            // renderer's spacer branch and cluster-walk assumptions consistent.
            if ((displayWidth == 0) != (textLength == 0)) {
                throw new IllegalStateException("Native row " + rowIndex + " column " + column
                    + " has mismatched displayWidth=" + displayWidth + " length=" + textLength);
            }
            if (textLength > charsUsed - textStart) {
                throw new IllegalStateException("Native row " + rowIndex + " column " + column
                    + " has invalid text range start=" + textStart + " length=" + textLength
                    + " charsUsed=" + charsUsed);
            }
            cellTextStart[column] = textStart;
            if (textLength != 1 || displayWidth != 1) {
                complex = true;
            } else if (!complex && blankAndUniform && text[textStart] != ' ') {
                blankAndUniform = false;
            }
            // Track the uniform style/underline suffix for every row, complex or not, so the
            // renderer's row-wide style fast path is valid for native complex rows too.
            final long currentStyle = style[column];
            final int currentUnderline = underlineColor[column];
            if (column > 0 && (currentStyle != previousStyle
                    || currentUnderline != previousUnderline)) {
                styleUniformFrom = column;
            }
            previousStyle = currentStyle;
            previousUnderline = currentUnderline;
            textStart += textLength;
        }
        if (textStart != charsUsed) {
            throw new IllegalStateException("Native row " + rowIndex + " cell layout covers "
                + textStart + " chars, expected " + charsUsed);
        }
        row.mComplexCellLayout = complex;
        row.mBlankAndUniform = !complex && blankAndUniform && styleUniformFrom == 0;
        row.mStyleUniformFrom = styleUniformFrom;
        row.mNativeSummariesValid = true;
    }

    /** Validate a simple native row (one char per column, no cell-layout arrays on the wire). */
    private void validateSimpleNativeRow(int rowIndex, int charsUsed, int columns,
                                         RowSnapshot row) {
        if (charsUsed != columns) {
            throw new IllegalStateException("Simple native row " + rowIndex
                + " has charsUsed=" + charsUsed + " columns=" + columns);
        }
        final char[] text = row.mText;
        final long[] style = row.mStyle;
        final int[] underlineColor = row.mUnderlineColor;
        boolean blankAndUniform = true;
        int styleUniformFrom = 0;
        long previousStyle = 0;
        int previousUnderline = 0;
        for (int column = 0; column < columns; column++) {
            if (blankAndUniform && text[column] != ' ') {
                blankAndUniform = false;
            }
            final long currentStyle = style[column];
            final int currentUnderline = underlineColor[column];
            if (column > 0 && (currentStyle != previousStyle
                    || currentUnderline != previousUnderline)) {
                styleUniformFrom = column;
            }
            previousStyle = currentStyle;
            previousUnderline = currentUnderline;
        }
        row.mComplexCellLayout = false;
        row.mBlankAndUniform = blankAndUniform && styleUniformFrom == 0;
        row.mStyleUniformFrom = styleUniformFrom;
        row.mNativeSummariesValid = true;
    }

    public static final class RowSnapshot {

        public RowSnapshot() {
        }

        private char[] mText = new char[0];
        private long[] mStyle = new long[0];
        /** Parallel underline colours (palette index or ARGB); meaningful only with the style bit. */
        private int[] mUnderlineColor = new int[0];
        private int[] mCellTextStart = new int[0];
        private short[] mCellTextLength = new short[0];
        private byte[] mCellDisplayWidth = new byte[0];
        private int mCharsUsed;
        private int mColumns;
        private boolean mLineWrap;
        private boolean mHasCellLayout;
        /**
         * True for rows parsed from a native snapshot. Rows parsed from native then use the
         * worker-computed {@link #mBlankAndUniform} and {@link #mStyleUniformFrom} directly
         * instead of rescanning text/style on the UI thread.
         */
        private boolean mNativeSummariesValid;
        /** True when any native cell layout entry has length != 1 or display width != 1. */
        private boolean mComplexCellLayout;
        /** Native renderer summary: every cell is a space under one style and underline colour. */
        private boolean mBlankAndUniform;
        /** Native renderer summary: first column of the uniform style/underline suffix. */
        private int mStyleUniformFrom;
        private long mContentGeneration;
        private long mContentHash;

        private void setJava(char[] text, int charsUsed, long[] style, int columns, boolean lineWrap) {
            if (text == null) {
                throw new IllegalArgumentException("text must not be null");
            }
            if (style == null) {
                throw new IllegalArgumentException("style must not be null");
            }
            if (charsUsed < 0 || charsUsed > text.length) {
                throw new IllegalArgumentException("charsUsed out of range: " + charsUsed);
            }
            if (columns < 0 || columns > style.length) {
                throw new IllegalArgumentException("columns out of range: " + columns);
            }

            ensureTextCapacity(charsUsed);
            ensureStyleCapacity(columns);
            ensureUnderlineColorCapacity(columns);
            if (charsUsed > 0) {
                System.arraycopy(text, 0, mText, 0, charsUsed);
            }
            if (columns > 0) {
                System.arraycopy(style, 0, mStyle, 0, columns);
                java.util.Arrays.fill(mUnderlineColor, 0, columns, 0);
            }
            mCharsUsed = charsUsed;
            mColumns = columns;
            mLineWrap = lineWrap;
            mHasCellLayout = false;
            mNativeSummariesValid = false;
            mComplexCellLayout = false;
            mBlankAndUniform = false;
            mStyleUniformFrom = 0;
            markMutated();
        }

        private void beginNative(int charsUsed, int columns, boolean lineWrap, boolean hasCellLayout) {
            if (charsUsed < 0) {
                throw new IllegalArgumentException("charsUsed must be >= 0");
            }
            if (columns < 0) {
                throw new IllegalArgumentException("columns must be >= 0");
            }

            ensureTextCapacity(charsUsed);
            ensureStyleCapacity(columns);
            ensureUnderlineColorCapacity(columns);
            if (hasCellLayout) {
                ensureCellLayoutCapacity(columns);
            }
            mCharsUsed = charsUsed;
            mColumns = columns;
            mLineWrap = lineWrap;
            mHasCellLayout = hasCellLayout;
            mNativeSummariesValid = true;
            mComplexCellLayout = false;
            mBlankAndUniform = false;
            mStyleUniformFrom = 0;
            // The caller assigns the content-addressed generation after parsing the whole row;
            // parseNativeSnapshot() and copyRowFrom() always overwrite mContentGeneration.
        }

        public char[] getText() {
            return mText;
        }

        public int getCharsUsed() {
            return mCharsUsed;
        }

        public int getColumns() {
            return mColumns;
        }

        public long getStyle(int column) {
            if (column < 0 || column >= mColumns) {
                throw new IllegalArgumentException("column out of range: " + column);
            }

            return mStyle[column];
        }

        /** Backing style array, for bulk copies inside the terminal package. */
        long[] getStyleArray() {
            return mStyle;
        }

        int[] getCellTextStartArray() {
            return mCellTextStart;
        }

        short[] getCellTextLengthArray() {
            return mCellTextLength;
        }

        byte[] getCellDisplayWidthArray() {
            return mCellDisplayWidth;
        }

        public int getUnderlineColor(int column) {
            if (column < 0 || column >= mColumns) {
                throw new IllegalArgumentException("column out of range: " + column);
            }

            return mUnderlineColor[column];
        }

        /** Backing underline-colour array, for bulk copies inside the terminal package. */
        int[] getUnderlineColorArray() {
            return mUnderlineColor;
        }

        public boolean hasCellLayout() {
            return mHasCellLayout;
        }

        /** Whether the validated native cell layout has any non-single-character or non-width-1 cell. */
        boolean hasComplexCellLayout() {
            return mComplexCellLayout;
        }

        /** Precomputed native summary consumed by {@code TerminalRow.copyFromSnapshot()}. */
        boolean isBlankAndUniformSummary() {
            return mBlankAndUniform;
        }

        /** Precomputed native summary consumed by {@code TerminalRow.copyFromSnapshot()}. */
        int getStyleUniformFromSummary() {
            return mStyleUniformFrom;
        }

        /** True for rows parsed from native, including simple rows without cell layout arrays. */
        boolean hasNativeRowSummaries() {
            return mNativeSummariesValid;
        }

        public int getCellTextStart(int column) {
            if (column < 0 || column >= mColumns) {
                throw new IllegalArgumentException("column out of range: " + column);
            }

            return mCellTextStart[column];
        }

        public int getCellTextLength(int column) {
            if (column < 0 || column >= mColumns) {
                throw new IllegalArgumentException("column out of range: " + column);
            }

            return mCellTextLength[column] & 0xFFFF;
        }

        public int getCellDisplayWidth(int column) {
            if (column < 0 || column >= mColumns) {
                throw new IllegalArgumentException("column out of range: " + column);
            }

            return mCellDisplayWidth[column] & 0xFF;
        }

        public boolean isLineWrap() {
            return mLineWrap;
        }

        public long getContentGeneration() {
            return mContentGeneration;
        }

        public long getContentHash() {
            return mContentHash;
        }

        private void ensureTextCapacity(int size) {
            if (mText.length >= size) {
                return;
            }

            mText = new char[size];
        }

        private void ensureStyleCapacity(int size) {
            if (mStyle.length >= size) {
                return;
            }

            mStyle = new long[size];
        }

        private void ensureUnderlineColorCapacity(int size) {
            if (mUnderlineColor.length >= size) {
                return;
            }

            mUnderlineColor = new int[size];
        }

        private void ensureCellLayoutCapacity(int size) {
            if (mCellTextStart.length < size) {
                mCellTextStart = new int[size];
            }
            if (mCellTextLength.length < size) {
                mCellTextLength = new short[size];
            }
            if (mCellDisplayWidth.length < size) {
                mCellDisplayWidth = new byte[size];
            }
        }

        private void markMutated() {
            mContentGeneration = NEXT_ROW_GENERATION.getAndIncrement();
        }
    }

    /**
     * One visible Kitty image placement. Field names follow Ghostty's
     * {@code RenderState.ImagePlacement}: {@code x/y} are viewport cells, {@code offsetX/Y} and
     * {@code destWidthPx/HeightPx} are terminal pixels, {@code source*} are image pixels and
     * {@code layer} is {@link #LAYER_BELOW_BACKGROUND}, {@link #LAYER_BELOW_TEXT} or
     * {@link #LAYER_ABOVE_TEXT}.
     */
    public static final class ImagePlacement {
        public static final int LAYER_BELOW_BACKGROUND = 0;
        public static final int LAYER_BELOW_TEXT = 1;
        public static final int LAYER_ABOVE_TEXT = 2;

        public final int imageId;
        public final int placementId;
        public final long imageGeneration;
        /** Viewport column of the top-left cell; can be negative. */
        public final int viewportCol;
        /** Viewport row of the top-left cell; can be negative. */
        public final int viewportRow;
        public final int colSpan;
        public final int rowSpan;
        /** Pixel offset within the top-left cell, in terminal pixels. */
        public final int offsetX;
        public final int offsetY;
        /** Draw size in terminal pixels. */
        public final int destWidthPx;
        public final int destHeightPx;
        /** Source crop in image pixels. */
        public final int sourceX;
        public final int sourceY;
        public final int sourceWidth;
        public final int sourceHeight;
        public final int imageWidth;
        public final int imageHeight;
        public final int pixelFormat;
        public final int layer;
        public final int zIndex;

        ImagePlacement(int imageId, int placementId, long imageGeneration, int viewportCol,
                       int viewportRow, int colSpan, int rowSpan, int offsetX, int offsetY,
                       int destWidthPx, int destHeightPx, int sourceX, int sourceY,
                       int sourceWidth, int sourceHeight, int imageWidth, int imageHeight,
                       int pixelFormat, int layer, int zIndex) {
            this.imageId = imageId;
            this.placementId = placementId;
            this.imageGeneration = imageGeneration;
            this.viewportCol = viewportCol;
            this.viewportRow = viewportRow;
            this.colSpan = colSpan;
            this.rowSpan = rowSpan;
            this.offsetX = offsetX;
            this.offsetY = offsetY;
            this.destWidthPx = destWidthPx;
            this.destHeightPx = destHeightPx;
            this.sourceX = sourceX;
            this.sourceY = sourceY;
            this.sourceWidth = sourceWidth;
            this.sourceHeight = sourceHeight;
            this.imageWidth = imageWidth;
            this.imageHeight = imageHeight;
            this.pixelFormat = pixelFormat;
            this.layer = layer;
            this.zIndex = zIndex;
        }

        public boolean isUnderlay() {
            return layer == LAYER_BELOW_BACKGROUND || layer == LAYER_BELOW_TEXT;
        }
    }

    /** A payload record carried by a native snapshot. Pixels live in the payload section. */
    public static final class ImagePayload {
        public final int imageId;
        public final long imageGeneration;
        public final int transportFormat;
        public final int width;
        public final int height;
        public final int offsetInSection;
        public final int length;

        ImagePayload(int imageId, long imageGeneration, int transportFormat, int width,
                     int height, int offsetInSection, int length) {
            this.imageId = imageId;
            this.imageGeneration = imageGeneration;
            this.transportFormat = transportFormat;
            this.width = width;
            this.height = height;
            this.offsetInSection = offsetInSection;
            this.length = length;
        }
    }
}
