package com.termux.app.terminal.pager;

import android.content.Context;

import com.termux.view.ElasticOverdrag;
import com.termux.view.FiniteMath;

/**
 * The two-end elastic pull state machine shared by the pager, the tab strip and the overview grid.
 *
 * <p>The three surfaces used to carry the same accumulator arithmetic, the same
 * "pay off the opposite end first" rule and the same pay-back domain, with only the axis and the
 * field names renamed. This class owns that state once; the surface supplies the geometry and
 * writes the resulting displacement through {@link Surface}.</p>
 *
 * <p>Every entry point keeps the raw accumulator finite and capped, so a bad gesture can never
 * poison the view transform. The displacement itself stays on the surface: it may be composed
 * with other translations (centring, programmatic offsets), so only the surface knows how to
 * write it.</p>
 */
public final class ElasticOverscrollState {

    /** Where a surface applies the elastic state: geometry in, displacement out. */
    public interface Surface {
        /** The extent along the drag axis, at least 1px. */
        float extentPx();

        /** The displacement currently applied, in pixels. */
        float translationPx();

        /** Apply and store a displacement; the surface coerces and composes it. */
        void setTranslation(float px, float extentPx);
    }

    /** Receives the fling half of a scroll frame that a surface did not consume. */
    public interface FlingFrameSink {
        void onFlingFrame(boolean firstEdge, int requestedPx, int consumedPx,
                          int clampedPosition, int range);
    }

    private final Surface mSurface;
    private final Context mContext;
    private final ElasticOverscrollAnimator mAnimator =
            new ElasticOverscrollAnimator(new AnimatorHost());

    /** Accumulated (undamped) finger travel past the first / second end, in px. Never negative. */
    private float mFirstRawPx;
    private float mSecondRawPx;

    public ElasticOverscrollState(Surface surface, Context context) {
        mSurface = surface;
        mContext = context;
    }

    // ---- gesture input ----

    /**
     * The finger travelled {@code deltaPx} further past one end.
     *
     * <p>A new pull first pays off whatever the opposite end still holds, so "at most one end is
     * ever displaced" holds by construction. This is also what makes the single-page case work:
     * the return drag arrives as an unconsumed delta on the opposite edge, i.e. as a pull on the
     * other side.</p>
     *
     * @param firstEdge true for the surface's first end (left/top), false for the second
     * @param deltaPx   always positive — an increasing pull
     */
    public void pull(boolean firstEdge, float deltaPx) {
        // Rejects NaN as well: NaN > 0f is false.
        if (!(deltaPx > 0f) || !FiniteMath.isFinite(deltaPx)) {
            return;
        }
        mAnimator.cancelAnimators();
        // One extent read for the whole pull: every clamp and the write share it.
        final float extent = mSurface.extentPx();
        if (firstEdge) {
            float returned = Math.min(mSecondRawPx, deltaPx);
            mSecondRawPx = clampRaw(mSecondRawPx - returned, extent);
            mFirstRawPx = clampRaw(mFirstRawPx + deltaPx - returned, extent);
        } else {
            float returned = Math.min(mFirstRawPx, deltaPx);
            mFirstRawPx = clampRaw(mFirstRawPx - returned, extent);
            mSecondRawPx = clampRaw(mSecondRawPx + deltaPx - returned, extent);
        }
        apply(extent);
    }

    /**
     * One drag frame that may both scroll for real and run past an end. The scroll half is
     * handed back first, so the pull left behind is measured from the boundary rather than from
     * the frame's start.
     *
     * @param firstEdge     true for the surface's first end (left/top), false for the second
     * @param consumedPx    travel the surface absorbed as real scroll, always non-negative
     * @param unconsumedPx  travel past the end, always non-negative
     */
    public void dragFrame(boolean firstEdge, int consumedPx, int unconsumedPx) {
        if (consumedPx > 0) {
            bleed(consumedPx);
        }
        if (unconsumedPx > 0) {
            pull(firstEdge, unconsumedPx);
        }
    }

    /**
     * Split one scroll frame into travel the surface can absorb as real scroll and travel past an
     * end, then dispatch it either to the touch pull or to the fling sink.
     *
     * <p>A frame can do both at once — the last of the scroll and the first of the pull — when the
     * finger crosses the boundary mid-frame. The scroll half is handed back first, so the pull
     * left behind is measured from the boundary rather than from the frame's start. Direction is
     * taken from the delta's sign (the direction of travel), not from where the frame ends up: a
     * clamped fling finishes with the position exactly on an end, and a sign test on the clamped
     * position would read a fling into the start as an end pull.</p>
     */
    public void overScrollFrame(boolean firstEdge, int deltaPx, int positionPx, int rangePx,
                                boolean isTouchEvent, FlingFrameSink flingSink) {
        final int wanted = positionPx + deltaPx;
        final int clamped = Math.max(0, Math.min(rangePx, wanted));
        final int unconsumedPx = Math.abs(wanted - clamped);
        final int consumedPx = Math.abs(deltaPx) - unconsumedPx;
        if (isTouchEvent) {
            dragFrame(firstEdge, consumedPx, unconsumedPx);
        } else {
            flingSink.onFlingFrame(firstEdge, Math.abs(deltaPx), consumedPx, clamped, rangePx);
        }
    }

    /** Finger lifted (or the gesture was cancelled): spring back to the boundary. */
    public void release() {
        final float translation = mSurface.translationPx();
        clearRaw();
        if (translation != 0f) {
            mAnimator.startSpring(translation);
        }
    }

    /**
     * A fling ran into the wall: convert a slice of the unused velocity into extra pull on the
     * edge that was hit, then spring back. The conversion is shared with the other surfaces, so a
     * given gesture thresholds and caps identically on every device.
     *
     * @param firstEdge        the end that absorbed the fling; must be passed in, because the
     *                         displacement is 0 here and its sign says nothing
     * @param velocityPxPerSec always positive
     */
    public void absorb(boolean firstEdge, float velocityPxPerSec) {
        if (!(velocityPxPerSec > 0f) || !FiniteMath.isFinite(velocityPxPerSec)) {
            release();
            return;
        }
        mAnimator.cancelAnimators();
        final ElasticOverdrag.Impact impact = ElasticOverdrag.impact(
                velocityPxPerSec, mSurface.extentPx(), 0f,
                mContext.getResources().getDisplayMetrics().density);
        final float base = firstEdge ? mFirstRawPx : mSecondRawPx;
        mAnimator.startImpact(firstEdge, base, impact);
    }

    /**
     * Absorb a fling that reached an end, using the frame's arrival speed when it is known and
     * falling back to the launch velocity otherwise.
     */
    public void absorbFlingImpact(boolean firstEdge, float arrivalVelocityPxPerSec,
                                  float launchVelocityPxPerSec) {
        final float velocity = arrivalVelocityPxPerSec > 0f
                ? arrivalVelocityPxPerSec
                : Math.abs(launchVelocityPxPerSec);
        absorb(firstEdge, velocity);
    }

    /**
     * The surface scrolled for real by {@code giveBackPx}: hand the held pull back one pixel of
     * finger travel per pixel of scroll, so a pull-then-return gesture stays continuous.
     *
     * <p>Payback goes to the raw accumulator, never the damped value — the pull curve is concave,
     * so subtracting from the displacement would pay back at ~2.4x the rate the finger bought it
     * at and a single large scroll frame could zero the whole pull at once. Only the end that
     * currently holds the displacement can be giving anything back.</p>
     */
    public void bleed(float giveBackPx) {
        final float translation = mSurface.translationPx();
        if (translation == 0f) {
            return;
        }
        mAnimator.cancelAnimators();
        // One extent read for the whole frame: the clamp and the write share it.
        final float extent = mSurface.extentPx();
        if (translation > 0f) {
            mFirstRawPx = clampRaw(mFirstRawPx - giveBackPx, extent);
        }
        else {
            mSecondRawPx = clampRaw(mSecondRawPx - giveBackPx, extent);
        }
        apply(extent);
    }

    // ---- displacement ----

    /** The displacement currently held by the surface, in pixels. */
    public float translationPx() {
        return mSurface.translationPx();
    }

    private void apply() {
        apply(mSurface.extentPx());
    }

    private void apply(float extent) {
        mSurface.setTranslation(
                ElasticOverscrollMath.damp(mFirstRawPx, extent)
                        - ElasticOverscrollMath.damp(mSecondRawPx, extent),
                extent);
    }

    // ---- the "never displaced while idle" invariant ----

    public boolean isAnimating() {
        return mAnimator.isAnimating();
    }

    /**
     * Guarantee the surface is not left displaced once the gesture is over. The leftover is
     * <em>animated</em>, not zeroed: writing a clean 0 would snap up to the full cap.
     */
    public void settleNow() {
        if (mAnimator.isAnimating()) {
            return;
        }
        final float translation = mSurface.translationPx();
        if (translation != 0f) {
            // Displaced with no animator: the return was cancelled mid-flight. Hand the leftover
            // to the spring instead of zeroing it.
            clearRaw();
            mAnimator.startSpring(translation);
            return;
        }
        // A raw accumulator alone can never be on screen (non-zero raw always damps non-zero).
        if (hasRaw()) {
            reset();
        }
    }

    /** Drop any held displacement right now, without animating. */
    public void reset() {
        mAnimator.cancelAnimators();
        clearRaw();
        mSurface.setTranslation(0f, mSurface.extentPx());
    }

    // ---- internals ----

    private boolean hasRaw() {
        return mFirstRawPx != 0f || mSecondRawPx != 0f;
    }

    private void clearRaw() {
        mFirstRawPx = 0f;
        mSecondRawPx = 0f;
    }

    private float clampRaw(float rawPx) {
        return clampRaw(rawPx, mSurface.extentPx());
    }

    private float clampRaw(float rawPx, float extentPx) {
        return ElasticOverscrollMath.clampRaw(rawPx, extentPx);
    }

    private float inverseDamp(float dampedPx) {
        return ElasticOverscrollMath.inverseDamp(dampedPx, mSurface.extentPx());
    }

    private float maxPullPx() {
        return ElasticOverdrag.maxPull(mSurface.extentPx());
    }

    /** Adapter from the shared animator to this state's accumulators. */
    private final class AnimatorHost implements ElasticOverscrollAnimator.Host {
        @Override
        public float maxPullPx() {
            return ElasticOverscrollState.this.maxPullPx();
        }

        @Override
        public float clampRaw(float rawPx) {
            return ElasticOverscrollState.this.clampRaw(rawPx);
        }

        @Override
        public float inverseDamp(float dampedPx) {
            return ElasticOverscrollState.this.inverseDamp(dampedPx);
        }

        @Override
        public float translationPx() {
            return mSurface.translationPx();
        }

        @Override
        public void setTranslation(float px) {
            mSurface.setTranslation(px, mSurface.extentPx());
        }

        @Override
        public void applyDisplacement() {
            apply();
        }

        @Override
        public void setRaw(boolean firstEdge, float rawPx) {
            if (firstEdge) {
                mFirstRawPx = rawPx;
            }
            else {
                mSecondRawPx = rawPx;
            }
        }

        @Override
        public boolean hasRaw() {
            return ElasticOverscrollState.this.hasRaw();
        }

        @Override
        public void clearRaw() {
            ElasticOverscrollState.this.clearRaw();
        }

        @Override
        public void onImpactFinished() {
            release();
        }
        private AnimatorHost() {}
    }
}
