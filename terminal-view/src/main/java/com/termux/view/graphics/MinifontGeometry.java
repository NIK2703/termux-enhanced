package com.termux.view.graphics;

/**
 * Pure integer geometry for the procedural VTE-style local-graphic glyphs.
 *
 * <p>The renderer owns a fractional horizontal grid ({@code column * fontWidth}), while the
 * decoration glyphs are rasterised into whole pixels. Both sides of a shared cell edge therefore
 * have to be derived from the same rounded boundary; otherwise two independently rounded
 * rectangles can leave a one-pixel background seam.</p>
 *
 * <p>Most of these code points are cell-filling decorations. Braille is the exception: it is
 * text-like, so its dot box is sized from the natural advance and centred inside the cell.</p>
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
    public static final int TRIANGLE_OUTLINE_START = 0x25F8;
    public static final int TRIANGLE_OUTLINE_END = 0x25FA;
    public static final int BRAILLE_START = 0x2800;
    public static final int BRAILLE_END = 0x28FF;
    public static final int POWERLINE_START = 0xE0B0;
    public static final int POWERLINE_END = 0xE0BF;
    public static final int BRANCH_START = 0xF5D0;
    public static final int BRANCH_END = 0xF60D;
    public static final int LEGACY_SEXTANT_START = 0x1FB00;
    public static final int LEGACY_SEXTANT_END = 0x1FB3B;
    public static final int LEGACY_SMOOTH_MOSAIC_START = 0x1FB3C;
    public static final int LEGACY_SMOOTH_MOSAIC_END = 0x1FB67;
    public static final int LEGACY_EDGE_TRIANGLE_START = 0x1FB68;
    public static final int LEGACY_EDGE_TRIANGLE_END = 0x1FB6F;
    public static final int LEGACY_VERTICAL_EIGHTH_START = 0x1FB70;
    public static final int LEGACY_VERTICAL_EIGHTH_END = 0x1FB75;
    public static final int LEGACY_HORIZONTAL_EIGHTH_START = 0x1FB76;
    public static final int LEGACY_HORIZONTAL_EIGHTH_END = 0x1FB7B;
    public static final int LEGACY_BLOCK_START = 0x1FB7C;
    public static final int LEGACY_BLOCK_END = 0x1FB97;
    public static final int LEGACY_DIAGONAL_FILL_START = 0x1FB98;
    public static final int LEGACY_DIAGONAL_FILL_END = 0x1FB99;
    public static final int LEGACY_TRIANGLE_START = 0x1FB9A;
    public static final int LEGACY_TRIANGLE_END = 0x1FB9F;
    public static final int LEGACY_CORNER_DIAGONAL_START = 0x1FBA0;
    public static final int LEGACY_CORNER_DIAGONAL_END = 0x1FBAE;
    public static final int LEGACY_HEAVY_VERTICAL_LIGHT_HORIZONTAL = 0x1FBAF;
    public static final int LEGACY_INVERTED_START = 0x1FBBD;
    public static final int LEGACY_INVERTED_END = 0x1FBBF;
    public static final int LEGACY_LEFT_BLOCK_START = 0x1FBCE;
    public static final int LEGACY_LEFT_BLOCK_END = 0x1FBCF;
    public static final int LEGACY_CELL_DIAGONAL_START = 0x1FBD0;
    public static final int LEGACY_CELL_DIAGONAL_END = 0x1FBDF;
    public static final int LEGACY_CIRCLE_BLOCK_START = 0x1FBE0;
    public static final int LEGACY_CIRCLE_BLOCK_END = 0x1FBEF;
    public static final int SUPPLEMENT_BOX_START = 0x1CC1B;
    public static final int SUPPLEMENT_BOX_END = 0x1CC1E;
    public static final int SUPPLEMENT_QUADRANT_START = 0x1CC21;
    public static final int SUPPLEMENT_QUADRANT_END = 0x1CC2F;
    public static final int SUPPLEMENT_CIRCLE_PIECE_START = 0x1CC30;
    public static final int SUPPLEMENT_CIRCLE_PIECE_END = 0x1CC3F;
    public static final int SUPPLEMENT_OCTANT_START = 0x1CD00;
    public static final int SUPPLEMENT_OCTANT_END = 0x1CDE5;
    public static final int SUPPLEMENT_VERTICAL_BOX_START = 0x1CE16;
    public static final int SUPPLEMENT_VERTICAL_BOX_END = 0x1CE19;
    public static final int SUPPLEMENT_SEXTANT_START = 0x1CE51;
    public static final int SUPPLEMENT_SEXTANT_END = 0x1CE8F;
    public static final int SUPPLEMENT_SIXTEENTH_START = 0x1CE90;
    public static final int SUPPLEMENT_SIXTEENTH_END = 0x1CEAF;

    private MinifontGeometry() {
    }

    public static boolean isBoxDrawing(int codePoint) {
        return codePoint >= BOX_DRAWING_START && codePoint <= BOX_DRAWING_END;
    }

    public static boolean isBlockElement(int codePoint) {
        return codePoint >= BLOCK_ELEMENT_START && codePoint <= BLOCK_ELEMENT_END;
    }

    public static boolean isLocalGraphic(int codePoint) {
        // Routed for every non-ASCII cell. The implemented ranges occupy only a few narrow
        // bands, so ordinary Cyrillic/CJK text and emoji reject with one or two comparisons
        // instead of walking every range predicate below. Keep the outer bounds and gap checks
        // in sync when adding a new local-graphic range (LEGACY_CIRCLE_BLOCK_END is the
        // current maximum).
        if (codePoint < VERTICAL_BOX_LINE_START || codePoint > LEGACY_CIRCLE_BLOCK_END) {
            return false;
        }
        if (codePoint > BRAILLE_END && (codePoint < POWERLINE_START
                || codePoint > 0xE0D4 && codePoint < BRANCH_START
                || codePoint > BRANCH_END
                    && (codePoint < SUPPLEMENT_BOX_START
                        || codePoint > SUPPLEMENT_SIXTEENTH_END
                            && codePoint < LEGACY_SEXTANT_START))) {
            return false;
        }
        if (isBoxDrawing(codePoint) || isBlockElement(codePoint) || isVerticalBoxLine(codePoint)) {
            return true;
        }
        return isScanline(codePoint) || isTriangle(codePoint) || isTriangleOutline(codePoint)
            || isBraille(codePoint) || isPowerline(codePoint) || isBranch(codePoint)
            || isLegacyComputing(codePoint) || isLegacyComputingSupplement(codePoint);
    }

    /**
     * Symbols for Legacy Computing U+1FB00..U+1FBEF ported from Ghostty
     * {@code font/sprite/draw/symbols_for_legacy_computing.zig}: sextants, smooth mosaics,
     * edge triangles, one-eighth blocks, subdivided blocks, diagonals, triangles, circles
     * and the unallocated/hole code points in the ranges Ghostty draws there. These are
     * supplementary code points, so the renderer decodes their surrogate pairs before
     * routing them to {@link Minifont}.
     */
    public static boolean isLegacyComputing(int codePoint) {
        return codePoint >= LEGACY_SEXTANT_START && codePoint <= LEGACY_SEXTANT_END
            || codePoint >= LEGACY_SMOOTH_MOSAIC_START
                && codePoint <= LEGACY_SMOOTH_MOSAIC_END
            || codePoint >= LEGACY_EDGE_TRIANGLE_START
                && codePoint <= LEGACY_EDGE_TRIANGLE_END
            || codePoint >= LEGACY_VERTICAL_EIGHTH_START
                && codePoint <= LEGACY_HORIZONTAL_EIGHTH_END
            || codePoint >= LEGACY_BLOCK_START && codePoint <= LEGACY_TRIANGLE_END
            || codePoint >= LEGACY_CORNER_DIAGONAL_START
                && codePoint <= LEGACY_CORNER_DIAGONAL_END
            || codePoint == LEGACY_HEAVY_VERTICAL_LIGHT_HORIZONTAL
            || codePoint >= LEGACY_INVERTED_START && codePoint <= LEGACY_INVERTED_END
            || codePoint >= LEGACY_LEFT_BLOCK_START && codePoint <= LEGACY_LEFT_BLOCK_END
            || codePoint >= LEGACY_CELL_DIAGONAL_START
                && codePoint <= LEGACY_CIRCLE_BLOCK_END;
    }

    /**
     * Symbols for Legacy Computing Supplement ported from Ghostty
     * {@code font/sprite/draw/symbols_for_legacy_computing_supplement.zig}: octants
     * U+1CD00..U+1CDE5, separated block quadrants/sextants, twelfth-circle pieces, sixteenth
     * blocks, ellipses and the box-drawing additions Ghostty implements in U+1CC00..U+1CEAF.
     * Unallocated or unimplemented code points in the block stay on the font.
     */
    public static boolean isLegacyComputingSupplement(int codePoint) {
        return codePoint >= SUPPLEMENT_BOX_START && codePoint <= SUPPLEMENT_BOX_END
            || codePoint >= SUPPLEMENT_QUADRANT_START
                && codePoint <= SUPPLEMENT_QUADRANT_END
            || codePoint >= SUPPLEMENT_CIRCLE_PIECE_START
                && codePoint <= SUPPLEMENT_CIRCLE_PIECE_END
            || codePoint >= SUPPLEMENT_OCTANT_START && codePoint <= SUPPLEMENT_OCTANT_END
            || codePoint == 0x1CE00 || codePoint == 0x1CE01
            || codePoint == 0x1CE0B || codePoint == 0x1CE0C
            || codePoint >= SUPPLEMENT_VERTICAL_BOX_START
                && codePoint <= SUPPLEMENT_VERTICAL_BOX_END
            || codePoint >= SUPPLEMENT_SEXTANT_START && codePoint <= SUPPLEMENT_SEXTANT_END
            || codePoint >= SUPPLEMENT_SIXTEENTH_START
                && codePoint <= SUPPLEMENT_SIXTEENTH_END;
    }

    /**
     * Start of a fraction block, matching Ghostty {@code Fraction.min}: the result is aligned
     * with the complementary fraction's {@link #fractionMax} so a split cell has no gap or
     * overlap beyond the single shared boundary pixel.
     */
    public static int fractionMin(int size, int numerator, int denominator) {
        return (int) (size - Math.round(
            (double) (denominator - numerator) * size / denominator));
    }

    /** End of a fraction block, matching Ghostty {@code Fraction.max}. */
    public static int fractionMax(int size, int numerator, int denominator) {
        return (int) Math.round((double) numerator * size / denominator);
    }

    /**
     * Branch drawing characters U+F5D0..U+F60D (the Kitty/nerd-font git graph set) drawn
     * procedurally following Ghostty {@code font/sprite/draw/branch.zig}.
     */
    public static boolean isBranch(int codePoint) {
        return codePoint >= BRANCH_START && codePoint <= BRANCH_END;
    }

    /**
     * Powerline and Powerline Extra geometric separators drawn procedurally like Ghostty
     * {@code font/sprite/draw/powerline.zig}: U+E0B0..U+E0BF plus the U+E0D2/U+E0D4 dividers.
     * The stylized Powerline Extra glyphs are deliberately not included.
     */
    public static boolean isPowerline(int codePoint) {
        return codePoint >= POWERLINE_START && codePoint <= POWERLINE_END
            || codePoint == 0xE0D2 || codePoint == 0xE0D4;
    }

    /** Powerline diagonals reuse the box-drawing diagonal renderer. */
    public static boolean isPowerlineDiagonal(int codePoint) {
        return codePoint == 0xE0B9 || codePoint == 0xE0BB
            || codePoint == 0xE0BD || codePoint == 0xE0BF;
    }

    public static boolean isBraille(int codePoint) {
        return codePoint >= BRAILLE_START && codePoint <= BRAILLE_END;
    }

    /**
     * Natural width of the 2x4 Braille dot box.
     *
     * <p>Braille is a text glyph, not a cell-filling decoration. The large historical look came
     * from mapping the dot grid across the whole cell; on a stretched visual grid that also
     * stretched the glyph and pushed its first dot row to the top edge. This box uses one
     * natural advance instead, so it is as wide as the font cell without following the visual
     * grid. The renderer centres it in the cell.</p>
     */
    public static int brailleBoxWidth(int fontWidthPx, int cellWidth) {
        if (fontWidthPx <= 0 || cellWidth <= 0) {
            return 0;
        }
        return Math.min(fontWidthPx, cellWidth);
    }

    /**
     * Natural height of the 2x4 Braille dot box, about 1.55 advances.
     *
     * <p>The height is derived from the natural advance rather than from the cell height. A
     * stretched grid row is much taller than the font's line box, and scaling the dot grid with
     * it puts the first dot row at the top edge of the row. This is nearly the full natural line
     * box, with a small margin so the first dot row never touches the cell edge, while restoring
     * the larger pre-regression glyph without following the visual stretch.</p>
     */
    public static int brailleBoxHeight(int fontWidthPx, int cellHeight) {
        if (fontWidthPx <= 0 || cellHeight <= 0) {
            return 0;
        }
        final int natural = Math.max(1, (fontWidthPx * 31 + 10) / 20);
        return Math.min(natural, cellHeight);
    }

    /**
     * Dot diameter in natural font units, capped by the four-row dot pitch. The drawing site
     * also caps it by the two-column spacing so narrow cells cannot merge the columns.
     */
    public static int brailleDotDiameter(int fontWidthPx, int boxHeight) {
        if (fontWidthPx <= 0 || boxHeight <= 0) {
            return 1;
        }
        final int natural = Math.max(1, (fontWidthPx * 29 + 50) / 100);
        return Math.min(natural, Math.max(1, boxHeight / 4));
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

    /** Outline corner triangles U+25F8..U+25FA and U+25FF, like Ghostty geometric_shapes.zig. */
    public static boolean isTriangleOutline(int codePoint) {
        return codePoint >= TRIANGLE_OUTLINE_START && codePoint <= TRIANGLE_OUTLINE_END
            || codePoint == 0x25FF;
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
            y -= upperScanlineAdjustment(value, r);
        } else if (value > 5) {
            y += lowerScanlineAdjustment(value, r);
        }
        return y;
    }

    private static int upperScanlineAdjustment(int value, int remainder) {
        int adjust = 0;
        if (remainder >= 2) {
            adjust++;
        }
        if (value <= 3 && remainder >= 6) {
            adjust++;
        }
        if (value <= 2 && remainder >= 4) {
            adjust++;
        }
        if (value == 1 && remainder >= 8) {
            adjust++;
        }
        return adjust;
    }

    private static int lowerScanlineAdjustment(int value, int remainder) {
        int adjust = 0;
        if (remainder >= 1) {
            adjust++;
        }
        if (value >= 7 && remainder >= 5) {
            adjust++;
        }
        if (value >= 8 && remainder >= 3) {
            adjust++;
        }
        if (value >= 9 && remainder >= 7) {
            adjust++;
        }
        return adjust;
    }

    /** Natural advance used for line thickness, rounded to the integer VTE cell metric. */
    public static int fontWidthForLines(float fontWidth) {
        if (!(fontWidth > 0f)) {
            return 1;
        }
        return Math.max(Math.round(fontWidth), 1);
    }

    private static int clamp(int value, int min, int max) {
        if (value < min) {
            return min;
        }
        if (value > max) {
            return max;
        }
        return value;
    }
}
