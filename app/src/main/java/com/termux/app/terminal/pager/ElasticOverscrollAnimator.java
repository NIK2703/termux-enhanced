package com.termux.app.terminal.pager;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;

import androidx.annotation.Nullable;

import com.termux.view.ElasticOverdrag;
import com.termux.view.FiniteMath;

/**
 * The fly-out and spring-back animators shared by every elastic over-drag surface.
 *
 * <p>The three surfaces — the horizontal tab strip ({@link ElasticHorizontalScrollView}), the
 * session pager ({@link PagerOverscrollController}) and the overview grid ({@link
 * SessionOverviewScrollView}) — used to carry the same {@link ValueAnimator} plumbing with only
 * the axis and the accumulator fields renamed. This class owns that lifecycle once; each surface
 * implements {@link Host} to say where the raw travel and the resulting translation go.</p>
 *
 * <p>It also keeps the "never left displaced while idle" invariant: cancelling an animation
 * unhooks its listeners first, so a cancelled spring cannot deliver an {@code onAnimationEnd}
 * that snaps the content to the boundary mid-gesture. When a spring is interrupted, the raw
 * accumulator is re-seeded from the on-screen displacement so the next pull continues smoothly.</p>
 */
public final class ElasticOverscrollAnimator {

    /** Where a surface stores the elastic state the animators drive. */
    public interface Host {
        /** Cap of the displacement, in pixels, along the surface's drag axis. */
        float maxPullPx();

        /** Positive, finite raw travel capped at the saturation distance. */
        float clampRaw(float rawPx);

        /** Raw travel that produces {@code dampedPx} on screen. */
        float inverseDamp(float dampedPx);

        /** The displacement currently applied, in pixels. */
        float translationPx();

        /** Apply a displacement and store it as the current one. */
        void setTranslation(float px);

        /** Recompute the displacement from the raw accumulators. */
        void applyDisplacement();

        /** Write one edge's raw accumulator. */
        void setRaw(boolean firstEdge, float rawPx);

        /** Whether either raw accumulator is non-zero. */
        boolean hasRaw();

        /** Zero both raw accumulators without touching the displacement. */
        void clearRaw();

        /** Called when the fly-out reaches its last sample. */
        void onImpactFinished();
    }

    private final Host mHost;

    private ValueAnimator mSpring;
    private ValueAnimator mImpact;

    public ElasticOverscrollAnimator(Host host) {
        mHost = host;
    }

    public boolean isAnimating() {
        return mSpring != null || mImpact != null;
    }

    /**
     * Play the fly-out half of an impact. The samples are raw travel integrated in displacement,
     * so a harder flick flies out faster as well as further; the last sample hands the stretch
     * to {@link Host#onImpactFinished()}.
     *
     * @param firstEdge true for the surface's first edge (left/top), false for the second
     * @param baseRaw   raw travel already held on that edge
     * @param impact    impulse to play, or null to release immediately
     */
    public void startImpact(boolean firstEdge, float baseRaw, @Nullable ElasticOverdrag.Impact impact) {
        cancelAnimators();
        if (impact == null || impact.durationMs <= 0L || !(impact.peakTravelPx() > 0f)) {
            mHost.onImpactFinished();
            return;
        }
        ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(impact.durationMs);
        // Linear: the samples ARE the timing. A stateless interpolator is not worth allocating.
        animator.setInterpolator(ElasticOverdrag.LINEAR);
        animator.addUpdateListener(animation -> {
            float progress = (Float) animation.getAnimatedValue();
            if (!FiniteMath.isFinite(progress)) {
                return;
            }
            mHost.setRaw(firstEdge, mHost.clampRaw(baseRaw + impact.travelAt(progress)));
            mHost.applyDisplacement();
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                mImpact = null;
                mHost.onImpactFinished();
            }
        });
        mImpact = animator;
        animator.start();
    }

    /** Spring the current displacement back to the boundary. */
    public void startSpring(float from) {
        cancelAnimators();
        if (!FiniteMath.isFinite(from) || from == 0f) {
            // Nothing sane to animate from: drop the displacement instead of animating NaN.
            mHost.clearRaw();
            mHost.setTranslation(0f);
            return;
        }
        float max = mHost.maxPullPx();
        from = Math.max(-max, Math.min(max, from));
        ValueAnimator animator = ValueAnimator.ofFloat(from, 0f);
        animator.setDuration(ElasticOverdrag.SPRING_DURATION_MS);
        animator.setInterpolator(ElasticOverdrag.SPRING);
        animator.addUpdateListener(animation ->
                mHost.setTranslation((Float) animation.getAnimatedValue()));
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                mSpring = null;
                mHost.clearRaw();
                mHost.setTranslation(0f);
            }
        });
        mSpring = animator;
        animator.start();
    }

    /** Stop both the fly-out and the return, leaving the displacement exactly where it is. */
    public void cancelAnimators() {
        cancelImpact();
        cancelSpring();
    }

    private void cancelImpact() {
        ValueAnimator impact = mImpact;
        mImpact = null;
        if (impact == null) {
            return;
        }
        // Unhook before cancelling: cancel() fires onAnimationEnd too, which would release into
        // the spring and fight whatever is taking over.
        impact.removeAllUpdateListeners();
        impact.removeAllListeners();
        impact.cancel();
    }

    private void cancelSpring() {
        ValueAnimator spring = mSpring;
        mSpring = null;
        if (spring == null) {
            return;
        }
        // Unhook before cancelling: cancel() fires onAnimationEnd too, which would snap the
        // content to the boundary mid-gesture.
        spring.removeAllUpdateListeners();
        spring.removeAllListeners();
        spring.cancel();
        // The spring drove the displacement directly, so the accumulators are stale — re-seed
        // them so a pull that interrupts the bounce continues from the position on screen.
        final float translation = mHost.translationPx();
        if (!mHost.hasRaw() && translation != 0f) {
            if (translation > 0f) {
                mHost.setRaw(true, mHost.inverseDamp(translation));
            }
            else {
                mHost.setRaw(false, mHost.inverseDamp(-translation));
            }
        }
    }
}
