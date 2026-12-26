package com.termux.app.terminal.overview.flight;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Resources;
import android.graphics.Color;
import android.graphics.Rect;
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
import com.termux.app.TermuxAppConstants;
import com.termux.app.terminal.shared.FloatingShadow;
import com.termux.app.terminal.overview.OverviewAddTabGhostView;
import com.termux.app.terminal.overview.OverviewAppearanceAnimation;
import com.termux.app.terminal.overview.OverviewGhostGeometry;
import com.termux.app.terminal.overview.OverviewGhostStyle;
import com.termux.app.terminal.overview.SessionOverviewTransitionMath;
import com.termux.app.terminal.overview.SessionOverviewMotion;

/**
 * State machine for the tab-strip "+" ↔ overview "+" flight.
 *
 * <p>The strip button is replaced by a ghost before the live strip fades, so its slot can stay
 * empty while the ghost travels. With no floating pencil the same ghost carries the whole paint
 * between the strip and the overview button; otherwise it is a plain copy of the strip plus.</p>
 */
public final class OverviewTabAddButtonFlightController {

    public interface Host {
        boolean isShowing();

        boolean isAtSessionLimit();

        boolean isTabPanelAtBottom();

        boolean isTextInputToggleButtonEnabled();

        boolean isAddButtonMorphPrepared();

        boolean isAddButtonHiding();

        @Nullable
        ImageButton addButton();

        @Nullable
        View contentArea();

        @Nullable
        View tabButton();

        @Nullable
        View inputPanel();

        @NonNull
        Context context();

        @NonNull
        Resources resources();

        int buttonText();

        int buttonBg();

        int floatingButtonFill();

        int floatingButtonStroke();

        boolean isCachedSchemeLight();

        void cancelHideAddButton();

        void setAddButtonVisible(boolean visible);

        void showAddButton();

        void resetAddButtonHover();

        void syncAddButtonMorphTranslation();
    }

    private static final int START_ATTEMPTS = 20;

    private final Host mHost;

    @Nullable private View mGhost;
    @Nullable private ValueAnimator mAnimator;
    @Nullable private View mTabButton;
    /** Fixed window-space start of the flight; the destination is read live every frame. */
    private final Rect mSource = new Rect();
    private final int[] mLocation = new int[2];
    private final int[] mParentLocation = new int[2];
    private final Rect mScratchVisibleRect = new Rect();
    private final Rect mScratchContentRect = new Rect();
    /** Layout size of the plain ghost, used to turn the interpolated rect into scale factors. */
    private int mGhostWidth;
    private int mGhostHeight;
    private boolean mReturning;
    private boolean mStartPosted;
    /** Invalidates posted starts from a previous prepared flight. */
    private int mGeneration;
    /** True when the tab + is morphing into the resting overview + with no pencil involved. */
    private boolean mMorphsIntoAddButton;
    /** True when the resting overview + is morphing back into the strip + on the way out. */
    private boolean mMorphsIntoStrip;
    /**
     * True when this overview's plus was reached by the strip-plus morph instead of the pencil
     * morph. The close must give the paint back to the same strip button, even if a floating
     * pencil became available in the meantime.
     */
    private boolean mMorphedFromStrip;
    /** Exact start/end paint blended by the morph. */
    private int mSourceFill = Color.TRANSPARENT;
    private int mSourceIconTint = Color.TRANSPARENT;
    private float mSourceIconSizePx;
    private int mTargetFill = Color.TRANSPARENT;
    private int mTargetStroke = Color.TRANSPARENT;
    private float mTargetStrokeWidthPx;
    private int mTargetIconTint = Color.TRANSPARENT;
    private float mTargetIconSizePx;
    /** Shadow endpoints cross-faded with the paint, so the moving plus never loses its lift. */
    private int mSourceShadowElevation;
    private int mSourceShadowColor = Color.TRANSPARENT;
    private int mTargetShadowElevation;
    private int mTargetShadowColor = Color.TRANSPARENT;
    @Nullable private Drawable mPlus;
    /** Last glyph tint pushed to the cloned plus drawable; avoids redundant valueOf calls. */
    private boolean mPlusTintApplied;
    private int mAppliedPlusTint;
    /** Last glyph size pushed to the morph ghost. */
    private boolean mPlusSizeApplied;
    private float mAppliedPlusSize;

    public OverviewTabAddButtonFlightController(@NonNull Host host) {
        mHost = host;
    }

    /** True while a prepared or running flight owns the strip slot and the ghost. */
    public boolean isActive() {
        return mGhost != null;
    }

    public boolean isReturning() {
        return mReturning;
    }

    public boolean morphsIntoAddButton() {
        return mMorphsIntoAddButton;
    }

    /** True while the opening strip-plus ghost owns the destination and its pixels. */
    public boolean isMorphOpening() {
        return mMorphsIntoAddButton && !mReturning && mGhost != null;
    }

    @Nullable
    public View ghost() {
        return mGhost;
    }

    /**
     * Keep the real overview + laid out but invisible while the strip ghost morphs into it.
     * The destination must already have its final bounds, or the flight would chase a view that
     * is still being measured.
     */
    public void armAddButton() {
        final ImageButton addButton = mHost.addButton();
        if (addButton == null) {
            return;
        }
        mHost.cancelHideAddButton();
        addButton.animate().cancel();
        mHost.syncAddButtonMorphTranslation();
        // INVISIBLE, not just alpha zero: the button is a layout anchor for the flight, so it
        // must keep its measured bounds, but nothing may paint there before the ghost lands.
        // That includes the elevation shadow, which some platforms do not multiply by alpha.
        addButton.setVisibility(View.INVISIBLE);
        addButton.setEnabled(false);
        resetButtonInteraction(addButton);
        addButton.setAlpha(0f);
        addButton.setImageAlpha(0);
    }

    /**
     * Prepare the tab-strip + for the overview transition. The button is replaced by a ghost in
     * the content area immediately, so the strip copy can leave its slot empty without the
     * real button blinking out first.
     *
     * @param returning true when the flight goes from the overview add button back to the strip
     * @return true when a ghost was installed and a flight can start
     */
    public boolean prepare(boolean returning) {
        cancel();
        // A fresh opening decides again whether the strip plus owns the overview plus. Do this
        // before any early return so a failed preparation cannot leave stale ownership behind.
        if (!returning) {
            mMorphedFromStrip = false;
        }
        final View tabButton = mHost.tabButton();
        if (!isFlightPossible(returning, tabButton)) {
            return false;
        }

        final ImageView sourceButton = (ImageView) tabButton;
        final Rect source = returning
                ? OverviewGhostGeometry.windowRectOf(mHost.addButton())
                : OverviewGhostGeometry.windowRectOf(tabButton);
        if (source.isEmpty()) {
            return false;
        }

        final ViewGroup parent = (ViewGroup) mHost.contentArea();
        final int[] parentLocation = mParentLocation;
        parent.getLocationInWindow(parentLocation);
        // The strip button becomes the overview button directly when there is no pencil to
        // hand over from: the floating-control pencil is the only source for that other morph.
        // The setting alone is not enough to answer that question. The toggle can be enabled and
        // still be hidden because the open input panel owns its spot; then the opening captured
        // no pencil and the strip plus must supply the animation. On the way out, use the same
        // choice that was made on the way in, so the overview plus gives its paint back to the
        // same source instead of starting a second, overlapping flight.
        if (useStripMorph(returning)) {
            return prepareMorphFlight(returning, sourceButton, tabButton, source, parent,
                parentLocation);
        }

        // Lay the plain ghost out at the copied button's size, not at the flight rect. The
        // flight scales the whole ghost to that rect, so the plus icon keeps the same proportion
        // to its background as in the strip. Laying it out at the destination size instead made
        // the returning icon shrink with the view and land visibly smaller than the real one.
        return installPlainGhost(returning, sourceButton, tabButton, source, parent,
            parentLocation);
    }

    private boolean isFlightPossible(boolean returning, @Nullable View tabButton) {
        if (!mHost.isTabPanelAtBottom() || mHost.addButton() == null
                || !(mHost.contentArea() instanceof ViewGroup)) {
            return false;
        }
        if (!(tabButton instanceof ImageView) || !isUsableTabButton(tabButton)) {
            return false;
        }
        if (!returning) {
            return !mHost.isAtSessionLimit();
        }
        return isUsableAddButton();
    }

    private boolean isUsableTabButton(@NonNull View tabButton) {
        if (tabButton.getVisibility() != View.VISIBLE
                || tabButton.getWidth() <= 0 || tabButton.getHeight() <= 0) {
            return false;
        }
        if (!tabButton.isShown()
                || !tabButton.getGlobalVisibleRect(mScratchVisibleRect)
                || mScratchVisibleRect.isEmpty()) {
            return false;
        }
        // The strip disables clipChildren, so its own visible rect is not enough: a tab scrolled
        // out of the horizontal viewport can still report a non-empty global rect. Intersect
        // with the content area so only a button that really lands on screen is animated.
        return mHost.contentArea().getGlobalVisibleRect(mScratchContentRect)
                && mScratchVisibleRect.intersect(mScratchContentRect)
                && !mScratchVisibleRect.isEmpty();
    }

    private boolean isUsableAddButton() {
        final View addButton = mHost.addButton();
        return addButton != null && addButton.getVisibility() == View.VISIBLE
                && addButton.getWidth() > 0 && addButton.getHeight() > 0
                && addButton.isLaidOut();
    }

    private boolean useStripMorph(boolean returning) {
        return SessionOverviewTransitionMath.usesStripAddButtonMorph(
                returning, mHost.isAddButtonMorphPrepared(),
                mMorphedFromStrip,
                mHost.isTextInputToggleButtonEnabled());
    }

    private boolean prepareMorphFlight(boolean returning, @NonNull ImageView sourceButton,
                                       @NonNull View tabButton, @NonNull Rect source,
                                       @NonNull ViewGroup parent, @NonNull int[] parentLocation) {
        final boolean prepared = prepareMorph(returning, sourceButton, tabButton, source, parent,
            parentLocation);
        if (prepared && !returning) {
            mMorphedFromStrip = true;
        }
        return prepared;
    }

    private boolean installPlainGhost(boolean returning, @NonNull ImageView sourceButton,
                                      @NonNull View tabButton, @NonNull Rect source,
                                      @NonNull ViewGroup parent, @NonNull int[] parentLocation) {
        final int ghostWidth = Math.max(1, sourceButton.getWidth());
        final int ghostHeight = Math.max(1, sourceButton.getHeight());
        final ImageView ghost = OverviewGhostStyle.directTabPlusGhost(mHost.context(), sourceButton);
        if (ghost == null) {
            return false;
        }
        ghost.setPivotX(0f);
        ghost.setPivotY(0f);
        ghost.setScaleX(source.width() / (float) ghostWidth);
        ghost.setScaleY(source.height() / (float) ghostHeight);
        // Above the overlay and bottom strip, but below the floating add button and the
        // pencil ghost, so the two pluses hand off instead of stacking.
        ghost.setZ(Math.max(0f, mHost.addButton().getZ() - 1f));
        ghost.setAlpha(returning ? 0f : 1f);
        final RelativeLayout.LayoutParams params =
                new RelativeLayout.LayoutParams(ghostWidth, ghostHeight);
        // Insert before the real add button, which carries the floating-control elevation:
        // the ghost then paints above the overlay and strip but below the add button/pencil.
        addViewBefore(parent, ghost, mHost.addButton(), params);
        ghost.setX(source.left - parentLocation[0]);
        ghost.setY(source.top - parentLocation[1]);

        mGhost = ghost;
        mTabButton = tabButton;
        mSource.set(source);
        mGhostWidth = ghostWidth;
        mGhostHeight = ghostHeight;
        mReturning = returning;
        mMorphsIntoAddButton = false;
        mMorphsIntoStrip = false;
        mTargetIconSizePx = 0f;
        // The strip copies are built after this point, so their add
        // slot must stay empty until the ghost lands.
        tabButton.setVisibility(View.INVISIBLE);
        return true;
    }

    /**
     * Install the full-screen painting ghost for the strip-plus ↔ overview-plus morph used when
     * no floating pencil can take part.
     *
     * <p>The opening direction starts with the strip paint and lands on the overview paint: fill
     * and icon colour cross-fade, the icon grows or shrinks independently of the background, and
     * the hairline appears gradually. The returning direction keeps the same endpoints but runs
     * them backwards, so the resting overview plus gives the strip plus back its own colour,
     * transparency and hairline over the same 300 ms. The real strip and overview buttons are
     * both hidden during the flight, so the ghost also carries the source shadow and cross-fades
     * it to the destination shadow. Otherwise the plus would visibly lose its lift while it
     * travels and regain it only on landing.</p>
     */
    private boolean prepareMorph(boolean returning,
                                                   @NonNull ImageView stripButton,
                                                   @NonNull View tabButton,
                                                   @NonNull Rect source,
                                                   @NonNull ViewGroup parent,
                                                   @NonNull int[] parentLocation) {
        final ImageButton addButton = mHost.addButton();
        if (addButton == null) {
            return false;
        }
        final Drawable plus = OverviewGhostStyle.cloneDrawable(stripButton.getDrawable(), null);
        if (plus == null) {
            return false;
        }
        // The source ImageView carries its applied filter on the drawable. Clear it so the
        // per-frame tint list is the only thing colouring the morphing glyph.
        plus.setColorFilter(null);
        final ColorStateList stripTintList = stripButton.getImageTintList();
        // applyPanelColors() paints the strip + with an explicit scheme-foreground colour
        // filter. That filter wins over the XML tint list and has no colour getter, so use
        // the same live scheme colour here instead of the stale colorOnSurface attribute.
        int stripIconTint = mHost.buttonText();
        if (stripButton.getColorFilter() == null && stripTintList != null) {
            stripIconTint = stripTintList.getDefaultColor();
        }
        final int intrinsicWidth = plus.getIntrinsicWidth();
        final int intrinsicHeight = plus.getIntrinsicHeight();
        final float stripIconSize = Math.max(1f,
                resolveIntrinsicIconSize(intrinsicWidth, intrinsicHeight, source));
        final int stripFill = OverviewGhostStyle.stripPlusFill(stripButton, mHost.buttonBg());

        final Resources res = mHost.resources();
        final int overviewStrokeWidth = Math.round(
                res.getDimension(R.dimen.terminal_text_input_stroke));
        final int overviewPadding =
                addButton.getPaddingLeft() + addButton.getPaddingRight();
        final float overviewIconSize = SessionOverviewAddButtonTerminalMath.scaledContentSize(
                addButton.getWidth(), addButton.getHeight(), overviewPadding, 1f);
        final int overviewFill = mHost.floatingButtonFill();
        final int overviewStroke = mHost.floatingButtonStroke();
        final int overviewIconTint = mHost.buttonText();

        // The strip plus uses the panel shadow; the overview plus is the floating-control
        // shadow. Both endpoints are hidden while the ghost travels, so the ghost owns the
        // continuous shadow and hands it back to the real view exactly on landing.
        final int stripShadowElevation = Math.max(0, Math.round(stripButton.getElevation()));
        final int stripShadowColor = OverviewGhostStyle.viewShadowColor(stripButton,
                FloatingShadow.color(res, mHost.isCachedSchemeLight(),
                        R.fraction.floating_panel_shadow_alpha));
        final int overviewShadowElevation = Math.max(0, Math.round(addButton.getZ()));
        final int overviewShadowColor = OverviewGhostStyle.viewShadowColor(addButton,
                FloatingShadow.color(res, mHost.isCachedSchemeLight(),
                        R.fraction.floating_shadow_alpha));

        final int startFill = pickInt(returning, overviewFill, stripFill);
        final int startIconTint = pickInt(returning, overviewIconTint, stripIconTint);
        final float startIconSize = pickFloat(returning, overviewIconSize, stripIconSize);
        final int endFill = pickInt(returning, stripFill, overviewFill);
        final int endIconTint = pickInt(returning, stripIconTint, overviewIconTint);
        final float endIconSize = pickFloat(returning, stripIconSize, overviewIconSize);
        final int startShadowElevation =
                pickInt(returning, overviewShadowElevation, stripShadowElevation);
        final int startShadowColor = pickInt(returning, overviewShadowColor, stripShadowColor);
        final int endShadowElevation =
                pickInt(returning, stripShadowElevation, overviewShadowElevation);
        final int endShadowColor = pickInt(returning, stripShadowColor, overviewShadowColor);

        plus.setTintList(ColorStateList.valueOf(startIconTint));
        final OverviewAddTabGhostView ghost = new OverviewAddTabGhostView(mHost.context());
        ghost.setPlusIcon(plus, startIconSize);
        ghost.setStroke(pickFloat(returning, overviewStrokeWidth, 0f), overviewStroke);
        ghost.setFlightFrame(
                source.left - parentLocation[0], source.top - parentLocation[1],
                source.right - parentLocation[0], source.bottom - parentLocation[1],
                Math.min(source.width(), source.height()) / 2f,
                startFill, 1f, 0f);
        ghost.setFlightShadow(startShadowElevation, startShadowColor);
        final RelativeLayout.LayoutParams params = new RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        addViewBefore(parent, ghost, addButton, params);

        mGhost = ghost;
        mTabButton = tabButton;
        mSource.set(source);
        mGhostWidth = Math.max(1, source.width());
        mGhostHeight = Math.max(1, source.height());
        mReturning = returning;
        mMorphsIntoAddButton = !returning;
        mMorphsIntoStrip = returning;
        mSourceFill = startFill;
        mSourceIconTint = startIconTint;
        mSourceIconSizePx = startIconSize;
        mTargetFill = endFill;
        mTargetStroke = overviewStroke;
        mTargetStrokeWidthPx = overviewStrokeWidth;
        mTargetIconTint = endIconTint;
        mTargetIconSizePx = endIconSize;
        mSourceShadowElevation = startShadowElevation;
        mSourceShadowColor = startShadowColor;
        mTargetShadowElevation = endShadowElevation;
        mTargetShadowColor = endShadowColor;
        mPlus = plus;
        mPlusTintApplied = true;
        mAppliedPlusTint = startIconTint;
        mPlusSizeApplied = true;
        mAppliedPlusSize = startIconSize;
        // The strip copies are built after this point, so their add slot must stay empty
        // until the ghost lands.
        tabButton.setVisibility(View.INVISIBLE);
        if (returning) {
            hideOverviewButtonForReturn(addButton);
        }
        return true;
    }

    private void hideOverviewButtonForReturn(@NonNull ImageButton addButton) {
        // The ghost already paints the button's exact source frame. Hide the real button
        // in the same frame so a shrinking copy cannot appear underneath the morph. GONE
        // also keeps the close path from starting its own hide animation or a second
        // return flight over the next layout pass.
        addButton.animate().cancel();
        mHost.cancelHideAddButton();
        mHost.resetAddButtonHover();
        addButton.setEnabled(false);
        addButton.setSelected(false);
        addButton.setPressed(false);
        addButton.setVisibility(View.GONE);
    }

    private static void addViewBefore(@NonNull ViewGroup parent, @NonNull View child,
                                      @Nullable View anchor,
                                      @NonNull ViewGroup.LayoutParams params) {
        final int index = anchor != null ? parent.indexOfChild(anchor) : -1;
        if (index >= 0) {
            parent.addView(child, index, params);
        } else {
            parent.addView(child, params);
        }
    }

    private static float resolveIntrinsicIconSize(int intrinsicWidth, int intrinsicHeight,
                                                  @NonNull Rect source) {
        if (intrinsicWidth > 0 && intrinsicHeight > 0) {
            return Math.min(intrinsicWidth, intrinsicHeight);
        }
        return Math.min(source.width(), source.height());
    }

    private static int pickInt(boolean returning, int ifReturning, int otherwise) {
        return returning ? ifReturning : otherwise;
    }

    private static float pickFloat(boolean returning, float ifReturning, float otherwise) {
        return returning ? ifReturning : otherwise;
    }

    /** Start the opening tab-strip + alongside the pencil-to-plus morph. */
    public void startOpening(boolean morphStarted) {
        if (mGhost == null || mReturning) {
            return;
        }
        final View inputPanel = mHost.inputPanel();
        final boolean waitForPanelFade = morphStarted && inputPanel != null
                && inputPanel.getVisibility() == View.VISIBLE;
        startWhenReady(true, waitForPanelFade, 20);
    }

    /** Start the returning tab-strip + alongside the plus-to-pencil flight. */
    public void startClosing() {
        if (mGhost == null || !mReturning) {
            return;
        }
        startWhenReady(false, false, 20);
    }

    /**
     * Wait until both ends have a real layout, then start the flight. The opening start mirrors
     * the activity's panel-fade delay so the tab ghost and the pencil leave on the same frame.
     */
    private void startWhenReady(boolean opening, boolean waitForPanelFade,
                                                  int attemptsLeft) {
        if (mGhost == null || mAnimator != null
                || mStartPosted
                || opening == mReturning) {
            return;
        }
        final int generation = mGeneration;
        final Runnable attempt = () -> attemptStart(
                opening, attemptsLeft, generation);
        // The opening tab ghost waits for the pencil morph's fade plus one frame so both
        // leave together.
        final long delayMs = opening && waitForPanelFade
                ? TermuxAppConstants.Overview.FLOATING_CONTROLS_FADE_MS + 16L : 0L;
        if (!postToAddButton(attempt, delayMs)) {
            return;
        }
        mStartPosted = true;
    }

    private void attemptStart(boolean opening, int attemptsLeft,
                                                int generation) {
        if (generation != mGeneration) {
            return;
        }
        mStartPosted = false;
        if (!canAttemptStart(opening)) {
            return;
        }

        if (opening) {
            refreshSourceFromTab();
        }

        final View target = mReturning
                ? mTabButton : mHost.addButton();
        if (isTargetReady(target)) {
            startNow();
        } else {
            scheduleRetry(opening, attemptsLeft, generation);
        }
    }

    private boolean canAttemptStart(boolean opening) {
        return mGhost != null && mAnimator == null && opening != mReturning;
    }

    private void refreshSourceFromTab() {
        // The strip can move while the input panel fades. Keep the source current until
        // the flight actually starts instead of leaving the ghost at a stale slot.
        final View tabButton = mTabButton;
        if (tabButton == null || !tabButton.isAttachedToWindow()) {
            return;
        }
        final Rect live = OverviewGhostGeometry.windowRectOf(tabButton);
        if (!live.isEmpty()) {
            mSource.set(live);
            applyProgress(0f);
        }
    }

    private static boolean isTargetReady(@Nullable View target) {
        if (target == null || !target.isAttachedToWindow()) {
            return false;
        }
        return target.getWidth() > 0 && target.getHeight() > 0 && target.isLaidOut();
    }

    private void scheduleRetry(boolean opening, int attemptsLeft, int generation) {
        if (attemptsLeft <= 0) {
            cancel();
            return;
        }
        if (!postToAddButton(() -> attemptStart(
                opening, attemptsLeft - 1, generation), 0L)) {
            return;
        }
        mStartPosted = true;
    }

    /** Post {@code action} on the add button, cancelling the flight when the button is gone. */
    private boolean postToAddButton(@NonNull Runnable action, long delayMs) {
        final ImageButton addButton = addButtonOrCancel();
        if (addButton == null) {
            return false;
        }
        if (delayMs > 0L) {
            addButton.postDelayed(action, delayMs);
        } else {
            addButton.postOnAnimation(action);
        }
        return true;
    }

    @Nullable
    private ImageButton addButtonOrCancel() {
        final ImageButton addButton = mHost.addButton();
        if (addButton == null) {
            cancel();
        }
        return addButton;
    }

    private void startNow() {
        if (mGhost == null || mAnimator != null
                || mHost.addButton() == null || mTabButton == null) {
            return;
        }
        // Re-assert the invisible destination on the frame the motion starts. The opening may
        // have waited for the panel fade while another callback reset the button's appearance.
        if (mMorphsIntoAddButton) {
            armAddButton();
        }
        final ValueAnimator animator = SessionOverviewMotion.newBoundProgressAnimator(
                SessionOverviewTransitionMath.DURATION_MS,
                animation -> applyProgress((float) animation.getAnimatedValue()),
                finishedAnimator -> {
                    if (mAnimator != finishedAnimator) {
                        return;
                    }
                    // Land on the exact final paint before the real add button takes over. This
                    // matters for the strip-to-overview morph, whose hand-off must be invisible.
                    applyProgress(1f);
                    finish();
                });
        mAnimator = animator;
        applyProgress(0f);
        animator.start();
    }

    /**
     * Move the ghost from its fixed start rect to the live destination rect. The opening
     * destination follows the add button (and therefore the pencil shell) every frame; the
     * closing destination follows the strip, which can move while the extra-keys panel returns.
     */
    private void applyProgress(float progress) {
        final View ghost = mGhost;
        final ImageButton addButton = mHost.addButton();
        if (ghost == null || addButton == null) {
            return;
        }
        // A session-list refresh can restore the real strip button while the ghost is still on
        // its way back. Keep the slot empty until the ghost lands, or the plus would be drawn
        // twice for the last frames of the flight.
        hideTabButtonWhileReturning();
        final View target = mReturning
                ? mTabButton : addButton;
        final ViewGroup parent = resolveGhostParent(ghost, target);
        if (parent == null) {
            return;
        }
        if (mSource.isEmpty() || mGhostWidth <= 0 || mGhostHeight <= 0) {
            return;
        }

        parent.getLocationInWindow(mParentLocation);
        target.getLocationInWindow(mLocation);
        final Rect source = mSource;
        final float p = SessionOverviewTransitionMath.clamp01(progress);
        final float sourceLeft =
                source.left - mParentLocation[0];
        final float sourceTop =
                source.top - mParentLocation[1];
        final float targetLeft =
                mLocation[0] - mParentLocation[0];
        final float targetTop =
                mLocation[1] - mParentLocation[1];
        final float left = SessionOverviewTransitionMath.lerp(sourceLeft, targetLeft, p);
        final float top = SessionOverviewTransitionMath.lerp(sourceTop, targetTop, p);
        final float width = SessionOverviewTransitionMath.lerp(
                (float) source.width(), (float) target.getWidth(), p);
        final float height = SessionOverviewTransitionMath.lerp(
                (float) source.height(), (float) target.getHeight(), p);

        if (mMorphsIntoAddButton || mMorphsIntoStrip) {
            applyMorphProgress(
                    ghost, target, left, top, width, height, p);
            return;
        }
        applyPlainProgress(ghost, left, top, width, height, p);
    }

    private void hideTabButtonWhileReturning() {
        if (mReturning && mTabButton != null && mTabButton.getVisibility() == View.VISIBLE) {
            mTabButton.setVisibility(View.INVISIBLE);
        }
    }

    @Nullable
    private static ViewGroup resolveGhostParent(View ghost, @Nullable View target) {
        final ViewParent rawParent = ghost.getParent();
        if (target == null || !(rawParent instanceof ViewGroup)
                || target.getWidth() <= 0 || target.getHeight() <= 0
                || !target.isAttachedToWindow()) {
            return null;
        }
        return (ViewGroup) rawParent;
    }

    private void applyPlainProgress(View ghost, float left, float top, float width,
                                    float height, float p) {
        ghost.setX(left);
        ghost.setY(top);
        ghost.setScaleX(width / mGhostWidth);
        ghost.setScaleY(height / mGhostHeight);
        ghost.setAlpha(mReturning ? p : 1f - p);
    }

    /**
     * Blend the two button paints while the flight carries the ghost between them. The fill and
     * icon colour cross-fade, the icon keeps its own endpoint size instead of scaling with the
     * background, and the overview hairline is present only in proportion to how much of the
     * flight still belongs to the overview button. The returning direction is the exact mirror:
     * at progress zero it matches the resting overview plus, and at one the strip plus. The
     * shadow endpoints are blended on the same progress, so the plus keeps a continuous lift
     * while both real buttons stay hidden.
     */
    private void applyMorphProgress(@NonNull View ghost, @NonNull View target,
                                                float left, float top, float width, float height,
                                                float progress) {
        if (!(ghost instanceof OverviewAddTabGhostView)) {
            return;
        }
        final OverviewAddTabGhostView morphGhost = (OverviewAddTabGhostView) ghost;
        final float p = SessionOverviewTransitionMath.clamp01(progress);
        if (mMorphsIntoAddButton) {
            // The destination is only a layout anchor until the ghost lands. Keep it out of the
            // paint on every frame so a stray reset elsewhere cannot leave a bare circle at the
            // landing spot while the strip plus is still travelling.
            if (target.getAlpha() != 0f) {
                target.setAlpha(0f);
            }
            if (target instanceof ImageView) {
                final ImageView targetImage = (ImageView) target;
                if (targetImage.getImageAlpha() != 0) {
                    targetImage.setImageAlpha(0);
                }
            }
            if (target.getVisibility() != View.INVISIBLE) {
                target.setVisibility(View.INVISIBLE);
            }
        }
        final float endIconSize;
        if (mMorphsIntoAddButton) {
            final int targetPadding = target.getPaddingLeft() + target.getPaddingRight();
            endIconSize = SessionOverviewAddButtonTerminalMath.scaledContentSize(
                    target.getWidth(), target.getHeight(), targetPadding, 1f);
        } else {
            endIconSize = mTargetIconSizePx;
        }
        final float iconSize = SessionOverviewTransitionMath.lerp(
                mSourceIconSizePx, endIconSize, p);
        final int iconTint = SessionOverviewTransitionMath.blendColor(
                mSourceIconTint,
                mTargetIconTint, p);
        final int fill = SessionOverviewTransitionMath.blendColor(
                mSourceFill, mTargetFill, p);
        // One at the overview end, zero at the strip end. The opening flight grows the hairline
        // from zero; the returning flight gives it back to zero.
        final float overviewBlend = mMorphsIntoAddButton ? p : 1f - p;
        final float strokeWidth = mTargetStrokeWidthPx * overviewBlend;
        final float radius = Math.min(width, height) / 2f;

        final Drawable plus = mPlus;
        if (plus != null) {
            final boolean tintChanged = !mPlusTintApplied || mAppliedPlusTint != iconTint;
            final boolean sizeChanged = !mPlusSizeApplied
                    || Float.compare(mAppliedPlusSize, iconSize) != 0;
            if (tintChanged) {
                plus.setTintList(ColorStateList.valueOf(iconTint));
                mPlusTintApplied = true;
                mAppliedPlusTint = iconTint;
            }
            if (tintChanged || sizeChanged) {
                // setPlusIcon also invalidates the ghost so a tint-only change repaints.
                morphGhost.setPlusIcon(plus, iconSize);
                mPlusSizeApplied = true;
                mAppliedPlusSize = iconSize;
            }
        }
        morphGhost.setStroke(strokeWidth, mTargetStroke);
        final int shadowElevation = Math.round(SessionOverviewTransitionMath.lerp(
                mSourceShadowElevation,
                mTargetShadowElevation, p));
        final int shadowColor = SessionOverviewTransitionMath.blendColor(
                mSourceShadowColor,
                mTargetShadowColor, p);
        morphGhost.setFlightShadow(shadowElevation, shadowColor);
        morphGhost.setFlightFrame(
                left, top, left + width, top + height, radius, fill, 1f, 0f);
    }

    private void finish() {
        final View ghost = mGhost;
        final View tabButton = mTabButton;
        final boolean revealAddButton = mMorphsIntoAddButton;
        final boolean hideAddButton = mMorphsIntoStrip;

        mAnimator = null;
        mGhost = null;
        mTabButton = null;
        mReturning = false;
        mMorphsIntoAddButton = false;
        mMorphsIntoStrip = false;
        mStartPosted = false;
        mGeneration++;
        mSource.setEmpty();
        mGhostWidth = 0;
        mGhostHeight = 0;
        mPlus = null;
        mSourceFill = Color.TRANSPARENT;
        mSourceIconTint = Color.TRANSPARENT;
        mSourceIconSizePx = 0f;
        mTargetFill = Color.TRANSPARENT;
        mTargetStroke = Color.TRANSPARENT;
        mTargetStrokeWidthPx = 0f;
        mTargetIconTint = Color.TRANSPARENT;
        mTargetIconSizePx = 0f;
        mSourceShadowElevation = 0;
        mSourceShadowColor = Color.TRANSPARENT;
        mTargetShadowElevation = 0;
        mTargetShadowColor = Color.TRANSPARENT;
        mPlusTintApplied = false;
        mAppliedPlusTint = Color.TRANSPARENT;
        mPlusSizeApplied = false;
        mAppliedPlusSize = 0f;

        if (ghost instanceof ImageView) {
            ((ImageView) ghost).setImageDrawable(null);
            ghost.setBackground(null);
        } else if (ghost instanceof OverviewAddTabGhostView) {
            ((OverviewAddTabGhostView) ghost).setPlusIcon(null, 1f);
        }
        if (ghost != null && ghost.getParent() instanceof ViewGroup) {
            ((ViewGroup) ghost.getParent()).removeView(ghost);
        }
        restoreTabButtonVisibility(tabButton);
        if (revealAddButton && !mHost.isAddButtonHiding()) {
            if (mHost.isAtSessionLimit()) {
                mHost.setAddButtonVisible(false);
            } else {
                revealAddButton();
            }
        } else if (hideAddButton) {
            // The returning morph landed on the strip plus. The overview is closing, so the
            // floating plus must not stay behind at the landing frame.
            mHost.setAddButtonVisible(false);
        }
    }

    /**
     * Hand the landing ghost's pixels back to the real overview +. The ghost reaches the
     * button's exact final paint, so the swap shows no jump.
     */
    private void revealAddButton() {
        if (mHost.addButton() == null) {
            return;
        }
        restoreAddButton(mHost.addButton());
    }

    /** Put the real overview + back at rest after a completed or cancelled morph flight. */
    private void restoreAddButton(@NonNull ImageButton addButton) {
        addButton.setVisibility(View.VISIBLE);
        addButton.setEnabled(true);
        resetButtonInteraction(addButton);
        addButton.setImageAlpha(255);
    }

    /** Clear press, selection, appearance and hover transforms from the real button. */
    private void resetButtonInteraction(@NonNull ImageButton addButton) {
        addButton.setSelected(false);
        addButton.setPressed(false);
        OverviewAppearanceAnimation.reset(addButton);
        mHost.resetAddButtonHover();
    }

    /** Drop the flight and put the real tab button back at its normal visibility. */
    public void cancel() {
        final boolean restoreAddButton = mMorphsIntoStrip && mHost.isShowing();
        final ValueAnimator animator = mAnimator;
        mAnimator = null;
        SessionOverviewMotion.cancel(animator);
        finish();
        if (restoreAddButton && mHost.addButton() != null && !mHost.isAtSessionLimit()) {
            // A cancelled return morph leaves the overview open. Put its plus back instead of
            // leaving the button at the GONE state the landing would have used.
            mHost.cancelHideAddButton();
            restoreAddButton(mHost.addButton());
        }
    }

    private void restoreTabButtonVisibility(@Nullable View tabButton) {
        if (tabButton == null) {
            return;
        }
        tabButton.setVisibility(mHost.isAtSessionLimit() ? View.GONE : View.VISIBLE);
    }

}
