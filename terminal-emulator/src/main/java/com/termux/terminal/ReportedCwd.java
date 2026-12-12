package com.termux.terminal;

import androidx.annotation.Nullable;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/** Parses the working directory a shell reports with OSC 7. */
final class ReportedCwd {

    /** Linux PATH_MAX. Longer reported paths are not used as a session cwd. */
    private static final int MAX_PATH_BYTES = 4096;

    private ReportedCwd() {}

    /** Returns the usable absolute path of a {@code file://} or {@code kitty-shell-cwd://} URL, or null. */
    @Nullable
    static String parse(@Nullable String url) {
        if (url == null) {
            return null;
        }
        String path;
        if (url.startsWith("/")) {
            path = url;
        } else {
            int schemeEnd = url.indexOf("://");
            if (schemeEnd < 0) {
                return null;
            }
            String scheme = url.substring(0, schemeEnd);
            if (!"file".equals(scheme) && !"kitty-shell-cwd".equals(scheme)) {
                return null;
            }
            int pathStart = url.indexOf('/', schemeEnd + 3);
            if (pathStart < 0) {
                return null;
            }
            String encodedPath = url.substring(pathStart);
            if (encodedPath.length() > MAX_PATH_BYTES * 3) {
                return null;
            }
            path = percentDecode(encodedPath);
            if (path == null) {
                return null;
            }
        }
        return isValidPath(path) ? path : null;
    }

    /**
     * OSC 7 comes from an untrusted program. A path is only usable if it is
     * absolute, contains no control characters, and fits into PATH_MAX.
     */
    private static boolean isValidPath(String path) {
        if (path.isEmpty() || path.charAt(0) != '/') {
            return false;
        }
        // UTF-8 never needs fewer bytes than UTF-16 code units.
        if (path.length() > MAX_PATH_BYTES) {
            return false;
        }
        int bytes = 0;
        for (int i = 0; i < path.length(); ) {
            int codePoint = path.codePointAt(i);
            if (Character.isISOControl(codePoint)
                    || (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE)) {
                return false;
            }
            bytes += utf8Length(codePoint);
            if (bytes > MAX_PATH_BYTES) {
                return false;
            }
            i += Character.charCount(codePoint);
        }
        return true;
    }

    private static int utf8Length(int codePoint) {
        if (codePoint <= 0x7F) {
            return 1;
        }
        if (codePoint <= 0x7FF) {
            return 2;
        }
        if (codePoint <= 0xFFFF) {
            return 3;
        }
        return 4;
    }

    @Nullable
    private static String percentDecode(String text) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(Math.min(text.length(), MAX_PATH_BYTES));
        int i = 0;
        while (i < text.length()) {
            if (text.charAt(i) == '%') {
                if (i + 2 >= text.length()) {
                    return null;
                }
                int high = Character.digit(text.charAt(i + 1), 16);
                int low = Character.digit(text.charAt(i + 2), 16);
                if (high < 0 || low < 0) {
                    return null;
                }
                if (bytes.size() >= MAX_PATH_BYTES) {
                    return null;
                }
                bytes.write((high << 4) | low);
                i += 3;
            } else {
                int end = i;
                while (end < text.length() && text.charAt(end) != '%') {
                    end++;
                }
                int remaining = MAX_PATH_BYTES - bytes.size();
                if (end - i > remaining) {
                    return null;
                }
                byte[] raw = text.substring(i, end).getBytes(StandardCharsets.UTF_8);
                if (raw.length > remaining) {
                    return null;
                }
                bytes.write(raw, 0, raw.length);
                i = end;
            }
        }
        return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
    }
}
