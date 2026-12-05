package com.termux.view.graphics;

/**
 * Pure integer geometry for the procedural VTE-style decoration glyphs.
 *
 * <p>The renderer owns a fractional horizontal grid ({@code column * fontWidth}), while the
 * decoration glyphs are rasterised into whole pixels. Both sides of a shared cell edge therefore
 * have to be derived from the same rounded boundary; otherwise two independently rounded
 * rectangles can leave a one-pixel background seam.</p>
 */
public final class MinifontGeometry {

    public static final int BOX_DRAWING_START = 0x2500;
    public static final int BOX_DRAWING_END = 0x257F;
    public static final int BLOCK_ELEMENT_START = 0x2580;
    public static final int BLOCK_ELEMENT_END = 0x259F;
    public static final int SHADE_START = 0x2591;
    public static final int SHADE_END = 0x2593;
    public static final int VERTICAL_BOX_LINE_START = 0x23B8;
    public static final int VERTICAL_BOX_LINE_END = 0x23B9;
    public static final int SCANLINE_START = 0x23BA;
    public static final int SCANLINE_END = 0x23BD;
    public static final int TRIANGLE_START = 0x25E2;
    public static final int TRIANGLE_END = 0x25E5;
    public static final int BRAILLE_START = 0x2800;
    public static final int BRAILLE_END = 0x28FF;

    private MinifontGeometry() {
    }

    public static boolean isBoxDrawing(int codePoint) {
        return codePoint >= BOX_DRAWING_START && codePoint <= BOX_DRAWING_END;
    }

    public static boolean isBlockElement(int codePoint) {
        return codePoint >= BLOCK_ELEMENT_START && codePoint <= BLOCK_ELEMENT_END;
    }

    public static boolean isLocalGraphic(int codePoint) {
        return isBoxDrawing(codePoint) || isBlockElement(codePoint)
            || isVerticalBoxLine(codePoint) || isScanline(codePoint)
            || isTriangle(codePoint) || isBraille(codePoint);
    }

    public static boolean isBraille(int codePoint) {
        return codePoint >= BRAILLE_START && codePoint <= BRAILLE_END;
    }

    public static boolean isVerticalBoxLine(int codePoint) {
        return codePoint >= VERTICAL_BOX_LINE_START && codePoint <= VERTICAL_BOX_LINE_END;
    }

    public static boolean isScanline(int codePoint) {
        return codePoint >= SCANLINE_START && codePoint <= SCANLINE_END;
    }

    public static boolean isTriangle(int codePoint) {
        return codePoint >= TRIANGLE_START && codePoint <= TRIANGLE_END;
    }

    public static boolean isShade(int codePoint) {
        return codePoint >= SHADE_START && codePoint <= SHADE_END;
    }

    /** VTE uses {@code font_width / 5} with integer truncation. */
    public static int lightWidth(int fontWidthPx) {
        return Math.max(fontWidthPx / 5, 1);
    }

    /**
     * VTE thickens all double-line box characters uniformly; the mixed single/double set uses the
     * lighter {@code light + 2} rule.
     */
    public static int heavyWidth(int codePoint, int fontWidthPx) {
        final int light = lightWidth(fontWidthPx);
        return (codePoint >= 0x2550 && codePoint <= 0x256C) ? 3 * light : light + 2;
    }

    /** Left edge of a cell in post-translation canvas coordinates. */
    public static int cellLeft(int column, float fontWidth) {
        return Math.round(column * fontWidth);
    }

    /** Right edge of a cell, using the same expression as the next cell's left edge. */
    public static int cellRight(int column, int columns, float fontWidth) {
        return cellLeft(column + columns, fontWidth);
    }

    /** Top edge of a row; {@code bottom} is the renderer's {@code heightOffset}. */
    public static int cellTop(float bottom, float lineSpacing) {
        return Math.round(bottom - lineSpacing);
    }

    /** Bottom edge of a row. */
    public static int cellBottom(float bottom) {
        return Math.round(bottom);
    }

    /** VTE's six x boundaries: outer cell, heavy strip, light strip, outer cell. */
    public static int[] boxBoundaries(int size, int light, int heavy) {
        final int half = size / 2;
        final int b0 = 0;
        final int b1 = clamp(half - heavy / 2, 0, size);
        final int b2 = clamp(half - light / 2, b1, size);
        final int b3 = clamp(half - light / 2 + light, b2, size);
        final int b4 = clamp(half - heavy / 2 + heavy, b3, size);
        return new int[]{b0, b1, b2, b3, b4, size};
    }

    /** Alpha channel of the three shade blocks, matching VTE's 1/4, 1/2 and 3/4 fills. */
    public static int shadeAlpha(int codePoint) {
        return (codePoint - 0x2590) * 255 / 4;
    }

    /**
     * VTE's scanline placement. The nine scanline slots share the row with the centre one
     * overlaid on U+2500, and the remainder is distributed from the middle outwards.
     */
    public static int scanlineY(int value, int height, int lineWidth) {
        final int h = height / 9;
        final int r = height % 9;
        int y = height / 2 - lineWidth / 2 + (value - 5) * h;
        if (value < 5) {
            if (r >= 2) y--;
            if (value <= 3 && r >= 6) y--;
            if (value <= 2 && r >= 4) y--;
            if (value == 1 && r >= 8) y--;
        } else if (value > 5) {
            if (r >= 1) y++;
            if (value >= 7 && r >= 5) y++;
            if (value >= 8 && r >= 3) y++;
            if (value >= 9 && r >= 7) y++;
        }
        return y;
    }

    /** Natural advance used for line thickness, rounded to the integer VTE cell metric. */
    public static int fontWidthForLines(float fontWidth) {
        if (!(fontWidth > 0f)) return 1;
        return Math.max(Math.round(fontWidth), 1);
    }

    private static int clamp(int value, int min, int max) {
        if (value < min) return min;
        if (value > max) return max;
        return value;
    }
}
