package com.termux.app.terminal.shared;

import android.content.Context;
import android.graphics.Paint;
import android.text.SpannableString;
import android.text.TextPaint;
import android.util.AttributeSet;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * TextView that replaces the platform ellipsis with the shared alpha fade.
 *
 * <p>{@link Truncation#END} uses the tab title renderer: the text wraps to at most
 * {@code maxLines} lines and the last visible code points fade out. {@link Truncation#MIDDLE}
 * keeps a prefix and a suffix on two lines and fades both cut edges, so a long path still
 * shows its root and its final segment.</p>
 */
public class FadeTextView extends TextView {

    public enum Truncation { END, MIDDLE }

    @NonNull private String mFullText = "";
    @NonNull private Truncation mTruncation = Truncation.END;
    private boolean mReady;
    private boolean mRendering;

    public FadeTextView(Context context) {
        this(context, null);
    }

    public FadeTextView(Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, android.R.attr.textViewStyle);
    }

    public FadeTextView(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        TextFade.applyFadeContract(this);
        mReady = true;
    }

    /** Choose where the text is cut. END is the default. */
    public void setTruncation(@NonNull Truncation truncation) {
        if (mTruncation == truncation) {
            return;
        }
        mTruncation = truncation;
        render();
    }

    @Override
    public void setText(CharSequence text, BufferType type) {
        if (!mReady || mRendering) {
            super.setText(text, type);
            return;
        }
        mFullText = text == null ? "" : text.toString();
        render();
    }

    @Override
    public void setMaxLines(int maxLines) {
        final boolean changed = getMaxLines() != maxLines;
        super.setMaxLines(maxLines);
        if (mReady && changed) {
            render();
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (mReady && w != oldw) {
            render();
        }
    }

    private void render() {
        if (!mReady || mRendering) {
            return;
        }
        final int width = getWidth() - getPaddingStart() - getPaddingEnd();
        final int maxLines = getMaxLines();
        if (width <= 0 || maxLines <= 0 || mFullText.isEmpty()) {
            setRenderedText(mFullText);
            return;
        }
        final TabTitleRenderer.TitleRender end =
                TabTitleRenderer.renderFadedText(this, mFullText, width, maxLines);
        if (shouldRenderEnd(end, maxLines)) {
            setRenderedText(end.text);
            return;
        }
        setRenderedText(middleTruncatedText(mFullText, width, maxLines, end));
    }

    /** End-mode result is final for one-line titles, explicit END mode and hard line breaks. */
    private boolean shouldRenderEnd(@NonNull TabTitleRenderer.TitleRender end, int maxLines) {
        return mTruncation == Truncation.END || !end.truncated || maxLines < 2
                || mFullText.indexOf('\n') >= 0 || mFullText.indexOf('\r') >= 0;
    }

    /** Back a cut point off a surrogate pair so that neither half is orphaned. */
    private static int backOffSplitSurrogate(String text, int index) {
        if (Character.isHighSurrogate(text.charAt(index - 1))
                && Character.isLowSurrogate(text.charAt(index))) {
            return index - 1;
        }
        return index;
    }

    /** Move a cut point past a surrogate pair so that neither half is orphaned. */
    private static int advancePastSplitSurrogate(String text, int index) {
        if (index > 0 && index < text.length()
                && Character.isHighSurrogate(text.charAt(index - 1))
                && Character.isLowSurrogate(text.charAt(index))) {
            return index + 1;
        }
        return index;
    }

    /**
     * Two-line middle truncation. Falls back to the already rendered END result (fade spans
     * included) whenever both edges cannot fit, so the fallback never loses the fade and never
     * builds a second {@code StaticLayout}.
     */
    @NonNull
    private CharSequence middleTruncatedText(@NonNull String text, int width, int maxLines,
                                             @NonNull TabTitleRenderer.TitleRender end) {
        final TextPaint paint = getPaint();
        int prefixEnd = paint.breakText(text, 0, text.length(), true, width, null);
        if (prefixEnd <= 0 || prefixEnd >= text.length()) {
            return end.text;
        }
        // Never split a surrogate pair.
        prefixEnd = backOffSplitSurrogate(text, prefixEnd);
        if (prefixEnd <= 0) {
            return end.text;
        }

        int suffixStart = suffixStart(paint, text, width);
        // Never split a surrogate pair.
        suffixStart = advancePastSplitSurrogate(text, suffixStart);
        if (suffixStart >= text.length()) {
            return end.text;
        }

        if (prefixEnd >= suffixStart) {
            // The two edges overlap: all text fits when split at the first line's edge.
            if (paint.measureText(text, prefixEnd, text.length()) > width) {
                return end.text;
            }
            return new SpannableString(text.substring(0, prefixEnd) + "\n"
                    + text.substring(prefixEnd));
        }

        final String prefix = text.substring(0, prefixEnd);
        final String suffix = text.substring(suffixStart);
        final SpannableString visible = new SpannableString(prefix + "\n" + suffix);
        TextFade.fadeTail(visible, prefix.length());
        TextFade.fadeHead(visible, prefix.length() + 1, visible.length());
        return visible;
    }

    /** Smallest index whose suffix fits one line of {@code width}. */
    private static int suffixStart(@NonNull Paint paint, @NonNull String text, int width) {
        int low = 0;
        int high = text.length();
        while (low < high) {
            final int mid = (low + high) >>> 1;
            if (paint.measureText(text, mid, text.length()) <= width) {
                high = mid;
            } else {
                low = mid + 1;
            }
        }
        return low;
    }

    private void setRenderedText(@NonNull CharSequence text) {
        mRendering = true;
        try {
            super.setText(text, BufferType.SPANNABLE);
        } finally {
            mRendering = false;
        }
    }
}
