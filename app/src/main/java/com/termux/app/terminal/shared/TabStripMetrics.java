package com.termux.app.terminal.shared;

import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.view.View;

import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.app.TermuxAppConstants;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.terminal.TerminalSession;

import java.util.List;

/**
 * Cached, resolved tab-strip metrics and the tab-height preference.
 *
 * <p>Read through {@link #ensureDimens()} so a title refresh does not hit SharedPreferences
 * repeatedly (and {@code getDimension()} a handful of times) per tab per frame — with up to
 * 10 tabs at 10-30 Hz that was ~500 synchronized preference reads and ~1000 resource lookups
 * per second for values that essentially never change. Invalidated when the tab-height mode
 * changes or the activity styling is reloaded.</p>
 */
public final class TabStripMetrics {

    /** What the metrics owner needs from the activity. */
    public interface Host {
        Resources resources();

        SharedPreferences preferences();

        /** Window shape as the activity resolves it, including its bubble/decor fallback. */
        boolean windowLandscape(@Nullable Configuration changedConfig);
    }

    private final Host mHost;

    private boolean mCached;
    /** Window shape the cached metrics were resolved for. */
    private boolean mLandscape;
    private boolean mSingleLine = true;
    private int mTabHeightPx;
    private int mPadStartPx;
    private int mPadEndPx;
    /** Left inset of the running command-status spinner, centred in the close button's slot. */
    private int mStatusInsetPx;
    private int mStatusSizePx;
    /** Smaller finished-status dot, centred on the same point as the running spinner. */
    private int mFinishedStatusInsetPx;
    private int mFinishedStatusSizePx;
    private int mCloseGapPx;
    private int mCloseWidthPx;
    private int mTitleMaxWidthPx;
    private float mCornerRadiusPx;

    public TabStripMetrics(Host host) {
        mHost = host;
    }

    /**
     * Whether the tabs are drawn on one line for the given preference value and window shape.
     *
     * <p>{@code double} always uses two lines; the landscape-aware mode uses two lines in a
     * portrait-shaped window and one in a landscape-shaped one; every other value (including
     * {@code single} and a missing preference) uses one line.
     *
     * <p>The shape comes from the configuration's screen width and height rather than its
     * {@link Configuration#orientation}. In split-screen and floating windows the activity's
     * orientation can disagree with the window's aspect, and the tabs must follow the window
     * they are actually drawn in.</p>
     */
    public static boolean isSingleLineMode(@Nullable Configuration configuration, String mode) {
        return isSingleLineMode(isWindowLandscape(configuration), mode);
    }

    /**
     * The same decision with the window shape already resolved. The activity uses this overload
     * so a bubble can answer from its own decor bounds instead of the display orientation.
     */
    public static boolean isSingleLineMode(boolean landscape, String mode) {
        if (TermuxAppConstants.Preferences.TAB_HEIGHT_MODE_DOUBLE.equals(mode))
        {
            return false;
        }
        if (TermuxAppConstants.Preferences.TAB_HEIGHT_MODE_DOUBLE_LANDSCAPE_SINGLE.equals(mode))
        {
            return landscape;
        }
        return true;
    }

    /**
     * Whether the configuration describes a window that is wider than it is tall.
     *
     * <p>The screen dimensions describe the whole activity window, including split-screen and
     * freeform windows. They are preferred over {@link Configuration#orientation}, which can
     * keep describing the display after the window has already changed shape.</p>
     */
    public static boolean isWindowLandscape(@Nullable Configuration configuration) {
        if (configuration == null) {
            return false;
        }
        return isWindowLandscape(configuration.screenWidthDp, configuration.screenHeightDp,
            configuration.orientation);
    }

    public static boolean isWindowLandscape(int screenWidthDp, int screenHeightDp, int orientation) {
        if (screenWidthDp > 0 && screenHeightDp > 0)
        {
            return screenWidthDp > screenHeightDp;
        }
        return orientation == Configuration.ORIENTATION_LANDSCAPE;
    }

    /**
     * Visible radius of a tab background after the platform clamps its corners to half the tab
     * height. The strip uses this for the real pill and the overview reuses the same value for
     * the card, so the two radii cannot drift apart.
     */
    public static float effectiveTabCornerRadius(float tabCornerRadiusPx, int tabHeightPx) {
        return Math.min(tabCornerRadiusPx, tabHeightPx / 2f);
    }

    /** Resolve and cache the strip metrics / preference values. Cheap no-op after the first call. */
    public void ensureDimens() {
        ensureDimens(null);
    }

    /**
     * @param changedConfig the configuration being applied on a rotation, or {@code null} to ask
     *                      the activity for its last dispatched window shape.
     */
    public void ensureDimens(@Nullable Configuration changedConfig) {
        // The cached metrics depend on the window shape, so a cache hit is only valid while the
        // shape is unchanged. Keying on it also self-heals the case where the first rotation
        // arrived before the owner existed (or before its tab container was attached): the
        // owner is built later and can no longer miss that rotation's invalidation.
        final boolean landscape = mHost.windowLandscape(changedConfig);
        if (mCached && mLandscape == landscape) {
            return;
        }
        mCached = true;
        mLandscape = landscape;
        mSingleLine = isSingleLineMode(landscape,
            mHost.preferences().getString(TermuxAppConstants.Preferences.TAB_HEIGHT_MODE,
                TermuxAppConstants.Preferences.TAB_HEIGHT_MODE_SINGLE));
        final Resources r = mHost.resources();
        mTabHeightPx = Math.round(r.getDimension(mSingleLine
                ? R.dimen.terminal_tab_height_single
                : R.dimen.terminal_tab_height_double));
        mPadStartPx = Math.round(r.getDimension(mSingleLine
                ? R.dimen.terminal_tab_padding_start_single
                : R.dimen.terminal_tab_padding_start_double));
        mPadEndPx = Math.round(r.getDimension(R.dimen.terminal_tab_padding_end));
        mCloseGapPx = Math.round(r.getDimension(R.dimen.terminal_tab_close_gap));
        mCloseWidthPx = Math.round(r.getDimension(R.dimen.terminal_tab_close_size));
        mStatusSizePx = Math.round(r.getDimension(R.dimen.terminal_tab_status_size));
        mFinishedStatusSizePx =
            Math.round(r.getDimension(R.dimen.terminal_tab_status_finished_size));
        // Both status inks are centred in a slot as wide as the close button. The running
        // spinner keeps the full close-size footprint, while the finished dot is 1.5x smaller
        // and therefore shares the same centre with more air around it.
        mStatusInsetPx = statusInsetForSize(mStatusSizePx);
        mFinishedStatusInsetPx = statusInsetForSize(mFinishedStatusSizePx);
        mTitleMaxWidthPx = Math.round(r.getDimension(R.dimen.terminal_tab_title_max_width));
        mCornerRadiusPx = r.getDimension(R.dimen.terminal_tab_corner_radius);
    }

    /** Drop the cache so the next {@link #ensureDimens()} re-reads preference and resources. */
    public void invalidate() {
        mCached = false;
    }

    public boolean singleLineMode() {
        return mSingleLine;
    }

    public int tabHeightPx() {
        return mTabHeightPx;
    }

    public int padStartPx() {
        return mPadStartPx;
    }

    public int padEndPx() {
        return mPadEndPx;
    }

    private int statusInsetForSize(int sizePx) {
        return mPadEndPx + Math.max(0, mCloseWidthPx - sizePx) / 2;
    }

    /** Left inset of the OSC 133 running spinner inside the tab. */
    public int statusInsetPx() {
        return mStatusInsetPx;
    }

    /** Diameter of the running command-status spinner. */
    public int statusSizePx() {
        return mStatusSizePx;
    }

    /** Radius used to paint the running status spinner. */
    public int statusRadiusPx() {
        return Math.max(1, Math.round(mStatusSizePx / 2f));
    }

    /** Left inset of the running spinner after resolving the cached metrics. */
    public int statusInsetPxEnsured() {
        ensureDimens();
        return mStatusInsetPx;
    }

    /** Radius of the running spinner after resolving the cached metrics. */
    public int statusRadiusPxEnsured() {
        ensureDimens();
        return statusRadiusPx();
    }

    /** Left inset of the status ink for a running spinner or a finished dot. */
    public int statusInsetPx(boolean running) {
        ensureDimens();
        return running ? mStatusInsetPx : mFinishedStatusInsetPx;
    }

    /** Radius of the status ink for a running spinner or a finished dot. */
    public int statusRadiusPx(boolean running) {
        ensureDimens();
        return running ? statusRadiusPx() : finishedStatusRadiusPx();
    }

    /** Left inset of the smaller finished-status dot inside the tab. */
    public int finishedStatusInsetPx() {
        return mFinishedStatusInsetPx;
    }

    /** Left inset of the finished-status dot after resolving the cached metrics. */
    public int finishedStatusInsetPxEnsured() {
        ensureDimens();
        return mFinishedStatusInsetPx;
    }

    /** Radius of the finished-status dot after resolving the cached metrics. */
    public int finishedStatusRadiusPxEnsured() {
        ensureDimens();
        return finishedStatusRadiusPx();
    }

    /** Diameter of the smaller success/error/cancelled status dot. */
    public int finishedStatusSizePx() {
        return mFinishedStatusSizePx;
    }

    /** Radius used to paint the smaller finished-status dot. */
    public int finishedStatusRadiusPx() {
        return Math.max(1, Math.round(mFinishedStatusSizePx / 2f));
    }

    public int closeGapPx() {
        return mCloseGapPx;
    }

    public int closeWidthPx() {
        return mCloseWidthPx;
    }

    public int titleMaxWidthPx() {
        return mTitleMaxWidthPx;
    }

    public float cornerRadiusPx() {
        return mCornerRadiusPx;
    }

    /** Tab height after resolving the preference, for callers outside the render loop. */
    public int tabHeightPxEnsured() {
        ensureDimens();
        return mTabHeightPx;
    }

    /** Maximum title lines for the current tab-height mode (1 or 2). */
    public int maxLines() {
        ensureDimens();
        return mSingleLine ? 1 : 2;
    }

    /** Visible corner radius after the height clamp, for callers outside the render loop. */
    public int effectiveTabCornerRadiusPx() {
        ensureDimens();
        return Math.round(effectiveTabCornerRadius(mCornerRadiusPx, mTabHeightPx));
    }

    /**
     * The tab-strip operations the overview and session clients may use.
     *
     * <p>Implemented by the tabs package. Keeping the contract on the shared metrics type lets
     * the overview depend on shared vocabulary instead of importing the tabs implementation.</p>
     */
    public interface Ops {
        int getTabHeightPx();

        int getTabCornerRadiusPx();

        int getTabMaxLines();

        /** Left inset of the running command-status spinner, in pixels. */
        int getTabStatusInsetPx();

        /** Radius of the running command-status spinner, in pixels. */
        int getTabStatusRadiusPx();

        /** Left inset of the smaller finished-status dot, in pixels. */
        int getTabFinishedStatusInsetPx();

        /** Radius of the smaller finished-status dot, in pixels. */
        int getTabFinishedStatusRadiusPx();

        void expectSelectedNewTab();

        void clearExpectedSelectedNewTab();

        void updateTabs(List<TermuxSession> sessions);

        void refreshTabAppearance(List<TermuxSession> sessions);

        void scrollStripToEnd();

        void finishOpenAnimationsForOverview();

        void beginOverviewClosingFreeze();

        void endOverviewClosingFreeze();

        void prepareSelectionForOverview(int index, Runnable done);

        /** Release the overview's status hold; true starts dismissal at the closing midpoint. */
        void releaseOverviewStatusHold(boolean dismiss);

        void restoreSelectionForOverview(int index);

        void scrollToTabSession(@Nullable TerminalSession session, int fallbackIndex,
                                boolean immediate);

        void applyOverlayAppearance(boolean overlay, int fill, int activeFill, int stroke,
                                    int strokePx, int elevationPx, int shadowColor);

        void applySchemeColorsToTabs(int textColor, int bg, int bgActive);

        @Nullable
        View findTabForSession(@Nullable TerminalSession session);

        int getTabStrokeWidthPx();

        int getTabStrokeColor();

        int getTabElevationPx();

        int getTabShadowColor();

        int getTabBackgroundColor(@Nullable View tabView);
    }
}
