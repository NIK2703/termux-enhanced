package com.termux.shared.shell.command.result;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

import com.termux.shared.R;
import com.termux.shared.data.DataUtils;
import com.termux.shared.markdown.MarkdownUtils;
import com.termux.shared.errors.Error;
import com.termux.shared.file.FileUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.errors.FunctionErrno;
import com.termux.shared.android.AndroidUtils;
import com.termux.shared.shell.command.ShellCommandConstants.RESULT_SENDER;

public class ResultSender {

    private static final String LOG_TAG = "ResultSender";

    /**
     * Send result stored in {@link ResultConfig} to command caller via
     * {@link ResultConfig#resultPendingIntent} and/or by writing it to files in
     * {@link ResultConfig#resultDirectoryPath}. If both are not {@code null}, then result will be
     * sent via both.
     *
     * @param resultConfig how to send the result.
     * @param resultData the result data.
     * @param logStdoutAndStderr whether {@link ResultData#stdout} and {@link ResultData#stderr} should be logged.
     * @return the {@link Error} if failed to send the result, otherwise {@code null}.
     */
    public static Error sendCommandResultData(Context context, String logTag, String label, ResultConfig resultConfig, ResultData resultData, boolean logStdoutAndStderr) {
        if (context == null || resultConfig == null || resultData == null)
        {
            return FunctionErrno.ERRNO_NULL_OR_EMPTY_PARAMETERS.getError("context, resultConfig or resultData", "sendCommandResultData");
        }

        Error error;

        if (resultConfig.resultPendingIntent != null) {
            error = sendCommandResultDataWithPendingIntent(context, logTag, label, resultConfig, resultData, logStdoutAndStderr);
            if (error != null || resultConfig.resultDirectoryPath == null)
            {
                return error;
            }
        }

        if (resultConfig.resultDirectoryPath != null) {
            return sendCommandResultDataToDirectory(context, logTag, label, resultConfig, resultData, logStdoutAndStderr);
        } else {
            return FunctionErrno.ERRNO_UNSET_PARAMETERS.getError("resultConfig.resultPendingIntent or resultConfig.resultDirectoryPath", "sendCommandResultData");
        }
    }

    private static boolean hasRequiredParameters(Context context, ResultConfig resultConfig,
                                                 ResultData resultData) {
        return context != null && resultConfig != null && resultData != null
                && resultConfig.resultPendingIntent != null && resultConfig.resultBundleKey != null;
    }

    /**
     * Send result stored in {@link ResultConfig} to command caller via {@link ResultConfig#resultPendingIntent}.
     *
     * @param resultConfig how to send the result.
     * @param resultData the result data.
     * @param logStdoutAndStderr whether {@link ResultData#stdout} and {@link ResultData#stderr} should be logged.
     * @return the {@link Error} if failed to send the result, otherwise {@code null}.
     */
    public static Error sendCommandResultDataWithPendingIntent(Context context, String logTag, String label, ResultConfig resultConfig, ResultData resultData, boolean logStdoutAndStderr) {
        if (!hasRequiredParameters(context, resultConfig, resultData))
        {
            return FunctionErrno.ERRNO_NULL_OR_EMPTY_PARAMETER.getError("context, resultConfig, resultData, resultConfig.resultPendingIntent or resultConfig.resultBundleKey", "sendCommandResultDataWithPendingIntent");
        }

        logTag = DataUtils.getDefaultIfNull(logTag, LOG_TAG);

        Logger.logDebugExtended(logTag, "Sending result for command \"" + label + "\":\n" + resultConfig.toString() + "\n" + ResultData.getResultDataLogString(resultData, logStdoutAndStderr));

        String resultDataStdout = resultData.stdout.toString();
        String resultDataStderr = resultData.stderr.toString();

        String truncatedStdout = null;
        String truncatedStderr = null;

        String stdoutOriginalLength = String.valueOf(resultDataStdout.length());
        String stderrOriginalLength = String.valueOf(resultDataStderr.length());

        // Truncate stdout and stderr to max TRANSACTION_SIZE_LIMIT_IN_BYTES
        if (resultDataStderr.isEmpty()) {
            truncatedStdout = DataUtils.getTruncatedCommandOutput(resultDataStdout, DataUtils.TRANSACTION_SIZE_LIMIT_IN_BYTES, false, false, false);
        } else if (resultDataStdout.isEmpty()) {
            truncatedStderr = DataUtils.getTruncatedCommandOutput(resultDataStderr, DataUtils.TRANSACTION_SIZE_LIMIT_IN_BYTES, false, false, false);
        } else {
            truncatedStdout = DataUtils.getTruncatedCommandOutput(resultDataStdout, DataUtils.TRANSACTION_SIZE_LIMIT_IN_BYTES / 2, false, false, false);
            truncatedStderr = DataUtils.getTruncatedCommandOutput(resultDataStderr, DataUtils.TRANSACTION_SIZE_LIMIT_IN_BYTES / 2, false, false, false);
        }

        resultDataStdout = applyTruncationIfShorter(logTag, label, "stdout", resultDataStdout, truncatedStdout);
        resultDataStderr = applyTruncationIfShorter(logTag, label, "stderr", resultDataStderr, truncatedStderr);

        String resultDataErrmsg = null;
        if (resultData.isStateFailed()) {
            resultDataErrmsg = ResultData.getErrorsListLogString(resultData);
            if (resultDataErrmsg.isEmpty()) {
                resultDataErrmsg = null;
            }
        }

        // Truncate error to max TRANSACTION_SIZE_LIMIT_IN_BYTES / 4
        // trim from end to preserve start of stacktraces
        String truncatedErrmsg = DataUtils.getTruncatedCommandOutput(resultDataErrmsg, DataUtils.TRANSACTION_SIZE_LIMIT_IN_BYTES / 4, true, false, false);
        resultDataErrmsg = applyTruncationIfShorter(logTag, label, "error", resultDataErrmsg, truncatedErrmsg);

        final Bundle resultBundle = new Bundle();
        resultBundle.putString(resultConfig.resultStdoutKey, resultDataStdout);
        resultBundle.putString(resultConfig.resultStdoutOriginalLengthKey, stdoutOriginalLength);
        resultBundle.putString(resultConfig.resultStderrKey, resultDataStderr);
        resultBundle.putString(resultConfig.resultStderrOriginalLengthKey, stderrOriginalLength);
        if (resultData.exitCode != null)
        {
            resultBundle.putInt(resultConfig.resultExitCodeKey, resultData.exitCode);
        }
        resultBundle.putInt(resultConfig.resultErrCodeKey, resultData.getErrCode());
        resultBundle.putString(resultConfig.resultErrmsgKey, resultDataErrmsg);

        Intent resultIntent = new Intent();
        resultIntent.putExtra(resultConfig.resultBundleKey, resultBundle);

        try {
            resultConfig.resultPendingIntent.send(context, Activity.RESULT_OK, resultIntent);
        } catch (PendingIntent.CanceledException e) {
            // The caller doesn't want the result? That's fine, just ignore
            Logger.logDebug(logTag, "The command \"" + label + "\" creator " + resultConfig.resultPendingIntent.getCreatorPackage() + " does not want the results anymore");
        }

        return null;

    }

    /**
     * Send result stored in {@link ResultConfig} to command caller by writing it to files in
     * {@link ResultConfig#resultDirectoryPath}.
     *
     * @param resultConfig how to send the result.
     * @param resultData the result data.
     * @param logStdoutAndStderr whether {@link ResultData#stdout} and {@link ResultData#stderr} should be logged.
     * @return the {@link Error} if failed to send the result, otherwise {@code null}.
     */
    public static Error sendCommandResultDataToDirectory(Context context, String logTag, String label, ResultConfig resultConfig, ResultData resultData, boolean logStdoutAndStderr) {
        if (context == null || resultConfig == null || resultData == null || DataUtils.isNullOrEmpty(resultConfig.resultDirectoryPath))
        {
            return FunctionErrno.ERRNO_NULL_OR_EMPTY_PARAMETER.getError("context, resultConfig, resultData or resultConfig.resultDirectoryPath", "sendCommandResultDataToDirectory");
        }

        logTag = DataUtils.getDefaultIfNull(logTag, LOG_TAG);

        Error error;

        String resultDataStdout = resultData.stdout.toString();
        String resultDataStderr = resultData.stderr.toString();

        String resultDataExitCode = "";
        if (resultData.exitCode != null)
        {
            resultDataExitCode = String.valueOf(resultData.exitCode);
        }

        String resultDataErrmsg = null;
        if (resultData.isStateFailed()) {
            resultDataErrmsg = ResultData.getErrorsListLogString(resultData);
        }
        resultDataErrmsg = DataUtils.getDefaultIfNull(resultDataErrmsg, "");

        resultConfig.resultDirectoryPath = FileUtils.getCanonicalPath(resultConfig.resultDirectoryPath, null);

        Logger.logDebugExtended(logTag, "Writing result for command \"" + label + "\":\n" + resultConfig.toString() + "\n" + ResultData.getResultDataLogString(resultData, logStdoutAndStderr));

        // If resultDirectoryPath is not a directory, or is not readable or writable, then just return
        // Creation of missing directory and setting of read, write and execute permissions are
        // only done if resultDirectoryPath is under resultDirectoryAllowedParentPath.
        // We try to set execute permissions, but ignore if they are missing, since only read and write
        // permissions are required for working directories.
        error = FileUtils.validateDirectoryFileExistenceAndPermissions("result", resultConfig.resultDirectoryPath,
            resultConfig.resultDirectoryAllowedParentPath, true,
            FileUtils.APP_WORKING_DIRECTORY_PERMISSIONS, true, true,
            true, true);
        if (error != null) {
            error.appendMessage("\n" + context.getString(R.string.msg_directory_absolute_path, "Result", resultConfig.resultDirectoryPath));
            return error;
        }

        if (resultConfig.resultSingleFile) {
            return writeSingleResultFile(resultConfig, resultData, resultDataStdout,
                resultDataStderr, resultDataExitCode, resultDataErrmsg);
        }
        return writeMultipleResultFiles(resultConfig, resultData, resultDataStdout,
            resultDataStderr, resultDataExitCode, resultDataErrmsg);
    }

    private static Error writeSingleResultFile(ResultConfig resultConfig, ResultData resultData,
            String stdout, String stderr, String exitCode, String errmsg) {
        if (DataUtils.isNullOrEmpty(resultConfig.resultFileBasename)
                || resultConfig.resultFileBasename.contains("/")) {
            return ResultSenderErrno.ERROR_RESULT_FILE_BASENAME_NULL_OR_INVALID
                .getError(resultConfig.resultFileBasename);
        }

        final String errorOrOutput;
        try {
            errorOrOutput = resultData.isStateFailed()
                ? formatFailedResult(resultConfig, resultData, errmsg, stdout, stderr, exitCode)
                : formatSuccessResult(resultConfig, stdout, stderr, exitCode);
        } catch (Exception e) {
            return resultData.isStateFailed()
                ? ResultSenderErrno.ERROR_FORMAT_RESULT_ERROR_FAILED_WITH_EXCEPTION.getError(e.getMessage())
                : ResultSenderErrno.ERROR_FORMAT_RESULT_OUTPUT_FAILED_WITH_EXCEPTION.getError(e.getMessage());
        }

        // Temp file first: see the errCode note below — a partial read of the final file is worse.
        final String tempFilename = resultConfig.resultFileBasename + "-"
            + AndroidUtils.getCurrentMilliSecondLocalTimeStamp();
        return writeTempFileAndMove(resultConfig, tempFilename, errorOrOutput,
            resultConfig.resultFileBasename, "error or output temp file");
    }

    private static Error writeMultipleResultFiles(ResultConfig resultConfig, ResultData resultData,
            String stdout, String stderr, String exitCode, String errmsg) {
        // Default to no suffix, useful if user expects result in an empty directory, like created with mktemp
        if (resultConfig.resultFilesSuffix == null) {
            resultConfig.resultFilesSuffix = "";
        }

        if (resultConfig.resultFilesSuffix.contains("/")) {
            return ResultSenderErrno.ERROR_RESULT_FILES_SUFFIX_INVALID
                .getError(resultConfig.resultFilesSuffix);
        }

        final Error error = writeResultFiles(resultConfig, stdout, stderr, exitCode, errmsg,
            resultData.isStateFailed());
        if (error != null) {
            return error;
        }

        // Write errCode to file
        // This must be created after writing to other result files has already finished since
        // caller should wait for this file to be created to be notified that the command has
        // finished and should then start reading from the rest of the result files if they exist.
        // Since there may be a delay between creation of errCode file and writing to it or flushing
        // to disk, we create a temp file first and then move it to the final destination, since
        // caller may otherwise read from an empty file in some cases.

        // Write errCode to temp file
        String tempFilename = RESULT_SENDER.RESULT_FILE_ERR_PREFIX + "-"
            + AndroidUtils.getCurrentMilliSecondLocalTimeStamp();
        if (!resultConfig.resultFilesSuffix.isEmpty()) {
            tempFilename = tempFilename + "-" + resultConfig.resultFilesSuffix;
        }
        final String filename =
            RESULT_SENDER.RESULT_FILE_ERR_PREFIX + resultConfig.resultFilesSuffix;
        return writeTempFileAndMove(resultConfig, tempFilename,
            String.valueOf(resultData.getErrCode()), filename,
            RESULT_SENDER.RESULT_FILE_ERR_PREFIX + " temp file");
    }

    private static Error writeResultFiles(ResultConfig resultConfig, String stdout, String stderr,
            String exitCode, String errmsg, boolean stateFailed) {
        final String[] prefixes = {
            RESULT_SENDER.RESULT_FILE_STDOUT_PREFIX,
            RESULT_SENDER.RESULT_FILE_STDERR_PREFIX,
            RESULT_SENDER.RESULT_FILE_EXIT_CODE_PREFIX
        };
        final String[] contents = { stdout, stderr, exitCode };
        for (int i = 0; i < prefixes.length; i++) {
            final Error error = writeResultFile(resultConfig, prefixes[i], contents[i]);
            if (error != null) {
                return error;
            }
        }
        if (!stateFailed) {
            return null;
        }
        return writeResultFile(resultConfig, RESULT_SENDER.RESULT_FILE_ERRMSG_PREFIX, errmsg);
    }

    private static String formatFailedResult(ResultConfig resultConfig, ResultData resultData,
            String resultDataErrmsg, String stdout, String stderr, String exitCode) {
        if (DataUtils.isNullOrEmpty(resultConfig.resultFileErrorFormat)) {
            return String.format(RESULT_SENDER.FORMAT_FAILED_ERR__ERRMSG__STDOUT__STDERR__EXIT_CODE,
                MarkdownUtils.getMarkdownCodeForString(String.valueOf(resultData.getErrCode()), false),
                MarkdownUtils.getMarkdownCodeForString(resultDataErrmsg, true),
                MarkdownUtils.getMarkdownCodeForString(stdout, true),
                MarkdownUtils.getMarkdownCodeForString(stderr, true),
                MarkdownUtils.getMarkdownCodeForString(exitCode, false));
        }
        return String.format(resultConfig.resultFileErrorFormat,
            resultData.getErrCode(), resultDataErrmsg, stdout, stderr, exitCode);
    }

    private static String formatSuccessResult(ResultConfig resultConfig, String stdout,
            String stderr, String exitCode) {
        if (!DataUtils.isNullOrEmpty(resultConfig.resultFileOutputFormat)) {
            return String.format(resultConfig.resultFileOutputFormat, stdout, stderr, exitCode);
        }
        if (stderr.isEmpty() && "0".equals(exitCode)) {
            return String.format(RESULT_SENDER.FORMAT_SUCCESS_STDOUT, stdout);
        }
        if (stderr.isEmpty()) {
            return String.format(RESULT_SENDER.FORMAT_SUCCESS_STDOUT__EXIT_CODE,
                stdout,
                MarkdownUtils.getMarkdownCodeForString(exitCode, false));
        }
        return String.format(RESULT_SENDER.FORMAT_SUCCESS_STDOUT__STDERR__EXIT_CODE,
            MarkdownUtils.getMarkdownCodeForString(stdout, true),
            MarkdownUtils.getMarkdownCodeForString(stderr, true),
            MarkdownUtils.getMarkdownCodeForString(exitCode, false));
    }

    private static String applyTruncationIfShorter(String logTag, String label, String name, String original, String truncated) {
        if (truncated != null && truncated.length() < original.length()) {
            Logger.logWarn(logTag, "The result for command \"" + label + "\" " + name + " length truncated from " + original.length() + " to " + truncated.length());
            return truncated;
        }
        return original;
    }

    private static Error writeResultFile(ResultConfig resultConfig, String prefix, String content) {
        if (content.isEmpty()) {
            return null;
        }
        String filename = prefix + resultConfig.resultFilesSuffix;
        return FileUtils.writeTextToFile(filename, resultConfig.resultDirectoryPath + "/" + filename,
            null, content, false);
    }

    private static Error writeTempFileAndMove(ResultConfig resultConfig, String tempFilename, String content,
                                              String finalFilename, String moveLabel) {
        Error error = FileUtils.writeTextToFile(tempFilename, resultConfig.resultDirectoryPath + "/" + tempFilename,
            null, content, false);
        if (error != null) {
            return error;
        }

        return FileUtils.moveRegularFile(moveLabel, resultConfig.resultDirectoryPath + "/" + tempFilename,
            resultConfig.resultDirectoryPath + "/" + finalFilename, false);
    }

    private ResultSender() {}
}
