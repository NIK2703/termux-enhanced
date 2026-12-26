package com.termux.terminal;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/** Callbacks from {@link TerminalSession} to its client (text/title changes, logs, etc.). */
public interface TerminalSessionClient {

    void onTextChanged(@NonNull TerminalSession changedSession);

    /**
     * Called once the terminal backend of {@code readySession} became active. Backend
     * initialization is lazy: it happens on the first size pass from a host.
     */
    default void onTerminalReady(@NonNull TerminalSession readySession) {}

    /**
     * A new frame is ready. The default keeps legacy clients working by routing through
     * {@link #onTextChanged(TerminalSession)}.
     */
    default void onFrameAvailable(@NonNull TerminalSession changedSession) {
        onTextChanged(changedSession);
    }

    void onTitleChanged(@NonNull TerminalSession changedSession);

    void onSessionFinished(@NonNull TerminalSession finishedSession);

    void onCopyTextToClipboard(@NonNull TerminalSession session, String text);

    void onPasteTextFromClipboard(@Nullable TerminalSession session);

    void onBell(@NonNull TerminalSession session);

    /** Unlike most callbacks here this posts a notification, so it must not be fanned out to
     * several delegates — see {@code TermuxTerminalSessionClientMux}. */
    void onNotification(@NonNull TerminalSession session, @NonNull TerminalNotification notification);

    /** Desktop notification requested by a program through a protocol the backend understands. */
    default void onTerminalProtocolNotification(@NonNull TerminalSession session,
                                                @Nullable String title,
                                                @Nullable String body) {}

    /** OSC 9;4 progress state changed. */
    default void onTerminalProgressChanged(@NonNull TerminalSession session) {}

    /** OSC 7501 program status records changed. */
    default void onTerminalProgramStatusChanged(@NonNull TerminalSession session) {}

    /** OSC 7 reported working directory changed. */
    default void onTerminalCwdChanged(@NonNull TerminalSession session) {}

    /**
     * OSC 133;D reported that a command finished. {@code exitCode} is
     * {@link GhosttyNative#NO_COMMAND_EXIT_CODE} when the shell omitted it.
     * {@code generation} changes with every report and restarts with the terminal state, so
     * compare it for equality to discard stale posts instead of assuming it only increases.
     * {@code commandLine} and {@code error} are null when the shell did not report them.
     */
    default void onTerminalCommandFinished(@NonNull TerminalSession session, int exitCode,
                                           long generation, @Nullable String commandLine,
                                           @Nullable String error) {}

    /**
     * OSC 133;C reported that a command started. {@code generation} changes with every
     * start and restarts with the terminal state, so compare it for equality to discard
     * stale posts. {@code startedAtMillis} is the wall-clock start time.
     */
    default void onTerminalCommandStarted(@NonNull TerminalSession session, long generation,
                                          long startedAtMillis) {}

    /** OSC 133 command state was cleared by a terminal reset. */
    default void onTerminalCommandStatusReset(@NonNull TerminalSession session) {}

    /**
     * The command status shown by tab/overview chrome changed without an OSC 133 transition.
     * Today this is raised when the alternate screen is entered or left, because a foreground
     * full-screen application suppresses the running-command spinner.
     */
    default void onTerminalCommandStatusDisplayChanged(@NonNull TerminalSession session) {}

    /**
     * The OSC 133 scrollbar prompt marks shown by the terminal view changed without a new
     * publication. Raised when a tab prefix rule starts or stops hiding the marks; the stored
     * snapshot is unchanged.
     */
    default void onTerminalPromptMarksDisplayChanged(@NonNull TerminalSession session) {}

    void onColorsChanged(@NonNull TerminalSession session);

    void onTerminalCursorStateChange(boolean state);

    void setTerminalShellPid(@NonNull TerminalSession session, int pid);

    Integer getTerminalCursorStyle();

    /**
     * Optional cursor blink preference override. A null result leaves the terminal's current
     * native blink default unchanged, matching {@link #getTerminalCursorStyle()}.
     */
    @Nullable
    default Boolean getTerminalCursorBlinkEnabled() {
        return null;
    }

    void logError(String tag, String message);

    void logWarn(String tag, String message);

    default void logInfo(String tag, String message) {
        logWarn(tag, message);
    }

    default void logDebug(String tag, String message) {
        logWarn(tag, message);
    }

    default void logVerbose(String tag, String message) {
        logWarn(tag, message);
    }

    void logStackTraceWithMessage(String tag, String message, Exception e);

    default void logStackTrace(String tag, Exception e) {
        logStackTraceWithMessage(tag, null, e);
    }

}
