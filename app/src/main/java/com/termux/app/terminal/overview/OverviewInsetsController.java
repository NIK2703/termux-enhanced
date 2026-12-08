package com.termux.app.terminal.overview;

import android.graphics.Color;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.termux.extrakeys.ColorSchemeUtils;


/**
 * Draws the overview overlay behind the status and navigation bars without changing card size,
 * and owns the matching bar colours and icon appearance.
 *
 * <p>The activity root consumes the system insets as padding. Negative overlay margins let the
 * overview paint over those strips; the same amounts are added to the grid's padding, so its
 * viewport grows by exactly what it gained and the cards keep their size and resting position.
 * Once the user scrolls, the padding moves out of the way and rows slide under the bars instead
 * of disappearing behind them.</p>
 */
public final class OverviewInsetsController {

    public interface Host {
        @Nullable
        FrameLayout overlay();

        @Nullable
        SessionOverviewGridView grid();

        @Nullable
        ViewGroup rootView();

        @Nullable
        Window window();

        boolean isSchemeLight();
    }

    private final Host mHost;

    /** Non-zero while the overlay is drawn behind the status bar, in pixels. */
    private int mStatusBarTopExtension;
    private boolean mStatusBarExtensionApplied;
    /** Non-zero while the overlay is drawn behind the navigation bar, in pixels. */
    private int mNavigationBarBottomExtension;
    private boolean mNavigationBarExtensionApplied;
    private int mOverlayOriginalTopMargin;
    private int mOverlayOriginalBottomMargin;
    private int mGridOriginalPaddingTop;
    private int mGridOriginalPaddingBottom;
    private boolean mRootOriginalClipChildren;
    private boolean mRootOriginalClipToPadding;

    public OverviewInsetsController(@NonNull Host host) {
        mHost = host;
    }

    private static boolean hasViews(@Nullable FrameLayout overlay, @Nullable SessionOverviewGridView grid,
                                    @Nullable ViewGroup rootView) {
        return overlay != null && grid != null && rootView != null;
    }

    /**
     * Claim the system-bar strips for the overview.
     *
     * @return true when at least one inset was claimed and the overlay must be allowed to paint
     *         outside the padded root.
     */
    public boolean extend() {
        if (mStatusBarExtensionApplied || mNavigationBarExtensionApplied) {
            return true;
        }
        final FrameLayout overlay = mHost.overlay();
        final SessionOverviewGridView grid = mHost.grid();
        final ViewGroup rootView = mHost.rootView();
        if (!hasViews(overlay, grid, rootView)) {
            return false;
        }

        final int topInset = rootView.getPaddingTop();
        final int bottomInset = rootView.getPaddingBottom();
        if (topInset <= 0 && bottomInset <= 0) {
            return false;
        }

        final ViewGroup.LayoutParams layoutParams = overlay.getLayoutParams();
        if (!(layoutParams instanceof ViewGroup.MarginLayoutParams)) {
            return false;
        }

        final ViewGroup.MarginLayoutParams margins = (ViewGroup.MarginLayoutParams) layoutParams;
        mOverlayOriginalTopMargin = margins.topMargin;
        mOverlayOriginalBottomMargin = margins.bottomMargin;
        mGridOriginalPaddingTop = grid.getPaddingTop();
        mGridOriginalPaddingBottom = grid.getPaddingBottom();
        mRootOriginalClipChildren = rootView.getClipChildren();
        mRootOriginalClipToPadding = rootView.getClipToPadding();

        if (topInset > 0) {
            margins.topMargin = mOverlayOriginalTopMargin - topInset;
        }
        if (bottomInset > 0) {
            margins.bottomMargin = mOverlayOriginalBottomMargin - bottomInset;
        }
        overlay.setLayoutParams(margins);
        grid.setPadding(grid.getPaddingLeft(), mGridOriginalPaddingTop + topInset,
                grid.getPaddingRight(), mGridOriginalPaddingBottom + bottomInset);
        // The overlay lives inside the padded root and now paints beyond its edges; both parents
        // must allow that drawing or the bar strips are clipped away.
        rootView.setClipChildren(false);
        rootView.setClipToPadding(false);

        mStatusBarTopExtension = topInset;
        mNavigationBarBottomExtension = bottomInset;
        mStatusBarExtensionApplied = topInset > 0;
        mNavigationBarExtensionApplied = bottomInset > 0;
        return true;
    }

    /** Put the overlay back inside the content area and restore the normal system-bar chrome. */
    public void restore() {
        if (!mStatusBarExtensionApplied && !mNavigationBarExtensionApplied) {
            return;
        }

        final FrameLayout overlay = mHost.overlay();
        if (overlay != null) {
            final ViewGroup.LayoutParams layoutParams = overlay.getLayoutParams();
            if (layoutParams instanceof ViewGroup.MarginLayoutParams) {
                final ViewGroup.MarginLayoutParams margins =
                        (ViewGroup.MarginLayoutParams) layoutParams;
                margins.topMargin = mOverlayOriginalTopMargin;
                margins.bottomMargin = mOverlayOriginalBottomMargin;
                overlay.setLayoutParams(layoutParams);
            }
        }
        final SessionOverviewGridView grid = mHost.grid();
        if (grid != null) {
            grid.setPadding(grid.getPaddingLeft(), mGridOriginalPaddingTop,
                    grid.getPaddingRight(), mGridOriginalPaddingBottom);
        }
        final ViewGroup rootView = mHost.rootView();
        if (rootView != null) {
            rootView.setClipChildren(mRootOriginalClipChildren);
            rootView.setClipToPadding(mRootOriginalClipToPadding);
        }

        mStatusBarTopExtension = 0;
        mNavigationBarBottomExtension = 0;
        mStatusBarExtensionApplied = false;
        mNavigationBarExtensionApplied = false;
        restoreStatus();
    }

    public boolean isStatusBarExtended() {
        return mStatusBarExtensionApplied;
    }

    public int statusBarTopExtension() {
        return mStatusBarTopExtension;
    }

    public int navigationBarBottomExtension() {
        return mNavigationBarBottomExtension;
    }

    /** Keep the navigation bar transparent and its icons matched to the overview backdrop. */
    public void applyNavigation(int background) {
        final Window window = mHost.window();
        if (window == null) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            window.setNavigationBarColor(Color.TRANSPARENT);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.setNavigationBarDividerColor(Color.TRANSPARENT);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.setNavigationBarContrastEnforced(false);
        }
        final View decor = window.getDecorView();
        int flags = decor.getSystemUiVisibility();
        flags |= View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (ColorSchemeUtils.isColorLight(background)) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            } else {
                flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
        }
        decor.setSystemUiVisibility(flags);
    }

    /**
     * Keep the status bar transparent while the overview is visible. The window surface paints
     * the live terminal background underneath the bar, so the icon appearance follows that
     * background's lightness.
     */
    public void applyStatus(int background) {
        final Window window = mHost.window();
        if (window == null) {
            return;
        }

        window.setStatusBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.setStatusBarContrastEnforced(false);
        }
        final View decor = window.getDecorView();
        int flags = decor.getSystemUiVisibility();
        flags |= View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (ColorSchemeUtils.isColorLight(background)) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            } else {
                flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            }
        }
        decor.setSystemUiVisibility(flags);
    }

    /** Restore the status-bar icon colour selected by the current terminal scheme. */
    public void restoreStatus() {
        final Window window = mHost.window();
        if (window == null) {
            return;
        }

        final View decor = window.getDecorView();
        int flags = decor.getSystemUiVisibility();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (mHost.isSchemeLight()) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            } else {
                flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            }
        }
        decor.setSystemUiVisibility(flags);
    }
}
