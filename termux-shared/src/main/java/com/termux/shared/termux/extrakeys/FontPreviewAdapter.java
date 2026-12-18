package com.termux.shared.termux.extrakeys;

import android.content.Context;
import android.graphics.Typeface;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.TextView;

import androidx.annotation.NonNull;

import com.termux.shared.R;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Rows of the font picker: one entry per selectable font, drawn <b>in that font</b>, so the list
 * is a set of samples rather than a list of names. Imported fonts are removed from this list when
 * deleted via the picker's long-press confirmation.
 *
 * <p>The typefaces are loaded lazily — a row only pays for its own font the first time it is shown —
 * and memoized in the adapter, which means they are released together with the dialog. That is
 * deliberate: a {@link Typeface} keeps its font data alive natively, so a process-wide cache of
 * every installed font would hold several megabytes for a dialog that is opened a handful of times.
 */
public final class FontPreviewAdapter extends BaseAdapter {

    private final Context mContext;
    private final List<String> mFontNames;
    private final LayoutInflater mInflater;

    /** Loaded typefaces by font entry; lives exactly as long as the dialog. */
    private final Map<String, Typeface> mTypefaces = new HashMap<>();

    /**
     * @param context   a context whose theme should inflate the rows (the dialog context).
     * @param fontNames the entries returned by the font picker list.
     */
    public FontPreviewAdapter(@NonNull Context context, @NonNull String[] fontNames) {
        mContext = context;
        mFontNames = new ArrayList<>(fontNames.length);
        for (String name : fontNames) {
            mFontNames.add(name);
        }

        mInflater = LayoutInflater.from(context);
    }

    @Override
    public int getCount() {
        return mFontNames.size();
    }

    @Override
    public Object getItem(int position) {
        return entryAt(position);
    }

    @NonNull
    String entryAt(int position) {
        return mFontNames.get(position);
    }

    /** Remove a deleted font entry from the list and refresh the rows. */
    void removeEntry(@NonNull String entry) {
        if (mFontNames.remove(entry)) {
            notifyDataSetChanged();
        }
    }

    @Override
    public long getItemId(int position) {
        return position;
    }

    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
        final TextView row;
        if (convertView == null) {
            row = (TextView) mInflater.inflate(R.layout.termux_shared_dialog_font_item, parent, false);
        } else {
            row = (TextView) convertView;
        }

        final String entry = mFontNames.get(position);
        row.setText(FontUtils.fontDisplayName(mContext, entry));
        row.setTypeface(typefaceFor(entry));
        return row;
    }

    /** The typeface of an entry: its own font, or monospace when it cannot be loaded. */
    @NonNull
    private Typeface typefaceFor(String name) {
        if (FontUtils.FONT_DEFAULT.equals(name)) {
            return Typeface.MONOSPACE;
        }
        if (FontUtils.FONT_ADD.equals(name)) {
            return Typeface.DEFAULT;
        }

        final Typeface cached = mTypefaces.get(name);
        if (cached != null) {
            return cached;
        }

        Typeface typeface = FontUtils.loadFontTypeface(mContext, name);
        if (typeface == null) {
            // A font that cannot be parsed is previewed as what the terminal would actually fall
            // back to, rather than as the theme's default face.
            typeface = Typeface.MONOSPACE;
        }
        mTypefaces.put(name, typeface);
        return typeface;
    }
}
