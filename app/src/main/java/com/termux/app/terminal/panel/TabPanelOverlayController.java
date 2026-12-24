package com.termux.app.terminal.panel;

import android.animation.ValueAnimator;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.RelativeLayout;

import androidx.annotation.Nullable;
import androidx.viewpager2.widget.ViewPager2;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.terminal.pager.TerminalPagerAdapter;
import com.termux.view.TerminalView;

/**
 * Makes the session tab strip a transient overlay on top of the terminal.
 *
 * <p>The strip is never {@code GONE} or {@code INVISIBLE}: it has to stay measured so the
 * floating controls know how far to rise, and the overview's anchor logic expects a laid-out
 * tab panel. Visibility is therefore expressed as alpha, with touch dispatch disabled while the
 * alpha is zero. Pager scrolling reveals the strip, each further scroll or panel interaction
 * resets a 1.5-second timer, and the strip then fades back out. A terminal touch, an extra-key
 * press, or a press on the input panel or one of its floating buttons starts hiding it at once:
 * those surfaces own the user's attention from then on.</p>
 *
 * <p>In the bottom arrangement the three over-terminal controls (the pencil, the quick actions
 * and the floating input panel) rise by the panel's height while it is visible. In the top
 * arrangement they stay put: the strip occupies the terminal's top edge and nothing hangs below
 * it.</p>
 */
public final class TabPanelOverlayController {

    private final TermuxActivity mActivity;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final Runnable mAutoHide = this::hide;

    @Nullable private final ViewPager2 mPager;
    @Nullable private final TabPanelLayout mTabPanel;
    @Nullable private final View mToggleButton;
    @Nullable private final View mActionRow;
    @Nullable private final View mInputPanel;

    private static final int LIFT_HOLD_NONE = 0;
    private static final int LIFT_HOLD_OVERVIEW_OPENING = 1;
    private static final int LIFT_HOLD_OVERVIEW_CLOSING = 2;

    /** Target visibility: true from the start of a fade-in until the start of a fade-out. */
    private boolean mVisible;
    /**
     * Non-none while the overview owns a hidden strip but the floating controls still have to
     * sit at a lift. Opening freezes the lift the pencil was painted at until its flight captures
     * it; closing uses the strip's final position so the return flight lands there.
     */
    private int mLiftHoldMode = LIFT_HOLD_NONE;
    private int mHeldLiftPx;
    /** True while a finger is down on the panel; the idle timer must not hide it mid-gesture. */
    private boolean mPanelInteracting;

    private final View.OnLayoutChangeListener mTabPanelLayoutListener =
        (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            if (mVisible) {
                refreshLift(true);
            }
        };

    private final ViewPager2.OnPageChangeCallback mPageCallback =
        new ViewPager2.OnPageChangeCallback() {
            @Override
            public void onPageScrolled(int position, float positionOffset,
                                       int positionOffsetPixels) {
                onPagerScrolled(position, positionOffset);
            }

            @Override
            public void onPageScrollStateChanged(int state) {
                // Done as soon as the pager itself says that a drag or settle started, so the
                // strip is there on the first visible movement rather than after the offset has
                // already changed. Repeated callbacks only restart the idle timer.
                if (state != ViewPager2.SCROLL_STATE_IDLE) {
                    show();
                }
            }

            @Override
            public void onPageSelected(int position) {
                // The active page (and with it the scrollbar thumb) changes here. Let the pager
                // finish its bookkeeping first, then hand the old thumb back its alpha.
                if (mEnabled && !mDestroyed && mPager != null) {
                    mPager.post(TabPanelOverlayController.this::updateScrollbarOcclusion);
                }
            }
        };

    private boolean mEnabled;
    private boolean mInitialized;
    private boolean mDestroyed;
    private boolean mHasScrollSample;
    private int mLastPosition;
    private float mLastOffset;

    private int mCurrentLift;
    @Nullable private ValueAnimator mLiftAnimator;
    /** Target of {@link #mLiftAnimator}; valid only while that animator is running. */
    private int mLiftAnimatorTarget;

    /** Thumb View whose alpha this controller currently owns, if any. */
    @Nullable private View mFadedScrollbarThumb;
    private final Rect mThumbCapsule = new Rect();
    private final Rect mPanelBounds = new Rect();
    private final int[] mThumbLocation = new int[2];
    private final int[] mPanelLocation = new int[2];

    public TabPanelOverlayController(@androidx.annotation.NonNull TermuxActivity activity) {
        mActivity = activity;
        mPager = activity.getTerminalPager();
        mTabPanel = activity.findViewById(R.id.session_tabs_container);
        mToggleButton = activity.findViewById(R.id.toggle_text_input_button);
        mActionRow = activity.findViewById(R.id.input_panel_actions);
        mInputPanel = activity.findViewById(R.id.terminal_toolbar_text_input_container);

        if (mTabPanel != null) {
            mTabPanel.setInteractionListener(new TabPanelLayout.InteractionListener() {
                @Override
                public void onInteractionStart() {
                    onPanelInteractionStart();
                }

                @Override
                public void onInteractionEnd() {
                    onPanelInteractionEnd();
                }
            });
            mTabPanel.addOnLayoutChangeListener(mTabPanelLayoutListener);
        }
        if (mPager != null) {
            mPager.registerOnPageChangeCallback(mPageCallback);
        }
        setEnabled(activity.isTabPanelOverTerminal());
    }

    /**
     * Apply the preference. Disabling restores the ordinary, always-visible strip immediately;
     * enabling starts hidden and waits for the next pager scroll.
     */
    public void setEnabled(boolean enabled) {
        if (mInitialized && mEnabled == enabled) {
            return;
        }
        mInitialized = true;
        mEnabled = enabled;
        if (enabled) {
            hideImmediately();
        } else {
            mHandler.removeCallbacks(mAutoHide);
            mVisible = false;
            clearLiftHold();
            mPanelInteracting = false;
            restoreFadedScrollbarThumb();
            if (mTabPanel != null) {
                mTabPanel.animate().cancel();
                mTabPanel.setAlpha(1f);
                mTabPanel.setTouchPassthrough(false);
            }
            animateLift(0, 0);
        }
    }

    /** A pager callback; only real page movement counts, not layout-time repeats. */
    private void onPagerScrolled(int position, float offset) {
        if (!mEnabled || mDestroyed) {
            return;
        }

        final boolean meaningful = mHasScrollSample
            && Policy.isScrollSample(mLastPosition, mLastOffset, position, offset);
        mLastPosition = position;
        mLastOffset = offset;
        mHasScrollSample = true;

        // A callback that repeats the current position with the pager idle came from a layout
        // pass, not from the user. Revealing then would pop the strip on rotation, IME resize or
        // any other relayout.
        if (!meaningful && mPager != null
                && mPager.getScrollState() == ViewPager2.SCROLL_STATE_IDLE) {
            return;
        }
        if (mActivity.isSessionOverviewShowing()) {
            return;
        }
        show();
    }

    /** Reveal the strip and restart the auto-hide timer. */
    public void show() {
        show(true);
    }

    private void show(boolean animateAlpha) {
        if (!mEnabled || mDestroyed || mActivity.isSessionOverviewShowing()) {
            return;
        }

        mHandler.removeCallbacks(mAutoHide);
        final boolean wasVisible = mVisible;
        mVisible = true;
        // The strip is taking over now, so its normal visible lift applies from here on.
        clearLiftHold();
        // A pager scroll emits a state callback and then a scroll callback on every frame.
        // Once the fade/rise is running, only the idle timer may move; restarting the
        // animations here would make them chase a moving start value on every frame.
        if (mTabPanel != null) {
            mTabPanel.setTouchPassthrough(false);
            if (!animateAlpha) {
                mTabPanel.animate().cancel();
                mTabPanel.setAlpha(1f);
            } else if (!wasVisible) {
                mTabPanel.animate().cancel();
                mTabPanel.animate().alpha(1f)
                    .setDuration(Policy.FADE_IN_MS)
                    .setUpdateListener(animation -> updateScrollbarOcclusion())
                    .withEndAction(this::updateScrollbarOcclusion)
                    .start();
            }
        }
        if (!wasVisible || !animateAlpha) {
            refreshLift(true);
        }
        // The alpha animator drives the thumb fade while the strip is moving. This call covers
        // both the already-visible case (a page change or a new tab position) and the first
        // frame after the strip becomes opaque.
        updateScrollbarOcclusion();
        mHandler.postDelayed(mAutoHide, Policy.AUTO_HIDE_DELAY_MS);
    }

    /**
     * Reveal the strip at full opacity and restart the auto-hide timer, without an alpha fade.
     *
     * <p>Used when another surface has already faded the same strip pixels in. The overview's
     * closing tab-panel ghost is fully opaque on its last frame; starting the ordinary reveal
     * after that ghost is removed makes the live tabs replay a second fade out of transparency.
     * The live strip takes over in the same frame instead.</p>
     */
    public void showImmediately() {
        show(false);
    }

    /** Fade the strip out after the idle delay or when the user scrolls the terminal. */
    public void hide() {
        if (!mEnabled || mDestroyed) {
            return;
        }
        // A long press or drag owns the strip until its release. The idle timer may fire in the
        // meantime; dropping it here keeps the panel from fading under the finger.
        if (mPanelInteracting) {
            return;
        }
        // A fling or wheel can report many scrolls per second. Once the fade-out has started,
        // another hide must not cancel and restart its alpha animation on every frame.
        if (!mVisible) {
            return;
        }
        mHandler.removeCallbacks(mAutoHide);
        mVisible = false;
        if (mTabPanel != null) {
            // From this point the strip is decoration: never let a fade-out swallow a touch
            // aimed at the terminal underneath.
            mTabPanel.setTouchPassthrough(true);
            mTabPanel.animate().cancel();
            mTabPanel.animate().alpha(0f)
                .setDuration(Policy.FADE_OUT_MS)
                .setUpdateListener(animation -> updateScrollbarOcclusion())
                .withEndAction(this::updateScrollbarOcclusion)
                .start();
        }
        refreshLift(true);
        // The update listener restores the thumb as the strip fades. Run once now as well so the
        // ownership is dropped even when the alpha animation has nothing to animate.
        updateScrollbarOcclusion();
    }

    /** Hide without animating, e.g. when the overview opens or the activity leaves the front. */
    public void hideImmediately() {
        if (!mEnabled) {
            return;
        }
        clearLiftHold();
        hidePanelImmediately();
        animateLift(0, 0);
    }

    /**
     * Hide the strip for the overview while leaving the floating controls where they are
     * painted. The opening flight captures the pencil's source after this call, so resetting the
     * lift here would make the pencil-to-plus animation start below the over-terminal strip.
     */
    public void holdLiftForOverviewOpening() {
        if (!mEnabled) {
            return;
        }
        mLiftHoldMode = LIFT_HOLD_OVERVIEW_OPENING;
        mHeldLiftPx = Math.max(0, mCurrentLift);
        hidePanelImmediately();
        animateLift(mHeldLiftPx, 0);
    }

    private void hidePanelImmediately() {
        mHandler.removeCallbacks(mAutoHide);
        mVisible = false;
        // Set this before disabling touch: setTouchPassthrough() ends an in-flight gesture and
        // must not let that end callback reveal the strip again.
        mPanelInteracting = false;
        if (mTabPanel != null) {
            mTabPanel.animate().cancel();
            mTabPanel.setAlpha(0f);
            mTabPanel.setTouchPassthrough(true);
        }
        updateScrollbarOcclusion();
    }

    /**
     * A finger landed on the strip. Restart the idle timer and keep the panel awake for the whole
     * gesture, so a tap, drag, long press or tab close does not race the 1.5-second hide.
     */
    private void onPanelInteractionStart() {
        if (!mEnabled || mDestroyed) {
            return;
        }
        mPanelInteracting = true;
        show();
    }

    /** The panel gesture ended; start a full idle interval from the release. */
    private void onPanelInteractionEnd() {
        if (!mPanelInteracting) {
            return;
        }
        mPanelInteracting = false;
        if (!mEnabled || mDestroyed || !mVisible) {
            return;
        }
        show();
    }

    /**
     * Called for every terminal frame while this controller is live. The scrollbar thumb is a
     * sibling View that moves with the transcript and the over-drag, so an idle strip whose
     * timer is still running must be able to pick up a thumb that just moved under it.
     */
    public void onTerminalScreenUpdated() {
        if (!mEnabled || mDestroyed || !mVisible) {
            return;
        }
        updateScrollbarOcclusion();
    }

    /**
     * Lift the hidden controls to the position the strip will occupy when the overview closes.
     *
     * <p>The closing transition draws its own copy of the strip at the final position, but the
     * live strip stays hidden until the copy is removed. The add-button return flight starts
     * before that hand-off and follows the pencil's live Y, so the pencil has to be lifted
     * first. Keeping this state through the close also stops a layout pass from putting the
     * hidden controls back on their unlifted layout position while the flight is still running.
     * The normal reveal clears it and leaves the lift where it already is.</p>
     */
    public void prepareLiftForOverviewClose() {
        if (!mEnabled || mDestroyed) {
            return;
        }
        mLiftHoldMode = LIFT_HOLD_OVERVIEW_CLOSING;
        refreshLift(false);
    }

    /**
     * Drop the opening hold once the pencil flight has captured its source. The controls are
     * hidden behind the overview now, so they can return to their unlifted layout position.
     */
    public void releaseOverviewOpeningLift() {
        if (mLiftHoldMode != LIFT_HOLD_OVERVIEW_OPENING) {
            return;
        }
        clearLiftHold();
        animateLift(0, 0);
    }

    /** Stop the pager callback, timer and animations before the activity goes away. */
    public void destroy() {
        mDestroyed = true;
        mHandler.removeCallbacks(mAutoHide);
        restoreFadedScrollbarThumb();
        if (mPager != null) {
            mPager.unregisterOnPageChangeCallback(mPageCallback);
        }
        mPanelInteracting = false;
        if (mTabPanel != null) {
            mTabPanel.setInteractionListener(null);
            mTabPanel.removeOnLayoutChangeListener(mTabPanelLayoutListener);
            mTabPanel.animate().cancel();
        }
        if (mLiftAnimator != null) {
            final ValueAnimator running = mLiftAnimator;
            mLiftAnimator = null;
            running.cancel();
        }
        clearLiftHold();
        applyLift(0);
    }

    private boolean isPanelVisible() {
        return mEnabled && !mDestroyed && mTabPanel != null && mTabPanel.getAlpha() > 0f;
    }

    private static boolean isThumbOccludable(@Nullable View thumb) {
        return thumb != null && thumb.getVisibility() == View.VISIBLE && thumb.isAttachedToWindow();
    }

    /**
     * Fade the scrollbar thumb out while the strip covers it.
     *
     * <p>The thumb is a real sibling View, not part of the terminal bitmap, so {@code alpha}
     * on that View is the cheapest way to fade the capsule and its elevation shadow together.
     * The thumb follows the strip while the strip animates: at half-visible strip alpha the
     * overlapping thumb is half transparent. A thumb that is outside the strip keeps alpha 1,
     * so the scrollbar still works normally when it is nowhere near the tabs.</p>
     */
    private void updateScrollbarOcclusion() {
        if (!isPanelVisible()) {
            restoreFadedScrollbarThumb();
            return;
        }
        final TerminalView terminal = mActivity.getActiveTerminalView();
        final View thumb = terminal != null ? terminal.getScrollbarThumbView() : null;
        if (!isThumbOccludable(thumb)) {
            restoreFadedScrollbarThumb();
            return;
        }
        if (mFadedScrollbarThumb != thumb) {
            // A swipe can change the active page while the strip is still up. Hand the previous
            // thumb back before taking over the new one so a recycled page never stays blank.
            restoreFadedScrollbarThumb();
            mFadedScrollbarThumb = thumb;
        }
        thumb.setAlpha(scrollbarThumbOverlapsPanel(thumb) ? 1f - mTabPanel.getAlpha() : 1f);
    }

    private boolean scrollbarThumbOverlapsPanel(@androidx.annotation.NonNull View thumb) {
        // The thumb View keeps its rest height; the drawable bounds are the actual capsule (it
        // shrinks with a long transcript and anchors to one end during over-drag). Compare the
        // capsule, not the oversized View, or a thumb would start fading too early.
        final Drawable background = thumb.getBackground();
        mThumbCapsule.set(0, 0, thumb.getWidth(), thumb.getHeight());
        if (background != null && !background.getBounds().isEmpty()) {
            mThumbCapsule.set(background.getBounds());
        }
        if (mThumbCapsule.isEmpty()) {
            return false;
        }

        thumb.getLocationInWindow(mThumbLocation);
        mThumbCapsule.offset(mThumbLocation[0], mThumbLocation[1]);
        mTabPanel.getLocationInWindow(mPanelLocation);
        mPanelBounds.set(mPanelLocation[0], mPanelLocation[1],
            mPanelLocation[0] + mTabPanel.getWidth(), mPanelLocation[1] + mTabPanel.getHeight());
        return Rect.intersects(mThumbCapsule, mPanelBounds);
    }

    private void restoreFadedScrollbarThumb() {
        if (mFadedScrollbarThumb == null) {
            return;
        }
        mFadedScrollbarThumb.setAlpha(1f);
        mFadedScrollbarThumb = null;
    }

    /**
     * Recompute the lift after a layout or preference change. Called by the activity whenever the
     * bottom strip or the tab-panel position is re-decided.
     *
     * <p>A tab switch reapplies the target session's input-panel state, which runs
     * {@code applyBottomStripAnchors()} and therefore reaches this method while the reveal's
     * rise is still running. If the target has not changed, the running animator already owns
     * the motion: snapping to the same value here would cut the rise short and teleport the
     * floating controls to their final position.</p>
     */
    public void refreshLift() {
        refreshLift(false);
    }

    private void refreshLift(boolean animate) {
        if (mLiftHoldMode == LIFT_HOLD_OVERVIEW_OPENING) {
            animateLift(mHeldLiftPx, 0);
            return;
        }
        final int lift = liftTarget();
        if (mLiftHoldMode == LIFT_HOLD_OVERVIEW_CLOSING) {
            animateLift(lift, 0);
            return;
        }
        // A tab switch or a layout pass can re-enter while the reveal's rise is still running.
        // If the target has not changed, the running animator owns the motion; restarting it
        // would cut the rise short and teleport the controls to their final position.
        if (mLiftAnimator != null && mLiftAnimatorTarget == lift) {
            return;
        }
        final long duration = animate
            ? (mVisible ? Policy.FADE_IN_MS
                : Policy.FADE_OUT_MS)
            : 0L;
        animateLift(lift, duration);
    }

    private int liftTarget() {
        // An overview close already has its strip copy at the final position. Use the visible
        // lift while the real strip is still hidden, and apply it at once: the flight must not
        // follow a rise that the user cannot see behind the overview.
        final boolean liftAsVisible = mVisible
            || mLiftHoldMode == LIFT_HOLD_OVERVIEW_CLOSING;
        return Policy.liftPx(
            mEnabled, mActivity.isTabPanelAtBottom(), liftAsVisible,
            mTabPanel != null ? mTabPanel.getHeight() : 0,
            tabPanelBottomMarginPx());
    }

    private void clearLiftHold() {
        mLiftHoldMode = LIFT_HOLD_NONE;
        mHeldLiftPx = 0;
    }

    private int tabPanelBottomMarginPx() {
        if (mTabPanel == null) {
            return 0;
        }
        final ViewGroup.LayoutParams lp = mTabPanel.getLayoutParams();
        return lp instanceof RelativeLayout.LayoutParams
            ? ((RelativeLayout.LayoutParams) lp).bottomMargin : 0;
    }

    /**
     * Move every over-terminal control to {@code -lift} on Y. A single animator owns all of them
     * so the pencil, the action row and a floating input panel can never drift apart mid-fade.
     */
    private void animateLift(int targetLift, long duration) {
        if (mLiftAnimator != null) {
            // Clear the field first: cancel() delivers onAnimationEnd synchronously, and the
            // listener below would otherwise snap the lift to the OLD target before the new
            // animation can start from the current value.
            final ValueAnimator running = mLiftAnimator;
            mLiftAnimator = null;
            running.cancel();
        }
        mLiftAnimatorTarget = targetLift;
        if (duration <= 0 || mCurrentLift == targetLift) {
            mCurrentLift = targetLift;
            applyLift(mCurrentLift);
            return;
        }

        final int startLift = mCurrentLift;
        final ValueAnimator animator = ValueAnimator.ofInt(startLift, targetLift);
        animator.setDuration(duration);
        animator.setInterpolator(new DecelerateInterpolator());
        animator.addUpdateListener(a -> {
            mCurrentLift = (int) a.getAnimatedValue();
            applyLift(mCurrentLift);
        });
        animator.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                if (mLiftAnimator == animator) {
                    mLiftAnimator = null;
                    mCurrentLift = targetLift;
                    applyLift(mCurrentLift);
                }
            }
        });
        mLiftAnimator = animator;
        animator.start();
    }

    private void applyLift(int lift) {
        applyLiftToView(mToggleButton, lift);
        applyLiftToView(mActionRow, lift);
        applyLiftToView(mInputPanel, lift);
        refreshScrollbarButtonPositions();
    }

    /** Keep each page's scroll-to-bottom button on the same horizontal line as the lifted toggle. */
    private void refreshScrollbarButtonPositions() {
        if (mPager == null || !(mPager.getAdapter() instanceof TerminalPagerAdapter)) {
            return;
        }
        ((TerminalPagerAdapter) mPager.getAdapter())
                .forEachPageTerminalView(TerminalView::refreshScrollToBottomButtonPosition);
    }

    private void applyLiftToView(@Nullable View view, int lift) {
        if (view == null) {
            return;
        }
        // The input panel is only part of the overlay family while it floats over the terminal.
        // When it is the bottom strip, the tabs sit above it and it must stay where it is.
        final int effectiveLift = view == mInputPanel && !mActivity.isTextInputPanelOverTerminal()
            ? 0 : lift;
        view.setTranslationY(-effectiveLift);
    }

    /**
     * Timing and geometry decisions for the over-terminal tab panel.
     *
     * <p>Kept free of Android types so the two things that are easy to get wrong — when a pager
     * callback is a real scroll and how far the floating controls have to rise — can be pinned by
     * plain JVM tests.</p>
     */
    public static final class Policy {

        /** How long the strip stays visible after the last interaction or pager scroll. */
        public static final long AUTO_HIDE_DELAY_MS = 1_500L;

        /** Fade-in and rise duration. */
        public static final long FADE_IN_MS = 180L;

        /** Fade-out and settle-back duration. */
        public static final long FADE_OUT_MS = 220L;

        private Policy() {}

        /**
         * Whether a pager scroll callback actually moved the page.
         *
         * <p>ViewPager2 dispatches {@code onPageScrolled} on layout and when its current item is
         * re-applied, with the same position and offset it already reported. Those callbacks must not
         * reveal the strip: it would appear every time the activity is laid out.</p>
         */
        public static boolean isScrollSample(int previousPosition, float previousOffset,
                                             int position, float offset) {
            return position != previousPosition || Float.compare(offset, previousOffset) != 0;
        }

        /**
         * The distance the floating controls rise when the strip is at the bottom.
         *
         * @param tabPanelHeightPx       measured height of the tab panel.
         * @param tabPanelBottomMarginPx layout margin below the panel, if any.
         */
        public static int liftPx(int tabPanelHeightPx, int tabPanelBottomMarginPx) {
            return Math.max(0, tabPanelHeightPx) + Math.max(0, tabPanelBottomMarginPx);
        }

        /**
         * The effective lift: only a visible over-terminal strip at the bottom lifts anything.
         * A top strip is already at the terminal's edge and needs no movement.
         */
        public static int liftPx(boolean overTerminal, boolean tabsAtBottom, boolean visible,
                                 int tabPanelHeightPx, int tabPanelBottomMarginPx) {
            if (!overTerminal || !tabsAtBottom || !visible) {
                return 0;
            }
            return liftPx(tabPanelHeightPx, tabPanelBottomMarginPx);
        }
    }
}
