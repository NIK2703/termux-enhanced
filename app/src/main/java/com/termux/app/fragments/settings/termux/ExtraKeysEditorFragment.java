package com.termux.app.fragments.settings.termux;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.widget.TextView;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.preference.ListPreference;
import androidx.preference.SeekBarPreference;
import androidx.preference.SwitchPreferenceCompat;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.fragments.settings.TermuxPreferenceFragmentBase;
import com.termux.shared.termux.extrakeys.ExtraKeysConstants;
import com.termux.shared.termux.extrakeys.ExtraKeysInfo;
import com.termux.shared.termux.extrakeys.ExtraKeyButton;
import com.termux.shared.termux.extrakeys.ExtraKeysView;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;
import com.termux.shared.termux.settings.preferences.TermuxPreferenceConstants;
import com.termux.shared.termux.settings.properties.TermuxPropertyConstants;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

@Keep
public class ExtraKeysEditorFragment extends TermuxPreferenceFragmentBase {

    private static final int DIR_TAP = 0;
    private static final int DIR_UP = 1;
    private static final int DIR_DOWN = 2;
    private static final int DIR_LEFT = 3;
    private static final int DIR_RIGHT = 4;
    private static final int MAX_ROWS = 4;
    private static final int MAX_COLS = 10;
    private static final String TAG = "ExtraKeysEditor";

    private static class KeyCell {
        // Each binding is a list of signal tokens. A single token may itself contain
        // spaces (e.g. a custom literal key like "ls -la"); multiple tokens form a macro
        // (space = token separator) such as "CTRL c".
        List<String> tap = new ArrayList<>();
        List<String> swipeUp = new ArrayList<>();
        List<String> swipeDown = new ArrayList<>();
        List<String> swipeLeft = new ArrayList<>();
        List<String> swipeRight = new ArrayList<>();
        /** Custom key label; empty = auto-generated from the main action macro. */
        String display = "";
        private KeyCell() {}
    }

    /** One named profile: a list of prefixes + a JSON layout matrix. */
    private static class SessionProfile {
        final List<String> prefixes = new ArrayList<>();
        String layout = ""; // extra-keys JSON matrix string
        private SessionProfile() {}
    }

    private TermuxAppSharedPreferences mPrefs;
    private ExtraKeysView mPreviewView;
    private KeyCell[][] mGrid;
    private int mRows = 2;
    private int mCols = 5;
    private ExtraKeysConstants.ExtraKeyDisplayMap mDisplayMap;

    // C5: the derived terminal color palette is cached for the fragment's lifetime. It depends
    // only on preferences and night mode — both of which recreate the fragment — so recomputing it
    // on every slider tick / signal assignment (including the per-call getResources().getStringArray()
    // reads) is wasted work.
    @Nullable
    private ExtraKeysPreviewColors mPreviewColors;

    private ExtraKeysView.EditorMode mCurrentMode = ExtraKeysView.EditorMode.ASSIGN;
    @Nullable
    private TextView mHintTextView;

    @Nullable
    private ExtraKeysProfileController mProfileController;

    private int visibleRowStart() { return MAX_ROWS - mRows; }
    private int visibleColStart() { return MAX_COLS - mCols; }

    @Override
    protected void onCreatePreferencesWithContext(Bundle savedInstanceState, String rootKey,
                                                  Context context) {
        setPreferencesFromResource(R.xml.extra_keys_editor_preferences, rootKey);

        mPrefs = TermuxAppSharedPreferences.build(context);
        loadCurrentExtraKeys();

        wireColumnsPreference();
        wireRowsPreference();
        wireToolbarHeightPreference();
        wireCornerRadiusPreference();
        wireButtonMarginPreference();
        wireStylePreference();
        wireTextAllCapsPreference();
        wireDynamicFontPreference();
        wireFontSizePreference();
        wireEdgeIndicatorsPreference();
        wireCompactLandscapePreference();
        wireCompactModePreference();
    }

    private void wireColumnsPreference() {
        SeekBarPreference colsPref = findPreference("extra_keys_editor_columns");
        if (colsPref == null) {
            return;
        }
        colsPref.setOnPreferenceChangeListener((preference, newValue) -> {
            int cols = (Integer) newValue;
            if (cols < 1) {
                cols = 1;
            }
            mCols = cols;
            String previewJsonCols = rebuildPreview();
            if (mPreviewView != null) {
                mPreviewView.requestDynamicFontUpdate();
            }
            save(previewJsonCols);
            return true;
        });
    }

    private void wireRowsPreference() {
        SeekBarPreference rowsPref = findPreference("extra_keys_editor_rows");
        if (rowsPref == null) {
            return;
        }
        rowsPref.setOnPreferenceChangeListener((preference, newValue) -> {
            int rows = (Integer) newValue;
            if (rows < 1) {
                rows = 1;
            }
            mRows = rows;
            save(rebuildPreview());
            return true;
        });
    }

    private void wireToolbarHeightPreference() {
        SeekBarPreference heightPref = findPreference("terminal-toolbar-height");
        if (heightPref == null) {
            return;
        }
        // Sync to actual value from TermuxAppSharedPreferences
        float scaleFactor = mPrefs.getTerminalToolbarHeightScaleFactor();
        heightPref.setValue(Math.round(scaleFactor * 100f));
        heightPref.setPersistent(false); // we handle persistence ourselves

        heightPref.setOnPreferenceChangeListener((preference, newValue) -> {
            mPrefs.setTerminalToolbarHeightScaleFactor(((Integer) newValue) / 100f);
            // true = accept the change in SeekBarPreference (persistent=false prevents disk
            // save, mPrefs call above writes the actual value).
            return updatePreviewAndStyling(true);
        });
    }

    private void wireCornerRadiusPreference() {
        SeekBarPreference cornerPref = findPreference(TermuxPropertyConstants.KEY_EXTRA_KEYS_CORNER_RADIUS);
        if (cornerPref == null) {
            return;
        }
        cornerPref.setPersistent(false);
        cornerPref.setValue(mPrefs.getExtraKeysCornerRadius());
        cornerPref.setOnPreferenceChangeListener((preference, newValue) -> {
            mPrefs.setExtraKeysCornerRadius((Integer) newValue);
            return updatePreviewAndStyling(false);
        });
    }

    private void wireButtonMarginPreference() {
        SeekBarPreference marginPref = findPreference("extra-keys-button-margin");
        if (marginPref == null) {
            return;
        }
        marginPref.setPersistent(false);
        marginPref.setValue(Math.round(mPrefs.getExtraKeysButtonMargin() * 10f));
        marginPref.setOnPreferenceChangeListener((preference, newValue) -> {
            float margin = ((Integer) newValue) / 10f;
            mPrefs.setExtraKeysButtonMargin(margin);
            if (mPreviewView != null) {
                mPreviewView.setButtonMargins(margin);
            }
            return updatePreviewAndStyling(true);
        });
    }

    private void wireStylePreference() {
        ListPreference stylePref = findPreference(TermuxPropertyConstants.KEY_EXTRA_KEYS_STYLE);
        if (stylePref == null) {
            return;
        }
        stylePref.setOnPreferenceChangeListener((preference, newValue) -> {
            mPrefs.setExtraKeysStyle((String) newValue);
            return updatePreviewAndStyling(true);
        });
    }

    private void wireTextAllCapsPreference() {
        SwitchPreferenceCompat capsPref =
            findPreference(TermuxPropertyConstants.KEY_EXTRA_KEYS_TEXT_ALL_CAPS);
        if (capsPref == null) {
            return;
        }
        capsPref.setOnPreferenceChangeListener((preference, newValue) -> {
            mPrefs.setExtraKeysTextAllCaps((Boolean) newValue);
            return updatePreviewAndStyling(true);
        });
    }

    private void wireDynamicFontPreference() {
        SwitchPreferenceCompat dynFontPref = findPreference("extra-keys-dynamic-font-size");
        if (dynFontPref == null) {
            return;
        }
        dynFontPref.setOnPreferenceChangeListener((preference, newValue) -> {
            boolean enabled = (Boolean) newValue;
            mPrefs.setExtraKeysDynamicFontSize(enabled);
            rebuildPreview();
            if (mPreviewView != null) {
                mPreviewView.setDynamicFontSize(enabled);
            }
            return updatePreviewAndStyling(true);
        });
    }

    private void wireFontSizePreference() {
        SeekBarPreference fontSizePref = findPreference("extra-keys-font-size");
        if (fontSizePref == null) {
            return;
        }
        fontSizePref.setPersistent(false);
        fontSizePref.setValue(mPrefs.getExtraKeysFontSize());
        fontSizePref.setOnPreferenceChangeListener((preference, newValue) -> {
            int size = (Integer) newValue;
            mPrefs.setExtraKeysFontSize(size);
            if (mPreviewView != null) {
                mPreviewView.setBaseFontSizeSp(size);
            }
            TermuxActivity.updateTermuxActivityStyling(requireContext(), true);
            return true;
        });
    }

    private void wireEdgeIndicatorsPreference() {
        SwitchPreferenceCompat edgePref = findPreference("extra-keys-edge-indicators");
        if (edgePref == null) {
            return;
        }
        edgePref.setOnPreferenceChangeListener((preference, newValue) -> {
            boolean enabled = (Boolean) newValue;
            if (mPreviewView != null) {
                mPreviewView.setRuntimeEdgeIndicatorsEnabled(enabled);
            }
            return updatePreviewAndStyling(true);
        });
    }

    private void wireCompactLandscapePreference() {
        SwitchPreferenceCompat compactPref =
            findPreference(TermuxPreferenceConstants.TERMUX_APP.KEY_EXTRA_KEYS_COMPACT_LANDSCAPE);
        if (compactPref == null) {
            return;
        }
        // Default is device-dependent (phones on, tablets off) and app:defaultValue cannot
        // express it — seed from the same getter the panel uses, or a phone shows the switch
        // off while its panel folds. Stored value wins after the first write.
        compactPref.setChecked(mPrefs.isExtraKeysCompactLandscapeEnabled(requireContext()));

        compactPref.setOnPreferenceChangeListener((preference, newValue) -> {
            mPrefs.setExtraKeysCompactLandscapeEnabled((Boolean) newValue);
            // Nothing on this screen shows the fold — just save and push the preference to the
            // live panel via a styling reload.
            TermuxActivity.updateTermuxActivityStyling(requireContext(), false);
            return true;
        });
    }

    private void wireCompactModePreference() {
        ListPreference compactModePref =
            findPreference(TermuxPreferenceConstants.TERMUX_APP.KEY_EXTRA_KEYS_COMPACT_MODE);
        if (compactModePref == null) {
            return;
        }
        compactModePref.setOnPreferenceChangeListener((preference, newValue) -> {
            mPrefs.setExtraKeysCompactMode((String) newValue);
            TermuxActivity.updateTermuxActivityStyling(requireContext(), false);
            return true;
        });
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        if (getListView() != null) {
            getListView().post(() -> {
                if (mPreviewView == null) {
                    initPreview();
                }
            });
        }

        getChildFragmentManager().setFragmentResultListener(
            SignalPickerDialogFragment.REQUEST_KEY,
            getViewLifecycleOwner(),
            (requestKey, result) -> handleSignalPickerResult(result)
        );
    }

    @Override
    public void onResume() {
        super.onResume();
        if (mPreviewView == null) {
            initPreview();
        }
    }

    private void initPreview() {
        View root = getView();
        if (root == null) {
            return;
        }
        mPreviewView = root.findViewById(R.id.extra_keys_editor_preview);
        if (mPreviewView == null) {
            return;
        }
        mPreviewView.setEditorGestureListener(mEditorGestureListener);
        mPreviewView.setEditorMoveListener(mEditorMoveListener);
        mPreviewView.setEditorLongPressListener(mEditorLongPressListener);
        applyEditorMode();

        View assignBtn = root.findViewById(R.id.mode_assign_btn);
        View moveBtn = root.findViewById(R.id.mode_move_btn);
        if (assignBtn != null && moveBtn != null) {
            assignBtn.setOnClickListener(v -> {
                if (mCurrentMode == ExtraKeysView.EditorMode.ASSIGN) {
                    return;
                }
                mCurrentMode = ExtraKeysView.EditorMode.ASSIGN;
                refreshModeUi();
            });
            moveBtn.setOnClickListener(v -> {
                if (mCurrentMode == ExtraKeysView.EditorMode.MOVE) {
                    return;
                }
                mCurrentMode = ExtraKeysView.EditorMode.MOVE;
                refreshModeUi();
            });
            updateModeButtons();
        }

        mHintTextView = root.findViewById(R.id.extra_keys_editor_hint_text);
        updateHintText();

        wireProfileSelector(root);

        rebuildPreview();
    }

    private void wireProfileSelector(@NonNull View root) {
        mProfileController = new ExtraKeysProfileController(requireContext(), root, mPrefs,
            new ExtraKeysProfileController.Host() {
                @Override
                public boolean isAdded() {
                    return ExtraKeysEditorFragment.this.isAdded();
                }

                @Override
                public void applyProfileLayout(@Nullable String layoutJson) {
                    loadLayoutIntoGrid(layoutJson);
                    rebuildPreview();
                }

                @Override
                public void requestSave() {
                    save();
                }

                @Override
                public void startActivityForResult(@NonNull Intent intent, int requestCode) {
                    ExtraKeysEditorFragment.this.startActivityForResult(intent, requestCode);
                }
            });
    }

    @Override
    public void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (mProfileController != null) {
            mProfileController.handleActivityResult(requestCode, resultCode, data);
        }
    }

    @Override
    public void onDestroy() {
        if (mProfileController != null) {
            mProfileController.onDestroy();
        }
        super.onDestroy();
    }

    private void applyEditorMode() {
        if (mPreviewView != null) {
            mPreviewView.setEditorMode(mCurrentMode);
        }
    }

    /** Rebuild the preview and reload the live extra-keys panel styling. */
    private boolean updatePreviewAndStyling(boolean recreateActivity) {
        rebuildPreview();
        TermuxActivity.updateTermuxActivityStyling(requireContext(), recreateActivity);
        return true;
    }

    /** Push the current editor mode to the preview, mode buttons and hint text. */
    private void refreshModeUi() {
        applyEditorMode();
        updateModeButtons();
        updateHintText();
    }

    private void updateModeButtons() {
        View root = getView();
        if (root == null) {
            return;
        }
        View assignBtn = root.findViewById(R.id.mode_assign_btn);
        View moveBtn = root.findViewById(R.id.mode_move_btn);
        if (assignBtn == null || moveBtn == null) {
            return;
        }
        boolean isAssign = mCurrentMode == ExtraKeysView.EditorMode.ASSIGN;
        assignBtn.setAlpha(isAssign ? 1.0f : 0.4f);
        moveBtn.setAlpha(isAssign ? 0.4f : 1.0f);
    }

    private void updateHintText() {
        if (mHintTextView == null) {
            return;
        }
        mHintTextView.setText(mCurrentMode == ExtraKeysView.EditorMode.MOVE
            ? R.string.extra_keys_editor_hint_move
            : R.string.extra_keys_editor_hint);
    }

    private final ExtraKeysView.EditorGestureListener mEditorGestureListener =
        new ExtraKeysView.EditorGestureListener() {
            @Override
            public void onKeyTap(View button, int row, int col) {
                openSignalPicker(row, col, DIR_TAP);
            }

            @Override
            public void onKeySwipe(View button, int row, int col,
                                   ExtraKeysView.SwipeDirection direction) {
                int dir;
                switch (direction) {
                    case UP: dir = DIR_UP;
                        break;
                    case DOWN: dir = DIR_DOWN;
                        break;
                    case LEFT: dir = DIR_LEFT;
                        break;
                    case RIGHT: dir = DIR_RIGHT;
                        break;
                    default: return;
                }
                openSignalPicker(row, col, dir);
            }
        };

    private final ExtraKeysView.EditorLongPressListener mEditorLongPressListener =
        (button, row, col) -> openLabelDialog(row, col);

    private final ExtraKeysView.EditorMoveListener mEditorMoveListener =
        (fromRow, fromCol, toRow, toCol) -> {
            // Tag coordinates are relative to visible grid (0..mRows-1, 0..mCols-1). B7: validate
            // against the backing array bounds before indexing — mGrid is fully populated in
            // loadLayoutIntoGrid(), so the old `src == null` guard was dead code and never protected
            // against an out-of-range coordinate.
            int vr = visibleRowStart();
            int vc = visibleColStart();
            if (fromRow < 0 || fromCol < 0 || toRow < 0 || toCol < 0
                    || vr + fromRow >= MAX_ROWS || vc + fromCol >= MAX_COLS
                    || vr + toRow >= MAX_ROWS || vc + toCol >= MAX_COLS) {
                return;
            }
            KeyCell src = mGrid[vr + fromRow][vc + fromCol];
            KeyCell dst = mGrid[vr + toRow][vc + toCol];

            List<String> tmpTap = src.tap;
            List<String> tmpSwipeUp = src.swipeUp;
            List<String> tmpSwipeDown = src.swipeDown;
            List<String> tmpSwipeLeft = src.swipeLeft;
            List<String> tmpSwipeRight = src.swipeRight;
            String tmpDisplay = src.display;

            src.tap = dst.tap;
            src.swipeUp = dst.swipeUp;
            src.swipeDown = dst.swipeDown;
            src.swipeLeft = dst.swipeLeft;
            src.swipeRight = dst.swipeRight;
            src.display = dst.display;

            dst.tap = tmpTap;
            dst.swipeUp = tmpSwipeUp;
            dst.swipeDown = tmpSwipeDown;
            dst.swipeLeft = tmpSwipeLeft;
            dst.swipeRight = tmpSwipeRight;
            dst.display = tmpDisplay;

            save(rebuildPreview());
        };

    private String rebuildPreview() {
        if (mPreviewView == null) {
            return null;
        }

        final String style = resolvePreviewStyle();
        mDisplayMap = ExtraKeysInfo.getCharDisplayMapForStyle(style);

        final String json = buildJsonMatrixOrNull();
        if (json == null) {
            return null;
        }
        final ExtraKeysInfo info = parseExtraKeysInfoOrNull(json, style);
        if (info == null) {
            return null;
        }

        applyPreviewAppearance();
        ensurePreviewColors();
        applyPreviewColors();
        mPreviewView.setRepetitiveKeys(ExtraKeysConstants.primaryRepetitiveKeys);

        final float rowHeightPx = resolveRowHeightPx();
        mPreviewView.reload(info, rowHeightPx);
        mPreviewView.setButtonColors(mPreviewColors.buttonText, mPreviewColors.buttonText,
            mPreviewColors.buttonBg, mPreviewColors.buttonActiveBg);

        applyCellTags();
        applyPreviewHeight(rowHeightPx);
        mPreviewView.requestLayout();
        return json;
    }

    @NonNull
    private String resolvePreviewStyle() {
        String style = mPrefs.getExtraKeysStyle();
        return style != null ? style : "default";
    }

    @Nullable
    private String buildJsonMatrixOrNull() {
        try {
            return buildJsonMatrix();
        } catch (JSONException e) {
            Log.e(TAG, "Failed to build extra-keys JSON matrix", e);
            return null;
        }
    }

    @Nullable
    private ExtraKeysInfo parseExtraKeysInfoOrNull(@NonNull String json, @NonNull String style) {
        try {
            return new ExtraKeysInfo(json, style, ExtraKeysConstants.CONTROL_CHARS_ALIASES);
        } catch (JSONException e) {
            Log.e(TAG, "Failed to parse extra-keys JSON", e);
            return null;
        }
    }

    private void applyPreviewAppearance() {
        mPreviewView.setButtonTextAllCaps(mPrefs.shouldExtraKeysTextBeAllCaps());
        mPreviewView.setDynamicFontSize(mPrefs.isExtraKeysDynamicFontSizeEnabled(requireContext()));
        mPreviewView.setBaseFontSizeSp(mPrefs.getExtraKeysFontSize());
        mPreviewView.setButtonMargins(mPrefs.getExtraKeysButtonMargin());
        mPreviewView.setSpecialButtonMode("hold".equals(mPrefs.getExtraKeysSpecialButtonMode())
            ? ExtraKeysView.SpecialButtonMode.HOLD
            : ExtraKeysView.SpecialButtonMode.STICKY);
    }

    private void ensurePreviewColors() {
        // C5: derive once and cache for the fragment's lifetime.
        if (mPreviewColors == null) {
            mPreviewColors = ExtraKeysPreviewColors.resolve(requireContext(), mPrefs);
        }
    }

    private void applyPreviewColors() {
        mPreviewView.setEditorEdgeColor(mPreviewColors.edgeGray);
        mPreviewView.setBackgroundColor(mPreviewColors.schemeBg);
    }

    private float resolveRowHeightPx() {
        float scale = 1.0f;
        try {
            scale = mPrefs.getTerminalToolbarHeightScaleFactor();
        } catch (Exception e) {
            Log.e(TAG, "Failed to get toolbar height scale", e);
        }
        return 37.5f * getResources().getDisplayMetrics().density * scale;
    }

    private void applyCellTags() {
        // B7: derive row/col from a button counter, NOT the raw child index. The loop above skips
        // non-button children, so using `i` would shift every coordinate once any non-button
        // child is present, corrupting onCellMove/onKeyTap/onKeySwipe target cells.
        int childCount = mPreviewView.getChildCount();
        int btnIndex = 0;
        for (int i = 0; i < childCount; i++) {
            View child = mPreviewView.getChildAt(i);
            if (!mPreviewView.isExtraKeyButton(child)) {
                continue;
            }
            int row = btnIndex / mCols;
            int col = btnIndex % mCols;
            KeyCell cell = mGrid[visibleRowStart() + row][visibleColStart() + col];
            int flags = (cell.swipeUp.isEmpty() ? 0 : 1)
                      | (cell.swipeDown.isEmpty() ? 0 : 2)
                      | (cell.swipeLeft.isEmpty() ? 0 : 4)
                      | (cell.swipeRight.isEmpty() ? 0 : 8);
            child.setTag(new int[]{row, col, flags});
            btnIndex++;
        }
    }

    private void applyPreviewHeight(float rowHeightPx) {
        mPreviewView.setPanelHeightPx(Math.round(rowHeightPx * mRows));
    }

    private void loadCurrentExtraKeys() {
        loadLayoutIntoGrid(mPrefs.getExtraKeys());
    }

    /** Loads the given JSON layout into mGrid (null/empty → default). */
    private void loadLayoutIntoGrid(@Nullable String layoutJson) {
        final String style = resolvePreviewStyle();
        mDisplayMap = ExtraKeysInfo.getCharDisplayMapForStyle(style);

        allocateGrid();

        final String current = resolveLayoutJson(layoutJson);
        final ExtraKeysInfo info = parseExtraKeysInfoOrNull(current, style);
        if (info == null) {
            mRows = 2;
            mCols = 5;
            syncRowColSeekbars();
            return;
        }

        final ExtraKeyButton[][] matrix = info.getMatrix();
        final int loadedRows = Math.max(1, Math.min(matrix.length, 4));
        final int loadedCols = computeLoadedCols(matrix);
        // Load data into bottom-right corner of the fixed grid
        final int gridStartRow = MAX_ROWS - loadedRows;
        final int gridStartCol = MAX_COLS - loadedCols;
        copyMatrixToGrid(matrix, loadedRows, loadedCols, gridStartRow, gridStartCol);
        applyCustomLabels(current, loadedRows, loadedCols, gridStartRow, gridStartCol);

        mRows = loadedRows;
        mCols = loadedCols;

        syncRowColSeekbars();
    }

    private void allocateGrid() {
        // Always allocate full-size grid so data is never lost on resize
        mGrid = new KeyCell[MAX_ROWS][MAX_COLS];
        for (int r = 0; r < MAX_ROWS; r++) {
            for (int c = 0; c < MAX_COLS; c++) {
                mGrid[r][c] = new KeyCell();
            }
        }
    }

    @NonNull
    private static String resolveLayoutJson(@Nullable String layoutJson) {
        return layoutJson == null || layoutJson.isEmpty()
                ? TermuxPropertyConstants.DEFAULT_IVALUE_EXTRA_KEYS : layoutJson;
    }

    private static int computeLoadedCols(@NonNull ExtraKeyButton[][] matrix) {
        int loadedCols = 1;
        for (ExtraKeyButton[] rowArr : matrix) {
            if (rowArr != null && rowArr.length > loadedCols) {
                loadedCols = rowArr.length;
            }
        }
        return Math.max(1, Math.min(loadedCols, 10));
    }

    private void copyMatrixToGrid(@NonNull ExtraKeyButton[][] matrix, int loadedRows,
                                  int loadedCols, int gridStartRow, int gridStartCol) {
        for (int r = 0; r < loadedRows; r++) {
            for (int c = 0; c < loadedCols; c++) {
                KeyCell cell = mGrid[gridStartRow + r][gridStartCol + c];
                if (r < matrix.length && matrix[r] != null && c < matrix[r].length
                        && matrix[r][c] != null) {
                    ExtraKeyButton btn = matrix[r][c];
                    setCellBinding(cell.tap, btn);
                    setCellBinding(cell.swipeUp, btn.getSwipeUp());
                    setCellBinding(cell.swipeDown, btn.getSwipeDown());
                    setCellBinding(cell.swipeLeft, btn.getSwipeLeft());
                    setCellBinding(cell.swipeRight, btn.getSwipeRight());
                }
            }
        }
    }

    private void applyCustomLabels(@NonNull String current, int loadedRows, int loadedCols,
                                   int gridStartRow, int gridStartCol) {
        // Explicit {display: ...} is only meaningful when it was authored manually. The OLD editor
        // wrote auto-composed displays for macros; such entries must NOT fill the custom label, so
        // ignore any display that equals the legacy composition of the main action.
        try {
            JSONArray layoutArr = new JSONArray(current);
            for (int r = 0; r < loadedRows && r < layoutArr.length(); r++) {
                Object line = layoutArr.opt(r);
                if (line instanceof JSONArray) {
                    applyRowCustomLabels((JSONArray) line, r, loadedCols, gridStartRow,
                            gridStartCol);
                }
            }
        } catch (JSONException e) {
            Log.e(TAG, "Failed to parse custom labels", e);
        }
    }

    private void applyRowCustomLabels(@NonNull JSONArray rowArr, int r, int loadedCols,
                                      int gridStartRow, int gridStartCol) {
        for (int c = 0; c < loadedCols && c < rowArr.length(); c++) {
            Object cellObj = rowArr.opt(c);
            if (cellObj instanceof JSONObject) {
                applyCellCustomLabel((JSONObject) cellObj, r, c, gridStartRow, gridStartCol);
            }
        }
    }

    private void applyCellCustomLabel(@NonNull JSONObject obj, int r, int c, int gridStartRow,
                                      int gridStartCol) {
        if (!obj.has(ExtraKeyButton.KEY_DISPLAY_NAME)) {
            return;
        }
        String d = obj.optString(ExtraKeyButton.KEY_DISPLAY_NAME, "");
        KeyCell cell = mGrid[gridStartRow + r][gridStartCol + c];
        String legacyAuto = SignalPickerDialogFragment.computeDisplay(cell.tap, mDisplayMap);
        if (!d.isEmpty() && !d.equals(legacyAuto)) {
            cell.display = d;
        }
    }

    /**
     * Fills {@code target} with the signal tokens of {@code btn}. A single literal key (which may
     * itself contain spaces, e.g. a custom binding "ls -la") becomes one token; a macro becomes its
     * space-separated tokens (e.g. "CTRL c" → ["CTRL", "c"]). A {@code null} or empty button fills
     * an empty list.
     */
    private void setCellBinding(List<String> target, @Nullable ExtraKeyButton btn) {
        target.clear();
        if (btn == null) {
            return;
        }
        String key = btn.getKey();
        if (key == null || key.isEmpty()) {
            return;
        }
        if (btn.isMacro()) {
            // Tokens as parsed by ExtraKeyButton: a quoted literal such as "ls -la" is
            // already reassembled into a single token with its spaces intact.
            for (String token : btn.getParsedTokens()) {
                if (!token.isEmpty()) {
                    target.add(token);
                }
            }
        } else {
            target.add(key);
        }
    }

    private void syncRowColSeekbars() {
        SeekBarPreference colsPref = findPreference("extra_keys_editor_columns");
        if (colsPref != null) {
            colsPref.setValue(mCols);
        }
        SeekBarPreference rowsPref = findPreference("extra_keys_editor_rows");
        if (rowsPref != null) {
            rowsPref.setValue(mRows);
        }
    }

    private String buildJsonMatrix() throws JSONException {
        JSONArray matrix = new JSONArray();
        int vr = visibleRowStart();
        int vc = visibleColStart();
        for (int r = 0; r < mRows; r++) {
            JSONArray row = new JSONArray();
            for (int c = 0; c < mCols; c++) {
                KeyCell cell = mGrid[vr + r][vc + c];

                String tapValue = SignalPickerDialogFragment.joinBinding(cell.tap);
                String swipeUpValue = SignalPickerDialogFragment.joinBinding(cell.swipeUp);
                String swipeDownValue = SignalPickerDialogFragment.joinBinding(cell.swipeDown);
                String swipeLeftValue = SignalPickerDialogFragment.joinBinding(cell.swipeLeft);
                String swipeRightValue = SignalPickerDialogFragment.joinBinding(cell.swipeRight);

                if (allSignalsEmpty(tapValue, swipeUpValue, swipeDownValue,
                        swipeLeftValue, swipeRightValue)) {
                    row.put("");
                    continue;
                }

                JSONObject obj = new JSONObject();
                if (!tapValue.isEmpty()) {
                    // A single token (even with spaces) is a literal key; multiple tokens form a macro.
                    putSignal(obj, ExtraKeyButton.KEY_KEY_NAME, tapValue, cell.tap);
                    // Custom label overrides the auto-composed display of the main action.
                    if (!cell.display.isEmpty()) {
                        obj.put(ExtraKeyButton.KEY_DISPLAY_NAME, cell.display);
                    }
                }
                putSwipe(obj, ExtraKeyButton.KEY_SWIPE_UP, swipeUpValue, cell.swipeUp);
                putSwipe(obj, ExtraKeyButton.KEY_SWIPE_DOWN, swipeDownValue, cell.swipeDown);
                putSwipe(obj, ExtraKeyButton.KEY_SWIPE_LEFT, swipeLeftValue, cell.swipeLeft);
                putSwipe(obj, ExtraKeyButton.KEY_SWIPE_RIGHT, swipeRightValue, cell.swipeRight);

                if (!swipeUpValue.isEmpty()) {
                    putSwipe(obj, ExtraKeyButton.KEY_POPUP, swipeUpValue, cell.swipeUp);
                }

                row.put(obj);
            }
            matrix.put(row);
        }
        return matrix.toString();
    }

    private void putSignal(JSONObject obj, String key, String value, List<String> signals) throws JSONException {
        if (value == null || value.isEmpty()) {
            return;
        }
        if (isMacro(signals)) {
            // Auto-composition with "+" between macro elements. The label stays
            // separate and empty — on load this display is recognized as auto
            // (see loadLayoutIntoGrid) and does not fill in the label field.
            putMacroFields(obj, value, signals);
        } else {
            // Single literal key — may contain spaces, which are preserved verbatim
            // (e.g. custom text "ls -la" is sent as the literal text "ls -la").
            obj.put(key, value);
        }
    }

    private static boolean allSignalsEmpty(String tap, String up, String down,
                                           String left, String right) {
        return tap.isEmpty() && up.isEmpty() && down.isEmpty()
                && left.isEmpty() && right.isEmpty();
    }

    private void putSwipe(JSONObject obj, String jsonKey, String value, List<String> signals) throws JSONException {
        if (value == null || value.isEmpty()) {
            return;
        }
        if (isMacro(signals)) {
            JSONObject swipeObj = new JSONObject();
            putMacroFields(swipeObj, value, signals);
            obj.put(jsonKey, swipeObj);
        } else {
            obj.put(jsonKey, value);
        }
    }

    private static boolean isMacro(List<String> signals) {
        return signals != null && signals.size() > 1;
    }

    private void putMacroFields(JSONObject target, String value, List<String> signals) throws JSONException {
        target.put(ExtraKeyButton.KEY_MACRO, value);
        target.put(ExtraKeyButton.KEY_DISPLAY_NAME,
            SignalPickerDialogFragment.computeDisplay(signals, mDisplayMap));
    }

    private void openSignalPicker(int row, int col, int direction) {
        KeyCell cell = mGrid[visibleRowStart() + row][visibleColStart() + col];
        ArrayList<String> currentSignals;
        SignalPickerDialogFragment.BindTarget target;

        switch (direction) {
            case DIR_TAP:
                currentSignals = new ArrayList<>(cell.tap);
                target = SignalPickerDialogFragment.BindTarget.TAP;
                break;
            case DIR_UP:
                currentSignals = new ArrayList<>(cell.swipeUp);
                target = SignalPickerDialogFragment.BindTarget.SWIPE_UP;
                break;
            case DIR_DOWN:
                currentSignals = new ArrayList<>(cell.swipeDown);
                target = SignalPickerDialogFragment.BindTarget.SWIPE_DOWN;
                break;
            case DIR_LEFT:
                currentSignals = new ArrayList<>(cell.swipeLeft);
                target = SignalPickerDialogFragment.BindTarget.SWIPE_LEFT;
                break;
            case DIR_RIGHT:
                currentSignals = new ArrayList<>(cell.swipeRight);
                target = SignalPickerDialogFragment.BindTarget.SWIPE_RIGHT;
                break;
            default:
                return;
        }

        SignalPickerDialogFragment fragment = SignalPickerDialogFragment.newInstance(row, col, target, currentSignals);
        fragment.show(getChildFragmentManager(), "signal_picker");
    }

    /** Dialog for setting a key label. Empty field = auto-generated from the main action. */
    private void openLabelDialog(int row, int col) {
        KeyCell cell = mGrid[visibleRowStart() + row][visibleColStart() + col];
        // The hint previews what the button will show if the label is left empty:
        // the main action. A single literal key (even with spaces, e.g. "ls -la") is shown
        // verbatim; a macro is shown with its "+"-joined auto-composition. It must NOT come
        // from previewBtn.getDisplay(), which already reflects the current custom label and
        // would leak that label back into the hint after the field contents are deleted.
        final String hint = cell.tap.size() == 1 ? cell.tap.get(0) : SignalPickerDialogFragment.computeDisplay(cell.tap, mDisplayMap);
        SignalPickerDialogFragment.showLabelDialog(requireContext(), cell.display, hint, label -> {
            cell.display = label;
            save(rebuildPreview());
        });
    }

    private void handleSignalPickerResult(@NonNull Bundle result) {
        int row = result.getInt(SignalPickerDialogFragment.RESULT_ROW, -1);
        int col = result.getInt(SignalPickerDialogFragment.RESULT_COL, -1);
        String targetStr = result.getString(SignalPickerDialogFragment.RESULT_TARGET, null);
        ArrayList<String> signals = result.getStringArrayList(SignalPickerDialogFragment.RESULT_SIGNALS);

        if (row < 0 || col < 0 || row >= mRows || col >= mCols) {
            return;
        }
        if (targetStr == null || signals == null) {
            return;
        }

        SignalPickerDialogFragment.BindTarget target;
        try {
            target = SignalPickerDialogFragment.BindTarget.valueOf(targetStr);
        } catch (IllegalArgumentException e) {
            return;
        }

        KeyCell cell = mGrid[visibleRowStart() + row][visibleColStart() + col];
        applyTargetSignals(cell, target, new ArrayList<>(signals));

        save(rebuildPreview());
    }

    private static void applyTargetSignals(@NonNull KeyCell cell,
                                            @NonNull SignalPickerDialogFragment.BindTarget target,
                                            @NonNull ArrayList<String> newSignals) {
        switch (target) {
            case TAP:
                cell.tap = newSignals;
                break;
            case SWIPE_UP:
                cell.swipeUp = newSignals;
                break;
            case SWIPE_DOWN:
                cell.swipeDown = newSignals;
                break;
            case SWIPE_LEFT:
                cell.swipeLeft = newSignals;
                break;
            case SWIPE_RIGHT:
                cell.swipeRight = newSignals;
                break;
            default:
                break;
        }
    }

    private void save() {
        save(null);
    }

    /**
     * Persist the current editor grid.
     *
     * @param prebuiltJson JSON already produced by {@link #buildJsonMatrix()} (e.g. from
     *                     {@link #rebuildPreview()}), or {@code null} to build here — avoids a
     *                     second parse (C6).
     */
    private void save(@Nullable String prebuiltJson) {
        String json = prebuiltJson;
        if (json == null) {
            try {
                json = buildJsonMatrix();
            } catch (JSONException e) {
                Log.e(TAG, "Failed to build extra-keys JSON matrix in save", e);
                return;
            }
        }

        if (mProfileController != null && mProfileController.hasSelectedProfile()) {
            // Named profile → its slot in extra-keys-session
            mProfileController.saveSelectedProfile(json);
        } else {
            // Default profile → extra-keys
            mPrefs.setExtraKeys(json);
        }
        // C7: a layout change does not alter the theme or night mode, so a full Activity recreate is
        // unnecessary — reloadActivityStyling(false) is enough and avoids losing editor state.
        TermuxActivity.updateTermuxActivityStyling(requireContext(), false);
    }

    public ExtraKeysEditorFragment() {}
}
