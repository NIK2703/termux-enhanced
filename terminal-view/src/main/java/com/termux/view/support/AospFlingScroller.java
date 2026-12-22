package com.termux.view.support;

import android.content.Context;
import android.util.Log;
import android.view.ViewConfiguration;
import android.view.animation.AnimationUtils;

/**
 * Vertical fling physics copied from AOSP {@code OverScroller.SplineOverScroller}.
 *
 * <p>The platform scroller cannot be trusted for this: some vendor frameworks (MIUI/HyperOS)
 * replace the spline calculation with their own velocity-linear curve that ignores
 * {@link #setFriction(float)}. Keeping the AOSP algorithm here makes the configured inertia
 * resistance actually change the fling distance and duration on every device, while the
 * default friction still matches the platform's list scrolling.</p>
 *
 * <p>Only the vertical displacement axis is needed by {@code TerminalView}; all other AOSP
 * behaviour (spline, clamping, edge bounce/springback) is kept intact so a fling that passes
 * the bounds still settles the same way.</p>
 */
public final class AospFlingScroller {

    private static final String LOG_TAG = "AospFlingScroller";

    private static final float GRAVITY = 2000.0f;

    /** DECELERATION_RATE = log(0.78) / log(0.9). */
    private static final float DECELERATION_RATE =
            (float) (Math.log(0.78) / Math.log(0.9));
    private static final float INFLEXION = 0.35f; // Tension lines cross at (INFLEXION, 1)
    private static final float START_TENSION = 0.5f;
    private static final float END_TENSION = 1.0f;
    private static final float P1 = START_TENSION * INFLEXION;
    private static final float P2 = 1.0f - END_TENSION * (1.0f - INFLEXION);

    private static final int NB_SAMPLES = 100;
    private static final float[] SPLINE_POSITION = new float[NB_SAMPLES + 1];
    private static final float[] SPLINE_TIME = new float[NB_SAMPLES + 1];

    private static final int SPLINE = 0;
    private static final int CUBIC = 1;
    private static final int BALLISTIC = 2;

    static {
        float xMin = 0.0f;
        float yMin = 0.0f;
        for (int i = 0; i < NB_SAMPLES; i++) {
            final float alpha = (float) i / NB_SAMPLES;

            float xMax = 1.0f;
            float x;
            float tx;
            float coef;
            while (true) {
                x = xMin + (xMax - xMin) / 2.0f;
                coef = 3.0f * x * (1.0f - x);
                tx = coef * ((1.0f - x) * P1 + x * P2) + x * x * x;
                if (Math.abs(tx - alpha) < 1E-5) {
                    break;
                }
                if (tx > alpha) {
                    xMax = x;
                } else {
                    xMin = x;
                }
            }
            SPLINE_POSITION[i] = coef * ((1.0f - x) * START_TENSION + x) + x * x * x;

            float yMax = 1.0f;
            float y;
            float dy;
            while (true) {
                y = yMin + (yMax - yMin) / 2.0f;
                coef = 3.0f * y * (1.0f - y);
                dy = coef * ((1.0f - y) * START_TENSION + y) + y * y * y;
                if (Math.abs(dy - alpha) < 1E-5) {
                    break;
                }
                if (dy > alpha) {
                    yMax = y;
                } else {
                    yMin = y;
                }
            }
            SPLINE_TIME[i] = coef * ((1.0f - y) * P1 + y * P2) + y * y * y;
        }
        SPLINE_POSITION[NB_SAMPLES] = SPLINE_TIME[NB_SAMPLES] = 1.0f;
    }

    private int mStart;
    private int mCurrentPosition;
    private int mFinal;
    private int mVelocity;
    private float mCurrVelocity;
    private float mDeceleration;
    private long mStartTime;
    private int mDuration;
    private int mSplineDuration;
    private int mSplineDistance;
    private boolean mFinished = true;
    private int mOver;
    private float mFlingFriction;
    private int mState = SPLINE;
    private float mPhysicalCoeff;

    public AospFlingScroller(Context context) {
        final float ppi = context.getResources().getDisplayMetrics().density * 160.0f;
        mPhysicalCoeff = android.hardware.SensorManager.GRAVITY_EARTH // g (m/s^2)
                * 39.37f // inch/meter
                * ppi
                * 0.84f; // look and feel tuning
        mFlingFriction = ViewConfiguration.getScrollFriction();
    }

    public void setFriction(float friction) {
        mFlingFriction = friction;
    }

    public boolean isFinished() {
        return mFinished;
    }

    public void forceFinished(boolean finished) {
        mFinished = finished;
    }

    public int getCurrY() {
        return mCurrentPosition;
    }

    public float getCurrVelocity() {
        return mCurrVelocity;
    }

    public boolean computeScrollOffset() {
        if (mFinished) {
            return false;
        }
        if (!update()) {
            if (!continueWhenFinished()) {
                finish();
            }
        }
        return true;
    }

    public void fling(int startY, int velocityY, int minY, int maxY) {
        fling(startY, velocityY, minY, maxY, 0);
    }

    private void fling(int start, int velocity, int min, int max, int over) {
        mOver = over;
        mFinished = false;
        mCurrVelocity = mVelocity = velocity;
        mDuration = mSplineDuration = 0;
        mStartTime = AnimationUtils.currentAnimationTimeMillis();
        mCurrentPosition = mStart = start;

        if (start > max || start < min) {
            startAfterEdge(start, min, max, velocity);
            return;
        }

        mState = SPLINE;
        float totalDistance = 0.0f;

        if (velocity != 0) {
            mDuration = mSplineDuration = getSplineFlingDuration(velocity);
            totalDistance = getSplineFlingDistance(velocity);
        }

        final float sign = velocity > 0 ? 1.0f : -1.0f;
        mSplineDistance = (int) (totalDistance * sign);
        mFinal = start + mSplineDistance;

        // Clamp to a valid final position.
        if (mFinal < min) {
            adjustDuration(mStart, mFinal, min);
            mFinal = min;
        }
        if (mFinal > max) {
            adjustDuration(mStart, mFinal, max);
            mFinal = max;
        }
    }

    private float getSplineDeceleration(int velocity) {
        return (float) Math.log(
                INFLEXION * Math.abs(velocity) / (mFlingFriction * mPhysicalCoeff));
    }

    private float getSplineFlingDistance(int velocity) {
        final float l = getSplineDeceleration(velocity);
        final float decelMinusOne = DECELERATION_RATE - 1.0f;
        return mFlingFriction * mPhysicalCoeff
                * (float) Math.exp(DECELERATION_RATE / decelMinusOne * l);
    }

    private int getSplineFlingDuration(int velocity) {
        final float l = getSplineDeceleration(velocity);
        final float decelMinusOne = DECELERATION_RATE - 1.0f;
        return (int) (1000.0f * (float) Math.exp(l / decelMinusOne));
    }

    private void adjustDuration(int start, int oldFinal, int newFinal) {
        final int oldDistance = oldFinal - start;
        final int newDistance = newFinal - start;
        if (oldDistance == 0) {
            return;
        }
        final float x = Math.abs((float) newDistance / oldDistance);
        final int index = (int) (NB_SAMPLES * x);
        if (index < NB_SAMPLES) {
            final float xInf = (float) index / NB_SAMPLES;
            final float xSup = (float) (index + 1) / NB_SAMPLES;
            final float tInf = SPLINE_TIME[index];
            final float tSup = SPLINE_TIME[index + 1];
            final float timeCoef = tInf + (x - xInf) / (xSup - xInf) * (tSup - tInf);
            mDuration *= timeCoef;
        }
    }

    private static float getDeceleration(int velocity) {
        return velocity > 0 ? -GRAVITY : GRAVITY;
    }

    private void startSpringback(int start, int end, int velocity) {
        mFinished = false;
        mState = CUBIC;
        mCurrentPosition = mStart = start;
        mFinal = end;
        final int delta = start - end;
        mDeceleration = getDeceleration(delta);
        mVelocity = -delta; // only sign is used
        mOver = Math.abs(delta);
        mDuration = (int) (1000.0f * Math.sqrt(-2.0f * delta / mDeceleration));
    }

    private void fitOnBounceCurve(int start, int end, int velocity) {
        // Simulate a bounce that started from the edge.
        final float durationToApex = -velocity / mDeceleration;
        final float velocitySquared = (float) velocity * velocity;
        final float distanceToApex = velocitySquared / 2.0f / Math.abs(mDeceleration);
        final float distanceToEdge = Math.abs(end - start);
        final float totalDuration = (float) Math.sqrt(
                2.0f * (distanceToApex + distanceToEdge) / Math.abs(mDeceleration));
        mStartTime -= (int) (1000.0f * (totalDuration - durationToApex));
        mCurrentPosition = mStart = end;
        mVelocity = (int) (-mDeceleration * totalDuration);
    }

    private void onEdgeReached() {
        final float velocitySquared = (float) mVelocity * mVelocity;
        float distance = velocitySquared / (2.0f * Math.abs(mDeceleration));
        final float sign = Math.signum(mVelocity);

        if (mOver <= 0) {
            // No overscroll allowance: stay on the edge instead of dividing by zero.
            distance = 0f;
        } else if (distance > mOver) {
            mDeceleration = -sign * velocitySquared / (2.0f * mOver);
            distance = mOver;
        }

        mOver = (int) distance;
        mState = BALLISTIC;
        mFinal = mStart + (int) (mVelocity > 0 ? distance : -distance);
        mDuration = -(int) (1000.0f * mVelocity / mDeceleration);
    }

    private void startBounceAfterEdge(int start, int end, int velocity) {
        mDeceleration = getDeceleration(velocity == 0 ? start - end : velocity);
        fitOnBounceCurve(start, end, velocity);
        onEdgeReached();
    }

    private void startAfterEdge(int start, int min, int max, int velocity) {
        if (start > min && start < max) {
            Log.e(LOG_TAG, "startAfterEdge called from a valid position");
            mFinished = true;
            return;
        }
        final boolean positive = start > max;
        final int edge = positive ? max : min;
        final int overDistance = start - edge;
        final boolean keepIncreasing = overDistance * velocity >= 0;
        if (keepIncreasing) {
            // Will result in a bounce or a to_boundary depending on velocity.
            startBounceAfterEdge(start, edge, velocity);
        } else {
            final float totalDistance = getSplineFlingDistance(velocity);
            if (totalDistance > Math.abs(overDistance)) {
                fling(start, velocity, positive ? min : start, positive ? start : max, mOver);
            } else {
                startSpringback(start, edge, velocity);
            }
        }
    }

    private void finish() {
        mCurrentPosition = mFinal;
        mFinished = true;
    }

    private boolean continueWhenFinished() {
        switch (mState) {
            case SPLINE:
                // Duration from start to null velocity.
                if (mDuration < mSplineDuration) {
                    // If the animation was clamped, we reached the edge.
                    mCurrentPosition = mStart = mFinal;
                    mVelocity = (int) mCurrVelocity;
                    mDeceleration = getDeceleration(mVelocity);
                    mStartTime += mDuration;
                    onEdgeReached();
                } else {
                    // Normal stop, no need to continue.
                    return false;
                }
                break;
            case BALLISTIC:
                mStartTime += mDuration;
                startSpringback(mFinal, mStart, 0);
                break;
            case CUBIC:
                return false;
            default:
                return false;
        }
        update();
        return true;
    }

    private boolean update() {
        final long time = AnimationUtils.currentAnimationTimeMillis();
        final long currentTime = time - mStartTime;

        if (currentTime == 0) {
            // Skip work but report that we're still going if we have a nonzero duration.
            return mDuration > 0;
        }
        if (currentTime > mDuration) {
            return false;
        }

        float distance;
        switch (mState) {
            case SPLINE: {
                final float t = (float) currentTime / mSplineDuration;
                final int index = (int) (NB_SAMPLES * t);
                float distanceCoef = 1.0f;
                float velocityCoef = 0.0f;
                if (index < NB_SAMPLES) {
                    final float tInf = (float) index / NB_SAMPLES;
                    final float tSup = (float) (index + 1) / NB_SAMPLES;
                    final float dInf = SPLINE_POSITION[index];
                    final float dSup = SPLINE_POSITION[index + 1];
                    velocityCoef = (dSup - dInf) / (tSup - tInf);
                    distanceCoef = dInf + (t - tInf) * velocityCoef;
                }
                distance = distanceCoef * mSplineDistance;
                mCurrVelocity = velocityCoef * mSplineDistance / mSplineDuration * 1000.0f;
                break;
            }
            case BALLISTIC: {
                final float t = currentTime / 1000.0f;
                mCurrVelocity = mVelocity + mDeceleration * t;
                distance = mVelocity * t + mDeceleration * t * t / 2.0f;
                break;
            }
            case CUBIC: {
                final float t = (float) currentTime / mDuration;
                final float t2 = t * t;
                final float sign = Math.signum(mVelocity);
                distance = sign * mOver * (3.0f * t2 - 2.0f * t * t2);
                mCurrVelocity = sign * mOver * 6.0f * (-t + t2);
                break;
            }
            default:
                return false;
        }

        mCurrentPosition = mStart + (int) Math.round(distance);
        return true;
    }
}
