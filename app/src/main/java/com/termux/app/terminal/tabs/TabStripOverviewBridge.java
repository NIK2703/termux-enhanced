package com.termux.app.terminal.tabs;

import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;

import java.util.ArrayList;
import java.util.List;

/**
 * Owns the tab-strip freeze used by the overview closing hand-off.
 *
 * <p>While an opaque overview snapshot covers the strip, the real tabs must not move or repaint:
 * the snapshot and the flying tab ghosts are the only visible copies, and a late title, colour or
 * selection update would make them disagree with the strip revealed at progress 1. This class is
 * that mutation gate plus the deferred-replay bookkeeping. The controller keeps the actual tab
 * rendering and selection; the bridge only decides what may run now and what waits for the first
 * layout after the overlay leaves.</p>
 */
public final class TabStripOverviewBridge {

    /** The controller operations the freeze gate needs; no view fields leak in. */
    public interface Host {
        @Nullable ViewGroup tabsContainer();

        void finishOpenAnimationsForOverview();

        void syncCloseGeometry();

        void setChangingTransitionEnabled(boolean enabled);

        void updateTabs(@NonNull List<TermuxSession> sessions);

        void setCurrentSession(int index);

        void updateAddButtonVisibility(int sessionCount);

        void reapplySchemeColorsToTabs();

        void applyImmediateCentreScroll(int index, boolean retried);

        void runAfterNextLayout(@NonNull Runnable action);

        void setSuppressSelectionAnimations(boolean suppress);

        boolean hasOpenAnimations();

        void requestTabsLayout();
    }

    private final Host mHost;

    private boolean mFrozen;
    @Nullable private List<TermuxSession> mFrozenSessions;
    private boolean mFrozenSessionsDirty;
    private boolean mFrozenSelectionDirty;
    private int mFrozenSelectionIndex = -1;
    private boolean mFrozenSchemeDirty;
    private boolean mFrozenAddButtonDirty;
    private int mFrozenAddButtonCount = -1;

    public TabStripOverviewBridge(@NonNull Host host) {
        mHost = host;
    }

    /** True while the closing snapshot owns the strip. */
    public boolean isFrozen() {
        return mFrozen;
    }

    /**
     * Stop the real strip from changing while the overview closing transition owns a snapshot
     * of it. The target selection and scroll must already be final; the caller invokes this
     * immediately before capturing the panel.
     */
    public void beginClosingFreeze() {
        if (mFrozen) {
            return;
        }
        mFrozen = true;
        // No pending width change may animate under the snapshot or after the overlay leaves.
        // endClosingFreeze() re-enables this after the first layout that consumes the deferred
        // updates (or the new tab's open animation does when it owns the switch).
        mHost.syncCloseGeometry();
        resetFrozenState();
    }

    /**
     * Reconcile the strip with updates that arrived while it was frozen. This runs after the
     * overlay has been removed; the last closing frame therefore always matches the real strip
     * it was captured from, and a late title/colour/plus update is a separate post-hand-off
     * change instead of a mid-animation jump.
     */
    public void endClosingFreeze() {
        if (!mFrozen) {
            return;
        }
        mFrozen = false;

        final List<TermuxSession> sessions = mFrozenSessions;
        final boolean sessionsDirty = mFrozenSessionsDirty;
        final boolean selectionDirty = mFrozenSelectionDirty;
        final int selectionIndex = mFrozenSelectionIndex;
        final boolean schemeDirty = mFrozenSchemeDirty;
        final boolean addButtonDirty = mFrozenAddButtonDirty;
        final int addButtonCount = mFrozenAddButtonCount;

        resetFrozenState();

        if (mHost.tabsContainer() == null) {
            return;
        }

        // beginClosingFreeze() already disabled CHANGING. Re-assert it here because a detached
        // tab animation can still deliver its end callback while the snapshot owns the strip;
        // every deferred width change below must land without a second animation.
        mHost.setChangingTransitionEnabled(false);

        boolean layoutChangePending = applyDeferredUpdates(sessions, sessionsDirty,
                selectionDirty, selectionIndex, addButtonDirty, addButtonCount);

        if (schemeDirty) {
            mHost.reapplySchemeColorsToTabs();
        }

        scheduleCloseGeometrySync(layoutChangePending);
    }

    private boolean applyDeferredUpdates(@Nullable List<TermuxSession> sessions,
                                         boolean sessionsDirty, boolean selectionDirty,
                                         int selectionIndex, boolean addButtonDirty,
                                         int addButtonCount) {
        if (sessionsDirty && sessions != null) {
            // A deferred title change can alter a tab's width.
            mHost.updateTabs(sessions);
            return true;
        }
        // updateTabs() already recomputes selection and (+) visibility from the latest
        // session list, so only apply the standalone updates when there was no list.
        boolean layoutChangePending = false;
        if (selectionDirty && selectionIndex >= 0) {
            mHost.setCurrentSession(selectionIndex);
            layoutChangePending = true;
        }
        if (addButtonDirty && addButtonCount >= 0) {
            // Showing or hiding the (+) changes the row's remaining width.
            mHost.updateAddButtonVisibility(addButtonCount);
            layoutChangePending = true;
        }
        return layoutChangePending;
    }

    private void scheduleCloseGeometrySync(boolean layoutChangePending) {
        if (mHost.hasOpenAnimations()) {
            return;
        }
        if (!layoutChangePending) {
            // Nothing pending can change a tab's width; let the close coordinator restore
            // the normal transition immediately instead of waiting for a frame.
            mHost.syncCloseGeometry();
            return;
        }
        // Reconcile only after the first layout that consumes every deferred width
        // change. A new tab's open animation owns the flag itself and reconciles when
        // it ends.
        mHost.runAfterNextLayout(() -> {
            if (mHost.tabsContainer() != null && !mFrozen
                    && !mHost.hasOpenAnimations()) {
                mHost.syncCloseGeometry();
            }
        });
    }

    /**
     * Apply a selection while an opaque overlay still covers the strip, wait for the selected
     * tab's width to settle, put the strip at the final position without animation, then run
     * {@code done}.
     *
     * <p>The all-sessions overview uses this for its closing hand-off. The tab's outer width is
     * stable across selection, but the close button, padding, title geometry and scroll target
     * still change. Applying the selection while the overlay covers the strip makes that final
     * geometry and position land before the reveal instead of producing a visible settle.</p>
     */
    public void prepareSelection(int index, @NonNull Runnable done) {
        if (mHost.tabsContainer() == null) {
            done.run();
            return;
        }
        // The strip is hidden under the overview. Land the new tab's width now instead of
        // letting it grow under the closing snapshot. This also drops the add pin and every
        // queued/running centre scroll; the selection below is the only scroll owner left.
        mHost.finishOpenAnimationsForOverview();

        // The pager is still on the old page; the caller hides the overlay and moves the pager
        // only after the selection has settled.
        applyHiddenSelection(index, done);
    }

    /**
     * Restore a highlight while the overview still covers the strip, without letting the width
     * change animate out from under the overlay when it is removed.
     */
    public void restoreSelection(int index) {
        if (mHost.tabsContainer() == null) {
            return;
        }
        applyHiddenSelection(index, null);
    }

    /** Keep the latest session list for the first reconciliation after the freeze ends. */
    public void deferSessions(@NonNull List<TermuxSession> sessions) {
        mFrozenSessions = new ArrayList<>(sessions);
        mFrozenSessionsDirty = true;
    }

    /** Defer a selection that arrived from the pager while the snapshot owned the strip. */
    public void deferSelection(int index) {
        mFrozenSelectionIndex = index;
        mFrozenSelectionDirty = true;
    }

    /** Defer a scheme repaint; the close snapshot must keep the colours it captured. */
    public void deferSchemeColors() {
        mFrozenSchemeDirty = true;
    }

    /** Defer the (+) visibility change; it can alter the row's remaining width. */
    public void deferAddButton(int sessionCount) {
        mFrozenAddButtonDirty = true;
        mFrozenAddButtonCount = sessionCount;
    }

    private void resetFrozenState() {
        mFrozenSessions = null;
        mFrozenSessionsDirty = false;
        mFrozenSelectionDirty = false;
        mFrozenSelectionIndex = -1;
        mFrozenSchemeDirty = false;
        mFrozenAddButtonDirty = false;
        mFrozenAddButtonCount = -1;
    }

    /**
     * Apply a selection whose final content geometry and scroll position must already be in
     * place on the next layout pass.
     *
     * <p>Selection no longer changes a tab's outer width, but it still toggles the close
     * button, padding and title geometry. A title update can also resize a tab. CHANGING is
     * therefore disabled while the overlay owns the strip: the overview must snapshot the
     * final X positions instead of capturing a mid-animation frame. CHANGING stays off until
     * the next layout has measured the final widths; an in-flight new-tab width animation owns
     * the same switch, so leave re-enabling to it in that case.</p>
     */
    private void applyHiddenSelection(int index, @Nullable Runnable done) {
        mHost.setChangingTransitionEnabled(false);
        // The overview snapshots the strip immediately after this selection. Land the final
        // close alpha and title position now instead of capturing an animation frame.
        mHost.setSuppressSelectionAnimations(true);
        try {
            mHost.setCurrentSession(index);
        } finally {
            mHost.setSuppressSelectionAnimations(false);
        }
        mHost.requestTabsLayout();

        mHost.runAfterNextLayout(() -> {
            // A closing snapshot owns the strip. A stale layout callback from an earlier
            // selection must not scroll it after the snapshot was taken.
            if (mFrozen) {
                return;
            }
            mHost.syncCloseGeometry();
            mHost.applyImmediateCentreScroll(index, true);
            if (done != null) {
                done.run();
            }
        });
    }
}
