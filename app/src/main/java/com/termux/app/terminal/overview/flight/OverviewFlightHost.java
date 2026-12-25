package com.termux.app.terminal.overview.flight;

import android.content.Context;
import android.content.res.Resources;
import android.widget.FrameLayout;
import android.widget.ImageButton;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.app.terminal.overview.SessionOverviewCardView;

import java.util.List;

/** Host services shared by the overview add-flight controllers. */
public interface OverviewFlightHost {
    boolean isShowing();

    boolean isAtSessionLimit();

    @Nullable
    ImageButton addButton();

    @Nullable
    FrameLayout overlay();

    @NonNull
    Resources resources();

    boolean isCachedSchemeLight();

    int floatingButtonFill();

    int floatingButtonStroke();

    @NonNull
    Context context();

    @NonNull
    List<SessionOverviewCardView.Card> cards();

    void finishCardAppearance(@NonNull SessionOverviewCardView.Card card);

    void applyOverviewBackgroundAfterReveal();

    void scheduleAllPreviews();

    void showAddButton();

    void hideAddButton();

    void cancelHideAddButton();

    void resetAddButton();

    void resetAddButtonHover();
}
