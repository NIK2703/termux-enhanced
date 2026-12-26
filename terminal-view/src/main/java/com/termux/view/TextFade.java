package com.termux.view;

import android.text.Spannable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.style.CharacterStyle;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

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
        fadeEdge(text, 0, endExclusive, -1, TAIL_ALPHA);
    }

    /**
     * Fades up to {@link #FADE_CHARS} visible code points at the start of
     * {@code text[start, endExclusive)}. This is the mirror image of {@link #fadeTail}:
     * the first visible code point is the faintest.
     */
    public static void fadeHead(@NonNull Spannable text, int start, int endExclusive) {
        fadeEdge(text, start, endExclusive, 1, HEAD_ALPHA);
    }

    /**
     * Moves a prefix cut left so it does not split a surrogate pair or keep trailing
     * whitespace, which would only add an invisible gap before the fade.
     */
    public static int trimPrefixCut(@NonNull String text, int end) {
        int cut = Math.min(end, text.length());
        if (cut > 0 && cut < text.length()
                && Character.isHighSurrogate(text.charAt(cut - 1))
                && Character.isLowSurrogate(text.charAt(cut))) {
            cut--;
        }
        while (cut > 0 && Character.isWhitespace(text.charAt(cut - 1))) {
            cut--;
        }
        return cut;
    }

    /**
     * Builds the prefix of {@code text} ending at {@code end}, avoiding a split surrogate pair
     * and trailing whitespace, with up to {@link #FADE_CHARS} visible code points faded.
     * Returns {@code null} when no visible prefix remains.
     */
    @Nullable
    public static Spannable fadeTailPrefix(@NonNull String text, int end) {
        final int cut = trimPrefixCut(text, end);
        if (cut <= 0) {
            return null;
        }
        final SpannableString faded = new SpannableString(text.substring(0, cut));
        fadeTail(faded, faded.length());
        return faded;
    }

    /**
     * Walks one code point at a time in {@code direction} from the cut edge while applying the
     * fade alphas, stopping at a line break and leaving whitespace unfaded.
     */
    private static void fadeEdge(@NonNull Spannable text, int start, int endExclusive,
                                 int direction, int[] alpha) {
        final int limit = Math.min(endExclusive, text.length());
        int cursor = direction < 0 ? limit : Math.max(0, start);
        final int bound = direction < 0 ? 0 : limit;
        int faded = 0;
        while (faded < FADE_CHARS && (direction < 0 ? cursor > bound : cursor < bound)) {
            final int next = Character.offsetByCodePoints(text, cursor, direction);
            final int spanStart = Math.min(cursor, next);
            final int spanEnd = Math.max(cursor, next);
            final char ch = text.charAt(spanStart);
            if (ch == '\n' || ch == '\r') {
                break;
            }
            if (!Character.isWhitespace(ch) && !Character.isSpaceChar(ch)) {
                faded++;
                text.setSpan(new AlphaSpan(alphaForTable(alpha, faded)),
                        spanStart, spanEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            cursor = next;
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
