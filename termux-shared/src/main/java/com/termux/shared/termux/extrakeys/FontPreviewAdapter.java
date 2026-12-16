package com.termux.shared.termux.extrakeys;

import android.content.Context;
import android.graphics.Typeface;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageButton;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.R;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Rows of the font picker: one entry per selectable font, drawn <b>in that font</b>, so the list
 * is a set of samples rather than a list of names. Imported fonts get a delete button at the end
 * of their row.
 *
 * <p>The typefaces are loaded lazily — a row only pays for its own font the first time it is shown —
 * and memoized in the adapter, which means they are released together with the dialog. That is
 * deliberate: a {@link Typeface} keeps its font data alive natively, so a process-wide cache of
 * every installed font would hold several megabytes for a dialog that is opened a handful of times.
 */
public final class FontPreviewAdapter extends BaseAdapter {

    /** Called when the user taps the delete button of an imported font row. */
    interface FontDeleteListener {
        /** @return {@code true} if the row should be removed from the adapter. */
        boolean onDeleteFont(@NonNull String fontEntry);
    }

    private final Context mContext;
    private final List<String> mFontNames;
    private final LayoutInflater mInflater;
    @Nullable
    private final FontDeleteListener mDeleteListener;

    /** Loaded typefaces by font entry; lives exactly as long as the dialog. */
    private final Map<String, Typeface> mTypefaces = new HashMap<>();

    /**
     * @param context   a context whose theme should inflate the rows (the dialog context).
     * @param fontNames the entries returned by the font picker list.
     */
    public FontPreviewAdapter(@NonNull Context context, @NonNull String[] fontNames) {
        this(context, fontNames, null);
    }

    FontPreviewAdapter(@NonNull Context context, @NonNull String[] fontNames,
                       @Nullable FontDeleteListener deleteListener) {
        mContext = context;
        mFontNames = new ArrayList<>(fontNames.length);
        for (String name : fontNames) {
            mFontNames.add(name);
        }
        mDeleteListener = deleteListener;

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

    @Override
    public long getItemId(int position) {
        return position;
    }

    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
        final View row;
        if (convertView == null) {
            row = mInflater.inflate(R.layout.termux_shared_dialog_font_item, parent, false);
        } else {
            row = convertView;
        }

        final TextView nameView = row.findViewById(R.id.font_name);
        final ImageButton deleteButton = row.findViewById(R.id.font_delete);
        final String entry = mFontNames.get(position);

        nameView.setText(FontUtils.fontDisplayName(mContext, entry));
        nameView.setTypeface(typefaceFor(entry));

        final boolean deletable = mDeleteListener != null && FontUtils.isImportedFontEntry(entry);
        if (deletable) {
            deleteButton.setVisibility(View.VISIBLE);
            deleteButton.setOnClickListener(v -> {
                if (position >= mFontNames.size()) {
                    return;
                }
                final String currentEntry = mFontNames.get(position);
                if (currentEntry.equals(entry) && mDeleteListener.onDeleteFont(entry)) {
                    mFontNames.remove(position);
                    notifyDataSetChanged();
                }
            });
        } else {
            deleteButton.setVisibility(View.GONE);
            deleteButton.setOnClickListener(null);
        }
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
