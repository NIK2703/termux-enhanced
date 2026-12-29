package com.termux.shared.view;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ImeVisibilityDetectorTest {

    @Test
    public void insetsImeIsOnlyReliableFromApi23() {
        // API 21-22 compat reports the navigation-bar inset as IME; the frame detector is used.
        assertFalse(ImeVisibilityDetector.areInsetsImeReliable(21));
        assertFalse(ImeVisibilityDetector.areInsetsImeReliable(22));
        assertTrue(ImeVisibilityDetector.areInsetsImeReliable(23));
        assertTrue(ImeVisibilityDetector.areInsetsImeReliable(34));
    }

    @Test
    public void navigationBarAloneIsNotKeyboard() {
        assertEquals(0, ImeVisibilityDetector.computeKeyboardHeight(2000, 1880, 120));
    }

    @Test
    public void landscapeNavigationBarAloneIsNotKeyboard() {
        assertEquals(0, ImeVisibilityDetector.computeKeyboardHeight(800, 752, 48));
    }

    @Test
    public void keyboardHeightExcludesStableBottomInset() {
        assertEquals(600, ImeVisibilityDetector.computeKeyboardHeight(2000, 1280, 120));
    }

    @Test
    public void keyboardWithHiddenNavigationBarIsDetected() {
        assertEquals(700, ImeVisibilityDetector.computeKeyboardHeight(2000, 1300, 0));
    }

    @Test
    public void smallShrinkBelowThresholdIsIgnored() {
        assertEquals(0, ImeVisibilityDetector.computeKeyboardHeight(2000, 1750, 100));
    }

    @Test
    public void unlaidOutOrInvalidGeometryIsHidden() {
        assertEquals(0, ImeVisibilityDetector.computeKeyboardHeight(0, 1000, 0));
        assertEquals(0, ImeVisibilityDetector.computeKeyboardHeight(2000, 0, 120));
    }
}
