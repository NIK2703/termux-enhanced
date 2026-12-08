package com.termux.terminal;

/*
 * UTF-8 decoder based on the DFA from Bjoern Hoehrmann.
 *
 * Copyright © 2008-2009 Bjoern Hoehrmann <bjoern@hoehrmann.de>
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

/**
 * Incremental UTF-8 decoder.
 *
 * <p>The decoder follows the W3C Encoding Standard replacement rules: an
 * ill-formed sequence is replaced by one U+FFFD per maximal subpart, and a
 * byte which can start a new sequence is never consumed as part of the
 * preceding invalid sequence.</p>
 *
 * <p>The state table is adapted from Bjoern Hoehrmann's branchless UTF-8
 * decoder, also used by VTE. See
 * <a href="https://bjoern.hoehrmann.de/utf-8/decoder/dfa/">the DFA description</a>.</p>
 */
final class Utf8Decoder {

    static final int ACCEPT = 0;
    static final int REJECT = 12;
    static final int REJECT_REWIND = 108;

    private int mState = ACCEPT;
    private int mCodePoint = 0xFFFD;

    /**
     * Decode the next byte.
     *
     * @param byteValue the byte to consume, only the low 8 bits are used
     * @return {@link #ACCEPT}, {@link #REJECT}, {@link #REJECT_REWIND}, or an
     *         intermediate state
     */
    int decode(int byteValue) {
        final int type = TABLE[byteValue & 0xFF] & 0xFF;
        mCodePoint = mState != ACCEPT
            ? (byteValue & 0x3F) | (mCodePoint << 6)
            : (0xFF >> type) & byteValue;
        mState = TABLE[256 + mState + type] & 0xFF;
        return mState;
    }

    /** The code point produced by the last {@link #decode(int)} call. */
    int codePoint() {
        return mCodePoint;
    }

    /** True when the next byte starts a new sequence rather than continuing one. */
    boolean isAccepting() {
        return mState == ACCEPT;
    }

    /** Reset the decoder to accept a new sequence. */
    void reset() {
        mState = ACCEPT;
        mCodePoint = 0xFFFD;
    }

    /**
     * Finish a finite input stream.
     *
     * @return whether an incomplete sequence was discarded
     */
    boolean flush() {
        final int state = mState;
        if (state != ACCEPT) {
            reset();
        }
        return state != mState;
    }

    private static final byte[] TABLE = {
        // The first part maps each byte to its UTF-8 character class:
        // 0x00..0x7f: 0
        // 0x80..0x8f: 1
        // 0x90..0x9f: 9
        // 0xa0..0xbf: 7
        // 0xc0..0xc1: 8
        // 0xc2..0xdf: 2
        // 0xe0:       10
        // 0xe1..0xec: 3
        // 0xed:        4
        // 0xee..0xef: 3
        // 0xf0:       11
        // 0xf1..0xf3: 6
        // 0xf4:        5
        // 0xf5..0xff: 8
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
        9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9,
        7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7,
        7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7,
        8, 8, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
        2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2,
        10, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 4, 3, 3,
        11, 6, 6, 6, 5, 8, 8, 8, 8, 8, 8, 8, 8, 8, 8, 8,

        // The transition table, one row per state and one column per byte class.
        // Column order: 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11.
        // State names: 0 accept, 12 reject, 108 reject-rewind, and intermediate
        // states 24..96.
        0, 12, 24, 36, 60, 96, 84, 12, 12, 12, 48, 72,
        12, 12, 12, 12, 12, 12, 12, 12, 12, 12, 12, 12,
        108, 0, 108, 108, 108, 108, 108, 0, 108, 0, 108, 108,
        108, 24, 108, 108, 108, 108, 108, 24, 108, 24, 108, 108,
        108, 108, 108, 108, 108, 108, 108, 24, 108, 108, 108, 108,
        108, 24, 108, 108, 108, 108, 108, 108, 108, 24, 108, 108,
        108, 108, 108, 108, 108, 108, 108, 36, 108, 36, 108, 108,
        108, 36, 108, 108, 108, 108, 108, 36, 108, 36, 108, 108,
        108, 36, 108, 108, 108, 108, 108, 108, 108, 108, 108, 108,
        12, 12, 12, 12, 12, 12, 12, 12, 12, 12, 12, 12,
    };
    Utf8Decoder() {}
}
