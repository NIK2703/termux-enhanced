package com.termux.app.terminal.overview;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;


import com.termux.app.TermuxAppConstants;

import java.util.ArrayList;
import java.util.List;

/**
 * One animator for every structural grid change.
 *
 * <p>The controller translates survivors from their old visual centres into the new slots and, when
 * the viewport also moves, compensates that scroll with the same progress. No second settle or
 * layout-driven scroll animation is started. Rows and session counts never appear here: only card
 * centres and scroll offsets.</p>
 */
public final class SessionOverviewLayoutTransitionController {

    private final SessionOverviewGridView mGrid;
    @Nullable
    private final SessionOverviewScrollView mScrollView;

    private final List<View> mCards = new ArrayList<>();
    private float[] mFromX = new float[0];
    private float[] mFromY = new float[0];
    private float[] mStartX = new float[0];
    private float[] mStartY = new float[0];

    private boolean mSeeded;
    private boolean mUseClamp;
    private int mOldScrollY;
    private int mSeedVisualOffset;
    private int mTargetScrollY;
    private boolean mClamped;

    private int mGeneration;
    @Nullable
    private Runnable mBeginRunnable;
    @Nullable
    private ValueAnimator mAnimator;

    /**
     * Runs after a layout that was already requested when the plan was seeded. The post keeps the
     * begin pass behind the scroll view's own layout, where a removal clamp is reported.
     */
    @Nullable
    private View.OnLayoutChangeListener mLayoutListener;

    public SessionOverviewLayoutTransitionController(@NonNull SessionOverviewGridView grid,
                                              @Nullable SessionOverviewScrollView scrollView) {
        mGrid = grid;
        mScrollView = scrollView;
        mLayoutListener = (view, left, top, right, bottom,
                           oldLeft, oldTop, oldRight, oldBottom) -> {
            if (!mSeeded || mBeginRunnable == null) {
                return;
            }
            view.removeOnLayoutChangeListener(mLayoutListener);
            mGrid.post(mBeginRunnable);
        };
    }

    public boolean isActive() {
        return mSeeded || mAnimator != null;
    }

    /**
     * Seed translations before the model's layout pass so the new slots are never painted in their
     * final position for a frame. Call {@link #begin()} once the new layout has happened.
     *
     * @param fromXs/fromYs content centres captured before the change; the old structural offset
     *                     is carried separately
     * @param targetXs/targetYs predicted centres from the new geometry
     * @param targetScrollY explicit scroll target, ignored when {@code useClamp} is true
     * @param useClamp true for removals: the platform's layout clamp supplies the target
     */
    public void seed(@NonNull List<View> cards,
              @NonNull float[] fromXs, @NonNull float[] fromYs,
              @NonNull float[] targetXs, @NonNull float[] targetYs,
              int targetScrollY, boolean useClamp) {
        cancel();
        final int count = Math.min(cards.size(),
                Math.min(Math.min(fromXs.length, fromYs.length),
                        Math.min(targetXs.length, targetYs.length)));
        if (count == 0) {
            return;
        }

        mCards.clear();
        mFromX = new float[count];
        mFromY = new float[count];
        mStartX = new float[count];
        mStartY = new float[count];
        for (int i = 0; i < count; i++) {
            final View view = cards.get(i);
            mCards.add(view);
            mFromX[i] = fromXs[i];
            mFromY[i] = fromYs[i];
            mStartX[i] = fromXs[i] - targetXs[i];
            mStartY[i] = fromYs[i] - targetYs[i];
            view.setTranslationX(mStartX[i]);
            view.setTranslationY(mStartY[i]);
        }

        mUseClamp = useClamp;
        mClamped = false;
        // Captured centres are content coordinates without any scroll displacement. The old
        // visual position is therefore from - oldScroll + oldSettleOffset; keeping oldScroll real
        // and carrying the settle offset separately avoids counting it twice on interruption.
        mOldScrollY = mScrollView == null ? 0 : mScrollView.getScrollY();
        mSeedVisualOffset = mScrollView == null
                ? 0 : Math.round(mScrollView.getSettleOffsetPx());
        if (mScrollView != null) {
            // A layout-driven scrollToActiveCard() can start its own settle before the post-layout
            // start callback reaches us. This transition owns scroll from here on, so stop that
            // settle now and keep the old structural offset until begin() recomputes it.
            mScrollView.finishContentTransition();
            mScrollView.setProgrammaticScrollOffsetPx(mSeedVisualOffset);
        }
        mTargetScrollY = targetScrollY;
        mSeeded = true;

        final int generation = ++mGeneration;
        mBeginRunnable = () -> {
            if (generation == mGeneration) {
                begin();
            }
        };
        if (mGrid.isLayoutRequested()) {
            // A removal seeds before the traversal. Waiting for the actual layout keeps the old
            // centres on screen and lets the scroll view report its clamp before the animation
            // starts. The listener only schedules begin; the post then runs after the parent
            // scroll view has finished its own layout pass.
            mGrid.addOnLayoutChangeListener(mLayoutListener);
        } else {
            mGrid.post(mBeginRunnable);
        }
    }

    /** Fold a real clamp that happened during layout into this transition instead of starting a new settle. */
    public void onContentClamped(int before, int after) {
        if (!mSeeded) {
            return;
        }
        if (after == before) {
            return;
        }
        mClamped = true;
        if (mScrollView != null) {
            // The layout frame is about to draw. Apply the folded offset now so the clamp cannot
            // flash before the posted begin() pass.
            mScrollView.setProgrammaticScrollOffsetPx(
                    TransitionMath.offsetAfterClamp(
                            mSeedVisualOffset, mOldScrollY, after));
        }
    }

    private void begin() {
        if (!mSeeded) {
            return;
        }
        if (mCards.isEmpty()) {
            finishNow();
            return;
        }
        final int count = mCards.size();
        if (!seedStartOffsets(count)) {
            // The seed is posted only after the layout it depends on. A card that still has no
            // bounds cannot be animated safely; apply the final geometry instead of polling.
            finishNow();
            return;
        }
        mSeeded = false;
        mBeginRunnable = null;
        mGrid.removeOnLayoutChangeListener(mLayoutListener);

        final int offset = resolveBeginScrollOffset();
        if (mScrollView != null) {
            mScrollView.setProgrammaticScrollOffsetPx(offset);
        }

        final boolean hasCardMotion = applyStartTranslations(count);
        final boolean hasScroll = offset != 0 || mClamped;
        if (!hasCardMotion && !hasScroll) {
            clear();
            return;
        }
        startBeginAnimator(offset, hasScroll);
    }

    private boolean seedStartOffsets(int count) {
        for (int i = 0; i < count; i++) {
            final View view = mCards.get(i);
            if (!view.isAttachedToWindow() || view.getWidth() <= 0 || view.getHeight() <= 0) {
                return false;
            }
            final float baseX = view.getLeft() + view.getWidth() / 2f;
            final float baseY = view.getTop() + view.getHeight() / 2f;
            mStartX[i] = mFromX[i] - baseX;
            mStartY[i] = mFromY[i] - baseY;
        }
        return true;
    }

    private int resolveBeginScrollOffset() {
        if (mScrollView == null) {
            return 0;
        }
        if (mUseClamp) {
            mTargetScrollY = mScrollView.getScrollY();
            return TransitionMath.offsetAfterClamp(
                    mSeedVisualOffset, mOldScrollY, mScrollView.getScrollY());
        }
        final int maxScroll = Math.max(0, mGrid.getHeight() - mScrollView.getHeight());
        mTargetScrollY = SessionOverviewTransitionMath.clamp(mTargetScrollY, 0, maxScroll);
        if (mScrollView.getScrollY() != mTargetScrollY) {
            mScrollView.scrollTo(0, mTargetScrollY);
        }
        return TransitionMath.offsetAfterClamp(
                mSeedVisualOffset, mOldScrollY, mScrollView.getScrollY());
    }

    private boolean applyStartTranslations(int count) {
        boolean hasCardMotion = false;
        for (int i = 0; i < count; i++) {
            final View view = mCards.get(i);
            view.setTranslationX(mStartX[i]);
            view.setTranslationY(mStartY[i]);
            if (mStartX[i] != 0f || mStartY[i] != 0f) {
                hasCardMotion = true;
            }
        }
        return hasCardMotion;
    }

    private void startBeginAnimator(int offset, boolean hasScroll) {
        final ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(TransitionMath.durationMs(hasScroll));
        animator.setInterpolator(hasScroll
                ? SessionOverviewMotion.SCROLL : SessionOverviewMotion.DECELERATE);
        animator.addUpdateListener(animation -> applyBeginFrame(animation, offset));
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (mAnimator != animation) {
                    return;
                }
                clear();
            }
        });
        mAnimator = animator;
        animator.start();
    }

    private void applyBeginFrame(@NonNull Animator animation, int offset) {
        if (mAnimator != animation) {
            return;
        }
        final float progress = (float) ((ValueAnimator) animation).getAnimatedValue();
        for (int i = 0; i < mCards.size(); i++) {
            final View view = mCards.get(i);
            view.setTranslationX(TransitionMath.remaining(mStartX[i], progress));
            view.setTranslationY(TransitionMath.remaining(mStartY[i], progress));
        }
        if (mScrollView != null) {
            mScrollView.setProgrammaticScrollOffsetPx(
                    TransitionMath.remaining(offset, progress));
        }
    }

    /** Apply the final state now: no translation and no visual scroll offset. */
    public void finishNow() {
        if (!isActive()) {
            return;
        }
        final List<View> views = new ArrayList<>(mCards);
        cancel();
        for (View view : views) {
            view.setTranslationX(0f);
            view.setTranslationY(0f);
        }
        if (mScrollView != null) {
            mScrollView.setProgrammaticScrollOffsetPx(0f);
        }
    }

    /** Drop state without animating; used when another plan is about to seed from live bounds. */
    public void cancelForModelChange() {
        cancel();
    }

    private void cancel() {
        mGeneration++;
        mGrid.removeOnLayoutChangeListener(mLayoutListener);
        if (mBeginRunnable != null) {
            mGrid.removeCallbacks(mBeginRunnable);
            mBeginRunnable = null;
        }
        final ValueAnimator animator = mAnimator;
        mAnimator = null;
        if (animator != null) {
            animator.removeAllUpdateListeners();
            animator.removeAllListeners();
            animator.cancel();
        }
        mSeeded = false;
        mCards.clear();
        mFromX = new float[0];
        mFromY = new float[0];
        mStartX = new float[0];
        mStartY = new float[0];
    }

    private void clear() {
        for (View view : mCards) {
            view.setTranslationX(0f);
            view.setTranslationY(0f);
        }
        if (mScrollView != null) {
            mScrollView.setProgrammaticScrollOffsetPx(0f);
        }
        cancel();
    }

    /**
     * Pure arithmetic for the one structural layout transition.
     *
     * <p>The animator owns card translations and a scroll offset with a single progress value. These
     * helpers contain no Android state so timing and clamp composition can be tested directly.</p>
     */
    public static final class TransitionMath {

        private TransitionMath() {}

        /** Cards only move on the standard card curve; a scrolling transition uses the scroll curve. */
        public static long durationMs(boolean hasScroll) {
            return hasScroll ? TermuxAppConstants.Overview.SCROLL_DURATION_MS
                    : TermuxAppConstants.Overview.SETTLE_DURATION_MS;
        }

        /** Value remaining when the transition is at {@code progress} (0 = start, 1 = end). */
        public static float remaining(float start, float progress) {
            final float p = progress <= 0f ? 0f : progress >= 1f ? 1f : progress;
            return start * (1f - p);
        }

        /**
         * Fold a layout clamp into the visual offset. The real scroll already moved from
         * {@code scrollBefore} to {@code scrollAfter}; the offset keeps the first frame unchanged.
         */
        public static int offsetAfterClamp(int previousOffset, int scrollBefore, int scrollAfter) {
            return previousOffset + scrollAfter - scrollBefore;
        }

        /** True when any positional channel still has motion at progress 0. */
        public static boolean hasMotion(float[] translations, float scrollOffset) {
            if (scrollOffset != 0f) {
                return true;
            }
            if (translations == null) {
                return false;
            }
            for (float value : translations) {
                if (value != 0f) {
                    return true;
                }
            }
            return false;
        }
    }
}
