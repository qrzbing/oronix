package today.honkai.oronix.input;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Build;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.inputmethod.CursorAnchorInfo;
import android.view.inputmethod.EditorBoundsInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.x11.X11ImeBridge;

/**
 * Coordinates zwp_text_input_v3 lifecycle, manual soft-IME override, X11 hardware-keyboard
 * composing binding, and tap-to-reshow heuristics using WaylandInputConnection,
 * FloatingImeButton, and HardwareKeyboardObserver.
 */
public final class WaylandImeController implements WaylandInputConnection.Host {
    private static final long IME_DISABLE_DEBOUNCE_MS = 150L;
    private static final long IME_SHOW_VERIFY_MS = 450L;
    private static final long IME_MANUAL_GRACE_MS = 500L;
    private static final long IME_LOCKED_MOD_RESTART_DEBOUNCE_MS = 250L;

    private final WaylandImeHost host;
    private final WaylandInputConnection.SurroundingState surr = new WaylandInputConnection.SurroundingState();
    private final WaylandInputConnection.TextRouter textRouter = new WaylandInputConnection.TextRouter();
    private final HardwareKeyboardObserver hwKbdObserver;
    private FloatingImeButton kbdBtn;
    private WaylandInputConnection activeIc;

    private boolean imeEnabled, imeManual, imeHwX11, imeSuppressAuto;
    private boolean imeWantShow, imeWasVisible, imeInputDirty, imeDisablePending, imeManualOverride;
    private boolean imeDeferredRestartPending, imeDeferredRestartDelayed;
    private String lastHwKbdImeWinMode = ImePolicyLogic.HW_KBD_IME_WIN_OFF;
    private long imeLastManualShowMs;
    private int imeHint, imePurpose;
    private boolean hasImeCursor;
    private int imeCurX, imeCurY, imeCurW, imeCurH;
    private boolean cursorMonitorActive;
    private boolean hasLastCursorAnchor;
    private float lastAnchorX, lastAnchorTop, lastAnchorBottom;
    private int lastAnchorLocX, lastAnchorLocY, lastAnchorSelS, lastAnchorSelE;
    private boolean lastAnchorVisible;
    private final float[] cursorTransformBuf = new float[4];
    private final int[] cursorLocBuf = new int[2];
    private final Matrix cursorMatrix = new Matrix();
    private int imeSeq, imeReshowToken;
    private int kbdDragSlopSq = 1200;
    private long longPressTimeoutMs = 400L;

    private final Runnable imeDisableTask = this::commitImeDisable;
    private final Runnable imeShowVerifyTask = this::verifyImeShown;
    private final Runnable imeDeferredRestartTask = this::runDeferredRestartInput;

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
    @Override public boolean isWaylandImeEnabled() { return imeEnabled; }
    @Override public int getActiveVirtualModMask() { return host.getActiveVirtualModMask(); }
    @Override public void sendSyntheticKey(int evdev, boolean shift) {
        int wid = getWinId();
        if (wid <= 0 || evdev <= 0) return;
        if (!imeEnabled && X11ImeBridge.isBusy() && X11ImeBridge.isX11Window(wid)) {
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
        if (!imeEnabled && X11ImeBridge.isBusy() && X11ImeBridge.isX11Window(wid)) {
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
        if (!imeEnabled && X11ImeBridge.isBusy() && X11ImeBridge.isX11Window(wid)) {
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
            emitCursorAnchorInfo(true);
        }
        return true;
    }

    @Override public void onConnectionClosed(WaylandInputConnection conn) {
        if (activeIc == conn) {
            cancelDeferredRestartInput();
            cursorMonitorActive = false;
            hasLastCursorAnchor = false;
            activeIc = null;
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
        restartInput(target);
    }
    private void restartInput(View target) {
        cancelDeferredRestartInput();
        InputMethodManager imm = getImm();
        if (imm != null && target != null) imm.restartInput(target);
    }
    private boolean isAutoImeDisabled() { int wid = winId(); return wid > 0 && WaylandServer.isWindowAutoImeDisabled(wid); }
    private boolean isHardKeyboardActive(Configuration cfg) { return hwKbdObserver.isHardKeyboardActive(cfg); }
    private boolean isEditorBindingSuppressed(boolean hwKbd) { return hwKbdObserver.isEditorBindingSuppressed(hwKbd, imeManualOverride); }
    private boolean canTapReshowIme() {
        boolean hwKbd = isHardKeyboardActive(hostConfig());
        return ImePolicyLogic.shouldAllowAutoImeWindow(
            hwKbd, isEditorBindingSuppressed(hwKbd),
            host.getHwKbdMode(), host.getHwKbdImeWindowMode());
    }

    public void initViewConfiguration(int kbdDragSlopSq, long longPressTimeoutMs) {
        this.kbdDragSlopSq = kbdDragSlopSq;
        this.longPressTimeoutMs = longPressTimeoutMs;
        if (kbdBtn != null) kbdBtn.setDragSlopSq(kbdDragSlopSq);
        hwKbdObserver.initBaseline(hostConfig());
        lastHwKbdImeWinMode = ImePolicyLogic.normalizeHwKbdImeWindowMode(host.getHwKbdImeWindowMode());
    }

    public int getImeSeq() { return imeSeq; }

    public boolean isHardwareKeyboardActive() {
        return isHardKeyboardActive(hostConfig());
    }

    public boolean isImeComposing() {
        return activeIc != null && activeIc.hasComposing();
    }

    public boolean isTextEditor() {
        return !isEditorBindingSuppressed(isHardKeyboardActive(hostConfig()))
            && (imeEnabled || imeManual || imeHwX11);
    }

    public InputConnection createInputConnection(View target, EditorInfo outAttrs) {
        cancelDeferredRestartInput();
        cursorMonitorActive = false;
        hasLastCursorAnchor = false;
        if (!isTextEditor()) return null;
        boolean x11WithSocket = !imeEnabled && WaylandInputConnection.TextRouter.hasX11BridgeSocket(winId());
        WaylandInputConnection.configureEditorInfo(
            outAttrs, imeEnabled, x11WithSocket, imeHint, imePurpose, surr);
        activeIc = new WaylandInputConnection(target, this, surr);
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
            @Override public void onToggleRequested() { toggleManualIme(); }
        }, kbdDragSlopSq);
        kbdBtn.attachTo(root);
    }

    public void onImeInsetsChanged(boolean imeVis) {
        View target = targetView();
        if (imeVis && target != null) target.removeCallbacks(imeShowVerifyTask);
        if (imeWasVisible && !imeVis) {
            imeWantShow = false;
            boolean wasManualOverride = imeManualOverride;
            imeManualOverride = false;
            boolean needRestart = false, clearedManual = false;
            if (imeManual && !imeEnabled) {
                imeManual = false;
                clearedManual = true;
                if (!imeHwX11 && activeIc != null) activeIc.resetLocal();
                needRestart = true;
            }
            Configuration cfg = hostConfig();
            if (isEditorBindingSuppressed(isHardKeyboardActive(cfg)) && (wasManualOverride || activeIc != null)) {
                if (imeEnabled) imeInputDirty = true;
                needRestart = true;
                hwKbdObserver.recordSuppressBind(true);
            }
            if (needRestart) restartInput(target);
            if (clearedManual) syncHwX11Ime(cfg);
        }
        imeWasVisible = imeVis;
    }

    public void onConfigurationChanged(Configuration newConfig) {
        hwKbdObserver.refreshCache();
        syncHardwareKeyboardPolicy(newConfig);
    }

    public void onWindowFocusGainedPost() {
        Configuration cfg = hostConfig();
        syncHardwareKeyboardPolicy(cfg);
        boolean hwKbd = isHardKeyboardActive(cfg);
        boolean suppressBind = isEditorBindingSuppressed(hwKbd);
        if ((imeEnabled || imeManual) && imeWantShow
                && (imeManualOverride || ImePolicyLogic.shouldAllowAutoImeWindow(
                    hwKbd, suppressBind, host.getHwKbdMode(), host.getHwKbdImeWindowMode()))) {
            showIme(imeManualOverride);
        }
    }

    public void onResume() {
        hwKbdObserver.register();
        hwKbdObserver.refreshCache();
        syncHardwareKeyboardPolicy(hostConfig());
    }

    public void syncHardwareKeyboardPolicy() {
        hwKbdObserver.refreshCache();
        syncHardwareKeyboardPolicy(hostConfig());
    }

    void syncHardwareKeyboardPolicy(Configuration cfg) {
        boolean hwKbd = isHardKeyboardActive(cfg);
        boolean newlyConnected = hwKbdObserver.consumeNewlyConnected(hwKbd);
        if (newlyConnected) {
            imeManualOverride = false;
            if (imeWantShow || imeWasVisible) { imeWantShow = false; hideIme(); }
        }
        HardwareKeyboardObserver.BindTransition bind =
            hwKbdObserver.evaluateBindTransition(hwKbd, imeManualOverride);
        String curHwKbdMode = host.getHwKbdMode();
        String curImeWinMode = ImePolicyLogic.normalizeHwKbdImeWindowMode(host.getHwKbdImeWindowMode());
        boolean newlyEnabledAutoWin = !ImePolicyLogic.HW_KBD_IME_WIN_AUTO.equals(lastHwKbdImeWinMode)
            && ImePolicyLogic.HW_KBD_IME_WIN_AUTO.equals(curImeWinMode);
        lastHwKbdImeWinMode = curImeWinMode;

        View target = targetView();
        if (bind.suppressBind) {
            if (imeManual) { imeManual = false; imeWantShow = false; }
            if (bind.newlySuppressed || activeIc != null) {
                imeWantShow = false;
                hideIme();
                if (imeEnabled) imeInputDirty = true;
                /* Do not call activeIc.resetLocal() so closeConnection() flushes/clears preedit. */
                if (target != null && target.getWindowToken() != null) restartInput(target);
            }
        } else {
            if (hwKbd && !imeManualOverride && (imeWantShow || imeWasVisible)
                    && !ImePolicyLogic.shouldAllowAutoImeWindow(true, false, curHwKbdMode, curImeWinMode)) {
                imeWantShow = false;
                hideIme();
            }
            if (!imeEnabled || (!imeInputDirty && activeIc != null)) {
                hwKbdObserver.clearPendingUnsuppressFlush();
            } else if (!imeSuppressAuto && (hwKbd || hwKbdObserver.isPendingUnsuppressFlush())
                    && target != null && target.getWindowToken() != null && hasWindowFocus()) {
                if (!target.hasFocus()) target.requestFocus();
                imeInputDirty = false;
                hwKbdObserver.clearPendingUnsuppressFlush();
                restartInput(target);
            }
            if ((newlyEnabledAutoWin || bind.newlyUnsuppressed) && !newlyConnected && hwKbd && imeEnabled
                    && !imeWantShow && !imeWasVisible
                    && ImePolicyLogic.shouldAutoShowSoftIme(
                        isAutoImeDisabled(), imeSuppressAuto, true, false,
                        curHwKbdMode, curImeWinMode)) {
                imeWantShow = true;
                if (hasWindowFocus()) showIme(false);
            }
        }
        syncHwX11Ime(cfg);
        syncManualImeButton(cfg);
    }

    public void onPause() {
        hwKbdObserver.unregister();
        imeReshowToken++;
        cancelDeferredRestartInput();
        View target = targetView();
        if (target != null) target.removeCallbacks(imeShowVerifyTask);
        boolean wasManualOverride = imeManualOverride;
        imeManualOverride = false;
        if (imeManual) {
            setManualIme(false);
        } else if (wasManualOverride && isEditorBindingSuppressed(isHardKeyboardActive(hostConfig()))) {
            suppressBindingAndRestart(target, true);
            syncManualImeButton();
        }
    }

    public void onDestroy() {
        hwKbdObserver.unregister();
        imeReshowToken++;
        cancelPendingImeDisable();
        cancelDeferredRestartInput();
        View target = targetView();
        if (target != null) target.removeCallbacks(imeShowVerifyTask);
        imeManualOverride = false;
    }

    public void onActiveWindowChanged(int newWinId, int cachedState, int cachedHint,
                               int cachedPurpose, boolean cachedSuppressAuto) {
        cancelPendingImeDisable();
        cancelDeferredRestartInput();
        View target = targetView();
        if (target != null) target.removeCallbacks(imeShowVerifyTask);
        imeReshowToken++;

        boolean hadIc = activeIc != null;
        boolean wasActive = imeWasVisible || imeWantShow;
        resetImeFields(true);
        imeHint = 0;
        imePurpose = 0;
        imeCurX = imeCurY = imeCurW = imeCurH = 0;
        imeSeq++;

        Configuration cfg = hostConfig();
        boolean hwKbd = isHardKeyboardActive(cfg);
        boolean suppressBind = isEditorBindingSuppressed(hwKbd);
        hwKbdObserver.recordPolicy(hwKbd, suppressBind);
        lastHwKbdImeWinMode = ImePolicyLogic.normalizeHwKbdImeWindowMode(host.getHwKbdImeWindowMode());

        if (newWinId > 0 && cachedState != 0) {
            boolean willAutoShow = ImePolicyLogic.shouldAutoShowSoftIme(
                WaylandServer.isWindowAutoImeDisabled(newWinId), cachedSuppressAuto, hwKbd, suppressBind,
                host.getHwKbdMode(), host.getHwKbdImeWindowMode());
            if (!willAutoShow && wasActive) hideIme();
            onImeState(cachedState, cachedHint, cachedPurpose, cachedSuppressAuto);
        } else {
            if (wasActive) hideIme();
            if (hadIc) restartInput(target);
            syncHwX11Ime(cfg);
            syncManualImeButton(cfg);
        }
    }

    private void resetImeFields(boolean clearHwX11) {
        cancelDeferredRestartInput();
        if (activeIc != null) activeIc.resetLocal();
        imeEnabled = false;
        imeManual = false;
        imeManualOverride = false;
        if (clearHwX11) imeHwX11 = false;
        imeSuppressAuto = false;
        imeWantShow = false;
        imeInputDirty = false;
        hwKbdObserver.clearPendingUnsuppressFlush();
        hasImeCursor = false;
        cursorMonitorActive = false;
        hasLastCursorAnchor = false;
        surr.clear();
    }

    private void suppressBindingAndRestart(View target, boolean hideSoft) {
        if (hideSoft) { imeWantShow = false; hideIme(); }
        /* Do not call activeIc.resetLocal() so closeConnection() flushes/clears preedit. */
        restartInput(target);
        if (imeEnabled) imeInputDirty = true;
        hwKbdObserver.recordSuppressBind(true);
    }

    private boolean showIme(boolean userInitiated) {
        View target = targetView();
        if (target == null || (!imeEnabled && !imeManual) || !isHostAlive()) return false;
        boolean hwKbd = isHardKeyboardActive(hostConfig());
        boolean suppressBind = isEditorBindingSuppressed(hwKbd);
        if (suppressBind
                || (!userInitiated && !ImePolicyLogic.shouldAllowAutoImeWindow(
                    hwKbd, false, host.getHwKbdMode(), host.getHwKbdImeWindowMode()))) {
            return false;
        }
        if (!target.hasFocus()) target.requestFocus();
        InputMethodManager imm = getImm();
        if (imm != null && (imeInputDirty || activeIc == null)) {
            imeInputDirty = false;
            cancelDeferredRestartInput();
            imm.restartInput(target);
        }
        boolean ok = imm != null && imm.showSoftInput(target, 0);
        if (!ok && Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController wic = target.getWindowInsetsController();
            if (wic != null) { wic.show(WindowInsets.Type.ime()); ok = true; }
        }
        if (ok && Build.VERSION.SDK_INT >= 30) {
            target.removeCallbacks(imeShowVerifyTask);
            target.postDelayed(imeShowVerifyTask, IME_SHOW_VERIFY_MS);
        }
        return ok;
    }

    private void verifyImeShown() {
        View root = rootView();
        if (Build.VERSION.SDK_INT < 30 || root == null || !isHostAlive()) return;
        WindowInsets rw = root.getRootWindowInsets();
        boolean vis = rw != null && rw.isVisible(WindowInsets.Type.ime());
        imeWasVisible = vis;
        if (!vis && imeWantShow) {
            imeWantShow = false;
            Configuration cfg = hostConfig();
            boolean hwKbd = isHardKeyboardActive(cfg);
            if (!(imeManualOverride
                    && ImePolicyLogic.shouldKeepManualOverrideWhenImeHidden(hwKbd, host.getHwKbdMode()))) {
                imeManualOverride = false;
                if (imeManual && !imeEnabled) {
                    imeManual = false;
                    if (!imeHwX11 && activeIc != null) activeIc.resetLocal();
                    restartInput(targetView());
                    syncHwX11Ime(cfg);
                }
            }
            syncManualImeButton(cfg);
        }
    }

    private void hideIme() {
        View target = targetView();
        if (target == null) return;
        target.removeCallbacks(imeShowVerifyTask);
        InputMethodManager imm = getImm();
        if (imm != null && target.getWindowToken() != null) {
            imm.hideSoftInputFromWindow(target.getWindowToken(), 0);
        }
    }

    public void syncHwX11Ime(Configuration cfg) {
        int wid = winId();
        boolean hwKbd = isHardKeyboardActive(cfg);
        boolean suppressBind = isEditorBindingSuppressed(hwKbd);
        boolean isX11 = WaylandInputConnection.TextRouter.isX11Window(wid);
        boolean hasX11Sock = isX11 && !WaylandInputConnection.TextRouter.candidateX11Sockets(wid).isEmpty();
        boolean want = !suppressBind && !(imeManual && imeManualOverride)
            && ImePolicyLogic.shouldBindHwX11Ime(
                wid > 0, hwKbd, imeEnabled,
                wid > 0 && WaylandServer.hasTextInput(wid), isX11, hasX11Sock);
        boolean changed = want != imeHwX11;
        imeHwX11 = want;
        if (want && imeManual) { imeManual = false; imeWantShow = false; }
        if (changed && !want && !imeEnabled && !imeManual && activeIc != null) activeIc.resetLocal();
        View target = targetView();
        if (target != null && target.getWindowToken() != null
                && (changed || (want && activeIc == null && hasWindowFocus()))) {
            if (want && !target.hasFocus()) target.requestFocus();
            restartInput(target);
        }
    }

    public void syncManualImeButton() { syncManualImeButton(hostConfig()); }

    void syncManualImeButton(Configuration cfg) {
        int wid = winId();
        boolean hwKbd = isHardKeyboardActive(cfg);
        boolean suppressBind = isEditorBindingSuppressed(hwKbd);
        boolean autoDisabled = isAutoImeDisabled();
        boolean hasTextInput = wid > 0 && WaylandServer.hasTextInput(wid);
        boolean show = ImePolicyLogic.shouldShowFloatingImeButton(
            wid > 0, hwKbd, suppressBind, host.getHwKbdMode(), host.getHwKbdImeWindowMode(),
            autoDisabled, imeEnabled, imeManual, hasTextInput, imeHwX11);
        boolean active = wid > 0 && (imeEnabled ? (imeWasVisible || imeWantShow || imeManualOverride) : imeManual);
        host.onImeButtonStateChanged(show, active, imeEnabled, autoDisabled);
        if (kbdBtn != null) kbdBtn.syncState(show, active, autoDisabled);
    }

    public void toggleManualIme() {
        if (winId() <= 0 || !isHostAlive()) return;
        if (imeEnabled) {
            if (imeWasVisible || imeWantShow || imeManualOverride) {
                imeManualOverride = false;
                imeWantShow = false;
                hideIme();
                if (isEditorBindingSuppressed(isHardKeyboardActive(hostConfig()))) {
                    suppressBindingAndRestart(targetView(), false);
                }
            } else {
                imeManualOverride = true;
                imeLastManualShowMs = SystemClock.uptimeMillis();
                imeWantShow = true;
                imeInputDirty = true;
                hwKbdObserver.recordSuppressBind(false);
                if (!showIme(true)) {
                    imeWantShow = false;
                    if (!ImePolicyLogic.shouldKeepManualOverrideWhenImeHidden(
                            isHardKeyboardActive(hostConfig()), host.getHwKbdMode())) {
                        imeManualOverride = false;
                    }
                }
            }
            syncManualImeButton();
        } else {
            boolean next = !imeManual;
            imeManualOverride = next;
            setManualIme(next);
        }
    }

    private void setManualIme(boolean on) {
        if (on && (imeEnabled || !isHostAlive() || winId() <= 0)) return;
        if (imeManual == on) { if (on) showIme(true); return; }
        imeManual = on;
        imeWantShow = on;
        if (!on) imeManualOverride = false;
        else imeLastManualShowMs = SystemClock.uptimeMillis();
        if (activeIc != null) activeIc.resetLocal();
        imeInputDirty = false;
        Configuration cfg = hostConfig();
        boolean hwKbd = isHardKeyboardActive(cfg);
        hwKbdObserver.recordSuppressBind(isEditorBindingSuppressed(hwKbd));
        View target = targetView();
        if (target != null) {
            target.removeCallbacks(imeShowVerifyTask);
            if (on && !target.hasFocus()) target.requestFocus();
            restartInput(target);
        }
        if (on) {
            if (!showIme(true)) {
                if (imeManualOverride
                        && ImePolicyLogic.shouldKeepManualOverrideWhenImeHidden(hwKbd, host.getHwKbdMode())) {
                    imeWantShow = false;
                } else {
                    imeManual = false;
                    imeWantShow = false;
                    imeManualOverride = false;
                    hwKbdObserver.recordSuppressBind(isEditorBindingSuppressed(hwKbd));
                    restartInput(target);
                    syncHwX11Ime(cfg);
                }
            }
        } else {
            hideIme();
            syncHwX11Ime(cfg);
        }
        syncManualImeButton(cfg);
    }

    private void cancelPendingImeDisable() {
        imeDisablePending = false;
        View target = targetView();
        if (target != null) target.removeCallbacks(imeDisableTask);
    }

    private void commitImeDisable() {
        imeDisablePending = false;
        if (!imeEnabled) return;
        boolean wasActive = imeWasVisible || imeWantShow;
        boolean hadIc = activeIc != null;
        if (imeWantShow && (SystemClock.uptimeMillis() - imeLastManualShowMs) < IME_MANUAL_GRACE_MS) {
            imeEnabled = false;
            imeManual = true;
            imeSuppressAuto = false;
            hasImeCursor = false;
            surr.clear();
            if (activeIc != null) activeIc.resetLocal();
            imeInputDirty = true;
            if (hasWindowFocus()) showIme(imeManualOverride);
            syncManualImeButton();
            return;
        }
        resetImeFields(false);
        if (wasActive) hideIme();
        Configuration cfg = hostConfig();
        boolean hwKbd = isHardKeyboardActive(cfg);
        hwKbdObserver.recordPolicy(hwKbd, isEditorBindingSuppressed(hwKbd));
        if (hadIc) restartInput(targetView());
        syncHwX11Ime(cfg);
        syncManualImeButton(cfg);
    }

    public void onImeState(int state, int hint, int purpose, boolean suppressAuto) {
        View target = targetView();
        if (state == 0) {
            if (!imeEnabled) { cancelPendingImeDisable(); return; }
            imeDisablePending = true;
            if (target != null) {
                target.removeCallbacks(imeDisableTask);
                target.postDelayed(imeDisableTask, IME_DISABLE_DEBOUNCE_MS);
            } else {
                commitImeDisable();
            }
            return;
        }
        boolean fromDebounce = imeDisablePending;
        cancelPendingImeDisable();
        boolean wasEnabled = imeEnabled, wasManual = imeManual, wasHwX11 = imeHwX11;
        Configuration cfg = hostConfig();
        boolean hwKbd = isHardKeyboardActive(cfg);
        if (!(wasEnabled || wasManual)) imeManualOverride = false;
        boolean suppressBind = isEditorBindingSuppressed(hwKbd);
        hwKbdObserver.recordPolicy(hwKbd, suppressBind);
        boolean restart = !wasEnabled || wasManual || wasHwX11 || fromDebounce
            || state == 2 || imeHint != hint || imePurpose != purpose;
        boolean autoShow = ImePolicyLogic.shouldAutoShowSoftIme(
            isAutoImeDisabled(), suppressAuto, hwKbd, suppressBind,
            host.getHwKbdMode(), host.getHwKbdImeWindowMode());
        imeSeq++;
        imeEnabled = true;
        imeManual = false;
        imeHwX11 = false;
        imeSuppressAuto = suppressAuto;
        if (autoShow) {
            imeWantShow = true;
        } else if ((suppressAuto || suppressBind) && (imeWasVisible || imeWantShow)) {
            imeWantShow = false;
            hideIme();
        }
        if (!fromDebounce && !wasEnabled) hasImeCursor = false;
        imeHint = hint;
        imePurpose = purpose;
        surr.clear();
        if (suppressBind) {
            imeInputDirty = true;
            if (activeIc != null) {
                InputMethodManager imm = getImm();
                if (target != null && imm != null) {
                    cancelDeferredRestartInput();
                    imm.restartInput(target);
                } else {
                    activeIc.resetLocal();
                }
            }
        } else {
            if (activeIc != null) activeIc.resetLocal();
            if (restart) {
                if (target != null && (autoShow || imeWasVisible || imeWantShow || (hwKbd && !suppressAuto))) {
                    imeInputDirty = false;
                    hwKbdObserver.clearPendingUnsuppressFlush();
                    restartInput(target);
                } else {
                    imeInputDirty = true;
                }
            }
        }
        syncManualImeButton(cfg);
        if (hasWindowFocus()) {
            if (autoShow) showIme(false);
            else if (imeWantShow && imeManualOverride && !suppressBind) showIme(true);
        }
    }

    public void onImeSurrounding(byte[] utf8, int cursorByte, int anchorByte, int cause) {
        surr.updateFromUtf8(utf8, cursorByte, anchorByte);
        View target = targetView();
        Configuration cfg = hostConfig();
        boolean hwKbd = isHardKeyboardActive(cfg);
        boolean suppressBind = isEditorBindingSuppressed(hwKbd);
        if (imeSuppressAuto && imeEnabled) {
            imeSuppressAuto = false;
            boolean autoShow = ImePolicyLogic.shouldAutoShowSoftIme(
                isAutoImeDisabled(), false, hwKbd, suppressBind,
                host.getHwKbdMode(), host.getHwKbdImeWindowMode());
            if (autoShow && hasWindowFocus() && !imeWantShow) {
                imeWantShow = true;
                showIme(false);
                syncManualImeButton(cfg);
            } else if (hwKbd && !suppressBind && imeInputDirty && target != null) {
                imeInputDirty = false;
                hwKbdObserver.clearPendingUnsuppressFlush();
                restartInput(target);
            }
        }
        if (cause == 1 && imeEnabled && target != null) {
            imeSeq++;
            if (suppressBind) return;
            InputMethodManager imm = getImm();
            if (imm == null) return;
            if (activeIc != null && activeIc.hasSuppressedComposing()) {
                if (host.getActiveVirtualModMask() != 0 || activeIc.isInBatchEdit()) {
                    return;
                }
                activeIc.clearSuppressedComposing();
                restartInput(target);
            } else if (activeIc != null && activeIc.hasComposing()) {
                activeIc.resetLocal();
                cancelDeferredRestartInput();
                imm.restartInput(target);
            } else {
                imm.updateSelection(target, surr.getCursor(), surr.getAnchor(), -1, -1);
                if (cursorMonitorActive && hasImeCursor) emitCursorAnchorInfo(false);
            }
        }
    }

    public void onImeCursor(int x, int y, int w, int h) {
        hasImeCursor = true;
        imeCurX = x; imeCurY = y; imeCurW = w; imeCurH = h;
        if (cursorMonitorActive) emitCursorAnchorInfo(false);
    }

    /** Re-emits CursorAnchorInfo after the host surface or focused desktop window moves/resizes. */
    public void notifyCursorAnchorViewportChanged() {
        if (cursorMonitorActive && hasImeCursor) emitCursorAnchorInfo(false);
    }

    private void emitCursorAnchorInfo(boolean force) {
        if (!isHostAlive() || !hasImeCursor || !imeEnabled || !host.supportsCursorAnchorReporting()) {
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
        if (Build.VERSION.SDK_INT >= 33) {
            RectF bounds = new RectF(0f, 0f, vw, vh);
            b.setEditorBoundsInfo(new EditorBoundsInfo.Builder()
                .setEditorBounds(bounds)
                .setHandwritingBounds(bounds)
                .build());
        }
        imm.updateCursorAnchorInfo(target, b.build());
    }

    public void maybeReshowImeAfterTap(int popupId, float tapDownX, float tapDownY, long tapDownTime,
                                boolean tapMoved, boolean tapWasPopupOpen, int tapDownImeSeq,
                                MotionEvent ev) {
        if (ev == null) return;
        maybeReshowImeAfterTap(popupId, tapDownX, tapDownY, tapDownTime,
            tapMoved, tapWasPopupOpen, tapDownImeSeq, ev.getEventTime());
    }

    public void maybeReshowImeAfterTap(int popupId, float tapDownX, float tapDownY, long tapDownTime,
                                boolean tapMoved, boolean tapWasPopupOpen, int tapDownImeSeq,
                                long tapUpTime) {
        View target = targetView();
        if (popupId != 0 || tapMoved || tapWasPopupOpen || target == null
            || (tapUpTime - tapDownTime) >= longPressTimeoutMs
            || !canTapReshowIme()) {
            return;
        }
        boolean autoDisabled = isAutoImeDisabled();
        if (!autoDisabled && imeEnabled && !imeDisablePending && !imeSuppressAuto
            && (imePurpose == 13 || (!surr.hasSurrounding() && !hasImeCursor))) {
            tryAutoReshowIme();
            return;
        }
        if (!autoDisabled && (!imeEnabled || imeSuppressAuto)) return;
        /* Wait briefly so GUI taps that blur/open popups do not reopen a dismissed IME,
         * and taps on an unfocused text box can receive enable + cursor_rectangle first. */
        final float tx = tapDownX, ty = tapDownY;
        final int seq = tapDownImeSeq, tok = ++imeReshowToken;
        target.postDelayed(() -> {
            if (tok != imeReshowToken || !imeEnabled || imeDisablePending || imeSuppressAuto
                || !hasWindowFocus() || host.hasOpenPopups()
                || !canTapReshowIme()) return;
            boolean near = false;
            if (hasImeCursor) {
                cursorTransformBuf[0] = 0f;
                cursorTransformBuf[1] = 0f;
                cursorTransformBuf[2] = 1f;
                cursorTransformBuf[3] = 1f;
                if (host.getImeCursorTransform(cursorTransformBuf)) {
                    int mappedX = Math.round(cursorTransformBuf[0] + imeCurX * cursorTransformBuf[2]);
                    int mappedY = Math.round(cursorTransformBuf[1] + imeCurY * cursorTransformBuf[3]);
                    int mappedW = Math.round(imeCurW * cursorTransformBuf[2]);
                    int mappedH = Math.round(imeCurH * cursorTransformBuf[3]);
                    near = ImePolicyLogic.isTapNearImeCursor(
                        tx, ty, mappedX, mappedY, mappedW, mappedH, host.getImeCursorDensity());
                }
            }
            if (autoDisabled ? near : (imeSeq != seq || near)) tryAutoReshowIme();
        }, 100L);
    }

    private void tryAutoReshowIme() {
        imeWantShow = true;
        if (!showIme(false)) imeWantShow = false;
        syncManualImeButton();
    }
}
