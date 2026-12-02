package com.termux.app.terminal;

import com.termux.app.TermuxAppConstants;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.LayoutTransition;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.text.Layout;
import android.text.SpannableString;
import android.text.StaticLayout;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.Nullable;
import androidx.core.view.ViewCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.TermuxService;
import com.termux.app.terminal.TabClosePolicy.CloseMode;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.terminal.TerminalSession;

import java.util.ArrayList;
import java.util.List;

public class TermuxSessionTabsController {

    private final TermuxActivity mActivity;
    private final LinearLayout mTabsContainer;
    private final HorizontalScrollView mTabsScroll;
    private int mCurrentSessionIndex = -1;

    /**
     * Keeps the trailing (+) button on the viewport edge while a new tab's width animates open.
     * Cleared when the user touches the strip, drags the pager, or switches tabs.
     */
    private boolean mPinRightEdge = false;

    /** Tab index revealed by the pin, or -1. */
    private int mPinnedTabIndex = -1;

    /**
     * Set the pin flag and mirror it to the scroll view, which applies the trailing-edge anchor
     * as part of the same layout pass that measures a width change. Keeping the two in sync here
     * prevents a late layout listener from pinning after the visual handoff has already been
     * captured.
     */
    private void setPinRightEdge(boolean pinned) {
        mPinRightEdge = pinned;
        if (mTabsScroll instanceof ElasticHorizontalScrollView) {
            ((ElasticHorizontalScrollView) mTabsScroll).setEndPinned(pinned);
        }
    }

    /** Open-width animators in flight. CHANGING stays off while this is non-zero. */
    private int mOpenAnimationsRunning = 0;

    /**
     * A UI add creates the session before the pager selects it, so the strip sees the new tab as
     * inactive for one turn. That used to open it to the inactive width and then animate a second
     * time when the close button appeared. The add entry points announce the coming selection
     * here; the new tab is laid out as selected from its first frame and stale pager landings are
     * ignored until it really becomes current.
     */
    private boolean mAwaitingSelectedNewTab = false;
    private int mExpectedSelectedTabIndex = -1;
    private boolean mExpectedSelectionApplied = false;

    /** The next appended session will become the current tab. */
    public void expectSelectedNewTab() {
        resetExpectedSelectedNewTab();
        mAwaitingSelectedNewTab = true;
    }

    /** The add was aborted before a session was appended. */
    public void clearExpectedSelectedNewTab() {
        resetExpectedSelectedNewTab();
    }

    private void resetExpectedSelectedNewTab() {
        mAwaitingSelectedNewTab = false;
        mExpectedSelectedTabIndex = -1;
        mExpectedSelectionApplied = false;
    }

    /** One pending "clamp the active tab once the strip geometry is live" waiter. */
    private boolean mClampScheduled;

    /** Close transactions currently in flight, one per closing tab. */
    private final List<CloseRun> mCloseRuns = new ArrayList<>();

    /** One close transaction: its view, its geometry and whether the heir transition is live. */
    private static final class CloseRun {
        final View tabView;
        final TerminalSession session;
        final int startWidth;
        final CloseMode mode;

        @Nullable View[] neighbours;
        @Nullable float[] shifts;
        int neighbourCount;
        boolean heirTransitionActive;
        boolean finished;

        CloseRun(View tabView, TerminalSession session, int startWidth, CloseMode mode) {
            this.tabView = tabView;
            this.session = session;
            this.startWidth = startWidth;
            this.mode = mode;
        }
    }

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

    // Last terminal scheme colors applied via applySchemeColorsToTabs(). Stored so that tabs
    // created later in updateTabs() (e.g. a freshly opened session) are colored from the
    // Termux:Style scheme too, instead of the hardcoded layout default color.
    private int mSchemeTextColor = 0xFF000000;
    private int mSchemeBg = 0x4D000000;
    private int mSchemeBgActive = 0x80000000;
    private boolean mSchemeApplied = false;

    /**
     * Over-terminal appearance. When enabled, tabs and the (+) button borrow the floating
     * controls' fill, stroke, elevation and shadow instead of the plain translucent scheme tint.
     */
    private boolean mOverlayAppearance = false;
    private int mOverlayFill = 0;
    private int mOverlayActiveFill = 0;
    private int mOverlayStroke = 0;
    private int mOverlayStrokePx = 0;
    private int mOverlayElevationPx = 0;
    private int mOverlayShadowColor = 0;

    /** Whether the trailing placeholder page is currently present (for tab-strip blending). */
    private boolean mPlaceholderActive = false;

    /** Long-press lift -> horizontal drag-reorder state machine for the tab strip. */
    private final TabStripDragController mDragController;

    /** Single touch listener installed on every tab; delegates to {@link #mDragController}. */
    private final View.OnTouchListener mTabTouchListener;

    /** A title refresh arrived mid-drag; replay it once the gesture releases the strip. */
    private boolean mTitleRefreshDeferred;

    /**
     * The overview is closing and has captured this strip in a panel snapshot. Until the
     * overlay is removed, the real tabs must not move or repaint: the snapshot and the flying
     * tab ghosts are the only visible copies, and a late title, colour or selection update
     * would make them disagree with the strip revealed at progress 1.
     *
     * <p>This is a mutation gate, not a delay. It does not wait for the opening width
     * animation; {@link #finishOpenAnimationsForOverview()} cancels that animation before the
     * freeze begins.</p>
     */
    private boolean mOverviewClosingFrozen;
    @Nullable private List<TermuxSession> mFrozenSessions;
    private boolean mFrozenSessionsDirty;
    private boolean mFrozenSelectionDirty;
    private int mFrozenSelectionIndex = -1;
    private boolean mFrozenSchemeDirty;
    private boolean mFrozenAddButtonDirty;
    private int mFrozenAddButtonCount = -1;

    /** Backing preference store for the tab-strip settings (tab height mode). */
    private final android.content.SharedPreferences mPrefs;

    /**
     * Cached, resolved metrics + preference values. Read through {@link #ensureDimens()} so a
     * title refresh no longer hits SharedPreferences repeatedly (and {@code getDimension()} a
     * handful of times) per tab per frame — with up to 10 tabs at 10-30 Hz that was ~500 synchronized
     * SP reads and ~1000 resource lookups per second for values that essentially never change.
     * Invalidated by {@link #invalidateDimens()} (tab-height mode change / styling reload).
     */
    private boolean mDimensCached = false;
    /** Window shape the cached metrics were resolved for. */
    private boolean mDimensLandscape;
    private boolean mSingleLineMode = true;
    private int mTabHeightPx = 0;
    private int mPadStartPx = 0;
    private int mPadEndPx = 0;
    private int mCloseGapPx = 0;
    private int mCloseWidthPx = 0;
    private int mTitleMaxWidthPx = 0;
    private float mTabCornerRadiusPx = 0f;

    /**
     * Cached per-tab render state (stored as the {@link R.id#session_tab_render_state_tag}
     * tag). Makes a title-only refresh a pure diff: every visual attribute is re-applied
     * only when it actually changed. This is what turns a 10-30 Hz OSC title animation from
     * a full measure/layout/StaticLayout/drawable-allocation storm per frame into a handful
     * of tag reads for the unchanged tabs and one setText for the animated one.
     *
     * <p>It also carries the tab's child views and its background drawable so the hot paths
     * ({@code onPageScrolled}, {@code applySchemeColorsToTabs}) never walk the view tree or
     * allocate a fresh {@link GradientDrawable} per frame.
     */
    private static final class TabRenderState {
        final View root;                    // the tab view this state belongs to
        final TextView titleView;           // resolved once — never findViewById again
        final ImageButton closeButton;      // resolved once — never findViewById again
        TerminalSession session;   // session the click listeners are currently bound to
        String title;              // full source title, before truncation/fade
        int maxLines = -1;
        int padStart = -1;
        int padEnd = -1;
        int maxWidthApplied = -1;  // last title maxWidth applied
        int closeMarginApplied = -1; // last close-button marginStart applied
        int bgColor;               // last background colour applied
        boolean bgValid = false;
        int bgStrokeWidth = -1;    // stroke width of the installed background
        int bgStrokeColor = 0;     // stroke colour of the installed background
        boolean surfaceOverlay;    // whether the background/elevation were painted for overlay mode
        int surfaceElevation = -1; // elevation currently applied to the tab
        int surfaceShadowColor;    // shadow colour currently applied to the tab
        boolean selected;
        boolean running = true;
        int exitStatus;
        boolean errorColor;
        int textColorApplied = 0;  // last scheme text colour applied (drives the colour diff)
        GradientDrawable bgDrawable; // reused background — mutated, never reallocated

        TabRenderState(View tabView) {
            root = tabView;
            titleView = tabView.findViewById(R.id.session_tab_title);
            closeButton = tabView.findViewById(R.id.session_tab_close);
            if (titleView != null) TextFade.applyFadeContract(titleView);
        }
    }

    /** Render state for {@code tabView}, created (and view-resolved) on first use. */
    @androidx.annotation.NonNull
    private TabRenderState getRenderState(@androidx.annotation.NonNull View tabView) {
        TabRenderState state = (TabRenderState) tabView.getTag(R.id.session_tab_render_state_tag);
        if (state == null) {
            state = new TabRenderState(tabView);
            tabView.setTag(R.id.session_tab_render_state_tag, state);
        }
        return state;
    }

    /**
     * Whether the tabs are drawn on one line for the given preference value and window shape.
     *
     * <p>{@code double} always uses two lines; the landscape-aware mode uses two lines in a
     * portrait-shaped window and one in a landscape-shaped one; every other value (including
     * {@code single} and a missing preference) uses one line.
     *
     * <p>The shape comes from the configuration's screen width and height rather than its
     * {@link Configuration#orientation}. In split-screen and floating windows the activity's
     * orientation can disagree with the window's aspect, and the tabs must follow the window
     * they are actually drawn in.</p>
     */
    public static boolean isSingleLineMode(@Nullable Configuration configuration, String mode) {
        return isSingleLineMode(isWindowLandscape(configuration), mode);
    }

    /**
     * The same decision with the window shape already resolved. The activity uses this overload
     * so a bubble can answer from its own decor bounds instead of the display orientation.
     */
    public static boolean isSingleLineMode(boolean landscape, String mode) {
        if (TermuxAppConstants.Preferences.TAB_HEIGHT_MODE_DOUBLE.equals(mode))
            return false;
        if (TermuxAppConstants.Preferences.TAB_HEIGHT_MODE_DOUBLE_LANDSCAPE_SINGLE.equals(mode))
            return landscape;
        return true;
    }

    /**
     * Whether the configuration describes a window that is wider than it is tall.
     *
     * <p>The screen dimensions describe the whole activity window, including split-screen and
     * freeform windows. They are preferred over {@link Configuration#orientation}, which can
     * keep describing the display after the window has already changed shape.</p>
     */
    public static boolean isWindowLandscape(@Nullable Configuration configuration) {
        if (configuration == null) return false;
        return isWindowLandscape(configuration.screenWidthDp, configuration.screenHeightDp,
            configuration.orientation);
    }

    static boolean isWindowLandscape(int screenWidthDp, int screenHeightDp, int orientation) {
        if (screenWidthDp > 0 && screenHeightDp > 0)
            return screenWidthDp > screenHeightDp;
        return orientation == Configuration.ORIENTATION_LANDSCAPE;
    }

    /** Resolve and cache the strip metrics / preference values. Cheap no-op after the first call. */
    private void ensureDimens() {
        ensureDimens(null);
    }

    /**
     * @param changedConfig the configuration being applied on a rotation, or {@code null} to ask
     *                      the activity for its last dispatched window shape.
     */
    private void ensureDimens(@Nullable Configuration changedConfig) {
        // The cached metrics depend on the window shape, so a cache hit is only valid while the
        // shape is unchanged. Keying on it also self-heals the case where the first rotation
        // arrived before this controller existed (or before its tab container was attached):
        // the controller is built later and can no longer miss that rotation's invalidation.
        final boolean landscape = mActivity.isWindowLandscape(changedConfig);
        if (mDimensCached && mDimensLandscape == landscape) return;
        mDimensCached = true;
        mDimensLandscape = landscape;
        mSingleLineMode = isSingleLineMode(landscape,
            mPrefs.getString(TermuxAppConstants.Preferences.TAB_HEIGHT_MODE,
                TermuxAppConstants.Preferences.TAB_HEIGHT_MODE_SINGLE));
        android.content.res.Resources r = mActivity.getResources();
        mTabHeightPx = Math.round(r.getDimension(mSingleLineMode
                ? R.dimen.terminal_tab_height_single
                : R.dimen.terminal_tab_height_double));
        mPadStartPx = Math.round(r.getDimension(mSingleLineMode
                ? R.dimen.terminal_tab_padding_start_single
                : R.dimen.terminal_tab_padding_start_double));
        mPadEndPx = Math.round(r.getDimension(R.dimen.terminal_tab_padding_end));
        mCloseGapPx = Math.round(r.getDimension(R.dimen.terminal_tab_close_gap));
        mCloseWidthPx = Math.round(r.getDimension(R.dimen.terminal_tab_close_size));
        mTitleMaxWidthPx = Math.round(r.getDimension(R.dimen.terminal_tab_title_max_width));
        mTabCornerRadiusPx = r.getDimension(R.dimen.terminal_tab_corner_radius);
    }

    /**
     * Drop the cached strip metrics so the next {@link #ensureDimens()} re-reads the tab-height
     * preference and the resources. Call when the tab-height mode changes or the activity
     * styling is reloaded.
     */
    public void invalidateDimens() {
        mDimensCached = false;
    }

    public TermuxSessionTabsController(TermuxActivity activity) {
        this.mActivity = activity;
        this.mPrefs = activity.getSharedPreferences(TermuxAppConstants.Preferences.FILE_NAME, android.content.Context.MODE_PRIVATE);
        this.mTabsContainer = activity.findViewById(R.id.session_tabs);
        this.mTabsScroll = activity.findViewById(R.id.session_tabs_scroll);

        // CHANGING keeps the remaining tabs gliding when one is removed. It is disabled while a
        // new tab's width is driven manually, otherwise both animations write the same bounds.
        // APPEARING/CHANGE_APPEARING stay off because they animate the new tab's width from 0 and
        // make the scrollable width unstable; startTabOpenAnimation owns that motion.
        mTabsContainer.setLayoutTransition(createTabLayoutTransition(true));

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
                        if (tab == null || tab.getParent() != mTabsContainer) return false;
                        // An open or close owns the row's width and child translations. One tab
                        // cannot be reordered, but long-press rename still must work.
                        if (isGeometryAnimationRunning()) return false;
                        if (mActivity.isTerminalPageSwitchInProgress()) return false;
                        if (Boolean.TRUE.equals(tab.getTag(R.id.session_tab_closing_tag))) return false;
                        Object sessionTag = tab.getTag(R.id.session_tab_session_tag);
                        if (!(sessionTag instanceof TerminalSession)) return false;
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
                        mEndScrollActive = false;
                        setPinRightEdge(false);
                        mPinnedTabIndex = -1;
                        mScrollSeqPending = -1;
                        cancelCentreScroll();
                        cancelScrollAnim();
                        mTabsContainer.removeCallbacks(mReleaseInactivePin);
                        mTabsScroll.removeCallbacks(mScrollRunnable);
                        SessionPagerManager pager = mActivity.getSessionPagerManager();
                        if (pager != null) pager.prepareTabReorder();
                    }

                    @Override
                    public void onDragEnded() {
                        SessionPagerManager pager = mActivity.getSessionPagerManager();
                        if (pager != null) pager.finishTabReorder();
                        // Runs before the controller clears its state, so post the title diff.
                        if (mTitleRefreshDeferred) {
                            mTabsContainer.post(TermuxSessionTabsController.this::flushDeferredTitleRefresh);
                        }
                    }

                    @Override
                    public void onRenameTab(@Nullable View tab) {
                        if (tab == null) return;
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
                        if (pager != null) pager.moveSession(fromIndex, toIndex);
                        if (service != null) updateTabs(service.getTermuxSessions());
                        mActivity.saveSessionSnapshot();
                    }
                });
        mTabTouchListener = (v, event) -> mDragController.onTouch(v, event);
    }

    private int getTabCount() {
        if (mTabsContainer == null) return 0;
        return mTabsContainer.getChildCount() - 1; // last child is the (+) button, not a tab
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

    /** True when the current tab views are bound to exactly this session sequence. */
    private boolean tabsMatchSessions(List<TermuxSession> sessions) {
        if (sessions.size() != getTabCount()) return false;
        for (int i = 0; i < sessions.size(); i++) {
            View tabView = getTabAt(i);
            if (tabView == null || sessions.get(i) == null) return false;
            if (tabView.getTag(R.id.session_tab_session_tag)
                    != sessions.get(i).getTerminalSession()) {
                return false;
            }
        }
        return true;
    }

    /** Abort a tab drag on lifecycle pause or a settings change. */
    public void cancelDrag() {
        mDragController.cancel();
    }

    @Nullable
    private View getTabAt(int index) {
        if (mTabsContainer == null) return null;
        return mTabsContainer.getChildAt(index);
    }

    /** Re-apply height, max-lines, side padding and title layout to existing tabs. */
    public void applyTabHeightMode() {
        applyTabHeightMode(null);
    }

    /**
     * @param changedConfig the configuration being applied on a rotation, or {@code null} to read
     *                      the activity's own configuration.
     */
    public void applyTabHeightMode(@Nullable Configuration changedConfig) {
        if (mTabsContainer == null) return;
        // A geometry change under a drag would invalidate the slots the finger is using.
        mDragController.cancel();
        // The tab-height preference or the orientation just changed — the cached metrics are stale.
        invalidateDimens();
        ensureDimens(changedConfig);
        final int heightPx = mTabHeightPx;
        final boolean singleLine = mSingleLineMode;
        for (int i = 0, n = getTabCount(); i < n; i++) {
            View tabView = getTabAt(i);
            if (tabView == null) continue;
            applyTabHeight(tabView, heightPx);
            TabRenderState state = getRenderState(tabView);
            boolean closeVisible = state.closeButton != null
                    && state.closeButton.getVisibility() == View.VISIBLE;
            applyTabSidePadding(tabView, state, closeVisible);
            if (state.titleView != null) {
                // Keep the per-tab cache in step with the view instead of invalidating it.
                // A recreated state has no full title, so applyTitleLayout() would return early
                // and the previous mode's one-line/two-line text would stay inside a pill of the
                // new height until some unrelated title refresh happened to run.
                final int maxLines = singleLine ? 1 : 2;
                if (state.maxLines != maxLines) {
                    state.maxLines = maxLines;
                    state.titleView.setMaxLines(maxLines);
                }
                // The full title survives only in the state. Recover it from the accessibility
                // description if a state was recreated elsewhere, so the title is re-wrapped
                // for the new line count instead of keeping the old render.
                if (state.title == null && state.titleView.getContentDescription() != null) {
                    state.title = state.titleView.getContentDescription().toString();
                }
                applyTitleLayout(state, closeVisible);
            }
        }
    }

    /** Apply a tab's pixel height, touching the layout params only when it actually changes. */
    private static void applyTabHeight(@androidx.annotation.NonNull View tabView, int heightPx) {
        ViewGroup.LayoutParams lp = tabView.getLayoutParams();
        if (lp == null || lp.height == heightPx) return;
        lp.height = heightPx;
        tabView.setLayoutParams(lp);
    }

    /** Apply start/end insets; inactive tabs mirror the start inset on the end. */
    private void applyTabSidePadding(View tabView, TabRenderState state, boolean closeVisible) {
        ensureDimens();
        final int desiredPadStart = mPadStartPx;
        final int desiredPadEnd = closeVisible ? mPadEndPx : desiredPadStart;
        if (state.padStart == desiredPadStart && state.padEnd == desiredPadEnd) return;
        state.padStart = desiredPadStart;
        state.padEnd = desiredPadEnd;
        tabView.setPaddingRelative(desiredPadStart, tabView.getPaddingTop(),
                desiredPadEnd, tabView.getPaddingBottom());
    }

    public void updateTabs(List<TermuxSession> sessions) {
        if (mTabsContainer == null) return;
        if (mOverviewClosingFrozen) {
            // Keep the last model for one reconciliation after the overlay is gone. The strip
            // itself is already in the final state the closing snapshot captured.
            deferFrozenSessions(sessions);
            return;
        }

        // The add-tab button is the LAST child of mTabsContainer, so the real
        // session count is always childCount - 1.
        final int sessionCount = mTabsContainer.getChildCount() - 1;
        final int newCount = sessions.size();

        // Defer cosmetic updates for the same session order. A structural change aborts the drag;
        // the pager sync that follows owns re-enabling it.
        if (mDragController.isActive()) {
            if (tabsMatchSessions(sessions)) return;
            mDragController.cancelForModelChange();
        }
        mTitleRefreshDeferred = false;

        TerminalSession currentSession = mActivity.getCurrentSession();
        int currentSessionIndex = indexOfCurrentSession(sessions, currentSession);

        if (mAwaitingSelectedNewTab && newCount > sessionCount) {
            mExpectedSelectedTabIndex = newCount - 1;
            mAwaitingSelectedNewTab = false;
        }
        if (mExpectedSelectedTabIndex >= newCount) {
            resetExpectedSelectedNewTab();
        }
        // The UI add path appends the session before the pager selects it. Lay the new tab out
        // as the current one right away so it opens once, to the width that includes the close
        // button, instead of expanding to the inactive width and then animating again.
        final int selectedIndexForLayout = mExpectedSelectedTabIndex >= 0
                ? mExpectedSelectedTabIndex : currentSessionIndex;

        // Restored tabs appear at full width; later adds expand from 0.
        final boolean animateOpen = newCount > sessionCount && mBuilt;
        List<View> openingTabs = animateOpen ? new java.util.ArrayList<>(newCount - sessionCount) : null;

        if (newCount > sessionCount) {
            if (animateOpen) {
                // Pin before the first width change so the new tab pushes the others left
                // instead of pushing the (+) button off-screen.
                mTabsContainer.removeCallbacks(mReleaseInactivePin);
                setPinRightEdge(true);
                mPinnedTabIndex = newCount - 1;
            }
            for (int i = sessionCount; i < newCount; i++) {
                TermuxSession termuxSession = sessions.get(i);
                View tabView = createTabView(termuxSession, i, i == selectedIndexForLayout);
                if (animateOpen) {
                    ViewGroup.LayoutParams lp = tabView.getLayoutParams();
                    lp.width = 0;
                    tabView.setLayoutParams(lp);
                    openingTabs.add(tabView);
                }
                mTabsContainer.addView(tabView, mTabsContainer.getChildCount() - 1);
            }
        } else if (newCount < sessionCount) {
            for (int i = newCount; i < sessionCount; i++) {
                cancelTabOpenAnimation(getTabAt(i));
            }
            mTabsContainer.removeViews(newCount, sessionCount - newCount);
            // A close invalidates the pin left by an earlier add.
            mEndScrollActive = false;
            setPinRightEdge(false);
            mPinnedTabIndex = -1;
            resetExpectedSelectedNewTab();
        }

        // Update titles, colors and selection state on ALL tabs in-place.
        // This covers the equal-count case (no structural change) and also syncs the
        // newly-added tabs above. No removeAllViews(), so the HorizontalScrollView keeps
        // its current scrollX. Skips the add button (last child).
        populateAllTabs(sessions, selectedIndexForLayout);

        // Cold start centres the restored tab. A user add pins the right edge instead, so the
        // open animation below keeps the (+) button on-screen.
        mCurrentSessionIndex = selectedIndexForLayout;
        if (!mBuilt) {
            // Geometry is only valid after layout; requestCentreScroll measures after a delay.
            requestCentreScroll(selectedIndexForLayout);
            mBuilt = true;
        } else if (newCount > sessionCount) {
            // Both add paths (button and right-swipe) land here.
            scrollStripToEnd();
        } else if (selectedIndexForLayout >= 0) {
            // Title-only updates must not recentre; while pinned, even the minimal clamp would
            // pull the strip off the right edge.
            if (!mEndScrollActive && !mPinRightEdge) clampActiveTabVisibleWhenLive();
        }

        // Start after populateAllTabs() so the target width uses the final title.
        if (openingTabs != null) {
            for (int i = 0; i < openingTabs.size(); i++) startTabOpenAnimation(openingTabs.get(i));
        }

        // Hide the (+) add-tab button once the terminal session limit is reached,
        // and restore it whenever a slot frees up (a tab is closed).
        updateAddButtonVisibility(sessions.size());
    }

    /**
     * Cosmetic-only refresh for high-frequency title updates (OSC spinners/progress): re-applies
     * labels/colours of the EXISTING tabs via the populateTabView diff. Never structural: if the
     * session and view counts disagree (concurrent add/remove during the close animation), it
     * returns and lets {@link #updateTabs} reconcile — structurally touching a mid-collapse tab
     * would re-add it. Does NOT scroll: only {@link #clampActiveTabVisible()} keeps the active
     * tab revealed, and the pager/session snapshot are untouched.
     */
    public void refreshTabAppearance(List<TermuxSession> sessions) {
        if (mTabsContainer == null) return;
        if (mOverviewClosingFrozen) {
            deferFrozenSessions(sessions);
            return;
        }
        // A title change can resize a tab; defer it until the drag releases the strip.
        if (mDragController.isActive()) {
            mTitleRefreshDeferred = true;
            return;
        }
        if (sessions.size() != getTabCount()) return;
        mTitleRefreshDeferred = false;
        TerminalSession currentSession = mActivity.getCurrentSession();
        int currentSessionIndex = indexOfCurrentSession(sessions, currentSession);
        if (mExpectedSelectedTabIndex >= 0 && mExpectedSelectedTabIndex < sessions.size()) {
            currentSessionIndex = mExpectedSelectedTabIndex;
        }
        if (currentSessionIndex >= 0) mCurrentSessionIndex = currentSessionIndex;
        populateAllTabs(sessions, currentSessionIndex);
        clampActiveTabVisibleWhenLive();
    }

    /** Replay a title refresh that arrived while a drag owned the strip. */
    private void flushDeferredTitleRefresh() {
        if (!mTitleRefreshDeferred || mDragController.isActive()) return;
        mTitleRefreshDeferred = false;
        TermuxService service = mActivity.getTermuxService();
        if (service != null) refreshTabAppearance(service.getTermuxSessions());
    }

    /** Populate/refresh every existing tab in place (skips the add button and closing tabs). */
    private void populateAllTabs(List<TermuxSession> sessions, int currentSessionIndex) {
        final int tabCount = getTabCount();
        final int sessionCount = sessions.size();
        for (int i = 0; i < tabCount && i < sessionCount; i++) {
            View tabView = getTabAt(i);
            if (tabView == null) continue;
            // Never disturb a tab playing its close animation.
            if (Boolean.TRUE.equals(tabView.getTag(R.id.session_tab_closing_tag))) continue;
            populateTabView(tabView, sessions.get(i), i, i == currentSessionIndex);
        }
    }

    /**
     * Scrolls the minimum distance needed to reveal the active tab. Never recentres, and does
     * nothing while the right edge is pinned or the pager is moving.
     */
    private void clampActiveTabVisible() {
        if (!isStripReady()) return;
        if (mEndScrollActive || mPinRightEdge) return;
        if (mActivity.isTerminalPageSwitchInProgress()) return;
        // A CHANGING transition has measured widths ahead of laid-out child bounds. Scrolling
        // from that mix moves the strip to a position that is about to change again.
        if (mTabsScroll instanceof ElasticHorizontalScrollView) {
            ElasticHorizontalScrollView scroll = (ElasticHorizontalScrollView) mTabsScroll;
            if (!scroll.isLayoutLive() || scroll.isContentFitted()) return;
        }
        final int idx = mCurrentSessionIndex;
        if (idx < 0 || idx >= mTabsContainer.getChildCount() - 1) return;
        final View tabView = mTabsContainer.getChildAt(idx);
        if (tabView == null) return;
        final int viewport = mTabsScroll.getWidth();
        if (viewport <= 0) return;
        final int scrollX = mTabsScroll.getScrollX();
        final int maxScroll = Math.max(0, mTabsContainer.getWidth() - viewport);
        int target = scrollX;
        if (tabView.getLeft() < scrollX) {
            target = tabView.getLeft();                          // clipped on the left
        } else if (tabView.getRight() > scrollX + viewport) {
            target = tabView.getRight() - viewport;              // clipped on the right
        }
        target = Math.max(0, Math.min(target, maxScroll));
        if (target != scrollX) mTabsScroll.scrollTo(target, 0);
    }

    /**
     * Run the active-tab clamp on the first frame whose tab geometry is live.
     *
     * <p>A title update can land while CHANGING is still animating the row; clamping then would
     * scroll against child bounds that are still in motion, and simply skipping the clamp would
     * leave the active tab clipped until some unrelated update.</p>
     */
    private void clampActiveTabVisibleWhenLive() {
        if (!isStripReady()) return;
        if (isTabLayoutLive()) {
            clampActiveTabVisible();
            return;
        }
        if (mClampScheduled) return;
        mClampScheduled = true;
        runWhenTabLayoutLive(() -> {
            mClampScheduled = false;
            clampActiveTabVisible();
        }, () -> mClampScheduled = false);
    }

    /** True when the strip's measured and laid-out geometry agree and no row transition is live. */
    private boolean isTabLayoutLive() {
        if (mTabsContainer != null) {
            LayoutTransition transition = mTabsContainer.getLayoutTransition();
            if (transition != null && transition.isRunning()) return false;
        }
        if (!(mTabsScroll instanceof ElasticHorizontalScrollView)) return true;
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
                        if (ran[0]) return true;
                        if (!isTabLayoutLive()) return true;
                        ran[0] = true;
                        if (observer.isAlive()) observer.removeOnPreDrawListener(this);
                        action.run();
                        return true;
                    }
                };
        observer.addOnPreDrawListener(listener);
        mTabsContainer.postDelayed(() -> {
            if (ran[0]) return;
            ran[0] = true;
            if (observer.isAlive()) observer.removeOnPreDrawListener(listener);
            if (onTimeout != null) onTimeout.run();
        }, TermuxAppConstants.TabStrip.REFLOW_DURATION_MS + 100L);
    }

    /**
     * Show or hide the trailing (+) add-tab button based on the number of open sessions.
     * Once {@link TermuxAppConstants#MAX_SESSIONS} is reached there is
     * nothing left to add, so the button is hidden; it reappears as soon as a slot frees up.
     */
    public void updateAddButtonVisibility(int sessionCount) {
        if (mTabsContainer == null) return;
        if (mOverviewClosingFrozen) {
            mFrozenAddButtonDirty = true;
            mFrozenAddButtonCount = sessionCount;
            return;
        }
        View addBtn = mTabsContainer.findViewById(R.id.new_session_tab_button);
        if (addBtn == null) return;
        // GONE releases the button's width and margin. If it hides while pinned, the layout
        // listener re-anchors scrollX on the next pass.
        addBtn.setVisibility(sessionCount >= TermuxAppConstants.MAX_SESSIONS
                ? View.GONE : View.VISIBLE);
    }

    /** Inflate a brand-new tab view and populate it (this method calls populateTabView itself). */
    private View createTabView(TermuxSession termuxSession, int position, boolean isSelected) {
        LayoutInflater inflater = LayoutInflater.from(mActivity);
        View tabView = inflater.inflate(R.layout.item_session_tab, mTabsContainer, false);

        // Apply the configured tab height (compact single-line vs tall two-line).
        ensureDimens();
        applyTabHeight(tabView, mTabHeightPx);

        // populateTabView() binds the click listeners itself; setting them here would be
        // immediately overwritten anyway.
        populateTabView(tabView, termuxSession, position, isSelected);
        return tabView;
    }

    private static final int TAB_OPEN_DURATION_MS = 300;

    /**
     * Expands a new tab from width 0 to its natural width. The pin makes the other tabs slide
     * left while the (+) button stays fixed.
     *
     * <p>The target is measured with UNSPECIFIED width because the container measures its
     * wrap_content children the same way. WRAP_CONTENT is restored at the end so a later OSC
     * title can resize the tab; the layout listener re-pins if the width changes.
     */
    private void startTabOpenAnimation(final View tabView) {
        if (tabView == null || mTabsContainer == null) return;
        ensureDimens();
        final ViewGroup.LayoutParams lp = tabView.getLayoutParams();
        if (lp == null) return;

        final int widthSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
        final int heightSpec = View.MeasureSpec.makeMeasureSpec(mTabHeightPx,
                View.MeasureSpec.EXACTLY);
        tabView.measure(widthSpec, heightSpec);
        final int targetWidth = tabView.getMeasuredWidth();
        if (targetWidth <= 0) {
            lp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
            tabView.setLayoutParams(lp);
            return;
        }

        // The title is measured once at the width it will have after the expansion. During the
        // animation its layout width stays fixed, so the growing tab only clips it; the text is
        // never re-wrapped or re-truncated frame by frame. The title also fades in from fully
        // transparent in step with the width.
        final TabRenderState state = getRenderState(tabView);
        final TextView titleView = state.titleView;
        if (titleView != null) {
            final ViewGroup.LayoutParams titleLp = titleView.getLayoutParams();
            if (titleLp != null) {
                titleLp.width = titleView.getMeasuredWidth();
                titleView.setLayoutParams(titleLp);
            }
            titleView.setAlpha(0f);
        }

        // Our per-frame width writes drive the reflow. CHANGING would animate the same bounds
        // and make the tab lag behind the pin. The coordinator gives a running open priority
        // over any fitted close's heir transition.
        mOpenAnimationsRunning++;
        syncCloseGeometry();

        android.animation.ValueAnimator anim =
                android.animation.ValueAnimator.ofInt(0, targetWidth);
        anim.setDuration(TAB_OPEN_DURATION_MS);
        anim.setInterpolator(new AccelerateDecelerateInterpolator());
        anim.addUpdateListener(animation -> {
            if (tabView.getParent() != mTabsContainer) return;
            lp.width = (Integer) animation.getAnimatedValue();
            tabView.setLayoutParams(lp);
            if (titleView != null) {
                titleView.setAlpha(animation.getAnimatedFraction());
            }
        });
        anim.addListener(new AnimatorListenerAdapter() {
            private boolean mFinished;

            @Override
            public void onAnimationEnd(Animator animation) {
                if (mFinished) return;
                mFinished = true;
                if (tabView.getTag(R.id.session_tab_open_anim_tag) == animation) {
                    tabView.setTag(R.id.session_tab_open_anim_tag, null);
                    restoreOpenTitle(tabView);
                    if (tabView.getParent() == mTabsContainer) {
                        lp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
                        tabView.setLayoutParams(lp);
                    }
                }
                onTabOpenAnimationEnded();
                if (mOpenAnimationsRunning == 0 && mTabsContainer != null) {
                    // Let the pager settle before deciding whether the added tab became active.
                    mTabsContainer.removeCallbacks(mReleaseInactivePin);
                    mTabsContainer.postDelayed(mReleaseInactivePin, PIN_RELEASE_CHECK_DELAY_MS);
                }
            }
        });
        tabView.setTag(R.id.session_tab_open_anim_tag, anim);
        // The session-list notification that creates this tab runs a large synchronous block:
        // adapter rebuild, pager landing, IME reconciliation. Starting the animation clock here
        // lets it elapse before the first frame is drawn, so at normal speed the tab can jump
        // straight to its final width (the 10x-animator-scale test hides this because the clock
        // is ten times longer). Start on the next frame, after that block has returned and the
        // tab has been laid out at width 0.
        tabView.postOnAnimation(() -> {
            if (tabView.getTag(R.id.session_tab_open_anim_tag) == anim
                    && tabView.getParent() == mTabsContainer) {
                anim.start();
            }
        });
    }

    /** Restore the title's final layout and opacity after its tab has finished expanding. */
    private void restoreOpenTitle(View tabView) {
        TabRenderState state = getRenderState(tabView);
        if (state.titleView != null) state.titleView.setAlpha(1f);
        if (state.title == null) return;
        boolean closeVisible = state.closeButton != null
                && state.closeButton.getVisibility() == View.VISIBLE;
        applyTitleLayout(state, closeVisible);
    }

    /** True while this tab's width is being driven by its open animation. */
    private static boolean isTabOpenAnimating(@Nullable View tabView) {
        return tabView != null
                && tabView.getTag(R.id.session_tab_open_anim_tag) instanceof Animator;
    }

    /**
     * Stops an open animation before the tab is collapsed or removed. Listeners are detached
     * first so the end callback cannot reset the width of a view that is leaving.
     */
    private void cancelTabOpenAnimation(@Nullable View tabView) {
        if (tabView == null) return;
        Object tag = tabView.getTag(R.id.session_tab_open_anim_tag);
        if (!(tag instanceof Animator)) return;
        tabView.setTag(R.id.session_tab_open_anim_tag, null);
        Animator anim = (Animator) tag;
        if (anim instanceof android.animation.ValueAnimator) {
            ((android.animation.ValueAnimator) anim).removeAllUpdateListeners();
        }
        anim.removeAllListeners();
        anim.cancel();
        restoreOpenTitle(tabView);
        onTabOpenAnimationEnded();
    }

    private void onTabOpenAnimationEnded() {
        if (mOpenAnimationsRunning > 0) mOpenAnimationsRunning--;
        if (mOpenAnimationsRunning == 0) {
            // The opening tab has reached its final width. A selection that already landed stays
            // guarded only until this point, so a late stale pager callback cannot undo it.
            if (mExpectedSelectionApplied) {
                resetExpectedSelectedNewTab();
            }
        }
        syncCloseGeometry();
    }

    /**
     * Drops the pin when a tab was added in the background (KEEP_CURRENT_SESSION) and the user
     * stayed on another tab. Foreground adds keep it because the pager selects the new tab.
     */
    private void releasePinIfPinnedTabInactive() {
        if (!mPinRightEdge || mOpenAnimationsRunning > 0) return;
        if (mPinnedTabIndex < 0 || mCurrentSessionIndex == mPinnedTabIndex) return;
        // The pager may still be settling towards the new tab.
        if (mActivity.isTerminalPageSwitchInProgress()) return;
        setPinRightEdge(false);
        mPinnedTabIndex = -1;
        mEndScrollActive = false;
        clampActiveTabVisibleWhenLive();
    }

    /**
     * Build the tab row's only layout transition.
     *
     * <p>APPEARING/CHANGE_APPEARING stay off because they animate a new tab's width from 0 and
     * make the scrollable width unstable; {@link #startTabOpenAnimation} owns that motion.
     * DISAPPEARING/CHANGE_DISAPPEARING stay off because the close paths remove a tab only after
     * its width has already been driven to zero.</p>
     */
    private static LayoutTransition createTabLayoutTransition(boolean changingEnabled) {
        LayoutTransition transition = new LayoutTransition();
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
        transition.setInterpolator(LayoutTransition.CHANGING,
                new AccelerateDecelerateInterpolator());
        return transition;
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
    private void setChangingTransitionEnabled(boolean enabled) {
        if (mTabsContainer == null) return;
        if (enabled && (mOverviewClosingFrozen || isGeometryAnimationRunning())) return;
        LayoutTransition transition = mTabsContainer.getLayoutTransition();
        if (transition == null) {
            mTabsContainer.setLayoutTransition(createTabLayoutTransition(enabled));
            return;
        }
        if (enabled) {
            transition.enableTransitionType(LayoutTransition.CHANGING);
            return;
        }
        transition.disableTransitionType(LayoutTransition.CHANGING);
        if (!transition.isChangingLayout()) return;
        mTabsContainer.setLayoutTransition(null);
        mTabsContainer.setLayoutTransition(createTabLayoutTransition(false));
        // cancel() leaves the children at their mid-transition bounds. The fresh transition has
        // CHANGING off, so this layout lands them at the real final bounds instead of freezing
        // the snapshot (or the next width frame) on an intermediate frame.
        mTabsContainer.requestLayout();
    }

    /** Enable CHANGING without replacing the transition, so an in-flight heir animation lives. */
    private void enableChangingTypeOnly() {
        if (mTabsContainer == null) return;
        LayoutTransition transition = mTabsContainer.getLayoutTransition();
        if (transition == null) {
            mTabsContainer.setLayoutTransition(createTabLayoutTransition(true));
            return;
        }
        transition.enableTransitionType(LayoutTransition.CHANGING);
    }

    /** Disable CHANGING without cancelling an in-flight heir animation. */
    private void disableChangingTypeOnly() {
        if (mTabsContainer == null) return;
        LayoutTransition transition = mTabsContainer.getLayoutTransition();
        if (transition == null) {
            mTabsContainer.setLayoutTransition(createTabLayoutTransition(false));
            return;
        }
        transition.disableTransitionType(LayoutTransition.CHANGING);
    }

    /** True while any close transaction is in flight. */
    private boolean isClosing() {
        return !mCloseRuns.isEmpty();
    }

    /** True while at least one close drives a tab width frame by frame. */
    private boolean hasWidthClose() {
        for (int i = 0, n = mCloseRuns.size(); i < n; i++) {
            if (mCloseRuns.get(i).mode == CloseMode.WIDTH_COLLAPSE) return true;
        }
        return false;
    }

    /** True while at least one fitted, centred close is in flight. */
    private boolean hasFittedClose() {
        for (int i = 0, n = mCloseRuns.size(); i < n; i++) {
            if (mCloseRuns.get(i).mode == CloseMode.FITTED_CENTERED) return true;
        }
        return false;
    }

    /** True while a fitted close is animating its heir's selection width. */
    private boolean hasHeirTransitionActive() {
        for (int i = 0, n = mCloseRuns.size(); i < n; i++) {
            if (mCloseRuns.get(i).heirTransitionActive) return true;
        }
        return false;
    }

    /** A replaced transition cancels every heir animation; drop their flags with it. */
    private void clearHeirTransitions() {
        for (int i = 0, n = mCloseRuns.size(); i < n; i++) {
            mCloseRuns.get(i).heirTransitionActive = false;
        }
    }

    /** True while any open or close owns the row's width/geometry. */
    private boolean isGeometryAnimationRunning() {
        return mOpenAnimationsRunning > 0 || isClosing();
    }

    /**
     * True while a caller is writing a tab width every frame. The centring offset belongs to that
     * same motion and must not run a second glide behind it.
     */
    private boolean isManualWidthAnimationRunning() {
        return mOpenAnimationsRunning > 0 || hasWidthClose();
    }

    private void updateCenterTracking() {
        if (mTabsScroll instanceof ElasticHorizontalScrollView) {
            ((ElasticHorizontalScrollView) mTabsScroll)
                    .setCenterTracksContentWidth(isManualWidthAnimationRunning());
        }
    }

    /**
     * The single owner of CHANGING and centring policy for all close transactions.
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
        final boolean widthOwner = mOpenAnimationsRunning > 0 || hasWidthClose();
        final TabClosePolicy.ChangingAction action = TabClosePolicy.changingAction(
                mOverviewClosingFrozen, widthOwner, hasHeirTransitionActive(), hasFittedClose());
        switch (action) {
            case DISABLE_REPLACE:
                clearHeirTransitions();
                setChangingTransitionEnabled(false);
                break;
            case DISABLE_TYPE_ONLY:
                disableChangingTypeOnly();
                break;
            case ENABLE_TYPE_ONLY:
                enableChangingTypeOnly();
                break;
            case ENABLE:
                setChangingTransitionEnabled(true);
                break;
        }
        updateCenterTracking();
    }

    /**
     * Populate/refresh an existing tab (title, colours, selection, close visibility) and rebind
     * click listeners to the current session. Every attribute goes through the per-tab
     * {@link TabRenderState} cache, so a repeat call with unchanged values is a pure no-op —
     * this is what keeps 10-30 Hz OSC title animations off the measure/layout path.
     *
     * <p>Listeners re-attach only when the session mapped to this view changed: updateTabs()
     * reuses views by position, so after a middle close the views shift down — without
     * rebinding, the old closure would still reference the dead session.
     */
    private void populateTabView(View tabView, TermuxSession termuxSession, int position, boolean isSelected) {
        ensureDimens();
        // The window shape can change between two populate passes (a bubble resize has no
        // configuration callback). ensureDimens() then flips mSingleLineMode / mTabHeightPx;
        // re-assert the height here so a tab can never keep the previous mode's pill height
        // while its title is re-wrapped for the new line count.
        applyTabHeight(tabView, mTabHeightPx);
        final boolean freshState = tabView.getTag(R.id.session_tab_render_state_tag) == null;
        TabRenderState state = getRenderState(tabView);
        // Resolved once, in the TabRenderState constructor — never findViewById again.
        final TextView titleView = state.titleView;
        final ImageButton closeButton = state.closeButton;
        if (titleView == null) return;

        TerminalSession terminalSession = termuxSession.getTerminalSession();

        // (Re)bind the session reference and the click listeners only when the session mapped
        // to this view changed (structural reuse after a middle tab closed). Keeps the
        // stale-closure fix without allocating three lambdas per tab per animation frame.
        if (freshState || state.session != terminalSession) {
            state.session = terminalSession;
            // Bind the session reference onto the view so closeSession() can locate the exact
            // tab to animate without relying on positional index (which shifts as other tabs
            // open/close).
            tabView.setTag(R.id.session_tab_session_tag, terminalSession);
            // Instant switch (animate=false): the pager jumps straight to the target page with
            // no smooth scroll, so no intermediate onPageScrolled events scroll the tab strip
            // through or highlight the in-between tabs. The clicked tab activates immediately.
            tabView.setOnClickListener(v -> {
                if (terminalSession != null)
                    mActivity.getTermuxTerminalSessionClient().setCurrentSession(terminalSession, false, false);
            });
            // The drag controller owns long-press. Keep rename available to accessibility services.
            tabView.setOnLongClickListener(null);
            tabView.setOnTouchListener(mTabTouchListener);
            ViewCompat.replaceAccessibilityAction(tabView,
                    AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_LONG_CLICK,
                    mActivity.getString(R.string.title_rename_session),
                    (view, arguments) -> {
                        if (terminalSession != null)
                            mActivity.getTermuxTerminalSessionClient().renameSession(terminalSession);
                        return true;
                    });
            if (closeButton != null) {
                closeButton.setOnClickListener(v -> {
                    if (terminalSession != null)
                        closeSession(terminalSession);
                });
            }
        }

        // Max lines (single-line or two-line mode): apply only on change — setMaxLines()
        // requests a relayout unconditionally.
        boolean linesChanged = false;
        int desiredMaxLines = mSingleLineMode ? 1 : 2;
        if (state.maxLines != desiredMaxLines) {
            state.maxLines = desiredMaxLines;
            titleView.setMaxLines(desiredMaxLines);
            linesChanged = true;
        }

        final boolean selectionChanged = state.selected != isSelected;
        // GONE lets the title use the close button's footprint.
        boolean closeVisibilityChanged = false;
        if (closeButton != null) {
            int desiredVisibility = isSelected ? View.VISIBLE : View.GONE;
            closeVisibilityChanged = closeButton.getVisibility() != desiredVisibility;
            if (closeVisibilityChanged) closeButton.setVisibility(desiredVisibility);
        }

        applyTabSidePadding(tabView, state, isSelected && closeButton != null);

        if (terminalSession != null) {
            String name = terminalSession.mSessionName;
            String title = terminalSession.getTitle();

            String displayTitle = SessionTitleUtils.resolveDisplayName(mActivity, name, title);

            // The state keeps the full title; applyTitleLayout() builds the visible prefix.
            boolean titleChanged = !TextUtils.equals(state.title, displayTitle);
            if (titleChanged) state.title = displayTitle;

            if (titleChanged || linesChanged || selectionChanged || closeVisibilityChanged
                    || state.maxWidthApplied < 0) {
                applyTitleLayout(state, isSelected && closeButton != null);
            }

            // Text colour, close tint and strike-through derive solely from (running, exit).
            boolean sessionRunning = terminalSession.isRunning();
            int exitStatus = terminalSession.getExitStatus();
            boolean isErrorTab = !sessionRunning && exitStatus != 0;
            tabView.setTag(R.id.session_tab_error_tag, isErrorTab);
            // The colour also depends on the scheme's text colour, so a scheme change must be
            // part of the diff — otherwise the (no longer invalidated) cache would keep the
            // previous scheme's colour forever.
            if (freshState || state.running != sessionRunning
                    || state.exitStatus != exitStatus || state.errorColor != isErrorTab
                    || state.textColorApplied != mSchemeTextColor) {
                state.running = sessionRunning;
                state.exitStatus = exitStatus;
                state.errorColor = isErrorTab;
                state.textColorApplied = mSchemeTextColor;
                // Red for finished-with-error sessions, otherwise scheme foreground.
                if (isErrorTab) {
                    int errorColor = androidx.core.content.ContextCompat.getColor(
                        mActivity, com.termux.shared.R.color.terminal_tab_text_error);
                    titleView.setTextColor(errorColor);
                } else if (mSchemeApplied) {
                    titleView.setTextColor(mSchemeTextColor);
                }
                // Close-icon colour from the scheme.
                if (closeButton != null && mSchemeApplied) {
                    closeButton.setColorFilter(mSchemeTextColor, android.graphics.PorterDuff.Mode.SRC_ATOP);
                }
                // Strike through for finished sessions.
                SessionAppearanceUtils.applyFinishedSessionStyling(titleView, sessionRunning,
                        exitStatus,
                        androidx.core.content.ContextCompat.getColor(mActivity, com.termux.shared.R.color.terminal_tab_text_error),
                        mSchemeTextColor);
            }
        }

        // Selection state: apply only on change (setSelected invalidates + re-renders).
        if (selectionChanged) {
            state.selected = isSelected;
            tabView.setSelected(isSelected);
        }

        // Translucent background matching the signal panel: apply only when the target colour
        // differs from the cached one (setBackground allocates a new drawable every call).
        // Skipped mid-page-switch so the blend painted by onPageScrolled() is not snapped back
        // to a solid colour during the swipe (resetPageSelection re-asserts the clean state).
        if (mSchemeApplied && !mActivity.isTerminalPageSwitchInProgress()) {
            int desiredBg = isSelected ? mSchemeBgActive : mSchemeBg;
            setTabBackground(tabView, desiredBg, isSelected ? 1f : 0f);
        }
    }

    /**
     * Result of measuring how much of a tab title fits at a given width. Package-private so the
     * overview card can reuse the strip's exact truncation and fade.
     */
    static final class TitleRender {
        final CharSequence text;
        final boolean truncated;

        TitleRender(CharSequence text, boolean truncated) {
            this.text = text;
            this.truncated = truncated;
        }
    }

    /**
     * Removes a truncation marker that another program appended to the title before Termux saw
     * it. OpenCode, for example, caps its OSC title at 40 characters and appends an ellipsis.
     * The strip and the overview draw their own alpha fade, so that literal marker would
     * otherwise be the only truncation style the user sees — and a wide overview card may show
     * it untouched because the already-shortened title fits there.
     *
     * <p>Whitespace before the marker is removed with it, so the fade lands on the last real
     * letter. Returns {@code text} unchanged when there is no marker.</p>
     */
    @androidx.annotation.NonNull
    static String stripTrailingTruncationMarker(@Nullable String text) {
        if (text == null || text.isEmpty()) return text == null ? "" : text;
        int end = text.length();
        while (end > 0 && Character.isWhitespace(text.charAt(end - 1))) end--;
        final boolean unicodeEllipsis = end > 0 && text.charAt(end - 1) == '\u2026';
        final boolean asciiEllipsis = end >= 3
                && text.charAt(end - 1) == '.'
                && text.charAt(end - 2) == '.'
                && text.charAt(end - 3) == '.';
        if (!unicodeEllipsis && !asciiEllipsis) return text;
        end -= unicodeEllipsis ? 1 : 3;
        while (end > 0 && Character.isWhitespace(text.charAt(end - 1))) end--;
        return text.substring(0, end);
    }

    /** Fades the tail of an already visible title without changing its width decision. */
    @androidx.annotation.NonNull
    private static TitleRender fadeTail(String text, boolean truncated) {
        final TitleRender faded = buildFadedTitle(text, text.length());
        return new TitleRender(faded.text, truncated);
    }

    /**
     * Returns the visible title prefix, with its last three visible code points faded if
     * truncated.
     *
     * <p>Package-private and static so the overview card title uses exactly the strip's wrapping
     * and fade rules for both single-line and two-line modes.</p>
     */
    @androidx.annotation.NonNull
    static TitleRender renderTitle(TextView tv, String text, int maxWidthPx) {
        return renderTitle(tv, text, maxWidthPx, maxWidthPx);
    }

    /**
     * Generic END-mode renderer shared with {@link FadeTextView}. Unlike
     * {@link #renderTitle}, it does not strip an upstream truncation marker: history messages
     * and directory paths are plain content.
     */
    @androidx.annotation.NonNull
    static TitleRender renderFadedText(@androidx.annotation.NonNull TextView tv,
                                       @androidx.annotation.NonNull String text,
                                       int maxWidthPx, int maxLines) {
        if (text.isEmpty() || maxWidthPx <= 0 || maxLines <= 0) {
            return new TitleRender(text, false);
        }
        final int safeWidth = Math.max(1, maxWidthPx);
        // Generic faded text keeps the platform's word-aware wrapping. Tab titles below use
        // character wrapping so their visual line breaks do not change with word lengths.
        return renderLines(tv, text, safeWidth, safeWidth, maxLines, false);
    }

    /**
     * Single entry point for every title. {@code firstLineWidthPx} is the width the first line
     * must fit in both the selected and unselected strip states; the overview passes the same
     * width twice. Single-line titles use {@code maxWidthPx} directly, as they did before the
     * renderer was unified, so hiding the close button still gives them its full reclaimed
     * width. Two-line titles break at character boundaries, ignoring word boundaries: the
     * close button then changes only the available edge, never the wrapping style. Every line
     * count uses the same line-filling loop and the same {@link #buildFadedTitle} tail, so no
     * path can fall back to a platform ellipsis.
     *
     * <p>A trailing truncation marker is treated as though this renderer had cut the title:
     * the marker is removed and the last real code points are faded. The marker does not make
     * the title claim the strip's fixed truncated width, because the remaining text may be
     * short enough to be laid out normally.</p>
     */
    @androidx.annotation.NonNull
    static TitleRender renderTitle(TextView tv, String text, int maxWidthPx,
                                   int firstLineWidthPx) {
        final String sourceText = text == null ? "" : text;
        final String source = stripTrailingTruncationMarker(sourceText);
        final boolean markedTruncated = source.length() != sourceText.length();
        if (source.isEmpty() || maxWidthPx <= 0) {
            return new TitleRender(source, false);
        }
        final boolean hardBreak = source.indexOf('\n') >= 0 || source.indexOf('\r') >= 0;
        // Short single-line titles are the common case; avoid a StaticLayout.
        if (!hardBreak && tv.getPaint().measureText(source) <= maxWidthPx) {
            return markedTruncated ? fadeTail(source, false) : new TitleRender(source, false);
        }

        int maxLines = tv.getMaxLines();
        if (maxLines <= 0) maxLines = Integer.MAX_VALUE;
        final int safeWidth = Math.max(1, maxWidthPx);
        final int safeFirstWidth = maxLines == 1
                ? safeWidth
                : Math.max(1, Math.min(firstLineWidthPx, safeWidth));
        final TitleRender render =
                renderLines(tv, source, safeWidth, safeFirstWidth, maxLines, maxLines > 1);
        if (!markedTruncated) return render;
        // The source may still fit both lines now that the marker and its preceding space are
        // gone (the overview card is wide enough); fade the tail in that case too.
        return fadeTail(render.text.toString(), render.truncated);
    }

    /**
     * Fills the title line by line. The first line uses the width shared by both strip selection
     * states; later lines use the current edge. The final visible line is measured with
     * {@link #breakTextEnd} and faded, so one-line, two-line and hard-newline titles all end in
     * the same alpha fade.
     *
     * <p>When {@code characterWrap} is true, non-final lines also use
     * {@link #breakTextEnd}. Tab titles set it for two-line mode so a close button changing the
     * available width cannot switch a title between word and character wrapping. Generic faded
     * text leaves it false and keeps normal word-aware wrapping.</p>
     */
    @androidx.annotation.NonNull
    private static TitleRender renderLines(TextView tv, String source, int maxWidthPx,
                                           int firstLineWidthPx, int maxLines,
                                           boolean characterWrap) {
        final Paint paint = tv.getPaint();
        final StringBuilder visible = new StringBuilder(source.length());
        int lineStart = 0;
        int lineIndex = 0;

        while (lineIndex < maxLines) {
            final int lineLimit = lineLimit(source, lineStart);
            final int lineWidth = lineIndex == 0 ? firstLineWidthPx : maxWidthPx;
            final int remaining = lineLimit - lineStart;
            final boolean hardBreak = lineLimit < source.length();

            if (remaining == 0) {
                if (!hardBreak) {
                    // A trailing line break does not create a visible extra line.
                    return new TitleRender(visible.toString(), false);
                }
                if (lineIndex >= maxLines - 1) {
                    return buildFadedTitle(visible.toString(), visible.length());
                }
                appendLine(visible, source, lineStart, lineStart, lineIndex);
                lineStart = skipLineBreak(source, lineLimit);
                lineIndex++;
                continue;
            }

            if (paint.measureText(source, lineStart, lineLimit) <= lineWidth) {
                appendLine(visible, source, lineStart, lineLimit, lineIndex);
                if (!hardBreak) return new TitleRender(visible.toString(), false);
                if (lineIndex >= maxLines - 1) {
                    return buildFadedTitle(visible.toString(), visible.length());
                }
                lineStart = skipLineBreak(source, lineLimit);
                lineIndex++;
                continue;
            }

            final int end = lineIndex >= maxLines - 1
                    ? breakTextEnd(paint, source, lineStart, lineLimit, lineWidth)
                    : softBreakEnd(tv, source, lineStart, lineLimit, lineWidth,
                            lineIndex == 0 ? maxWidthPx : lineWidth, characterWrap);
            final int safeEnd = end > lineStart
                    ? Math.min(end, lineLimit)
                    : Math.min(lineLimit, lineStart
                            + Character.charCount(source.codePointAt(lineStart)));
            appendLine(visible, source, lineStart, safeEnd, lineIndex);

            if (lineIndex >= maxLines - 1) {
                final boolean truncated = safeEnd < lineLimit || hardBreak;
                return truncated
                        ? buildFadedTitle(visible.toString(), visible.length())
                        : new TitleRender(visible.toString(), false);
            }

            lineStart = safeEnd;
            if (lineStart >= lineLimit) {
                lineStart = hardBreak ? skipLineBreak(source, lineLimit) : lineLimit;
            } else {
                // A soft break may leave the separating space at the start of the next line.
                while (lineStart < lineLimit
                        && Character.isWhitespace(source.charAt(lineStart))) {
                    lineStart++;
                }
            }
            lineIndex++;
        }

        return new TitleRender(visible.toString(), false);
    }

    /** Index of the next hard line break at or after {@code start}. */
    private static int lineLimit(String text, int start) {
        int index = start;
        while (index < text.length()
                && text.charAt(index) != '\n' && text.charAt(index) != '\r') {
            index++;
        }
        return index;
    }

    /** Consume one CR, LF or CRLF sequence. */
    private static int skipLineBreak(String text, int index) {
        if (index < text.length() && text.charAt(index) == '\r') {
            index++;
            if (index < text.length() && text.charAt(index) == '\n') index++;
        } else if (index < text.length() && text.charAt(index) == '\n') {
            index++;
        }
        return index;
    }

    /** Append one visible line, trimming trailing whitespace and separating lines with \n. */
    private static void appendLine(StringBuilder visible, String source, int start, int end,
                                   int lineIndex) {
        if (lineIndex > 0) visible.append('\n');
        int visibleEnd = end;
        while (visibleEnd > start && Character.isWhitespace(source.charAt(visibleEnd - 1))) {
            visibleEnd--;
        }
        visible.append(source, start, visibleEnd);
    }

    /**
     * Best soft break for a non-final line. Tab titles ask for character wrapping directly.
     * Generic faded text uses the strip's shared first-line break when this is the first line,
     * otherwise the platform's word-aware line break; character breaking is the fallback for a
     * single word wider than the target.
     */
    private static int softBreakEnd(TextView tv, String source, int start, int end,
                                    int lineWidth, int wideWidth, boolean characterWrap) {
        if (characterWrap) {
            final int charEnd = breakTextEnd(tv.getPaint(), source, start, end, lineWidth);
            if (charEnd > start) return charEnd;
            return Math.min(end, start + Character.charCount(source.codePointAt(start)));
        }
        if (start == 0 && end == source.length()) {
            final int shared = sharedFirstLineEnd(tv, source, lineWidth, wideWidth);
            if (shared > 0 && shared < end
                    && tv.getPaint().measureText(source, 0, shared) <= lineWidth) {
                return shared;
            }
        }

        final int wordEnd = wordBreakEnd(tv, source, start, end, lineWidth);
        if (wordEnd > start && wordEnd < end
                && tv.getPaint().measureText(source, start, wordEnd) <= lineWidth) {
            return wordEnd;
        }

        final int charEnd = breakTextEnd(tv.getPaint(), source, start, end, lineWidth);
        if (charEnd > start) return charEnd;
        return Math.min(end, start + Character.charCount(source.codePointAt(start)));
    }

    /** First-line break from a word-aware layout, or {@code end} when the text fits. */
    private static int wordBreakEnd(TextView tv, String source, int start, int end, int width) {
        if (end <= start) return start;
        final StaticLayout layout = buildStaticLayout(
                tv, source.substring(start, end), width, 2);
        if (layout.getLineCount() < 2) return end;
        return start + layout.getLineEnd(0);
    }

    @androidx.annotation.NonNull
    private static StaticLayout buildStaticLayout(TextView tv, CharSequence text,
                                                   int maxWidthPx, int maxLines) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            // One extra line makes overflow detectable after maxLines.
            final int layoutMaxLines = maxLines == Integer.MAX_VALUE
                    ? Integer.MAX_VALUE : maxLines + 1;
            return StaticLayout.Builder.obtain(text, 0, text.length(), tv.getPaint(), maxWidthPx)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setLineSpacing(tv.getLineSpacingExtra(), tv.getLineSpacingMultiplier())
                    .setIncludePad(tv.getIncludeFontPadding())
                    .setBreakStrategy(tv.getBreakStrategy())
                    .setHyphenationFrequency(tv.getHyphenationFrequency())
                    .setEllipsize(null)
                    .setMaxLines(layoutMaxLines)
                    .build();
        }
        return new StaticLayout(text, tv.getPaint(), maxWidthPx,
                Layout.Alignment.ALIGN_NORMAL, tv.getLineSpacingMultiplier(),
                tv.getLineSpacingExtra(), tv.getIncludeFontPadding());
    }

    /**
     * Returns the first-line break shared by both widths, or -1 when the title does not wrap.
     * Prefers the wide layout's balanced break; falls back to the narrow layout's break
     * when that prefix does not fit, and finally to character breaking for platform layout
     * implementations that refuse to wrap.
     */
    private static int sharedFirstLineEnd(TextView tv, String source, int narrowWidth,
                                          int wideWidth) {
        if (source.isEmpty() || narrowWidth <= 0) return -1;
        int maxLines = tv.getMaxLines();
        if (maxLines <= 0) maxLines = Integer.MAX_VALUE;

        final int safeWideWidth = Math.max(wideWidth, narrowWidth);
        final StaticLayout wide = buildStaticLayout(tv, source, safeWideWidth, maxLines);
        if (wide.getLineCount() >= 2 && wide.getLineMax(0) <= narrowWidth) {
            return wide.getLineEnd(0);
        }
        final StaticLayout narrow = buildStaticLayout(tv, source, narrowWidth, maxLines);
        if (narrow.getLineCount() >= 2) return narrow.getLineEnd(0);

        final int fallback = breakTextEnd(tv.getPaint(), source, 0, source.length(), narrowWidth);
        return fallback > 0 && fallback < source.length() ? fallback : -1;
    }

    /**
     * Absolute end index of the longest prefix of {@code text[start, end)} that fits
     * {@code maxWidthPx}. {@link android.graphics.Paint#breakText} is trusted when it reports a
     * partial fit; otherwise the width is verified with {@link android.graphics.Paint#measureText}
     * and a binary search. That keeps truncation working on layout shadows and platform builds
     * whose breakText returns the whole range instead of wrapping it.
     */
    private static int breakTextEnd(Paint paint, String text, int start, int end, int maxWidthPx) {
        if (start < 0) start = 0;
        if (end > text.length()) end = text.length();
        if (start >= end || maxWidthPx <= 0) return start;

        final int fit = paint.breakText(text, start, end, true, maxWidthPx, null);
        if (fit > 0 && fit < end - start) return start + fit;
        if (paint.measureText(text, start, end) <= maxWidthPx) return end;

        int low = 0;
        int high = end - start;
        while (low < high) {
            final int mid = (low + high + 1) >>> 1;
            if (paint.measureText(text, start, start + mid) <= maxWidthPx) {
                low = mid;
            } else {
                high = mid - 1;
            }
        }
        // Never expose half of a surrogate pair.
        if (low > 0 && start + low < end
                && Character.isHighSurrogate(text.charAt(start + low - 1))
                && Character.isLowSurrogate(text.charAt(start + low))) {
            low--;
        }
        return start + low;
    }

    /**
     * Builds the visible prefix with the final three visible code points progressively faded.
     * Package-private so the overview card title renders exactly like a strip title.
     */
    @androidx.annotation.NonNull
    static TitleRender buildFadedTitle(String text, int visibleEnd) {
        // Do not split a surrogate pair.
        if (visibleEnd > 0 && visibleEnd < text.length()
                && Character.isHighSurrogate(text.charAt(visibleEnd - 1))
                && Character.isLowSurrogate(text.charAt(visibleEnd))) {
            visibleEnd--;
        }
        // Fade the last actual character, not trailing whitespace.
        while (visibleEnd > 0 && Character.isWhitespace(text.charAt(visibleEnd - 1))) {
            visibleEnd--;
        }
        if (visibleEnd <= 0) return new TitleRender("", true);

        SpannableString visible = new SpannableString(text.substring(0, visibleEnd));
        // Shared with auto-complete rows and history popups: code points fade as one glyph
        // and spaces are skipped, so "... слабые м" fades "ы", "е" and "м" rather than
        // spending one of its three steps on the space.
        TextFade.fadeTail(visible, visible.length());
        return new TitleRender(visible, true);
    }

    /**
     * Lays out the title and close button. Truncated titles keep the same total width whether
     * the close button is visible or hidden.
     */
    private void applyTitleLayout(TabRenderState state, boolean closeVisible) {
        final TextView titleView = state.titleView;
        if (titleView == null || state.title == null) return;
        // While the tab is expanding, its title is frozen at the final width and must not be
        // re-measured. The open animation restores it after clearing its animator tag.
        if (isTabOpenAnimating(state.root)) return;
        ensureDimens();
        // setMaxLines() may have run since the view was inflated; re-assert the fade contract
        // after every line-count change so a platform or theme ellipsis cannot come back.
        TextFade.applyFadeContract(titleView);

        final int baseMaxWidth = mTitleMaxWidthPx;
        final int gap = mCloseGapPx;
        final int closeWidth = mCloseWidthPx;
        // The extra end inset on inactive tabs comes out of the reclaimed close footprint.
        final int activeTitleWidth = baseMaxWidth + gap;
        final int inactiveTitleWidth = activeTitleWidth + closeWidth
                - Math.max(0, mPadStartPx - mPadEndPx);

        // The base cap keeps this decision stable while the close button toggles.
        final TitleRender atBase = renderTitle(titleView, state.title, baseMaxWidth);
        final boolean titleTruncated = atBase.truncated;

        final int maxWidth;
        final int closeMargin;
        final TitleRender render;

        if (titleTruncated) {
            maxWidth = closeVisible ? activeTitleWidth : inactiveTitleWidth;
            closeMargin = 0;
            // One renderer for both line counts. The first line uses the narrower of the two
            // strip widths so selecting a tab cannot reflow it; the second line fills the
            // current edge and fades instead of ellipsizing.
            render = renderTitle(titleView, state.title, maxWidth,
                    Math.min(activeTitleWidth, inactiveTitleWidth));
        } else {
            // Same cap in both states keeps natural breaks identical.
            maxWidth = baseMaxWidth;
            closeMargin = closeVisible ? gap : 0;
            render = atBase;
        }

        if (state.maxWidthApplied != maxWidth) {
            state.maxWidthApplied = maxWidth;
            titleView.setMaxWidth(maxWidth);
        }
        if (state.closeMarginApplied != closeMargin && state.closeButton != null) {
            state.closeMarginApplied = closeMargin;
            ViewGroup.MarginLayoutParams closeLp =
                    (ViewGroup.MarginLayoutParams) state.closeButton.getLayoutParams();
            closeLp.setMarginStart(closeMargin);
            state.closeButton.setLayoutParams(closeLp);
        }
        // Exact width prevents a truncated tab from shrinking when its prefix fits early.
        final int desiredTitleWidth = titleTruncated
                ? maxWidth : ViewGroup.LayoutParams.WRAP_CONTENT;
        ViewGroup.LayoutParams titleLp = titleView.getLayoutParams();
        if (titleLp != null && titleLp.width != desiredTitleWidth) {
            titleLp.width = desiredTitleWidth;
            titleView.setLayoutParams(titleLp);
        }
        titleView.setText(render.text, TextView.BufferType.SPANNABLE);
        // Keep the full title available to screen readers.
        if (!TextUtils.equals(titleView.getContentDescription(), state.title)) {
            titleView.setContentDescription(state.title);
        }
    }

    /**
     * Close a terminal session.  Runs a short "fly away & dissolve" animation on the
     * tab being closed, then finishes the underlying session.  The neighbours to the
     * right slide into the freed space via the container's LayoutTransition.
     */
    private void closeSession(TerminalSession session) {
        if (session == null) return;

        // Find the tab view that maps to this session.
        View tabView = null;
        if (mTabsContainer != null) {
            for (int i = 0; i < getTabCount(); i++) {
                View child = getTabAt(i);
                if (child == null) continue;
                Object tag = child.getTag(R.id.session_tab_session_tag);
                if (tag == session) {
                    tabView = child;
                    break;
                }
            }
        }

        if (tabView == null) {
            // No view found (e.g. race) — just finish the session, the normal
            // updateTabs() removal will follow.
            session.finishIfRunning();
            return;
        }

        // Guard against double-closing the same tab.
        if (Boolean.TRUE.equals(tabView.getTag(R.id.session_tab_closing_tag))) return;
        tabView.setTag(R.id.session_tab_closing_tag, Boolean.TRUE);

        animateTabClose(tabView, session);
    }

    /**
     * Close a tab. A fitted, centred over-terminal strip first fades the closing tab in place and
     * only then closes the gap from both sides, so its motion never depends on the row's moving
     * left edge. Other layouts keep the original width-collapse animation, which mirrors the open
     * animation and lets the container's LayoutTransition move the neighbours.
     *
     * <p>The view is removed manually at the end (before {@link TerminalSession#finishIfRunning()}),
     * so the collapsed view never flashes back to full size: by the time updateTabs() runs the
     * child is already gone and the counts agree, so no trailing view is removed or re-shown.
     */
    private void animateTabClose(final View tabView, final TerminalSession session) {
        // An open animation may still be running and would fight the collapse.
        cancelTabOpenAnimation(tabView);

        // Disable the per-tab click while it animates out.
        tabView.setClickable(false);
        ImageButton closeBtn = tabView.findViewById(R.id.session_tab_close);
        if (closeBtn != null) closeBtn.setClickable(false);

        // Read the drawn width before changing the transition. The cancellation changes the next
        // layout, not the pixels already on screen; the chosen mode and the first frame use the
        // width the user currently sees.
        final int startWidth = tabView.getWidth();
        final CloseMode mode = resolveCloseMode(startWidth);
        final CloseRun run = new CloseRun(tabView, session, startWidth, mode);
        mCloseRuns.add(run);
        syncCloseGeometry();

        switch (mode) {
            case IMMEDIATE:
                finishClose(run, false, false);
                break;
            case FITTED_CENTERED:
                runFittedClose(run);
                break;
            case WIDTH_COLLAPSE:
                runWidthClose(run);
                break;
        }
    }

    /**
     * Resolve the close geometry from the committed visible layout, once, before the animation
     * starts. `isCenteredFitted()` is the same laid-out state the scroll view uses for centring,
     * so the controller no longer re-derives it from measured width or the overlay palette.
     */
    private CloseMode resolveCloseMode(int startWidth) {
        if (mTabsContainer == null || mTabsScroll == null) {
            return TabClosePolicy.resolveCloseMode(startWidth, false, false);
        }
        final boolean centeredFitted = mTabsScroll instanceof ElasticHorizontalScrollView
                && ((ElasticHorizontalScrollView) mTabsScroll).isCenteredFitted();
        // In RTL the child order is mirrored; keep the established collapse path there.
        final boolean ltr =
                mTabsContainer.getLayoutDirection() == View.LAYOUT_DIRECTION_LTR;
        return TabClosePolicy.resolveCloseMode(startWidth, centeredFitted, ltr);
    }

    /**
     * Fitted, centred close: keep the slot while the tab fades, then move both sides inward by
     * half a slot while the heir widens into its selected state. The final removal clears the
     * translations and the removed slot in the same layout.
     */
    private void runFittedClose(final CloseRun run) {
        ObjectAnimator fade = ObjectAnimator.ofFloat(run.tabView, View.ALPHA, 1f, 0f);
        fade.setDuration(TabClosePolicy.FADE_MS);
        fade.setInterpolator(new AccelerateDecelerateInterpolator());
        fade.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (run.finished) return;
                if (mTabsContainer == null) {
                    finishClose(run, false, false);
                    return;
                }

                final ViewGroup.LayoutParams lp = run.tabView.getLayoutParams();
                int endMargin = 0;
                if (lp instanceof ViewGroup.MarginLayoutParams) {
                    endMargin = ((ViewGroup.MarginLayoutParams) lp).getMarginEnd();
                }
                final float shift = (run.startWidth + endMargin) / 2f;

                final int childCount = mTabsContainer.getChildCount();
                final View[] neighbours = new View[childCount];
                final float[] shifts = new float[childCount];
                int count = 0;
                for (int i = 0; i < childCount; i++) {
                    View child = mTabsContainer.getChildAt(i);
                    if (child == run.tabView) continue;
                    neighbours[count] = child;
                    shifts[count] = child.getLeft() < run.tabView.getLeft() ? shift : -shift;
                    child.setTranslationX(0f);
                    count++;
                }
                run.neighbours = neighbours;
                run.shifts = shifts;
                run.neighbourCount = count;
                final int neighbourCount = count;

                // The closing tab is fully transparent. Its heir may widen at the same moment
                // the survivors start closing the gap, so selection width and the gap form one
                // motion. If another width-driven owner exists, CHANGING stays off and the
                // selection lands without that animation.
                beginHeirTransition(run);
                if (!activateHeirAtGapStart(run.session)) {
                    run.heirTransitionActive = false;
                    syncCloseGeometry();
                }

                ValueAnimator gap = ValueAnimator.ofFloat(0f, 1f);
                gap.setDuration(TabClosePolicy.SETTLE_MS);
                gap.setInterpolator(new AccelerateDecelerateInterpolator());
                gap.addUpdateListener(animation1 -> {
                    final float progress = (float) animation1.getAnimatedValue();
                    for (int i = 0; i < neighbourCount; i++) {
                        View child = run.neighbours[i];
                        if (child.getParent() == mTabsContainer) {
                            child.setTranslationX(run.shifts[i] * progress);
                        }
                    }
                });
                gap.addListener(new AnimatorListenerAdapter() {
                    @Override
                    public void onAnimationEnd(Animator animation1) {
                        finishClose(run, true, true);
                    }
                });
                gap.start();
            }
        });
        fade.start();
    }

    /**
     * Overflow close: fade in place, then drive the slot width to zero frame by frame with
     * CHANGING off. Survivors move with the live layout, so the close uses the same 100 + 220 ms
     * phase contract as the fitted path instead of a faster one-off collapse.
     */
    private void runWidthClose(final CloseRun run) {
        final View tabView = run.tabView;
        final ViewGroup.LayoutParams lp = tabView.getLayoutParams();
        if (lp == null) {
            finishClose(run, false, false);
            return;
        }

        // Freeze the slot at the drawn width during the fade; the collapse below owns it next.
        lp.width = run.startWidth;
        tabView.setLayoutParams(lp);

        ObjectAnimator fade = ObjectAnimator.ofFloat(tabView, View.ALPHA, 1f, 0f);
        fade.setDuration(TabClosePolicy.FADE_MS);
        fade.setInterpolator(new AccelerateDecelerateInterpolator());
        fade.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (run.finished) return;
                if (mTabsContainer == null || tabView.getParent() != mTabsContainer) {
                    finishClose(run, false, false);
                    return;
                }

                ValueAnimator collapse = ValueAnimator.ofInt(run.startWidth, 0);
                collapse.setDuration(TabClosePolicy.SETTLE_MS);
                collapse.setInterpolator(new AccelerateDecelerateInterpolator());
                collapse.addUpdateListener(animation1 -> {
                    if (tabView.getParent() != mTabsContainer) return;
                    lp.width = (int) animation1.getAnimatedValue();
                    tabView.setLayoutParams(lp);
                });
                collapse.addListener(new AnimatorListenerAdapter() {
                    @Override
                    public void onAnimationEnd(Animator animation1) {
                        finishClose(run, false, false);
                    }
                });
                collapse.start();
            }
        });
        fade.start();
    }

    /**
     * Enable the heir's selection width animation for a fitted close, unless a width-driven
     * owner needs the row live. The policy itself lives in {@link #syncCloseGeometry()}.
     */
    private void beginHeirTransition(CloseRun run) {
        if (!TabClosePolicy.heirTransitionAllowed(
                mOverviewClosingFrozen, mOpenAnimationsRunning > 0 || hasWidthClose())) {
            run.heirTransitionActive = false;
            syncCloseGeometry();
            return;
        }
        run.heirTransitionActive = true;
        syncCloseGeometry();
    }

    /**
     * Hand the active state to the closing tab's heir when the fitted close reaches its gap
     * phase. At that point the closing tab is fully transparent, so the heir can fade in its
     * close cross and widen while the survivors close the gap. The heir is the same session the
     * session list will pick after removal: the right neighbour, or the left one for the last tab.
     *
     * @return true when the heir was selected.
     */
    private boolean activateHeirAtGapStart(@androidx.annotation.NonNull TerminalSession closingSession) {
        if (mTabsContainer == null || mOverviewClosingFrozen) return false;
        TermuxService service = mActivity.getTermuxService();
        if (service == null) return false;
        final int closingIndex = service.getIndexOfSession(closingSession);
        if (closingIndex < 0) return false;
        if (mActivity.getCurrentSession() != closingSession) return false;
        TerminalSession heirSession =
                TermuxTerminalSessionActivityClient.pickHeir(service, closingSession);
        if (heirSession == null) return false;
        final int heirIndex = service.getIndexOfSession(heirSession);
        if (heirIndex < 0) return false;

        if (mExpectedSelectedTabIndex == closingIndex) {
            resetExpectedSelectedNewTab();
        }

        // beginHeirTransition() already enabled CHANGING when this fitted close is allowed to
        // animate its selection. The closing tab keeps its frozen geometry and only follows the
        // tint change.
        setCurrentSession(heirIndex);

        TermuxTerminalSessionActivityClient client = mActivity.getTermuxTerminalSessionClient();
        if (client != null) {
            // The strip fits, so a delayed centre scroll would only start after the gap and move
            // it a second time. Apply its final position now.
            client.setCurrentSession(heirSession, false, false, true);
        }
        return true;
    }

    /**
     * The single completion path for every close mode.
     *
     * <p>Unregister first, then let the coordinator reconcile CHANGING and centring. Fitted
     * closes clear their survivor translations and snap the centring offset in the removal
     * layout; width closes simply remove the already-collapsed view. The session finishes after
     * the removal layout (fitted) or immediately after the collapsed view is gone (width).</p>
     *
     * @param deferUntilLayout true for fitted closes, whose removal layout is the final geometry
     * @param clearTranslations true for fitted closes that moved survivors by translationX
     */
    private void finishClose(final CloseRun run, boolean deferUntilLayout,
                             boolean clearTranslations) {
        if (run.finished) return;
        run.finished = true;
        run.heirTransitionActive = false;
        // Keep the current run registered for this pass: a fitted close still needs type-only
        // off, while a width close still needs the live-layout policy. Other active runs are
        // included in the policy too.
        syncCloseGeometry();

        if (mTabsContainer != null) mTabsContainer.removeView(run.tabView);
        if (clearTranslations && run.neighbours != null) {
            for (int i = 0; i < run.neighbourCount; i++) {
                View child = run.neighbours[i];
                if (child.getParent() == mTabsContainer) child.setTranslationX(0f);
            }
        }
        resetClosedTabView(run.tabView);
        mCloseRuns.remove(run);

        if (run.mode == CloseMode.FITTED_CENTERED
                && mTabsScroll instanceof ElasticHorizontalScrollView) {
            ((ElasticHorizontalScrollView) mTabsScroll).snapCenterOnNextLayout();
        }

        if (mTabsContainer != null && deferUntilLayout) {
            mTabsContainer.requestLayout();
            runAfterNextLayout(() -> {
                syncCloseGeometry();
                run.session.finishIfRunning();
                flushDeferredTitleRefresh();
            });
        } else {
            syncCloseGeometry();
            run.session.finishIfRunning();
            flushDeferredTitleRefresh();
        }
    }

    /** Put a detached closing tab back into its reusable, fully opaque state. */
    private static void resetClosedTabView(View tabView) {
        tabView.setAlpha(1f);
        ViewGroup.LayoutParams lp = tabView.getLayoutParams();
        if (lp != null) {
            lp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
            tabView.setLayoutParams(lp);
        }
        tabView.setTag(R.id.session_tab_closing_tag, null);
    }

    /** Tab index for the queued centre scroll. */
    private int mPendingTabScrollIndex = -1;

    // Set while a tab add owns the strip. Blocks centre scrolls and title-only clamps.
    private boolean mEndScrollActive = false;

    // Drops a queued centre scroll that a newer request superseded.
    private long mScrollSeq = 0;
    private long mScrollSeqPending = -1;

    /** One layout pass plus margin before measuring geometry. */
    private static final long SCROLL_SETTLE_DELAY_MS = 50;

    private final Runnable mScrollRunnable = new Runnable() {
        @Override
        public void run() {
            final long seq = mScrollSeqPending;
            mScrollSeqPending = -1;
            if (seq < mScrollSeq) return;
            if (!isStripReady()) return;
            runCentreScroll(seq);
        }
    };

    /**
     * Pins the strip's right edge for a newly added tab. ElasticHorizontalScrollView keeps
     * scrollX at maxScroll in the same layout pass that measures the growing tab, so the (+)
     * button never leaves the viewport.
     */
    public void scrollStripToEnd() {
        if (mOverviewClosingFrozen) return;
        if (!isStripReady()) return;
        // A late title callback must not re-pin after the user took over.
        if (!mEndScrollActive && !mPinRightEdge) return;
        mEndScrollActive = true;
        setPinRightEdge(true);
        // A queued or running centre scroll would fight the pin.
        mScrollSeqPending = -1;
        cancelCentreScroll();
        cancelScrollAnim();
        if (mTabsScroll != null) mTabsScroll.removeCallbacks(mScrollRunnable);
        pinStripToEnd();
    }

    /** Moves scrollX to maxScroll while the pin is active. */
    private void pinStripToEnd() {
        if (mOverviewClosingFrozen) return;
        if (!mPinRightEdge || !isStripReady()) return;
        final int viewport = mTabsScroll.getWidth();
        if (viewport <= 0) return;
        final int maxScroll = Math.max(0, mTabsContainer.getWidth() - viewport);
        if (mTabsScroll.getScrollX() != maxScroll) mTabsScroll.scrollTo(maxScroll, 0);
    }

    /** Running centre-scroll animator, or null. */
    private android.animation.ValueAnimator mScrollAnim = null;

    private void cancelScrollAnim() {
        android.animation.ValueAnimator anim = mScrollAnim;
        mScrollAnim = null;
        if (anim != null) anim.cancel();
    }

    /**
     * Builds a scroll animator that calls scrollTo() directly.
     * HorizontalScrollView.smoothScrollTo() re-clamps against the live content width and can
     * stop short.
     */
    private android.animation.ValueAnimator buildScrollAnimator(int fromX, int toX,
                                                                 long durationMs,
                                                                 android.animation.TimeInterpolator interpolator) {
        cancelScrollAnim();
        android.animation.ValueAnimator anim = android.animation.ValueAnimator.ofInt(fromX, toX);
        anim.setDuration(durationMs);
        anim.setInterpolator(interpolator);
        anim.addUpdateListener(animation -> {
            if (mTabsScroll == null) return;
            mTabsScroll.scrollTo((Integer) animation.getAnimatedValue(), 0);
        });
        anim.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (mScrollAnim == animation) mScrollAnim = null;
            }

            @Override
            public void onAnimationCancel(Animator animation) {
                if (mScrollAnim == animation) mScrollAnim = null;
            }
        });
        mScrollAnim = anim;
        return anim;
    }

    /** Queues a centre scroll. A newer request replaces the queued one. */
    private void requestCentreScroll(int index) {
        // Never fight an add pin.
        if (mEndScrollActive || mPinRightEdge) return;
        mPendingTabScrollIndex = index;
        mScrollSeq++;
        mScrollSeqPending = mScrollSeq;
        cancelCentreScroll();
        cancelScrollAnim();
        if (mTabsScroll != null) {
            mTabsScroll.removeCallbacks(mScrollRunnable);
            mTabsScroll.post(mScrollRunnable);
        }
    }

    /** Delayed measurement runnable for the centre scroll. */
    private Runnable mPendingCentreScroll = null;

    private void cancelCentreScroll() {
        if (mPendingCentreScroll != null && mTabsScroll != null) {
            mTabsScroll.removeCallbacks(mPendingCentreScroll);
            mPendingCentreScroll = null;
        }
    }

    /**
     * Centres a tab after layout. Geometry is invalid before the first pass, so measurement is
     * posted with a short delay.
     *
     * @param seq sequence stamp from requestCentreScroll; the runnable drops itself if a newer
     *            request supersedes it.
     */
    private void runCentreScroll(long seq) {
        if (!isStripReady()) return;

        cancelCentreScroll();

        final int idx = mPendingTabScrollIndex;
        if (idx < 0) return;

        // Wait for the layout pass that positions the tabs.
        mPendingCentreScroll = new Runnable() {
            @Override
            public void run() {
                mPendingCentreScroll = null;
                if (!isStripReady()) return;
                if (seq < mScrollSeq) return;
                if (idx >= mTabsContainer.getChildCount() - 1) return;
                final View tabView = mTabsContainer.getChildAt(idx);
                if (tabView == null) return;
                final int scrollW = mTabsScroll.getWidth();
                final int maxScroll = Math.max(0,
                        mTabsContainer.getMeasuredWidth() - scrollW);
                int scrollX = tabView.getLeft() - scrollW / 2 + tabView.getWidth() / 2;
                if (scrollX < 0) scrollX = 0;
                if (scrollX > maxScroll) scrollX = maxScroll;
                // Drive scrollTo() to a fixed target; smoothScrollTo() would re-clamp it
                // against the live content width.
                final int fromX = mTabsScroll.getScrollX();
                if (fromX == scrollX) return;
                buildScrollAnimator(fromX, scrollX,
                        TermuxAppConstants.TabStrip.REFLOW_DURATION_MS,
                        new android.view.animation.DecelerateInterpolator()).start();
            }
        };
        mTabsScroll.postDelayed(mPendingCentreScroll, SCROLL_SETTLE_DELAY_MS);
    }

    /**
     * Put the strip at the tab's centred position immediately, with no settle animation.
     *
     * <p>Used when the all-sessions overview hands a session over: the overview keeps its opaque
     * overlay up while the terminal expands, so the strip can be moved underneath it. Starting the
     * normal delayed centre animation afterwards would make the strip visibly finish the move
     * only after the terminal had already expanded.</p>
     */
    public void scrollToTabIndexImmediately(int index) {
        if (mOverviewClosingFrozen) return;
        if (!isStripReady()) return;
        mEndScrollActive = false;
        setPinRightEdge(false);
        mPinnedTabIndex = -1;
        mScrollSeqPending = -1;
        cancelCentreScroll();
        cancelScrollAnim();
        if (mTabsScroll != null) mTabsScroll.removeCallbacks(mScrollRunnable);
        applyImmediateCentreScroll(index);
    }

    /** Non-animated counterpart of the body of {@link #runCentreScroll(long)}. */
    private void applyImmediateCentreScroll(int index) {
        applyImmediateCentreScroll(index, false);
    }

    private void applyImmediateCentreScroll(int index, boolean retried) {
        if (!isStripReady()) return;
        if (index < 0 || index >= mTabsContainer.getChildCount() - 1) return;
        final View tabView = mTabsContainer.getChildAt(index);
        if (tabView == null) return;
        final int scrollW = mTabsScroll.getWidth();
        if (scrollW <= 0 || mTabsContainer.getMeasuredWidth() <= 0) {
            // Geometry is not ready yet. One non-animated pass after the pending layout is
            // enough; re-posting forever would keep a dead strip alive after a detach.
            if (!retried) {
                mTabsScroll.post(() -> applyImmediateCentreScroll(index, true));
            }
            return;
        }
        final int maxScroll = Math.max(0, mTabsContainer.getMeasuredWidth() - scrollW);
        int scrollX = tabView.getLeft() - scrollW / 2 + tabView.getWidth() / 2;
        if (scrollX < 0) scrollX = 0;
        if (scrollX > maxScroll) scrollX = maxScroll;
        if (mTabsScroll.getScrollX() != scrollX) mTabsScroll.scrollTo(scrollX, 0);
    }

    /**
     * Finish the hidden width animation of a just-added tab at its natural width and drop the
     * add pin before the overview closing snapshot is taken.
     *
     * <p>The strip is fully covered by the overview, so the 150 ms reveal has nothing to show.
     * Waiting for it would delay the closing; cancelling it leaves the next layout pass with the
     * final width. This is not a timed wait: the caller still waits only for that layout.</p>
     */
    public void finishOpenAnimationsForOverview() {
        if (mTabsContainer == null) return;
        mTabsContainer.removeCallbacks(mReleaseInactivePin);
        mEndScrollActive = false;
        setPinRightEdge(false);
        mPinnedTabIndex = -1;
        mScrollSeqPending = -1;
        cancelCentreScroll();
        cancelScrollAnim();
        if (mTabsScroll != null) mTabsScroll.removeCallbacks(mScrollRunnable);

        for (int i = 0, n = getTabCount(); i < n; i++) {
            final View tabView = getTabAt(i);
            if (tabView == null) continue;
            final Object tag = tabView.getTag(R.id.session_tab_open_anim_tag);
            if (!(tag instanceof Animator)) continue;
            cancelTabOpenAnimation(tabView);
            final ViewGroup.LayoutParams lp = tabView.getLayoutParams();
            if (lp != null) {
                lp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
                tabView.setLayoutParams(lp);
            }
        }
        // cancelTabOpenAnimation() normally reaches zero by itself. Keep the counter exact even
        // if a view was detached between the animator start and this pass.
        mOpenAnimationsRunning = 0;
        updateCenterTracking();
    }

    /**
     * Stop the real strip from changing while the overview closing transition owns a snapshot
     * of it. The target selection and scroll must already be final; the caller invokes this
     * immediately before capturing the panel.
     */
    public void beginOverviewClosingFreeze() {
        if (mOverviewClosingFrozen) return;
        mOverviewClosingFrozen = true;
        // No pending width change may animate under the snapshot or after the overlay leaves.
        // endOverviewClosingFreeze() re-enables this after the first layout that consumes the
        // deferred updates (or the new tab's open animation does when it owns the switch).
        syncCloseGeometry();
        resetFrozenState();
    }

    private void deferFrozenSessions(@androidx.annotation.NonNull List<TermuxSession> sessions) {
        mFrozenSessions = new java.util.ArrayList<>(sessions);
        mFrozenSessionsDirty = true;
    }

    private void resetFrozenState() {
        mFrozenSessions = null;
        mFrozenSessionsDirty = false;
        mFrozenSelectionDirty = false;
        mFrozenSelectionIndex = -1;
        mFrozenSchemeDirty = false;
        mFrozenAddButtonDirty = false;
        mFrozenAddButtonCount = -1;
    }

    /**
     * Reconcile the strip with updates that arrived while it was frozen. This runs after the
     * overlay has been removed; the last closing frame therefore always matches the real strip
     * it was captured from, and a late title/colour/plus update is a separate post-hand-off
     * change instead of a mid-animation jump.
     */
    public void endOverviewClosingFreeze() {
        if (!mOverviewClosingFrozen) return;
        mOverviewClosingFrozen = false;

        final List<TermuxSession> sessions = mFrozenSessions;
        final boolean sessionsDirty = mFrozenSessionsDirty;
        final boolean selectionDirty = mFrozenSelectionDirty;
        final int selectionIndex = mFrozenSelectionIndex;
        final boolean schemeDirty = mFrozenSchemeDirty;
        final boolean addButtonDirty = mFrozenAddButtonDirty;
        final int addButtonCount = mFrozenAddButtonCount;

        resetFrozenState();

        if (mTabsContainer == null) return;

        // beginOverviewClosingFreeze() already disabled CHANGING. Re-assert it here because a
        // detached tab animation can still deliver its end callback while the snapshot owns
        // the strip; every deferred width change below must land without a second animation.
        setChangingTransitionEnabled(false);

        boolean layoutChangePending = false;
        if (sessionsDirty && sessions != null) {
            // A deferred title change can alter a tab's width.
            updateTabs(sessions);
            layoutChangePending = true;
        } else {
            // updateTabs() already recomputes selection and (+) visibility from the latest
            // session list, so only apply the standalone updates when there was no list.
            if (selectionDirty && selectionIndex >= 0) {
                setCurrentSession(selectionIndex);
                layoutChangePending = true;
            }
            if (addButtonDirty && addButtonCount >= 0) {
                // Showing or hiding the (+) changes the row's remaining width.
                updateAddButtonVisibility(addButtonCount);
                layoutChangePending = true;
            }
        }

        if (schemeDirty) {
            applySchemeColorsToTabs(mSchemeTextColor, mSchemeBg, mSchemeBgActive);
        }

        if (mOpenAnimationsRunning == 0) {
            if (!layoutChangePending) {
                // Nothing pending can change a tab's width; let the close coordinator restore
                // the normal transition immediately instead of waiting for a frame.
                syncCloseGeometry();
            } else {
                // Reconcile only after the first layout that consumes every deferred width
                // change. A new tab's open animation owns the flag itself and reconciles when
                // it ends.
                runAfterNextLayout(() -> {
                    if (mTabsContainer != null && !mOverviewClosingFrozen
                            && mOpenAnimationsRunning == 0) {
                        syncCloseGeometry();
                    }
                });
            }
        }
    }

    /**
     * Apply a selection while an opaque overlay still covers the strip, wait for the selected
     * tab's width to settle, put the strip at the final position without animation, then run
     * {@code done}.
     *
     * <p>The all-sessions overview uses this for its closing hand-off. Selecting a tab can change
     * its width (the close button and its padding appear), so scrolling before the selection is
     * applied would centre the old geometry. Scrolling in the ordinary delayed way after the
     * overlay is gone would be the visible "settle" the hand-off must avoid.</p>
     */
    public void prepareSelectionForOverview(int index,
                                            @androidx.annotation.NonNull Runnable done) {
        if (mTabsContainer == null) {
            done.run();
            return;
        }
        // The strip is hidden under the overview. Land the new tab's width now instead of
        // letting it grow under the closing snapshot. This also drops the add pin and every
        // queued/running centre scroll; the selection below is the only scroll owner left.
        finishOpenAnimationsForOverview();

        // The pager is still on the old page; the caller hides the overlay and moves the pager
        // only after the selection has settled.
        applyHiddenSelection(index, done);
    }

    /**
     * Restore a highlight while the overview still covers the strip, without letting the width
     * change animate out from under the overlay when it is removed.
     */
    public void restoreSelectionForOverview(int index) {
        if (mTabsContainer == null) return;
        applyHiddenSelection(index, null);
    }

    /**
     * Apply a selection whose width change must already be final on the next layout pass.
     *
     * <p>Selecting a tab toggles its close button, which changes the width of short (not
     * truncated) tabs. mTabsContainer's LayoutTransition.CHANGING animates that width for
     * 220 ms, so a single layout pass would leave the strip mid-animation: the overview would
     * snapshot the old X positions and capture ghosts whose landing rects are neither the old
     * nor the final geometry. The strip is invisible under the overlay, so the width animation
     * has nothing to show — apply it immediately instead. CHANGING stays off until the next
     * layout has measured the final widths; re-enabling it earlier would animate the pending
     * change again. An in-flight new-tab width animation owns the same switch, so leave
     * re-enabling to it in that case.</p>
     */
    private void applyHiddenSelection(int index, @Nullable Runnable done) {
        setChangingTransitionEnabled(false);
        setCurrentSession(index);
        mTabsContainer.requestLayout();

        runAfterNextLayout(() -> {
            // A closing snapshot owns the strip. A stale layout callback from an earlier
            // selection must not scroll it after the snapshot was taken.
            if (mOverviewClosingFrozen) return;
            syncCloseGeometry();
            applyImmediateCentreScroll(index, true);
            if (done != null) done.run();
        });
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
                        if (ran[0]) return;
                        ran[0] = true;
                        if (observer.isAlive()) {
                            observer.removeOnGlobalLayoutListener(this);
                        }
                        action.run();
                    }
                };
        observer.addOnGlobalLayoutListener(listener);
        mTabsContainer.postDelayed(() -> {
            if (ran[0]) return;
            ran[0] = true;
            if (observer.isAlive()) observer.removeOnGlobalLayoutListener(listener);
            action.run();
        }, 32L);
    }

    /**
     * Force the tab strip to reveal (centre) a specific tab, waiting until the strip layout has
     * fully settled before measuring. Used for normal tab switches (not tab addition).
     */
    public void scrollToTabIndex(int index) {
        if (mOverviewClosingFrozen) return;
        if (!isStripReady()) return;
        // A tab switch takes ownership: drop the add pin and any pending scroll.
        mEndScrollActive = false;
        setPinRightEdge(false);
        mPinnedTabIndex = -1;
        cancelCentreScroll();
        cancelScrollAnim();
        requestCentreScroll(index);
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
    public void applyOverlayAppearance(boolean overlay, int fill, int activeFill, int stroke,
                                       int strokePx, int elevationPx, int shadowColor) {
        final boolean changed = mOverlayAppearance != overlay
            || (overlay && (mOverlayFill != fill || mOverlayActiveFill != activeFill
                || mOverlayStroke != stroke || mOverlayStrokePx != strokePx
                || mOverlayElevationPx != elevationPx || mOverlayShadowColor != shadowColor));
        mOverlayAppearance = overlay;
        mOverlayFill = fill;
        mOverlayActiveFill = activeFill;
        mOverlayStroke = stroke;
        mOverlayStrokePx = strokePx;
        mOverlayElevationPx = elevationPx;
        mOverlayShadowColor = shadowColor;
        // A short strip floats centered in overlay mode; with enough tabs to scroll, the normal
        // leading-edge layout comes back on its own.
        if (mTabsScroll instanceof ElasticHorizontalScrollView) {
            ((ElasticHorizontalScrollView) mTabsScroll).setCenterContentWhenFits(overlay);
        }
        if (!changed) return;

        // Rebuild next time even if the palette object itself is unchanged, because the shape
        // (stroke/no stroke, elevation/no elevation) may have changed.
        mAddButtonBgValid = false;

        if (!mSchemeApplied || mTabsContainer == null) return;
        if (mOverviewClosingFrozen) {
            mFrozenSchemeDirty = true;
            return;
        }
        for (int i = 0, n = getTabCount(); i < n; i++) {
            View tabView = getTabAt(i);
            if (tabView == null) continue;
            TabRenderState state = getRenderState(tabView);
            state.bgValid = false;
            final boolean selected = tabView.isSelected();
            setTabBackground(tabView, selected ? mSchemeBgActive : mSchemeBg,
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
    public void applySchemeColorsToTabs(int textColor, int bg, int bgActive) {
        // Remember the scheme colors so tabs created later in updateTabs() are colored too.
        mSchemeTextColor = textColor;
        mSchemeBg = bg;
        mSchemeBgActive = bgActive;
        mSchemeApplied = true;

        if (mTabsContainer == null) return;
        if (mOverviewClosingFrozen) {
            mFrozenSchemeDirty = true;
            return;
        }
        Boolean errorTag = Boolean.TRUE;
        for (int i = 0, n = getTabCount(); i < n; i++) {
            View tabView = getTabAt(i);
            if (tabView == null) continue;
            TabRenderState state = getRenderState(tabView);
            // Error (finished-with-exit) tabs keep their red color; normal tabs use the scheme fg.
            if (state.titleView != null && !errorTag.equals(tabView.getTag(R.id.session_tab_error_tag))) {
                state.titleView.setTextColor(textColor);
            }
            if (state.closeButton != null) {
                state.closeButton.setColorFilter(textColor, android.graphics.PorterDuff.Mode.SRC_ATOP);
            }
            final boolean selected = tabView.isSelected();
            final int desiredBg = selected ? bgActive : bg;
            setTabBackground(tabView, desiredBg, selected ? 1f : 0f);
            // Keep the diff cache in sync with what we just painted INSTEAD of dropping it.
            // This method runs on every session switch (via applyPanelColors); invalidating the
            // cache here used to throw away the whole TabRenderState diff, so the very next
            // refresh re-applied every attribute (setMaxLines/setPadding/setText/setMaxWidth/
            // setLayoutParams/setTextColor/... → full relayout of every tab).
            state.textColorApplied = textColor;
            state.selected = selected;
        }

        // Give the (+) add button (last child, excluded from the loop above) its scheme
        // background while preserving the press/swipe active-state visual.
        applyAddButtonSchemeBackground();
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
        if (mOverviewClosingFrozen) return;
        mEndScrollActive = reserved;
        // A reservation change cancels queued and running centre scrolls.
        mScrollSeqPending = -1;
        cancelCentreScroll();
        cancelScrollAnim();
        if (mTabsScroll != null) mTabsScroll.removeCallbacks(mScrollRunnable);
        if (!reserved) {
            // The user took over: release the pin so the strip follows them.
            setPinRightEdge(false);
            mPinnedTabIndex = -1;
        }
    }

    private void applyTabSelectionState(int index) {
        if (mTabsContainer == null) return;
        for (int i = 0, n = getTabCount(); i < n; i++) {
            View child = getTabAt(i);
            if (child == null) continue;
            TabRenderState state = getRenderState(child);
            boolean isSelected = (i == index);
            final boolean selectionChanged = state.selected != isSelected;
            child.setSelected(isSelected);
            if (mSchemeApplied) {
                int desiredBg = isSelected ? mSchemeBgActive : mSchemeBg;
                setTabBackground(child, desiredBg, isSelected ? 1f : 0f);
            }
            if (Boolean.TRUE.equals(child.getTag(R.id.session_tab_closing_tag))) {
                // The close animation owns this tab's width and content. Only its tint follows
                // the new active tab; touching the close button/padding/title here would resize
                // the fading tab mid-animation.
                state.selected = isSelected;
                continue;
            }
            boolean closeVisibilityChanged = false;
            if (state.closeButton != null) {
                int desiredVisibility = isSelected ? View.VISIBLE : View.GONE;
                closeVisibilityChanged = state.closeButton.getVisibility() != desiredVisibility;
                if (closeVisibilityChanged) {
                    state.closeButton.setVisibility(desiredVisibility);
                }
            }
            applyTabSidePadding(child, state, isSelected && state.closeButton != null);
            if ((selectionChanged || closeVisibilityChanged) && state.title != null) {
                applyTitleLayout(state, isSelected && state.closeButton != null);
            }
            state.selected = isSelected;
        }
        applyAddButtonSchemeBackground();
    }

    private void applyAddButtonSchemeBackground() {
        if (mTabsContainer == null || !mSchemeApplied) return;
        View addBtn = mTabsContainer.getChildAt(mTabsContainer.getChildCount() - 1);
        if (addBtn != null) setAddButtonBackground(addBtn);
    }

    /** @return the index of the currently highlighted tab, or -1 when none is highlighted. */
    public int getCurrentSessionIndex() {
        return mCurrentSessionIndex;
    }

    /** @return the session mapped to the currently highlighted tab, or null. */
    @Nullable
    public TerminalSession getSelectedSession() {
        if (mTabsContainer == null || mCurrentSessionIndex < 0) return null;
        if (mCurrentSessionIndex >= getTabCount()) return null;
        View child = getTabAt(mCurrentSessionIndex);
        if (child == null) return null;
        Object tag = child.getTag(R.id.session_tab_session_tag);
        return tag instanceof TerminalSession ? (TerminalSession) tag : null;
    }

    /** Find the strip view currently bound to {@code session}, or null when it has none. */
    @Nullable
    public View findTabForSession(@Nullable TerminalSession session) {
        if (session == null || mTabsContainer == null) return null;
        for (int i = 0, n = getTabCount(); i < n; i++) {
            View child = getTabAt(i);
            if (child != null && child.getTag(R.id.session_tab_session_tag) == session) {
                return child;
            }
        }
        return null;
    }

    /** Current strip tab height, including the single/double-line preference. */
    public int getTabHeightPx() {
        ensureDimens();
        return mTabHeightPx;
    }

    /** Corner radius currently used by the real tab backgrounds. */
    public int getTabCornerRadiusPx() {
        ensureDimens();
        return Math.round(mTabCornerRadiusPx);
    }

    /** Stroke width painted on a tab in the over-terminal strip, or 0 in ordinary mode. */
    public int getTabStrokeWidthPx() {
        return mOverlayAppearance ? mOverlayStrokePx : 0;
    }

    /** Stroke colour painted on a tab in the over-terminal strip. */
    public int getTabStrokeColor() {
        return mOverlayAppearance ? mOverlayStroke : Color.TRANSPARENT;
    }

    /** Elevation of a tab in the over-terminal strip, or 0 in ordinary mode. */
    public int getTabElevationPx() {
        return mOverlayAppearance ? mOverlayElevationPx : 0;
    }

    /** Shadow colour of a tab in the over-terminal strip. */
    public int getTabShadowColor() {
        return mOverlayAppearance ? mOverlayShadowColor : Color.TRANSPARENT;
    }

    /** Maximum title lines for the current tab-height mode (1 or 2). */
    public int getTabMaxLines() {
        ensureDimens();
        return mSingleLineMode ? 1 : 2;
    }

    /** Background colour currently painted on a tab view, including the selection tint. */
    public int getTabBackgroundColor(@Nullable View tabView) {
        if (tabView == null) return Color.TRANSPARENT;
        TabRenderState state = (TabRenderState) tabView.getTag(R.id.session_tab_render_state_tag);
        if (state != null && state.bgValid) return state.bgColor;
        return tabView.isSelected() ? mSchemeBgActive : mSchemeBg;
    }

    /** Drop the highlight from every tab. Used when there is no active session to highlight. */
    public void clearSelection() {
        if (mTabsContainer == null) return;
        if (mOverviewClosingFrozen) return;
        applyTabSelectionState(-1);
        mCurrentSessionIndex = -1;
    }

    public void setCurrentSession(int index) {
        if (mTabsContainer == null) return;
        if (index < 0 || index >= mTabsContainer.getChildCount() - 1) return;
        if (mOverviewClosingFrozen) {
            // The closing hand-off has already applied the target selection. The pager landing
            // reports that same index; only a genuinely different selection is deferred.
            if (index != mCurrentSessionIndex) {
                mFrozenSelectionIndex = index;
                mFrozenSelectionDirty = true;
            }
            return;
        }

        if (mExpectedSelectedTabIndex >= 0) {
            if (index != mExpectedSelectedTabIndex) {
                // The pager can still report the old page while the freshly added tab is
                // opening. Honouring that landing would hide the close button mid-expansion and
                // force a second width animation when the new tab is selected for real.
                return;
            }
            mExpectedSelectionApplied = true;
            if (mOpenAnimationsRunning == 0) {
                resetExpectedSelectedNewTab();
            }
        }

        applyTabSelectionState(index);

        mCurrentSessionIndex = index;
        // Keep the pin while the just-added tab is active. A real switch releases it so the
        // strip can follow the pager again.
        if (mPinRightEdge) {
            if (index == mPinnedTabIndex) return;
            setPinRightEdge(false);
            mPinnedTabIndex = -1;
            mEndScrollActive = false;
            // onPageScrolled() already centres the landing tab during a settle; an extra
            // animation here would fight it.
            if (!mActivity.isTerminalPageSwitchInProgress()) requestCentreScroll(index);
            return;
        }
    }

    // ── Intermediate page-scroll support ──────────────────────────────────

    /**
     * Called during a horizontal page swipe ({@code onPageScrolled} from ViewPager2).
     * Interpolates the tab strip scroll position and the selection background of the
     * two adjacent tabs so the user sees a smooth transition between tabs rather than
     * an abrupt snap.
     *
     * @param position       the index of the left (leaving) page
     * @param positionOffset fraction from 0.0 (left page fully visible) to 1.0 (right
     *                       page fully visible)
     */
    public void onPageScrolled(int position, float positionOffset) {
        if (mOverviewClosingFrozen) return;
        if (!isStripReady()) return;
        if (!mSchemeApplied) return;
        // The right-edge pin owns the strip during an add.
        if (mEndScrollActive || mPinRightEdge) return;

        int leftIdx = position;
        int rightIdx = position + 1;

        // At offset 0 there is no transition, and at the very first frame of a
        // swipe the blend would be a no-op anyway (ratio ≈ 0). Guard to stay
        // efficient, but allow offset up to 1.0 so the final frame of a
        // cancelled gesture is full-strength.
        if (positionOffset <= 0f) return;
        if (leftIdx < 0) return;
        // Normally the (+) add button (last child) is excluded from blending. While the trailing
        // placeholder page is present, allow the last real tab (leftIdx == childCount-2) to blend
        // into the (+) button (rightIdx == childCount-1) so the strip follows the swipe exactly like
        // a normal tab-to-tab transition.
        if (rightIdx >= mTabsContainer.getChildCount() - 1
                && !(mPlaceholderActive && leftIdx == mTabsContainer.getChildCount() - 2)) return;

        View leftTab = mTabsContainer.getChildAt(leftIdx);
        View rightTab = mTabsContainer.getChildAt(rightIdx);
        if (leftTab == null || rightTab == null) return;

        // 1. Interpolate the HorizontalScrollView scroll position so the tab
        //    strip follows the finger during the swipe.
        int leftCenter = leftTab.getLeft() + leftTab.getWidth() / 2;
        int rightCenter = rightTab.getLeft() + rightTab.getWidth() / 2;
        int interpolatedCenter = (int) (leftCenter + (rightCenter - leftCenter) * positionOffset);
        int targetScrollX = interpolatedCenter - mTabsScroll.getWidth() / 2;
        // A fitted strip is positioned by the whole-row centring translation and has no scroll
        // range. Writing scrollX from tab centres there would push the row off-centre until the
        // next layout pins it back; only an overflowing strip follows the swipe by scrolling.
        // The tint blend below still runs for both modes.
        if (!(mTabsScroll instanceof ElasticHorizontalScrollView)
                || !((ElasticHorizontalScrollView) mTabsScroll).isContentFitted()) {
            mTabsScroll.scrollTo(targetScrollX, 0);
        }

        // 2. Interpolate background tints: left tab fades from active → normal,
        //    right tab fades from normal → active.
        int blendedLeft = blendColors(mSchemeBgActive, mSchemeBg, positionOffset);
        int blendedRight = blendColors(mSchemeBg, mSchemeBgActive, positionOffset);
        setTabBackground(leftTab, blendedLeft, 1f - positionOffset);
        setTabBackground(rightTab, blendedRight, positionOffset);

        // 3. Show the close button on the tab closer to the finger.
        boolean closerToLeft = positionOffset < 0.5f;
        applySwipeCloseVisibility(leftTab, getRenderState(leftTab).closeButton, closerToLeft);
        applySwipeCloseVisibility(rightTab, getRenderState(rightTab).closeButton, !closerToLeft);
    }

    private void applySwipeCloseVisibility(View tabView, ImageButton closeButton, boolean visible) {
        if (closeButton == null) return;
        int desiredVisibility = visible ? View.VISIBLE : View.GONE;
        if (closeButton.getVisibility() == desiredVisibility) return;
        closeButton.setVisibility(desiredVisibility);
        TabRenderState state = getRenderState(tabView);
        applyTabSidePadding(tabView, state, visible);
        if (state.title != null) applyTitleLayout(state, visible);
    }

    /**
     * Reset the visual tab selection state to a clean, non-interpolated state for
     * the given {@code currentIndex}.  Called from
     * {@code onPageScrollStateChanged(IDLE)} to clean up any intermediate blending
     * left by {@link #onPageScrolled} when a swipe gesture was cancelled (the
     * user started swiping then released back to the original page, which does
     * <b>not</b> fire {@code onPageSelected}).
     * <p>
     * This mirrors what {@link #setCurrentSession} does for selection state and
     * background tint, but without calling {@code smoothScrollTo} (which would
     * fight the already-correct scroll position).
     */
    public void resetPageSelection(int currentIndex) {
        if (mTabsContainer == null) return;
        applyTabSelectionState(currentIndex);
        mCurrentSessionIndex = currentIndex;
    }

    /** Cached (+) button drawable: rebuilt only when the scheme colours actually change. */
    private StateListDrawable mAddButtonDrawable = null;
    private int mAddButtonBg = 0;
    private int mAddButtonBgActive = 0;
    private boolean mAddButtonBgValid = false;

    /**
     * Set the background of the trailing (+) add button as an oval {@link StateListDrawable}
     * that shows an active (pressed / swipe-selected) fill. Unlike {@link #setTabBackground},
     * this preserves the press/swipe visual activation required by the add button, instead of
     * replacing it with a flat state-less rectangle. The ordinary mode has no stroke; overlay
     * mode gives it the floating controls' fill, stroke and shadow.
     */
    private void setAddButtonBackground(View view) {
        if (!mAddButtonBgValid || mAddButtonDrawable == null
                || mAddButtonBg != mSchemeBg || mAddButtonBgActive != mSchemeBgActive) {
            mAddButtonDrawable = buildOvalStateListDrawable();
            mAddButtonBg = mSchemeBg;
            mAddButtonBgActive = mSchemeBgActive;
            mAddButtonBgValid = true;
        }
        if (view.getBackground() != mAddButtonDrawable) view.setBackground(mAddButtonDrawable);
        FloatingShadow.apply(view,
            mOverlayAppearance ? mOverlayElevationPx : 0,
            mOverlayAppearance ? mOverlayShadowColor : Color.TRANSPARENT);
    }

    private StateListDrawable buildOvalStateListDrawable() {
        if (!mOverlayAppearance) {
            return TermuxTerminalSessionActivityClient.createOvalStateListDrawable(mSchemeBg,
                    mSchemeBgActive);
        }
        final android.graphics.drawable.GradientDrawable active =
            TermuxTerminalSessionActivityClient.createOvalDrawable(
                mOverlayActiveFill, mOverlayStrokePx, mOverlayStroke);
        final StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_pressed}, active);
        states.addState(new int[]{android.R.attr.state_focused}, active);
        states.addState(new int[]{android.R.attr.state_selected}, active);
        states.addState(new int[]{},
            TermuxTerminalSessionActivityClient.createOvalDrawable(
                mOverlayFill, mOverlayStrokePx, mOverlayStroke));
        return states;
    }

    /**
     * Set a rounded-rectangle background on a tab/view, preserving the rounded shape (the
     * previous {@code setBackgroundTintList} flattened it).
     *
     * @param color       ordinary scheme fill; ignored while the overlay appearance is active
     * @param activeRatio blend between idle and selected overlay fills, 0…1
     */
    private void setTabBackground(View view, int color, float activeRatio) {
        TabRenderState state = (TabRenderState) view.getTag(R.id.session_tab_render_state_tag);
        GradientDrawable d = (state != null) ? state.bgDrawable : null;
        if (d == null) {
            d = new GradientDrawable();
            d.setShape(GradientDrawable.RECTANGLE);
            ensureDimens();
            d.setCornerRadius(mTabCornerRadiusPx);
            if (state != null) state.bgDrawable = d;
        }

        final int fill = mOverlayAppearance
            ? blendColors(mOverlayFill, mOverlayActiveFill, activeRatio) : color;
        final int strokeWidth = mOverlayAppearance ? mOverlayStrokePx : 0;
        final int strokeColor = mOverlayAppearance ? mOverlayStroke : Color.TRANSPARENT;
        final int elevation = mOverlayAppearance ? mOverlayElevationPx : 0;
        final int shadowColor = mOverlayAppearance ? mOverlayShadowColor : Color.TRANSPARENT;

        if (state != null && state.bgValid && state.bgColor == fill
                && state.bgStrokeWidth == strokeWidth && state.bgStrokeColor == strokeColor
                && state.surfaceOverlay == mOverlayAppearance
                && state.surfaceElevation == elevation
                && state.surfaceShadowColor == shadowColor
                && view.getBackground() == d) {
            // Nothing to do — the drawable already carries this exact appearance and is still
            // installed. onPageScrolled() calls this twice per swipe frame, and
            // GradientDrawable.setColor() invalidates unconditionally, so without this early-out
            // every frame re-recorded the tab's display list even while the blend ratio had not
            // moved.
            return;
        }
        // Mutate the SAME drawable instead of allocating a fresh one per call.
        if (state == null || !state.bgValid || state.bgColor != fill) d.setColor(fill);
        if (state == null || !state.bgValid || state.bgStrokeWidth != strokeWidth
                || state.bgStrokeColor != strokeColor) {
            d.setStroke(strokeWidth, strokeColor);
        }
        if (view.getBackground() != d) view.setBackground(d);
        if (state != null) {
            if (state.surfaceOverlay != mOverlayAppearance
                    || state.surfaceElevation != elevation
                    || state.surfaceShadowColor != shadowColor) {
                FloatingShadow.apply(view, elevation, shadowColor);
            }
            // Keep the diff cache in sync with what was just painted, so the early-out above stays
            // honest for callers that do not write state.bgColor themselves.
            state.bgColor = fill;
            state.bgValid = true;
            state.bgStrokeWidth = strokeWidth;
            state.bgStrokeColor = strokeColor;
            state.surfaceOverlay = mOverlayAppearance;
            state.surfaceElevation = elevation;
            state.surfaceShadowColor = shadowColor;
        }
    }

    /**
     * Linearly interpolate between two ARGB colours.
     *
     * @param from  colour at ratio = 0.0
     * @param to    colour at ratio = 1.0
     * @param ratio blend factor in [0, 1]
     */
    private static int blendColors(int from, int to, float ratio) {
        int a = (int) (Color.alpha(from) * (1f - ratio) + Color.alpha(to) * ratio);
        int r = (int) (Color.red(from) * (1f - ratio) + Color.red(to) * ratio);
        int g = (int) (Color.green(from) * (1f - ratio) + Color.green(to) * ratio);
        int b = (int) (Color.blue(from) * (1f - ratio) + Color.blue(to) * ratio);
        return Color.argb(a, r, g, b);
    }
}
