package com.termux.terminal;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Arrays;

/**
 * Immutable ordered set of font faces published by Java to the native renderer.
 *
 * <p>Order is the lookup order: primary faces first, then fallback faces in ascending
 * {@link TerminalFontDesc#order}. {@link #revision} changes whenever the set changes so the
 * native renderer can drop its font grid and atlas caches.</p>
 */
public final class TerminalFontSet {

    /** Monotonic revision; zero until the first set is published. */
    public final long revision;

    private final TerminalFontDesc[] mFonts;

    public TerminalFontSet(long revision, @NonNull TerminalFontDesc... fonts) {
        if (fonts == null) {
            throw new IllegalArgumentException("fonts must not be null");
        }
        mFonts = new TerminalFontDesc[fonts.length];
        for (int i = 0; i < fonts.length; i++) {
            if (fonts[i] == null) {
                throw new IllegalArgumentException("font descriptor at index " + i + " is null");
            }
            mFonts[i] = fonts[i];
        }
        this.revision = revision;
    }

    public int size() {
        return mFonts.length;
    }

    @NonNull
    public TerminalFontDesc get(int index) {
        return mFonts[index];
    }

    /** Returns a copy so callers cannot mutate the set's storage. */
    @NonNull
    public TerminalFontDesc[] toArray() {
        return Arrays.copyOf(mFonts, mFonts.length);
    }

    /** True when both sets describe the exact same fonts in the same order. */
    public boolean sameFonts(@Nullable TerminalFontSet other) {
        if (other == null || mFonts.length != other.mFonts.length) {
            return false;
        }
        for (int i = 0; i < mFonts.length; i++) {
            final TerminalFontDesc a = mFonts[i];
            final TerminalFontDesc b = other.mFonts[i];
            if (!a.path.equals(b.path)
                || a.faceIndex != b.faceIndex
                || a.style != b.style
                || a.fallback != b.fallback
                || a.order != b.order
                || a.weight != b.weight
                || a.italic != b.italic
                || a.source != b.source) {
                return false;
            }
        }
        return true;
    }

    @NonNull
    public TerminalFontSet withRevision(long newRevision) {
        return new TerminalFontSet(newRevision, mFonts);
    }
}
