package com.termux.app.terminal.overview;

import android.app.Activity;
import android.content.res.Resources;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ScrollView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.app.TermuxService;
import com.termux.app.terminal.io.SessionUiStateStore;
import com.termux.app.terminal.panel.TabPanelLayout;
import com.termux.app.terminal.pager.SessionPagerManager;
import com.termux.app.terminal.session.TermuxTerminalSessionActivityClient;
import com.termux.app.terminal.shared.TabStripMetrics;
import com.termux.app.terminal.ui.TermuxColorSchemeManager;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

/**
 * The activity surface the overview controller is allowed to touch.
 *
 * <p>This is one contract, not a set of one-role interfaces. Helpers that need only a slice of
 * the activity still declare their own small {@code Host} interface next to their work; this
 * composite is what the controller receives and what {@link com.termux.app.TermuxActivity}
 * implements.</p>
 */
public interface OverviewHost {

    @NonNull
    Activity getContext();

    @NonNull
    Views getViews();

    @Nullable
    TermuxService getTermuxService();

    @Nullable
    TerminalSession getCurrentSession();

    TermuxTerminalSessionActivityClient getTermuxTerminalSessionClient();

    @NonNull
    SessionUiStateStore getTextInputState();

    void saveSessionSnapshot();

    void dismissMessageHistoryPopup();

    void dismissAutoCompleteSuggestions();

    @Nullable
    Window getWindow();

    @Nullable
    View getCurrentFocus();

    void setSessionOverviewRestoringFocus(boolean restoring);

    void onSessionOverviewOpening();

    void onSessionOverviewClosing();

    void onSessionOverviewClosed(boolean tabPanelGhostHandedOff);

    /** Start fading the status-bar progress band out over the first half of the opening flight. */
    void beginOverviewProgressHide();

    /** Fade the selected session's status-bar band in over the second half of the closing flight. */
    void beginOverviewProgressReveal(@NonNull TerminalSession session);

    /** Drop a phase-driven band hand-off and return to the normal session-driven updates. */
    void endOverviewProgressReveal();

    /** Abort a phase-driven band hand-off while the overview stays open. */
    void cancelOverviewProgressReveal();

    @NonNull
    TermuxAppSharedPreferences getPreferences();

    TermuxColorSchemeManager getColorSchemeManager();

    boolean isCachedSchemeLight();

    int getWindowBackgroundColor();

    int getSchemeWindowBackgroundColor();

    int getSessionWindowBackgroundColor(@Nullable TerminalSession session);

    int getEffectiveBackgroundTransparency();

    int getFloatingButtonFill();

    int getFloatingButtonStroke();

    int getButtonBg();

    int getButtonText();

    boolean isWallpaperVisibleBehindTerminal();

    void applyWindowBackgroundColor(int color);

    void applySchemeColors();

    void applyOverviewWindowBackground(int color);

    @Nullable
    ImageButton getFloatingButton();

    boolean isTextInputToggleButtonEnabled();

    boolean isTextInputVisible();

    boolean isTextInputPanelOverTerminal();

    int computeSettledFloatingButtonMarginEndForSession(@Nullable TerminalSession session);

    int getFloatingButtonLayoutMarginEnd(@NonNull ImageButton toggle);

    void applyFloatingButtonMarginEnd(int marginEndPx);

    void updateToggleTextInputButtonIcon();

    void fadeInOverviewFloatingControls();

    void releaseOverviewOpeningLift();

    boolean isSessionOverviewShowing();

    TabStripMetrics.Ops getTabsStripOps();

    SessionPagerManager getSessionPagerManager();

    TerminalView getActiveTerminalView();

    boolean hideTextInputPanelForOverview();

    void hideSoftKeyboardForOverview(@Nullable View target);

    void restoreSoftKeyboardForOverview(@Nullable View target, boolean showKeyboard);

    void restoreTextInputPanelAfterOverview(boolean fadeControls, boolean showKeyboard);

    View prepareExtraKeysPanelForOverview();

    void startExtraKeysPanelHideForOverview();

    void keepExtraKeysPanelHiddenForOverview();

    void showExtraKeysPanelAfterOverview();

    void cancelExtraKeysPanelOverview();

    boolean computeImeVisibility();

    int[] getTerminalContentViewportForOverview();

    boolean isTabPanelAtBottom();

    boolean isTabPanelOverTerminal();

    int getTerminalFontSizeDp();

    int getSessionOverviewFontSizeDp();

    Resources getResources();

    String getString(int resId, Object... formatArgs);

    /** The activity-owned views the session overview draws into, resolved once after inflation. */
    final class Views {
        @NonNull public final FrameLayout overlay;
        /**
         * Floating add-session button. It is a sibling of the overlay, not a child: the root view
         * already keeps its content area clear of the navigation bar, and this way the button
         * stays out of the overlay's transition bookkeeping.
         */
        @Nullable public final ImageButton addButton;
        @NonNull public final SessionOverviewGridView grid;
        @NonNull public final LayoutInflater inflater;
        @Nullable public final FrameLayout ghostLayer;
        @Nullable public final ScrollView scrollView;
        @Nullable public final View contentArea;
        @Nullable public final TabPanelLayout tabPanel;
        @Nullable public final ViewGroup rootView;
        @NonNull public final View newSessionTabButton;
        @NonNull public final View inputPanel;

        public Views(@NonNull Activity activity) {
            overlay = activity.findViewById(R.id.session_overview);
            addButton = activity.findViewById(R.id.session_overview_add_button);
            grid = activity.findViewById(R.id.session_overview_grid);
            ghostLayer = activity.findViewById(R.id.session_overview_ghost_layer);
            scrollView = activity.findViewById(R.id.session_overview_scroll);
            contentArea = activity.findViewById(R.id.activity_termux_root_relative_layout);
            tabPanel = activity.findViewById(R.id.session_tabs_container);
            final View root = activity.findViewById(R.id.activity_termux_root_view);
            rootView = root instanceof ViewGroup ? (ViewGroup) root : null;
            newSessionTabButton = activity.findViewById(R.id.new_session_tab_button);
            inputPanel = activity.findViewById(R.id.terminal_toolbar_text_input_container);
            inflater = LayoutInflater.from(activity);
        }
    }
}
