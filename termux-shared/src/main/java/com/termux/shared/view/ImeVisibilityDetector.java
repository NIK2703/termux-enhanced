package com.termux.shared.view;

import android.app.Activity;
import android.graphics.Rect;
import android.os.Build;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;

import androidx.annotation.NonNull;

/**
 * Detects IME (soft keyboard) visibility changes using
 * {@link View#getWindowVisibleDisplayFrame(Rect)} — a method that works on
 * API 21–34 regardless of {@code SOFT_INPUT_ADJUST_RESIZE}, {@code WindowInsets},
 * or the activity's configuration (unlike {@code WindowInsetsCompat.Type.ime()}
 * which requires {@code ADJUST_RESIZE} on API < 30).
 *
 * <p>The detector registers a {@link ViewTreeObserver.OnGlobalLayoutListener}
 * on the decor view and compares the visible display frame height against the
 * total window height. The navigation-bar area is subtracted from that gap on
 * API 23+ so a gesture/3-button bar is never mistaken for a keyboard. If the
 * remaining bottom-edge shrinkage exceeds a 15% threshold, the IME is
 * considered visible.
 */
public final class ImeVisibilityDetector {

    public interface Listener {
        /**
         * Called when the computed IME visibility or height changes.
         *
         * @param visible     {@code true} if the IME is now considered visible.
         * @param imeHeightPx The estimated IME height in pixels (0 when hidden).
         */
        void onImeVisibilityChanged(boolean visible, int imeHeightPx);
    }

    private static final float KEYBOARD_THRESHOLD_FRACTION = 0.15f;

    private final View mDecorView;
    private final Listener mListener;
    private final Rect mVisibleFrame = new Rect();

    private boolean mLastVisible = false;
    private int mLastHeightPx = 0;
    private boolean mAttached = false;

    private final ViewTreeObserver.OnGlobalLayoutListener mLayoutListener =
            this::onGlobalLayout;

    /**
     * @param activity The activity whose decor view to observe.
     * @param listener Callback for IME visibility changes.
     */
    public ImeVisibilityDetector(@NonNull Activity activity, @NonNull Listener listener) {
        mDecorView = activity.getWindow().getDecorView();
        mListener = listener;
    }

    /** Start listening. Idempotent. */
    public void attach() {
        if (mAttached) {
            return;
        }
        mDecorView.getViewTreeObserver().addOnGlobalLayoutListener(mLayoutListener);
        mAttached = true;
        // Seed the initial state so the first real change fires a callback.
        int h = computeKeyboardHeight();
        mLastVisible = h > 0;
        mLastHeightPx = h;
    }

    /** Stop listening. Idempotent. Call from onDestroy(). */
    public void detach() {
        if (!mAttached) {
            return;
        }
        mDecorView.getViewTreeObserver().removeOnGlobalLayoutListener(mLayoutListener);
        mAttached = false;
    }

    /** Force a one-shot refresh. Useful after activity recreate. */
    public void refresh() {
        int h = computeKeyboardHeight();
        boolean v = h > 0;
        if (v != mLastVisible || h != mLastHeightPx) {
            publishState(v, h);
        }
    }

    /** @return The last computed IME visibility (no re-calculation). */
    public boolean isImeVisible() {
        return mLastVisible;
    }

    /**
     * Whether {@code WindowInsetsCompat.Type.ime()} is reliable on the given API level.
     *
     * <p>Before API 23 androidx cannot read the root stable insets, so the compatibility
     * implementation treats the navigation-bar inset as an IME inset. Callers must not use the
     * insets-based IME signal below API 23 and should use this detector instead.</p>
     */
    public static boolean areInsetsImeReliable(int sdkInt) {
        return sdkInt >= Build.VERSION_CODES.M;
    }

    // ---- internal ----

    private void onGlobalLayout() {
        int heightPx = computeKeyboardHeight();
        boolean visible = heightPx > 0;

        if (visible != mLastVisible
                || visible && Math.abs(heightPx - mLastHeightPx) > 40) {
            publishState(visible, heightPx);
        }
    }

    private void publishState(boolean visible, int heightPx) {
        mLastVisible = visible;
        mLastHeightPx = heightPx;
        mListener.onImeVisibilityChanged(visible, heightPx);
    }

    private int computeKeyboardHeight() {
        final int decorHeight = mDecorView.getHeight();
        if (decorHeight <= 0) {
            // Not laid out yet: a missing frame must read as hidden, not as a full-height gap.
            return 0;
        }
        mDecorView.getWindowVisibleDisplayFrame(mVisibleFrame);
        if (mVisibleFrame.bottom <= 0 || mVisibleFrame.width() <= 0
                || mVisibleFrame.height() <= 0) {
            return 0;
        }
        return computeKeyboardHeight(decorHeight, mVisibleFrame.bottom,
                getStableBottomInset());
    }

    /**
     * Net IME height from the window/visible-frame geometry. Package-visible so the threshold
     * arithmetic can be unit tested without an Android view tree.
     */
    static int computeKeyboardHeight(int decorHeight, int visibleBottom, int stableBottomInset) {
        if (decorHeight <= 0 || visibleBottom <= 0) {
            return 0;
        }
        // The visible frame ends above the navigation bar even when no keyboard is shown, and
        // this window draws edge-to-edge. Subtract the stable bar inset to get only the IME.
        int keyboardHeight = decorHeight - visibleBottom - Math.max(0, stableBottomInset);
        if (keyboardHeight > decorHeight * KEYBOARD_THRESHOLD_FRACTION) {
            return keyboardHeight;
        }
        return 0;
    }

    private int getStableBottomInset() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return 0;
        }
        WindowInsets insets = mDecorView.getRootWindowInsets();
        return insets != null ? insets.getStableInsetBottom() : 0;
    }
}
