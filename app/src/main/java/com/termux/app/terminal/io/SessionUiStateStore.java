package com.termux.app.terminal.io;

import android.os.Bundle;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.terminal.TerminalSession;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Single in-memory authority for ALL per-session UI state plus a couple of global
 * UI flags. Supersedes TextInputSessionStateManager (keeps its public API 1:1 and
 * adds scroll position + soft-keyboard intent + (de)serialization).
 *
 * <p>Persistence tiers:
 * <ul>
 * <li>L1 (this object): authoritative while the process is alive, keyed by
 *     {@link TerminalSession#mHandle}.</li>
 * <li>L2 ({@link #saveToBundle(Bundle)} / {@link #restoreFromBundle(Bundle)}):
 *     survives activity recreation. The TermuxService (and therefore the session
 *     handles) survives recreation, so keying by handle stays valid.</li>
 * <li>L3 ({@link #exportToJson(List, int)} / {@link #importFromJson(String, List)}):
 *     survives process death. Handles do NOT survive (sessions are rebuilt from the
 *     snapshot and get fresh handles), so the JSON is indexed by position in the
 *     session list and re-keyed onto the restored sessions in the same order.</li>
 * </ul>
 */
public final class SessionUiStateStore {

    // Process-scoped, not per-activity: the keys are TerminalSession.mHandle and the bubble is a
    // second TermuxActivity instance, so a per-instance store gave the two windows two independent
    // views of one session — text typed in the full-screen window was missing in the bubble.
    private static volatile SessionUiStateStore sShared;

    @NonNull
    public static SessionUiStateStore shared() {
        SessionUiStateStore store = sShared;
        if (store == null) {
            synchronized (SessionUiStateStore.class) {
                store = sShared;
                if (store == null) {
                    store = new SessionUiStateStore();
                    sShared = store;
                }
            }
        }
        return store;
    }

    // Bundle keys — legacy keys kept identical so an in-flight recreation after an
    // upgrade still reads previously saved state.
    public static final String ARG_TEXT_INPUT_PER_SESSION = "text_input_per_session";
    public static final String ARG_TEXT_INPUT_VISIBLE_PER_SESSION = "text_input_visible_per_session";
    public static final String ARG_FOCUS_ON_INPUT_PER_SESSION = "focus_on_input_per_session";
    public static final String ARG_TEXT_INPUT_CARET_PER_SESSION = "text_input_caret_per_session";
    // New keys.
    public static final String ARG_SCROLL_TOP_PER_SESSION = "scroll_top_per_session";
    public static final String ARG_SCROLL_ROWS_PER_SESSION = "scroll_rows_per_session";
    public static final String ARG_SOFT_KEYBOARD_VISIBLE = "soft_keyboard_visible";
    public static final String ARG_ACTIVE_SESSION_INDEX = "active_session_index";
    public static final String ARG_KB_INTENT_PER_SESSION = "kb_intent_per_session";

    /** Hard cap for stored per-session input text so Bundle/JSON can never explode. */
    private static final int MAX_STORED_INPUT_LENGTH = 32_000;

    /** UI state of a single terminal session (keyed by TerminalSession.mHandle). */
    public static final class SessionUiState {
        @Nullable public String textInput;
        public int caret = -1;
        public boolean panelVisible;
        public boolean hasPanelVisible;
        public boolean focusOnInput;
        /** Whether the soft keyboard SHOULD be open for this session (per-session restore intent). */
        public boolean hasKeyboardIntent = false;
        public boolean keyboardIntent = false;
        /** TerminalView.mTopRow at save time (0 == follow-the-bottom). */
        public int scrollTopRow;
        /** activeTranscriptRows() at save time, for proportional remap on restore. */
        public int scrollTranscriptRows;
        public SessionUiState() {}
    }

    private final HashMap<String, SessionUiState> mStates = new HashMap<>();

    /** Global: whether the soft keyboard SHOULD be visible (restore intent). Default hidden. */
    private boolean mSoftKeyboardVisibleIntent = false;
    /** Whether keyboard intents are tracked at all (controlled by keyboard_state_follow_tab_switch). */
    private boolean mKeyboardIntentTrackingEnabled = true;
    /** Active session index recorded at save time (Bundle restore path). */
    private int mActiveSessionIndex = -1;

    @Nullable
    private SessionUiState existingState(@Nullable TerminalSession session) {
        return session == null ? null : mStates.get(session.mHandle);
    }

    @NonNull
    private SessionUiState state(@NonNull String handle) {
        SessionUiState s = mStates.get(handle);
        if (s == null) {
            s = new SessionUiState();
            mStates.put(handle, s);
        }
        return s;
    }

    // ── Text input content ──────────────────────────────────────────────

    public void saveInput(@NonNull String handle, @Nullable String text) {
        if (text != null && !text.isEmpty()) {
            if (text.length() > MAX_STORED_INPUT_LENGTH) {
                text = text.substring(text.length() - MAX_STORED_INPUT_LENGTH);
            }
            state(handle).textInput = text;
        } else {
            SessionUiState s = mStates.get(handle);
            if (s != null) {
                s.textInput = null;
            }
        }
    }

    @Nullable
    public String getInputText(@NonNull String handle) {
        SessionUiState s = mStates.get(handle);
        return s != null ? s.textInput : null;
    }

    // ── Panel visibility ────────────────────────────────────────────────

    public void setVisible(@NonNull String handle, boolean visible) {
        SessionUiState s = state(handle);
        s.panelVisible = visible;
        s.hasPanelVisible = true;
    }

    public boolean isVisible(@NonNull String handle) {
        SessionUiState s = mStates.get(handle);
        return s != null && s.panelVisible;
    }

    public boolean hasVisible(@NonNull String handle) {
        SessionUiState s = mStates.get(handle);
        return s != null && s.hasPanelVisible;
    }

    // ── Focus (panel vs terminal) ───────────────────────────────────────

    public void setFocusOnInput(@Nullable TerminalSession session, boolean focusOnInput) {
        if (session != null) {
            state(session.mHandle).focusOnInput = focusOnInput;
        }
    }

    public boolean isFocusOnInput(@NonNull String handle) {
        SessionUiState s = mStates.get(handle);
        return s != null && s.focusOnInput;
    }

    public boolean isFocusOnInput(@Nullable TerminalSession session) {
        SessionUiState s = existingState(session);
        return s != null && s.focusOnInput;
    }

    // ── Caret ───────────────────────────────────────────────────────────

    /** Values < 0 (e.g. the -1 sentinel of EditText.getSelectionStart()) are ignored. */
    public void setCaret(@NonNull String handle, int caret) {
        if (caret < 0) {
            return;
        }
        state(handle).caret = caret;
    }

    /** @return stored caret position, or -1 if none recorded. */
    public int getCaret(@NonNull String handle) {
        SessionUiState s = mStates.get(handle);
        return (s != null) ? s.caret : -1;
    }

    // ── Terminal scroll position (TerminalView.mTopRow) ─────────────────

    /**
     * Save the scroll position of one session's terminal view.
     *
     * @param session        owner session; null is ignored.
     * @param topRow         TerminalView.getTopRow() (0 or negative).
     * @param transcriptRows activeTranscriptRows() at save time; used for the
     *                       proportional remap when the transcript size differs
     *                       at restore time (reflow / more output in between).
     */
    public void setScrollState(@Nullable TerminalSession session, int topRow, int transcriptRows) {
        if (session == null) {
            return;
        }
        SessionUiState s = state(session.mHandle);
        s.scrollTopRow = Math.min(0, topRow);
        s.scrollTranscriptRows = Math.max(0, transcriptRows);
    }

    public int getScrollTopRow(@Nullable TerminalSession session) {
        SessionUiState s = existingState(session);
        return (s != null) ? s.scrollTopRow : 0;
    }

    public int getScrollTranscriptRows(@Nullable TerminalSession session) {
        SessionUiState s = existingState(session);
        return (s != null) ? s.scrollTranscriptRows : 0;
    }

    // ── Global state ────────────────────────────────────────────────────

    /**
     * Globally enable or disable keyboard-intent recording. When disabled, already recorded
     * keyboard intents are cleared and reads return the hidden default, so no keyboard state
     * is recorded or applied while the feature option is off.
     */
    public void setKeyboardIntentTrackingEnabled(boolean enabled) {
        mKeyboardIntentTrackingEnabled = enabled;
        if (!enabled) {
            mSoftKeyboardVisibleIntent = false;
            for (SessionUiState s : mStates.values()) {
                s.hasKeyboardIntent = false;
                s.keyboardIntent = false;
            }
        }
    }

    public boolean isKeyboardIntentTrackingEnabled() {
        return mKeyboardIntentTrackingEnabled;
    }

    public void setSoftKeyboardVisibleIntent(boolean visible) {
        if (!mKeyboardIntentTrackingEnabled) {
            return;
        }
        mSoftKeyboardVisibleIntent = visible;
    }

    public boolean isSoftKeyboardVisibleIntent() {
        return mKeyboardIntentTrackingEnabled && mSoftKeyboardVisibleIntent;
    }

    // ── Per-session keyboard intent ─────────────────────────────────────

    /**
     * Record whether the soft keyboard should be open for the given session.
     * Only honest user-driven IME transitions (foreground, no restore/switch
     * in progress) reach this.
     */
    public void setSoftKeyboardIntent(@Nullable TerminalSession session, boolean visible) {
        if (!mKeyboardIntentTrackingEnabled || session == null) {
            return;
        }
        SessionUiState s = state(session.mHandle);
        s.hasKeyboardIntent = true;
        s.keyboardIntent = visible;
    }

    /**
     * Read the per-session keyboard intent. Falls back to the global intent for
     * sessions that have no recorded one (e.g. freshly created); both default to hidden.
     * While keyboard-intent tracking is disabled, always returns the hidden default.
     */
    public boolean isSoftKeyboardIntent(@Nullable TerminalSession session) {
        if (!mKeyboardIntentTrackingEnabled) {
            return false;
        }
        SessionUiState s = existingState(session);
        if (s == null || !s.hasKeyboardIntent) {
            return mSoftKeyboardVisibleIntent;
        }
        return s.keyboardIntent;
    }

    public void setActiveSessionIndex(int index) {
        mActiveSessionIndex = index;
    }

    // ── Cleanup ─────────────────────────────────────────────────────────

    /**
     * Clear only text/caret/focus, KEEPING the recorded visibility flag
     * (used after sending when the panel stays open).
     */
    public void clearInput(@NonNull String handle) {
        SessionUiState s = mStates.get(handle);
        if (s == null) {
            return;
        }
        s.textInput = null;
        s.caret = -1;
        s.focusOnInput = false;
    }

    public void clear(@NonNull String handle) {
        mStates.remove(handle);
    }

    public void clear(@Nullable TerminalSession session) {
        if (session != null) {
            clear(session.mHandle);
        }
    }

    /**
     * Drop every per-session entry and restore the global defaults. Called when the service
     * tears down, because session handles from that service can never be used again.
     */
    public void clearAll() {
        mStates.clear();
        mSoftKeyboardVisibleIntent = false;
        mActiveSessionIndex = -1;
    }

    // ── L2: Bundle (activity recreation; handles still valid) ───────────

    public void restoreFromBundle(@Nullable Bundle savedInstanceState) {
        if (savedInstanceState == null) {
            return;
        }

        restoreTextInputs(savedInstanceState.getBundle(ARG_TEXT_INPUT_PER_SESSION));
        restorePanelVisibility(savedInstanceState.getBundle(ARG_TEXT_INPUT_VISIBLE_PER_SESSION));
        restoreFocusOnInput(savedInstanceState.getBundle(ARG_FOCUS_ON_INPUT_PER_SESSION));
        restoreCaret(savedInstanceState.getBundle(ARG_TEXT_INPUT_CARET_PER_SESSION));
        restoreScroll(savedInstanceState.getBundle(ARG_SCROLL_ROWS_PER_SESSION),
            savedInstanceState.getBundle(ARG_SCROLL_TOP_PER_SESSION));
        if (mKeyboardIntentTrackingEnabled) {
            restoreKeyboardIntent(savedInstanceState.getBundle(ARG_KB_INTENT_PER_SESSION));
            if (savedInstanceState.containsKey(ARG_SOFT_KEYBOARD_VISIBLE)) {
                mSoftKeyboardVisibleIntent = savedInstanceState.getBoolean(ARG_SOFT_KEYBOARD_VISIBLE, false);
            }
        }
        mActiveSessionIndex = savedInstanceState.getInt(ARG_ACTIVE_SESSION_INDEX, -1);
    }

    private void restoreTextInputs(@Nullable Bundle textBundle) {
        if (textBundle == null) {
            return;
        }
        for (String key : textBundle.keySet()) {
            String value = textBundle.getString(key);
            if (value != null) {
                state(key).textInput = value;
            }
        }
    }

    private void restorePanelVisibility(@Nullable Bundle visBundle) {
        if (visBundle == null) {
            return;
        }
        for (String key : visBundle.keySet()) {
            SessionUiState s = state(key);
            s.panelVisible = visBundle.getBoolean(key);
            s.hasPanelVisible = true;
        }
    }

    private void restoreFocusOnInput(@Nullable Bundle focusBundle) {
        if (focusBundle == null) {
            return;
        }
        for (String key : focusBundle.keySet()) {
            state(key).focusOnInput = focusBundle.getBoolean(key);
        }
    }

    private void restoreCaret(@Nullable Bundle caretBundle) {
        if (caretBundle == null) {
            return;
        }
        for (String key : caretBundle.keySet()) {
            state(key).caret = caretBundle.getInt(key);
        }
    }

    private void restoreScroll(@Nullable Bundle scrollRowsBundle,
                               @Nullable Bundle scrollRowBundle) {
        if (scrollRowBundle == null) {
            return;
        }
        for (String key : scrollRowBundle.keySet()) {
            SessionUiState s = state(key);
            s.scrollTopRow = scrollRowBundle.getInt(key);
            if (scrollRowsBundle != null && scrollRowsBundle.containsKey(key)) {
                s.scrollTranscriptRows = scrollRowsBundle.getInt(key);
            }
        }
    }

    private void restoreKeyboardIntent(@Nullable Bundle kbBundle) {
        if (kbBundle == null) {
            return;
        }
        for (String key : kbBundle.keySet()) {
            SessionUiState s = state(key);
            s.hasKeyboardIntent = true;
            s.keyboardIntent = kbBundle.getBoolean(key);
        }
    }

    public void saveToBundle(@NonNull Bundle outState) {
        // Per-category Bundles are allocated lazily, on the first value that needs one —
        // up front they would mostly be empty (cold start / default-only sessions).
        Bundle textBundle = null;
        Bundle visBundle = null;
        Bundle focusBundle = null;
        Bundle caretBundle = null;
        Bundle scrollRowBundle = null;
        Bundle scrollRowsBundle = null;
        Bundle kbBundle = null;

        for (Map.Entry<String, SessionUiState> e : mStates.entrySet()) {
            final String key = e.getKey();
            final SessionUiState s = e.getValue();
            textBundle = withString(textBundle, key, s.textInput);
            visBundle = withBoolean(visBundle, key, s.hasPanelVisible, s.panelVisible);
            // Only TRUE focus is stored: focusOnInput defaults to false and restore reads
            // getBoolean(key) (false for a missing key), so dropping false entries is
            // behaviourally identical and avoids one entry per session for the common case.
            focusBundle = withBoolean(focusBundle, key, s.focusOnInput, true);
            caretBundle = withInt(caretBundle, key, s.caret >= 0, s.caret);
            scrollRowBundle = withScrollTop(scrollRowBundle, key, s);
            scrollRowsBundle = withScrollRows(scrollRowsBundle, key, s);
            if (mKeyboardIntentTrackingEnabled) {
                kbBundle = withBoolean(kbBundle, key, s.hasKeyboardIntent, s.keyboardIntent);
            }
        }

        putIfNotNull(outState, ARG_TEXT_INPUT_PER_SESSION, textBundle);
        putIfNotNull(outState, ARG_TEXT_INPUT_VISIBLE_PER_SESSION, visBundle);
        putIfNotNull(outState, ARG_FOCUS_ON_INPUT_PER_SESSION, focusBundle);
        putIfNotNull(outState, ARG_TEXT_INPUT_CARET_PER_SESSION, caretBundle);
        putIfNotNull(outState, ARG_SCROLL_TOP_PER_SESSION, scrollRowBundle);
        putIfNotNull(outState, ARG_SCROLL_ROWS_PER_SESSION, scrollRowsBundle);
        if (mKeyboardIntentTrackingEnabled) {
            putIfNotNull(outState, ARG_KB_INTENT_PER_SESSION, kbBundle);
            outState.putBoolean(ARG_SOFT_KEYBOARD_VISIBLE, mSoftKeyboardVisibleIntent);
        } else {
            outState.remove(ARG_KB_INTENT_PER_SESSION);
            outState.remove(ARG_SOFT_KEYBOARD_VISIBLE);
        }
        outState.putInt(ARG_ACTIVE_SESSION_INDEX, mActiveSessionIndex);
    }

    @Nullable
    private static Bundle withString(@Nullable Bundle bundle, String key, @Nullable String value) {
        if (value == null) {
            return bundle;
        }
        final Bundle target = bundle != null ? bundle : new Bundle();
        target.putString(key, value);
        return target;
    }

    @Nullable
    private static Bundle withBoolean(@Nullable Bundle bundle, String key,
                                      boolean present, boolean value) {
        if (!present) {
            return bundle;
        }
        final Bundle target = bundle != null ? bundle : new Bundle();
        target.putBoolean(key, value);
        return target;
    }

    @Nullable
    private static Bundle withInt(@Nullable Bundle bundle, String key,
                                  boolean present, int value) {
        if (!present) {
            return bundle;
        }
        final Bundle target = bundle != null ? bundle : new Bundle();
        target.putInt(key, value);
        return target;
    }

    @Nullable
    private static Bundle withScrollTop(@Nullable Bundle bundle, String key, SessionUiState s) {
        return withScrollField(bundle, key, s, s.scrollTopRow);
    }

    @Nullable
    private static Bundle withScrollRows(@Nullable Bundle bundle, String key, SessionUiState s) {
        return withScrollField(bundle, key, s, s.scrollTranscriptRows);
    }

    @Nullable
    private static Bundle withScrollField(@Nullable Bundle bundle, String key,
                                          SessionUiState s, int value) {
        return withInt(bundle, key,
            s.scrollTopRow != 0 || s.scrollTranscriptRows != 0, value);
    }

    private static void putIfNotNull(Bundle outState, String key, @Nullable Bundle bundle) {
        if (bundle != null) {
            outState.putBundle(key, bundle);
        }
    }

    // ── L3: JSON (process death; re-keyed by index) ─────────────────────

    /**
     * Serialize the store keyed by POSITION in the live session list. Session
     * handles are meaningless after a process death, so never put them in here.
     *
     * @param sessionsInOrder live session list in service/snapshot order.
     * @param activeIndex     index of the active session at save time.
     * @return JSON string or null on failure.
     */
    @Nullable
    public String exportToJson(@NonNull List<TerminalSession> sessionsInOrder, int activeIndex) {
        try {
            JSONObject root = new JSONObject();
            root.put("version", 1);
            root.put("activeIndex", activeIndex);
            // Panel visibility/focus and keyboard intents are RAM-only (not persisted).
            JSONArray arr = new JSONArray();
            for (TerminalSession session : sessionsInOrder) {
                SessionUiState s = (session != null) ? mStates.get(session.mHandle) : null;
                if (s == null) {
                    arr.put(JSONObject.NULL); // keep index alignment
                    continue;
                }
                JSONObject o = new JSONObject();
                if (s.textInput != null) {
                    o.put("text", s.textInput);
                }
                o.put("caret", s.caret);
                o.put("scrollRow", s.scrollTopRow);
                o.put("scrollRows", s.scrollTranscriptRows);
                arr.put(o);
            }
            root.put("sessions", arr);
            return root.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Re-key persisted (index-based) state onto freshly restored sessions.
     * {@code sessionsInOrder} MUST be in the same order the snapshot was saved in
     * (the snapshot manager restores sessions in order, so this holds).
     */
    public void importFromJson(@Nullable String json, @NonNull List<TerminalSession> sessionsInOrder) {
        if (json == null || json.isEmpty()) {
            return;
        }
        try {
            JSONObject root = new JSONObject(json);
            // Panel/focus/keyboard keys are RAM-only and not read back (old JSON may carry them).
            JSONArray arr = root.optJSONArray("sessions");
            if (arr == null) {
                return;
            }
            int n = Math.min(arr.length(), sessionsInOrder.size());
            for (int i = 0; i < n; i++) {
                TerminalSession session = sessionsInOrder.get(i);
                JSONObject o = arr.optJSONObject(i);
                if (session == null || o == null) {
                    continue;
                }

                SessionUiState s = state(session.mHandle);
                String text = o.optString("text", null);
                s.textInput = (text != null && text.length() > MAX_STORED_INPUT_LENGTH)
                        ? text.substring(text.length() - MAX_STORED_INPUT_LENGTH) : text;
                s.caret = o.optInt("caret", -1);
                s.scrollTopRow = o.optInt("scrollRow", 0);
                s.scrollTranscriptRows = o.optInt("scrollRows", 0);
            }
        } catch (Exception ignored) {
            // Ignored.
        }
    }
    public SessionUiStateStore() {}
}
