package com.termux.app.terminal;

import android.content.Context;

import androidx.annotation.NonNull;

import com.termux.R;
import com.termux.app.TermuxAppConstants;

/**
 * Shared drag-to-delete threshold for history rows and autocomplete suggestions.
 *
 * <p>A row is deleted once the finger has travelled either the 56 dp floor or 30% of the row
 * width, whichever is larger, so a wide row still needs a deliberate gesture.</p>
 */
public final class SwipeDeleteMath {

    private SwipeDeleteMath() {}

    public static int threshold(@NonNull Context context, int rowWidth) {
        return Math.max(
                context.getResources().getDimensionPixelSize(R.dimen.swipe_delete_threshold),
                Math.round(rowWidth * TermuxAppConstants.SwipeDelete.THRESHOLD_WIDTH_FRACTION));
    }
}
