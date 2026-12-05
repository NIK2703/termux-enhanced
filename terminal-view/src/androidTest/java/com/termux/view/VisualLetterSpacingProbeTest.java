package com.termux.view;

import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * Device-side probe for the Android text primitive the natural visual grid relies on.
 *
 * <p>{@link Paint#setLetterSpacing(float)} must change the advance between glyphs without
 * stretching the glyph outlines. If a future platform version changed that, the visual text pass
 * would either leave gaps or silently distort text again, so this test measures both facts on the
 * actual Skia stack before the renderer uses them.</p>
 */
@RunWith(AndroidJUnit4.class)
public final class VisualLetterSpacingProbeTest {

    private static final int TEXT_SIZE = 40;
    private static final float EXTRA = 18f;
    private static final float BASELINE = 62f;

    @Test
    public void letterSpacingKeepsGlyphOutlinesNaturalAndCentresCells() {
        assertLetterSpacing(false, "MMMMM");
    }

    @Test
    public void letterSpacingAlsoWorksForShapedTextRuns() {
        assertLetterSpacing(true, "ЖЖЖЖЖ");
    }

    private static void assertLetterSpacing(boolean shaped, String text) {
        final Paint base = new Paint(Paint.ANTI_ALIAS_FLAG);
        base.setTypeface(Typeface.MONOSPACE);
        base.setTextSize(TEXT_SIZE);
        base.setSubpixelText(true);
        base.setColor(Color.BLACK);

        final float advance = base.measureText(text.substring(0, 1));
        final float cellWidth = advance + EXTRA;
        final float originX = EXTRA * 0.5f;

        final Paint spaced = new Paint(base);
        spaced.setLetterSpacing(EXTRA / base.getTextSize());

        final Bitmap natural = draw(base, text.substring(0, 1), shaped, advance * 2f, 0f);
        final Rect naturalBounds = inkBounds(natural, 0, natural.getWidth(), 0,
            natural.getHeight());
        assertTrue("natural glyph has no ink", naturalBounds != null);

        final int width = (int) Math.ceil(originX + text.length() * cellWidth) + 4;
        // drawText() starts the run at the passed x. drawTextRun() already centres each glyph
        // inside its letter-spaced advance and therefore adds the half-gap itself.
        final Bitmap bitmap = draw(spaced, text, shaped, width,
            shaped ? 0f : originX);
        for (int i = 0; i < text.length(); i++) {
            final int left = Math.round(i * cellWidth);
            final int right = Math.round((i + 1) * cellWidth);
            final Rect bounds = inkBounds(bitmap, left, right, 0, bitmap.getHeight());
            assertTrue("cell " + i + " has no ink", bounds != null);
            assertTrue("cell " + i + " glyph width " + bounds.width()
                    + " differs from natural " + naturalBounds.width(),
                Math.abs(bounds.width() - naturalBounds.width()) <= 2);
            assertTrue("cell " + i + " glyph height " + bounds.height()
                    + " differs from natural " + naturalBounds.height(),
                Math.abs(bounds.height() - naturalBounds.height()) <= 2);
            final float expectedCenter = (i + 0.5f) * cellWidth;
            final float actualCenter = (bounds.left + bounds.right) * 0.5f;
            assertTrue("cell " + i + " centre " + actualCenter
                    + " drifted from " + expectedCenter,
                Math.abs(actualCenter - expectedCenter) <= 2f);
        }
        natural.recycle();
        bitmap.recycle();
    }

    private static Bitmap draw(Paint paint, String text, boolean shaped, float width,
                               float x) {
        final Bitmap bitmap = Bitmap.createBitmap(Math.max(8, (int) Math.ceil(width)),
            (int) Math.ceil(BASELINE + TEXT_SIZE), Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(Color.WHITE);
        final Canvas canvas = new Canvas(bitmap);
        if (shaped) {
            final char[] chars = text.toCharArray();
            canvas.drawTextRun(chars, 0, chars.length, 0, chars.length, x, BASELINE,
                false, paint);
        } else {
            canvas.drawText(text, x, BASELINE, paint);
        }
        return bitmap;
    }

    private static Rect inkBounds(Bitmap bitmap, int left, int right, int top, int bottom) {
        int minX = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int minY = Integer.MAX_VALUE;
        int maxY = Integer.MIN_VALUE;
        for (int y = Math.max(0, top); y < Math.min(bitmap.getHeight(), bottom); y++) {
            for (int x = Math.max(0, left); x < Math.min(bitmap.getWidth(), right); x++) {
                if (bitmap.getPixel(x, y) != Color.WHITE) {
                    if (x < minX) minX = x;
                    if (x > maxX) maxX = x;
                    if (y < minY) minY = y;
                    if (y > maxY) maxY = y;
                }
            }
        }
        return maxX < minX ? null : new Rect(minX, minY, maxX + 1, maxY + 1);
    }
}
