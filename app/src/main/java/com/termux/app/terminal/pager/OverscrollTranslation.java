package com.termux.app.terminal.pager;

/**
 * Bounded elastic displacement written to a surface's view transform.
 *
 * <p>Every elastic surface funnels its damped displacement through the same two rules: reject
 * non-finite values and clamp to the pull cap for the current extent, and skip the write when
 * the coerced value is already stored so a settle that writes 0 does not dirty the RenderNode.
 * Owning the value here keeps those invariants identical on the pager, the tab strip and the
 * overview grid.</p>
 */
public final class OverscrollTranslation {

    private float mPx;

    /** The currently stored displacement in pixels. */
    public float px() {
        return mPx;
    }

    /**
     * Coerce {@code px} for {@code extentPx} and store it.
     *
     * @return true when the stored displacement changed and the view must be updated.
     */
    public boolean set(float px, float extentPx) {
        px = ElasticOverscrollMath.coerceTranslation(px, extentPx);
        if (px == mPx) {
            return false;
        }
        mPx = px;
        return true;
    }

    /** Drop the stored displacement without touching the view. */
    public void clear() {
        mPx = 0f;
    }
}
