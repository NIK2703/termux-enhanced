package com.termux.app.terminal.shared;

import android.graphics.Paint;
import android.os.Build;
import android.text.Layout;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.style.CharacterStyle;
import android.widget.TextView;

import androidx.annotation.Nullable;

/**
 * Measures, wraps and fades tab titles for the strip and the overview card.
 *
 * <p>Everything here is stateless apart from the {@link TextView} it measures. The result is a
 * {@link TitleRender}: the visible prefix plus whether it was truncated. Keeping this separate
 * from the controller lets the card and the strip share one wrapping and fade implementation
 * without either owning the other's rendering state.</p>
 */
public final class TabTitleRenderer {

    private TabTitleRenderer() {
    }

    /**
     * Result of measuring how much of a tab title fits at a given width. Package-private so the
     * overview card can reuse the strip's exact truncation and fade.
     */
    public static final class TitleRender {
        public final CharSequence text;
        public final boolean truncated;

        TitleRender(CharSequence text, boolean truncated) {
            this.text = text;
            this.truncated = truncated;
        }
    }

    /**
     * Removes a truncation marker that another program appended to the title before Termux saw
     * it. OpenCode, for example, caps its OSC title at 40 characters and appends an ellipsis.
     * The strip and the overview draw their own alpha fade, so that literal marker would
     * otherwise be the only truncation style the user sees — and a wide overview card may show
     * it untouched because the already-shortened title fits there.
     *
     * <p>Whitespace before the marker is removed with it, so the fade lands on the last real
     * letter. Returns {@code text} unchanged when there is no marker.</p>
     */
    @androidx.annotation.NonNull
    static String stripTrailingTruncationMarker(@Nullable String text) {
        if (text == null || text.isEmpty()) {
            return text == null ? "" : text;
        }
        final int end = trailingWhitespaceStart(text, text.length());
        final boolean unicodeEllipsis = hasUnicodeEllipsis(text, end);
        final boolean asciiEllipsis = hasAsciiEllipsis(text, end);
        if (!unicodeEllipsis && !asciiEllipsis) {
            return text;
        }
        final int markerStart = end - (unicodeEllipsis ? 1 : 3);
        return text.substring(0, trailingWhitespaceStart(text, markerStart));
    }

    private static int trailingWhitespaceStart(String text, int from) {
        int end = from;
        while (end > 0 && Character.isWhitespace(text.charAt(end - 1))) {
            end--;
        }
        return end;
    }

    private static boolean hasUnicodeEllipsis(String text, int end) {
        return end > 0 && text.charAt(end - 1) == '\u2026';
    }

    private static boolean hasAsciiEllipsis(String text, int end) {
        return end >= 3 && text.charAt(end - 1) == '.'
            && text.charAt(end - 2) == '.' && text.charAt(end - 3) == '.';
    }

    /** Fades the tail of an already visible title without changing its width decision. */
    @androidx.annotation.NonNull
    private static TitleRender fadeTail(String text, boolean truncated) {
        final TitleRender faded = buildFadedTitle(text, text.length());
        return new TitleRender(faded.text, truncated);
    }

    /**
     * Returns the visible title prefix, with its last three visible code points faded if
     * truncated.
     *
     * <p>Package-private and static so the overview card title uses exactly the strip's wrapping
     * and fade rules for both single-line and two-line modes.</p>
     */
    @androidx.annotation.NonNull
    public static TitleRender renderTitle(TextView tv, String text, int maxWidthPx) {
        return renderTitle(tv, text, maxWidthPx, maxWidthPx);
    }

    /**
     * Single entry point for every title. {@code firstLineWidthPx} is the width the first line
     * must fit in both the selected and unselected strip states; the overview passes the same
     * width twice. Single-line titles use {@code maxWidthPx} directly, as they did before the
     * renderer was unified, so hiding the close button still gives them its full reclaimed
     * width. Two-line titles break at character boundaries, ignoring word boundaries: the
     * close button then changes only the available edge, never the wrapping style. Every line
     * count uses the same line-filling loop and the same {@link #buildFadedTitle} tail, so no
     * path can fall back to a platform ellipsis.
     *
     * <p>A trailing truncation marker is treated as though this renderer had cut the title:
     * the marker is removed and the last real code points are faded. The marker does not make
     * the title claim the strip's fixed truncated width, because the remaining text may be
     * short enough to be laid out normally.</p>
     */
    @androidx.annotation.NonNull
    public static TitleRender renderTitle(TextView tv, String text, int maxWidthPx,
                                   int firstLineWidthPx) {
        final String sourceText = text == null ? "" : text;
        final String source = stripTrailingTruncationMarker(sourceText);
        final boolean markedTruncated = source.length() != sourceText.length();
        if (source.isEmpty() || maxWidthPx <= 0) {
            return new TitleRender(source, false);
        }
        // Short single-line titles are the common case; avoid a StaticLayout.
        if (fitsSingleLine(tv, source, maxWidthPx)) {
            return markedTruncated ? fadeTail(source, false) : new TitleRender(source, false);
        }

        final int maxLines = effectiveMaxLines(tv);
        final int safeWidth = Math.max(1, maxWidthPx);
        final int safeFirstWidth = firstLineWidth(maxLines, safeWidth, firstLineWidthPx);
        final TitleRender render =
                renderLines(tv, source, safeWidth, safeFirstWidth, maxLines, maxLines > 1);
        if (!markedTruncated) {
            return render;
        }
        // The source may still fit both lines now that the marker and its preceding space are
        // gone (the overview card is wide enough); fade the tail in that case too.
        return fadeTail(render.text.toString(), render.truncated);
    }

    private static boolean fitsSingleLine(TextView tv, String source, int maxWidthPx) {
        final boolean hardBreak = source.indexOf('\n') >= 0 || source.indexOf('\r') >= 0;
        return !hardBreak && tv.getPaint().measureText(source) <= maxWidthPx;
    }

    private static int effectiveMaxLines(TextView tv) {
        final int maxLines = tv.getMaxLines();
        return maxLines <= 0 ? Integer.MAX_VALUE : maxLines;
    }

    private static final int LINE_CONTINUE = 0;
    private static final int LINE_DONE = 1;
    private static final int LINE_FADED = 2;

    private static int firstLineWidth(int maxLines, int safeWidth, int firstLineWidthPx) {
        return maxLines == 1
                ? safeWidth
                : Math.max(1, Math.min(firstLineWidthPx, safeWidth));
    }

    /**
     * Generic END-mode renderer shared with {@link FadeTextView}. Unlike
     * {@link #renderTitle}, it does not strip an upstream truncation marker: history messages
     * and directory paths are plain content.
     */
    @androidx.annotation.NonNull
    public static TitleRender renderFadedText(@androidx.annotation.NonNull TextView tv,
                                       @androidx.annotation.NonNull String text,
                                       int maxWidthPx, int maxLines) {
        if (text.isEmpty() || maxWidthPx <= 0 || maxLines <= 0) {
            return new TitleRender(text, false);
        }
        final int safeWidth = Math.max(1, maxWidthPx);
        // Generic faded text keeps the platform's word-aware wrapping. Tab titles below use
        // character wrapping so their visual line breaks do not change with word lengths.
        return renderLines(tv, text, safeWidth, safeWidth, maxLines, false);
    }

    /**
     * Fills the title line by line. The first line uses the width shared by both strip selection
     * states; later lines use the current edge. The final visible line is measured with
     * {@link #breakTextEnd} and faded, so one-line, two-line and hard-newline titles all end in
     * the same alpha fade.
     *
     * <p>When {@code characterWrap} is true, non-final lines also use
     * {@link #breakTextEnd}. Tab titles set it for two-line mode so a close button changing the
     * available width cannot switch a title between word and character wrapping. Generic faded
     * text leaves it false and keeps normal word-aware wrapping.</p>
     */
    @androidx.annotation.NonNull
    private static TitleRender renderLines(TextView tv, String source, int maxWidthPx,
                                           int firstLineWidthPx, int maxLines,
                                           boolean characterWrap) {
        final Paint paint = tv.getPaint();
        final StringBuilder visible = new StringBuilder(source.length());
        final LineCursor cursor = new LineCursor();
        int step = LINE_CONTINUE;
        while (step == LINE_CONTINUE && cursor.index < maxLines) {
            step = renderNextLine(tv, source, paint, visible, cursor, maxWidthPx,
                    firstLineWidthPx, maxLines, characterWrap);
        }
        if (step == LINE_FADED) {
            return buildFadedTitle(visible.toString(), visible.length());
        }
        return new TitleRender(visible.toString(), false);
    }

    private static int renderNextLine(TextView tv, String source, Paint paint,
                                      StringBuilder visible, LineCursor cursor, int maxWidthPx,
                                      int firstLineWidthPx, int maxLines, boolean characterWrap) {
        final int lineLimit = lineLimit(source, cursor.start);
        final int lineWidth = cursor.index == 0 ? firstLineWidthPx : maxWidthPx;
        final int remaining = lineLimit - cursor.start;
        final boolean hardBreak = lineLimit < source.length();

        if (remaining == 0) {
            return finishEmptyLine(source, visible, cursor, lineLimit, hardBreak, maxLines);
        }
        if (paint.measureText(source, cursor.start, lineLimit) <= lineWidth) {
            appendLine(visible, source, cursor.start, lineLimit, cursor.index);
            return finishWholeLine(source, cursor, lineLimit, hardBreak, maxLines);
        }

        final int end = cursor.index >= maxLines - 1
                ? breakTextEnd(paint, source, cursor.start, lineLimit, lineWidth)
                : softBreakEnd(tv, source, cursor.start, lineLimit, lineWidth,
                        cursor.index == 0 ? maxWidthPx : lineWidth, characterWrap);
        final int safeEnd = end > cursor.start
                ? Math.min(end, lineLimit)
                : Math.min(lineLimit, cursor.start
                        + Character.charCount(source.codePointAt(cursor.start)));
        appendLine(visible, source, cursor.start, safeEnd, cursor.index);

        if (cursor.index >= maxLines - 1) {
            final boolean truncated = safeEnd < lineLimit || hardBreak;
            return truncated ? LINE_FADED : LINE_DONE;
        }
        cursor.start = nextLineStart(source, safeEnd, lineLimit, hardBreak);
        cursor.index++;
        return LINE_CONTINUE;
    }

    private static int finishEmptyLine(String source, StringBuilder visible, LineCursor cursor,
                                       int lineLimit, boolean hardBreak, int maxLines) {
        if (!hardBreak) {
            // A trailing line break does not create a visible extra line.
            return LINE_DONE;
        }
        if (cursor.index >= maxLines - 1) {
            return LINE_FADED;
        }
        appendLine(visible, source, cursor.start, cursor.start, cursor.index);
        cursor.start = skipLineBreak(source, lineLimit);
        cursor.index++;
        return LINE_CONTINUE;
    }

    private static int finishWholeLine(String source, LineCursor cursor, int lineLimit,
                                       boolean hardBreak, int maxLines) {
        if (!hardBreak) {
            return LINE_DONE;
        }
        if (cursor.index >= maxLines - 1) {
            return LINE_FADED;
        }
        cursor.start = skipLineBreak(source, lineLimit);
        cursor.index++;
        return LINE_CONTINUE;
    }

    private static int nextLineStart(String source, int safeEnd, int lineLimit,
                                     boolean hardBreak) {
        if (safeEnd >= lineLimit) {
            return hardBreak ? skipLineBreak(source, lineLimit) : lineLimit;
        }
        // A soft break may leave the separating space at the start of the next line.
        int start = safeEnd;
        while (start < lineLimit
                && Character.isWhitespace(source.charAt(start))) {
            start++;
        }
        return start;
    }

    /** Mutable line position shared by the render helpers. */
    private static final class LineCursor {
        private int start;
        private int index;

        private LineCursor() {
        }
    }

    /** Index of the next hard line break at or after {@code start}. */
    private static int lineLimit(String text, int start) {
        int index = start;
        while (index < text.length()
                && text.charAt(index) != '\n' && text.charAt(index) != '\r') {
            index++;
        }
        return index;
    }

    /** Consume one CR, LF or CRLF sequence. */
    private static int skipLineBreak(String text, int index) {
        if (index < text.length() && text.charAt(index) == '\r') {
            index++;
            if (index < text.length() && text.charAt(index) == '\n') {
                index++;
            }
        } else if (index < text.length() && text.charAt(index) == '\n') {
            index++;
        }
        return index;
    }

    /** Append one visible line, trimming trailing whitespace and separating lines with \n. */
    private static void appendLine(StringBuilder visible, String source, int start, int end,
                                   int lineIndex) {
        if (lineIndex > 0) {
            visible.append('\n');
        }
        int visibleEnd = end;
        while (visibleEnd > start && Character.isWhitespace(source.charAt(visibleEnd - 1))) {
            visibleEnd--;
        }
        visible.append(source, start, visibleEnd);
    }

    /**
     * Best soft break for a non-final line. Tab titles ask for character wrapping directly.
     * Generic faded text uses the strip's shared first-line break when this is the first line,
     * otherwise the platform's word-aware line break; character breaking is the fallback for a
     * single word wider than the target.
     */
    private static int softBreakEnd(TextView tv, String source, int start, int end,
                                    int lineWidth, int wideWidth, boolean characterWrap) {
        if (characterWrap) {
            return characterBreakEnd(tv.getPaint(), source, start, end, lineWidth);
        }
        if (start == 0 && end == source.length()) {
            final int shared = sharedFirstLineEnd(tv, source, lineWidth, wideWidth);
            if (fitsRange(tv.getPaint(), source, 0, shared, end, lineWidth)) {
                return shared;
            }
        }

        final int wordEnd = wordBreakEnd(tv, source, start, end, lineWidth);
        if (fitsRange(tv.getPaint(), source, start, wordEnd, end, lineWidth)) {
            return wordEnd;
        }

        return characterBreakEnd(tv.getPaint(), source, start, end, lineWidth);
    }

    private static boolean fitsRange(Paint paint, String text, int start, int candidateEnd,
                                     int limit, int width) {
        return candidateEnd > start && candidateEnd < limit
            && paint.measureText(text, start, candidateEnd) <= width;
    }

    private static int characterBreakEnd(Paint paint, String source, int start, int end,
                                         int width) {
        final int charEnd = breakTextEnd(paint, source, start, end, width);
        if (charEnd > start) {
            return charEnd;
        }
        return Math.min(end, start + Character.charCount(source.codePointAt(start)));
    }

    /** First-line break from a word-aware layout, or {@code end} when the text fits. */
    private static int wordBreakEnd(TextView tv, String source, int start, int end, int width) {
        if (end <= start) {
            return start;
        }
        final StaticLayout layout = buildStaticLayout(
                tv, source.substring(start, end), width, 2);
        if (layout.getLineCount() < 2) {
            return end;
        }
        return start + layout.getLineEnd(0);
    }

    @androidx.annotation.NonNull
    private static StaticLayout buildStaticLayout(TextView tv, CharSequence text,
                                                   int maxWidthPx, int maxLines) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            // One extra line makes overflow detectable after maxLines.
            final int layoutMaxLines = maxLines == Integer.MAX_VALUE
                    ? Integer.MAX_VALUE : maxLines + 1;
            return StaticLayout.Builder.obtain(text, 0, text.length(), tv.getPaint(), maxWidthPx)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setLineSpacing(tv.getLineSpacingExtra(), tv.getLineSpacingMultiplier())
                    .setIncludePad(tv.getIncludeFontPadding())
                    .setBreakStrategy(tv.getBreakStrategy())
                    .setHyphenationFrequency(tv.getHyphenationFrequency())
                    .setEllipsize(null)
                    .setMaxLines(layoutMaxLines)
                    .build();
        }
        return new StaticLayout(text, tv.getPaint(), maxWidthPx,
                Layout.Alignment.ALIGN_NORMAL, tv.getLineSpacingMultiplier(),
                tv.getLineSpacingExtra(), tv.getIncludeFontPadding());
    }

    /**
     * Returns the first-line break shared by both widths, or -1 when the title does not wrap.
     * Prefers the wide layout's balanced break; falls back to the narrow layout's break
     * when that prefix does not fit, and finally to character breaking for platform layout
     * implementations that refuse to wrap.
     */
    private static int sharedFirstLineEnd(TextView tv, String source, int narrowWidth,
                                          int wideWidth) {
        if (source.isEmpty() || narrowWidth <= 0) {
            return -1;
        }
        int maxLines = tv.getMaxLines();
        if (maxLines <= 0) {
            maxLines = Integer.MAX_VALUE;
        }

        final int safeWideWidth = Math.max(wideWidth, narrowWidth);
        final StaticLayout wide = buildStaticLayout(tv, source, safeWideWidth, maxLines);
        if (wide.getLineCount() >= 2 && wide.getLineMax(0) <= narrowWidth) {
            return wide.getLineEnd(0);
        }
        final StaticLayout narrow = buildStaticLayout(tv, source, narrowWidth, maxLines);
        if (narrow.getLineCount() >= 2) {
            return narrow.getLineEnd(0);
        }

        final int fallback = breakTextEnd(tv.getPaint(), source, 0, source.length(), narrowWidth);
        return fallback > 0 && fallback < source.length() ? fallback : -1;
    }

    /**
     * Absolute end index of the longest prefix of {@code text[start, end)} that fits
     * {@code maxWidthPx}. {@link android.graphics.Paint#breakText} is trusted when it reports a
     * partial fit; otherwise the width is verified with {@link android.graphics.Paint#measureText}
     * and a binary search. That keeps truncation working on layout shadows and platform builds
     * whose breakText returns the whole range instead of wrapping it.
     */
    private static int breakTextEnd(Paint paint, String text, int start, int end, int maxWidthPx) {
        final int from = Math.max(start, 0);
        final int to = Math.min(end, text.length());
        if (from >= to || maxWidthPx <= 0) {
            return from;
        }

        final int fit = paint.breakText(text, from, to, true, maxWidthPx, null);
        if (fit > 0 && fit < to - from) {
            return from + fit;
        }
        if (paint.measureText(text, from, to) <= maxWidthPx) {
            return to;
        }

        int low = longestFittingPrefix(paint, text, from, to, maxWidthPx);
        // Never expose half of a surrogate pair.
        if (splitsSurrogatePair(text, from, to, low)) {
            low--;
        }
        return from + low;
    }

    private static int longestFittingPrefix(Paint paint, String text, int start, int end,
                                            int maxWidthPx) {
        int low = 0;
        int high = end - start;
        while (low < high) {
            final int mid = (low + high + 1) >>> 1;
            if (paint.measureText(text, start, start + mid) <= maxWidthPx) {
                low = mid;
            } else {
                high = mid - 1;
            }
        }
        return low;
    }

    private static boolean splitsSurrogatePair(String text, int start, int end, int length) {
        return length > 0 && start + length < end
            && Character.isHighSurrogate(text.charAt(start + length - 1))
            && Character.isLowSurrogate(text.charAt(start + length));
    }

    /**
     * Precomputes both endpoint cuts of one truncation transition. The result holds the wide
     * render and a fixed set of per-letter alpha spans, so animation frames only change alphas
     * instead of re-measuring the title. Returns {@code null} when both widths are the same.
     */
    @Nullable
    public static TitleTransition createTransition(TextView tv, @Nullable String text,
                                                   int wideWidthPx, int narrowWidthPx) {
        final int wide = Math.max(1, wideWidthPx);
        final int narrow = Math.max(1, Math.min(narrowWidthPx, wide));
        if (narrow >= wide) {
            return null;
        }
        // Both cuts share the first-line break, so the narrow prefix is normally a prefix of
        // the wide one. Single-line titles use their own width in renderTitle().
        final TitleRender wideRender = renderTitle(tv, text, wide, narrow);
        final String source = text == null ? "" : text;
        if (!wideRender.truncated) {
            // The wide slot already shows the whole title; there is no edge to fade.
            return TitleTransition.hold(source, wide, narrow, wideRender.text, wideRender.text);
        }
        final TitleRender narrowRender = renderTitle(tv, text, narrow, narrow);
        final String widePlain = wideRender.text.toString();
        final String narrowPlain = narrowRender.text.toString();
        final int lineStart = widePlain.lastIndexOf('\n') + 1;
        if (narrowPlain.length() >= widePlain.length()
                || narrowPlain.length() < lineStart
                || !widePlain.startsWith(narrowPlain)) {
            // A platform layout broke the two widths differently: snap instead of animating
            // mismatched text.
            return TitleTransition.snap(source, wide, narrow,
                    wideRender.text, narrowRender.text);
        }
        return TitleTransition.interpolated(source, wide, narrow, widePlain, narrowPlain,
                lineStart);
    }

    /**
     * Alpha for a visible code point at fractional distance {@code distance} from the animated
     * truncation edge. Distance is measured in code points, negative inside the letter that is
     * being cut. The values at 0, 1 and 2 reproduce the resting 25/50/75 percent steps; a letter
     * that is about to disappear reaches zero before it is dropped, so the edge never pops.
     */
    static int transitionAlpha(float distance) {
        if (distance <= -1f) {
            return 0;
        }
        if (distance < 0f) {
            return Math.round(64f * (1f + distance));
        }
        if (distance < 1f) {
            return 64 + Math.round(64f * distance);
        }
        if (distance < 2f) {
            return 128 + Math.round(63f * (distance - 1f));
        }
        if (distance < 3f) {
            return 191 + Math.round(64f * (distance - 2f));
        }
        return 255;
    }

    /**
     * Prepared wide-to-narrow truncation transition. The wide and narrow cuts are measured once
     * in {@link #createTransition}; each animation frame only changes the alpha of a fixed set
     * of per-letter spans, so no text is re-truncated and no layout is rebuilt while it runs.
     */
    public static final class TitleTransition {
        private final String mSource;
        private final int mWideWidth;
        private final int mNarrowWidth;
        @Nullable private final SpannableString mText;
        @Nullable private final TransitionSpan[] mSpans;
        @Nullable private final int[] mRanks;
        private final float mWideRank;
        private final float mNarrowRank;
        private final CharSequence mWideEndpoint;
        private final CharSequence mNarrowEndpoint;
        private final boolean mHoldWide;
        @Nullable private CharSequence mDisplayed;
        @Nullable private CharSequence mDisplayedTarget;

        private TitleTransition(String source, int wideWidth, int narrowWidth,
                                @Nullable SpannableString text,
                                @Nullable TransitionSpan[] spans, @Nullable int[] ranks,
                                float wideRank, float narrowRank, CharSequence wideEndpoint,
                                CharSequence narrowEndpoint, boolean holdWide) {
            mSource = source;
            mWideWidth = wideWidth;
            mNarrowWidth = narrowWidth;
            mText = text;
            mSpans = spans;
            mRanks = ranks;
            mWideRank = wideRank;
            mNarrowRank = narrowRank;
            mWideEndpoint = wideEndpoint;
            mNarrowEndpoint = narrowEndpoint;
            mHoldWide = holdWide;
        }

        private static TitleTransition hold(String source, int wideWidth, int narrowWidth,
                                            CharSequence wideEndpoint, CharSequence narrowEndpoint) {
            return new TitleTransition(source, wideWidth, narrowWidth, null, null, null, 0f, 0f,
                    wideEndpoint, narrowEndpoint, true);
        }

        private static TitleTransition snap(String source, int wideWidth, int narrowWidth,
                                            CharSequence wideEndpoint, CharSequence narrowEndpoint) {
            return new TitleTransition(source, wideWidth, narrowWidth, null, null, null, 0f, 0f,
                    wideEndpoint, narrowEndpoint, false);
        }

        private static TitleTransition interpolated(String source, int wideWidth, int narrowWidth,
                                                    String widePlain, String narrowPlain,
                                                    int lineStart) {
            final int narrowRank = Math.round(
                    visibleRankAt(widePlain, lineStart, narrowPlain.length()));
            // Only leaves near the narrow cut or beyond it can ever be non-opaque.
            final int threshold = narrowRank - TextFade.FADE_CHARS;
            int visibleRank = 0;
            int spanCount = 0;
            for (int index = lineStart; index < widePlain.length(); ) {
                final int codePoint = widePlain.codePointAt(index);
                if (isVisibleFadeCodePoint(codePoint) && ++visibleRank > threshold) {
                    spanCount++;
                }
                index += Character.charCount(codePoint);
            }
            final int wideRank = visibleRank;
            final TransitionSpan[] spans = new TransitionSpan[spanCount];
            final int[] ranks = new int[spanCount];
            final SpannableString text = new SpannableString(widePlain);
            visibleRank = 0;
            int spanIndex = 0;
            for (int index = lineStart; index < widePlain.length(); ) {
                final int codePoint = widePlain.codePointAt(index);
                final int next = index + Character.charCount(codePoint);
                if (isVisibleFadeCodePoint(codePoint)) {
                    visibleRank++;
                    if (visibleRank > threshold) {
                        final TransitionSpan span = new TransitionSpan(255);
                        text.setSpan(span, index, next, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        spans[spanIndex] = span;
                        ranks[spanIndex] = visibleRank;
                        spanIndex++;
                    }
                }
                index = next;
            }
            return new TitleTransition(source, wideWidth, narrowWidth, text, spans, ranks,
                    wideRank, narrowRank, text, text, false);
        }

        /** True when this transition still describes the given title and slot widths. */
        public boolean matches(@Nullable String source, int wideWidthPx, int narrowWidthPx) {
            final int wide = Math.max(1, wideWidthPx);
            return mWideWidth == wide
                    && mNarrowWidth == Math.max(1, Math.min(narrowWidthPx, wide))
                    && (source == mSource || (source != null && source.equals(mSource)));
        }

        /** Changes per-letter alphas for this frame; does nothing in the snap fallbacks. */
        public void applyFraction(float fraction) {
            final TransitionSpan[] spans = mSpans;
            final int[] ranks = mRanks;
            if (spans == null || ranks == null) {
                return;
            }
            final float amount = fraction <= 0f ? 0f : (fraction >= 1f ? 1f : fraction);
            // The cut moves linearly between the two endpoint ranks, so no title is re-scanned.
            final float cutRank = mWideRank + (mNarrowRank - mWideRank) * amount;
            for (int i = 0; i < spans.length; i++) {
                final int alpha = transitionAlpha(cutRank - ranks[i]);
                if (spans[i].mAlpha != alpha) {
                    spans[i].mAlpha = alpha;
                }
            }
        }

        /**
         * Makes this frame's text the view's text. The view stores its own spannable wrapper,
         * so the identity check uses the wrapper it handed back; the span objects are shared.
         */
        public void attach(TextView view, float fraction) {
            final CharSequence target = textAt(fraction);
            if (mDisplayed != null && view.getText() == mDisplayed
                    && target == mDisplayedTarget) {
                return;
            }
            if (view.getText() != target) {
                view.setText(target, TextView.BufferType.SPANNABLE);
            }
            mDisplayed = view.getText();
            mDisplayedTarget = target;
        }

        private CharSequence textAt(float fraction) {
            if (mText != null) {
                return mText;
            }
            if (mHoldWide) {
                return mWideEndpoint;
            }
            return fraction < 0.5f ? mWideEndpoint : mNarrowEndpoint;
        }
    }

    /** Mutable alpha-only span: the end-state spans are reused and only their alpha changes. */
    private static final class TransitionSpan extends CharacterStyle {
        int mAlpha;

        TransitionSpan(int alpha) {
            mAlpha = alpha;
        }

        @Override
        public void updateDrawState(TextPaint tp) {
            tp.setAlpha(tp.getAlpha() * mAlpha / 255);
        }
    }

    /** Visible code points before {@code cut}, with the partially cut letter counted by fraction. */
    private static float visibleRankAt(String text, int lineStart, float cut) {
        int index = lineStart;
        int rank = 0;
        while (index < text.length()) {
            final int codePoint = text.codePointAt(index);
            final int next = index + Character.charCount(codePoint);
            final boolean visible = isVisibleFadeCodePoint(codePoint);
            if (next <= cut) {
                if (visible) {
                    rank++;
                }
            } else if (index < cut) {
                if (visible) {
                    rank += (cut - index) / (float) (next - index);
                }
                break;
            } else {
                break;
            }
            index = next;
        }
        return rank;
    }

    private static boolean isVisibleFadeCodePoint(int codePoint) {
        return codePoint != '\n' && codePoint != '\r'
                && !Character.isWhitespace(codePoint)
                && !Character.isSpaceChar(codePoint);
    }

    /**
     * Builds the visible prefix with the final three visible code points progressively faded.
     * Package-private so the overview card title renders exactly like a strip title.
     */
    @androidx.annotation.NonNull
    public static TitleRender buildFadedTitle(String text, int visibleEnd) {
        // Do not split a surrogate pair.
        if (visibleEnd > 0 && visibleEnd < text.length()
                && Character.isHighSurrogate(text.charAt(visibleEnd - 1))
                && Character.isLowSurrogate(text.charAt(visibleEnd))) {
            visibleEnd--;
        }
        // Fade the last actual character, not trailing whitespace.
        while (visibleEnd > 0 && Character.isWhitespace(text.charAt(visibleEnd - 1))) {
            visibleEnd--;
        }
        if (visibleEnd <= 0) {
            return new TitleRender("", true);
        }

        SpannableString visible = new SpannableString(text.substring(0, visibleEnd));
        // Shared with auto-complete rows and history popups: code points fade as one glyph
        // and spaces are skipped, so "... слабые м" fades "ы", "е" and "м" rather than
        // spending one of its three steps on the space.
        TextFade.fadeTail(visible, visible.length());
        return new TitleRender(visible, true);
    }

    /**
     * Natural width of a non-truncated title at the base cap.
     *
     * <p>This measures the source with {@link Paint} instead of building another {@link
     * StaticLayout}. A title that soft-wraps in two-line mode fills the base cap, so only its
     * explicit hard-broken lines can be narrower. The source is used rather than the rendered
     * text because the renderer inserts line breaks for soft wraps; those breaks must not be
     * mistaken for hard breaks here.</p>
     */
    public static int naturalTitleWidth(TextView tv, String text, int maxWidthPx) {
        if (text == null || text.isEmpty() || maxWidthPx <= 0) {
            return 0;
        }
        final String source = stripTrailingTruncationMarker(text);
        if (source.isEmpty()) {
            return 0;
        }
        final Paint paint = tv.getPaint();
        if (tv.getMaxLines() <= 1) {
            return Math.min(maxWidthPx,
                    ceilTextWidth(paint, source, 0, trimmedLineEnd(source, 0, source.length())));
        }
        return widestHardLine(paint, source, maxWidthPx);
    }

    private static int widestHardLine(Paint paint, String source, int maxWidthPx) {
        int max = 0;
        int lineStart = 0;
        for (int i = 0; i <= source.length(); i++) {
            if (!isHardLineBoundary(source, i)) {
                continue;
            }

            final int width = ceilTextWidth(paint, source, lineStart,
                    trimmedLineEnd(source, lineStart, i));
            if (width > maxWidthPx) {
                return maxWidthPx;
            }
            if (width > max) {
                max = width;
            }
            i = skipCrlfTail(source, i);
            lineStart = i + 1;
        }
        return max;
    }

    private static boolean isHardLineBoundary(String source, int index) {
        if (index == source.length()) {
            return true;
        }
        final char c = source.charAt(index);
        return c == '\n' || c == '\r';
    }

    private static int skipCrlfTail(String source, int index) {
        if (index >= source.length() || source.charAt(index) != '\r'
                || index + 1 >= source.length()) {
            return index;
        }
        return source.charAt(index + 1) == '\n' ? index + 1 : index;
    }

    /** End of a visible line, excluding the trailing whitespace the renderer trims. */
    private static int trimmedLineEnd(String text, int start, int end) {
        while (end > start && Character.isWhitespace(text.charAt(end - 1))) {
            end--;
        }
        return end;
    }

    private static int ceilTextWidth(Paint paint, String text, int start, int end) {
        if (start >= end) {
            return 0;
        }
        return (int) Math.ceil(paint.measureText(text, start, end));
    }

    private static boolean differs(@Nullable CharSequence current, @Nullable CharSequence next) {
        return current == null || next == null || !TextUtils.equals(current, next);
    }

    private static boolean areSpansEmpty(@Nullable Spanned spanned) {
        return spanned == null || spanned.getSpans(0, spanned.length(), Object.class).length == 0;
    }

    /** True when the rendered text and its fade spans are already what the view holds. */
    public static boolean sameTitleText(@Nullable CharSequence current,
                                  @Nullable CharSequence next) {
        if (current == next) {
            return true;
        }
        if (differs(current, next)) {
            return false;
        }
        final Spanned currentSpanned = current instanceof Spanned ? (Spanned) current : null;
        final Spanned nextSpanned = next instanceof Spanned ? (Spanned) next : null;
        if (currentSpanned == null || nextSpanned == null) {
            final Spanned spanned = currentSpanned != null ? currentSpanned : nextSpanned;
            return areSpansEmpty(spanned);
        }
        return TextFade.sameFades(currentSpanned, nextSpanned);
    }
}
