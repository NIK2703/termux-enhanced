package com.termux.app.terminal.tabs;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.app.terminal.shared.TabStripMetrics;

/**
 * Expands a newly added tab from width 0 to its stable selected-state width.
 *
 * <p>The pin makes the other tabs slide left while the (+) button stays fixed. The target width
 * comes from {@link TabStripRenderer.State#stableWidthPx}; the tab is then measured with that exact width
 * so its title is frozen at the final layout width. The root returns to the same stable width at
 * the end, never to {@code WRAP_CONTENT}.</p>
 *
 * <p>The animation owns both the running animators and the count the controller uses to decide
 * whether a close transition or selection animation may start.</p>
 */
public final class TabOpenAnimation {

    /** Controller metrics and completion hooks the animation needs. */
    public interface Host {
        ViewGroup tabsContainer();

        TabStripMetrics metrics();

        TabTitleLayoutRenderer titleLayout();

        void syncCloseGeometry();

        /** @param allFinished true when no open animation remains */
        void onOpenAnimationEnded(boolean allFinished);

        void schedulePinRelease();

        /** Progress of the width animation, 0..1, for synchronized scroll pinning. */
        void onOpenAnimationProgress(float fraction);
    }

    private static final int DURATION_MS = 300;
    private static final AccelerateDecelerateInterpolator ACCELERATE_DECELERATE =
            new AccelerateDecelerateInterpolator();

    private final Host mHost;
    private int mRunning;

    public TabOpenAnimation(Host host) {
        mHost = host;
    }

    public boolean running() {
        return mRunning > 0;
    }

    /** True while this tab's width is being driven by its open animation. */
    public static boolean isAnimating(View tabView) {
        return tabView != null
                && tabView.getTag(R.id.session_tab_open_anim_tag) instanceof Animator;
    }

    /** Safety net for a bulk cancel pass: the count must match the number of live animators. */
    public void clearRunningCount() {
        mRunning = 0;
    }

    /**
     * Finish every running open animation at its stable width without waiting for the reveal.
     * Used when an opaque overview snapshot covers the strip.
     */
    public void finishAll(ViewGroup container) {
        if (container == null) {
            return;
        }
        for (int i = 0, n = container.getChildCount() - 1; i < n; i++) {
            final View tabView = container.getChildAt(i);
            if (tabView == null) {
                continue;
            }
            final Object tag = tabView.getTag(R.id.session_tab_open_anim_tag);
            if (!(tag instanceof Animator)) {
                continue;
            }
            cancel(tabView);
            final TabStripRenderer.State state = TabStripRenderer.State.forView(tabView);
            final ViewGroup.LayoutParams lp = tabView.getLayoutParams();
            if (lp != null) {
                lp.width = state.stableWidthPx > 0
                        ? state.stableWidthPx : ViewGroup.LayoutParams.WRAP_CONTENT;
                tabView.setLayoutParams(lp);
            }
        }
        clearRunningCount();
    }

    private void prepareTitleForExpansion(@NonNull TabStripRenderer.State state) {
        // The expansion owns the title; a selection slide from a reused view must not survive
        // into the open animation.
        mHost.titleLayout().cancelTitleShift(state);
        TabTitleLayoutRenderer.cancelCloseFade(state);
        TabSwipeGhosts.remove(state);
        state.swipeTitleShifted = false;
        if (state.closeButton != null && state.closeButton.getVisibility() == View.VISIBLE) {
            state.closeButton.setAlpha(TabTitleLayoutRenderer.CLOSE_REST_ALPHA);
            TabTitleLayoutRenderer.setCloseClickable(state.closeButton, true);
        }
    }

    private int resolveTargetWidth(@NonNull TabStripRenderer.State state) {
        if (state.stableWidthPx > 0) {
            return state.stableWidthPx;
        }
        if (state.titleContentWidthPx >= 0) {
            final TabStripMetrics metrics = mHost.metrics();
            return TabWidthPolicy.stableWidth(metrics.padStartPx(), metrics.padEndPx(),
                    metrics.closeGapPx(), metrics.closeWidthPx(), state.titleContentWidthPx);
        }
        return 0;
    }

    public void start(final View tabView) {
        final ViewGroup container = mHost.tabsContainer();
        if (tabView == null || container == null) {
            return;
        }
        final TabStripMetrics metrics = mHost.metrics();
        metrics.ensureDimens();
        final ViewGroup.LayoutParams lp = tabView.getLayoutParams();
        if (lp == null) {
            return;
        }

        final TabStripRenderer.State state = TabStripRenderer.State.forView(tabView);
        prepareTitleForExpansion(state);
        final int targetWidth = resolveTargetWidth(state);
        if (targetWidth <= 0) {
            lp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
            tabView.setLayoutParams(lp);
            mHost.onOpenAnimationProgress(1f);
            return;
        }

        final int widthSpec = View.MeasureSpec.makeMeasureSpec(targetWidth,
                View.MeasureSpec.EXACTLY);
        final int heightSpec = View.MeasureSpec.makeMeasureSpec(metrics.tabHeightPx(),
                View.MeasureSpec.EXACTLY);
        tabView.measure(widthSpec, heightSpec);

        // The title is measured once at the width it will have after the expansion. During the
        // animation its layout width stays fixed, so the growing tab only clips it; the text is
        // never re-wrapped or re-truncated frame by frame. The title also fades in from fully
        // transparent in step with the width.
        final TextView titleView = prepareTitleForOpen(state);

        // Our per-frame width writes drive the reflow. CHANGING would animate the same bounds
        // and make the tab lag behind the pin. The coordinator gives a running open priority
        // over any fitted close's heir transition.
        mRunning++;
        mHost.syncCloseGeometry();

        final ValueAnimator anim = ValueAnimator.ofInt(0, targetWidth);
        anim.setDuration(DURATION_MS);
        anim.setInterpolator(ACCELERATE_DECELERATE);
        anim.addUpdateListener(animation ->
                applyOpenFrame(tabView, container, lp, titleView, animation));
        anim.addListener(createOpenEndListener(tabView, container, state, targetWidth));
        tabView.setTag(R.id.session_tab_open_anim_tag, anim);
        // The session-list notification that creates this tab runs a large synchronous block:
        // adapter rebuild, pager landing, IME reconciliation. Starting the animation clock here
        // lets it elapse before the first frame is drawn, so at normal speed the tab can jump
        // straight to its final width (the 10x-animator-scale test hides this because the clock
        // is ten times longer). Start on the next frame, after that block has returned and the
        // tab has been laid out at width 0.
        startOpenOnNextFrame(tabView, container, anim);
    }

    @Nullable
    private static TextView prepareTitleForOpen(@NonNull TabStripRenderer.State state) {
        final TextView titleView = state.titleView;
        if (titleView == null) {
            return null;
        }
        final ViewGroup.LayoutParams titleLp = titleView.getLayoutParams();
        final int measuredTitleWidth = titleView.getMeasuredWidth();
        final int titleWidth = measuredTitleWidth > 0 ? measuredTitleWidth : state.titleWidthPx;
        if (titleLp != null && titleWidth > 0) {
            titleLp.width = titleWidth;
            titleView.setLayoutParams(titleLp);
        }
        titleView.setAlpha(0f);
        return titleView;
    }

    private void applyOpenFrame(@NonNull View tabView, @NonNull ViewGroup container,
                                @NonNull ViewGroup.LayoutParams lp,
                                @Nullable TextView titleView,
                                @NonNull ValueAnimator animation) {
        if (tabView.getParent() != container) {
            return;
        }
        lp.width = (Integer) animation.getAnimatedValue();
        tabView.setLayoutParams(lp);
        if (titleView != null) {
            titleView.setAlpha(animation.getAnimatedFraction());
        }
        mHost.onOpenAnimationProgress(animation.getAnimatedFraction());
    }

    @NonNull
    private AnimatorListenerAdapter createOpenEndListener(@NonNull View tabView,
                                                           @NonNull ViewGroup container,
                                                           @NonNull TabStripRenderer.State state,
                                                           int targetWidth) {
        return new AnimatorListenerAdapter() {
            private boolean mFinished;

            @Override
            public void onAnimationEnd(Animator animation) {
                if (mFinished) {
                    return;
                }
                mFinished = true;
                if (tabView.getTag(R.id.session_tab_open_anim_tag) == animation) {
                    finishOpenAnimation(tabView, container, state, targetWidth);
                }
                onEnded();
                if (mRunning == 0) {
                    // Let the pager settle before deciding whether the added tab became active.
                    mHost.schedulePinRelease();
                }
            }
        };
    }

    private void finishOpenAnimation(@NonNull View tabView, @NonNull ViewGroup container,
                                     @NonNull TabStripRenderer.State state, int targetWidth) {
        tabView.setTag(R.id.session_tab_open_anim_tag, null);
        restoreTitle(tabView);
        if (tabView.getParent() == container) {
            final ViewGroup.LayoutParams lp = tabView.getLayoutParams();
            lp.width = state.stableWidthPx > 0 ? state.stableWidthPx : targetWidth;
            tabView.setLayoutParams(lp);
        }
        mHost.onOpenAnimationProgress(1f);
    }

    private static void startOpenOnNextFrame(@NonNull View tabView, @NonNull ViewGroup container,
                                             @NonNull ValueAnimator anim) {
        tabView.postOnAnimation(() -> {
            if (tabView.getTag(R.id.session_tab_open_anim_tag) == anim
                    && tabView.getParent() == container) {
                anim.start();
            }
        });
    }

    /**
     * Stops an open animation before the tab is collapsed or removed. Listeners are detached
     * first so the end callback cannot reset the width of a view that is leaving.
     */
    public void cancel(View tabView) {
        if (tabView == null) {
            return;
        }
        Object tag = tabView.getTag(R.id.session_tab_open_anim_tag);
        if (!(tag instanceof Animator)) {
            return;
        }
        tabView.setTag(R.id.session_tab_open_anim_tag, null);
        Animator anim = (Animator) tag;
        if (anim instanceof ValueAnimator) {
            ((ValueAnimator) anim).removeAllUpdateListeners();
        }
        anim.removeAllListeners();
        anim.cancel();
        restoreTitle(tabView);
        onEnded();
    }

    /** Restore the title's final layout and opacity after its tab has finished expanding. */
    private void restoreTitle(View tabView) {
        TabStripRenderer.State state = TabStripRenderer.State.forView(tabView);
        if (state.titleView != null) {
            state.titleView.setAlpha(1f);
        }
        if (state.title == null) {
            return;
        }
        boolean closeVisible = state.closeButton != null
                && state.closeButton.getVisibility() == View.VISIBLE;
        mHost.titleLayout().applyTitleLayoutWithShift(state, closeVisible, false);
    }

    private void onEnded() {
        if (mRunning > 0) {
            mRunning--;
        }
        mHost.onOpenAnimationEnded(mRunning == 0);
    }
}
