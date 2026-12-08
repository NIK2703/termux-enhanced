package com.termux.app.terminal.tabs;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.view.animation.AccelerateDecelerateInterpolator;

import androidx.annotation.Nullable;

import com.termux.app.TermuxAppConstants;
import com.termux.app.terminal.shared.FloatingShadow;
import com.termux.app.terminal.ui.TermuxColorSchemeManager;

/**
 * Paints and animates the tab background.
 *
 * <p>Ordinary mode blends the scheme's idle and selected fills; overlay mode blends the floating
 * strip's fills, stroke and shadow. The controller owns the palette fields; this class owns the
 * drawable diff cache so a swipe frame that does not change the ratio never re-records the tab's
 * display list.</p>
 */
public final class TabBackgroundRenderer {

    /** Palette and geometry the renderer paints with. */
    public interface Host {
        float effectiveCornerRadiusPx();

        int schemeBg();

        int schemeBgActive();

        boolean isOverlayAppearance();

        int overlayFill();

        int overlayActiveFill();

        int overlayStrokeWidthPx();

        int overlayStrokeColor();

        int overlayElevationPx();

        int overlayShadowColor();
    }

    private static final AccelerateDecelerateInterpolator ACCELERATE_DECELERATE =
            new AccelerateDecelerateInterpolator();

    private final Host mHost;

    public TabBackgroundRenderer(Host host) {
        mHost = host;
    }

    /**
     * Paint the tab background for an active/inactive blend. Normal mode interpolates the scheme
     * fills; overlay mode ignores {@code color} and interpolates the overlay fills from the same
     * ratio. Both the swipe path and the tap-selection animator call this one method.
     */
    public void applyRatio(View view, float activeRatio) {
        final float ratio = Math.max(0f, Math.min(1f, activeRatio));
        final int color = TermuxColorSchemeManager.blendColor(
                mHost.schemeBg(), mHost.schemeBgActive(), ratio);
        set(view, color, ratio);
    }

    /** Background colour currently painted on a tab view, including the selection tint. */
    public int colorFor(@Nullable View tabView) {
        if (tabView == null) {
            return Color.TRANSPARENT;
        }
        final TabStripRenderer.State state = TabStripRenderer.State.fromView(tabView);
        if (state != null && state.bgValid) {
            return state.bgColor;
        }
        return tabView.isSelected() ? mHost.schemeBgActive() : mHost.schemeBg();
    }

    /** Paint the two tabs a pager swipe is interpolating between. */
    public void applySwipeTint(View leftTab, View rightTab, float positionOffset) {
        final TabStripRenderer.State leftState = TabStripRenderer.State.forView(leftTab);
        final TabStripRenderer.State rightState = TabStripRenderer.State.forView(rightTab);
        cancel(leftState);
        cancel(rightState);
        applyRatio(leftTab, 1f - positionOffset);
        applyRatio(rightTab, positionOffset);
    }

    public static void cancel(@Nullable TabStripRenderer.State state) {
        if (state == null) {
            return;
        }
        final ValueAnimator animator = state.bgAnimator;
        state.bgAnimator = null;
        if (animator != null) {
            animator.cancel();
        }
    }

    /**
     * Move a tab between the inactive and selected tint. A tap uses the same 220 ms window as the
     * title shift and close fade; a swipe never calls this because {@code onPageScrolled()} owns
     * the ratio and writes it per frame.
     */
    public void animate(View view, boolean selected, boolean animate) {
        final TabStripRenderer.State state = TabStripRenderer.State.forView(view);
        final float target = selected ? 1f : 0f;
        cancel(state);
        final float from = state.bgValid ? state.bgActiveRatio : target;
        if (!animate || Math.abs(from - target) < 0.001f) {
            applyRatio(view, target);
            return;
        }
        final ValueAnimator animator = ValueAnimator.ofFloat(from, target);
        animator.setDuration(TermuxAppConstants.TabStrip.REFLOW_DURATION_MS);
        animator.setInterpolator(ACCELERATE_DECELERATE);
        animator.addUpdateListener(animation ->
                applyRatio(view, (float) animation.getAnimatedValue()));
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (state.bgAnimator != animation) {
                    return;
                }
                state.bgAnimator = null;
                applyRatio(view, target);
            }
        });
        state.bgAnimator = animator;
        animator.start();
    }

    /**
     * Set a rounded-rectangle background on a tab/view, preserving the rounded shape (the
     * previous {@code setBackgroundTintList} flattened it).
     *
     * @param color       ordinary scheme fill; ignored while the overlay appearance is active
     * @param activeRatio blend between idle and selected overlay fills, 0…1
     */
    public void set(View view, int color, float activeRatio) {
        TabStripRenderer.State state = TabStripRenderer.State.fromView(view);
        if (state != null) {
            state.bgActiveRatio = activeRatio;
        }
        GradientDrawable d = (state != null) ? state.bgDrawable : null;
        if (d == null) {
            d = new GradientDrawable();
            d.setShape(GradientDrawable.RECTANGLE);
            d.setCornerRadius(mHost.effectiveCornerRadiusPx());
            if (state != null) {
                state.bgDrawable = d;
            }
        }

        final boolean overlay = mHost.isOverlayAppearance();
        final int fill = overlay
                ? TermuxColorSchemeManager.blendColor(
                        mHost.overlayFill(), mHost.overlayActiveFill(), activeRatio)
                : color;
        final int strokeWidth = overlay ? mHost.overlayStrokeWidthPx() : 0;
        final int strokeColor = overlay ? mHost.overlayStrokeColor() : Color.TRANSPARENT;
        final int elevation = overlay ? mHost.overlayElevationPx() : 0;
        final int shadowColor = overlay ? mHost.overlayShadowColor() : Color.TRANSPARENT;

        if (state != null && state.bgValid && state.bgColor == fill
                && state.bgStrokeWidth == strokeWidth && state.bgStrokeColor == strokeColor) {
            final boolean surfaceMatches = state.surfaceOverlay == overlay
                    && state.surfaceElevation == elevation
                    && state.surfaceShadowColor == shadowColor;
            if (surfaceMatches && view.getBackground() == d) {
                // Nothing to do — the drawable already carries this exact appearance and is still
                // installed. onPageScrolled() calls this twice per swipe frame, and
                // GradientDrawable.setColor() invalidates unconditionally, so without this early-out
                // every frame re-recorded the tab's display list even while the blend ratio had not
                // moved.
                return;
            }
        }
        // Mutate the SAME drawable instead of allocating a fresh one per call.
        if (state == null || !state.bgValid || state.bgColor != fill) {
            d.setColor(fill);
        }
        if (state == null || !state.bgValid || state.bgStrokeWidth != strokeWidth
                || state.bgStrokeColor != strokeColor) {
            d.setStroke(strokeWidth, strokeColor);
        }
        if (view.getBackground() != d) {
            view.setBackground(d);
        }
        if (state != null) {
            if (state.surfaceOverlay != overlay
                    || state.surfaceElevation != elevation
                    || state.surfaceShadowColor != shadowColor) {
                FloatingShadow.apply(view, elevation, shadowColor);
            }
            // Keep the diff cache in sync with what was just painted, so the early-out above stays
            // honest for callers that do not write state.bgColor themselves.
            state.bgColor = fill;
            state.bgValid = true;
            state.bgStrokeWidth = strokeWidth;
            state.bgStrokeColor = strokeColor;
            state.surfaceOverlay = overlay;
            state.surfaceElevation = elevation;
            state.surfaceShadowColor = shadowColor;
        }
    }
}
