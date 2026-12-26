package com.termux.shared.termux.extrakeys;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.DialogInterface;
import android.net.Uri;
import android.view.LayoutInflater;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;

import androidx.activity.ComponentActivity;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.ActivityResultRegistry;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.shared.activities.SimpleTextWatcher;
import com.termux.shared.R;
import com.termux.shared.interact.ShareUtils;
import com.termux.shared.interact.ToastUtils;
import com.termux.shared.logger.Logger;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Editor for a new user-defined color scheme. The editor starts from the scheme currently
 * selected for the active theme (Default, Monet, Termux:Style or a previously saved custom
 * scheme), resolved to the exact colors the terminal is painting, so the user edits a copy of
 * what they currently see. The top field names the scheme; the foreground/background swatches
 * and every ANSI palette cell open {@link ColorPickerDialog}; the multiline field at the bottom
 * shows and accepts the exact {@code colors.properties} representation, kept in sync with the
 * swatches.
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
        show(context, isNight, onApplied, null, null);
    }

    static void show(@NonNull Context context, boolean isNight,
                     @Nullable Runnable onApplied, @Nullable Runnable onClosed) {
        show(context, isNight, onApplied, null, onClosed);
    }

    /** Open the editor for an existing user-created scheme (long-press in the picker). */
    static void showForEdit(@NonNull Context context, boolean isNight, @NonNull String entry,
                            @Nullable Runnable onApplied, @Nullable Runnable onClosed) {
        show(context, isNight, onApplied, entry, onClosed);
    }

    private static void show(@NonNull Context context, boolean isNight,
                             @Nullable Runnable onApplied, @Nullable String editEntry,
                             @Nullable Runnable onClosed) {
        final Context dialogContext = ColorSchemeUtils.createDialogContext(context);
        final boolean isEdit = editEntry != null && ColorSchemeUtils.isCustomScheme(editEntry)
            && ColorSchemeUtils.customSchemeFile(editEntry) != null
            && ColorSchemeUtils.customSchemeFile(editEntry).isFile();
        // Seed the editor from the edited scheme, or for a new scheme from the one currently
        // selected for this theme, so the new scheme starts as a copy of what is shown right now.
        final String seedScheme = isEdit ? editEntry
            : ColorSchemeUtils.getSelectedSchemeName(context, isNight);
        final ColorSchemePreview preview = ColorSchemePreview.resolve(context, isNight, seedScheme);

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
        final EditText nameInput = content.findViewById(R.id.color_scheme_name);
        final EditText textInput = content.findViewById(R.id.color_scheme_text);
        final View importButton = content.findViewById(R.id.color_scheme_import);
        final View exportButton = content.findViewById(R.id.color_scheme_export);
        final View copyButton = content.findViewById(R.id.color_scheme_copy);
        final View pasteButton = content.findViewById(R.id.color_scheme_paste);

        final boolean[] updatingText = {false};

        final Runnable refreshViews = () -> refreshViews(dialogContext, colors,
            foregroundSwatch, backgroundSwatch, paletteView);
        refreshViews.run();

        updatingText[0] = true;
        textInput.setText(formatProperties(colors));
        updatingText[0] = false;

        if (isEdit && editEntry != null) {
            final String storedName = ColorSchemeUtils.getCustomSchemeName(editEntry);
            nameInput.setText(storedName != null ? storedName
                : ColorSchemeUtils.schemeDisplayName(dialogContext, editEntry));
            nameInput.setSelection(nameInput.length());
        } else if (!isEdit) {
            nameInput.setText(ColorSchemeUtils.nextCustomSchemeName());
            nameInput.setSelection(nameInput.length());
        }

        bindSwatch(dialogContext, foregroundSwatch, colors, FOREGROUND_INDEX, refreshViews,
            textInput, updatingText);
        bindSwatch(dialogContext, backgroundSwatch, colors, BACKGROUND_INDEX, refreshViews,
            textInput, updatingText);

        paletteView.setOnCellClickListener((index, color) ->
            ColorPickerDialog.show(dialogContext, color, picked -> {
                if (index >= 0 && index < ColorSchemePaletteView.CELL_COUNT) {
                    colors[PALETTE_OFFSET + index] = picked;
                    publishColorChange(refreshViews, textInput, updatingText, colors);
                }
            }));

        textInput.addTextChangedListener(SimpleTextWatcher.ignoringWhileSuppressed(updatingText, s -> {
            final int[] parsed = new int[COLOR_COUNT];
            if (parseProperties(s.toString(), parsed)) {
                System.arraycopy(parsed, 0, colors, 0, COLOR_COUNT);
                refreshViews.run();
                textInput.setError(null);
            }
        }));

        final MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(dialogContext)
            .setTitle(isEdit ? R.string.color_scheme_editor_edit_title
                : R.string.color_scheme_add)
            .setView(content)
            .setPositiveButton(R.string.action_save, null)
            .setNegativeButton(R.string.action_cancel, null);
        if (isEdit) {
            builder.setNeutralButton(R.string.action_delete, null);
        }
        final AlertDialog dialog = builder.create();

        final ClipboardManager clipboard =
            (ClipboardManager) dialogContext.getSystemService(Context.CLIPBOARD_SERVICE);
        copyButton.setOnClickListener(v -> {
            if (clipboard == null) {
                return;
            }
            clipboard.setPrimaryClip(ClipData.newPlainText("color scheme",
                textInput.getText().toString()));
            ToastUtils.showToast(dialogContext,
                dialogContext.getString(R.string.color_scheme_copied), false);
        });
        pasteButton.setOnClickListener(v -> {
            final String pastedText = ShareUtils.getTextStringFromClipboardIfSet(dialogContext, true);
            if (pastedText == null) {
                return;
            }
            final int[] parsed = new int[COLOR_COUNT];
            if (!parsePropertiesOrSetError(dialogContext, textInput, pastedText, parsed)) {
                return;
            }
            textInput.setText(pastedText);
            textInput.setSelection(textInput.length());
        });

        final ComponentActivity activity = findComponentActivity(context);
        final Runnable unregisterLaunchers;
        if (activity == null) {
            // The system document picker needs an Activity result registry; copy/paste still work.
            importButton.setVisibility(View.GONE);
            exportButton.setVisibility(View.GONE);
            unregisterLaunchers = null;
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
                        ToastUtils.showToast(dialogContext,
                            dialogContext.getString(R.string.color_scheme_import_failed), true);
                        return;
                    }
                    System.arraycopy(parsed, 0, colors, 0, COLOR_COUNT);
                    refreshViews.run();
                    updateText(textInput, updatingText, formatProperties(parsed));
                    textInput.setError(null);
                    ToastUtils.showToast(dialogContext,
                        dialogContext.getString(R.string.color_scheme_imported), false);
                });
            final ActivityResultLauncher<String> exportLauncher = registry.register(
                "termux_color_scheme_export_" + requestId,
                new ActivityResultContracts.CreateDocument("text/plain"), uri -> {
                    if (uri == null) {
                        return;
                    }
                    final int[] parsed = parseColorsOrNull(dialogContext, textInput);
                    if (parsed == null) {
                        return;
                    }
                    if (!writeTextToUri(dialogContext, uri, formatProperties(parsed))) {
                        ToastUtils.showToast(dialogContext,
                            dialogContext.getString(R.string.color_scheme_export_failed), true);
                        return;
                    }
                    ToastUtils.showToast(dialogContext,
                        dialogContext.getString(R.string.color_scheme_exported), false);
                });

            importButton.setOnClickListener(v ->
                importLauncher.launch(new String[]{"*/*"}));
            exportButton.setOnClickListener(v -> {
                final int[] parsed = parseColorsOrNull(dialogContext, textInput);
                if (parsed == null) {
                    return;
                }
                exportLauncher.launch(EXPORT_FILE_NAME);
            });

            unregisterLaunchers = () -> {
                importLauncher.unregister();
                exportLauncher.unregister();
            };
        }

        dialog.setOnDismissListener(d -> {
            if (unregisterLaunchers != null) {
                unregisterLaunchers.run();
            }
            if (onClosed != null) {
                onClosed.run();
            }
        });

        dialog.show();

        if (isEdit) {
            dialog.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener(v -> {
                if (editEntry == null) {
                    return;
                }
                final boolean selectedCurrent = isSelectedScheme(context, editEntry, isNight);
                final boolean selectedOther = isSelectedScheme(context, editEntry, !isNight);
                if (!ColorSchemeUtils.deleteCustomScheme(editEntry)) {
                    ToastUtils.showToast(dialogContext,
                        dialogContext.getString(R.string.color_scheme_delete_failed), true);
                    return;
                }
                if (selectedCurrent) {
                    ColorSchemeUtils.applyStylingScheme(context, isNight,
                        ColorSchemeUtils.SCHEME_DEFAULT);
                    ColorSchemeUtils.persistSelection(isNight, ColorSchemeUtils.SCHEME_DEFAULT);
                }
                if (selectedOther) {
                    ColorSchemeUtils.applyStylingScheme(context, !isNight,
                        ColorSchemeUtils.SCHEME_DEFAULT);
                    ColorSchemeUtils.persistSelection(!isNight, ColorSchemeUtils.SCHEME_DEFAULT);
                }
                ToastUtils.showToast(dialogContext,
                    dialogContext.getString(R.string.color_scheme_deleted), false);
                dismissAndNotifyApplied(dialog, selectedCurrent, onApplied);
            });
        }

        final Window window = dialog.getWindow();
        if (window != null) {
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }

        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> {
            final String schemeName =
                ColorSchemeUtils.sanitizeSchemeName(nameInput.getText().toString());
            if (schemeName.isEmpty()) {
                nameInput.setError(dialogContext.getString(
                    R.string.color_scheme_editor_name_required));
                nameInput.requestFocus();
                return;
            }
            nameInput.setError(null);
            final int[] parsed = parseColorsOrNull(dialogContext, textInput);
            if (parsed == null) {
                return;
            }
            final String propertiesText = formatProperties(parsed);
            if (isEdit) {
                if (editEntry == null) {
                    return;
                }
                if (!ColorSchemeUtils.overwriteCustomScheme(editEntry, schemeName,
                        propertiesText)) {
                    textInput.setError(dialogContext.getString(
                        R.string.color_scheme_editor_save_failed));
                    return;
                }
                final boolean selectedCurrent = isSelectedScheme(context, editEntry, isNight);
                final boolean selectedOther = isSelectedScheme(context, editEntry, !isNight);
                if (selectedCurrent && !ColorSchemeUtils.applyStylingScheme(
                        context, isNight, editEntry)) {
                    textInput.setError(dialogContext.getString(
                        R.string.color_scheme_editor_save_failed));
                    return;
                }
                if (selectedOther) {
                    ColorSchemeUtils.applyStylingScheme(context, !isNight, editEntry);
                }
                dismissAndNotifyApplied(dialog, selectedCurrent, onApplied);
                return;
            }
            final String entry = ColorSchemeUtils.saveNewCustomScheme(schemeName, propertiesText);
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
            dismissAndNotifyApplied(dialog, true, onApplied);
        });
    }

    private static void dismissAndNotifyApplied(@NonNull AlertDialog dialog,
                                                boolean selectedCurrent,
                                                @Nullable Runnable onApplied) {
        dialog.dismiss();
        if (selectedCurrent && onApplied != null) {
            onApplied.run();
        }
    }

    @Nullable
    private static int[] parseColorsOrNull(@NonNull Context dialogContext,
                                           @NonNull EditText textInput) {
        final int[] parsed = new int[COLOR_COUNT];
        if (!parsePropertiesOrSetError(dialogContext, textInput,
                textInput.getText().toString(), parsed)) {
            return null;
        }
        return parsed;
    }

    private static boolean parsePropertiesOrSetError(@NonNull Context context,
                                                     @NonNull EditText textInput,
                                                     @NonNull String text,
                                                     @NonNull int[] parsed) {
        if (parseProperties(text, parsed)) {
            return true;
        }
        textInput.setError(context.getString(R.string.color_scheme_editor_invalid));
        return false;
    }

    private static boolean isSelectedScheme(@NonNull Context context, @NonNull String schemeName,
                                            boolean isNight) {
        return schemeName.equals(ColorSchemeUtils.getSelectedSchemeName(context, isNight));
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
        try (InputStream in = ColorSchemeUtils.openUriInputStream(context, uri)) {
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
            ColorPickerDialog.createSquareSwatchDrawable(context, colors[FOREGROUND_INDEX]));
        backgroundSwatch.setBackground(
            ColorPickerDialog.createSquareSwatchDrawable(context, colors[BACKGROUND_INDEX]));

        final int[] palette = new int[ColorSchemePaletteView.CELL_COUNT];
        System.arraycopy(colors, PALETTE_OFFSET, palette, 0,
            ColorSchemePaletteView.CELL_COUNT);
        paletteView.setPalette(palette);
        paletteView.setFrameColor(ColorSchemePreview.blend(
            colors[BACKGROUND_INDEX], colors[FOREGROUND_INDEX], FRAME_BLEND));
    }


    private static void bindSwatch(@NonNull Context dialogContext, @NonNull View swatch,
                                   @NonNull int[] colors, int colorIndex,
                                   @NonNull Runnable refreshViews, @NonNull EditText textInput,
                                   @NonNull boolean[] updatingText) {
        swatch.setOnClickListener(v ->
            ColorPickerDialog.show(dialogContext, colors[colorIndex], picked -> {
                colors[colorIndex] = picked;
                publishColorChange(refreshViews, textInput, updatingText, colors);
            }));
    }

    private static void publishColorChange(@NonNull Runnable refreshViews,
                                           @NonNull EditText textInput,
                                           @NonNull boolean[] updatingText,
                                           @NonNull int[] colors) {
        refreshViews.run();
        updateText(textInput, updatingText, formatProperties(colors));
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
        final int[] parsed = new int[COLOR_COUNT];
        final boolean[] seen = new boolean[COLOR_COUNT];
        final int length = text.length();
        int i = 0;
        while (i < length) {
            while (i < length && isSeparator(text.charAt(i))) {
                i++;
            }
            if (i >= length) {
                break;
            }
            final char first = text.charAt(i);
            if (first == '#' || first == '!') {
                // Accept colors.properties-style comment lines; skip to the end of the line.
                while (i < length && text.charAt(i) != '\n' && text.charAt(i) != '\r') {
                    i++;
                }
                continue;
            }
            final int keyStart = i;
            while (i < length && isKeyChar(text.charAt(i))) {
                i++;
            }
            if (i == keyStart) {
                return false;
            }
            final String key = text.substring(keyStart, i);
            while (i < length && isSeparator(text.charAt(i))) {
                i++;
            }
            if (i >= length || text.charAt(i) != '=') {
                return false;
            }
            i++;
            while (i < length && isSeparator(text.charAt(i))) {
                i++;
            }
            final int valueStart = i;
            while (i < length && !isSeparator(text.charAt(i))) {
                i++;
            }
            if (i == valueStart) {
                return false;
            }
            final int index = colorIndexForKey(key);
            if (index < 0) {
                // Ignore unrelated colors.properties keys such as cursor=...
                continue;
            }
            final int color = ColorSchemeUtils.parseHexColor(text.substring(valueStart, i));
            if (color == 0) {
                return false;
            }
            parsed[index] = color;
            seen[index] = true;
        }
        for (int j = 0; j < COLOR_COUNT; j++) {
            if (!seen[j]) {
                return false;
            }
        }
        System.arraycopy(parsed, 0, out, 0, COLOR_COUNT);
        return true;
    }

    private static boolean isSeparator(char c) {
        return Character.isWhitespace(c) || c == ',' || c == ';';
    }

    private static boolean isKeyChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == '.';
    }

    private static int colorIndexForKey(@NonNull String key) {
        if ("foreground".equals(key)) {
            return FOREGROUND_INDEX;
        }
        if ("background".equals(key)) {
            return BACKGROUND_INDEX;
        }
        if (!key.startsWith("color") || key.length() <= 5 || key.length() > 7) {
            return -1;
        }
        final String suffix = key.substring(5);
        for (int i = 0; i < suffix.length(); i++) {
            if (suffix.charAt(i) < '0' || suffix.charAt(i) > '9') {
                return -1;
            }
        }
        final int ansiIndex = Integer.parseInt(suffix);
        if (ansiIndex < 0 || ansiIndex >= ColorSchemePaletteView.CELL_COUNT) {
            return -1;
        }
        return PALETTE_OFFSET + ansiIndex;
    }
}
