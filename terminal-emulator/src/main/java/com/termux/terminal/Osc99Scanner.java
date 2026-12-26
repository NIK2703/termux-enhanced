package com.termux.terminal;

import androidx.annotation.NonNull;

import java.nio.charset.StandardCharsets;

/**
 * Finds {@code OSC 99} desktop notifications in a raw PTY byte stream and hands each complete
 * sequence to {@link Osc99NotificationParser}.
 *
 * <p>Ghostty parses OSC 99 into its own command, but the Termux wrapper does not consume that
 * command, so the full kitty notification metadata would otherwise be lost. The parser already
 * existed in this module but was only used by the previous Java emulator; this scanner feeds it
 * from the Ghostty byte stream without changing how any other escape sequence is handled.</p>
 *
 * <p>Only 99 is captured. Other OSC sequences are skipped as they stream past, so a large OSC 8
 * URI is not copied into this scanner. The parser state survives calls to {@link #feed}, because
 * one OSC 99 sequence, and even one notification, may span multiple PTY reads.</p>
 */
final class Osc99Scanner {

    /** Receives the reply a support query must send back to the program. */
    interface ReplyWriter {
        void write(@NonNull String reply);
    }

    private static final int STATE_GROUND = 0;
    private static final int STATE_ESCAPE = 1;
    private static final int STATE_NUMBER = 2;
    private static final int STATE_CAPTURE = 3;
    private static final int STATE_CAPTURE_ESCAPE = 4;
    private static final int STATE_DISCARD = 5;
    private static final int STATE_DISCARD_ESCAPE = 6;

    private static final byte ESC = 0x1B;
    private static final byte BEL = 0x07;
    private static final byte C1_ST = (byte) 0x9C;
    private static final byte C1_OSC = (byte) 0x9D;

    /**
     * A single notification is already capped by the parser, but the raw sequence can be larger
     * while it is still being assembled. Past this the whole sequence is dropped.
     */
    private static final int MAX_CAPTURE_BYTES = 65536;

    private final Osc99NotificationParser mParser;
    private final ReplyWriter mReplyWriter;
    private byte[] mCapture = new byte[512];
    private int mCaptureLength;
    private int mState = STATE_GROUND;
    private int mNumberMatch;
    private boolean mOverflow;
    private boolean mEnabled = true;

    Osc99Scanner(@NonNull Osc99NotificationParser.Listener listener, @NonNull ReplyWriter replyWriter) {
        mParser = new Osc99NotificationParser(listener);
        mReplyWriter = replyWriter;
    }

    /** Turn OSC 99 capture off without spending work on any PTY bytes or support queries. */
    synchronized void setEnabled(boolean enabled) {
        mEnabled = enabled;
        reset();
    }

    /** Observe {@code length} bytes without consuming them. */
    synchronized void feed(@NonNull byte[] data, int offset, int length) {
        if (!mEnabled) {
            return;
        }
        final int end = offset + length;
        for (int index = offset; index < end; index++) {
            accept(data[index]);
        }
    }

    /** Drop a half-received sequence and any notification chunks from the previous screen. */
    synchronized void reset() {
        mState = STATE_GROUND;
        mNumberMatch = 0;
        mCaptureLength = 0;
        mOverflow = false;
        mParser.reset();
    }

    private void accept(byte value) {
        switch (mState) {
            case STATE_GROUND:
                if (value == ESC) {
                    mState = STATE_ESCAPE;
                } else if (value == C1_OSC) {
                    startNumber();
                }
                return;
            case STATE_ESCAPE:
                if (value == ']') {
                    startNumber();
                } else if (value != ESC) {
                    mState = STATE_GROUND;
                }
                return;
            case STATE_NUMBER:
                acceptNumber(value);
                return;
            case STATE_CAPTURE:
                acceptCapture(value);
                return;
            case STATE_CAPTURE_ESCAPE:
                if (value == '\\') {
                    finishCapture();
                } else if (value == ESC) {
                    append(ESC);
                } else {
                    append(ESC);
                    append(value);
                    mState = STATE_CAPTURE;
                }
                return;
            case STATE_DISCARD:
                if (value == BEL || value == C1_ST) {
                    mState = STATE_GROUND;
                } else if (value == ESC) {
                    mState = STATE_DISCARD_ESCAPE;
                }
                return;
            case STATE_DISCARD_ESCAPE:
                if (value == '\\') {
                    mState = STATE_GROUND;
                } else if (value != ESC) {
                    mState = STATE_DISCARD;
                }
                return;
            default:
                mState = STATE_GROUND;
        }
    }

    private void startNumber() {
        mState = STATE_NUMBER;
        mNumberMatch = 0;
    }

    private void acceptNumber(byte value) {
        if (mNumberMatch == 0 && value == '9') {
            mNumberMatch = 1;
        } else if (mNumberMatch == 1 && value == '9') {
            mNumberMatch = 2;
        } else if (mNumberMatch == 2 && value == ';') {
            mState = STATE_CAPTURE;
            mCaptureLength = 0;
            mOverflow = false;
        } else if (value == BEL || value == C1_ST) {
            mState = STATE_GROUND;
        } else if (value == ESC) {
            mState = STATE_DISCARD_ESCAPE;
        } else {
            mState = STATE_DISCARD;
        }
    }

    private void acceptCapture(byte value) {
        if (value == BEL || value == C1_ST) {
            finishCapture();
        } else if (value == ESC) {
            mState = STATE_CAPTURE_ESCAPE;
        } else {
            append(value);
        }
    }

    private void append(byte value) {
        if (mCaptureLength >= MAX_CAPTURE_BYTES) {
            mOverflow = true;
            mState = STATE_DISCARD;
            return;
        }
        if (mCaptureLength == mCapture.length) {
            int newLength = Math.min(MAX_CAPTURE_BYTES, mCapture.length * 2);
            byte[] grown = new byte[newLength];
            System.arraycopy(mCapture, 0, grown, 0, mCaptureLength);
            mCapture = grown;
        }
        mCapture[mCaptureLength++] = value;
    }

    private void finishCapture() {
        final int length = mCaptureLength;
        final boolean overflow = mOverflow;
        mState = STATE_GROUND;
        mCaptureLength = 0;
        mOverflow = false;
        if (overflow) {
            return;
        }

        String reply = mParser.handle(new String(mCapture, 0, length, StandardCharsets.UTF_8));
        if (reply != null) {
            mReplyWriter.write(reply);
        }
    }
}
