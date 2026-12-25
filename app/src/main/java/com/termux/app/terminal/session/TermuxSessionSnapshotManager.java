package com.termux.app.terminal.session;

import com.termux.app.TermuxAppConstants;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.app.TermuxActivity;
import com.termux.app.TermuxService;
import com.termux.shared.logger.Logger;
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.shared.termux.settings.properties.TermuxAppSharedProperties;
import com.termux.terminal.TerminalSession;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Persists and restores the set of open terminal tabs (working directory, name,
 * failsafe flag) plus the active tab index across app restarts, so a cold start
 * (e.g. after the {@code TermuxService} was killed) can reopen the same tabs.
 * <p>
 * The snapshot is stored in {@code termux_prefs} as a JSON string. Saving happens
 * on {@code onStop} (and whenever sessions are alive) and restoring on
 * {@code onServiceConnected} when the service has no live sessions.
 */
public class TermuxSessionSnapshotManager {

    private static final String LOG_TAG = "TermuxSessionSnapshotManager";

    private static final String PREF_RESTORE_SESSIONS = "restore_sessions";
    private static final String PREF_SESSION_SNAPSHOT = "session_snapshot";

    /** Owns the service binding, current session and properties we read from. */
    private final TermuxActivity mActivity;

    /**
     * Last JSON string this manager actually handed to {@link SharedPreferences}.
     * <p>
     * {@code SharedPreferences.Editor.apply()} always serialises the WHOLE preferences file,
     * even when the value is identical, and on API 28+ {@code QueuedWork.waitToFinish()} blocks
     * the UI thread in {@code onStop} until every queued write hits the disk. Remembering the
     * last written value turns the common "background with nothing changed" case into a no-op
     * (and it also skips the N {@code /proc/<pid>/cwd} readlinks that building the JSON costs).
     */
    private String mLastWrittenSnapshotJson;

    /** Tokens for VT snapshots to restore on newly created sessions, keyed by new session handle. */
    private final Map<String, String> mPendingStateRestoreTokens = new HashMap<>();

    private static final long SNAPSHOT_RESTORE_TIMEOUT_MS = 3000L;

    public TermuxSessionSnapshotManager(final TermuxActivity activity) {
        mActivity = activity;
    }

    /**
     * Get the {@code termux_prefs} SharedPreferences. The manager only ever
     * reads/writes the snapshot-related key and the restore toggle.
     */
    private SharedPreferences getPrefs() {
        return mActivity.getSharedPreferences(TermuxAppConstants.Preferences.FILE_NAME, Context.MODE_PRIVATE);
    }

    /** Whether restoring open tabs on launch is enabled (default: off). */
    public boolean isRestoreSessionsEnabled() {
        return getPrefs().getBoolean(PREF_RESTORE_SESSIONS, false);
    }

    /**
     * Snapshot the currently open tabs (working directory, name, failsafe flag)
     * plus the index of the active tab, and persist it as JSON. Called on onStop
     * so a later cold start (service killed) can reopen the same tabs. When the
     * feature is off, the stored snapshot is cleared instead.
     */
    public void saveSessionSnapshot() {
        final SharedPreferences prefs = getPrefs();
        if (!isRestoreSessionsEnabled()) {
            clearSnapshot(prefs);
            return;
        }
        // While the service is shutting down (e.g. the notification Exit action kills sessions
        // one-by-one, each firing termuxSessionListNotifyUpdated which calls this method) skip
        // saving so the last full snapshot (taken while all tabs were alive) is preserved
        // instead of being shrunk to the last surviving tab.
        final List<TermuxSession> sessions = activeSessionsOrNull();
        // An empty list means the sessions were already killed (e.g. the Exit notification
        // action fires before onStop). Do NOT wipe the snapshot in that case: keep the last
        // non-empty snapshot so it can be restored.
        if (sessions == null || sessions.isEmpty()) {
            return;
        }

        // No session is bound to this activity instance, so the active tab cannot be derived.
        // That is the case for an instance that was recreated while the app was in the
        // background: its onStop() runs BEFORE onServiceConnected() has re-attached the
        // sessions (theme change from Settings, system day/night switch). Keep the snapshot
        // already on disk rather than rewriting it with active = 0, which would make a later
        // cold start reopen the FIRST tab. The same premature onStop also wipes the stored
        // current-session handle — see TermuxTerminalSessionActivityClient#setCurrentStoredSession.
        final TerminalSession current = mActivity.getCurrentSession();
        if (current == null) {
            return;
        }

        persistSnapshot(prefs, buildSnapshot(sessions, current));
    }

    /**
     * Start asynchronous VT state captures for every live session. Used on activity recreation /
     * instance-state save; never blocks on the snapshot bytes and never writes them to disk.
     */
    public void captureStateSnapshots() {
        if (!isRestoreSessionsEnabled()) {
            TerminalStateSnapshotStore.shared().clear();
            return;
        }
        captureStateSnapshots(activeSessionsOrNull());
    }

    @Nullable
    private List<TermuxSession> activeSessionsOrNull() {
        final TermuxService service = activeServiceOrNull();
        return service != null ? service.getTermuxSessions() : null;
    }

    @Nullable
    private TermuxService activeServiceOrNull() {
        final TermuxService service = mActivity.getTermuxService();
        return service != null && !service.isWantsToStop() ? service : null;
    }

    private void captureStateSnapshots(@Nullable List<TermuxSession> sessions) {
        if (sessions == null || sessions.isEmpty()) {
            return;
        }
        final TerminalStateSnapshotStore store = TerminalStateSnapshotStore.shared();
        for (int i = 0; i < sessions.size(); i++) {
            final TerminalSession terminal = terminalAt(sessions, i);
            if (terminal != null) {
                store.capture(terminal);
            }
        }
    }

    @Nullable
    private static TerminalSession terminalAt(@NonNull List<TermuxSession> sessions, int i) {
        final TermuxSession ts = sessions.get(i);
        return ts != null ? ts.getTerminalSession() : null;
    }

    private void clearSnapshot(SharedPreferences prefs) {
        TerminalStateSnapshotStore.shared().clear();
        // Only clear once: repeated removes would rewrite the file for nothing.
        if (mLastWrittenSnapshotJson != null || prefs.contains(PREF_SESSION_SNAPSHOT)) {
            prefs.edit().remove(PREF_SESSION_SNAPSHOT).apply();
            mLastWrittenSnapshotJson = null;
        }
    }

    @Nullable
    private static String buildSnapshot(List<TermuxSession> sessions, TerminalSession current) {
        final JSONArray tabs = new JSONArray();
        int activeIndex = 0;
        for (int i = 0; i < sessions.size(); i++) {
            final TermuxSession ts = sessions.get(i);
            final TerminalSession terminal = ts.getTerminalSession();
            final ExecutionCommand cmd = ts.getExecutionCommand();
            try {
                tabs.put(buildTab(terminal, cmd));
            } catch (JSONException e) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Failed to snapshot session", e);
            }
            if (terminal == current) {
                activeIndex = i;
            }
        }

        try {
            final JSONObject snapshot = new JSONObject();
            snapshot.put("tabs", tabs);
            snapshot.put("active", activeIndex);
            return snapshot.toString();
        } catch (JSONException e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to persist session snapshot", e);
            return null;
        }
    }

    private static JSONObject buildTab(TerminalSession terminal, ExecutionCommand cmd)
            throws JSONException {
        final JSONObject tab = new JSONObject();
        String cwd = terminal != null ? terminal.getCwd() : null;
        if (TextUtils.isEmpty(cwd) && cmd != null) {
            cwd = cmd.workingDirectory;
        }
        tab.put("cwd", cwd == null ? "" : cwd);
        tab.put("name", cmd != null && cmd.shellName != null ? cmd.shellName : "");
        tab.put("failsafe", cmd != null && cmd.isFailsafe);
        tab.put("state_snapshot", terminal != null ? terminal.mHandle : "");
        return tab;
    }

    private void persistSnapshot(SharedPreferences prefs, @Nullable String json) {
        if (json == null) {
            return;
        }
        // Skip the write when the snapshot is byte-identical to what is already on disk:
        // apply() would still serialise the entire termux_prefs file for nothing.
        if (json.equals(mLastWrittenSnapshotJson)) {
            return;
        }
        prefs.edit().putString(PREF_SESSION_SNAPSHOT, json).apply();
        mLastWrittenSnapshotJson = json;
    }

    /**
     * Forget the "already written" memo so the next {@link #saveSessionSnapshot()} really writes.
     * Called after a restore, so a rebuilt session list is never skipped as unchanged, and on
     * activity (re)creation, where the in-memory memo must not outlive the object it describes.
     */
    public void invalidateWrittenSnapshotMemo() {
        mLastWrittenSnapshotJson = null;
    }

    /**
     * Reopen the tabs saved by {@link #saveSessionSnapshot()} in the same order,
     * directories and names, then select the previously-active tab. Returns true
     * if at least one tab was restored. Called from onServiceConnected only when
     * the service has no live sessions (i.e. a genuine cold start).
     */
    public boolean restoreSessionSnapshot() {
        mPendingStateRestoreTokens.clear();
        if (!isRestoreSessionsEnabled()) {
            return false;
        }
        final String json = getPrefs().getString(PREF_SESSION_SNAPSHOT, null);
        final TermuxService service = mActivity.getTermuxService();
        if (TextUtils.isEmpty(json) || service == null) {
            return false;
        }

        // Sessions are about to be rebuilt from the snapshot — the memo now describes a session
        // list that no longer exists, so the next save must really write.
        invalidateWrittenSnapshotMemo();

        final int[] restored = new int[1];
        final int active;
        try {
            active = restoreTabs(json, service, restored);
        } catch (JSONException e) {
            mPendingStateRestoreTokens.clear();
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to restore session snapshot", e);
            return false;
        }
        if (restored[0] == 0) {
            mPendingStateRestoreTokens.clear();
            return false;
        }

        selectRestoredSession(service, active);
        return true;
    }

    /**
     * Remove and return the source snapshot tokens for the restored sessions in list order.
     * Called on the main thread before the restored sessions are initialized off the main thread.
     */
    @Nullable
    public String[] consumeStateRestoreTokens(@NonNull List<TermuxSession> sessions) {
        if (mPendingStateRestoreTokens.isEmpty()) {
            return null;
        }
        final String[] tokens = new String[sessions.size()];
        for (int i = 0; i < sessions.size(); i++) {
            final TerminalSession terminal = terminalAt(sessions, i);
            if (terminal != null) {
                tokens[i] = mPendingStateRestoreTokens.remove(terminal.mHandle);
            }
        }
        mPendingStateRestoreTokens.clear();
        return tokens;
    }

    /**
     * Restore in-memory VT snapshots onto freshly initialized sessions. Runs off the main thread
     * after each session's backend is active; any missing, malformed or timed-out snapshot leaves
     * the new session's clean terminal untouched.
     */
    public static void restoreStateSnapshots(@NonNull List<TermuxSession> sessions,
                                             @Nullable String[] tokens) {
        if (tokens == null || tokens.length == 0) {
            return;
        }
        final TerminalStateSnapshotStore store = TerminalStateSnapshotStore.shared();
        // One deadline for the whole batch so a hung worker cannot delay pager sync forever.
        final long deadlineNanos = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(SNAPSHOT_RESTORE_TIMEOUT_MS);
        for (int i = 0; i < sessions.size() && i < tokens.length; i++) {
            final String token = tokens[i];
            if (TextUtils.isEmpty(token)) {
                continue;
            }
            final TermuxSession ts = sessions.get(i);
            final TerminalSession terminal = ts != null ? ts.getTerminalSession() : null;
            if (terminal == null) {
                continue;
            }
            final byte[] snapshot = store.take(token);
            if (snapshot == null || snapshot.length == 0) {
                continue;
            }
            if (!terminal.hasActiveTerminalBackend()) {
                Logger.logWarn(LOG_TAG, "Skipping state snapshot restore: backend unavailable");
                continue;
            }
            final long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0) {
                Logger.logWarn(LOG_TAG,
                        "Skipping state snapshot restore: timeout, keeping a clean terminal");
                continue;
            }
            try {
                terminal.restoreStateSnapshot(snapshot)
                        .get(remainingNanos, TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                Logger.logWarn(LOG_TAG, "Interrupted while restoring state snapshot");
            } catch (Exception e) {
                final Throwable cause = e.getCause() != null ? e.getCause() : e;
                Logger.logWarn(LOG_TAG,
                        "Failed to restore state snapshot, keeping a clean terminal: " + cause);
            }
        }
    }

    private int restoreTabs(String json, TermuxService service, int[] restored)
            throws JSONException {
        final TermuxAppSharedProperties properties = mActivity.getProperties();
        final JSONObject snapshot = new JSONObject(json);
        final int active = snapshot.optInt("active", 0);
        final JSONArray tabs = snapshot.optJSONArray("tabs");
        if (tabs == null || tabs.length() == 0) {
            return active;
        }
        for (int i = 0; i < tabs.length(); i++) {
            restoreTab(tabs.optJSONObject(i), service, properties, restored);
        }
        return active;
    }

    private void restoreTab(@Nullable JSONObject tab, TermuxService service,
                            TermuxAppSharedProperties properties, int[] restored) {
        if (tab == null) {
            return;
        }
        final String cwd = tab.optString("cwd", "");
        final String name = tab.optString("name", "");
        final boolean failsafe = tab.optBoolean("failsafe", false);
        String workingDirectory = TextUtils.isEmpty(cwd)
                ? properties.getDefaultWorkingDirectory() : cwd;
        workingDirectory = TermuxShellEnvironment.sanitizeWorkingDirectory(mActivity, workingDirectory);
        final TermuxSession session = service.createTermuxSession(null, null, null,
                workingDirectory, failsafe, TextUtils.isEmpty(name) ? null : name);
        if (session != null) {
            restored[0]++;
            final String stateSnapshotToken = tab.optString("state_snapshot", "");
            final TerminalSession terminal = session.getTerminalSession();
            if (terminal != null && !TextUtils.isEmpty(stateSnapshotToken)) {
                mPendingStateRestoreTokens.put(terminal.mHandle, stateSnapshotToken);
            }
        }
    }

    private void selectRestoredSession(TermuxService service, int active) {
        final List<TermuxSession> sessions = service.getTermuxSessions();
        if (sessions == null || sessions.isEmpty()) {
            return;
        }
        final int idx = Math.max(0, Math.min(active, sessions.size() - 1));
        final TerminalSession session = sessions.get(idx).getTerminalSession();
        mActivity.getTermuxTerminalSessionClient().setCurrentSession(session);
        // Persist the handle so that getCurrentStoredSessionOrLast() (called
        // from a subsequent syncTerminalPagerToService() on the background-init
        // thread) finds it instead of falling back to getLastTermuxSession()
        // (the rightmost tab). Without this, a cold-start restore would first
        // select the correct tab via setCurrentSession -> mPendingInitialSession,
        // but after that flag is consumed by the pager sync in
        // termuxSessionListNotifyUpdated(), the deferred background-thread
        // syncTerminalPagerToService() would override the selection with the
        // last tab.
        mActivity.getPreferences().setCurrentSession(session.mHandle);
    }
}
