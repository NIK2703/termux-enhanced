package com.termux.app.terminal.tabs;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.termux.R;
import com.termux.app.TermuxAppConstants;
import com.termux.app.terminal.shared.TabStripMetrics;
import com.termux.app.terminal.shared.TabTitleRenderer;
import com.termux.app.terminal.shared.TextFade;

/**
 * Lays out a tab's title and close button from its {@link TabStripRenderer.State}.
 *
 * <p>The outer tab width is frozen at the selected-state value, so hiding the close button cannot
 * resize the tab. Selection changes move only the title by translation; the close icon fades
 * between its resting opacity and zero in the same layout pass. Keeping this out of the
 * controller leaves the controller to decide <em>when</em> a tab changes, not <em>where</em> its
 * text and icon sit.</p>
 */
public final class TabTitleLayoutRenderer {

    /** Metrics and animation gates the layout needs. */
    public interface Host {
        TabStripMetrics metrics();

        /** False while the overview snapshot or a hidden-selection pass owns the strip. */
        boolean canAnimateLayout();

        boolean isTabOpenAnimating(View tabView);
    }

    public static final float CLOSE_REST_ALPHA = 0.7f;
    public static final float CLOSE_CLICK_ALPHA = CLOSE_REST_ALPHA * 0.5f;
    private static final long CLOSE_FADE_MS = 160L;

    private static final AccelerateDecelerateInterpolator ACCELERATE_DECELERATE =
            new AccelerateDecelerateInterpolator();

    private final Host mHost;

    public TabTitleLayoutRenderer(Host host) {
        mHost = host;
    }

    /**
     * Lays out the title and close button. The outer width is frozen at the selected-state
     * value, so hiding the close button cannot resize the tab.
     */
    public void applyTitleLayout(TabStripRenderer.State state, boolean closeVisible) {
        final TextView titleView = state.titleView;
        if (titleView == null || state.title == null) {
            return;
        }
        // While the tab is expanding, its title is frozen at the final width and must not be
        // re-measured. The open animation restores it after clearing its animator tag.
        if (mHost.isTabOpenAnimating(state.root)) {
            return;
        }
        // Any resting layout invalidates the precomputed transition endpoints: the title,
        // widths or line count may have changed since the last frame.
        state.titleTransition = null;
        final TabStripMetrics metrics = mHost.metrics();
        metrics.ensureDimens();
        // setMaxLines() may have run since the view was inflated; re-assert the pre-wrapped
        // fade contract after every line-count change so a platform or theme ellipsis cannot
        // come back and TextView cannot re-wrap a rendered line into a hidden extra line.
        TextFade.applyPreWrappedContract(titleView);

        final int baseMaxWidth = metrics.titleMaxWidthPx();
        final int gap = metrics.closeGapPx();
        final int closeWidth = metrics.closeWidthPx();

        // The base cap keeps the truncation decision stable while the close button toggles.
        final TabTitleRenderer.TitleRender atBase =
                TabTitleRenderer.renderTitle(titleView, state.title, baseMaxWidth);
        final boolean titleTruncated = atBase.truncated;
        final int naturalWidth = titleTruncated
                ? baseMaxWidth
                : TabTitleRenderer.naturalTitleWidth(titleView, state.title, baseMaxWidth);
        final boolean rtl = state.root.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        final TabWidthPolicy.Geometry geometry = TabWidthPolicy.measure(rtl, titleTruncated,
                naturalWidth, baseMaxWidth, metrics.padStartPx(), metrics.padEndPx(), gap, closeWidth,
                state.tabStatusVisible);
        final int desiredTitleWidth = geometry.desiredTitleWidth(closeVisible);
        // Truncated titles need a maxWidth wider than the base cap in the inactive state;
        // short titles keep the base cap because their exact width is already below it.
        final int maxWidth = titleTruncated ? desiredTitleWidth : baseMaxWidth;
        final int closeMargin = closeVisible ? geometry.selectedCloseMargin : 0;

        state.stableWidthPx = geometry.stableWidth;
        state.titleContentWidthPx = geometry.contentWidth;
        state.titleWidthPx = desiredTitleWidth;
        state.titleTruncated = geometry.truncated;
        state.selectedTitleWidthPx = geometry.selectedTitleWidth;
        state.inactiveTitleWidthPx = geometry.inactiveTitleWidth;
        state.selectedCloseMarginPx = geometry.selectedCloseMargin;
        state.selectedTitleStartPx = geometry.selectedTitleStart;
        state.inactiveTitleStartPx = geometry.inactiveTitleStart;

        applyOuterWidth(state, geometry.stableWidth);
        applyTitleMaxWidth(titleView, state, maxWidth);
        applyCloseMargin(state, closeMargin);
        applyTitleWidth(titleView, state, desiredTitleWidth);

        applyRenderedTitle(state, titleView, titleTruncated, maxWidth, atBase, geometry);
        if (state.titleTruncated) {
            // Resting fade endpoint: 0 = inactive/wide, 1 = selected/narrow. The transition
            // animator resumes from this value if the selection changes again.
            state.titleFadeFraction = closeVisible ? 1f : 0f;
        }
    }

    private void applyRenderedTitle(TabStripRenderer.State state, TextView titleView,
                                    boolean titleTruncated, int maxWidth,
                                    TabTitleRenderer.TitleRender atBase,
                                    TabWidthPolicy.Geometry geometry) {
        final TabTitleRenderer.TitleRender render;
        if (titleTruncated) {
            // One renderer for both line counts. The first line uses the narrower of the two
            // strip widths so selecting a tab cannot reflow it; the second line fills the
            // current edge and fades instead of ellipsizing.
            render = TabTitleRenderer.renderTitle(titleView, state.title, maxWidth,
                    Math.min(geometry.selectedTitleWidth, geometry.inactiveTitleWidth));
        } else {
            // The base render already has the natural breaks for both states.
            render = atBase;
        }
        if (!TabTitleRenderer.sameTitleText(titleView.getText(), render.text)) {
            titleView.setText(render.text, TextView.BufferType.SPANNABLE);
        }
        // Keep the full title and any resolved tab status available to screen readers.
        TabStripRenderer.applyTitleContentDescription(state);
    }

    /**
     * The outer width is the same in both states. Write it only when it changes; this is what
     * prevents a selection from starting a width transition.
     */
    private void applyOuterWidth(TabStripRenderer.State state, int stableWidth) {
        final ViewGroup.LayoutParams rootLp = state.root.getLayoutParams();
        if (rootLp != null && rootLp.width != stableWidth) {
            rootLp.width = stableWidth;
            state.root.setLayoutParams(rootLp);
        }
    }

    private void applyTitleMaxWidth(TextView titleView, TabStripRenderer.State state, int maxWidth) {
        if (state.maxWidthApplied != maxWidth) {
            state.maxWidthApplied = maxWidth;
            titleView.setMaxWidth(maxWidth);
        }
    }

    private void applyCloseMargin(TabStripRenderer.State state, int closeMargin) {
        if (state.closeMarginApplied != closeMargin && state.closeButton != null) {
            state.closeMarginApplied = closeMargin;
            final ViewGroup.MarginLayoutParams closeLp =
                    (ViewGroup.MarginLayoutParams) state.closeButton.getLayoutParams();
            closeLp.setMarginStart(closeMargin);
            state.closeButton.setLayoutParams(closeLp);
        }
    }

    /**
     * Exact width for every state: wrap_content would re-measure the title when the close button
     * or padding changes and would reintroduce a selection-dependent tab width.
     */
    private void applyTitleWidth(TextView titleView, TabStripRenderer.State state,
                                 int desiredTitleWidth) {
        final ViewGroup.LayoutParams titleLp = titleView.getLayoutParams();
        if (titleLp != null && titleLp.width != desiredTitleWidth) {
            titleLp.width = desiredTitleWidth;
            titleView.setLayoutParams(titleLp);
        }
    }

    /**
     * Applies the title geometry and, when requested, slides the label from its previous visual
     * position instead of letting the new layout snap it across the tab.
     *
     * <p>The outer width never changes. Only the title's translation is animated, so the close
     * button's appearance and the title's move share the same layout pass.</p>
     */
    public void applyTitleLayoutWithShift(TabStripRenderer.State state, boolean closeVisible, boolean animate) {
        final TextView titleView = state.titleView;
        if (titleView == null) {
            return;
        }
        final boolean baseReady = animate
                && mHost.canAnimateLayout()
                && state.title != null
                && titleView.isLaidOut();
        final boolean settled = !mHost.isTabOpenAnimating(state.root)
                && !Boolean.TRUE.equals(state.root.getTag(R.id.session_tab_closing_tag));
        final boolean canAnimate = baseReady && settled;
        // Capture the current fade before applyTitleLayout() moves the state to its target.
        final float fromFade = state.titleFadeFraction;
        if (!canAnimate) {
            cancelTitleShift(state);
            cancelTruncationTransition(state);
            applyTitleLayout(state, closeVisible);
            resetTransitionTranslations(state);
            return;
        }
        // Capture where the label is actually drawn before the new padding, close margin or
        // title width changes its layout position.
        final float oldVisualLeft = titleView.getLeft() + titleView.getTranslationX();
        applyTitleLayout(state, closeVisible);
        final float targetFade = closeVisible ? 1f : 0f;
        if (state.titleTruncated && canAnimateTruncation(state)
                && Math.abs(fromFade - targetFade) >= 0.001f) {
            animateTruncation(state, closeVisible, fromFade);
            return;
        }
        cancelTruncationTransition(state);
        // A short title, or a status-aware truncated title whose cut is already the selected one,
        // has no truncation edge to animate. The layout still changes the title slot and its
        // padding in one pass, so slide the label from where it was drawn.
        final float shift = oldVisualLeft - titleStartPx(state, closeVisible);
        startTitleShift(state, shift);
    }

    /**
     * Animates the truncation edge of a long title between the inactive and selected cuts.
     * Every letter of the wider render stays in the text while the edge moves; the renderer
     * lowers its alpha before it leaves the prefix, and {@link #applyTitleLayout} snaps to the
     * exact resting render when the edge lands. This keeps the fade smooth even though the
     * title slot width itself still changes in one layout pass.
     */
    private void animateTruncation(TabStripRenderer.State state, boolean closeVisible,
                                   float fromFade) {
        // A truncation edge and a whole-view shift must never own the translation together.
        cancelTitleShift(state);
        final float targetFade = closeVisible ? 1f : 0f;
        if (!canAnimateTruncation(state)
                || Math.abs(fromFade - targetFade) < 0.001f) {
            cancelTruncationTransition(state);
            state.titleFadeFraction = targetFade;
            applyTitleLayout(state, closeVisible);
            resetTransitionTranslations(state);
            return;
        }
        final int wideWidth = state.inactiveTitleWidthPx;
        final int narrowWidth = state.selectedTitleWidthPx;
        cancelTruncationTransition(state);
        applyTruncationFrame(state, wideWidth, narrowWidth, fromFade, closeVisible);

        final ValueAnimator animator = ValueAnimator.ofFloat(fromFade, targetFade);
        animator.setDuration(TermuxAppConstants.TabStrip.REFLOW_DURATION_MS);
        animator.setInterpolator(ACCELERATE_DECELERATE);
        animator.addUpdateListener(animation -> applyTruncationFrame(state, wideWidth,
                narrowWidth, (float) animation.getAnimatedValue(), closeVisible));
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (state.titleTruncationAnimator != animation) {
                    return;
                }
                state.titleTruncationAnimator = null;
                state.titleFadeFraction = targetFade;
                // Snap to the resting width and render: the letters that left are already
                // transparent, so the width change cannot be seen.
                applyTitleLayout(state, closeVisible);
                resetTransitionTranslations(state);
            }
        });
        state.titleTruncationAnimator = animator;
        animator.start();
    }

    /**
     * One frame of the truncation edge animation, shared by the tap/close animator and the pager
     * swipe. {@code fade} is 0 for the wide (inactive) cut and 1 for the narrow (selected) cut.
     *
     * <p>A title refresh can re-apply the resting slot between frames, so the wide slot and the
     * anchors are re-asserted here instead of only once when the animation starts.</p>
     */
    private void applyTruncationFrame(TabStripRenderer.State state, int wideWidth,
                                      int narrowWidth, float fade, boolean closeVisible) {
        final TextView titleView = state.titleView;
        if (titleView == null) {
            return;
        }
        final boolean closeNow = closeVisible && state.closeButton != null
                && state.closeButton.getVisibility() == View.VISIBLE;
        applyTransitionTitleWidth(state, wideWidth);
        titleView.setTranslationX(transitionTitleTranslation(state, closeNow, wideWidth));
        applyCloseTransitionTranslation(state, closeNow, wideWidth);
        state.titleFadeFraction = fade;
        applyTransitionText(state, wideWidth, narrowWidth, fade);
    }

    /** True when the title has two distinct truncation cuts worth interpolating. */
    private boolean canAnimateTruncation(TabStripRenderer.State state) {
        return state.titleView != null && state.title != null
                && state.inactiveTitleWidthPx > 0
                && state.selectedTitleWidthPx > 0
                && state.inactiveTitleWidthPx > state.selectedTitleWidthPx;
    }

    /**
     * Applies one animation frame. The endpoint cuts and per-letter spans are built once by
     * {@link TabTitleRenderer#createTransition}; later frames only change alphas, so no title is
     * re-truncated and the view is not re-laid-out while the edge moves.
     */
    private void applyTransitionText(TabStripRenderer.State state, int wideWidth, int narrowWidth,
                                     float fade) {
        final TextView titleView = state.titleView;
        if (titleView == null || state.title == null) {
            return;
        }
        TabTitleRenderer.TitleTransition transition = state.titleTransition;
        if (transition == null || !transition.matches(state.title, wideWidth, narrowWidth)) {
            transition = TabTitleRenderer.createTransition(titleView, state.title,
                    wideWidth, narrowWidth);
            state.titleTransition = transition;
        }
        if (transition == null) {
            return;
        }
        transition.applyFraction(fade);
        transition.attach(titleView, fade);
        titleView.invalidate();
    }

    /** Widen the title slot for the transition so the wide render is not wrapped or clipped. */
    private void applyTransitionTitleWidth(TabStripRenderer.State state, int width) {
        applyTitleWidth(state.titleView, state, width);
        applyTitleMaxWidth(state.titleView, state, width);
    }

    /**
     * Translation that keeps the title's start anchor fixed while the wide render is shown.
     * The root centres its children as a group, so a wider title with a visible close icon
     * overflows the content box and would otherwise slide the label.
     */
    private float transitionTitleTranslation(TabStripRenderer.State state, boolean closeVisible,
                                             int titleWidth) {
        final boolean rtl = state.root.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        final int padStart = state.padStart >= 0 ? state.padStart : mHost.metrics().padStartPx();
        final int layoutStart = TabWidthPolicy.titleStartFromOffset(rtl, state.stableWidthPx,
                padStart, transitionGroupOffset(state, closeVisible, titleWidth), titleWidth);
        final int anchorStart = TabWidthPolicy.titleStartFromOffset(rtl, state.stableWidthPx,
                padStart, 0, titleWidth);
        return anchorStart - layoutStart;
    }

    private int transitionGroupOffset(TabStripRenderer.State state, boolean closeVisible,
                                      int titleWidth) {
        final TabStripMetrics metrics = mHost.metrics();
        final int padStart = state.padStart >= 0 ? state.padStart : metrics.padStartPx();
        final int padEnd = state.padEnd >= 0 ? state.padEnd : padStart;
        return TabWidthPolicy.groupOffset(state.stableWidthPx, padStart, padEnd, titleWidth,
                state.selectedCloseMarginPx, metrics.closeWidthPx(), closeVisible);
    }

    /** Keeps the close icon at its final selected position while the wide title is shown. */
    private void applyCloseTransitionTranslation(TabStripRenderer.State state,
                                                 boolean closeVisible, int titleWidth) {
        final ImageButton close = state.closeButton;
        if (close == null) {
            return;
        }
        if (!closeVisible || close.getVisibility() != View.VISIBLE
                || state.selectedTitleStartPx < 0 || state.selectedTitleWidthPx < 0) {
            close.setTranslationX(0f);
            return;
        }
        final boolean rtl = state.root.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        final TabStripMetrics metrics = mHost.metrics();
        final int padStart = state.padStart >= 0 ? state.padStart : metrics.padStartPx();
        final int closeWidth = metrics.closeWidthPx();
        final int margin = Math.max(0, state.selectedCloseMarginPx);
        final int titleLeft = TabWidthPolicy.titleStartFromOffset(rtl, state.stableWidthPx,
                padStart, transitionGroupOffset(state, true, titleWidth), titleWidth);
        final int layoutLeft = rtl
                ? titleLeft - margin - closeWidth
                : titleLeft + titleWidth + margin;
        final int targetLeft = rtl
                ? state.selectedTitleStartPx - margin - closeWidth
                : state.selectedTitleStartPx + state.selectedTitleWidthPx + margin;
        close.setTranslationX(targetLeft - layoutLeft);
    }

    static void resetTransitionTranslations(TabStripRenderer.State state) {
        if (state.titleView != null && state.titleShiftAnimator == null) {
            state.titleView.setTranslationX(0f);
        }
        if (state.closeButton != null) {
            state.closeButton.setTranslationX(0f);
        }
    }

    public static void cancelTruncationTransition(TabStripRenderer.State state) {
        final ValueAnimator animator = state.titleTruncationAnimator;
        state.titleTruncationAnimator = null;
        if (animator != null) {
            animator.cancel();
        }
    }

    /** Physical left edge the title will have after the current layout pass. */
    private int titleStartPx(TabStripRenderer.State state, boolean closeVisible) {
        final int stored = closeVisible ? state.selectedTitleStartPx : state.inactiveTitleStartPx;
        if (stored >= 0) {
            return stored;
        }
        final TabStripMetrics metrics = mHost.metrics();
        metrics.ensureDimens();
        final int padStart = state.padStart >= 0 ? state.padStart : metrics.padStartPx();
        final int padEnd = state.padEnd >= 0
                ? state.padEnd : (closeVisible ? metrics.padEndPx() : metrics.padStartPx());
        if (state.stableWidthPx <= 0) {
            return padStart;
        }
        final int closeMargin = closeVisible ? Math.max(0, state.closeMarginApplied) : 0;
        final boolean rtl = state.root.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        return TabWidthPolicy.titleStart(rtl, state.stableWidthPx, padStart, padEnd,
                Math.max(0, state.titleWidthPx), closeMargin, metrics.closeWidthPx(), closeVisible);
    }

    /** Animate the title's translation from its old visual position back to zero. */
    private void startTitleShift(TabStripRenderer.State state, float startTranslation) {
        cancelTitleShift(state);
        final TextView titleView = state.titleView;
        if (titleView == null) {
            return;
        }
        if (Math.abs(startTranslation) < 0.5f) {
            titleView.setTranslationX(0f);
            return;
        }
        titleView.setTranslationX(startTranslation);
        final ValueAnimator animator = ValueAnimator.ofFloat(startTranslation, 0f);
        animator.setDuration(TermuxAppConstants.TabStrip.REFLOW_DURATION_MS);
        animator.setInterpolator(ACCELERATE_DECELERATE);
        animator.addUpdateListener(animation ->
                titleView.setTranslationX((float) animation.getAnimatedValue()));
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (state.titleShiftAnimator != animation) {
                    return;
                }
                state.titleShiftAnimator = null;
                titleView.setTranslationX(0f);
            }
        });
        state.titleShiftAnimator = animator;
        animator.start();
    }

    public void cancelTitleShift(TabStripRenderer.State state) {
        final ValueAnimator animator = state.titleShiftAnimator;
        state.titleShiftAnimator = null;
        if (animator != null) {
            animator.cancel();
        }
        if (state.titleView != null) {
            state.titleView.setTranslationX(0f);
        }
    }

    /**
     * Clear a leftover swipe translation on a tab whose selection did not change. A running
     * title-shift animator owns the translation and will finish it on its own.
     */
    public void clearSwipeShift(TabStripRenderer.State state) {
        if (!state.swipeTitleShifted) {
            return;
        }
        state.swipeTitleShifted = false;
        final boolean truncationAnimating = state.titleTruncationAnimator != null;
        if (state.titleShiftAnimator == null && !truncationAnimating
                && state.titleView != null) {
            state.titleView.setTranslationX(0f);
        }
        if (!truncationAnimating && state.closeButton != null) {
            state.closeButton.setTranslationX(0f);
        }
    }

    /**
     * Show or hide a tab's close button. Showing fades from fully transparent while the title
     * takes its selected position. Hiding is immediate so the close footprint leaves the layout
     * in the same pass that starts the title's return; the title animation owns that motion.
     *
     * @return true when the layout visibility changed
     */
    public boolean setCloseButtonVisible(TabStripRenderer.State state, boolean visible, boolean animate) {
        final ImageButton close = state.closeButton;
        if (close == null) {
            return false;
        }
        final int desired = visible ? View.VISIBLE : View.GONE;
        final boolean changed = close.getVisibility() != desired;
        if (!changed) {
            if (visible) {
                if (!animate) {
                    cancelCloseFade(state);
                    close.setAlpha(CLOSE_REST_ALPHA);
                    setCloseClickable(close, true);
                } else if (state.closeFadeAnimator == null
                        && close.getAlpha() < CLOSE_REST_ALPHA - 0.001f) {
                    // A swipe may have left the icon part-way through its fade; finish from
                    // where it is instead of snapping back to the resting opacity.
                    startCloseFade(state, close.getAlpha(), CLOSE_REST_ALPHA);
                } else {
                    setCloseClickable(close, close.getAlpha() >= CLOSE_CLICK_ALPHA);
                }
            } else {
                cancelCloseFade(state);
                close.setAlpha(0f);
                setCloseClickable(close, false);
            }
            return false;
        }
        cancelCloseFade(state);
        if (visible) {
            close.setVisibility(View.VISIBLE);
            if (animate) {
                startCloseFade(state, 0f, CLOSE_REST_ALPHA);
            } else {
                close.setAlpha(CLOSE_REST_ALPHA);
                setCloseClickable(close, true);
            }
        } else {
            close.setVisibility(View.GONE);
            close.setAlpha(0f);
            setCloseClickable(close, false);
        }
        return true;
    }

    private void startCloseFade(TabStripRenderer.State state, float from, float to) {
        final ImageButton close = state.closeButton;
        if (close == null) {
            return;
        }
        cancelCloseFade(state);
        close.setAlpha(from);
        setCloseClickable(close, from >= CLOSE_CLICK_ALPHA);
        if (Math.abs(to - from) < 0.001f) {
            close.setAlpha(to);
            setCloseClickable(close, to >= CLOSE_CLICK_ALPHA);
            return;
        }
        final ValueAnimator animator = ValueAnimator.ofFloat(from, to);
        animator.setDuration(CLOSE_FADE_MS);
        animator.setInterpolator(ACCELERATE_DECELERATE);
        animator.addUpdateListener(animation -> {
            final float alpha = (float) animation.getAnimatedValue();
            close.setAlpha(alpha);
            setCloseClickable(close, alpha >= CLOSE_CLICK_ALPHA);
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (state.closeFadeAnimator != animation) {
                    return;
                }
                state.closeFadeAnimator = null;
                close.setAlpha(to);
                setCloseClickable(close, to >= CLOSE_CLICK_ALPHA);
            }
        });
        state.closeFadeAnimator = animator;
        animator.start();
    }

    public static void cancelCloseFade(TabStripRenderer.State state) {
        final ValueAnimator animator = state.closeFadeAnimator;
        state.closeFadeAnimator = null;
        if (animator != null) {
            animator.cancel();
        }
    }

    public static void setCloseClickable(ImageButton close, boolean clickable) {
        if (close == null) {
            return;
        }
        if (close.isClickable() != clickable) {
            close.setClickable(clickable);
        }
        if (close.isFocusable() != clickable) {
            close.setFocusable(clickable);
        }
    }

    /**
     * Apply start/end insets. A selected tab keeps the close footprint on the right. An inactive
     * tab mirrors the start inset on the end; when it carries a tab-status dot, the dot's
     * close-width bookend and 4dp gap move the title start instead of adding width to the tab.
     */
    public void applySidePadding(View tabView, TabStripRenderer.State state, boolean closeVisible) {
        final TabStripMetrics metrics = mHost.metrics();
        metrics.ensureDimens();
        final boolean statusVisible = !closeVisible && state.tabStatusVisible;
        final int desiredPadStart;
        final int desiredPadEnd;
        final int desiredGravity;
        if (statusVisible) {
            desiredPadStart = TabWidthPolicy.statusFootprint(metrics.padEndPx(),
                    metrics.closeWidthPx(), metrics.closeGapPx());
            // Keep the same outer inset on the trailing edge as the selected close button. The
            // leading bookend already carries the close side's whole width and gap, so adding
            // padStart here would make a truncated single-line title overflow its frozen tab.
            desiredPadEnd = metrics.padEndPx();
            desiredGravity = Gravity.CENTER_VERTICAL | Gravity.START;
        } else {
            desiredPadStart = metrics.padStartPx();
            desiredPadEnd = closeVisible ? metrics.padEndPx() : desiredPadStart;
            desiredGravity = Gravity.CENTER_VERTICAL | Gravity.CENTER_HORIZONTAL;
        }
        applyRootGravity(tabView, desiredGravity);
        if (state.padStart == desiredPadStart && state.padEnd == desiredPadEnd) {
            return;
        }
        state.padStart = desiredPadStart;
        state.padEnd = desiredPadEnd;
        tabView.setPaddingRelative(desiredPadStart, tabView.getPaddingTop(),
                desiredPadEnd, tabView.getPaddingBottom());
    }

    private static void applyRootGravity(View tabView, int gravity) {
        if (!(tabView instanceof LinearLayout)) {
            return;
        }
        final LinearLayout root = (LinearLayout) tabView;
        if (root.getGravity() != gravity) {
            root.setGravity(gravity);
        }
    }

    /**
     * Interpolates one tab between its selected and inactive appearance for a pager swipe.
     * The layout geometry of a short title is left alone: its incoming close is drawn as an
     * overlay ghost and the title is translated, so the strip never re-measures per frame.
     * A truncated title primes its real close icon (so it can fade instead of using a ghost)
     * and then keeps the wide inactive slot while the truncation frame fades its tail, so the
     * letters between the two cuts follow the finger exactly like the tap animator.
     */
    public void applySwipeAppearance(TabStripRenderer.State state, float selectedness, TabSwipeGhosts ghosts) {
        if (shouldSkipSwipeAppearance(state)) {
            return;
        }
        mHost.metrics().ensureDimens();

        final float fraction = Math.max(0f, Math.min(1f, selectedness));
        if (state.titleTruncated) {
            primeSwipeSelectedGeometry(state);
        }
        cancelTitleShift(state);
        cancelTruncationTransition(state);
        applySwipeClose(state, ghosts, fraction);
        if (state.titleTruncated) {
            // The pager's position drives the same fade the tap animator uses, so the letters
            // between the two cuts follow the finger instead of switching at the gesture start.
            applySwipeTruncation(state, fraction);
        } else {
            applySwipeTitle(state, fraction);
        }
    }

    private boolean shouldSkipSwipeAppearance(TabStripRenderer.State state) {
        return state.titleView == null && state.closeButton == null
            || Boolean.TRUE.equals(state.root.getTag(R.id.session_tab_closing_tag))
            || mHost.isTabOpenAnimating(state.root);
    }

    private void applySwipeClose(TabStripRenderer.State state, TabSwipeGhosts ghosts,
                                 float fraction) {
        final ImageButton close = state.closeButton;
        final float closeAlpha = CLOSE_REST_ALPHA * fraction;
        final boolean realCloseVisible = close != null
                && close.getVisibility() == View.VISIBLE;
        if (realCloseVisible) {
            cancelCloseFade(state);
            TabSwipeGhosts.remove(state);
            close.setAlpha(closeAlpha);
            setCloseClickable(close, closeAlpha >= CLOSE_CLICK_ALPHA);
        } else if (close != null) {
            state.swipeCloseAlpha = closeAlpha;
            if (closeAlpha > 0.001f) {
                ghosts.show(state, closeAlpha);
            } else {
                TabSwipeGhosts.detach(state);
            }
        }
    }

    private void applySwipeTitle(TabStripRenderer.State state, float fraction) {
        final TextView title = state.titleView;
        if (title == null || state.selectedTitleStartPx < 0 || state.inactiveTitleStartPx < 0) {
            return;
        }
        final float delta = state.inactiveTitleStartPx - state.selectedTitleStartPx;
        // A truncated swipe is primed with the selected padding/close geometry before this
        // method runs, so its layout start is selectedStart in both directions; translate from
        // there towards the inactive start as the fraction falls. A short title keeps its
        // resting layout, so an inactive tab translates the other way.
        final float translation = state.titleTruncated
                ? delta * (1f - fraction)
                : (state.selected ? delta * (1f - fraction) : -delta * fraction);
        title.setTranslationX(translation);
        state.swipeTitleShifted = true;
    }

    /**
     * Interpolates a truncated title's fade edge with the pager. The slot is kept at the wide
     * (inactive) width so the letters that are leaving the prefix are still laid out and can
     * fade to zero; the close icon is pinned to its final position for the whole gesture.
     */
    private void applySwipeTruncation(TabStripRenderer.State state, float fraction) {
        if (!canAnimateTruncation(state)) {
            applySwipeTitle(state, fraction);
            return;
        }
        final boolean closeVisible = state.closeButton != null
                && state.closeButton.getVisibility() == View.VISIBLE;
        applyTruncationFrame(state, state.inactiveTitleWidthPx, state.selectedTitleWidthPx,
                fraction, closeVisible);
        state.swipeTitleShifted = true;
    }

    /**
     * Gives a truncated tab the selected padding and a visible real close icon for a swipe, so
     * the icon can fade with the pager instead of being drawn as an overlay ghost. The caller
     * then widens the title slot back to the inactive cut; this pass only settles the close
     * footprint and the geometry the transition frame anchors to.
     */
    private void primeSwipeSelectedGeometry(TabStripRenderer.State state) {
        final ImageButton close = state.closeButton;
        if (close == null) {
            return;
        }
        if (close.getVisibility() != View.VISIBLE) {
            cancelCloseFade(state);
            close.setVisibility(View.VISIBLE);
            close.setAlpha(0f);
            setCloseClickable(close, false);
        }
        applySidePadding(state.root, state, true);
        if (state.title != null && !hasSelectedGeometry(state)) {
            applyTitleLayout(state, true);
        }
    }

    private boolean hasSelectedGeometry(TabStripRenderer.State state) {
        final boolean closeReady = state.closeButton != null
                && state.closeButton.getVisibility() == View.VISIBLE
                && state.padEnd == mHost.metrics().padEndPx();
        final boolean widthReady = state.selectedTitleWidthPx >= 0
                && state.selectedCloseMarginPx >= 0
                && state.titleWidthPx == state.selectedTitleWidthPx;
        final boolean marginReady = state.closeMarginApplied == state.selectedCloseMarginPx;
        return closeReady && widthReady && marginReady;
    }
}
