package com.termux.app.terminal.shared;

import android.content.Context;
import android.util.AttributeSet;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * TextView that replaces the platform ellipsis with the shared alpha fade.
 *
 * <p>The text wraps to at most {@code maxLines} lines and the last visible code points fade
 * out, so the cut always lands at the end of the last visible line instead of at a line
 * boundary inside the text.</p>
 */
public class FadeTextView extends TextView {

    @NonNull private String mFullText = "";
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
        setRenderedText(TabTitleRenderer.renderFadedText(this, mFullText, width, maxLines).text);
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
