package com.termux.app.terminal.pager;

import com.termux.view.ElasticOverdrag;
import com.termux.view.FiniteMath;

/**
 * Rubber-band arithmetic shared by the horizontal strip, the session pager and the overview grid.
 *
 * <p>The three surfaces used to reach these helpers through {@link PagerOverscrollController},
 * which made two plain views depend on the pager controller for physics they have nothing to do
 * with. The math lives here instead; {@link ElasticOverdrag} still owns the curve itself.</p>
 */
public final class ElasticOverscrollMath {

    private ElasticOverscrollMath() {}

    /** Damped displacement produced by {@code rawPx} of pull on an extent of {@code extentPx}. */
    static float damp(float rawPx, float extentPx) {
        // Rejects NaN as well.
        if (!(rawPx > 0f)) {
            return 0f;
        }
        return ElasticOverdrag.damp(rawPx, extentPx);
    }

    /** Inverse of {@link #damp(float, float)}: the raw travel that produces {@code dampedPx}. */
    static float inverseDamp(float dampedPx, float extentPx) {
        if (!(dampedPx > 0f)) {
            return 0f;
        }
        return clampRaw(ElasticOverdrag.undamp(dampedPx, extentPx), extentPx);
    }

    /** Positive, finite raw accumulator, capped at the saturation travel. */
    static float clampRaw(float rawPx, float extentPx) {
        if (!(rawPx > 0f) || !FiniteMath.isFinite(rawPx)) {
            return 0f;
        }
        return ElasticOverdrag.clampRaw(rawPx, extentPx);
    }

    /** Clamp a signed displacement into the finite {@code [-maxPull, +maxPull]} band. */
    public static float coerceTranslation(float px, float extentPx) {
        if (!FiniteMath.isFinite(px)) {
            px = 0f;
        }
        final float max = ElasticOverdrag.maxPull(extentPx);
        return Math.max(-max, Math.min(max, px));
    }

    /**
     * Map a signed displacement from one surface's cap onto another surface's cap. Invalid or
     * non-positive source caps yield {@code 0}, so a bad value can never displace the target.
     */
    public static float scaleOverscroll(float displacementPx, float sourceMaxPullPx,
                                        float targetExtentPx) {
        if (!FiniteMath.isFinite(displacementPx)
                || !FiniteMath.isFinite(sourceMaxPullPx) || !(sourceMaxPullPx > 0f)) {
            return 0f;
        }
        float fraction = displacementPx / sourceMaxPullPx;
        if (fraction > 1f) {
            fraction = 1f;
        } else if (fraction < -1f) {
            fraction = -1f;
        }
        if (!FiniteMath.isFinite(fraction)) {
            return 0f;
        }
        final float targetMaxPullPx = ElasticOverdrag.maxPull(targetExtentPx);
        return Math.max(-targetMaxPullPx, Math.min(targetMaxPullPx,
            fraction * targetMaxPullPx));
    }
}
