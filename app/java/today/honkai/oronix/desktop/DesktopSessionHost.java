package today.honkai.oronix.desktop;

import android.app.Activity;
import android.content.Context;
import android.os.Looper;
import android.util.SparseArray;
import android.util.SparseBooleanArray;
import android.util.SparseIntArray;
import android.view.Choreographer;
import android.view.Surface;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.display.SurfaceSinkArbiter;
import today.honkai.oronix.display.SurfaceSinkArbiterLogic;
import today.honkai.oronix.display.WaylandWindowRegistry;
import today.honkai.oronix.input.WaylandKeyHost;

/**
 * Per-instance external Linux WM session host coordinating {@link SurfaceSinkArbiter}
 * ({@code OWNER_LOCAL_DESKTOP}), Stage 1A's native C IPC bridge ({@code WaylandServer.wmIpc*}),
 * {@link DesktopWmSupervisor}, instance-scoped window replay, on-demand 120Hz Choreographer
 * VSync, and Wayland/IME/focus/host-action routing.
 */
public final class DesktopSessionHost implements
        WaylandServer.WmIpcListener,
        WaylandServer.DesktopCallbackListener,
        WaylandWindowRegistry.DesktopHostBridge,
        SurfaceSinkArbiter.OwnerCallbacks,
        DesktopWmSupervisor.Listener,
        Choreographer.FrameCallback,
        Runnable {

    private static final class WinDecoState {
        boolean bound;
        int activeMode;
    }

    final String instanceId;
    final String desktopWm;
    private final DesktopHostActivity act;
    private final DesktopWmSupervisor supervisor;
    private final SparseArray<WinDecoState> decoCache = new SparseArray<>();
    private final SparseBooleanArray hostedWinIds = new SparseBooleanArray();
    private final SparseIntArray popupToWin = new SparseIntArray();

    /* Pure leaf lock for atomic ownerToken handoff across SurfaceSinkArbiter threads. */
    private final Object sinkTokenLock = new Object();
    private volatile long ownerToken = 0L;
    private long arbiterLeaseId = 0L;

    private int canvasW, canvasH;
    private int densityDpi = 160;
    private int refreshMhz = 60000;
    private int safeL, safeT, safeR, safeB, imeBottom;
    private boolean imeVisible;

    int focusedWinId = 0;
    private int imeTargetWinId = 0;
    private boolean paused = true;
    volatile boolean sinkSuspended = false;
    private boolean destroyed = false;
    private boolean bridgeRegistered = false;
    private final AtomicBoolean ipcStarted = new AtomicBoolean(false);
    private boolean wmConnected = false;
    private String wmClientName = "";
    private DesktopWmSupervisor.State lastSupState = DesktopWmSupervisor.State.IDLE;
    private String lastSupDetail = "";

    private boolean frameScheduled = false;
    private volatile boolean clientVsyncRequested = false;
    private int wmKickFrames = 0;
    private final AtomicBoolean vsyncPostPending = new AtomicBoolean(false);

    public DesktopSessionHost(DesktopHostActivity activity, String instanceId, String desktopWm) {
        this.act = activity;
        this.instanceId = instanceId != null ? instanceId : "";
        this.desktopWm = DesktopWmLogic.normalizeDesktopWm(desktopWm);
        Context appCtx = activity.getApplicationContext();
        this.supervisor = new DesktopWmSupervisor(appCtx, this.instanceId, this.desktopWm, this);
        WaylandServer.setWmIpcListener(this);
        WaylandServer.setDesktopCallbackListener(this);
        WaylandWindowRegistry.registerDesktopHost(this);
        this.bridgeRegistered = true;
    }

    int getEffectiveImeWinId() { return imeTargetWinId > 0 ? imeTargetWinId : focusedWinId; }
    boolean isWmConnected() { return !destroyed && wmConnected; }
    boolean hasOpenPopups() { return popupToWin.size() > 0; }
    boolean isSinkOpen() { return ownerToken > 0L; }

    boolean belongsToThisInstance(String winInstId) {
        if (instanceId.isEmpty()) return false;
        if (winInstId != null && !winInstId.isEmpty()) return instanceId.equals(winInstId);
        String sole = LinuxService.soleRunningInstanceId();
        return instanceId.equals(sole) || LinuxService.runningCount() <= 1;
    }

    /* ======================== SINK, ARBITER & IPC LIFECYCLE ======================== */

    private boolean acquireSinkLease() {
        if (destroyed) return false;
        if (arbiterLeaseId > 0L && SurfaceSinkArbiter.getInstance().isActiveLease(arbiterLeaseId)) {
            sinkSuspended = false;
            return true;
        }
        SurfaceSinkArbiterLogic.AcquireResult res = SurfaceSinkArbiter.getInstance().acquire(
            SurfaceSinkArbiterLogic.OWNER_LOCAL_DESKTOP, arbiterLeaseId, true, this);
        if (res.isGranted()) {
            arbiterLeaseId = res.leaseId;
            sinkSuspended = false;
            return true;
        }
        return false;
    }

    boolean openSink(Surface desktopSurface, Surface cursorParentSurface,
                     int width, int height, int dpi, float refreshHz) {
        if (destroyed || desktopSurface == null || !desktopSurface.isValid() || width <= 0 || height <= 0
                || !WaylandServer.isRunning() || !acquireSinkLease()) {
            return false;
        }
        WaylandWindowRegistry.detachAllLocalActivitiesForDesktop(instanceId);
        int fps = Math.max(30, Math.min(240, Math.round(refreshHz > 0f ? refreshHz : 60f)));
        long prevTok;
        synchronized (sinkTokenLock) { prevTok = ownerToken; }
        long tok = WaylandServer.openStreamSinkEx(
            desktopSurface, cursorParentSurface, width, height, fps,
            WaylandServer.SINK_MODE_DESKTOP, prevTok);
        if (tok <= 0L) return false;
        synchronized (sinkTokenLock) { ownerToken = tok; }
        canvasW = width;
        canvasH = height;
        densityDpi = dpi > 0 ? dpi : 160;
        refreshMhz = Math.max(30000, Math.round((refreshHz > 0f ? refreshHz : 60f) * 1000f));
        if (paused) WaylandServer.desktopSetPaused(tok, true);
        startIpcAndSupervisor(tok);
        return true;
    }

    private void startIpcAndSupervisor(long tok) {
        if (destroyed || tok <= 0L) return;
        String hostSockPath = supervisor.getHostSocketPath();
        if (hostSockPath == null || hostSockPath.isEmpty()) {
            lastSupState = DesktopWmSupervisor.State.FAILED;
            lastSupDetail = "instance_not_running";
            act.onWmOverlayState(false, "", lastSupState, lastSupDetail);
            return;
        }
        int outFlags = imeVisible ? DesktopWmLogic.OUT_FLAG_IME_VISIBLE : 0;
        boolean ok = WaylandServer.wmIpcStart(
            tok, hostSockPath, canvasW, canvasH, densityDpi, refreshMhz,
            safeL, safeT, safeR, safeB, imeBottom, outFlags);
        if (!ok) {
            ipcStarted.set(false);
            lastSupState = DesktopWmSupervisor.State.FAILED;
            lastSupDetail = "ipc_bind_failed";
            act.onWmOverlayState(false, "", lastSupState, lastSupDetail);
            return;
        }
        ipcStarted.set(true);
        supervisor.start();
    }

    void resizeSink(int width, int height, int dpi, float refreshHz) {
        if (destroyed || width <= 0 || height <= 0) return;
        canvasW = width;
        canvasH = height;
        if (dpi > 0) densityDpi = dpi;
        if (refreshHz > 0f) refreshMhz = Math.max(30000, Math.round(refreshHz * 1000f));
        long tok = ownerToken;
        if (tok > 0L) WaylandServer.desktopResizeSink(tok, width, height);
        sendOutputToWm();
        kickVsync();
    }

    void onInsetsChanged(int sl, int st, int sr, int sb, int imeB, boolean imeVis) {
        int nsl = Math.max(0, sl);
        int nst = Math.max(0, st);
        int nsr = Math.max(0, sr);
        int nsb = Math.max(0, sb);
        int nime = Math.max(0, imeB);
        if (nsl == safeL && nst == safeT && nsr == safeR && nsb == safeB
                && nime == imeBottom && imeVis == imeVisible) {
            return;
        }
        safeL = nsl;
        safeT = nst;
        safeR = nsr;
        safeB = nsb;
        imeBottom = nime;
        imeVisible = imeVis;
        sendOutputToWm();
        kickVsync();
    }

    private void sendOutputToWm() {
        if (destroyed || !ipcStarted.get() || canvasW <= 0 || canvasH <= 0) return;
        int flags = imeVisible ? DesktopWmLogic.OUT_FLAG_IME_VISIBLE : 0;
        WaylandServer.wmIpcSendOutput(
            canvasW, canvasH, densityDpi, refreshMhz, safeL, safeT, safeR, safeB, imeBottom, flags);
    }

    void setPaused(boolean isPaused) {
        paused = isPaused;
        long tok = ownerToken;
        if (isPaused) {
            cancelScheduledFrame();
            if (tok > 0L) WaylandServer.desktopSetPaused(tok, true);
        } else {
            if (tok > 0L && !sinkSuspended) WaylandServer.desktopSetPaused(tok, false);
            if (wmConnected || clientVsyncRequested) kickVsync();
        }
    }

    void retryWm() {
        if (destroyed) return;
        long tok = ownerToken;
        if (!ipcStarted.get() && tok > 0L) {
            startIpcAndSupervisor(tok);
        } else {
            supervisor.retry();
        }
    }

    boolean closeSinkBounded(boolean notifyRestore, int maxWaitMs) {
        cancelScheduledFrame();
        vsyncPostPending.set(false);
        WaylandServer.MAIN.removeCallbacks(this);
        long tok;
        synchronized (sinkTokenLock) {
            tok = ownerToken;
            ownerToken = 0L;
        }
        return tok <= 0L || WaylandServer.closeStreamSinkTokenBounded(tok, notifyRestore, maxWaitMs);
    }

    private void stopIpc() {
        if (ipcStarted.compareAndSet(true, false)) {
            WaylandServer.wmIpcStop();
        }
        wmConnected = false;
        wmClientName = "";
    }

    /** Stops WM child process and IPC server before closing the GPU sink (anti-ANR order). */
    void stopWmAndIpc() {
        cancelScheduledFrame();
        supervisor.stop();
        stopIpc();
        hostedWinIds.clear();
        clearFocusState();
    }

    void onSurfaceSinkClosed() {
        stopWmAndIpc();
    }

    void unregisterBridgeForExit() {
        if (bridgeRegistered) {
            bridgeRegistered = false;
            WaylandWindowRegistry.unregisterDesktopHost(this);
        }
        WaylandServer.setWmIpcListener(null);
        WaylandServer.setDesktopCallbackListener(null);
    }

    void destroy() {
        if (destroyed) return;
        destroyed = true;
        WaylandServer.MAIN.removeCallbacks(this);
        vsyncPostPending.set(false);
        cancelScheduledFrame();
        supervisor.stop();
        stopIpc();
        unregisterBridgeForExit();
        closeSinkBounded(false, 150);
        clearFocusState();
        hostedWinIds.clear();
        decoCache.clear();
        popupToWin.clear();
        long lease = arbiterLeaseId;
        arbiterLeaseId = 0L;
        if (lease > 0L) SurfaceSinkArbiter.getInstance().release(lease);
    }

    private void clearFocusState() {
        int prev = focusedWinId;
        focusedWinId = 0;
        imeTargetWinId = 0;
        if (prev > 0 && act.isHostAlive()) act.onFocusedWinChanged(prev, 0);
        if (act.isHostAlive()) act.ime.onActiveWindowChanged(0, 0, 0, 0, false);
    }

    /* ======================== ON-DEMAND 120HZ VSYNC ======================== */

    private void cancelScheduledFrame() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            WaylandServer.MAIN.post(this::cancelScheduledFrame);
            return;
        }
        if (frameScheduled) {
            frameScheduled = false;
            try { Choreographer.getInstance().removeFrameCallback(this); } catch (Throwable ignored) {}
        }
    }

    private void scheduleFrame() {
        if (destroyed || paused || sinkSuspended || frameScheduled || ownerToken <= 0L) return;
        frameScheduled = true;
        Choreographer.getInstance().postFrameCallback(this);
    }

    void kickVsync() {
        if (destroyed || paused || sinkSuspended || ownerToken <= 0L) return;
        if (wmKickFrames < 2) wmKickFrames = 2;
        scheduleFrame();
    }

    @Override
    public void run() {
        vsyncPostPending.set(false);
        scheduleFrame();
    }

    @Override
    public void doFrame(long nowNs) {
        frameScheduled = false;
        if (destroyed || paused || sinkSuspended) return;
        long tok = ownerToken;
        if (tok <= 0L) return;

        boolean clientNeeds = clientVsyncRequested;
        clientVsyncRequested = false;
        boolean wmWants = wmConnected && WaylandServer.wmIpcWantsVsync();
        if (wmWants) {
            WaylandServer.wmIpcSendVsync(nowNs);
            WaylandServer.desktopVsync(tok, nowNs);
            act.ime.notifyCursorAnchorViewportChanged();
        } else if (clientNeeds || wmKickFrames > 0) {
            WaylandServer.desktopVsync(tok, nowNs);
        }

        if (wmKickFrames > 0) wmKickFrames--;
        if (!destroyed && !paused && !sinkSuspended && ownerToken == tok
                && (wmWants || clientVsyncRequested || wmKickFrames > 0)) {
            scheduleFrame();
        }
    }

    /* ======================== INPUT FORWARDING ======================== */

    boolean dispatchTouch(int androidActionMasked, int activePointerId, int count,
                          int[] pointerIds, float[] xs, float[] ys, int timeMs) {
        if (destroyed || !wmConnected) return false;
        int action = DesktopWmLogic.mapAndroidTouchAction(androidActionMasked);
        if (action < 0) return false;
        boolean fastPath = WaylandServer.wmIpcDispatchTouch(
            action, timeMs, activePointerId, count, pointerIds, xs, ys);
        if (!fastPath || action == DesktopWmLogic.TOUCH_DOWN) kickVsync();
        return true;
    }

    boolean dispatchPointer(int kind, int timeMs, float x, float y, int arg) {
        if (destroyed || !wmConnected) return false;
        boolean fastPath = WaylandServer.wmIpcDispatchPointer(kind, timeMs, x, y, arg);
        if (!fastPath) kickVsync();
        return true;
    }

    boolean dispatchKey(int action, int evdevKey, int effMods, int lockedMods, int timeMs) {
        if (destroyed || !wmConnected) return false;
        int state = action == WaylandKeyHost.KEY_DOWN ? 1 : 0;
        WaylandServer.wmIpcSendKey(timeMs, evdevKey, state, effMods, lockedMods);
        kickVsync();
        return true;
    }

    boolean sendBack() {
        if (destroyed || !wmConnected) return false;
        WaylandServer.wmIpcSendBack();
        kickVsync();
        return true;
    }

    /* ======================== WINDOW META & REPLAY ======================== */

    private void sendWindowMeta(boolean isUpdate, WaylandServer.WindowSnapshot s) {
        if (destroyed || !wmConnected || s == null || s.winId <= 0) return;
        hostedWinIds.put(s.winId, true);
        WinDecoState ds = decoCache.get(s.winId);
        boolean decoBound = ds != null && ds.bound;
        boolean clientSsd = ds != null && ds.activeMode == DesktopWmLogic.DECO_MODE_SERVER;
        int flags = DesktopWmLogic.buildWinFlags(
            s.isX11, s.modalMode == WaylandServer.MODAL_EXPLICIT_TRUE, decoBound, clientSsd);
        WaylandServer.wmIpcSendWinMeta(
            isUpdate, s.winId, s.parentWinId, s.clientW, s.clientH, flags, s.title, s.appId);
    }

    private void replayOpenWindowsToWm() {
        List<WaylandServer.WindowSnapshot> snaps = WaylandServer.listWindows(null);
        for (int i = snaps.size() - 1; i >= 0; i--) {
            WaylandServer.WindowSnapshot s = snaps.get(i);
            if (s == null || s.winId <= 0
                    || WaylandWindowRegistry.isExternallyHosted(s.winId)
                    || WaylandWindowRegistry.isStreamingWindow(s.winId)
                    || !belongsToThisInstance(s.instanceId)) {
                continue;
            }
            sendWindowMeta(false, s);
        }
    }

    private void syncImeActiveWindow() {
        int next = getEffectiveImeWinId();
        if (!act.isHostAlive()) return;
        act.ime.onActiveWindowChanged(next,
            next > 0 ? WaylandWindowRegistry.getWindowImeState(next) : 0,
            next > 0 ? WaylandWindowRegistry.getWindowImeHint(next) : 0,
            next > 0 ? WaylandWindowRegistry.getWindowImePurpose(next) : 0,
            next > 0 && WaylandWindowRegistry.isWindowImeSuppressAuto(next));
    }

    private void setImeTargetWindow(int winId) {
        int next = Math.max(0, winId);
        if (imeTargetWinId == next) return;
        imeTargetWinId = next;
        syncImeActiveWindow();
    }

    /* ======================== WaylandServer.WmIpcListener ======================== */

    @Override
    public void onWmClientState(boolean connected, String name) {
        WaylandServer.MAIN.post(() -> {
            if (destroyed) return;
            wmConnected = connected;
            wmClientName = name != null ? name : "";
            if (connected) {
                AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "wm",
                    "External WM connected: " + (wmClientName.isEmpty() ? desktopWm : wmClientName));
                sendOutputToWm();
                replayOpenWindowsToWm();
                act.onWmOverlayState(true, wmClientName, lastSupState, lastSupDetail);
                kickVsync();
            } else {
                AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "wm", "External WM disconnected");
                hostedWinIds.clear();
                clearFocusState();
                act.onWmOverlayState(false, "", lastSupState, lastSupDetail);
            }
        });
    }

    @Override
    public void onWmFocusedWinChanged(int winId) {
        WaylandServer.MAIN.post(() -> {
            if (destroyed) return;
            int next = Math.max(0, winId);
            if (next != focusedWinId) {
                int prev = focusedWinId;
                focusedWinId = next;
                if (imeTargetWinId == 0 || imeTargetWinId == prev) {
                    imeTargetWinId = 0;
                    syncImeActiveWindow();
                }
                act.onFocusedWinChanged(prev, next);
            }
        });
    }

    @Override
    public void onWmWinAction(int winId, int action) {
        WaylandServer.MAIN.post(() -> {
            if (destroyed) return;
            switch (action) {
                case DesktopWmLogic.WIN_ACT_CLOSE:
                    if (winId > 0) WaylandServer.requestClose(winId);
                    break;
                case DesktopWmLogic.WIN_ACT_FOCUS:
                    if (winId > 0) {
                        WaylandServer.setFocus(winId, true);
                        if (focusedWinId != winId) {
                            int prev = focusedWinId;
                            focusedWinId = winId;
                            if (imeTargetWinId == 0 || imeTargetWinId == prev) {
                                imeTargetWinId = 0;
                                syncImeActiveWindow();
                            }
                            act.onFocusedWinChanged(prev, winId);
                        }
                    }
                    break;
                case DesktopWmLogic.WIN_ACT_DISMISS_POPUPS:
                    if (winId > 0) WaylandServer.dismissPopups(winId);
                    break;
                case DesktopWmLogic.WIN_ACT_SET_IME_TARGET:
                    setImeTargetWindow(winId);
                    break;
                case DesktopWmLogic.WIN_ACT_SHOW_IME:
                    if (winId > 0) {
                        setImeTargetWindow(winId);
                        act.onRequestShowIme(winId);
                    }
                    break;
                case DesktopWmLogic.WIN_ACT_HIDE_IME:
                    act.onRequestHideIme();
                    break;
                default:
                    break;
            }
        });
    }

    @Override
    public void onWmHostAction(int action, int arg) {
        WaylandServer.MAIN.post(() -> {
            if (destroyed) return;
            switch (action) {
                case DesktopWmLogic.HOST_ACT_OPEN_LAUNCHER:
                    act.toggleStartMenu();
                    break;
                case DesktopWmLogic.HOST_ACT_EXIT_DESKTOP:
                    act.exitDesktop(false, "wm_exit");
                    break;
                case DesktopWmLogic.HOST_ACT_HAPTIC_TAP:
                    act.onHapticFeedback(false);
                    break;
                case DesktopWmLogic.HOST_ACT_HAPTIC_LONG_PRESS:
                    act.onHapticFeedback(true);
                    break;
                default:
                    break;
            }
        });
    }

    /* ======================== DesktopWmSupervisor.Listener ======================== */

    @Override
    public void onStatusChanged(DesktopWmSupervisor.State state, String detail) {
        if (destroyed) return;
        lastSupState = state;
        lastSupDetail = detail != null ? detail : "";
        if (!wmConnected) {
            act.onWmOverlayState(false, "", lastSupState, lastSupDetail);
        }
    }

    /* ======================== WaylandServer.DesktopCallbackListener ======================== */

    @Override
    public void onWindowDecoration(int winId, boolean bound, int clientReqMode, int activeMode) {
        WaylandServer.MAIN.post(() -> {
            if (destroyed || winId <= 0) return;
            WinDecoState ds = decoCache.get(winId);
            if (ds == null) { ds = new WinDecoState(); decoCache.put(winId, ds); }
            ds.bound = bound;
            ds.activeMode = activeMode;
            if (wmConnected) {
                WaylandServer.WindowSnapshot s = WaylandWindowRegistry.getWindowSnapshot(winId);
                if (s != null && belongsToThisInstance(s.instanceId)) {
                    sendWindowMeta(true, s);
                    kickVsync();
                }
            }
        });
    }

    @Override
    public void onWindowToplevelRequest(int winId, int reqKind, int arg0, int arg1) {
        WaylandServer.MAIN.post(() -> {
            if (destroyed || winId <= 0 || !wmConnected) return;
            WaylandServer.WindowSnapshot s = WaylandWindowRegistry.getWindowSnapshot(winId);
            if (s != null && belongsToThisInstance(s.instanceId)) {
                WaylandServer.wmIpcSendWinReq(winId, reqKind, arg0, arg1);
                kickVsync();
            }
        });
    }

    @Override
    public void onDesktopVsyncRequest() {
        if (destroyed) return;
        clientVsyncRequested = true;
        if (paused || sinkSuspended || ownerToken <= 0L) return;
        if (vsyncPostPending.compareAndSet(false, true)) {
            WaylandServer.MAIN.post(this);
        }
    }

    /* ======================== WaylandWindowRegistry.DesktopHostBridge ======================== */

    @Override public boolean isDesktopHostAlive() { return !destroyed && bridgeRegistered && act.isHostAlive(); }
    @Override public boolean isDesktopResumed() { return !destroyed && bridgeRegistered && act.isResumedForHost(); }
    @Override public Activity getDesktopHostActivity() { return act; }
    @Override public String getDesktopInstanceId() { return instanceId; }
    @Override public boolean acceptsWindowForInstance(String winInstId) { return belongsToThisInstance(winInstId); }

    @Override
    public void onDesktopWindowOpened(int winId) {
        WaylandServer.WindowSnapshot s = !destroyed && winId > 0 ? WaylandWindowRegistry.getWindowSnapshot(winId) : null;
        if (s != null && wmConnected && belongsToThisInstance(s.instanceId)) {
            sendWindowMeta(false, s);
            kickVsync();
        }
    }

    @Override
    public void onDesktopWindowMetaChanged(int winId) {
        WaylandServer.WindowSnapshot s = !destroyed && winId > 0 ? WaylandWindowRegistry.getWindowSnapshot(winId) : null;
        if (s != null && wmConnected && belongsToThisInstance(s.instanceId)) {
            sendWindowMeta(true, s);
            kickVsync();
        }
    }

    @Override
    public void onDesktopWindowClientSizeChanged(int winId, int clientW, int clientH) {
        onDesktopWindowMetaChanged(winId);
    }

    @Override
    public void onDesktopWindowClosed(int winId) {
        if (destroyed || winId <= 0) return;
        boolean wasHosted = hostedWinIds.get(winId);
        hostedWinIds.delete(winId);
        decoCache.remove(winId);
        for (int i = popupToWin.size() - 1; i >= 0; i--) {
            if (popupToWin.valueAt(i) == winId) popupToWin.removeAt(i);
        }
        if (focusedWinId == winId) {
            focusedWinId = 0;
            act.onFocusedWinChanged(winId, 0);
        }
        if (imeTargetWinId == winId) {
            imeTargetWinId = 0;
            syncImeActiveWindow();
        }
        if (wmConnected && wasHosted) {
            WaylandServer.wmIpcSendWinClose(winId);
            kickVsync();
        }
    }

    @Override
    public void onDesktopWindowActivateRequested(int winId) {
        onDesktopWindowMetaChanged(winId);
    }

    @Override
    public void onDesktopPopupOpened(int winId, int popupId, int x, int y, int w, int h) {
        if (!destroyed && winId > 0 && popupId > 0) popupToWin.put(popupId, winId);
    }

    @Override
    public void onDesktopPopupClosed(int winId, int popupId) {
        if (!destroyed && popupId > 0) popupToWin.delete(popupId);
    }

    @Override
    public void onDesktopImeState(int winId, int state, int hint, int purpose, boolean suppressAuto) {
        if (!destroyed && winId > 0 && winId == getEffectiveImeWinId() && act.isHostAlive()) {
            act.ime.onImeState(state, hint, purpose, suppressAuto);
        }
    }

    @Override
    public void onDesktopImeSurrounding(int winId, byte[] utf8, int cursorByte, int anchorByte, int cause) {
        if (!destroyed && winId > 0 && winId == getEffectiveImeWinId() && act.isHostAlive()) {
            act.ime.onImeSurrounding(utf8, cursorByte, anchorByte, cause);
        }
    }

    @Override
    public void onDesktopImeCursor(int winId, int x, int y, int w, int h) {
        if (!destroyed && winId > 0 && winId == getEffectiveImeWinId() && act.isHostAlive()) {
            act.ime.onImeCursor(x, y, w, h);
        }
    }

    @Override
    public void onDesktopPointerLockChanged(int winId, boolean locked) {
        if (!destroyed && winId > 0 && winId == focusedWinId && act.isHostAlive()) {
            act.input.onPointerLockChanged(locked);
        }
    }

    @Override public void onDesktopReattachWindow(int winId) { onDesktopWindowOpened(winId); }
    @Override public void onDesktopDisplaySettingsChanged() { if (!destroyed) act.onDisplaySettingsChanged(); }
    @Override public void onDesktopServerStopped() { if (!destroyed) act.exitDesktop(false, "wayland_stopped"); }

    /* ======================== SurfaceSinkArbiter.OwnerCallbacks ======================== */

    @Override
    public void onSuspended(int byOwner) {
        sinkSuspended = true;
        supervisor.stop();
        stopIpc();
        boolean drained = closeSinkBounded(false, 150);
        WaylandServer.MAIN.post(() -> { if (!destroyed) act.onSinkSuspended(drained); });
    }

    @Override
    public void onResumed(long leaseId) {
        WaylandServer.MAIN.post(() -> {
            if (destroyed || arbiterLeaseId != leaseId) return;
            sinkSuspended = false;
            act.onSinkResumed();
        });
    }
}
