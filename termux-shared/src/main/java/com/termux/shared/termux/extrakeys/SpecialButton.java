package com.termux.shared.termux.extrakeys;

import androidx.annotation.NonNull;

import java.util.HashMap;

/** Special buttons (CTRL, ALT, SHIFT, FN) for {@link ExtraKeysView}. */
public class SpecialButton {

    private static final HashMap<String, SpecialButton> BUTTONS = new HashMap<>();

    public static final SpecialButton CTRL = new SpecialButton(KeyCombination.CTRL);
    public static final SpecialButton ALT = new SpecialButton(KeyCombination.ALT);
    public static final SpecialButton SHIFT = new SpecialButton(KeyCombination.SHIFT);
    public static final SpecialButton FN = new SpecialButton(KeyCombination.FN);

    private final String key;

    /**
     * Registers {@code key} in {@link #BUTTONS} so the button can be retrieved via
     * {@link #valueOf(String)}.
     */
    public SpecialButton(@NonNull final String key) {
        this.key = key;
        BUTTONS.put(key, this);
    }

    /** Get {@link #key} for this {@link SpecialButton}. */
    public String getKey() {
        return key;
    }

    /** Get the {@link SpecialButton} registered for {@code key}, or {@code null} if none. */
    public static SpecialButton valueOf(String key) {
        return BUTTONS.get(key);
    }

    @NonNull
    @Override
    public String toString() {
        return key;
    }

}
