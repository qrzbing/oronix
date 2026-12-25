package today.honkai.oronix.desktop;

import android.app.Activity;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.os.Looper;
import android.util.Log;
import android.util.SparseArray;
import android.util.SparseIntArray;
import android.view.Choreographer;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.desktop.spi.DesktopAppEntry;
import today.honkai.oronix.desktop.spi.DesktopFrameOut;
import today.honkai.oronix.desktop.spi.DesktopHost;
import today.honkai.oronix.desktop.spi.DesktopHostInfo;
import today.honkai.oronix.desktop.spi.DesktopSession;
import today.honkai.oronix.desktop.spi.DesktopSpiVersion;
import today.honkai.oronix.desktop.spi.DesktopWindowMeta;
import today.honkai.oronix.display.SurfaceSinkArbiter;
import today.honkai.oronix.display.SurfaceSinkArbiterLogic;
import today.honkai.oronix.display.WaylandTaskController;
import today.honkai.oronix.display.WaylandWindowRegistry;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;

/**
 * Thin Oronix host bridge implementing {@link DesktopHost} (SPI v1) and coordinating
 * {@link SurfaceSinkArbiter} ({@code OWNER_LOCAL_DESKTOP}), {@link DesktopPluginManager}
 * ({@link GuardedDesktopSession} + hot-reload drain + fault fallback), zero-GC 120Hz
 * {@link Choreographer} scene submission, host-managed overlay texture pool ({@code 1..64},
 * {@code <= 32 MiB}), zero-wakeup HW cursor, and bidirectional Wayland/X11 event routing.
 */
public final class DesktopSessionHost implements
        DesktopHost,
        WaylandServer.DesktopCallbackListener,
        WaylandWindowRegistry.DesktopHostBridge,
        DesktopPluginManager.LifecycleListener,
        SurfaceSinkArbiter.OwnerCallbacks,
        Choreographer.FrameCallback,
        Runnable {

    private static final String TAG = "OronixDesktop";
    private static final int MAX_WINS = DesktopSpiVersion.MAX_DESKTOP_WINDOWS;
    private static final long HOT_RELOAD_TIMEOUT_MS = 8000L;

    private static final class WinProtoCache {
        boolean decoBound, hasLimits;
        int decoClientReq, decoMode = DesktopSession.DECO_MODE_UNSET;
        int minWLog, minHLog, maxWLog, maxHLog;
    }

    private final Context appCtx;
    private final DesktopHostActivity act;
    private final DesktopSpiLogic.OverlayTexturePool overlayPool = new DesktopSpiLogic.OverlayTexturePool();
    private final DesktopFrameOut frameOut = new DesktopFrameOut();
    private final SparseArray<WinProtoCache> protoCache = new SparseArray<>();
    private final SparseIntArray popupToWin = new SparseIntArray();

    /* Pre-allocated 120Hz desktop window table (zero GC). */
    private final int[] cfgWinIds = new int[MAX_WINS];
    private final int[] cfgLogicalSizes = new int[MAX_WINS * 2];
    private final int[] cfgScales120 = new int[MAX_WINS];
    private final int[] cfgStateFlags = new int[MAX_WINS];
    private final int[] cfgCulled = new int[MAX_WINS];
    private int cfgWinCount = 0;
    private boolean cfgDirty = false;
    private float cfgRefreshHz = 60f;

    /* Pure leaf lock for atomic ownerToken handoff across arbiter threads. */
    private final Object sinkTokenLock = new Object();
    private volatile long ownerToken = 0L;
    private long arbiterLeaseId = 0L;
    private int layoutEpoch = 1;

    private DesktopPluginManager.LoadedPlugin loadedPlugin;
    GuardedDesktopSession guardedSession;
    private DesktopHostInfo lastHostInfo;
    private int lastSafeL, lastSafeT, lastSafeR, lastSafeB, lastImeBottom;
    private boolean lastImeVisible, hasInsets;

    int focusedWinId = 0;
    private int imeTargetWinId = 0;
    private int emuTouchWinId = 0;
    private int emuTouchPopupId = 0;
    private int emuTouchPid = -1;
    private float emuTouchLastX = 0f, emuTouchLastY = 0f;
    private boolean paused = true;
    volatile boolean sinkSuspended = false;
    private boolean destroyed = false;
    private boolean bridgeRegistered = false;
    private boolean frameScheduled = false;
    private boolean inOnFrame = false;
    boolean waitingHotReload = false;
    private boolean catalogWarmupRunning = false;

    private ByteBuffer stagingBuf;
    private final AtomicBoolean vsyncPostPending = new AtomicBoolean(false);
    private final Runnable hotReloadTimeoutTask = this::onHotReloadTimeout;

    public DesktopSessionHost(DesktopHostActivity activity) {
        this.act = activity;
        this.appCtx = activity.getApplicationContext();
        DesktopPluginManager.addLifecycleListener(this);
        WaylandServer.setDesktopCallbackListener(this);
        WaylandWindowRegistry.registerDesktopHost(this);
        this.bridgeRegistered = true;
    }

    static long buildHostCapabilities() {
        return DesktopSpiVersion.HOST_CAP_OVERLAY_TEXTURES
            | DesktopSpiVersion.HOST_CAP_SOLID_GRAD_RECT
            | DesktopSpiVersion.HOST_CAP_ROUNDED_CORNERS
            | DesktopSpiVersion.HOST_CAP_DROP_SHADOW_HOLLOW
            | DesktopSpiVersion.HOST_CAP_POPUP_LAYERING
            | DesktopSpiVersion.HOST_CAP_FRACTIONAL_SCALE
            | DesktopSpiVersion.HOST_CAP_EXTERNAL_DISPLAY
            | DesktopSpiVersion.HOST_CAP_STYLUS_TABLET
            | DesktopSpiVersion.HOST_CAP_POINTER_LOCK
            | DesktopSpiVersion.HOST_CAP_POINTER_GESTURES
            | DesktopSpiVersion.HOST_CAP_KEYBRIDGE
            | DesktopSpiVersion.HOST_CAP_IME_OVERLAY
            | DesktopSpiVersion.HOST_CAP_IME_CURSOR_RECT
            | DesktopSpiVersion.HOST_CAP_DND_ROUTING
            | DesktopSpiVersion.HOST_CAP_APP_CATALOG
            | DesktopSpiVersion.HOST_CAP_HW_CURSOR;
    }

    int getEffectiveImeWinId() { return imeTargetWinId > 0 ? imeTargetWinId : focusedWinId; }
    boolean hasActiveSession() { return !destroyed && guardedSession != null && !guardedSession.isTripped() && !guardedSession.isDestroyed(); }
    boolean hasOpenPopups() { return popupToWin.size() > 0; }
    boolean isSinkOpen() { return ownerToken > 0L; }

    /* ======================== SINK & ARBITER LIFECYCLE ======================== */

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

    boolean openSink(
            Surface desktopSurface, Surface cursorParentSurface,
            int width, int height, float refreshHz, DesktopHostInfo info) {
        if (destroyed || desktopSurface == null || !desktopSurface.isValid() || width <= 0 || height <= 0
                || !WaylandServer.isRunning() || !acquireSinkLease()) {
            return false;
        }
        WaylandWindowRegistry.detachAllLocalActivitiesForDesktop();
        int fps = Math.max(30, Math.min(240, Math.round(refreshHz > 0f ? refreshHz : 60f)));
        long prevTok;
        synchronized (sinkTokenLock) { prevTok = ownerToken; }
        long tok = WaylandServer.openStreamSinkEx(
            desktopSurface, cursorParentSurface, width, height, fps,
            WaylandServer.SINK_MODE_DESKTOP, prevTok);
        if (tok <= 0L) return false;
        synchronized (sinkTokenLock) { ownerToken = tok; }
        cfgRefreshHz = refreshHz > 0f ? refreshHz : 60f;
        layoutEpoch++;
        if (info != null) lastHostInfo = info;
        if (paused) WaylandServer.desktopSetPaused(tok, true);
        if (guardedSession != null) {
            guardedSession.setCanvasSize(width, height);
            if (info != null) guardedSession.onDisplayChanged(info);
            flushDesktopWindows(true);
            requestFrame();
        }
        return true;
    }

    void resizeSink(int width, int height, DesktopHostInfo updatedInfo) {
        if (destroyed || width <= 0 || height <= 0) return;
        if (updatedInfo != null) {
            lastHostInfo = updatedInfo;
            cfgRefreshHz = updatedInfo.refreshHz > 0f ? updatedInfo.refreshHz : cfgRefreshHz;
        }
        long tok = ownerToken;
        if (tok > 0L) {
            WaylandServer.desktopResizeSink(tok, width, height);
            layoutEpoch++;
        }
        if (guardedSession != null) {
            guardedSession.setCanvasSize(width, height);
            if (updatedInfo != null) guardedSession.onDisplayChanged(updatedInfo);
            requestFrame();
        }
    }

    void setPaused(boolean isPaused) {
        this.paused = isPaused;
        long tok = ownerToken;
        if (isPaused) {
            cancelScheduledFrame();
            if (tok > 0L) WaylandServer.desktopSetPaused(tok, true);
            if (guardedSession != null) guardedSession.onPause();
        } else {
            if (tok > 0L && !sinkSuspended) WaylandServer.desktopSetPaused(tok, false);
            if (guardedSession != null) guardedSession.onResume();
            requestFrame();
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

    void onSurfaceSinkClosed() {
        destroySessionOnly(false);
        stagingBuf = null;
    }

    void unregisterBridgeForExit() {
        if (bridgeRegistered) {
            bridgeRegistered = false;
            WaylandWindowRegistry.unregisterDesktopHost(this);
        }
        WaylandServer.setDesktopCallbackListener(null);
    }

    void destroy() {
        if (destroyed) return;
        destroyed = true;
        waitingHotReload = false;
        WaylandServer.MAIN.removeCallbacks(hotReloadTimeoutTask);
        WaylandServer.MAIN.removeCallbacks(this);
        vsyncPostPending.set(false);
        cancelScheduledFrame();
        unregisterBridgeForExit();
        DesktopPluginManager.removeLifecycleListener(this);
        destroySessionOnly(false);
        closeSinkBounded(false, 150);
        stagingBuf = null;
        protoCache.clear();
        popupToWin.clear();
        long lease = arbiterLeaseId;
        arbiterLeaseId = 0L;
        if (lease > 0L) SurfaceSinkArbiter.getInstance().release(lease);
    }

    /* ======================== PLUGIN SESSION & REPLAY ======================== */

    boolean attachPluginSession(DesktopPluginManager.LoadedPlugin plugin, DesktopHostInfo info) {
        if (destroyed || plugin == null || info == null) return false;
        waitingHotReload = false;
        WaylandServer.MAIN.removeCallbacks(hotReloadTimeoutTask);
        if (guardedSession != null && loadedPlugin == plugin && !guardedSession.isTripped() && !guardedSession.isDestroyed()) {
            lastHostInfo = info;
            guardedSession.onDisplayChanged(info);
            requestFrame();
            return true;
        }
        destroySessionOnly(true);
        loadedPlugin = plugin;
        lastHostInfo = info;
        cfgRefreshHz = info.refreshHz > 0f ? info.refreshHz : 60f;

        GuardedDesktopSession session = DesktopPluginManager.createGuardedSession(
            appCtx, plugin, this, info, overlayPool);
        if (session == null) {
            loadedPlugin = null;
            return false;
        }
        guardedSession = session;
        if (hasInsets) {
            session.onInsetsChanged(lastSafeL, lastSafeT, lastSafeR, lastSafeB, lastImeBottom, lastImeVisible);
        }
        List<WaylandServer.WindowSnapshot> snaps = WaylandServer.listWindows(null);
        for (int i = snaps.size() - 1; i >= 0; i--) {
            WaylandServer.WindowSnapshot s = snaps.get(i);
            if (s == null || s.winId <= 0 || WaylandWindowRegistry.isExternallyHosted(s.winId)
                    || WaylandWindowRegistry.isStreamingWindow(s.winId)) {
                continue;
            }
            session.onWindowOpened(toWindowMeta(s));
            WinProtoCache pc = protoCache.get(s.winId);
            if (pc != null) {
                if (pc.decoBound) session.onWindowDecorationChanged(s.winId, true, pc.decoClientReq, pc.decoMode);
                if (pc.hasLimits) session.onWindowLimitsChanged(s.winId, pc.minWLog, pc.minHLog, pc.maxWLog, pc.maxHLog);
            }
            if (WaylandWindowRegistry.getWindowImeState(s.winId) > 0) {
                session.onImeStateChanged(s.winId, true,
                    WaylandWindowRegistry.getWindowImeHint(s.winId),
                    WaylandWindowRegistry.getWindowImePurpose(s.winId));
            }
            if (WaylandWindowRegistry.isWindowPointerLocked(s.winId)) {
                session.onPointerLockChanged(s.winId, true);
            }
        }
        if (!paused) session.onResume();
        if (cfgDirty) flushDesktopWindows(false);
        requestFrame();
        return true;
    }

    private void destroySessionOnly(boolean freeNativeOverlays) {
        cancelScheduledFrame();
        GuardedDesktopSession old = guardedSession;
        guardedSession = null;
        if (old != null) old.onDestroy();
        overlayPool.releaseAll();
        if (freeNativeOverlays) {
            long tok = ownerToken;
            if (tok > 0L) WaylandServer.desktopFreeOverlay(tok, 0);
        }
        cfgWinCount = 0;
        cfgDirty = false;
        int prevFocus = focusedWinId;
        focusedWinId = 0;
        imeTargetWinId = 0;
        emuTouchWinId = 0;
        emuTouchPopupId = 0;
        emuTouchPid = -1;
        if (prevFocus > 0) act.onFocusedWinChanged(prevFocus, 0);
    }

    private DesktopWindowMeta toWindowMeta(WaylandServer.WindowSnapshot s) {
        WinProtoCache pc = protoCache.get(s.winId);
        return new DesktopWindowMeta(
            s.winId, s.parentWinId, s.modalMode, s.clientPid, s.isX11,
            s.clientW, s.clientH, s.title, s.appId, s.appKey, s.instanceId,
            s.icon != null, WaylandWindowRegistry.getWindowIconGen(s.winId),
            pc != null ? pc.decoMode : DesktopSession.DECO_MODE_UNSET,
            pc != null ? pc.minWLog : 0, pc != null ? pc.minHLog : 0,
            pc != null ? pc.maxWLog : 0, pc != null ? pc.maxHLog : 0);
    }

    void onInsetsChanged(int safeL, int safeT, int safeR, int safeB, int imeBottom, boolean imeVisible) {
        lastSafeL = Math.max(0, safeL);
        lastSafeT = Math.max(0, safeT);
        lastSafeR = Math.max(0, safeR);
        lastSafeB = Math.max(0, safeB);
        lastImeBottom = Math.max(0, imeBottom);
        lastImeVisible = imeVisible;
        hasInsets = true;
        if (guardedSession != null) {
            guardedSession.onInsetsChanged(lastSafeL, lastSafeT, lastSafeR, lastSafeB, lastImeBottom, lastImeVisible);
        }
    }

    /* ======================== 120HZ ZERO-GC FRAME PUMP ======================== */

    private void cancelScheduledFrame() {
        if (frameScheduled) {
            frameScheduled = false;
            try { Choreographer.getInstance().removeFrameCallback(this); } catch (Throwable ignored) {}
        }
    }

    @Override
    public void run() {
        vsyncPostPending.set(false);
        requestFrame();
    }

    @Override
    public void doFrame(long nowNs) {
        frameScheduled = false;
        if (destroyed || paused || sinkSuspended) return;
        long tok = ownerToken;
        GuardedDesktopSession session = guardedSession;
        if (tok <= 0L || session == null || session.isTripped() || session.isDestroyed()) return;

        inOnFrame = true;
        try {
            session.onFrame(nowNs, frameOut);
        } finally {
            inOnFrame = false;
        }
        if (destroyed || paused || sinkSuspended || ownerToken != tok
                || session.isTripped() || session.isDestroyed()) {
            return;
        }
        if (cfgDirty) flushDesktopWindows(false);
        if (frameOut.focusedWinId > 0 && frameOut.focusedWinId != focusedWinId) {
            int prev = focusedWinId;
            focusedWinId = frameOut.focusedWinId;
            act.onFocusedWinChanged(prev, focusedWinId);
        }
        if (!frameOut.skipComposite) {
            DesktopSpiLogic.FrameNormalizer norm = session.getFrameNormalizer();
            WaylandServer.desktopSubmitScene(
                tok, norm.activeIntData(), norm.activeFloatData(),
                norm.activeLayerCount(), frameOut.clearColorArgb, layoutEpoch);
        }
        WaylandServer.desktopVsync(tok, nowNs);
        if (frameOut.needsNextFrame && !destroyed && !paused && !sinkSuspended && ownerToken == tok) {
            requestFrame();
        }
    }

    /* ======================== DesktopHost SPI v1 IMPLEMENTATION ======================== */

    @Override
    public void configureWindow(int winId, int logicalW, int logicalH, int scale120, int stateFlags) {
        if (destroyed || winId <= 0) return;
        int idx = -1;
        for (int i = 0; i < cfgWinCount; i++) {
            if (cfgWinIds[i] == winId) { idx = i; break; }
        }
        if (idx < 0) {
            if (cfgWinCount >= MAX_WINS) return;
            idx = cfgWinCount++;
        }
        int lw = Math.max(0, logicalW), lh = Math.max(0, logicalH);
        int effScale = scale120 >= 60 ? scale120 : 120;
        int culled = (stateFlags & DesktopHost.WIN_STATE_CULLED) != 0 ? 1 : 0;
        if (cfgWinIds[idx] != winId || cfgLogicalSizes[idx * 2] != lw || cfgLogicalSizes[idx * 2 + 1] != lh
                || cfgScales120[idx] != effScale || cfgStateFlags[idx] != stateFlags || cfgCulled[idx] != culled) {
            cfgWinIds[idx] = winId;
            cfgLogicalSizes[idx * 2] = lw;
            cfgLogicalSizes[idx * 2 + 1] = lh;
            cfgScales120[idx] = effScale;
            cfgStateFlags[idx] = stateFlags;
            cfgCulled[idx] = culled;
            cfgDirty = true;
            if (!inOnFrame && ownerToken > 0L) flushDesktopWindows(false);
        }
    }

    private void removeConfiguredWindow(int winId) {
        for (int i = 0; i < cfgWinCount; i++) {
            if (cfgWinIds[i] == winId) {
                int last = --cfgWinCount;
                if (i != last) {
                    cfgWinIds[i] = cfgWinIds[last];
                    cfgLogicalSizes[i * 2] = cfgLogicalSizes[last * 2];
                    cfgLogicalSizes[i * 2 + 1] = cfgLogicalSizes[last * 2 + 1];
                    cfgScales120[i] = cfgScales120[last];
                    cfgStateFlags[i] = cfgStateFlags[last];
                    cfgCulled[i] = cfgCulled[last];
                }
                cfgDirty = true;
                if (!inOnFrame && ownerToken > 0L) flushDesktopWindows(false);
                return;
            }
        }
    }

    private void flushDesktopWindows(boolean force) {
        long tok = ownerToken;
        if (tok <= 0L || (!cfgDirty && !force)) return;
        cfgDirty = false;
        WaylandServer.desktopSetWindows(
            tok, cfgWinIds, cfgLogicalSizes, cfgScales120, cfgStateFlags, cfgCulled,
            cfgWinCount, cfgRefreshHz);
    }

    @Override
    public void setWindowFocus(int winId, boolean focused) {
        if (destroyed || winId <= 0) return;
        WaylandServer.setFocus(winId, focused);
        int prev = focusedWinId;
        if (focused) {
            focusedWinId = winId;
            if (prev != winId) act.onFocusedWinChanged(prev, winId);
        } else if (focusedWinId == winId) {
            focusedWinId = 0;
            act.onFocusedWinChanged(prev, 0);
        }
    }

    @Override public void requestCloseWindow(int winId) { if (!destroyed && winId > 0) WaylandServer.requestClose(winId); }
    @Override public boolean dismissPopups(int winId) { return !destroyed && winId > 0 && WaylandServer.dismissPopups(winId); }
    @Override public void setWindowRefreshRate(int winId, float refreshHz) {
        if (!destroyed && winId > 0 && Float.isFinite(refreshHz) && refreshHz > 0f) {
            WaylandServer.setWindowRefreshRate(winId, refreshHz);
        }
    }
    @Override public void routePointer(int winId, int popupId, int kind, int timeMs, float localX, float localY, int arg) {
        if (!destroyed && winId > 0) WaylandServer.pointer(winId, Math.max(0, popupId), kind, timeMs, localX, localY, arg);
    }
    @Override public void routePointerRelative(int winId, float dx, float dy, long timeUs) {
        if (!destroyed && winId > 0) WaylandServer.pointerRelative(winId, dx, dy, timeUs);
    }
    @Override public void routePointerGesture(
            int winId, int popupId, int kind, int phase, int timeMs, int fingers,
            float localX, float localY, float dx, float dy, float scale, float rotation) {
        if (!destroyed && winId > 0) {
            WaylandServer.pointerGesture(winId, Math.max(0, popupId), kind, phase, timeMs, fingers,
                localX, localY, dx, dy, scale, rotation);
        }
    }
    @Override public void unlockPointer(int winId) { if (!destroyed && winId > 0) WaylandServer.unlockPointer(winId); }
    @Override public void routeTouch(int winId, int popupId, int kind, int timeMs, int pointerId, float localX, float localY) {
        if (destroyed || winId <= 0) return;
        int pidPopup = Math.max(0, popupId);
        if (WaylandServer.hasTouch(winId) && emuTouchWinId != winId) {
            WaylandServer.touch(winId, pidPopup, kind, timeMs, pointerId, localX, localY);
            return;
        }
        /* Emulate primary-finger pointer click/drag for pointer-only clients (e.g., Xwayland/Wine). */
        if (kind == 0) {
            if (emuTouchWinId == 0) {
                emuTouchWinId = winId;
                emuTouchPopupId = pidPopup;
                emuTouchPid = pointerId;
                emuTouchLastX = localX;
                emuTouchLastY = localY;
                WaylandServer.pointer(winId, pidPopup, 0, timeMs, localX, localY, 0);
                WaylandServer.pointer(winId, pidPopup, 1, timeMs, localX, localY, 0x110);
            }
        } else if (kind == 1) {
            if (emuTouchWinId == winId && emuTouchPid == pointerId) {
                emuTouchLastX = localX;
                emuTouchLastY = localY;
                WaylandServer.pointer(winId, emuTouchPopupId, 0, timeMs, localX, localY, 0);
            }
        } else if (kind == 2 || kind == 4) {
            if (emuTouchWinId == winId && (kind == 4 || emuTouchPid == pointerId)) {
                WaylandServer.pointer(winId, emuTouchPopupId, 2, timeMs, emuTouchLastX, emuTouchLastY, 0x110);
                emuTouchWinId = 0;
                emuTouchPopupId = 0;
                emuTouchPid = -1;
            }
        }
    }
    @Override public void routeStylus(
            int winId, int popupId, int kind, int toolKind, int timeMs,
            float localX, float localY, float pressure, float distance,
            float tiltXDeg, float tiltYDeg, int buttons) {
        if (!destroyed && winId > 0) {
            WaylandServer.tablet(winId, Math.max(0, popupId), kind, toolKind, timeMs,
                localX, localY, pressure, distance, tiltXDeg, tiltYDeg, buttons);
        }
    }
    @Override public void routeKey(int winId, int timeMs, int evdevKey, int state, int modsDepressed, int modsLocked) {
        if (!destroyed && winId > 0) WaylandServer.key(winId, timeMs, evdevKey, state, modsDepressed, modsLocked);
    }
    @Override public void setVirtualModifiers(int winId, int virtMask) {
        if (!destroyed && winId > 0) WaylandServer.setVirtualModifiers(winId, virtMask);
    }
    @Override public void updateCursor(int targetWinId, float canvasXPx, float canvasYPx, int cursorShape, boolean visible) {
        long tok = ownerToken;
        if (!destroyed && tok > 0L) WaylandServer.desktopUpdateCursor(tok, targetWinId, canvasXPx, canvasYPx, cursorShape, visible);
    }

    @Override
    public void setImeTargetWindow(int winId) {
        if (destroyed) return;
        int next = Math.max(0, winId);
        if (imeTargetWinId == next) return;
        imeTargetWinId = next;
        if (act.isHostAlive()) {
            act.ime.onActiveWindowChanged(next,
                next > 0 ? WaylandWindowRegistry.getWindowImeState(next) : 0,
                next > 0 ? WaylandWindowRegistry.getWindowImeHint(next) : 0,
                next > 0 ? WaylandWindowRegistry.getWindowImePurpose(next) : 0,
                next > 0 && WaylandWindowRegistry.isWindowImeSuppressAuto(next));
        }
    }

    @Override
    public void requestShowIme(int winId) {
        if (destroyed || winId <= 0) return;
        if (imeTargetWinId != winId) setImeTargetWindow(winId);
        act.onRequestShowIme(winId);
    }

    @Override public void requestHideIme() { if (!destroyed) act.onRequestHideIme(); }

    /* ======================== OVERLAY TEXTURE POOL ======================== */

    private ByteBuffer ensureStagingBuffer(int minBytes) {
        if (minBytes <= 0 || (long) minBytes > DesktopSpiVersion.MAX_OVERLAY_SINGLE_BYTES) return null;
        if (stagingBuf == null || stagingBuf.capacity() < minBytes) {
            int alloc = Math.min((int) DesktopSpiVersion.MAX_OVERLAY_SINGLE_BYTES,
                Math.max(minBytes, stagingBuf != null ? stagingBuf.capacity() * 2 : 65536));
            stagingBuf = ByteBuffer.allocateDirect(alloc).order(ByteOrder.LITTLE_ENDIAN);
        }
        stagingBuf.clear();
        return stagingBuf;
    }

    private boolean uploadOverlayCommon(
            int texId, int fullW, int fullH, int dx, int dy, int dw, int dh,
            ByteBuffer buf, int strideBytes) {
        long tok = ownerToken;
        if (destroyed || tok <= 0L || buf == null || fullW <= 0 || fullH <= 0 || dw <= 0 || dh <= 0) return false;
        if (buf.isDirect()) {
            return WaylandServer.desktopUploadOverlay(
                tok, texId, fullW, fullH, dx, dy, dw, dh, buf, buf.position(), strideBytes);
        }
        int rowBytes = dw * 4;
        long total = (long) rowBytes * (long) dh;
        ByteBuffer dst = ensureStagingBuffer(total <= Integer.MAX_VALUE ? (int) total : -1);
        if (dst == null) return false;
        int basePos = buf.position();
        if (buf.hasArray()) {
            byte[] arr = buf.array();
            int arrBase = buf.arrayOffset() + basePos;
            for (int y = 0; y < dh; y++) dst.put(arr, arrBase + y * strideBytes, rowBytes);
        } else {
            ByteBuffer dup = buf.duplicate();
            byte[] tmp = new byte[rowBytes];
            for (int y = 0; y < dh; y++) {
                dup.position(basePos + y * strideBytes);
                dup.get(tmp, 0, rowBytes);
                dst.put(tmp, 0, rowBytes);
            }
        }
        dst.flip();
        return WaylandServer.desktopUploadOverlay(tok, texId, fullW, fullH, dx, dy, dw, dh, dst, 0, rowBytes);
    }

    @Override
    public int uploadOverlayTexture(int texId, int width, int height, ByteBuffer rgbaPremul, int strideBytes) {
        return (texId >= 1 && texId <= DesktopSpiVersion.MAX_OVERLAY_TEXTURES
            && strideBytes >= width * 4
            && uploadOverlayCommon(texId, width, height, 0, 0, width, height, rgbaPremul, strideBytes))
            ? texId : 0;
    }

    @Override
    public boolean updateOverlayTextureRect(
            int texId, int dirtyX, int dirtyY, int dirtyW, int dirtyH, ByteBuffer rgbaPremul, int strideBytes) {
        return uploadOverlayCommon(
            texId, overlayPool.getWidth(texId), overlayPool.getHeight(texId),
            dirtyX, dirtyY, dirtyW, dirtyH, rgbaPremul, strideBytes);
    }

    @Override
    public int uploadOverlayTextureInts(
            int texId, int width, int height, int[] pixels, int offset, int stridePx, int pixelFormat) {
        long tok = ownerToken;
        boolean isArgb = (pixelFormat == DesktopHost.PIXEL_FORMAT_ARGB_8888_PREMUL);
        if (destroyed || tok <= 0L || texId < 1 || texId > DesktopSpiVersion.MAX_OVERLAY_TEXTURES
                || pixels == null || width <= 0 || height <= 0 || offset < 0 || stridePx < width
                || (!isArgb && pixelFormat != DesktopHost.PIXEL_FORMAT_RGBA_8888_PREMUL)) {
            return 0;
        }
        long totalBytes = (long) width * (long) height * 4L;
        if (totalBytes <= 0L || (long) offset + (long) (height - 1) * (long) stridePx + (long) width > pixels.length) {
            return 0;
        }
        ByteBuffer dst = ensureStagingBuffer(totalBytes <= Integer.MAX_VALUE ? (int) totalBytes : -1);
        if (dst == null) return 0;
        IntBuffer ib = dst.order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        for (int y = 0; y < height; y++) {
            int row = offset + y * stridePx;
            if (!isArgb) {
                ib.put(pixels, row, width);
            } else {
                for (int x = 0; x < width; x++) {
                    int px = pixels[row + x];
                    ib.put((px & 0xFF00FF00) | ((px & 0x00FF0000) >>> 16) | ((px & 0x000000FF) << 16));
                }
            }
        }
        return WaylandServer.desktopUploadOverlay(tok, texId, width, height, 0, 0, width, height, dst, 0, width * 4)
            ? texId : 0;
    }

    @Override
    public void releaseOverlayTexture(int texId) {
        long tok = ownerToken;
        if (tok > 0L && texId > 0) WaylandServer.desktopFreeOverlay(tok, texId);
    }

    /* ======================== LAUNCHER, CATALOG & ICONS ======================== */

    @Override public void openAppLauncher() { if (!destroyed) act.toggleStartMenu(); }

    @Override
    public DesktopAppEntry[] listLaunchableApps() {
        if (destroyed) return new DesktopAppEntry[0];
        List<Instance> instances = InstanceStore.list(appCtx);
        List<DesktopAppEntry> out = new ArrayList<>();
        List<Instance> uncached = null;
        for (Instance inst : instances) {
            if (inst == null || inst.id == null || inst.id.isEmpty()) continue;
            if (!AppCatalog.isCached(inst.id)) {
                if (uncached == null) uncached = new ArrayList<>();
                uncached.add(inst);
                continue;
            }
            String instName = (inst.name != null && !inst.name.isEmpty()) ? inst.name : inst.id;
            for (AppCatalog.LinuxApp app : AppCatalog.scan(inst, false)) {
                if (app != null && AppCatalog.isVisible(inst, app)) {
                    out.add(new DesktopAppEntry(
                        inst.id, instName, app.key, app.name, app.execBase, app.wmClass, app.terminal));
                }
            }
        }
        if (uncached != null && !catalogWarmupRunning) {
            catalogWarmupRunning = true;
            final List<Instance> toWarm = uncached;
            DesktopHostActivity.DESKTOP_EXEC.execute(() -> {
                try {
                    for (Instance inst : toWarm) AppCatalog.scan(inst, false);
                } catch (Throwable ignored) {
                } finally {
                    WaylandServer.MAIN.post(() -> {
                        catalogWarmupRunning = false;
                        if (!destroyed && guardedSession != null) guardedSession.onAppCatalogChanged();
                    });
                }
            });
        }
        return out.toArray(new DesktopAppEntry[0]);
    }

    @Override
    public boolean launchApp(String instanceId, String appKey) {
        if (destroyed || instanceId == null || instanceId.isEmpty() || appKey == null || appKey.isEmpty()) return false;
        Instance inst = InstanceStore.find(appCtx, instanceId);
        AppCatalog.LinuxApp app = inst != null ? AppCatalog.findAppNoRescan(inst, appKey) : null;
        if (inst == null || app == null || !AppCatalog.isVisible(inst, app)) return false;
        if (!app.terminal && LinuxService.isRunning(inst.id)) {
            return LinuxService.launchAppIfRunning(appCtx, inst.id, app.key);
        }
        WaylandTaskController.launchDesktopCatalogApp(act.isHostAlive() ? act : appCtx, inst, app);
        return true;
    }

    @Override
    public boolean readWindowIconRgba(int winId, ByteBuffer dstRgba, int maxW, int maxH, int[] outWH) {
        if (destroyed || winId <= 0 || dstRgba == null || dstRgba.isReadOnly()
                || maxW <= 0 || maxH <= 0 || outWH == null || outWH.length < 2) {
            return false;
        }
        Bitmap src = WaylandWindowRegistry.getWindowIcon(winId);
        if (src == null || src.isRecycled()) return false;
        int sw = src.getWidth(), sh = src.getHeight();
        if (sw <= 0 || sh <= 0) return false;
        int tw = sw, th = sh;
        if (tw > maxW || th > maxH) {
            float sc = Math.min((float) maxW / tw, (float) maxH / th);
            tw = Math.max(1, Math.round(tw * sc));
            th = Math.max(1, Math.round(th * sc));
        }
        long need = (long) tw * (long) th * 4L;
        if (need <= 0L || (long) dstRgba.remaining() < need) return false;
        Bitmap argb = null;
        boolean owns = false;
        try {
            if (tw == sw && th == sh && src.getConfig() == Bitmap.Config.ARGB_8888 && src.isPremultiplied()) {
                argb = src;
            } else {
                argb = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888);
                argb.setPremultiplied(true);
                owns = true;
                new Canvas(argb).drawBitmap(src, null, new Rect(0, 0, tw, th), null);
            }
            ByteBuffer slice = dstRgba.slice();
            slice.limit((int) need);
            argb.copyPixelsToBuffer(slice);
            outWH[0] = tw;
            outWH[1] = th;
            return true;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (owns && argb != null) argb.recycle();
        }
    }

    @Override
    public void requestFrame() {
        if (destroyed || paused || sinkSuspended || frameScheduled || ownerToken <= 0L || guardedSession == null) return;
        frameScheduled = true;
        Choreographer.getInstance().postFrameCallback(this);
    }

    @Override public void setPreferredRefreshRate(float hz) {
        if (!destroyed && Float.isFinite(hz) && hz > 0f) { cfgRefreshHz = hz; act.onPreferredRefreshRate(hz); }
    }
    @Override public void performHapticFeedback(int hapticType) { if (!destroyed) act.onHapticFeedback(hapticType); }
    @Override public String getPluginPref(String key, String defaultValue) { return DesktopPluginManager.getPluginPref(appCtx, key, defaultValue); }
    @Override public void putPluginPref(String key, String value) { DesktopPluginManager.putPluginPref(appCtx, key, value); }
    @Override public void removePluginPref(String key) { DesktopPluginManager.removePluginPref(appCtx, key); }

    @Override
    public void log(int level, String tag, String message) {
        String t = (tag != null && !tag.isEmpty()) ? tag : "Desktop";
        String m = message != null ? message : "";
        int prio = level == DesktopHost.LOG_DEBUG ? Log.DEBUG
            : (level == DesktopHost.LOG_WARN ? Log.WARN
                : (level == DesktopHost.LOG_ERROR ? Log.ERROR : Log.INFO));
        Log.println(prio, TAG, "[" + t + "] " + m);
        if (level >= DesktopHost.LOG_INFO) AppLogStore.append("", AppLogStore.CAT_EVENT, t, m);
    }

    @Override
    public void requestExitDesktop(int reason, String detail) {
        if (destroyed) return;
        String d = detail != null ? detail : "";
        if (Looper.myLooper() == Looper.getMainLooper()) act.exitDesktop(reason, d);
        else WaylandServer.MAIN.post(() -> { if (!destroyed) act.exitDesktop(reason, d); });
    }

    /* ======================== WaylandServer.DesktopCallbackListener ======================== */

    private WinProtoCache ensureProtoCache(int winId) {
        WinProtoCache pc = protoCache.get(winId);
        if (pc == null) { pc = new WinProtoCache(); protoCache.put(winId, pc); }
        return pc;
    }

    @Override
    public void onWindowDecoration(int winId, boolean bound, int clientReqMode, int activeMode) {
        WaylandServer.MAIN.post(() -> {
            if (destroyed || winId <= 0) return;
            WinProtoCache pc = ensureProtoCache(winId);
            pc.decoBound = bound;
            pc.decoClientReq = clientReqMode;
            pc.decoMode = activeMode;
            if (guardedSession != null) guardedSession.onWindowDecorationChanged(winId, bound, clientReqMode, activeMode);
        });
    }

    @Override
    public void onWindowToplevelRequest(int winId, int reqKind, int arg0, int arg1) {
        WaylandServer.MAIN.post(() -> {
            if (!destroyed && winId > 0 && guardedSession != null) {
                guardedSession.onWindowToplevelRequest(winId, reqKind, arg0, arg1);
            }
        });
    }

    @Override
    public void onWindowLimits(int winId, int minWLog, int minHLog, int maxWLog, int maxHLog) {
        WaylandServer.MAIN.post(() -> {
            if (destroyed || winId <= 0) return;
            WinProtoCache pc = ensureProtoCache(winId);
            pc.hasLimits = true;
            pc.minWLog = Math.max(0, minWLog);
            pc.minHLog = Math.max(0, minHLog);
            pc.maxWLog = Math.max(0, maxWLog);
            pc.maxHLog = Math.max(0, maxHLog);
            if (guardedSession != null) {
                guardedSession.onWindowLimitsChanged(winId, pc.minWLog, pc.minHLog, pc.maxWLog, pc.maxHLog);
            }
        });
    }

    @Override
    public void onDesktopVsyncRequest() {
        if (!destroyed && !paused && !sinkSuspended && ownerToken > 0L
                && vsyncPostPending.compareAndSet(false, true)) {
            WaylandServer.MAIN.post(this);
        }
    }

    /* ======================== WaylandWindowRegistry.DesktopHostBridge ======================== */

    @Override public boolean isDesktopHostAlive() { return !destroyed && bridgeRegistered && act.isHostAlive(); }
    @Override public Activity getDesktopHostActivity() { return act; }

    @Override public void onDesktopWindowOpened(int winId) {
        WaylandServer.WindowSnapshot s = !destroyed && winId > 0 ? WaylandWindowRegistry.getWindowSnapshot(winId) : null;
        if (s != null && guardedSession != null) { guardedSession.onWindowOpened(toWindowMeta(s)); requestFrame(); }
    }

    @Override public void onDesktopWindowMetaChanged(int winId) {
        WaylandServer.WindowSnapshot s = !destroyed && winId > 0 ? WaylandWindowRegistry.getWindowSnapshot(winId) : null;
        if (s != null && guardedSession != null) { guardedSession.onWindowMetaChanged(toWindowMeta(s)); requestFrame(); }
    }

    @Override public void onDesktopWindowClientSizeChanged(int winId, int clientW, int clientH) {
        if (!destroyed && winId > 0 && guardedSession != null) {
            guardedSession.onWindowClientSizeChanged(winId, clientW, clientH);
            requestFrame();
        }
    }

    @Override
    public void onDesktopWindowClosed(int winId) {
        if (destroyed || winId <= 0) return;
        protoCache.remove(winId);
        for (int i = popupToWin.size() - 1; i >= 0; i--) {
            if (popupToWin.valueAt(i) == winId) popupToWin.removeAt(i);
        }
        removeConfiguredWindow(winId);
        if (emuTouchWinId == winId) { emuTouchWinId = 0; emuTouchPopupId = 0; emuTouchPid = -1; }
        if (focusedWinId == winId) { focusedWinId = 0; act.onFocusedWinChanged(winId, 0); }
        if (imeTargetWinId == winId) {
            imeTargetWinId = 0;
            if (act.isHostAlive()) act.ime.onActiveWindowChanged(0, 0, 0, 0, false);
        }
        if (guardedSession != null) { guardedSession.onWindowClosed(winId); requestFrame(); }
    }

    @Override public void onDesktopWindowActivateRequested(int winId) {
        if (!destroyed && winId > 0 && guardedSession != null) { guardedSession.onWindowActivateRequested(winId); requestFrame(); }
    }

    @Override public void onDesktopPopupOpened(int winId, int popupId, int x, int y, int w, int h) {
        if (destroyed || winId <= 0 || popupId <= 0) return;
        popupToWin.put(popupId, winId);
        if (guardedSession != null) { guardedSession.onPopupOpened(winId, popupId, x, y, w, h); requestFrame(); }
    }

    @Override public void onDesktopPopupClosed(int winId, int popupId) {
        if (destroyed || popupId <= 0) return;
        popupToWin.delete(popupId);
        if (guardedSession != null) { guardedSession.onPopupClosed(winId, popupId); requestFrame(); }
    }

    @Override public void onDesktopImeState(int winId, int state, int hint, int purpose, boolean suppressAuto) {
        if (destroyed || winId <= 0) return;
        if (guardedSession != null) guardedSession.onImeStateChanged(winId, state != 0, hint, purpose);
        if (winId == getEffectiveImeWinId() && act.isHostAlive()) act.ime.onImeState(state, hint, purpose, suppressAuto);
    }

    @Override public void onDesktopImeSurrounding(int winId, byte[] utf8, int cursorByte, int anchorByte, int cause) {
        if (!destroyed && winId > 0 && winId == getEffectiveImeWinId() && act.isHostAlive()) {
            act.ime.onImeSurrounding(utf8, cursorByte, anchorByte, cause);
        }
    }

    @Override public void onDesktopImeCursor(int winId, int x, int y, int w, int h) {
        if (destroyed || winId <= 0) return;
        if (guardedSession != null) guardedSession.onImeCursorChanged(winId, x, y, w, h);
        if (winId == getEffectiveImeWinId() && act.isHostAlive()) act.ime.onImeCursor(x, y, w, h);
    }

    @Override public void onDesktopPointerLockChanged(int winId, boolean locked) {
        if (destroyed || winId <= 0) return;
        if (guardedSession != null) guardedSession.onPointerLockChanged(winId, locked);
        if (winId == focusedWinId && act.isHostAlive()) act.input.onPointerLockChanged(locked);
    }

    @Override public void onDesktopReattachWindow(int winId) { onDesktopWindowOpened(winId); }
    @Override public void onDesktopDisplaySettingsChanged() { if (!destroyed) act.onDisplaySettingsChanged(); }
    @Override public void onDesktopServerStopped() { if (!destroyed) act.exitDesktop(DesktopHost.EXIT_USER_REQUEST, "wayland_stopped"); }

    /* ======================== DesktopPluginManager.LifecycleListener ======================== */

    private void onHotReloadTimeout() {
        if (!waitingHotReload || destroyed) return;
        waitingHotReload = false;
        if (guardedSession == null) act.exitDesktop(DesktopHost.EXIT_FALLBACK_ROOTLESS, "plugin_reload_timeout");
    }

    @Override
    public void onPluginUnloaded(long newSessionGen, boolean replacing, String reason) {
        if (destroyed) return;
        destroySessionOnly(true);
        loadedPlugin = null;
        WaylandServer.MAIN.removeCallbacks(hotReloadTimeoutTask);
        if (replacing) {
            waitingHotReload = true;
            WaylandServer.MAIN.postDelayed(hotReloadTimeoutTask, HOT_RELOAD_TIMEOUT_MS);
        } else {
            waitingHotReload = false;
            act.exitDesktop(DesktopHost.EXIT_FALLBACK_ROOTLESS, reason != null ? reason : "plugin_unloaded");
        }
    }

    @Override
    public void onPluginReloaded(long newSessionGen, DesktopPluginManager.LoadedPlugin plugin) {
        if (destroyed || plugin == null) return;
        waitingHotReload = false;
        WaylandServer.MAIN.removeCallbacks(hotReloadTimeoutTask);
        if (lastHostInfo != null && ownerToken > 0L && !attachPluginSession(plugin, lastHostInfo)) {
            act.exitDesktop(DesktopHost.EXIT_FALLBACK_ROOTLESS, "plugin_reload_session_failed");
        }
    }

    @Override
    public void onTrimMemory(int level) {
        if (destroyed) return;
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) stagingBuf = null;
        if (guardedSession != null) guardedSession.onTrimMemory(level);
    }

    /* ======================== SurfaceSinkArbiter.OwnerCallbacks ======================== */

    @Override
    public void onSuspended(int byOwner) {
        sinkSuspended = true;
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
