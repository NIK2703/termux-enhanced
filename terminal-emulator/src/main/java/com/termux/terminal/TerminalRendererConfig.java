package com.termux.terminal;

/**
 * Immutable renderer view configuration shared by the Canvas and native paths.
 *
 * <p>The configuration deliberately contains no palette or logical terminal colours:
 * foreground/background, reverse video, OSC 12 cursor overrides and cursor/selection colours
 * come from the session's rendered frame so the two renderers cannot drift apart. Only
 * view-level parameters such as background transparency live here.</p>
 */
public final class TerminalRendererConfig {

    /** Monotonic generation of this configuration; starts at zero until published. */
    public final long configGeneration;

    /** Background alpha in 0..255, derived from the user's transparency percentage. */
    public final int backgroundAlpha;

    public TerminalRendererConfig(long configGeneration, int backgroundAlpha) {
        if (backgroundAlpha < 0 || backgroundAlpha > 255) {
            throw new IllegalArgumentException("backgroundAlpha must be in 0..255: " + backgroundAlpha);
        }
        this.configGeneration = configGeneration;
        this.backgroundAlpha = backgroundAlpha;
    }

    /**
     * Converts the view's background transparency percentage (0 = opaque, 100 = fully
     * transparent) to background alpha using the same rounding as the Canvas renderer.
     */
    public static int alphaFromTransparencyPercent(int percent) {
        final int clamped = Math.max(0, Math.min(100, percent));
        return Math.round(255f * (100 - clamped) / 100f);
    }

    /** Default opaque view configuration. */
    public static TerminalRendererConfig opaque() {
        return new TerminalRendererConfig(0L, 255);
    }

    public TerminalRendererConfig withGeneration(long newGeneration) {
        return new TerminalRendererConfig(newGeneration, backgroundAlpha);
    }

    /** True when every field except {@link #configGeneration} is identical. */
    public boolean sameConfig(TerminalRendererConfig other) {
        return other != null && backgroundAlpha == other.backgroundAlpha;
    }
}
