package com.termux.app.terminal.pager;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.text.TextPaint;
import android.util.AttributeSet;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.app.terminal.ui.TermuxColorSchemeManager;

import java.util.ArrayList;
import java.util.List;

/**
 * Draws the directory list of the right-swipe picker over the placeholder page.
 *
 * <p>Rows are painted straight onto the page rather than built as child views: the list lives for
 * one gesture (≤ ten rows) and a Canvas pass avoids the inflation/layout a {@code LinearLayout}
 * would cost on the swipe's critical path. Geometry comes verbatim from
 * {@link DirectoryPickerLayout.Result}, so drawing and hit-testing in
 * {@link DirectoryPickerController} cannot disagree about where a row is.
 *
 * <p>Rows are drawn at their canonical, fully-revealed geometry; how much of the list is on screen
 * is a horizontal translation of this view (see {@link #setRevealedWidth(float)}). While the page
 * is only partially revealed, {@code onDraw()} also anchors a gradient at the page's clipped left
 * edge — the boundary with the left terminal — fading every row, the highlight fill and the
 * separators into transparency over {@link #setEdgeFadeWidth(float)} px, so the reveal cuts the
 * content softly instead of on a hard line. That gradient moves with the reveal, so the display
 * list is re-recorded per reveal frame (only then; a fully revealed page installs no shader).
 *
 * <p>Every history path shares the long prefix ({@code /data/data/com.termux/files/home/…}), so the
 * <em>tail</em> identifies the entry: labels are right-aligned and the head runs off-screen —
 * truncation by the page's clip, with no {@code ellipsize()}. No background is painted; only the
 * highlighted row gets a fill.
 */
public final class DirectoryPickerView extends View {

    private final TextPaint mTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    /**
     * Separate paint at reduced alpha for rows the release fade takes away, so the row the fade
     * keeps is drawn pixel-identically to its pre-release picture.
     */
    private final TextPaint mFadeTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mSeparatorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /**
     * {@link #mSeparatorPaint} at reduced alpha: separators are only drawn for non-highlighted
     * rows, so during a fade every drawn separator belongs to a leaving row.
     */
    private final Paint mFadeSeparatorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mRowRect = new RectF();

    private final ArrayList<String> mItems = new ArrayList<>();
    /**
     * Cached label widths, px — measured once per item set (and on a text-size change) so the draw
     * pass never measures text. Indexed alongside {@link #mMeasuredLabels}.
     */
    private float[] mLabelWidths = new float[0];
    /**
     * The labels {@link #mLabelWidths} belongs to, so a new item set can be recognised as a prefix
     * of the measured one (see {@link #premeasure}).
     */
    private final ArrayList<String> mMeasuredLabels = new ArrayList<>();

    @Nullable
    private DirectoryPickerLayout.Result mLayout;
    private int mHighlight = -1;

    /**
     * Row the release fade leaves alone; {@code -1} = none was selected, so every row fades. Set on
     * finger lift so the choice stays legible while the unselected rows leave. See
     * {@code DirectoryPickerController#beginRowFadeOut}.
     */
    private int mFadeKeepRow = -1;
    /**
     * Opacity multiplier for every row but {@link #mFadeKeepRow}: 1 = no fade (this, not
     * {@code mFadeKeepRow == -1}, says whether a fade is running). A <em>multiplier</em>, not an
     * alpha: {@code Paint.setAlpha()} overwrites the alpha baked into the colour rather than
     * scaling it, and the scheme's colours are not all opaque. Re-derived at the top of every
     * draw pass, so a fade can never leave a stale alpha behind.
     */
    private float mRowFadeAlpha = 1f;

    private float mPaddingH;
    private float mCornerRadius;
    /**
     * Width of the gradient at the page's clipped left edge, px: rows, the highlight fill and the
     * separators fade to transparency over this span so a reveal over the left terminal does not
     * cut them on a hard line.
     */
    private float mEdgeFadeWidth;
    /** Colours as installed by {@link #setColors}; the edge shaders bake them in. */
    private int mTextColor = Color.BLACK;
    private int mFillColor = Color.BLACK;
    private int mSeparatorColor = Color.BLACK;

    /**
     * View-local x the edge shaders are currently translated to; {@code NaN} when the shaders must
     * be (re)built or have not been positioned yet. Shader objects are reused for the whole
     * gesture and only their local matrix moves with the reveal.
     */
    private float mShaderEdge = Float.NaN;
    private final Matrix mShaderMatrix = new Matrix();
    @Nullable
    private LinearGradient mTextEdgeShader;
    @Nullable
    private LinearGradient mFillEdgeShader;
    @Nullable
    private LinearGradient mSeparatorEdgeShader;
    /** Whether the edge shaders are currently installed on the paints. */
    private boolean mShadersInstalled;
    /**
     * Width of the revealed part of this page, px — applied as a translation of the whole view
     * (see {@link #applyRevealTranslation()}), not as a row length. {@link Float#MAX_VALUE} means
     * "not constrained" (fully settled).
     */
    private float mRevealedWidth = Float.MAX_VALUE;

    public DirectoryPickerView(Context context) {
        this(context, null);
    }

    public DirectoryPickerView(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        mTextPaint.setStyle(Paint.Style.FILL);
        mFadeTextPaint.setStyle(Paint.Style.FILL);
        mFillPaint.setStyle(Paint.Style.FILL);
        mSeparatorPaint.setStyle(Paint.Style.STROKE);
        mSeparatorPaint.setStrokeWidth(1f);
        mFadeSeparatorPaint.setStyle(Paint.Style.STROKE);
        mFadeSeparatorPaint.setStrokeWidth(1f);
    }

    /**
     * Text size in px.
     *
     * <p>Identity early-out matters: the controller sets this on every bind, and the old body
     * re-measured the <em>previous</em> gesture's list — up to ten labels only to discard them and
     * drop the {@link #premeasure} width cache. A real change still clears
     * {@link #mMeasuredLabels}, which is what makes the next measure run instead of reuse.
     */
    public void setLabelTextSize(float px) {
        if (mTextPaint.getTextSize() == px && mFadeTextPaint.getTextSize() == px) {
            return;
        }
        mTextPaint.setTextSize(px);
        mFadeTextPaint.setTextSize(px);
        // The cached widths are in the old size, so they must not be reused.
        mMeasuredLabels.clear();
        invalidate();
    }

    /** Horizontal padding inside a row and the corner radius of the highlight, in px. */
    public void setMetrics(float paddingH, float cornerRadius) {
        mPaddingH = paddingH;
        mCornerRadius = cornerRadius;
        invalidate();
    }

    /**
     * Width of the gradient that fades rows, separators and the highlight fill out at the page's
     * clipped left edge while the page is partially revealed, in px (0 disables the fade).
     */
    public void setEdgeFadeWidth(float px) {
        final float clamped = Math.max(0f, px);
        if (clamped == mEdgeFadeWidth) {
            return;
        }
        mEdgeFadeWidth = clamped;
        dropEdgeShaders();
        invalidate();
    }

    public void setColors(int textColor, int highlightFill, int separatorColor) {
        if (textColor == mTextColor && highlightFill == mFillColor
                && separatorColor == mSeparatorColor) {
            return;
        }
        mTextPaint.setColor(textColor);
        mFadeTextPaint.setColor(textColor);
        mFillPaint.setColor(highlightFill);
        mSeparatorPaint.setColor(separatorColor);
        mFadeSeparatorPaint.setColor(separatorColor);
        mTextColor = textColor;
        mFillColor = highlightFill;
        mSeparatorColor = separatorColor;
        // The edge shaders bake the colours in, so a restyle must rebuild (or drop) them; the fade
        // alphas are re-derived at the top of every draw pass.
        dropEdgeShaders();
        invalidate();
    }

    /** Forget cached edge shaders after a colour or fade-width change. */
    private void dropEdgeShaders() {
        if (mShadersInstalled) {
            clearEdgeShaders();
        }
        mTextEdgeShader = null;
        mFillEdgeShader = null;
        mSeparatorEdgeShader = null;
        mShaderEdge = Float.NaN;
    }

    /**
     * Install a new list + geometry. Pass an empty list (or a null layout) to clear.
     *
     * <p>Labels are measured here — or reused from {@link #premeasure} — so the per-frame draw pass
     * never touches the font engine.
     */
    public void setItems(@NonNull List<String> items, @Nullable DirectoryPickerLayout.Result layout) {
        mItems.clear();
        mItems.addAll(items);
        mLayout = layout;
        mHighlight = -1;
        // A new item set is a new gesture: the previous release fade is meaningless here, and a
        // recycled view may still carry it.
        mFadeKeepRow = -1;
        mRowFadeAlpha = 1f;
        // Reuse the widths when this list is a prefix of the measured one (the normal case: the
        // controller pre-measures the full history and this call installs its first `rows` entries);
        // only a history that changed in between pays for the shaping.
        if (!isMeasuredPrefix()) {
            measureInto(mItems);
        }
        invalidate();
    }

    /**
     * Measure the labels of {@code items} without installing them, so the widths are already known
     * when a gesture starts — {@link #setItems} runs on the reveal's critical frame, where up to
     * ten shaping calls must not land. Reuses the cache when {@code items} is a prefix of what it
     * covers (the view is recycled between gestures and history rarely changes).
     */
    public void premeasure(@NonNull List<String> items) {
        if (isMeasuredPrefixOf(items)) {
            return;
        }
        measureInto(items);
    }

    /** @return true if {@link #mLabelWidths} already covers {@code items} entry by entry. */
    private boolean isMeasuredPrefixOf(@NonNull List<String> items) {
        final int count = items.size();
        if (count > mMeasuredLabels.size()) {
            return false;
        }
        for (int i = 0; i < count; i++) {
            if (!java.util.Objects.equals(items.get(i), mMeasuredLabels.get(i))) {
                return false;
            }
        }
        return true;
    }

    /** @return true if {@link #mLabelWidths} already covers {@link #mItems} entry by entry. */
    private boolean isMeasuredPrefix() {
        return isMeasuredPrefixOf(mItems);
    }

    /** Highlight the row under the finger; {@code -1} clears it. */
    public void setHighlight(int index) {
        if (index == mHighlight) {
            return;
        }
        mHighlight = index;
        invalidate();
    }

    /**
     * Fade every row except {@code keepRow} to {@code alpha} (0 = gone, 1 = no fade).
     *
     * <p>Applied per row in {@link #onDraw} via the dedicated fade paints; the selected row is
     * never dimmed. The fade is 50 ms, once per gesture. Alphas are derived at the top of the next
     * draw pass, so an ended/cancelled fade cannot leave anything behind.
     *
     * @param keepRow row left untouched, or {@code -1} to fade them all.
     */
    public void setRowFade(int keepRow, float alpha) {
        final float clamped = Math.max(0f, Math.min(1f, alpha));
        if (keepRow == mFadeKeepRow && clamped == mRowFadeAlpha) {
            return;
        }
        mFadeKeepRow = keepRow;
        mRowFadeAlpha = clamped;
        invalidate();
    }

    /**
     * How much of this page is on screen, in px — the list is revealed together with the page.
     * Pass {@link Float#MAX_VALUE} (or anything past the view's width) for the fully revealed
     * picture.
     */
    public void setRevealedWidth(float px) {
        final float clamped = Math.max(0f, px);
        if (clamped == mRevealedWidth) {
            return;
        }
        mRevealedWidth = clamped;
        applyRevealTranslation();
        // The edge fade is anchored to the page's clipped left edge, so a reveal frame moves the
        // gradient along with the translation and needs a fresh draw pass (see class doc). The
        // translation itself is a render-node property and needs no invalidation.
        if ((mEdgeFadeWidth > 0f || mShadersInstalled)
                && getVisibility() == VISIBLE && canDraw(mLayout)) {
            invalidate();
        }
    }

    /**
     * Express the reveal as a horizontal translation of the whole row block:
     * {@code translationX = revealed − width}, so exactly the right {@code revealed} pixels stay
     * inside the page and the page's bounds clip the rest — the same mechanism that truncates an
     * over-long path. A translation is a render-node property, so the view itself does not re-lay
     * out; the draw pass is invalidated only to move the edge-fade gradient (see onDraw).
     */
    private void applyRevealTranslation() {
        final float width = getWidth();
        // Not laid out yet: bind() pushes a reveal while the page is still being measured; the
        // width is real by onSizeChanged, which re-applies it.
        if (width <= 0f) {
            return;
        }
        // Math.min keeps the "unconstrained" default (and any over-wide value) at translation 0.
        setTranslationX(Math.min(mRevealedWidth, width) - width);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        applyRevealTranslation();
    }

    /**
     * Measure {@code items} into the width cache, so the draw pass can right-align without touching
     * the font engine. Called on install, on a text-size change and by {@link #premeasure} — never
     * per frame.
     */
    private void measureInto(@NonNull List<String> items) {
        final int count = items.size();
        if (mLabelWidths.length < count) {
            mLabelWidths = new float[count];
        }
        for (int i = 0; i < count; i++) {
            mLabelWidths[i] = mTextPaint.measureText(items.get(i));
        }
        mMeasuredLabels.clear();
        mMeasuredLabels.addAll(items);
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);
        final DirectoryPickerLayout.Result layout = mLayout;
        if (!canDraw(layout)) {
            return;
        }

        // Canonical (fully revealed) geometry; the reveal is the view's own translation and the
        // page's bounds clip the rest. The only part that depends on the reveal is the edge fade
        // below, which is anchored at the clip line.
        final float rowWidth = getWidth();
        if (rowWidth <= 0f) {
            return;
        }

        final int rowCount = Math.min(mItems.size(), layout.rows);
        final float rowHeight = layout.rowHeight;
        final float textRight = rowWidth - mPaddingH;
        // Vertically centre the text: the baseline sits at half the row plus half the font's own
        // ascent/descent span, which keeps it optically centred for any typeface.
        final float baselineOffset = (rowHeight - (mTextPaint.descent() + mTextPaint.ascent())) / 2f;

        // The reveal slides the page's left edge — the boundary with the left terminal — across the
        // content, and the page's bounds clip everything left of it. View-local x = revealStart is
        // that clip line, so the gradient anchored there turns the cut into a fade to transparency.
        final float revealStart = edgeFadeStart(rowWidth);
        final boolean edgeFade = revealStart > 0f && mEdgeFadeWidth > 0f;

        // Release fade: only the two dedicated fade paints are touched, re-derived from
        // mRowFadeAlpha on every pass; the ordinary paints keep setColors()'s values untouched.
        final boolean rowFading = mRowFadeAlpha < 1f;
        preparePaints(rowFading, edgeFade, revealStart);

        for (int i = 0; i < rowCount; i++) {
            drawRow(canvas, layout, i, rowWidth, rowHeight, textRight, baselineOffset, rowFading);
        }
    }

    /** View-local x of the page's clipped left edge; 0 when the page is fully revealed. */
    private float edgeFadeStart(float width) {
        return width - Math.min(mRevealedWidth, width);
    }

    private boolean canDraw(@Nullable DirectoryPickerLayout.Result layout) {
        return layout != null && layout.hasList() && !mItems.isEmpty();
    }

    /**
     * Put the paints into the state this pass needs: the edge-fade shaders (anchored at the moving
     * clip line) and the release-fade alphas. Edge shaders are removed once the page settles and
     * fade alphas are recomputed whenever a fade is active, so a drawn paint never keeps a stale
     * shader or alpha from the previous pass.
     */
    private void preparePaints(boolean rowFading, boolean edgeFade, float revealStart) {
        if (edgeFade) {
            installEdgeShaders(revealStart);
            // The shaders carry the colours' own alpha, so the ordinary paints only scale on top
            // of them; the release fade is the same multiplier on the fade paints.
            mTextPaint.setAlpha(255);
            mFillPaint.setAlpha(255);
            mSeparatorPaint.setAlpha(255);
            final int fadeAlpha = rowFading ? Math.round(255f * mRowFadeAlpha) : 255;
            mFadeTextPaint.setAlpha(fadeAlpha);
            mFadeSeparatorPaint.setAlpha(fadeAlpha);
            return;
        }
        if (mShadersInstalled) {
            clearEdgeShaders();
        }
        if (rowFading) {
            mFadeTextPaint.setAlpha(Math.round(Color.alpha(mTextColor) * mRowFadeAlpha));
            mFadeSeparatorPaint.setAlpha(Math.round(Color.alpha(mSeparatorColor) * mRowFadeAlpha));
        }
    }

    /**
     * Install the three edge shaders (text, highlight fill, separators) — the same alpha ramp from
     * transparent at the clip line to the paint's own colour at {@code revealStart + fade width}.
     * The shader objects are built once per colour/fade width; only their local matrix follows the
     * moving boundary, and they are re-attached whenever a previous pass removed them.
     */
    private void installEdgeShaders(float revealStart) {
        if (mTextEdgeShader == null) {
            mTextEdgeShader = makeEdgeShader(mEdgeFadeWidth, mTextColor);
            mFillEdgeShader = makeEdgeShader(mEdgeFadeWidth, mFillColor);
            mSeparatorEdgeShader = makeEdgeShader(mEdgeFadeWidth, mSeparatorColor);
            mShaderEdge = Float.NaN;
        }
        if (revealStart != mShaderEdge) {
            mShaderEdge = revealStart;
            mShaderMatrix.setTranslate(revealStart, 0f);
            mTextEdgeShader.setLocalMatrix(mShaderMatrix);
            mFillEdgeShader.setLocalMatrix(mShaderMatrix);
            mSeparatorEdgeShader.setLocalMatrix(mShaderMatrix);
        }
        if (!mShadersInstalled) {
            attachEdgeShaders();
        }
    }

    private void attachEdgeShaders() {
        mTextPaint.setShader(mTextEdgeShader);
        mFadeTextPaint.setShader(mTextEdgeShader);
        mFillPaint.setShader(mFillEdgeShader);
        mSeparatorPaint.setShader(mSeparatorEdgeShader);
        mFadeSeparatorPaint.setShader(mSeparatorEdgeShader);
        mShadersInstalled = true;
    }

    /** Drop the edge shaders and restore the alphas {@link #setColors} baked into the colours. */
    private void clearEdgeShaders() {
        mTextPaint.setShader(null);
        mFadeTextPaint.setShader(null);
        mFillPaint.setShader(null);
        mSeparatorPaint.setShader(null);
        mFadeSeparatorPaint.setShader(null);
        mTextPaint.setAlpha(Color.alpha(mTextColor));
        mFadeTextPaint.setAlpha(Color.alpha(mTextColor));
        mFillPaint.setAlpha(Color.alpha(mFillColor));
        mSeparatorPaint.setAlpha(Color.alpha(mSeparatorColor));
        mFadeSeparatorPaint.setAlpha(Color.alpha(mSeparatorColor));
        mShadersInstalled = false;
    }

    /**
     * A horizontal gradient that keeps {@code color}'s RGB and ramps its alpha from 0 at x=0 to its
     * own value at {@code width}: a fade to transparency, never a second colour — the page sits
     * over a translucent background, so a solid stop would show as a band. The caller positions
     * it with the shader's local matrix.
     */
    @NonNull
    private static LinearGradient makeEdgeShader(float width, int color) {
        final int transparent = TermuxColorSchemeManager.withAlpha(color, 0);
        return new LinearGradient(0f, 0f, width, 0f, transparent, color,
                Shader.TileMode.CLAMP);
    }

    private void drawRow(@NonNull Canvas canvas, @NonNull DirectoryPickerLayout.Result layout,
                         int row, float rowWidth, float rowHeight, float textRight,
                         float baselineOffset, boolean rowFading) {
        final float top = layout.listTop + row * rowHeight;
        final float bottom = top + rowHeight;
        if (bottom <= 0f || top >= getHeight()) {
            return; // clipped away entirely
        }

        // The preserved row keeps the ordinary paints; everything else switches to the faded
        // ones for the duration of the fade.
        final boolean keep = !rowFading || row == mFadeKeepRow;
        final TextPaint textPaint = keep ? mTextPaint : mFadeTextPaint;
        final Paint separatorPaint = keep ? mSeparatorPaint : mFadeSeparatorPaint;

        drawRowBackground(canvas, row, top, bottom, rowWidth, textRight, separatorPaint);

        // Right-aligned to the canonical row end and clipped by the page's bounds: the path's
        // tail (what identifies the directory) is on screen, the head is cut by the clip.
        // The row→entry mapping comes from the layout, so the newest entry is always on the row
        // nearest the finger (the list is reversed relative to the data).
        final int itemIndex = layout.itemIndexAt(row);
        if (itemIndex < 0) {
            return;
        }
        canvas.drawText(mItems.get(itemIndex), textRight - mLabelWidths[itemIndex],
                top + baselineOffset, textPaint);
    }

    private void drawRowBackground(@NonNull Canvas canvas, int row, float top, float bottom,
                                   float rowWidth, float textRight, @NonNull Paint separatorPaint) {
        if (row == mHighlight) {
            mRowRect.set(0f, top, rowWidth, bottom);
            canvas.drawRoundRect(mRowRect, mCornerRadius, mCornerRadius, mFillPaint);
            return;
        }
        if (row > 0 && textRight > mPaddingH) {
            // Hairline between rows so the list stays readable over arbitrary terminal content.
            canvas.drawLine(mPaddingH, top, textRight, top, separatorPaint);
        }
    }
}
