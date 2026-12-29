package com.termux.app.terminal.ui;

import com.termux.app.TermuxAppConstants;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.ContextMenu;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.terminal.io.autocomplete.HistoryPopupAutoScroller;
import com.termux.app.terminal.io.autocomplete.MessageHistoryController;
import com.termux.app.TermuxActivityUtils;
import com.termux.shared.termux.extrakeys.ColorSchemeUtils;
import com.termux.shared.termux.extrakeys.FontUtils;
import com.termux.shared.view.ViewUtils;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;
import com.termux.app.terminal.shared.SwipeDeleteMath;
import com.termux.app.terminal.shared.FadeTextView;
public final class TermuxActivityPopupController {

    public interface Host {
        @Nullable TerminalSession getCurrentSession();
        @NonNull String getCurrentCwdForHistory();
        void reloadActivityStyling(); // recreate = true
        void recreateActivity(); // reloadActivityStyling(false)
        void finishActivity();
        TerminalView getTerminalView();

        // History / directory sync
        /** Overload taking an already-resolved CWD, so the caller can avoid a
         *  second /proc readlink when it already resolved one. */
        void onHistoryDirectoryChanged(@Nullable String resolvedCwd);

        void onHistoryMessagePicked(@NonNull String message);

        /** Inserts a picked message at the caret instead of replacing the field. */
        void onHistoryMessagePickedAtCursor(@NonNull String message);

        boolean onHistoryRowWordSwipe(@NonNull View row, @NonNull MotionEvent event,
                @NonNull String message, @NonNull Runnable onWordsRestored);

        void cancelHistoryRowWordSwipe();

        /** The message history was mutated (row deleted or history cleared). */
        void onMessageHistoryChanged();

        void onInputHistoryAction(boolean saveToHistory, boolean clearInput);

        // Keep-screen-on preference bridge
        boolean isKeepScreenOn();
        void setKeepScreenOn(boolean keepOn);

        // Context-menu terminal-view-client actions
        void showUrlSelection();
        void shareSessionTranscript();
        void shareSelectedText();
        void onResetTerminalSession(@NonNull TerminalSession session);
        void showKillSessionDialog(@NonNull TerminalSession session);
        void toggleKeepScreenOn();
        void reportIssueFromTranscript();
        void startHelpActivity();
        void startSettingsActivity();
        void startFontImport();
    }

    @NonNull private final Context mContext;
    @NonNull private final HistoryRowBuilder mRowBuilder;
    @NonNull private final ContextMenuHandler mContextMenuHandler;
    @NonNull private final Host mHost;

    // History popup state
    private final java.util.ArrayList<View> mHistoryItemViews = new java.util.ArrayList<>();
    /** Bounded live view of the newest {@link TermuxAppConstants.History#MESSAGE_POPUP_LIMIT} entries. */
    @Nullable private java.util.List<String> mHistoryEntries = null;
    @Nullable private LinearLayout mHistoryActionRow = null;
    @Nullable private TextView mHistorySaveActionView = null;
    @Nullable private TextView mHistoryAndActionView = null;
    @Nullable private TextView mHistoryClearActionView = null;
    /** Reused per-highlight / per-frame location buffer (avoids int[2] churn). */
    private final int[] mTmpLoc = new int[2];
    private final HistoryPopupAutoScroller mHistoryAutoScroller =
            new HistoryPopupAutoScroller(this::isHistoryPopupShowing);
    private int mHistoryHighlightIndex = -1;
    /** The currently highlighted row view (null when none), so a highlight change
     *  repaints only the two affected rows instead of the whole list (P1). */
    @Nullable private View mActiveHighlightView = null;
    /** Precomputed outline radius (dpToPx once) reused by the rounded-corner
     *  ViewOutlineProvider (P2 — getOutline runs on every resize). */
    private final int mOutlineRadiusPx;
    /** Precomputed drag-to-delete floor; the 30% row-width part is evaluated per row. */
    private final int mSwipeDeleteFloorPx;
    // Dependencies injected by the host activity (mirrors TermuxActivity fields).
    @Nullable private MessageHistoryController mMessageHistoryCtrl = null;
    private final TermuxColorSchemeManager mColorSchemeManager;

    // Live popup state (mirrors TermuxActivity fields).
    private PopupWindow mHistoryPopup = null;
    private ScrollView mHistoryScroll = null;
    /** Last finger Y (screen) while the popup is open, for continuous edge auto-scroll. */
    /** Timestamp of the last auto-scroll tick, for frame-rate-independent velocity. */
    @Nullable private View mHistoryAnchor = null;
    private boolean mHistoryInteractive = false;
    private int mHistoryPopupWidthPx = 0;
    private int mHistoryPopupMaxHeightPx = 0;
    private int mHistoryPopupGapPx = 0;
    /** Invalidates delayed rebuild callbacks from an older popup. */
    private int mHistoryPopupGeneration = 0;

    // Context menu item ids (mirrors TermuxActivity definitions).

    // Synthetic action rows use negative tags; history rows store their index.
    private static final int MESSAGE_HISTORY_SAVE_AND_CLEAR_TAG = -2;
    private static final int MESSAGE_HISTORY_CLEAR_ALL_TAG = -3;
    private static final int MESSAGE_HISTORY_SAVE_TAG = -4;
    private static final int MESSAGE_HISTORY_CLEAR_ONLY_TAG = -5;



    public TermuxActivityPopupController(@NonNull Context context, @NonNull Host host,
                                          @NonNull TermuxColorSchemeManager colorSchemeManager) {
        mContext = context;
        mHost = host;
        mColorSchemeManager = colorSchemeManager;
        mOutlineRadiusPx = mContext.getResources().getDimensionPixelSize(R.dimen.history_popup_corner_radius);
        mRowBuilder = new HistoryRowBuilder(this);
        mContextMenuHandler = new ContextMenuHandler(this);
        mSwipeDeleteFloorPx = mContext.getResources().getDimensionPixelSize(R.dimen.swipe_delete_threshold);
    }

    public void setMessageHistoryController(@Nullable MessageHistoryController controller) {
        mMessageHistoryCtrl = controller;
    }

    @NonNull
    private String getInputFieldText() {
        EditText inputField = ((Activity) mContext).findViewById(R.id.terminal_toolbar_text_input);
        return inputField != null && inputField.getText() != null
                ? inputField.getText().toString() : "";
    }

    public void showMessageHistoryPopup(@NonNull View anchor) {
        showMessageHistoryPopup(anchor, false);
    }

    /**
     * Shows the history popup; {@code interactive} makes rows touchable so a tap picks one,
     * otherwise the caller keeps the gesture and resolves the release from raw coordinates.
     */
    public void showMessageHistoryPopup(@NonNull View anchor, boolean interactive) {
        dismissMessageHistoryPopup();
        mHistoryPopupGeneration++;
        mHistoryItemViews.clear();
        mHistoryHighlightIndex = -1;

        // Sync per-directory history if the current directory changed since
        // the last swap (e.g. after `cd` or a tab switch where the client
        // callback was missed). Without this, the popup would show the
        // previous directory's history until the user sends a message.
        syncHistoryDirectory();
        mHistoryEntries = mMessageHistoryCtrl == null ? null
                : mMessageHistoryCtrl.getHistoryList(
                        TermuxAppConstants.History.MESSAGE_POPUP_LIMIT);

        // Empty state detection: no history and no typed text.
        boolean historyAvailable = hasHistoryEntries();
        final String inputText = getInputFieldText();
        LinearLayout content = new LinearLayout(mContext);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setBackgroundColor(Color.TRANSPARENT);

        int padH = mContext.getResources().getDimensionPixelSize(
                R.dimen.history_popup_row_padding_horizontal);
        int padV = mContext.getResources().getDimensionPixelSize(
                R.dimen.history_popup_row_padding_vertical);

        // Empty state: no history and no typed text → render the hint inside the same
        // scheme-styled popup. Previously this was a system Toast, which is drawn by
        // SystemUI's own theme: it ignores the app's color scheme entirely and came
        // out white-on-white in light mode on some ROMs.
        if (!historyAvailable && TextUtils.isEmpty(inputText)) {
            mRowBuilder.addEmptyHistoryRow(content, padH, padV);
        }

        mRowBuilder.addHistoryRows(content, interactive, padH, padV);
        mRowBuilder.addInputActionRowIfNeeded(content, inputText, padH, padV);

        if (interactive) {
            bindInteractiveHistoryRows();
        }

        int popupWidth = resolveHistoryPopupWidth();

        // Wrap in a ScrollView: the popup is a bounded box (never edge-to-edge) and a taller
        // history scrolls inside it. Kept for edge auto-scroll while the finger drags near
        // the top/bottom of the box.
        android.widget.ScrollView scroll = createHistoryScroll(content, interactive);
        mHistoryScroll = scroll;
        mHistoryAutoScroller.attach(scroll);

        showHistoryPopup(scroll, content, interactive, anchor, popupWidth);
    }

    private void syncHistoryDirectory() {
        if (mMessageHistoryCtrl == null || !mMessageHistoryCtrl.isPerDirectoryEnabled()) {
            return;
        }
        // P2: resolve the CWD once and pass it straight through, so the host
        // does not pay a SECOND /proc readlink inside onHistoryDirectoryChanged().
        String cwd = mHost.getCurrentCwdForHistory();
        if (!cwd.equals(mMessageHistoryCtrl.getHistoryCurrentDirectory())) {
            mHost.onHistoryDirectoryChanged(cwd);
        }
    }

    private boolean hasHistoryEntries() {
        if (mHistoryEntries != null) {
            return !mHistoryEntries.isEmpty();
        }
        return mMessageHistoryCtrl != null && !mMessageHistoryCtrl.getHistoryList().isEmpty();
    }

    private void bindInteractiveHistoryRows() {
        for (View row : mHistoryItemViews) {
            bindInteractiveHistoryRowByTag(row);
        }
    }

    private void bindInteractiveHistoryRowByTag(@NonNull View row) {
        if (row == mHistoryActionRow) {
            bindInteractiveInputHistoryActionRow();
            return;
        }
        if (row.getTag() instanceof Integer && (Integer) row.getTag() >= 0) {
            bindIndexedMessageRow(row, (Integer) row.getTag());
            return;
        }
        bindInteractiveHistoryRow(row);
    }

    private void bindIndexedMessageRow(@NonNull View row, int index) {
        final java.util.List<String> history = mHistoryEntries;
        if (history != null && index >= 0 && index < history.size()) {
            bindInteractiveMessageRow(row, history.get(index));
        }
    }

    private int resolveHistoryPopupWidth() {
        return Math.min(
                mContext.getResources().getDisplayMetrics().widthPixels
                        - mContext.getResources().getDimensionPixelSize(
                                R.dimen.history_popup_horizontal_inset),
                mContext.getResources().getDimensionPixelSize(
                        R.dimen.history_popup_max_width));
    }

    @NonNull
    private android.widget.ScrollView createHistoryScroll(@NonNull LinearLayout content,
                                                          boolean interactive) {
        android.widget.ScrollView scroll = new android.widget.ScrollView(mContext);
        scroll.setVerticalScrollBarEnabled(interactive);
        scroll.addView(content, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        // Clip children to the popup's rounded corners so highlights and
        // separators near the edges don't spill outside the rounded shape.
        // Guard against 0 dims during WRAP_CONTENT resize: if w or h is 0
        // the outline is left empty (no clipping) instead of clipping to nothing.
        scroll.setOutlineProvider(ViewUtils.roundRectOutline(mOutlineRadiusPx));
        scroll.setClipToOutline(true);
        return scroll;
    }

    private void showHistoryPopup(@NonNull android.widget.ScrollView scroll,
                                  @NonNull LinearLayout content, boolean interactive,
                                  @NonNull View anchor, int popupWidth) {
        mHistoryPopup = new PopupWindow(scroll, popupWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT, false);
        // Force the "grow from the BOTTOM" dropdown animation (pivotY=100%), what the popup ABOVE
        // its anchor gets — same as the directory-history popup. Without an explicit style
        // PopupWindow resolves its window animation BEFORE computing mAboveAnchor, so this anchor
        // (above the pencil button, negative y-offset) falls back to "grow from the TOP" and the
        // window visibly unfolds downward. Byte-for-byte replica of the framework's
        // anim/grow_fade_in_from_bottom + shrink_fade_out_from_bottom.
        mHistoryPopup.setAnimationStyle(R.style.HistoryPopupGrowFromBottomAnimation);
        mHistoryPopup.setElevation(mContext.getResources().getDimensionPixelSize(
                R.dimen.history_popup_elevation));
        // Rounded scheme-colour background; opaque so WindowManager derives a valid outline
        // (GradientDrawable.getOutline bails when alpha < 255). Soften the shadow on S+ via
        // outline.setAlpha; 10% visual transparency is applied to the ScrollView instead.
        mHistoryPopup.setBackgroundDrawable(TermuxActivityUtils.createHistoryPopupBackground(
                mContext, mColorSchemeManager.getHistoryPopupBg()));
        // Content transparency only — keeps the elevation outline valid.
        scroll.setAlpha(TermuxAppConstants.HistoryPopup.CONTENT_ALPHA);
        mHistoryPopup.setClippingEnabled(true);
        // Non-touchable for the pencil gesture; touchable for the quick-action button.
        mHistoryPopup.setTouchable(interactive);
        mHistoryPopup.setFocusable(false);
        mHistoryPopup.setOutsideTouchable(interactive);
        // A press on the anchor also counts as ACTION_OUTSIDE. Swallow just that case so the
        // button's release is not treated as a fresh tap that reopens the popup.
        mHistoryPopup.setTouchInterceptor((popup, event) -> {
            if (!interactive || event.getActionMasked() != MotionEvent.ACTION_OUTSIDE) {
                return false;
            }
            final int[] loc = new int[2];
            anchor.getLocationOnScreen(loc);
            final float x = event.getRawX();
            final float y = event.getRawY();
            return x >= loc[0] && x < loc[0] + anchor.getWidth()
                && y >= loc[1] && y < loc[1] + anchor.getHeight();
        });

        // Bounded box: min(content, configured max, room above the button).
        // Gap between the button's top and the popup's bottom edge.
        int popupGap = mContext.getResources().getDimensionPixelSize(
                R.dimen.message_history_popup_gap);
        int[] anchorLoc = new int[2];
        anchor.getLocationOnScreen(anchorLoc);
        // P1: measure content FIRST so we know its height before showing — positions the popup
        // ABOVE the anchor in a single window transaction instead of showAsDropDown(below) +
        // update(above), which flashed one frame wrong and cost a second IPC/re-layout.
        int contentHeight = TermuxActivityUtils.measurePopupContent(content, popupWidth);
        int roomAbove = Math.max(mContext.getResources().getDimensionPixelSize(
                R.dimen.history_popup_min_room_above),
                anchorLoc[1] - mContext.getResources().getDimensionPixelSize(
                        R.dimen.history_popup_anchor_edge) - popupGap);
        int maxHeight = Math.min(mContext.getResources().getDimensionPixelSize(
                R.dimen.message_history_popup_max_height), roomAbove);
        int popupHeight = Math.min(contentHeight, maxHeight);
        mHistoryPopup.setHeight(popupHeight);
        final int popupX = TermuxActivityUtils.resolvePopupXOffset(anchor, popupWidth,
                Gravity.START);
        mHistoryPopup.showAsDropDown(anchor, popupX,
                -(anchor.getHeight() + popupHeight + popupGap), Gravity.START);
        mHistoryAnchor = anchor;
        mHistoryInteractive = interactive;
        mHistoryPopupWidthPx = popupWidth;
        mHistoryPopupMaxHeightPx = maxHeight;
        mHistoryPopupGapPx = popupGap;

        // Open at the END of the list: newest is at the bottom, so start scrolled
        // fully down so the newest messages (nearest the button) are visible.
        // jump straight to the bottom — fullScroll(FOCUS_DOWN) animates, which looks
        // like the list is scrolling past entries as the popup appears.
        scroll.post(() -> {
            View child = scroll.getChildAt(0);
            if (child != null) {
                scroll.scrollTo(0, child.getHeight());
            }
        });
    }

    /** Wipe message history for ALL directories (per-directory mode only). */
    private void clearAllDirectoriesHistory() {
        if (mMessageHistoryCtrl == null) {
            return;
        }
        mMessageHistoryCtrl.clearAllPerDirectory();
        mHost.onMessageHistoryChanged();
    }

    /** Wipe the message history for the current context (global or current directory). */
    private void clearAllHistory() {
        if (mMessageHistoryCtrl == null) {
            return;
        }
        mMessageHistoryCtrl.clearCurrent(mHost.getCurrentCwdForHistory());
        mHost.onMessageHistoryChanged();
    }

    /** Whether the history popup is currently showing. */
    public boolean isHistoryPopupShowing() {
        return mHistoryPopup != null && mHistoryPopup.isShowing();
    }

    private void bindInteractiveInputHistoryActionRow() {
        bindInteractiveInputActionSegment(mHistorySaveActionView, MESSAGE_HISTORY_SAVE_TAG);
        bindInteractiveInputActionSegment(mHistoryAndActionView, MESSAGE_HISTORY_SAVE_AND_CLEAR_TAG);
        bindInteractiveInputActionSegment(mHistoryClearActionView, MESSAGE_HISTORY_CLEAR_ONLY_TAG);
    }

    private void bindInteractiveInputActionSegment(@Nullable TextView segment, int tag) {
        if (segment == null) {
            return;
        }
        segment.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    highlightInputHistoryAction(tag);
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    clearHistoryHighlight();
                    break;
                default: break;
            }
            return false;
        });
        segment.setOnClickListener(v -> {
            dismissMessageHistoryPopup();
            activateHistorySelection(tag);
        });
    }

    private void highlightInputHistoryAction(int tag) {
        clearHistoryHighlight();
        paintInputHistoryAction(tag);
        mHistoryHighlightIndex = tag;
    }

    private void paintInputHistoryAction(int tag) {
        final int highlight = mColorSchemeManager.getHistoryHighlightFill();
        if (tag == MESSAGE_HISTORY_SAVE_AND_CLEAR_TAG) {
            if (mHistoryActionRow != null) {
                mHistoryActionRow.setBackgroundColor(highlight);
                mActiveHighlightView = mHistoryActionRow;
            }
            return;
        }
        final TextView segment = getInputHistoryActionView(tag);
        if (segment != null) {
            segment.setBackgroundColor(highlight);
            mActiveHighlightView = segment;
        }
    }

    @Nullable
    private TextView getInputHistoryActionView(int tag) {
        if (tag == MESSAGE_HISTORY_SAVE_TAG) {
            return mHistorySaveActionView;
        }
        if (tag == MESSAGE_HISTORY_CLEAR_ONLY_TAG) {
            return mHistoryClearActionView;
        }
        return null;
    }

    private int resolveInputHistoryActionAt(float rawX, int rowLeft, int rowWidth) {
        if (rowWidth <= 0) {
            return Integer.MIN_VALUE;
        }
        // Use the laid-out bounds: the middle is narrower and RTL swaps sides.
        if (isPointInsideSegment(mHistorySaveActionView, rawX, rowLeft)) {
            return MESSAGE_HISTORY_SAVE_TAG;
        }
        if (isPointInsideSegment(mHistoryClearActionView, rawX, rowLeft)) {
            return MESSAGE_HISTORY_CLEAR_ONLY_TAG;
        }
        return MESSAGE_HISTORY_SAVE_AND_CLEAR_TAG;
    }

    private static boolean isPointInsideSegment(@Nullable TextView segment, float rawX, int rowLeft) {
        return segment != null && segment.getWidth() > 0
                && rawX >= rowLeft + segment.getLeft()
                && rawX <= rowLeft + segment.getRight();
    }

    /** Tap picks, long-press inserts at the caret, right swipe restores words, left swipe deletes;
     *  vertical drags scroll the list. */
    private void bindInteractiveMessageRow(@NonNull View row, @NonNull String message) {
        final int normal = mColorSchemeManager.getHistoryPopupBg();
        final int highlight = TermuxColorSchemeManager.compositeColors(
                normal, mColorSchemeManager.getHistoryHighlightFill());
        final int touchSlop = ViewConfiguration.get(mContext).getScaledTouchSlop();
        final float[] down = new float[2];
        final boolean[] engaged = { false };
        final boolean[] rejected = { false };
        final boolean[] armed = { false };
        final Runnable onWordsRestored = this::dismissMessageHistoryPopup;

        row.setOnTouchListener((v, event) -> onHistoryRowTouch(v, event, message,
                normal, highlight, touchSlop, down, engaged, rejected, armed, onWordsRestored));

        row.setOnClickListener(v -> {
            dismissMessageHistoryPopup();
            mHost.onHistoryMessagePicked(message);
        });
        row.setOnLongClickListener(v -> {
            dismissMessageHistoryPopup();
            mHost.onHistoryMessagePickedAtCursor(message);
            return true;
        });
    }

    private boolean onHistoryRowTouch(View v, MotionEvent event, String message,
            int normal, int highlight, int touchSlop, float[] down, boolean[] engaged,
            boolean[] rejected, boolean[] armed, Runnable onWordsRestored) {
        final int action = event.getActionMasked();
        final boolean gestureEnd = action == MotionEvent.ACTION_UP
                || action == MotionEvent.ACTION_CANCEL;

        if (action == MotionEvent.ACTION_DOWN) {
            startHistoryRowTouch(v, event, highlight, down, engaged, rejected, armed);
        }

        if (tryWordSwipe(v, event, message, normal, gestureEnd, engaged, rejected,
                onWordsRestored)) {
            return true;
        }

        switch (action) {
            case MotionEvent.ACTION_DOWN:
                return false;
            case MotionEvent.ACTION_MOVE:
                return handleHistoryRowMove(v, event, touchSlop, down, engaged, rejected, armed);
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                return finishHistoryRowTouch(v, action, normal, message, engaged);
            default:
                return false;
        }
    }

    private static void startHistoryRowTouch(View v, MotionEvent event, int highlight,
            float[] down, boolean[] engaged, boolean[] rejected, boolean[] armed) {
        v.animate().cancel();
        v.setTranslationX(0f);
        v.setPressed(true);
        v.setBackgroundColor(highlight);
        down[0] = event.getRawX();
        down[1] = event.getRawY();
        engaged[0] = false;
        rejected[0] = false;
        armed[0] = false;
    }

    private boolean tryWordSwipe(View v, MotionEvent event, String message, int normal,
            boolean gestureEnd, boolean[] engaged, boolean[] rejected, Runnable onWordsRestored) {
        if (engaged[0] || rejected[0] && !gestureEnd
                || !mHost.onHistoryRowWordSwipe(v, event, message, onWordsRestored)) {
            return false;
        }
        if (gestureEnd) {
            v.setPressed(false);
            v.setBackgroundColor(normal);
            v.setTranslationX(0f);
        }
        return true;
    }

    private boolean handleHistoryRowMove(View v, MotionEvent event, int touchSlop,
            float[] down, boolean[] engaged, boolean[] rejected, boolean[] armed) {
        if (rejected[0]) {
            return false;
        }
        float dx = event.getRawX() - down[0];
        float dy = event.getRawY() - down[1];
        if (!engaged[0]) {
            if (Math.abs(dy) > touchSlop && Math.abs(dy) >= Math.abs(dx)) {
                rejected[0] = true;
                v.cancelLongPress();
                return false;
            }
            if (dx >= -touchSlop || Math.abs(dx) <= Math.abs(dy)) {
                return false;
            }
            engaged[0] = true;
            v.cancelLongPress();
            mHost.cancelHistoryRowWordSwipe();
            if (v.getParent() != null) {
                v.getParent().requestDisallowInterceptTouchEvent(true);
            }
        }
        float translation = Math.max(-v.getWidth(), Math.min(0f, dx));
        v.setTranslationX(translation);
        boolean nowArmed = -translation >= SwipeDeleteMath.threshold(mSwipeDeleteFloorPx, v.getWidth());
        if (nowArmed != armed[0]) {
            armed[0] = nowArmed;
            if (nowArmed) {
                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            }
        }
        return true;
    }

    private boolean finishHistoryRowTouch(View v, int action, int normal, String message,
            boolean[] engaged) {
        if (v.getParent() != null) {
            v.getParent().requestDisallowInterceptTouchEvent(false);
        }
        v.setPressed(false);
        v.setBackgroundColor(normal);
        if (!engaged[0]) {
            return false;
        }
        boolean remove = action == MotionEvent.ACTION_UP
                && -v.getTranslationX() >= SwipeDeleteMath.threshold(mSwipeDeleteFloorPx, v.getWidth());
        if (remove) {
            v.setOnTouchListener(null);
            v.setOnClickListener(null);
            v.setClickable(false);
            final Object tag = v.getTag();
            final int removedIndex = tag instanceof Integer ? (Integer) tag : -1;
            animateHistoryRowAway(v, message, removedIndex);
        } else {
            v.animate().translationX(0f)
                    .setDuration(TermuxAppConstants.SwipeDelete.RESTORE_ANIM_MS).start();
        }
        return true;
    }

    /** Tapping a synthetic action row runs the same action as the pencil release. */
    private void bindInteractiveHistoryRow(@NonNull View row) {
        final Object tag = row.getTag();
        if (!(tag instanceof Integer)) {
            return;
        }
        final int selected = (Integer) tag;
        final int highlight = mColorSchemeManager.getHistoryHighlightFill();
        // Returning false keeps the normal click handling; a tap has no drag, so paint on DOWN.
        row.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    v.setBackgroundColor(highlight);
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    v.setBackgroundColor(Color.TRANSPARENT);
                    break;
                default: break;
            }
            return false;
        });
        row.setOnClickListener(v -> {
            dismissMessageHistoryPopup();
            activateHistorySelection(selected);
        });
    }

    private void animateHistoryRowAway(@NonNull View row, @NonNull String message,
                                       int removedIndex) {
        if (mMessageHistoryCtrl != null) {
            mMessageHistoryCtrl.removeMessage(message);
            // The row is already sliding away, so the autocomplete popup must not
            // keep offering the deleted entry regardless of the removal result.
            mHost.onMessageHistoryChanged();
        }
        final int generation = mHistoryPopupGeneration;
        row.animate().translationX(-row.getWidth())
                .setDuration(TermuxAppConstants.SwipeDelete.ANIM_MS)
                .withEndAction(() -> finishHistoryRowRemoval(row, message, removedIndex, generation))
                .start();
    }

    private void finishHistoryRowRemoval(@NonNull View row, @NonNull String message,
                                         int removedIndex, int generation) {
        mHistoryItemViews.remove(row);
        removeHistoryRowHolder(row);
        if (generation != mHistoryPopupGeneration || !isHistoryPopupShowing()) {
            return;
        }

        final int historySize = historySize();
        if (historySize == 0) {
            refreshEmptyHistoryContentInPlace();
            resizeHistoryPopupAfterDeletion();
            return;
        }

        // Tags are list indices, so every later row shifts down by one.
        reindexHistoryRowTags(removedIndex);
        refillHistoryRowsIfNeeded();

        if (typedTextMatches(message)) {
            // The typed text is no longer saved, so its Clear row must become Save + Clear.
            replaceClearOnlyActionWithInputActions();
        }
        resizeHistoryPopupAfterDeletion();
    }

    private void refillHistoryRowsIfNeeded() {
        if (mHistoryScroll == null) {
            return;
        }
        final View child = mHistoryScroll.getChildAt(0);
        if (!(child instanceof LinearLayout)) {
            return;
        }
        final int expectedRows = Math.min(historySize(),
                TermuxAppConstants.History.MESSAGE_POPUP_LIMIT);
        final int visibleRows = visibleHistoryRowCount();
        if (visibleRows >= expectedRows) {
            return;
        }
        final int padH = mContext.getResources().getDimensionPixelSize(
                R.dimen.history_popup_row_padding_horizontal);
        final int padV = mContext.getResources().getDimensionPixelSize(
                R.dimen.history_popup_row_padding_vertical);
        mRowBuilder.insertMissingHistoryRows((LinearLayout) child, mHistoryInteractive,
                padH, padV, expectedRows, visibleRows);
    }

    private void replaceClearOnlyActionWithInputActions() {
        if (mHistoryScroll == null) {
            return;
        }
        final View child = mHistoryScroll.getChildAt(0);
        if (!(child instanceof LinearLayout)) {
            return;
        }
        final int padV = mContext.getResources().getDimensionPixelSize(
                R.dimen.history_popup_row_padding_vertical);
        mRowBuilder.replaceClearOnlyRowWithInputActions((LinearLayout) child,
                mHistoryInteractive, padV);
    }

    /** Re-render the popup body in place when the last entry was deleted (same window). */
    private void refreshEmptyHistoryContentInPlace() {
        if (mHistoryScroll == null) {
            return;
        }
        final View child = mHistoryScroll.getChildAt(0);
        if (!(child instanceof LinearLayout)) {
            return;
        }
        final LinearLayout content = (LinearLayout) child;
        content.removeAllViews();
        mHistoryItemViews.clear();
        mHistoryActionRow = null;
        mHistorySaveActionView = null;
        mHistoryAndActionView = null;
        mHistoryClearActionView = null;
        mHistoryHighlightIndex = -1;
        mActiveHighlightView = null;

        final String inputText = getInputFieldText();
        final int padH = mContext.getResources().getDimensionPixelSize(
                R.dimen.history_popup_row_padding_horizontal);
        final int padV = mContext.getResources().getDimensionPixelSize(
                R.dimen.history_popup_row_padding_vertical);
        if (TextUtils.isEmpty(inputText)) {
            mRowBuilder.addEmptyHistoryRow(content, padH, padV);
        }
        mRowBuilder.addInputActionRowIfNeeded(content, inputText, padH, padV);
        if (mHistoryInteractive) {
            bindInteractiveHistoryRows();
        }
        mHistoryScroll.scrollTo(0, 0);
    }

    private void removeHistoryRowHolder(@NonNull View row) {
        if (!(row.getParent() instanceof FrameLayout)) {
            return;
        }
        final FrameLayout holder = (FrameLayout) row.getParent();
        if (holder.getParent() instanceof ViewGroup) {
            ((ViewGroup) holder.getParent()).removeView(holder);
        }
    }

    private int historySize() {
        return mMessageHistoryCtrl == null ? 0 : mMessageHistoryCtrl.getHistoryList().size();
    }

    private void reindexHistoryRowTags(int removedIndex) {
        if (removedIndex < 0) {
            return;
        }
        for (View view : mHistoryItemViews) {
            Object tag = view.getTag();
            if (tag instanceof Integer && (Integer) tag > removedIndex) {
                view.setTag((Integer) tag - 1);
            }
        }
    }

    private boolean typedTextMatches(@NonNull String message) {
        final String inputText = getInputFieldText();
        return !TextUtils.isEmpty(inputText)
                && MessageHistoryController.messagesEqual(inputText, message);
    }

    private int visibleHistoryRowCount() {
        int count = 0;
        for (View view : mHistoryItemViews) {
            Object tag = view.getTag();
            if (tag instanceof Integer && (Integer) tag >= 0) {
                count++;
            }
        }
        return count;
    }

    /** Keep the popup's bottom edge above the anchor after its content gets shorter. */
    private void resizeHistoryPopupAfterDeletion() {
        if (mHistoryPopup == null || !mHistoryPopup.isShowing()
                || mHistoryScroll == null || mHistoryAnchor == null) {
            return;
        }
        if (!mHistoryAnchor.isAttachedToWindow() || mHistoryPopupWidthPx <= 0) {
            return;
        }
        View content = mHistoryScroll.getChildAt(0);
        if (content == null) {
            return;
        }
        int height = Math.min(
                TermuxActivityUtils.measurePopupContent(content, mHistoryPopupWidthPx),
                mHistoryPopupMaxHeightPx);
        if (height == mHistoryPopup.getHeight()) {
            return;
        }
        int yOff = -(mHistoryAnchor.getHeight() + height + mHistoryPopupGapPx);
        mHistoryPopup.update(mHistoryAnchor, 0, yOff, mHistoryPopupWidthPx, height);
    }

    /** Runs the action for the selected row; out-of-range and no-selection tags are no-ops. */
    public void activateHistorySelection(int selected) {
        if (selected == MESSAGE_HISTORY_CLEAR_ALL_TAG) {
            if (mMessageHistoryCtrl != null && !mMessageHistoryCtrl.getHistoryList().isEmpty()) {
                confirmClearAllHistory();
            }
        } else if (selected == MESSAGE_HISTORY_SAVE_TAG) {
            mHost.onInputHistoryAction(true, false);
        } else if (selected == MESSAGE_HISTORY_SAVE_AND_CLEAR_TAG) {
            mHost.onInputHistoryAction(true, true);
        } else if (selected == MESSAGE_HISTORY_CLEAR_ONLY_TAG) {
            mHost.onInputHistoryAction(false, true);
        } else if (selected >= 0) {
            // finishHistoryGesture dismisses the popup before activating the selection, and
            // dismissal clears mHistoryEntries. Fall back to the live bounded history list so
            // a hovered row can still be picked.
            final java.util.List<String> history = mHistoryEntries != null
                    ? mHistoryEntries
                    : mMessageHistoryCtrl == null ? null
                            : mMessageHistoryCtrl.getHistoryList(
                                    TermuxAppConstants.History.MESSAGE_POPUP_LIMIT);
            if (history != null && selected < history.size()) {
                mHost.onHistoryMessagePicked(history.get(selected));
            }
        }
    }

    /** Get the currently highlighted history index (or -1 / tag value for synthetic rows). */
    public int getHistoryHighlightIndex() {
        return mHistoryHighlightIndex;
    }

    /** Update the history highlight based on finger position (raw screen coords). */
    public void updateHistoryHighlight(float rawX, float rawY) {
        mHistoryAutoScroller.setFingerY(rawY);
        if (!isHistoryTracking()) {
            mHistoryAutoScroller.stop();
        }
        // Kick off the edge auto-scroll loop at most once; the loop reschedules
        // itself. Calling this on every ACTION_MOVE must NOT spawn extra loops.
        mHistoryAutoScroller.start();

        // P1 hit-test: one getLocationOnScreen for the whole scroll container, then derive each
        // row's screen rect from its cached getTop()/getLeft() and the scroll offset — instead of
        // walking the view hierarchy per row (up to ~12 000 hierarchy traversals/sec at 100 rows × 120 Hz).
        int newIndex = -1;
        View newView = null;
        int[] loc = mTmpLoc;
        mHistoryScroll.getLocationOnScreen(loc);
        final int scrollTop = loc[1] - mHistoryScroll.getScrollY();
        final int scrollLeft = loc[0] - mHistoryScroll.getScrollX();
        final int scrollBottom = loc[1] + mHistoryScroll.getHeight();
        if (rawY >= scrollTop && rawY <= scrollBottom) {
            for (View tv : mHistoryItemViews) {
                if (!TermuxActivityUtils.isPointInsideScrolledChild(
                        tv, rawX, rawY, scrollTop, scrollLeft)) {
                    continue;
                }
                final int index = resolveHighlightIndex(tv, rawX, scrollLeft + tv.getLeft());
                if (index != Integer.MIN_VALUE) {
                    newIndex = index;
                    newView = tv;
                }
                break;
            }
        }
        if (newIndex == mHistoryHighlightIndex) {
            return;
        }

        // P1 repaint: touch only the previously-active and now-active rows, not
        // the entire list, so a drag repaint is O(1) rather than O(N) invalidates.
        repaintHistoryHighlight(newView, newIndex);
    }

    private boolean isHistoryTracking() {
        return mHistoryScroll != null && isHistoryPopupShowing();
    }

    private int resolveHighlightIndex(View tv, float rawX, int tvLeft) {
        if (tv == mHistoryActionRow) {
            return resolveInputHistoryActionAt(rawX, tvLeft, tv.getWidth());
        }
        final Object tag = tv.getTag();
        return tag instanceof Integer ? (Integer) tag : Integer.MIN_VALUE;
    }

    private void repaintHistoryHighlight(@Nullable View newView, int newIndex) {
        clearHistoryHighlight();
        if (newView == null) {
            return;
        }
        if (newView == mHistoryActionRow) {
            paintInputHistoryAction(newIndex);
        } else {
            newView.setBackgroundColor(mColorSchemeManager.getHistoryHighlightFill());
            mActiveHighlightView = newView;
        }
        mHistoryHighlightIndex = newIndex;
    }

    private void clearHistoryHighlight() {
        if (mActiveHighlightView != null) {
            mActiveHighlightView.setBackgroundColor(Color.TRANSPARENT);
            mActiveHighlightView = null;
        }
        mHistoryHighlightIndex = -1;
    }

    public void dismissMessageHistoryPopup() {
        if (mHistoryInteractive) {
            mHost.cancelHistoryRowWordSwipe();
        }
        if (mHistoryPopup != null) {
            try { mHistoryPopup.dismiss(); } catch (Exception ignored) { /* Ignored. */ }
            mHistoryPopup = null;
        }
        mHistoryItemViews.clear();
        mHistoryEntries = null;
        mHistoryScroll = null;
        mHistoryActionRow = null;
        mHistorySaveActionView = null;
        mHistoryAndActionView = null;
        mHistoryClearActionView = null;
        mHistoryAutoScroller.detach();
        mHistoryHighlightIndex = -1;
        mActiveHighlightView = null;
        mHistoryAnchor = null;
        mHistoryInteractive = false;
        mHistoryPopupWidthPx = 0;
        mHistoryPopupMaxHeightPx = 0;
        mHistoryPopupGapPx = 0;
    }

    /**
     * Ask the user to confirm wiping the message history. In per-directory mode
     * the dialog has three buttons: OK (current directory only), All (all
     * directories), Cancel. In global mode it stays as OK + Cancel.
     */
    public void confirmClearAllHistory() {
        final MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(mContext)
                .setTitle(mContext.getString(R.string.input_history_clear_question))
                .setNegativeButton(android.R.string.cancel, null);

        if (mMessageHistoryCtrl != null && mMessageHistoryCtrl.isPerDirectoryEnabled()) {
            builder.setMessage(mContext.getString(R.string.input_history_clear_current_only_question))
                    .setPositiveButton(mContext.getString(R.string.input_history_clear_ok), (d, w) -> clearAllHistory())
                    .setNeutralButton(mContext.getString(R.string.input_history_clear_all_button), (d, w) -> clearAllDirectoriesHistory());
        } else {
            builder.setMessage(mContext.getString(R.string.input_history_clear_all_question))
                    .setPositiveButton(android.R.string.ok, (d, w) -> clearAllHistory());
        }

        androidx.appcompat.app.AlertDialog dialog = builder.create();
        dialog.show();
    }

    public void onCreateContextMenu(ContextMenu menu, View v, ContextMenu.ContextMenuInfo menuInfo) {
        mContextMenuHandler.onCreateContextMenu(menu, v, menuInfo);
    }

    public boolean onContextItemSelected(MenuItem item) {
        return mContextMenuHandler.onContextItemSelected(item);
    }

    public void onBackPressed() {
        mHost.finishActivity();
    }

    /** Show a toast and dismiss the last one if still visible. */
    public void showToast(String text, boolean longDuration) {
        ((TermuxActivity) mContext).showToast(text, longDuration);
    }

    /**
     * Builds the history popup rows (message rows, synthetic action rows, separators) so the
     * controller keeps the popup lifecycle and gesture handling.
     */
    private static final class HistoryRowBuilder {

        private final TermuxActivityPopupController mController;

        HistoryRowBuilder(@NonNull TermuxActivityPopupController controller) {
            mController = controller;
        }

        private void addEmptyHistoryRow(@NonNull LinearLayout content, int padH, int padV) {
            TextView hint = new TextView(mController.mContext);
            hint.setText(mController.mContext.getString(R.string.input_history_empty));
            hint.setGravity(Gravity.CENTER);
            styleHistoryRowText(hint, padH, padV);
            addFullWidthRow(content, hint);
        }

        private void addHistoryRows(@NonNull LinearLayout content, boolean interactive,
                                    int padH, int padV) {
            // Synthetic "CLEAR HISTORY…" row pinned at the TOP. Selecting it opens a confirmation
            // dialog; confirming wipes all history. Shown only when there is history to clear.
            if (mController.hasHistoryEntries()) {
                addSyntheticHistoryRow(content, mController.mContext.getString(R.string.input_history_clear_all),
                        MESSAGE_HISTORY_CLEAR_ALL_TAG, padH, padV);

                // Thin separator below the clear all row to visually group it.
                addHistorySeparator(content);
            }
            if (mController.mMessageHistoryCtrl == null) {
                return;
            }
            // Newest at the bottom (first reached by a swipe-up), oldest at the top. Render only
            // the newest TermuxAppConstants.History.MESSAGE_POPUP_LIMIT entries; older ones stay available to
            // autocomplete. The bounded view is already capped, so this loop never reads past it.
            final java.util.List<String> history = mController.mHistoryEntries;
            if (history == null) {
                return;
            }
            final int visibleCount = history.size();
            for (int i = visibleCount - 1; i >= 0; i--) {
                final String message = history.get(i);
                FadeTextView tv = createHistoryMessageRow(message, i, padH, padV);
                addFullWidthRow(content, interactive ? createSwipeableHistoryRow(tv) : tv);
                mController.mHistoryItemViews.add(tv);
            }
        }

        /** Build one message row view; the caller wraps and registers it. */
        @NonNull
        private FadeTextView createHistoryMessageRow(@NonNull String message, int index,
                                                     int padH, int padV) {
            FadeTextView tv = new FadeTextView(mController.mContext);
            tv.setMaxLines(2);
            tv.setText(formatHistoryPreview(message));
            styleHistoryRowText(tv, padH, padV);
            tv.setClickable(true);
            // Tag with the real history index so highlight/selection maps back.
            tv.setTag(index);
            return tv;
        }

        /**
         * Refill the visible slice after deleting one row without reopening the popup.
         * New entries are older rows from the bounded history view, inserted at the
         * top of the message block (newest stays at the bottom).
         */
        private void insertMissingHistoryRows(@NonNull LinearLayout content, boolean interactive,
                                              int padH, int padV, int expectedRows,
                                              int existingRows) {
            final java.util.List<String> history = mController.mHistoryEntries;
            if (history == null) {
                return;
            }
            final int insertBase = mController.hasHistoryEntries() ? 2 : 0;
            int added = 0;
            for (int i = expectedRows - 1; i >= existingRows; i--) {
                if (i < 0 || i >= history.size()) {
                    continue;
                }
                final String message = history.get(i);
                FadeTextView tv = createHistoryMessageRow(message, i, padH, padV);
                View row = interactive ? createSwipeableHistoryRow(tv) : tv;
                content.addView(row, insertBase + added, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT));
                mController.mHistoryItemViews.add(tv);
                if (interactive) {
                    mController.bindIndexedMessageRow(tv, i);
                }
                added++;
            }
        }

        /** Replace the Clear-only action row with Save + Clear after its message was deleted. */
        private void replaceClearOnlyRowWithInputActions(@NonNull LinearLayout content,
                                                         boolean interactive, int padV) {
            View old = null;
            for (View view : mController.mHistoryItemViews) {
                final Object tag = view.getTag();
                if (tag instanceof Integer && (Integer) tag == MESSAGE_HISTORY_CLEAR_ONLY_TAG) {
                    old = view;
                    break;
                }
            }
            if (old == null) {
                return;
            }
            final int index = content.indexOfChild(old);
            if (index >= 0) {
                content.removeViewAt(index);
            }
            mController.mHistoryItemViews.remove(old);
            View actionRow = createInputHistoryActionRow(padV);
            if (index >= 0) {
                content.addView(actionRow, index, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT));
            } else {
                addFullWidthRow(content, actionRow);
            }
            if (interactive) {
                mController.bindInteractiveInputHistoryActionRow();
            }
        }

        @NonNull
        private static String formatHistoryPreview(@NonNull String message) {
            // Preview: collapse newlines to spaces, wrap to at most 2 lines with an alpha fade.
            // Only allocate when the message actually has a newline or outer whitespace.
            String display = message.indexOf('\n') >= 0 ? message.replace("\n", " ") : message;
            if (display.isEmpty()) {
                return "";
            }
            if (display.charAt(0) <= ' ' || display.charAt(display.length() - 1) <= ' ') {
                return display.trim();
            }
            return display;
        }

        private void addHistorySeparator(@NonNull LinearLayout content) {
            content.addView(createHistorySeparator(), new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    mController.mContext.getResources().getDimensionPixelSize(R.dimen.history_popup_divider)));
        }

        private void addInputActionRowIfNeeded(@NonNull LinearLayout content,
                                               @NonNull String inputText, int padH, int padV) {
            // Blank or already saved: show only Clear.
            if (TextUtils.isEmpty(inputText)) {
                return;
            }
            addInputActionRow(content, inputText, padH, padV);
        }

        private void addInputActionRow(@NonNull LinearLayout content, @NonNull String inputText,
                                       int padH, int padV) {
            if (mController.hasHistoryEntries()) {
                addHistorySeparator(content);
            }
            if (isClearOnlyMessage(inputText)) {
                addSyntheticHistoryRow(content, mController.mContext.getString(R.string.input_history_clear),
                        MESSAGE_HISTORY_CLEAR_ONLY_TAG, padH, padV);
            } else {
                addFullWidthRow(content, createInputHistoryActionRow(padV));
            }
        }

        private boolean isClearOnlyMessage(@NonNull String inputText) {
            return MessageHistoryController.isBlankMessage(inputText)
                    || mController.mMessageHistoryCtrl != null && mController.mMessageHistoryCtrl.containsMessage(inputText);
        }

        /** Shared history-row text styling: scheme colour, 15 sp, horizontal/vertical padding. */
        private void styleHistoryRowText(TextView tv, int padH, int padV) {
            tv.setTextColor(mController.mColorSchemeManager.getHistoryTextColor());
            tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, mController.mContext.getResources().getDimension(R.dimen.history_popup_text_size));
            tv.setPadding(padH, padV, padH, padV);
        }

        /** Append {@code child} as a full-width wrap-content row of a history popup column. */
        private static void addFullWidthRow(LinearLayout content, View child) {
            content.addView(child, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        /** Wrap a tappable row in the red delete underlay revealed by a left swipe. */
        @NonNull
        private View createSwipeableHistoryRow(@NonNull TextView row) {
            FrameLayout holder = new FrameLayout(mController.mContext);
            holder.setBackgroundColor(TermuxAppConstants.SwipeDelete.BACKGROUND);
            // Keep the row opaque so the red underlay shows only where it slid away.
            row.setBackgroundColor(mController.mColorSchemeManager.getHistoryPopupBg());

            ImageView icon = new ImageView(mController.mContext);
            icon.setImageResource(R.drawable.ic_delete);
            icon.setColorFilter(Color.WHITE);
            icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            int iconSize = mController.mContext.getResources().getDimensionPixelSize(R.dimen.history_popup_delete_icon_size);
            FrameLayout.LayoutParams iconParams = new FrameLayout.LayoutParams(
                    iconSize, iconSize, Gravity.RIGHT | Gravity.CENTER_VERTICAL);
            iconParams.rightMargin = mController.mContext.getResources().getDimensionPixelSize(R.dimen.history_popup_delete_icon_margin);
            holder.addView(icon, iconParams);

            holder.addView(row, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            return holder;
        }

        /** Centred all-caps bold synthetic action row ("CLEAR HISTORY…" / "Clear"). */
        private void addSyntheticHistoryRow(LinearLayout content, String text, Object tag,
                                            int padH, int padV) {
            TextView tv = new TextView(mController.mContext);
            tv.setText(text);
            tv.setGravity(Gravity.CENTER);
            tv.setAllCaps(true);
            styleHistoryRowText(tv, padH, padV);
            tv.setTypeface(tv.getTypeface(), android.graphics.Typeface.BOLD);
            tv.setClickable(true);
            tv.setTag(tag);
            addFullWidthRow(content, tv);
            mController.mHistoryItemViews.add(tv);
        }

        private View createInputHistoryActionRow(int padV) {
            LinearLayout row = new LinearLayout(mController.mContext);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setBaselineAligned(false);
            mController.mHistoryActionRow = row;

            GradientDrawable divider = new GradientDrawable();
            divider.setColor(mController.mColorSchemeManager.getHistoryPopupSepColor());
            divider.setSize(mController.mContext.getResources().getDimensionPixelSize(R.dimen.history_popup_divider), 1);
            row.setShowDividers(LinearLayout.SHOW_DIVIDER_MIDDLE);
            row.setDividerDrawable(divider);

            mController.mHistorySaveActionView = createInputHistoryActionSegment(
                    R.string.input_history_save, MESSAGE_HISTORY_SAVE_TAG, padV);
            mController.mHistoryAndActionView = createInputHistoryActionSegment(
                    R.string.input_history_and, MESSAGE_HISTORY_SAVE_AND_CLEAR_TAG, padV);
            mController.mHistoryClearActionView = createInputHistoryActionSegment(
                    R.string.input_history_clear, MESSAGE_HISTORY_CLEAR_ONLY_TAG, padV);

            row.addView(mController.mHistorySaveActionView, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f));
            row.addView(mController.mHistoryAndActionView, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(mController.mHistoryClearActionView, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f));

            // The row is one hit-test target; x selects the segment.
            mController.mHistoryItemViews.add(row);
            return row;
        }

        private TextView createInputHistoryActionSegment(int textRes, int tag, int padV) {
            TextView tv = new TextView(mController.mContext);
            tv.setText(textRes);
            tv.setGravity(Gravity.CENTER);
            tv.setAllCaps(true);
            tv.setTextColor(mController.mColorSchemeManager.getHistoryTextColor());
            tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, mController.mContext.getResources().getDimension(R.dimen.history_popup_text_size));
            tv.setTypeface(tv.getTypeface(), android.graphics.Typeface.BOLD);
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            int padH = mController.mContext.getResources().getDimensionPixelSize(R.dimen.history_popup_action_row_padding);
            tv.setPadding(padH, padV, padH, padV);
            tv.setTag(tag);
            return tv;
        }

        /** 1 dp full-width history separator in the scheme's separator colour. */
        private View createHistorySeparator() {
            View sep = new View(mController.mContext);
            sep.setBackgroundColor(mController.mColorSchemeManager.getHistoryPopupSepColor());
            return sep;
        }
    }


    /**
     * Builds and handles the terminal context menu, including the live styling and font pickers.
     */
    private static final class ContextMenuHandler {

        private final TermuxActivityPopupController mController;

        ContextMenuHandler(@NonNull TermuxActivityPopupController controller) {
            mController = controller;
        }

        public void onCreateContextMenu(ContextMenu menu, View v, ContextMenu.ContextMenuInfo menuInfo) {
            TerminalSession currentSession = mController.mHost.getCurrentSession();
            if (currentSession == null) {
                return;
            }

            TerminalView terminalView = mController.mHost.getTerminalView();
            if (terminalView == null) {
                return;
            }

            TermuxActivityViewHelper.buildContextMenu(menu, mController.mContext, mController.mContext.getResources(), terminalView,
                currentSession.getPid(), currentSession.isRunning(), mController.mHost.isKeepScreenOn());
        }

        public boolean onContextItemSelected(MenuItem item) {
            TerminalSession session = mController.mHost.getCurrentSession();
            TerminalView terminalView = mController.mHost.getTerminalView();
            int itemId = item.getItemId();
            return handleSessionContextAction(itemId, session, terminalView)
                    || handleAppContextAction(itemId);
        }

        private boolean handleSessionContextAction(int itemId, @Nullable TerminalSession session,
                                                  @Nullable TerminalView terminalView) {
            switch (itemId) {
                case TermuxAppConstants.ContextMenu.SELECT_URL:
                    mController.mHost.showUrlSelection();
                    return true;
                case TermuxAppConstants.ContextMenu.SHARE_TRANSCRIPT:
                    mController.mHost.shareSessionTranscript();
                    return true;
                case TermuxAppConstants.ContextMenu.SHARE_SELECTED_TEXT:
                    mController.mHost.shareSelectedText();
                    return true;
                case TermuxAppConstants.ContextMenu.AUTOFILL_USERNAME:
                    requestAutoFill(terminalView, true);
                    return true;
                case TermuxAppConstants.ContextMenu.AUTOFILL_PASSWORD:
                    requestAutoFill(terminalView, false);
                    return true;
                case TermuxAppConstants.ContextMenu.RESET_TERMINAL:
                    mController.mHost.onResetTerminalSession(session);
                    return true;
                case TermuxAppConstants.ContextMenu.KILL_PROCESS:
                    mController.mHost.showKillSessionDialog(session);
                    return true;
                default:
                    return false;
            }
        }

        private boolean handleAppContextAction(int itemId) {
            switch (itemId) {
                case TermuxAppConstants.ContextMenu.STYLING:
                    showStylingDialog();
                    return true;
                case TermuxAppConstants.ContextMenu.FONT:
                    showFontPicker();
                    return true;
                case TermuxAppConstants.ContextMenu.TOGGLE_KEEP_SCREEN_ON:
                    mController.mHost.toggleKeepScreenOn();
                    return true;
                case TermuxAppConstants.ContextMenu.HELP:
                    mController.mHost.startHelpActivity();
                    return true;
                case TermuxAppConstants.ContextMenu.SETTINGS:
                    mController.mHost.startSettingsActivity();
                    return true;
                case TermuxAppConstants.ContextMenu.REPORT:
                    mController.mHost.reportIssueFromTranscript();
                    return true;
                default:
                    return false;
            }
        }

        private static void requestAutoFill(@Nullable TerminalView terminalView, boolean username) {
            if (terminalView == null) {
                return;
            }
            if (username) {
                terminalView.requestAutoFillUsername();
            } else {
                terminalView.requestAutoFillPassword();
            }
        }

        private void showStylingDialog() {
            // Show our own color-scheme picker (the same dialog used in Settings) for the currently
            // active theme, applying the choice live to that theme. This assigns the scheme to the
            // active light/dark theme instead of the shared colors.properties, so per-theme selection
            // stays consistent whether chosen from here or from Settings.
            final boolean isNight = TermuxActivity.isNightModeActive();
            ColorSchemeUtils.showColorSchemeDialog(mController.mContext, isNight, mController.mContext.getString(R.string.color_scheme_dialog_title),
                mController.mContext.getString(R.string.error_styling_not_installed),
                () -> TermuxActivityUtils.updateTermuxActivityStyling(mController.mContext, false));
        }

        /**
         * Show the Termux:Style font picker dialog. Lists every font shipped by the installed
         * Termux:Style plugin and applies the selected one live without an activity restart.
         * If Termux:Style is not installed, shows a "not installed" message.
         */
        private void showFontPicker() {
            FontUtils.showFontDialog(mController.mContext, mController.mContext.getString(R.string.error_styling_not_installed),
                () -> {
                    TermuxActivityUtils.updateTermuxActivityStyling(mController.mContext, false);
                    mController.showToast(mController.mContext.getResources().getString(R.string.msg_terminal_font_applied), true);
                },
                mController.mHost::startFontImport);
        }
    }

}
