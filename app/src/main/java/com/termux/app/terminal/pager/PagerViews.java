package com.termux.app.terminal.pager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.RecyclerView;
import androidx.viewpager2.widget.ViewPager2;

import com.termux.app.TermuxActivity;
import com.termux.view.TerminalView;

import java.util.function.Consumer;

/** Reads the pages of an activity's session pager without exposing its adapter wiring. */
public final class PagerViews {

    private PagerViews() {
    }

    /** Whether the pager exists and its adapter has at least one page. */
    public static boolean isReady(@Nullable ViewPager2 pager) {
        return pager != null && pager.getAdapter() != null
                && pager.getAdapter().getItemCount() > 0;
    }

    /**
     * Run {@code action} on the active terminal view, then on every page the adapter has bound,
     * skipping the active one (it was already handled).
     */
    public static void forEachBound(@NonNull TermuxActivity activity,
                                    @NonNull Consumer<TerminalView> action) {
        final TerminalView active = activity.getTerminalView();
        if (active != null) {
            action.accept(active);
        }

        final ViewPager2 pager = activity.getTerminalPager();
        if (pager == null) {
            return;
        }
        final RecyclerView.Adapter<?> adapter = pager.getAdapter();
        if (!(adapter instanceof TerminalPagerAdapter)) {
            return;
        }
        ((TerminalPagerAdapter) adapter).forEachPageTerminalView(view -> {
            if (view == active) {
                return;
            } // already handled above
            action.accept(view);
        });
    }

}
