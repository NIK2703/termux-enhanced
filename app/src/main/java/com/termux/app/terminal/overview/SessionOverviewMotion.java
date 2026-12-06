package com.termux.app.terminal.overview;

import android.view.animation.DecelerateInterpolator;
import android.view.animation.PathInterpolator;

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

    private SessionOverviewMotion() {}
}
