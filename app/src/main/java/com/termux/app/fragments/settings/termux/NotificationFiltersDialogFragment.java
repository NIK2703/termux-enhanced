package com.termux.app.fragments.settings.termux;

import android.view.View;
import android.widget.EditText;
import android.widget.RadioButton;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;

import com.termux.R;
import com.termux.app.notification.NotificationPrefixFilter;

/**
 * Lists the prefix rules that suppress terminal notifications and edits one rule. Adding,
 * changing or deleting a rule saves it immediately.
 */
@Keep
public class NotificationFiltersDialogFragment extends PrefixFilterListDialogFragment<NotificationPrefixFilter> {

    public static final String TAG = "notification_filters";

    private static final DialogStrings STRINGS = new DialogStrings(
        R.string.termux_notification_filters_empty,
        R.string.termux_notification_filters_dialog_title,
        R.string.termux_notification_filter_add,
        R.string.termux_notification_filters_close,
        R.string.termux_notification_filter_dialog_title,
        R.string.termux_notification_filter_save,
        R.string.termux_notification_filter_prefix_required,
        R.string.termux_notification_filter_duplicate);

    public NotificationFiltersDialogFragment() {
        super(STRINGS,
            prefs -> NotificationPrefixFilter.parse(prefs.getNotificationPrefixFilters(false)),
            (prefs, filters) -> prefs.setNotificationPrefixFilters(
                NotificationPrefixFilter.serialize(filters)),
            NotificationPrefixFilter::getPrefix);
    }

    @NonNull
    @Override
    protected CharSequence modeSummary(@NonNull NotificationPrefixFilter filter) {
        int modeRes = filter.getMode() == NotificationPrefixFilter.Mode.TITLE
            ? R.string.termux_notification_filter_mode_title
            : R.string.termux_notification_filter_mode_body;
        return getString(modeRes);
    }

    private void prefillFilter(NotificationPrefixFilter current, RadioButton titleMode,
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
        setPrefixInput(prefixInput, current);
    }

    @Override
    protected void openFilterDialog(int position) {
        NotificationPrefixFilter current = filterAt(position);

        View view = getLayoutInflater().inflate(R.layout.dialog_notification_filter, null);
        RadioButton titleMode = view.findViewById(R.id.notification_filter_mode_title);
        RadioButton bodyMode = view.findViewById(R.id.notification_filter_mode_body);
        EditText prefixInput = view.findViewById(R.id.notification_filter_prefix);

        prefillFilter(current, titleMode, bodyMode, prefixInput);

        showFilterEditorDialog(position, view, prefixInput, prefix -> new NotificationPrefixFilter(
            bodyMode.isChecked() ? NotificationPrefixFilter.Mode.BODY
                : NotificationPrefixFilter.Mode.TITLE,
            prefix));
    }

}
