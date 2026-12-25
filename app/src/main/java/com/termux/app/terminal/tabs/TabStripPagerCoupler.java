package com.termux.app.terminal.tabs;

import android.view.View;
import android.widget.HorizontalScrollView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.viewpager2.widget.ViewPager2;

import com.termux.view.TerminalHapticFeedback;

/**
 * Couples the tab strip's horizontal scroll position to the session pager.
 *
 * <p>When enabled, the strip's virtual padding makes its scroll range span the distance between
 * the first and last tab centers. The viewport center ("marker") then selects a fractional
 * pager position: {@code i + (marker - center_i) / (center_{i+1} - center_i)}. User movement of
 * the strip drives the pager through {@link ViewPager2#beginFakeDrag()},
 * {@link ViewPager2#fakeDragBy(float)} and {@link ViewPager2#endFakeDrag()}, while pager-driven
 * flings settle the strip through the existing follow path.</p>
 *
 * <p>The pager callback that mirrors this drag must not write the strip back under the finger,
 * so {@link #isStripDriving()} is true from the first user movement until the gesture ends.
 * The caller clears the fake-drag flag before {@link ViewPager2#endFakeDrag()} so the settle
 * callbacks resume following the pager normally.</p>
 */
final class TabStripPagerCoupler {

    /** Gates and callbacks the coupler needs from the tabs controller. */
    interface Host {
        boolean stripReady();

        boolean layoutLive();

        boolean overviewFrozen();

        boolean tabDragActive();

        boolean geometryAnimationRunning();

        boolean pinActive();

        /** True when the pager is not being really dragged and is parked on a real tab. */
        boolean canStartStripDrive();

        /** Whether strip-driven terminal switches should play the shared soft haptic tick. */
        boolean shouldHapticOnTabStripScroll();

        @Nullable
        ViewPager2 pager();

        @Nullable
        HorizontalScrollView tabsScroll();

        int tabCount();

        @Nullable
        View tabAt(int index);

        /** True while the strip's own inertial fling is running. */
        boolean stripFlingActive();

        /** Stop the strip's inertial fling, if any. */
        void stopStripFling();

        /** Let the pager suspend the placeholder while the strip owns the drag. */
        void beginPagerStripDrive();

        /** Re-arm the placeholder once the strip-driven pager settles. */
        void finishPagerStripDrive();

        /** Re-centre the strip on the pager's current page after a gesture that never drove it. */
        void resyncStripToPager();

        /** Mirror a signed strip elastic displacement (with its cap) on the pager. */
        void setPagerOverscroll(float stripDisplacementPx, float stripMaxPullPx);

        /** Drop any strip-supplied pager displacement. */
        void clearPagerOverscroll();

        /** Mirror a signed pager elastic displacement (with its cap) on the strip. */
        void setStripOverscroll(float pagerDisplacementPx, float pagerMaxPullPx);

        /** Drop any pager-supplied strip displacement. */
        void clearStripOverscroll();
    }

    private final Host mHost;

    /** Live preference + supported layout direction, resolved by the controller. */
    private boolean mEnabled;

    /** True between ACTION_DOWN and ACTION_UP/CANCEL while the user is on the strip. */
    private boolean mStripTouchActive;

    /** True after ACTION_UP while the strip's own inertial fling still owns the drive. */
    private boolean mStripFlingActive;

    /** True once the strip actually scrolled during this gesture (also suppresses follow). */
    private boolean mStripMoved;

    /** True while ViewPager2 is in a fake drag started by this coupler. */
    private boolean mFakeDragging;

    /** True while the pager's placeholder has been suspended for this strip gesture. */
    private boolean mDriveSuspended;

    /** True while strip over-drag is still allowed to mirror on the pager; cleared on cancel. */
    private boolean mOverscrollMirrorArmed = true;

    /** Latest fractional pager position known from callbacks / an idle sync. */
    private float mPagerPosition;
    private boolean mPagerPositionValid;

    /** Incremented on every pager scroll callback to detect a synchronous movement. */
    private int mPagerCallbackSeq;

    /** Last page the strip marker selected for haptic feedback, or -1 before the first sample. */
    private int mHapticPage = -1;

    /** Strip scrollX at the last tick; -1 when another boundary crossing may tick. */
    private int mHapticRearmAnchorX = -1;

    /** Same 4 dp deadband as scrollbar marks. */
    private static final float HAPTIC_REARM_DP = 4f;

    TabStripPagerCoupler(@NonNull Host host) {
        mHost = host;
    }

    void setEnabled(boolean enabled) {
        if (mEnabled == enabled) {
            return;
        }
        if (!enabled) {
            cancelDrive();
            mPagerPositionValid = false;
        } else {
            mOverscrollMirrorArmed = true;
        }
        mEnabled = enabled;
    }

    boolean isEnabled() {
        return mEnabled;
    }

    /**
     * True while the strip gesture owns the pager's motion or the strip's scroll position.
     * The swipe renderer skips its pager-to-strip scroll write while this holds.
     */
    boolean isStripDriving() {
        return mEnabled && (mFakeDragging
                || ((mStripTouchActive || mStripFlingActive) && mStripMoved));
    }

    /** A finger went down on the strip. Fake drag starts lazily on the first real scroll. */
    void onStripTouchStart() {
        if (!mEnabled) {
            return;
        }
        if (mStripTouchActive) {
            cancelDrive();
        }
        // A fresh touch re-enables overscroll mirroring after any earlier cancellation.
        mOverscrollMirrorArmed = true;
        mHapticPage = -1;
        mHapticRearmAnchorX = -1;
        // Touching a flinging strip aborted its scroller in the view. Keep any fake drag alive
        // and let the finger take over the drive from the current marker. Preserve movement
        // knowledge from the interrupted fling so a tap still resyncs if no fake drag ran.
        final boolean wasFling = mStripFlingActive;
        mStripFlingActive = false;
        mStripTouchActive = true;
        if (!wasFling) {
            mStripMoved = false;
        }
        syncPagerPositionIfIdle();
    }

    /** The strip gesture ended or was cancelled. Finish fake drag before restoring ownership. */
    void onStripTouchEnd(boolean canceled) {
        if (canceled) {
            mOverscrollMirrorArmed = false;
            mHost.clearPagerOverscroll();
        }
        if (!mStripTouchActive && !mFakeDragging && !mDriveSuspended && !mStripFlingActive) {
            return;
        }
        if (!canceled && mHost.stripFlingActive()) {
            // Keep driving the pager along the marker while the strip coasts on its own
            // inertia; the fling-end callback finishes the drive after the strip stops.
            mStripTouchActive = false;
            mStripFlingActive = true;
            return;
        }
        finishGestureDrive();
    }

    /** The strip's inertial fling stopped or was aborted. Settle the pager to a landing page. */
    void onStripFlingEnd() {
        if (!mStripFlingActive) {
            return;
        }
        mStripFlingActive = false;
        if (!mStripTouchActive) {
            finishGestureDrive();
        }
    }

    /**
     * The strip's elastic over-drag changed. Mirror the signed displacement on the pager,
     * scaled by the pager controller from the strip cap to the pager's own maximum overscroll.
     * A zero displacement (including the end of the spring-back) releases the pager visual.
     */
    void onStripOverscrollChanged(float translationPx, float maxPullPx) {
        if (!mEnabled) {
            mHost.clearPagerOverscroll();
            return;
        }
        if (!mOverscrollMirrorArmed) {
            // The gesture was cancelled; the strip may still spring back on its own.
            return;
        }
        mHost.setPagerOverscroll(translationPx, maxPullPx);
    }

    /**
     * The pager's own elastic over-drag changed. Mirror its signed displacement on the strip,
     * scaled from the pager cap to the strip's own maximum overscroll. A zero displacement
     * (including the end of the pager's spring-back) releases the strip visual.
     */
    void onPagerOverscrollChanged(float translationPx, float maxPullPx) {
        if (!mEnabled || isStripDriving()) {
            mHost.clearStripOverscroll();
            return;
        }
        mHost.setStripOverscroll(translationPx, maxPullPx);
    }

    private void finishGestureDrive() {
        final ViewPager2 pager = mHost.pager();
        final boolean hadFakeDrag = mFakeDragging && pager != null && pager.isFakeDragging();
        final boolean movedStrip = mStripMoved;
        clearStripDriveFlags();
        endFakeDrag();
        finishDriveIfSuspended();
        if (movedStrip && !hadFakeDrag) {
            // The strip moved (possibly only during inertia) but the pager never entered a fake
            // drag, so no settle callback will pull the strip back to the current page.
            mHost.resyncStripToPager();
        }
    }

    /** The strip's scrollX changed. Drive the pager toward the marker's fractional position. */
    void onStripScrollChanged() {
        if (!mEnabled || !(mStripTouchActive || mStripFlingActive)) {
            return;
        }
        if (!canDriveNow()) {
            if (mFakeDragging || mDriveSuspended || mStripFlingActive) {
                cancelDrive();
            }
            return;
        }
        final ViewPager2 pager = mHost.pager();
        final HorizontalScrollView scroll = mHost.tabsScroll();
        if (pager == null || scroll == null) {
            return;
        }
        final int tabCount = mHost.tabCount();
        final int viewport = scroll.getWidth();
        final int pageWidth = pagerWidth(pager);
        if (tabCount <= 0 || viewport <= 0 || pageWidth <= 0) {
            return;
        }

        final float target = markerPagerPosition(scroll, viewport, tabCount);
        if (Float.isNaN(target)) {
            return;
        }

        if (mFakeDragging && !pager.isFakeDragging()) {
            // ViewPager2 reset its fake drag (for example while stopping an old settle).
            mFakeDragging = false;
            finishDriveIfSuspended();
            return;
        }
        if (!mFakeDragging && !mHost.canStartStripDrive()) {
            return;
        }

        if (!mFakeDragging && pager.getScrollState() == ViewPager2.SCROLL_STATE_IDLE) {
            mPagerPosition = pager.getCurrentItem();
            mPagerPositionValid = true;
        }
        if (!mPagerPositionValid) {
            if (pager.getScrollState() != ViewPager2.SCROLL_STATE_IDLE) {
                return;
            }
            mPagerPosition = pager.getCurrentItem();
            mPagerPositionValid = true;
        }

        // Suppression starts with the first real strip movement, even if fake drag has to be
        // retried on the next frame, so a settling pager cannot overwrite the strip under the
        // finger.
        mStripMoved = true;
        if (!mFakeDragging && !startFakeDrag(pager)) {
            return;
        }
        notifyStripScrollHaptic(scroll, target, tabCount);

        final float deltaPx = (target - mPagerPosition) * pageWidth;
        if (Math.abs(deltaPx) < 0.5f) {
            return;
        }
        final int seq = mPagerCallbackSeq;
        final float before = mPagerPosition;
        final boolean moved = pager.fakeDragBy(-deltaPx);
        if (!moved || !pager.isFakeDragging()) {
            mFakeDragging = false;
            finishDriveIfSuspended();
            return;
        }
        if (mPagerCallbackSeq == seq) {
            // Guard against a missing callback for a sub-pixel-offset scroll: keep the tracked
            // position in step with the pixels actually handed to the pager.
            final float next = before + deltaPx / pageWidth;
            mPagerPosition = Math.max(0f, Math.min(tabCount - 1f, next));
            mPagerPositionValid = true;
        }
    }

    /** Pager scroll callback: remember its exact fractional position before any early exit. */
    void onPagerScrolled(int position, float positionOffset) {
        mPagerPosition = position + positionOffset;
        mPagerPositionValid = true;
        mPagerCallbackSeq++;
    }

    /** Pager settled/reset to an integer position. */
    void onPagerReset(int position) {
        mPagerPosition = position;
        mPagerPositionValid = true;
        mPagerCallbackSeq++;
    }

    /**
     * Plays the shared soft tick whenever the marker crosses from one tab's half of the strip
     * into the next, i.e. when the terminal selected by scrolling the tab panel changes. The
     * baseline comes from the pager position at gesture start, so a fast first move still ticks;
     * a 4 dp deadband around the last tick matches scrollbar marks and prevents jitter chatter.
     */
    private void notifyStripScrollHaptic(@NonNull HorizontalScrollView scroll, float target,
                                         int tabCount) {
        final int page = clampPage(Math.round(target), tabCount);
        final int previous = mHapticPage >= 0
                ? mHapticPage
                : clampPage(Math.round(mPagerPosition), tabCount);
        final int scrollX = scroll.getScrollX();
        if (mHapticRearmAnchorX >= 0
                && Math.abs(scrollX - mHapticRearmAnchorX) >= HAPTIC_REARM_DP
                        * scroll.getResources().getDisplayMetrics().density) {
            mHapticRearmAnchorX = -1;
        }
        if (page == previous) {
            mHapticPage = page;
            return;
        }
        mHapticPage = page;
        if (mHapticRearmAnchorX >= 0 || !mHost.shouldHapticOnTabStripScroll()) {
            return;
        }
        TerminalHapticFeedback.performTick(scroll);
        mHapticRearmAnchorX = scrollX;
    }

    private static int clampPage(int page, int tabCount) {
        return Math.max(0, Math.min(tabCount - 1, page));
    }

    private void clearStripDriveFlags() {
        mStripTouchActive = false;
        mStripFlingActive = false;
        mStripMoved = false;
    }

    /** Abort any strip-driven pager gesture and restore the pager's placeholder. */
    void cancelDrive() {
        clearStripDriveFlags();
        mHapticPage = -1;
        mHapticRearmAnchorX = -1;
        mOverscrollMirrorArmed = false;
        mHost.clearPagerOverscroll();
        mHost.clearStripOverscroll();
        // Stop the physical inertia too; the callback is a no-op now that our flag is clear.
        mHost.stopStripFling();
        endFakeDrag();
        finishDriveIfSuspended();
    }

    private boolean canDriveNow() {
        return mHost.stripReady()
                && mHost.layoutLive()
                && !mHost.overviewFrozen()
                && !mHost.tabDragActive()
                && !mHost.geometryAnimationRunning()
                && !mHost.pinActive();
    }

    private void syncPagerPositionIfIdle() {
        final ViewPager2 pager = mHost.pager();
        if (pager != null && pager.getScrollState() == ViewPager2.SCROLL_STATE_IDLE) {
            mPagerPosition = pager.getCurrentItem();
            mPagerPositionValid = true;
        }
    }

    private boolean startFakeDrag(@NonNull ViewPager2 pager) {
        mHost.beginPagerStripDrive();
        mDriveSuspended = true;
        final boolean began = pager.beginFakeDrag();
        if (!began || !pager.isFakeDragging()) {
            finishDriveIfSuspended();
            return false;
        }
        mFakeDragging = true;
        return true;
    }

    private void endFakeDrag() {
        if (!mFakeDragging) {
            return;
        }
        // Clear the flag BEFORE endFakeDrag(): its synchronous settle callbacks must go back
        // through the normal pager-to-strip follow path and pull the strip to the landing page.
        mFakeDragging = false;
        final ViewPager2 pager = mHost.pager();
        if (pager != null && pager.isFakeDragging()) {
            pager.endFakeDrag();
        }
    }

    private void finishDriveIfSuspended() {
        if (!mDriveSuspended) {
            return;
        }
        mDriveSuspended = false;
        mHost.finishPagerStripDrive();
    }

    private static int pagerWidth(@NonNull ViewPager2 pager) {
        int width = pager.getWidth() - pager.getPaddingLeft() - pager.getPaddingRight();
        return width > 0 ? width : pager.getWidth();
    }

    /**
     * Fractional pager position selected by the strip's viewport-center marker, or NaN when
     * the tab geometry is not usable yet.
     */
    private float markerPagerPosition(@NonNull HorizontalScrollView scroll, int viewport,
                                      int tabCount) {
        final int marker = scroll.getScrollX() + viewport / 2;
        final View first = mHost.tabAt(0);
        final View last = mHost.tabAt(tabCount - 1);
        if (first == null || last == null) {
            return Float.NaN;
        }
        final int firstCenter = tabCenter(first);
        if (marker <= firstCenter) {
            return 0f;
        }
        final int lastCenter = tabCenter(last);
        if (marker >= lastCenter) {
            return tabCount - 1;
        }
        for (int i = 0; i < tabCount - 1; i++) {
            final View left = mHost.tabAt(i);
            final View right = mHost.tabAt(i + 1);
            if (left == null || right == null) {
                continue;
            }
            final int leftCenter = tabCenter(left);
            final int rightCenter = tabCenter(right);
            if (marker <= rightCenter) {
                if (rightCenter <= leftCenter) {
                    return i;
                }
                float fraction = (marker - leftCenter) / (float) (rightCenter - leftCenter);
                if (fraction < 0f) {
                    fraction = 0f;
                } else if (fraction > 1f) {
                    fraction = 1f;
                }
                return i + fraction;
            }
        }
        return tabCount - 1;
    }

    private static int tabCenter(@NonNull View tab) {
        return tab.getLeft() + tab.getWidth() / 2;
    }
}
