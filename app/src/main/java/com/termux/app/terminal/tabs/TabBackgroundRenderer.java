package com.termux.app.terminal.tabs;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.graphics.Color;
import android.view.View;
import android.view.animation.AccelerateDecelerateInterpolator;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.app.TermuxAppConstants;
import com.termux.app.terminal.shared.FloatingShadow;
import com.termux.app.terminal.shared.TabProgressDrawable;
import com.termux.app.terminal.ui.TermuxColorSchemeManager;
import com.termux.terminal.TerminalSession;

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

        /** Window background for a session, including the effective transparency alpha. */
        int progressBaseColor(@Nullable TerminalSession session);

        boolean isOverlayAppearance();

        int overlayFill();

        int overlayActiveFill();

        int overlayStrokeWidthPx();

        int overlayStrokeColor();

        int overlayElevationPx();

        int overlayShadowColor();

        /** Left inset of the running OSC 133 spinner inside a tab. */
        int statusInsetPx();

        /** Radius of the running OSC 133 spinner. */
        int statusRadiusPx();

        /** Left inset of the smaller finished-status dot. */
        int finishedStatusInsetPx();

        /** Radius of the smaller finished-status dot. */
        int finishedStatusRadiusPx();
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

    /**
     * Bind one tab's OSC 9;4 state to its background. Progress is stored in the render state even
     * before the scheme palette has installed a drawable, so a tab created during a palette pass
     * picks it up as soon as the background is applied.
     */
    public void applyProgress(@Nullable View tabView, int state, int value, int color,
                              @Nullable TerminalSession session) {
        final TabStripRenderer.State renderState = TabStripRenderer.State.fromView(tabView);
        if (renderState == null) {
            return;
        }
        renderState.progressState = state;
        renderState.progressValue = value;
        renderState.progressColor = color;
        final TabProgressDrawable drawable = renderState.bgDrawable;
        if (renderState.bgValid && drawable != null) {
            drawable.setProgress(state, value, color, mHost.progressBaseColor(session));
            if (tabView != null && tabView.getBackground() != drawable) {
                tabView.setBackground(drawable);
            }
        }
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
        final TabStripRenderer.State state = TabStripRenderer.State.fromView(view);
        final float previousRatio = state != null ? state.bgActiveRatio : activeRatio;
        if (state != null) {
            state.bgActiveRatio = activeRatio;
        }
        final TabProgressDrawable drawable = obtainDrawable(state);
        drawable.setSelectionRatio(activeRatio);
        if (state != null && state.commandStatusFadingOut
                && activeRatio + 0.001f < previousRatio) {
            // The tab is leaving the selected state. Drop the finished dot's retained colour
            // before the tint comes back, so a swipe away cannot reveal it again.
            state.commandStatusFadingOut = false;
            state.commandStatusColor = 0;
            state.commandStatusFadeColor = 0;
            state.commandStatusRunning = false;
            drawable.setCommandStatus(0, mHost.statusInsetPx(), mHost.statusRadiusPx(), false);
        }
        final AppearanceSpec spec = resolveAppearance(activeRatio, color);
        if (isAppearanceInstalled(state, drawable, view, spec)) {
            // Nothing to do — the drawable already carries this exact appearance and is still
            // installed. onPageScrolled() calls this twice per swipe frame, and
            // TabProgressDrawable.setBaseColor() invalidates unconditionally, so without this
            // early-out every frame re-recorded the tab's display list even while the blend ratio
            // had not moved.
            return;
        }
        // Mutate the SAME drawable instead of allocating a fresh one per call.
        applyFill(drawable, view, state, spec);
        applySurface(view, state, spec);
    }

    private TabProgressDrawable obtainDrawable(@Nullable TabStripRenderer.State state) {
        if (state != null && state.bgDrawable != null) {
            return state.bgDrawable;
        }
        final TabProgressDrawable drawable = new TabProgressDrawable();
        drawable.setCornerRadius(mHost.effectiveCornerRadiusPx());
        if (state != null) {
            state.bgDrawable = drawable;
        }
        return drawable;
    }

    private AppearanceSpec resolveAppearance(float activeRatio, int color) {
        final boolean overlay = mHost.isOverlayAppearance();
        final int fill = overlay
                ? TermuxColorSchemeManager.blendColor(
                        mHost.overlayFill(), mHost.overlayActiveFill(), activeRatio)
                : color;
        return new AppearanceSpec(overlay, fill,
                overlay ? mHost.overlayStrokeWidthPx() : 0,
                overlay ? mHost.overlayStrokeColor() : Color.TRANSPARENT,
                overlay ? mHost.overlayElevationPx() : 0,
                overlay ? mHost.overlayShadowColor() : Color.TRANSPARENT);
    }

    private boolean isAppearanceInstalled(@Nullable TabStripRenderer.State state,
                                          TabProgressDrawable drawable, View view,
                                          AppearanceSpec spec) {
        return state != null && view.getBackground() == drawable
                && hasSameFill(state, spec) && hasSameSurface(state, spec);
    }

    private static boolean hasSameFill(@NonNull TabStripRenderer.State state,
                                       AppearanceSpec spec) {
        return state.bgValid && state.bgColor == spec.fill
                && state.bgStrokeWidth == spec.strokeWidth
                && state.bgStrokeColor == spec.strokeColor;
    }

    private static boolean hasSameSurface(@NonNull TabStripRenderer.State state,
                                          AppearanceSpec spec) {
        return state.surfaceOverlay == spec.overlay
                && state.surfaceElevation == spec.elevation
                && state.surfaceShadowColor == spec.shadowColor;
    }

    private void applyFill(TabProgressDrawable drawable, View view,
                           @Nullable TabStripRenderer.State state, AppearanceSpec spec) {
        drawable.setCornerRadius(mHost.effectiveCornerRadiusPx());
        if (state == null || !state.bgValid || state.bgColor != spec.fill) {
            drawable.setBaseColor(spec.fill);
        }
        if (state == null || !state.bgValid || state.bgStrokeWidth != spec.strokeWidth
                || state.bgStrokeColor != spec.strokeColor) {
            drawable.setStroke(spec.strokeWidth, spec.strokeColor);
        }
        if (state != null) {
            drawable.setProgress(state.progressState, state.progressValue, state.progressColor,
                mHost.progressBaseColor(state.session));
            final boolean running = state.commandStatusRunning;
            drawable.setCommandStatus(state.commandStatusColor,
                running ? mHost.statusInsetPx() : mHost.finishedStatusInsetPx(),
                running ? mHost.statusRadiusPx() : mHost.finishedStatusRadiusPx(),
                running);
        } else {
            drawable.setCommandStatus(Color.TRANSPARENT, 0f, 0f, false);
        }
        if (view.getBackground() != drawable) {
            view.setBackground(drawable);
        }
    }

    private void applySurface(View view, @Nullable TabStripRenderer.State state,
                              AppearanceSpec spec) {
        if (state == null) {
            return;
        }
        if (!hasSameSurface(state, spec)) {
            FloatingShadow.apply(view, spec.elevation, spec.shadowColor);
        }
        // Keep the diff cache in sync with what was just painted, so the early-out above stays
        // honest for callers that do not write state.bgColor themselves.
        state.bgColor = spec.fill;
        state.bgValid = true;
        state.bgStrokeWidth = spec.strokeWidth;
        state.bgStrokeColor = spec.strokeColor;
        state.surfaceOverlay = spec.overlay;
        state.surfaceElevation = spec.elevation;
        state.surfaceShadowColor = spec.shadowColor;
    }

    /** One resolved tab background appearance, compared against the cached state. */
    private static final class AppearanceSpec {
        final boolean overlay;
        final int fill;
        final int strokeWidth;
        final int strokeColor;
        final int elevation;
        final int shadowColor;

        AppearanceSpec(boolean overlay, int fill, int strokeWidth, int strokeColor,
                       int elevation, int shadowColor) {
            this.overlay = overlay;
            this.fill = fill;
            this.strokeWidth = strokeWidth;
            this.strokeColor = strokeColor;
            this.elevation = elevation;
            this.shadowColor = shadowColor;
        }
    }
}
