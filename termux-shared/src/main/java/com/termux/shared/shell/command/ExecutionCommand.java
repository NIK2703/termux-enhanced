package com.termux.shared.shell.command;

import com.termux.shared.CommonValues;

import android.content.Intent;
import android.net.Uri;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.data.IntentUtils;
import com.termux.shared.shell.command.result.ResultConfig;
import com.termux.shared.shell.command.result.ResultData;
import com.termux.shared.errors.Error;
import com.termux.shared.logger.Logger;
import com.termux.shared.markdown.MarkdownUtils;
import com.termux.shared.data.DataUtils;
import com.termux.shared.shell.command.runner.app.AppShell;
import com.termux.terminal.TerminalSession;

import java.util.Collections;
import java.util.List;

public class ExecutionCommand {

    /*
    The {@link ExecutionState#SUCCESS} and {@link ExecutionState#FAILED} is defined based on
    successful execution of command without any internal errors or exceptions being raised.
    The shell command {@link #exitCode} being non-zero **does not** mean that execution command failed.
    Only the {@link #errCode} being non-zero means that execution command failed from the Termux app
    perspective.
    */

    public enum ExecutionState {

        PRE_EXECUTION("Pre-Execution", 0),
        EXECUTING("Executing", 1),
        EXECUTED("Executed", 2),
        SUCCESS("Success", 3),
        FAILED("Failed", 4);

        private final String name;
        private final int value;

        ExecutionState(final String name, final int value) {
            this.name = name;
            this.value = value;
        }

        public String getName() {
            return name;
        }

        public int getValue() {
            return value;
        }

    }

    public enum Runner {

        /** Run command in {@link TerminalSession}. */
        TERMINAL_SESSION("terminal-session"),

        /** Run command in {@link AppShell}. */
        APP_SHELL("app-shell");

        private final String name;

        Runner(final String name) {
            this.name = name;
        }

        public String getName() {
            return name;
        }

        public boolean equalsRunner(String runner) {
            return runner != null && runner.equals(this.name);
        }

        /** Get {@link Runner} for {@code name} if found, otherwise {@code null}. */
        @Nullable
        public static Runner runnerOf(String name) {
            for (Runner v : Runner.values()) {
                if (v.name.equals(name)) {
                    return v;
                }
            }
            return null;
        }

    }

    public enum ShellCreateMode {

        /** Always create {@link TerminalSession}. */
        ALWAYS("always"),

        /** Create shell only if no shell with {@link #shellName} found. */
        NO_SHELL_WITH_NAME("no-shell-with-name");

        private final String mode;

        ShellCreateMode(final String mode) {
            this.mode = mode;
        }

        public String getMode() {
            return mode;
        }

        public boolean equalsMode(String sessionCreateMode) {
            return sessionCreateMode != null && sessionCreateMode.equals(this.mode);
        }

    }

    /** The optional unique id; {@code -1} when not managed by a shell manager. */
    public Integer id;

    /** The process id of the command, {@code -1} if not started. */
    public int mPid = -1;

    private ExecutionState currentState = ExecutionState.PRE_EXECUTION;
    private ExecutionState previousState = ExecutionState.PRE_EXECUTION;

    public String executable;
    public Uri executableUri;
    public String[] arguments;
    public String stdin;
    public String workingDirectory;

    public Integer terminalTranscriptRows;

    public String runner;

    /** If the {@link ExecutionCommand} is meant to start a failsafe terminal session. */
    public boolean isFailsafe;

    /**
     * Custom log level for background {@link AppShell} commands. By default,
     * {@code com.termux.shared.shell.StreamGobbler} only logs stdout/stderr at
     * {@link Logger#LOG_LEVEL_VERBOSE} and {@link AppShell} only logs stdin at
     * {@link Logger#LOG_LEVEL_DEBUG}.
     */
    public Integer backgroundCustomLogLevel;

    /** The session action of {@link Runner#TERMINAL_SESSION} commands. */
    public String sessionAction;

    public String shellName;

    public String shellCreateMode;

    public boolean setShellCommandShellEnvironment;

    public String commandLabel;

    /** The markdown text for the command description for the {@link ExecutionCommand}. */
    public String commandDescription;

    /** Markdown help for the command; shown to the user if an internal error is raised. */
    public String commandHelp;

    /** Markdown help for the plugin API that started the command; shown on internal errors. */
    public String pluginAPIHelp;

    /** The {@link Intent} received which started the command. */
    public Intent commandIntent;

    /** True if started because of an external plugin request (intent) or from within Termux. */
    public boolean isPluginExecutionCommand;

    /** How to handle the result of the command (pending intent, files, formats). */
    public final ResultConfig resultConfig = new ResultConfig();

    /** The result of the command (stdout, stderr, exit code, errors). */
    public final ResultData resultData = new ResultData();

    /** Defines if processing results already called for this {@link ExecutionCommand}. */
    public boolean processingResultsAlreadyCalled;

    private static final String LOG_TAG = "ExecutionCommand";

    public ExecutionCommand() {
    }

    public ExecutionCommand(Integer id) {
        this.id = id;
    }

    public ExecutionCommand(Integer id, String executable, String[] arguments, String stdin, String workingDirectory, String runner, boolean isFailsafe) {
        this.id = id;
        this.executable = executable;
        this.arguments = arguments;
        this.stdin = stdin;
        this.workingDirectory = workingDirectory;
        this.runner = runner;
        this.isFailsafe = isFailsafe;
    }

    public boolean isPluginExecutionCommandWithPendingResult() {
        return isPluginExecutionCommand && resultConfig.isCommandWithPendingResult();
    }

    public synchronized boolean setState(ExecutionState newState) {
        // The state transition cannot go back or change if already at {@link ExecutionState#SUCCESS}
        if (newState.getValue() < currentState.getValue() || currentState == ExecutionState.SUCCESS) {
            Logger.logError(LOG_TAG, "Invalid "+ getCommandIdAndLabelLogString() + " state transition from \"" + currentState.getName() + "\" to " +  "\"" + newState.getName() + "\"");
            return false;
        }

        // The {@link ExecutionState#FAILED} can be set again, like to add more errors, but we don't update
        // {@link #previousState} with the {@link #currentState} value if its at {@link ExecutionState#FAILED} to
        // preserve the last valid state
        if (currentState != ExecutionState.FAILED)
        {
            previousState = currentState;
        }

        currentState = newState;
        return  true;
    }

    public synchronized boolean hasExecuted() {
        return currentState.getValue() >= ExecutionState.EXECUTED.getValue();
    }

    public synchronized boolean isExecuting() {
        return currentState == ExecutionState.EXECUTING;
    }

    public synchronized boolean isSuccessful() {
        return currentState == ExecutionState.SUCCESS;
    }

    public synchronized boolean setStateFailed(@NonNull Error error) {
        return setStateFailed(error.getType(), error.getCode(), error.getMessage(), null);
    }

    public synchronized boolean setStateFailed(int code, String message) {
        return setStateFailed(null, code, message, null);
    }

    public synchronized boolean setStateFailed(int code, String message, Throwable throwable) {
        return setStateFailed(null, code, message, Collections.singletonList(throwable));
    }

    public synchronized boolean setStateFailed(String type, int code, String message, List<Throwable> throwablesList) {
        if (!this.resultData.setStateFailed(type, code, message, throwablesList)) {
            Logger.logWarn(LOG_TAG, "setStateFailed for "  + getCommandIdAndLabelLogString() + " resultData encountered an error.");
        }

        return setState(ExecutionState.FAILED);
    }

    public synchronized boolean shouldNotProcessResults() {
        if (processingResultsAlreadyCalled) {
            return true;
        } else {
            processingResultsAlreadyCalled = true;
            return false;
        }
    }

    public synchronized boolean isStateFailed() {
        if (currentState != ExecutionState.FAILED)
        {
            return false;
        }

        if (!resultData.isStateFailed()) {
            Logger.logWarn(LOG_TAG, "The "  + getCommandIdAndLabelLogString() + " has an invalid errCode value set in errors list while having ExecutionState.FAILED state.\n" + resultData.errorsList);
            return false;
        } else {
            return true;
        }
    }

    @NonNull
    @Override
    public String toString() {
        if (!hasExecuted())
        {
            return getExecutionInputLogString(this, true, true);
        }
        else {
            return getExecutionOutputLogString(this, true, true, true);
        }
    }

    @Nullable
    private static StringBuilder createExecutionLogStringBuilder(final ExecutionCommand executionCommand) {
        if (executionCommand == null) {
            return null;
        }
        final StringBuilder logString = new StringBuilder();
        logString.append(executionCommand.getCommandIdAndLabelLogString()).append(":");
        return logString;
    }

    /**
     * Get a log friendly {@link String} for {@link ExecutionCommand} execution input parameters.
     *
     * @param executionCommand The {@link ExecutionCommand} to convert.
     * @param ignoreNull Set to {@code true} if non-critical {@code null} values are to be ignored.
     * @param logStdin Set to {@code true} if {@link #stdin} should be logged.
     * @return Returns the log friendly {@link String}.
     */
    public static String getExecutionInputLogString(final ExecutionCommand executionCommand, boolean ignoreNull, boolean logStdin) {
        final StringBuilder logString = createExecutionLogStringBuilder(executionCommand);
        if (logString == null) {
            return CommonValues.NULL_STRING;
        }

        if (executionCommand.mPid != -1)
        {
            logString.append("\n").append(executionCommand.getPidLogString());
        }

        if (executionCommand.previousState != ExecutionState.PRE_EXECUTION)
        {
            logString.append("\n").append(executionCommand.getPreviousStateLogString());
        }
        logString.append("\n").append(executionCommand.getCurrentStateLogString());

        logString.append("\n").append(executionCommand.getExecutableLogString());
        logString.append("\n").append(executionCommand.getArgumentsLogString());
        logString.append("\n").append(executionCommand.getWorkingDirectoryLogString());
        logString.append("\n").append(executionCommand.getRunnerLogString());
        logString.append("\n").append(executionCommand.getIsFailsafeLogString());

        appendAppShellInput(logString, executionCommand, ignoreNull, logStdin);
        appendInputState(logString, executionCommand, ignoreNull);

        return logString.toString();
    }

    private static void appendAppShellInput(StringBuilder logString,
                                            ExecutionCommand executionCommand,
                                            boolean ignoreNull, boolean logStdin) {
        if (!Runner.APP_SHELL.equalsRunner(executionCommand.runner)) {
            return;
        }
        if (logStdin && (!ignoreNull || !DataUtils.isNullOrEmpty(executionCommand.stdin))) {
            logString.append("\n").append(executionCommand.getStdinLogString());
        }
        appendLogEntry(logString, ignoreNull, executionCommand.backgroundCustomLogLevel != null,
            executionCommand.getBackgroundCustomLogLevelLogString());
    }

    private static void appendInputState(StringBuilder logString,
                                         ExecutionCommand executionCommand,
                                         boolean ignoreNull) {
        appendLogEntry(logString, ignoreNull, executionCommand.sessionAction != null,
            executionCommand.getSessionActionLogString());
        if (!ignoreNull || executionCommand.shellName != null) {
            logString.append("\n").append(executionCommand.getShellNameLogString());
        }
        if (!ignoreNull || executionCommand.shellCreateMode != null) {
            logString.append("\n").append(executionCommand.getShellCreateModeLogString());
        }
        logString.append("\n").append(executionCommand.getSetRunnerShellEnvironmentLogString());
        if (!ignoreNull || executionCommand.commandIntent != null) {
            logString.append("\n").append(executionCommand.getCommandIntentLogString());
        }
        logString.append("\n").append(executionCommand.getIsPluginExecutionCommandLogString());
        if (executionCommand.isPluginExecutionCommand) {
            logString.append("\n").append(ResultConfig.getResultConfigLogString(executionCommand.resultConfig, ignoreNull));
        }
    }

    /**
     * Get a log friendly {@link String} for {@link ExecutionCommand} execution output parameters.
     *
     * @param executionCommand The {@link ExecutionCommand} to convert.
     * @param ignoreNull Set to {@code true} if non-critical {@code null} values are to be ignored.
     * @param logResultData Set to {@code true} if {@link #resultData} should be logged.
     * @param logStdoutAndStderr Set to {@code true} if {@link ResultData#stdout} and {@link ResultData#stderr} should be logged.
     * @return Returns the log friendly {@link String}.
     */
    public static String getExecutionOutputLogString(final ExecutionCommand executionCommand, boolean ignoreNull, boolean logResultData, boolean logStdoutAndStderr) {
        final StringBuilder logString = createExecutionLogStringBuilder(executionCommand);
        if (logString == null) {
            return CommonValues.NULL_STRING;
        }

        logString.append("\n").append(executionCommand.getPreviousStateLogString());
        logString.append("\n").append(executionCommand.getCurrentStateLogString());

        if (logResultData)
        {
            logString.append("\n").append(ResultData.getResultDataLogString(executionCommand.resultData, logStdoutAndStderr));
        }

        return logString.toString();
    }

    /**
     * Get a markdown {@link String} for {@link ExecutionCommand}.
     *
     * @param executionCommand The {@link ExecutionCommand} to convert.
     * @return Returns the markdown {@link String}.
     */
    public static String getExecutionCommandMarkdownString(final ExecutionCommand executionCommand) {
        if (executionCommand == null) {
            return CommonValues.NULL_STRING;
        }

        if (executionCommand.commandLabel == null) {
            executionCommand.commandLabel = "Execution Command";
        }

        StringBuilder markdownString = new StringBuilder();

        markdownString.append(MarkdownUtils.HEADING_PREFIX).append(executionCommand.commandLabel).append("\n");

        if (executionCommand.mPid != -1)
        {
            MarkdownUtils.appendSingleLineMarkdownStringEntry(markdownString, "Pid", executionCommand.mPid, CommonValues.EMPTY_VALUE_PLACEHOLDER);
        }

        MarkdownUtils.appendSingleLineMarkdownStringEntry(markdownString, "Previous State", executionCommand.previousState.getName(), CommonValues.EMPTY_VALUE_PLACEHOLDER);
        MarkdownUtils.appendSingleLineMarkdownStringEntry(markdownString, "Current State", executionCommand.currentState.getName(), CommonValues.EMPTY_VALUE_PLACEHOLDER);

        MarkdownUtils.appendSingleLineMarkdownStringEntry(markdownString, "Executable", executionCommand.executable, CommonValues.EMPTY_VALUE_PLACEHOLDER);
        markdownString.append("\n").append(getArgumentsMarkdownString("Arguments", executionCommand.arguments));
        MarkdownUtils.appendSingleLineMarkdownStringEntry(markdownString, "Working Directory", executionCommand.workingDirectory, CommonValues.EMPTY_VALUE_PLACEHOLDER);
        MarkdownUtils.appendSingleLineMarkdownStringEntry(markdownString, "Runner", executionCommand.runner, CommonValues.EMPTY_VALUE_PLACEHOLDER);
        MarkdownUtils.appendSingleLineMarkdownStringEntry(markdownString, "isFailsafe", executionCommand.isFailsafe, CommonValues.EMPTY_VALUE_PLACEHOLDER);

        appendAppShellMarkdown(markdownString, executionCommand);

        MarkdownUtils.appendSingleLineMarkdownStringEntry(markdownString, "Session Action", executionCommand.sessionAction, CommonValues.EMPTY_VALUE_PLACEHOLDER);

        MarkdownUtils.appendSingleLineMarkdownStringEntry(markdownString, "Shell Name", executionCommand.shellName, CommonValues.EMPTY_VALUE_PLACEHOLDER);
        MarkdownUtils.appendSingleLineMarkdownStringEntry(markdownString, "Shell Create Mode", executionCommand.shellCreateMode, CommonValues.EMPTY_VALUE_PLACEHOLDER);
        MarkdownUtils.appendSingleLineMarkdownStringEntry(markdownString, "Set Shell Command Shell Environment", executionCommand.setShellCommandShellEnvironment, CommonValues.EMPTY_VALUE_PLACEHOLDER);

        MarkdownUtils.appendSingleLineMarkdownStringEntry(markdownString, "isPluginExecutionCommand", executionCommand.isPluginExecutionCommand, CommonValues.EMPTY_VALUE_PLACEHOLDER);

        markdownString.append(MarkdownUtils.SECTION_SEPARATOR).append(ResultConfig.getResultConfigMarkdownString(executionCommand.resultConfig));

        markdownString.append(MarkdownUtils.SECTION_SEPARATOR).append(ResultData.getResultDataMarkdownString(executionCommand.resultData));

        appendCommandDocs(markdownString, executionCommand);
        appendPluginApiHelp(markdownString, executionCommand);

        return markdownString.toString();
    }

    private static void appendAppShellMarkdown(StringBuilder markdownString,
                                               ExecutionCommand executionCommand) {
        if (!Runner.APP_SHELL.equalsRunner(executionCommand.runner)) {
            return;
        }
        if (!DataUtils.isNullOrEmpty(executionCommand.stdin)) {
            markdownString.append("\n").append(MarkdownUtils.getMultiLineMarkdownStringEntry("Stdin", executionCommand.stdin, CommonValues.EMPTY_VALUE_PLACEHOLDER));
        }
        if (executionCommand.backgroundCustomLogLevel != null) {
            MarkdownUtils.appendSingleLineMarkdownStringEntry(markdownString, "Background Custom Log Level", executionCommand.backgroundCustomLogLevel, CommonValues.EMPTY_VALUE_PLACEHOLDER);
        }
    }

    private static void appendCommandDocs(StringBuilder markdownString,
                                          ExecutionCommand executionCommand) {
        if (executionCommand.commandDescription == null && executionCommand.commandHelp == null) {
            return;
        }
        if (executionCommand.commandDescription != null) {
            markdownString.append("\n\n### Command Description\n\n").append(executionCommand.commandDescription).append("\n");
        }
        if (executionCommand.commandHelp != null) {
            markdownString.append("\n\n### Command Help\n\n").append(executionCommand.commandHelp).append("\n");
        }
        markdownString.append("\n##\n");
    }

    private static void appendPluginApiHelp(StringBuilder markdownString,
                                            ExecutionCommand executionCommand) {
        if (executionCommand.pluginAPIHelp == null) {
            return;
        }
        markdownString.append("\n\n### Plugin API Help\n\n").append(executionCommand.pluginAPIHelp);
        markdownString.append("\n##\n");
    }

    public String getIdLogString() {
        if (id != null)
        {
            return "(" + id + ") ";
        }
        else
        {
            return "";
        }
    }

    public String getPidLogString() {
        return "Pid: `" + mPid + "`";
    }

    public String getCurrentStateLogString() {
        return "Current State: `" + currentState.getName() + "`";
    }

    public String getPreviousStateLogString() {
        return "Previous State: `" + previousState.getName() + "`";
    }

    public String getCommandLabelLogString() {
        if (commandLabel != null && !commandLabel.isEmpty())
        {
            return commandLabel;
        }
        else
        {
            return "Execution Command";
        }
    }

    public String getCommandIdAndLabelLogString() {
        return getIdLogString() + getCommandLabelLogString();
    }

    public String getExecutableLogString() {
        return "Executable: `" + executable + "`";
    }

    public String getWorkingDirectoryLogString() {
        return "Working Directory: `" + workingDirectory + "`";
    }

    public String getRunnerLogString() {
        return Logger.getSingleLineLogStringEntry("Runner", runner, CommonValues.EMPTY_VALUE_PLACEHOLDER);
    }

    public String getIsFailsafeLogString() {
        return "isFailsafe: `" + isFailsafe + "`";
    }

    public String getStdinLogString() {
        if (DataUtils.isNullOrEmpty(stdin))
        {
            return "Stdin: -";
        }
        else
        {
            return Logger.getMultiLineLogStringEntry("Stdin", stdin, CommonValues.EMPTY_VALUE_PLACEHOLDER);
        }
    }

    public String getBackgroundCustomLogLevelLogString() {
        return "Background Custom Log Level: `" + backgroundCustomLogLevel + "`";
    }

    public String getSessionActionLogString() {
        return Logger.getSingleLineLogStringEntry("Session Action", sessionAction, CommonValues.EMPTY_VALUE_PLACEHOLDER);
    }

    public String getShellNameLogString() {
        return Logger.getSingleLineLogStringEntry("Shell Name", shellName, CommonValues.EMPTY_VALUE_PLACEHOLDER);
    }

    public String getShellCreateModeLogString() {
        return Logger.getSingleLineLogStringEntry("Shell Create Mode", shellCreateMode, CommonValues.EMPTY_VALUE_PLACEHOLDER);
    }

    public String getSetRunnerShellEnvironmentLogString() {
        return "Set Shell Command Shell Environment: `" + setShellCommandShellEnvironment + "`";
    }

    public String getCommandDescriptionLogString() {
        return Logger.getSingleLineLogStringEntry("Command Description", commandDescription, CommonValues.EMPTY_VALUE_PLACEHOLDER);
    }

    public String getCommandHelpLogString() {
        return Logger.getSingleLineLogStringEntry("Command Help", commandHelp, CommonValues.EMPTY_VALUE_PLACEHOLDER);
    }

    public String getPluginAPIHelpLogString() {
        return Logger.getSingleLineLogStringEntry("Plugin API Help", pluginAPIHelp, CommonValues.EMPTY_VALUE_PLACEHOLDER);
    }

    public String getCommandIntentLogString() {
        if (commandIntent == null)
        {
            return "Command Intent: -";
        }
        else
        {
            return Logger.getMultiLineLogStringEntry("Command Intent", IntentUtils.getIntentString(commandIntent), CommonValues.EMPTY_VALUE_PLACEHOLDER);
        }
    }

    public String getIsPluginExecutionCommandLogString() {
        return "isPluginExecutionCommand: `" + isPluginExecutionCommand + "`";
    }

    public String getArgumentsLogString() {
        return getArgumentsLogString("Arguments", arguments);
    }

    /**
     * Get a log friendly {@link String} for a {@code String[]} arguments array.
     * If argumentsArray are null or of size 0, then `Arguments: -` is returned. Otherwise
     * following format is returned:
     *
     * Arguments:
     * ```
     * Arg 1: `value`
     * Arg 2: 'value`
     * ```
     *
     * @param argumentsArray The {@link String[]} argumentsArray to convert.
     * @return Returns the log friendly {@link String}.
     */
    public static String getArgumentsLogString(String label, final String[] argumentsArray) {
        StringBuilder argumentsString = new StringBuilder(label + ":");

        if (argumentsArray != null && argumentsArray.length != 0) {
            argumentsString.append("\n```\n");
            for (int i = 0; i != argumentsArray.length; i++) {
                argumentsString.append(Logger.getSingleLineLogStringEntry("Arg " + (i + 1),
                    DataUtils.getTruncatedCommandOutput(argumentsArray[i], Logger.LOGGER_ENTRY_MAX_SAFE_PAYLOAD / 5, true, false, true),
                    "-")).append("\n");
            }
            argumentsString.append("```");
        } else{
            argumentsString.append(" -");
        }

        return argumentsString.toString();
    }

    /**
     * Get a markdown {@link String} for {@link String[]} argumentsArray.
     * If argumentsArray are null or of size 0, then `**Arguments:** -` is returned. Otherwise
     * following format is returned:
     *
     * **Arguments:**
     *
     * **Arg 1:**
     * ```
     * value
     * ```
     * **Arg 2:**
     * ```
     * value
     *```
     *
     * @param argumentsArray The {@link String[]} argumentsArray to convert.
     * @return Returns the markdown {@link String}.
     */
    public static String getArgumentsMarkdownString(String label, final String[] argumentsArray) {
        StringBuilder argumentsString = new StringBuilder("**" + label + ":**");

        if (argumentsArray != null && argumentsArray.length != 0) {
            argumentsString.append("\n");
            for (int i = 0; i != argumentsArray.length; i++) {
                argumentsString.append(MarkdownUtils.getMultiLineMarkdownStringEntry("Arg " + (i + 1), argumentsArray[i], CommonValues.EMPTY_VALUE_PLACEHOLDER)).append("\n");
            }
        } else{
            argumentsString.append(" -  ");
        }

        return argumentsString.toString();
    }

    private static void appendLogEntry(StringBuilder logString, boolean ignoreNull, boolean valueNotNull, String logEntry) {
        if (!ignoreNull || valueNotNull)
        {
            logString.append("\n").append(logEntry);
        }
    }

}
