package com.termux.terminal;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Lightweight visible-viewport OSC 8 link metadata parsed from a native direct buffer.
 *
 * <p>Each segment already carries the resolved synthetic underline colour (or the skip flag
 * when the cell has a real underline), so the Canvas overlay never reads terminal rows.</p>
 */
public final class ViewportLinkSnapshot {

    public static final int DEFAULT_CAPACITY_BYTES = 256 * 1024;
    public static final int FLAG_SKIP_UNDERLINE = 1 << 0;

    private static final int NATIVE_MAGIC = 0x54474c32;
    private static final int HEADER_BYTES = 6 * 4;
    private static final int RECORD_BYTES = 7 * 4;
    private static final Segment[] EMPTY_SEGMENTS = new Segment[0];

    private long mFrameSequence;
    private int mTopRow;
    private int mRows;
    private int mColumns;
    private Segment[] mSegments = EMPTY_SEGMENTS;

    public ViewportLinkSnapshot() {
    }

    private ViewportLinkSnapshot(long frameSequence, int topRow, int rows, int columns,
                                 Segment[] segments) {
        mFrameSequence = frameSequence;
        mTopRow = topRow;
        mRows = rows;
        mColumns = columns;
        mSegments = segments.length == 0 ? EMPTY_SEGMENTS : segments.clone();
    }

    public static ViewportLinkSnapshot create(long frameSequence, int topRow, int rows, int columns,
                                              Segment[] segments) {
        return new ViewportLinkSnapshot(frameSequence, topRow, rows, columns, segments);
    }

    public static ViewportLinkSnapshot createEmpty(long frameSequence, int topRow, int rows,
                                                   int columns) {
        return new ViewportLinkSnapshot(frameSequence, topRow, rows, columns, EMPTY_SEGMENTS);
    }

    void release() {
        mFrameSequence = 0;
        mSegments = EMPTY_SEGMENTS;
    }

    void setFrameSequence(long frameSequence) {
        mFrameSequence = frameSequence;
    }

    void copyContentFrom(ViewportLinkSnapshot source) {
        if (source == null) {
            throw new IllegalArgumentException("source must not be null");
        }
        mFrameSequence = source.mFrameSequence;
        mTopRow = source.mTopRow;
        mRows = source.mRows;
        mColumns = source.mColumns;
        mSegments = source.mSegments;
    }

    /** Parse a native fill result; returns null for invalid or truncated buffers. */
    static ViewportLinkSnapshot parse(ByteBuffer buffer, int bytes) {
        if (bytes < HEADER_BYTES || buffer.capacity() < bytes) {
            return null;
        }
        buffer.position(0);
        buffer.limit(bytes);
        final int magic = buffer.getInt();
        if (magic != NATIVE_MAGIC) {
            return null;
        }
        final int topRow = buffer.getInt();
        final int rows = buffer.getInt();
        final int columns = buffer.getInt();
        final int segmentCount = buffer.getInt();
        final int stringTableBytes = buffer.getInt();
        if (rows <= 0 || columns <= 0 || segmentCount < 0 || stringTableBytes < 0) {
            return null;
        }
        if ((long) HEADER_BYTES + (long) segmentCount * RECORD_BYTES + stringTableBytes != bytes) {
            return null;
        }

        int[] rowsBySegment = new int[segmentCount];
        int[] startColumns = new int[segmentCount];
        int[] endColumns = new int[segmentCount];
        int[] stringOffsets = new int[segmentCount];
        int[] stringLengths = new int[segmentCount];
        int[] flags = new int[segmentCount];
        int[] underlineColors = new int[segmentCount];

        boolean valid = true;
        for (int index = 0; index < segmentCount; index++) {
            int row = buffer.getInt();
            int start = buffer.getInt();
            int end = buffer.getInt();
            int offset = buffer.getInt();
            int length = buffer.getInt();
            int flag = buffer.getInt();
            int color = buffer.getInt();
            if (row < 0 || row >= rows || start < 0 || start >= columns
                || end <= start || end > columns
                || offset < 0 || offset > stringTableBytes
                || length < 0 || offset > stringTableBytes - length) {
                valid = false;
                break;
            }
            rowsBySegment[index] = row;
            startColumns[index] = start;
            endColumns[index] = end;
            stringOffsets[index] = offset;
            stringLengths[index] = length;
            flags[index] = flag;
            underlineColors[index] = color;
        }
        if (!valid) {
            return null;
        }

        byte[] stringTable = new byte[stringTableBytes];
        buffer.get(stringTable);

        Segment[] segments = segmentCount == 0 ? EMPTY_SEGMENTS : new Segment[segmentCount];
        for (int index = 0; index < segmentCount; index++) {
            String url = new String(stringTable, stringOffsets[index], stringLengths[index],
                StandardCharsets.UTF_8);
            segments[index] = new Segment(rowsBySegment[index], startColumns[index],
                endColumns[index], url, TerminalLinkSource.SOURCE_OSC8,
                flags[index], underlineColors[index]);
        }
        return new ViewportLinkSnapshot(0L, topRow, rows, columns, segments);
    }

    public long getFrameSequence() {
        return mFrameSequence;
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

    public int getSegmentCount() {
        return mSegments.length;
    }

    public Segment getSegment(int index) {
        if (index < 0 || index >= mSegments.length) {
            throw new IllegalArgumentException("segment index out of range: " + index);
        }
        return mSegments[index];
    }

    /** Finds the link covering {@code column} on the absolute terminal row {@code absoluteRow}. */
    public Segment findAt(int absoluteRow, int column) {
        int rowIndex = absoluteRow - mTopRow;
        if (rowIndex < 0 || rowIndex >= mRows || column < 0 || column >= mColumns) {
            return null;
        }
        for (Segment segment : mSegments) {
            if (segment.mRow == rowIndex
                && column >= segment.mStartColumn
                && column < segment.mEndColumnExclusive) {
                return segment;
            }
        }
        return null;
    }

    /** Compares visible link content while deliberately ignoring publication sequence. */
    public boolean hasSameContent(ViewportLinkSnapshot other) {
        if (other == null
            || mTopRow != other.mTopRow
            || mRows != other.mRows
            || mColumns != other.mColumns
            || mSegments.length != other.mSegments.length) {
            return false;
        }
        for (int index = 0; index < mSegments.length; index++) {
            Segment current = mSegments[index];
            Segment candidate = other.mSegments[index];
            if (current.mRow != candidate.mRow
                || current.mStartColumn != candidate.mStartColumn
                || current.mEndColumnExclusive != candidate.mEndColumnExclusive
                || current.mSource != candidate.mSource
                || current.mFlags != candidate.mFlags
                || current.mUnderlineColor != candidate.mUnderlineColor
                || !current.mUrl.equals(candidate.mUrl)) {
                return false;
            }
        }
        return true;
    }

    /** True when this link snapshot belongs to the same publication as {@code state}. */
    public boolean isCompatibleWith(TerminalLiveState state) {
        return state != null && mFrameSequence != 0L && mFrameSequence == state.frameSequence;
    }

    public static final class Segment {
        private final int mRow;
        private final int mStartColumn;
        private final int mEndColumnExclusive;
        private final String mUrl;
        private final int mSource;
        private final int mFlags;
        private final int mUnderlineColor;

        public Segment(int row, int startColumn, int endColumnExclusive, String url) {
            this(row, startColumn, endColumnExclusive, url, TerminalLinkSource.SOURCE_OSC8, 0, 0);
        }

        public Segment(int row, int startColumn, int endColumnExclusive, String url, int source,
                       int flags, int underlineColor) {
            if (row < 0 || startColumn < 0 || endColumnExclusive <= startColumn || url == null) {
                throw new IllegalArgumentException("invalid link segment");
            }
            mRow = row;
            mStartColumn = startColumn;
            mEndColumnExclusive = endColumnExclusive;
            mUrl = url;
            mSource = source;
            mFlags = flags;
            mUnderlineColor = underlineColor;
        }

        public int getRow() {
            return mRow;
        }

        public int getStartColumn() {
            return mStartColumn;
        }

        public int getEndColumnExclusive() {
            return mEndColumnExclusive;
        }

        public String getUrl() {
            return mUrl;
        }

        public int getSource() {
            return mSource;
        }

        public int getFlags() {
            return mFlags;
        }

        public int getUnderlineColor() {
            return mUnderlineColor;
        }
    }
}
