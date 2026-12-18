package com.termux.shared.termux.extrakeys;

import android.content.ContentResolver;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.DialogInterface;
import android.net.Uri;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.ComponentActivity;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.ActivityResultRegistry;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.shared.R;
import com.termux.shared.logger.Logger;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

/**
 * Editor for a new user-defined color scheme. The editor starts from the scheme currently
 * selected for the active theme (Default, Monet, Termux:Style or a previously saved custom
 * scheme), resolved to the exact colors the terminal is painting, so the user edits a copy of
 * what they currently see. The foreground/background swatches and every ANSI palette cell open
 * {@link ColorPickerDialog}; the multiline field at the bottom shows and accepts the exact
 * {@code colors.properties} representation, kept in sync with the swatches.
 */
public final class ColorSchemeEditorDialog {

    private static final String LOG_TAG = "ColorSchemeEditorDialog";
    private static final int FOREGROUND_INDEX = 0;
    private static final int BACKGROUND_INDEX = 1;
    private static final int PALETTE_OFFSET = 2;
    private static final int COLOR_COUNT = PALETTE_OFFSET + ColorSchemePaletteView.CELL_COUNT;
    private static final float FRAME_BLEND = 0.5f;
    /** Upper bound on an imported scheme file: a scheme is ~500 bytes, anything larger is junk. */
    private static final int MAX_IMPORT_BYTES = 256 * 1024;
    private static final String EXPORT_FILE_NAME = "termux-colors.properties";

    private static long sRequestKeyCounter;

    private ColorSchemeEditorDialog() {}

    public static void show(@NonNull Context context, boolean isNight,
                            @Nullable Runnable onApplied) {
        final Context dialogContext = ColorSchemeUtils.createDialogContext(context);
        // Seed the editor from the scheme currently selected for this theme, so the new scheme
        // starts as a copy of what the terminal is showing right now.
        final ColorSchemePreview preview = ColorSchemePreview.resolve(context, isNight,
            ColorSchemeUtils.getSelectedSchemeName(context, isNight));

        final int[] colors = new int[COLOR_COUNT];
        colors[FOREGROUND_INDEX] = preview.foreground;
        colors[BACKGROUND_INDEX] = preview.background;
        System.arraycopy(preview.palette(), 0, colors, PALETTE_OFFSET,
            ColorSchemePaletteView.CELL_COUNT);

        final View content = LayoutInflater.from(dialogContext)
            .inflate(R.layout.termux_shared_dialog_color_scheme_editor, null);
        final View foregroundSwatch = content.findViewById(R.id.color_scheme_foreground);
        final View backgroundSwatch = content.findViewById(R.id.color_scheme_background);
        final ColorSchemePaletteView paletteView = content.findViewById(R.id.color_scheme_palette);
        final EditText textInput = content.findViewById(R.id.color_scheme_text);
        final View ioActions = content.findViewById(R.id.color_scheme_io_actions);
        final TextView importButton = content.findViewById(R.id.color_scheme_import);
        final TextView exportButton = content.findViewById(R.id.color_scheme_export);

        final boolean[] updatingText = {false};

        final Runnable refreshViews = () -> refreshViews(dialogContext, colors,
            foregroundSwatch, backgroundSwatch, paletteView);
        refreshViews.run();

        updatingText[0] = true;
        textInput.setText(formatProperties(colors));
        updatingText[0] = false;

        foregroundSwatch.setOnClickListener(v ->
            ColorPickerDialog.show(dialogContext, colors[FOREGROUND_INDEX], picked -> {
                colors[FOREGROUND_INDEX] = picked;
                refreshViews.run();
                updateText(textInput, updatingText, formatProperties(colors));
            }));

        backgroundSwatch.setOnClickListener(v ->
            ColorPickerDialog.show(dialogContext, colors[BACKGROUND_INDEX], picked -> {
                colors[BACKGROUND_INDEX] = picked;
                refreshViews.run();
                updateText(textInput, updatingText, formatProperties(colors));
            }));

        paletteView.setOnCellClickListener((index, color) ->
            ColorPickerDialog.show(dialogContext, color, picked -> {
                if (index >= 0 && index < ColorSchemePaletteView.CELL_COUNT) {
                    colors[PALETTE_OFFSET + index] = picked;
                    refreshViews.run();
                    updateText(textInput, updatingText, formatProperties(colors));
                }
            }));

        textInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
                if (updatingText[0]) {
                    return;
                }
                final int[] parsed = new int[COLOR_COUNT];
                if (parseProperties(s.toString(), parsed)) {
                    System.arraycopy(parsed, 0, colors, 0, COLOR_COUNT);
                    refreshViews.run();
                    textInput.setError(null);
                }
            }
        });

        final AlertDialog dialog = new MaterialAlertDialogBuilder(dialogContext)
            .setTitle(R.string.color_scheme_editor_title)
            .setView(content)
            .setPositiveButton(R.string.action_save, null)
            .setNegativeButton(R.string.action_cancel, null)
            .create();

        final ComponentActivity activity = findComponentActivity(context);
        if (activity == null) {
            // The system document picker needs an Activity result registry.
            ioActions.setVisibility(View.GONE);
        } else {
            final ActivityResultRegistry registry = activity.getActivityResultRegistry();
            final long requestId = ++sRequestKeyCounter;
            final ActivityResultLauncher<String[]> importLauncher = registry.register(
                "termux_color_scheme_import_" + requestId,
                new ActivityResultContracts.OpenDocument(), uri -> {
                    if (uri == null) {
                        return;
                    }
                    final String imported = readTextFromUri(dialogContext, uri);
                    final int[] parsed = new int[COLOR_COUNT];
                    if (imported == null || !parseProperties(imported, parsed)) {
                        Toast.makeText(dialogContext, R.string.color_scheme_import_failed,
                            Toast.LENGTH_LONG).show();
                        return;
                    }
                    System.arraycopy(parsed, 0, colors, 0, COLOR_COUNT);
                    refreshViews.run();
                    updateText(textInput, updatingText, formatProperties(parsed));
                    textInput.setError(null);
                    Toast.makeText(dialogContext, R.string.color_scheme_imported,
                        Toast.LENGTH_SHORT).show();
                });
            final ActivityResultLauncher<String> exportLauncher = registry.register(
                "termux_color_scheme_export_" + requestId,
                new ActivityResultContracts.CreateDocument("text/plain"), uri -> {
                    if (uri == null) {
                        return;
                    }
                    final int[] parsed = new int[COLOR_COUNT];
                    if (!parseProperties(textInput.getText().toString(), parsed)) {
                        textInput.setError(dialogContext.getString(
                            R.string.color_scheme_editor_invalid));
                        return;
                    }
                    if (!writeTextToUri(dialogContext, uri, formatProperties(parsed))) {
                        Toast.makeText(dialogContext, R.string.color_scheme_export_failed,
                            Toast.LENGTH_LONG).show();
                        return;
                    }
                    Toast.makeText(dialogContext, R.string.color_scheme_exported,
                        Toast.LENGTH_SHORT).show();
                });

            importButton.setOnClickListener(v ->
                importLauncher.launch(new String[]{"*/*"}));
            exportButton.setOnClickListener(v -> {
                final int[] parsed = new int[COLOR_COUNT];
                if (!parseProperties(textInput.getText().toString(), parsed)) {
                    textInput.setError(dialogContext.getString(
                        R.string.color_scheme_editor_invalid));
                    return;
                }
                exportLauncher.launch(EXPORT_FILE_NAME);
            });

            dialog.setOnDismissListener(d -> {
                importLauncher.unregister();
                exportLauncher.unregister();
            });
        }

        dialog.show();

        final Window window = dialog.getWindow();
        if (window != null) {
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }

        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> {
            final int[] parsed = new int[COLOR_COUNT];
            if (!parseProperties(textInput.getText().toString(), parsed)) {
                textInput.setError(dialogContext.getString(R.string.color_scheme_editor_invalid));
                return;
            }
            final String entry = ColorSchemeUtils.saveNewCustomScheme(formatProperties(parsed));
            if (entry == null) {
                textInput.setError(dialogContext.getString(R.string.color_scheme_editor_save_failed));
                return;
            }
            if (!ColorSchemeUtils.applyStylingScheme(context, isNight, entry)) {
                final File file = ColorSchemeUtils.customSchemeFile(entry);
                if (file != null) {
                    file.delete();
                }
                ColorSchemePreview.clearCache();
                textInput.setError(dialogContext.getString(R.string.color_scheme_editor_save_failed));
                return;
            }
            ColorSchemeUtils.persistSelection(isNight, entry);
            dialog.dismiss();
            if (onApplied != null) {
                onApplied.run();
            }
        });
    }

    @Nullable
    private static ComponentActivity findComponentActivity(@Nullable Context context) {
        Context current = context;
        while (current != null) {
            if (current instanceof ComponentActivity) {
                return (ComponentActivity) current;
            }
            if (current instanceof ContextWrapper) {
                current = ((ContextWrapper) current).getBaseContext();
            } else {
                break;
            }
        }
        return null;
    }

    @Nullable
    private static String readTextFromUri(@NonNull Context context, @NonNull Uri uri) {
        final ContentResolver resolver = context.getContentResolver();
        if (resolver == null) {
            return null;
        }
        try (InputStream in = resolver.openInputStream(uri)) {
            if (in == null) {
                return null;
            }
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            final byte[] buffer = new byte[4096];
            int total = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > MAX_IMPORT_BYTES) {
                    Logger.logError(LOG_TAG, "Imported color scheme exceeds "
                        + MAX_IMPORT_BYTES + " bytes");
                    return null;
                }
                out.write(buffer, 0, read);
            }
            String text = new String(out.toByteArray(), StandardCharsets.UTF_8);
            if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
                text = text.substring(1);
            }
            return text;
        } catch (IOException | SecurityException e) {
            Logger.logError(LOG_TAG, "Failed to read imported color scheme: " + e.getMessage());
            return null;
        }
    }

    private static boolean writeTextToUri(@NonNull Context context, @NonNull Uri uri,
                                          @NonNull String text) {
        final ContentResolver resolver = context.getContentResolver();
        if (resolver == null) {
            return false;
        }
        try (OutputStream out = resolver.openOutputStream(uri, "wt")) {
            if (out == null) {
                return false;
            }
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.flush();
            return true;
        } catch (IOException | SecurityException e) {
            Logger.logError(LOG_TAG, "Failed to write exported color scheme: " + e.getMessage());
            return false;
        }
    }

    private static void refreshViews(@NonNull Context context, @NonNull int[] colors,
                                     @NonNull View foregroundSwatch, @NonNull View backgroundSwatch,
                                     @NonNull ColorSchemePaletteView paletteView) {
        foregroundSwatch.setBackground(
            ColorPickerDialog.createSwatchDrawable(context, colors[FOREGROUND_INDEX]));
        backgroundSwatch.setBackground(
            ColorPickerDialog.createSwatchDrawable(context, colors[BACKGROUND_INDEX]));

        final int[] palette = new int[ColorSchemePaletteView.CELL_COUNT];
        System.arraycopy(colors, PALETTE_OFFSET, palette, 0,
            ColorSchemePaletteView.CELL_COUNT);
        paletteView.setPalette(palette);
        paletteView.setFrameColor(ColorSchemePreview.blend(
            colors[BACKGROUND_INDEX], colors[FOREGROUND_INDEX], FRAME_BLEND));
    }

    private static void updateText(@NonNull EditText input, @NonNull boolean[] updatingText,
                                   @NonNull String text) {
        updatingText[0] = true;
        input.setText(text);
        input.setSelection(input.length());
        updatingText[0] = false;
    }

    @NonNull
    static String formatProperties(@NonNull int[] colors) {
        final StringBuilder sb = new StringBuilder();
        sb.append("foreground=")
            .append(ColorSchemeUtils.formatHexColor(colors[FOREGROUND_INDEX])).append('\n');
        sb.append("background=")
            .append(ColorSchemeUtils.formatHexColor(colors[BACKGROUND_INDEX])).append('\n');
        for (int i = 0; i < ColorSchemePaletteView.CELL_COUNT; i++) {
            sb.append("color").append(i).append('=')
                .append(ColorSchemeUtils.formatHexColor(colors[PALETTE_OFFSET + i]));
            if (i < ColorSchemePaletteView.CELL_COUNT - 1) {
                sb.append('\n');
            }
        }
        return sb.toString();
    }

    static boolean parseProperties(@NonNull String text, @NonNull int[] out) {
        final Properties props = new Properties();
        try (StringReader reader = new StringReader(text)) {
            props.load(reader);
        } catch (IOException | IllegalArgumentException e) {
            return false;
        }
        final int foreground = ColorSchemeUtils.parseHexColor(props.getProperty("foreground"));
        final int background = ColorSchemeUtils.parseHexColor(props.getProperty("background"));
        if (foreground == 0 || background == 0) {
            return false;
        }
        final int[] palette = new int[ColorSchemePaletteView.CELL_COUNT];
        for (int i = 0; i < palette.length; i++) {
            final int color = ColorSchemeUtils.parseHexColor(props.getProperty("color" + i));
            if (color == 0) {
                return false;
            }
            palette[i] = color;
        }
        out[FOREGROUND_INDEX] = foreground;
        out[BACKGROUND_INDEX] = background;
        System.arraycopy(palette, 0, out, PALETTE_OFFSET, palette.length);
        return true;
    }
}
