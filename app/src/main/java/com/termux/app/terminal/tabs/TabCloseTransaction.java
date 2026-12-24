package com.termux.app.terminal.tabs;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.widget.ImageButton;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.app.TermuxAppConstants;
import com.termux.app.terminal.tabs.TabClosePolicy.CloseMode;
import com.termux.terminal.TerminalSession;

import java.util.ArrayList;
import java.util.List;

/**
 * Owns the tab-close lifecycle: the per-tab transaction state, the fade/collapse animations and
 * the single completion path. The surrounding controller keeps the view lookups, the heir switch
 * and the render-state reset; this class only drives the close and asks the host to reconcile the
 * strip geometry.
 *
 * <p>The close is deliberately not split into “fitted” and “width” controllers: both modes share
 * the fade phase, the run list and the completion path, and splitting them would duplicate the
 * bookkeeping that the policy already centralises.</p>
 */
public final class TabCloseTransaction {

    /** The controller-owned operations the close needs; no activity or view fields leak in. */
    public interface Host {
        @Nullable ViewGroup tabsContainer();

        boolean isCenteredFitted();

        boolean isLtr();

        @Nullable View findTabForSession(@NonNull TerminalSession session);

        void cancelTabOpenAnimation(@Nullable View tabView);

        void cancelPendingStripScroll();

        /**
         * Switch selection to the heir. {@code allowSelectionAnimation} is true only for the
         * close-click switch; the completion fallback must not re-enable a suppressed animation.
         */
        void switchToHeirForClose(@NonNull TerminalSession session, boolean allowSelectionAnimation);

        void syncCloseGeometry();

        void resetClosedTabView(@NonNull View tabView);

        void snapCenterOnNextLayout();

        void runAfterNextLayout(@NonNull Runnable action);

        void flushDeferredTitleRefresh();

        /** Start tracking the coupled strip scroll for a width-collapsing close. */
        void beginCoupledClose(@NonNull View closingTab);

        /** Advance the coupled strip scroll alongside the width-collapsing close. */
        void onCoupledCloseProgress(@NonNull View closingTab, float progress);
    }

    /** One close transaction: its view, its geometry and its completion state. */
    private static final class CloseRun {
        final View tabView;
        final TerminalSession session;
        final int startWidth;
        final CloseMode mode;

        @Nullable View[] neighbours;
        @Nullable float[] shifts;
        int neighbourCount;
        boolean finished;

        CloseRun(View tabView, TerminalSession session, int startWidth, CloseMode mode) {
            this.tabView = tabView;
            this.session = session;
            this.startWidth = startWidth;
            this.mode = mode;
        }
    }

    /** Stateless curve shared by the fade and the two geometry phases. */
    private static final AccelerateDecelerateInterpolator ACCELERATE_DECELERATE =
            new AccelerateDecelerateInterpolator();

    private final Host mHost;
    /** Close transactions currently in flight, one per closing tab. */
    private final List<CloseRun> mCloseRuns = new ArrayList<>();

    public TabCloseTransaction(@NonNull Host host) {
        mHost = host;
    }

    /** Number of close transactions currently in flight. */
    public int size() {
        return mCloseRuns.size();
    }

    /** True while any close transaction is in flight. */
    public boolean isClosing() {
        return !mCloseRuns.isEmpty();
    }

    /** True while at least one close drives a tab width frame by frame. */
    public boolean hasWidthClose() {
        for (int i = 0, n = mCloseRuns.size(); i < n; i++) {
            if (mCloseRuns.get(i).mode == CloseMode.WIDTH_COLLAPSE) {
                return true;
            }
        }
        return false;
    }

    /** True while at least one fitted, centred close is in flight. */
    public boolean hasFittedClose() {
        for (int i = 0, n = mCloseRuns.size(); i < n; i++) {
            if (mCloseRuns.get(i).mode == CloseMode.FITTED_CENTERED) {
                return true;
            }
        }
        return false;
    }

    /**
     * Close a terminal session. Runs a short "fly away & dissolve" animation on the tab being
     * closed, then finishes the underlying session. The neighbours to the right slide into the
     * freed space via the container's LayoutTransition.
     */
    public void close(@Nullable TerminalSession session) {
        if (session == null) {
            return;
        }

        // Find the tab view that maps to this session by identity, not by position.
        View tabView = mHost.findTabForSession(session);
        if (tabView == null) {
            // No view found (e.g. race) — just finish the session, the normal
            // updateTabs() removal will follow.
            session.finishIfRunning();
            return;
        }

        // Guard against double-closing the same tab.
        if (Boolean.TRUE.equals(tabView.getTag(R.id.session_tab_closing_tag))) {
            return;
        }
        tabView.setTag(R.id.session_tab_closing_tag, Boolean.TRUE);

        animateTabClose(tabView, session);
    }

    /**
     * Close a tab. A fitted, centred over-terminal strip first fades the closing tab in place and
     * only then closes the gap from both sides, so its motion never depends on the row's moving
     * left edge. Other layouts keep the original width-collapse animation, which mirrors the open
     * animation and lets the container's LayoutTransition move the neighbours.
     *
     * <p>The view is removed manually at the end (before {@link TerminalSession#finishIfRunning()}),
     * so the collapsed view never flashes back to full size: by the time updateTabs() runs the
     * child is already gone and the counts agree, so no trailing view is removed or re-shown.
     */
    private void animateTabClose(final View tabView, final TerminalSession session) {
        // An open animation may still be running and would fight the collapse.
        mHost.cancelTabOpenAnimation(tabView);

        // Disable the per-tab click while it animates out.
        tabView.setClickable(false);
        ImageButton closeBtn = tabView.findViewById(R.id.session_tab_close);
        if (closeBtn != null) {
            closeBtn.setClickable(false);
        }

        // Read the drawn width before changing the transition. The cancellation changes the next
        // layout, not the pixels already on screen; the chosen mode and the first frame use the
        // width the user currently sees.
        final int startWidth = tabView.getWidth();
        final CloseMode mode = resolveCloseMode(startWidth);
        final CloseRun run = new CloseRun(tabView, session, startWidth, mode);
        mCloseRuns.add(run);
        mHost.syncCloseGeometry();

        // The close owns the strip geometry until removal. Drop any centre scroll left over from
        // an earlier tab switch so it cannot run alongside the fade/collapse.
        mHost.cancelPendingStripScroll();

        // The heir must become active and start its tap-style activation on the close click,
        // not after the closing run. The one-shot bypass lets the selection animation coexist
        // with the close's width/geometry ownership.
        mHost.switchToHeirForClose(session, true);

        switch (mode) {
            case IMMEDIATE:
                finishClose(run, false, false);
                break;
            case FITTED_CENTERED:
                runFittedClose(run);
                break;
            case WIDTH_COLLAPSE:
                runWidthClose(run);
                break;
            default: break;
        }
    }

    /**
     * Resolve the close geometry from the committed visible layout, once, before the animation
     * starts. `isCenteredFitted()` is the same laid-out state the scroll view uses for centring,
     * so the controller no longer re-derives it from measured width or the overlay palette.
     */
    private CloseMode resolveCloseMode(int startWidth) {
        if (mHost.tabsContainer() == null) {
            return TabClosePolicy.resolveCloseMode(startWidth, false, false);
        }
        // In RTL the child order is mirrored; keep the established collapse path there.
        return TabClosePolicy.resolveCloseMode(startWidth, mHost.isCenteredFitted(), mHost.isLtr());
    }

    /** Shared fade phase; the two close geometries only supply their settle step. */
    private void runCloseFade(final CloseRun run, @NonNull Runnable afterFade) {
        ObjectAnimator fade = ObjectAnimator.ofFloat(run.tabView, View.ALPHA, 1f, 0f);
        fade.setDuration(TabClosePolicy.FADE_MS);
        fade.setInterpolator(ACCELERATE_DECELERATE);
        fade.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (run.finished) {
                    return;
                }
                afterFade.run();
            }
        });
        fade.start();
    }

    /**
     * Fitted, centred close: keep the slot while the tab fades, then move both sides inward by
     * half a slot. The heir was already selected on the close click, so this gap step only moves
     * the surviving slots. The final removal clears the translations and the removed slot in the
     * same layout.
     */
    private void runFittedClose(final CloseRun run) {
        runCloseFade(run, () -> {
            final ViewGroup container = mHost.tabsContainer();
            if (container == null) {
                finishClose(run, false, false);
                return;
            }

            final ViewGroup.LayoutParams lp = run.tabView.getLayoutParams();
            int endMargin = 0;
            if (lp instanceof ViewGroup.MarginLayoutParams) {
                endMargin = ((ViewGroup.MarginLayoutParams) lp).getMarginEnd();
            }
            final float shift = (run.startWidth + endMargin) / 2f;

            final int childCount = container.getChildCount();
            final View[] neighbours = new View[childCount];
            final float[] shifts = new float[childCount];
            int count = 0;
            for (int i = 0; i < childCount; i++) {
                View child = container.getChildAt(i);
                if (child == run.tabView) {
                    continue;
                }
                neighbours[count] = child;
                shifts[count] = child.getLeft() < run.tabView.getLeft() ? shift : -shift;
                child.setTranslationX(0f);
                count++;
            }
            run.neighbours = neighbours;
            run.shifts = shifts;
            run.neighbourCount = count;
            final int neighbourCount = count;

            // The gap moves the survivors only. The heir was selected on the close click, so
            // its title has one animation instead of a gap-start shift that the pager landing
            // would then have to correct.
            ValueAnimator gap = ValueAnimator.ofFloat(0f, 1f);
            gap.setDuration(TermuxAppConstants.TabStrip.REFLOW_DURATION_MS);
            gap.setInterpolator(ACCELERATE_DECELERATE);
            gap.addUpdateListener(animation1 -> {
                final float progress = (float) animation1.getAnimatedValue();
                for (int i = 0; i < neighbourCount; i++) {
                    View child = run.neighbours[i];
                    if (child.getParent() == container) {
                        child.setTranslationX(run.shifts[i] * progress);
                    }
                }
            });
            gap.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(Animator animation1) {
                    finishClose(run, true, true);
                }
            });
            gap.start();
        });
    }

    /**
     * Overflow close: fade in place, then drive the slot width to zero frame by frame with
     * CHANGING off. Survivors move with the live layout, so the close uses the same 100 + 220 ms
     * phase contract as the fitted path instead of a faster one-off collapse.
     */
    private void runWidthClose(final CloseRun run) {
        final View tabView = run.tabView;
        final ViewGroup.LayoutParams lp = tabView.getLayoutParams();
        if (lp == null) {
            finishClose(run, false, false);
            return;
        }

        // Freeze the slot at the drawn width during the fade; the collapse below owns it next.
        lp.width = run.startWidth;
        tabView.setLayoutParams(lp);

        runCloseFade(run, () -> {
            final ViewGroup container = mHost.tabsContainer();
            if (container == null || tabView.getParent() != container) {
                finishClose(run, false, false);
                return;
            }

            mHost.beginCoupledClose(tabView);
            ValueAnimator collapse = ValueAnimator.ofInt(run.startWidth, 0);
            collapse.setDuration(TermuxAppConstants.TabStrip.REFLOW_DURATION_MS);
            collapse.setInterpolator(ACCELERATE_DECELERATE);
            collapse.addUpdateListener(animation1 -> {
                if (tabView.getParent() != container) {
                    return;
                }
                lp.width = (int) animation1.getAnimatedValue();
                tabView.setLayoutParams(lp);
                mHost.onCoupledCloseProgress(tabView, animation1.getAnimatedFraction());
            });
            collapse.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(Animator animation1) {
                    mHost.onCoupledCloseProgress(tabView, 1f);
                    finishClose(run, false, false);
                }
            });
            collapse.start();
        });
    }

    /**
     * The single completion path for every close mode.
     *
     * <p>Unregister first, then let the coordinator reconcile CHANGING and centring. Fitted
     * closes clear their survivor translations and snap the centring offset in the removal
     * layout; width closes simply remove the already-collapsed view. The session finishes after
     * the removal layout (fitted) or immediately after the collapsed view is gone (width).</p>
     *
     * @param deferUntilLayout true for fitted closes, whose removal layout is the final geometry
     * @param clearTranslations true for fitted closes that moved survivors by translationX
     */
    private void finishClose(final CloseRun run, boolean deferUntilLayout,
                             boolean clearTranslations) {
        if (run.finished) {
            return;
        }
        run.finished = true;
        // Keep the current run registered for this pass: a fitted close still needs type-only
        // off, while a width close still needs the live-layout policy. Other active runs are
        // included in the policy too.
        mHost.syncCloseGeometry();

        final ViewGroup container = mHost.tabsContainer();
        if (container != null) {
            container.removeView(run.tabView);
        }
        if (clearTranslations && run.neighbours != null) {
            for (int i = 0; i < run.neighbourCount; i++) {
                View child = run.neighbours[i];
                if (child.getParent() == container) {
                    child.setTranslationX(0f);
                }
            }
        }
        mHost.resetClosedTabView(run.tabView);
        mCloseRuns.remove(run);

        // Normally the heir was already selected on the close click. This remains as a fallback
        // for a close that could not switch at the start (e.g. the service was not ready yet);
        // the guard inside makes the normal path a no-op.
        mHost.switchToHeirForClose(run.session, false);

        if (run.mode == CloseMode.FITTED_CENTERED) {
            mHost.snapCenterOnNextLayout();
        }

        if (container != null && deferUntilLayout) {
            container.requestLayout();
            mHost.runAfterNextLayout(() -> {
                mHost.syncCloseGeometry();
                run.session.finishIfRunning();
                mHost.flushDeferredTitleRefresh();
            });
        } else {
            mHost.syncCloseGeometry();
            // A close removes the strip view before the service list shrinks. Both the
            // post-removal update and the pager hand-off now resolve the landing session by
            // identity, so this is a single selection instead of a stale-index pass followed
            // by a correction.
            run.session.finishIfRunning();
            mHost.flushDeferredTitleRefresh();
        }
    }
}
