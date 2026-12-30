package com.termux.app.terminal.io;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.os.Bundle;
import android.view.View;

import com.termux.terminal.TerminalSession;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * State-machine tests for {@link ImeStateController}: switch policy (ON/OFF), tokenized rapid
 * switches, structural detach classification, user override and stale pending requests.
 *
 * <p>Uses a fake {@link ImeStateController.Platform} so no Activity/IME window is needed. Real
 * Robolectric {@link View} instances serve as identity handles.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class ImeStateControllerTest {

    private static final class FakePlatform implements ImeStateController.Platform {
        boolean followTabSwitch;
        boolean imeVisible;
        boolean syncAllowed = true;
        boolean focusedInputDetached;
        boolean overviewShowing;
        boolean overviewRestoring;
        boolean restoringKeyboard;
        boolean pendingRestore;
        boolean canShow = true;
        View syncTarget;
        View currentFocus;
        View activeTerminalView;
        boolean deferStructuralPosts;
        boolean postStructuralResult = true;
        final List<Runnable> structuralPosts = new ArrayList<>();
        final List<String> requests = new ArrayList<>();

        @Override public boolean isFollowTabSwitchEnabled() { return followTabSwitch; }
        @Override public boolean computeImeVisibility() { return imeVisible; }
        @Override public boolean isImeSyncAllowed() { return syncAllowed; }
        @Override public boolean isFocusedInputDetached() { return focusedInputDetached; }
        @Override public boolean isOverviewShowing() { return overviewShowing; }
        @Override public boolean isOverviewRestoringFocus() { return overviewRestoring; }
        @Override public boolean isRestoringKeyboard() { return restoringKeyboard; }
        @Override public boolean isPendingKeyboardRestore() { return pendingRestore; }
        @Override public boolean canShowForUser() { return canShow; }
        @Override public void prepareAdjustResize() { }
        @Override public void showKeyboard(View target) { requests.add("show"); imeVisible = true; }
        @Override public void hideKeyboard(View target) { requests.add("hide"); imeVisible = false; }
        @Override public View resolveSyncTarget(View explicitTarget) {
            return explicitTarget != null ? explicitTarget : syncTarget;
        }
        @Override public View resolveIssueTarget(View explicitTarget) {
            return explicitTarget != null ? explicitTarget : syncTarget;
        }
        @Override public View getCurrentFocus() { return currentFocus; }
        @Override public View getActiveTerminalView() { return activeTerminalView; }
        @Override public boolean postStructuralSync(Runnable action) {
            if (!postStructuralResult) {
                return false;
            }
            if (deferStructuralPosts) {
                structuralPosts.add(action);
            } else {
                action.run();
            }
            return true;
        }

        int count(String request) {
            int n = 0;
            for (String r : requests) if (request.equals(r)) n++;
            return n;
        }
    }

    private SessionUiStateStore store;
    private FakePlatform platform;
    private ImeStateController controller;
    private View targetView;
    private View otherView;
    private TerminalSession sessionA;
    private TerminalSession sessionB;
    private TerminalSession sessionC;

    @Before
    public void setUp() {
        store = new SessionUiStateStore();
        platform = new FakePlatform();
        targetView = stubView();
        otherView = stubView();
        platform.syncTarget = targetView;
        controller = new ImeStateController(platform, store);
        sessionA = newSession();
        sessionB = newSession();
        sessionC = newSession();
    }

    private static TerminalSession newSession() {
        return new TerminalSession(null, null, null, null, null, null);
    }

    private static View stubView() {
        return new View(RuntimeEnvironment.getApplication());
    }

    /** A view whose deferred post runs immediately, for testing showFromUserDeferred(). */
    private static View attachedPostingView() {
        return new View(RuntimeEnvironment.getApplication()) {
            @Override public boolean post(Runnable action) {
                action.run();
                return true;
            }

            @Override public boolean isAttachedToWindow() {
                return true;
            }
        };
    }

    // ── OFF: PRESERVE_CURRENT never reads/writes target keyboard memory ─────────

    @Test
    public void offSwitchPreservesVisibleStateAndIgnoresTargetHiddenMemory() {
        store.setSoftKeyboardVisibleIntent(true);
        store.setSoftKeyboardIntent(sessionB, false);
        platform.followTabSwitch = false;
        platform.imeVisible = true;
        controller = new ImeStateController(platform, store);

        long token = controller.beginSwitch(sessionB);
        assertEquals(ImeStateController.SwitchMode.PRESERVE_CURRENT,
                controller.resolveSwitchMode());
        assertFalse(controller.onSwitchTargetReady(token, targetView));

        assertTrue(controller.isDesiredVisible());
        assertFalse(store.isSoftKeyboardIntent(sessionB));
        assertEquals(0, platform.requests.size());
    }

    @Test
    public void offSwitchPreservesHiddenStateAndIgnoresTargetVisibleMemory() {
        store.setSoftKeyboardVisibleIntent(false);
        store.setSoftKeyboardIntent(sessionB, true);
        platform.followTabSwitch = false;
        platform.imeVisible = false;
        controller = new ImeStateController(platform, store);

        long token = controller.beginSwitch(sessionB);
        assertFalse(controller.onSwitchTargetReady(token, targetView));

        assertFalse(controller.isDesiredVisible());
        assertTrue(store.isSoftKeyboardIntent(sessionB));
        assertEquals(0, platform.requests.size());
    }

    @Test
    public void offSwitchWithHiddenKeyboardCollapsesFocusedOpenPanelWithoutShowingIme() {
        store.setSoftKeyboardVisibleIntent(false);
        store.setSoftKeyboardIntent(sessionB, false);
        store.setVisible(sessionB.mHandle, true);
        store.setFocusOnInput(sessionB, true);
        platform.followTabSwitch = false;
        platform.imeVisible = false;
        controller = new ImeStateController(platform, store);

        long token = controller.beginSwitch(sessionB);
        assertFalse(controller.resolvePanelVisibleForSwitch(sessionB, true));
        assertFalse(controller.shouldFocusInputPanelOnSwitch(sessionB, true, true));
        assertFalse(controller.onSwitchTargetReady(token, targetView));

        assertFalse(controller.isDesiredVisible());
        assertTrue(platform.requests.isEmpty());
        assertFalse(store.isSoftKeyboardIntent(sessionB));
    }

    @Test
    public void offSwitchWithHiddenKeyboardCollapsesUnfocusedOpenPanel() {
        store.setSoftKeyboardVisibleIntent(false);
        store.setSoftKeyboardIntent(sessionB, true);
        store.setVisible(sessionB.mHandle, true);
        store.setFocusOnInput(sessionB, false);
        platform.followTabSwitch = false;
        platform.imeVisible = false;
        controller = new ImeStateController(platform, store);

        long token = controller.beginSwitch(sessionB);
        assertFalse(controller.resolvePanelVisibleForSwitch(sessionB, true));
        assertFalse(controller.shouldFocusInputPanelOnSwitch(sessionB, true, false));
        assertFalse(controller.onSwitchTargetReady(token, targetView));

        assertFalse(controller.isDesiredVisible());
        assertTrue(platform.requests.isEmpty());
    }

    @Test
    public void offSwitchWithVisibleKeyboardKeepsFocusedOpenPanel() {
        store.setSoftKeyboardVisibleIntent(true);
        store.setSoftKeyboardIntent(sessionB, false);
        store.setVisible(sessionB.mHandle, true);
        store.setFocusOnInput(sessionB, true);
        platform.followTabSwitch = false;
        platform.imeVisible = true;
        controller = new ImeStateController(platform, store);

        long token = controller.beginSwitch(sessionB);
        assertTrue(controller.resolvePanelVisibleForSwitch(sessionB, true));
        assertTrue(controller.shouldFocusInputPanelOnSwitch(sessionB, true, true));
        assertFalse(controller.onSwitchTargetReady(token, targetView));

        assertTrue(controller.isDesiredVisible());
        assertTrue(platform.requests.isEmpty());
        assertFalse(store.isSoftKeyboardIntent(sessionB));
    }

    @Test
    public void offOverviewSelectionDoesNotRestorePreOverviewKeyboard() {
        store.setSoftKeyboardVisibleIntent(true); // keyboard was open before the overview
        store.setSoftKeyboardIntent(sessionB, true); // target memory must be ignored
        platform.followTabSwitch = false;
        platform.imeVisible = false; // overview hid the keyboard
        platform.overviewRestoring = true; // overview is closing into the selected card
        controller = new ImeStateController(platform, store);

        long token = controller.beginSwitch(sessionB);
        assertFalse(controller.onSwitchTargetReady(token, targetView));

        assertFalse(controller.isDesiredVisible());
        assertTrue(platform.requests.isEmpty());
    }

    @Test
    public void onOverviewSelectionKeepsKeyboardHiddenEvenWithTargetVisibleMemory() {
        store.setSoftKeyboardVisibleIntent(false);
        store.setSoftKeyboardIntent(sessionB, true);
        platform.followTabSwitch = true;
        platform.imeVisible = false; // overview hid the keyboard
        platform.overviewRestoring = true; // overview is closing into the selected card
        controller = new ImeStateController(platform, store);

        long token = controller.beginSwitch(sessionB);
        assertFalse(controller.onSwitchTargetReady(token, targetView));

        assertFalse(controller.isDesiredVisible());
        assertTrue(platform.requests.isEmpty());
    }

    @Test
    public void onSwitchWithHiddenKeyboardCollapsesOpenPanelInsteadOfShowingKeyboard() {
        store.setSoftKeyboardVisibleIntent(false);
        store.setSoftKeyboardIntent(sessionB, false);
        store.setVisible(sessionB.mHandle, true);
        store.setFocusOnInput(sessionB, false);
        platform.followTabSwitch = true;
        platform.imeVisible = false;
        controller = new ImeStateController(platform, store);

        long token = controller.beginSwitch(sessionB);
        assertFalse(controller.resolvePanelVisibleForSwitch(sessionB, true));
        assertFalse(controller.shouldFocusInputPanelOnSwitch(sessionB, true, false));
        assertFalse(controller.onSwitchTargetReady(token, targetView));

        assertFalse(controller.isDesiredVisible());
        assertTrue(platform.requests.isEmpty());
    }

    @Test
    public void onSwitchWithVisibleKeyboardAlwaysFocusesOpenPanel() {
        store.setSoftKeyboardVisibleIntent(false);
        store.setSoftKeyboardIntent(sessionB, true);
        store.setVisible(sessionB.mHandle, true);
        store.setFocusOnInput(sessionB, false);
        platform.followTabSwitch = true;
        platform.imeVisible = false;
        controller = new ImeStateController(platform, store);

        long token = controller.beginSwitch(sessionB);
        assertTrue(controller.resolvePanelVisibleForSwitch(sessionB, true));
        assertTrue(controller.shouldFocusInputPanelOnSwitch(sessionB, true, false));
        assertTrue(controller.onSwitchTargetReady(token, targetView));

        assertTrue(controller.isDesiredVisible());
        assertEquals(Arrays.asList("show"), platform.requests);
    }

    @Test
    public void openPanelFocusPolicyFollowsKeyboardRestorationMode() {
        store.setVisible(sessionA.mHandle, true);
        store.setSoftKeyboardIntent(sessionA, true);
        platform.followTabSwitch = true;
        controller = new ImeStateController(platform, store);
        assertTrue(controller.shouldFocusInputPanelOnSwitch(sessionA, true, false));
        assertTrue(controller.shouldFocusInputPanelOnSwitch(sessionA, true, true));
        assertFalse(controller.shouldFocusInputPanelOnSwitch(sessionA, false, true));

        store.setSoftKeyboardIntent(sessionA, false);
        assertFalse(controller.shouldFocusInputPanelOnSwitch(sessionA, true, true));

        platform.followTabSwitch = false;
        assertFalse(controller.shouldFocusInputPanelOnSwitch(sessionA, true, false));
        assertTrue(controller.shouldFocusInputPanelOnSwitch(sessionA, true, true));
    }

    @Test
    public void onOverviewSelectionClearsTargetMemoryForLaterSwitchBack() {
        store.setSoftKeyboardVisibleIntent(true); // keyboard was open before the overview
        store.setSoftKeyboardIntent(sessionA, true);
        store.setVisible(sessionA.mHandle, true);
        store.setFocusOnInput(sessionA, true);
        platform.followTabSwitch = true;
        platform.imeVisible = false; // overview hid the keyboard
        platform.overviewRestoring = true;
        controller = new ImeStateController(platform, store);

        long overviewToken = controller.beginSwitch(sessionA);
        assertFalse(controller.onSwitchTargetReady(overviewToken, targetView));

        assertFalse(controller.isDesiredVisible());
        assertFalse(store.isSoftKeyboardVisibleIntent());
        assertFalse(store.isSoftKeyboardIntent(sessionA));
        assertFalse(store.isVisible(sessionA.mHandle));
        assertFalse(store.isFocusOnInput(sessionA));

        // A later ordinary switch back to the same terminal must not resurrect the keyboard.
        platform.overviewRestoring = false;
        long laterToken = controller.beginSwitch(sessionA);
        assertFalse(controller.onSwitchTargetReady(laterToken, targetView));
        assertFalse(controller.isDesiredVisible());
        assertTrue(platform.requests.isEmpty());
    }

    @Test
    public void offOverviewSelectionClearsFocusedPanelForLaterSwitchBack() {
        store.setSoftKeyboardVisibleIntent(true);
        store.setVisible(sessionA.mHandle, true);
        store.setFocusOnInput(sessionA, true);
        platform.followTabSwitch = false;
        platform.imeVisible = false;
        platform.overviewRestoring = true;
        controller = new ImeStateController(platform, store);

        long overviewToken = controller.beginSwitch(sessionA);
        assertFalse(controller.onSwitchTargetReady(overviewToken, targetView));

        platform.overviewRestoring = false;
        long laterToken = controller.beginSwitch(sessionA);
        assertFalse(controller.onSwitchTargetReady(laterToken, targetView));
        assertFalse(controller.isDesiredVisible());
        assertTrue(platform.requests.isEmpty());
    }

    // ── ON: FOLLOW_TARGET applies target memory once ───────────────────────────

    @Test
    public void onSwitchAppliesTargetHiddenIntentWithSingleHide() {
        store.setSoftKeyboardVisibleIntent(true);
        store.setSoftKeyboardIntent(sessionB, false);
        platform.followTabSwitch = true;
        platform.imeVisible = true;
        controller = new ImeStateController(platform, store);

        long token = controller.beginSwitch(sessionB);
        assertTrue(controller.onSwitchTargetReady(token, targetView));

        assertFalse(controller.isDesiredVisible());
        assertEquals(Arrays.asList("hide"), platform.requests);
        assertEquals(ImeStateController.Cause.SWITCH_POLICY,
                controller.onPhysicalVisibilityChanged(false, true));
        // Duplicate completion for the same token is a no-op.
        assertFalse(controller.onSwitchTargetReady(token, targetView));
        assertEquals(Arrays.asList("hide"), platform.requests);
    }

    @Test
    public void onSwitchAppliesTargetVisibleIntentWithSingleShow() {
        store.setSoftKeyboardVisibleIntent(false);
        store.setSoftKeyboardIntent(sessionC, true);
        platform.followTabSwitch = true;
        platform.imeVisible = false;
        controller = new ImeStateController(platform, store);

        long token = controller.beginSwitch(sessionC);
        assertTrue(controller.onSwitchTargetReady(token, targetView));

        assertTrue(controller.isDesiredVisible());
        assertEquals(Arrays.asList("show"), platform.requests);
        assertEquals(ImeStateController.Cause.SWITCH_POLICY,
                controller.onPhysicalVisibilityChanged(true, true));
    }

    @Test
    public void rapidSwitchStaleTokenCannotChangeState() {
        store.setSoftKeyboardVisibleIntent(true);
        store.setSoftKeyboardIntent(sessionB, true);
        store.setSoftKeyboardIntent(sessionC, false);
        platform.followTabSwitch = true;
        platform.imeVisible = true;
        controller = new ImeStateController(platform, store);

        long tokenB = controller.beginSwitch(sessionB);
        long tokenC = controller.beginSwitch(sessionC);
        assertNotEquals(tokenB, tokenC);

        assertFalse(controller.onSwitchTargetReady(tokenB, targetView));
        assertTrue(controller.isDesiredVisible());
        assertTrue(platform.requests.isEmpty());

        assertTrue(controller.onSwitchTargetReady(tokenC, targetView));
        assertFalse(controller.isDesiredVisible());
        assertEquals(Arrays.asList("hide"), platform.requests);
    }

    // ── Structural detach classification ─────────────────────────────────────

    @Test
    public void structuralDetachHideIsClassifiedAndDoesNotChangeDesiredOrMemory() {
        store.setSoftKeyboardVisibleIntent(true);
        store.setSoftKeyboardIntent(sessionB, false);
        platform.followTabSwitch = false;
        platform.imeVisible = true;
        controller = new ImeStateController(platform, store);

        long token = controller.beginSwitch(sessionB);
        controller.onStructuralInputTargetDetached();
        platform.imeVisible = false; // platform dropped the IME for the detached page

        assertEquals(ImeStateController.Cause.STRUCTURAL_DETACH,
                controller.onPhysicalVisibilityChanged(false, true));
        assertTrue(controller.isDesiredVisible());
        assertFalse(store.isSoftKeyboardIntent(sessionB));

        // OFF compensates back to the pre-switch desired state in one sync.
        assertTrue(controller.onSwitchTargetReady(token, targetView));
        assertEquals(Arrays.asList("show"), platform.requests);
        assertTrue(controller.isDesiredVisible());
    }

    @Test
    public void pagerChildDetachMarksOnlyTheServedPageAsStructural() {
        store.setSoftKeyboardVisibleIntent(true);
        platform.followTabSwitch = false;
        platform.imeVisible = true;
        platform.currentFocus = targetView;
        controller = new ImeStateController(platform, store);

        long token = controller.beginSwitch(sessionB);
        controller.onPagerChildDetached(otherView);
        platform.imeVisible = false;
        assertEquals(ImeStateController.Cause.USER_ACTION,
                controller.onPhysicalVisibilityChanged(false, true));
        controller.cancelSwitch();
        assertNotEquals(0L, token);

        platform.imeVisible = true;
        platform.currentFocus = targetView;
        controller.beginSwitch(sessionB);
        controller.onPagerChildDetached(targetView);
        platform.imeVisible = false;
        assertEquals(ImeStateController.Cause.STRUCTURAL_DETACH,
                controller.onPhysicalVisibilityChanged(false, true));
    }

    @Test
    public void focusedDetachedInputDuringSwitchAlsoClassifiesAsStructural() {
        store.setSoftKeyboardVisibleIntent(true);
        platform.followTabSwitch = false;
        platform.imeVisible = true;
        platform.focusedInputDetached = true;
        controller = new ImeStateController(platform, store);

        controller.beginSwitch(sessionB);
        assertEquals(ImeStateController.Cause.STRUCTURAL_DETACH,
                controller.onPhysicalVisibilityChanged(false, true));
        assertTrue(controller.isDesiredVisible());
    }

    @Test
    public void settleTargetReadyDuringSettleAppliesOnlyFinalIntent() {
        store.setSoftKeyboardVisibleIntent(true);
        store.setSoftKeyboardIntent(sessionA, true);
        store.setSoftKeyboardIntent(sessionB, true);
        store.setSoftKeyboardIntent(sessionC, false);
        platform.followTabSwitch = true;
        platform.imeVisible = true;
        platform.currentFocus = targetView;
        platform.activeTerminalView = targetView;
        controller = new ImeStateController(platform, store);

        final View finalPage = stubView();
        final long token = controller.beginSwitch(sessionC);

        // A coupled strip drive traverses intermediate pages; the old focused page detaches
        // structurally before the final target is known.
        platform.currentFocus = null;
        controller.onViewFocusChanged(targetView, false);
        controller.onPagerChildDetached(targetView);
        platform.imeVisible = false;
        assertEquals(ImeStateController.Cause.STRUCTURAL_DETACH,
                controller.onPhysicalVisibilityChanged(false, true));

        // Target ready during the settle (before IDLE / background preparation) uses only the
        // final target's memory; the physical hide already matches its hidden intent, so no
        // further show/hide is issued.
        assertFalse(controller.onSwitchTargetReady(token, finalPage));
        assertFalse(controller.isDesiredVisible());
        assertTrue(platform.requests.isEmpty());
        assertTrue(store.isSoftKeyboardIntent(sessionA));
        assertTrue(store.isSoftKeyboardIntent(sessionB));
        assertFalse(store.isSoftKeyboardIntent(sessionC));
    }

    @Test
    public void offSettleTargetReadyDuringSettleIgnoresIntermediateMemory() {
        store.setSoftKeyboardVisibleIntent(true);
        store.setSoftKeyboardIntent(sessionA, false);
        store.setSoftKeyboardIntent(sessionB, false);
        store.setSoftKeyboardIntent(sessionC, false);
        platform.followTabSwitch = false;
        platform.imeVisible = true;
        platform.currentFocus = targetView;
        platform.activeTerminalView = targetView;
        controller = new ImeStateController(platform, store);

        final View finalPage = stubView();
        final long token = controller.beginSwitch(sessionC);

        platform.currentFocus = null;
        controller.onViewFocusChanged(targetView, false);
        controller.onPagerChildDetached(targetView);
        platform.imeVisible = false;
        assertEquals(ImeStateController.Cause.STRUCTURAL_DETACH,
                controller.onPhysicalVisibilityChanged(false, true));

        // OFF restores the pre-switch desired state once, without consulting intermediate pages.
        assertTrue(controller.onSwitchTargetReady(token, finalPage));
        assertTrue(controller.isDesiredVisible());
        assertEquals(Arrays.asList("show"), platform.requests);
        assertFalse(store.isSoftKeyboardIntent(sessionA));
        assertFalse(store.isSoftKeyboardIntent(sessionB));
        assertFalse(store.isSoftKeyboardIntent(sessionC));
    }

    // ── User override wins over delayed policy ──────────────────────────────

    @Test
    public void userHideDuringSwitchOverridesTargetMemory() {
        store.setSoftKeyboardVisibleIntent(true);
        store.setSoftKeyboardIntent(sessionB, true);
        platform.followTabSwitch = true;
        platform.imeVisible = true; // old page still has the keyboard up
        controller = new ImeStateController(platform, store);

        long token = controller.beginSwitch(sessionB);
        controller.hideFromUser(targetView);
        assertFalse(controller.isDesiredVisible());
        assertEquals(Arrays.asList("hide"), platform.requests);

        // The landing must not re-read sessionB's remembered "visible" intent.
        assertFalse(controller.onSwitchTargetReady(token, targetView));
        assertFalse(controller.isDesiredVisible());
        assertEquals(Arrays.asList("hide"), platform.requests);
        assertTrue(store.isSoftKeyboardIntent(sessionB));
    }

    @Test
    public void restoredIntentSupersedesPendingSwitchPolicyCause() {
        store.setSoftKeyboardVisibleIntent(false);
        store.setSoftKeyboardIntent(sessionB, true);
        platform.followTabSwitch = true;
        platform.imeVisible = false;
        controller = new ImeStateController(platform, store);

        controller.applyRestore(targetView, true);
        assertEquals(Arrays.asList("show"), platform.requests);
        assertEquals(ImeStateController.Cause.RESTORE,
                controller.onPhysicalVisibilityChanged(true, true));
        assertTrue(controller.isDesiredVisible());
    }

    // ── Pending request lifecycle ────────────────────────────────────────────

    @Test
    public void stalePendingRequestDoesNotBlockNextSwitchSync() {
        store.setSoftKeyboardVisibleIntent(true);
        platform.followTabSwitch = false;
        platform.imeVisible = true;
        controller = new ImeStateController(platform, store);

        // A hide request whose physical event never arrives.
        controller.applyRestore(targetView, false);
        assertEquals(Arrays.asList("hide"), platform.requests);
        assertFalse(controller.isDesiredVisible());

        // Same decision while still outstanding must not duplicate the request.
        assertFalse(controller.syncIfNeeded(targetView, ImeStateController.Cause.SWITCH_POLICY));
        assertEquals(Arrays.asList("hide"), platform.requests);

        // The next completed switch owns one reconcile and must not be stranded.
        long token = controller.beginSwitch(sessionB);
        platform.imeVisible = true; // platform ignored the earlier hide; still visible
        assertTrue(controller.onSwitchTargetReady(token, targetView));
        assertEquals(Arrays.asList("hide", "hide"), platform.requests);
    }

    @Test
    public void pendingRequestClearsWhenPhysicalStateAlreadyMatches() {
        store.setSoftKeyboardVisibleIntent(true);
        platform.imeVisible = true;
        controller = new ImeStateController(platform, store);

        controller.applyRestore(targetView, false);
        assertEquals(Arrays.asList("hide"), platform.requests);

        // The window now reports hidden without a transition event.
        platform.imeVisible = false;
        assertFalse(controller.syncIfNeeded(targetView, ImeStateController.Cause.SWITCH_POLICY));
        assertEquals(Arrays.asList("hide"), platform.requests);

        // Pending was cleared, so a new user show is classified honestly.
        controller.showFromUser(targetView);
        assertEquals(Arrays.asList("hide", "show"), platform.requests);
        assertEquals(ImeStateController.Cause.USER_ACTION,
                controller.onPhysicalVisibilityChanged(true, true));
    }

    @Test
    public void pendingShowEventIsConsumedOnceAsPolicyCause() {
        store.setSoftKeyboardVisibleIntent(false);
        store.setSoftKeyboardIntent(sessionB, true);
        platform.followTabSwitch = true;
        platform.imeVisible = false;
        controller = new ImeStateController(platform, store);

        final long token = controller.beginSwitch(sessionB);
        assertTrue(controller.onSwitchTargetReady(token, targetView));
        assertEquals(Arrays.asList("show"), platform.requests);
        assertEquals(ImeStateController.Cause.SWITCH_POLICY,
                controller.onPhysicalVisibilityChanged(true, true));
        // No repeated event: visibility did not change.
        assertEquals(null, controller.onPhysicalVisibilityChanged(true, false));
    }

    // ── Create-append keep-page and backgrounds ──────────────────────────────

    @Test
    public void createAppendKeepPagePreservesDesiredWithoutReadingNewSession() {
        store.setSoftKeyboardVisibleIntent(true);
        store.setSoftKeyboardIntent(sessionC, false);
        platform.followTabSwitch = true;
        platform.imeVisible = true;
        controller = new ImeStateController(platform, store);

        long token = controller.beginSwitch(sessionA);
        assertTrue(controller.updateSwitchTarget(token, sessionC));
        assertFalse(controller.finishSwitchPreservingDesired(token));

        assertTrue(controller.isDesiredVisible());
        assertFalse(store.isSoftKeyboardIntent(sessionC));
        assertTrue(platform.requests.isEmpty());
        assertFalse(controller.finishSwitchPreservingDesired(token));
    }

    @Test
    public void backgroundAndOverviewHidesAreNotUserActions() {
        store.setSoftKeyboardVisibleIntent(true);
        platform.imeVisible = true;
        controller = new ImeStateController(platform, store);

        // Background hide with no pending request.
        platform.syncAllowed = false;
        platform.imeVisible = false;
        assertEquals(ImeStateController.Cause.BACKGROUND,
                controller.onPhysicalVisibilityChanged(false, true));

        // Overview hide is tracked by its explicit cause and desired stays visible.
        platform.syncAllowed = true;
        platform.imeVisible = true;
        controller.hideForOverview(targetView);
        assertEquals(Arrays.asList("hide"), platform.requests);
        assertEquals(ImeStateController.Cause.OVERVIEW,
                controller.onPhysicalVisibilityChanged(false, true));
        assertTrue(controller.isDesiredVisible());
    }

    @Test
    public void restoreFlagsClassifyPhysicalChanges() {
        store.setSoftKeyboardVisibleIntent(true);
        platform.imeVisible = true;
        controller = new ImeStateController(platform, store);

        platform.restoringKeyboard = true;
        platform.imeVisible = false;
        assertEquals(ImeStateController.Cause.RESTORE,
                controller.onPhysicalVisibilityChanged(false, true));

        platform.restoringKeyboard = false;
        platform.pendingRestore = true;
        platform.imeVisible = true;
        assertEquals(ImeStateController.Cause.RESTORE,
                controller.onPhysicalVisibilityChanged(true, true));
    }

    @Test
    public void pendingBoundActiveViewIsScopedToTransaction() {
        View bound = stubView();
        controller.setPendingBoundActiveView(bound);
        assertNotNull(bound);
        assertEquals(bound, controller.consumePendingBoundActiveView());
        assertEquals(null, controller.consumePendingBoundActiveView());

        controller.setPendingBoundActiveView(bound);
        controller.cancelSwitch();
        assertEquals(null, controller.consumePendingBoundActiveView());
    }

    // ── Policy snapshot and transaction identity ─────────────────────────────

    @Test
    public void switchModeIsSnapshottedAtBegin() {
        store.setSoftKeyboardVisibleIntent(true);
        store.setSoftKeyboardIntent(sessionB, false);
        platform.followTabSwitch = true;
        platform.imeVisible = true;
        controller = new ImeStateController(platform, store);

        long token = controller.beginSwitch(sessionB);
        platform.followTabSwitch = false; // toggled mid-switch; must not affect this transaction
        assertTrue(controller.onSwitchTargetReady(token, targetView));
        assertFalse(controller.isDesiredVisible());
        assertEquals(Arrays.asList("hide"), platform.requests);

        // Reverse: started with OFF, turned ON before landing must preserve current state.
        platform.requests.clear();
        store.setSoftKeyboardVisibleIntent(true);
        store.setSoftKeyboardIntent(sessionC, false);
        platform.followTabSwitch = false;
        platform.imeVisible = true;
        controller = new ImeStateController(platform, store);
        long offToken = controller.beginSwitch(sessionC);
        platform.followTabSwitch = true;
        assertFalse(controller.onSwitchTargetReady(offToken, targetView));
        assertTrue(controller.isDesiredVisible());
        assertTrue(platform.requests.isEmpty());
    }

    @Test
    public void beginOrContinueSwitchReusesSameTargetAndAdoptsNullTarget() {
        store.setSoftKeyboardVisibleIntent(true);
        platform.followTabSwitch = false;
        platform.imeVisible = true;
        controller = new ImeStateController(platform, store);

        long token = controller.beginSwitch(sessionB);
        assertEquals(token, controller.beginOrContinueSwitch(sessionB));
        assertTrue(controller.isSwitchTarget(sessionB));
        assertFalse(controller.isSwitchTarget(sessionC));
        assertFalse(controller.isSwitchTarget(null));

        long createToken = controller.beginSwitch(null);
        assertTrue(controller.beginOrContinueSwitch(sessionC) == createToken);
        assertTrue(controller.isSwitchTarget(sessionC));

        long newer = controller.beginOrContinueSwitch(sessionB);
        assertNotEquals(createToken, newer);
        assertTrue(controller.isSwitchTarget(sessionB));
    }

    @Test
    public void updateSwitchTargetRejectsStaleToken() {
        store.setSoftKeyboardVisibleIntent(true);
        platform.followTabSwitch = false;
        platform.imeVisible = true;
        controller = new ImeStateController(platform, store);

        long first = controller.beginSwitch(sessionA);
        long second = controller.beginSwitch(sessionB);
        assertFalse(controller.updateSwitchTarget(first, sessionC));
        assertTrue(controller.isSwitchTarget(sessionB));
        assertTrue(controller.updateSwitchTarget(second, sessionC));
        assertTrue(controller.isSwitchTarget(sessionC));
    }

    @Test
    public void cancelSwitchClearsStructuralMarkerAndPendingBoundView() {
        store.setSoftKeyboardVisibleIntent(true);
        platform.followTabSwitch = false;
        platform.imeVisible = true;
        platform.focusedInputDetached = true;
        controller = new ImeStateController(platform, store);

        long token = controller.beginSwitch(sessionB);
        controller.onStructuralInputTargetDetached();
        View bound = stubView();
        controller.setPendingBoundActiveView(bound);
        controller.cancelSwitch();
        assertFalse(controller.isSwitchActive());
        assertEquals(null, controller.consumePendingBoundActiveView());

        platform.imeVisible = false;
        assertEquals(ImeStateController.Cause.USER_ACTION,
                controller.onPhysicalVisibilityChanged(false, true));
        assertFalse(controller.onSwitchTargetReady(token, targetView));
    }

    @Test
    public void cancelSwitchIfTargetOnlyCancelsMatchingTarget() {
        store.setSoftKeyboardVisibleIntent(true);
        platform.followTabSwitch = false;
        platform.imeVisible = true;
        controller = new ImeStateController(platform, store);

        controller.beginSwitch(sessionB);
        controller.cancelSwitchIfTarget(sessionC);
        assertTrue(controller.isSwitchActive());
        assertTrue(controller.isSwitchTarget(sessionB));
        controller.cancelSwitchIfTarget(sessionB);
        assertFalse(controller.isSwitchActive());
    }

    // ── User actions, restore wrappers and overview ──────────────────────────

    @Test
    public void toggleFromUserFlipsPhysicalStateBothWays() {
        store.setSoftKeyboardVisibleIntent(false);
        platform.imeVisible = false;
        controller = new ImeStateController(platform, store);

        controller.toggleFromUser(targetView);
        assertTrue(controller.isDesiredVisible());
        assertEquals(Arrays.asList("show"), platform.requests);
        controller.onPhysicalVisibilityChanged(true, true);

        controller.toggleFromUser(targetView);
        assertFalse(controller.isDesiredVisible());
        assertEquals(Arrays.asList("show", "hide"), platform.requests);
        controller.onPhysicalVisibilityChanged(false, true);
    }

    @Test
    public void blockedShowFromUserChangesNothing() {
        store.setSoftKeyboardVisibleIntent(false);
        platform.imeVisible = false;
        platform.canShow = false;
        controller = new ImeStateController(platform, store);

        controller.showFromUser(targetView);
        controller.toggleFromUser(targetView);
        assertFalse(controller.isDesiredVisible());
        assertFalse(controller.hasUserOverride());
        assertFalse(controller.hasUserVisibleOverride());
        assertTrue(platform.requests.isEmpty());
    }

    @Test
    public void explicitUserShowOutranksStaleHiddenRestoreIntent() {
        store.setSoftKeyboardVisibleIntent(false);
        platform.imeVisible = false;
        controller = new ImeStateController(platform, store);

        // The user inserts an attachment into the input panel while returning from a picker:
        // this is an explicit show even when the stored keyboard intent is still hidden.
        controller.showFromUserDeferred(targetView);
        assertTrue(controller.hasUserOverride());
        assertTrue(controller.hasUserVisibleOverride());
        assertTrue(controller.isDesiredVisible());

        // A later explicit hide must not be treated as a visible override.
        controller.hideFromUser(targetView);
        assertTrue(controller.hasUserOverride());
        assertFalse(controller.hasUserVisibleOverride());
        assertFalse(controller.isDesiredVisible());
    }

    @Test
    public void deferredUserShowIssuesShowEvenWhenProbeAlreadySaysVisible() {
        store.setSoftKeyboardVisibleIntent(false);
        platform.imeVisible = true; // stale/false-positive reading
        controller = new ImeStateController(platform, store);

        controller.showFromUserDeferred(attachedPostingView());

        assertEquals(Arrays.asList("show"), platform.requests);
        assertTrue(controller.isDesiredVisible());
        assertTrue(controller.hasUserVisibleOverride());
    }

    @Test
    public void staleHideAfterDeferredShowWhenProbeWasStaleTrueIsNotAUserAction() {
        store.setSoftKeyboardVisibleIntent(false);
        platform.imeVisible = true; // stale/false-positive reading from before the picker return
        controller = new ImeStateController(platform, store);

        // The picker-return path explicitly opts into absorbing the stale transition.
        controller.showFromUserDeferredToleratingStaleVisibleProbe(attachedPostingView());
        assertEquals(Arrays.asList("show"), platform.requests);

        // A stale visible=true reading from before the show landed must not clear the guard.
        assertNull(controller.onPhysicalVisibilityChanged(true, false));

        // The pending hide from the pre-request state arrives after the explicit show.
        assertEquals(ImeStateController.Cause.STALE_HIDE,
                controller.onPhysicalVisibilityChanged(false, true));
        assertTrue(controller.isDesiredVisible());
        assertTrue(controller.hasUserVisibleOverride());

        // The keyboard's real show confirmation remains a normal user-visible transition.
        assertEquals(ImeStateController.Cause.USER_ACTION,
                controller.onPhysicalVisibilityChanged(true, true));
        assertTrue(controller.isDesiredVisible());
    }

    @Test
    public void foregroundDeferredShowWithVisibleProbeDoesNotArmStaleHideGuard() {
        store.setSoftKeyboardVisibleIntent(false);
        platform.imeVisible = true;
        controller = new ImeStateController(platform, store);

        // Restoring an input-history item while the panel and keyboard are already visible is an
        // ordinary foreground show, not a picker return with a stale visibility probe.
        controller.showFromUserDeferred(attachedPostingView());
        assertEquals(Arrays.asList("show"), platform.requests);
        assertTrue(controller.isDesiredVisible());
        assertTrue(controller.hasUserVisibleOverride());

        // The user's later Back press hides the keyboard for real and must not be reclassified as
        // a stale hide that instantly restores the panel and keyboard once.
        assertEquals(ImeStateController.Cause.USER_ACTION,
                controller.onPhysicalVisibilityChanged(false, true));
    }

    @Test
    public void deferredUserShowGuardClearsOnRealVisibleTransition() {
        store.setSoftKeyboardVisibleIntent(false);
        platform.imeVisible = false;
        controller = new ImeStateController(platform, store);

        controller.showFromUserDeferred(attachedPostingView());
        assertEquals(Arrays.asList("show"), platform.requests);

        // Confirming the show clears the guard: a later hide is a real user hide again.
        assertEquals(ImeStateController.Cause.USER_ACTION,
                controller.onPhysicalVisibilityChanged(true, true));
        assertEquals(ImeStateController.Cause.USER_ACTION,
                controller.onPhysicalVisibilityChanged(false, true));
    }

    @Test
    public void staleHideWhileUserShowPendingIsNotAUserAction() {
        store.setSoftKeyboardVisibleIntent(false);
        platform.imeVisible = false;
        controller = new ImeStateController(platform, store);

        controller.showFromUserDeferred(attachedPostingView());
        assertTrue(controller.isDesiredVisible());
        assertEquals(Arrays.asList("show"), platform.requests);

        // The old hidden state arrives after the explicit show request was issued.
        assertEquals(ImeStateController.Cause.STALE_HIDE,
                controller.onPhysicalVisibilityChanged(false, true));
        assertTrue(controller.isDesiredVisible());
        assertTrue(controller.hasUserVisibleOverride());

        // The real show confirmation is still classified as the user's show.
        assertEquals(ImeStateController.Cause.USER_ACTION,
                controller.onPhysicalVisibilityChanged(true, true));
        assertTrue(controller.isDesiredVisible());
    }

    @Test
    public void staleHideWhilePolicyShowPendingIsNotAUserAction() {
        store.setSoftKeyboardVisibleIntent(false);
        platform.imeVisible = false;
        controller = new ImeStateController(platform, store);

        controller.applyRestore(targetView, true);
        assertEquals(Arrays.asList("show"), platform.requests);

        assertEquals(ImeStateController.Cause.STALE_HIDE,
                controller.onPhysicalVisibilityChanged(false, true));
        assertTrue(controller.isDesiredVisible());
    }

    @Test
    public void honestUserVisibilityChangeOverridesActiveSwitch() {
        store.setSoftKeyboardVisibleIntent(true);
        store.setSoftKeyboardIntent(sessionB, true);
        platform.followTabSwitch = true;
        platform.imeVisible = true;
        controller = new ImeStateController(platform, store);

        long token = controller.beginSwitch(sessionB);
        platform.imeVisible = false;
        assertEquals(ImeStateController.Cause.USER_ACTION,
                controller.onPhysicalVisibilityChanged(false, true));
        controller.onHonestUserVisibilityChange(false);
        assertFalse(controller.isDesiredVisible());

        assertFalse(controller.onSwitchTargetReady(token, targetView));
        assertFalse(controller.isDesiredVisible());
        assertTrue(platform.requests.isEmpty());
    }

    @Test
    public void honestUserVisibilityChangeClearsExpectedStructuralDrop() {
        store.setSoftKeyboardVisibleIntent(true);
        platform.followTabSwitch = false;
        platform.imeVisible = true;
        controller = new ImeStateController(platform, store);

        controller.beginSwitch(sessionB);
        controller.onStructuralInputTargetDetached();
        controller.onHonestUserVisibilityChange(true);
        platform.imeVisible = false;
        assertEquals(ImeStateController.Cause.USER_ACTION,
                controller.onPhysicalVisibilityChanged(false, true));
    }

    @Test
    public void restoreWrappersAlignPhysicalStateAndClassifyCause() {
        store.setSoftKeyboardVisibleIntent(false);
        platform.imeVisible = false;
        controller = new ImeStateController(platform, store);

        controller.showFromRestore(targetView, false);
        assertTrue(controller.isDesiredVisible());
        assertEquals(Arrays.asList("show"), platform.requests);
        assertEquals(ImeStateController.Cause.RESTORE,
                controller.onPhysicalVisibilityChanged(true, true));

        controller.hideFromRestore(targetView, true);
        assertFalse(controller.isDesiredVisible());
        assertEquals(Arrays.asList("show", "hide"), platform.requests);
        assertEquals(ImeStateController.Cause.RESTORE,
                controller.onPhysicalVisibilityChanged(false, true));
    }

    @Test
    public void disabledKeyboardHideAlignsDesiredAndClearsPendingMarker() {
        store.setSoftKeyboardVisibleIntent(true);
        platform.imeVisible = true;
        controller = new ImeStateController(platform, store);

        controller.hideForDisabledKeyboard(targetView);
        assertFalse(controller.isDesiredVisible());
        assertEquals(Arrays.asList("hide"), platform.requests);
        assertEquals(ImeStateController.Cause.RESTORE,
                controller.onPhysicalVisibilityChanged(false, true));
    }

    @Test
    public void applyRestoreIsNoOpWhenAlreadyAligned() {
        store.setSoftKeyboardVisibleIntent(false);
        platform.imeVisible = false;
        controller = new ImeStateController(platform, store);

        controller.applyRestore(targetView, false);
        assertFalse(controller.isDesiredVisible());
        assertTrue(platform.requests.isEmpty());
    }

    @Test
    public void overviewHideAndRestoreRoundTrip() {
        store.setSoftKeyboardVisibleIntent(true);
        platform.imeVisible = true;
        controller = new ImeStateController(platform, store);

        controller.hideForOverview(targetView);
        assertEquals(Arrays.asList("hide"), platform.requests);
        assertEquals(ImeStateController.Cause.OVERVIEW,
                controller.onPhysicalVisibilityChanged(false, true));
        assertTrue(controller.isDesiredVisible());

        controller.restoreAfterOverview(targetView, true);
        assertEquals(Arrays.asList("hide", "show"), platform.requests);
        assertEquals(ImeStateController.Cause.OVERVIEW,
                controller.onPhysicalVisibilityChanged(true, true));
        assertTrue(controller.isDesiredVisible());

        // Already hidden: hideForOverview issues nothing.
        platform.requests.clear();
        platform.imeVisible = false;
        controller.hideForOverview(targetView);
        assertTrue(platform.requests.isEmpty());
    }

    // ── Visibility event classification edges ────────────────────────────────

    @Test
    public void mismatchedPendingEventFallsThroughToClassification() {
        store.setSoftKeyboardVisibleIntent(true);
        platform.imeVisible = true;
        controller = new ImeStateController(platform, store);

        controller.applyRestore(targetView, false);
        assertEquals(Arrays.asList("hide"), platform.requests);
        // The platform hid/reported visibility differently than requested (still visible).
        platform.imeVisible = true;
        assertEquals(ImeStateController.Cause.USER_ACTION,
                controller.onPhysicalVisibilityChanged(true, true));
    }

    @Test
    public void visibleEventClearsStructuralMarker() {
        store.setSoftKeyboardVisibleIntent(true);
        platform.followTabSwitch = false;
        platform.imeVisible = true;
        platform.focusedInputDetached = true;
        controller = new ImeStateController(platform, store);

        controller.beginSwitch(sessionB);
        controller.onStructuralInputTargetDetached();
        controller.onPhysicalVisibilityChanged(true, false);

        platform.imeVisible = false;
        assertEquals(ImeStateController.Cause.STRUCTURAL_DETACH,
                controller.onPhysicalVisibilityChanged(false, true));
    }

    @Test
    public void classificationPrecedencePrefersOverviewThenRestoreThenBackground() {
        store.setSoftKeyboardVisibleIntent(true);
        platform.imeVisible = false;
        controller = new ImeStateController(platform, store);

        platform.overviewShowing = true;
        platform.restoringKeyboard = true;
        platform.syncAllowed = false;
        assertEquals(ImeStateController.Cause.OVERVIEW,
                controller.onPhysicalVisibilityChanged(false, true));

        platform.overviewShowing = false;
        assertEquals(ImeStateController.Cause.RESTORE,
                controller.onPhysicalVisibilityChanged(false, true));

        platform.restoringKeyboard = false;
        assertEquals(ImeStateController.Cause.BACKGROUND,
                controller.onPhysicalVisibilityChanged(false, true));
    }

    // ── Follow-target fallback and sync gating ───────────────────────────────

    @Test
    public void onSwitchFallsBackToGlobalIntentForUnrememberedTarget() {
        store.setSoftKeyboardVisibleIntent(true); // no per-session intent for sessionB
        platform.followTabSwitch = true;
        platform.imeVisible = false;
        controller = new ImeStateController(platform, store);

        long token = controller.beginSwitch(sessionB);
        assertTrue(controller.onSwitchTargetReady(token, targetView));
        assertTrue(controller.isDesiredVisible());
        assertEquals(Arrays.asList("show"), platform.requests);
    }

    @Test
    public void syncIfNeededRespectsGates() {
        store.setSoftKeyboardVisibleIntent(true);
        platform.followTabSwitch = false;
        platform.imeVisible = false;
        controller = new ImeStateController(platform, store);

        platform.syncAllowed = false;
        assertFalse(controller.syncIfNeeded(targetView, ImeStateController.Cause.SWITCH_POLICY));
        platform.syncAllowed = true;

        platform.canShow = false;
        assertFalse(controller.syncIfNeeded(targetView, ImeStateController.Cause.SWITCH_POLICY));
        platform.canShow = true;

        platform.syncTarget = null;
        assertFalse(controller.syncIfNeeded(null, ImeStateController.Cause.SWITCH_POLICY));
        platform.syncTarget = targetView;

        assertTrue(controller.syncIfNeeded(targetView, ImeStateController.Cause.SWITCH_POLICY));
        assertEquals(Arrays.asList("show"), platform.requests);
    }

    @Test
    public void syncIfNeededSupersedesStalePendingWithNewerDesiredState() {
        store.setSoftKeyboardVisibleIntent(true);
        platform.imeVisible = true;
        controller = new ImeStateController(platform, store);

        controller.applyRestore(targetView, false);
        assertEquals(Arrays.asList("hide"), platform.requests);
        // A newer logical decision (visible) while the old hide is still unanswered; the
        // platform reports visible, matching the new decision.
        controller.onHonestUserVisibilityChange(true);
        platform.imeVisible = true;
        assertFalse(controller.syncIfNeeded(targetView, ImeStateController.Cause.SWITCH_POLICY));
        assertEquals(Arrays.asList("hide"), platform.requests);

        // The stale pending flag was cleared, so a later hide is issued once.
        controller.onHonestUserVisibilityChange(false);
        assertTrue(controller.syncIfNeeded(targetView, ImeStateController.Cause.SWITCH_POLICY));
        assertEquals(Arrays.asList("hide", "hide"), platform.requests);
    }

    @Test
    public void finishSwitchPreservingDesiredSyncsPhysicalMismatchOnce() {
        store.setSoftKeyboardVisibleIntent(true);
        platform.followTabSwitch = true;
        platform.imeVisible = false;
        controller = new ImeStateController(platform, store);

        long token = controller.beginSwitch(sessionB);
        assertTrue(controller.finishSwitchPreservingDesired(token));
        assertTrue(controller.isDesiredVisible());
        assertEquals(Arrays.asList("show"), platform.requests);
        assertFalse(controller.finishSwitchPreservingDesired(token));
        assertEquals(Arrays.asList("show"), platform.requests);
    }

    // ── Structural hide compensation outside a switch ────────────────────────

    @Test
    public void structuralHideOutsideSwitchCompensatesOnce() {
        store.setSoftKeyboardVisibleIntent(true);
        platform.followTabSwitch = false;
        platform.imeVisible = false;
        controller = new ImeStateController(platform, store);

        platform.deferStructuralPosts = true;
        controller.onStructuralHide();
        controller.onStructuralHide(); // deduplicated while the sync is posted
        assertEquals(1, platform.structuralPosts.size());
        assertTrue(platform.requests.isEmpty());

        platform.structuralPosts.remove(0).run();
        assertEquals(Arrays.asList("show"), platform.requests);
    }

    @Test
    public void structuralHideIsSkippedWhenHiddenOrSwitching() {
        store.setSoftKeyboardVisibleIntent(false);
        platform.imeVisible = false;
        controller = new ImeStateController(platform, store);
        controller.onStructuralHide();
        assertTrue(platform.structuralPosts.isEmpty());

        store.setSoftKeyboardVisibleIntent(true);
        platform.imeVisible = false;
        controller = new ImeStateController(platform, store);
        controller.beginSwitch(sessionB);
        controller.onStructuralHide();
        assertTrue(platform.structuralPosts.isEmpty());
        controller.cancelSwitch();
    }

    @Test
    public void failedStructuralPostCanBeRetried() {
        store.setSoftKeyboardVisibleIntent(true);
        platform.imeVisible = false;
        controller = new ImeStateController(platform, store);

        platform.deferStructuralPosts = true;
        platform.postStructuralResult = false;
        controller.onStructuralHide();
        assertTrue(platform.structuralPosts.isEmpty());

        platform.postStructuralResult = true;
        controller.onStructuralHide();
        assertEquals(1, platform.structuralPosts.size());
        platform.structuralPosts.remove(0).run();
        assertEquals(Arrays.asList("show"), platform.requests);
    }

    @Test
    public void restorePanelVisibilityFollowsEffectiveKeyboardVisibility() {
        store.setSoftKeyboardVisibleIntent(false);
        controller = new ImeStateController(platform, store);

        assertFalse(controller.resolvePanelVisibleForRestore(true, false));
        assertTrue(controller.resolvePanelVisibleForRestore(true, true));
        assertFalse(controller.resolvePanelVisibleForRestore(false, true));
    }

    @Test
    public void collapsePanelForHiddenKeyboardClearsVisibilityAndFocusOnly() {
        store.saveInput(sessionA.mHandle, "draft");
        store.setVisible(sessionA.mHandle, true);
        store.setFocusOnInput(sessionA, true);
        store.setSoftKeyboardIntent(sessionA, true);
        controller = new ImeStateController(platform, store);

        controller.collapsePanelForHiddenKeyboard(sessionA);

        assertTrue(store.hasVisible(sessionA.mHandle));
        assertFalse(store.isVisible(sessionA.mHandle));
        assertFalse(store.isFocusOnInput(sessionA));
        assertEquals("draft", store.getInputText(sessionA.mHandle));
        assertTrue(store.isSoftKeyboardIntent(sessionA));
    }

    @Test
    public void nonSwitchPanelStateIsCollapsedWhenKeyboardIsDesiredHidden() {
        store.setSoftKeyboardVisibleIntent(false);
        controller = new ImeStateController(platform, store);

        assertFalse(controller.resolvePanelVisibleForState(sessionA, true));
        assertFalse(controller.resolvePanelVisibleForState(sessionA, false));

        controller.setDesiredVisibleForRestore(true);
        assertTrue(controller.resolvePanelVisibleForState(sessionA, true));
        assertFalse(controller.resolvePanelVisibleForState(sessionA, false));
    }

    @Test
    public void activeSwitchPanelStateDelegatesToSwitchPolicy() {
        store.setSoftKeyboardVisibleIntent(false);
        store.setSoftKeyboardIntent(sessionB, true);
        platform.followTabSwitch = true;
        controller = new ImeStateController(platform, store);

        controller.beginSwitch(sessionB);
        assertTrue(controller.resolvePanelVisibleForState(sessionB, true));
        controller.cancelSwitch();
        // Outside the transaction the stale global desired state is still hidden.
        assertFalse(controller.resolvePanelVisibleForState(sessionB, true));
    }

    @Test
    public void restoreDesiredHelpersUpdateLogicalState() {
        store.setSoftKeyboardVisibleIntent(false);
        controller = new ImeStateController(platform, store);
        assertFalse(controller.isDesiredVisible());

        controller.setDesiredVisibleForRestore(true);
        assertTrue(controller.isDesiredVisible());

        store.setSoftKeyboardVisibleIntent(false);
        controller.syncDesiredFromStoredIntent();
        assertFalse(controller.isDesiredVisible());
    }

    // ── Keyboard state defaults and complete disable when option is OFF ─────

    @Test
    public void keyboardIntentDefaultsToHiddenForUnchangedSessions() {
        SessionUiStateStore fresh = new SessionUiStateStore();
        assertFalse(fresh.isSoftKeyboardVisibleIntent());
        assertFalse(fresh.isSoftKeyboardIntent(sessionA));
        assertFalse(fresh.isSoftKeyboardIntent(null));

        fresh.clearAll();
        assertFalse(fresh.isSoftKeyboardVisibleIntent());
    }

    @Test
    public void disabledKeyboardTrackingRecordsNothingAndReadsHiddenDefault() {
        store.setSoftKeyboardVisibleIntent(false);
        store.setKeyboardIntentTrackingEnabled(true);
        store.setSoftKeyboardVisibleIntent(true);
        store.setSoftKeyboardIntent(sessionA, true);
        assertTrue(store.isSoftKeyboardVisibleIntent());
        assertTrue(store.isSoftKeyboardIntent(sessionA));

        store.setKeyboardIntentTrackingEnabled(false);
        // Disabling clears prior memory and blocks every later write.
        assertFalse(store.isSoftKeyboardVisibleIntent());
        assertFalse(store.isSoftKeyboardIntent(sessionA));
        store.setSoftKeyboardVisibleIntent(true);
        store.setSoftKeyboardIntent(sessionA, true);
        assertFalse(store.isSoftKeyboardVisibleIntent());
        assertFalse(store.isSoftKeyboardIntent(sessionA));

        // Re-enabling starts from the hidden default, not stale pre-disable state.
        store.setKeyboardIntentTrackingEnabled(true);
        assertFalse(store.isSoftKeyboardVisibleIntent());
        assertFalse(store.isSoftKeyboardIntent(sessionA));

        // The controller sees the same hidden default while tracking is off.
        SessionUiStateStore offStore = new SessionUiStateStore();
        offStore.setKeyboardIntentTrackingEnabled(false);
        platform.imeVisible = false;
        controller = new ImeStateController(platform, offStore);
        assertFalse(controller.isDesiredVisible());
    }

    @Test
    public void disabledKeyboardTrackingIsNotSerialized() {
        store.setKeyboardIntentTrackingEnabled(true);
        store.setSoftKeyboardVisibleIntent(true);
        store.setSoftKeyboardIntent(sessionA, true);
        store.setKeyboardIntentTrackingEnabled(false);

        SessionUiStateStore enabledStore = new SessionUiStateStore();
        enabledStore.setSoftKeyboardVisibleIntent(true);
        enabledStore.setSoftKeyboardIntent(sessionA, true);
        Bundle enabledBundle = new Bundle();
        enabledStore.saveToBundle(enabledBundle);
        assertTrue(enabledBundle.containsKey(SessionUiStateStore.ARG_KB_INTENT_PER_SESSION));
        assertTrue(enabledBundle.containsKey(SessionUiStateStore.ARG_SOFT_KEYBOARD_VISIBLE));
        enabledStore.setKeyboardIntentTrackingEnabled(false);

        Bundle saved = new Bundle();
        enabledStore.saveToBundle(saved);
        assertFalse(saved.containsKey(SessionUiStateStore.ARG_KB_INTENT_PER_SESSION));
        assertFalse(saved.containsKey(SessionUiStateStore.ARG_SOFT_KEYBOARD_VISIBLE));

        // ...and a Bundle written while tracking was enabled is ignored when disabling.
        SessionUiStateStore restored = new SessionUiStateStore();
        restored.setKeyboardIntentTrackingEnabled(false);
        restored.restoreFromBundle(enabledBundle);
        assertFalse(restored.isSoftKeyboardVisibleIntent());
        assertFalse(restored.isSoftKeyboardIntent(sessionA));

        restored.setKeyboardIntentTrackingEnabled(true);
        restored.restoreFromBundle(saved);
        assertFalse(restored.isSoftKeyboardVisibleIntent());
        assertFalse(restored.isSoftKeyboardIntent(sessionA));
    }

    @Test
    public void explicitRestoreShowWorksWithKeyboardTrackingDisabled() {
        store.setKeyboardIntentTrackingEnabled(false);
        platform.imeVisible = false;
        controller = new ImeStateController(platform, store);
        assertFalse(controller.isDesiredVisible());

        controller.applyRestore(targetView, true);
        assertTrue(controller.isDesiredVisible());
        assertEquals(Arrays.asList("show"), platform.requests);
        // The explicit show is a restore cause, not a recorded keyboard memory transition.
        assertFalse(store.isSoftKeyboardVisibleIntent());
        assertEquals(ImeStateController.Cause.RESTORE,
                controller.onPhysicalVisibilityChanged(true, true));
    }

    @Test
    public void hiddenDefaultAppliesToNewSessionWithNoRecordedMemory() {
        platform.followTabSwitch = true;
        platform.imeVisible = true;
        controller = new ImeStateController(platform, store);

        long token = controller.beginSwitch(sessionC);
        assertTrue(controller.onSwitchTargetReady(token, targetView));
        assertFalse(controller.isDesiredVisible());
        assertEquals(Arrays.asList("hide"), platform.requests);
    }
}
