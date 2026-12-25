package com.termux.app.fragments.settings.termux;

import android.app.Activity;
import android.app.ProgressDialog;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.Spinner;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.TermuxActivityUtils;
import com.termux.app.TermuxAppConstants;
import com.termux.shared.interact.ToastUtils;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;
import com.termux.shared.termux.settings.properties.TermuxPropertyConstants;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Owns the named-profile row of the extra-keys editor: the profile spinner, the prefix field,
 * the add/delete dialogs and the JSON export/import of a single profile.
 *
 * <p>The fragment keeps ownership of the key grid and passes the current layout in through
 * {@link Host#requestSave()} / {@link #saveSelectedProfile(String)}. Profile storage and the
 * background file transfer are nested static helpers so each class stays within its own
 * coupling budget.</p>
 */
final class ExtraKeysProfileController {
    private static final String TAG = "ExtraKeysProfile";
    /** Version of the profile export/import file format. */
    private static final int FORMAT_VERSION = 1;
    private static final int REQUEST_CODE_EXPORT_PROFILE = 2001;
    private static final int REQUEST_CODE_IMPORT_PROFILE = 2002;

    /** Callbacks the controller needs from the fragment that owns the key grid. */
    interface Host {
        boolean isAdded();
        void applyProfileLayout(@Nullable String layoutJson);
        void requestSave();
        void startActivityForResult(@NonNull Intent intent, int requestCode);
    }

    private final Context mContext;
    private final TermuxAppSharedPreferences mPrefs;
    private final Host mHost;

    @Nullable
    private Spinner mProfileSpinner;
    @Nullable
    private ImageButton mProfileDeleteBtn;
    @Nullable
    private ImageButton mProfileExportBtn;
    @Nullable
    private ImageButton mProfileImportBtn;
    @Nullable
    private View mPrefixRow;
    @Nullable
    private EditText mPrefixEdit;

    /** Dropdown names; index 0 is always the default. */
    private final List<String> mProfileNames = new ArrayList<>();
    /** Selected profile; null = default. */
    @Nullable
    private String mCurrentProfile;
    /** Suppresses Spinner callbacks during programmatic population. */
    private boolean mSuppressSpinnerEvents;

    @Nullable
    private ProgressDialog mProgressDialog;

    ExtraKeysProfileController(@NonNull Context context, @NonNull View root,
                               @NonNull TermuxAppSharedPreferences prefs, @NonNull Host host) {
        mContext = context;
        mPrefs = prefs;
        mHost = host;

        mProfileSpinner = root.findViewById(R.id.profile_spinner);
        mProfileDeleteBtn = root.findViewById(R.id.profile_delete_btn);
        mProfileExportBtn = root.findViewById(R.id.profile_export_btn);
        mProfileImportBtn = root.findViewById(R.id.profile_import_btn);
        mPrefixRow = root.findViewById(R.id.prefix_row);
        mPrefixEdit = root.findViewById(R.id.profile_prefix_edit);

        wire(root);
        populateProfileSpinner();
    }

    private void wire(View root) {
        View addBtn = root.findViewById(R.id.profile_add_btn);
        if (addBtn != null) {
            addBtn.setOnClickListener(v -> showAddProfileDialog());
        }
        if (mProfileDeleteBtn != null) {
            mProfileDeleteBtn.setOnClickListener(v -> showDeleteProfileDialog());
        }
        if (mProfileExportBtn != null) {
            mProfileExportBtn.setOnClickListener(v -> startProfileExport());
        }
        if (mProfileImportBtn != null) {
            mProfileImportBtn.setOnClickListener(v -> startProfileImport());
        }

        if (mPrefixEdit != null) {
            mPrefixEdit.setOnFocusChangeListener((v, hasFocus) -> {
                if (!hasFocus && mCurrentProfile != null) {
                    mHost.requestSave();
                }
            });
        }

        if (mProfileSpinner != null) {
            mProfileSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
                @Override
                public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                    if (mSuppressSpinnerEvents || position < 0 || position >= mProfileNames.size()) {
                        return;
                    }
                    mCurrentProfile = (position == 0) ? null : mProfileNames.get(position);
                    onProfileSelected();
                }

                @Override
                public void onNothingSelected(AdapterView<?> parent) {}
            });
        }
    }

    /** True when the editor currently edits a named profile instead of the default layout. */
    boolean hasSelectedProfile() {
        return mCurrentProfile != null;
    }

    /** Persists the current editor layout into the selected profile. */
    void saveSelectedProfile(@NonNull String json) {
        if (mCurrentProfile == null) {
            return;
        }
        Store.put(mPrefs, mCurrentProfile, json, parsePrefixesFromField());
    }

    /**
     * Handles the document-picker result of an export or import started by this controller.
     *
     * @return true when the request code belongs to this controller.
     */
    boolean handleActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        if (requestCode != REQUEST_CODE_EXPORT_PROFILE && requestCode != REQUEST_CODE_IMPORT_PROFILE) {
            return false;
        }
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
            return true;
        }
        final Uri uri = data.getData();
        if (requestCode == REQUEST_CODE_EXPORT_PROFILE) {
            runProfileExport(uri);
        } else {
            runProfileImport(uri);
        }
        return true;
    }

    void onDestroy() {
        dismissProgressDialog();
    }

    // --- spinner and selection -------------------------------------------------------------

    /**
     * Fills the profile dropdown: default + names from {@code extra-keys-session}.
     * Keeps the current selection (mCurrentProfile) if it still exists.
     */
    private void populateProfileSpinner() {
        if (mProfileSpinner == null) {
            return;
        }
        mProfileNames.clear();
        mProfileNames.add(mContext.getString(R.string.extra_keys_editor_profile_default));
        mProfileNames.addAll(Store.load(mPrefs).keySet());

        final ArrayAdapter<String> adapter = new ArrayAdapter<>(mContext,
            android.R.layout.simple_spinner_item, mProfileNames);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);

        mSuppressSpinnerEvents = true;
        mProfileSpinner.setAdapter(adapter);
        final int idx = (mCurrentProfile == null) ? 0 : mProfileNames.indexOf(mCurrentProfile);
        mProfileSpinner.setSelection(Math.max(idx, 0));
        mSuppressSpinnerEvents = false;
    }

    /** Selects {@code name} (null = default) and applies its layout to the editor. */
    private void selectProfile(@Nullable String name) {
        mCurrentProfile = name;
        populateProfileSpinner();
        final int idx = (name == null) ? 0 : mProfileNames.indexOf(name);
        mSuppressSpinnerEvents = true;
        if (mProfileSpinner != null) {
            mProfileSpinner.setSelection(Math.max(idx, 0));
        }
        mSuppressSpinnerEvents = false;
        onProfileSelected();
    }

    private void onProfileSelected() {
        final String layoutJson;
        if (mCurrentProfile == null) {
            // Default profile -> extra-keys
            layoutJson = mPrefs.getExtraKeys();
            if (mPrefixRow != null) {
                mPrefixRow.setVisibility(View.GONE);
            }
            setProfileRowVisibility(View.GONE);
        } else {
            final Store.SessionProfile p = Store.get(mPrefs, mCurrentProfile);
            layoutJson = p != null ? p.layout : null;
            if (mPrefixRow != null) {
                mPrefixRow.setVisibility(View.VISIBLE);
            }
            if (mPrefixEdit != null) {
                mPrefixEdit.setText(p != null ? TextUtils.join(", ", p.prefixes) : "");
            }
            setProfileRowVisibility(View.VISIBLE);
        }
        mHost.applyProfileLayout(layoutJson);
    }

    /** Export/delete are only available for non-default profiles; import is always visible. */
    private void setProfileRowVisibility(int visibility) {
        if (mProfileDeleteBtn != null) {
            mProfileDeleteBtn.setVisibility(visibility);
        }
        if (mProfileExportBtn != null) {
            mProfileExportBtn.setVisibility(visibility);
        }
    }

    private List<String> parsePrefixesFromField() {
        final List<String> result = new ArrayList<>();
        if (mPrefixEdit == null) {
            return result;
        }
        for (String part : mPrefixEdit.getText().toString().split(",")) {
            final String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                result.add(trimmed);
            }
        }
        return result;
    }

    // --- dialogs ---------------------------------------------------------------------------

    private void showAddProfileDialog() {
        final EditText input = new EditText(mContext);
        input.setHint(R.string.extra_keys_editor_profile_name_hint);
        TermuxActivityUtils.showCancelableDialog(new MaterialAlertDialogBuilder(mContext)
            .setTitle(R.string.extra_keys_editor_profile_add_title)
            .setView(input)
            .setPositiveButton(android.R.string.ok, (d, w) -> {
                final String name = input.getText().toString().trim();
                if (name.isEmpty()) {
                    return;
                }
                if (Store.get(mPrefs, name) != null) {
                    ToastUtils.showToast(mContext,
                        mContext.getString(R.string.extra_keys_editor_profile_exists), false);
                    return;
                }
                // Start from the configured default panel (extra-keys), not the base constant
                String base = mPrefs.getExtraKeys();
                if (base == null || base.isEmpty()) {
                    base = TermuxPropertyConstants.DEFAULT_IVALUE_EXTRA_KEYS;
                }
                Store.put(mPrefs, name, base, new ArrayList<>());
                selectProfile(name);
            }));
    }

    private void showDeleteProfileDialog() {
        if (mCurrentProfile == null) {
            return;
        }
        final String toDelete = mCurrentProfile;
        TermuxActivityUtils.showCancelableDialog(new MaterialAlertDialogBuilder(mContext)
            .setTitle(R.string.extra_keys_editor_profile_delete_title)
            .setMessage(mContext.getString(R.string.extra_keys_editor_profile_delete_confirm, toDelete))
            .setPositiveButton(android.R.string.ok, (d, w) -> {
                Store.remove(mPrefs, toDelete);
                selectProfile(null); // fall back to default
            }));
    }

    // --- export / import -------------------------------------------------------------------

    /** Exports the selected non-default profile to a single JSON file. */
    private void startProfileExport() {
        if (mCurrentProfile == null) {
            return;
        }
        final Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/json");
        intent.putExtra(Intent.EXTRA_TITLE, "termux-extra-keys-" + mCurrentProfile + ".json");
        mHost.startActivityForResult(intent, REQUEST_CODE_EXPORT_PROFILE);
    }

    /** Writes the selected profile (name, prefixes, layout) to the chosen URI. */
    private void runProfileExport(@NonNull Uri uri) {
        final Store.SessionProfile p = Store.get(mPrefs, mCurrentProfile);
        Transfer.runExport(this, mContext, uri, mCurrentProfile,
            p != null ? p.layout : "", p != null ? p.prefixes : new ArrayList<>());
    }

    /** Import adds the profile from a file to the list (without touching the current one). */
    private void startProfileImport() {
        final Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(TermuxAppConstants.MimeTypes.ALL);
        mHost.startActivityForResult(intent, REQUEST_CODE_IMPORT_PROFILE);
    }

    /** Reads a single profile file, validates the JSON and layout, then applies it. */
    private void runProfileImport(@NonNull Uri uri) {
        Transfer.runImport(this, mContext, uri);
    }

    private void onExportFinished(@Nullable String errorMsg) {
        if (errorMsg == null) {
            ToastUtils.showToast(mContext,
                mContext.getString(R.string.extra_keys_editor_profile_export_success), false);
        } else {
            ToastUtils.showToast(mContext,
                mContext.getString(R.string.extra_keys_editor_profile_export_failed) + ": " + errorMsg,
                true);
        }
    }

    private void onImportFinished(@Nullable String name, @Nullable String layout,
                                  @Nullable List<String> prefixes, @Nullable String errorMsg) {
        if (errorMsg != null || layout == null) {
            ToastUtils.showToast(mContext,
                mContext.getString(R.string.extra_keys_editor_profile_import_failed) + ": "
                    + (errorMsg != null ? errorMsg : ""),
                true);
            return;
        }
        String finalName = name != null ? name.trim() : "";
        if (finalName.isEmpty()) {
            finalName = mContext.getString(R.string.extra_keys_editor_profile_import_default_name);
        }
        Store.put(mPrefs, finalName, layout, prefixes != null ? prefixes : new ArrayList<>());
        selectProfile(finalName);
        TermuxActivity.updateTermuxActivityStyling(mContext, true);
        ToastUtils.showToast(mContext,
            mContext.getString(R.string.extra_keys_editor_profile_import_success, finalName),
            false);
    }

    private void showProgressDialog(int msgRes) {
        dismissProgressDialog();
        mProgressDialog = new ProgressDialog(mContext);
        mProgressDialog.setMessage(mContext.getString(msgRes));
        mProgressDialog.setCancelable(false);
        mProgressDialog.show();
    }

    private void dismissProgressDialog() {
        if (mProgressDialog != null) {
            if (mProgressDialog.isShowing()) {
                try {
                    mProgressDialog.dismiss();
                } catch (Exception ignored) {
                    // Ignored.
                }
            }
            mProgressDialog = null;
        }
    }

    // --- profile storage -------------------------------------------------------------------

    /** Reads/writes the {@code extra-keys-session} preference; owns the profile model. */
    static final class Store {
        private Store() {}

        /** One named profile: a list of prefixes + a JSON layout matrix. */
        static final class SessionProfile {
            final List<String> prefixes = new ArrayList<>();
            String layout = ""; // extra-keys JSON matrix string
            private SessionProfile() {}
        }

        /**
         * Reads {@code extra-keys-session}; understands both the new and old (legacy) format.
         * @return LinkedHashMap profile name -> SessionProfile (order from JSON is preserved)
         */
        static Map<String, SessionProfile> load(TermuxAppSharedPreferences prefs) {
            final Map<String, SessionProfile> profiles = new LinkedHashMap<>();
            final String raw = prefs.getExtraKeysSession();
            if (raw == null || raw.isEmpty()) {
                return profiles;
            }
            try {
                final JSONObject json = new JSONObject(raw);
                final Iterator<String> keys = json.keys();
                while (keys.hasNext()) {
                    final String name = keys.next();
                    final Object value = json.opt(name);
                    final SessionProfile p = new SessionProfile();
                    if (value instanceof JSONObject) {
                        // New format: { "layout": "...", "prefixes": [...] }
                        final JSONObject obj = (JSONObject) value;
                        p.layout = obj.optString("layout", "");
                        final JSONArray arr = obj.optJSONArray("prefixes");
                        if (arr != null) {
                            for (int i = 0; i < arr.length(); i++) {
                                final String pf = arr.optString(i, "");
                                if (!pf.isEmpty()) {
                                    p.prefixes.add(pf);
                                }
                            }
                        }
                    } else if (value instanceof String) {
                        // Legacy: key = prefix, value = layout
                        p.layout = (String) value;
                        p.prefixes.add(name);
                    }
                    profiles.put(name, p);
                }
            } catch (JSONException e) {
                Log.e(TAG, "Failed to parse extra-keys-session", e);
            }
            return profiles;
        }

        @Nullable
        static SessionProfile get(TermuxAppSharedPreferences prefs, @Nullable String name) {
            if (name == null) {
                return null;
            }
            return load(prefs).get(name);
        }

        /** Creates or replaces one profile and serializes all profiles in one go. */
        static void put(TermuxAppSharedPreferences prefs, String name, @NonNull String layout,
                        @NonNull List<String> prefixes) {
            final Map<String, SessionProfile> profiles = load(prefs);
            SessionProfile p = profiles.get(name);
            if (p == null) {
                p = new SessionProfile();
                profiles.put(name, p);
            }
            p.layout = layout;
            p.prefixes.clear();
            p.prefixes.addAll(prefixes);
            save(prefs, profiles);
        }

        static void remove(TermuxAppSharedPreferences prefs, String name) {
            final Map<String, SessionProfile> profiles = load(prefs);
            if (profiles.remove(name) != null) {
                save(prefs, profiles);
            }
        }

        private static void save(TermuxAppSharedPreferences prefs,
                                 Map<String, SessionProfile> profiles) {
            try {
                final JSONObject json = new JSONObject();
                for (Map.Entry<String, SessionProfile> e : profiles.entrySet()) {
                    final JSONObject obj = new JSONObject();
                    obj.put("layout", e.getValue().layout);
                    obj.put("prefixes", new JSONArray(e.getValue().prefixes));
                    json.put(e.getKey(), obj);
                }
                prefs.setExtraKeysSession(json.toString());
            } catch (JSONException e) {
                Log.e(TAG, "Failed to serialize extra-keys profiles", e);
            }
        }
    }

    // --- background transfer ---------------------------------------------------------------

    /** File picker I/O for profile export/import; runs off the main thread and reports back. */
    static final class Transfer {
        private Transfer() {}

        private static void startTransfer(ExtraKeysProfileController owner, int progressRes,
                                           String threadName, @NonNull Runnable body) {
            owner.showProgressDialog(progressRes);
            new Thread(body, threadName).start();
        }

        static void runExport(ExtraKeysProfileController owner, Context context, Uri uri,
                              String profileName, String layout, List<String> prefixes) {
            final Context appContext = context.getApplicationContext();
            startTransfer(owner, R.string.extra_keys_editor_profile_export_progress,
                    "ExtraKeysProfileExport", () -> {
                String errorMsg = null;
                try (OutputStream os = appContext.getContentResolver().openOutputStream(uri)) {
                    if (os == null) {
                        throw new IOException("Failed to open output stream");
                    }
                    final JSONObject root = new JSONObject();
                    root.put("format_version", FORMAT_VERSION);
                    root.put("name", profileName);
                    root.put("layout", layout != null ? layout : "");
                    root.put("prefixes", new JSONArray(prefixes));
                    os.write(root.toString(2).getBytes(StandardCharsets.UTF_8));
                } catch (Exception e) {
                    errorMsg = logTransferError("Failed to export extra-keys profile", e);
                }
                final String finalError = errorMsg;
                postToOwner(owner, () -> owner.onExportFinished(finalError));
            });
        }

        private static String logTransferError(String message, Exception e) {
            Log.e(TAG, message, e);
            return e.getMessage();
        }

        static void runImport(ExtraKeysProfileController owner, Context context, Uri uri) {
            final Context appContext = context.getApplicationContext();
            startTransfer(owner, R.string.extra_keys_editor_profile_import_progress,
                    "ExtraKeysProfileImport", () -> {
                String errorMsg = null;
                String name = null;
                String layout = null;
                List<String> prefixes = null;
                try (InputStream is = appContext.getContentResolver().openInputStream(uri)) {
                    if (is == null) {
                        throw new IOException("Failed to open input stream");
                    }
                    final ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    final byte[] buf = new byte[8192];
                    int n;
                    while ((n = is.read(buf)) >= 0) {
                        baos.write(buf, 0, n);
                    }
                    final JSONObject importedRoot =
                        new JSONObject(new String(baos.toByteArray(), StandardCharsets.UTF_8));
                    final int version = importedRoot.optInt("format_version", 0);
                    if (version > FORMAT_VERSION) {
                        throw new JSONException("Unsupported format version: " + version);
                    }
                    layout = importedRoot.optString("layout", "");
                    if (layout.isEmpty()) {
                        throw new JSONException("Missing profile layout");
                    }
                    new JSONArray(layout);
                    name = importedRoot.optString("name", "").trim();
                    final JSONArray arr = importedRoot.optJSONArray("prefixes");
                    final List<String> parsed = new ArrayList<>();
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) {
                            final String pf = arr.optString(i, "").trim();
                            if (!pf.isEmpty()) {
                                parsed.add(pf);
                            }
                        }
                    }
                    prefixes = parsed;
                } catch (Exception e) {
                    errorMsg = logTransferError(
                        "Failed to parse imported extra-keys profile file", e);
                }
                final String finalError = errorMsg;
                final String finalName = name;
                final String finalLayout = layout;
                final List<String> finalPrefixes = prefixes;
                postToOwner(owner,
                        () -> owner.onImportFinished(finalName, finalLayout, finalPrefixes, finalError));
            });
        }

        private static void postToOwner(@NonNull ExtraKeysProfileController owner,
                                        @NonNull Runnable callback) {
            new Handler(Looper.getMainLooper()).post(() -> {
                owner.dismissProgressDialog();
                if (!owner.mHost.isAdded()) {
                    return;
                }
                callback.run();
            });
        }
    }
}
