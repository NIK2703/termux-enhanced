package com.termux.app.terminal.session;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.os.Environment;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.EditText;
import android.widget.ListView;

import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.terminal.shared.ScrollCachePrefixFilter;
import com.termux.shared.file.FileUtils;
import com.termux.shared.interact.MessageDialogUtils;
import com.termux.shared.interact.ToastUtils;
import com.termux.shared.interact.ShareUtils;
import com.termux.shared.shell.ShellUtils;
import com.termux.shared.termux.TermuxBootstrap;
import com.termux.shared.termux.terminal.TermuxTerminalViewClientBase;
import com.termux.shared.termux.extrakeys.ExtraKeysConstants;
import com.termux.shared.termux.extrakeys.KeyCombination;
import com.termux.shared.termux.extrakeys.SpecialButton;
import com.termux.shared.android.AndroidUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;
import com.termux.shared.termux.settings.preferences.TermuxPreferenceConstants;
import com.termux.shared.activities.ReportActivity;
import com.termux.shared.models.ReportInfo;
import com.termux.app.models.UserAction;
import com.termux.app.terminal.io.KeyboardShortcut;
import com.termux.shared.termux.settings.properties.TermuxPropertyConstants;
import com.termux.shared.data.DataUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.markdown.MarkdownUtils;
import com.termux.shared.termux.TermuxUtils;
import com.termux.shared.termux.data.TermuxUrlUtils;
import com.termux.shared.view.KeyboardUtils;
import com.termux.terminal.KeyHandler;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

public class TermuxTerminalViewClient extends TermuxTerminalViewClientBase {

    final TermuxActivity mActivity;

    final TermuxTerminalSessionActivityClient mTermuxTerminalSessionActivityClient;

    /** Keeping track of the special keys acting as Ctrl and Fn for the soft keyboard and other hardware keys. */
    boolean mVirtualControlKeyDown;
    boolean mVirtualFnKeyDown;

    /**
     * {@link TermuxActivity#updateFloatingButtonMargin()}, posted from {@link #onEmulatorSet}.
     *
     * <p>A field rather than a fresh method reference per call: this runs on every page bind, and
     * the pager binds pages inside the settle of the swipe that opened the tab.
     */
    private final Runnable mUpdateFloatingButtonMargin;

    /**
     * Set when the soft keyboard was disabled for Termux by the time {@link #setSoftKeyboardState}
     * ran at startup: the next KEYBOARD toggle must (re)show the keyboard rather than just clear
     * the disable flags, because nothing requested a show while it was disabled (see #2112).
     */
    private boolean mShowSoftKeyboardOnTogglePending;

    /**
     * Cold-start "hide soft keyboard on startup" not yet applied: onResume() early-returns while
     * the pager has not bound page 0 ({@code getTerminalView()} null), which used to drop the
     * preference entirely (see #2112).
     */
    private boolean mStartupSoftKeyboardPending;

    /**
     * Cold-start "show soft keyboard" not yet applied: the mirror of
     * {@link #mStartupSoftKeyboardPending}. With "hide on startup" OFF the keyboard must still
     * appear on a cold start, but by the time the page is bound the show that
     * {@code setSoftKeyboardState()} asked for is long gone (the view was missing, and the window
     * had no focus yet).
     */
    private boolean mStartupSoftKeyboardShowPending;

    /**
     * Set on a bubble window's cold start: this window must not pull up the IME on its own.
     * A bubble is not a user launch, so a keyboard there would land on top of whatever app
     * the user switched to. Only half the fix: a fresh focused window with STATE_UNSPECIFIED
     * still gets the IME from the platform, so {@link #onResume()} also pre-empts with
     * {@code SOFT_INPUT_STATE_ALWAYS_HIDDEN | SOFT_INPUT_ADJUST_RESIZE} (measured: each
     * step alone left the keyboard up).
     *
     * <p>Dropped on the next resume or by the first user interaction
     * ({@link #endBubbleStartupImeSuppression()}), but deliberately NOT by
     * {@link #applyStartupSoftKeyboardState()}: the page-live hook fires while the pager settles
     * and startup re-selects page 0 more than once while sessions restore, and measured, dropping
     * at the first hook let a later reconcile show the IME.
     */
    private boolean mBubbleStartupImeSuppressed;

    /**
     * Bounded re-assert of the cold-start hide: the per-session IME reconcile runs more than once
     * during startup and each pass re-reads the intent; a platform-driven show can also land in the
     * same window, so the hide is re-applied a few times and then stops. Cancelled by the first
     * real user interaction ({@link TermuxActivity#onUserInteraction()}), so it can never close a
     * keyboard the user just opened.
     */
    private static final long STARTUP_HIDE_REASSERT_DELAY_MS = 150;
    private static final int STARTUP_HIDE_REASSERT_MAX = 4;
    private final Runnable mStartupHideReassertRunnable = this::reassertStartupSoftKeyboardHide;
    private int mStartupHideReassertsLeft;

    private boolean mTerminalCursorBlinkerStateAlreadySet;

    private List<KeyboardShortcut> mSessionShortcuts;

    private static final String LOG_TAG = "TermuxTerminalViewClient";
    /**
     * Cached scroll-cache preferences and the last session decision. The renderer asks every
     * scroll frame; the SharedPreferences listener invalidates the preference snapshot, while the
     * session name/title check keeps rule matching off the per-frame path.
     */
    private final SharedPreferences.OnSharedPreferenceChangeListener mScrollCachePrefsListener =
        (prefs, key) -> {
            if (TermuxPreferenceConstants.TERMUX_APP.KEY_SCROLL_CACHE_ENABLED.equals(key)
                    || TermuxPreferenceConstants.TERMUX_APP.KEY_SCROLL_CACHE_EXCLUDED_PREFIXES
                        .equals(key)) {
                mScrollCachePrefsLoaded = false;
                mCachedScrollCacheSession = null;
            }
        };
    private boolean mScrollCachePrefsLoaded;
    private boolean mScrollCacheEnabled;
    @Nullable
    private String mScrollCacheExcludedPrefixes;
    @Nullable
    private TerminalSession mCachedScrollCacheSession;
    @Nullable
    private String mCachedScrollCacheLabelSource;
    private boolean mCachedHeavyScrollCachesEnabled;


    public TermuxTerminalViewClient(TermuxActivity activity, TermuxTerminalSessionActivityClient termuxTerminalSessionActivityClient) {
        this.mActivity = activity;
        this.mTermuxTerminalSessionActivityClient = termuxTerminalSessionActivityClient;
        // Bound here, not in a field initializer: mActivity is a blank final, and a field
        // initializer runs before it is assigned (and may not reference it at all).
        this.mUpdateFloatingButtonMargin = activity::updateFloatingButtonMargin;
    }

    public TermuxActivity getActivity() {
        return mActivity;
    }

    /**
     * Should be called when mActivity.onCreate() is called
     */
    public void onCreate() {
        onReloadProperties();
        mActivity.getSharedPreferences(TermuxConstants.TERMUX_DEFAULT_PREFERENCES_FILE_BASENAME_WITHOUT_EXTENSION,
            Context.MODE_PRIVATE).registerOnSharedPreferenceChangeListener(
                mScrollCachePrefsListener);

        // The active terminal view is owned by the ViewPager2 and is only bound once a page is
        // selected (after the session list is populated in onServiceConnected). When onCreate() runs
        // before that, getTerminalView() is still null — the per-page font/screen-on settings are
        // applied per page in TerminalPagerAdapter.onBindViewHolder, so skipping here is safe.
        TerminalView terminalView = mActivity.getTerminalView();
        if (terminalView != null) {
            terminalView.setTextSizeDp(mActivity.getTerminalFontSizeDp());
            terminalView.setKeepScreenOn(mActivity.getPreferences().shouldKeepScreenOn());
        }
    }

    private boolean isColdStartResume() {
        return mActivity.isOnResumeAfterOnCreate() && !mActivity.isActivityRecreated();
    }

    private void applyBubbleStartupImeSuppression() {
        if (!mActivity.isBubbleWindow()) {
            return;
        }
        if (!isColdStartResume()) {
            mBubbleStartupImeSuppressed = false;
            return;
        }
        mBubbleStartupImeSuppressed = true;
        // Pre-empt the platform's own show: a fresh focused window with STATE_UNSPECIFIED gets
        // the IME even with all our shows suppressed (measured: up with
        // mShowExplicitlyRequested=false). Same pre-emption as the main window's startup hide;
        // ADJUST_RESIZE is OR'd in deliberately — see the helper's javadoc.
        KeyboardUtils.setSoftKeyboardAlwaysHiddenAndAdjustResize(mActivity);
        mActivity.applyExtraKeysToKeyboardVisibility();   // no keyboard here, so no transition
        Logger.logInfo(LOG_TAG, "Bubble cold start: suppressing automatic soft keyboard shows");
    }

    private void applyStartupKeyboardPending() {
        if (!isColdStartResume() || shouldSoftKeyboardBeDisabled()) {
            return;
        }
        if (mActivity.getProperties().shouldSoftKeyboardBeHiddenOnStartup()) {
            mStartupSoftKeyboardPending = true;
            // Pre-set the window flag now (view-independent): stops the platform's IME
            // auto-show on window-focus-gain before page 0 binds, so there is no keyboard
            // flash. The actual hideSoftKeyboard() is applied once the TerminalView exists.
            KeyboardUtils.setSoftKeyboardAlwaysHiddenFlags(mActivity);
            mActivity.getTextInputState().setSoftKeyboardVisibleIntent(false);
            return;
        }
        // A bubble is excluded: it is not a user launch.
        if (!mActivity.isBubbleWindow()) {
            mStartupSoftKeyboardShowPending = true;
        }
    }

    /**
     * Should be called when mActivity.onResume() is called
     */
    public void onResume() {
        // A bubble cold start must not pull up the IME. Raised here because onResume() is the first
        // point the window exists; cleared on a later resume (returning to an existing bubble is a
        // normal window).
        applyBubbleStartupImeSuppression();

        // Cold start + "hide soft keyboard on startup": defer the hide until the pager binds
        // page 0, and record the visible intent as hidden so the per-session IME reconcile that
        // runs AFTER the hide cannot re-show. A real user action (tap, toggle) overwrites it again.
        // Cold start with "hide on startup" OFF: the keyboard must still come up, but the show in
        // setSoftKeyboardState() cannot be relied on (no page bound yet, no window focus), so redo
        // it once the page is live.
        applyStartupKeyboardPending();

        setSoftKeyboardState(true, mActivity.isActivityRecreated());

        mTerminalCursorBlinkerStateAlreadySet = false;

        TerminalView terminalView = mActivity.getTerminalView();
        if (terminalView != null && terminalView.mEmulator != null) {
            // Start cursor blinking if the emulator is already set; otherwise wait for
            // onEmulatorSet(). Needed because after resume via double-tap (not the power button)
            // onEmulatorSet() may not fire.
            setTerminalCursorBlinkerState(true);
            mTerminalCursorBlinkerStateAlreadySet = true;
        }
    }

    /**
     * Should be called when mActivity.onStop() is called
     */
    public void onStop() {
        setTerminalCursorBlinkerState(false);
    }

    /**
     * Should be called when mActivity.onDestroy() is called. Cancels deferred view callbacks and
     * clears cold-start flags so no posted runnable retains the destroyed activity.
     */
    public void onDestroy() {
        mActivity.getSharedPreferences(TermuxConstants.TERMUX_DEFAULT_PREFERENCES_FILE_BASENAME_WITHOUT_EXTENSION,
            Context.MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(
                mScrollCachePrefsListener);
        mScrollCachePrefsLoaded = false;
        mCachedScrollCacheSession = null;
        cancelStartupSoftKeyboardReassert();
        TerminalView active = mActivity.getTerminalView();
        if (active != null) {
            active.removeCallbacks(mUpdateFloatingButtonMargin);
            active.removeCallbacks(mStartupHideReassertRunnable);
        }
        TerminalView activeView = mActivity.getActiveTerminalView();
        if (activeView != null && activeView != active) {
            activeView.removeCallbacks(mUpdateFloatingButtonMargin);
            activeView.removeCallbacks(mStartupHideReassertRunnable);
        }
        setTerminalCursorBlinkerState(false);
        mStartupSoftKeyboardPending = false;
        mStartupSoftKeyboardShowPending = false;
        mBubbleStartupImeSuppressed = false;
        mShowSoftKeyboardOnTogglePending = false;
        mStartupHideReassertsLeft = 0;
        mTerminalCursorBlinkerStateAlreadySet = false;
        mSessionShortcuts = null;
    }

    /**
     * Should be called when mActivity.reloadProperties() is called
     */
    public void onReloadProperties() {
        setSessionShortcuts();
    }

    /**
     * Should be called when mActivity.reloadActivityStyling() is called
     */
    public void onReloadActivityStyling() {
        setSoftKeyboardState(false, true);

        setTerminalCursorBlinkerState(true);
    }

    /**
     * Should be called when {@link com.termux.view.TerminalView#mEmulator} is set on
     * {@code terminalView}.
     *
     * <p><b>The source view matters.</b> This client is shared by every pager page
     * ({@code TerminalPagerAdapter} installs one instance on each), so this also fires for
     * background binds. Anything meaning "the emulator that just appeared" must apply to
     * {@code terminalView}, never to {@link TermuxActivity#getTerminalView()}: acting on the
     * latter let a neighbouring bind reset the active session's {@code autoScrollDisabled} —
     * discarding "the user scrolled up" — so the next output chunk took the
     * {@code mTopRow = 0} branch in {@code TerminalView.onScreenUpdated()} and snapped to bottom.
     *
     * <p>Preferences come from the activity's cached instance: building them resolves a package
     * context (IPC + fresh {@code Resources}) and this runs on every page bind, including the
     * placeholder re-arm inside the settle of the tab-committing swipe.
     */
    @Override
    public void onEmulatorSet(@NonNull TerminalView terminalView) {
        if (terminalView.mEmulator != null) {
            TermuxAppSharedPreferences prefs = mActivity.getPreferences();
            if (prefs == null) {
                prefs = TermuxAppSharedPreferences.build(mActivity, true);
            }
            if (prefs != null) {
                terminalView.mEmulator.setAutoScrollDisabled(!prefs.isScrollOnNewOutputEnabled());
            }
        }

        // The floating toggle button's right margin derives from the BOUND emulator's scrollback
        // (TermuxActivity.hasScrollbar), unknown until this callback: the pager binds a page before
        // it is measured, and mEmulator is only assigned by TerminalView.updateSize() once the size
        // is non-zero, so updateFloatingButtonMargin() refuses to run until then. Without this an
        // IDLE terminal never refreshed the margin after a recreate (its only other refresh source,
        // the OnScreenUpdateListener, fires only on output) and the button overlapped the scrollbar
        // thumb. Posted to stay out of the layout pass (updateSize() runs inside it); the settled
        // margin is a one-shot value so a frame's delay is fine, and the method early-returns while
        // the pager animates a page scroll. Addressed to the ACTIVE view (unlike the write above):
        // the margin belongs to the page on screen.
        final TerminalView active = mActivity.getTerminalView();
        if (active != null) {
            active.post(mUpdateFloatingButtonMargin);
        }

        if (!mTerminalCursorBlinkerStateAlreadySet) {
            // Wait for the first session attach (onServiceConnected) and the last updateSize() that
            // sets mEmulator — otherwise the blinker never restarts when TermuxActivity is reopened
            // after a double-back exit. See TerminalView.setTerminalCursorBlinkerState().
            setTerminalCursorBlinkerState(true);
            mTerminalCursorBlinkerStateAlreadySet = true;
        }
    }

    @Override
    public float onScale(float scale) {
        if (scale < 0.9f || scale > 1.1f) {
            boolean increase = scale > 1.f;
            changeFontSize(increase);
            return 1.0f;
        }
        return scale;
    }

    @Override
    public void onUserInteraction() {
        mActivity.onTerminalInteraction();
    }

    /**
     * Resolve the view a tap must act on. The cached active view can be null right after a jump
     * of two or more tabs, and showSoftKeyboard(context, null) is a silent no-op. TerminalView
     * focuses the tapped view first, so focus is the fallback.
     */
    private TerminalView getTerminalViewForTap() {
        TerminalView terminalView = mActivity.getActiveTerminalView();
        if (terminalView == null && mActivity.getCurrentFocus() instanceof TerminalView) {
            terminalView = (TerminalView) mActivity.getCurrentFocus();
        }
        return terminalView;
    }

    private void showSoftKeyboardForTerminalTap(TerminalView terminalView) {
        if (!KeyboardUtils.areDisableSoftKeyboardFlagsSet(mActivity)) {
            // A tap is an explicit show request: clear a leftover SOFT_INPUT_STATE_ALWAYS_HIDDEN
            // from the cold-start hide / bubble suppression first, or it works against the show.
            // ADJUST_RESIZE also keeps the window resizing (ALWAYS_HIDDEN alone replaces it).
            KeyboardUtils.setSoftInputModeAdjustResize(mActivity);
            KeyboardUtils.showSoftKeyboard(mActivity, terminalView);
        } else
        {
            Logger.logVerbose(LOG_TAG, "Not showing soft keyboard for terminal tap since it is disabled");
        }
    }

    @Override
    public boolean onSingleTapUp(MotionEvent e) {
        TerminalView terminalView = getTerminalViewForTap();
        // The tap belongs to the view under the finger, not necessarily to the pager's settled
        // page during an animation. Reading the word from another session's screen used to open
        // an unrelated URL (for example a path that only existed in the previous page).
        TerminalSession tapSession = terminalView == null
            ? mActivity.getCurrentSession() : terminalView.getTermSession();
        if (tapSession == null) {
            return false;
        }
        TerminalEmulator term = tapSession.getEmulator();
        if (term == null) {
            return false;
        }

        if (mActivity.getProperties().shouldOpenTerminalTranscriptURLOnClick()) {
            if (terminalView == null) {
                return false;
            }
            int[] absoluteRow = new int[1];
            String osc8Url = terminalView.getOsc8LinkAt(e, absoluteRow);
            if (osc8Url != null && !osc8Url.isEmpty()) {
                // Links reached through the scrollback transcript open directly: the confirmation
                // dialog steals focus and loses the scroll position the user just navigated to.
                // Links on the live screen keep the dialog, now titled as a question.
                if (absoluteRow[0] < 0) {
                    openUrlWithoutDialog(osc8Url);
                } else {
                    showOpenUrlDialog(osc8Url);
                }
                return true;
            }
            // Same rendered-grid coordinate space as the OSC 8 hit-test. mTopRow alone is the
            // address of a pending request and can disagree with the frame on screen.
            int[] columnAndRow = new int[2];
            terminalView.getColumnAndRowForRenderedGrid(e, columnAndRow);
            String wordAtTap = term.getScreen().getWordAtLocation(columnAndRow[0], columnAndRow[1]);
            LinkedHashSet<CharSequence> urlSet = TermuxUrlUtils.extractUrls(wordAtTap);

            if (!urlSet.isEmpty()) {
                String url = (String) urlSet.iterator().next();
                if (columnAndRow[1] < 0) {
                    openUrlWithoutDialog(url);
                } else {
                    showOpenUrlDialog(url);
                }
                return true;
            }
        }

        if (!term.isMouseTrackingActive() && !e.isFromSource(InputDevice.SOURCE_MOUSE)) {
            showSoftKeyboardForTerminalTap(terminalView);
        }
        return false;
    }

    private void showOpenUrlDialog(String url) {
        MessageDialogUtils.showMessage(mActivity,
            mActivity.getString(R.string.title_open_url),
            url,
            mActivity.getString(R.string.action_open),
            (dialog, which) -> openUrlWithoutDialog(url),
            mActivity.getString(com.termux.shared.R.string.action_cancel),
            null, null);
    }

    /**
     * Only web and mail links may leave the app. OSC 8 comes from arbitrary terminal output, so
     * handing every URI to {@code ACTION_VIEW} lets a program open {@code file:} paths or
     * {@code javascript:} in whatever handler claims them.
     */
    private void openUrlWithoutDialog(String url) {
        if (!isAllowedUrlScheme(url)) {
            ToastUtils.showToast(mActivity, mActivity.getString(R.string.msg_url_scheme_not_allowed), false);
            return;
        }
        ShareUtils.openUrl(mActivity, url);
    }

    private static boolean isAllowedUrlScheme(@Nullable String url) {
        if (url == null) {
            return false;
        }
        String lower = url.trim().toLowerCase(Locale.ROOT);
        return lower.startsWith("http://")
            || lower.startsWith("https://")
            || lower.startsWith("mailto:");
    }

    @Override
    public boolean onDoubleTap(MotionEvent e) {
        if (e.isFromSource(InputDevice.SOURCE_MOUSE)) {
            return false;
        }

        TermuxAppSharedPreferences preferences = mActivity.getPreferences();
        if (preferences == null || !preferences.shouldDoubleTapTerminalOpenKeyboard()) {
            return false;
        }

        TerminalSession currentSession = mActivity.getCurrentSession();
        if (currentSession == null || currentSession.getEmulator() == null) {
            return false;
        }

        TerminalView terminalView = getTerminalViewForTap();
        if (terminalView == null) {
            Logger.logVerbose(LOG_TAG, "Not showing soft keyboard onDoubleTap since the terminal view is not available");
            return false;
        }

        showSoftKeyboardForTerminalTap(terminalView);
        return true;
    }

    @Override
    public boolean shouldBackButtonBeMappedToEscape() {
        // While the IME is up, Back belongs to it: the first press dismisses the keyboard, as in
        // every other app. Mapping that press to Escape too left it unable to close the keyboard
        // without also sending ESC.
        return mActivity.getProperties().isBackKeyTheEscapeKey()
                && !mActivity.computeImeVisibility();
    }

    @Override
    public boolean shouldEnforceCharBasedInput() {
        return mActivity.getProperties().isEnforcingCharBasedInput();
    }

    @Override
    public boolean shouldUseCtrlSpaceWorkaround() {
        return mActivity.getProperties().isUsingCtrlSpaceWorkaround();
    }

    @Override
    public boolean isTerminalViewSelected() {
        if (mActivity.getTerminalToolbarContainer() == null) {
            return true;
        }
        // A TerminalView must advertise TYPE_NULL unless the shared text-input panel is the
        // actual input target. Do not key this off mActivity.getTerminalView().hasFocus():
        // during a tab switch setTerminalView() re-points to the landing page before focus
        // moves there, and hiding the panel clears the EditText's focus before the terminal
        // regains it. In that window the old check returned false, so
        // TerminalView.onCreateInputConnection() reported TYPE_CLASS_TEXT and the IME stayed
        // in autocorrect/composing mode on a tab with no input panel (typed text was held in
        // the composing buffer until commitText on space/suggestion). Checking the only
        // competing target directly (the EditText) is stable across the whole handoff.
        final EditText textInput = mActivity.getTerminalToolbarTextInput();
        return textInput == null || !textInput.hasFocus() || !textInput.isShown();
    }

    @Override
    public void copyModeChanged(boolean copyMode) {
        // No drawer to lock anymore
    }

    @SuppressLint("RtlHardcoded")
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent e, TerminalSession currentSession) {
        // Checked before the virtual keys and the built-in Ctrl+Alt shortcuts below: an explicitly
        // configured combination always wins. Keys the picker addresses by name (F1-F12, arrows,
        // ESC, TAB, ...) only arrive here — by inputCodePoint() they are already escape sequences.
        // Extra-keys modifiers are peeked, never spent, so a non-binding key still reaches the
        // terminal with its one-shot modifier applied.
        if (handleSessionShortcutForEvent(keyCode, e)) {
            return true;
        }

        if (handleVirtualKeys(keyCode, e, true)) {
            return true;
        }

        if (keyCode == KeyEvent.KEYCODE_ENTER && !currentSession.isRunning()) {
            mTermuxTerminalSessionActivityClient.removeFinishedSession(currentSession);
            return true;
        }

        if (!isCtrlAltShortcut(e)) {
            return false;
        }
        return handleCtrlAltShortcut(keyCode, e, currentSession);
    }

    private boolean handleSessionShortcutForEvent(int keyCode, @NonNull KeyEvent e) {
        return handleSessionShortcut(keyTokenForEvent(keyCode, e),
                e.isCtrlPressed() || peekControlKey(), e.isAltPressed() || peekAltKey(),
                e.isShiftPressed() || peekShiftKey(), e.isFunctionPressed() || peekFnKey());
    }

    private boolean isCtrlAltShortcut(@NonNull KeyEvent e) {
        return !mActivity.getProperties().areHardwareKeyboardShortcutsDisabled()
                && e.isCtrlPressed() && e.isAltPressed();
    }

    private boolean handleCtrlAltShortcut(int keyCode, @NonNull KeyEvent e,
                                          @NonNull TerminalSession currentSession) {
        // Get the unmodified code point:
        int unicodeChar = e.getUnicodeChar(0);
        return handleCtrlAltSessionCommand(keyCode, unicodeChar, currentSession)
                || handleCtrlAltUiCommand(unicodeChar, e);
    }

    private boolean handleCtrlAltSessionCommand(int keyCode, int unicodeChar,
                                                @NonNull TerminalSession currentSession) {
        if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN || unicodeChar == 'n'/* next */) {
            mTermuxTerminalSessionActivityClient.switchToSession(true);
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_UP || unicodeChar == 'p' /* previous */) {
            mTermuxTerminalSessionActivityClient.switchToSession(false);
            return true;
        }
        if (unicodeChar == 'r'/* rename */) {
            mTermuxTerminalSessionActivityClient.renameSession(currentSession);
            return true;
        }
        if (unicodeChar == 'c'/* create */) {
            mTermuxTerminalSessionActivityClient.addNewSession(false, null);
            return true;
        }
        if (unicodeChar >= '1' && unicodeChar <= '9') {
            mTermuxTerminalSessionActivityClient.switchToSession(unicodeChar - '1');
            return true;
        }
        return false;
    }

    private boolean handleCtrlAltUiCommand(int unicodeChar, @NonNull KeyEvent e) {
        boolean handled = true;
        if (unicodeChar == 'k'/* keyboard */) {
            onToggleSoftKeyboardRequest();
        } else if (unicodeChar == 'm'/* menu */) {
            showContextMenuOfTerminalView();
        } else if (unicodeChar == 'u' /* urls */) {
            showUrlSelection();
        } else if (unicodeChar == 'v') {
            doPaste();
        } else if (unicodeChar == '+' || e.getUnicodeChar(KeyEvent.META_SHIFT_ON) == '+') {
            // We also check for the shifted char here since shift may be required to produce '+',
            // see https://github.com/termux/termux-api/issues/2
            changeFontSize(true);
        } else if (unicodeChar == '-') {
            changeFontSize(false);
        } else {
            handled = false;
        }
        return handled;
    }

    private void showContextMenuOfTerminalView() {
        TerminalView tv = mActivity.getTerminalView();
        if (tv != null) {
            tv.showContextMenu();
        }
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent e) {
        // If emulator is not set, like if bootstrap installation failed and user dismissed the error
        // dialog, then just exit the activity, otherwise they will be stuck in a broken state.
        TerminalView terminalView = mActivity.getTerminalView();
        if (keyCode == KeyEvent.KEYCODE_BACK && (terminalView == null || terminalView.mEmulator == null)) {
            mActivity.finishActivityIfNotFinishing();
            return true;
        }

        return handleVirtualKeys(keyCode, e, false);
    }

    /** Handle dedicated volume buttons as virtual keys if applicable. */
    private boolean handleVirtualKeys(int keyCode, KeyEvent event, boolean down) {
        InputDevice inputDevice = event.getDevice();
        if (mActivity.getProperties().areVirtualVolumeKeysDisabled()) {
            return false;
        } else if (inputDevice != null && inputDevice.getKeyboardType() == InputDevice.KEYBOARD_TYPE_ALPHABETIC) {
            // Do not steal dedicated buttons from a full external keyboard.
            return false;
        } else if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            mVirtualControlKeyDown = down;
            return true;
        } else if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            mVirtualFnKeyDown = down;
            return true;
        }
        return false;
    }

    @Override
    public boolean readControlKey() {
        return readExtraKeysSpecialButton(SpecialButton.CTRL, true) || mVirtualControlKeyDown;
    }

    @Override
    public boolean readAltKey() {
        return readExtraKeysSpecialButton(SpecialButton.ALT, true);
    }

    @Override
    public boolean readShiftKey() {
        return readExtraKeysSpecialButton(SpecialButton.SHIFT, true);
    }

    @Override
    public boolean readFnKey() {
        return readExtraKeysSpecialButton(SpecialButton.FN, true);
    }

    public boolean readExtraKeysSpecialButton(SpecialButton specialButton, boolean consume) {
        if (mActivity.getExtraKeysView() == null) {
            return false;
        }
        Boolean state = mActivity.getExtraKeysView().readSpecialButton(specialButton, consume);
        if (state == null) {
            Logger.logError(LOG_TAG,"Failed to read an unregistered " + specialButton + " special button value from extra keys.");
            return false;
        }
        return state;
    }

    /**
     * Extra-keys modifier state without spending it, for the session-shortcut matcher.
     *
     * <p>The buttons are one-shot (reading clears) and the matcher runs before terminal key
     * handling: a consuming read would drop the modifier from the pressed key (Ctrl+C would
     * come out as plain {@code c}), and on the text path the modifier is already spent by
     * {@link TerminalView#inputCodePoint}.
     *
     * <p>Virtual volume-key Ctrl counts as held (released by its key-up); volume-key Fn does
     * not: it is the terminal's translation mode (letter to arrow/F-key), not the Fn button, so a
     * {@code FN} binding means the extra-keys Fn button or a hardware Fn key.
     */
    private boolean peekControlKey() {
        return readExtraKeysSpecialButton(SpecialButton.CTRL, false) || mVirtualControlKeyDown;
    }

    private boolean peekAltKey() {
        return readExtraKeysSpecialButton(SpecialButton.ALT, false);
    }

    private boolean peekShiftKey() {
        return readExtraKeysSpecialButton(SpecialButton.SHIFT, false);
    }

    private boolean peekFnKey() {
        return readExtraKeysSpecialButton(SpecialButton.FN, false);
    }

    /**
     * Spend the one-shot extra-keys modifiers a fired combination used. A key that is not a binding
     * still reaches the terminal with its modifier intact; when the combination does fire, the key
     * never gets that far and nothing else will clear the button — a tapped Ctrl or Alt would stay
     * lit and silently apply to the next key as well. Hardware modifiers and locked buttons have
     * nothing to clear, so these reads are no-ops for them.
     */
    private void consumeShortcutModifiers(boolean ctrl, boolean alt, boolean shift, boolean fn) {
        if (ctrl) {
            readControlKey();
        }
        if (alt) {
            readAltKey();
        }
        if (shift) {
            readShiftKey();
        }
        if (fn) {
            readFnKey();
        }
    }

    @Override
    public boolean onLongPress(MotionEvent event) {
        return false;
    }

    @Override
    public boolean shouldSelectLineOnLongPress() {
        TermuxAppSharedPreferences prefs = getPreferences();
        return prefs != null && prefs.isTerminalSelectLineOnLongPressEnabled();
    }

    @Override
    public boolean shouldSendArrowsOnLongPressDrag() {
        TermuxAppSharedPreferences prefs = getPreferences();
        return prefs != null
            && TermuxPreferenceConstants.TERMUX_APP.VALUE_TERMINAL_LONG_PRESS_DRAG_ACTION_ARROW_KEYS
                .equals(prefs.getTerminalLongPressDragAction());
    }

    @Override
    public boolean shouldUseMouseTrackingSelection() {
        TermuxAppSharedPreferences prefs = getPreferences();
        final String action = prefs == null
            ? TermuxPreferenceConstants.TERMUX_APP.DEFAULT_VALUE_TERMINAL_LONG_PRESS_DRAG_ACTION
            : prefs.getTerminalLongPressDragAction();
        return TermuxPreferenceConstants.TERMUX_APP
            .VALUE_TERMINAL_LONG_PRESS_DRAG_ACTION_MOUSE_TRACKING_SELECTION.equals(action);
    }

    @Override
    public boolean shouldHapticOnScrollbarMark() {
        TermuxAppSharedPreferences prefs = getPreferences();
        return prefs == null || prefs.isTerminalHapticScrollbarMarkEnabled();
    }

    @Override
    public boolean shouldEnableHeavyScrollCaches(@Nullable TerminalSession session) {
        if (!mScrollCachePrefsLoaded) {
            TermuxAppSharedPreferences prefs = getPreferences();
            if (prefs == null) {
                return false;
            }
            mScrollCacheEnabled = prefs.isScrollCacheEnabled(false);
            mScrollCacheExcludedPrefixes = mScrollCacheEnabled
                ? prefs.getScrollCacheExcludedPrefixes(false) : null;
            mScrollCachePrefsLoaded = true;
            mCachedScrollCacheSession = null;
        }
        if (!mScrollCacheEnabled) {
            return false;
        }
        if (session == null) {
            return true;
        }
        final String name = session.mSessionName;
        final String labelSource;
        if (name != null && !name.isEmpty()) {
            labelSource = name;
        } else {
            final String title = session.getTitle();
            labelSource = title != null && !title.isEmpty() ? title : null;
        }
        if (session == mCachedScrollCacheSession
                && Objects.equals(labelSource, mCachedScrollCacheLabelSource)) {
            return mCachedHeavyScrollCachesEnabled;
        }
        final boolean enabled = !ScrollCachePrefixFilter.isExcluded(mActivity, session,
            mScrollCacheExcludedPrefixes);
        mCachedScrollCacheSession = session;
        mCachedScrollCacheLabelSource = labelSource;
        mCachedHeavyScrollCachesEnabled = enabled;
        return enabled;
    }

    @Override
    public boolean shouldHapticOnLongPressArrowStep() {
        TermuxAppSharedPreferences prefs = getPreferences();
        return prefs != null && prefs.isTerminalHapticLongPressArrowStepEnabled();
    }

    @Override
    public float getFlingVelocityDpPerSec() {
        TermuxAppSharedPreferences prefs = getPreferences();
        if (prefs == null) {
            return TermuxPreferenceConstants.TERMUX_APP.DEFAULT_VALUE_TERMINAL_FLING_VELOCITY_DP;
        }
        return prefs.getTerminalFlingVelocityDp();
    }

    @Override
    public float getFlingFriction() {
        TermuxAppSharedPreferences prefs = getPreferences();
        if (prefs == null) {
            return TermuxPreferenceConstants.TERMUX_APP.DEFAULT_VALUE_TERMINAL_FLING_FRICTION_MILLI / 1000f;
        }
        return prefs.getTerminalFlingFrictionMilli() / 1000f;
    }

    @Override
    public int getLongPressArrowDragHorizontalStepDp() {
        TermuxAppSharedPreferences prefs = getPreferences();
        if (prefs == null) {
            return TermuxPreferenceConstants.TERMUX_APP.DEFAULT_VALUE_TERMINAL_LONG_PRESS_ARROW_GESTURE_HORIZONTAL_STEP;
        }
        return prefs.getTerminalLongPressArrowGestureHorizontalStepDp();
    }

    @Override
    public int getLongPressArrowDragVerticalStepDp() {
        TermuxAppSharedPreferences prefs = getPreferences();
        if (prefs == null) {
            return TermuxPreferenceConstants.TERMUX_APP.DEFAULT_VALUE_TERMINAL_LONG_PRESS_ARROW_GESTURE_VERTICAL_STEP;
        }
        return prefs.getTerminalLongPressArrowGestureVerticalStepDp();
    }

    @Nullable
    private TermuxAppSharedPreferences getPreferences() {
        TermuxAppSharedPreferences prefs = mActivity.getPreferences();
        return prefs != null ? prefs : TermuxAppSharedPreferences.build(mActivity, true);
    }

    @Override
    public boolean onCodePoint(final int codePoint, boolean ctrlDown, boolean altDown, boolean shiftDown, boolean fnDown,
                               TerminalSession session) {
        // A configured combination wins over everything below, so that what the user picked in the
        // settings is what actually happens — including over the Ctrl+Alt virtual-key mapping and
        // over Ctrl+J's "remove the finished session" shortcut, which is only a fallback now.
        //
        // The modifiers must not be read again here: the extra-keys buttons are one-shot and
        // TerminalView has already spent them by the time we are called, so a fresh read would
        // always come back false. That is what used to make every Alt combination dead on this
        // path.
        if (handleSessionShortcut(characterToken(codePoint), ctrlDown, altDown, shiftDown, fnDown))
        {
            return true;
        }

        if (mVirtualFnKeyDown) {
            handleFnCodePoint(codePoint, session);
            return true;
        } else if (ctrlDown) {

            if (codePoint == 106 /* Ctrl+j or \n */ && !session.isRunning()) {
                mTermuxTerminalSessionActivityClient.removeFinishedSession(session);
                return true;
            }
        }

        return false;
    }

    private void handleFnCodePoint(int codePoint, @NonNull TerminalSession session) {
        // Whether the resulting code point is to be sent with an Alt (ESC) prefix, e.g. for the
        // readline Alt+B/Alt+F motions. Not the incoming modifier state of the same name.
        final int lowerCase = Character.toLowerCase(codePoint);
        final int resultingKeyCode = resolveFnKeyCode(lowerCase, codePoint);
        if (resultingKeyCode != -1) {
            TerminalEmulator term = session.getEmulator();
            session.write(KeyHandler.getCode(resultingKeyCode, 0,
                    term.isCursorKeysApplicationMode(), term.isKeypadApplicationMode()));
            return;
        }
        if (runFnSideEffect(lowerCase)) {
            return;
        }
        final int resultingCodePoint = resolveFnCodePoint(lowerCase);
        if (resultingCodePoint != -1) {
            session.writeCodePoint(needsAltPrefix(lowerCase), resultingCodePoint);
        }
    }

    private static int resolveFnKeyCode(int lowerCase, int codePoint) {
        int keyCode = resolveFnArrowKeyCode(lowerCase);
        if (keyCode != -1) {
            return keyCode;
        }
        keyCode = resolveFnSpecialKeyCode(lowerCase);
        if (keyCode != -1) {
            return keyCode;
        }
        return resolveFnFunctionKeyCode(lowerCase, codePoint);
    }

    private static int resolveFnArrowKeyCode(int lowerCase) {
        int keyCode;
        switch (lowerCase) {
            // Arrow keys.
            case 'w':
                keyCode = KeyEvent.KEYCODE_DPAD_UP;
                break;
            case 'a':
                keyCode = KeyEvent.KEYCODE_DPAD_LEFT;
                break;
            case 's':
                keyCode = KeyEvent.KEYCODE_DPAD_DOWN;
                break;
            case 'd':
                keyCode = KeyEvent.KEYCODE_DPAD_RIGHT;
                break;
            // Page up and down.
            case 'p':
                keyCode = KeyEvent.KEYCODE_PAGE_UP;
                break;
            case 'n':
                keyCode = KeyEvent.KEYCODE_PAGE_DOWN;
                break;
            default:
                keyCode = -1;
                break;
        }
        return keyCode;
    }

    private static int resolveFnSpecialKeyCode(int lowerCase) {
        switch (lowerCase) {
            // Some special keys:
            case 't':
                return KeyEvent.KEYCODE_TAB;
            case 'i':
                return KeyEvent.KEYCODE_INSERT;
            default:
                return -1;
        }
    }

    private static int resolveFnFunctionKeyCode(int lowerCase, int codePoint) {
        if (lowerCase >= '1' && lowerCase <= '9') {
            return (codePoint - '1') + KeyEvent.KEYCODE_F1;
        }
        if (lowerCase == '0') {
            return KeyEvent.KEYCODE_F10;
        }
        return -1;
    }

    private static int resolveFnCodePoint(int lowerCase) {
        int codePoint;
        switch (lowerCase) {
            // Special characters to input.
            case 'h':
                codePoint = '~';
                break;
            case 'u':
                codePoint = '_';
                break;
            case 'l':
                codePoint = '|';
                break;
            // Other special keys.
            case 'e':
                codePoint = /*Escape*/ 27;
                break;
            case '.':
                codePoint = /*^.*/ 28;
                break;
            case 'b': // alt+b, jumping backward in readline.
            case 'f': // alf+f, jumping forward in readline.
            case 'x': // alt+x, common in emacs.
                codePoint = lowerCase;
                break;
            default:
                codePoint = -1;
                break;
        }
        return codePoint;
    }

    private static boolean needsAltPrefix(int lowerCase) {
        return lowerCase == 'b' || lowerCase == 'f' || lowerCase == 'x';
    }

    private boolean runFnSideEffect(int lowerCase) {
        switch (lowerCase) {
            case 'v':
                // Volume control.
                AudioManager audio = (AudioManager) mActivity.getSystemService(
                        Context.AUDIO_SERVICE);
                audio.adjustSuggestedStreamVolume(AudioManager.ADJUST_SAME,
                        AudioManager.USE_DEFAULT_STREAM_TYPE, AudioManager.FLAG_SHOW_UI);
                return true;
            case 'q':
            case 'k':
                // Writing mode: force disable fn key down to restore keyboard input into
                // terminal view, fixes termux/termux-app#1420
                mActivity.toggleTerminalToolbar();
                mVirtualFnKeyDown = false;
                return true;
            default:
                return false;
        }
    }

    /**
     * Runs the session action bound to a pressed combination, if any. Bindings are matched in
     * reverse registration order, so when two of them share a combination the one added last wins
     * — the same tie-break the settings screen shows last.
     *
     * <p>A fired combination spends the one-shot extra-keys modifiers it used; a non-binding key
     * leaves them for the terminal.
     */
    private boolean handleSessionShortcut(@Nullable String key,
                                          boolean ctrl, boolean alt, boolean shift, boolean fn) {
        if (key == null) {
            return false;
        }

        List<KeyboardShortcut> shortcuts = mSessionShortcuts;
        if (shortcuts == null || shortcuts.isEmpty()) {
            return false;
        }

        for (int i = shortcuts.size() - 1; i >= 0; i--) {
            KeyboardShortcut shortcut = shortcuts.get(i);
            if (!shortcut.matches(key, ctrl, alt, shift, fn)) {
                continue;
            }

            consumeShortcutModifiers(ctrl, alt, shift, fn);
            return runShortcutAction(shortcut);
        }
        return false;
    }

    private boolean runShortcutAction(@NonNull KeyboardShortcut shortcut) {
        switch (shortcut.shortcutAction) {
            case TermuxPropertyConstants.ACTION_SHORTCUT_CREATE_SESSION:
                mTermuxTerminalSessionActivityClient.addNewSession(false, null);
                return true;
            case TermuxPropertyConstants.ACTION_SHORTCUT_NEXT_SESSION:
                mTermuxTerminalSessionActivityClient.switchToSession(true);
                return true;
            case TermuxPropertyConstants.ACTION_SHORTCUT_PREVIOUS_SESSION:
                mTermuxTerminalSessionActivityClient.switchToSession(false);
                return true;
            case TermuxPropertyConstants.ACTION_SHORTCUT_RENAME_SESSION:
                mTermuxTerminalSessionActivityClient.renameSession(mActivity.getCurrentSession());
                return true;
            case TermuxPropertyConstants.ACTION_SHORTCUT_PREVIOUS_PROMPT: {
                TerminalView terminalView = mActivity.getTerminalView();
                if (terminalView != null) {
                    terminalView.scrollToPreviousPrompt();
                }
                return true;
            }
            case TermuxPropertyConstants.ACTION_SHORTCUT_NEXT_PROMPT: {
                TerminalView terminalView = mActivity.getTerminalView();
                if (terminalView != null) {
                    terminalView.scrollToNextPrompt();
                }
                return true;
            }
            default:
                return false;
        }
    }

    /**
     * The binding token for the key of a {@link KeyEvent}, or null when the key has no token.
     *
     * <p>Named keys are looked up first: the picker offers them by name, and a couple of them
     * (TAB, ENTER) would otherwise be resolved to their control character instead, so a binding
     * picked as {@code CTRL TAB} would never match. Anything else falls back to the unmodified
     * code point of the key, which is what a character binding stores.
     */
    @Nullable
    private static String keyTokenForEvent(int keyCode, @NonNull KeyEvent event) {
        String namedKey = KEY_CODES_FOR_TOKENS.get(keyCode);
        if (namedKey != null) {
            return namedKey;
        }

        int unicodeChar = event.getUnicodeChar(0);
        // 0 means the key produces nothing; negatives are combining-accent flags.
        if (unicodeChar <= 0 || !Character.isValidCodePoint(unicodeChar)) {
            return null;
        }
        return new String(Character.toChars(unicodeChar));
    }

    /** The binding token for a code point that arrived as text rather than as a key event. */
    @Nullable
    private static String characterToken(int codePoint) {
        if (!Character.isValidCodePoint(codePoint)) {
            return null;
        }
        return new String(Character.toChars(codePoint));
    }

    /** Reverse of {@link ExtraKeysConstants#PRIMARY_KEY_CODES_FOR_STRINGS}. */
    private static final Map<Integer, String> KEY_CODES_FOR_TOKENS = new HashMap<>();
    static {
        for (Map.Entry<String, Integer> entry : ExtraKeysConstants.primaryKeyCodesForStrings.entrySet())
        {
            KEY_CODES_FOR_TOKENS.put(entry.getValue(), entry.getKey());
        }
    }

    private void setSessionShortcuts() {
        mSessionShortcuts = new ArrayList<>();

        // The {@link TermuxPropertyConstants#MAP_SESSION_SHORTCUTS} stores the session shortcut key and action pair
        for (Map.Entry<String, Integer> entry : TermuxPropertyConstants.MAP_SESSION_SHORTCUTS.entrySet()) {
            // The value is the parsed token list of the combination, empty when the shortcut is unset
            Object value = mActivity.getProperties().getInternalPropertyValue(entry.getKey(), true);
            if (!(value instanceof List)) {
                continue;
            }

            List<String> tokens = new ArrayList<>();
            for (Object token : (List<?>) value) {
                if (token != null) {
                    tokens.add(token.toString());
                }
            }
            // A combination always carries at least one modifier and one key, see KeyCombination.
            if (KeyCombination.hasLeadingModifier(tokens) && KeyCombination.hasKey(tokens))
            {
                mSessionShortcuts.add(new KeyboardShortcut(tokens, entry.getValue()));
            }
        }
    }

    /**
     * Step the terminal font size used by the current orientation, then apply it everywhere.
     *
     * <p>In landscape with a landscape-only size configured, this changes that value; otherwise it
     * changes the base size. The activity applies the result via the session client so every bound
     * page gets the new size, not just the active one: neighbours stay bound
     * ({@code setOffscreenPageLimit(1)}) and are not rebound when they return, so they would keep
     * the old size until recycled.
     */
    public void changeFontSize(boolean increase) {
        mActivity.changeTerminalFontSize(increase);
    }

    /**
     * Called when user requests the soft keyboard to be toggled via "KEYBOARD" toggle button in
     * drawer or extra keys, or with ctrl+alt+k hardware keyboard shortcut.
     */
    public void onToggleSoftKeyboardRequest() {
        // The active view is owned by the pager; may be null only in a narrow window before the
        // first page is selected. Toggling the keyboard before that is a no-op (nothing to toggle).
        TerminalView terminalView = mActivity.getTerminalView();
        if (terminalView == null) {
            return;
        }

        // If soft keyboard toggle behaviour is enable/disabled
        if (mActivity.getProperties().shouldEnableDisableSoftKeyboardOnToggle()) {
            if (!KeyboardUtils.areDisableSoftKeyboardFlagsSet(mActivity)) {
                Logger.logVerbose(LOG_TAG, "Disabling soft keyboard on toggle");
                mActivity.getPreferences().setSoftKeyboardEnabled(false);
                KeyboardUtils.disableSoftKeyboard(mActivity, terminalView);
            } else {
                // Also request focus, which setSoftKeyboardState skipped at startup while disabled,
                // or the toggle won't show the keyboard after switching back. #2112
                Logger.logVerbose(LOG_TAG, "Enabling soft keyboard on toggle");
                mActivity.getPreferences().setSoftKeyboardEnabled(true);
                KeyboardUtils.clearDisableSoftKeyboardFlags(mActivity);
                // Clear SOFT_INPUT_STATE_ALWAYS_HIDDEN (may be left by a resume-with-hidden-intent)
                // so the show below is not silently ignored.
                KeyboardUtils.setSoftInputModeAdjustResize(mActivity);
                if (mShowSoftKeyboardOnTogglePending) {
                    mShowSoftKeyboardOnTogglePending = false;
                    // Just back from another app: the window may not be focused yet, so a single
                    // immediate show can be silently ignored. Ask again while the IME is still down
                    // instead of parking a blind 500 ms timer (see #2112).
                    terminalView.requestFocus();
                    com.termux.app.terminal.io.SoftKeyboardRestore.showWithRetry(terminalView,
                            mActivity::computeImeVisibility);
                } else
                {
                    KeyboardUtils.showSoftKeyboard(mActivity, terminalView);
                }
            }
        }
        // If soft keyboard toggle behaviour is show/hide
        else {
            if (!mActivity.getPreferences().isSoftKeyboardEnabled()) {
                Logger.logVerbose(LOG_TAG, "Maintaining disabled soft keyboard on toggle");
                KeyboardUtils.disableSoftKeyboard(mActivity, terminalView);
            } else {
                Logger.logVerbose(LOG_TAG, "Showing/Hiding soft keyboard on toggle");
                KeyboardUtils.clearDisableSoftKeyboardFlags(mActivity);
                // toggleSoftInput(SHOW_FORCED) can be suppressed by ALWAYS_HIDDEN on some
                // builds; a user toggle is an explicit intent — restore the normal mode first.
                KeyboardUtils.setSoftInputModeAdjustResize(mActivity);
                KeyboardUtils.toggleSoftKeyboard(mActivity);
            }
        }
    }

    /** Whether the soft keyboard is disabled for Termux under the current preferences. */
    private boolean shouldSoftKeyboardBeDisabled() {
        return KeyboardUtils.shouldSoftKeyboardBeDisabled(mActivity,
                mActivity.getPreferences().isSoftKeyboardEnabled(),
                mActivity.getPreferences().isSoftKeyboardEnabledOnlyIfNoHardware());
    }

    public void setSoftKeyboardState(boolean isStartup, boolean isReloadTermuxProperties) {
        // The active view is owned by the ViewPager2 and may not be selected yet on a cold-start
        // onResume(). The per-page focus listener is attached in the adapter's onBindViewHolder
        // where the view is guaranteed non-null, so skip the view-bound work here — it is applied
        // when the page is bound.
        TerminalView terminalView = mActivity.getTerminalView();
        if (terminalView == null) {
            return;
        }

        final boolean noShowKeyboard;
        // Focus is needed whether or not the keyboard will be shown: with a hardware keyboard,
        // typing without tapping the terminal first would add a colour tint as the focus highlight
        // (test with a light theme; defaultFocusHighlightEnabled is also false in TerminalView).
        if (shouldSoftKeyboardBeDisabled()) {
            noShowKeyboard = applyDisabledSoftKeyboard(terminalView, isStartup);
        } else {
            noShowKeyboard = applySoftKeyboardPolicy(terminalView, isStartup);
        }

        maybeShowSoftKeyboard(terminalView, isReloadTermuxProperties, noShowKeyboard);
    }

    private boolean applyDisabledSoftKeyboard(@NonNull TerminalView terminalView,
                                              boolean isStartup) {
        Logger.logVerbose(LOG_TAG, "Maintaining disabled soft keyboard");
        KeyboardUtils.disableSoftKeyboard(mActivity, terminalView);
        terminalView.requestFocus();
        // Delay only needed when onCreate() runs (exit via double back), not when merely
        // switching back from another app and re-enabling via the toggle.
        if (isStartup && mActivity.isOnResumeAfterOnCreate()) {
            mShowSoftKeyboardOnTogglePending = true;
        }
        return true;
    }

    private boolean applySoftKeyboardPolicy(@NonNull TerminalView terminalView, boolean isStartup) {
        // Push the TerminalView up when the keyboard opens instead of showing over it.
        KeyboardUtils.setSoftInputModeAdjustResize(mActivity);

        // Clear any previous flags to disable soft keyboard in case setting updated.
        // Guarded: Window.clearFlags() dispatches window attributes even when the bit is
        // already clear, and this runs on every single resume.
        if (KeyboardUtils.areDisableSoftKeyboardFlagsSet(mActivity)) {
            KeyboardUtils.clearDisableSoftKeyboardFlags(mActivity);
        }

        // Hide-on-startup applies ONLY to a true cold start (first resume after onCreate, not a
        // recreate): on resume-from-background / recreate the keyboard-restore path
        // (runKeyboardRestore) is the single authority and honours the persisted intent. Forcing
        // SOFT_INPUT_STATE_ALWAYS_HIDDEN here on every resume would fight that restore (the
        // "hidden on startup vs showWithRetry" conflict).
        if (!shouldHideKeyboardOnStartup(isStartup)) {
            return false;
        }
        return hideKeyboardOnStartup(terminalView);
    }

    private boolean shouldHideKeyboardOnStartup(boolean isStartup) {
        return isStartup && mActivity.isOnResumeAfterOnCreate()
                && !mActivity.isActivityRecreated()
                && mActivity.getProperties().shouldSoftKeyboardBeHiddenOnStartup();
    }

    private boolean hideKeyboardOnStartup(@NonNull TerminalView terminalView) {
        Logger.logVerbose(LOG_TAG, "Hiding soft keyboard on startup");
        // Required to keep keyboard hidden at app startup while the window gains focus
        KeyboardUtils.setSoftKeyboardAlwaysHiddenFlags(mActivity);

        KeyboardUtils.hideSoftKeyboard(mActivity, terminalView);
        terminalView.requestFocus();
        // Record the intent as hidden so later startup reconciles agree with the hide.
        mActivity.getTextInputState().setSoftKeyboardVisibleIntent(false);
        return true;
    }

    private void maybeShowSoftKeyboard(@NonNull TerminalView terminalView,
                                       boolean isReloadTermuxProperties,
                                       boolean noShowKeyboard) {
        // Do not force show soft keyboard if termux-reload-settings ran with a hardware keyboard,
        // or the soft keyboard is to be hidden/disabled.
        //
        // Bubble window: not "the user opened the app" but a second window appearing because the
        // user just left or tapped "Open in bubble"; popping the IME there would drop a keyboard
        // over whatever app they switched to (measured: hidden before HOME, shown after). Skipping
        // the show disables nothing: a terminal tap ({@link #onSingleTapUp}) and the KEYBOARD
        // toggle ({@link #onToggleSoftKeyboardRequest}) still request the IME explicitly.
        if (mActivity.isBubbleWindow()) {
            Logger.logInfo(LOG_TAG, "Not showing soft keyboard: bubble window");
            return;
        }
        if (isReloadTermuxProperties || noShowKeyboard) {
            return;
        }
        // On resume/recreate this requestFocus() may fire the per-page focus listener, but
        // onResume() raises mRestoringKeyboard BEFORE this method, so the listener early-returns.
        Logger.logVerbose(LOG_TAG, "Requesting TerminalView focus and showing soft keyboard");
        boolean restoreFromState = !mActivity.isOnResumeAfterOnCreate()
                || mActivity.isActivityRecreated();
        terminalView.requestFocus();
        // On resume-after-background / recreate the keyboard RESTORE path (runKeyboardRestore)
        // is the single authority — no show is requested here. Cold start keeps the historical
        // always-show (also covers opening a URL via "Select URL" long press and returning:
        // #2111). Ask immediately and re-ask only while the IME is genuinely still down (the
        // window may not be focused yet on a cold start): no blind delay.
        if (!restoreFromState) {
            com.termux.app.terminal.io.SoftKeyboardRestore.showWithRetry(terminalView,
                    mActivity::computeImeVisibility);
        }
    }

    /**
     * Applies the "hide soft keyboard on startup" preference for a true cold start, deferred until
     * the first pager page is bound (when {@link TermuxActivity#getTerminalView()} is non-null).
     * The window flag is already pre-set in {@link #onResume()}, so this only does the actual
     * hide + focus + intent write once the view is real.
     */
    public void applyStartupSoftKeyboardState() {
        if (!mStartupSoftKeyboardPending) {
            return;
        }

        // Keep the flag up while the view is missing: the "page is live" hook fires again once the
        // destination page is actually attached (see SessionPagerManager.onTerminalPageSelected).
        TerminalView terminalView = mActivity.getTerminalView();
        if (terminalView == null) {
            return;
        }
        mStartupSoftKeyboardPending = false;

        if (shouldSoftKeyboardBeDisabled())
        {
            return;
        }

        if (mActivity.getProperties().shouldSoftKeyboardBeHiddenOnStartup()) {
            Logger.logVerbose(LOG_TAG, "Hiding soft keyboard on startup (deferred to page live)");
            performStartupSoftKeyboardHide();

            // Re-assert a few times: the pager re-selects page 0 while sessions are still being
            // restored, and a platform-driven IME show can land inside that window too.
            mStartupHideReassertsLeft = STARTUP_HIDE_REASSERT_MAX;
            terminalView.removeCallbacks(mStartupHideReassertRunnable);
            terminalView.postDelayed(mStartupHideReassertRunnable,
                    STARTUP_HIDE_REASSERT_DELAY_MS);
        }
    }

    /**
     * Cold-start keyboard show, deferred until the first pager page is bound: the counterpart of
     * {@link #applyStartupSoftKeyboardState()}. No-op unless a show is still pending.
     */
    public void applyStartupSoftKeyboardShow() {
        if (!mStartupSoftKeyboardShowPending) {
            return;
        }

        // Keep the flag up while the view is missing: the "page is live" hook fires again once the
        // destination page is actually attached (see SessionPagerManager.onTerminalPageSelected).
        if (mActivity.getTerminalView() == null) {
            return;
        }
        mStartupSoftKeyboardShowPending = false;

        if (shouldSoftKeyboardBeDisabled())
        {
            return;
        }

        // Record the intent as visible so the per-session IME reconcile that runs after this
        // cannot undo the show.
        mActivity.getTextInputState().setSoftKeyboardVisibleIntent(true);
        TerminalSession session = mActivity.getCurrentSession();
        if (session != null)
        {
            mActivity.getTextInputState().setSoftKeyboardIntent(session, true);
        }

        Logger.logVerbose(LOG_TAG, "Showing soft keyboard on startup (deferred to page live)");
        mActivity.runKeyboardRestoreForStartup();
    }

    /**
     * One cold-start hide: window flag + {@code hideSoftKeyboard()} + focus, and the keyboard
     * intent recorded as hidden — the intent write is what makes the preference stick across the
     * repeated startup reconciles.
     */
    private void performStartupSoftKeyboardHide() {
        TerminalView terminalView = mActivity.getTerminalView();
        if (terminalView == null) {
            return;
        }

        // Idempotent with the onResume() pre-set; re-assert in case a recreate/restore cleared it.
        KeyboardUtils.setSoftKeyboardAlwaysHiddenFlags(mActivity);
        KeyboardUtils.hideSoftKeyboard(mActivity, terminalView);
        terminalView.requestFocus();
        mActivity.getTextInputState().setSoftKeyboardVisibleIntent(false);
        TerminalSession session = mActivity.getCurrentSession();
        if (session != null)
        {
            mActivity.getTextInputState().setSoftKeyboardIntent(session, false);
        }
    }

    /** Bounded re-assert of {@link #performStartupSoftKeyboardHide()}. */
    private void reassertStartupSoftKeyboardHide() {
        if (mStartupHideReassertsLeft <= 0) {
            return;
        }
        if (!mActivity.getProperties().shouldSoftKeyboardBeHiddenOnStartup()) {
            return;
        }
        if (shouldSoftKeyboardBeDisabled()) {
            return;
        }

        performStartupSoftKeyboardHide();

        if (--mStartupHideReassertsLeft <= 0) {
            return;
        }
        TerminalView terminalView = mActivity.getTerminalView();
        if (terminalView != null)
        {
            terminalView.postDelayed(mStartupHideReassertRunnable,
                    STARTUP_HIDE_REASSERT_DELAY_MS);
        }
    }

    /**
     * Abandon the cold-start hide re-assert, e.g. because the user just interacted with the app.
     * The keyboard state from that moment on is the user's, not the startup policy's.
     */
    public void cancelStartupSoftKeyboardReassert() {
        mStartupHideReassertsLeft = 0;
        TerminalView terminalView = mActivity.getTerminalView();
        if (terminalView != null)
        {
            terminalView.removeCallbacks(mStartupHideReassertRunnable);
        }
    }

    /**
     * Whether a cold-start "hide soft keyboard on startup" is still pending/active.
     *
     * <p>Read by {@link TermuxActivity#applyTextInputVisibilityForSession} to stop the startup
     * per-session IME reconcile from popping the keyboard: a fresh session has no recorded intent,
     * so {@code isSoftKeyboardIntent()} falls back to the default {@code true} and the reconcile
     * (which runs AFTER the hide) would {@code SoftKeyboardRestore.showWithRetry}.
     *
     * <p>A bubble cold start reports {@code true} too, and it stays true for the whole cold start
     * rather than only until the first "page is live", because the pager re-runs the reconcile while
     * sessions restore.
     */
    public boolean isStartupSoftKeyboardHidePending() {
        return mStartupSoftKeyboardPending || mBubbleStartupImeSuppressed;
    }

    /**
     * End the bubble's cold-start IME suppression because the user has interacted with the window.
     *
     * <p>Kept separate from {@link #cancelStartupSoftKeyboardReassert()} on purpose: that one also
     * runs from {@code onPause()} and the session-churn path, neither of which means "the user is
     * now driving this window". A pause is normal during a bubble's collapse/expand churn, and
     * clearing the suppression there would re-open the keyboard a moment later.
     */
    public void endBubbleStartupImeSuppression() {
        if (!mBubbleStartupImeSuppressed) {
            return;
        }
        mBubbleStartupImeSuppressed = false;
        Logger.logInfo(LOG_TAG, "Bubble cold start: IME suppression ended by user interaction");
    }

    /**
     * Attach the focus-change listener that drives the soft keyboard to a specific {@link TerminalView}.
     * Called by the pager adapter for each page when it is (re)bound, since the shared active view
     * may be null during early lifecycle (onResume before the first page is selected).
     */
    public void registerTerminalViewFocusListener(@NonNull TerminalView terminalView) {
        terminalView.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View view, boolean hasFocus) {
                // During a page switch OR a keyboard restore, the shared IME and panel/focus
                // bookkeeping are owned by onTerminalPageSelected() / runKeyboardRestore(). Suppress
                // ALL churn here, BEFORE any side effect: the old page losing focus mid-switch, or
                // the restore's requestFocus(), must not pop the keyboard, close the panel, or
                // clobber the per-session focus flag — kills the +500ms show leak and the
                // panel/focus clobber on resume. (Fixes #InputPanel6, keeps #InputPanel5 intact.)
                if (shouldSuppressFocusChurn()) {
                    Logger.logVerbose(LOG_TAG, "Suppressing soft keyboard churn: switch/restore in progress");
                    return;
                }

                // This listener deliberately does NOT schedule a keyboard show. It used to answer a
                // focus change with a blind 500 ms delayed show (removed) that any "keep hidden"
                // path could forget to cancel — leaving the IME popping up after the user had
                // closed the panel. Every show is now requested explicitly by the path that owns
                // the intent (panel open, terminal tap, tab-switch reconcile, resume restore,
                // KEYBOARD toggle).
                final boolean textInputViewHasFocus = isTextInputViewFocused();

                if (hasFocus || textInputViewHasFocus) {
                    handleTerminalFocusGained(hasFocus, textInputViewHasFocus);
                    return;
                }
                if (mActivity.isKbStateCreateInProgress()) {
                    // A tab is being created: rebuilding the adapter detaches the served IME target
                    // and makes the replaced page lose focus — a spurious change that must NOT hide
                    // the keyboard (the create inherits the live keyboard state on purpose, see
                    // TermuxActivity.isKbStateCreateInProgress / createNewSession). This is the ONLY
                    // difference vs the right-swipe path: the swipe commits the placeholder IN PLACE
                    // (no pager move, no focus loss); the "+" button selects the new page via
                    // setCurrentSession(), which moves the pager and drops the old focus — measured:
                    // `FOCUS HIDE kb ... switchInProg=false create=true` followed by re-asserts
                    // targeting the hidden panel EditText, so the keyboard stayed down on every
                    // "+"-created tab.
                    Logger.logVerbose(LOG_TAG, "Skipping soft keyboard hide: tab create in progress");
                    return;
                }
                if (terminalView != mActivity.getTerminalView()) {
                    // Fallback for the non-switching case (detached/recycled page losing focus
                    // outside a tracked switch): skip the hide when the losing view is no longer active.
                    Logger.logVerbose(LOG_TAG, "Skipping soft keyboard hide on focus change: page no longer active (switched)");
                    return;
                }
                Logger.logVerbose(LOG_TAG, "Hiding soft keyboard on focus change");
                KeyboardUtils.hideSoftKeyboard(mActivity, terminalView);
            }
        });
    }

    private boolean shouldSuppressFocusChurn() {
        return mActivity.isTerminalPageSwitchInProgress() || mActivity.isRestoringKeyboard()
                || mActivity.isSessionOverviewRestoringFocus()
                || mActivity.isSessionOverviewShowing();
    }

    private boolean isTextInputViewFocused() {
        final EditText textInputView = mActivity.findViewById(R.id.terminal_toolbar_text_input);
        return textInputView != null && textInputView.hasFocus();
    }

    private void handleTerminalFocusGained(boolean hasFocus, boolean textInputViewHasFocus) {
        // Terminal got focus (not the panel): remember input goes to terminal.
        if (hasFocus && !textInputViewHasFocus) {
            mActivity.setFocusOnInputForCurrentSession(false);
            View container = mActivity.findViewById(
                    com.termux.R.id.terminal_toolbar_text_input_container);
            if (!mActivity.isTextInputPanelOverTerminal()
                    && container != null
                    && container.getVisibility() == View.VISIBLE) {
                mActivity.setTextInputVisible(false);
            }
        }
        Logger.logVerbose(LOG_TAG, "Focus moved to the terminal or the input panel");
    }

    /**
     * Dismiss the soft keyboard after text was sent from the input field, whether or not the input
     * panel itself stays open. Nothing re-shows the IME behind our back: the focus listener does not
     * schedule shows.
     */
    public void hideSoftKeyboardAfterSend() {
        TerminalView terminalView = mActivity.getTerminalView();
        if (terminalView == null) {
            return;
        }
        KeyboardUtils.hideSoftKeyboard(mActivity, terminalView);
    }

    public void setTerminalCursorBlinkerState(boolean start) {
        TerminalView terminalView = mActivity.getTerminalView();
        if (terminalView == null) {
            return;
        } // page not selected yet; onEmulatorSet() will set it later
        if (start && mActivity.getProperties().getTerminalCursorBlinkEnabled()) {
            if (terminalView.setTerminalCursorBlinkerRate(mActivity.getProperties().getTerminalCursorBlinkRate()))
            {
                terminalView.setTerminalCursorBlinkerState(true, true);
            }
            else
            {
                Logger.logError(LOG_TAG,"Failed to start cursor blinker");
            }
        } else {
            terminalView.setTerminalCursorBlinkerState(false, true);
        }
    }

    public void shareSessionTranscript() {
        TerminalSession session = mActivity.getCurrentSession();
        if (session == null) {
            return;
        }

        String transcriptText = ShellUtils.getTerminalSessionTranscriptText(session, false, true);
        if (transcriptText == null) {
            return;
        }

        // See https://github.com/termux/termux-app/issues/1166.
        transcriptText = DataUtils.getTruncatedCommandOutput(transcriptText, DataUtils.TRANSACTION_SIZE_LIMIT_IN_BYTES, false, true, false).trim();
        ShareUtils.shareText(mActivity, mActivity.getString(R.string.title_share_transcript),
            transcriptText, mActivity.getString(R.string.title_share_transcript_with));
    }

    public void shareSelectedText() {
        TerminalView terminalView = mActivity.getTerminalView();
        if (terminalView == null) {
            return;
        }
        String selectedText = terminalView.getStoredSelectedText();
        if (DataUtils.isNullOrEmpty(selectedText)) {
            return;
        }
        ShareUtils.shareText(mActivity, mActivity.getString(R.string.title_share_selected_text),
            selectedText, mActivity.getString(R.string.title_share_selected_text_with));
    }

    public void showUrlSelection() {
        TerminalSession session = mActivity.getCurrentSession();
        if (session == null) {
            return;
        }

        String text = ShellUtils.getTerminalSessionTranscriptText(session, true, true);

        LinkedHashSet<CharSequence> urlSet = TermuxUrlUtils.extractUrls(text);
        if (urlSet.isEmpty()) {
            AlertDialog noneDialog = new MaterialAlertDialogBuilder(mActivity,
                R.style.ThemeOverlay_TermuxActivity_Dialog)
                .setMessage(R.string.title_select_url_none_found)
                .setPositiveButton(android.R.string.ok, null)
                .create();
            noneDialog.show();
            return;
        }

        final CharSequence[] urls = urlSet.toArray(new CharSequence[0]);
        Collections.reverse(Arrays.asList(urls)); // Latest first.

        // Click to copy url to clipboard:
        final AlertDialog dialog = new MaterialAlertDialogBuilder(mActivity,
            R.style.ThemeOverlay_TermuxActivity_Dialog)
            .setItems(urls, (di, which) -> {
                String url = (String) urls[which];
                ShareUtils.copyTextToClipboard(mActivity, url, mActivity.getString(R.string.msg_select_url_copied_to_clipboard));
            }).setTitle(R.string.title_select_url_dialog).create();

        // Long press to open URL:
        dialog.setOnShowListener(di -> {
            ListView lv = dialog.getListView();
            if (lv != null) {
                lv.setOnItemLongClickListener((parent, view, position, id) -> {
                    dialog.dismiss();
                    String url = (String) urls[position];
                    openUrlWithoutDialog(url);
                    return true;
                });
            }
        });

        dialog.show();
    }

    public void reportIssueFromTranscript() {
        TerminalSession session = mActivity.getCurrentSession();
        if (session == null) {
            return;
        }

        final String transcriptText = ShellUtils.getTerminalSessionTranscriptText(session, false, true);
        if (transcriptText == null) {
            return;
        }

        MessageDialogUtils.showMessage(mActivity, mActivity.getString(R.string.report_issue_title),
            mActivity.getString(R.string.msg_add_termux_debug_info),
            mActivity.getString(com.termux.shared.R.string.action_yes), (dialog, which) -> reportIssueFromTranscript(transcriptText, true),
            mActivity.getString(com.termux.shared.R.string.action_no), (dialog, which) -> reportIssueFromTranscript(transcriptText, false),
            null);
    }

    private void reportIssueFromTranscript(String transcriptText, boolean addTermuxDebugInfo) {
        Logger.showToast(mActivity, mActivity.getString(R.string.msg_generating_report), true);

        new Thread() {
            @Override
            public void run() {
                StringBuilder reportString = new StringBuilder();

                String title = mActivity.getString(R.string.report_issue_title);

                reportString.append(mActivity.getString(R.string.report_issue_transcript_header));
                reportString.append("\n").append(MarkdownUtils.getMarkdownCodeForString(transcriptText, true));
                reportString.append(mActivity.getString(R.string.report_issue_transcript_footer));

                if (addTermuxDebugInfo) {
                    reportString.append(MarkdownUtils.SECTION_SEPARATOR).append(TermuxUtils.getAppInfoMarkdownString(mActivity, TermuxUtils.AppInfoMode.TERMUX_AND_PLUGIN_PACKAGES));
                } else {
                    reportString.append(MarkdownUtils.SECTION_SEPARATOR).append(TermuxUtils.getAppInfoMarkdownString(mActivity, TermuxUtils.AppInfoMode.TERMUX_PACKAGE));
                }

                reportString.append(MarkdownUtils.SECTION_SEPARATOR).append(AndroidUtils.getDeviceInfoMarkdownString(mActivity, true));

                if (TermuxBootstrap.isAppPackageManagerAPT()) {
                    String termuxAptInfo = TermuxUtils.geAPTInfoMarkdownString(mActivity);
                    if (termuxAptInfo != null)
                    {
                        reportString.append(MarkdownUtils.SECTION_SEPARATOR).append(termuxAptInfo);
                    }
                }

                if (addTermuxDebugInfo) {
                    String termuxDebugInfo = TermuxUtils.getTermuxDebugMarkdownString(mActivity);
                    if (termuxDebugInfo != null)
                    {
                        reportString.append(MarkdownUtils.SECTION_SEPARATOR).append(termuxDebugInfo);
                    }
                }

                String userActionName = UserAction.REPORT_ISSUE_FROM_TRANSCRIPT.getName();

                ReportInfo reportInfo = new ReportInfo(userActionName,
                    TermuxConstants.TERMUX_APP.TERMUX_ACTIVITY_NAME, title);
                reportInfo.setReportString(reportString.toString());
                reportInfo.setReportStringSuffix(MarkdownUtils.SECTION_SEPARATOR + TermuxUtils.getReportIssueMarkdownString(mActivity));
                reportInfo.setReportSaveFileLabelAndPath(userActionName,
                    Environment.getExternalStorageDirectory() + "/" +
                        FileUtils.sanitizeFileName(TermuxConstants.TERMUX_APP_NAME + "-" + userActionName + ".log", true, true));

                ReportActivity.startReportActivity(mActivity, reportInfo);
            }
        }.start();
    }

    public void doPaste() {
        TerminalSession session = mActivity.getCurrentSession();
        if (session == null) {
            return;
        }
        if (!session.isRunning()) {
            return;
        }

        String text = ShareUtils.getTextStringFromClipboardIfSet(mActivity, true);
        if (text != null)
        {
            session.getEmulator().paste(text);
        }
    }

}
