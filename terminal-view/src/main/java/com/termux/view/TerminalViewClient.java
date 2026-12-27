package com.termux.view;

import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.terminal.TerminalSession;

/**
 * The interface for communication between {@link TerminalView} and its client. It allows for getting
 * various  configuration options from the client and for sending back data to the client like logs,
 * key events, both hardware and IME (which makes it different from that available with
 * {@link View#setOnKeyListener(View.OnKeyListener)}, etc. It must be set for the
 * {@link TerminalView} through {@link TerminalView#setTerminalViewClient(TerminalViewClient)}.
 */
public interface TerminalViewClient {

    /**
     * Callback function on scale events according to {@link ScaleGestureDetector#getScaleFactor()}.
     */
    float onScale(float scale);

    /**
     * Called when the user interacts with the terminal: releases a touch that did not become a
     * pager swipe, sends a key or a code point through the input connection or extra keys, or
     * scrolls the scrollback. Output, saved-position restores and layout changes do not count.
     */
    default void onUserInteraction() {}



    /**
     * On a single tap on the terminal if terminal mouse reporting not enabled.
     *
     * @return {@code true} if the tap was consumed (for example, a link was opened), in which
     *         case prompt click handling must not run.
     */
    boolean onSingleTapUp(MotionEvent e);

    /**
     * Called after a double tap completes, once the second tap's regular action has been
     * delivered.
     *
     * @return {@code true} if the double tap was handled.
     */
    boolean onDoubleTap(MotionEvent e);

    boolean shouldBackButtonBeMappedToEscape();

    boolean shouldEnforceCharBasedInput();

    boolean shouldUseCtrlSpaceWorkaround();

    boolean isTerminalViewSelected();



    void copyModeChanged(boolean copyMode);



    boolean onKeyDown(int keyCode, KeyEvent e, TerminalSession session);

    boolean onKeyUp(int keyCode, KeyEvent e);

    boolean onLongPress(MotionEvent event);

    /**
     * Whether a long press selects the whole line at the pressed cell instead of the word
     * under the finger.
     */
    default boolean shouldSelectLineOnLongPress() {
        return false;
    }

    /**
     * Whether dragging the finger after a recognized long press sends arrow keys instead of
     * starting text selection on release. When {@code false}, the long press selects text right
     * away, as it does without this gesture.
     */
    default boolean shouldSendArrowsOnLongPressDrag() {
        return false;
    }

    /**
     * Whether a long press plus drag over a mouse-tracking application moves the cursor with the
     * left button held via synthetic mouse events instead of selecting terminal buffer text.
     */
    default boolean shouldUseMouseTrackingSelection() {
        return false;
    }

    /**
     * Distance in dp the finger must travel horizontally after a long press to emit one
     * left/right arrow key.
     */
    default int getLongPressArrowDragHorizontalStepDp() {
        return 16;
    }

    /**
     * Distance in dp the finger must travel vertically after a long press to emit one up/down
     * arrow key.
     */
    default int getLongPressArrowDragVerticalStepDp() {
        return 16;
    }

    /**
     * Whether crossing a scrollbar mark should play a soft haptic tick.
     */
    default boolean shouldHapticOnScrollbarMark() {
        return true;
    }

    /** All OSC 133 command-location marks on the scrollbar track are always shown. */
    int SCROLLBAR_MARKS_MODE_ALWAYS = 0;
    /** Marks stay hidden while idle and fade in only while the scrollbar thumb is dragged. */
    int SCROLLBAR_MARKS_MODE_ONLY_WHILE_SCROLLING = 1;
    /** Marks are never shown. */
    int SCROLLBAR_MARKS_MODE_HIDDEN = 2;

    /**
     * How OSC 133 command-location marks on the scrollbar track should be shown. The terminal
     * view uses the mode both to select the mark snapshot and to drive the mark overlay's alpha
     * transitions, so the "only while scrolling" mode can keep the snapshot around and fade the
     * marks out instead of dropping them abruptly at the end of a drag.
     */
    default int getScrollbarMarksMode() {
        return SCROLLBAR_MARKS_MODE_ALWAYS;
    }

    /**
     * Whether the heavy scroll caches (row pictures, shaped glyph runs and emoji batches) may be
     * used for the given session during vertical scrolling. Returning {@code false} leaves
     * scrolling itself unchanged and only skips the renderer caches.
     */
    default boolean shouldEnableHeavyScrollCaches(@Nullable TerminalSession session) {
        return true;
    }

    /**
     * Whether emitting an arrow from the long-press drag gesture should play a soft haptic tick.
     */
    default boolean shouldHapticOnLongPressArrowStep() {
        return false;
    }

    /**
     * Maximum fling velocity for inertial scrolling in dp/s. The system default is the platform
     * maximum from {@link android.view.ViewConfiguration#getScaledMaximumFlingVelocity()}
     * converted to dp/s; returning a non-positive value selects that platform default.
     */
    default float getFlingVelocityDpPerSec() {
        return 0f;
    }

    /**
     * Fling friction coefficient (inertia resistance). A negative value selects the platform
     * default from {@link android.view.ViewConfiguration#getScrollFriction()}; {@code 0} means no
     * resistance at all, and higher positive values stop a fling sooner.
     */
    default float getFlingFriction() {
        return -1f;
    }



    boolean readControlKey();

    boolean readAltKey();

    boolean readShiftKey();

    boolean readFnKey();



    /**
     * Called for a code point that is about to be sent to the terminal, both for a hardware key
     * press ({@link TerminalView#onKeyDown}) and for text an IME committed.
     *
     * <p>The four modifier flags are resolved by {@link TerminalView} and handed in rather than
     * re-read here. The extra-keys Ctrl/Alt/Shift/Fn buttons are <em>one-shot</em>: reading one
     * clears it. A client that read them again would therefore see a modifier that
     * {@link TerminalView} had already spent, and a client that read them before
     * {@link TerminalView} did would take the modifier away from the key that was about to use it.
     *
     * @return {@code true} if the code point was consumed and must not reach the terminal.
     */
    boolean onCodePoint(int codePoint, boolean ctrlDown, boolean altDown, boolean shiftDown, boolean fnDown,
                        TerminalSession session);


    /**
     * Called when {@link TerminalView#mEmulator} is set, on a specific view.
     *
     * <p>The source view is passed in because this client is shared by <em>every</em> page of the
     * session pager: a bind of a background page reaches this callback too, so a handler that means
     * "the emulator that just appeared" must act on {@code terminalView} and never on the activity's
     * currently selected view. Acting on the latter made a background page bind reset the
     * <em>active</em> session's {@code autoScrollDisabled} flag, which the next chunk of output then
     * turned into "scrolled into history, jumped back to the bottom" — see
     * {@code TermuxTerminalViewClient#onEmulatorSet}.
     */
    void onEmulatorSet(@NonNull TerminalView terminalView);

    void logError(String tag, String message);

    void logVerbose(String tag, String message);

    void logStackTraceWithMessage(String tag, String message, Exception e);

}
