package com.termux.app.terminal.panel;

import android.content.Context;
import android.os.Build;
import android.util.AttributeSet;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.widget.LinearLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * The session tab strip container, with one extra gesture: a vertical swipe toward the terminal
 * opens the all-sessions overview.
 *
 * <p>Direction follows the panel's position, queried live through {@link Listener}, so moving the
 * tab strip from the top to the bottom of the window needs no separate wiring. Horizontal drags,
 * the tab strip's elastic scroll and the directory-history swipe on the {@code +} button are
 * untouched: only a vertical-dominant movement past the system touch slop is intercepted, and a
 * child that calls {@code requestDisallowInterceptTouchEvent} wins as usual.</p>
 */
public class TabPanelLayout extends LinearLayout {

    /**
     * Softest tick available on this device for the overview-opening gesture. API 34 has a
     * dedicated very soft segment tick; API 27+ has the text-handle tick, which is much lighter
     * than a clock/key click; older devices fall back to a virtual key tap.
     */
    public static final int OVERVIEW_GESTURE_FEEDBACK =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                    ? HapticFeedbackConstants.SEGMENT_FREQUENT_TICK
                    : Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1
                            ? HapticFeedbackConstants.TEXT_HANDLE_MOVE
                            : HapticFeedbackConstants.VIRTUAL_KEY;

    /**
     * Touch callback for the transient over-terminal strip. The panel stays visible while a
     * gesture is in progress and restarts its idle timer from the release.
     */
    public interface InteractionListener {
        void onInteractionStart();

        void onInteractionEnd();
    }

    public interface Listener {
        /** Whether there is anything to show. */
        boolean canOpenOverview();

        /** True when the panel is at the top, i.e. a downward swipe points at the terminal. */
        boolean opensOnSwipeDown();

        /** Called once per gesture, after the movement has been recognized. */
        void onOverviewRequested();

        /**
         * Called on the release that ends the gesture which opened the overview.
         *
         * @param windowX x of the release in the window's coordinate space, the same space
         *                {@link android.view.View#getGlobalVisibleRect} uses for the cards
         * @param windowY y of the release in the window's coordinate space
         */
        void onOverviewGestureReleased(float windowX, float windowY);

        /** Called while the finger moves over the open overview, for hover highlighting. */
        void onOverviewGestureHover(float windowX, float windowY);

        /** Called when the opened gesture is cancelled before release. */
        void onOverviewGestureCancelled();
    }

    private final int mTouchSlop;
    /** Reused buffer for {@link #notifyOverviewPoint(Listener, MotionEvent, boolean)}. */
    private final int[] mLocationInWindow = new int[2];
    private float mDownX;
    private float mDownY;
    private boolean mTracking;
    private boolean mGestureConsumed;
    /** Primary pointer of the gesture that opened the overview. */
    private int mOverviewPointerId = -1;
    /** True once the swipe has opened the overview, for hover/release/cancel routing. */
    private boolean mOverviewOpened;
    @Nullable
    private Listener mListener;
    @Nullable
    private InteractionListener mInteractionListener;
    /** True from the panel's ACTION_DOWN until its UP/CANCEL or an unhandled DOWN. */
    private boolean mInteractionActive;

    /** True while the strip is invisible and must let touches reach the terminal behind it. */
    private boolean mTouchPassthrough;

    public TabPanelLayout(Context context) {
        this(context, null);
    }

    public TabPanelLayout(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        // The panel holds a single weighted ScrollView. With baseline alignment on, LinearLayout
        // measures it twice to obtain a baseline: once with UNSPECIFIED specs and again in the
        // weight pass. The panel has no baseline-aligned siblings, so disable that pre-measure.
        setBaselineAligned(false);
        mTouchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
    }

    public void setListener(@Nullable Listener listener) {
        mListener = listener;
    }

    public void setInteractionListener(@Nullable InteractionListener listener) {
        mInteractionListener = listener;
    }

    /**
     * Keep the strip in the hierarchy (it must stay measured for lift calculations) while making
     * new touches pass through to the view behind it, as they must while the over-terminal panel
     * is faded out.
     *
     * <p>An overview-opening gesture is the exception: the overview hides the strip as soon as
     * the swipe is recognized, but that same finger still has to reach this view for hover and
     * release selection. Only a gesture that has not opened the overview is discarded here.</p>
     */
    public void setTouchPassthrough(boolean passthrough) {
        if (mTouchPassthrough == passthrough) {
            return;
        }
        mTouchPassthrough = passthrough;
        if (passthrough) {
            if (!mOverviewOpened) {
                resetOverviewGesture();
            }
            endInteraction();
        }
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        final int action = event.getActionMasked();
        if (mTouchPassthrough) {
            if (action == MotionEvent.ACTION_DOWN) {
                // A new touch belongs to whatever is behind the faded strip. Drop any stale
                // gesture state before declining it.
                resetOverviewGesture();
                endInteraction();
                return false;
            }
            if (!mOverviewOpened) {
                return false;
            }
        }
        if (action == MotionEvent.ACTION_DOWN) {
            mInteractionActive = true;
            if (mInteractionListener != null) {
                mInteractionListener.onInteractionStart();
            }
        }
        final boolean handled = super.dispatchTouchEvent(event);
        if (action == MotionEvent.ACTION_DOWN && !handled) {
            // Nothing in the panel took the gesture, so no UP will arrive here. Do not leave the
            // strip pinned awake for a touch that never became an interaction.
            endInteraction();
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            endInteraction();
        }
        return handled;
    }

    private void endInteraction() {
        if (!mInteractionActive) {
            return;
        }
        mInteractionActive = false;
        if (mInteractionListener != null) {
            mInteractionListener.onInteractionEnd();
        }
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                // The previous gesture can end with its UP redirected elsewhere (the overview
                // closes and focus changes inside the release callback). Start from a known
                // state instead of trusting that onTouchEvent saw that UP.
                resetOverviewGesture();
                mDownX = event.getX();
                mDownY = event.getY();
                mTracking = true;
                break;
            case MotionEvent.ACTION_MOVE:
                if (tryStartOverviewGesture(event)) {
                    return true;
                }
                break;
            case MotionEvent.ACTION_UP:
                resetOverviewGesture();
                break;
            case MotionEvent.ACTION_CANCEL:
                if (mOverviewOpened && mListener != null) {
                    mListener.onOverviewGestureCancelled();
                }
                resetOverviewGesture();
                break;
        }
        return false;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        final int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN && mGestureConsumed) {
            // A new finger with the old state still set: reset and let normal dispatch (and the
            // next MOVE interception) decide, instead of keeping the stale target.
            resetOverviewGesture();
            return false;
        }
        if (!mGestureConsumed) {
            return super.onTouchEvent(event);
        }
        handleConsumedGesture(action, event);
        return true;
    }

    private boolean tryStartOverviewGesture(MotionEvent event) {
        if (!mTracking || mGestureConsumed) {
            return false;
        }
        final float dx = event.getX() - mDownX;
        final float dy = event.getY() - mDownY;
        if (Math.abs(dy) <= mTouchSlop || Math.abs(dy) <= Math.abs(dx)) {
            return false;
        }

        final Listener listener = mListener;
        if (listener == null || !listener.canOpenOverview()) {
            return false;
        }
        final boolean towardTerminal = listener.opensOnSwipeDown() ? dy > 0 : dy < 0;
        if (!towardTerminal) {
            return false;
        }

        mGestureConsumed = true;
        mOverviewOpened = true;
        mOverviewPointerId = event.getPointerId(0);
        performHapticFeedback(OVERVIEW_GESTURE_FEEDBACK);
        listener.onOverviewRequested();
        return true;
    }

    private void handleConsumedGesture(int action, MotionEvent event) {
        if (action == MotionEvent.ACTION_MOVE) {
            forwardOverviewPointIfTracked(event, false);
        } else if (action == MotionEvent.ACTION_UP) {
            // The finger never left the screen: let the controller select whatever card is under
            // it now. The card itself never received ACTION_DOWN, so its own click handler
            // cannot do this.
            forwardOverviewPointIfTracked(event, true);
            resetOverviewGesture();
        } else if (action == MotionEvent.ACTION_CANCEL) {
            if (mOverviewOpened && mListener != null) {
                mListener.onOverviewGestureCancelled();
            }
            resetOverviewGesture();
        }
    }

    private void forwardOverviewPointIfTracked(MotionEvent event, boolean released) {
        final Listener listener = mListener;
        if (mOverviewOpened && listener != null && event.getPointerCount() == 1
                && event.getPointerId(0) == mOverviewPointerId) {
            notifyOverviewPoint(listener, event, released);
        }
    }

    /**
     * Forward the gesture point to the listener in window coordinates.
     *
     * <p>The overview hit-tests cards with {@link android.view.View#getGlobalVisibleRect}, which
     * reports the root view's coordinate space. {@link MotionEvent#getRawX()} reports the device
     * display's space instead, so the two only agree while the window fills the screen. A bubble
     * or any other floating window is offset on the display, and passing raw coordinates made the
     * overview select a card away from the finger. The event's local coordinates plus this view's
     * position in the window stay in the hit-test's space in every window mode.</p>
     */
    private void notifyOverviewPoint(@NonNull Listener listener, @NonNull MotionEvent event,
                                     boolean released) {
        final int[] location = mLocationInWindow;
        getLocationInWindow(location);
        final float windowX = location[0] + event.getX();
        final float windowY = location[1] + event.getY();
        if (released) {
            listener.onOverviewGestureReleased(windowX, windowY);
        } else {
            listener.onOverviewGestureHover(windowX, windowY);
        }
    }


    private void resetOverviewGesture() {
        mOverviewOpened = false;
        mGestureConsumed = false;
        mTracking = false;
        mOverviewPointerId = -1;
    }

    @Override
    protected void onDetachedFromWindow() {
        resetOverviewGesture();
        endInteraction();
        super.onDetachedFromWindow();
    }
}
