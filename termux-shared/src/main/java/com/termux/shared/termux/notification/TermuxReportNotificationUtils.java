package com.termux.shared.termux.notification;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.os.Environment;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;

import com.termux.shared.R;
import com.termux.shared.activities.ReportActivity;
import com.termux.shared.android.AndroidUtils;
import com.termux.shared.data.DataUtils;
import com.termux.shared.file.FileUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.markdown.MarkdownUtils;
import com.termux.shared.models.ReportInfo;
import com.termux.shared.notification.NotificationUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxUtils;
import com.termux.shared.termux.models.UserAction;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;

/**
 * Shared notification and report-file pipeline for Termux crash reports and plugin command errors.
 * The two report kinds differ only in their preference gate, notification channel, fallback title
 * and action name, all of which {@link ReportType} owns.
 */
public final class TermuxReportNotificationUtils {

    public enum ReportType {
        CRASH(
            TermuxConstants.TERMUX_CRASH_REPORTS_NOTIFICATION_CHANNEL_ID,
            TermuxConstants.TERMUX_CRASH_REPORTS_NOTIFICATION_CHANNEL_NAME,
            R.string.title_crash_report,
            UserAction.CRASH_REPORT,
            "TermuxCrashUtils",
            "sendCrashReportNotification"),
        PLUGIN_ERROR(
            TermuxConstants.TERMUX_PLUGIN_COMMAND_ERRORS_NOTIFICATION_CHANNEL_ID,
            TermuxConstants.TERMUX_PLUGIN_COMMAND_ERRORS_NOTIFICATION_CHANNEL_NAME,
            R.string.title_plugin_execution_command_error,
            UserAction.PLUGIN_EXECUTION_COMMAND,
            "TermuxPluginUtils",
            "sendPluginCommandErrorNotification");

        final String mChannelId;
        final String mChannelName;
        @StringRes
        final int mDefaultTitleResId;
        final UserAction mUserAction;
        final String mLogTag;
        final String mNotifyMethodName;

        ReportType(String channelId, String channelName, int defaultTitleResId,
                   UserAction userAction, String logTag, String notifyMethodName) {
            mChannelId = channelId;
            mChannelName = channelName;
            mDefaultTitleResId = defaultTitleResId;
            mUserAction = userAction;
            mLogTag = logTag;
            mNotifyMethodName = notifyMethodName;
        }
    }

    /**
     * Send a report notification built from a message and throwable.
     */
    public static void sendReportNotification(final Context currentPackageContext, String logTag,
                                              CharSequence title, String message, Throwable throwable,
                                              @NonNull ReportType type) {
        sendReportNotification(currentPackageContext, logTag, title, message,
            MarkdownUtils.getMarkdownCodeForString(
                Logger.getMessageAndStackTraceString(message, throwable), true),
            false, false, true, type);
    }

    /**
     * Send a report notification with a caller-supplied notification text.
     */
    public static void sendReportNotification(final Context currentPackageContext, String logTag,
                                              CharSequence title, String notificationTextString,
                                              String message, @NonNull ReportType type) {
        sendReportNotification(currentPackageContext, logTag, title, notificationTextString, message,
            false, false, true, type);
    }

    /**
     * Send a report notification with the title prepended to the markdown body.
     */
    public static void sendReportNotification(final Context currentPackageContext, String logTag,
                                              CharSequence title, String notificationTextString,
                                              String message, boolean forceNotification,
                                              boolean showToast, boolean addDeviceInfo,
                                              @NonNull ReportType type) {
        sendReportNotification(currentPackageContext, logTag, title, notificationTextString,
            MarkdownUtils.HEADING_PREFIX + title + MarkdownUtils.SECTION_SEPARATOR + message
                + MarkdownUtils.SECTION_SEPARATOR,
            forceNotification, showToast, TermuxUtils.AppInfoMode.TERMUX_AND_PLUGIN_PACKAGE,
            addDeviceInfo, type, null);
    }

    /**
     * Send a report notification for a crash or plugin command error.
     *
     * @param packageNameForInfo The package name reported in the app info section, or {@code null}
     *                           to use the current package name.
     */
    public static void sendReportNotification(final Context currentPackageContext, String logTag,
                                              CharSequence title, String notificationTextString,
                                              String message, boolean forceNotification,
                                              boolean showToast, TermuxUtils.AppInfoMode appInfoMode,
                                              boolean addDeviceInfo, @NonNull ReportType type,
                                              @Nullable String packageNameForInfo) {
        if (currentPackageContext == null) {
            return;
        }
        String currentPackageName = currentPackageContext.getPackageName();

        final Context termuxPackageContext = TermuxUtils.getTermuxPackageContext(currentPackageContext);
        if (termuxPackageContext == null) {
            Logger.logWarn(type.mLogTag,
                "Ignoring call to " + type.mNotifyMethodName + "() since failed to get \"" +
                    TermuxConstants.TERMUX_PACKAGE_NAME + "\" package context from \"" +
                    currentPackageName + "\" context");
            return;
        }

        if (!areNotificationsEnabled(termuxPackageContext, forceNotification, type)) {
            return;
        }

        logTag = DataUtils.getDefaultIfNull(logTag, type.mLogTag);

        if (showToast) {
            Logger.showToast(currentPackageContext, notificationTextString, true);
        }

        title = ensureTitle(currentPackageContext, title, type);

        Logger.logDebug(logTag, "Sending \"" + title + "\" notification.");

        final StringBuilder reportString = new StringBuilder(message);
        appendAppInfo(reportString, currentPackageContext, appInfoMode,
            packageNameForInfo != null ? packageNameForInfo : currentPackageName);
        appendDeviceInfo(reportString, currentPackageContext, addDeviceInfo);

        final String userActionName = type.mUserAction.getName();

        ReportInfo reportInfo = new ReportInfo(userActionName, logTag, title.toString());
        reportInfo.setReportString(reportString.toString());
        reportInfo.setReportStringSuffix(MarkdownUtils.SECTION_SEPARATOR + TermuxUtils.getReportIssueMarkdownString(currentPackageContext));
        reportInfo.setAddReportInfoHeaderToMarkdown(true);
        setReportSaveFileLabelAndPath(reportInfo, userActionName);

        ReportActivity.NewInstanceResult result = ReportActivity.newInstance(termuxPackageContext, reportInfo);
        if (result.contentIntent == null) {
            return;
        }

        postReportNotification(currentPackageContext, termuxPackageContext, title,
            notificationTextString, result, type);
    }

    /** Set the default external-storage save path for a report generated for {@code userActionName}. */
    public static void setReportSaveFileLabelAndPath(@NonNull ReportInfo reportInfo,
                                                     @NonNull String userActionName) {
        reportInfo.setReportSaveFileLabelAndPath(userActionName,
            Environment.getExternalStorageDirectory() + "/" +
                FileUtils.sanitizeFileName(TermuxConstants.TERMUX_APP_NAME + "-" + userActionName + ".log", true, true));
    }

    private static boolean areNotificationsEnabled(@NonNull Context termuxPackageContext,
                                                   boolean forceNotification,
                                                   @NonNull ReportType type) {
        TermuxAppSharedPreferences preferences = TermuxAppSharedPreferences.build(termuxPackageContext);
        if (preferences == null) {
            return false;
        }
        boolean enabled = type == ReportType.CRASH
            ? preferences.areCrashReportNotificationsEnabled(true)
            : preferences.arePluginErrorNotificationsEnabled(true);
        return enabled || forceNotification;
    }

    private static CharSequence ensureTitle(@NonNull Context context, @Nullable CharSequence title,
                                            @NonNull ReportType type) {
        if (title != null && !title.toString().isEmpty()) {
            return title;
        }
        return context.getString(type.mDefaultTitleResId, TermuxConstants.TERMUX_APP_NAME);
    }

    private static void appendAppInfo(StringBuilder reportString, Context currentPackageContext,
                                      TermuxUtils.AppInfoMode appInfoMode,
                                      String packageNameForInfo) {
        if (appInfoMode == null) {
            return;
        }
        reportString.append(MarkdownUtils.SECTION_SEPARATOR)
            .append(TermuxUtils.getAppInfoMarkdownString(currentPackageContext, appInfoMode,
                packageNameForInfo));
    }

    private static void appendDeviceInfo(StringBuilder reportString, Context currentPackageContext,
                                         boolean addDeviceInfo) {
        if (!addDeviceInfo) {
            return;
        }
        reportString.append(MarkdownUtils.SECTION_SEPARATOR)
            .append(AndroidUtils.getDeviceInfoMarkdownString(currentPackageContext, true));
    }

    private static void postReportNotification(Context currentPackageContext,
                                               Context termuxPackageContext,
                                               CharSequence title,
                                               String notificationTextString,
                                               ReportActivity.NewInstanceResult result,
                                               @NonNull ReportType type) {
        // Must ensure result code for PendingIntents and id for notification are unique otherwise will override previous
        final int nextNotificationId = TermuxNotificationUtils.getNextNotificationId(termuxPackageContext);

        final PendingIntent contentIntent = PendingIntent.getActivity(termuxPackageContext, nextNotificationId, result.contentIntent, PendingIntent.FLAG_UPDATE_CURRENT);
        final PendingIntent deleteIntent = createDeleteIntent(termuxPackageContext, nextNotificationId, result);

        setupNotificationChannel(termuxPackageContext, type);

        final CharSequence notificationTextCharSequence = MarkdownUtils.getSpannedMarkdownText(termuxPackageContext, notificationTextString);

        final Notification.Builder builder = getNotificationBuilder(currentPackageContext, termuxPackageContext,
            title, notificationTextCharSequence, notificationTextCharSequence, contentIntent, deleteIntent,
            NotificationUtils.NOTIFICATION_MODE_VIBRATE, type);
        if (builder == null) {
            return;
        }

        final NotificationManager notificationManager = NotificationUtils.getNotificationManager(termuxPackageContext);
        if (notificationManager != null) {
            notificationManager.notify(nextNotificationId, builder.build());
        }
    }

    private static PendingIntent createDeleteIntent(Context termuxPackageContext,
                                                    int nextNotificationId,
                                                    ReportActivity.NewInstanceResult result) {
        if (result.deleteIntent == null) {
            return null;
        }
        return PendingIntent.getBroadcast(termuxPackageContext, nextNotificationId, result.deleteIntent, PendingIntent.FLAG_UPDATE_CURRENT);
    }

    @Nullable
    public static Notification.Builder getNotificationBuilder(final Context currentPackageContext,
                                                              final Context termuxPackageContext,
                                                              final CharSequence title,
                                                              final CharSequence notificationText,
                                                              final CharSequence notificationBigText,
                                                              final PendingIntent contentIntent,
                                                              final PendingIntent deleteIntent,
                                                              final int notificationMode,
                                                              @NonNull ReportType type) {
        return TermuxNotificationUtils.getTermuxOrPluginAppNotificationBuilder(
            currentPackageContext, termuxPackageContext,
            type.mChannelId, Notification.PRIORITY_HIGH,
            title, notificationText, notificationBigText, contentIntent, deleteIntent, notificationMode);
    }

    public static void setupNotificationChannel(final Context context, @NonNull ReportType type) {
        NotificationUtils.setupNotificationChannel(context, type.mChannelId,
            type.mChannelName, NotificationManager.IMPORTANCE_HIGH);
    }

    private TermuxReportNotificationUtils() {}
}
