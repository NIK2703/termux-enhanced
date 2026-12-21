package com.termux.view.support;

/**
 * Adapter between the AOSP pixel models and the terminal's quantized row space.
 *
 * <p>The terminal can only display whole rows, so its visible position is an integer top row.
 * Pixel-sized input (finger drag, mouse wheel, AOSP {@code OverScroller} fling frames) is
 * accumulated here until it completes a row; the unfinished part stays as a signed remainder in
 * {@code (-rowHeight, rowHeight)}. Positive displacement scrolls towards the live bottom
 * (increasing top row), negative scrolls into history.</p>
 *
 * <p>This holds no continuous scroll position: {@code mTopRow} remains the only visible position.
 * Sharing this one accumulator between drag, wheel and fling keeps every input channel on the same
 * row quantization and lets a fling pick up the remainder the drag left without a snap or a lost
 * row. The other helpers mirror the list policy AOSP applies around the pixel offset: the touch
 * slop correction, clamping the offset at the list bounds, and rounding fling bounds so the
 * integer-pixel {@code OverScroller} can still reach the edge row on a fractional-pitch grid.</p>
 */
public final class QuantizedScroll {

    private float mRemainderPx;

    public float remainderPx() {
        return mRemainderPx;
    }

    public void clear() {
        mRemainderPx = 0f;
    }

    /**
     * Drop a remainder that is not a finite value strictly inside {@code (-rowHeight, rowHeight)}.
     * A geometry change can leave pixels measured on the previous row pitch; a stale value would
     * invalidate the fling bounds, so callers sanitize before starting a fling.
     */
    public void sanitizeRemainder(float rowHeight) {
        if (!(rowHeight > 0f) || Float.isNaN(rowHeight) || Float.isInfinite(rowHeight)) {
            return;
        }
        if (!(mRemainderPx > -rowHeight && mRemainderPx < rowHeight)) {
            mRemainderPx = 0f;
        }
    }

    /**
     * Quantize a total pixel displacement measured from the current row step, replacing the
     * pending remainder. This is the drag/wheel path's existing convention: callers pass the
     * whole displacement since the last applied row.
     */
    public int quantizeTotal(float totalPx, float rowHeight) {
        if (!(rowHeight > 0f) || Float.isNaN(rowHeight) || Float.isInfinite(rowHeight)
                || Float.isNaN(totalPx) || Float.isInfinite(totalPx)) {
            return 0;
        }
        final int rows = (int) (totalPx / rowHeight);
        mRemainderPx = boundedRemainder(totalPx - rows * rowHeight, rowHeight);
        return rows;
    }

    /** Add a pixel increment to the pending remainder and return the whole rows it completes. */
    public int step(float deltaPx, float rowHeight) {
        if (Float.isNaN(deltaPx) || Float.isInfinite(deltaPx)) {
            return 0;
        }
        return quantizeTotal(mRemainderPx + deltaPx, rowHeight);
    }

    /**
     * Increment variant for the integer {@code OverScroller} displacement. Kept separate so a
     * fling frame does not have to build a float sum on the caller side and so the remainder is
     * updated with the same float arithmetic the fling bounds use when validating the edge.
     */
    public int step(int deltaPx, float rowHeight) {
        if (!(rowHeight > 0f) || Float.isNaN(rowHeight) || Float.isInfinite(rowHeight)) {
            return 0;
        }
        float remainder = mRemainderPx;
        if (Float.isNaN(remainder) || Float.isInfinite(remainder)) {
            remainder = 0f;
        }
        final float total = remainder + deltaPx;
        final int rows = (int) (total / rowHeight);
        mRemainderPx = boundedRemainder(total - rows * rowHeight, rowHeight);
        return rows;
    }

    private static int rowsAt(float remainderPx, int deltaPx, float rowHeight) {
        return (int) ((remainderPx + deltaPx) / rowHeight);
    }

    /**
     * Keep the stored remainder strictly inside (-rowHeight, rowHeight). Float subtraction can
     * land exactly on the pitch through rounding, which would make the fling bounds reject the
     * accumulator; nudge that single boundary value one ULP inward.
     */
    private static float boundedRemainder(float remainder, float rowHeight) {
        if (Float.isNaN(remainder) || Float.isInfinite(remainder)) {
            return 0f;
        }
        if (remainder >= rowHeight) {
            return Float.intBitsToFloat(Float.floatToIntBits(rowHeight) - 1);
        }
        if (remainder <= -rowHeight) {
            return -Float.intBitsToFloat(Float.floatToIntBits(rowHeight) - 1);
        }
        return remainder;
    }

    /**
     * AOSP list drag slop: the first movement after the touch slop is crossed is reduced by the
     * slop in its direction ({@code ScrollView}, {@code AbsListView}, {@code RecyclerView}).
     */
    public static float subtractTouchSlop(float deltaPx, float touchSlop) {
        if (!(touchSlop > 0f) || Float.isNaN(deltaPx) || Float.isInfinite(deltaPx)) {
            return deltaPx;
        }
        if (deltaPx > 0f) {
            return Math.max(0f, deltaPx - touchSlop);
        }
        if (deltaPx < 0f) {
            return Math.min(0f, deltaPx + touchSlop);
        }
        return 0f;
    }

    /**
     * At a scroll boundary AOSP lists clamp the content offset and send the excess to
     * overscroll/edge effect instead of keeping it in the offset. Drop the outward part of the
     * remainder for the same reason: reversing direction from the edge must start moving content
     * without first paying back stored overshoot.
     */
    public void clampAtBoundaries(int topRow, int minRow, int maxRow) {
        if (topRow <= minRow && mRemainderPx < 0f) {
            mRemainderPx = 0f;
        } else if (topRow >= maxRow && mRemainderPx > 0f) {
            mRemainderPx = 0f;
        }
    }

    /**
     * Lower fling displacement bound (from the scroller's zero origin) that reaches the history
     * top after the pending remainder is consumed. Rounded away from zero so the integer-pixel
     * scroller can reach the edge row on a fractional stretched grid instead of stopping one row
     * short.
     */
    public static int flingMinPx(int rowsToTop, float rowHeight, float remainderPx) {
        if (!(rowHeight > 0f) || Float.isNaN(rowHeight) || Float.isInfinite(rowHeight)
                || !(remainderPx > -rowHeight && remainderPx < rowHeight)) {
            return 0;
        }
        final float value = -rowsToTop * rowHeight - remainderPx;
        int bound = floorToInt(value);
        // Float rounding of a large row-count product can leave the integer bound a pixel or
        // two inside the edge; validate with the same float quantizer step(int) uses.
        while (bound > Integer.MIN_VALUE
                && rowsAt(remainderPx, bound, rowHeight) > -rowsToTop) {
            bound--;
        }
        return bound;
    }

    /** Upper fling displacement bound (towards the live bottom), rounded to reach the edge row. */
    public static int flingMaxPx(int rowsToBottom, float rowHeight, float remainderPx) {
        if (!(rowHeight > 0f) || Float.isNaN(rowHeight) || Float.isInfinite(rowHeight)
                || !(remainderPx > -rowHeight && remainderPx < rowHeight)) {
            return 0;
        }
        final float value = rowsToBottom * rowHeight - remainderPx;
        int bound = ceilToInt(value);
        while (bound < Integer.MAX_VALUE
                && rowsAt(remainderPx, bound, rowHeight) < rowsToBottom) {
            bound++;
        }
        return bound;
    }

    private static int floorToInt(float value) {
        final int truncated = (int) value;
        return value < 0f && truncated > value ? truncated - 1 : truncated;
    }

    private static int ceilToInt(float value) {
        final int truncated = (int) value;
        return value > 0f && truncated < value ? truncated + 1 : truncated;
    }
}
