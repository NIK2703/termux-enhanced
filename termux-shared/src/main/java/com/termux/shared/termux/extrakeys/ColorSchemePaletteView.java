package com.termux.shared.termux.extrakeys;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * The 16 ANSI colors ({@code color0}..{@code color15}) of a terminal color scheme, drawn as a
 * two-row by eight-column table — the swatch shown opposite every entry of the color-scheme
 * picker. Top row is the dim half (0-7), bottom the bright half (8-15).
 *
 * <p>A custom {@link View}, not sixteen child views: the swatch is rebound on every list scroll
 * and sixteen nested views would mean sixteen measure/layout/draw passes for sixteen rectangles.
 * Cells are drawn edge to edge from one float grid so neighbours share boundaries exactly (no
 * seams); only the outer frame is inset by half a stroke.
 */
public class ColorSchemePaletteView extends View {

    /** ANSI colors per row: black, red, green, yellow, blue, magenta, cyan, white. */
    public static final int COLUMNS = 8;
    /** Dim half on top, bright half below. */
    public static final int ROWS = 2;
    /** {@code color0}..{@code color15}. */
    public static final int CELL_COUNT = COLUMNS * ROWS;

    /** Called when the user taps one of the palette cells. */
    public interface OnCellClickListener {
        void onCellClick(int index, int color);
    }

    /** Cell size used when the view is measured with {@code wrap_content}. */
    private static final float CELL_WIDTH_DP = 12f;
    private static final float CELL_HEIGHT_DP = 11f;

    private final int[] mColors = new int[CELL_COUNT];
    private final Paint mCellPaint = new Paint();
    private final Paint mFramePaint = new Paint();
    private final Paint mSelectionPaint = new Paint();

    private final float mDefaultWidth;
    private final float mDefaultHeight;
    private final float mSelectionStrokeWidth;

    private int mFrameColor;
    private boolean mHasColors;
    @Nullable
    private OnCellClickListener mCellClickListener;
    private int mSelectedCell = -1;
    private int mTouchCell = -1;

    public ColorSchemePaletteView(Context context) {
        this(context, null);
    }

    public ColorSchemePaletteView(Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public ColorSchemePaletteView(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);

        final float density = getResources().getDisplayMetrics().density;
        mDefaultWidth = CELL_WIDTH_DP * COLUMNS * density;
        mDefaultHeight = CELL_HEIGHT_DP * ROWS * density;

        // No anti-aliasing on the fills: half-covered edge pixels would show up as the background
        // bleeding through the seam between two cells.
        mCellPaint.setStyle(Paint.Style.FILL);
        mCellPaint.setAntiAlias(false);

        mFramePaint.setStyle(Paint.Style.STROKE);
        mFramePaint.setAntiAlias(false);
        mFramePaint.setStrokeWidth(Math.max(1f, density));

        mSelectionStrokeWidth = Math.max(2f, 2f * density);
        mSelectionPaint.setStyle(Paint.Style.STROKE);
        mSelectionPaint.setAntiAlias(false);
        mSelectionPaint.setStrokeWidth(mSelectionStrokeWidth);
    }

    /**
     * Set the colors to draw, indexed by ANSI color number.
     *
     * @param colors at least {@link #CELL_COUNT} colors; extra entries are ignored.
     */
    public void setPalette(@Nullable int[] colors) {
        mHasColors = colors != null && colors.length >= CELL_COUNT;
        if (mHasColors) {
            System.arraycopy(colors, 0, mColors, 0, CELL_COUNT);
        }
        invalidate();
    }

    /**
     * Frame color around the table: ideally a blend of the scheme's own foreground and
     * background, so it reads on any background without importing a foreign color.
     */
    public void setFrameColor(int color) {
        mFrameColor = color;
        invalidate();
    }

    /** Make cells tappable, reporting the ANSI index and current color of the tapped cell. */
    public void setOnCellClickListener(@Nullable OnCellClickListener listener) {
        mCellClickListener = listener;
        if (listener == null) {
            mTouchCell = -1;
        }
    }

    /** Highlight one cell, or pass {@code -1} to clear the highlight. */
    public void setSelectedCell(int index) {
        final int selected = index >= 0 && index < CELL_COUNT ? index : -1;
        if (mSelectedCell == selected) {
            return;
        }
        mSelectedCell = selected;
        invalidate();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        setMeasuredDimension(
                resolveSize(Math.round(mDefaultWidth), widthMeasureSpec),
                resolveSize(Math.round(mDefaultHeight), heightMeasureSpec));
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        if (!mHasColors) {
            return;
        }

        final int width = getWidth();
        final int height = getHeight();
        if (width <= 0 || height <= 0) {
            return;
        }

        final float cellWidth = (float) width / COLUMNS;
        final float cellHeight = (float) height / ROWS;

        for (int row = 0; row < ROWS; row++) {
            final float top = row * cellHeight;
            final float bottom = (row == ROWS - 1) ? height : top + cellHeight;
            for (int column = 0; column < COLUMNS; column++) {
                final float left = column * cellWidth;
                final float right = (column == COLUMNS - 1) ? width : left + cellWidth;
                mCellPaint.setColor(mColors[row * COLUMNS + column]);
                canvas.drawRect(left, top, right, bottom, mCellPaint);
            }
        }

        if (mSelectedCell >= 0 && mSelectedCell < CELL_COUNT) {
            final int row = mSelectedCell / COLUMNS;
            final int column = mSelectedCell % COLUMNS;
            final float left = column * cellWidth;
            final float top = row * cellHeight;
            final float right = (column == COLUMNS - 1) ? width : left + cellWidth;
            final float bottom = (row == ROWS - 1) ? height : top + cellHeight;
            final float inset = mSelectionStrokeWidth / 2f;
            final int cellColor = mColors[mSelectedCell];
            mSelectionPaint.setColor(ColorSchemeUtils.isColorLight(cellColor)
                    ? Color.BLACK : Color.WHITE);
            canvas.drawRect(left + inset, top + inset, right - inset, bottom - inset,
                    mSelectionPaint);
        }

        if (Color.alpha(mFrameColor) != 0) {
            final float inset = mFramePaint.getStrokeWidth() / 2f;
            mFramePaint.setColor(mFrameColor);
            canvas.drawRect(inset, inset, width - inset, height - inset, mFramePaint);
        }
    }

    @Override
    public boolean onTouchEvent(@NonNull MotionEvent event) {
        if (mCellClickListener == null || !mHasColors) {
            return super.onTouchEvent(event);
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mTouchCell = cellAt(event.getX(), event.getY());
                return mTouchCell >= 0;
            case MotionEvent.ACTION_MOVE:
                return mTouchCell >= 0;
            case MotionEvent.ACTION_UP:
                final int cell = cellAt(event.getX(), event.getY());
                if (cell >= 0 && cell == mTouchCell) {
                    setSelectedCell(cell);
                    mCellClickListener.onCellClick(cell, mColors[cell]);
                }
                mTouchCell = -1;
                return true;
            case MotionEvent.ACTION_CANCEL:
                mTouchCell = -1;
                return true;
            default:
                return super.onTouchEvent(event);
        }
    }

    private int cellAt(float x, float y) {
        final int width = getWidth();
        final int height = getHeight();
        if (width <= 0 || height <= 0 || x < 0 || y < 0 || x >= width || y >= height) {
            return -1;
        }
        final int column = Math.min(COLUMNS - 1, (int) (x * COLUMNS / width));
        final int row = Math.min(ROWS - 1, (int) (y * ROWS / height));
        return row * COLUMNS + column;
    }
}
