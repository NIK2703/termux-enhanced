package com.termux.app.terminal.overview;

import android.content.Context;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.ImageView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;

/**
 * A flight ghost with the same surface hierarchy as a real strip tab: one root owns the pill,
 * while the title and close cross are its children. The close is added last, so it always paints
 * above the translucent pill instead of competing with it by elevation.
 *
 * <p>Keeping the cross inside the root also lets the root's alpha, translation and scale apply
 * to the whole tab in one place, exactly as they do on the live tab. The caller only applies the
 * surface and the text metrics; this class owns the shared structure.</p>
 */
public final class SessionOverviewTabGhostView extends FrameLayout {

    private final SessionOverviewTabTitleView mTitle;
    private final ImageView mClose;
    private final GradientDrawable mBackground;

    public SessionOverviewTabGhostView(@NonNull Context context) {
        super(context);
        setClipChildren(false);
        setClipToPadding(false);
        setClickable(false);
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);

        mBackground = new GradientDrawable();
        mBackground.setShape(GradientDrawable.RECTANGLE);
        setBackground(mBackground);

        mTitle = new SessionOverviewTabTitleView(context);
        mTitle.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        mTitle.setIncludeFontPadding(true);
        mTitle.setBackground(null);
        mTitle.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        addView(mTitle, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        mClose = new ImageView(context);
        mClose.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        mClose.setImageResource(R.drawable.ic_close);
        mClose.setClickable(false);
        mClose.setFocusable(false);
        mClose.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        addView(mClose, new FrameLayout.LayoutParams(0, 0));
    }

    @NonNull
    public SessionOverviewTabTitleView title() {
        return mTitle;
    }

    @NonNull
    public ImageView close() {
        return mClose;
    }

    @NonNull
    public GradientDrawable background() {
        return mBackground;
    }

    /**
     * Position the cross in this tab's coordinates. A null or empty rect hides it without
     * removing the child, so the title and close keep a stable paint order.
     */
    public void setCloseBounds(@Nullable Rect bounds) {
        if (bounds == null || bounds.isEmpty()) {
            mClose.setAlpha(0f);
            mClose.setLayoutParams(new FrameLayout.LayoutParams(0, 0));
            return;
        }
        final FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                bounds.width(), bounds.height());
        params.leftMargin = bounds.left;
        params.topMargin = bounds.top;
        mClose.setLayoutParams(params);
    }
}
