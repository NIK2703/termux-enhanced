package com.termux.terminal;

import junit.framework.TestCase;

/**
 * Port of VTE's {@code src/utf8-test.cc}.
 *
 * <p>The exhaustive decode test and the replacement vectors are adapted from
 * VTE's test suite, which is licensed under LGPL-3.0-or-later. The replacement
 * vectors originally come from Rust's {@code encoding_rs/src/utf8.rs},
 * copyright 2015-2016 Mozilla Foundation and licensed under the MIT license.</p>
 */
public class Utf8DecoderTest extends TestCase {

    private final Utf8Decoder mDecoder = new Utf8Decoder();

    public void testAcceptingTracksSequenceState() {
        mDecoder.reset();
        assertTrue(mDecoder.isAccepting());
        assertEquals(Utf8Decoder.ACCEPT, mDecoder.decode((byte) 'A'));
        assertTrue(mDecoder.isAccepting());

        assertFalse(mDecoder.decode((byte) 0xE2) == Utf8Decoder.ACCEPT);
        assertFalse(mDecoder.isAccepting());
        assertFalse(mDecoder.decode((byte) 0x82) == Utf8Decoder.ACCEPT);
        assertFalse(mDecoder.isAccepting());
        assertEquals(Utf8Decoder.ACCEPT, mDecoder.decode((byte) 0xAC));
        assertTrue(mDecoder.isAccepting());
        assertEquals(0x20AC, mDecoder.codePoint());
    }

    public void testDecodesAllScalarValues() {
        final byte[] encoded = new byte[4];

        for (int codePoint = 0; codePoint < 0x110000; codePoint++) {
            // Surrogates are not Unicode scalar values and have no UTF-8
            // encoding of their own.
            if (codePoint >= 0xD800 && codePoint <= 0xDFFF) continue;

            mDecoder.reset();
            final int length = encodeUtf8(codePoint, encoded);
            int state = Utf8Decoder.ACCEPT;
            for (int i = 0; i < length; i++) {
                state = mDecoder.decode(encoded[i]);
            }

            if (state != Utf8Decoder.ACCEPT) {
                fail("U+" + Integer.toHexString(codePoint) + " ended in state " + state);
            }
            if (mDecoder.codePoint() != codePoint) {
                fail("U+" + Integer.toHexString(codePoint) + " decoded as U+"
                    + Integer.toHexString(mDecoder.codePoint()));
            }
        }
    }

    public void testReplacementSequences() {
        // Empty
        assertDecode("");
        // NUL
        assertDecode("\0", 0x00);
        // ASCII
        assertDecode("ab", 'a', 'b');
        // Low BMP
        assertDecode("a\u00E4Z", 'a', 0xC3, 0xA4, 'Z');
        // High BMP
        assertDecode("a\u2603Z", 'a', 0xE2, 0x98, 0x83, 'Z');
        // Astral
        assertDecode("a\uD83D\uDCA9Z", 'a', 0xF0, 0x9F, 0x92, 0xA9, 'Z');
        // Low BMP with last byte missing
        assertDecode("a\uFFFDZ", 'a', 0xC3, 'Z');
        assertDecode("a\uFFFD", 'a', 0xC3);
        // High BMP with last byte missing
        assertDecode("a\uFFFDZ", 'a', 0xE2, 0x98, 'Z');
        assertDecode("a\uFFFD", 'a', 0xE2, 0x98);
        // Astral with last byte missing
        assertDecode("a\uFFFDZ", 'a', 0xF0, 0x9F, 0x92, 'Z');
        assertDecode("a\uFFFD", 'a', 0xF0, 0x9F, 0x92);
        // Lone highest continuation
        assertDecode("a\uFFFDZ", 'a', 0xBF, 'Z');
        assertDecode("a\uFFFD", 'a', 0xBF);
        // Two lone highest continuations
        assertDecode("a\uFFFD\uFFFDZ", 'a', 0xBF, 0xBF, 'Z');
        assertDecode("a\uFFFD\uFFFD", 'a', 0xBF, 0xBF);
        // Low BMP followed by lowest lone continuation
        assertDecode("a\u00E4\uFFFDZ", 'a', 0xC3, 0xA4, 0x80, 'Z');
        assertDecode("a\u00E4\uFFFD", 'a', 0xC3, 0xA4, 0x80);
        // Low BMP followed by highest lone continuation
        assertDecode("a\u00E4\uFFFDZ", 'a', 0xC3, 0xA4, 0xBF, 'Z');
        assertDecode("a\u00E4\uFFFD", 'a', 0xC3, 0xA4, 0xBF);
        // High BMP followed by lowest lone continuation
        assertDecode("a\u2603\uFFFDZ", 'a', 0xE2, 0x98, 0x83, 0x80, 'Z');
        assertDecode("a\u2603\uFFFD", 'a', 0xE2, 0x98, 0x83, 0x80);
        // High BMP followed by highest lone continuation
        assertDecode("a\u2603\uFFFDZ", 'a', 0xE2, 0x98, 0x83, 0xBF, 'Z');
        assertDecode("a\u2603\uFFFD", 'a', 0xE2, 0x98, 0x83, 0xBF);
        // Astral followed by lowest lone continuation
        assertDecode("a\uD83D\uDCA9\uFFFDZ", 'a', 0xF0, 0x9F, 0x92, 0xA9, 0x80, 'Z');
        assertDecode("a\uD83D\uDCA9\uFFFD", 'a', 0xF0, 0x9F, 0x92, 0xA9, 0x80);
        // Astral followed by highest lone continuation
        assertDecode("a\uD83D\uDCA9\uFFFDZ", 'a', 0xF0, 0x9F, 0x92, 0xA9, 0xBF, 'Z');
        assertDecode("a\uD83D\uDCA9\uFFFD", 'a', 0xF0, 0x9F, 0x92, 0xA9, 0xBF);

        // Boundary conditions
        // Lowest single-byte
        assertDecode("Z\0", 'Z', 0x00);
        assertDecode("Z\0Z", 'Z', 0x00, 'Z');
        // Lowest single-byte as two-byte overlong sequence
        assertDecode("a\uFFFD\uFFFD", 'a', 0xC0, 0x80);
        assertDecode("a\uFFFD\uFFFDZ", 'a', 0xC0, 0x80, 'Z');
        // Lowest single-byte as three-byte overlong sequence
        assertDecode("a\uFFFD\uFFFD\uFFFD", 'a', 0xE0, 0x80, 0x80);
        assertDecode("a\uFFFD\uFFFD\uFFFDZ", 'a', 0xE0, 0x80, 0x80, 'Z');
        // Lowest single-byte as four-byte overlong sequence
        assertDecode("a\uFFFD\uFFFD\uFFFD\uFFFD", 'a', 0xF0, 0x80, 0x80, 0x80);
        assertDecode("a\uFFFD\uFFFD\uFFFD\uFFFDZ", 'a', 0xF0, 0x80, 0x80, 0x80, 'Z');
        // One below lowest single-byte
        assertDecode("a\uFFFD", 'a', 0xFF);
        assertDecode("a\uFFFDZ", 'a', 0xFF, 'Z');
        // Highest single-byte
        assertDecode("a\u007F", 'a', 0x7F);
        assertDecode("a\u007FZ", 'a', 0x7F, 'Z');
        // Highest single-byte as two-byte overlong sequence
        assertDecode("a\uFFFD\uFFFD", 'a', 0xC1, 0xBF);
        assertDecode("a\uFFFD\uFFFDZ", 'a', 0xC1, 0xBF, 'Z');
        // Highest single-byte as three-byte overlong sequence
        assertDecode("a\uFFFD\uFFFD\uFFFD", 'a', 0xE0, 0x81, 0xBF);
        assertDecode("a\uFFFD\uFFFD\uFFFDZ", 'a', 0xE0, 0x81, 0xBF, 'Z');
        // Highest single-byte as four-byte overlong sequence
        assertDecode("a\uFFFD\uFFFD\uFFFD\uFFFD", 'a', 0xF0, 0x80, 0x81, 0xBF);
        assertDecode("a\uFFFD\uFFFD\uFFFD\uFFFDZ", 'a', 0xF0, 0x80, 0x81, 0xBF, 'Z');
        // One past highest single byte (also lone continuation)
        assertDecode("a\uFFFDZ", 'a', 0x80, 'Z');
        assertDecode("a\uFFFD", 'a', 0x80);
        // Two lone continuations
        assertDecode("a\uFFFD\uFFFDZ", 'a', 0x80, 0x80, 'Z');
        assertDecode("a\uFFFD\uFFFD", 'a', 0x80, 0x80);
        // Three lone continuations
        assertDecode("a\uFFFD\uFFFD\uFFFDZ", 'a', 0x80, 0x80, 0x80, 'Z');
        assertDecode("a\uFFFD\uFFFD\uFFFD", 'a', 0x80, 0x80, 0x80);
        // Four lone continuations
        assertDecode("a\uFFFD\uFFFD\uFFFD\uFFFDZ", 'a', 0x80, 0x80, 0x80, 0x80, 'Z');
        assertDecode("a\uFFFD\uFFFD\uFFFD\uFFFD", 'a', 0x80, 0x80, 0x80, 0x80);
        // Lowest two-byte
        assertDecode("a\u0080", 'a', 0xC2, 0x80);
        assertDecode("a\u0080Z", 'a', 0xC2, 0x80, 'Z');
        // Lowest two-byte as three-byte overlong sequence
        assertDecode("a\uFFFD\uFFFD\uFFFD", 'a', 0xE0, 0x82, 0x80);
        assertDecode("a\uFFFD\uFFFD\uFFFDZ", 'a', 0xE0, 0x82, 0x80, 'Z');
        // Lowest two-byte as four-byte overlong sequence
        assertDecode("a\uFFFD\uFFFD\uFFFD\uFFFD", 'a', 0xF0, 0x80, 0x82, 0x80);
        assertDecode("a\uFFFD\uFFFD\uFFFD\uFFFDZ", 'a', 0xF0, 0x80, 0x82, 0x80, 'Z');
        // Lead one below lowest two-byte
        assertDecode("a\uFFFD\uFFFD", 'a', 0xC1, 0x80);
        assertDecode("a\uFFFD\uFFFDZ", 'a', 0xC1, 0x80, 'Z');
        // Trail one below lowest two-byte
        assertDecode("a\uFFFD\u007F", 'a', 0xC2, 0x7F);
        assertDecode("a\uFFFD\u007FZ", 'a', 0xC2, 0x7F, 'Z');
        // Highest two-byte
        assertDecode("a\u07FF", 'a', 0xDF, 0xBF);
        assertDecode("a\u07FFZ", 'a', 0xDF, 0xBF, 'Z');
        // Highest two-byte as three-byte overlong sequence
        assertDecode("a\uFFFD\uFFFD\uFFFD", 'a', 0xE0, 0x9F, 0xBF);
        assertDecode("a\uFFFD\uFFFD\uFFFDZ", 'a', 0xE0, 0x9F, 0xBF, 'Z');
        // Highest two-byte as four-byte overlong sequence
        assertDecode("a\uFFFD\uFFFD\uFFFD\uFFFD", 'a', 0xF0, 0x80, 0x9F, 0xBF);
        assertDecode("a\uFFFD\uFFFD\uFFFD\uFFFDZ", 'a', 0xF0, 0x80, 0x9F, 0xBF, 'Z');
        // Lowest three-byte
        assertDecode("a\u0800", 'a', 0xE0, 0xA0, 0x80);
        assertDecode("a\u0800Z", 'a', 0xE0, 0xA0, 0x80, 'Z');
        // Lowest three-byte as four-byte overlong sequence
        assertDecode("a\uFFFD\uFFFD\uFFFD\uFFFD", 'a', 0xF0, 0x80, 0xA0, 0x80);
        assertDecode("a\uFFFD\uFFFD\uFFFD\uFFFDZ", 'a', 0xF0, 0x80, 0xA0, 0x80, 'Z');
        // Highest below surrogates
        assertDecode("a\uD7FF", 'a', 0xED, 0x9F, 0xBF);
        assertDecode("a\uD7FFZ", 'a', 0xED, 0x9F, 0xBF, 'Z');
        // Highest below surrogates as four-byte overlong sequence
        assertDecode("a\uFFFD\uFFFD\uFFFD\uFFFD", 'a', 0xF0, 0x8D, 0x9F, 0xBF);
        assertDecode("a\uFFFD\uFFFD\uFFFD\uFFFDZ", 'a', 0xF0, 0x8D, 0x9F, 0xBF, 'Z');
        // First surrogate
        assertDecode("a\uFFFD\uFFFD\uFFFD", 'a', 0xED, 0xA0, 0x80);
        assertDecode("a\uFFFD\uFFFD\uFFFDZ", 'a', 0xED, 0xA0, 0x80, 'Z');
        // First surrogate as four-byte overlong sequence
        assertDecode("a\uFFFD\uFFFD\uFFFD\uFFFD", 'a', 0xF0, 0x8D, 0xA0, 0x80);
        assertDecode("a\uFFFD\uFFFD\uFFFD\uFFFDZ", 'a', 0xF0, 0x8D, 0xA0, 0x80, 'Z');
        // Last surrogate
        assertDecode("a\uFFFD\uFFFD\uFFFD", 'a', 0xED, 0xBF, 0xBF);
        assertDecode("a\uFFFD\uFFFD\uFFFDZ", 'a', 0xED, 0xBF, 0xBF, 'Z');
        // Last surrogate as four-byte overlong sequence
        assertDecode("a\uFFFD\uFFFD\uFFFD\uFFFD", 'a', 0xF0, 0x8D, 0xBF, 0xBF);
        assertDecode("a\uFFFD\uFFFD\uFFFD\uFFFDZ", 'a', 0xF0, 0x8D, 0xBF, 0xBF, 'Z');
        // Lowest above surrogates
        assertDecode("a\uE000", 'a', 0xEE, 0x80, 0x80);
        assertDecode("a\uE000Z", 'a', 0xEE, 0x80, 0x80, 'Z');
        // Lowest above surrogates as four-byte overlong sequence
        assertDecode("a\uFFFD\uFFFD\uFFFD\uFFFD", 'a', 0xF0, 0x8E, 0x80, 0x80);
        assertDecode("a\uFFFD\uFFFD\uFFFD\uFFFDZ", 'a', 0xF0, 0x8E, 0x80, 0x80, 'Z');
        // Highest three-byte
        assertDecode("a\uFFFF", 'a', 0xEF, 0xBF, 0xBF);
        assertDecode("a\uFFFFZ", 'a', 0xEF, 0xBF, 0xBF, 'Z');
        // Highest three-byte as four-byte overlong sequence
        assertDecode("a\uFFFD\uFFFD\uFFFD\uFFFD", 'a', 0xF0, 0x8F, 0xBF, 0xBF);
        assertDecode("a\uFFFD\uFFFD\uFFFD\uFFFDZ", 'a', 0xF0, 0x8F, 0xBF, 0xBF, 'Z');
        // Lowest four-byte
        assertDecode("a\uD800\uDC00", 'a', 0xF0, 0x90, 0x80, 0x80);
        assertDecode("a\uD800\uDC00Z", 'a', 0xF0, 0x90, 0x80, 0x80, 'Z');
        // Highest four-byte
        assertDecode("a\uDBFF\uDFFF", 'a', 0xF4, 0x8F, 0xBF, 0xBF);
        assertDecode("a\uDBFF\uDFFFZ", 'a', 0xF4, 0x8F, 0xBF, 0xBF, 'Z');
        // One past highest four-byte
        assertDecode("a\uFFFD\uFFFD\uFFFD\uFFFD", 'a', 0xF4, 0x90, 0x80, 0x80);
        assertDecode("a\uFFFD\uFFFD\uFFFD\uFFFDZ", 'a', 0xF4, 0x90, 0x80, 0x80, 'Z');
        // Highest four-byte with last byte replaced with 0xFF
        assertDecode("a\uFFFD\uFFFD", 'a', 0xF4, 0x8F, 0xBF, 0xFF);
        assertDecode("a\uFFFD\uFFFDZ", 'a', 0xF4, 0x8F, 0xBF, 0xFF, 'Z');

        // Test old-style UTF-8 sequences
        // Five-byte (lowest and highest)
        assertDecode("\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD", 0xF8, 0x80, 0x80, 0x80, 0x80);
        assertDecode("\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD", 0xF8, 0xBF, 0xBF, 0xBF, 0xBF);
        // Six-byte (lowest and highest)
        assertDecode("\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD", 0xFC, 0x80, 0x80, 0x80, 0x80, 0x80);
        assertDecode("\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD", 0xFD, 0xBF, 0xBF, 0xBF, 0xBF, 0xBF);
        // 0xFE "start byte"
        assertDecode("\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD", 0xFE, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80);
        assertDecode("\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD\uFFFD", 0xFE, 0xBF, 0xBF, 0xBF, 0xBF, 0xBF, 0xBF);
    }

    private void assertDecode(String expected, int... bytes) {
        mDecoder.reset();
        final StringBuilder output = new StringBuilder();
        for (int i = 0; i < bytes.length; i++) {
            switch (mDecoder.decode(bytes[i])) {
                case Utf8Decoder.REJECT_REWIND:
                    // This never loops: the next round consumes the byte.
                    i--;
                    // fall through
                case Utf8Decoder.REJECT:
                    mDecoder.reset();
                    // fall through
                case Utf8Decoder.ACCEPT:
                    output.appendCodePoint(mDecoder.codePoint());
                    break;
                default:
                    break;
            }
        }

        // An incomplete sequence at the end of a finite input is replaced too.
        if (mDecoder.flush()) output.appendCodePoint(mDecoder.codePoint());
        assertEquals(expected, output.toString());
    }

    private static int encodeUtf8(int codePoint, byte[] out) {
        if (codePoint < 0x80) {
            out[0] = (byte) codePoint;
            return 1;
        }
        if (codePoint < 0x800) {
            out[0] = (byte) (0xC0 | (codePoint >> 6));
            out[1] = (byte) (0x80 | (codePoint & 0x3F));
            return 2;
        }
        if (codePoint < 0x10000) {
            out[0] = (byte) (0xE0 | (codePoint >> 12));
            out[1] = (byte) (0x80 | ((codePoint >> 6) & 0x3F));
            out[2] = (byte) (0x80 | (codePoint & 0x3F));
            return 3;
        }
        out[0] = (byte) (0xF0 | (codePoint >> 18));
        out[1] = (byte) (0x80 | ((codePoint >> 12) & 0x3F));
        out[2] = (byte) (0x80 | ((codePoint >> 6) & 0x3F));
        out[3] = (byte) (0x80 | (codePoint & 0x3F));
        return 4;
    }
}
