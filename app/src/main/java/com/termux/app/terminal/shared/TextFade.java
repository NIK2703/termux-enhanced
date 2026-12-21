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

    /**
     * Contract for a view whose lines were already wrapped by {@code TabTitleRenderer}: the
     * fade contract plus no platform re-wrapping. The renderer inserts explicit line breaks and
     * cuts every line to the measured width, but a near-full line can still be a fraction of a
     * pixel wider when TextView lays it out again; TextView's word-aware wrapper then moves the
     * whole last word to an extra line that {@code maxLines} hides. Horizontal scrolling makes
     * each explicit line render as one line, so the platform cannot discard a word the renderer
     * kept.
     */
    public static void applyPreWrappedContract(@NonNull TextView view) {
        applyFadeContract(view);
        view.setHorizontallyScrolling(true);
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
