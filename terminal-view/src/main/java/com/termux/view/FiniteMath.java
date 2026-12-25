package com.termux.view;

/**
 * Finite-number checks shared by the renderer, its preview and the app-side transform math.
 *
 * <p>{@link Float#isFinite(float)} and {@link Double#isFinite(double)} only exist from API 24
 * and Termux supports API 21, so the two-sided check lives here once instead of being copied
 * into every class that guards a transform, a velocity or a measured metric.</p>
 */
public final class FiniteMath {

    private FiniteMath() {}

    /** False for NaN and either infinity. */
    public static boolean isFinite(float value) {
        return !Float.isNaN(value) && !Float.isInfinite(value);
    }

    /** False for NaN and either infinity. */
    public static boolean isFinite(double value) {
        return !Double.isNaN(value) && !Double.isInfinite(value);
    }

    /** Clamp {@code value} to {@code [min, max]}. */
    public static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(value, max));
    }

    /** Clamp {@code value} to {@code [min, max]}. */
    public static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(value, max));
    }

    /** Clamp {@code value} to {@code [min, max]}. */
    public static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(value, max));
    }
}
