package com.termux.app;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextUtils;
import android.view.ContextMenu;
import android.view.ContextMenu.ContextMenuInfo;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewParent;
import android.view.Window;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.ImageButton;
import android.util.AttributeSet;
import android.view.WindowInsets;
import android.widget.LinearLayout;

import androidx.core.graphics.Insets;
import android.widget.ListView;
import android.widget.RelativeLayout;
import android.widget.TextView;
import android.widget.Toast;
import androidx.annotation.RequiresApi;
import androidx.core.content.ContextCompat;
import androidx.core.view.WindowInsetsCompat;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.R;
import com.termux.app.api.file.FileReceiverActivity;
import com.termux.app.attachments.AttachmentPicker;
import com.termux.app.bubble.TermuxBubbleManager;
import com.termux.app.notification.TermuxTerminalNotificationDispatcher;
import com.termux.app.terminal.TerminalWindowBackgroundDrawable;
import com.termux.app.terminal.overview.OverviewHost;
import com.termux.app.terminal.shared.TabStripMetrics;
import com.termux.app.terminal.session.TermuxServiceConnectionManager;
import com.termux.app.terminal.session.TermuxSessionSnapshotManager;
import com.termux.app.terminal.pager.SessionPagerManager;
import com.termux.app.terminal.overview.SessionOverviewController;
import com.termux.app.terminal.panel.TabPanelOverlayController;
import com.termux.app.terminal.shared.TabPanelOverTerminalMode;
import com.termux.app.terminal.io.TermuxTerminalExtraKeys;
import com.termux.shared.activities.ReportActivity;
import com.termux.shared.activity.ActivityUtils;
import com.termux.shared.data.IntentUtils;
import com.termux.shared.android.PermissionUtils;
import com.termux.shared.interact.ShareUtils;
import com.termux.shared.interact.ToastUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_ACTIVITY;
import com.termux.app.activities.HelpActivity;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.shared.termux.settings.preferences.TermuxPreferenceConstants;
import com.termux.app.terminal.tabs.TermuxSessionTabsController;
import com.termux.app.terminal.session.TermuxTerminalViewClient;
import com.termux.app.terminal.ui.TermuxColorSchemeManager;
import com.termux.app.terminal.ui.TermuxActivityViewHelper;
import com.termux.app.terminal.ui.TermuxActivityBroadcastManager;
import com.termux.app.terminal.ui.TermuxActivityPopupController;
import com.termux.app.terminal.io.TextInputPanelController;
import com.termux.app.terminal.io.autocomplete.AutoCompleteController;
import com.termux.app.terminal.io.autocomplete.DirectoryHistoryController;
import com.termux.app.terminal.io.autocomplete.DirectoryHistoryPopupController;
import com.termux.app.terminal.io.SessionUiStateStore;
import com.termux.app.terminal.io.autocomplete.MessageHistoryController;
import com.termux.shared.termux.extrakeys.ColorSchemeUtils;
import com.termux.shared.termux.extrakeys.ExtraKeysCompaction;
import com.termux.shared.termux.extrakeys.FontUtils;
import com.termux.shared.termux.extrakeys.ExtraKeysView;
import com.termux.shared.termux.monet.MonetSchemeStore;
import com.termux.shared.termux.interact.TextInputDialogUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxUtils;
import com.termux.shared.termux.settings.properties.TermuxAppSharedProperties;
import com.termux.shared.termux.settings.properties.TermuxPropertyConstants;
import com.termux.shared.termux.theme.TermuxThemeUtils;
import com.termux.shared.theme.NightMode;
import com.termux.shared.theme.ThemeUtils;
import com.termux.shared.view.DisplayCutoutUtils;
import com.termux.shared.view.ImeVisibilityDetector;
import com.termux.shared.view.KeyboardUtils;
import com.termux.terminal.TerminalColors;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.terminal.TextStyle;
import com.termux.view.TerminalRenderer;
import com.termux.view.TerminalView;
import com.termux.view.TerminalViewClient;
import com.termux.app.terminal.overview.SessionOverviewTransitionMath;
import com.termux.app.terminal.overview.SessionOverviewMotion;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import com.termux.app.terminal.session.TermuxTerminalSessionActivityClient;

/**
 * A terminal emulator activity.
 * <p/>
 * See
 * <ul>
 * <li>http://www.mongrel-phones.com.au/default/how_to_make_a_local_service_and_bind_to_it_in_android</li>
 * <li>https://code.google.com/p/android/issues/detail?id=6426</li>
 * </ul>
 * about memory leaks.
 *
 * <p>Not {@code final} on purpose: {@link com.termux.app.bubble.TermuxBubbleActivity} extends this
 * class so that the floating bubble window shows <em>this</em> window — the same toolbar, session
 * tabs, extra-keys panel and dialogs — instead of a hand-rolled approximation of it. That subclass
 * only exists to give the bubble its own manifest entry with {@code allowEmbedded} and its own
 * launch mode; it adds no UI of its own.
 */
public class TermuxActivity extends AppCompatActivity implements TextInputPanelController.Host, TermuxActivityPopupController.Host, OverviewHost {

    /**
     * Owns the {@link TermuxService} binding for this activity. Created in {@link #onCreate(Bundle)}
     * and used to start/bind/unbind the service and to access the bound {@link TermuxService}.
     */
    TermuxServiceConnectionManager mServiceConnectionManager;

    /**
     * The terminal view shown in  {@link TermuxActivity} that displays the terminal.
     * <p/>
     * With the horizontal session pager (ViewPager2), this field is a <em>dynamic</em> pointer to
     * the {@link TerminalView} of the <b>currently selected</b> page. It is updated in
     * {@link #onTerminalPageSelected(int)} whenever the user swipes to a different session, so the
     * rest of the codebase that calls {@link #getTerminalView()} keeps working unchanged.
     */
    TerminalView mTerminalView;

    /**
     * Manager that owns all ViewPager2 horizontal session-pager logic (page selection, adapter
     * sync, IME-churn guards). Created in {@link #setTermuxTerminalViewAndClients()} once the pager
     * view is resolved.
     */
    SessionPagerManager mSessionPagerManager;

    /** All-sessions overview overlay; null only before the activity content is inflated. */
    @Nullable
    SessionOverviewController mSessionOverviewController;
    /** Activity-owned overview views, resolved once after inflation. */
    private OverviewHost.Views mOverviewViews;

    /** Owns the optional over-terminal tab strip: reveal on pager scroll, alpha fade, lift. */
    @Nullable
    private TabPanelOverlayController mTabPanelOverlayController;

    /** Last terminal size reported by layout, used to refresh overview geometry on change. */
    private int mLastTerminalViewWidth;
    private int mLastTerminalViewHeight;

    public void setPendingInitialSession(@Nullable TerminalSession session) {
        if (mSessionPagerManager != null) {
            mSessionPagerManager.setPendingInitialSession(session);
        }
    }

    public void setColdStartSessionPending(boolean pending) {
        if (mSessionPagerManager != null) {
            mSessionPagerManager.setColdStartSessionPending(pending);
        }
    }

    public boolean isColdStartSessionPending() {
        return mSessionPagerManager != null && mSessionPagerManager.isColdStartSessionPending();
    }

    /** The pager manager — the owner of "which page is active". Null until the pager is set up. */
    @Nullable
    public SessionPagerManager getSessionPagerManager() {
        return mSessionPagerManager;
    }

    /** The all-sessions overview controller, or null before the activity content exists. */
    @Nullable
    public SessionOverviewController getSessionOverviewController() {
        return mSessionOverviewController;
    }

    @NonNull
    @Override
    public Activity getContext() {
        return this;
    }

    @NonNull
    @Override
    public OverviewHost.Views getViews() {
        return mOverviewViews;
    }

    public boolean isSessionOverviewShowing() {
        return mSessionOverviewController != null && mSessionOverviewController.isShowing();
    }

    /**
     * Hide the transient tab strip before the overview takes over the window. Keep the floating
     * controls at their painted lift until the pencil-to-plus flight has captured its source;
     * otherwise the flight starts below an over-terminal strip that was visible a frame ago.
     */
    public void onSessionOverviewOpening() {
        if (mTabPanelOverlayController == null) {
            return;
        }
        mTabPanelOverlayController.holdLiftForOverviewOpening();
    }

    /** The opening flight has captured the pencil, or no flight will run. */
    public void releaseOverviewOpeningLift() {
        if (mTabPanelOverlayController == null) {
            return;
        }
        mTabPanelOverlayController.releaseOverviewOpeningLift();
    }

    /**
     * The overview has closed after an attempt that never produced a closing tab-panel copy.
     * Use the strip's normal reveal path so the fade and 1.5-second idle timer still apply.
     */
    public void onSessionOverviewClosed() {
        onSessionOverviewClosed(false);
    }

    /**
     * The overview has closed and the terminal is visible again.
     *
     * @param tabPanelGhostHandedOff true when the closing overview already faded a copy of the
     *                               strip in and removed it in this same frame. The live strip
     *                               must take over at full opacity; running the normal reveal
     *                               would replay a second fade out of transparency after the
     *                               return animation. A close that belongs to the activity going
     *                               to the background must not flash the strip either way.
     */
    public void onSessionOverviewClosed(boolean tabPanelGhostHandedOff) {
        // The overview's close restores the window background before the pager lands on the
        // selected card. Arm one animated hand-off so that landing fades its band in instead of
        // being mistaken for an instant tab jump. Cleared on the next animation frame if the
        // close returned to the same page and no switch follows.
        mWindowProgressFadeNextSession = true;
        final View decor = getWindow() != null ? getWindow().getDecorView() : null;
        if (decor != null) {
            decor.postOnAnimation(() -> mWindowProgressFadeNextSession = false);
        } else {
            mWindowProgressFadeNextSession = false;
        }
        if (mIsPaused) {
            return;
        }
        if (mTabPanelOverlayController == null) {
            return;
        }
        if (tabPanelGhostHandedOff) {
            mTabPanelOverlayController.showImmediately();
        } else {
            mTabPanelOverlayController.show();
        }
    }

    /**
     * Fade the status-bar progress band out over the first half of the overview opening flight.
     * The overview already owns the backdrop; this only chooses the timing, so the band is gone
     * before the grid finishes settling instead of lingering into the second phase.
     */
    public void beginOverviewProgressHide() {
        mOverviewProgressRevealSession = null;
        mWindowProgressFadeNextSession = false;
        final TerminalWindowBackgroundDrawable background = mWindowBackgroundDrawable;
        if (background == null) {
            return;
        }
        mWindowProgressStatusBarHeight = visibleStatusBarHeightPx();
        background.setStatusBarProgress(
            TerminalSession.GHOSTTY_PROGRESS_STATE_NONE, -1, 0,
            mWindowProgressStatusBarHeight,
            SessionOverviewTransitionMath.OVERVIEW_PROGRESS_FADE_MS);
        mWindowProgressSuppressed = true;
        clearWindowProgressPair();
    }

    /**
     * Fade the selected session's status-bar band in over the second half of the overview close.
     * The pager still points at the page being left until the expansion ends, so the band has to
     * target the closing card's session directly instead of reading the current one.
     */
    public void beginOverviewProgressReveal(@NonNull TerminalSession session) {
        mOverviewProgressRevealSession = session;
        mWindowProgressFadeNextSession = false;
        final TerminalWindowBackgroundDrawable background = mWindowBackgroundDrawable;
        if (background == null) {
            return;
        }
        mWindowProgressStatusBarHeight = visibleStatusBarHeightPx();
        final int state = session.getGhosttyProgressState();
        background.setStatusBarProgress(
            state, session.getGhosttyProgressValue(), progressColorForState(session, state),
            mWindowProgressStatusBarHeight,
            SessionOverviewTransitionMath.OVERVIEW_PROGRESS_FADE_MS);
        mWindowProgressSession = session;
        mWindowProgressSuppressed = false;
        clearWindowProgressPair();
    }

    /** Return the band to normal session-driven updates after the closing page has landed. */
    public void endOverviewProgressReveal() {
        if (mOverviewProgressRevealSession == null) {
            return;
        }
        mOverviewProgressRevealSession = null;
        updateWindowProgress();
    }

    /** Abort a closing hand-off while the overview remains open. */
    public void cancelOverviewProgressReveal() {
        if (mOverviewProgressRevealSession == null) {
            return;
        }
        mOverviewProgressRevealSession = null;
        updateWindowProgress();
    }

    /**
     * The keyguard was dismissed while this window is already in front. Reveal the transient
     * over-terminal strip for its normal 1.5-second interval. A window that was stopped gets the
     * same reveal from {@link #onResume()}; this path covers devices that keep the activity
     * resumed behind the keyguard.
     */
    public void onScreenUnlocked() {
        if (isBubbleWindow() || !mIsVisible || mIsInvalidState || isFinishing()) {
            return;
        }
        if (mIsPaused) {
            // The unlock broadcast can arrive before the resume transaction. Defer so the
            // auto-hide interval starts when the window is actually in front, not behind the
            // dismissing keyguard.
            mRevealTabPanelOnResume = true;
            return;
        }
        revealTabPanelAfterReturn();
    }

    private boolean canRevealTabPanel() {
        return mIsVisible && !mIsPaused && !mIsInvalidState && !isFinishing();
    }

    /**
     * Show the strip without stealing the reveal from the overview. Wait one frame so the
     * resumed layout and any pending lift are settled before the fade starts; the auto-hide
     * interval then begins from the first visible frame rather than from a resume that may still
     * be behind the keyguard.
     */
    private void revealTabPanelAfterReturn() {
        // The bubble is a second TermuxActivity window; its resume is not the app coming back
        // to the front, and its strip is not the full-screen tab bar.
        if (isBubbleWindow()) {
            return;
        }
        final TabPanelOverlayController controller = mTabPanelOverlayController;
        if (controller == null || mIsInvalidState || isFinishing()) {
            return;
        }
        final View panel = findViewById(R.id.session_tabs_container);
        if (panel == null) {
            return;
        }
        panel.postOnAnimation(() -> {
            if (mTabPanelOverlayController != controller) {
                return;
            }
            if (!canRevealTabPanel()) {
                return;
            }
            if (isSessionOverviewShowing()) {
                return;
            }
            // The controller no-ops when the strip is not in over-terminal mode.
            controller.show();
        });
    }

    /**
     * The overview is starting to close. The closing strip copy already sits at its final
     * position, so lift the still-hidden floating controls there before the add-button return
     * flight reads the pencil's destination. Without this the flight lands on the unlifted layout
     * position and the pencil jumps above the strip only when the live panel takes over.
     */
    public void onSessionOverviewClosing() {
        if (mTabPanelOverlayController == null) {
            return;
        }
        mTabPanelOverlayController.prepareLiftForOverviewClose();
    }

    /** Refresh card titles without rebuilding views (OSC titles can update at 10-30 Hz). */
    public void onSessionOverviewTitlesChanged() {
        if (mSessionOverviewController != null) {
            mSessionOverviewController.refreshTitles();
        }
    }

    /**
     * A user action that takes over from the transient tab strip — a touch release in the
     * terminal, typing, an extra key, a scroll, or a press on the input panel and its buttons —
     * starts dismissing the strip instead of leaving it up until the idle timer expires.
     * A touch is reported on release, after it is known not to be a pager swipe, because that
     * gesture reveals the strip rather than dismissing it. The normal hide path owns the fade-out,
     * so repeated fling or key-repeat callbacks cannot restart it.
     */
    public void onTerminalInteraction() {
        if (mTabPanelOverlayController != null) {
            mTabPanelOverlayController.hide();
        }
    }

    /** Refresh the selected-card highlight after the active pager page changed. */
    public void onSessionOverviewSelectionChanged() {
        if (mSessionOverviewController != null) {
            mSessionOverviewController.refreshSelection();
        }
    }

    /**
     * Populate the pager with the live session list and select the initial page. Called from
     * {@link #onServiceConnected} once sessions exist. Honours a pending session requested earlier
     * by {@code setCurrentSession}, otherwise restores the stored/last session.
     */
    public void syncTerminalPagerToService() {
        if (mSessionPagerManager != null) {
            mSessionPagerManager.syncTerminalPagerToService();
        }
    }

    /**
     *  The {@link TerminalViewClient} interface implementation to allow for communication between
     *  {@link TerminalView} and {@link TermuxActivity}.
     */
    TermuxTerminalViewClient mTermuxTerminalViewClient;

    /**
     *  The {@link TerminalSessionClient} interface implementation to allow for communication between
     *  {@link TerminalSession} and {@link TermuxActivity}.
     */
    TermuxTerminalSessionActivityClient mTermuxTerminalSessionActivityClient;

    /**
     * Termux app shared preferences manager.
     */
    private TermuxAppSharedPreferences mPreferences;

    /**
     * Termux app SharedProperties loaded from termux.properties
     */
    private TermuxAppSharedProperties mProperties;

    /**
     * Whether the translucent "wallpaper" theme variant
     * ({@code R.style.Theme_TermuxActivity_DayNight_NoActionBar_Wallpaper}) was applied to
     * <em>this</em> activity instance. {@code android:windowIsTranslucent} is a static theme
     * attribute and therefore cannot be toggled at runtime, so crossing the 0% boundary
     * (0 -> >0 or >0 -> 0) is the one change that genuinely needs an activity recreate; see
     * {@link #reloadActivityStyling(boolean)}.
     */
    private boolean mWallpaperThemeApplied = false;

    /** Last fullscreen flag state applied to this window, so a rotation that does not cross the
     *  landscape boundary does not touch the window flags again. */
    private boolean mFullScreenApplied = false;

    /**
     * The decor background drawable. It paints the window surface and, while the status bar is
     * visible, the OSC 9;4 progress band as part of that same surface.
     */
    @Nullable
    private TerminalWindowBackgroundDrawable mWindowBackgroundDrawable;

    /**
     * Visible status-bar height used by the progress band. Refreshed only when the window shape or
     * fullscreen state changes, so a pager scroll does not have to resolve window insets per frame.
     */
    private int mWindowProgressStatusBarHeight;

    /**
     * Session whose progress currently owns the resting band, or {@code null} before any session
     * has owned it. The owner survives a temporary suppression by the overview or a hidden status
     * bar, so the same page can fade back in when the surface returns. A different session means
     * the pager changed pages rather than the same session emitting a new value.
     */
    @Nullable
    private TerminalSession mWindowProgressSession;

    /** True when the last band update came from a two-page pager scroll pair. */
    private boolean mWindowProgressPairActive;
    /** Pages of the last scroll pair, used to promote the correct resting slot. */
    @Nullable
    private TerminalSession mWindowProgressPairLeft;
    @Nullable
    private TerminalSession mWindowProgressPairRight;

    /**
     * True while the band was hidden by the overview or by a missing status bar. The next normal
     * update fades the band back in instead of taking the instant-page-change path; the hidden
     * surface never had a page transition that could carry the old fill out.
     */
    private boolean mWindowProgressSuppressed;

    /**
     * One-shot hint for the page switch that follows an overview close. The close restores the
     * window background while the pager still points at the page being left, so by the time the
     * target page lands the normal suppression has already been consumed. Without this the target
     * page would take the instant-tab-jump path and its band would pop in instead of fading.
     */
    private boolean mWindowProgressFadeNextSession;

    /**
     * Selected session whose band is fading in during the second half of the overview close.
     * While set, the band follows this session instead of the still-current page, because the
     * pager only lands on it after the expansion ends.
     */
    @Nullable
    private TerminalSession mOverviewProgressRevealSession;

    /**
     * Registered {@code WindowManager#addCrossWindowBlurEnabledListener} callback (API 31+),
     * {@code null} when not registered. The system disables cross-window blur at runtime —
     * battery saver, an unsupported GPU, multimedia tunneling — and this is the only way to
     * hear about it, so the blur flag can be dropped (and later restored) without a restart.
     */
    @Nullable
    private Consumer<Boolean> mCrossWindowBlurListener;

    /**
     * Persists/restores the open terminal tabs (working directory, name, failsafe
     * flag) plus the active tab index across app restarts.
     */
    TermuxSessionSnapshotManager mSessionSnapshotManager;

    /**
     * Main-looper Handler used to debounce the session-snapshot persist (P3-1) so rapid
     * structural updates (tab add/remove/rename) collapse into a single disk write.
     */
    private final Handler mSnapshotHandler = new Handler(Looper.getMainLooper());

    /**
     * Whether the session list changed since the snapshot last reached the disk.
     * <p>
     * Building the snapshot costs one {@code /proc/&lt;pid&gt;/cwd} readlink PER SESSION on the
     * UI thread ({@code TerminalSession.getCwd()}), and it is requested from several places
     * (tab add/remove, title refresh, every onStart). The 400 ms debounce already collapses
     * bursts, but {@link #saveSessionSnapshotNow()} in onStop re-read everything
     * unconditionally — i.e. the common "backgrounded without touching anything" case paid for
     * a full re-read right inside the window that {@code QueuedWork.waitToFinish()} blocks.
     */
    private boolean mSnapshotDirty = true;

    /**
     * Whether the asynchronous VT state capture was already requested for this start/stop
     * transition. onSaveInstanceState and onStop can arrive in either order; coalescing saves a
     * second serialization pass when both run for the same backgrounding.
     */
    private boolean mStateSnapshotCaptureRequested;

    /** Last {@code ui_state_json} handed to SharedPreferences; see {@link #persistUiState()}. */
    private String mLastPersistedUiStateJson;

    /**
     * Main-looper handler shared by every deferred UI task of this activity. Previously each
     * onStart/onResume allocated a throw-away {@code new Handler(...)} per timer and never
     * removed a previous instance, so a fast stop/start could let the older runnable clear a
     * flag the newer one had just raised.
     */
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());

    /** Debounced snapshot-persist runnable; see {@link #saveSessionSnapshot()}. */
    private final Runnable mSaveSnapshotRunnable = () -> {
        if (!mSnapshotDirty) {
            return;
        }      // nothing moved since the last write
        mSnapshotDirty = false;
        mSessionSnapshotManager.saveSessionSnapshot();
    };

    /** Closes the "just resumed" IME-suppression window; see {@link #mJustResumed}. */
    private final Runnable mClearJustResumedRunnable = () -> mJustResumed = false;

    /**
     * Single-threaded daemon executor that resolves the current session's working directory
     * (a /proc/&lt;pid&gt;/cwd readlink) off the UI thread during tab switches (P3-2). The result
     * is posted back to the main thread for its consumers.
     */
    private static final java.util.concurrent.ExecutorService CWD_RESOLVER =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "termux-cwd-resolver");
                t.setDaemon(true);
                return t;
            });

    /**
     * The root view of the {@link TermuxActivity}.
     */
    TermuxActivityRootView mTermuxActivityRootView;

    /**
     * The terminal extra keys view.
     */
    ExtraKeysView mExtraKeysView;

    /**
     * The client for the {@link #mExtraKeysView}.
     */
    TermuxTerminalExtraKeys mTermuxTerminalExtraKeys;

    /**
     * The termux session tabs controller.
     */
    TermuxSessionTabsController mTermuxSessionTabsController;

    /**
     * The {@link TermuxActivity} broadcast receiver for various things like terminal style configuration changes.
     */
    private TermuxActivityBroadcastManager mBroadcastManager = null;
    private TermuxActivityViewHelper mViewHelper = null;

    /**
     * The last toast shown, used cancel current toast before showing new in {@link #showToast(String, boolean)}.
     */
    Toast mLastToast;

    /**
     * If between onResume() and onStop(). Note that only one session is in the foreground of the terminal view at the
     * time, so if the session causing a change is not in the foreground it should probably be treated as background.
     */
    private boolean mIsVisible;

    /**
     * True once onPause() has run (app going to background / screen turning off).
     * Used to suppress the IME-hidden handler that would otherwise close the text
     * input panel when the soft keyboard is dismissed by the system on pause.
     */
    private boolean mIsPaused = false;

    /**
     * True while this instance is stopped. A later resume uses it to reveal the transient
     * over-terminal strip once; a pause without a stop (a dialog, the notification shade) does
     * not count as leaving the app.
     */
    private boolean mStopped = false;

    /**
     * Set when the keyguard is dismissed while this instance is paused but still visible. The
     * resume that follows consumes it, because the strip must not start its 1.5-second timer
     * behind the lock screen.
     */
    private boolean mRevealTabPanelOnResume;

    /**
     * Set by {@link #onUserLeaveHint()} and consumed by {@link #onStop()}: the user chose to leave
     * this window (Home, Recents, switching apps) rather than the app putting another of its own
     * screens in front of it.
     *
     * <p>The hint cannot be acted upon where it arrives. It is delivered as part of the pause
     * transaction, which the platform batches together with the launch of the next activity — at that
     * instant the next screen has not been created yet, so nothing there can tell an in-app
     * transition from a trip to the launcher. By {@link #onStop()} the batch has been executed and
     * {@link TermuxApplication#getStartedActivityCount()} answers that question.
     */
    private boolean mUserLeaveHintSeen = false;

    /** Session a notification asked this window to show; consumed by {@link #applyRequestedSession()}. */
    @Nullable
    private String mRequestedSessionHandle;

    /**
     * If onResume() was called after onCreate().
     */
    private boolean mIsOnResumeAfterOnCreate = false;

    /** Static handle of the live activity, used only by debug-build automation hooks (src/debug). */
    private static volatile TermuxActivity sInstance;

    /** True while the onResume focus/panel-visibility restore path is executing. */
    private boolean mResumeFocusRestore = false;

    /** Whether the onResume focus/panel-visibility restore path is executing (debug hook). */
    public boolean isResumeFocusRestore() {
        return mResumeFocusRestore;
    }

    /**
     * If activity was restarted like due to call to {@link #recreate()} after receiving
     * {@link TERMUX_ACTIVITY#ACTION_RELOAD_STYLE}, system dark night mode was changed or activity
     * was killed by android.
     */
    private boolean mIsActivityRecreated = false;

    /**
     * The {@link TermuxActivity} is in an invalid state and must not be run.
     */
    private boolean mIsInvalidState;

    /**
     * Set by {@link #reloadActivityStyling} before it rebuilds this window: the resume that follows
     * belongs to that rebuild, not to a return from the background. See
     * {@link #maybeAutoHideBubbleOnForeground()}.
     *
     * <p>Static: {@code recreate()} builds a new instance, so an instance field set on the outgoing
     * window would be gone by the time its replacement resumes.
     */
    private static boolean mResumeIsStylingRebuild;

    // Last known IME (soft keyboard) height in px, taken from WindowInsetsCompat.Type.ime().
    // This is an INDEPENDENT signal of the real keyboard height, not derived from
    // getWindowVisibleDisplayFrame(), so it is reliable even when the visible-frame reading
    // is garbage (e.g. during an IME-height change in multi-window). Zero when the IME is
    // hidden or insets are unavailable (API < 30 without ADJUST_RESIZE).
    private int mLastImeBottomPx = 0;
    // Tracks the last known IME (soft keyboard) visibility so we can react to it
    // being hidden while the text input panel is open.
    private boolean mSoftKeyboardVisible = false;

    /**
     * Orientation from the most recent configuration dispatch, or
     * {@link Configuration#ORIENTATION_UNDEFINED} before the first one.
     *
     * <p>Callbacks that run after {@link #onConfigurationChanged(Configuration)} (the IME
     * detector, focus changes, styling reloads) do not receive the new configuration. Reading
     * the decor bounds in those callbacks returned the previous orientation until the next
     * layout pass, which made the landscape-aware settings act one rotation late. The last
     * dispatched value is stable for the whole transition.</p>
     */
    private int mLastConfigurationOrientation = Configuration.ORIENTATION_UNDEFINED;

    /**
     * Display density from the most recent configuration dispatch. The activity handles density
     * changes without recreating, so the terminal must be told to rebuild its dp-to-px metrics
     * when this value changes.
     */
    private int mLastConfigurationDensityDpi = Configuration.DENSITY_DPI_UNDEFINED;

    /**
     * Screen area in dp from the most recent configuration dispatch. A fold/unfold or a
     * split-screen window being expanded increases this area without stopping the activity; a
     * rotation swaps the two sides and leaves the area roughly unchanged. Used to reveal the
     * transient strip after the window becomes bigger, without showing it on every rotation.
     */
    private long mLastConfigurationScreenAreaDp;

    /**
     * Last known window shape, seeded from resources and updated by
     * {@link #onConfigurationChanged(Configuration)} and the post-layout reconciliation. This is
     * the authoritative answer for callbacks that arrive without a Configuration: resources can
     * still describe the old window for a frame, and {@link Configuration#orientation} can
     * disagree with the window's aspect in split-screen and freeform windows.
     */
    private boolean mLastWindowLandscape;

    /**
     * Re-applies this window's rotation mode when the system rotation lock is toggled while the
     * window is visible. The system lock outranks every app mode, so the request has to be
     * re-resolved instead of waiting for a restart (see TermuxActivityUtils).
     */
    @Nullable private TermuxActivityUtils.SystemRotationLockObserver mRotationLockObserver;

    /** IME visibility as reported by {@link WindowInsetsCompat.Type#ime()} (insets method).
     *  AUTHORITY over the visible-frame method on API 30+ (see {@link #computeImeVisibility()}),
     *  which fixes the keyboard intent being poisoned by a visible-frame false positive:
     *  frame garbage (mid-resize frame at onPause, multi-window half-height window) made the
     *  hidden keyboard read as "visible", so the intent captured in onPause said "visible"
     *  and the keyboard popped back up on resume. The frame method remains the fallback only
     *  for API < 30, where ime() insets are unavailable even with ADJUST_RESIZE. */
    private boolean mImeVisibleFromInsets = false;

    /** True once at least one WindowInsets dispatch has been processed by the root
     *  onApplyWindowInsets listener. Guards {@link #computeImeVisibility()} so the insets
     *  signal is only trusted when the platform actually delivers it. */
    private boolean mImeInsetsSeen = false;

    /** True while the press being tracked must not dismiss the input panel. */
    private boolean mPressKeepsPanel;
    /** Whether the press being tracked went down on the terminal, where a gesture keeps the panel. */
    private boolean mPressOnTerminal;
    /** Whether the press being tracked went down on the input panel or one of its buttons. */
    private boolean mPressOnInputPanel;
    /** Whether the current press started on the bottom extra-keys row. */
    private boolean mExtraKeysPressInProgress;
    /** Input-panel visibility captured before that press could auto-dismiss the panel. */
    private boolean mExtraKeysPressPanelWasVisible;
    /** Where the press being tracked went down, in screen coordinates (for {@link #pressIsTap}). */
    private float mPressRawX;
    private float mPressRawY;
    /** System touch slop in px, read on first use. */
    private int mTouchSlopPx;
    private View mTextInputPanelContainer;
    private View mInputPanelActions;
    @Nullable private ClipboardManager mClipboardManager;
    private boolean mClipboardListenerRegistered;
    private final ClipboardManager.OnPrimaryClipChangedListener mClipboardChangedListener =
        this::updatePasteActionButtonVisibility;
    private ViewGroup mSessionTabsContainer;
    private final int[] mScreenLocation = new int[2];

    /** Non-null while the user's finger is on the toggle-text-input button. */
    private boolean mButtonTouchInProgress = false;

    private TextInputPanelController mTextInputPanel;
    private AutoCompleteController mAutoCompleteCtrl;

    /**
     * The always-on extra-keys panel while the overview's temporary hide owns it. The overview
     * normally makes every live view transparent; this panel instead slides down and fades, so
     * it must stay out of that all-or-nothing alpha pass until it is put back.
     */
    @Nullable private View mOverviewExtraKeysPanel;
    private float mOverviewExtraKeysPanelBaseAlpha = 1f;
    private int mOverviewExtraKeysPanelSlidePx;
    /** Invalidates end actions from a panel animation that has been superseded. */
    private int mOverviewExtraKeysAnimationGeneration;

    /** The session whose text the shared input field currently displays. Set ONLY by
     * restoreTextInputForSession() — the single authority that re-points the field.
     * Invariant: the field is always the live buffer of the CURRENT session; every
     * switch transfers ownership through one ordered bind, visible panel or not. */
    private TerminalSession mTiBoundSession;

    /**
     * The last text this window synchronised with {@link #mTextInputState} for
     * {@link #mLastSavedInputSession} — written both by
     * {@link #saveTextInputForCurrentSession()} and by
     * {@link #restoreTextInputForSession(TerminalSession)}, so it means "what this window's field
     * currently reflects". Besides skipping a redundant re-copy, this is what makes an
     * unsynchronised window detectable now that the store is shared: this window having changed
     * nothing is only evidence it has nothing to say if the store still holds what it last saw.
     */
    private String mLastSavedInputText = "";
    private TerminalSession mLastSavedInputSession;

    private TermuxActivityPopupController mPopupCtrl;
    private ImeVisibilityDetector mImeDetector;

    /**
     * True for a short window right after onStart(), i.e. just after the app
     * returned from the background / was recreated. Used to suppress the
     * IME-hidden auto-close of the text input panel: on return the system may
     * emit transient "IME visible -> hidden" insets frames (especially if the
     * keyboard was active before backgrounding, or on a config change). Without
     * this guard the panel would be closed by that spurious transition. The flag
     * is cleared shortly after by a delayed handler, so normal in-foreground
     * keyboard dismissal still closes the panel as expected.
     */
    private boolean mJustResumed = false;

    /**
     * True while a pager page switch is in progress (an instant tab click -> setCurrentItem, or the
     * smooth settle of a swipe / programmatic animated switch). While set, the per-page focus listener
     * ({@code TermuxTerminalViewClient.registerTerminalViewFocusListener}) suppresses ALL IME
     * show/hide churn so the old page losing focus mid-switch cannot pop the keyboard.
     * {@link #onTerminalPageSelected(int)} is the single authority that re-asserts the keyboard
     * for the landed page and clears this flag. See scenario #InputPanel6.
     */
    private boolean mTerminalPageSwitchInProgress = false;

    /** Returns the live activity for debug-build automation hooks, or null when none exists. */
    public static TermuxActivity getInstance() {
        return sInstance;
    }

    public void setTerminalPageSwitchInProgress(boolean inProgress) {
        mTerminalPageSwitchInProgress = inProgress;
    }

    public boolean isTerminalPageSwitchInProgress() {
        return mTerminalPageSwitchInProgress;
    }

    /**
     * True while the overview hands focus back to the terminal or input panel. The terminal focus
     * listener is suppressed during that hand-off so closing the overview cannot be mistaken for
     * a user focusing the terminal and close an input panel that was already open underneath.
     */
    private boolean mSessionOverviewRestoringFocus;

    public void setSessionOverviewRestoringFocus(boolean restoring) {
        mSessionOverviewRestoringFocus = restoring;
    }

    public boolean isSessionOverviewRestoringFocus() {
        return mSessionOverviewRestoringFocus;
    }

    /**
     * The IME visibility observed when the current page switch was requested, and whether that
     * reading is still valid (it is consumed by the first per-session reconcile of the switch).
     *
     * <p>Needed because the pager detaches the page it leaves ({@code offscreenPageLimit == 1}), so
     * the system drops the IME by itself a moment after the switch — which means "do not change the
     * keyboard state on a tab switch" (the follow-tab-switch toggle OFF) cannot be implemented by
     * doing nothing: it has to be implemented by restoring exactly this reading.
     */
    private boolean mKbVisibleAtSwitchStart = false;
    private boolean mKbStateAtSwitchStartValid = false;

    /**
     * Capture the IME state at the moment a page switch is requested. Must be called while the page
     * being left is still attached (i.e. before the pager's layout pass), otherwise the reading is
     * the torn "down" of a detach rather than what the user had on screen.
     */
    public void captureKeyboardStateForSwitch() {
        mKbVisibleAtSwitchStart = computeImeVisibility();
        mKbStateAtSwitchStartValid = true;
    }

    /**
     * Read the captured pre-switch IME state and consume it, so it can only ever drive the
     * reconcile of the switch that captured it. A stale "was visible" would otherwise let a later,
     * unrelated reconcile resurrect a keyboard the user closed.
     *
     * @return true when the keyboard was up at the moment the switch was requested.
     */
    private boolean consumeKeyboardVisibleAtSwitchStart() {
        final boolean visible = mKbStateAtSwitchStartValid && mKbVisibleAtSwitchStart;
        mKbStateAtSwitchStartValid = false;
        return visible;
    }

    /**
     * True for a bounded window while a tab is being CREATED. The adapter rebuild that carries the
     * new session detaches the served IME target, so the system fires an IME HIDE of its own — with
     * the new page already focused and attached, so the {@code systemDrop} heuristic in
     * {@link #onImeVisibilityChanged(boolean)} cannot recognise it as spurious.
     *
     * <p>Without this guard that HIDE is treated as an honest user action and written into the
     * keyboard intent — both globally and for the landed session — which is what made the keyboard
     * state memory collapse when tabs were opened one after another: the first creation overwrote
     * the intent to "hidden", the second new tab inherited "hidden", and from then on every tab
     * came up without a keyboard. {@link #removeFinishedSession} already carries the same guard for
     * the close path (there it protects the LANDED session's memory).
     */
    private boolean mSessionUiChurn = false;
    private final Runnable mEndSessionUiChurnRunnable = () -> {
        mSessionUiChurn = false;
        // The create-specific exemptions live exactly as long as the rebuild window: past it the
        // tab's panel / focus / keyboard state is its own, not something it inherited.
        mKbStateCreateInProgress = false;
        mKbStateInheritedSessionHandle = null;
    };

    /**
     * True from just before a session is added ({@code createNewSession()}) until the create
     * rebuild window closes — i.e. while the pager is still absorbing the new page.
     *
     * <p>Two things go wrong inside that window and both need to know a create is in flight:
     * <ul>
     * <li>{@link #applyTextInputVisibilityForSession} resolves a session with no recorded panel
     *     state from the CURRENT session's record, but by the time the create reconcile runs
     *     {@link #getCurrentSession()} already points at the new, unrecorded session — so the
     *     fallback reads "hidden" and CLOSES the panel the user was typing in, which takes the
     *     IME down with it (the focused EditText inside the container goes GONE).</li>
     * <li>The "keyboard state follows tab switch = OFF" correction must not treat the newly
     *     created tab as a switch at all (see {@link #mKbStateInheritedSessionHandle}).</li>
     * </ul>
     * The flag is raised by {@code TermuxTerminalSessionActivityClient.createNewSession()} and
     * lowered by {@link #mEndSessionUiChurnRunnable}, so a missed teardown cannot strand it.
     */
    private boolean mKbStateCreateInProgress = false;

    /** Raise the tab-create window (see {@link #mKbStateCreateInProgress}). */
    public void beginKbStateCreate() {
        mKbStateCreateInProgress = true;
    }

    /** Whether a tab is currently being added and its rebuild has not settled yet. */
    public boolean isKbStateCreateInProgress() {
        return mKbStateCreateInProgress;
    }

    /** Drop the tab-create window early (create aborted before a session was produced). */
    public void endKbStateCreate() {
        mKbStateCreateInProgress = false;
    }

    /**
     * Open the create/close rebuild window for {@code timeoutMs}. Self-clearing on a posted
     * runnable, so a missed teardown can never leave the intent recording switched off forever.
     */
    public void beginSessionUiChurn(long timeoutMs) {
        mSessionUiChurn = true;
        // A tab being created supersedes the cold-start hide policy: the new page inherits the
        // keyboard state, so a pending startup re-assert must not close what it inherits.
        cancelStartupSoftKeyboardReassert();
        android.view.View decor = getWindow() != null ? getWindow().getDecorView() : null;
        if (decor != null) {
            decor.removeCallbacks(mEndSessionUiChurnRunnable);
            decor.postDelayed(mEndSessionUiChurnRunnable, timeoutMs);
        }
    }

    /**
     * Handle of the session whose panel / focus / keyboard state was just seeded from the LIVE
     * state by {@code TermuxTerminalSessionActivityClient.createNewSession()} — a tab that was
     * created a moment ago and deliberately mirrors what the user was looking at.
     *
     * <p>Read by {@link #applyTextInputVisibilityForSession}: the "keyboard state follows tab
     * switch = OFF" correction below must not second-guess an inherited state, because it is not
     * a switch at all — the new tab already IS the state that was on screen. The correction
     * consults the live IME reading, and inside the tab-create rebuild that reading is taken while
     * the pager has detached the served view, so a keyboard that is in fact still up reads as
     * down; acting on it closed the open keyboard on every new tab with the option OFF.</p>
     */
    @Nullable
    private String mKbStateInheritedSessionHandle = null;

    /**
     * Mark {@code session} as having inherited the live panel / focus / keyboard state from a tab
     * create, exempting it from the "keyboard state follows tab switch = OFF" correction until the
     * rebuild has settled (see {@link #mKbStateInheritedSessionHandle}).
     */
    public void setKbStateInheritedFromCreate(@Nullable TerminalSession session) {
        mKbStateInheritedSessionHandle = session != null ? session.mHandle : null;
    }

    /**
     * Retire the inherited-state exemption once it has served its purpose, so a later switch back
     * to that tab goes through the normal correction again. It lives exactly as long as the
     * tab-create window: a reconcile for a DIFFERENT session retires it immediately, and so does
     * a reconcile for the inherited session itself once the rebuild has settled — past that point
     * the tab's state is its own, not something it inherited.
     */
    private void retireKbStateInheritance(@Nullable TerminalSession session) {
        if (mKbStateInheritedSessionHandle == null) {
            return;
        }
        boolean inherited = session != null && session.mHandle.equals(mKbStateInheritedSessionHandle);
        if (!inherited || !mSessionUiChurn) {
            mKbStateInheritedSessionHandle = null;
        }
    }

    /**
     * Whether the ViewPager2 is currently animating a page scroll — i.e. its scroll state is
     * DRAGGING (finger down) or SETTLING (the settle animation), as opposed to IDLE.
     *
     * Derived live from the pager instead of tracked in a private boolean: a hand-rolled flag has
     * to be cleared from exactly the right callback, and getting that wrong either leaks it (the
     * button margin freezes forever) or drops it too early — which is precisely the bug this
     * replaced. The framework's own scroll state is already exact and self-healing, and
     * {@code ScrollEventAdapter} assigns {@code mScrollState} BEFORE dispatching
     * onPageScrollStateChanged, so it reads correctly from inside the callbacks too.
     *
     * While this is true, {@code onPageScrolled()} is the SOLE owner of the floating toggle
     * button's marginEnd and the settled-state writers must keep their hands off it. Deliberately
     * separate from {@link #mTerminalPageSwitchInProgress}: that one is an IME-suppression flag
     * whose lifetime is tied to focus delivery, not to the scroll animation, so reusing it here
     * left the button unguarded for most of the settle.
     */
    public boolean isPagerScrollInProgress() {
        androidx.viewpager2.widget.ViewPager2 pager = getTerminalPager();
        return pager != null
            && pager.getScrollState() != androidx.viewpager2.widget.ViewPager2.SCROLL_STATE_IDLE;
    }

    /** Single store of per-session + global UI state (supersedes TextInputSessionStateManager).
     * Shared by every window: its keys are TerminalSession.mHandle and the bubble is a second
     * instance of this activity, so a per-instance store gave the two windows two independent
     * views of one session. */
    private final SessionUiStateStore mTextInputState = SessionUiStateStore.shared();

    private float mTerminalToolbarDefaultHeight;

    // ---- Sent-message history (shown as a context menu on pencil-button swipe) ----

    /** Message history controller — owns command history list and per-directory store. */
    private MessageHistoryController mMessageHistoryCtrl = null;

    /** Cached color scheme manager — computes and vends all scheme-derived colours. */
    private final TermuxColorSchemeManager mColorSchemeManager = TermuxColorSchemeManager.shared();

    /** Default max number of remembered messages (overridable in Settings). */

    /** Directory history controller — owns visited-CWD list. */
    private DirectoryHistoryController mDirectoryHistoryCtrl = null;

    /** Directory-history popup controller — owns the directory popup UI + gesture state. */
    private DirectoryHistoryPopupController mDirectoryHistoryPopupCtrl = null;

    /** Default max number of remembered directories. */

    // NOTE: the per-session Bundle keys (text / caret / visible / focus / scroll / kb-intent)
    // live in SessionUiStateStore, which owns both the L1 store and the L2 Bundle (de)serialisation.
    private static final String ARG_ACTIVITY_RECREATED = "activity_recreated";

    /** Pref key (in termux_prefs) holding the L3 (process-death) UI state JSON. */
    private static final String PREF_UI_STATE_JSON = "ui_state_json";

    /** Keyboard-restore intent captured in onResume (before any insets churn). */
    private boolean mKeyboardRestoreIntent = true;
    /** True while a deferred keyboard/focus restore is waiting for window focus or a bound page. */
    private boolean mPendingKeyboardRestore = false;
    /** Latch: raised while the post-resume keyboard restore is in flight. */
    private boolean mRestoringKeyboard = false;
    /** One-shot flag: keeps reassertPanelLayout()'s GONE→VISIBLE kick from firing more than once. */
    private boolean mPanelRelayoutKickDone = false;
    /** One-shot per resume: reassertPanelLayout() is requested twice (onResume + runKeyboardRestore);
     *  the second call can only repeat work the first one already did. Reset in onResume(). */
    private boolean mPanelRelayoutDone = false;

    public boolean isRestoringKeyboard() {
        return mRestoringKeyboard;
    }

    /** True while a keyboard restore waits for window focus / a bound page (diagnostics/tests). */
    public boolean isPendingKeyboardRestore() {
        return mPendingKeyboardRestore;
    }

    /** Combined IME visibility (insets OR visible-frame) — diagnostics/tests. */
    public boolean isSoftKeyboardVisible() {
        return mSoftKeyboardVisible;
    }

    /** Current session-pager page index — diagnostics/tests. */
    public int getPagerCurrentItem() {
        androidx.viewpager2.widget.ViewPager2 pager = getTerminalPager();
        return pager != null ? pager.getCurrentItem() : -1;
    }

    /** Listens for message-history settings changes from the Settings activity. */
    private final SharedPreferences.OnSharedPreferenceChangeListener mHistoryPrefListener =
            (prefs, key) -> {
                if (TermuxAppConstants.Preferences.PER_DIRECTORY_MESSAGE_HISTORY.equals(key)) {
                    boolean newValue = prefs.getBoolean(TermuxAppConstants.Preferences.PER_DIRECTORY_MESSAGE_HISTORY, false);
                    if (newValue == mMessageHistoryCtrl.isPerDirectoryEnabled()) {
                        return;
                    }

                    // Persist history under the current (old) mode before switching.
                    mMessageHistoryCtrl.save();
                    mMessageHistoryCtrl.setPerDirectoryEnabled(newValue);
                    loadMessageHistory();
                    // The mode switch replaces the visible list (and can trim it).
                    onMessageHistoryChanged();
                } else if (TermuxAppConstants.Preferences.MESSAGE_HISTORY_MAX.equals(key)) {
                    mMessageHistoryCtrl.setMaxSize(
                        prefs.getInt(TermuxAppConstants.Preferences.MESSAGE_HISTORY_MAX, TermuxAppConstants.History.MESSAGE_MAX_DEFAULT));
                    // Lowering the limit deletes the oldest entries immediately.
                    onMessageHistoryChanged();
                } else if (TermuxAppConstants.Preferences.MESSAGE_HISTORY_ABSORB_PREFIXES.equals(key)) {
                    mMessageHistoryCtrl.setAbsorbPrefixes(
                        prefs.getBoolean(TermuxAppConstants.Preferences.MESSAGE_HISTORY_ABSORB_PREFIXES, false));
                }
            };

    private static final String LOG_TAG = "TermuxActivity";

    /** The app's {@code termux_prefs} shared preferences. */
    private SharedPreferences termuxPrefs() {
        return getSharedPreferences(TermuxAppConstants.Preferences.FILE_NAME, MODE_PRIVATE);
    }

    /** The configured tab-strip position ({@code "top"} or {@code "bottom"}). */
    private String getTabPanelPosition() {
        return termuxPrefs().getString(TermuxAppConstants.Preferences.TAB_PANEL_POSITION, "top");
    }

    /** Show the soft keyboard for {@code target} with an implicit show intent. */
    private void showSoftKeyboardImplicit(@NonNull View target) {
        android.view.inputmethod.InputMethodManager imm =
                (android.view.inputmethod.InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.showSoftInput(target, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
        }
    }

    /** Visibility change plus the pencil-icon refresh every such change needs. */
    /** End the cold-start "hide keyboard on startup" re-assert window, when the client exists. */
    private void cancelStartupSoftKeyboardReassert() {
        if (mTermuxTerminalViewClient != null)
        {
            mTermuxTerminalViewClient.cancelStartupSoftKeyboardReassert();
        }
    }

    @Override
    protected void attachBaseContext(android.content.Context base) {
        // Inflate the whole terminal activity (toolbar, extra-keys, session tabs, and the
        // framework long-press context menu popup) in the active Termux:Style scheme from the
        // first frame — no post-layout repaint.
        super.attachBaseContext(com.termux.shared.interact.SchemeDialogTheme.wrapActivityTheme(base));
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        Logger.logDebug(LOG_TAG, "onCreate");

        readRequestedSessionFromIntent();

        // Claim the debug-hook handle. With two windows alive this must not be a plain assignment:
        // the bubble is a second instance of this class, so the last one to be created would win and
        // — worse — the bubble's onDestroy() would clear the handle of the full-screen window that is
        // still running. The full-screen window always wins; a bubble only claims the handle while it
        // is the only window there is (which is how the hooks still work when the app was opened
        // straight into a bubble).
        if (sInstance == null || !isBubbleWindow())
        {
            sInstance = this;
        }
        mIsOnResumeAfterOnCreate = true;

        if (savedInstanceState != null)
        {
            mIsActivityRecreated = savedInstanceState.getBoolean(ARG_ACTIVITY_RECREATED, false);
        }

        // Restore per-session text input state saved before recreation.
        if (savedInstanceState != null) {
            mTextInputState.restoreFromBundle(savedInstanceState);
        }

        // Delete ReportInfo serialized object files from cache older than N days
        int cleanupDays = getResources().getInteger(R.integer.report_cleanup_days);
        ReportActivity.deleteReportInfoFilesOlderThanXDays(this, cleanupDays, false);

        // Load Termux app SharedProperties from disk
        mProperties = TermuxAppSharedProperties.getProperties();
        reloadProperties();

        // Initialise the history controllers (they own the in-memory lists + persistence).
        // Both are shared: the bubble is a second TermuxActivity instance and both windows
        // must see the same history.
        mMessageHistoryCtrl = MessageHistoryController.shared(termuxPrefs());
        mDirectoryHistoryCtrl = DirectoryHistoryController.shared(termuxPrefs());

        // Directory-history popup controller — owns its own popup window + gesture state
        // (fully decoupled from the message-history popup, which keeps its own).
        mSessionSnapshotManager = new TermuxSessionSnapshotManager(this);
        mDirectoryHistoryPopupCtrl = new DirectoryHistoryPopupController(this, mDirectoryHistoryCtrl,
                mColorSchemeManager, new DirectoryHistoryPopupController.Callback() {
                    @Nullable
                    @Override
                    public String recordCurrentDirectory() {
                        return TermuxActivity.this.recordCurrentDirectory();
                    }

                    @Override
                    public void onDirectoryPicked(@NonNull String directory, boolean keepCurrentTab) {
                        if (mTermuxTerminalSessionActivityClient == null) {
                            return;
                        }
                        final boolean flight = mSessionOverviewController != null
                                && mSessionOverviewController.prepareAddTabFlight();
                        if (keepCurrentTab) {
                            mTermuxTerminalSessionActivityClient.addNewSessionInOverviewInDirectory(directory);
                        } else {
                            mTermuxTerminalSessionActivityClient.addNewSessionInDirectory(directory);
                        }
                        if (flight && mSessionOverviewController != null)
                        {
                            mSessionOverviewController.finishAddTabRequest();
                        }
                    }

                    @Override
                    public void onClearAllDirectories() {
                        mDirectoryHistoryCtrl.clear();
                        showToast(getString(R.string.directory_history_cleared), true);
                    }
                }, (int) (getResources().getDimension(R.dimen.message_history_popup_gap) / getResources().getDisplayMetrics().density),
                        (int) (getResources().getDimension(R.dimen.message_history_popup_max_height) / getResources().getDisplayMetrics().density));

        applyTermuxTheme();     // existing: scheme/night-mode
        applyWallpaperTheme();  // translucent theme variant when the wallpaper must show through

        super.onCreate(savedInstanceState);

        final Configuration startupConfiguration = getResources().getConfiguration();
        mLastConfigurationOrientation = startupConfiguration.orientation;
        mLastConfigurationDensityDpi = startupConfiguration.densityDpi;
        mLastConfigurationScreenAreaDp = (long) startupConfiguration.screenWidthDp
                * startupConfiguration.screenHeightDp;
        mLastWindowLandscape = TabStripMetrics.isWindowLandscape(
                startupConfiguration);

        setContentView(R.layout.activity_termux);

if (!TermuxInstaller.isBootstrapInstalled(this)) {
                    TermuxInstaller.cleanupInterruptedInstall();
            Intent selectorIntent = new Intent(this, com.termux.installer.BootstrapSelectorActivity.class);
            startActivityForResult(selectorIntent, REQUEST_BOOTSTRAP_SETUP);
            mIsInvalidState = true;
            return;
        }

        // Must set ADJUST_RESIZE so WindowInsetsCompat.Type.ime() works on API < 30.
        // When ADJUST_RESIZE is later overwritten (e.g. by setSoftKeyboardAlwaysHiddenFlags),
        // the ImeVisibilityDetector (visible-frame method) still functions as fallback.
        KeyboardUtils.setSoftInputModeAdjustResize(this);

        // Apply this window's rotation mode: the user's screen-orientation choice for the
        // full-screen window, no preference at all for the bubble. See applyWindowOrientation().
        applyWindowOrientation();
        // Keep it in step if the user toggles the system rotation lock while this window is up.
        mRotationLockObserver = new TermuxActivityUtils.SystemRotationLockObserver(this);

        // Load termux shared preferences
        // This will also fail if TermuxConstants.TERMUX_PACKAGE_NAME does not equal applicationId
        mPreferences = TermuxAppSharedPreferences.build(this, true);
        if (mPreferences == null) {
            // An AlertDialog should have shown to kill the app, so we don't continue running activity code
            mIsInvalidState = true;
            return;
        }

        setMargins();

        mTextInputPanel = new TextInputPanelController(this, this, mTextInputState);
        mPopupCtrl = new TermuxActivityPopupController(this, this, mColorSchemeManager);
        mPopupCtrl.setMessageHistoryController(mMessageHistoryCtrl);

        mTermuxActivityRootView = findViewById(R.id.activity_termux_root_view);
        mTextInputPanel.setup(savedInstanceState, mTermuxActivityRootView);
        // Which arrangement the panel is in decides whether it is sized from its text or fixed.
        mTextInputPanel.setOverTerminal(isTextInputPanelOverTerminal());

        // Panel height recomputed on every root layout pass: rotation, split-screen, bubble drag,
        // keyboard resize and IME padding-only changes all land here, and the panel is only
        // measurable once the field has been laid out with the rest of the window. No
        // height-changed gate (would miss padding-only); the controller is a no-op when equal.
        mTermuxActivityRootView.addOnLayoutChangeListener(
            (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
                mTextInputPanel.applyPanelHeightLimitForContentView(v);
                mTextInputPanel.updatePanelHeight();
                trackTerminalViewportSize();
            });
        // A root layout is when a rotation or resize has settled. Re-check the window shape here
        // as well, so a configuration that arrived with stale screen dimensions is repaired once
        // the resources catch up, and a bubble resize that produces no configuration is seen.
        mTermuxActivityRootView.addOnLayoutChangeListener(
            (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) ->
                reconcileTabHeightWithWindowShape());
        // A new root size means the status-bar inset may have changed (rotation, cutout, bubble
        // resize, fullscreen settling). Re-evaluate which surface owns the OSC 9;4 progress.
        mTermuxActivityRootView.addOnLayoutChangeListener(
            (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) ->
                updateWindowProgress());
        mViewHelper = new TermuxActivityViewHelper(this, getLayoutInflater());

        // ── Dual IME detection: insets method + visible-frame method ──
        // Both methods run simultaneously and complement each other via OR logic:
        //   IME_visible = insets_visible || frame_visible
        // This handles three fallback situations:
        //   1) API < 30 without ADJUST_RESIZE → insets always 0, frame works
        //   2) Floating/undocked keyboard → frame may miss it, insets catches
        //   3) Startup/recreate race → whichever fires first sets the state
        View content = findViewById(android.R.id.content);
        content.setOnApplyWindowInsetsListener((v, insets) -> {
            WindowInsetsCompat compat = WindowInsetsCompat.toWindowInsetsCompat(insets);
            // Independent signal of the real keyboard height. It is not derived from
            // getWindowVisibleDisplayFrame(), so it stays correct while that reading is
            // garbage (IME height change in multi-window).
            mLastImeBottomPx = compat.getInsets(WindowInsetsCompat.Type.ime()).bottom;
            onImeInsetsChanged(compat.isVisible(WindowInsetsCompat.Type.ime())
                || mLastImeBottomPx > 0);
            return v.onApplyWindowInsets(insets);
        });

        mImeDetector = new ImeVisibilityDetector(this, (visible, heightPx) -> {
            reevaluateImeVisibility();
        });
        mImeDetector.attach();

        setFullScreenFlags();

        // FLAG_SHOW_WALLPAPER + translucent surface format: without these the wallpaper is not
        // composited below the window even if the renderer draws a translucent background.
        applyWallpaperWindowFlags();

        setTermuxTerminalViewAndClients();

        // Owns the all-sessions overview overlay and the tab-strip swipe. Created here, before
        // the service binds, so the gesture is live as soon as the first session appears.
        mOverviewViews = new OverviewHost.Views(this);
        mSessionOverviewController = new SessionOverviewController(this);

        // The tab strip can now also live over the terminal. Created after the pager so it can
        // observe scroll callbacks and after the overview so its opening can hide the strip.
        mTabPanelOverlayController = new TabPanelOverlayController(this);

        setTerminalToolbarView(savedInstanceState);

        mAutoCompleteCtrl = new AutoCompleteController(this,
                getTerminalToolbarTextInput(),
                mMessageHistoryCtrl, mColorSchemeManager);

        setToggleTextInputButtonView();
        setOverviewAddSessionButtonView();

        setToggleKeyboardView();

        // NOTE: the terminal context menu is registered per-page on each TerminalView inside
        // TerminalPagerAdapter (onBindViewHolder), NOT on the activity root view. Registering it on
        // the root made a long-press on the sibling text-input panel bubble up to the root's context
        // menu and show the terminal menu over the input field (regression: long-press on the input
        // panel opened the terminal context menu instead of selecting a word).

        FileReceiverActivity.updateFileReceiverActivityComponentsState(this);

        // Register broadcast receiver in onCreate so it works even when activity is in background
        registerTermuxActivityBroadcastReceiver();

        mServiceConnectionManager = new TermuxServiceConnectionManager(this);

        // Start the {@link TermuxService} and bind to it. On failure mark the activity invalid
        // and stop — a toast explaining the failure is shown by the manager.
        if (!mServiceConnectionManager.startAndBindService()) {
            mIsInvalidState = true;
            return;
        }

        // Send the {@link TermuxConstants#BROADCAST_TERMUX_OPENED} broadcast so apps know Termux opened.
        TermuxUtils.sendTermuxOpenedBroadcast(this);

        // Monet: build the selected variants up front so the token is stable before the
        // first buildSchemeKey() runs, and subscribe to wallpaper changes.
        setupMonet();
    }

    /**
     * Wire the wallpaper-derived terminal scheme.
     *
     * <p>The scheme itself is generated lazily by {@link MonetSchemeStore}; here we only
     * (a) warm the cache so {@code buildSchemeKey()} sees a stable token, and (b) subscribe to
     * {@code WallpaperManager.OnColorsChangedListener} so an already-open terminal repaints when
     * the user changes the wallpaper. Both are no-ops below API 31.
     */
    private void setupMonet() {
        if (!MonetSchemeStore.isSupported()) {
            return;
        }
        try {
            MonetSchemeStore.WallpaperObserver.register(this);
            MonetSchemeStore.addListener(mMonetChangedListener);
            // warmUp() takes the variants to build — with none given it built nothing, so
            // buildSchemeKey() saw token 0 on the first run and re-applied the scheme again on the
            // very next tab switch. Warm exactly what the two themes selected.
            warmSelectedMonetVariant(false);
            warmSelectedMonetVariant(true);
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Failed to set up Monet: " + e.getMessage());
        }
    }

    /** Pre-build the Monet scheme of one theme, if that theme selected one. */
    private void warmSelectedMonetVariant(boolean isNight) {
        if (!ColorSchemeUtils.isMonetSelected(isNight)) {
            return;
        }
        MonetSchemeStore.warmUp(getApplicationContext(),
                ColorSchemeUtils.monetVariantOf(ColorSchemeUtils.getSelectedSchemeName(isNight)));
    }

    /** Whether any theme currently uses the wallpaper-derived scheme. */
    private boolean isMonetInUse() {
        return MonetSchemeStore.isSupported()
                && (ColorSchemeUtils.isMonetSelected(false)
                || ColorSchemeUtils.isMonetSelected(true));
    }

    /**
     * Re-generate the scheme when the wallpaper or the {@code monet-*} options changed while
     * we were in the background, and repaint the open terminals.
     *
     * <p>The refresh itself runs on a background thread; when it produces a different token the
     * scheme cache is already updated, so dropping the "already applied" gate is enough for the
     * next paint to pick up the new colors.
     */
    private void refreshMonetOnResume() {
        if (!isMonetInUse()) {
            return;
        }
        MonetSchemeStore.refreshAsync(this);
    }

    /** Repaint once the regenerated scheme is in the cache. */
    private final Runnable mMonetChangedListener = new Runnable() {
        @Override
        public void run() {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            if (mTermuxTerminalSessionActivityClient != null) {
                mTermuxTerminalSessionActivityClient.invalidateAppliedScheme();
                mTermuxTerminalSessionActivityClient.checkForFontAndColors();
            }
            applySchemeColors();
        }
    };

    /**
     * TermuxActivity handles orientation and screen-size changes itself (see the {@code configChanges}
     * attribute in the manifest), so a rotation does not recreate the activity and nothing else would
     * tell the extra-keys panel that its window changed shape. This callback is where that change
     * arrives — for a rotation, for a split-screen resize and for a floating window being resized
     * alike — so the panel's fold state is re-decided here.
     *
     * <p>The method itself is cheap when nothing relevant changed: it only re-reads the orientation
     * and rebuilds the panel when the fold state actually flipped, not on every density or locale
     * change that also lands here.
     *
     * <p>The orientation is taken from {@code newConfig} — the configuration the platform is
     * applying right now — rather than from the activity's own resources. That is the value the
     * platform hands us for exactly this decision, and unlike {@code getResources()} it cannot be a
     * step behind while the change is being dispatched, which would leave the panel unfolded for the
     * rest of the session (nothing would re-decide it until the next transition).
     *
     * <p>Deliberately does nothing that could re-enter the platform's configuration dispatch (no
     * {@code setRequestedOrientation()} here): on some ROMs that recurses through
     * {@code AppCompatDelegateImpl.onConfigurationChanged()}.
     */
    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        // The landscape-only overlay mode can flip with this configuration change. Capture the
        // old state before replacing the remembered orientation, then repaint the strip below if
        // it has to move between the ordinary and floating appearances.
        final boolean wasTabPanelOverTerminal = isTabPanelOverTerminal();
        final int previousOrientation = mLastConfigurationOrientation;
        final int previousDensityDpi = mLastConfigurationDensityDpi;
        final long previousScreenAreaDp = mLastConfigurationScreenAreaDp;
        final long screenAreaDp = (long) newConfig.screenWidthDp * newConfig.screenHeightDp;
        // An unfold or a split-screen/freeform expansion grows the window while the activity
        // stays resumed. A rotation keeps the area roughly unchanged, so it must not count.
        final boolean windowExpanded = previousScreenAreaDp > 0
                && screenAreaDp >= previousScreenAreaDp + previousScreenAreaDp / 10;
        mLastConfigurationScreenAreaDp = screenAreaDp;
        // Remember it before super or any callback below can re-enter the activity: later calls
        // without a Configuration must not fall back to decor bounds from the old orientation.
        mLastConfigurationOrientation = newConfig.orientation;
        mLastConfigurationDensityDpi = newConfig.densityDpi;
        mLastWindowLandscape = TabStripMetrics.isWindowLandscape(newConfig);
        super.onConfigurationChanged(newConfig);
        // The overview reads each emulator's actual grid and the current viewport, so there is
        // no remembered terminal height to reset here. keyboardHidden is one of this activity's
        // configChanges, which is why the layout listener keeps the fallback height current.
        updateExtraKeysCompaction(newConfig);
        // "Fullscreen in landscape" flips with the same rotation, and there is no recreate here.
        setFullScreenFlags(newConfig);
        // The landscape-aware tab-panel position flips here too, before the strip is measured.
        applyTabPanelPosition(newConfig);
        // A rotation or resize invalidates the old measured lift; start hidden in the new shape.
        if (mTabPanelOverlayController != null) {
            mTabPanelOverlayController.hideImmediately();
        }
        // The landscape-only overlay mode also changes which tab palette applies: the floating
        // fill/stroke/shadow over the terminal, or the ordinary translucent strip.
        if (wasTabPanelOverTerminal != isTabPanelOverTerminal(newConfig)
                && mTermuxTerminalSessionActivityClient != null) {
            mTermuxTerminalSessionActivityClient.applyPanelColorsForCurrentScheme();
        }
        // The landscape-aware tab-height mode follows the window's shape, not the display
        // orientation. Pass the dispatched configuration: the activity's resources can still
        // describe the previous orientation at this point.
        applyTabHeightMode(newConfig);
        // Rotation and split-screen resize arrive without a recreate, so the strip is re-decided.
        // The new configuration is passed so the landscape-aware visibility mode does not read a
        // decor view that has not been laid out in the new orientation yet.
        applyExtraKeysToKeyboardVisibility(isTextInputVisible(), newConfig);
        // The landscape font-size override, when set, changes with this rotation. A density
        // change also needs a rebuild: the preference stays in dp, but the renderer's pixel
        // metrics no longer describe the same physical glyph size. The activity handles both
        // configuration changes itself, so nothing else re-applies the size.
        if (previousOrientation != newConfig.orientation
                || previousDensityDpi != newConfig.densityDpi) {
            applyTerminalFontSize();
        }
        // A font-scale or density change can leave the card size unchanged while the preview
        // font changes; the grid listener only sees geometry, so ask for a fresh snapshot too.
        if (mSessionOverviewController != null)
        {
            mSessionOverviewController.onConfigurationChanged(newConfig);
        }

        // The dispatched Configuration is authoritative, but some ROMs deliver a rotation with
        // screen dimensions that still describe the previous window. Re-check the measured window
        // once layout has settled; this is the first rotation after start where that stale value
        // used to pin the strip to the wrong mode until the next rotation.
        scheduleTabHeightWindowShapeCheck();

        // An unfold or split-screen expansion is a foreground transition without onResume().
        // Rotations are filtered out by the area check, so this keeps the strip hidden for a
        // plain orientation change while still showing it after the window really grew.
        if (windowExpanded) {
            revealTabPanelAfterReturn();
        }
    }

    @Override
    public void onStart() {
        super.onStart();

        Logger.logDebug(LOG_TAG, "onStart");

        if (mIsInvalidState) {
            return;
        }

        mIsVisible = true;
        mStateSnapshotCaptureRequested = false;

        // The system rotation lock may have been toggled while this window was in the background.
        // Observe first, then re-resolve before the first visible frame: a change racing this
        // start is then either observed or read by the explicit apply, never missed.
        if (mRotationLockObserver != null) {
            mRotationLockObserver.start();
        }
        applyWindowOrientation();

        // The channels the terminal's notifications go on, created here rather than at the first
        // post so a notification raised in the background already has one. NOT about the Android 13
        // consent prompt: that only applies to apps targeting 33+, and this one targets 28, so
        // POST_NOTIFICATIONS stays auto-granted and the platform never asks.
        TermuxTerminalNotificationDispatcher.ensureChannel(this);

        // Land on the session a notification named, if any.
        applyRequestedSession();

        publishTerminalWindowState(hasWindowFocus());

        // A leave hint only means something for the stop that immediately follows it. Dropping it on
        // every (re)start keeps a stale one from a previous transition — one that was evaluated and
        // correctly ignored because another of our screens took over — from opening a bubble much
        // later, on an unrelated stop.
        mUserLeaveHintSeen = false;

        // Reset the IME latches on (re)start: they may be stale from before backgrounding.
        // Seed the state so a recreate does not start with "keyboard hidden" and wait for a
        // change event that may never come.
        mSoftKeyboardVisible = false;
        mImeVisibleFromInsets = false;
        mImeInsetsSeen = false;
        if (mImeDetector != null) {
            mImeDetector.refresh();
            mSoftKeyboardVisible = mImeDetector.isImeVisible();
        }
        applyExtraKeysToKeyboardVisibility();

        // Open the "just resumed" window: suppress the IME-hidden auto-close of
        // the panel until the transient post-return insets frames have settled.
        // Cleared after a short delay so ordinary keyboard dismissal still works.
        mJustResumed = true;
        // Reuse one handler + one runnable instance: removeCallbacks collapses repeated
        // start/stops, so a stale timer from a previous onStart can never clear a window
        // opened by a newer one.
        mMainHandler.removeCallbacks(mClearJustResumedRunnable);
        mMainHandler.postDelayed(mClearJustResumedRunnable, 400);

        if (mTermuxTerminalSessionActivityClient != null)
        {
            mTermuxTerminalSessionActivityClient.onStart();
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Blur availability can change while we are backgrounded (battery saver toggled), so
            // re-subscribe on every start: the listener is invoked immediately with the current
            // value, which also re-applies the right flag/radius state right away.
            registerCrossWindowBlurListener();
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);

        // Window focus is what a terminal means by focus: it gates the only-when-blurred occasions
        // and DECSET 1004 reporting, published first so a program reacting to the change agrees.
        publishTerminalWindowState(hasFocus);

        // A keyboard restore deferred in onResume (window not yet focused, e.g.
        // returning from Settings) is executed here — showSoftInput only works
        // once the window has focus.
        if (hasFocus && mPendingKeyboardRestore) {
            runKeyboardRestore();
        }

        // When Termux regains focus (e.g. after returning from Settings), apply the rotation mode
        // immediately so a change is visible without restarting the app.
        // Skip if the activity is in an invalid state (e.g. no bootstrap installed)
        // to avoid triggering setRequestedOrientation() on MIUI/HyperOS, which can
        // cause infinite recursion through AppCompatDelegateImpl.onConfigurationChanged().
        if (hasFocus && !mIsInvalidState) {
            applyWindowOrientation();

            // Clipboard reads may be refused until the window has focus, so the value seen in
            // onResume can be a false "empty". Re-check now that the window is actually focused.
            updatePasteActionButtonVisibility();

            // Second, later chance to publish our geometry: onResume may run before the other window
            // (the bubble) has finished tearing down, and that window's own resize can still land
            // after it. Idempotent, so a redundant call costs a comparison. See
            // reassertTerminalViewSize().
            reassertTerminalViewSize();

            // Same for the extra-keys fold: a floating window reaches its real bounds only once it
            // is actually shown, so a decision taken at creation or resume can predate the shape
            // the panel ends up being drawn in. Focus is when that shape is settled, and the call
            // costs one comparison unless the panel really is mismatched.
            updateExtraKeysCompaction();
            applyExtraKeysToKeyboardVisibility();
        }
    }

    @Override
    public void onResume() {
        super.onResume();

        Logger.logVerbose(LOG_TAG, "onResume");

        if (mIsInvalidState) {
            return;
        }

        final boolean returningFromBackground = mStopped;
        mStopped = false;
        final boolean revealAfterUnlock = mRevealTabPanelOnResume;
        mRevealTabPanelOnResume = false;

        registerClipboardListener();

        // Automatic bubble: this window is back in front, so the floating one is redundant. Done
        // first, before any of the keyboard restore below, so the bubble is already going away by
        // the time the full-screen window is visible again.
        maybeAutoHideBubbleOnForeground();

        // The pty size belongs to the session, not to the window that shows it. This window is
        // normally still laid out at its own size when it comes back, so onSizeChanged() will not
        // fire and the pty would keep the geometry the other window (the bubble) last wrote. Take
        // the front first — that is what lets the bound pages publish again. Since the bubble is
        // this same class, one call covers both directions.
        if (mSessionPagerManager != null) {
            mSessionPagerManager.setWindowInFront(true);
        }
        // A pager settle interrupted by backgrounding may have left the tab strip with pager-owned
        // visuals. onStart's same-page landing does not emit IDLE, so re-assert the committed
        // selection once at rest here before the user's first switch after returning.
        if (mTermuxSessionTabsController != null && mSessionPagerManager != null
                && !mSessionPagerManager.isPagerScrollInProgress()) {
            mTermuxSessionTabsController.restoreCommittedSelectionOnResume(
                    mSessionPagerManager.getActiveIndex());
        }
        reassertTerminalViewSize();

        // The landscape font-size override can have changed while this window was stopped, and
        // onConfigurationChanged() does not run for a stopped window. Re-apply the effective size
        // here, like the fullscreen and tab-height state below.
        applyTerminalFontSize();

        // Same idea for the extra-keys panel: the fold state is derived from the window's shape and
        // the preference, and a transition that could not apply it (or a preference that changed
        // while this window was not in front) would otherwise stay invisible for the rest of the
        // session. Idempotent — it returns immediately when the panel already matches.
        updateExtraKeysCompaction();
        // Fullscreen can have been rotated (or changed in Settings) while this window was away.
        setFullScreenFlags();

        // The tab height mode follows the window's shape and can have changed while this window
        // was away. onConfigurationChanged() may not have run for a stopped window, so re-apply
        // it here like the fullscreen and extra-keys state above.
        applyTabHeightMode();
        scheduleTabHeightWindowShapeCheck();

        // Snapshot the remembered focus target BEFORE the terminal view client runs.
        // mTermuxTerminalViewClient.onResume() -> setSoftKeyboardState() calls
        // terminalView.requestFocus(), which fires the terminal's onFocusChange
        // listener and overwrites mFocusOnInputPerSession to "terminal" (false) —
        // clobbering the "focus was on panel" state we saved in onStop(). We
        // re-assert this snapshot before restoring, so the panel focus + caret is
        // honoured on return from the background.
        final boolean resumeFocusWasOnInput = isFocusOnInputForSession(getCurrentSession());

        // The overview stays open across a trip to the background and still owns focus when the
        // activity resumes. Restoring the terminal's panel and IME underneath it would steal
        // focus, pop a keyboard over the grid, or overwrite the memory of the state that was
        // active before the overview opened. The overview's own resume path re-asserts its
        // focus, backdrop and previews at the end of onResume instead.
        final boolean overviewShowing = isSessionOverviewShowing();
        releaseOverviewKeyboardRestore(overviewShowing);

        // Whether this resume runs the keyboard/focus restore (return from background or a
        // recreate). A fresh cold start (first resume after onCreate) keeps the historical
        // "show keyboard on launch" behaviour and skips the restore.
        final boolean willRestoreKeyboard = !overviewShowing
                && (!mIsOnResumeAfterOnCreate || mIsActivityRecreated);

        // Raise the restore latch BEFORE the view client runs setSoftKeyboardState(), so the
        // per-page focus listener suppresses ALL IME / panel churn triggered by its
        // requestFocus(). runKeyboardRestore() owns the final state and clears the latch.
        // Without this, setSoftKeyboardState()'s requestFocus() schedules a +500ms show that
        // outlives the restore's hide (the "keyboard pops back on resume" bug) and the focus
        // listener clobbers the saved per-session panel/focus state before the restore reads it.
        prepareResumeKeyboardRestore(willRestoreKeyboard);

        if (mTermuxTerminalSessionActivityClient != null)
        {
            mTermuxTerminalSessionActivityClient.onResume();
        }

        if (mTermuxTerminalViewClient != null)
        {
            mTermuxTerminalViewClient.onResume();
        }

        // A crash of a previous run is notified from TermuxApplication.onCreate() instead of here:
        // this point is only reached after the whole activity (terminal view, sessions, pager, IME
        // state) has been created, so a crash during start-up would never produce the crash report
        // notification — and with it the report screen — at all.

        // On return from the background (not a fresh create — that path restores
        // with applyFocus=false at startup), re-apply the current session's panel
        // visibility together with its remembered focus target and caret, exactly
        // as a tab switch does. Restores keyboard-on-panel or focus-on-terminal.
        // Also run after recreate (e.g. settings changed extra keys, which calls
        // recreate() while SettingsActivity is on top). mIsActivityRecreated
        // distinguishes cold start (false) from recreate (true), so the first
        // onResume after recreate applies the focus/IME state restored from the
        // saved-instance Bundle even though mIsOnResumeAfterOnCreate is true.
        TerminalSession currentSession = getCurrentSession();
        // New resume — allow one panel re-assert again (see mPanelRelayoutDone).
        mPanelRelayoutDone = false;
        mResumeFocusRestore = true;
        try {
            restoreResumedSessionState(willRestoreKeyboard, resumeFocusWasOnInput,
                    currentSession);
        } finally {
            mResumeFocusRestore = false;
        }

        mIsOnResumeAfterOnCreate = false;
        mIsPaused = false;

        // The OSC 133 tab prefix filters may have changed in Settings while this window was away.
        refreshOsc133Filters();

        // onResume runs before the window has focus, so report the real flag rather than true.
        publishTerminalWindowState(hasWindowFocus());

        // Wallpaper / options may have changed while we were backgrounded.
        refreshMonetOnResume();

        // The panel restore above may have changed which view owns the strip.
        applyExtraKeysToKeyboardVisibility();

        // The overview kept its cards while the activity was backgrounded. Put its temporary
        // suppression back over the freshly resumed terminal state without rebuilding the grid.
        resumeOverview(overviewShowing);

        // Returning from the background or a screen-off/on cycle should not leave the transient
        // strip hidden until the user happens to scroll the pager.
        if (returningFromBackground || revealAfterUnlock) {
            revealTabPanelAfterReturn();
        }
    }

    @Override
    public void onUserInteraction() {
        super.onUserInteraction();
        // Real user input ends the cold-start "hide keyboard on startup" policy: from here on the
        // keyboard state is the user's. Without this the bounded re-assert could close a keyboard
        // the user had just opened right after launch.
        cancelStartupSoftKeyboardReassert();
        // The bubble's own cold-start IME suppression ends here too, but through its own method: the
        // call above is also made from onPause()/session churn, which do not mean "the user is now
        // driving this window" (see endBubbleStartupImeSuppression()).
        if (mTermuxTerminalViewClient != null)
        {
            mTermuxTerminalViewClient.endBubbleStartupImeSuppression();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();

        // The listener would otherwise keep the activity alive through the clipboard service.
        unregisterClipboardListener();

        // Cold-start hide re-assert is meaningless once we leave the foreground.
        cancelStartupSoftKeyboardReassert();

        // Mark paused so the IME-hidden handler (WindowInsetsListener) does not
        // close the text input panel when the system dismisses the soft keyboard
        // on pause. The panel must stay open and reappear on resume.
        mIsPaused = true;

        // A tab drag cannot survive losing the window: release the pager and the lifted view.
        if (mTermuxSessionTabsController != null) {
            mTermuxSessionTabsController.cancelDrag();
        }

        // Step out of the front. A pty write is global, so a relayout of a window the user is no
        // longer looking at would resize the terminal they are looking at elsewhere. Released here
        // rather than onStop(), which is the point the window actually leaves the front.
        if (mSessionPagerManager != null) {
            mSessionPagerManager.setWindowInFront(false);
        }

        // A backgrounded window is by definition not focused; this is also the DECSET 1004
        // focus-lost report that an "only notify me when blurred" policy depends on.
        publishTerminalWindowState(false);

        // Snapshot the current session's full UI state (focus target, input text,
        // caret, terminal scroll position, keyboard intent) into the store while
        // the views are still live — this is the last reliable moment before the
        // system may hide the IME / kill the window.
        captureCurrentSessionUiState();
    }

    @Override
    protected void onStop() {
        super.onStop();

        mStopped = true;
        // The strip is transient terminal chrome; a backgrounded window must not keep it or a
        // half-finished lift animation around.
        if (mTabPanelOverlayController != null) {
            mTabPanelOverlayController.hideImmediately();
        }

        if (mRotationLockObserver != null) {
            mRotationLockObserver.stop();
        }

        // Keep an open overview across a trip to the background: it is part of the activity's
        // visible state, not a transient dialog, so returning must land on the same grid. Only
        // release it when this instance is actually going away (finish or configuration change),
        // where the next instance starts with a fresh hierarchy.
        releaseOverviewOnStop();
        // A closing add-button flight must not keep animating after the window stops drawing.
        // If it was already returning, this restores the real toggle instead of leaving the
        // add button frozen halfway between its two homes.
        if (mSessionOverviewController != null) {
            mSessionOverviewController.cancelAddButtonMorph();
        }

        Logger.logDebug(LOG_TAG, "onStop");

        if (mIsInvalidState) {
            return;
        }

        mIsVisible = false;
        if (!isChangingConfigurations()) {
            // A backgrounded window does not need decoded Kitty bitmaps; keep rotation warm.
            trimTerminalImageCaches(false);
        }
        TermuxTerminalNotificationDispatcher.clearVisibleSession(this);

        // Drop the resume-scoped timers: nothing they do is meaningful while backgrounded, and
        // leaving them queued meant a relayout / latch flip firing mid-backgrounding.
        mMainHandler.removeCallbacks(mClearJustResumedRunnable);

        dismissHistoryPopupsForStop();

        // Remember, for the current session, whether focus was on the input panel
        // or the terminal, and persist the caret position — exactly as a tab
        // switch does before leaving a tab. This lets onResume() restore the same
        // focus target and caret when the app returns from the background.
        // While the overview covers the terminal, its overlay owns focus and the panel is hidden
        // temporarily; neither is the user's per-session focus choice, so keep the memory intact.
        saveFocusAndTextInputOnStop();

        if (mTermuxTerminalSessionActivityClient != null)
        {
            mTermuxTerminalSessionActivityClient.onStop();
        }

        // Flush the debounced message-history persist so history is on disk
        // before the process can be stopped in the background.
        mMessageHistoryCtrl.flushPersist();

        // Snapshot open tabs (cwd/name) so a later cold start can reopen them. Flush immediately
        // (not debounced) so the data is on disk before the process can be stopped in the
        // background.
        saveSessionSnapshotNow();
        // Also refresh the process-local VT snapshots asynchronously; never blocks onStop.
        requestStateSnapshotCapture();

        // L3 persist of the per-session UI state (text, caret, panel visibility,
        // focus, scroll, keyboard intent) keyed by session index for the
        // process-death restore path.
        persistUiState();

        if (mTermuxTerminalViewClient != null)
        {
            mTermuxTerminalViewClient.onStop();
        }

        maybeUnregisterCrossWindowBlurListener();

        // Last, because it decides "the user left the app" from the state the whole app is in, and by
        // this point every other lifecycle callback of this stop has already run.
        maybeAutoOpenBubbleAfterStop();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level < android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            return;
        }
        trimTerminalImageCaches(true);
        TerminalRenderer.trimBmpMeasuresCache();
        trimRendererCaches();
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE) {
            TerminalRenderer.trimSharedShapedCaches();
        }
    }

    /** Release cached row pictures and shared renderer caches across pages and overview lanes. */
    private void trimRendererCaches() {
        androidx.viewpager2.widget.ViewPager2 pager = getTerminalPager();
        if (pager != null
            && pager.getAdapter() instanceof com.termux.app.terminal.pager.TerminalPagerAdapter) {
            ((com.termux.app.terminal.pager.TerminalPagerAdapter) pager.getAdapter())
                .forEachPageTerminalView(TerminalView::trimRendererCaches);
        }
        if (mSessionOverviewController != null) {
            mSessionOverviewController.trimRendererCaches();
        } else {
            com.termux.view.TerminalPreviewRenderer.trimCurrentThreadRendererCache();
        }
    }

    /**
     * Trim decoded Kitty bitmaps for every page view of this activity. On memory pressure the raw
     * payloads are dropped too and native resends them; when backgrounded only the decoded LRU is
     * shrunk so the raw bytes remain for the next foreground frame.
     */
    private void trimTerminalImageCaches(boolean dropPayloads) {
        androidx.viewpager2.widget.ViewPager2 pager = getTerminalPager();
        if (pager == null
            || !(pager.getAdapter() instanceof com.termux.app.terminal.pager.TerminalPagerAdapter)) {
            return;
        }
        if (dropPayloads) {
            ((com.termux.app.terminal.pager.TerminalPagerAdapter) pager.getAdapter())
                .forEachPageTerminalView(TerminalView::trimImageCache);
        } else {
            ((com.termux.app.terminal.pager.TerminalPagerAdapter) pager.getAdapter())
                .forEachPageTerminalView(TerminalView::trimDecodedImageCache);
        }
    }

    @Override
    public void onDestroy() {
        if (mRotationLockObserver != null) {
            mRotationLockObserver.stop();
        }
        super.onDestroy();

        // Cancel every deferred UI task owned by this instance before anything else, including
        // the invalid-state path below: a posted Activity/handler callback would keep a destroyed
        // window (and its view hierarchy) reachable from the main looper.
        mMainHandler.removeCallbacksAndMessages(null);
        mSnapshotHandler.removeCallbacksAndMessages(null);
        cancelDestroyedActivityCallbacks();
        unregisterClipboardListener();

        // A destroyed instance cannot resume its overlay. Release card bitmaps and transition
        // views that were kept alive across a background stop; the next instance starts closed.
        if (mSessionOverviewController != null) {
            mSessionOverviewController.onActivityDestroyed();
        }

        Logger.logDebug(LOG_TAG, "onDestroy");

        // Release the debug-hook handle only if it is still ours. The bubble window is a second
        // instance of this class; clearing unconditionally meant that closing the bubble blanked the
        // handle of the full-screen window that was still alive (see onCreate()).
        if (sInstance == this)
        {
            sInstance = null;
        }

        destroyActivityOverlays();

        // Run the remaining teardown on every destroy path, including mIsInvalidState (created
        // before the service bound, or with no bootstrap/preferences): listeners, handlers, the
        // window client and the service binding all hold references to this activity.
        termuxPrefs()
                .unregisterOnSharedPreferenceChangeListener(mHistoryPrefListener);

        unregisterTermuxActivityBroadcastReceiver();

        // Dismiss popup windows before detaching from the window; each holds a Context/Activity.
        if (mDirectoryHistoryPopupCtrl != null) {
            mDirectoryHistoryPopupCtrl.dismiss();
        }
        if (mPopupCtrl != null) {
            mPopupCtrl.dismissMessageHistoryPopup();
        }
        if (mAutoCompleteCtrl != null) {
            mAutoCompleteCtrl.dismiss();
        }

        // Drop any pending debounced history persist — onStop() already flushed it.
        if (mMessageHistoryCtrl != null) {
            mMessageHistoryCtrl.cancelPersist();
        }

        if (mTermuxTerminalSessionActivityClient != null) {
            mTermuxTerminalSessionActivityClient.onDestroy();
        }
        if (mTermuxTerminalViewClient != null) {
            mTermuxTerminalViewClient.onDestroy();
        }

        // Unbind the TermuxService, releasing the session client so the service no longer holds
        // a reference to this activity. Must run while getTermuxTerminalSessionClient() still
        // resolves to this window's client so the service can remove it from its mux/list.
        if (mServiceConnectionManager != null) {
            mServiceConnectionManager.unbindService();
        }
        mTermuxTerminalSessionActivityClient = null;
        mTermuxTerminalViewClient = null;
        mTermuxTerminalExtraKeys = null;

        destroyActivityHelpers();
    }

    /**
     * Cancel callbacks posted to views/handlers that are identified by fields, and reset the
     * transient keyboard/churn latches they would have cleared.
     */
    private void cancelDestroyedActivityCallbacks() {
        android.view.View decor = getWindow() != null ? getWindow().getDecorView() : null;
        if (decor != null) {
            decor.removeCallbacks(mEndSessionUiChurnRunnable);
        }
        mSessionUiChurn = false;
        mKbStateCreateInProgress = false;
        mKbStateInheritedSessionHandle = null;
        mPendingKeyboardRestore = false;
        mRestoringKeyboard = false;
        mResumeFocusRestore = false;

        View terminal = mTerminalView;
        if (terminal != null) {
            terminal.removeCallbacks(mEndKeyboardRestoreRunnable);
        }
        EditText input = getTerminalToolbarTextInput();
        if (input != null) {
            input.removeCallbacks(mEndKeyboardRestoreRunnable);
        }
    }

    /**
     * The overview stays open across a trip to the background and still owns focus when the
     * activity resumes. Restoring the terminal's panel and IME underneath it would steal focus,
     * pop a keyboard over the grid, or overwrite the memory of the state that was active before
     * the overview opened.
     */
    private void releaseOverviewKeyboardRestore(boolean overviewShowing) {
        if (!overviewShowing) {
            return;
        }
        mPendingKeyboardRestore = false;
        mRestoringKeyboard = false;
        final TerminalView activeTerminal = getActiveTerminalView();
        if (activeTerminal != null) {
            activeTerminal.removeCallbacks(mEndKeyboardRestoreRunnable);
        }
    }

    /**
     * Raise the restore latch BEFORE the view client runs setSoftKeyboardState(), so the per-page
     * focus listener suppresses ALL IME / panel churn triggered by its requestFocus().
     * runKeyboardRestore() owns the final state and clears the latch.
     */
    private void prepareResumeKeyboardRestore(boolean willRestoreKeyboard) {
        if (!willRestoreKeyboard) {
            return;
        }
        mRestoringKeyboard = true;
        // Pre-empt the PLATFORM's window-focus-gain auto-show. When the window regains focus
        // with a focused editor (TerminalView is onCheckIsTextEditor=true) and the window
        // soft-input state is UNSPECIFIED, the system shows the IME ~30ms AFTER our
        // restore-hide ran — runKeyboardRestore()'s hide loses that race (measured: hide at
        // .465, platform SHOW at .494). SOFT_INPUT_STATE_ALWAYS_HIDDEN makes the platform skip
        // the auto-show entirely. When the intent says the keyboard should come back, make
        // sure the window state allows showing instead.
        final boolean kbIntentEarly = mTextInputState.isSoftKeyboardIntent(getCurrentSession());
        if (kbIntentEarly) {
            KeyboardUtils.setSoftInputModeAdjustResize(this);
        } else {
            KeyboardUtils.setSoftKeyboardAlwaysHiddenFlags(this);
        }
    }

    private void restoreResumedSessionState(boolean willRestoreKeyboard,
                                            boolean resumeFocusWasOnInput,
                                            TerminalSession currentSession) {
        if (!willRestoreKeyboard) {
            return;
        }
        // Restore the pre-background focus target clobbered by the client above.
        setFocusOnInputForCurrentSession(resumeFocusWasOnInput);

        // Capture the keyboard intent NOW — before any insets churn of the resume frames can
        // overwrite it (onImeVisibilityChanged is guarded by mJustResumed/mRestoringKeyboard,
        // but keep the read here too). Per-session memory first: THIS session's own "keyboard
        // was open" record; the global flag is only the fallback for sessions without one.
        final boolean kbIntent = mTextInputState.isSoftKeyboardIntent(currentSession);
        // Slot + text ONLY, no focus/IME: focus and keyboard are driven exclusively by
        // runKeyboardRestore(), which waits for a clean toolbar re-layout (fixes the cached
        // zero-height measure).
        applyTextInputVisibilityForSession(currentSession, false, kbIntent);
        reassertPanelLayout();
        scheduleKeyboardRestoreForResumedSession(kbIntent);
    }

    private void resumeOverview(boolean overviewShowing) {
        if (overviewShowing && mSessionOverviewController != null) {
            mSessionOverviewController.onActivityResumed();
        }
        // Restore an overview that was open when a theme/style change recreated this activity.
        if (mSessionOverviewController != null) {
            mSessionOverviewController.restoreAfterActivityRecreate();
        }
    }

    private void releaseOverviewOnStop() {
        if (mSessionOverviewController == null) {
            return;
        }
        if (isFinishing() || isChangingConfigurations()) {
            // A theme/style change recreates the activity. Keep the overview open in the new
            // instance instead of kicking the user out to the terminal.
            if (isChangingConfigurations() && mSessionOverviewController.isShowing()) {
                SessionOverviewController.saveForActivityRecreate(mSessionOverviewController);
            }
            mSessionOverviewController.hideForActivityStop();
        } else {
            mSessionOverviewController.onActivityStopped();
        }
    }

    private void dismissHistoryPopupsForStop() {
        // Dismiss any history popup still showing, to avoid a leaked window when the activity
        // goes to the background.
        dismissMessageHistoryPopup();
        if (mDirectoryHistoryPopupCtrl != null) {
            mDirectoryHistoryPopupCtrl.dismiss();
        }
    }

    private void saveFocusAndTextInputOnStop() {
        if (!isSessionOverviewShowing()) {
            final EditText toolbarTextInput = getTerminalToolbarTextInput();
            setFocusOnInputForCurrentSession(toolbarTextInput != null && toolbarTextInput.hasFocus());
        }
        saveTextInputForCurrentSession();
    }

    private void maybeUnregisterCrossWindowBlurListener() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Safety net: onStop() returns early when the activity is in an invalid state, so a
            // registered blur listener would otherwise outlive it.
            unregisterCrossWindowBlurListener();
        }
    }

    private void destroyActivityOverlays() {
        MonetSchemeStore.removeListener(mMonetChangedListener);
        MonetSchemeStore.WallpaperObserver.unregister(this);
        maybeUnregisterCrossWindowBlurListener();

        if (mTabPanelOverlayController != null) {
            mTabPanelOverlayController.destroy();
            mTabPanelOverlayController = null;
        }

        if (mSessionPagerManager != null) {
            mSessionPagerManager.destroy();
        }
    }

    private void destroyActivityHelpers() {
        // Release the auto-complete controller's background executor + debounce handler so the
        // single-thread shell-fetch worker doesn't leak across activity destruction.
        if (mAutoCompleteCtrl != null) {
            mAutoCompleteCtrl.destroy();
        }

        // Detach the IME detector to prevent leaking the activity via
        // ViewTreeObserver.OnGlobalLayoutListener.
        if (mImeDetector != null) {
            mImeDetector.detach();
            mImeDetector = null;
        }
    }

    @Override
    public void onSaveInstanceState(@NonNull Bundle savedInstanceState) {
        Logger.logVerbose(LOG_TAG, "onSaveInstanceState");

        super.onSaveInstanceState(savedInstanceState);
        savedInstanceState.putBoolean(ARG_ACTIVITY_RECREATED, true);

        // Persist per-session text input state across activity recreation.
        // NOTE: the previous saveTerminalToolbarTextInput() write is gone: it stored the raw
        // field text under "terminal_toolbar_text_input" (one more getText().toString() per
        // save-instance) and NO code ever read that key back — the per-session bundle below is
        // the only thing the restore path reads.
        mTextInputState.saveToBundle(savedInstanceState);

        // Capture VT state for the same-process restore path without blocking the callback.
        requestStateSnapshotCapture();
    }

    /**
     * Snapshot the CURRENT session's full UI state into the store: focus target,
     * input text + caret, terminal scroll position, and the keyboard intent.
     * Called from onPause (last reliable moment before the system may hide the
     * IME / kill the window) so the restore in onResume reads a consistent picture.
     */
    public void captureCurrentSessionUiState() {
        TerminalSession session = getCurrentSession();
        if (session == null) {
            return;
        }

        // The overview owns focus and hides both the input panel and the IME for as long as it is
        // open. Recording that temporary state as the session's focus/keyboard memory would make
        // a later return restore the terminal without the panel or keyboard the user had before
        // opening the overview. Text, caret and scroll still belong to the live session and are
        // captured below.
        final boolean overviewShowing = isSessionOverviewShowing();

        final EditText input = getTerminalToolbarTextInput();
        if (!overviewShowing && input != null) {
            mTextInputState.setFocusOnInput(session, input.hasFocus());
        }
        saveTextInputForCurrentSession();   // text + caret

        TerminalView view = getTerminalView();
        if (view != null) {
            mTextInputState.setScrollState(session, view.getTopRow(), view.getScrollTranscriptRows());
        }
        if (!overviewShowing) {
            // Capture the keyboard intent from the AUTHORITATIVE combined signal, not the raw
            // mSoftKeyboardVisible latch: the visible-frame detector can transiently report a
            // false positive at pause time (mid-resize frame / multi-window), which previously
            // flipped a "hidden" intent to "visible" and popped the keyboard on resume.
            // Recorded globally AND for the current session (per-session keyboard memory).
            boolean kbIntentCapture = computeImeVisibility();
            mTextInputState.setSoftKeyboardVisibleIntent(kbIntentCapture);
            mTextInputState.setSoftKeyboardIntent(session, kbIntentCapture);
        }
    }

    /** Ordered live TerminalSession list (service order == snapshot order). */
    @NonNull
    private java.util.ArrayList<TerminalSession> orderedTerminalSessions() {
        java.util.ArrayList<TerminalSession> out = new java.util.ArrayList<>();
        TermuxService service = getTermuxService();
        if (service != null) {
            for (int i = 0; i < service.getTermuxSessionsSize(); i++) {
                com.termux.shared.termux.shell.command.runner.terminal.TermuxSession ts =
                        service.getTermuxSession(i);
                if (ts != null && ts.getTerminalSession() != null) {
                    out.add(ts.getTerminalSession());
                }
            }
        }
        return out;
    }

    /** L3 persist: index-keyed JSON, written once per onStop. */
    public void persistUiState() {
        TermuxService service = getTermuxService();
        if (service == null) {
            return;
        }
        java.util.ArrayList<TerminalSession> ordered = orderedTerminalSessions();
        if (ordered.isEmpty()) {
            return;
        }
        TerminalSession current = getCurrentSession();
        int activeIndex = (current != null) ? service.getIndexOfSession(current) : -1;
        mTextInputState.setActiveSessionIndex(activeIndex);
        String json = mTextInputState.exportToJson(ordered, activeIndex);
        // SharedPreferences.Editor.apply() serialises the whole termux_prefs file even when the
        // value is byte-identical, and API 28+ flushes every queued write on the main thread at
        // the end of onStop. Skip the write (and the disk flush) when nothing moved.
        if (json == null || json.equals(mLastPersistedUiStateJson)) {
            return;
        }
        mLastPersistedUiStateJson = json;
        termuxPrefs().edit()
                .putString(PREF_UI_STATE_JSON, json).apply();
    }

    /**
     * L3 restore for the process-death path: re-key the persisted (index-based)
     * state onto the sessions just rebuilt from the snapshot. Call this in
     * onServiceConnected RIGHT AFTER restoreSessionSnapshot() and BEFORE
     * syncTerminalPagerToService().
     */
    public void restorePersistedUiState() {
        if (getTermuxService() == null) {
            return;
        }
        String json = termuxPrefs()
                .getString(PREF_UI_STATE_JSON, null);
        if (json == null) {
            return;
        }
        mTextInputState.importFromJson(json, orderedTerminalSessions());
    }

    /**
     * Schedule the post-resume keyboard/focus restore. Defers itself when:
     *  - the window has no focus yet (returning from another activity — consumed
     *    in onWindowFocusChanged(true));
     *  - no active page is bound yet (cold start — consumed at the end of
     *    SessionPagerManager.onTerminalPageSelected via consumePendingKeyboardRestoreIfReady()).
     *
     * Note: mRestoringKeyboard is already raised in onResume() before the view client runs,
     * so the focus listener stays suppressed for the whole deferral window as well.
     */
    private void scheduleKeyboardRestoreForResumedSession(boolean kbIntent) {
        mKeyboardRestoreIntent = kbIntent;
        if (getActiveTerminalView() == null && !isTextInputVisible()) {
            mPendingKeyboardRestore = true;
            return;
        }
        runKeyboardRestore();
    }

    private void runKeyboardRestore() {
        if (isFinishing()) {
            return;
        }
        // While the overview is open it owns focus and deliberately hides the IME. A restore left
        // over from before the overview opened must not request terminal focus or show a keyboard
        // over the grid; closing the overview performs its own focus/keyboard hand-off.
        if (isSessionOverviewShowing()) {
            mPendingKeyboardRestore = false;
            mRestoringKeyboard = false;
            return;
        }
        if (!hasWindowFocus()) {
            mPendingKeyboardRestore = true;   // consumed by onWindowFocusChanged(true)
            return;
        }
        final TerminalSession session = getCurrentSession();
        final boolean panelVisible = isTextInputVisible();
        final boolean focusOnInput = panelVisible && mTextInputState.isFocusOnInput(session);
        final boolean kbIntent = mKeyboardRestoreIntent;
        final View target = focusOnInput
                ? getTerminalToolbarTextInput()
                : getActiveTerminalView();
        if (target == null) {
            mPendingKeyboardRestore = true;   // page not bound yet
            return;
        }
        mPendingKeyboardRestore = false;
        mRestoringKeyboard = true;

        // (1) First force a clean toolbar measure so the EditText is not 0-sized
        // (a zero-sized view is never a "served" IME target — see findings).
        if (focusOnInput) {
            reassertPanelLayout();
        }

        // (2) Wait for the target to have real sizes, THEN focus + keyboard.
        whenViewLaidOut(target, () -> {
            // Respect a user-disabled soft keyboard: never attempt to show it.
            final boolean kbDisabled = KeyboardUtils.shouldSoftKeyboardBeDisabled(this,
                    mPreferences.isSoftKeyboardEnabled(),
                    mPreferences.isSoftKeyboardEnabledOnlyIfNoHardware());

            if (kbIntent && !kbDisabled) {
                // SHOW_IMPLICIT (used by the retry) is ignored while ALWAYS_HIDDEN is set;
                // a show request is an explicit intent — make the window showable first.
                KeyboardUtils.setSoftInputModeAdjustResize(this);
                target.requestFocus();
                // Probe must use the SAME authoritative signal as the intent capture: a
                // visible-frame false positive here would make showWithRetry believe the
                // IME is already up and skip the show entirely.
                // Release the latch the moment the helper settles (typically 120–240 ms) rather
                // than parking a blind 800 ms timer. Besides being ~600 ms of needless
                // suppression, a long latch is actively harmful: while it is up
                // onImeVisibilityChanged() treats every IME change as "in transition" and refuses
                // to record the user's own keyboard intent, so hiding the keyboard right after a
                // restore would not be remembered and it would pop back up on the next resume.
                target.removeCallbacks(mEndKeyboardRestoreRunnable);
                com.termux.app.terminal.io.SoftKeyboardRestore.showWithRetry(target,
                        this::computeImeVisibility, mEndKeyboardRestoreRunnable);
                target.postDelayed(mEndKeyboardRestoreRunnable, 800);   // safety net
            } else {
                // The user hid the keyboard before backgrounding (or it is disabled): keep it
                // hidden. Nothing schedules an IME show any more, so the hide below simply sticks.
                target.requestFocus();
                KeyboardUtils.hideSoftKeyboard(this, target);
                target.removeCallbacks(mEndKeyboardRestoreRunnable);
                target.postDelayed(mEndKeyboardRestoreRunnable, 300);
            }
            // NOTE: attempts intentionally left at 6. They only cost anything while the view is
            // still unattached/zero-sized, i.e. exactly the slow-layout case where extra patience
            // is what makes the restore work; trimming them saves nothing in the normal path.
        }, 6);
    }

    /**
     * Cold-start keyboard show: {@link #runKeyboardRestore()} with the intent forced visible, since
     * with "hide on startup" OFF there is no remembered intent to read.
     */
    public void runKeyboardRestoreForStartup() {
        mKeyboardRestoreIntent = true;
        runKeyboardRestore();
    }

    /**
     * Safety net that releases the keyboard-restore latch. The primary release is the
     * {@code onSettled} callback handed to {@code SoftKeyboardRestore.showWithRetry()}; this one
     * only fires if that helper never reports back (e.g. the target view was detached mid-retry),
     * so the latch can never get stuck. Kept as a field so it can be removed from the queue.
     */
    private final Runnable mEndKeyboardRestoreRunnable = () -> mRestoringKeyboard = false;

    /** Called by SessionPagerManager.onTerminalPageSelected once a page is live. */
    public void consumePendingKeyboardRestoreIfReady() {
        // Cold-start "hide keyboard on startup": onResume() may run before the ViewPager2 has bound
        // page 0, so getTerminalView() is still null and setSoftKeyboardState() early-returns without
        // applying the hide -> the keyboard pops up on launch. Re-apply it now that the active
        // TerminalView exists. No-op unless a cold-start hide is still pending (runs exactly once).
        if (mTermuxTerminalViewClient != null) {
            mTermuxTerminalViewClient.applyStartupSoftKeyboardState();
            mTermuxTerminalViewClient.applyStartupSoftKeyboardShow();
        }

        if (mPendingKeyboardRestore && getActiveTerminalView() != null) {
            runKeyboardRestore();
        }
    }

    /**
     * Forces a clean measure/layout pass of the toolbar subtree.
     *
     * Root cause being worked around: with ADJUST_RESIZE the system hides the IME while
     * we are in the background; the window resizes, the RelativeLayout re-measures its
     * children across transient frames, and the wrap_content toolbar (and the pager that
     * depends on it via layout_above) can end up with a cached degenerate 0 size. The
     * resume path re-asserts visibilities that are ALREADY in place (VISIBLE→VISIBLE),
     * so nobody calls requestLayout() and the cached "0" lives forever. A real visibility
     * change (the manual GONE→VISIBLE cycle) fixes it because it sets PFLAG_FORCE_LAYOUT.
     * Here we do the same without flicker: first a requestLayout() over the whole subtree,
     * then check the height on the next pre-draw and, if it is still 0, apply the
     * guaranteed kick exactly once.
     */
    private void reassertPanelLayout() {
        final LinearLayout toolbar = getTerminalToolbarContainer();
        if (toolbar == null) {
            return;
        }

        // Fast path: this method exists solely to recover from a CACHED ZERO height (the toolbar
        // measured 0 while the IME was being hidden in the background and nobody re-measured it
        // afterwards). When the toolbar and whichever child owns the shared slot already have real
        // sizes there is nothing to recover from — skip the forced re-measure entirely. That is
        // the case on the vast majority of resumes, and it removes a full
        // measure/layout/invalidate walk over the toolbar subtree (extra keys = dozens of buttons)
        // from the resume path.
        if (isPanelLayoutSane(toolbar)) {
            return;
        }

        // Already re-asserted once during this resume — do not walk the tree again.
        if (mPanelRelayoutDone) {
            return;
        }
        mPanelRelayoutDone = true;
        mPanelRelayoutKickDone = false;

        kickLayoutTree(toolbar);
        // Nudge the RelativeLayout too so the pager dependency (layout_above) is
        // resolved against the re-measured toolbar.
        ViewParent rp = toolbar.getParent();
        if (rp instanceof View) {
            ((View) rp).requestLayout();
        }

        // After the next measure/layout pass, verify the result. One-shot pre-draw.
        androidx.core.view.OneShotPreDrawListener.add(toolbar, () -> {
            if (toolbar.getVisibility() == View.VISIBLE
                    && toolbar.getHeight() <= 0
                    && !mPanelRelayoutKickDone) {
                forceSlotRelayoutByToggle();   // guaranteed recovery, exactly once
            }
        });
    }

    private static boolean isViewVisible(@Nullable View view) {
        return view != null && view.getVisibility() == View.VISIBLE;
    }

    /**
     * Whether the toolbar and whichever child owns the shared slot already have real sizes.
     * A zero-height toolbar is valid when no strip child is visible: that is the collapsed
     * state of the keyboard-only mode.
     */
    private boolean isPanelLayoutSane(@NonNull LinearLayout toolbar) {
        if (toolbar.getVisibility() != View.VISIBLE) {
            return true;
        }

        final View slot = findViewById(R.id.terminal_toolbar_text_input_container);
        final ExtraKeysView ekv = getExtraKeysView();
        final boolean slotVisible = isViewVisible(slot);
        final boolean keysVisible = isViewVisible(ekv);
        if (!slotVisible && !keysVisible) {
            return true;
        }

        if (toolbar.getHeight() <= 0 || toolbar.getMeasuredHeight() <= 0) {
            return false;
        }
        if (slotVisible && slot.getHeight() <= 0) {
            return false;
        }
        return !keysVisible || ekv.getHeight() > 0;
    }

    /**
     * Recursive {@code requestLayout()} over a view subtree plus ONE invalidate on the root.
     * <p>
     * The previous implementation called {@code invalidate()} on every single node: unnecessary,
     * because one invalidate on the subtree root already marks the whole region dirty and the
     * children redraw themselves during the following draw pass. With an extra-keys view holding
     * dozens of buttons that was dozens of needless dirty-rect propagations per resume.
     */
    private static void kickLayoutTree(@Nullable View v) {
        if (v == null) {
            return;
        }
        v.requestLayout();
        v.invalidate();
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                kickLayoutTree(vg.getChildAt(i));
            }
        }
    }

    /** The manual fix: a real visibility change sets PFLAG_FORCE_LAYOUT and makes the
     *  system re-measure the panel from scratch. Cycles whichever panel is currently the one on
     *  screen, leaving the other exactly as it is. */
    private void forceSlotRelayoutByToggle() {
        mPanelRelayoutKickDone = true;
        final View container = findViewById(R.id.terminal_toolbar_text_input_container);
        final ExtraKeysView ekv = getExtraKeysView();
        if (isTextInputVisible() && container != null) {
            container.setVisibility(View.GONE);
            container.setVisibility(View.VISIBLE);
        } else if (ekv != null) {
            // Cycle both ways so the policy call below is not a no-op when it wants GONE.
            ekv.setVisibility(View.GONE);
            ekv.setVisibility(View.VISIBLE);
            applyExtraKeysToKeyboardVisibility();
        } else {
            return;
        }
        ViewParent parent = container != null ? container.getParent() : ekv.getParent();
        if (parent instanceof View) {
            ((View) parent).requestLayout();
        }
        applyBottomStripAnchors();
    }

    /**
     * Runs {@code action} once the view is attached and has non-zero sizes.
     * If already laid out — runs immediately; otherwise waits for pre-draw, with a
     * bounded number of attempts so the restore can never hang forever.
     */
    private static void whenViewLaidOut(@NonNull final View view,
                                        @NonNull final Runnable action,
                                        final int attemptsLeft) {
        if (view.isAttachedToWindow() && view.getWidth() > 0 && view.getHeight() > 0) {
            action.run();
            return;
        }
        if (attemptsLeft <= 0) {
            action.run();   // cannot wait any longer — run as-is
            return;
        }
        androidx.core.view.OneShotPreDrawListener.add(view, () -> {
            if (view.isAttachedToWindow() && view.getWidth() > 0 && view.getHeight() > 0) {
                action.run();
            } else {
                view.post(() -> whenViewLaidOut(view, action, attemptsLeft - 1));
            }
        });
    }

    private void reloadProperties() {
        mProperties.loadTermuxPropertiesFromDisk();

        // The default working directory is never recorded in the directory history (it is the
        // implicit fallback of every add-tab action). Keep the controller's filter in sync when the
        // setting is changed in Settings. Guarded: the very first call happens before the
        // controllers are constructed.
        if (mDirectoryHistoryCtrl != null)
        {
            mDirectoryHistoryCtrl.setExcludedDirectory(mProperties.getDefaultWorkingDirectory());
        }

        if (mTermuxTerminalViewClient != null)
        {
            mTermuxTerminalViewClient.onReloadProperties();
        }
    }

    public void applyTermuxTheme() {
        if (mViewHelper != null) {
            mViewHelper.applyTheme();
        }
    }

    // -----------------------------------------------------------------------------------------
    //  Wallpaper behind the terminal (background transparency)
    //
    //  Four independent layers each fully hide the wallpaper on their own, so all four have to be
    //  punched through:
    //    [0] wallpaper surface ........ FLAG_SHOW_WALLPAPER          (applyWallpaperWindowFlags)
    //    [1] window surface format .... windowIsTranslucent (theme)  (applyWallpaperTheme)
    //                                   + PixelFormat.TRANSLUCENT    (applyWallpaperWindowFlags)
    //    [2] decor view background .... Color.TRANSPARENT            (applySystemBarColors)
    //    [3] TerminalView fill ........ alpha < 255                  (applyTerminalTransparency)
    //
    //  On top of that, the wallpaper itself can be blurred by the compositor (Android 12+
    //  FLAG_BLUR_BEHIND, applyBackgroundBlur) — a filter on layer [0], not an extra layer.
    // -----------------------------------------------------------------------------------------

    /**
     * True when the real device wallpaper should be visible behind the terminal, i.e. the
     * background transparency setting is above 0%.
     */
    public boolean isWallpaperVisibleBehindTerminal() {
        return mProperties != null && mProperties.getTerminalBackgroundTransparency() > 0;
    }

    /**
     * Switch to the translucent theme variant <em>before</em> {@code super.onCreate()} /
     * {@code PhoneWindow} read the theme. No-op when the wallpaper feature is off (0%): the
     * opaque theme, the OPAQUE surface format and today's zero-cost path are kept untouched.
     */
    private void applyWallpaperTheme() {
        final boolean showWallpaper = isWallpaperVisibleBehindTerminal();
        mWallpaperThemeApplied = showWallpaper;
        if (showWallpaper) {
            setTheme(R.style.Theme_TermuxActivity_DayNight_NoActionBar_Wallpaper);
        }
    }

    /**
     * Make this window a wallpaper target so SurfaceFlinger keeps the real wallpaper surface
     * alive and composites it below us, and give the window a translucent surface format.
     *
     * Called from {@code onCreate()} and from every {@link #reloadActivityStyling(boolean)}.
     * The theme half ({@code android:windowIsTranslucent}) cannot be toggled at runtime — it is
     * applied in {@link #applyWallpaperTheme()} before {@code super.onCreate()} — which is why
     * crossing the 0% boundary requires an activity recreate.
     */
    private void applyWallpaperWindowFlags() {
        final boolean showWallpaper = isWallpaperVisibleBehindTerminal();

        final Window window = getWindow();
        if (window == null) {
            return;
        }

        if (showWallpaper) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER);
            // Belt-and-braces in case an OEM theme/policy did not upgrade the surface format.
            window.setFormat(PixelFormat.TRANSLUCENT);
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER);
            window.setFormat(PixelFormat.OPAQUE);
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // With FLAG_SHOW_WALLPAPER every touch is *also* delivered to the wallpaper (that is
            // how live wallpapers are interacted with). A terminal must not leak tap coordinates
            // to a third-party wallpaper. API 31-33 has no way to opt out — a known platform
            // limitation, harmless with a static wallpaper.
            WindowManager.LayoutParams attrs = window.getAttributes();
            attrs.setWallpaperTouchEventsEnabled(!showWallpaper);
            window.setAttributes(attrs);
        }

        // Android 12+ system blur of the wallpaper composited below us. Only ever enabled when
        // the wallpaper is actually showing and the user asked for it — at 0% transparency there
        // is nothing behind the window to blur, and keeping the flag would make SurfaceFlinger
        // run a blur pass for every frame of an opaque terminal.
        applyBackgroundBlur(isWallpaperBlurRequested());
    }

    /** Push the configured background transparency to every terminal page. Mirrors setMargins(). */
    private void applyTerminalTransparency() {
        if (mSessionPagerManager == null) {
            return;
        }
        if (mProperties == null) {
            return;
        }
        mSessionPagerManager.setTerminalBackgroundTransparency(getEffectiveBackgroundTransparency());
    }

    /** Push the stretched-glyph-grid setting to every terminal page and the overview. */
    private void applyTerminalStretchGlyphGrid() {
        final TermuxAppSharedPreferences prefs = getPreferences();
        if (prefs == null) {
            return;
        }
        final boolean enabled = prefs.isTerminalStretchGlyphGridEnabled();
        if (mSessionPagerManager != null) {
            mSessionPagerManager.setStretchGlyphGrid(enabled);
        }
        if (mSessionOverviewController != null) {
            mSessionOverviewController.onStretchGlyphGridChanged();
        }
    }

    /**
     * Re-apply the current terminal palette to the placeholder page's overlay — the "+ new session"
     * block and the directory menu's rows.
     * <p>
     * Those colours are baked into the views when the placeholder slot is bound, and a colour-scheme
     * change rebinds nothing: while the user sits on a real tab the placeholder page stays in
     * RecyclerView's view cache. Called from the scheme-application path, without it the overlay
     * kept the previous scheme's colours until the slot was rebound by the next tab addition.
     */
    public void applyPlaceholderColors() {
        if (mSessionPagerManager != null) {
            mSessionPagerManager.applyPlaceholderColors();
        }
    }

    // -----------------------------------------------------------------------------------------
    //  Wallpaper blur — Android 12+ system blur (FLAG_BLUR_BEHIND)
    //
    //  Blur-behind is a *cross-window* effect: SurfaceFlinger blurs whatever is behind our
    //  window (the wallpaper surface) and composites it below us. Our own layer is never an
    //  input to it, so terminal output cannot change the blurred picture — but every composed
    //  frame does re-run the blur pass. Hence: the radius stays at the cheapest recommended
    //  value, and the flag is dropped entirely at 0% transparency.
    //
    //  Below API 31 the feature simply does not exist. There is deliberately no custom blur
    //  fallback (no RenderScript / RenderEffect / downscaled wallpaper snapshot — a snapshot of
    //  the real wallpaper is not obtainable by a third-party app in the first place), so the
    //  wallpaper just stays sharp there.
    // -----------------------------------------------------------------------------------------

    /** Blur radius in pixels for {@code FLAG_BLUR_BEHIND}: clamped to the user setting. */
    private int getBlurRadiusPx() {
        if (mProperties == null)
        {
            return TermuxPreferenceConstants.TERMUX_APP.DEFAULT_VALUE_TERMINAL_BACKGROUND_BLUR_RADIUS;
        }
        final int r = mProperties.getTerminalBackgroundBlurRadius();
        if (r < TermuxPreferenceConstants.TERMUX_APP.MIN_TERMINAL_BACKGROUND_BLUR_RADIUS)
        {
            return TermuxPreferenceConstants.TERMUX_APP.MIN_TERMINAL_BACKGROUND_BLUR_RADIUS;
        }
        if (r > TermuxPreferenceConstants.TERMUX_APP.MAX_TERMINAL_BACKGROUND_BLUR_RADIUS)
        {
            return TermuxPreferenceConstants.TERMUX_APP.MAX_TERMINAL_BACKGROUND_BLUR_RADIUS;
        }
        return r;
    }

    /**
     * Whether the system can currently blur content behind a window at all. This flips at
     * runtime: battery saver, an unsupported GPU, multimedia tunneling and minimal-post-
     * processing all turn it off.
     */
    private boolean isCrossWindowBlurEnabledCompat() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return false;
        }
        WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        return wm != null && wm.isCrossWindowBlurEnabled();
    }

    /** Whether the user asked for the wallpaper behind the terminal to be blurred. */
    private boolean isWallpaperBlurRequested() {
        return mProperties != null
            && mProperties.getTerminalBackgroundTransparency() > 0
            && mProperties.getTerminalBackgroundBlurRadius() > 0;
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private static void setBlurBehind(@NonNull Window window, boolean enabled, int radiusPx) {
        WindowManager.LayoutParams attrs = window.getAttributes();
        if (enabled) {
            attrs.flags |= WindowManager.LayoutParams.FLAG_BLUR_BEHIND;
            attrs.setBlurBehindRadius(radiusPx);
        } else {
            attrs.flags &= ~WindowManager.LayoutParams.FLAG_BLUR_BEHIND;
            attrs.setBlurBehindRadius(0);
        }
        window.setAttributes(attrs);
    }

    /**
     * Turn the Android 12+ system blur of whatever is behind this window on or off.
     *
     * A no-op below API 31. When blur is requested but the system refuses to provide it, the
     * flag is cleared instead — the wallpaper stays visible, just unblurred.
     */
    private void applyBackgroundBlur(boolean enabled) {
        final Window window = getWindow();
        if (window == null) {
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return;
        }

        if (enabled && !isCrossWindowBlurEnabledCompat()) {
            // Battery saver / GPU limitation / multimedia tunneling: the compositor would drop
            // the blur anyway. Keep the wallpaper, just unblurred.
            Logger.logDebug(LOG_TAG, "Wallpaper blur requested but cross-window blur is disabled by the system");
            setBlurBehind(window, false, getBlurRadiusPx());
            return;
        }
        setBlurBehind(window, enabled, getBlurRadiusPx());
    }

    /**
     * Transparency actually handed to the terminal, in percent.
     *
     * Equals the configured value except when the user asked for blur and the system cannot
     * provide it: AOSP explicitly recommends making the layer more opaque in that case,
     * otherwise text over a busy, unblurred wallpaper becomes unreadable. The decor view
     * (status/nav bar areas) uses the same value via {@link #applySchemeColors()} so the whole
     * window stays uniform.
     */
    public int getEffectiveBackgroundTransparency() {
        if (mProperties == null) {
            return 0;
        }
        final int percent = mProperties.getTerminalBackgroundTransparency();
        if (percent <= 0) {
            return 0;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                && mProperties.getTerminalBackgroundBlurRadius() > 0
                && !isCrossWindowBlurEnabledCompat()) {
            return percent / 2;
        }
        return percent;
    }

    /**
     * Paint the window surface behind the all-sessions overview.
     *
     * <p>The overview hides the live terminal, tab strip and floating controls instead of
     * covering them with an opaque scrim. Each card carries the terminal background itself at
     * the configured transparency; with the wallpaper feature on the controller passes the
     * overview backdrop colour here, whose transparency is 20 percentage points above the
     * terminal's so the wallpaper still shows while the grid is dimmed more than the terminal.
     * The flying terminal gets its own transparent cut-out above this layer. The terminal-coloured
     * decor still drives the status/navigation-bar icon appearance.</p>
     *
     * <p>The colour's own alpha is honoured. Passing {@code 0} as the transparency percent keeps
     * {@link #applySystemBarColors(Window, int, boolean, int)} from overwriting it.</p>
     *
     * @param color live terminal background colour, with the alpha the overview wants
     */
    public void applyOverviewWindowBackground(int color) {
        final Window window = getWindow();
        if (window == null) {
            return;
        }
        applySystemBarColors(window, color, ColorSchemeUtils.isColorLight(color), 0);
        // The overview owns the status-bar backdrop while it is open; do not paint a session
        // progress band into the backdrop. updateWindowProgress() sees the overview state.
        updateWindowProgress();
    }

    /**
     * Paint the normal terminal window surface unless the overview owns it.
     *
     * <p>The overview deliberately uses a more transparent backdrop than the live terminal
     * (see {@link com.termux.app.terminal.SessionOverviewController}). A normal terminal update
     * arriving while the grid is visible — most visibly the page-selected callback that follows
     * the overview's add-session button — would otherwise make the whole grid more opaque for a
     * frame or until the next overview callback. Notify the controller instead; it either paints
     * its backdrop immediately or defers the colour until the new card's reveal ends.</p>
     */
    public void applyTerminalWindowBackground(int background) {
        if (isSessionOverviewShowing()) {
            if (mSessionOverviewController != null) {
                mSessionOverviewController.onTerminalBackgroundChanged();
            }
            return;
        }
        final Window window = getWindow();
        if (window == null) {
            return;
        }
        applySystemBarColors(window, background, isCachedSchemeLight(),
                getEffectiveBackgroundTransparency());
        updateWindowProgress();
    }

    /**
     * Set only the decor fill while the overview crossfades its backdrop. The status bars are
     * already transparent and edge-to-edge, so changing the colour here must not reapply their
     * flags on every animation frame. The colour is used as-is, including its alpha: the
     * overview controller supplies a transparent backdrop while the wallpaper is visible.
     */
    public void applyWindowBackgroundColor(int color) {
        final Window window = getWindow();
        if (window == null) {
            return;
        }
        applyWindowSurfaceColor(window, color, 0);
    }

    /** The decor colour currently visible behind the content, including its alpha. */
    public int getWindowBackgroundColor() {
        if (mWindowBackgroundDrawable != null) {
            return mWindowBackgroundDrawable.getBaseColor();
        }
        final Window window = getWindow();
        if (window != null) {
            final Drawable background = window.getDecorView().getBackground();
            if (background instanceof ColorDrawable) {
                return ((ColorDrawable) background).getColor();
            }
        }
        return getSchemeWindowBackgroundColor();
    }

    /** The normal app decor colour, including the effective transparency alpha. */
    public int getSchemeWindowBackgroundColor() {
        final int color = mColorSchemeManager.getSchemeBackground();
        return windowSurfaceColor(color, getEffectiveBackgroundTransparency());
    }

    /**
     * Window background colour for one session, including the effective transparency alpha.
     *
     * <p>OSC 4/11 can repaint a session's palette without changing the global scheme, so the
     * status-bar base for a tab has to come from that session's live emulator colours rather than
     * from {@link #getSchemeWindowBackgroundColor()}. This is the same colour the window uses while
     * the session is active, which keeps a status-bar fill in a background tab identical to the one
     * the session will show after switching to it.</p>
     */
    public int getSessionWindowBackgroundColor(@Nullable TerminalSession session) {
        if (session != null && session.getEmulator() != null) {
            final int color = session.getEmulator().mColors
                .mCurrentColors[TextStyle.COLOR_INDEX_BACKGROUND];
            return windowSurfaceColor(color, getEffectiveBackgroundTransparency());
        }
        return getSchemeWindowBackgroundColor();
    }

    /** Register the cross-window-blur availability listener (API 31+). */
    @RequiresApi(Build.VERSION_CODES.S)
    private void registerCrossWindowBlurListener() {
        if (mCrossWindowBlurListener != null) {
            return;
        }   // already registered
        WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        if (wm == null) {
            return;
        }
        mCrossWindowBlurListener = enabled -> applyBackgroundBlur(isWallpaperBlurRequested());
        // Delivers the current value immediately, so this also applies the right state on start.
        wm.addCrossWindowBlurEnabledListener(ContextCompat.getMainExecutor(this), mCrossWindowBlurListener);
    }

    /** Unregister the listener; it holds a reference to this activity. */
    @RequiresApi(Build.VERSION_CODES.S)
    private void unregisterCrossWindowBlurListener() {
        if (mCrossWindowBlurListener == null) {
            return;
        }
        WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        if (wm != null) {
            wm.removeCrossWindowBlurEnabledListener(mCrossWindowBlurListener);
        }
        mCrossWindowBlurListener = null;
    }

    /**
     * Apply the user-selected screen orientation to the given activity.
     * Reads "screen_orientation" from the "termux_prefs" file (written by the
     * Settings screen-orientation list). Valid values: "sensor",
     * "portrait_follow_sensor", "landscape_follow_sensor", "portrait", "landscape".
     * Default is "sensor" on tablets (smallestScreenWidthDp >= 600) and "portrait"
     * on phones. The system rotation lock outranks the preference; see
     * {@link TermuxActivityUtils#applyScreenOrientation(Activity)}.
     */
    public static void applyScreenOrientation(@NonNull Activity activity) {
        TermuxActivityUtils.applyScreenOrientation(activity);
    }

    /** Convert dp to pixels using the current display density. */
    private int dpToPx(int dp) {
        return TermuxActivityUtils.dpToPx(this, dp);
    }

    private void setMargins() {
        // The margins are applied to each terminal page INSIDE the pager (via
        // SessionPagerManager -> TerminalPagerAdapter), NOT to the pager container:
        // with the margins on the container, the pager itself is inset from the screen
        // edges and a horizontal swipe clips the neighbouring page at the container
        // boundary instead of revealing it edge-to-edge. When the pager does not exist
        // yet (first call from onCreate, before setTermuxTerminalViewAndClients()),
        // SessionPagerManager.setup() applies the margins from the properties itself.
        if (mSessionPagerManager == null) {
            return;
        }
        mSessionPagerManager.setTerminalMargins(mProperties.getTerminalMarginLeft(),
                mProperties.getTerminalMarginTop(),
                mProperties.getTerminalMarginRight(),
                mProperties.getTerminalMarginBottom());

        // The floating toggle-text-input button used to live inside the (margin-inset)
        // container, so it followed the terminal's right margin automatically. Now that
        // the margins live on the terminal pages, push the button's own right margin by
        // the terminal's right inset so it keeps clearing the terminal edge (and its
        // scrollbar) by the same gap as before.
        updateFloatingButtonMargin();
    }

    private void setTermuxTerminalViewAndClients() {
        mTermuxTerminalSessionActivityClient = new TermuxTerminalSessionActivityClient(this);
        mTermuxTerminalViewClient = new TermuxTerminalViewClient(this, mTermuxTerminalSessionActivityClient);

        // Set up the horizontal session pager (ViewPager2). The pager owns the TerminalViews now;
        // mTerminalView is (re)assigned to the active page in SessionPagerManager.onTerminalPageSelected().
        androidx.viewpager2.widget.ViewPager2 pager = findViewById(R.id.terminal_view_pager);
        mSessionPagerManager = new SessionPagerManager(this, pager);
        mSessionPagerManager.setup();

        if (mTermuxTerminalViewClient != null)
        {
            mTermuxTerminalViewClient.onCreate();
        }

        if (mTermuxTerminalSessionActivityClient != null)
        {
            mTermuxTerminalSessionActivityClient.onCreate();
        }
    }

    public void setTermuxSessionsListView() {
        mTermuxSessionTabsController = new TermuxSessionTabsController(this);
        // The controller is created when the service connects, after the initial theme pass has
        // already run (and whose checkForFontAndColors() now early-returns on the same key).
        // Push the cached scheme colors into the fresh controller so tabs and pager swipes do
        // not start from the palette defaults (black text, no scheme background).
        if (mTermuxTerminalSessionActivityClient != null) {
            mTermuxTerminalSessionActivityClient.applyPanelColorsForCurrentScheme();
        }

        ImageButton newSessionTabButton = findViewById(R.id.new_session_tab_button);
        if (newSessionTabButton != null) {
            // Tap opens a new tab (default cwd); long-press creates a named session.
            newSessionTabButton.setOnClickListener(v -> mTermuxTerminalSessionActivityClient.addNewSession(false, null));
            newSessionTabButton.setOnLongClickListener(v -> {
                TextInputDialogUtils.textInput(TermuxActivity.this, R.string.title_create_named_session, null,
                    R.string.action_create_named_session_confirm, text -> mTermuxTerminalSessionActivityClient.addNewSession(false, text),
                    R.string.action_failsafe_mode, text -> mTermuxTerminalSessionActivityClient.addNewSession(true, text),
                    -1, null, null);
                return true;
            });

            // The button keeps the strip's own gesture: swipe towards the terminal to open the
            // directory-history popup, while a plain tap or long-press still reaches the click
            // and long-click listeners above. A picked directory opens an active tab, exactly
            // like the tap above.
            attachDirectoryHistorySwipeGesture(newSessionTabButton, null, false);
        }
    }

    /**
     * Wire the directory-history swipe onto an add-session button, leaving a plain tap or
     * long-press to the button's own click listeners.
     *
     * <p>A drag counts only when it dominates vertically. The popup opens on the side the
     * button faces — above a bottom-pinned button, below a top one — and the finger is tracked
     * across the rows while it is held. The tab strip's button follows the strip's configured
     * position; the overview's button is pinned to the bottom of the screen, so it always swipes
     * up.</p>
     *
     * @param forcedUpward {@code null} to follow the tab-panel position, otherwise the fixed
     *                     direction: {@code true} for an upward swipe, {@code false} downward
     * @param keepCurrentTab true when a picked directory must only append a tab without making
     *                       it active (the overview's button, which never switches the terminal
     *                       behind the overlay — same as its plain tap)
     */
    private void attachDirectoryHistorySwipeGesture(@NonNull ImageButton button,
                                                    @Nullable Boolean forcedUpward,
                                                    boolean keepCurrentTab) {
        final DirectoryHistoryPopupController popup = mDirectoryHistoryPopupCtrl;
        if (popup == null) {
            return;
        }

        final int touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
        final DirectorySwipeState swipeState = new DirectorySwipeState(keepCurrentTab);
        button.setOnTouchListener((v, event) -> handleDirectorySwipeTouch(popup, forcedUpward,
                touchSlop, swipeState, v, event));
    }

    private boolean handleDirectorySwipeTouch(@NonNull DirectoryHistoryPopupController popup,
                                              @Nullable Boolean forcedUpward, int touchSlop,
                                              @NonNull DirectorySwipeState state,
                                              @NonNull View button,
                                              @NonNull MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                startDirectorySwipe(state, button, event);
                return false;   // let click / long-press proceed
            case MotionEvent.ACTION_MOVE:
                return moveDirectorySwipe(popup, forcedUpward, touchSlop, state, button, event);
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                return endDirectorySwipe(popup, state, button, event);
            default:
                return false;
        }
    }

    private void startDirectorySwipe(@NonNull DirectorySwipeState state,
                                     @NonNull View button,
                                     @NonNull MotionEvent event) {
        state.downX = event.getRawX();
        state.downY = event.getRawY();
        state.active = true;
        state.consumed = false;
        state.generation++;
        // Show the active background immediately on touch-down and keep it lit for the whole
        // gesture (tap or swipe). state_pressed is not reliable for the strip button because it
        // lives in a HorizontalScrollView that can send ACTION_CANCEL, so the selected state is
        // driven explicitly.
        button.setSelected(true);
        // Stop the tabs' HorizontalScrollView from intercepting the touch stream (which would
        // send ACTION_CANCEL and clear the active state / dismiss the popup). This is a no-op
        // for the overview button, which has no scrolling ancestor.
        disallowTabScrollIntercept(button, true);
    }

    private boolean moveDirectorySwipe(@NonNull DirectoryHistoryPopupController popup,
                                       @Nullable Boolean forcedUpward, int touchSlop,
                                       @NonNull DirectorySwipeState state,
                                       @NonNull View button,
                                       @NonNull MotionEvent event) {
        if (!state.active) {
            return false;
        }
        // Popup already open: track the finger to highlight items.
        if (popup.isShowing()) {
            popup.updateHighlight(event.getRawX(), event.getRawY());
            return true;
        }
        final float dy = event.getRawY() - state.downY;
        final float dx = event.getRawX() - state.downX;
        // Re-read the preference every move so a settings change takes effect without
        // restarting the activity. A fixed direction is used by the overview's bottom-pinned
        // button.
        final boolean upward = forcedUpward != null ? forcedUpward : isTabPanelAtBottom();
        if (!shouldOpenDirectorySwipe(popup, dy, dx, upward, touchSlop)) {
            return false;
        }
        state.consumed = true;
        button.setSelected(true);   // keep the active background lit
        button.cancelLongPress();   // cancel pending long-press before it fires
        popup.show(button, upward);
        return true;   // consume: cancels pending click/long-press
    }

    private static boolean shouldOpenDirectorySwipe(
            @NonNull DirectoryHistoryPopupController popup, float dy, float dx,
            boolean upward, int touchSlop) {
        // A drag counts only when it dominates vertically.
        final boolean triggered = upward ? dy < -touchSlop : dy > touchSlop;
        return triggered && Math.abs(dy) > Math.abs(dx) && popup.shouldShow();
    }

    private boolean endDirectorySwipe(@NonNull DirectoryHistoryPopupController popup,
                                      @NonNull DirectorySwipeState state,
                                      @NonNull View button,
                                      @NonNull MotionEvent event) {
        final boolean wasPopup = popup.isShowing();
        if (wasPopup) {
            resolveDirectoryPopupSelection(popup, state.keepCurrentTab, event.getActionMasked());
        }
        final boolean consume = wasPopup || state.consumed;
        state.active = false;
        disallowTabScrollIntercept(button, false);
        if (consume) {
            button.setSelected(false);
            button.setPressed(false);
            return true;
        }
        if (event.getActionMasked() == MotionEvent.ACTION_UP) {
            // Do NOT clear the selected state synchronously here: View.setSelected(false) calls
            // resetPressedState(), and View.onTouchEvent() only performs the click while
            // PFLAG_PRESSED is still set. Clearing it before returning false swallowed every
            // plain tap on the add button. Leave pressed alone for onTouchEvent(), then clear
            // selected once the click has been posted.
            postDelayedSelectedClear(state, button);
            return false;   // let onTouchEvent() decide tap vs long-press
        }
        // ACTION_CANCEL: there is no click to protect.
        button.setSelected(false);
        button.setPressed(false);
        return false;
    }

    private static void resolveDirectoryPopupSelection(
            @NonNull DirectoryHistoryPopupController popup, boolean keepCurrentTab, int action) {
        final int selected = popup.getHighlightIndex();
        popup.dismiss();
        if (action != MotionEvent.ACTION_UP) {
            return;
        }
        if (selected == DirectoryHistoryPopupController.CLEAR_ALL_TAG) {
            popup.confirmClear();
            return;
        }
        if (selected >= 0) {
            popup.pick(selected, keepCurrentTab);
        }
    }

    private static void postDelayedSelectedClear(@NonNull DirectorySwipeState state,
                                                 @NonNull View button) {
        final int generation = state.generation;
        button.post(() -> {
            if (state.generation == generation) {
                button.setSelected(false);
            }
        });
    }

    /** Per-gesture state for one add-session button's directory-history swipe. */
    private static final class DirectorySwipeState {
        /**
         * True once a swipe has opened the popup. Kept for the whole gesture so lifting after
         * the popup closed early still counts as a swipe and cannot turn into a stray click.
         */
        boolean consumed;
        /** Guards the deferred selected-state clear against a new press arriving first. */
        int generation;
        boolean active;
        float downX;
        float downY;
        /** Picked directories only append a tab and keep the current one active. */
        final boolean keepCurrentTab;

        private DirectorySwipeState(boolean keepCurrentTab) {
            this.keepCurrentTab = keepCurrentTab;
        }
    }

    /**
     * The overview's floating add-session button. It is the pencil's visual twin and shares the
     * tab strip's "+" gesture: a tap opens a default session, an upward swipe opens the
     * directory-history popup above the button. Both paths only append a tab: the active page
     * must not move while the overview is open.
     */
    private void setOverviewAddSessionButtonView() {
        final ImageButton addButton = findViewById(R.id.session_overview_add_button);
        if (addButton == null) {
            return;
        }
        addButton.setOnClickListener(v -> {
            if (mTermuxTerminalSessionActivityClient == null) {
                return;
            }
            final boolean flight = mSessionOverviewController != null
                    && mSessionOverviewController.prepareAddTabFlight();
            mTermuxTerminalSessionActivityClient.addNewSessionInOverview(false, null);
            if (flight && mSessionOverviewController != null)
            {
                mSessionOverviewController.finishAddTabRequest();
            }
        });
        attachDirectoryHistorySwipeGesture(addButton, true, true);
    }

    /**
     * Allow / disallow the session-tabs {@link HorizontalScrollView} from intercepting the touch
     * stream of a descendant view (the new-session button). The disallow flag only affects the
     * ancestor that actually performs interception, so we walk up the parent chain until we reach
     * the {@link HorizontalScrollView} rather than calling it on the button's immediate parent
     * (a {@link LinearLayout} that never intercepts).
     */
    private void disallowTabScrollIntercept(View child, boolean disallow) {
        android.view.ViewParent p = child.getParent();
        while (p != null && !(p instanceof android.widget.HorizontalScrollView)) {
            p = p.getParent();
        }
        if (p != null) {
            p.requestDisallowInterceptTouchEvent(disallow);
        }
    }

    private void setTerminalToolbarView(Bundle savedInstanceState) {
        mTermuxTerminalExtraKeys = new TermuxTerminalExtraKeys(this, getTerminalView(),
            mTermuxTerminalViewClient, mTermuxTerminalSessionActivityClient);

        // Set default height for toolbar items (37.5dp as in original layout)
        mTerminalToolbarDefaultHeight = TermuxActivityUtils.dpToPx(this, 37.5f);

        // Setup ExtraKeysView
        ExtraKeysView extraKeysView = findViewById(R.id.terminal_toolbar_extra_keys);
        extraKeysView.setExtraKeysViewClient(mTermuxTerminalExtraKeys);
        extraKeysView.setButtonTextAllCaps(mProperties.shouldExtraKeysTextBeAllCaps());
        extraKeysView.setDynamicFontSize(getPreferences().isExtraKeysDynamicFontSizeEnabled(this));
        extraKeysView.setRuntimeEdgeIndicatorsEnabled(getPreferences().isExtraKeysEdgeIndicatorsEnabled());
        setExtraKeysView(extraKeysView);

        // Recreated views have no IME memory, so decide the strip immediately after inflation.
        applyExtraKeysToKeyboardVisibility();

        // Decide whether this panel folds before it is sized and built, so the height below and the
        // reload at the end of this method already work on the folded row count. The result is
        // ignored on purpose: this method reloads the panel unconditionally anyway.
        applyExtraKeysCompaction();

        setTerminalToolbarHeight();

        // Ensure the toggle button anchor is correct even when toolbar is initially GONE.
        applyBottomStripAnchors();

        // Load extra keys buttons - needed after activity recreate (theme change)
        if (mTermuxTerminalExtraKeys.getExtraKeysInfo() != null) {
            extraKeysView.reload(mTermuxTerminalExtraKeys.getExtraKeysInfo(), mTerminalToolbarDefaultHeight);
        }

        // Push cached scheme colors to the freshly created extra-keys view so the panel is
        // themed on the first frame, before the service connects and applyPanelColors() runs.
        // On cold start the cache may be empty (service not connected yet), so seed it from
        // preferences first to avoid a black/transparent flash of the extra-keys panel.
        TermuxColorSchemeManager csm = getColorSchemeManager();
        if (csm.getButtonBg() == 0) {
            csm.recompute(getPreferences(), getEffectiveBackgroundTransparency());
        }
        extraKeysView.setButtonColors(csm.getButtonText(),
                TermuxColorSchemeManager.activeTextColor(csm.getButtonText()),
                csm.getButtonBg(), csm.getButtonActiveBg());

        // Setup text input
        final EditText editText = getTerminalToolbarTextInput();
        // Per-session input text is bound via restoreTextInputForSession() on every
        // session switch and panel show; on first creation just clear it.
        editText.setText("");

        // Record per-session focus: when the text input gains focus, remember that
        // input goes to the panel (true) for the current session.
        editText.setOnFocusChangeListener((v, hasFocus) -> {
            if (hasFocus) {
                setFocusOnInputForCurrentSession(true);
            }
            if (!hasFocus) {
                dismissAutoCompleteSuggestions();
            }
        });

        // Auto-complete + caret-reposition handled by AutoCompleteController in constructor.
        editText.setOnEditorActionListener((v, actionId, event) -> {
            sendTextInputPanel(mPreferences.shouldTextInputAppendEnter(), true, true);
            return true;
        });

        // Restore text input panel visibility state for the current session (if any).
        // Falls back to the legacy global preference for sessions not yet tracked.
        // The text input panel and extra keys share one slot, so they stay inverted.
        // Pass applyFocus=false so we don't pop the keyboard at startup (respects
        // setSoftKeyboardState's startup-hidden preference).
        applyTextInputVisibilityForSession(getCurrentSession(), false);
    }

    /**
     * Send the text input panel contents without appending Enter.
     *
     * <p>Used by the SEND_INPUT extra key. History, clearing and hiding the input panel behave
     * the same as for the keyboard send button; only the keyboard is left open even when the
     * "Action on send" preference says to hide it. An empty panel sends nothing.</p>
     */
    public void sendTextInputPanelWithoutEnter() {
        sendTextInputPanel(false, false, false);
    }

    /**
     * Shared send path for the keyboard send button and the SEND_INPUT extra key.
     *
     * @param appendEnter whether to append a carriage return to non-empty text
     * @param sendEnterIfEmpty whether an empty panel should send a lone carriage return
     * @param hideKeyboardAfterSend whether the "hide keyboard" part of the "Action on send"
     *                              preference may dismiss the IME. True for the keyboard send
     *                              button, false for SEND_INPUT: pressing a panel button must
     *                              not hide the keyboard.
     */
    private void sendTextInputPanel(boolean appendEnter, boolean sendEnterIfEmpty, boolean hideKeyboardAfterSend) {
        TerminalSession session = getCurrentSession();
        if (session == null) {
            return;
        }

        final EditText editText = getTerminalToolbarTextInput();
        if (editText == null) {
            return;
        }

        // Sending text runs a terminal action, so dismiss the transient strip as typing would.
        onTerminalInteraction();

        if (session.isRunning()) {
            writeTextInput(session, editText, appendEnter, sendEnterIfEmpty);

            // Clear the field and the per-session saved text/caret BEFORE
            // hiding the panel. Otherwise setTextInputVisible(false) ->
            // saveTextInputForCurrentSession() re-persists the just-sent
            // text (the field is still non-empty at that point) and it
            // reappears when the panel is opened again.
            // Use getText().clear() instead of setText("") so we mutate the
            // Editable in place and don't trigger InputMethodManager.restartInput
            // (which would drop the first key the user types afterwards).
            // clearInput() drops only the text/caret/focus, preserving the
            // per-session VISIBILITY flag so isTextInputVisible() and Back
            // keep working when the panel stays open.
            editText.getText().clear();
            mTextInputState.clearInput(session.mHandle);
            // The store no longer holds the text we memoised — drop the memo so the next
            // save re-reads the (now empty) field instead of trusting a stale copy.
            mLastSavedInputText = null;
            mLastSavedInputSession = null;

            // Hiding the input panel still follows the "Action on send" preference for both
            // send paths. The keyboard part does not: SEND_INPUT is an extra-keys button, so
            // pressing it must never dismiss the IME even when "hide keyboard" is selected.
            boolean hidePanel = mPreferences.shouldTextInputHideOnSend();
            boolean hideKeyboard = hideKeyboardAfterSend && mPreferences.shouldTextInputHideKeyboardOnSend();

            if (hidePanel) {
                setTextInputVisible(false);
                // When the keyboard is also being hidden and the extra keys panel
                // is tied to the keyboard (the keyboard-only mode, or the landscape-aware
                // mode in landscape), collapse the extra keys panel directly so we don't briefly flash
                // them on screen before the IME-visibility signal catches up. The
                // panel and keyboard are dismissed in one go.
                collapseExtraKeysForPanelHide(hideKeyboard);
                updateToggleTextInputButtonIcon();
            }

            if (hideKeyboard) {
                mTermuxTerminalViewClient.hideSoftKeyboardAfterSend();
            }
        } else {
            mTermuxTerminalSessionActivityClient.removeFinishedSession(session);
            editText.getText().clear();
        }
    }

    private void writeTextInput(TerminalSession session, EditText editText, boolean appendEnter,
                                boolean sendEnterIfEmpty) {
        final String textToSend = editText.getText().toString();
        if (textToSend.length() > 0) {
            // Remember non-empty sent messages in the history (dedup, newest first).
            // NOTE: the history stores the raw text WITHOUT the trailing newline.
            addToMessageHistory(textToSend);
            // The keyboard send button appends a carriage return so the line is submitted.
            // SEND_INPUT passes false and writes the text exactly as typed.
            session.write(appendEnter ? textToSend + "\r" : textToSend);
        } else if (sendEnterIfEmpty) {
            // Empty field from the keyboard send button: send a lone Enter.
            session.write("\r");
        }
    }

    private void collapseExtraKeysForPanelHide(boolean hideKeyboard) {
        if (hideKeyboard && shouldHideExtraKeysWithKeyboardNow() && mExtraKeysView != null) {
            mExtraKeysView.setVisibility(View.GONE);
        }
    }

    public void setTerminalToolbarHeight() {
        final ExtraKeysView extraKeysView = getExtraKeysView();
        if (extraKeysView == null) {
            return;
        }

        final int storedRows = (mTermuxTerminalExtraKeys == null
            || mTermuxTerminalExtraKeys.getExtraKeysInfo() == null)
            ? 0 : mTermuxTerminalExtraKeys.getExtraKeysInfo().getMatrix().length;

        // The panel is sized from the row count the view is actually built with, not from the stored
        // layout: with landscape compaction on, the same layout is rendered in fewer rows, and sizing
        // the panel by the stored count would leave the folded keys sitting in a too-tall panel (or
        // clip the bottom row in the opposite case). Both this method and ExtraKeysView.reload() ask
        // the same helper, so the two can never disagree about how many rows there are.
        final int rows = ExtraKeysCompaction.effectiveRowCount(storedRows,
            extraKeysView.isLandscapeCompactActive());

        ViewGroup.LayoutParams layoutParams = extraKeysView.getLayoutParams();
        layoutParams.height = Math.round(mTerminalToolbarDefaultHeight * rows *
            mProperties.getTerminalToolbarHeightScaleFactor());
        extraKeysView.setLayoutParams(layoutParams);
    }

    /**
     * Point the extra-keys panel at the fold state that the current window and preferences imply:
     * fold the rows when the window is in landscape <em>and</em> the user asked for it.
     *
     * <p>Only the flag on the view is set here — the grid itself is rebuilt by whoever reloads the
     * panel. That split is what keeps the call cheap: callers that reload unconditionally (activity
     * creation, a styling reload) just call this first and ignore the result, while the ones that
     * would otherwise rebuild the panel for nothing (a configuration change) use the result to decide
     * whether a rebuild is needed at all.
     *
     * @return {@code true} when the panel's grid no longer matches the fold state, i.e. when the
     *         caller owes the view a {@link ExtraKeysView#reload(com.termux.shared.termux.extrakeys.ExtraKeysInfo, float)}
     */
    private boolean applyExtraKeysCompaction() {
        return applyExtraKeysCompaction(null);
    }

    /**
     * The same decision as {@link #applyExtraKeysCompaction()}, with the {@link Configuration} to read
     * the orientation from given explicitly.
     *
     * @param changedConfig the configuration the platform is applying, when this runs from
     *        {@link #onConfigurationChanged(Configuration)}; {@code null} to read the activity's own
     *        configuration (activity creation, a styling reload, a resume).
     */
    private boolean applyExtraKeysCompaction(@Nullable Configuration changedConfig) {
        final ExtraKeysView extraKeysView = getExtraKeysView();
        if (extraKeysView == null) {
            return false;
        }

        final boolean fold = mPreferences.isExtraKeysCompactLandscapeEnabled(this)
            && isLandscape(changedConfig);
        final ExtraKeysCompaction.Mode mode =
            ExtraKeysCompaction.modeFromPreferenceValue(mPreferences.getExtraKeysCompactMode());
        return extraKeysView.setLandscapeCompact(fold, mode);
    }

    /**
     * Re-fold the panel if the window no longer matches the fold state it was built with, and rebuild
     * it when it has to change.
     *
     * <p>Called from {@link #onConfigurationChanged(Configuration)} — where a rotation, a
     * split-screen resize and a floating-window resize all arrive, since the activity handles those
     * itself (see the manifest's {@code configChanges}) — and from {@link #onResume()}, so the panel
     * is re-decided whenever this window is (again) the one in front. That second call is the same
     * "state ours again on resume" step as {@code reassertTerminalViewSize()}: cheap, because it
     * returns immediately unless the fold state actually flipped.
     *
     * @param changedConfig see {@link #applyExtraKeysCompaction(Configuration)}
     */
    private void updateExtraKeysCompaction(@Nullable Configuration changedConfig) {
        if (!applyExtraKeysCompaction(changedConfig)) {
            return;
        }

        final ExtraKeysView extraKeysView = getExtraKeysView();
        if (extraKeysView == null) {
            return;
        }

        if (mTermuxTerminalExtraKeys != null && mTermuxTerminalExtraKeys.getExtraKeysInfo() != null) {
            extraKeysView.reload(mTermuxTerminalExtraKeys.getExtraKeysInfo(), mTerminalToolbarDefaultHeight);
        }
        setTerminalToolbarHeight();
    }

    /** {@link #updateExtraKeysCompaction(Configuration)} against the activity's own configuration. */
    private void updateExtraKeysCompaction() {
        updateExtraKeysCompaction(null);
    }

    /**
     * Whether the window is in landscape, i.e. wider than it is tall.
     *
     * <p>The configuration handed to {@link #onConfigurationChanged(Configuration)} is
     * authoritative while that change is being applied. For callbacks that arrive afterwards
     * without a configuration (IME changes, focus, styling reloads), the last dispatched
     * orientation is used instead of the decor bounds: the decor is still sized for the previous
     * orientation until the next layout pass, which made the landscape-aware settings react one
     * rotation late.</p>
     *
     * <p>The bubble is the exception. Its shape is not the display orientation, so its own decor
     * bounds remain the right answer once it has been laid out. WindowManager metrics cannot be
     * used for it: they are reported in the display's unrotated space.</p>
     *
     * @param changedConfig the configuration being applied, or {@code null} to use the last
     *                      dispatched orientation (or the activity's configuration before the
     *                      first dispatch).
     */
    private boolean isLandscape(@Nullable Configuration changedConfig) {
        if (changedConfig != null)
        {
            return changedConfig.orientation == Configuration.ORIENTATION_LANDSCAPE;
        }

        if (isBubbleWindow()) {
            final View decorView = getWindow() != null ? getWindow().getDecorView() : null;
            if (decorView != null && decorView.getWidth() > 0 && decorView.getHeight() > 0)
            {
                return decorView.getWidth() > decorView.getHeight();
            }
        }

        if (mLastConfigurationOrientation != Configuration.ORIENTATION_UNDEFINED)
        {
            return mLastConfigurationOrientation == Configuration.ORIENTATION_LANDSCAPE;
        }

        return getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
    }

    /**
     * Whether this activity's window is currently wider than it is tall.
     *
     * <p>This is the shape the tab-height mode must follow. It reads the window's screen
     * dimensions instead of {@link Configuration#orientation}: in split-screen and freeform
     * windows the activity can be portrait-shaped while the display orientation is landscape,
     * and the tabs must match the window they are drawn in. The bubble is the one window whose
     * measured decor bounds are more reliable than the configuration once it has been laid
     * out.</p>
     *
     * @param changedConfig the configuration being applied on a rotation or resize, or
     *                      {@code null} to use the last dispatched window shape
     */
    public boolean isWindowLandscape(@Nullable Configuration changedConfig) {
        if (isBubbleWindow() && changedConfig == null) {
            final View decorView = getWindow() != null ? getWindow().getDecorView() : null;
            if (decorView != null && decorView.getWidth() > 0 && decorView.getHeight() > 0)
            {
                return decorView.getWidth() > decorView.getHeight();
            }
        }
        if (changedConfig == null) {
            return mLastWindowLandscape;
        }
        return TabStripMetrics.isWindowLandscape(changedConfig);
    }

    public void toggleTerminalToolbar() {
        final LinearLayout terminalToolbarContainer = getTerminalToolbarContainer();
        if (terminalToolbarContainer == null) {
            return;
        }

        final boolean showNow = mPreferences.toogleShowTerminalToolbar();
        Logger.showToast(this, showNow ? getString(R.string.msg_terminal_panel_enabling) : getString(R.string.msg_terminal_panel_disabling), true);

        // The policy decides the container and its child together, so a stale extra-keys panel
        // cannot come back when the toolbar is enabled while the keyboard is down.
        applyExtraKeysToKeyboardVisibility();
    }

    /**
     * Save the current text input field content into the per-session map,
     * keyed by the current TerminalSession.mHandle.
     *
     * The field is the live buffer of the session bound to it (mTiBoundSession ==
     * current session at every moment it holds user-editable state), so saving it is
     * always correct and unconditional: text AND caret, no visibility heuristics, no
     * empty-over-store guards. Ownership transfer on a switch happens BEFORE the
     * session pointer moves (see the callers), so this never saves into the wrong
     * session, and never saves another session's leftover text into a hidden session.
     */
    public void saveTextInputForCurrentSession() {
        final TerminalSession session = getCurrentSession();
        if (session == null) {
            return;
        }
        final EditText textInputView = getTerminalToolbarTextInput();
        if (textInputView == null) {
            return;
        }
        if (mTiBoundSession != session) {
            return;
        }   // field shows another session — not ours to save

        // The EditText keeps its selection even after losing focus, so getSelectionStart()
        // is valid regardless of focus — always record it, otherwise the caret jumps to
        // the end on re-open.
        final int caret = textInputView.getSelectionStart();

        // The save is unconditional, but the COPY is not: onPause + onStop both snapshot the
        // field, and getText().toString() duplicates the whole buffer (up to 32 K chars).
        // When the field still holds exactly what we already stored for this session, only the
        // caret can have moved — compare in place (TextUtils.equals walks charAt, no allocation)
        // and skip the allocation. Worst case it degrades to the old unconditional save.
        final CharSequence live = textInputView.getText();
        if (session == mLastSavedInputSession && TextUtils.equals(mLastSavedInputText, live)) {
            // The store is shared with the other window (the bubble is a second instance of this
            // activity), so "unchanged since my last sync" does not imply "still current". If the
            // other window has replaced the text since, our field is a stale view of a session we
            // share: writing it back would silently revert the draft the user typed over there.
            // The caret belongs to that same stale text, so it goes only with it.
            // Empty is compared as "" on both sides because saveInput() normalises an empty
            // buffer to null, and the field renders a missing entry as "".
            final String stored = mTextInputState.getInputText(session.mHandle);
            if (TextUtils.equals(stored == null ? "" : stored, mLastSavedInputText)) {
                mTextInputState.setCaret(session.mHandle, caret);
            }
            return;
        }

        final String text = live.toString();
        mTextInputState.saveInput(session.mHandle, text);
        mTextInputState.setCaret(session.mHandle, caret);
        mLastSavedInputText = text;
        mLastSavedInputSession = session;
    }

    /**
     * Bind the shared text input field to the given session: make the field the live
     * buffer of that session. Called on every ownership transfer (tab switch, panel
     * show, session close) — visible panel or not, so the field NEVER carries another
     * session's text across a switch (the root cause of both the wiped-text and the
     * resurrected-text bugs). Loads the session's text from the store, muting the
     * autocomplete controller while doing so; converges (no-op setText) when the field
     * already shows the target text.
     */
    public void restoreTextInputForSession(@Nullable TerminalSession session) {
        final EditText textInputView = getTerminalToolbarTextInput();
        if (textInputView == null) {
            return;
        }
        mTiBoundSession = session;
        String text = session == null ? "" : mTextInputState.getInputText(session.mHandle);
        String target = text != null ? text : "";
        // Record what this window is now showing, so saveTextInputForCurrentSession() can tell
        // "I did not change anything" from "I changed it": the store is shared with the other
        // window, and an unsynchronised window would otherwise push its stale copy back over
        // whatever was typed there in the meantime.
        if (session != null) {
            mLastSavedInputSession = session;
            mLastSavedInputText = target;
        }
        if (target.contentEquals(textInputView.getText())) {
            return;
        }   // already converged
        mAutoCompleteCtrl.setRestoringInput(true);
        try {
            textInputView.setText(target);
            // Restore the caret position saved for this session, if any. getCaret() returns
            // -1 when nothing was recorded, so only valid positions (>= 0) are applied.
            int caret = session == null ? -1 : mTextInputState.getCaret(session.mHandle);
            if (caret >= 0) {
                textInputView.setSelection(Math.min(caret, textInputView.length()));
            }
        } finally {
            mAutoCompleteCtrl.setRestoringInput(false);
        }
    }

    /**
     * Remove the saved text input content for a session (e.g. when the session is closed),
     * so the per-session map does not grow with stale entries. Also unbinds the shared
     * field first if it is currently showing THIS session, so a late write-through from
     * the watcher cannot resurrect the cleared record.
     */
    public void clearTextInputForSession(@NonNull TerminalSession session) {
        if (mTiBoundSession == session) {
            restoreTextInputForSession(null);
        }
        mTextInputState.clear(session);
        if (mLastSavedInputSession == session) {
            mLastSavedInputText = null;
            mLastSavedInputSession = null;
        }
    }

    /**
     * Record, for the current session, whether focus (input) is on the text
     * input panel (focusOnInput=true) or on the terminal view (false).
     */
    public void setFocusOnInputForCurrentSession(boolean focusOnInput) {
        mTextInputState.setFocusOnInput(getCurrentSession(), focusOnInput);
    }

    /**
     * Get whether, for the given session, focus was last on the text input
     * panel (true) or on the terminal view (false). Defaults to false
     * (terminal) for unknown sessions.
     */
    public boolean isFocusOnInputForSession(@Nullable TerminalSession session) {
        return mTextInputState.isFocusOnInput(session);
    }

    /**
     * Move the session tabs panel (session_tabs_container) to the top or bottom of the
     * screen. The bottom/landscape-top mode is decided from the current orientation.
     * The terminal toolbar (extra keys + text input) always stays at the bottom;
     * only the tab strip moves. The ViewPager2 fills whatever space remains between them.
     */
    public void applyTabPanelPosition() {
        applyTabPanelPosition(null);
    }

    /**
     * @param changedConfig the configuration being applied on a rotation, or {@code null} to use
     *                      the last dispatched orientation (see {@link #isLandscape(Configuration)}).
     */
    public void applyTabPanelPosition(@Nullable Configuration changedConfig) {
        final boolean atBottom = isTabPanelAtBottom(changedConfig);
        final boolean overTerminal = isTabPanelOverTerminal(changedConfig);
        LinearLayout tabsContainer = findViewById(R.id.session_tabs_container);
        androidx.viewpager2.widget.ViewPager2 pager = findViewById(R.id.terminal_view_pager);
        if (tabsContainer == null || pager == null) {
            return;
        }

        // The controller decides the strip's alpha and the floating controls' lift; switch it
        // first so the anchor pass below sees the arrangement that is actually being applied.
        if (mTabPanelOverlayController != null)
        {
            mTabPanelOverlayController.setEnabled(overTerminal);
        }
        // The over-terminal strip relies on a pager drag to reveal it. Toggling the setting (or
        // rotating into/out of the landscape-only mode) must therefore re-evaluate pager input
        // for the single-session case where the placeholder may be disabled.
        if (mSessionPagerManager != null) {
            mSessionPagerManager.refreshPagerUserInputEnabled();
        }

        RelativeLayout.LayoutParams tabsLp = (RelativeLayout.LayoutParams) tabsContainer.getLayoutParams();
        RelativeLayout.LayoutParams pagerLp = (RelativeLayout.LayoutParams) pager.getLayoutParams();

        // Reset rules that change with position. The pager's BOTTOM edge is not touched here —
        // it belongs to whichever panel currently forms the bottom strip, and is re-decided by
        // applyBottomStripAnchors() below.
        tabsLp.removeRule(RelativeLayout.ALIGN_PARENT_TOP);
        tabsLp.removeRule(RelativeLayout.ABOVE);
        pagerLp.removeRule(RelativeLayout.BELOW);

        if (atBottom) {
            // Tabs right above the bottom strip; ViewPager fills above the tabs.
            // Keep the gap below the strip (screen edge), drop the one above it
            // so the terminal touches the tabs.
            // An over-terminal strip takes no vertical space, so the pager keeps running to
            // the bottom strip and the tabs are simply painted over it.
            if (!overTerminal)
            {
                pagerLp.addRule(RelativeLayout.ABOVE, R.id.session_tabs_container);
            }
            tabsContainer.setPadding(tabsContainer.getPaddingLeft(), 0,
                    tabsContainer.getPaddingRight(), dpToPx(2));
        } else {
            // Tabs at top; ViewPager fills between tabs and the bottom strip.
            // Keep the gap above the strip (status bar), drop the one below it
            // so the terminal touches the tabs.
            tabsLp.addRule(RelativeLayout.ALIGN_PARENT_TOP);
            if (!overTerminal)
            {
                pagerLp.addRule(RelativeLayout.BELOW, R.id.session_tabs_container);
            }
            tabsContainer.setPadding(tabsContainer.getPaddingLeft(), dpToPx(2),
                    tabsContainer.getPaddingRight(), 0);
        }

        tabsContainer.setLayoutParams(tabsLp);
        pager.setLayoutParams(pagerLp);

        // Keep the directory-history popup's inverted flag in sync with the
        // (possibly changed) tab panel position, so a swipe on the new-tab
        // button behaves correctly after the setting is toggled via broadcast.
        if (mDirectoryHistoryPopupCtrl != null) {
            mDirectoryHistoryPopupCtrl.setInverted(!atBottom);
        }

        // The pager's bottom edge, the tabs' bottom edge and both the input panel and the button
        // that opens it all hang off this. Reuse the modes computed above instead of reading the
        // preferences and orientation a second time in the same layout pass.
        applyBottomStripAnchors(atBottom, overTerminal);

        // When the tab panel sits at the bottom it rests directly above the toolbar,
        // so the extra keys panel must keep its top margin to not touch the tabs.
        // When the tab panel is at the top the panel is flush at the screen bottom.
        ExtraKeysView extraKeysView = getExtraKeysView();
        if (extraKeysView != null) {
            extraKeysView.setTopMarginEnabled(atBottom);
        }
    }

    /**
     * Re-apply the tab strip layout after the over-terminal preference changed. The layout pass
     * is followed by a colour pass because overlay mode gives the tabs the floating controls'
     * fill, stroke and shadow.
     */
    public void applyTabPanelOverTerminalSetting() {
        applyTabPanelPosition();
        if (mTermuxTerminalSessionActivityClient != null)
        {
            mTermuxTerminalSessionActivityClient.applyPanelColorsForCurrentScheme();
        }
    }

    /**
     * Whether the input panel floats over the terminal — a strip of its own drawn on top of the
     * terminal's bottom rows, above the extra-keys panel — or takes the extra keys' place in their
     * strip, with the terminal resized to make room for it.
     */
    public boolean isTextInputPanelOverTerminal() {
        return getPreferences().isTextInputOverTerminalEnabled();
    }

    /**
     * The view the bottom strip of the window is currently made of: the extra-keys panel, or the
     * input panel while it has taken the extra keys' place and therefore <em>is</em> the strip.
     *
     * <p>Whichever it is, the terminal — and the tab strip when it is at the bottom — has to stop
     * at it.
     */
    @Nullable
    private View bottomStripView() {
        final View panel = findViewById(R.id.terminal_toolbar_text_input_container);
        if (panel != null && panel.getVisibility() == View.VISIBLE && !isTextInputPanelOverTerminal())
        {
            return panel;
        }
        return findViewById(R.id.terminal_toolbar_container);
    }

    /**
     * Re-anchor everything that hangs off the bottom strip: the terminal pager's bottom edge, the
     * tab strip's when the tabs are at the bottom, and the input panel together with the button
     * that opens it.
     *
     * <p>Every change to the panel's visibility or placement comes here, so a rule can never be
     * left behind that contradicts the panel actually on screen.
     */
    private void applyBottomStripAnchors() {
        applyBottomStripAnchors(null);
    }

    private void applyBottomStripAnchors(@Nullable Configuration changedConfig) {
        applyBottomStripAnchors(
            isTabPanelAtBottom(changedConfig), isTabPanelOverTerminal(changedConfig));
    }

    private void applyBottomStripAnchors(boolean tabsAtBottom, boolean overTerminal) {
        final ViewGroup tabsContainer = findViewById(R.id.session_tabs_container);
        final androidx.viewpager2.widget.ViewPager2 pager = findViewById(R.id.terminal_view_pager);
        final View panel = findViewById(R.id.terminal_toolbar_text_input_container);
        final View strip = bottomStripView();
        if (tabsContainer == null || pager == null || panel == null || strip == null) {
            return;
        }
        final int stripId = strip.getId();
        final boolean panelVisible = panel.getVisibility() == View.VISIBLE;

        // The terminal fills what is left above the bottom strip — EXCEPT when the tab strip is at
        // the bottom, where the tabs are the lowest full-width strip and the terminal has to stop
        // at them. An over-terminal strip takes no space: the terminal reaches the strip underneath
        // and the tabs are painted over it.
        final int[] bottomAnchors = BottomStripAnchors.pagerAndTabs(
            tabsAtBottom, overTerminal, R.id.session_tabs_container, stripId);

        RelativeLayout.LayoutParams pagerLp = (RelativeLayout.LayoutParams) pager.getLayoutParams();
        if (setAboveRule(pagerLp, bottomAnchors[0])) {
            pager.setLayoutParams(pagerLp);
        }

        RelativeLayout.LayoutParams tabsLp = (RelativeLayout.LayoutParams) tabsContainer.getLayoutParams();
        if (bottomAnchors[1] != BottomStripAnchors.NO_BOTTOM_EDGE
                && setAboveRule(tabsLp, bottomAnchors[1])) {
            tabsContainer.setLayoutParams(tabsLp);
        }

        // The panel floats above the tabs when they are at the bottom; otherwise it sits above the
        // toolbar, which it replaces when it takes the extra keys' place. An over-terminal strip is
        // not a layout anchor: the panel keeps its normal place and is lifted by translation while
        // the strip is visible.
        final int panelAnchorId = (overTerminal || !isTextInputPanelOverTerminal() || !tabsAtBottom)
                ? R.id.terminal_toolbar_container : R.id.session_tabs_container;
        final ViewGroup root = (ViewGroup) tabsContainer.getParent();
        anchorAboveStrip(root, R.id.terminal_toolbar_text_input_container, panelAnchorId);

        // Float above the topmost bottom strip: the tabs, unless the panel floats above them;
        // otherwise the panel when open or the toolbar when closed. In over-terminal mode the
        // tabs are never an anchor — the controls rise over them instead.
        final int floatingAnchorId = resolveFloatingAnchorId(overTerminal, panelVisible,
                tabsAtBottom, panel.getId());
        anchorAboveStrip(root, R.id.toggle_text_input_button, floatingAnchorId);
        anchorAboveStrip(root, R.id.input_panel_actions, floatingAnchorId);

        if (mTabPanelOverlayController != null) {
            mTabPanelOverlayController.refreshLift();
        }
    }

    private int resolveFloatingAnchorId(boolean overTerminal, boolean panelVisible,
                                        boolean tabsAtBottom, int panelId) {
        if (overTerminal) {
            return panelVisible ? panelId : R.id.terminal_toolbar_container;
        }
        if (!panelVisible) {
            return tabsAtBottom ? R.id.session_tabs_container : R.id.terminal_toolbar_container;
        }
        if (tabsAtBottom && !isTextInputPanelOverTerminal()) {
            return R.id.session_tabs_container;
        }
        return panelId;
    }

    /**
     * Make the view sit directly above {@code anchorId} in {@code root}, or on the window's bottom
     * edge when that anchor is not on screen — nothing is left below it then, and an unresolved
     * anchor would leave it floating wherever RelativeLayout happens to put it.
     */
    private static void anchorAboveStrip(@Nullable ViewGroup root, int viewId, int anchorId) {
        if (root == null) {
            return;
        }
        final View view = root.findViewById(viewId);
        final View anchor = root.findViewById(anchorId);
        if (view == null || anchor == null) {
            return;
        }

        final RelativeLayout.LayoutParams lp = (RelativeLayout.LayoutParams) view.getLayoutParams();
        final boolean anchorVisible = anchor.getVisibility() == View.VISIBLE;
        final int wantedAbove = anchorVisible ? anchorId : 0;
        final int wantedBottom = anchorVisible ? 0 : RelativeLayout.TRUE;
        if (lp.getRule(RelativeLayout.ABOVE) == wantedAbove
                && lp.getRule(RelativeLayout.ALIGN_PARENT_BOTTOM) == wantedBottom) {
            return;
        }
        lp.removeRule(RelativeLayout.ABOVE);
        lp.removeRule(RelativeLayout.ALIGN_PARENT_BOTTOM);
        if (anchorVisible) {
            lp.addRule(RelativeLayout.ABOVE, anchorId);
        } else {
            lp.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM);
        }
        view.setLayoutParams(lp);
    }

    /**
     * Point {@code lp}'s ABOVE rule at {@code anchorId} only when it differs from the current rule.
     *
     * <p>Mutating a layout-param rule in place still makes {@code setLayoutParams()} request a new
     * layout pass, and this runs from every panel visibility apply — i.e. on the settle frame of
     * every tab switch. Skipping the unchanged write keeps an idempotent switch out of layout.
     */
    private static boolean setAboveRule(@NonNull RelativeLayout.LayoutParams lp, int anchorId) {
        if (anchorId == BottomStripAnchors.NO_BOTTOM_EDGE) {
            if (lp.getRule(RelativeLayout.ABOVE) == 0) {
                return false;
            }
            lp.removeRule(RelativeLayout.ABOVE);
            return true;
        }
        if (lp.getRule(RelativeLayout.ABOVE) == anchorId) {
            return false;
        }
        lp.removeRule(RelativeLayout.ABOVE);
        lp.addRule(RelativeLayout.ABOVE, anchorId);
        return true;
    }

    /** Whether the session tabs panel is configured to sit at the bottom of the screen. */
    public boolean isTabPanelAtBottom() {
        return isTabPanelAtBottom(null);
    }

    /**
     * @param changedConfig the configuration being applied on a rotation, or {@code null} to use
     *                      the last dispatched orientation (see {@link #isLandscape(Configuration)}).
     */
    public boolean isTabPanelAtBottom(@Nullable Configuration changedConfig) {
        final String position = getTabPanelPosition();
        if (TermuxAppConstants.Preferences.TAB_PANEL_POSITION_BOTTOM_LANDSCAPE_TOP.equals(position))
        {
            return !isLandscape(changedConfig);
        }
        return "bottom".equals(position);
    }

    /** Whether the session tabs panel floats over the terminal in the current window shape. */
    public boolean isTabPanelOverTerminal() {
        return isTabPanelOverTerminal(null);
    }

    /**
     * @param changedConfig the configuration being applied on a rotation, or {@code null} to use
     *                      the last dispatched orientation (see {@link #isLandscape(Configuration)}).
     */
    public boolean isTabPanelOverTerminal(@Nullable Configuration changedConfig) {
        final String mode = TabPanelOverTerminalMode.read(termuxPrefs());
        return TabPanelOverTerminalMode.isEnabled(mode, isLandscape(changedConfig));
    }

    /** Re-read and live-apply the "scroll strip drives pager" preference. */
    public void applyTabStripScrollsPagerSetting() {
        if (mTermuxSessionTabsController != null) {
            mTermuxSessionTabsController.applyTabStripPagerCouplingSetting();
        }
    }

    /**
     * Re-apply the tab height mode (single-line, two-line, or two-line in portrait and
     * single-line in landscape) to all existing tab views and to the add-tab button.
     * Called on startup, when the user changes the setting, and on configuration changes.
     */
    public void applyTabHeightMode() {
        applyTabHeightMode(null);
    }

    /**
     * @param changedConfig the configuration being applied on a rotation, or {@code null} to read
     *                      the activity's own configuration.
     */
    public void applyTabHeightMode(@Nullable Configuration changedConfig) {
        // A call without a dispatched configuration (startup, resume, settings) refreshes the
        // remembered shape from the window that is actually drawn. Resources can still describe
        // the previous orientation while a rotation is being applied, so they are only the
        // fallback on platforms without window metrics.
        if (changedConfig == null) {
            mLastWindowLandscape = measureWindowLandscape();
        }

        // Update all existing tab views via the tabs controller.
        if (mTermuxSessionTabsController != null)
        {
            mTermuxSessionTabsController.applyTabHeightMode(changedConfig);
        }

        // Also update the add-tab button height. The landscape-aware mode follows the window's
        // shape, so take that shape from the dispatched configuration when there is one.
        String mode = termuxPrefs()
                .getString(TermuxAppConstants.Preferences.TAB_HEIGHT_MODE,
                        TermuxAppConstants.Preferences.TAB_HEIGHT_MODE_SINGLE);
        boolean singleLine = TabStripMetrics.isSingleLineMode(
                isWindowLandscape(changedConfig), mode);
        int buttonSizeDp = singleLine ? 24 : 36;
        float density = getResources().getDisplayMetrics().density;
        int buttonSizePx = Math.round(buttonSizeDp * density);

        View addTabBtn = findViewById(R.id.new_session_tab_button);
        if (addTabBtn != null) {
            ViewGroup.LayoutParams lp = addTabBtn.getLayoutParams();
            lp.width = buttonSizePx;
            lp.height = buttonSizePx;
            addTabBtn.setLayoutParams(lp);
        }
    }

    /**
     * Re-check the tab-height mode once the configuration dispatch has settled.
     *
     * <p>Runs before the next draw after a configuration change or a resume, and after every
     * root layout. It corrects a first rotation whose dispatched Configuration still carried the
     * previous screen dimensions: by then the window metrics describe the new window (or the
     * bubble has been laid out). Idempotent: when the remembered shape already matches, nothing
     * is applied.</p>
     */
    private void scheduleTabHeightWindowShapeCheck() {
        final View root = mTermuxActivityRootView;
        if (root == null) {
            return;
        }
        androidx.core.view.OneShotPreDrawListener.add(root,
                this::reconcileTabHeightWithWindowShape);
    }

    private void reconcileTabHeightWithWindowShape() {
        if (isFinishing() || isDestroyed()) {
            return;
        }

        // The measured window is the ground truth. Resources can still describe the previous
        // orientation when this runs, which is exactly the case this reconciliation exists for;
        // trusting them here could overwrite a correct dispatched mode with the old one.
        final boolean landscape = measureWindowLandscape();
        if (landscape == mLastWindowLandscape) {
            return;
        }
        mLastWindowLandscape = landscape;

        final Configuration configuration =
                new Configuration(getResources().getConfiguration());
        configuration.orientation = landscape
                ? Configuration.ORIENTATION_LANDSCAPE
                : Configuration.ORIENTATION_PORTRAIT;
        // Pass the measured size along as well: the controller derives its mode from these
        // dimensions, and the resources' screenWidthDp/screenHeightDp may still be stale.
        final int[] windowSizePx = measureWindowSizePx();
        if (windowSizePx != null) {
            final float density = getResources().getDisplayMetrics().density;
            configuration.screenWidthDp =
                    Math.max(1, Math.round(windowSizePx[0] / density));
            configuration.screenHeightDp =
                    Math.max(1, Math.round(windowSizePx[1] / density));
        }
        applyTabHeightMode(configuration);
        if (mSessionOverviewController != null)
        {
            mSessionOverviewController.onWindowShapeCorrected(configuration);
        }
    }

    /**
     * Shape of the window the tabs are drawn in: {@code true} when it is wider than it is tall.
     *
     * <p>A bubble is measured from its decor, because an embedded activity's resources describe
     * the host display. Every other window uses {@link WindowManager#getCurrentWindowMetrics()}
     * on Android 11+, which reports the real window bounds and, unlike the root view, does not
     * shrink when the keyboard opens. Older platforms fall back to the configuration's screen
     * dimensions.</p>
     */
    private boolean measureWindowLandscape() {
        if (isBubbleWindow()) {
            final View decorView = getWindow() != null ? getWindow().getDecorView() : null;
            if (decorView != null && decorView.getWidth() > 0 && decorView.getHeight() > 0)
            {
                return decorView.getWidth() > decorView.getHeight();
            }
            return mLastWindowLandscape;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            final android.graphics.Rect bounds =
                    getWindowManager().getCurrentWindowMetrics().getBounds();
            if (bounds.width() > 0 && bounds.height() > 0)
            {
                return bounds.width() > bounds.height();
            }
        }
        return TabStripMetrics.isWindowLandscape(getResources().getConfiguration());
    }

    /**
     * Current window size in pixels, or {@code null} when the platform cannot report it yet.
     * The decor is used for a bubble because its resources describe the host display; Android
     * 11+ reports the real window bounds for every other window through the window manager.
     */
    @Nullable
    private int[] measureWindowSizePx() {
        if (isBubbleWindow()) {
            final View decorView = getWindow() != null ? getWindow().getDecorView() : null;
            if (decorView == null || decorView.getWidth() <= 0 || decorView.getHeight() <= 0)
            {
                return null;
            }
            return new int[]{decorView.getWidth(), decorView.getHeight()};
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            final android.graphics.Rect bounds =
                    getWindowManager().getCurrentWindowMetrics().getBounds();
            if (bounds.width() > 0 && bounds.height() > 0)
            {
                return new int[]{bounds.width(), bounds.height()};
            }
        }
        return null;
    }

    /**
     * Re-apply the terminal font size in force for the current orientation to every page the pager
     * keeps bound.
     *
     * <p>Called from {@link com.termux.app.terminal.TermuxActivityBroadcastManager} when a Display
     * font-size slider moves — the second entry point for the live size, next to the pinch gesture,
     * and the only one that happens while this activity is not the one in front. The overview
     * slider uses the same action; this method is a no-op for it because the terminal size itself
     * did not change. Everything ends up in
     * {@code TermuxTerminalSessionActivityClient.applyTerminalFontSizeToAllViews()}, so the
     * sliders and the pinch cannot drift apart.
     */
    public void applyTerminalFontSize() {
        if (mTermuxTerminalSessionActivityClient != null) {
            mTermuxTerminalSessionActivityClient.applyTerminalFontSizeToAllViews();
        }
    }

    /** The terminal font size in dp for the current window orientation. */
    public int getTerminalFontSizeDp() {
        return mPreferences.getEffectiveFontSize(isLandscape(null));
    }

    /**
     * The font size the session-overview previews should use, in dp. An explicit overview
     * override wins; otherwise this is the same effective size the live terminal uses.
     */
    public int getSessionOverviewFontSizeDp() {
        return mPreferences.getEffectiveOverviewFontSize(isLandscape(null));
    }

    /**
     * Rebuild the overview preview grid after the overview font size may have changed. The
     * controller ignores this when the overview is not open; the next open reads the preference
     * directly.
     */
    public void applySessionOverviewFontSize() {
        if (mSessionOverviewController != null)
        {
            mSessionOverviewController.onPreviewFontSizeChanged();
        }
    }

    /**
     * Change the size the pinch gesture and the font-size keyboard shortcuts act on: the landscape
     * override in landscape when one is configured, otherwise the base size.
     */
    public void changeTerminalFontSize(boolean increase) {
        if (mPreferences == null) {
            return;
        }
        mPreferences.changeFontSize(increase, isLandscape(null));
        applyTerminalFontSize();
    }

    private void setToggleTextInputButtonView() {
        final ImageButton toggleTextInputButton = findViewById(R.id.toggle_text_input_button);
        // Seed the hot-path handle used by the margin setters (see mFloatingButton).
        mFloatingButton = toggleTextInputButton;
        setInputPanelActionButtonsView();
        if (toggleTextInputButton == null) {
            return;
        }
        loadHistorySettings();
        attachTextInputToggleGesture(toggleTextInputButton);

        final boolean buttonEnabled = isTextInputToggleButtonEnabled();
        toggleTextInputButton.setVisibility(buttonEnabled ? View.VISIBLE : View.GONE);
        if (buttonEnabled) {
            updateToggleTextInputButtonIcon();
        }
        updateFloatingButtonMargin();
        // Apply the configured tab panel position (top/bottom, or bottom/top in landscape).
        applyTabPanelPosition();
        // Apply the configured tab height mode (single-line / two-line).
        applyTabHeightMode();
    }

    /**
     * Refresh the tab strip and overview when OSC 7501 records change.
     */
    public void onTerminalProgramStatusChanged(@NonNull TerminalSession session) {
        TermuxSessionTabsController tabs = getTermuxSessionTabsController();
        if (tabs != null) {
            // OSC 7501 overrides OSC 133 in the same leading slot, so a report can add, replace
            // or clear the tab indicator even when the shell status did not move.
            tabs.ops.refreshSessionStatus(session);
        }
        if (isSessionOverviewShowing()) {
            onSessionOverviewTitlesChanged();
        }
    }

    /** Load the persisted message and directory history once per activity. */
    private void loadHistorySettings() {
        final SharedPreferences prefs = termuxPrefs();
        mMessageHistoryCtrl.setMaxSize(prefs.getInt(TermuxAppConstants.Preferences.MESSAGE_HISTORY_MAX, TermuxAppConstants.History.MESSAGE_MAX_DEFAULT));
        mMessageHistoryCtrl.setPerDirectoryEnabled(prefs.getBoolean(TermuxAppConstants.Preferences.PER_DIRECTORY_MESSAGE_HISTORY, false));
        mMessageHistoryCtrl.setAbsorbPrefixes(prefs.getBoolean(TermuxAppConstants.Preferences.MESSAGE_HISTORY_ABSORB_PREFIXES, false));
        loadMessageHistory();
        // Apply history mode and retention changes without recreating the activity.
        prefs.registerOnSharedPreferenceChangeListener(mHistoryPrefListener);

        // Load the persisted recent-directories history once. The default working directory is
        // filtered out (and purged from anything persisted before this filter existed) — set the
        // exclusion BEFORE loading so it applies to the entries coming off disk.
        mDirectoryHistoryCtrl.setMaxSize(prefs.getInt(TermuxAppConstants.Preferences.DIRECTORY_HISTORY_MAX, TermuxAppConstants.History.DIRECTORY_MAX_DEFAULT));
        mDirectoryHistoryCtrl.setExcludedDirectory(mProperties.getDefaultWorkingDirectory());
        loadDirectoryHistory();
    }

    /**
     * A touch listener drives four gestures on the pencil button:
     * <ul>
     *   <li>a plain tap toggles the text input panel (old click behaviour);</li>
     *   <li>a swipe up (drag off the button) opens the message-history popup, which stays open
     *       while the finger is held; releasing over an item picks it, releasing elsewhere just
     *       dismisses;</li>
     *   <li>a swipe down pastes the clipboard;</li>
     *   <li>a swipe left opens the system document picker.</li>
     * </ul>
     * With the quick actions enabled the row owns paste and attach, so those two swipes stay
     * suppressed whether the panel is open or closed. The history swipe remains available while
     * the panel is closed and is suppressed while the row is on screen. With the row switched
     * off every swipe is available as the fallback.
     */
    private void attachTextInputToggleGesture(@NonNull ImageButton button) {
        final int touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
        final TextInputToggleGestureState state = new TextInputToggleGestureState();
        button.setOnTouchListener((v, event) -> handleTextInputToggleTouch(state, v, event,
                touchSlop));
    }

    private boolean handleTextInputToggleTouch(@NonNull TextInputToggleGestureState state,
                                               @NonNull View button,
                                               @NonNull MotionEvent event,
                                               int touchSlop) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                beginTextInputGesture(state, button, event);
                return true;
            case MotionEvent.ACTION_MOVE:
                return moveTextInputGesture(state, button, event, touchSlop);
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                return endTextInputGesture(state, button, event);
            default:
                return false;
        }
    }

    private void beginTextInputGesture(@NonNull TextInputToggleGestureState state,
                                       @NonNull View button, @NonNull MotionEvent event) {
        state.downX = event.getRawX();
        state.downY = event.getRawY();
        // Capture the panel state at gesture start — the EditText drops focus on ACTION_DOWN,
        // which may trigger an IME-hide and (via WindowInsetsListener) auto-close the panel
        // before ACTION_UP.
        state.panelOpenAtDown = isTextInputVisible();
        // A touchable history popup may be open from the quick actions; close it so this press
        // toggles the panel instead of selecting a row.
        if (state.panelOpenAtDown && mPopupCtrl.isHistoryPopupShowing()) {
            mPopupCtrl.dismissMessageHistoryPopup();
        }
        state.moved = false;
        state.swipeDownPending = false;
        state.swipeLeftPending = false;
        state.active = true;
        mButtonTouchInProgress = true;
        button.setPressed(true);
    }

    private boolean moveTextInputGesture(@NonNull TextInputToggleGestureState state,
                                         @NonNull View button, @NonNull MotionEvent event,
                                         int touchSlop) {
        if (!state.active) {
            return true;
        }
        final float dy = event.getRawY() - state.downY;
        final float dx = event.getRawX() - state.downX;
        if (Math.abs(dx) > touchSlop || Math.abs(dy) > touchSlop) {
            state.moved = true;
        }
        final boolean quickActionsEnabled = areInputPanelQuickActionsEnabled();
        if (InputPanelToggleGesturePolicy.handlesPasteAndAttachSwipes(quickActionsEnabled)) {
            handlePasteAndAttachSwipes(state, dx, dy, touchSlop);
        }
        if (InputPanelToggleGesturePolicy.handlesHistorySwipe(
                state.panelOpenAtDown, quickActionsEnabled)) {
            showHistorySwipeIfTriggered(state, button, dx, dy, touchSlop);
        }
        if (mPopupCtrl.isHistoryPopupShowing()) {
            // Keep the button visually active (filled with the stroke colour) while the finger
            // is still held, even though it has left the button.
            button.setPressed(true);
            mPopupCtrl.updateHistoryHighlight(event.getRawX(), event.getRawY());
        }
        return true;
    }

    /**
     * The row owns paste and attach as soon as the preference is on, even while the panel is
     * closed and the row itself is not on screen. Both fire immediately upon recognition, not
     * on release, and latch so a wiggle back mid-drag cannot fire again or fall back to a toggle.
     */
    private void handlePasteAndAttachSwipes(@NonNull TextInputToggleGestureState state,
                                            float dx, float dy, int touchSlop) {
        if (mPopupCtrl.isHistoryPopupShowing()) {
            return;
        }
        if (state.swipeDownPending || state.swipeLeftPending) {
            return;
        }
        if (dy > touchSlop && Math.abs(dy) > Math.abs(dx)) {
            state.swipeDownPending = true;
            pasteClipboardIntoTextInput();
            return;
        }
        // Swipe left past the touch slop opens the system document picker directly. The selected
        // paths are inserted into the input panel when the picker returns.
        if (dx < -touchSlop && Math.abs(dx) > Math.abs(dy)) {
            state.swipeLeftPending = true;
            launchAttachmentFilePicker();
        }
    }

    /** Open the history popup once the finger has dragged up past the touch slop. */
    private void showHistorySwipeIfTriggered(@NonNull TextInputToggleGestureState state,
                                             @NonNull View button, float dx, float dy,
                                             int touchSlop) {
        if (mPopupCtrl.isHistoryPopupShowing()) {
            return;
        }
        if (state.swipeDownPending || state.swipeLeftPending) {
            return;
        }
        if (dy < -touchSlop && Math.abs(dy) > Math.abs(dx)) {
            mPopupCtrl.showMessageHistoryPopup(button);
        }
    }

    private boolean endTextInputGesture(@NonNull TextInputToggleGestureState state,
                                        @NonNull View button, @NonNull MotionEvent event) {
        button.setPressed(false);
        if (mPopupCtrl.isHistoryPopupShowing()) {
            finishHistoryGesture(event.getActionMasked());
        } else {
            togglePanelOnPlainTap(state, event.getActionMasked());
        }
        state.active = false;
        state.moved = false;
        state.swipeDownPending = false;
        state.swipeLeftPending = false;
        mButtonTouchInProgress = false;
        return true;
    }

    private void finishHistoryGesture(int action) {
        final int selected = mPopupCtrl.getHistoryHighlightIndex();
        mPopupCtrl.dismissMessageHistoryPopup();
        if (action == MotionEvent.ACTION_UP) {
            mPopupCtrl.activateHistorySelection(selected);
        }
    }

    /**
     * A plain tap toggles the panel; a swipe that did nothing does not. The swipe-down paste and
     * the swipe-left picker already fired on recognition in ACTION_MOVE, so a release after
     * either must never fall back to a toggle.
     */
    private void togglePanelOnPlainTap(@NonNull TextInputToggleGestureState state, int action) {
        if (state.swipeDownPending || state.swipeLeftPending) {
            return;
        }
        if (!state.active || state.moved || action != MotionEvent.ACTION_UP) {
            return;
        }
        setTextInputVisible(!state.panelOpenAtDown);
    }

    /** Per-gesture state for the pencil button's tap/swipe recognizer. */
    private static final class TextInputToggleGestureState {
        float downX;
        float downY;
        boolean active;
        boolean moved;
        boolean panelOpenAtDown;
        /** Set once the finger swiped down past the touch slop; a release must not toggle. */
        boolean swipeDownPending;
        /** Set once the finger swiped left past the touch slop; a release must not toggle. */
        boolean swipeLeftPending;

        private TextInputToggleGestureState() {
        }
    }

    private void setInputPanelActionButtonsView() {
        mInputPanelActions = findViewById(R.id.input_panel_actions);
        if (mInputPanelActions == null) {
            return;
        }

        View historyButton = mInputPanelActions.findViewById(R.id.input_panel_history_button);
        if (historyButton != null) {
            // Tap opens the touchable popup; swipe up is handled below. The click listener stays
            // for accessibility (performClick).
            historyButton.setOnClickListener(v -> mPopupCtrl.showMessageHistoryPopup(v, true));
            setHistoryActionButtonGesture(historyButton);
        }

        View pasteButton = mInputPanelActions.findViewById(R.id.input_panel_paste_button);
        if (pasteButton != null) {
            pasteButton.setOnClickListener(v -> pasteClipboardIntoTextInput());
            keepPanelWhilePressingAction(pasteButton);
        }

        View attachButton = mInputPanelActions.findViewById(R.id.input_panel_attach_button);
        if (attachButton != null) {
            attachButton.setOnClickListener(v -> launchAttachmentFilePicker());
            attachButton.setOnLongClickListener(v -> {
                launchAttachmentDirectoryPicker();
                return true;
            });
            keepPanelWhilePressingAction(attachButton);
        }

        updatePasteActionButtonVisibility();
    }

    private void updatePasteActionButtonVisibility() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mMainHandler.post(this::updatePasteActionButtonVisibility);
            return;
        }
        if (mInputPanelActions == null) {
            mInputPanelActions = findViewById(R.id.input_panel_actions);
        }
        if (mInputPanelActions == null) {
            return;
        }
        final View pasteButton = mInputPanelActions.findViewById(R.id.input_panel_paste_button);
        if (pasteButton == null) {
            return;
        }
        final ClipboardManager clipboardManager = getClipboardManager();
        final boolean hasClip = clipboardManager != null && clipboardManager.hasPrimaryClip();
        final int wanted = hasClip ? View.VISIBLE : View.GONE;
        if (pasteButton.getVisibility() != wanted) {
            pasteButton.setVisibility(wanted);
        }
    }

    @Nullable
    private ClipboardManager getClipboardManager() {
        if (mClipboardManager == null) {
            mClipboardManager = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        }
        return mClipboardManager;
    }

    /** Follow clipboard changes while this window is in front so the paste action can appear. */
    private void registerClipboardListener() {
        if (mClipboardListenerRegistered) {
            return;
        }
        final ClipboardManager clipboardManager = getClipboardManager();
        if (clipboardManager == null) {
            return;
        }
        clipboardManager.addPrimaryClipChangedListener(mClipboardChangedListener);
        mClipboardListenerRegistered = true;
        updatePasteActionButtonVisibility();
    }

    private void unregisterClipboardListener() {
        if (!mClipboardListenerRegistered || mClipboardManager == null) {
            return;
        }
        mClipboardManager.removePrimaryClipChangedListener(mClipboardChangedListener);
        mClipboardListenerRegistered = false;
    }

    /**
     * Tap opens the touchable popup (a second tap picks a row); swipe up opens the pencil's
     * non-touchable popup and picks a row on release.
     */
    private void setHistoryActionButtonGesture(@NonNull View historyButton) {
        final int touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
        final HistoryGestureState state = new HistoryGestureState();
        historyButton.setOnTouchListener((v, event) -> handleHistoryGestureTouch(state, v, event,
                touchSlop));
    }

    private boolean handleHistoryGestureTouch(@NonNull HistoryGestureState state,
                                              @NonNull View historyButton,
                                              @NonNull MotionEvent event, int touchSlop) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                beginHistoryGesture(state, historyButton, event);
                return true;
            case MotionEvent.ACTION_MOVE:
                moveHistoryGesture(state, historyButton, event, touchSlop);
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                endHistoryGesture(state, historyButton, event);
                return true;
            default:
                return false;
        }
    }

    private void beginHistoryGesture(@NonNull HistoryGestureState state,
                                     @NonNull View historyButton, @NonNull MotionEvent event) {
        state.downX = event.getRawX();
        state.downY = event.getRawY();
        state.active = true;
        state.moved = false;
        // While the popup is open, a press only closes it; the release must not reopen it.
        state.closePopupOnly = mPopupCtrl.isHistoryPopupShowing();
        mPopupCtrl.dismissMessageHistoryPopup();
        mButtonTouchInProgress = true;
        historyButton.setPressed(true);
    }

    private void moveHistoryGesture(@NonNull HistoryGestureState state,
                                    @NonNull View historyButton, @NonNull MotionEvent event,
                                    int touchSlop) {
        if (!state.active) {
            return;
        }
        if (state.closePopupOnly) {
            historyButton.setPressed(true);
            return;
        }
        if (followHistoryPopup(historyButton, event)) {
            return;
        }
        final float dx = event.getRawX() - state.downX;
        final float dy = event.getRawY() - state.downY;
        if (Math.abs(dx) > touchSlop || Math.abs(dy) > touchSlop) {
            state.moved = true;
        }
        openHistoryPopupOnSwipeUp(historyButton, event, dx, dy, touchSlop);
    }

    /** Let the popup follow the finger, as with the pencil's swipe-up selection. */
    private boolean followHistoryPopup(@NonNull View historyButton, @NonNull MotionEvent event) {
        if (!mPopupCtrl.isHistoryPopupShowing()) {
            return false;
        }
        historyButton.setPressed(true);
        mPopupCtrl.updateHistoryHighlight(event.getRawX(), event.getRawY());
        return true;
    }

    private void openHistoryPopupOnSwipeUp(@NonNull View historyButton,
                                           @NonNull MotionEvent event, float dx, float dy,
                                           int touchSlop) {
        if (dy >= -touchSlop || Math.abs(dy) <= Math.abs(dx)) {
            return;
        }
        mPopupCtrl.showMessageHistoryPopup(historyButton);
        // The finger is already at the popup's lower edge; highlight its row
        // without waiting for another move event.
        mPopupCtrl.updateHistoryHighlight(event.getRawX(), event.getRawY());
        historyButton.setPressed(true);
    }

    private boolean endHistoryGesture(@NonNull HistoryGestureState state,
                                      @NonNull View historyButton, @NonNull MotionEvent event) {
        historyButton.setPressed(false);
        if (mPopupCtrl.isHistoryPopupShowing()) {
            finishHistoryGesture(event.getActionMasked());
        } else if (isHistoryPlainTap(state, event.getActionMasked())) {
            // A press without a swipe is a tap; performClick keeps accessibility and feedback.
            historyButton.performClick();
        }
        state.active = false;
        state.moved = false;
        state.closePopupOnly = false;
        historyButton.post(() -> mButtonTouchInProgress = false);
        return true;
    }

    private static boolean isHistoryPlainTap(@NonNull HistoryGestureState state, int action) {
        return !state.closePopupOnly && state.active && !state.moved
                && action == MotionEvent.ACTION_UP;
    }

    /** Per-gesture state for the history button's tap/swipe recognizer. */
    private static final class HistoryGestureState {
        float downX;
        float downY;
        boolean active;
        boolean moved;
        /** The press only closed an open popup; the release must not reopen it. */
        boolean closePopupOnly;

        private HistoryGestureState() {
        }
    }

    /**
     * Keep the panel from auto-dismissing if the EditText loses focus on press, before the
     * button's click is delivered. Returns false so the normal click still fires.
     */
    private void keepPanelWhilePressingAction(@NonNull View button) {
        button.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    mButtonTouchInProgress = true;
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    v.post(() -> mButtonTouchInProgress = false);
                    break;
                default: break;
            }
            return false;
        });
    }

    /** Open the system file picker; directories have their own system picker (attach long-press). */
    private void launchAttachmentFilePicker() {
        try {
            startActivityForResult(AttachmentPicker.createFilesIntent(),
                AttachmentPicker.REQUEST_PICK_FILES);
        } catch (ActivityNotFoundException e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "No system document picker available", e);
            ToastUtils.showToast(this, getString(R.string.attachment_picker_error), true);
        }
    }

    private void launchAttachmentDirectoryPicker() {
        try {
            startActivityForResult(AttachmentPicker.createDirectoryIntent(),
                AttachmentPicker.REQUEST_PICK_DIRECTORY);
        } catch (ActivityNotFoundException e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "No system document-tree picker available", e);
            ToastUtils.showToast(this, getString(R.string.attachment_picker_error), true);
        }
    }

    /**
     * Resolve off the UI thread; provider lookups can block.
     */
    private void handleAttachmentPickerResult(@NonNull Intent data, boolean directory) {
        final Context appContext = getApplicationContext();
        new Thread(() -> {
            try {
                List<String> paths = AttachmentPicker.resolve(appContext, data, directory);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) {
                        return;
                    }
                    if (paths.isEmpty()) {
                        ToastUtils.showToast(TermuxActivity.this,
                            getString(R.string.attachment_picker_empty), true);
                        return;
                    }
                    insertPathsIntoTextInput(paths);
                });
            } catch (AttachmentPicker.FileNotLocalException e) {
                showAttachmentPickerError(R.string.attachment_picker_file_not_local, e);
            } catch (AttachmentPicker.DirectoryNotLocalException e) {
                showAttachmentPickerError(R.string.attachment_picker_directory_not_local, e);
            } catch (Exception e) {
                showAttachmentPickerError(R.string.attachment_picker_error, e);
            }
        }, "termux-attachment-picker").start();
    }

    private void showAttachmentPickerError(int messageResId, @NonNull Exception e) {
        Logger.logStackTraceWithMessage(LOG_TAG, "Attachment picker failed", e);
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            ToastUtils.showToast(this, getString(messageResId), true);
        });
    }

    /**
     * Insert the picked filesystem paths, each enclosed in double quotes and separated by single
     * spaces, into the text input field.
     */
    private void insertPathsIntoTextInput(@NonNull List<String> paths) {
        if (paths.isEmpty()) {
            return;
        }
        insertTextIntoTextInput(AttachmentPicker.joinPathsForInsertion(paths));
    }

    /**
     * Paste clipboard text into the text input field, replacing any active selection. The pasted
     * range stays selected. If the panel is hidden, it is shown first. An unset or textless
     * clipboard is a silent no-op, matching terminal paste.
     */
    private void pasteClipboardIntoTextInput() {
        String text = ShareUtils.getTextStringFromClipboardIfSet(this, true);
        if (text == null) {
            return;
        }
        insertTextIntoTextInput(text);
    }

    /**
     * Insert {@code text} into the text input field at the cursor, replacing any active selection.
     * Shows the panel first when it is hidden. The inserted range stays selected so it can be
     * replaced or formatted immediately. Shared by the clipboard paste and the attachment picker.
     */
    private void insertTextIntoTextInput(@NonNull String text) {
        final EditText editText = getTerminalToolbarTextInput();
        if (editText == null) {
            return;
        }

        if (!isTextInputVisible()) {
            setTextInputVisible(true);
        }

        Editable editable = editText.getText();
        int selStart = editText.getSelectionStart();
        int selEnd   = editText.getSelectionEnd();
        final int insertedStart;
        final int insertedEnd;
        if (editable != null) {
            if (selStart < 0) {
                selStart = editable.length();
            }
            if (selEnd   < 0) {
                selEnd   = selStart;
            }
            if (selStart > selEnd) {
                int tmp = selStart;
                selStart = selEnd;
                selEnd = tmp;
            }
            editable.replace(selStart, selEnd, text);
            insertedStart = selStart;
            insertedEnd = selStart + text.length();
        } else {
            editText.setText(text);
            insertedStart = 0;
            insertedEnd = text.length();
        }

        setFocusOnInputForCurrentSession(true);
        editText.requestFocus();
        editText.setSelection(insertedStart, insertedEnd);
        saveTextInputForCurrentSession();
    }

    /**
     * Put the toggle button in the state the panel's visibility calls for: gone while the panel
     * is open, back and showing the open glyph once it is closed.
     */
    private static final int TOGGLE_ICON_SHOW = 1;
    private static final int TOGGLE_ICON_HIDE = 2;
    /** Last glyph written to the toggle button, or 0 before the first apply. */
    private int mToggleTextInputIconState;
    /** The content description is a constant string; written once on first apply. */
    private boolean mToggleTextInputDescriptionSet;

    public void updateToggleTextInputButtonIcon() {
        final boolean overviewShowing = isSessionOverviewShowing();
        // A session switch can happen while the overview is open (for example when its active
        // card is closed). That switch may re-apply a visible panel state; the panel must not
        // punch through the opaque overview, so keep it hidden without changing its stored
        // state. Hiding it here also lets the quick actions below see the real container.
        if (overviewShowing && isTextInputPanelOnScreen()) {
            setTextInputPanelVisible(false);
        }
        updateInputPanelActionButtonsVisibility();
        ImageButton toggleTextInputButton = findViewById(R.id.toggle_text_input_button);
        if (toggleTextInputButton == null) {
            return;
        }
        final boolean isVisible = isTextInputVisible();
        // Floating over the terminal the panel rests exactly where this button is, at its size, so
        // a visible button would sit on top of the panel and reopen what is already open. In the
        // extra keys' place the panel is elsewhere and the button keeps toggling as it always did.
        final boolean panelOwnsTheButtonSpot = isVisible && isTextInputPanelOverTerminal();
        // The overview owns the whole content area. Its floating controls must not punch through
        // the opaque scrim through their elevation, so the pencil is gone while it is showing.
        // The opening morph is the exception: before it starts, the real pencil must stay on
        // screen until the add button has its final layout and can take it over without a blank
        // frame. Once the animator runs, the ghost owns the glyph and the real button stays gone.
        final boolean morphOwnsPencil = overviewShowing
                && isAddButtonMorphHoldingPencil();
        // The closing flight is the mirror image: the add button itself is still visible and is
        // travelling back, so the real toggle must keep its layout but not paint underneath it.
        final boolean returnMorphOwnsToggle = isAddButtonReturnMorphActive();
        toggleTextInputButton.setVisibility(toggleTextInputVisibility(overviewShowing,
                panelOwnsTheButtonSpot, morphOwnsPencil, returnMorphOwnsToggle));
        if (!returnMorphOwnsToggle) {
            // setImageResource() rebuilds the drawable and invalidates the button; this runs on
            // every tab switch although the panel state (and thus the glyph) is usually unchanged.
            final int wantedIcon = isVisible ? TOGGLE_ICON_HIDE : TOGGLE_ICON_SHOW;
            if (mToggleTextInputIconState != wantedIcon) {
                mToggleTextInputIconState = wantedIcon;
                toggleTextInputButton.setImageResource(isVisible
                        ? R.drawable.ic_keyboard_hide
                        : R.drawable.ic_keyboard_show);
            }
            if (!mToggleTextInputDescriptionSet) {
                mToggleTextInputDescriptionSet = true;
                toggleTextInputButton.setContentDescription(
                        getString(R.string.action_toggle_text_input));
            }
        }
        // Over the terminal the pencil is gone; drop its reserved slot so the row ends where the
        // pencil would have.
        updateInputPanelActionsEndMargin(toggleTextInputButton);
    }

    private int toggleTextInputVisibility(boolean overviewShowing, boolean panelOwnsTheButtonSpot,
                                          boolean morphOwnsPencil, boolean returnMorphOwnsToggle) {
        if (returnMorphOwnsToggle) {
            return View.INVISIBLE;
        }
        if (morphOwnsPencil) {
            return View.VISIBLE;
        }
        return overviewShowing || panelOwnsTheButtonSpot || !isTextInputToggleButtonEnabled()
                ? View.GONE : View.VISIBLE;
    }

    private boolean isAddButtonMorphHoldingPencil() {
        return mSessionOverviewController != null
                && mSessionOverviewController.isAddButtonMorphHoldingPencil();
    }

    private boolean isAddButtonReturnMorphActive() {
        return mSessionOverviewController != null
                && mSessionOverviewController.isAddButtonReturnMorphActive();
    }

    /**
     * Fade the controls that float over the terminal out of the overview. They keep their normal
     * layout until the 50 ms fade ends, then the existing visibility rules run as before.
     */
    private void fadeOutOverviewFloatingControls(@Nullable Runnable onEnd) {
        final int generation = ++mOverviewFloatingControlsFadeGeneration;
        final View[] views = {
                findViewById(R.id.terminal_toolbar_text_input_container),
                mInputPanelActions != null
                        ? mInputPanelActions : findViewById(R.id.input_panel_actions),
                findViewById(R.id.toggle_text_input_button)
        };
        for (final View view : views) {
            if (view == null || view.getVisibility() != View.VISIBLE) {
                continue;
            }
            if (view.getId() == R.id.toggle_text_input_button
                    && isAddButtonMorphHoldingPencil()) {
                // The overview add-button morph owns the pencil. Keep its full opacity until
                // the overlay and the add button are laid out, then it is hidden in the same
                // frame that places the moving add button over it.
                view.animate().cancel();
                view.setAlpha(1f);
                continue;
            }
            view.animate().cancel();
            view.animate().alpha(0f)
                    .setDuration(TermuxAppConstants.Overview.FLOATING_CONTROLS_FADE_MS)
                    .withEndAction(() -> {
                        if (generation != mOverviewFloatingControlsFadeGeneration) {
                            return;
                        }
                        view.setVisibility(View.GONE);
                        view.setAlpha(1f);
                    })
                    .start();
        }
        if (onEnd != null) {
            mMainHandler.postDelayed(() -> {
                if (generation == mOverviewFloatingControlsFadeGeneration) {
                    onEnd.run();
                }
            }, TermuxAppConstants.Overview.FLOATING_CONTROLS_FADE_MS);
        }
    }

    /** Bring the floating controls back from zero alpha over 50 ms. */
    public void fadeInOverviewFloatingControls() {
        mOverviewFloatingControlsFadeGeneration++;
        final View[] views = {
                findViewById(R.id.terminal_toolbar_text_input_container),
                mInputPanelActions != null
                        ? mInputPanelActions : findViewById(R.id.input_panel_actions),
                findViewById(R.id.toggle_text_input_button)
        };
        for (View view : views) {
            if (view == null || view.getVisibility() != View.VISIBLE) {
                continue;
            }
            view.animate().cancel();
            view.setAlpha(0f);
            view.animate().alpha(1f)
                    .setDuration(TermuxAppConstants.Overview.FLOATING_CONTROLS_FADE_MS)
                    .withEndAction(() -> view.setAlpha(1f))
                    .start();
        }
    }

    /** Fade for the floating controls that sit over the terminal when the overview opens/closes. */
    /** Invalidates end actions from an overview fade that a newer fade has superseded. */
    private int mOverviewFloatingControlsFadeGeneration;

    /** Gap between the quick-action row and the pencil when both are visible. */
    private static final int INPUT_PANEL_ACTIONS_TOGGLE_GAP_DP = 6;

    /**
     * Keep the row's right edge beside the pencil when it is visible, and in its place when it
     * is hidden. The horizontal position is carried by the shared translation (see
     * {@link #applyFloatingButtonMarginEnd}), so only the layout margin changes here.
     */
    private void updateInputPanelActionsEndMargin(@NonNull ImageButton toggleButton) {
        if (mInputPanelActions == null) {
            mInputPanelActions = findViewById(R.id.input_panel_actions);
        }
        if (mInputPanelActions == null) {
            return;
        }
        final ViewGroup.LayoutParams rawParams = mInputPanelActions.getLayoutParams();
        if (!(rawParams instanceof RelativeLayout.LayoutParams)) {
            return;
        }
        final RelativeLayout.LayoutParams params = (RelativeLayout.LayoutParams) rawParams;

        final int toggleMarginEnd = getFloatingButtonLayoutMarginEnd(toggleButton);
        int wantedMarginEnd = toggleMarginEnd;
        // During the closing flight the toggle is INVISIBLE so the add button can own the
        // pixels, but it still occupies its slot. Keep the quick-action row clear of that slot
        // until the real pencil is shown again, otherwise the row jumps at hand-off.
        if (toggleButton.getVisibility() == View.VISIBLE
                || isAddButtonReturnMorphActive()) {
            wantedMarginEnd += toggleButton.getLayoutParams().width
                + dpToPx(INPUT_PANEL_ACTIONS_TOGGLE_GAP_DP);
        }
        if (params.getMarginEnd() != wantedMarginEnd) {
            params.setMarginEnd(wantedMarginEnd);
            mInputPanelActions.setLayoutParams(params);
        }
    }

    private void updateInputPanelActionButtonsVisibility() {
        if (mInputPanelActions == null) {
            mInputPanelActions = findViewById(R.id.input_panel_actions);
        }
        if (mInputPanelActions == null) {
            return;
        }
        final int wanted = !isSessionOverviewShowing()
                && isTextInputVisible() && isTextInputPanelOnScreen()
                && areInputPanelQuickActionsEnabled() ? View.VISIBLE : View.GONE;
        final int previous = mInputPanelActions.getVisibility();
        if (previous != wanted) {
            mInputPanelActions.setVisibility(wanted);
        }
        if (wanted == View.VISIBLE && previous != View.VISIBLE) {
            // Reflect a copy made while the panel was closed. When the row stays visible the
            // clipboard listener already keeps it current; querying ClipboardManager on every
            // tab switch is a binder round-trip on the settle frame.
            updatePasteActionButtonVisibility();
        }
    }

    public static boolean isNightModeActive() {
        final NightMode appNightMode = NightMode.getAppNightMode();
        if (appNightMode == NightMode.SYSTEM) {
            return ThemeUtils.isSystemNightModeEnabled();
        } else {
            return appNightMode == NightMode.TRUE;
        }
    }

    /**
     * Tri-state scrollbar presence of {@code view}: {@code TRUE} it shows a scrollbar,
     * {@code FALSE} it definitely does not, {@code null} it cannot be determined yet.
     * <p/>
     * {@code null} means "no terminal bound yet": either the activity has no terminal view at all
     * (before {@code onServiceConnected()} re-attaches the sessions), or the view exists but has
     * not been attached to its session's emulator. The latter is the normal state right after the
     * pager binds a page — RecyclerView binds before the page is measured, and {@code mEmulator}
     * is only assigned in {@code TerminalView.updateSize()} once the view has a non-zero size.
     * <p/>
     * Callers that WRITE the margin must treat {@code null} as unknown and leave the current
     * margin alone; only callers that merely READ it may collapse {@code null} to "no scrollbar"
     * (see {@link #hasScrollbar}).
     */
    @Nullable
    private static Boolean getScrollbarState(@Nullable TerminalView view) {
        if (view == null || view.mEmulator == null) {
            return null;
        }
        return view.mEmulator.getScreen().getActiveTranscriptRows() > 0;
    }

    /**
     * Whether the given terminal view currently shows a scrollbar (i.e. has scrollable
     * transcript content). Used both for the button's base margin and to decide whether
     * the terminal's own right inset must be added to the button margin.
     * <p/>
     * Note that an unknown scrollbar state (see {@link #getScrollbarState}) collapses to
     * {@code false} here, so the scroll path in {@code SessionPagerManager} interpolating between
     * a bound and a not-yet-bound page falls back to the plain margin — which is what it wants,
     * since it passes the other page's real view in that case.
     */
    public static boolean hasScrollbar(@Nullable TerminalView view) {
        return Boolean.TRUE.equals(getScrollbarState(view));
    }

    public static int computeFloatingButtonMarginEnd(TerminalView view, android.content.res.Resources resources) {
        return computeFloatingButtonMarginEnd(hasScrollbar(view), resources);
    }

    private static int computeFloatingButtonMarginEnd(boolean hasScrollbar,
                                                      android.content.res.Resources resources) {
        float density = resources.getDisplayMetrics().density;
        return hasScrollbar ? Math.max((int)(30 * density + 0.5f) - 2, 0) : (int)(6 * density + 0.5f);
    }

    /**
     * Recompute and apply the floating button's SETTLED-state right margin from the current
     * terminal view's scrollbar state.
     *
     * No-op while the pager is animating a page scroll. In that window
     * {@code SessionPagerManager.updateFloatingButtonMarginForScroll()} owns the margin and drives
     * it frame by frame, interpolating between the leaving and the entering page. Writing the
     * settled value here would yank the button to its final position and the very next scroll
     * frame would pull it back — the jitter that showed up as the button trembling on every chunk
     * of terminal output while swiping onto a session that prints continuously.
     * <p/>
     * Also a no-op while the scrollbar state is unknown ({@link #getScrollbarState} returns
     * {@code null}): writing the "no scrollbar" default in that window is what dropped the
     * button's scrollbar clearance after a theme change. On an activity recreate the new instance
     * calls this from {@code setToggleTextInputButtonView()} while no session is bound yet (and
     * again from {@code setTerminalView()} while the freshly bound page still has no emulator), so
     * the margin was forced to the 6dp no-scrollbar value. The terminal is idle after a theme
     * change, so no screen update ever arrived to correct it and the button stayed on top of the
     * scrollbar thumb. Keeping the existing margin instead is safe: the XML default already is the
     * scrollbar value, and {@link TermuxTerminalViewClient#onEmulatorSet(TerminalView)} recomputes the margin
     * as soon as the emulator is actually bound.
     */
    public void updateFloatingButtonMargin() {
        if (isPagerScrollInProgress()) {
            return;
        }
        if (getScrollbarState(mTerminalView) == null) {
            // No settled value to compute — but the scroll path may still have left a translation
            // behind, because this method is what runs on the scroll's IDLE state and a cancelled
            // swipe ends there without ever producing a scrollable page to settle onto. Dropping the
            // offset keeps the "keeping the existing margin instead is safe" contract above intact:
            // the margin is untouched, and the button is back on it.
            resetFloatingButtonTranslation();
            return;
        }
        setFloatingButtonMarginEnd(computeSettledFloatingButtonMarginEnd(mTerminalView));
        applyTextInputPanelScrollbarMargin();
    }

    /**
     * The marginEnd the input panel keeps while there is no terminal scrollbar to clear — the
     * plain 4dp its start margin uses. The scrollbar case is NOT decided here: the panel carries
     * the button's 28dp in the layout, so it is already clear of the scrollbar, and this is only
     * what hands that clearance back when there is nothing to clear.
     */
    private static final int TEXT_INPUT_PANEL_MARGIN_END_PLAIN_DP = 4;

    /**
     * Keep the input panel as clear of the terminal scrollbar as the button is, by handing back the
     * clearance the layout gives it whenever there is no scrollbar to need it.
     *
     * <p>Only the overlay can have a scrollbar anywhere near the panel: floating over the terminal it
     * is full width and its right end lies across the scrollbar. In the extra keys' place the
     * terminal is resized to stop above the panel and the scrollbar never reaches it.
     *
     * <p>Driven from the SETTLED state like the button's: this is a layout param, so writing it
     * costs a measure+layout pass, and the per-frame scroll path must not cause one per frame. The
     * panel therefore holds its margin across a page swipe and picks the new one up when the pager
     * settles.
     */
    private void applyTextInputPanelScrollbarMargin() {
        final View panel = findViewById(R.id.terminal_toolbar_text_input_container);
        if (panel == null) {
            return;
        }
        // The tri-state, not hasScrollbar(): an unknown state means no emulator is bound yet, not
        // that there is no scrollbar. Writing the "no scrollbar" value there is what dropped the
        // panel's clearance after a theme change.
        if (getScrollbarState(mTerminalView) == null) {
            return;
        }
        final ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) panel.getLayoutParams();
        final boolean mustClearScrollbar = isTextInputPanelOverTerminal() && hasScrollbar(mTerminalView);
        // The resolving accessors, so an RTL window reads and writes the right-hand margin back
        // whichever side that happens to be.
        final int wanted = mustClearScrollbar
                ? computeSettledFloatingButtonMarginEnd(mTerminalView)
                : dpToPx(TEXT_INPUT_PANEL_MARGIN_END_PLAIN_DP);
        if (lp.getMarginEnd() == wanted) {
            return;
        }
        lp.setMarginEnd(wanted);
        panel.setLayoutParams(lp);
    }

    /**
     * The marginEnd the floating button should have once the pager is AT REST on {@code view}'s
     * page. Single source of truth: {@code SessionPagerManager} interpolates between two of these
     * while scrolling, so there must be exactly one implementation — a second, drifting copy would
     * reintroduce a jump at the seam where the scroll hands the margin back to the settled state.
     */
    public int computeSettledFloatingButtonMarginEnd(@Nullable TerminalView view) {
        return computeSettledFloatingButtonMarginEnd(hasScrollbar(view));
    }

    private int computeSettledFloatingButtonMarginEnd(boolean hasScrollbar) {
        int marginEnd = computeFloatingButtonMarginEnd(hasScrollbar, getResources());
        // The terminal's own right inset only pushes the button further in when this
        // page actually shows a scrollbar — that is when the button must clear the
        // terminal edge/scrollbar. Without a scrollbar the button keeps its standard
        // margin, independent of the terminal margins.
        if (hasScrollbar) {
            marginEnd += getTerminalRightInsetPx();
        }
        return marginEnd;
    }

    /**
     * The settled margin for a session that may not have a bound {@link TerminalView} yet.
     *
     * <p>A closing overview knows which session it is switching to, but that session's page can
     * still be unbound while the add button flies home. Reading the scrollbar state from the
     * session's own emulator gives the flight the same destination it will have after the pager
     * lands, instead of the leaving session's scrollbar offset.</p>
     */
    public int computeSettledFloatingButtonMarginEndForSession(@Nullable TerminalSession session) {
        final boolean hasScrollbar = session != null && session.getEmulator() != null
                && session.getEmulator().getScreen().getActiveTranscriptRows() > 0;
        return computeSettledFloatingButtonMarginEnd(hasScrollbar);
    }

    /**
     * The terminal's right margin in pixels (from the "terminal-margin-right"
     * setting). The floating toggle-text-input button is offset by this amount so it
     * stays clear of the terminal's right edge (and its scrollbar) — previously the
     * button lived inside the margin-inset container and followed the margin
     * automatically; now the margins live on the terminal pages, so the button adds
     * this inset to its own marginEnd.
     */
    public int getTerminalRightInsetPx() {
        if (mProperties == null) {
            return 0;
        }
        return (int) (mProperties.getTerminalMarginRight()
                * getResources().getDisplayMetrics().density + 0.5f);
    }

    /**
     * Cached handle for the floating toggle button.
     *
     * <p>The two margin setters below run once per ViewPager2 scroll frame, and {@code findViewById()}
     * walks the whole view tree on every call. The activity's content view is inflated once, so the
     * handle is valid for the instance's lifetime; {@link #setToggleTextInputButtonView()} — the place
     * the view is first resolved — seeds it, and a re-inflation on the same instance would have to go
     * through there too.
     */
    private ImageButton mFloatingButton;

    /**
     * The {@code marginEnd} the floating button carries in the LAYOUT, captured once from the
     * inflated LayoutParams and never written afterwards.
     *
     * <p>Both margin paths — the settled one and the per-frame scroll one — express the button's
     * position as a translation against this base rather than as a new {@code marginEnd}, because
     * writing a margin means {@code setLayoutParams()} → {@code requestLayout()}, i.e. a full
     * measure+layout pass over the activity's hierarchy. With the base immutable, neither path ever
     * needs one: the settled write that used to close every gesture is gone too.
     * {@code -1} means "not captured yet" — the first caller adopts the live value.
     */
    private int mFloatingButtonLayoutMarginEnd = -1;

    /** @return the floating toggle button, or null before the content view is inflated. */
    public ImageButton getFloatingButton() {
        if (mFloatingButton == null) {
            mFloatingButton = findViewById(R.id.toggle_text_input_button);
        }
        return mFloatingButton;
    }

    /**
     * The {@code marginEnd} the button's LayoutParams hold, captured on first use.
     *
     * <p>Immutable for the instance's lifetime: nothing writes the button's layout margin any more,
     * so this stays the value the XML inflated and {@code translationX} alone carries the position.
     */
    public int getFloatingButtonLayoutMarginEnd(@NonNull ImageButton toggleButton) {
        if (mFloatingButtonLayoutMarginEnd < 0) {
            ViewGroup.LayoutParams lp = toggleButton.getLayoutParams();
            mFloatingButtonLayoutMarginEnd = (lp instanceof RelativeLayout.LayoutParams)
                    ? ((RelativeLayout.LayoutParams) lp).rightMargin : 0;
        }
        return mFloatingButtonLayoutMarginEnd;
    }

    /**
     * Put the button where a {@code marginEnd} of {@code marginEndPx} would put it, without
     * touching the layout.
     *
     * <p>The sign: a larger {@code marginEnd} pulls the button further from the end edge, so the
     * translation is {@code base − target}. {@code View.setTranslationX()} early-outs on an
     * unchanged value, so repeat frames are free.
     */
    public void applyFloatingButtonMarginEnd(int marginEndPx) {
        ImageButton toggleButton = getFloatingButton();
        if (toggleButton == null) {
            return;
        }
        final float translationX = getFloatingButtonLayoutMarginEnd(toggleButton) - marginEndPx;
        toggleButton.setTranslationX(translationX);
        // The overview add button deliberately does not follow this offset: it keeps its small
        // symmetric corner inset and the opening morph flies from the pencil into it.
        // Carry the same translation to the row so the gap to the pencil stays exact while the
        // button dodges the scrollbar.
        if (mInputPanelActions == null) {
            mInputPanelActions = findViewById(R.id.input_panel_actions);
        }
        if (mInputPanelActions != null) {
            mInputPanelActions.setTranslationX(translationX);
        }
    }

    /**
     * Directly set the floating button's right margin in pixels. Unlike
     * {@link #updateFloatingButtonMargin()} which recomputes the margin from the
     * current terminal view's scrollbar state, this pushes an explicit value.
     *
     * <p>This is the SETTLED path. Like the per-frame scroll path it applies the value as a
     * translation rather than a layout param, so closing a gesture costs no measure+layout either —
     * see {@link #mFloatingButtonLayoutMarginEnd}. Per-frame scroll updates go through
     * {@link #setFloatingButtonMarginEndForScroll(int)} instead.
     */
    public void setFloatingButtonMarginEnd(int marginEndPx) {
        applyFloatingButtonMarginEnd(marginEndPx);
    }

    /**
     * Apply an interpolated right margin for one frame of a ViewPager2 page scroll.
     *
     * <p>Same value {@link #setFloatingButtonMarginEnd(int)} would install, and applied the same way
     * — as a horizontal translation of the button instead of a new {@code marginEnd}. Writing the
     * margin means {@code setLayoutParams()} → {@code requestLayout()}, i.e. a full measure+layout
     * pass over the activity's hierarchy on EVERY scroll frame of a swipe — and the placeholder page
     * is exactly the case where the two pages' margins always differ (an unbound page never reports a
     * scrollbar, so it keeps the 6dp margin while a real tab with a scrollbar gets 30dp−2 plus the
     * right inset). A translation moves the button by the same number of pixels, is a render-node
     * property, and costs no layout at all.
     *
     * <p>The interpolation is transient: it deliberately leaves the resting position untouched, and
     * {@link #updateFloatingButtonMargin()} restores that on the scroll's IDLE — so a cancelled swipe
     * cannot leave the button parked at an interpolated offset.
     */
    public void setFloatingButtonMarginEndForScroll(int marginEndPx) {
        applyFloatingButtonMarginEnd(marginEndPx);
    }

    /** Drop any horizontal offset the pager-scroll path applied to the floating button. */
    private void resetFloatingButtonTranslation() {
        ImageButton toggleButton = getFloatingButton();
        if (toggleButton != null && toggleButton.getTranslationX() != 0f) {
            toggleButton.setTranslationX(0f);
        }
        if (mInputPanelActions == null) {
            mInputPanelActions = findViewById(R.id.input_panel_actions);
        }
        if (mInputPanelActions != null && mInputPanelActions.getTranslationX() != 0f) {
            mInputPanelActions.setTranslationX(0f);
        }
    }

    // ============================================================================
    //  Sent-message history
    // ============================================================================

    /**
     * Overload taking an already-resolved cwd (one /proc read per switch serves
     * both the directory history and the message history).
     */
    public void onHistoryDirectoryChanged(@Nullable String resolvedCwd) {
        if (!mMessageHistoryCtrl.isPerDirectoryEnabled()) {
            return;
        }
        String newCwd = !TextUtils.isEmpty(resolvedCwd) ? resolvedCwd : getCurrentCwdForHistory();
        String oldCwd = mMessageHistoryCtrl.getHistoryCurrentDirectory();
        final int version = mMessageHistoryCtrl.getHistoryVersion();
        mMessageHistoryCtrl.onHistoryDirectoryChanged(
                oldCwd != null ? oldCwd : newCwd, newCwd);
        if (mMessageHistoryCtrl.getHistoryVersion() != version) {
            onMessageHistoryChanged();
        }
    }

    /**
     * Add a just-sent message to the history. Deduplicated by content: if the
     * same text already exists it is removed and re-inserted at the front, so a
     * re-sent message rises to the front (index 0), which is rendered at the
     * BOTTOM of the popup (newest = bottom, nearest the button). Persists the list.
     *
     * In per-directory mode, detects cross-directory moves (e.g. after `cd`
     * within the same tab) and cleanly separates histories so messages sent from
     * one directory never leak into another.
     */
    public void addToMessageHistory(@NonNull String message) {
        if (MessageHistoryController.isBlankMessage(message)) {
            return;
        }
        mMessageHistoryCtrl.addToMessageHistory(message, getCurrentCwdForHistory());
    }

    /**
     * Passively record a message (cleared input / text replaced by a history
     * pick): a brand-new message goes to the TOP, an already-present one keeps
     * its position. See {@link MessageHistoryController#addNewOnTop}.
     */
    public void addNewOnTop(@NonNull String message) {
        if (MessageHistoryController.isBlankMessage(message)) {
            return;
        }
        mMessageHistoryCtrl.addNewOnTop(message, getCurrentCwdForHistory());
    }

    /**
     * Returns the current working directory to use as a per-directory history key,
     * or a fallback if unavailable.
     *
     * <p>The CWD is resolved with a {@code /proc/<pid>/cwd} readlink — real file
     * I/O on the main thread. In global (non-per-directory) history mode the key
     * is never consulted by {@link MessageHistoryController}, so the read is
     * skipped entirely there.
     */
    @NonNull
    @Override
    public String getCurrentCwdForHistory() {
        if (mMessageHistoryCtrl != null && mMessageHistoryCtrl.isPerDirectoryEnabled()) {
            TerminalSession session = getCurrentSession();
            if (session != null) {
                String cwd = session.getCwd();
                if (!TextUtils.isEmpty(cwd)) {
                    return cwd;
                }
            }
        }
        return ".";
    }

    private void loadMessageHistory() {
        mMessageHistoryCtrl.load(getCurrentCwdForHistory());
    }

    // ── Auto-complete suggestions from message history ────────────────

    /** Dismiss the auto-complete suggestions popup (handled by AutoCompleteController). */
    public void dismissAutoCompleteSuggestions() {
        mAutoCompleteCtrl.dismiss();
    }

    @Override
    public void onMessageHistoryChanged() {
        if (mAutoCompleteCtrl != null) {
            mAutoCompleteCtrl.onHistoryChanged();
        }
    }

    /** Dismiss the history popup and reset highlight state. */
    public void dismissMessageHistoryPopup() {
        mPopupCtrl.dismissMessageHistoryPopup();
    }

    @Override
    public void onInputHistoryAction(boolean saveToHistory, boolean clearInput) {
        final EditText editText = getTerminalToolbarTextInput();
        if (editText == null) {
            return;
        }

        String existing = editText.getText().toString();
        if (saveToHistory && !MessageHistoryController.isBlankMessage(existing)) {
            addNewOnTop(existing);
        }

        if (!clearInput) {
            return;
        }

        if (!isTextInputVisible()) {
            setTextInputVisible(true);
        }
        editText.setText("");
        setFocusOnInputForCurrentSession(true);
        saveTextInputForCurrentSession();
        editText.requestFocus();
    }

    /** A history item was chosen: opens the input panel and replaces its whole content. */
    @Override
    public void onHistoryMessagePicked(@NonNull String message) {
        insertHistoryMessage(message, false);
    }

    /** Long-press: insert at the caret instead of replacing the whole field. */
    @Override
    public void onHistoryMessagePickedAtCursor(@NonNull String message) {
        insertHistoryMessage(message, true);
    }

    /** Opens the input panel and inserts the message at the caret or replaces the whole field. */
    private void insertHistoryMessage(@NonNull String message, boolean insertAtCursor) {
        final EditText editText = getTerminalToolbarTextInput();
        if (editText == null) {
            return;
        }

        if (!isTextInputVisible()) {
            setTextInputVisible(true);
        }

        mAutoCompleteCtrl.invalidateHistoryVersion();

        if (insertAtCursor) {
            // Insert mode does not save the existing text to history; only send and clear do.
            Editable editable = editText.getText();
            if (editable == null) {
                editText.setText(message);
                editText.setSelection(message.length());
            } else {
                int selStart = editText.getSelectionStart();
                int selEnd   = editText.getSelectionEnd();

                if (selStart < 0) {
                    selStart = editable.length();
                }
                if (selEnd   < 0) {
                    selEnd   = selStart;
                }
                if (selStart > selEnd) {
                    int tmp = selStart;
                    selStart = selEnd;
                    selEnd = tmp;
                }

                editable.replace(selStart, selEnd, message);
                editText.setSelection(selStart, selStart + message.length());
            }
        } else {
            // Replacing the field first saves the existing text to history.
            String existing = editText.getText().toString();
            if (!MessageHistoryController.isBlankMessage(existing)
                    && !MessageHistoryController.messagesEqual(existing, message)) {
                addNewOnTop(existing);
            }
            editText.setText(message);
            editText.setSelection(message.length());
        }
        setFocusOnInputForCurrentSession(true);
        saveTextInputForCurrentSession();

        editText.requestFocus();
        editText.post(() -> showSoftKeyboardImplicit(editText));
    }

    @Override
    public boolean onHistoryRowWordSwipe(@NonNull View row, @NonNull MotionEvent event,
            @NonNull String message, @NonNull Runnable onWordsRestored) {
        return mAutoCompleteCtrl != null
                && mAutoCompleteCtrl.onHistoryRowSwipe(row, event, message, onWordsRestored);
    }

    @Override
    public void cancelHistoryRowWordSwipe() {
        if (mAutoCompleteCtrl != null) {
            mAutoCompleteCtrl.cancelHistoryRowSwipe();
        }
    }

    // ============================================================================
    //  Recent directories history (for the "new tab" button popup)
    // ============================================================================

    /**
     * Record the current session's working directory into the directory history
     * (dedup, newest first), trimming to the configured max and persisting.
     * Returns the recorded path (or null if unavailable). Called whenever a
     * session becomes current, and right before the directory popup is shown,
     * so the latest "cd" is captured even if it hasn't been committed yet.
     */
    @Nullable
    public String recordCurrentDirectory() {
        return mDirectoryHistoryCtrl.recordCurrentDirectory(getCurrentSession());
    }

    /** Overload taking an already-resolved cwd (see onSessionPageSelected). */
    @Nullable
    public String recordCurrentDirectory(@Nullable String resolvedCwd) {
        return mDirectoryHistoryCtrl.recordCurrentDirectory(resolvedCwd);
    }

    /**
     * Record the working directory of EVERY live session into the directory history, the current
     * session last so it ends up at the top of the list — "where I am now" is the directory the user
     * is most likely to want back.
     *
     * <p>Used by the right-swipe directory picker, which offers a directory to open the new tab in.
     * The history is otherwise appended to only when a session <em>becomes</em> current, so what it
     * holds is where each tab was when the user arrived in it: a {@code cd} performed afterwards — in
     * this tab or in any other — is not in the list at all, and the picker would offer the stale
     * directory until a tab had been created through it (which is itself a session change). Reading
     * every session here makes the list complete at the one moment it is used, whichever way the user
     * reached the last tab (a swipe through the tabs, or a tap on the tab strip).
     *
     * <p>Each read is a {@code /proc/<pid>/cwd} readlink — a handful of syscalls against procfs, no
     * disk I/O and no allocation beyond the path string. The caller runs it on a finger-down (see
     * {@code SessionPagerManager#recordCurrentDirectoryForPicker}), i.e. with the pager at rest and no
     * animation in flight, and only when the picker can actually open.
     */
    public void recordAllSessionDirectories() {
        final TerminalSession current = getCurrentSession();
        final TermuxService service = getTermuxService();
        if (service != null) {
            final int sessionCount = service.getTermuxSessionsSize();
            for (int i = 0; i < sessionCount; i++) {
                final com.termux.shared.termux.shell.command.runner.terminal.TermuxSession
                        termuxSession = service.getTermuxSession(i);
                final TerminalSession session =
                        (termuxSession == null) ? null : termuxSession.getTerminalSession();
                if (session == null || session == current) {
                    continue;
                }
                mDirectoryHistoryCtrl.recordCurrentDirectory(session);
            }
        }
        if (current != null) {
            mDirectoryHistoryCtrl.recordCurrentDirectory(current);
        }
    }

    /**
     * Resolve the current session's working directory OFF the UI thread (it is a filesystem readlink
     * on /proc/&lt;pid&gt;/cwd) and deliver the result to {@code consumer} on the main thread (P3-2).
     * Used during tab switches so the readlink never blocks a swipe/fling. The consumers — recent
     * directories history and the per-directory message-history swap — tolerate the slight async
     * delivery. If no session is active the consumer receives null on the main thread.
     */
    public void getCurrentSessionCwdAsync(java.util.function.Consumer<String> consumer) {
        final TerminalSession session = getCurrentSession();
        if (session == null) {
            mSnapshotHandler.post(() -> consumer.accept(null));
            return;
        }
        CWD_RESOLVER.execute(() -> {
            String cwd = null;
            try {
                cwd = session.getCwd();
            } catch (Exception ignored) {
                // Process may have exited; fall back to null.
            }
            final String result = cwd;
            mSnapshotHandler.post(() -> {
                if (mIsInvalidState) {
                    return;
                }
                consumer.accept(result);
            });
        });
    }

    /** Load the persisted directory history from preferences (JSON array). */
    private void loadDirectoryHistory() {
        mDirectoryHistoryCtrl.load();
    }

    /**
     * (Re)compute ALL UI colours derived from the terminal colour scheme and panel transparency
     * prefs — panel buttons, text selection highlight, context-popup backgrounds and separators.
     * Must be called whenever the scheme or the inactive-alpha slider changes so that every styled
     * element uses fresh colours without recomputing them on every draw / event.
     * <p>
     * The terminal background transparency goes in as well: it is the weight the background colour
     * is mixed into the two controls drawn on the terminal with (see
     * {@link TermuxColorSchemeManager#getFloatingButtonFill()}). The <em>effective</em> value is
     * passed, not the raw preference, because that is the transparency the terminal is actually
     * painted with.
     * <p>
     * Both light and dark scheme variants are covered: when the scheme switches, this runs again
     * and overwrites the cached fields with the new values.
     */
    public void recomputeUIColors() {
        mColorSchemeManager.recompute(getPreferences(), getEffectiveBackgroundTransparency());
    }

    /**
     * Single apply-point for the Termux:Style colour scheme across every non-panel surface
     * (window background, status-bar theme, and any open context menu). Called after every
     * {@link #recomputeUIColors()} so a scheme or theme change restyles the whole activity at once.
     * <p>
     * The bottom panel / extra-keys / tabs are styled separately by
     * {@code TermuxTerminalSessionActivityClient.applyPanelColors()}, which reads the same cached
     * {@link TermuxColorSchemeManager} colours.
     */
    public void applySchemeColors() {
        // Window surface follows the scheme; the status and navigation bars are transparent so the
        // scheme background shows through, with matching icon/text appearance (dark on a light
        // scheme, light on a dark one) — the bars never stand out from or darken the terminal.
        // Effective, not configured: when blur is requested but unavailable the terminal is made
        // more opaque, and the decor view must follow it or the bars would show a different blend
        // than the terminal area. applyTerminalWindowBackground() keeps the overview's more
        // transparent backdrop in charge while the grid is visible.
        applyTerminalWindowBackground(mColorSchemeManager.getSchemeBackground());
    }

    /**
     * Make the status and navigation bars fully transparent so the content (or the window
     * surface painted below with {@code surfaceBackground}) shows through unchanged, and set
     * their icon/text appearance: dark icons when {@code isLight} is true, light icons otherwise.
     * <p>
     * The activity theme sets {@code windowTranslucentStatus} / {@code windowTranslucentNavigation}
     * (for edge-to-edge drawing), which on API 21-28 draws a dark translucent scrim over both bars
     * and makes {@code setStatusBarColor()} / {@code setNavigationBarColor()} no-ops. Clearing those
     * flags and painting the window surface ourselves with the scheme colour kills the scrim while
     * the {@code LAYOUT_*} flags keep the content laid out edge-to-edge exactly as before, so the
     * terminal size does not change. On Android 10+ the system would additionally draw a contrast
     * scrim over the bars with gesture navigation, so that is disabled too — the transparent bars
     * then always show exactly what is behind them: the terminal background.
     *
     * @param transparencyPercent 0 = opaque terminal (feature disabled — the historic
     *                            behaviour), up to 50. Drives the alpha of the decor-view
     *                            background so the entire window is uniformly translucent: the
     *                            status/nav-bar areas, every panel container and the terminal
     *                            itself all show the wallpaper at the same rate.
     */
    public void applySystemBarColors(Window window, int surfaceBackground, boolean isLight,
                                     int transparencyPercent) {
        if (window == null) {
            return;
        }
        applyWindowSurfaceColor(window, surfaceBackground, transparencyPercent);
        final View decorView = window.getDecorView();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            // Window flag/colour mutations dispatch WindowManager attribute updates and can
            // schedule a relayout/insets pass. This runs on every tab switch (through
            // onSessionPageSelected -> updateBackgroundColor), where the values almost never
            // change, so only write what is actually different.
            final WindowManager.LayoutParams attrs = window.getAttributes();
            final int translucent = WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS
                | WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION;
            final int draws = WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS;
            final int currentFlags = attrs.flags;
            final int wantedFlags = (currentFlags & ~translucent) | draws;
            final int managedMask = translucent | draws;
            if ((currentFlags & managedMask) != (wantedFlags & managedMask)) {
                window.setFlags(wantedFlags, managedMask);
            }
            if (window.getStatusBarColor() != Color.TRANSPARENT) {
                window.setStatusBarColor(Color.TRANSPARENT);
            }
            if (window.getNavigationBarColor() != Color.TRANSPARENT) {
                window.setNavigationBarColor(Color.TRANSPARENT);
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                && window.getNavigationBarDividerColor() != Color.TRANSPARENT) {
            window.setNavigationBarDividerColor(Color.TRANSPARENT);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Android 10+ draws a translucent contrast scrim over the bars with gesture
            // navigation, darkening them even when transparent/coloured. Disable it.
            if (window.isStatusBarContrastEnforced()) {
                window.setStatusBarContrastEnforced(false);
            }
            if (window.isNavigationBarContrastEnforced()) {
                window.setNavigationBarContrastEnforced(false);
            }
        }

        final int currentVisibility = decorView.getSystemUiVisibility();
        int flags = currentVisibility | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (isLight) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            } else {
                flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (isLight) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            } else {
                flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
        }
        if (flags != currentVisibility) {
            decorView.setSystemUiVisibility(flags);
        }
    }

    /**
     * Paint the window surface with the effective transparency alpha. This is the single
     * compositing rule shared by the normal scheme background and the live overview backdrop, so
     * an animated backdrop never changes the wallpaper blend from frame to frame.
     */
    private void applyWindowSurfaceColor(@NonNull Window window, int surfaceBackground,
                                         int transparencyPercent) {
        final int color = windowSurfaceColor(surfaceBackground, transparencyPercent);
        TerminalWindowBackgroundDrawable background = mWindowBackgroundDrawable;
        if (background == null) {
            background = new TerminalWindowBackgroundDrawable(color);
            mWindowBackgroundDrawable = background;
        } else {
            background.setBaseColor(color);
        }
        final View decorView = window.getDecorView();
        if (decorView.getBackground() != background) {
            decorView.setBackground(background);
        }
    }

    /** Apply the effective transparency alpha to an opaque surface colour. */
    private static int windowSurfaceColor(int surfaceBackground, int transparencyPercent) {
        if (transparencyPercent <= 0) {
            return surfaceBackground;
        }
        final int alpha = Math.round(255f * (100 - transparencyPercent) / 100f);
        return (surfaceBackground & 0x00FFFFFF) | (alpha << 24);
    }

    /**
     * Move the OSC 9;4 progress between the two surfaces it can use.
     *
     * <p>When the system status bar is visible, the progress band is painted into the window
     * background (the status bar itself) and every terminal page suppresses its own top-edge
     * strip. In fullscreen the status bar is gone, so the terminal strip takes over. The overview
     * owns the backdrop while it is open, so it temporarily suppresses the band as well.</p>
     */
    private void updateWindowProgress() {
        final String progressMode = osc94ProgressDisplayMode();
        final int statusBarHeight = visibleStatusBarHeightPx(progressMode);
        mWindowProgressStatusBarHeight = statusBarHeight;
        final boolean showInStatusBar = statusBarHeight > 0;
        // Tab-only mode hides every separate progress bar and leaves progress to the tab strip.
        // While the overview owns the backdrop, suppress the terminal strip too. Flipping the
        // flag drives the same fade as a status-bar hand-off instead of leaving a live strip
        // under the grid.
        final boolean tabOnly = TermuxPreferenceConstants.TERMUX_APP
            .VALUE_OSC94_PROGRESS_DISPLAY_MODE_TAB_ONLY.equals(progressMode);
        final boolean showInTerminalStrip = !showInStatusBar && !tabOnly
            && !isSessionOverviewShowing();

        if (mSessionPagerManager != null) {
            mSessionPagerManager.setDrawProgressStrip(showInTerminalStrip);
        }

        updateWindowProgressBand(statusBarHeight);
    }

    /** The configured surface for the OSC 9;4 progress bar outside the tab strip. */
    private String osc94ProgressDisplayMode() {
        final TermuxAppSharedPreferences prefs = getPreferences();
        return prefs != null ? prefs.getOsc94ProgressDisplayMode()
            : TermuxPreferenceConstants.TERMUX_APP
                .DEFAULT_VALUE_OSC94_PROGRESS_DISPLAY_MODE;
    }

    /**
     * Repaint only the progress band. Called on every pager scroll frame, where the strip
     * ownership decided by {@link #updateWindowProgress()} cannot have changed.
     *
     * <p>While the pager moves, the band is split between the page at the left edge and the page
     * entering from the right, each shifted by ViewPager2's offset. At rest the active session owns
     * the whole bar again. This is what makes the status bar appear to scroll with the terminals
     * instead of snapping to the landing session.</p>
     */
    private void updateWindowProgressBand(int statusBarHeight) {
        final TerminalWindowBackgroundDrawable background = mWindowBackgroundDrawable;
        if (background == null) {
            return;
        }
        if (mOverviewProgressRevealSession != null) {
            applyOverviewProgressReveal(background, statusBarHeight);
            return;
        }
        final boolean overviewShowing = isSessionOverviewShowing();
        if (statusBarHeight <= 0 || overviewShowing) {
            // Keep the real band height while the overview is open so its fill can fade out
            // instead of disappearing in the same frame. A hidden status bar has nothing to
            // paint, but still marks the band as suppressed for its return.
            background.setStatusBarProgress(
                TerminalSession.GHOSTTY_PROGRESS_STATE_NONE, -1, 0,
                overviewShowing ? statusBarHeight : 0);
            clearWindowProgressPair();
            mWindowProgressSuppressed = true;
            return;
        }

        final SessionPagerManager pager = mSessionPagerManager;
        if (pager != null && pager.isPagerScrollInProgress()) {
            final int position = pager.getPagerScrollPosition();
            final TerminalSession left = pager.getSessionAtPage(position);
            final TerminalSession right = pager.getSessionAtPage(position + 1);
            final int leftState = progressState(left);
            final int rightState = progressState(right);
            background.setStatusBarProgressPair(
                leftState, progressValue(left), progressColorForState(left, leftState),
                rightState, progressValue(right), progressColorForState(right, rightState),
                pager.getPagerScrollOffset(), statusBarHeight);
            mWindowProgressPairActive = true;
            mWindowProgressPairLeft = left;
            mWindowProgressPairRight = right;
            // The pair carries the transition itself. It also replaces any overview fade, so a
            // later settled update must go through the normal slot-promotion path.
            mWindowProgressSuppressed = false;
            return;
        }

        applyWindowProgressForSession(background, statusBarHeight);
    }

    /** Apply the selected closing page's band while the pager is still on the leaving page. */
    private void applyOverviewProgressReveal(
        @NonNull TerminalWindowBackgroundDrawable background, int statusBarHeight) {
        final TerminalSession session = mOverviewProgressRevealSession;
        if (session == null) {
            return;
        }
        final int state = session.getGhosttyProgressState();
        background.setStatusBarProgress(
            state, session.getGhosttyProgressValue(), progressColorForState(session, state),
            statusBarHeight);
        mWindowProgressSession = session;
        mWindowProgressSuppressed = false;
        mWindowProgressFadeNextSession = false;
        clearWindowProgressPair();
    }

    /** Apply the settled page's progress after the pager-pair branch has had its chance. */
    private void applyWindowProgressForSession(
        @NonNull TerminalWindowBackgroundDrawable background, int statusBarHeight) {
        final TerminalSession session = getCurrentSession();
        if (session == null) {
            background.setStatusBarProgress(
                TerminalSession.GHOSTTY_PROGRESS_STATE_NONE, -1, 0, statusBarHeight);
            clearWindowProgressOwner();
            return;
        }
        final int state = session.getGhosttyProgressState();
        final int value = session.getGhosttyProgressValue();
        final int color = progressColorForState(session, state);
        final boolean pairOwnsSession = mWindowProgressPairActive
            && (session == mWindowProgressPairLeft || session == mWindowProgressPairRight);
        if (mWindowProgressSuppressed) {
            // The overview or a hidden status bar removed the band. Fade the landing page in
            // from that hidden state; there is no previous page fill to carry out.
            background.setStatusBarProgress(state, value, color, statusBarHeight);
        } else if (pairOwnsSession) {
            // The pair has already been animating this page. Promote the slot that visually owns
            // it instead of letting the page that just left cross-fade across the landing page.
            background.setStatusBarProgress(state, value, color, statusBarHeight,
                session == mWindowProgressPairRight);
        } else if (session != mWindowProgressSession) {
            if (mWindowProgressFadeNextSession) {
                // The overview close already restored the window background for the page being
                // left. Fade the selected page in instead of treating the landing page as an
                // instant tab jump.
                background.setStatusBarProgress(state, value, color, statusBarHeight);
            } else {
                // An instant tab jump produces no scroll pair. There is no page transition to
                // carry the old band out, so replace it instead of fading the previous tab's
                // progress in.
                background.setStatusBarProgressImmediate(state, value, color, statusBarHeight);
            }
        } else {
            background.setStatusBarProgress(state, value, color, statusBarHeight);
        }
        mWindowProgressSession = session;
        mWindowProgressSuppressed = false;
        mWindowProgressFadeNextSession = false;
        clearWindowProgressPair();
    }

    private void clearWindowProgressPair() {
        mWindowProgressPairActive = false;
        mWindowProgressPairLeft = null;
        mWindowProgressPairRight = null;
    }

    private void clearWindowProgressOwner() {
        mWindowProgressSession = null;
        mWindowProgressSuppressed = false;
        clearWindowProgressPair();
    }

    /** Redraw the status-bar band for the pager offset without re-evaluating strip ownership. */
    public void onPagerScrollProgress() {
        updateWindowProgressBand(mWindowProgressStatusBarHeight);
    }

    private static int progressState(@Nullable TerminalSession session) {
        return session == null ? TerminalSession.GHOSTTY_PROGRESS_STATE_NONE
            : session.getGhosttyProgressState();
    }

    private static int progressValue(@Nullable TerminalSession session) {
        return session == null ? -1 : session.getGhosttyProgressValue();
    }

    /** Re-read the active session's progress when its OSC 9;4 state changes. */
    public void refreshWindowProgress() {
        updateWindowProgress();
    }

    /**
     * Height of the status-bar band that is actually visible, or {@code 0} when the status bar is
     * hidden (fullscreen in the current orientation). The window background drawable paints the
     * progress into exactly this band.
     */
    private int visibleStatusBarHeightPx() {
        return visibleStatusBarHeightPx(osc94ProgressDisplayMode());
    }

    private int visibleStatusBarHeightPx(@NonNull String progressMode) {
        // Only status-bar mode paints progress into the status bar; the other modes leave the
        // window background clear. A bubble window has no status bar either.
        if (!TermuxPreferenceConstants.TERMUX_APP
                .VALUE_OSC94_PROGRESS_DISPLAY_MODE_STATUS_BAR.equals(progressMode)) {
            return 0;
        }
        if (mFullScreenApplied || isBubbleWindow()) {
            return 0;
        }
        final Window window = getWindow();
        if (window == null) {
            return 0;
        }
        final WindowInsets insets = window.getDecorView().getRootWindowInsets();
        if (insets == null) {
            return 0;
        }
        final WindowInsetsCompat compat = WindowInsetsCompat.toWindowInsetsCompat(insets);
        if (!compat.isVisible(WindowInsetsCompat.Type.statusBars())) {
            return 0;
        }
        return compat.getInsets(WindowInsetsCompat.Type.statusBars()).top;
    }

    /** Progress ink for the status bar, matching the live terminal strip's colours. */
    private int progressColorForState(@Nullable TerminalSession session, int state) {
        final TerminalColors colors = session == null || session.getEmulator() == null
            ? null : session.getEmulator().mColors;
        return TerminalColors.getProgressColor(state, colors);
    }

    /** @return Cached panel/button background colour. */
    public int getButtonBg() { return mColorSchemeManager.getButtonBg(); }
    /** @return Cached panel/button active background colour. */
    public int getButtonActiveBg() { return mColorSchemeManager.getButtonActiveBg(); }
    /** @return Cached panel/button text (scheme foreground) colour. */
    public int getButtonText() { return mColorSchemeManager.getButtonText(); }
    /** @return Cached fill of the controls drawn on the terminal (see {@link TermuxColorSchemeManager}). */
    public int getFloatingButtonFill() { return mColorSchemeManager.getFloatingButtonFill(); }
    /** @return Cached stroke of the controls drawn on the terminal (see {@link TermuxColorSchemeManager}). */
    public int getFloatingButtonStroke() { return mColorSchemeManager.getFloatingButtonStroke(); }
    /** @return Cached fill of the input panel while it floats over the terminal. */
    public int getFloatingPanelFill() { return mColorSchemeManager.getFloatingPanelFill(); }
    /** @return Cached stroke of the input panel while it floats over the terminal. */
    public int getFloatingPanelStroke() { return mColorSchemeManager.getFloatingPanelStroke(); }
    /** @return Cached text selection highlight colour. */
    public int getTextSelectionHighlightColor() { return mColorSchemeManager.getTextSelectionHighlightColor(); }
    /** @return Whether the current scheme is perceived as light. */
    public boolean isCachedSchemeLight() { return mColorSchemeManager.isSchemeLight(); }

    /**
     * Whether the floating input-panel toggle button is enabled.
     *
     * <p>The panel itself is independent of this setting: an extra key bound to
     * {@code TOGGLE_INPUT_PANEL} can still open it while the button is hidden.</p>
     */
    public boolean isTextInputToggleButtonEnabled() {
        return termuxPrefs().getBoolean(
                TermuxAppConstants.Preferences.TEXT_INPUT_TOGGLE_BUTTON_ENABLED, true);
    }

    /** Whether the open input panel shows the additional paste, attach and history buttons. */
    public boolean areInputPanelQuickActionsEnabled() {
        return getPreferences().areInputPanelQuickActionsEnabled();
    }

    /**
     * Re-apply the setting live; a history popup loses its button when the row is removed.
     */
    public void applyInputPanelQuickActionsPreference() {
        if (!areInputPanelQuickActionsEnabled()) {
            mPopupCtrl.dismissMessageHistoryPopup();
        }
        updateToggleTextInputButtonIcon();
    }

    /** Re-read the input-panel auto-complete settings and apply them live. */
    public void reloadAutoCompletePreferences() {
        if (mAutoCompleteCtrl != null) {
            mAutoCompleteCtrl.reloadPreferences();
        }
    }

    private void setToggleKeyboardView() {
    }

    @SuppressLint("RtlHardcoded")
    @Override
    public void onBackPressed() {
        // The overview is the innermost surface while it is open: Back closes it before closing
        // the input panel or leaving the activity. It leaves through the same card-to-terminal
        // expansion as tapping the active card, not the instant hide used for internal fallbacks.
        if (mSessionOverviewController != null && mSessionOverviewController.isShowing()) {
            mSessionOverviewController.hideFromBack();
            return;
        }

        final boolean panelOnScreen = isTextInputPanelOnScreen();

        if (mPopupCtrl.isHistoryPopupShowing()) {
            mPopupCtrl.dismissMessageHistoryPopup();
            if (isTextInputVisible() || panelOnScreen) {
                setTextInputVisible(false);
            }
        } else if (isTextInputVisible() || panelOnScreen) {
            setTextInputVisible(false);
        } else {
            TermuxActivityUtils.finishActivityIfNotFinishing(this);
        }
    }

    private boolean isTextInputPanelOnScreen() {
        final View container = getTextInputPanelContainer();
        return container != null && container.getVisibility() == View.VISIBLE;
    }

    public void finishActivityIfNotFinishing() {
        TermuxActivityUtils.finishActivityIfNotFinishing(this);
    }

    /**
     * Show a toast and dismiss the last one if still visible.
     *
     * The toast is built by {@link com.termux.shared.interact.ToastUtils} so that both its
     * background and its text colour come from the active colour scheme: a plain
     * {@link Toast} only inherited half of the scheme theme (text from the scheme, background
     * from the platform) and came out white-on-white whenever the two disagreed.
     */
    public void showToast(String text, boolean longDuration) {
        if (text == null || text.isEmpty()) {
            return;
        }
        if (mLastToast != null) {
            mLastToast.cancel();
        }
        mLastToast = ToastUtils.makeStyledToast(TermuxActivity.this, text, longDuration);
        if (mLastToast == null) {
            return;
        }
        mLastToast.setGravity(Gravity.TOP, 0, 0);
        mLastToast.show();
    }

    @Override
    public void onCreateContextMenu(ContextMenu menu, View v, ContextMenuInfo menuInfo) {
        mPopupCtrl.onCreateContextMenu(menu, v, menuInfo);
        tintContextMenu();
    }

    /** Hook system menu to show context menu instead. */
    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        TerminalView tv = getTerminalView();
        if (tv != null)
        {
            tv.showContextMenu();
        }
        return false;
    }

    @Override
    public boolean onContextItemSelected(MenuItem item) {
        return mPopupCtrl.onContextItemSelected(item);
    }

    /**
     * Ensure the long-press context menu follows the active Termux:Style colour scheme. The menu is
     * a framework popup themed by the activity context, which now carries the scheme via
     * {@code wrapActivityTheme} (see {@link #attachBaseContext}) — so it is inflated in the scheme
     * from the first frame. This method is kept only as a last-resort safety net for paths the theme
     * overlay does not reach (it runs synchronously, before the popup is drawn, so never repaints).
     */
    private void tintContextMenu() {
        TermuxColorSchemeManager csm = mColorSchemeManager;
        int schemeBg = csm.getSchemeBackground();
        int schemeFg = csm.getSchemeForeground();
        int dividerColor = csm.getDividerColor();
        int dividerHeight = Math.max(1, Math.round(getResources().getDisplayMetrics().density));

        View source = getTerminalView();
        applyContextMenuTint(source, csm, schemeBg, schemeFg, dividerColor, dividerHeight);
    }

    /** Apply the scheme colours to the context-menu popup, with a graceful fallback path. */
    private void applyContextMenuTint(@NonNull View source, @NonNull TermuxColorSchemeManager csm,
                                      int schemeBg, int schemeFg, int dividerColor, int dividerHeight) {
        android.widget.ListView listView = findContextMenuListView(source);
        if (listView != null) {
            tintContextMenuList(listView, schemeBg, schemeFg, dividerColor, dividerHeight, csm);
            return;
        }

        // Fallback: paint whatever popup view we can resolve (covers AppCompat PopupWindow path).
        View menuView = findContextMenuPopupView(source);
        if (menuView instanceof android.widget.ListView) {
            android.widget.ListView lv = (android.widget.ListView) menuView;
            tintContextMenuList(lv, schemeBg, schemeFg, dividerColor, dividerHeight, csm);
        } else if (menuView != null) {
            menuView.setBackgroundColor(schemeBg);
            tintViewTreeText(menuView, schemeFg);
        }
        // Last-resort fallback: set the popup window's background drawable directly.
        setContextMenuPopupBackground(source, schemeBg);
    }

    /** Tint a context-menu {@link ListView}: background, divider, selector, and every item's text. */
    private void tintContextMenuList(@NonNull android.widget.ListView listView, int schemeBg,
                                     int schemeFg, int dividerColor, int dividerHeight,
                                     @NonNull TermuxColorSchemeManager csm) {
        listView.setBackgroundColor(schemeBg);
        listView.setDivider(new android.graphics.drawable.ColorDrawable(dividerColor));
        listView.setDividerHeight(dividerHeight);
        listView.setSelector(makeHighlightSelector(csm));
        // Tint both the whole tree and each visible item's title TextView explicitly (the menu
        // item title lives in a TextView whose colour the theme may re-assert on bind).
        tintViewTreeText(listView, schemeFg);
        for (int i = 0; i < listView.getChildCount(); i++) {
            View item = listView.getChildAt(i);
            if (item == null) {
                continue;
            }
            TextView title = item.findViewById(android.R.id.title);
            if (title != null) {
                title.setTextColor(schemeFg);
            }
            tintViewTreeText(item, schemeFg);
        }
    }

    /** Recursively paint every {@link TextView} under {@code root} with {@code color}. */
    private static void tintViewTreeText(@NonNull View root, int color) {
        if (root instanceof TextView) {
            ((TextView) root).setTextColor(color);
        }
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                tintViewTreeText(group.getChildAt(i), color);
            }
        }
    }

    /** Build a single-colour pressed/selected selector for list highlights. */
    @NonNull
    private static StateListDrawable makeHighlightSelector(@NonNull TermuxColorSchemeManager csm) {
        int fg = csm.getSchemeForeground();
        int highlight = Color.argb(0x26,
                Color.red(fg), Color.green(fg), Color.blue(fg)); // scheme fg @15%
        return makeHighlightSelector(highlight);
    }

    /** Build a single-colour pressed/selected selector from an explicit colour. */
    @NonNull
    private static StateListDrawable makeHighlightSelector(int highlight) {
        StateListDrawable selector = new StateListDrawable();
        selector.addState(new int[]{android.R.attr.state_pressed}, new ColorDrawable(highlight));
        selector.addState(new int[]{android.R.attr.state_selected}, new ColorDrawable(highlight));
        selector.addState(new int[]{}, new ColorDrawable(0));
        return selector;
    }

    /**
     * Locate the context-menu {@link android.widget.ListView} via reflection on the framework /
     * AppCompat helper that {@link View#showContextMenu()} creates. Returns it, or {@code null} if it
     * cannot be resolved on this Android version.
     */
    private static android.widget.ListView findContextMenuListView(@NonNull View source) {
        Object helper = getContextMenuHelper(source);
        if (helper == null) {
            return null;
        }
        // Framework path: MenuDialogHelper.getDialog() -> AlertDialog list view.
        Object dialog = invokeContextMenuGetDialog(helper);
        if (dialog instanceof android.app.Dialog) {
            android.view.View list = ((android.app.Dialog) dialog)
                    .findViewById(android.R.id.list);
            if (list instanceof android.widget.ListView) {
                return (android.widget.ListView) list;
            }
        }
        // AppCompat path: MenuPopupHelper.mMenuView is the ListView.
        try {
            java.lang.reflect.Field menuViewField = helper.getClass().getDeclaredField("mMenuView");
            menuViewField.setAccessible(true);
            Object menuView = menuViewField.get(helper);
            if (menuView instanceof android.widget.ListView) {
                return (android.widget.ListView) menuView;
            }
        } catch (Exception ignored) {
            // Ignored.
        }
        return null;
    }

    /**
     * Locate the context-menu popup view via reflection on the framework / AppCompat helper that
     * {@link View#showContextMenu()} creates. Returns the popup's root view, or {@code null} if it
     * cannot be resolved on this Android version.
     */
    private static View findContextMenuPopupView(@NonNull View source) {
        Object helper = getContextMenuHelper(source);
        if (helper == null) {
            return null;
        }
        // Framework path: MenuDialogHelper.getDialog() -> AlertDialog whose content view is the menu.
        Object dialog = invokeContextMenuGetDialog(helper);
        if (dialog instanceof android.app.Dialog) {
            return ((android.app.Dialog) dialog).getWindow().getDecorView();
        }
        // AppCompat path: MenuPopupHelper.mPopup (PopupWindow) with mPopupView.
        Object popupWindow = getContextMenuPopupWindow(helper);
        if (popupWindow instanceof android.widget.PopupWindow) {
            return (View) ((android.widget.PopupWindow) popupWindow).getContentView();
        }
        return null;
    }

    /** Reflect the {@link View#showContextMenu()} helper ({@code mContextMenuHelper}) off a view. */
    private static Object getContextMenuHelper(@NonNull View source) {
        try {
            java.lang.reflect.Field helperField = android.view.View.class
                    .getDeclaredField("mContextMenuHelper");
            helperField.setAccessible(true);
            return helperField.get(source);
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Invoke the helper's {@code getDialog()}, or null when absent or the call failed. */
    private static Object invokeContextMenuGetDialog(@NonNull Object helper) {
        try {
            java.lang.reflect.Method getDialog = helper.getClass().getMethod("getDialog");
            return getDialog.invoke(helper);
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Reflect the helper's {@code mPopup} ({@code PopupWindow}), or null when absent/failed. */
    private static Object getContextMenuPopupWindow(@NonNull Object helper) {
        try {
            java.lang.reflect.Field popupField = helper.getClass().getDeclaredField("mPopup");
            popupField.setAccessible(true);
            return popupField.get(helper);
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Last-resort fallback: paint the popup window's background drawable directly. */
    private static void setContextMenuPopupBackground(@NonNull View source, int schemeBg) {
        Object helper = getContextMenuHelper(source);
        if (helper == null) {
            return;
        }
        Object popupWindow = getContextMenuPopupWindow(helper);
        if (popupWindow instanceof android.widget.PopupWindow) {
            ((android.widget.PopupWindow) popupWindow)
                    .setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(schemeBg));
        }
    }

    @Override
    public void toggleKeepScreenOn() {
        TerminalView terminalView = getTerminalView();
        if (terminalView == null) {
            return;
        }
        if (terminalView.getKeepScreenOn()) {
            terminalView.setKeepScreenOn(false);
            mPreferences.setKeepScreenOn(false);
        } else {
            terminalView.setKeepScreenOn(true);
            mPreferences.setKeepScreenOn(true);
        }
    }

    @Override
    public boolean isKeepScreenOn() {
        TerminalView terminalView = getTerminalView();
        return terminalView != null && terminalView.getKeepScreenOn();
    }

    @Override
    public void setKeepScreenOn(boolean keepOn) {
        TerminalView terminalView = getTerminalView();
        if (terminalView != null) {
            terminalView.setKeepScreenOn(keepOn);
        }
    }

    @Override
    public void showUrlSelection() {
        if (mTermuxTerminalViewClient != null) {
            mTermuxTerminalViewClient.showUrlSelection();
        }
    }

    @Override
    public void shareSessionTranscript() {
        if (mTermuxTerminalViewClient != null) {
            mTermuxTerminalViewClient.shareSessionTranscript();
        }
    }

    @Override
    public void shareSelectedText() {
        if (mTermuxTerminalViewClient != null) {
            mTermuxTerminalViewClient.shareSelectedText();
        }
    }

    @Override
    public void reportIssueFromTranscript() {
        // Must go through the view client: it builds the ReportInfo (transcript + debug info) that
        // ReportActivity requires. Starting ReportActivity with a bare intent makes it call
        // finish() in updateUI() (mBundle == null), so the window only flashes and closes.
        if (mTermuxTerminalViewClient != null) {
            mTermuxTerminalViewClient.reportIssueFromTranscript();
        }
    }

    @Override
    public void startHelpActivity() {
        ActivityUtils.startActivity(this, new Intent(this, HelpActivity.class));
    }

    @Override
    public void startSettingsActivity() {
        ActivityUtils.startActivity(this, TermuxActivityUtils.newSettingsIntent(this));
    }

    @Override
    public void startFontImport() {
        final Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        try {
            startActivityForResult(intent, REQUEST_IMPORT_FONT);
        } catch (ActivityNotFoundException e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "No system document picker available", e);
            ToastUtils.showToast(this, getString(R.string.msg_font_import_failed), true);
        }
    }

    /** @return the label for the bubble notification, falling back to the app name. */
    @NonNull
    private CharSequence bubbleNotificationTitle(@Nullable TerminalSession session) {
        String title = session != null ? session.getTitle() : null;
        if (title == null || title.trim().isEmpty()) {
            title = getString(R.string.application_name);
        }
        return title;
    }

    /**
     * Apply this window's rotation mode: the user's screen-orientation choice for the full-screen
     * window, no preference at all for the bubble. The rule lives in
     * {@link TermuxActivityUtils#applyScreenOrientation(Activity)} because it is shared with every
     * other screen the bubble can show.
     */
    private void applyWindowOrientation() {
        TermuxActivityUtils.applyScreenOrientation(this);
    }

    /**
     * Whether this instance is the bubble's window rather than the app's full-screen one.
     *
     * <p>{@link com.termux.app.bubble.TermuxBubbleActivity} overrides this, and it matters because
     * the bubble is a second instance of this very class: the lifecycle callbacks below therefore run
     * twice with opposite meanings. The bubble resuming is not "the user came back to the app", and
     * the bubble going to the background must not open another bubble.
     *
     * <p>Public rather than protected because it is not only subclass code that needs the answer:
     * {@link com.termux.app.terminal.TermuxTerminalViewClient} (a different package) asks it to
     * decide whether this window may pull up the IME on its own.
     */
    public boolean isBubbleWindow() {
        return false;
    }

    /**
     * Decide, at {@link #onStop()}, whether the app just went to the background by the user's choice.
     *
     * <p>The decision cannot be made in {@link #onUserLeaveHint()}, where the platform reports that
     * choice, because the hint arrives too early to be interpreted. {@code onUserLeaveHint} is
     * delivered inside the pause transaction, and for a transition between two of this app's own
     * activities the platform puts the pause and the launch of the next screen in one batch — the
     * hint therefore runs before that next screen exists, so at that moment an in-app transition is
     * indistinguishable from a trip to the launcher. Measured: with the bubble opened straight from
     * the hint, launching {@code SettingsActivity} from the terminal already produced a bubble, with
     * no Home press anywhere in the sequence.
     *
     * <p>By {@code onStop} the batch has run, and the question "did the user leave the app, or did
     * the app put another of its own screens in front of this one?" is answered by
     * {@link TermuxApplication#getStartedActivityCount()}: after this window has stopped, a non-zero
     * count means one of our own activities is on screen, so the app is still in the foreground and a
     * bubble would be wrong.
     *
     * <p>Requiring the hint at all is what keeps a screen-off from opening a bubble: the platform
     * does not call {@code onUserLeaveHint} when the display turns off, and {@code onStop} alone
     * cannot tell that case apart from leaving the app.
     */
    private void maybeAutoOpenBubbleAfterStop() {
        final boolean userLeft = mUserLeaveHintSeen;
        // Consume it: it describes this stop and nothing later.
        mUserLeaveHintSeen = false;

        // Screen off / lock / our own screen taking over: no hint, or another window of ours is up.
        if (!userLeft) {
            return;
        }

        final int startedActivities = TermuxApplication.getStartedActivityCount();
        // Logged at info level because this is the only place the two indistinguishable-looking
        // stops (leaving the app vs. the app opening one of its own screens) can be told apart in a
        // bug report, and it fires only on a user-initiated leave.
        Logger.logInfo(LOG_TAG, "User left this window, other started activities: " + startedActivities);
        if (startedActivities > 0) {
            return;
        }

        // Rotation and similar: this stop is not a departure, the window is being rebuilt.
        if (isChangingConfigurations()) {
            return;
        }

        maybeAutoOpenBubbleOnBackground();
    }

    /**
     * Open the bubble when the user leaves the app, if that is switched on.
     *
     * <p>Called from {@link #maybeAutoOpenBubbleAfterStop()} — the reasoning for that timing, and for
     * why {@link #onUserLeaveHint()} alone cannot be trusted to mean "the user left the app", is
     * there. {@link #onStop()} is not usable on its own either: it also fires for a screen-off and
     * for a rotation.
     *
     * <p>Each guard below is load-bearing; removing one re-opens the failure it was added for.
     */
    private void maybeAutoOpenBubbleOnBackground() {
        // The bubble is this same class. Without this, leaving the bubble would open another one.
        if (isBubbleWindow()) {
            return;
        }

        // The user is closing this window, not leaving it. Pressing Back to finish the activity also
        // routes through here on some versions, and floating a bubble over the launcher the user
        // just backed out to would be absurd.
        if (isFinishing()) {
            return;
        }

        if (!isBubbleAutoEnabled()) {
            return;
        }

        // If bubbles are switched off for the app, posting would leave an ordinary notification
        // behind on every trip to the background — noise with nothing to show for it.
        if (!TermuxBubbleManager.areBubblesAvailable(this)) {
            return;
        }

        // Nothing to show. Opening a bubble here would spawn a shell just to have something on
        // screen, so leaving the app with no sessions at all does nothing.
        final TermuxService service = getTermuxService();
        if (service == null || service.isTermuxSessionsEmpty()) {
            return;
        }

        // Already posted: re-posting refreshes the notification, but it also re-asserts
        // setAutoExpandBubble(true), which would un-collapse a bubble collapsed on purpose.
        if (TermuxBubbleManager.isBubblePosted(this)) {
            return;
        }

        TermuxBubbleManager.showBubble(this, bubbleNotificationTitle(getCurrentSession()));
    }

    /**
     * Remove the bubble when the full-screen window comes back to the front.
     *
     * <p>Deliberately NOT gated on the {@code bubble-on-background} preference, even though the
     * opening half is. A floating window and the app's own full-screen window showing the same
     * session at the same time is a state with no use: the bubble covers part of the screen, the
     * terminal is on screen twice, and whichever of the two was touched last owns the pty size
     * ({@link #reassertTerminalViewSize()}). So coming back to the app takes the bubble down
     * whoever opened it — the automatic path or the notification's button. The preference decides
     * only whether a bubble appears *by itself*; it does not decide whether one is allowed to
     * outlive the app being in front.
     *
     * <p>The user can always get it back: the notification's "bubble" button is there whenever no
     * bubble is posted.
     */
    private void maybeAutoHideBubbleOnForeground() {
        // The bubble resuming is not the app returning to the foreground.
        if (isBubbleWindow()) {
            return;
        }
        // A styling reload rebuilds this window, so the resume that follows is that rebuild rather
        // than a return from the background, and the bubble has to survive it. Only this window
        // consumes the flag: the bubble's own resume returned above.
        if (mResumeIsStylingRebuild) {
            mResumeIsStylingRebuild = false;
            return;
        }
        TermuxBubbleManager.cancel(this);
    }

    private boolean isBubbleAutoEnabled() {
        TermuxAppSharedPreferences prefs = getPreferences();
        return prefs != null && prefs.isBubbleOnBackgroundEnabled();
    }

    /**
     * Re-publish this window's terminal geometry to the current session's pty.
     *
     * <p>A session can be displayed by two windows at once — this activity and
     * {@link com.termux.app.bubble.TermuxBubbleActivity}, a second instance of this same class — and
     * a window returning to the front is normally still laid out at its previous size, so nothing
     * else re-reports it. {@link TerminalView#reassertSessionSize()}.
     *
     * <p>Covers a session no page of this window has bound. The bound ones are covered by
     * {@code SessionPagerManager.setWindowInFront(true)} just above.
     */
    private void reassertTerminalViewSize() {
        TerminalView terminalView = getTerminalView();
        if (terminalView != null) {
            terminalView.reassertSessionSize();
        }
    }

    @Override
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();

        // Only a note that the user chose to leave; the decision is taken in onStop(). See
        // maybeAutoOpenBubbleAfterStop() for why acting here opens a bubble on our own transitions.
        mUserLeaveHintSeen = true;
    }

    /**
     * For processes to access primary external storage (/sdcard, /storage/emulated/0, ~/storage/shared),
     * termux needs to be granted legacy WRITE_EXTERNAL_STORAGE or MANAGE_EXTERNAL_STORAGE permissions
     * if targeting targetSdkVersion 30 (android 11) and running on sdk 30 (android 11) and higher.
     */
    public void requestStoragePermission(boolean isPermissionCallback) {
        // Must run on the UI thread: PermissionUtils.requestPermissions() ends up calling
        // Activity.requestPermissions(), which is a no-op / throws off the UI thread on Android 11+,
        // so the permission dialog would never appear. All callers (onReceive, onActivityResult,
        // onRequestPermissionsResult) already run on the UI thread, so no threading is needed here.
        // Do not ask for permission again
        int requestCode = isPermissionCallback ? -1 : PermissionUtils.REQUEST_GRANT_STORAGE_PERMISSION;

        // If permission is granted, then also setup storage symlinks.
        if(PermissionUtils.checkAndRequestLegacyOrManageExternalStoragePermission(
            TermuxActivity.this, requestCode, !isPermissionCallback)) {
            if (isPermissionCallback)
            {
                Logger.logInfoAndShowToast(TermuxActivity.this, LOG_TAG,
                    getString(com.termux.shared.R.string.msg_storage_permission_granted_on_request));
            }

            // Create the storage symlinks off the UI thread (native symlink calls).
            new Thread(() -> TermuxInstaller.setupStorageSymlinks(TermuxActivity.this)).start();
        } else {
            if (isPermissionCallback)
            {
                Logger.logInfoAndShowToast(TermuxActivity.this, LOG_TAG,
                    getString(com.termux.shared.R.string.msg_storage_permission_not_granted_on_request));
            }
        }
    }

    public static final int REQUEST_BOOTSTRAP_SETUP = 2001;
    public static final int REQUEST_IMPORT_FONT = 2006;

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        Logger.logVerbose(LOG_TAG, "onActivityResult: requestCode: " + requestCode + ", resultCode: "  + resultCode + ", data: "  + IntentUtils.getIntentString(data));
        if (requestCode == AttachmentPicker.REQUEST_PICK_FILES
            || requestCode == AttachmentPicker.REQUEST_PICK_DIRECTORY) {
            if (resultCode == RESULT_OK && data != null) {
                handleAttachmentPickerResult(data,
                    requestCode == AttachmentPicker.REQUEST_PICK_DIRECTORY);
            }
        } else if (requestCode == PermissionUtils.REQUEST_GRANT_STORAGE_PERMISSION) {
            requestStoragePermission(true);
        } else if (requestCode == REQUEST_BOOTSTRAP_SETUP) {
            if (resultCode == RESULT_OK && TermuxInstaller.isBootstrapInstalled(this)) {
                recreate();
            } else {
                finish();
            }
        } else if (requestCode == REQUEST_IMPORT_FONT) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                final String imported = FontUtils.importFont(this, data.getData());
                if (imported != null && FontUtils.applyStylingFont(this, imported)) {
                    TermuxActivityUtils.updateTermuxActivityStyling(this, false);
                    showToast(getString(R.string.msg_terminal_font_applied), true);
                } else {
                    ToastUtils.showToast(this, getString(R.string.msg_font_import_failed), true);
                }
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        Logger.logVerbose(LOG_TAG, "onRequestPermissionsResult: requestCode: " + requestCode + ", permissions: "  + Arrays.toString(permissions) + ", grantResults: "  + Arrays.toString(grantResults));
        if (requestCode == PermissionUtils.REQUEST_GRANT_STORAGE_PERMISSION) {
            requestStoragePermission(true);
        }
    }

    public ExtraKeysView getExtraKeysView() {
        return mExtraKeysView;
    }

    public TermuxTerminalExtraKeys getTermuxTerminalExtraKeys() {
        return mTermuxTerminalExtraKeys;
    }

    public void setExtraKeysView(ExtraKeysView extraKeysView) {
        mExtraKeysView = extraKeysView;
        applyExtraKeysSpecialButtonMode();
    }

    /**
     * Apply the {@link TermuxPropertyConstants#KEY_EXTRA_KEYS_SPECIAL_BUTTON_MODE} property to the
     * {@link ExtraKeysView} so that special buttons (CTRL, ALT, SHIFT, FN) behave in sticky (latching)
     * or hold (active while pressed) mode.
     */
    private void applyExtraKeysSpecialButtonMode() {
        if (mExtraKeysView == null || mProperties == null) {
            return;
        }
        String mode = (String) mProperties.getInternalPropertyValue(
            TermuxPropertyConstants.KEY_EXTRA_KEYS_SPECIAL_BUTTON_MODE, true);
        ExtraKeysView.SpecialButtonMode buttonMode;
        if (TermuxPropertyConstants.IVALUE_EXTRA_KEYS_SPECIAL_BUTTON_MODE_HOLD.equals(mode))
        {
            buttonMode = ExtraKeysView.SpecialButtonMode.HOLD;
        }
        else
        {
            buttonMode = ExtraKeysView.SpecialButtonMode.STICKY;
        }
        mExtraKeysView.setSpecialButtonMode(buttonMode);
    }

    public LinearLayout getTerminalToolbarContainer() {
        return (LinearLayout) findViewById(R.id.terminal_toolbar_container);
    }

    public float getTerminalToolbarDefaultHeight() {
        return mTerminalToolbarDefaultHeight;
    }

    /**
     * Sync the pager adapter and tab strip with the live session list.
     * No-arg overload — delegates to the session-target version with null ("keep the current page").
     */
    public void termuxSessionListNotifyUpdated() {
        termuxSessionListNotifyUpdated(null);
    }

    /**
     * Sync the pager adapter and tab strip with the live session list.
     *
     * @param target The session that must become active after the update — chosen by the caller
     *               <b>before</b> a removal, and resolved to its position in the <b>new</b> list
     *               afterwards. null for non-removal updates, which keep the current session.
     */
    public void termuxSessionListNotifyUpdated(@Nullable TerminalSession target) {
        // Pager sync lives in SessionPagerManager. updateTabs() runs first so scrollStripToEnd()
        // arms mEndScrollActive before the pager's setCurrentItem(false) fires onScrollFinished —
        // otherwise snapToTabCenter() re-centers the new tab just before the end-scroll (jerky
        // "double movement" on tab creation). Correctness no longer depends on that order:
        // getCurrentSession() resolves a live session and the pager re-highlights the landed tab.
        if (mTermuxSessionTabsController != null && mServiceConnectionManager.getTermuxService() != null) {
            mTermuxSessionTabsController.updateTabs(mServiceConnectionManager.getTermuxService().getTermuxSessions(), target);
        }

        if (mSessionPagerManager != null)
        {
            mSessionPagerManager.termuxSessionListNotifyUpdated(target);
        }

        if (mSessionOverviewController != null)
        {
            mSessionOverviewController.onSessionsChanged();
        }

        // Keep the open-tabs snapshot fresh while sessions are alive, so a later
        // exit (e.g. the notification's Exit action, which kills sessions before
        // onStop runs) still leaves a snapshot to restore on next launch.
        saveSessionSnapshot();
    }

    public boolean isVisible() {
        return mIsVisible;
    }

    /**
     * Publish this window's focus and visibility to the terminal layer.
     * {@link TermuxTerminalNotificationDispatcher} matches a program's {@code o} occasions against it
     * (static: the service client that posts notifications has no window of its own), and DECSET 1004
     * reporting keys "only notify when blurred" off it.
     */
    private void publishTerminalWindowState(boolean focused) {
        final boolean visible = mIsVisible && !mIsPaused;
        TermuxTerminalNotificationDispatcher.setWindowState(focused, visible);
        if (visible) {
            publishVisibleTerminalSession(getCurrentSession());
        } else {
            TermuxTerminalNotificationDispatcher.clearVisibleSession(this);
        }
        // Every session, not just the visible one: a background tab's program can be the one asking.
        for (TerminalSession session : orderedTerminalSessions()) {
            session.setTerminalFocused(focused);
        }
    }

    /**
     * Publish which session this window currently displays, so an OSC 133 notification is
     * suppressed only for the terminal the user is actually looking at. A null session clears
     * the window's entry; a paused or stopped window never holds one.
     */
    public void publishVisibleTerminalSession(@Nullable TerminalSession session) {
        if (!mIsVisible || mIsPaused) {
            TermuxTerminalNotificationDispatcher.clearVisibleSession(this);
            return;
        }
        TermuxTerminalNotificationDispatcher.setVisibleSession(this,
            session != null ? session.mHandle : null);
    }

    public boolean isOnResumeAfterOnCreate() {
        return mIsOnResumeAfterOnCreate;
    }

    /**
     * Switch to the session named by {@link TermuxConstants#EXTRA_TERMINAL_SESSION_HANDLE}.
     *
     * <p>In the base class, not the notification's activity, so a tap and a bubble expand behave the
     * same. The handle is consumed once honoured, so a later return to a still-open window does not
     * yank the view away from the tab the user moved to. A dead session is left alone: its
     * notification outlives it, and moving the user would be worse than staying put.
     */
    protected void applyRequestedSession() {
        if (mRequestedSessionHandle == null) {
            return;
        }
        SessionPagerManager pager = getSessionPagerManager();
        if (pager == null) {
            return;
        }
        TermuxService service = getTermuxService();
        if (service == null) {
            return;
        } // still binding; onStart will come back

        TerminalSession session = service.getTerminalSessionForHandle(mRequestedSessionHandle);
        if (session == null) {
            Logger.logDebug(LOG_TAG, "Target session " + mRequestedSessionHandle + " is gone; staying put");
            mRequestedSessionHandle = null;
            return;
        }
        if (pager.selectSession(session)) {
            mRequestedSessionHandle = null;
        }
    }

    /**
     * {@code singleTask}: a tap on a notification while Termux is already running arrives here rather
     * than through {@code onCreate} — the case that matters, since a notification means backgrounded.
     */
    @Override
    protected void onNewIntent(@NonNull Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        readRequestedSessionFromIntent();
        // The window is already up, so no following onStart will consume the handle.
        applyRequestedSession();
    }

    /**
     * Take the session to show from {@link TermuxConstants#EXTRA_TERMINAL_SESSION_HANDLE}.
     *
     * <p>The bubble window falls back to the last notified session: it is one shared window over
     * every session, so it has none of its own. The full-screen window does not fall back.
     */
    private void readRequestedSessionFromIntent() {
        if (getIntent() == null) {
            return;
        }
        String handle = getIntent().getStringExtra(TermuxConstants.EXTRA_TERMINAL_SESSION_HANDLE);
        if (handle == null && isBubbleWindow()) {
            handle = TermuxBubbleManager.lastNotifiedSession();
        }
        if (handle != null && !handle.trim().isEmpty()) {
            mRequestedSessionHandle = handle;
        }
    }

    public boolean isActivityRecreated() {
        return mIsActivityRecreated;
    }

    public TermuxService getTermuxService() {
        return mServiceConnectionManager != null ? mServiceConnectionManager.getTermuxService() : null;
    }

    /**
     * Re-evaluate the OSC 133 tab prefix rules against every session. A changed flag repaints
     * the tab, overview and scrollbar marks through the session client callback.
     */
    public void refreshOsc133Filters() {
        TermuxService service = getTermuxService();
        if (service != null) {
            service.refreshOsc133Filters();
        }
    }

    /** Restore open sessions from snapshot, if enabled. */
    public boolean restoreSessionSnapshot() {
        return mSessionSnapshotManager.restoreSessionSnapshot();
    }

    /**
     * Remove and return the VT snapshot tokens for freshly restored sessions, in list order.
     * Returns {@code null} when the snapshot carried no VT state for any of them.
     */
    @Nullable
    public String[] consumeStateRestoreTokens(@NonNull List<TermuxSession> sessions) {
        return mSessionSnapshotManager.consumeStateRestoreTokens(sessions);
    }

    /** Per-session text input state (content, visibility, focus, caret). */
    @NonNull
    public SessionUiStateStore getTextInputState() {
        return mTextInputState;
    }

    public TerminalView getTerminalView() {
        return mTerminalView;
    }

    /**
     * Re-point the active TerminalView pointer without any UI refresh. Safe to run in the fast
     * landing phase (e.g. onPageSelected at the start of a settle): it only detaches/attaches the
     * screen-update listener and writes the field.
     */
    public void setTerminalViewPointer(@Nullable TerminalView view) {
        // Remove listener from old view to avoid leaks
        if (mTerminalView != null) {
            mTerminalView.setOnScreenUpdateListener(null);
        }
        mTerminalView = view;
        if (view != null) {
            // Guard inside updateFloatingButtonMargin() keys off the pager's own scroll state (not
            // mTerminalPageSwitchInProgress, which drops one frame after onPageSelected): mid-settle
            // terminal output must not overwrite the interpolated margin (button used to tremble).
            view.setOnScreenUpdateListener(() -> {
                updateFloatingButtonMargin();
                if (mTabPanelOverlayController != null) {
                    mTabPanelOverlayController.onTerminalScreenUpdated();
                }
            });
        }
    }

    /**
     * Refresh UI derived from the active TerminalView. Main thread only; the pager landing path
     * calls this after the switch settles on IDLE.
     */
    public void refreshTerminalViewUi() {
        // No-op while the pager still scrolls — IDLE-time refresh from SessionPagerManager wins.
        if (mTerminalView != null) {
            updateFloatingButtonMargin();
        }
        // The status-bar band follows the selected session, not the one that just went off screen.
        updateWindowProgress();
    }

    public void setTerminalView(@Nullable TerminalView view) {
        setTerminalViewPointer(view);
        refreshTerminalViewUi();
    }

    /**
     * Live {@link TerminalView} of the active pager page (falls back to {@link #getTerminalView()}).
     * Needed when the cached pointer is not yet refreshed — e.g. extra-key input right after the
     * first session is added (no {@code onPageSelected} for page 0) — so the action is not dropped.
     */
    @Nullable
    public TerminalView getActiveTerminalView() {
        if (mSessionPagerManager != null) {
            return mSessionPagerManager.getActiveTerminalView();
        }
        if (mTerminalView != null) {
            return mTerminalView;
        }
        return null;
    }

    /**
     * Report every real terminal viewport size to the overview.
     *
     * <p>The overview reads each session's actual emulator grid. This callback keeps the
     * fallback reference grid current while an emulator is still missing, so it must follow the
     * current window rather than a remembered maximum. Both axes are compared because a
     * width-only split-screen resize changes the columns without changing the height; the last
     * size is cached to avoid re-entering the overview on layout passes that change nothing.</p>
     */
    private void trackTerminalViewportSize() {
        final TerminalView terminal = getActiveTerminalView();
        if (terminal == null) {
            return;
        }
        final int width = terminal.getWidth();
        final int height = terminal.getHeight();
        if (width <= 0 || height <= 0) {
            return;
        }
        if (width == mLastTerminalViewWidth && height == mLastTerminalViewHeight) {
            return;
        }
        mLastTerminalViewWidth = width;
        mLastTerminalViewHeight = height;

        // A window resize or IME transition changes the normal terminal grid. Refresh the
        // fallback and let the overview publish the new size to sessions that are out of date.
        if (mSessionOverviewController != null) {
            mSessionOverviewController.onTerminalViewportChanged();
        }
    }

    /**
     * Current normal terminal content viewport for the overview's glyph grid.
     *
     * <p>The pager is full-bleed, but {@code terminal-margin-*} are layout margins on each
     * page's {@link TerminalView}. The live terminal therefore lays out its glyph grid in
     * {@code pager size - margins}, not in the pager itself. Subtracting the margins here keeps
     * the overview's columns/rows, card aspect and preview bitmap on the same grid.</p>
     *
     * <p>The IME inset is added straight from the latest insets dispatch instead of a visibility
     * boolean: during a keyboard animation height and inset move together, so their sum is
     * stable, while a boolean threshold could report one frame of the compressed height with the
     * inset already gone. No height from an earlier window shape is involved.</p>
     *
     * @return packed {@code {width, height}}; both zero when no terminal viewport is measurable
     */
    public int[] getTerminalContentViewportForOverview() {
        // The pager knows the new window shape before the active page has been re-laid out
        // (rotation, page swap, IME transition). Its margins are configured independently of
        // the current page, so this path works even when the active TerminalView is absent.
        final android.view.View pager = getTerminalPager();
        final int pagerWidth = pager != null ? pager.getWidth() : 0;
        final int pagerHeight = pager != null ? pager.getHeight() : 0;
        if (pagerWidth > 0 && pagerHeight > 0) {
            final int[] margins = getTerminalMarginsPxForOverview();
            final int[] content = TerminalContentViewport.fromPager(
                    pagerWidth, pagerHeight,
                    margins[0], margins[1], margins[2], margins[3],
                    mLastImeBottomPx);
            if (content[0] > 0 && content[1] > 0) {
                return content;
            }
        }

        // A laid-out page already excludes the margins; it is the fallback when the pager has
        // not been measured yet or the margins leave no usable pager rectangle.
        final TerminalView terminal = getActiveTerminalView();
        if (terminal != null) {
            final int[] content = TerminalContentViewport.fromView(
                    terminal.getWidth(), terminal.getHeight(), mLastImeBottomPx);
            if (content[0] > 0 && content[1] > 0) {
                return content;
            }
        }
        return new int[]{0, 0};
    }

    /**
     * @return the terminal margins in pixels, left/top/right/bottom, exactly as the active page
     *         is laid out. Reading the page's {@link ViewGroup.MarginLayoutParams} keeps the
     *         overview correct after a density change, when the configured dp values have not
     *         been re-applied to already-bound pages yet. Falls back to the adapter's configured
     *         values when no page is bound.
     */
    public int[] getTerminalMarginsPxForOverview() {
        final TerminalView terminal = getActiveTerminalView();
        if (terminal != null
                && terminal.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
            final ViewGroup.MarginLayoutParams params =
                    (ViewGroup.MarginLayoutParams) terminal.getLayoutParams();
            return new int[]{
                    params.leftMargin, params.topMargin,
                    params.rightMargin, params.bottomMargin
            };
        }
        return mSessionPagerManager != null
                ? mSessionPagerManager.getTerminalMarginsPx()
                : new int[4];
    }

    /**
     * Current normal terminal content viewport height for the overview's window grid.
     *
     * @see #getTerminalContentViewportForOverview()
     */
    public int getTerminalViewportHeightForOverview() {
        return getTerminalContentViewportForOverview()[1];
    }

    /**
     * Current normal terminal content viewport width for the overview's window grid.
     *
     * @see #getTerminalContentViewportForOverview()
     */
    public int getTerminalViewportWidthForOverview() {
        return getTerminalContentViewportForOverview()[0];
    }

    public androidx.viewpager2.widget.ViewPager2 getTerminalPager() {
        return mSessionPagerManager != null ? mSessionPagerManager.getTerminalPager() : null;
    }

    public TermuxTerminalViewClient getTermuxTerminalViewClient() {
        return mTermuxTerminalViewClient;
    }

    public TermuxTerminalSessionActivityClient getTermuxTerminalSessionClient() {
        return mTermuxTerminalSessionActivityClient;
    }

    /**
     * @return the visited-directory history controller. Read by the right-swipe directory picker,
     *         which offers the newest entries as working directories for a new session.
     */
    public DirectoryHistoryController getDirectoryHistoryController() {
        return mDirectoryHistoryCtrl;
    }

    /**
     * @return the colour-scheme manager, whose derived colours (history text, highlight fill,
     *         separator) the right-swipe directory picker paints with, so the menu matches the
     *         existing directory-history popup.
     */
    public TermuxColorSchemeManager getTermuxColorSchemeManager() {
        return mColorSchemeManager;
    }

    public TermuxSessionTabsController getTermuxSessionTabsController() {
        return mTermuxSessionTabsController;
    }

    @Override
    public TabStripMetrics.Ops getTabsStripOps() {
        return mTermuxSessionTabsController != null ? mTermuxSessionTabsController.ops : null;
    }

    @Nullable public EditText getTerminalToolbarTextInput() {
        // Cached: this is the shared text-input field, inflated once with the
        // toolbar; the hot paths (session switch bind/save, pause capture) hit it
        // several times per switch and findViewById is a full view-tree traversal.
        // A failed lookup (toolbar not inflated yet) is NOT cached — the same
        // findViewById retry semantics as before, so init order is unaffected.
        if (mTerminalToolbarTextInput == null) {
            mTerminalToolbarTextInput = findViewById(R.id.terminal_toolbar_text_input);
        }
        return mTerminalToolbarTextInput;
    }

    @Nullable
    private EditText mTerminalToolbarTextInput;

    public TermuxColorSchemeManager getColorSchemeManager() {
        return mColorSchemeManager;
    }

    @Override
    public void finishActivity() {
        TermuxActivityUtils.finishActivityIfNotFinishing(this);
    }

    @Override
    public void recreateActivity() {
        this.recreate();
    }

    @Override
    public void showKillSessionDialog(@NonNull TerminalSession session) {
        if (session == null) {
            return;
        }

        final MaterialAlertDialogBuilder dialogBuilder = new MaterialAlertDialogBuilder(this);
        dialogBuilder.setIcon(android.R.drawable.ic_dialog_alert);
        dialogBuilder.setMessage(R.string.title_confirm_kill_process);
        dialogBuilder.setPositiveButton(android.R.string.yes, (dialog, id) -> {
            dialog.dismiss();
            session.finishIfRunning();
        });
        dialogBuilder.setNegativeButton(android.R.string.no, null);
        dialogBuilder.create().show();
    }

    @Override
    public void onResetTerminalSession(@NonNull TerminalSession session) {
        if (session == null) {
            return;
        }
        session.reset();
        showToast(getResources().getString(R.string.msg_terminal_reset), true);
        if (mTermuxTerminalSessionActivityClient != null)
        {
            mTermuxTerminalSessionActivityClient.onResetTerminalSession();
        }
    }

    /**
     * The session the user is currently on.
     *
     * <p>The pager manager is the single authority: it resolves the active index against the live
     * service list and falls back to the view cache only while the service is not ready. The
     * activity's {@link #mTerminalView} is a cache of the view for that session, not a second
     * source of truth — reading it first let a just-killed session survive a tab close. Once the
     * service is bound, an unresolved active session means there is no live session to return;
     * the stale view must not be consulted.
     */
    @Nullable
    public TerminalSession getCurrentSession() {
        if (mSessionPagerManager != null) {
            TerminalSession active = mSessionPagerManager.getActiveSession();
            if (active != null) {
                return active;
            }
            if (getTermuxService() != null) {
                return null;
            }
        }
        return mTerminalView != null ? mTerminalView.getCurrentSession() : null;
    }

    public TermuxAppSharedPreferences getPreferences() {
        return mPreferences;
    }

    public TermuxAppSharedProperties getProperties() {
        return mProperties;
    }

    /** Start one asynchronous VT snapshot capture per live session for this backgrounding. */
    private void requestStateSnapshotCapture() {
        if (mStateSnapshotCaptureRequested || mSessionSnapshotManager == null) {
            return;
        }
        mStateSnapshotCaptureRequested = true;
        mSessionSnapshotManager.captureStateSnapshots();
    }

    /**
     * Persist the open tabs snapshot; delegates to {@link TermuxSessionSnapshotManager}.
     * Debounced (P3-1): rapid structural updates (add/remove/rename) collapse into a single
     * write ~400ms later, so closing N tabs in a row (e.g. the notification's Exit action, which
     * kills sessions before onStop runs) costs one persist instead of N. Use
     * {@link #saveSessionSnapshotNow()} when the process may be stopped immediately.
     */
    public void saveSessionSnapshot() {
        mSnapshotDirty = true;
        mSnapshotHandler.removeCallbacks(mSaveSnapshotRunnable);
        mSnapshotHandler.postDelayed(mSaveSnapshotRunnable, 400);
    }

    /**
     * Persist the snapshot immediately, cancelling any pending debounced write. Used by
     * onStop()/onPause() so the data is guaranteed on disk before the process can be killed in
     * the background.
     */
    public void saveSessionSnapshotNow() {
        mSnapshotHandler.removeCallbacks(mSaveSnapshotRunnable);
        // Nothing changed since the debounced write landed — the on-disk snapshot is already
        // current, so skip the N /proc readlinks entirely (onStop runs inside the window that
        // QueuedWork.waitToFinish() blocks on the main thread).
        if (!mSnapshotDirty) {
            return;
        }
        mSnapshotDirty = false;
        mSessionSnapshotManager.saveSessionSnapshot();
    }

    /**
     * Called by the insets-based detection ({@link WindowInsetsCompat.Type#ime()}).
     * Stores the insets signal and re-evaluates combined visibility.
     */
    private void onImeInsetsChanged(boolean imeVisible) {
        mImeInsetsSeen = true;
        mImeVisibleFromInsets = imeVisible;
        reevaluateImeVisibility();
    }

    /**
     * Combines insets + visible-frame IME detection. On API 30+ with at least one insets
     * dispatch, insets is authoritative; the frame method is only a fallback (API &lt; 30 or
     * pre-first-dispatch). Not a plain OR: frame false positives (mid-resize frame at onPause,
     * multi-window half-height) poisoned the persisted keyboard intent and made the keyboard
     * pop back up on resume.
     */
    public boolean computeImeVisibility() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && mImeInsetsSeen) {
            return mImeVisibleFromInsets;
        }
        return mImeVisibleFromInsets
                || mImeDetector != null && mImeDetector.isImeVisible();
    }

    private boolean isImeTransitionInProgress(boolean imeVisible) {
        // A system-driven IME drop (NOT a user action) fires when the pager rebuild detaches
        // the served view: closing a tab, or the rebind right after creating one. Detection:
        // the window's focused view is null or not attached. In that state the intent must
        // NOT be recorded — the event belongs to the OLD session being torn down, but
        // getCurrentSession() already points at the LANDED one, so a "hidden" write here
        // clobbers the landed session's memory before its reconcile can restore it.
        View focusedNow = getCurrentFocus();
        boolean systemDrop = !imeVisible
                && (focusedNow == null || !focusedNow.isAttachedToWindow());
        // Not an honest user action to record/react to:
        //  - mIsPaused / mJustResumed: background or transient post-return insets;
        //  - mRestoringKeyboard / mPendingKeyboardRestore: restore path is still applying;
        //  - page switch / mSessionUiChurn: no IME churn mid-switch or create/close rebuild;
        //  - systemDrop: served view detached by close/create rebind — the HIDE belongs to
        //    the old session, but getCurrentSession() already points at the landed one, so
        //    recording "hidden" would clobber the landed session's keyboard memory.
        return isActivityTransitioning() || isUiTransitioning() || systemDrop;
    }

    private boolean isActivityTransitioning() {
        return mIsPaused || mJustResumed || mRestoringKeyboard || mPendingKeyboardRestore;
    }

    private boolean isUiTransitioning() {
        return isTerminalPageSwitchInProgress() || mSessionUiChurn
                || isSessionOverviewShowing() || isSessionOverviewRestoringFocus();
    }

    private void recordImeIntentIfHonest(boolean inTransition, boolean imeVisible) {
        if (inTransition) {
            return;
        }
        mTextInputState.setSoftKeyboardVisibleIntent(imeVisible);
        mTextInputState.setSoftKeyboardIntent(getCurrentSession(), imeVisible);
    }

    private boolean shouldCollapseTextInput(boolean inTransition, boolean wasVisible,
                                            boolean imeVisible) {
        boolean textInputShown = isTextInputVisible() || isTextInputPanelOnScreen();
        return !inTransition && wasVisible && !imeVisible && textInputShown
                && !mButtonTouchInProgress;
    }

    /** Recompute the IME visibility and fan out through {@link #onImeVisibilityChanged(boolean)}. */
    private void reevaluateImeVisibility() {
        onImeVisibilityChanged(computeImeVisibility());
    }

    /**
     * Shared reaction to IME visibility changes. Both detection methods converge
     * here after combination via {@link #reevaluateImeVisibility()}.
     */
    private void onImeVisibilityChanged(boolean imeVisible) {
        boolean wasVisible = mSoftKeyboardVisible;
        mSoftKeyboardVisible = imeVisible;

        if (imeVisible != wasVisible) {
            if (imeVisible) {
                // The IME genuinely came up (any source: toggle, tap, restore-show). Make sure
                // the window state allows it and drop any ALWAYS_HIDDEN set by a previous
                // resume-with-hidden-intent, otherwise later SHOW_IMPLICIT requests
                // (panel open, restore retry) would be silently ignored.
                KeyboardUtils.setSoftInputModeAdjustResize(this);
            }
            final boolean inTransition = isImeTransitionInProgress(imeVisible);
            // Record keyboard INTENT only in honest foreground states — global fallback plus
            // CURRENT session memory, so returning to a tab re-opens (or hides) its keyboard.
            recordImeIntentIfHonest(inTransition, imeVisible);
            if (shouldCollapseTextInput(inTransition, wasVisible, imeVisible)) {
                dismissAutoCompleteSuggestions();
                setTextInputVisible(false);
            }
        }

        // Runs even without a value change: a repeated signal is the only way to repair a view
        // left stale by a recreate or another writer.
        applyExtraKeysToKeyboardVisibility();

        // The overview may be waiting for this exact IME hand-off before it captures the
        // terminal frame. The controller ignores the callback unless that wait is active.
        if (mSessionOverviewController != null) {
            mSessionOverviewController.onImeVisibilityChangedForOverview(imeVisible);
        }
    }

    /**
     * Every touch this window receives, before any child view sees it.
     *
     * <p>Dismisses the input panel: a tap on the terminal, any press on the extra keys, anything
     * else on screen that is not the panel. A gesture on the terminal — a scroll, a selection, a
     * session swipe, a scrollbar-thumb drag — leaves it alone.</p>
     *
     * <p>A press on the input panel or one of its floating buttons also starts hiding the
     * transient over-terminal tab strip on touch-down, so using the panel does not leave the
     * strip up until its idle timer expires.</p>
     */
    @Override
    public boolean dispatchTouchEvent(@NonNull MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                beginPressTracking(event.getRawX(), event.getRawY());
                // Touching the input panel or one of its buttons means the user has moved on
                // from the transient over-terminal tab strip. Dismiss it now instead of leaving
                // it up until the idle timer expires; terminal and extra-key presses already
                // take the same path.
                if (mPressOnInputPanel) {
                    onTerminalInteraction();
                }
                break;
            case MotionEvent.ACTION_UP:
                if (pressMayDismissInputPanel(event.getRawX(), event.getRawY())) {
                    setTextInputVisible(false);
                }
                break;
            case MotionEvent.ACTION_CANCEL:
                // No release to judge: poison the press so nothing is decided from it.
                mPressKeepsPanel = true;
                break;
            default: break;
        }
        // Dispatch first: on ACTION_UP the extra-key button's click handler must still see that a
        // press is in progress, so a TOGGLE_INPUT_PANEL signal can use the state captured on
        // ACTION_DOWN instead of the state the auto-dismiss above just left behind.
        final boolean handled = super.dispatchTouchEvent(event);
        if (event.getActionMasked() == MotionEvent.ACTION_UP
                || event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
            mExtraKeysPressInProgress = false;
        }
        return handled;
    }

    /** Remember where the press went down and what it landed on; judged by that, not by the release. */
    private void beginPressTracking(float x, float y) {
        mPressRawX = x;
        mPressRawY = y;
        // The input panel and its floating controls are one surface: a press there keeps the
        // panel open and dismisses the over-terminal tab strip.
        mPressOnInputPanel = isTouchInside(getTextInputPanelContainer(), x, y)
            || isTouchInside(getFloatingButton(), x, y)
            || isTouchInside(mInputPanelActions, x, y);
        mPressKeepsPanel = mPressOnInputPanel
            || isTouchInside(getSessionTabsContainer(), x, y)
            // The overview covers the whole content area while open; a tap on it must not be
            // mistaken for a tap outside the input panel.
            || isTouchInside(mSessionOverviewController != null
                ? mSessionOverviewController.getView() : null, x, y);
        mPressOnTerminal = isTouchInside(getTerminalPager(), x, y);

        // The text input panel is dismissed on touch-up for any press outside its own controls,
        // including the extra-keys row. Capture its state before that happens: a toggle signal
        // bound to a bottom-row button must close the panel the user saw when the press began,
        // not reopen the one the auto-dismiss just closed.
        mExtraKeysPressInProgress = isTouchInside(getTerminalToolbarContainer(), x, y);
        if (mExtraKeysPressInProgress) {
            mExtraKeysPressPanelWasVisible = isTextInputVisible() || isTextInputPanelOnScreen();
        }
    }

    /** Whether the press being released dismisses the input panel. */
    private boolean pressMayDismissInputPanel(float releaseX, float releaseY) {
        // Nothing to dismiss, and closing it anyway would save the draft and pull focus off the
        // terminal on every press.
        if (!isTextInputVisible()) {
            return false;
        }
        if (mPressKeepsPanel) {
            return false;
        }
        // The extra keys and the window around them: any press, tap or gesture alike.
        if (!mPressOnTerminal) {
            return true;
        }
        // The scrollbar thumb, read before the terminal view's own ACTION_UP clears it.
        final TerminalView terminal = getActiveTerminalView();
        if (terminal != null && terminal.isScrollbarDragging()) {
            return false;
        }
        // Otherwise on the terminal: a tap dismisses, a gesture does not.
        return pressIsTap(releaseX, releaseY);
    }

    /** Whether the press stayed within the touch slop, i.e. is a tap rather than a swipe or a drag. */
    private boolean pressIsTap(float releaseX, float releaseY) {
        final int slop = touchSlopPx();
        return Math.abs(releaseX - mPressRawX) <= slop && Math.abs(releaseY - mPressRawY) <= slop;
    }

    private int touchSlopPx() {
        if (mTouchSlopPx <= 0) {
            mTouchSlopPx = ViewConfiguration.get(this).getScaledTouchSlop();
        }
        return mTouchSlopPx;
    }

    private View getTextInputPanelContainer() {
        if (mTextInputPanelContainer == null) {
            mTextInputPanelContainer = findViewById(R.id.terminal_toolbar_text_input_container);
        }
        return mTextInputPanelContainer;
    }

    private ViewGroup getSessionTabsContainer() {
        if (mSessionTabsContainer == null) {
            mSessionTabsContainer = findViewById(R.id.session_tabs_container);
        }
        return mSessionTabsContainer;
    }

    private boolean isTouchInside(@Nullable View view, float x, float y) {
        if (view == null || view.getVisibility() != View.VISIBLE) {
            return false;
        }
        view.getLocationOnScreen(mScreenLocation);
        return x >= mScreenLocation[0] && x < mScreenLocation[0] + view.getWidth()
            && y >= mScreenLocation[1] && y < mScreenLocation[1] + view.getHeight();
    }

    /**
     * Applies the preferences, the real IME state and the input panel state to the toolbar and the
     * extra-keys view. Every path that changes one of those inputs calls this method.
     *
     * <p>Takes the panel state explicitly for callers that have not written it to the per-session
     * store yet (see {@link #setTextInputVisible(boolean)}).
     */
    private void applyExtraKeysToKeyboardVisibility(boolean inputPanelVisible) {
        applyExtraKeysToKeyboardVisibility(inputPanelVisible, null);
    }

    /**
     * Applies the policy with the panel's current per-session visibility. Bubble cold starts call
     * this directly because no IME transition follows there.
     */
    public void applyExtraKeysToKeyboardVisibility() {
        applyExtraKeysToKeyboardVisibility(isTextInputVisible());
    }

    /**
     * @param changedConfig the configuration being applied, or {@code null} to use the last
     *                      dispatched orientation (see {@link #isLandscape(Configuration)})
     */
    private void applyExtraKeysToKeyboardVisibility(boolean inputPanelVisible,
                                                    @Nullable Configuration changedConfig) {
        final LinearLayout container = getTerminalToolbarContainer();
        if (container == null || mPreferences == null) {
            return;
        }

        final boolean toolbarEnabled = mPreferences.shouldShowTerminalToolbar();
        final int containerVisibility = toolbarEnabled ? View.VISIBLE : View.GONE;
        final boolean containerChanged = container.getVisibility() != containerVisibility;
        if (containerChanged) {
            container.setVisibility(containerVisibility);
        }

        final ExtraKeysView extraKeys = getExtraKeysView();
        if (extraKeys != null) {
            final boolean overTerminal = isTextInputPanelOverTerminal();
            final boolean landscape = isLandscape(changedConfig);
            final boolean visible = ExtraKeysVisibilityPolicy.isExtraKeysVisible(
                toolbarEnabled, mPreferences.shouldHideExtraKeysWithKeyboard(),
                mPreferences.isExtraKeysKeyboardOnlyInLandscape(), landscape,
                mSoftKeyboardVisible, inputPanelVisible, overTerminal);
            final int extraKeysVisibility = visible ? View.VISIBLE : View.GONE;
            if (extraKeys.getVisibility() != extraKeysVisibility) {
                Logger.logDebug(LOG_TAG, "Extra keys " + (visible ? "shown" : "hidden")
                    + ": toolbar=" + toolbarEnabled
                    + ", keyboard=" + mSoftKeyboardVisible
                    + ", landscape=" + landscape
                    + ", inputPanel=" + inputPanelVisible
                    + ", overTerminal=" + overTerminal);
                extraKeys.setVisibility(extraKeysVisibility);
            }
        }

        if (containerChanged) {
            applyBottomStripAnchors(changedConfig);
        }
    }

    /**
     * Whether the extra-keys panel is tied to the soft keyboard in the current window shape.
     * The landscape-aware mode ties it only in landscape; portrait always keeps the panel.
     */
    private boolean shouldHideExtraKeysWithKeyboardNow() {
        return mPreferences.shouldHideExtraKeysWithKeyboard()
            || mPreferences.isExtraKeysKeyboardOnlyInLandscape() && isLandscape(null);
    }

    /**
     * Show or hide the input panel, in whichever of the two arrangements is configured.
     *
     * <p>Over the terminal, the panel is a strip of its own: the extra keys keep their strip and
     * their height, and the panel is only drawn on top of them. In the extra keys' place, it
     * replaces them — they are taken out with {@code GONE} so the strip collapses and the terminal
     * grows into it, and they come back per the keyboard-visibility setting.
     */
    private void setTextInputPanelVisible(boolean visible) {
        final View container = findViewById(R.id.terminal_toolbar_text_input_container);
        if (container == null) {
            return;
        }
        final int wantedVisibility = visible ? View.VISIBLE : View.GONE;
        if (container.getVisibility() != wantedVisibility) {
            container.setVisibility(wantedVisibility);
        }

        if (isTextInputPanelOverTerminal()) {
            if (visible && mTextInputPanel != null) {
                mTextInputPanel.updatePanelHeight();
            }
            applyTextInputPanelBottomMargin(dpToPx(6));
        } else {
            applyTextInputPanelBottomMargin(dpToPx(4));
        }

        applyExtraKeysToKeyboardVisibility(visible);

        applyBottomStripAnchors();
        // The panel has just appeared or vanished, so its clearance from the scrollbar has to be
        // decided now rather than at the pager's next settle.
        applyTextInputPanelScrollbarMargin();
    }

    /**
     * Put the input panel into the arrangement the setting asks for, while it is on screen: it
     * decides the panel's resting size, which panel forms the bottom strip, the button's fate and
     * the panel's colours.
     *
     * <p>Called from the settings broadcast rather than only at startup, so flipping the switch
     * moves an open panel instead of waiting for a restart. Re-showing the panel is what makes
     * each arrangement's visibility rules take effect, so the state is re-applied rather than
     * merely re-read.
     */
    public void applyTextInputPanelPlacement() {
        if (mTextInputPanel != null) {
            mTextInputPanel.setOverTerminal(isTextInputPanelOverTerminal());
        }
        setTextInputPanelVisible(isTextInputVisible());
        updateToggleTextInputButtonIcon();
        mTermuxTerminalSessionActivityClient.applyPanelColorsForCurrentScheme();
    }

    /**
     * The gap below the panel, which is part of the arrangement: the button-sized panel that
     * replaces the toggle button keeps the button's own gap, while the panel in the extra keys'
     * place keeps the 4dp it always had.
     */
    private void applyTextInputPanelBottomMargin(int marginPx) {
        final View panel = findViewById(R.id.terminal_toolbar_text_input_container);
        if (panel == null) {
            return;
        }
        final ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) panel.getLayoutParams();
        if (lp.bottomMargin == marginPx) {
            return;
        }
        lp.bottomMargin = marginPx;
        panel.setLayoutParams(lp);
    }

    private void dismissInputHelpers() {
        // Use the controller dismiss() so the swipe-gesture suppression guard is also cleared.
        if (mAutoCompleteCtrl != null) {
            mAutoCompleteCtrl.dismiss();
        } else {
            dismissAutoCompleteSuggestions();
        }
        dismissMessageHistoryPopup();
    }

    /**
     * Set visibility of the text input panel.
     * @param visible true to show, false to hide
     */
    public void setTextInputVisible(boolean visible) {
        // Use the controller dismiss() so the swipe-gesture suppression guard is also cleared.
        if (!visible) {
            dismissInputHelpers();
        }

        View textInputContainer = findViewById(R.id.terminal_toolbar_text_input_container);
        if (textInputContainer != null) {
            setTextInputPanelVisible(visible);
            // No global-pref write: the per-session store below is the single authority; the
            // legacy "text_input_visible" pref has no readers left and the write was pure overhead.

            // Track per-session panel visibility so each tab remembers its own state.
            final TerminalSession session = getCurrentSession();
            if (session != null) {
                mTextInputState.setVisible(session.mHandle, visible);
            }

            // Must come after mTextInputState.setVisible() so isTextInputVisible() is correct.
            // Every path that changes the panel's state goes through here, so this is also the
            // one place the button is told to get out of the panel's way.
            updateToggleTextInputButtonIcon();

            if (visible) {
                restoreTextInputForSession(getCurrentSession());
                EditText textInput = getTerminalToolbarTextInput();
                if (textInput != null) {
                    textInput.requestFocus();
                    // Clear SOFT_INPUT_STATE_ALWAYS_HIDDEN so SHOW_IMPLICIT below is not ignored.
                    KeyboardUtils.setSoftInputModeAdjustResize(this);
                    textInput.post(() -> showSoftKeyboardImplicit(textInput));
                }
            } else {
                // Save for THIS session (force: the panel is its authority at hide time).
                saveTextInputForCurrentSession();
                // Focus the live terminal view (not the cached pointer — after a 2+ tab jump the
                // cache is null and the hidden EditText would keep the IME, swallowing input).
                // The focus listener never schedules an IME show, so this cannot pop the keyboard.
                final TerminalView terminalTarget = getActiveTerminalView();
                if (terminalTarget != null) {
                    terminalTarget.requestFocus();
                } else {
                    final EditText hiddenInput = getTerminalToolbarTextInput();
                    if (hiddenInput != null && hiddenInput.hasFocus()) {
                        hiddenInput.clearFocus();
                    }
                }
            }
        }
    }

    /**
     * Hide the input panel while the all-sessions overview is open, preserving its text and
     * caret. The per-session visibility and focus memory are deliberately left untouched: this
     * is a temporary hide, not a user close and not a session switch. Restoring the panel or
     * switching to another session decides the next state from that unchanged memory.
     *
     * @return true if the panel was visible and has been hidden.
     */
    public boolean hideTextInputPanelForOverview() {
        final boolean wasVisible = isTextInputVisible();
        if (wasVisible) {
            if (mAutoCompleteCtrl != null) {
                mAutoCompleteCtrl.dismiss();
            }
            else {
                dismissAutoCompleteSuggestions();
            }
            dismissMessageHistoryPopup();
            saveTextInputForCurrentSession();
        }
        // Keep the per-session state untouched; only the views fade out. The normal visibility
        // rules run at the end of the fade, so the panel and the floating buttons disappear
        // together instead of snapping away on the first overview frame.
        fadeOutOverviewFloatingControls(() -> {
            if (wasVisible) {
                setTextInputPanelVisible(false);
            }
            updateToggleTextInputButtonIcon();
        });
        return wasVisible;
    }

    /**
     * Bring back a panel that was open before the overview, with its saved text and caret.
     *
     * <p>Does not move focus and does not show the IME: the overview's normal focus restore (or
     * the session switch that follows) remains the single owner of both, so a panel that was open
     * with the keyboard down does not pop the keyboard merely because the overview was opened.</p>
     */
    public void restoreTextInputPanelAfterOverview() {
        restoreTextInputPanelAfterOverview(true);
    }

    /**
     * As {@link #restoreTextInputPanelAfterOverview()}, but optionally leaves the controls at
     * their current alpha. The add-button-to-terminal close uses this so its own post-overlay
     * fade is the only one: restoring the panel and immediately fading it in here, then fading it
     * again after the pager settles, would flash the panel at zero alpha twice.
     */
    public void restoreTextInputPanelAfterOverview(boolean fadeControls) {
        final View container = findViewById(R.id.terminal_toolbar_text_input_container);
        if (container == null) {
            return;
        }
        // The current session owns the answer: it may have changed while the overview was open.
        // Do nothing when its panel is closed, or when the panel is already on screen.
        if (!isTextInputVisible() || isTextInputPanelOnScreen()) {
            return;
        }
        final TerminalSession session = getCurrentSession();
        if (session != null) {
            mTextInputState.setVisible(session.mHandle, true);
        }
        setTextInputPanelVisible(true);
        restoreTextInputForSession(session);
        updateToggleTextInputButtonIcon();
        if (fadeControls) {
            fadeInOverviewFloatingControls();
        }
    }

    /**
     * Capture the always-on extra-keys panel before the overview hides the live content.
     *
     * <p>Other live views are made transparent in one frame. This panel instead slides down and
     * fades, so the overview must leave it out of that pass. Only modes that keep the panel on
     * screen without the keyboard are animated: in the keyboard-only mode, and in landscape for
     * the landscape-aware mode, the panel is already hidden whenever the keyboard is down, so
     * there is nothing to slide away. Returns the panel that the overview now owns, or null when
     * the normal all-at-once hide should handle it.</p>
     */
    @Nullable
    public View prepareExtraKeysPanelForOverview() {
        final LinearLayout panel = getTerminalToolbarContainer();
        final ExtraKeysView extraKeys = getExtraKeysView();
        final boolean alwaysMode = mPreferences != null
            && ExtraKeysVisibilityPolicy.isExtraKeysAlwaysMode(
                mPreferences.shouldShowTerminalToolbar(),
                mPreferences.shouldHideExtraKeysWithKeyboard(),
                mPreferences.isExtraKeysKeyboardOnlyInLandscape(),
                isLandscape(null));
        final boolean viewsVisible = panel != null && extraKeys != null
            && panel.getVisibility() == View.VISIBLE
            && extraKeys.getVisibility() == View.VISIBLE;
        final boolean eligible = alwaysMode && viewsVisible;

        if (!eligible) {
            if (mOverviewExtraKeysPanel != null) {
                cancelExtraKeysPanelOverview();
            }
            return null;
        }

        if (mOverviewExtraKeysPanel == panel) {
            // A quick reopening may catch the panel halfway through its return. Keep the
            // captured base alpha and let the new hide start from wherever it is now.
            panel.animate().cancel();
        } else {
            if (mOverviewExtraKeysPanel != null) {
                cancelExtraKeysPanelOverview();
            }
            panel.animate().cancel();
            mOverviewExtraKeysPanelBaseAlpha = panel.getAlpha();
            panel.setTranslationY(0f);
            panel.setAlpha(mOverviewExtraKeysPanelBaseAlpha);
        }
        mOverviewExtraKeysAnimationGeneration++;
        mOverviewExtraKeysPanel = panel;
        mOverviewExtraKeysPanelSlidePx = overviewExtraKeysPanelSlidePx(panel);
        return panel;
    }

    /** Start the captured panel's downward slide and fade, once the overlay is on screen. */
    public void startExtraKeysPanelHideForOverview() {
        final View panel = mOverviewExtraKeysPanel;
        if (panel == null) {
            return;
        }
        mOverviewExtraKeysAnimationGeneration++;
        panel.animate().cancel();
        panel.animate()
            .alpha(0f)
            .translationY(mOverviewExtraKeysPanelSlidePx)
            .setDuration(SessionOverviewTransitionMath.DURATION_MS)
            .setInterpolator(SessionOverviewMotion.EASE_IN_OUT)
            .start();
    }

    /**
     * Pin the panel in its hidden state without animating. Used while the overview survives a
     * trip to the background and while an interrupted closing flight returns to the grid.
     */
    public void keepExtraKeysPanelHiddenForOverview() {
        final View panel = mOverviewExtraKeysPanel;
        if (panel == null) {
            return;
        }
        mOverviewExtraKeysAnimationGeneration++;
        panel.animate().cancel();
        panel.setAlpha(0f);
        panel.setTranslationY(mOverviewExtraKeysPanelSlidePx);
    }

    /** Slide the captured panel back up and fade it in as the overview leaves. */
    public void showExtraKeysPanelAfterOverview() {
        final View panel = mOverviewExtraKeysPanel;
        if (panel == null) {
            return;
        }
        final int generation = ++mOverviewExtraKeysAnimationGeneration;
        panel.animate().cancel();
        panel.animate()
            .alpha(mOverviewExtraKeysPanelBaseAlpha)
            .translationY(0f)
            .setDuration(SessionOverviewTransitionMath.DURATION_MS)
            .setInterpolator(SessionOverviewMotion.EASE_IN_OUT)
            .withEndAction(() -> {
                if (generation != mOverviewExtraKeysAnimationGeneration
                        || mOverviewExtraKeysPanel != panel) {
                    return;
                }
                panel.setAlpha(mOverviewExtraKeysPanelBaseAlpha);
                panel.setTranslationY(0f);
                mOverviewExtraKeysPanel = null;
                mOverviewExtraKeysPanelBaseAlpha = 1f;
                mOverviewExtraKeysPanelSlidePx = 0;
            })
            .start();
    }

    /** Drop the panel state and put the view back at rest without animating. */
    public void cancelExtraKeysPanelOverview() {
        final View panel = mOverviewExtraKeysPanel;
        mOverviewExtraKeysAnimationGeneration++;
        mOverviewExtraKeysPanel = null;
        if (panel != null) {
            panel.animate().cancel();
            panel.setAlpha(mOverviewExtraKeysPanelBaseAlpha);
            panel.setTranslationY(0f);
        }
        mOverviewExtraKeysPanelBaseAlpha = 1f;
        mOverviewExtraKeysPanelSlidePx = 0;
    }

    /**
     * A light downward travel, not a full panel height. Short panels still move enough to read;
     * tall ones do not dive off the screen before their alpha has caught up.
     */
    private int overviewExtraKeysPanelSlidePx(@NonNull View panel) {
        final int height = panel.getHeight();
        final int byHeight = height > 0 ? Math.round(height * 0.3f) : dpToPx(16);
        return Math.max(dpToPx(8), Math.min(dpToPx(20), byHeight));
    }

    /**
     * Get saved visibility state of text input panel for the current session.
     * Falls back to the legacy global preference for sessions not yet tracked.
     * @return true if should be visible, false otherwise
     */
    public boolean isTextInputVisible() {
        final TerminalSession session = getCurrentSession();
        if (session != null && mTextInputState.hasVisible(session.mHandle)) {
            return mTextInputState.isVisible(session.mHandle);
        }
        // New sessions (no recorded per-session state) default to hidden.
        return false;
    }

    /**
     * Toggle the text input panel from an extra-keys signal.
     *
     * <p>The floating toggle button can be hidden in settings without disabling the panel: this
     * path is the supported way to open it when no pencil is on screen.</p>
     *
     * <p>When the signal comes from a bottom-row button, the touch-up auto-dismiss may already
     * have closed the panel before the click runs. The visibility captured at touch-down is then
     * authoritative, so pressing the signal on an open panel closes it instead of reopening it.</p>
     */
    public void toggleTextInputPanel() {
        final boolean visibleNow = isTextInputVisible() || isTextInputPanelOnScreen();
        setTextInputVisible(InputPanelToggleGesturePolicy.targetVisibility(
                mExtraKeysPressInProgress, mExtraKeysPressPanelWasVisible, visibleNow));
    }

    /**
     * Apply the per-session text input panel visibility for the given session,
     * updating the container/extra-keys slot. When {@code applyFocus} is true,
     * also moves focus/keyboard to match the panel state (used on tab switch).
     * When false, only the slot visibility is set (used at startup so we do not
     * fight setSoftKeyboardState's startup keyboard-hidden preference).
     * Does not re-record per-session state.
     */
    public void applyTextInputVisibilityForSession(@Nullable TerminalSession session, boolean applyFocus) {
        // The TARGET session's own keyboard memory decides whether the keyboard comes up
        // when focus lands on it — and whether it is actively hidden when switching to a
        // session where it was closed. Sessions without a recorded memory fall back to the
        // global intent. Keeps the tab-switch path consistent with the resume path.
        applyTextInputVisibilityForSession(session, applyFocus,
                mTextInputState.isSoftKeyboardIntent(session));
    }

    /** Apply per-session panel visibility with focus move (tab switch). */
    public void applyTextInputVisibilityForSession(@Nullable TerminalSession session) {
        applyTextInputVisibilityForSession(session, true);
    }

    /**
     * As {@link #applyTextInputVisibilityForSession(TerminalSession, boolean)}, but lets the
     * caller decide whether the keyboard should be shown when focus lands on the panel
     * (the resume path passes the persisted keyboard intent so a keyboard hidden by the
     * user before backgrounding is not popped back up).
     */
    public void applyTextInputVisibilityForSession(@Nullable TerminalSession session,
                                                   boolean applyFocus,
                                                   boolean showKeyboardIfFocusedParam) {
        final View textInputContainer = findViewById(R.id.terminal_toolbar_text_input_container);
        if (textInputContainer == null) {
            return;
        }

        // Cold start + "hide keyboard on startup": default keyboard intent is "visible", which
        // would pop the IME after the startup hide (gate: isStartupSoftKeyboardHidePending).
        final boolean showKeyboardIfFocused =
                shouldShowKeyboardIfFocused(showKeyboardIfFocusedParam);
        final boolean visible = resolveTextInputVisible(session, textInputContainer);

        // Record resolved visibility so isTextInputVisible()/onBackPressed() stay authoritative
        // after a tab-switch/startup restore (otherwise Back finished the app instead of hiding
        // the panel).
        recordTextInputVisible(session, visible);
        setTextInputPanelVisible(visible);

        // Bind the shared field to THIS session on every switch (visible panel or not): it is
        // always the live buffer of the CURRENT session, so the outgoing save never captures a
        // previous session's leftover. Same-session binds are skipped — unsaved typing survives.
        restoreTextInputForSession(session);

        if (applyFocus) {
            applySwitchFocus(session, visible, showKeyboardIfFocused);
        }
        updateToggleTextInputButtonIcon();
    }

    private boolean shouldShowKeyboardIfFocused(boolean requested) {
        return requested && !(mTermuxTerminalViewClient != null
                && mTermuxTerminalViewClient.isStartupSoftKeyboardHidePending());
    }

    /**
     * Resolve the panel state for this session. No record + tab create: falling back to the
     * CURRENT record would read "hidden" for the new session and CLOSE the panel the user was
     * typing in (IME drops with the EditText). Use what is on screen instead so the create
     * reconcile is a no-op for the panel.
     */
    private boolean resolveTextInputVisible(@Nullable TerminalSession session,
                                            @NonNull View textInputContainer) {
        if (session != null && mTextInputState.hasVisible(session.mHandle)) {
            return mTextInputState.isVisible(session.mHandle);
        }
        if (mKbStateCreateInProgress) {
            return textInputContainer.getVisibility() == View.VISIBLE;
        }
        return isTextInputVisible();
    }

    private void recordTextInputVisible(@Nullable TerminalSession session, boolean visible) {
        if (session != null) {
            mTextInputState.setVisible(session.mHandle, visible);
        }
    }

    private void applySwitchFocus(@Nullable TerminalSession session, boolean visible,
                                  boolean showKeyboardIfFocused) {
        // "Keyboard follows tab switch" toggle. ON: land on the target session's remembered
        // keyboard state. OFF: never change keyboard state on a switch (an open-panel tab
        // switched onto from a hidden-keyboard tab CLOSES the panel instead of opening
        // without a keyboard). A tab freshly created inherits the live state on purpose —
        // exempt from OFF: its IME reading is taken while the served view is detached and
        // would report "hidden" for a keyboard that is still up (create used to close it).
        final boolean followKbOnSwitch = mPreferences.isKeyboardStateFollowTabSwitch();
        final boolean inheritedFromCreate = mKbStateCreateInProgress
                || session != null && session.mHandle.equals(mKbStateInheritedSessionHandle);
        retireKbStateInheritance(session);

        boolean panelVisible = visible;
        if (shouldClosePanelOnSwitch(session, visible, followKbOnSwitch, inheritedFromCreate)) {
            recordTextInputVisible(session, false);
            setTextInputPanelVisible(false);
            panelVisible = false;
        }

        // Inherited-from-create + toggle OFF: re-assert the open keyboard once the rebuild
        // settles (adding the session detaches the IME target a moment after this reconcile;
        // without this, creating a tab with the option OFF left the keyboard closed).
        if (inheritedFromCreate && !followKbOnSwitch && showKeyboardIfFocused) {
            scheduleSwitchKeyboardReassert(mTerminalView != null
                    ? mTerminalView : getTerminalToolbarTextInput());
        }

        // On switch, restore where focus was last for this session:
        // on the panel (with keyboard) or on the terminal.
        if (panelVisible && isFocusOnInputForSession(session)) {
            focusTextInputOnSwitch(showKeyboardIfFocused, followKbOnSwitch);
        } else {
            focusTerminalOnSwitch(inheritedFromCreate, showKeyboardIfFocused, followKbOnSwitch);
        }
    }

    private boolean shouldClosePanelOnSwitch(@Nullable TerminalSession session, boolean visible,
                                             boolean followKbOnSwitch, boolean inheritedFromCreate) {
        if (followKbOnSwitch || inheritedFromCreate) {
            return false;
        }
        return visible && isFocusOnInputForSession(session) && !computeImeVisibility();
    }

    private void focusTextInputOnSwitch(boolean showKeyboardIfFocused, boolean followKbOnSwitch) {
        final EditText textInput = getTerminalToolbarTextInput();
        if (textInput == null) {
            return;
        }
        // Wait for real sizes so requestFocus/showSoftInput hit a served
        // view instead of a zero-sized (unservable) one.
        whenViewLaidOut(textInput, () -> {
            textInput.requestFocus();
            applySwitchKeyboardIntent(textInput, showKeyboardIfFocused, followKbOnSwitch);
        }, 6);
    }

    private void applySwitchKeyboardIntent(@NonNull EditText textInput,
                                           boolean showKeyboardIfFocused,
                                           boolean followKbOnSwitch) {
        if (showKeyboardIfFocused) {
            // Explicit show intent: ensure the window is not left in
            // SOFT_INPUT_STATE_ALWAYS_HIDDEN from a resume-with-hidden-intent.
            KeyboardUtils.setSoftInputModeAdjustResize(this);
            showSoftKeyboardImplicit(textInput);
            return;
        }
        if (!followKbOnSwitch) {
            // Toggle OFF: the keyboard state must not change — leave the IME
            // exactly as it is. Usually it is up here (otherwise the panel was
            // closed above); on a freshly created tab the panel is open with
            // whatever the IME was doing when the tab was created, which is the
            // inherited state this branch is meant to preserve.
            return;
        }
        // Keyboard must stay hidden on this session. Nothing schedules IME
        // shows any more, so the hide below simply sticks.
        KeyboardUtils.hideSoftKeyboard(TermuxActivity.this, textInput);
    }

    private void focusTerminalOnSwitch(boolean inheritedFromCreate,
                                       boolean showKeyboardIfFocused, boolean followKbOnSwitch) {
        // Panel hidden / terminal focused: focus the terminal — UNLESS the panel EditText
        // still holds focus (it is a pager sibling; stealing focus makes a later long-press
        // on the panel bubble the terminal menu instead of selecting a word).
        final EditText currentInput = getTerminalToolbarTextInput();
        if (currentInput == null || !currentInput.hasFocus()) {
            // Focus listener never schedules an IME show — focusing cannot pop the keyboard.
            if (mTerminalView != null) {
                mTerminalView.requestFocus();
            }
        }
        reconcileKeyboardAfterSwitch(currentInput, inheritedFromCreate, showKeyboardIfFocused,
                followKbOnSwitch);
    }

    /**
     * Per-session keyboard reconcile (toggle ON). Against the TARGET session's memory:
     * IME up + target hidden -> hide; IME down + target open -> re-show (the pager rebind
     * detaches the served view and drops the IME by itself); otherwise leave the IME alone.
     * Toggle OFF skips the whole reconcile.
     */
    private void reconcileKeyboardAfterSwitch(@Nullable EditText currentInput,
                                              boolean inheritedFromCreate,
                                              boolean showKeyboardIfFocused,
                                              boolean followKbOnSwitch) {
        final boolean imeVisibleNow = computeImeVisibility();
        if (!followKbOnSwitch) {
            // Toggle OFF: restore the keyboard state live when the switch was requested.
            // Doing nothing is not enough — the pager detaches the left page and the system
            // drops the IME after this reconcile. Arm the re-assert if the keyboard was UP at
            // switch start (it is still attached now, so a "!imeVisibleNow" test would never
            // arm); a keyboard that was DOWN stays down. Skip a freshly CREATED tab: it
            // inherited the live state and is already re-asserted above — the generic path
            // would force-show the keyboard on create.
            if (!inheritedFromCreate && consumeKeyboardVisibleAtSwitchStart()) {
                scheduleKeyboardReassertOnActiveView(true);
            }
            return;
        }
        if (!showKeyboardIfFocused) {
            if (imeVisibleNow) {
                KeyboardUtils.hideSoftKeyboard(this,
                        currentInput != null ? currentInput : mTerminalView);
            }
            return;
        }
        if (!imeVisibleNow) {
            showKeyboardAfterSwitch(currentInput);
            return;
        }
        // The IME is up and the landed session wants it up: fine for now, BUT if this
        // switch came from closing the current tab, the adapter rebuild detaches the
        // closed page's view (the served IME target) a moment later and the system
        // drops the IME AFTER this reconcile ran — too late to act. Arm a bounded
        // re-assert: if the IME ended up down, restore it per the session's memory.
        scheduleSwitchKeyboardReassert(mTerminalView != null ? mTerminalView : currentInput);
    }

    private void showKeyboardAfterSwitch(@Nullable EditText currentInput) {
        if (KeyboardUtils.shouldSoftKeyboardBeDisabled(this,
                mPreferences.isSoftKeyboardEnabled(),
                mPreferences.isSoftKeyboardEnabledOnlyIfNoHardware())) {
            return;
        }
        // SHOW_IMPLICIT is ignored while SOFT_INPUT_STATE_ALWAYS_HIDDEN is set;
        // an open-intent is an explicit user intent — make the window showable first.
        KeyboardUtils.setSoftInputModeAdjustResize(this);
        final View showTarget = mTerminalView != null ? mTerminalView : currentInput;
        if (showTarget != null) {
            com.termux.app.terminal.io.SoftKeyboardRestore.showWithRetry(showTarget,
                    this::computeImeVisibility);
        }
    }

    /**
     * Shared preconditions of both bounded keyboard re-asserts: skip when the activity is going
     * away, when a cold-start suppression must outlive the re-assert, when the user switched
     * elsewhere meanwhile, when the session no longer wants a keyboard (unless the caller ignores
     * that intent), when the IME already survived, or when the keyboard is disabled.
     */
    private boolean shouldSkipKeyboardReassert(@Nullable TerminalSession armed, boolean ignoreSessionIntent) {
        if (isFinishing() || mIsPaused) {
            return true;
        }
        // A cold-start suppression (the "hide keyboard on startup" window, or a bubble's whole
        // cold start) must outlive this deferred re-assert: re-asserting the keyboard here would
        // undo it 300 ms later, which is exactly the "the preference looked broken" failure.
        if (mTermuxTerminalViewClient != null
                && mTermuxTerminalViewClient.isStartupSoftKeyboardHidePending()) {
            return true;
        }
        TerminalSession current = getCurrentSession();
        if (current == null || current != armed) {
            return true;
        }                 // switched elsewhere meanwhile
        if (!ignoreSessionIntent && !mTextInputState.isSoftKeyboardIntent(current)) {
            return true;
        } // user hid it meanwhile
        if (computeImeVisibility()) {
            return true;
        }                              // it survived — nothing to do
        return KeyboardUtils.shouldSoftKeyboardBeDisabled(this,
                mPreferences.isSoftKeyboardEnabled(),
                mPreferences.isSoftKeyboardEnabledOnlyIfNoHardware());
    }

    /**
     * Bounded post-switch re-assert: if the IME is still up at reconcile time but a close-tab
     * rebuild later detaches the served view and drops it, restore it per the session's memory.
     */
    private void scheduleSwitchKeyboardReassert(@Nullable View target) {
        if (target == null) {
            return;
        }
        final TerminalSession armed = getCurrentSession();
        target.postDelayed(() -> {
            if (shouldSkipKeyboardReassert(armed, false)) {
                return;
            }
            KeyboardUtils.setSoftInputModeAdjustResize(this);
            com.termux.app.terminal.io.SoftKeyboardRestore.showWithRetry(target,
                    this::computeImeVisibility);
        }, 300);
    }

    /**
     * Bounded re-assert that resolves its target when it fires (needed for jumps of 2+ pages:
     * at reconcile time the destination page does not exist yet).
     *
     * @param ignoreSessionIntent true when preserving an OBSERVED keyboard state (toggle OFF)
     *                            rather than applying the landed session's own memory.
     */
    private void scheduleKeyboardReassertOnActiveView(final boolean ignoreSessionIntent) {
        final TerminalSession armed = getCurrentSession();
        final View anchor = getActiveTerminalView() != null
                ? getActiveTerminalView() : getTerminalToolbarTextInput();
        if (anchor == null) {
            return;
        }
        anchor.postDelayed(() -> {
            if (shouldSkipKeyboardReassert(armed, ignoreSessionIntent)) {
                return;
            }
            View target = getActiveTerminalView();
            if (target == null) {
                target = getTerminalToolbarTextInput();
            }
            if (target == null) {
                return;
            }
            KeyboardUtils.setSoftInputModeAdjustResize(this);
            com.termux.app.terminal.io.SoftKeyboardRestore.showWithRetry(target,
                    this::computeImeVisibility);
        }, 300);
    }

    private boolean hasFocusedInput() {
        final EditText input = getTerminalToolbarTextInput();
        return input != null && input.hasFocus();
    }

    /**
     * Hand focus (and the IME target) to the active page's view once it is bound/attached.
     *
     * <p>Cannot live in the switch landing: a jump of 2+ pages has no active view yet
     * ({@code offscreenPageLimit == 1}) and the left page detaches, clearing window focus —
     * tapping the terminal cannot open the keyboard until a positive "page is here" signal.
     * Only moves focus; never shows/hides the IME (see {@code registerTerminalViewFocusListener}).
     */
    public void onActivePageViewAvailable(@NonNull TerminalView view) {
        if (mIsPaused) {
            return;
        }
        if (view.hasFocus()) {
            return;
        }
        // Live focus tests only: a hidden panel can still leave its per-session "focus was on
        // input" record set, which would wrongly refuse the hand-off while the panel still holds
        // the IME target. On-screen panel keeps focus so long-press selects a word, not the menu.
        if (hasFocusedInput()) {
            return;
        }
        if (isTextInputVisible()) {
            return;
        }
        // Zero-width views cannot serve input — wait for layout.
        whenViewLaidOut(view, () -> {
            if (view.hasFocus() || !view.isAttachedToWindow()) {
                return;
            }
            if (isTextInputVisible()) {
                return;
            }
            if (hasFocusedInput()) {
                return;
            }
            view.requestFocus();
        }, 6);
    }

    public static void updateTermuxActivityStyling(Context context, boolean recreateActivity) {
        TermuxActivityUtils.updateTermuxActivityStyling(context, recreateActivity);
    }

    private void registerTermuxActivityBroadcastReceiver() {
        if (mBroadcastManager == null) {
            mBroadcastManager = new TermuxActivityBroadcastManager(this);
        }
        mBroadcastManager.register();
    }

    private void unregisterTermuxActivityBroadcastReceiver() {
        if (mBroadcastManager != null) {
            mBroadcastManager.unregister();
        }
    }

    /**
     * Apply or clear the fullscreen window flag according to the current fullscreen mode:
     * always on, on in landscape only, or off. Called on activity creation, on every styling
     * reload, on resume, and on configuration changes — a rotation is the event that flips the
     * landscape-only mode, and it does not recreate the activity.
     *
     * <p>Also applies {@link #setDisplayCutoutMode()}, which is independent of fullscreen but
     * belongs to the same styling pass.
     *
     * @param changedConfig the configuration being applied on a rotation, or {@code null} to use
     *                      the activity's own configuration (see {@link #isLandscape(Configuration)}).
     */
    private void setFullScreenFlags(@Nullable Configuration changedConfig) {
        if (mPreferences == null) {
            return;
        }

        final boolean fullScreen = mPreferences.shouldUseFullScreen(isLandscape(changedConfig));
        if (fullScreen != mFullScreenApplied) {
            if (fullScreen)
            {
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
            }
            else
            {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
            }
            mFullScreenApplied = fullScreen;
        }
        setDisplayCutoutMode();
        // Fullscreen changes which surface owns the OSC 9;4 progress: the status bar or the
        // terminal's top edge. The insets may still be settling, but the layout listener runs
        // updateWindowProgress() again after the new window bounds are applied.
        updateWindowProgress();
    }

    private void setFullScreenFlags() {
        setFullScreenFlags(null);
    }

    /**
     * Let the window cover the display cutout, and the terminal content only when asked.
     *
     * <p>The window part is unconditional; the content part is the user's choice, see
     * {@link com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences#isExtendIntoCutout()}.
     *
     * <p>A bubble window is skipped: it is a second window the user opened over whatever app they
     * were in, and its geometry is not tied to the screen edges.
     */
    private void setDisplayCutoutMode() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return;
        }
        if (isBubbleWindow()) {
            return;
        }

        DisplayCutoutUtils.allowWindowIntoCutout(getWindow());

        if (mTermuxActivityRootView != null)
        {
            mTermuxActivityRootView.setExtendIntoDisplayCutout(
                    mPreferences != null && mPreferences.isExtendIntoCutout());
        }
    }

    @Override
    public void reloadActivityStyling() {
        reloadActivityStyling(true);
    }

    public void reloadActivityStyling(boolean recreateActivity) {
        // Crossing the 0% boundary switches android:windowIsTranslucent, which is a static theme
        // attribute — the only transparency change that genuinely requires a recreate. Dragging
        // the slider between two non-zero values is applied live instead.
        boolean wallpaperThemeNeedsRecreate = false;

        if (mProperties != null) {
            reloadProperties();

            // Cache all UI colours from the (now-updated) COLOR_SCHEME so every consumer reads
            // fresh values without computing them on the fly. The effective transparency goes in
            // too: it is the weight the terminal background colour is mixed into the two controls
            // drawn on the terminal with, so a slider drag re-derives them here.
            mColorSchemeManager.recompute(getPreferences(), getEffectiveBackgroundTransparency());

            if (mExtraKeysView != null) {
                // Re-decide the fold state before anything reloads the grid below. The preferences
                // that drive it live in the extra-keys editor, so a change there reaches the live
                // panel exactly through this path (updateTermuxActivityStyling). The result is
                // ignored: the reload below happens either way.
                applyExtraKeysCompaction();

                // C8: refresh the cached haptic settings once per styling reload instead of doing a
                // Binder IPC to SettingsProvider on every key press.
                mExtraKeysView.refreshHapticState();

                // C4: reloadExtraKeys() returns true if it already rebuilt the grid (a session
                // layout was applied). Only rebuild with the default layout when it returns false,
                // avoiding a second full grid rebuild + height recalculation per styling reload.
                boolean layoutReloaded = mTermuxTerminalExtraKeys != null
                    && mTermuxTerminalExtraKeys.reloadExtraKeys();

                mExtraKeysView.setButtonTextAllCaps(mProperties.shouldExtraKeysTextBeAllCaps());
                mExtraKeysView.setDynamicFontSize(getPreferences().isExtraKeysDynamicFontSizeEnabled(this));
                mExtraKeysView.setRuntimeEdgeIndicatorsEnabled(getPreferences().isExtraKeysEdgeIndicatorsEnabled());
                applyExtraKeysSpecialButtonMode();
                mExtraKeysView.setButtonColors(
                    mColorSchemeManager.getButtonText(),
                    TermuxColorSchemeManager.activeTextColor(mColorSchemeManager.getButtonText()),
                    mColorSchemeManager.getButtonBg(),
                    mColorSchemeManager.getButtonActiveBg()
                );

                if (!layoutReloaded) {
                    mExtraKeysView.reload(mTermuxTerminalExtraKeys.getExtraKeysInfo(), mTerminalToolbarDefaultHeight);
                }
            }

            TermuxThemeUtils.setAppNightMode(mProperties.getNightMode());

            wallpaperThemeNeedsRecreate = isWallpaperVisibleBehindTerminal() != mWallpaperThemeApplied;
        }

        setMargins();
        setTerminalToolbarHeight();
        setFullScreenFlags();

        // A settings change can arrive without a recreate.
        applyExtraKeysToKeyboardVisibility();

        // Wallpaper behind the terminal: window flags + per-page renderer alpha. Both are
        // cheap and safe to re-apply on every styling reload.
        applyWallpaperWindowFlags();
        applyTerminalTransparency();
        applyTerminalStretchGlyphGrid();

        FileReceiverActivity.updateFileReceiverActivityComponentsState(this);

        if (mTermuxTerminalSessionActivityClient != null)
        {
            mTermuxTerminalSessionActivityClient.onReloadActivityStyling();
        }

        // Restyle the whole activity (window, status bar, open popups) from the new scheme.
        applySchemeColors();

        if (mTermuxTerminalViewClient != null)
        {
            mTermuxTerminalViewClient.onReloadActivityStyling();
        }

        // To change the activity and drawer theme, activity needs to be recreated.
        // It will destroy the activity, including all stored variables and views, and onCreate()
        // will be called again. Extra keys input text, terminal sessions and transcripts will be preserved.
        if (recreateActivity || wallpaperThemeNeedsRecreate) {
            Logger.logDebug(LOG_TAG, "Recreating activity");
            // Mark the rebuild, so its resume is not counted as a return from the background.
            mResumeIsStylingRebuild = true;
            TermuxActivity.this.recreate();
        }
    }

    public static void startTermuxActivity(@NonNull final Context context) {
        TermuxActivityUtils.startTermuxActivity(context);
    }

    public static Intent newInstance(@NonNull final Context context) {
        return TermuxActivityUtils.newInstance(context);
    }

    /** Start TermuxActivity and close all existing terminal sessions, opening a fresh one.
     * Used after a data restore so the user does not keep stale sessions. */
    public static void startTermuxActivityWithSessionReset(@NonNull final Context context) {
        TermuxActivityUtils.startTermuxActivityWithSessionReset(context);
    }

    /**
     * Decides which swipe gestures and toggle presses stay on the input-panel toggle button while the
     * quick-action row exists.
     *
     * <p>With "Additional input panel buttons" enabled, the paste and attach actions belong to the
     * visible row, so their hidden swipes must not fire even when the panel is closed and the row is
     * not on screen. The history swipe is the exception: it stays available while the panel is
     * closed, because the row is only shown with the open panel. Disabling the row preference brings
     * all swipes back as the fallback.</p>
     */
    public static final class InputPanelToggleGesturePolicy {

        private InputPanelToggleGesturePolicy() {}

        /**
         * Decides the target visibility for a text-input-panel toggle signal.
         *
         * <p>{@code TermuxActivity.dispatchTouchEvent} dismisses the input panel on touch-up for a
         * press on the extra-keys row, before that press reaches the pressed button's click handler. A
         * toggle signal bound to such a button would then see the panel as closed and immediately
         * reopen it. For a press that started on the row the visibility captured on touch-down is
         * authoritative; every other caller uses the live state.</p>
         */
        public static boolean targetVisibility(boolean pressStartedOnExtraKeys,
                                               boolean panelVisibleAtPressDown,
                                               boolean panelVisibleNow) {
            final boolean visibleBeforeToggle = pressStartedOnExtraKeys
                    ? panelVisibleAtPressDown : panelVisibleNow;
            return !visibleBeforeToggle;
        }

        /**
         * Whether an upward swipe on the toggle should open the message-history popup.
         *
         * @param panelOpen          whether the input panel was open when the gesture started
         * @param quickActionsEnabled whether the additional action buttons are enabled
         */
        public static boolean handlesHistorySwipe(boolean panelOpen, boolean quickActionsEnabled) {
            return !panelOpen || !quickActionsEnabled;
        }

        /**
         * Whether downward (clipboard) and leftward (attach file) swipes on the toggle should still
         * run. They are disabled for as long as the quick-action row preference is on, regardless of
         * the panel state, so the hidden gesture cannot duplicate a visible button.
         */
        public static boolean handlesPasteAndAttachSwipes(boolean quickActionsEnabled) {
            return !quickActionsEnabled;
        }
    }

    /**
     * Which view the bottom edge of the terminal and of the tab panel is anchored to.
     *
     * <p>A value, not a side effect, and deliberately free of any Android type: the terminal window is
     * a {@code RelativeLayout} whose two topmost children are the tab panel and the terminal pager, the
     * pager declared <em>after</em> the panel and therefore painting on top of it. Anchoring both to
     * the same bottom strip is therefore not a redundancy but a defect — the terminal covers the tab
     * panel outright — and it is invisible in the default "tabs at top" arrangement, so only the "tabs
     * at bottom" setting exposes it.
     */
    public static final class BottomStripAnchors {

        /** Returned for a view that claims no bottom edge, i.e. the tab panel at the top. */
        public static final int NO_BOTTOM_EDGE = 0;

        private BottomStripAnchors() {}

        /**
         * The bottom edges of the terminal and of the tab panel, as {@code [pager, tabs]}.
         *
         * <p>With the tab panel at the top it owns the top edge, so the terminal stops at the bottom
         * strip directly.
         *
         * @param tabsAtBottom whether the tab panel is configured to sit at the bottom.
         * @param tabStripId id of the tab panel view.
         * @param bottomStripId id of the view currently forming the bottom strip — the extra-keys panel,
         *                      or the input panel while it has taken the extra keys' place.
         * @return {@code [pager, tabs]}, with {@link #NO_BOTTOM_EDGE} for a view that has no bottom edge.
         */
        public static int[] pagerAndTabs(boolean tabsAtBottom, int tabStripId, int bottomStripId) {
            return pagerAndTabs(tabsAtBottom, false, tabStripId, bottomStripId);
        }

        /**
         * The same decision with the tab panel's over-terminal mode taken into account.
         *
         * <p>An over-terminal panel is not part of the vertical stack: the terminal runs all the way
         * down to the bottom strip and the strip is painted on top of it. When the tabs are at the
         * bottom, they therefore share the bottom strip's edge with the terminal instead of pushing
         * it up. This is the one arrangement where the two views deliberately coincide on that edge;
         * they no longer overlap as siblings with the terminal declared above, because the strip is
         * drawn after the pager.</p>
         *
         * @param tabsAtBottom whether the tab panel is configured to sit at the bottom.
         * @param overTerminal whether the tab panel floats over the terminal.
         * @param tabStripId id of the tab panel view.
         * @param bottomStripId id of the view currently forming the bottom strip.
         * @return {@code [pager, tabs]}, with {@link #NO_BOTTOM_EDGE} for a view that has no bottom edge.
         */
        public static int[] pagerAndTabs(boolean tabsAtBottom, boolean overTerminal, int tabStripId,
                                         int bottomStripId) {
            if (!tabsAtBottom)
            {
                return new int[]{bottomStripId, NO_BOTTOM_EDGE};
            }
            if (overTerminal)
            {
                return new int[]{bottomStripId, bottomStripId};
            }
            return new int[]{tabStripId, bottomStripId};
        }
    }

    /**
     * Decides whether the extra-keys view belongs on screen. Its inputs used to be applied by
     * separate call sites, and a path that missed one left the panel visible without a keyboard.
     * Keeping the decision here gives every caller the same answer and makes it testable.
     */
    public static final class ExtraKeysVisibilityPolicy {

        private ExtraKeysVisibilityPolicy() {}

        /**
         * @param toolbarEnabled          the "show extra buttons panel" preference; {@code false} means
         *                                the whole strip is off ("Never")
         * @param hideWithKeyboard        {@code true} for the "Only when the keyboard is open" mode
         * @param keyboardOnlyInLandscape {@code true} for the "Always, only when the keyboard is open
         *                                in landscape orientation" mode: always shown in portrait,
         *                                keyboard-driven in landscape
         * @param landscape               whether the window is in landscape orientation right now
         * @param keyboardVisible         whether the soft keyboard is on screen right now
         * @param inputPanelVisible       whether the text input panel is on screen
         * @param inputPanelOverTerminal  whether that panel floats over the terminal instead of taking
         *                                the extra keys' place in the strip
         * @return {@code true} when the extra-keys view should be {@code VISIBLE}
         */
        public static boolean isExtraKeysVisible(boolean toolbarEnabled,
                                                 boolean hideWithKeyboard,
                                                 boolean keyboardOnlyInLandscape,
                                                 boolean landscape,
                                                 boolean keyboardVisible,
                                                 boolean inputPanelVisible,
                                                 boolean inputPanelOverTerminal) {
            if (!toolbarEnabled) {
                return false;
            }

            // The panel in the keys' place owns the strip; showing both would stack two panels of
            // the same height. Over the terminal the panel is an overlay, so the keys stay.
            if (inputPanelVisible && !inputPanelOverTerminal) {
                return false;
            }

            final boolean keyboardRequired = hideWithKeyboard
                || keyboardOnlyInLandscape && landscape;
            return !keyboardRequired || keyboardVisible;
        }

        /**
         * Whether the extra-keys panel is configured to stay on screen in every keyboard state,
         * i.e. the "always" mode. This is the only mode whose temporary hide for the all-sessions
         * overview is animated: in the keyboard-only mode the panel is already gone whenever the
         * keyboard is down, so there is nothing to slide away.
         *
         * <p>The landscape-aware mode behaves like "always" in portrait and like the keyboard-only
         * mode in landscape, so the answer depends on the current window shape.</p>
         */
        public static boolean isExtraKeysAlwaysMode(boolean toolbarEnabled,
                                                    boolean hideWithKeyboard,
                                                    boolean keyboardOnlyInLandscape,
                                                    boolean landscape) {
            if (!toolbarEnabled) {
                return false;
            }
            if (keyboardOnlyInLandscape && landscape) {
                return false;
            }
            return !hideWithKeyboard;
        }
    }

    /**
     * Resolves the terminal content viewport used by the session overview.
     *
     * <p>The pager is full-bleed, while {@code terminal-margin-*} are layout margins on each page's
     * {@code TerminalView}. The glyph grid is therefore laid out for the pager size minus those
     * margins, not for the pager itself. The overview must use the same rectangle or its card
     * thumbnails get a different column/row count and aspect than the live terminal.</p>
     *
     * <p>Kept as a pure helper so the arithmetic can be tested without an Android view tree.</p>
     */
    public static final class TerminalContentViewport {

        private TerminalContentViewport() {}

        /**
         * Content viewport for a full-bleed pager with per-page terminal margins.
         *
         * @param pagerWidth       pager width in pixels.
         * @param pagerHeight      pager height in pixels.
         * @param leftMarginPx     left layout margin of the page's TerminalView.
         * @param topMarginPx      top layout margin of the page's TerminalView.
         * @param rightMarginPx    right layout margin of the page's TerminalView.
         * @param bottomMarginPx   bottom layout margin of the page's TerminalView.
         * @param imeBottomPx      keyboard inset that the pager no longer includes, or zero.
         * @return packed {@code {width, height}}, or {@code {0, 0}} when no usable size remains.
         */
        @NonNull
        public static int[] fromPager(int pagerWidth, int pagerHeight,
                                      int leftMarginPx, int topMarginPx,
                                      int rightMarginPx, int bottomMarginPx,
                                      int imeBottomPx) {
            if (pagerWidth <= 0 || pagerHeight <= 0) {
                return new int[]{0, 0};
            }

            final int width = pagerWidth - leftMarginPx - rightMarginPx;
            final int height = pagerHeight - topMarginPx - bottomMarginPx
                    + Math.max(0, imeBottomPx);
            if (width <= 0 || height <= 0) {
                return new int[]{0, 0};
            }
            return new int[]{width, height};
        }

        /**
         * Content viewport measured directly on an already-laid-out TerminalView.
         *
         * <p>Its size already excludes the layout margins. The IME inset is added back because the
         * view may have been compressed before the overview hid the keyboard.</p>
         *
         * @param viewWidth   TerminalView width in pixels.
         * @param viewHeight  TerminalView height in pixels.
         * @param imeBottomPx keyboard inset that the view no longer includes, or zero.
         * @return packed {@code {width, height}}, or {@code {0, 0}} when no usable size exists.
         */
        @NonNull
        public static int[] fromView(int viewWidth, int viewHeight, int imeBottomPx) {
            if (viewWidth <= 0 || viewHeight <= 0) {
                return new int[]{0, 0};
            }
            return new int[]{viewWidth, viewHeight + Math.max(0, imeBottomPx)};
        }
    }

    /**
     * The root view of the {@link TermuxActivity}.
     * <p>
     * The activity asks for {@link android.view.WindowManager.LayoutParams#SOFT_INPUT_ADJUST_RESIZE}
     * (see {@link com.termux.shared.view.KeyboardUtils#setSoftInputModeAdjustResize}), so the window is
     * normally resized by the system when the soft keyboard opens and the extra keys / terminal are
     * pushed up on their own. {@code android:fitsSystemWindows="true"} additionally makes the platform
     * turn the system-bar insets into padding on this view.
     * <p>
     * That platform path is not always complete: a floating/undocked keyboard, a ROM that ignores
     * {@code ADJUST_RESIZE} or an IME that reports a smaller height than it actually occupies (Gboard's
     * candidates row) can leave the bottom of this view underneath the keyboard. Rather than measuring
     * the geometry by hand, this view tops its own bottom padding up to the IME inset the window
     * reports, which is the authoritative answer to "how much of me does the keyboard cover":
     *
     * <pre>
     *   want = max(systemBars.bottom, ime.bottom)
     *   if (paddingBottom &lt; want) paddingBottom = want
     * </pre>
     *
     * The rule is monotone — it only ever gives the content more room, never less — so it cannot fight
     * the platform resize and cannot oscillate: once the padding covers the keyboard the condition is
     * false and nothing further happens. When the platform already reserved the space, the IME inset is
     * 0 (or the padding already covers it) and the whole thing is a no-op, so the ordinary
     * {@code ADJUST_RESIZE} case behaves exactly like the platform default.
     */
    public static class TermuxActivityRootView extends LinearLayout {

        /** Set while the terminal content, not just the window, may be laid out in the display cutout. */
        private boolean mExtendIntoDisplayCutout;

        @Nullable private WindowInsets mLastInsets;

        public TermuxActivityRootView(Context context) {
            super(context);
        }

        public TermuxActivityRootView(Context context, @Nullable AttributeSet attrs) {
            super(context, attrs);
        }

        public TermuxActivityRootView(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
            super(context, attrs, defStyleAttr);
        }

        /**
         * Whether the terminal content may be laid out in the display cutout, as opposed to being held
         * clear of it by the platform padding.
         *
         * <p>Re-dispatches the last insets, since switching back off has to put that padding back and
         * the platform only recomputes it on a dispatch.
         */
        public void setExtendIntoDisplayCutout(boolean extend) {
            if (mExtendIntoDisplayCutout == extend) {
                return;
            }
            mExtendIntoDisplayCutout = extend;
            if (mLastInsets != null) {
                dispatchApplyWindowInsets(mLastInsets);
            }
        }

        @Override
        public WindowInsets onApplyWindowInsets(WindowInsets insets) {
            mLastInsets = insets;
            // Let the platform apply its own system-bar padding (fitsSystemWindows) first, then top the
            // bottom up so the keyboard cannot cover the extra keys / terminal either.
            WindowInsets result = super.onApplyWindowInsets(insets);
            applyImeBottomPadding(insets);
            applyDisplayCutoutPadding(insets);
            return result;
        }

        /**
         * Take the display cutout back out of the padding while the content may use it.
         *
         * <p>{@code fitsSystemWindows} turns the system window insets into padding, and with the window
         * overlapping the cutout that padding covers the cutout too — so the terminal starts below the
         * notch and the strip the window gained sits there empty. Only the part the cutout adds on its
         * own is given back; see {@link DisplayCutoutUtils#paddingWithoutCutout}.
         *
         * <p>Safe on every dispatch: {@code View} applies the insets as an absolute padding rather than
         * accumulating them onto the user padding, so nothing carries over.
         */
        private void applyDisplayCutoutPadding(WindowInsets insets) {
            if (!mExtendIntoDisplayCutout || insets == null) {
                return;
            }

            WindowInsetsCompat compat = WindowInsetsCompat.toWindowInsetsCompat(insets);
            Insets cutout = compat.getInsets(WindowInsetsCompat.Type.displayCutout());
            if (cutout.left == 0 && cutout.top == 0 && cutout.right == 0 && cutout.bottom == 0) {
                return;
            }

            Insets bars = compat.getInsets(WindowInsetsCompat.Type.systemBars());
            setPadding(
                    DisplayCutoutUtils.paddingWithoutCutout(cutout.left, bars.left, getPaddingLeft()),
                    DisplayCutoutUtils.paddingWithoutCutout(cutout.top, bars.top, getPaddingTop()),
                    DisplayCutoutUtils.paddingWithoutCutout(cutout.right, bars.right, getPaddingRight()),
                    DisplayCutoutUtils.paddingWithoutCutout(cutout.bottom, bars.bottom, getPaddingBottom()));
        }

        /** Top up {@code paddingBottom} to the IME inset; never shrinks — see class doc. */
        private void applyImeBottomPadding(WindowInsets insets) {
            if (insets == null) {
                return;
            }

            WindowInsetsCompat compat = WindowInsetsCompat.toWindowInsetsCompat(insets);

            int imeBottom = compat.getInsets(WindowInsetsCompat.Type.ime()).bottom;
            if (imeBottom <= 0) {
                return;
            }

            int systemBarsBottom = compat.getInsets(WindowInsetsCompat.Type.systemBars()).bottom;
            int want = Math.max(imeBottom, systemBarsBottom);

            int current = getPaddingBottom();
            if (current >= want) {
                return;
            }

            setPadding(getPaddingLeft(), getPaddingTop(), getPaddingRight(), want);
        }

    }

    public TermuxActivity() {}
}
