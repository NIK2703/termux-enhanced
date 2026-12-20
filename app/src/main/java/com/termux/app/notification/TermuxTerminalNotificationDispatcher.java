package com.termux.app.notification;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.Context;
import android.content.Intent;

import android.os.Build;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import com.termux.R;
import com.termux.app.TermuxActivityUtils;
import com.termux.app.bubble.TermuxBubbleManager;
import com.termux.app.terminal.shared.Osc133TabFilter;
import com.termux.shared.logger.Logger;
import com.termux.shared.notification.NotificationUtils;
import com.termux.shared.termux.notification.TermuxNotificationUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;
import com.termux.shared.termux.shell.TermuxShellManager;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.terminal.TerminalNotification;
import com.termux.terminal.TerminalSession;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Turns a {@link TerminalNotification} — a desktop notification a program in a terminal asked for over
 * the kitty OSC 99 protocol — into an Android system notification.
 *
 * <p>One notification is one card, and nothing merges two of them. {@code MessagingStyle} was the
 * reason: its {@code Person} must be named (the platform renders an anonymous one as the literal
 * word {@code null}) and that name is drawn above every message, so the style cannot show a title
 * and content without adding a line that is not the notification's text. The session goes on the card
 * as a subtitle instead.
 */
public final class TermuxTerminalNotificationDispatcher {

    private static final String LOG_TAG = "TermuxTerminalNotificationDispatcher";

    /** How many notifications one session may keep on screen; the oldest is withdrawn past this. */
    private static final int MAX_LIVE_NOTIFICATIONS_PER_SESSION = 8;

    /**
     * Window within which a further notification is dropped, when deduplication is on. Measured: one
     * event arrives as a burst 6-11 ms apart, separate events seconds apart. Nothing is delayed — a
     * notification is posted at once or dropped at once.
     */
    public static final long DUPLICATE_WINDOW_MS = 200;

    private static final Object DUPLICATE_WINDOW_LOCK = new Object();
    /** When a notification was last actually posted, or 0 if none has been. */
    private static long sLastPostedMs = 0;

    /** Creating a channel is a binder round trip, and this runs on every notification. */
    private static volatile boolean sChannelCreated;

    /**
     * Ids the protocol's channel used to carry, before the reason each time was worth a new one. The
     * platform never renames or retires a channel on its own, so without this they outlive the
     * build that made them.
     */
    private static final String[] STALE_CHANNEL_IDS = {
        "termux_terminal_notification_channel",
        "termux_terminal_notification_channel_v2"
    };

    private static boolean insideDuplicateWindow() {
        synchronized (DUPLICATE_WINDOW_LOCK) {
            return sLastPostedMs != 0 && System.currentTimeMillis() - sLastPostedMs < DUPLICATE_WINDOW_MS;
        }
    }

    private static void markPosted() {
        synchronized (DUPLICATE_WINDOW_LOCK) {
            sLastPostedMs = System.currentTimeMillis();
        }
    }

    /**
     * Session handles currently displayed by bound windows, keyed by the window that owns them.
     * Weak keys keep a destroyed activity from being retained; {@link #isSessionOnScreen} only
     * needs the live set of visible session handles.
     */
    private static final Object VISIBLE_SESSION_LOCK = new Object();
    private static final WeakHashMap<Object, String> VISIBLE_SESSIONS = new WeakHashMap<>();

    /** Identifier for terminal-generated notifications, kept separate from OSC 99 protocol ids. */
    private static final AtomicLong COMMAND_NOTIFICATION_SEQUENCE = new AtomicLong();

    /**
     * Record which session a window is showing, or clear it when the window has no session or is
     * not on screen. Called by the activity lifecycle and session page changes.
     */
    public static void setVisibleSession(@NonNull Object windowOwner,
                                         @Nullable String sessionHandle) {
        synchronized (VISIBLE_SESSION_LOCK) {
            if (sessionHandle == null) {
                VISIBLE_SESSIONS.remove(windowOwner);
            } else {
                VISIBLE_SESSIONS.put(windowOwner, sessionHandle);
            }
        }
    }

    /** Stop treating a window's session as on screen. */
    public static void clearVisibleSession(@NonNull Object windowOwner) {
        synchronized (VISIBLE_SESSION_LOCK) {
            VISIBLE_SESSIONS.remove(windowOwner);
        }
    }

    /** Whether any visible window is currently showing the given session. */
    public static boolean isSessionOnScreen(@NonNull String sessionHandle) {
        synchronized (VISIBLE_SESSION_LOCK) {
            return VISIBLE_SESSIONS.containsValue(sessionHandle);
        }
    }

    private static final int REQUEST_CODE_BASE = 0x5400;

    private static volatile boolean sWindowFocused = false;
    private static volatile boolean sWindowVisible = false;

    /** Posted ids, keyed by session handle and the program's own {@code i=}. */
    private static final Map<String, Integer> LIVE_IDS = new LinkedHashMap<>();

    private TermuxTerminalNotificationDispatcher() {
    }

    /** Publishes the window state used for a notification's {@code o} occasions; from the lifecycle. */
    public static void setWindowState(boolean focused, boolean visible) {
        sWindowFocused = focused;
        sWindowVisible = visible;
    }

    /**
     * A notification a program asked not to be announced goes on the same channel as everything else
     * the protocol produces. From API 26 the channel decides what sounds, and nothing on the builder
     * can overrule that, so the only alternative was a second channel for the quiet ones — which put
     * the terminal's notifications on the bubble's channel and left the settings screen claiming the
     * bubble had 78 notifications a day. The sound is the user's to set on {@code Termux OSC 99}.
     */
    @RequiresApi(Build.VERSION_CODES.O)
    private static void createChannel(@NonNull Context context) {
        if (sChannelCreated) {
            return;
        }
        NotificationManager notificationManager = context.getSystemService(NotificationManager.class);
        if (notificationManager == null) {
            return;
        }

        // The protocol's channel was reissued twice, each time for a reason the platform would not
        // undo on a channel that already exists, so the old ids still sit in the settings list
        // carrying this channel's name. Nothing posts to them and no app can: delete them, or
        // "one channel" is a claim the user cannot check.
        for (String staleId : STALE_CHANNEL_IDS) {
            if (notificationManager.getNotificationChannel(staleId) == null) {
                continue;
            }
            notificationManager.deleteNotificationChannel(staleId);
            Logger.logDebug(LOG_TAG, "Deleted stale notification channel " + staleId);
        }

        NotificationChannel channel = new NotificationChannel(
            TermuxConstants.TERMUX_TERMINAL_NOTIFICATION_CHANNEL_ID,
            TermuxConstants.TERMUX_TERMINAL_NOTIFICATION_CHANNEL_NAME,
            NotificationManager.IMPORTANCE_HIGH);
        channel.setDescription(context.getString(R.string.terminal_notification_channel_description));
        notificationManager.createNotificationChannel(channel);
        sChannelCreated = true;
    }

    public static void ensureChannel(@NonNull Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        createChannel(context);
    }

    /**
     * Post a notification requested by a program, honouring its occasions, sound and action keys.
     *
     * <p>When the user chose the toast delivery mode, the alert is shown as a system toast instead
     * of a notification card (see {@link TerminalNotificationToast}). A toast needs no extra
     * permission; it is also not tappable, so no report is sent and the session is not opened.
     * The toast path never falls back to a notification: that would deliver the same alert twice.
     *
     * @return the notification id used, or {@code -1} if no system notification was posted (which
     *         includes the toast path, where no notification exists to have an id).
     */
    public static int post(@NonNull Context context, @NonNull TerminalSession session,
                           @NonNull TerminalNotification notification) {
        return post(context, session, notification, false, false);
    }

    private static int post(@NonNull Context context, @NonNull TerminalSession session,
                            @NonNull TerminalNotification notification, boolean error,
                            boolean commandNotification) {
        if (!shouldShow(notification.getOccasions())) {
            Logger.logDebug(LOG_TAG, "Suppressed notification " + notification.getId()
                + " for " + session.mHandle + ": occasions not satisfied");
            return -1;
        }

        // One object for this post: building it opens both preference files, on the terminal's input
        // thread.
        TermuxAppSharedPreferences prefs = TermuxAppSharedPreferences.build(context);
        CharSequence title = notification.getTitle();
        CharSequence body = notification.getBody();

        boolean deduplicate = prefs != null && prefs.isNotificationDeduplicationEnabled(true);
        // Check before an id is allocated or the duplicate window is extended: a filtered
        // notification must affect neither.
        if (isDropped(context, prefs, title, body, deduplicate, session, notification.getId(),
                commandNotification)) {
            return -1;
        }

        boolean toastMode = prefs != null && (commandNotification
            ? prefs.isNotificationOsc133ToastMode(true)
            : prefs.isNotificationToastMode(true));
        if (toastMode) {
            TerminalNotificationToast.show(context, session, notification,
                prefs.getBellBehaviour(), error);
            // A toast is an alert too: with deduplication on, a burst must not produce a queue of
            // toasts.
            if (deduplicate) {
                markPosted();
            }
            TermuxBubbleManager.noteSessionAskedForAttention(session.mHandle);
            Logger.logDebug(LOG_TAG, "Showed notification toast for " + notification.getId()
                + " in session " + session.mHandle);
            return -1;
        }

        return postAsNotification(context, prefs, session, notification);
    }

    /**
     * Post an OSC 133 command completion notification through the same pipeline and channel as
     * OSC 99 program notifications, so deduplication, prefix filters, inline reply setting and
     * per-session limits apply unchanged. Delivery mode is controlled by the separate OSC 133
     * setting.
     *
     * <p>The only visibility filter is the session itself: a completion is suppressed when that
     * session is the one currently on screen, and is shown when another session is on screen or
     * when Termux is in the background.</p>
     */
    public static int postCommandFinished(@NonNull Context context,
                                          @NonNull TerminalSession session,
                                          @Nullable String commandLine,
                                          boolean error) {
        if (isSessionOnScreen(session.mHandle)) {
            Logger.logDebug(LOG_TAG, "Suppressed command notification for on-screen session "
                + session.mHandle);
            return -1;
        }

        CharSequence title = commandLine;
        if (title == null || title.toString().trim().isEmpty()) {
            title = session.getTitle();
        }
        if (title != null) {
            title = title.toString().replace('\r', ' ').replace('\n', ' ').trim();
        }
        CharSequence body = context.getString(error
            ? R.string.command_notification_error
            : R.string.command_notification_success);
        TerminalNotification notification = TerminalNotification.forTerminalEvent(
            "133;" + COMMAND_NOTIFICATION_SEQUENCE.incrementAndGet(), title, body);
        return post(context, session, notification, error, true);
    }

    private static int postAsNotification(@NonNull Context context,
                                          @Nullable TermuxAppSharedPreferences prefs,
                                          @NonNull TerminalSession session,
                                          @NonNull TerminalNotification notification) {
        NotificationManager manager = NotificationUtils.getNotificationManager(context);
        if (manager == null || !areNotificationsEnabled(manager)) {
            return -1;
        }

        boolean deduplicate = prefs != null && prefs.isNotificationDeduplicationEnabled(true);

        // Normally already done at onStart; kept here so a notification raised before the activity
        // has ever run still lands on a real channel.
        ensureChannel(context);

        int id = acquireId(context, manager, session.mHandle, notification.getId());
        if (id < 0) {
            return -1;
        }

        Notification.Builder builder = buildNotification(context, prefs, session, notification, id);
        if (builder == null) {
            return -1;
        }

        manager.notify(id, builder.build());
        // Stamped only after a real post, so a dropped notification never extends the window.
        if (deduplicate) {
            markPosted();
        }
        Logger.logDebug(LOG_TAG, "Posted notification " + id + " (" + notification.getId()
            + ") for session " + session.mHandle);

        // This card opens full-screen. A bubble is a separate request, so only record its session.
        TermuxBubbleManager.noteSessionAskedForAttention(session.mHandle);
        return id;
    }

    private static boolean isDropped(@NonNull Context context,
                                     TermuxAppSharedPreferences prefs, CharSequence title,
                                     CharSequence body, boolean deduplicate,
                                     TerminalSession session, String notificationId,
                                     boolean commandNotification) {
        if (prefs != null && NotificationPrefixFilter.matchesAny(
            prefs.getNotificationPrefixFilters(true), title, body)) {
            Logger.logDebug(LOG_TAG, "Filtered notification " + notificationId
                + " for " + session.mHandle + ": prefix filter");
            return true;
        }
        if (commandNotification && prefs != null && Osc133TabFilter.isExcluded(context, session,
            prefs.getOsc133PrefixFilters(true), Osc133TabFilter.Effect.NOTIFICATIONS)) {
            Logger.logDebug(LOG_TAG, "Filtered notification " + notificationId
                + " for " + session.mHandle + ": osc133 tab prefix filter");
            return true;
        }
        if (deduplicate && insideDuplicateWindow()) {
            Logger.logDebug(LOG_TAG, "Dropped notification " + notificationId + " for "
                + session.mHandle + ": inside the " + DUPLICATE_WINDOW_MS + " ms window");
            return true;
        }
        return false;
    }

    /**
     * The two visible lines shared by the system card and the toast: a heading and one content
     * line.
     */
    static final class DisplayContent {
        @Nullable final CharSequence title;
        @Nullable final CharSequence text;

        DisplayContent(@Nullable CharSequence title, @Nullable CharSequence text) {
            this.title = title;
            this.text = text;
        }
    }

    /**
     * Compose a notification the same way for both delivery modes:
     * with a title and a body, the title is the heading and the body is the content; with only one
     * field, that text becomes the content and the sending session's name is the heading.
     */
    @NonNull
    static DisplayContent resolveDisplayContent(@NonNull TerminalNotification notification,
                                                @NonNull TerminalSession session) {
        CharSequence title = nonBlank(notification.getTitle());
        CharSequence body = nonBlank(notification.getBody());
        if (title != null && body != null) {
            return new DisplayContent(title, body);
        }
        CharSequence text = title != null ? title : body;
        if (text == null) {
            return new DisplayContent(null, null);
        }
        return new DisplayContent(sessionSubText(session), text);
    }

    @Nullable
    private static CharSequence nonBlank(@Nullable CharSequence text) {
        if (text == null || text.toString().trim().isEmpty()) {
            return null;
        }
        return text;
    }

    private static Notification.Builder buildNotification(Context context,
                                                          TermuxAppSharedPreferences prefs,
                                                          TerminalSession session,
                                                          TerminalNotification notification,
                                                          int id) {
        DisplayContent display = resolveDisplayContent(notification, session);
        CharSequence title = display.title;
        CharSequence body = display.text;
        if (title == null && body == null) {
            return null;
        }
        CharSequence summary = title;
        CharSequence bigText = body;
        boolean silent = notification.isSilent();

        // The `s` key, honoured on the builder: below API 26 that is what decides, from API 26 the
        // channel does and these two arguments are ignored (see createChannel).
        PendingIntent contentIntent = createContentIntent(context, session, id);
        PendingIntent reportIntent = createReportIntent(context, session, notification, id);

        Notification.Builder builder = NotificationUtils.geNotificationBuilder(context,
            TermuxConstants.TERMUX_TERMINAL_NOTIFICATION_CHANNEL_ID,
            silent ? Notification.PRIORITY_LOW : Notification.PRIORITY_HIGH,
            summary, body, bigText, contentIntent, reportIntent,
            silent ? NotificationUtils.NOTIFICATION_MODE_SILENT : NotificationUtils.NOTIFICATION_MODE_ALL);
        if (builder == null) {
            return null;
        }

        builder.setSmallIcon(R.drawable.ic_service_notification);
        builder.setColor(0xFF607D8B);
        builder.setShowWhen(true);
        builder.setAutoCancel(true);
        builder.setOngoing(false);
        // Only reached by a re-send of the same i=, which is an update of a card already on screen.
        builder.setOnlyAlertOnce(true);
        // No setShortcutId and no setGroup: either would make the platform collect these together.
        applySubText(builder, session, title);

        // From the multi-process preferences, since the service posts and must see the value as it is
        // on disk now.
        if (prefs != null && prefs.areNotificationInlineRepliesEnabled(true)) {
            builder.addAction(buildReplyAction(context, session, id));
        }
        return builder;
    }

    private static PendingIntent createContentIntent(Context context, TerminalSession session,
                                                     int id) {
        return PendingIntent.getActivity(context, requestCode(id, 0),
            TermuxActivityUtils.newInstance(context)
                .putExtra(TermuxConstants.EXTRA_TERMINAL_SESSION_HANDLE, session.mHandle),
            PendingIntent.FLAG_UPDATE_CURRENT | immutableFlag());
    }

    private static PendingIntent createReportIntent(Context context, TerminalSession session,
                                                    TerminalNotification notification, int id) {
        if (!notification.isReportOnActivate()) {
            return null;
        }
        Intent report = new Intent(context, TermuxTerminalNotificationReceiver.class)
            .setAction(TermuxConstants.ACTION_TERMINAL_NOTIFICATION_ACTIVATED)
            .putExtra(TermuxConstants.EXTRA_TERMINAL_NOTIFICATION_ID, notification.getId())
            .putExtra(TermuxConstants.EXTRA_TERMINAL_SESSION_HANDLE, session.mHandle);
        return PendingIntent.getBroadcast(context, requestCode(id, 1), report,
            PendingIntent.FLAG_UPDATE_CURRENT | immutableFlag());
    }

    private static void applySubText(Notification.Builder builder, TerminalSession session,
                                     @Nullable CharSequence heading) {
        CharSequence subText = sessionSubText(session);
        if (subText != null && (heading == null || !subText.toString().equals(heading.toString()))) {
            builder.setSubText(subText);
        }
    }

    /**
     * The inline reply: offered regardless of the program's {@code a} key, which governs its
     * interest in the click, not the user's.
     */
    private static Notification.Action buildReplyAction(@NonNull Context context, @NonNull TerminalSession session,
                                                         int notificationId) {
        RemoteInput remoteInput = new RemoteInput.Builder(context.getString(R.string.notification_terminal_reply_hint))
            .build();

        Intent reply = new Intent(context, TermuxTerminalNotificationReplyReceiver.class)
            .setAction(TermuxConstants.ACTION_TERMINAL_NOTIFICATION_REPLIED)
            .putExtra(TermuxConstants.EXTRA_TERMINAL_SESSION_HANDLE, session.mHandle)
            .putExtra(TermuxConstants.EXTRA_TERMINAL_NOTIFICATION_NUMBER, notificationId);
        // MUST be mutable: the system writes the typed result into this very intent and rejects an
        // immutable one outright, which loses the whole notification rather than just the reply.
        PendingIntent replyIntent = PendingIntent.getBroadcast(context, requestCode(notificationId, 3), reply,
            PendingIntent.FLAG_UPDATE_CURRENT | mutableFlag());

        Notification.Action.Builder action = new Notification.Action.Builder(
                android.R.drawable.ic_menu_send,
                context.getString(R.string.notification_action_reply), replyIntent)
            .addRemoteInput(remoteInput);
        // API 24+. Below it the platform has no such suggestion and ignores the flag, so the reply
        // works without it — while the call itself is a NoSuchMethodError, and this runs on the
        // terminal's thread, i.e. a crash rather than a missing nicety.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            action.setAllowGeneratedReplies(true);
        }
        return action.build();
    }

    /**
     * The id for one protocol notification, keyed on the session and the program's {@code i=} so that
     * chunks share a card and a re-send replaces it. The text is never compared: a wrong match either
     * eats something meant to be read or fails to hide a duplicate.
     */
    private static synchronized int acquireId(@NonNull Context context, @NonNull NotificationManager manager,
                                              @NonNull String sessionHandle, @NonNull String protocolId) {
        String key = sessionHandle + ' ' + protocolId;
        Integer existing = LIVE_IDS.get(key);
        if (existing != null) {
            return existing;
        }

        String oldestKey = null;
        int oldestId = 0;
        int liveForSession = 0;
        String prefix = sessionHandle + ' ';
        for (Map.Entry<String, Integer> entry : LIVE_IDS.entrySet()) {
            if (!entry.getKey().startsWith(prefix)) {
                continue;
            }
            if (liveForSession == 0) {
                oldestKey = entry.getKey();
                oldestId = entry.getValue();
            }
            liveForSession++;
        }
        if (liveForSession >= MAX_LIVE_NOTIFICATIONS_PER_SESSION && oldestKey != null) {
            LIVE_IDS.remove(oldestKey);
            try {
                manager.cancel(oldestId);
            } catch (Exception e) {
                Logger.logStackTraceWithMessage(LOG_TAG,
                    "Failed to withdraw notification " + oldestId, e);
            }
            Logger.logDebug(LOG_TAG, "Withdrew notification " + oldestId + " (limit "
                + MAX_LIVE_NOTIFICATIONS_PER_SESSION + " per session)");
        }

        int id = TermuxNotificationUtils.getNextNotificationId(context);
        LIVE_IDS.put(key, id);
        return id;
    }

    /** The session's title, else the working directory's name, else nothing. */
    @Nullable
    private static CharSequence sessionSubText(@NonNull TerminalSession session) {
        String title = session.getTitle();
        if (title != null && !title.trim().isEmpty()) {
            return title;
        }
        String cwd = session.getCwd();
        if (cwd == null || cwd.trim().isEmpty()) {
            return null;
        }
        String path = cwd.endsWith("/") ? cwd.substring(0, cwd.length() - 1) : cwd;
        int lastSlash = path.lastIndexOf('/');
        if (lastSlash < 0 || lastSlash + 1 >= path.length()) {
            return null;
        }
        return path.substring(lastSlash + 1);
    }

    /** The {@code o} key is a disjunction: shown if any requested occasion holds. */
    private static boolean shouldShow(int occasions) {
        if ((occasions & TerminalNotification.OCCASION_ALWAYS) != 0) {
            return true;
        }
        if ((occasions & TerminalNotification.OCCASION_FOCUSED) != 0 && sWindowFocused) {
            return true;
        }
        if ((occasions & TerminalNotification.OCCASION_UNFOCUSED) != 0 && !sWindowFocused) {
            return true;
        }
        if ((occasions & TerminalNotification.OCCASION_INVISIBLE) != 0 && !sWindowFocused && !sWindowVisible) {
            return true;
        }
        return false;
    }

    /** Also how a reply that never got through ends: left alone, the progress indicator spins forever. */
    static synchronized void dismiss(@NonNull Context context, @NonNull String sessionHandle,
                                     @Nullable String protocolId) {
        if (protocolId == null) {
            return;
        }
        Integer id = LIVE_IDS.remove(sessionHandle + ' ' + protocolId);
        if (id == null) {
            return;
        }
        NotificationManager manager = NotificationUtils.getNotificationManager(context);
        if (manager == null) {
            return;
        }
        try {
            manager.cancel(id);
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to dismiss notification " + id, e);
        }
    }

    /** Cancel one notification by its number, for callers carrying that rather than a protocol id. */
    static synchronized void cancel(@NonNull Context context, int notificationId) {
        NotificationManager manager = NotificationUtils.getNotificationManager(context);
        if (manager == null) {
            return;
        }
        LIVE_IDS.values().removeIf(id -> id == notificationId);
        try {
            manager.cancel(notificationId);
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to cancel notification " + notificationId, e);
        }
    }

    /** Take down what a finished session left on screen: it cannot notify again. */
    public static synchronized void forgetSession(@NonNull Context context, @NonNull String sessionHandle) {
        String prefix = sessionHandle + ' ';
        List<Integer> ids = new ArrayList<>();
        Iterator<Map.Entry<String, Integer>> entries = LIVE_IDS.entrySet().iterator();
        while (entries.hasNext()) {
            Map.Entry<String, Integer> entry = entries.next();
            if (!entry.getKey().startsWith(prefix)) {
                continue;
            }
            ids.add(entry.getValue());
            entries.remove();
        }
        if (ids.isEmpty()) {
            return;
        }
        NotificationManager manager = NotificationUtils.getNotificationManager(context);
        if (manager == null) {
            return;
        }
        for (Integer id : ids) {
            try {
                manager.cancel(id);
            } catch (Exception e) {
                Logger.logStackTraceWithMessage(LOG_TAG,
                    "Failed to cancel notification " + id + " of finished session " + sessionHandle, e);
            }
        }
    }

    /**
     * A per-notification, per-purpose request code: {@link PendingIntent} ignores extras, so two
     * intents would otherwise collapse onto one entry and the older would win.
     */
    private static int requestCode(int notificationId, int purpose) {
        return REQUEST_CODE_BASE + (notificationId & 0xFF) * 3 + purpose;
    }

    private static int immutableFlag() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0;
    }

    /** For the reply's intent only, which the platform writes into; below API 31 all are mutable. */
    private static int mutableFlag() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? PendingIntent.FLAG_MUTABLE : 0;
    }

    /**
     * Whether the user has notifications switched on for this app.
     *
     * <p>{@link NotificationManager#areNotificationsEnabled()} only exists from API 24, and an
     * unguarded call is a {@link NoSuchMethodError} on API 21–23 raised on an emulator
     * HandlerThread, so it takes the whole app down rather than failing one notification.
     *
     * <p>Below 24 the platform exposes no query, so the answer is "post it": {@code notify()} on an
     * app whose notifications are off is a silent no-op there, not a crash.
     */
    private static boolean areNotificationsEnabled(@NonNull NotificationManager manager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            return true;
        }
        return manager.areNotificationsEnabled();
    }

    /**
     * Resolve a session handle against the live sessions, which {@link TermuxShellManager} owns and
     * a {@code BroadcastReceiver} can only reach statically; a null manager means none ever started.
     */
    @Nullable
    static TerminalSession findSession(@NonNull String sessionHandle) {
        final TermuxShellManager shellManager = TermuxShellManager.getShellManager();
        if (shellManager == null) {
            return null;
        }
        for (TermuxSession termuxSession : shellManager.mTermuxSessions) {
            final TerminalSession session = termuxSession.getTerminalSession();
            if (session != null && session.mHandle.equals(sessionHandle)) {
                return session;
            }
        }
        return null;
    }
}
