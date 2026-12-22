package com.termux.app.fragments.settings;

import android.content.Context;
import android.content.res.TypedArray;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.AttributeSet;
import android.widget.TextView;

import androidx.annotation.Keep;
import androidx.preference.PreferenceViewHolder;
import androidx.preference.SeekBarPreference;

import com.termux.R;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A {@link SeekBarPreference} that shows a unit after the numeric value — {@code 42 px},
 * {@code 5%}, {@code 12 dp} — configured per preference with {@code app:valueUnit} in the XML, and
 * optionally rescaled with {@code app:valueDivisor} (the extra-keys button margin slider counts
 * tenths of a dp, so {@code app:valueDivisor="10"} renders 15 as {@code 1.5 dp}).
 *
 * <p>The displayed number can also be shifted with {@link #setValueOffset(int)}. This lets a
 * slider whose positions are indexes — for example {@code 0 = OFF, 1..9 = 8..16 dp} — still show
 * the real dp value. The offset is display-only; the preference value stays the raw slider
 * position.
 *
 * <p>Units matter: the Display-screen sliders are not all the same kind of number — font size is
 * density-independent pixels, blur radius is pixels, transparency is percent, terminal margins are
 * dp. A bare {@code 12} next to a slider says nothing.
 *
 * <p><b>Why a {@link TextWatcher}.</b> {@code SeekBarPreference} owns the label and rewrites it
 * itself from package-private {@code updateLabelValue(int)} (a subclass cannot override it; the
 * progress callback is a private inner listener too). The label view
 * ({@code androidx.preference.R.id.seekbar_value}) is the only hook that sees <em>every</em>
 * update: drag, programmatic {@code setValue}, {@code setMin}/{@code setMax}, and every rebind of
 * the recycled row. The watcher normalises whatever text lands there into "number + unit"; it
 * never touches the preference's own value. Rows are recycled, so the previous bind's watcher is
 * detached first (parked in the {@code seekbar_value_watcher_tag} view tag).
 *
 * <p>Without {@code app:valueUnit} and {@code app:valueDivisor} the class behaves exactly like
 * {@link SeekBarPreference}.
 *
 * <p>Referenced from {@code res/xml/*.xml}, hence {@code @Keep}.
 */
@Keep
public class UnitSeekBarPreference extends SeekBarPreference implements TextWatcher {

    /** The number {@code SeekBarPreference} writes into the label (its value is always an int). */
    private static final Pattern NUMBER = Pattern.compile("[-+]?\\d+");

    /** Unit suffix, e.g. {@code "px"}; empty means "show the bare number". */
    private final String mUnit;

    /** Divisor applied to the value before display, e.g. 10 for tenths of a dp. 1 = no scaling. */
    private final int mDivisor;

    /** Multiplier applied to the value before display, e.g. 1000 for thousands of dp/s. */
    private final int mMultiplier;

    /** Added to the value before display, e.g. 7 for a slider whose position 1 means 8 dp. */
    private int mValueOffset;

    /** Label for zero instead of "0", e.g. "OFF"; empty keeps the numeric zero. */
    private final String mZeroText;

    /** The label currently bound to this preference (recycled view — updated on every bind). */
    private TextView mValueView;

    /** Re-entrancy guard for the rewrite triggered by our own {@link TextView#setText}. */
    private boolean mRewriting;

    public UnitSeekBarPreference(Context context, AttributeSet attrs) {
        super(context, attrs);
        mUnit = readUnit(context, attrs);
        mDivisor = readDivisor(context, attrs);
        mMultiplier = readMultiplier(context, attrs);
        mZeroText = readZeroText(context, attrs);
    }

    private static int readMultiplier(Context context, AttributeSet attrs) {
        if (attrs == null) {
            return 1;
        }
        TypedArray a = context.obtainStyledAttributes(attrs, new int[]{R.attr.valueMultiplier});
        try {
            return Math.max(1, a.getInt(0, 1));
        } finally {
            a.recycle();
        }
    }

    private static String readZeroText(Context context, AttributeSet attrs) {
        if (attrs == null) {
            return "";
        }
        TypedArray a = context.obtainStyledAttributes(attrs, new int[]{R.attr.valueZeroText});
        try {
            String text = a.getString(0);
            return text == null ? "" : text;
        } finally {
            a.recycle();
        }
    }

    private static String readUnit(Context context, AttributeSet attrs) {
        if (attrs == null) {
            return "";
        }
        TypedArray a = context.obtainStyledAttributes(attrs, new int[]{R.attr.valueUnit});
        try {
            String unit = a.getString(0);
            return unit == null ? "" : unit;
        } finally {
            a.recycle();
        }
    }

    private static int readDivisor(Context context, AttributeSet attrs) {
        if (attrs == null) {
            return 1;
        }
        TypedArray a = context.obtainStyledAttributes(attrs, new int[]{R.attr.valueDivisor});
        try {
            return Math.max(1, a.getInt(0, 1));
        } finally {
            a.recycle();
        }
    }

    /**
     * Shift the number shown in the value label without changing the preference value.
     *
     * <p>Useful when the slider positions are indexes rather than the final unit value. The next
     * bind rebuilds the label from the raw value, so changing the offset also triggers a rebind.
     */
    public void setValueOffset(int offset) {
        if (mValueOffset == offset) {
            return;
        }
        mValueOffset = offset;
        notifyChanged();
    }

    @Override
    public void onBindViewHolder(PreferenceViewHolder holder) {
        // Drop the watcher left on the view this preference was last bound to, so a stale
        // binding cannot rewrite this preference's label through the old view.
        if (mValueView != null) {
            mValueView.removeTextChangedListener(this);
            mValueView = null;
        }

        TextView valueView = (TextView) holder.findViewById(androidx.preference.R.id.seekbar_value);

        // A recycled row may still carry the watcher of the preference that used it before this
        // one. Detach it before super.onBindViewHolder() writes this preference's raw value:
        // otherwise the old watcher rewrites that number with its unit and offset (the FPS
        // slider showed 12 for a value of 5 after a row previously used by the overview font
        // slider, whose offset is +7), and the stale number is then given this preference's unit.
        if (valueView != null) {
            Object previous = valueView.getTag(R.id.seekbar_value_watcher_tag);
            if (previous instanceof TextWatcher) {
                valueView.removeTextChangedListener((TextWatcher) previous);
                if (previous instanceof UnitSeekBarPreference) {
                    UnitSeekBarPreference previousPreference = (UnitSeekBarPreference) previous;
                    if (previousPreference.mValueView == valueView) {
                        previousPreference.mValueView = null;
                    }
                }
            }
            valueView.setTag(R.id.seekbar_value_watcher_tag, null);
        }

        super.onBindViewHolder(holder);

        if (valueView == null) {
            return;
        }

        valueView.addTextChangedListener(this);
        valueView.setTag(R.id.seekbar_value_watcher_tag, this);

        // super.onBindViewHolder() has just written the bare number into the label.
        mValueView = valueView;
        rewrite(valueView.getText());
    }

    @Override
    public void beforeTextChanged(CharSequence s, int start, int count, int after) { }

    @Override
    public void onTextChanged(CharSequence s, int start, int before, int count) { }

    @Override
    public void afterTextChanged(Editable s) {
        rewrite(s);
    }

    private void rewrite(CharSequence text) {
        if (mRewriting || mValueView == null) {
            return;
        }

        String withUnit = withUnit(text.toString());
        if (withUnit.contentEquals(text)) {
            return;
        }

        mRewriting = true;
        try {
            mValueView.setText(withUnit);
        } finally {
            mRewriting = false;
        }
    }

    /**
     * "42" + "px" -> "42 px"; "42" + "%" -> "42%"; "15" + divisor 10 + "dp" -> "1.5 dp". Idempotent,
     * so it is safe to run on a label that already carries the unit (and on a label the preference
     * has just reset to a bare number).
     */
    private String withUnit(String text) {
        if (isPlainText(text) || needsOffsetButNotNumber(text)) {
            return text;
        }

        Matcher matcher = NUMBER.matcher(text);
        if (!matcher.find()) {
            return text;
        }
        return formatNumber(matcher.group());
    }

    private boolean isPlainText(String text) {
        return mUnit.isEmpty() && mDivisor <= 1 && mMultiplier <= 1 && mValueOffset == 0;
    }

    /**
     * Rewriting an already formatted label with an offset/multiplier would apply it twice: "15 dp"
     * would become "22 dp" and "5000 dp/s" would become "5000000 dp/s".
     */
    private boolean needsOffsetButNotNumber(String text) {
        return (mValueOffset != 0 || mMultiplier > 1) && !NUMBER.matcher(text.trim()).matches();
    }

    private String formatNumber(String number) {
        if (isZeroText(number)) {
            return mZeroText;
        }
        number = applyOffset(number);
        number = applyMultiplier(number);
        number = applyDivisor(number);
        if (mUnit.isEmpty()) {
            return number;
        }

        // A word-like unit reads as a separate token ("12 dp"); a symbol unit hugs the number ("5%").
        String separator = Character.isLetter(mUnit.charAt(0)) ? " " : "";
        return number + separator + mUnit;
    }

    private boolean isZeroText(String number) {
        return !mZeroText.isEmpty()
                && ("0".equals(number) || "+0".equals(number) || "-0".equals(number));
    }

    private String applyOffset(String number) {
        if (mValueOffset == 0) {
            return number;
        }
        return Integer.toString(Integer.parseInt(number) + mValueOffset);
    }

    private String applyMultiplier(String number) {
        if (mMultiplier <= 1) {
            return number;
        }
        return new BigDecimal(number).multiply(BigDecimal.valueOf(mMultiplier)).toPlainString();
    }

    private String applyDivisor(String number) {
        if (mDivisor <= 1) {
            return number;
        }
        // BigDecimal, not String.format: no locale-dependent decimal separator, and
        // stripTrailingZeros() gives "2" for 20/10 and "1.5" for 15/10. The MathContext only
        // matters for a divisor that is not a power of ten, where an exact division would
        // otherwise throw ArithmeticException in the middle of a bind.
        return new BigDecimal(number).divide(BigDecimal.valueOf(mDivisor), MathContext.DECIMAL64)
            .stripTrailingZeros().toPlainString();
    }
}
