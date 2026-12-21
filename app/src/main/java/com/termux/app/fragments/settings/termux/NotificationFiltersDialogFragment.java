package com.termux.app.fragments.settings.termux;

import android.content.Context;
import android.content.DialogInterface;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.RadioButton;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.R;
import com.termux.app.notification.NotificationPrefixFilter;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;

import java.util.List;

/**
 * Lists the prefix rules that suppress terminal notifications and edits one rule. Adding,
 * changing or deleting a rule saves it immediately.
 */
@Keep
public class NotificationFiltersDialogFragment extends PrefixFilterListDialogFragment<NotificationPrefixFilter> {

    public static final String TAG = "notification_filters";

    @Override
    protected int emptyTextRes() {
        return R.string.termux_notification_filters_empty;
    }

    @Override
    protected int dialogTitleRes() {
        return R.string.termux_notification_filters_dialog_title;
    }

    @Override
    protected int addButtonRes() {
        return R.string.termux_notification_filter_add;
    }

    @Override
    protected int closeButtonRes() {
        return R.string.termux_notification_filters_close;
    }

    @NonNull
    @Override
    protected List<NotificationPrefixFilter> loadFilters(@NonNull TermuxAppSharedPreferences prefs) {
        return NotificationPrefixFilter.parse(prefs.getNotificationPrefixFilters(false));
    }

    @Override
    protected void persistFilters(@NonNull TermuxAppSharedPreferences prefs,
                                  @NonNull List<NotificationPrefixFilter> filters) {
        prefs.setNotificationPrefixFilters(NotificationPrefixFilter.serialize(filters));
    }

    @NonNull
    @Override
    protected String prefixOf(@NonNull NotificationPrefixFilter filter) {
        return filter.getPrefix();
    }

    @NonNull
    @Override
    protected CharSequence modeSummary(@NonNull NotificationPrefixFilter filter) {
        int modeRes = filter.getMode() == NotificationPrefixFilter.Mode.TITLE
            ? R.string.termux_notification_filter_mode_title
            : R.string.termux_notification_filter_mode_body;
        return getString(modeRes);
    }

    private static void prefillFilter(NotificationPrefixFilter current, RadioButton titleMode,
                                      RadioButton bodyMode, EditText prefixInput) {
        if (current == null) {
            titleMode.setChecked(true);
            return;
        }
        if (current.getMode() == NotificationPrefixFilter.Mode.BODY) {
            bodyMode.setChecked(true);
        } else {
            titleMode.setChecked(true);
        }
        prefixInput.setText(current.getPrefix());
        prefixInput.setSelection(prefixInput.length());
    }

    @Override
    protected void openFilterDialog(int position) {
        boolean editing = position >= 0 && position < mFilters.size();
        NotificationPrefixFilter current = editing ? mFilters.get(position) : null;

        Context context = requireContext();
        View view = getLayoutInflater().inflate(R.layout.dialog_notification_filter, null);
        RadioButton titleMode = view.findViewById(R.id.notification_filter_mode_title);
        RadioButton bodyMode = view.findViewById(R.id.notification_filter_mode_body);
        EditText prefixInput = view.findViewById(R.id.notification_filter_prefix);

        prefillFilter(current, titleMode, bodyMode, prefixInput);

        AlertDialog dialog = new MaterialAlertDialogBuilder(context,
            R.style.ThemeOverlay_TermuxActivity_Dialog)
            .setTitle(R.string.termux_notification_filter_dialog_title)
            .setView(view)
            .setPositiveButton(editing ? R.string.termux_notification_filter_save
                : R.string.termux_notification_filter_add, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create();

        dialog.setOnShowListener(d -> {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> {
                String prefix = prefixInput.getText().toString().trim();
                if (prefix.isEmpty()) {
                    prefixInput.setError(
                        getString(R.string.termux_notification_filter_prefix_required));
                    return;
                }

                NotificationPrefixFilter filter = new NotificationPrefixFilter(
                    bodyMode.isChecked() ? NotificationPrefixFilter.Mode.BODY
                        : NotificationPrefixFilter.Mode.TITLE,
                    prefix);
                int existing = mFilters.indexOf(filter);
                if (existing >= 0 && existing != position) {
                    prefixInput.setError(
                        getString(R.string.termux_notification_filter_duplicate));
                    return;
                }

                if (editing) {
                    mFilters.set(position, filter);
                } else {
                    mFilters.add(filter);
                }
                saveFilters();
                notifyFiltersChanged();
                dialog.dismiss();
            });

            prefixInput.requestFocus();
            dialog.getWindow().setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
                    | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            InputMethodManager imm =
                (InputMethodManager) context.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.showSoftInput(prefixInput, InputMethodManager.SHOW_IMPLICIT);
            }
        });

        dialog.show();
    }

    public NotificationFiltersDialogFragment() {}
}
