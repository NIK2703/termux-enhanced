package com.termux.view.textselection;

import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Rect;
import android.os.Build;
import android.view.ActionMode;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.TextView;

import androidx.annotation.Nullable;

import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalRow;
import com.termux.terminal.WcWidth;
import com.termux.view.R;
import com.termux.view.TerminalView;

public class TextSelectionCursorController implements CursorController {

    private final TerminalView terminalView;
    private final TextSelectionHandleView mStartHandle;
    private final TextSelectionHandleView mEndHandle;
    private String mStoredSelectedText;
    private boolean mIsSelectingText = false;
    private long mShowStartTime = System.currentTimeMillis();

    private final int mHandleHeight;
    private final float mLongPressDragSlopSq;
    private int mSelX1 = -1;
    private int mSelX2 = -1;
    private int mSelY1 = -1;
    private int mSelY2 = -1;

    /**
     * B1 optimization: cache of the last selection geometry that {@link #render()} actually
     * painted. Repositioning the two drag handles (View.getLocationInWindow +
     * PopupWindow.update through WindowManager) and rebuilding the CAB via
     * ActionMode.invalidate() are synchronous, order-of-magnitude more expensive than the
     * actual terminal render — yet they were re-done on every full repaint (selection forces a
     * full repaint, so this happened on every frame while output streamed under an active
     * selection). When nothing changed we skip all of that work.
     */
    private int mLastRenderX1 = -2;
    private int mLastRenderY1 = -2;
    private int mLastRenderX2 = -2;
    private int mLastRenderY2 = -2;
    private int mLastRenderTopRow = -2;

    // Scheme colours for the ActionMode (text-selection CAB) bar, pushed in from the host app
    // so this module stays decoupled from com.termux.app.
    private int mActionModeBgColor = 0;
    private int mActionModeTextColor = 0;

    private ActionMode mActionMode;
    public static final int ACTION_COPY = 1;
    public static final int ACTION_PASTE = 2;
    public static final int ACTION_MORE = 3;
    public static final int ACTION_COPY_ONE_LINE = 4;

    public TextSelectionCursorController(TerminalView terminalView) {
        this.terminalView = terminalView;
        mStartHandle = new TextSelectionHandleView(terminalView, this, TextSelectionHandleView.LEFT);
        mEndHandle = new TextSelectionHandleView(terminalView, this, TextSelectionHandleView.RIGHT);

        mHandleHeight = Math.max(mStartHandle.getHandleHeight(), mEndHandle.getHandleHeight());
        final int touchSlop = ViewConfiguration.get(terminalView.getContext()).getScaledTouchSlop();
        mLongPressDragSlopSq = (float) touchSlop * touchSlop;
    }

    @Override
    public void show(MotionEvent event) {
        setInitialTextSelectionPosition(event);
        mStartHandle.positionAtCursor(mSelX1, mSelY1, true);
        mEndHandle.positionAtCursor(mSelX2 + 1, mSelY2, true);

        setActionModeCallBacks();
        mShowStartTime = System.currentTimeMillis();
        mIsSelectingText = true;
    }

    @Override
    public boolean hide() {
        if (!isActive()) {
            return false;
        }
        endLongPressHandleDrag();

        // prevent hide calls right after a show call, like long pressing the down key
        // 300ms seems long enough that it wouldn't cause hide problems if action button
        // is quickly clicked after the show, otherwise decrease it
        if (System.currentTimeMillis() - mShowStartTime < 300) {
            return false;
        }

        mStartHandle.hide();
        mEndHandle.hide();

        if (mActionMode != null) {
            // This will hide the TextSelectionCursorController
            mActionMode.finish();
        }

        mSelX1 = -1;
        mSelY1 = -1;
        mSelX2 = -1;
        mSelY2 = -1;
        mIsSelectingText = false;

        return true;
    }

    @Override
    public void render() {
        if (!isActive()) {
            return;
        }

        // B1: short-circuit when neither the selection nor the scroll offset moved.
        final int topRow = terminalView.getTopRow();
        if (mSelX1 == mLastRenderX1 && mSelY1 == mLastRenderY1
                && mSelX2 == mLastRenderX2 && mSelY2 == mLastRenderY2
                && topRow == mLastRenderTopRow) {
            return;
        }
        mLastRenderX1 = mSelX1;
        mLastRenderY1 = mSelY1;
        mLastRenderX2 = mSelX2;
        mLastRenderY2 = mSelY2;
        mLastRenderTopRow = topRow;

        mStartHandle.positionAtCursor(mSelX1, mSelY1, false);
        mEndHandle.positionAtCursor(mSelX2 + 1, mSelY2, false);

        if (mActionMode != null) {
            mActionMode.invalidate();
        }
    }

    public void setInitialTextSelectionPosition(MotionEvent event) {
        int[] columnAndRow = terminalView.getColumnAndRow(event, true);
        mSelX1 = columnAndRow[0];
        mSelX2 = columnAndRow[0];
        mSelY1 = columnAndRow[1];
        mSelY2 = columnAndRow[1];

        TerminalBuffer screen = terminalView.mEmulator.getScreen();
        if (!" ".equals(screen.getSelectedText(mSelX1, mSelY1, mSelX1, mSelY1))) {
            // Selecting something other than whitespace. Expand to word.
            while (mSelX1 > 0 && !"".equals(screen.getSelectedText(mSelX1 - 1, mSelY1, mSelX1 - 1, mSelY1))) {
                mSelX1--;
            }
            while (mSelX2 < terminalView.mEmulator.mColumns - 1 && !"".equals(screen.getSelectedText(mSelX2 + 1, mSelY1, mSelX2 + 1, mSelY1))) {
                mSelX2++;
            }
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
        final ActionMode.Callback callback = new ActionMode.Callback() {
            @Override
            public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                int show = MenuItem.SHOW_AS_ACTION_IF_ROOM | MenuItem.SHOW_AS_ACTION_WITH_TEXT;

                ClipboardManager clipboard = (ClipboardManager) terminalView.getContext().getSystemService(Context.CLIPBOARD_SERVICE);
                menu.add(Menu.NONE, ACTION_COPY, Menu.NONE, R.string.copy_text).setShowAsAction(show);
                menu.add(Menu.NONE, ACTION_PASTE, Menu.NONE, R.string.paste_text).setEnabled(clipboard != null && clipboard.hasPrimaryClip()).setShowAsAction(show);
                menu.add(Menu.NONE, ACTION_COPY_ONE_LINE, Menu.NONE,
                        R.string.copy_text_one_line).setShowAsAction(show);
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
                        // We first store the selected text in case TerminalViewClient needs the
                        // selected text before MORE button was pressed since we are going to
                        // stop selection mode
                        mStoredSelectedText = getSelectedText();
                        // The text selection needs to be stopped before showing context menu,
                        // otherwise handles will show above popup
                        terminalView.stopTextSelectionMode();
                        terminalView.showContextMenu();
                        break;
                    default: break;
                }

                return true;
            }

            @Override
            public void onDestroyActionMode(ActionMode mode) {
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
                return false;
            }

            @Override
            public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
                return callback.onActionItemClicked(mode, item);
            }

            @Override
            public void onDestroyActionMode(ActionMode mode) {
                // Ignore.
            }

            @Override
            public void onGetContentRect(ActionMode mode, View view, Rect outRect) {
                // The view owns the visual grid mapping (natural centring or stretched fill), so
                // the selection rectangle must use the same cell-to-pixel conversion as the
                // renderer, including any elastic over-drag.
                int x1 = terminalView.getPointX(mSelX1);
                int x2 = terminalView.getPointX(mSelX2);
                int y1 = terminalView.getPointY(mSelY1 - 1);
                int y2 = terminalView.getPointY(mSelY2 + 1);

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

    private static final int LONG_PRESS_DRAG_TARGET_NONE = 0;
    private static final int LONG_PRESS_DRAG_TARGET_START = 1;
    private static final int LONG_PRESS_DRAG_TARGET_END = 2;
    private boolean mLongPressDragActive;
    private int mLongPressDragTarget = LONG_PRESS_DRAG_TARGET_NONE;
    private float mLongPressDragAnchorX;
    private float mLongPressDragAnchorY;
    private int mLongPressInitX1;
    private int mLongPressInitY1;
    private int mLongPressInitX2;
    private int mLongPressInitY2;

    /**
     * Arms a handle drag from the finger that began a long press on the terminal rather than
     * from a touch on a handle. The handle is chosen on the first movement: left/up drags the
     * start handle, right/down drags the end handle.
     */
    public void beginLongPressHandleDrag(MotionEvent event) {
        endLongPressHandleDrag();
        if (!isActive()) {
            return;
        }
        mLongPressDragActive = true;
        mLongPressDragTarget = LONG_PRESS_DRAG_TARGET_NONE;
        mLongPressDragAnchorX = event.getX();
        mLongPressDragAnchorY = event.getY();
        mLongPressInitX1 = mSelX1;
        mLongPressInitY1 = mSelY1;
        mLongPressInitX2 = mSelX2;
        mLongPressInitY2 = mSelY2;
    }

    /** Attach the selected handle directly to the finger and move the selection with it. */
    public void moveLongPressHandleDrag(MotionEvent event) {
        if (!isActive() || !mLongPressDragActive) {
            return;
        }

        int target = mLongPressDragTarget;
        if (target == LONG_PRESS_DRAG_TARGET_NONE) {
            final float dx = event.getX() - mLongPressDragAnchorX;
            final float dy = event.getY() - mLongPressDragAnchorY;
            // Keep the handles on the word selected by the long press until the finger really
            // moves; sub-slop jitter must not pull a handle away from its initial position.
            if (dx * dx + dy * dy <= mLongPressDragSlopSq) {
                return;
            }
            target = dx < 0f || dy < 0f
                ? LONG_PRESS_DRAG_TARGET_START : LONG_PRESS_DRAG_TARGET_END;
        }

        final TerminalBuffer screen = terminalView.mEmulator.getScreen();
        final int scrollRows = screen.getActiveRows() - terminalView.mEmulator.mRows;
        final int selX = clampSelectionColumn(terminalView.getCursorX(event.getX()));
        final int selY = clampSelectionRow(terminalView.getCursorY(event.getY()), scrollRows);

        // Crossing the initial selection's line or its outer edges hands the drag to the
        // opposite handle: the old handle returns to where it started and the new one attaches
        // under the finger. This mirrors normal text selection: rows above grow the start,
        // rows below grow the end, and on the initial row the two outer edges split them.
        if (target == LONG_PRESS_DRAG_TARGET_END
                && (selY < mLongPressInitY1
                    || (selY == mLongPressInitY1 && selX < mLongPressInitX1))) {
            target = LONG_PRESS_DRAG_TARGET_START;
        } else if (target == LONG_PRESS_DRAG_TARGET_START
                && (selY > mLongPressInitY2
                    || (selY == mLongPressInitY2 && selX > mLongPressInitX2))) {
            target = LONG_PRESS_DRAG_TARGET_END;
        }

        if (target != mLongPressDragTarget) {
            setLongPressDragTarget(target);
        }
        final TextSelectionHandleView handle =
            target == LONG_PRESS_DRAG_TARGET_START ? mStartHandle : mEndHandle;
        handle.dragExternalTo(event);
    }

    /**
     * Selects the handle that follows the finger. The other handle is restored to the
     * selection the long press started with, so switching sides does not leave stale bounds.
     */
    private void setLongPressDragTarget(int target) {
        if (mLongPressDragTarget == LONG_PRESS_DRAG_TARGET_START) {
            mStartHandle.stopExternalDrag();
        } else if (mLongPressDragTarget == LONG_PRESS_DRAG_TARGET_END) {
            mEndHandle.stopExternalDrag();
        }
        mLongPressDragTarget = target;
        if (target == LONG_PRESS_DRAG_TARGET_START) {
            mSelX2 = mLongPressInitX2;
            mSelY2 = mLongPressInitY2;
            mStartHandle.startExternalDrag();
        } else if (target == LONG_PRESS_DRAG_TARGET_END) {
            mSelX1 = mLongPressInitX1;
            mSelY1 = mLongPressInitY1;
            mEndHandle.startExternalDrag();
        }
    }

    /** Finish the synthetic long-press handle drag. */
    public void endLongPressHandleDrag() {
        if (!mLongPressDragActive) {
            return;
        }
        if (mLongPressDragTarget == LONG_PRESS_DRAG_TARGET_START) {
            mStartHandle.stopExternalDrag();
        } else if (mLongPressDragTarget == LONG_PRESS_DRAG_TARGET_END) {
            mEndHandle.stopExternalDrag();
        }
        mLongPressDragActive = false;
        mLongPressDragTarget = LONG_PRESS_DRAG_TARGET_NONE;
    }

    @Override
    public void updatePosition(TextSelectionHandleView handle, int x, int y) {
        TerminalBuffer screen = terminalView.mEmulator.getScreen();
        final int scrollRows = screen.getActiveRows() - terminalView.mEmulator.mRows;
        if (handle == mStartHandle) {
            updateHandlePosition(screen, scrollRows, true, x, y);
        } else {
            updateHandlePosition(screen, scrollRows, false, x, y);
        }

        terminalView.invalidate();
    }

    private void updateStartHandle(int selX, int selY) {
        if (selY > mSelY2) {
            selY = mSelY2;
        }
        if (selY == mSelY2 && selX > mSelX2) {
            selX = mSelX2;
        }
        mSelX1 = selX;
        mSelY1 = selY;
    }

    private void updateEndHandle(int selX, int selY) {
        if (selY < mSelY1) {
            selY = mSelY1;
        }
        if (selY == mSelY1 && selX < mSelX1) {
            selX = mSelX1;
        }
        mSelX2 = selX;
        mSelY2 = selY;
    }

    private int clampSelectionColumn(int selX) {
        return selX < 0 ? 0 : selX;
    }

    private int clampSelectionRow(int selY, int scrollRows) {
        if (selY < -scrollRows) {
            return -scrollRows;
        }
        if (selY > terminalView.mEmulator.mRows - 1) {
            return terminalView.mEmulator.mRows - 1;
        }
        return selY;
    }

    private void updateHandlePosition(TerminalBuffer screen, int scrollRows, boolean isStart, int x, int y) {
        int selX = clampSelectionColumn(terminalView.getCursorX(x));
        int selY = clampSelectionRow(terminalView.getCursorY(y), scrollRows);

        if (isStart) {
            updateStartHandle(selX, selY);
        } else {
            updateEndHandle(selX, selY);
        }

        autoScrollForHandle(selY, scrollRows);

        if (isStart) {
            mSelX1 = getValidCurX(screen, mSelY1, mSelX1);
        } else {
            mSelX2 = getValidCurX(screen, mSelY2, mSelX2);
        }
    }

    private void autoScrollForHandle(int selY, int scrollRows) {
        if (terminalView.mEmulator.isAlternateBufferActive()) {
            return;
        }

        int topRow = terminalView.getTopRow();

        if (selY <= topRow) {
            topRow--;
            if (topRow < -scrollRows) {
                topRow = -scrollRows;
            }
        } else if (selY >= topRow + terminalView.mEmulator.mRows) {
            topRow++;
            if (topRow > 0) {
                topRow = 0;
            }
        }

        terminalView.setTopRow(topRow);
    }

    private int getValidCurX(TerminalBuffer screen, int cy, int cx) {
        // B5: walk the row's char[] directly instead of building a String via getSelectedText(),
        // which allocated a StringBuilder plus a new String on every ACTION_MOVE during a drag.
        // The column range and trailing-space trim mirror getSelectedText(0, cy, cx, cy) exactly,
        // and the width loop below is the original snap logic (unchanged semantics, wide + combining).
        final int columns = terminalView.mEmulator.mColumns;
        final TerminalRow lineObject = screen.getLineOrBlank(cy);
        final char[] line = lineObject.mText;
        final int charsUsed = lineObject.getSpaceUsed();

        final int x1Index = lineObject.findStartOfColumn(0);
        final int x2Index = endIndexForColumn(lineObject, cx, columns, charsUsed);
        final int lastPrinting = lastPrintingIndex(line, x1Index, x2Index);
        if (lastPrinting == -1) {
            return cx;
        }
        final int snapped = snappedColumn(line, x1Index, lastPrinting + 1, cx);
        return snapped == -1 ? cx : snapped;
    }

    /** End char index of the column range that the selection may snap over. */
    private static int endIndexForColumn(TerminalRow lineObject, int cx, int columns, int charsUsed) {
        final int x2 = Math.min(cx + 1, columns);
        int x2Index = (x2 < columns) ? lineObject.findStartOfColumn(x2) : charsUsed;
        if (x2Index == lineObject.findStartOfColumn(0)) {
            x2Index = lineObject.findStartOfColumn(x2 + 1);
        }
        return x2Index;
    }

    private static int lastPrintingIndex(char[] line, int from, int to) {
        int lastPrinting = -1;
        for (int i = from; i < to; i++) {
            if (line[i] != ' ') {
                lastPrinting = i;
            }
        }
        return lastPrinting;
    }

    /** @return the column the x coordinate snaps to, or {@code -1} when nothing changed. */
    private static int snappedColumn(char[] line, int from, int end, int cx) {
        int col = 0;
        for (int i = from; i < end; ) {
            char ch1 = line[i];
            if (ch1 == 0) {
                return -1;
            }

            int wc;
            int step;
            if (Character.isHighSurrogate(ch1) && i + 1 < end) {
                char ch2 = line[i + 1];
                wc = WcWidth.width(Character.toCodePoint(ch1, ch2));
                step = 2;
            } else {
                wc = WcWidth.width(ch1);
                step = 1;
            }

            final int cend = col + wc;
            if (cx > col && cx < cend) {
                return cend;
            }
            if (cend == col) {
                return col;
            }
            col = cend;
            i += step;
        }
        return -1;
    }

    public void decrementYTextSelectionCursors(int decrement) {
        mSelY1 -= decrement;
        mSelY2 -= decrement;
    }

    public void onTouchModeChanged(boolean isInTouchMode) {
        if (!isInTouchMode) {
            terminalView.stopTextSelectionMode();
        }
    }

    @Override
    public void onDetached() {
    }

    @Override
    public boolean isActive() {
        return mIsSelectingText;
    }

    public void getSelectors(int[] sel) {
        if (sel == null || sel.length != 4) {
            return;
        }

        sel[0] = mSelY1;
        sel[1] = mSelY2;
        sel[2] = mSelX1;
        sel[3] = mSelX2;
    }

    private void copySelectedText(boolean oneLine) {
        String selectedText = getSelectedText();
        if (oneLine) {
            selectedText = joinLinesIntoOneLine(selectedText);
        }
        terminalView.mTermSession.onCopyTextToClipboard(selectedText);
        terminalView.stopTextSelectionMode();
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

    /** Get the currently selected text. */
    public String getSelectedText() {
        return terminalView.mEmulator.getSelectedText(mSelX1, mSelY1, mSelX2, mSelY2);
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
}
