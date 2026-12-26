package com.termux.app.terminal.overview;

import android.content.Context;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.util.AttributeSet;
import android.widget.TextView;

import androidx.annotation.Nullable;

import com.termux.app.terminal.shared.FadeTextViewBase;
import com.termux.app.terminal.shared.TabTitleRenderer;
import com.termux.view.TextFade;

/**
 * Tab title that fades the last visible characters instead of drawing an ellipsis.
 *
 * <p>The session overview card is a compact copy of a tab-strip tab. It reuses the strip's
 * wrapping and fade algorithm so a title is truncated the same way in both places. The strip's
 * single-line and two-line modes are both supported. A flight ghost can also borrow an already
 * rendered title from the view it stands in for, which keeps its line breaks identical even when
 * the ghost's own padding would have produced a different soft break.</p>
 */
public class SessionOverviewTabTitleView extends FadeTextViewBase {

    private String mFullTitle = "";
    /**
     * True while this view carries a title rendered by another {@link TextView}. Flight ghosts
     * use this to keep the exact line breaks of the strip or card they represent instead of
     * re-wrapping the full title for their own width.
     */
    private boolean mPreRendered;
    /** Inputs of the last faded render, so unchanged refreshes do not relayout the TextView. */
    private boolean mRenderedValid;
    private String mRenderedFullTitle = "";
    private int mRenderedMaxWidth;
    private int mRenderedMaxLines;
    private float mRenderedTextSize;
    private int mRenderedPaintFlags;
    private float mRenderedTextScaleX;
    private float mRenderedLetterSpacing;
    @Nullable
    private Typeface mRenderedTypeface;

    public SessionOverviewTabTitleView(Context context) {
        this(context, null);
    }

    public SessionOverviewTabTitleView(Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, android.R.attr.textViewStyle);
    }

    public SessionOverviewTabTitleView(Context context, @Nullable AttributeSet attrs,
                                       int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        TextFade.applyPreWrappedContract(this);
        // The overview uses this title as a flying ghost above the terminal. Its Z offset keeps
        // it above the terminal snapshot, but the default background outline would make that
        // offset cast a shadow. A title never needs an outline.
        setOutlineProvider(null);
        markReady();
    }

    /** Sets the full title. The visible faded prefix is derived from the current width. */
    public void setFullTitle(@Nullable String title) {
        // A new full title always wins over a borrowed render, even when the text is unchanged.
        final boolean wasPreRendered = mPreRendered;
        mPreRendered = false;
        final String fullTitle = title == null ? "" : title;
        if (TextUtils.equals(mFullTitle, fullTitle) && !wasPreRendered) {
            return;
        }
        mFullTitle = fullTitle;
        renderTitle();
    }

    /**
     * Shows a title already rendered by another view, line breaks and fade spans included.
     *
     * <p>Flight ghosts call this for the strip or card view they stand in for. Re-rendering the
     * full title at the ghost's own padding would choose different soft breaks even when the
     * outer pill width and close-button position are identical.</p>
     */
    public void setPreRenderedTitle(@Nullable CharSequence title) {
        mPreRendered = true;
        mRenderedValid = false;
        TextFade.applyPreWrappedContract(this);
        super.setText(title == null ? "" : title, BufferType.SPANNABLE);
    }

    /** Recomputes the faded prefix after the text size or padding changed. */
    public void refreshTitle() {
        if (mPreRendered) {
            return;
        }
        renderTitle();
    }

    @Override
    protected void onMaxLinesChanged() {
        // A line-count change alters the wrapping and the fade point. The overview applies
        // maxLines before its first layout, so this is also what keeps the single/double-line
        // preference from leaving a one-line render in a two-line pill.
        renderTitle();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w != oldw) {
            renderTitle();
        }
    }

    private void renderTitle() {
        if (mPreRendered) {
            return;
        }
        // A theme, inflation attribute, or line-count change may have installed an ellipsis
        // since the last render; clear it and stop platform re-wrapping before the TextView
        // measures the faded prefix.
        TextFade.applyPreWrappedContract(this);
        if (getWidth() <= 0) {
            // The pill width is not known until the first layout. Rendering the raw title here
            // would make TextView build a throwaway full-title layout during measure; wait for
            // onSizeChanged() and build the faded prefix once at the real width.
            return;
        }
        final int maxWidth = getWidth() - getPaddingStart() - getPaddingEnd();
        final int maxLines = getMaxLines();
        final float textSize = getTextSize();
        final int paintFlags = getPaintFlags();
        final float textScaleX = getTextScaleX();
        final float letterSpacing = getLetterSpacing();
        final Typeface typeface = getTypeface();
        if (mRenderedValid
                && mRenderedMaxWidth == maxWidth
                && mRenderedMaxLines == maxLines
                && mRenderedPaintFlags == paintFlags
                && Float.compare(mRenderedTextSize, textSize) == 0
                && Float.compare(mRenderedTextScaleX, textScaleX) == 0
                && Float.compare(mRenderedLetterSpacing, letterSpacing) == 0
                && mRenderedTypeface == typeface
                && TextUtils.equals(mRenderedFullTitle, mFullTitle)) {
            return;
        }
        final TabTitleRenderer.TitleRender render =
                TabTitleRenderer.renderTitle(this, mFullTitle, maxWidth);
        // renderTitle() also strips a truncation marker added by the title producer and fades
        // the last real code points.
        mRenderedValid = true;
        mRenderedFullTitle = mFullTitle;
        mRenderedMaxWidth = maxWidth;
        mRenderedMaxLines = maxLines;
        mRenderedTextSize = textSize;
        mRenderedPaintFlags = paintFlags;
        mRenderedTextScaleX = textScaleX;
        mRenderedLetterSpacing = letterSpacing;
        mRenderedTypeface = typeface;
        super.setText(render.text, BufferType.SPANNABLE);
    }
}
