package com.termux.app.terminal.tabs;

import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.Nullable;

/**
 * Drives the tab strip's appearance while the pager is between two pages.
 *
 * <p>Owns the scroll follow, the background tint interpolation and the title ghost hand-off for a
 * user drag, and restores the committed selection when the pager settles without changing page. It
 * reaches the controller only through {@link Host}, so no activity or selection internals leak
 * in.</p>
 */
final class TabSwipeController {

    /** Gates and callbacks the swipe path needs from {@link TermuxSessionTabsController}. */
    interface Host {
        boolean overviewFrozen();

        boolean stripReady();

        boolean schemeApplied();

        boolean pinActive();

        boolean placeholderActive();

        /** True while a strip gesture owns the pager; the swipe path must not scroll the strip. */
        boolean stripDrivesPager();

        void applySelection(int index);

        void beginSwipe();

        void setPagerOwnsVisuals(boolean owns);

        boolean isSwipeCommitted();

        void setCurrentIndex(int index);
    }

    @Nullable private final ViewGroup mTabsContainer;
    private final TabSwipeGhosts mSwipeGhosts;
    private final TabStripScroller mScroller;
    private final TabBackgroundRenderer mBackground;
    private final TabTitleLayoutRenderer mTitleLayout;
    private final Host mHost;

    TabSwipeController(@Nullable ViewGroup tabsContainer,
                    TabSwipeGhosts swipeGhosts,
                    TabStripScroller scroller,
                    TabBackgroundRenderer background,
                    TabTitleLayoutRenderer titleLayout,
                    Host host) {
        mTabsContainer = tabsContainer;
        mSwipeGhosts = swipeGhosts;
        mScroller = scroller;
        mBackground = background;
        mTitleLayout = titleLayout;
        mHost = host;
    }

    /**
     * A new user drag starts. Any previous tap/close landing's selection animation is no longer
     * authoritative: from here on {@link #onPageScrolled} owns the intermediate appearance again.
     * Clearing on the gesture rather than only on IDLE also covers programmatic jumps that never
     * emit IDLE.
     */
    void onPageDragStarted() {
        mHost.beginSwipe();
        // A tap-selection tint may still be fading when the finger lands. The swipe now owns
        // the ratio, so stop every tab-local animator before the first scroll frame.
        for (int i = 0, n = tabCount(); i < n; i++) {
            final View child = childAt(i);
            if (child != null) {
                TabBackgroundRenderer.cancel(TabStripRenderer.State.forView(child));
            }
        }
    }

    /**
     * Called during a horizontal page swipe ({@code onPageScrolled} from ViewPager2).
     * Interpolates the tab strip scroll position and the selection background of the
     * two adjacent tabs so the user sees a smooth transition between tabs rather than
     * an abrupt snap.
     *
     * @param position       the index of the left (leaving) page
     * @param positionOffset fraction from 0.0 (left page fully visible) to 1.0 (right
     *                       page fully visible)
     */
    void onPageScrolled(int position, float positionOffset) {
        if (!canRenderSwipe()) {
            return;
        }

        int leftIdx = position;
        int rightIdx = position + 1;

        // At offset 0 there is no transition, and at the very first frame of a
        // swipe the blend would be a no-op anyway (ratio ≈ 0). Guard to stay
        // efficient, but allow offset up to 1.0 so the final frame of a
        // cancelled gesture is full-strength.
        if (positionOffset <= 0f || leftIdx < 0) {
            return;
        }
        // Normally the (+) add button (last child) is excluded from blending. While the trailing
        // placeholder page is present, allow the last real tab (leftIdx == childCount-2) to blend
        // into the (+) button (rightIdx == childCount-1) so the strip follows the swipe exactly like
        // a normal tab-to-tab transition.
        final int childCount = mTabsContainer.getChildCount();
        if (isBeyondBlendRange(leftIdx, rightIdx, childCount)) {
            return;
        }

        final View leftTab = mTabsContainer.getChildAt(leftIdx);
        final View rightTab = mTabsContainer.getChildAt(rightIdx);
        if (leftTab == null || rightTab == null) {
            return;
        }
        mHost.setPagerOwnsVisuals(true);

        // 1. The strip follows the finger; a fitted row keeps its centring translation.
        // When the strip itself is driving the pager through a fake drag, its scroll position
        // belongs to the finger and must not be rewritten from the pager callbacks.
        if (!mHost.stripDrivesPager()) {
            mScroller.followSwipe(leftTab, rightTab, positionOffset);
        }

        // 2. Interpolate background tints. This must run even after onPageSelected() committed
        //    the landing at the start of the drag; otherwise the solid tint applied there makes
        //    the background switch in one frame instead of following the pager. Without an
        //    applied scheme palette the strip still follows the finger, but the XML theme
        //    backgrounds stay untouched rather than flashing palette defaults.
        if (mHost.schemeApplied()) {
            mBackground.applySwipeTint(leftTab, rightTab, positionOffset);
        }

        applyGhostTransition(leftIdx, rightIdx, positionOffset);
    }

    private boolean canRenderSwipe() {
        return mTabsContainer != null
                && !mHost.overviewFrozen() && mHost.stripReady() && !mHost.pinActive();
    }

    private boolean isBeyondBlendRange(int leftIdx, int rightIdx, int childCount) {
        return rightIdx >= childCount - 1
                && !(mHost.placeholderActive() && leftIdx == childCount - 2);
    }

    private void applyGhostTransition(int leftIdx, int rightIdx, float positionOffset) {
        // A tap/close landing has committed its selection animation; a late settle frame must not
        // cancel it and snap the label through an intermediate position. A user drag leaves this
        // false until IDLE, so the finger interpolation below runs for the whole gesture.
        if (mHost.isSwipeCommitted()) {
            return;
        }

        // 3. Interpolate the close icon and the label position. The degree is the pager's
        //    positionOffset: at 0 the left tab is selected, at 1 the right tab is selected.
        //    This keeps the motion tied to the finger instead of snapping at 0.5.
        mSwipeGhosts.beginTransition(leftIdx);
        final int tabCount = tabCount();
        if (leftIdx < tabCount) {
            mTitleLayout.applySwipeAppearance(TabStripRenderer.State.forView(mTabsContainer.getChildAt(leftIdx)),
                    1f - positionOffset, mSwipeGhosts);
        }
        if (rightIdx < tabCount) {
            mTitleLayout.applySwipeAppearance(TabStripRenderer.State.forView(mTabsContainer.getChildAt(rightIdx)),
                    positionOffset, mSwipeGhosts);
        }
    }

    /**
     * Reset the visual tab selection state to a clean, non-interpolated state for the given
     * {@code currentIndex}. Called from {@code onPageScrollStateChanged(IDLE)} to clean up any
     * intermediate blending left by {@link #onPageScrolled} when a swipe gesture was cancelled
     * (the user started swiping then released back to the original page, which does not fire
     * {@code onPageSelected}).
     *
     * <p>This mirrors what the controller does for selection state and background tint, but
     * without scrolling, which would fight the already-correct scroll position.</p>
     */
    void resetPageSelection(int currentIndex) {
        if (mTabsContainer == null) {
            return;
        }
        // The pager no longer owns the visuals. The selection renderer can now apply the exact
        // selected/inactive targets and finish any leftover swipe ghost hand-off.
        mHost.setPagerOwnsVisuals(false);
        mHost.applySelection(currentIndex);
        mHost.setCurrentIndex(currentIndex);
        // A later drag will take pager ownership again at its start; keeping the selection
        // committed until then also suppresses late scroll callbacks from this same settle.
    }

    private int tabCount() {
        return mTabsContainer == null ? 0 : Math.max(0, mTabsContainer.getChildCount() - 1);
    }

    @Nullable
    private View childAt(int index) {
        return mTabsContainer == null ? null : mTabsContainer.getChildAt(index);
    }
}
