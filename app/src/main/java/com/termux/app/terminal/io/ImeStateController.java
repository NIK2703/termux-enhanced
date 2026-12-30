package com.termux.app.terminal.io;

import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.app.TermuxActivity;
import com.termux.shared.view.KeyboardUtils;
import com.termux.terminal.TerminalSession;

/**
 * Single owner of the logical soft-keyboard state and of tab-switch keyboard policy.
 *
 * <p>The controller separates two concerns:
 * <ul>
 * <li><b>Infrastructure</b> — keeping the physical IME aligned with {@link #mDesiredVisible}
 * across structural pager operations (detach/recycle, create/close rebuild). This is active in
 * both switch modes.</li>
 * <li><b>Feature policy</b> — {@link SwitchMode#FOLLOW_TARGET} reads the target session's
 * remembered keyboard intent, while {@link SwitchMode#PRESERVE_CURRENT} (toggle OFF) never reads
 * or writes the target's keyboard memory and keeps the logical state from before the switch.
 * A target whose input panel is open and focused is the exception: its focused panel always asks
 * for the keyboard, matching the pre-toggle tab-switch behavior.</li>
 * </ul>
 *
 * <p>Structural IME hides caused by a detached page are classified as
 * {@link Cause#STRUCTURAL_DETACH}: they do not change {@link #mDesiredVisible}, do not write
 * per-session keyboard intent, and do not collapse the input panel.</p>
 */
public final class ImeStateController {

    public enum Cause {
        USER_ACTION,
        STRUCTURAL_DETACH,
        SWITCH_POLICY,
        RESTORE,
        BACKGROUND,
        OVERVIEW,
        /** A hide reported while a SHOW request was still outstanding; not a user hide. */
        STALE_HIDE
    }

    public enum SwitchMode {
        FOLLOW_TARGET,
        PRESERVE_CURRENT
    }

    /** Window/platform operations the controller needs; production is {@link ActivityPlatform}. */
    interface Platform {
        boolean isFollowTabSwitchEnabled();
        boolean computeImeVisibility();
        boolean isImeSyncAllowed();
        boolean isFocusedInputDetached();
        boolean isOverviewShowing();
        boolean isOverviewRestoringFocus();
        boolean isRestoringKeyboard();
        boolean isPendingKeyboardRestore();
        boolean canShowForUser();
        void prepareAdjustResize();
        void showKeyboard(@NonNull View target);
        void hideKeyboard(@NonNull View target);
        @Nullable View resolveSyncTarget(@Nullable View explicitTarget);
        @Nullable View resolveIssueTarget(@Nullable View explicitTarget);
        @Nullable View getCurrentFocus();
        @Nullable View getActiveTerminalView();
        boolean postStructuralSync(@NonNull Runnable action);
    }

    private static final class ActivityPlatform implements Platform {
        private final TermuxActivity mActivity;

        ActivityPlatform(@NonNull TermuxActivity activity) {
            mActivity = activity;
        }

        @Override
        public boolean isFollowTabSwitchEnabled() {
            return mActivity.getPreferences() != null
                    && mActivity.getPreferences().isKeyboardStateFollowTabSwitch();
        }

        @Override
        public boolean computeImeVisibility() {
            return mActivity.computeImeVisibility();
        }

        @Override
        public boolean isImeSyncAllowed() {
            return mActivity.isImeSyncAllowed();
        }

        @Override
        public boolean isFocusedInputDetached() {
            return mActivity.isFocusedInputDetached();
        }

        @Override
        public boolean isOverviewShowing() {
            return mActivity.isSessionOverviewShowing();
        }

        @Override
        public boolean isOverviewRestoringFocus() {
            return mActivity.isSessionOverviewRestoringFocus();
        }

        @Override
        public boolean isRestoringKeyboard() {
            return mActivity.isRestoringKeyboard();
        }

        @Override
        public boolean isPendingKeyboardRestore() {
            return mActivity.isPendingKeyboardRestore();
        }

        @Override
        public boolean canShowForUser() {
            return !KeyboardUtils.areDisableSoftKeyboardFlagsSet(mActivity)
                    && !KeyboardUtils.shouldSoftKeyboardBeDisabled(mActivity,
                            mActivity.getPreferences().isSoftKeyboardEnabled(),
                            mActivity.getPreferences().isSoftKeyboardEnabledOnlyIfNoHardware());
        }

        @Override
        public void prepareAdjustResize() {
            KeyboardUtils.setSoftInputModeAdjustResize(mActivity);
        }

        @Override
        public void showKeyboard(@NonNull View target) {
            KeyboardUtils.showSoftKeyboard(mActivity, target);
        }

        @Override
        public void hideKeyboard(@NonNull View target) {
            KeyboardUtils.hideSoftKeyboard(mActivity, target);
        }

        @Nullable
        @Override
        public View resolveSyncTarget(@Nullable View explicitTarget) {
            if (explicitTarget != null && explicitTarget.isAttachedToWindow()) {
                return explicitTarget;
            }
            return mActivity.getImeSyncTarget();
        }

        @Nullable
        @Override
        public View resolveIssueTarget(@Nullable View explicitTarget) {
            View resolved = resolveSyncTarget(explicitTarget);
            if (resolved == null && mActivity.getWindow() != null) {
                resolved = mActivity.getWindow().getDecorView();
            }
            return resolved;
        }

        @Nullable
        @Override
        public View getCurrentFocus() {
            return mActivity.getCurrentFocus();
        }

        @Nullable
        @Override
        public View getActiveTerminalView() {
            return mActivity.getActiveTerminalView();
        }

        @Override
        public boolean postStructuralSync(@NonNull Runnable action) {
            final View decor = mActivity.getWindow() != null
                    ? mActivity.getWindow().getDecorView() : null;
            if (decor == null) {
                return false;
            }
            decor.post(action);
            return true;
        }
    }

    private final Platform mPlatform;
    private final SessionUiStateStore mStateStore;

    /** Logical desired IME visibility. Only user actions, restore and ON switch policy change it. */
    private boolean mDesiredVisible;
    /** Last physical visibility reported by the window insets. */
    private boolean mPhysicalVisible;

    private long mNextSwitchToken;
    private long mSwitchToken;
    private boolean mSwitchActive;
    private SwitchMode mMode = SwitchMode.PRESERVE_CURRENT;
    private boolean mDesiredAtBegin;
    /** The transaction was started while the overview was open or closing. */
    private boolean mOverviewSelection;
    @Nullable
    private TerminalSession mTargetSession;
    private boolean mUserOverride;

    /** View that owned focus/IME when the current structural transaction started. */
    @Nullable
    private View mPreviousFocusView;
    @Nullable
    private View mPreviousActiveView;

    /** Set when the pager detaches the view that owned the IME/focus target. */
    private boolean mExpectedStructuralDrop;

    /** Expected completion of a controller-issued show/hide; not automatically a user action. */
    private boolean mPolicyActionPending;
    private boolean mPolicyActionVisibility;
    private Cause mPolicyActionCause = Cause.SWITCH_POLICY;

    /**
     * An explicit user show is pending until the IME confirms visible. Set before the deferred
     * SHOW runnable runs so an older hide transition cannot arrive in between and be classified
     * as a user hide that collapses the just-opened panel.
     */
    private boolean mUserShowPending;
    /** Generation token so an abandoned deferred show cannot clear a newer explicit show. */
    private long mUserShowGuardSeq = 0;

    private boolean mStructuralSyncPosted;

    /** Active page view bound while the pager was moving; consumed at IDLE. */
    @Nullable
    private View mPendingBoundView;

    public ImeStateController(@NonNull TermuxActivity activity,
                              @NonNull SessionUiStateStore stateStore) {
        this(new ActivityPlatform(activity), stateStore);
    }

    ImeStateController(@NonNull Platform platform, @NonNull SessionUiStateStore stateStore) {
        mPlatform = platform;
        mStateStore = stateStore;
        mDesiredVisible = stateStore.isSoftKeyboardVisibleIntent();
    }

    public boolean isDesiredVisible() {
        return mDesiredVisible;
    }

    public boolean isPhysicalVisible() {
        return mPhysicalVisible;
    }

    /** Explicit restore/startup seed that must not count as a switch-policy decision. */
    public void setDesiredVisibleForRestore(boolean desired) {
        mDesiredVisible = desired;
        mPolicyActionPending = false;
        clearUserShowPending();
    }

    /** Idempotent query used by the activity when writing startup/capture state. */
    public void syncDesiredFromStoredIntent() {
        mDesiredVisible = mStateStore.isSoftKeyboardVisibleIntent();
    }

    /**
     * POLICY: return the mode for the next switch. This is the only place the user preference
     * is read for keyboard-follow behaviour.
     */
    public SwitchMode resolveSwitchMode() {
        return mPlatform.isFollowTabSwitchEnabled()
                ? SwitchMode.FOLLOW_TARGET
                : SwitchMode.PRESERVE_CURRENT;
    }

    /**
     * Start a switch transaction before the active session/index changes. The transaction snapshots
     * the mode and starts a fresh generation; callbacks from older generations become no-ops.
     */
    public long beginSwitch(@Nullable TerminalSession target) {
        mSwitchToken = ++mNextSwitchToken;
        mSwitchActive = true;
        mMode = resolveSwitchMode();
        mOverviewSelection = mPlatform.isOverviewShowing()
                || mPlatform.isOverviewRestoringFocus();
        // The overview already hid the IME. Selecting a terminal from it leaves the keyboard
        // hidden instead of restoring the pre-overview state or the target's memory.
        mDesiredAtBegin = mOverviewSelection ? false : mDesiredVisible;
        mTargetSession = target;
        mUserOverride = false;
        clearUserShowPending();
        mExpectedStructuralDrop = false;
        mPreviousFocusView = mPlatform.getCurrentFocus();
        mPreviousActiveView = mPlatform.getActiveTerminalView();
        mPendingBoundView = null;
        return mSwitchToken;
    }

    /**
     * Continue the active transaction when it already targets this session (structural sync
     * followed by the landing it belongs to), otherwise start a new generation.
     */
    public long beginOrContinueSwitch(@Nullable TerminalSession target) {
        if (mSwitchActive && (mTargetSession == target || mTargetSession == null)) {
            if (mTargetSession == null && target != null) {
                mTargetSession = target;
            }
            return mSwitchToken;
        }
        return beginSwitch(target);
    }

    public long getSwitchToken() {
        return mSwitchToken;
    }

    public boolean isSwitchActive() {
        return mSwitchActive;
    }

    public boolean isSwitchTarget(@Nullable TerminalSession session) {
        return mSwitchActive && session != null && session == mTargetSession;
    }

    /**
     * Bind the freshly created session to an in-flight create transaction once the service has
     * constructed it. Returns false when the transaction was superseded.
     */
    public boolean updateSwitchTarget(long token, @Nullable TerminalSession target) {
        if (!mSwitchActive || token != mSwitchToken) {
            return false;
        }
        mTargetSession = target;
        return true;
    }

    public void cancelSwitch() {
        mSwitchActive = false;
        mOverviewSelection = false;
        mExpectedStructuralDrop = false;
        mPendingBoundView = null;
    }

    /** Pending bound active view, kept with the transaction instead of a global pager flag. */
    public void setPendingBoundActiveView(@Nullable View view) {
        mPendingBoundView = view;
    }

    @Nullable
    public View consumePendingBoundActiveView() {
        final View view = mPendingBoundView;
        mPendingBoundView = null;
        return view;
    }

    public void clearPendingBoundActiveView() {
        mPendingBoundView = null;
    }

    /** Focus listener notification; it never decides IME visibility itself. */
    public void onViewFocusChanged(@Nullable View view, boolean hasFocus) {
        if (hasFocus) {
            mPreviousFocusView = view;
        } else if (mPreviousFocusView == view) {
            mPreviousFocusView = null;
        }
    }

    /** Called by the pager when a child page is detached/recycled. */
    public void onPagerChildDetached(@Nullable View child) {
        if (!mSwitchActive || child == null) {
            return;
        }
        final View focused = mPlatform.getCurrentFocus();
        final View focusAtBegin = mPreviousFocusView;
        boolean served = false;
        if (focusAtBegin != null) {
            served = child == focusAtBegin || containsView(child, focusAtBegin);
        } else if (mPreviousActiveView != null) {
            served = child == mPreviousActiveView;
        }
        if (!served && focused != null) {
            served = child == focused || containsView(child, focused);
        }
        if (served) {
            mExpectedStructuralDrop = true;
        }
    }

    /** Called by the pager when the view that owns focus/IME is detached/recycled. */
    public void onStructuralInputTargetDetached() {
        if (mSwitchActive) {
            mExpectedStructuralDrop = true;
        }
    }

    private static boolean containsView(@NonNull View parent, @Nullable View other) {
        if (other == null) {
            return false;
        }
        if (parent == other) {
            return true;
        }
        if (parent instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) parent;
            for (int i = 0; i < group.getChildCount(); i++) {
                if (containsView(group.getChildAt(i), other)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Explicit user show request (tap, panel open, keyboard toggle, etc.). */
    public void showFromUser(@Nullable View target) {
        if (!mPlatform.canShowForUser()) {
            return;
        }
        markUserOverride(true);
        requestVisibility(true, target, Cause.USER_ACTION);
    }

    /**
     * Explicit user show that must wait for a freshly shown panel to be laid out. The logical
     * intent is updated immediately so a switch transaction sees the user override.
     */
    public void showFromUserDeferred(@Nullable View target) {
        showFromUserDeferred(target, false);
    }

    /**
     * Explicit user show after returning from an external activity (for example the document
     * picker), where the visibility probe can still report the pre-background visible state while
     * the real IME is gone. The next hide event then belongs to that old state and must not close
     * the just-opened input panel.
     *
     * <p>Only use this when a stale probe is actually possible: for an ordinary foreground show
     * the guard would outlive the request and turn the user's next Back press into a false
     * {@link Cause#STALE_HIDE} that immediately restores the keyboard.</p>
     */
    public void showFromUserDeferredToleratingStaleVisibleProbe(@Nullable View target) {
        showFromUserDeferred(target, true);
    }

    private void showFromUserDeferred(@Nullable View target,
                                      boolean tolerateStaleVisibleProbe) {
        if (!mPlatform.canShowForUser() || target == null) {
            return;
        }
        markUserOverride(true);
        // Guard the whole show request while a stale transition may still arrive. When the
        // probe is trustworthy, a request that finds the IME already visible has no transition
        // to wait for and clears the guard right after it runs.
        mUserShowPending = true;
        final long guardSeq = ++mUserShowGuardSeq;
        target.post(() -> {
            if (mUserShowGuardSeq != guardSeq) {
                return;
            }
            if (mDesiredVisible && mPlatform.canShowForUser()
                    && target.isAttachedToWindow()) {
                if (!target.hasFocus()) {
                    target.requestFocus();
                }
                // Keep issuing the request when the probe says visible: in the stale-probe
                // case (notably API 21-22 on picker return) skipping it leaves the keyboard
                // hidden. In the ordinary case the request below is a no-op transition and
                // the unneeded guard is cleared immediately.
                final boolean transitionRequested =
                        issueRequest(true, target, Cause.USER_ACTION);
                if (!tolerateStaleVisibleProbe && !transitionRequested) {
                    // Nothing is outstanding, so a later hide is a real user action (Back),
                    // not the stale pre-show transition.
                    if (mUserShowGuardSeq == guardSeq) {
                        mUserShowPending = false;
                    }
                }
            } else {
                mUserShowPending = false;
            }
        });
    }

    /**
     * True when the latest explicit user action asked for the keyboard/panel to be visible.
     * Used by restore paths so an explicit show (for example inserting an attachment path into
     * the input panel while returning from the system picker) is not undone by a restore
     * snapshot captured before that action.
     */
    public boolean hasUserVisibleOverride() {
        return mUserOverride && mDesiredVisible;
    }

    /** True when an explicit user action (show or hide) overrides restore state. */
    public boolean hasUserOverride() {
        return mUserOverride;
    }

    /** Explicit user hide request (send action, Back/panel close, etc.). */
    public void hideFromUser(@Nullable View target) {
        markUserOverride(false);
        requestVisibility(false, target, Cause.USER_ACTION);
    }

    /** Explicit user show/hide toggle (KEYBOARD button / shortcut). */
    public void toggleFromUser(@Nullable View target) {
        final boolean visible = mPlatform.computeImeVisibility();
        if (visible) {
            hideFromUser(target);
        } else {
            showFromUser(target);
        }
    }

    private void clearUserShowPending() {
        mUserShowPending = false;
        mUserShowGuardSeq++;
    }

    private void markUserOverride(boolean desiredVisible) {
        mDesiredVisible = desiredVisible;
        mUserOverride = true;
        mExpectedStructuralDrop = false;
        mPolicyActionPending = false;
        clearUserShowPending();
    }

    /** Set the logical restore/startup intent and issue one request only when it differs. */
    private void alignToDesired(@Nullable View target, boolean desired, Cause cause) {
        mDesiredVisible = desired;
        mExpectedStructuralDrop = false;
        mPolicyActionPending = false;
        clearUserShowPending();
        if (mPlatform.computeImeVisibility() != desired) {
            issueRequest(desired, target, cause);
        }
    }

    /** Apply an explicit restore/startup intent and align the physical IME once. */
    public void applyRestore(@Nullable View target, boolean desired) {
        alignToDesired(target, desired, Cause.RESTORE);
    }

    /** Hide the IME on behalf of the overview without changing the logical user intent. */
    public void hideForOverview(@Nullable View target) {
        clearUserShowPending();
        if (!mPlatform.computeImeVisibility()) {
            return;
        }
        issueRequest(false, target, Cause.OVERVIEW);
    }

    /** Restore focus/IME after the overview closes; {@code showKeyboard} is the pre-overview state. */
    public void restoreAfterOverview(@Nullable View target, boolean showKeyboard) {
        alignToDesired(target, showKeyboard, Cause.OVERVIEW);
    }

    /** Show requested by the resume/startup restore path (not a switch-policy decision). */
    public void showFromRestore(@Nullable View target, boolean desired) {
        alignToDesired(target, true, Cause.RESTORE);
    }

    /** Hide requested by the resume/startup restore path. */
    public void hideFromRestore(@Nullable View target, boolean desired) {
        alignToDesired(target, false, Cause.RESTORE);
    }

    /** Hide caused by the user disabling the soft keyboard (startup/toggle). */
    public void hideForDisabledKeyboard(@Nullable View target) {
        alignToDesired(target, false, Cause.RESTORE);
    }

    private void requestVisibility(boolean desired, @Nullable View target, Cause cause) {
        if (mPlatform.computeImeVisibility() == desired) {
            return;
        }
        issueRequest(desired, target, cause);
    }

    /** @return true when the request actually asks the platform to change IME visibility. */
    private boolean issueRequest(boolean visible, @Nullable View target, Cause cause) {
        if (!visible) {
            clearUserShowPending();
        }
        final View resolved = mPlatform.resolveIssueTarget(target);
        if (resolved == null) {
            return false;
        }
        final boolean currentlyVisible = mPlatform.computeImeVisibility();
        if (visible) {
            if (!mPlatform.canShowForUser()) {
                return false;
            }
            mPlatform.prepareAdjustResize();
            mPlatform.showKeyboard(resolved);
        } else {
            mPlatform.hideKeyboard(resolved);
        }
        if (currentlyVisible != visible) {
            mPolicyActionPending = true;
            mPolicyActionVisibility = visible;
            mPolicyActionCause = cause;
            return true;
        }
        return false;
    }

    /** Called after the activity confirms a real, foreground user IME change. */
    public void onHonestUserVisibilityChange(boolean visible) {
        mDesiredVisible = visible;
        if (mSwitchActive) {
            mUserOverride = true;
        }
        mExpectedStructuralDrop = false;
        clearUserShowPending();
    }

    /**
     * Classify a physical IME visibility change. Returns {@code null} when visibility did not
     * actually change (the caller still receives updated physical state).
     */
    @Nullable
    public Cause onPhysicalVisibilityChanged(boolean visible, boolean changed) {
        mPhysicalVisible = visible;
        if (mUserShowPending) {
            if (visible && changed) {
                // A real hidden-to-visible transition confirms the explicit show. A visible=true
                // with changed=false does not: on API 21-22 the probe can still report the stale
                // pre-picker visible state before the real hide transition arrives.
                clearUserShowPending();
            } else if (!visible && changed) {
                // A hide arriving before the explicit show landed is the old, transitional
                // state, not the user closing the panel that was just opened.
                clearUserShowPending();
                if (mPolicyActionPending && mPolicyActionVisibility) {
                    mPolicyActionPending = false;
                }
                return Cause.STALE_HIDE;
            }
        }
        if (mPolicyActionPending) {
            if (mPolicyActionVisibility == visible) {
                final Cause cause = mPolicyActionCause;
                mPolicyActionPending = false;
                return changed ? cause : null;
            }
            if (changed) {
                if (mPolicyActionVisibility && !visible) {
                    // We requested SHOW and are still waiting for it; a hide reporting the
                    // state before the request landed must not collapse the panel as a user hide.
                    mPolicyActionPending = false;
                    clearUserShowPending();
                    return Cause.STALE_HIDE;
                }
                // A different value than requested means the pending action was superseded.
                mPolicyActionPending = false;
            } else {
                return null;
            }
        }
        if (!changed) {
            return null;
        }
        if (visible) {
            // The IME is back up; any pending structural-drop marker is no longer relevant.
            mExpectedStructuralDrop = false;
        } else {
            if (mExpectedStructuralDrop) {
                mExpectedStructuralDrop = false;
                return Cause.STRUCTURAL_DETACH;
            }
            if (mSwitchActive && mPlatform.isFocusedInputDetached()) {
                return Cause.STRUCTURAL_DETACH;
            }
        }
        if (mPlatform.isOverviewShowing() || mPlatform.isOverviewRestoringFocus()) {
            return Cause.OVERVIEW;
        }
        if (mPlatform.isRestoringKeyboard() || mPlatform.isPendingKeyboardRestore()) {
            return Cause.RESTORE;
        }
        if (!mPlatform.isImeSyncAllowed()) {
            return Cause.BACKGROUND;
        }
        return Cause.USER_ACTION;
    }

    /**
     * The target page is attached, laid out and focused. Apply the switch policy once and
     * reconcile the physical IME with the resulting logical state.
     */
    public boolean onSwitchTargetReady(long token, @Nullable View target) {
        if (!mSwitchActive || token != mSwitchToken) {
            return false;
        }
        if (!mUserOverride) {
            if (mOverviewSelection) {
                // Landing from the overview closes the input panel and keyboard for the target.
                // Consume its remembered keyboard/panel state too; otherwise the next ordinary
                // switch back to this tab restores the pre-overview keyboard or focused panel.
                clearOverviewSelectionInputState();
                mDesiredVisible = mDesiredAtBegin;
            } else if (mMode == SwitchMode.FOLLOW_TARGET && mTargetSession != null) {
                // Restore the target's remembered keyboard state. If that state is hidden, an
                // open input panel on the target is collapsed instead of pulling the keyboard up
                // focused in the panel (see resolvePanelVisibleForSwitch).
                mDesiredVisible = mStateStore.isSoftKeyboardIntent(mTargetSession);
            } else if (mMode == SwitchMode.PRESERVE_CURRENT
                    && mDesiredAtBegin && hasFocusedInputPanel(mTargetSession)) {
                // OFF never restores per-session keyboard memory, but when the keyboard was
                // already visible a target whose input panel is open and focused keeps it up.
                mDesiredVisible = true;
            } else {
                // PRESERVE_CURRENT (OFF) never applies target keyboard memory.
                mDesiredVisible = mDesiredAtBegin;
            }
        }
        mSwitchActive = false;
        // Keep an unconsumed structural-drop marker: the platform's IME HIDE for a page we
        // detached can arrive after the target became ready. It is consumed by the next hide and
        // cleared by any user/restore show or a new transaction.
        return syncAfterSwitch(target);
    }

    /** Whether the session is visibly showing an input panel that owns focus. */
    private boolean hasFocusedInputPanel(@Nullable TerminalSession session) {
        return session != null
                && mStateStore.isVisible(session.mHandle)
                && mStateStore.isFocusOnInput(session);
    }

    /**
     * Effective input-panel visibility when a landing applies the target session's state.
     *
     * <p>With keyboard-state restoration ON ({@link SwitchMode#FOLLOW_TARGET}), switching to a
     * tab whose remembered keyboard state is hidden collapses its open panel instead of leaving
     * it on screen. With restoration OFF ({@link SwitchMode#PRESERVE_CURRENT}), switching away
     * from a hidden keyboard also collapses the target's open panel; only a visible keyboard
     * keeps it on screen. Overview selection never restores the panel either.</p>
     */
    public boolean resolvePanelVisibleForSwitch(@Nullable TerminalSession session,
                                                boolean panelVisible) {
        if (!panelVisible || session == null) {
            return panelVisible;
        }
        if (mSwitchActive && mOverviewSelection) {
            return false;
        }
        if (!mSwitchActive) {
            return panelVisible;
        }
        if (currentSwitchMode() == SwitchMode.FOLLOW_TARGET) {
            return mStateStore.isSoftKeyboardIntent(session);
        }
        // OFF has no per-tab keyboard memory to consult: the keyboard state carried across the
        // switch decides. A hidden keyboard collapses the target's open panel.
        return mDesiredAtBegin;
    }

    /**
     * Whether a landing/restore on this session should move focus to its input panel.
     *
     * <p>With keyboard-state restoration ON ({@link SwitchMode#FOLLOW_TARGET}), an open panel
     * takes focus exactly when the session's remembered keyboard state is visible, so the
     * keyboard always comes back focused in the panel. When the remembered keyboard state is
     * hidden the panel is collapsed and the terminal takes focus instead. OFF keeps the focused
     * open panel exception only while the keyboard carried across the switch is visible; a
     * hidden keyboard collapses the panel and focuses the terminal without reading target
     * keyboard memory.</p>
     */
    public boolean shouldFocusInputPanelOnSwitch(@Nullable TerminalSession session,
                                                 boolean panelVisible,
                                                 boolean focusOnInput) {
        if (!panelVisible || (mSwitchActive && mOverviewSelection)) {
            return false;
        }
        if (currentSwitchMode() == SwitchMode.FOLLOW_TARGET) {
            return session != null && mStateStore.isSoftKeyboardIntent(session);
        }
        if (mSwitchActive && !mDesiredAtBegin) {
            return false;
        }
        return focusOnInput;
    }

    /**
     * Effective panel visibility when the state is applied outside an ordinary switch
     * (startup, activity recreation, deferred resume landing). Inside a switch the transaction's
     * policy decides; otherwise the panel can stay visible only while the logical keyboard state
     * is visible, so a hidden keyboard never leaves the panel on screen alone.
     */
    public boolean resolvePanelVisibleForState(@Nullable TerminalSession session,
                                               boolean panelVisible) {
        if (!panelVisible) {
            return false;
        }
        if (mSwitchActive) {
            return resolvePanelVisibleForSwitch(session, panelVisible);
        }
        return mDesiredVisible;
    }

    /**
     * Whether the input panel may stay visible on an overview/resume restore whose effective
     * keyboard visibility is {@code keyboardVisible}. The panel and the soft keyboard are
     * coupled: a hidden keyboard collapses the panel instead of leaving it on screen alone.
     */
    public boolean resolvePanelVisibleForRestore(boolean panelVisible, boolean keyboardVisible) {
        return panelVisible && keyboardVisible;
    }

    /**
     * Collapse the input panel at the state level for a transition that leaves the keyboard
     * hidden. The caller hides the panel view; clearing the store here keeps the remembered
     * visibility/focus from resurrecting a panel on the next landing or restore.
     */
    public void collapsePanelForHiddenKeyboard(@Nullable TerminalSession session) {
        if (session == null) {
            return;
        }
        mStateStore.setVisible(session.mHandle, false);
        mStateStore.setFocusOnInput(session, false);
    }

    /** Use the transaction's snapshotted mode while a switch is running. */
    private SwitchMode currentSwitchMode() {
        return mSwitchActive ? mMode : resolveSwitchMode();
    }

    /** Make the overview's panel/keyboard hide stick for future ordinary tab switches. */
    private void clearOverviewSelectionInputState() {
        mStateStore.setSoftKeyboardVisibleIntent(false);
        if (mTargetSession != null) {
            mStateStore.setVisible(mTargetSession.mHandle, false);
            mStateStore.setFocusOnInput(mTargetSession, false);
            mStateStore.setSoftKeyboardIntent(mTargetSession, false);
        }
    }

    /** Complete a switch that does not read the target memory (create-append keep-page). */
    public boolean finishSwitchPreservingDesired(long token) {
        if (!mSwitchActive || token != mSwitchToken) {
            return false;
        }
        mSwitchActive = false;
        // Keep an unconsumed structural-drop marker for a late platform hide of the rebuilt page.
        return syncAfterSwitch(null);
    }

    /**
     * A completed switch owns its single reconcile; an older unanswered request must not strand
     * this transaction forever.
     */
    private boolean syncAfterSwitch(@Nullable View target) {
        mPolicyActionPending = false;
        return syncIfNeeded(target, Cause.SWITCH_POLICY);
    }

    /** Cancel only when the transaction still belongs to the given target session. */
    public void cancelSwitchIfTarget(@Nullable TerminalSession target) {
        if (mSwitchActive && mTargetSession == target) {
            cancelSwitch();
        }
    }

    /** Called after a structural hide outside an active transaction. */
    public void onStructuralHide() {
        if (!mDesiredVisible || mSwitchActive || mStructuralSyncPosted) {
            return;
        }
        mStructuralSyncPosted = true;
        final boolean posted = mPlatform.postStructuralSync(() -> {
            mStructuralSyncPosted = false;
            if (!mSwitchActive && mDesiredVisible) {
                // The physical drop just happened; any older request for a show is stale.
                mPolicyActionPending = false;
                syncIfNeeded(null, Cause.STRUCTURAL_DETACH);
            }
        });
        if (!posted) {
            mStructuralSyncPosted = false;
        }
    }

    /**
     * Align the physical IME with {@link #mDesiredVisible}. At most one request is issued per call;
     * the caller gates this with layout/focus readiness so the request lands on an attached,
     * servable target.
     */
    public boolean syncIfNeeded(@Nullable View explicitTarget, @NonNull Cause cause) {
        if (!mPlatform.isImeSyncAllowed()) {
            return false;
        }
        final View target = mPlatform.resolveSyncTarget(explicitTarget);
        if (target == null) {
            return false;
        }
        final boolean visibleNow = mPlatform.computeImeVisibility();
        if (mPolicyActionPending) {
            if (visibleNow == mPolicyActionVisibility) {
                // The earlier request already took effect; no transition event is owed.
                mPolicyActionPending = false;
            } else if (mDesiredVisible == mPolicyActionVisibility) {
                // One request for this same visibility is already outstanding.
                return false;
            } else {
                // A newer decision supersedes the stale request.
                mPolicyActionPending = false;
            }
        }
        if (mDesiredVisible == visibleNow) {
            return false;
        }
        if (mDesiredVisible) {
            if (!mPlatform.canShowForUser()) {
                return false;
            }
            mPlatform.prepareAdjustResize();
            mPolicyActionPending = true;
            mPolicyActionVisibility = true;
            mPolicyActionCause = cause;
            mPlatform.showKeyboard(target);
        } else {
            mPolicyActionPending = true;
            mPolicyActionVisibility = false;
            mPolicyActionCause = cause;
            mPlatform.hideKeyboard(target);
        }
        return true;
    }
}
