package com.termux.app.terminal.overview;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.TermuxActivityUtils;
import com.termux.app.TermuxAppConstants;
import com.termux.app.TermuxService;
import com.termux.app.terminal.overview.flight.OverviewAddTabFlightController;
import com.termux.app.terminal.overview.flight.OverviewTabAddButtonFlightController;
import com.termux.app.terminal.overview.flight.OverviewTerminalAddFlightController;
import com.termux.app.terminal.overview.flight.SessionOverviewAddButtonTerminalMath;
import com.termux.app.terminal.overview.preview.OverviewPreviewScheduler;
import com.termux.app.terminal.overview.preview.SessionOverviewPreviewThrottle;
import com.termux.app.terminal.overview.preview.SessionOverviewRasterizer;
import com.termux.app.terminal.overview.preview.TerminalFrameSource;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;
import com.termux.shared.termux.settings.preferences.TermuxPreferenceConstants;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.shared.view.KeyboardUtils;
import com.termux.terminal.PromptMarksSnapshot;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TextStyle;
import com.termux.view.ScrollbarMarksView;
import com.termux.view.TerminalHapticFeedback;
import com.termux.view.TerminalPreviewRenderer;
import com.termux.view.TerminalPreviewRenderer.GridRaster;
import com.termux.view.TerminalPreviewRenderer.ViewportGrid;
import com.termux.view.TerminalView;
import java.util.ArrayList;
import java.util.List;
import com.termux.app.terminal.shared.FrameTiming;
import com.termux.app.terminal.shared.FloatingShadow;
import com.termux.app.terminal.shared.TabProgressDrawable;
import com.termux.app.terminal.shared.TabStripMetrics;
import com.termux.app.terminal.pager.SessionPagerManager;
import com.termux.app.terminal.panel.TabPanelLayout;
import com.termux.app.terminal.ui.TermuxColorSchemeManager;
import com.termux.app.terminal.session.TermuxTerminalSessionActivityClient;

/**
 * Owns the all-sessions overview: lifecycle, card construction, preview rendering, selection and
 * focus/IME hand-off.
 *
 * <p>The overview is a sibling view inside the activity's content area, not a dialog, so it follows
 * rotation, split-screen and insets automatically. While open, its top edge is extended under the
 * system status bar so the grid can scroll behind the transparent bar; the grid keeps a matching
 * top inset so cards at rest stay below the bar instead of being clipped by it. It renders live
 * emulator previews without attaching a second {@link TerminalView}, so opening it never changes
 * a PTY size.</p>
 */
public final class SessionOverviewController {

    private final OverviewHost mHost;
    private final OverviewHost.Views mViews;
    private final List<View> mLiveHiddenViews = new ArrayList<>();
    private final List<Float> mLiveHiddenAlphas = new ArrayList<>();
    private final FocusController mFocusController;
    private final ImeOpeningPreparation mOpeningPreparation;
    private final OverviewCardTabMetrics mCardTabMetrics;
    private final OverviewCardBinder mCardBinder;
    private final OverviewAddButtonMorphController mAddButtonMorph;
    private final OverviewPreviewScheduler mPreviewScheduler;
    private final OverviewInsetsController mInsetsController;
    /** Live terminal background used for the window surface, card outline and status-bar icons. */
    private int mOverlayBackgroundColor = Color.BLACK;
    private final List<SessionOverviewCardView.Card> mCards = new ArrayList<>();
    @Nullable
    private final SessionOverviewDragController mDragController;
    /** Owns the single card+scroll structural transition for add/remove while the grid is open. */
    @Nullable
    private final SessionOverviewLayoutTransitionController mLayoutTransition;
    /** SessionOverviewCardView.Card stroke shared by resting cards, the active card and flying terminal frames. */
    private int mCardStrokeWidth;
    /** Tint strength of the selected card's outline, 0..1; read on show/resume. */
    private float mActiveTerminalHighlight = 0.5f;



    /** Cached alpha of the overview backdrop, refreshed when terminal transparency can change. */
    private float mOverviewBackdropAlpha = 1f;
    /** Clears the decor background under the flying terminal during a transition. */
    @Nullable
    private BackdropHoleView mBackdropHole;
    /** Reused flight geometry; callees copy what they need to keep. */
    private final Rect mScratchGhostRect = new Rect();
    /** Corner radius of the current flight hole, consumed by the backdrop cut-out. */
    private float mScratchHoleRadius;
    /** True when {@link #mScratchGhostRect} holds a flight hole for the current frame. */
    private boolean mScratchHoleVisible;
    /** Reused window/content coordinates and target rects; no allocation per animation frame. */
    private final int[] mScratchOrigin = new int[2];
    private final int[] mScratchLocation = new int[2];
    private final Rect mScratchTargetRect = new Rect();
    private final Rect mScratchCloseRect = new Rect();
    private final Rect mScratchContentRect = new Rect();
    private final Rect mScratchWindowRect = new Rect();
    private final Rect mScratchScrollToBottomRect = new Rect();
    private final RectF mScratchScrollToBottomRectF = new RectF();
    private final Rect mScratchHitRect = new Rect();
    private final Rect mScratchVisibleRect = new Rect();
    /** Scrollbar-thumb geometry of a session whose page may not be bound yet. */
    private final RectF mScratchThumbRect = new RectF();
    /** One terminal ghost is live at a time, so its layout params can be reused every frame. */
    private final FrameLayout.LayoutParams mScratchGhostParams =
            new FrameLayout.LayoutParams(0, 0);
    /**
     * Always-on extra-keys panel whose temporary hide is animated by the activity instead of
     * being made transparent with the rest of the live content.
     */
    @Nullable
    private View mAnimatedExtraKeysPanel;

    /** A setting change arrived while a flight owned the old card geometry. */
    private boolean mStretchGridRefreshPending;

    @Nullable
    private Transition mTransition;
    @Nullable
    private ClosingTransition mClosingTransition;
    @Nullable
    private SessionOverviewCardView.Card mPendingClosingCard;
    /** SessionOverviewCardView.Card owned by the close-button fade/scale until its session is actually finished. */
    @Nullable
    private SessionOverviewCardView.Card mClosingCardAnimation;
    @Nullable
    private ValueAnimator mCardCloseAnimator;

    /**
     * Add-button shrink-and-fade, shared by the session limit and by closing the overview when
     * there is no floating pencil to fly back to.
     */
    private final AddButtonVisibilityController mAddButtonVisibility;
    // ── Tab-strip "+" ↔ overview "+" flight ─────────────────────────────────
    private final OverviewTabAddButtonFlightController mTabAddFlight;
    // ── Add-session flight from the overview "+" button ──────────────────────
    private final OverviewAddTabFlightController mAddTabFlight;
    // ── Release over the "+" button → new terminal ──────────────────────────
    private final AddButtonHoverController mAddButtonHover;
    private final OverviewTerminalAddFlightController mTerminalAddFlight;
    /**
     * True while the add-button closing holds every surviving card at its pre-add centre.
     *
     * <p>The new card never lands in the grid, so the closing flight treats the grid as a
     * static backdrop. The post-add settle must not slide the old centred rows into the new
     * top-aligned slots under the fading terminal.</p>
     */
    private boolean mTerminalAddGridHeld;
    /** True only for the hide() that finishes a consumed add-button expansion. */
    private boolean mTerminalAddConsumedClose;


    /** How many frames to wait for the grid to lay out before starting with whatever exists. */
    private static final int MAX_START_ATTEMPTS = 20;

    /**
     * An activity recreate (theme/style change) destroys the controller instance. Remember the open
     * overview across that recreate so changing the device theme does not kick the user out of it.
     */
    private static boolean sRestoreOverviewAfterRecreate;
    private static int sRecreateScrollY = -1;
    private static final int MAX_RESTORE_ATTEMPTS = 30;
    private boolean mRestoreAfterRecreatePosted;

    /**
     * While the finger that opened the overview stays down, cards are not recognised until this
     * long has elapsed. A quick flick therefore ends inside the overview instead of switching to
     * whichever card happened to be under the finger.
     */
    private static final long GESTURE_SELECTION_DELAY_MS = 300L;


    /** The card shrinks slightly into its centre while it fades; the reveal starts from here. */
    private static final float CARD_CLOSE_SCALE =
            SessionOverviewTransitionMath.ADD_APPEAR_START_SCALE;

    /** 80% alpha for the compact pill so the terminal stays visible underneath it. */

    /**
     * The overview backdrop is 20 percentage points more transparent than the live terminal.
     * A 20% terminal transparency therefore leaves the overview 60% opaque; 80% makes it fully
     * transparent. This is a fixed step, not a doubling of the terminal value.
     */
    private static final int OVERVIEW_BACKDROP_TRANSPARENCY_OFFSET = 20;
    /** Short hand-off ramp at each end of a flight, so the cut-out tint meets the decor smoothly. */

    private boolean mShowing;
    /**
     * True from the moment {@link #show()} takes ownership of the window colour until the opening
     * transition owns it. During this window the decor must keep the normal terminal background;
     * an overview callback that repaints the more transparent backdrop here would make the first
     * animation frame start from the wrong alpha.
     */
    private boolean mOpeningBackgroundPending;
    /** True between activity stop and resume while the overview stays open in the background. */
    private boolean mActivityStopped;
    /** Cached per-card interval; 0 means no limit. Refreshed on show/resume. */
    private long mPreviewIntervalMs;
    /** Serializes preview and flight-frame raster work off the main thread. */
    private final SessionOverviewRasterizer mRasterizer = new SessionOverviewRasterizer();
    private int mCardWidth;
    private int mCardHeight;
    /** Natural-metric raster shared by every preview in this overview. */
    @Nullable
    private GridRaster mGridRaster;
    /** Exact overview grid from the latest geometry pass, reused by the opening hand-off. */
    @Nullable
    private ViewportGrid mOverviewGrid;
    /**
     * Active session whose overview resize is deferred until the opening flight reaches its
     * midpoint. The first half must keep the live terminal grid so the shrinking frame starts
     * from the pixels the user was just looking at.
     */
    @Nullable
    private TerminalSession mOpeningGridHandoffSession;
    /** SessionOverviewCardView.Card currently under the finger of the gesture that opened the overview. */
    @Nullable
    private SessionOverviewCardView.Card mHoverCard;
    /**
     * True while the finger/release that opened the overview still belongs to this controller.
     * This is deliberately independent of whether the grid exists: the IME hand-off can release
     * and rebuild the cards while the gesture is still in progress.
     */
    private boolean mOpeningGestureActive;
    /**
     * Uptime deadline before which the opening gesture must not select a card. It is measured
     * from recognition, not from grid readiness, so a slow IME hand-off does not add a second
     * delay after the overview finally appears.
     */
    private long mOpeningGestureEligibleAtMs;
    /** True once the opening grid has been built and laid out. */
    private boolean mOpeningGestureGridReady;
    /** True once the gesture is old enough and the grid exists: hover/selection may run. */
    private boolean mGestureSelectionArmed;
    private final Runnable mOpeningGestureEligibilityRunnable = this::onOpeningGestureEligible;
    /** Last hover point, in the window's coordinate space, reused after every auto-scroll step. */
    private float mHoverWindowX = Float.NaN;
    private float mHoverWindowY = Float.NaN;
    /** Finger release that arrived while the opening was still waiting for the full terminal. */
    private boolean mPendingGestureRelease;
    private float mPendingGestureReleaseX;
    private float mPendingGestureReleaseY;
    /** Edge auto-scroll of the grid while the drop finger is parked near its top/bottom. */
    private boolean mAutoScrollPosted;
    /** Timestamp of the previous scroll frame, for vsync-independent step sizing. */
    private long mAutoScrollLastTimeMs;
    /** Edge band and peak step resolved once per controller instead of once per frame. */
    private final int mAutoScrollBandPx;
    private final int mAutoScrollMaxStepPx;
    private final Runnable mAutoScrollRunnable = this::autoScrollStep;
    /** Reused [first, end) buffer for the visible child range; no allocation per render pass. */

    /** Last overview scroll offset left by the user; -1 until the first close. */
    private int mRememberedScrollY = -1;
    /** True while an opening should start near {@link #mRememberedScrollY}. */
    private boolean mRestoreScrollOnOpen;
    /**
     * SessionOverviewCardView.Card appended while the opening restore owned the scroll. The reveal is retried as soon as
     * that restore finishes, so a fast add cannot leave the new row only partly on screen.
     */
    @Nullable
    private SessionOverviewCardView.Card mPendingRevealCard;
    private int mPendingRevealAttempts;
    @Nullable
    private ViewTreeObserver mScrollRestoreObserver;
    @Nullable
    private ViewTreeObserver.OnGlobalLayoutListener mScrollRestoreLayoutListener;
    /** Latest configuration dispatched to the activity; authoritative during a rotation. */
    @Nullable
    private Configuration mLastConfiguration;
    /** Last viewport sampled by the post-rotation refresh; -1 means no sample yet. */

    @Nullable
    /** True while a resume has put the window's IME into the overview's hidden mode. */
    private boolean mSoftKeyboardHiddenForResume;

    /**
     * Waits for the first real grid layout, then starts the single flight animator. The grid is
     * requested and posted before the traversal runs, so a few retries are expected; the cap
     * keeps a permanently unlaid-out window from leaving the overlay in its transparent start
     * state.
     */
    private final Runnable mStartTransitionRunnable = new Runnable() {
        @Override
        public void run() {
            final Transition transition = mTransition;
            if (transition == null || transition.started || !mShowing) {
                return;
            }
            if (!transitionTargetsReady(transition)) {
                if (++transition.startAttempts < MAX_START_ATTEMPTS && mViews.grid != null) {
                    mViews.grid.postOnAnimation(this);
                    return;
                }
            }
            scrollToActiveCard();
            startTransition(transition);
        }
    };
    /**
     * Hides the live terminal siblings while the overview is open. Alpha, not visibility, keeps
     * the tab strip laid out for the closing tab flight and the active terminal drawable for the
     * closing frame.
     */
    private void hideLiveContent() {
        final View contentArea = mViews.contentArea;
        if (!(contentArea instanceof ViewGroup)) {
            return;
        }
        final ViewGroup content = (ViewGroup) contentArea;
        for (int i = 0; i < content.getChildCount(); i++) {
            final View child = content.getChildAt(i);
            if (child == mViews.overlay || child == mViews.addButton
                    || child == mAnimatedExtraKeysPanel) {
                continue;
            }
            if (child == mTabAddFlight.ghost()
                    || isFadingControl(child) || mLiveHiddenViews.contains(child)) {
                continue;
            }
            mLiveHiddenViews.add(child);
            mLiveHiddenAlphas.add(child.getAlpha());
            child.setAlpha(0f);
        }
    }

    /** Restore the live content only after the transparent overlay has been removed. */
    private void restoreLiveContent() {
        for (int i = 0; i < mLiveHiddenViews.size(); i++) {
            final View view = mLiveHiddenViews.get(i);
            if (view != null) {
                view.setAlpha(mLiveHiddenAlphas.get(i));
            }
        }
        clearLiveContent();
    }

    private void clearLiveContent() {
        mLiveHiddenViews.clear();
        mLiveHiddenAlphas.clear();
    }

    /** Floating controls whose 50 ms fade is owned by {@link com.termux.app.TermuxActivity}. */
    private static boolean isFadingControl(@NonNull View view) {
        final int id = view.getId();
        return id == R.id.terminal_toolbar_text_input_container
                || id == R.id.input_panel_actions
                || id == R.id.toggle_text_input_button;
    }

    public SessionOverviewController(@NonNull OverviewHost host) {
        mHost = host;
        mViews = host.getViews();
        mOpeningPreparation = new ImeOpeningPreparation(new ImeOpeningPreparation.Host() {
            @Nullable
            @Override
            public TerminalView activeTerminalView() {
                return mHost.getActiveTerminalView();
            }

            @NonNull
            @Override
            public int[] terminalContentViewportForOverview() {
                return mHost.getTerminalContentViewportForOverview();
            }

            @Override
            public boolean computeImeVisibility() {
                return mHost.computeImeVisibility();
            }

            @Override
            public void applyTerminalGrid(@NonNull TerminalView terminal) {
                applyGridToSession(terminalGridForViewport(terminal), mHost.getCurrentSession());
            }

            @Override
            public void onOpeningPreparationFinished() {
                finishOpeningPreparation();
            }
        });
        mFocusController = new FocusController(new FocusController.Host() {
            @Nullable
            @Override
            public View currentFocus() {
                return mHost.getCurrentFocus();
            }
            @Override
            public boolean computeImeVisibility() {
                return mHost.computeImeVisibility();
            }
            @Nullable
            @Override
            public View activeTerminalView() {
                return mHost.getActiveTerminalView();
            }
            @Nullable
            @Override
            public Window window() {
                return mHost.getWindow();
            }
            @Nullable
            @Override
            public View overlay() {
                return mViews.overlay;
            }
            @NonNull
            @Override
            public Context context() {
                return mHost.getContext();
            }
            @Override
            public boolean isShowing() {
                return mShowing;
            }
            @Override
            public void setRestoringFocus(boolean restoring) {
                mHost.setSessionOverviewRestoringFocus(restoring);
            }
        });
        mCardTabMetrics = new OverviewCardTabMetrics(new OverviewCardTabMetrics.Host() {
            @NonNull
            @Override
            public Resources resources() {
                return mHost.getResources();
            }
            @Nullable
            @Override
            public TabStripMetrics.Ops tabs() {
                return mHost.getTabsStripOps();
            }
        });
        mCardBinder = new OverviewCardBinder(new OverviewCardBinder.Host() {
            @NonNull
            @Override
            public TermuxColorSchemeManager colors() {
                return mHost.getColorSchemeManager();
            }
            @NonNull
            @Override
            public Context context() {
                return mHost.getContext();
            }
            @NonNull
            @Override
            public String getString(int resId, Object... formatArgs) {
                return mHost.getString(resId, formatArgs);
            }
            @NonNull
            @Override
            public Resources resources() {
                return mHost.getResources();
            }
            @Override
            public boolean isSchemeLight() {
                return mHost.isCachedSchemeLight();
            }
            @Override
            public int floatingButtonStroke() {
                return mHost.getFloatingButtonStroke();
            }
            @Override
            public int cardStrokeWidth() {
                return mCardStrokeWidth;
            }
            @Override
            public float activeTerminalHighlight() {
                return mActiveTerminalHighlight;
            }
        }, mCardTabMetrics);
        mAddButtonMorph = new OverviewAddButtonMorphController(host, mViews.addButton);
        mAddButtonHover = new AddButtonHoverController(
                new AddButtonHoverController.Host() {
                    @Nullable
                    @Override
                    public ImageButton button() {
                        return mViews.addButton;
                    }
                    @NonNull
                    @Override
                    public Resources resources() {
                        return mHost.getResources();
                    }
                    @Override
                    public boolean isSchemeLight() {
                        return mHost.isCachedSchemeLight();
                    }
                    @Override
                    public boolean canHover() {
                        return isAddButtonHoverTarget();
                    }
                    @Override
                    public boolean isButtonHiding() {
                        return mAddButtonVisibility.isHiding();
                    }
                    @Override
                    public boolean isSelectionArmed() {
                        return mGestureSelectionArmed;
                    }
                    @Override
                    public void performHoverFeedback() {
                        if (mViews.addButton != null) {
                            TerminalHapticFeedback.performTick(mViews.addButton);
                        }
                    }
                });
        mAddButtonVisibility = new AddButtonVisibilityController(
                new AddButtonVisibilityController.Host() {
                    @Nullable
                    @Override
                    public ImageButton button() {
                        return mViews.addButton;
                    }
                    @Override
                    public boolean isShowing() {
                        return mShowing;
                    }
                    @Override
                    public boolean isAtSessionLimit() {
                        return SessionOverviewController.this.isAtSessionLimit();
                    }
                    @Override
                    public boolean isTabAddButtonMorphOpening() {
                        return mTabAddFlight.isMorphOpening();
                    }
                    @Override
                    public void cancelAddButtonMorph() {
                        mAddButtonMorph.cancel();
                    }
                    @Override
                    public void resetAddButtonHover() {
                        mAddButtonHover.reset();
                    }
                    @Override
                    public void stopAutoScroll() {
                        SessionOverviewController.this.stopAutoScroll();
                    }
                });
        mPreviewScheduler = new OverviewPreviewScheduler(mRasterizer,
                new OverviewPreviewScheduler.Host() {
                    @NonNull
                    @Override
                    public List<SessionOverviewCardView.Card> cards() {
                        return mCards;
                    }
                    @Override
                    public boolean isShowing() {
                        return mShowing;
                    }
                    @Override
                    public boolean isActivityStopped() {
                        return mActivityStopped;
                    }
                    @Override
                    public boolean isPreviewBlocked() {
                        return mPendingClosingCard != null || mClosingTransition != null;
                    }
                    @Nullable
                    @Override
                    public SessionOverviewCardView.Card addTabFlightCard() {
                        return mAddTabFlight.card();
                    }
                    @Nullable
                    @Override
                    public SessionOverviewGridView grid() {
                        return mViews.grid;
                    }
                    @Nullable
                    @Override
                    public ScrollView scrollView() {
                        return mViews.scrollView;
                    }
                    @Override
                    public int cardWidth() {
                        return mCardWidth;
                    }
                    @Override
                    public int cardHeight() {
                        return mCardHeight;
                    }
                    @Override
                    public long previewIntervalMs() {
                        return mPreviewIntervalMs;
                    }
                    @Nullable
                    @Override
                    public GridRaster gridRaster() {
                        return mGridRaster;
                    }
                    @Override
                    public int previewTextSizeDp() {
                        return SessionOverviewController.this.previewTextSizeDp();
                    }
                    @Override
                    public float previewDensity() {
                        return SessionOverviewController.this.previewDensity();
                    }
                    @NonNull
                    @Override
                    public Typeface previewTypeface() {
                        return SessionOverviewController.this.previewTypeface();
                    }
                    @Override
                    public boolean stretchGlyphGridEnabled() {
                        return SessionOverviewController.this.stretchGlyphGridEnabled();
                    }
                    @Override
                    public int backgroundTransparency() {
                        return SessionOverviewController.this.previewBackgroundTransparency();
                    }
                    @Override
                    public int scrollTopRow(@NonNull TerminalSession session) {
                        return SessionOverviewController.this.scrollTopRow(session);
                    }
                });
        mInsetsController = new OverviewInsetsController(new OverviewInsetsController.Host() {
            @Nullable
            @Override
            public FrameLayout overlay() {
                return mViews.overlay;
            }
            @Nullable
            @Override
            public SessionOverviewGridView grid() {
                return mViews.grid;
            }
            @Nullable
            @Override
            public ViewGroup rootView() {
                return mViews.rootView;
            }
            @Nullable
            @Override
            public Window window() {
                return mHost.getWindow();
            }
            @Override
            public boolean isSchemeLight() {
                return mHost.isCachedSchemeLight();
            }
        });
        mTabAddFlight = new OverviewTabAddButtonFlightController(
                new OverviewTabAddButtonFlightController.Host() {
                    @Override
                    public boolean isShowing() {
                        return mShowing;
                    }
                    @Override
                    public boolean isAtSessionLimit() {
                        return SessionOverviewController.this.isAtSessionLimit();
                    }
                    @Override
                    public boolean isTabPanelAtBottom() {
                        return mHost.isTabPanelAtBottom();
                    }
                    @Override
                    public boolean isTextInputToggleButtonEnabled() {
                        return mHost.isTextInputToggleButtonEnabled();
                    }
                    @Override
                    public boolean isAddButtonMorphPrepared() {
                        return mAddButtonMorph.isPrepared();
                    }
                    @Override
                    public boolean isAddButtonHiding() {
                        return mAddButtonVisibility.isHiding();
                    }
                    @Nullable
                    @Override
                    public ImageButton addButton() {
                        return mViews.addButton;
                    }
                    @Nullable
                    @Override
                    public View contentArea() {
                        return mViews.contentArea;
                    }
                    @Nullable
                    @Override
                    public View tabButton() {
                        return mViews.newSessionTabButton;
                    }
                    @Nullable
                    @Override
                    public View inputPanel() {
                        return mViews.inputPanel;
                    }
                    @NonNull
                    @Override
                    public Context context() {
                        return mHost.getContext();
                    }
                    @NonNull
                    @Override
                    public Resources resources() {
                        return mHost.getResources();
                    }
                    @Override
                    public int buttonText() {
                        return mHost.getButtonText();
                    }
                    @Override
                    public int buttonBg() {
                        return mHost.getButtonBg();
                    }
                    @Override
                    public int floatingButtonFill() {
                        return mHost.getFloatingButtonFill();
                    }
                    @Override
                    public int floatingButtonStroke() {
                        return mHost.getFloatingButtonStroke();
                    }
                    @Override
                    public boolean isCachedSchemeLight() {
                        return mHost.isCachedSchemeLight();
                    }
                    @Override
                    public void cancelHideAddButton() {
                        mAddButtonVisibility.cancelHide();
                    }
                    @Override
                    public void setAddButtonVisible(boolean visible) {
                        mAddButtonVisibility.setVisible(visible);
                    }
                    @Override
                    public void showAddButton() {
                        mAddButtonVisibility.show();
                    }
                    @Override
                    public void resetAddButtonHover() {
                        mAddButtonHover.reset();
                    }
                    @Override
                    public void syncAddButtonMorphTranslation() {
                        mAddButtonMorph.syncTranslation();
                    }
                });
        mAddTabFlight = new OverviewAddTabFlightController(
                new AddTabFlightHost());
        mTerminalAddFlight = new OverviewTerminalAddFlightController(
                new TerminalAddFlightHost(), mAddTabFlight);
        reloadDimensions();
        updateOverviewBackdropAlpha();
        mAutoScrollBandPx = TermuxActivityUtils.dpToPx(
                mHost.getContext(), SessionOverviewReorderMath.AUTO_SCROLL_BAND_DP);
        mAutoScrollMaxStepPx = TermuxActivityUtils.dpToPx(
                mHost.getContext(), SessionOverviewReorderMath.AUTO_SCROLL_MAX_STEP_DP);
        mDragController = mViews.grid != null
                ? new SessionOverviewDragController(mViews.grid,
                mViews.scrollView instanceof SessionOverviewScrollView
                        ? (SessionOverviewScrollView) mViews.scrollView : null,
                new SessionOverviewDragController.Host() {
                    @Override
                    public boolean canStartDrag(@NonNull SessionOverviewCardView card) {
                        return canStartCardDrag(card);
                    }

                    @Override
                    public void onReorderCommitted(int fromIndex, int toIndex,
                                                   @NonNull List<SessionOverviewCardView> orderedCards) {
                        commitReorder(fromIndex, toIndex, orderedCards);
                    }
                })
                : null;
        mLayoutTransition = mViews.grid != null
                ? new SessionOverviewLayoutTransitionController(mViews.grid,
                        mViews.scrollView instanceof SessionOverviewScrollView
                                ? (SessionOverviewScrollView) mViews.scrollView : null)
                : null;
        wireOverviewListeners();
    }

    /** Whether a press on this card may start a reorder drag right now. */
    private boolean canStartCardDrag(@NonNull SessionOverviewCardView card) {
        if (isDragBlockedByState() || !isDragGridReady()) {
            return false;
        }
        final SessionOverviewCardView.Card found = findCardByRoot(card);
        if (found == null || found.render.closing || found.views.root.isSettling()) {
            return false;
        }
        final TermuxService service = mHost.getTermuxService();
        return service != null && service.getIndexOfSession(found.model.session) >= 0;
    }

    private boolean isDragBlockedByState() {
        if (!mShowing || mTransition != null) {
            return true;
        }
        return mClosingTransition != null || mPendingClosingCard != null
                || mClosingCardAnimation != null;
    }

    private boolean isDragGridReady() {
        return mViews.grid != null && mCards.size() >= 2
                && mViews.grid.getChildCount() == mCards.size();
    }

    /** Wire the view listeners the controller owns for the lifetime of the activity. */
    private void wireOverviewListeners() {
        wireOverlayListeners();
        wireScrollViewListeners();
        wireGridListeners();
        wireTabPanelListeners();
    }

    private void wireOverlayListeners() {
    if (mViews.overlay != null) {
        // The window/decor background is the backdrop. Keeping the overlay transparent lets
        // the wallpaper and its system blur stay visible while the live content is hidden.
        mViews.overlay.setBackgroundColor(Color.TRANSPARENT);
        mViews.overlay.setOnClickListener(v -> hide());
        mViews.overlay.setVisibility(View.GONE);
    }
    }

    private void wireScrollViewListeners() {
    if (mViews.scrollView != null) {
        // Taps on a card are consumed by the card; taps in the gaps reach the scroll view and
        // close the overview, matching the old "tap outside a card" behaviour.
        mViews.scrollView.setOnClickListener(v -> hide());
        if (mViews.scrollView instanceof SessionOverviewScrollView) {
            final SessionOverviewScrollView overviewScrollView =
                    (SessionOverviewScrollView) mViews.scrollView;
            final SessionOverviewLayoutTransitionController layoutTransition = mLayoutTransition;
            overviewScrollView.setOnScrollListener(scrollY -> mPreviewScheduler.onScrolled());
            overviewScrollView.setOnContentClampListener((before, after) -> {
                if (layoutTransition != null) {
                    layoutTransition.onContentClamped(before, after);
                }
            });
            overviewScrollView.setOnTouchDownListener(() -> {
                // The gesture takes ownership of the viewport: land the structural plan,
                // stop a reveal settle, and cancel a reveal that was waiting for layout.
                if (layoutTransition != null) {
                    layoutTransition.finishNow();
                }
                overviewScrollView.finishContentTransition();
                mPendingRevealCard = null;
                mPendingRevealAttempts = 0;
            });
        }
    }
    }

    private void wireGridListeners() {
    if (mViews.grid != null) {
        mViews.grid.setOnGridLayoutListener(layout -> {
            if (mDragController != null && mDragController.isActive()) {
                mDragController.cancelForModelChange();
            }
            mCardWidth = layout.cardWidth;
            mCardHeight = layout.cardHeight;
            if (!mShowing) {
                return;
            }
            scrollToActiveCard();
            // One render request per traversal: the layout listener below owns dirty marking.
        });
        // onGridLayoutListener above fires only when the slot dimensions or grid dimensions
        // change. A deletion can move a dirty card into the viewport without a scroll event,
        // so every real layout pass also rechecks bitmap size and requests one render pass.
        mViews.grid.addOnLayoutChangeListener((view, left, top, right, bottom,
                                         oldLeft, oldTop, oldRight, oldBottom) -> {
            if (!mShowing || mActivityStopped) {
                return;
            }
            // The slot size is known only after the first layout pass. Recompute the
            // natural-metric raster instead of keeping the aspect fallback forever.
            updateGridAspect();
            mPreviewScheduler.markResizedDirty();
            mPreviewScheduler.requestVisible();
            // A rebuild can replace the cards under the opening gesture. The grid is ready
            // again only after this pass; the gesture itself stays active across the rebuild.
            if (!mRestoreScrollOnOpen) {
                onOpeningGridReady();
            }
        });
    }
    }

    private void wireTabPanelListeners() {
    final TabPanelLayout tabPanel = mViews.tabPanel;
    if (tabPanel != null) {
        tabPanel.setListener(new TabPanelLayout.Listener() {
            @Override
            public boolean canOpenOverview() {
                return !mShowing && hasSessions();
            }

            @Override
            public boolean opensOnSwipeDown() {
                return !mHost.isTabPanelAtBottom();
            }

            @Override
            public void onOverviewRequested() {
                // Start the gesture before show(): the keyboard hand-off can defer the grid
                // build, and the release must stay owned across that gap.
                beginOpeningGesture();
                if (!show()) {
                    cancelOpeningGesture();
                }
            }

            @Override
            public void onOverviewGestureHover(float windowX, float windowY) {
                updateGestureHover(windowX, windowY);
            }

            @Override
            public void onOverviewGestureCancelled() {
                if (mOpeningPreparation.isPending()) {
                    cancelOpeningPreparation(true);
                }
                cancelOpeningGesture();
            }

            @Override
            public void onOverviewGestureReleased(float windowX, float windowY) {
                selectTargetUnderFinger(windowX, windowY);
            }
        });
    }
    }

    public boolean isShowing() {
        return mShowing;
    }
    /** Cancel a pending or running pencil/plus flight after the window stops drawing. */
    public void cancelAddButtonMorph() {
        mAddButtonMorph.cancel();
    }
    /** Whether the opening morph still holds the pencil at full opacity for its first frame. */
    public boolean isAddButtonMorphHoldingPencil() {
        return mAddButtonMorph.isPencilHeldForOpening();
    }
    /** Whether a closing flight currently owns the toggle's pixels. */
    public boolean isAddButtonReturnMorphActive() {
        return mAddButtonMorph.isReturnMorphActive();
    }
    /**
     * Re-apply the stretched-glyph-grid setting while the overview is visible.
     *
     * <p>The setting changes both the card policy and the preview mapping: on, cards fill their
     * grid slots; off, the historical natural-size cards and their centring are restored. A
     * flight captured the old mapping, so leave it alone until it lands; the next layout/show
     * will pick up the new value.</p>
     */
    public void onStretchGlyphGridChanged() {
        if (!mShowing || mActivityStopped || mViews.grid == null) {
            return;
        }
        if (mTransition != null || mClosingTransition != null || mPendingClosingCard != null) {
            mStretchGridRefreshPending = true;
            return;
        }
        mStretchGridRefreshPending = false;
        updateGridAspect();
        mPreviewScheduler.scheduleAll();
    }

    /** Land a setting change that arrived while a flight owned the old card geometry. */
    private void applyPendingStretchGridRefresh() {
        if (!mStretchGridRefreshPending) {
            return;
        }
        mStretchGridRefreshPending = false;
        onStretchGlyphGridChanged();
    }

    /** Called by the activity before a configuration-change recreate destroys this controller. */
    public static void saveForActivityRecreate(@NonNull SessionOverviewController controller) {
        sRestoreOverviewAfterRecreate = true;
        sRecreateScrollY = controller.mRememberedScrollY;
    }

    /**
     * Reopen the overview in the recreated activity. The service may still be connecting on the
     * first resume, so retry on the UI thread for a short while instead of losing the request.
     */
    public void restoreAfterActivityRecreate() {
        if (!sRestoreOverviewAfterRecreate || mRestoreAfterRecreatePosted) {
            return;
        }
        mRestoreAfterRecreatePosted = true;
        final int savedScrollY = sRecreateScrollY;
        final View decor = mHost.getWindow() != null
                ? mHost.getWindow().getDecorView() : null;
        if (decor == null) {
            mRestoreAfterRecreatePosted = false;
            return;
        }

        final Runnable attempt = new Runnable() {
            private int mAttempts;

            @Override
            public void run() {
                if (mShowing) {
                    sRestoreOverviewAfterRecreate = false;
                    sRecreateScrollY = -1;
                    mRestoreAfterRecreatePosted = false;
                    return;
                }
                if (mRememberedScrollY < 0) {
                    mRememberedScrollY = savedScrollY;
                }
                if (show()) {
                    sRestoreOverviewAfterRecreate = false;
                    sRecreateScrollY = -1;
                    mRestoreAfterRecreatePosted = false;
                    return;
                }
                if (++mAttempts < MAX_RESTORE_ATTEMPTS) {
                    decor.postDelayed(this, 50L);
                } else {
                    sRestoreOverviewAfterRecreate = false;
                    sRecreateScrollY = -1;
                    mRestoreAfterRecreatePosted = false;
                }
            }
        };
        decor.post(attempt);
    }

    /** The overlay view, used by the activity's touch tracking so a tap cannot close the panel. */
    @Nullable
    public View getView() {
        return mViews.overlay;
    }

    /** True once the service cannot accept another session. */
    private boolean isAtSessionLimit() {
        final TermuxService service = mHost.getTermuxService();
        return service != null
                && service.getTermuxSessionsSize() >= TermuxAppConstants.MAX_SESSIONS;







    }

    // ── Add-session flight from the overview "+" button ─────────────────────

    /** True while an add-session flight is armed or running. */
    private boolean isAddTabFlightActive() {
        return mAddTabFlight.isActive();
    }

    /**
     * Capture the add-button rect, hide the real button and install a ghost before a session is
     * created. Returns false when the normal append reveal should be used.
     */
    public boolean prepareAddTabFlight() {
        return mAddTabFlight.prepare();
    }
    /** Called after the synchronous session-creation call. */
    public void finishAddTabRequest() {
        mAddTabFlight.finishRequest();
    }

    /** Start the 300 ms morph once the real card is laid out and rendered. */
    private void beginAddTabFlight(@NonNull SessionOverviewCardView.Card card) {
        if (mTerminalAddFlight.isPending()) {
            beginTerminalAddFlight(card);
            return;
        }
        mAddTabFlight.begin(card);
    }
    /** Keep a flight card hidden; surviving cards still animate from old centres. */
    private static void prepareFlightCard(@NonNull SessionOverviewCardView.Card card) {
        OverviewAddTabFlightController.prepareCard(card);
    }
    private void postAddTabFlightTimeout() {
        mAddTabFlight.postTimeout();
    }

    /** Drop a pending/running add-session flight without leaving a ghost or hidden button. */
    private void cancelAddTabFlight(boolean restoreButton, boolean animateRestore) {
        mAddTabFlight.cancel(restoreButton, animateRestore);
    }

    // ── Release over the add button → new terminal ──────────────────────────

    /** True while the source ghost is waiting for the new card or the closing hand-off. */
    private boolean isTerminalAddFlightActive() {
        return mTerminalAddFlight.isActive();
    }

    /** Cancel whichever add-card flight owns {@code flightCard}. */
    private void cancelCardFlight(boolean restoreButton, boolean animateRestore) {
        if (mTerminalAddFlight.isActive()) {
            mTerminalAddFlight.cancel(restoreButton, animateRestore);
        } else {
            cancelAddTabFlight(restoreButton, animateRestore);
        }
    }

    /**










     * Hand the laid-out new card to the normal closing expansion. The source ghost stays in the
     * overlay, above the terminal ghost, until the first quarter of the flight has elapsed.
     */
    private void beginTerminalAddFlight(@NonNull SessionOverviewCardView.Card card) {
        if (!mTerminalAddFlight.isPending() || mAddTabFlight.card() != card) {
            return;
        }
        if (!card.views.root.isAttachedToWindow() || card.views.root.getWidth() <= 0
                || card.views.root.getHeight() <= 0 || !mCards.contains(card)) {
            mTerminalAddFlight.cancel(true, true);
            return;
        }
        mTerminalAddFlight.removeTimeout();
        mTerminalAddFlight.setCard(card);
        mAddTabFlight.detachCard();
        final OverviewTerminalAddFlightController.Source source = mTerminalAddFlight.source();
        if (source == null) {
            mTerminalAddFlight.cancel(true, true);
            return;
        }
        final LiftStart liftStart = new LiftStart(
                source.visualRect, source.scaleX, source.buttonAlpha,
                source.elevationPx, source.shadowColor, source);
        mTerminalAddFlight.setHandedOff(true);
        if (!selectSession(card.model.session, liftStart)) {
            mTerminalAddFlight.setHandedOff(false);
            mTerminalAddFlight.cancel(true, true);
        }
    }

    private void cancelTerminalAddFlight(boolean restoreButton, boolean animateRestore) {
        mTerminalAddFlight.cancel(restoreButton, animateRestore);
    }
    private void postTerminalAddTimeout() {
        mTerminalAddFlight.postTimeout();
    }
    private void removeTerminalAddTimeout() {
        mTerminalAddFlight.removeTimeout();
    }

    /**
     * Release the pre-add card centres held for the add-button closing.
     *
     * <p>The grid's layout has already reflowed to the post-add slot geometry; only the card
     * translations keep the old snapshot on screen. The closing cleanup resets those
     * translations while the grid is invisible. If the flight is aborted while the overview
     * is still visible, settle them into the new layout so the grid stays interactive.</p>
     */
    private void releaseTerminalAddGridHold(boolean settle) {
        if (!mTerminalAddGridHeld) {
            return;
        }
        mTerminalAddGridHeld = false;
        if (!settle) {
            for (SessionOverviewCardView.Card card : mCards) {
                card.views.root.animate().cancel();
                card.views.root.setTranslationX(0f);
                card.views.root.setTranslationY(0f);
            }
            // The closing cleanup is the last owner of the held snapshot. Any structural offset
            // that was part of that snapshot must be dropped with the translations.
            if (mViews.scrollView instanceof SessionOverviewScrollView) {
                ((SessionOverviewScrollView) mViews.scrollView).finishContentTransition();
            }
            return;
        }

        // The abort leaves the grid at the post-add layout with the old snapshot held by card
        // translations. Hand those translations to the same structural coordinator so the
        // abort settles with the normal 160 ms card-only path instead of a second animator.
        if (mLayoutTransition != null && !mCards.isEmpty()) {
            final int count = mCards.size();
            final List<View> views = new ArrayList<>(count);
            final float[] fromX = new float[count];
            final float[] fromY = new float[count];
            final float[] targetX = new float[count];
            final float[] targetY = new float[count];
            for (int i = 0; i < count; i++) {
                final View root = mCards.get(i).views.root;
                root.animate().cancel();
                views.add(root);
                fromX[i] = root.getLeft() + root.getWidth() / 2f + root.getTranslationX();
                fromY[i] = root.getTop() + root.getHeight() / 2f + root.getTranslationY();
                targetX[i] = root.getLeft() + root.getWidth() / 2f;
                targetY[i] = root.getTop() + root.getHeight() / 2f;
            }
            mLayoutTransition.seed(views, fromX, fromY, targetX, targetY,
                    mViews.scrollView != null ? mViews.scrollView.getScrollY() : 0, false);
            return;
        }
        for (SessionOverviewCardView.Card card : mCards) {
            card.views.root.animate().cancel();
            card.views.root.setTranslationX(0f);
            card.views.root.setTranslationY(0f);
        }
    }





































    private boolean hasSessions() {
        TermuxService service = mHost.getTermuxService();
        return service != null && service.getTermuxSessionsSize() > 0;
    }

    /**
     * The background the active terminal is actually painting, not the static scheme colour: a
     * shell can repaint it with OSC 4/11 while the overview is open. The scheme is only a
     * fallback for the moment before a session is attached.
     */
    private int terminalBackgroundColor() {
        final TerminalSession session = mHost.getCurrentSession();
        final TerminalEmulator emulator = session != null ? session.getEmulator() : null;
        if (emulator != null) {
            return emulator.mColors.mCurrentColors[TextStyle.COLOR_INDEX_BACKGROUND];
        }
        return mHost.getColorSchemeManager().getSchemeBackground();
    }

    /**
     * Paint the window surface behind the overview at rest. With the wallpaper visible the
     * backdrop transparency is the terminal's plus 20 percentage points; each card still supplies
     * the terminal background at the configured alpha. During a flight the animator owns this
     * colour, so a
     * change here only updates its destination.
     */
    private void applyOverviewBackground() {
        updateOverviewBackdropAlpha();
        final int target = terminalBackgroundColor();
        mOverlayBackgroundColor = target;
        final int backdrop = overviewBackdropColor(target);
        final Transition opening = mTransition;
        if (opening != null && opening.backgroundTransition) {
            // The opening flight owns the decor colour. Update its destination, but let the
            // animator paint the next frame instead of jumping to it now.
            opening.backgroundEnd = backdrop;
        } else if (mClosingTransition == null && !mOpeningBackgroundPending) {
            // show() is still assembling the first frame: leave the normal terminal background
            // in place until the opening transition takes over. Otherwise a palette callback in
            // this window would paint the more transparent backdrop before frame one.
            mHost.applyOverviewWindowBackground(backdrop);
        }
        // The navigation bar belongs to the overview window too, whatever the status-bar
        // extension state: make it transparent on every entry, not only when the status bar is
        // extended. hide() restores the scheme colours through applySchemeColors().
        mInsetsController.applyNavigation(target);
        if (mInsetsController.isStatusBarExtended()) {
            mInsetsController.applyStatus(target);
        }




    }

    /**
     * Open the overview and take focus. Returns false when there is no session to show or the
     * views are not available (e.g. during an interrupted activity start).
     */
    public boolean show() {
        if (mShowing || mOpeningPreparation.isPending()
                || mViews.overlay == null || mViews.grid == null) {
            return false;
        }
        mActivityStopped = false;
        refreshPreviewThrottleInterval();
        refreshActiveTerminalHighlightPreference();
        TermuxService service = mHost.getTermuxService();
        if (service == null || service.getTermuxSessionsSize() == 0) {
            return false;
        }

        // The transient tab strip belongs to the terminal, not the grid. Hide it before the
        // overview captures sibling alphas so its closing restore cannot bring a stale strip back.
        mHost.onSessionOverviewOpening();
        mFocusController.capture();
        if (mFocusController.hadIme() && beginOpeningPreparation()) {
            return true;
        }
        return showNow(service);
    }

    /**
     * Hide the IME before the source pixels are captured.
     *
     * <p>While the keyboard is up, an {@code adjustResize} window gives the terminal a shorter
     * view. The overview grid, however, is sized for the window without the keyboard. Capturing
     * the flight at that point animates a compressed terminal into a full-size card, and the live
     * terminal then jumps when the keyboard is gone. This phase keeps the live terminal visible,
     * asks the IME to hide, and waits for the real layout that follows. Only then does
     * {@link #showNow(TermuxService)} create the opening frame.</p>
     *
     * <p>The wait is event-driven: a layout listener on the active terminal and the activity's
     * IME callback both call {@link ImeOpeningPreparation#tryFinish()}. There is no timer and no
     * arbitrary delay.</p>
     *
     * @return true when the opening is pending and the terminal is not full size yet
     */
    private boolean beginOpeningPreparation() {
        if (!mOpeningPreparation.begin()) {
            return false;
        }

        // Mark the overview as showing before dismissing popups or hiding the keyboard. Those
        // calls produce focus/IME churn, and the activity must treat that churn as part of this
        // transition instead of as a user closing the input panel. The live terminal remains
        // visible during the wait; only the frame is deferred.
        mOpeningBackgroundPending = true;
        mShowing = true;
        mAddButtonVisibility.cancelHide();
        mHost.dismissAutoCompleteSuggestions();
        mHost.dismissMessageHistoryPopup();
        final View focused = mHost.getCurrentFocus();
        KeyboardUtils.hideSoftKeyboard(mHost.getContext(), focused != null ? focused : mViews.overlay);
        // The keyboard may already have finished hiding while this method was running. Check the
        // settled state once instead of waiting for a layout callback that has already fired.
        // This call may even complete the opening immediately; the request was accepted either
        // way, and the caller must arm gesture selection for the grid it is about to show.
        mOpeningPreparation.tryFinish();
        return true;
    }

    private void finishOpeningPreparation() {
        final TermuxService service = mHost.getTermuxService();
        if (service == null || service.getTermuxSessionsSize() == 0 || mActivityStopped) {
            cancelOpeningPreparation(true);
            return;
        }
        showNow(service);
    }

    /**
     * Activity callback for the IME hand-off that runs while {@link #show()} waits for the
     * terminal's full-size layout. The layout listener covers the size change; this covers the
     * case where the terminal was already laid out and only the inset state changed.
     */
    public void onImeVisibilityChangedForOverview(boolean imeVisible) {
        mOpeningPreparation.onImeVisibilityChanged(imeVisible);
    }

    /**
     * Abort an opening that has not reached {@link #showNow(TermuxService)} yet. Nothing of the
     * overview has been shown or moved in this phase, so there is no grid state to unwind; only
     * the focus/IME hand-off has to be reversed.
     */
    private void cancelOpeningPreparation(boolean restoreFocus) {
        if (!mOpeningPreparation.isPending() && !mShowing) {
            return;
        }
        mOpeningPreparation.cancel();
        cancelOpeningGesture();
        mShowing = false;
        mOpeningBackgroundPending = false;
        mHost.applySchemeColors();
        if (restoreFocus) {
            mFocusController.restorePreviousFocus();
        } else {
            mFocusController.clear();
        }
        // An aborted opening never showed the grid, but the strip was hidden as part of the
        // attempt; restore it through the normal reveal path.
        mHost.onSessionOverviewClosed(false);
    }

    private void installOpeningAddButton() {
        if (isAtSessionLimit()) {
            // Nothing can be added, so there is no pencil to take over and no plus to reveal.
            mAddButtonMorph.cancel();
            mHost.releaseOverviewOpeningLift();
            mTabAddFlight.cancel();
            mAddButtonVisibility.setVisible(false);
            return;
        }
        mAddButtonVisibility.setVisible(true);
        final boolean morphStarted = mAddButtonMorph.start(mViews.addButton);
        if (!morphStarted) {
            if (mTabAddFlight.morphsIntoAddButton() && mTabAddFlight.ghost() != null) {
                // There is no pencil, but the strip + is on screen. Keep the destination laid
                // out and invisible until the morphed ghost lands on it.
                mTabAddFlight.armAddButton();
            } else {
                // No flight source either. Reveal the resting plus with the same grow-and-fade
                // used when a tab closes below the session limit.
                mAddButtonVisibility.show();
            }
        }
        // With a pencil, this waits out the same panel fade as the morph. Without one, the strip
        // + either lands as the real overview button or follows the plain reveal.
        mTabAddFlight.startOpening(morphStarted);
    }

    private void installOpeningTransition(@Nullable Transition transition) {
        if (transition == null) {
            return;
        }
        mTransition = transition;
        installTransitionVisuals(transition);
        mViews.grid.post(mStartTransitionRunnable);
        // Hard fallback for a grid that never reports a usable layout (for example a window that
        // is still being attached): never leave the flight stuck before its first frame. Owned by
        // the transition so cleanup can remove it before it ever fires.
        transition.startFallback = () -> {
            if (mTransition == transition && mShowing && !transition.started) {
                startTransition(transition);
            }
        };
        mViews.overlay.postDelayed(transition.startFallback, 400L);
    }

    private void abortEmptyOpening(@Nullable Transition transition) {
        mOpeningBackgroundPending = false;
        mShowing = false;
        setPtySizeClaimsSuspended(false);
        cancelOpeningGesture();
        releaseCards();
        trimRendererCaches();
        clearOpeningGridHandoff(transition != null ? transition.session : null);
        discardTransition(transition);
        mHost.cancelExtraKeysPanelOverview();
        mAnimatedExtraKeysPanel = null;
        mAddButtonMorph.cancel();
        mHost.releaseOverviewOpeningLift();
        mTabAddFlight.cancel();
        mHost.restoreTextInputPanelAfterOverview(true);
        mHost.updateToggleTextInputButtonIcon();
        mAddButtonVisibility.setVisible(false);
        // applyOverviewBackground() changed the window colour before the card list turned out
        // to be empty; put the normal scheme background back.
        mHost.applySchemeColors();
        // The keyboard was already hidden above; restore the state we interrupted.
        mFocusController.restorePreviousFocus();
    }

    private boolean showNow(@NonNull TermuxService service) {
        // Create the live terminal frame and capture the visible tab rectangles after the
        // keyboard has been dismissed: those are the pixels the user will see when the overview
        // starts, and they are the only honest source for the flight. The grid targets are read
        // later, every frame.
        final Transition transition = prepareTransition(service);

        // Mark the overview as showing before dismissing popups or hiding the keyboard. Those
        // calls produce focus/IME churn, and the activity must treat that churn as part of this
        // transition instead of as a user closing the input panel. Until the opening transition
        // owns the decor, keep the normal terminal background in place: callbacks in this window
        // must not repaint the more transparent overview backdrop under the first frame.
        mOpeningBackgroundPending = true;
        mShowing = true;
        // The live pages are hidden from here on, and the overview will publish its own font grid
        // to the sessions. Do not let a pager rebind during a card reorder claim the pty back.
        setPtySizeClaimsSuspended(true);
        // A quick close/reopen can still have the previous shrink-and-fade in flight. Drop it
        // before the new opening decides between the pencil morph and the plain reveal.
        mAddButtonVisibility.cancelHide();
        mHost.dismissAutoCompleteSuggestions();
        mHost.dismissMessageHistoryPopup();
        // Capture the always-on extra-keys panel before the input panel hide changes which
        // bottom strip is visible. It gets a slide-and-fade of its own; every other live view
        // is still hidden in one frame.
        mAnimatedExtraKeysPanel = mHost.prepareExtraKeysPanelForOverview();
        final View focused = mHost.getCurrentFocus();
        // The input panel floats above the terminal with its own elevation, so it would punch
        // through the overview. Hide it for the duration of the overview, but save its
        // text/caret and leave the per-session visibility/focus memory intact: this is the same
        // preserve-and-restore contract a session switch uses.
        // Place the add button at its post-panel-hide rest position, then capture the floating
        // pencil: the add button will start from the pencil and replace its glyph while the
        // overview opens.
        mAddButtonMorph.prepareForOverview();
        mAddButtonMorph.prepare();
        // Replace the visible strip + with a ghost before the live strip is faded out. Its slot
        // is then empty in the strip copies and only the flying copy paints.
        mTabAddFlight.prepare(false);
        mHost.hideTextInputPanelForOverview();
        KeyboardUtils.hideSoftKeyboard(mHost.getContext(),
                focused != null ? focused : mViews.overlay);
        // The card is the terminal, not the whole content area. Match the terminal grid before
        // the first measure so the opening flight already has exact thumbnail targets. The
        // window surface fades from the live terminal alpha to the +20-point overview alpha;
        // the decor cut-out under the flying terminal keeps those two layers from stacking.
        final int backgroundStart = mHost.getWindowBackgroundColor();
        applyOverviewBackground();
        if (transition != null) {
            // Restore the live tint for the first frame. The hole installed with the ghost
            // removes it exactly under the terminal frame, which already carries the same
            // alpha itself.
            mHost.applyWindowBackgroundColor(backgroundStart);
            transition.backgroundStart = backgroundStart;
            transition.backgroundEnd = overviewBackdropColor(mOverlayBackgroundColor);
            transition.backgroundTransition = true;
            if (transition.frame != null) {
                // The flight starts with the live glyph pitch. Keep the active session on its
                // terminal grid until the midpoint, when the frame switches to the overview
                // pitch and the previews take over.
                mOpeningGridHandoffSession = transition.session;
            }
        }
        updateGridAspect();
        buildCards(service.getTermuxSessions());
        if (mCards.isEmpty()) {
            abortEmptyOpening(transition);
            return false;
        }

        // The overlay is transparent, so the live terminal, strip and controls must stop
        // painting for the duration of the overview. Their alpha is restored only after the
        // overlay is gone, otherwise they would flash through the grid on close.
        hideLiveContent();
        // Restore the position the user left last time as soon as the visible grid has a real
        // layout. The one-shot global listener below is the point where card bounds are fresh;
        // the posted call just covers a grid whose geometry is already cached.
        mRestoreScrollOnOpen = true;
        scheduleScrollRestoreAfterLayout();

        // Let the overlay paint behind the transparent system bars. The grid gets the insets as
        // padding, so its resting layout is unchanged while scrolled rows can pass under both
        // bars instead of disappearing behind them.
        mInsetsController.extend();
        if (mInsetsController.isStatusBarExtended()) {
            mInsetsController.applyStatus(mOverlayBackgroundColor);
        }
        mViews.overlay.setVisibility(View.VISIBLE);
        installOpeningAddButton();
        // The overlay is on screen, so the panel is no longer the user's live bottom strip.
        // Let it sink and fade behind the grid instead of vanishing on the first frame.
        mHost.startExtraKeysPanelHideForOverview();
        mViews.overlay.requestFocus();
        mViews.grid.requestLayout();
        mPreviewScheduler.scheduleAll();
        // The grid layout listener usually does this during the first traversal. Posting it as
        // well covers a reopening with the same session count, where the grid's cached geometry
        // means the listener may not fire again. Only mark the grid ready once the cards really
        // have bounds: a release that waited out the keyboard hand-off must not be hit-tested
        // against the zero-sized children that exist before the first layout pass.
        mViews.grid.post(() -> {
            scrollToActiveCard();
            if (isOpeningGridLaidOut()) {
                onOpeningGridReady();
            }
        });
        installOpeningTransition(transition);
        // The status-bar band fades out over the first half of the entry. Arm it as soon as the
        // overlay is installed: waiting for the flight's first frame leaves a window where an OSC
        // update could start the normal suppression fade early.
        mHost.beginOverviewProgressHide();
        // The transition now owns the decor (or there is none to animate). From here callbacks
        // may repaint the overview backdrop; before this point they would have poisoned the
        // first frame with its higher transparency.
        mOpeningBackgroundPending = false;
        return true;
    }

    /**
     * Close the overview because the user pressed Back. Back returns to the terminal that is
     * still active, so it uses the same card-to-terminal expansion as tapping that card in the
     * grid; snapping the grid away would make the two exits feel unrelated. The instant close
     * remains the fallback for states that cannot animate: the opening preparation before the
     * grid exists, an add-session flight that owns a card and the add button, a selection that
     * already owns the screen, and a current session with no card.
     */
    public void hideFromBack() {
        if (mOpeningPreparation.isPending() || isAddTabFlightActive() || isTerminalAddFlightActive()) {
            hide();
            return;
        }
        final TerminalSession current = mHost.getCurrentSession();
        if (current != null && selectSession(current, null)) {
            return;
        }
        hide();
    }

    /**
     * Close because the activity is leaving the foreground. The add button must not start a
     * return flight into a window that is about to stop drawing; {@code onStop} cancels it
     * anyway, but starting it first would flash the plus on its way out.
     */
    public void hideForActivityStop() {
        hide(false, false);
    }

    /** Close the overview and restore the focus target that was active when it opened. */
    public void hide() {
        hide(true);
    }

    /** Close without restoring focus, used while switching sessions or leaving the activity. */
    public void hide(boolean restoreFocus) {
        hide(restoreFocus, true);
    }

    private void hide(boolean restoreFocus, boolean animateAddButton) {
        hide(restoreFocus, animateAddButton, null);
    }

    /**
     * @param returnTargetSession session this close is switching to, so the add-button flight can
     *                            use its scrollbar state before the pager applies it; null means
     *                            the current session is staying
     */
    private void hide(boolean restoreFocus, boolean animateAddButton,
                      @Nullable TerminalSession returnTargetSession) {
        hide(restoreFocus, animateAddButton, returnTargetSession, false);
    }

    /**
     * @param tabPanelGhostHandedOff true when the closing transition drew a full-opacity copy of
     *                               the tab strip and is being removed in this close. The live
     *                               strip then takes over without another reveal fade.
     */
    private void hide(boolean restoreFocus, boolean animateAddButton,
                      @Nullable TerminalSession returnTargetSession,
                      boolean tabPanelGhostHandedOff) {
        if (!beginClose(restoreFocus, animateAddButton)) {
            return;
        }
        final boolean consumedAddButton = mTerminalAddConsumedClose;
        final boolean addButtonAlreadyReturning =
                isAddButtonAlreadyReturning(animateAddButton, consumedAddButton);
        mHost.restoreTextInputPanelAfterOverview(!consumedAddButton);
        hideOverlayAndRestoreInsets();
        prepareTabAddFlightForClose(animateAddButton, consumedAddButton);
        // The overview no longer owns the grid. Restore pty claims only for the session this
        // close is returning to: the selected card was already moved to the live grid at the
        // flight midpoint, while every other session must keep the overview grid until the pager
        // actually exposes its page. Do this while the live content is still transparent so the
        // reveal below already sees the final geometry.
        restorePtyClaims(returnTargetSession);
        // A page hidden under the overview may have missed repaints while it was not in the
        // pager's render window. Bring its display list up to date before alpha is restored, or
        // the first visible frame can still show the pre-overview terminal content.
        prepareLiveTerminalForReveal(returnTargetSession);
        // The overlay is gone, so the live content can paint again. The window background goes
        // back to the scheme colour after the content is restored, never before: a transparent
        // overview over live content would flash the terminal through the grid.
        restoreLiveContent();
        reassertActiveTerminalSize();
        mHost.showExtraKeysPanelAfterOverview();
        mAnimatedExtraKeysPanel = null;
        mHost.applySchemeColors();
        releaseCards();
        trimRendererCaches();
        mHost.updateToggleTextInputButtonIcon();
        finishAddButtonAfterClose(animateAddButton, consumedAddButton,
                addButtonAlreadyReturning, returnTargetSession);
        startTabAddClosingIfNeeded(animateAddButton, consumedAddButton);
        restoreFocusAfterClose(restoreFocus);
        mHost.onSessionOverviewClosed(tabPanelGhostHandedOff);
    }

    /**
     * Unwind the state owned by the open overview. Returns false when this close has nothing to
     * do, either because the opening never completed or because the overview is already hidden.
     */
    private boolean beginClose(boolean restoreFocus, boolean animateAddButton) {
        if (mOpeningPreparation.isPending()) {
            // The overview never became visible. Undo the focus/IME hand-off and leave the live
            // content untouched; none of the normal close path has any state to unwind.
            cancelOpeningPreparation(restoreFocus);
            return false;
        }
        if (!mShowing) {
            return false;
        }
        final boolean consumedAddButton = mTerminalAddConsumedClose;
        mOpeningBackgroundPending = false;
        cancelAddButtonFlights(animateAddButton, consumedAddButton);
        cancelOpeningGesture();
        cancelCardCloseAnimation();
        rememberScrollBeforeClose();
        cancelRunningTransitions();
        leaveResumeKeyboardMode();
        if (!restoreFocus) {
            // Hiding the focused overlay hands focus back to whatever the system chooses. That
            // hand-off must not be mistaken for a user focus change: a visible input panel would
            // otherwise be closed before the session switch has a chance to apply its own state.
            mHost.setSessionOverviewRestoringFocus(true);
        }
        // Restore the panel behind the still-visible overlay. The desired state is read from the
        // current session, not from a snapshot: closing the active card while the overview is
        // open can legitimately change which session owns the panel.
        mShowing = false;
        mStretchGridRefreshPending = false;
        if (animateAddButton) {
            // The strip copy is already in its final place. Lift the hidden floating controls to
            // that same height before restoring the input panel or starting the return flight.
            mHost.onSessionOverviewClosing();
        }
        if (!isAddButtonAlreadyReturning(animateAddButton, consumedAddButton)
                && !mAddButtonVisibility.isHiding()) {
            // Leave a running add-button hide alone: it already owns the button's alpha and
            // scale, and resetting those values here would make it flash at full size.
            mAddButtonMorph.cancel();
        }
        return true;
    }

    private void cancelAddButtonFlights(boolean animateAddButton, boolean consumedAddButton) {
        // A flight into a window that is about to stop drawing would only be cancelled by
        // onStop; put the real tab button back before the live content is restored.
        if (!animateAddButton) {
            mTabAddFlight.cancel();
        }
        // Drop any add-session flight; restore the button instantly so the existing closing
        // pencil morph can use it (no 160 ms grow competing with it). The consumed add-button
        // close has no button to restore: the terminal owns its pixels. Only call the restorers
        // when a flight actually owns the button: they make it VISIBLE unconditionally, and with
        // no flight to cancel the exit fade has already hidden it.
        if (consumedAddButton) {
            if (isTerminalAddFlightActive()) {
                cancelTerminalAddFlight(false, false);
            }
            if (isAddTabFlightActive()) {
                cancelAddTabFlight(false, false);
            }
            return;
        }
        if (isTerminalAddFlightActive()) {
            cancelTerminalAddFlight(true, false);
        }
        if (isAddTabFlightActive()) {
            cancelAddTabFlight(animateAddButton, false);
        }
    }

    private void rememberScrollBeforeClose() {
        // Keep the position the user left. If the opening restore has not run yet, the previous
        // remembered value is more truthful than the stale scroll offset still in the view.
        if (!mRestoreScrollOnOpen && mViews.scrollView != null) {
            mRememberedScrollY = mViews.scrollView.getScrollY();
        }
        mRestoreScrollOnOpen = false;
        mPendingRevealCard = null;
        clearScrollRestoreAfterLayout();
    }

    private void cancelRunningTransitions() {
        // The flight refers to cards and tabs that are about to disappear. Put everything back
        // in its final place before the overlay is hidden or the card list is released.
        cancelTransition();
        cancelPendingClosingSelection();
        cancelClosingTransition();
        if (mViews.scrollView instanceof SessionOverviewScrollView) {
            ((SessionOverviewScrollView) mViews.scrollView).finishContentTransition();
        }
        if (mLayoutTransition != null) {
            mLayoutTransition.finishNow();
        }
    }

    private void leaveResumeKeyboardMode() {
        // The resume path pre-empted the platform's window-focus IME show. Undo that mode before
        // the focus hand-off, or an explicit show after closing is ignored by the window's
        // ALWAYS_HIDDEN state.
        if (!mSoftKeyboardHiddenForResume) {
            return;
        }
        mSoftKeyboardHiddenForResume = false;
        KeyboardUtils.setSoftInputModeAdjustResize(mHost.getContext());
    }

    private boolean isAddButtonAlreadyReturning(boolean animateAddButton, boolean consumedAddButton) {
        // An early return flight is already running with the closing expansion. Do not cancel it
        // here, and do not start a second one after the expansion.
        return !consumedAddButton && animateAddButton && mAddButtonMorph.isReturnMorphActive();
    }

    private void hideOverlayAndRestoreInsets() {
        if (mViews.overlay != null) {
            mViews.overlay.setVisibility(View.GONE);
        }
        mInsetsController.restore();
    }

    private void prepareTabAddFlightForClose(boolean animateAddButton, boolean consumedAddButton) {
        if (!animateAddButton || consumedAddButton) {
            return;
        }
        // A quick close can interrupt the opening flight. Replace it with the reverse before the
        // strip becomes visible again. A closing flight that already belongs to this exit
        // (started by the expansion) is left alone.
        if (mTabAddFlight.ghost() != null && !mTabAddFlight.isReturning()) {
            mTabAddFlight.cancel();
        }
        if (mTabAddFlight.ghost() == null) {
            mTabAddFlight.prepare(true);
        }
    }

    private void restorePtyClaims(@Nullable TerminalSession returnTargetSession) {
        final TerminalSession currentSession = mHost.getCurrentSession();
        final TerminalSession claimTarget = returnTargetSession != null
                ? returnTargetSession : currentSession;
        final boolean switchesSession = returnTargetSession != null
                && returnTargetSession != currentSession;
        setPtySizeClaimsSuspended(false, claimTarget);
        if (switchesSession) {
            return;
        }
        // Back, an outside tap, or an activity stop keeps the current page; there is no
        // programmatic scroll whose settle would clear the target.
        final SessionPagerManager pager = mHost.getSessionPagerManager();
        if (pager != null) {
            pager.clearPendingSizeClaim();
        }
    }

    private void reassertActiveTerminalSize() {
        // The overview may have published the normal content grid while this page was not laid
        // out again (the keyboard was already hidden, so onSizeChanged never fired).
        final TerminalView activeTerminal = mHost.getActiveTerminalView();
        if (activeTerminal != null) {
            activeTerminal.reassertSessionSize();
        }
    }

    /**
     * Synchronize the terminal page that is about to become visible before its alpha is restored.
     *
     * <p>The overview suspends pty claims and keeps the live pages transparent. A target page
     * outside the pager's render window therefore receives emulator updates without an
     * {@code onScreenUpdated()} call, leaving its hardware display list stale; the deferred
     * landing hand-off that would normally repaint it runs only after the live content is already
     * visible. Running the same update path here and following it with a full invalidate rebuilds
     * the display list in the first visible frame.</p>
     */
    private void prepareLiveTerminalForReveal(@Nullable TerminalSession returnTargetSession) {
        final TerminalSession session = returnTargetSession != null
                ? returnTargetSession : mHost.getCurrentSession();
        if (session == null) {
            return;
        }
        final TerminalView target = resolveBoundTerminalView(session);
        if (target == null || !target.isAttachedToWindow()
                || target.getCurrentSession() != session) {
            return;
        }
        target.onScreenUpdated();
        target.invalidate();
    }

    private void finishAddButtonAfterClose(boolean animateAddButton, boolean consumedAddButton,
                                           boolean addButtonAlreadyReturning,
                                           @Nullable TerminalSession returnTargetSession) {
        // Every close that still has a visible window returns the plus to the floating pencil.
        // A selection started the flight with its expansion above; an outside tap or Back has no
        // exit animation, so it starts the flight now.
        final boolean addButtonReturning =
                isAddButtonAlreadyReturning(animateAddButton, consumedAddButton)
                || !consumedAddButton && animateAddButton
                        && mAddButtonMorph.startReturn(mViews.addButton, returnTargetSession);
        if (consumedAddButton) {
            // The source button became the terminal. Leave only the pencil for the activity's
            // post-overlay fade-in.
            mAddButtonVisibility.setVisible(false);
            return;
        }
        if (addButtonReturning) {
            return;
        }
        hideAddButtonWithoutReturn(animateAddButton);
    }

    private void hideAddButtonWithoutReturn(boolean animateAddButton) {
        if (animateAddButton) {
            // No pencil to fly back to. The reverse strip morph, when armed, already owns the
            // button's pixels. Otherwise use the same shrink-and-fade as the add button at the
            // session limit.
            mAddButtonVisibility.hide(true);
            return;
        }
        // The window is leaving the foreground; do not start an animation that would only be
        // cancelled by onStop.
        mAddButtonVisibility.setVisible(false);
    }

    private void startTabAddClosingIfNeeded(boolean animateAddButton, boolean consumedAddButton) {
        if (animateAddButton && !consumedAddButton) {
            mTabAddFlight.startClosing();
        }
    }

    private void restoreFocusAfterClose(boolean restoreFocus) {
        if (restoreFocus) {
            mFocusController.restorePreviousFocus();
            return;
        }
        mFocusController.clear();
        mFocusController.clearRestoringFocusWhenPosted();
    }

    /**
     * Run the remembered-position restore after the visible grid has laid out. The overview was
     * {@code GONE}, so making it visible always schedules a traversal; waiting for its global
     * layout avoids computing card targets from the previous window shape.
     */
    private void scheduleScrollRestoreAfterLayout() {
        clearScrollRestoreAfterLayout();
        if (mViews.grid == null) {
            return;
        }
        final ViewTreeObserver observer = mViews.grid.getViewTreeObserver();
        if (!observer.isAlive()) {
            return;
        }

        final ViewTreeObserver.OnGlobalLayoutListener listener =
                new ViewTreeObserver.OnGlobalLayoutListener() {
                    @Override
                    public void onGlobalLayout() {
                        if (mScrollRestoreLayoutListener != this) {
                            return;
                        }
                        clearScrollRestoreAfterLayout();
                        if (!mShowing) {
                            return;
                        }
                        scrollToActiveCard();
                        mRestoreScrollOnOpen = false;
                        revealPendingCard();
                        onOpeningGridReady();
                    }
                };
        mScrollRestoreObserver = observer;
        mScrollRestoreLayoutListener = listener;
        observer.addOnGlobalLayoutListener(listener);
    }

    private void clearScrollRestoreAfterLayout() {
        final ViewTreeObserver.OnGlobalLayoutListener listener = mScrollRestoreLayoutListener;
        final ViewTreeObserver observer = mScrollRestoreObserver;
        mScrollRestoreLayoutListener = null;
        mScrollRestoreObserver = null;
        if (listener != null && observer != null && observer.isAlive()) {
            observer.removeOnGlobalLayoutListener(listener);


















        }
    }

    private void selectSession(@NonNull TerminalSession session) {
        selectSession(session, null);
    }

    /**
     * @param liftStart visual state of a hovered card, so the expansion starts from the lifted
     *                  thumbnail instead of jumping back to its resting size first
     * @return true when the selection was accepted (including a fallback hide), false when a
     *         transition already owns the screen and the caller must restore its own source
     */
    private boolean selectSession(@NonNull TerminalSession session,
                                  @Nullable LiftStart liftStart) {
        if (!mShowing || mClosingTransition != null || mPendingClosingCard != null
                || mClosingCardAnimation != null) {
            return false;
        }
        // Keep the card where it is currently drawn so the closing ghost starts from the same
        // bounds; do not finish the transition and teleport the card first.
        if (mLayoutTransition != null) {
            mLayoutTransition.cancelForModelChange();
        }

        // Apply the target profile now, while the overview still hides the panel. Doing it at
        // selection time also lets the following layout pass size the panel before the closing
        // flight captures the terminal's final bounds, so the flight lands on the new profile.
        prepareExtraKeysForSelectedSession(session);

        // A tap can land while the opening flight is still in the air. Land that flight first:
        // the closing expansion must start from the grid's final card geometry, not from a ghost
        // that is still shrinking into the card.
        final Transition opening = mTransition;
        if (opening != null) {
            if (opening.started) {
                applyTransitionProgress(opening, 1f);
            }
            cleanupTransition(opening);
        }
        // Stop any remaining scroll settle without moving the grid. The closing flight must
        // capture the bounds that are actually drawn, not the final scroll position.
        if (mViews.scrollView instanceof SessionOverviewScrollView) {
            ((SessionOverviewScrollView) mViews.scrollView).freezeContentTransition();
        }
        final SessionOverviewCardView.Card card = findCard(session);
        if (card == null) {
            positionTabStripForSession(session);
            hide(false, true, session);
            switchToSession(session);
            mHost.endOverviewProgressReveal();
            return true;
        }
        beginClosingSelection(card, liftStart);
        return true;
    }

    private static boolean isAddButtonLift(@Nullable LiftStart liftStart) {
        return liftStart != null && liftStart.addButtonSource != null;
    }

    private static int indexOfSession(@Nullable TermuxService service,
                                      @NonNull com.termux.terminal.TerminalSession session) {
        return service != null ? service.getIndexOfSession(session) : -1;
    }

    /**
     * Apply the target tab's final selection and scroll while the overview still hides the
     * strip, then start the expansion. This gives a background card the same tab flight as the
     * active one: the ghost has a selected, on-screen target even when the old tab was inactive
     * or scrolled out of view.
     */
    private void beginClosingSelection(@NonNull SessionOverviewCardView.Card card, @Nullable LiftStart liftStart) {
        // selectSession() may have just cleaned up the opening flight, which restores every
        // card to its resting alpha. The add-button source needs its new card invisible again
        // until the closing expansion owns it.
        if (isAddButtonLift(liftStart)) {
            prepareFlightCard(card);
        }
        final TermuxService service = mHost.getTermuxService();
        final TabStripMetrics.Ops tabs = mHost.getTabsStripOps();
        final int index = indexOfSession(service, card.model.session);
        if (tabs == null || index < 0) {
            beginClosingExpansion(card, liftStart);
            return;
        }

        mPendingClosingCard = card;
        tabs.prepareSelectionForOverview(index, () -> {
            if (mPendingClosingCard != card || !mShowing) {
                return;
            }
            if (mClosingTransition != null) {
                mPendingClosingCard = null;
                if (isAddButtonLift(liftStart)) {
                    cancelTerminalAddFlight(true, true);
                }
                restoreTabSelectionToCurrentSession();
                return;
            }
            if (findCard(card.model.session) != card) {
                // Keep the pending flag for hide() to clear so the tab highlight and the
                // pre-applied extra-keys profile both go back to the still-current session.
                hide(false);
                return;
            }
            mPendingClosingCard = null;
            beginClosingExpansion(card, liftStart);
        });
    }

    /** Start the expansion after the strip is already in its final state behind the overview. */
    private void beginClosingExpansion(@androidx.annotation.NonNull com.termux.app.terminal.overview.SessionOverviewCardView.Card card, @androidx.annotation.Nullable com.termux.app.terminal.overview.SessionOverviewController.LiftStart liftStart) {
        if (this.mShowing && this.mClosingTransition == null) {
            TabStripMetrics.Ops tabs = this.mHost.getTabsStripOps();
            if (tabs != null) {
                tabs.finishOpenAnimationsForOverview();
                tabs.beginOverviewClosingFreeze();
            }
            try {
                com.termux.app.terminal.overview.SessionOverviewController.ClosingTransition closing = prepareClosingTransition(card, liftStart);
                if (closing == null) {
                    if (tabs != null) {
                        tabs.endOverviewClosingFreeze();
                    }
                    if (isAddButtonLift(liftStart)) {
                        cancelTerminalAddFlight(true, false);
                    }
                    hide(false, true, card.model.session);
                    switchToSession(card.model.session);
                    mHost.endOverviewProgressReveal();
                    return;
                }
                this.mClosingTransition = closing;
                startClosingTransition(closing);
            } catch (java.lang.RuntimeException e) {
                if (tabs != null) {
                    tabs.endOverviewClosingFreeze();
                }
                throw e;
            }
        }
    }

    private void endClosingStripFreeze() {
        TabStripMetrics.Ops tabs = this.mHost.getTabsStripOps();
        if (tabs != null) {
            tabs.endOverviewClosingFreeze();
        }
    }

    private void cancelPendingClosingSelection() {
        if (this.mPendingClosingCard == null) {
            return;
        }
        this.mPendingClosingCard = null;
        restoreTabSelectionToCurrentSession();
    }

    private void restoreTabSelectionToCurrentSession() {
        com.termux.app.terminal.session.TermuxTerminalSessionActivityClient client = this.mHost.getTermuxTerminalSessionClient();
        if (client != null) {
            client.cancelSessionExtraKeysForOverview();
        }
        com.termux.app.TermuxService service = this.mHost.getTermuxService();
        TabStripMetrics.Ops tabs = this.mHost.getTabsStripOps();
        com.termux.terminal.TerminalSession current = this.mHost.getCurrentSession();
        if (service == null || tabs == null || current == null) {
            return;
        }
        int index = service.getIndexOfSession(current);
        if (index < 0) {
            return;
        }
        tabs.releaseOverviewStatusHold(false);
        tabs.restoreSelectionForOverview(index);
    }

    private void prepareExtraKeysForSelectedSession(@androidx.annotation.NonNull com.termux.terminal.TerminalSession session) {
        com.termux.app.terminal.session.TermuxTerminalSessionActivityClient client = this.mHost.getTermuxTerminalSessionClient();
        if (client != null) {
            client.prepareSessionExtraKeysForOverview(session);
        }
    }

    private void switchToSession(@androidx.annotation.NonNull com.termux.terminal.TerminalSession session) {
        if (this.mHost.getTermuxTerminalSessionClient() != null) {
            this.mHost.getTermuxTerminalSessionClient().setCurrentSession(session, false, false, true, true);
        }
    }

    private void positionTabStripForSession(@androidx.annotation.NonNull com.termux.terminal.TerminalSession session) {
        com.termux.app.TermuxService service = this.mHost.getTermuxService();
        TabStripMetrics.Ops tabs = this.mHost.getTabsStripOps();
        if (service == null || tabs == null) {
            return;
        }
        int index = service.getIndexOfSession(session);
        if (index < 0) {
            return;
        }
        tabs.scrollToTabSession(session, index, true);
    }

    private boolean closeSession(@androidx.annotation.NonNull com.termux.app.terminal.overview.SessionOverviewCardView.Card card) {
        return closeSession(card, false);
    }

    private boolean closeSession(@androidx.annotation.NonNull com.termux.app.terminal.overview.SessionOverviewCardView.Card card, boolean closeAnimationFinished) {
        if (!this.mShowing) {
            return false;
        }
        if (!closeAnimationFinished && card.render.closing || this.mClosingTransition != null || this.mPendingClosingCard != null || this.mClosingCardAnimation != null) {
            return false;
        }
        card.render.closing = true;
        if (card.model.session.isRunning()) {
            card.model.session.finishIfRunning();
            return true;
        }
        com.termux.app.terminal.session.TermuxTerminalSessionActivityClient client = this.mHost.getTermuxTerminalSessionClient();
        if (client != null) {
            client.removeFinishedSession(card.model.session);
            return true;
        }
        card.model.session.finishIfRunning();
        return true;
    }

    private void closeSessionFromButton(@androidx.annotation.NonNull com.termux.app.terminal.overview.SessionOverviewCardView.Card card) {
        final boolean closing = this.mTransition != null || this.mClosingTransition != null
                || this.mPendingClosingCard != null || this.mClosingCardAnimation != null;
        if (!this.mShowing || card.render.closing || closing) {
            return;
        }
        if (this.mDragController != null) {
            this.mDragController.cancelForModelChange();
        }
        card.render.appearing = false;
        card.render.closing = true;
        this.mClosingCardAnimation = card;
        card.views.root.animate().cancel();
        card.views.root.setPivotX(card.views.root.getWidth() / 2.0f);
        card.views.root.setPivotY(card.views.root.getHeight() / 2.0f);
        android.animation.ValueAnimator animator = com.termux.app.terminal.overview.OverviewAppearanceAnimation.hideAnimator(card.views.root);
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (mCardCloseAnimator != animation || mClosingCardAnimation != card) {
                    return;
                }
                mCardCloseAnimator = null;
                mClosingCardAnimation = null;
                finishCardClose(card);
            }
        });
        this.mCardCloseAnimator = animator;
        animator.start();
    }

    /* JADX INFO: Access modifiers changed from: private */
    private void finishCardClose(@androidx.annotation.NonNull com.termux.app.terminal.overview.SessionOverviewCardView.Card card) {
        if (!this.mShowing || findCard(card.model.session) != card) {
            restoreCardAfterCloseAnimation(card);
            return;
        }
        card.views.root.setAlpha(0.0f);
        card.views.root.setScaleX(CARD_CLOSE_SCALE);
        card.views.root.setScaleY(CARD_CLOSE_SCALE);
        if (!closeSession(card, true)) {
            restoreCardAfterCloseAnimation(card);
        }
    }

    private void restoreCardAfterCloseAnimation(@androidx.annotation.NonNull com.termux.app.terminal.overview.SessionOverviewCardView.Card card) {
        card.render.closing = false;
        card.views.root.animate().cancel();
        com.termux.app.terminal.overview.SessionOverviewCardView.resetVisual(card.views.root);
    }

    private void cancelCardCloseAnimation() {
        android.animation.ValueAnimator animator = this.mCardCloseAnimator;
        com.termux.app.terminal.overview.SessionOverviewCardView.Card card = this.mClosingCardAnimation;
        this.mCardCloseAnimator = null;
        this.mClosingCardAnimation = null;
        SessionOverviewMotion.cancel(animator);
        if (card != null) {
            restoreCardAfterCloseAnimation(card);
        }
    }

    @Nullable
    private static com.termux.terminal.TerminalSession terminalSessionOf(
            @Nullable com.termux.shared.termux.shell.command.runner.terminal.TermuxSession termuxSession) {
        if (termuxSession == null) {
            return null;
        }
        return termuxSession.getTerminalSession();
    }

    /** True when every card matches the next non-null session in the same order. */
    private boolean hasSameSessions(
            @androidx.annotation.NonNull java.util.List<SessionOverviewCardView.Card> cards,
            @androidx.annotation.NonNull java.util.List<com.termux.shared.termux.shell.command.runner.terminal.TermuxSession> sessions) {
        int cardIndex = 0;
        for (com.termux.shared.termux.shell.command.runner.terminal.TermuxSession termuxSession : sessions) {
            final com.termux.terminal.TerminalSession session = terminalSessionOf(termuxSession);
            if (session == null) {
                continue;
            }
            if (cardIndex >= cards.size() || cards.get(cardIndex).model.session != session) {
                return false;
            }
            cardIndex++;
        }
        return cardIndex == cards.size();
    }

    /**
     * True when the new session list is the old one with one or more entries removed, with no
     * additions or reordering. Only that shape can reuse the current slot positions as the
     * starting point of a layout animation.
     */
    private boolean isPureRemoval(
            @androidx.annotation.NonNull java.util.List<SessionOverviewCardView.Card> cards,
            @androidx.annotation.NonNull java.util.List<com.termux.shared.termux.shell.command.runner.terminal.TermuxSession> sessions) {
        if (cards.isEmpty()) {
            return false;
        }
        int oldIndex = 0;
        int newCount = 0;
        for (com.termux.shared.termux.shell.command.runner.terminal.TermuxSession termuxSession : sessions) {
            final com.termux.terminal.TerminalSession session = terminalSessionOf(termuxSession);
            if (session == null) {
                continue;
            }
            while (oldIndex < cards.size() && cards.get(oldIndex).model.session != session) {
                oldIndex++;
            }
            if (oldIndex >= cards.size()) {
                return false;
            }
            oldIndex++;
            newCount++;
        }
        return newCount > 0 && newCount < cards.size();
    }

    public void onSessionsChanged() {
        if (!this.mShowing) {
            return;
        }
        if (cancelClosingForSessionChange()) {
            return;
        }
        final com.termux.app.TermuxService service = this.mHost.getTermuxService();
        if (service == null || service.getTermuxSessionsSize() == 0) {
            hide(false);
            return;
        }
        updateAddButtonForSessionLimit();
        final java.util.List<com.termux.shared.termux.shell.command.runner.terminal.TermuxSession> sessions = service.getTermuxSessions();
        if (hasSameSessions(this.mCards, sessions)) {
            refreshExistingSessions();
            return;
        }
        rebuildForSessions(sessions);
    }

    /**
     * A closing flight owns the cards and tabs it is animating. Cancel it before the model
     * changes, and report that the change was consumed so the caller does not rebuild on top of
     * the flight.
     */
    private boolean cancelClosingForSessionChange() {
        if (this.mClosingTransition == null && this.mPendingClosingCard == null
                && this.mClosingCardAnimation == null) {
            return false;
        }
        if (this.mClosingTransition != null) {
            if (isAddTabFlightActive()) {
                cancelAddTabFlight(false, false);
            }
            return true;
        }
        if (isAddTabFlightActive()) {
            cancelAddTabFlight(true, true);
        }
        return true;
    }

    private void updateAddButtonForSessionLimit() {
        if (!isAddTabFlightActive() && !isTerminalAddFlightActive()) {
            this.mAddButtonVisibility.updateForSessionLimit();
        }
    }

    private void refreshExistingSessions() {
        if (!hasAppearingCards()) {
            applyOverviewBackground();
            updateGridAspect();
        }
        refreshSelection();
    }

    private void rebuildForSessions(
            @androidx.annotation.NonNull java.util.List<com.termux.shared.termux.shell.command.runner.terminal.TermuxSession> sessions) {
        final java.util.Map<com.termux.terminal.TerminalSession, float[]> oldCenters = captureCardCenters(this.mCards);
        final boolean pureRemoval = isPureRemoval(this.mCards, sessions);
        final boolean reuseCards = canReuseCards(pureRemoval);
        cancelModelChangeTransitions();
        if (this.mAddTabFlight.isRunning()) {
            cancelAddTabFlight(true, true);
        }
        if (finishPureAdditionIfPossible(sessions, oldCenters, pureRemoval)) {
            return;
        }
        if (this.mAddTabFlight.isArmed()) {
            cancelAddTabFlight(true, true);
        }
        if (this.mTerminalAddFlight.isPending()) {
            cancelTerminalAddFlight(true, true);
        }
        for (com.termux.app.terminal.overview.SessionOverviewCardView.Card card : this.mCards) {
            card.render.appearing = false;
        }
        applyOverviewBackground();
        rebuildOrRetainCards(sessions, reuseCards);
        if (this.mCards.isEmpty()) {
            hide(false);
            return;
        }
        this.mViews.grid.requestLayout();
        settleRemovalOrReset(pureRemoval, oldCenters);
        this.mPreviewScheduler.scheduleAll();
    }

    private boolean canReuseCards(boolean pureRemoval) {
        return pureRemoval && this.mTransition == null && this.mViews.grid != null
                && this.mViews.grid.getChildCount() == this.mCards.size();
    }

    private void cancelModelChangeTransitions() {
        cancelTransition();
        if (this.mLayoutTransition != null) {
            this.mLayoutTransition.cancelForModelChange();
        }
        if (this.mDragController != null) {
            this.mDragController.cancelForModelChange();
        }
    }

    private boolean finishPureAdditionIfPossible(
            @androidx.annotation.NonNull java.util.List<com.termux.shared.termux.shell.command.runner.terminal.TermuxSession> sessions,
            @androidx.annotation.NonNull java.util.Map<com.termux.terminal.TerminalSession, float[]> oldCenters,
            boolean pureRemoval) {
        if (pureRemoval) {
            return false;
        }
        final java.util.List<com.termux.app.terminal.overview.SessionOverviewCardView.Card> added = appendCardsForPureAddition(sessions);
        if (added == null) {
            return false;
        }
        finishPureAddition(added, oldCenters);
        return true;
    }

    private void rebuildOrRetainCards(
            @androidx.annotation.NonNull java.util.List<com.termux.shared.termux.shell.command.runner.terminal.TermuxSession> sessions,
            boolean reuseCards) {
        if (reuseCards && retainCards(sessions)) {
            updateGridAspect();
            refreshTitles();
            return;
        }
        buildCards(sessions);
    }

    private void settleRemovalOrReset(boolean pureRemoval,
                                      @androidx.annotation.NonNull java.util.Map<com.termux.terminal.TerminalSession, float[]> oldCenters) {
        final boolean seededRemoval = pureRemoval && !this.mRestoreScrollOnOpen && !oldCenters.isEmpty()
                && this.mLayoutTransition != null && animateRemovalSettle(oldCenters);
        if (!seededRemoval) {
            resetStructuralVisuals();
        }
    }

    private void finishPureAddition(
            @androidx.annotation.NonNull java.util.List<com.termux.app.terminal.overview.SessionOverviewCardView.Card> added,
            @androidx.annotation.NonNull java.util.Map<com.termux.terminal.TerminalSession, float[]> oldCenters) {
        if (this.mTerminalAddFlight.isPending()) {
            if (added.size() == 1) {
                com.termux.app.terminal.overview.SessionOverviewCardView.Card flightCard = added.get(0);
                this.mTerminalAddFlight.setCard(flightCard);
                this.mAddTabFlight.attachCard(flightCard);
                prepareFlightCard(flightCard);
                refreshTitles();
                this.mViews.grid.requestLayout();
                animateAddedCards(added, oldCenters, flightCard, false, true);
                this.mPreviewScheduler.scheduleAll();
                postTerminalAddTimeout();
                return;
            }
            cancelTerminalAddFlight(true, true);
        }
        if (this.mAddTabFlight.isArmed() && added.size() == 1) {
            com.termux.app.terminal.overview.SessionOverviewCardView.Card flightCard = added.get(0);
            this.mAddTabFlight.attachCard(flightCard);
            prepareFlightCard(flightCard);
            refreshTitles();
            this.mViews.grid.requestLayout();
            animateAddedCards(added, oldCenters, flightCard, true, false);
            this.mPreviewScheduler.scheduleAll();
            postAddTabFlightTimeout();
            return;
        }
        if (this.mAddTabFlight.isArmed()) {
            cancelAddTabFlight(true, true);
        }
        refreshTitles();
        this.mViews.grid.requestLayout();
        animateAddedCards(added, oldCenters, null, true, false);
        this.mPreviewScheduler.scheduleAll();
    }

    private boolean retainCards(@androidx.annotation.NonNull java.util.List<com.termux.shared.termux.shell.command.runner.terminal.TermuxSession> sessions) {
        if (!cardsMatchGrid()) {
            return false;
        }
        final java.util.Map<com.termux.terminal.TerminalSession, com.termux.app.terminal.overview.SessionOverviewCardView.Card> bySession = new java.util.IdentityHashMap<>();
        for (com.termux.app.terminal.overview.SessionOverviewCardView.Card card : this.mCards) {
            bySession.put(card.model.session, card);
        }
        final java.util.List<com.termux.app.terminal.overview.SessionOverviewCardView.Card> ordered = new java.util.ArrayList<>(this.mCards.size());
        for (com.termux.shared.termux.shell.command.runner.terminal.TermuxSession termuxSession : sessions) {
            final com.termux.terminal.TerminalSession session = sessionOf(termuxSession);
            if (session == null) {
                continue;
            }
            final com.termux.app.terminal.overview.SessionOverviewCardView.Card card = bySession.remove(session);
            if (card == null) {
                return false;
            }
            ordered.add(card);
        }
        if (bySession.isEmpty() || ordered.isEmpty()) {
            return false;
        }
        for (com.termux.app.terminal.overview.SessionOverviewCardView.Card removed : bySession.values()) {
            releaseCard(removed);
        }
        this.mCards.clear();
        this.mCards.addAll(ordered);
        return true;
    }

    /** True when the grid's children are exactly the current cards, in the same order. */
    private boolean cardsMatchGrid() {
        if (this.mViews.grid == null || this.mViews.grid.getChildCount() != this.mCards.size()) {
            return false;
        }
        for (int i = 0; i < this.mCards.size(); i++) {
            if (this.mViews.grid.getChildAt(i) != this.mCards.get(i).views.root) {
                return false;
            }
        }
        return true;
    }

    @androidx.annotation.Nullable
    private static com.termux.terminal.TerminalSession sessionOf(
            @androidx.annotation.Nullable com.termux.shared.termux.shell.command.runner.terminal.TermuxSession termuxSession) {
        return termuxSession != null ? termuxSession.getTerminalSession() : null;
    }

    private void releaseCard(@androidx.annotation.NonNull com.termux.app.terminal.overview.SessionOverviewCardView.Card removed) {
        removed.views.root.animate().cancel();
        this.mPreviewScheduler.releaseCard(removed);
        removed.render.previewRetryRunnable = null;
        removed.views.preview.setImageDrawable(null);
        OverviewPreviewScheduler.releaseBuffers(removed);
        this.mViews.grid.removeView(removed.views.root);
    }

    @androidx.annotation.Nullable
    private java.util.List<com.termux.app.terminal.overview.SessionOverviewCardView.Card> appendCardsForPureAddition(@androidx.annotation.NonNull java.util.List<com.termux.shared.termux.shell.command.runner.terminal.TermuxSession> sessions) {
        if (this.mCards.isEmpty() || !cardsMatchGrid()) {
            return null;
        }
        final java.util.List<com.termux.terminal.TerminalSession> addedSessions = new java.util.ArrayList<>();
        int cardIndex = 0;
        for (com.termux.shared.termux.shell.command.runner.terminal.TermuxSession termuxSession : sessions) {
            final com.termux.terminal.TerminalSession session = sessionOf(termuxSession);
            if (session == null) {
                continue;
            }
            if (cardIndex < this.mCards.size()) {
                if (this.mCards.get(cardIndex).model.session != session) {
                    return null;
                }
                cardIndex++;
            } else {
                addedSessions.add(session);
            }
        }
        if (cardIndex != this.mCards.size() || addedSessions.isEmpty()) {
            return null;
        }
        return addCardsForSessions(addedSessions);
    }

    private java.util.List<com.termux.app.terminal.overview.SessionOverviewCardView.Card> addCardsForSessions(
            @androidx.annotation.NonNull java.util.List<com.termux.terminal.TerminalSession> addedSessions) {
        final java.util.List<com.termux.app.terminal.overview.SessionOverviewCardView.Card> added = new java.util.ArrayList<>(addedSessions.size());
        for (com.termux.terminal.TerminalSession session : addedSessions) {
            final com.termux.app.terminal.overview.SessionOverviewCardView.Card card = createCard(session);
            armCardAppearance(card);
            this.mViews.grid.addView(card.views.root);
            this.mCards.add(card);
            added.add(card);
        }
        return added;
    }

    private static void armCardAppearance(@androidx.annotation.NonNull com.termux.app.terminal.overview.SessionOverviewCardView.Card card) {
        card.render.appearing = true;
        com.termux.app.terminal.overview.OverviewAppearanceAnimation.arm(card.views.root);
    }

    /* JADX INFO: Access modifiers changed from: private */
    private static void finishCardAppearance(@androidx.annotation.NonNull com.termux.app.terminal.overview.SessionOverviewCardView.Card card) {
        card.render.appearing = false;
        com.termux.app.terminal.overview.OverviewAppearanceAnimation.reset(card.views.root);
    }

    private boolean hasAppearingCards() {
        for (com.termux.app.terminal.overview.SessionOverviewCardView.Card card : this.mCards) {
            if (card.render.appearing) {
                return true;
            }
        }
        return false;
    }

    /* JADX INFO: Access modifiers changed from: private */
    private void applyOverviewBackgroundAfterReveal() {
        if (!this.mShowing || hasAppearingCards()) {
            return;
        }
        applyOverviewBackground();
    }

    private void animateAddedCards(@androidx.annotation.NonNull java.util.List<com.termux.app.terminal.overview.SessionOverviewCardView.Card> cards, @androidx.annotation.NonNull java.util.Map<com.termux.terminal.TerminalSession, float[]> oldCenters, @androidx.annotation.Nullable com.termux.app.terminal.overview.SessionOverviewCardView.Card flightCard, boolean revealNewest, boolean holdSurvivors) {
        if (this.mViews.grid == null || cards.isEmpty() || this.mCards.isEmpty()) {
            if (flightCard != null) {
                cancelCardFlight(true, true);
            }
            return;
        }
        final com.termux.app.terminal.overview.SessionOverviewGridView grid = this.mViews.grid;
        final int count = this.mCards.size();
        final boolean[] started = {false};
        final android.view.View.OnLayoutChangeListener[] listener = new android.view.View.OnLayoutChangeListener[1];
        final java.lang.Runnable start = () -> runAddedCardReveal(grid, cards, oldCenters,
                flightCard, revealNewest, holdSurvivors, count, started, listener);
        listener[0] = (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> start.run();
        grid.addOnLayoutChangeListener(listener[0]);
        grid.post(start);
    }

    /**
     * Wait for the first layout that gives every added card a real size, then reveal the grid.
     * The whole reveal runs once: a second layout pass while the animation is in flight must not
     * restart it or seed the transition twice.
     */
    private void runAddedCardReveal(
            @androidx.annotation.NonNull com.termux.app.terminal.overview.SessionOverviewGridView grid,
            @androidx.annotation.NonNull java.util.List<com.termux.app.terminal.overview.SessionOverviewCardView.Card> cards,
            @androidx.annotation.NonNull java.util.Map<com.termux.terminal.TerminalSession, float[]> oldCenters,
            @androidx.annotation.Nullable com.termux.app.terminal.overview.SessionOverviewCardView.Card flightCard,
            boolean revealNewest, boolean holdSurvivors, int count,
            @androidx.annotation.NonNull boolean[] started,
            @androidx.annotation.NonNull android.view.View.OnLayoutChangeListener[] listener) {
        if (started[0] || !allCardsHaveSize(cards)) {
            return;
        }
        started[0] = true;
        if (listener[0] != null) {
            grid.removeOnLayoutChangeListener(listener[0]);
        }
        if (!this.mShowing || grid.getChildCount() != count) {
            abortAddedCardReveal(cards, flightCard);
            return;
        }
        final boolean hold = holdSurvivors && this.mTerminalAddFlight.isActive();
        final RevealGeometry geometry = collectRevealGeometry(count, oldCenters, flightCard);
        if (hold) {
            holdSurvivorGrid(geometry);
        }
        renderAddedCards(cards);
        final int scrollTarget = resolveRevealScrollTarget(hold, revealNewest, cards);
        seedOrResetReveal(hold, geometry, scrollTarget);
        if (!hold) {
            startAppearanceAnimations(cards, flightCard);
        }
        if (flightCard != null) {
            beginAddTabFlight(flightCard);
        }
    }

    private static boolean allCardsHaveSize(
            @androidx.annotation.NonNull java.util.List<com.termux.app.terminal.overview.SessionOverviewCardView.Card> cards) {
        for (com.termux.app.terminal.overview.SessionOverviewCardView.Card card : cards) {
            if (card.views.root.getWidth() <= 0 || card.views.root.getHeight() <= 0) {
                return false;
            }
        }
        return true;
    }

    private void abortAddedCardReveal(
            @androidx.annotation.NonNull java.util.List<com.termux.app.terminal.overview.SessionOverviewCardView.Card> cards,
            @androidx.annotation.Nullable com.termux.app.terminal.overview.SessionOverviewCardView.Card flightCard) {
        if (flightCard != null) {
            cancelCardFlight(true, true);
        } else {
            for (com.termux.app.terminal.overview.SessionOverviewCardView.Card card : cards) {
                finishCardAppearance(card);
            }
            applyOverviewBackgroundAfterReveal();
        }
        resetStructuralVisuals();
    }

    private RevealGeometry collectRevealGeometry(int count,
            @androidx.annotation.NonNull java.util.Map<com.termux.terminal.TerminalSession, float[]> oldCenters,
            @androidx.annotation.Nullable com.termux.app.terminal.overview.SessionOverviewCardView.Card flightCard) {
        final RevealGeometry geometry = new RevealGeometry(count);
        for (int i = 0; i < count; i++) {
            final com.termux.app.terminal.overview.SessionOverviewCardView.Card card = this.mCards.get(i);
            final com.termux.app.terminal.overview.SessionOverviewCardView root = card.views.root;
            final float centerX = root.getLeft() + (root.getWidth() / 2.0f);
            final float centerY = root.getTop() + (root.getHeight() / 2.0f);
            final float[] oldCenter = oldCenters.get(card.model.session);
            geometry.fromX[i] = oldCenter != null ? oldCenter[0] : centerX;
            geometry.fromY[i] = oldCenter != null ? oldCenter[1] : centerY;
            geometry.targetX[i] = centerX;
            geometry.targetY[i] = centerY;
            geometry.views.add(root);
            if (!card.render.appearing) {
                root.animate().cancel();
            }
            if (card.render.appearing && card != flightCard) {
                com.termux.app.terminal.overview.OverviewAppearanceAnimation.pivotToCenter(root);
            }
        }
        return geometry;
    }

    private void holdSurvivorGrid(@androidx.annotation.NonNull RevealGeometry geometry) {
        this.mTerminalAddGridHeld = true;
        for (int i = 0; i < this.mCards.size(); i++) {
            final com.termux.app.terminal.overview.SessionOverviewCardView.Card card = this.mCards.get(i);
            final com.termux.app.terminal.overview.SessionOverviewCardView root = card.views.root;
            root.setTranslationX(geometry.fromX[i] - geometry.targetX[i]);
            root.setTranslationY(geometry.fromY[i] - geometry.targetY[i]);
            if (card.render.appearing) {
                card.render.appearing = false;
                com.termux.app.terminal.overview.OverviewAppearanceAnimation.reset(root);
            }
        }
    }

    private void renderAddedCards(
            @androidx.annotation.NonNull java.util.List<com.termux.app.terminal.overview.SessionOverviewCardView.Card> cards) {
        final int textSizeDp = previewTextSizeDp();
        final android.graphics.Typeface typeface = previewTypeface();
        for (com.termux.app.terminal.overview.SessionOverviewCardView.Card card : cards) {
            this.mPreviewScheduler.renderNow(card, textSizeDp, typeface);
        }
    }

    private int resolveRevealScrollTarget(boolean hold, boolean revealNewest,
            @androidx.annotation.NonNull java.util.List<com.termux.app.terminal.overview.SessionOverviewCardView.Card> cards) {
        int scrollTarget = this.mViews.scrollView != null ? this.mViews.scrollView.getScrollY() : 0;
        if (!hold && revealNewest && this.mLayoutTransition != null) {
            final com.termux.app.terminal.overview.SessionOverviewCardView.Card newest = cards.get(cards.size() - 1);
            if (this.mRestoreScrollOnOpen) {
                this.mPendingRevealCard = newest;
                this.mPendingRevealAttempts = 0;
            } else {
                scrollTarget = revealTargetFor(newest);
            }
        }
        return scrollTarget;
    }

    private void seedOrResetReveal(boolean hold, @androidx.annotation.NonNull RevealGeometry geometry,
                                   int scrollTarget) {
        if (!hold && !this.mRestoreScrollOnOpen && this.mLayoutTransition != null) {
            this.mLayoutTransition.seed(geometry.views, geometry.fromX, geometry.fromY,
                    geometry.targetX, geometry.targetY, scrollTarget, false);
            return;
        }
        if (!hold) {
            resetStructuralVisuals();
        }
    }

    private void startAppearanceAnimations(
            @androidx.annotation.NonNull java.util.List<com.termux.app.terminal.overview.SessionOverviewCardView.Card> cards,
            @androidx.annotation.Nullable com.termux.app.terminal.overview.SessionOverviewCardView.Card flightCard) {
        for (com.termux.app.terminal.overview.SessionOverviewCardView.Card card : cards) {
            if (card == flightCard || !card.render.appearing) {
                continue;
            }
            final android.view.ViewPropertyAnimator animator =
                    com.termux.app.terminal.overview.OverviewAppearanceAnimation.animator(card.views.root);
            animator.withEndAction(() -> {
                finishCardAppearance(card);
                applyOverviewBackgroundAfterReveal();
            });
            animator.start();
        }
    }

    /** Start, target and scratch arrays for one added-card reveal pass. */
    private static final class RevealGeometry {
        private final float[] fromX;
        private final float[] fromY;
        private final float[] targetX;
        private final float[] targetY;
        private final java.util.List<android.view.View> views;

        private RevealGeometry(int count) {
            fromX = new float[count];
            fromY = new float[count];
            targetX = new float[count];
            targetY = new float[count];
            views = new java.util.ArrayList<>(count);
        }
    }

    private int revealTargetFor(@androidx.annotation.NonNull com.termux.app.terminal.overview.SessionOverviewCardView.Card card) {
        com.termux.app.terminal.overview.SessionOverviewGridMath.Layout layout = this.mViews.grid.getGridLayout();
        if (this.mViews.scrollView == null || layout == null || !layout.hasCards() || card.views.root.getHeight() <= 0) {
            if (this.mViews.scrollView != null) {
                return this.mViews.scrollView.getScrollY();
            }
            return 0;
        }
        int viewportHeight = this.mViews.scrollView.getHeight();
        if (viewportHeight <= 0) {
            return this.mViews.scrollView.getScrollY();
        }
        int topInset = this.mViews.grid.getPaddingTop();
        int cardTop = card.views.root.getTop();
        int maxScroll = java.lang.Math.max(0, this.mViews.grid.getHeight() - viewportHeight);
        return ScrollMath.scrollForAppendedCard(this.mViews.scrollView.getScrollY(), viewportHeight, topInset, maxScroll, cardTop, cardTop + card.views.root.getHeight(), layout.outerGap);
    }

    private void resetStructuralVisuals() {
        if (this.mLayoutTransition != null) {
            this.mLayoutTransition.finishNow();
        }
        if (this.mViews.scrollView instanceof com.termux.app.terminal.overview.SessionOverviewScrollView) {
            ((com.termux.app.terminal.overview.SessionOverviewScrollView) this.mViews.scrollView).finishContentTransition();
        }
        for (com.termux.app.terminal.overview.SessionOverviewCardView.Card card : this.mCards) {
            card.views.root.setTranslationX(0.0f);
            card.views.root.setTranslationY(0.0f);
        }
    }

    @androidx.annotation.NonNull
    private java.util.Map<com.termux.terminal.TerminalSession, float[]> captureCardCenters(@androidx.annotation.NonNull java.util.List<com.termux.app.terminal.overview.SessionOverviewCardView.Card> cards) {
        java.util.Map<com.termux.terminal.TerminalSession, float[]> centers = new java.util.IdentityHashMap<>();
        for (com.termux.app.terminal.overview.SessionOverviewCardView.Card card : cards) {
            com.termux.app.terminal.overview.SessionOverviewCardView sessionOverviewCardView = card.views.root;
            if (sessionOverviewCardView.getWidth() > 0 && sessionOverviewCardView.getHeight() > 0) {
                centers.put(card.model.session, new float[]{sessionOverviewCardView.getLeft() + (sessionOverviewCardView.getWidth() / 2.0f) + sessionOverviewCardView.getTranslationX(), sessionOverviewCardView.getTop() + (sessionOverviewCardView.getHeight() / 2.0f) + sessionOverviewCardView.getTranslationY()});
            }
        }
        return centers;
    }

    private boolean animateRemovalSettle(@androidx.annotation.NonNull java.util.Map<com.termux.terminal.TerminalSession, float[]> oldCenters) {
        if (this.mLayoutTransition == null || this.mViews.grid == null || this.mCards.isEmpty()) {
            return false;
        }
        int count = this.mCards.size();
        float[] targetCentres = this.mViews.grid.getSlotCenters(count);
        if (targetCentres == null || targetCentres.length != count * 2) {
            return false;
        }
        java.util.List<android.view.View> views = new java.util.ArrayList<>(count);
        float[] fromX = new float[count];
        float[] fromY = new float[count];
        float[] targetX = new float[count];
        float[] targetY = new float[count];
        for (int i = 0; i < count; i++) {
            com.termux.app.terminal.overview.SessionOverviewCardView.Card card = this.mCards.get(i);
            float[] oldCenter = oldCenters.get(card.model.session);
            if (oldCenter == null) {
                return false;
            }
            views.add(card.views.root);
            fromX[i] = oldCenter[0];
            fromY[i] = oldCenter[1];
            targetX[i] = targetCentres[i * 2];
            targetY[i] = targetCentres[(i * 2) + 1];
        }
        this.mLayoutTransition.seed(views, fromX, fromY, targetX, targetY, 0, true);
        return true;
    }

    /* JADX INFO: Access modifiers changed from: private */
    private void commitReorder(int fromIndex, int toIndex, @androidx.annotation.NonNull java.util.List<com.termux.app.terminal.overview.SessionOverviewCardView> orderedCards) {
        final com.termux.app.TermuxService service = this.mHost.getTermuxService();
        if (service == null) {
            hide(false);
            return;
        }
        final java.util.List<com.termux.app.terminal.overview.SessionOverviewCardView.Card> newOrder =
                resolveOrderedCards(orderedCards);
        if (!isCompleteOrder(newOrder)) {
            rebuildCards(service);
            return;
        }
        this.mCards.clear();
        this.mCards.addAll(newOrder);
        final com.termux.app.terminal.pager.SessionPagerManager pager = this.mHost.getSessionPagerManager();
        if (pager != null) {
            pager.moveSession(fromIndex, toIndex);
        }
        final java.util.List<com.termux.shared.termux.shell.command.runner.terminal.TermuxSession> serviceSessions = service.getTermuxSessions();
        final TabStripMetrics.Ops tabs = this.mHost.getTabsStripOps();
        if (!hasSameSessions(this.mCards, serviceSessions)) {
            rebuildCardsFrom(serviceSessions, tabs);
            return;
        }
        if (tabs != null) {
            tabs.updateTabs(serviceSessions);
            scrollToActiveTab(tabs, service);
        }
        this.mHost.saveSessionSnapshot();
        this.mPreviewScheduler.scheduleAll();
    }

    @androidx.annotation.NonNull
    private java.util.List<com.termux.app.terminal.overview.SessionOverviewCardView.Card> resolveOrderedCards(
            @androidx.annotation.NonNull java.util.List<com.termux.app.terminal.overview.SessionOverviewCardView> orderedCards) {
        final java.util.List<com.termux.app.terminal.overview.SessionOverviewCardView.Card> newOrder = new java.util.ArrayList<>(orderedCards.size());
        for (com.termux.app.terminal.overview.SessionOverviewCardView root : orderedCards) {
            final com.termux.app.terminal.overview.SessionOverviewCardView.Card card = findCardByRoot(root);
            if (card == null) {
                newOrder.clear();
                return newOrder;
            }
            newOrder.add(card);
        }
        return newOrder;
    }

    private boolean isCompleteOrder(
            @androidx.annotation.NonNull java.util.List<com.termux.app.terminal.overview.SessionOverviewCardView.Card> newOrder) {
        return newOrder.size() == this.mCards.size() && newOrder.containsAll(this.mCards);
    }

    private void rebuildCards(@androidx.annotation.NonNull com.termux.app.TermuxService service) {
        buildCards(service.getTermuxSessions());
        if (this.mViews.grid != null) {
            this.mViews.grid.requestLayout();
        }
        this.mPreviewScheduler.scheduleAll();
    }

    private void rebuildCardsFrom(
            @androidx.annotation.NonNull java.util.List<com.termux.shared.termux.shell.command.runner.terminal.TermuxSession> serviceSessions,
            @androidx.annotation.Nullable TabStripMetrics.Ops tabs) {
        if (tabs != null) {
            tabs.updateTabs(serviceSessions);
        }
        buildCards(serviceSessions);
        if (this.mCards.isEmpty()) {
            hide(false);
            return;
        }
        if (this.mViews.grid != null) {
            this.mViews.grid.requestLayout();
        }
        this.mPreviewScheduler.scheduleAll();
    }

    private void scrollToActiveTab(@androidx.annotation.NonNull TabStripMetrics.Ops tabs,
                                   @androidx.annotation.NonNull com.termux.app.TermuxService service) {
        final com.termux.terminal.TerminalSession current = this.mHost.getCurrentSession();
        final int activeIndex = current != null ? service.getIndexOfSession(current) : -1;
        if (activeIndex >= 0) {
            tabs.scrollToTabSession(current, activeIndex, true);
        }
    }

    private static boolean isOpeningFrameFor(@Nullable com.termux.app.terminal.overview.SessionOverviewController.Transition opening,
                                             @NonNull com.termux.terminal.TerminalSession session) {
        return opening != null && opening.frame != null && opening.session == session;
    }

    private boolean canRenderCardPreviews() {
        return mShowing && !mActivityStopped && mViews.grid != null;
    }

    public void onSessionTextChanged(@androidx.annotation.NonNull com.termux.terminal.TerminalSession session) {
        com.termux.app.terminal.overview.SessionOverviewCardView.Card card;
        com.termux.app.terminal.overview.SessionOverviewController.Transition opening = this.mTransition;
        if (isOpeningFrameFor(opening, session)) {
            opening.frame.markDirty();
        }
        com.termux.app.terminal.overview.SessionOverviewController.ClosingTransition closing = this.mClosingTransition;
        if (closing != null && closing.frame != null && closing.session == session) {
            closing.frame.markDirty();
        }
        if (!canRenderCardPreviews()) {
            return;
        }
        card = findCard(session);
        if (card == null) {
            return;
        }
        card.render.previewDirty = true;
        if (mTransition != null) {
            // The opening flight is still animating; do not capture a card preview inside the
            // publication callback that also wakes the flight frame.
            postPreviewRequest(card);
        } else {
            this.mPreviewScheduler.request(card);
        }
    }

    public void refreshTitles() {
        if (this.mShowing) {
            com.termux.terminal.TerminalSession current = this.mHost.getCurrentSession();
            for (com.termux.app.terminal.overview.SessionOverviewCardView.Card card : this.mCards) {
                if (card.render.closing && !card.model.session.isRunning() && card != this.mClosingCardAnimation) {
                    card.render.closing = false;
                    card.views.root.resetSwipeState();
                }
                this.mCardBinder.bindTab(card, card.model.session == current);
            }
        }
    }

    public void refreshSelection() {
        refreshTitles();
    }

    public void onActivityStopped() {
        if (this.mOpeningPreparation.isPending()) {
            cancelOpeningPreparation(false);
            return;
        }
        this.mTabAddFlight.cancel();
        cancelAddTabFlight(false, false);
        if (this.mClosingTransition == null) {
            cancelTerminalAddFlight(false, false);
        }
        if (this.mShowing) {
            this.mActivityStopped = true;
            this.mPreviewScheduler.cancelAllRetries(this.mCards);
            cancelOpeningGesture();
            this.mAddButtonMorph.cancel();
            cancelCardCloseAnimation();
            cancelTransition();
            cancelPendingClosingSelection();
            cancelClosingTransition();
            this.mAddButtonVisibility.cancelHide();
            if (isAtSessionLimit()) {
                this.mAddButtonVisibility.setVisible(false);
            } else {
                this.mAddButtonVisibility.setVisible(true);
                if (this.mViews.addButton != null) {
                    this.mViews.addButton.setEnabled(true);
                    com.termux.app.terminal.overview.OverviewAppearanceAnimation.reset(this.mViews.addButton);
                }
            }
            if (this.mViews.scrollView instanceof com.termux.app.terminal.overview.SessionOverviewScrollView) {
                ((com.termux.app.terminal.overview.SessionOverviewScrollView) this.mViews.scrollView).finishContentTransition();
            }
            this.mHost.keepExtraKeysPanelHiddenForOverview();
            if (this.mDragController != null) {
                this.mDragController.cancelForModelChange();
            }
            trimRendererCaches();
        }
    }

    /**
     * Release the thread-local preview renderers and their shared caches on the UI thread and both
     * background raster lanes. Used when the overview closes/stops and on system memory pressure.
     */
    public void trimRendererCaches() {
        TerminalPreviewRenderer.trimCurrentThreadRendererCache();
        mRasterizer.trimRendererCaches();
    }

    public void onActivityResumed() {
        this.mActivityStopped = false;
        this.mLastConfiguration = new android.content.res.Configuration(this.mHost.getResources().getConfiguration());
        if (this.mOpeningPreparation.isPending() || !this.mShowing || this.mViews.overlay == null) {
            return;
        }
        refreshActiveTerminalHighlightPreference();
        refreshCardTabMetrics();
        refreshPreviewThrottleInterval();
        hideLiveContent();
        this.mHost.hideTextInputPanelForOverview();
        this.mHost.keepExtraKeysPanelHiddenForOverview();
        com.termux.shared.view.KeyboardUtils.setSoftKeyboardAlwaysHiddenAndAdjustResize(this.mHost.getContext());
        this.mSoftKeyboardHiddenForResume = true;
        applyOverviewBackground();
        this.mInsetsController.extend();
        if (this.mInsetsController.isStatusBarExtended()) {
            this.mInsetsController.applyStatus(this.mOverlayBackgroundColor);
        }
        this.mViews.overlay.setVisibility(0);
        this.mAddButtonVisibility.updateForSessionLimit();
        this.mAddButtonMorph.syncTranslation();
        this.mViews.overlay.requestFocus();
        com.termux.shared.view.KeyboardUtils.hideSoftKeyboard(this.mHost.getContext(), this.mViews.overlay);
        if (this.mViews.grid != null) {
            updateGridAspect();
            this.mPreviewScheduler.markResizedDirty();
            this.mViews.grid.requestLayout();
        }
        this.mPreviewScheduler.scheduleAll();
    }

    public void onActivityDestroyed() {
        trimRendererCaches();
        this.mRasterizer.shutdown();
        this.mPreviewScheduler.stopObservingAllSessions();
        this.mTabAddFlight.cancel();
        cancelAddTabFlight(false, false);
        if (this.mClosingTransition == null) {
            cancelTerminalAddFlight(false, false);
        }
        if (this.mShowing) {
            onActivityStopped();
            clearScrollRestoreAfterLayout();
            this.mOpeningBackgroundPending = false;
            this.mShowing = false;
            this.mAddButtonMorph.cancel();
            this.mAddButtonVisibility.setVisible(false);
            this.mActivityStopped = false;
            this.mFocusController.clear();
            this.mSoftKeyboardHiddenForResume = false;
            releaseCards();
            this.mHost.cancelExtraKeysPanelOverview();
            this.mAnimatedExtraKeysPanel = null;
            clearLiveContent();
        }
    }

    @androidx.annotation.Nullable
    private com.termux.app.terminal.overview.SessionOverviewController.Transition prepareTransition(@androidx.annotation.NonNull com.termux.app.TermuxService service) {
        if (this.mViews.overlay == null || this.mViews.ghostLayer == null || this.mViews.contentArea == null) {
            return null;
        }
        final com.termux.app.terminal.overview.SessionOverviewController.Transition transition = new com.termux.app.terminal.overview.SessionOverviewController.Transition();
        final com.termux.view.TerminalView terminal = this.mHost.getActiveTerminalView();
        captureOpeningTerminalSource(transition, terminal);
        captureOpeningScrollbarMarksSource(transition, terminal);
        captureOpeningScrollbarThumbSource(transition, terminal);
        captureOpeningScrollToBottomButtonSource(transition, terminal);
        captureOpeningTabSources(transition, service);
        return transition;
    }

    private void captureOpeningTerminalSource(
            @androidx.annotation.NonNull com.termux.app.terminal.overview.SessionOverviewController.Transition transition,
            @androidx.annotation.Nullable com.termux.view.TerminalView terminal) {
        final android.graphics.Rect terminalContent = new android.graphics.Rect();
        final boolean terminalReady = terminal != null && terminal.isAttachedToWindow()
                && terminal.isShown()
                && terminal.getWidth() > 0 && terminal.getHeight() > 0;
        if (!terminalReady || !terminal.getTerminalContentBounds(terminalContent)) {
            return;
        }
        final com.termux.terminal.TerminalSession activeSession = this.mHost.getCurrentSession();
        final com.termux.terminal.TerminalEmulator activeEmulator = activeSession != null
                ? activeSession.getEmulator() : null;
        if (activeEmulator == null) {
            return;
        }
        try {
            transition.stretchGlyphGrid = stretchGlyphGridEnabled();
            transition.frame = createTerminalFrame(activeSession,
                    terminalContent.width(), terminalContent.height(),
                    terminalTextSizeDp(), transition.stretchGlyphGrid, 0, 0);
            if (transition.frame == null) {
                return;
            }
            transition.session = activeSession;
            transition.terminalSource = com.termux.app.terminal.overview.OverviewGhostGeometry.windowRectOf(terminal, terminalContent);
        } catch (java.lang.RuntimeException e) {
            transition.frame = null;
        }
    }

    private void captureOpeningTabSources(
            @androidx.annotation.NonNull com.termux.app.terminal.overview.SessionOverviewController.Transition transition,
            @androidx.annotation.NonNull com.termux.app.TermuxService service) {
        final TabStripMetrics.Ops tabs = this.mHost.getTabsStripOps();
        if (tabs == null) {
            return;
        }
        for (com.termux.shared.termux.shell.command.runner.terminal.TermuxSession termuxSession : service.getTermuxSessions()) {
            final com.termux.terminal.TerminalSession session = sessionOf(termuxSession);
            if (session == null) {
                continue;
            }
            final android.view.View tabView = tabs.findTabForSession(session);
            if (tabView == null || !tabView.isShown()) {
                continue;
            }
            final android.graphics.Rect bounds = com.termux.app.terminal.overview.OverviewGhostGeometry.windowRectOf(tabView);
            addTabSource(transition, session, tabView, tabs, bounds);
        }
    }

    /** Capture one visible tab view as a ghost source, including its close-button geometry. */
    private void addTabSource(
            @androidx.annotation.NonNull Transition transition,
            @androidx.annotation.NonNull com.termux.terminal.TerminalSession session,
            @androidx.annotation.NonNull android.view.View tabView,
            @androidx.annotation.NonNull TabStripMetrics.Ops tabs,
            @androidx.annotation.NonNull android.graphics.Rect bounds) {
        if (bounds.isEmpty()) {
            return;
        }
        final android.widget.TextView title = (android.widget.TextView) tabView.findViewById(com.termux.R.id.session_tab_title);
        final android.view.View closeButton = tabView.findViewById(com.termux.R.id.session_tab_close);
        final CloseChrome close = resolveCloseChrome(closeButton,
                title != null ? title.getCurrentTextColor() : -1);
        final float fallbackTextSize = this.mHost.getResources().getDimensionPixelSize(com.termux.R.dimen.terminal_tab_text_size);
        transition.tabSources.add(new OverviewTabGhostBuilder.SourceTab(session, tabView, title != null ? title.getCurrentTextColor() : -1, title != null ? title.getTextSize() : fallbackTextSize, title != null ? title.getTypeface() : null, tabs.getTabBackgroundColor(tabView), tabs.getTabCornerRadiusPx(), tabView.getPaddingStart(), tabView.getPaddingTop(), tabView.getPaddingEnd() + close.footprint, tabView.getPaddingBottom(), bounds, close.bounds, close.tint, close.alpha));
    }

    private static CloseChrome resolveCloseChrome(@androidx.annotation.Nullable android.view.View closeButton,
                                                  int titleTint) {
        if (closeButton == null || closeButton.getVisibility() != android.view.View.VISIBLE) {
            return new CloseChrome(0, null, titleTint, 0.7f);
        }
        int footprint = closeButton.getWidth();
        final float alpha = closeButton.getAlpha();
        final android.view.ViewGroup.LayoutParams params = closeButton.getLayoutParams();
        if (params instanceof android.view.ViewGroup.MarginLayoutParams) {
            footprint += ((android.view.ViewGroup.MarginLayoutParams) params).getMarginStart();
        }
        final android.graphics.Rect fullBounds =
                com.termux.app.terminal.overview.OverviewGhostGeometry.windowRectOf(closeButton);
        final android.graphics.Rect bounds = fullBounds.isEmpty() ? null : fullBounds;
        int tint = titleTint;
        if (closeButton instanceof android.widget.ImageButton) {
            final android.content.res.ColorStateList tintList =
                    ((android.widget.ImageButton) closeButton).getImageTintList();
            if (tintList != null) {
                tint = tintList.getDefaultColor();
            }
        }
        return new CloseChrome(footprint, bounds, tint, alpha);
    }

    /** Close-button geometry captured for one tab ghost. */
    private static final class CloseChrome {
        final int footprint;
        @androidx.annotation.Nullable
        final android.graphics.Rect bounds;
        final int tint;
        final float alpha;

        CloseChrome(int footprint, @androidx.annotation.Nullable android.graphics.Rect bounds,
                    int tint, float alpha) {
            this.footprint = footprint;
            this.bounds = bounds;
            this.tint = tint;
            this.alpha = alpha;
        }
    }

    /** Reuse the terminal ghost's layout params instead of allocating one per animation frame. */
    private void layoutTerminalGhost(@NonNull View ghost, @NonNull Rect rect) {
        OverviewGhostGeometry.layoutGhost(ghost, rect, mScratchGhostParams);
    }

    /**
     * Bounds of a direct card child in content coordinates with the card root's temporary
     * transition translation removed. Targets stay in the resting grid geometry even while the
     * card itself is following its tab.
     *
     * <p>The card's parent is measured instead of un-translating the card's own window rect:
     * window coordinates are rounded, so subtracting a fractional translation every frame would
     * make the target wobble by a pixel and feed that wobble back into the path.</p>
     */
    private boolean cardChildTarget(@NonNull SessionOverviewCardView.Card card, @NonNull View child,
                                    @NonNull int[] origin, @NonNull Rect out) {
        final View root = card.views.root;
        final float left;
        final float top;
        final ViewParent parent = root.getParent();
        if (parent instanceof View
                && localRect((View) parent, origin, mScratchLocation, out)) {
            final View parentView = (View) parent;
            left = out.left - parentView.getScrollX() + root.getLeft();
            top = out.top - parentView.getScrollY() + root.getTop();
        } else {
            if (!localRect(root, origin, mScratchLocation, out) || out.isEmpty()) {
                return false;
            }
            left = out.left - root.getTranslationX();
            top = out.top - root.getTranslationY();
        }
        out.set(
                Math.round(left + child.getLeft()),
                Math.round(top + child.getTop()),
                Math.round(left + child.getRight()),
                Math.round(top + child.getBottom()));
        return true;
    }
    private boolean cardTabTarget(@NonNull SessionOverviewCardView.Card card, @NonNull int[] origin,
                                  @NonNull Rect out) {
        return cardChildTarget(card, card.views.tab, origin, out);
    }

    /**
     * Install the decor cut-out at the bottom of the ghost layer. It is only needed when the
     * window is translucent: the terminal ghost paints its own background, so the fading window
     * colour must not also sit underneath it.
     */
    private void installBackdropHole() {
        mBackdropHole = null;
        if (mViews.ghostLayer == null || !mHost.isWallpaperVisibleBehindTerminal()) {
            return;
        }
        final BackdropHoleView hole = new BackdropHoleView(mHost.getContext());
        hole.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        mViews.ghostLayer.addView(hole, 0);
        mBackdropHole = hole;
    }

    /** Build the flying views at their captured source positions and hide what they replace. */
    private void installTransitionVisuals(@NonNull Transition transition) {
        if (mViews.ghostLayer == null || mViews.contentArea == null) {
            return;
        }
        mViews.ghostLayer.removeAllViews();
        installBackdropHole();

        final int[] origin = contentOrigin(mScratchOrigin);
        if (origin == null) {
            return;
        }

        if (transition.frame != null && transition.terminalSource != null) {
            final SessionOverviewCardView.Card active = findCard(mHost.getCurrentSession());
            if (active != null) {
                transition.activeCard = active;
                // The live source, not the card sitting in its final slot, owns the visual for
                // the duration of the flight.
                mCardBinder.setOutlineSuppressed(active, true);
                active.views.preview.setAlpha(0f);
                active.views.preview.setVisibility(View.INVISIBLE);
                final TopCropImageView ghost = new TopCropImageView(mHost.getContext());
                ghost.setImportantForAccessibility(
                        View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                ghost.setImageDrawable(new LiveTerminalDrawable(transition.frame));
                ghost.setStretchToFill(transition.stretchGlyphGrid);
                // At progress zero this is the live terminal, which is square and has no
                // outline. The radius grows with the flight toward the card.
                transition.terminalOutlineRadius = new float[] {0f};
                transition.terminalOutline =
                        OverviewCardTabMetrics.roundedOutline(transition.terminalOutlineRadius);
                ghost.setOutlineProvider(transition.terminalOutline);
                // This frame lands on a resting card whose stroke sits outside its preview.
                // Draw the flight stroke with the same geometry so removing the ghost cannot
                // swap an inner outline for an outer one on the final frame.
                ghost.enableOutsideBorder();
                transition.terminalSourceLocal = OverviewGhostGeometry.offsetRect(transition.terminalSource, origin);
                layoutTerminalGhost(ghost, transition.terminalSourceLocal);
                mViews.ghostLayer.addView(ghost);
                transition.terminalGhost = ghost;
                // The flight may not have painted its first frame yet. Cut the hole now so the
                // restored live decor never sits under the already-installed frame.
                if (mBackdropHole != null) {
                    mBackdropHole.setContent(transition.terminalSourceLocal, 0f,
                            mOverlayBackgroundColor, 0);
                }
            } else {
                // The flight has no destination card. Publish the overview grid now instead of
                // leaving the active session on the live grid with no hand-off to finish it.
                final TerminalSession deferred = transition.session;
                clearOpeningGridHandoff(deferred);
                applyGridToSession(mOverviewGrid, deferred);
                releaseFrame(transition);
            }
        }

        // The prompt marks and scrollbar thumb are overlays on the live terminal, not part of its
        // live frame. Give each a flying copy so it fades with the opening flight instead of
        // disappearing in the frame the live content is hidden. The mark copy goes into the
        // ghost layer before the strip copy, so chrome still paints over the bottom ticks; the
        // thumb stays in the overlay and keeps its existing strip-occlusion check.
        installOpeningScrollbarMarksGhost(transition, origin);
        // Keep every tab in the first frame. The opening scroll is restored only after the grid
        // has a real layout, so the set of cards that will be visible is not known yet. Removing
        // a tab from this copy before its target is known would make it vanish prematurely.
        installOpeningTabStripGhost(transition, origin);
        installOpeningScrollbarThumbGhost(transition, origin);
        installOpeningScrollToBottomButtonGhost(transition, origin);
        if (transition.activeCard != null) {
            // The terminal ghost owns the active slot from the first frame; its real pill must
            // not sit there while that ghost is still at the terminal source.
            hideCardPill(transition, transition.activeCard);
        }

        // The live terminal, strip and controls are already transparent (see
        // mLiveContent.hide()). The live terminal frame and strip copies are
        // therefore the only copies of those surfaces while the window background stays visible.
        applyOpeningCardAlpha(0f);
    }

    private static boolean isVisibleThumb(@Nullable View thumb) {
        return thumb != null && thumb.getVisibility() == View.VISIBLE && thumb.isAttachedToWindow();
    }

    private static boolean hasThumbSize(@NonNull View thumb) {
        return thumb.getWidth() > 0 && thumb.getHeight() > 0;
    }

    /**
     * Remember where the live prompt-mark overlay sits before the keyboard/panel hide can
     * relayout the terminal. The marks are a sibling of the terminal frame, so the opening copy
     * needs its own rectangle just like the scrollbar thumb.
     */
    private void captureOpeningScrollbarMarksSource(@NonNull Transition transition,
                                                    @Nullable TerminalView terminal) {
        if (terminal == null) {
            return;
        }
        final View marks = terminal.getScrollbarMarksView();
        if (marks == null || marks.getVisibility() != View.VISIBLE
                || !marks.isAttachedToWindow() || marks.getWidth() <= 0
                || marks.getHeight() <= 0) {
            return;
        }
        transition.scrollbarMarksSourceWindow = OverviewGhostGeometry.windowRectOf(marks);
    }

    /**
     * Capture the live scrollbar thumb at the same moment as the terminal frame. The thumb is
     * a sibling View, not part of the bitmap, and the keyboard/panel hide that follows can resize
     * the terminal before the flight is installed. Keeping the window rectangle and the drag
     * state here makes the opening copy match the pixels that were on screen, not whatever the
     * layout becomes a frame later.
     */
    private void captureOpeningScrollbarThumbSource(@NonNull Transition transition,
                                                    @Nullable TerminalView terminal) {
        if (terminal == null) {
            return;
        }
        final View thumb = terminal.getScrollbarThumbView();
        if (!isVisibleThumb(thumb) || !hasThumbSize(thumb)) {
            return;
        }
        // A pager mid-drag can clip part of the thumb; copy only the part the user could see.
        final Rect visible = new Rect();
        if (!thumb.getGlobalVisibleRect(visible)) {
            return;
        }
        // The thumb View keeps the full rest height, but its drawable bounds are the actual
        // capsule: anchored to the end the over-drag came from and shortened by the squash.
        // Reading them keeps the copy pixel-identical even when the handle is not at rest.
        final Rect capsule = new Rect();
        final Drawable background = thumb.getBackground();
        if (background != null) {
            capsule.set(background.getBounds());
        }
        if (capsule.isEmpty()) {
            capsule.set(0, 0, thumb.getWidth(), thumb.getHeight());
        }
        if (capsule.isEmpty()) {
            return;
        }
        final Rect thumbWindow = OverviewGhostGeometry.windowRectOf(thumb);
        capsule.offset(thumbWindow.left, thumbWindow.top);
        if (!capsule.intersect(visible)) {
            return;
        }
        transition.scrollbarThumbSourceWindow = capsule;
        transition.scrollbarThumbDragging = terminal.isScrollbarDragging();
    }

    /**
     * Capture the live scroll-to-bottom button at the same moment as the thumb. It is a sibling
     * of the terminal too, so the opening flight needs its own copy to fade and slide out like
     * the handle instead of disappearing with the hidden live content.
     */
    private void captureOpeningScrollToBottomButtonSource(@NonNull Transition transition,
                                                          @Nullable TerminalView terminal) {
        if (terminal == null) {
            return;
        }
        final View button = terminal.getScrollToBottomButtonView();
        if (button == null || button.getVisibility() != View.VISIBLE
                || !button.isShown() || !button.isAttachedToWindow()
                || button.getWidth() <= 0 || button.getHeight() <= 0) {
            return;
        }
        final float alpha = button.getAlpha();
        if (alpha <= 0f) {
            return;
        }
        final Rect bounds = OverviewGhostGeometry.windowRectOf(button);
        if (bounds.isEmpty()) {
            return;
        }
        transition.scrollToBottomButtonSourceWindow = bounds;
        transition.scrollToBottomButtonSourceAlpha = alpha;
    }

    /**
     * Copy the captured scroll-to-bottom button into the opening flight. It shares the handle's
     * rightward slide and midpoint fade, and is added after the thumb so it paints above it as
     * in the live page.
     */
    private void installOpeningScrollToBottomButtonGhost(@NonNull Transition transition,
                                                         @NonNull int[] origin) {
        if (mViews.overlay == null || transition.scrollToBottomButtonSourceWindow == null) {
            return;
        }
        if (scrollbarThumbUnderTabPanel(transition.scrollToBottomButtonSourceWindow)) {
            return;
        }
        final View ghost = createScrollToBottomButtonGhost(
                OverviewGhostGeometry.offsetRect(transition.scrollToBottomButtonSourceWindow, origin));
        if (ghost == null) {
            return;
        }
        ghost.setAlpha(transition.scrollToBottomButtonSourceAlpha);
        mViews.overlay.addView(ghost);
        transition.scrollToBottomButtonGhost = ghost;
        transition.scrollbarThumbShiftPx = scrollbarThumbShiftPx();
    }

    @Nullable
    private View createScrollToBottomButtonGhost(@NonNull Rect rect) {
        if (rect.isEmpty()) {
            return null;
        }
        final Resources resources = mHost.getResources();
        return OverviewGhostStyle.scrollToBottomButtonGhost(mHost.getContext(), rect,
                mHost.getFloatingButtonFill(), mHost.getFloatingButtonStroke(),
                mHost.getButtonText(),
                FloatingShadow.elevationPx(resources),
                FloatingShadow.color(resources, mHost.isCachedSchemeLight(),
                        R.fraction.floating_shadow_alpha));
    }

    /**
     * Copy the prompt marks into the opening flight. The marks are an overlay of the live
     * terminal, not part of its rendered frame, so they would otherwise vanish the moment the
     * live content is hidden. The copy fades to full transparency over the first half, then
     * leaves the overview grid alone.
     */
    private void installOpeningScrollbarMarksGhost(@NonNull Transition transition,
                                                   @NonNull int[] origin) {
        if (mViews.ghostLayer == null || transition.scrollbarMarksSourceWindow == null
                || transition.session == null) {
            return;
        }
        final TerminalView terminal = mHost.getActiveTerminalView();
        if (terminal == null) {
            return;
        }
        final Rect rect = OverviewGhostGeometry.offsetRect(
                transition.scrollbarMarksSourceWindow, origin);
        final ScrollbarMarksView ghost =
                createScrollbarMarksGhost(terminal, transition.session, rect);
        if (ghost == null) {
            return;
        }
        ghost.setAlpha(1f);
        mViews.ghostLayer.addView(ghost);
        transition.scrollbarMarksGhost = ghost;
    }

    /**
     * Build a mark overlay from the target session's snapshot and the live view's paint state.
     * Returns null when the session has no prompt marks, so an empty strip never gets a ghost.
     */
    @Nullable
    private ScrollbarMarksView createScrollbarMarksGhost(@NonNull TerminalView source,
                                                         @NonNull TerminalSession session,
                                                         @NonNull Rect rect) {
        final PromptMarksSnapshot snapshot = session.getGhosttyPromptMarks();
        if (snapshot.getRowCount() == 0) {
            return null;
        }
        final ScrollbarMarksView ghost = new ScrollbarMarksView(mHost.getContext());
        source.copyScrollbarMarksTo(session, ghost);
        ghost.setLayoutParams(OverviewGhostGeometry.frameParams(rect));
        return ghost;
    }

    /**
     * Copy the captured scrollbar thumb into the opening flight. The terminal frame never
     * contains the sibling thumb View, so without this copy the handle would vanish in the frame
     * the live content is hidden. The copy sits above that frame, slides right across the whole
     * opening flight, and reaches full transparency at the midpoint.
     */
    private void installOpeningScrollbarThumbGhost(@NonNull Transition transition,
                                                   @NonNull int[] origin) {
        if (mViews.overlay == null || transition.scrollbarThumbSourceWindow == null) {
            return;
        }
        // The strip already covers the captured handle. Its live alpha was faded by the strip,
        // and the strip is hidden while the overview is open, so flying a copy out would flash
        // a handle the user could not see at the moment of opening.
        if (scrollbarThumbUnderTabPanel(transition.scrollbarThumbSourceWindow)) {
            return;
        }
        final View ghost = createScrollbarThumbGhost(
                OverviewGhostGeometry.offsetRect(transition.scrollbarThumbSourceWindow, origin),
                transition.scrollbarThumbDragging);
        // Add the copy directly to the overlay, above the ghost layer: the lifted terminal ghost
        // carries the overview card's much larger Z, and a child Z only competes inside its own
        // parent. As a sibling of the ghost layer the thumb stays on top of the expanding terminal
        // even while that terminal is lifted.
        mViews.overlay.addView(ghost);
        transition.scrollbarThumbGhost = ghost;
        transition.scrollbarThumbShiftPx = scrollbarThumbShiftPx();
    }

    /**
     * The resting scrollbar thumb of {@code session}, in ghost-layer coordinates. Resolves the
     * destination before the pager switches pages, so the closing flight can fade the handle in
     * on the terminal it is returning to even when that page is not bound yet.
     */
    private interface ScrollBoundsComputer {
        boolean compute(@NonNull TerminalView geometryView, @NonNull TerminalEmulator emulator,
                        int topRow, int savedTranscriptRows, @NonNull RectF out);
    }

    private boolean resolveScrollbarThumbRect(@NonNull TerminalSession session,
                                              @NonNull int[] origin,
                                              @NonNull Rect out) {
        return resolveScrollAnchoredRect(session, origin, out, mScratchThumbRect,
                (geometryView, emulator, topRow, savedTranscriptRows, localOut) ->
                        geometryView.computeScrollbarThumbBounds(
                                emulator, topRow, savedTranscriptRows, localOut));
    }

    private boolean resolveScrollAnchoredRect(@NonNull TerminalSession session,
                                              @NonNull int[] origin,
                                              @NonNull Rect out,
                                              @NonNull RectF localBounds,
                                              @NonNull ScrollBoundsComputer computer) {
        final TerminalView geometryView = mHost.getActiveTerminalView();
        if (geometryView == null || geometryView.getWidth() <= 0
                || geometryView.getHeight() <= 0) {
            return false;
        }
        final TerminalEmulator emulator = session.getEmulator();
        if (emulator == null) {
            return false;
        }

        final TerminalView targetView = resolveBoundTerminalView(session);
        final int topRow;
        final int savedTranscriptRows;
        if (targetView != null && targetView.getWidth() > 0 && targetView.getHeight() > 0
                && targetView.getCurrentSession() == session) {
            // The page is already bound and holds the live scroll position; no remap applies.
            topRow = targetView.getTopRow();
            savedTranscriptRows = 0;
        } else {
            // The page will restore this stored position when it binds. Use the same values and
            // let the bounds computation apply the proportional transcript remap.
            topRow = mHost.getTextInputState().getScrollTopRow(session);
            savedTranscriptRows = mHost.getTextInputState().getScrollTranscriptRows(session);
        }
        if (!computer.compute(geometryView, emulator, topRow, savedTranscriptRows, localBounds)) {
            return false;
        }
        final Rect terminalWindow = OverviewGhostGeometry.windowRectOf(geometryView);
        out.set(
                terminalWindow.left + Math.round(localBounds.left),
                terminalWindow.top + Math.round(localBounds.top),
                terminalWindow.left + Math.round(localBounds.right),
                terminalWindow.top + Math.round(localBounds.bottom));
        OverviewGhostGeometry.offsetRect(out, origin, out);
        return !out.isEmpty();
    }

    @Nullable
    private TerminalView resolveBoundTerminalView(@NonNull TerminalSession session) {
        final SessionPagerManager pager = mHost.getSessionPagerManager();
        final TermuxService service = mHost.getTermuxService();
        if (pager == null || service == null) {
            return null;
        }
        final int index = service.getIndexOfSession(session);
        return index >= 0 ? pager.getPagerPageView(index) : null;
    }

    /**
     * One styled copy of the terminal scrollbar thumb. Alpha and translation are driven by the
     * flight; the style lives in {@link OverviewGhostStyle}.
     */
    @NonNull
    private View createScrollbarThumbGhost(@NonNull Rect rect, boolean dragging) {
        final Resources resources = mHost.getResources();
        return OverviewGhostStyle.scrollbarThumbGhost(mHost.getContext(), rect, dragging,
                mHost.getFloatingButtonFill(), mHost.getFloatingButtonStroke(),
                FloatingShadow.elevationPx(resources),
                FloatingShadow.color(resources, mHost.isCachedSchemeLight(),
                        R.fraction.floating_shadow_alpha));
    }

    private int scrollbarThumbShiftPx() {
        return Math.round(SessionOverviewTransitionMath.SCROLLBAR_THUMB_SHIFT_DP
                * mHost.getResources().getDisplayMetrics().density);
    }

    /** A scrollbar overlay copy can live outside the ghost layer, so removing the layer is not enough. */
    private static void removeScrollbarGhost(@Nullable View ghost) {
        if (ghost == null) {
            return;
        }
        final ViewParent parent = ghost.getParent();
        if (parent instanceof ViewGroup) {
            ((ViewGroup) parent).removeView(ghost);
        }
    }

    /**
     * Build one tab ghost for every strip tab whose session has a card in the grid.
     *
     * <p>This runs after {@link #scrollToActiveCard()}, not while the strip sources are captured:
     * the final overview viewport depends on the grid layout and on the remembered offset, both
     * of which are known only here. A card outside that viewport still owns a real grid slot, so
     * its tab flies to that slot as well and is clipped by the overlay at the same viewport edge
     * as the card. Only the thumbnail coupling depends on visibility; see
     * {@link #isCardThumbnailVisible}.</p>
     */
    private void installOpeningTabFlights(@NonNull Transition transition) {
        if (transition.tabFlightsInstalled) {
            return;
        }
        if (!isOpeningFlightReady()) {
            return;
        }
        final int[] origin = contentOrigin(mScratchOrigin);
        if (origin == null) {
            return;
        }

        final List<OverviewTabGhostBuilder.SourceTab> flying = collectFlyingSources(transition);
        if (!flying.isEmpty()) {
            installFlyingSources(transition, flying, origin);
        }
        transition.tabFlightsInstalled = true;
    }

    private boolean isOpeningFlightReady() {
        return mViews.ghostLayer != null && mViews.tabPanel != null && mViews.scrollView != null
                && mViews.grid != null && mViews.grid.isLaidOut();
    }

    @NonNull
    private List<OverviewTabGhostBuilder.SourceTab> collectFlyingSources(@NonNull Transition transition) {
        final List<OverviewTabGhostBuilder.SourceTab> flying = new ArrayList<>();
        for (OverviewTabGhostBuilder.SourceTab source : transition.tabSources) {
            final SessionOverviewCardView.Card card = findCard(source.session);
            if (card == null || card.views.root.getWidth() <= 0 || card.views.root.getHeight() <= 0) {
                continue;
            }
            flying.add(source);
        }
        return flying;
    }

    private void installFlyingSources(@NonNull Transition transition,
                                      @NonNull List<OverviewTabGhostBuilder.SourceTab> flying,
                                      @NonNull int[] origin) {
        for (OverviewTabGhostBuilder.SourceTab source : flying) {
            source.tabView.setVisibility(View.INVISIBLE);
            transition.hiddenTabs.add(source.tabView);
        }
        // The direct strip copy keeps every non-flying tab. Remove only the copies whose flying
        // ghost is about to be added, so the source slot never draws twice.
        final SessionOverviewTabStripGhostView strip = transition.tabPanelGhost;
        for (OverviewTabGhostBuilder.SourceTab source : flying) {
            final SessionOverviewCardView.Card card = findCard(source.session);
            if (card == null) {
                continue;
            }
            if (strip != null) {
                strip.removeTab(source.tabView);
            }
            addOpeningTabGhost(transition, source, card, origin);
            hideCardPill(transition, card);
        }
    }




    /** Create the pill and close-cross ghosts for one strip tab that is part of the flight. */
    private void addOpeningTabGhost(@NonNull Transition transition,
                                    @NonNull OverviewTabGhostBuilder.SourceTab source,
                                    @NonNull SessionOverviewCardView.Card card, @NonNull int[] origin) {
        final boolean cardVisible = isCardThumbnailVisible(card, origin);
        final OverviewTabGhostBuilder.OpeningTab built =
                tabGhostBuilder().createOpeningTab(source, card, origin);
        if (built == null) {
            return;
        }
        transition.tabGhosts.add(new TabGhost(card, source.tabView, built.view,
                built.background, built.sourceBounds, cardVisible, built.closeSourceAlpha));
    }

    /**
     * Hide a card's pill and close cross for the duration of a flight. The card keeps its slot;
     * the real views come back in cleanup so a cancelled flight never leaves an empty pill.
     */
    private static void hideCardPill(@NonNull Transition transition, @NonNull SessionOverviewCardView.Card card) {
        if (transition.hiddenPills.contains(card)) {
            return;
        }
        card.views.tab.setVisibility(View.INVISIBLE);
        card.views.close.setVisibility(View.INVISIBLE);
        transition.hiddenPills.add(card);
    }

    private OverviewTabGhostBuilder tabGhostBuilder() {
        return new OverviewTabGhostBuilder(mHost.getContext(), mViews.ghostLayer,
                mViews.tabPanel, mViews.newSessionTabButton, mHost.getTabsStripOps());
    }

    /**
     * Build the direct tab-strip copy for an opening flight. The live strip is transparent while
     * the overview is open, so without this copy the panel would disappear on the first frame.
     * Flying tabs are removed from this copy individually when their own ghost is installed.
     *
     * @return true when the copy was installed
     */
    private boolean installOpeningTabStripGhost(@NonNull Transition transition,
                                                @NonNull int[] origin) {
        if (mViews.ghostLayer == null || mViews.tabPanel == null) {
            return false;
        }
        final Rect panelWindow = OverviewGhostGeometry.windowRectOf(mViews.tabPanel);
        if (panelWindow.isEmpty()) {
            return false;
        }
        final SessionOverviewTabStripGhostView ghost = tabGhostBuilder()
                .createStrip(transition.tabSources, panelWindow, origin);
        if (ghost == null) {
            return false;
        }
        transition.tabPanelGhost = ghost;
        return true;
    }

    private boolean transitionTargetsReady(@NonNull Transition transition) {
        return gridTargetsReady() && activeCardTargetsReady(transition)
                && scrollbarMarksTargetReady(transition)
                && scrollbarThumbTargetReady(transition)
                && scrollToBottomButtonTargetReady(transition)
                && tabGhostTargetsReady(transition);
    }

    private boolean gridTargetsReady() {
        return mViews.grid != null && mViews.grid.isLaidOut()
                && mCardWidth > 0 && mCardHeight > 0;
    }

    private static boolean activeCardTargetsReady(@NonNull Transition transition) {
        if (transition.activeCard == null) {
            return true;
        }
        return viewHasSize(transition.activeCard.views.root)
                && viewHasSize(transition.activeCard.views.preview);
    }

    private static boolean viewHasSize(@NonNull View view) {
        return view.isLaidOut() && view.getWidth() > 0 && view.getHeight() > 0;
    }

    private static boolean scrollbarMarksTargetReady(@NonNull Transition transition) {
        return transition.scrollbarMarksGhost == null
                || viewHasSize(transition.scrollbarMarksGhost);
    }

    private static boolean scrollbarThumbTargetReady(@NonNull Transition transition) {
        return transition.scrollbarThumbGhost == null
                || viewHasSize(transition.scrollbarThumbGhost);
    }

    private static boolean scrollToBottomButtonTargetReady(@NonNull Transition transition) {
        return transition.scrollToBottomButtonGhost == null
                || viewHasSize(transition.scrollToBottomButtonGhost);
    }

    private static boolean tabGhostTargetsReady(@NonNull Transition transition) {
        for (TabGhost ghost : transition.tabGhosts) {
            if (!viewHasSize(ghost.card.views.root)) {
                return false;
            }
            if (ghost.card.views.tab.getWidth() <= 0 || ghost.card.views.tab.getHeight() <= 0) {
                return false;
            }
            if (ghost.closeGhost != null
                    && (ghost.card.views.close.getWidth() <= 0
                    || ghost.card.views.close.getHeight() <= 0)) {
                return false;
            }
        }
        return true;
    }

    @NonNull
    private static ValueAnimator createFlightAnimator(
            @NonNull ValueAnimator.AnimatorUpdateListener updateListener,
            @NonNull Runnable onFinished) {
        final ValueAnimator animator = SessionOverviewMotion.newProgressAnimator(
                SessionOverviewTransitionMath.DURATION_MS);
        SessionOverviewMotion.bindProgressAnimator(animator, updateListener, onFinished);
        return animator;
    }

    private void startTransition(@NonNull Transition transition) {
        if (mTransition != transition || transition.started) {
            return;
        }
        transition.started = true;
        if (mViews.grid != null) {
            mViews.grid.removeCallbacks(mStartTransitionRunnable);
        }
        // The active card may be in a row below the first 2x2 page. Put it on screen before the
        // first frame so the terminal does not fly toward a target outside the visible strip.
        // By now the grid has a real layout, so it is safe to retire the restore preference.
        scrollToActiveCard();
        mRestoreScrollOnOpen = false;
        revealPendingCard();
        // The overview viewport is final now, so every tab can be given its real grid-slot
        // destination. Cards outside the viewport still fly their tabs to/from that slot.
        installOpeningTabFlights(transition);
        applyTransitionProgress(transition, 0f);

        transition.animator = createFlightAnimator(
                animation -> applyTransitionProgress(transition,
                        (float) animation.getAnimatedValue()),
                () -> finishTransition(transition));
        transition.animator.start();
    }

    /**
     * Advance the opening flight. The terminal moves continuously; each tab moves, grows in
     * length and fades out toward the card size, is restyled once while invisible, then moves,
     * grows the rest of the way and fades in.
     */
    private void applyTransitionProgress(@NonNull Transition transition, float progress) {
        if (mTransition != transition) {
            return;
        }
        final float p = SessionOverviewTransitionMath.clamp01(progress);
        applyTransitionBackground(transition, p);
        applyTransitionScrollbarThumb(transition, p);
        applyOpeningCardAlpha(p);
        final int[] origin = contentOrigin(mScratchOrigin);
        applyOpeningFontHandoff(transition, p);
        if (transition.frame != null) {
            transition.frame.syncTransientState();
        }
        applyTerminalGhostFlight(transition, p, origin);
        applyBackdropHole(p, true);
        if (origin == null) {
            return;
        }
        applyTabGhostAlpha(transition, p);
        applyTabGhostProgress(transition, p, origin);
    }

    private void applyTransitionBackground(@NonNull Transition transition, float p) {
        if (!transition.backgroundTransition) {
            return;
        }
        mHost.applyWindowBackgroundColor(SessionOverviewTransitionMath.blendColor(
                transition.backgroundStart, transition.backgroundEnd, p));
    }

    private void applyTransitionScrollbarThumb(@NonNull Transition transition, float p) {
        // The scrollbar thumb keeps moving right for the whole flight, but its fade finishes at
        // the midpoint so it does not compete with the terminal frame on the way in. The marks
        // follow the same fade split, staying put while the handle slides away.
        applyScrollbarGhostProgress(transition.scrollbarMarksGhost,
                SessionOverviewTransitionMath.openingScrollbarMarksAlpha(p),
                transition.scrollbarThumbGhost,
                transition.scrollToBottomButtonGhost,
                SessionOverviewTransitionMath.openingScrollbarThumbTranslation(
                        p, transition.scrollbarThumbShiftPx),
                SessionOverviewTransitionMath.openingScrollbarThumbAlpha(p),
                transition.scrollToBottomButtonSourceAlpha);
    }

    private static void applyScrollbarGhostProgress(@Nullable View marksGhost,
                                                    float marksAlpha,
                                                    @Nullable View thumbGhost,
                                                    @Nullable View scrollToBottomButtonGhost,
                                                    float thumbTranslation,
                                                    float thumbAlpha,
                                                    float buttonAlphaMultiplier) {
        if (marksGhost != null) {
            marksGhost.setAlpha(marksAlpha);
        }
        if (thumbGhost != null) {
            thumbGhost.setTranslationX(thumbTranslation);
            thumbGhost.setAlpha(thumbAlpha);
        }
        if (scrollToBottomButtonGhost != null) {
            scrollToBottomButtonGhost.setTranslationX(thumbTranslation);
            scrollToBottomButtonGhost.setAlpha(buttonAlphaMultiplier * thumbAlpha);
        }
    }

    private void applyOpeningFontHandoff(@NonNull Transition transition, float p) {
        if (transition.fontHandoffApplied
                || !SessionOverviewTransitionMath.fontSizeSwitched(p)) {
            return;
        }
        transition.fontHandoffApplied = true;
        finishOpeningFontHandoff(transition);
    }

    /**
     * Lay out the flying terminal for this frame. The corner radius and hole flag stay in the
     * scratch fields for the backdrop cut-out, which runs right after this on the same frame.
     */
    private void applyTerminalGhostFlight(@NonNull Transition transition, float p,
                                          @Nullable int[] origin) {
        mScratchHoleRadius = 0f;
        mScratchHoleVisible = false;
        // The flying terminal owns the active card's outline for the whole opening flight.
        // Fading the resting card's outline in underneath it would draw the same translucent
        // stroke twice and make the last frame darker than the card left behind.
        if (transition.terminalGhost == null || transition.activeCard == null || origin == null) {
            return;
        }
        applyTerminalGhostHole(transition, p, origin);
        // The frame starts square and grows into the rounded card. The card's own outline stays
        // suppressed until the frame lands, so there is never a second outline in the grid slot.
        mScratchHoleRadius = SessionOverviewTransitionMath.lerp(
                0f, transition.activeCard.render.thumbnailCornerRadius, p);
        applyTerminalGhostOutline(transition);
        applyTerminalGhostBorderAndAlpha(transition, p);
    }

    private void applyTerminalGhostHole(@NonNull Transition transition, float p,
                                        @NonNull int[] origin) {
        // The active card's preview is the terminal flight's destination, not a companion of the
        // active tab. Read it without the card's temporary translation so the ghost always lands
        // in the resting grid slot.
        if (transition.terminalSourceLocal == null
                || !cardChildTarget(transition.activeCard, transition.activeCard.views.preview,
                        origin, mScratchTargetRect)) {
            return;
        }
        OverviewGhostGeometry.lerpRect(mScratchGhostRect, transition.terminalSourceLocal,
                mScratchTargetRect, p);
        mScratchHoleVisible = true;
        if (p < 1f) {
            OverviewGhostGeometry.clipFlightRectToSource(mScratchGhostRect, transition.frame);
        }
        layoutTerminalGhost(transition.terminalGhost, mScratchGhostRect);
    }

    private void applyTerminalGhostOutline(@NonNull Transition transition) {
        if (transition.terminalOutline == null) {
            return;
        }
        transition.terminalOutlineRadius[0] = mScratchHoleRadius;
        if (transition.terminalGhost != null) {
            transition.terminalGhost.invalidateOutline();
        }
    }

    private void applyTerminalGhostBorderAndAlpha(@NonNull Transition transition, float p) {
        // The outline that fades in over the second half is the active card's own
        // scheme-text-coloured highlight, not the translucent resting-card stroke.
        final SessionOverviewCardView.Card activeCard = transition.activeCard;
        applyFlightBorder(transition.terminalGhost, mCardStrokeWidth,
                mCardBinder.cardBorderColor(activeCard), mScratchHoleRadius,
                SessionOverviewTransitionMath.frameOutlineAlpha(p));
        transition.terminalGhost.setAlpha(SessionOverviewTransitionMath.ghostAlpha(p));
        // The hole stays until cleanup. Near the end the cut-out is tinted back to the overview
        // colour, so the real preview lands on the same backdrop the ghost had.
        applyPreviewAlpha(activeCard, SessionOverviewTransitionMath.previewAlpha(p));
    }

    private static void applyPreviewAlpha(
            @NonNull SessionOverviewCardView.Card card, float previewAlpha) {
        final ImageView preview = card.views.preview;
        if (previewAlpha <= 0f) {
            preview.setAlpha(0f);
            preview.setVisibility(View.INVISIBLE);
            return;
        }
        preview.setVisibility(View.VISIBLE);
        preview.setAlpha(previewAlpha);
    }

    private void applyBackdropHole(float p, boolean opening) {
        if (mBackdropHole == null) {
            return;
        }
        final int fillAlpha = Math.round(255f
                * mOverviewBackdropAlpha
                * SessionOverviewTransitionMath.overviewFillFraction(p, opening));
        mBackdropHole.setContent(scratchHoleRect(), mScratchHoleRadius,
                mOverlayBackgroundColor, fillAlpha);
    }

    @Nullable
    private Rect scratchHoleRect() {
        return mScratchHoleVisible ? mScratchGhostRect : null;
    }

    private void applyTabGhostAlpha(@NonNull Transition transition, float p) {
        if (transition.tabPanelGhost == null) {
            return;
        }
        transition.tabPanelGhost.setAlpha(SessionOverviewTransitionMath.openingTabPanelAlpha(p));
    }

    private void applyTabGhostProgress(@NonNull Transition transition, float p,
                                       @NonNull int[] origin) {
        for (TabGhost ghost : transition.tabGhosts) {
            applyTabGhostFrame(transition, ghost, p, origin);
        }
    }

    private void applyTabGhostFrame(@NonNull Transition transition, @NonNull TabGhost ghost,
                                    float p, @NonNull int[] origin) {
        // The source strip tab and the card pill both stay bound while the flight runs. Copy the
        // current page's progress each frame so the visible ghost follows OSC 9;4 updates instead
        // of freezing the values captured when the flight was built.
        ghost.background.syncProgressFrom(ghost.targetApplied
                ? ghost.card.views.tab.getBackground()
                : ghost.sourceTabView.getBackground());
        // Transform at the midpoint of the invisible gap, not at the start of the fade-in, so a
        // dropped frame cannot expose the size/style change.
        if (!ghost.targetApplied && p >= SessionOverviewTransitionMath.TAB_MOTION_SPLIT) {
            ghost.targetApplied = applyOpeningTabTarget(ghost, origin);
        }
        // The active card belongs to the terminal frame, which is already shrinking into its
        // final slot. A card that is visible in the viewport follows its tab so the thumbnail
        // moves with it. An off-screen card stays in its slot: only its tab flies to that slot,
        // so an unseen thumbnail can never be dragged into view.
        final boolean companion = SessionOverviewTransitionMath.tabCarriesCard(
                ghost.cardVisible, ghost.card == transition.activeCard);
        // From the moment the thumbnail starts to appear, the tab and card are one pair. Let the
        // terminal window cover that pair; a tab still travelling without its thumbnail stays
        // above the terminal. The active card's tab is never reparented.
        final boolean thumbnailVisible = companion
                && SessionOverviewTransitionMath.openingCardAlpha(p) > 0f;
        OverviewGhostGeometry.applyTabGhostZ(ghost.view, thumbnailVisible, 0f);
        if (ghost.targetApplied) {
            applyTabGhostTarget(ghost, p, origin, companion);
            return;
        }
        applyTabGhostSource(ghost, p, origin, companion);
    }

    private void applyTabGhostTarget(@NonNull TabGhost ghost, float p,
                                     @NonNull int[] origin, boolean companion) {
        final float targetAlpha = SessionOverviewTransitionMath.tabTargetAlpha(p);
        final float targetPath = SessionOverviewTransitionMath.tabTargetPathFraction(p);
        ghost.view.setAlpha(targetAlpha);
        if (ghost.targetBounds != null) {
            // Read the destination again every frame: the grid can be scrolled while the flight
            // runs, and the tab (and its card) must land on the slot's current position, not the
            // one captured when the target style was applied.
            final Rect liveTarget = cardTabTarget(ghost.card, origin, mScratchTargetRect)
                    ? mScratchTargetRect : ghost.targetBounds;
            OverviewGhostGeometry.resizeTabGhostAlongPath(ghost.view, ghost.targetBounds,
                    ghost.sourceBounds, liveTarget, targetPath);
            if (companion) {
                OverviewGhostGeometry.moveCardWithTab(ghost.card.views.root, liveTarget,
                        ghost.sourceBounds, liveTarget, targetPath);
            }
        }
        // The cross is a child of the tab root, so the root's alpha, translation and current
        // width already carry it inside the pill's right edge. Only its own opacity changes here.
        ghost.closeGhost.setAlpha(ghost.closeTargetApplied
                ? ghost.card.views.close.getAlpha() : 0f);
    }

    private void applyTabGhostSource(@NonNull TabGhost ghost, float p,
                                     @NonNull int[] origin, boolean companion) {
        ghost.view.setAlpha(SessionOverviewTransitionMath.tabSourceAlpha(p));
        final float sourcePath = SessionOverviewTransitionMath.tabSourcePathFraction(p);
        if (cardTabTarget(ghost.card, origin, mScratchTargetRect)) {
            OverviewGhostGeometry.resizeTabGhostAlongPath(ghost.view, ghost.sourceBounds,
                    ghost.sourceBounds, mScratchTargetRect, sourcePath);
            if (companion) {
                OverviewGhostGeometry.moveCardWithTab(ghost.card.views.root, mScratchTargetRect,
                        ghost.sourceBounds, mScratchTargetRect, sourcePath);
            }
        }
        // The source cross, if any, is part of the same rigid tab body. An inactive strip tab
        // has none, so its target cross stays invisible until the hand-off.
        ghost.closeGhost.setAlpha(ghost.closeSourceAlpha);
    }

    /**
     * Put one opening tab ghost at its final card position and style.
     *
     * <p>This runs at most once per ghost, while the ghost is invisible. The card's already
     * rendered title is borrowed verbatim instead of being rebuilt for the ghost's padding or
     * for an intermediate width. After this, the fade-in only moves and resizes the pill and
     * changes its alpha; its laid-out title is never measured again. Returns false when the card
     * has not been laid out yet, in which case the ghost stays invisible and the call is retried
     * on the next frame.</p>
     */
    private boolean applyOpeningTabTarget(@NonNull TabGhost ghost, @NonNull int[] origin) {
        if (!cardTabTarget(ghost.card, origin, mScratchTargetRect)
                || mScratchTargetRect.isEmpty()) {
            return false;
        }

        ghost.targetBounds = new Rect(mScratchTargetRect);
        final TextView finalPill = ghost.card.views.tab;
        ghost.view.setLayoutParams(OverviewGhostGeometry.frameParams(mScratchTargetRect));
        ghost.view.setTitleFlightSize(mScratchTargetRect.width(), mScratchTargetRect.height());
        ghost.title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,
                finalPill.getTextSize());
        ghost.title.setTextColor(finalPill.getCurrentTextColor());
        ghost.title.setPaintFlags(finalPill.getPaintFlags());
        // The target half is the card pill, which deliberately has no strip stroke or shadow.
        OverviewGhostStyle.applyCardTabChrome(ghost.view, ghost.background, finalPill,
                ghost.card.render.tabBackgroundColor, mCardTabMetrics.tabCornerRadius());
        ghost.title.setPadding(finalPill.getPaddingLeft(), finalPill.getPaddingTop(),
                finalPill.getPaddingRight(), finalPill.getPaddingBottom());
        // Borrow the card's rendered title verbatim. Re-rendering the full string at the ghost's
        // padding can choose different soft breaks even when the target pill is identical.
        OverviewGhostStyle.copyRenderedTitle(ghost.title, finalPill);
        if (cardChildTarget(ghost.card, ghost.card.views.close, origin, mScratchCloseRect)
                && !mScratchCloseRect.isEmpty()) {
            ghost.view.setCloseBounds(OverviewGhostStyle.closeLocalRect(ghost.targetBounds, mScratchCloseRect));
            OverviewGhostStyle.applyCloseAppearance(ghost.closeGhost, ghost.card.views.close, ghost.card.model.textColor);
            ghost.closeGhost.setAlpha(ghost.card.views.close.getAlpha());
            ghost.closeTargetApplied = true;
        }
        return true;
    }

    private void finishTransition(@NonNull Transition transition) {
        if (mTransition != transition) {
            return;
        }
        applyTransitionProgress(transition, 1f);
        final SessionOverviewCardView.Card active = transition.activeCard;
        cleanupTransition(transition);
        // Geometry callbacks can arrive while the flight is in the air, but the flight freezes
        // every session except the one that hands off at its midpoint. Apply the final overview
        // grid once now, after the animation has landed, so late viewport changes still reach
        // the other sessions without rebuilding them frame by frame.
        if (mShowing && mOverviewGrid != null) {
            refreshSessionSizesToCurrentWindow(mOverviewGrid);
        }
        // The live ghost may have shown output that the card bitmap did not have yet. Repaint
        // the slot from the same emulator now that the card is visible again. Post it so the
        // landing frame does not also capture and schedule a card preview.
        if (active != null && mCards.contains(active)) {
            active.render.previewDirty = true;
            postPreviewRequest(active);
        }
        applyPendingStretchGridRefresh();
    }

    /**
     * Fade the grid as one group instead of issuing an alpha change for every card. The active
     * card draws nothing during the flight: its preview, pill and border are suppressed while
     * the terminal frame owns its slot, so a single group alpha is visually identical to
     * fading only its neighbours.
     */
    private void applyOpeningCardAlpha(float progress) {
        if (mViews.grid == null) {
            return;
        }
        mViews.grid.setAlpha(SessionOverviewTransitionMath.openingCardAlpha(progress));
    }

    /** Abort the flight and put every real view back where it belongs. */
    private void cancelTransition() {
        final Transition transition = mTransition;
        if (transition == null) {
            return;
        }
        if (transition.started) {
            applyTransitionProgress(transition, 1f);
        }
        cleanupTransition(transition);
    }

    private void cleanupTransition(@NonNull Transition transition) {
        if (mTransition != transition) {
            return;
        }
        mTransition = null;
        // A flight cancelled before its midpoint never resized the active session. Later
        // geometry passes will publish the overview grid if the overview stays open; a close
        // wants to keep the live terminal grid it already has.
        clearOpeningGridHandoff(transition.session);
        cancelTransitionCallbacks(transition);
        SessionOverviewMotion.cancel(transition.animator);
        transition.animator = null;
        restoreHiddenChrome(transition);
        resetCardVisuals();
        restoreActiveCard(transition);
        if (transition.backgroundTransition) {
            // The flight may be cancelled before its first frame. The overview backdrop must
            // still be the terminal colour, not the app colour captured at the start.
            mHost.applyOverviewWindowBackground(transition.backgroundEnd);
        }
        releaseTransitionArtifacts(transition);
    }

    private void cancelTransitionCallbacks(@NonNull Transition transition) {
        if (mViews.grid != null) {
            mViews.grid.removeCallbacks(mStartTransitionRunnable);
        }
        if (mViews.overlay != null && transition.startFallback != null) {
            mViews.overlay.removeCallbacks(transition.startFallback);
            transition.startFallback = null;
        }
    }

    private void restoreHiddenChrome(@NonNull Transition transition) {
        for (View tab : transition.hiddenTabs) {
            tab.setVisibility(View.VISIBLE);
        }
        for (SessionOverviewCardView.Card card : transition.hiddenPills) {
            card.views.tab.setVisibility(View.VISIBLE);
            card.views.close.setVisibility(View.VISIBLE);
        }
    }

    private void resetCardVisuals() {
        for (SessionOverviewCardView.Card card : mCards) {
            SessionOverviewCardView.resetVisual(card.views.root);
        }
        if (mViews.grid != null) {
            mViews.grid.setAlpha(1f);
        }
    }

    private void restoreActiveCard(@NonNull Transition transition) {
        if (transition.activeCard != null) {
            transition.activeCard.views.preview.setAlpha(1f);
            transition.activeCard.views.preview.setVisibility(View.VISIBLE);
            mCardBinder.setOutlineSuppressed(transition.activeCard, false);
        }
    }

    private void releaseTransitionArtifacts(@NonNull Transition transition) {
        if (transition.terminalGhost != null) {
            transition.terminalGhost.setImageDrawable(null);
        }
        if (mViews.ghostLayer != null) {
            mViews.ghostLayer.removeAllViews();
        }
        mBackdropHole = null;
        releaseFrame(transition);
        transition.terminalGhost = null;
        transition.terminalOutline = null;
        transition.tabPanelGhost = null;
        removeScrollbarGhost(transition.scrollbarMarksGhost);
        transition.scrollbarMarksGhost = null;
        removeScrollbarGhost(transition.scrollbarThumbGhost);
        transition.scrollbarThumbGhost = null;
        removeScrollbarGhost(transition.scrollToBottomButtonGhost);
        transition.scrollToBottomButtonGhost = null;
    }

    /** Release sources captured for a transition that was never installed. */
    private static void discardTransition(@Nullable Transition transition) {
        if (transition == null) {
            return;
        }
        releaseFrame(transition);
        transition.tabSources.clear();
    }

    private static void releaseFrame(@Nullable Transition transition) {
        if (transition == null || transition.frame == null) {
            return;
        }
        transition.frame.release();
        transition.frame = null;
        transition.session = null;
    }

    private static void releaseClosingFrame(@NonNull ClosingTransition transition) {
        if (transition.frame == null) {
            return;
        }
        transition.frame.release();
        transition.frame = null;
    }

    // ── Closing transition ─────────────────────────────────────────────────

    /**
     * Prepare the exact reverse of the opening terminal flight: the selected card grows back into
     * the terminal grid.
     *
     * <p>Both ends of the flight are the glyph grid, not the whole {@link TerminalView}. The
     * view's background margins are absent from the card, so including them would make the
     * expansion change aspect ratio and jump when the live terminal takes over. The frame is a
     * fixed-size {@link TerminalFrameSource} painted through {@link TerminalPreviewRenderer},
     * which keeps the terminal background at the configured alpha and lets output, cursor and
     * grid changes repaint the flight. The decor cut-out keeps the fading overview colour behind
     * it from stacking a second layer. A background session has no attached terminal view, so its
     * emulator is used directly; no second TerminalView is created and no bitmap fallback is
     * kept.</p>
     */
    @Nullable
    private ClosingTransition prepareClosingTransition(@NonNull SessionOverviewCardView.Card card,
                                                       @Nullable LiftStart liftStart) {
        if (!closingViewsReady() || !cardRootHasSize(card)) {
            return null;
        }
        final int[] origin = contentOrigin(mScratchOrigin);
        if (origin == null) {
            return null;
        }
        final ClosingTransition transition = createClosingTransition(card, liftStart, origin);
        if (transition == null) {
            return null;
        }
        if (!installClosingVisuals(transition)) {
            releaseClosingFrame(transition);
            return null;
        }
        installClosingChrome(transition, origin);
        return transition;
    }

    private boolean closingViewsReady() {
        return mViews.overlay != null && mViews.ghostLayer != null && mViews.contentArea != null;
    }

    private static boolean cardRootHasSize(@NonNull SessionOverviewCardView.Card card) {
        return card.views.root.isLaidOut()
                && card.views.root.getWidth() > 0 && card.views.root.getHeight() > 0;
    }

    @Nullable
    private ClosingTransition createClosingTransition(@NonNull SessionOverviewCardView.Card card,
                                                      @Nullable LiftStart liftStart,
                                                      @NonNull int[] origin) {
        final Rect cardStart = cardStartRect(liftStart, card, origin);
        if (!isUsableRect(cardStart)) {
            return null;
        }
        if (card.model.session.getEmulator() == null) {
            return null;
        }
        // The closing flight must land on the target's normal grid, not on the grid of the
        // session that happens to be active. The active view supplies only the pager slot
        // geometry, which is the same for every page; its emulator may still be on the overview
        // grid, and the target may never have been the active page at all.
        final TerminalView terminal = mHost.getActiveTerminalView();
        final ViewportGrid terminalGrid = terminalGridForViewport(terminal);
        final Rect terminalTarget = new Rect();
        if (!fillTerminalTarget(terminalGrid, origin, terminalTarget)) {
            return null;
        }

        // The first half of the expansion is the resting card growing, so make sure the session
        // really carries the overview grid the card preview was rendered from. This is a no-op
        // for the normal overview, which has already published that grid to every session.
        applyGridToSession(mOverviewGrid, card.model.session);
        // The live-terminal grid is applied at the midpoint, not here. Keeping the overview grid
        // for the first half makes the frame start with the same grid content as the card; the
        // second half then expands at the terminal pitch and lands on the live view without a
        // late reflow. terminalGrid is built from the target's normal font and the pager slot, so
        // it is valid whether or not this session was the active one before the overview opened.

        // The target terminal is live even when its page is not current. Output arriving during
        // the expansion repaints this raster through onSessionTextChanged(), and the fixed size
        // keeps the flight geometry stable. The frame starts at the overview pitch and switches
        // to the live terminal pitch halfway through the expansion.
        final boolean stretchGlyphGrid = stretchGlyphGridEnabled();
        final int previewWidth = stretchGlyphGrid ? cardPreviewTargetWidth(card) : 0;
        final int previewHeight = stretchGlyphGrid ? cardPreviewTargetHeight(card) : 0;
        final TerminalFrameSource frame = createTerminalFrame(card.model.session,
                terminalTarget.width(), terminalTarget.height(),
                previewTextSizeDp(), stretchGlyphGrid, previewWidth, previewHeight);
        if (frame == null) {
            return null;
        }

        final ClosingTransition transition = new ClosingTransition(card, frame,
                cardStart, terminalTarget, stretchGlyphGrid);
        transition.terminalGrid = terminalGrid;
        transition.startCornerRadius = card.render.thumbnailCornerRadius;
        if (liftStart != null && !applyLiftStart(transition, liftStart)) {
            releaseClosingFrame(transition);
            return null;
        }
        return transition;
    }

    @Nullable
    private Rect cardStartRect(@Nullable LiftStart liftStart,
                               @NonNull SessionOverviewCardView.Card card,
                               @NonNull int[] origin) {
        return liftStart != null ? new Rect(liftStart.previewRect) : localRect(card.views.preview, origin);
    }

    private static boolean isUsableRect(@Nullable Rect rect) {
        return rect != null && !rect.isEmpty();
    }

    private boolean fillTerminalTarget(@Nullable ViewportGrid terminalGrid,
                                       @NonNull int[] origin, @NonNull Rect target) {
        return terminalTargetLocal(
                terminalGrid != null ? terminalGrid.columns : 0,
                terminalGrid != null ? terminalGrid.rows : 0,
                origin, target);
    }

    /**
     * Build the one transition-frame source used by both the opening and closing flights.
     *
     * <p>The source always paints through {@link TerminalPreviewRenderer}, so the live-side and
     * card-side endpoints share the renderer, image pass and buffer policy instead of keeping a
     * separate transition implementation. The caller passes the pitch of the endpoint the flight
     * starts from: the live terminal pitch on opening and the overview pitch on closing. The other
     * pitch is installed at the midpoint by {@link #finishOpeningFontHandoff} or
     * {@link #finishClosingFontHandoff}.</p>
     */
    @Nullable
    private TerminalFrameSource createTerminalFrame(@NonNull TerminalSession session,
                                                    int width, int height,
                                                    int initialTextSizeDp,
                                                    boolean stretchGlyphGrid,
                                                    int stretchedPreviewTargetWidth,
                                                    int stretchedPreviewTargetHeight) {
        try {
            return new TerminalFrameSource(session, mRasterizer, width, height,
                    initialTextSizeDp, previewDensity(), previewTypeface(),
                    previewBackgroundTransparency(), stretchGlyphGrid,
                    stretchedPreviewTargetWidth, stretchedPreviewTargetHeight,
                    () -> scrollTopRow(session));
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private boolean applyLiftStart(@NonNull ClosingTransition transition,
                                   @NonNull LiftStart liftStart) {
        transition.liftedStart = true;
        transition.startAlpha = liftStart.alpha;
        transition.startScale = liftStart.scale;
        transition.startLiftZ = liftStart.liftZ;
        transition.shadowColor = liftStart.shadowColor;
        final android.content.res.Resources res = mHost.getResources();
        transition.startElevationPx = FloatingShadow.overviewCardElevationPx(res);
        if (liftStart.addButtonSource == null) {
            return true;
        }
        final OverviewAddTabGhostView overlayGhost = mTerminalAddFlight.overlayGhost();
        if (overlayGhost == null || overlayGhost.getParent() == null) {
            return false;
        }
        transition.addButtonSource = liftStart.addButtonSource;
        transition.addButtonSourceGhost = overlayGhost;
        transition.startCornerRadius = liftStart.addButtonSource.radius;
        transition.startElevationPx = liftStart.addButtonSource.elevationPx;
        return true;
    }

    private void installClosingChrome(@NonNull ClosingTransition transition,
                                      @NonNull int[] origin) {
        // The terminal frame has no marks or thumb; reverse the opening copies above it during
        // the expansion. A target without a scrollbar has nothing to bring back. The thumb is
        // installed second so it paints above the marks.
        installClosingScrollbarMarksGhost(transition, origin);
        installClosingScrollbarThumbGhost(transition, origin);
        // Install the flying pills first: each one hides its real target tab, so the panel
        // copy built afterwards has an empty slot for every ghost to land in instead of
        // drawing the returning tabs twice. The ghosts are brought back above the copy below.
        installClosingTabVisuals(transition, origin);
        // The add-button source has no card-tab flight, so its new strip tab needs its own
        // target-phase ghost. Install it after the other ghosts (which hide their real target
        // tabs) and before the panel copy, so the copy has an empty slot for it too.
        installClosingNewTabGhost(transition, origin);
        // Hide the strip + before the panel copy, exactly like a returning tab: the ghost
        // is the only copy until it lands in the empty slot. The add-button source has already
        // consumed the button, so the strip + stays in the panel copy instead.
        if (transition.addButtonSource == null) {
            mTabAddFlight.prepare(true);
        }
        installClosingTabStripGhost(transition, origin);
        for (ClosingTabGhost ghost : transition.tabGhosts) {
            ghost.view.bringToFront();
        }
        if (transition.newTabGhost != null) {
            transition.newTabGhost.view.bringToFront();
        }
        if (transition.addButtonSourceGhost != null) {
            // The source button owns the bottom-right corner for the first quarter. The thumb
            // ghost is a later direct child of the overlay, so bring the button back above it.
            transition.addButtonSourceGhost.bringToFront();
        }
    }

    private boolean installClosingVisuals(@NonNull ClosingTransition transition) {
        if (mViews.ghostLayer == null) {
            return false;
        }
        mViews.ghostLayer.removeAllViews();
        installBackdropHole();
        final TopCropImageView ghost = new TopCropImageView(mHost.getContext());
        ghost.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        ghost.setImageDrawable(new LiveTerminalDrawable(transition.frame));
        final boolean addButtonSource = transition.addButtonSource != null;
        // The add-button source is square while the terminal frame has its own aspect. Cover the
        // square with the image so no transparent strip appears below it during the hand-off; the
        // scale converges to an exact fit when the ghost reaches the terminal rect.
        ghost.setCenterCrop(addButtonSource);
        // The frame and the resting preview use the same independent-axis mapping when the
        // setting is on. Center-crop above keeps precedence for the special square source.
        ghost.setStretchToFill(transition.stretchGlyphGrid);
        // The terminal image is invisible on the first add-button frame; the source ghost owns
        // the pixels. The view itself stays opaque so the elevation shadow is already present.
        ghost.setAlpha(addButtonSource ? 1f : 0f);
        if (addButtonSource) {
            ghost.setImageAlpha(0);
        }
        // The card's own outline is suppressed once this frame can paint; the frame starts with
        // the card's rounded shape so the hand-off at progress zero is invisible. The add-button
        // source uses its own circular radius.
        transition.terminalOutlineRadius = new float[] {transition.startCornerRadius};
        transition.terminalOutline =
                OverviewCardTabMetrics.roundedOutline(transition.terminalOutlineRadius);
        ghost.setOutlineProvider(transition.terminalOutline);
        // A normal card source starts with the same outside stroke the resting card would show.
        // The add-button source keeps its image and stroke inside the button circle it starts
        // from, so only that source still needs the view-outline clip.
        if (addButtonSource) {
            ghost.setClipToOutline(true);
        } else {
            ghost.enableOutsideBorder();
        }
        layoutTerminalGhost(ghost, transition.cardStartLocal);

        // The hover shadow transfers to the ghost so it does not vanish the moment the card's
        // preview is hidden. applyClosingProgress fades its colour alpha out with the expansion.
        // clipBounds would clip that elevation shadow to the bitmap rectangle; the image is
        // already kept inside its rounded shape, so let the shadow render outside it.
        if (transition.liftedStart) {
            ghost.setSkipClipBounds(true);
            FloatingShadow.apply(ghost, transition.startElevationPx,
                    transition.shadowColor);
        }
        mViews.ghostLayer.addView(ghost);
        transition.terminalGhost = ghost;
        if (addButtonSource) {
            // The source ghost is a sibling above the whole ghost layer for the crossfade. Keep
            // its shadow until the terminal ghost is laid out; if that happens before the first
            // frame, applyClosingProgress hands the shadow over in the same synchronous pass, so
            // the first drawn frame still has exactly one shadow.
            transition.addButtonSourceGhost.bringToFront();
            // The animator callback runs before the traversal that lays the ghost out, so the
            // next applyClosingProgress() can still see isLaidOut()==false. Hand the shadow over
            // from the layout callback instead: it runs after layout and before the first draw,
            // which is the only moment where both shadows could otherwise be painted together.
            ghost.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                @Override
                public void onLayoutChange(View v, int left, int top, int right, int bottom,
                                           int oldLeft, int oldTop, int oldRight, int oldBottom) {
                    if (ghost.getWidth() <= 0 || ghost.getHeight() <= 0) {
                        return;
                    }
                    ghost.removeOnLayoutChangeListener(this);
                    handOffAddButtonSourceShadow(transition);
                }
            });
        }
        // Do not cut the decor yet: the ghost is still transparent until the first progress
        // frame, and CLEAR would erase the card preview underneath it for one frame. A normal
        // card also keeps its outline until that first ready frame, so the exit never starts
        // with an outline-less card while the ghost waits for layout.
        if (addButtonSource) {
            mCardBinder.setOutlineSuppressed(transition.card, true);
            transition.outlineHandoffApplied = true;
        }
        transition.tabBaseAlpha = transition.card.views.tab.getAlpha();
        transition.closeBaseAlpha = transition.card.views.close.getAlpha();
        return true;
    }

    /**
     * The reverse of the opening mark copy: start fully transparent and fade in over the second
     * half while the terminal expands back into place.
     */
    private void installClosingScrollbarMarksGhost(@NonNull ClosingTransition transition,
                                                   @NonNull int[] origin) {
        if (mViews.ghostLayer == null) {
            return;
        }
        final TerminalView terminal = mHost.getActiveTerminalView();
        if (terminal == null) {
            return;
        }
        final Rect rect = new Rect();
        if (!resolveScrollbarMarksRect(transition.session, origin, rect)) {
            return;
        }
        final ScrollbarMarksView ghost =
                createScrollbarMarksGhost(terminal, transition.session, rect);
        if (ghost == null) {
            return;
        }
        ghost.setAlpha(0f);
        mViews.ghostLayer.addView(ghost);
        transition.scrollbarMarksGhost = ghost;
    }

    /**
     * Window rectangle of the target terminal's mark strip. Every pager page shares the same
     * content-slot geometry, so the active page's strip is the right frame even while the target
     * page is still off-screen; only the target's mark snapshot is copied into the ghost.
     */
    private boolean resolveScrollbarMarksRect(@NonNull TerminalSession session,
                                              @NonNull int[] origin,
                                              @NonNull Rect out) {
        final TerminalView geometryView = mHost.getActiveTerminalView();
        if (geometryView == null) {
            return false;
        }
        View marks = geometryView.getScrollbarMarksView();
        if (!hasScrollbarMarksSize(marks)) {
            final TerminalView targetView = resolveBoundTerminalView(session);
            marks = targetView != null ? targetView.getScrollbarMarksView() : null;
        }
        if (!hasScrollbarMarksSize(marks)) {
            return false;
        }
        OverviewGhostGeometry.windowRectOf(marks, mScratchLocation, out);
        OverviewGhostGeometry.offsetRect(out, origin, out);
        return !out.isEmpty();
    }

    private static boolean hasScrollbarMarksSize(@Nullable View marks) {
        return marks != null && marks.isAttachedToWindow()
                && marks.getWidth() > 0 && marks.getHeight() > 0;
    }

    /**
     * The reverse of the opening thumb copy: start shifted right and transparent, slide back to
     * the target terminal's resting handle over the whole expansion, and fade in only during the
     * second half. Only a target that actually shows a scrollbar gets a copy, so closing into a
     * short transcript has no orphan.
     */
    private void installClosingScrollbarThumbGhost(@NonNull ClosingTransition transition,
                                                   @NonNull int[] origin) {
        if (mViews.overlay == null) {
            return;
        }
        if (!resolveScrollbarThumbRect(transition.session, origin, mScratchWindowRect)) {
            return;
        }
        // With the strip over the terminal, the thumb's resting slot can sit inside the strip's
        // bounds. The live thumb is faded out while the strip covers it and comes back on its own
        // when the strip auto-hides; flying a copy back would paint a handle on top of the strip.
        final Rect thumbWindow = new Rect(mScratchWindowRect);
        thumbWindow.offset(origin[0], origin[1]);
        if (scrollbarThumbUnderTabPanel(thumbWindow)) {
            return;
        }
        final TerminalView targetView = resolveBoundTerminalView(transition.session);
        final boolean dragging = targetView != null
                && targetView.getCurrentSession() == transition.session
                && targetView.isScrollbarDragging();
        final View ghost = createScrollbarThumbGhost(mScratchWindowRect, dragging);
        ghost.setAlpha(0f);
        ghost.setTranslationX(scrollbarThumbShiftPx());
        // Sibling of the ghost layer, so the lifted terminal ghost's larger Z cannot cover it.
        mViews.overlay.addView(ghost);
        transition.scrollbarThumbGhost = ghost;
        transition.scrollbarThumbShiftPx = scrollbarThumbShiftPx();
    }

    /**
     * Resting scroll-to-bottom button of {@code session} in ghost-layer coordinates. Uses the
     * active terminal slot geometry and the target's stored scroll position, so the closing
     * flight can fade the button in on a page that is not bound yet. Returns false when that
     * scroll position keeps the button hidden.
     */
    private boolean resolveScrollToBottomButtonRect(@NonNull TerminalSession session,
                                                    @NonNull int[] origin,
                                                    @NonNull Rect out) {
        return resolveScrollAnchoredRect(session, origin, out, mScratchScrollToBottomRectF,
                (geometryView, emulator, topRow, savedTranscriptRows, localOut) -> {
                    if (!geometryView.computeScrollToBottomButtonBounds(emulator, topRow,
                            savedTranscriptRows, mScratchScrollToBottomRect)) {
                        return false;
                    }
                    localOut.set(mScratchScrollToBottomRect);
                    return true;
                });
    }

    /**
     * Reverse of the opening button copy: start shifted right and transparent, then slide back
     * and fade in over the second half with the scrollbar thumb. Installed after the closing
     * anchor has reached its final lift so the ghost lands where the live button will sit.
     */
    private void installClosingScrollToBottomButtonGhost(@NonNull ClosingTransition transition,
                                                         @NonNull int[] origin) {
        if (mViews.overlay == null
                || !resolveScrollToBottomButtonRect(transition.session, origin,
                        mScratchScrollToBottomRect)) {
            return;
        }
        final Rect buttonWindow = new Rect(mScratchScrollToBottomRect);
        buttonWindow.offset(origin[0], origin[1]);
        if (scrollbarThumbUnderTabPanel(buttonWindow)) {
            return;
        }
        final TerminalView targetView = resolveBoundTerminalView(transition.session);
        final View targetButton = targetView != null
                && targetView.getCurrentSession() == transition.session
                ? targetView.getScrollToBottomButtonView() : null;
        final float targetAlpha = targetButton != null
                && targetButton.getVisibility() == View.VISIBLE
                && targetButton.getAlpha() > 0f
                ? targetButton.getAlpha() : 1f;
        final View ghost = createScrollToBottomButtonGhost(mScratchScrollToBottomRect);
        if (ghost == null) {
            return;
        }
        ghost.setAlpha(0f);
        ghost.setTranslationX(scrollbarThumbShiftPx());
        mViews.overlay.addView(ghost);
        transition.scrollToBottomButtonGhost = ghost;
        transition.scrollToBottomButtonTargetAlpha = targetAlpha;
        transition.scrollbarThumbShiftPx = scrollbarThumbShiftPx();
    }

    /**
     * Whether a scrollbar thumb capsule overlaps the over-terminal tab strip.
     *
     * <p>Both rectangles are in window coordinates. The strip is hidden behind the overview while
     * a flight runs, but it is laid out at its final position, so reading its bounds here is
     * stable. The live thumb's alpha is owned by {@code TabPanelOverlayController} while the
     * strip is visible; its own occlusion check uses the same capsule-vs-panel intersection.
     * Skipping the copy on either side of the flight lets that controller hide and reveal the
     * real thumb instead of painting a handle over the strip.</p>
     */
    private boolean scrollbarThumbUnderTabPanel(@NonNull Rect thumbWindow) {
        if (mViews.tabPanel == null || !mHost.isTabPanelOverTerminal()) {
            return false;
        }
        final Rect panelWindow = OverviewGhostGeometry.windowRectOf(mViews.tabPanel);
        if (panelWindow.isEmpty()) {
            return false;
        }
        return Rect.intersects(thumbWindow, panelWindow);
    }

    /**
     * Draw the final tab strip over the overview so it can fade in during the expansion.
     *
     * <p>The strip was already selected and scrolled behind the overlay before this copy was
     * built, so the first visible frame after the overlay disappears matches it exactly. Every
     * returning target tab is hidden by {@link #installClosingTabVisuals} before this point;
     * those slots stay empty so the flying pills are the only copies drawn there until they
     * land.</p>
     */
    private void installClosingTabStripGhost(@NonNull ClosingTransition transition,
                                             @NonNull int[] origin) {
        if (mViews.ghostLayer == null || mViews.tabPanel == null) {
            return;
        }
        final Rect panelWindow = OverviewGhostGeometry.windowRectOf(mViews.tabPanel);
        if (panelWindow.isEmpty()) {
            return;
        }
        final OverviewTabGhostBuilder builder = tabGhostBuilder();
        final SessionOverviewTabStripGhostView ghost =
                builder.createContainer(panelWindow, origin);
        if (ghost == null) {
            return;
        }
        // The strip is chrome above the expanding terminal, exactly like its flying tabs. A
        // gesture-selected card keeps the card's lift elevation on the terminal ghost; without
        // this Z the lifted frame covers the static panel copy (including the trailing +),
        // while a plain tap has no elevation and appears to work by insertion order alone.
        ghost.setTranslationZ(SessionOverviewTransitionMath.tabGhostZ(
                closingTerminalZ(transition)));
        addStripChildren(ghost, builder, panelWindow);
        ghost.setAlpha(0f);
        transition.tabPanelGhost = ghost;
    }

    private void addStripChildren(@NonNull SessionOverviewTabStripGhostView ghost,
                                  @NonNull OverviewTabGhostBuilder builder,
                                  @NonNull Rect panelWindow) {
        final ViewGroup tabs = mViews.tabPanel.findViewById(R.id.session_tabs);
        if (tabs == null) {
            return;
        }
        final TabStripMetrics.Ops tabsController = mHost.getTabsStripOps();
        for (int i = 0; i < tabs.getChildCount(); i++) {
            addStripChild(tabs.getChildAt(i), ghost, builder, panelWindow, tabsController);
        }
    }

    private void addStripChild(@NonNull View child,
                               @NonNull SessionOverviewTabStripGhostView ghost,
                               @NonNull OverviewTabGhostBuilder builder,
                               @NonNull Rect panelWindow,
                               @Nullable TabStripMetrics.Ops tabsController) {
        if (child.getVisibility() != View.VISIBLE
                || child.getWidth() <= 0 || child.getHeight() <= 0) {
            return;
        }
        if (child.getId() == R.id.new_session_tab_button) {
            builder.addPlus(ghost, child, panelWindow);
            return;
        }
        if (child.getId() != R.id.session_tab_root || tabsController == null) {
            return;
        }
        final Rect bounds = OverviewGhostGeometry.windowRectOf(child);
        if (bounds.isEmpty()) {
            return;
        }
        bounds.offset(-panelWindow.left, -panelWindow.top);
        builder.addTab(ghost, child, bounds, readStripCloseBounds(child, panelWindow),
                tabsController.getTabBackgroundColor(child),
                tabsController.getTabCornerRadiusPx());
    }

    @Nullable
    private static Rect readStripCloseBounds(@NonNull View child, @NonNull Rect panelWindow) {
        final View close = child.findViewById(R.id.session_tab_close);
        if (close == null || close.getVisibility() != View.VISIBLE) {
            return null;
        }
        final Rect closeBounds = OverviewGhostGeometry.windowRectOf(close);
        if (closeBounds.isEmpty()) {
            return null;
        }
        closeBounds.offset(-panelWindow.left, -panelWindow.top);
        return closeBounds;
    }

    /**
     * Height of the terminal ghost's top edge during the closing expansion. A card selected by
     * the opening gesture keeps its hover lift, so the terminal frame carries that elevation;
     * a plain tap leaves the frame at Z zero. Every strip surface above the terminal derives its
     * Z from this one value, so the tap and gesture paths cannot drift apart.
     */
    private static float closingTerminalZ(@NonNull ClosingTransition transition) {
        return transition.liftedStart ? transition.startLiftZ + 1f : 0f;
    }

    /**
     * Reverse the opening tab flight for every card in the grid.
     *
     * <p>A tab whose card is scrolled outside the overview viewport still returns to its strip
     * slot from that card's real grid slot. The ghost starts off screen and is clipped by the
     * overlay at the same viewport edge as the card, so the panel never loses a tab that simply
     * had no visible card. Only a visible thumbnail is carried with its tab; an off-screen card
     * stays in its slot so it cannot be dragged into view by the flight.</p>
     *
     * <p>Each ghost moves and fades out on its card, is transformed once while invisible, then
     * moves into its strip slot and fades in. All target tabs are hidden before the panel
     * copy is built, so the copy and the ghosts never draw the same tab at once.</p>
     */
    private void installClosingTabVisuals(@NonNull ClosingTransition transition,
                                          @NonNull int[] origin) {
        if (mViews.ghostLayer == null) {
            return;
        }
        final TabStripMetrics.Ops tabs = mHost.getTabsStripOps();
        if (tabs == null) {
            return;
        }
        // One pixel above the terminal ghost so returning tabs stay over the expanding frame.
        final float terminalZ = closingTerminalZ(transition);
        final float fallbackTextSize = mHost.getResources()
                .getDimensionPixelSize(R.dimen.terminal_tab_text_size);
        for (SessionOverviewCardView.Card card : mCards) {
            installClosingTabGhost(transition, card, origin, tabs, terminalZ, fallbackTextSize);
        }
    }

    private void installClosingTabGhost(@NonNull ClosingTransition transition,
                                        @NonNull SessionOverviewCardView.Card card,
                                        @NonNull int[] origin, @NonNull TabStripMetrics.Ops tabs,
                                        float terminalZ, float fallbackTextSize) {
        // The add-button source has no card tab in flight: the new tab is already selected and
        // scrolled into the strip copy, so it must stay visible there.
        if (transition.addButtonSource != null && card == transition.card) {
            return;
        }
        // A card selected from the opening gesture is still lifted. Its tab ghost must start from
        // the enlarged, moved pill the finger was actually hovering, not the layout slot.
        final boolean lifted = card == transition.card && transition.liftedStart;
        final float scale = lifted ? transition.startScale : 1f;
        final Rect startBounds = lifted
                ? visualChildRect(card, card.views.tab, origin)
                : localRect(card.views.tab, origin);
        if (!isUsableRect(startBounds)) {
            return;
        }
        final View targetTab = tabs.findTabForSession(card.model.session);
        if (targetTab == null || !targetTab.isShown()) {
            return;
        }
        // Read the full strip bounds, not just the visible intersection: a tab may be scrolled
        // partly out of view and still be the right landing spot for its ghost.
        final Rect targetBounds = localRect(targetTab, origin);
        if (!isUsableRect(targetBounds)) {
            return;
        }

        final Rect anchorBounds = closingTabAnchor(card, origin, startBounds);
        final ClosingTabStyle style = readClosingTabStyle(card, targetTab, origin, fallbackTextSize);
        final SessionOverviewTabGhostView ghost =
                createClosingTabGhost(card, startBounds, scale, terminalZ, style);
        final ImageView closeGhost = installClosingCloseGhost(ghost, card, origin, lifted,
                startBounds, style.targetCloseBounds);
        final ClosingTabGhost tabGhost = new ClosingTabGhost(card, ghost, style.background,
                startBounds, anchorBounds, style.targetTextSize, style.targetTextColor,
                style.targetBackgroundColor, style.targetCornerRadius, style.targetPadStart,
                style.targetPadTop, style.targetPadEnd, style.targetPadBottom,
                style.targetPaintFlags, targetTab, targetBounds, closeGhost,
                style.targetClose, style.targetCloseBounds, style.targetCloseTint,
                style.targetCloseAlpha);
        // The tab always flies; this only decides whether its thumbnail travels with it.
        tabGhost.cardVisible = isCardThumbnailVisible(card, origin);
        tabGhost.tabBaseAlpha = card.views.tab.getAlpha();
        tabGhost.closeBaseAlpha = card.views.close.getAlpha();
        tabGhost.targetTabVisibility = targetTab.getVisibility();
        transition.tabGhosts.add(tabGhost);

        // The real compact pill is hidden on the first animated frame, not here: a ghost has not
        // been measured yet at progress zero, so hiding the real pill now would leave the card's
        // top edge empty for one frame. Keep the strip slot hidden now, though: the panel copy
        // taken afterwards must have an empty landing spot for this ghost.
        targetTab.setVisibility(View.INVISIBLE);
    }

    /**
     * OverviewGhostGeometry.moveCardWithTab() translates the card relative to its resting tab
     * slot, not relative to the captured visual start. A card that still carries the add-reflow
     * translation must keep it on the first closing frame, otherwise the path delta would zero
     * it and the whole grid would snap to its new top-aligned slots. The ghost starts at the
     * visual rect; the card path is anchored to the layout slot.
     */
    @NonNull
    private Rect closingTabAnchor(@NonNull SessionOverviewCardView.Card card,
                                  @NonNull int[] origin, @NonNull Rect startBounds) {
        final Rect anchorBounds = new Rect();
        if (!cardChildTarget(card, card.views.tab, origin, anchorBounds)
                || anchorBounds.isEmpty()) {
            anchorBounds.set(startBounds);
        }
        return anchorBounds;
    }

    private ClosingTabStyle readClosingTabStyle(@NonNull SessionOverviewCardView.Card card,
                                                @NonNull View targetTab, @NonNull int[] origin,
                                                float fallbackTextSize) {
        final ClosingTabStyle style = new ClosingTabStyle();
        style.targetTitle = targetTab.findViewById(R.id.session_tab_title);
        style.targetClose = targetTab.findViewById(R.id.session_tab_close);
        style.targetCloseTint = style.targetTitle != null
                ? style.targetTitle.getCurrentTextColor() : card.model.textColor;
        style.targetCloseAlpha = 0.7f;
        style.targetCloseBounds = readTargetCloseBounds(style, origin);
        final TabStripMetrics.Ops tabs = mHost.getTabsStripOps();
        style.targetTextSize = style.targetTitle != null
                ? style.targetTitle.getTextSize() : fallbackTextSize;
        style.targetTextColor = style.targetTitle != null
                ? style.targetTitle.getCurrentTextColor() : card.views.tab.getCurrentTextColor();
        style.targetPaintFlags = style.targetTitle != null
                ? style.targetTitle.getPaintFlags() : card.views.tab.getPaintFlags();
        style.targetTypeface = style.targetTitle != null
                ? style.targetTitle.getTypeface() : card.views.tab.getTypeface();
        style.targetBackgroundColor = tabs.getTabBackgroundColor(targetTab);
        style.targetCornerRadius = tabs.getTabCornerRadiusPx();
        style.targetPadTop = targetTab.getPaddingTop();
        style.targetPadBottom = targetTab.getPaddingBottom();
        // Use the strip title's measured content rect, not the pill's start padding plus a
        // reconstructed close footprint. The two are equal only while the close margin and all
        // child widths are already settled; the real title is the source of truth.
        style.targetPadStart = titleStartPad(style.targetTitle, targetTab);
        style.targetPadEnd = titleEndPad(style.targetTitle, targetTab, style.closeFootprint);
        return style;
    }

    /**
     * Read the target cross metrics into {@code style}. Only the selected strip tab has a close
     * cross to fly to; every other target keeps a null rect and the ghost drops its own X.
     */
    @Nullable
    private Rect readTargetCloseBounds(@NonNull ClosingTabStyle style, @NonNull int[] origin) {
        final View targetClose = style.targetClose;
        if (targetClose == null || targetClose.getVisibility() != View.VISIBLE) {
            return null;
        }
        style.closeFootprint = targetClose.getWidth() + closeMarginStart(targetClose);
        style.targetCloseAlpha = targetClose.getAlpha();
        if (targetClose instanceof ImageButton) {
            style.targetCloseTint = imageTintColor((ImageButton) targetClose,
                    style.targetCloseTint);
        }
        // Keep the full target bounds. The overlay clips a partially scrolled tab at the same
        // edge as the strip, so the returning ghost lands on the real title layout.
        return localRect(targetClose, origin);
    }

    private static int closeMarginStart(@NonNull View targetClose) {
        final ViewGroup.LayoutParams params = targetClose.getLayoutParams();
        return params instanceof ViewGroup.MarginLayoutParams
                ? ((ViewGroup.MarginLayoutParams) params).getMarginStart() : 0;
    }

    private static int imageTintColor(@NonNull ImageButton button, int fallback) {
        final ColorStateList tint = button.getImageTintList();
        return tint != null ? tint.getDefaultColor() : fallback;
    }

    private static int titleStartPad(@Nullable TextView title, @NonNull View targetTab) {
        return hasMeasuredTitle(title, targetTab)
                ? Math.max(0, title.getLeft()) : targetTab.getPaddingStart();
    }

    private static int titleEndPad(@Nullable TextView title, @NonNull View targetTab,
                                   int closeFootprint) {
        return hasMeasuredTitle(title, targetTab)
                ? Math.max(0, targetTab.getWidth() - title.getRight())
                : targetTab.getPaddingEnd() + closeFootprint;
    }

    private static boolean hasMeasuredTitle(@Nullable TextView title, @NonNull View targetTab) {
        return title != null && targetTab.getWidth() > 0 && title.getWidth() > 0;
    }

    @NonNull
    private SessionOverviewTabGhostView createClosingTabGhost(
            @NonNull SessionOverviewCardView.Card card, @NonNull Rect startBounds, float scale,
            float terminalZ, @NonNull ClosingTabStyle style) {
        final SessionOverviewTabGhostView ghost =
                new SessionOverviewTabGhostView(mHost.getContext());
        final SessionOverviewTabTitleView title = ghost.title();
        title.setMaxLines(card.views.tab.getMaxLines());
        title.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        // The card title and the strip title both include font padding; keeping it here avoids a
        // baseline jump when the ghost lands.
        title.setIncludeFontPadding(true);
        title.setLineSpacing(card.views.tab.getLineSpacingExtra() * scale,
                card.views.tab.getLineSpacingMultiplier());
        title.setFullTitle(card.model.fullTitle);
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, card.views.tab.getTextSize() * scale);
        title.setTextColor(card.views.tab.getCurrentTextColor());
        title.setPaintFlags(style.targetPaintFlags);
        if (style.targetTypeface != null) {
            title.setTypeface(style.targetTypeface);
        }
        // Physical insets mirror the card title's own content rect in both LTR and RTL.
        title.setPadding(
                Math.round(card.views.tab.getPaddingLeft() * scale),
                Math.round(card.views.tab.getPaddingTop() * scale),
                Math.round(card.views.tab.getPaddingRight() * scale),
                Math.round(card.views.tab.getPaddingBottom() * scale));
        // The source half of the closing flight is the card itself: keep its exact wraps.
        OverviewGhostStyle.copyRenderedTitle(title, card.views.tab);
        // The copied breaks stay fixed, but the lifted start scales the text and its leading.
        title.setLineSpacing(card.views.tab.getLineSpacingExtra() * scale,
                card.views.tab.getLineSpacingMultiplier());
        final TabProgressDrawable background = ghost.background();
        style.background = background;
        // The source half is the overview card pill: no strip stroke or shadow yet. The root owns
        // the surface so the close cross remains a child above it.
        OverviewGhostStyle.applyCardTabChrome(ghost, background, card.views.tab,
                card.render.tabBackgroundColor, mCardTabMetrics.tabCornerRadius() * scale);
        ghost.setLayoutParams(OverviewGhostGeometry.frameParams(startBounds));
        ghost.setTitleFlightSize(startBounds.width(), startBounds.height());
        // Keep the returning tab above the expanding terminal for the whole flight.
        ghost.setTranslationZ(SessionOverviewTransitionMath.tabGhostZ(terminalZ));
        mViews.ghostLayer.addView(ghost);
        return ghost;
    }

    /**
     * Add the cross that flies from the card pill to the strip tab. A card whose target tab has
     * no cross would otherwise park its own X over the thumbnail for the whole expansion; it is
     * hidden with the card pill instead.
     */
    @Nullable
    private ImageView installClosingCloseGhost(@NonNull SessionOverviewTabGhostView ghost,
                                               @NonNull SessionOverviewCardView.Card card,
                                               @NonNull int[] origin, boolean lifted,
                                               @NonNull Rect startBounds,
                                               @Nullable Rect targetCloseBounds) {
        final Rect startCloseBounds = lifted
                ? visualChildRect(card, card.views.close, origin)
                : localRect(card.views.close, origin);
        if (!isUsableRect(startCloseBounds) || targetCloseBounds == null) {
            return null;
        }
        final ImageView closeGhost = ghost.close();
        OverviewGhostStyle.applyCloseAppearance(closeGhost, card.views.close, card.model.textColor);
        // startCloseBounds is already the scaled visual rect; CENTER_INSIDE fits the drawable to
        // it, so scaling the view again would enlarge the icon a second time.
        ghost.setCloseBounds(OverviewGhostStyle.closeLocalRect(startBounds, startCloseBounds));
        closeGhost.setAlpha(card.views.close.getAlpha());
        return closeGhost;
    }

    /** Metrics read from the strip target and the card pill for one closing tab ghost. */
    private static final class ClosingTabStyle {
        private TextView targetTitle;
        private View targetClose;
        private Rect targetCloseBounds;
        private int targetCloseTint;
        private float targetCloseAlpha;
        private int closeFootprint;
        private float targetTextSize;
        private int targetTextColor;
        private int targetPaintFlags;
        private Typeface targetTypeface;
        private int targetBackgroundColor;
        private int targetCornerRadius;
        private int targetPadStart;
        private int targetPadTop;
        private int targetPadEnd;
        private int targetPadBottom;
        private TabProgressDrawable background;

        private ClosingTabStyle() {
        }
    }

    /**
     * Reserve and animate the strip slot of the tab created by the add-button release.
     *
     * <p>The add-button source has no card-tab flight: its new card is the terminal source and
     * is hidden. The tab is already selected and scrolled into the final strip geometry before
     * the copy. This ghost occupies the empty slot in that copy and appears with the
     * same target fade as the returning tabs, so the strip reads as one coordinated return
     * rather than a static tab fading in with the panel.</p>
     *
     * <p>If the tab is not fully visible or not laid out, leave it in the copy. A ghost
     * drawn outside the panel would be worse than the ordinary hand-off.</p>
     */
    private void installClosingNewTabGhost(@NonNull ClosingTransition transition,
                                           @NonNull int[] origin) {
        if (!canInstallClosingNewTabGhost(transition)) {
            return;
        }
        final TabStripMetrics.Ops tabs = mHost.getTabsStripOps();
        if (tabs == null) {
            return;
        }
        final View targetTab = tabs.findTabForSession(transition.session);
        if (!isLaidOutVisibleTab(targetTab)) {
            return;
        }
        final Rect targetBounds = localRect(targetTab, origin);
        if (!isUsableRect(targetBounds)) {
            return;
        }
        // Check the scroll viewport, not just the panel. A tab can be inside the panel but
        // clipped by the horizontal scroll container; a ghost drawn there would not match the
        // panel copy's clipped edge.
        if (!isTabInsideViewportClip(targetBounds, origin)) {
            return;
        }
        final View targetClose = targetTab.findViewById(R.id.session_tab_close);
        final boolean closeVisible = targetClose != null
                && targetClose.getVisibility() == View.VISIBLE;
        final Rect closeBounds = closeVisible ? localRect(targetClose, origin) : null;
        // A title-only ghost would lose the cross at progress 1. Leave the real tab in the copy
        // instead of accepting a visibly incomplete final frame.
        if (closeVisible && !isUsableRect(closeBounds)) {
            return;
        }
        installNewTabGhost(transition, targetTab, targetBounds, closeBounds, tabs);
    }

    private boolean canInstallClosingNewTabGhost(@NonNull ClosingTransition transition) {
        return mViews.ghostLayer != null && mViews.tabPanel != null
                && transition.addButtonSource != null;
    }

    private static boolean isLaidOutVisibleTab(@Nullable View tab) {
        if (tab == null || !tab.isLaidOut() || !tab.isShown()) {
            return false;
        }
        return tab.getWidth() > 0 && tab.getHeight() > 0;
    }

    private boolean isTabInsideViewportClip(@NonNull Rect targetBounds,
                                            @NonNull int[] origin) {
        final View tabsScroll = mViews.tabPanel.findViewById(R.id.session_tabs_scroll);
        final View clip = tabsScroll != null ? tabsScroll : mViews.tabPanel;
        final Rect clipWindow = OverviewGhostGeometry.windowRectOf(clip);
        if (clipWindow.isEmpty()) {
            return false;
        }
        final Rect clipLocal = OverviewGhostGeometry.offsetRect(clipWindow, origin);
        return clipLocal.contains(targetBounds);
    }

    private void installNewTabGhost(@NonNull ClosingTransition transition,
                                    @NonNull View targetTab, @NonNull Rect targetBounds,
                                    @Nullable Rect closeBounds,
                                    @NonNull TabStripMetrics.Ops tabs) {
        final float terminalZ = SessionOverviewTransitionMath.tabGhostZ(
                closingTerminalZ(transition));
        // Reuse the direct strip-tab copy. Scaling one container keeps the title, pill and cross
        // rigid around the same centre, and makes the p=1 frame exactly the strip copy.
        final SessionOverviewTabGhostView ghost = tabGhostBuilder().createTabView(targetTab,
                targetBounds, closeBounds, tabs.getTabBackgroundColor(targetTab),
                tabs.getTabCornerRadiusPx());
        ghost.setPivotX(targetBounds.width() / 2f);
        ghost.setPivotY(targetBounds.height() / 2f);
        ghost.setScaleX(SessionOverviewTransitionMath.NEW_TAB_REVEAL_SCALE);
        ghost.setScaleY(SessionOverviewTransitionMath.NEW_TAB_REVEAL_SCALE);
        ghost.setAlpha(0f);
        ghost.setTranslationZ(terminalZ);
        mViews.ghostLayer.addView(ghost);
        final int targetTabVisibility = targetTab.getVisibility();
        targetTab.setVisibility(View.INVISIBLE);
        transition.newTabGhost = new ClosingNewTabGhost(ghost, ghost.background(), targetTab,
                targetTabVisibility);
    }

    private void startClosingTransition(@NonNull ClosingTransition transition) {
        if (mClosingTransition != transition || transition.started) {
            return;
        }
        transition.started = true;
        // This flight starts before the normal close and runs alongside the expansion. Put the
        // hidden pencil at the strip's final lift first so its destination includes the panel
        // that the closing strip copy is already drawing at the bottom.
        mHost.onSessionOverviewClosing();
        // The button ghost reads the anchor's final lifted position, so install it after the
        // closing lift has been applied to the hidden floating controls.
        final int[] origin = contentOrigin(mScratchOrigin);
        if (origin != null) {
            installClosingScrollToBottomButtonGhost(transition, origin);
        }
        // Bring the always-on extra-keys panel back with the expanding terminal instead of
        // leaving an empty bottom strip until the overlay is removed.
        mHost.showExtraKeysPanelAfterOverview();
        final boolean addButtonSource = transition.addButtonSource != null;
        if (addButtonSource) {
            // The source ghost now belongs to the transition, not to the pending add flight.
            mTerminalAddFlight.releaseForClosing();
            // The button is already invisible and its pixels are owned by the source ghost.
            // Do not start the pencil return or the strip-plus flight: the source becomes the
            // terminal, and the strip plus is part of the panel copy.
            mAddButtonHover.clearHoveredFlag();
        } else {
            // The plus travels home during the expansion, not after it. This makes the toggle
            // layout-ready while keeping it unpainted, so the return flight has its destination
            // from the first frame of the exit animation. With no pencil to return to, the
            // reverse strip morph armed in prepareClosingTransition already owns the button; any
            // other case uses the existing shrink-and-fade.
            if (!mAddButtonMorph.startReturnEarly(mViews.addButton, transition.session)) {
                mAddButtonVisibility.hide(true);
            }
            mTabAddFlight.startClosing();
        }
        updateOverviewBackdropAlpha();
        // The decor fades from the +20-point overview alpha back to the terminal's alpha while
        // the frame expands. The cut-out under the ghost keeps the fading colour away from the
        // terminal itself, which already carries that alpha in its own live raster.
        transition.backgroundStart = overviewBackdropColor(
                mHost.getWindowBackgroundColor());
        transition.backgroundEnd = mHost.getSchemeWindowBackgroundColor();
        transition.backgroundTransition = true;
        applyClosingProgress(transition, 0f);

        transition.animator = createFlightAnimator(
                animation -> applyClosingProgress(transition,
                        (float) animation.getAnimatedValue()),
                () -> finishClosingTransition(transition));
        transition.animator.start();
    }

    /**
     * Advance the closing flight. The terminal expands continuously; each tab moves and fades
     * out at card size, is transformed once while invisible, then moves the rest of the way and
     * fades in at strip size.
     */
    private void applyClosingProgress(@NonNull ClosingTransition transition, float progress) {
        if (mClosingTransition != transition) {
            return;
        }
        final float p = SessionOverviewTransitionMath.clamp01(progress);
        if (!transition.statusHoldReleased
                && p >= SessionOverviewTransitionMath.TAB_MOTION_SPLIT) {
            transition.statusHoldReleased = true;
            final TabStripMetrics.Ops tabs = mHost.getTabsStripOps();
            if (tabs != null) {
                tabs.releaseOverviewStatusHold(true);
            }
        }
        if (!transition.progressRevealStarted
                && p >= SessionOverviewTransitionMath.OVERVIEW_PROGRESS_FADE_SPLIT) {
            transition.progressRevealStarted = true;
            // The second half of the expansion owns the status-bar band's fade-in. Target the
            // card's session now: the pager only lands on it after the flight finishes.
            mHost.beginOverviewProgressReveal(transition.session);
        }
        applyClosingChromeStart(transition, p);
        final int[] origin = contentOrigin(mScratchOrigin);
        if (origin == null) {
            return;
        }
        applyClosingTabPanelAlpha(transition, p);
        // A newly added ghost is not painted until it has been through layout: TopCropImageView
        // has an identity matrix until onSizeChanged(), and animation callbacks run before the
        // traversal that would give it a size. Keep the card preview and the decor intact until
        // the ghost can really take its place, otherwise the card blinks out for a frame.
        final boolean terminalGhostReady = isTerminalGhostReady(transition);
        if (terminalGhostReady) {
            applyClosingCardAlpha(p);
        }
        final boolean addButtonSource = transition.addButtonSource != null;
        applyClosingGeometry(transition, origin, p, addButtonSource, terminalGhostReady);
        applyClosingTerminalAlpha(transition, p, addButtonSource, terminalGhostReady);
        applyClosingTabChrome(transition, origin, p);
    }

    private void applyClosingChromeStart(@NonNull ClosingTransition transition, float p) {
        if (transition.backgroundTransition) {
            mHost.applyWindowBackgroundColor(SessionOverviewTransitionMath.blendColor(
                    transition.backgroundStart, transition.backgroundEnd, p));
        }
        // The reverse thumb copy slides back left across the whole expansion and fades in during
        // the second half, landing fully visible as the terminal reaches its final frame. The
        // marks return from full transparency over the same second half.
        applyScrollbarGhostProgress(transition.scrollbarMarksGhost,
                SessionOverviewTransitionMath.closingScrollbarMarksAlpha(p),
                transition.scrollbarThumbGhost,
                transition.scrollToBottomButtonGhost,
                SessionOverviewTransitionMath.closingScrollbarThumbTranslation(
                        p, transition.scrollbarThumbShiftPx),
                SessionOverviewTransitionMath.closingScrollbarThumbAlpha(p),
                transition.scrollToBottomButtonTargetAlpha);
        // The expanding frame owns the selected card's outline for the whole exit flight. The
        // card's own outline stays hidden so the initial frame does not paint the same
        // translucent stroke twice.
        if (!transition.fontHandoffApplied
                && SessionOverviewTransitionMath.fontSizeSwitched(p)) {
            transition.fontHandoffApplied = true;
            finishClosingFontHandoff(transition);
        }
        if (transition.frame != null) {
            transition.frame.syncTransientState();
        }
    }

    private static boolean isTerminalGhostReady(@NonNull ClosingTransition transition) {
        final View ghost = transition.terminalGhost;
        return ghost != null && ghost.isLaidOut()
                && ghost.getWidth() > 0 && ghost.getHeight() > 0;
    }

    private void applyClosingTabPanelAlpha(@NonNull ClosingTransition transition, float p) {
        if (transition.tabPanelGhost == null) {
            return;
        }
        transition.tabPanelGhost.setAlpha(SessionOverviewTransitionMath.closingTabPanelAlpha(p));
    }

    private void applyClosingGeometry(@NonNull ClosingTransition transition, @NonNull int[] origin,
                                      float p, boolean addButtonSource,
                                      boolean terminalGhostReady) {
        // Use the rect captured when the selection began. A hovered card freezes its lifted
        // visual size there; re-reading the layout slot would snap the flight back to the
        // unscaled thumbnail on the very first frame.
        final Rect target = mScratchTargetRect;
        closingTerminalTarget(transition, origin, target);
        mScratchHoleVisible = false;
        mScratchHoleRadius = transition.startCornerRadius;
        if (terminalGhostReady && target != null) {
            applyClosingTerminalHole(transition, p, addButtonSource, target);
        }
        applyBackdropHole(p, false);
        if (addButtonSource) {
            applyAddButtonSourceProgress(transition, scratchHoleRect(), mScratchHoleRadius, p);
        }
        applyClosingGhostShadow(transition, p, terminalGhostReady);
    }

    private void applyClosingTerminalHole(@NonNull ClosingTransition transition, float p,
                                          boolean addButtonSource, @NonNull Rect target) {
        OverviewGhostGeometry.lerpRect(mScratchGhostRect, transition.cardStartLocal, target, p);
        mScratchHoleVisible = true;
        // The normal card source already has the terminal's aspect. The add-button source is
        // square and covers the image, so clipping it to the painted height would shrink the
        // shadow away from the source circle on the first frame.
        if (p < 1f && !addButtonSource) {
            OverviewGhostGeometry.clipFlightRectToSource(mScratchGhostRect, transition.frame);
        }
        layoutTerminalGhost(transition.terminalGhost, mScratchGhostRect);
        // Reverse of the opening: the rounded frame expands and becomes square by the time it
        // reaches the live terminal. The card's own outline stays suppressed for the whole
        // flight. The hole follows the same radius so the corners keep the decor tint. The
        // add-button source starts from its own circular radius instead of the card's.
        mScratchHoleRadius = SessionOverviewTransitionMath.lerp(
                transition.startCornerRadius, 0f, p);
        if (transition.terminalOutline != null) {
            transition.terminalOutlineRadius[0] = mScratchHoleRadius;
            if (transition.terminalGhost != null) {
                transition.terminalGhost.invalidateOutline();
            }
        }
        applyClosingTerminalBorder(transition, p, mScratchHoleRadius);
        if (!transition.outlineHandoffApplied) {
            // Hide the resting outline in the same pass that gives the ghost its own, so the
            // hand-off never shows both strokes or neither of them.
            transition.outlineHandoffApplied = true;
            mCardBinder.setOutlineSuppressed(transition.card, true);
        }
    }

    private void applyClosingGhostShadow(@NonNull ClosingTransition transition, float p,
                                         boolean terminalGhostReady) {
        if (!transition.liftedStart) {
            return;
        }
        // The ghost carries the inherited hover shadow. Fade the colour's alpha, not its
        // elevation: the lift stays the same size while the card grows, so the shadow follows
        // the ghost and reaches zero opacity halfway through the expansion. The card's Z is
        // restored in cleanup, when the shadow is already fully transparent.
        final float shadowFade = SessionOverviewTransitionMath.closingShadowAlpha(p);
        final int fadedColor = FloatingShadow.withAlphaFraction(
                transition.shadowColor, shadowFade);
        transition.card.views.root.setShadowColor(fadedColor);
        FloatingShadow.setShadowColors(transition.terminalGhost, fadedColor);
        if (terminalGhostReady) {
            // Hand the shadow over completely. The ghost is now at the same rect and has the
            // same inherited alpha, so leaving the card's own elevation in place would stack two
            // shadows and make the grid shadow darker than the hover state.
            transition.card.views.root.setTranslationZ(0f);
        }
    }

    private void applyClosingTerminalAlpha(@NonNull ClosingTransition transition, float p,
                                           boolean addButtonSource, boolean terminalGhostReady) {
        // Keep the copy transparent until it can replace the card in the same frame. A layout
        // pass can give the ghost a size between two animator callbacks; if its alpha had already
        // been raised, it would draw over the still-visible preview and stack two translucent
        // terminal backgrounds for that frame.
        final float ghostAlpha = closingGhostAlpha(transition, p, addButtonSource,
                terminalGhostReady);
        if (transition.terminalGhost != null) {
            transition.terminalGhost.setAlpha(ghostAlpha);
            if (addButtonSource) {
                // The terminal image starts fully transparent while the source button owns the
                // pixels, then becomes opaque exactly when the source disappears.
                ((TopCropImageView) transition.terminalGhost).setImageAlpha(
                        Math.round(255f
                                * SessionOverviewAddButtonTerminalMath.terminalContentAlpha(p)));
            }
        }
        final float previewAlpha = closingCardPreviewAlpha(p, addButtonSource,
                terminalGhostReady);
        transition.card.views.preview.setAlpha(previewAlpha);
        transition.card.views.preview.setVisibility(previewAlpha <= 0f
                ? View.INVISIBLE : View.VISIBLE);
        if (addButtonSource && terminalGhostReady) {
            handOffAddButtonSourceShadow(transition);
        }
    }

    private static float closingGhostAlpha(@NonNull ClosingTransition transition, float p,
                                           boolean addButtonSource, boolean terminalGhostReady) {
        if (addButtonSource) {
            return 1f;
        }
        return terminalGhostReady
                ? SessionOverviewTransitionMath.closingHoverAlpha(transition.startAlpha, p)
                : 0f;
    }

    private static float closingCardPreviewAlpha(float p, boolean addButtonSource,
                                                 boolean terminalGhostReady) {
        if (addButtonSource) {
            return 0f;
        }
        return terminalGhostReady
                ? SessionOverviewTransitionMath.closingPreviewAlpha(p) : 1f;
    }

    private void applyClosingTabChrome(@NonNull ClosingTransition transition,
                                       @NonNull int[] origin, float p) {
        boolean selectedTabHasGhost = false;
        for (ClosingTabGhost ghost : transition.tabGhosts) {
            hideCardChromeIfMeasured(ghost);
            // One pixel above the terminal ghost so returning tabs stay over the expanding
            // frame.
            final float terminalZ = closingTerminalZ(transition);
            applyClosingTabProgress(transition, ghost, origin, p, terminalZ);
            if (ghost.card == transition.card) {
                selectedTabHasGhost = true;
            }
        }
        if (transition.newTabGhost != null) {
            applyClosingNewTabProgress(transition.newTabGhost, p);
        }
        if (!selectedTabHasGhost) {
            final float previewAlpha = transition.card.views.preview.getAlpha();
            transition.card.views.tab.setAlpha(transition.tabBaseAlpha * previewAlpha);
            transition.card.views.close.setAlpha(transition.closeBaseAlpha * previewAlpha);
        }
    }

    private static void hideCardChromeIfMeasured(@NonNull ClosingTabGhost ghost) {
        if (ghost.cardChromeHidden || !ghost.view.isLaidOut()
                || ghost.view.getWidth() <= 0) {
            return;
        }
        ghost.cardChromeHidden = true;
        ghost.card.views.tab.setVisibility(View.INVISIBLE);
        ghost.card.views.close.setVisibility(View.INVISIBLE);
    }

    /**
     * Drop the source ghost's shadow once the terminal ghost paints the same elevation at the
     * same rect. Idempotent because the layout callback and the progress callback can both reach
     * this during the first frame.
     */
    private void handOffAddButtonSourceShadow(@NonNull ClosingTransition transition) {
        if (transition.addButtonSource == null
                || transition.addButtonSourceShadowHandedOff) {
            return;
        }
        if (transition.addButtonSourceGhost != null) {
            transition.addButtonSourceGhost.setShadowAlpha(0f);
        }
        transition.addButtonSourceShadowHandedOff = true;
    }

    /**
     * Drive the source-button ghost for the first quarter of the expansion. It stays in the
     * overlay above the terminal ghost; its shadow already belongs to the terminal, so only the
     * body, plus and stroke are animated here.
     */
    private void applyAddButtonSourceProgress(@NonNull ClosingTransition transition,
                                             @Nullable Rect frame, float radius, float p) {
        final OverviewAddTabGhostView ghost = transition.addButtonSourceGhost;
        final OverviewTerminalAddFlightController.Source source = transition.addButtonSource;
        if (ghost == null || source == null) {
            return;
        }
        final float alpha = SessionOverviewAddButtonTerminalMath.sourceAlpha(
                source.buttonAlpha, p);
        if (alpha <= 0f) {
            if (ghost.getParent() instanceof ViewGroup) {
                ((ViewGroup) ghost.getParent()).removeView(ghost);
            }
            transition.addButtonSourceGhost = null;
            return;
        }
        final Rect bounds = frame != null ? frame : source.visualRect;
        ghost.setStroke(SessionOverviewAddButtonTerminalMath.strokeWidth(
                        p, source.strokeWidth, mCardStrokeWidth),
                source.strokeColor);
        ghost.setFlightFrame(bounds.left, bounds.top, bounds.right, bounds.bottom,
                radius, source.fillColor,
                SessionOverviewAddButtonTerminalMath.sourcePlusAlpha(source.imageAlpha, p),
                0f);
        ghost.setAlpha(alpha);
    }

    /**
     * Fade the grid as one group while the selected terminal expands. The selected card is owned
     * by the expanding frame (its preview, pill and border are suppressed), so fading the
     * group is visually identical to fading only its neighbours.
     *
     * <p>Called only once the ghost is laid out: before that the real card is still visible and
     * must keep alpha 1, exactly as it did when only the neighbours were faded.</p>
     */
    private void applyClosingCardAlpha(float progress) {
        if (mViews.grid == null) {
            return;
        }
        mViews.grid.setAlpha(SessionOverviewTransitionMath.closingCardAlpha(progress));
    }

    private static boolean shouldApplyTabTarget(@NonNull ClosingTabGhost ghost, float p) {
        return !ghost.targetApplied && p >= SessionOverviewTransitionMath.TAB_MOTION_SPLIT;
    }

    private static boolean isThumbnailVisible(boolean companion, float p) {
        return companion && SessionOverviewTransitionMath.closingCardAlpha(p) > 0f;
    }

    private void applyClosingTabProgress(@NonNull ClosingTransition transition,
                                         @NonNull ClosingTabGhost ghost, @NonNull int[] origin,
                                         float p, float terminalZ) {
        // Mirror the live progress on both halves of the flight: the card pill is the source,
        // the strip tab is the landing surface. Both are updated even while hidden.
        ghost.background.syncProgressFrom(ghost.targetApplied
                ? ghost.targetTabView.getBackground()
                : ghost.card.views.tab.getBackground());
        // Transform at the midpoint of the invisible gap, not at the start of the fade-in, so a
        // dropped frame cannot expose the size/style change.
        if (shouldApplyTabTarget(ghost, p)) {
            ghost.targetApplied = applyClosingTabTarget(ghost, origin);
        }

        final float sourceAlpha = SessionOverviewTransitionMath.tabSourceAlpha(p);
        final float targetAlpha = SessionOverviewTransitionMath.tabTargetAlpha(p);
        final float sourcePath =
                SessionOverviewTransitionMath.tabSourcePathFraction(p);
        final float targetPath =
                SessionOverviewTransitionMath.tabTargetPathFraction(p);

        // While the unselected card's thumbnail is still on screen it moves as one body with
        // its tab, and the expanding terminal window covers both. Once the thumbnail has faded
        // out the returning tab travels alone and keeps the old above-terminal z-order. A tab
        // whose card was never visible travels alone from its off-screen grid slot for the whole
        // flight, so the terminal frame never hides it. The selected card's own tab is the
        // terminal frame's partner and is left untouched.
        final boolean companion = SessionOverviewTransitionMath.tabCarriesCard(
                ghost.cardVisible, ghost.card == transition.card);
        final boolean thumbnailVisible = isThumbnailVisible(companion, p);
        OverviewGhostGeometry.applyTabGhostZ(ghost.view, thumbnailVisible, terminalZ);
        if (ghost.targetApplied) {
            ghost.view.setAlpha(targetAlpha);
            // The target copy is already at strip style. Its width and translation keep the
            // visual pill on the continuous card-to-strip length path, so the title is never
            // re-truncated while the expansion finishes.
            OverviewGhostGeometry.resizeTabGhostAlongPath(ghost.view, ghost.targetBounds,
                    ghost.startBounds, ghost.targetBounds, targetPath);
            if (ghost.closeGhost != null) {
                // The cross is a child of the target pill, so it inherits the root's alpha,
                // translation and width. Only its own opacity is left to update.
                ghost.closeGhost.setAlpha(ghost.closeTargetApplied
                        ? ghost.targetCloseAlpha : 0f);
            }
        } else {
            ghost.view.setAlpha(sourceAlpha);
            OverviewGhostGeometry.resizeTabGhostAlongPath(ghost.view, ghost.startBounds,
                    ghost.startBounds, ghost.targetBounds, sourcePath);
            if (ghost.closeGhost != null) {
                // The card's cross belongs to the source pill and fades with the root.
                ghost.closeGhost.setAlpha(ghost.closeBaseAlpha);
            }
        }

        // The selected card owns the expanding terminal frame, so it stays out of this
        // coupling. A visible thumbnail travels with its returning tab so it does not stay
        // behind while the tab fades out; an off-screen card stays in its slot.
        if (companion && ghost.targetBounds != null) {
            OverviewGhostGeometry.moveCardWithTab(ghost.card.views.root, ghost.anchorBounds, ghost.startBounds,
                    ghost.targetBounds, ghost.targetApplied ? targetPath : sourcePath);
        }
    }

    /**
     * Apply the target-phase reveal to the newly added tab. The target geometry and style were
     * captured once while the strip was frozen; only opacity and a small shared scale change.
     */
    private void applyClosingNewTabProgress(@NonNull ClosingNewTabGhost ghost, float p) {
        ghost.background.syncProgressFrom(ghost.targetTabView.getBackground());
        ghost.view.setAlpha(SessionOverviewTransitionMath.tabTargetAlpha(p));
        final float scale = SessionOverviewTransitionMath.newTabRevealScale(p);
        ghost.view.setScaleX(scale);
        ghost.view.setScaleY(scale);
    }

    /**
     * Put one returning tab ghost at its final strip position and style.
     *
     * <p>Like the opening target, this runs once while the ghost is invisible. The strip's
     * already rendered title is borrowed verbatim, so its line breaks are the ones the real tab
     * will use after the hand-off. The only per-frame work left is changing the pill's width and
     * moving it while it fades; the title layout itself never changes.</p>
     */
    private boolean applyClosingTabTarget(@NonNull ClosingTabGhost ghost, @NonNull int[] origin) {
        // Use the full strip tab, not its visible intersection. The ghost may be partly
        // scrolled out of the panel at the landing edge; the overlay supplies that clip, while
        // the full width keeps the title layout identical to the real tab.
        final Rect liveTarget = localRect(ghost.targetTabView, origin);
        final Rect target = liveTarget != null ? liveTarget : ghost.targetBounds;
        if (target == null || target.isEmpty()) {
            return false;
        }
        ghost.targetBounds = new Rect(target);
        ghost.view.setLayoutParams(OverviewGhostGeometry.frameParams(target));
        ghost.view.setTitleFlightSize(target.width(), target.height());
        ghost.title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,
                ghost.targetTextSize);
        ghost.title.setTextColor(ghost.targetTextColor);
        // Paint flags cannot be interpolated; use the target's flags so the hand-off to the
        // strip's finished/running styling has no snap.
        ghost.title.setPaintFlags(ghost.targetPaintFlags);
        // The target half is the strip tab again, so restore its progress, stroke and shadow
        // while the ghost is invisible at the midpoint.
        OverviewGhostStyle.applyPanelTabChrome(ghost.view, ghost.background,
                ghost.targetTabView, ghost.targetBackgroundColor, ghost.targetCornerRadius,
                mHost.getTabsStripOps());
        final TextView liveTitle = ghost.targetTabView.findViewById(R.id.session_tab_title);
        OverviewGhostStyle.applyTitleInsets(ghost.title, ghost.targetTabView, liveTitle,
                ghost.targetPadStart, ghost.targetPadTop,
                ghost.targetPadEnd, ghost.targetPadBottom);
        // Borrow the strip's rendered text so the ghost lands with exactly the same line breaks
        // the real tab will show when the overlay is removed.
        OverviewGhostStyle.copyRenderedTitle(ghost.title, liveTitle);
        if (ghost.closeGhost != null) {
            final Rect liveClose = ghost.targetCloseView != null
                    && ghost.targetCloseView.getVisibility() == View.VISIBLE
                    ? localRect(ghost.targetCloseView, origin) : null;
            final Rect targetClose = liveClose != null ? liveClose : ghost.targetCloseBounds;
            if (targetClose != null && !targetClose.isEmpty()) {
                ghost.view.setCloseBounds(OverviewGhostStyle.closeLocalRect(target, targetClose));
                OverviewGhostStyle.applyCloseAppearance(ghost.closeGhost, ghost.targetCloseView,
                        ghost.targetCloseTint);
                ghost.closeGhost.setAlpha(ghost.targetCloseAlpha);
                ghost.closeTargetApplied = true;
            }
        }
        return true;
    }

    /**
     * Window-local rect the closing ghost should reach. The size is the normal grid captured at
     * selection, so the flight keeps one continuous size path while the font and emulator grid
     * switch at the midpoint. Only the active view's slot is re-read, to follow layout/origin
     * changes; the target's current grid must not be used here, because it changes at the
     * handoff and would make the card jump at the midpoint.
     */
    private void closingTerminalTarget(@NonNull ClosingTransition transition,
                                       @NonNull int[] origin, @NonNull Rect out) {
        final ViewportGrid grid = transition.terminalGrid;
        if (grid != null && terminalTargetLocal(grid.columns, grid.rows, origin, out)) {
            return;
        }
        out.set(transition.terminalTargetLocal);
    }

    /**
     * Window-local rect of a glyph grid with the given columns/rows in the active terminal slot.
     * Shared by the closing capture and the per-frame flight; both pass the captured normal grid,
     * so the flight keeps one size path while the emulator grid switches at the midpoint. Falls
     * back to the whole content area when the terminal slot is unavailable; returns false when
     * neither is usable.
     */
    private boolean terminalTargetLocal(int columns, int rows, @NonNull int[] origin,
                                        @NonNull Rect out) {
        final TerminalView terminal = mHost.getActiveTerminalView();
        if (terminal != null && terminal.isAttachedToWindow()
                && terminal.getWidth() > 0 && terminal.getHeight() > 0
                && terminal.getTerminalContentBoundsForGrid(columns, rows, mScratchContentRect)) {
            OverviewGhostGeometry.windowRectOf(terminal, mScratchContentRect, mScratchLocation, mScratchWindowRect);
            OverviewGhostGeometry.offsetRect(mScratchWindowRect, origin, out);
            if (!out.isEmpty()) {
                return true;
            }
        }
        if (mViews.contentArea != null
                && localRect(mViews.contentArea, origin, mScratchLocation, mScratchWindowRect)
                && !mScratchWindowRect.isEmpty()) {
            out.set(mScratchWindowRect);
            return true;
        }
        out.setEmpty();
        return false;
    }

    private void finishClosingTransition(@NonNull ClosingTransition transition) {
        if (mClosingTransition != transition) {
            return;
        }
        applyClosingProgress(transition, 1f);
        final TerminalSession session = transition.session;
        final boolean consumedAddButton = transition.addButtonSource != null;
        // The strip copy is at full opacity on this last frame. Capture that before cleanup
        // removes it so the live strip can take over without a second fade.
        final boolean tabPanelGhostHandedOff = transition.tabPanelGhost != null;
        cleanupClosingTransition(transition);

        // The tab strip was already selected and scrolled behind the overview before the
        // expansion started. Only the visible hand-off is left. Pass the target session so a
        // return flight that has to start here still uses its scrollbar state, not the leaving
        // session's.
        if (consumedAddButton) {
            mTerminalAddConsumedClose = true;
        }
        hide(false, true, session, tabPanelGhostHandedOff);
        // Move the pager first. The strip is still frozen, so the landing cannot move or repaint
        // it; the pre-applied target selection and scroll stay exactly as the copy captured
        // them. Once the target is current, reconcile deferred updates so updateTabs() resolves
        // the target (not the page being left) as the selected tab.
        switchToSession(session);
        mHost.endOverviewProgressReveal();
        endClosingStripFreeze();
        if (consumedAddButton) {
            mTerminalAddConsumedClose = false;
            // The add button was consumed by the morph; the pencil is the only floating control
            // left and must fade in after the overlay has stopped painting.
            mAddButtonMorph.fadeInAfterConsumedAddButton();
        }
    }

    /** Abort the expansion and put the card's own preview and tab back in place. */
    private void cancelClosingTransition() {
        final ClosingTransition transition = mClosingTransition;
        if (transition == null) {
            return;
        }
        final boolean addButtonSource = transition.addButtonSource != null;
        final boolean restoreOverviewGrid = transition.fontHandoffApplied;
        mTabAddFlight.cancel();
        cleanupClosingTransition(transition);
        if (transition.progressRevealStarted) {
            mHost.cancelOverviewProgressReveal();
        }
        if (restoreOverviewGrid) {
            // The expansion had already moved the session to the live terminal grid. The
            // overview stays open after a cancelled flight, so put its card grid back.
            applyGridToSession(mOverviewGrid, transition.session);
            final SessionOverviewCardView.Card card = findCard(transition.session);
            if (card != null) {
                card.render.previewDirty = true;
            }
        }
        // Restore the strip's live updates before putting the highlight back; otherwise the
        // restore selection would be swallowed by the closing freeze.
        endClosingStripFreeze();
        if (addButtonSource) {
            // A cancelled add-button expansion returns to the overview. The new session is
            // already current, but the button must be visible again for the next gesture.
            restoreAddButtonAfterTerminalAdd();
        }
        // The cancelled flight may have left the decor halfway to the app background. The
        // overview is still open, so put its terminal backdrop back before restoring the strip.
        applyOverviewBackground();
        // The panel may already be returning with the cancelled expansion. The overview still
        // owns the screen, so pin it back to its hidden state.
        mHost.keepExtraKeysPanelHiddenForOverview();
        // The strip was pre-positioned for the target before the flight. A cancelled flight must
        // leave the highlight on the session that is still current and keep any held status.
        final TabStripMetrics.Ops tabs = mHost.getTabsStripOps();
        if (tabs != null) {
            tabs.releaseOverviewStatusHold(false);
        }
        endClosingStripFreeze();
        restoreTabSelectionToCurrentSession();
        mPreviewScheduler.requestVisible();
        applyPendingStretchGridRefresh();
    }

    /** Put the real add button back after a cancelled or failed terminal-add flight. */
    private void restoreAddButtonAfterTerminalAdd() {
        if (mViews.addButton == null) {
            return;
        }
        mAddButtonVisibility.cancelHide();
        mAddButtonHover.reset();
        if (isAtSessionLimit()) {
            mAddButtonVisibility.setVisible(false);
            return;
        }
        mAddButtonVisibility.setVisible(true);
        mViews.addButton.setEnabled(true);
        OverviewAppearanceAnimation.reset(mViews.addButton);
    }

    private void cleanupClosingTransition(@NonNull ClosingTransition transition) {
        if (mClosingTransition != transition) {
            return;
        }
        mClosingTransition = null;
        SessionOverviewMotion.cancel(transition.animator);
        transition.animator = null;
        restoreClosingCardChrome(transition);
        restoreClosingTabGhosts(transition);
        releaseClosingArtifacts(transition);
    }

    private void restoreClosingCardChrome(@NonNull ClosingTransition transition) {
        // The add-button closing held the survivors at their pre-add centres. The closing owns
        // the grid only while it is on screen; drop that snapshot before restoring the final card
        // geometry. The reset below then leaves the grid in its post-add layout.
        releaseTerminalAddGridHold(false);
        if (mViews.scrollView instanceof SessionOverviewScrollView) {
            ((SessionOverviewScrollView) mViews.scrollView).finishContentTransition();
        }
        transition.card.views.preview.setAlpha(1f);
        transition.card.views.preview.setVisibility(View.VISIBLE);
        for (SessionOverviewCardView.Card card : mCards) {
            SessionOverviewCardView.resetVisual(card.views.root);
        }
        if (mViews.grid != null) {
            mViews.grid.setAlpha(1f);
        }
        // resetVisual() above also restores a hovered card frozen in its lifted transform.
        mCardBinder.setOutlineSuppressed(transition.card, false);
        transition.card.views.tab.setAlpha(transition.tabBaseAlpha);
        transition.card.views.close.setAlpha(transition.closeBaseAlpha);
        transition.card.views.tab.setVisibility(View.VISIBLE);
        transition.card.views.close.setVisibility(View.VISIBLE);
        if (transition.addButtonSource != null) {
            // The new card was armed and hidden by the add flight; cleanup must leave it in a
            // normal, interactive resting state for a cancelled expansion.
            transition.card.render.appearing = false;
            transition.card.views.root.setEnabled(true);
            transition.card.views.root.setTranslationX(0f);
            transition.card.views.root.setTranslationY(0f);
        }
    }

    private void restoreClosingTabGhosts(@NonNull ClosingTransition transition) {
        for (ClosingTabGhost ghost : transition.tabGhosts) {
            if (ghost.card != transition.card) {
                ghost.card.views.tab.setAlpha(ghost.tabBaseAlpha);
                ghost.card.views.close.setAlpha(ghost.closeBaseAlpha);
                ghost.card.views.tab.setVisibility(View.VISIBLE);
                ghost.card.views.close.setVisibility(View.VISIBLE);
            }
            ghost.targetTabView.setVisibility(ghost.targetTabVisibility);
        }
        transition.tabGhosts.clear();
        if (transition.newTabGhost != null) {
            transition.newTabGhost.targetTabView.setVisibility(
                    transition.newTabGhost.targetTabVisibility);
            transition.newTabGhost = null;
        }
    }

    private void releaseClosingArtifacts(@NonNull ClosingTransition transition) {
        if (transition.addButtonSourceGhost != null) {
            final OverviewAddTabGhostView sourceGhost = transition.addButtonSourceGhost;
            transition.addButtonSourceGhost = null;
            if (sourceGhost.getParent() instanceof ViewGroup) {
                ((ViewGroup) sourceGhost.getParent()).removeView(sourceGhost);
            }
        }
        if (transition.terminalGhost != null) {
            // The live drawable is released below; reset the image alpha so a reused view cannot
            // keep the add-button hand-off's zero opacity.
            ((TopCropImageView) transition.terminalGhost).setImageAlpha(255);
            transition.terminalGhost.setImageDrawable(null);
        }
        if (mViews.ghostLayer != null) {
            mViews.ghostLayer.removeAllViews();
        }
        mBackdropHole = null;
        if (transition.frame != null) {
            transition.frame.release();
            transition.frame = null;
        }
        transition.terminalGhost = null;
        transition.terminalOutline = null;
        transition.tabPanelGhost = null;
        removeScrollbarGhost(transition.scrollbarMarksGhost);
        transition.scrollbarMarksGhost = null;
        removeScrollbarGhost(transition.scrollbarThumbGhost);
        transition.scrollbarThumbGhost = null;
        removeScrollbarGhost(transition.scrollToBottomButtonGhost);
        transition.scrollToBottomButtonGhost = null;
    }

    @Nullable
    private int[] contentOrigin(@NonNull int[] out) {
        if (mViews.contentArea == null || !mViews.contentArea.isAttachedToWindow()) {
            return null;
        }
        mViews.contentArea.getLocationInWindow(out);
        // The ghost layer moves up with the extended overlay, so everything measured in window
        // coordinates has to be rebased by the same amount while the extension is active.
        out[1] -= mInsetsController.statusBarTopExtension();
        return out;
    }

    @Nullable
    private Rect localRect(@NonNull View view, @NonNull int[] origin) {
        if (!view.isAttachedToWindow()) {
            return null;
        }
        final int[] location = new int[2];
        view.getLocationInWindow(location);
        final int left = location[0] - origin[0];
        final int top = location[1] - origin[1];
        return new Rect(left, top, left + view.getWidth(), top + view.getHeight());
    }

    /** Rebased bounds of a view written into {@code out}; {@code location} is reused. */
    private static boolean localRect(@NonNull View view, @NonNull int[] origin,
                                     @NonNull int[] location, @NonNull Rect out) {
        if (!view.isAttachedToWindow()) {
            out.setEmpty();
            return false;
        }
        view.getLocationInWindow(location);
        final int left = location[0] - origin[0];
        final int top = location[1] - origin[1];
        out.set(left, top, left + view.getWidth(), top + view.getHeight());
        return true;
    }

    /** Visible bounds rebased into content coordinates without allocating a rectangle. */
    private static boolean visibleLocalRect(@NonNull View view, @NonNull int[] origin,
                                            @NonNull Rect out) {
        if (!view.getGlobalVisibleRect(out) || out.isEmpty()) {
            return false;
        }
        // All four coordinates are read before set() mutates the same rect.
        OverviewGhostGeometry.offsetRect(out, origin, out);
        return true;
    }

    /**
     * True when any part of the card's thumbnail is inside the overview viewport.
     *
     * <p>Every tab flies, including a tab whose card is scrolled out of view: its ghost still
     * starts from or lands on the card's real grid slot. Only the thumbnail can travel with it,
     * so this visibility decides whether the card follows the tab instead of staying in its
     * off-screen slot. The preview fills the card, so its clipped rectangle is the card's.</p>
     */
    private boolean isCardThumbnailVisible(@NonNull SessionOverviewCardView.Card card, @NonNull int[] origin) {
        return visibleLocalRect(card.views.preview, origin, mScratchVisibleRect);
    }

    @Nullable
    private SessionOverviewCardView.Card findCard(@Nullable TerminalSession session) {
        if (session == null) {
            return null;
        }
        for (SessionOverviewCardView.Card card : mCards) {
            if (card.model.session == session) {
                return card;
            }
        }
        return null;
    }

    @Nullable
    private SessionOverviewCardView.Card findCardByRoot(@NonNull View root) {
        for (SessionOverviewCardView.Card card : mCards) {
            if (card.views.root == root) {
                return card;
            }
        }
        return null;
    }

    /**
     * Select the card under the release point of the gesture that opened the overview.
     *
     * <p>The card never received this gesture's {@code ACTION_DOWN}, so its own click handler
     * cannot be used. The point and the card bounds are both read in the window's coordinate
     * space ({@link View#getGlobalVisibleRect}), so window insets, card translations during the
     * opening flight, RTL layouts and a window that does not fill the screen, such as a bubble,
     * keep the hit-test correct.</p>
     */
    private void selectTargetUnderFinger(float windowX, float windowY) {
        if (!canSelectUnderFinger()) {
            return;
        }
        // The release point is the authoritative hover point for the final hit-test.
        mHoverWindowX = windowX;
        mHoverWindowY = windowY;
        if (SystemClock.uptimeMillis() < mOpeningGestureEligibleAtMs) {
            // Quick flick: the overview opened, but the finger lifted before the recognition
            // delay elapsed, so it must not select a card in the newly revealed grid.
            cancelOpeningGesture();
            return;
        }
        if (!gestureReleaseReady(windowX, windowY)) {
            return;
        }
        if (!armGestureSelection()) {
            return;
        }
        // The gesture is over. Keep the hover card so captureLiftStart() can use it.
        finishOpeningGesture();
        if (selectAddButtonTarget(windowX, windowY)) {
            return;
        }
        applyCardSelection(windowX, windowY);
    }

    private boolean canSelectUnderFinger() {
        if (!mOpeningGestureActive) {
            return false;
        }
        if (!mActivityStopped && mShowing) {
            return true;
        }
        cancelOpeningGesture();
        return false;
    }

    private boolean gestureReleaseReady(float windowX, float windowY) {
        if (!mOpeningPreparation.isPending() && mOpeningGestureGridReady) {
            return true;
        }
        // The keyboard hand-off or the grid build is still in progress. Remember the point;
        // onOpeningGridReady() applies it once the cards exist.
        mPendingGestureRelease = true;
        mPendingGestureReleaseX = windowX;
        mPendingGestureReleaseY = windowY;
        if (mViews.grid != null) {
            mViews.grid.removeCallbacks(mOpeningGestureEligibilityRunnable);
        }
        return false;
    }

    private boolean armGestureSelection() {
        if (!mGestureSelectionArmed) {
            tryArmOpeningGesture();
        }
        if (mGestureSelectionArmed) {
            return true;
        }
        // The grid disappeared or the overview stopped between the checks above.
        cancelOpeningGesture();
        return false;
    }

    /**
     * Hit-test the add button before the grid. The button paints above the cards, so it wins even
     * when a card lies underneath it; the hover flag also accepts a release a pixel outside the
     * layout bounds after the finger has already lifted the button.
     */
    private boolean selectAddButtonTarget(float windowX, float windowY) {
        final boolean addTarget = mAddButtonHover.isTarget()
                && (mAddButtonHover.isHovered() || mAddButtonHover.findAt(windowX, windowY));
        if (!addTarget) {
            if (mAddButtonHover.isHovered()) {
                mAddButtonHover.reset();
            }
            return false;
        }
        stopAutoScroll();
        clearCardHover();
        mTerminalAddFlight.begin();
        return true;
    }

    private void applyCardSelection(float windowX, float windowY) {
        if (mClosingTransition != null || mPendingClosingCard != null
                || mClosingCardAnimation != null) {
            resetGestureHover();
            return;
        }
        final SessionOverviewCardView.Card hit = mHoverCard != null
                ? mHoverCard : findCardAtWindowPoint(windowX, windowY);
        stopAutoScroll();
        final boolean hovered = hit != null && hit == mHoverCard;
        final LiftStart liftStart = prepareCardSelection(hit, hovered);
        if (hit == null) {
            return;
        }
        if (containsWindowPoint(hit.views.close, windowX, windowY)) {
            closeSessionFromButton(hit);
            return;
        }
        selectSession(hit.model.session, liftStart);
    }

    /**
     * A lift from the opening gesture can still be animating at release. Stop it without
     * applying its endpoint, then capture the whole visual state so the ghost, its tabs and its
     * shadow all start from exactly what the finger was hovering.
     */
    @Nullable
    private LiftStart prepareCardSelection(@Nullable SessionOverviewCardView.Card hit,
                                           boolean hovered) {
        if (!hovered) {
            clearGestureHover();
            return null;
        }
        hit.views.root.cancelHoverLift();
        mHoverCard = null;
        final LiftStart liftStart = captureLiftStart(hit);
        if (liftStart == null) {
            // A preview without a usable rect cannot define a flight; return the frozen card to
            // rest instead of leaving it lifted under an unpaired normal selection.
            SessionOverviewCardView.resetVisual(hit.views.root);
        }
        return liftStart;
    }

    /**
     * Start tracking the finger that opened the overview. Called before {@link #show()} because
     * the IME hand-off can defer the grid build; the gesture must stay owned across that gap.
     */
    private void beginOpeningGesture() {
        mOpeningGestureActive = true;
        mOpeningGestureEligibleAtMs =
                SystemClock.uptimeMillis() + GESTURE_SELECTION_DELAY_MS;
        mOpeningGestureGridReady = false;
        mGestureSelectionArmed = false;
        mPendingGestureRelease = false;
        mHoverWindowX = Float.NaN;
        mHoverWindowY = Float.NaN;
        stopAutoScroll();
        clearCardHover();
        scheduleOpeningGestureEligibility();
    }

    /** Schedule the recognition delay from its original deadline, not from grid readiness. */
    private void scheduleOpeningGestureEligibility() {
        if (mViews.grid == null) {
            return;
        }
        mViews.grid.removeCallbacks(mOpeningGestureEligibilityRunnable);
        final long remaining = Math.max(0L,
                mOpeningGestureEligibleAtMs - SystemClock.uptimeMillis());
        mViews.grid.postDelayed(mOpeningGestureEligibilityRunnable, remaining);
    }

    private void onOpeningGestureEligible() {
        tryArmOpeningGesture();
    }

    /**
     * The opening grid now has real card bounds. Publishing readiness here instead of from
     * {@link #show()} makes the gesture independent of whether the IME hand-off deferred the
     * build. Safe to call more than once.
     */
    private void onOpeningGridReady() {
        if (!mOpeningGestureActive) {
            return;
        }
        if (!mShowing || mOpeningPreparation.isPending() || mActivityStopped) {
            return;
        }
        // Four layout paths can publish readiness for the same opening. The first one wins; a
        // later rebuild clears the flag through applyOpeningGestureToReadyGrid() and can publish
        // again. Without this guard each path queued another identical hit-test pass.
        if (mOpeningGestureGridReady) {
            return;
        }
        mOpeningGestureGridReady = true;
        if (mViews.grid != null) {
            mViews.grid.post(this::applyOpeningGestureToReadyGrid);
        }
    }

    /**
     * Re-publish grid readiness after a rebuild even when the grid's own bounds do not change.
     * The listener is one-shot and self-removing; it only runs while a gesture owns the grid.
     */
    private void scheduleOpeningGridReadyAfterLayout() {
        if (!mOpeningGestureActive || mViews.grid == null) {
            return;
        }
        final ViewTreeObserver observer = mViews.grid.getViewTreeObserver();
        if (!observer.isAlive()) {
            return;
        }
        observer.addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
            @Override
            public void onGlobalLayout() {
                if (observer.isAlive()) {
                    observer.removeOnGlobalLayoutListener(this);
                }
                if (isOpeningGridLaidOut()) {
                    onOpeningGridReady();
                }
            }
        });
    }

    /** True only when every card has real bounds, not just the grid container. */
    private boolean isOpeningGridLaidOut() {
        if (mViews.grid == null || !mViews.grid.isLaidOut()
                || mViews.grid.getWidth() <= 0 || mViews.grid.getHeight() <= 0 || mCards.isEmpty()) {
            return false;
        }
        for (SessionOverviewCardView.Card card : mCards) {
            if (!card.views.root.isLaidOut()
                    || card.views.root.getWidth() <= 0 || card.views.root.getHeight() <= 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * Re-evaluate the gesture after a layout pass, including passes that arrive after it was
     * already armed. A later pass can move the cards under a stationary finger, so the hit-test
     * must be repeated, not only performed on the first ready signal.
     */
    private void applyOpeningGestureToReadyGrid() {
        if (!mOpeningGestureActive || !mOpeningGestureGridReady
                || !mShowing || mActivityStopped || mOpeningPreparation.isPending()) {
            return;
        }
        if (!mGestureSelectionArmed) {
            tryArmOpeningGesture();
            return;
        }
        if (mPendingGestureRelease) {
            dispatchPendingGestureRelease();
        } else {
            applyHoverTarget();
        }
    }

    /**
     * The current cards are being released/rebuilt. Drop hit-testing against them, but leave the
     * opening gesture active: in the IME path releaseCards() runs before the new grid exists.
     */
    private void onOpeningGridLost() {
        mOpeningGestureGridReady = false;
        mGestureSelectionArmed = false;
        stopAutoScroll();
        resetGestureHover();
    }

    private boolean isGestureBlocked() {
        return !mShowing || mActivityStopped || mOpeningPreparation.isPending();
    }

    private boolean isGestureGridReady() {
        return mOpeningGestureGridReady && mViews.grid != null && !mCards.isEmpty();
    }

    /**
     * Arm the gesture only when both independent conditions are true: the recognition delay has
     * elapsed and the grid that can be hit-tested exists. Either condition may arrive first.
     */
    private void tryArmOpeningGesture() {
        if (!mOpeningGestureActive || mGestureSelectionArmed) {
            return;
        }
        if (isGestureBlocked()) {
            return;
        }
        if (!isGestureGridReady()) {
            return;
        }
        if (SystemClock.uptimeMillis() < mOpeningGestureEligibleAtMs) {
            return;
        }

        mGestureSelectionArmed = true;
        if (mPendingGestureRelease) {
            dispatchPendingGestureRelease();
        } else {
            // The finger may have been stationary during the delay; hit-test the last point now.
            applyHoverTarget();
        }
    }

    private void dispatchPendingGestureRelease() {
        if (!mPendingGestureRelease) {
            return;
        }
        final float windowX = mPendingGestureReleaseX;
        final float windowY = mPendingGestureReleaseY;
        mPendingGestureRelease = false;
        selectTargetUnderFinger(windowX, windowY);
    }

    /** End the gesture but keep the hover card for the selection lift that is about to start. */
    private void finishOpeningGesture() {
        mOpeningGestureActive = false;
        mGestureSelectionArmed = false;
        mPendingGestureRelease = false;
        mOpeningGestureEligibleAtMs = 0L;
        if (mViews.grid != null) {
            mViews.grid.removeCallbacks(mOpeningGestureEligibilityRunnable);
        }
    }

    /** Abandon the opening gesture entirely, including any hover and edge scroll. */
    private void cancelOpeningGesture() {
        finishOpeningGesture();
        mOpeningGestureGridReady = false;
        mHoverWindowX = Float.NaN;
        mHoverWindowY = Float.NaN;
        stopAutoScroll();
        resetGestureHover();
    }

    /** Track the finger, highlight the drop target and scroll the list at its edges. */
    private void updateGestureHover(float windowX, float windowY) {
        final boolean closing = mClosingTransition != null
                || mPendingClosingCard != null || mClosingCardAnimation != null;
        if (!mOpeningGestureActive || !mShowing || mActivityStopped || closing) {
            return;
        }
        // Remember the point even while recognition is delayed, so the first eligible frame can
        // highlight the card the finger is actually over.
        mHoverWindowX = windowX;
        mHoverWindowY = windowY;
        // The grid does not exist yet while the terminal is growing. Keep the point;
        // onOpeningGridReady() applies it once the cards have been laid out.
        if (mOpeningPreparation.isPending() || !mOpeningGestureGridReady) {
            return;
        }
        if (!mGestureSelectionArmed) {
            tryArmOpeningGesture();
            return;
        }
        updateAutoScrollEdge(windowX, windowY);
        applyHoverTarget();
    }

    /** Re-run only the hit-test after the grid has moved under a stationary finger. */
    private void applyHoverTarget() {
        // The button is painted above the grid, so it is the first target. Its hover stops edge
        // auto-scroll: the button is fixed in the corner and must not slide under the finger.
        if (mAddButtonHover.findAt(mHoverWindowX, mHoverWindowY)) {
            if (mHoverCard != null) {
                final SessionOverviewCardView.Card previous = mHoverCard;
                mHoverCard = null;
                previous.views.root.setHoverHighlight(false);
            }
            mAddButtonHover.setHovered(true);
            stopAutoScroll();
            return;
        }
        mAddButtonHover.setHovered(false);
        final SessionOverviewCardView.Card card = findCardAtWindowPoint(mHoverWindowX, mHoverWindowY);
        if (card == mHoverCard) {
            return;
        }
        clearGestureHover();
        mHoverCard = card;
        if (card != null) {
            card.views.root.setHoverHighlight(true);
            // Only the armed gesture produces feedback: one tick when the finger lands on a new
            // card, not one per hover frame and nothing during the initial recognition delay.
            if (mGestureSelectionArmed && hapticOverviewCardHoverEnabled()) {
                TerminalHapticFeedback.performTick(card.views.root);
            }
        }
    }

    /**
     * True when the add button can be the drop target right now. The checks mirror the card
     * hover path and exclude every flight that already owns the button's pixels.
     */
    private boolean isAddButtonHoverTarget() {
        final ImageButton button = mViews.addButton;
        return button != null && isOverlayHoverReady() && isButtonPixelsReady(button)
                && isButtonHoverSlotFree();
    }

    private boolean isOverlayHoverReady() {
        return mShowing && !mActivityStopped && !mOpeningPreparation.isPending();
    }

    private boolean isButtonPixelsReady(ImageButton button) {
        return button.getVisibility() == View.VISIBLE
                && button.isShown()
                && button.isEnabled()
                && button.isLaidOut()
                && buttonHasMeasuredSize(button);
    }

    private boolean buttonHasMeasuredSize(ImageButton button) {
        return button.getWidth() > 0 && button.getHeight() > 0;
    }

    private boolean isButtonHoverSlotFree() {
        return !mAddButtonVisibility.isHiding()
                && !isAtSessionLimit()
                && !isAddTabFlightActive()
                && !isTerminalAddFlightActive()
                && isAddButtonMorphIdle();
    }

    private boolean isAddButtonMorphIdle() {
        return !mAddButtonMorph.isMorphActive() && !mAddButtonMorph.isReturnMorphActive();
    }

    /** Cancel both hover targets instantly; used when the overlay closes or is torn down. */
    private void resetGestureHover() {
        mAddButtonHover.reset();
        clearCardHover();
    }

    private void clearCardHover() {
        if (mHoverCard == null) {
            return;
        }
        final SessionOverviewCardView.Card previous = mHoverCard;
        mHoverCard = null;
        previous.views.root.setHoverHighlight(false);
    }

    /**
     * Start the edge auto-scroll loop at most once per gesture. The loop decides on every frame
     * whether the finger is still inside an edge band, exactly like the input-history popup.
     */
    private void updateAutoScrollEdge(float windowX, float windowY) {
        // The button is fixed in the corner and paints above the grid; scrolling the grid under
        // it would move the drop target out from under the finger.
        if (mAddButtonHover.findAt(windowX, windowY)) {
            stopAutoScroll();
            return;
        }
        if (mViews.scrollView == null || !mViews.scrollView.isAttachedToWindow()
                || mViews.scrollView.getHeight() <= 0) {
            stopAutoScroll();
            return;
        }
        if (mAutoScrollPosted) {
            return;
        }
        mAutoScrollPosted = true;
        mAutoScrollLastTimeMs = SystemClock.uptimeMillis();
        mViews.scrollView.postOnAnimation(mAutoScrollRunnable);
    }

    /**
     * One frame of the edge auto-scroll loop. Band, step and frame-time scaling come from the
     * same {@link SessionOverviewReorderMath} helpers the drag-reorder loop uses, so both
     * gestures scroll at exactly the same speed. Reschedules on the next vsync while the finger
     * stays in the band; stops as soon as it leaves.
     */
    private void autoScrollStep() {
        if (!mShowing || mActivityStopped || mClosingTransition != null
                || mPendingClosingCard != null || mViews.scrollView == null) {
            stopAutoScroll();
            return;
        }
        if (mAddButtonHover.findAt(mHoverWindowX, mHoverWindowY)) {
            stopAutoScroll();
            return;
        }
        mViews.scrollView.getLocationInWindow(mScratchLocation);
        final int viewportHeight = mViews.scrollView.getHeight();
        final long now = SystemClock.uptimeMillis();
        final float frameRatio = FrameTiming.ratio(now, mAutoScrollLastTimeMs);
        mAutoScrollLastTimeMs = now;

        final int step = SessionOverviewReorderMath.autoScrollStep(
                mHoverWindowY - mScratchLocation[1], viewportHeight,
                mAutoScrollBandPx, mAutoScrollMaxStepPx, frameRatio);
        if (step == 0) {
            stopAutoScroll();
            return;
        }
        mViews.scrollView.scrollBy(0, step);
        applyHoverTarget();
        mViews.scrollView.postOnAnimation(mAutoScrollRunnable);
    }

    private void stopAutoScroll() {
        if (mViews.scrollView != null) {
            mViews.scrollView.removeCallbacks(mAutoScrollRunnable);
        }
        mAutoScrollPosted = false;
        mAutoScrollLastTimeMs = 0L;
    }

    /** Animate the add button back to rest and restore the previously hovered card. */
    private void clearGestureHover() {
        mAddButtonHover.setHovered(false);
        clearCardHover();
    }

    /**
     * Current on-screen rect of a card's preview, including the hover scale.
     *
     * <p>{@link View#getLocationInWindow(int[])} already maps the view's origin through its
     * ancestors' transforms, so the top-left is lifted. Only the layout width/height still need
     * the scale applied; scaling the mapped rect a second time would overshoot.</p>
     */
    @Nullable
    private Rect visualPreviewRect(@NonNull SessionOverviewCardView.Card card) {
        final int[] origin = contentOrigin(mScratchOrigin);
        return origin == null ? null : visualChildRect(card, card.views.preview, origin);
    }

    /** Freeze the full visual state of a hovered card before its lift animator is released. */
    @Nullable
    private LiftStart captureLiftStart(@NonNull SessionOverviewCardView.Card card) {
        final Rect preview = visualPreviewRect(card);
        if (preview == null || preview.isEmpty()) {
            return null;
        }
        final Resources res = mHost.getResources();
        // Hover-to-select only applies the 254/255 alpha step. Freeze that value explicitly so a
        // stale alpha from an interrupted gesture cannot leak into the opening terminal flight.
        return new LiftStart(preview, card.views.root.getScaleX(),
                FloatingShadow.OVERVIEW_CARD_HOVER_ALPHA,
                card.views.root.getTranslationZ(),
                FloatingShadow.overviewCardShadowColor(res, mHost.isCachedSchemeLight()));
    }

    /** On-screen rect of a card child, including the root's hover scale. */
    @Nullable
    private Rect visualChildRect(@NonNull SessionOverviewCardView.Card card, @NonNull View child,
                                 @NonNull int[] origin) {
        if (!child.isAttachedToWindow() || child.getWidth() <= 0
                || child.getHeight() <= 0) {
            return null;
        }
        final int[] location = new int[2];
        child.getLocationInWindow(location);
        final float scaleX = card.views.root.getScaleX();
        final float scaleY = card.views.root.getScaleY();
        final int left = location[0] - origin[0];
        final int top = location[1] - origin[1];
        return new Rect(left, top,
                left + Math.round(child.getWidth() * scaleX),
                top + Math.round(child.getHeight() * scaleY));
    }

    /** Topmost card whose preview contains the given window point, or null. */
    @Nullable
    private SessionOverviewCardView.Card findCardAtWindowPoint(float windowX, float windowY) {
        for (int i = mCards.size() - 1; i >= 0; i--) {
            final SessionOverviewCardView.Card card = mCards.get(i);
            if (card.views.root.getVisibility() != View.VISIBLE) {
                continue;
            }
            // The preview is temporarily hidden while the opening flight covers it, so the card
            // root is the stable hit target for the whole gesture.
            if (containsWindowPoint(card.views.root, windowX, windowY)) {
                return card;
            }
        }
        return null;
    }

    /** True when the view is visible and the window point falls inside its clipped bounds. */
    private boolean containsWindowPoint(@NonNull View view, float windowX, float windowY) {
        if (!view.getGlobalVisibleRect(mScratchHitRect) || mScratchHitRect.isEmpty()) {
            return false;
        }
        return windowX >= mScratchHitRect.left && windowX < mScratchHitRect.right
                && windowY >= mScratchHitRect.top && windowY < mScratchHitRect.bottom;
    }


    /**
     * Glide just far enough to show a newly appended card in full.
     *
     * <p>The opening restore owns the scroll offset until it has run. A card added in that first
     * frame is remembered and revealed as soon as the restore finishes, instead of being left
     * only partly on screen at the inherited position. Otherwise the closest offset that keeps
     * the card clear of the status bar and the viewport bottom is chosen, so a fifth tab only
     * scrolls the height of the new row instead of recentring the whole grid. The final offset
     * continues by one outer gutter below the card, so the new row is not pinned to the viewport
     * edge; that extra travel is clamped to the content end.</p>
     *
     * <p>The movement uses {@link SessionOverviewScrollView#settleScrollTo(int)}, the same
     * 250 ms decelerating settle a removal uses when the grid shrinks under the viewport. A
     * platform smooth scroll would use a different curve and could be cut short by the next
     * layout-driven {@code scrollTo}.</p>
     */
    private void smoothScrollToCard(@NonNull SessionOverviewCardView.Card card) {
        if (!canSmoothScrollToCard()) {
            return;
        }
        if (mRestoreScrollOnOpen) {
            deferReveal(card);
            return;
        }
        final int viewportHeight = mViews.scrollView.getHeight();
        final SessionOverviewGridMath.Layout layout = mViews.grid.getGridLayout();
        if (!isRevealLayoutReady(layout) || viewportHeight <= 0) {
            deferRevealRetry(card);
            return;
        }
        final int index = mCards.indexOf(card);
        if (index < 0) {
            clearPendingRevealIfCurrent(card);
            return;
        }
        final SessionOverviewGridMath.Slot slot = layout.slot(index);
        if (slot == null) {
            deferRevealRetry(card);
            return;
        }
        mPendingRevealCard = null;
        mPendingRevealAttempts = 0;
        scrollToCardSlot(layout, slot, viewportHeight);
    }

    private boolean canSmoothScrollToCard() {
        if (mViews.scrollView == null || mViews.grid == null || !mShowing) {
            return false;
        }
        // The closing snapshot already captured the viewport. A pending reveal that fires after
        // the snapshot would scroll the grid under the expanding terminal.
        if (mClosingTransition != null || mPendingClosingCard != null) {
            return false;
        }
        if (mLayoutTransition != null && mLayoutTransition.isActive()) {
            return false;
        }
        // The add-button release opens a terminal outside the grid. Keep the viewport exactly
        // where the gesture left it until the expansion owns the screen.
        return !mTerminalAddFlight.isActive();
    }

    private static boolean isRevealLayoutReady(@Nullable SessionOverviewGridMath.Layout layout) {
        return layout != null && layout.hasCards() && layout.cardHeight > 0;
    }

    private void deferReveal(@Nullable SessionOverviewCardView.Card card) {
        // The opening restore still owns scrollY. Remember the target and reveal it as soon as
        // that restore finishes; without this the new row can stay only partly on screen.
        mPendingRevealCard = card;
        mPendingRevealAttempts = 0;
    }

    private void deferRevealRetry(@Nullable SessionOverviewCardView.Card card) {
        mPendingRevealCard = card;
        if (++mPendingRevealAttempts <= 20) {
            mViews.grid.post(this::revealPendingCard);
            return;
        }
        mPendingRevealCard = null;
    }

    private void clearPendingRevealIfCurrent(@Nullable SessionOverviewCardView.Card card) {
        if (mPendingRevealCard == card) {
            mPendingRevealCard = null;
        }
    }

    private void scrollToCardSlot(@NonNull SessionOverviewGridMath.Layout layout,
                                  @NonNull SessionOverviewGridMath.Slot slot, int viewportHeight) {
        final int topInset = mViews.grid.getPaddingTop();
        final int maxScroll = Math.max(0, mViews.grid.getHeight() - viewportHeight);
        final int cardTop = topInset + slot.top;
        // Stop one outer gutter past the card's bottom edge, not flush with the viewport. The
        // larger top/bottom spacing is part of the layout now, so the extra travel uses the same
        // outer gutter; the helper still clamps it to the real content end.
        final int target = ScrollMath.scrollForAppendedCard(
                mViews.scrollView.getScrollY(), viewportHeight, topInset, maxScroll,
                cardTop, cardTop + layout.cardHeight, layout.outerGap);
        if (mViews.scrollView instanceof SessionOverviewScrollView) {
            ((SessionOverviewScrollView) mViews.scrollView).settleScrollTo(target);
            return;
        }
        if (target != mViews.scrollView.getScrollY()) {
            mViews.scrollView.smoothScrollTo(0, target);
        }
    }

    /** Retry an appended-card reveal that was deferred until the opening restore finished. */
    private void revealPendingCard() {
        final SessionOverviewCardView.Card card = mPendingRevealCard;
        if (card == null) {
            return;
        }
        if (!mShowing || !mCards.contains(card)) {
            mPendingRevealCard = null;
            return;
        }
        smoothScrollToCard(card);
    }

    /**
     * Restore the grid's opening scroll position while keeping the active card fully visible.
     *
     * <p>This is an opening-only operation: the preferred offset is the one saved when the
     * overview last closed, shifted by the smallest amount needed to keep the active card
     * together with its top and bottom outer gutters between the status-bar strip and the bottom
     * of the viewport. With up to four sessions the scroll range is zero. Deletions, reorders and
     * other model updates must not call it: they leave the viewport where the user scrolled it.</p>
     *
     * <p>This runs before the opening animator starts, so the terminal has a fully visible card
     * to fly into.</p>
     */
    private void scrollToActiveCard() {
        if (!canScrollToActiveCard()) {
            return;
        }
        final SessionOverviewGridMath.Layout layout = mViews.grid.getGridLayout();
        if (!isRevealLayoutReady(layout)) {
            return;
        }
        final int viewportHeight = mViews.scrollView.getHeight();
        if (viewportHeight <= 0) {
            return;
        }
        final int maxScroll = Math.max(0, mViews.grid.getHeight() - viewportHeight);
        final int currentScroll = mViews.scrollView.getScrollY();
        final SessionOverviewCardView.Card active = findCard(mHost.getCurrentSession());
        final int index = active != null ? mCards.indexOf(active) : -1;
        if (index < 0) {
            scrollToPreferredOffset(currentScroll, maxScroll);
            return;
        }
        scrollToActiveSlot(layout, index, currentScroll, maxScroll, viewportHeight);
    }

    private boolean canScrollToActiveCard() {
        return mShowing && !isActiveCardScrollBlocked();
    }

    private boolean isActiveCardScrollBlocked() {
        if (!areScrollViewsReady() || isClosingOrDragging()) {
            return true;
        }
        if (mTerminalAddFlight.isActive() || isLayoutTransitionActive()) {
            return true;
        }
        return isOverviewContentSettling();
    }

    private boolean areScrollViewsReady() {
        return mViews.scrollView != null && mViews.grid != null && mViews.grid.isLaidOut();
    }

    private boolean isClosingOrDragging() {
        return mClosingTransition != null || mPendingClosingCard != null
                || mDragController != null && mDragController.isActive();
    }

    private boolean isLayoutTransitionActive() {
        return mLayoutTransition != null && mLayoutTransition.isActive();
    }

    private boolean isOverviewContentSettling() {
        return mViews.scrollView instanceof SessionOverviewScrollView
                && ((SessionOverviewScrollView) mViews.scrollView).isContentSettling();
    }

    private void scrollToPreferredOffset(int currentScroll, int maxScroll) {
        final int preferred = mRestoreScrollOnOpen
                ? Math.max(0, mRememberedScrollY) : currentScroll;
        applyScrollTarget(Math.max(0, Math.min(maxScroll, preferred)));
    }

    private void scrollToActiveSlot(@NonNull SessionOverviewGridMath.Layout layout, int index,
                                    int currentScroll, int maxScroll, int viewportHeight) {
        final SessionOverviewGridMath.Slot slot = layout.slot(index);
        if (slot == null) {
            return;
        }
        final int topInset = mViews.grid.getPaddingTop();
        final int cardTop = topInset + slot.top;
        final int preferred = mRestoreScrollOnOpen
                ? (mRememberedScrollY >= 0 ? mRememberedScrollY : slot.top) : currentScroll;
        // While a new card is revealing, this layout-driven path must land on the same offset as
        // the explicit append scroll: one outer gutter below the card, clamped to the content
        // end. Otherwise a layout pass could leave the card flush with the edge.
        final int target = !mRestoreScrollOnOpen && hasAppearingCards()
                ? ScrollMath.scrollForAppendedCard(
                        preferred, viewportHeight, topInset, maxScroll,
                        cardTop, cardTop + layout.cardHeight, layout.outerGap)
                : ScrollMath.scrollForActiveCard(
                        preferred, viewportHeight, topInset, maxScroll,
                        cardTop - layout.outerGap,
                        cardTop + layout.cardHeight + layout.outerGap);
        applyScrollTarget(target);
    }

    private void applyScrollTarget(int target) {
        if (mViews.scrollView.getScrollY() == target) {
            return;
        }
        // A layout pass can arrive after a new card was appended but before the explicit reveal
        // scroll. That pass must glide like the append, not snap to the target.
        if (!mRestoreScrollOnOpen && hasAppearingCards()
                && mViews.scrollView instanceof SessionOverviewScrollView) {
            ((SessionOverviewScrollView) mViews.scrollView).settleScrollTo(target);
            return;
        }
        mViews.scrollView.scrollTo(0, target);
    }

    private void buildCards(@NonNull List<TermuxSession> sessions) {
        releaseCards();
        for (TermuxSession termuxSession : sessions) {
            if (termuxSession == null) {
                continue;
            }
            final TerminalSession session = termuxSession.getTerminalSession();
            if (session == null) {
                continue;
            }
            final SessionOverviewCardView.Card card = createCard(session);
            mViews.grid.addView(card.views.root);
            mCards.add(card);
        }
        // The cards were created after the pre-build updateGridAspect() call; give every new
        // card its own exact glyph grid and refresh the reference slot.
        updateGridAspect();
        mViews.grid.requestLayout();
        // A rebuild replaces the cards under an active opening gesture. The grid container's own
        // bounds may not change, so its layout listener cannot be the only readiness signal.
        scheduleOpeningGridReadyAfterLayout();
    }

    /**
     * Inflate and wire one overview card. The caller owns adding it to the grid and to
     * {@link #mCards}; this keeps the initial build and the append path from duplicating the
     * card setup.
     */
    @NonNull
    private SessionOverviewCardView.Card createCard(@NonNull TerminalSession session) {
        final SessionOverviewCardView root =
                (SessionOverviewCardView) mViews.inflater.inflate(
                        R.layout.item_session_overview_card, mViews.grid, false);
        final ImageView preview = root.findViewById(R.id.session_overview_preview);
        final SessionOverviewTabTitleView tab =
                root.findViewById(R.id.session_overview_tab);
        final ImageButton close = root.findViewById(R.id.session_overview_close);
        final SessionOverviewCardView.Card card = new SessionOverviewCardView.Card(root, preview, tab, close, session);
        root.setOnClickListener(v -> selectSession(card.model.session));
        if (mDragController != null) {
            root.setOnTouchListener((view, event) -> mDragController.onTouch(root, event));
        }
        root.setOnSwipeDismissListener((view, direction) -> closeSession(card));
        close.setOnClickListener(v -> closeSessionFromButton(card));
        mCardTabMetrics.apply(card);
        mCardBinder.applyCardAppearance(card);
        mCardBinder.bindTab(card, session == mHost.getCurrentSession());
        return card;
    }

    private void reloadDimensions() {
        mCardTabMetrics.reload();
        mCardStrokeWidth = Math.round(
                mHost.getResources().getDimension(R.dimen.session_overview_card_stroke));
    }

    /**
     * Re-apply resource-dependent sizes after a configuration change.
     *
     * <p>An opening flight is deliberately not cancelled here. {@code keyboardHidden} is a
     * declared configuration change in the manifest, and the flight itself hides the IME; a
     * cancel would abort the animation before its first frame. The flight reads the card and pill
     * bounds live on every frame, so a rotation or split-screen resize can simply retarget it for
     * the few remaining milliseconds.</p>
     */
    public void onConfigurationChanged(@NonNull Configuration config) {
        // This is the authoritative new shape. Resources and view bounds can still describe the
        // previous orientation for one or more frames, so remember the dispatched value before
        // any callback below can read them.
        mLastConfiguration = new Configuration(config);
        reloadDimensions();
        // Do not cancel the add-button morph here. A keyboardHidden configuration change is part
        // of the opening transition itself, and the morph's layout listener follows any bottom-
        // strip shift, so the flight can retarget instead of ending on the first IME frame.
        cancelCardCloseAnimation();
        if (mLayoutTransition != null) {
            mLayoutTransition.finishNow();
        }
        // A viewport change cancels every positional animation, including the independent
        // opening/reveal scroll settle, before the new geometry is applied.
        if (mViews.scrollView instanceof SessionOverviewScrollView) {
            ((SessionOverviewScrollView) mViews.scrollView).finishContentTransition();
        }
        if (mDragController != null) {
            mDragController.cancelForModelChange();
        }
        // Notify the grid explicitly: no polling of a layout pass is needed to discover the new
        // viewport shape. SessionOverviewCardView.Card sizing keeps the stable height; centring follows the visible one.
        if (mViews.grid != null && mViews.scrollView != null) {
            mViews.grid.onOverviewViewportChanged(mViews.scrollView.getHeight(), mViews.scrollView.getHeight());
        }
        // The add-session source was captured in the old geometry; drop the ghost and reveal
        // the card normally in the new layout.
        cancelAddTabFlight(true, true);
        cancelTerminalAddFlight(true, true);
        // A closing expansion also captured old geometry. Cancel it before the new window
        // shape is applied, so the overview stays open with a real button and real cards.
        cancelClosingTransition();
        if (!mShowing) {
            return;
        }
        applyOverviewBackground();
        updateGridAspect();
        mPreviewScheduler.markResizedDirty();
        refreshCardTabMetrics();
        mPreviewScheduler.scheduleAll();
    }

    /**
     * Rebuild the card grid after the overview font size changed while the overlay is visible.
     *
     * <p>The preview font determines the reference columns and rows as well as the glyph raster,
     * so this is the same geometry pass a configuration change runs. A stopped or closing
     * overview deliberately does nothing: resume recomputes the grid from the preference, and a
     * closing flight already captured the old glyph pitch.
     */
    public void onPreviewFontSizeChanged() {
        if (!mShowing || mActivityStopped || mViews.grid == null) {
            return;
        }
        if (mPendingClosingCard != null || mClosingTransition != null) {
            return;
        }
        updateGridAspect();
        mPreviewScheduler.markResizedDirty();
        mPreviewScheduler.scheduleAll();
    }

    /**
     * Re-apply the strip's current tab height and line count to every card.
     *
     * <p>Used after a configuration change and on resume: a rotation can finish while the
     * activity is stopped, so the overview may still hold cards measured in the old window
     * shape even though {@link TermuxActivity#applyTabHeightMode()} has since updated the strip.
     */
    private void refreshCardTabMetrics() {
        final TerminalSession current = mHost.getCurrentSession();
        for (SessionOverviewCardView.Card card : mCards) {
            mCardTabMetrics.apply(card);
            mCardBinder.applyCardAppearance(card);
            if (card.render.tabBackground != null) {
                card.render.tabBackground.setCornerRadius(mCardTabMetrics.tabCornerRadius());
            }
            mCardBinder.bindTab(card, card.model.session == current);
        }
    }

    /**
     * Adopt the corrected window shape after the activity's late reconciliation.
     *
     * <p>This is the late counterpart to {@link #onConfigurationChanged(Configuration)}: if the
     * first dispatch carried the old screen dimensions, the viewport guard and the cards were
     * refreshed from the old strip mode. Keeping the corrected configuration lets the measured
     * overlay and the card tabs agree without waiting for the next rotation.</p>
     */
    public void onWindowShapeCorrected(@NonNull Configuration config) {
        mLastConfiguration = new Configuration(config);
        if (!mShowing || mViews.overlay == null) {
            return;
        }
        updateGridAspect();
        mPreviewScheduler.markResizedDirty();
        refreshCardTabMetrics();
        mPreviewScheduler.scheduleAll();
    }

    /**
     * Repaint the window background and the card outlines after the live terminal background
     * changes. This runs for OSC palette updates and scheme swaps while the overview is open.
     */
    public void onTerminalBackgroundChanged() {
        if (!mShowing) {
            return;
        }
        // A newly created session reports its palette before the reveal has finished. Repainting
        // the window here would flash the backdrop under the fading card; the reveal end action
        // applies the final colour without cutting the animation.
        if (!hasAppearingCards()) {
            applyOverviewBackground();
        }
        for (SessionOverviewCardView.Card card : mCards) {
            mCardBinder.applyCardAppearance(card);
        }
        // Palette changes can arrive without a text event (for example an OSC colour update).
        // Previews paint the emulator's current palette, so every bitmap has to be re-baked.
        mPreviewScheduler.scheduleAll();
    }

    /**
     * Drive the outline painted on the flying frame itself, so it stays visible over the grid.
     * Width and colour are explicit: the active card must carry its own highlight through the
     * flight instead of falling back to the generic card stroke.
     */
    private void applyFlightBorder(@Nullable ImageView ghost, float width, int color,
                                   float radius, float alpha) {
        if (ghost instanceof TopCropImageView) {
            ((TopCropImageView) ghost).setFlightBorder(
                    width, color, radius, alpha);
        }
    }

    /** One source for the closing frame's stroke width, colour, radius and alpha. */
    private void applyClosingTerminalBorder(@NonNull ClosingTransition transition,
                                            float progress, float radius) {
        final float p = SessionOverviewTransitionMath.clamp01(progress);
        if (transition.addButtonSource != null) {
            applyFlightBorder(transition.terminalGhost,
                    SessionOverviewAddButtonTerminalMath.strokeWidth(p,
                            transition.addButtonSource.strokeWidth, mCardStrokeWidth),
                    mCardBinder.cardBorderColor(transition.card), radius,
                    SessionOverviewAddButtonTerminalMath.terminalBorderAlpha(p));
        } else {
            applyFlightBorder(transition.terminalGhost, mCardStrokeWidth,
                    mCardBinder.cardBorderColor(transition.card), radius,
                    SessionOverviewTransitionMath.closingFrameOutlineAlpha(p));
        }
    }












    /** Read the user-facing FPS cap once per overview show/resume and cache its interval. */
    private void refreshPreviewThrottleInterval() {
        final TermuxAppSharedPreferences prefs = mHost.getPreferences();
        final int fps = prefs != null
            ? prefs.getSessionOverviewPreviewFps()
            : TermuxPreferenceConstants.TERMUX_APP.DEFAULT_VALUE_SESSION_OVERVIEW_PREVIEW_FPS;
        mPreviewIntervalMs = SessionOverviewPreviewThrottle.intervalMs(fps);
    }

    /** Read the selected card's outline highlight strength. */
    private void refreshActiveTerminalHighlightPreference() {
        final TermuxAppSharedPreferences prefs = mHost.getPreferences();
        final int percent;
        if (prefs != null) {
            percent = prefs.getSessionOverviewActiveTerminalHighlight();
        } else {
            percent = TermuxPreferenceConstants.TERMUX_APP
                .DEFAULT_VALUE_SESSION_OVERVIEW_ACTIVE_TERMINAL_HIGHLIGHT;
        }
        mActiveTerminalHighlight = percent / 100f;
    }

    /**





















     * Background transparency used by every overview thumbnail and flight frame.
     *
     * <p>The overview backdrop is only slightly opaque, so each thumbnail still paints the
     * terminal background itself at the same alpha the live terminal uses. At 0% the historical
     * opaque bitmap path is kept.</p>
     */
    private int previewBackgroundTransparency() {
        return mHost.getEffectiveBackgroundTransparency();
    }

    /**
     * Decor colour behind the overview grid.
     *
     * <p>With the wallpaper feature on the backdrop transparency is the terminal's plus a fixed
     * 20 percentage points, so the wallpaper stays visible while the grid is dimmed more than the
     * terminal itself. The hole under a flying terminal is painted back with the terminal colour
     * and alpha at the flight endpoints instead of being fully clear; that endpoint tint is what
     * keeps the rounded corners from flickering. At 0% the terminal colour stays opaque.</p>
     */
    private int overviewBackdropColor(int color) {
        if (!mHost.isWallpaperVisibleBehindTerminal()) {
            return color;
        }
        return TermuxColorSchemeManager.withAlpha(color, Math.round(255f * mOverviewBackdropAlpha));
    }

    /** Refresh the cached backdrop alpha from the live terminal transparency. */
    private void updateOverviewBackdropAlpha() {
        if (!mHost.isWallpaperVisibleBehindTerminal()) {
            mOverviewBackdropAlpha = 1f;
            return;
        }
        final int transparency = Math.min(100,
                OVERVIEW_BACKDROP_TRANSPARENCY_OFFSET
                        + mHost.getEffectiveBackgroundTransparency());
        mOverviewBackdropAlpha = (100f - transparency) / 100f;
    }


    private int previewTextSizeDp() {
        final TermuxAppSharedPreferences prefs = mHost.getPreferences();
        return prefs != null ? mHost.getSessionOverviewFontSizeDp() : 14;
    }

    /** Density used to turn the dp preview size into the bitmap and pty pixel geometry. */
    private float previewDensity() {
        return mHost.getResources().getDisplayMetrics().density;
    }

    /** Glyph pitch of the live terminal, including the landscape override when active. */
    private int terminalTextSizeDp() {
        return mHost.getTerminalFontSizeDp();
    }

    /**
     * Switch the opening flight from the live terminal pitch to the overview pitch at the
     * midpoint. The active session is moved to the overview grid in the same pass, so the first
     * frame with the new pitch also has the column and row count of the card it is shrinking to.
     */
    private void finishOpeningFontHandoff(@NonNull Transition transition) {
        final TerminalSession session = transition.session;
        final ViewportGrid grid = mOverviewGrid;
        boolean resizeDeferred = false;
        if (session != null && session == mOpeningGridHandoffSession) {
            mOpeningGridHandoffSession = null;
            resizeDeferred = applyGridToSessionDeferred(grid, session);
            final SessionOverviewCardView.Card card = transition.activeCard;
            if (card != null && card.model.session == session) {
                card.render.previewDirty = true;
                if (!resizeDeferred) {
                    // No asynchronous resize is pending; still post the preview so the animation
                    // callback does not capture it inline.
                    postPreviewRequest(card);
                }
                // Otherwise the publication marks the card dirty and requests this preview from
                // onSessionTextChanged with the new grid already in place.
            }
        }
        if (transition.frame != null) {
            transition.frame.setTextSizeDp(previewTextSizeDp(), previewDensity());
            // The card endpoint uses the same stretched mapping as the preview. With the
            // option off this restores the historical width-fit/top-crop frame.
            transition.frame.setStretchToFill(transition.stretchGlyphGrid);
            if (transition.stretchGlyphGrid) {
                final SessionOverviewCardView.Card card = transition.activeCard;
                transition.frame.setStretchedPreviewTarget(
                        card != null ? cardPreviewTargetWidth(card) : 0,
                        card != null ? cardPreviewTargetHeight(card) : 0);
            }
            if (resizeDeferred && grid != null) {
                transition.frame.expectGrid(grid.columns, grid.rows);
            }
            // The new side is rasterized on the frame lane. Until it lands, the old front keeps
            // its own render geometry, so this callback never blocks the animation thread.
        }
    }

    /** Switch the closing flight from the overview pitch to the live terminal pitch. */
    private void finishClosingFontHandoff(@NonNull ClosingTransition transition) {
        final ViewportGrid grid = transition.terminalGrid;
        final boolean resizeDeferred = applyGridToSessionDeferred(grid, transition.session);
        if (transition.frame != null) {
            transition.frame.setTextSizeDp(terminalTextSizeDp(), previewDensity());
            transition.frame.setStretchToFill(transition.stretchGlyphGrid);
            if (transition.stretchGlyphGrid) {
                transition.frame.setStretchedPreviewTarget(0, 0);
            }
            if (resizeDeferred && grid != null) {
                transition.frame.expectGrid(grid.columns, grid.rows);
            }
            // Repaint the terminal side on the frame lane. The old card raster stays mapped to
            // its card geometry until the new raster swaps in, so no synchronous render or
            // native resize runs inside the animation callback.
        }
    }

    private void postPreviewRequest(@NonNull SessionOverviewCardView.Card card) {
        final View grid = mViews.grid;
        if (grid == null || !grid.isAttachedToWindow()) {
            mPreviewScheduler.request(card);
            return;
        }
        grid.post(() -> {
            if (mShowing && mCards.contains(card)) {
                mPreviewScheduler.request(card);
            }
        });
    }

    /** Resting preview width used to fit the card side of a stretched flight. */
    private int cardPreviewTargetWidth(@NonNull SessionOverviewCardView.Card card) {
        final int width = card.views.preview.getWidth();
        return width > 0 ? width : mCardWidth;
    }

    /** Resting preview height used to fit the card side of a stretched flight. */
    private int cardPreviewTargetHeight(@NonNull SessionOverviewCardView.Card card) {
        final int height = card.views.preview.getHeight();
        return height > 0 ? height : mCardHeight;
    }

    /** Whether hovering over a terminal card in overview plays a soft haptic tick. */
    private boolean hapticOverviewCardHoverEnabled() {
        final TermuxAppSharedPreferences prefs = mHost.getPreferences();
        return prefs == null || prefs.isTerminalHapticOverviewCardHoverEnabled();
    }

    /** Whether the live terminal fills its whole view with the glyph grid. */
    private boolean stretchGlyphGridEnabled() {
        final TermuxAppSharedPreferences prefs = mHost.getPreferences();
        return prefs != null && prefs.isTerminalStretchGlyphGridEnabled();
    }

    private void applyGridToSession(@Nullable ViewportGrid grid,
                                    @Nullable TerminalSession session) {
        if (grid == null || session == null) {
            return;
        }
        final TerminalEmulator emulator = session.getEmulator();
        if (emulator == null) {
            return;
        }
        // The session fields hold the requested grid, which can run ahead of the emulator while
        // an asynchronous hand-off resize publishes. Compare both so a synchronous restore also
        // cancels a queued resize whose frame has not landed yet.
        final boolean alreadyOnGrid = grid.matches(emulator)
                && session.hasSize(grid.columns, grid.rows, grid.cellWidthPx, grid.cellHeightPx);
        if (alreadyOnGrid) {
            return;
        }
        session.updateSize(grid.columns, grid.rows, grid.cellWidthPx, grid.cellHeightPx);
    }

    /**
     * Hand-off variant of {@link #applyGridToSession}: queue the pty resize on the Ghostty worker
     * and let the emulator adopt the published frame on the main loop.
     *
     * @return true while the requested grid is still waiting for an asynchronous publication
     */
    private boolean applyGridToSessionDeferred(@Nullable ViewportGrid grid,
                                               @Nullable TerminalSession session) {
        if (grid == null || session == null) {
            return false;
        }
        final TerminalEmulator emulator = session.getEmulator();
        if (emulator == null) {
            return false;
        }
        if (grid.matches(emulator)) {
            if (!session.hasSize(grid.columns, grid.rows, grid.cellWidthPx, grid.cellHeightPx)) {
                // A deferred resize to another grid is still queued in the session fields while
                // the emulator has not published it yet. Restore the session synchronously so
                // the queued worker resize is replaced instead of landing later on the wrong grid.
                session.updateSize(grid.columns, grid.rows, grid.cellWidthPx, grid.cellHeightPx);
            }
            return false;
        }
        final boolean queued = session.updateSizeDeferred(
                grid.columns, grid.rows, grid.cellWidthPx, grid.cellHeightPx);
        return queued || !grid.matches(session.getEmulator());
    }

    /**
     * Keep pager pages from publishing their live terminal geometry while the overview owns the
     * pty grid. A card reorder moves pages and can rebind the active one; without this gate the
     * session is resized back to the terminal grid in the middle of the overview.
     */
    private void setPtySizeClaimsSuspended(boolean suspended) {
        setPtySizeClaimsSuspended(suspended, null);
    }

    private void setPtySizeClaimsSuspended(boolean suspended,
                                           @Nullable TerminalSession resumeTarget) {
        final SessionPagerManager pager = mHost.getSessionPagerManager();
        if (pager != null) {
            pager.setSizeClaimsSuspended(suspended, resumeTarget);
        }
    }

    private void clearOpeningGridHandoff(@Nullable TerminalSession session) {
        if (session != null && session == mOpeningGridHandoffSession) {
            mOpeningGridHandoffSession = null;
        }
    }

    @NonNull
    private Typeface previewTypeface() {
        return mHost.getTermuxTerminalSessionClient() != null
                ? mHost.getTermuxTerminalSessionClient().getTerminalTypeface()
                : Typeface.MONOSPACE;
    }

    /**
     * Normal terminal grid for the active terminal slot. Used by the opening preparation and by
     * the closing capture, both of which need the slot geometry independent of the session's
     * current overview grid. Returns null until the view has a usable size.
     */
    @Nullable
    private ViewportGrid terminalGridForViewport(@Nullable TerminalView terminal) {
        if (terminal == null || !terminal.isAttachedToWindow()
                || terminal.getWidth() <= 0 || terminal.getHeight() <= 0) {
            return null;
        }
        return TerminalPreviewRenderer.viewportGridDp(
                terminal.getWidth(), terminal.getHeight(),
                terminalTextSizeDp(), previewDensity(), previewTypeface());
    }

    /**
     * Re-target the cards after the live terminal viewport changed.
     *
     * <p>The terminal may resize from an IME-compressed height to its current height after the
     * grid has already been built. The normal grid is recomputed from the viewport that exists
     * now and published to stale sessions before the cards are measured again.</p>
     */
    public void onTerminalViewportChanged() {
        if (mOpeningPreparation.isPending()) {
            // Do not build the grid from a viewport that is still growing. The same callback
            // is the event that tells the opening phase when the terminal layout is final.
            mOpeningPreparation.tryFinish();
            return;
        }
        if (!isShownStably()) {
            return;
        }
        // The activity reports this after the real terminal viewport has been laid out. Apply the
        // new shape immediately; positional animations are dropped below unless a structural
        // transition is still using the viewport.
        applyViewportToGrid();
        finishViewportTransitionsIfIdle();
        cancelDragForModelChange();
        updateGridAspect();
        mPreviewScheduler.markResizedDirty();
        mPreviewScheduler.scheduleAll();
    }

    private boolean isShownStably() {
        return mShowing && mClosingTransition == null && mPendingClosingCard == null;
    }

    private void applyViewportToGrid() {
        if (mViews.grid != null && mViews.scrollView != null) {
            final int visibleHeight = mViews.scrollView.getHeight();
            mViews.grid.onOverviewViewportChanged(visibleHeight, visibleHeight);
        }
    }

    private void finishViewportTransitionsIfIdle() {
        // Reaching MAX_SESSIONS toggles the tab-strip "+", which changes the tab panel height and
        // therefore the terminal viewport. That can land in the middle of an add or removal
        // transition. The transition owns the viewport until it lands: finishing it here would
        // snap the grid to the final scroll position in one frame instead of gliding to it.
        final boolean transitionOwnsViewport =
                mLayoutTransition != null && mLayoutTransition.isActive()
                || hasAppearingCards()
                    && mViews.scrollView instanceof SessionOverviewScrollView
                    && ((SessionOverviewScrollView) mViews.scrollView).isContentSettling();
        if (!transitionOwnsViewport) {
            if (mLayoutTransition != null) {
                mLayoutTransition.finishNow();
            }
            if (mViews.scrollView instanceof SessionOverviewScrollView) {
                ((SessionOverviewScrollView) mViews.scrollView).finishContentTransition();
            }
        }
    }

    private void cancelDragForModelChange() {
        // The flight card must stay at alpha 0 until the ghost lands; skip only its visual reset
        // here.
        if (mDragController != null) {
            mDragController.cancelForModelChange(
                    mAddTabFlight.card() != null ? mAddTabFlight.card().views.root : null);
        }
    }

    /**
     * Viewport the card grid should be sized for: the terminal's glyph-grid viewport, not the
     * full-bleed pager.
     *
     * <p>{@link TermuxActivity#getTerminalContentViewportForOverview()} subtracts the per-page
     * {@code terminal-margin-*} layout margins and adds the IME inset back. The overlay and the
     * dispatched configuration are used only as orientation guards: after a rotation the pager
     * (and the active page) can still describe the previous shape for a frame. Do not invent
     * exact dimensions from them; the overlay includes the tab strip, toolbar and system bars,
     * and {@code screenWidthDp/screenHeightDp} describe the whole window, so either would give
     * the cards the wrong aspect. Returning zero lets {@link #updateGridAspect()} fall back to
     * the active emulator until layout catches up.</p>
     *
     * @return packed {@code {width, height}}, either axis may be zero before the first layout
     */
    private int[] currentGridViewport() {
        final int[] viewport = mHost.getTerminalContentViewportForOverview();
        final int width = viewport[0];
        final int height = viewport[1];
        if (width <= 0 || height <= 0) {
            return new int[]{0, 0};
        }
        if (width == height) {
            return viewport;
        }

        // The overlay is this window's actual surface. Its orientation is authoritative in
        // split-screen and floating windows, where the activity's Configuration orientation can
        // disagree with the window's aspect.
        if (hasMeasuredOverlay()) {
            return overlayOrientationDisagrees(width, height) ? new int[]{0, 0} : viewport;
        }

        // No measured overlay yet (cold start). Configuration is a weaker guard, but it is only
        // used while the window surface cannot answer for itself.
        return configurationOrientationDisagrees(width, height) ? new int[]{0, 0} : viewport;
    }

    private boolean hasMeasuredOverlay() {
        return mViews.scrollView != null && mViews.grid != null;
    }

    private boolean overlayOrientationDisagrees(int width, int height) {
        final int overlayWidth = mViews.scrollView.getWidth()
                - mViews.grid.getPaddingLeft() - mViews.grid.getPaddingRight();
        final int overlayHeight = mViews.scrollView.getHeight()
                - mViews.grid.getPaddingTop() - mViews.grid.getPaddingBottom();
        if (overlayWidth <= 0 || overlayHeight <= 0) {
            return false;
        }
        return (width > height) != (overlayWidth > overlayHeight);
    }

    private boolean configurationOrientationDisagrees(int width, int height) {
        final Configuration config = mLastConfiguration != null
                ? mLastConfiguration
                : mHost.getResources().getConfiguration();
        if (config.orientation != Configuration.ORIENTATION_LANDSCAPE
                && config.orientation != Configuration.ORIENTATION_PORTRAIT) {
            return false;
        }
        final boolean landscape = config.orientation == Configuration.ORIENTATION_LANDSCAPE;
        return (width > height) != landscape;
    }

    /**
     * Choose the glyph grid the overview uses for every card and publish it to stale sessions.
     *
     * <p>The grid is computed once from the terminal content viewport (pager minus the
     * per-page margins, with the IME height added back), or from the active emulator's own grid
     * when there is no measurable view yet. Both entry points return the same
     * {@link ViewportGrid}, so the columns and rows the sessions are resized to and the
     * reference grid the shared raster is fitted for cannot disagree.</p>
     */
    private void updateGridAspect() {
        if (mViews.grid == null) {
            return;
        }
        final int textSizeDp = previewTextSizeDp();
        final float density = previewDensity();
        final Typeface typeface = previewTypeface();
        final int[] viewport = currentGridViewport();
        final int viewportWidth = viewport[0];
        final int viewportHeight = viewport[1];
        final TerminalSession session = mHost.getCurrentSession();
        final TerminalEmulator emulator = session != null ? session.getEmulator() : null;
        final GridRaster previousRaster = mGridRaster;

        final ViewportGrid grid = resolveOverviewGrid(emulator, viewportWidth, viewportHeight,
                textSizeDp, density, typeface);
        mOverviewGrid = grid;
        final boolean stretch = stretchGlyphGridEnabled();
        if (grid != null) {
            refreshSessionSizesToCurrentWindow(grid);
            applyCardMetrics(grid, stretch, textSizeDp, density, typeface);
        } else {
            clearCardMetrics();
        }
        // The raster is cached by its inputs, so a different instance means the glyph pitch
        // changed. The card may keep the same pixel size (for example when the width limits both
        // orientations), which would leave OverviewPreviewScheduler.markResizedDirty() with
        // nothing to mark; every preview still has to be repainted with the new pitch.
        if (mGridRaster != previousRaster) {
            markAllPreviewsDirty();
        }
    }

    /**
     * The content viewport knows the new window shape before the active terminal page has been
     * laid out. The active emulator remains a fallback for the first frames of a cold start,
     * when neither view has a size yet.
     */
    private ViewportGrid resolveOverviewGrid(TerminalEmulator emulator, int viewportWidth,
                                             int viewportHeight, int textSizeDp, float density,
                                             Typeface typeface) {
        if (viewportWidth > 0 && viewportHeight > 0) {
            return TerminalPreviewRenderer.viewportGridDp(
                    viewportWidth, viewportHeight, textSizeDp, density, typeface);
        }
        return emulator != null
                ? TerminalPreviewRenderer.emulatorGridDp(emulator, textSizeDp, density, typeface)
                : null;
    }

    private void applyCardMetrics(ViewportGrid grid, boolean stretch, int textSizeDp,
                                  float density, Typeface typeface) {
        if (stretch) {
            // Fill mode paints into the card rectangle and lets the grid derive that rectangle
            // from its own measured width and height. No fitted raster is needed, and a rotation
            // reflows the cards in the layout pass instead of waiting for this controller
            // callback to run again.
            mGridRaster = null;
            mViews.grid.setFillSlots(true);
            return;
        }
        mViews.grid.setFillSlots(false);
        final int[] slot = mViews.grid.getMaxCardSlotSize();
        mGridRaster = TerminalPreviewRenderer.fitGridRasterDp(grid.columns, grid.rows,
                slot[0], slot[1], textSizeDp, density, typeface);
        if (mGridRaster != null) {
            mViews.grid.setCardSize(mGridRaster.widthFor(grid.columns),
                    mGridRaster.heightFor(grid.rows));
        } else {
            // Degenerate metrics: fall back to the aspect path, which renders uniformly.
            mViews.grid.setCardSize(0, 0);
            mViews.grid.setCardAspect(grid.aspect());
        }
    }

    private void clearCardMetrics() {
        mGridRaster = null;
        mViews.grid.setFillSlots(false);
        mViews.grid.setCardSize(0, 0);
        mViews.grid.setCardAspect(0);
    }

    private void markAllPreviewsDirty() {
        for (SessionOverviewCardView.Card card : mCards) {
            card.render.previewDirty = true;
        }
    }

    /**
     * Publish the overview grid to every session whose emulator still differs from it.
     *
     * <p>A session several tabs away can keep the live grid from before the previous close, or
     * the compressed grid it had when the keyboard was last up. Its preview would then be painted
     * with the wrong columns/rows while the card is sized for the overview font. Publishing here
     * makes the thumbnail and the emulator agree from the first frame.</p>
     *
     * <p>{@link TerminalEmulator#hasSize} keeps this idempotent: a session already left on the
     * overview grid by the lazy close costs one comparison and no pty ioctl, so re-entering the
     * overview only rebuilds the terminals whose font actually changed. A session with no
     * emulator is skipped on purpose — resizing it would fork a shell just to draw a thumbnail.
     * Every caller of {@link #updateGridAspect()} schedules a full preview render, so no per-card
     * dirty marking is needed here.</p>
     *
     * <p>A running overview flight owns the terminal sizes. The selected session is switched
     * to the overview pitch exactly once, at the flight's midpoint, by
     * {@link #finishOpeningFontHandoff} or {@link #finishClosingFontHandoff}. Resizing every
     * other session from a viewport/geometry callback that happens to land inside the 300 ms
     * animation would rebuild all terminals on screen. Those sessions already received the
     * overview grid before the opening flight started and keep it through the close, and
     * {@link #finishTransition} publishes the final geometry once the opening flight has
     * landed.</p>
     */
    private void refreshSessionSizesToCurrentWindow(@NonNull ViewportGrid grid) {
        final TermuxService service = mHost.getTermuxService();
        if (service == null) {
            return;
        }
        // The flights resize only their selected session, and only at the midpoint. Everything
        // else stays on the size it had when the flight began, so a geometry pass cannot turn
        // the animation into a mass terminal rebuild.
        if (mTransition != null || mClosingTransition != null) {
            return;
        }
        // updateSize() fires session callbacks; iterate a snapshot in case one of them binds a
        // page and changes the live list while we are publishing.
        for (TermuxSession termuxSession : new ArrayList<>(service.getTermuxSessions())) {
            if (termuxSession == null) {
                continue;
            }
            final TerminalSession session = termuxSession.getTerminalSession();
            if (session == null) {
                continue;
            }
            // The opening flight keeps the live grid for its first half. Applying the overview
            // grid here would reflow the source before the frame has even started shrinking.
            if (session == mOpeningGridHandoffSession) {
                continue;
            }
            applyGridToSession(grid, session);
        }
    }






    private int scrollTopRow(@NonNull TerminalSession session) {
        final TerminalView active = mHost.getActiveTerminalView();
        if (active != null && active.getCurrentSession() == session) {
            return active.getTopRow();
        }
        return mHost.getTextInputState().getScrollTopRow(session);
    }

    private void releaseCards() {
        cancelAddTabFlight(false, false);
        cancelTerminalAddFlight(false, false);
        mTerminalAddGridHeld = false;
        mPendingRevealCard = null;
        onOpeningGridLost();
        if (mDragController != null) {
            mDragController.cancelForModelChange();
        }
        for (SessionOverviewCardView.Card card : mCards) {
            card.views.root.animate().cancel();
            card.render.appearing = false;
            card.render.previewGeneration++;
            mPreviewScheduler.cancelRetry(card);
            card.render.previewRetryRunnable = null;
            card.views.preview.setImageDrawable(null);
            OverviewPreviewScheduler.releaseBuffers(card);
        }
        mCards.clear();
        mPreviewScheduler.stopObservingAllSessions();
        if (mViews.grid != null) {
            mViews.grid.removeAllViews();
        }
    }

    /** A tab as it looked in the strip before the overview covered it. */
    /**
     * The flying copy of one strip tab. It moves, grows in length and fades out toward the card
     * size, is placed at its final card size and style while invisible, then moves, grows the
     * rest of the way and fades in. The pill width changes through layout, but the title is
     * pinned to its phase size and is never measured or re-truncated per frame.
     *
     * <p>The close cross is a child of the tab root, exactly as it is on the live tab. It moves
     * and fades with the pill instead of being a separate elevated sibling, so the pill's
     * translucent surface can never paint over it and the cross stays inside the pill's right
     * edge as the length changes.</p>
     *
     * <p>{@link #cardVisible} is captured from the overview viewport before the flight. A tab
     * whose card is off screen still flies to that card's real grid slot, but its thumbnail stays
     * put and the ghost travels alone.</p>
     */
    private static final class TabGhost {
        final SessionOverviewCardView.Card card;
        final View sourceTabView;
        final SessionOverviewTabGhostView view;
        final SessionOverviewTabTitleView title;
        final TabProgressDrawable background;
        final Rect sourceBounds;
        @NonNull
        final ImageView closeGhost;
        final float closeSourceAlpha;
        final boolean cardVisible;
        @Nullable
        Rect targetBounds;
        boolean targetApplied;
        boolean closeTargetApplied;
        TabGhost(SessionOverviewCardView.Card card, View sourceTabView,
                 SessionOverviewTabGhostView view, TabProgressDrawable background,
                 Rect sourceBounds, boolean cardVisible, float closeSourceAlpha) {
            this.card = card;
            this.sourceTabView = sourceTabView;
            this.view = view;
            this.title = view.title();
            this.background = background;
            this.sourceBounds = new Rect(sourceBounds);
            this.closeGhost = view.close();
            this.cardVisible = cardVisible;
            this.closeSourceAlpha = closeSourceAlpha;
        }
    }

    /**
     * The reverse of one opening tab flight. Every card tab owns one of these, including tabs
     * whose cards are outside the overview viewport. It moves, shrinks in length and fades out
     * toward the strip size, is placed at strip size and style while invisible, then moves,
     * shrinks the rest of the way and fades in. The pill width changes through layout, but the
     * title is pinned to its phase size and is never measured or re-truncated per frame.
     *
     * <p>{@link #cardVisible} is captured before the expansion. An off-screen card keeps its tab
     * ghost travelling alone from the card's real grid slot; only a visible thumbnail is carried
     * with the tab.</p>
     *
     * <p>When the target strip tab has a visible cross, the cross is a child of the tab root and
     * stays attached inside the pill's right edge in both phases, above the root's translucent
     * surface.</p>
     */
    private static final class ClosingTabGhost {
        final SessionOverviewCardView.Card card;
        final SessionOverviewTabGhostView view;
        final SessionOverviewTabTitleView title;
        final TabProgressDrawable background;
        final Rect startBounds;
        /** Resting tab rect in content coordinates, excluding the card's temporary translation. */
        final Rect anchorBounds;
        final float targetTextSize;
        final int targetTextColor;
        final int targetBackgroundColor;
        final int targetCornerRadius;
        final int targetPadStart;
        final int targetPadTop;
        final int targetPadEnd;
        final int targetPadBottom;
        final int targetPaintFlags;
        final View targetTabView;
        Rect targetBounds;
        @Nullable
        final ImageView closeGhost;
        @Nullable
        final View targetCloseView;
        @Nullable
        final Rect targetCloseBounds;
        final int targetCloseTint;
        final float targetCloseAlpha;
        /** True when the card thumbnail was inside the viewport before the expansion. */
        boolean cardVisible;
        boolean targetApplied;
        boolean closeTargetApplied;
        /** True once the real card pill has been covered by the laid-out ghost. */
        boolean cardChromeHidden;
        /** Visibility to put back on the strip tab after the flight. */
        int targetTabVisibility = View.VISIBLE;
        /** Alpha of the real card pill and cross before they were hidden for this ghost. */
        float tabBaseAlpha = 1f;
        float closeBaseAlpha = 1f;
        ClosingTabGhost(SessionOverviewCardView.Card card, SessionOverviewTabGhostView view,
                        TabProgressDrawable background, Rect startBounds, Rect anchorBounds,
                        float targetTextSize, int targetTextColor, int targetBackgroundColor,
                        int targetCornerRadius, int targetPadStart, int targetPadTop,
                        int targetPadEnd, int targetPadBottom, int targetPaintFlags,
                        View targetTabView, Rect targetBounds,
                        @Nullable ImageView closeGhost,
                        @Nullable View targetCloseView,
                        @Nullable Rect targetCloseBounds, int targetCloseTint,
                        float targetCloseAlpha) {
            this.card = card;
            this.view = view;
            this.title = view.title();
            this.background = background;
            this.startBounds = new Rect(startBounds);
            this.anchorBounds = new Rect(anchorBounds);
            this.targetTextSize = targetTextSize;
            this.targetTextColor = targetTextColor;
            this.targetBackgroundColor = targetBackgroundColor;
            this.targetCornerRadius = targetCornerRadius;
            this.targetPadStart = targetPadStart;
            this.targetPadTop = targetPadTop;
            this.targetPadEnd = targetPadEnd;
            this.targetPadBottom = targetPadBottom;
            this.targetPaintFlags = targetPaintFlags;
            this.targetTabView = targetTabView;
            this.targetBounds = new Rect(targetBounds);
            this.closeGhost = closeGhost;
            this.targetCloseView = targetCloseView;
            this.targetCloseBounds = targetCloseBounds != null
                    ? new Rect(targetCloseBounds) : null;
            this.targetCloseTint = targetCloseTint;
            this.targetCloseAlpha = targetCloseAlpha;
        }
    }

    /**
     * The target-phase ghost for the strip tab created by the add-button release. Unlike the
     * other returning tabs it has no card source: the slot is already reserved in the panel
     * copy and the ghost only materialises there during the last third of the flight.
     */
    private static final class ClosingNewTabGhost {
        final FrameLayout view;
        final TabProgressDrawable background;
        final View targetTabView;
        final int targetTabVisibility;

        ClosingNewTabGhost(@NonNull FrameLayout view,
                           @NonNull TabProgressDrawable background,
                           @NonNull View targetTabView,
                           int targetTabVisibility) {
            this.view = view;
            this.background = background;
            this.targetTabView = targetTabView;
            this.targetTabVisibility = targetTabVisibility;
        }
    }

    /**




     * Visual state captured from a hovered card at the instant a closing selection starts.
     * A hover animation can still be in flight on release, so geometry must be frozen together;
     * re-reading the live view would let the expansion start from a different scale. Opacity is
     * always full: hover selection does not dim the card, and the opening flight must not start
     * from a translucent preview.
     */
    private static final class LiftStart {
        final Rect previewRect;
        final float scale;
        final float alpha;
        final float liftZ;
        final int shadowColor;
        /** Non-null when the source is the overview "+" button, not a card. */
        @Nullable final OverviewTerminalAddFlightController.Source addButtonSource;

        LiftStart(@NonNull Rect previewRect, float scale, float alpha, float liftZ,
                  int shadowColor) {
            this(previewRect, scale, alpha, liftZ, shadowColor, null);
        }

        LiftStart(@NonNull Rect previewRect, float scale, float alpha, float liftZ,
                  int shadowColor, @Nullable OverviewTerminalAddFlightController.Source addButtonSource) {
            this.previewRect = previewRect;
            this.scale = scale;
            this.alpha = alpha;
            this.liftZ = liftZ;
            this.shadowColor = shadowColor;
            this.addButtonSource = addButtonSource;
        }
    }

    /** Everything owned by one closing expansion, released as a unit. */
    /** Shared card-chrome callbacks used by both add-flight controller hosts. */
    private abstract class CardChromeFlightHost {
        public boolean isShowing() {
            return mShowing;
        }

        public boolean isAtSessionLimit() {
            return SessionOverviewController.this.isAtSessionLimit();
        }

        @Nullable
        public ImageButton addButton() {
            return mViews.addButton;
        }

        @Nullable
        public FrameLayout overlay() {
            return mViews.overlay;
        }

        @NonNull
        public Context context() {
            return mHost.getContext();
        }

        @NonNull
        public Resources resources() {
            return mHost.getResources();
        }

        public boolean isCachedSchemeLight() {
            return mHost.isCachedSchemeLight();
        }

        public int floatingButtonFill() {
            return mHost.getFloatingButtonFill();
        }

        public int floatingButtonStroke() {
            return mHost.getFloatingButtonStroke();
        }

        @NonNull
        public List<SessionOverviewCardView.Card> cards() {
            return mCards;
        }

        public void finishCardAppearance(@NonNull SessionOverviewCardView.Card card) {
            SessionOverviewController.this.finishCardAppearance(card);
        }

        public void applyOverviewBackgroundAfterReveal() {
            SessionOverviewController.this.applyOverviewBackgroundAfterReveal();
        }

        public void scheduleAllPreviews() {
            mPreviewScheduler.scheduleAll();
        }

        public void showAddButton() {
            mAddButtonVisibility.show();
        }

        public void hideAddButton() {
            mAddButtonVisibility.setVisible(false);
        }

        public void cancelHideAddButton() {
            mAddButtonVisibility.cancelHide();
        }

        public void resetAddButton() {
            if (mViews.addButton != null) {
                OverviewAppearanceAnimation.reset(mViews.addButton);
            }
        }
    }

    private final class AddTabFlightHost extends CardChromeFlightHost
            implements OverviewAddTabFlightController.Host {
        @Nullable
        @Override
        public FrameLayout ghostLayer() {
            return mViews.ghostLayer;
        }

        @NonNull
        @Override
        public LayoutInflater inflater() {
            return mViews.inflater;
        }

        @Override
        public boolean isReturnMorphActive() {
            return mAddButtonMorph.isReturnMorphActive();
        }

        @Nullable
        @Override
        public TermuxService service() {
            return mHost.getTermuxService();
        }

        @Nullable
        @Override
        public TerminalSession currentSession() {
            return mHost.getCurrentSession();
        }

        @Override
        public void renderPreviewNow(@NonNull SessionOverviewCardView.Card card) {
            mPreviewScheduler.renderNow(card, previewTextSizeDp(), previewTypeface());
        }

        @Override
        public int previewTextSizeDp() {
            return SessionOverviewController.this.previewTextSizeDp();
        }

        @NonNull
        @Override
        public Typeface previewTypeface() {
            return SessionOverviewController.this.previewTypeface();
        }

        @NonNull
        @Override
        public OverviewCardTabMetrics cardTabMetrics() {
            return mCardTabMetrics;
        }

        @NonNull
        @Override
        public OverviewCardBinder cardBinder() {
            return mCardBinder;
        }

        @Override
        public int cardWidth() {
            return mCardWidth;
        }

        @Override
        public int cardHeight() {
            return mCardHeight;
        }

        @Override
        public int cardStrokeWidth() {
            return mCardStrokeWidth;
        }
    }

    private final class TerminalAddFlightHost extends CardChromeFlightHost
            implements OverviewTerminalAddFlightController.Host {
        @Override
        public boolean isAddButtonHoverTarget() {
            return mAddButtonHover.isTarget();
        }

        @Override
        public void resetAddButtonHover() {
            mAddButtonHover.reset();
        }

        @Nullable
        @Override
        public int[] contentOrigin(@NonNull int[] out) {
            return SessionOverviewController.this.contentOrigin(out);
        }

        @Nullable
        @Override
        public TermuxTerminalSessionActivityClient client() {
            return mHost.getTermuxTerminalSessionClient();
        }

        @Override
        public int sessionCount() {
            final TermuxService service = mHost.getTermuxService();
            return service != null ? service.getTermuxSessionsSize() : 0;
        }

        @Override
        public void releaseGridHold(boolean settle) {
            releaseTerminalAddGridHold(settle);
        }

        @Override
        public boolean isClosingTransitionActive() {
            return mClosingTransition != null;
        }
    }

    private static final class ClosingTransition {
        final SessionOverviewCardView.Card card;
        final TerminalSession session;
        /** Mapping captured when the flight started; a settings change must not split its ends. */
        final boolean stretchGlyphGrid;
        @Nullable TerminalFrameSource frame;
        /** Live-terminal grid applied when the expansion reaches the font hand-off. */
        @Nullable ViewportGrid terminalGrid;
        /** True after the frame has switched from the overview to the live terminal pitch. */
        boolean fontHandoffApplied;
        final Rect cardStartLocal;
        final Rect terminalTargetLocal;
        ImageView terminalGhost;
        /** Reused across frames so the flight does not allocate a provider per frame. */
        ViewOutlineProvider terminalOutline;
        /** Corner radius shared with {@link #terminalOutline}; updated in place. */
        float[] terminalOutlineRadius;
        /** Window surface blend from the overview backdrop back to the app background. */
        int backgroundStart;
        int backgroundEnd;
        boolean backgroundTransition;
        SessionOverviewTabStripGhostView tabPanelGhost;
        final List<ClosingTabGhost> tabGhosts = new ArrayList<>();
        @Nullable ClosingNewTabGhost newTabGhost;
        ValueAnimator animator;
        boolean started;
        /** True after the second half began and the status-bar progress hand-off was armed. */
        boolean progressRevealStarted;
        /** True once the overview completion-status hold has been released at the midpoint. */
        boolean statusHoldReleased;
        /** True when the expansion was selected from a lifted card. */
        boolean liftedStart;
        /** Transform/opacity frozen from that card; 1/0 for a normal tap. */
        float startAlpha = 1f;
        float startScale = 1f;
        float startLiftZ;
        /** Elevation hung on the ghost itself for the whole hover-handoff flight. */
        int startElevationPx;
        int shadowColor;
        /** Non-null when the expansion starts from the overview "+" button. */
        @Nullable OverviewTerminalAddFlightController.Source addButtonSource;
        float startCornerRadius;
        /** The exact source ghost installed at release; it lives in the overlay above the terminal. */
        @Nullable OverviewAddTabGhostView addButtonSourceGhost;
        /** True once the source shadow has been handed to the terminal ghost. */
        boolean addButtonSourceShadowHandedOff;
        /** True once the resting card outline has been replaced by the flying frame outline. */
        boolean outlineHandoffApplied;
        float tabBaseAlpha;
        float closeBaseAlpha;
        /** Flying copy of the target scrollbar thumb; slides back and fades in with the expansion. */
        @Nullable View scrollbarThumbGhost;
        int scrollbarThumbShiftPx;
        /** Flying copy of the target scroll-to-bottom button; follows the thumb's exit reverse. */
        @Nullable View scrollToBottomButtonGhost;
        float scrollToBottomButtonTargetAlpha = 1f;
        /** Flying copy of the target prompt marks; fades in during the second half. */
        @Nullable View scrollbarMarksGhost;
        ClosingTransition(SessionOverviewCardView.Card card, @Nullable TerminalFrameSource frame,
                         @NonNull Rect cardStartLocal, @NonNull Rect terminalTargetLocal,
                         boolean stretchGlyphGrid) {
            this.card = card;
            this.session = card.model.session;
            this.frame = frame;
            this.cardStartLocal = new Rect(cardStartLocal);
            this.terminalTargetLocal = new Rect(terminalTargetLocal);
            this.stretchGlyphGrid = stretchGlyphGrid;
        }
    }

    /** Everything owned by one opening flight, released as a unit. */
    private static final class Transition {
        @Nullable TerminalFrameSource frame;
        /** Mapping captured when the flight started; a settings change must not split its ends. */
        boolean stretchGlyphGrid;
        @Nullable TerminalSession session;
        Rect terminalSource;
        Rect terminalSourceLocal;
        ImageView terminalGhost;
        /** Reused across frames so the flight does not allocate a provider per frame. */
        ViewOutlineProvider terminalOutline;
        /** Corner radius shared with {@link #terminalOutline}; updated in place. */
        float[] terminalOutlineRadius;
        /** Window surface blend from the app background into the overview backdrop. */
        int backgroundStart;
        int backgroundEnd;
        boolean backgroundTransition;
        SessionOverviewTabStripGhostView tabPanelGhost;
        SessionOverviewCardView.Card activeCard;
        final List<OverviewTabGhostBuilder.SourceTab> tabSources = new ArrayList<>();
        final List<TabGhost> tabGhosts = new ArrayList<>();
        final List<View> hiddenTabs = new ArrayList<>();
        final List<SessionOverviewCardView.Card> hiddenPills = new ArrayList<>();
        ValueAnimator animator;
        /** Hard start fallback posted by show(); removed as soon as this flight is cleaned up. */
        Runnable startFallback;
        boolean started;
        /** True once the final overview viewport has selected the tab sources for the flight. */
        boolean tabFlightsInstalled;
        /** True after the terminal frame has switched to the overview glyph pitch. */
        boolean fontHandoffApplied;
        int startAttempts;
        /** Flying copy of the live scrollbar thumb; slides right and fades out with the opening. */
        @Nullable View scrollbarThumbGhost;
        int scrollbarThumbShiftPx;
        /** Thumb capsule captured with the terminal frame, in window coordinates. */
        @Nullable Rect scrollbarThumbSourceWindow;
        boolean scrollbarThumbDragging;
        /** Flying copy of the live scroll-to-bottom button; follows the thumb's exit. */
        @Nullable View scrollToBottomButtonGhost;
        @Nullable Rect scrollToBottomButtonSourceWindow;
        float scrollToBottomButtonSourceAlpha = 1f;
        /** Flying copy of the live prompt marks; fades out over the first half. */
        @Nullable View scrollbarMarksGhost;
        /** Mark-strip rectangle captured with the terminal frame, in window coordinates. */
        @Nullable Rect scrollbarMarksSourceWindow;
        private Transition() {}
    }

    /**
     * Owns the focus and IME hand-off around an overview opening and close.
     *
     * <p>The overview takes focus while it is open. On close the previous focus is restored and the
     * keyboard is shown again only if it was visible before the overview opened. The terminal focus
     * listener must be suppressed for that hand-off, otherwise it mistakes the programmatic focus
     * change for a user gesture.</p>
     */
    private static final class FocusController {

        interface Host {
            @Nullable
            View currentFocus();

            boolean computeImeVisibility();

            @Nullable
            View activeTerminalView();

            @Nullable
            Window window();

            @Nullable
            View overlay();

            @NonNull
            Context context();

            boolean isShowing();

            void setRestoringFocus(boolean restoring);
        }

        private final Host mHost;

        @Nullable
        private View mPreviousFocus;
        private boolean mHadIme;

        FocusController(@NonNull Host host) {
            mHost = host;
        }

        /** Remember the focus and IME state before the overview takes over. */
        void capture() {
            mPreviousFocus = mHost.currentFocus();
            mHadIme = mHost.computeImeVisibility();
        }

        boolean hadIme() {
            return mHadIme;
        }

        void clear() {
            mPreviousFocus = null;
            mHadIme = false;
        }

        void restorePreviousFocus() {
            final View target = (mPreviousFocus != null
                    && mPreviousFocus.isAttachedToWindow()
                    && mPreviousFocus.getVisibility() == View.VISIBLE)
                    ? mPreviousFocus
                    : mHost.activeTerminalView();
            final boolean showKeyboard = mHadIme;
            clear();

            if (target == null || !target.isAttachedToWindow()) {
                // Nothing to hand focus to. Do not leave the suppression latch set for a focus
                // request that can never be delivered.
                mHost.setRestoringFocus(false);
                return;
            }

            // The terminal focus listener hides the keyboard / closes a visible input panel on
            // focus changes. This hand-off is ours, not the user's: suppress that listener until
            // the focus event has been delivered, then restore normal behaviour.
            mHost.setRestoringFocus(true);
            target.requestFocus();
            target.post(() -> mHost.setRestoringFocus(false));

            if (showKeyboard) {
                target.post(() -> {
                    if (!mHost.isShowing() && target.isAttachedToWindow()) {
                        KeyboardUtils.showSoftKeyboard(mHost.context(), target);
                    }
                });
            }
        }

        /**
         * Clear the focus-restore latch on the next loop, using a view that is actually attached
         * so the callback is not silently dropped while the activity is stopping.
         */
        void clearRestoringFocusWhenPosted() {
            final View decor = mHost.window() != null
                    ? mHost.window().getDecorView() : null;
            final View token = (mHost.overlay() != null && mHost.overlay().isAttachedToWindow())
                    ? mHost.overlay() : (decor != null && decor.isAttachedToWindow() ? decor : null);
            if (token != null) {
                token.post(() -> mHost.setRestoringFocus(false));
            } else {
                mHost.setRestoringFocus(false);
            }
        }
    }

    /**
     * Owns the IME hand-off that delays an overview opening until the active terminal has its
     * full-size layout.
     *
     * <p>While the keyboard is up, an {@code adjustResize} window gives the terminal a shorter
     * view. The overview grid is sized for the window without the keyboard. Capturing the opening
     * frame at that point would animate a compressed terminal into a full-size card, and the live
     * terminal would then jump when the keyboard is gone. This object waits for the terminal's real
     * layout, keeps the callback state, and hands control back to the controller only when the
     * view is ready.</p>
     *
     * <p>The wait is event-driven: the terminal layout listener and the activity's IME callback
     * both call {@link #tryFinish()}. There is no timer and no arbitrary delay.</p>
     */
    private static final class ImeOpeningPreparation {

        interface Host {
            @Nullable
            TerminalView activeTerminalView();

            @NonNull
            int[] terminalContentViewportForOverview();

            boolean computeImeVisibility();

            void applyTerminalGrid(@NonNull TerminalView terminal);

            void onOpeningPreparationFinished();
        }

        private final Host mHost;

        private boolean mPending;
        private int mTargetWidth;
        private int mTargetHeight;
        @Nullable
        private TerminalView mTerminal;

        private final View.OnLayoutChangeListener mLayoutListener =
                (view, left, top, right, bottom,
                 oldLeft, oldTop, oldRight, oldBottom) -> tryFinish();

        ImeOpeningPreparation(@NonNull Host host) {
            mHost = host;
        }

        /**
         * Start waiting for the full terminal viewport.
         *
         * @return false when there is no attached terminal or no usable viewport; the caller
         *         should open the overview immediately instead
         */
        boolean begin() {
            final TerminalView terminal = mHost.activeTerminalView();
            final int[] target = mHost.terminalContentViewportForOverview();
            if (terminal == null || !terminal.isAttachedToWindow()
                    || target[0] <= 0 || target[1] <= 0) {
                return false;
            }

            mPending = true;
            mTargetWidth = target[0];
            mTargetHeight = target[1];
            mTerminal = terminal;
            terminal.addOnLayoutChangeListener(mLayoutListener);
            return true;
        }

        boolean isPending() {
            return mPending;
        }

        /** Activity callback for the IME hand-off while an opening is waiting. */
        void onImeVisibilityChanged(boolean imeVisible) {
            if (!imeVisible) {
                tryFinish();
            }
        }

        /**
         * Continue the opening as soon as the IME is gone and the active terminal has the full
         * viewport captured before the keyboard was dismissed.
         */
        void tryFinish() {
            if (!mPending) {
                return;
            }
            if (mHost.computeImeVisibility()) {
                return;
            }
            final TerminalView terminal = mTerminal;
            if (terminal == null || !terminal.isAttachedToWindow() || !terminal.isShown()
                    || terminal.getWidth() <= 0 || terminal.getHeight() <= 0) {
                return;
            }
            // On API 30+ the target includes the IME inset, so this is the exact full terminal.
            // On older APIs the target is the compressed pager rectangle; the view has already
            // grown past it when the frame detector reports the IME hidden, so "at least" is the
            // correct comparison for both cases.
            if (terminal.getWidth() < mTargetWidth - 1
                    || terminal.getHeight() < mTargetHeight - 1) {
                return;
            }

            // Make the active emulator match the view before the frame is drawn. This is
            // synchronous; the renderer reads the same emulator the view uses.
            mHost.applyTerminalGrid(terminal);

            mPending = false;
            releaseTerminal();
            mHost.onOpeningPreparationFinished();
        }

        /** Abort the wait without calling back into the controller's open path. */
        void cancel() {
            mPending = false;
            releaseTerminal();
            mTargetWidth = 0;
            mTargetHeight = 0;
        }

        private void releaseTerminal() {
            if (mTerminal != null) {
                mTerminal.removeOnLayoutChangeListener(mLayoutListener);
                mTerminal = null;
            }
        }
    }

    /**
     * Hover lift and hit-testing for the floating add button.
     *
     * <p>The lift mirrors a card: 1.05 scale, the same overview shadow and the 254/255 opacity,
     * over the same 160 ms. The animator starts from the current values so an interrupted reveal
     * or a quick reversal never snaps.</p>
     */
    private static final class AddButtonHoverController {

        interface Host {
            @Nullable
            ImageButton button();

            @NonNull
            Resources resources();

            boolean isSchemeLight();

            /** True when the button is a valid drop target right now. */
            boolean canHover();

            boolean isButtonHiding();

            boolean isSelectionArmed();

            void performHoverFeedback();
        }

        private final Host mHost;
        private final Rect mHitRect = new Rect();
        @Nullable
        private ValueAnimator mAnimator;
        private boolean mHovered;

        AddButtonHoverController(@NonNull Host host) {
            mHost = host;
        }

        boolean isTarget() {
            return mHost.canHover();
        }

        /** True when the finger is inside the add button's visible, clipped bounds. */
        boolean findAt(float windowX, float windowY) {
            final ImageButton button = mHost.button();
            if (button == null || !mHost.canHover()) {
                return false;
            }
            if (!button.getGlobalVisibleRect(mHitRect) || mHitRect.isEmpty()) {
                return false;
            }
            return windowX >= mHitRect.left && windowX < mHitRect.right
                    && windowY >= mHitRect.top && windowY < mHitRect.bottom;
        }

        boolean isHovered() {
            return mHovered;
        }

        /** Drop the hover flag without touching the button's current transform. */
        void clearHoveredFlag() {
            mHovered = false;
        }

        void setHovered(boolean hovered) {
            if (mHovered == hovered) {
                return;
            }
            mHovered = hovered;
            final ImageButton button = mHost.button();
            if (button == null) {
                return;
            }
            cancelAnimator();
            button.animate().cancel();

            final Resources res = mHost.resources();
            final float fromZ = button.getTranslationZ();
            final float fromScale = button.getScaleX();
            final float fromAlpha = button.getAlpha();
            final float targetZ = hovered
                    ? Math.max(0f, FloatingShadow.overviewCardElevationPx(res)
                            - button.getElevation())
                    : 0f;
            final float targetScale = hovered ? FloatingShadow.OVERVIEW_CARD_LIFT_SCALE : 1f;
            final float targetAlpha = hovered ? FloatingShadow.OVERVIEW_CARD_HOVER_ALPHA : 1f;
            final int hoverShadow = FloatingShadow.overviewCardShadowColor(
                    res, mHost.isSchemeLight());
            final int restShadow = FloatingShadow.color(
                    res, mHost.isSchemeLight(), R.fraction.floating_shadow_alpha);
            if (hovered) {
                FloatingShadow.setShadowColors(button, hoverShadow);
            }

            final ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
            mAnimator = animator;
            animator.setDuration(FloatingShadow.OVERVIEW_SHADOW_ANIM_MS);
            animator.setInterpolator(SessionOverviewMotion.DECELERATE);
            animator.addUpdateListener(animation -> {
                final float f = (float) animation.getAnimatedValue();
                button.setTranslationZ(fromZ + (targetZ - fromZ) * f);
                button.setScaleX(fromScale + (targetScale - fromScale) * f);
                button.setScaleY(fromScale + (targetScale - fromScale) * f);
                button.setAlpha(fromAlpha + (targetAlpha - fromAlpha) * f);
            });
            animator.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(Animator animation) {
                    if (mAnimator != animation) {
                        return;
                    }
                    mAnimator = null;
                    if (!mHovered) {
                        FloatingShadow.setShadowColors(button, restShadow);
                    }
                }
            });
            animator.start();
            if (hovered && mHost.isSelectionArmed()) {
                mHost.performHoverFeedback();
            }
        }

        /** Return the add button to its resting transform and shadow without touching visibility. */
        void reset() {
            cancelAnimator();
            mHovered = false;
            final ImageButton button = mHost.button();
            if (button == null || mHost.isButtonHiding()) {
                return;
            }
            button.setTranslationZ(0f);
            button.setScaleX(1f);
            button.setScaleY(1f);
            button.setAlpha(1f);
            FloatingShadow.setShadowColors(button, FloatingShadow.color(
                    mHost.resources(), mHost.isSchemeLight(),
                    R.fraction.floating_shadow_alpha));
        }

        private void cancelAnimator() {
            final ValueAnimator animator = mAnimator;
            mAnimator = null;
            SessionOverviewMotion.cancel(animator);
        }
    }

    /**
     * Visibility and shrink/fade lifecycle of the overview's add-session button.
     *
     * <p>The same motion is used when the session limit is reached and when the overview closes
     * without a pencil to return to. Structural callbacks and session-list updates both route
     * through {@link #updateForSessionLimit()} so the button always mirrors the service limit.</p>
     */
    private static final class AddButtonVisibilityController {

        interface Host {
            @Nullable
            ImageButton button();

            boolean isShowing();

            boolean isAtSessionLimit();

            /** True while the opening strip-plus ghost owns the destination and its pixels. */
            boolean isTabAddButtonMorphOpening();

            void cancelAddButtonMorph();

            void resetAddButtonHover();

            void stopAutoScroll();
        }

        private final Host mHost;
        @Nullable
        private ValueAnimator mAnimator;
        private boolean mHiding;
        private boolean mHideForOverview;

        AddButtonVisibilityController(@NonNull Host host) {
            mHost = host;
        }

        boolean isHiding() {
            return mHiding;
        }

        /**
         * Show or hide the button immediately. The activity wires its tap and swipe-up gestures
         * once; this only mirrors the overlay's visibility.
         */
        void setVisible(boolean visible) {
            final ImageButton button = mHost.button();
            if (button == null) {
                return;
            }
            if (!visible) {
                cancelHide();
            }
            final int wanted = visible ? View.VISIBLE : View.GONE;
            if (button.getVisibility() != wanted) {
                button.setVisibility(wanted);
            }
        }

        /** Drop a hide and put the button back at its full visual values. */
        void cancelHide() {
            final ValueAnimator animator = mAnimator;
            mAnimator = null;
            mHiding = false;
            mHideForOverview = false;
            SessionOverviewMotion.cancel(animator);
            final ImageButton button = mHost.button();
            if (button != null) {
                OverviewAppearanceAnimation.reset(button);
                button.setImageAlpha(255);
                button.setEnabled(true);
                // A hide that was cancelled while the strip ghost is still arriving must not
                // uncover the destination. The flight re-arms it every frame; keep that state here
                // too, because this method is the common reset path for all add-button animations.
                if (mHost.isTabAddButtonMorphOpening()) {
                    button.setVisibility(View.INVISIBLE);
                    button.setAlpha(0f);
                    button.setImageAlpha(0);
                }
            }
        }

        /**
         * Keep the add button's availability in sync with the session count.
         *
         * <p>Reaching the limit uses the same shrink-and-fade as a card's X button; dropping back
         * below it uses that animation's exact reverse.</p>
         */
        void updateForSessionLimit() {
            final ImageButton button = mHost.button();
            if (!mHost.isShowing() || button == null) {
                return;
            }
            if (mHost.isAtSessionLimit()) {
                // A session can appear from another path while the finger is over the button. Drop
                // the hover and stop the edge loop before the button shrinks away.
                mHost.resetAddButtonHover();
                mHost.stopAutoScroll();
                if (mHiding) {
                    return;
                }
                if (button.getVisibility() == View.VISIBLE) {
                    hide(false);
                } else {
                    setVisible(false);
                }
                return;
            }
            if (mHiding || button.getVisibility() != View.VISIBLE) {
                show();
            }
        }

        /**
         * Shrink the add button into itself and fade it out.
         *
         * @param forOverview true when the hide belongs to the overview close, so it must finish at
         *                    GONE even though {@code isShowing()} is still true during the exit.
         */
        void hide(boolean forOverview) {
            final ImageButton button = mHost.button();
            if (button == null) {
                return;
            }
            if (mHiding) {
                // A limit-driven hide may already be running. Mark it so it ends at GONE even if
                // the overview is still marked as showing while its exit animation plays.
                if (forOverview) {
                    mHideForOverview = true;
                }
                return;
            }
            if (button.getVisibility() != View.VISIBLE) {
                return;
            }
            mHost.cancelAddButtonMorph();
            if (button.getVisibility() != View.VISIBLE) {
                return;
            }
            button.animate().cancel();
            button.setEnabled(false);
            OverviewAppearanceAnimation.pivotToCenter(button);
            final ValueAnimator animator = OverviewAppearanceAnimation.hideAnimator(button);
            animator.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(Animator animation) {
                    if (mAnimator != animation) {
                        return;
                    }
                    final boolean keepHidden = mHideForOverview
                            || mHost.isAtSessionLimit() || !mHost.isShowing();
                    mAnimator = null;
                    mHiding = false;
                    mHideForOverview = false;
                    if (keepHidden) {
                        button.setVisibility(View.GONE);
                    } else {
                        // A tab closed while the button was fading out; bring it back instead of
                        // leaving a half-faded, untouchable plus on screen.
                        show();
                    }
                }
            });
            mAnimator = animator;
            mHiding = true;
            mHideForOverview = forOverview;
            animator.start();
        }

        /**
         * Grow the add button from the hide animation's endpoint. Used when a tab closes below the
         * limit and when the overview opens with no floating pencil to morph from.
         */
        void show() {
            final ImageButton button = mHost.button();
            if (button == null) {
                return;
            }
            // The landing strip-plus ghost owns the destination until finishTabAddButtonFlight()
            // hands the pixels over. A session-list callback must not reveal the real plus early.
            if (mHost.isTabAddButtonMorphOpening()) {
                return;
            }
            cancelHide();
            button.setVisibility(View.VISIBLE);
            button.setEnabled(true);
            button.animate().cancel();
            button.setImageAlpha(255);
            OverviewAppearanceAnimation.arm(button);
            showWhenLaidOut(button, 20);
        }

        private void showWhenLaidOut(@NonNull ImageButton button, int attemptsLeft) {
            if (mHost.button() != button || button.getVisibility() != View.VISIBLE
                    || mHiding) {
                return;
            }
            if (button.getWidth() > 0 && button.getHeight() > 0 && button.isLaidOut()) {
                OverviewAppearanceAnimation.pivotToCenter(button);
                OverviewAppearanceAnimation.animator(button).start();
            } else if (attemptsLeft > 0) {
                button.postOnAnimation(() -> showWhenLaidOut(button, attemptsLeft - 1));
            } else {
                OverviewAppearanceAnimation.reset(button);
            }
        }
    }

    /**
     * Scroll-position maths for the overview grid.
     *
     * <p>Reopening the overview starts from the position the user left last time. That position is
     * only a preference: the active card must stay fully visible, with its top clear of the
     * status-bar strip and its bottom clear of the viewport edge. This class chooses the scroll offset
     * closest to the remembered one that satisfies both conditions, without leaving the scroll range.
     * </p>
     *
     * <p>All values are pixels. {@code cardTop} and {@code cardBottom} are in the grid's own content
     * coordinates, so they include the grid's top padding.</p>
     */
    public static final class ScrollMath {

        private ScrollMath() {}

        /**
         * Pick the scroll offset for the active card.
         *
         * @param preferredScroll last remembered offset, or another position to stay near
         * @param viewportHeight  visible height of the scroll view
         * @param topInset        grid top padding that must stay above the card (status-bar strip)
         * @param maxScroll       maximum scroll offset of the grid
         * @param cardTop         active card's top in grid content coordinates
         * @param cardBottom      active card's bottom in grid content coordinates
         * @return a clamped scroll offset that keeps the card fully visible whenever the usable
         *         viewport is tall enough
         */
        public static int scrollForActiveCard(int preferredScroll, int viewportHeight, int topInset,
                                              int maxScroll, int cardTop, int cardBottom) {
            final int safeMax = Math.max(0, maxScroll);
            final int preferred = SessionOverviewTransitionMath.clamp(preferredScroll, 0, safeMax);
            if (viewportHeight <= 0 || cardBottom <= cardTop) {
                return preferred;
            }

            final int inset = SessionOverviewTransitionMath.clamp(topInset, 0, viewportHeight);
            // The card's bottom must not be below the viewport; its top must not be above the line
            // where the status-bar strip ends. The active card is fully visible exactly between these
            // two scroll offsets.
            final int lowest = cardBottom - viewportHeight;
            final int highest = cardTop - inset;

            if (lowest > highest) {
                // The card is taller than the usable viewport. Nothing can show it whole; keep its
                // top edge at the first usable line rather than cutting it off at both ends.
                return SessionOverviewTransitionMath.clamp(highest, 0, safeMax);
            }
            if (preferred < lowest) {
                return SessionOverviewTransitionMath.clamp(lowest, 0, safeMax);
            }
            if (preferred > highest) {
                return SessionOverviewTransitionMath.clamp(highest, 0, safeMax);
            }
            return preferred;
        }

        /**
         * Pick the scroll offset for a newly appended card.
         *
         * <p>When the card is below the viewport, {@link #scrollForActiveCard} stops as soon as its
         * bottom edge is flush with the viewport. The grid always keeps one gap below its last row,
         * so that stop leaves the gutter offscreen and the new card looks pinned to the edge. This
         * variant continues by {@code bottomGap} in the same downward direction, but never past the
         * content end. A card that is already fully visible, or one that has to be scrolled up to
         * clear the top inset, gets no extra travel.</p>
         *
         * @param bottomGap outer gutter below the last card, in pixels
         */
        public static int scrollForAppendedCard(int preferredScroll, int viewportHeight, int topInset,
                                                int maxScroll, int cardTop, int cardBottom,
                                                int bottomGap) {
            final int safeMax = Math.max(0, maxScroll);
            final int preferred = SessionOverviewTransitionMath.clamp(preferredScroll, 0, safeMax);
            final int target = scrollForActiveCard(preferred, viewportHeight, topInset, safeMax,
                    cardTop, cardBottom);
            if (target <= preferred) {
                return target;
            }
            return SessionOverviewTransitionMath.clamp(target + Math.max(0, bottomGap), 0, safeMax);
        }

        /**
         * How far the content must slide after a layout clamps the scroll to a shorter range.
         *
         * <p>Removing cards can make the grid shorter than the current scroll offset. The platform
         * clamps {@code scrollY} immediately; the difference between the old and the clamped position
         * is the distance the content has to travel to reach the new end smoothly. A layout that did
         * not move the position produces zero.</p>
         *
         * @param scrollBefore position before the layout pass
         * @param scrollAfter  position after the pass clamped it
         * @return non-negative settle distance in pixels
         */
        public static int shrinkSettleDistance(int scrollBefore, int scrollAfter) {
            return Math.max(0, scrollBefore - scrollAfter);
        }
    }

    /**
     * Drawable bridge between a {@link TerminalFrameSource} and the flying {@link TopCropImageView}.
     *
     * <p>The image view keeps owning the width-fill/top-crop transform. The drawable only paints the
     * source raster at its intrinsic size, so a source update becomes a normal image invalidation.</p>
     */
    private static final class LiveTerminalDrawable extends Drawable {

        @NonNull
        private final TerminalFrameSource mSource;
        private int mIntrinsicWidth;
        private int mIntrinsicHeight;
        private int mAlpha = 255;

        LiveTerminalDrawable(@NonNull TerminalFrameSource source) {
            mSource = source;
            mIntrinsicWidth = source.getFrontRenderWidth();
            mIntrinsicHeight = source.getFrontRenderHeight();
            source.setInvalidationCallback(this::onSourceChanged);
        }

        private void onSourceChanged() {
            final int width = mSource.getFrontRenderWidth();
            final int height = mSource.getFrontRenderHeight();
            if (width != mIntrinsicWidth || height != mIntrinsicHeight) {
                mIntrinsicWidth = width;
                mIntrinsicHeight = height;
                final Callback callback = getCallback();
                if (callback instanceof TopCropImageView) {
                    ((TopCropImageView) callback).refreshDrawableGeometry();
                }
            }
            invalidateSelf();
        }

        @Override
        public void draw(@NonNull Canvas canvas) {
            mSource.draw(canvas, mAlpha);
        }

        @Override
        public int getIntrinsicWidth() {
            return mIntrinsicWidth;
        }

        @Override
        public int getIntrinsicHeight() {
            return mIntrinsicHeight;
        }

        @Override
        public void setAlpha(int alpha) {
            final int clamped = Math.max(0, Math.min(255, alpha));
            if (mAlpha == clamped) {
                return;
            }
            mAlpha = clamped;
            invalidateSelf();
        }

        @Override
        public int getAlpha() {
            return mAlpha;
        }

        @Override
        public void setColorFilter(@Nullable ColorFilter colorFilter) {
            // The source is already painted with the terminal colours.
        }

        @Override
        public int getOpacity() {
            return mAlpha == 255 && mSource.isOpaque()
                    ? PixelFormat.OPAQUE : PixelFormat.TRANSLUCENT;
        }
    }

    /**
     * Clears the window decor under the flying terminal during an overview flight.
     *
     * <p>The activity paints the fading background colour on the decor view before any child is
     * drawn. This view is the first child of the overview ghost layer, so it clears the whole rounded
     * flight rect before the ghost is composited over it. The ghost view supplies the terminal
     * background itself at the live alpha; without the hole the same alpha would be stacked twice.
     * At a flight endpoint a tint is drawn back into the hole so the hand-off to the resting card has
     * no darkening step.</p>
     *
     * <p>The window must be translucent when this view is used. The caller only installs it while
     * the wallpaper feature is enabled; on an opaque window {@link PorterDuff.Mode#CLEAR} would show
     * black instead of the wallpaper.</p>
     */
    private static final class BackdropHoleView extends View {

        private final Paint mClearPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int mFillColor;
        private int mFillAlpha;
        /** Integer bounds used only for damage rectangles. */
        private final Rect mHole = new Rect();
        private final Rect mInvalidateRect = new Rect();
        /** Exact rounded outline of the flight. */
        private final RectF mHoleF = new RectF();
        private float mCornerRadius;
        private final Path mHolePath = new Path();

        BackdropHoleView(@NonNull Context context) {
            super(context);
            mClearPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.CLEAR));
            setWillNotDraw(false);
            setClickable(false);
            setFocusable(false);
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            // Drawing straight into the window surface is required: a hardware layer would clear
            // only the layer, leaving the decor background below it intact.
        }

        /** Update the cut-out shape and its endpoint tint in one pass. */
        void setContent(@Nullable Rect hole, float cornerRadius, int fillColor, int fillAlpha) {
            rememberDirtyRect();
            final boolean geometryChanged = updateHole(hole, cornerRadius);

            fillAlpha = Math.max(0, Math.min(255, fillAlpha));
            final boolean fillChanged = mFillColor != fillColor || mFillAlpha != fillAlpha;
            mFillColor = fillColor;
            mFillAlpha = fillAlpha;
            if (!geometryChanged && !fillChanged) {
                return;
            }

            if (geometryChanged) {
                rebuildHolePath();
            } else if (!mHole.isEmpty()) {
                invalidate(mHole);
            }
        }

        private void rememberDirtyRect() {
            if (mHole.isEmpty()) {
                mInvalidateRect.setEmpty();
            } else {
                mInvalidateRect.set(mHole);
            }
        }

        private boolean updateHole(@Nullable Rect hole, float cornerRadius) {
            if (hole == null || hole.isEmpty()) {
                final boolean changed = !mHole.isEmpty();
                mHole.setEmpty();
                mHoleF.setEmpty();
                mCornerRadius = 0f;
                return changed;
            }
            final float radius = Math.max(0f,
                    Math.min(cornerRadius, Math.min(hole.width(), hole.height()) / 2f));
            final boolean changed = mHole.left != hole.left
                    || mHole.top != hole.top
                    || mHole.right != hole.right
                    || mHole.bottom != hole.bottom
                    || mCornerRadius != radius;
            mHole.set(hole);
            mHoleF.set(hole.left, hole.top, hole.right, hole.bottom);
            mCornerRadius = radius;
            return changed;
        }

        private void rebuildHolePath() {
            // The outline is a pure function of the rect and radius. Rebuild it here, not on
            // every draw: most frames only change mFillAlpha.
            mHolePath.reset();
            if (!mHole.isEmpty() && mCornerRadius > 0f) {
                mHolePath.addRoundRect(mHoleF, mCornerRadius, mCornerRadius, Path.Direction.CW);
            }
            if (!mInvalidateRect.isEmpty()) {
                invalidate(mInvalidateRect);
            }
            if (!mHole.isEmpty()) {
                invalidate(mHole);
            }
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            if (mHole.isEmpty()) {
                return;
            }

            if (mCornerRadius <= 0f) {
                canvas.drawRect(mHoleF, mClearPaint);
            } else {
                canvas.drawPath(mHolePath, mClearPaint);
            }
            if (mFillAlpha > 0) {
                mFillPaint.setColor((mFillAlpha << 24) | (mFillColor & 0x00FFFFFF));
                if (mCornerRadius <= 0f) {
                    canvas.drawRect(mHoleF, mFillPaint);
                } else {
                    canvas.drawPath(mHolePath, mFillPaint);
                }
            }
        }
    }






}
