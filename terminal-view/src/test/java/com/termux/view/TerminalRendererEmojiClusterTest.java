package com.termux.view;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Classification of cells that the renderer isolates and fits as emoji.
 *
 * <p>Width is the deciding property. A variation-selector sequence such as
 * U+231A U+FE0E is one cell even though its base defaults to emoji
 * presentation; treating every cluster with a continuation as emoji makes the
 * renderer fit a text glyph to a two-cell slot, which stretches and clips it.
 * </p>
 */
public class TerminalRendererEmojiClusterTest {

    @Test
    public void textPresentationSequencesAreNotEmojiClusters() {
        assertFalse(TerminalRenderer.isEmojiCluster(0x231A, 1)); // watch + VS15
        assertFalse(TerminalRenderer.isEmojiCluster(0x00A9, 1)); // copyright + VS15
        assertFalse(TerminalRenderer.isEmojiCluster(0x26A1, 1)); // high voltage + VS15
    }

    @Test
    public void twoColumnEmojiClustersStayEmojiClusters() {
        assertTrue(TerminalRenderer.isEmojiCluster(0x231A, 2)); // bare watch
        assertTrue(TerminalRenderer.isEmojiCluster(0x1F600, 2)); // grinning face
        assertTrue(TerminalRenderer.isEmojiCluster(0x00A9, 2)); // copyright + VS16
        assertTrue(TerminalRenderer.isEmojiCluster(0x1F1F7, 2)); // regional indicator
        assertTrue(TerminalRenderer.isEmojiCluster(0x0030, 2)); // keycap base
    }
}
