package com.termux.app.terminal.tabs;

/**
 * Colour state shared by the tab strip and its renderers: either the terminal scheme colours,
 * or the overview overlay palette layered on top. Tracks whether an overlay update actually
 * changed anything so callers can skip a repaint.
 */
final class TabStripPalette {

    private int mSchemeTextColor = 0xFF000000;
    private int mSchemeBg = 0x4D000000;
    private int mSchemeBgActive = 0x80000000;
    private boolean mSchemeApplied = false;

    private boolean mOverlay = false;
    private int mOverlayFill = 0;
    private int mOverlayActiveFill = 0;
    private int mOverlayStroke = 0;
    private int mOverlayStrokePx = 0;
    private int mOverlayElevationPx = 0;
    private int mOverlayShadowColor = 0;

    int schemeTextColor() {
        return mSchemeTextColor;
    }

    int schemeBg() {
        return mSchemeBg;
    }

    int schemeBgActive() {
        return mSchemeBgActive;
    }

    boolean schemeApplied() {
        return mSchemeApplied;
    }

    void setScheme(int textColor, int bg, int bgActive) {
        mSchemeTextColor = textColor;
        mSchemeBg = bg;
        mSchemeBgActive = bgActive;
        mSchemeApplied = true;
    }

    boolean overlay() {
        return mOverlay;
    }

    int overlayFill() {
        return mOverlayFill;
    }

    int overlayActiveFill() {
        return mOverlayActiveFill;
    }

    int overlayStroke() {
        return mOverlayStroke;
    }

    int overlayStrokePx() {
        return mOverlayStrokePx;
    }

    int overlayElevationPx() {
        return mOverlayElevationPx;
    }

    int overlayShadowColor() {
        return mOverlayShadowColor;
    }

    /**
     * Store the overlay palette.
     *
     * @return true when either the mode or one of the overlay colours changed
     */
    boolean setOverlay(boolean overlay, int fill, int activeFill, int stroke, int strokePx,
                       int elevationPx, int shadowColor) {
        final boolean fillChanged = mOverlayFill != fill || mOverlayActiveFill != activeFill;
        final boolean strokeChanged = mOverlayStroke != stroke || mOverlayStrokePx != strokePx;
        final boolean shadowChanged = mOverlayElevationPx != elevationPx
                || mOverlayShadowColor != shadowColor;
        final boolean surfaceChanged = fillChanged || strokeChanged || shadowChanged;
        final boolean changed = mOverlay != overlay || overlay && surfaceChanged;
        mOverlay = overlay;
        mOverlayFill = fill;
        mOverlayActiveFill = activeFill;
        mOverlayStroke = stroke;
        mOverlayStrokePx = strokePx;
        mOverlayElevationPx = elevationPx;
        mOverlayShadowColor = shadowColor;
        return changed;
    }

    /** Background a tab should use when no render cache is available. */
    int tabBackground(boolean selected) {
        return selected ? mSchemeBgActive : mSchemeBg;
    }

    TabStripPalette() {}
}
