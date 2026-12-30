package com.termux.view.textselection;

import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Rect;
import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;
import android.view.ActionMode;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.TextView;

import androidx.annotation.Nullable;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalLiveState;
import com.termux.terminal.TerminalFuture;
import com.termux.view.FiniteMath;
import com.termux.view.R;
import com.termux.view.TerminalView;


public class TextSelectionCursorController implements CursorController {

    private static final long AUTOSCROLL_TICK_MS = 50L;
    private static final long PENDING_PRESS_TIMEOUT_MS = 700L;
    private static final int SELECTION_FORMAT_FLAGS =
        TerminalEmulator.SELECTION_FORMAT_TRIM | TerminalEmulator.SELECTION_FORMAT_UNWRAP;

    private final TerminalView terminalView;
    private final TextSelectionHandleView mStartHandle;
    private final TextSelectionHandleView mEndHandle;
    private String mStoredSelectedText;
    private boolean mIsSelectingText = false;
    private long mShowStartTime = System.currentTimeMillis();

    private final int mHandleHeight;
    private final long mDoubleTapTimeoutNanos;
    private final int[] mScratch = new int[2];
    private final SelectionEndpoints mSelectionEndpoints = new SelectionEndpoints();

    /**
     * B1 optimization: cache of the last selection geometry that {@link #render()} actually
     * painted. Repositioning the two drag handles (View.getLocationInWindow +
     * PopupWindow.update through WindowManager) and rebuilding the CAB via
     * ActionMode.invalidate() are synchronous, order-of-magnitude more expensive than the
     * actual terminal render — yet they were re-done on every full repaint (selection forces a
     * full repaint, so this happened on every frame while output streamed under an active
     * selection). When nothing changed we skip all of that work.
     */
    private long mLastRenderRevision = Long.MIN_VALUE;
    private int mLastRenderTopRow = Integer.MIN_VALUE;
    private int mLastRenderColumns = -1;
    private int mLastRenderRows = -1;

    /** True between sending selectionPress and seeing the worker's selection revision. */
    private boolean mPendingPress;
    private long mPendingPressRevision;

    /** Cell of the long press, used to anchor the context menu when nothing is selected. */
    private int mPressColumn;
    private int mPressRow;

    /**
     * True while the active gesture selected nothing (for example a long press on an empty
     * cell). The CAB then offers only paste/more at the press point, with no highlight, handles
     * or copy actions.
     */
    private boolean mEmptySelectionContext;

    private static final int ACTION_MODE_KIND_NONE = 0;
    private static final int ACTION_MODE_KIND_SELECTION = 1;
    private static final int ACTION_MODE_KIND_EMPTY = 2;
    /** Which action set the current ActionMode was created with. */
    private int mActionModeKind = ACTION_MODE_KIND_NONE;

    /** Long-press gesture drag (press/drag/release on the worker). */
    private boolean mGestureActive;
    private boolean mGestureDragActive;
    private float mLastX;
    private float mLastY;
    private boolean mAutoscrollScheduled;
    private static final int LINE_DRAG_NONE = 0;
    private static final int LINE_DRAG_PENDING = 1;
    private static final int LINE_DRAG_ACTIVE = 2;
    private static final int LINE_DRAG_SIDE_NONE = -1;
    /** State of a long press that selected a whole line, before/while it turns into an endpoint drag. */
    private int mLineDragState = LINE_DRAG_NONE;
    private int mLineDragWhich = LINE_DRAG_SIDE_NONE;
    private int mLineDragEdge;
    private float mLinePressAnchorX;
    private float mLinePressAnchorY;

    /** Handle endpoint drag (selectionSetEndpoint on the worker). */
    private boolean mHandleDragActive;
    private int mHandleDragWhich = -1;
    private int mHandleDragColumn;
    private int mHandleDragRow;
    private int mHandleDragEdge;
    private boolean mEndpointAutoscrollScheduled;

    // Scheme colours for the ActionMode (text-selection CAB) bar, pushed in from the host app
    // so this module stays decoupled from com.termux.app.
    private int mActionModeBgColor = 0;
    private int mActionModeTextColor = 0;

    private ActionMode mActionMode;
    public static final int ACTION_COPY = 1;
    public static final int ACTION_PASTE = 2;
    public static final int ACTION_MORE = 3;
    public static final int ACTION_COPY_ONE_LINE = 4;

    private interface SelectionTextCallback {
        void onText(@Nullable String text);
    }

    private final Runnable mPendingPressTimeoutRunnable = new Runnable() {
        @Override
        public void run() {
            if (!mPendingPress) {
                return;
            }
            mPendingPress = false;
            TerminalEmulator emulator = terminalView.mEmulator;
            if (!mIsSelectingText) {
                return;
            }
            if (emulator == null) {
                closeSelection(false);
                terminalView.onTextSelectionVisibilityChanged();
                return;
            }
            mEmptySelectionContext = !emulator.hasSelection();
            ensureActionMode();
            terminalView.invalidate();
        }
    };

    private final Runnable mAutoscrollRunnable = new Runnable() {
        @Override
        public void run() {
            mAutoscrollScheduled = false;
            TerminalEmulator emulator = activeDragEmulator();
            if (emulator == null) {
                return;
            }
            if (mLineDragState == LINE_DRAG_ACTIVE) {
                if (mLineDragEdge == 0) {
                    return;
                }
                updateLineDragEndpoint(emulator, mLastX, mLastY);
                return;
            }
            int direction = emulator.getSelectionAutoscroll();
            if (direction == TerminalLiveState.SELECTION_AUTOSCROLL_NONE) {
                return;
            }
            int columns = emulator.mColumns;
            int rows = emulator.mRows;
            if (columns <= 0 || rows <= 0) {
                return;
            }
            int column = FiniteMath.clamp(terminalView.getColumnForX(mLastX), 0, columns - 1);
            int viewportY = direction == TerminalLiveState.SELECTION_AUTOSCROLL_DOWN
                ? rows - 1 : 0;
            emulator.selectionAutoscrollTick(column, viewportY, mLastX, mLastY, false,
                columns, cellWidthPx(terminalView), gridOffsetXPx(terminalView),
                screenHeightPx(terminalView));
            scheduleAutoscrollTimer();
        }
    };

    private final Runnable mEndpointAutoscrollRunnable = new Runnable() {
        @Override
        public void run() {
            mEndpointAutoscrollScheduled = false;
            if (!mIsSelectingText || !mHandleDragActive) {
                return;
            }
            TextSelectionHandleView handle = mHandleDragWhich == TerminalEmulator.SELECTION_ENDPOINT_START
                ? mStartHandle : mEndHandle;
            if (!handle.isDragging()) {
                mHandleDragActive = false;
                mHandleDragEdge = 0;
                return;
            }
            if (mHandleDragEdge == 0) {
                return;
            }
            TerminalEmulator emulator = terminalView.mEmulator;
            if (emulator == null || !emulator.hasSelection()) {
                mHandleDragEdge = 0;
                mHandleDragActive = false;
                return;
            }
            emulator.setSelectionEndpoint(mHandleDragWhich, mHandleDragColumn, mHandleDragRow,
                mHandleDragEdge);
            scheduleEndpointAutoscrollTimer();
        }
    };

    public TextSelectionCursorController(TerminalView terminalView) {
        this.terminalView = terminalView;
        mStartHandle = new TextSelectionHandleView(terminalView, this, TextSelectionHandleView.LEFT);
        mEndHandle = new TextSelectionHandleView(terminalView, this, TextSelectionHandleView.RIGHT);

        mHandleHeight = Math.max(mStartHandle.getHandleHeight(), mEndHandle.getHandleHeight());
        mDoubleTapTimeoutNanos =
            (long) ViewConfiguration.get(terminalView.getContext()).getDoubleTapTimeout() * 1_000_000L;
    }

    @Override
    public void show(MotionEvent event) {
        TerminalEmulator emulator = terminalView.mEmulator;
        if (emulator == null) {
            return;
        }
        terminalView.getColumnAndRowForRenderedGrid(event, mScratch);
        final int column = mScratch[0];
        final int externalRow = mScratch[1];
        final int columns = emulator.mColumns;
        final int rows = emulator.mRows;
        final int history = emulator.getScreen().getActiveTranscriptRows();
        if (column < 0 || column >= columns
                || externalRow < -history || externalRow > rows - 1) {
            return;
        }

        stopTimers();
        cancelPendingPressTimeout();
        mStartHandle.hide();
        mEndHandle.hide();
        resetRenderTracking();
        mHandleDragActive = false;
        mHandleDragEdge = 0;
        finishActionMode();

        mIsSelectingText = true;
        mShowStartTime = System.currentTimeMillis();
        mGestureActive = true;
        mGestureDragActive = true;
        mLastX = event.getX();
        mLastY = event.getY();
        mPressColumn = column;
        mPressRow = externalRow;
        mEmptySelectionContext = false;
        mActionModeKind = ACTION_MODE_KIND_NONE;
        mPendingPress = true;
        mPendingPressRevision = emulator.getSelectionRevision();

        terminalView.postDelayed(mPendingPressTimeoutRunnable, PENDING_PRESS_TIMEOUT_MS);

        final float cellWidth = terminalView.getVisualCellWidth();
        final double maxDistance = Math.max(1.0, Math.round(cellWidth));
        final int singleClickBehavior = terminalView.mClient != null
            && terminalView.mClient.shouldSelectLineOnLongPress()
            ? TerminalEmulator.SELECTION_BEHAVIOR_LINE
            : TerminalEmulator.SELECTION_BEHAVIOR_WORD;
        resetLineDragState();
        mLineDragState = singleClickBehavior == TerminalEmulator.SELECTION_BEHAVIOR_LINE
            ? LINE_DRAG_PENDING : LINE_DRAG_NONE;
        mLinePressAnchorX = event.getX();
        mLinePressAnchorY = event.getY();
        emulator.selectionPress(column, externalRow, event.getX(), event.getY(),
            true, SystemClock.elapsedRealtimeNanos(), maxDistance, mDoubleTapTimeoutNanos,
            singleClickBehavior,
            TerminalEmulator.SELECTION_BEHAVIOR_LINE,
            TerminalEmulator.SELECTION_BEHAVIOR_OUTPUT);
        terminalView.invalidate();
    }

    @Override
    public boolean hide() {
        if (!isActive()) {
            return false;
        }

        // prevent hide calls right after a show call, like long pressing the down key
        // 300ms seems long enough that it wouldn't cause hide problems if action button
        // is quickly clicked after the show, otherwise decrease it
        if (System.currentTimeMillis() - mShowStartTime < 300) {
            return false;
        }

        closeSelection(true);
        return true;
    }

    /** Close the selection without the post-show guard (external state change). */
    public boolean forceHide() {
        if (!isActive()) {
            return false;
        }
        closeSelection(true);
        return true;
    }

    /**
     * Close the selection UI, optionally clearing the worker selection. Does not notify the
     * host client; callers report the visibility change.
     */
    private void closeSelection(boolean clearWorker) {
        TerminalEmulator emulator = terminalView.mEmulator;
        if (clearWorker && emulator != null) {
            emulator.clearSelection();
        }
        stopTimers();
        cancelPendingPressTimeout();
        clearGestureDragState();
        mPendingPress = false;
        mEmptySelectionContext = false;
        mActionModeKind = ACTION_MODE_KIND_NONE;
        mHandleDragActive = false;
        mHandleDragEdge = 0;
        mStartHandle.hide();
        mEndHandle.hide();
        finishActionMode();
        mIsSelectingText = false;
        resetRenderTracking();
    }

    private void finishActionMode() {
        if (mActionMode != null) {
            ActionMode mode = mActionMode;
            mActionMode = null;
            mode.finish();
        }
    }

    private void resetRenderTracking() {
        mLastRenderRevision = Long.MIN_VALUE;
        mLastRenderTopRow = Integer.MIN_VALUE;
        mLastRenderColumns = -1;
        mLastRenderRows = -1;
    }

    /**
     * Called on the main thread whenever a new worker frame has been applied. Resolves a pending
     * press, closes stale UI when the worker cleared the selection, and updates autoscroll timers.
     *
     * @return true when the active/inactive state changed.
     */
    public boolean onScreenUpdated() {
        TerminalEmulator emulator = terminalView.mEmulator;
        if (emulator == null) {
            return false;
        }
        final long revision = emulator.getSelectionRevision();
        final boolean hasSelection = emulator.hasSelection();
        if (mPendingPress && revision != mPendingPressRevision) {
            mPendingPress = false;
            cancelPendingPressTimeout();
            mEmptySelectionContext = !hasSelection;
        }
        if (!mIsSelectingText) {
            return false;
        }
        if (!mPendingPress) {
            if (hasSelection) {
                mEmptySelectionContext = false;
            } else if (!mEmptySelectionContext) {
                closeSelection(false);
                return true;
            }
            ensureActionMode();
        }
        updateAutoscrollTimer(mGestureDragActive && hasSelection
                && ((mLineDragState == LINE_DRAG_ACTIVE && mLineDragEdge != 0)
                    || emulator.getSelectionAutoscroll() != TerminalLiveState.SELECTION_AUTOSCROLL_NONE));
        return false;
    }

    /**
     * Create the floating CAB only once the worker's press result is known. Showing it earlier
     * makes ActionMode query an empty content rect and flash the window at the view's top-left
     * corner. When a long press selects nothing, the CAB is still anchored at the press cell but
     * omits the copy actions.
     */
    private static boolean hasSelectionEndpoints(TerminalEmulator emulator) {
        return emulator.hasSelection() && emulator.hasSelectionEndpoints();
    }

    @Nullable
    private TerminalEmulator currentEmulator() {
        return terminalView.mEmulator;
    }

    @Nullable
    private TerminalEmulator currentSelectingEmulator(boolean rejectPendingPress) {
        if (!isActive() || (rejectPendingPress && mPendingPress)) {
            return null;
        }
        return currentEmulator();
    }

    /** Reusable resolved selection endpoints in reading order. */
    private static final class SelectionEndpoints {
        int startCol;
        int startRow;
        int endCol;
        int endRow;
    }

    private void resolveSelectionEndpoints(TerminalEmulator emulator,
                                           boolean normalizeRectangle) {
        final int anchorCol = emulator.getSelectionAnchorCol();
        final int anchorRow = emulator.getSelectionAnchorRow();
        final int focusCol = emulator.getSelectionFocusCol();
        final int focusRow = emulator.getSelectionFocusRow();
        final boolean reversed = emulator.isSelectionReversed();
        final SelectionEndpoints endpoints = mSelectionEndpoints;
        endpoints.startCol = reversed ? focusCol : anchorCol;
        endpoints.startRow = reversed ? focusRow : anchorRow;
        endpoints.endCol = reversed ? anchorCol : focusCol;
        endpoints.endRow = reversed ? anchorRow : focusRow;
        if (normalizeRectangle && emulator.isSelectionRectangle()) {
            final int top = Math.min(endpoints.startRow, endpoints.endRow);
            final int bottom = Math.max(endpoints.startRow, endpoints.endRow);
            final int left = Math.min(endpoints.startCol, endpoints.endCol);
            final int right = Math.max(endpoints.startCol, endpoints.endCol);
            endpoints.startRow = top;
            endpoints.endRow = bottom;
            endpoints.startCol = left;
            endpoints.endCol = right;
        }
    }

    private void ensureActionMode() {
        TerminalEmulator emulator = currentSelectingEmulator(true);
        if (emulator == null) {
            return;
        }
        final boolean selectionActions = hasSelectionEndpoints(emulator);
        if (!selectionActions && !mEmptySelectionContext) {
            return;
        }
        final int actionModeKind = selectionActions
            ? ACTION_MODE_KIND_SELECTION : ACTION_MODE_KIND_EMPTY;
        if (mActionMode != null) {
            if (mActionModeKind == actionModeKind) {
                return;
            }
            ActionMode oldMode = mActionMode;
            mActionMode = null;
            oldMode.finish();
        }
        mActionModeKind = actionModeKind;
        setActionModeCallBacks(actionModeKind);
    }

    private void scheduleAutoscrollTimer() {
        if (mAutoscrollScheduled) {
            return;
        }
        mAutoscrollScheduled = true;
        terminalView.postDelayed(mAutoscrollRunnable, AUTOSCROLL_TICK_MS);
    }

    private void cancelAutoscrollTimer() {
        if (!mAutoscrollScheduled) {
            return;
        }
        mAutoscrollScheduled = false;
        terminalView.removeCallbacks(mAutoscrollRunnable);
    }

    private void scheduleEndpointAutoscrollTimer() {
        if (mEndpointAutoscrollScheduled) {
            return;
        }
        mEndpointAutoscrollScheduled = true;
        terminalView.postDelayed(mEndpointAutoscrollRunnable, AUTOSCROLL_TICK_MS);
    }

    private void cancelEndpointAutoscrollTimer() {
        if (!mEndpointAutoscrollScheduled) {
            return;
        }
        mEndpointAutoscrollScheduled = false;
        terminalView.removeCallbacks(mEndpointAutoscrollRunnable);
    }

    private void cancelPendingPressTimeout() {
        terminalView.removeCallbacks(mPendingPressTimeoutRunnable);
    }

    private void stopTimers() {
        cancelAutoscrollTimer();
        cancelEndpointAutoscrollTimer();
    }

    @Override
    public void render() {
        TerminalEmulator emulator = currentSelectingEmulator(true);
        if (emulator == null) {
            return;
        }
        final int topRow = terminalView.getRenderedTopRow();
        final int columns = emulator.mColumns;
        final int rows = emulator.mRows;
        final long revision = emulator.getSelectionRevision();
        if (mLastRenderRevision == revision && mLastRenderTopRow == topRow
                && mLastRenderColumns == columns && mLastRenderRows == rows) {
            return;
        }
        mLastRenderRevision = revision;
        mLastRenderTopRow = topRow;
        mLastRenderColumns = columns;
        mLastRenderRows = rows;

        if (!hasSelectionEndpoints(emulator) || columns <= 0 || rows <= 0) {
            mStartHandle.hide();
            mEndHandle.hide();
            if (mActionMode != null) {
                mActionMode.invalidate();
            }
            return;
        }

        resolveSelectionEndpoints(emulator, true);
        final SelectionEndpoints selection = mSelectionEndpoints;
        final int viewBottomRow = topRow + rows - 1;
        final int clampedStartRow =
            FiniteMath.clamp(selection.startRow, topRow, viewBottomRow);
        final int clampedEndRow =
            FiniteMath.clamp(selection.endRow, topRow, viewBottomRow);
        final int clampedStartCol =
            FiniteMath.clamp(selection.startCol, 0, columns - 1);
        final int clampedEndCol =
            FiniteMath.clamp(selection.endCol + 1, 0, columns);

        mStartHandle.positionAtCursor(clampedStartCol, clampedStartRow, topRow, false);
        mEndHandle.positionAtCursor(clampedEndCol, clampedEndRow, topRow, false);

        if (mActionMode != null) {
            mActionMode.invalidate();
        }
    }

    /** Tint both selection drag handles to the given colour to follow the active colour scheme. */
    public void setHandleColor(int color) {
        mStartHandle.setHandleColor(color);
        mEndHandle.setHandleColor(color);
    }

    /** Set the scheme colours used to tint the ActionMode CAB bar and its title text. */
    public void setActionModeColors(int bgColor, int textColor) {
        mActionModeBgColor = bgColor;
        mActionModeTextColor = textColor;
    }

    public void setActionModeCallBacks() {
        setActionModeCallBacks(ACTION_MODE_KIND_SELECTION);
    }

    private void setActionModeCallBacks(final int actionModeKind) {
        final boolean includeCopyActions =
            actionModeKind == ACTION_MODE_KIND_SELECTION;
        final boolean includeCopy = actionModeKind != ACTION_MODE_KIND_EMPTY;
        final ActionMode.Callback callback = new ActionMode.Callback() {
            @Override
            public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                int show = MenuItem.SHOW_AS_ACTION_IF_ROOM | MenuItem.SHOW_AS_ACTION_WITH_TEXT;

                ClipboardManager clipboard = (ClipboardManager) terminalView.getContext().getSystemService(Context.CLIPBOARD_SERVICE);
                if (includeCopy) {
                    menu.add(Menu.NONE, ACTION_COPY, Menu.NONE, R.string.copy_text).setShowAsAction(show);
                }
                menu.add(Menu.NONE, ACTION_PASTE, Menu.NONE, R.string.paste_text).setEnabled(clipboard != null && clipboard.hasPrimaryClip()).setShowAsAction(show);
                if (includeCopyActions) {
                    menu.add(Menu.NONE, ACTION_COPY_ONE_LINE, Menu.NONE,
                            R.string.copy_text_one_line).setShowAsAction(show);
                }
                menu.add(Menu.NONE, ACTION_MORE, Menu.NONE, R.string.text_selection_more);

                // Tint the ActionMode CAB bar + title to follow the active Termux:Style scheme.
                android.view.View cab = mode.getCustomView();
                if (cab != null) {
                    if (mActionModeBgColor != 0) {
                        cab.setBackgroundColor(mActionModeBgColor);
                    }
                    TextView tv = cab.findViewById(android.R.id.title);
                    if (tv != null && mActionModeTextColor != 0) {
                        tv.setTextColor(mActionModeTextColor);
                    }
                }
                return true;
            }

            @Override
            public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
                return false;
            }

            @Override
            public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
                if (!isActive()) {
                    // Fix issue where the dialog is pressed while being dismissed.
                    return true;
                }

                switch (item.getItemId()) {
                    case ACTION_COPY:
                        copySelectedText(false);
                        break;
                    case ACTION_COPY_ONE_LINE:
                        copySelectedText(true);
                        break;
                    case ACTION_PASTE:
                        terminalView.stopTextSelectionMode();
                        terminalView.mTermSession.onPasteTextFromClipboard();
                        break;
                    case ACTION_MORE:
                        // Store the selected text before MORE was pressed since we are going to
                        // stop selection mode. The worker formats and clears the selection, so
                        // the context menu opens once the text is available.
                        requestSelectionText(text -> {
                            mStoredSelectedText = text;
                            terminalView.stopTextSelectionMode();
                            terminalView.showContextMenu();
                        });
                        break;
                    default: break;
                }

                return true;
            }

            @Override
            public void onDestroyActionMode(ActionMode mode) {
                handleActionModeDestroyed(mode);
            }

        };

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            mActionMode = terminalView.startActionMode(callback);
            return;
        }

        //noinspection NewApi
        mActionMode = terminalView.startActionMode(new ActionMode.Callback2() {
            @Override
            public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                return callback.onCreateActionMode(mode, menu);
            }

            @Override
            public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
                return callback.onPrepareActionMode(mode, menu);
            }

            @Override
            public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
                return callback.onActionItemClicked(mode, item);
            }

            @Override
            public void onDestroyActionMode(ActionMode mode) {
                handleActionModeDestroyed(mode);
            }

            @Override
            public void onGetContentRect(ActionMode mode, View view, Rect outRect) {
                // The view owns the visual grid mapping (natural centring or stretched fill), so
                // the selection rectangle must use the same cell-to-pixel conversion as the
                // renderer, including any elastic over-drag.
                TerminalEmulator emulator = currentEmulator();
                if (emulator == null) {
                    outRect.setEmpty();
                    return;
                }
                if (!hasSelectionEndpoints(emulator)) {
                    if (!mEmptySelectionContext) {
                        outRect.setEmpty();
                        return;
                    }
                    fillCellContentRect(emulator, mPressColumn, mPressRow, outRect);
                    return;
                }
                final int topRow = terminalView.getRenderedTopRow();
                resolveSelectionEndpoints(emulator, false);
                final SelectionEndpoints selection = mSelectionEndpoints;
                final int topSelRow = Math.min(selection.startRow, selection.endRow);
                final int bottomSelRow = Math.max(selection.startRow, selection.endRow);
                int x1 = terminalView.getPointX(selection.startCol);
                int x2 = terminalView.getPointX(selection.endCol);
                int y1 = terminalView.getPointYForTopRow(topSelRow, topRow);
                int y2 = terminalView.getPointYForTopRow(bottomSelRow + 1, topRow);

                if (x1 > x2) {
                    int tmp = x1;
                    x1 = x2;
                    x2 = tmp;
                }

                int terminalBottom = terminalView.getBottom();
                int top = y1 + mHandleHeight;
                int bottom = y2 + mHandleHeight;
                if (top > terminalBottom) {
                    top = terminalBottom;
                }
                if (bottom > terminalBottom) {
                    bottom = terminalBottom;
                }

                outRect.set(x1, top, x2, bottom);
            }
        }, ActionMode.TYPE_FLOATING);
    }

    /** Clean up when the framework dismisses the CAB (for example back or a tap outside). */
    private void handleActionModeDestroyed(ActionMode mode) {
        if (mActionMode != mode) {
            return;
        }
        mActionMode = null;
        if (!mIsSelectingText) {
            return;
        }
        closeSelection(true);
        terminalView.onTextSelectionVisibilityChanged();
    }

    /** Anchor a context-only CAB at a single terminal cell. */
    private void fillCellContentRect(TerminalEmulator emulator, int column, int externalRow,
                                     Rect outRect) {
        final int columns = emulator.mColumns;
        final int rows = emulator.mRows;
        if (columns <= 0 || rows <= 0) {
            outRect.setEmpty();
            return;
        }
        final int topRow = terminalView.getRenderedTopRow();
        final int cellColumn = FiniteMath.clamp(column, 0, columns - 1);
        final int cellRow = FiniteMath.clamp(externalRow, topRow, topRow + rows - 1);
        final int x1 = terminalView.getPointX(cellColumn);
        final int x2 = terminalView.getPointX(cellColumn + 1);
        final int terminalBottom = terminalView.getBottom();
        final int top = Math.min(
            terminalView.getPointYForTopRow(cellRow, topRow), terminalBottom);
        final int bottom = Math.min(
            terminalView.getPointYForTopRow(cellRow + 1, topRow), terminalBottom);
        outRect.set(x1, top, x2, bottom);
    }

    /**
     * A line selection made by a long press keeps its line while the finger stays still. Once the
     * finger really drags, the endpoint on the drag side follows the finger while the opposite
     * endpoint stays at the original line boundary.
     */
    private boolean handleLineDrag(TerminalEmulator emulator, float xpos, float ypos) {
        if (mLineDragState == LINE_DRAG_NONE) {
            return false;
        }
        if (mLineDragState == LINE_DRAG_PENDING) {
            final float dx = xpos - mLinePressAnchorX;
            final float dy = ypos - mLinePressAnchorY;
            final int slop = ViewConfiguration.get(terminalView.getContext()).getScaledTouchSlop();
            if (dx * dx + dy * dy < (float) slop * slop) {
                return false;
            }
            mLineDragState = LINE_DRAG_ACTIVE;
        }
        updateLineDragEndpoint(emulator, xpos, ypos);
        return true;
    }

    private void updateLineDragEndpoint(TerminalEmulator emulator, float xpos, float ypos) {
        final int columns = emulator.mColumns;
        final int rows = emulator.mRows;
        if (columns <= 0 || rows <= 0) {
            return;
        }
        final int column = FiniteMath.clamp(terminalView.getColumnForX(xpos), 0, columns - 1);
        final int externalRow = terminalView.getExternalRowForY(ypos);
        final boolean beforePress = externalRow < mPressRow
            || (externalRow == mPressRow && column < mPressColumn);
        final int which = beforePress
            ? TerminalEmulator.SELECTION_ENDPOINT_START
            : TerminalEmulator.SELECTION_ENDPOINT_END;
        if (which != mLineDragWhich) {
            if (mLineDragWhich != LINE_DRAG_SIDE_NONE) {
                // Restore the original line bounds before anchoring the other side, like the
                // normal (non-line) drag recalculates its selection from the press each time.
                restoreLineSelection(emulator);
            }
            mLineDragWhich = which;
        }
        final int viewportRow = externalRow - terminalView.getRenderedTopRow();
        final int edge = viewportRow < 0 ? -1 : (viewportRow >= rows ? 1 : 0);
        mLineDragEdge = edge;
        emulator.setSelectionEndpoint(which, column, externalRow, edge);
        updateAutoscrollTimer(edge != 0);
    }

    private void updateAutoscrollTimer(boolean enabled) {
        if (enabled) {
            scheduleAutoscrollTimer();
        } else {
            cancelAutoscrollTimer();
        }
    }

    private void restoreLineSelection(TerminalEmulator emulator) {
        final float cellWidth = terminalView.getVisualCellWidth();
        final double maxDistance = Math.max(1.0, Math.round(cellWidth));
        emulator.selectionPress(mPressColumn, mPressRow,
            mLinePressAnchorX, mLinePressAnchorY,
            false, 0L, maxDistance, mDoubleTapTimeoutNanos,
            TerminalEmulator.SELECTION_BEHAVIOR_LINE,
            TerminalEmulator.SELECTION_BEHAVIOR_LINE,
            TerminalEmulator.SELECTION_BEHAVIOR_OUTPUT);
    }

    /**
     * Attach the long-press drag to the finger. The press was already sent by {@link #show}.
     */
    public void moveLongPressHandleDrag(MotionEvent event) {
        TerminalEmulator emulator = activeDragEmulator();
        if (emulator == null) {
            return;
        }
        mLastX = event.getX();
        mLastY = event.getY();
        if (!sendGestureDrag(emulator, mLastX, mLastY)) {
            return;
        }
        terminalView.invalidate();
    }

    @Nullable
    private TerminalEmulator activeDragEmulator() {
        if (!mIsSelectingText || !mGestureDragActive) {
            return null;
        }
        return terminalView.mEmulator;
    }

    private boolean sendGestureDrag(TerminalEmulator emulator, float xpos, float ypos) {
        final int columns = emulator.mColumns;
        final int rows = emulator.mRows;
        if (columns <= 0 || rows <= 0) {
            return false;
        }
        if (handleLineDrag(emulator, xpos, ypos)) {
            return true;
        }
        final int topRow = terminalView.getRenderedTopRow();
        final int rawColumn = terminalView.getColumnForX(xpos);
        final int viewportRow = terminalView.getExternalRowForY(ypos) - topRow;
        final int column = FiniteMath.clamp(rawColumn, 0, columns - 1);
        final int history = emulator.getScreen().getActiveTranscriptRows();
        final int externalRow = FiniteMath.clamp(topRow + FiniteMath.clamp(viewportRow, 0, rows - 1),
            -history, rows - 1);
        emulator.selectionDrag(column, externalRow, xpos, ypos, false,
            columns, cellWidthPx(terminalView), gridOffsetXPx(terminalView),
            screenHeightPx(terminalView));
        return true;
    }

    /** Finish the long-press drag on finger up: final drag, then release. */
    public void endLongPressGesture(MotionEvent event) {
        TerminalEmulator emulator = currentSelectingEmulator(false);
        if (emulator == null) {
            return;
        }
        if (mGestureDragActive) {
            mLastX = event.getX();
            mLastY = event.getY();
            sendGestureDrag(emulator, mLastX, mLastY);
            final int columns = emulator.mColumns;
            final int rows = emulator.mRows;
            final int history = emulator.getScreen().getActiveTranscriptRows();
            terminalView.getColumnAndRowForRenderedGrid(event, mScratch);
            final int column = mScratch[0];
            final int externalRow = mScratch[1];
            final boolean hasPin = column >= 0 && column < columns
                && externalRow >= -history && externalRow <= rows - 1;
            emulator.selectionRelease(hasPin, column, externalRow);
        }
        resetLineDragState();
        mGestureDragActive = false;
        mGestureActive = false;
        cancelAutoscrollTimer();
    }

    private void clearGestureDragState() {
        mGestureActive = false;
        mGestureDragActive = false;
        resetLineDragState();
    }

    /** Clear the line-specific long-press drag state on every gesture/selection exit. */
    private void resetLineDragState() {
        mLineDragState = LINE_DRAG_NONE;
        mLineDragWhich = LINE_DRAG_SIDE_NONE;
        mLineDragEdge = 0;
    }

    /** Cancel an in-flight long-press gesture (parent intercept / multi-touch / detach). */
    public void cancelLongPressDrag() {
        cancelAutoscrollTimer();
        TerminalEmulator emulator = terminalView.mEmulator;
        boolean hadGesture = mGestureActive || mGestureDragActive;
        if (emulator != null && hadGesture) {
            emulator.clearSelection();
        }
        clearGestureDragState();
        if (hadGesture && mIsSelectingText) {
            closeSelection(false);
            terminalView.onTextSelectionVisibilityChanged();
        }
    }

    @Override
    public void onHandleDragStarted(TextSelectionHandleView handle) {
        if (!mIsSelectingText) {
            return;
        }
        TerminalEmulator emulator = terminalView.mEmulator;
        if (emulator == null || !emulator.hasSelection()) {
            return;
        }
        cancelEndpointAutoscrollTimer();
        emulator.resetSelectionGesture();
        mHandleDragActive = true;
        mHandleDragWhich = handle == mStartHandle
            ? TerminalEmulator.SELECTION_ENDPOINT_START
            : TerminalEmulator.SELECTION_ENDPOINT_END;
        mHandleDragEdge = 0;
    }

    @Override
    public void updatePosition(TextSelectionHandleView handle, int x, int y) {
        TerminalEmulator emulator = terminalView.mEmulator;
        if (emulator == null || !emulator.hasSelection()) {
            return;
        }
        if (!mHandleDragActive) {
            mHandleDragActive = true;
            emulator.resetSelectionGesture();
        }
        final int which = handle == mStartHandle
            ? TerminalEmulator.SELECTION_ENDPOINT_START
            : TerminalEmulator.SELECTION_ENDPOINT_END;
        final int column = terminalView.getColumnForX(x);
        final int externalRow = terminalView.getExternalRowForY(y);
        final int topRow = terminalView.getRenderedTopRow();
        final int viewportRow = externalRow - topRow;
        final int rows = emulator.mRows;
        final int edge = viewportRow < 0 ? -1 : (viewportRow >= rows ? 1 : 0);

        mHandleDragWhich = which;
        mHandleDragColumn = column;
        mHandleDragRow = externalRow;
        mHandleDragEdge = edge;

        emulator.setSelectionEndpoint(which, column, externalRow, edge);
        if (edge != 0) {
            scheduleEndpointAutoscrollTimer();
        } else {
            cancelEndpointAutoscrollTimer();
        }
        terminalView.invalidate();
    }

    @Override
    public void onHandleDragStopped(TextSelectionHandleView handle) {
        if (mHandleDragActive) {
            mHandleDragActive = false;
            mHandleDragEdge = 0;
        }
        cancelEndpointAutoscrollTimer();
    }

    @Override
    public void onTouchModeChanged(boolean isInTouchMode) {
        if (!isInTouchMode) {
            terminalView.stopTextSelectionMode();
        }
    }

    @Override
    public void onDetached() {
        stopTimers();
        cancelPendingPressTimeout();
        if (isActive()) {
            closeSelection(true);
        }
    }

    @Override
    public boolean isActive() {
        return mIsSelectingText;
    }

    private void copySelectedText(boolean oneLine) {
        requestSelectionText(text -> {
            if (text != null) {
                String selectedText = oneLine ? joinLinesIntoOneLine(text) : text;
                if (!selectedText.isEmpty()) {
                    terminalView.mTermSession.onCopyTextToClipboard(selectedText);
                }
            }
            terminalView.stopTextSelectionMode();
        });
    }

    private void requestSelectionText(SelectionTextCallback callback) {
        final TerminalEmulator emulator = terminalView.mEmulator;
        if (emulator == null) {
            callback.onText(null);
            return;
        }
        TerminalFuture<String> future;
        try {
            future = emulator.requestSelectionText(SELECTION_FORMAT_FLAGS);
        } catch (RuntimeException error) {
            callback.onText(null);
            return;
        }
        future.whenComplete((text, error) -> {
            final String result = error != null ? null : text;
            if (Looper.myLooper() == Looper.getMainLooper()) {
                callback.onText(result);
            } else {
                terminalView.post(() -> callback.onText(result));
            }
        });
    }

    private static boolean isLineBreak(char c) {
        return c == '\n' || c == '\r';
    }

    private static boolean needsCollapsedSpace(boolean hasSpace, int outLength, int index, int length) {
        return hasSpace && outLength > 0 && index < length;
    }

    /**
     * Join a terminal selection into a single line.
     *
     * <p>A line break is removed. When spaces/tabs sit next to the break, the whole run collapses
     * to one space; a bare newline becomes nothing, so words are never glued together by an
     * inserted space. Ordinary runs of spaces elsewhere are left as they were. Whitespace at the
     * start and end of the resulting line is trimmed.</p>
     */
    static String joinLinesIntoOneLine(@Nullable String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        final int length = text.length();
        final StringBuilder out = new StringBuilder(length);
        int i = 0;
        while (i < length) {
            final char c = text.charAt(i);
            if (!Character.isWhitespace(c)) {
                out.append(c);
                i++;
                continue;
            }
            final int start = i;
            boolean hasLineBreak = false;
            boolean hasSpace = false;
            while (i < length && Character.isWhitespace(text.charAt(i))) {
                final char whitespace = text.charAt(i);
                if (isLineBreak(whitespace)) {
                    hasLineBreak = true;
                } else {
                    hasSpace = true;
                }
                i++;
            }
            if (hasLineBreak) {
                // Only keep a space when the selection actually had one around the break.
                if (needsCollapsedSpace(hasSpace, out.length(), i, length)) {
                    out.append(' ');
                }
            } else {
                out.append(text, start, i);
            }
        }
        return out.toString().trim();
    }

    /** Get the selected text stored before "MORE" button was pressed on the context menu. */
    @Nullable
    public String getStoredSelectedText() {
        return mStoredSelectedText;
    }

    /** Unset the selected text stored before "MORE" button was pressed on the context menu. */
    public void unsetStoredSelectedText() {
        mStoredSelectedText = null;
    }

    public ActionMode getActionMode() {
        return mActionMode;
    }

    private static int cellWidthPx(TerminalView view) {
        return Math.max(1, Math.round(view.getVisualCellWidth()));
    }

    private static int gridOffsetXPx(TerminalView view) {
        return Math.max(0, Math.round(view.getGridOffsetX()));
    }

    private static int screenHeightPx(TerminalView view) {
        return Math.max(1, view.getHeight());
    }
}
