package com.termux.app.terminal.tabs;

import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.widget.ImageButton;

import com.termux.R;
import com.termux.app.terminal.shared.TabStripMetrics;

/**
 * Draws the incoming close icon during a pager swipe.
 *
 * <p>An inactive tab has its close button GONE and its title sized without the close footprint.
 * Turning the real button on for every swipe frame would re-measure the tab, so the icon is
 * snapshotted once and drawn as a root overlay instead. The state being transitioned lives in
 * {@link TabStripRenderer.State}; this class only knows how to build, position, fade and retire that
 * ghost.</p>
 */
public final class TabSwipeGhosts {

    /** Metrics and tab access the ghost needs. */
    public interface Host {
        Resources resources();

        TabStripMetrics metrics();

        int tabCount();

        View tabAt(int index);
    }

    private final Host mHost;

    /** Lower page index of the pair whose ghosts are attached, or -1. */
    private int mTransitionPosition = -1;

    public TabSwipeGhosts(Host host) {
        mHost = host;
    }

    /**
     * Start or continue the ghost transition for {@code position}. A different page pair means
     * the attached ghosts belong to a gesture that is no longer active.
     */
    public void beginTransition(int position) {
        if (mTransitionPosition == position) {
            return;
        }
        discardAll();
        mTransitionPosition = position;
    }

    /** Forget the transition position without touching attached ghosts. */
    public void resetTransition() {
        mTransitionPosition = -1;
    }

    /** Draws the incoming close as an overlay so the inactive layout is not disturbed. */
    public void show(TabStripRenderer.State state, float alpha) {
        final ImageButton close = state.closeButton;
        if (close == null) {
            return;
        }
        ensure(state);
        final Drawable ghost = state.swipeCloseGhost;
        if (ghost == null) {
            return;
        }
        final TabStripMetrics metrics = mHost.metrics();
        final int size = metrics.closeWidthPx();
        if (size <= 0) {
            return;
        }
        final int rootWidth = state.stableWidthPx > 0
                ? state.stableWidthPx : state.root.getWidth();
        final int rootHeight = state.root.getHeight() > 0
                ? state.root.getHeight() : metrics.tabHeightPx();
        final boolean rtl = state.root.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        final int left = rtl
                ? metrics.padEndPx()
                : Math.max(0, rootWidth - metrics.padEndPx() - size);
        final int top = Math.max(0, (rootHeight - size) / 2);
        ghost.setBounds(left, top, left + size, top + size);
        ghost.setAlpha(Math.round(alpha * 255f));
        if (!state.swipeCloseGhostAttached) {
            state.root.getOverlay().add(ghost);
            state.swipeCloseGhostAttached = true;
        }
        state.root.invalidate();
    }

    /**
     * Snapshots the close icon at full opacity. The real button may be GONE and unmeasured in
     * the inactive state, so measure and lay it out into a small bitmap instead of relying on
     * its current drawing state.
     */
    private void ensure(TabStripRenderer.State state) {
        if (state.swipeCloseGhost != null) {
            return;
        }
        final ImageButton close = state.closeButton;
        if (close == null) {
            return;
        }
        final int size = mHost.metrics().closeWidthPx();
        if (size <= 0) {
            return;
        }
        final Bitmap bitmap = Bitmap.createBitmap(mHost.resources().getDisplayMetrics(),
                size, size, Bitmap.Config.ARGB_8888);
        final Canvas canvas = new Canvas(bitmap);
        final float oldAlpha = close.getAlpha();
        final int oldLeft = close.getLeft();
        final int oldTop = close.getTop();
        final int oldRight = close.getRight();
        final int oldBottom = close.getBottom();
        close.setAlpha(1f);
        close.measure(View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY));
        close.layout(0, 0, size, size);
        close.draw(canvas);
        close.layout(oldLeft, oldTop, oldRight, oldBottom);
        close.setAlpha(oldAlpha);
        state.swipeCloseGhost = new BitmapDrawable(mHost.resources(), bitmap);
    }

    public static void detach(TabStripRenderer.State state) {
        if (state.swipeCloseGhost != null && state.swipeCloseGhostAttached) {
            state.root.getOverlay().remove(state.swipeCloseGhost);
            state.swipeCloseGhostAttached = false;
            state.root.invalidate();
        }
    }

    public static void remove(TabStripRenderer.State state) {
        detach(state);
        state.swipeCloseGhost = null;
        state.swipeCloseAlpha = 0f;
    }

    /** Drop ghosts when the pager moves to a different page pair without a clean settle. */
    public void discardAll() {
        for (int i = 0, n = mHost.tabCount(); i < n; i++) {
            final View child = mHost.tabAt(i);
            if (child == null) {
                continue;
            }
            remove(TabStripRenderer.State.forView(child));
        }
    }

    /**
     * Hands the ghost's opacity over to the real close button before selection geometry is
     * applied. Without this hand-off the winning tab would briefly hide its close and fade it
     * in again after the pager settles.
     */
    public void finish() {
        for (int i = 0, n = mHost.tabCount(); i < n; i++) {
            final View child = mHost.tabAt(i);
            if (child == null) {
                continue;
            }
            final TabStripRenderer.State state = TabStripRenderer.State.forView(child);
            if (state.swipeCloseGhost == null) {
                continue;
            }
            if (Boolean.TRUE.equals(child.getTag(R.id.session_tab_closing_tag))) {
                remove(state);
                continue;
            }
            final float alpha = state.swipeCloseAlpha;
            remove(state);
            final ImageButton close = state.closeButton;
            if (close == null) {
                continue;
            }
            if (alpha > 0.001f) {
                close.setVisibility(View.VISIBLE);
                close.setAlpha(alpha);
                TabTitleLayoutRenderer.setCloseClickable(close,
                        alpha >= TabTitleLayoutRenderer.CLOSE_CLICK_ALPHA);
            } else {
                close.setVisibility(View.GONE);
                close.setAlpha(0f);
                TabTitleLayoutRenderer.setCloseClickable(close, false);
            }
        }
    }
}
