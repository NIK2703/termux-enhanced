package com.termux.app.terminal.overview;

import android.animation.ValueAnimator;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.PathInterpolator;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import com.termux.view.support.AnimatorUtils;

import java.util.function.Consumer;

/**
 * Stateless easing curves shared by the overview's animations.
 *
 * <p>Every curve here is immutable after construction, so one instance can serve any number of
 * animators. Keeping them in one place stops the same {@link PathInterpolator} control points from
 * being re-declared in the controller, the layout transition, the scroll view and the appearance
 * animation.</p>
 */
public final class SessionOverviewMotion {

    /** Standard ease-in-out: flights and the X-button close. */
    public static final PathInterpolator EASE_IN_OUT =
            new PathInterpolator(0.4f, 0f, 0.2f, 1f);

    /** Time reverse of {@link #EASE_IN_OUT}: a view appearing where another one closed. */
    public static final PathInterpolator EASE_IN_OUT_REVERSE =
            new PathInterpolator(0.8f, 0f, 0.6f, 1f);

    /** Decelerating curve for scroll offsets and the layout transition. */
    public static final PathInterpolator SCROLL =
            new PathInterpolator(0f, 0f, 0.2f, 1f);

    /** Default deceleration for short scale and fade motions. */
    public static final DecelerateInterpolator DECELERATE = new DecelerateInterpolator();

    /** Build a standard 0..1 ease-in-out progress animator without starting it. */
    @NonNull
    public static ValueAnimator newProgressAnimator(long durationMs) {
        final ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(durationMs);
        animator.setInterpolator(EASE_IN_OUT);
        return animator;
    }

    /** Attach only an end callback, leaving any other listeners on the animator in place. */
    public static void onEnd(@NonNull ValueAnimator animator, @NonNull Runnable onEnd) {
        AnimatorUtils.onEnd(animator, onEnd);
    }

    /** Attach the progress update listener and end callback to a progress animator. */
    public static void bindProgressAnimator(@NonNull ValueAnimator animator,
                                            @NonNull ValueAnimator.AnimatorUpdateListener updateListener,
                                            @NonNull Runnable onEnd) {
        animator.addUpdateListener(updateListener);
        onEnd(animator, onEnd);
    }

    /** Build a standard progress animator with its update and end callbacks already attached. */
    @NonNull
    public static ValueAnimator newBoundProgressAnimator(long durationMs,
                                                         @NonNull ValueAnimator.AnimatorUpdateListener updateListener,
                                                         @NonNull Consumer<ValueAnimator> onEnd) {
        final ValueAnimator animator = newProgressAnimator(durationMs);
        animator.addUpdateListener(updateListener);
        onEnd(animator, () -> onEnd.accept(animator));
        return animator;
    }

    /** Detach and cancel an animator so its listeners cannot fire while a new motion takes over. */
    public static void cancel(@Nullable ValueAnimator animator) {
        AnimatorUtils.cancel(animator);
    }

    private SessionOverviewMotion() {}
}
