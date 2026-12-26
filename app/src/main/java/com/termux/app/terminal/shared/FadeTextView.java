package com.termux.app.terminal.shared;

import android.content.Context;
import android.util.AttributeSet;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.view.TextFade;

/**
 * TextView that replaces the platform ellipsis with the shared alpha fade.
 *
 * <p>The text wraps to at most {@code maxLines} lines and the last visible code points fade
 * out, so the cut always lands at the end of the last visible line instead of at a line
 * boundary inside the text.</p>
 */
public class FadeTextView extends FadeTextViewBase {

    @NonNull private String mFullText = "";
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
        markReady();
    }

    @Override
    public void setText(CharSequence text, BufferType type) {
        if (!isReady() || mRendering) {
            super.setText(text, type);
            return;
        }
        mFullText = text == null ? "" : text.toString();
        render();
    }

    @Override
    protected void onMaxLinesChanged() {
        render();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (isReady() && w != oldw) {
            render();
        }
    }

    private void render() {
        if (!isReady() || mRendering) {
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
