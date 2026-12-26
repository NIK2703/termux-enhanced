package com.termux.app.terminal.overview;

import android.graphics.Rect;
import android.view.View;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.app.terminal.overview.preview.TerminalFrameSource;

/**
 * Geometry helpers shared by the opening/closing ghost layer.
 *
 * <p>These methods only read or write view bounds and layout params; the transition state
 * machine stays in {@link SessionOverviewController}. Keeping them here makes the per-frame
 * geometry testable by inspection and stops the controller from carrying another leaf concern.</p>
 */
public final class OverviewGhostGeometry {

    private OverviewGhostGeometry() {
    }

    public static Rect windowRectOf(@NonNull View view) {
        final int[] location = new int[2];
        view.getLocationInWindow(location);
        return new Rect(location[0], location[1],
                location[0] + view.getWidth(), location[1] + view.getHeight());
    }

    @NonNull
    public static Rect windowRectOf(@NonNull View view, @NonNull Rect localBounds) {
        final int[] location = new int[2];
        view.getLocationInWindow(location);
        return new Rect(location[0] + localBounds.left, location[1] + localBounds.top,
                location[0] + localBounds.right, location[1] + localBounds.bottom);
    }

    /** Window bounds of a view written into {@code out}; {@code location} is reused. */
    public static void windowRectOf(@NonNull View view, @NonNull int[] location,
                             @NonNull Rect out) {
        view.getLocationInWindow(location);
        out.set(location[0], location[1],
                location[0] + view.getWidth(), location[1] + view.getHeight());
    }

    /** Window bounds of a local rectangle written into {@code out}; {@code location} is reused. */
    public static void windowRectOf(@NonNull View view, @NonNull Rect localBounds,
                             @NonNull int[] location, @NonNull Rect out) {
        view.getLocationInWindow(location);
        out.set(location[0] + localBounds.left, location[1] + localBounds.top,
                location[0] + localBounds.right, location[1] + localBounds.bottom);
    }

    @NonNull
    public static Rect offsetRect(@NonNull Rect source, @NonNull int[] origin) {
        return new Rect(source.left - origin[0], source.top - origin[1],
                source.right - origin[0], source.bottom - origin[1]);
    }

    /** Rebased copy of {@code source} written into {@code out}, for per-frame callers. */
    public static void offsetRect(@NonNull Rect source, @NonNull int[] origin,
                           @NonNull Rect out) {
        out.set(source.left - origin[0], source.top - origin[1],
                source.right - origin[0], source.bottom - origin[1]);
    }

    @NonNull
    public static FrameLayout.LayoutParams frameParams(@NonNull Rect rect) {
        final FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                Math.max(0, rect.width()), Math.max(0, rect.height()));
        params.leftMargin = rect.left;
        params.topMargin = rect.top;
        return params;
    }

    /**
     * Reuse one LayoutParams object per view; a frame never allocates a new one.
     *
     * <p>Once the ghost is attached and laid out, the new rect is applied directly as the view's
     * frame instead of going through {@link View#setLayoutParams}. Calling that every animation
     * frame raises {@code requestLayout()} and makes the whole decor hierarchy measure and lay out
     * again, including the text views that do not move. The layout params are still updated in
     * place, so any later traversal (for example a size or style hand-off) lays the ghost out at
     * the same rect.</p>
     */
    public static void layoutGhost(@NonNull View ghost, @NonNull Rect rect,
                            @NonNull FrameLayout.LayoutParams params) {
        final int width = Math.max(0, rect.width());
        final int height = Math.max(0, rect.height());
        final boolean paramsAttached = ghost.getLayoutParams() == params;
        final boolean unchanged = paramsAttached
                && params.width == width && params.height == height
                && params.leftMargin == rect.left && params.topMargin == rect.top;
        if (unchanged) {
            return;
        }
        params.width = width;
        params.height = height;
        params.leftMargin = rect.left;
        params.topMargin = rect.top;
        if (!paramsAttached) {
            ghost.setLayoutParams(params);
            return;
        }
        if (ghost.isLayoutRequested() || !ghost.isLaidOut()) {
            // A pending traversal will apply the mutated params itself.
            return;
        }
        final int oldWidth = ghost.getWidth();
        final int oldHeight = ghost.getHeight();
        ghost.layout(rect.left, rect.top, rect.left + width, rect.top + height);
        if (oldWidth != width || oldHeight != height) {
            ghost.invalidateOutline();
        }
    }

    /** Write the interpolated rect into {@code out} so the animator allocates nothing per frame. */
    public static void lerpRect(@NonNull Rect out, @NonNull Rect start,
                         @NonNull Rect end, float progress) {
        out.set(
                SessionOverviewTransitionMath.lerp(start.left, end.left, progress),
                SessionOverviewTransitionMath.lerp(start.top, end.top, progress),
                SessionOverviewTransitionMath.lerp(start.right, end.right, progress),
                SessionOverviewTransitionMath.lerp(start.bottom, end.bottom, progress));
    }

    /**
     * Height the width-scaled source actually covers in {@code viewHeight}.
     *
     * <p>The card aspect is the terminal aspect rounded to integers, so this differs from the
     * view height by at most a pixel. Clipping the flight rect to this height removes the empty
     * bottom strip instead of painting a second translucent layer under it.</p>
     */
    public static float paintedTerminalHeight(int viewWidth, int viewHeight,
                                       @Nullable TerminalFrameSource frame) {
        if (frame == null || frame.getWidth() <= 0 || viewWidth <= 0) {
            return viewHeight;
        }
        // Fill mode covers the whole view height on both axes; width-fit mode covers only the
        // height implied by the source aspect.
        if (frame.isStretchToFill()) {
            return viewHeight;
        }
        return Math.min(viewHeight,
                frame.getHeight() * ((float) viewWidth / frame.getWidth()));
    }

    /** Shorten a flight rect to the live source's last fully covered pixel row. */
    public static void clipFlightRectToSource(@NonNull Rect rect,
                                       @Nullable TerminalFrameSource frame) {
        final float painted = paintedTerminalHeight(rect.width(), rect.height(), frame);
        final int usable = Math.max(1, (int) Math.floor(painted));
        if (usable < rect.height()) {
            rect.bottom = rect.top + usable;
        }
    }

    /**
     * Move and resize a tab ghost's pill along the source-to-target line.
     *
     * <p>The pill's width changes through its layout params so the background, stroke and
     * elevation outline are redrawn at the true length instead of being stretched. The title is
     * pinned to its phase layout size by the caller, so it is never re-measured or re-truncated
     * per frame; the close cross is a child that follows the pill's right edge. Translation is
     * used for sub-pixel movement along the line.</p>
     *
     * <p>{@code layout} is the rect the view is currently laid out at. Its left/top stay fixed
     * for the phase, and only the width is updated per frame.</p>
     */
    public static void resizeTabGhostAlongPath(@NonNull SessionOverviewTabGhostView view,
                                               @NonNull Rect layout,
                                               @NonNull Rect source,
                                               @NonNull Rect target,
                                               float fraction) {
        final float f = SessionOverviewTransitionMath.clamp01(fraction);
        final float width = SessionOverviewTransitionMath.lerp(
                (float) source.width(), (float) target.width(), f);
        view.setFlightWidth(Math.round(width));
        final boolean rtl = view.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        final float sourceStart = rtl ? source.right : source.left;
        final float targetStart = rtl ? target.right : target.left;
        final float start = SessionOverviewTransitionMath.lerp(sourceStart, targetStart, f);
        final float centerY = SessionOverviewTransitionMath.lerp(
                (float) source.centerY(), (float) target.centerY(), f);
        // Use the current width for the RTL end edge because the view's right edge moves with
        // each width change; the LTR start edge is its fixed left margin.
        final float layoutStart = rtl ? layout.left + width : layout.left;
        view.setTranslationX(start - layoutStart);
        view.setTranslationY(centerY - layout.centerY());
    }

    /**
     * Keep a resting card attached to its flying tab. The card is shifted by the same path
     * delta that moves the tab's start edge and vertical centre, so its thumbnail travels with
     * the tab for the whole flight.
     *
     * <p>{@code anchorTab} is the tab's resting rect in content coordinates; the card is
     * translated relative to that rect. The source rect may include a temporary translation the
     * card already carried (for example the add-reflow hold); subtracting the resting anchor
     * preserves that offset on the first frame instead of collapsing it to zero. All rects are
     * captured once, so re-reading the card's current translation never feeds back into the
     * path. Terminals that own the terminal frame (the active card on opening, the selected card
     * on closing) are deliberately not moved by this helper.</p>
     */
    public static void moveCardWithTab(@NonNull View cardRoot, @NonNull Rect anchorTab,
                                @NonNull Rect sourceTab, @NonNull Rect targetTab,
                                float fraction) {
        final float f = SessionOverviewTransitionMath.clamp01(fraction);
        final boolean rtl = cardRoot.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        final float sourceStart = rtl ? sourceTab.right : sourceTab.left;
        final float targetStart = rtl ? targetTab.right : targetTab.left;
        final float anchorStart = rtl ? anchorTab.right : anchorTab.left;
        cardRoot.setTranslationX(SessionOverviewTransitionMath.cardCompanionTranslation(
                anchorStart, sourceStart, targetStart, f));
        cardRoot.setTranslationY(SessionOverviewTransitionMath.cardCompanionTranslation(
                anchorTab.centerY(), sourceTab.centerY(), targetTab.centerY(), f));
    }

    /**
     * Put a flying tab at the right height in the ghost layer.
     *
     * <p>While the tab and its card thumbnail are both visible they belong to the grid and pass
     * under the shrinking or expanding terminal window. A tab moving alone — before its
     * thumbnail has started to fade in or after it has faded out — stays above the terminal, as
     * it did before. The terminal frame has zero Z and the ghosts are appended after it, so
     * the paired tab needs a negative Z to actually be drawn below it.</p>
     *
     * <p>The close cross is a child of the tab root now, so it inherits this translation and
     * cannot be sorted behind the tab's own elevated background.</p>
     */
    public static void applyTabGhostZ(@NonNull View tabGhost,
                               boolean thumbnailVisible, float terminalElevation) {
        final float z = SessionOverviewTransitionMath.tabGhostZ(
                thumbnailVisible, terminalElevation);
        // Z only changes at the thumbnail/endpoint hand-offs; avoid touching the render node
        // on every frame when it is unchanged.
        if (tabGhost.getTranslationZ() != z) {
            tabGhost.setTranslationZ(z);
        }
    }

}
