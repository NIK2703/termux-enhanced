package com.termux.view;

import android.text.Spannable;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.style.CharacterStyle;
import android.widget.TextView;

import androidx.annotation.NonNull;

/**
 * Shared alpha-fade truncation used by tab titles, auto-complete rows, history popups and
 * scrollbar prompt labels.
 *
 * <p>Instead of an ellipsis, the characters at a cut edge are drawn with decreasing
 * opacity. A tail cut keeps 25%, 50%, 75% from the edge inward; a head cut is softer at
 * 15%, 30%, 45%. Everything further in stays opaque.</p>
 */
public final class TextFade {

    /** Number of visible code points that fade at a cut edge. */
    public static final int FADE_CHARS = 3;

    /** Constant 50% opacity used for a leading context word. */
    public static final int HALF_ALPHA = 128;

    private TextFade() {}

    /**
     * Applies the fade-only truncation contract to a text view: no platform ellipsis may
     * be drawn over text this class has already faded.
     */
    public static void applyFadeContract(@NonNull TextView view) {
        view.setEllipsize(null);
        view.setHorizontallyScrolling(false);
    }

    private static final int[] TAIL_ALPHA = {255, 64, 128, 191}; // 25%, 50%, 75% from the edge
    private static final int[] HEAD_ALPHA = {255, 38, 77, 115};  // 15%, 30%, 45% from the edge

    /** Alpha for a character {@code step} code points from the tail cut (1 = outermost). */
    public static int alphaForStep(int step) {
        return alphaForTable(TAIL_ALPHA, step);
    }

    /** Alpha for a character {@code step} code points from the head cut (1 = outermost). */
    public static int headAlphaForStep(int step) {
        return alphaForTable(HEAD_ALPHA, step);
    }

    private static int alphaForTable(int[] alpha, int step) {
        return step >= 1 && step <= FADE_CHARS ? alpha[step] : 255;
    }

    /**
     * Fades up to {@link #FADE_CHARS} visible code points at the end of
     * {@code text[0, endExclusive)}. Whitespace and line breaks are skipped: they neither
     * fade nor consume a fade step.
     */
    public static void fadeTail(@NonNull Spannable text, int endExclusive) {
        int spanEnd = Math.min(endExclusive, text.length());
        int faded = 0;
        while (faded < FADE_CHARS && spanEnd > 0) {
            final int spanStart = Character.offsetByCodePoints(text, spanEnd, -1);
            final char last = text.charAt(spanStart);
            if (last == '\n' || last == '\r') {
                break;
            }
            if (!Character.isWhitespace(last) && !Character.isSpaceChar(last)) {
                faded++;
                text.setSpan(new AlphaSpan(alphaForStep(faded)),
                        spanStart, spanEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            spanEnd = spanStart;
        }
    }

    /**
     * Fades up to {@link #FADE_CHARS} visible code points at the start of
     * {@code text[start, endExclusive)}. This is the mirror image of {@link #fadeTail}:
     * the first visible code point is the faintest.
     */
    public static void fadeHead(@NonNull Spannable text, int start, int endExclusive) {
        int spanStart = Math.max(0, start);
        final int limit = Math.min(endExclusive, text.length());
        int faded = 0;
        while (faded < FADE_CHARS && spanStart < limit) {
            final int spanEnd = Character.offsetByCodePoints(text, spanStart, 1);
            final char first = text.charAt(spanStart);
            if (first == '\n' || first == '\r') {
                break;
            }
            if (!Character.isWhitespace(first) && !Character.isSpaceChar(first)) {
                faded++;
                text.setSpan(new AlphaSpan(headAlphaForStep(faded)),
                        spanStart, spanEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            spanStart = spanEnd;
        }
    }

    /** Applies one constant alpha span over {@code text[start, endExclusive)}. */
    public static void applyAlpha(@NonNull Spannable text, int start, int endExclusive,
                                  int alpha) {
        final int from = Math.max(0, start);
        final int to = Math.min(endExclusive, text.length());
        if (to <= from) {
            return;
        }
        text.setSpan(new AlphaSpan(alpha), from, to, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    /** True when both sequences carry the same alpha-fade spans. */
    public static boolean sameFades(@NonNull Spanned left, @NonNull Spanned right) {
        final AlphaSpan[] leftSpans = left.getSpans(0, left.length(), AlphaSpan.class);
        final AlphaSpan[] rightSpans = right.getSpans(0, right.length(), AlphaSpan.class);
        if (leftSpans.length != rightSpans.length) {
            return false;
        }
        final boolean[] matched = new boolean[rightSpans.length];
        for (AlphaSpan leftSpan : leftSpans) {
            boolean found = false;
            for (int i = 0; i < rightSpans.length; i++) {
                if (matched[i]) {
                    continue;
                }
                final AlphaSpan rightSpan = rightSpans[i];
                if (left.getSpanStart(leftSpan) == right.getSpanStart(rightSpan)
                        && left.getSpanEnd(leftSpan) == right.getSpanEnd(rightSpan)
                        && leftSpan.mAlpha == rightSpan.mAlpha) {
                    matched[i] = true;
                    found = true;
                    break;
                }
            }
            if (!found) {
                return false;
            }
        }
        return true;
    }

    /** Multiplies paint alpha so the text colour and its other styles remain intact. */
    public static final class AlphaSpan extends CharacterStyle {
        private int mAlpha;

        public AlphaSpan(int alpha) {
            mAlpha = alpha;
        }

        public void setAlpha(int alpha) {
            mAlpha = alpha;
        }

        @Override
        public void updateDrawState(TextPaint tp) {
            tp.setAlpha(tp.getAlpha() * mAlpha / 255);
        }
    }
}
