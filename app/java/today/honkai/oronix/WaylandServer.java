package today.honkai.oronix;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Surface;
import android.view.WindowManager;
import java.io.File;
import java.util.List;

/**
 * Rootless Wayland bridge coordinating libwlbridge.so with one WaylandActivity per xdg_toplevel.
 * Shared across concurrently running Linux instances via reference counting.
 */
final class WaylandServer {
    static final String TAG = "OronixWL";
    static final Handler MAIN = new Handler(Looper.getMainLooper());
    static final int MODAL_LEGACY_UNKNOWN = 0;
    static final int MODAL_EXPLICIT_FALSE = 1;
    static final int MODAL_EXPLICIT_TRUE = 2;
    static final int WIN_FLAG_UNMAXIMIZED = 1;
    static final int WIN_FLAG_EXTERNAL_VSYNC = 2;
    static final int PTR_GESTURE_SWIPE = 1;
    static final int PTR_GESTURE_PINCH = 2;
    static final int PTR_GESTURE_HOLD = 3;

    interface WindowListener {
        void onWindowOpened(int winId, String title, String appId, String instanceId);
        void onWindowClosed(int winId);
        default void onWindowActivated(int winId, String appKey, String appId, String instanceId) {}
        default void onWindowChanged(int winId) {}
    }

    static final class WindowSnapshot {
        final int winId;
        final String title;
        final String appId;
        final String appKey;
        final String instanceId;
        final int parentWinId;
        final int modalMode;
        final int clientPid;
        final int clientPgid;
        final int clientSid;
        final boolean isX11;
        final boolean hasActivity;
        final boolean projected;
        final boolean pendingBal;
        final boolean closeRequested;
        final long lastActiveSeq;
        final Bitmap icon;
        final String windowSize;
        final int clientW;
        final int clientH;

        WindowSnapshot(int winId, String title, String appId, String appKey, String instanceId,
                       int parentWinId, int modalMode, int clientPid, int clientPgid, int clientSid,
                       boolean isX11, boolean hasActivity, boolean pendingBal, boolean closeRequested,
                       long lastActiveSeq, Bitmap icon, String windowSize, int clientW, int clientH) {
            this(winId, title, appId, appKey, instanceId, parentWinId, modalMode, clientPid,
                clientPgid, clientSid, isX11, hasActivity, false, pendingBal, closeRequested,
                lastActiveSeq, icon, windowSize, clientW, clientH);
        }

        WindowSnapshot(int winId, String title, String appId, String appKey, String instanceId,
                       int parentWinId, int modalMode, int clientPid, int clientPgid, int clientSid,
                       boolean isX11, boolean hasActivity, boolean projected, boolean pendingBal,
                       boolean closeRequested, long lastActiveSeq, Bitmap icon, String windowSize,
                       int clientW, int clientH) {
            this.winId = winId;
            this.title = title != null ? title : "";
            this.appId = appId != null ? appId : "";
            this.appKey = appKey != null ? appKey : "";
            this.instanceId = instanceId != null ? instanceId : "";
            this.parentWinId = parentWinId;
            this.modalMode = modalMode;
            this.clientPid = clientPid;
            this.clientPgid = clientPgid;
            this.clientSid = clientSid;
            this.isX11 = isX11;
            this.hasActivity = hasActivity;
            this.projected = projected;
            this.pendingBal = pendingBal;
            this.closeRequested = closeRequested;
            this.lastActiveSeq = lastActiveSeq;
            this.icon = icon;
            this.windowSize = windowSize != null ? windowSize : "";
            this.clientW = clientW;
            this.clientH = clientH;
        }
    }

    private static Context appCtx;
    private static volatile int dispScale120 = 120;
    private static volatile float targetRefreshHz = 60f;
    private static volatile boolean started = false;
    private static volatile int lastGpuFlags = -1;
    private static int refCount = 0;
    private static String lastSocketPath;

    static {
        System.loadLibrary("wlbridge");
    }

    static Context appContext() { return appCtx; }
    static int dispScale120() { return dispScale120; }

    static void addWindowListener(WindowListener l) {
        WaylandWindowRegistry.addWindowListener(l);
    }

    static void removeWindowListener(WindowListener l) {
        WaylandWindowRegistry.removeWindowListener(l);
    }

    /** Must be called on the main thread. Returns windows sorted by lastActiveSeq descending. */
    static List<WindowSnapshot> listWindows(String instIdFilter) {
        return WaylandWindowRegistry.listWindows(instIdFilter);
    }

    static void registerPendingLaunch(String instanceId, String appKey, String wmClass,
                                      String execBase, String title, Bitmap icon) {
        WaylandWindowRegistry.registerPendingLaunch(instanceId, appKey, wmClass, execBase, title, icon);
    }

    static int scale120FromDensity(float density) {
        return Math.max(120, Math.round(density * 120f));
    }

    static float targetRefreshHz() { return targetRefreshHz; }
    static boolean isRunning() { return started; }

    static DesktopLogic.DisplayRefreshChoice queryDisplayRefresh(Display d) {
        if (d == null) {
            return DesktopLogic.selectPreferredDisplayMode(null, null, targetRefreshHz);
        }
        Display.Mode cur = d.getMode();
        DesktopLogic.DisplayModeSpec curSpec = cur != null
            ? new DesktopLogic.DisplayModeSpec(
                cur.getModeId(), cur.getPhysicalWidth(), cur.getPhysicalHeight(), cur.getRefreshRate())
            : null;
        Display.Mode[] rawModes = d.getSupportedModes();
        DesktopLogic.DisplayModeSpec[] supported = null;
        if (rawModes != null && rawModes.length > 0) {
            supported = new DesktopLogic.DisplayModeSpec[rawModes.length];
            for (int i = 0; i < rawModes.length; i++) {
                Display.Mode m = rawModes[i];
                if (m != null) {
                    supported[i] = new DesktopLogic.DisplayModeSpec(
                        m.getModeId(), m.getPhysicalWidth(), m.getPhysicalHeight(), m.getRefreshRate());
                }
            }
        }
        return DesktopLogic.selectPreferredDisplayMode(curSpec, supported, d.getRefreshRate());
    }
    static int windowCount() { return WaylandWindowRegistry.windowCount(); }

    static boolean hasImportedTurnip(Context ctx) {
        File f = Distro.hostTurnipFile(ctx);
        return f.isFile() && f.length() > 0;
    }

    static synchronized void clearCachedGpuFlags() {
        if (!started) lastGpuFlags = -1;
    }

    static boolean isGpuAvailable() {
        return started && (nativeGpuStatus() & 1) != 0;
    }

    static boolean hasSurfaceControl() {
        return started && (nativeGpuStatus() & 8) != 0;
    }

    static String gpuShortLabel(Context ctx) {
        int f = started ? nativeGpuStatus() : lastGpuFlags;
        if (f >= 0) {
            if ((f & 1) == 0) return "wl_shm";
            return (f & 2) != 0 ? "Turnip UBWC" : I18n.t(S.wl_gpu_turnip_linear);
        }
        return (hasImportedTurnip(ctx) && Distro.hostTurnipBlockedError(ctx).isEmpty()) ? I18n.t(S.wl_gpu_turnip_ready) : "wl_shm";
    }

    static String gpuStatusLabel(Context ctx) {
        if (!started) {
            String err = Distro.hostTurnipBlockedError(ctx);
            if (!err.isEmpty()) return I18n.t(S.wl_gpu_idle_blocked, err);
            return hasImportedTurnip(ctx) ? I18n.t(S.wl_gpu_idle_installed) : I18n.t(S.wl_gpu_idle_shm);
        }
        int f = nativeGpuStatus();
        lastGpuFlags = f;
        if ((f & 1) == 0) {
            String err = Distro.hostTurnipBlockedError(ctx);
            return err.isEmpty() ? I18n.t(S.wl_gpu_shm_only) : I18n.t(S.wl_gpu_shm_failed, err);
        }
        return "Turnip dmabuf (" + ((f & 2) != 0 ? "UBWC" : "linear")
            + ", " + ((f & 4) != 0 ? "async sync_fd" : "sync fence") + ")";
    }

    static synchronized boolean acquire(Context ctx, String socketPath) {
        lastSocketPath = socketPath;
        if (started) {
            refCount++;
            return true;
        }
        if (startInternal(ctx, socketPath)) {
            refCount = 1;
            AppLogStore.append("", AppLogStore.CAT_EVENT, "wayland",
                "Wayland compositor started (" + gpuStatusLabel(ctx) + ")");
            return true;
        }
        return false;
    }

    static synchronized void release() {
        if (refCount > 0) refCount--;
        if (refCount == 0 && started) {
            stopInternal();
            AppLogStore.append("", AppLogStore.CAT_EVENT, "wayland", "Wayland compositor stopped");
        }
    }

    static boolean restart(Context ctx) {
        boolean ok;
        synchronized (WaylandServer.class) {
            if (refCount <= 0 || lastSocketPath == null) return false;
            stopInternal();
            ok = startInternal(ctx, lastSocketPath);
            AppLogStore.append("", AppLogStore.CAT_EVENT, "wayland",
                ok ? "Wayland compositor restarted" : "Wayland compositor restart failed");
        }
        if (ok) LinuxService.onWaylandRestarted();
        return ok;
    }

    static Activity foregroundActivity() {
        return WaylandTaskController.foregroundActivity();
    }

    static void setForeground(Activity a, boolean resumed) {
        WaylandTaskController.setForeground(a, resumed);
    }

    @SuppressWarnings("deprecation")
    private static boolean startInternal(Context ctx, String socketPath) {
        appCtx = ctx.getApplicationContext();
        WindowManager wm = (WindowManager) appCtx.getSystemService(Context.WINDOW_SERVICE);
        DisplayMetrics dm = new DisplayMetrics();
        int w = 1920, h = 1080;
        DesktopLogic.DisplayRefreshChoice refreshChoice =
            DesktopLogic.selectPreferredDisplayMode(null, null, DesktopLogic.DEFAULT_REFRESH_HZ);
        if (wm != null) {
            Display d = wm.getDefaultDisplay();
            if (d != null) {
                d.getRealMetrics(dm);
                w = dm.widthPixels;
                h = dm.heightPixels;
                refreshChoice = queryDisplayRefresh(d);
            }
        }
        if (dm.density <= 0f) dm = appCtx.getResources().getDisplayMetrics();
        int s120 = scale120FromDensity(dm.density);
        int refreshMhz = refreshChoice.refreshMhz();
        int mmW = dm.xdpi > 0f ? Math.round(w * 25.4f / dm.xdpi) : Math.round(w * 25.4f / (dm.density * 160f));
        int mmH = dm.ydpi > 0f ? Math.round(h * 25.4f / dm.ydpi) : Math.round(h * 25.4f / (dm.density * 160f));
        dispScale120 = s120;
        targetRefreshHz = refreshChoice.refreshHz;
        Distro.HostTurnipAttempt attempt = Distro.beginHostTurnipLoad(appCtx);
        if (attempt != null && attempt.justTripped) {
            AppLogStore.append("", AppLogStore.CAT_EVENT, "wayland",
                "Imported host Turnip crashed on last load; circuit breaker tripped and fell back");
        }
        String customPath = attempt != null ? attempt.path : null;
        boolean ok = false;
        try {
            ok = nativeStart(socketPath, w, h, mmW, mmH, s120, refreshMhz, customPath);
        } finally {
            if (customPath != null) {
                int f = nativeGpuStatus();
                boolean customLoaded = ok && (f & 1) != 0;
                String err = customLoaded ? "" : nativeGpuError();
                Distro.finishHostTurnipLoad(appCtx, attempt.sha, customLoaded, err);
                if (!customLoaded) {
                    AppLogStore.append("", AppLogStore.CAT_EVENT, "wayland",
                        "Imported host Turnip failed to load; circuit breaker tripped: " + (err != null && !err.isEmpty() ? err : "unknown"));
                }
            }
        }
        started = ok;
        if (started) {
            lastGpuFlags = nativeGpuStatus();
            nativeSetTabletCursorMode(
                GraphicsTabletLogic.cursorStyleToNativeInt(Distro.getExtTabletCursorStyle(appCtx)));
            boolean wantHud;
            synchronized (HUD_LOCK) { wantHud = hudActiveCount > 0; }
            if (wantHud) nativeSetHudEnabled(true);
            WaylandClipboardBridge.onServerStarted(appCtx);
            WaylandClipboardBridge.registerListener();
            WaylandWindowRegistry.onServerStarted();
        }
        return started;
    }

    private static void stopInternal() {
        if (!started) return;
        started = false;
        synchronized (HUD_LOCK) { hudActiveCount = 0; }
        nativeStop();
        WaylandWindowRegistry.resetWindowCount();
        MAIN.post(() -> {
            WaylandClipboardBridge.resetOnStop();
            WaylandWindowRegistry.clearAllOnStop();
            WaylandTaskController.resetOnStop();
            WaylandWindowRegistry.notifyWindowChanged(0);
        });
    }

    static Bitmap getWindowIcon(int winId) {
        return WaylandWindowRegistry.getWindowIcon(winId);
    }

    static String registerActivity(int winId, WaylandActivity act) {
        return WaylandWindowRegistry.registerActivity(winId, act);
    }

    static void unregisterActivity(int winId, WaylandActivity act) {
        WaylandWindowRegistry.unregisterActivity(winId, act);
    }

    static String effectiveWindowSize(int winId) {
        return WaylandWindowRegistry.effectiveWindowSize(winId);
    }

    static int windowClientWidth(int winId) {
        return WaylandWindowRegistry.windowClientWidth(winId);
    }

    static int windowClientHeight(int winId) {
        return WaylandWindowRegistry.windowClientHeight(winId);
    }

    static void setLiveWindowSize(int winId, String spec) {
        WaylandWindowRegistry.setLiveWindowSize(winId, spec);
    }

    static void attachSurface(int winId, Surface surface, int dispW, int dispH,
                              int virtW, int virtH, boolean unmaximized, float density) {
        WaylandWindowRegistry.attachSurface(winId, surface, dispW, dispH, virtW, virtH, unmaximized, density);
    }

    static void attachSurfaceNative(int winId, Surface surface, int dispW, int dispH,
                                    int virtW, int virtH, int scale120, int flags) {
        nativeAttachSurface(winId, surface, dispW, dispH, virtW, virtH, scale120, flags);
    }

    static void applyOrientation(Activity act, String orient, boolean allowReset) {
        WaylandWindowRegistry.applyOrientation(act, orient, allowReset);
    }

    static void refreshAppOverrides(Instance inst) {
        WaylandWindowRegistry.refreshAppOverrides(inst);
    }

    static boolean isWindowImeOverlay(Context ctx, int winId) {
        return WaylandWindowRegistry.isWindowImeOverlay(ctx, winId);
    }

    static boolean isWindowAutoImeDisabled(int winId) {
        return WaylandWindowRegistry.isWindowAutoImeDisabled(winId);
    }

    static String windowBackMode(Context ctx, int winId) {
        return WaylandWindowRegistry.windowBackMode(ctx, winId);
    }

    static boolean hasParentWindow(int winId) {
        return WaylandWindowRegistry.hasParentWindow(winId);
    }

    static void moveWindowChainToBack(int winId, WaylandActivity act) {
        WaylandTaskController.moveWindowChainToBack(winId, act);
    }

    static void refreshDisplaySettings() {
        WaylandWindowRegistry.refreshDisplaySettings();
    }

    static void detachSurface(int winId) { nativeDetachSurface(winId); }

    static boolean detachSurfaceIfMatch(int winId, Surface expectedSurface) {
        return started && winId > 0 && expectedSurface != null && nativeDetachSurfaceIfMatch(winId, expectedSurface);
    }

    static void updateDisplayInfo(int w, int h, int mmW, int mmH, int scale120, int refreshMhz) {
        if (started && w > 0 && h > 0) {
            nativeUpdateDisplayInfo(w, h, mmW, mmH, scale120, refreshMhz);
        }
    }

    @SuppressWarnings("deprecation")
    static void restoreDefaultDisplayInfo() {
        Context ctx = appCtx;
        if (!started || ctx == null) return;
        Display d = null;
        DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        if (dm != null) d = dm.getDisplay(Display.DEFAULT_DISPLAY);
        if (d == null) {
            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) d = wm.getDefaultDisplay();
        }
        DisplayMetrics metrics = new DisplayMetrics();
        int w = 1920, h = 1080;
        DesktopLogic.DisplayRefreshChoice refreshChoice =
            DesktopLogic.selectPreferredDisplayMode(null, null, DesktopLogic.DEFAULT_REFRESH_HZ);
        if (d != null) {
            d.getRealMetrics(metrics);
            w = metrics.widthPixels;
            h = metrics.heightPixels;
            refreshChoice = queryDisplayRefresh(d);
        }
        if (metrics.density <= 0f) metrics = ctx.getResources().getDisplayMetrics();
        int s120 = scale120FromDensity(metrics.density);
        int refreshMhz = refreshChoice.refreshMhz();
        int mmW = metrics.xdpi > 0f ? Math.round(w * 25.4f / metrics.xdpi) : Math.round(w * 25.4f / (metrics.density * 160f));
        int mmH = metrics.ydpi > 0f ? Math.round(h * 25.4f / metrics.ydpi) : Math.round(h * 25.4f / (metrics.density * 160f));
        dispScale120 = s120;
        targetRefreshHz = refreshChoice.refreshHz;
        nativeUpdateDisplayInfo(w, h, mmW, mmH, s120, refreshMhz);
    }

    static void setFocus(int winId, boolean focused) { nativeSetFocus(winId, focused); }
    static void setWindowRefreshRate(int winId, float refreshHz) {
        if (started && winId > 0) nativeSetWindowRefreshRate(winId, refreshHz);
    }

    static void requestClose(int winId) {
        boolean notify = WaylandWindowRegistry.markCloseRequested(winId);
        nativeRequestClose(winId);
        if (notify) WaylandWindowRegistry.notifyWindowChanged(winId);
    }

    static void onVsync(int winId, int timeMs) { nativeVsync(winId, timeMs); }

    static void pointer(int winId, int popupId, int kind, int timeMs, float x, float y, int arg) {
        if (kind == 1 || kind == 5) WaylandWindowRegistry.markInteracted(winId);
        nativePointer(winId, popupId, kind, timeMs, x, y, arg);
    }

    static void pointerRelative(int winId, float dx, float dy, long timeUs) {
        if (started && winId > 0) nativePointerRelative(winId, dx, dy, timeUs);
    }

    static void unlockPointer(int winId) {
        if (started && winId > 0) nativePointerUnlock(winId);
    }

    static boolean hasActivePointerConstraint(int winId) {
        return started && winId > 0 && nativeHasActivePointerConstraint(winId);
    }

    static boolean hasPointerGestures(int winId) {
        return started && winId > 0 && nativeHasPointerGestures(winId);
    }

    static boolean hasPointerPinch(int winId) {
        return started && winId > 0 && nativeHasPointerPinch(winId);
    }

    static void pointerGesture(int winId, int popupId, int kind, int phase, int timeMs, int fingers,
                               float x, float y, float dx, float dy, float scale, float rotation) {
        if (!started || winId <= 0) return;
        if (phase == 0) WaylandWindowRegistry.markInteracted(winId);
        nativePointerGesture(winId, popupId, kind, phase, timeMs, fingers, x, y, dx, dy, scale, rotation);
    }

    static void setSoftCursor(int winId, boolean enabled) {
        if (started && winId > 0) nativeSetSoftCursor(winId, enabled);
    }

    static void setTabletCursorMode(int mode) {
        if (started) nativeSetTabletCursorMode(mode);
    }

    static void pointerMoveDelta(int winId, int timeMs, float dxLog, float dyLog) {
        if (started && winId > 0) nativePointerMoveDelta(winId, timeMs, dxLog, dyLog);
    }

    static void pointerButtonAtCursor(int winId, int timeMs, int button, boolean down) {
        if (!started || winId <= 0) return;
        if (down) WaylandWindowRegistry.markInteracted(winId);
        nativePointerButtonAtCursor(winId, timeMs, button, down);
    }

    static void pointerAxisAtCursor(int winId, int timeMs, float vAxisLog, float hAxisLog, int axisFlags) {
        if (started && winId > 0) nativePointerAxisAtCursor(winId, timeMs, vAxisLog, hAxisLog, axisFlags);
    }

    static void pointerCtrlWheelAtCursor(int winId, int timeMs, int discreteSteps) {
        if (!started || winId <= 0 || discreteSteps == 0) return;
        WaylandWindowRegistry.markInteracted(winId);
        nativePointerCtrlWheelAtCursor(winId, timeMs, discreteSteps);
    }

    static void pointerGestureAtCursor(int winId, int kind, int phase, int timeMs, int fingers,
                                       float dxLog, float dyLog, float scale, float rotation) {
        if (!started || winId <= 0) return;
        if (phase == 0) WaylandWindowRegistry.markInteracted(winId);
        nativePointerGestureAtCursor(winId, kind, phase, timeMs, fingers, dxLog, dyLog, scale, rotation);
    }

    static boolean getSoftCursorPos(int winId, float[] outXY) {
        if (!started || winId <= 0) {
            if (outXY != null && outXY.length >= 2) { outXY[0] = -1f; outXY[1] = -1f; }
            return false;
        }
        return nativeGetSoftCursorPos(winId, outXY);
    }

    static boolean hasTouch(int winId) { return started && winId > 0 && nativeHasTouch(winId); }
    static boolean hasTextInput(int winId) { return started && winId > 0 && nativeHasTextInput(winId); }
    static boolean hasTablet(int winId) { return started && winId > 0 && nativeHasTablet(winId); }

    static String instanceIdForWindow(int winId) {
        return WaylandWindowRegistry.instanceIdForWindow(winId);
    }

    static int clientPid(int winId) {
        return started && winId > 0 ? nativeClientPid(winId) : 0;
    }

    static boolean isX11Window(int winId) {
        return WaylandWindowRegistry.isX11Window(winId);
    }

    static String resolveInstanceIdForWindow(int winId) {
        return WaylandWindowRegistry.resolveInstanceIdForWindow(winId);
    }

    static String windowTitle(int winId) {
        return WaylandWindowRegistry.windowTitle(winId);
    }

    static String windowAppId(int winId) {
        return WaylandWindowRegistry.windowAppId(winId);
    }

    static boolean dndEnter(int winId, float x, float y, String[] mimes) {
        return started && winId > 0 && nativeDndEnter(winId, x, y, mimes);
    }

    static boolean dndMotion(int winId, int timeMs, float x, float y) {
        return started && winId > 0 && nativeDndMotion(winId, timeMs, x, y);
    }

    static void dndLeave(int winId) {
        if (started && winId > 0) nativeDndLeave(winId);
    }

    static boolean dndDrop(int winId, float x, float y, List<DndLogic.PayloadEntry> entries) {
        if (!started || winId <= 0 || entries == null || entries.isEmpty()) return false;
        int n = Math.min(entries.size(), DndLogic.MAX_OFFER_MIMES);
        String[] mimes = new String[n];
        byte[][] payloads = new byte[n][];
        String[] filePaths = new String[n];
        for (int i = 0; i < n; i++) {
            DndLogic.PayloadEntry e = entries.get(i);
            if (e == null) continue;
            mimes[i] = e.mime;
            payloads[i] = e.bytes;
            filePaths[i] = e.file != null ? e.file.getAbsolutePath() : null;
        }
        return nativeDndDrop(winId, x, y, mimes, payloads, filePaths);
    }

    static void touch(int winId, int popupId, int kind, int timeMs, int pid, float x, float y) {
        if (kind == 0) WaylandWindowRegistry.markInteracted(winId);
        nativeTouch(winId, popupId, kind, timeMs, pid, x, y);
    }

    static void tablet(int winId, int popupId, int kind, int toolKind, int timeMs,
                       float x, float y, float pressure, float distance,
                       float tiltXDeg, float tiltYDeg, int buttons) {
        if (kind == 1 || buttons != 0) WaylandWindowRegistry.markInteracted(winId);
        nativeTablet(winId, popupId, kind, toolKind, timeMs, x, y, pressure, distance, tiltXDeg, tiltYDeg, buttons);
    }

    static void key(int winId, int timeMs, int evdevKey, int state, int modsDepressed, int modsLocked) {
        if (state == 1) WaylandWindowRegistry.markInteracted(winId);
        nativeKey(winId, timeMs, evdevKey, state, modsDepressed, modsLocked);
    }

    static void setVirtualModifiers(int winId, int virtMask) {
        if (!started || winId <= 0) return;
        if (virtMask != 0) WaylandWindowRegistry.markInteracted(winId);
        nativeSetVirtualModifiers(winId, virtMask);
    }

    static void attachPopupSurface(int popupId, Surface surface, int w, int h) {
        nativeAttachPopupSurface(popupId, surface, w, h);
    }

    static void detachPopupSurface(int popupId) { nativeDetachPopupSurface(popupId); }
    static boolean dismissPopups(int winId) { return nativeDismissPopups(winId); }

    static void imeUpdate(int winId, int delBefore, int delAfter,
                          byte[] commitUtf8, byte[] preeditUtf8, int preeditCursor) {
        WaylandWindowRegistry.markInteracted(winId);
        nativeImeUpdate(winId, delBefore, delAfter, commitUtf8, preeditUtf8, preeditCursor);
    }

    static void setHostClipboardNative(byte[] utf8) {
        nativeSetHostClipboard(utf8);
    }

    static void setClipboardDirNative(String dir) {
        if (started) nativeSetClipboardDir(dir);
    }

    static int selectionGen() {
        return started ? nativeSelectionGen() : 0;
    }

    static boolean setHostClipboardRichNative(int expectedGen, byte[] utf8,
                                              String[] mimes, String[] filePaths) {
        return started && nativeSetHostClipboardRich(expectedGen, utf8, mimes, filePaths);
    }

    static void syncClipboardFromAndroid(Context ctx) {
        WaylandClipboardBridge.syncClipboardFromAndroid(ctx);
    }

    /** Must be called on the main thread while fg is in the foreground. */
    static boolean bringToFront(Activity fg, int winId) {
        return WaylandTaskController.bringToFront(fg, winId, false);
    }

    /** Must be called on the main thread while fg is in the foreground. */
    static boolean bringToFront(Activity fg, int winId, boolean explicitUserChoice) {
        return WaylandTaskController.bringToFront(fg, winId, explicitUserChoice);
    }

    /** Must be called on the main thread while fg is in the foreground (e.g. ShortcutLaunchActivity). */
    static boolean launchPendingBalWindow(Activity fg, String instId, String appKey,
                                          String wmClass, String execBase) {
        return WaylandTaskController.launchPendingBalWindow(fg, instId, appKey, wmClass, execBase);
    }

    /** Must be called on the main thread while fg is in the foreground (e.g. ShortcutLaunchActivity). */
    static boolean activateExistingWindow(Activity fg, String instId, String appKey,
                                          String wmClass, String execBase) {
        return WaylandTaskController.activateExistingWindow(fg, instId, appKey, wmClass, execBase);
    }

    static void refreshNotificationChannel(Context ctx) {
        WaylandTaskController.refreshNotificationChannel(ctx);
    }

    static void cancelHandoff(WaylandActivity act) {
        WaylandTaskController.cancelHandoff(act);
    }

    /* --- Called from native libwlbridge.so --- */

    static void onWindowOpen(int winId, String title, String appId) {
        WaylandTaskController.onWindowOpen(winId, title, appId);
    }

    static void onWindowClose(int winId) {
        WaylandTaskController.onWindowClose(winId);
    }

    static void onWindowTitle(int winId, String title) {
        WaylandWindowRegistry.onWindowTitle(winId, title);
    }

    static void onWindowAppId(int winId, String appId) {
        WaylandWindowRegistry.onWindowAppId(winId, appId);
    }

    static void onWindowActivate(int winId) {
        WaylandTaskController.onWindowActivate(winId);
    }

    static void onWindowParent(int winId, int parentWinId) {
        WaylandTaskController.onWindowParent(winId, parentWinId);
    }

    static void onWindowClientSize(int winId, int w, int h) {
        WaylandWindowRegistry.onWindowClientSize(winId, w, h);
    }

    static void onRequestVsync(int winId) {
        WaylandWindowRegistry.onRequestVsync(winId);
    }

    static void onPopupOpen(int popupId, int winId, int x, int y, int w, int h) {
        WaylandWindowRegistry.onPopupOpen(popupId, winId, x, y, w, h);
    }

    static void onPopupClose(int popupId) {
        WaylandWindowRegistry.onPopupClose(popupId);
    }

    static void onPopupUpdate(int popupId, int x, int y, int w, int h) {
        WaylandWindowRegistry.onPopupUpdate(popupId, x, y, w, h);
    }

    static void onPopupRaise(int popupId) {
        WaylandWindowRegistry.onPopupRaise(popupId);
    }

    static void onGuestClipboard(byte[] utf8) {
        WaylandClipboardBridge.onGuestClipboard(utf8);
    }

    static void onGuestClipboardFile(int gen, String path, String mime) {
        WaylandClipboardBridge.onGuestClipboardFile(gen, path, mime);
    }

    static void onImeState(int winId, int state, int hint, int purpose, int curLogW, int curLogH) {
        WaylandWindowRegistry.onImeState(winId, state, hint, purpose, curLogW, curLogH);
    }

    static void onImeSurrounding(int winId, byte[] utf8, int cursorByte, int anchorByte, int cause) {
        WaylandWindowRegistry.onImeSurrounding(winId, utf8, cursorByte, anchorByte, cause);
    }

    static void onImeCursor(int winId, int x, int y, int w, int h) {
        WaylandWindowRegistry.onImeCursor(winId, x, y, w, h);
    }

    static void onPointerLock(int winId, boolean locked) {
        WaylandWindowRegistry.onPointerLock(winId, locked);
    }

    static void onWindowModal(int winId, int modalMode) {
        WaylandWindowRegistry.onWindowModal(winId, modalMode);
    }

    private static native int nativeGpuStatus();
    private static native String nativeGpuError();
    private static native boolean nativeStart(String path, int w, int h, int mmW, int mmH,
                                              int scale120, int refreshMhz, String customTurnipPath);
    private static native void nativeStop();
    private static native boolean nativeAttachSurface(
        int winId, Surface surface, int dispW, int dispH,
        int virtW, int virtH, int scale120, int flags);
    private static native void nativeDetachSurface(int winId);
    private static native boolean nativeDetachSurfaceIfMatch(int winId, Surface expectedSurface);
    private static native void nativeUpdateDisplayInfo(int w, int h, int mmW, int mmH, int scale120, int refreshMhz);
    private static native boolean nativeAttachPopupSurface(int popupId, Surface surface, int w, int h);
    private static native void nativeDetachPopupSurface(int popupId);
    private static native boolean nativeDismissPopups(int winId);
    private static native void nativeSetFocus(int winId, boolean focused);
    private static native void nativeSetWindowRefreshRate(int winId, float refreshHz);
    private static native void nativeRequestClose(int winId);
    private static native void nativeVsync(int winId, int timeMs);
    private static native void nativePointer(int winId, int popupId, int kind, int timeMs, float x, float y, int arg);
    private static native void nativePointerRelative(int winId, float dx, float dy, long timeUs);
    private static native void nativePointerUnlock(int winId);
    private static native boolean nativeHasActivePointerConstraint(int winId);
    private static native boolean nativeHasPointerGestures(int winId);
    private static native boolean nativeHasPointerPinch(int winId);
    private static native void nativePointerGesture(
        int winId, int popupId, int kind, int phase, int timeMs, int fingers,
        float x, float y, float dx, float dy, float scale, float rotation);
    private static native void nativeSetSoftCursor(int winId, boolean enabled);
    private static native void nativeSetTabletCursorMode(int mode);
    private static native void nativePointerMoveDelta(int winId, int timeMs, float dxLog, float dyLog);
    private static native void nativePointerButtonAtCursor(int winId, int timeMs, int button, boolean down);
    private static native void nativePointerAxisAtCursor(int winId, int timeMs, float vAxisLog, float hAxisLog, int axisFlags);
    private static native void nativePointerCtrlWheelAtCursor(int winId, int timeMs, int discreteSteps);
    private static native void nativePointerGestureAtCursor(
        int winId, int kind, int phase, int timeMs, int fingers,
        float dxLog, float dyLog, float scale, float rotation);
    private static native boolean nativeGetSoftCursorPos(int winId, float[] outXY);
    private static native boolean nativeHasTouch(int winId);
    private static native boolean nativeHasTextInput(int winId);
    private static native boolean nativeHasTablet(int winId);
    private static native void nativeTouch(int winId, int popupId, int kind, int timeMs, int pid, float x, float y);
    private static native void nativeTablet(int winId, int popupId, int kind, int toolKind, int timeMs,
                                            float x, float y, float pressure, float distance,
                                            float tiltXDeg, float tiltYDeg, int buttons);
    private static native void nativeKey(int winId, int timeMs, int evdevKey, int state, int modsDepressed, int modsLocked);
    private static native void nativeSetVirtualModifiers(int winId, int virtMask);
    private static native void nativeSetHostClipboard(byte[] utf8);
    private static native void nativeSetClipboardDir(String dir);
    private static native int nativeSelectionGen();
    private static native boolean nativeSetHostClipboardRich(int expectedGen, byte[] utf8,
                                                             String[] mimes, String[] filePaths);
    private static native void nativeImeUpdate(int winId, int delBefore, int delAfter,
                                               byte[] commitUtf8, byte[] preeditUtf8, int preeditCursor);
    private static native int nativeClientPid(int winId);
    private static native boolean nativeDndEnter(int winId, float x, float y, String[] mimes);
    private static native boolean nativeDndMotion(int winId, int timeMs, float x, float y);
    private static native void nativeDndLeave(int winId);
    private static native boolean nativeDndDrop(int winId, float x, float y,
                                                String[] mimes, byte[][] payloads, String[] filePaths);

    private static final Object HUD_LOCK = new Object();
    private static volatile int hudActiveCount = 0;

    static void acquireHud() {
        int c;
        synchronized (HUD_LOCK) {
            c = ++hudActiveCount;
        }
        if (c == 1 && started) nativeSetHudEnabled(true);
    }

    static void releaseHud() {
        int c;
        synchronized (HUD_LOCK) {
            if (hudActiveCount <= 0) return;
            c = --hudActiveCount;
        }
        if (c == 0 && started) nativeSetHudEnabled(false);
    }

    static long windowHudStats(int winId) {
        return started && winId > 0 ? nativeWindowHudStats(winId) : 0L;
    }

    private static native void nativeSetHudEnabled(boolean enabled);
    private static native long nativeWindowHudStats(int winId);
}
