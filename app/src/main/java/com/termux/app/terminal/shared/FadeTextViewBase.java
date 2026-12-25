package com.termux.app.terminal.shared;

import android.content.Context;
import android.util.AttributeSet;
import android.widget.TextView;

import androidx.annotation.Nullable;

/**
 * Shared base for the fade/truncation title text views.
 *
 * <p>TextView's own construction may call {@link #setMaxLines(int)} before the subclass has applied
 * its fade contract. The base tracks that construction boundary so a line-count change only
 * triggers a re-render once the subclass is ready, and both subclasses share the changed-lines
 * detection.</p>
 */
public abstract class FadeTextViewBase extends TextView {

    private boolean mReady;

    protected FadeTextViewBase(Context context) {
        this(context, null);
    }

    protected FadeTextViewBase(Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, android.R.attr.textViewStyle);
    }

    protected FadeTextViewBase(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    /** Marks construction complete so later max-lines changes can re-render. */
    protected final void markReady() {
        mReady = true;
    }

    protected final boolean isReady() {
        return mReady;
    }

    @Override
    public void setMaxLines(int maxLines) {
        final boolean changed = getMaxLines() != maxLines;
        super.setMaxLines(maxLines);
        if (mReady && changed) {
            onMaxLinesChanged();
        }
    }

    /** Called after a line-count change once the view is ready. */
    protected abstract void onMaxLinesChanged();
}
