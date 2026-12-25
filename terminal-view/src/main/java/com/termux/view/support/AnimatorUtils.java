package com.termux.view.support;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Animator teardown shared by the terminal views and app-side motion controllers.
 */
public final class AnimatorUtils {

    /**
     * Detach listeners and cancel an animator so its callbacks cannot fire during teardown.
     * Listeners are removed first because {@link Animator#cancel()} also delivers
     * {@code onAnimationEnd}.
     */
    public static void cancel(@Nullable Animator animator) {
        if (animator == null) {
            return;
        }
        if (animator instanceof ValueAnimator) {
            ((ValueAnimator) animator).removeAllUpdateListeners();
        }
        animator.removeAllListeners();
        animator.cancel();
    }

    /** Called with the animator that finished or was cancelled. */
    @FunctionalInterface
    public interface EndAction {
        void onAnimationEnd(@NonNull Animator animation);
    }

    /** Attach end-only callback for callers that do not inspect the animator. */
    public static void onEnd(@NonNull Animator animator, @NonNull Runnable action) {
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                action.run();
            }
        });
    }

    /** Attach end-only callback for callers that guard against a replaced animator. */
    public static void onEnd(@NonNull Animator animator, @NonNull EndAction action) {
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                action.onAnimationEnd(animation);
            }
        });
    }

    private AnimatorUtils() {}
}
