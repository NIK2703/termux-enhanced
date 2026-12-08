package com.termux.app.terminal.tabs;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.widget.ImageButton;
import android.widget.TextView;

import com.termux.R;
import com.termux.app.TermuxAppConstants;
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
        void ensureDimens();

        int titleMaxWidthPx();

        int closeGapPx();

        int closeWidthPx();

        int padStartPx();

        int padEndPx();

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
        mHost.ensureDimens();
        // setMaxLines() may have run since the view was inflated; re-assert the fade contract
        // after every line-count change so a platform or theme ellipsis cannot come back.
        TextFade.applyFadeContract(titleView);

        final int baseMaxWidth = mHost.titleMaxWidthPx();
        final int gap = mHost.closeGapPx();
        final int closeWidth = mHost.closeWidthPx();

        // The base cap keeps the truncation decision stable while the close button toggles.
        final TabTitleRenderer.TitleRender atBase =
                TabTitleRenderer.renderTitle(titleView, state.title, baseMaxWidth);
        final boolean titleTruncated = atBase.truncated;
        final int naturalWidth = titleTruncated
                ? baseMaxWidth
                : TabTitleRenderer.naturalTitleWidth(titleView, state.title, baseMaxWidth);
        final boolean rtl = state.root.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        final TabWidthPolicy.Geometry geometry = TabWidthPolicy.measure(rtl, titleTruncated,
                naturalWidth, baseMaxWidth, mHost.padStartPx(), mHost.padEndPx(), gap, closeWidth);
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
        state.selectedCloseMarginPx = geometry.selectedCloseMargin;
        state.selectedTitleStartPx = geometry.selectedTitleStart;
        state.inactiveTitleStartPx = geometry.inactiveTitleStart;

        applyOuterWidth(state, geometry.stableWidth);
        applyTitleMaxWidth(titleView, state, maxWidth);
        applyCloseMargin(state, closeMargin);
        applyTitleWidth(titleView, state, desiredTitleWidth);

        applyRenderedTitle(state, titleView, titleTruncated, maxWidth, atBase, geometry);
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
        // Keep the full title available to screen readers.
        if (!TextUtils.equals(titleView.getContentDescription(), state.title)) {
            titleView.setContentDescription(state.title);
        }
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
        if (!canAnimate) {
            cancelTitleShift(state);
            applyTitleLayout(state, closeVisible);
            return;
        }
        // Capture where the label is actually drawn before the new padding, close margin or
        // title width changes its layout position.
        final float oldVisualLeft = titleView.getLeft() + titleView.getTranslationX();
        applyTitleLayout(state, closeVisible);
        // A truncated title keeps its text anchor (left in LTR, right in RTL) fixed when its
        // width changes; only the tail width moves, so translating the whole view would shift
        // the anchor by the width delta.
        final float shift = state.titleTruncated
                ? 0f : oldVisualLeft - titleStartPx(state, closeVisible);
        startTitleShift(state, shift);
    }

    /** Physical left edge the title will have after the current layout pass. */
    private int titleStartPx(TabStripRenderer.State state, boolean closeVisible) {
        final int stored = closeVisible ? state.selectedTitleStartPx : state.inactiveTitleStartPx;
        if (stored >= 0) {
            return stored;
        }
        mHost.ensureDimens();
        final int padStart = state.padStart >= 0 ? state.padStart : mHost.padStartPx();
        final int padEnd = state.padEnd >= 0
                ? state.padEnd : (closeVisible ? mHost.padEndPx() : mHost.padStartPx());
        if (state.stableWidthPx <= 0) {
            return padStart;
        }
        final int closeMargin = closeVisible ? Math.max(0, state.closeMarginApplied) : 0;
        final boolean rtl = state.root.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        return TabWidthPolicy.titleStart(rtl, state.stableWidthPx, padStart, padEnd,
                Math.max(0, state.titleWidthPx), closeMargin, mHost.closeWidthPx(), closeVisible);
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
        if (state.titleShiftAnimator == null && state.titleView != null) {
            state.titleView.setTranslationX(0f);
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

    /** Apply start/end insets; inactive tabs mirror the start inset on the end. */
    public void applySidePadding(View tabView, TabStripRenderer.State state, boolean closeVisible) {
        mHost.ensureDimens();
        final int desiredPadStart = mHost.padStartPx();
        final int desiredPadEnd = closeVisible ? mHost.padEndPx() : desiredPadStart;
        if (state.padStart == desiredPadStart && state.padEnd == desiredPadEnd) {
            return;
        }
        state.padStart = desiredPadStart;
        state.padEnd = desiredPadEnd;
        tabView.setPaddingRelative(desiredPadStart, tabView.getPaddingTop(),
                desiredPadEnd, tabView.getPaddingBottom());
    }

    /**
     * Interpolates one tab between its selected and inactive appearance for a pager swipe.
     * The layout geometry is not changed for short titles: the incoming close is drawn as an
     * overlay ghost and the title is translated, so the strip never re-measures per frame.
     * Truncated titles need the selected title width during the swipe, otherwise the incoming
     * close would overlap the wider inactive second line.
     */
    public void applySwipeAppearance(TabStripRenderer.State state, float selectedness, TabSwipeGhosts ghosts) {
        if (shouldSkipSwipeAppearance(state)) {
            return;
        }
        mHost.ensureDimens();

        final float fraction = Math.max(0f, Math.min(1f, selectedness));
        if (state.titleTruncated) {
            primeSwipeSelectedGeometry(state);
        }
        cancelTitleShift(state);
        applySwipeClose(state, ghosts, fraction);
        applySwipeTitle(state, fraction);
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
        // The title still has its pre-swipe layout: selected tabs start at the selected
        // left edge, inactive tabs at the inactive one. Translate from that edge to the
        // other state's visual edge. Truncated titles keep their text anchor fixed while
        // the tail width changes, so they never translate.
        final float translation;
        if (state.titleTruncated) {
            translation = 0f;
        } else {
            translation = state.selected
                    ? delta * (1f - fraction)
                    : -delta * fraction;
        }
        title.setTranslationX(translation);
        state.swipeTitleShifted = true;
    }

    /**
     * Gives a truncated tab the selected-state title width and close footprint during a swipe.
     * The title's left edge does not move for truncated titles, so this only reflows the second
     * line; it never makes the label jump. Doing it for the incoming tab keeps the close icon
     * from covering the wider inactive text.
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
                && state.padEnd == mHost.padEndPx();
        final boolean widthReady = state.selectedTitleWidthPx >= 0
                && state.selectedCloseMarginPx >= 0
                && state.titleWidthPx == state.selectedTitleWidthPx;
        final boolean marginReady = state.closeMarginApplied == state.selectedCloseMarginPx;
        return closeReady && widthReady && marginReady;
    }
}
