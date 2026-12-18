package com.termux.app.terminal.io.autocomplete;

import com.termux.app.TermuxAppConstants;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Resources;
import android.graphics.Color;
import android.text.Editable;
import android.text.SpannableString;
import android.util.TypedValue;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.HashSet;

import com.termux.R;
import com.termux.app.terminal.ui.TermuxColorSchemeManager;
import com.termux.app.terminal.shared.TextFade;
import com.termux.shared.termux.settings.preferences.TermuxPreferenceConstants;
import com.termux.app.terminal.shared.SwipeDeleteMath;

/**
 * Drives message-history suggestions: matching, ranking, insertion, and the text/caret
 * listeners. {@link AutoCompletePopupManager} renders the popup, {@link SuggestionEngine}
 * matches and ranks, and {@link HistorySnapshot} caches offsets per history version.
 *
 * <p>A full entry matches the text after the last newline. A sentence matches the active
 * sentence after the last sentence terminator. Full entries fill the first slots;
 * sentences fill the rest.
 */
public final class AutoCompleteController implements AutoCompleteDataProvider {

    /** Match the input-history row delete animation/timing exactly. */

    private final Context mContext;
    private EditText mInputField;
    private final MessageHistoryController mMessageHistoryCtrl;
    private final TermuxColorSchemeManager mColorSchemeManager;
    private final SharedPreferences mPrefs;
    /** Opaque row colour used while a swipe reveals the red delete underlay. */
    private final int mSuggestionNormalBg;
    /** Opaque pressed colour, composited exactly like an input-history row. */
    private final int mSuggestionHighlightBg;
    /** Touch slop of the left-swipe delete gesture. */
    private final int mSuggestionTouchSlop;
    /** Precomputed drag-to-delete floor; the 30% row-width part is evaluated per row. */
    private final int mSwipeDeleteFloorPx;

    // Suggestion data lives here; AutoCompletePopupManager owns the popup window.
    /** Current list of suggestion strings being displayed (message history). */
    private final java.util.ArrayList<String> mCurrentSuggestions = new java.util.ArrayList<>();
    /** Bumped whenever {@link #mCurrentSuggestions} changes (O(1) popup diff). */
    private int mSuggestionsVersion;
    /** Bumped whenever the typed line/sentence bases change (O(1) popup diff). */
    private int mPrefixVersion;
    /** Cached row prefixes, computed once per update (no per-row substring allocation). */
    @NonNull private String mRowLinePrefix = "";
    @NonNull private String mRowTail = "";
    /** Word starts of the cached prefixes, computed once per update. */
    private int mRowLineWordStart;
    private int mRowTailWordStart;

    /** Maximum suggestions to render ("suggestions_max_count"). */
    private int mDisplayMax = 4;
    /** Minimum typed sentence length before scanning ("autocomplete_min_prefix"). */
    private int mMinPrefix = 1;
    /** Offer individual sentences as well as full entries ("autocomplete_sentences_enabled"). */
    private boolean mSentenceSuggestionsEnabled = true;
    /** Suppress auto-complete during programmatic text changes (suggestion tap, etc.). */
    private boolean mSuppressAutoComplete;
    /** True while a session's saved input is being restored; mutes text-change handling. */
    private boolean mRestoringInput;
    /** Suppress auto-complete during an active swipe-to-select gesture. */
    private boolean mSwipeSuppressed;
    /** Force a full rescan on the next update, e.g. after a swipe replaces text. */
    private boolean mForceFullRescan;
    /** True after a downward swipe hid the popup; it stays hidden until the next committed text edit. */
    private boolean mPopupSwipeDismissed;
    /** True after an upward swipe expanded the popup; the next text edit collapses it. */
    private boolean mPopupExpanded;

    /** Set when the caret returns to the end, to bypass the unchanged-text early skip. */
    private boolean mForceRescanOnNextUpdate;

    /** Last known caret position, used to detect real movement without a selection listener. */
    private int mLastCaretPosition = -1;

    /** Reusable scratch set for case-folded candidate dedup across a scan/top-up. */
    private final HashSet<String> mSeenSet = new HashSet<>();

    /** Candidate metadata aligned by index with {@link #mCurrentSuggestions}. */
    private final ArrayList<SuggestionEngine.Candidate> mCandidates = new ArrayList<>();
    /** History snapshot for {@link #mSnapshotVersion}; rebuilt only when the version changes. */
    @Nullable private HistorySnapshot mSnapshot;
    /** History version of {@link #mSnapshot}. */
    private int mSnapshotVersion = -1;
    /** Resumable scan cursor for tier-2 top-ups. */
    @NonNull private final SuggestionEngine.ScanPos mScanPos = new SuggestionEngine.ScanPos();
    /** True when the last scan examined the whole history; no top-up is possible. */
    private boolean mScannedAll;
    /** Start and length of the typed active sentence in the input field. */
    private int mTypedTailStart;
    private int mTypedTailLen;
    /** Start and length of the typed line prefix (the full-entry match base). */
    private int mTypedLineStart;
    private int mTypedLineLen;
    /**
     * Incremental active-sentence state for the append-only hot path.
     * {@code mPendingTerminator} is the index of a terminator that would become a
     * sentence boundary if followed by whitespace/end; {@code mTailCandidateStart}
     * is the last confirmed sentence start to revert to if it is followed by a
     * non-whitespace character.
     */
    private int mPendingTerminator = -1;
    private int mTailCandidateStart = -1;
    /** True while skipping the whitespace run after a confirmed sentence boundary. */
    private boolean mBoundaryRun;
    /** True when the four {@code mTyped*} base fields describe the current text. */
    private boolean mBasesValid;
    /** Available popup width, cached for one rebuild; invalidated when the field width changes. */
    private int mCachedFieldWidth = -1;
    private int mCachedAvailWidth = -1;

    /** Pre-edit length, or -1 when the change was suppressed (restore, tap, swipe). */
    private int mAutoCompletePrevLen = -1;
    /** Start offset of the pending text change (from {@code onTextChanged}). */
    private int mAutoCompleteChangeStart;
    /** True when the pending change actually altered the text ({@code before != 0 || count != 0}). */
    private boolean mAutoCompleteTextChanged;
    /** Cheap up-front signal: the pending change is an IME composition (after != before). */
    private boolean mComposingChangePending = false;
    /** Count of characters being replaced (from onTextChanged). */
    private int mAutoCompleteChangeBefore;
    /** Count of new characters being inserted (from onTextChanged). */
    private int mAutoCompleteChangeCount;

    /** History version of the last rebuilt suggestion set. */
    private int mLastBuiltHistoryVersion = -1;

    @NonNull private final AutoCompletePopupManager mPopupManager;

    private final android.os.Handler mImeHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private Runnable mComposingCoalesce = null;

    /**
     * Swipe on a suggestion row appends its next words to the input selection;
     * lifting the finger commits them. Per-gesture state lives in the handler.
     */
    @NonNull private final AutoCompleteSwipeHandler mSwipeHandler;

    private final int mPopupCornerRadiusPx;
    private final int mPopupElevationPx;
    private final int mPopupItemPadHPx;
    private final int mPopupItemPadVPx;
    private final int mPopupMinWidthPx;
    private final int mPopupWidthMarginPx;
    private final float mPopupWidthFraction;
    private final int mPopupXOffsetPx;
    private final int mPopupEdgeMarginPx;
    private final int mPopupYOffsetPx;
    private final int mPopupMinYPx;
    private final float mPopupContentAlpha;
    private final float mPopupShadowAlpha;

    /**
     * @param context              the host Activity/Context (used for resources and the window).
     * @param inputField           the terminal toolbar EditText the suggestions are anchored to.
     * @param messageHistoryCtrl   the message-history controller (history list + version + add/save/load).
     * @param colorSchemeManager   the colour-scheme manager that vends popup colours.
     */
    public AutoCompleteController(@NonNull Context context, @NonNull EditText inputField,
            @NonNull MessageHistoryController messageHistoryCtrl,
            @NonNull TermuxColorSchemeManager colorSchemeManager) {
        mContext = context;
        mInputField = inputField;
        mMessageHistoryCtrl = messageHistoryCtrl;
        mColorSchemeManager = colorSchemeManager;
        mPrefs = context.getSharedPreferences(TermuxAppConstants.Preferences.FILE_NAME, Context.MODE_PRIVATE);
        mSuggestionNormalBg = colorSchemeManager.getHistoryPopupBg();
        mSuggestionHighlightBg = TermuxColorSchemeManager.compositeColors(
                mSuggestionNormalBg, colorSchemeManager.getHistoryHighlightFill());
        mSuggestionTouchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        mSwipeDeleteFloorPx = context.getResources()
                .getDimensionPixelSize(R.dimen.swipe_delete_threshold);
        readPreferences();
        // Keep the history index in the same mode as this controller. The history
        // controller is a process-wide singleton and may have loaded before the
        // activity applied the preference.
        mMessageHistoryCtrl.setSentenceIndexEnabled(mSentenceSuggestionsEnabled);
        Resources res = context.getResources();
        mPopupCornerRadiusPx = res.getDimensionPixelSize(R.dimen.autocomplete_popup_corner_radius);
        mPopupElevationPx = res.getDimensionPixelSize(R.dimen.autocomplete_popup_elevation);
        mPopupItemPadHPx = res.getDimensionPixelSize(R.dimen.autocomplete_popup_item_padding_horizontal);
        mPopupItemPadVPx = res.getDimensionPixelSize(R.dimen.autocomplete_popup_item_padding_vertical);
        mPopupMinWidthPx = res.getDimensionPixelSize(R.dimen.autocomplete_popup_min_width);
        mPopupWidthMarginPx = res.getDimensionPixelSize(R.dimen.autocomplete_popup_width_margin);
        mPopupWidthFraction = res.getFraction(R.fraction.autocomplete_popup_width_fraction, 1, 1);
        mPopupXOffsetPx = res.getDimensionPixelSize(R.dimen.autocomplete_popup_x_offset);
        mPopupEdgeMarginPx = res.getDimensionPixelSize(R.dimen.autocomplete_popup_edge_margin);
        mPopupYOffsetPx = res.getDimensionPixelSize(R.dimen.autocomplete_popup_y_offset);
        mPopupMinYPx = res.getDimensionPixelSize(R.dimen.autocomplete_popup_min_y);
        mPopupContentAlpha = res.getFraction(R.fraction.autocomplete_popup_content_alpha, 1, 1);
        mPopupShadowAlpha = res.getFraction(R.fraction.autocomplete_popup_shadow_alpha, 1, 1);
        // Build the popup-window manager with the pre-read resource dimensions.
        mPopupManager = new AutoCompletePopupManager(context, this, colorSchemeManager,
                mPopupCornerRadiusPx, mPopupElevationPx,
                mPopupItemPadHPx, mPopupItemPadVPx,
                mPopupMinWidthPx, mPopupWidthMarginPx,
                mPopupWidthFraction, mPopupXOffsetPx,
                mPopupEdgeMarginPx, mPopupYOffsetPx,
                mPopupMinYPx, mPopupContentAlpha, mPopupShadowAlpha);
        // Swipe-to-select gesture handler: needs the live input field (it may be swapped by
        // tests) plus callbacks to refresh suggestions and set/clear the suppression guard.
        // The swipe uses its OWN suppress flag (distinct from the tap-to-insert guard) so a
        // tap cannot clear a swipe's suppression and vice-versa.
        mSwipeHandler = new AutoCompleteSwipeHandler(mContext,
                () -> mInputField,
                this::refreshAfterSwipe,
                () -> setSwipeSuppress(true),
                () -> setSwipeSuppress(false));
        attachInputListeners();
    }

    private void readPreferences() {
        int maxCount = mPrefs.getInt(TermuxPreferenceConstants.TERMUX_APP.KEY_SUGGESTIONS_MAX_COUNT,
                TermuxPreferenceConstants.TERMUX_APP.DEFAULT_VALUE_SUGGESTIONS_MAX_COUNT);
        if (maxCount < TermuxPreferenceConstants.TERMUX_APP.SUGGESTIONS_MAX_COUNT_MIN) {
            maxCount = TermuxPreferenceConstants.TERMUX_APP.SUGGESTIONS_MAX_COUNT_MIN;
        }
        if (maxCount > TermuxPreferenceConstants.TERMUX_APP.SUGGESTIONS_MAX_COUNT_MAX) {
            maxCount = TermuxPreferenceConstants.TERMUX_APP.SUGGESTIONS_MAX_COUNT_MAX;
        }
        mDisplayMax = maxCount;
        int minPrefix = mPrefs.getInt("autocomplete_min_prefix", 1);
        if (minPrefix < 1) {
            minPrefix = 1;
        }
        if (minPrefix > 3) {
            minPrefix = 3;
        }
        mMinPrefix = minPrefix;
        mSentenceSuggestionsEnabled = mPrefs.getBoolean(TermuxAppConstants.Preferences.AUTOCOMPLETE_SENTENCES_ENABLED, true);
    }

    @Override @NonNull public ArrayList<String> getSuggestions() { return mCurrentSuggestions; }
    @Override public int getDisplayMax() {
        return mPopupExpanded
                ? mDisplayMax * TermuxAppConstants.Autocomplete.EXPAND_FACTOR
                : mDisplayMax;
    }
    @Override public boolean isPopupExpanded() { return mPopupExpanded; }
    @Override public boolean isSwipeActive() { return mSwipeHandler.isEngaged(); }
    @Override @Nullable public EditText getInputField() { return mInputField; }
    @Override @NonNull public TextView buildSuggestionTextView(@NonNull String suggestion, @NonNull String input) {
        return buildSuggestionTextViewInternal(suggestion, input, findCandidate(suggestion), false);
    }
    @Override @NonNull public TextView buildSuggestionTextView(@NonNull String suggestion,
            @NonNull String input, @Nullable SuggestionEngine.Candidate candidate) {
        return buildSuggestionTextViewInternal(suggestion, input, candidate, true);
    }
    @Override public void rebindSuggestionTextView(@NonNull TextView tv, @NonNull String suggestion, @NonNull String input) {
        rebindSuggestionTextViewInternal(tv, suggestion, input, findCandidate(suggestion), false);
    }
    @Override public void rebindSuggestionTextView(@NonNull TextView tv, @NonNull String suggestion,
            @NonNull String input, @Nullable SuggestionEngine.Candidate candidate) {
        rebindSuggestionTextViewInternal(tv, suggestion, input, candidate, true);
    }
    @Override @Nullable public SuggestionEngine.Candidate getCandidate(int index) {
        if (index < 0 || index >= mCandidates.size()) {
            return null;
        }
        return mCandidates.get(index);
    }
    @Override public int getSuggestionsVersion() { return mSuggestionsVersion; }
    @Override public int getPrefixVersion() { return mPrefixVersion; }
    @Override public void onSuggestionDismissed() {
        mCurrentSuggestions.clear();
        mCandidates.clear();
        mSuggestionsVersion++;
        mPopupExpanded = false;
    }

    @Override public void onSuggestionsPopupSwipedDown() {
        if (!isShowing()) {
            return;
        }
        mPopupSwipeDismissed = true;
        mPopupManager.dismissWithSwipeAnimation();
    }

    /**
     * One-shot swipe-up expansion: double the configured row limit from the resumable
     * scan cursor and re-render the same popup. Repeated up-swipes do nothing until the
     * next text edit collapses the popup back to the user setting.
     */
    @Override public void onSuggestionsPopupSwipedUp() {
        if (!isShowing() || mPopupExpanded || mPopupSwipeDismissed || mDisplayMax == 0) {
            return;
        }
        final EditText inputField = mInputField;
        final Editable text = inputField != null ? inputField.getText() : null;
        if (text == null) {
            return;
        }
        final int expandedMax = mDisplayMax
                * TermuxAppConstants.Autocomplete.EXPAND_FACTOR;
        boolean added = false;
        if (mCandidates.size() < expandedMax && !mScannedAll) {
            ensureSnapshot();
            added = topUpCandidates(text, mTypedLineLen, mTypedTailLen, expandedMax);
        }
        // No hidden or newly found candidates beyond the normal cap: the gesture is a no-op.
        if (mCandidates.size() <= mDisplayMax) {
            return;
        }
        mPopupExpanded = true;
        if (added) {
            rebuildSuggestionStrings();
        } else {
            // Extra candidates survived hidden after a previous expansion collapsed;
            // bump the version so the popup rebuilds with the larger row cap.
            mSuggestionsVersion++;
        }
        mPopupManager.update(mRowTail, inputField);
    }

    /** Reuses the suggestion word-restore swipe for an input-history row; only rightward motion engages. */
    public boolean onHistoryRowSwipe(@NonNull View row, @NonNull MotionEvent event,
            @NonNull String message, @Nullable Runnable onWordsRestored) {
        return mSwipeHandler.onTouch(row, event, message, true, onWordsRestored);
    }

    /** Aborts an in-flight history-row restore. */
    public void cancelHistoryRowSwipe() {
        mSwipeHandler.resetSwipeState();
    }

    /**
     * Release resources. Call from the host's lifecycle teardown.
     */
    public void destroy() {
        mSwipeHandler.resetIfEngaged();
        mSwipeSuppressed = false;
        mSuppressAutoComplete = false;
        mPopupSwipeDismissed = false;
        mPopupExpanded = false;
        if (mComposingCoalesce != null) { mImeHandler.removeCallbacks(mComposingCoalesce);
            mComposingCoalesce = null; }
    }

    /**
     * Mute text handling while restored input is written; drop pending IME work and
     * cached bases.
     */
    public void setRestoringInput(boolean restoring) {
        mRestoringInput = restoring;
        if (restoring && mComposingCoalesce != null) {
            mImeHandler.removeCallbacks(mComposingCoalesce);
            mComposingCoalesce = null;
        }
        mAutoCompletePrevLen = -1;
        mAutoCompleteTextChanged = false;
        mForceRescanOnNextUpdate = true;
        mForceFullRescan = true;
        mLastBuiltHistoryVersion = -1;
        resetScanState();
        dismissAutoCompleteSuggestions();
    }

    /** Set/clear the swipe-gesture auto-complete suppression guard (distinct from the tap guard). */
    void setSwipeSuppress(boolean suppress) {
        mSwipeSuppressed = suppress;
    }

    /** Force a history-version mismatch so the next update takes Path A (full rescan). */
    public void invalidateHistoryVersion() {
        mLastBuiltHistoryVersion = -1;
        mSnapshotVersion = -1;
    }

    /** Re-read the auto-complete settings and discard the current popup state. */
    public void reloadPreferences() {
        readPreferences();
        mMessageHistoryCtrl.setSentenceIndexEnabled(mSentenceSuggestionsEnabled);
        mLastBuiltHistoryVersion = -1;
        mSnapshot = null;
        mSnapshotVersion = -1;
        mForceRescanOnNextUpdate = true;
        mForceFullRescan = true;
        mAutoCompletePrevLen = -1;
        mAutoCompleteTextChanged = false;
        dismiss();
        resetScanState();
    }

    /** Handle a caret move without a text change (tap or arrow key). */
    public void onCaretMoved() {
        if (mInputField == null) {
            return;
        }
        int newCaret = mInputField.getSelectionStart();
        int textLen = mInputField.getText().length();
        mLastCaretPosition = newCaret;
        if (newCaret >= 0) {
            mTypedLineStart = SuggestionEngine.activeLineStart(mInputField.getText(), newCaret);
            mTypedLineLen = newCaret - mTypedLineStart;
            if (mSentenceSuggestionsEnabled) {
                mTypedTailStart = SuggestionEngine.activeSentenceStart(
                        mInputField.getText(), newCaret);
                mTypedTailLen = newCaret - mTypedTailStart;
            } else {
                mTypedTailStart = mTypedLineStart;
                mTypedTailLen = mTypedLineLen;
            }
            mPendingTerminator = -1;
            mTailCandidateStart = -1;
            mBasesValid = true;
        }
        if (newCaret >= 0 && newCaret == textLen && !isShowing()) {
            mForceRescanOnNextUpdate = true;
        }
        updateAutoCompleteSuggestions();
    }

    /** Dismiss and clear the suggestions popup. */
    public void dismiss() {
        mSwipeHandler.resetIfEngaged();
        mSwipeSuppressed = false;
        mPopupSwipeDismissed = false;
        mPopupExpanded = false;
        dismissAutoCompleteSuggestions();
    }

    /**
     * Called after the message history was mutated outside autocomplete: a history
     * row was deleted or the history was cleared. Candidates and visible rows refer
     * to history records by position, so drop both immediately instead of waiting
     * for the next text/caret event — a deleted entry must never stay tappable.
     *
     * <p>Must run on the main thread.
     */
    public void onHistoryChanged() {
        dismiss();

        // dismiss() clears the index only when a popup was actually showing
        // (AutoCompletePopupManager returns early when mHistoryPopup is null).
        resetScanState();

        invalidateHistoryVersion();
    }

    /** Whether either the shell or the history suggestion window is currently showing. */
    public boolean isShowing() {
        return mPopupManager.isShowing();
    }

    private void attachInputListeners() {
        mInputField.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {
                // The pre-edit length and change offsets identify append/delete/replace
                // without copying the input.
                if (mRestoringInput || mSuppressAutoComplete || mSwipeSuppressed) {
                    mAutoCompletePrevLen = -1;
                    mAutoCompleteTextChanged = false;
                } else {
                    mAutoCompletePrevLen = s == null ? 0 : s.length();
                    mAutoCompleteTextChanged = false;
                }
                // after != count means a range edit, not one committed character.
                mComposingChangePending = (after - count) != 0;
            }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                mAutoCompleteChangeStart = start;
                mAutoCompleteChangeBefore = before;
                mAutoCompleteChangeCount = count;
                mAutoCompleteTextChanged = before != 0 || count != 0;
            }
            @Override
            public void afterTextChanged(android.text.Editable s) {
                // The restore's setText() must not trigger a popup.
                if (mRestoringInput) {
                    return;
                }
                // Clear swipe suppression left behind by a missed UP/CANCEL.
                if (mSwipeSuppressed && !mSwipeHandler.isEngaged() && !mSwipeHandler.isPointerDown()) {
                    mSwipeHandler.resetIfEngaged();
                }
                if (handleComposingChange()) {
                    return;
                }
                if (mComposingCoalesce != null) { mImeHandler.removeCallbacks(mComposingCoalesce);
                    mComposingCoalesce = null; }
                updateAutoCompleteSuggestions(); // committed input is synchronous
                if (mInputField != null) {
                    mLastCaretPosition = mInputField.getSelectionStart();
                }
            }

            /** @return true when the edit only updates a pending composing span. */
            private boolean handleComposingChange() {
                final boolean isDeletion = mComposingChangePending
                        && mAutoCompleteChangeBefore > mAutoCompleteChangeCount;
                if (!canCarryComposingSpan(isDeletion)) {
                    return false;
                }
                if (mComposingCoalesce != null) {
                    mImeHandler.removeCallbacks(mComposingCoalesce);
                }
                mComposingCoalesce = () -> {
                    mComposingCoalesce = null;
                    if (mSuppressAutoComplete || mSwipeSuppressed) {
                        return;
                    }
                    updateAutoCompleteSuggestions();
                };
                mImeHandler.post(mComposingCoalesce);
                return true;
            }

            private boolean canCarryComposingSpan(boolean isDeletion) {
                // Only a length-changing edit can carry a composing span.
                return mInputField != null && mComposingChangePending
                        && !isDeletion && hasComposingSpan(mInputField);
            }
        });

        // ACTION_UP catches taps; setOnSelectionChangedListener needs API 29.
        mInputField.setOnTouchListener((v, event) -> {
            if (event.getAction() == MotionEvent.ACTION_UP) {
                v.post(() -> {
                    if (mInputField == null) {
                        return;
                    }
                    int newCaret = mInputField.getSelectionStart();
                    if (newCaret < 0 || newCaret == mLastCaretPosition) {
                        return;
                    }
                    mLastCaretPosition = newCaret;
                    onCaretMoved();
                });
            }
            return false;
        });

        // Arrow keys move the caret without changing the text.
        mInputField.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() == KeyEvent.ACTION_UP
                    && (keyCode == KeyEvent.KEYCODE_DPAD_LEFT
                        || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
                        || keyCode == KeyEvent.KEYCODE_DPAD_UP
                        || keyCode == KeyEvent.KEYCODE_DPAD_DOWN)) {
                onCaretMoved();
            }
            return false;
        });
    }

    /** True when the text carries an IME composing span (checked via public span flags). */
    static boolean hasComposingSpan(@Nullable EditText inputField) {
        if (inputField == null) {
            return false;
        }
        CharSequence cs = inputField.getText();
        if (!(cs instanceof android.text.Spanned)) {
            return false;
        }
        android.text.Spanned sp = (android.text.Spanned) cs;
        Object[] spans = sp.getSpans(0, sp.length(), Object.class);
        for (Object span : spans) {
            if ((sp.getSpanFlags(span) & android.text.Spanned.SPAN_COMPOSING) != 0) {
                return true;
            }
        }
        return false;
    }

    /** A swipe can replace arbitrary text, so force a full rescan. */
    private void refreshAfterSwipe() {
        mForceFullRescan = true;
        updateAutoCompleteSuggestions();
    }

    /**
     * Rebuild (Path A) or filter (Path B) the candidate list for the current text.
     * Path C, repositioning, belongs to the popup manager.
     */
    private void updateAutoCompleteSuggestions() {
        // Safety net: force-clear stuck swipe suppression if the gesture ended
        // without delivering UP/CANCEL (e.g. app backgrounded mid-swipe).
        if (shouldSkipUpdate()) {
            return;
        }

        final EditText inputField = mInputField;
        final int prevLen = mAutoCompletePrevLen;
        final int changeStart = mAutoCompleteChangeStart;
        final int changeBefore = mAutoCompleteChangeBefore;
        final int changeCount = mAutoCompleteChangeCount;
        final boolean textChanged = mAutoCompleteTextChanged;
        mAutoCompleteTextChanged = false;
        // The next committed edit is the signal that re-enables a popup the user
        // swiped away: it shows again even if the candidate set did not grow.
        if (textChanged) {
            mPopupSwipeDismissed = false;
            if (mPopupExpanded) {
                mPopupExpanded = false;
                // Force the popup to rebuild at the normal row cap and shrink even
                // when the surviving candidate strings themselves did not change.
                mSuggestionsVersion++;
            }
        }

        final Editable editable = inputField.getText();
        if (isEmptyEditable(editable)) {
            mAutoCompletePrevLen = 0;
            dismissAutoCompleteSuggestions();
            resetScanState();
            return;
        }
        final CharSequence text = editable;
        final int textLen = text.length();
        mAutoCompletePrevLen = textLen;

        // A deletion can leave the caret inside the composing span; do not dismiss it.
        final boolean deletion = isDeletion(prevLen, changeStart, changeBefore, changeCount,
                textChanged);

        // Suggestions only show at the end of the field, except during a swipe that
        // deliberately holds a selection mid-text.
        final int caret = inputField.getSelectionStart();
        if (!isCaretAtEnd(caret, textLen, deletion, inputField.getSelectionEnd())) {
            if (!shouldKeepPopupAtCaret(editable, caret, textLen, deletion)) {
                dismissAutoCompleteSuggestions();
                resetScanState();
            }
            return;
        }

        final int maxCount = getDisplayMax();
        if (maxCount == 0) {
            dismissAutoCompleteSuggestions();
            resetCandidates();
            return;
        }

        // IME re-compose of the same text.
        if (shouldKeepUnchangedPopup(text, caret, textChanged, prevLen, textLen)) {
            return;
        }
        mForceRescanOnNextUpdate = false;

        // Full entries match after the last newline; sentences match after the last
        // sentence boundary. The single-character append path updates both in O(1).
        // With sentence suggestions off, the line is the only base: sentence state
        // and its incremental updates are skipped entirely.
        final boolean endAppendOne = isEndAppendOne(prevLen, changeStart, changeBefore,
                changeCount, textChanged);
        final int prevLineStart = mTypedLineStart;
        final int prevLineLen = mTypedLineLen;
        final int prevTailStart = mTypedTailStart;
        final int prevTailLen = mTypedTailLen;
        final int[] bases = computeBases(text, caret, textChanged, endAppendOne,
                prevLineStart, prevLineLen, prevTailStart, prevTailLen);
        final int lineStart = bases[0];
        final int lineLen = bases[1];
        final int tailStart = bases[2];
        final int tailLen = bases[3];
        mTypedLineStart = lineStart;
        mTypedLineLen = lineLen;
        mTypedTailStart = tailStart;
        mTypedTailLen = tailLen;
        mBasesValid = true;
        updateRowBases(text, textLen, lineStart, tailStart);
        bumpPrefixVersionIfChanged(textChanged, lineStart, lineLen, prevLineStart, prevLineLen,
                tailStart, tailLen, prevTailStart, prevTailLen);
        final int scanLen = toScanLength(lineLen, tailLen);
        if (scanLen < mMinPrefix) {
            dismissAutoCompleteSuggestions();
            resetCandidates();
            return;
        }

        runCompletion(text, inputField, caret, lineStart, lineLen, tailStart, tailLen,
                prevLineStart, prevLineLen, prevTailStart, prevTailLen, maxCount,
                endAppendOne, deletion);
    }

    private void runCompletion(@NonNull CharSequence text, @NonNull EditText inputField, int caret,
                               int lineStart, int lineLen, int tailStart, int tailLen,
                               int prevLineStart, int prevLineLen, int prevTailStart,
                               int prevTailLen, int maxCount, boolean endAppendOne, boolean deletion) {
        // A new line or sentence boundary invalidates the old candidate set.
        final boolean structural = isStructuralChange(lineStart, prevLineStart, tailStart,
                prevTailStart);
        if (structural) {
            resetCandidates();
            dismissAutoCompleteSuggestions();
        }

        final boolean additive = resolveAdditive(endAppendOne, structural, lineStart,
                prevLineStart, lineLen, prevLineLen, tailStart, tailLen, prevTailStart,
                prevTailLen);

        // Backspace: rebuild from history; filtering the top-N cache cannot expand it.
        if (shouldRebuildOnDeletion(additive, structural, deletion, lineStart, prevLineStart,
                lineLen, prevLineLen, tailStart, tailLen, prevTailStart, prevTailLen)) {
            rebuildAndFinish(text, inputField, lineStart, lineLen, tailStart, tailLen,
                maxCount, false);
        } else if (needsFullRebuild(additive)) {
            rebuildAndFinish(text, inputField, lineStart, lineLen, tailStart, tailLen,
                maxCount, true);
        } else {
            filterAdditiveChange(text, inputField, caret, lineLen, tailLen, maxCount,
                prevLineLen, prevTailLen);
        }
    }

    private static boolean isEmptyEditable(@Nullable Editable editable) {
        return editable == null || editable.length() == 0;
    }

    private void updateRowBases(@NonNull CharSequence text, int textLen, int lineStart,
                                int tailStart) {
        // The popup rebinds up to displayMax rows, so compute both prefixes and their
        // word starts once per update.
        mRowLinePrefix = text.subSequence(lineStart, textLen).toString();
        mRowLineWordStart = AutoCompleteTextRenderer.wordStartOffset(mRowLinePrefix);
        if (mSentenceSuggestionsEnabled) {
            mRowTail = text.subSequence(tailStart, textLen).toString();
            mRowTailWordStart = AutoCompleteTextRenderer.wordStartOffset(mRowTail);
        } else {
            // No sentence suggestions: the row highlight follows the whole line.
            mRowTail = mRowLinePrefix;
            mRowTailWordStart = mRowLineWordStart;
        }
    }

    private static boolean isDeletion(int prevLen, int changeStart, int changeBefore,
                                      int changeCount, boolean textChanged) {
        return textChanged && prevLen >= 0 && changeCount == 0
                && changeBefore > 0 && changeStart + changeBefore == prevLen;
    }

    private static boolean isCaretAtEnd(int caret, int textLen, boolean deletion, int selectionEnd) {
        return caret == textLen || deletion && selectionEnd == textLen;
    }

    private static boolean isEndAppendOne(int prevLen, int changeStart, int changeBefore,
                                          int changeCount, boolean textChanged) {
        return textChanged && prevLen >= 0 && changeBefore == 0
                && changeCount == 1 && changeStart == prevLen;
    }

    private boolean shouldKeepUnchangedPopup(@NonNull CharSequence text, int caret,
                                             boolean textChanged, int prevLen, int textLen) {
        return !textChanged && prevLen == textLen && !mForceRescanOnNextUpdate
                && popupMatchesCurrentState(text, caret);
    }

    private int toScanLength(int lineLen, int tailLen) {
        return mSentenceSuggestionsEnabled ? tailLen : lineLen;
    }

    private boolean isStructuralChange(int lineStart, int prevLineStart, int tailStart,
                                       int prevTailStart) {
        return lineStart != prevLineStart
                || mSentenceSuggestionsEnabled && tailStart != prevTailStart;
    }

    private boolean resolveAdditive(boolean endAppendOne, boolean structural, int lineStart,
                                    int prevLineStart, int lineLen, int prevLineLen,
                                    int tailStart, int tailLen, int prevTailStart,
                                    int prevTailLen) {
        // A swipe changes text arbitrarily, so the filter does not apply.
        final boolean forceFullRescan = mForceFullRescan;
        mForceFullRescan = false;
        return !forceFullRescan && isAdditiveAppend(endAppendOne, structural, lineStart,
                prevLineStart, lineLen, prevLineLen, tailStart, tailLen, prevTailStart,
                prevTailLen);
    }

    private boolean shouldRebuildOnDeletion(boolean additive, boolean structural,
                                            boolean deletion, int lineStart, int prevLineStart,
                                            int lineLen, int prevLineLen, int tailStart,
                                            int tailLen, int prevTailStart, int prevTailLen) {
        if (additive || structural || mCandidates.isEmpty() || !deletion) {
            return false;
        }
        final boolean lineShrank = lineStart == prevLineStart && lineLen < prevLineLen;
        final boolean tailShrank = !mSentenceSuggestionsEnabled
                || tailStart == prevTailStart && tailLen < prevTailLen;
        return lineShrank && tailShrank;
    }

    private boolean needsFullRebuild(boolean additive) {
        return !additive || mMessageHistoryCtrl.getHistoryVersion() != mLastBuiltHistoryVersion;
    }

    private boolean shouldSkipUpdate() {
        // Safety net: force-clear stuck swipe suppression if the gesture ended
        // without delivering UP/CANCEL (e.g. app backgrounded mid-swipe).
        if (mSwipeSuppressed && !mSwipeHandler.isEngaged() && !mSwipeHandler.isPointerDown()) {
            mSwipeHandler.resetIfEngaged();
        }
        return mSuppressAutoComplete || mSwipeSuppressed
                || mInputField == null || mRestoringInput;
    }

    private boolean shouldKeepPopupAtCaret(@NonNull CharSequence text, int caret, int textLen,
                                           boolean deletion) {
        if (isSwipeActive()) {
            return true;
        }
        return !deletion && isShowing() && mInputField != null
                && hasComposingSpan(mInputField) && suggestionsMatchTail(text, caret);
    }

    private boolean popupMatchesCurrentState(@NonNull CharSequence text, int caret) {
        return mMessageHistoryCtrl.getHistoryVersion() == mLastBuiltHistoryVersion
                && isShowing()
                && !mCandidates.isEmpty()
                && suggestionsMatchTail(text, caret);
    }

    private void bumpPrefixVersionIfChanged(boolean textChanged, int lineStart, int lineLen,
                                            int prevLineStart, int prevLineLen, int tailStart,
                                            int tailLen, int prevTailStart, int prevTailLen) {
        if (lineBaseChanged(textChanged, lineStart, lineLen, prevLineStart, prevLineLen,
                tailStart, tailLen, prevTailStart, prevTailLen)) {
            mPrefixVersion++;
        }
    }

    private static boolean lineBaseChanged(boolean textChanged, int lineStart, int lineLen,
                                           int prevLineStart, int prevLineLen, int tailStart,
                                           int tailLen, int prevTailStart, int prevTailLen) {
        return textChanged
                || lineStart != prevLineStart || lineLen != prevLineLen
                || tailStart != prevTailStart || tailLen != prevTailLen;
    }

    private boolean isAdditiveAppend(boolean endAppendOne, boolean structural, int lineStart,
                                     int prevLineStart, int lineLen, int prevLineLen,
                                     int tailStart, int tailLen, int prevTailStart,
                                     int prevTailLen) {
        if (!endAppendOne || structural || mCandidates.isEmpty() || mSnapshot == null) {
            return false;
        }
        final boolean lineGrew = lineStart == prevLineStart && lineLen == prevLineLen + 1;
        final boolean tailGrew = !mSentenceSuggestionsEnabled
                || tailStart == prevTailStart && tailLen == prevTailLen + 1;
        return lineGrew && tailGrew;
    }

    private int[] computeBases(@NonNull CharSequence text, int caret, boolean textChanged,
                               boolean endAppendOne, int prevLineStart, int prevLineLen,
                               int prevTailStart, int prevTailLen) {
        if (!textChanged && mBasesValid) {
            return new int[]{ prevLineStart, prevLineLen, prevTailStart, prevTailLen };
        }
        if (endAppendOne && mBasesValid) {
            return appendOneBases(text, caret, prevLineStart, prevLineLen);
        }
        mPendingTerminator = -1;
        mTailCandidateStart = -1;
        mBoundaryRun = false;
        final int lineStart = SuggestionEngine.activeLineStart(text, caret);
        final int lineLen = caret - lineStart;
        if (!mSentenceSuggestionsEnabled) {
            return new int[]{ lineStart, lineLen, lineStart, lineLen };
        }
        final int tailStart = SuggestionEngine.activeSentenceStart(text, caret);
        return new int[]{ lineStart, lineLen, tailStart, caret - tailStart };
    }

    private int[] appendOneBases(@NonNull CharSequence text, int caret, int prevLineStart,
                                 int prevLineLen) {
        final char c = text.charAt(caret - 1);
        if (c == '\n') {
            mPendingTerminator = -1;
            mTailCandidateStart = -1;
            mBoundaryRun = false;
            return new int[]{ caret, 0, caret, 0 };
        }
        final int lineStart = prevLineStart;
        final int lineLen = prevLineLen + 1;
        if (!mSentenceSuggestionsEnabled) {
            mPendingTerminator = -1;
            mTailCandidateStart = -1;
            mBoundaryRun = false;
            return new int[]{ lineStart, lineLen, lineStart, lineLen };
        }
        return appendOneTailBases(c, caret, lineStart, lineLen);
    }

    private int[] appendOneTailBases(char c, int caret, int lineStart, int lineLen) {
        if (HistorySnapshot.isSentenceEnd(c)) {
            mTailCandidateStart = (mPendingTerminator >= 0)
                    ? mTailCandidateStart : mTypedTailStart;
            mPendingTerminator = caret - 1;
            mBoundaryRun = false;
            return new int[]{ lineStart, lineLen, caret, 0 };
        }
        if (HistorySnapshot.isBoundaryWhitespace(c)) {
            return boundaryWhitespaceBases(caret, lineStart, lineLen);
        }
        if (mPendingTerminator >= 0) {
            final int tailStart = mTailCandidateStart;
            mPendingTerminator = -1;
            mTailCandidateStart = -1;
            mBoundaryRun = false;
            return new int[]{ lineStart, lineLen, tailStart, caret - tailStart };
        }
        mBoundaryRun = false;
        return new int[]{ lineStart, lineLen, mTypedTailStart, mTypedTailLen + 1 };
    }

    private int[] boundaryWhitespaceBases(int caret, int lineStart, int lineLen) {
        if (mPendingTerminator >= 0) {
            mPendingTerminator = -1;
            mBoundaryRun = true;
            return new int[]{ lineStart, lineLen, caret, 0 };
        }
        if (mBoundaryRun) {
            return new int[]{ lineStart, lineLen, caret, 0 };
        }
        return new int[]{ lineStart, lineLen, mTypedTailStart, mTypedTailLen + 1 };
    }

    private void rebuildAndFinish(@NonNull CharSequence text, @NonNull EditText inputField,
                                  int lineStart, int lineLen, int tailStart, int tailLen,
                                  int maxCount, boolean showPopup) {
        rebuildCandidates(text, lineStart, lineLen, tailStart, tailLen, maxCount);
        mLastBuiltHistoryVersion = mMessageHistoryCtrl.getHistoryVersion();
        // Non-edit updates (caret tap, layout, IME re-compose) must not resurrect a
        // popup the user swiped away; only a committed edit clears the flag above.
        if (mPopupSwipeDismissed) {
            return;
        }
        if (mCandidates.isEmpty()) {
            dismissAutoCompleteSuggestions();
            return;
        }
        if (showPopup) {
            showAutoCompletePopup(inputField, mRowTail);
        } else {
            updatePopupContent(mRowTail, inputField);
        }
    }

    private void filterAdditiveChange(@NonNull CharSequence text, @NonNull EditText inputField,
                                      int caret, int lineLen, int tailLen, int maxCount,
                                      int prevLineLen, int prevTailLen) {
        // Path B: filter the additive change. The longer-prefix candidates are a
        // subset of the current ones, so this costs O(maxCount) with no allocations.
        final char newChar = text.charAt(caret - 1);
        final int beforeFilter = mCandidates.size();
        SuggestionEngine.filter(mCandidates, mSnapshot, prevLineLen,
                mSentenceSuggestionsEnabled ? prevTailLen : prevLineLen, newChar);
        final boolean listChanged = mCandidates.size() != beforeFilter;
        mTypedLineLen = lineLen;
        mTypedTailLen = tailLen;

        // Top up from the saved scan position if the filter left free slots.
        final boolean topUpAdded = topUpCandidates(text, lineLen, tailLen, maxCount);

        // A prefix-only update keeps the candidate set, so only bump the list version
        // when it actually changed.
        if (listChanged || topUpAdded) {
            rebuildSuggestionStrings();
        }
        mLastBuiltHistoryVersion = mMessageHistoryCtrl.getHistoryVersion();

        // This path is only reachable for an additive edit, which already cleared
        // mPopupSwipeDismissed at the top of updateAutoCompleteSuggestions().
        if (mCandidates.isEmpty()) {
            dismissAutoCompleteSuggestions();
            return;
        }
        if (!isShowing()) {
            showAutoCompletePopup(inputField, mRowTail);
            return;
        }
        updatePopupContent(mRowTail, inputField);
    }

    private boolean topUpCandidates(@NonNull CharSequence text, int lineLen, int tailLen,
                                    int maxCount) {
        if (mScannedAll || mCandidates.size() >= maxCount) {
            return false;
        }
        final int beforeTopUp = mCandidates.size();
        mSeenSet.clear();
        // Keep every surviving candidate's folded key so a later sentence with the
        // same text is not added twice.
        for (int i = 0; i < mCandidates.size(); i++) {
            mSeenSet.add(SuggestionEngine.foldedKey(mCandidates.get(i).text));
        }
        if (mSentenceSuggestionsEnabled) {
            SuggestionEngine.scan(mSnapshot, text, mTypedLineStart, lineLen,
                    mTypedTailStart, tailLen, maxCount, mScanPos, mCandidates, mSeenSet);
        } else {
            SuggestionEngine.scanFullOnly(mSnapshot, text, mTypedLineStart, lineLen,
                    maxCount, mScanPos, mCandidates, mSeenSet);
        }
        mScannedAll = mScanPos.atEnd;
        return mCandidates.size() != beforeTopUp;
    }

    /** Rebuild the candidate list from scratch for the line prefix and active sentence. */
    private void rebuildCandidates(@NonNull CharSequence text, int lineStart, int lineLen,
            int tailStart, int tailLen, int maxCount) {
        ensureSnapshot();
        mCandidates.clear();
        mCurrentSuggestions.clear();
        mScanPos.reset();
        mScannedAll = false;
        mTypedLineStart = lineStart;
        mTypedLineLen = lineLen;
        mTypedTailStart = tailStart;
        mTypedTailLen = tailLen;
        mSeenSet.clear();
        if (mSentenceSuggestionsEnabled) {
            SuggestionEngine.scan(mSnapshot, text, lineStart, lineLen, tailStart, tailLen,
                    maxCount, mScanPos, mCandidates, mSeenSet);
        } else {
            SuggestionEngine.scanFullOnly(mSnapshot, text, lineStart, lineLen,
                    maxCount, mScanPos, mCandidates, mSeenSet);
        }
        mScannedAll = mScanPos.atEnd;
        rebuildSuggestionStrings();
    }

    /** Keep the history snapshot in sync with the live history version. */
    private void ensureSnapshot() {
        final int version = mMessageHistoryCtrl.getHistoryVersion();
        if (mSnapshot == null || mSnapshotVersion != version) {
            mSnapshot = HistorySnapshot.build(version, mMessageHistoryCtrl.getHistoryEntries(),
                    mMessageHistoryCtrl.getSpansCache(), mMessageHistoryCtrl.getDismissals());
            mSnapshotVersion = version;
        }
    }

    /** Rebuild the string view consumed by the popup manager. */
    private void rebuildSuggestionStrings() {
        mCurrentSuggestions.clear();
        for (int i = 0; i < mCandidates.size(); i++) {
            mCurrentSuggestions.add(mCandidates.get(i).text);
        }
        mSuggestionsVersion++;
    }

    /** Drop candidates and the resumable scan cursor, keeping the current text bases. */
    private void resetCandidates() {
        // Do not clear mPopupSwipeDismissed here: a caret tap or an empty input
        // can reset candidates without being the edit that should reveal the
        // popup again. Only a committed text change clears that flag.
        mCandidates.clear();
        mCurrentSuggestions.clear();
        mScanPos.reset();
        mScannedAll = false;
        mSuggestionsVersion++;
    }

    /** Drop candidates and invalidate the text bases (empty text / caret jump). */
    private void resetScanState() {
        resetCandidates();
        mTypedLineStart = 0;
        mTypedLineLen = 0;
        mTypedTailStart = 0;
        mTypedTailLen = 0;
        mPendingTerminator = -1;
        mTailCandidateStart = -1;
        mBoundaryRun = false;
        mBasesValid = false;
    }

    /**
     * True when every shown candidate still has the active sentence as a strict
     * case-insensitive prefix of its matched window. Used by the early-skip and
     * composition guards so a stale popup is never kept.
     */
    private boolean suggestionsMatchTail(@NonNull CharSequence text, int caret) {
        if (mCandidates.isEmpty() || mSnapshot == null) {
            return false;
        }
        // deleteSuggestion() can rebuild the snapshot for a newer history while
        // mCandidates still carries entryIndex values from the previous one.
        if (mSnapshotVersion != mLastBuiltHistoryVersion
                || mSnapshotVersion != mMessageHistoryCtrl.getHistoryVersion()) {
            return false;
        }
        return mSentenceSuggestionsEnabled
                ? suggestionsMatchSentence(text, caret)
                : suggestionsMatchLine(text, caret);
    }

    private boolean suggestionsMatchLine(@NonNull CharSequence text, int caret) {
        // Only full entries are shown, so the line prefix is the whole base.
        final boolean cached = caret == text.length() && mBasesValid;
        final int start = cached
                ? mTypedLineStart : SuggestionEngine.activeLineStart(text, caret);
        final int len = caret - start;
        if (len < 1) {
            return false;
        }
        final char[] folded = SuggestionEngine.fold(text, start, len);
        for (int i = 0; i < mCandidates.size(); i++) {
            final SuggestionEngine.Candidate c = mCandidates.get(i);
            if (c.kind != SuggestionEngine.Kind.FULL
                    || !SuggestionEngine.matchesFull(
                            mSnapshot, c.entryIndex, folded, len)) {
                return false;
            }
        }
        return true;
    }

    private boolean suggestionsMatchSentence(@NonNull CharSequence text, int caret) {
        // At the end of unchanged text the incrementally maintained bases are exact;
        // otherwise (caret inside the text) recompute from the text.
        final boolean useCachedBases = caret == text.length() && mBasesValid;
        final int lineStart = useCachedBases
                ? mTypedLineStart : SuggestionEngine.activeLineStart(text, caret);
        final int lineLen = caret - lineStart;
        final int tailStart = useCachedBases
                ? mTypedTailStart : SuggestionEngine.activeSentenceStart(text, caret);
        final int tailLen = caret - tailStart;
        if (tailLen < 1) {
            return false;
        }
        final char[] foldedLine = SuggestionEngine.fold(text, lineStart, lineLen);
        // The active sentence is a suffix of the active line: reuse the fold.
        final int tailOffset = tailStart - lineStart;
        final boolean reuseLineFold = tailOffset >= 0 && tailOffset + tailLen <= lineLen;
        final char[] foldedTail = reuseLineFold
                ? foldedLine : SuggestionEngine.fold(text, tailStart, tailLen);
        final int foldedTailStart = reuseLineFold ? tailOffset : 0;
        for (int i = 0; i < mCandidates.size(); i++) {
            if (!candidateMatchesSentence(mCandidates.get(i), foldedLine, lineLen,
                    foldedTail, foldedTailStart, tailLen)) {
                return false;
            }
        }
        return true;
    }

    private boolean candidateMatchesSentence(@NonNull SuggestionEngine.Candidate c,
                                             char[] foldedLine, int lineLen,
                                             char[] foldedTail, int foldedTailStart,
                                             int tailLen) {
        if (c.kind == SuggestionEngine.Kind.FULL) {
            return SuggestionEngine.matchesFull(mSnapshot, c.entryIndex, foldedLine, lineLen);
        }
        return c.windowEnd - c.windowStart > tailLen
                && SuggestionEngine.foldedMatches(mSnapshot.fold(c.entryIndex),
                        c.windowStart, foldedTail, foldedTailStart, tailLen);
    }

    private void updatePopupContent(@NonNull String newText, @NonNull EditText inputField) {
        mPopupManager.update(newText, inputField);
    }

    /**
     * Create a suggestion row and wire its tap, right-swipe word restore and
     * left-swipe delete handlers.
     */
    private TextView buildSuggestionTextViewInternal(@NonNull String suggestion, @NonNull String input,
            @Nullable SuggestionEngine.Candidate candidate, boolean useCachedPrefix) {
        TextView tv = new TextView(mContext);
        styleSuggestionTextView(tv);
        tv.setClickable(true);
        // Rows are rebound, so the captured suggestion can be stale; read the tag instead.
        tv.setOnClickListener(v -> {
            Object tag = v.getTag();
            if (!(tag instanceof String)) {
                return;
            }
            mSuppressAutoComplete = true;
            try {
                if (mInputField != null) {
                    insertCandidate((String) tag);
                }
            } finally {
                mSuppressAutoComplete = false;
            }
            invalidateHistoryVersion();
            dismissAutoCompleteSuggestions();
        });

        final SuggestionSwipeState swipeState = new SuggestionSwipeState();
        tv.setOnTouchListener((v, event) -> handleSuggestionRowTouch(swipeState, v, event));
        rebindSuggestionTextViewInternal(tv, suggestion, input, candidate, useCachedPrefix);
        return tv;
    }

    /**
     * Per-row gesture state. A right swipe restores words; a left swipe deletes the suggestion
     * with the same underlay, icon, threshold, haptics and timings as a left swipe on an
     * input-history row.
     */
    static final class SuggestionSwipeState {
        final float[] down = new float[2];
        boolean deleteEngaged;
        boolean deleteRejected;
        boolean deleteArmed;
        /** Tag captured on DOWN. A rebuild can reuse the row for different text between events,
         * so a swipe must never delete the new text. */
        String gestureTag;

        SuggestionSwipeState() {
        }
    }

    private boolean handleSuggestionRowTouch(@NonNull SuggestionSwipeState state,
                                             @NonNull View v,
                                             @NonNull MotionEvent event) {
        final String current = suggestionTagOf(v);
        final SuggestionEngine.Candidate candidate =
                current != null ? findCandidate(current) : null;
        if (candidate == null) {
            // A stale row (already rebuilt) keeps the old word-swipe-only behaviour.
            return mSwipeHandler.onTouch(v, event, current, false, null,
                    AutoCompleteSwipeHandler.BASE_SENTENCE);
        }

        final int action = event.getActionMasked();
        final boolean gestureEnd = action == MotionEvent.ACTION_UP
                || action == MotionEvent.ACTION_CANCEL;
        final SuggestionRowHolder holder = rowHolderOf(v);

        if (isStaleGestureRow(state, action, current)) {
            releaseStaleGestureRow(state, v, holder);
            return false;
        }

        if (action == MotionEvent.ACTION_DOWN) {
            beginSuggestionGesture(state, v, event, current, holder);
        }

        if (tryRestoreSuggestionWord(state, v, event, current, candidate, gestureEnd, holder)) {
            return true;
        }
        return dispatchSuggestionGesture(state, v, event, current, candidate, holder);
    }

    @Nullable
    private static String suggestionTagOf(@NonNull View v) {
        final Object tag = v.getTag();
        return tag instanceof String ? (String) tag : null;
    }

    @Nullable
    private static SuggestionRowHolder rowHolderOf(@NonNull View v) {
        return v.getParent() instanceof SuggestionRowHolder
                ? (SuggestionRowHolder) v.getParent() : null;
    }

    private static boolean isStaleGestureRow(@NonNull SuggestionSwipeState state, int action,
                                             @NonNull String current) {
        return action != MotionEvent.ACTION_DOWN && state.gestureTag != null
                && !state.gestureTag.equals(current);
    }

    /** The row was rebound during the gesture. Restore the visuals and let the new row handle
     * its own tap; do not act on the new text. */
    private void releaseStaleGestureRow(@NonNull SuggestionSwipeState state, @NonNull View v,
                                        @Nullable SuggestionRowHolder holder) {
        state.gestureTag = null;
        if (state.deleteEngaged) {
            v.animate().cancel();
            v.setTranslationX(0f);
        }
        restoreIdleRow(v, holder);
    }

    private void beginSuggestionGesture(@NonNull SuggestionSwipeState state, @NonNull View v,
                                        @NonNull MotionEvent event, @NonNull String current,
                                        @Nullable SuggestionRowHolder holder) {
        v.animate().cancel();
        v.setTranslationX(0f);
        v.setPressed(true);
        // Opaque, so the red underlay is hidden behind the row until it moves.
        v.setBackgroundColor(mSuggestionHighlightBg);
        state.down[0] = event.getRawX();
        state.down[1] = event.getRawY();
        state.deleteEngaged = false;
        state.deleteRejected = false;
        state.deleteArmed = false;
        state.gestureTag = current;
        if (holder != null) {
            holder.hideDeleteUnderlay();
        }
    }

    /**
     * Rightward word restore. rightOnly leaves leftward motion to the delete gesture that runs
     * after it; a rejected vertical drag gives the word handler one last look on release.
     */
    private boolean tryRestoreSuggestionWord(@NonNull SuggestionSwipeState state, @NonNull View v,
                                             @NonNull MotionEvent event, @NonNull String current,
                                             @NonNull SuggestionEngine.Candidate candidate,
                                             boolean gestureEnd,
                                             @Nullable SuggestionRowHolder holder) {
        if (state.deleteEngaged || state.deleteRejected && !gestureEnd) {
            return false;
        }
        final int baseMode = candidate.kind == SuggestionEngine.Kind.FULL
                ? AutoCompleteSwipeHandler.BASE_FULL
                : AutoCompleteSwipeHandler.BASE_SENTENCE;
        if (!mSwipeHandler.onTouch(v, event, current, true, null, baseMode)) {
            return false;
        }
        if (gestureEnd) {
            restoreIdleRow(v, holder);
        }
        return true;
    }

    private boolean dispatchSuggestionGesture(@NonNull SuggestionSwipeState state,
                                              @NonNull View v, @NonNull MotionEvent event,
                                              @NonNull String current,
                                              @NonNull SuggestionEngine.Candidate candidate,
                                              @Nullable SuggestionRowHolder holder) {
        final int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_MOVE) {
            return handleSuggestionMove(state, v, event, holder);
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            return handleSuggestionRelease(state, v, action, current, candidate, holder);
        }
        return false;
    }

    private boolean handleSuggestionMove(@NonNull SuggestionSwipeState state, @NonNull View v,
                                         @NonNull MotionEvent event,
                                         @Nullable SuggestionRowHolder holder) {
        if (state.deleteRejected) {
            return false;
        }
        final float dx = event.getRawX() - state.down[0];
        final float dy = event.getRawY() - state.down[1];
        if (!state.deleteEngaged && !beginDeleteSwipe(state, v, dx, dy, holder)) {
            return false;
        }
        final float translation = Math.max(-v.getWidth(), Math.min(0f, dx));
        v.setTranslationX(translation);
        updateDeleteArm(state, v, translation);
        return true;
    }

    private boolean beginDeleteSwipe(@NonNull SuggestionSwipeState state, @NonNull View v,
                                     float dx, float dy,
                                     @Nullable SuggestionRowHolder holder) {
        if (Math.abs(dy) > mSuggestionTouchSlop && Math.abs(dy) >= Math.abs(dx)) {
            // Vertical drag: let the popup's ScrollView scroll.
            state.deleteRejected = true;
            v.cancelLongPress();
            return false;
        }
        if (dx >= -mSuggestionTouchSlop || Math.abs(dx) <= Math.abs(dy)) {
            return false;
        }
        state.deleteEngaged = true;
        v.cancelLongPress();
        // The word handler only saw the down; nothing to undo.
        mSwipeHandler.resetSwipeState();
        v.setPressed(true);
        v.setBackgroundColor(mSuggestionHighlightBg);
        if (holder != null) {
            holder.showDeleteUnderlay();
        }
        if (v.getParent() != null) {
            v.getParent().requestDisallowInterceptTouchEvent(true);
        }
        return true;
    }

    private void updateDeleteArm(@NonNull SuggestionSwipeState state, @NonNull View v,
                                 float translation) {
        final boolean nowArmed =
                -translation >= SwipeDeleteMath.threshold(mSwipeDeleteFloorPx, v.getWidth());
        if (nowArmed == state.deleteArmed) {
            return;
        }
        state.deleteArmed = nowArmed;
        if (nowArmed) {
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        }
    }

    private boolean handleSuggestionRelease(@NonNull SuggestionSwipeState state, @NonNull View v,
                                            int action, @NonNull String current,
                                            @NonNull SuggestionEngine.Candidate candidate,
                                            @Nullable SuggestionRowHolder holder) {
        if (v.getParent() != null) {
            v.getParent().requestDisallowInterceptTouchEvent(false);
        }
        if (!state.deleteEngaged) {
            // Plain tap or vertical scroll: restore the idle look and let the row's
            // OnClickListener run.
            restoreIdleRow(v, holder);
            return false;
        }
        v.setPressed(false);
        // Opaque normal row while it slides, so the red is revealed only to the right of the
        // row (matching the history-row animation).
        v.setBackgroundColor(mSuggestionNormalBg);
        if (shouldRemoveRow(state, v, action, current) && deleteSuggestion(candidate)) {
            removeDeletedRow(v, holder);
            return true;
        }
        // Not far enough (or the source row was already gone): slide back, then return to the
        // transparent idle background.
        slideRowBack(v, holder);
        return true;
    }

    private boolean shouldRemoveRow(@NonNull SuggestionSwipeState state, @NonNull View v,
                                    int action, @NonNull String current) {
        return action == MotionEvent.ACTION_UP && state.gestureTag != null
                && state.gestureTag.equals(current)
                && -v.getTranslationX()
                >= SwipeDeleteMath.threshold(mSwipeDeleteFloorPx, v.getWidth());
    }

    private void removeDeletedRow(@NonNull View v, @Nullable SuggestionRowHolder holder) {
        // Keep the finishing row out of the next rebuild; otherwise it could be rebound to
        // another candidate before its slide-out ends.
        if (holder != null) {
            holder.markDeleting();
        }
        v.setOnTouchListener(null);
        v.setOnClickListener(null);
        v.setClickable(false);
        final View rowToRemove = holder != null ? holder : v;
        v.animate().translationX(-v.getWidth())
                .setDuration(TermuxAppConstants.SwipeDelete.ANIM_MS)
                .withEndAction(() -> finishSuggestionDelete(rowToRemove))
                .start();
    }

    private void slideRowBack(@NonNull View v, @Nullable SuggestionRowHolder holder) {
        v.animate().translationX(0f)
                .setDuration(TermuxAppConstants.SwipeDelete.RESTORE_ANIM_MS)
                .withEndAction(() -> {
                    v.setBackgroundColor(Color.TRANSPARENT);
                    if (holder != null) {
                        holder.hideDeleteUnderlay();
                    }
                })
                .start();
    }

    private static void restoreIdleRow(@NonNull View v, @Nullable SuggestionRowHolder holder) {
        v.setPressed(false);
        v.setBackgroundColor(Color.TRANSPARENT);
        if (holder != null) {
            holder.hideDeleteUnderlay();
        }
    }

    /** Drop the finished delete row and refresh the popup from the shrunken index. */
    private void finishSuggestionDelete(@NonNull View rowToRemove) {
        if (rowToRemove.getParent() instanceof ViewGroup) {
            ((ViewGroup) rowToRemove.getParent()).removeView(rowToRemove);
        }
        if (mCandidates.isEmpty()) {
            dismissAutoCompleteSuggestions();
            return;
        }
        final EditText inputField = mInputField;
        if (inputField != null && mPopupManager.isShowing()) {
            // The suggestion version was bumped by deleteSuggestion(), so this
            // rebuilds the remaining rows and shrinks the popup height.
            mPopupManager.update(inputField.getText().toString(), inputField);
        }
    }

    /**
     * Remove one suggestion from the in-memory index and hide every matching window
     * in the current history snapshot.
     *
     * <p>The message history is read-only for autocomplete: a full-entry row and a
     * sentence row are both just index entries, so neither the history entry nor its
     * sentence is edited. The dismissal is persisted by record id, so the suggestion
     * stays hidden across index rebuilds, directory switches and restarts. Deleting
     * by text hides duplicate windows in other records too; only the current
     * snapshot is touched, so the same text in another directory is independent.
     *
     * <p>Package-private so the swipe gesture and tests exercise the same path.
     *
     * @return whether the candidate was still in the index.
     */
    boolean deleteSuggestion(@NonNull SuggestionEngine.Candidate candidate) {
        if (!mCandidates.remove(candidate)) {
            return false;
        }
        // Rebuild the snapshot if the history changed since the gesture began; the
        // dismissal anchors on the candidate's stable record id, not on its position.
        ensureSnapshot();
        if (mSnapshot != null) {
            mMessageHistoryCtrl.dismissSuggestion(
                    candidate, mSnapshot, mSentenceSuggestionsEnabled);
        }
        // The snapshot's BitSets are live, so a later scan over the same history sees
        // the new flags without a rebuild. Keep it: consecutive swipes can still map
        // their candidate record ids.
        rebuildSuggestionStrings();
        return true;
    }

    /** One-time static styling of a suggestion row (colours re-applied on rebind). */
    private void styleSuggestionTextView(@NonNull TextView tv) {
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tv.setPadding(mPopupItemPadHPx, mPopupItemPadVPx, mPopupItemPadHPx, mPopupItemPadVPx);
        tv.setMaxLines(2);
        // The renderer fades the cut edges itself; a platform ellipsis would be a second,
        // different truncation style.
        TextFade.applyFadeContract(tv);
        tv.setClickable(true);
    }

    /** Rebind a row's text, alpha spans, description and colours. */
    private void rebindSuggestionTextViewInternal(@NonNull TextView tv,
            @NonNull String suggestion, @NonNull String input,
            @Nullable SuggestionEngine.Candidate candidate, boolean useCachedPrefix) {
        tv.setTextColor(mColorSchemeManager.getHistoryTextColor());
        final int availWidth = computeAvailableWidth();

        // TextView's ellipsis is unreliable for maxLines > 1 on API 21-28, so rows
        // cut the text themselves and fade the cut edges instead of appending "...".
        // The hot path uses the cached bases; the 3-arg overload falls back to live text.
        final boolean fullRow = candidate != null && candidate.kind == SuggestionEngine.Kind.FULL;
        final String typed = resolveTypedPrefix(input, candidate, useCachedPrefix, fullRow);
        final int wordStart = resolveWordStart(typed, useCachedPrefix, fullRow);
        SpannableString ss = AutoCompleteTextRenderer.buildSuggestionSpannable(
                suggestion, typed, wordStart, availWidth, tv.getPaint());
        // Skip setText when the row's characters and alpha spans are unchanged.
        if (!AutoCompleteTextRenderer.sameRendering(tv.getText(), ss)) {
            tv.setText(ss, TextView.BufferType.SPANNABLE);
        }
        // Avoid rebuilding the description when the row's suggestion did not change.
        if (!suggestion.equals(tv.getTag())) {
            tv.setContentDescription("History: " + suggestion);
        }
        tv.setTag(suggestion);
    }

    /** Constant across the row rebinds of one rebuild, so cache the text width. */
    private int computeAvailableWidth() {
        final int fieldWidth = mInputField != null ? mInputField.getWidth() : 0;
        if (fieldWidth == mCachedFieldWidth && mCachedAvailWidth >= 0) {
            return mCachedAvailWidth;
        }
        final int popupWidth = mPopupManager.computePopupWidth(mInputField);
        final int availWidth = Math.max(0, popupWidth - 2 * mPopupItemPadHPx);
        mCachedFieldWidth = fieldWidth;
        mCachedAvailWidth = availWidth;
        return availWidth;
    }

    private String resolveTypedPrefix(String input, SuggestionEngine.Candidate candidate,
            boolean useCachedPrefix, boolean fullRow) {
        if (useCachedPrefix) {
            return fullRow ? mRowLinePrefix : mRowTail;
        }
        final CharSequence text = mInputField != null ? mInputField.getText() : null;
        return text != null
                ? typedPrefixFor(candidate, text, mTypedLineStart, mTypedTailStart)
                : input;
    }

    private int resolveWordStart(String typed, boolean useCachedPrefix, boolean fullRow) {
        if (!useCachedPrefix) {
            return AutoCompleteTextRenderer.wordStartOffset(typed);
        }
        return fullRow ? mRowLineWordStart : mRowTailWordStart;
    }

    /** The candidate metadata for a suggestion string, or null when it is stale. */
    @Nullable
    private SuggestionEngine.Candidate findCandidate(@NonNull String suggestion) {
        for (int i = 0; i < mCandidates.size(); i++) {
            final SuggestionEngine.Candidate c = mCandidates.get(i);
            if (suggestion.equals(c.text)) {
                return c;
            }
        }
        return null;
    }

    /** The typed prefix a candidate matches, used by the non-cached render path. */
    @NonNull
    private String typedPrefixFor(@Nullable SuggestionEngine.Candidate candidate,
            @NonNull CharSequence text, int lineStart, int tailStart) {
        final int start = (candidate != null && candidate.kind == SuggestionEngine.Kind.FULL)
                ? lineStart : tailStart;
        return text.subSequence(start, text.length()).toString();
    }

    /**
     * Replace the typed base with the chosen candidate. Full entries replace the line
     * prefix; sentences replace only the active sentence.
     */
    private void insertCandidate(@NonNull String candidate) {
        if (mInputField == null) {
            return;
        }
        Editable editable = mInputField.getText();
        if (editable == null) {
            return;
        }
        final SuggestionEngine.Candidate c = findCandidate(candidate);
        if (c == null) {
            // The row outlived the index entry it was built from (the history
            // changed under it). Never insert text the history no longer backs.
            dismissAutoCompleteSuggestions();
            return;
        }
        int caret = mInputField.getSelectionStart();
        if (caret < 0 || caret > editable.length()) {
            caret = editable.length();
        }
        final boolean lineBase = c.kind == SuggestionEngine.Kind.FULL;
        final int replaceStart = lineBase
                ? SuggestionEngine.activeLineStart(editable, caret)
                : SuggestionEngine.activeSentenceStart(editable, caret);
        final String newText = editable.subSequence(0, replaceStart).toString()
                + candidate
                + editable.subSequence(caret, editable.length());
        mInputField.setText(newText);
        mInputField.setSelection(replaceStart + candidate.length());
        resetScanState();
    }

    private void showAutoCompletePopup(@NonNull EditText inputField, @NonNull String input) {
        mPopupManager.show(inputField, input);
    }

    private void dismissAutoCompleteSuggestions() {
        mPopupManager.dismiss();
    }
}
