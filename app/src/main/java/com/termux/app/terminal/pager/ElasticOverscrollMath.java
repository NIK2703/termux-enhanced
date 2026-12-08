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
}
