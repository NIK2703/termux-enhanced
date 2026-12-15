package com.termux.app.terminal.tabs;

import android.animation.ValueAnimator;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.view.ViewCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.terminal.shared.SessionAppearanceUtils;
import com.termux.app.terminal.shared.SessionTitleUtils;
import com.termux.app.terminal.shared.TabProgressDrawable;
import com.termux.app.terminal.shared.TabTitleRenderer;
import com.termux.app.terminal.shared.TextFade;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.terminal.TerminalColors;
import com.termux.terminal.TerminalSession;

/**
 * Inflates, binds and repaints a single tab view.
 *
 * <p>{@link #populateTabView} is the one place a tab's text, listeners, line count, colours and
 * selection state are written. Both the initial strip build and every later refresh go through
 * it, so a reused view and a freshly inflated view cannot diverge. The controller keeps the
 * structural decisions (which sessions exist, which one is selected); this class only renders a
 * view for a session.</p>
 */
public final class TabStripRenderer {

    /** Controller state and operations a tab render needs. */
    public interface Host {
        TermuxActivity activity();

        ViewGroup tabsContainer();

        View.OnTouchListener tabTouchListener();

        void ensureDimens();

        int tabHeightPx();

        /** Left inset of the running OSC 133 spinner inside a tab. */
        int statusInsetPx();

        /** Radius of the running OSC 133 spinner. */
        int statusRadiusPx();

        /** Left inset of the smaller finished-status dot. */
        int finishedStatusInsetPx();

        /** Radius of the smaller finished-status dot. */
        int finishedStatusRadiusPx();

        boolean singleLineMode();

        boolean schemeApplied();

        int schemeTextColor();

        boolean canAnimateSelection(boolean eligible);

        boolean isPagerMoving();

        boolean isTerminalPageSwitchInProgress();

        boolean pagerOwnsVisuals();

        boolean allowCloseHeirSelectionAnimation();

        void closeSession(TerminalSession session);

        void applyAddButtonSchemeBackground();
    }

    private final Host mHost;
    private final TabTitleLayoutRenderer mTitleLayout;
    private final TabBackgroundRenderer mBackground;

    public TabStripRenderer(Host host, TabTitleLayoutRenderer titleLayout,
                     TabBackgroundRenderer background) {
        mHost = host;
        mTitleLayout = titleLayout;
        mBackground = background;
    }

    /** Inflate a brand-new tab view and populate it (this method calls populateTabView itself). */
    public View createTabView(TermuxSession termuxSession, int position, boolean isSelected) {
        LayoutInflater inflater = LayoutInflater.from(mHost.activity());
        View tabView = inflater.inflate(R.layout.item_session_tab, mHost.tabsContainer(), false);

        // Apply the configured tab height (compact single-line vs tall two-line).
        mHost.ensureDimens();
        applyTabHeight(tabView, mHost.tabHeightPx());

        // populateTabView() binds the click listeners itself; setting them here would be
        // immediately overwritten anyway.
        populateTabView(tabView, termuxSession, position, isSelected);
        return tabView;
    }

    /**
     * Binds one tab view to its session and applies the full visual state.
     *
     * <p>Listeners re-attach only when the session mapped to this view changed: updateTabs()
     * reuses views by position, so after a middle close the views shift down — without
     * rebinding, the old closure would still reference the dead session.
     */
    public void populateTabView(View tabView, TermuxSession termuxSession, int position,
                         boolean isSelected) {
        mHost.ensureDimens();
        // The window shape can change between two populate passes (a bubble resize has no
        // configuration callback). ensureDimens() then flips single-line mode / tab height;
        // re-assert the height here so a tab can never keep the previous mode's pill height
        // while its title is re-wrapped for the new line count.
        applyTabHeight(tabView, mHost.tabHeightPx());
        final boolean freshState = tabView.getTag(R.id.session_tab_render_state_tag) == null;
        State state = State.forView(tabView);
        // Resolved once, in the State constructor — never findViewById again.
        final TextView titleView = state.titleView;
        final ImageButton closeButton = state.closeButton;
        if (titleView == null) {
            return;
        }

        final TermuxActivity activity = mHost.activity();
        TerminalSession terminalSession = termuxSession.getTerminalSession();

        // (Re)bind the session reference and the click listeners only when the session mapped
        // to this view changed (structural reuse after a middle tab closed). Keeps the
        // stale-closure fix without allocating three lambdas per tab per animation frame.
        final boolean sessionChanged = isSessionChanged(state, terminalSession, freshState);
        if (sessionChanged) {
            state.session = terminalSession;
            bindSessionListeners(tabView, terminalSession, activity, closeButton);
        }

        // Max lines (single-line or two-line mode): apply only on change — setMaxLines()
        // requests a relayout unconditionally.
        final boolean linesChanged = applyDesiredMaxLines(titleView, state);

        // A fresh tab appears with its close icon already in place; only a live selection
        // change fades it in. GONE lets the title use the close footprint when inactive.
        final boolean animateSelection = resolveAnimateSelection(tabView, freshState,
                linesChanged);

        boolean titleChanged = false;
        if (terminalSession != null) {
            titleChanged = applyDisplayTitle(state, terminalSession, activity);
            applySessionAppearance(tabView, state, titleView, closeButton, terminalSession,
                    freshState, activity);
        }

        // A title refresh during an active selection must not cancel the shift and snap the
        // label to its final position. Re-target the running shift from the label's current
        // visual position instead. Reused views and line-count changes are structural and
        // still land without an animation.
        final boolean continueTitleShift = resolveContinueTitleShift(titleChanged,
                sessionChanged, linesChanged, state);

        // Selection, close visibility, padding, background and title geometry are one visual
        // state. The populate path and the live selection path both go through this helper.
        applyTabVisualState(tabView, state, isSelected, animateSelection,
                needsTitleLayout(state, titleChanged, linesChanged),
                continueTitleShift, shouldApplyBackground());
        applyProgress(tabView, terminalSession);
        applyCommandStatus(tabView, terminalSession, isSelected);
    }

    /**
     * Bind the session's OSC 9;4 state to the tab background. Callers that only have a progress
     * update use this instead of a full title/populate pass.
     */
    public void applyProgress(@NonNull View tabView, @Nullable TerminalSession terminalSession) {
        if (terminalSession == null) {
            mBackground.applyProgress(tabView,
                TerminalSession.GHOSTTY_PROGRESS_STATE_NONE, -1, 0, null);
            return;
        }
        final int state = terminalSession.getGhosttyProgressState();
        final TerminalColors colors = terminalSession.getEmulator() == null
            ? null : terminalSession.getEmulator().mColors;
        mBackground.applyProgress(tabView, state, terminalSession.getGhosttyProgressValue(),
            TerminalColors.getProgressColor(state, colors), terminalSession);
    }

    /**
     * Bind the session's OSC 133 command status to the tab background's leading ink. A running
     * command uses the rotating loading arc; a finished command uses the smaller dot. Both use
     * the close button's outer inset, slot width and gap, so an inactive title moves only far
     * enough to leave that bookend in the already-freed close footprint. A selected tab keeps
     * the old close geometry; its terminally-finished status is dismissed rather than carried
     * over.
     */
    public void applyCommandStatus(@NonNull View tabView, @Nullable TerminalSession terminalSession) {
        applyCommandStatus(tabView, terminalSession, State.forView(tabView).selected);
    }

    private void applyCommandStatus(@NonNull View tabView,
                                    @Nullable TerminalSession terminalSession,
                                    boolean selected) {
        mHost.ensureDimens();
        final State state = State.forView(tabView);
        final boolean wasVisible = state.commandStatusVisible;
        updateCommandStatusState(state, terminalSession, selected);
        final TabProgressDrawable drawable = commandStatusDrawable(tabView, state);
        if (drawable != null) {
            final boolean running = state.commandStatusRunning;
            drawable.setCommandStatus(state.commandStatusColor,
                running ? mHost.statusInsetPx() : mHost.finishedStatusInsetPx(),
                running ? mHost.statusRadiusPx() : mHost.finishedStatusRadiusPx(),
                running);
        }
        applyTitleContentDescription(state);

        if (shouldRelayoutForCommandStatus(state, wasVisible, selected, tabView)) {
            // An inactive tab gained or lost its dot. Re-apply the title's status-aware slot
            // instead of reserving that space permanently on every tab.
            mTitleLayout.applySidePadding(tabView, state, false);
            mTitleLayout.applyTitleLayoutWithShift(state, false,
                mHost.canAnimateSelection(true));
        }
    }

    /** Resolve the session's status into the tab's cached dot state. */
    private void updateCommandStatusState(State state, @Nullable TerminalSession session,
                                          boolean selected) {
        int status = session == null
            ? TerminalSession.GHOSTTY_COMMAND_STATUS_UNKNOWN
            : session.getGhosttyCommandStatusForDisplay();
        final TerminalColors colors = session == null || session.getEmulator() == null
            ? null : session.getEmulator().mColors;
        final int statusColor = TerminalColors.getCommandStatusColor(status, colors);
        if (selected && session != null && isFinishedCommandStatus(status)) {
            // Keep the dot's colour behind the selection fade, but drop the session status now
            // so switching away cannot bring the finished marker back.
            state.commandStatusFadingOut = true;
            state.commandStatusFadeColor = statusColor;
            state.commandStatusVisible = false;
            state.commandStatusRunning = false;
            state.commandStatusDescription = null;
            state.commandStatusColor = statusColor;
            session.dismissFinishedCommandStatus();
            // The reset callback may have repainted with the unknown colour; keep the old ink
            // for the selection fade that is already running.
            state.commandStatusVisible = false;
            state.commandStatusDescription = null;
            state.commandStatusColor = state.commandStatusFadeColor;
        } else if (status != TerminalSession.GHOSTTY_COMMAND_STATUS_UNKNOWN) {
            state.commandStatusFadingOut = false;
            state.commandStatusColor = statusColor;
            state.commandStatusVisible = true;
            state.commandStatusRunning =
                status == TerminalSession.GHOSTTY_COMMAND_STATUS_RUNNING;
            state.commandStatusDescription = commandStatusDescription(status);
        } else if (selected && state.commandStatusFadingOut) {
            // The dismissal callback repaints while the selection tint is still fading. Keep
            // the old colour until the dot is fully transparent.
            state.commandStatusColor = state.commandStatusFadeColor;
            state.commandStatusRunning = false;
            state.commandStatusDescription = null;
        } else {
            state.commandStatusFadingOut = false;
            state.commandStatusColor = statusColor;
            state.commandStatusVisible = false;
            state.commandStatusRunning = false;
            state.commandStatusDescription = null;
        }
    }

    private static TabProgressDrawable commandStatusDrawable(View tabView, State state) {
        if (state.bgDrawable == null && tabView.getBackground() instanceof TabProgressDrawable) {
            state.bgDrawable = (TabProgressDrawable) tabView.getBackground();
        }
        return state.bgDrawable;
    }

    private boolean shouldRelayoutForCommandStatus(State state, boolean wasVisible,
                                                   boolean selected, View tabView) {
        return wasVisible != state.commandStatusVisible
            && !selected
            && state.title != null
            && !mHost.pagerOwnsVisuals()
            && !isClosingTab(tabView);
    }

    private static boolean isFinishedCommandStatus(int status) {
        return status == TerminalSession.GHOSTTY_COMMAND_STATUS_SUCCESS
            || status == TerminalSession.GHOSTTY_COMMAND_STATUS_ERROR
            || status == TerminalSession.GHOSTTY_COMMAND_STATUS_CANCELLED;
    }

    /** Keep the full title and the command status in one screen-reader description. */
    static void applyTitleContentDescription(@NonNull State state) {
        if (state.titleView == null) {
            return;
        }
        final String title = state.title != null
            ? state.title : state.titleView.getText().toString();
        final String description;
        if (state.commandStatusDescription == null) {
            description = title;
        } else if (TextUtils.isEmpty(title)) {
            description = state.commandStatusDescription;
        } else {
            description = title + ", " + state.commandStatusDescription;
        }
        if (!TextUtils.equals(state.titleView.getContentDescription(), description)) {
            state.titleView.setContentDescription(description);
        }
    }

    @Nullable
    private String commandStatusDescription(int status) {
        switch (status) {
            case TerminalSession.GHOSTTY_COMMAND_STATUS_RUNNING:
                return mHost.activity().getString(R.string.tab_command_running);
            case TerminalSession.GHOSTTY_COMMAND_STATUS_SUCCESS:
                return mHost.activity().getString(R.string.tab_command_success);
            case TerminalSession.GHOSTTY_COMMAND_STATUS_ERROR:
                return mHost.activity().getString(R.string.tab_command_error);
            case TerminalSession.GHOSTTY_COMMAND_STATUS_CANCELLED:
                return mHost.activity().getString(R.string.tab_command_cancelled);
            default:
                return null;
        }
    }

    private static boolean isSessionChanged(@NonNull State state,
                                            @Nullable TerminalSession terminalSession,
                                            boolean freshState) {
        return freshState || state.session != terminalSession;
    }

    private boolean applyDesiredMaxLines(@NonNull TextView titleView, @NonNull State state) {
        int desiredMaxLines = mHost.singleLineMode() ? 1 : 2;
        if (state.maxLines == desiredMaxLines) {
            return false;
        }
        state.maxLines = desiredMaxLines;
        titleView.setMaxLines(desiredMaxLines);
        return true;
    }

    private boolean resolveAnimateSelection(@NonNull View tabView, boolean freshState,
                                            boolean linesChanged) {
        final boolean closing =
                Boolean.TRUE.equals(tabView.getTag(R.id.session_tab_closing_tag));
        return mHost.canAnimateSelection(!freshState && !linesChanged && !closing);
    }

    private static boolean applyDisplayTitle(@NonNull State state,
                                             @NonNull TerminalSession terminalSession,
                                             @NonNull TermuxActivity activity) {
        String displayTitle = SessionTitleUtils.resolveDisplayName(activity,
                terminalSession.mSessionName, terminalSession.getTitle());
        // The state keeps the full title; the title layout builds the visible prefix.
        boolean titleChanged = !TextUtils.equals(state.title, displayTitle);
        if (titleChanged) {
            state.title = displayTitle;
        }
        return titleChanged;
    }

    private static boolean resolveContinueTitleShift(boolean titleChanged, boolean sessionChanged,
                                                     boolean linesChanged, @NonNull State state) {
        return titleChanged && !sessionChanged && !linesChanged
                && (state.titleShiftAnimator != null || state.titleTruncationAnimator != null);
    }

    private static boolean needsTitleLayout(@NonNull State state, boolean titleChanged,
                                            boolean linesChanged) {
        return titleChanged || linesChanged || state.maxWidthApplied < 0;
    }

    private boolean shouldApplyBackground() {
        return !mHost.isTerminalPageSwitchInProgress() && !mHost.isPagerMoving();
    }

    private void bindSessionListeners(@NonNull View tabView,
                                      @Nullable TerminalSession terminalSession,
                                      @NonNull TermuxActivity activity,
                                      @Nullable ImageButton closeButton) {
        // Bind the session reference onto the view so the close transaction can locate the exact
        // tab to animate without relying on positional index (which shifts as other tabs
        // open/close).
        tabView.setTag(R.id.session_tab_session_tag, terminalSession);
        // Instant switch (animate=false): the pager jumps straight to the target page with
        // no smooth scroll, so no intermediate onPageScrolled events scroll the tab strip
        // through or highlight the in-between tabs. The clicked tab activates immediately.
        tabView.setOnClickListener(v -> {
            if (terminalSession != null) {
                activity.getTermuxTerminalSessionClient().setCurrentSession(terminalSession,
                        false, false);
            }
        });
        // The drag controller owns long-press. Keep rename available to accessibility services.
        tabView.setOnLongClickListener(null);
        tabView.setOnTouchListener(mHost.tabTouchListener());
        ViewCompat.replaceAccessibilityAction(tabView,
                AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_LONG_CLICK,
                activity.getString(R.string.title_rename_session),
                (view, arguments) -> {
                    if (terminalSession != null) {
                        activity.getTermuxTerminalSessionClient().renameSession(terminalSession);
                    }
                    return true;
                });
        if (closeButton != null) {
            closeButton.setOnClickListener(v -> {
                if (terminalSession != null) {
                    mHost.closeSession(terminalSession);
                }
            });
        }
    }

    private void applySessionAppearance(@NonNull View tabView, @NonNull State state,
                                        @NonNull TextView titleView,
                                        @Nullable ImageButton closeButton,
                                        @NonNull TerminalSession terminalSession,
                                        boolean freshState, @NonNull TermuxActivity activity) {
        // Text colour, close tint and strike-through derive solely from (running, exit).
        boolean sessionRunning = terminalSession.isRunning();
        int exitStatus = terminalSession.getExitStatus();
        boolean isErrorTab = !sessionRunning && exitStatus != 0;
        tabView.setTag(R.id.session_tab_error_tag, isErrorTab);
        // The colour also depends on the scheme's text colour, so a scheme change must be
        // part of the diff — otherwise the (no longer invalidated) cache would keep the
        // previous scheme's colour forever.
        final int schemeTextColor = mHost.schemeTextColor();
        if (!needsColorRefresh(state, freshState, sessionRunning, exitStatus, isErrorTab,
                schemeTextColor)) {
            return;
        }
        state.running = sessionRunning;
        state.exitStatus = exitStatus;
        state.errorColor = isErrorTab;
        state.textColorApplied = schemeTextColor;
        // Red for finished-with-error sessions, otherwise scheme foreground.
        if (isErrorTab) {
            int errorColor = androidx.core.content.ContextCompat.getColor(
                    activity, com.termux.shared.R.color.terminal_tab_text_error);
            titleView.setTextColor(errorColor);
        } else if (mHost.schemeApplied()) {
            titleView.setTextColor(schemeTextColor);
        }
        // Close-icon colour from the scheme.
        if (closeButton != null && mHost.schemeApplied()) {
            closeButton.setColorFilter(schemeTextColor, android.graphics.PorterDuff.Mode.SRC_ATOP);
        }
        // Strike through for finished sessions.
        SessionAppearanceUtils.applyFinishedSessionStyling(titleView, sessionRunning,
                exitStatus,
                androidx.core.content.ContextCompat.getColor(activity, com.termux.shared.R.color.terminal_tab_text_error),
                schemeTextColor);
    }

    private static boolean needsColorRefresh(@NonNull State state, boolean freshState,
                                             boolean sessionRunning, int exitStatus,
                                             boolean isErrorTab, int schemeTextColor) {
        return freshState || state.running != sessionRunning
                || state.exitStatus != exitStatus || state.errorColor != isErrorTab
                || state.textColorApplied != schemeTextColor;
    }

    /**
     * Applies selection, close visibility, padding, background and title geometry to one tab.
     *
     * @param applyBackground false while a pager scroll interpolates the tint itself
     */
    public void applyTabVisualState(View tabView, State state, boolean isSelected,
                             boolean animateSelection, boolean forceTitleLayout,
                             boolean continueTitleShift, boolean applyBackground) {
        if (mHost.pagerOwnsVisuals() && !mHost.allowCloseHeirSelectionAnimation()) {
            // A pager scroll owns close opacity and label displacement until it settles. Leave the
            // pre-gesture selection in place so onPageScrolled() can interpolate from it by
            // positionOffset. A title refresh may still need to render new text; keep the current
            // close visibility so the swipe ghost/alpha is not disturbed.
            applyPagerOwnedTitle(tabView, state, forceTitleLayout);
            return;
        }

        final boolean selectionChanged = applySelectionState(tabView, state, isSelected);
        applyBackgroundIfNeeded(tabView, isSelected, animateSelection, applyBackground);
        if (isClosingTab(tabView)) {
            // The close animation owns this tab's width and content. Only its tint follows the
            // new active tab; touching the close button/padding/title here would resize the
            // fading tab mid-animation.
            state.selected = isSelected;
            state.swipeTitleShifted = false;
            return;
        }

        final boolean closeVisibilityChanged = mTitleLayout.setCloseButtonVisible(state, isSelected,
                animateSelection);
        mTitleLayout.applySidePadding(tabView, state, isSelected && state.closeButton != null);
        applyTitleIfNeeded(state, isSelected, animateSelection, forceTitleLayout,
                continueTitleShift, selectionChanged, closeVisibilityChanged);
        state.selected = isSelected;
    }

    private static boolean applySelectionState(@NonNull View tabView, @NonNull State state,
                                               boolean isSelected) {
        final boolean selectionChanged = state.selected != isSelected;
        if (selectionChanged) {
            state.selected = isSelected;
            tabView.setSelected(isSelected);
        }
        return selectionChanged;
    }

    private void applyBackgroundIfNeeded(@NonNull View tabView, boolean isSelected,
                                         boolean animateSelection, boolean applyBackground) {
        if (!mHost.schemeApplied() || !applyBackground) {
            return;
        }
        // A tap/close selection fades the tint in step with the close icon and title shift.
        // A pager swipe passes applyBackground=false: onPageScrolled() owns the ratio there.
        mBackground.animate(tabView, isSelected, animateSelection);
    }

    private static boolean isClosingTab(@NonNull View tabView) {
        return Boolean.TRUE.equals(tabView.getTag(R.id.session_tab_closing_tag));
    }

    private void applyPagerOwnedTitle(View tabView, State state, boolean forceTitleLayout) {
        if (!forceTitleLayout || state.title == null
                || Boolean.TRUE.equals(tabView.getTag(R.id.session_tab_closing_tag))) {
            return;
        }
        final boolean closeVisible = state.closeButton != null
                && state.closeButton.getVisibility() == View.VISIBLE;
        mTitleLayout.applyTitleLayout(state, closeVisible);
    }

    private void applyTitleIfNeeded(State state, boolean isSelected, boolean animateSelection,
            boolean forceTitleLayout, boolean continueTitleShift, boolean selectionChanged,
            boolean closeVisibilityChanged) {
        if (state.title == null) {
            return;
        }
        if (!forceTitleLayout && !selectionChanged && !closeVisibilityChanged) {
            return;
        }
        mTitleLayout.applyTitleLayoutWithShift(state, isSelected && state.closeButton != null,
                shouldAnimateShift(animateSelection, continueTitleShift, selectionChanged,
                        closeVisibilityChanged));
    }

    private static boolean shouldAnimateShift(boolean animateSelection, boolean continueTitleShift,
                                              boolean selectionChanged,
                                              boolean closeVisibilityChanged) {
        final boolean wantShift = animateSelection
                && (selectionChanged || closeVisibilityChanged);
        final boolean keepShift = continueTitleShift
                && !selectionChanged && !closeVisibilityChanged;
        return wantShift || keepShift;
    }

    /**
     * Applies selection, close visibility and background state to every tab.
     *
     * <p>While the pager owns the visuals, only stop tab-local tint animators: title and close
     * interpolation belong to {@code onPageScrolled()}. A tap/close path also clears any
     * leftover swipe shift and recolours the (+) button.</p>
     */
    public void applySelection(int index, boolean pagerOwnsVisuals, boolean animateSelection) {
        final ViewGroup container = mHost.tabsContainer();
        if (container == null) {
            return;
        }
        final int tabCount = container.getChildCount() - 1;
        for (int i = 0; i < tabCount; i++) {
            final View tabView = container.getChildAt(i);
            if (tabView == null) {
                continue;
            }
            final State state = State.forView(tabView);
            if (pagerOwnsVisuals) {
                TabBackgroundRenderer.cancel(state);
            }
            // A truncated title may have been left at the swipe's intermediate fade edge.
            // Force its resting layout when the pager hands the visuals back, even if the
            // selection itself did not change (a cancelled swipe).
            final boolean forceTitle = !pagerOwnsVisuals && state.swipeTitleShifted;
            applyTabVisualState(tabView, state, i == index, animateSelection,
                    forceTitle, false, !pagerOwnsVisuals);
            applyCommandStatus(tabView, state.session, i == index);
        }
        if (pagerOwnsVisuals) {
            return;
        }

        // A cancelled swipe can leave a sub-pixel translation on a tab whose selection did not
        // change. The selection loop above only re-lays out changed tabs, so clear the rest.
        for (int i = 0; i < tabCount; i++) {
            final View tabView = container.getChildAt(i);
            if (tabView == null) {
                continue;
            }
            mTitleLayout.clearSwipeShift(State.forView(tabView));
        }
        mHost.applyAddButtonSchemeBackground();
    }

    /** Re-apply height, max-lines, side padding and title layout to existing tabs. */
    public void applyHeightMode(int heightPx, boolean singleLine) {
        final ViewGroup container = mHost.tabsContainer();
        if (container == null) {
            return;
        }
        final int tabCount = container.getChildCount() - 1;
        for (int i = 0; i < tabCount; i++) {
            final View tabView = container.getChildAt(i);
            if (tabView == null) {
                continue;
            }
            applyTabHeight(tabView, heightPx);
            final State state = State.forView(tabView);
            final boolean closeVisible = state.closeButton != null
                    && state.closeButton.getVisibility() == View.VISIBLE;
            mTitleLayout.applySidePadding(tabView, state, closeVisible);
            if (state.titleView != null) {
                // Keep the per-tab cache in step with the view instead of invalidating it.
                // A recreated state has no full title, so the title layout would return early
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
                mTitleLayout.applyTitleLayoutWithShift(state, closeVisible, false);
            }
        }
    }

    public static void applyTabHeight(@androidx.annotation.NonNull View tabView, int heightPx) {
        ViewGroup.LayoutParams lp = tabView.getLayoutParams();
        if (lp == null || lp.height == heightPx) {
            return;
        }
        lp.height = heightPx;
        tabView.setLayoutParams(lp);
    }

    /** Put a detached closing tab back into its reusable, fully opaque state. */
    public static void resetClosedView(View tabView) {
        tabView.setAlpha(1f);
        ViewGroup.LayoutParams lp = tabView.getLayoutParams();
        if (lp != null) {
            lp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
            tabView.setLayoutParams(lp);
        }
        State state = State.fromView(tabView);
        if (state != null) {
            final ValueAnimator shift = state.titleShiftAnimator;
            state.titleShiftAnimator = null;
            if (shift != null) {
                shift.cancel();
            }
            TabTitleLayoutRenderer.cancelTruncationTransition(state);
            state.titleTransition = null;
            state.titleFadeFraction = 0f;
            state.commandStatusColor = 0;
            state.commandStatusVisible = false;
            state.commandStatusRunning = false;
            state.commandStatusFadingOut = false;
            state.commandStatusFadeColor = 0;
            state.commandStatusDescription = null;
            if (state.titleView != null) {
                state.titleView.setTranslationX(0f);
            }
            state.swipeTitleShifted = false;
            TabTitleLayoutRenderer.cancelCloseFade(state);
            TabBackgroundRenderer.cancel(state);
            TabSwipeGhosts.remove(state);
            if (state.closeButton != null) {
                state.closeButton.setAlpha(TabTitleLayoutRenderer.CLOSE_REST_ALPHA);
                state.closeButton.setTranslationX(0f);
                TabTitleLayoutRenderer.setCloseClickable(state.closeButton,
                        state.closeButton.getVisibility() == View.VISIBLE);
            }
        }
        tabView.setTag(R.id.session_tab_closing_tag, null);
    }

    /**
     * Cached per-tab render state stored as the {@link R.id#session_tab_render_state_tag} tag.
     * Makes a title-only refresh a pure diff: every visual attribute is re-applied only when it
     * actually changed.
     */
    public static final class State {
        public final View root;
        public final TextView titleView;
        public final ImageButton closeButton;
        public TerminalSession session;
        public String title;
        public int maxLines = -1;
        public int padStart = -1;
        public int padEnd = -1;
        public int stableWidthPx = -1;
        public int titleContentWidthPx = -1;
        public int titleWidthPx = -1;
        public int selectedTitleWidthPx = -1;
        public int inactiveTitleWidthPx = -1;
        public int selectedCloseMarginPx = -1;
        public int selectedTitleStartPx = -1;
        public int inactiveTitleStartPx = -1;
        public boolean titleTruncated;
        public int maxWidthApplied = -1;
        public int closeMarginApplied = -1;
        public int bgColor;
        public float bgActiveRatio;
        public boolean bgValid = false;
        public int bgStrokeWidth = -1;
        public int bgStrokeColor = 0;
        public int progressState = TerminalSession.GHOSTTY_PROGRESS_STATE_NONE;
        public int progressValue = -1;
        public int progressColor;
        public int commandStatusColor = 0;
        public boolean commandStatusVisible;
        /** True while the command is still running and should use the loading arc. */
        public boolean commandStatusRunning;
        /** True while a finished dot is fading out under a newly selected tab. */
        public boolean commandStatusFadingOut;
        public int commandStatusFadeColor = 0;
        /** Status suffix kept in the title's accessibility description. */
        @Nullable public String commandStatusDescription;
        public boolean surfaceOverlay;
        public int surfaceElevation = -1;
        public int surfaceShadowColor;
        public boolean selected;
        public boolean running = true;
        public int exitStatus;
        public boolean errorColor;
        public int textColorApplied = 0;
        public TabProgressDrawable bgDrawable;
        @Nullable public ValueAnimator titleShiftAnimator;
        @Nullable public ValueAnimator titleTruncationAnimator;
        /** Endpoint renders reused by every truncation animation frame. */
        @Nullable public TabTitleRenderer.TitleTransition titleTransition;
        /** 0 = inactive (wide) truncation, 1 = selected (narrow); fractional while animating. */
        public float titleFadeFraction;
        @Nullable public ValueAnimator closeFadeAnimator;
        @Nullable public ValueAnimator bgAnimator;
        @Nullable public Drawable swipeCloseGhost;
        public boolean swipeCloseGhostAttached;
        public float swipeCloseAlpha;
        public boolean swipeTitleShifted;

        public State(View tabView) {
            root = tabView;
            titleView = tabView.findViewById(R.id.session_tab_title);
            closeButton = tabView.findViewById(R.id.session_tab_close);
            if (titleView != null) {
                TextFade.applyFadeContract(titleView);
            }
        }

        /** Render state for {@code tabView}, created (and view-resolved) on first use. */
        @NonNull
        public static State forView(@NonNull View tabView) {
            State state = (State) tabView.getTag(R.id.session_tab_render_state_tag);
            if (state == null) {
                state = new State(tabView);
                tabView.setTag(R.id.session_tab_render_state_tag, state);
            }
            return state;
        }

        /** Existing render state for {@code tabView}, or null when it has none yet. */
        @Nullable
        public static State fromView(@Nullable View tabView) {
            return tabView == null
                    ? null
                    : (State) tabView.getTag(R.id.session_tab_render_state_tag);
        }
    }
}
