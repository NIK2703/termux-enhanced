package com.termux.terminal;

import java.util.Objects;

/**
 * One item of ordered keyboard input. Literal text is written as given. A key is encoded by the Ghostty worker
 * from the terminal's live cursor, keypad and Kitty modes, after output already queued for parsing.
 */
public final class TerminalInputItem {

    /** Values match Ghostty's {@code input.Action}; they are passed straight to the native encoder. */
    public static final int ACTION_RELEASE = 0;
    public static final int ACTION_PRESS = 1;
    public static final int ACTION_REPEAT = 2;

    final String text;
    final int keyCode;
    final int keyModifiers;
    final int action;
    final int unshiftedCodepoint;
    final String keyText;

    private TerminalInputItem(String text, int keyCode, int keyModifiers, int action,
                              int unshiftedCodepoint, String keyText) {
        this.text = text;
        this.keyCode = keyCode;
        this.keyModifiers = keyModifiers;
        this.action = action;
        this.unshiftedCodepoint = unshiftedCodepoint;
        this.keyText = keyText;
    }

    /** Literal text, written as UTF-8 with no encoding applied. */
    public static TerminalInputItem text(String text) {
        return new TerminalInputItem(Objects.requireNonNull(text), 0, 0, ACTION_PRESS, 0, null);
    }

    /** A special key from {@link KeyHandler}. {@code keyModifiers} takes the {@code KeyHandler.KEYMOD_*} bits. */
    public static TerminalInputItem key(int keyCode, int keyModifiers) {
        return key(keyCode, keyModifiers, ACTION_PRESS, 0, null);
    }

    /**
     * A key event with its action and the text produced by the physical key. {@code keyText} is used for Kitty's
     * associated-text and alternate-key reporting; it is null when the key produced no printable text.
     */
    public static TerminalInputItem key(int keyCode, int keyModifiers, int action,
                                        int unshiftedCodepoint, String keyText) {
        return new TerminalInputItem(null, keyCode, keyModifiers, action, unshiftedCodepoint, keyText);
    }

    boolean isKey() {
        return text == null;
    }
}
