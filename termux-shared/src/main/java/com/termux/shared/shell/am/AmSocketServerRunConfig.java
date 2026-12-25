package com.termux.shared.shell.am;

import com.termux.shared.CommonValues;

import android.Manifest;

import androidx.annotation.NonNull;

import com.termux.shared.markdown.MarkdownUtils;
import com.termux.shared.net.socket.local.ILocalSocketManager;
import com.termux.shared.net.socket.local.LocalSocketRunConfig;

import java.io.Serializable;

public class AmSocketServerRunConfig extends LocalSocketRunConfig implements Serializable {

    /**
     * Check if {@link Manifest.permission#SYSTEM_ALERT_WINDOW} has been granted if running on Android `>= 10`
     * if starting activities. Will also check when starting services in case starting foreground
     * service is not allowed.
     *
     * https://developer.android.com/guide/components/activities/background-starts
     */
    private Boolean mCheckDisplayOverAppsPermission;
    public static final boolean DEFAULT_CHECK_DISPLAY_OVER_APPS_PERMISSION = true;

    public AmSocketServerRunConfig(@NonNull String title, @NonNull String path, @NonNull ILocalSocketManager localSocketManagerClient) {
        super(title, path, localSocketManagerClient);
    }

    /** Get {@link #mCheckDisplayOverAppsPermission} if set, otherwise {@link #DEFAULT_CHECK_DISPLAY_OVER_APPS_PERMISSION}. */
    public boolean shouldCheckDisplayOverAppsPermission() {
        return mCheckDisplayOverAppsPermission != null ? mCheckDisplayOverAppsPermission : DEFAULT_CHECK_DISPLAY_OVER_APPS_PERMISSION;
    }

    @NonNull
    @Override
    public String formatString(boolean markdown) {
        final StringBuilder string = new StringBuilder();
        string.append(super.formatString(markdown))
            .append(MarkdownUtils.SUBSECTION_SEPARATOR);
        MarkdownUtils.appendHeading(string, markdown, "Am Command");
        MarkdownUtils.appendSingleLineStringEntry(string, markdown,
            "CheckDisplayOverAppsPermission", shouldCheckDisplayOverAppsPermission(),
            CommonValues.EMPTY_VALUE_PLACEHOLDER);
        return string.toString();
    }


}
