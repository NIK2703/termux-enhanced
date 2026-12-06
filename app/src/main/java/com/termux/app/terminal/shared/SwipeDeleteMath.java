package com.termux.app.terminal.shared;

import com.termux.app.TermuxAppConstants;

/**
 * Shared drag-to-delete threshold for history rows and autocomplete suggestions.
 *
 * <p>A row is deleted once the finger has travelled either the 56 dp floor or 30% of the row
 * width, whichever is larger, so a wide row still needs a deliberate gesture.</p>
 */
public final class SwipeDeleteMath {

    private SwipeDeleteMath() {}

    public static int threshold(int floorPx, int rowWidth) {
        return Math.max(
                floorPx,
                Math.round(rowWidth * TermuxAppConstants.SwipeDelete.THRESHOLD_WIDTH_FRACTION));
    }
}
