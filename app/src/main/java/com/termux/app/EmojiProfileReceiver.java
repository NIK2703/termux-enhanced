package com.termux.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import com.termux.view.TerminalView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Diagnostic entry point for the always-on Java emoji render profiler.
 *
 * <p>Protected by {@code android.permission.DUMP}, so only root/shell-side diagnostics can call
 * it. Supported command extra: {@code reset} clears collected samples, {@code report} writes the
 * formatted report to the app files directory and logcat.</p>
 */
public final class EmojiProfileReceiver extends BroadcastReceiver {

    public static final String ACTION = "com.termux.EMOJI_PROFILE";
    public static final String REPORT_FILE = "emoji_profile_report.txt";
    private static final String TAG = "TIPanelCmd";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION.equals(intent.getAction())) {
            return;
        }
        final String cmd = intent.getStringExtra("cmd");
        final Context appContext = context.getApplicationContext();
        final TermuxActivity activity = TermuxActivity.getInstance();
        if (activity == null) {
            Log.i(TAG, "emoji profile: no activity");
            return;
        }
        final PendingResult pending = goAsync();
        activity.runOnUiThread(() -> {
            try {
                TerminalView tv = activity.getActiveTerminalView();
                if (tv == null) {
                    Log.i(TAG, "emoji profile: no terminal view");
                    return;
                }
                if ("reset".equals(cmd)) {
                    tv.resetEmojiRenderProfiling();
                    Log.i(TAG, "emoji profile: reset");
                } else if ("report".equals(cmd)) {
                    final String report = tv.emojiRenderProfileReport();
                    try (FileOutputStream out = new FileOutputStream(
                            new File(appContext.getFilesDir(), REPORT_FILE))) {
                        out.write(report.getBytes(StandardCharsets.UTF_8));
                    } catch (IOException e) {
                        Log.e(TAG, "emoji profile: write failed", e);
                    }
                    Log.i(TAG, report);
                }
            } finally {
                pending.finish();
            }
        });
    }
}
