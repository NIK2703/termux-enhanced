package com.termux.app.api.file;

import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.util.Patterns;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;

import com.termux.R;
import com.termux.shared.android.PackageUtils;
import com.termux.shared.data.DataUtils;
import com.termux.shared.data.IntentUtils;
import com.termux.shared.net.uri.UriUtils;
import com.termux.shared.interact.MessageDialogUtils;
import com.termux.shared.net.uri.UriScheme;
import com.termux.shared.termux.interact.TextInputDialogUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE;
import com.termux.app.TermuxInstaller;
import com.termux.app.TermuxService;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.settings.properties.TermuxAppSharedProperties;
import com.termux.shared.termux.settings.properties.TermuxPropertyConstants;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

public class FileReceiverActivity extends AppCompatActivity {

    static final String TERMUX_RECEIVEDIR = TermuxConstants.TERMUX_FILES_DIR_PATH + "/home/downloads";
    static final String EDITOR_PROGRAM = TermuxConstants.TERMUX_HOME_DIR_PATH + "/bin/termux-file-editor";
    static final String URL_OPENER_PROGRAM = TermuxConstants.TERMUX_HOME_DIR_PATH + "/bin/termux-url-opener";

    /**
     * If the activity should be finished when the name input dialog is dismissed. This is disabled
     * before showing an error dialog, since the act of showing the error dialog will cause the
     * name input dialog to be implicitly dismissed, and we do not want to finish the activity directly
     * when showing the error dialog.
     */
    boolean mFinishOnDismissNameDialog = true;

    private static final String API_TAG = TermuxConstants.TERMUX_APP_NAME + "FileReceiver";

    private static final String LOG_TAG = "FileReceiverActivity";

    static boolean isSharedTextAnUrl(String sharedText) {
        if (sharedText == null || sharedText.isEmpty()) {
            return false;
        }

        return Patterns.WEB_URL.matcher(sharedText).matches()
            || Pattern.matches("magnet:\\?xt=urn:btih:.*?", sharedText);
    }

    @Override
    protected void onResume() {
        super.onResume();

        if (!TermuxInstaller.isBootstrapInstalled(this)) {
            showErrorDialogAndQuit(getString(R.string.file_receiver_bootstrap_not_installed));
            return;
        }

        final Intent intent = getIntent();
        final String action = intent.getAction();
        final String type = intent.getType();
        final String scheme = intent.getScheme();

        Logger.logVerbose(LOG_TAG, "Intent Received:\n" + IntentUtils.getIntentString(intent));

        final String sharedTitle = IntentUtils.getStringExtraIfSet(intent, Intent.EXTRA_TITLE, null);

        if (Intent.ACTION_SEND.equals(action) && type != null) {
            handleSendIntent(intent, sharedTitle);
        } else {
            handleDataUri(intent, scheme, sharedTitle);
        }
    }

    private void handleSendIntent(Intent intent, String sharedTitle) {
        final String sharedText = intent.getStringExtra(Intent.EXTRA_TEXT);
        final Uri sharedUri = intent.getParcelableExtra(Intent.EXTRA_STREAM);

        if (sharedUri != null) {
            handleContentUri(sharedUri, sharedTitle);
        } else if (sharedText != null) {
            saveSharedText(intent, sharedText, sharedTitle);
        } else {
            showErrorDialogAndQuit(getString(R.string.file_receiver_error_no_content));
        }
    }

    private void saveSharedText(Intent intent, String sharedText, String sharedTitle) {
        if (isSharedTextAnUrl(sharedText)) {
            handleUrlAndFinish(sharedText);
            return;
        }
        String subject = IntentUtils.getStringExtraIfSet(intent, Intent.EXTRA_SUBJECT, null);
        if (subject == null) {
            subject = sharedTitle;
        }
        if (subject != null) {
            subject += ".txt";
        }
        promptNameAndSave(new ByteArrayInputStream(sharedText.getBytes(StandardCharsets.UTF_8)), subject);
    }

    private void handleDataUri(Intent intent, String scheme, String sharedTitle) {
        final Uri dataUri = intent.getData();
        if (dataUri == null) {
            showErrorDialogAndQuit(getString(R.string.file_receiver_error_no_data_uri));
            return;
        }

        if (UriScheme.SCHEME_CONTENT.equals(scheme)) {
            handleContentUri(dataUri, sharedTitle);
        } else if (UriScheme.SCHEME_FILE.equals(scheme)) {
            openFileUri(dataUri);
        } else {
            showErrorDialogAndQuit(getString(R.string.file_receiver_error_cannot_receive));
        }
    }

    private void openFileUri(Uri dataUri) {
        Logger.logVerbose(LOG_TAG, "uri: \"" + dataUri + "\", path: \"" + dataUri.getPath() + "\", fragment: \"" + dataUri.getFragment() + "\"");

        // Get full path including fragment (anything after last "#")
        final String path = UriUtils.getUriFilePathWithFragment(dataUri);
        if (DataUtils.isNullOrEmpty(path)) {
            showErrorDialogAndQuit(getString(R.string.file_receiver_error_invalid_path));
            return;
        }

        final File file = new File(path);
        try {
            promptNameAndSave(new FileInputStream(file), file.getName());
        } catch (FileNotFoundException e) {
            showErrorDialogAndQuit(getString(R.string.file_receiver_error_cannot_open, e.getMessage()));
        }
    }

    void showErrorDialogAndQuit(String message) {
        mFinishOnDismissNameDialog = false;
        MessageDialogUtils.showMessage(this,
            API_TAG, message,
            null, (dialog, which) -> finish(),
            null, null,
            dialog -> finish());
    }

    void handleContentUri(@NonNull final Uri uri, String subjectFromIntent) {
        try {
            Logger.logVerbose(LOG_TAG, "uri: \"" + uri + "\", path: \"" + uri.getPath() + "\", fragment: \"" + uri.getFragment() + "\"");

            String attachmentFileName = null;

            String[] projection = new String[]{OpenableColumns.DISPLAY_NAME};
            try (Cursor c = getContentResolver().query(uri, projection, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    final int fileNameColumnId = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (fileNameColumnId >= 0) {
                        attachmentFileName = c.getString(fileNameColumnId);
                    }
                }
            }

            if (attachmentFileName == null) {
                attachmentFileName = subjectFromIntent;
            }
            if (attachmentFileName == null) {
                attachmentFileName = UriUtils.getUriFileBasename(uri, true);
            }

            InputStream in = getContentResolver().openInputStream(uri);
            promptNameAndSave(in, attachmentFileName);
        } catch (Exception e) {
            showErrorDialogAndQuit(getString(R.string.file_receiver_error_handle_shared, e.getMessage()));
            Logger.logStackTraceWithMessage(LOG_TAG, "handleContentUri(uri=" + uri + ") failed", e);
        }
    }

    void promptNameAndSave(final InputStream in, final String attachmentFileName) {
        TextInputDialogUtils.textInput(this, R.string.title_file_received_save, attachmentFileName,
            R.string.action_file_received_edit, text -> {
                File outFile = saveStreamWithName(in, text);
                if (outFile == null) {
                    return;
                }

                final File editorProgramFile = new File(EDITOR_PROGRAM);
                if (!editorProgramFile.isFile()) {
                    showErrorDialogAndQuit(getString(R.string.file_receiver_error_no_editor));
                    return;
                }

                // Do this for the user if necessary:
                //noinspection ResultOfMethodCallIgnored
                editorProgramFile.setExecutable(true);

                final Uri scriptUri = UriUtils.getFileUri(EDITOR_PROGRAM);

                startTermuxService(scriptUri, new String[]{outFile.getAbsolutePath()}, null);
                finish();
            },
            R.string.action_file_received_open_directory, text -> {
                if (saveStreamWithName(in, text) == null) {
                    return;
                }

                startTermuxService(null, null, TERMUX_RECEIVEDIR);
                finish();
            },
            android.R.string.cancel, text -> finish(), dialog -> {
                if (mFinishOnDismissNameDialog) {
                    finish();
                }
            });
    }

    public File saveStreamWithName(InputStream in, String attachmentFileName) {
        File receiveDir = new File(TERMUX_RECEIVEDIR);

        if (DataUtils.isNullOrEmpty(attachmentFileName)) {
            showErrorDialogAndQuit(getString(R.string.file_receiver_error_empty_name));
            return null;
        }

        if (!receiveDir.isDirectory() && !receiveDir.mkdirs()) {
            showErrorDialogAndQuit(getString(R.string.file_receiver_error_cannot_create_dir, receiveDir.getAbsolutePath()));
            return null;
        }

        try {
            final File outFile = new File(receiveDir, attachmentFileName);
            try (FileOutputStream f = new FileOutputStream(outFile)) {
                byte[] buffer = new byte[4096];
                int readBytes;
                while ((readBytes = in.read(buffer)) > 0) {
                    f.write(buffer, 0, readBytes);
                }
            }
            return outFile;
        } catch (IOException e) {
            showErrorDialogAndQuit(getString(R.string.file_receiver_error_saving_file, e));
            Logger.logStackTraceWithMessage(LOG_TAG, "Error saving file", e);
            return null;
        }
    }

    void handleUrlAndFinish(final String url) {
        final File urlOpenerProgramFile = new File(URL_OPENER_PROGRAM);
        if (!urlOpenerProgramFile.isFile()) {
            showErrorDialogAndQuit(getString(R.string.file_receiver_error_no_url_opener));
            return;
        }

        // Do this for the user if necessary:
        //noinspection ResultOfMethodCallIgnored
        urlOpenerProgramFile.setExecutable(true);

        final Uri urlOpenerProgramUri = UriUtils.getFileUri(URL_OPENER_PROGRAM);

        startTermuxService(urlOpenerProgramUri, new String[]{url}, null);
        finish();
    }

    /** Build and start the {@link TermuxService} execute intent (optionally with a script uri, args or workdir). */
    private void startTermuxService(Uri scriptUri, String[] args, String workdir) {
        Intent executeIntent = new Intent(TERMUX_SERVICE.ACTION_SERVICE_EXECUTE, scriptUri);
        executeIntent.setClass(FileReceiverActivity.this, TermuxService.class);
        if (args != null) {
            executeIntent.putExtra(TERMUX_SERVICE.EXTRA_ARGUMENTS, args);
        }
        if (workdir != null) {
            executeIntent.putExtra(TERMUX_SERVICE.EXTRA_WORKDIR, workdir);
        }
        startService(executeIntent);
    }

    /**
     * Update {@link TERMUX_APP#FILE_SHARE_RECEIVER_ACTIVITY_CLASS_NAME} component state depending on
     * {@link TermuxPropertyConstants#KEY_DISABLE_FILE_SHARE_RECEIVER} value and
     * {@link TERMUX_APP#FILE_VIEW_RECEIVER_ACTIVITY_CLASS_NAME} component state depending on
     * {@link TermuxPropertyConstants#KEY_DISABLE_FILE_VIEW_RECEIVER} value.
     */
    public static void updateFileReceiverActivityComponentsState(@NonNull Context context) {
        new Thread() {
            @Override
            public void run() {
                TermuxAppSharedProperties properties = TermuxAppSharedProperties.getProperties();

                setReceiverComponentState(context, TERMUX_APP.FILE_SHARE_RECEIVER_ACTIVITY_CLASS_NAME,
                    !properties.isFileShareReceiverDisabled());
                setReceiverComponentState(context, TERMUX_APP.FILE_VIEW_RECEIVER_ACTIVITY_CLASS_NAME,
                    !properties.isFileViewReceiverDisabled());

            }
        }.start();
    }

    /** Log and apply the enabled/disabled state of one receiver component, reporting any error. */
    private static void setReceiverComponentState(@NonNull Context context, @NonNull String componentName, boolean state) {
        Logger.logVerbose(LOG_TAG, "Setting " + componentName + " component state to " + state);
        String errmsg = PackageUtils.setComponentState(context,TermuxConstants.TERMUX_PACKAGE_NAME,
            componentName,
            state, null, false, false);
        if (errmsg != null)
        {
            Logger.logError(LOG_TAG, errmsg);
        }
    }

    public FileReceiverActivity() {}
}
