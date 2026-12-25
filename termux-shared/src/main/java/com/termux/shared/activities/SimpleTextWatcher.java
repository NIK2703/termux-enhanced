package com.termux.shared.activities;

import android.text.Editable;
import android.text.TextWatcher;

import androidx.annotation.NonNull;

import java.util.function.Consumer;

/** {@link TextWatcher} adapter with no-op before/on callbacks; subclasses react to edits only. */
public abstract class SimpleTextWatcher implements TextWatcher {
    @Override
    public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

    @Override
    public void onTextChanged(CharSequence s, int start, int before, int count) {}

    @Override
    public abstract void afterTextChanged(Editable s);

    /** A watcher that ignores edit callbacks while {@code suppressed[0]} is {@code true}. */
    @NonNull
    public static SimpleTextWatcher ignoringWhileSuppressed(@NonNull boolean[] suppressed,
                                                           @NonNull Consumer<Editable> listener) {
        return new SimpleTextWatcher() {
            @Override
            public void afterTextChanged(Editable s) {
                if (!suppressed[0]) {
                    listener.accept(s);
                }
            }
        };
    }
}
