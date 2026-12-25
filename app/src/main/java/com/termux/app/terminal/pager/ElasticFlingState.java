package com.termux.app.terminal.pager;

import android.view.View;

import com.termux.app.TermuxAppConstants;
import com.termux.view.FiniteMath;

/**
 * Fling lifecycle shared by the elastic scroll surfaces.
 *
 * <p>The vertical overview grid and the horizontal tab strip carried the same fling bookkeeping:
 * a once-per-fling impact guard, a measured arrival speed, the deferred settle check that makes a
 * bled-back pull return cleanly, and the idle expiry that keeps frames from a programmatic scroll
 * from being mistaken for a fling impact. This class owns that state once; the surface supplies
 * only the {@link View} that hosts the callbacks and the {@link ElasticOverscrollState} that
 * actually moves.</p>
 */
public final class ElasticFlingState implements ElasticOverscrollState.FlingFrameSink {

    private static final long FLING_IDLE_MS = TermuxAppConstants.Overview.FLING_IDLE_MS;
    private static final long FLING_IDLE_NANOS = FLING_IDLE_MS * 1_000_000L;

    private final View mHost;
    private final ElasticOverscrollState mOverscroll;

    /** A fling frame arrived since the last settle check (the fling is still travelling). */
    private boolean mFlingFrameSeen;
    /** The one bounce per fling has already been played. */
    private boolean mFlingImpactSpent;
    /** The release that launched this fling already held a pull, so no impulse may stack. */
    private boolean mDragPullAbsorbed;
    /** True while frames arriving belong to a fling this view launched. */
    private boolean mFlingArmed;
    /** Timestamp of the previous fling frame, for the speed measurement. */
    private long mLastFlingFrameNanos;
    /** Last fling activity, used only by the disarm timer. */
    private long mFlingLastActivityNanos;
    /** True while a settle check is already posted, so fling frames do not repost it. */
    private boolean mSettleCheckPending;
    /** The speed the fling is carrying, in px/s. */
    private float mFlingArrivalPxPerSec;
    /** The velocity the fling was launched with, as handed to {@code fling(int)}. */
    private float mFlingLaunchVelocityPx;

    /** Deferred settle check — see {@link #ensureSettled()}. */
    private final Runnable mSettleRunnable = this::settleNow;

    /**
     * The expiry of {@link #mFlingArmed}. Fling frames only refresh a timestamp, so this runnable
     * is posted once and reposts itself while frames keep arriving instead of being removed and
     * re-posted from every frame.
     */
    private final Runnable mFlingDisarm = this::disarmFling;

    public ElasticFlingState(View host, ElasticOverscrollState overscroll) {
        mHost = host;
        mOverscroll = overscroll;
    }

    /**
     * Record the start of a fling: its launch velocity, the state that makes the bounce happen at
     * most once per fling, and the lifetime of the armed flag.
     */
    public void startFling(int velocityPxPerSec) {
        mFlingLaunchVelocityPx = velocityPxPerSec;
        mFlingArrivalPxPerSec = 0f;
        mFlingImpactSpent = false;
        mFlingFrameSeen = false;
        mFlingArmed = true;
        mLastFlingFrameNanos = 0L;
        mFlingLastActivityNanos = System.nanoTime();
        mHost.removeCallbacks(mFlingDisarm);
        mHost.postOnAnimationDelayed(mFlingDisarm, FLING_IDLE_MS);
    }

    /** A new touch gesture begins; any pull recorded for the previous release no longer applies. */
    public void onTouchDown() {
        mDragPullAbsorbed = false;
    }

    /**
     * Record whether the release that launched a fling already holds a pull. The release is
     * answered by the pull's own spring, so the fling must not add an impulse on top.
     */
    public void onRelease(float translationPx) {
        mDragPullAbsorbed = translationPx != 0f;
    }

    /**
     * Finish a touch release: record the pull that the release may already hold, then hand the
     * displacement to its settle/spring path.
     */
    public void release(float translationPx) {
        onRelease(translationPx);
        mOverscroll.release();
    }

    public boolean isImpactBlocked() {
        return mFlingImpactSpent || mDragPullAbsorbed || !mFlingArmed;
    }

    @Override
    public void onFlingFrame(boolean firstEdge, int requestedPx, int consumedPx,
                             int clampedPosition, int range) {
        final float dtSeconds = beginFlingFrame();

        if (consumedPx > 0) {
            // In range: one frame's travel over that frame's own duration is a real speed.
            if (dtSeconds > 0f && FiniteMath.isFinite(dtSeconds)) {
                mFlingArrivalPxPerSec = requestedPx / dtSeconds;
            }
            mOverscroll.bleed(consumedPx);
            // It is a fling giving the pull back — nothing else will notice if this one stops
            // before the displacement reaches 0. A normal in-range fling has no displacement, so
            // posting the settle check every frame would only keep a no-op callback alive.
            if (mOverscroll.translationPx() != 0f) {
                ensureSettled();
            }
        }

        if (isImpactBlocked()) {
            return;
        }
        // "At an end": the position is pinned to one of the two ends — landed exactly on one or
        // was clamped back onto one.
        if (!isAtEnd(clampedPosition, range)) {
            return;
        }

        mFlingImpactSpent = true;
        mOverscroll.absorbFlingImpact(firstEdge, mFlingArrivalPxPerSec, mFlingLaunchVelocityPx);
    }

    /** Record this frame's timestamp and return the time elapsed since the previous one. */
    private float beginFlingFrame() {
        mFlingFrameSeen = true;
        final long now = System.nanoTime();
        mFlingLastActivityNanos = now;
        final float dtSeconds = mLastFlingFrameNanos == 0L
                ? 0f : (now - mLastFlingFrameNanos) / 1_000_000_000f;
        mLastFlingFrameNanos = now;
        return dtSeconds;
    }

    private static boolean isAtEnd(int clampedPosition, int range) {
        return clampedPosition == 0 || clampedPosition == range;
    }

    /**
     * Guarantee the surface is never left displaced once the gesture is over.
     *
     * <p>{@link ElasticOverscrollState#bleed(float)} strips animation listeners before cancelling,
     * which also removes the only guaranteed writer of a clean 0; a fling can keep the bleed
     * running long after the finger is gone. So after every fling frame that gives the pull back
     * a check for leftover displacement is posted, re-posting while frames keep arriving. The
     * check animates what it finds rather than zeroing it — a clean 0 would be a visible snap of
     * up to the full cap.</p>
     */
    private void ensureSettled() {
        if (mSettleCheckPending) {
            return;
        }
        mSettleCheckPending = true;
        mHost.postOnAnimation(mSettleRunnable);
    }

    private void settleNow() {
        mSettleCheckPending = false;
        final boolean flingStillRunning = mFlingFrameSeen;
        mFlingFrameSeen = false;
        if (mOverscroll.isAnimating()) {
            return;
        }
        if (flingStillRunning) {
            // A fling frame arrived since the last check, so the scroll is still in flight and
            // may still be holding the displacement. Look again next frame instead of deciding.
            ensureSettled();
            return;
        }
        mOverscroll.settleNow();
    }

    /** Repost while fling frames keep arriving; otherwise let the armed state lapse. */
    private void disarmFling() {
        if (System.nanoTime() - mFlingLastActivityNanos < FLING_IDLE_NANOS) {
            mHost.postOnAnimationDelayed(mFlingDisarm, FLING_IDLE_MS);
        } else {
            mFlingArmed = false;
        }
    }

    /** Cancel a posted settle check without dropping the rest of the fling bookkeeping. */
    public void cancelPendingSettle() {
        mSettleCheckPending = false;
        mHost.removeCallbacks(mSettleRunnable);
    }

    /** Drop the fling bookkeeping and pending checks, without touching the displacement. */
    public void reset() {
        cancelPendingSettle();
        mHost.removeCallbacks(mFlingDisarm);
        mFlingFrameSeen = false;
    }
}
