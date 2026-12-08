package com.termux.app.terminal.overview.flight;

import android.content.Context;
import android.content.res.Resources;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageButton;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.app.terminal.shared.FloatingShadow;
import com.termux.app.terminal.overview.OverviewAddTabGhostView;
import com.termux.app.terminal.overview.OverviewGhostStyle;
import com.termux.app.terminal.overview.SessionOverviewTransitionMath;
import com.termux.app.terminal.overview.SessionOverviewCardView;

import java.util.List;
import com.termux.app.terminal.session.TermuxTerminalSessionActivityClient;

/**
 * State machine for a release over the overview "+" that creates a new terminal.
 *
 * <p>The real button is captured and replaced by an exact source ghost before the session is
 * created. The new card stays hidden until it is laid out; the controller then hands the source
 * to the normal closing expansion. The ghost and timeout are owned here so an aborted request
 * cannot leave the button hidden or the grid offset.</p>
 */
public final class OverviewTerminalAddFlightController {

    public interface Host {
        boolean isShowing();

        boolean isAtSessionLimit();

        boolean isAddButtonHoverTarget();

        void resetAddButtonHover();

        @Nullable
        ImageButton addButton();

        @Nullable
        FrameLayout overlay();

        @Nullable
        int[] contentOrigin(@NonNull int[] out);

        @NonNull
        Resources resources();

        boolean isCachedSchemeLight();

        int floatingButtonFill();

        int floatingButtonStroke();

        @NonNull
        Context context();

        @Nullable
        TermuxTerminalSessionActivityClient client();

        int sessionCount();

        @NonNull
        List<SessionOverviewCardView.Card> cards();

        void finishCardAppearance(@NonNull SessionOverviewCardView.Card card);

        void applyOverviewBackgroundAfterReveal();

        void scheduleAllPreviews();

        void showAddButton();

        void hideAddButton();

        void cancelHideAddButton();

        void resetAddButton();

        void releaseGridHold(boolean settle);

        boolean isClosingTransitionActive();
    }

    private static final long TIMEOUT_MS = 500L;

    private final Host mHost;
    private final OverviewAddTabFlightController mAddTabFlight;
    private final Runnable mTimeout = this::cancelAfterTimeout;
    private final RectF mSourceVisual = new RectF();
    private final int[] mSourceLocation = new int[2];
    private final int[] mScratchOrigin = new int[2];

    @Nullable private TerminalAddFlight mFlight;

    public OverviewTerminalAddFlightController(@NonNull Host host,
                                        @NonNull OverviewAddTabFlightController addTabFlight) {
        mHost = host;
        mAddTabFlight = addTabFlight;
    }

    /** True while the source ghost is waiting for the new card or the closing hand-off. */
    public boolean isActive() {
        return mFlight != null;
    }

    /** True before the closing expansion has taken ownership of the source ghost. */
    public boolean isPending() {
        return mFlight != null && !mFlight.handedOff;
    }

    public void setCard(@NonNull SessionOverviewCardView.Card card) {
        if (mFlight != null) {
            mFlight.card = card;
        }
    }

    @Nullable
    public Source source() {
        return mFlight != null ? mFlight.source : null;
    }

    @Nullable
    public OverviewAddTabGhostView overlayGhost() {
        return mFlight != null ? mFlight.overlayGhost : null;
    }

    public void setHandedOff(boolean handedOff) {
        if (mFlight != null) {
            mFlight.handedOff = handedOff;
        }
    }

    public void postTimeout() {
        final View overlay = mHost.overlay();
        if (overlay == null) {
            cancel(true, true);
            return;
        }
        removeTimeout();
        overlay.postDelayed(mTimeout, TIMEOUT_MS);
    }

    public void removeTimeout() {
        final View overlay = mHost.overlay();
        if (overlay != null) {
            overlay.removeCallbacks(mTimeout);
        }
    }

    /** The closing expansion has taken the source ghost; drop the pending-flight bookkeeping. */
    public void releaseForClosing() {
        removeTimeout();
        mFlight = null;
    }

    /**
     * Create a session from a release over the add button and install the exact source ghost.
     * The new card stays hidden until the controller hands it to the closing expansion.
     */
    public void begin() {
        if (!startSourceFlight()) {
            mHost.resetAddButtonHover();
        }
    }

    private boolean startSourceFlight() {
        if (!canStartSourceFlight()) {
            return false;
        }
        final TermuxTerminalSessionActivityClient client = mHost.client();
        final Source source = captureSource();
        if (source == null) {
            return false;
        }
        final OverviewAddTabGhostView ghost = installSourceGhost(source);
        if (ghost == null) {
            return false;
        }
        mFlight = new TerminalAddFlight(source, ghost, mHost.sessionCount());

        // The real button is now owned by the flight. Reset its transform first so a fallback
        // restore never leaves it mid-hover, then keep it measured but invisible.
        mHost.resetAddButtonHover();
        final ImageButton addButton = mHost.addButton();
        if (addButton != null) {
            addButton.setEnabled(false);
            addButton.setVisibility(View.INVISIBLE);
        }
        try {
            client.addNewSession(false, null);
        } catch (RuntimeException ignored) {
            cancel(true, true);
            return true;
        }
        finishRequest();
        return true;
    }

    /** Called after the synchronous session-creation call. */
    public void finishRequest() {
        final TerminalAddFlight flight = mFlight;
        if (flight == null || flight.handedOff) {
            return;
        }
        if (mAddTabFlight.card() != null) {
            postTimeout();
            return;
        }
        if (mHost.sessionCount() > flight.sessionCountBefore) {
            // The callback has not appended the card yet; wait for onSessionsChanged().
            postTimeout();
            return;
        }
        cancel(true, true);
    }

    /**
     * Drop the source flight and, unless the closing expansion now owns the button, restore it.
     *
     * @param restoreButton false when the window is stopping or the closing expansion is finishing
     * @param animateRestore true for the normal grow-in, false for a stable button under a morph
     */
    public void cancel(boolean restoreButton, boolean animateRestore) {
        removeTimeout();
        final TerminalAddFlight flight = mFlight;
        mFlight = null;
        releaseFlight(flight);
        // The closing transition owns the held grid once it starts; its cleanup resets the
        // cards. Before that point an aborted flight must put the survivors back into the
        // post-add layout, otherwise the grid would stay offset and the next touch would use
        // stale visual positions.
        if (!mHost.isClosingTransitionActive()) {
            mHost.releaseGridHold(animateRestore && mHost.isShowing());
        }
        restoreAddButton(restoreButton, animateRestore);
    }

    private boolean canStartSourceFlight() {
        return mHost.isAddButtonHoverTarget() && !mHost.isAtSessionLimit()
                && !isActive() && !mAddTabFlight.isActive() && mHost.client() != null;
    }

    private void releaseFlight(@Nullable TerminalAddFlight flight) {
        if (flight == null) {
            return;
        }
        if (flight.overlayGhost.getParent() instanceof ViewGroup) {
            ((ViewGroup) flight.overlayGhost.getParent()).removeView(flight.overlayGhost);
        }
        if (flight.card != null && mHost.cards().contains(flight.card)) {
            mHost.finishCardAppearance(flight.card);
            flight.card.views.root.setEnabled(true);
            flight.card.views.root.setTranslationX(0f);
            flight.card.views.root.setTranslationY(0f);
        }
        mAddTabFlight.releaseCard(flight.card);
        mHost.applyOverviewBackgroundAfterReveal();
        mHost.scheduleAllPreviews();
    }

    private void restoreAddButton(boolean restoreButton, boolean animateRestore) {
        final ImageButton addButton = mHost.addButton();
        if (!restoreButton || !mHost.isShowing() || addButton == null) {
            return;
        }
        if (mHost.isAtSessionLimit()) {
            mHost.resetAddButtonHover();
            mHost.hideAddButton();
            return;
        }
        if (!animateRestore) {
            mHost.cancelHideAddButton();
            mHost.resetAddButtonHover();
            addButton.setVisibility(View.VISIBLE);
            addButton.setEnabled(true);
            mHost.resetAddButton();
            return;
        }
        mHost.resetAddButtonHover();
        mHost.showAddButton();
    }

    /** Capture the real button's visual state, including a hover that has not finished yet. */
    @Nullable
    private Source captureSource() {
        final ImageButton addButton = mHost.addButton();
        if (addButton == null) {
            return null;
        }
        final int[] origin = mHost.contentOrigin(mScratchOrigin);
        if (origin == null) {
            return null;
        }
        addButton.getLocationInWindow(mSourceLocation);
        final float scaleX = addButton.getScaleX();
        final float scaleY = addButton.getScaleY();
        final float[] sourceBounds = new float[4];
        SessionOverviewAddButtonTerminalMath.visualRect(sourceBounds,
                mSourceLocation[0] - origin[0],
                mSourceLocation[1] - origin[1],
                addButton.getWidth(), addButton.getHeight(),
                addButton.getPivotX(), addButton.getPivotY(), scaleX, scaleY);
        mSourceVisual.set(sourceBounds[0], sourceBounds[1], sourceBounds[2], sourceBounds[3]);
        if (mSourceVisual.isEmpty()) {
            return null;
        }

        final Resources res = mHost.resources();
        final float scale = (Math.abs(scaleX) + Math.abs(scaleY)) / 2f;
        final float strokeWidth = Math.max(0f,
                res.getDimension(R.dimen.terminal_text_input_stroke) * scale);
        final int padding = addButton.getPaddingLeft() + addButton.getPaddingRight();
        final float iconSize = SessionOverviewAddButtonTerminalMath.scaledContentSize(
                addButton.getWidth(), addButton.getHeight(), padding, scale);
        final Drawable plus = OverviewGhostStyle.cloneDrawable(addButton.getDrawable(), addButton.getImageTintList());
        if (plus != null) {
            plus.setColorFilter(addButton.getColorFilter());
        }

        final int elevation = Math.max(0, Math.round(addButton.getZ()));
        final int fallbackElevation = FloatingShadow.elevationPx(res);
        final int shadowColor;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            final int ambient = addButton.getOutlineAmbientShadowColor();
            shadowColor = Color.alpha(ambient) > 0 ? ambient
                    : FloatingShadow.overviewCardShadowColor(
                            res, mHost.isCachedSchemeLight());
        } else {
            shadowColor = FloatingShadow.color(res, mHost.isCachedSchemeLight(),
                    R.fraction.floating_shadow_alpha);
        }
        final Rect visual = new Rect(
                Math.round(mSourceVisual.left),
                Math.round(mSourceVisual.top),
                Math.round(mSourceVisual.right),
                Math.round(mSourceVisual.bottom));
        if (visual.isEmpty()) {
            return null;
        }
        return new Source(visual, scaleX, scaleY,
                addButton.getAlpha(), addButton.getImageAlpha() / 255f,
                SessionOverviewTransitionMath.sourceRadius(
                        visual.width(), visual.height()),
                strokeWidth,
                mHost.floatingButtonFill(), mHost.floatingButtonStroke(),
                plus, iconSize,
                elevation > 0 ? elevation : fallbackElevation, shadowColor);
    }

    /** Install a full-overlay copy of the real button above the terminal ghost. */
    @Nullable
    private OverviewAddTabGhostView installSourceGhost(@NonNull Source source) {
        final FrameLayout overlay = mHost.overlay();
        if (overlay == null) {
            return null;
        }
        final OverviewAddTabGhostView ghost = new OverviewAddTabGhostView(mHost.context());
        ghost.setStroke(source.strokeWidth, source.strokeColor);
        ghost.setFlightShadow(source.elevationPx, source.shadowColor);
        ghost.setPlusIcon(source.plusIcon, source.plusIconSize);
        ghost.setFlightFrame(source.visualRect.left, source.visualRect.top,
                source.visualRect.right, source.visualRect.bottom,
                source.radius, source.fillColor, source.imageAlpha, 0f);
        ghost.setAlpha(source.buttonAlpha);
        overlay.addView(ghost, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        ghost.bringToFront();
        return ghost;
    }

    private void cancelAfterTimeout() {
        final TerminalAddFlight flight = mFlight;
        if (flight == null || flight.handedOff) {
            return;
        }
        cancel(true, true);
    }

    /** Visual state captured from the overview "+" button at release. */
    public static final class Source {
        public final Rect visualRect;
        public final float scaleX;
        public final float scaleY;
        public final float buttonAlpha;
        public final float imageAlpha;
        public final float radius;
        public final float strokeWidth;
        public final int fillColor;
        public final int strokeColor;
        @Nullable public final Drawable plusIcon;
        public final float plusIconSize;
        public final int elevationPx;
        public final int shadowColor;

        Source(@NonNull Rect visualRect, float scaleX, float scaleY,
               float buttonAlpha, float imageAlpha, float radius,
               float strokeWidth, int fillColor, int strokeColor,
               @Nullable Drawable plusIcon, float plusIconSize,
               int elevationPx, int shadowColor) {
            this.visualRect = new Rect(visualRect);
            this.scaleX = scaleX;
            this.scaleY = scaleY;
            this.buttonAlpha = buttonAlpha;
            this.imageAlpha = imageAlpha;
            this.radius = radius;
            this.strokeWidth = strokeWidth;
            this.fillColor = fillColor;
            this.strokeColor = strokeColor;
            this.plusIcon = plusIcon;
            this.plusIconSize = plusIconSize;
            this.elevationPx = elevationPx;
            this.shadowColor = shadowColor;
        }
    }

    /** Source ghost and the pending new card between release and the closing hand-off. */
    private static final class TerminalAddFlight {
        final Source source;
        final OverviewAddTabGhostView overlayGhost;
        final int sessionCountBefore;
        @Nullable SessionOverviewCardView.Card card;
        boolean handedOff;

        TerminalAddFlight(@NonNull Source source,
                          @NonNull OverviewAddTabGhostView overlayGhost,
                          int sessionCountBefore) {
            this.source = source;
            this.overlayGhost = overlayGhost;
            this.sessionCountBefore = sessionCountBefore;
        }
    }
}
