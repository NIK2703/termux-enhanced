package com.termux.app.terminal.session;

import android.graphics.Typeface;
import android.util.Log;
import android.util.Xml;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.terminal.TerminalFontDesc;
import com.termux.terminal.TerminalFontSet;

import org.xmlpull.v1.XmlPullParser;

import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Resolves the Canvas typeface and the ordered native-renderer font descriptors from the same
 * user font / Android font configuration decision.
 *
 * <p>Canvas still uses {@link Typeface}; the descriptor list is the Java-side input for the
 * optional native renderer's FreeType/HarfBuzz grid. Relative paths in fonts.xml are resolved
 * against the standard Android font directories, and missing files are skipped.</p>
 */
public final class TerminalFontResolver {

    private static final String LOG_TAG = "TerminalFontResolver";

    private static final String[] FONT_CONFIG_FILES = {
        "/system/etc/fonts.xml",
        "/product/etc/fonts.xml",
        "/system_ext/etc/fonts.xml",
        "/vendor/etc/fonts.xml",
        "/odm/etc/fonts.xml",
    };

    private static final String[] FONT_DIRS = {
        "/system/fonts",
        "/product/fonts",
        "/system_ext/fonts",
        "/vendor/fonts",
        "/odm/fonts",
    };

    private TerminalFontResolver() {
    }

    /** Canvas typeface and native descriptor set that describe the same resolved fonts. */
    public static final class Result {
        @NonNull
        public final Typeface typeface;
        @NonNull
        public final TerminalFontSet fontSet;

        Result(@NonNull Typeface typeface, @NonNull TerminalFontSet fontSet) {
            this.typeface = typeface;
            this.fontSet = fontSet;
        }
    }

    @NonNull
    public static Result resolve(@Nullable File userFontFile) {
        final boolean hasUserFont = userFontFile != null
            && userFontFile.isFile()
            && userFontFile.length() > 0;
        final Typeface typeface = hasUserFont
            ? Typeface.createFromFile(userFontFile)
            : Typeface.MONOSPACE;
        final List<TerminalFontDesc> descriptors = new ArrayList<>();
        final Set<String> seenFallback = new HashSet<>();
        int fallbackOrder = 0;

        if (hasUserFont) {
            final String userPath = userFontFile.getAbsolutePath();
            descriptors.add(TerminalFontDesc.primary(userPath, TerminalFontDesc.SOURCE_USER));
            seenFallback.add(userPath + "#0");
            fallbackOrder = 1;
        }

        final ParsedFonts parsed = ParsedFonts.parse();
        if (!hasUserFont) {
            final List<FontFace> monospace = parsed.resolveFamily("monospace");
            final Set<String> primarySeen = new HashSet<>();
            for (FontFace face : monospace) {
                final String key = face.path + "#" + face.faceIndex;
                if (!primarySeen.add(key)) {
                    continue;
                }
                descriptors.add(new TerminalFontDesc(
                    face.path,
                    face.faceIndex,
                    face.style,
                    false,
                    0,
                    face.weight,
                    face.italic,
                    TerminalFontDesc.SOURCE_SYSTEM));
                seenFallback.add(key);
            }
            if (descriptors.isEmpty()) {
                Log.w(LOG_TAG, "No monospace font found; native font descriptors unavailable");
            }
        }

        for (FontFace face : parsed.fallbackFaces) {
            final String key = face.path + "#" + face.faceIndex;
            if (!seenFallback.add(key)) {
                continue;
            }
            descriptors.add(new TerminalFontDesc(
                face.path,
                face.faceIndex,
                face.style,
                true,
                fallbackOrder++,
                face.weight,
                face.italic,
                TerminalFontDesc.SOURCE_SYSTEM));
        }

        return new Result(typeface, new TerminalFontSet(0L, descriptors.toArray(new TerminalFontDesc[0])));
    }

    private static final class FontFace {
        final String path;
        final int faceIndex;
        final int style;
        final int weight;
        final boolean italic;

        FontFace(String path, int faceIndex, int style, int weight, boolean italic) {
            this.path = path;
            this.faceIndex = faceIndex;
            this.style = style;
            this.weight = weight;
            this.italic = italic;
        }
    }

    private static final class Family {
        final String name;
        final boolean ignored;
        final List<FontFace> faces = new ArrayList<>();

        Family(String name, boolean ignored) {
            this.name = name;
            this.ignored = ignored;
        }
    }

    private static final class ParsedFonts {
        final List<Family> families = new ArrayList<>();
        final Map<String, Family> namedFamilies = new HashMap<>();
        final Map<String, String> aliases = new HashMap<>();
        final List<FontFace> fallbackFaces = new ArrayList<>();

        static ParsedFonts parse() {
            final ParsedFonts result = new ParsedFonts();
            final Set<String> parsedFiles = new HashSet<>();
            for (String path : FONT_CONFIG_FILES) {
                final File file = new File(path);
                if (!file.isFile()) {
                    continue;
                }
                String canonical;
                try {
                    canonical = file.getCanonicalPath();
                } catch (Exception e) {
                    canonical = file.getAbsolutePath();
                }
                if (!parsedFiles.add(canonical)) {
                    continue;
                }
                result.parseConfigFile(file);
            }
            return result;
        }

        private void parseConfigFile(File file) {
            try (FileInputStream in = new FileInputStream(file)) {
                final XmlPullParser parser = Xml.newPullParser();
                parser.setInput(in, "UTF-8");
                Family current = null;
                int eventType = parser.getEventType();
                while (eventType != XmlPullParser.END_DOCUMENT) {
                    if (eventType == XmlPullParser.START_TAG) {
                        final String tag = parser.getName();
                        if ("family".equals(tag)) {
                            String name = parser.getAttributeValue(null, "name");
                            boolean ignored = "true".equals(parser.getAttributeValue(null, "ignore"));
                            current = new Family(name, ignored);
                            families.add(current);
                            if (name != null && !name.isEmpty() && !ignored && !namedFamilies.containsKey(name)) {
                                namedFamilies.put(name, current);
                            }
                        } else if ("alias".equals(tag)) {
                            final String name = parser.getAttributeValue(null, "name");
                            final String to = parser.getAttributeValue(null, "to");
                            if (name != null && to != null) {
                                aliases.put(name, to);
                            }
                        } else if ("font".equals(tag) && current != null) {
                            final int weight = parseWeight(parser.getAttributeValue(null, "weight"));
                            final String styleAttr = parser.getAttributeValue(null, "style");
                            final boolean italic = "italic".equals(styleAttr) || "oblique".equals(styleAttr);
                            final int style = italic
                                ? (weight >= 600 ? TerminalFontDesc.STYLE_BOLD_ITALIC : TerminalFontDesc.STYLE_ITALIC)
                                : (weight >= 600 ? TerminalFontDesc.STYLE_BOLD : TerminalFontDesc.STYLE_REGULAR);
                            final int faceIndex = parseInt(parser.getAttributeValue(null, "index"), 0);
                            final String fileName = readFontFileName(parser);
                            if (!current.ignored) {
                                final String resolved = resolveFontPath(fileName);
                                if (resolved != null) {
                                    current.faces.add(new FontFace(resolved, faceIndex, style, weight, italic));
                                }
                            }
                        }
                    } else if (eventType == XmlPullParser.END_TAG && "family".equals(parser.getName())) {
                        current = null;
                    }
                    eventType = parser.next();
                }
            } catch (Exception e) {
                Log.w(LOG_TAG, "Failed to parse font config " + file, e);
            }
            rebuildFallbackList();
        }

        /** Reads the text content of a {@code <font>} element, ignoring nested {@code <axis>}. */
        private static String readFontFileName(XmlPullParser parser) throws Exception {
            final StringBuilder text = new StringBuilder();
            int depth = 1;
            while (depth > 0) {
                final int event = parser.next();
                if (event == XmlPullParser.END_DOCUMENT) {
                    break;
                }
                if (event == XmlPullParser.START_TAG) {
                    depth++;
                } else if (event == XmlPullParser.END_TAG) {
                    depth--;
                } else if (event == XmlPullParser.TEXT && depth == 1) {
                    text.append(parser.getText());
                }
            }
            return text.toString().trim();
        }

        private static String resolveFontPath(String fileName) {
            if (fileName == null || fileName.isEmpty()) {
                return null;
            }
            if (fileName.charAt(0) == '/') {
                final File absolute = new File(fileName);
                return absolute.isFile() ? absolute.getAbsolutePath() : null;
            }
            for (String dir : FONT_DIRS) {
                final File candidate = new File(dir, fileName);
                if (candidate.isFile()) {
                    return candidate.getAbsolutePath();
                }
            }
            return null;
        }

        private void rebuildFallbackList() {
            fallbackFaces.clear();
            for (Family family : families) {
                if (family.ignored) {
                    continue;
                }
                fallbackFaces.addAll(family.faces);
            }
        }

        List<FontFace> resolveFamily(String name) {
            final List<FontFace> result = new ArrayList<>();
            String currentName = name;
            final Set<String> visited = new HashSet<>();
            while (currentName != null && visited.add(currentName)) {
                final Family family = namedFamilies.get(currentName);
                if (family != null) {
                    result.addAll(family.faces);
                    return result;
                }
                currentName = aliases.get(currentName);
            }
            return result;
        }

        private static int parseWeight(String value) {
            final int weight = parseInt(value, 400);
            return Math.max(1, Math.min(1000, weight));
        }

        private static int parseInt(String value, int fallback) {
            if (value == null) {
                return fallback;
            }
            try {
                return Integer.parseInt(value.trim());
            } catch (NumberFormatException e) {
                return fallback;
            }
        }
    }
}
