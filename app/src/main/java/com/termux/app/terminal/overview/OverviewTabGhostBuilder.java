package com.termux.app.terminal.overview;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.app.terminal.shared.TabStripMetrics;
import com.termux.terminal.TerminalSession;

import java.util.List;

/**
 * Builds the tab ghosts used by an overview opening or closing flight.
 *
 * <p>The live strip is transparent while the overview is open. This builder places a clipped
 * copy over the real panel, fills it with direct tab copies, and creates the standalone ghost
 * for one flying tab. It owns only the source views for one opening; the flight state machine
 * still lives in {@link SessionOverviewController}.</p>
 */
final class OverviewTabGhostBuilder {

    private final Context mContext;
    @Nullable
    private final ViewGroup mGhostLayer;
    @Nullable
    private final View mTabPanel;
    @Nullable
    private final View mPlus;
    @Nullable
    private final TabStripMetrics.Ops mTabs;

    OverviewTabGhostBuilder(@NonNull Context context,
                                 @Nullable ViewGroup ghostLayer,
                                 @Nullable View tabPanel,
                                 @Nullable View plus,
                                 @Nullable TabStripMetrics.Ops tabs) {
        mContext = context;
        mGhostLayer = ghostLayer;
        mTabPanel = tabPanel;
        mPlus = plus;
        mTabs = tabs;
    }

    /** Create the clipped strip container and place it over the real panel. */
    @Nullable
    SessionOverviewTabStripGhostView createContainer(@NonNull Rect panelWindow,
                                                     @NonNull int[] origin) {
        if (mGhostLayer == null || mTabPanel == null) {
            return null;
        }
        final Rect panelLocal = OverviewGhostGeometry.offsetRect(panelWindow, origin);
        if (panelLocal.isEmpty()) {
            return null;
        }
        final SessionOverviewTabStripGhostView ghost =
                new SessionOverviewTabStripGhostView(mContext);
        ghost.setLayoutParams(OverviewGhostGeometry.frameParams(panelLocal));
        final View scroll = mTabPanel.findViewById(R.id.session_tabs_scroll);
        Rect clip = null;
        if (scroll != null && scroll.getWidth() > 0 && scroll.getHeight() > 0) {
            clip = OverviewGhostGeometry.windowRectOf(scroll);
            if (!clip.isEmpty()) {
                clip.offset(-panelWindow.left, -panelWindow.top);
            } else {
                clip = null;
            }
        }
        if (clip == null) {
            clip = new Rect(0, 0, panelLocal.width(), panelLocal.height());
        }
        ghost.setClipRect(clip);
        mGhostLayer.addView(ghost);
        return ghost;
    }

    /**
     * Build the full direct strip copy: the clipped container, every captured tab and the plus.
     *
     * @return the installed copy, or null when the panel or ghost layer is unavailable
     */
    @Nullable
    SessionOverviewTabStripGhostView createStrip(@NonNull List<SourceTab> sources,
                                                 @NonNull Rect panelWindow,
                                                 @NonNull int[] origin) {
        final SessionOverviewTabStripGhostView ghost = createContainer(panelWindow, origin);
        if (ghost == null) {
            return null;
        }
        for (SourceTab source : sources) {
            final Rect bounds = new Rect(source.bounds);
            bounds.offset(-panelWindow.left, -panelWindow.top);
            final Rect closeBounds = source.closeBounds != null
                    ? new Rect(source.closeBounds) : null;
            if (closeBounds != null) {
                closeBounds.offset(-panelWindow.left, -panelWindow.top);
            }
            addTab(ghost, source.tabView, bounds, closeBounds,
                    source.backgroundColor, source.cornerRadius);
        }
        addPlus(ghost, panelWindow);
        ghost.setAlpha(1f);
        return ghost;
    }

    /** Add one direct tab copy to the strip ghost. */
    void addTab(@NonNull SessionOverviewTabStripGhostView strip,
                @NonNull View sourceTab, @NonNull Rect tabBounds,
                @Nullable Rect closeBounds, int backgroundColor,
                int cornerRadius) {
        strip.addTab(sourceTab, createTabView(sourceTab, tabBounds, closeBounds,
                backgroundColor, cornerRadius));
    }

    /**
     * Build one direct tab copy. The title borrows the source's rendered text, so soft breaks
     * and fade spans stay identical without a second layout decision. The copy is also used as
     * the standalone ghost for the newly added tab, which keeps its final frame exactly aligned
     * with the strip copy.
     */
    @NonNull
    SessionOverviewTabGhostView createTabView(@NonNull View sourceTab,
                                                      @NonNull Rect tabBounds,
                                                      @Nullable Rect closeBounds,
                                                      int backgroundColor,
                                                      int cornerRadius) {
        final SessionOverviewTabGhostView tab = new SessionOverviewTabGhostView(mContext);
        tab.setLayoutParams(OverviewGhostGeometry.frameParams(tabBounds));
        final TextView sourceTitle = sourceTab.findViewById(R.id.session_tab_title);
        if (sourceTitle != null) {
            final SessionOverviewTabTitleView title = tab.title();
            title.setMaxLines(sourceTitle.getMaxLines());
            title.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            title.setIncludeFontPadding(sourceTitle.getIncludeFontPadding());
            title.setTextSize(TypedValue.COMPLEX_UNIT_PX, sourceTitle.getTextSize());
            title.setTextColor(sourceTitle.getCurrentTextColor());
            title.setPaintFlags(sourceTitle.getPaintFlags());
            title.setPaddingRelative(sourceTab.getPaddingStart(), sourceTab.getPaddingTop(),
                    sourceTab.getPaddingEnd(), sourceTab.getPaddingBottom());
            OverviewGhostStyle.applyTitleInsets(title, sourceTab, sourceTitle,
                    title.getPaddingLeft(), title.getPaddingTop(),
                    title.getPaddingRight(), title.getPaddingBottom());
            OverviewGhostStyle.copyRenderedTitle(title, sourceTitle);
        }

        final GradientDrawable background = tab.background();
        background.setColor(backgroundColor);
        background.setCornerRadius(cornerRadius);
        applyPanelTabSurface(tab, background);

        if (closeBounds != null) {
            final View sourceClose = sourceTab.findViewById(R.id.session_tab_close);
            final ImageView close = tab.close();
            OverviewGhostStyle.applyCloseAppearance(close, sourceClose,
                    sourceTitle != null ? sourceTitle.getCurrentTextColor() : Color.WHITE);
            close.setAlpha(sourceClose != null ? sourceClose.getAlpha() : 0.7f);
            tab.setCloseBounds(OverviewGhostStyle.closeLocalRect(tabBounds, closeBounds));
        }
        return tab;
    }

    /** Add the strip + as a direct drawable copy; it has no separate flight slot to remove. */
    void addPlus(@NonNull SessionOverviewTabStripGhostView strip, @NonNull Rect panelWindow) {
        addPlus(strip, mPlus, panelWindow);
    }

    /** Add a specific + button, used by the closing strip copy while it iterates children. */
    void addPlus(@NonNull SessionOverviewTabStripGhostView strip, @Nullable View plus,
                 @NonNull Rect panelWindow) {
        if (!(plus instanceof ImageView) || plus.getVisibility() != View.VISIBLE
                || plus.getWidth() <= 0 || plus.getHeight() <= 0) {
            return;
        }
        final Rect bounds = OverviewGhostGeometry.windowRectOf(plus);
        if (bounds.isEmpty()) {
            return;
        }
        bounds.offset(-panelWindow.left, -panelWindow.top);
        final ImageView ghost = OverviewGhostStyle.directTabPlusGhost(mContext, (ImageView) plus);
        if (ghost == null) {
            return;
        }
        ghost.setLayoutParams(OverviewGhostGeometry.frameParams(bounds));
        strip.addView(ghost);
    }

    /**
     * Create the pill and close-cross ghost for one strip tab that is part of the flight.
     *
     * @return the built ghost, or null when there is no ghost layer or the source rect cannot
     *         be resolved
     */
    @Nullable
    OpeningTab createOpeningTab(@NonNull SourceTab source,
                                @NonNull SessionOverviewCardView.Card card,
                                @NonNull int[] origin) {
        if (mGhostLayer == null) {
            return null;
        }
        final TextView sourceTitle = source.tabView.findViewById(R.id.session_tab_title);
        final SessionOverviewTabGhostView ghost = new SessionOverviewTabGhostView(mContext);
        final SessionOverviewTabTitleView title = ghost.title();
        title.setMaxLines(card.views.tab.getMaxLines());
        title.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        // Match the strip title and the card title exactly. A different includeFontPadding
        // shifts the baseline on the first and last frame, which reads as the tab jumping
        // even though its bounds are continuous.
        title.setIncludeFontPadding(true);
        title.setFullTitle(card.model.fullTitle);
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, source.textSize);
        title.setTextColor(source.textColor);
        title.setPaintFlags(card.views.tab.getPaintFlags());
        if (source.typeface != null) {
            title.setTypeface(source.typeface);
        }
        title.setPaddingRelative(source.padStart, source.padTop,
                source.padEnd, source.padBottom);
        OverviewGhostStyle.applyTitleInsets(title, source.tabView, sourceTitle,
                title.getPaddingLeft(), title.getPaddingTop(),
                title.getPaddingRight(), title.getPaddingBottom());
        // The source half of the flight must show exactly the strip's wraps. Borrowing the
        // rendered text avoids a second soft-break decision for the same outer width.
        OverviewGhostStyle.copyRenderedTitle(title,
                sourceTitle != null ? sourceTitle : card.views.tab);
        final GradientDrawable background = ghost.background();
        background.setColor(source.backgroundColor);
        background.setCornerRadius(source.cornerRadius);
        // The source half of the flight is still the strip tab, so the root carries the strip's
        // stroke and shadow until the target style replaces it at the midpoint. Keeping the
        // surface on the root mirrors the live tab and leaves the close cross above it.
        applyPanelTabSurface(ghost, background);

        final Rect sourceRect = OverviewGhostGeometry.offsetRect(source.bounds, origin);
        ghost.setLayoutParams(OverviewGhostGeometry.frameParams(sourceRect));
        // The terminal ghost has no elevation, but keep the tab one pixel above it so child
        // ordering cannot slide the tab under the shrinking terminal despite being added
        // later.
        ghost.setTranslationZ(SessionOverviewTransitionMath.tabGhostZ(0f));
        mGhostLayer.addView(ghost);

        // Every flying tab owns a close cross. The active strip tab already shows one, so
        // its cross follows the pill from the first frame. An inactive strip tab has no
        // cross; its ghost stays invisible until the card style lands, then fades in at the
        // end of the target pill instead of popping in when the real card is revealed.
        final ImageView closeGhost = ghost.close();
        final View sourceClose = source.tabView.findViewById(R.id.session_tab_close);
        OverviewGhostStyle.applyCloseAppearance(closeGhost, sourceClose,
                source.closeBounds != null ? source.closeTint : card.model.textColor);
        final float closeSourceAlpha = source.closeBounds != null ? source.closeAlpha : 0f;
        ghost.setCloseBounds(OverviewGhostStyle.closeLocalRect(source.bounds, source.closeBounds));
        closeGhost.setAlpha(closeSourceAlpha);
        return new OpeningTab(ghost, background, sourceRect, closeSourceAlpha);
    }

    private void applyPanelTabSurface(@NonNull View view,
                                      @Nullable GradientDrawable background) {
        applyTabSurface(view, background, mTabs);
    }

    /**
     * Give a flight ghost the live over-terminal strip tab's surface: the same hairline stroke,
     * elevation and shadow. Ordinary strip tabs have no stroke or shadow, so this is a no-op
     * outside overlay mode.
     */
    static void applyTabSurface(@NonNull View view, @Nullable GradientDrawable background,
                                @Nullable TabStripMetrics.Ops tabs) {
        final int strokeWidth = tabs != null ? tabs.getTabStrokeWidthPx() : 0;
        final int strokeColor = tabs != null ? tabs.getTabStrokeColor() : Color.TRANSPARENT;
        final int elevation = tabs != null ? tabs.getTabElevationPx() : 0;
        final int shadowColor = tabs != null ? tabs.getTabShadowColor() : Color.TRANSPARENT;
        OverviewGhostStyle.applyTabSurface(view, background, strokeWidth, strokeColor,
                elevation, shadowColor);
    }

    /** One strip tab captured when an overview opening flight starts. */
    static final class SourceTab {
        final TerminalSession session;
        final View tabView;
        final int textColor;
        final float textSize;
        @Nullable final Typeface typeface;
        final int backgroundColor;
        final int cornerRadius;
        final int padStart;
        final int padTop;
        final int padEnd;
        final int padBottom;
        final Rect bounds;
        @Nullable final Rect closeBounds;
        final int closeTint;
        final float closeAlpha;

        SourceTab(TerminalSession session, View tabView, int textColor, float textSize,
                  @Nullable Typeface typeface, int backgroundColor, int cornerRadius,
                  int padStart, int padTop, int padEnd, int padBottom, Rect bounds,
                  @Nullable Rect closeBounds, int closeTint, float closeAlpha) {
            this.session = session;
            this.tabView = tabView;
            this.textColor = textColor;
            this.textSize = textSize;
            this.typeface = typeface;
            this.backgroundColor = backgroundColor;
            this.cornerRadius = cornerRadius;
            this.padStart = padStart;
            this.padTop = padTop;
            this.padEnd = padEnd;
            this.padBottom = padBottom;
            this.bounds = new Rect(bounds);
            this.closeBounds = closeBounds != null ? new Rect(closeBounds) : null;
            this.closeTint = closeTint;
            this.closeAlpha = closeAlpha;
        }
    }

    /** The visual pieces of one opening tab ghost. */
    static final class OpeningTab {
        final SessionOverviewTabGhostView view;
        final GradientDrawable background;
        final Rect sourceBounds;
        final float closeSourceAlpha;

        OpeningTab(SessionOverviewTabGhostView view, GradientDrawable background,
                   Rect sourceBounds, float closeSourceAlpha) {
            this.view = view;
            this.background = background;
            this.sourceBounds = new Rect(sourceBounds);
            this.closeSourceAlpha = closeSourceAlpha;
        }
    }
}
