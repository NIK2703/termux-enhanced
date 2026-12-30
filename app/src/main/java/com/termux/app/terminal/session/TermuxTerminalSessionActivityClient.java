package com.termux.app.terminal.session;

import com.termux.app.terminal.io.ImeStateController;
import com.termux.app.terminal.io.SessionUiStateStore;
import com.termux.app.TermuxAppConstants;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.media.AudioAttributes;
import android.media.SoundPool;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.View;
import android.widget.ImageView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.R;
import com.termux.shared.interact.ShareUtils;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.shared.termux.interact.TextInputDialogUtils;
import com.termux.app.TermuxActivity;
import com.termux.app.TermuxActivityUtils;
import com.termux.shared.termux.terminal.TermuxTerminalSessionClientBase;
import com.termux.shared.termux.TermuxConstants;
import com.termux.app.TermuxService;
import com.termux.shared.termux.settings.properties.TermuxAppSharedProperties;
import com.termux.shared.termux.settings.properties.TermuxPropertyConstants;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;
import com.termux.view.TerminalView;
import com.termux.shared.termux.terminal.io.BellHandler;
import com.termux.shared.logger.Logger;
import com.termux.terminal.TerminalColors;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.terminal.TextStyle;
import com.termux.shared.termux.extrakeys.ColorSchemeUtils;
import com.termux.shared.termux.extrakeys.ExtraKeysView;
import com.termux.shared.termux.monet.MonetOptions;
import com.termux.app.terminal.io.TermuxTerminalExtraKeys;

import java.io.File;
import com.termux.app.terminal.shared.FloatingControlStyles;
import com.termux.app.terminal.shared.FloatingShadow;
import com.termux.app.terminal.pager.SessionPagerManager;
import com.termux.app.terminal.pager.TerminalPagerAdapter;
import com.termux.app.terminal.ui.TermuxColorSchemeManager;
import com.termux.app.terminal.tabs.TermuxSessionTabsController;
import com.termux.app.terminal.overview.SessionOverviewController;

/** The {@link TerminalSessionClient} implementation that may require an {@link Activity} for its interface methods. */
public class TermuxTerminalSessionActivityClient extends TermuxTerminalSessionClientBase {

    private final TermuxActivity mActivity;

    private final android.os.Handler mMainHandler = new android.os.Handler(android.os.Looper.getMainLooper());


    /** The quick actions that share the pencil's floating-button treatment. */
    private static final int[] INPUT_PANEL_ACTION_IDS = {
        R.id.input_panel_history_button,
        R.id.input_panel_paste_button,
        R.id.input_panel_attach_button
    };

    /**
     * The session just created by a right-swipe-to-add gesture. The tab strip's right-edge
     * reveal waits until this session's label is set (the shell emits an OSC window title), so
     * the (+) button is revealed only once the new tab shows its real title, never while it
     * still reads the default placeholder.
     */
    private TerminalSession mPendingEndScrollSession = null;
    /** Fallback runnable that pins the strip to the end if the shell never sets a title. */
    private java.lang.Runnable mEndScrollFallback;

    /**
     * One-shot coalescing flag for cosmetic tab-strip refreshes driven by OSC title changes.
     * A CLI animating its title (spinner/progress) fires OSC 0/2 at 10-30 Hz; the flag folds
     * every title event of a frame into a single posted refresh. The refresh reads the LATEST
     * titles straight from the sessions, so the final state is always applied.
     */
    private boolean mTitleRefreshPending = false;
    /** A title refresh arrived while the pager was moving; its extra-keys profile refresh waits
     *  for IDLE instead of parsing config inside an animation frame. */
    private boolean mPendingTitleExtraKeysRefresh = false;
    private final java.lang.Runnable mTitleRefreshRunnable = new java.lang.Runnable() {
        @Override public void run() { runTitleRefresh(); }
    };

    private String mLastExtraKeysSessionName;

    /**
     * Session selected in the overview whose extra-keys profile was applied before the panel
     * returned. The pager still points at the session being left, so title refreshes must keep
     * targeting this session until {@link #onSessionPageSelected(TerminalSession)} commits the
     * switch. Cleared on commit or when the overview selection is cancelled.
     */
    @Nullable
    private TerminalSession mPendingExtraKeysSession;

    /**
     * Key describing everything {@link #applyTerminalColorScheme} actually depends on:
     * night mode, the resolved colour-scheme file and the font file. When the key is unchanged the
     * (expensive) scheme application is skipped.
     */
    private String mAppliedSchemeKey = null;

    /**
     * Key of the scheme currently reflected by the global {@link TerminalColors#COLOR_SCHEME}.
     * Tracked separately from {@link #mAppliedSchemeKey} because the per-page
     * {@link #checkForFontAndColorsForView} also needs the palette loaded, without being mistaken
     * for a full activity/panel application.
     */
    private String mLoadedColorSchemeKey = null;

    /**
     * Memoized result of {@link #resolveSchemeKey} (key + night flag + build time).
     * {@link #checkForFontAndColorsForView} needs the key on <em>every</em> pager page bind, and
     * building it stats scheme/font files, reads preferences and loads {@link MonetOptions}. The
     * cache is dropped by {@link #invalidateAppliedScheme()} (recreate / settings reload) and
     * expires after {@link #SCHEME_KEY_MAX_AGE_MS} so an external file edit is still caught.
     */
    private String mCachedSchemeKey = null;
    private boolean mCachedSchemeKeyIsNight;
    private long mCachedSchemeKeyBuiltAtMs;

    /** How long {@link #mCachedSchemeKey} may be reused before it is rebuilt from the filesystem. */
    private static final long SCHEME_KEY_MAX_AGE_MS = 1000L;

    /** Cached terminal fonts — parsing the font file/configuration is expensive and rarely changes. */
    private static TerminalFontResolver.Result sCachedTerminalFonts = null;
    private static String sCachedTypefaceKey = null;
    /** When {@link #sCachedTypefaceKey} was last verified against the font file — see {@link #resolveTerminalFonts()}. */
    private static long sCachedTypefaceCheckedAtMs;
    /** How long the cached typeface key may be trusted before the font file is stat'ed again. */
    private static final long TYPEFACE_KEY_MAX_AGE_MS = 1000L;

    /**
     * Periodic re-validation of the scheme/font key runs on this single background worker so the
     * stat() calls and Monet warm-up no longer land inside a pager settle frame. The first key
     * (and every explicit invalidation) still resolves synchronously; only cache expiry uses it.
     */
    private final java.util.concurrent.ExecutorService mSchemeValidationExecutor =
            TermuxActivityUtils.newDaemonSingleThreadExecutor("termux-scheme-validation");
    /** Main-thread-only flag: a background validation is queued or running for the current generation. */
    private boolean mSchemeValidationInFlight;
    /** Bumped by invalidateAppliedScheme() so results computed before an invalidation are dropped. */
    private int mSchemeValidationGeneration;
    /** A background validation found a new scheme while the pager was moving; apply at IDLE. */
    private boolean mPendingSchemeApply;
    /** Forces the next resolveTerminalTypeface() to verify/parse on the calling thread. */
    private boolean mForceSyncTypeface;

    /**
     * Armed in {@link #onStart()} and consumed by the first landing afterwards: the single disk
     * re-read of the extra-keys session map that recovers profiles written while the activity was
     * stopped.
     */
    private boolean mPendingPostStartRecovery = false;

    /**
     * Armed in {@link #onStart()} only when the activity was recreated, so a normal return from
     * the background does not force a full scheme re-apply on the first tab switch.
     */
    private boolean mPendingPostStartSchemeReapply = false;

    /**
     * Set only for the duration of the synchronous {@link #setCurrentSession} in
     * {@link #onStart()}. On foreground return the stored session is usually the current page, so
     * the call takes the same-index shortcut and runs {@link #onSessionPageSelected} inline; its
     * focus/IME reconcile would run on pre-resume insets and then fight the authoritative
     * {@code runKeyboardRestore()} a few milliseconds later. Scoped to that one call only: a cold
     * start selects its page later (after the async service connect), long after the flag is
     * cleared, and must keep applying focus — the only restore a cold start gets.
     */
    private boolean mDeferFocusApplyToResume = false;

    private final BellPlayer mBellPlayer = new BellPlayer();

    private static final String LOG_TAG = "TermuxTerminalSessionActivityClient";

    public TermuxTerminalSessionActivityClient(TermuxActivity activity) {
        this.mActivity = activity;
        this.mEndScrollFallback = () -> {
            if (mPendingEndScrollSession != null) {
                TermuxSessionTabsController tabs = mActivity.getTermuxSessionTabsController();
                if (tabs != null) {
                    tabs.ops.scrollStripToEnd();
                }
                mPendingEndScrollSession = null;
            }
        };
    }

    /**
     * Should be called when mActivity.onCreate() is called
     */
    public void onCreate() {
        checkForFontAndColors();
    }

    /**
     * Should be called when mActivity.onStart() is called
     */
    public void onStart() {
        // The service has connected, but data may have changed since we were last in the foreground.
        // Get the session stored in shared preferences stored by {@link #onStop} if its valid,
        // otherwise get the last session currently running.
        // Arm BEFORE the onStart landing below. That landing now captures its inputs
        // synchronously but applies them asynchronously on the switch worker; if these flags
        // were armed after the call, the landing's applyPreparedPageSelection() would clear
        // mPendingPostStartRecovery without ever having carried it, losing the post-background
        // extra-keys map reload and recreate scheme re-apply.
        mPendingPostStartRecovery = true;
        mPendingPostStartSchemeReapply = mActivity.isActivityRecreated();
        if (mActivity.getTermuxService() != null) {
            mDeferFocusApplyToResume = true;
            try {
                setCurrentSession(getCurrentStoredSessionOrLast());
            } finally {
                mDeferFocusApplyToResume = false;
            }
            termuxSessionListNotifyUpdated();
        }

        // Re-apply the terminal color scheme now that the session is (re)attached, but ONLY when
        // the activity was recreated (e.g. System Light<->Dark switch). On a recreate, the
        // mColors.reset() inside applyTerminalColorScheme() is skipped during onCreate() because
        // the session is still null, and the session is only (re)attached here -- so without this
        // the persisted terminal keeps its stale palette and only the panel/status-bar repaint.
        // We deliberately guard with isActivityRecreated() so a normal foreground-from-background
        // does NOT reset mColors, which would otherwise wipe shell-set OSC dynamic colors.
        if (mActivity.isActivityRecreated()) {
            // Force a full re-application after a recreate (the palette may be stale).
            mAppliedSchemeKey = null;
            checkForFontAndColors();
        }

        // The current terminal session may have changed while being away, force
        // a refresh of the displayed terminal.
        withTerminalView(TerminalView::onScreenUpdated);
    }

    /**
     * Should be called when mActivity.onResume() is called
     */
    public void onResume() {
        // Warm up the SoundPool so the first bell press is not silent
        // (https://stackoverflow.com/questions/35435625). SoundPool needs a Looper thread, and
        // posting keeps the cost out of the resume transaction; onBell() also loads lazily, so
        // nothing depends on this having run.
        mMainHandler.removeCallbacks(mLoadBellRunnable);
        mMainHandler.post(mLoadBellRunnable);
    }

    private final Runnable mLoadBellRunnable = this::loadBellSoundPool;

    /**
     * Should be called when mActivity.onStop() is called
     */
    public void onStop() {
        // Drop any pending coalesced title refresh so it does not run while stopped.
        mMainHandler.removeCallbacks(mTitleRefreshRunnable);
        mTitleRefreshPending = false;

        setCurrentStoredSession();

        // Release the bell SoundPool resources, specially to prevent exceptions like the following to be thrown
        // java.util.concurrent.TimeoutException: android.media.SoundPool.finalize() timed out after 10 seconds
        // Bell is not played in background anyways
        // Related: https://stackoverflow.com/a/28708351/14686958
        mBellPlayer.release();
    }

    /**
     * Should be called when mActivity.onDestroy() is called. Removes every callback still queued
     * on the activity's handler (visibility-delayed frame/title/bell work and any marshal from the
     * terminal thread) so the destroyed activity is not retained by the main looper.
     */
    public void onDestroy() {
        mDestroyed = true;
        mSchemeValidationExecutor.shutdownNow();
        mMainHandler.removeCallbacksAndMessages(null);
        mTitleRefreshPending = false;
        mPendingTitleExtraKeysRefresh = false;
        mPendingSchemeApply = false;
        mPendingEndScrollSession = null;
        mPendingExtraKeysSession = null;
        mPendingPostStartRecovery = false;
        mPendingPostStartSchemeReapply = false;
        mDeferFocusApplyToResume = false;
        mLastExtraKeysSessionName = null;
        mBellPlayer.release();
    }

    private boolean mDestroyed;

    /**
     * Should be called when mActivity.reloadActivityStyling() is called
     */
    public void onReloadActivityStyling() {
        invalidateAppliedScheme();
        // Re-apply the terminal font size to every bound page. Deliberately before the scheme
        // apply below: a size change re-lays-out the grid, and this way that grid is repainted by
        // the scheme's own pass instead of by a second one.
        applyTerminalFontSizeToAllViews();
        checkForFontAndColors();
        // Scrollbar mark visibility (and its colour once the new scheme is applied) is read
        // from preferences per view, so a styling reload must push it into every bound page.
        forEachBoundTerminalView(TerminalView::refreshScrollbarMarks);

        TermuxService service = mActivity.getTermuxService();
        if (service != null) {
            synchronized (service) {
                for (TermuxSession termuxSession : service.getTermuxSessions()) {
                    TerminalSession session = termuxSession.getTerminalSession();
                    if (session != null) {
                        session.reloadTerminalCursorDefaults();
                    }
                }
            }
        }
    }

    private void runIfVisible(java.lang.Runnable action) {
        if (mDestroyed || !mActivity.isVisible()) {
            return;
        }
        runOnMain(action);
    }

    private void runOnMain(java.lang.Runnable action) {
        if (mDestroyed) {
            return;
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            action.run();
        } else {
            // TerminalSession callbacks (onTextChanged / onTitleChanged) are delivered on the
            // terminal's output thread, not the UI thread. Running them there manipulated the
            // View hierarchy from a background thread (onTitleChanged → termuxSessionListNotifyUpdated
            // → updateTabs → addView → requestLayout), which is not thread-safe. Always marshal
            // onto the main looper.
            mMainHandler.post(() -> {
                if (!mDestroyed) {
                    action.run();
                }
            });
        }
    }

    @Override
    public void onTextChanged(@NonNull TerminalSession changedSession) {
        runIfVisible(() -> {
            // The pager owns which pages repaint while more than one is on screen (a swipe
            // reveals the neighbour before it is selected). Before it is populated there is no
            // window to consult, so keep the original active-view path.
            SessionPagerManager pager = mActivity.getSessionPagerManager();
            if (pager == null || !pager.onSessionTextChanged(changedSession)) {
                if (mActivity.getCurrentSession() == changedSession) {
                    withTerminalView(TerminalView::onScreenUpdated);
                }
            }
            // The overview cards are live previews: repaint the matching card while the overlay
            // is open instead of leaving the bitmap frozen at the moment the overview opened.
            if (mActivity.getSessionOverviewController() != null) {
                mActivity.getSessionOverviewController().onSessionTextChanged(changedSession);
            }
        });
    }

    @Override
    public void onTitleChanged(@NonNull TerminalSession updatedSession) {
        runIfVisible(() -> {
        // Toast suppressed — the user requested no popups on session events.

        if (mPendingEndScrollSession == updatedSession) {
            mPendingEndScrollSession = null;
            mMainHandler.removeCallbacks(mEndScrollFallback);
            TermuxSessionTabsController tabs = mActivity.getTermuxSessionTabsController();
            if (tabs != null) {
                tabs.ops.scrollStripToEnd();
            }
            // Still refresh the tab list so the new title paints.
            termuxSessionListNotifyUpdated();
            return;
        }

        // Animated titles fire OSC 0/2 at 10-30 Hz — coalesce, never rebuild per event.
        scheduleTitleRefresh();
        });
    }

    private void scheduleTitleRefresh() {
        if (mTitleRefreshPending) {
            return;
        }
        mTitleRefreshPending = true;
        mMainHandler.post(mTitleRefreshRunnable);
    }

    /**
     * The coalesced title refresh. Cosmetic only: refreshes tab labels via a pure diff and
     * clamps the active tab into view. Deliberately does NOT run the structural
     * {@link #termuxSessionListNotifyUpdated()} — that is also what kills the per-frame
     * ViewPager2 rebuild that used to happen while the trailing placeholder page was active.
     */
    private void runTitleRefresh() {
        mTitleRefreshPending = false;
        if (mActivity.isFinishing()) {
            return;
        }
        mActivity.runWithTermuxService(service -> {
            TermuxSessionTabsController tabs = mActivity.getTermuxSessionTabsController();
            if (tabs != null) {
                tabs.ops.refreshTabAppearance(service.getTermuxSessions());
            }
            mActivity.onSessionOverviewTitlesChanged();
            // For unnamed sessions the (animated) title doubles as the session name for the
            // extra-keys profile match; the reloadMap=false variant never touches disk. While an
            // overview selection is in flight the pager still points at the old session, but the
            // profile already belongs to the target — keep refreshing the target's name instead of
            // letting the old title put the panel back on the old profile.
            TerminalSession profileSession = (mPendingExtraKeysSession != null)
                    ? mPendingExtraKeysSession : mActivity.getCurrentSession();
            if (profileSession != null) {
                if (mActivity.isPagerScrollInProgress()) {
                    // Do not re-parse the extra-keys session profile inside a swipe/settle frame.
                    // Flushed on IDLE by onPagerSettled() (and superseded by the landing apply).
                    mPendingTitleExtraKeysRefresh = true;
                } else {
                    applySessionExtraKeys(profileSession, false);
                }
            }
        });
    }

    /**
     * Flush work that was parked while the pager was moving. The scheme refresh is always safe
     * to flush; the title-driven extra-keys refresh must wait until any pending landing has been
     * applied (otherwise an earlier title could overwrite the landing's profile afterwards).
     */
    public void onPagerSettled(boolean landingPending) {
        if (mDestroyed) {
            return;
        }
        if (mPendingSchemeApply) {
            mPendingSchemeApply = false;
            checkForFontAndColors();
        }
        if (landingPending || !mPendingTitleExtraKeysRefresh) {
            return;
        }
        mPendingTitleExtraKeysRefresh = false;
        TerminalSession profileSession = (mPendingExtraKeysSession != null)
                ? mPendingExtraKeysSession : mActivity.getCurrentSession();
        if (profileSession != null) {
            applySessionExtraKeys(profileSession, false);
        }
    }

    /**
     * Arms the right-edge reveal for the session just created by a right-swipe-to-add gesture.
     * The pin is applied from {@link #onTitleChanged} once the shell sets the tab's real title,
     * with a 250 ms fallback in case it never emits one.
     */
    public void markPendingEndScrollSession(@NonNull TerminalSession session) {
        mPendingEndScrollSession = session;
        mMainHandler.removeCallbacks(mEndScrollFallback);
        mMainHandler.postDelayed(mEndScrollFallback, 250);
    }

    @Override
    public void onSessionFinished(@NonNull TerminalSession finishedSession) {
        TermuxService service = mActivity.getTermuxService();

        if (service == null || service.wantsToStop()) {
            // The service wants to stop as soon as possible.
            TermuxActivityUtils.finishActivityIfNotFinishing(mActivity);
            return;
        }

        // A finished session that stays in the list (non-zero exit) must leave its overview
        // tab in the finished/error state even though the session list itself did not change.
        mActivity.onSessionOverviewTitlesChanged();

        int index = service.getIndexOfSession(finishedSession);

        // For plugin commands that expect the result back, we should immediately close the session
        // and send the result back instead of waiting fo the user to press enter.
        final boolean isPluginExecutionCommandWithPendingResult =
                isPluginExecutionCommandWithPendingResult(service, index, finishedSession);

        if (shouldAutoRemoveFinishedSession(service, finishedSession,
                isPluginExecutionCommandWithPendingResult)) {
            removeFinishedSession(finishedSession);
        }
    }

    private static boolean isPluginExecutionCommandWithPendingResult(
            @NonNull TermuxService service, int index, @NonNull TerminalSession finishedSession) {
        TermuxSession termuxSession = service.getTermuxSession(index);
        if (termuxSession == null) {
            return false;
        }
        if (!termuxSession.getExecutionCommand()
                .isPluginExecutionCommandWithPendingResult()) {
            return false;
        }
        Logger.logVerbose(LOG_TAG, "The \"" + finishedSession.mSessionName + "\" session will be force finished automatically since result in pending.");
        return true;
    }

    private boolean shouldAutoRemoveFinishedSession(@NonNull TermuxService service,
                                                    @NonNull TerminalSession finishedSession,
                                                    boolean pluginPending) {
        if (mActivity.getPackageManager().hasSystemFeature(PackageManager.FEATURE_LEANBACK)) {
            // On Android TV devices we need to use older behaviour because we may
            // not be able to have multiple launcher icons.
            return service.getTermuxSessionsSize() > 1 || pluginPending;
        }
        // Once we have a separate launcher icon for the failsafe session, it
        // should be safe to auto-close session on exit code '0' or '130'.
        // Also auto-close if killed by signal (negative exit status like -9 for SIGKILL)
        int exitStatus = finishedSession.getExitStatus();
        return exitStatus == 0 || exitStatus == 130 || exitStatus < 0 || pluginPending;
    }

    @Override
    public void onCopyTextToClipboard(@NonNull TerminalSession session, String text) {
        runIfVisible(() -> ShareUtils.copyTextToClipboard(mActivity, text));
    }

    @Override
    public void onPasteTextFromClipboard(@Nullable TerminalSession session) {
        runIfVisible(() -> {
            String text = ShareUtils.getTextStringFromClipboardIfSet(mActivity, true);
            if (text != null) {
                TerminalView tv = mActivity.getTerminalView();
                if (tv != null && tv.mEmulator != null) {
                    tv.mEmulator.paste(text);
                }
            }
        });
    }

    @Override
    public void onBell(@NonNull TerminalSession session) {
        runIfVisible(() -> {
        switch (mActivity.getProperties().getBellBehaviour()) {
            case TermuxPropertyConstants.IVALUE_BELL_BEHAVIOUR_VIBRATE:
                BellHandler.getInstance(mActivity).doBell();
                break;
            case TermuxPropertyConstants.IVALUE_BELL_BEHAVIOUR_BEEP:
                loadBellSoundPool();
                mBellPlayer.play();
                break;
            case TermuxPropertyConstants.IVALUE_BELL_BEHAVIOUR_IGNORE:
                break;
            default: break;
        }
        });
    }

    @Override
    public void onColorsChanged(@NonNull TerminalSession changedSession) {
        if (mActivity.getCurrentSession() == changedSession) {
            updateBackgroundColor();
            // The palette changed: every cell may resolve to a different color even though no cell
            // content changed, which dirty-row tracking cannot see. Force a full repaint — on every
            // bound page, not just the active one: a background session can emit OSC 4/11 as well,
            // and its page would otherwise keep the old palette until some unrelated repaint
            // happens to cover it.
            invalidateAllTerminalViews(null, false);
        }
        // Prompt marks use each session's scheme foreground, so a palette change must recolour
        // them too. invalidate() alone does not reach updateScrollbarMarks(). Do this even for a
        // background session: its bound page would otherwise keep the old mark colour.
        forEachBoundTerminalView(TerminalView::updateScrollbarMarks);
        TermuxSessionTabsController tabs = mActivity.getTermuxSessionTabsController();
        if (tabs != null) {
            tabs.ops.refreshSessionProgress(changedSession);
            tabs.ops.refreshSessionStatus(changedSession);
        }
        // A palette change also changes the progress ink and the status-bar base used by the
        // overview pill. refreshTitles() is a no-op while the overview is closed.
        runIfVisible(mActivity::onSessionOverviewTitlesChanged);
    }

    @Override
    public void onTerminalProgressChanged(@NonNull TerminalSession session) {
        // The overview card mirrors the same OSC 9;4 value. refreshTitles() is a no-op while the
        // overview is closed, so this stays off the hot path for an ordinary terminal session.
        runIfVisible(mActivity::onSessionOverviewTitlesChanged);
        // The window surface owns the band while the status bar is visible; the terminal page
        // owns it in fullscreen. Both are refreshed from the active session only.
        mActivity.refreshWindowProgress();
        // The session's tab background is a tab-sized status bar and follows this session even
        // when its page is not the one currently on screen.
        TermuxSessionTabsController tabs = mActivity.getTermuxSessionTabsController();
        if (tabs != null) {
            tabs.ops.refreshSessionProgress(session);
        }
        androidx.viewpager2.widget.ViewPager2 pager = mActivity.getTerminalPager();
        if (pager == null || !(pager.getAdapter() instanceof TerminalPagerAdapter)) {
            return;
        }
        TerminalView view = ((TerminalPagerAdapter) pager.getAdapter()).getViewForSession(session);
        if (view != null) {
            view.invalidate();
        }
    }

    @Override
    public void onTerminalCommandStarted(@NonNull TerminalSession session, long generation,
                                         long startedAtMillis) {
        refreshCommandStatus(session);
    }

    @Override
    public void onTerminalCommandFinished(@NonNull TerminalSession session, int exitCode,
                                          long generation, @Nullable String commandLine,
                                          @Nullable String error) {
        refreshCommandStatus(session);
    }

    @Override
    public void onTerminalCommandStatusReset(@NonNull TerminalSession session) {
        refreshCommandStatus(session);
    }

    @Override
    public void onTerminalCommandStatusDisplayChanged(@NonNull TerminalSession session) {
        refreshCommandStatus(session);
    }

    @Override
    public void onTerminalPromptMarksDisplayChanged(@NonNull TerminalSession session) {
        runOnMain(() -> {
            TerminalView view = findBoundTerminalView(session);
            if (view != null) {
                view.refreshScrollbarMarks();
            }
        });
    }

    @Nullable
    private TerminalView findBoundTerminalView(@NonNull TerminalSession session) {
        androidx.viewpager2.widget.ViewPager2 pager = mActivity.getTerminalPager();
        if (pager != null && pager.getAdapter() instanceof TerminalPagerAdapter) {
            TerminalView view =
                ((TerminalPagerAdapter) pager.getAdapter()).getViewForSession(session);
            if (view != null) {
                return view;
            }
        }
        return mActivity.getCurrentSession() == session ? mActivity.getTerminalView() : null;
    }

    /** Repaint the tab status and the overview card for one OSC 133 transition. */
    private void refreshCommandStatus(@NonNull TerminalSession session) {
        TermuxSessionTabsController tabs = mActivity.getTermuxSessionTabsController();
        if (tabs != null) {
            tabs.ops.refreshSessionStatus(session);
        }
        // The overview card mirrors the same status. refreshTitles() is a no-op while it is closed.
        runIfVisible(mActivity::onSessionOverviewTitlesChanged);
    }

    @Override
    public void onTerminalProgramStatusChanged(@NonNull TerminalSession session) {
        // The overview card and an open agent sheet are refreshed by the same pass.
        mActivity.onTerminalProgramStatusChanged(session);
    }

    @Override
    public void onTerminalCwdChanged(@NonNull TerminalSession session) {
        // getCwd() already prefers the OSC 7 value; this callback lets any cwd-dependent UI
        // refresh immediately instead of waiting for a title or selection change.
        runIfVisible(mActivity::onSessionOverviewTitlesChanged);
    }

    @Override
    public void onTerminalCursorStateChange(boolean enabled) {
        // Do not start cursor blinking thread if activity is not visible
        if (enabled && !mActivity.isVisible()) {
            Logger.logVerbose(LOG_TAG, "Ignoring call to start cursor blinking since activity is not visible");
            return;
        }

        TermuxTerminalViewClient viewClient = mActivity.getTermuxTerminalViewClient();
        if (viewClient != null) {
            viewClient.setTerminalCursorBlinkerState(enabled, false);
        } else {
            withTerminalView(terminalView -> terminalView.setTerminalCursorBlinkerState(enabled, false));
        }
    }

    @Override
    public void setTerminalShellPid(@NonNull TerminalSession terminalSession, int pid) {
        TermuxService service = mActivity.getTermuxService();
        if (service == null) {
            return;
        }

        TermuxSession termuxSession = service.getTermuxSessionForTerminalSession(terminalSession);
        if (termuxSession != null)
        {
            termuxSession.getExecutionCommand().mPid = pid;
        }
    }

    /**
     * Should be called when mActivity.onResetTerminalSession() is called
     */
    public void onResetTerminalSession() {
        // Ensure blinker starts again after reset if cursor blinking was disabled before reset like
        // with "tput civis" which would have called onTerminalCursorStateChange()
        TermuxTerminalViewClient viewClient = mActivity.getTermuxTerminalViewClient();
        if (viewClient != null) {
            viewClient.setTerminalCursorBlinkerState(true);
        } else {
            withTerminalView(terminalView -> terminalView.setTerminalCursorBlinkerState(false, true));
        }
    }

    @Override
    public Integer getTerminalCursorStyle() {
        return mActivity.getProperties().getTerminalCursorStyle();
    }

    @Override
    public Boolean getTerminalCursorBlinkEnabled() {
        return mActivity.getProperties().getTerminalCursorBlinkEnabled();
    }

    private void loadBellSoundPool() {
        mBellPlayer.load(mActivity);
    }

    /**
     * The bell's lazily created {@link SoundPool}. The pool is released when the activity stops:
     * leaving it alive across a stop trips {@code SoundPool.finalize()} timeouts.
     */
    private static final class BellPlayer {

        private SoundPool mSoundPool;
        private int mSoundId;

        private BellPlayer() {
        }

        synchronized void load(@NonNull Context context) {
            if (mSoundPool != null) {
                return;
            }
            mSoundPool = new SoundPool.Builder().setMaxStreams(1).setAudioAttributes(
                new AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).build()).build();

            try {
                mSoundId = mSoundPool.load(context, com.termux.shared.R.raw.bell, 1);
            } catch (Exception e) {
                // Catch java.lang.RuntimeException: Unable to resume activity {com.termux/com.termux.app.TermuxActivity}: android.content.res.Resources$NotFoundException: File res/raw/bell.ogg from drawable resource ID
                logFailure("Failed to load bell sound pool", e);
            }
        }

        synchronized void play() {
            if (mSoundPool != null) {
                mSoundPool.play(mSoundId, 1.f, 1.f, 1, 0, 1.f);
            }
        }

        synchronized void release() {
            if (mSoundPool != null) {
                mSoundPool.release();
                mSoundPool = null;
            }
        }

    }

    public void setCurrentSession(TerminalSession session) {
        setCurrentSession(session, true);
    }

    public void setCurrentSession(TerminalSession session, boolean showToast) {
        setCurrentSession(session, showToast, true);
    }

    /**
     * Switch to the given session. In the horizontal-pager model each session has its own
     * TerminalView (bound by {@link TerminalPagerAdapter}), so switching means scrolling the
     * pager to that page. The {@code onPageSelected} callback then re-points the activity's active
     * {@code mTerminalView} and runs the per-session bookkeeping via {@link #onSessionPageSelected}.
     *
     * @param animate if true the pager smoothly scrolls through the intermediate pages (keyboard
     *                shortcuts, sessions list, and tab taps in coupled strip mode, where the strip
     *                follows the pager's scroll progress); if false it jumps straight to the target
     *                page with no animation and no intermediate {@code onPageScrolled} events (a
     *                tab click in ordinary mode), so no in-between tab gets highlighted.
     */
    public void setCurrentSession(TerminalSession session, boolean showToast, boolean animate) {
        setCurrentSession(session, showToast, animate, false);
    }

    /**
     * As {@link #setCurrentSession(TerminalSession, boolean, boolean)}, but lets the caller put
     * the tab strip in its final position without the usual centre animation. The all-sessions
     * overview uses this because it has already positioned the strip behind its opaque overlay;
     * animating it again would be a second, visible transition after the terminal expansion.
     */
    public void setCurrentSession(TerminalSession session, boolean showToast, boolean animate,
                                  boolean immediateTabScroll) {
        setCurrentSession(session, showToast, animate, immediateTabScroll, true);
    }

    /**
     * As above, but lets the caller suppress the strip's centre scroll. A close-heir switch uses
     * {@code false}: the close animation owns the row's width/scroll geometry until removal, and
     * a centre scroll started at click time would race that animation.
     */
    public void setCurrentSession(TerminalSession session, boolean showToast, boolean animate,
                                  boolean immediateTabScroll, boolean scrollTabStrip) {
        if (session == null) {
            return;
        }

        // Switching sessions invalidates any in-flight shell-completion context
        // (cwd, cwd-bound candidates, running bash subprocess). Dismiss the
        // autocomplete popup so stale candidates from the old session don't linger.
        mActivity.dismissAutoCompleteSuggestions();

        // If the pager has not been populated yet (e.g. onStart restored the stored session before
        // onServiceConnected filled the adapter), remember it and bail; syncTerminalPagerToService()
        // will select it once sessions exist.
        if (!isPagerReady(mActivity.getTerminalPager())) {
            mActivity.setPendingInitialSession(session);
            return;
        }

        int index = TermuxService.indexOfSession(mActivity.getTermuxService(), session);
        if (index < 0) {
            return;
        }

        SessionPagerManager pagerManager = mActivity.getSessionPagerManager();
        if (pagerManager == null) {
            return;
        }
        // One landing owns the pager move, the active index, the tab highlight and the
        // per-session bookkeeping. This includes the "already on this page" case, where
        // ViewPager2 would otherwise silently skip its callback.
        int landed = pagerManager.landOnSession(session, index, animate);
        if (landed < 0) {
            return;
        }

        // Tab click (animate == false): no intermediate onPageScrolled events, so centre the
        // selected tab ourselves from the strip's current scroll position. Scroll-only — the
        // highlight stays solely with the landing. A close-heir caller passes false because its
        // close animation still owns the row geometry until the tab is removed.
        scrollToLandedTab(session, landed, animate, immediateTabScroll, scrollTabStrip);
    }

    private void scrollToLandedTab(TerminalSession session, int landed, boolean animate,
                                   boolean immediateTabScroll, boolean scrollTabStrip) {
        if (animate || !scrollTabStrip) {
            return;
        }
        TermuxSessionTabsController tabs = mActivity.getTermuxSessionTabsController();
        if (tabs != null) {
            tabs.ops.scrollToTabSession(session, landed, immediateTabScroll);
        }
    }

    private static boolean isPagerReady(androidx.viewpager2.widget.ViewPager2 pager) {
        return pager != null && pager.getAdapter() != null
                && pager.getAdapter().getItemCount() > 0;
    }

    /**
     * Snapshot fields shared by the captured inputs and the worker-prepared selection for a
     * pager landing. Both are immutable hand-offs across the switch worker boundary.
     */
    abstract static class PageSwitchSnapshot {
        final TerminalSession session;
        @Nullable final String sessionName;
        final boolean isNight;
        final boolean deferFocusApply;
        final boolean deferInputHandoff;
        final boolean forceSchemeReapply;

        PageSwitchSnapshot(TerminalSession session, @Nullable String sessionName, boolean isNight,
                           boolean deferFocusApply, boolean deferInputHandoff,
                           boolean forceSchemeReapply) {
            this.session = session;
            this.sessionName = sessionName;
            this.isNight = isNight;
            this.deferFocusApply = deferFocusApply;
            this.deferInputHandoff = deferInputHandoff;
            this.forceSchemeReapply = forceSchemeReapply;
        }
    }

    /**
     * Main-thread inputs captured when a pager landing starts. Immutable; handed to the switch
     * worker so it never reads activity state concurrently.
     */
    public static final class PageSwitchInputs extends PageSwitchSnapshot {
        final boolean reloadExtraKeysMap;
        @Nullable final String lastExtraKeysSessionName;
        final Context appContext;
        final TermuxAppSharedPreferences prefs;
        final TermuxAppSharedProperties properties;
        @Nullable final TermuxTerminalExtraKeys extraKeys;
        @Nullable final String knownTypefaceKey;

        PageSwitchInputs(TerminalSession session, @Nullable String sessionName, boolean isNight,
                         boolean deferFocusApply, boolean deferInputHandoff,
                         boolean forceSchemeReapply,
                         boolean reloadExtraKeysMap, @Nullable String lastExtraKeysSessionName,
                         Context appContext, TermuxAppSharedPreferences prefs,
                         TermuxAppSharedProperties properties,
                         @Nullable TermuxTerminalExtraKeys extraKeys,
                         @Nullable String knownTypefaceKey) {
            super(session, sessionName, isNight, deferFocusApply, deferInputHandoff,
                    forceSchemeReapply);
            this.reloadExtraKeysMap = reloadExtraKeysMap;
            this.lastExtraKeysSessionName = lastExtraKeysSessionName;
            this.appContext = appContext;
            this.prefs = prefs;
            this.properties = properties;
            this.extraKeys = extraKeys;
            this.knownTypefaceKey = knownTypefaceKey;
        }

        /** True when the focus/IME hand-off must wait for the prepared landing at IDLE. */
        public boolean defersEarlyInputHandoff() {
            return deferFocusApply || deferInputHandoff;
        }
    }

    /**
     * Worker-prepared result of a page switch. Filled on the switch worker and consumed on the
     * main thread after the pager reaches IDLE.
     */
    public static final class PreparedPageSelection extends PageSwitchSnapshot {
        @Nullable final String schemeKey;
        @Nullable final String fontKey;
        @Nullable final TerminalFontResolver.Result newFonts;
        @Nullable final String cwd;
        final boolean applyExtraKeysAtIdle;
        @Nullable final TermuxTerminalExtraKeys extraKeys;
        @Nullable final TermuxTerminalExtraKeys.PreparedSessionProfile extraKeysProfile;

        PreparedPageSelection(TerminalSession session, @Nullable String sessionName, boolean isNight,
                              boolean deferFocusApply, boolean deferInputHandoff,
                              boolean forceSchemeReapply,
                              @Nullable String schemeKey, @Nullable String fontKey,
                              @Nullable TerminalFontResolver.Result newFonts, @Nullable String cwd,
                              boolean applyExtraKeysAtIdle,
                              @Nullable TermuxTerminalExtraKeys extraKeys,
                              @Nullable TermuxTerminalExtraKeys.PreparedSessionProfile extraKeysProfile) {
            super(session, sessionName, isNight, deferFocusApply, deferInputHandoff,
                    forceSchemeReapply);
            this.schemeKey = schemeKey;
            this.fontKey = fontKey;
            this.newFonts = newFonts;
            this.cwd = cwd;
            this.applyExtraKeysAtIdle = applyExtraKeysAtIdle;
            this.extraKeys = extraKeys;
            this.extraKeysProfile = extraKeysProfile;
        }
    }

    /**
     * Capture the main-thread state for a pager landing. Mirrors the synchronous prelude of
     * {@link #onSessionPageSelected} without doing any heavy work: consumes the one-shot
     * post-start recovery flags, clears the overview profile override, publishes the visible
     * session and snapshots the immutable inputs for the background worker.
     */
    @NonNull
    public PageSwitchInputs capturePageSelectionInputs(@NonNull TerminalSession session) {
        mActivity.publishVisibleTerminalSession(session);
        mPendingExtraKeysSession = null;

        // Kept armed until the prepared landing actually applies: if this landing is
        // superseded before reaching IDLE, the next landing must still carry the one-shot
        // post-start scheme re-apply / extra-keys map reload.
        final boolean forceSchemeReapply = mPendingPostStartSchemeReapply;
        final boolean reloadExtraKeysMap = mPendingPostStartRecovery;
        // While the overview closes, its focus-restore latch is still armed for one frame and
        // isImeSyncAllowed() is false. Applying the focus/IME hand-off now would retire the switch
        // transaction before the controller could issue its one show/hide; wait for IDLE instead.
        final boolean deferInputHandoff = mActivity.isSessionOverviewShowing()
                || mActivity.isSessionOverviewRestoringFocus();

        return new PageSwitchInputs(
                session,
                resolveSessionName(session),
                TermuxActivity.isNightModeActive(),
                mDeferFocusApplyToResume,
                deferInputHandoff,
                forceSchemeReapply,
                reloadExtraKeysMap,
                mLastExtraKeysSessionName,
                mActivity.getApplicationContext(),
                mActivity.getPreferences(),
                mActivity.getProperties(),
                mActivity.getTermuxTerminalExtraKeys(),
                sCachedTypefaceKey);
    }

    /**
     * Worker-side preparation for a page switch: fresh scheme key (with Monet warmed up), font
     * key/typeface parse, cwd readlink and — only for landings whose early hand-off is deferred
     * (resume/overview) — the extra-keys profile parse. Touches no views and does not mutate the
     * applied-scheme/activity state; the result is applied by
     * {@link #applyPreparedPageSelection(PreparedPageSelection)} on the main thread at IDLE.
     */
    @NonNull
    public PreparedPageSelection preparePageSelectionOnWorker(@NonNull PageSwitchInputs in) {
        String schemeKey = prepareSchemeKeyOnWorker(in.isNight, in.appContext, in.prefs,
                "Background scheme key preparation failed");
        final PreparedFont font = prepareFontOnWorker(in.knownTypefaceKey,
                "Background typeface preparation failed");

        String cwd = null;
        try {
            cwd = in.session.getCwd();
        } catch (Exception ignored) {
            // Process may have exited; the main-thread history consumer tolerates null.
        }

        // Ordinary landings switch the extra-keys profile immediately in
        // applyPageSelectionInputsEarly(), alongside the keyboard follow-target hand-off. Only a
        // deferred landing (resume restore, overview close) waits for the IDLE apply.
        final boolean extraKeysNameChanged = in.reloadExtraKeysMap
                || !TextUtils.equals(in.sessionName, in.lastExtraKeysSessionName);
        final boolean applyExtraKeysAtIdle = in.defersEarlyInputHandoff()
                && extraKeysNameChanged;
        TermuxTerminalExtraKeys.PreparedSessionProfile extraKeysProfile = null;
        if (applyExtraKeysAtIdle && in.extraKeys != null) {
            extraKeysProfile = in.extraKeys.prepareSessionProfile(
                    in.properties, in.sessionName, in.reloadExtraKeysMap);
        }

        return new PreparedPageSelection(
                in.session, in.sessionName, in.isNight, in.deferFocusApply,
                in.deferInputHandoff, in.forceSchemeReapply, schemeKey, font.key,
                font.fonts, cwd, applyExtraKeysAtIdle, in.extraKeys,
                extraKeysProfile);
    }

    /**
     * Main-thread first phase of a page switch: apply the lightweight per-session text-input
     * state (panel visibility/text/caret and, when not deferred to resume, the focus plan and
     * IME policy) and the session's extra-keys profile as soon as the landing target is known,
     * while the pager may still be settling. Heavy worker-prepared data stays IDLE-gated in
     * {@link #applyPreparedPageSelection(PreparedPageSelection)}.
     *
     * <p>The extra-keys profile deliberately follows the same timing as the keyboard state in
     * follow-tab-switch mode: the transition to the selected tab starts, and the panel switches
     * to the target profile immediately instead of waiting for the pager to reach IDLE.</p>
     *
     * <p>The resume restore path ({@code deferFocusApply}) owns focus/IME itself, so its panel
     * apply and transaction cancellation stay in the prepared landing at IDLE. A landing taken
     * while the overview still holds its focus-restore latch also defers here, because the IME
     * sync would be blocked during settle and the switch transaction would be retired unused.</p>
     */
    public void applyPageSelectionInputsEarly(@NonNull TerminalSession session,
                                              @NonNull PageSwitchInputs inputs) {
        if (mDestroyed || inputs.defersEarlyInputHandoff()) {
            return;
        }
        mActivity.applyTextInputVisibilityForSession(session);
        // Start the extra-keys profile switch with the transition itself. The worker path stays
        // as the IDLE fallback for deferred landings.
        applySessionExtraKeys(inputs.sessionName, inputs.reloadExtraKeysMap);
    }

    /**
     * Main-thread application of a prepared page switch. Must be called while the pager is IDLE.
     * Applies the colour scheme/typeface only when the identity really changed, finishes any
     * deferred panel/focus/IME hand-off, then updates the background, cwd history and extra-keys
     * profile.
     */
    public void applyPreparedPageSelection(@NonNull PreparedPageSelection p) {
        if (mDestroyed) {
            return;
        }

        // One-shot recovery flags are consumed now that this prepared landing applied.
        mPendingPostStartRecovery = false;
        if (p.forceSchemeReapply) {
            mPendingPostStartSchemeReapply = false;
            resetAppliedSchemeState();
        }

        if (TermuxActivity.isNightModeActive() != p.isNight) {
            // The theme flipped while the worker was preparing; resolve on the main thread now
            // that the pager is at rest.
            checkForFontAndColors();
        } else {
            final long now = SystemClock.uptimeMillis();
            if (p.fontKey != null) {
                if (p.newFonts != null) {
                    sCachedTerminalFonts = p.newFonts;
                    sCachedTypefaceKey = p.fontKey;
                }
                sCachedTypefaceCheckedAtMs = now;
                mForceSyncTypeface = false;
            }
            if (p.schemeKey != null) {
                mCachedSchemeKey = p.schemeKey;
                mCachedSchemeKeyIsNight = p.isNight;
                mCachedSchemeKeyBuiltAtMs = now;
                if (!p.schemeKey.equals(mAppliedSchemeKey)) {
                    mAppliedSchemeKey = p.schemeKey;
                    applyTerminalColorScheme(p.isNight, p.schemeKey);
                }
            } else if (p.forceSchemeReapply) {
                // Could not prepare a fresh key in the background; fall back at rest.
                checkForFontAndColors();
            }
        }

        updateBackgroundColor();

        if (p.deferFocusApply) {
            // Resume restore owns focus/IME for this landing; do not leave its transaction open.
            // Non-deferred landings already applied the panel/focus/IME hand-off in
            // applyPageSelectionInputsEarly(), so only this resume-deferred case runs here.
            // If the keyboard will stay hidden, collapse the remembered panel now so it never
            // sits on screen without its keyboard while the restore waits for layout/focus.
            final SessionUiStateStore store = mActivity.getTextInputState();
            final ImeStateController imeController = mActivity.getImeController();
            if (imeController != null && store.hasVisible(p.session.mHandle)
                    && !imeController.resolvePanelVisibleForRestore(
                        store.isVisible(p.session.mHandle),
                        store.isSoftKeyboardIntent(p.session))) {
                imeController.collapsePanelForHiddenKeyboard(p.session);
            }
            mActivity.applyTextInputVisibilityForSession(p.session, false);
            mActivity.cancelTabSwitchInputTransactionFor(p.session);
        } else if (p.deferInputHandoff) {
            // The landing came from a closing overview whose focus-restore latch blocked the IME
            // sync during settle. The pager is at rest now; a terminal selected from the overview
            // lands with neither the input panel nor the keyboard shown, even if that session
            // remembered the panel as open.
            mActivity.getTextInputState().setVisible(p.session.mHandle, false);
            mActivity.getTextInputState().setFocusOnInput(p.session, false);
            mActivity.applyTextInputVisibilityForSession(p.session);
        }

        mActivity.recordCurrentDirectory(p.cwd);
        mActivity.onHistoryDirectoryChanged(p.cwd);

        if (p.applyExtraKeysAtIdle) {
            mLastExtraKeysSessionName = p.sessionName;
            if (p.extraKeysProfile != null && p.extraKeys != null) {
                p.extraKeys.applyPreparedSessionProfile(p.extraKeysProfile);
            }
        }

        // This landing was one of the steps that can collapse/rewrite the input panel. A picker
        // insertion that arrived before it settled is applied now, after this final writer.
        mActivity.tryApplyPendingAttachmentInsertion();
    }

    /**
     * Per-session bookkeeping for the page the user just landed on. Kept separate from
     * {@link #setCurrentSession} so a swipe does not re-trigger a pager scroll / toast loop.
     */
    public void onSessionPageSelected(TerminalSession session) {
        if (session == null) {
            return;
        }
        mActivity.publishVisibleTerminalSession(session);

        // The overview may have applied this session's profile while the panel was still hidden.
        // The real page selection now owns the profile, including any title change that happened
        // during the closing flight.
        mPendingExtraKeysSession = null;

        // Re-apply the terminal font/color scheme after the session is attached. This is required
        // after a hot theme swap (recreate / system day-night change): the previously-attached
        // session is re-bound to a brand-new TerminalView here, and a checkForFontAndColors() that
        // ran earlier (e.g. from onServiceConnected) may have executed before the emulator was
        // bound to the new view, so its repaint would have been silently dropped. Re-applying now
        // guarantees the terminal matches the current night mode.
        // On the first page selection after a recreate force a real application;
        // every other switch hits the gate in checkForFontAndColors() and is a cheap no-op.
        if (mPendingPostStartSchemeReapply) {
            mPendingPostStartSchemeReapply = false;
            invalidateAppliedScheme();
        }
        checkForFontAndColors();

        // NOTE: the session-change toast path (notifyOfSessionChange()) was removed — the user
        // requested no popups when switching tabs.
        updateBackgroundColor();

        // Tab titles are already populated when the session was created (via
        // termuxSessionListNotifyUpdated / onTitleChanged).  We deliberately skip
        // updateTabs() here because calling populateTabView() for ALL tabs triggers
        // setText() → requestLayout() on every tab, causing a full re-layout pass.
        // This layout pass runs DURING the pager smooth scroll (onPageSelected fires
        // at scroll START for setCurrentItem(true), before the animation completes),
        // shifting tab positions mid-animation and producing the visible "jump" on
        // non-adjacent tab switches.

        // Apply the per-session text input panel visibility state for the new session.
        // This also restores the saved text input content (single restore site — avoids
        // double restore on tab switch, which previously widened a race with the deferred
        // auto-complete recompute).
        // Slot visibility + text are ALWAYS applied. Focus and the IME reconcile are skipped while
        // returning from the background, because TermuxActivity.onResume() -> runKeyboardRestore()
        // is the single authority for them (P1-5).
        if (mDeferFocusApplyToResume) {
            mActivity.applyTextInputVisibilityForSession(session, false);
        } else {
            mActivity.applyTextInputVisibilityForSession(session);
        }

        // Record the newly-current session's working directory into the
        // recent-directories history (for the "new tab" button popup) and swap the
        // per-directory message history. The cwd is a /proc/<pid>/cwd readlink, so it is
        // resolved OFF the UI thread (P3-2) and the result posted back to the main thread for
        // both consumers; a tab switch never blocks on the disk read.
        mActivity.getCurrentSessionCwdAsync(cwd -> {
            mActivity.recordCurrentDirectory(cwd);
            mActivity.onHistoryDirectoryChanged(cwd);
        });

        // Session-name based extra-keys profile switching. The property map is re-read from disk
        // once per (re)start (that is what recovers profiles saved while the activity was stopped);
        // every subsequent switch uses the cheap in-memory match.
        final boolean reloadExtraKeysMap = mPendingPostStartRecovery;
        mPendingPostStartRecovery = false;
        applySessionExtraKeys(session, reloadExtraKeysMap);
    }

    public void switchToSession(boolean forward) {
        TermuxService service = mActivity.getTermuxService();
        if (service == null) {
            return;
        }

        TerminalSession currentTerminalSession = mActivity.getCurrentSession();
        int index = service.getIndexOfSession(currentTerminalSession);
        int size = service.getTermuxSessionsSize();
        if (forward) {
            if (++index >= size) {
                index = 0;
            }
        } else {
            if (--index < 0) {
                index = size - 1;
            }
        }

        setCurrentSessionByIndex(service, index);
    }

    public void switchToSession(int index) {
        TermuxService service = mActivity.getTermuxService();
        if (service == null) {
            return;
        }

        setCurrentSessionByIndex(service, index);
    }

    /** Make the session at {@code index} current when it exists (shared by both switch overloads). */
    private void setCurrentSessionByIndex(@NonNull TermuxService service, int index) {
        TermuxSession termuxSession = service.getTermuxSession(index);
        if (termuxSession != null)
        {
            setCurrentSession(termuxSession.getTerminalSession());
        }
    }

    /** Run {@code action} on the active terminal view when one exists. */
    private void withTerminalView(@NonNull TerminalViewAction action) {
        TerminalView terminalView = mActivity.getTerminalView();
        if (terminalView != null) {
            action.apply(terminalView);
        }
    }

    @SuppressLint("InflateParams")
    public void renameSession(final TerminalSession sessionToRename) {
        if (sessionToRename == null) {
            return;
        }

        TextInputDialogUtils.textInput(mActivity, R.string.title_rename_session, sessionToRename.mSessionName, R.string.action_rename_session_confirm, text -> {
            renameSession(sessionToRename, text);
            termuxSessionListNotifyUpdated();
        }, -1, null, -1, null, null);
    }

    private void renameSession(TerminalSession sessionToRename, String text) {
        if (sessionToRename == null) {
            return;
        }
        sessionToRename.mSessionName = text;
        TermuxService service = mActivity.getTermuxService();
        if (service != null) {
            TermuxSession termuxSession = service.getTermuxSessionForTerminalSession(sessionToRename);
            if (termuxSession != null)
            {
                termuxSession.getExecutionCommand().shellName = text;
            }
            // The displayed tab name changed, so the OSC 133 tab prefix rule may now match
            // differently.
            service.refreshOsc133Filters();
        }
        // Session-name based extra-keys: re-evaluate if the renamed session is the active one.
        if (mActivity.getCurrentSession() == sessionToRename) {
            applySessionExtraKeys(sessionToRename);
        }
    }

    /**
     * Apply a session's extra-keys profile before the overview slides the panel back in.
     *
     * <p>The overview moves the pager only after its closing flight, but the panel starts
     * returning at the start of that flight. Applying here keeps the whole return on the target
     * profile. The page is still the one being left, so the target is remembered here as well:
     * title refreshes during the flight must not put the hidden panel back on the old profile.
     * The real {@link #onSessionPageSelected(TerminalSession)} clears the override.</p>
     */
    public void prepareSessionExtraKeysForOverview(@NonNull TerminalSession session) {
        mPendingExtraKeysSession = session;
        applySessionExtraKeys(session, true);
    }

    /**
     * Undo a pending overview profile when its selection is cancelled. The current session has
     * not changed, so its profile is restored while the panel is still hidden.
     */
    public void cancelSessionExtraKeysForOverview() {
        if (mPendingExtraKeysSession == null) {
            return;
        }
        mPendingExtraKeysSession = null;
        TerminalSession current = mActivity.getCurrentSession();
        if (current != null) {
            applySessionExtraKeys(current, false);
        }
    }

    /**
     * Notify the extra-keys controller of the active session's name so a session-name based
     * layout profile (property "extra-keys-session") can be applied. Priority vs the
     * process-based context is handled inside the controller.
     *
     * @param reloadMap when true (navigation events: tab switch, rename) the property is
     *                  re-read from disk first — recovering profiles saved while this
     *                  activity was stopped and missed the reload broadcast. When false
     *                  (high-frequency title path) only the in-memory match runs, and the
     *                  whole call is skipped while the resolved name is unchanged.
     */
    /** Convenience overload of {@link #applySessionExtraKeys(TerminalSession, boolean)} with {@code reloadMap = true}. */
    private void applySessionExtraKeys(@NonNull TerminalSession session) {
        applySessionExtraKeys(session, true);
    }

    private void applySessionExtraKeys(@NonNull TerminalSession session, boolean reloadMap) {
        // mSessionName is null for unnamed sessions, so prefer it, then the emulator
        // title (what the tab shows). Both null -> no profile match -> default layout.
        applySessionExtraKeys(resolveSessionName(session), reloadMap);
    }

    private void applySessionExtraKeys(@Nullable String sessionName, boolean reloadMap) {
        if (!reloadMap && TextUtils.equals(sessionName, mLastExtraKeysSessionName)) {
            return;
        }
        mLastExtraKeysSessionName = sessionName;
        TermuxTerminalExtraKeys extraKeys = mActivity.getTermuxTerminalExtraKeys();
        if (extraKeys == null) {
            return;
        }
        if (reloadMap) {
            extraKeys.reloadSessionMap();
        }
        extraKeys.onSessionNameChanged(sessionName);
    }

    @Nullable
    private static String resolveSessionName(@NonNull TerminalSession session) {
        String sessionName = session.mSessionName;
        if (TextUtils.isEmpty(sessionName)) {
            sessionName = session.getTitle();
        }
        return TextUtils.isEmpty(sessionName) ? null : sessionName;
    }

    /**
     * How the freshly-created session should be presented to the user.
     * <ul>
     *   <li>{@link #SELECT_AND_SCROLL} — select the new page via the pager
     *       ({@link #setCurrentSession}) and scroll the tab strip to its right end so the new
     *       tab and the trailing (+) button are fully revealed. Used by the "+" button, the
     *       directory-history popup and keyboard shortcuts.</li>
     *   <li>{@link #CALLER_MANAGED} — do NOT select or scroll; the caller already has the pager
     *       parked on the placeholder slot (right-swipe-to-add) and manages selection/bookkeeping
     *       itself so the transition reads as a normal tab-to-tab swipe with no jump.</li>
     *   <li>{@link #APPEND_WITHOUT_SELECT} — append the session tab and reveal it at the strip's
     *       right end, but keep the current page active. Used by the overview's "+" tap, where
     *       adding a card must not silently switch the terminal behind the overlay.</li>
     * </ul>
     */
    public enum NewSessionSelectMode {
        SELECT_AND_SCROLL,
        CALLER_MANAGED,
        APPEND_WITHOUT_SELECT
    }

    /**
     * Return the working directory of the current terminal session, or {@code null} if there is
     * no activity or no current session. Used to resolve the default working directory for a
     * freshly-created session from the session the user is currently looking at.
     */
    @Nullable
    public static String getCurrentSessionCwd(@Nullable TermuxActivity activity) {
        if (activity == null) {
            return null;
        }
        TerminalSession session = activity.getCurrentSession();
        return (session != null) ? session.getCwd() : null;
    }

    public static final String PREF_NEW_TAB_IN_ACTIVE_SESSION_DIRECTORY =
            TermuxAppConstants.Preferences.NEW_TAB_IN_ACTIVE_SESSION_DIRECTORY;

    /**
     * The working directory for an add-tab path that was not handed one: with the switch on, the
     * directory of the currently selected session; with it off, the configured default. Read per
     * call, never cached — the "+" button and the right-swipe commit resolve at different instants
     * and each must use the session that was selected at its own moment.
     *
     * @return null if the switch is on but no session can be read; {@link #createNewSession} then
     *         falls back to the default working directory.
     */
    @Nullable
    public static String resolveNewTabDirectory(@NonNull TermuxActivity activity) {
        final boolean inheritActive = activity.getSharedPreferences(TermuxAppConstants.Preferences.FILE_NAME, Context.MODE_PRIVATE)
                .getBoolean(PREF_NEW_TAB_IN_ACTIVE_SESSION_DIRECTORY, false);
        if (!inheritActive) {
            return activity.getProperties().getDefaultWorkingDirectory();
        }
        return getCurrentSessionCwd(activity);
    }

    /**
     * Initialize a freshly-created session's emulator on a background thread so the JNI fork
     * (PTY setup) does not block the UI thread during the first pager layout pass, then sync the
     * pager to the service on the UI thread once the subprocess is alive. Used for the cold-start
     * path when the pager is still empty.
     */
    public static void initSessionEmulatorOnBackgroundThread(@NonNull TermuxActivity activity,
            @NonNull TerminalSession session) {
        activity.setColdStartSessionPending(true);
        initSessionEmulatorOffMainThread(activity, session, () -> {
            activity.setColdStartSessionPending(false);
            // Full pager sync now: the layout pass binds the new page via attachSession()
            // → updateSize(), which only resizes because the emulator is already initialized
            // (no fork on the UI thread). onTerminalPageSelected() completes once the page
            // exists — all without blocking the UI.
            activity.syncTerminalPagerToService();
        });
    }

    /**
     * Fork the shell and initialize the emulator with a temporary 80x24 grid off the UI thread,
     * then run {@code afterInit} on the main thread if the activity is still alive. Shared by
     * the cold-start path and the overview's non-selecting tap-add.
     */
    private static void initSessionEmulatorOffMainThread(@NonNull TermuxActivity activity,
            @NonNull TerminalSession session, @NonNull Runnable afterInit) {
        new Thread(() -> {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT);
            // JNI.createSubprocess() (fork + PTY setup) runs here, NOT on the UI thread.
            session.updateSize(80, 24, 10, 10);
            activity.runOnUiThread(() -> {
                if (activity.isFinishing()) {
                    return;
                }
                afterInit.run();
            });
        }, "TermSessionInit[" + session.mHandle + "]").start();
    }

    /**
     * Single entry point for creating a new terminal-session tab, shared by every add-tab path:
     * the "+" button, the directory-history popup, keyboard shortcuts and the right-swipe-to-add
     * gesture. Centralises the TermuxAppConstants.MAX_SESSIONS limit, working-directory resolution, session creation
     * and (for selectable tabs) the right-edge reveal, removing the duplicated logic that used to
     * live in {@code addNewSession} / {@code addNewSessionInDirectory} / {@code createSessionForPlaceholder}.
     *
     * @param isFailSafe     start a failsafe session.
     * @param sessionName    session name (may be null).
     * @param directory      working directory; null resolves to the current session's cwd or the
     *                       default working directory.
     * @param selectMode     {@link NewSessionSelectMode#SELECT_AND_SCROLL} for UI add-tab paths,
     *                       {@link NewSessionSelectMode#CALLER_MANAGED} for the right-swipe gesture.
     * @param showLimitDialog show the "max terminals reached" dialog when the limit is hit (true for
     *                        UI paths; the swipe passes false and silently gets null).
     * @param allowColdStart permit the cold-start background init when the pager is still empty.
     *                       Only the regular "+" button needs this, so the directory popup and the
     *                       swipe pass false to preserve their existing behaviour exactly.
     * @return the created {@link TermuxSession}, or null on error / limit reached / cold-start init.
     */
    public TermuxSession createNewSession(boolean isFailSafe, @Nullable String sessionName,
            @Nullable String directory, @NonNull NewSessionSelectMode selectMode,
            boolean showLimitDialog, boolean allowColdStart) {
        TermuxService service = mActivity.getTermuxService();
        if (service == null) {
            return null;
        }

        if (service.getTermuxSessionsSize() >= TermuxAppConstants.MAX_SESSIONS) {
            return rejectAtSessionLimit(showLimitDialog);
        }

        String workingDirectory = resolveWorkingDirectory(directory);
        Logger.logInfo("CHDIR_DEBUG", "createNewSession: workingDirectory='" + workingDirectory
            + "' mActivity.getFilesDir()='" + mActivity.getFilesDir().getAbsolutePath()
            + "' getDefaultWD='" + mActivity.getProperties().getDefaultWorkingDirectory() + "'");

        // ── Capture the state the new tab must inherit, BEFORE anything is rebuilt ─────────────
        // The new session is initialized explicitly from the current logical desired IME state,
        // panel visibility and focus target — never from the raw physical IME visibility, which
        // can report "hidden" while the pager is rebuilding. The create runs inside a tokenized
        // switch transaction: a structural detach during the rebuild is classified and does not
        // write keyboard memory or collapse the panel.
        final ImeStateController imeController = mActivity.getImeController();
        final boolean inheritedKeyboard = imeController != null
                ? imeController.isDesiredVisible() : mActivity.computeImeVisibility();
        final boolean inheritedPanel = mActivity.isTextInputVisible();
        final TerminalSession outgoingSession = mActivity.getCurrentSession();
        final boolean inheritedFocusOnInput = mActivity.isFocusOnInputForSession(outgoingSession);

        // The session list is notified inside createTermuxSession(), before this method selects
        // the new session. Tell the strip that this appended tab is the one about to become
        // current, so it lays the tab out at its final width from the first frame. The overview's
        // tap-add appends a tab without switching to it, so it must not pre-select the new page
        // and must keep the pager on the session that was active when the card was added.
        // If there is no page to keep (for example the first session in an empty pager), the
        // append request has to fall back to the normal select path.
        final boolean keepCurrentPage =
                selectMode == NewSessionSelectMode.APPEND_WITHOUT_SELECT
                        && outgoingSession != null;

        // Begin the input transaction before the session list can trigger a landing. A create
        // that keeps the current page targets the current session and completes without policy
        // below; a select/caller-managed create starts without a target and adopts the new
        // session once it exists.
        final long createToken = mActivity.beginTabSwitchInputTransaction(
                keepCurrentPage ? outgoingSession : null);

        TermuxSessionTabsController tabs = mActivity.getTermuxSessionTabsController();
        preparePendingSelection(keepCurrentPage, outgoingSession, tabs);
        TermuxSession newTermuxSession;
        try {
            newTermuxSession = service.createTermuxSession(null, null, null, workingDirectory,
                    isFailSafe, sessionName);
        } catch (RuntimeException e) {
            clearPendingSelection(keepCurrentPage, tabs);
            mActivity.cancelTabSwitchInputTransaction();
            throw e;
        }
        if (newTermuxSession == null) {
            clearPendingSelection(keepCurrentPage, tabs);
            mActivity.cancelTabSwitchInputTransaction();
            return null;
        }
        TerminalSession newTerminalSession = newTermuxSession.getTerminalSession();
        if (newTerminalSession == null) {
            clearPendingSelection(keepCurrentPage, tabs);
            mActivity.cancelTabSwitchInputTransaction();
            return null;
        }
        // Bind the freshly created session to the in-flight create transaction (a pager landing
        // triggered inside createTermuxSession() may already have adopted it).
        mActivity.updateTabSwitchInputTransactionTarget(createToken, newTerminalSession);
        // Seed the new tab from the captured state, so its first panel/focus/IME application
        // matches what the user was looking at.
        mActivity.getTextInputState().setSoftKeyboardIntent(newTerminalSession, inheritedKeyboard);
        mActivity.getTextInputState().setVisible(newTerminalSession.mHandle, inheritedPanel);
        mActivity.getTextInputState().setFocusOnInput(newTerminalSession,
                inheritedPanel && inheritedFocusOnInput);
        // CALLER_MANAGED (right-swipe gesture): the caller handles selection, pager bookkeeping,
        // and its own right-edge reveal, so just hand back the session. Its landing completes
        // the transaction.
        if (selectMode == NewSessionSelectMode.CALLER_MANAGED) {
            return newTermuxSession;
        }

        // Reveal the new tab and the trailing (+) button by pinning the strip to its right end,
        // same as the right-swipe-to-add gesture. Reserve the right edge now so competing centre
        // scrolls are suppressed, then re-pin from onTitleChanged once the shell sets the real
        // title, with a 250ms fallback.
        armEndScrollForNewSession(newTerminalSession);
        bindNewSession(tabs, newTerminalSession, service, keepCurrentPage, allowColdStart);
        if (keepCurrentPage) {
            // No landing/focus plan runs for an append that stays on the current page; finish
            // the transaction preserving the current desired state and reconcile once.
            mActivity.finishTabSwitchInputTransactionPreservingState(createToken);
        }
        return newTermuxSession;
    }

    @Nullable
    private TermuxSession rejectAtSessionLimit(boolean showLimitDialog) {
        if (showLimitDialog) {
            showMaxSessionsDialog();
        }
        return null;
    }

    private void preparePendingSelection(boolean keepCurrentPage,
                                         @Nullable TerminalSession outgoingSession,
                                         @Nullable TermuxSessionTabsController tabs) {
        if (keepCurrentPage) {
            mActivity.setPendingInitialSession(outgoingSession);
        }
        if (tabs != null && !keepCurrentPage) {
            tabs.ops.expectSelectedNewTab();
        }
    }

    private void showMaxSessionsDialog() {
        AlertDialog maxDialog = new MaterialAlertDialogBuilder(mActivity,
            R.style.ThemeOverlay_TermuxActivity_Dialog)
            .setTitle(R.string.title_max_terminals_reached)
            .setMessage(R.string.msg_max_terminals_reached)
            .setPositiveButton(android.R.string.ok, null).create();
        maxDialog.show();
    }

    @NonNull
    private String resolveWorkingDirectory(@Nullable String directory) {
        String workingDirectory = directory;
        if (workingDirectory == null) {
            String cwd = getCurrentSessionCwd(mActivity);
            workingDirectory = (cwd != null)
                ? cwd : mActivity.getProperties().getDefaultWorkingDirectory();
        }
        if (TermuxConstants.TERMUX_HOME_DIR_PATH.equals(workingDirectory)) {
            workingDirectory = mActivity.getFilesDir().getAbsolutePath() + "/home";
        }
        return workingDirectory;
    }

    private void clearPendingSelection(boolean keepCurrentPage,
                                       @Nullable TermuxSessionTabsController tabs) {
        if (keepCurrentPage) {
            mActivity.setPendingInitialSession(null);
        }
        if (tabs != null) {
            tabs.ops.clearExpectedSelectedNewTab();
        }
    }

    /* The overview's tap-add appends the tab but keeps the previous terminal active. The tab
     * is still revealed at the strip's end, so closing the overview shows it next to the
     * current one without moving the active page. Nothing binds this page while the old one
     * stays current, so initialize its shell here; otherwise it has no prompt and the
     * overview has no terminal frame for the first entry into it. With no previous page,
     * keepCurrentPage is false and the normal select path binds the new session. */
    private void bindNewSession(@Nullable TermuxSessionTabsController tabs,
                                @NonNull TerminalSession session, @NonNull TermuxService service,
                                boolean keepCurrentPage, boolean allowColdStart) {
        if (keepCurrentPage) {
            initAppendedSessionEmulatorOffMainThread(session);
        } else if (isColdStartCase(service, session, allowColdStart)) {
            // The pager attaches this session later; there is no open animation to target.
            if (tabs != null) {
                tabs.ops.clearExpectedSelectedNewTab();
            }
            initSessionEmulatorOnBackgroundThread(mActivity, session);
        } else {
            setCurrentSession(session);
        }
    }

    /**
     * Cold start: the pager has never been populated (adapter has 0 items) and we just created
     * the first session. The emulator subprocess takes long enough to cause a visible UI stutter
     * if it runs inside the pager layout pass on the UI thread, so it is initialized on a
     * background thread instead.
     */
    private boolean isColdStartCase(TermuxService service, TerminalSession session,
                                    boolean allowColdStart) {
        final boolean pagerEmpty = !isPagerReady(mActivity.getTerminalPager());
        return allowColdStart && pagerEmpty
                && service.getTermuxSessionsSize() == 1
                && session.getEmulator() == null;
    }

    /**
     * Reserves the tab strip's right edge for a newly added session and arms the label-triggered
     * re-pin.
     */
    private void armEndScrollForNewSession(@NonNull TerminalSession session) {
        TermuxSessionTabsController tabs = mActivity.getTermuxSessionTabsController();
        if (tabs != null) {
            tabs.setEndScrollReserved(true);
        }
        markPendingEndScrollSession(session);
    }

    /**
     * Create a new terminal session tab. Thin wrapper over {@link #createNewSession} for the
     * "+" button, keyboard shortcuts and the notification/service-launch paths.
     *
     * <p>The tab starts in the <em>configured default working directory</em>: the "+" button means
     * "give me a plain new tab", and silently inheriting an arbitrary {@code cd} made the result
     * depend on whatever the user had been doing. {@code new_tab_in_active_session_directory} opts
     * into inheriting instead. The directory-history popup and the right-swipe picker both pass an
     * explicit path either way.
     */
    public void addNewSession(boolean isFailSafe, String sessionName) {
        createNewSession(isFailSafe, sessionName, resolveNewTabDirectory(mActivity),
                NewSessionSelectMode.SELECT_AND_SCROLL, true, true);
    }

    /**
     * Create a session for the overview's floating "+" tap. Unlike {@link #addNewSession}, this
     * appends the tab without making it the active page: the user stays on the session that was
     * open behind the overview, and the new card appears next to it.
     */
    public void addNewSessionInOverview(boolean isFailSafe, String sessionName) {
        createNewSession(isFailSafe, sessionName, resolveNewTabDirectory(mActivity),
                NewSessionSelectMode.APPEND_WITHOUT_SELECT, true, false);
    }

    /**
     * Start a newly appended session's emulator and shell process off the UI thread.
     *
     * <p>The ordinary add path selects the new page, and binding its terminal view forks the
     * shell synchronously. The overview's tap-add keeps the previous page active, so no view
     * would ever bind the new page: it would stay without a prompt, and the overview's closing
     * flight would have no terminal frame to expand. The temporary 80x24 grid is replaced with
     * the page's real viewport size when the user first opens the tab.</p>
     */
    private void initAppendedSessionEmulatorOffMainThread(@NonNull TerminalSession session) {
        initSessionEmulatorOffMainThread(mActivity, session, () -> {
            // Publish the emulator write to the UI thread and repaint the new card. The shell's
            // own output and title callbacks do the rest once they arrive.
            SessionOverviewController overview = mActivity.getSessionOverviewController();
            if (overview != null) {
                overview.onSessionTextChanged(session);
            }
        });
    }

    /**
     * Create a terminal session to replace a placeholder "new tab" page, and return it. Thin
     * wrapper over {@link #createNewSession} for the right-swipe-to-add gesture: the caller
     * already has the pager parked on the placeholder slot, so no selection/scroll happens here.
     * The session limit is enforced silently (no dialog) — the swipe simply edge-bounces.
     *
     * @return the created {@link TermuxSession}, or null if the service is missing or the session
     *         limit was reached.
     */
    public TermuxSession createSessionForPlaceholder(boolean isFailSafe, String sessionName) {
        return createSessionForPlaceholder(isFailSafe, sessionName, null);
    }

    /**
     * Same as {@link #createSessionForPlaceholder(boolean, String)}, but starting in an explicit
     * directory. Used by the right-swipe picker, whose whole purpose is to choose the directory:
     * the release position selects a visited directory or falls back to the configured default
     * working directory.
     *
     * @param directory working directory; null falls back to the current session's cwd or the
     *                  default working directory (see {@link #createNewSession}).
     */
    public TermuxSession createSessionForPlaceholder(boolean isFailSafe, String sessionName,
            @Nullable String directory) {
        return createNewSession(isFailSafe, sessionName, directory,
                NewSessionSelectMode.CALLER_MANAGED, false, false);
    }

    /**
     * Create a terminal session starting in the given directory, for the "new tab" button's
     * directory-history popup: a fresh session there instead of the current session's cwd.
     */
    public void addNewSessionInDirectory(@NonNull String directory) {
        createNewSession(false, null, directory,
                NewSessionSelectMode.SELECT_AND_SCROLL, true, false);
    }

    /**
     * Same as {@link #addNewSessionInOverview}, but starting in an explicit directory. Used by
     * the overview add button's directory-history popup so picking a directory behaves exactly
     * like a plain tap on that button: the new tab is appended without taking the active page.
     */
    public void addNewSessionInOverviewInDirectory(@NonNull String directory) {
        createNewSession(false, null, directory,
                NewSessionSelectMode.APPEND_WITHOUT_SELECT, true, false);
    }

    /**
     * Persist the current session handle so a later {@link #onStart()} can restore it.
     * <p/>
     * Only writes when a session is bound: a background recreate (theme change, day/night switch)
     * runs {@code onStop()} before {@code onServiceConnected()}, so {@code getCurrentSession()}
     * is null — writing null then deleted the stored handle and every theme change silently
     * jumped to the rightmost tab. Keeping the old handle is safe: the restore path validates it
     * against the live list and falls back when the session no longer exists.
     */
    public void setCurrentStoredSession() {
        TerminalSession currentSession = mActivity.getCurrentSession();
        if (currentSession != null)
        {
            mActivity.getPreferences().setCurrentSession(currentSession.mHandle);
        }
    }

    /** The current session as stored or the last one if that does not exist. */
    public TerminalSession getCurrentStoredSessionOrLast() {
        TerminalSession stored = getCurrentStoredSession();

        if (stored != null) {
            return stored;
        } else {
            TermuxService service = mActivity.getTermuxService();
            if (service == null) {
                return null;
            }

            TermuxSession termuxSession = service.getLastTermuxSession();
            if (termuxSession != null)
            {
                return termuxSession.getTerminalSession();
            }
            else
            {
                return null;
            }
        }
    }

    private TerminalSession getCurrentStoredSession() {
        String sessionHandle = mActivity.getPreferences().getCurrentSession();

        if (sessionHandle == null)
        {
            return null;
        }

        TermuxService service = mActivity.getTermuxService();
        if (service == null) {
            return null;
        }

        return service.getTerminalSessionForHandle(sessionHandle);
    }

    public void removeFinishedSession(TerminalSession finishedSession) {
        // Return pressed with finished session - remove it.
        TermuxService service = mActivity.getTermuxService();
        if (service == null) {
            return;
        }

        // Drop the per-session saved text input and in-memory VT snapshot for the removed session.
        mActivity.clearTextInputForSession(finishedSession);
        TerminalStateSnapshotStore.shared().removeForSession(finishedSession);

        // Decide the heir BEFORE the removal, while both neighbours are still in the list (the
        // returned index would be meaningless after the shift). Closing the active tab lands on
        // its right neighbour (pickHeir); a background close keeps the session the user is on —
        // passing the heir there dragged the user to a neighbour of a tab they were not viewing.
        final TerminalSession active = mActivity.getCurrentSession();
        final boolean closingIsActive = active == finishedSession;
        final TerminalSession target = closingIsActive ? pickHeir(service, finishedSession) : active;

        // An active close is a switch to the heir: begin its transaction before the pager park
        // and adapter rebuild, so the platform's structural IME HIDE from detaching the closed
        // page is classified as STRUCTURAL_DETACH and never overwrites memory or closes the panel.
        // A background close is not a switch and leaves the keyboard policy untouched.
        if (closingIsActive && target != null) {
            mActivity.beginTabSwitchInputTransaction(target);
        }

        // An animated close already used the tap-style switch after detaching its tab. This
        // fallback covers a session that exits without that path (natural exit, or no tab view):
        // step the pager off the page that is about to disappear BEFORE the list changes. Removing
        // the page the pager is anchored on is what leaves the dead ViewHolder on screen and the
        // parked index stale; see SessionPagerManager.parkOnSessionBeforeRemoval() for the measured
        // evidence. The park's job is only to get off the doomed page — the sync below owns the
        // final index.
        SessionPagerManager pagerManager = mActivity.getSessionPagerManager();
        if (closingIsActive && pagerManager != null) {
            pagerManager.parkOnSessionBeforeRemoval(target);
        }

        service.removeTermuxSession(finishedSession);

        int size = service.getTermuxSessionsSize();
        if (size == 0) {
            // There are no sessions to show, so finish the activity.
            mActivity.cancelTabSwitchInputTransaction();
            TermuxActivityUtils.finishActivityIfNotFinishing(mActivity);
        } else {
            // For a background close the target is the session the user is on: its page may shift
            // index (the closed tab was to its left), so the sync still has to re-anchor the
            // pager — but on the SAME session, which is why the user sees no switch.
            termuxSessionListNotifyUpdated(target);
        }
    }

    public void termuxSessionListNotifyUpdated() {
        mActivity.termuxSessionListNotifyUpdated();
    }

    public void termuxSessionListNotifyUpdated(@Nullable TerminalSession target) {
        mActivity.termuxSessionListNotifyUpdated(target);
    }

    /**
     * Which session takes over when {@code closingSession} is the <b>active</b> tab: the
     * <b>RIGHT</b> neighbour (slides into the freed slot; closing 3 of 1-2-3-4 lands on 4 — the
     * old left-neighbour behaviour was never a deliberate policy, just the pager clamping a
     * stale old-list index), or the LEFT one when the closed tab was the last.
     *
     * <p>Call <b>before</b> removal (neighbours must still be in place); returns a session, never
     * an index — the pager resolves its position in the new list. Only answers the ACTIVE-tab
     * case: a background close keeps the current session.</p>
     *
     * <p>Package-private so the tab strip can hand the active state to the same session at the
     * start of the close gap, instead of keeping a second copy of the heir policy.</p>
     */
    @Nullable
    public static TerminalSession pickHeir(@NonNull TermuxService service,
                                    @NonNull TerminalSession closingSession) {
        final int removedIndex = service.getIndexOfSession(closingSession);
        if (removedIndex < 0) {
            return null;
        }
        if (removedIndex + 1 < service.getTermuxSessionsSize()) {
            TermuxSession right = service.getTermuxSession(removedIndex + 1);
            if (right != null) {
                return right.getTerminalSession();
            }
        }
        if (removedIndex - 1 >= 0) {
            TermuxSession left = service.getTermuxSession(removedIndex - 1);
            if (left != null) {
                return left.getTerminalSession();
            }
        }
        return null;
    }

    /** File identity for the scheme/font key: {@code "-"} when absent, mtime and length otherwise. */
    @NonNull
    private static String fileSignature(@Nullable File file) {
        return file == null ? "-" : file.lastModified() + ":" + file.length();
    }

    @Nullable
    private static String prepareSchemeKeyOnWorker(boolean isNight, @NonNull Context appContext,
                                                   @Nullable TermuxAppSharedPreferences prefs,
                                                   @NonNull String failureMessage) {
        try {
            ColorSchemeUtils.warmUpMonet(appContext, isNight);
            return buildSchemeKey(isNight, appContext, prefs);
        } catch (Exception e) {
            logFailure(failureMessage, e);
            return null;
        }
    }

    private static final class PreparedFont {
        @Nullable final String key;
        @Nullable final TerminalFontResolver.Result fonts;

        PreparedFont(@Nullable String key, @Nullable TerminalFontResolver.Result fonts) {
            this.key = key;
            this.fonts = fonts;
        }
    }

    @NonNull
    private static PreparedFont prepareFontOnWorker(@Nullable String knownTypefaceKey,
                                                    @NonNull String failureMessage) {
        try {
            final String fontKey = fileSignature(TermuxConstants.TERMUX_FONT_FILE);
            return new PreparedFont(fontKey, loadChangedFonts(fontKey, knownTypefaceKey));
        } catch (Exception e) {
            logFailure(failureMessage, e);
            return new PreparedFont(null, null);
        }
    }

    @Nullable
    private static TerminalFontResolver.Result loadChangedFonts(@NonNull String fontKey,
                                                                @Nullable String knownTypefaceKey) {
        if (fontKey.equals(knownTypefaceKey)) {
            return null;
        }
        return loadTerminalFontsInBackground(TermuxConstants.TERMUX_FONT_FILE);
    }

    private static void logFailure(@NonNull String message, @NonNull Exception e) {
        Logger.logStackTraceWithMessage(LOG_TAG, message, e);
    }

    /** Resolve the terminal fonts off the main thread, falling back to monospace on failure. */
    @NonNull
    private static TerminalFontResolver.Result loadTerminalFontsInBackground(@Nullable File fontFile) {
        try {
            return TerminalFontResolver.resolve(fontFile);
        } catch (Exception e) {
            logFailure("Failed to load terminal font in background", e);
            return TerminalFontResolver.resolve(null);
        }
    }

    /**
     * Identity of everything {@link #applyTerminalColorScheme} consumes. Cheap to build
     * (a few stat() calls) compared to the application itself (file read + parse, TTF parse,
     * drawable allocation, activity restyle, full terminal repaint).
     */
    private static String buildSchemeKey(boolean isNight, @NonNull Context context,
                                         @Nullable TermuxAppSharedPreferences prefs) {
        File colorsFile = ColorSchemeUtils.getColorSchemeFileForTheme(isNight);
        File fontFile = TermuxConstants.TERMUX_FONT_FILE;
        // WHICH scheme is selected lives in the SharedPreferences, not in a scheme file: switching
        // Default <-> Monet <-> Monet-<variant> touches neither colors.*.properties
        // nor the Monet palette, so without this the key would be identical before and
        // after the switch and the new selection would silently never be applied.
        // (It used to be derived from the mtime of ~/.termux/termux.properties, which no longer
        // holds the selection.)
        String selectedScheme = ColorSchemeUtils.getSelectedSchemeName(context, isNight);
        // Same for the monet-* tunables: they feed the generated palette but have no file of
        // their own, so their signature is folded in explicitly.
        int monetOptions = MonetOptions.load().revision();
        // Monet has no file on disk, so mtime/size cannot detect a wallpaper change. Its
        // token is a plain volatile read, which is why it is safe to include here even though this
        // runs on every tab switch.
        long monetToken = ColorSchemeUtils.monetToken(isNight);
        // The background-transparency preference changes the derived floating-control colours
        // without touching any scheme file or the palette, so without it here the "scheme already
        // applied" gate would swallow the change. The element-alpha sliders are deliberately not
        // part of the scheme identity.
        final int transparency = prefs != null ? prefs.getTerminalBackgroundTransparency() : 0;
        return (isNight ? "n1" : "n0")
                + "|" + fileSignature(colorsFile)
                + "|" + fileSignature(fontFile)
                + "|s" + selectedScheme
                + "|o" + monetOptions
                + "|monet" + monetToken
                + "|t" + transparency;
    }

    /**
     * {@link #buildSchemeKey(boolean)} with the Monet scheme generated first, so the token
     * in the key is the final one and does not change again right after the scheme was applied.
     *
     * <p>Memoized — see {@link #mCachedSchemeKey} for why this matters on the pager's bind path.
     */
    private String resolveSchemeKey(boolean isNight) {
        final long now = SystemClock.uptimeMillis();
        final String cached = mCachedSchemeKey;
        if (cached != null && mCachedSchemeKeyIsNight == isNight) {
            if (now - mCachedSchemeKeyBuiltAtMs < SCHEME_KEY_MAX_AGE_MS) {
                return cached;
            }
            // Stale-while-revalidate: keep using the last known key on the UI thread and let a
            // background worker do the file stat()/Monet refresh. If anything genuinely changed,
            // its posted result applies the scheme on the main thread.
            scheduleSchemeValidation(isNight);
            return cached;
        }
        // No cached key for this night mode (first call, or after invalidateAppliedScheme()):
        // resolve synchronously so startup/reload applies the right scheme immediately.
        // Generate the Monet palette first so the token folded into the key is the final one and
        // does not change again right after the scheme was applied.
        ColorSchemeUtils.warmUpMonet(mActivity, isNight);
        final String key = buildSchemeKey(isNight, mActivity, mActivity.getPreferences());
        mCachedSchemeKey = key;
        mCachedSchemeKeyIsNight = isNight;
        mCachedSchemeKeyBuiltAtMs = now;
        return key;
    }

    /**
     * Queue one background re-validation of the scheme and font file. Only cache expiry calls
     * this; explicit invalidations clear the cache and take the synchronous path above. Results
     * are posted back to the main thread and dropped if the generation moved on or the activity
     * was destroyed.
     */
    private void scheduleSchemeValidation(boolean isNight) {
        if (mDestroyed || mSchemeValidationInFlight) {
            return;
        }
        mSchemeValidationInFlight = true;
        final int generation = mSchemeValidationGeneration;
        final Context appContext = mActivity.getApplicationContext();
        final TermuxAppSharedPreferences prefs = mActivity.getPreferences();
        final String knownTypefaceKey = sCachedTypefaceKey;
        mSchemeValidationExecutor.execute(() -> {
            final String key = prepareSchemeKeyOnWorker(isNight, appContext, prefs,
                    "Background scheme validation failed");
            final PreparedFont font = prepareFontOnWorker(knownTypefaceKey,
                    "Background typeface validation failed");
            mMainHandler.post(() -> onSchemeValidated(generation, isNight, key,
                    font.key, font.fonts));
        });
    }

    private void onSchemeValidated(int generation, boolean isNight, @Nullable String key,
                                   @Nullable String fontKey, @Nullable TerminalFontResolver.Result newFonts) {
        if (mDestroyed || generation != mSchemeValidationGeneration) {
            return;
        }
        mSchemeValidationInFlight = false;
        if (key == null || fontKey == null) {
            return;
        }
        final long now = SystemClock.uptimeMillis();
        if (newFonts != null) {
            sCachedTerminalFonts = newFonts;
            sCachedTypefaceKey = fontKey;
        }
        sCachedTypefaceCheckedAtMs = now;
        if (TermuxActivity.isNightModeActive() != isNight) {
            // The theme flipped while the worker ran; the new night mode will resolve its own
            // key synchronously on the next check.
            return;
        }
        mCachedSchemeKey = key;
        mCachedSchemeKeyIsNight = isNight;
        mCachedSchemeKeyBuiltAtMs = now;
        if (key.equals(mAppliedSchemeKey) && key.equals(mLoadedColorSchemeKey)) {
            return;
        }
        if (mActivity.isPagerScrollInProgress()) {
            // Do not restyle/relayout terminals from a validation callback inside a swipe/settle
            // frame. onPagerSettled() flushes it once the pager reaches IDLE.
            mPendingSchemeApply = true;
            return;
        }
        mAppliedSchemeKey = key;
        applyTerminalColorScheme(isNight, key);
    }

    /**
     * Drop the "scheme already applied" gate so the next {@link #checkForFontAndColors()} really
     * re-applies (used after a recreate and on an explicit styling reload).
     */
    public void invalidateAppliedScheme() {
        resetAppliedSchemeState();
    }

    private void resetAppliedSchemeState() {
        mAppliedSchemeKey = null;
        // The "palette already loaded" gate has to go as well. It survived reloads before, so an
        // explicit re-apply repainted the panel and the terminals but never re-read the newly
        // selected scheme — picking a different Monet variant (or going back to Default)
        // looked like a no-op even though the selection had been persisted correctly.
        mLoadedColorSchemeKey = null;
        // And the memoized key itself, or the re-read below would be handed the value the gate was
        // just cleared for and the whole reload would be a no-op.
        mCachedSchemeKey = null;
        sCachedTypefaceCheckedAtMs = 0L;
        // Drop any in-flight background validation and make the next typeface resolve synchronous
        // so an explicit reload never shows the previous font/scheme until a worker returns.
        mSchemeValidationGeneration++;
        mSchemeValidationInFlight = false;
        mForceSyncTypeface = true;
    }

    /**
     * Typeface used by the live terminal views, for off-screen preview rendering. Cached by
     * {@link #resolveTerminalFonts()}, so calling it while building the overview is cheap.
     */
    @NonNull
    public Typeface getTerminalTypeface() {
        return resolveTerminalFonts().typeface;
    }

    /**
     * Resolve the terminal typeface and the matching native font descriptors, parsing the font
     * file / Android font configuration only when it actually changed (mtime + size).
     * {@code Typeface.createFromFile()} is a full TTF/OTF parse and used to run on every page bind.
     *
     * <p>Like {@link #resolveSchemeKey}, the <em>check</em> is memoized as well as the result: it is
     * three filesystem calls ({@code exists}, {@code lastModified}, {@code length}) and it runs on
     * every page bind, i.e. inside the settle of the swipe that opened a tab. Re-verifying at most
     * once per {@link #TYPEFACE_KEY_MAX_AGE_MS} still catches a font dropped in by another app,
     * while an in-app change goes through {@link #invalidateAppliedScheme()}.
     */
    private TerminalFontResolver.Result resolveTerminalFonts() {
        final long now = SystemClock.uptimeMillis();
        if (sCachedTerminalFonts != null) {
            if (now - sCachedTypefaceCheckedAtMs < TYPEFACE_KEY_MAX_AGE_MS) {
                return sCachedTerminalFonts;
            }
            if (!mForceSyncTypeface) {
                // Periodic re-check joins the background scheme validation; the cached fonts
                // are still current until that worker finds a different font file.
                scheduleSchemeValidation(TermuxActivity.isNightModeActive());
                return sCachedTerminalFonts;
            }
        }
        final File fontFile = TermuxConstants.TERMUX_FONT_FILE;
        final String key = fileSignature(fontFile);
        if (sCachedTerminalFonts != null && key.equals(sCachedTypefaceKey)) {
            sCachedTypefaceCheckedAtMs = now;
            mForceSyncTypeface = false;
            return sCachedTerminalFonts;
        }
        final TerminalFontResolver.Result resolved = TerminalFontResolver.resolve(fontFile);
        sCachedTerminalFonts = resolved;
        sCachedTypefaceKey = key;
        sCachedTypefaceCheckedAtMs = now;
        mForceSyncTypeface = false;
        return resolved;
    }

    /**
     * Make sure the global {@link TerminalColors#COLOR_SCHEME} reflects {@code key}, reading and
     * parsing the scheme file only when it does not. Both the activity-level
     * {@link #applyTerminalColorScheme} and the per-page {@link #checkForFontAndColorsForView}
     * funnel through here, so binding a page no longer re-reads {@code colors.properties} from
     * disk — and vice versa.
     *
     * @return true when the palette was actually reloaded, i.e. {@code key} differed from the one
     *         currently reflected by the global scheme. Callers use this to decide whether the
     *         things <em>derived</em> from the palette — the emulators' cached colours, the
     *         repaint — have to be redone; when it is false they are provably still current, and
     *         redoing them costs a full page repaint and (worse) wipes any dynamic palette a
     *         program set with OSC 4/11/12.
     */
    private boolean ensureColorSchemeLoaded(boolean isNight, String key) {
        if (key.equals(mLoadedColorSchemeKey)) {
            return false;
        }
        // One shared resolution chain: Termux:Style file -> Monet, but ONLY when this theme
        // actually selected one of the Monet entries -> the built-in light/dark scheme.
        // Routing through ColorSchemeUtils is what stops "Default" from being silently replaced by
        // the Monet scheme, and it keeps every surface (activity, per-page bind, extra-keys
        // editor) in agreement.
        ColorSchemeUtils.applyColorSchemeForTheme(mActivity, isNight,
                isNight ? null : ColorSchemeUtils.getBuiltinLightSchemeProperties(mActivity));
        mLoadedColorSchemeKey = key;
        return true;
    }

    /**
     * Apply the terminal font and colour scheme — but only when something it depends on actually
     * changed.
     *
     * <p>This method is invoked from {@link #onSessionPageSelected}, i.e. on EVERY tab switch, and
     * the work it triggers (reading {@code colors.properties} and the font file from disk,
     * reallocating the panel drawables, resetting the emulator palette, restyling the activity and
     * repainting the terminal) does not depend on WHICH session is selected — repeating it per
     * switch was pure waste. The key covers night mode plus both files' size/mtime, so a genuine
     * scheme/theme/font change is still picked up immediately.
     */
    public void checkForFontAndColors() {
        final boolean isNight = TermuxActivity.isNightModeActive();
        final String key = resolveSchemeKey(isNight);
        if (key.equals(mAppliedSchemeKey)) {
            return;
        }
        mAppliedSchemeKey = key;
        // Hand the very same key down: recomputing it inside would produce a different string
        // once the Monet palette exists, which would look like "changed again" on the next
        // call and cost a second full restyle.
        applyTerminalColorScheme(isNight, key);
    }

    /**
     * Apply the current terminal font and colour scheme to a specific {@link TerminalView} (a
     * pager page) without touching the shared bottom panel. Used to theme pages as they are
     * (re)bound in the horizontal pager.
     *
     * <p>Everything below the key is <em>conditional</em> on {@code ensureColorSchemeLoaded}
     * having reloaded the palette — this runs on every page bind, and both writes it used to do
     * unconditionally were harmful: {@code mColors.reset()} overwrote live OSC 4/11/12 colours
     * (breaking the placeholder match), and {@code onScreenUpdated()} snapped a scrolled view
     * to the bottom. With an unchanged key neither is needed: a fresh page paints itself, and a
     * re-bound one was already repainted by {@link #applyTerminalColorScheme}.
     */
    public void checkForFontAndColorsForView(@NonNull TerminalView terminalView) {
        final boolean isNight = TermuxActivity.isNightModeActive();
        if (mActivity.isPagerScrollInProgress()) {
            // Never stat/parse the scheme or font files inside a swipe/settle frame. Reuse the
            // already cached typeface/style; the deferred landing apply at IDLE re-themes and
            // repaints every bound page when the identity really changed.
            if (sCachedTerminalFonts != null) {
                terminalView.setTypeface(sCachedTerminalFonts.typeface);
                terminalView.setTerminalFontSet(sCachedTerminalFonts.fontSet);
            }
            applyScrollbarStyleTo(terminalView, mActivity.isCachedSchemeLight());
            return;
        }
        try {
            // Only pay for the disk read when the global palette is not already current — and this
            // is also the signal for whether anything below has to run at all.
            final boolean schemeReloaded =
                    ensureColorSchemeLoaded(isNight, resolveSchemeKey(isNight));

            if (schemeReloaded) {
                TerminalEmulator emulator = terminalView.mEmulator;
                if (emulator == null) {
                    TerminalSession session = terminalView.getCurrentSession();
                    if (session != null) {
                        emulator = session.getEmulator();
                    }
                }
                if (emulator != null) {
                    emulator.mColors.reset();
                }
                terminalView.invalidate();
                terminalView.onScreenUpdated();
            }

            // Always attempted, but cheap: setTypeface() early-returns on an unchanged typeface,
            // and this call is what keeps a page bound AFTER a scheme change in sync. Cached: a page
            // bind no longer stats + parses the font file either.
            final TerminalFontResolver.Result terminalFonts = resolveTerminalFonts();
            terminalView.setTypeface(terminalFonts.typeface);
            terminalView.setTerminalFontSet(terminalFonts.fontSet);

            // Same reasoning as the typeface above: the scrollbar belongs to THIS view, so a page
            // bound here would otherwise keep the hardcoded fallback tint, which — unlike the
            // input-panel toggle button — ignores the element-opacity sliders.
            applyScrollbarStyleTo(terminalView, mActivity.isCachedSchemeLight());
        } catch (Exception e) {
            logFailure("Error in checkForFontAndColorsForView()", e);
        }
    }

    /**
     * Apply terminal fonts and the color scheme (light or dark) for the given night mode.
     *
     * @param key The scheme identity computed by the caller — see {@link #checkForFontAndColors()}.
     */
    private void applyTerminalColorScheme(boolean isNight, String key) {
        try {
            // Load a user color scheme if one is defined (and only if the global palette is not
            // already current — see ensureColorSchemeLoaded).
            ensureColorSchemeLoaded(isNight, key);

            // Cache all derived colours from the now-applied COLOR_SCHEME before styling the
            // panel, so applyPanelColors() reads fresh values via the activity's getters.
            mActivity.recomputeUIColors();

            // Drive the bottom panel + status bar from the now-applied scheme (works for both
            // custom schemes and the theme-derived light/dark fallback).
            applyPanelColors(ColorSchemeUtils.isTerminalSchemeLight());

            // Restyle the rest of the activity (window, status bar, open popups) from the scheme.
            mActivity.applySchemeColors();

            // Reset the cached palette on EVERY live terminal emulator — not just the one currently
            // on screen. Each emulator keeps its colours in mColors, so leaving the others stale is
            // exactly what made already-open terminals keep showing the previous scheme while only
            // newly created terminals picked up the new one (their view is bound after the change
            // and runs checkForFontAndColorsForView(), which re-syncs mColors).
            resetAllEmulatorColors();

            updateBackgroundColor();

            // A full forced redraw is NOT required: CanvasSceneRenderer clears the entire
            // canvas to the current background color and then replays every visible quad on each
            // onDraw() call, so a plain invalidate()/onScreenUpdated() is a COMPLETE repaint of both
            // the glyphs AND the pane background with the new scheme. We repaint the active view AND
            // every offscreen page the ViewPager2 keeps bound so the change is visible everywhere at
            // once instead of only after a tab switch. onScreenUpdated() early-returns when mEmulator
            // is null, which is why the emulator reset above runs first.
            final TerminalFontResolver.Result newFonts = resolveTerminalFonts();
            invalidateAllTerminalViews(newFonts);

            // The placeholder page is not a terminal page: its overlay (the "+ new session" block and
            // the directory menu) takes its colours at bind time and is NOT rebound by a scheme
            // change, so it has to be restyled explicitly. Runs after resetAllEmulatorColors() above,
            // which is what getCurrentTerminalColor() reads the new palette from.
            mActivity.applyPlaceholderColors();
        } catch (Exception e) {
            logFailure("Error in applyTerminalColorScheme()", e);
        }
    }

    /**
     * Re-sync the cached colour array of every live terminal emulator with the global
     * {@link TerminalColors#COLOR_SCHEME} so a scheme change is reflected by all open terminals,
     * not only the active one.
     *
     * <p>Emulators are owned by their {@link TerminalSession} and hold their palette in
     * {@code mColors}; the active view's emulator is one of these, so covering all sessions also
     * covers the active terminal. Called from {@link #applyTerminalColorScheme} which only runs
     * when the scheme actually changed (it is gated by {@link #checkForFontAndColors}), so the
     * per-session cost here is paid rarely.
     */
    private void resetAllEmulatorColors() {
        TermuxService service = mActivity.getTermuxService();
        if (service == null) {
            return;
        }
        final int n = service.getTermuxSessionsSize();
        for (int i = 0; i < n; i++) {
            TermuxSession ts = service.getTermuxSession(i);
            if (ts == null) {
                continue;
            }
            TerminalSession session = ts.getTerminalSession();
            if (session == null) {
                continue;
            }
            TerminalEmulator emulator = session.getEmulator();
            if (emulator != null) {
                emulator.mColors.reset();
            }
        }
    }

    /**
     * Force a complete repaint of the active terminal view and every offscreen page the
     * ViewPager2 keeps bound, so a freshly applied colour scheme shows up everywhere immediately.
     *
     * @param typeface The (cached) terminal typeface to apply to each view.
     */
    private void invalidateAllTerminalViews(@Nullable TerminalFontResolver.Result terminalFonts) {
        invalidateAllTerminalViews(terminalFonts, true);
    }

    /**
     * @param resyncScreen whether to also run {@link TerminalView#onScreenUpdated()} on the
     *                     <em>active</em> page. Must be {@code false} when the repaint is not caused
     *                     by screen content (e.g. an OSC 4/11 palette change): onScreenUpdated() snaps
     *                     a scrolled view back to the bottom ({@code mTopRow = 0}), which would
     *                     silently throw away the user's scroll position.
     */
    private void invalidateAllTerminalViews(@Nullable TerminalFontResolver.Result terminalFonts, boolean resyncScreen) {
        final TerminalView active = mActivity.getTerminalView();
        forEachBoundTerminalView(terminalView -> {
            terminalView.invalidate();
            // Running it on background pages would snap their scroll to the bottom; invalidate()
            // alone is a full repaint.
            if (resyncScreen && terminalView == active) {
                terminalView.onScreenUpdated();
            }
            if (terminalFonts != null) {
                terminalView.setTypeface(terminalFonts.typeface);
                terminalView.setTerminalFontSet(terminalFonts.fontSet);
            }
        });
    }

    /**
     * Re-apply the terminal font size in force for the current orientation to every page the pager
     * keeps bound.
     *
     * <p><b>Not just the active page.</b> The pager keeps the current page's neighbours bound
     * ({@code setOffscreenPageLimit(1)}, {@code SessionPagerManager:331}) and a neighbour that comes
     * back on screen is <em>not</em> rebound — {@code onBindViewHolder} only runs for a page that
     * enters the offscreen window — so a size applied to the active page alone stays stale on its
     * neighbours until they are recycled out and back in. Both entry points for the size (the pinch
     * gesture and the Display settings sliders) therefore go through here.
     *
     * <p>Cheap by construction: {@code TerminalView.setTextSizeDp()} early-returns on an
     * unchanged size and density, so pages that are already correct cost one size-and-density
     * check each.
     * That is what lets this be the single funnel for every path that can set the size — the
     * pinch, the Ctrl+Alt shortcut, a styling reload, a rotation, a density change and the
     * Display settings sliders alike.
     */
    public void applyTerminalFontSizeToAllViews() {
        final int fontSizeDp = mActivity.getTerminalFontSizeDp();
        forEachBoundTerminalView(terminalView -> terminalView.setTextSizeDp(fontSizeDp));
    }

    /**
     * Run {@code action} for the active terminal view and for every other page the adapter owns a
     * view for — the one walk both {@link #invalidateAllTerminalViews} and
     * {@link #applyTerminalFontSizeToAllViews} need. The set comes from the adapter (pages plus
     * trailing placeholder) via {@link TerminalPagerAdapter#forEachPageTerminalView}, not a walk
     * over the pager's children: RecyclerView children are page <em>containers</em>, so the old
     * {@code instanceof TerminalView} loop was dead code and styling changes reached only the
     * active page until its slot happened to be rebound.
     */
    private void forEachBoundTerminalView(@NonNull TerminalViewAction action) {
        final TerminalView active = mActivity.getTerminalView();
        if (active != null) {
            action.apply(active);
        }

        androidx.viewpager2.widget.ViewPager2 pager = mActivity.getTerminalPager();
        if (pager == null) {
            return;
        }
        if (!(pager.getAdapter() instanceof TerminalPagerAdapter)) {
            return;
        }
        ((TerminalPagerAdapter) pager.getAdapter()).forEachPageTerminalView(view -> {
            if (view == active) {
                return;
            } // already handled above
            action.apply(view);
        });
    }

    /** The per-page action a bound terminal view is called with. */
    private interface TerminalViewAction {
        void apply(@NonNull TerminalView terminalView);
    }

    /**
     * Re-apply the bottom panel's styling from the colours already cached for the current scheme.
     *
     * <p>For a change that does not touch the scheme itself: the input panel moving between its
     * two arrangements decides what its background is, and that must not cost a scheme reload, an
     * extra-keys rebuild and a colour-scheme re-apply.
     */
    public void applyPanelColorsForCurrentScheme() {
        applyPanelColors(mActivity.isCachedSchemeLight());
    }

    /**
     * Apply the bottom-panel styling derived from the active terminal color scheme.
     * - The panel (toolbar container + extra-keys view) background is made transparent so only the
     *   buttons themselves show a background.
     * - Each button background becomes a translucent overlay whose tone is picked from the scheme
     *   lightness: dark translucent for light schemes, light translucent for dark schemes.
     * - The alpha (transparency) of the button backgrounds is read from user preferences so the
     *   value is applied ONCE at change time, not recomputed on every frame.
     * - The input-panel toggle button, the terminal scrollbar thumb and the input panel while it
     *   floats over the terminal, drawn on the terminal itself, instead carry the terminal
     *   background inside their translucent colour.
     * - The status bar icons/theme follow the scheme lightness (light icons on dark schemes,
     *   dark icons on light schemes).
     *
     * @param isSchemeLight Whether the applied terminal color scheme is light.
     */
    public void applyPanelColors(boolean isSchemeLight) {
        // All derived colours are pre-cached by TermuxActivity.recomputeUIColors().
        final int buttonBg = mActivity.getButtonBg();
        final int buttonActiveBg = mActivity.getButtonActiveBg();
        final int buttonText = mActivity.getButtonText();
        final int selectionHighlight = mActivity.getTextSelectionHighlightColor();

        // Panel containers stay transparent: the decor view is painted with the scheme
        // background at the terminal's transparency alpha (see
        // TermuxActivity.applySystemBarColors()), so panels inherit exactly the same
        // "scheme bg at alpha A over the wallpaper" as the terminal itself. Painting opaque
        // panel bars on top would punch hard holes into the translucent look.
        View toolbar = mActivity.findViewById(R.id.terminal_toolbar_container);
        if (toolbar != null) {
            toolbar.setBackgroundColor(Color.TRANSPARENT);
        }
        ExtraKeysView extraKeys = mActivity.getExtraKeysView();
        if (extraKeys != null) {
            extraKeys.setBackgroundColor(Color.TRANSPARENT);
            extraKeys.setButtonColors(buttonText,
                    TermuxColorSchemeManager.activeTextColor(buttonText), buttonBg, buttonActiveBg);
        }

        applyFloatingControlColors(isSchemeLight);

        // Plain tab button (new session): no stroke — fill only, with an active
        // (pressed/swiped) background so the press/swipe gesture gives visible feedback.
        // Use the same scheme-derived colours as the extra-keys buttons so the contrast
        // between idle and active states is clearly visible.
        // Active background: a clearly visible highlight. The scheme-derived
        // buttonActiveBg is only a faint (default ~12% alpha) tint, so compose a
        // stronger overlay of the active colour onto the terminal background and
        // present it at high opacity so the idle -> active change is unmistakable.
        int activeFill = TermuxColorSchemeManager.withAlpha(
                TermuxColorSchemeManager.compositeColors(
                        mActivity.getColorSchemeManager().getSchemeBackground(),
                        ColorSchemeUtils.getButtonActiveBackground(isSchemeLight, 55)),
                230);
        FloatingControlStyles.applyCircleButtonStyle(mActivity, R.id.new_session_tab_button,
                buttonBg, activeFill, buttonText);

        // Session tabs themselves: translucent background (selected = active tone) + scheme fg.
        TermuxSessionTabsController tabsController = mActivity.getTermuxSessionTabsController();
        if (tabsController != null) {
            tabsController.ops.applySchemeColorsToTabs(buttonText, buttonBg, buttonActiveBg);
        }

        // Text input field: foreground from the scheme, translucent container background.
        // Drag handles for text selection also follow the scheme foreground colour.
        FloatingControlStyles.applyTextInputColors(mActivity, buttonText, selectionHighlight);
        // The input panel is an ordinary panel whenever it sits in the extra keys' place, so it gets
        // the plain translucent tints here. While it floats over the terminal it is one of the
        // elements drawn on the terminal itself, so applyFloatingControlColors() paints it with the
        // very same pair as the toggle button and the scrollbar thumb — that is the only way it can
        // keep following the terminal's live background, which this path knows nothing about.
        if (!mActivity.isTextInputPanelOverTerminal()) {
            applyTextInputPanelContainerColors(buttonBg, buttonActiveBg);
        }

        withTerminalView(tv -> {
            // Terminal text-selection drag handles follow the scheme foreground, just like the
            // input-panel selection handles.
            tv.setTextSelectionHandleColor(buttonText);
            // The ActionMode (text-selection CAB) bar + title also follow the scheme.
            // Android < 8 keeps the legacy ActionMode theme (ThemeOverlay.BaseActivity.LegacyMenu.*)
            // so the selection UI and its "More" menu follow the app's light/dark setting in
            // standard colours there.
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                tv.setTextSelectionActionModeColors(buttonActiveBg, buttonText);
            }
        });

        // NOTE: the status-bar styling is deliberately NOT applied here: applyPanelColors() has
        // exactly one caller, which invokes TermuxActivity.applySchemeColors() immediately
        // afterwards and that already calls applySystemBarColors() with the same cached scheme
        // background and lightness.
    }

    /**
     * Style the elements drawn on the terminal itself: the input-panel toggle button, the scrollbar
     * thumb and — while it floats over the terminal — the input panel's container. Their colour
     * follows the <em>live</em> terminal background, which {@link #updateBackgroundColor()} knows
     * and {@link #applyPanelColors(boolean)} does not, so that is what re-runs just this.
     */
    private void applyFloatingControlColors(boolean isSchemeLight) {
        final int fill = mActivity.getFloatingButtonFill();
        final int stroke = mActivity.getFloatingButtonStroke();
        final int strokePx = Math.round(mActivity.getResources().getDimension(R.dimen.terminal_text_input_stroke));

        // The toggle and quick actions are always composited with the terminal background, so
        // they always carry the shadow that lifts them off it.
        final int shadowElevationPx = FloatingShadow.elevationPx(mActivity.getResources());
        final int controlShadowColor = FloatingShadow.color(mActivity.getResources(),
            isSchemeLight, R.fraction.floating_shadow_alpha);

        final int textColor = mActivity.getButtonText();

        // Over-terminal tabs use the input panel's 80%-opaque fill, stroke and shadow, so the
        // strip reads as part of the floating panel family.
        final int panelShadowColor = FloatingShadow.color(mActivity.getResources(), isSchemeLight,
            R.fraction.floating_panel_shadow_alpha);
        applyOverlayAppearanceToTabs(strokePx, shadowElevationPx, panelShadowColor);

        FloatingControlStyles.applyFloatingButtonStyle(mActivity, R.id.toggle_text_input_button,
            fill, stroke, strokePx, textColor, shadowElevationPx, controlShadowColor);
        // Quick actions must match the pencil's fill, stroke, icon tint and shadow, not the
        // extra-keys button style. Each needs its own state list, or a press would press all three.
        for (int actionId : INPUT_PANEL_ACTION_IDS) {
            FloatingControlStyles.applyFloatingButtonStyle(mActivity, actionId,
                fill, stroke, strokePx, textColor, shadowElevationPx, controlShadowColor);
        }
        // The overview's add-session button is the pencil's twin and must follow the same live
        // terminal colours and shadow while the grid is open.
        FloatingControlStyles.applyFloatingButtonStyle(mActivity, R.id.session_overview_add_button,
            fill, stroke, strokePx, textColor, shadowElevationPx, controlShadowColor);

        applyFloatingPanelSurface(isSchemeLight, shadowElevationPx);
        applyActionRowElevation();

        // Every bound page, not just the active one: a neighbour bound while it was off screen
        // would otherwise keep whatever colours it last saw.
        forEachBoundTerminalView(view -> applyScrollbarStyleTo(view, isSchemeLight));
    }

    private void applyOverlayAppearanceToTabs(int strokePx, int shadowElevationPx,
                                              int panelShadowColor) {
        final TermuxSessionTabsController tabsController =
                mActivity.getTermuxSessionTabsController();
        if (tabsController == null) {
            return;
        }
        tabsController.ops.applyOverlayAppearance(mActivity.isTabPanelOverTerminal(),
            mActivity.getFloatingPanelFill(), mActivity.getFloatingPanelStroke(),
            mActivity.getFloatingPanelStroke(), strokePx, shadowElevationPx, panelShadowColor);
    }

    private void applyFloatingPanelSurface(boolean isSchemeLight, int shadowElevationPx) {
        // The floating panel follows the live terminal background too, with its own fill opacity;
        // otherwise it is an ordinary panel painted by applyPanelColors().
        final View panel = mActivity.findViewById(R.id.terminal_toolbar_text_input_container);
        if (mActivity.isTextInputPanelOverTerminal()) {
            applyTextInputPanelContainerColors(mActivity.getFloatingPanelFill(),
                mActivity.getFloatingPanelStroke());
            FloatingShadow.apply(panel, shadowElevationPx,
                FloatingShadow.color(mActivity.getResources(), isSchemeLight,
                    R.fraction.floating_panel_shadow_alpha));
        } else {
            FloatingShadow.apply(panel, 0, Color.TRANSPARENT);
        }
    }

    private void applyActionRowElevation() {
        // The action row sits directly above the floating panel; raise it just above the panel's
        // elevation so its children's shadows land on the panel instead of being drawn under it.
        // The row has no background, so this only changes draw order.
        final View actionRow = mActivity.findViewById(R.id.input_panel_actions);
        if (actionRow == null) {
            return;
        }
        final View panel = mActivity.findViewById(R.id.terminal_toolbar_text_input_container);
        final float panelElevation = panel != null ? panel.getElevation() : 0f;
        actionRow.setTranslationZ(panelElevation > 0f ? panelElevation + 1f : 0f);
    }

    /**
     * Paint the input panel's container with the given fill and stroke.
     *
     * <p>Fill = inactive control colour, stroke = active one, so the panel reads as part of the
     * same control family whichever way it is filled.
     */
    private void applyTextInputPanelContainerColors(int fill, int stroke) {
        FloatingControlStyles.applyTextInputPanelColors(
            mActivity.findViewById(R.id.terminal_toolbar_text_input_container), fill, stroke);
    }

    /** Applies the floating-control colours and shadow to one page's scrollbar Views. */
    private void applyScrollbarStyleTo(@NonNull TerminalView terminalView, boolean isSchemeLight) {
        final int elevationPx = FloatingShadow.elevationPx(mActivity.getResources());
        final int shadowColor = FloatingShadow.color(mActivity.getResources(), isSchemeLight,
                R.fraction.floating_shadow_alpha);
        terminalView.setScrollbarColors(mActivity.getFloatingButtonFill(),
                mActivity.getFloatingButtonStroke());
        FloatingShadow.apply(terminalView.getScrollbarThumbView(), elevationPx, shadowColor);
        final View scrollToBottomButton = terminalView.getScrollToBottomButtonView();
        if (scrollToBottomButton != null) {
            FloatingShadow.apply(scrollToBottomButton, elevationPx, shadowColor);
            if (scrollToBottomButton instanceof ImageView) {
                ((ImageView) scrollToBottomButton).setColorFilter(mActivity.getButtonText(),
                        PorterDuff.Mode.SRC_ATOP);
            }
        }
    }

    public void updateBackgroundColor() {
        TerminalSession session = mActivity.getCurrentSession();
        if (session != null && session.getEmulator() != null) {
            // NOTE: Do NOT reset mColors here. This method is also called from shell-driven OSC
            // dynamic color changes and must only *reflect* the live color array onto the activity
            // background, never overwrite it with COLOR_SCHEME (that would discard OSC 4/11 colors).
            // The live emulator color array is re-synced to COLOR_SCHEME by
            // applyTerminalColorScheme() (invoked from checkForFontAndColors(), which runs again in
            // onServiceConnected() once the session is attached after a recreate()).
            int bg = session.getEmulator().mColors.mCurrentColors[TextStyle.COLOR_INDEX_BACKGROUND];
            // A background that changed without the scheme changing (OSC 4/11, or a tab whose
            // session repainted its own palette) leaves the floating controls mixed with a colour
            // the terminal no longer shows.
            if (mActivity.getColorSchemeManager().refreshFloatingColorsForBackground(bg)) {
                applyFloatingControlColors(ColorSchemeUtils.isColorLight(bg));
            }
            // The overview owns the window surface while it is visible. Its backdrop uses a
            // deliberately higher transparency than the terminal, so a normal terminal paint
            // here would make the grid briefly more opaque on every session switch, including
            // the switch that follows the overview's add-session button.
            mActivity.applyTerminalWindowBackground(bg);
        } else if (mActivity.isSessionOverviewShowing()
                && mActivity.getSessionOverviewController() != null) {
            // No emulator to read a colour from, but the overview still needs to re-bake its
            // cards and fall back to the scheme background.
            mActivity.getSessionOverviewController().onTerminalBackgroundChanged();
        }
    }

}
