package com.termux.app.terminal.pager;

import com.termux.shared.CommonValues;

import com.termux.app.TermuxAppConstants;

import android.content.Context;
import android.content.SharedPreferences;
import android.view.MotionEvent;
import android.view.View;
import android.widget.EditText;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.RecyclerView;
import androidx.viewpager2.widget.ViewPager2;

import com.termux.R;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;
import com.termux.app.TermuxActivity;
import com.termux.app.TermuxService;

import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;
import com.termux.app.terminal.io.ImeStateController;
import com.termux.app.terminal.tabs.TermuxSessionTabsController;
import com.termux.app.terminal.session.TermuxTerminalSessionActivityClient;

/**
 * Owns all ViewPager2 horizontal session-pager logic that used to live in {@link TermuxActivity}.
 * <p/>
 * One page per {@link TerminalSession}, each page hosting its own {@link TerminalView}. A horizontal
 * finger drag pages between adjacent sessions; because ViewPager2 keeps both pages attached during
 * the drag, the neighbouring session is visible mid-swipe. The active page's {@link TerminalView} is
 * re-pointed into the activity whenever the user settles on a page (see {@link #onTerminalPageSelected(int)})
 * so the rest of the codebase that calls {@code TermuxActivity.getTerminalView()} keeps working unchanged.
 */
public final class SessionPagerManager {

    /** The owning activity. Cross-cutting concerns (extra keys, tabs strip, text-input state, IME guard) still live there. */
    private final TermuxActivity mActivity;

    /** The horizontal session pager (ViewPager2). */
    private final ViewPager2 mTerminalPager;

    /** Background preparation + IDLE-gated application of session-switch side effects. */
    private final SessionSwitchCoordinator mSwitchCoordinator;

    /**
     * Elastic over-drag at the first/last page ("rubber band"): the edge terminal screen
     * follows the finger past the boundary with damped resistance and springs back on release.
     * Null only if the pager had no inner RecyclerView when {@link #setup()} ran.
     */
    @Nullable
    private PagerOverscrollController mOverscroll;

    /** Pending/active mirror listener, applied whenever the overscroll controller is installed. */
    @Nullable
    private PagerOverscrollController.OnPagerOverscrollListener mPagerOverscrollListener;

    /** Adapter backing {@link #mTerminalPager}. */
    private TerminalPagerAdapter mTerminalPagerAdapter;

    /** Pager recycler view and listeners installed by {@link #setup()}, removed in {@link #destroy()}. */
    @Nullable
    private RecyclerView mAttachedPagerRecyclerView;
    @Nullable
    private RecyclerView.OnChildAttachStateChangeListener mChildAttachListener;
    @Nullable
    private ViewPager2.OnPageChangeCallback mPageChangeCallback;

    /**
     * Session that should become the selected pager page once the pager is first populated with
     * sessions (i.e. when the service connects after {@code onStart} already asked to restore the
     * stored/last session). Avoids a race where {@code setCurrentSession} is requested before the
     * adapter has any items.
     */
    @Nullable
    private TerminalSession mPendingInitialSession;

    public void setPendingInitialSession(@Nullable TerminalSession session) {
        mPendingInitialSession = session;
    }

    /** The last session whose full landing side effects ran. Used to make duplicate callbacks no-ops. */
    @Nullable
    private TerminalSession mLastLandedSession;

    /**
     * True while the active landing deliberately left the panel/focus/IME hand-off to the
     * prepared landing at IDLE (resume restore, or an overview close whose focus-restore latch
     * still blocks IME sync during settle). Bound-page callbacks must not complete that
     * transaction early.
     */
    private boolean mLandingInputHandoffDeferred;

    /** The explicit landing currently in flight, if any. */
    private int mPendingLandingIndex = -1;
    private boolean mPendingLandingApplied;

    /**
     * The single entry point for changing the active session.
     *
     * <p>Every caller (tab tap, close heir, overview, add, restore, reorder, pager sync) resolves
     * its target through this method. It resolves the session by identity against the live
     * service list, moves the pager at most once, and makes sure {@link #applyLanding} runs once
     * even when {@code setCurrentItem()} does not dispatch a callback (same page, adapter just
     * rebuilt, or a programmatic jump that is a no-op).</p>
     *
     * @param target        session that must become active, or null to use {@code fallbackIndex}
     * @param fallbackIndex index to use when {@code target} is null or no longer live
     * @param animate       true for a smooth pager scroll, false for an instant jump
     * @return the landed index, or -1 when there is no live session to land on
     */
    public int landOnSession(@Nullable TerminalSession target, int fallbackIndex,
                             boolean animate) {
        return landOnSession(target, fallbackIndex, animate, true);
    }

    /**
     * Same as {@link #landOnSession(TerminalSession, int, boolean)} but lets a structural sync
     * skip the landing when the same page is already active. A close uses this after the heir
     * was already landed before removal, so the post-removal sync cannot run a second selection
     * pass over the same tab.
     */
    private int landOnSession(@Nullable TerminalSession target, int fallbackIndex,
                              boolean animate, boolean force) {
        if (mTerminalPager == null || mTerminalPagerAdapter == null) {
            return -1;
        }
        TermuxService service = mActivity.getTermuxService();
        if (service == null) {
            return -1;
        }

        final int size = service.getTermuxSessionsSize();
        if (size <= 0) {
            clearLandedState();
            return -1;
        }

        final int index = resolveLandingIndex(service, target, fallbackIndex, size);
        if (terminalSessionAt(service, index) == null) {
            return -1;
        }

        final TerminalSession landingSession = terminalSessionAt(service, index);
        if (landingSession == null) {
            return -1;
        }
        // Start the input transaction before the pager moves. A create flow that began a
        // null-target transaction gets its freshly created session adopted here instead of
        // starting a new generation, and a sync that stays on the landed page starts nothing.
        if (!isLandedSameSession(landingSession, force)) {
            mActivity.beginTabSwitchInputTransaction(landingSession);
        }

        mPendingLandingIndex = index;
        mPendingLandingApplied = false;
        jumpToLanding(index, animate, force);
        // The marker only identifies the synchronous callback above. A later callback is a
        // duplicate or a new gesture; leaving the old marker set would mislabel it.
        mPendingLandingIndex = -1;
        mPendingLandingApplied = false;
        return index;
    }

    private int resolveLandingIndex(TermuxService service, @Nullable TerminalSession target,
                                    int fallbackIndex, int size) {
        int index = TermuxService.indexOfSession(service, target);
        if (index < 0) {
            index = fallbackIndex;
        }
        if (index < 0) {
            index = getActiveIndex();
        }
        if (index < 0) {
            index = 0;
        }
        if (index >= size) {
            index = size - 1;
        }
        return index;
    }

    private void jumpToLanding(int index, boolean animate, boolean force) {
        // A strip-driven fake drag owns the pager; end it before any programmatic jump, which
        // ViewPager2 refuses (IllegalStateException) while a fake drag is active.
        cancelStripPagerDriveIfNeeded();
        if (mTerminalPager.getCurrentItem() != index) {
            // Raise the guard before the jump so a page losing focus cannot pop the IME.
            mActivity.setTerminalPageSwitchInProgress(true);
            mTerminalPager.setCurrentItem(index, animate);
            // A synchronous callback already applied the landing. If it did not, apply it here
            // only when the pager has actually moved; otherwise the callback will do it.
            if (!mPendingLandingApplied && mTerminalPager.getCurrentItem() == index) {
                mPendingLandingApplied = true;
                applyLanding(index, force);
            }
        } else {
            // setCurrentItem() is a no-op on the current page. Run the bookkeeping explicitly.
            mPendingLandingApplied = true;
            applyLanding(index, force);
        }
    }

    /**
     * End a strip-driven fake drag, if one is active. Programmatic pager changes and adapter
     * structural updates must not run under an active fake drag: ViewPager2 throws on
     * {@code setCurrentItem()} while fake dragging, and a data change mid-drag would leave the
     * strip's gesture mapped to a stale geometry.
     */
    private void cancelStripPagerDriveIfNeeded() {
        if (mTerminalPager == null || !mTerminalPager.isFakeDragging()) {
            return;
        }
        withTabsController(TermuxSessionTabsController::cancelStripPagerDrive);
        if (mTerminalPager.isFakeDragging()) {
            // The coupler was not tracking this fake drag (defensive fallback).
            mTerminalPager.endFakeDrag();
        }
    }

    private void clearLandedState() {
        mLastLandedSession = null;
        mLandingInputHandoffDeferred = false;
        mPendingLandingIndex = -1;
        mPendingLandingApplied = false;
        mActivity.clearPendingBoundActiveView();
        mActivity.cancelTabSwitchInputTransaction();
        mSwitchCoordinator.cancel();
    }

    /**
     * The index of the page the user is on — the single authority for "which session is active"
     * for everything that is not a finger gesture. A gesture writes it from {@code onPageSelected};
     * the activity's {@code mTerminalView} is only a cache of the view for it (may be null); the
     * tab strip highlights the session it resolves to.
     *
     * <p>Deliberately <b>not</b> derived from {@code mTerminalView.getCurrentSession()}: that cache
     * has no liveness check, so after a tab close it keeps returning the killed session (the "still
     * showing the closed terminal with the signal 9 line" bug). Reading the index and resolving it
     * against the live service list makes a dead active session impossible by construction.
     *
     * <p>-1 means "not resolved yet"; {@link #getActiveIndex()} self-heals in that case.
     */
    private int mActiveIndex = -1;

    /**
     * Sessions whose terminal pages are currently on screen and must repaint when their output
     * changes.
     *
     * <p>A horizontal scroll exposes at most two pages: the one being left and the one being
     * revealed. The pair is tracked from {@code onPageScrolled(position, positionOffset)} rather
     * than from {@link #mActiveIndex}, because ViewPager2 dispatches {@code onPageSelected} for the
     * target page at the <em>start</em> of the drag. The page still filling most of the screen
     * would otherwise stop repainting the moment the finger moves. Following the scroll pair also
     * makes a reversal inside the same gesture drop the neighbour that left the screen and pick up
     * the one on the other side.
     */
    @Nullable
    private TerminalSession mRenderSessionA;
    @Nullable
    private TerminalSession mRenderSessionB;

    /** True once the render pair has been resolved against the live session list at least once. */
    private boolean mRenderWindowReady;

    /**
     * Resolve the active page index, repairing it if it drifted out of range (a session was closed
     * or the pager has not been populated yet).
     *
     * @return a valid index into the live session list, or -1 when there are no sessions.
     */
    public int getActiveIndex() {
        TermuxService service = mActivity.getTermuxService();
        int size = (service == null) ? 0 : service.getTermuxSessionsSize();
        if (size == 0) {
            mActiveIndex = -1;
            return -1;
        }
        if (mActiveIndex < 0 || mActiveIndex >= size) {
            mActiveIndex = repairActiveIndex(service, size);
        }
        return mActiveIndex;
    }

    /** Pager position at the left edge from the latest scroll callback. */
    public int getPagerScrollPosition() {
        return mLastScrollPos;
    }

    /** Fraction, 0..1, by which the page after {@link #getPagerScrollPosition()} has entered. */
    public float getPagerScrollOffset() {
        return mLastScrollOffset;
    }

    /** True while the pager is being dragged or is settling onto a page. */
    public boolean isPagerScrollInProgress() {
        return mTerminalPager != null
            && mTerminalPager.getScrollState() != ViewPager2.SCROLL_STATE_IDLE;
    }

    /**
     * @return the session at a pager position, or null when the position is out of range or holds
     *         the trailing placeholder page.
     */
    @Nullable
    public TerminalSession getSessionAtPage(int position) {
        return terminalSessionAt(mActivity.getTermuxService(), position);
    }

    private int repairActiveIndex(@NonNull TermuxService service, int size) {
        // Self-heal. Prefer the pager's own parked index, then the session of the view the
        // activity points at. Never leave an out-of-range value in place.
        int idx = mTerminalPager != null ? mTerminalPager.getCurrentItem() : -1;
        if (idx < 0 || idx >= size) {
            TerminalView view = mActivity.getTerminalView();
            TerminalSession shown = view != null ? view.getCurrentSession() : null;
            idx = TermuxService.indexOfSession(service, shown);
        }
        return idx >= 0 && idx < size ? idx : size - 1;
    }

    /**
     * @return true while {@code session} is still in the service's live session list.
     * Used to tell a still-valid cached view apart from one showing a just-killed session —
     * the difference between "the tab strip highlights the wrong tab" and "highlights nothing".
     */
    public boolean isSessionLive(@Nullable TerminalSession session) {
        return TermuxService.indexOfSession(mActivity.getTermuxService(), session) >= 0;
    }

    /** Park the pager for a tab drag: drop the placeholder and close it to finger input. */
    public void prepareTabReorder() {
        if (mTerminalPager == null) {
            return;
        }
        mStripDriveActive = false;
        mStripDriveRestorePending = false;
        cancelPlaceholder();
        mTerminalPager.setUserInputEnabled(false);
        RecyclerView pagerRv = getPagerRecyclerView();
        if (pagerRv != null) {
            pagerRv.stopScroll();
        }
        if (mOverscroll != null) {
            mOverscroll.reset();
        }
    }

    /** Re-arm the placeholder and pager input after a drop or cancel. */
    public void finishTabReorder() {
        if (mTerminalPager == null) {
            return;
        }
        rearmPlaceholderAfterStripDrive();
    }

    /**
     * Start a strip-driven pager gesture. Drop the trailing placeholder while the strip owns
     * the drag so an inner-RecyclerView fling at the last real tab cannot land on page N and
     * commit a new session; {@link #finishStripDrive()} restores it after the settle.
     */
    public void beginStripDrive() {
        if (mTerminalPager == null || mTerminalPagerAdapter == null) {
            return;
        }
        // A retry supersedes any restore that was waiting for the previous settle.
        mStripDriveRestorePending = false;
        mStripDriveActive = true;
        if (mTerminalPagerAdapter.isPlaceholderActive()) {
            final int placeholderIndex = mTerminalPagerAdapter.getPlaceholderIndex();
            if (mTerminalPager.getCurrentItem() < placeholderIndex) {
                deactivatePlaceholder();
                updatePagerUserInputEnabled();
            }
        }
    }

    private void deactivatePlaceholder() {
        mTerminalPagerAdapter.setPlaceholderActive(false);
        withTabsController(tabs -> tabs.setPlaceholderActive(false));
    }

    /**
     * End a strip-driven pager gesture. The placeholder is re-armed only after the pager's
     * settle reaches IDLE, so inserting a page mid-settle cannot rewind ViewPager2's snap.
     */
    public void finishStripDrive() {
        if (!mStripDriveActive && !mStripDriveRestorePending) {
            return;
        }
        mStripDriveActive = false;
        if (mTerminalPager == null || mTerminalPagerAdapter == null) {
            mStripDriveRestorePending = false;
            return;
        }
        if (mTerminalPager.getScrollState() == ViewPager2.SCROLL_STATE_IDLE) {
            mStripDriveRestorePending = false;
            rearmPlaceholderAfterStripDrive();
        } else {
            mStripDriveRestorePending = true;
        }
    }

    /**
     * Mirror the coupled tab strip's elastic displacement on the pager. The controller scales it
     * from the strip's maximum overscroll to the pager's own maximum.
     */
    public void setTabStripOverscroll(float stripDisplacementPx, float stripMaxPullPx) {
        if (mOverscroll != null) {
            mOverscroll.setTabStripOverscroll(stripDisplacementPx, stripMaxPullPx);
        }
    }

    /** Stop mirroring the tab strip's over-drag on the pager. */
    public void clearTabStripOverscroll() {
        if (mOverscroll != null) {
            mOverscroll.clearTabStripOverscroll();
        }
    }

    /** Observe the pager's own elastic over-drag so the coupled strip can mirror it. */
    public void setOnPagerOverscrollListener(
            @Nullable PagerOverscrollController.OnPagerOverscrollListener listener) {
        mPagerOverscrollListener = listener;
        if (mOverscroll != null) {
            mOverscroll.setOnPagerOverscrollListener(listener);
        }
    }

    /** Re-evaluate the placeholder and pager input once a strip-driven settle is over. */
    private void rearmPlaceholderAfterStripDrive() {
        final int activeIndex = getActiveIndex();
        if (activeIndex >= 0) {
            managePlaceholderForPosition(activeIndex);
        }
        updatePagerUserInputEnabled();
    }

    /**
     * Move a session in the live model and its page in the adapter, keeping the same session
     * active. The adapter uses {@code notifyItemMoved}: a full sync sees equal session counts
     * and skips the reorder (see {@code syncWithServiceList}).
     */
    public void moveSession(int fromIndex, int toIndex) {
        TermuxService service = mActivity.getTermuxService();
        if (!isPagerReady(service)) {
            return;
        }

        final int size = service.getTermuxSessionsSize();
        if (!isValidMove(fromIndex, toIndex, size)) {
            return;
        }

        final TerminalSession active = resolveActiveSession(service);

        if (!service.moveTermuxSession(fromIndex, toIndex)) {
            return;
        }
        mTerminalPagerAdapter.moveSession(fromIndex, toIndex, service.getTermuxSessions());

        final int activeIndex = resolveActiveIndex(service, active, size);

        // The adapter moved under the same active session. Force the landing so the tab strip
        // is re-selected by identity even when the page number did not change.
        landOnSession(active, activeIndex, false);
    }

    private boolean isPagerReady(@Nullable TermuxService service) {
        return service != null && mTerminalPager != null && mTerminalPagerAdapter != null;
    }

    private static boolean isValidMove(int fromIndex, int toIndex, int size) {
        return fromIndex >= 0 && toIndex >= 0 && fromIndex < size && toIndex < size
                && fromIndex != toIndex;
    }

    @Nullable
    private TerminalSession resolveActiveSession(TermuxService service) {
        final TerminalSession active = getActiveSession();
        return active != null ? active : terminalSessionAt(service, mTerminalPager.getCurrentItem());
    }

    private int resolveActiveIndex(TermuxService service, @Nullable TerminalSession active,
                                   int size) {
        int activeIndex;
        if (active != null) {
            activeIndex = service.getIndexOfSession(active);
        } else {
            activeIndex = mTerminalPager.getCurrentItem();
        }
        if (activeIndex < 0 || activeIndex >= size) {
            activeIndex = Math.max(0, Math.min(mTerminalPager.getCurrentItem(), size - 1));
        }
        return activeIndex;
    }

    /**
     * @return the session the user is on, or null when there is none.
     * Always a <b>live</b> session: resolved from {@link #getActiveIndex()} against the
     * service's current list, never read off the cached {@code mTerminalView}.
     */
    @Nullable
    public TerminalSession getActiveSession() {
        TermuxService service = mActivity.getTermuxService();
        if (service == null) {
            // Pager/service not ready yet — fall back to the view cache, exactly like before.
            TerminalView view = mActivity.getTerminalView();
            return (view != null) ? view.getCurrentSession() : null;
        }
        int index = getActiveIndex();
        if (index >= 0) {
            TermuxSession termuxSession = service.getTermuxSession(index);
            if (termuxSession != null) {
                return termuxSession.getTerminalSession();
            }
        }
        // Last resort: the view cache, but only while the session it shows is still alive.
        TerminalView view = mActivity.getTerminalView();
        TerminalSession shown = (view != null) ? view.getCurrentSession() : null;
        if (TermuxService.indexOfSession(service, shown) >= 0) {
            return shown;
        }
        return null;
    }

    /**
     * Repaint the page of {@code session} if it is inside the pager's render window.
     *
     * <p>Called for every terminal output callback. The active-view path used to be the only
     * consumer, which left the neighbouring page visible mid-swipe frozen at its last active
     * frame: its emulator received the output, but no view repainted it. The pager now owns the
     * decision while a scroll is in progress, so both pages actually on screen stay live.
     *
     * @return {@code true} when the pager owns the decision (the caller must not fall back to
     *         repainting the active view), {@code false} before the pager has been populated.
     */
    public boolean onSessionTextChanged(@NonNull TerminalSession session) {
        if (!mRenderWindowReady) {
            return false;
        }
        if (session == mRenderSessionA || session == mRenderSessionB) {
            repaintRenderPage(session);
        }
        return true;
    }

    /** Repaint one page that is currently inside the render window. */
    private void repaintRenderPage(@NonNull TerminalSession session) {
        TerminalView view = (mTerminalPagerAdapter != null)
                ? mTerminalPagerAdapter.getViewForSession(session) : null;
        if (view == null) {
            // The active view is also reachable while the adapter's session->view map has not
            // caught up yet (e.g. a page bound in the same frame as the first output chunk).
            TerminalView active = mActivity.getTerminalView();
            if (active != null && active.getCurrentSession() == session) {
                view = active;
            }
        }
        if (view != null) {
            view.onScreenUpdated();
        }
    }

    /**
     * Replace the render window. A page that ENTERS the window is repainted once, so output that
     * arrived while it was off screen is applied before the pager reveals it; the page that was
     * already inside is left alone (its next output callback repaints it as usual).
     */
    private void setRenderWindow(@Nullable TerminalSession a, @Nullable TerminalSession b) {
        if (a == b) {
            b = null;
        }
        // Keep the adapter's exposed pair in sync even when the render pair did not change: the
        // adapter may have been created after the manager already resolved its first window.
        if (mTerminalPagerAdapter != null) {
            mTerminalPagerAdapter.setVisibleSessions(a, b);
        }
        if (isSameRenderWindow(a, b)) {
            return;
        }
        final TerminalSession previousA = mRenderSessionA;
        final TerminalSession previousB = mRenderSessionB;
        mRenderSessionA = a;
        mRenderSessionB = b;
        mRenderWindowReady = true;
        if (isNewPage(a, previousA, previousB)) {
            repaintRenderPage(a);
        }
        if (isNewPage(b, previousA, previousB)) {
            repaintRenderPage(b);
        }
    }

    private boolean isSameRenderWindow(TerminalSession a, TerminalSession b) {
        return mRenderWindowReady && a == mRenderSessionA && b == mRenderSessionB;
    }

    private static boolean isNewPage(TerminalSession page, TerminalSession previousA,
                                     TerminalSession previousB) {
        return page != null && page != previousA && page != previousB;
    }

    /**
     * Resolve the render window from the two pages exposed by the current scroll position.
     * A page sitting exactly at offset 0 is alone on screen; as soon as the offset leaves it, the
     * adjacent page is visible too. Offset 1 is the boundary frame where the page at
     * {@code position} has just left the viewport, so only {@code position + 1} is visible.
     */
    private void updateRenderWindowForScroll(int position, float positionOffset) {
        TermuxService service = mActivity.getTermuxService();
        if (service == null) {
            setRenderWindow(null, null);
            return;
        }
        final int size = service.getTermuxSessionsSize();
        if (size == 0 || position >= size) {
            // No real page at/after `size`: that slot is the trailing placeholder, which shows no
            // terminal. Keeping the last real session here would repaint a fully clipped page.
            setRenderWindow(null, null);
            return;
        }
        final int first = (positionOffset >= 1f) ? position + 1 : Math.max(0, position);
        if (first >= size) {
            setRenderWindow(null, null);
            return;
        }
        // position + 1 is a real session only while the offset is strictly inside the page pair
        // and the next slot is not the trailing placeholder (which resolves to null).
        final TerminalSession a = terminalSessionAt(service, first);
        final TerminalSession b = (positionOffset > 0f && positionOffset < 1f && first + 1 < size)
                ? terminalSessionAt(service, first + 1) : null;
        setRenderWindow(a, b);
    }

    /** Collapse the render window onto one page, for a jump that produces no scroll callbacks. */
    private void setRenderWindowForPage(int position) {
        TermuxService service = mActivity.getTermuxService();
        if (service == null || service.getTermuxSessionsSize() == 0) {
            setRenderWindow(null, null);
            return;
        }
        final int size = service.getTermuxSessionsSize();
        if (position < 0 || position >= size) {
            // Out of range means either no page has been selected yet or the settled item is the
            // trailing placeholder. Neither has a terminal to keep live.
            setRenderWindow(null, null);
            if (mTerminalPagerAdapter != null) {
                mTerminalPagerAdapter.onPagerAtRest(null);
            }
            return;
        }
        final TerminalSession settled = terminalSessionAt(service, position);
        setRenderWindow(settled, null);
        // The close target is only pending until the pager really settles on it. Clearing it here
        // (rather than at selection time) keeps the page being left from reclaiming the live grid
        // while the close is still scrolling it away.
        if (mTerminalPagerAdapter != null) {
            mTerminalPagerAdapter.onPagerAtRest(settled);
        }
    }

    /**
     * Move the pager onto {@code session} <b>before</b> the page it is currently showing is removed
     * from the adapter, and without any animation.
     *
     * <p>Removing the page the pager is anchored on is the one case {@code ViewPager2} +
     * {@code RecyclerView} handle badly (measured on device, trace {@code PAGERDBG}): the layout
     * keeps the removed ViewHolder (pos=-1) attached as its anchor, the activity's state is right
     * but the screen is wrong — the closed terminal stays visible and the first scroll snaps
     * everything into place. {@code setCurrentItem()} cannot repair that afterwards: it returns
     * early when the target equals {@code mCurrentItem} and the pager is idle
     * ({@code setCurrentItemInternal} in ViewPager2 1.1.0), which is exactly the case after a
     * close — the parked index is still the dead page's index.
     *
     * <p>Moving off the doomed page first turns the removal into the well-behaved case ("content
     * shifted under a stable anchor"). The {@code setCurrentItem()} here is not the no-op above
     * because its target differs from the parked page.
     *
     * <p><b>This DOES run a landing.</b> {@code setCurrentItem(target, false)} dispatches
     * {@code onPageSelected(target)} <em>synchronously</em> (ScrollEventAdapter.notifyProgrammaticScroll),
     * so the full {@link #onTerminalPageSelected} bookkeeping runs here — with the doomed session
     * still in the list — and again after the removal. Safe only because the landing is total and
     * idempotent. Do not suppress the callback without measuring: leaving the activity on the
     * doomed page's view is the bug this exists to fix.
     */
    public void parkOnSessionBeforeRemoval(@Nullable TerminalSession session) {
        if (session == null || mTerminalPager == null) {
            return;
        }
        final int index = TermuxService.indexOfSession(mActivity.getTermuxService(), session);
        if (index < 0 || index == mTerminalPager.getCurrentItem()) {
            return;
        }
        landOnSession(session, index, false);
    }

    /**
     * Make {@code session} the visible page.
     *
     * <p>Before the service is bound the request is parked for the next
     * {@link #syncTerminalPagerToService()}: a bubble window reaches {@code onCreate} before its bind
     * completes, so resolving eagerly would land on the wrong tab.
     *
     * @return {@code true} if it is the page now shown.
     */
    public boolean selectSession(@Nullable TerminalSession session) {
        if (session == null || mTerminalPager == null) {
            return false;
        }
        TermuxService service = mActivity.getTermuxService();
        if (service == null) {
            mPendingInitialSession = session;
            return false;
        }
        int index = service.getIndexOfSession(session);
        if (index < 0) {
            return false;
        }   // the session died; leave the window where it is
        return landOnSession(session, index, false) >= 0;
    }

    @Nullable
    private RecyclerView getPagerRecyclerView() {
        if (mTerminalPager == null) {
            return null;
        }
        return (RecyclerView) mTerminalPager.getChildAt(0);
    }

    /**
     * Run {@code action} with the {@link TermuxSessionTabsController}, if one is available, so
     * callers do not each have to repeat the null-safe {@code getTermuxSessionTabsController()} dance.
     */
    private void withTabsController(Consumer<TermuxSessionTabsController> action) {
        TermuxSessionTabsController tabs = mActivity.getTermuxSessionTabsController();
        if (tabs != null) {
            action.accept(tabs);
        }
    }

    /**
     * Run {@code action} with the directory picker, if one is available, so callers do not each
     * have to repeat the null-safe {@link #getDirectoryPicker()} dance.
     */
    private void withDirectoryPicker(Consumer<DirectoryPickerController> action) {
        DirectoryPickerController picker = getDirectoryPicker();
        if (picker != null) {
            action.accept(picker);
        }
    }

    private boolean withDirectoryPickerBool(Predicate<DirectoryPickerController> query) {
        DirectoryPickerController picker = getDirectoryPicker();
        return picker != null && query.test(picker);
    }

    /** The session at {@code index} in the service's list, or null when there is none. */
    @Nullable
    private static TerminalSession terminalSessionAt(@Nullable TermuxService service, int index) {
        if (service == null) {
            return null;
        }
        TermuxSession termuxSession = service.getTermuxSession(index);
        return (termuxSession != null) ? termuxSession.getTerminalSession() : null;
    }

    /**
     * True while a cold-start session is being initialized on a background thread
     * (emulator subprocess creation, which involves a blocking fork()).  When set,
     * {@link #syncTerminalPagerToService()} skips {@code setCurrentItem()} so the pager layout pass
     * does not call {@code JNI.createSubprocess()} on the UI thread.  Cleared once the background
     * init completes and the page is selected normally.
     */
    private volatile boolean mColdStartSessionPending = false;

    public void setColdStartSessionPending(boolean pending) {
        mColdStartSessionPending = pending;
    }

    /**
     * Apply the user-configured terminal margins (from the "terminal-margin-left" /
     * "terminal-margin-top" / "terminal-margin-right" / "terminal-margin-bottom" settings) to
     * every terminal page inside the pager.
     * <p/>
     * The margins are applied to the TerminalView of each page — NOT to the pager container.
     * With the margins on the container, the pager itself is inset from the screen edges and
     * a horizontal swipe clips the neighbouring page at the container boundary instead of
     * revealing it edge-to-edge. Applying them per-page keeps the pager full-bleed while each
     * terminal screen keeps its own inset from the screen edges.
     *
     * @param leftDp   left margin in dp.
     * @param topDp    top margin in dp.
     * @param rightDp  right margin in dp.
     * @param bottomDp bottom margin in dp.
     */
    public void setTerminalMargins(int leftDp, int topDp, int rightDp, int bottomDp) {
        if (mTerminalPagerAdapter != null)
        {
            mTerminalPagerAdapter.setTerminalMargins(leftDp, topDp, rightDp, bottomDp);
        }
    }

    /**
     * @return the terminal margins currently applied to each page, in pixels, in
     *         left/top/right/bottom order. Zero before the adapter exists.
     */
    @NonNull
    public int[] getTerminalMarginsPx() {
        return mTerminalPagerAdapter != null
                ? mTerminalPagerAdapter.getTerminalMarginsPx()
                : new int[4];
    }

    /**
     * Push the terminal background transparency (0 = opaque, 50 = maximum) to every page.
     *
     * @param percent transparency percentage.
     */
    public void setTerminalBackgroundTransparency(int percent) {
        if (mTerminalPagerAdapter != null)
        {
            mTerminalPagerAdapter.setTerminalBackgroundTransparency(percent);
        }
    }

    /**
     * Show or hide the OSC 9;4 strip at the top edge of every terminal page.
     *
     * <p>The activity hides it while the system status bar is visible, because it paints the
     * progress into the status bar itself, and shows it again in fullscreen.</p>
     */
    public void setDrawProgressStrip(boolean draw) {
        if (mTerminalPagerAdapter != null)
        {
            mTerminalPagerAdapter.setDrawProgressStrip(draw);
        }
    }

    /** Push the stretched-glyph-grid setting to every terminal page. */
    public void setStretchGlyphGrid(boolean stretch) {
        if (mTerminalPagerAdapter != null)
        {
            mTerminalPagerAdapter.setStretchGlyphGrid(stretch);
        }
    }

    /**
     * True while the pager is being dragged by the user (a real swipe gesture), as opposed to a
     * programmatic {@code setCurrentItem()} (the "+" button, an ordinary-mode tab tap, a
     * shortcut).
     * Neither a programmatic smooth scroll nor an instant jump passes through DRAGGING; for the
     * instant jump the IME-suppression guard is still raised in {@code setCurrentSession()} and
     * lowered in {@code onTerminalPageSelected()}. The trailing placeholder page is only meant to
     * be committed into a real session when the user SWIPES onto it — never by a programmatic
     * scroll that happens to land on its index (exactly what {@code addNewSession} does after
     * appending a session, whose index coincides with the placeholder index). Guarded so a
     * programmatic scroll onto the placeholder slot does not spawn a phantom duplicate session.
     */
    private boolean mUserScrollInProgress = false;

    /**
     * True while a tab-strip gesture is driving the pager through a fake drag. The trailing
     * placeholder is suspended for the gesture so the pager's settle fling cannot land on it and
     * commit a new session as a side effect of scrolling the strip.
     */
    private boolean mStripDriveActive;
    /** Placeholder restoration deferred until the strip-driven pager reaches IDLE. */
    private boolean mStripDriveRestorePending;

    /**
     * Last scroll position/offset forwarded to the tab strip during a drag. Cached in
     * instance fields so the onPageScrolled forwarder can be a single non-capturing lambda instead
     * of allocating a fresh Consumer + boxing the float on every swipe frame (60–120/s).
     */
    private int mLastScrollPos;
    private float mLastScrollOffset;

    /** Single non-capturing lambda reused every swipe frame to forward scroll progress. */
    private final Consumer<TermuxSessionTabsController> mScrollForwarder =
            tabs -> tabs.onPageScrolled(mLastScrollPos, mLastScrollOffset);

    // ── right-swipe directory picker ────────────────────────────────────────────────────────
    //
    // Needs two things the pager does not otherwise expose: the finger's VERTICAL position
    // over the whole gesture, and the moment the placeholder page starts to appear. Gathered
    // here because this owns both the pager's touch stream and its scroll callback.

    /** Last raw Y seen on the pager, px. Kept up to date on every ACTION_MOVE. */
    private float mFingerRawY;
    /** True between ACTION_DOWN and ACTION_UP/CANCEL of a pager gesture. */
    private boolean mFingerDown;
    /**
     * True once the anchor has been latched for the current gesture. The anchor is the finger's
     * vertical position at the moment the placeholder appears, captured ONCE: the list must stay
     * put while the finger moves over it, so the release position — not the touch-down
     * position — selects a directory.
     */
    private boolean mAnchorLatched;
    /** Directory resolved on ACTION_UP, or null when the release was outside the list rows. */
    @Nullable
    private String mPendingPickDirectory;
    /** True once ACTION_UP resolved a pick for the current gesture. */
    private boolean mPendingPickReady;
    /**
     * Directory picked from a history row whose pick must survive the gesture's bookkeeping.
     *
     * <p>{@link #mPendingPickDirectory} is cleared by {@link #endPickerGesture()}, and on a slow
     * release the pager dispatches IDLE <em>before</em> it starts the snap that decides where the
     * page goes — so the natural pending pick is gone by the time the settle is under way. A pick
     * taken over a row must outlive that, because it is what forces the commit through. Cleared as
     * soon as the commit consumes it, on the next {@code ACTION_DOWN}, or when the forced scroll is
     * abandoned.
     */
    @Nullable
    private String mForcedPickDirectory;
    /** True when the release happened over a history row and the commit is therefore mandatory. */
    private boolean mForcedPickPending;
    /** Reused location buffer for {@link #rawToPageY(float)} — avoids an int[2] per touch event. */
    private final int[] mPagerLocation = new int[2];
    /**
     * True once {@link #mPagerLocation} has been latched for the current gesture.
     *
     * <p>{@code getLocationOnScreen()} walks the whole parent chain, and it was being called on every
     * {@code ACTION_MOVE}. The pager's position on screen cannot change during a horizontal swipe
     * (the elastic over-drag displaces the RecyclerView's content, not the pager itself), so one
     * lookup per gesture is enough. Cleared on {@code ACTION_DOWN}, which is also what re-latches it
     * after anything that could have moved the pager between gestures (IME, toolbar).
     */
    private boolean mPagerLocationValid;

    /**
     * The pager's touch stream, used to track the finger's vertical position and to resolve the
     * selection on release.
     *
     * <p>An {@link RecyclerView.OnItemTouchListener} on the pager's inner RecyclerView is the only
     * hook that sees BOTH ends of the gesture. {@code PagerOverscrollController} works off
     * unconsumed scroll deltas and never sees a coordinate; a plain {@code OnTouchListener} on the
     * pager is only consulted once the RecyclerView has taken over the stream, so it misses
     * ACTION_DOWN. The interception this listener rides on is not suppressed for a horizontal drag:
     * {@code TerminalView} raises {@code requestDisallowInterceptTouchEvent(true)} only when it
     * decides the gesture is a vertical history scroll, and explicitly ignores the horizontal axis
     * so the ViewPager2 can page.
     */
    private final RecyclerView.OnItemTouchListener mPickerTouchListener =
            new RecyclerView.OnItemTouchListener() {
                @Override
                public boolean onInterceptTouchEvent(@NonNull RecyclerView rv, @NonNull MotionEvent e) {
                    switch (e.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            mFingerDown = true;
                            mAnchorLatched = false;
                            clearPendingPick();
                            // Re-latch the pager's screen position for this gesture: everything that
                            // follows (the anchor and every updateFinger) reads it, and one lookup per
                            // gesture is enough while the pager itself is not moving.
                            mPagerLocationValid = false;
                            mFingerRawY = e.getRawY();
                            // Make the directory history complete BEFORE the menu is built from it —
                            // see recordCurrentDirectoryForPicker().
                            recordCurrentDirectoryForPicker();
                            break;
                        case MotionEvent.ACTION_MOVE:
                            mFingerRawY = e.getRawY();
                            if (mAnchorLatched) {
                                withDirectoryPicker(picker ->
                                        picker.updateFinger(rawToPageY(mFingerRawY)));
                            }
                            break;
                        case MotionEvent.ACTION_UP:
                            mFingerRawY = e.getRawY();
                            if (mAnchorLatched) {
                                DirectoryPickerController picker = getDirectoryPicker();
                                final float pageY = rawToPageY(mFingerRawY);
                                // null = "not on a row" = the default working directory. Resolved
                                // here, on release, because onPageSelected (which commits) only runs
                                // on the settle's first frame — too late to read the finger.
                                mPendingPickDirectory =
                                        (picker != null) ? picker.resolvePick(pageY) : null;
                                mPendingPickReady = true;
                                // Released over a row: the new tab opens whatever the drag distance
                                // was, and the unselected rows fade out while it does. See
                                // armForcedPick() — the fade belongs to the opening, not to the
                                // release, so a swipe that creates nothing leaves the list alone.
                                if (mPendingPickDirectory != null) {
                                    armForcedPick(mPendingPickDirectory);
                                }
                            }
                            mFingerDown = false;
                            break;
                        case MotionEvent.ACTION_CANCEL:
                            mFingerDown = false;
                            clearPendingPick();
                            break;
                    }
                    return false;
                }

                @Override
                public void onTouchEvent(@NonNull RecyclerView rv, @NonNull MotionEvent e) { }

                @Override
                public void onRequestDisallowInterceptTouchEvent(boolean disallowIntercept) { }
            };

    /**
     * Cached value of the "swipe rightmost tab for new session" preference (P1). Read once and kept
     * fresh via a SharedPreferences listener, so onPageSelected() no longer hits disk on every
     * settle. The separate MAX_SESSIONS check stays live (it depends on the session count).
     */
    private boolean mSwipeRightmostNewTabEnabled = true;
    /** SharedPreferences holding the placeholder preference; registered for change events. */
    private SharedPreferences mPrefs;
    /** Keeps {@link #mSwipeRightmostNewTabEnabled} fresh without re-reading disk on every settle. */
    private final SharedPreferences.OnSharedPreferenceChangeListener mPrefsListener =
            (sp, key) -> {
                if (TermuxAppConstants.Preferences.SWIPE_RIGHTMOST_NEW_TAB.equals(key)) {
                    mSwipeRightmostNewTabEnabled = sp.getBoolean(TermuxAppConstants.Preferences.SWIPE_RIGHTMOST_NEW_TAB, true);
                }
            };

    public boolean isColdStartSessionPending() {
        return mColdStartSessionPending;
    }

    /**
     * @param activity The owning {@link TermuxActivity}.
     * @param pager    The {@link ViewPager2} hosting the session pages (resolved by the activity via
     *                {@code findViewById(R.id.terminal_view_pager)} before construction).
     */
    public SessionPagerManager(@NonNull TermuxActivity activity, @NonNull ViewPager2 pager) {
        mActivity = activity;
        mTerminalPager = pager;
        mSwitchCoordinator = new SessionSwitchCoordinator(pager);
        mSwitchCoordinator.setOnAborted(this::onSwitchPreparationAborted);
    }

    /** A failed/superseded worker result ends its input transaction without a landing. */
    private void onSwitchPreparationAborted() {
        mActivity.cancelTabSwitchInputTransaction();
        // The pager may already be parked on the new active page even though the styling
        // preparation never produced a landing. Claim its geometry here so an instant tab switch
        // (no scroll callbacks and no applyPreparedLanding) cannot leave the active page with
        // size authority still released. The adapter's gates still apply.
        if (mTerminalPagerAdapter != null) {
            mTerminalPagerAdapter.onSessionLanded(getActiveSession());
        }
        clearUiPageSwitchIfAtRest();
    }

    /** Clear the UI-only page-switch latch once no landing is pending and the pager is at rest. */
    private void clearUiPageSwitchIfAtRest() {
        if (mTerminalPager == null || mSwitchCoordinator.hasPending()) {
            return;
        }
        if (mTerminalPager.getScrollState() != ViewPager2.SCROLL_STATE_IDLE) {
            return;
        }
        postClearUiPageSwitchWhenIdle();
    }

    /** Post the UI-only page-switch latch release once the pager is at rest. */
    private void postClearUiPageSwitchWhenIdle() {
        mTerminalPager.post(() -> {
            if (mTerminalPager.getScrollState() == ViewPager2.SCROLL_STATE_IDLE
                    && !mSwitchCoordinator.hasPending()) {
                mActivity.setTerminalPageSwitchInProgress(false);
            }
        });
    }

    /**
     * Initialise the horizontal session pager. The adapter starts empty; sessions are pushed in
     * once the {@link TermuxService} is connected (see {@link TermuxActivity#onServiceConnected}).
     */
    public void setup() {
        if (mActivity.getTermuxService() != null) {
            mTerminalPagerAdapter = new TerminalPagerAdapter(mActivity, mActivity.getTermuxTerminalViewClient(),
                    mActivity.getTermuxService().getTermuxSessions());
        } else {
            // No sessions yet — an empty backing list; onServiceConnected repopulates it.
            mTerminalPagerAdapter = new TerminalPagerAdapter(mActivity, mActivity.getTermuxTerminalViewClient(),
                    new java.util.ArrayList<>());
        }
        mTerminalPager.setAdapter(mTerminalPagerAdapter);
        // Event-driven re-point of the activity's active TerminalView whenever a page is bound;
        // replaces the old "wait for attach with a 300 ms safety net" which could never fire for
        // an already-attached view and stranded the activity on a dead session.
        mTerminalPagerAdapter.setOnPageBoundListener(this::onPageBound);
        // Bind is NOT the only way a page becomes available: RecyclerView re-attaches a ViewHolder
        // from its view cache WITHOUT re-binding it, so onPageBound never fires on a far jump
        // (measured: PAGEDUMP tv=null, focus term NPE). Attach is delivered whatever brought the
        // holder back, so it is the signal the active-view pointer must key on.
        final RecyclerView attachRv = getPagerRecyclerView();
        if (attachRv != null) {
            mAttachedPagerRecyclerView = attachRv;
            mChildAttachListener = new RecyclerView.OnChildAttachStateChangeListener() {
                @Override
                public void onChildViewAttachedToWindow(@NonNull View child) {
                    RecyclerView.ViewHolder vh = attachRv.getChildViewHolder(child);
                    if (!(vh instanceof TerminalPagerAdapter.TerminalPageViewHolder)) {
                        return;
                    }
                    TerminalView attachedView = ((TerminalPagerAdapter.TerminalPageViewHolder) vh).mTerminalView;
                    if (attachedView == null) {
                        return;
                    }
                    TerminalSession attachedSession = attachedView.getCurrentSession();
                    // Idempotent: onPageBound only writes when this page IS the active one.
                    if (attachedSession != null) {
                        onPageBound(attachedSession, attachedView);
                    }
                }

                @Override
                public void onChildViewDetachedFromWindow(@NonNull View child) {
                    // A structural detach of the page that owned focus/IME during a switch is
                    // marked on the active transaction so the platform's HIDE is classified as
                    // STRUCTURAL_DETACH instead of a user action.
                    mActivity.onPagerChildDetached(child);
                }
            };
            attachRv.addOnChildAttachStateChangeListener(mChildAttachListener);
        }
        // With fewer than two sessions there is nothing to swipe between, so disable user input
        // to suppress the stretch/bounce edge-effect animation on a horizontal drag.
        updatePagerUserInputEnabled();
        // Keep the neighbouring page bound so a horizontal swipe reveals the adjacent session
        // LIVE. With the default limit 0 the neighbour is only created mid-drag and shows up
        // empty, which reads as an abrupt snap.
        mTerminalPager.setOffscreenPageLimit(1);

        // Disable the RecyclerView item animator so the trailing placeholder page appears and
        // disappears instantly rather than sliding in — it must read as a normal tab page, not a popup.
        final RecyclerView pagerRv = getPagerRecyclerView();
        if (pagerRv != null) {
            mAttachedPagerRecyclerView = pagerRv;
            pagerRv.setItemAnimator(null);
            // Finger tracking for the right-swipe directory picker (see mPickerTouchListener).
            pagerRv.addOnItemTouchListener(mPickerTouchListener);
            // Elastic over-drag on the first/last page. NOTE: this REPLACES the old
            // setOverScrollMode(OVER_SCROLL_NEVER) — that switch also disabled the plumbing the
            // rubber band is measured with (scrollByInternal skips pullGlows() and ViewFlinger
            // skips absorbGlows() when the mode is NEVER). The stock edge animation cannot come
            // back: the controller installs an EdgeEffect spy that never calls super.onPull().
            mOverscroll = PagerOverscrollController.install(mTerminalPager);
            if (mOverscroll != null && mPagerOverscrollListener != null) {
                mOverscroll.setOnPagerOverscrollListener(mPagerOverscrollListener);
            }
        }

        // Apply margins/transparency from the live properties: TermuxActivity.setMargins() runs
        // in onCreate() before this manager exists on first launch. Later changes arrive via
        // TermuxActivity.setMargins() / applyTerminalTransparency().
        setTerminalMargins(mActivity.getProperties().getTerminalMarginLeft(),
                mActivity.getProperties().getTerminalMarginTop(),
                mActivity.getProperties().getTerminalMarginRight(),
                mActivity.getProperties().getTerminalMarginBottom());
        setTerminalBackgroundTransparency(mActivity.getProperties().getTerminalBackgroundTransparency());
        setStretchGlyphGrid(mActivity.getPreferences() != null
            && mActivity.getPreferences().isTerminalStretchGlyphGridEnabled());

        mPageChangeCallback = new ViewPager2.OnPageChangeCallback() {
            @Override
            public void onPageScrollStateChanged(int state) {
                // Track whether the user is physically dragging. A programmatic setCurrentItem()
                // never passes through DRAGGING, so onPageSelected() can tell a user swipe onto
                // the placeholder apart from a programmatic scroll that lands on its index.
                if (state == ViewPager2.SCROLL_STATE_DRAGGING) {
                    mUserScrollInProgress = true;
                    // A user swipe releases the reserved right-edge pin. This re-enables
                    // onPageScrolled()'s finger-follow instant scroll.
                    withTabsController(tabs -> tabs.setEndScrollReserved(false));
                    // A previous landing committed its selection; this new gesture takes the
                    // intermediate appearance back from the selection animators.
                    withTabsController(TermuxSessionTabsController::onPageDragStarted);
                } else if (state == ViewPager2.SCROLL_STATE_IDLE) {
                    mUserScrollInProgress = false;
                    // Gesture over — drop the picker overlay. Safe to clear the pending pick:
                    // commitPlaceholderToSession() already consumed it (onPageSelected is
                    // dispatched on the settle's FIRST frame; IDLE only arrives at its end).
                    endPickerGesture();
                    // The scroll is over, so only the settled page is still on screen. Skipped for
                    // the spurious IDLE a forced commit emits mid-settle: the real one follows.
                    if (!mForcedPickPending) {
                        // Snapshot before onPagerIdle(): applying the prepared landing may clear
                        // the flag, but this same callback must still skip the deferred hand-off.
                        final boolean deferredInput = mLandingInputHandoffDeferred;
                        // Apply any landing result prepared on the switch worker while the
                        // animation was running, now that the pager is at rest.
                        mSwitchCoordinator.onPagerIdle();
                        mActivity.getTermuxTerminalSessionClient()
                                .onPagerSettled(mSwitchCoordinator.hasPending());
                        setRenderWindowForPage(mTerminalPager.getCurrentItem());
                        // A page bound for the active session mid-settle got its pointer updated
                        // immediately; its size claim and focus hand-off wait until here.
                        TerminalView pendingView = mActivity.consumePendingBoundActiveView();
                        if (pendingView != null && pendingView.getCurrentSession() == getActiveSession()) {
                            reassertLandedPageSize(pendingView);
                            if (!deferredInput) {
                                mActivity.onActivePageViewAvailable(pendingView);
                            }
                            mActivity.refreshTerminalViewUi();
                        }
                        // At rest the active session owns the whole band again. The final
                        // onPageScrolled() already lands at offset 0, but a tab jump can finish
                        // without one, so refresh here as well.
                        mActivity.onPagerScrollProgress();
                    }
                }

                // UI-only page-switch latch for the tab strip's drag/click guards: raised for
                // the whole gesture (DRAGGING/SETTLING) and lowered once the pager is at rest.
                // It has no IME role; keyboard decisions live in ImeStateController.
                if (state == ViewPager2.SCROLL_STATE_DRAGGING
                        || state == ViewPager2.SCROLL_STATE_SETTLING) {
                    mActivity.setTerminalPageSwitchInProgress(true);
                } else if (state == ViewPager2.SCROLL_STATE_IDLE) {
                    // A forced commit emits a spurious IDLE before the real one; keep the latch
                    // up until the settle truly ends.
                    if (mForcedPickPending) {
                        mActivity.setTerminalPageSwitchInProgress(true);
                    } else if (!mSwitchCoordinator.hasPending()) {
                        postClearUiPageSwitchWhenIdle();
                    }
                    // Otherwise the prepared landing (or its abort callback) clears the latch.
                    // onPageScrolled() owns the floating button's margin while the pager
                    // scrolls; without this a cancelled swipe would leave it at a stale offset.
                    mTerminalPager.post(() -> mActivity.updateFloatingButtonMargin());
                    // If the swipe was cancelled (released back to the same page),
                    // onPageSelected never fires and the tab strip may be left in an
                    // intermediate blended state. Reset to clean selection state here.
                    withTabsController(tabs -> tabs.resetPageSelection(mTerminalPager.getCurrentItem()));
                    // A strip-driven gesture restored the placeholder only after this settle
                    // finished, so the insert cannot perturb ViewPager2's snap target.
                    if (mStripDriveRestorePending) {
                        mStripDriveRestorePending = false;
                        rearmPlaceholderAfterStripDrive();
                    }
                }
            }

            @Override
            public void onPageScrolled(int position, float positionOffset, int positionOffsetPixels) {
                // Keep both pages the finger has exposed live. This runs before the pager draws the
                // next frame, so a neighbour that just entered the screen is repainted with any
                // output it received while it was off screen.
                updateRenderWindowForScroll(position, positionOffset);
                // Forward intermediate scroll progress to the tab strip so the selection
                // highlight follows the finger. Cached fields + single non-capturing lambda —
                // no Consumer/Float allocation per swipe frame.
                mLastScrollPos = position;
                mLastScrollOffset = positionOffset;
                // The status bar is a single window layer, so it cannot slide with the pager by
                // itself. Repaint its progress band from this scroll position: the page being
                // left and the page entering are drawn at their own horizontal offsets.
                mActivity.onPagerScrollProgress();
                withTabsController(mScrollForwarder);
                // Update floating button margin for intermediate scroll state
                updateFloatingButtonMarginForScroll(position, positionOffset);

                // How much of the placeholder page is on screen, 0…1, or -1 when there is no
                // overlay. Derived ONCE — it is a pure function of the scroll callback, and both
                // consumers below used to recompute it.
                final float reveal = revealFor(position, positionOffset);

                // Keep the placeholder content tracking the page it lives on. Applied
                // SYNCHRONOUSLY on every callback while an overlay exists: the settle after
                // finger lift is driven by these very callbacks, so deferring by a frame (or
                // skipping when reveal reads 0) leaves the overlay a frame behind / stuck —
                // observed as snap-at-end or half-revealed menu on cancelled swipe.
                applyOverlayReveal(reveal);

                // First frame that reveals the placeholder — the finger's Y right now becomes
                // the anchor, latched once per gesture so the list stays put while the finger
                // travels (otherwise the release position could never select a different row).
                // Runs AFTER the reveal so the picker lays out against the current width.
                // Gated by shouldLatchAnchor(): mUserScrollInProgress keeps a programmatic
                // scroll off popping the menu; mFingerDown keeps a FLING off popping it (the
                // finger is already up — no anchor to latch, and the menu would be a flash of
                // unreachable UI). Both fall through to the new-tab default.
                if (shouldLatchAnchor(positionOffset, reveal)) {
                    latchAnchor();
                }
            }

            @Override
            public void onPageSelected(int position) {
                // If the gesture settled onto the trailing placeholder page, replace it with a
                // real new session. Only for a genuine USER SWIPE (mUserScrollInProgress) or a
                // forced pick — a programmatic setCurrentItem() (e.g. addNewSession() appending
                // a session whose index coincides with the placeholder index) must NOT commit
                // a (duplicate) session.
                if (mTerminalPagerAdapter != null && mTerminalPagerAdapter.isPlaceholderActive()
                        && position == mTerminalPagerAdapter.getPlaceholderIndex()) {
                    // mForcedPickPending: release was over a history row, so the tab opens even
                    // though the drag did not reach the placeholder. The settle is the pager's
                    // own (forceCommitOntoPlaceholder) and reports IDLE before it starts — hence
                    // mUserScrollInProgress is already false here.
                    if (mUserScrollInProgress || mForcedPickPending) {
                        commitPlaceholderToSession();
                    } else {
                        // Programmatic scroll onto the placeholder slot. Do NOT create a
                        // (duplicate) session, but DO resync the adapter with the live session
                        // list: while the placeholder was active, getItemCount() already
                        // accounted for it, so the normal sync-on-size-change was a no-op and
                        // the backing list never learned about the new real session. Without
                        // this the new session would never get a ViewHolder bound (UI hang).
                        cancelPlaceholder();
                        TermuxService service = mActivity.getTermuxService();
                        if (service != null) {
                            mTerminalPagerAdapter.syncWithServiceList(service.getTermuxSessions());
                        }
                        // Re-arm the placeholder if we landed on the last real tab and the
                        // feature is enabled, so a subsequent right-swipe can still add a session.
                        managePlaceholderForPosition(position);
                        onTerminalPageSelected(position);
                    }
                    return;
                }
                // Otherwise manage the placeholder: keep it while on the last real tab, drop it
                // when leaving, so a right-swipe always has a real "next page" to scroll into.
                managePlaceholderForPosition(position);
                onTerminalPageSelected(position);
            }
        };
        mTerminalPager.registerOnPageChangeCallback(mPageChangeCallback);

        // Cache the "swipe rightmost tab for new session" preference: read once here, kept
        // fresh via a listener so onPageSelected() never reads SharedPreferences per settle.
        mPrefs = mActivity.getSharedPreferences(TermuxAppConstants.Preferences.FILE_NAME, Context.MODE_PRIVATE);
        mSwipeRightmostNewTabEnabled = mPrefs.getBoolean(TermuxAppConstants.Preferences.SWIPE_RIGHTMOST_NEW_TAB, true);
        mPrefs.registerOnSharedPreferenceChangeListener(mPrefsListener);
    }

    /**
     * Populate the pager with the live session list and select the initial page. Called from
     * {@link TermuxActivity#onServiceConnected} once sessions exist. Honours a pending session requested
     * earlier by {@code setPendingInitialSession}, otherwise restores the stored/last session.
     */
    public void syncTerminalPagerToService() {
        TermuxService service = mActivity.getTermuxService();
        if (!isPagerReady(service)) {
            return;
        }

        // If a cold-start session is being initialized on a background thread, defer the
        // ENTIRE pager sync (both adapter population and page selection).  The emulator
        // subprocess (JNI.createSubprocess / fork) runs off the UI thread; once it completes,
        // the callback will call this method again with the flag cleared.  The adapter then
        // gets its items via syncWithServiceList() and the RecyclerView creates/binds the
        // ViewHolder for page 0.  At that point the session already has a running emulator,
        // so attachSession() → updateSize() will only resize, not fork again.
        if (mColdStartSessionPending) {
            return;
        }

        cancelStripPagerDriveIfNeeded();
        mTerminalPagerAdapter.syncWithServiceList(service.getTermuxSessions());

        final TerminalSession target = resolveSyncTarget();
        landAndManagePlaceholder(target, clampSessionIndex(service, target));

        // With fewer than two sessions there is nothing to swipe between, so disable
        // user input to suppress the stretch/bounce edge-effect animation on drag.
        updatePagerUserInputEnabled();
    }

    @Nullable
    private TerminalSession resolveSyncTarget() {
        if (mPendingInitialSession == null) {
            return mActivity.getTermuxTerminalSessionClient().getCurrentStoredSessionOrLast();
        }
        final TerminalSession target = mPendingInitialSession;
        mPendingInitialSession = null;
        return target;
    }

    private int clampSessionIndex(TermuxService service, @Nullable TerminalSession target) {
        int index = target != null ? service.getIndexOfSession(target) : 0;
        if (index < 0) {
            index = 0;
        }
        if (index >= service.getTermuxSessionsSize()) {
            index = service.getTermuxSessionsSize() - 1;
        }
        return index;
    }

    private void landAndManagePlaceholder(@Nullable TerminalSession target, int index) {
        if (index < 0) {
            return;
        }
        // The facade runs the startup landing explicitly: ViewPager2 does not fire
        // onPageSelected() for the initially-selected page, so the active-view pointer,
        // extra-keys target and IME focus would otherwise stay uninitialised.
        final int landed = landOnSession(target, index, false);
        // Mirror the onPageSelected() behaviour: if we land on the last tab with the
        // feature enabled, present the trailing placeholder page so a right-swipe works.
        if (landed >= 0 && !mColdStartSessionPending) {
            managePlaceholderForPosition(landed);
        }
    }

    /**
     * Enable/disable horizontal pager swipe based on how many pages are currently present.
     * With a single real session (and no placeholder) there is nothing to swipe between, so
     * stretch/bounce edge effects must be suppressed. The trailing placeholder page counts as a
     * page, so when the setting is on a single real session still has a "next page" to reveal.
     *
     * <p>With the over-terminal tab panel enabled, however, a horizontal drag is also the way to
     * reveal the panel. Keep pager input enabled for a single page in that case, even when the
     * right-swipe-to-create-tab placeholder is disabled: the drag then enters the pager's
     * DRAGGING state (showing the strip) and the existing elastic over-drag gives feedback before
     * springing back to the same page.</p>
     */
    private void updatePagerUserInputEnabled() {
        if (mTerminalPager == null) {
            return;
        }
        int count = (mTerminalPagerAdapter != null) ? mTerminalPagerAdapter.getItemCount() : 0;
        final boolean revealPanelOnSinglePage = count == 1
                && mActivity.isTabPanelOverTerminal();
        mTerminalPager.setUserInputEnabled(count >= 2 || revealPanelOnSinglePage);
    }

    /**
     * Re-evaluate pager touch input after an external condition changed (for example when the
     * over-terminal tab-panel preference or orientation changes with a single session).
     */
    public void refreshPagerUserInputEnabled() {
        updatePagerUserInputEnabled();
    }

    /**
     * @return true if the "swipe rightmost tab for new session" feature is enabled and the user is
     *         not already at the {@link TermuxAppConstants#MAX_SESSIONS} limit.
     */
    private boolean isAtMaxSessions() {
        TermuxService service = mActivity.getTermuxService();
        return service != null && service.getTermuxSessionsSize() >= TermuxAppConstants.MAX_SESSIONS;
    }

    private boolean isPlaceholderEnabled() {
        TermuxService service = mActivity.getTermuxService();
        if (service == null) {
            return false;
        }
        if (isAtMaxSessions()) {
            return false;
        }
        return mSwipeRightmostNewTabEnabled;
    }

    /**
     * Show or hide the trailing placeholder page based on which page the user settled on. The
     * placeholder is appended only while the user is on the last real tab (so a right-swipe always
     * has a real "next page" to scroll into, like a normal tab-to-tab transition) and removed as
     * soon as they move to any other tab.
     */
    private void managePlaceholderForPosition(int position) {
        if (mTerminalPagerAdapter == null) {
            return;
        }
        if (mStripDriveActive || mStripDriveRestorePending) {
            // The placeholder is suspended for the whole strip-driven gesture and its settle.
            if (mTerminalPagerAdapter.isPlaceholderActive()) {
                final int placeholderIndex = mTerminalPagerAdapter.getPlaceholderIndex();
                if (mTerminalPager == null
                        || mTerminalPager.getCurrentItem() < placeholderIndex) {
                    deactivatePlaceholder();
                }
            }
            return;
        }
        TermuxService service = mActivity.getTermuxService();
        if (service == null) {
            return;
        }

        int realLast = service.getTermuxSessionsSize() - 1;
        if (mTerminalPagerAdapter.isPlaceholderActive()) {
            if (position < realLast) {
                // Left the last tab — drop the placeholder page.
                deactivatePlaceholder();
            }
            // position == realLast → keep it.
        } else if (position == realLast && isPlaceholderEnabled()) {
            mTerminalPagerAdapter.setPlaceholderActive(true);
            withTabsController(tabs -> tabs.setPlaceholderActive(true));
        }
    }

    /**
     * True while {@link #commitPlaceholderToSession()} is creating the session that fills the
     * placeholder slot.
     *
     * <p>The commit <b>owns</b> the adapter update for the session it creates — it calls
     * {@link TerminalPagerAdapter#commitPlaceholder} itself so the page the user is watching
     * becomes the new terminal without the pager moving. But creating the session makes the
     * service fire {@link #termuxSessionListNotifyUpdated()} from inside the commit, and that
     * path drops the placeholder, stops the scroll and jumps with {@code setCurrentItem(..., false)}
     * — mid-commit that removes the page the settle is travelling to and replaces the animated
     * arrival with an instant jump (the "new tab opens with no animation" regression).
     *
     * <p>So the sync is muted for the duration of the create call: an explicit statement that
     * the commit is the only writer of the adapter in that window, not a "size happens to match"
     * heuristic (which also silently swallowed the sync for a tab added by the "+" button).
     */
    private boolean mPlaceholderCommitInFlight = false;

    /**
     * The swipe settled onto the placeholder page: replace it with a real new session and keep the
     * pager parked on that slot (no jump). Re-arms the placeholder afterwards if still eligible so
     * the gesture is repeatable.
     */
    private void commitPlaceholderToSession() {
        if (mTerminalPagerAdapter == null) { cancelPlaceholder();
            return; }
        TermuxTerminalSessionActivityClient client = mActivity.getTermuxTerminalSessionClient();
        TermuxService service = mActivity.getTermuxService();
        int placeholderIndex = mTerminalPagerAdapter.getPlaceholderIndex();

        if (service == null || client == null) { cancelPlaceholder();
            return; }
        if (isAtMaxSessions()) {
            cancelPlaceholder();
            return;
        }

        // Append a new session at placeholderIndex. createTermuxSession() fires
        // termuxSessionListNotifyUpdated(), but the adapter still reports the placeholder count so
        // that sync is a no-op — update the adapter below so the placeholder slot is rebound in place.
        //
        // The directory comes from the release position: the row the finger was over, or — for every
        // position outside the rows — the new-tab default, so the gesture always creates a session,
        // never nothing.
        final String directory = resolvePickDirectory();
        // Consume the pick now: endPickerGesture() must be free to release the overlay, and the
        // posted forceCommitOntoPlaceholder() must see the job as done.
        clearForcedPick();
        // Mute the session-list sync for the create call only (the commit owns the adapter update).
        // Closed in a finally: createSessionForPlaceholder() can throw (it forks a process), and a
        // flag stranded at true would mute EVERY later sync — tab strip and pager silently stop
        // tracking the session list.
        final TermuxSession newSession;
        mPlaceholderCommitInFlight = true;
        try {
            newSession = client.createSessionForPlaceholder(false, null, directory);
        } finally {
            mPlaceholderCommitInFlight = false;
        }
        if (newSession == null) { cancelPlaceholder();
            return; }

        // Unpicked rows start leaving on the settle's first frame (50 ms — gone long before the
        // overlay's own 150 ms fade finishes). The picked row is kept; a release outside the rows
        // highlights nothing, so the whole list goes ("no directory was chosen").
        //
        // Started here rather than on the finger lift so every tab a swipe opens fades the same
        // way; both paths reach this line on the same frame. Before the overlay teardown below, so
        // the highlight is still the one the finger left.
        withDirectoryPicker(DirectoryPickerController::beginRowFadeOut);
        // Start the overlay leaving BEFORE the rebind is scheduled: the fade flag has to be up by
        // the time onBindViewHolder() runs, or the bind would set the container GONE and the
        // placeholder would disappear in a single frame instead of fading.
        mTerminalPagerAdapter.fadeOutPlaceholderOverlay();

        final List<TermuxSession> liveSessions = service.getTermuxSessions();
        final TerminalSession createdTerminalSession = newSession.getTerminalSession();
        final int createdIndex = service.getIndexOfSession(createdTerminalSession);
        // The in-place commit is only valid while the live list is still exactly the old pages
        // plus the placeholder slot now holding the created session. If the list shifted while
        // the new session was being created (for example the previous session exited), that
        // position no longer exists: drop the placeholder and reconcile with the live list.
        final boolean canCommitInPlace = createdIndex == placeholderIndex
                && liveSessions.size() == placeholderIndex + 1
                && liveSessions.get(placeholderIndex).getTerminalSession() == createdTerminalSession;
        if (canCommitInPlace) {
            mTerminalPagerAdapter.commitPlaceholder(liveSessions, placeholderIndex);
        } else {
            if (mTerminalPagerAdapter.isPlaceholderActive()) {
                mTerminalPagerAdapter.setPlaceholderActive(false);
            }
            mTerminalPagerAdapter.syncWithServiceList(liveSessions);
        }
        withTabsController(tabs -> {
            tabs.setPlaceholderActive(false);
            // Reserve the right edge before the deferred post() bookkeeping. The guard in
            // onPageScrolled() then leaves the strip to the layout-driven pin during the settle.
            // Arm the label-triggered re-pin too; it fires when the new title arrives, with a
            // 250ms fallback.
            tabs.setEndScrollReserved(true);
        });
        if (createdTerminalSession != null) {
            client.markPendingEndScrollSession(createdTerminalSession);
        }
        final int targetIndex;
        if (canCommitInPlace) {
            targetIndex = placeholderIndex;
        } else {
            targetIndex = createdIndex >= 0 ? createdIndex
                    : Math.max(0, service.getTermuxSessionsSize() - 1);
            // The pager may still be parked on the removed placeholder index; land it on the
            // created session now so a structural sync cannot leave it out of range.
            landOnSession(createdTerminalSession, targetIndex, false);
        }

        // NOTE: do NOT re-arm the placeholder synchronously here. Re-inserting during the commit
        // (notifyItemInserted) makes ViewPager2's snapToPage() rewind the pager (the old 6->0
        // cascade). It is re-appended on the next frame inside the post() below — to the RIGHT of
        // the settled current page, which is safe.

        // commitPlaceholder() rebinds the ViewHolder carrying the new session via a payloaded
        // notifyItemChanged. Re-arm the placeholder on the next frame, then re-point the active
        // TerminalView and tab highlight once the rebind has landed.
        final int idx = targetIndex;
        mTerminalPager.post(() -> {
            // Inserts at idx+1 (right of current) — does NOT move the current page, so no
            // snapToPage rewind. Without it the placeholder stays dropped forever and the next
            // right-swipe just edge-bounces.
            managePlaceholderForPosition(idx);
            updatePagerUserInputEnabled();
            // By now the payloaded rebind has attached the new session to the page view, so
            // getPagerPageView() resolves the correct TerminalView.
            onTerminalPageSelected(idx);
        });
    }

    /** Drop the placeholder page without creating a session and restore a clean tab-strip state. */
    private void cancelPlaceholder() {
        // A forced pick is being abandoned: release it before endPickerGesture() so the overlay is
        // cleared rather than left on screen waiting for a commit that will not happen.
        clearForcedPick();
        if (mTerminalPagerAdapter != null && mTerminalPagerAdapter.isPlaceholderActive()) {
            mTerminalPagerAdapter.setPlaceholderActive(false);
        }
        withTabsController(tabs -> {
            tabs.setPlaceholderActive(false);
            tabs.resetPageSelection(mTerminalPager.getCurrentItem());
        });
        endPickerGesture();
    }

    // ── right-swipe directory picker helpers ────────────────────────────────────────────────

    /** @return the picker owned by the adapter, or null before the adapter exists. */
    @Nullable
    private DirectoryPickerController getDirectoryPicker() {
        return (mTerminalPagerAdapter != null) ? mTerminalPagerAdapter.getDirectoryPicker() : null;
    }

    /**
     * Re-apply the terminal palette to the placeholder page's overlay (the "+ new session" block and
     * the directory menu). Called when the colour scheme changes — see
     * {@link TerminalPagerAdapter#applyPlaceholderColors()} for why the normal bind path is not
     * enough.
     */
    public void applyPlaceholderColors() {
        if (mTerminalPagerAdapter != null) {
            mTerminalPagerAdapter.applyPlaceholderColors();
        }
    }

    /**
     * Convert a raw (screen) Y into the placeholder page's own coordinate space. The pager is
     * full-bleed and the elastic over-drag displaces the RecyclerView along X only, so the page's
     * top edge is the pager's top edge and no other correction is needed.
     */
    private float rawToPageY(float rawY) {
        if (mTerminalPager == null) {
            return rawY;
        }
        if (!mPagerLocationValid) {
            mTerminalPager.getLocationOnScreen(mPagerLocation);
            mPagerLocationValid = true;
        }
        return rawY - mPagerLocation[1];
    }

    /**
     * Drop the picker overlay and any pick resolved for the gesture that just ended.
     *
     * <p>Goes through the adapter rather than the controller directly so a commit fade-out that is
     * still running keeps ownership of the overlay: hiding here would cut the fade and snap the
     * list away while the hint is still visible.
     *
     * <p>Skipped entirely while a forced pick is still pending — see {@link #armForcedPick(String)}.
     */
    private void endPickerGesture() {
        mPendingPickReady = false;
        mPendingPickDirectory = null;
        // The forced pick outlives this call by design: it is the only thing that still knows a row
        // was chosen once the pager has reported IDLE. Hiding the rows here would empty the page the
        // forced scroll is about to slide in.
        if (mForcedPickPending) {
            return;
        }
        if (mTerminalPagerAdapter != null) {
            mTerminalPagerAdapter.hideDirectoryPicker();
        }
    }

    /**
     * Release over a directory-history row: the new tab opens no matter how far the page was
     * dragged — with the same animation a full drag produces.
     *
     * <p>The "new tab opening" animation is the pager settling onto the placeholder page with
     * {@link #commitPlaceholderToSession()} on the settle's first frame, so the only way to
     * reproduce it for a short drag is to make the pager actually travel there.
     *
     * <p>Not on the release itself: on {@code ACTION_UP} the pager has not yet decided where to
     * go (a fling into PagerSnapHelper, or a snap-back once the state falls to IDLE). Issuing
     * {@code setCurrentItem} from the release handler races with that decision. Posting instead
     * lands after the whole up-handling and before the settle's first animation frame — nothing
     * has moved yet, so replacing the pager's own scroll is invisible, and {@code onPageSelected}
     * fires at the same point of the settle, so the commit and fade-out run as for a full drag.
     */
    private void armForcedPick(@NonNull String directory) {
        if (mTerminalPagerAdapter == null || !mTerminalPagerAdapter.isPlaceholderActive()) {
            return;
        }
        if (mTerminalPager == null) {
            return;
        }
        mForcedPickDirectory = directory;
        mForcedPickPending = true;
        // NOTE: the row fade is deliberately NOT started here. It belongs to the commit — see
        // commitPlaceholderToSession() — which is the one point every tab opened by a swipe passes
        // through, forced pick or natural settle alike, and which never runs for a swipe that ends
        // up creating nothing.
        final int placeholderIndex = mTerminalPagerAdapter.getPlaceholderIndex();
        mTerminalPager.post(() -> forceCommitOntoPlaceholder(placeholderIndex));
    }

    /**
     * Drive the placeholder page in, so the commit runs through the ordinary settle.
     *
     * @param placeholderIndex the index captured on release; the runnable bails out if the page is
     *                         no longer the placeholder (a rebind or a session-count change in
     *                         between would make scrolling to it wrong).
     */
    private void forceCommitOntoPlaceholder(int placeholderIndex) {
        if (!mForcedPickPending) {
            return;
        }  // the natural settle already committed with this pick
        if (mTerminalPagerAdapter == null || !mTerminalPagerAdapter.isPlaceholderActive()
                || placeholderIndex != mTerminalPagerAdapter.getPlaceholderIndex()) {
            // Nothing to commit into any more — drop the pick so the overlay (and with it the row
            // fade that was started for this opening) is released normally.
            clearForcedPick();
            endPickerGesture();
            return;
        }
        // Whatever the pager started on its own (the fling's snap, or the snap-back from a slow
        // release) has not drawn a single frame yet, but it is armed. Clear it, or the two scrollers
        // would fight and the page would crawl — OverScroller and SmoothScroller are both driven by
        // ViewFlinger.
        cancelStripPagerDriveIfNeeded();
        final RecyclerView pagerRv = getPagerRecyclerView();
        if (pagerRv != null) {
            pagerRv.stopScroll();
        }
        // Same settle ViewPager2 performs after a drag that carried past the threshold: a smooth
        // scroll onto the page, which dispatches onPageSelected(placeholderIndex) right away — the
        // commit and its 150 ms fade-out start on this very frame.
        mTerminalPager.setCurrentItem(placeholderIndex, true);
    }

    /** Forget a forced pick without touching the overlay. */
    private void clearForcedPick() {
        mForcedPickPending = false;
        mForcedPickDirectory = null;
    }

    /** Drop the pending pick and the forced pick for a gesture that is starting or was cancelled. */
    private void clearPendingPick() {
        mPendingPickReady = false;
        mPendingPickDirectory = null;
        clearForcedPick();
    }

    /**
     * How much of the placeholder page is on screen, 0…1 — or {@code -1} when there is no overlay
     * page to drive (commit fade finished, or placeholder dropped).
     *
     * <p>Page taken from the adapter, not the live session count: at commit a session is added and
     * the page stops being "the placeholder" to the list, but the overlay still sits on it and must
     * go on tracking the settle — otherwise the reveal freezes mid-gesture.
     */
    private float revealFor(int position, float positionOffset) {
        if (mTerminalPagerAdapter == null) {
            return -1f;
        }
        final int overlayPage = mTerminalPagerAdapter.getPlaceholderOverlayPage();
        if (overlayPage < 0) {
            return -1f;
        }
        // 0 while the pager sits on the page before it, 1 once it is fully revealed.
        final float reveal = (position + positionOffset) - (overlayPage - 1);
        if (reveal < 0f) {
            return 0f;
        }
        if (reveal > 1f) {
            return 1f;
        }
        return reveal;
    }

    /**
     * Drive the placeholder overlay to the current reveal: hint centring, fade ramp, row widths.
     *
     * <p>Unconditionally on every scroll callback: the overlay must track the page through the
     * whole settle — including the return leg of a cancelled swipe — or the menu stands still while
     * the page slides out from under it.
     *
     * @param reveal {@link #revealFor(int, float)}'s value for this callback, or negative when there
     *               is no overlay page to drive.
     */
    private void applyOverlayReveal(float reveal) {
        if (reveal < 0f) {
            return;
        }

        // Before the anchor latch: the first frame the menu appears already has this width.
        withDirectoryPicker(picker -> {
            // Page fully off screen always precedes a gesture that can open the menu, so it is
            // where a leftover row fade from the previous gesture is dropped — never open on
            // already-dimmed rows. Free unless there is something to undo.
            if (reveal <= 0f) {
                picker.clearRowFade();
            }
            picker.setRevealedFraction(reveal);
        });
        mTerminalPagerAdapter.setPlaceholderScrollOffset(reveal);
    }

    /**
     * Whether this scroll callback is the one that has to open the menu: the first frame that
     * reveals the placeholder, latched once per gesture (the list must stay put while the finger
     * travels over it).
     *
     * <p>{@code reveal > 0} ties the latch to the placeholder being on screen; {@code mUserScrollInProgress}
     * keeps a programmatic scroll from popping the menu; {@code mFingerDown} keeps a FLING from
     * popping it (no finger to anchor on). All fall through to the default working directory.
     *
     * @param positionOffset raw callback offset — {@code 0} is the idle frame and must never open.
     * @param reveal         {@link #revealFor(int, float)}'s value, not recomputed here.
     */
    private boolean shouldLatchAnchor(float positionOffset, float reveal) {
        if (mAnchorLatched || positionOffset <= 0f) {
            return false;
        }
        if (!mUserScrollInProgress || !mFingerDown) {
            return false;
        }
        if (mTerminalPagerAdapter == null || !mTerminalPagerAdapter.isPlaceholderActive()) {
            return false;
        }
        return reveal > 0f;
    }

    /** Open the menu, anchoring the list at the finger's current vertical position. */
    private void latchAnchor() {
        mAnchorLatched = true;
        withDirectoryPicker(picker ->
                picker.show(rawToPageY(mFingerRawY), mTerminalPager.getHeight()));
    }

    /**
     * Make the directory history complete before the picker builds its list from it.
     *
     * <p>History is otherwise appended only when a session <em>becomes</em> current (a tab switch)
     * or when the "+" button's popup is opened. That records where each tab was when the user
     * <em>arrived</em> in it, so a {@code cd} performed afterwards was invisible to the picker —
     * the cwd of a tab the user is not standing on is never read by the arrival-only capture.
     *
     * <p>So this reads <em>every</em> live session ({@link TermuxActivity#recordAllSessionDirectories}),
     * which makes the list complete at the single moment it is used. Deliberately <em>synchronous</em>,
     * unlike the tab-switch capture ({@link TermuxActivity#getCurrentSessionCwdAsync}): the picker
     * builds its rows a couple of frames after this one, so an async round-trip could land after
     * the list was already built. Gated on the gesture actually being able to open the picker
     * (placeholder armed and pager on the last real page).
     */
    private void recordCurrentDirectoryForPicker() {
        if (mTerminalPagerAdapter == null || mTerminalPager == null) {
            return;
        }
        if (!mTerminalPagerAdapter.isPlaceholderActive()) {
            return;
        }
        if (mTerminalPager.getCurrentItem() != mTerminalPagerAdapter.getSessionCount() - 1) {
            return;
        }
        if (!withDirectoryPickerBool(DirectoryPickerController::isHistoryEnabled)) {
            return;
        }
        mActivity.recordAllSessionDirectories();
        // Re-read the (now updated) history and pre-measure the labels while nothing is animating:
        // show() installs the rows a couple of frames later, on the gesture's critical frame.
        withDirectoryPicker(DirectoryPickerController::refreshItems);
    }

    /**
     * The directory the swipe selected: the row the finger was over on release, or the shared
     * new-tab default ({@code resolveNewTabDirectory()}) for every other release position.
     *
     * <p>A picked row wins — an explicit pick is a deliberate choice, not the fallback. The
     * fallback is still the session the user was standing on: {@code commitPlaceholderToSession()}
     * runs from {@code onPageSelected()} before {@link #onTerminalPageSelected(int)}.
     */
    @NonNull
    private String resolvePickDirectory() {
        if (mForcedPickPending && mForcedPickDirectory != null) {
            return mForcedPickDirectory;
        }
        if (mPendingPickReady && mPendingPickDirectory != null) {
            return mPendingPickDirectory;
        }
        final String fallback = TermuxTerminalSessionActivityClient.resolveNewTabDirectory(mActivity);
        return (fallback != null) ? fallback : mActivity.getProperties().getDefaultWorkingDirectory();
    }

    /**
     * Run the "we are now on page {@code position}" bookkeeping: fix the active index, re-point the
     * activity's active {@link TerminalView}, move the tab highlight and run the per-session setup.
     *
     * <p><b>Total and idempotent.</b> It must produce a consistent state for any input — including
     * an index out of range because a session was closed under us — and be safe to run twice for
     * the same page. Both are load-bearing: after a tab close {@code ViewPager2.setCurrentItem()}
     * is a silent no-op when the target equals the current item, so no {@code onPageSelected}
     * arrives and this manual call is the only thing that moves the active state; and ViewPager2
     * may deliver {@code onPageSelected} late (one layout pass after the settle), so a repeat run
     * must be harmless.
     *
     * <p>Deliberately <b>no recovery path with a delay</b>. If the page's view is not bound yet,
     * the active view is set to null and {@link #onPageBound} re-points it the moment the page is
     * bound. The old code waited on a child-attach listener with a {@code post} fallback and a
     * 300 ms safety net — both waiting for something that could not happen for an already-attached view.
     */
    private void onTerminalPageSelected(int position) {
        if (position == mPendingLandingIndex) {
            mPendingLandingApplied = true;
        } else {
            // A user gesture or an unrelated callback superseded the queued landing.
            mPendingLandingIndex = -1;
            mPendingLandingApplied = false;
        }
        applyLanding(position, false);
    }

    /**
     * Apply one landing: active index, active view, tab highlight and per-session bookkeeping.
     *
     * <p>This is the only place that writes the derived active state. Duplicate callbacks are
     * no-ops when the same page and session are already landed and the activity still points at
     * that session's view. {@code force} is used by explicit requests (a tab tap, a close heir,
     * a reorder) where the caller wants the full side effects even if the page number is
     * unchanged.</p>
     */
    private void applyLanding(int position, boolean force) {
        TermuxService service = mActivity.getTermuxService();
        if (service == null) {
            return;
        }

        final int size = service.getTermuxSessionsSize();
        if (size == 0) {
            handleEmptySessions();
            return;
        }
        position = clampLandingPosition(position, size);

        final TerminalSession selected = terminalSessionAt(service, position);
        if (selected == null) {
            return;
        }

        if (mTerminalPagerAdapter != null) {
            mTerminalPagerAdapter.onSessionSelected(selected);
        }
        if (settleSameSessionIfLanded(position, force, selected)) {
            return;
        }

        // This landing really changes the active page: begin (or continue) its input transaction
        // before any active index/view/panel mutation.
        mActivity.beginTabSwitchInputTransaction(selected);

        persistLeavingScrollPosition(selected);

        // UI-only latch for the tab strip animation/click guards.
        mActivity.setTerminalPageSwitchInProgress(true);

        // Preserve the panel text of the session we are LEAVING BEFORE we re-point it at the
        // incoming page and onSessionPageSelected() overwrites the single shared EditText. The
        // programmatic setCurrentSession() path already saves here, but a plain swipe goes
        // straight through onTerminalPageSelected() and would otherwise drop the leaving
        // session's in-progress input (#InputPanel8).
        mActivity.saveTextInputForCurrentSession();

        // The active page moves here — before anything reads it back. Everything below reads state,
        // so a late, duplicate onPageSelected is harmless.
        mActiveIndex = position;

        // If the text input panel currently holds focus, carry that focus intent over to the
        // incoming session so applyTextInputVisibilityForSession() restores focus onto the panel
        // (not the terminal). Without this, the terminal page would steal focus and a long-press on
        // the input panel would hit the terminal's context menu instead of selecting a word
        // (regression: long-press on the input panel opened the terminal context menu).
        carryTextInputFocus(selected);

        // Point the shared "active terminal view" at this page's view so that getTerminalView()
        // (used by IME, extra keys, context menu, selection, etc.) routes to the visible session.
        // Only the pointer/listener moves here; UI refresh waits for the deferred apply, while
        // the lightweight input hand-off can run right away for the selected target.
        //
        // null is a legitimate, deliberate outcome: the page may not be bound yet (a jump of two
        // or more pages with offscreenPageLimit == 1). Leaving the activity pointing at the
        // PREVIOUS session's view is what routed input into a dead terminal, so we clear it —
        // callers go through TermuxActivity.getActiveTerminalView(), and onPageBound() re-points
        // it as soon as the page is bound. Recovery is an event, not a timer.
        final TerminalView landedView = getPagerPageView(position);
        mActivity.setTerminalViewPointer(landedView);

        // Refresh the tab highlight. setCurrentSession(position) (NOT updateTabs()) because
        // updateTabs() does removeAllViews() + recreate every tab, thrashing on every swipe;
        // setCurrentSession() only flips selection state / close-button visibility in place.
        // Resolve against the tab's session tag, not the numeric index. A close removes the
        // closing tab before the service list shrinks, so pager indices during the hand-off can
        // still be one position ahead of the strip.
        final int landedIndex = position;
        withTabsController(tabs -> tabs.setCurrentSession(selected, landedIndex));

        // Capture the main-thread state for the switch worker: publishes the visible session,
        // clears the overview profile override and consumes the one-shot post-start recovery
        // flags. Everything expensive (scheme/font/extra-keys parsing, cwd) runs on the worker;
        // views and pty size claims are applied on main only once the pager reaches IDLE (or
        // immediately if it is already idle).
        final TermuxTerminalSessionActivityClient client =
                mActivity.getTermuxTerminalSessionClient();
        final TermuxTerminalSessionActivityClient.PageSwitchInputs inputs =
                client.capturePageSelectionInputs(selected);

        // Coalesce duplicate callbacks for the same page while the deferred apply is in flight.
        mLastLandedSession = selected;
        mLandingInputHandoffDeferred = inputs.defersEarlyInputHandoff();

        mSwitchCoordinator.submit(() -> {
            final TermuxTerminalSessionActivityClient.PreparedPageSelection prepared =
                    client.preparePageSelectionOnWorker(inputs);
            return () -> applyPreparedLanding(selected, prepared);
        });

        // The target is known now (ViewPager2 dispatches onPageSelected for the settle target,
        // never for intermediate pages traversed while a coupled strip fake-drags), so the
        // panel/focus/IME hand-off can follow the target's remembered state during the settle
        // instead of waiting for IDLE and the background preparation.
        client.applyPageSelectionInputsEarly(selected, inputs);
    }

    /**
     * Main-thread second phase of a landing: runs only after the pager is IDLE and the worker has
     * finished. Applies the prepared scheme/font/extra-keys/cwd data, then finishes the deferred
     * UI work (size claims, render window, keyboard restore). The panel/focus/IME hand-off already
     * ran in {@link #applyLanding} once the target was selected, except when deferred to resume.
     */
    private void applyPreparedLanding(@NonNull TerminalSession session,
                                      @NonNull TermuxTerminalSessionActivityClient.PreparedPageSelection prepared) {
        if (mTerminalPager.getScrollState() != ViewPager2.SCROLL_STATE_IDLE) {
            return;
        }
        // The landing may have been superseded (closed session, later selection).
        if (mLastLandedSession != session) {
            mActivity.cancelTabSwitchInputTransactionFor(session);
            clearUiPageSwitchIfAtRest();
            return;
        }
        TermuxService service = mActivity.getTermuxService();
        if (TermuxService.indexOfSession(service, session) < 0
                || getActiveSession() != session) {
            if (mLastLandedSession == session) {
                mLastLandedSession = null;
            }
            mActivity.cancelTabSwitchInputTransactionFor(session);
            clearUiPageSwitchIfAtRest();
            return;
        }

        final int activeIndex = getActiveIndex();
        TerminalView landedView = getPagerPageView(activeIndex);
        if (landedView != null) {
            mActivity.setTerminalViewPointer(landedView);
        }
        mActivity.getTermuxTerminalSessionClient().applyPreparedPageSelection(prepared);
        mLandingInputHandoffDeferred = false;
        mActivity.getTermuxTerminalSessionClient().onPagerSettled(false);

        // The landing is a positive "this page is now presented" signal. It may be the first time
        // the page can claim after the overview, so grant the claim before reasserting the size.
        TerminalView claimedView = null;
        if (mTerminalPagerAdapter != null) {
            claimedView = mTerminalPagerAdapter.onSessionLanded(session);
        }
        // One comparison when the page was already bound and in the pager's live set; it earns its
        // keep for a session that was not — too far to be bound, or resized by the other window.
        // Skipped when the claim above already targets this exact view: that already reasserted it.
        if (landedView != claimedView) {
            reassertLandedPageSize(landedView);
        }

        mActivity.refreshTerminalViewUi();

        // Release the UI-only page-switch latch once the landing is applied. The IME transaction
        // has its own token and completes from the focus plan / target-ready callback.
        postClearUiPageSwitchWhenIdle();

        // A keyboard restore may have been deferred until an active page exists
        // (cold start: onResume ran before the service connected and bound page 0).
        mActivity.consumePendingKeyboardRestoreIfReady();

        // Keep the overview's selected card in sync if it is open (e.g. a hardware shortcut
        // switches pages underneath it).
        mActivity.onSessionOverviewSelectionChanged();

        // A jump that does not produce scroll callbacks (ordinary-mode tab tap, startup sync, a
        // close re-landing) leaves the render window to this method. At this point the pager is at
        // rest; mid-gesture callbacks already kept the pair from onPageScrolled().
        if (mTerminalPager.getScrollState() == ViewPager2.SCROLL_STATE_IDLE) {
            setRenderWindowForPage(activeIndex);
        }

        mLastLandedSession = session;
    }

    private void handleEmptySessions() {
        // No session left to be "on": clear every derived view of the active state instead of
        // leaving them pointing at whatever was last selected.
        mActiveIndex = -1;
        mActivity.setTerminalView(null);
        withTabsController(TermuxSessionTabsController::clearSelection);
        mActivity.setTerminalPageSwitchInProgress(false);
        clearLandedState();
    }

    private static int clampLandingPosition(int position, int size) {
        // Clamp instead of bailing out. An out-of-range index means the list shrank under us — the
        // one case where landing on a live page matters most.
        if (position < 0) {
            return 0;
        }
        if (position >= size) {
            return size - 1;
        }
        return position;
    }

    private boolean isLandedSameSession(@NonNull TerminalSession selected, boolean force) {
        if (force || selected != mLastLandedSession) {
            return false;
        }
        TerminalView currentView = mActivity.getTerminalView();
        // A null view is a deliberate "page not bound yet" state from the first landing:
        // onPageBound() will re-point it as soon as the page exists. Re-running the full
        // landing here would repeat onSessionPageSelected() for the same session.
        return currentView == null || currentView.getCurrentSession() == selected;
    }

    private boolean settleSameSessionIfLanded(int position, boolean force,
                                              @NonNull TerminalSession selected) {
        if (!isLandedSameSession(selected, force)) {
            return false;
        }
        // The same session is already landed; only its numeric index may have moved
        // because a session before it was removed or tabs were reordered. Re-anchor the
        // index without a second selection pass: repeating the tab highlight and
        // onSessionPageSelected() is what restarted the title shift after a close.
        mActiveIndex = position;
        if (mTerminalPager.getScrollState() == ViewPager2.SCROLL_STATE_IDLE) {
            setRenderWindowForPage(position);
            // A reorder moves the active tab to a new numeric page while keeping the same
            // session, so this early return can be the only landing callback. Release the
            // UI-only page-switch latch here too, or the tab strip stays locked after the drop.
            if (!mSwitchCoordinator.hasPending()) {
                postClearUiPageSwitchWhenIdle();
            }
        }
        return true;
    }

    private void persistLeavingScrollPosition(@NonNull TerminalSession selected) {
        // The session we are LEAVING, captured before the active index moves. It may be a session
        // that was just killed — persisting its state is then a harmless no-op, which is vastly
        // better than skipping the whole landing because of it.
        final TerminalSession leaving = getActiveSession();

        // Persist the scroll position of the page we are LEAVING while its TerminalView is still
        // live. Keyed by session, so a repeat run for the same page is a no-op (leaving == selected).
        if (leaving == null || leaving == selected) {
            return;
        }
        TerminalView leavingView = mActivity.getTerminalView();
        if (leavingView != null && leavingView.getCurrentSession() == leaving) {
            mActivity.getTextInputState().setScrollState(leaving,
                    leavingView.getTopRow(), leavingView.getScrollTranscriptRows());
        }
    }

    private void carryTextInputFocus(@NonNull TerminalSession selected) {
        final EditText currentTextInput = mActivity.findViewById(R.id.terminal_toolbar_text_input);
        if (currentTextInput != null && currentTextInput.hasFocus()) {
            mActivity.getTextInputState().setFocusOnInput(selected, true);
        }
    }

    /**
     * Interpolate the floating button's right margin during a ViewPager2 scroll between two
     * adjacent pages, so the button tracks the finger instead of snapping after the settle.
     *
     * <p>Every write goes through {@link TermuxActivity#setFloatingButtonMarginEndForScroll(int)},
     * which applies the value as a translation against the margin the layout already holds — the
     * previous version wrote a real {@code marginEnd} per frame (a full measure+layout pass per
     * frame). Geometry is identical; only the way it is applied changed. The settled margin is
     * restored by {@code updateFloatingButtonMargin()} on the scroll's IDLE.
     */
    private void updateFloatingButtonMarginForScroll(int position, float positionOffset) {
        if (mActivity == null) {
            return;
        }

        // position is the page being left, position+1 is the page being entered (for a right-swipe).
        // positionOffset goes from 0 (fully on position) to 1 (fully on position+1).
        TerminalView leftView = getPagerPageView(position);
        TerminalView rightView = getPagerPageView(position + 1);
        if (leftView == null && rightView == null) {
            return;
        }

        if (leftView == null) {
            // Only right page available — use its margin directly
            mActivity.setFloatingButtonMarginEndForScroll(computeMarginEnd(rightView));
            return;
        }
        if (rightView == null) {
            // Only left page available — use its margin directly
            mActivity.setFloatingButtonMarginEndForScroll(computeMarginEnd(leftView));
            return;
        }

        // Calculate margin for each page
        int leftMargin = computeMarginEnd(leftView);
        int rightMargin = computeMarginEnd(rightView);

        // If both have the same margin, no interpolation needed
        if (leftMargin == rightMargin) {
            return;
        }

        // Interpolate between the two margins based on scroll progress
        int interpolatedMargin = Math.round(leftMargin * (1f - positionOffset) + rightMargin * positionOffset);
        mActivity.setFloatingButtonMarginEndForScroll(interpolatedMargin);
    }

    /**
     * Compute the button's right marginEnd in pixels for a page at rest, based on that page's
     * scrollbar visibility: the terminal's own right inset is only added when THIS page shows a
     * scrollbar. Because the margin is computed per page and interpolated during a swipe, the
     * button animates smoothly between the two pages' positions.
     *
     * Delegates to {@link TermuxActivity#computeSettledFloatingButtonMarginEnd(TerminalView)} —
     * the single implementation. Two copies would drift, and every difference is a visible jump
     * at the seam where the scroll hands the margin back to the settled state.
     */
    private int computeMarginEnd(@Nullable TerminalView view) {
        if (mActivity == null) {
            return 0;
        }
        return mActivity.computeSettledFloatingButtonMarginEnd(view);
    }

    /**
     * Returns the {@link TerminalView} for the pager page at {@code position}, or null if not bound.
     *
     * <p>Resolved through the session at that position ({@link TerminalPagerAdapter#getViewForSession}),
     * not through a position-keyed cache. That matters after a structural change: when a middle tab
     * is closed the following pages shift down <em>without</em> being rebound, so the view showing
     * the session now at {@code position} is found by asking for that session — no manual key
     * shifting, and no resolving to a page no longer on screen.
     */
    @Nullable
    public TerminalView getPagerPageView(int position) {
        if (mTerminalPager == null || mTerminalPagerAdapter == null) {
            return null;
        }
        TermuxService service = mActivity.getTermuxService();
        if (service != null) {
            TerminalView bySession = mTerminalPagerAdapter.getViewForSession(
                    terminalSessionAt(service, position));
            if (bySession != null) {
                return bySession;
            }
        }
        // Fallback for the rare case the map entry was dropped but the holder exists.
        RecyclerView rv = getPagerRecyclerView();
        if (rv == null) {
            return null;
        }
        RecyclerView.ViewHolder vh = rv.findViewHolderForAdapterPosition(position);
        if (vh instanceof TerminalPagerAdapter.TerminalPageViewHolder) {
            return ((TerminalPagerAdapter.TerminalPageViewHolder) vh).mTerminalView;
        }
        return null;
    }

    /**
     * Called by the adapter the moment a page's {@link TerminalView} is bound to a session
     * ({@link TerminalPagerAdapter.OnPageBoundListener}).
     *
     * <p>If that session is the active one, re-point the activity's active view now. This is what
     * covers the case the old code could not: a page beyond {@code offscreenPageLimit} that gets
     * bound a frame (or several) after the switch was requested. It is a plain callback from the
     * bind — no timers, no posted retries, nothing that can be missed.
     */
    private void onPageBound(@NonNull TerminalSession session, @NonNull TerminalView view) {
        TerminalSession active = getActiveSession();
        if (active != session) {
            return;
        }
        // Always re-point immediately: routing input/IME to the right view cannot wait for the
        // settle to finish. The heavier UI refresh and size claim still wait for IDLE.
        mActivity.setTerminalViewPointer(view);
        if (mTerminalPager.getScrollState() != ViewPager2.SCROLL_STATE_IDLE) {
            mActivity.setPendingBoundActiveView(view);
            // A far jump binds the chosen page only while the pager is still settling. Complete
            // the focus/IME hand-off as soon as that positive bind signal arrives instead of
            // waiting for IDLE; intermediate pages traversed by a coupled strip never match the
            // active session, so they cannot influence the keyboard state.
            final ImeStateController ime = mActivity.getImeController();
            if (!mLandingInputHandoffDeferred
                    && ime != null && ime.isSwitchActive() && ime.isSwitchTarget(session)) {
                mActivity.onActivePageViewAvailable(view);
            }
            return;
        }
        // The landing's other half: onTerminalPageSelected() could not do this when the page was not
        // bound yet, and attachSession()'s own updateSize() saw a view with no measured size.
        reassertLandedPageSize(view);
        // The active page's view exists again — hand it the focus, and with it the IME target.
        // This is the only place that runs on a POSITIVE signal (the page is attached and bound),
        // which is precisely what a landing on a page two or more tabs away does not have: at
        // onPageSelected() time that page does not exist yet, and the page being left is detached
        // right after, which clears the window's focus and makes InputMethodManager end the input
        // session. Without this hand-off the window stays focus-less for the whole visit: tapping
        // the terminal cannot open the keyboard (the show request is issued for a null view) and
        // closing the input panel cannot move focus off its now hidden EditText.
        if (!mLandingInputHandoffDeferred) {
            mActivity.onActivePageViewAvailable(view);
        }
        mActivity.refreshTerminalViewUi();
    }

    /**
     * Make the page this window is showing state its own geometry to its session's pty.
     *
     * <p>The half of the pair that {@link TerminalPagerAdapter#setWindowInFront} cannot do: the gate
     * stops a window resizing a session it is not presenting, but the session this window <em>is</em>
     * presenting can still carry the other window's geometry, since both are alive and the one behind
     * wrote last. Coming back re-reports nothing — this view was not laid out again, so
     * {@code onSizeChanged} does not fire — and the terminal on screen stays at the bubble's grid
     * until the window is physically resized.
     *
     * <p>Free when nothing changed: {@link TerminalView#claimSessionSize()} only reaches the pty
     * when the size it computes differs from the session's requested size. No-op while the session
     * overview has suspended live size claims or this window is not in front.
     */
    private void reassertLandedPageSize(@Nullable TerminalView view) {
        if (view == null) {
            return;
        }
        // Landing/bind is a positive signal that the window is presenting this page. Going
        // through the adapter grants size authority only when the front/overview/pending gates
        // allow it; a direct reassertSessionSize() alone is a no-op on a page that was bound as
        // an off-screen neighbour, leaving it drawing a stale grid when the keyboard or
        // orientation later changes its viewport. When the adapter refuses the claim it owns
        // the policy, so do not bypass it with a raw view reassert.
        if (mTerminalPagerAdapter != null) {
            mTerminalPagerAdapter.claimSizeForView(view);
        } else {
            view.reassertSessionSize();
        }
    }

    /**
     * Declare whether this window is in the front, i.e. whether its bound pages may speak for their
     * sessions' pty.
     *
     * <p>Toggling rather than only being set on the way in is what makes the return work: a window
     * that kept its claim would find nothing to do coming back, and the geometry the other window
     * wrote in the meantime would survive. Going through {@code false} makes the return a fresh
     * rising edge on every bound page.
     */
    public void setWindowInFront(boolean inFront) {
        if (mTerminalPagerAdapter == null) {
            return;
        }
        if (inFront) {
            // Do not replay a cached render pair from before the window was backgrounded: it may
            // name a page that is no longer current (or a session that has since gone away) and
            // would hand pty authority to an invisible neighbour. Recompute the window from the
            // page the pager is actually showing.
            syncRenderWindowForCurrentPage();
        }
        mTerminalPagerAdapter.setWindowInFront(inFront);
    }

    /** Collapse the render window onto the pager's current page. */
    private void syncRenderWindowForCurrentPage() {
        final TermuxService service = mActivity.getTermuxService();
        final int size = service != null ? service.getTermuxSessionsSize() : 0;
        final int position = mTerminalPager != null ? mTerminalPager.getCurrentItem() : -1;
        final TerminalSession current = (position >= 0 && position < size)
                ? terminalSessionAt(service, position) : null;
        if (current == null && !mRenderWindowReady) {
            // Cold start before the pager has landed on a session: keep the render window
            // uninitialised so onSessionTextChanged() still falls back to the active view.
            if (mTerminalPagerAdapter != null) {
                mTerminalPagerAdapter.setVisibleSessions(null, null);
            }
            return;
        }
        setRenderWindow(current, null);
    }

    /**
     * Stop or restore bound pages publishing their geometry while the session overview owns the
     * pty grid. A card reorder moves pager pages; without this gate the active page's rebind
     * would resize its session back to the live terminal grid underneath the overview.
     */
    public void setSizeClaimsSuspended(boolean suspended) {
        if (mTerminalPagerAdapter == null) {
            return;
        }
        mTerminalPagerAdapter.setSizeClaimsSuspended(suspended);
    }

    /**
     * Restore claims after the overview closes. Only {@code resumeTarget} may republish its live
     * geometry immediately; every other session keeps the overview grid until its page is exposed
     * by a scroll or a later landing.
     */
    public void setSizeClaimsSuspended(boolean suspended, @Nullable TerminalSession resumeTarget) {
        if (mTerminalPagerAdapter == null) {
            return;
        }
        mTerminalPagerAdapter.setSizeClaimsSuspended(suspended, resumeTarget);
    }

    /** Forget the close target when no page switch follows. */
    public void clearPendingSizeClaim() {
        if (mTerminalPagerAdapter == null) {
            return;
        }
        mTerminalPagerAdapter.clearPendingSizeClaim();
    }

    /** No specific target session: keep the active page (or land on the newly added one). */
    public void termuxSessionListNotifyUpdated() {
        termuxSessionListNotifyUpdated((TerminalSession) null);
    }

    /**
     * Sync the pager adapter with the live session list and land on the right page.
     *
     * @param target The session that must be active after this update. On a removal the caller
     *               chooses it <b>before</b> the removal (the closed tab's right neighbour when the
     *               closed tab was the active one, otherwise the session the user is on) and this
     *               method resolves it to a position in the <b>new</b> list. Passing a stale "index
     *               in the old list" instead is what made post-close landing wrong: it is meaningless
     *               once the list has shifted, and every clamp applied to it was a guess. null for
     *               non-removal updates (add, restore, title changes), which keep the current page.
     */
    public void termuxSessionListNotifyUpdated(@Nullable TerminalSession target) {
        // Keep the horizontal pager in sync with the live session list. Re-point the adapter at the
        // current list and refresh. We preserve the selected page by re-selecting the index of the
        // pending/active session afterwards, so adding/removing a tab does not snap the user to
        // page 0.
        //
        // IMPORTANT: the adapter rebuild + setCurrentItem(..., false) must ONLY run when the session
        // list actually changed (add/remove). On a plain swipe the list is unchanged, and rebuilding
        // the adapter there destroys the page ViewHolder mid-animation and the setCurrentItem(false)
        // snaps without the smooth settle — that is what read as an "abrupt" page switch.
        TermuxService service = mActivity.getTermuxService();
        if (mTerminalPager == null || mTerminalPagerAdapter == null || service == null) {
            return;
        }
        // A placeholder commit is mid-flight and owns the adapter update for the session it just
        // created — see mPlaceholderCommitInFlight. Running the structural sync here would drop the
        // placeholder page out from under the settle and jump the pager without the animation.
        if (mPlaceholderCommitInFlight) {
            return;
        }

        int newSize = service.getTermuxSessionsSize();
        // Compare REAL session counts — getItemCount() also counts the trailing placeholder page,
        // so comparing it against the live session count is wrong in both directions (it can skip a
        // sync that is needed and run one that is not).
        int oldSize = mTerminalPagerAdapter.getSessionCount();
        if (oldSize == newSize && mTerminalPagerAdapter.sameSessions(service.getTermuxSessions())) {
            return;
        }

        int restoreIndex = resolveRestoreIndex(service, newSize, oldSize, target);

        // Sync the adapter with the live session list using incremental
        // notifications (notifyItemRangeInserted / notifyItemRangeRemoved)
        // instead of notifyDataSetChanged.  Incremental notifications properly
        // update RecyclerView's internal state (including GapWorker prefetch
        // tasks), so there is no race with ViewFlinger or the GapWorker —
        // no more "Inconsistency detected" / "Invalid item position" crashes.
        // stopScroll() + setUserInputEnabled(false) still fire as a safety net
        // to suppress touch and smooth-scroll animations during the update.
        cancelStripPagerDriveIfNeeded();
        preparePagerForStructuralSync();

        mTerminalPagerAdapter.syncWithServiceList(service.getTermuxSessions());

        TerminalSession landingTarget = resolveLandingTarget(target, service, restoreIndex);

        // The adapter now matches the live list. One landing owns the pager move, the active
        // index, the tab highlight and the per-session side effects. A close that already
        // landed its heir before removal passes force=false, so this sync cannot run a second
        // selection pass over the same tab.
        int activeIndex = landOnSession(landingTarget, restoreIndex, false, false);
        if (activeIndex < 0) {
            activeIndex = Math.max(0, mTerminalPager.getCurrentItem());
        }

        rearmPlaceholderAndInput(activeIndex);
    }

    private int resolveRestoreIndex(@NonNull TermuxService service, int newSize, int oldSize,
                                    @Nullable TerminalSession target) {
        int restoreIndex = chooseRestoreIndex(service, newSize, oldSize, target);
        if (restoreIndex < 0) {
            restoreIndex = mTerminalPager.getCurrentItem();
        }
        if (restoreIndex < 0) {
            restoreIndex = 0;
        }
        // Clamp to the new upper bound (e.g. closing the last tab should select the new last tab,
        // not leave the pager on a stale out-of-range position).
        if (restoreIndex >= newSize) {
            restoreIndex = newSize - 1;
        }
        return restoreIndex;
    }

    private int chooseRestoreIndex(@NonNull TermuxService service, int newSize, int oldSize,
                                   @Nullable TerminalSession target) {
        if (mPendingInitialSession != null) {
            int index = service.getIndexOfSession(mPendingInitialSession);
            mPendingInitialSession = null;
            return index;
        }
        if (newSize > oldSize) {
            // A session was just added at the end of the list. Jump to its index so the new tab
            // becomes active immediately. Previously we restored the index of the *current*
            // session, leaving the pager parked on the old page with the terminal view still
            // pointing at the old session, so the new tab read as un-switchable.
            return newSize - 1;
        }
        if (target != null) {
            // A tab was just removed. Resolve the target's index in the NEW list — correct by
            // construction, and immune to the clamping mistakes the old stale-index logic needed.
            return service.getIndexOfSession(target);
        }
        // Non-removal update: keep the active page.
        return getActiveIndex();
    }

    private void preparePagerForStructuralSync() {
        final RecyclerView pagerRv = getPagerRecyclerView();
        if (pagerRv != null) {
            pagerRv.stopScroll();
        }
        mTerminalPager.setUserInputEnabled(false);
        // stopScroll() does not release the edge effects, so an over-drag held at this
        // moment would survive the rebuild with the pager still displaced. The session
        // list is about to change shape anyway — drop the displacement.
        if (mOverscroll != null) {
            mOverscroll.reset();
        }
    }

    @Nullable
    private TerminalSession resolveLandingTarget(@Nullable TerminalSession target,
                                                 @NonNull TermuxService service,
                                                 int restoreIndex) {
        return target != null ? target : terminalSessionAt(service, restoreIndex);
    }

    private void rearmPlaceholderAndInput(int activeIndex) {
        // Re-enable swipe only when there are ≥2 sessions — with a single tab a
        // horizontal drag should not show the stretch/bounce edge-effect animation.
        updatePagerUserInputEnabled();

        // syncWithServiceList() above drops the trailing placeholder page (it must, so the
        // diff operates on a clean real-session list). On a foreground-from-background this
        // path runs from onStart() WITHOUT a follow-up managePlaceholderForPosition() (the
        // re-selected page is the same index, so onPageSelected never fires — that callback
        // is what normally re-arms the placeholder). Without re-arming here, the rightmost
        // tab's right-swipe stays dead (the last real tab just stretches) until the user
        // switches tabs. Re-arm based on where we settled.
        managePlaceholderForPosition(activeIndex);

        // managePlaceholderForPosition() may have (re-)inserted the placeholder page, so the
        // effective page count is now one higher than the real-session count used by the
        // updatePagerUserInputEnabled() call above (which ran while the placeholder was still
        // dropped). With a single real session this left setUserInputEnabled(false) even
        // though the placeholder now provides a real "next page" to swipe into, killing the
        // right-swipe entirely after resume. Re-evaluate input now that the placeholder is
        // back in the count.
        updatePagerUserInputEnabled();

        // Arming/dropping the placeholder changes the page count, and dropping it while parked on it
        // moves the parked index. Re-land if that happened; the landing is idempotent.
        final int settledIndex = mTerminalPager.getCurrentItem();
        if (settledIndex != activeIndex) {
            landOnSession(null, settledIndex, false, false);
        }
    }

    /**
     * Debug oracle: one machine-parseable snapshot of every piece of "which page is active" state.
     * Logged by the {@code pagedump} debug command (tag {@code TIPanelCmd}).
     *
     * <p>The invariant to check after any add/close is that {@code active}, the session of
     * {@code tv}, the highlighted tab and the life session list all agree. None of this is visible
     * in {@code uistate} or {@code dumpsys input_method} — see docs/tab-close-architectural-fix.md.
     */
    public String dumpPageState() {
        StringBuilder sb = new StringBuilder("PAGEDUMP");
        TermuxService service = mActivity.getTermuxService();
        int sessions = (service == null) ? 0 : service.getTermuxSessionsSize();
        appendPagerSummary(sb, sessions);
        appendRecyclerChildren(sb);
        appendSessionList(sb, service, sessions);
        return sb.toString();
    }

    private void appendPagerSummary(@NonNull StringBuilder sb, int sessions) {
        sb.append(" sessions=").append(sessions);
        appendPagerIndex(sb);
        sb.append(" active=").append(getActiveIndex());
        appendAdapterCounts(sb);
        sb.append(" activeSession=").append(id(getActiveSession()));
        appendTerminalViewState(sb);
        appendTabSelection(sb);
    }

    private void appendPagerIndex(@NonNull StringBuilder sb) {
        sb.append(" pager=").append(mTerminalPager != null ? mTerminalPager.getCurrentItem() : -1);
    }

    private void appendAdapterCounts(@NonNull StringBuilder sb) {
        sb.append(" adapterSessions=").append(mTerminalPagerAdapter != null
                ? mTerminalPagerAdapter.getSessionCount() : -1);
        sb.append(" adapterItems=").append(mTerminalPagerAdapter != null
                ? mTerminalPagerAdapter.getItemCount() : -1);
        sb.append(" placeholder=").append(mTerminalPagerAdapter != null
                && mTerminalPagerAdapter.isPlaceholderActive()
                ? mTerminalPagerAdapter.getPlaceholderIndex() : -1);
        sb.append(" sizeAuth=").append(mTerminalPagerAdapter != null
                ? mTerminalPagerAdapter.describeSizeAuthorityState() : "none");
    }

    private void appendTerminalViewState(@NonNull StringBuilder sb) {
        TerminalView tv = mActivity.getTerminalView();
        sb.append(" tv=").append(tv == null ? CommonValues.NULL_STRING : id(tv.getCurrentSession()));
        sb.append(" tvAttached=").append(tv != null && tv.isAttachedToWindow() ? 1 : 0);
        sb.append(" tvAuth=").append(tv != null && tv.hasSizeAuthority() ? 1 : 0);
    }

    private void appendTabSelection(@NonNull StringBuilder sb) {
        TermuxSessionTabsController tabs = mActivity.getTermuxSessionTabsController();
        sb.append(" tabSel=").append(tabs != null ? tabs.getCurrentSessionIndex() : -2);
    }

    private void appendRecyclerChildren(@NonNull StringBuilder sb) {
        // What the RecyclerView is ACTUALLY showing: scroll offset and, for every attached page
        // child, its adapter position and the session its TerminalView displays. This is the only
        // way to see "the closed session's page is still the one on screen" — every field above
        // reports what the app BELIEVES is active.
        RecyclerView rv = getPagerRecyclerView();
        sb.append(" scrollX=").append(mTerminalPager != null ? mTerminalPager.getScrollX() : -1);
        if (rv == null) {
            return;
        }
        for (int i = 0; i < rv.getChildCount(); i++) {
            android.view.View child = rv.getChildAt(i);
            RecyclerView.ViewHolder vh = rv.getChildViewHolder(child);
            int pos = (vh == null) ? RecyclerView.NO_POSITION : vh.getAdapterPosition();
            TerminalView ctv = (vh instanceof TerminalPagerAdapter.TerminalPageViewHolder)
                    ? ((TerminalPagerAdapter.TerminalPageViewHolder) vh).mTerminalView : null;
            sb.append(" |child").append(i).append(" pos=").append(pos)
              .append(" x=").append(child.getLeft())
              .append(" s=").append(ctv == null ? CommonValues.NULL_STRING : id(ctv.getCurrentSession()))
              .append(" auth=").append(ctv != null && ctv.hasSizeAuthority() ? 1 : 0);
        }
    }

    private void appendSessionList(@NonNull StringBuilder sb, @Nullable TermuxService service,
                                   int sessions) {
        for (int i = 0; i < sessions; i++) {
            TerminalSession s = terminalSessionAt(service, i);
            sb.append(" |s").append(i).append("=").append(id(s));
            sb.append(" view=").append(mTerminalPagerAdapter != null
                    && mTerminalPagerAdapter.getViewForSession(s) != null ? 1 : 0);
        }
    }

    private static String id(@Nullable TerminalSession session) {
        return session == null ? CommonValues.NULL_STRING : Integer.toHexString(System.identityHashCode(session));
    }

    /** Resolve the {@link TerminalView} of the currently active pager page, resolving it live. */
    @Nullable
    public TerminalView getActiveTerminalView() {
        if (mActivity.getTerminalView() != null) {
            return mActivity.getTerminalView();
        }
        if (mTerminalPager != null) {
            TerminalView pageView = getPagerPageView(mTerminalPager.getCurrentItem());
            if (pageView != null) {
                return pageView;
            }
        }
        return null;
    }

    public ViewPager2 getTerminalPager() {
        return mTerminalPager;
    }

    /**
     * Release resources held by the manager. Called from the owning activity's onDestroy so the
     * SharedPreferences listener registered in {@link #setup()} does not leak the activity across
     * recreations (each new activity builds a fresh manager).
     */
    public void destroy() {
        mSwitchCoordinator.destroy();
        mActivity.clearPendingBoundActiveView();
        mActivity.cancelTabSwitchInputTransaction();
        if (mPrefs != null) {
            mPrefs.unregisterOnSharedPreferenceChangeListener(mPrefsListener);
            mPrefs = null;
        }
        // Cancel any in-flight spring-back so it cannot outlive the activity (it holds the pager's
        // RecyclerView through the animator's update listener).
        if (mOverscroll != null) {
            mOverscroll.destroy();
            mOverscroll = null;
        }
        mPagerOverscrollListener = null;
        // Unhook the callbacks and finger tracker so nothing outlives the activity.
        if (mPageChangeCallback != null) {
            mTerminalPager.unregisterOnPageChangeCallback(mPageChangeCallback);
            mPageChangeCallback = null;
        }
        if (mAttachedPagerRecyclerView != null) {
            if (mChildAttachListener != null) {
                mAttachedPagerRecyclerView.removeOnChildAttachStateChangeListener(mChildAttachListener);
                mChildAttachListener = null;
            }
            mAttachedPagerRecyclerView.removeOnItemTouchListener(mPickerTouchListener);
            mAttachedPagerRecyclerView = null;
        } else {
            RecyclerView pagerRv = getPagerRecyclerView();
            if (pagerRv != null) {
                if (mChildAttachListener != null) {
                    pagerRv.removeOnChildAttachStateChangeListener(mChildAttachListener);
                    mChildAttachListener = null;
                }
                pagerRv.removeOnItemTouchListener(mPickerTouchListener);
            }
        }
    }
}
