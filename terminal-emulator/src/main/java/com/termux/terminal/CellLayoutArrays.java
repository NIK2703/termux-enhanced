package com.termux.terminal;

/**
 * Parallel per-column cell layout arrays shared by live and snapshot rows. The arrays are
 * allocated lazily on the first size that needs them and hold backend grapheme boundaries,
 * character lengths and display widths for one row.
 */
final class CellLayoutArrays {
    int[] textStart = new int[0];
    short[] textLength = new short[0];
    byte[] displayWidth = new byte[0];

    void ensureCapacity(int size) {
        if (textStart.length < size) {
            textStart = new int[size];
        }
        if (textLength.length < size) {
            textLength = new short[size];
        }
        if (displayWidth.length < size) {
            displayWidth = new byte[size];
        }
    }
}
