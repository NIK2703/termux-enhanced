package com.termux.app.terminal.tabs;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.TimeInterpolator;
import android.animation.ValueAnimator;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.HorizontalScrollView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.app.TermuxAppConstants;
import com.termux.app.terminal.pager.ElasticHorizontalScrollView;

/**
 * Queues, animates and clamps horizontal strip scrolling.
 *
 * <p>Centre requests are sequenced: a newer request supersedes a queued one, and a runnable
 * drops itself when its stamp is stale. Geometry is measured after a short settle delay because
 * the first post may run before the tabs have been laid out. The clamp is separate and never
 * recentres; it only reveals the active tab by the minimum distance.</p>
 */
public final class TabStripScroller {

    /** Controller geometry and ownership state the scroller needs. */
    public interface Host {
        boolean ready();

        /** True while a tab add owns the strip (pin or reserved right edge). */
        boolean addPinActive();

        /** True while the right edge is pinned for a newly added tab. */
        boolean pinActive();

        boolean pageSwitchInProgress();

        ViewGroup tabsContainer();

        HorizontalScrollView tabsScroll();

        boolean layoutLive();

        void runWhenLayoutLive(Runnable action, Runnable onTimeout);

        int currentSessionIndex();
    }

    /** One layout pass plus margin before measuring geometry. */
    private static final long SCROLL_SETTLE_DELAY_MS = 50;

    private final Host mHost;

    /** Tab index for the queued centre scroll. */
    private int mPendingTabScrollIndex = -1;
    /** Drops a queued centre scroll that a newer request superseded. */
    private long mScrollSeq = 0;
    private long mScrollSeqPending = -1;

    /** Delayed measurement runnable for the centre scroll. */
    private Runnable mPendingCentreScroll = null;
    /** Running centre-scroll animator, or null. */
    private ValueAnimator mScrollAnim = null;
    private boolean mClampScheduled;

    private final Runnable mScrollRunnable = new Runnable() {
        @Override
        public void run() {
            final long seq = mScrollSeqPending;
            mScrollSeqPending = -1;
            if (seq < mScrollSeq) {
                return;
            }
            if (!mHost.ready()) {
                return;
            }
            runCentreScroll(seq);
        }
    };

    public TabStripScroller(Host host) {
        mHost = host;
    }

    /** Width of the tab row in the coordinate space used by HorizontalScrollView. */
    private int maxScrollFor(int viewportWidth) {
        if (viewportWidth <= 0) {
            return 0;
        }
        final ViewGroup container = mHost.tabsContainer();
        if (container == null) {
            return 0;
        }
        final int measured = container.getMeasuredWidth();
        final int contentWidth = measured > 0 ? measured : container.getWidth();
        return Math.max(0, contentWidth - viewportWidth);
    }

    /**
     * Scrolls the minimum distance needed to reveal the active tab. Never recentres, and does
     * nothing while the right edge is pinned or the pager is moving.
     */
    public void clampActiveTabVisible() {
        if (!canClampActiveTab()) {
            return;
        }
        // A CHANGING transition has measured widths ahead of laid-out child bounds. Scrolling
        // from that mix moves the strip to a position that is about to change again.
        final HorizontalScrollView scroll = mHost.tabsScroll();
        if (!isElasticLayoutLive(scroll)) {
            return;
        }
        if (scroll instanceof ElasticHorizontalScrollView) {
            ElasticHorizontalScrollView elastic = (ElasticHorizontalScrollView) scroll;
            if (elastic.isTabStripCoupled()
                    && (elastic.isStripUserTouching() || elastic.isTabStripFlingActive())) {
                // Do not pull the strip out from under a finger or a running inertial fling.
                return;
            }
        }
        final int idx = mHost.currentSessionIndex();
        final ViewGroup container = mHost.tabsContainer();
        if (isInvalidTabIndex(idx, container)) {
            return;
        }
        final View tabView = container.getChildAt(idx);
        if (tabView == null) {
            return;
        }
        final int viewport = scroll.getWidth();
        if (viewport <= 0) {
            return;
        }
        final int maxScroll = maxScrollFor(viewport);
        final int target;
        if (scroll instanceof ElasticHorizontalScrollView
                && ((ElasticHorizontalScrollView) scroll).isTabStripCoupled()) {
            // Coupled mode: the viewport-center marker selects the pager page, so the active
            // tab has to be centred (not merely revealed) after any geometry change.
            target = centredScrollX(tabView, viewport, maxScroll);
        } else {
            target = Math.max(0,
                    Math.min(resolveTarget(scroll.getScrollX(), viewport, tabView), maxScroll));
        }
        if (target != scroll.getScrollX()) {
            scrollProgrammatically(scroll, target);
        }
    }

    private static void scrollProgrammatically(HorizontalScrollView scroll, int x) {
        if (scroll instanceof ElasticHorizontalScrollView) {
            ((ElasticHorizontalScrollView) scroll).scrollProgrammatically(x, 0);
        } else if (scroll.getScrollX() != x) {
            scroll.scrollTo(x, 0);
        }
    }

    private boolean canClampActiveTab() {
        return mHost.ready() && !mHost.addPinActive() && !mHost.pageSwitchInProgress();
    }

    private static boolean isElasticLayoutLive(@Nullable HorizontalScrollView scroll) {
        if (!(scroll instanceof ElasticHorizontalScrollView)) {
            return true;
        }
        ElasticHorizontalScrollView elastic = (ElasticHorizontalScrollView) scroll;
        return elastic.isLayoutLive() && !elastic.isContentFitted();
    }

    private static boolean isInvalidTabIndex(int idx, @Nullable ViewGroup container) {
        return idx < 0 || container == null || idx >= container.getChildCount() - 1;
    }

    private static int resolveTarget(int scrollX, int viewport, @NonNull View tabView) {
        if (tabView.getLeft() < scrollX) {
            return tabView.getLeft();                          // clipped on the left
        }
        if (tabView.getRight() > scrollX + viewport) {
            return tabView.getRight() - viewport;              // clipped on the right
        }
        return scrollX;
    }

    /**
     * Run the active-tab clamp on the first frame whose tab geometry is live.
     *
     * <p>A title update can land while CHANGING is still animating the row; clamping then would
     * scroll against child bounds that are still in motion, and simply skipping the clamp would
     * leave the active tab clipped until some unrelated update.</p>
     */
    public void clampActiveTabVisibleWhenLive() {
        if (!mHost.ready()) {
            return;
        }
        if (mHost.layoutLive()) {
            clampActiveTabVisible();
            return;
        }
        if (mClampScheduled) {
            return;
        }
        mClampScheduled = true;
        mHost.runWhenLayoutLive(() -> {
            mClampScheduled = false;
            clampActiveTabVisible();
        }, () -> mClampScheduled = false);
    }

    /** Drop every queued/running strip scroll before a new owner takes over. */
    public void cancelPending() {
        mScrollSeqPending = -1;
        clearPendingScrollCallbacks();
    }

    @Nullable
    private HorizontalScrollView clearPendingScrollCallbacks() {
        cancelCentreScroll();
        cancelScrollAnim();
        final HorizontalScrollView scroll = mHost.tabsScroll();
        if (scroll != null) {
            scroll.removeCallbacks(mScrollRunnable);
        }
        return scroll;
    }

    /** Follow a pager swipe by centring the interpolated point between two tabs. */
    public void followSwipe(View leftTab, View rightTab, float positionOffset) {
        final HorizontalScrollView scroll = mHost.tabsScroll();
        if (scroll == null) {
            return;
        }
        final int leftCenter = leftTab.getLeft() + leftTab.getWidth() / 2;
        final int rightCenter = rightTab.getLeft() + rightTab.getWidth() / 2;
        final int interpolatedCenter =
                (int) (leftCenter + (rightCenter - leftCenter) * positionOffset);
        final int targetScrollX = interpolatedCenter - scroll.getWidth() / 2;
        // A fitted strip is positioned by the whole-row centring translation and has no scroll
        // range. Writing scrollX from tab centres there would push the row off-centre until the
        // next layout pins it back; only an overflowing strip follows the swipe by scrolling.
        if (scroll instanceof ElasticHorizontalScrollView) {
            ElasticHorizontalScrollView elastic = (ElasticHorizontalScrollView) scroll;
            if (!elastic.isContentFitted()) {
                elastic.scrollFromPager(targetScrollX);
            }
        } else {
            scroll.scrollTo(targetScrollX, 0);
        }
    }

    /** Scroll the strip to its right edge while the add pin owns it. */
    public void pinToEnd() {
        if (!mHost.ready() || !mHost.pinActive()) {
            return;
        }
        final HorizontalScrollView scroll = mHost.tabsScroll();
        if (scroll == null) {
            return;
        }
        final int viewport = scroll.getWidth();
        if (viewport <= 0) {
            return;
        }
        if (scroll instanceof ElasticHorizontalScrollView
                && ((ElasticHorizontalScrollView) scroll).isTabStripCoupled()) {
            // Coupled pins interpolate from the insertion scroll to the final end while the
            // opening tab grows; applying maxScroll here would skip that motion.
            ((ElasticHorizontalScrollView) scroll).applyEndPinScroll();
            return;
        }
        final int maxScroll = maxScrollFor(viewport);
        if (scroll.getScrollX() != maxScroll) {
            scrollProgrammatically(scroll, maxScroll);
        }
    }

    /** Queues a centre scroll. A newer request replaces the queued one. */
    public void requestCentreScroll(int index) {
        // Never fight an add pin.
        if (mHost.addPinActive()) {
            return;
        }
        mPendingTabScrollIndex = index;
        mScrollSeq++;
        mScrollSeqPending = mScrollSeq;
        final HorizontalScrollView scroll = clearPendingScrollCallbacks();
        if (scroll != null) {
            scroll.post(mScrollRunnable);
        }
    }

    /**
     * Put the strip at the tab's centred position immediately, with no settle animation.
     *
     * <p>Used when the all-sessions overview hands a session over: the overview keeps its opaque
     * overlay up while the terminal expands, so the strip can be moved underneath it. Starting
     * the normal delayed centre animation afterwards would make the strip visibly finish the
     * move only after the terminal had already expanded.</p>
     */
    private static boolean hasScrollViews(ViewGroup container, HorizontalScrollView scroll) {
        return container != null && scroll != null;
    }

    private static boolean indexInRange(int index, int childCount) {
        return index >= 0 && index < childCount - 1;
    }

    public void applyImmediateCentreScroll(int index) {
        applyImmediateCentreScroll(index, false);
    }

    public void applyImmediateCentreScroll(int index, boolean retried) {
        if (!mHost.ready()) {
            return;
        }
        final ViewGroup container = mHost.tabsContainer();
        final HorizontalScrollView scroll = mHost.tabsScroll();
        if (!hasScrollViews(container, scroll)) {
            return;
        }
        if (!indexInRange(index, container.getChildCount())) {
            return;
        }
        final View tabView = container.getChildAt(index);
        if (tabView == null) {
            return;
        }
        final int viewport = scroll.getWidth();
        if (viewport <= 0 || container.getMeasuredWidth() <= 0) {
            // Geometry is not ready yet. One non-animated pass after the pending layout is
            // enough; re-posting forever would keep a dead strip alive after a detach.
            if (!retried) {
                scroll.post(() -> applyImmediateCentreScroll(index, true));
            }
            return;
        }
        final int scrollX = centredScrollX(tabView, viewport, maxScrollFor(viewport));
        if (scroll.getScrollX() != scrollX) {
            scrollProgrammatically(scroll, scrollX);
        }
    }

    /**
     * Centres a tab after layout. Geometry is invalid before the first pass, so measurement is
     * posted with a short delay.
     *
     * @param seq sequence stamp from {@link #requestCentreScroll}; the runnable drops itself if
     *            a newer request supersedes it.
     */
    private void runCentreScroll(long seq) {
        if (!mHost.ready()) {
            return;
        }

        cancelCentreScroll();

        final int idx = mPendingTabScrollIndex;
        if (idx < 0) {
            return;
        }

        // Wait for the layout pass that positions the tabs.
        mPendingCentreScroll = new Runnable() {
            @Override
            public void run() {
                mPendingCentreScroll = null;
                if (!mHost.ready()) {
                    return;
                }
                if (seq < mScrollSeq) {
                    return;
                }
                final ViewGroup container = mHost.tabsContainer();
                final HorizontalScrollView scroll = mHost.tabsScroll();
                if (container == null || scroll == null) {
                    return;
                }
                if (idx >= container.getChildCount() - 1) {
                    return;
                }
                final View tabView = container.getChildAt(idx);
                if (tabView == null) {
                    return;
                }
                final int viewport = scroll.getWidth();
                final int scrollX = centredScrollX(tabView, viewport,
                        maxScrollFor(viewport));
                // Drive scrollTo() to a fixed target; smoothScrollTo() would re-clamp it
                // against the live content width.
                final int fromX = scroll.getScrollX();
                if (fromX == scrollX) {
                    return;
                }
                buildScrollAnimator(fromX, scrollX,
                        TermuxAppConstants.TabStrip.REFLOW_DURATION_MS,
                        new DecelerateInterpolator()).start();
            }
        };
        final HorizontalScrollView scroll = mHost.tabsScroll();
        if (scroll != null) {
            scroll.postDelayed(mPendingCentreScroll, SCROLL_SETTLE_DELAY_MS);
        }
    }

    /**
     * Builds a scroll animator that calls scrollTo() directly.
     * HorizontalScrollView.smoothScrollTo() re-clamps against the live content width and can
     * stop short.
     */
    private ValueAnimator buildScrollAnimator(int fromX, int toX, long durationMs,
                                              TimeInterpolator interpolator) {
        cancelScrollAnim();
        final ValueAnimator anim = ValueAnimator.ofInt(fromX, toX);
        anim.setDuration(durationMs);
        anim.setInterpolator(interpolator);
        anim.addUpdateListener(animation -> {
            final HorizontalScrollView scroll = mHost.tabsScroll();
            if (scroll == null) {
                return;
            }
            scrollProgrammatically(scroll, (Integer) animation.getAnimatedValue());
        });
        anim.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (mScrollAnim == animation) {
                    mScrollAnim = null;
                }
            }

            @Override
            public void onAnimationCancel(Animator animation) {
                if (mScrollAnim == animation) {
                    mScrollAnim = null;
                }
            }
        });
        mScrollAnim = anim;
        return anim;
    }

    private void cancelScrollAnim() {
        final ValueAnimator anim = mScrollAnim;
        mScrollAnim = null;
        if (anim != null) {
            anim.cancel();
        }
    }

    private void cancelCentreScroll() {
        if (mPendingCentreScroll != null) {
            final HorizontalScrollView scroll = mHost.tabsScroll();
            if (scroll != null) {
                scroll.removeCallbacks(mPendingCentreScroll);
            }
            mPendingCentreScroll = null;
        }
    }

    /** Scroll X that centres {@code tabView}, clamped to the strip's scroll range. */
    private static int centredScrollX(View tabView, int viewportWidth, int maxScroll) {
        int scrollX = tabView.getLeft() - viewportWidth / 2 + tabView.getWidth() / 2;
        if (scrollX < 0) {
            scrollX = 0;
        }
        if (scrollX > maxScroll) {
            scrollX = maxScroll;
        }
        return scrollX;
    }
}
