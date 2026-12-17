package com.termux.terminal;

/**
 * Read-only state needed by {@link com.termux.view.TerminalRenderer}.
 *
 * <p>The live renderer reads a {@link TerminalEmulator} directly. The overview rasterizer uses a
 * {@link TerminalRenderSnapshot} taken on the main thread, so the same renderer can paint a
 * stable frame on a background thread without touching mutable emulator state.</p>
 */
public interface TerminalRenderSource {

    int getColumns();

    int getRows();

    int getCursorCol();

    int getCursorRow();

    boolean shouldCursorBeVisible();

    /**
     * Whether the terminal mode allows the cursor at all, ignoring the blink phase. An unfocused
     * window keeps showing the hollow block while a blinking cursor is in its hidden phase, which
     * needs this flag separate from {@link #shouldCursorBeVisible()}.
     */
    default boolean isCursorEnabled() {
        return shouldCursorBeVisible();
    }

    int getCursorStyle();

    boolean isReverseVideo();

    /** Explicit OSC 12 cursor colour override (ARGB), or 0 when none is active. */
    default int getCursorOverrideColor() {
        return 0;
    }

    /** Current indexed palette. Callers must not mutate the returned array. */
    int[] getPalette();

    int getActiveTranscriptRows();

    /**
     * A row in the external coordinate system, where {@code 0} is the top row of the live screen,
     * negative values address transcript history, and the viewport's top row is tracked
     * separately.
     */
    TerminalRow getLineOrBlank(int externalRow);

    boolean isRowDirty(int externalRow);

    void clearRowDirty(int externalRow);

    /** Cell pitch in terminal pixels (the units Ghostty uses for image offsets/sizes). */
    default int getCellWidthPixels() {
        return 0;
    }

    default int getCellHeightPixels() {
        return 0;
    }
}
