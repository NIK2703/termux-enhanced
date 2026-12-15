package com.termux.app.terminal.overview;

import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Resources;
import android.graphics.Color;
import android.os.Build;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import com.termux.R;
import com.termux.app.terminal.shared.FloatingShadow;
import com.termux.app.terminal.shared.ProgramStatusSummary;
import com.termux.app.terminal.shared.SessionAppearanceUtils;
import com.termux.app.terminal.shared.SessionTitleUtils;
import com.termux.app.terminal.shared.TabProgressDrawable;
import com.termux.app.terminal.ui.TermuxColorSchemeManager;
import com.termux.terminal.TerminalColors;
import com.termux.terminal.TerminalSession;

/**
 * Applies the resting card chrome and binds the compact tab to a session.
 *
 * <p>Cards carry no fill of their own: the terminal frame is the card, with the compact tab
 * floating over its top edge. The outline follows the floating controls' stroke and blends
 * towards the scheme text colour for the active terminal.</p>
 */
public final class OverviewCardBinder {

    public interface Host {
        @NonNull
        TermuxColorSchemeManager colors();

        @NonNull
        Context context();

        @NonNull
        String getString(int resId, Object... formatArgs);

        @NonNull
        Resources resources();

        boolean isSchemeLight();

        int floatingButtonStroke();

        int cardStrokeWidth();

        float activeTerminalHighlight();

        /** Window background for a session, including the effective transparency alpha. */
        int progressBaseColor(@Nullable TerminalSession session);
    }

    private static final int TAB_BACKGROUND_ALPHA = 0xCC;

    private final Host mHost;
    private final OverviewCardTabMetrics mTabMetrics;
    private int mCardStrokeColor;

    public OverviewCardBinder(@NonNull Host host, @NonNull OverviewCardTabMetrics tabMetrics) {
        mHost = host;
        mTabMetrics = tabMetrics;
    }

    /**
     * Give the card the same system shadow family as the floating terminal controls: four times
     * their elevation with its own alpha fraction. The colour follows the scheme so the shadow
     * stays visible on both light and dark terminals. Resting elevation is left at zero; only
     * {@link SessionOverviewCardView#setHoverHighlight(boolean)} raises it.
     */
    private void applyCardShadow(@NonNull SessionOverviewCardView.Card card) {
        final Resources res = mHost.resources();
        card.views.root.setHoverShadow(
                FloatingShadow.overviewCardElevationPx(res),
                FloatingShadow.overviewCardShadowColor(res, mHost.isSchemeLight()));
    }

    /**
     * Cards carry no fill of their own: the terminal frame is the card, with the compact tab
     * floating over its top edge. Removing the background and press ripple keeps the thumbnail
     * from pulsing under the tab when the card is tapped. The resting card outline uses the
     * floating controls' colour; the active terminal's card blends towards the current scheme's
     * text colour by the configured highlight strength, without a wider stroke. The thumbnail
     * itself casts no shadow.
     */
    public void applyCardAppearance(@NonNull SessionOverviewCardView.Card card) {
        card.views.root.setBackground(null);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            card.views.root.setForeground(null);
        }
        // mTabMetrics.apply() owns the preview clip and the root's rounded shadow outline. Keep
        // them: this method also runs when only the terminal background changes, and the preview
        // must stay rounded while the root stays unclipped so the outer stroke remains visible.
        // The thumbnail has no resting elevation: its chrome is the outline below. System
        // elevation is added only while the card is the hovered drop target (see
        // applyCardShadow()). The card stroke is intentionally thicker than the text-input
        // stroke; both sit over different content.
        applyCardShadow(card);
        mCardStrokeColor = mHost.floatingButtonStroke();
        applyCardBorder(card);
        // The flight animates the border's alpha instead of toggling it; outlineSuppressed is
        // only the resting state it returns to after the transition.
        card.views.root.setBorderSuppressed(false);
        card.views.root.setBorderAlpha(card.render.outlineSuppressed ? 0f : 1f);
        card.views.preview.setBackground(null);
    }

    /**
     * Colour of a card's outline. Every resting card keeps the translucent floating-controls
     * stroke; the active terminal blends towards the current scheme's text colour with the same
     * transparency, so selection differs by hue without becoming wider or more opaque.
     */
    public int cardBorderColor(@NonNull SessionOverviewCardView.Card card) {
        if (!card.model.selected || mHost.activeTerminalHighlight() <= 0f) {
            return mCardStrokeColor;
        }
        final int highlighted = TermuxColorSchemeManager.withAlpha(
                mHost.colors().getButtonText(),
                Color.alpha(mCardStrokeColor));
        return SessionOverviewTransitionMath.blendColor(
                mCardStrokeColor, highlighted, mHost.activeTerminalHighlight());
    }

    private void applyCardBorder(@NonNull SessionOverviewCardView.Card card) {
        card.views.root.setBorder(mHost.cardStrokeWidth(), cardBorderColor(card),
                card.render.thumbnailCornerRadius);
    }

    /**
     * Hide the card's outline while its terminal frame is in flight, and show it again once
     * the frame has landed or the transition is cancelled. Otherwise the empty grid slot would
     * keep a stationary outline while the thumbnail is somewhere between the terminal and the card.
     */
    public void setOutlineSuppressed(@Nullable SessionOverviewCardView.Card card, boolean suppressed) {
        if (card == null || card.render.outlineSuppressed == suppressed) {
            return;
        }
        card.render.outlineSuppressed = suppressed;
        applyCardAppearance(card);
    }

    public void bindTab(@NonNull SessionOverviewCardView.Card card, boolean selected) {
        final TermuxColorSchemeManager colors = mHost.colors();
        final TerminalSession session = card.model.session;
        final String title = SessionTitleUtils.resolveDisplayName(mHost.context(),
                session.mSessionName, session.getTitle());

        final boolean titleChanged = !TextUtils.equals(card.model.fullTitle, title);
        final boolean selectionChanged = card.model.selected != selected;
        if (titleChanged) {
            card.model.fullTitle = title;
            card.views.tab.setFullTitle(title);
        }
        if (titleChanged || selectionChanged) {
            updateContentDescriptions(card, title, selected);
        }

        // The strip's tab backgrounds are translucent because they sit on a panel. A card
        // preview is terminal content, so composite the same tint onto the scheme background
        // first to keep the pill's colour stable, then apply 80% alpha so glyphs underneath stay
        // visible through it.
        final int background = tabBackground(colors.getSchemeBackground(),
                selected ? colors.getButtonActiveBg() : colors.getButtonBg());
        final boolean tabBackgroundChanged = updateTabBackground(card, background);

        if (selectionChanged) {
            applySelection(card, selected);
        }
        // The active card's outline follows the configured text-colour highlight. Keep it in
        // step with selection and palette changes; the transition owns the alpha/suppression.
        if (selectionChanged || tabBackgroundChanged) {
            applyCardBorder(card);
        }
        updateStateStyling(card, session, colors.getButtonText());
        updateProgramStatus(card, session, colors.getButtonText());
        updateProgress(card, session);
        mTabMetrics.applyTabStatusPadding(card);
    }

    /**
     * OSC 9;4 progress lives in the card's tab pill, mirroring the tab strip and status bar.
     * The card itself has no extra bottom strip.
     */
    private void updateProgress(@NonNull SessionOverviewCardView.Card card,
                                @NonNull TerminalSession session) {
        final int state = session.getGhosttyProgressState();
        final int value = session.getGhosttyProgressValue();
        final TerminalColors colors = session.getEmulator() == null
            ? null : session.getEmulator().mColors;
        final int color = TerminalColors.getProgressColor(state, colors);
        if (card.render.tabBackground != null) {
            card.render.tabBackground.setProgress(state, value, color,
                mHost.progressBaseColor(session));
            final int commandStatus = session.getGhosttyCommandStatusForDisplay();
            final boolean commandRunning =
                commandStatus == TerminalSession.GHOSTTY_COMMAND_STATUS_RUNNING;
            final int commandColor = TerminalColors.getCommandStatusColor(commandStatus, colors);
            card.render.tabBackground.setCommandStatus(commandColor,
                mTabMetrics.tabStatusInset(commandRunning),
                mTabMetrics.tabStatusRadius(commandRunning), commandRunning);
        }
    }

    /**
     * OSC 7501 root summary, styled like the reference agent list: blocked and failed records
     * use the error colour, idle is dimmed, and the rest use the scheme foreground. The status
     * text is already sanitized and bounded by {@link ProgramStatusSummary}.
     */
    private void updateProgramStatus(@NonNull SessionOverviewCardView.Card card,
                                     @NonNull TerminalSession session, int textColor) {
        final ProgramStatusSummary.Summary summary =
                ProgramStatusSummary.root(session.getProgramStatusRecords());
        final String text = summary == null ? "" : summary.text;
        final String state = summary == null ? "" : summary.state;
        final int color = summary == null ? textColor : programStatusColor(state, textColor);
        final boolean changed = !card.model.programStatusValid
                || !TextUtils.equals(card.model.programStatusText, text)
                || !TextUtils.equals(card.model.programStatusState, state)
                || card.model.programStatusColor != color;
        if (!changed) {
            return;
        }
        card.model.programStatusValid = true;
        card.model.programStatusText = text;
        card.model.programStatusState = state;
        card.model.programStatusColor = color;
        card.views.status.setText(text);
        card.views.status.setTextColor(color);
        card.views.status.setVisibility(text.isEmpty()
                ? android.view.View.GONE : android.view.View.VISIBLE);
    }

    private int programStatusColor(@NonNull String state, int textColor) {
        if ("blocked".equals(state) || "error".equals(state)) {
            return ContextCompat.getColor(mHost.context(),
                    com.termux.shared.R.color.terminal_tab_text_error);
        }
        if ("idle".equals(state)) {
            return TermuxColorSchemeManager.withAlpha(textColor, 0xB0);
        }
        return textColor;
    }

    private void updateContentDescriptions(@NonNull SessionOverviewCardView.Card card,
                                           @NonNull String title, boolean selected) {
        card.views.root.setContentDescription(mHost.getString(selected
                        ? R.string.session_overview_session_selected_description
                        : R.string.session_overview_session_description,
                title));
        card.views.close.setContentDescription(mHost.getString(
                R.string.session_overview_close_session_description, title));
    }

    private boolean updateTabBackground(@NonNull SessionOverviewCardView.Card card, int background) {
        final boolean changed = card.render.tabBackgroundColor != background;
        if (card.render.tabBackground == null) {
            card.render.tabBackground = new TabProgressDrawable();
            card.render.tabBackground.setCornerRadius(mTabMetrics.tabCornerRadius());
            card.render.tabBackground.setBaseColor(background);
            card.render.tabBackgroundColor = background;
            card.views.tab.setBackground(card.render.tabBackground);
        } else if (changed) {
            card.render.tabBackground.setCornerRadius(mTabMetrics.tabCornerRadius());
            card.render.tabBackground.setBaseColor(background);
            card.render.tabBackgroundColor = background;
        }
        return changed;
    }

    private static void applySelection(@NonNull SessionOverviewCardView.Card card, boolean selected) {
        card.model.selected = selected;
        card.views.tab.setSelected(selected);
        card.views.root.setSelected(selected);
    }

    private void updateStateStyling(@NonNull SessionOverviewCardView.Card card,
                                    @NonNull TerminalSession session, int textColor) {
        final boolean running = session.isRunning();
        final int exitStatus = session.getExitStatus();
        // OSC titles can arrive at 10-30 Hz. Re-tint the cross and re-style the pill only when the
        // colour or run state actually changed, instead of allocating a ColorStateList and
        // invalidating the cross on every title tick.
        if (!stateDescriptionChanged(card, running, exitStatus, textColor)) {
            return;
        }
        card.views.close.setImageTintList(ColorStateList.valueOf(textColor));
        final int errorColor = ContextCompat.getColor(mHost.context(),
                com.termux.shared.R.color.terminal_tab_text_error);
        SessionAppearanceUtils.applyFinishedSessionStyling(card.views.tab,
                running, exitStatus, errorColor, textColor);
        card.model.stateValid = true;
        card.model.running = running;
        card.model.exitStatus = exitStatus;
        card.model.textColor = textColor;
    }

    private static boolean stateDescriptionChanged(@NonNull SessionOverviewCardView.Card card,
                                                   boolean running, int exitStatus, int textColor) {
        return !card.model.stateValid || card.model.running != running
                || card.model.exitStatus != exitStatus || card.model.textColor != textColor;
    }

    /**
     * The compact pill's background: the strip tint composited over the scheme background, then
     * made 80% opaque so the terminal stays visible underneath.
     */
    public static int tabBackground(int schemeBackground, int tint) {
        return TermuxColorSchemeManager.withAlpha(
                TermuxColorSchemeManager.compositeColors(schemeBackground, tint),
                TAB_BACKGROUND_ALPHA);
    }
}
