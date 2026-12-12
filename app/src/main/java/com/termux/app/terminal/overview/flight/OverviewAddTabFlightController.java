package com.termux.app.terminal.overview.flight;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.Resources;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.app.TermuxService;
import com.termux.app.terminal.overview.OverviewAddTabGhostView;
import com.termux.app.terminal.overview.OverviewCardBinder;
import com.termux.app.terminal.overview.OverviewCardTabMetrics;
import com.termux.app.terminal.shared.FloatingShadow;
import com.termux.app.terminal.overview.SessionOverviewCardView;
import com.termux.app.terminal.overview.SessionOverviewTabTitleView;
import com.termux.app.terminal.overview.OverviewGhostGeometry;
import com.termux.app.terminal.overview.OverviewGhostStyle;
import com.termux.terminal.TerminalSession;
import com.termux.app.terminal.overview.SessionOverviewTransitionMath;
import com.termux.app.terminal.overview.SessionOverviewMotion;

import java.util.List;

/**
 * State machine and animation for the overview "+" → new card flight.
 *
 * <p>The flight starts before the session is created: the live button is captured, a ghost is
 * installed, and the real button is hidden. When the new card appears the ghost morphs into its
 * final bounds. All visual policy lives here; the controller only supplies views, geometry and
 * the card lifecycle callbacks.</p>
 */
public final class OverviewAddTabFlightController {

    public interface Host {
        boolean isShowing();

        @Nullable
        ImageButton addButton();

        @Nullable
        FrameLayout ghostLayer();

        @Nullable
        View overlay();

        @NonNull
        LayoutInflater inflater();

        @NonNull
        Context context();

        boolean isAtSessionLimit();

        boolean isReturnMorphActive();

        int floatingButtonFill();

        int floatingButtonStroke();

        @NonNull
        Resources resources();

        boolean isCachedSchemeLight();

        @Nullable
        TermuxService service();

        @NonNull
        List<SessionOverviewCardView.Card> cards();

        @Nullable
        TerminalSession currentSession();

        void renderPreviewNow(@NonNull SessionOverviewCardView.Card card);

        int previewTextSizeDp();

        @NonNull
        Typeface previewTypeface();

        @NonNull
        OverviewCardTabMetrics cardTabMetrics();

        @NonNull
        OverviewCardBinder cardBinder();

        int cardWidth();

        int cardHeight();

        int cardStrokeWidth();

        void finishCardAppearance(@NonNull SessionOverviewCardView.Card card);

        void applyOverviewBackgroundAfterReveal();

        void scheduleAllPreviews();

        void showAddButton();

        void hideAddButton();

        void cancelHideAddButton();

        void resetAddButton();
    }

    private static final long FLIGHT_TIMEOUT_MS = 500L;

    private final Host mHost;

    @Nullable private OverviewAddTabGhostView mGhost;
    @Nullable private ValueAnimator mAnimator;
    @Nullable private SessionOverviewCardView.Card mCard;
    /** Fixed window-space source of the add button; rebased to ghost-layer space each frame. */
    private final Rect mSource = new Rect();
    /** Reused ghost-layer-space rects; no per-frame allocation. */
    private final RectF mSourceLocal = new RectF();
    private final RectF mTarget = new RectF();
    private final RectF mCurrent = new RectF();
    private final int[] mLocation = new int[2];
    private final int[] mOrigin = new int[2];
    private boolean mArmed;
    private boolean mButtonRevealed;
    private int mSessionCountBefore;
    private float mSourceRadius;
    /** Exact live button paint captured before the real view is hidden. */
    private int mButtonFill = Color.TRANSPARENT;
    private int mButtonStroke = Color.TRANSPARENT;
    private float mButtonStrokeWidth;
    private int mButtonShadowColor = Color.TRANSPARENT;
    private int mButtonElevation;
    private final Runnable mTimeout = this::cancelAfterTimeout;

    public OverviewAddTabFlightController(@NonNull Host host) {
        mHost = host;
    }

    /** True while a flight is armed or running. */
    public boolean isActive() {
        return mArmed || mCard != null || mAnimator != null;
    }

    /** True while a card or its animator is attached; excludes the pre-create armed window. */
    public boolean isRunning() {
        return mCard != null || mAnimator != null;
    }

    public boolean isArmed() {
        return mArmed;
    }

    @Nullable
    public SessionOverviewCardView.Card card() {
        return mCard;
    }

    /** Attach the new card to an armed or terminal-owned flight without starting the morph yet. */
    public void attachCard(@NonNull SessionOverviewCardView.Card card) {
        mArmed = false;
        mCard = card;
    }

    /** Drop the card reference and the pre-create state after a terminal-owned hand-off. */
    public void detachCard() {
        mCard = null;
        mArmed = false;
        mButtonRevealed = false;
    }

    /** Clear only the card that a terminal add flight was holding, if it is still the same one. */
    public void releaseCard(@Nullable SessionOverviewCardView.Card expected) {
        if (mCard == expected) {
            mCard = null;
        }
        mArmed = false;
        mButtonRevealed = false;
    }

    /**
     * Capture the add-button rect, hide the real button and install a ghost before a session is
     * created. Returns false when the normal append reveal should be used.
     */
    public boolean prepare() {
        final ImageButton button = mHost.addButton();
        final FrameLayout ghostLayer = mHost.ghostLayer();
        if (!canPrepare(button, ghostLayer)) {
            return false;
        }
        if (isActive()) {
            cancel(false, false);
        }

        button.animate().cancel();
        button.setPressed(false);
        button.setSelected(false);

        OverviewGhostGeometry.windowRectOf(button, mLocation, mSource);
        if (mSource.isEmpty()) {
            return false;
        }
        mSourceRadius = SessionOverviewTransitionMath.sourceRadius(
                mSource.width(), mSource.height());
        captureButtonPaint();

        final TermuxService service = mHost.service();
        mSessionCountBefore = service != null ? service.getTermuxSessionsSize() : 0;

        final OverviewAddTabGhostView ghost = createGhost(button);
        ghostLayer.addView(ghost, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        mGhost = ghost;

        button.setEnabled(false);
        // INVISIBLE, not GONE: keep measured bounds for the existing closing pencil morph.
        button.setVisibility(View.INVISIBLE);

        ghostLayer.getLocationInWindow(mOrigin);
        ghost.setFlightFrame(
                mSource.left - mOrigin[0],
                mSource.top - mOrigin[1],
                mSource.right - mOrigin[0],
                mSource.bottom - mOrigin[1],
                mSourceRadius, mButtonFill, 1f, 0f);

        mArmed = true;
        mButtonRevealed = false;
        return true;
    }

    private boolean canPrepare(@Nullable ImageButton button, @Nullable FrameLayout ghostLayer) {
        if (!mHost.isShowing() || button == null || ghostLayer == null) {
            return false;
        }
        return buttonIsReady(button) && buttonHasSize(button) && !isMorphOrLimitBlocking();
    }

    private static boolean buttonIsReady(@NonNull ImageButton button) {
        return button.getVisibility() == View.VISIBLE && button.isShown()
                && button.isEnabled() && button.isLaidOut();
    }

    private static boolean buttonHasSize(@NonNull ImageButton button) {
        return button.getWidth() > 0 && button.getHeight() > 0;
    }

    private boolean isMorphOrLimitBlocking() {
        return mHost.isReturnMorphActive() || mHost.isAtSessionLimit();
    }

    private void captureButtonPaint() {
        // Copy the live button paint, not a theme approximation. The fill and stroke carry the
        // floating-control alpha (50%), and the shadow is the same 4dp/60% pair the button uses.
        mButtonFill = mHost.floatingButtonFill();
        mButtonStroke = mHost.floatingButtonStroke();
        final Resources res = mHost.resources();
        mButtonStrokeWidth = Math.round(
                res.getDimension(R.dimen.terminal_text_input_stroke));
        mButtonElevation = FloatingShadow.elevationPx(res);
        mButtonShadowColor = FloatingShadow.color(
                res, mHost.isCachedSchemeLight(), R.fraction.floating_shadow_alpha);
    }

    @NonNull
    private OverviewAddTabGhostView createGhost(@NonNull ImageButton button) {
        final OverviewAddTabGhostView ghost = new OverviewAddTabGhostView(mHost.context());
        ghost.setStroke(mButtonStrokeWidth, mButtonStroke);
        ghost.setFlightShadow(mButtonElevation, mButtonShadowColor);
        final int padding = button.getPaddingLeft() + button.getPaddingRight();
        final float iconSize = Math.max(1f,
                Math.min(mSource.width(), mSource.height()) - padding);
        final Drawable plus = OverviewGhostStyle.cloneDrawable(button.getDrawable(), button.getImageTintList());
        if (plus != null) {
            plus.setColorFilter(button.getColorFilter());
        }
        ghost.setPlusIcon(plus, iconSize);
        return ghost;
    }

    /**
     * Called after the synchronous session-creation call. If no single card was registered, drop
     * the ghost and restore the button; if a card was registered, let the flight start.
     */
    public void finishRequest() {
        if (!isActive()) {
            return;
        }
        if (mCard != null || mAnimator != null) {
            postTimeout();
            return;
        }
        final TermuxService service = mHost.service();
        final int after = service != null ? service.getTermuxSessionsSize() : 0;
        if (mArmed && after > mSessionCountBefore) {
            // Async callback case: wait for onSessionsChanged(), with a hard fallback timer.
            postTimeout();
            return;
        }
        cancel(true, true);
    }

    /** Start the 300 ms morph once the real card is laid out and rendered. */
    public void begin(@NonNull SessionOverviewCardView.Card card) {
        if (mCard != card || mAnimator != null || mGhost == null || mHost.ghostLayer() == null) {
            return;
        }
        if (!card.views.root.isAttachedToWindow() || card.views.root.getWidth() <= 0
                || card.views.root.getHeight() <= 0 || !mHost.cards().contains(card)) {
            cancel(true, true);
            return;
        }
        startNow(card);
    }

    public void postTimeout() {
        final View overlay = mHost.overlay();
        if (overlay == null) {
            cancel(true, true);
            return;
        }
        removeTimeout();
        overlay.postDelayed(mTimeout, FLIGHT_TIMEOUT_MS);
    }

    /** Drop a pending/running add-session flight without leaving a ghost or hidden button. */
    public void cancel(boolean restoreButton, boolean animateRestore) {
        final boolean buttonRevealed = mButtonRevealed;
        mButtonRevealed = false;
        final ValueAnimator animator = mAnimator;
        mAnimator = null;
        if (animator != null) {
            animator.removeAllUpdateListeners();
            animator.removeAllListeners();
            animator.cancel();
        }
        removeTimeout();

        final SessionOverviewCardView.Card card = mCard;
        mCard = null;
        mArmed = false;
        removeGhost();

        if (card != null) {
            mHost.finishCardAppearance(card);
            card.views.root.setEnabled(true);
            card.views.root.setTranslationX(0f);
            card.views.root.setTranslationY(0f);
        }
        mHost.applyOverviewBackgroundAfterReveal();

        final ImageButton addButton = mHost.addButton();
        if (!restoreButton || !mHost.isShowing() || addButton == null) {
            return;
        }
        if (mHost.isAtSessionLimit()) {
            mHost.hideAddButton();
            return;
        }
        if (!animateRestore) {
            // The closing pencil morph needs a stable, fully visible button, even if the grow-in
            // had already started at the halfway point.
            mHost.cancelHideAddButton();
            addButton.setVisibility(View.VISIBLE);
            addButton.setEnabled(true);
            mHost.resetAddButton();
            return;
        }
        if (buttonRevealed) {
            // Leave the already-running grow-in alone; only release the tap guard.
            if (addButton.getVisibility() != View.VISIBLE) {
                mHost.showAddButton();
            } else {
                addButton.setEnabled(true);
            }
            return;
        }
        mHost.showAddButton();
    }

    /** Keep a flight card hidden; surviving cards still animate from old centres. */
    public static void prepareCard(@NonNull SessionOverviewCardView.Card card) {
        card.render.appearing = true;
        card.views.root.setAlpha(0f);
        card.views.root.setScaleX(1f);
        card.views.root.setScaleY(1f);
        card.views.root.setEnabled(false);
        card.views.root.setTranslationX(0f);
        card.views.root.setTranslationY(0f);
    }

    private void removeTimeout() {
        final View overlay = mHost.overlay();
        if (overlay != null) {
            overlay.removeCallbacks(mTimeout);
        }
    }

    private void cancelAfterTimeout() {
        if (!isActive()) {
            return;
        }
        cancel(true, true);
    }

    private void startNow(@NonNull SessionOverviewCardView.Card card) {
        final OverviewAddTabGhostView ghost = mGhost;
        if (ghost == null || mAnimator != null || mCard != card) {
            return;
        }

        removeTimeout();
        // The ghost owns the outline. Build an ordinary card copy without its border and draw
        // one continuous stroke that starts as the button's hairline and ends as the card's
        // outline. The preview keeps the same emulator raster the real card already owns.
        ghost.setCardContent(createCardGhostContent(card));

        final ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        mAnimator = animator;
        animator.setDuration(AddTabMath.FLIGHT_DURATION_MS);
        animator.setInterpolator(SessionOverviewMotion.EASE_IN_OUT);
        animator.addUpdateListener(animation ->
                applyProgress((float) animation.getAnimatedValue()));
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (mAnimator != animation) {
                    return;
                }
                finish();
            }
        });
        applyProgress(0f);
        animator.start();
    }

    /**
     * Direct card copy for the add morph. This is the same layout and binding as a real card,
     * with interaction and the card's own chrome removed because the morph container draws the
     * moving outline and shadow.
     */
    @Nullable
    private View createCardGhostContent(@NonNull SessionOverviewCardView.Card card) {
        if (card.render.bitmap == null && card.model.session.getEmulator() != null) {
            mHost.renderPreviewNow(card);
        }
        final FrameLayout ghostLayer = mHost.ghostLayer();
        if (ghostLayer == null) {
            return null;
        }
        final SessionOverviewCardView root =
                (SessionOverviewCardView) mHost.inflater().inflate(
                        R.layout.item_session_overview_card, ghostLayer, false);
        final ImageView preview = root.findViewById(R.id.session_overview_preview);
        final SessionOverviewTabTitleView tab =
                root.findViewById(R.id.session_overview_tab);
        final ImageButton close = root.findViewById(R.id.session_overview_close);
        final TextView status = root.findViewById(R.id.session_overview_program_status);
        final SessionOverviewCardView.Card ghostCard =
                new SessionOverviewCardView.Card(root, preview, tab, close, status, card.model.session);
        mHost.cardTabMetrics().apply(ghostCard);
        mHost.cardBinder().applyCardAppearance(ghostCard);
        mHost.cardBinder().bindTab(ghostCard, card.model.session == mHost.currentSession());

        preview.setScaleType(card.views.preview.getScaleType());
        preview.setImageBitmap(card.render.bitmap);
        preview.setAlpha(card.views.preview.getAlpha());
        // The morph container owns the rounded clip, border and elevation. Disable the card's
        // copies so the moving frame does not paint a second outline or shadow.
        root.setBorderSuppressed(true);
        root.setHoverShadow(0, Color.TRANSPARENT);
        root.setTranslationZ(0f);
        root.setOutlineProvider(null);
        root.setClipToOutline(false);
        preview.setOutlineProvider(null);
        preview.setClipToOutline(false);
        root.setClickable(false);
        root.setFocusable(false);
        root.setEnabled(false);
        root.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        tab.setClickable(false);
        tab.setFocusable(false);
        tab.setEnabled(false);
        tab.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        close.setClickable(false);
        close.setFocusable(false);
        close.setEnabled(false);
        close.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        preview.setEnabled(false);

        // The real root includes the reserved stroke ring; keep that size so the copy's padding
        // leaves its preview at the same size and its own frame can draw the matching outline.
        final int width = card.views.root.getWidth() > 0
                ? card.views.root.getWidth()
                : mHost.cardWidth() + mHost.cardStrokeWidth() * 2;
        final int height = card.views.root.getHeight() > 0
                ? card.views.root.getHeight()
                : mHost.cardHeight() + mHost.cardStrokeWidth() * 2;
        if (width <= 0 || height <= 0) {
            return null;
        }
        root.setLayoutParams(new FrameLayout.LayoutParams(width, height));
        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        root.layout(0, 0, width, height);
        return root;
    }

    private void applyProgress(float progress) {
        final OverviewAddTabGhostView ghost = mGhost;
        final SessionOverviewCardView.Card card = mCard;
        final FrameLayout ghostLayer = mHost.ghostLayer();
        if (ghost == null || card == null || ghostLayer == null) {
            return;
        }

        final float p = SessionOverviewTransitionMath.clamp01(progress);
        ghostLayer.getLocationInWindow(mOrigin);
        final int originX = mOrigin[0];
        final int originY = mOrigin[1];

        mSourceLocal.set(
                mSource.left - originX,
                mSource.top - originY,
                mSource.right - originX,
                mSource.bottom - originY);

        if (!readTarget(card, originX, originY)) {
            return;
        }

        mCurrent.set(
                SessionOverviewTransitionMath.lerp(mSourceLocal.left, mTarget.left, p),
                SessionOverviewTransitionMath.lerp(mSourceLocal.top, mTarget.top, p),
                SessionOverviewTransitionMath.lerp(mSourceLocal.right, mTarget.right, p),
                SessionOverviewTransitionMath.lerp(mSourceLocal.bottom, mTarget.bottom, p));

        final float radius = AddTabMath.cornerRadius(
                p, mSourceRadius, card.render.thumbnailCornerRadius);
        final float content = AddTabMath.contentAlpha(p);
        final float plus = AddTabMath.plusAlpha(p);
        // Preserve the button fill's own 50% alpha; the card copy supplies the opacity that
        // grows to fully opaque. Scaling the whole alpha to 255 here made the first frame much
        // more solid than the real button.
        final int fillColor = FloatingShadow.withAlphaFraction(mButtonFill, 1f - content);
        final float strokeWidth = AddTabMath.strokeWidth(
                p, mButtonStrokeWidth, mHost.cardStrokeWidth());
        final int strokeColor = SessionOverviewTransitionMath.blendColor(
                mButtonStroke, mHost.cardBinder().cardBorderColor(card), p);

        ghost.setStroke(strokeWidth, strokeColor);
        ghost.setShadowAlpha(AddTabMath.shadowAlpha(p));
        ghost.setFlightFrame(
                mCurrent.left, mCurrent.top, mCurrent.right, mCurrent.bottom,
                radius, fillColor, plus, content);

        if (AddTabMath.shouldRevealAddButton(p)) {
            revealAddButton();
        }
    }

    /**
     * Bring the real add button back at the halfway point without touching the flight animator.
     * It is disabled until the card lands so a second tap cannot cancel the morph that is still
     * running.
     */
    private void revealAddButton() {
        if (mButtonRevealed) {
            return;
        }
        mButtonRevealed = true;
        final ImageButton addButton = mHost.addButton();
        if (!mHost.isShowing() || addButton == null) {
            return;
        }
        if (mHost.isAtSessionLimit()) {
            mHost.hideAddButton();
            return;
        }
        mHost.showAddButton();
        addButton.setEnabled(false);
    }

    /** Live target rect in ghost-layer coordinates; keeps the last valid target on a miss. */
    private boolean readTarget(@NonNull SessionOverviewCardView.Card card, int originX, int originY) {
        if (!card.views.root.isAttachedToWindow() || card.views.root.getWidth() <= 0
                || card.views.root.getHeight() <= 0) {
            return !mTarget.isEmpty();
        }
        card.views.root.getLocationInWindow(mLocation);
        mTarget.set(
                mLocation[0] - originX,
                mLocation[1] - originY,
                mLocation[0] + card.views.root.getWidth() - originX,
                mLocation[1] + card.views.root.getHeight() - originY);
        return !mTarget.isEmpty();
    }

    private void finish() {
        final SessionOverviewCardView.Card card = mCard;
        final boolean buttonRevealed = mButtonRevealed;
        mButtonRevealed = false;
        removeTimeout();
        mAnimator = null;
        mCard = null;
        mArmed = false;
        removeGhost();

        if (card != null && mHost.cards().contains(card)) {
            mHost.finishCardAppearance(card);
            card.views.root.setEnabled(true);
            card.views.root.setTranslationX(0f);
            card.views.root.setTranslationY(0f);
        }
        mHost.applyOverviewBackgroundAfterReveal();
        mHost.scheduleAllPreviews();
        final ImageButton addButton = mHost.addButton();
        if (mHost.isAtSessionLimit()) {
            mHost.hideAddButton();
        } else if (buttonRevealed) {
            // The button already grew in at the halfway point; do not replay that reveal.
            if (addButton != null) {
                if (addButton.getVisibility() != View.VISIBLE) {
                    mHost.showAddButton();
                } else {
                    addButton.setEnabled(true);
                }
            }
        } else {
            mHost.showAddButton();
        }
    }

    private void removeGhost() {
        final OverviewAddTabGhostView ghost = mGhost;
        mGhost = null;
        if (ghost == null) {
            return;
        }
        ghost.clearCardContent();
        if (ghost.getParent() instanceof ViewGroup) {
            ((ViewGroup) ghost.getParent()).removeView(ghost);
        }
    }

    /**
     * Pure timing and geometry math for the add-session flight from the overview "+" button.
     *
     * <p>The controller feeds the animator's eased 0..1 progress through these functions; nothing here
     * touches views or bitmaps so the phase boundaries are testable on the JVM.</p>
     */
    public static final class AddTabMath {

        private AddTabMath() {}

        /** Total flight time; same 300 ms as the rest of the overview flights. */
        public static final long FLIGHT_DURATION_MS = SessionOverviewTransitionMath.DURATION_MS;

        /** Progress by which the "+" icon has fully faded out. */
        public static final float PLUS_FADE_END = 0.30f;

        /** Progress at which the card snapshot starts fading in. */
        public static final float CONTENT_FADE_START = 0.55f;

        /** Progress at which the card snapshot is fully opaque. */
        public static final float CONTENT_FADE_END = 0.90f;

        /** The add button comes back when the old button's shape is halfway to the card. */
        public static final float ADD_BUTTON_REVEAL_PROGRESS = 0.5f;

        /** The button shadow is fully gone by the time the shape is halfway to the card. */
        public static final float SHADOW_FADE_END = 0.5f;

        /** Whether the returning add button should start its reveal on this frame. */
        public static boolean shouldRevealAddButton(float progress) {
            return shapeProgress(progress) >= ADD_BUTTON_REVEAL_PROGRESS;
        }

        /** Opacity of the "+" icon during the flight. */
        public static float plusAlpha(float progress) {
            final float p = SessionOverviewTransitionMath.clamp01(progress);
            if (p >= PLUS_FADE_END) {
                return 0f;
            }
            return 1f - p / PLUS_FADE_END;
        }

        /** Opacity of the card snapshot (preview + tab + border) during the flight. */
        public static float contentAlpha(float progress) {
            final float p = SessionOverviewTransitionMath.clamp01(progress);
            if (p <= CONTENT_FADE_START) {
                return 0f;
            }
            if (p >= CONTENT_FADE_END) {
                return 1f;
            }
            return (p - CONTENT_FADE_START) / (CONTENT_FADE_END - CONTENT_FADE_START);
        }

        /** Shape progress; the rect and radius morph over the whole flight. */
        public static float shapeProgress(float progress) {
            return SessionOverviewTransitionMath.clamp01(progress);
        }

        /** The button shadow is fully visible at the start and gone by the halfway point. */
        public static float shadowAlpha(float progress) {
            final float p = shapeProgress(progress);
            if (p >= SHADOW_FADE_END) {
                return 0f;
            }
            return 1f - p / SHADOW_FADE_END;
        }

        /** Stroke width morphs from the button's hairline to the card's outline. */
        public static float strokeWidth(float progress, float startWidth, float endWidth) {
            return SessionOverviewTransitionMath.lerpNonNegative(
                    startWidth, endWidth, shapeProgress(progress));
        }

        /** Interpolated corner radius, clamped non-negative. */
        public static float cornerRadius(float progress, float startRadius, float endRadius) {
            return SessionOverviewTransitionMath.lerpNonNegative(
                    startRadius, endRadius, shapeProgress(progress));
        }
    }

}
