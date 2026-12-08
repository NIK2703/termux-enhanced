/*
 * Derived from VTE's box-drawing.hh (109 table-driven glyphs).
 *
 * Copyright © 2014, 2023 Egmont Koblinger
 *
 * This library is free software: you can redistribute it and/or modify it under the terms of
 * the GNU Lesser General Public License as published by the Free Software Foundation, either
 * version 3 of the License, or (at your option) any later version.
 */

package com.termux.view.graphics;

final class BoxDrawingTable {
    static final int[][] TABLE = new int[128][];

    static {
        TABLE[0x00] = new int[]{0,0,31,0,0}; // light horizontal
        TABLE[0x01] = new int[]{0,31,31,31,0}; // heavy horizontal
        TABLE[0x02] = new int[]{4,4,4,4,4}; // light vertical
        TABLE[0x03] = new int[]{14,14,14,14,14}; // heavy vertical
        TABLE[0x0C] = new int[]{0,0,7,4,4}; // light down and right
        TABLE[0x0D] = new int[]{0,7,7,7,4}; // down light and right heavy
        TABLE[0x0E] = new int[]{0,0,15,14,14}; // down heavy and right light
        TABLE[0x0F] = new int[]{0,15,15,15,14}; // heavy down and right
        TABLE[0x10] = new int[]{0,0,28,4,4}; // light down and left
        TABLE[0x11] = new int[]{0,28,28,28,4}; // down light and left heavy
        TABLE[0x12] = new int[]{0,0,30,14,14}; // down heavy and left light
        TABLE[0x13] = new int[]{0,30,30,30,14}; // heavy down and left
        TABLE[0x14] = new int[]{4,4,7,0,0}; // light up and right
        TABLE[0x15] = new int[]{4,7,7,7,0}; // up light and right heavy
        TABLE[0x16] = new int[]{14,14,15,0,0}; // up heavy and right light
        TABLE[0x17] = new int[]{14,15,15,15,0}; // heavy up and right
        TABLE[0x18] = new int[]{4,4,28,0,0}; // light up and left
        TABLE[0x19] = new int[]{4,28,28,28,0}; // up light and left heavy
        TABLE[0x1A] = new int[]{14,14,30,0,0}; // up heavy and left light
        TABLE[0x1B] = new int[]{14,30,30,30,0}; // heavy up and left
        TABLE[0x1C] = new int[]{4,4,7,4,4}; // light vertical and right
        TABLE[0x1D] = new int[]{4,7,7,7,4}; // vertical light and right heavy
        TABLE[0x1E] = new int[]{14,14,15,4,4}; // up heavy and right down light
        TABLE[0x1F] = new int[]{4,4,15,14,14}; // down heavy and right up light
        TABLE[0x20] = new int[]{14,14,15,14,14}; // vertical heavy and right light
        TABLE[0x21] = new int[]{14,15,15,15,4}; // down light and right up heavy
        TABLE[0x22] = new int[]{4,15,15,15,14}; // up light and right down heavy
        TABLE[0x23] = new int[]{14,15,15,15,14}; // heavy vertical and right
        TABLE[0x24] = new int[]{4,4,28,4,4}; // light vertical and left
        TABLE[0x25] = new int[]{4,28,28,28,4}; // vertical light and left heavy
        TABLE[0x26] = new int[]{14,14,30,4,4}; // up heavy and left down light
        TABLE[0x27] = new int[]{4,4,30,14,14}; // down heavy and left up light
        TABLE[0x28] = new int[]{14,14,30,14,14}; // vertical heavy and left light
        TABLE[0x29] = new int[]{14,30,30,30,4}; // down light and left up heavy
        TABLE[0x2A] = new int[]{4,30,30,30,14}; // up light and left down heavy
        TABLE[0x2B] = new int[]{14,30,30,30,14}; // heavy vertical and left
        TABLE[0x2C] = new int[]{0,0,31,4,4}; // light down and horizontal
        TABLE[0x2D] = new int[]{0,28,31,28,4}; // left heavy and right down light
        TABLE[0x2E] = new int[]{0,7,31,7,4}; // right heavy and left down light
        TABLE[0x2F] = new int[]{0,31,31,31,4}; // down light and horizontal heavy
        TABLE[0x30] = new int[]{0,0,31,14,14}; // down heavy and horizontal light
        TABLE[0x31] = new int[]{0,30,31,30,14}; // right light and left down heavy
        TABLE[0x32] = new int[]{0,15,31,15,14}; // left light and right down heavy
        TABLE[0x33] = new int[]{0,31,31,31,14}; // heavy down and horizontal
        TABLE[0x34] = new int[]{4,4,31,0,0}; // light up and horizontal
        TABLE[0x35] = new int[]{4,28,31,28,0}; // left heavy and right up light
        TABLE[0x36] = new int[]{4,7,31,7,0}; // right heavy and left up light
        TABLE[0x37] = new int[]{4,31,31,31,0}; // up light and horizontal heavy
        TABLE[0x38] = new int[]{14,14,31,0,0}; // up heavy and horizontal light
        TABLE[0x39] = new int[]{14,30,31,30,0}; // right light and left up heavy
        TABLE[0x3A] = new int[]{14,15,31,15,0}; // left light and right up heavy
        TABLE[0x3B] = new int[]{14,31,31,31,0}; // heavy up and horizontal
        TABLE[0x3C] = new int[]{4,4,31,4,4}; // light vertical and horizontal
        TABLE[0x3D] = new int[]{4,28,31,28,4}; // left heavy and right vertical light
        TABLE[0x3E] = new int[]{4,7,31,7,4}; // right heavy and left vertical light
        TABLE[0x3F] = new int[]{4,31,31,31,4}; // vertical light and horizontal heavy
        TABLE[0x40] = new int[]{14,14,31,4,4}; // up heavy and down horizontal light
        TABLE[0x41] = new int[]{4,4,31,14,14}; // down heavy and up horizontal light
        TABLE[0x42] = new int[]{14,14,31,14,14}; // vertical heavy and horizontal light
        TABLE[0x43] = new int[]{14,30,31,30,4}; // left up heavy and right down light
        TABLE[0x44] = new int[]{14,15,31,15,4}; // right up heavy and left down light
        TABLE[0x45] = new int[]{4,30,31,30,14}; // left down heavy and right up light
        TABLE[0x46] = new int[]{4,15,31,15,14}; // right down heavy and left up light
        TABLE[0x47] = new int[]{14,31,31,31,4}; // down light and up horizontal heavy
        TABLE[0x48] = new int[]{4,31,31,31,14}; // up light and down horizontal heavy
        TABLE[0x49] = new int[]{14,30,31,30,14}; // right light and left vertical heavy
        TABLE[0x4A] = new int[]{14,15,31,15,14}; // left light and right vertical heavy
        TABLE[0x4B] = new int[]{14,31,31,31,14}; // heavy vertical and horizontal
        TABLE[0x50] = new int[]{0,31,0,31,0}; // double horizontal
        TABLE[0x51] = new int[]{10,10,10,10,10}; // double vertical
        TABLE[0x52] = new int[]{0,7,4,7,4}; // down single and right double
        TABLE[0x53] = new int[]{0,0,15,10,10}; // down double and right single
        TABLE[0x54] = new int[]{0,15,8,11,10}; // double down and right
        TABLE[0x55] = new int[]{0,28,4,28,4}; // down single and left double
        TABLE[0x56] = new int[]{0,0,30,10,10}; // down double and left single
        TABLE[0x57] = new int[]{0,30,2,26,10}; // double down and left
        TABLE[0x58] = new int[]{4,7,4,7,0}; // up single and right double
        TABLE[0x59] = new int[]{10,10,15,0,0}; // up double and right single
        TABLE[0x5A] = new int[]{10,11,8,15,0}; // double up and right
        TABLE[0x5B] = new int[]{4,28,4,28,0}; // up single and left double
        TABLE[0x5C] = new int[]{10,10,30,0,0}; // up double and left single
        TABLE[0x5D] = new int[]{10,26,2,30,0}; // double up and left
        TABLE[0x5E] = new int[]{4,7,4,7,4}; // vertical single and right double
        TABLE[0x5F] = new int[]{10,10,11,10,10}; // vertical double and right single
        TABLE[0x60] = new int[]{10,11,8,11,10}; // double vertical and right
        TABLE[0x61] = new int[]{4,28,4,28,4}; // vertical single and left double
        TABLE[0x62] = new int[]{10,10,26,10,10}; // vertical double and left single
        TABLE[0x63] = new int[]{10,26,2,26,10}; // double vertical and left
        TABLE[0x64] = new int[]{0,31,0,31,4}; // down single and horizontal double
        TABLE[0x65] = new int[]{0,0,31,10,10}; // down double and horizontal single
        TABLE[0x66] = new int[]{0,31,0,27,10}; // double down and horizontal
        TABLE[0x67] = new int[]{4,31,0,31,0}; // up single and horizontal double
        TABLE[0x68] = new int[]{10,10,31,0,0}; // up double and horizontal single
        TABLE[0x69] = new int[]{10,27,0,31,0}; // double up and horizontal
        TABLE[0x6A] = new int[]{4,31,4,31,4}; // vertical single and horizontal double
        TABLE[0x6B] = new int[]{10,10,31,10,10}; // vertical double and horizontal single
        TABLE[0x6C] = new int[]{10,27,0,27,10}; // double vertical and horizontal
        TABLE[0x74] = new int[]{0,0,28,0,0}; // light left
        TABLE[0x75] = new int[]{4,4,4,0,0}; // light up
        TABLE[0x76] = new int[]{0,0,7,0,0}; // light right
        TABLE[0x77] = new int[]{0,0,4,4,4}; // light down
        TABLE[0x78] = new int[]{0,28,28,28,0}; // heavy left
        TABLE[0x79] = new int[]{14,14,14,0,0}; // heavy up
        TABLE[0x7A] = new int[]{0,7,7,7,0}; // heavy right
        TABLE[0x7B] = new int[]{0,0,14,14,14}; // heavy down
        TABLE[0x7C] = new int[]{0,7,31,7,0}; // light left and heavy right
        TABLE[0x7D] = new int[]{4,4,14,14,14}; // light up and heavy down
        TABLE[0x7E] = new int[]{0,28,31,28,0}; // heavy left and light right
        TABLE[0x7F] = new int[]{14,14,14,4,4}; // heavy up and light down
    }

    static int[] rows(int codePoint) {
        final int index = codePoint - 0x2500;
        return index >= 0 && index < TABLE.length ? TABLE[index] : null;
    }
    private BoxDrawingTable() {}
}
