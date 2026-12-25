package com.termux.shared.shell;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.R;
import com.termux.shared.errors.Errno;
import com.termux.shared.file.FileUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.shell.command.environment.IShellEnvironment;
import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;

import java.lang.reflect.Field;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class ShellUtils {

    /** Get process id of {@link Process}. */
    public static int getPid(Process p) {
        try {
            Field f = p.getClass().getDeclaredField("pid");
            f.setAccessible(true);
            try {
                return f.getInt(p);
            } finally {
                f.setAccessible(false);
            }
        } catch (Exception e) {
            return -1;
        }
    }

    /** Setup shell command arguments for the execute. */
    @NonNull
    public static String[] setupShellCommandArguments(@NonNull String executable, @Nullable String[] arguments) {
        return setupShellCommandArguments(null, executable, arguments);
    }

    /** Setup shell command arguments with an optional interpreter prefix. */
    @NonNull
    public static String[] setupShellCommandArguments(@Nullable String interpreter, @NonNull String executable,
                                                      @Nullable String[] arguments) {
        List<String> result = new ArrayList<>();
        if (interpreter != null) {
            result.add(interpreter);
        }
        result.add(executable);
        if (arguments != null) {
            Collections.addAll(result, arguments);
        }
        return result.toArray(new String[0]);
    }

    /**
     * Resolve a working directory, falling back to the environment default and then to {@code /}.
     */
    @NonNull
    public static String resolveWorkingDirectory(@Nullable String workingDirectory,
                                                 @NonNull IShellEnvironment shellEnvironmentClient) {
        if (workingDirectory == null || workingDirectory.isEmpty()) {
            workingDirectory = shellEnvironmentClient.getDefaultWorkingDirectoryPath();
        }
        if (workingDirectory.isEmpty()) {
            return "/";
        }
        return workingDirectory;
    }

    /** Get basename for executable. */
    @Nullable
    public static String getExecutableBasename(@Nullable String executable) {
        return FileUtils.getFileBasename(executable);
    }

    /** Get transcript for {@link TerminalSession}. */
    public static String getTerminalSessionTranscriptText(TerminalSession terminalSession, boolean linesJoined, boolean trim) {
        if (terminalSession == null) {
            return null;
        }

        TerminalEmulator terminalEmulator = terminalSession.getEmulator();
        if (terminalEmulator == null) {
            return null;
        }

        TerminalBuffer terminalBuffer = terminalEmulator.getScreen();
        if (terminalBuffer == null) {
            return null;
        }

        String transcriptText;

        if (linesJoined)
        {
            transcriptText = terminalBuffer.getTranscriptTextWithFullLinesJoined();
        }
        else
        {
            transcriptText = terminalBuffer.getTranscriptTextWithoutJoinedLines();
        }

        if (transcriptText == null) {
            return null;
        }

        if (trim)
        {
            transcriptText = transcriptText.trim();
        }

        return transcriptText;
    }


    /**
     * Check whether an {@link ExecutionCommand} may still be marked as executed. Shared by
     * AppShell and TermuxSession; logs and returns {@code false} if it already failed.
     */
    public static boolean shouldMarkExecuted(@NonNull ExecutionCommand executionCommand,
                                             @NonNull String logTag,
                                             @NonNull String resultLabel) {
        if (executionCommand.isStateFailed()) {
            Logger.logDebug(logTag, "Ignoring setting " + getCommandLabelLogString(executionCommand, resultLabel)
                + " state to ExecutionState.EXECUTED and processing results since it has already failed");
            return false;
        }
        return true;
    }

    private static String getCommandLabelLogString(@NonNull ExecutionCommand executionCommand,
                                                   @NonNull String resultLabel) {
        return "\"" + executionCommand.getCommandIdAndLabelLogString() + "\" " + resultLabel;
    }

    /**
     * Shared kill preamble for AppShell and TermuxSession: skip if the command already finished,
     * otherwise mark it failed and process results when requested. Returns {@code true} when the
     * caller should still finish the underlying process.
     */
    public static boolean prepareKillIfExecuting(@NonNull Context context,
                                                 @NonNull ExecutionCommand executionCommand,
                                                 @NonNull String logTag,
                                                 @NonNull String resultLabel,
                                                 boolean processResult,
                                                 @Nullable Runnable beforeProcessResult,
                                                 @Nullable Runnable onProcessResult) {
        if (executionCommand.hasExecuted()) {
            Logger.logDebug(logTag, "Ignoring sending SIGKILL to " + getCommandLabelLogString(executionCommand, resultLabel)
                + " since it has already finished executing");
            return false;
        }

        Logger.logDebug(logTag, "Send SIGKILL to " +
            getCommandLabelLogString(executionCommand, resultLabel));
        if (executionCommand.setStateFailed(Errno.ERRNO_FAILED.getCode(),
            context.getString(R.string.error_sending_sigkill_to_process))) {
            if (processResult) {
                executionCommand.resultData.exitCode = 137; // SIGKILL
                if (beforeProcessResult != null) {
                    beforeProcessResult.run();
                }
                if (onProcessResult != null) {
                    onProcessResult.run();
                }
            }
        }
        return true;
    }

    /**
     * Finish processing a shell command result and invoke the runner's exit callback, or mark
     * the command successful when no callback owns completion. Shared by AppShell and
     * TermuxSession, whose result-handling paths differ only in callback type and label.
     */
    public static void processShellResult(@Nullable ExecutionCommand executionCommand,
                                          @NonNull String logTag, @NonNull String resultLabel,
                                          @Nullable Runnable onExited) {
        if (executionCommand == null) {
            return;
        }

        if (executionCommand.shouldNotProcessResults()) {
            Logger.logDebug(logTag, "Ignoring duplicate call to process \"" +
                executionCommand.getCommandIdAndLabelLogString() + "\" " + resultLabel + " result");
            return;
        }

        Logger.logDebug(logTag, "Processing \"" +
            executionCommand.getCommandIdAndLabelLogString() + "\" " + resultLabel + " result");

        if (onExited != null) {
            onExited.run();
        } else {
            // If a callback is not set and execution command didn't fail, then we set success state now
            // Otherwise, the callback host can set it himself when its done with the shell
            if (!executionCommand.isStateFailed()) {
                executionCommand.setState(ExecutionCommand.ExecutionState.SUCCESS);
            }
        }
    }

    private ShellUtils() {}

}
