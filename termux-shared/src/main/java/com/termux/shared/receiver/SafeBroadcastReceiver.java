package com.termux.shared.receiver;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import androidx.annotation.NonNull;

/**
 * {@link BroadcastReceiver} that ignores null intents before dispatching to
 * {@link #onReceiveNonNull(Context, Intent)}.
 */
public abstract class SafeBroadcastReceiver extends BroadcastReceiver {

    @Override
    public final void onReceive(Context context, Intent intent) {
        if (intent != null) {
            onReceiveNonNull(context, intent);
        }
    }

    protected abstract void onReceiveNonNull(Context context, @NonNull Intent intent);
}
