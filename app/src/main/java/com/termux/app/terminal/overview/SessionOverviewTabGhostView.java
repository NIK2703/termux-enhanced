package com.termux.app.terminal.overview;

import android.content.Context;
import android.graphics.Rect;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.app.terminal.shared.TabProgressDrawable;

/**
 * A flight ghost with the same surface hierarchy as a real strip tab: one root owns the pill,
 * while the title and close cross are its children. The close is added last, so it always paints
 * above the translucent pill instead of competing with it by elevation.
 *
 * <p>Keeping the cross inside the root also lets the root's alpha, translation and width apply
 * to the whole tab in one place, exactly as they do on the live tab. The caller only applies the
 * surface and the text metrics; this class owns the shared structure.</p>
 */
public final class SessionOverviewTabGhostView extends FrameLayout {

    private final SessionOverviewTabTitleView mTitle;
    private final ImageView mClose;
    private final TabProgressDrawable mBackground;
    /** Reused close params so a per-frame width change does not allocate a new layout. */
    @Nullable
    private FrameLayout.LayoutParams mCloseParams;
    private int mCloseWidth;
    private int mCloseHeight;
    private int mCloseTop;
    /** Distance from the pill's end edge to the cross's end edge, captured with the bounds. */
    private int mCloseEndInset;

    public SessionOverviewTabGhostView(@NonNull Context context) {
        super(context);
        // Keep a title that was laid out for a wider pill clipped at the current pill edge
        // instead of spilling past it while the length animates. The background and its shadow
        // belong to this view, so clipping its children does not clip the pill itself.
        setClipChildren(true);
        setClipToPadding(false);
        OverviewGhostStyle.configureNonInteractive(this);

        mBackground = new TabProgressDrawable();
        setBackground(mBackground);

        mTitle = new SessionOverviewTabTitleView(context);
        mTitle.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        mTitle.setIncludeFontPadding(true);
        mTitle.setBackground(null);
        OverviewGhostStyle.configureNonInteractive(mTitle);
        addView(mTitle, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        mClose = new ImageView(context);
        mClose.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        mClose.setImageResource(R.drawable.ic_close);
        OverviewGhostStyle.configureNonInteractive(mClose);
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
    public TabProgressDrawable background() {
        return mBackground;
    }

    /**
     * Position the cross in this tab's coordinates. A null or empty rect hides it without
     * removing the child, so the title and close keep a stable paint order.
     */
    public void setCloseBounds(@Nullable Rect bounds) {
        if (bounds == null || bounds.isEmpty()) {
            mCloseWidth = 0;
            mCloseHeight = 0;
            mCloseTop = 0;
            mCloseEndInset = 0;
            mClose.setAlpha(0f);
            mClose.setLayoutParams(new FrameLayout.LayoutParams(0, 0));
            return;
        }
        mCloseWidth = bounds.width();
        mCloseHeight = bounds.height();
        mCloseTop = bounds.top;
        mCloseEndInset = isRtl()
                ? Math.max(0, bounds.left)
                : Math.max(0, layoutWidth() - bounds.right);
        if (mCloseParams == null) {
            mCloseParams = new FrameLayout.LayoutParams(mCloseWidth, mCloseHeight);
        } else {
            mCloseParams.width = mCloseWidth;
            mCloseParams.height = mCloseHeight;
        }
        mCloseParams.topMargin = mCloseTop;
        applyCloseEnd(layoutWidth());
        mClose.setLayoutParams(mCloseParams);
    }

    /**
     * Pin the title to one phase's pill size. A flight then changes only the pill's width; the
     * title keeps its measured layout and is never re-truncated per frame.
     */
    public void setTitleFlightSize(int width, int height) {
        final ViewGroup.LayoutParams raw = mTitle.getLayoutParams();
        if (!(raw instanceof FrameLayout.LayoutParams)) {
            return;
        }
        final FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) raw;
        final int w = Math.max(0, width);
        final int h = Math.max(0, height);
        if (params.width == w && params.height == h) {
            return;
        }
        params.width = w;
        params.height = h;
        mTitle.setLayoutParams(params);
    }

    /**
     * Change the pill's width during a flight without touching the title layout. The cross keeps
     * its size and its end inset, so it stays inside the pill's right edge while the pill grows
     * or shrinks.
     */
    public void setFlightWidth(int width) {
        final int w = Math.max(0, width);
        final ViewGroup.LayoutParams raw = getLayoutParams();
        final boolean resized;
        if (raw instanceof FrameLayout.LayoutParams) {
            final FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) raw;
            resized = params.width != w;
            if (resized) {
                // Mutate the params in place so a later traversal keeps the same width, but do
                // not call setLayoutParams: that requests a full traversal every animation frame.
                params.width = w;
            }
        } else {
            resized = false;
        }
        applyCloseEnd(w);
        if (!resized) {
            return;
        }
        if (isLayoutRequested() || !isLaidOut()) {
            // The pending traversal lays the root and its children out from the updated params.
            return;
        }
        // Move the root frame directly. FrameLayout.onLayout repositions the fixed-size title and
        // close child for the new width without measuring or regenerating any text.
        final FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) raw;
        final int left = params.leftMargin;
        final int top = params.topMargin;
        final int height = params.height >= 0 ? params.height : Math.max(0, getHeight());
        layout(left, top, left + w, top + height);
        invalidateOutline();
    }

    private int layoutWidth() {
        final ViewGroup.LayoutParams params = getLayoutParams();
        if (params != null && params.width > 0) {
            return params.width;
        }
        return Math.max(0, getWidth());
    }

    private void applyCloseEnd(int tabWidth) {
        if (mCloseParams == null || mCloseWidth <= 0) {
            return;
        }
        final int left = isRtl()
                ? mCloseEndInset
                : Math.max(0, tabWidth - mCloseEndInset - mCloseWidth);
        // Updated in place; the root's own layout pass (or setCloseBounds' params hand-off)
        // positions the cross. setLayoutParams here would request layout on every frame.
        mCloseParams.leftMargin = left;
    }

    private boolean isRtl() {
        if (isLayoutDirectionResolved()) {
            return getLayoutDirection() == LAYOUT_DIRECTION_RTL;
        }
        return getResources().getConfiguration().getLayoutDirection()
                == LAYOUT_DIRECTION_RTL;
    }
}
