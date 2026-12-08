package com.termux.app.terminal.shared;

/**
 * Edge-band auto-scroll maths shared by the overview drag, the history popups and the tab strip.
 *
 * <p>All three scrollers do the same thing while the finger rests near an edge: pick the edge,
 * turn the distance into the band into a 0..1 pull, and scale the per-frame step by it. The
 * coordinate space and the step size differ per caller, so this class owns only the parts that
 * must not drift apart.</p>
 */
public final class EdgeAutoScroll {

    private EdgeAutoScroll() {}

    /** Whether {@code pointer} is inside the edge band at either end of {@code [start, end]}. */
    public static boolean inBand(float pointer, int start, int end, int bandPx) {
        if (bandPx <= 0) {
            return false;
        }
        return pointer < start + bandPx || pointer > end - bandPx;
    }

    /**
     * Signed pull at {@code pointer}: {@code -1} at the start edge, {@code +1} at the end edge,
     * and {@code 0} outside both bands.
     */
    public static float signedStrength(float pointer, int start, int end, int bandPx) {
        if (bandPx <= 0) {
            return 0f;
        }
        if (pointer < start + bandPx) {
            return -Math.min(1f, (start + bandPx - pointer) / bandPx);
        }
        if (pointer > end - bandPx) {
            return Math.min(1f, (pointer - (end - bandPx)) / bandPx);
        }
        return 0f;
    }

    /**
     * One frame of edge auto-scroll, rounded to whole pixels.
     *
     * @param frameRatio real frame time divided by the 16 ms reference, from
     *                   {@link FrameTiming#ratio}
     */
    public static int step(float pointer, int start, int end, int bandPx, int maxStepPx,
                           float frameRatio) {
        if (maxStepPx <= 0) {
            return 0;
        }
        final float strength = signedStrength(pointer, start, end, bandPx);
        if (strength == 0f) {
            return 0;
        }
        return Math.round(maxStepPx * strength * frameRatio);
    }
}
