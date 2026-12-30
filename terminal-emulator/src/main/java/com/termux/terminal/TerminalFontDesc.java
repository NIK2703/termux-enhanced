package com.termux.terminal;

import androidx.annotation.NonNull;

/**
 * Immutable descriptor of one font file available to the native renderer.
 *
 * <p>Java remains the only component that discovers Android fonts. The native renderer opens
 * {@link #path} through FreeType at {@link #faceIndex} and does not scan system font
 * directories itself. Paths must point to a stable file (user font or system font); content
 * URIs are copied to a private cache file before a descriptor is created.</p>
 */
public final class TerminalFontDesc {

    /** Regular face; the renderer may synthesise bold/italic when no dedicated face is listed. */
    public static final int STYLE_REGULAR = 0;
    public static final int STYLE_BOLD = 1;
    public static final int STYLE_ITALIC = 2;
    public static final int STYLE_BOLD_ITALIC = 3;

    /** The user font from {@code ~/.termux/font.ttf}. */
    public static final int SOURCE_USER = 0;
    /** A font referenced by the system font configuration. */
    public static final int SOURCE_SYSTEM = 1;

    /** Absolute path to the font file. */
    @NonNull
    public final String path;

    /** Index of the face inside a TTC/OTC collection; zero for a single-face file. */
    public final int faceIndex;

    /** One of the {@code STYLE_*} constants. */
    public final int style;

    /** True when this face is a fallback for glyphs missing from earlier entries. */
    public final boolean fallback;

    /** Ascending fallback order; lower values are consulted first. */
    public final int order;

    /** OpenType/css weight in the inclusive range 1..1000. */
    public final int weight;

    /** True for an italic face (redundant with {@link #style}, convenient for native matching). */
    public final boolean italic;

    /** One of the {@code SOURCE_*} constants. */
    public final int source;

    public TerminalFontDesc(
        @NonNull String path,
        int faceIndex,
        int style,
        boolean fallback,
        int order,
        int weight,
        boolean italic,
        int source
    ) {
        if (path == null || path.isEmpty()) {
            throw new IllegalArgumentException("font path must not be empty");
        }
        if (faceIndex < 0) {
            throw new IllegalArgumentException("faceIndex must be >= 0: " + faceIndex);
        }
        if (style < STYLE_REGULAR || style > STYLE_BOLD_ITALIC) {
            throw new IllegalArgumentException("invalid font style: " + style);
        }
        if (order < 0) {
            throw new IllegalArgumentException("order must be >= 0: " + order);
        }
        if (weight < 1 || weight > 1000) {
            throw new IllegalArgumentException("weight must be in 1..1000: " + weight);
        }
        if (source != SOURCE_USER && source != SOURCE_SYSTEM) {
            throw new IllegalArgumentException("invalid font source: " + source);
        }
        final boolean styleItalic = style == STYLE_ITALIC || style == STYLE_BOLD_ITALIC;
        if (italic != styleItalic) {
            throw new IllegalArgumentException("italic flag disagrees with font style: " + style);
        }
        this.path = path;
        this.faceIndex = faceIndex;
        this.style = style;
        this.fallback = fallback;
        this.order = order;
        this.weight = weight;
        this.italic = italic;
        this.source = source;
    }

    /** Convenience factory for the primary regular face of a font file. */
    @NonNull
    public static TerminalFontDesc primary(@NonNull String path, int source) {
        return new TerminalFontDesc(path, 0, STYLE_REGULAR, false, 0, 400, false, source);
    }
}
