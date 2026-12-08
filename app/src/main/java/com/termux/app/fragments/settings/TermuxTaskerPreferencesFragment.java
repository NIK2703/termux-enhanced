package com.termux.app.fragments.settings;

import android.content.Context;
import android.os.Bundle;

import androidx.annotation.Keep;
import androidx.preference.PreferenceDataStore;

import com.termux.R;
import com.termux.shared.termux.settings.preferences.TermuxTaskerAppSharedPreferences;

@Keep
public class TermuxTaskerPreferencesFragment extends TermuxPreferenceFragmentBase {

    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        Context context = getContext();
        if (context == null) {
            return;
        }

        setupPreferences(TermuxTaskerPreferencesDataStore.getInstance(context), R.xml.termux_tasker_preferences, rootKey);
    }

    public TermuxTaskerPreferencesFragment() {}

    private static class TermuxTaskerPreferencesDataStore extends PreferenceDataStore {

        private final Context mContext;
        private final TermuxTaskerAppSharedPreferences mPreferences;

        private static TermuxTaskerPreferencesDataStore mInstance;

        private TermuxTaskerPreferencesDataStore(Context context) {
            mContext = context;
            mPreferences = TermuxTaskerAppSharedPreferences.build(context, true);
        }

        public static synchronized TermuxTaskerPreferencesDataStore getInstance(Context context) {
            if (mInstance == null) {
                mInstance = new TermuxTaskerPreferencesDataStore(context);
            }
            return mInstance;
        }

    }
}
