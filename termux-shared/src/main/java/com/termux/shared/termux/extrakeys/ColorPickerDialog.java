package com.termux.shared.termux.extrakeys;

import android.content.Context;
import android.content.DialogInterface;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.EditText;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.shared.R;

/**
 * Reusable color picker dialog: HSV view plus a hex {@code #RRGGBB} input field. Opened for the
 * foreground/background swatches and for every ANSI cell of the color-scheme editor.
 */
public final class ColorPickerDialog {

    /** Called when the user confirms a color. */
    public interface OnColorPickedListener {
        void onColorPicked(int color);
    }

    private ColorPickerDialog() {}

    public static void show(@NonNull Context context, int initialColor,
                            @NonNull OnColorPickedListener listener) {
        final Context dialogContext = ColorSchemeUtils.createDialogContext(context);
        final View content = LayoutInflater.from(dialogContext)
            .inflate(R.layout.termux_shared_dialog_color_picker, null);

        final ColorPickerView pickerView = content.findViewById(R.id.color_picker_view);
        final View preview = content.findViewById(R.id.color_picker_preview);
        final EditText hexInput = content.findViewById(R.id.color_picker_hex);

        final boolean[] updatingText = {false};

        pickerView.setColor(initialColor);
        preview.setBackground(createSwatchDrawable(dialogContext, initialColor));
        updatingText[0] = true;
        hexInput.setText(ColorSchemeUtils.formatHexColor(initialColor));
        hexInput.setSelection(hexInput.length());
        updatingText[0] = false;

        pickerView.setOnColorChangedListener(color -> {
            preview.setBackground(createSwatchDrawable(dialogContext, color));
            updatingText[0] = true;
            hexInput.setText(ColorSchemeUtils.formatHexColor(color));
            hexInput.setSelection(hexInput.length());
            updatingText[0] = false;
            hexInput.setError(null);
        });

        hexInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
                if (updatingText[0]) {
                    return;
                }
                final int parsed = ColorSchemeUtils.parseHexColor(s.toString());
                if (parsed != 0) {
                    pickerView.setColor(parsed);
                    preview.setBackground(createSwatchDrawable(dialogContext, parsed));
                    hexInput.setError(null);
                }
            }
        });

        final AlertDialog dialog = new MaterialAlertDialogBuilder(dialogContext)
            .setTitle(R.string.color_picker_title)
            .setView(content)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(R.string.action_cancel, null)
            .create();
        dialog.show();

        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> {
            final int parsed = ColorSchemeUtils.parseHexColor(hexInput.getText().toString());
            if (parsed == 0) {
                hexInput.setError(dialogContext.getString(R.string.color_picker_invalid));
                return;
            }
            listener.onColorPicked(parsed);
            dialog.dismiss();
        });
    }

    /** Rounded color square with a contrasting border, used by the picker preview. */
    @NonNull
    static GradientDrawable createSwatchDrawable(@NonNull Context context, int color) {
        return createSwatchDrawable(context, color, 4f);
    }

    /** Square color swatch with no rounded corners, used by the editor's foreground/background rows. */
    @NonNull
    static GradientDrawable createSquareSwatchDrawable(@NonNull Context context, int color) {
        return createSwatchDrawable(context, color, 0f);
    }

    @NonNull
    private static GradientDrawable createSwatchDrawable(@NonNull Context context, int color,
                                                         float cornerRadiusDp) {
        final float density = context.getResources().getDisplayMetrics().density;
        final GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.RECTANGLE);
        if (cornerRadiusDp > 0f) {
            drawable.setCornerRadius(cornerRadiusDp * density);
        }
        drawable.setColor(color);
        final int borderColor = ColorSchemeUtils.isColorLight(color)
            ? 0x66000000 : 0x66FFFFFF;
        drawable.setStroke(Math.max(1, Math.round(density)), borderColor);
        return drawable;
    }
}
