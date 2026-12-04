package com.termux.view;

import androidx.test.platform.app.InstrumentationRegistry;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Shared loader for the Unicode 15.1 emoji sequence corpus used by the androidTest audits. */
final class EmojiTestData {

    private EmojiTestData() {}

    static List<String> loadQualifiedSequences() throws Exception {
        List<String> sequences = new ArrayList<>();
        try (InputStream input = InstrumentationRegistry.getInstrumentation()
                .getContext().getAssets().open("emoji-test-15.1.txt");
             BufferedReader reader = new BufferedReader(
                 new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty() || line.charAt(0) == '#') continue;
                int semicolon = line.indexOf(';');
                if (semicolon < 0) continue;
                String status = line.substring(semicolon + 1).trim();
                if (!status.equals("fully-qualified")
                        && !status.equals("minimally-qualified")) {
                    continue;
                }
                StringBuilder sequence = new StringBuilder();
                for (String field : line.substring(0, semicolon).trim().split("\\s+")) {
                    if (!field.isEmpty()) {
                        sequence.appendCodePoint(Integer.parseInt(field, 16));
                    }
                }
                sequences.add(sequence.toString());
            }
        }
        return sequences;
    }
}
