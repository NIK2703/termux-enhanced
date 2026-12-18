package com.termux.shared.termux.extrakeys;

import android.content.Context;
import android.graphics.Rect;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.R;

/**
 * Scroll container for the color scheme editor. Its {@link Content} column sizes the code field
 * to its content, keeping at least four lines, and constrains it to the height left in the
 * dialog's custom panel. When even the minimum layout does not fit, this ScrollView scrolls the
 * fixed controls instead. Vertical drags that begin on a scrollable code field go to the field's
 * own scroller rather than this container.
 */
public final class ColorSchemeEditorScrollView extends ScrollView {

    @Nullable
    private Content mContent;
    @Nullable
    private EditText mCodeField;
    private final Rect mCodeFieldRect = new Rect();
    private boolean mTouchInCodeField;
    private float mTouchDownY;

    public ColorSchemeEditorScrollView(@NonNull Context context) {
        super(context);
    }

    public ColorSchemeEditorScrollView(@NonNull Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
    }

    public ColorSchemeEditorScrollView(@NonNull Context context, @Nullable AttributeSet attrs,
                                      int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    @Override
    protected void onFinishInflate() {
        super.onFinishInflate();
        if (getChildCount() == 0 || !(getChildAt(0) instanceof Content)) {
            return;
        }
        mContent = (Content) getChildAt(0);
        final View field = mContent.findViewById(R.id.color_scheme_text);
        if (field instanceof EditText) {
            mCodeField = (EditText) field;
        }
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        final Content content = mContent;
        if (content != null) {
            final int heightMode = MeasureSpec.getMode(heightMeasureSpec);
            final int viewportHeight = heightMode == MeasureSpec.UNSPECIFIED
                ? -1
                : Math.max(0, MeasureSpec.getSize(heightMeasureSpec)
                    - getPaddingTop() - getPaddingBottom());
            content.setViewportHeight(viewportHeight);
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent event) {
        final int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            mTouchInCodeField = isInsideCodeField(event);
            mTouchDownY = event.getY();
        } else if (action == MotionEvent.ACTION_MOVE && mTouchInCodeField
                && mCodeField != null) {
            final float dy = mTouchDownY - event.getY();
            final boolean fieldCanScroll = dy > 0
                ? mCodeField.canScrollVertically(1)
                : dy < 0 && mCodeField.canScrollVertically(-1);
            if (fieldCanScroll) {
                return false;
            }
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            mTouchInCodeField = false;
        }
        return super.onInterceptTouchEvent(event);
    }

    private boolean isInsideCodeField(@NonNull MotionEvent event) {
        final EditText codeField = mCodeField;
        if (codeField == null || codeField.getVisibility() != View.VISIBLE) {
            return false;
        }
        codeField.getDrawingRect(mCodeFieldRect);
        offsetDescendantRectToMyCoords(codeField, mCodeFieldRect);
        return mCodeFieldRect.contains((int) event.getX(), (int) event.getY());
    }

    /**
     * Vertical editor column whose code field is measured against the viewport height supplied
     * by its enclosing {@link ColorSchemeEditorScrollView}.
     */
    public static final class Content extends LinearLayout {

        private static final int MIN_CODE_LINES = 4;

        private int mViewportHeight = -1;

        public Content(@NonNull Context context) {
            super(context);
        }

        public Content(@NonNull Context context, @Nullable AttributeSet attrs) {
            super(context, attrs);
        }

        public Content(@NonNull Context context, @Nullable AttributeSet attrs,
                       int defStyleAttr) {
            super(context, attrs, defStyleAttr);
        }

        private void setViewportHeight(int viewportHeight) {
            mViewportHeight = viewportHeight;
        }

        @Override
        protected void measureChildWithMargins(View child, int parentWidthMeasureSpec,
                int widthUsed, int parentHeightMeasureSpec, int heightUsed) {
            if (mViewportHeight >= 0 && child.getId() == R.id.color_scheme_text
                    && child instanceof EditText) {
                final ViewGroup.LayoutParams params = child.getLayoutParams();
                final ViewGroup.MarginLayoutParams margins =
                    params instanceof ViewGroup.MarginLayoutParams
                        ? (ViewGroup.MarginLayoutParams) params : null;
                final int verticalMargins = margins != null
                    ? margins.topMargin + margins.bottomMargin : 0;
                final int horizontalMargins = margins != null
                    ? margins.leftMargin + margins.rightMargin : 0;
                final int availableHeight = mViewportHeight - heightUsed
                    - getPaddingTop() - getPaddingBottom() - verticalMargins;
                final int cap = Math.max(minimumFieldHeight((EditText) child), availableHeight);
                final int childWidthMeasureSpec = getChildMeasureSpec(parentWidthMeasureSpec,
                    widthUsed + getPaddingLeft() + getPaddingRight() + horizontalMargins,
                    params.width);
                final int childHeightMeasureSpec =
                    MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST);
                child.measure(childWidthMeasureSpec, childHeightMeasureSpec);
                return;
            }
            super.measureChildWithMargins(child, parentWidthMeasureSpec, widthUsed,
                parentHeightMeasureSpec, heightUsed);
        }

        private static int minimumFieldHeight(@NonNull EditText codeField) {
            final int lineHeight = codeField.getLineHeight() > 0
                ? codeField.getLineHeight()
                : (int) Math.ceil(codeField.getTextSize() * 1.2f);
            final int minLines = codeField.getMinLines() > 0
                ? codeField.getMinLines() : MIN_CODE_LINES;
            return lineHeight * minLines
                + codeField.getCompoundPaddingTop() + codeField.getCompoundPaddingBottom();
        }
    }
}
