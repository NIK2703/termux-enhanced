package com.termux.app.terminal;

/**
 * Finite-number checks shared by the elastic and overview math.
 *
 * <p>{@link Float#isFinite(float)} only exists from API 24 and the app supports API 21, so the
 * two-sided check lives here once instead of being copied into every class that guards a
 * transform or a velocity.</p>
 */
final class FiniteMath {

    private FiniteMath() {}

    /** False for NaN and either infinity. */
    static boolean isFinite(float value) {
        return !Float.isNaN(value) && !Float.isInfinite(value);
    }
}
