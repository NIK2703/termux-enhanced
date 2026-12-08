package com.termux.app.terminal.io.autocomplete;

import android.os.Build;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.StaticLayout;
import android.text.Layout;
import android.text.TextPaint;
import android.util.LruCache;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.app.terminal.shared.TextFade;

/**
 * Pure text-rendering helpers for auto-complete suggestion rows: drawing only
 * (truncation, alpha spans, line-fitting).
 *
 * <p>Truncation uses the same alpha fade as tab titles. A leading cut keeps only the last
 * three letters of the typed word and fades them in; a trailing cut fades the last visible
 * letters instead of appending an ellipsis.</p>
 */
final class AutoCompleteTextRenderer {

    private AutoCompleteTextRenderer() {}

    /** Suggestion rows always use two lines. */
    private static final int MAX_LINES = 2;

    /** Small cache of laid-out rows; each entry costs one slot. */
    private static final int LAYOUT_CACHE_MAX = 64;
    private static final LruCache<String, StaticLayout> LAYOUT_CACHE =
            new LruCache<String, StaticLayout>(LAYOUT_CACHE_MAX) {
                @Override protected int sizeOf(String key, StaticLayout value) {
                    return 1;
                }
            };
    private static String layoutKey(@NonNull String text, int start, int end, int w, int maxLines) {
        return text + "\u0000" + start + "\u0000" + end + "\u0000" + w + "\u0000" + maxLines;
    }

    /**
     * Memoization of the (expensive) truncation step in {@link #buildSuggestionSpannable}. The
     * truncated display text depends only on (suggestion, visibleStart, availWidth, maxLines),
     * and within a popup session availWidth/maxLines are constant — so a hit skips the whole
     * StaticLayout / binary-search pipeline for every keystroke on every shown row.
     */
    private static final class DisplayKey {
        final String suggestion;
        final int visibleStart;
        final int availWidth;
        final int maxLines;
        DisplayKey(@NonNull String suggestion, int visibleStart, int availWidth, int maxLines) {
            this.suggestion = suggestion;
            this.visibleStart = visibleStart;
            this.availWidth = availWidth;
            this.maxLines = maxLines;
        }
        @Override public int hashCode() {
            int h = suggestion.hashCode();
            h = 31 * h + visibleStart;
            h = 31 * h + availWidth;
            h = 31 * h + maxLines;
            return h;
        }
        @Override public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof DisplayKey)) {
                return false;
            }
            DisplayKey k = (DisplayKey) o;
            return visibleStart == k.visibleStart && availWidth == k.availWidth
                    && maxLines == k.maxLines && suggestion.equals(k.suggestion);
        }
    }
    private static final int DISPLAY_CACHE_MAX = 64;
    private static final LruCache<DisplayKey, String> DISPLAY_CACHE =
            new LruCache<DisplayKey, String>(DISPLAY_CACHE_MAX);

    /** Cache of newline-normalized suggestions, reused across keystrokes. */
    private static final int NORMALIZED_CACHE_MAX = 64;
    private static final LruCache<String, String> NORMALIZED_CACHE =
            new LruCache<String, String>(NORMALIZED_CACHE_MAX);

    @NonNull
    private static String normalizedSuggestion(@NonNull String suggestion) {
        String cached = NORMALIZED_CACHE.get(suggestion);
        if (cached != null) {
            return cached;
        }
        String normalized = suggestion.indexOf('\n') >= 0
                ? suggestion.replace('\n', ' ') : suggestion;
        NORMALIZED_CACHE.put(suggestion, normalized);
        return normalized;
    }

    /**
     * Index of the start of the last whitespace/slash-delimited word in {@code s}, treating a
     * trailing separator as "still finishing word 0".
     */
    static int wordStartOffset(@NonNull String s) {
        int i = s.length();
        // Skip trailing separators: "hello " is still word 0, not an empty next word.
        while (i > 0) {
            if (!isWordSeparator(s.charAt(i - 1))) {
                break;
            }
            i--;
        }
        while (i > 0) {
            if (isWordSeparator(s.charAt(i - 1))) {
                return i;
            }
            i--;
        }
        return 0;
    }

    private static boolean isWordSeparator(char c) {
        return c == ' ' || c == '/';
    }

    /**
     * Build the display {@link SpannableString} for an auto-complete suggestion.
     *
     * <p>When the match starts mid-word, the leading context word is shown in full at a
     * constant 50% opacity instead of an ellipsis. If there is a word before that context
     * word, its last three letters are shown with the softer 15/30/45 head fade. While the
     * next word is being typed, the context word is the previous one. The letters already
     * typed of that word are dimmed to 50% instead of being bold. When the text is too tall
     * for {@code maxLines}, the tail is cut and its
     * last three visible code points fade out, exactly like a truncated tab title.</p>
     *
     * <p>Manual truncation instead of {@code TextView.setEllipsize(END)}: on Android (API 21-28
     * in particular) {@code ellipsize=end} is only reliably honored for single-line text — with
     * {@code setMaxLines(n > 1)} the trailing ellipsis frequently never appears.</p>
     *
     * @param availWidth available text width in px (popup width minus padding);
     *                   pass {@code 0} to skip truncation (e.g. not yet laid out).
     */
    @NonNull
    static SpannableString buildSuggestionSpannable(@NonNull String suggestion,
            @NonNull String input, int availWidth, @NonNull TextPaint paint) {
        return buildSuggestionSpannable(suggestion, input, wordStartOffset(input),
                availWidth, paint);
    }

    /** Variant that reuses a word start computed once for the update. */
    @NonNull
    static SpannableString buildSuggestionSpannable(@NonNull String suggestion,
            @NonNull String input, int inputWordStart, int availWidth,
            @NonNull TextPaint paint) {
        // A full-entry candidate can be multi-line; render it as one logical line
        // so the popup row does not grow to the height of the whole entry.
        final String displaySuggestion = normalizedSuggestion(suggestion);
        final int wordStart = Math.min(inputWordStart, displaySuggestion.length());

        // The last typed word ends at the input end, but trailing separators are not
        // part of it.
        final int lastWordEnd = typedWordEnd(input, displaySuggestion, wordStart);
        // While the next word is being typed, the word being completed is the previous one;
        // otherwise it is the last word the user typed.
        final boolean midWord = suggestionWordEnd(displaySuggestion, wordStart) > lastWordEnd;
        final SuggestionSpans spans =
                resolveSuggestionSpans(input, wordStart, lastWordEnd, midWord);
        final FadeWindow fade =
                resolveFadeWindow(input, spans.contextStart, spans.contextLen);

        final String raw = displaySuggestion.substring(fade.visibleStart);
        final String displayText = truncateForDisplay(
                displaySuggestion, raw, fade.visibleStart, availWidth, paint);

        final SpannableString ss = new SpannableString(displayText);
        applySuggestionFades(ss, displaySuggestion, input, displayText, raw, spans, fade);
        return ss;
    }

    private static int typedWordEnd(@NonNull String input, @NonNull String displaySuggestion,
                                    int wordStart) {
        int lastWordEnd = Math.min(input.length(), displaySuggestion.length());
        while (lastWordEnd > wordStart
                && isWordSeparator(input.charAt(lastWordEnd - 1))) {
            lastWordEnd--;
        }
        return lastWordEnd;
    }

    private static int suggestionWordEnd(@NonNull String displaySuggestion, int wordStart) {
        int suggestionWordEnd = wordStart;
        while (suggestionWordEnd < displaySuggestion.length()
                && !isWordSeparator(displaySuggestion.charAt(suggestionWordEnd))) {
            suggestionWordEnd++;
        }
        return suggestionWordEnd;
    }

    /**
     * Split the typed prefix into the dimmed context word and the bold range. In mid-word the
     * context is the previous word; at a word boundary it is the word being completed.
     */
    @NonNull
    private static SuggestionSpans resolveSuggestionSpans(@NonNull String input, int wordStart,
                                                          int lastWordEnd, boolean midWord) {
        final SuggestionSpans spans = new SuggestionSpans();
        if (midWord && wordStart > 0) {
            final WordRange previous = previousWord(input, wordStart);
            if (previous.end > previous.start) {
                spans.contextStart = previous.start;
                spans.contextLen = previous.end - previous.start;
            }
            spans.boldStart = wordStart;
            spans.boldEnd = lastWordEnd;
        } else if (wordStart > 0) {
            spans.contextStart = wordStart;
            spans.contextLen = lastWordEnd - wordStart;
            spans.boldStart = wordStart;
            spans.boldEnd = lastWordEnd;
        } else {
            spans.boldStart = 0;
            spans.boldEnd = lastWordEnd;
        }
        return spans;
    }

    /**
     * A word before the context word, if there is one, contributes only its last three letters
     * with the softer 15/30/45 head fade.
     */
    @NonNull
    private static FadeWindow resolveFadeWindow(@NonNull String input, int contextStart,
                                                int contextLen) {
        final FadeWindow fade = new FadeWindow();
        if (contextLen <= 0) {
            return fade;
        }
        final WordRange before = previousWord(input, contextStart);
        if (before.end <= before.start) {
            fade.visibleStart = contextStart;
            return fade;
        }
        fade.visibleStart = before.start
                + Math.max(0, before.end - before.start - TextFade.FADE_CHARS);
        fade.gradientEnd = before.end - fade.visibleStart;
        return fade;
    }

    @NonNull
    private static WordRange previousWord(@NonNull String input, int from) {
        final WordRange range = new WordRange();
        range.end = from;
        while (range.end > 0 && isWordSeparator(input.charAt(range.end - 1))) {
            range.end--;
        }
        range.start = wordStartOffset(input.substring(0, range.end));
        return range;
    }

    @NonNull
    private static String truncateForDisplay(@NonNull String displaySuggestion,
                                             @NonNull String raw, int visibleStart,
                                             int availWidth, @NonNull TextPaint paint) {
        if (availWidth <= 0) {
            return raw;
        }
        final DisplayKey key = new DisplayKey(displaySuggestion, visibleStart, availWidth,
                MAX_LINES);
        final String cached = DISPLAY_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        final String displayText = truncateToLines(raw, availWidth, paint, MAX_LINES);
        DISPLAY_CACHE.put(key, displayText);
        return displayText;
    }

    private static void applySuggestionFades(@NonNull SpannableString ss,
            @NonNull String displaySuggestion, @NonNull String input, @NonNull String displayText,
            @NonNull String raw, @NonNull SuggestionSpans spans, @NonNull FadeWindow fade) {
        // Optional tail of the word before the context word: 15/30/45 from the left.
        if (fade.gradientEnd > 0) {
            TextFade.fadeHead(ss, 0, Math.min(fade.gradientEnd, displayText.length()));
        }
        final int contextFrom = spans.contextStart - fade.visibleStart;
        final int contextTo = Math.min(contextFrom + spans.contextLen, displayText.length());
        // The context word itself is complete but dimmed to a constant 50%.
        if (spans.contextLen > 0) {
            TextFade.applyAlpha(ss, contextFrom, contextTo, TextFade.HALF_ALPHA);
        }
        // A manual end cut has no ellipsis; its last visible letters fade out.
        if (displayText.length() < raw.length()) {
            TextFade.fadeTail(ss, displayText.length());
        }
        // The letters the user typed of the next word are dimmed too, not bolded.
        final int typedFrom = Math.min(spans.boldStart - fade.visibleStart, displayText.length());
        final int typedTo = Math.min(spans.boldEnd - fade.visibleStart, displayText.length());
        if (shouldDimTypedWord(typedFrom, typedTo, contextFrom, contextTo, displaySuggestion,
                input)) {
            TextFade.applyAlpha(ss, typedFrom, typedTo, TextFade.HALF_ALPHA);
        }
    }

    private static boolean shouldDimTypedWord(int typedFrom, int typedTo, int contextFrom,
                                              int contextTo, @NonNull String displaySuggestion,
                                              @NonNull String input) {
        if (typedTo <= typedFrom) {
            return false;
        }
        if (typedFrom >= contextFrom && typedTo <= contextTo) {
            return false;
        }
        return displaySuggestion.regionMatches(true, 0, input, 0, input.length());
    }

    /** Dimmed context range and the typed range of the next word. */
    private static final class SuggestionSpans {
        private int contextStart;
        private int contextLen;
        private int boldStart;
        private int boldEnd;

        private SuggestionSpans() {
        }
    }

    /** First visible character and the length of the head fade. */
    private static final class FadeWindow {
        private int visibleStart;
        private int gradientEnd;

        private FadeWindow() {
        }
    }

    /** Start and end of one word inside the typed prefix. */
    private static final class WordRange {
        private int start;
        private int end;

        private WordRange() {
        }
    }

    /** True when {@code old} already has {@code next}'s characters and alpha spans. */
    static boolean sameRendering(@Nullable CharSequence old, @NonNull SpannableString next) {
        if (old == null || old.length() != next.length()) {
            return false;
        }
        for (int i = 0; i < next.length(); i++) {
            if (old.charAt(i) != next.charAt(i)) {
                return false;
            }
        }
        if (!(old instanceof Spanned)) {
            return false;
        }
        return TextFade.sameFades((Spanned) old, next);
    }

    /**
     * Truncate {@code text} so it fits within {@code maxLines} lines of width
     * {@code availWidth}. Returns the original text unchanged if it already fits.
     * Otherwise keeps the longest prefix that fits; the caller fades its tail.
     */
    @NonNull
    static String truncateToLines(@NonNull String text, int availWidth,
            @NonNull TextPaint paint, int maxLines) {
        if (text.length() == 0) {
            return text;
        }
        // Cheap necessary-check: summed glyph widths already exceed maxLines*availWidth, so the
        // text cannot fit. ("Definitely fits" cannot be proven this cheaply, so fitsLines runs.)
        if (paint.measureText(text) > (long) maxLines * availWidth) {
            return binarySearchTruncate(text, availWidth, paint, maxLines);
        }
        if (fitsLines(text, availWidth, paint, maxLines)) {
            return text;
        }
        return binarySearchTruncate(text, availWidth, paint, maxLines);
    }

    /** Slice-aware variant: builds a layout only for [start, end). */
    static boolean fitsLines(@NonNull String text, int start, int end,
            int availWidth, @NonNull TextPaint paint, int maxLines) {
        String key = layoutKey(text, start, end, availWidth, maxLines);
        StaticLayout layout = LAYOUT_CACHE.get(key);
        if (layout == null) {
            layout = buildLayout(text.substring(start, end), availWidth, paint, maxLines);
            LAYOUT_CACHE.put(key, layout);
        }
        return layout.getLineCount() <= maxLines;
    }

    /** True when {@code text} lays out to at most {@code maxLines} lines of {@code availWidth}. */
    static boolean fitsLines(@NonNull String text, int availWidth,
            @NonNull TextPaint paint, int maxLines) {
        return fitsLines(text, 0, text.length(), availWidth, paint, maxLines);
    }

    private static String binarySearchTruncate(@NonNull String text, int availWidth,
            @NonNull TextPaint paint, int maxLines) {
        int lo = 0;
        int hi = text.length();
        while (lo < hi) {
            int mid = (lo + hi + 1) / 2;
            if (fitsLines(text, 0, mid, availWidth, paint, maxLines)) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        // Never expose half of a surrogate pair.
        if (lo > 0 && lo < text.length()
                && Character.isHighSurrogate(text.charAt(lo - 1))
                && Character.isLowSurrogate(text.charAt(lo))) {
            lo--;
        }
        // The fade marks the cut; trailing whitespace would only add an invisible gap.
        while (lo > 0 && Character.isWhitespace(text.charAt(lo - 1))) {
            lo--;
        }
        return text.substring(0, lo);
    }

    private static StaticLayout buildLayout(@NonNull String text, int availWidth,
            @NonNull TextPaint paint, int maxLines) {
        StaticLayout layout;
        if (Build.VERSION.SDK_INT >= 23) {
            // Build with maxLines+1 so a text that needs strictly more than maxLines lines is
            // detected (getLineCount() would otherwise be capped at maxLines and report "fits").
            layout = StaticLayout.Builder.obtain(
                    text, 0, text.length(), paint, availWidth)
                    .setMaxLines(maxLines + 1)
                    .setEllipsize(null)
                    .build();
        } else {
            layout = new StaticLayout(
                    text, paint, availWidth,
                    Layout.Alignment.ALIGN_NORMAL, 1.0f, 0.0f, false);
        }
        return layout;
    }
}
