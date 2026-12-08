package com.termux.app.terminal.overview;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.RelativeLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.app.TermuxActivityUtils;
import com.termux.app.TermuxAppConstants;
import com.termux.terminal.TerminalSession;

/**
 * The pencil-to-plus flight the overview plays when it takes over the floating toggle, and the
 * plus-to-pencil flight it plays on the way back.
 *
 * <p>The morph owns the real add button and a short-lived transparent ghost above it. The
 * activity exposes the geometry and floating-toggle helpers through {@link OverviewHost}.</p>
 */
public final class OverviewAddButtonMorphController {

    private final OverviewHost mHost;
    @Nullable
    private final ImageButton mAddButton;

    private boolean mPending;
    private boolean mReturning;
    private int mStartX;
    private int mStartY;
    @Nullable
    private Drawable mIcon;
    @Nullable
    private ImageView mGhost;
    @Nullable
    private ValueAnimator mAnimator;

    public OverviewAddButtonMorphController(@NonNull OverviewHost host,
                                            @Nullable ImageButton addButton) {
        mHost = host;
        mAddButton = addButton;
    }

    /**
     * Pin the overview add button to the bottom-right corner of the content area. It is NOT the
     * pencil's rest position: the pencil can be shifted left by the terminal scrollbar, while this
     * button keeps its symmetric small corner inset. The opening morph therefore flies from the
     * pencil into that fixed corner.
     */
    public void prepareForOverview() {
        if (mAddButton == null) {
            return;
        }
        final ViewGroup.LayoutParams rawParams = mAddButton.getLayoutParams();
        if (!(rawParams instanceof RelativeLayout.LayoutParams)) {
            return;
        }
        final RelativeLayout.LayoutParams params = (RelativeLayout.LayoutParams) rawParams;
        params.removeRule(RelativeLayout.ABOVE);
        params.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM);
        mAddButton.setLayoutParams(params);
    }

    /**
     * Capture the floating pencil before the overview hides it. Called while the input panel
     * button is still on screen; the actual move starts only after the add button has its final
     * layout. A hidden toggle button or an already-hidden pencil leaves the add button in its
     * normal state.
     */
    public void prepare() {
        cancel();

        final ImageButton toggle = mHost.getFloatingButton();
        if (toggle == null || !mHost.isTextInputToggleButtonEnabled()
                || toggle.getVisibility() != View.VISIBLE || !toggle.isShown()) {
            return;
        }

        final int[] location = new int[2];
        toggle.getLocationInWindow(location);
        mStartX = location[0];
        mStartY = location[1];
        mIcon = toggle.getDrawable();
        mPending = true;

        // The morph, not the normal 50 ms fade, owns the pencil from here. Keep it at full
        // opacity until the add button has been laid out, then hide it in the same frame that
        // places the moving add button over its position.
        toggle.animate().cancel();
        toggle.setAlpha(1f);

        if (mAddButton != null) {
            // Keep the add button laid out but invisible, and untouchable, until the morph can
            // start from the captured pencil position. Disabled also keeps the swipe listener
            // from seeing a touch-down and leaving the button selected.
            mAddButton.setAlpha(0f);
            mAddButton.setImageAlpha(0);
            mAddButton.setEnabled(false);
            mAddButton.setPressed(false);
            mAddButton.setSelected(false);
            mAddButton.setTranslationX(getAddButtonRestTranslationX());
            mAddButton.setTranslationY(0f);
        }
    }

    /**
     * Start the pencil-to-plus morph once the controller has made the add button visible.
     * The shell is the real add button, so the destination pixels are exactly the button's
     * final layout; the pencil lives on a short-lived transparent overlay image above it.
     *
     * @return false when there is no pencil to take over, in which case the controller reveals
     * the resting add button with its ordinary appearance animation.
     */
    public boolean start(@Nullable ImageButton addButton) {
        if (!mPending) {
            mHost.releaseOverviewOpeningLift();
            return false;
        }
        if (addButton == null) {
            cancel();
            mHost.releaseOverviewOpeningLift();
            return false;
        }
        addButton.setVisibility(View.VISIBLE);
        addButton.setAlpha(0f);
        addButton.setImageAlpha(0);
        // If the input panel is still on screen, it owns the bottom strip until its 50 ms fade
        // ends and the extra-keys strip may change height. Wait for that layout before reading
        // the add button's final position, or the move would jump when the strip resizes.
        final View inputPanel = mHost.getContext().findViewById(
                R.id.terminal_toolbar_text_input_container);
        final boolean waitForPanelFade = inputPanel != null
                && inputPanel.getVisibility() == View.VISIBLE;
        final Runnable start = () -> startWhenLaidOut(addButton, 20);
        if (waitForPanelFade) {
            addButton.postDelayed(start,
                    TermuxAppConstants.Overview.FLOATING_CONTROLS_FADE_MS + 16L);
        } else {
            addButton.post(start);
        }
        return true;
    }

    /** Whether a closing flight currently owns the toggle's pixels (pending or running). */
    public boolean isReturnMorphActive() {
        return mReturning && (mPending || mAnimator != null);
    }

    /**
     * Bring the floating pencil back after the add button was consumed by a terminal morph.
     * The overlay is already gone and the live terminal is current; this only owns the short
     * fade from zero alpha.
     */
    public void fadeInAfterConsumedAddButton() {
        mHost.fadeInOverviewFloatingControls();
    }

    /** Whether the opening pencil-to-plus morph still owns the toggle or the add button. */
    public boolean isMorphActive() {
        return !mReturning && (mPending || mAnimator != null);
    }

    /**
     * Whether the opening captured a real floating pencil to morph into the overview add button.
     *
     * <p>This is the source of truth for choosing between the two opening animations. The
     * preference alone is not enough: the floating toggle can be enabled and still be hidden
     * while the input panel owns its spot, and then there is no pencil to take over.</p>
     */
    public boolean isPrepared() {
        return mPending && !mReturning;
    }

    /** Whether the opening morph still holds the pencil at full opacity for its first frame. */
    public boolean isPencilHeldForOpening() {
        return mPending && !mReturning && mAnimator == null;
    }

    /**
     * Where the floating pencil will sit once {@code targetSession} is current.
     *
     * <p>The overview can close into a different session than the one it was opened from. The
     * pager applies that session only after the closing animation, so the live toggle still
     * carries the leaving session's scrollbar offset during the flight. Reading the target
     * session's own scrollbar state keeps the destination on the corner the pencil will actually
     * occupy, instead of landing on the old offset and teleporting at the hand-off.</p>
     */
    private float getFloatingButtonTargetX(@NonNull ImageButton toggle,
                                           @Nullable TerminalSession targetSession) {
        if (targetSession == null) {
            return toggle.getX();
        }
        final int marginEnd =
                mHost.computeSettledFloatingButtonMarginEndForSession(targetSession);
        return toggle.getLeft() + mHost.getFloatingButtonLayoutMarginEnd(toggle) - marginEnd;
    }

    /**
     * Start the return flight while the overview's own exit animation is still running.
     *
     * <p>The toggle is normally GONE for the whole overview, so the early start first makes it
     * INVISIBLE: that keeps it out of the painted frame but puts it back through layout, which
     * gives the flight a real destination before the closing expansion ends. The flight then
     * runs alongside that expansion instead of starting after it.</p>
     *
     * @param targetSession session the overview is switching to, or null for the current one
     */
    public boolean startReturnEarly(@Nullable ImageButton addButton,
                                    @Nullable TerminalSession targetSession) {
        return startReturn(addButton, true, targetSession);
    }

    /**
     * Animate the visible add button back into the floating pencil as the overview closes.
     *
     * <p>The caller must leave the add button visible when this returns true: the flight hides
     * it and reveals the real toggle in the same frame at the end. A false return means there is
     * no useful destination, so the caller should hide the add button immediately.</p>
     *
     * @param targetSession session the overview is switching to, or null for the current one
     */
    public boolean startReturn(@Nullable ImageButton addButton,
                               @Nullable TerminalSession targetSession) {
        return startReturn(addButton, false, targetSession);
    }

    private boolean startReturn(@Nullable ImageButton addButton,
                                boolean early,
                                @Nullable TerminalSession targetSession) {
        final ImageButton toggle = mHost.getFloatingButton();
        if (!canStartReturn(addButton, toggle, early)) {
            return false;
        }
        final Drawable icon = toggle.getDrawable();
        if (icon == null) {
            return false;
        }

        // A closing overview can be switching sessions. Resolve the target now: the live toggle
        // still belongs to the leaving session until the pager lands, so using its current
        // scrollbar offset would park the flight on the old position and then jump at hand-off.
        final TerminalSession returnTarget = targetSession != null
                ? targetSession : mHost.getCurrentSession();

        mPending = true;
        mReturning = true;
        mIcon = icon;
        // The real pencil keeps its final layout but must not paint while the add button is
        // still travelling toward it. INVISIBLE (not GONE) keeps measured bounds available for
        // the destination, including a restored extra-keys strip that is sliding back in.
        toggle.animate().cancel();
        toggle.setAlpha(0f);
        toggle.setVisibility(View.INVISIBLE);
        addButton.setEnabled(false);
        final Runnable start = () -> startReturnWhenLaidOut(
                addButton, toggle, returnTarget, 20);
        if (early) {
            // Wait for the next frame: making the toggle INVISIBLE requests the layout that
            // gives this flight its destination.
            addButton.postOnAnimation(start);
        } else {
            addButton.post(start);
        }
        return true;
    }

    private boolean canStartReturn(@Nullable ImageButton addButton, @Nullable ImageButton toggle,
                                   boolean early) {
        if (!isAddButtonEligible(addButton)) {
            return false;
        }
        return isToggleEligible(toggle, addButton, early);
    }

    private boolean isAddButtonEligible(@Nullable ImageButton addButton) {
        if (addButton == null || mAnimator != null || mPending
                || addButton.getVisibility() != View.VISIBLE) {
            return false;
        }
        return addButton.getWidth() > 0 && addButton.getHeight() > 0;
    }

    private boolean isToggleEligible(@Nullable ImageButton toggle, @NonNull ImageButton addButton,
                                     boolean early) {
        if (!isToggleInRightParent(toggle, addButton)) {
            return false;
        }
        if (isPanelOverToggle(early)) {
            return false;
        }
        return isToggleAvailable(toggle, early);
    }

    private boolean isToggleInRightParent(@Nullable ImageButton toggle,
                                          @NonNull ImageButton addButton) {
        return toggle != null && mHost.isTextInputToggleButtonEnabled()
                && toggle.getParent() == addButton.getParent();
    }

    private boolean isToggleAvailable(@NonNull ImageButton toggle, boolean early) {
        // A normal close can only fly into a pencil that was on screen. The early start runs
        // while the overview still hides it as GONE, so accept the already-measured bounds it
        // kept from before the overview opened.
        if (!early) {
            return toggle.getVisibility() == View.VISIBLE;
        }
        return toggle.getVisibility() != View.GONE || toggle.isLaidOut();
    }

    private boolean isPanelOverToggle(boolean early) {
        // A panel floating over the terminal owns that spot; there is no pencil to land on
        // then, even though the old bounds still exist.
        return early && mHost.isTextInputVisible() && mHost.isTextInputPanelOverTerminal();
    }

    private void startReturnWhenLaidOut(
            @NonNull ImageButton addButton, @NonNull ImageButton toggle,
            @Nullable TerminalSession targetSession, int attemptsLeft) {
        if (!canStartFlight(true)) {
            return;
        }
        if (isAddButtonReady(addButton) && isToggleReady(toggle, addButton)) {
            startReturnNow(addButton, toggle, targetSession);
        } else if (attemptsLeft > 0) {
            addButton.postOnAnimation(() -> startReturnWhenLaidOut(
                    addButton, toggle, targetSession, attemptsLeft - 1));
        } else {
            cancel();
        }
    }

    private boolean canStartFlight(boolean returning) {
        return mPending && (returning ? mReturning : !mReturning) && mAnimator == null;
    }

    private static boolean isAddButtonReady(ImageButton addButton) {
        if (addButton.getVisibility() != View.VISIBLE) {
            return false;
        }
        if (addButton.getWidth() <= 0 || addButton.getHeight() <= 0) {
            return false;
        }
        return addButton.isLaidOut();
    }

    private static boolean isToggleReady(ImageButton toggle, ImageButton addButton) {
        if (toggle.getVisibility() != View.INVISIBLE) {
            return false;
        }
        if (toggle.getWidth() <= 0 || toggle.getHeight() <= 0) {
            return false;
        }
        return toggle.isLaidOut() && toggle.getParent() == addButton.getParent();
    }

    private void startReturnNow(@NonNull ImageButton addButton,
                                @NonNull ImageButton toggle,
                                @Nullable TerminalSession targetSession) {
        if (!mPending || !mReturning || mAnimator != null) {
            return;
        }
        final float startTranslationX = addButton.getTranslationX();
        final float startTranslationY = addButton.getTranslationY();
        final float endTranslationX = getFloatingButtonTargetX(toggle, targetSession)
                - addButton.getLeft();
        final float endTranslationY = toggle.getY() - addButton.getTop();
        startFlight(addButton, toggle, true, targetSession,
                startTranslationX, startTranslationY, endTranslationX, endTranslationY);
    }

    private void startWhenLaidOut(@NonNull ImageButton addButton, int attemptsLeft) {
        // A delayed start from an earlier opening can outlive a quick close/reopen. The animator
        // guard also makes sure two queued starts cannot install two ghosts.
        if (!mPending || mReturning || mAnimator != null) {
            return;
        }
        if (addButton.getWidth() > 0 && addButton.getHeight() > 0 && addButton.isLaidOut()) {
            startNow(addButton);
        } else if (attemptsLeft > 0) {
            addButton.postOnAnimation(
                    () -> startWhenLaidOut(addButton, attemptsLeft - 1));
        } else {
            cancel();
            mHost.releaseOverviewOpeningLift();
        }
    }

    private void startNow(@NonNull ImageButton addButton) {
        if (!mPending || mReturning || mAnimator != null) {
            return;
        }
        // If a panel-fade delay let the bottom strip settle, start from the pencil's CURRENT
        // position and glyph rather than the pre-delay snapshot.
        final ImageButton toggle = mHost.getFloatingButton();
        if (toggle != null && toggle.getVisibility() == View.VISIBLE && toggle.isShown()) {
            final int[] location = new int[2];
            toggle.getLocationInWindow(location);
            mStartX = location[0];
            mStartY = location[1];
            mIcon = toggle.getDrawable();
        }
        final ViewParent rawParent = addButton.getParent();
        if (!(rawParent instanceof ViewGroup) || mIcon == null) {
            cancel();
            mHost.releaseOverviewOpeningLift();
            return;
        }
        final ViewGroup parent = (ViewGroup) rawParent;
        // The add button rests in its symmetric small corner; the saved pencil position is the
        // source, so a scrollbar-shifted pencil flies up-right into it.
        final int[] parentLocation = new int[2];
        parent.getLocationInWindow(parentLocation);
        final float startX = mStartX - parentLocation[0];
        final float startY = mStartY - parentLocation[1];
        final float startTranslationX = startX - addButton.getLeft();
        final float startTranslationY = startY - addButton.getTop();
        final float endTranslationX = addButton.getTranslationX();
        final float endTranslationY = addButton.getTranslationY();
        startFlight(addButton, toggle, false, null,
                startTranslationX, startTranslationY, endTranslationX, endTranslationY);
    }

    /**
     * The one add-button flight. The real add button supplies the oval and its glyph; a short-lived
     * transparent ghost above it supplies the pencil. At progress zero the shell sits at the start
     * point, and it is moved every frame together with the ghost, so a late strip/IME layout shift
     * cannot separate them.
     *
     * <p>Forward (opening): pencil fades out over the first half, plus fades in over the second.
     * Returning (closing): plus fades out over the first half, pencil fades in over the second.
     * The return destination follows the target session's scrollbar state, so the flight lands on
     * the corner the pencil will occupy after the pager switches, not on the leaving session's
     * offset.</p>
     */
    private void startFlight(@NonNull ImageButton addButton,
                             @Nullable ImageButton toggle,
                             boolean returning,
                             @Nullable TerminalSession returnTargetSession,
                             float startTranslationX,
                             float startTranslationY,
                             float endTranslationX,
                             float endTranslationY) {
        final ViewParent rawParent = addButton.getParent();
        final Drawable icon = mIcon;
        if (!(rawParent instanceof ViewGroup) || icon == null) {
            cancel();
            return;
        }
        final ViewGroup parent = (ViewGroup) rawParent;

        final ImageView ghost = new ImageView(mHost.getContext());
        ghost.setImageDrawable(icon);
        ghost.setBackground(null);
        ghost.setClickable(false);
        ghost.setFocusable(false);
        ghost.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        configureGhost(ghost, toggle);
        ghost.setAlpha(returning ? 0f : 1f);
        // The add button carries the floating-control elevation and would otherwise be drawn
        // after this zero-elevation ghost, covering the pencil with its opaque oval.
        ghost.setZ(addButton.getZ() + 1f);
        parent.addView(ghost, new RelativeLayout.LayoutParams(
                addButton.getWidth(), addButton.getHeight()));

        final int plusStartAlpha = returning ? addButton.getImageAlpha() : 0;
        mPending = false;
        mReturning = returning;
        mGhost = ghost;

        addButton.animate().cancel();
        addButton.setVisibility(View.VISIBLE);
        addButton.setAlpha(1f);
        addButton.setImageAlpha(plusStartAlpha);
        addButton.setEnabled(!returning);
        addButton.setTranslationX(startTranslationX);
        addButton.setTranslationY(startTranslationY);
        ghost.setX(addButton.getX());
        ghost.setY(addButton.getY());
        if (toggle != null) {
            updateToggleForFlight(toggle, returning);
        }
        // The opening flight now owns the pencil's pixels; the hidden controls can return to
        // their resting layout position behind the overview.
        if (!returning) {
            mHost.releaseOverviewOpeningLift();
        }

        final ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        mAnimator = animator;
        animator.setDuration(SessionOverviewTransitionMath.DURATION_MS);
        animator.setInterpolator(SessionOverviewMotion.EASE_IN_OUT);
        animator.addUpdateListener(animation -> applyFlightProgress(addButton, ghost, returning,
                toggle, returnTargetSession, startTranslationX, startTranslationY,
                endTranslationX, endTranslationY, plusStartAlpha,
                (float) animation.getAnimatedValue()));
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (mAnimator != animation) {
                    return;
                }
                final float finalEndTranslationX = resolveTargetTranslationX(addButton, returning,
                        toggle, returnTargetSession, endTranslationX);
                final float finalEndTranslationY = resolveTargetTranslationY(addButton, returning,
                        toggle, endTranslationY);
                finish(addButton, ghost,
                        finalEndTranslationX, finalEndTranslationY, returning,
                        returnTargetSession);
            }
        });
        animator.start();
    }

    private void configureGhost(@NonNull ImageView ghost, @Nullable ImageButton toggle) {
        if (toggle != null) {
            ghost.setScaleType(toggle.getScaleType());
            ghost.setImageTintList(toggle.getImageTintList());
            // The floating-button style tints its icon with a ColorFilter, not an ImageTintList,
            // so copy that too or the ghost would show the vector's fallback white.
            ghost.setColorFilter(toggle.getColorFilter());
            ghost.setPadding(toggle.getPaddingLeft(), toggle.getPaddingTop(),
                    toggle.getPaddingRight(), toggle.getPaddingBottom());
            return;
        }
        final int padding = TermuxActivityUtils.dpToPx(mHost.getContext(), 12);
        ghost.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        ghost.setPadding(padding, padding, padding, padding);
    }

    private static void updateToggleForFlight(@NonNull ImageButton toggle, boolean returning) {
        toggle.animate().cancel();
        toggle.setAlpha(returning ? 0f : 1f);
        toggle.setVisibility(returning ? View.INVISIBLE : View.GONE);
    }

    private void applyFlightProgress(@NonNull ImageButton addButton, @NonNull ImageView ghost,
                                     boolean returning, @Nullable ImageButton toggle,
                                     @Nullable TerminalSession returnTargetSession,
                                     float startTranslationX, float startTranslationY,
                                     float endTranslationX, float endTranslationY,
                                     int plusStartAlpha, float progress) {
        final float targetTranslationX = resolveTargetTranslationX(addButton, returning, toggle,
                returnTargetSession, endTranslationX);
        final float targetTranslationY = resolveTargetTranslationY(addButton, returning, toggle,
                endTranslationY);
        addButton.setTranslationX(
                startTranslationX + (targetTranslationX - startTranslationX) * progress);
        addButton.setTranslationY(
                startTranslationY + (targetTranslationY - startTranslationY) * progress);
        ghost.setX(addButton.getX());
        ghost.setY(addButton.getY());
        if (returning) {
            addButton.setImageAlpha(Math.round(plusStartAlpha * fadeOut(progress)));
            ghost.setAlpha(fadeIn(progress));
        } else {
            ghost.setAlpha(fadeOut(progress));
            addButton.setImageAlpha(Math.round(fadeIn(progress) * 255f));
        }
    }

    private float resolveTargetTranslationX(@NonNull ImageButton addButton, boolean returning,
                                            @Nullable ImageButton toggle,
                                            @Nullable TerminalSession returnTargetSession,
                                            float fallback) {
        // On the way back, X comes from the target session's scrollbar state, because the live
        // toggle still belongs to the leaving session until the pager lands after this flight.
        if (returning && toggle != null) {
            return getFloatingButtonTargetX(toggle, returnTargetSession) - addButton.getLeft();
        }
        return fallback;
    }

    private static float resolveTargetTranslationY(@NonNull ImageButton addButton,
                                                   boolean returning,
                                                   @Nullable ImageButton toggle,
                                                   float fallback) {
        // Y still tracks the live toggle: the keyboard or extra-keys strip can move it.
        if (returning && toggle != null) {
            return toggle.getY() - addButton.getTop();
        }
        return fallback;
    }

    private static float fadeIn(float progress) {
        return progress <= 0.5f ? 0f : (progress - 0.5f) * 2f;
    }

    private static float fadeOut(float progress) {
        return progress <= 0.5f ? 1f - progress * 2f : 0f;
    }

    private void finish(@NonNull ImageButton addButton,
                        @NonNull ImageView ghost,
                        float endTranslationX, float endTranslationY,
                        boolean returning,
                        @Nullable TerminalSession returnTargetSession) {
        mAnimator = null;
        mPending = false;
        mReturning = false;
        mIcon = null;
        addButton.setTranslationX(endTranslationX);
        addButton.setTranslationY(endTranslationY);
        addButton.setImageAlpha(255);
        addButton.setAlpha(1f);
        addButton.setEnabled(true);
        addButton.setPressed(false);
        addButton.setSelected(false);
        if (ghost.getParent() instanceof ViewGroup) {
            ((ViewGroup) ghost.getParent()).removeView(ghost);
        }
        mGhost = null;

        if (returning) {
            addButton.setVisibility(View.GONE);
            final ImageButton toggle = mHost.getFloatingButton();
            if (toggle != null) {
                // The pager may not have applied the target session yet. Put the toggle on the
                // destination the flight used, so revealing it here cannot teleport it a frame
                // later when the switch recomputes the same margin.
                if (returnTargetSession != null) {
                    mHost.applyFloatingButtonMarginEnd(
                            mHost.computeSettledFloatingButtonMarginEndForSession(
                                    returnTargetSession));
                }
                toggle.setAlpha(1f);
            }
            // This also applies the normal visibility and glyph for the restored panel state.
            mHost.updateToggleTextInputButtonIcon();
            return;
        }
        // Keep the resting add button in its fixed symmetric corner after the opening flight.
        syncTranslation();
    }

    /**
     * Drop a pending or running opening/closing flight without leaving a ghost over the
     * overview. Used when the overview closes or fails to open, and when the activity stops
     * before the flight finishes.
     */
    public void cancel() {
        final boolean wasMorph = mPending || mAnimator != null;
        final boolean wasReturning = mReturning && (mPending || mAnimator != null);
        mPending = false;
        mReturning = false;
        mIcon = null;

        releaseAnimator();
        releaseGhost();

        final ImageButton addButton = mAddButton;
        resetAddButton(addButton);

        if (wasReturning) {
            finishReturnCancel(addButton);
            return;
        }

        // A canceled pending morph may have kept the pencil visible on top of the overview.
        // Re-run the normal visibility rule now that the morph no longer owns it.
        if (wasMorph && mHost.isSessionOverviewShowing()) {
            mHost.updateToggleTextInputButtonIcon();
        }
    }

    private void releaseAnimator() {
        final ValueAnimator animator = mAnimator;
        mAnimator = null;
        if (animator != null) {
            animator.removeAllUpdateListeners();
            animator.removeAllListeners();
            animator.cancel();
        }
    }

    private void releaseGhost() {
        final ImageView ghost = mGhost;
        mGhost = null;
        if (ghost != null && ghost.getParent() instanceof ViewGroup) {
            ((ViewGroup) ghost.getParent()).removeView(ghost);
        }
    }

    private void resetAddButton(@Nullable ImageButton addButton) {
        if (addButton == null) {
            return;
        }
        addButton.animate().cancel();
        OverviewAppearanceAnimation.reset(addButton);
        addButton.setImageAlpha(255);
        addButton.setEnabled(true);
        addButton.setPressed(false);
        addButton.setSelected(false);
        addButton.setTranslationX(getAddButtonRestTranslationX());
        addButton.setTranslationY(0f);
        syncIconFromToggle();
    }

    private void finishReturnCancel(@Nullable ImageButton addButton) {
        final ImageButton toggle = mHost.getFloatingButton();
        if (toggle != null) {
            toggle.setAlpha(1f);
        }
        if (!mHost.isSessionOverviewShowing() && addButton != null) {
            addButton.setVisibility(View.GONE);
        }
        mHost.updateToggleTextInputButtonIcon();
    }

    /**
     * Keep the overview add button in its symmetric small corner regardless of the pencil's
     * scrollbar offset. Used after a resume and whenever the add button is shown without a morph.
     */
    public void syncTranslation() {
        if (mAnimator != null) {
            return;
        }
        final ImageButton addButton = mAddButton;
        if (addButton == null) {
            return;
        }
        addButton.setTranslationX(getAddButtonRestTranslationX());
        addButton.setTranslationY(0f);
        syncIconFromToggle();
    }

    /**
     * The add button keeps a small, symmetric 6dp inset on both the bottom and the right. The
     * XML declares 28dp so the pencil can clear a terminal scrollbar; the resting translation
     * hands most of that back, independent of the pencil's own scrollbar offset. This keeps the
     * corner fixed while the pencil flies into it from wherever the scrollbar put it.
     */
    private int getAddButtonRestTranslationX() {
        if (mAddButton == null) {
            return 0;
        }
        final ViewGroup.LayoutParams lp = mAddButton.getLayoutParams();
        final int baseMargin = lp instanceof ViewGroup.MarginLayoutParams
                ? ((ViewGroup.MarginLayoutParams) lp).getMarginEnd() : 0;
        return baseMargin - TermuxActivityUtils.dpToPx(mHost.getContext(), 6);
    }

    /**
     * Paint the overview plus with the exact tint, colour filter and opacity of the floating
     * pencil. Both drawables now share the same white-fill/vector-tint construction; copying the
     * ImageView state as well keeps the colour identical even after a palette or tint change.
     */
    private void syncIconFromToggle() {
        final ImageButton toggle = mHost.getFloatingButton();
        if (toggle == null || mAddButton == null) {
            return;
        }
        mAddButton.setImageTintList(toggle.getImageTintList());
        mAddButton.setColorFilter(toggle.getColorFilter());
        mAddButton.setImageAlpha(toggle.getImageAlpha());
    }
}
