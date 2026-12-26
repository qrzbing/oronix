package today.honkai.oronix.input;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Build;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.util.Log;
import android.view.View;
import android.view.inputmethod.CursorAnchorInfo;
import android.view.inputmethod.EditorBoundsInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.Toast;
import today.honkai.oronix.BuildFlags;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.x11.X11ImeBridge;

/**
 * Coordinates zwp_text_input_v3 lifecycle, X11 hardware-keyboard composing, manual soft-IME
 * overrides, and tap-to-reshow heuristics using the orthogonal pure-JVM state machine in
 * {@link ImePolicyLogic} and the API 29-35 {@link ImePlatformAdapter}.
 */
public final class WaylandImeController implements WaylandInputConnection.Host {
    private static final long IME_DISABLE_DEBOUNCE_MS = 150L;
    private static final long IME_MANUAL_GRACE_MS = 500L;
    private static final long IME_LOCKED_MOD_RESTART_DEBOUNCE_MS = 250L;
    /** Lets the client answer a tap (enable / cursor / surrounding) before the tap is judged. */
    private static final long TAP_SETTLE_MS = 100L;
    /** uptimeMillis of the last soft-keyboard hide caused by an editor disable (0 = none pending). */
    private long disableHideAtMs;
    private boolean touchSinceDisableHide;
    /** Logcat tag of the opt-in Debug-build state-machine trace (see WaylandImeHost#isImeDebugLogEnabled). */
    private static final String DEBUG_LOG_TAG = "OronixIme";

    private final WaylandImeHost host;
    private final WaylandInputConnection.SurroundingState surr = new WaylandInputConnection.SurroundingState();
    private final WaylandInputConnection.TextRouter textRouter = new WaylandInputConnection.TextRouter();
    private final HardwareKeyboardObserver hwKbdObserver;
    private final ImeActionMenu actionMenu = new ImeActionMenu();
    private FloatingImeButton kbdBtn;
    private WaylandInputConnection activeIc;

    /* Protocol state (Wayland zwp_text_input_v3) */
    private boolean wlEnabled;
    private boolean wlSuppressAuto;
    private boolean wlDisablePending;
    private int imeHint;
    private int imePurpose;
    private boolean hasImeCursor;
    /* Last tap on guest content (target-view px): the pan anchor for clients that never report a caret. */
    private boolean hasTapAnchor;
    private float tapAnchorX, tapAnchorY;
    private int imeCurX, imeCurY, imeCurW, imeCurH;

    /* Orthogonal 3-level lattice FSM state */
    private ImePolicyLogic.ImeLevel currentAutoLevel = ImePolicyLogic.ImeLevel.DIRECT;
    private ImePolicyLogic.ImeLevel currentEffectiveLevel = ImePolicyLogic.ImeLevel.DIRECT;
    private ImePolicyLogic.UserOverride userOverride = ImePolicyLogic.UserOverride.AUTO;
    private ImePolicyLogic.BindingState currentBinding = ImePolicyLogic.BindingState.UNBOUND;
    private ImePolicyLogic.SoftUiIntent currentSoftUi = ImePolicyLogic.SoftUiIntent.HIDE;
    private boolean imeInsetsVisible;
    private boolean bindingDirty;
    private boolean pendingPlatformSync;
    private boolean pendingPlatformHide;
    private boolean guestFocusPreservedWhileUnfocused;
    private boolean hadWaylandEditorBeforeFocusLoss;
    private boolean provisionalWlBind;
    private int savedImeHint;
    private int savedImePurpose;
    private boolean imeInputActive;
    private long lastPinShowMs;

    /* System Android IME change observer & optional switch toast */
    private BroadcastReceiver imeChangedReceiver;
    private boolean imeChangedRegistered;
    private String lastKnownImeId = "";
    private String cachedImeLabelWithSubtype = "";
    private Toast activeSwitchToast;

    /* Debug-only IME telemetry (zero overhead when BuildFlags.DEBUG == false) */
    private int lastEditorInputType;
    private int lastEditorImeOptions;
    private String[] debugEventRing;
    private int debugEventCount;

    /* Deferred restart (virtual modifier composing interception) & cursor anchor reporting */
    private boolean imeDeferredRestartPending;
    private boolean imeDeferredRestartDelayed;
    private boolean cursorMonitorActive;
    /** A CURSOR_UPDATE_IMMEDIATE request that arrived before the client reported a cursor rect. */
    private boolean cursorImmediatePending;
    private boolean hasLastCursorAnchor;
    private float lastAnchorX, lastAnchorTop, lastAnchorBottom;
    private int lastAnchorLocX, lastAnchorLocY, lastAnchorSelS, lastAnchorSelE;
    private boolean lastAnchorVisible;
    private final float[] cursorTransformBuf = new float[4];
    private final int[] cursorLocBuf = new int[2];
    private final Matrix cursorMatrix = new Matrix();

    private int imeSeq;
    private int imeReshowToken;
    private int kbdDragSlopSq = 1200;
    private long longPressTimeoutMs = 400L;

    private final Runnable imeDisableTask = this::commitImeDisable;
    private final Runnable imeDeferredRestartTask = this::runDeferredRestartInput;
    private final Runnable provisionalValidateTask = this::validateProvisionalBinding;

    public WaylandImeController(WaylandImeHost host) {
        this.host = host;
        this.hwKbdObserver = new HardwareKeyboardObserver(new HardwareKeyboardObserver.Host() {
            @Override public Activity getHostActivity() { return host.getHostActivity(); }
            @Override public boolean isHostAlive() { return WaylandImeController.this.isHostAlive(); }
            @Override public String getHwKbdMode() { return host.getHwKbdMode(); }
            @Override public void onHardwareKeyboardChanged() { syncHardwareKeyboardPolicy(hostConfig()); }
        });
    }

    @Override public Activity getHostActivity() { return host.getHostActivity(); }
    @Override public int getWinId() { return host.getImeWinId(); }
    @Override public boolean isHostAlive() {
        Activity a = host.getHostActivity();
        return a != null && !a.isFinishing() && !a.isDestroyed();
    }
    @Override public boolean isWaylandImeEnabled() {
        return currentBinding == ImePolicyLogic.BindingState.BOUND_WAYLAND && wlEnabled;
    }
    @Override public int getActiveVirtualModMask() { return host.getActiveVirtualModMask(); }

    @Override public void sendSyntheticKey(int evdev, boolean shift) {
        int wid = getWinId();
        if (wid <= 0 || evdev <= 0) return;
        if (!isWaylandImeEnabled() && X11ImeBridge.isBusy() && X11ImeBridge.isX11Window(wid)) {
            Activity a = host.getHostActivity();
            if (a != null) {
                int chordMods = (host.getActiveVirtualModMask() & ModifierRailLogic.MOD_MASK)
                    | (shift ? ModifierRailLogic.MOD_SHIFT : 0);
                if (!KeybindingLogic.isModifierEvdev(evdev)) {
                    host.consumeVirtualModifiersAfterKey();
                }
                X11ImeBridge.runOrdered(() -> a.runOnUiThread(() -> {
                    if (isHostAlive() && getWinId() == wid) {
                        host.sendIsolatedChordNoConsume(evdev, chordMods);
                    }
                }));
                return;
            }
        }
        host.sendSyntheticKey(evdev, shift);
    }

    @Override public void sendPlainKey(int evdev, boolean shift) {
        int wid = getWinId();
        if (wid <= 0 || evdev <= 0) return;
        if (!isWaylandImeEnabled() && X11ImeBridge.isBusy() && X11ImeBridge.isX11Window(wid)) {
            Activity a = host.getHostActivity();
            if (a != null) {
                X11ImeBridge.runOrdered(() -> a.runOnUiThread(() -> {
                    if (isHostAlive() && getWinId() == wid) {
                        host.sendPlainKey(evdev, shift);
                    }
                }));
                return;
            }
        }
        host.sendPlainKey(evdev, shift);
    }

    @Override public void sendPlainKeyDirect(int evdev, boolean shift) {
        host.sendPlainKey(evdev, shift);
    }

    @Override public void sendPlainKeys(int evdev, int count) {
        int wid = getWinId();
        int n = Math.min(count, 64);
        if (wid <= 0 || evdev <= 0 || n <= 0) return;
        if (!isWaylandImeEnabled() && X11ImeBridge.isBusy() && X11ImeBridge.isX11Window(wid)) {
            Activity a = host.getHostActivity();
            if (a != null) {
                X11ImeBridge.runOrdered(() -> a.runOnUiThread(() -> {
                    if (isHostAlive() && getWinId() == wid) {
                        for (int i = 0; i < n; i++) host.sendPlainKey(evdev, false);
                    }
                }));
                return;
            }
        }
        for (int i = 0; i < n; i++) host.sendPlainKey(evdev, false);
    }

    @Override public void sendManualText(String s) { textRouter.sendManualText(this, s); }

    @Override public void scheduleDeferredRestartInput(WaylandInputConnection conn) {
        if (conn == null || conn != activeIc || !isHostAlive()) return;
        View target = targetView();
        if (target == null || !target.isAttachedToWindow() || target.getWindowToken() == null) return;
        if (host.getActiveVirtualModMask() != 0) {
            target.removeCallbacks(imeDeferredRestartTask);
            imeDeferredRestartDelayed = true;
            imeDeferredRestartPending = target.postDelayed(imeDeferredRestartTask, IME_LOCKED_MOD_RESTART_DEBOUNCE_MS);
            if (!imeDeferredRestartPending) imeDeferredRestartDelayed = false;
        } else {
            if (imeDeferredRestartPending && !imeDeferredRestartDelayed) return;
            target.removeCallbacks(imeDeferredRestartTask);
            imeDeferredRestartDelayed = false;
            imeDeferredRestartPending = target.post(imeDeferredRestartTask);
        }
    }

    @Override public boolean onRequestCursorUpdates(WaylandInputConnection conn, int cursorUpdateMode) {
        if (!isHostAlive() || conn != activeIc || !host.supportsCursorAnchorReporting()) {
            return false;
        }
        cursorMonitorActive = ImePolicyLogic.shouldMonitorCursorUpdates(cursorUpdateMode);
        if (ImePolicyLogic.shouldEmitImmediateCursorUpdate(cursorUpdateMode)) {
            if (hasImeCursor) {
                emitCursorAnchorInfo(true);
            } else {
                /* We return true (request accepted), so the one-shot update is owed: deliver it
                 * as soon as the client reports its first cursor rectangle. */
                cursorImmediatePending = true;
            }
        }
        emitDebugSnapshotIfActive();
        return true;
    }

    private void recordDebugEvent(String ev) {
        if (!BuildFlags.DEBUG || ev == null || ev.isEmpty()) return;
        if (host.isImeDebugLogEnabled()) {
            /* State names and flags only: never typed text, key codes or editor contents. */
            Log.d(DEBUG_LOG_TAG, "ev " + ev + " | win=" + winId() + " wlEn=" + wlEnabled
                + " disPend=" + wlDisablePending + " prov=" + provisionalWlBind
                + " mem=" + hadWaylandEditorBeforeFocusLoss + " ovr=" + userOverride
                + " bind=" + currentBinding + " ui=" + currentSoftUi + " ins=" + imeInsetsVisible
                + " wf=" + hasWindowFocus() + " ic=" + (activeIc != null)
                + " native=" + WaylandServer.hasActiveTextInput(winId()));
        }
        if (!host.isImeDebugActive()) return;
        if (debugEventRing == null) debugEventRing = new String[3];
        debugEventRing[debugEventCount % 3] = ev;
        debugEventCount++;
    }

    private String formatDebugEventTrail() {
        if (!BuildFlags.DEBUG || debugEventRing == null || debugEventCount == 0) return "";
        int n = Math.min(3, debugEventCount);
        int start = debugEventCount >= 3 ? (debugEventCount % 3) : 0;
        StringBuilder sb = new StringBuilder(64);
        for (int i = 0; i < n; i++) {
            String item = debugEventRing[(start + i) % 3];
            if (item == null || item.isEmpty()) continue;
            if (sb.length() > 0) sb.append(" -> ");
            sb.append(item);
        }
        return sb.toString();
    }

    @Override public void onConnectionClosed(WaylandInputConnection conn) {
        if (activeIc == conn) {
            cancelDeferredRestartInput();
            cursorMonitorActive = false;
            cursorImmediatePending = false;
            hasLastCursorAnchor = false;
            imeInputActive = false;
            activeIc = null;
            recordDebugEvent("icClosed");
            maybeReleaseDeferredGuestFocus();
            emitDebugSnapshotIfActive();
        }
    }

    @Override public void onInputConnectionActivity() {
        imeInputActive = true;
        if (provisionalWlBind) {
            /* The IME is writing through a binding the client has not confirmed yet. Validate
             * outside this InputConnection call (revoking restarts input). */
            View target = targetView();
            if (target != null) target.post(provisionalValidateTask);
        }
        if (BuildFlags.DEBUG && host.isImeDebugActive()) {
            emitDebugSnapshotIfActive();
        }
    }

    public void onVirtualModifiersCleared() {
        if (!isHostAlive()) return;
        if (!imeDeferredRestartPending && (activeIc == null || !activeIc.hasSuppressedComposing())) return;
        View target = targetView();
        if (target == null || !target.isAttachedToWindow() || target.getWindowToken() == null) {
            cancelDeferredRestartInput();
            return;
        }
        if (activeIc != null && activeIc.isInBatchEdit()) {
            cancelDeferredRestartInput();
            activeIc.markPendingRestartAfterBatch();
            return;
        }
        target.removeCallbacks(imeDeferredRestartTask);
        imeDeferredRestartDelayed = false;
        imeDeferredRestartPending = target.post(imeDeferredRestartTask);
    }

    private int winId() { return host.getImeWinId(); }
    private View targetView() { return host.getImeTargetView(); }
    private View rootView() { return host.getImeRootView(); }
    private boolean hasWindowFocus() { Activity a = host.getHostActivity(); return a != null && a.hasWindowFocus(); }
    private Configuration hostConfig() { Activity a = host.getHostActivity(); return a != null ? a.getResources().getConfiguration() : null; }
    private InputMethodManager getImm() { Activity a = host.getHostActivity(); return a != null ? (InputMethodManager) a.getSystemService(Context.INPUT_METHOD_SERVICE) : null; }

    private void cancelDeferredRestartInput() {
        imeDeferredRestartPending = false;
        imeDeferredRestartDelayed = false;
        View target = targetView();
        if (target != null) target.removeCallbacks(imeDeferredRestartTask);
    }

    private boolean isImmActiveOnTarget() {
        InputMethodManager imm = getImm();
        View target = targetView();
        if (imm == null || target == null) return false;
        try {
            return imm.isActive(target);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Called by host Activities in {@code onWindowFocusChanged(false)} to decide whether guest
     * Wayland keyboard/text-input focus should remain active across a transient focus loss
     * (such as an IME-owned language-switcher dialog or system IME picker).
     */
    public boolean shouldPreserveGuestFocusOnWindowFocusLost(boolean resumed) {
        boolean curVis = ImePlatformAdapter.isImeInsetsVisible(rootView(), imeInsetsVisible);
        imeInsetsVisible = curVis;
        boolean preserve = ImePolicyLogic.shouldPreserveGuestFocusOnWindowFocusLost(
            resumed, currentBinding.isBound(), curVis, isImmActiveOnTarget());
        guestFocusPreservedWhileUnfocused = preserve;
        if (preserve) {
            recordDebugEvent("keepFoc");
            emitDebugSnapshotIfActive();
        }
        return preserve;
    }

    private void maybeReleaseDeferredGuestFocus() {
        if (ImePolicyLogic.shouldReleaseDeferredGuestFocus(
                guestFocusPreservedWhileUnfocused, hasWindowFocus(), isImmActiveOnTarget())) {
            guestFocusPreservedWhileUnfocused = false;
            host.onImeSessionLostWhileUnfocused();
        }
    }

    /**
     * Checks a provisional split-screen rebind against the compositor's real text-input state
     * and revokes it when the client no longer has an enabled editor. Event-driven: runs when
     * the provisional binding is first used (IME write) or after a tap has settled.
     */
    private void validateProvisionalBinding() {
        if (!isHostAlive() || !provisionalWlBind) return;
        if (!ImePolicyLogic.shouldRevokeProvisionalBind(true, WaylandServer.hasActiveTextInput(winId()))) {
            return;
        }
        recordDebugEvent("provRevoke");
        cancelPendingImeDisable();
        commitImeDisable();
        /* The editor is known to be gone: never re-arm it from memory on the next focus gain. */
        hadWaylandEditorBeforeFocusLoss = false;
    }

    private void cancelProvisionalValidation() {
        View target = targetView();
        if (target != null) target.removeCallbacks(provisionalValidateTask);
    }

    private void runDeferredRestartInput() {
        imeDeferredRestartPending = false;
        imeDeferredRestartDelayed = false;
        if (!isHostAlive()) return;
        View target = targetView();
        if (target == null || !target.isAttachedToWindow() || target.getWindowToken() == null) return;
        if (activeIc == null || !activeIc.hasSuppressedComposing() || activeIc.hasComposing()) return;
        if (activeIc.isInBatchEdit()) {
            activeIc.markPendingRestartAfterBatch();
            return;
        }
        activeIc.clearSuppressedComposing();
        if (!ImePolicyLogic.canMutatePlatformIme(hasWindowFocus())) {
            bindingDirty = true;
            pendingPlatformSync = true;
            return;
        }
        ImePlatformAdapter.restartInput(getImm(), target);
    }

    private void restartInputNow(View target) {
        cancelDeferredRestartInput();
        imeInputActive = false;
        recordDebugEvent("restartInput");
        ImePlatformAdapter.restartInput(getImm(), target);
    }

    private void showSwitchToast(String msg) {
        Activity act = host.getHostActivity();
        if (act == null || !isHostAlive() || msg == null || msg.isEmpty()) return;
        if (activeSwitchToast != null) {
            try { activeSwitchToast.cancel(); } catch (Throwable ignored) {}
        }
        activeSwitchToast = Toast.makeText(act, msg, Toast.LENGTH_SHORT);
        activeSwitchToast.show();
    }

    private void maybeToastModeSwitch(ImePolicyLogic.ImeLevel level) {
        Activity act = host.getHostActivity();
        if (act == null || !PrefsStore.isImeSwitchToastEnabled(act)) return;
        String imeName = ImePlatformAdapter.resolveCurrentImeLabel(act);
        String msg;
        if (level == ImePolicyLogic.ImeLevel.DIRECT) {
            msg = I18n.t(S.wayland_ime_toast_mode_direct);
        } else if (level == ImePolicyLogic.ImeLevel.SHOW) {
            msg = !imeName.isEmpty()
                ? I18n.t(S.wayland_ime_toast_mode_show_named, imeName)
                : I18n.t(S.wayland_ime_toast_mode_show);
        } else {
            msg = !imeName.isEmpty()
                ? I18n.t(S.wayland_ime_toast_mode_bridge_named, imeName)
                : I18n.t(S.wayland_ime_toast_mode_bridge);
        }
        showSwitchToast(msg);
    }

    @SuppressWarnings("UnspecifiedRegisterReceiverFlag")
    private void registerImeChangedReceiver() {
        Activity act = host.getHostActivity();
        if (act == null || imeChangedRegistered) return;
        lastKnownImeId = ImePlatformAdapter.resolveCurrentImeId(act);
        if (BuildFlags.DEBUG) {
            cachedImeLabelWithSubtype = ImePlatformAdapter.resolveCurrentImeWithSubtype(act);
        }
        if (imeChangedReceiver == null) {
            imeChangedReceiver = new BroadcastReceiver() {
                @Override public void onReceive(Context context, Intent intent) {
                    if (!isHostAlive() || !imeChangedRegistered) return;
                    Activity a = host.getHostActivity();
                    if (a == null) return;
                    if (BuildFlags.DEBUG) {
                        cachedImeLabelWithSubtype = ImePlatformAdapter.resolveCurrentImeWithSubtype(a);
                        recordDebugEvent("imeChanged");
                        emitDebugSnapshotIfActive();
                    }
                    String newId = ImePlatformAdapter.resolveCurrentImeId(a);
                    if (newId.isEmpty() || newId.equals(lastKnownImeId)) return;
                    lastKnownImeId = newId;
                    if (!PrefsStore.isImeSwitchToastEnabled(a)) return;
                    String label = ImePlatformAdapter.resolveCurrentImeLabel(a);
                    if (!label.isEmpty()) {
                        showSwitchToast(I18n.t(S.wayland_ime_toast_switched_ime, label));
                    }
                }
            };
        }
        try {
            IntentFilter f = new IntentFilter(Intent.ACTION_INPUT_METHOD_CHANGED);
            if (Build.VERSION.SDK_INT >= 33) {
                act.registerReceiver(imeChangedReceiver, f, Context.RECEIVER_EXPORTED);
            } else {
                act.registerReceiver(imeChangedReceiver, f);
            }
            imeChangedRegistered = true;
        } catch (Throwable ignored) {}
    }

    private void unregisterImeChangedReceiver() {
        if (!imeChangedRegistered) return;
        imeChangedRegistered = false;
        Activity act = host.getHostActivity();
        if (act != null && imeChangedReceiver != null) {
            try { act.unregisterReceiver(imeChangedReceiver); } catch (Throwable ignored) {}
        }
    }

    private boolean isHardKeyboardActive(Configuration cfg) {
        return hwKbdObserver.isHardKeyboardActive(cfg);
    }

    private ImePolicyLogic.EffectiveImeConfig resolveEffectiveConfig() {
        return new ImePolicyLogic.EffectiveImeConfig(
            host.getImeLayoutMode(),
            host.getImeAutoShow(),
            host.getHwKbdMode(),
            host.isHwKbdAutoShowImeEnabled(),
            host.getFloatingImeButtonMode(),
            host.getImeDismissPolicy());
    }

    private ImePolicyLogic.GuestTarget computeGuestTarget() {
        int wid = winId();
        boolean hasWin = wid > 0;
        boolean hasTi = hasWin && WaylandServer.hasTextInput(wid);
        boolean isX11 = hasWin && WaylandInputConnection.TextRouter.isX11Window(wid);
        boolean hasX11Sock = isX11 && WaylandInputConnection.TextRouter.hasX11BridgeSocket(wid);
        return ImePolicyLogic.classifyGuestTarget(
            hasWin, wlEnabled, wlSuppressAuto, hasTi, isX11, hasX11Sock, false);
    }

    public void initViewConfiguration(int kbdDragSlopSq, long longPressTimeoutMs) {
        this.kbdDragSlopSq = kbdDragSlopSq;
        this.longPressTimeoutMs = longPressTimeoutMs;
        if (kbdBtn != null) {
            kbdBtn.setDragSlopSq(kbdDragSlopSq);
            kbdBtn.setLongPressTimeoutMs(longPressTimeoutMs);
        }
        hwKbdObserver.initBaseline(hostConfig());
    }

    public int getImeSeq() { return imeSeq; }

    public boolean isHardwareKeyboardActive() {
        return isHardKeyboardActive(hostConfig());
    }

    public boolean isImeComposing() {
        return activeIc != null && activeIc.hasComposing();
    }

    /**
     * Opt-in guard: true only when the user enabled hidden-IME nav-key bypass AND API >= 30 can
     * accurately confirm that no Android IME window/candidate bar is currently visible.
     */
    public boolean isImeWindowHiddenExact() {
        Activity act = host.getHostActivity();
        boolean optIn = PrefsStore.isImeNavBypassHiddenEnabled(act);
        boolean hasExact = Build.VERSION.SDK_INT >= 30
            && ImePlatformAdapter.effectiveApiLevel(act) >= 30;
        boolean curVis = hasExact
            ? ImePlatformAdapter.isImeInsetsVisible(rootView(), imeInsetsVisible)
            : true;
        if (hasExact) imeInsetsVisible = curVis;
        return ImePolicyLogic.shouldBypassHiddenImeForNavKey(
            optIn, true, hasExact, curVis, isImeComposing());
    }

    public boolean isTextEditor() {
        return currentBinding.isBound();
    }

    /** True while the Android IME is bound and its soft keyboard / IME panel is shown or requested. */
    public boolean isSoftImeShown() {
        return currentBinding.isBound()
            && (currentSoftUi == ImePolicyLogic.SoftUiIntent.SHOW || imeInsetsVisible);
    }

    public InputConnection createInputConnection(View target, EditorInfo outAttrs) {
        cancelDeferredRestartInput();
        cursorMonitorActive = false;
        cursorImmediatePending = false;
        hasLastCursorAnchor = false;
        if (!currentBinding.isBound()) return null;
        boolean isWl = currentBinding == ImePolicyLogic.BindingState.BOUND_WAYLAND && wlEnabled;
        boolean isX11 = currentBinding == ImePolicyLogic.BindingState.BOUND_X11_XTEST
            || (!isWl && WaylandInputConnection.TextRouter.hasX11BridgeSocket(winId()));
        WaylandInputConnection.configureEditorInfo(
            outAttrs, isWl, isX11, imeHint, imePurpose, surr);
        if (BuildFlags.DEBUG && outAttrs != null) {
            lastEditorInputType = outAttrs.inputType;
            lastEditorImeOptions = outAttrs.imeOptions;
            recordDebugEvent("icOpen");
        }
        activeIc = new WaylandInputConnection(target, this, surr);
        emitDebugSnapshotIfActive();
        return activeIc;
    }

    public void commitKeyChars(String s) {
        if (getWinId() <= 0) return;
        int code = ImePolicyLogic.resolveVirtualModTextShortcut(s, getActiveVirtualModMask(), isImeComposing());
        if (code != 0) {
            sendSyntheticKey(code & 0xFF, (code & 0x100) != 0);
            return;
        }
        textRouter.commitKeyChars(this, s);
    }

    public void updateKbdButtonImeMargin(int liftPx) { if (kbdBtn != null) kbdBtn.updateImeMargin(liftPx); }
    public void clampKbdButton(boolean snapEdge) { if (kbdBtn != null) kbdBtn.clampPosition(snapEdge); }

    public void attachManualImeButton(FrameLayout root) {
        Activity act = host.getHostActivity();
        if (root == null || act == null) return;
        kbdBtn = new FloatingImeButton(act, new FloatingImeButton.Host() {
            @Override public View getRootView() { return rootView(); }
            @Override public int getGestureInsetLeft() { return host.getImeGestureInsetLeft(); }
            @Override public int getGestureInsetRight() { return host.getImeGestureInsetRight(); }
            @Override public int getOverlayBottomInset() { return host.getImeOverlayBottomInset(); }
            @Override public void setExclusionRect(Rect rect) { host.setImeButtonExclusionRect(rect); }
            @Override public boolean hasLongPressAction() {
                return resolveLongPressAction() != ImePolicyLogic.ImeAction.NONE;
            }
            @Override public void onTapRequested(View anchor) { onFloatingButtonTap(anchor); }
            @Override public void onLongPressRequested(View anchor) { onFloatingButtonLongPress(anchor); }
        }, kbdDragSlopSq, longPressTimeoutMs);
        kbdBtn.attachTo(root);
    }

    public boolean dismissActionMenuIfOpen() {
        if (!actionMenu.isShowing()) return false;
        actionMenu.dismiss();
        return true;
    }

    private ImePolicyLogic.ImeAction resolveTapAction() {
        return ImePolicyLogic.ImeAction.fromId(
            host.getFloatingImeButtonTapAction(), ImePolicyLogic.ImeAction.TOGGLE_SOFT_UI);
    }

    private ImePolicyLogic.ImeAction resolveLongPressAction() {
        return ImePolicyLogic.ImeAction.fromId(
            host.getFloatingImeButtonLongPressAction(), ImePolicyLogic.ImeAction.SHOW_ACTION_MENU);
    }

    public void onFloatingButtonTap(View anchor) {
        dispatchImeAction(resolveTapAction(), anchor);
    }

    public void onFloatingButtonLongPress(View anchor) {
        dispatchImeAction(resolveLongPressAction(), anchor);
    }

    public void onImeInsetsChanged(boolean imeVis) {
        boolean wasVis = imeInsetsVisible;
        imeInsetsVisible = imeVis;
        if (!imeVis) {
            maybeReleaseDeferredGuestFocus();
        }
        if (wasVis && !imeVis) {
            boolean hwKbd = isHardKeyboardActive(hostConfig());
            boolean userDismissed = ImePolicyLogic.isUserSoftUiDismissal(hasWindowFocus(), currentSoftUi);
            ImePolicyLogic.UserOverride next = ImePolicyLogic.nextOverrideOnSoftUiHidden(
                userOverride, computeGuestTarget(), hwKbd, resolveEffectiveConfig(), userDismissed);
            if (next != userOverride) {
                userOverride = next;
                recordDebugEvent(userDismissed ? "uiDismissed" : "uiHidden");
                reconcile(hostConfig(), false, false, false);
                return;
            }
            /* Re-sync floating button state & debug HUD when soft keyboard hides */
            syncFloatingButton(hostConfig());
        } else if (wasVis != imeVis) {
            syncFloatingButton(hostConfig());
        }
        emitDebugSnapshotIfActive();
    }

    public void onConfigurationChanged(Configuration newConfig) {
        hwKbdObserver.refreshCache();
        syncHardwareKeyboardPolicy(newConfig);
    }

    /**
     * Called synchronously from {@code Activity.onWindowFocusChanged(true)} — right before
     * Android's {@code ImeFocusController.onPostWindowFocus()} queries {@code onCheckIsTextEditor()} —
     * so split-screen/freeform focus handoffs back into a Linux editor deliver a valid
     * {@code EditorInfo} atomically (zero keyboard bounce, zero Resize twitch), mirroring
     * how native Android {@code EditText} preserves view focus across split-screen switches.
     */
    public void onWindowFocusGainedSync(boolean resumed) {
        guestFocusPreservedWhileUnfocused = false;
        if (!isHostAlive() || winId() <= 0) return;
        if (wlDisablePending && wlEnabled) {
            cancelPendingImeDisable();
            provisionalWlBind = true;
            return;
        }
        Configuration cfg = hostConfig();
        boolean hwKbd = isHardKeyboardActive(cfg);
        ImePolicyLogic.EffectiveImeConfig effCfg = resolveEffectiveConfig();
        if (ImePolicyLogic.shouldProvisionalRebindOnFocusGain(
                resumed, hadWaylandEditorBeforeFocusLoss, wlEnabled, hwKbd, effCfg, userOverride)) {
            hadWaylandEditorBeforeFocusLoss = false;
            provisionalWlBind = true;
            wlEnabled = true;
            wlSuppressAuto = false;
            imeHint = savedImeHint;
            imePurpose = savedImePurpose;
            ImePolicyLogic.ImeDecision dec = ImePolicyLogic.evaluate(
                ImePolicyLogic.GuestTarget.WL_TEXT_ACTIVE, hwKbd, effCfg, userOverride, imeInsetsVisible);
            currentAutoLevel = dec.autoLevel;
            currentEffectiveLevel = dec.effectiveLevel;
            currentBinding = dec.binding;
            currentSoftUi = dec.softUi;
            pendingPlatformSync = false;
            pendingPlatformHide = false;
            bindingDirty = false;
            recordDebugEvent("focusGainSync(prov)");
            View targetV = targetView();
            if (targetV != null && !targetV.hasFocus()) {
                targetV.requestFocus();
            }
            emitDebugSnapshotIfActive();
        }
    }

    public void onWindowFocusGainedPost() {
        guestFocusPreservedWhileUnfocused = false;
        Configuration cfg = hostConfig();
        syncHardwareKeyboardPolicy(cfg);
        if (currentSoftUi == ImePolicyLogic.SoftUiIntent.SHOW && !imeInsetsVisible) {
            reconcile(cfg, true, false, false);
        }
    }

    public void onResume() {
        hwKbdObserver.register();
        hwKbdObserver.refreshCache();
        registerImeChangedReceiver();
        syncHardwareKeyboardPolicy(hostConfig());
    }

    public void syncHardwareKeyboardPolicy() {
        hwKbdObserver.refreshCache();
        syncHardwareKeyboardPolicy(hostConfig());
    }

    void syncHardwareKeyboardPolicy(Configuration cfg) {
        boolean wasHw = hwKbdObserver.getLastHwKbdActive();
        boolean hwKbd = isHardKeyboardActive(cfg);
        hwKbdObserver.consumeNewlyConnected(hwKbd);
        if (wasHw != hwKbd) {
            userOverride = ImePolicyLogic.nextOverrideOnHwKeyboardChanged(userOverride, wasHw, hwKbd);
        }
        reconcile(cfg, false, false, false);
    }

    public void onPause() {
        actionMenu.dismiss();
        unregisterImeChangedReceiver();
        hwKbdObserver.unregister();
        imeReshowToken++;
        guestFocusPreservedWhileUnfocused = false;
        hadWaylandEditorBeforeFocusLoss = false;
        provisionalWlBind = false;
        cancelProvisionalValidation();
        cancelDeferredRestartInput();
        if (userOverride == ImePolicyLogic.UserOverride.PIN_SHOW) {
            userOverride = ImePolicyLogic.UserOverride.AUTO;
            reconcile(hostConfig(), false, false, false);
        }
    }

    public void onDestroy() {
        actionMenu.dismiss();
        unregisterImeChangedReceiver();
        if (activeSwitchToast != null) {
            try { activeSwitchToast.cancel(); } catch (Throwable ignored) {}
            activeSwitchToast = null;
        }
        hwKbdObserver.unregister();
        imeReshowToken++;
        cancelPendingImeDisable();
        cancelDeferredRestartInput();
        imeInputActive = false;
        pendingPlatformSync = false;
        pendingPlatformHide = false;
        guestFocusPreservedWhileUnfocused = false;
        hadWaylandEditorBeforeFocusLoss = false;
        provisionalWlBind = false;
        cancelProvisionalValidation();
        userOverride = ImePolicyLogic.UserOverride.AUTO;
    }

    /**
     * Called right before forwarding a primary pointer/touch/stylus press to Linux.
     * Commits & clears any active Wayland underlined preedit at the OLD caret offset and
     * resets Android IME composing/candidate state (including internal-buffer IMEs like Xime)
     * so candidates are never carried over to the newly clicked line or offset.
     */
    public void onUserPointerPress() {
        touchSinceDisableHide = true;
        if (!isHostAlive() || !wlEnabled
                || currentBinding != ImePolicyLogic.BindingState.BOUND_WAYLAND) {
            return;
        }
        View target = targetView();
        if (target == null || target.getWindowToken() == null) return;
        boolean hadComposing = activeIc != null && activeIc.hasComposing();
        if (!hadComposing && !imeInputActive) return;
        if (hadComposing) {
            activeIc.finishComposingText();
        }
        imeInputActive = false;
        restartInputNow(target);
        emitDebugSnapshotIfActive();
    }

    /**
     * Called when a printable physical-keyboard key passes through onKeyPreIme() to the
     * bound Android IME. Marks active IME input (so clicking away clears internal candidates)
     * and, when the host auto-show compatibility workaround (e.g. Xime) is enabled while the
     * IME window is hidden, proactively requests the IME window so typing is never invisible.
     */
    public void onPhysicalTypingKeyToIme() {
        if (!isHostAlive() || !currentBinding.isBound()) return;
        imeInputActive = true;
        Configuration cfg = hostConfig();
        boolean hwKbd = isHardKeyboardActive(cfg);
        ImePolicyLogic.EffectiveImeConfig effCfg = resolveEffectiveConfig();
        boolean curVis = ImePlatformAdapter.isImeInsetsVisible(rootView(), imeInsetsVisible);
        imeInsetsVisible = curVis;
        if (!ImePolicyLogic.shouldAutoShowOnHwTyping(hwKbd, effCfg, currentBinding, curVis)) {
            return;
        }
        if (userOverride == ImePolicyLogic.UserOverride.PIN_BRIDGE
                && currentAutoLevel == ImePolicyLogic.ImeLevel.SHOW) {
            userOverride = ImePolicyLogic.UserOverride.AUTO;
            reconcile(cfg, true, false, false);
        } else {
            View targetV = targetView();
            if (hasWindowFocus() && targetV != null && targetV.getWindowToken() != null) {
                if (!targetV.hasFocus()) targetV.requestFocus();
                ImePlatformAdapter.showSoftIme(getImm(), targetV);
            }
        }
    }

    public void onActiveWindowChanged(int newWinId, int cachedState, int cachedHint,
                                      int cachedPurpose, boolean cachedSuppressAuto) {
        actionMenu.dismiss();
        cancelPendingImeDisable();
        cancelDeferredRestartInput();
        imeReshowToken++;

        if (activeIc != null) activeIc.resetLocal();
        wlEnabled = false;
        wlSuppressAuto = false;
        hadWaylandEditorBeforeFocusLoss = false;
        provisionalWlBind = false;
        cancelProvisionalValidation();
        imeHint = 0;
        imePurpose = 0;
        hasImeCursor = false;
        imeCurX = imeCurY = imeCurW = imeCurH = 0;
        cursorMonitorActive = false;
        cursorImmediatePending = false;
        hasLastCursorAnchor = false;
        surr.clear();
        imeSeq++;

        Configuration cfg = hostConfig();
        ImePolicyLogic.EffectiveImeConfig effCfg = resolveEffectiveConfig();
        userOverride = ImePolicyLogic.nextOverrideOnWindowChanged(
            userOverride, effCfg.dismissPolicy, isHardKeyboardActive(cfg));

        if (newWinId > 0 && cachedState != 0) {
            onImeState(cachedState, cachedHint, cachedPurpose, cachedSuppressAuto);
        } else {
            bindingDirty = true;
            reconcile(cfg, false, false, false);
        }
    }

    public void syncHwX11Ime(Configuration cfg) {
        reconcile(cfg, false, false, false);
    }

    public void syncManualImeButton() {
        syncFloatingButton(hostConfig());
    }

    private void syncFloatingButton(Configuration cfg) {
        ImePolicyLogic.GuestTarget target = computeGuestTarget();
        boolean hwKbd = isHardKeyboardActive(cfg);
        ImePolicyLogic.EffectiveImeConfig effCfg = resolveEffectiveConfig();
        ImePolicyLogic.ImeDecision dec = ImePolicyLogic.evaluate(
            target, hwKbd, effCfg, userOverride, imeInsetsVisible);
        host.onImeButtonStateChanged(dec.floatingBtn, wlEnabled, !effCfg.showsOnFocus());
        if (kbdBtn != null) kbdBtn.syncState(dec.floatingBtn);
    }

    /** Keyboard shortcut / external L1 bridge toggle (KeybindingLogic.Action.TOGGLE_IME). */
    public void toggleManualIme() {
        dispatchImeAction(ImePolicyLogic.ImeAction.TOGGLE_BRIDGE, null);
    }

    /** Dispatches a pure semantic IME action (trigger-agnostic). */
    public void dispatchImeAction(ImePolicyLogic.ImeAction action, View anchor) {
        if (!isHostAlive() || action == null || action == ImePolicyLogic.ImeAction.NONE) return;

        if (action == ImePolicyLogic.ImeAction.SHOW_IME_PICKER) {
            actionMenu.dismiss();
            InputMethodManager imm = getImm();
            if (imm != null) {
                try { imm.showInputMethodPicker(); } catch (Throwable ignored) {}
            }
            return;
        }

        if (action == ImePolicyLogic.ImeAction.SHOW_ACTION_MENU) {
            if (actionMenu.isShowing()) {
                actionMenu.dismiss();
                return;
            }
            Configuration cfg = hostConfig();
            ImePolicyLogic.GuestTarget target = computeGuestTarget();
            boolean hwKbd = isHardKeyboardActive(cfg);
            ImePolicyLogic.EffectiveImeConfig effCfg = resolveEffectiveConfig();
            boolean curVis = ImePlatformAdapter.isImeInsetsVisible(rootView(), imeInsetsVisible);
            imeInsetsVisible = curVis;
            ImePolicyLogic.ImeDecision dec = ImePolicyLogic.evaluate(
                target, hwKbd, effCfg, userOverride, curVis);
            actionMenu.show(
                host.getHostActivity(), rootView(), anchor != null ? anchor : kbdBtn,
                host.getImeOverlayBottomInset(),
                dec.effectiveLevel, userOverride, curVis, dec.binding.isBound(),
                chosen -> dispatchImeAction(chosen, anchor));
            return;
        }

        actionMenu.dismiss();
        if (winId() <= 0) return;

        Configuration cfg = hostConfig();
        ImePolicyLogic.GuestTarget target = computeGuestTarget();
        boolean hwKbd = isHardKeyboardActive(cfg);
        ImePolicyLogic.EffectiveImeConfig effCfg = resolveEffectiveConfig();
        boolean curVis = ImePlatformAdapter.isImeInsetsVisible(rootView(), imeInsetsVisible);
        imeInsetsVisible = curVis;

        ImePolicyLogic.ImeLevel prevEffLevel = currentEffectiveLevel;
        ImePolicyLogic.UserOverride next = ImePolicyLogic.nextOverrideOnAction(
            userOverride, action, target, hwKbd, effCfg, curVis);
        ImePolicyLogic.ImeDecision nextDec = ImePolicyLogic.evaluate(
            target, hwKbd, effCfg, next, curVis);
        userOverride = next;
        if (next == ImePolicyLogic.UserOverride.PIN_SHOW) {
            lastPinShowMs = SystemClock.uptimeMillis();
        }
        boolean forceShow = nextDec.softUi == ImePolicyLogic.SoftUiIntent.SHOW
            && (next == ImePolicyLogic.UserOverride.PIN_SHOW || !curVis);
        boolean forceHide = action == ImePolicyLogic.ImeAction.TOGGLE_SOFT_UI
            && curVis && nextDec.softUi != ImePolicyLogic.SoftUiIntent.SHOW;
        reconcile(cfg, forceShow, forceHide, true);
        if (action == ImePolicyLogic.ImeAction.TOGGLE_BRIDGE
                || action == ImePolicyLogic.ImeAction.RESET_AUTO
                || (action == ImePolicyLogic.ImeAction.TOGGLE_SOFT_UI && currentEffectiveLevel != prevEffLevel)) {
            maybeToastModeSwitch(currentEffectiveLevel);
        }
    }

    private void reconcile(Configuration cfg, boolean forceShowIfShow,
                           boolean forceHideIfNotShow, boolean forceRestartIfBound) {
        if (!isHostAlive()) return;
        ImePolicyLogic.GuestTarget target = computeGuestTarget();
        boolean hwKbd = isHardKeyboardActive(cfg);
        ImePolicyLogic.EffectiveImeConfig effCfg = resolveEffectiveConfig();
        ImePolicyLogic.ImeDecision dec = ImePolicyLogic.evaluate(
            target, hwKbd, effCfg, userOverride, imeInsetsVisible);

        View targetV = targetView();
        InputMethodManager imm = getImm();
        ImePolicyLogic.BindingState prevBinding = currentBinding;
        ImePolicyLogic.SoftUiIntent prevSoftUi = currentSoftUi;

        boolean bindingChanged = dec.binding != prevBinding;
        if (BuildFlags.DEBUG && host.isImeDebugLogEnabled()) {
            Log.d(DEBUG_LOG_TAG, "reconcile target=" + target + " hw=" + hwKbd + " lvl=" + dec.effectiveLevel
                + "(auto=" + dec.autoLevel + ") " + prevBinding + "->" + dec.binding
                + " ui " + prevSoftUi + "->" + dec.softUi + " fShow=" + forceShowIfShow
                + " fHide=" + forceHideIfNotShow + " fRst=" + forceRestartIfBound + " dirty=" + bindingDirty
                + " wf=" + hasWindowFocus() + " ins=" + imeInsetsVisible);
        }
        /* Leaving BOUND_WAYLAND: clear any guest preedit NOW, while isWaylandImeEnabled() still
         * reports the old binding. Once currentBinding flips below, the old connection's
         * closeConnection() can no longer reach zwp_text_input_v3 and would only reset locally,
         * leaving stale underlined preedit text in the Linux client. */
        if (bindingChanged && prevBinding == ImePolicyLogic.BindingState.BOUND_WAYLAND && activeIc != null) {
            activeIc.clearPreeditOnly();
        }
        currentAutoLevel = dec.autoLevel;
        currentEffectiveLevel = dec.effectiveLevel;
        currentBinding = dec.binding;

        boolean canTouchPlatform = ImePolicyLogic.canMutatePlatformIme(hasWindowFocus());
        if (!canTouchPlatform) {
            if (!currentBinding.isBound()) {
                if (prevSoftUi != ImePolicyLogic.SoftUiIntent.HIDE || imeInsetsVisible) {
                    pendingPlatformHide = true;
                    pendingPlatformSync = true;
                }
                if (bindingChanged || activeIc != null) {
                    pendingPlatformSync = true;
                }
                bindingDirty = false;
                currentSoftUi = ImePolicyLogic.SoftUiIntent.HIDE;
            } else {
                if (bindingChanged || bindingDirty || forceRestartIfBound || activeIc == null) {
                    bindingDirty = true;
                    pendingPlatformSync = true;
                }
                if (dec.softUi == ImePolicyLogic.SoftUiIntent.SHOW) {
                    pendingPlatformSync = true;
                } else if (dec.softUi == ImePolicyLogic.SoftUiIntent.PASSIVE) {
                    if ((prevSoftUi == ImePolicyLogic.SoftUiIntent.SHOW || forceHideIfNotShow) && imeInsetsVisible) {
                        pendingPlatformHide = true;
                        pendingPlatformSync = true;
                    }
                } else {
                    if (prevSoftUi != ImePolicyLogic.SoftUiIntent.HIDE || imeInsetsVisible) {
                        pendingPlatformHide = true;
                        pendingPlatformSync = true;
                    }
                }
                currentSoftUi = dec.softUi;
            }
        } else {
            boolean effForceHide = forceHideIfNotShow || pendingPlatformHide;
            pendingPlatformSync = false;
            pendingPlatformHide = false;
            if (!currentBinding.isBound()) {
                /* Unbinding: hide soft UI and restartInput to detach the IME session. Any Wayland
                 * preedit was already cleared above, before the binding flipped. */
                if (prevSoftUi != ImePolicyLogic.SoftUiIntent.HIDE || effForceHide || imeInsetsVisible) {
                    recordDebugEvent("hideSoftIme(UNB)");
                    ImePlatformAdapter.hideSoftIme(imm, targetV);
                }
                if (bindingChanged || activeIc != null) {
                    restartInputNow(targetV);
                }
                bindingDirty = false;
                currentSoftUi = ImePolicyLogic.SoftUiIntent.HIDE;
            } else {
                boolean needRestart = bindingChanged || bindingDirty || forceRestartIfBound || activeIc == null;
                if (needRestart && targetV != null && targetV.getWindowToken() != null) {
                    if (!targetV.hasFocus()) targetV.requestFocus();
                    /* Forced restart on an unchanged binding (IME actions, content-type change):
                     * clearPreeditOnly() tells the guest the preedit is gone before the IME
                     * session restarts; resetLocal() alone would forget it without sending. */
                    if (!bindingChanged && activeIc != null) activeIc.clearPreeditOnly();
                    bindingDirty = false;
                    restartInputNow(targetV);
                }
                if (dec.softUi == ImePolicyLogic.SoftUiIntent.SHOW) {
                    if (targetV != null && targetV.getWindowToken() != null
                            && (forceShowIfShow || prevSoftUi != ImePolicyLogic.SoftUiIntent.SHOW || !imeInsetsVisible)) {
                        if (!targetV.hasFocus()) targetV.requestFocus();
                        recordDebugEvent("showSoftIme");
                        ImePlatformAdapter.showSoftIme(imm, targetV);
                    }
                } else if (dec.softUi == ImePolicyLogic.SoftUiIntent.PASSIVE) {
                    if ((prevSoftUi == ImePolicyLogic.SoftUiIntent.SHOW || effForceHide) && imeInsetsVisible) {
                        recordDebugEvent("hideSoftIme(PASS)");
                        ImePlatformAdapter.hideSoftIme(imm, targetV);
                    }
                } else {
                    if (prevSoftUi != ImePolicyLogic.SoftUiIntent.HIDE || effForceHide || imeInsetsVisible) {
                        recordDebugEvent("hideSoftIme(HIDE)");
                        ImePlatformAdapter.hideSoftIme(imm, targetV);
                    }
                }
                currentSoftUi = dec.softUi;
            }
        }

        host.onImeButtonStateChanged(dec.floatingBtn, wlEnabled, !effCfg.showsOnFocus());
        if (kbdBtn != null) kbdBtn.syncState(dec.floatingBtn);
        emitDebugSnapshotIfActive(target, hwKbd, effCfg);
    }

    private void cancelPendingImeDisable() {
        wlDisablePending = false;
        View target = targetView();
        if (target != null) target.removeCallbacks(imeDisableTask);
    }

    private void commitImeDisable() {
        wlDisablePending = false;
        if (!wlEnabled) return;
        boolean focused = hasWindowFocus();
        if (focused && currentSoftUi == ImePolicyLogic.SoftUiIntent.SHOW) {
            disableHideAtMs = SystemClock.uptimeMillis();
            touchSinceDisableHide = false;
        } else {
            disableHideAtMs = 0L;
        }
        if (!focused && !wlSuppressAuto) {
            hadWaylandEditorBeforeFocusLoss = true;
            savedImeHint = imeHint;
            savedImePurpose = imePurpose;
            recordDebugEvent("commitDis(mem)");
        } else {
            hadWaylandEditorBeforeFocusLoss = false;
            recordDebugEvent("commitDis");
        }
        provisionalWlBind = false;
        boolean withinManualGrace = userOverride == ImePolicyLogic.UserOverride.PIN_SHOW
            && (SystemClock.uptimeMillis() - lastPinShowMs) < IME_MANUAL_GRACE_MS;
        wlEnabled = false;
        wlSuppressAuto = false;
        hasImeCursor = false;
        cursorMonitorActive = false;
        cursorImmediatePending = false;
        hasLastCursorAnchor = false;
        surr.clear();
        if (!withinManualGrace && userOverride == ImePolicyLogic.UserOverride.PIN_SHOW) {
            userOverride = ImePolicyLogic.UserOverride.AUTO;
        }
        bindingDirty = true;
        reconcile(hostConfig(), withinManualGrace, false, false);
        host.onImeCursorRectChanged();
    }

    public void onImeState(int state, int hint, int purpose, boolean suppressAuto) {
        View target = targetView();
        if (state == 0) {
            recordDebugEvent("wlDis");
            if (!wlEnabled) { cancelPendingImeDisable(); return; }
            wlDisablePending = true;
            if (target != null) {
                target.removeCallbacks(imeDisableTask);
                target.postDelayed(imeDisableTask, IME_DISABLE_DEBOUNCE_MS);
            } else {
                commitImeDisable();
            }
            return;
        }
        boolean wasProvisional = provisionalWlBind;
        provisionalWlBind = false;
        hadWaylandEditorBeforeFocusLoss = false;
        recordDebugEvent(wasProvisional ? "wlEn(ok)" : "wlEn");
        boolean fromDebounce = wlDisablePending;
        cancelPendingImeDisable();

        boolean wasEnabled = wlEnabled;
        boolean isFreshEnable = !wasEnabled && !fromDebounce;
        boolean contentChanged = imeHint != hint || imePurpose != purpose || wlSuppressAuto != suppressAuto;

        wlEnabled = true;
        wlSuppressAuto = suppressAuto;
        imeHint = hint;
        imePurpose = purpose;
        if (isFreshEnable) hasImeCursor = false;
        surr.clear();
        imeSeq++;

        Configuration cfg = hostConfig();
        ImePolicyLogic.EffectiveImeConfig effCfg = resolveEffectiveConfig();
        userOverride = ImePolicyLogic.nextOverrideOnTextInputEnable(
            userOverride, effCfg.dismissPolicy, isFreshEnable, isHardKeyboardActive(cfg));

        if (!wasEnabled || fromDebounce || (state == 2 && !wasProvisional) || contentChanged) {
            bindingDirty = true;
        }
        reconcile(cfg, false, false, false);
        host.onImeCursorRectChanged();
        if (isFreshEnable && disableHideAtMs != 0L) {
            boolean bounce = ImePolicyLogic.isResizeLayoutBounce(
                effCfg.isLayoutOverlay(), isHardKeyboardActive(cfg),
                currentSoftUi == ImePolicyLogic.SoftUiIntent.SHOW, touchSinceDisableHide,
                SystemClock.uptimeMillis() - disableHideAtMs);
            disableHideAtMs = 0L;
            if (bounce) {
                recordDebugEvent("resizeBounce");
                host.onImeResizeLayoutBounce();
            }
        }
    }

    public void onImeSurrounding(byte[] utf8, int cursorByte, int anchorByte, int cause) {
        boolean prevHadSurr = surr.hasSurrounding();
        int prevCur = surr.getCursor();
        int prevAnc = surr.getAnchor();
        surr.updateFromUtf8(utf8, cursorByte, anchorByte);
        boolean selectionChanged = prevHadSurr
            && (surr.getCursor() != prevCur || surr.getAnchor() != prevAnc);
        View target = targetView();
        if (wlSuppressAuto && wlEnabled) {
            wlSuppressAuto = false;
            bindingDirty = true;
            reconcile(hostConfig(), false, false, false);
        }
        if ((cause == 1 || selectionChanged) && wlEnabled
                && currentBinding == ImePolicyLogic.BindingState.BOUND_WAYLAND && target != null) {
            if (cause == 1) imeSeq++;
            InputMethodManager imm = getImm();
            if (imm == null) return;
            if (cause == 1 && activeIc != null && activeIc.hasSuppressedComposing()) {
                if (host.getActiveVirtualModMask() != 0 || activeIc.isInBatchEdit()) {
                    return;
                }
                activeIc.clearSuppressedComposing();
                if (ImePolicyLogic.canMutatePlatformIme(hasWindowFocus())) {
                    restartInputNow(target);
                } else {
                    bindingDirty = true;
                    pendingPlatformSync = true;
                }
            } else if (cause == 1 && activeIc != null && activeIc.hasComposing()) {
                activeIc.clearPreeditOnly();
                if (ImePolicyLogic.canMutatePlatformIme(hasWindowFocus())) {
                    restartInputNow(target);
                } else {
                    bindingDirty = true;
                    pendingPlatformSync = true;
                }
            } else {
                imm.updateSelection(target, surr.getCursor(), surr.getAnchor(), -1, -1);
                if (cursorMonitorActive && hasImeCursor) emitCursorAnchorInfo(false);
            }
        }
        emitDebugSnapshotIfActive();
    }

    public void onImeCursor(int x, int y, int w, int h) {
        hasImeCursor = true;
        imeCurX = x; imeCurY = y; imeCurW = w; imeCurH = h;
        if (cursorImmediatePending) {
            cursorImmediatePending = false;
            emitCursorAnchorInfo(true);
        } else if (cursorMonitorActive) {
            emitCursorAnchorInfo(false);
        }
        host.onImeCursorRectChanged();
        emitDebugSnapshotIfActive();
    }

    /**
     * Writes the guest caret rectangle in target-view pixels to {@code out} ({@code x, y, w, h}).
     * Returns false when the client has reported none for the active editor.
     */
    public boolean getImeCursorRectInTarget(int[] out) {
        if (out == null || out.length < 4) return false;
        if (!hasImeCursor || !wlEnabled) {
            /* Clients such as Electron never send set_cursor_rectangle. The place the user last
             * tapped is where they are looking and, for a text field, where the caret went. */
            View target = targetView();
            if (!hasTapAnchor || target == null) return false;
            int half = Math.round(12f * target.getResources().getDisplayMetrics().density);
            out[0] = Math.round(tapAnchorX);
            out[1] = Math.round(tapAnchorY) - half;
            out[2] = 0;
            out[3] = half * 2;
            return true;
        }
        cursorTransformBuf[0] = 0f;
        cursorTransformBuf[1] = 0f;
        cursorTransformBuf[2] = 1f;
        cursorTransformBuf[3] = 1f;
        if (!host.getImeCursorTransform(cursorTransformBuf)) return false;
        out[0] = Math.round(cursorTransformBuf[0] + imeCurX * cursorTransformBuf[2]);
        out[1] = Math.round(cursorTransformBuf[1] + imeCurY * cursorTransformBuf[3]);
        out[2] = Math.round(imeCurW * cursorTransformBuf[2]);
        out[3] = Math.round(imeCurH * cursorTransformBuf[3]);
        return true;
    }

    /** Re-emits CursorAnchorInfo and debug overlay after host surface or focused desktop window moves/resizes. */
    public void notifyCursorAnchorViewportChanged() {
        if (cursorMonitorActive && hasImeCursor) emitCursorAnchorInfo(false);
        emitDebugSnapshotIfActive();
    }

    /** Forces a fresh debug snapshot emission (e.g. immediately after enabling Debug HUD/Overlay). */
    public void refreshDebugSnapshot() {
        if (!BuildFlags.DEBUG) return;
        emitDebugSnapshotIfActive();
    }

    public ImePolicyLogic.ImeDebugSnapshot buildDebugSnapshot() {
        if (!BuildFlags.DEBUG) return null;
        Configuration cfg = hostConfig();
        return buildDebugSnapshotInternal(
            computeGuestTarget(), isHardKeyboardActive(cfg), resolveEffectiveConfig());
    }

    private void emitDebugSnapshotIfActive() {
        if (!BuildFlags.DEBUG || !host.isImeDebugActive() || !isHostAlive()) return;
        Configuration cfg = hostConfig();
        emitDebugSnapshotIfActive(
            computeGuestTarget(), isHardKeyboardActive(cfg), resolveEffectiveConfig());
    }

    private void emitDebugSnapshotIfActive(ImePolicyLogic.GuestTarget target,
                                           boolean hwKbd,
                                           ImePolicyLogic.EffectiveImeConfig effCfg) {
        if (!BuildFlags.DEBUG || !host.isImeDebugActive() || !isHostAlive()) return;
        host.onImeDebugSnapshotChanged(buildDebugSnapshotInternal(target, hwKbd, effCfg));
    }

    private ImePolicyLogic.ImeDebugSnapshot buildDebugSnapshotInternal(
            ImePolicyLogic.GuestTarget target,
            boolean hwKbd,
            ImePolicyLogic.EffectiveImeConfig effCfg) {
        ImePolicyLogic.CursorAnchorRect anchor = null;
        ImePolicyLogic.RectBox curBox = null;
        ImePolicyLogic.RectBox tapZone = null;
        View targetV = targetView();
        if (hasImeCursor && wlEnabled && targetV != null) {
            int vw = targetV.getWidth();
            int vh = targetV.getHeight();
            float density = host.getImeCursorDensity();
            cursorTransformBuf[0] = 0f;
            cursorTransformBuf[1] = 0f;
            cursorTransformBuf[2] = 1f;
            cursorTransformBuf[3] = 1f;
            if (host.getImeCursorTransform(cursorTransformBuf)) {
                if (vw > 0 && vh > 0) {
                    anchor = ImePolicyLogic.computeCursorAnchorRect(
                        imeCurX, imeCurY, imeCurW, imeCurH,
                        cursorTransformBuf[0], cursorTransformBuf[1],
                        cursorTransformBuf[2], cursorTransformBuf[3],
                        vw, vh, density);
                }
                curBox = ImePolicyLogic.computeMappedCursorBox(
                    imeCurX, imeCurY, imeCurW, imeCurH,
                    cursorTransformBuf[0], cursorTransformBuf[1],
                    cursorTransformBuf[2], cursorTransformBuf[3],
                    density);
                if (curBox != null) {
                    tapZone = ImePolicyLogic.computeTapNearCursorBox(
                        curBox.left, curBox.top,
                        Math.max(0f, imeCurW * cursorTransformBuf[2]),
                        Math.max(0f, imeCurH * cursorTransformBuf[3]),
                        density);
                }
            }
        }
        int compLen = activeIc != null ? activeIc.composingLength() : 0;
        int effApi = ImePlatformAdapter.effectiveApiLevel(host.getHostActivity());
        int flags = 0;
        if (hasWindowFocus()) flags |= ImePolicyLogic.DBG_FLAG_WIN_FOCUS;
        if (targetV != null && targetV.hasFocus()) flags |= ImePolicyLogic.DBG_FLAG_VIEW_FOCUS;
        if (activeIc != null) flags |= ImePolicyLogic.DBG_FLAG_IC_OPEN;
        InputMethodManager imm = getImm();
        if (isImmActiveOnTarget()) flags |= ImePolicyLogic.DBG_FLAG_IMM_ACTIVE;
        if (imm != null) {
            try {
                if (imm.isAcceptingText()) flags |= ImePolicyLogic.DBG_FLAG_IMM_ACCEPTING;
                if (imm.isFullscreenMode()) flags |= ImePolicyLogic.DBG_FLAG_IMM_FULLSCREEN;
            } catch (Throwable ignored) {}
        }
        if (imeInputActive) flags |= ImePolicyLogic.DBG_FLAG_IME_INPUT_ACTIVE;
        if (wlDisablePending) flags |= ImePolicyLogic.DBG_FLAG_WL_DIS_PENDING;
        if (bindingDirty) flags |= ImePolicyLogic.DBG_FLAG_BINDING_DIRTY;
        if (pendingPlatformSync) flags |= ImePolicyLogic.DBG_FLAG_PEND_SYNC;
        if (pendingPlatformHide) flags |= ImePolicyLogic.DBG_FLAG_PEND_HIDE;
        if (guestFocusPreservedWhileUnfocused) flags |= ImePolicyLogic.DBG_FLAG_KEEP_FOCUS;
        if (hadWaylandEditorBeforeFocusLoss) flags |= ImePolicyLogic.DBG_FLAG_MEM_EDITOR;
        if (provisionalWlBind) flags |= ImePolicyLogic.DBG_FLAG_PROVISIONAL;
        if (activeIc != null && activeIc.hasSentPreedit()) flags |= ImePolicyLogic.DBG_FLAG_SENT_PREEDIT;
        if (imeDeferredRestartPending) flags |= ImePolicyLogic.DBG_FLAG_DEF_RESTART;
        if (activeIc != null && activeIc.hasPendingRestartAfterBatch()) flags |= ImePolicyLogic.DBG_FLAG_PEND_BATCH_RST;

        if (cachedImeLabelWithSubtype.isEmpty()) {
            cachedImeLabelWithSubtype = ImePlatformAdapter.resolveCurrentImeWithSubtype(host.getHostActivity());
        }
        int imeBottomPx = ImePlatformAdapter.getImeInsetsBottomPx(rootView());
        String eiSummary = activeIc != null
            ? ImePolicyLogic.formatEditorInfoSummary(lastEditorInputType, lastEditorImeOptions)
            : "";
        String compPrev = activeIc != null
            ? ImePolicyLogic.sanitizeDebugPreview(activeIc.composingText(), 16)
            : "";
        int supLen = activeIc != null ? activeIc.suppressedComposingLength() : 0;
        int batchD = activeIc != null ? activeIc.batchDepth() : 0;
        return new ImePolicyLogic.ImeDebugSnapshot(
            winId(), target, currentAutoLevel, currentEffectiveLevel,
            userOverride, currentBinding, currentSoftUi,
            hwKbd, effCfg, imeInsetsVisible, compLen,
            surr.length(), surr.getCursor(), surr.getAnchor(),
            cursorMonitorActive, hasImeCursor && wlEnabled,
            imeCurX, imeCurY, imeCurW, imeCurH,
            anchor, curBox, tapZone, effApi,
            flags, imeSeq, imeHint, imePurpose,
            imeBottomPx, cachedImeLabelWithSubtype, eiSummary,
            compPrev, supLen, batchD, getActiveVirtualModMask(),
            formatDebugEventTrail());
    }

    private void emitCursorAnchorInfo(boolean force) {
        if (!isHostAlive() || !hasImeCursor || !wlEnabled || !host.supportsCursorAnchorReporting()) {
            return;
        }
        View target = targetView();
        InputMethodManager imm = getImm();
        if (target == null || imm == null || !target.isAttachedToWindow()) return;
        int vw = target.getWidth(), vh = target.getHeight();
        if (vw <= 0 || vh <= 0) return;
        cursorTransformBuf[0] = 0f;
        cursorTransformBuf[1] = 0f;
        cursorTransformBuf[2] = 1f;
        cursorTransformBuf[3] = 1f;
        if (!host.getImeCursorTransform(cursorTransformBuf)) return;

        ImePolicyLogic.CursorAnchorRect rect = ImePolicyLogic.computeCursorAnchorRect(
            imeCurX, imeCurY, imeCurW, imeCurH,
            cursorTransformBuf[0], cursorTransformBuf[1], cursorTransformBuf[2], cursorTransformBuf[3],
            vw, vh, host.getImeCursorDensity());
        if (rect == null) return;

        target.getLocationOnScreen(cursorLocBuf);
        int selStart = surr.hasSurrounding() ? Math.min(surr.getCursor(), surr.getAnchor()) : 0;
        int selEnd = surr.hasSurrounding() ? Math.max(surr.getCursor(), surr.getAnchor()) : 0;
        if (!force && hasLastCursorAnchor
                && lastAnchorX == rect.x && lastAnchorTop == rect.top && lastAnchorBottom == rect.bottom
                && lastAnchorLocX == cursorLocBuf[0] && lastAnchorLocY == cursorLocBuf[1]
                && lastAnchorSelS == selStart && lastAnchorSelE == selEnd
                && lastAnchorVisible == rect.visible) {
            return;
        }
        hasLastCursorAnchor = true;
        lastAnchorX = rect.x;
        lastAnchorTop = rect.top;
        lastAnchorBottom = rect.bottom;
        lastAnchorLocX = cursorLocBuf[0];
        lastAnchorLocY = cursorLocBuf[1];
        lastAnchorSelS = selStart;
        lastAnchorSelE = selEnd;
        lastAnchorVisible = rect.visible;

        cursorMatrix.setTranslate(cursorLocBuf[0], cursorLocBuf[1]);
        CursorAnchorInfo.Builder b = new CursorAnchorInfo.Builder();
        b.setMatrix(cursorMatrix);
        b.setSelectionRange(selStart, selEnd);
        int flags = rect.visible
            ? CursorAnchorInfo.FLAG_HAS_VISIBLE_REGION
            : CursorAnchorInfo.FLAG_HAS_INVISIBLE_REGION;
        b.setInsertionMarkerLocation(rect.x, rect.top, rect.baseline, rect.bottom, flags);
        if (Build.VERSION.SDK_INT >= 33
                && ImePlatformAdapter.effectiveApiLevel(host.getHostActivity()) >= 33) {
            RectF bounds = new RectF(0f, 0f, vw, vh);
            b.setEditorBoundsInfo(new EditorBoundsInfo.Builder()
                .setEditorBounds(bounds)
                .setHandwritingBounds(bounds)
                .build());
        }
        imm.updateCursorAnchorInfo(target, b.build());
    }

    public void maybeReshowImeAfterTap(int popupId, float tapDownX, float tapDownY, long tapDownTime,
                                       boolean tapMoved, boolean tapWasModalPopupOpen, int tapDownImeSeq,
                                       MotionEvent ev) {
        if (ev == null) return;
        maybeReshowImeAfterTap(popupId, tapDownX, tapDownY, tapDownTime,
            tapMoved, tapWasModalPopupOpen, tapDownImeSeq, ev.getEventTime());
    }

    /**
     * Feeds a finished tap on guest content into the IME state machine. After the client has
     * had {@link #TAP_SETTLE_MS} to answer the tap, it is classified by
     * {@link ImePolicyLogic#isEditTap}; an edit tap is then dispatched as an FSM event
     * ({@link #dispatchEditTap}) whose effect depends only on the configured auto-show threshold.
     */
    public void maybeReshowImeAfterTap(int popupId, float tapDownX, float tapDownY, long tapDownTime,
                                       boolean tapMoved, boolean tapWasModalPopupOpen, int tapDownImeSeq,
                                       long tapUpTime) {
        View target = targetView();
        touchSinceDisableHide = true;
        if (popupId == 0 && !tapMoved) {
            hasTapAnchor = true;
            tapAnchorX = tapDownX;
            tapAnchorY = tapDownY;
            host.onImeCursorRectChanged();
        }
        if (provisionalWlBind && target != null) {
            target.removeCallbacks(provisionalValidateTask);
            target.postDelayed(provisionalValidateTask, TAP_SETTLE_MS);
        }
        if (popupId != 0 || tapMoved || tapWasModalPopupOpen || target == null
            || (tapUpTime - tapDownTime) >= longPressTimeoutMs) {
            return;
        }
        boolean editorActive = isWaylandEditorSettled();
        if (!editorActive) {
            /* The tap may be focusing an editor right now. If a fresh enable shows the keyboard
             * by itself under the current policy, there is nothing left for the tap to do. */
            ImePolicyLogic.ImeLevel freshLevel = ImePolicyLogic.computeAutoLevel(
                ImePolicyLogic.GuestTarget.WL_TEXT_ACTIVE,
                isHardKeyboardActive(hostConfig()), resolveEffectiveConfig());
            if (freshLevel == ImePolicyLogic.ImeLevel.SHOW) return;
        } else if (ImePolicyLogic.isEditTap(true, false, false, canLocateImeCursor(), imePurpose == 13)) {
            /* Nothing to wait for: the client gives us no way to locate its caret. */
            dispatchEditTap();
            return;
        }
        final float tx = tapDownX, ty = tapDownY;
        final int seq = tapDownImeSeq, tok = ++imeReshowToken;
        target.postDelayed(() -> {
            if (tok != imeReshowToken || !isHostAlive() || !hasWindowFocus() || host.hasModalPopup()) return;
            if (ImePolicyLogic.isEditTap(isWaylandEditorSettled(), imeSeq != seq,
                    isTapNearImeCursor(tx, ty), canLocateImeCursor(), imePurpose == 13)) {
                dispatchEditTap();
            }
        }, TAP_SETTLE_MS);
    }

    private boolean isWaylandEditorSettled() {
        return wlEnabled && !wlDisablePending && !wlSuppressAuto;
    }

    private boolean canLocateImeCursor() {
        return surr.hasSurrounding() || hasImeCursor;
    }

    private boolean isTapNearImeCursor(float tx, float ty) {
        if (!hasImeCursor) return false;
        cursorTransformBuf[0] = 0f;
        cursorTransformBuf[1] = 0f;
        cursorTransformBuf[2] = 1f;
        cursorTransformBuf[3] = 1f;
        if (!host.getImeCursorTransform(cursorTransformBuf)) return false;
        int mappedX = Math.round(cursorTransformBuf[0] + imeCurX * cursorTransformBuf[2]);
        int mappedY = Math.round(cursorTransformBuf[1] + imeCurY * cursorTransformBuf[3]);
        int mappedW = Math.round(imeCurW * cursorTransformBuf[2]);
        int mappedH = Math.round(imeCurH * cursorTransformBuf[3]);
        return ImePolicyLogic.isTapNearImeCursor(
            tx, ty, mappedX, mappedY, mappedW, mappedH, host.getImeCursorDensity());
    }

    /** FSM event: the user tapped inside the active editor (a show request weaker than host triggers). */
    private void dispatchEditTap() {
        Configuration cfg = hostConfig();
        ImePolicyLogic.GuestTarget target = computeGuestTarget();
        boolean hwKbd = isHardKeyboardActive(cfg);
        ImePolicyLogic.EffectiveImeConfig effCfg = resolveEffectiveConfig();
        boolean curVis = ImePlatformAdapter.isImeInsetsVisible(rootView(), imeInsetsVisible);
        imeInsetsVisible = curVis;
        if (!ImePolicyLogic.shouldShowOnEditTap(userOverride, target, hwKbd, effCfg, curVis)) return;
        userOverride = ImePolicyLogic.nextOverrideOnEditTap(userOverride, target, hwKbd, effCfg, curVis);
        recordDebugEvent("editTap");
        reconcile(cfg, true, false, false);
    }
}
