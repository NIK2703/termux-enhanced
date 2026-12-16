package com.termux.app.terminal.shared;

import android.text.Spannable;
import android.text.Spanned;
import android.widget.TextView;

import androidx.annotation.NonNull;

/**
 * App-side compatibility facade for the shared {@link com.termux.view.TextFade}. The actual
 * alpha-fade implementation lives in terminal-view so the canvas prompt labels can reuse it.
 */
public final class TextFade {

    /** Number of visible code points that fade at a cut edge. */
    public static final int FADE_CHARS = com.termux.view.TextFade.FADE_CHARS;

    /** Constant 50% opacity used for a leading context word. */
    public static final int HALF_ALPHA = com.termux.view.TextFade.HALF_ALPHA;

    private TextFade() {}

    /** Applies the fade-only truncation contract to a text view. */
    public static void applyFadeContract(@NonNull TextView view) {
        com.termux.view.TextFade.applyFadeContract(view);
    }

    /** Alpha for a character {@code step} code points from the tail cut (1 = outermost). */
    public static int alphaForStep(int step) {
        return com.termux.view.TextFade.alphaForStep(step);
    }

    /** Alpha for a character {@code step} code points from the head cut (1 = outermost). */
    public static int headAlphaForStep(int step) {
        return com.termux.view.TextFade.headAlphaForStep(step);
    }

    /** Fades up to {@link #FADE_CHARS} visible code points at the tail cut. */
    public static void fadeTail(@NonNull Spannable text, int endExclusive) {
        com.termux.view.TextFade.fadeTail(text, endExclusive);
    }

    /** Fades up to {@link #FADE_CHARS} visible code points at the head cut. */
    public static void fadeHead(@NonNull Spannable text, int start, int endExclusive) {
        com.termux.view.TextFade.fadeHead(text, start, endExclusive);
    }

    /** Applies one constant alpha span over {@code text[start, endExclusive)}. */
    public static void applyAlpha(@NonNull Spannable text, int start, int endExclusive,
                                  int alpha) {
        com.termux.view.TextFade.applyAlpha(text, start, endExclusive, alpha);
    }

    /** True when both sequences carry the same alpha-fade spans. */
    public static boolean sameFades(@NonNull Spanned left, @NonNull Spanned right) {
        return com.termux.view.TextFade.sameFades(left, right);
    }
}
