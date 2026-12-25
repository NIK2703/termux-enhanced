package com.termux.app.terminal.tabs;

import com.termux.app.TermuxAppConstants;

import android.animation.LayoutTransition;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;

import androidx.annotation.Nullable;
import androidx.viewpager2.widget.ViewPager2;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.TermuxService;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.terminal.TerminalSession;

import java.util.ArrayList;
import java.util.List;
import com.termux.app.terminal.shared.FloatingControlStyles;
import com.termux.app.terminal.shared.FloatingShadow;
import com.termux.app.terminal.pager.SessionPagerManager;
import com.termux.app.terminal.pager.ElasticHorizontalScrollView;
import com.termux.app.terminal.session.TermuxTerminalSessionActivityClient;
import com.termux.app.terminal.shared.TabStatusResolver;
import com.termux.app.terminal.shared.TabStripMetrics;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;

public class TermuxSessionTabsController {

    /**
     * Cross-package facade for strip operations that must stay package-private.
     *
     * <p>Keeping the methods on a nested type preserves the controller's public-method budget
     * while still letting the overview and the activity session client drive the strip.</p>
     */
    public final Ops ops;

    private final TermuxActivity mActivity;
    private final LinearLayout mTabsContainer;
    private final HorizontalScrollView mTabsScroll;

    private int mCurrentIndex = -1;
    private boolean mSwipeCommitted;
    private boolean mPagerOwnsVisuals;
    private boolean mAllowCloseHeirSelectionAnimation;


    /** Right-edge pin state for a newly added tab. */
    private boolean mPinned;
    private int mPinnedIndex = -1;
    private boolean mEndScrollActive;

    /** Whether scrolling the tab strip drives the session pager (live setting). */
    private boolean mTabStripScrollsPager;

    /** Couples strip scrolling to pager fake-drags when the preference is active. */
    private TabStripPagerCoupler mPagerCoupler;

    /**
     * Set the pin flag and mirror it to the scroll view, which applies the trailing-edge anchor
     * as part of the same layout pass that measures a width change. Keeping the two in sync here
     * prevents a late layout listener from pinning after the visual handoff has already been
     * captured.
     */
    private void setPinRightEdge(boolean pinned) {
        mPinned = pinned;
        setEndPinnedOnScroll(pinned);
    }

    private void setEndPinnedOnScroll(boolean pinned) {
        if (mTabsScroll instanceof ElasticHorizontalScrollView) {
            ((ElasticHorizontalScrollView) mTabsScroll).setEndPinned(pinned);
        }
    }

    /** Drop the add pin, its tab index and the end-scroll reservation. */
    private void clearPin() {
        mPinned = false;
        mPinnedIndex = -1;
        mEndScrollActive = false;
        setEndPinnedOnScroll(false);
    }

    /** Tracks the tab that a UI add expects to become current. */
    private boolean mAwaitingNewTab;
    private int mExpectedSelectionIndex = -1;
    private boolean mSelectionExpectationApplied;

    /** The next appended session will become the current tab. */
    void expectSelectedNewTab() {
        mAwaitingNewTab = true;
        mExpectedSelectionIndex = -1;
        mSelectionExpectationApplied = false;
    }

    /** The add was aborted before a session was appended. */
    void clearExpectedSelectedNewTab() {
        resetSelectionExpectation();
    }

    private void resetSelectionExpectation() {
        mAwaitingNewTab = false;
        mExpectedSelectionIndex = -1;
        mSelectionExpectationApplied = false;
    }

    private int resolveExpectedSelection(int previousCount, int newCount) {
        if (mAwaitingNewTab && newCount > previousCount) {
            mExpectedSelectionIndex = newCount - 1;
            mAwaitingNewTab = false;
        }
        if (mExpectedSelectionIndex >= newCount) {
            resetSelectionExpectation();
        }
        return mExpectedSelectionIndex;
    }

    private boolean selectionExpectationMatches(int index) {
        return mExpectedSelectionIndex == index;
    }

    /** Close lifecycle: run state, fades and the single completion path. */
    private final TabCloseTransaction mCloseTransaction;

    /** Time for the pager to settle before deciding whether the added tab became active. */
    private static final long PIN_RELEASE_CHECK_DELAY_MS = 300;

    /** Releases the pin when a background session was added but the user stayed on another tab. */
    private final Runnable mReleaseInactivePin = this::releasePinIfPinnedTabInactive;

    /**
     * False until the strip has been built at least once. The very first updateTabs() after a
     * cold start (Activity finished via BACK and reopened) must reveal the RESTORED active tab,
     * not pin the strip to the right end — so we distinguish "initial population" from a
     * user-initiated tab add (which legitimately scrolls to the end).
     */
    private boolean mBuilt = false;

    /**
     * Scheme and over-terminal palettes shared by every tab and the (+) button. Tabs created
     * later in updateTabs() are coloured from the same state, so a new tab cannot fall back to
     * the layout defaults after a scheme change.
     */
    private final TabStripPalette mPalette = new TabStripPalette();

    /** Whether the trailing placeholder page is currently present (for tab-strip blending). */
    private boolean mPlaceholderActive = false;

    /** Long-press lift -> horizontal drag-reorder state machine for the tab strip. */
    private final TabStripDragController mDragController;

    /** Single touch listener installed on every tab; delegates to {@link #mDragController}. */
    private final View.OnTouchListener mTabTouchListener;

    /** A title refresh arrived mid-drag; replay it once the gesture releases the strip. */
    private boolean mTitleRefreshDeferred;

    /**
     * Owns the overview closing freeze. While an opaque overview snapshot covers the strip,
     * the real tabs must not move or repaint: the snapshot and the flying tab ghosts are the
     * only visible copies, and a late title, colour or selection update would make them
     * disagree with the strip revealed at progress 1.
     *
     * <p>This is a mutation gate, not a delay. It does not wait for the opening width
     * animation; {@link #finishOpenAnimationsForOverview()} cancels that animation before the
     * freeze begins.</p>
     */
    private final TabStripOverviewBridge mOverviewBridge;
    /** True while applying selection under an opaque overview snapshot. */
    private boolean mSuppressSelectionAnimations;
    /** Selected tab whose completion status stays on screen until the closing midpoint. */
    private int mOverviewStatusHoldIndex = -1;
    /** Paints and animates tab backgrounds from the current scheme or overlay palette. */
    private final TabBackgroundRenderer mTabBackground;
    /** Lays out and animates each tab's title and close button. */
    private final TabTitleLayoutRenderer mTitleLayout;
    /** Inflates and repaints each tab view for its session. */
    private final TabStripRenderer mStripRenderer;
    /** Owns intermediate pager-swipe rendering and hand-back. */
    private final TabSwipeController mSwipeController;
    /** Pushes scheme/overlay palettes onto existing tabs and the (+) button. */
    private final Appearance mAppearance;
    /** Draws and retires the incoming close icon during a pager swipe. */
    private final TabSwipeGhosts mSwipeGhosts;
    /** Owns the width animators that expand a newly added tab. */
    private final TabOpenAnimation mOpenAnimation;
    /** Structural add/remove/populate of the tab row. */
    private final Reconciler mReconciler;
    /** Owns the row's LayoutTransition lifecycle. */
    private final StripLayoutTransition mLayoutTransition;
    /** Queues, animates and clamps horizontal strip scrolling. */
    private final TabStripScroller mScroller;

    /** Cached strip metrics and tab-height preference, resolved on demand. */
    private final TabStripMetrics mMetrics;

    /** Drop the cached strip metrics so the next resolve re-reads preference and resources. */
    private void invalidateDimens() {
        mMetrics.invalidate();
    }

    public TermuxSessionTabsController(TermuxActivity activity) {
        this.mActivity = activity;
        this.ops = new Ops();
        this.mTabsContainer = activity.findViewById(R.id.session_tabs);
        this.mTabsScroll = activity.findViewById(R.id.session_tabs_scroll);

        final android.content.SharedPreferences prefs = activity.getSharedPreferences(
                TermuxAppConstants.Preferences.FILE_NAME, android.content.Context.MODE_PRIVATE);
        mTabStripScrollsPager = prefs.getBoolean(
                TermuxAppConstants.Preferences.TAB_STRIP_SCROLLS_PAGER, false);
        mMetrics = new TabStripMetrics(new TabStripMetrics.Host() {
            @Override
            public android.content.res.Resources resources() {
                return mActivity.getResources();
            }

            @Override
            public android.content.SharedPreferences preferences() {
                return prefs;
            }

            @Override
            public boolean windowLandscape(@Nullable Configuration changedConfig) {
                return mActivity.isWindowLandscape(changedConfig);
            }
        });

        mCloseTransaction = new TabCloseTransaction(new TabCloseTransaction.Host() {
            @Override
            @Nullable
            public ViewGroup tabsContainer() {
                return mTabsContainer;
            }

            @Override
            public boolean isCenteredFitted() {
                return mTabsScroll instanceof ElasticHorizontalScrollView
                        && ((ElasticHorizontalScrollView) mTabsScroll).isCenteredFitted();
            }

            @Override
            public boolean isLtr() {
                return mTabsContainer != null
                        && mTabsContainer.getLayoutDirection() == View.LAYOUT_DIRECTION_LTR;
            }

            @Override
            @Nullable
            public View findTabForSession(@androidx.annotation.NonNull TerminalSession session) {
                return TermuxSessionTabsController.this.findTabForSession(session);
            }

            @Override
            public void cancelTabOpenAnimation(@Nullable View tabView) {
                mOpenAnimation.cancel(tabView);
            }

            @Override
            public void cancelPendingStripScroll() {
                mScroller.cancelPending();
            }

            @Override
            public void switchToHeirForClose(@androidx.annotation.NonNull TerminalSession session,
                                             boolean allowSelectionAnimation) {
                mAllowCloseHeirSelectionAnimation = allowSelectionAnimation;
                try {
                    TermuxSessionTabsController.this.switchToHeirForClose(session);
                } finally {
                    mAllowCloseHeirSelectionAnimation = false;
                }
            }

            @Override
            public void syncCloseGeometry() {
                TermuxSessionTabsController.this.syncCloseGeometry();
            }

            @Override
            public void resetClosedTabView(@androidx.annotation.NonNull View tabView) {
                TabStripRenderer.resetClosedView(tabView);
            }

            @Override
            public void snapCenterOnNextLayout() {
                if (mTabsScroll instanceof ElasticHorizontalScrollView) {
                    ((ElasticHorizontalScrollView) mTabsScroll).snapCenterOnNextLayout();
                }
            }

            @Override
            public void runAfterNextLayout(@androidx.annotation.NonNull Runnable action) {
                TermuxSessionTabsController.this.runAfterNextLayout(action);
            }

            @Override
            public void flushDeferredTitleRefresh() {
                TermuxSessionTabsController.this.flushDeferredTitleRefresh();
            }

            @Override
            public void beginCoupledClose(@androidx.annotation.NonNull View closingTab) {
                if (!(mTabsScroll instanceof ElasticHorizontalScrollView)) {
                    return;
                }
                final View activeTab = mCurrentIndex >= 0 ? getTabAt(mCurrentIndex) : null;
                ((ElasticHorizontalScrollView) mTabsScroll)
                        .beginCoupledClose(closingTab, activeTab);
            }

            @Override
            public void onCoupledCloseProgress(@androidx.annotation.NonNull View closingTab,
                                               float progress) {
                if (mTabsScroll instanceof ElasticHorizontalScrollView) {
                    ((ElasticHorizontalScrollView) mTabsScroll)
                            .setCoupledCloseProgress(closingTab, progress);
                }
            }
        });

        mOverviewBridge = new TabStripOverviewBridge(new TabStripOverviewBridge.Host() {
            @Override
            @Nullable
            public ViewGroup tabsContainer() {
                return mTabsContainer;
            }

            @Override
            public void finishOpenAnimationsForOverview() {
                TermuxSessionTabsController.this.finishOpenAnimationsForOverview();
            }

            @Override
            public void syncCloseGeometry() {
                TermuxSessionTabsController.this.syncCloseGeometry();
            }

            @Override
            public void setChangingTransitionEnabled(boolean enabled) {
                mLayoutTransition.setChangingEnabled(enabled);
            }

            @Override
            public void updateTabs(@androidx.annotation.NonNull List<TermuxSession> sessions) {
                TermuxSessionTabsController.this.updateTabs(sessions);
            }

            @Override
            public void setCurrentSession(int index) {
                TermuxSessionTabsController.this.setCurrentSession(index);
            }

            @Override
            public void updateAddButtonVisibility(int sessionCount) {
                TermuxSessionTabsController.this.updateAddButtonVisibility(sessionCount);
            }

            @Override
            public void reapplySchemeColorsToTabs() {
                TermuxSessionTabsController.this.applySchemeColorsToTabs(
                        mPalette.schemeTextColor(), mPalette.schemeBg(), mPalette.schemeBgActive());
            }

            @Override
            public void applyImmediateCentreScroll(int index, boolean retried) {
                mScroller.applyImmediateCentreScroll(index, retried);
            }

            @Override
            public void runAfterNextLayout(@androidx.annotation.NonNull Runnable action) {
                TermuxSessionTabsController.this.runAfterNextLayout(action);
            }

            @Override
            public void setSuppressSelectionAnimations(boolean suppress) {
                mSuppressSelectionAnimations = suppress;
            }

            @Override
            public boolean hasOpenAnimations() {
                return mOpenAnimation.running();
            }

            @Override
            public void requestTabsLayout() {
                if (mTabsContainer != null) {
                    mTabsContainer.requestLayout();
                }
            }
        });

        mScroller = new TabStripScroller(new TabStripScroller.Host() {
            @Override
            public boolean ready() {
                return isStripReady();
            }

            @Override
            public boolean addPinActive() {
                return mEndScrollActive || mPinned;
            }

            @Override
            public boolean pinActive() {
                return mPinned;
            }

            @Override
            public boolean pageSwitchInProgress() {
                return mActivity.isTerminalPageSwitchInProgress();
            }

            @Override
            public ViewGroup tabsContainer() {
                return mTabsContainer;
            }

            @Override
            public HorizontalScrollView tabsScroll() {
                return mTabsScroll;
            }

            @Override
            public boolean layoutLive() {
                return isTabLayoutLive();
            }

            @Override
            public void runWhenLayoutLive(Runnable action, Runnable onTimeout) {
                TermuxSessionTabsController.this.runWhenTabLayoutLive(action, onTimeout);
            }

            @Override
            public int currentSessionIndex() {
                return mCurrentIndex;
            }
        });

        mTabBackground = new TabBackgroundRenderer(new TabBackgroundRenderer.Host() {
            @Override
            public float effectiveCornerRadiusPx() {
                mMetrics.ensureDimens();
                return TabStripMetrics.effectiveTabCornerRadius(mMetrics.cornerRadiusPx(), mMetrics.tabHeightPx());
            }

            @Override
            public int schemeBg() {
                return mPalette.schemeBg();
            }

            @Override
            public int schemeBgActive() {
                return mPalette.schemeBgActive();
            }

            @Override
            public boolean isOverlayAppearance() {
                return mPalette.overlay();
            }

            @Override
            public int overlayFill() {
                return mPalette.overlayFill();
            }

            @Override
            public int overlayActiveFill() {
                return mPalette.overlayActiveFill();
            }

            @Override
            public int overlayStrokeWidthPx() {
                return mPalette.overlayStrokePx();
            }

            @Override
            public int overlayStrokeColor() {
                return mPalette.overlayStroke();
            }

            @Override
            public int overlayElevationPx() {
                return mPalette.overlayElevationPx();
            }

            @Override
            public int overlayShadowColor() {
                return mPalette.overlayShadowColor();
            }

            @Override
            public int statusInsetPx() {
                mMetrics.ensureDimens();
                return mMetrics.statusInsetPx();
            }

            @Override
            public int statusRadiusPx() {
                mMetrics.ensureDimens();
                return mMetrics.statusRadiusPx();
            }

            @Override
            public int finishedStatusInsetPx() {
                mMetrics.ensureDimens();
                return mMetrics.finishedStatusInsetPx();
            }

            @Override
            public int finishedStatusRadiusPx() {
                mMetrics.ensureDimens();
                return mMetrics.finishedStatusRadiusPx();
            }
        });

        mAppearance = new Appearance(new Appearance.Host() {
            @Override
            public ViewGroup tabsContainer() {
                return mTabsContainer;
            }

            @Override
            public int tabCount() {
                return TermuxSessionTabsController.this.getTabCount();
            }

            @Override
            public View tabAt(int index) {
                return TermuxSessionTabsController.this.getTabAt(index);
            }

            @Override
            public TabBackgroundRenderer background() {
                return mTabBackground;
            }

            @Override
            public boolean overviewFrozen() {
                return mOverviewBridge.isFrozen();
            }

            @Override
            public void deferSchemeColors() {
                mOverviewBridge.deferSchemeColors();
            }

            @Override
            public void setCenterContentWhenFits(boolean overlay) {
                if (mTabsScroll instanceof ElasticHorizontalScrollView) {
                    ((ElasticHorizontalScrollView) mTabsScroll).setCenterContentWhenFits(overlay);
                }
            }
        }, mPalette);

        mSwipeGhosts = new TabSwipeGhosts(new TabSwipeGhosts.Host() {
            @Override
            public android.content.res.Resources resources() {
                return mActivity.getResources();
            }

            @Override
            public int closeWidthPx() {
                return mMetrics.closeWidthPx();
            }

            @Override
            public int padEndPx() {
                return mMetrics.padEndPx();
            }

            @Override
            public int tabHeightPx() {
                return mMetrics.tabHeightPx();
            }

            @Override
            public int tabCount() {
                return TermuxSessionTabsController.this.getTabCount();
            }

            @Override
            public View tabAt(int index) {
                return TermuxSessionTabsController.this.getTabAt(index);
            }
        });

        mTitleLayout = new TabTitleLayoutRenderer(new TabTitleLayoutRenderer.Host() {
            @Override
            public void ensureDimens() {
                mMetrics.ensureDimens();
            }

            @Override
            public int titleMaxWidthPx() {
                return mMetrics.titleMaxWidthPx();
            }

            @Override
            public int closeGapPx() {
                return mMetrics.closeGapPx();
            }

            @Override
            public int closeWidthPx() {
                return mMetrics.closeWidthPx();
            }

            @Override
            public int padStartPx() {
                return mMetrics.padStartPx();
            }

            @Override
            public int padEndPx() {
                return mMetrics.padEndPx();
            }

            @Override
            public boolean canAnimateLayout() {
                return !mOverviewBridge.isFrozen() && !mSuppressSelectionAnimations;
            }

            @Override
            public boolean isTabOpenAnimating(View tabView) {
                return TabOpenAnimation.isAnimating(tabView);
            }
        });

        mOpenAnimation = new TabOpenAnimation(new TabOpenAnimation.Host() {
            @Override
            public ViewGroup tabsContainer() {
                return mTabsContainer;
            }

            @Override
            public void ensureDimens() {
                mMetrics.ensureDimens();
            }

            @Override
            public int padStartPx() {
                return mMetrics.padStartPx();
            }

            @Override
            public int padEndPx() {
                return mMetrics.padEndPx();
            }

            @Override
            public int closeGapPx() {
                return mMetrics.closeGapPx();
            }

            @Override
            public int closeWidthPx() {
                return mMetrics.closeWidthPx();
            }

            @Override
            public int tabHeightPx() {
                return mMetrics.tabHeightPx();
            }

            @Override
            public TabTitleLayoutRenderer titleLayout() {
                return mTitleLayout;
            }

            @Override
            public void syncCloseGeometry() {
                TermuxSessionTabsController.this.syncCloseGeometry();
            }

            @Override
            public void onOpenAnimationEnded(boolean allFinished) {
                TermuxSessionTabsController.this.onOpenAnimationEnded(allFinished);
            }

            @Override
            public void schedulePinRelease() {
                if (mTabsContainer == null) {
                    return;
                }
                mTabsContainer.removeCallbacks(mReleaseInactivePin);
                mTabsContainer.postDelayed(mReleaseInactivePin, PIN_RELEASE_CHECK_DELAY_MS);
            }

            @Override
            public void onOpenAnimationProgress(float fraction) {
                if (mTabsScroll instanceof ElasticHorizontalScrollView) {
                    ((ElasticHorizontalScrollView) mTabsScroll).setEndPinProgress(fraction);
                }
            }
        });

        mStripRenderer = new TabStripRenderer(new TabStripRenderer.Host() {
            @Override
            public TermuxActivity activity() {
                return mActivity;
            }

            @Override
            public ViewGroup tabsContainer() {
                return mTabsContainer;
            }

            @Override
            public View.OnTouchListener tabTouchListener() {
                return mTabTouchListener;
            }

            @Override
            public void ensureDimens() {
                mMetrics.ensureDimens();
            }

            @Override
            public int tabHeightPx() {
                return mMetrics.tabHeightPx();
            }

            @Override
            public int statusInsetPx() {
                return mMetrics.statusInsetPx();
            }

            @Override
            public int statusRadiusPx() {
                return mMetrics.statusRadiusPx();
            }

            @Override
            public int finishedStatusInsetPx() {
                return mMetrics.finishedStatusInsetPx();
            }

            @Override
            public int finishedStatusRadiusPx() {
                return mMetrics.finishedStatusRadiusPx();
            }

            @Override
            public boolean singleLineMode() {
                return mMetrics.singleLineMode();
            }

            @Override
            public boolean schemeApplied() {
                return mPalette.schemeApplied();
            }

            @Override
            public int schemeTextColor() {
                return mPalette.schemeTextColor();
            }

            @Override
            public boolean canAnimateSelection(boolean eligible) {
                return TermuxSessionTabsController.this.canAnimateSelection(eligible);
            }

            @Override
            public boolean isPagerMoving() {
                return TermuxSessionTabsController.this.isPagerMoving();
            }

            @Override
            public boolean isTerminalPageSwitchInProgress() {
                return mActivity.isTerminalPageSwitchInProgress();
            }

            @Override
            public boolean tabStripCouplingActive() {
                return TermuxSessionTabsController.this.isTabStripCouplingActive();
            }

            @Override
            public void prepareCoupledTabTap() {
                TermuxSessionTabsController.this.prepareCoupledTabTap();
            }

            @Override
            public boolean pagerOwnsVisuals() {
                return mPagerOwnsVisuals;
            }

            @Override
            public boolean allowCloseHeirSelectionAnimation() {
                return mAllowCloseHeirSelectionAnimation;
            }

            @Override
            public void closeSession(TerminalSession session) {
                cancelStripPagerDrive();
                mCloseTransaction.close(session);
            }

            @Override
            public void applyAddButtonSchemeBackground() {
                mAppearance.applyAddButtonSchemeBackground();
            }
        }, mTitleLayout, mTabBackground);
        mSwipeController = new TabSwipeController(mTabsContainer, mSwipeGhosts,
                mScroller, mTabBackground, mTitleLayout, new TabSwipeController.Host() {
                    @Override
                    public boolean overviewFrozen() {
                        return mOverviewBridge.isFrozen();
                    }

                    @Override
                    public boolean stripReady() {
                        return isStripReady();
                    }

                    @Override
                    public boolean schemeApplied() {
                        return mPalette.schemeApplied();
                    }

                    @Override
                    public boolean pinActive() {
                        return mEndScrollActive || mPinned;
                    }

                    @Override
                    public boolean placeholderActive() {
                        return mPlaceholderActive;
                    }

                    @Override
                    public boolean stripDrivesPager() {
                        return mPagerCoupler != null && mPagerCoupler.isStripDriving();
                    }

                    @Override
                    public void applySelection(int index) {
                        applyTabSelectionState(index);
                    }

                    @Override
                    public void beginSwipe() {
                        mSwipeCommitted = false;
                        mPagerOwnsVisuals = true;
                    }

                    @Override
                    public void setPagerOwnsVisuals(boolean owns) {
                        mPagerOwnsVisuals = owns;
                    }

                    @Override
                    public boolean isSwipeCommitted() {
                        return mSwipeCommitted;
                    }

                    @Override
                    public void setCurrentIndex(int index) {
                        mCurrentIndex = index;
                    }
                });
        mReconciler = new Reconciler(mTabsContainer, mStripRenderer, mOpenAnimation);

        // CHANGING keeps the remaining tabs gliding when one is removed. It is disabled while a
        // new tab's width is driven manually, otherwise both animations write the same bounds.
        // APPEARING/CHANGE_APPEARING stay off because they animate the new tab's width from 0 and
        // make the scrollable width unstable; startTabOpenAnimation owns that motion.
        mLayoutTransition = new StripLayoutTransition(mTabsContainer, new StripLayoutTransition.Host() {
            @Override
            public boolean frozen() {
                return mOverviewBridge.isFrozen();
            }

            @Override
            public boolean geometryAnimationRunning() {
                return TermuxSessionTabsController.this.isGeometryAnimationRunning();
            }
        });

        // The right-edge pin is applied by ElasticHorizontalScrollView.onLayout, in the same pass
        // that measures a width change. A second layout listener here would pin after the
        // fitted/overflow handoff had already been captured and would move the row again.

        // A strip touch takes over before the pager reports DRAGGING.
        if (mTabsScroll instanceof ElasticHorizontalScrollView) {
            ElasticHorizontalScrollView scroll = (ElasticHorizontalScrollView) mTabsScroll;
            scroll.setOnUserInteractionListener(() -> setEndScrollReserved(false));
            // Centre a short strip immediately; applyOverlayAppearance() keeps this in sync
            // when the preference changes.
            scroll.setCenterContentWhenFits(activity.isTabPanelOverTerminal());
        }

        mDragController = new TabStripDragController(mTabsContainer, mTabsScroll,
                new TabStripDragController.Host() {
                    @Override
                    public int getTabCount() {
                        return TermuxSessionTabsController.this.getTabCount();
                    }

                    @Override
                    @Nullable
                    public View getTabAt(int index) {
                        return TermuxSessionTabsController.this.getTabAt(index);
                    }

                    @Override
                    public boolean canStartDrag(@Nullable View tab) {
                        if (tab == null || tab.getParent() != mTabsContainer) {
                            return false;
                        }
                        // An open or close owns the row's width and child translations. One tab
                        // cannot be reordered, but long-press rename still must work.
                        if (TermuxSessionTabsController.this.isGeometryAnimationRunning()) {
                            return false;
                        }
                        if (mActivity.isTerminalPageSwitchInProgress()) {
                            return false;
                        }
                        if (Boolean.TRUE.equals(tab.getTag(R.id.session_tab_closing_tag))) {
                            return false;
                        }
                        Object sessionTag = tab.getTag(R.id.session_tab_session_tag);
                        if (!(sessionTag instanceof TerminalSession)) {
                            return false;
                        }
                        TermuxService service = mActivity.getTermuxService();
                        return service != null
                                && service.getIndexOfSession((TerminalSession) sessionTag) >= 0;
                    }

                    @Override
                    public boolean isTabStripAtBottom() {
                        return mActivity.isTabPanelAtBottom();
                    }

                    @Override
                    public void onDragStarted() {
                        cancelStripPagerDrive();
                        clearPin();
                        mScroller.cancelPending();
                        mTabsContainer.removeCallbacks(mReleaseInactivePin);
                        SessionPagerManager pager = mActivity.getSessionPagerManager();
                        if (pager != null) {
                            pager.prepareTabReorder();
                        }
                    }

                    @Override
                    public void onDragEnded() {
                        SessionPagerManager pager = mActivity.getSessionPagerManager();
                        if (pager != null) {
                            pager.finishTabReorder();
                        }
                        // Runs before the controller clears its state, so post the title diff.
                        if (mTitleRefreshDeferred) {
                            mTabsContainer.post(TermuxSessionTabsController.this::flushDeferredTitleRefresh);
                        }
                        // The drag auto-scroll can leave the active tab off-screen. After the
                        // release, settle the strip back onto the active tab.
                        if (mCurrentIndex >= 0) {
                            mScroller.requestCentreScroll(mCurrentIndex);
                        }
                    }

                    @Override
                    public void onRenameTab(@Nullable View tab) {
                        if (tab == null) {
                            return;
                        }
                        Object sessionTag = tab.getTag(R.id.session_tab_session_tag);
                        if (sessionTag instanceof TerminalSession) {
                            mActivity.getTermuxTerminalSessionClient()
                                    .renameSession((TerminalSession) sessionTag);
                        }
                    }

                    @Override
                    public void onTabReordered(int fromIndex, int toIndex) {
                        TermuxService service = mActivity.getTermuxService();
                        SessionPagerManager pager = mActivity.getSessionPagerManager();
                        if (pager != null) {
                            pager.moveSession(fromIndex, toIndex);
                        }
                        if (service != null) {
                            updateTabs(service.getTermuxSessions());
                        }
                        mActivity.saveSessionSnapshot();
                    }
                });
        mTabTouchListener = (v, event) -> mDragController.onTouch(v, event);

        mPagerCoupler = new TabStripPagerCoupler(new TabStripPagerCoupler.Host() {
            @Override
            public boolean stripReady() {
                return isStripReady();
            }

            @Override
            public boolean layoutLive() {
                return isTabLayoutLive();
            }

            @Override
            public boolean overviewFrozen() {
                return mOverviewBridge.isFrozen();
            }

            @Override
            public boolean tabDragActive() {
                return mDragController != null && mDragController.isActive();
            }

            @Override
            public boolean geometryAnimationRunning() {
                return isGeometryAnimationRunning();
            }

            @Override
            public boolean pinActive() {
                return mEndScrollActive || mPinned;
            }

            @Override
            public boolean canStartStripDrive() {
                ViewPager2 pager = mActivity.getTerminalPager();
                return pager != null
                        && pager.getAdapter() != null
                        && pager.getScrollState() != ViewPager2.SCROLL_STATE_DRAGGING
                        && pager.getCurrentItem() < getTabCount();
            }

            @Override
            public boolean shouldHapticOnTabStripScroll() {
                TermuxAppSharedPreferences prefs = mActivity.getPreferences();
                return prefs == null || prefs.isTerminalHapticTabStripScrollEnabled();
            }

            @Override
            @Nullable
            public ViewPager2 pager() {
                return mActivity.getTerminalPager();
            }

            @Override
            @Nullable
            public HorizontalScrollView tabsScroll() {
                return mTabsScroll;
            }

            @Override
            public boolean stripFlingActive() {
                return isStripFlingActive();
            }

            @Override
            public void stopStripFling() {
                if (mTabsScroll instanceof ElasticHorizontalScrollView) {
                    ((ElasticHorizontalScrollView) mTabsScroll).stopTabStripFling();
                }
            }

            @Override
            public int tabCount() {
                return getTabCount();
            }

            @Override
            @Nullable
            public View tabAt(int index) {
                return getTabAt(index);
            }

            @Override
            public void beginPagerStripDrive() {
                SessionPagerManager pager = mActivity.getSessionPagerManager();
                if (pager != null) {
                    pager.beginStripDrive();
                }
            }

            @Override
            public void finishPagerStripDrive() {
                SessionPagerManager pager = mActivity.getSessionPagerManager();
                if (pager != null) {
                    pager.finishStripDrive();
                }
            }

            @Override
            public void resyncStripToPager() {
                if (mOverviewBridge.isFrozen() || mTabsContainer == null) {
                    return;
                }
                ViewPager2 pager = mActivity.getTerminalPager();
                if (pager == null || pager.getScrollState() != ViewPager2.SCROLL_STATE_IDLE) {
                    return;
                }
                final int index = pager.getCurrentItem();
                if (index >= 0 && index < getTabCount()) {
                    mScroller.applyImmediateCentreScroll(index);
                }
            }

            @Override
            public void setPagerOverscroll(float stripDisplacementPx, float stripMaxPullPx) {
                SessionPagerManager pager = mActivity.getSessionPagerManager();
                if (pager != null) {
                    pager.setTabStripOverscroll(stripDisplacementPx, stripMaxPullPx);
                }
            }

            @Override
            public void clearPagerOverscroll() {
                SessionPagerManager pager = mActivity.getSessionPagerManager();
                if (pager != null) {
                    pager.clearTabStripOverscroll();
                }
            }

            @Override
            public void setStripOverscroll(float pagerDisplacementPx, float pagerMaxPullPx) {
                if (mTabsScroll instanceof ElasticHorizontalScrollView) {
                    ((ElasticHorizontalScrollView) mTabsScroll)
                            .setPagerOverscroll(pagerDisplacementPx, pagerMaxPullPx);
                }
            }

            @Override
            public void clearStripOverscroll() {
                if (mTabsScroll instanceof ElasticHorizontalScrollView) {
                    ((ElasticHorizontalScrollView) mTabsScroll).clearPagerOverscroll();
                }
            }
        });
        final boolean coupled = isTabStripCouplingActive();
        mPagerCoupler.setEnabled(coupled);
        if (mTabsScroll instanceof ElasticHorizontalScrollView) {
            ElasticHorizontalScrollView scroll = (ElasticHorizontalScrollView) mTabsScroll;
            scroll.setOnTabStripScrollChangedListener(() -> {
                if (mPagerCoupler != null) {
                    mPagerCoupler.onStripScrollChanged();
                }
            });
            scroll.setOnTabStripFlingEndListener(() -> {
                if (mPagerCoupler != null) {
                    mPagerCoupler.onStripFlingEnd();
                }
            });
            scroll.setOnTabStripOverscrollListener(
                    (translationPx, maxPullPx) -> {
                        if (mPagerCoupler != null) {
                            mPagerCoupler.onStripOverscrollChanged(translationPx, maxPullPx);
                        }
                    });
            scroll.setOnTabStripGestureListener(
                    new ElasticHorizontalScrollView.OnTabStripGestureListener() {
                        @Override
                        public void onBegin() {
                            if (mPagerCoupler != null) {
                                mPagerCoupler.onStripTouchStart();
                            }
                        }

                        @Override
                        public void onEnd(boolean canceled) {
                            if (mPagerCoupler != null) {
                                mPagerCoupler.onStripTouchEnd(canceled);
                            }
                        }
                    });
            if (scroll.isTabStripCoupled() != coupled) {
                scroll.setTabStripCoupled(coupled);
            }
        }
        SessionPagerManager pager = mActivity.getSessionPagerManager();
        if (pager != null) {
            pager.setOnPagerOverscrollListener((translationPx, maxPullPx) -> {
                if (mPagerCoupler != null && mPagerCoupler.isEnabled()) {
                    mPagerCoupler.onPagerOverscrollChanged(translationPx, maxPullPx);
                }
            });
        }
    }

    private boolean isTabStripCouplingActive() {
        return mTabStripScrollsPager
                && mTabsContainer != null
                && mTabsScroll instanceof ElasticHorizontalScrollView
                && mTabsContainer.getLayoutDirection() == View.LAYOUT_DIRECTION_LTR;
    }

    private boolean isStripFlingActive() {
        return mTabsScroll instanceof ElasticHorizontalScrollView
                && ((ElasticHorizontalScrollView) mTabsScroll).isTabStripFlingActive();
    }

    public void cancelStripPagerDrive() {
        if (mPagerCoupler != null) {
            mPagerCoupler.cancelDrive();
        }
    }

    /**
     * Prepare a coupled-mode tab tap: abort any running strip fling/fake drag and snap the
     * strip marker back to the pager's current page, so the tap's animated scroll starts from
     * the current tab instead of an interrupted fling position.
     */
    private void prepareCoupledTabTap() {
        cancelStripPagerDrive();
        final ViewPager2 pager = mActivity.getTerminalPager();
        if (!isTabStripCouplingActive() || pager == null
                || pager.getScrollState() != ViewPager2.SCROLL_STATE_IDLE
                || mOverviewBridge.isFrozen() || mCurrentIndex < 0) {
            return;
        }
        mScroller.cancelPending();
        mScroller.applyImmediateCentreScroll(pager.getCurrentItem());
    }

    private int getTabCount() {
        return mReconciler.sessionCount();
    }

    /** True when both strip views exist (every scroll path early-returns on this). */
    private boolean isStripReady() {
        return mTabsContainer != null && mTabsScroll != null;
    }

    /** Index of {@code currentSession} in {@code sessions}, or -1 when absent. */
    private static int indexOfCurrentSession(List<TermuxSession> sessions,
                                             TerminalSession currentSession) {
        for (int i = 0; i < sessions.size(); i++) {
            TermuxSession s = sessions.get(i);
            if (s != null && s.getTerminalSession() == currentSession) {
                return i;
            }
        }
        return -1;
    }

    /** Abort a tab drag on lifecycle pause or a settings change. */
    public void cancelDrag() {
        mDragController.cancel();
    }

    @Nullable
    private View getTabAt(int index) {
        return mReconciler.tabAt(index);
    }

    /** Re-read and live-apply the "scroll strip drives pager" preference. */
    public void applyTabStripPagerCouplingSetting() {
        final android.content.SharedPreferences prefs = mActivity.getSharedPreferences(
                TermuxAppConstants.Preferences.FILE_NAME,
                android.content.Context.MODE_PRIVATE);
        final boolean enabled = prefs.getBoolean(
                TermuxAppConstants.Preferences.TAB_STRIP_SCROLLS_PAGER, false);
        mTabStripScrollsPager = enabled;
        applyTabStripCouplingMode();
    }

    /** Switch virtual-padding mode and re-centre the active tab after the preference changes. */
    private void applyTabStripCouplingMode() {
        if (mPagerCoupler == null) {
            return;
        }
        final boolean active = isTabStripCouplingActive();
        if (mPagerCoupler.isEnabled() == active) {
            return;
        }
        mPagerCoupler.setEnabled(active);
        mScroller.cancelPending();
        if (mTabsScroll instanceof ElasticHorizontalScrollView) {
            ((ElasticHorizontalScrollView) mTabsScroll).setTabStripCoupled(active);
        }
        if (mCurrentIndex >= 0) {
            runAfterNextLayout(() -> {
                if (mPagerCoupler != null && mPagerCoupler.isEnabled() == active
                        && !mOverviewBridge.isFrozen()) {
                    mScroller.applyImmediateCentreScroll(mCurrentIndex);
                }
            });
        }
    }

    /** Re-apply height, max-lines, side padding and title layout to existing tabs. */
    void applyTabHeightMode() {
        applyTabHeightMode(null);
    }

    /**
     * @param changedConfig the configuration being applied on a rotation, or {@code null} to read
     *                      the activity's own configuration.
     */
    public void applyTabHeightMode(@Nullable Configuration changedConfig) {
        if (mTabsContainer == null) {
            return;
        }
        cancelStripPagerDrive();
        // A geometry change under a drag would invalidate the slots the finger is using.
        mDragController.cancel();
        // The tab-height preference or the orientation just changed — the cached metrics are stale.
        invalidateDimens();
        mMetrics.ensureDimens(changedConfig);
        mStripRenderer.applyHeightMode(mMetrics.tabHeightPx(), mMetrics.singleLineMode());
        if (isTabStripCouplingActive() && mCurrentIndex >= 0) {
            // Title/tab widths (and on rotation the viewport) may have changed the geometry the
            // coupled marker is measured against; re-centre the active tab once layout lands.
            runAfterNextLayout(() -> {
                if (!isTabStripCouplingActive() || mOverviewBridge.isFrozen()
                        || mEndScrollActive || mPinned || mCurrentIndex < 0) {
                    return;
                }
                if (mTabsScroll instanceof ElasticHorizontalScrollView
                        && (((ElasticHorizontalScrollView) mTabsScroll).isStripUserTouching()
                            || isStripFlingActive())) {
                    return;
                }
                mScroller.applyImmediateCentreScroll(mCurrentIndex);
            });
        }
    }

    void updateTabs(List<TermuxSession> sessions) {
        updateTabs(sessions, null);
    }

    /**
     * Reconcile the strip with the session list, optionally forcing the session that must be
     * active after a removal.
     *
     * <p>The session list shrinks before the pager is re-anchored. During that window the
     * pager's numeric active index still belongs to the old list and may resolve to the tab
     * after the real heir. Callers that already know the landing session pass it here so the
     * strip selects by identity, not by a stale index.</p>
     */
    public void updateTabs(List<TermuxSession> sessions,
                           @Nullable TerminalSession preferredActiveSession) {
        if (mTabsContainer == null) {
            return;
        }
        if (mOverviewBridge.isFrozen()) {
            // Keep the last model for one reconciliation after the overlay is gone. The strip
            // itself is already in the final state the closing snapshot captured.
            mOverviewBridge.deferSessions(sessions);
            return;
        }

        final int sessionCount = mReconciler.sessionCount();
        final int newCount = sessions.size();

        // Defer cosmetic updates for the same session order. A structural change aborts the drag;
        // the pager sync that follows owns re-enabling it.
        if (mDragController.isActive()) {
            if (mReconciler.tabsMatchSessions(sessions)) {
                return;
            }
            mDragController.cancelForModelChange();
        }
        mTitleRefreshDeferred = false;

        final int currentSessionIndex = resolveCurrentSessionIndex(sessions, preferredActiveSession);

        final int expectedSelectedTabIndex =
                resolveExpectedSelection(sessionCount, newCount);
        // The UI add path appends the session before the pager selects it. Lay the new tab out
        // as the current one right away so it opens once, to the width that includes the close
        // button, instead of expanding to the inactive width and then animating again.
        final int selectedIndexForLayout = expectedSelectedTabIndex >= 0
                ? expectedSelectedTabIndex : currentSessionIndex;

        // Restored tabs appear at full width; later adds expand from 0.
        final List<View> openingTabs = applyStructuralChange(sessions, sessionCount, newCount,
                selectedIndexForLayout);

        // Update titles, colors and selection state on ALL tabs in-place.
        // This covers the equal-count case (no structural change) and also syncs the
        // newly-added tabs above. No removeAllViews(), so the HorizontalScrollView keeps
        // its current scrollX. Skips the add button (last child).
        mReconciler.populateAllTabs(sessions, selectedIndexForLayout);

        // Cold start centres the restored tab. A user add pins the right edge instead, so the
        // open animation below keeps the (+) button on-screen.
        mCurrentIndex = selectedIndexForLayout;
        applySelectionScroll(selectedIndexForLayout, sessionCount, newCount);

        // Start after populateAllTabs() so the target width uses the final title.
        mReconciler.startOpeningAnimations(openingTabs);

        // Hide the (+) add-tab button once the terminal session limit is reached,
        // and restore it whenever a slot frees up (a tab is closed).
        updateAddButtonVisibility(sessions.size());
        dismissSelectedCompletionStatus();
    }

    private void applySelectionScroll(int selectedIndexForLayout, int sessionCount, int newCount) {
        if (!mBuilt) {
            // Geometry is only valid after layout; the scroller measures after a delay.
            mScroller.requestCentreScroll(selectedIndexForLayout);
            mBuilt = true;
            return;
        }
        if (newCount > sessionCount) {
            // Both add paths (button and right-swipe) land here.
            scrollStripToEnd();
            return;
        }
        // Title-only updates must not recentre; while pinned, even the minimal clamp would
        // pull the strip off the right edge.
        if (selectedIndexForLayout >= 0 && !mEndScrollActive && !mPinned) {
            mScroller.clampActiveTabVisibleWhenLive();
        }
    }

    private int resolveCurrentSessionIndex(List<TermuxSession> sessions,
                                           @Nullable TerminalSession preferredActiveSession) {
        final int preferredIndex = indexOfCurrentSession(sessions, preferredActiveSession);
        if (preferredIndex >= 0) {
            return preferredIndex;
        }
        // No explicit landing target, or it is no longer live: keep the normal resolution.
        return indexOfCurrentSession(sessions, mActivity.getCurrentSession());
    }

    @Nullable
    private List<View> applyStructuralChange(List<TermuxSession> sessions, int sessionCount,
                                             int newCount, int selectedIndexForLayout) {
        if (newCount != sessionCount) {
            cancelStripPagerDrive();
        }
        if (newCount > sessionCount) {
            return addOpeningTabs(sessions, sessionCount, newCount, selectedIndexForLayout);
        }
        if (newCount < sessionCount) {
            mReconciler.removeTabs(newCount, sessionCount);
            // A close invalidates the pin left by an earlier add.
            clearPin();
            resetSelectionExpectation();
        }
        return null;
    }

    @Nullable
    private List<View> addOpeningTabs(List<TermuxSession> sessions, int sessionCount,
                                      int newCount, int selectedIndexForLayout) {
        // Restored tabs appear at full width; later adds expand from 0.
        final boolean animateOpen = mBuilt;
        if (animateOpen) {
            // Pin before the first width change so the new tab pushes the others left
            // instead of pushing the (+) button off-screen. Re-arm the pin for every add so a
            // repeated add without an intervening strip touch starts its own coupled
            // interpolation instead of inheriting the previous add's finished pin.
            mTabsContainer.removeCallbacks(mReleaseInactivePin);
            if (mPinned) {
                setPinRightEdge(false);
            }
            setPinRightEdge(true);
            mPinnedIndex = newCount - 1;
        }
        return mReconciler.addTabs(sessions, sessionCount, newCount,
                selectedIndexForLayout, animateOpen);
    }

    /**
     * Cosmetic-only refresh for high-frequency title updates (OSC spinners/progress): re-applies
     * labels/colours of the EXISTING tabs via the populateTabView diff. Never structural: if the
     * session and view counts disagree (concurrent add/remove during the close animation), it
     * returns and lets {@link #updateTabs} reconcile — structurally touching a mid-collapse tab
     * would re-add it. Does NOT scroll: only the scroller clamp keeps the active tab revealed,
     * and the pager/session snapshot are untouched.
     */
    void refreshTabAppearance(List<TermuxSession> sessions) {
        if (mTabsContainer == null) {
            return;
        }
        if (mOverviewBridge.isFrozen()) {
            mOverviewBridge.deferSessions(sessions);
            return;
        }
        // A title change can resize a tab; defer it until the drag releases the strip.
        if (mDragController.isActive()) {
            mTitleRefreshDeferred = true;
            return;
        }
        if (sessions.size() != getTabCount()) {
            return;
        }
        mTitleRefreshDeferred = false;
        TerminalSession currentSession = mActivity.getCurrentSession();
        int currentSessionIndex = indexOfCurrentSession(sessions, currentSession);
        final int expectedIndex = mExpectedSelectionIndex;
        if (expectedIndex >= 0 && expectedIndex < sessions.size()) {
            currentSessionIndex = expectedIndex;
        }
        if (currentSessionIndex >= 0) {
            mCurrentIndex = currentSessionIndex;
        }
        mReconciler.populateAllTabs(sessions, currentSessionIndex);
        mScroller.clampActiveTabVisibleWhenLive();
        dismissSelectedCompletionStatus();
    }

    /**
     * Repaint one tab's background for a new OSC 9;4 state without touching its title or geometry.
     * Called for the session that emitted progress, including background sessions and sessions
     * whose tab is currently off-screen.
     */
    void refreshSessionProgress(@androidx.annotation.NonNull TerminalSession session) {
        final View tabView = mReconciler.findTabForSession(session);
        if (tabView != null) {
            mStripRenderer.applyProgress(tabView, session);
        }
    }

    /**
     * Repaint one tab's leading status ink without touching its title or geometry. This resolves
     * OSC 7501 before OSC 133, so either protocol's update can change the same slot. Called for
     * the reporting session, including background sessions.
     */
    void refreshSessionStatus(@androidx.annotation.NonNull TerminalSession session) {
        final View tabView = mReconciler.findTabForSession(session);
        if (tabView == null) {
            return;
        }
        mStripRenderer.applySessionStatus(tabView, session);
        if (mCurrentIndex >= 0 && session == getSelectedSession()) {
            // A completion reported while this tab is already selected is dismissed at once.
            dismissSelectedCompletionStatus();
        }
    }

    /**
     * Fade done/error/blocked/idle status reports for the selected tab to transparent over the
     * switch animation, then dismiss them. Working state is left intact; switching away never
     * dismisses anything.
     */
    private void dismissSelectedCompletionStatus() {
        if (mTabsContainer == null || mCurrentIndex < 0
                || mOverviewStatusHoldIndex == mCurrentIndex) {
            return;
        }
        final TerminalSession selected = getSelectedSession();
        if (!TabStatusResolver.hasDismissibleStatus(selected)) {
            return;
        }
        mStripRenderer.fadeOutCompletionStatusAt(mCurrentIndex);
    }

    /** Replay a title refresh that arrived while a drag owned the strip. */
    private void flushDeferredTitleRefresh() {
        if (!mTitleRefreshDeferred || mDragController.isActive()) {
            return;
        }
        mTitleRefreshDeferred = false;
        TermuxService service = mActivity.getTermuxService();
        if (service != null) {
            refreshTabAppearance(service.getTermuxSessions());
        }
    }

    /** True when the strip's measured and laid-out geometry agree and no row transition is live. */
    private boolean isTabLayoutLive() {
        if (mLayoutTransition.isRunning()) {
            return false;
        }
        if (!(mTabsScroll instanceof ElasticHorizontalScrollView)) {
            return true;
        }
        return ((ElasticHorizontalScrollView) mTabsScroll).isLayoutLive();
    }

    /**
     * Run {@code action} on the first frame whose tab geometry is live.
     *
     * <p>A CHANGING transition suppresses the tab container's real layout while it animates its
     * children's bounds. The ScrollView's measured width is already the new one, so any scroll or
     * clamp computed in that window uses a mix of new and old geometry. Waiting for the pre-draw
     * of a live layout avoids both the stale write and the "skip it forever" problem. The waiter
     * is one-shot and expires after the reflow window; {@code onTimeout} lets a caller clear its
     * own pending marker when no live frame arrives.</p>
     */
    private void runWhenTabLayoutLive(@androidx.annotation.NonNull Runnable action,
                                      @Nullable Runnable onTimeout) {
        if (mTabsContainer == null || isTabLayoutLive()) {
            action.run();
            return;
        }
        final ViewTreeObserver observer = mTabsContainer.getViewTreeObserver();
        if (!observer.isAlive()) {
            action.run();
            return;
        }
        final boolean[] ran = {false};
        final ViewTreeObserver.OnPreDrawListener listener =
                new ViewTreeObserver.OnPreDrawListener() {
                    @Override
                    public boolean onPreDraw() {
                        if (ran[0]) {
                            return true;
                        }
                        if (!isTabLayoutLive()) {
                            return true;
                        }
                        ran[0] = true;
                        if (observer.isAlive()) {
                            observer.removeOnPreDrawListener(this);
                        }
                        action.run();
                        return true;
                    }
                };
        observer.addOnPreDrawListener(listener);
        mTabsContainer.postDelayed(() -> {
            if (ran[0]) {
                return;
            }
            ran[0] = true;
            if (observer.isAlive()) {
                observer.removeOnPreDrawListener(listener);
            }
            if (onTimeout != null) {
                onTimeout.run();
            }
        }, TermuxAppConstants.TabStrip.REFLOW_DURATION_MS + 100L);
    }

    /**
     * Show or hide the trailing (+) add-tab button based on the number of open sessions.
     * Once {@link TermuxAppConstants#MAX_SESSIONS} is reached there is
     * nothing left to add, so the button is hidden; it reappears as soon as a slot frees up.
     */
    void updateAddButtonVisibility(int sessionCount) {
        if (mTabsContainer == null) {
            return;
        }
        if (mOverviewBridge.isFrozen()) {
            mOverviewBridge.deferAddButton(sessionCount);
            return;
        }
        View addBtn = mTabsContainer.findViewById(R.id.new_session_tab_button);
        if (addBtn == null) {
            return;
        }
        // GONE releases the button's width and margin. If it hides while pinned, the layout
        // listener re-anchors scrollX on the next pass.
        addBtn.setVisibility(sessionCount >= TermuxAppConstants.MAX_SESSIONS
                ? View.GONE : View.VISIBLE);
    }

    /**
     * The last open animation reached its final width. A selection that already landed stays
     * guarded only until this point, so a late stale pager callback cannot undo it.
     */
    private void onOpenAnimationEnded(boolean allFinished) {
        if (allFinished && mSelectionExpectationApplied) {
            resetSelectionExpectation();
        }
        syncCloseGeometry();
    }

    /**
     * Single owner of CHANGING and centring policy for open and close width owners.
     *
     * <p>Width-driven owners (an open tab or a width-collapsing close) always win and need a
     * live, CHANGING-free row. A fitted close otherwise owns only the type bit, so an already
     * running heir selection can finish. When no close remains, normal CHANGING comes back.</p>
     */
    private void syncCloseGeometry() {
        if (mTabsContainer == null) {
            updateCenterTracking();
            return;
        }
        final boolean widthOwner = mOpenAnimation.running()
                || mCloseTransaction.hasWidthClose();
        final TabClosePolicy.ChangingAction action = TabClosePolicy.changingAction(
                mOverviewBridge.isFrozen(), widthOwner, mCloseTransaction.hasFittedClose());
        switch (action) {
            case DISABLE_REPLACE:
                mLayoutTransition.setChangingEnabled(false);
                break;
            case DISABLE_TYPE_ONLY:
                mLayoutTransition.disableChangingTypeOnly();
                break;
            case ENABLE:
                mLayoutTransition.setChangingEnabled(true);
                break;
            default: break;
        }
        updateCenterTracking();
    }

    /** Keep the scroll view's centring flag in step with the current width owner. */
    private void updateCenterTracking() {
        if (mTabsScroll instanceof ElasticHorizontalScrollView) {
            ((ElasticHorizontalScrollView) mTabsScroll)
                    .setCenterTracksContentWidth(isManualWidthAnimationRunning());
        }
    }

    /** True while any open or close owns the row's width/geometry. */
    private boolean isGeometryAnimationRunning() {
        return mOpenAnimation.running() || mCloseTransaction.isClosing();
    }

    /** True while a caller is writing a tab width every frame. */
    private boolean isManualWidthAnimationRunning() {
        return mOpenAnimation.running() || mCloseTransaction.hasWidthClose();
    }

    /**
     * Drops the pin when a tab was added in the background (KEEP_CURRENT_SESSION) and the user
     * stayed on another tab. Foreground adds keep it because the pager selects the new tab.
     */
    private void releasePinIfPinnedTabInactive() {
        if (!mPinned || mOpenAnimation.running()
                || mPinnedIndex < 0 || mCurrentIndex == mPinnedIndex) {
            return;
        }
        // The pager may still be settling towards the new tab.
        if (mActivity.isTerminalPageSwitchInProgress()) {
            return;
        }
        clearPin();
        mScroller.clampActiveTabVisibleWhenLive();
    }

    /**
     * Single gate for selection content animations (title shift and close fade). An open or
     * close owns the row's geometry, so a selection that lands inside that window must not run
     * a second animation. The close-heir switch ignores only the close that triggered it, because
     * that close still owns the row when the switch starts. A second close or an open animation
     * still suppresses the heir animation.
     *
     * @param eligible caller-specific preconditions (fresh tab, line-count change, closing tag)
     */
    private boolean canAnimateSelection(boolean eligible) {
        if (!eligible) {
            return false;
        }
        if (mAllowCloseHeirSelectionAnimation) {
            // The close that triggered this switch owns the row and is already in the transaction.
            // Ignore that one owner, but not a second close or a tab still opening: those would
            // fight the heir's title shift with another width animation.
            return !mOverviewBridge.isFrozen()
                    && !mSuppressSelectionAnimations
                    && !mOpenAnimation.running()
                    && mCloseTransaction.size() == 1;
        }
        return TabClosePolicy.selectionAnimationAllowed(
                mOverviewBridge.isFrozen(),
                mSuppressSelectionAnimations,
                isGeometryAnimationRunning());
    }

    /**
     * Land an active close on the same session and through the same code path as a tab tap.
     * Called as soon as the close run is registered so the heir's tint, close icon and title
     * shift start with the click. The guard makes the later completion call a no-op when this
     * first switch succeeded; the post-removal sync then only reconciles the numeric page index.
     */
    private void switchToHeirForClose(@androidx.annotation.NonNull TerminalSession session) {
        if (mOverviewBridge.isFrozen()) {
            return;
        }
        TermuxService service = mActivity.getTermuxService();
        if (service == null) {
            return;
        }
        final int closingIndex = service.getIndexOfSession(session);
        if (closingIndex < 0) {
            return;
        }
        if (mActivity.getCurrentSession() != session) {
            return;
        }
        TerminalSession heir = TermuxTerminalSessionActivityClient.pickHeir(service, session);
        if (heir == null) {
            return;
        }

        if (selectionExpectationMatches(closingIndex)) {
            resetSelectionExpectation();
        }

        TermuxTerminalSessionActivityClient client = mActivity.getTermuxTerminalSessionClient();
        if (client != null) {
            // animate=false gives the same immediate pager landing and tab selection as a tap,
            // but scrollTabStrip=false leaves strip positioning to the close transaction.
            client.setCurrentSession(heir, false, false, false, false);
        }
    }

    /**
     * Pins the strip's right edge for a newly added tab. ElasticHorizontalScrollView keeps
     * scrollX at maxScroll in the same layout pass that measures the growing tab, so the (+)
     * button never leaves the viewport.
     */
    void scrollStripToEnd() {
        if (mOverviewBridge.isFrozen()) {
            return;
        }
        if (!isStripReady()) {
            return;
        }
        cancelStripPagerDrive();
        // A late title callback must not re-pin after the user took over.
        if (!mEndScrollActive && !mPinned) {
            return;
        }
        mEndScrollActive = true;
        setPinRightEdge(true);
        // A queued or running centre scroll would fight the pin.
        mScroller.cancelPending();
        mScroller.pinToEnd();
    }

    /**
     * Put the strip at the tab's centred position immediately, with no settle animation.
     *
     * <p>Used when the all-sessions overview hands a session over: the overview keeps its opaque
     * overlay up while the terminal expands, so the strip can be moved underneath it. Starting the
     * normal delayed centre animation afterwards would make the strip visibly finish the move
     * only after the terminal had already expanded.</p>
     */
    private void scrollToTabIndexImmediately(int index) {
        if (mOverviewBridge.isFrozen()) {
            return;
        }
        if (!isStripReady()) {
            return;
        }
        clearPin();
        mScroller.cancelPending();
        mScroller.applyImmediateCentreScroll(index);
    }

    /**
     * Finish the hidden width animation of a just-added tab at its stable width and drop the
     * add pin before the overview closing snapshot is taken.
     *
     * <p>The strip is fully covered by the overview, so the 150 ms reveal has nothing to show.
     * Waiting for it would delay the closing; cancelling it leaves the next layout pass with the
     * final width. This is not a timed wait: the caller still waits only for that layout.</p>
     */
    void finishOpenAnimationsForOverview() {
        if (mTabsContainer == null) {
            return;
        }
        cancelStripPagerDrive();
        mTabsContainer.removeCallbacks(mReleaseInactivePin);
        clearPin();
        mScroller.cancelPending();
        mOpenAnimation.finishAll(mTabsContainer);
        updateCenterTracking();
    }

    /** Freeze the strip while the overview closing snapshot owns it. */
    void beginOverviewClosingFreeze() {
        cancelStripPagerDrive();
        mOverviewBridge.beginClosingFreeze();
    }

    /** Replay updates deferred while the strip was frozen. */
    void endOverviewClosingFreeze() {
        mOverviewBridge.endClosingFreeze();
    }

    /** Land the overview's target selection before the strip is revealed. */
    void prepareSelectionForOverview(int index,
                                            @androidx.annotation.NonNull Runnable done) {
        TerminalSession target = mReconciler.sessionAt(index);
        mOverviewStatusHoldIndex = mTabsContainer != null
                && TabStatusResolver.hasDismissibleStatus(target) ? index : -1;
        mOverviewBridge.prepareSelection(index, done);
    }

    /**
     * Release the overview completion-status hold. False keeps the records for a cancelled
     * flight; true starts the normal dismissal at the closing midpoint.
     */
    void releaseOverviewStatusHold(boolean dismiss) {
        if (mOverviewStatusHoldIndex < 0) {
            return;
        }
        final int index = mOverviewStatusHoldIndex;
        mOverviewStatusHoldIndex = -1;
        if (dismiss && mTabsContainer != null && mCurrentIndex == index) {
            dismissSelectedCompletionStatus();
        }
    }

    /** Restore a highlight while the overview still covers the strip. */
    void restoreSelectionForOverview(int index) {
        mOverviewBridge.restoreSelection(index);
    }

    /** Run once after the next layout pass, with a short fallback if no layout is scheduled. */
    private void runAfterNextLayout(@androidx.annotation.NonNull Runnable action) {
        if (mTabsContainer == null) {
            action.run();
            return;
        }
        final ViewTreeObserver observer = mTabsContainer.getViewTreeObserver();
        if (!observer.isAlive()) {
            action.run();
            return;
        }
        final boolean[] ran = {false};
        final ViewTreeObserver.OnGlobalLayoutListener listener =
                new ViewTreeObserver.OnGlobalLayoutListener() {
                    @Override
                    public void onGlobalLayout() {
                        if (ran[0]) {
                            return;
                        }
                        ran[0] = true;
                        if (observer.isAlive()) {
                            observer.removeOnGlobalLayoutListener(this);
                        }
                        action.run();
                    }
                };
        observer.addOnGlobalLayoutListener(listener);
        mTabsContainer.postDelayed(() -> {
            if (ran[0]) {
                return;
            }
            ran[0] = true;
            if (observer.isAlive()) {
                observer.removeOnGlobalLayoutListener(listener);
            }
            action.run();
        }, 32L);
    }

    /**
     * Scroll to the tab bound to {@code session}, resolving the strip position by identity.
     * Callers that hold a session (tab tap, close heir, overview) must use this instead of a
     * service index: during a close the service list still contains the closing session, so its
     * numeric index can be one ahead of the tab strip.
     */
    void scrollToTabSession(@Nullable TerminalSession session, int fallbackIndex,
                                   boolean immediate) {
        final View tabView = findTabForSession(session);
        int index = fallbackIndex;
        if (tabView != null && mTabsContainer != null) {
            final int resolved = mTabsContainer.indexOfChild(tabView);
            if (resolved >= 0 && resolved < getTabCount()) {
                index = resolved;
            }
        }
        if (immediate) {
            scrollToTabIndexImmediately(index);
        }
        else {
            scrollToTabIndex(index);
        }
    }

    /**
     * Force the tab strip to reveal (centre) a specific tab, waiting until the strip layout has
     * fully settled before measuring. Used for normal tab switches (not tab addition).
     */
    private void scrollToTabIndex(int index) {
        if (mOverviewBridge.isFrozen()) {
            return;
        }
        if (!isStripReady()) {
            return;
        }
        // A tab switch takes ownership: drop the add pin and any pending scroll.
        clearPin();
        mScroller.requestCentreScroll(index);
    }

    /**
     * Switch the strip between the ordinary scheme tint and the floating-control appearance used
     * while it overlays the terminal.
     *
     * <p>The colours come from the live terminal background ({@code TermuxActivity}'s floating
     * fill/stroke pair), not from the scheme cache this controller already holds, so this is a
     * separate entry point from {@link #applySchemeColorsToTabs}. Every existing tab is repainted
     * once here; later tab creations read the stored palette.</p>
     */
    void applyOverlayAppearance(boolean overlay, int fill, int activeFill, int stroke,
                                       int strokePx, int elevationPx, int shadowColor) {
        mAppearance.applyOverlayAppearance(overlay, fill, activeFill, stroke, strokePx,
                elevationPx, shadowColor);
    }

    /**
     * Re-apply the terminal color scheme to every existing tab view: text/close-icon color and a
     * translucent background matching the signal panel. Called from
     * {@code TermuxTerminalSessionActivityClient.applyPanelColors()} whenever the scheme changes.
     *
     * @param textColor  Foreground color derived from the scheme (contrast vs background).
     * @param bg         Translucent button background (dark for light schemes, light for dark).
     * @param bgActive   Translucent background for the selected tab.
     */
    void applySchemeColorsToTabs(int textColor, int bg, int bgActive) {
        mAppearance.applySchemeColorsToTabs(textColor, bg, bgActive);
    }

    /** Tell the controller whether the trailing placeholder page is present, so an in-progress
     *  right-swipe from the last tab blends that tab into the (+) add button. */
    public void setPlaceholderActive(boolean active) {
        mPlaceholderActive = active;
    }

    /**
     * Reserves the right edge for a newly added tab. While reserved, pager scroll callbacks and
     * centre requests leave the strip alone. Cleared on touch, pager drag, tab switch, or close.
     */
    public void setEndScrollReserved(boolean reserved) {
        if (mOverviewBridge.isFrozen()) {
            return;
        }
        mEndScrollActive = reserved;
        // A reservation change cancels queued and running centre scrolls.
        mScroller.cancelPending();
        if (!reserved) {
            // The user took over: release the pin so the strip follows them.
            clearPin();
        }
    }

    private boolean isPagerMoving() {
        final ViewPager2 pager = mActivity.getTerminalPager();
        return pager != null && pager.getScrollState() != ViewPager2.SCROLL_STATE_IDLE;
    }

    private void applyTabSelectionState(int index) {
        if (mTabsContainer == null) {
            return;
        }
        // A real swipe commits onPageSelected at its START. The pager still owns the tab
        // visuals there, so leave title/close interpolation to onPageScrolled() and do not mark
        // the selection as committed until IDLE. A tap or close runs without a drag and commits
        // here, which lets its selection animation finish without a late scroll frame canceling it.
        final boolean pagerOwnsVisuals =
                mPagerOwnsVisuals && !mAllowCloseHeirSelectionAnimation;
        if (!pagerOwnsVisuals) {
            mSwipeCommitted = true;
            mSwipeGhosts.finish();
            mSwipeGhosts.resetTransition();
        }
        mStripRenderer.applySelection(index, pagerOwnsVisuals,
                !pagerOwnsVisuals && canAnimateSelection(true));
    }

    /** @return the index of the currently highlighted tab, or -1 when none is highlighted. */
    public int getCurrentSessionIndex() {
        return mCurrentIndex;
    }

    /** @return the session mapped to the currently highlighted tab, or null. */
    @Nullable
    TerminalSession getSelectedSession() {
        final int currentIndex = mCurrentIndex;
        if (currentIndex < 0) {
            return null;
        }
        return mReconciler.sessionAt(currentIndex);
    }

    /** Find the strip view currently bound to {@code session}, or null when it has none. */
    @Nullable
    View findTabForSession(@Nullable TerminalSession session) {
        return mReconciler.findTabForSession(session);
    }

    /** Current strip tab height, including the single/double-line preference. */
    public int getTabHeightPx() {
        return mMetrics.tabHeightPxEnsured();
    }

    /** Visible corner radius used by the real tab backgrounds. */
    public int getTabCornerRadiusPx() {
        return mMetrics.effectiveTabCornerRadiusPx();
    }

    /** Stroke width painted on a tab in the over-terminal strip, or 0 in ordinary mode. */
    int getTabStrokeWidthPx() {
        return mPalette.overlay() ? mPalette.overlayStrokePx() : 0;
    }

    /** Stroke colour painted on a tab in the over-terminal strip. */
    int getTabStrokeColor() {
        return mPalette.overlay() ? mPalette.overlayStroke() : Color.TRANSPARENT;
    }

    /** Elevation of a tab in the over-terminal strip, or 0 in ordinary mode. */
    int getTabElevationPx() {
        return mPalette.overlay() ? mPalette.overlayElevationPx() : 0;
    }

    /** Shadow colour of a tab in the over-terminal strip. */
    int getTabShadowColor() {
        return mPalette.overlay() ? mPalette.overlayShadowColor() : Color.TRANSPARENT;
    }

    /** Maximum title lines for the current tab-height mode (1 or 2). */
    public int getTabMaxLines() {
        return mMetrics.maxLines();
    }

    /** Background colour currently painted on a tab view, including the selection tint. */
    int getTabBackgroundColor(@Nullable View tabView) {
        return mTabBackground.colorFor(tabView);
    }

    /** Drop the highlight from every tab. Used when there is no active session to highlight. */
    public void clearSelection() {
        if (mTabsContainer == null) {
            return;
        }
        if (mOverviewBridge.isFrozen()) {
            return;
        }
        applyTabSelectionState(-1);
        mCurrentIndex = -1;
        dismissSelectedCompletionStatus();
    }

    /**
     * Select the tab bound to {@code session}, falling back to {@code fallbackIndex} only when
     * that session has no tab in the strip.
     *
     * <p>Pager callbacks during a close carry indices from before the strip dropped the closing
     * view. Resolving the session against the strip keeps the selection correct even while the
     * pager and service list are briefly one index apart.</p>
     */
    public void setCurrentSession(@Nullable TerminalSession session, int fallbackIndex) {
        if (session != null && mTabsContainer != null) {
            View tabView = findTabForSession(session);
            if (tabView != null && tabView.getParent() == mTabsContainer) {
                int index = mTabsContainer.indexOfChild(tabView);
                if (index >= 0 && index < getTabCount()) {
                    setCurrentSession(index);
                    return;
                }
            }
        }
        setCurrentSession(fallbackIndex);
    }

    void setCurrentSession(int index) {
        if (mTabsContainer == null) {
            return;
        }
        if (index < 0 || index >= mTabsContainer.getChildCount() - 1) {
            return;
        }
        if (deferSelectionIfFrozen(index)) {
            return;
        }

        if (selectionExpectationBlocks(index)) {
            return;
        }

        if (mPagerCoupler != null) {
            ViewPager2 pager = mActivity.getTerminalPager();
            if (pager != null && pager.getScrollState() == ViewPager2.SCROLL_STATE_IDLE) {
                mPagerCoupler.onPagerReset(index);
            }
        }

        applyTabSelectionState(index);

        mCurrentIndex = index;
        dismissSelectedCompletionStatus();
        // Keep the pin while the just-added tab is active. A real switch releases it so the
        // strip can follow the pager again.
        if (mPinned) {
            if (mPinnedIndex == index) {
                return;
            }
            clearPin();
            // onPageScrolled() already centres the landing tab during a settle; an extra
            // animation here would fight it.
            if (!mActivity.isTerminalPageSwitchInProgress()) {
                mScroller.requestCentreScroll(index);
            }
            return;
        }
    }

    private boolean deferSelectionIfFrozen(int index) {
        if (!mOverviewBridge.isFrozen()) {
            return false;
        }
        // The closing hand-off has already applied the target selection. The pager landing
        // reports that same index; only a genuinely different selection is deferred.
        if (index != mCurrentIndex) {
            mOverviewBridge.deferSelection(index);
        }
        return true;
    }

    private boolean selectionExpectationBlocks(int index) {
        if (mExpectedSelectionIndex < 0) {
            return false;
        }
        if (!selectionExpectationMatches(index)) {
            // The pager can still report the old page while the freshly added tab is opening.
            // Honouring that landing would hide the close button mid-expansion and force a
            // second width animation when the new tab is selected for real.
            return true;
        }
        mSelectionExpectationApplied = true;
        if (!mOpenAnimation.running()) {
            resetSelectionExpectation();
        }
        return false;
    }

    // ── Intermediate page-scroll support ──────────────────────────────────

    /** A user drag starts; the swipe controller owns intermediate visuals. */
    public void onPageDragStarted() {
        mSwipeController.onPageDragStarted();
    }

    /**
     * Called during a horizontal page swipe ({@code onPageScrolled} from ViewPager2).
     *
     * @param position       the index of the left (leaving) page
     * @param positionOffset fraction from 0.0 (left page fully visible) to 1.0 (right page)
     */
    public void onPageScrolled(int position, float positionOffset) {
        if (mPagerCoupler != null) {
            mPagerCoupler.onPagerScrolled(position, positionOffset);
        }
        mSwipeController.onPageScrolled(position, positionOffset);
    }

    /**
     * Clear any swipe visual ownership left over from an interrupted gesture before the app went
     * to the background, and re-assert the committed selection at rest.
     *
     * <p>Without this, a pager settle interrupted by {@code onPause}/{@code onStop} can leave
     * {@code mPagerOwnsVisuals} set. The onStart landing is on the same page and does not emit
     * IDLE, so the first real switch afterwards would start with the pager still "owning" the
     * visuals: the tab selection update is skipped until the settle's IDLE, briefly showing the
     * previous tab's highlight/tint on both tab taps and pager swipes.</p>
     */
    public void restoreCommittedSelectionOnResume(int currentIndex) {
        if (mTabsContainer == null || mOverviewBridge.isFrozen()
                || currentIndex < 0 || currentIndex >= getTabCount()) {
            return;
        }
        if (mPagerCoupler != null) {
            mPagerCoupler.onPagerReset(currentIndex);
        }
        mPagerOwnsVisuals = false;
        applyTabSelectionState(currentIndex);
        mCurrentIndex = currentIndex;
    }

    /**
     * Reset the visual selection after a cancelled swipe. Called from
     * {@code onPageScrollStateChanged(IDLE)}.
     */
    public void resetPageSelection(int currentIndex) {
        if (mPagerCoupler != null) {
            mPagerCoupler.onPagerReset(currentIndex);
        }
        mSwipeController.resetPageSelection(currentIndex);
        dismissSelectedCompletionStatus();
        if (isTabStripCouplingActive()
                && !mOverviewBridge.isFrozen()
                && !mEndScrollActive && !mPinned
                && !isGeometryAnimationRunning()
                && !isStripFlingActive()
                && currentIndex >= 0 && currentIndex < getTabCount()
                && (!(mTabsScroll instanceof ElasticHorizontalScrollView)
                    || !((ElasticHorizontalScrollView) mTabsScroll).isStripUserTouching())) {
            // Coupled mode keeps the viewport centre on the active tab at rest: the settle's
            // final offset-0 callback is skipped by the swipe renderer, so finish the centring
            // here without waiting for a touch.
            mScroller.applyImmediateCentreScroll(currentIndex);
        }
    }

    /** Public surface for callers outside the tabs package. */
    public final class Ops implements TabStripMetrics.Ops {
        @Override
        public int getTabHeightPx() {
            return TermuxSessionTabsController.this.getTabHeightPx();
        }

        @Override
        public int getTabCornerRadiusPx() {
            return TermuxSessionTabsController.this.getTabCornerRadiusPx();
        }

        @Override
        public int getTabMaxLines() {
            return TermuxSessionTabsController.this.getTabMaxLines();
        }

        @Override
        public int getTabStatusInsetPx() {
            mMetrics.ensureDimens();
            return mMetrics.statusInsetPx();
        }

        @Override
        public int getTabStatusRadiusPx() {
            mMetrics.ensureDimens();
            return mMetrics.statusRadiusPx();
        }

        @Override
        public int getTabFinishedStatusInsetPx() {
            mMetrics.ensureDimens();
            return mMetrics.finishedStatusInsetPx();
        }

        @Override
        public int getTabFinishedStatusRadiusPx() {
            mMetrics.ensureDimens();
            return mMetrics.finishedStatusRadiusPx();
        }

        public void expectSelectedNewTab() {
            TermuxSessionTabsController.this.expectSelectedNewTab();
        }

        public void clearExpectedSelectedNewTab() {
            TermuxSessionTabsController.this.clearExpectedSelectedNewTab();
        }

        public void updateTabs(List<TermuxSession> sessions) {
            TermuxSessionTabsController.this.updateTabs(sessions);
        }

        public void refreshTabAppearance(List<TermuxSession> sessions) {
            TermuxSessionTabsController.this.refreshTabAppearance(sessions);
        }

        public void refreshSessionProgress(@androidx.annotation.NonNull TerminalSession session) {
            TermuxSessionTabsController.this.refreshSessionProgress(session);
        }

        public void refreshSessionStatus(@androidx.annotation.NonNull TerminalSession session) {
            TermuxSessionTabsController.this.refreshSessionStatus(session);
        }

        public void scrollStripToEnd() {
            TermuxSessionTabsController.this.scrollStripToEnd();
        }

        public void finishOpenAnimationsForOverview() {
            TermuxSessionTabsController.this.finishOpenAnimationsForOverview();
        }

        public void beginOverviewClosingFreeze() {
            TermuxSessionTabsController.this.beginOverviewClosingFreeze();
        }

        public void endOverviewClosingFreeze() {
            TermuxSessionTabsController.this.endOverviewClosingFreeze();
        }

        public void prepareSelectionForOverview(int index, @androidx.annotation.NonNull Runnable done) {
            TermuxSessionTabsController.this.prepareSelectionForOverview(index, done);
        }

        public void releaseOverviewStatusHold(boolean dismiss) {
            TermuxSessionTabsController.this.releaseOverviewStatusHold(dismiss);
        }

        public void restoreSelectionForOverview(int index) {
            TermuxSessionTabsController.this.restoreSelectionForOverview(index);
        }

        public void scrollToTabSession(@Nullable TerminalSession session, int fallbackIndex,
                                       boolean immediate) {
            TermuxSessionTabsController.this.scrollToTabSession(session, fallbackIndex, immediate);
        }

        public void applyOverlayAppearance(boolean overlay, int fill, int activeFill, int stroke,
                                           int strokePx, int elevationPx, int shadowColor) {
            TermuxSessionTabsController.this.applyOverlayAppearance(overlay, fill, activeFill,
                    stroke, strokePx, elevationPx, shadowColor);
        }

        public void applySchemeColorsToTabs(int textColor, int bg, int bgActive) {
            TermuxSessionTabsController.this.applySchemeColorsToTabs(textColor, bg, bgActive);
        }

        @Nullable
        public View findTabForSession(@Nullable TerminalSession session) {
            return TermuxSessionTabsController.this.findTabForSession(session);
        }

        public int getTabStrokeWidthPx() {
            return TermuxSessionTabsController.this.getTabStrokeWidthPx();
        }

        public int getTabStrokeColor() {
            return TermuxSessionTabsController.this.getTabStrokeColor();
        }

        public int getTabElevationPx() {
            return TermuxSessionTabsController.this.getTabElevationPx();
        }

        public int getTabShadowColor() {
            return TermuxSessionTabsController.this.getTabShadowColor();
        }

        public int getTabBackgroundColor(@Nullable View tabView) {
            return TermuxSessionTabsController.this.getTabBackgroundColor(tabView);
        }
        public Ops() {}
    }

    /**
     * Repaints the strip when the scheme or the over-terminal appearance changes.
     *
     * <p>Both palettes live in {@link TabStripPalette}; this class is the one place that walks the
     * existing tabs and the trailing add button to push a new palette into them. A later tab is
     * coloured by {@link TabStripRenderer} from the same palette, so a new tab and a repainted tab
     * cannot disagree.</p>
     */
    private static final class Appearance {

        /** Controller operations a palette pass needs. */
        interface Host {
            ViewGroup tabsContainer();

            int tabCount();

            View tabAt(int index);

            TabBackgroundRenderer background();

            boolean overviewFrozen();

            void deferSchemeColors();

            void setCenterContentWhenFits(boolean overlay);
        }

        private final Host mHost;
        private final TabStripPalette mPalette;

        /** Cached (+) button drawable: rebuilt only when the scheme colours actually change. */
        private StateListDrawable mAddButtonDrawable;
        private int mAddButtonBg;
        private int mAddButtonBgActive;
        private boolean mAddButtonBgValid;

        Appearance(Host host, TabStripPalette palette) {
            mHost = host;
            mPalette = palette;
        }

        /**
         * Switch the strip between the ordinary scheme tint and the floating-control appearance used
         * while it overlays the terminal.
         *
         * <p>The colours come from the live terminal background ({@code TermuxActivity}'s floating
         * fill/stroke pair), not from the scheme cache, so this is a separate entry point from
         * {@link #applySchemeColorsToTabs}. Every existing tab is repainted once here; later tab
         * creations read the stored palette.</p>
         */
        void applyOverlayAppearance(boolean overlay, int fill, int activeFill, int stroke,
                                    int strokePx, int elevationPx, int shadowColor) {
            final boolean changed = mPalette.setOverlay(overlay, fill, activeFill, stroke, strokePx,
                    elevationPx, shadowColor);
            // A short strip floats centered in overlay mode; with enough tabs to scroll, the normal
            // leading-edge layout comes back on its own.
            mHost.setCenterContentWhenFits(overlay);
            if (!changed) {
                return;
            }

            // Rebuild next time even if the palette object itself is unchanged, because the shape
            // (stroke/no stroke, elevation/no elevation) may have changed.
            mAddButtonBgValid = false;

            if (!mPalette.schemeApplied() || mHost.tabsContainer() == null) {
                return;
            }
            if (mHost.overviewFrozen()) {
                mHost.deferSchemeColors();
                return;
            }
            for (int i = 0, n = mHost.tabCount(); i < n; i++) {
                View tabView = mHost.tabAt(i);
                if (tabView == null) {
                    continue;
                }
                TabStripRenderer.State state = TabStripRenderer.State.forView(tabView);
                TabBackgroundRenderer.cancel(state);
                state.bgValid = false;
                final boolean selected = tabView.isSelected();
                mHost.background().set(tabView, selected ? mPalette.schemeBgActive() : mPalette.schemeBg(),
                        selected ? 1f : 0f);
            }
            applyAddButtonSchemeBackground();
        }

        /**
         * Re-apply the terminal color scheme to every existing tab view: text/close-icon color and a
         * translucent background matching the signal panel. Called from
         * {@code TermuxTerminalSessionActivityClient.applyPanelColors()} whenever the scheme changes.
         *
         * @param textColor  Foreground color derived from the scheme (contrast vs background).
         * @param bg         Translucent button background (dark for light schemes, light for dark).
         * @param bgActive   Translucent background for the selected tab.
         */
        void applySchemeColorsToTabs(int textColor, int bg, int bgActive) {
            // Remember the scheme colors so tabs created later are colored too.
            mPalette.setScheme(textColor, bg, bgActive);

            if (mHost.tabsContainer() == null) {
                return;
            }
            if (mHost.overviewFrozen()) {
                mHost.deferSchemeColors();
                return;
            }
            Boolean errorTag = Boolean.TRUE;
            for (int i = 0, n = mHost.tabCount(); i < n; i++) {
                View tabView = mHost.tabAt(i);
                if (tabView == null) {
                    continue;
                }
                TabStripRenderer.State state = TabStripRenderer.State.forView(tabView);
                // Error (finished-with-exit) tabs keep their red color; normal tabs use the scheme fg.
                if (state.titleView != null && !errorTag.equals(tabView.getTag(R.id.session_tab_error_tag))) {
                    state.titleView.setTextColor(textColor);
                }
                if (state.closeButton != null) {
                    state.closeButton.setColorFilter(textColor, android.graphics.PorterDuff.Mode.SRC_ATOP);
                }
                final boolean selected = tabView.isSelected();
                TabBackgroundRenderer.cancel(state);
                mHost.background().set(tabView, selected ? bgActive : bg, selected ? 1f : 0f);
                // Keep the diff cache in sync with what we just painted INSTEAD of dropping it.
                // This method runs on every session switch (via applyPanelColors); invalidating the
                // cache here used to throw away the whole TabStripRenderer.State diff, so the very next
                // refresh re-applied every attribute (setMaxLines/setPadding/setText/setMaxWidth/
                // setLayoutParams/setTextColor/... → full relayout of every tab).
                state.textColorApplied = textColor;
                state.selected = selected;
            }

            // Give the (+) add button (last child, excluded from the loop above) its scheme
            // background while preserving the press/swipe active-state visual.
            applyAddButtonSchemeBackground();
        }

        /** Repaint the trailing (+) add button from the current palette, if it is present. */
        void applyAddButtonSchemeBackground() {
            final ViewGroup tabsContainer = mHost.tabsContainer();
            if (tabsContainer == null || !mPalette.schemeApplied()) {
                return;
            }
            View addBtn = tabsContainer.getChildAt(tabsContainer.getChildCount() - 1);
            if (addBtn != null) {
                setAddButtonBackground(addBtn);
            }
        }

        /**
         * Set the background of the trailing (+) add button as an oval {@link StateListDrawable}
         * that shows an active (pressed / swipe-selected) fill. Unlike the tab background, this
         * preserves the press/swipe visual activation required by the add button, instead of
         * replacing it with a flat state-less rectangle. The ordinary mode has no stroke; overlay
         * mode gives it the floating controls' fill, stroke and shadow.
         */
        private void setAddButtonBackground(View view) {
            if (!mAddButtonBgValid || mAddButtonDrawable == null
                    || mAddButtonBg != mPalette.schemeBg()
                    || mAddButtonBgActive != mPalette.schemeBgActive()) {
                mAddButtonDrawable = buildOvalStateListDrawable();
                mAddButtonBg = mPalette.schemeBg();
                mAddButtonBgActive = mPalette.schemeBgActive();
                mAddButtonBgValid = true;
            }
            if (view.getBackground() != mAddButtonDrawable) {
                view.setBackground(mAddButtonDrawable);
            }
            FloatingShadow.apply(view,
                    mPalette.overlay() ? mPalette.overlayElevationPx() : 0,
                    mPalette.overlay() ? mPalette.overlayShadowColor() : Color.TRANSPARENT);
        }

        private StateListDrawable buildOvalStateListDrawable() {
            if (!mPalette.overlay()) {
                return FloatingControlStyles.createOvalStateListDrawable(
                        mPalette.schemeBg(), mPalette.schemeBgActive());
            }
            final GradientDrawable active = FloatingControlStyles.createOvalDrawable(
                    mPalette.overlayActiveFill(), mPalette.overlayStrokePx(), mPalette.overlayStroke());
            final StateListDrawable states = new StateListDrawable();
            states.addState(new int[]{android.R.attr.state_pressed}, active);
            states.addState(new int[]{android.R.attr.state_focused}, active);
            states.addState(new int[]{android.R.attr.state_selected}, active);
            states.addState(new int[]{},
                    FloatingControlStyles.createOvalDrawable(
                            mPalette.overlayFill(), mPalette.overlayStrokePx(), mPalette.overlayStroke()));
            return states;
        }
    }

    /**
     * Structural reconciliation of the tab row: creates new tab views, removes closed ones,
     * re-populates existing views and starts the open-width animations.
     *
     * <p>Selection, scrolling and the right-edge pin stay in {@link TermuxSessionTabsController};
     * this class only owns the child list of the strip.</p>
     */
    private static final class Reconciler {

        @Nullable private final LinearLayout mTabsContainer;
        private final TabStripRenderer mRenderer;
        private final TabOpenAnimation mOpenAnimation;

        Reconciler(@Nullable LinearLayout tabsContainer,
                   TabStripRenderer renderer,
                   TabOpenAnimation openAnimation) {
            mTabsContainer = tabsContainer;
            mRenderer = renderer;
            mOpenAnimation = openAnimation;
        }

        /** Number of real tabs; the trailing add button is not counted. */
        int sessionCount() {
            return mTabsContainer == null ? 0 : mTabsContainer.getChildCount() - 1;
        }

        /** Tab view at {@code index}, or {@code null} when the strip is gone or the index is out of range. */
        @Nullable
        View tabAt(int index) {
            return mTabsContainer == null ? null : mTabsContainer.getChildAt(index);
        }

        /** Session bound to the tab at {@code index}, or {@code null}. */
        @Nullable
        TerminalSession sessionAt(int index) {
            final View tab = tabAt(index);
            if (tab == null) {
                return null;
            }
            final Object tag = tab.getTag(R.id.session_tab_session_tag);
            return tag instanceof TerminalSession ? (TerminalSession) tag : null;
        }

        /** Find the strip view currently bound to {@code session}, or {@code null} when it has none. */
        @Nullable
        View findTabForSession(@Nullable TerminalSession session) {
            if (session == null) {
                return null;
            }
            for (int i = 0, n = sessionCount(); i < n; i++) {
                final View child = tabAt(i);
                if (child != null && child.getTag(R.id.session_tab_session_tag) == session) {
                    return child;
                }
            }
            return null;
        }

        /** True when the current tab views are bound to exactly this session sequence. */
        boolean tabsMatchSessions(List<TermuxSession> sessions) {
            if (mTabsContainer == null || sessions.size() != sessionCount()) {
                return false;
            }
            for (int i = 0; i < sessions.size(); i++) {
                final View tabView = mTabsContainer.getChildAt(i);
                if (tabView == null || sessions.get(i) == null) {
                    return false;
                }
                if (tabView.getTag(R.id.session_tab_session_tag)
                        != sessions.get(i).getTerminalSession()) {
                    return false;
                }
            }
            return true;
        }

        /**
         * Append tab views for {@code sessions[from..to)} before the add button and return the
         * views whose width must be animated open, or {@code null} when no animation is needed.
         */
        @Nullable
        List<View> addTabs(List<TermuxSession> sessions, int from, int to,
                           int selectedIndexForLayout, boolean animateOpen) {
            if (mTabsContainer == null || to <= from) {
                return null;
            }
            final List<View> openingTabs = animateOpen ? new ArrayList<>(to - from) : null;
            for (int i = from; i < to; i++) {
                final TermuxSession termuxSession = sessions.get(i);
                final View tabView = mRenderer.createTabView(
                        termuxSession, i, i == selectedIndexForLayout);
                if (animateOpen) {
                    final ViewGroup.LayoutParams lp = tabView.getLayoutParams();
                    lp.width = 0;
                    tabView.setLayoutParams(lp);
                    openingTabs.add(tabView);
                }
                mTabsContainer.addView(tabView, mTabsContainer.getChildCount() - 1);
            }
            return openingTabs;
        }

        /** Cancel any open animation on the removed tabs, then drop them from the row. */
        void removeTabs(int from, int to) {
            if (mTabsContainer == null || to <= from) {
                return;
            }
            for (int i = from; i < to; i++) {
                mOpenAnimation.cancel(mTabsContainer.getChildAt(i));
            }
            mTabsContainer.removeViews(from, to - from);
        }

        /** Populate/refresh every existing tab in place (skips the add button and closing tabs). */
        void populateAllTabs(List<TermuxSession> sessions, int currentSessionIndex) {
            if (mTabsContainer == null) {
                return;
            }
            final int tabCount = mTabsContainer.getChildCount() - 1;
            final int sessionCount = sessions.size();
            for (int i = 0; i < tabCount && i < sessionCount; i++) {
                final View tabView = mTabsContainer.getChildAt(i);
                if (tabView == null) {
                    continue;
                }
                // Never disturb a tab playing its close animation.
                if (Boolean.TRUE.equals(tabView.getTag(R.id.session_tab_closing_tag))) {
                    continue;
                }
                mRenderer.populateTabView(tabView, sessions.get(i), i, i == currentSessionIndex);
            }
        }

        /** Start the width animation for tabs created by {@link #addTabs}. */
        void startOpeningAnimations(@Nullable List<View> openingTabs) {
            if (openingTabs == null) {
                return;
            }
            for (int i = 0; i < openingTabs.size(); i++) {
                mOpenAnimation.start(openingTabs.get(i));
            }
        }
    }

    /**
     * Owns the tab strip's intermediate pager-swipe rendering.
     *
     * <p>A user drag takes visual ownership from the selection path until the pager settles. While
     * the finger moves, this class follows the strip scroll, interpolates the two tab tints and
     * delegates the title/close interpolation to the swipe ghosts. Resetting on IDLE hands the
     * visuals back to the normal selection renderer.</p>
     */
    /**
     * Owns the tab row's only {@link LayoutTransition}.
     *
     * <p>APPEARING/CHANGE_APPEARING stay off because they animate a new tab's width from 0 and make
     * the scrollable width unstable; {@link TabOpenAnimation} owns that motion.
     * DISAPPEARING/CHANGE_DISAPPEARING stay off because the close paths remove a tab only after its
     * width has already been driven to zero.</p>
     */
    private static final class StripLayoutTransition {

        /** Gates that must be consulted before re-enabling CHANGING. */
        interface Host {
            boolean frozen();

            boolean geometryAnimationRunning();
        }

        private static final AccelerateDecelerateInterpolator ACCELERATE_DECELERATE =
                new AccelerateDecelerateInterpolator();

        @Nullable private final LinearLayout mTabsContainer;
        private final Host mHost;

        StripLayoutTransition(@Nullable LinearLayout tabsContainer, Host host) {
            mTabsContainer = tabsContainer;
            mHost = host;
            if (mTabsContainer != null) {
                mTabsContainer.setLayoutTransition(create(true));
            }
        }

        /** True while a row transition is running. */
        boolean isRunning() {
            if (mTabsContainer == null) {
                return false;
            }
            final LayoutTransition transition = mTabsContainer.getLayoutTransition();
            return transition != null && transition.isRunning();
        }

        /**
         * Turn the row's CHANGING reflow on or off.
         *
         * <p>Disabling must take effect now, not at the end of the current animation.
         * {@code disableTransitionType(CHANGING)} only clears a type bit; an already-started
         * CHANGING animator keeps {@code isChangingLayout()} true and keeps suppressing the
         * container's {@code ViewGroup.layout()}. The only public way to cancel it is to replace the
         * transition: {@code setLayoutTransition()} cancels the previous one. A fresh transition with
         * CHANGING disabled is installed immediately so the next width frame is laid out live.</p>
         */
        void setChangingEnabled(boolean enabled) {
            if (mTabsContainer == null) {
                return;
            }
            if (enabled && (mHost.frozen() || mHost.geometryAnimationRunning())) {
                return;
            }
            final LayoutTransition transition = mTabsContainer.getLayoutTransition();
            if (transition == null) {
                mTabsContainer.setLayoutTransition(create(enabled));
                return;
            }
            if (enabled) {
                transition.enableTransitionType(LayoutTransition.CHANGING);
                return;
            }
            transition.disableTransitionType(LayoutTransition.CHANGING);
            if (!transition.isChangingLayout()) {
                return;
            }
            mTabsContainer.setLayoutTransition(null);
            mTabsContainer.setLayoutTransition(create(false));
            // cancel() leaves the children at their mid-transition bounds. The fresh transition has
            // CHANGING off, so this layout lands them at the real final bounds instead of freezing
            // the snapshot (or the next width frame) on an intermediate frame.
            mTabsContainer.requestLayout();
        }

        /** Disable CHANGING without cancelling an in-flight selection animation. */
        void disableChangingTypeOnly() {
            if (mTabsContainer == null) {
                return;
            }
            final LayoutTransition transition = mTabsContainer.getLayoutTransition();
            if (transition == null) {
                mTabsContainer.setLayoutTransition(create(false));
                return;
            }
            transition.disableTransitionType(LayoutTransition.CHANGING);
        }

        private static LayoutTransition create(boolean changingEnabled) {
            final LayoutTransition transition = new LayoutTransition();
            if (changingEnabled) {
                transition.enableTransitionType(LayoutTransition.CHANGING);
            } else {
                transition.disableTransitionType(LayoutTransition.CHANGING);
            }
            transition.disableTransitionType(LayoutTransition.APPEARING);
            transition.disableTransitionType(LayoutTransition.CHANGE_APPEARING);
            transition.disableTransitionType(LayoutTransition.DISAPPEARING);
            transition.disableTransitionType(LayoutTransition.CHANGE_DISAPPEARING);
            transition.setDuration(TermuxAppConstants.TabStrip.REFLOW_DURATION_MS);
            transition.setInterpolator(LayoutTransition.CHANGING, ACCELERATE_DECELERATE);
            return transition;
        }
    }
}
