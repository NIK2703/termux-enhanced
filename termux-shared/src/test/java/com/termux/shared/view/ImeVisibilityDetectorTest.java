package com.termux.shared.view;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class ImeVisibilityDetectorTest {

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
