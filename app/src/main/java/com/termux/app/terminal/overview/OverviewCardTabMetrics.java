package com.termux.app.terminal.overview;

import android.content.res.Resources;
import android.graphics.Outline;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.app.terminal.shared.TabStripMetrics;
import com.termux.app.terminal.shared.TextFade;
import com.termux.terminal.TerminalSession;

/**
 * Applies the strip tab's measured geometry to an overview card.
 *
 * <p>The card tab is the strip tab's destination, not a differently sized pill. Reusing the
 * strip's height, corner radius and line count keeps the opening flight from changing the tab's
 * shape and respects the single/double-line preference in the overview too.</p>
 */
public final class OverviewCardTabMetrics {

    public interface Host {
        @NonNull
        Resources resources();

        @Nullable
        TabStripMetrics.Ops tabs();
    }

    private final Host mHost;
    private int mTabCornerRadius;

    public OverviewCardTabMetrics(@NonNull Host host) {
        mHost = host;
    }

    /** Refresh the cached corner radius from the strip, or from the fallback resource. */
    public void reload() {
        final TabStripMetrics.Ops tabs = mHost.tabs();
        mTabCornerRadius = tabs != null
                ? tabs.getTabCornerRadiusPx()
                : mHost.resources().getDimensionPixelSize(R.dimen.terminal_tab_corner_radius);
    }

    public int tabCornerRadius() {
        return mTabCornerRadius;
    }

    /** Left inset of the card's command-status ink, matching the tab strip. */
    public int tabStatusInset(boolean running) {
        final TabStripMetrics.Ops tabs = mHost.tabs();
        if (tabs != null) {
            return running
                    ? tabs.getTabStatusInsetPx()
                    : tabs.getTabFinishedStatusInsetPx();
        }
        final Resources res = mHost.resources();
        final int size = res.getDimensionPixelSize(running
                ? R.dimen.terminal_tab_status_size
                : R.dimen.terminal_tab_status_finished_size);
        final int closeWidth = res.getDimensionPixelSize(R.dimen.terminal_tab_close_size);
        return res.getDimensionPixelSize(R.dimen.terminal_tab_padding_end)
                + Math.max(0, closeWidth - size) / 2;
    }

    /** Radius of the card's command-status ink, matching the tab strip. */
    public int tabStatusRadius(boolean running) {
        final TabStripMetrics.Ops tabs = mHost.tabs();
        if (tabs != null) {
            return running
                    ? tabs.getTabStatusRadiusPx()
                    : tabs.getTabFinishedStatusRadiusPx();
        }
        final int size = mHost.resources().getDimensionPixelSize(running
                ? R.dimen.terminal_tab_status_size
                : R.dimen.terminal_tab_status_finished_size);
        return Math.max(1, size / 2);
    }

    public void apply(@NonNull SessionOverviewCardView.Card card) {
        final Resources res = mHost.resources();
        final TabStripMetrics.Ops tabs = mHost.tabs();
        final int height = tabs != null
                ? tabs.getTabHeightPx()
                : res.getDimensionPixelSize(R.dimen.session_overview_tab_height);
        // getTabCornerRadiusPx() already applies the height clamp, so the tab pill and the card
        // share one source of truth for both the single-line and two-line modes.
        final int cornerRadius = tabs != null
                ? tabs.getTabCornerRadiusPx()
                : Math.round(TabStripMetrics.effectiveTabCornerRadius(
                        res.getDimension(R.dimen.terminal_tab_corner_radius), height));
        final int maxLines = tabs != null ? tabs.getTabMaxLines() : 1;
        final int margin = res.getDimensionPixelSize(R.dimen.session_overview_tab_margin);
        final int padStart = res.getDimensionPixelSize(
                R.dimen.session_overview_tab_padding_horizontal);
        // The OSC 133 slot is added only while the session actually has a status. The dot is
        // centred in a close-width slot, so an active status keeps the same visible gap to the
        // card title as the cross glyph has on the selected strip tab.
        final int closeWidth = res.getDimensionPixelSize(R.dimen.terminal_tab_close_size);
        final int textSize = res.getDimensionPixelSize(
                R.dimen.terminal_tab_text_size);
        mTabCornerRadius = cornerRadius;
        // The card frames the pill rather than tracing its fill. Start from the strip's clamped
        // radius and add one named allowance for the card's inset outline, so the border, clip
        // and preview stay in step in both single-line and two-line modes.
        card.render.thumbnailCornerRadius = cornerRadius
                + res.getDimension(R.dimen.session_overview_card_corner_radius_extra);
        applyThumbnailCornerRadius(card);

        final ViewGroup.LayoutParams tabParams = card.views.tab.getLayoutParams();
        tabParams.height = height;
        if (tabParams instanceof ViewGroup.MarginLayoutParams) {
            final ViewGroup.MarginLayoutParams margins =
                    (ViewGroup.MarginLayoutParams) tabParams;
            margins.topMargin = margin;
            margins.bottomMargin = margin;
            // The pill is inset from the card's top, start and end by the same amount.
            margins.setMarginStart(margin);
            margins.setMarginEnd(margin);
        }
        card.views.tab.setLayoutParams(tabParams);
        applyTabStatusPadding(card);
        card.views.tab.setMaxLines(maxLines);
        // The overview never uses a platform ellipsis in either line-count mode.
        TextFade.applyFadeContract(card.views.tab);
        card.views.tab.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSize);
        card.views.tab.refreshTitle();

        final ViewGroup.MarginLayoutParams closeParams =
                (ViewGroup.MarginLayoutParams) card.views.close.getLayoutParams();
        closeParams.width = closeWidth;
        closeParams.height = height;
        closeParams.topMargin = margin;
        // Keep the same 8dp inner padding on the close side as the title has on the start side.
        closeParams.setMarginEnd(margin + padStart);
        card.views.close.setLayoutParams(closeParams);

        final ViewGroup.MarginLayoutParams statusParams =
                (ViewGroup.MarginLayoutParams) card.views.status.getLayoutParams();
        statusParams.topMargin = margin + height
                + res.getDimensionPixelSize(R.dimen.session_overview_program_status_gap);
        statusParams.setMarginStart(margin + padStart);
        statusParams.setMarginEnd(margin + padStart);
        card.views.status.setLayoutParams(statusParams);
        card.views.status.setTextSize(TypedValue.COMPLEX_UNIT_PX,
                res.getDimension(R.dimen.session_overview_program_status_text_size));
    }

    /**
     * Reserve the leading OSC 133 slot only while the card's session has a status. A shell
     * without integration reports {@code UNKNOWN}, so its card starts at the same inset as a
     * plain pill instead of carrying an empty status gutter.
     */
    public void applyTabStatusPadding(@NonNull SessionOverviewCardView.Card card) {
        final Resources res = mHost.resources();
        final int padStart = res.getDimensionPixelSize(
                R.dimen.session_overview_tab_padding_horizontal);
        final int padEnd = res.getDimensionPixelSize(R.dimen.session_overview_tab_padding_end);
        final int padVertical = res.getDimensionPixelSize(
                R.dimen.session_overview_tab_padding_vertical);
        final int closeWidth = res.getDimensionPixelSize(R.dimen.terminal_tab_close_size);
        // Use the running size, the largest status ink, so switching from the spinner to a
        // finished dot never changes the title start.
        final int statusSize = res.getDimensionPixelSize(R.dimen.terminal_tab_status_size);
        final int statusSlot = statusSize
                + res.getDimensionPixelSize(R.dimen.terminal_tab_status_gap)
                + Math.max(0, closeWidth - statusSize) / 2;
        final boolean statusVisible = hasCommandStatus(card.model.session);
        final int desiredPadStart = padStart + (statusVisible ? statusSlot : 0);
        if (card.render.tabPaddingStart == desiredPadStart) {
            return;
        }
        card.render.tabPaddingStart = desiredPadStart;
        card.views.tab.setPaddingRelative(desiredPadStart, padVertical, padEnd, padVertical);
        card.views.tab.refreshTitle();
    }

    /** True when the session has real OSC 133 ink to reserve room for. */
    public static boolean hasCommandStatus(@Nullable TerminalSession session) {
        return session != null
                && session.getGhosttyCommandStatusForDisplay()
                    != TerminalSession.GHOSTTY_COMMAND_STATUS_UNKNOWN;
    }

    /**
     * Round the preview and the outline with the compact tab's effective radius. The strip owns
     * the clamp to half the tab height, so the card consumes the same value instead of repeating
     * that calculation.
     */
    private void applyThumbnailCornerRadius(@NonNull SessionOverviewCardView.Card card) {
        final float radius = card.render.thumbnailCornerRadius;
        // The preview clips its bitmap to the rounded outline. The root keeps the same outline
        // for its hover shadow, but must not clip: the card border is drawn around the outside
        // of the preview, and a root clip would cut away its outer half.
        final ViewOutlineProvider outline = roundedOutline(new float[] {radius});
        card.views.preview.setOutlineProvider(outline);
        card.views.preview.setClipToOutline(true);
        card.views.root.setOutlineProvider(outline);
        card.views.root.setClipToOutline(false);
    }

    /**
     * Rounds a view to the radius stored in {@code radius}. The array is deliberate: the flight
     * updates the corner in place instead of allocating a provider every frame.
     */
    @NonNull
    public static ViewOutlineProvider roundedOutline(@NonNull float[] radius) {
        return new ViewOutlineProvider() {
            @Override
            public void getOutline(@NonNull View view, @NonNull Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(),
                        Math.max(0f, radius[0]));
            }
        };
    }
}
