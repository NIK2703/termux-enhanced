package com.termux.app.terminal.shared;

import android.app.Activity;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.app.terminal.ui.TermuxColorSchemeManager;

import java.lang.reflect.Method;

/**
 * The drawables and button treatments shared by the terminal's panel and the controls that float
 * over it: the oval backgrounds, the floating toggle/quick-action buttons, the text input field
 * (including its selection handles) and the input panel container.
 *
 * <p>The colours are supplied by the caller because they are derived from the live terminal
 * scheme; nothing here owns state.</p>
 */
public final class FloatingControlStyles {

    private FloatingControlStyles() {
    }

    /** A plain oval fill (no stroke). */
    @NonNull
    public static GradientDrawable createOvalDrawable(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        return d;
    }

    /** An oval fill with a stroke of {@code strokePx} in {@code strokeColor}. */
    @NonNull
    public static GradientDrawable createOvalDrawable(int color, int strokePx, int strokeColor) {
        GradientDrawable d = createOvalDrawable(color);
        d.setStroke(strokePx, strokeColor);
        return d;
    }

    /** Oval {@code activeFill} on pressed/selected, {@code idleColor} otherwise. */
    @NonNull
    public static StateListDrawable createOvalStateListDrawable(int idleColor, int activeFill) {
        GradientDrawable idle = createOvalDrawable(idleColor);
        GradientDrawable active = createOvalDrawable(activeFill);
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_pressed}, active);
        states.addState(new int[]{android.R.attr.state_selected}, active);
        states.addState(new int[]{}, idle);
        return states;
    }

    /** Stroked oval with {@code activeFill} on press/focus/selection and {@code idleColor} at rest. */
    @NonNull
    public static StateListDrawable createOvalStateListDrawable(int idleColor, int activeFill,
                                                               int strokePx, int strokeColor) {
        GradientDrawable active = createOvalDrawable(activeFill, strokePx, strokeColor);
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_pressed}, active);
        states.addState(new int[]{android.R.attr.state_focused}, active);
        states.addState(new int[]{android.R.attr.state_selected}, active);
        states.addState(new int[]{}, createOvalDrawable(idleColor, strokePx, strokeColor));
        return states;
    }

    /**
     * Style the button with the given id like the input-panel toggle: fill/stroke, press/focus
     * states, icon tint and shadow. Does nothing when the activity has no such button.
     */
    public static void applyFloatingButtonStyle(@NonNull Activity activity, int viewId, int fill,
                                                int stroke, int strokePx, int textColor,
                                                int elevationPx, int shadowColor) {
        final ImageButton button = activity.findViewById(viewId);
        if (button == null) {
            return;
        }
        applyFloatingButtonStyle(button, fill, stroke, strokePx, textColor, elevationPx, shadowColor);
    }

    /** Style a button like the input-panel toggle: fill/stroke, press/focus states, icon tint,
     * shadow. */
    private static void applyFloatingButtonStyle(ImageButton button, int fill, int stroke,
                                                 int strokePx, int textColor, int elevationPx,
                                                 int shadowColor) {
        // The add-session buttons hold the active fill with state_selected for the whole swipe,
        // including the frames after the finger has left the button's bounds.
        applyCircleButtonStyle(button,
                createOvalStateListDrawable(fill, stroke, strokePx, stroke), textColor);
        FloatingShadow.apply(button, elevationPx, shadowColor);
    }

    /**
     * Give the button with the given id the oval idle/active treatment and tint its icon. Does
     * nothing when the activity has no such button.
     */
    public static void applyCircleButtonStyle(@NonNull Activity activity, int viewId, int idleColor,
                                              int activeFill, int textColor) {
        final ImageButton button = activity.findViewById(viewId);
        if (button == null) {
            return;
        }
        applyCircleButtonStyle(button, createOvalStateListDrawable(idleColor, activeFill), textColor);
    }

    /** Install {@code states} on a circle button and tint its icon with the scheme foreground. */
    private static void applyCircleButtonStyle(ImageButton button, StateListDrawable states,
                                               int textColor) {
        button.setBackground(states);
        button.setColorFilter(textColor, android.graphics.PorterDuff.Mode.SRC_ATOP);
        // View has no foreground before API 23 — neither the setter nor the android:foreground
        // attribute — so there is nothing to clear there. Unguarded this throws NoSuchMethodError on
        // 21-22, on the start-up path (applyPanelColors) and again on every service attach.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            button.setForeground(null);
        }
    }

    /** Apply the scheme foreground, hint, highlight and selection-handle tint to the input field. */
    public static void applyTextInputColors(@NonNull Activity activity, int textColor,
                                            int highlightColor) {
        final EditText textInput = activity.findViewById(R.id.terminal_toolbar_text_input);
        if (textInput == null) {
            return;
        }
        textInput.setTextColor(textColor);
        textInput.setHintTextColor(TermuxColorSchemeManager.withAlpha(textColor, 0x80));
        textInput.setHighlightColor(highlightColor);
        tintSelectionHandles(textInput, textColor);
    }

    /** Paint the input panel's container with the given fill and stroke, when it has a background. */
    public static void applyTextInputPanelColors(@Nullable View container, int fill, int stroke) {
        if (container == null || !(container.getBackground() instanceof GradientDrawable)) {
            return;
        }
        final GradientDrawable d = (GradientDrawable) container.getBackground().mutate();
        d.setColor(fill);
        d.setStroke(Math.round(
            container.getResources().getDimension(R.dimen.terminal_text_input_stroke)), stroke);
    }

    /**
     * Tint the three text-selection drag handles (left, right, paste/cursor) of the text input
     * field to the given {@code color}, so they match the terminal colour scheme instead of the
     * theme's static accent colour.
     * <p>
     * Uses reflection to call the public {@code getTextSelectHandle*()} / {@code setTextSelectHandle*()}
     * methods (public API since API 29). The fields themselves are avoided because on modern
     * Android the hidden-API blocklist prevents accessing {@code mSelectHandleLeft} etc. via
     * reflection.
     * <p>
     * On API < 29 this is a silent no-op (no public API, and fields are blocked on API 28+).
     * <p>
     * Silent best-effort: does nothing on API levels or ROM variants that lack these methods.
     */
    private static void tintSelectionHandles(@NonNull EditText editText, int tintColor) {
        try {
            Class<?> tvClass = TextView.class;
            // Public API methods available since API 29 → accessible via reflection even when
            // compileSdk < 29. Not blocked by hidden API restrictions because they are public.
            String[][] apiDefs = {
                {"getTextSelectHandleLeft",   "setTextSelectHandleLeft"},
                {"getTextSelectHandleRight",  "setTextSelectHandleRight"},
                {"getTextSelectHandle",       "setTextSelectHandle"},
            };
            for (String[] def : apiDefs) {
                String getterName = def[0];
                String setterName = def[1];
                Method getter;
                try {
                    getter = tvClass.getMethod(getterName);
                } catch (NoSuchMethodException e) {
                    continue; // API level below 29 → skip
                }
                Object obj = getter.invoke(editText);
                if (obj instanceof Drawable) {
                    Drawable d = ((Drawable) obj).mutate();
                    d.setTint(tintColor);
                    try {
                        Method setter = tvClass.getMethod(setterName, Drawable.class);
                        setter.invoke(editText, d);
                    } catch (NoSuchMethodException ignored) {
                        // Setter not available on this ROM
                    }
                }
            }
            editText.invalidate();
        } catch (Exception e) {
            // Best-effort — silently ignore.
        }
    }

}
