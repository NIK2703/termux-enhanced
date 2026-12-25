package com.termux.shared.settings.preferences;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/** A class that holds {@link SharedPreferences} objects for apps. */
public class AppSharedPreferences {

    protected final Context mContext;

    /** The {@link SharedPreferences} that ideally should be created with {@link SharedPreferenceUtils#getPrivateSharedPreferences(Context, String)}. */
    protected final SharedPreferences mSharedPreferences;

    /** The {@link SharedPreferences}that ideally should be created with {@link SharedPreferenceUtils#getPrivateAndMultiProcessSharedPreferences(Context, String)}. */
    protected final SharedPreferences mMultiProcessSharedPreferences;

    protected AppSharedPreferences(@NonNull Context context, @Nullable SharedPreferences sharedPreferences,
                                   @Nullable SharedPreferences multiProcessSharedPreferences) {
        mContext = context;
        mSharedPreferences = sharedPreferences;
        mMultiProcessSharedPreferences = multiProcessSharedPreferences;
    }

    /**
     * Pick the store to read a preference from: the multi-process one when a fresh read is
     * required, otherwise the in-process cache.
     */
    protected SharedPreferences getSharedPreferences(boolean readFromFile) {
        return readFromFile ? mMultiProcessSharedPreferences : mSharedPreferences;
    }

}
