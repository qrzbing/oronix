package today.honkai.oronix;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.system.Os;
import android.system.OsConstants;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.Surface;
import android.view.WindowManager;
import java.io.File;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.display.ViewportLayoutLogic;
import today.honkai.oronix.display.WaylandActivity;
import today.honkai.oronix.display.WaylandTaskController;
import today.honkai.oronix.display.WaylandWindowRegistry;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.gpu.TurnipLogic;
import today.honkai.oronix.gpu.TurnipStore;
import today.honkai.oronix.input.GraphicsTabletLogic;
import today.honkai.oronix.platform.CastServer;
import today.honkai.oronix.x11.DndLogic;
import today.honkai.oronix.x11.WaylandClipboardBridge;

/**
 * Rootless Wayland bridge coordinating libwlbridge.so with one WaylandActivity per xdg_toplevel.
 * Shared across concurrently running Linux instances via reference counting.
 */
public final class WaylandServer {
    public static final String TAG = "OronixWL";
    public static final Handler MAIN = new Handler(Looper.getMainLooper());
    public static final int MODAL_LEGACY_UNKNOWN = 0;
    public static final int MODAL_EXPLICIT_FALSE = 1;
    public static final int MODAL_EXPLICIT_TRUE = 2;
    public static final int WIN_FLAG_UNMAXIMIZED = 1;
    public static final int WIN_FLAG_EXTERNAL_VSYNC = 2;
    public static final int PTR_GESTURE_SWIPE = 1;
    public static final int PTR_GESTURE_PINCH = 2;
    static final int PTR_GESTURE_HOLD = 3;
    public static final int WLGPU_TARGET_CUSTOM_ICD = 1;
    public static final int WLGPU_TARGET_SYSVK = 2;
    public static final int GPU_FLAG_NEEDS_GUEST_SYNC = 1 << 9;
    public static final int GPU_FLAG_DMAHEAP_IMPORT = 1 << 10;
    public static final int SINK_MODE_ATLAS = 0;
    public static final int SINK_MODE_DESKTOP = 1;

    public interface DesktopCallbackListener {
        default void onWindowDecoration(int winId, boolean bound, int clientReqMode, int activeMode) {}
        default void onWindowToplevelRequest(int winId, int reqKind, int arg0, int arg1) {}
        default void onWindowLimits(int winId, int minWLog, int minHLog, int maxWLog, int maxHLog) {}
        default void onDesktopVsyncRequest() {}
    }

    private static volatile DesktopCallbackListener desktopCallbackListener;

    public static void setDesktopCallbackListener(DesktopCallbackListener listener) {
        desktopCallbackListener = listener;
    }

    public interface WmIpcListener {
        default void onWmClientState(boolean connected, String name) {}
        default void onWmFocusedWinChanged(int winId) {}
        default void onWmWinAction(int winId, int action) {}
        default void onWmHostAction(int action, int arg) {}
    }

    private static volatile WmIpcListener wmIpcListener;

    public static void setWmIpcListener(WmIpcListener listener) {
        wmIpcListener = listener;
    }

    public interface WindowListener {
        void onWindowOpened(int winId, String title, String appId, String instanceId);
        void onWindowClosed(int winId);
        default void onWindowActivated(int winId, String appKey, String appId, String instanceId) {}
        default void onWindowChanged(int winId) {}
    }

    public static final class WindowSnapshot {
        public final int winId;
        public final String title;
        public final String appId;
        public final String appKey;
        public final String instanceId;
        public final int parentWinId;
        public final int modalMode;
        public final int clientPid;
        public final int clientPgid;
        public final int clientSid;
        public final boolean isX11;
        public final boolean hasActivity;
        public final boolean projected;
        final boolean pendingBal;
        public final boolean closeRequested;
        public final long lastActiveSeq;
        public final Bitmap icon;
        public final String windowSize;
        public final int clientW;
        public final int clientH;

        public WindowSnapshot(int winId, String title, String appId, String appKey, String instanceId,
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
    private static volatile String lastSocketPath;

    private static volatile boolean nativeLoaded = false;

    private static final class Native {
        static {
            System.loadLibrary("wlbridge");
            nativeLoaded = true;
        }
        static void ensureLoaded() {}
    }

    public static Context appContext() { return appCtx; }
    public static int dispScale120() { return dispScale120; }

    public static void addWindowListener(WindowListener l) {
        WaylandWindowRegistry.addWindowListener(l);
    }

    public static void removeWindowListener(WindowListener l) {
        WaylandWindowRegistry.removeWindowListener(l);
    }

    /** Must be called on the main thread. Returns windows sorted by lastActiveSeq descending. */
    public static List<WindowSnapshot> listWindows(String instIdFilter) {
        return WaylandWindowRegistry.listWindows(instIdFilter);
    }

    public static void registerPendingLaunch(String instanceId, String appKey, String wmClass,
                                      String execBase, String title, Bitmap icon) {
        WaylandWindowRegistry.registerPendingLaunch(instanceId, appKey, wmClass, execBase, title, icon);
    }

    public static int scale120FromDensity(float density) {
        return Math.max(120, Math.round(density * 120f));
    }

    static float targetRefreshHz() { return targetRefreshHz; }
    public static boolean isRunning() { return started; }
    public static String socketPath() { return lastSocketPath; }

    private static boolean isUnixSocketPresent(File f) {
        if (f == null) return false;
        try {
            return OsConstants.S_ISSOCK(Os.lstat(f.getPath()).st_mode);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void ensureSocketParentDir(String socketPath) {
        if (socketPath == null || socketPath.isEmpty()) return;
        File parent = new File(socketPath).getParentFile();
        if (parent == null) return;
        if (PosixFs.ensurePrivateDirNoFollow(parent, 0700)) return;
        if (PosixFs.existsLstat(parent)) {
            PosixFs.deleteRecursive(parent);
            if (PosixFs.ensurePrivateDirNoFollow(parent, 0700)) return;
        }
        parent.mkdirs();
        try { Os.chmod(parent.getPath(), 0700); } catch (Throwable ignored) {}
    }

    public static ViewportLayoutLogic.DisplayRefreshChoice queryDisplayRefresh(Display d) {
        if (d == null) {
            return ViewportLayoutLogic.selectPreferredDisplayMode(null, null, targetRefreshHz);
        }
        Display.Mode cur = d.getMode();
        ViewportLayoutLogic.DisplayModeSpec curSpec = cur != null
            ? new ViewportLayoutLogic.DisplayModeSpec(
                cur.getModeId(), cur.getPhysicalWidth(), cur.getPhysicalHeight(), cur.getRefreshRate())
            : null;
        Display.Mode[] rawModes = d.getSupportedModes();
        ViewportLayoutLogic.DisplayModeSpec[] supported = null;
        if (rawModes != null && rawModes.length > 0) {
            supported = new ViewportLayoutLogic.DisplayModeSpec[rawModes.length];
            for (int i = 0; i < rawModes.length; i++) {
                Display.Mode m = rawModes[i];
                if (m != null) {
                    supported[i] = new ViewportLayoutLogic.DisplayModeSpec(
                        m.getModeId(), m.getPhysicalWidth(), m.getPhysicalHeight(), m.getRefreshRate());
                }
            }
        }
        return ViewportLayoutLogic.selectPreferredDisplayMode(curSpec, supported, d.getRefreshRate());
    }
    public static int windowCount() { return WaylandWindowRegistry.windowCount(); }

    static boolean hasImportedTurnip(Context ctx) {
        File f = TurnipStore.hostTurnipFile(ctx);
        return f.isFile() && f.length() > 0;
    }

    public static synchronized void clearCachedGpuFlags() {
        if (!started) lastGpuFlags = -1;
    }

    public static boolean isGpuAvailable() {
        return started && (nativeGpuStatus() & 1) != 0;
    }

    public static boolean needsGuestPresentSync() {
        return started && (nativeGpuStatus() & GPU_FLAG_NEEDS_GUEST_SYNC) != 0;
    }

    public static boolean hasDmaheapImport() {
        return started && (nativeGpuStatus() & GPU_FLAG_DMAHEAP_IMPORT) != 0;
    }

    /**
     * Read-only probe of Android {@code /system/lib64/libvulkan.so}.
     * Must be called off the UI thread (loads libwlbridge.so on demand; never alters compositor GPU state).
     */
    public static String probeSystemVulkan() {
        try {
            Native.ensureLoaded();
            String s = nativeProbeSystemVulkan();
            return s != null ? s.trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    /**
     * Returns up to {@code maxLines} recent in-process {@code libwlbridge.so} log lines
     * in chronological order. Never triggers {@code System.loadLibrary("wlbridge")} if the
     * library has not already been loaded.
     */
    public static List<String> recentNativeLogs(int maxLines) {
        if (!nativeLoaded || maxLines <= 0) return Collections.emptyList();
        try {
            String raw = nativeRecentLogs(maxLines);
            if (raw == null || raw.isEmpty()) return Collections.emptyList();
            String[] parts = raw.split("\n");
            List<String> out = new ArrayList<>(parts.length);
            for (String line : parts) {
                if (line != null && !line.isEmpty()) out.add(line);
            }
            return out;
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    static String gpuShortLabel(Context ctx) {
        int f = started ? nativeGpuStatus() : lastGpuFlags;
        if (f >= 0) {
            if ((f & 1) == 0) return "wl_shm";
            String backend = TurnipLogic.hostGpuBackendName(f);
            if ("Turnip".equals(backend)) {
                return (f & 2) != 0 ? "Turnip UBWC" : I18n.t(S.wl_gpu_turnip_linear);
            }
            return backend;
        }
        String mode = PrefsStore.getHostGpuMode(ctx);
        if (GuestConfigLogic.HOST_GPU_MODE_OFF.equals(mode)) return "wl_shm";
        boolean customAllowed = GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(mode)
            || GuestConfigLogic.HOST_GPU_MODE_CUSTOM.equals(mode);
        boolean sysAllowed = GuestConfigLogic.HOST_GPU_MODE_SYSTEM.equals(mode)
            || (GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(mode) && TurnipStore.isAutoSysVkEligible(ctx));
        boolean customReady = customAllowed && hasImportedTurnip(ctx)
            && TurnipStore.hostTurnipBlockedError(ctx).isEmpty();
        boolean sysReady = sysAllowed && TurnipStore.hasSystemVulkanFeature(ctx)
            && TurnipStore.hostSysVkBlockedError(ctx).isEmpty();
        if (sysReady && TurnipStore.shouldPreferSysVkBeforeCustomHost(ctx, mode)) {
            return I18n.t(S.wl_gpu_ready, "Vulkan");
        }
        if (customReady) {
            String fam = TurnipStore.activeHostDriverFamily(ctx);
            return TurnipLogic.FAMILY_PANVK.equals(fam)
                ? I18n.t(S.wl_gpu_ready, "PanVK")
                : I18n.t(S.wl_gpu_turnip_ready);
        }
        if (sysReady) {
            return I18n.t(S.wl_gpu_ready, "Vulkan");
        }
        return "wl_shm";
    }

    public static String gpuStatusLabel(Context ctx) {
        String mode = PrefsStore.getHostGpuMode(ctx);
        if (!started) {
            if (GuestConfigLogic.HOST_GPU_MODE_OFF.equals(mode)) return I18n.t(S.wl_gpu_idle_off);
            boolean customAllowed = GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(mode)
                || GuestConfigLogic.HOST_GPU_MODE_CUSTOM.equals(mode);
            boolean sysAllowed = GuestConfigLogic.HOST_GPU_MODE_SYSTEM.equals(mode)
                || (GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(mode) && TurnipStore.isAutoSysVkEligible(ctx));
            String customErr = customAllowed ? TurnipStore.hostTurnipBlockedError(ctx) : "";
            String sysErr = sysAllowed ? TurnipStore.hostSysVkBlockedError(ctx) : "";
            boolean customReady = customAllowed && hasImportedTurnip(ctx) && customErr.isEmpty();
            boolean sysReady = sysAllowed && TurnipStore.hasSystemVulkanFeature(ctx) && sysErr.isEmpty();
            if (sysAllowed && TurnipStore.shouldPreferSysVkBeforeCustomHost(ctx, mode)) {
                if (sysReady) return I18n.t(S.wl_gpu_idle_sysvk);
                if (customReady) return I18n.t(S.wl_gpu_idle_installed);
                if (!sysErr.isEmpty()) return I18n.t(S.wl_gpu_idle_blocked, sysErr);
                if (!customErr.isEmpty()) return I18n.t(S.wl_gpu_idle_blocked, customErr);
                return I18n.t(S.wl_gpu_idle_shm);
            }
            if (customReady) {
                return I18n.t(S.wl_gpu_idle_installed);
            }
            if (sysReady) {
                return I18n.t(S.wl_gpu_idle_sysvk);
            }
            if (!customErr.isEmpty()) return I18n.t(S.wl_gpu_idle_blocked, customErr);
            if (!sysErr.isEmpty()) return I18n.t(S.wl_gpu_idle_blocked, sysErr);
            return I18n.t(S.wl_gpu_idle_shm);
        }
        int f = nativeGpuStatus();
        lastGpuFlags = f;
        if ((f & 1) == 0) {
            if (GuestConfigLogic.HOST_GPU_MODE_OFF.equals(mode)) return I18n.t(S.wl_gpu_shm_only);
            String err = "";
            if (GuestConfigLogic.HOST_GPU_MODE_CUSTOM.equals(mode)) {
                err = TurnipStore.hostTurnipBlockedError(ctx);
            } else if (GuestConfigLogic.HOST_GPU_MODE_SYSTEM.equals(mode)) {
                err = TurnipStore.hostSysVkBlockedError(ctx);
            } else {
                err = TurnipStore.hostTurnipBlockedError(ctx);
                if (err.isEmpty()) err = TurnipStore.hostSysVkBlockedError(ctx);
            }
            return err.isEmpty() ? I18n.t(S.wl_gpu_shm_only) : I18n.t(S.wl_gpu_shm_failed, err);
        }
        String backend = TurnipLogic.hostGpuBackendName(f);
        String tiling = (f & 2) != 0 ? "UBWC" : ((f & 128) != 0 ? "linear/drm_mod" : "linear");
        String sync = (f & 4) != 0 ? "async sync_fd" : "sync fence";
        if ((f & GPU_FLAG_NEEDS_GUEST_SYNC) != 0) sync += ", guest present sync";
        return backend + " dmabuf (" + tiling + ", " + sync + ")";
    }

    public static synchronized boolean acquire(Context ctx, String socketPath) {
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

    public static synchronized void release() {
        if (refCount > 0) refCount--;
        if (refCount == 0 && started) {
            stopInternal();
            AppLogStore.append("", AppLogStore.CAT_EVENT, "wayland", "Wayland compositor stopped");
        }
    }

    public static boolean restart(Context ctx) {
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

    /**
     * Atomically checks under {@code WaylandServer.class} whether the compositor is stopped or its
     * host Unix socket file is missing while {@code refCount > 0}; restarts at most once if unhealthy.
     */
    public static boolean restartIfUnhealthy(Context ctx, String instId) {
        boolean didRestart = false;
        boolean ok = false;
        synchronized (WaylandServer.class) {
            if (refCount <= 0 || lastSocketPath == null || lastSocketPath.isEmpty()) return false;
            boolean socketMissing = !isUnixSocketPresent(new File(lastSocketPath));
            if (started && !socketMissing) return false;
            didRestart = true;
            String reason = !started
                ? "Wayland compositor stopped unexpectedly; restarting"
                : "Wayland socket missing on host; restarting Wayland compositor";
            Log.w(TAG, reason + " (" + lastSocketPath + ")");
            AppLogStore.append(instId != null ? instId : "", AppLogStore.CAT_EVENT, "wayland", reason);
            stopInternal();
            ok = startInternal(ctx, lastSocketPath);
            AppLogStore.append(instId != null ? instId : "", AppLogStore.CAT_EVENT, "wayland",
                ok ? "Wayland compositor restarted" : "Wayland compositor restart failed");
        }
        if (didRestart && ok) LinuxService.onWaylandRestarted();
        return didRestart && ok;
    }

    public static Activity foregroundActivity() {
        return WaylandTaskController.foregroundActivity();
    }

    public static void setForeground(Activity a, boolean resumed) {
        WaylandTaskController.setForeground(a, resumed);
    }

    @SuppressWarnings("deprecation")
    private static boolean startInternal(Context ctx, String socketPath) {
        appCtx = ctx.getApplicationContext();
        WindowManager wm = (WindowManager) appCtx.getSystemService(Context.WINDOW_SERVICE);
        DisplayMetrics dm = new DisplayMetrics();
        int w = 1920, h = 1080;
        ViewportLayoutLogic.DisplayRefreshChoice refreshChoice =
            ViewportLayoutLogic.selectPreferredDisplayMode(null, null, ViewportLayoutLogic.DEFAULT_REFRESH_HZ);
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
        String hostMode = PrefsStore.getHostGpuMode(appCtx);
        boolean ok = false;
        Native.ensureLoaded();
        nativeSetAllowDataControl(PrefsStore.isAllowDataControl(appCtx));
        boolean gpuReady = false;
        if (GuestConfigLogic.HOST_GPU_MODE_CUSTOM.equals(hostMode)) {
            gpuReady = initCustomHostGpu(appCtx);
        } else if (GuestConfigLogic.HOST_GPU_MODE_SYSTEM.equals(hostMode)) {
            gpuReady = initSystemVulkanHostGpu(appCtx);
        } else if (GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(hostMode)) {
            if (TurnipStore.shouldPreferSysVkBeforeCustomHostForStart(appCtx, hostMode)) {
                gpuReady = initSystemVulkanHostGpu(appCtx);
                if (!gpuReady) {
                    AppLogStore.append("", AppLogStore.CAT_EVENT, "wayland",
                        "System Vulkan unavailable in auto mode; falling back to installed custom host GPU driver");
                    gpuReady = initCustomHostGpu(appCtx);
                }
            } else {
                gpuReady = initCustomHostGpu(appCtx);
                if (!gpuReady && TurnipStore.isAutoSysVkEligibleForStart(appCtx)) {
                    gpuReady = initSystemVulkanHostGpu(appCtx);
                }
            }
        }

        /* Step 3: Ensure socket parent dir exists (0700) and start Wayland compositor */
        ensureSocketParentDir(socketPath);
        try {
            ok = nativeStart(socketPath, w, h, mmW, mmH, s120, refreshMhz, null);
        } finally {
            if (!ok) nativeSetAllowDataControl(false);
        }
        started = ok;
        if (started) {
            lastGpuFlags = nativeGpuStatus();
            nativeSetTabletCursorMode(
                GraphicsTabletLogic.cursorStyleToNativeInt(PrefsStore.getExtTabletCursorStyle(appCtx)));
            boolean wantHud;
            synchronized (HUD_LOCK) { wantHud = hudActiveCount > 0; }
            if (wantHud) nativeSetHudEnabled(true);
            WaylandClipboardBridge.onServerStarted(appCtx);
            WaylandClipboardBridge.registerListener();
            WaylandWindowRegistry.onServerStarted();
        }
        return started;
    }

    /** Loads custom Host Vulkan ICD (Turnip / PanVK) under host_turnip_* circuit breaker. */
    private static boolean initCustomHostGpu(Context ctx) {
        TurnipStore.HostTurnipAttempt attempt = TurnipStore.beginHostTurnipLoad(ctx);
        if (attempt != null && attempt.justTripped) {
            AppLogStore.append("", AppLogStore.CAT_EVENT, "wayland",
                "Imported host GPU driver crashed on last load; circuit breaker tripped and fell back");
        }
        if (attempt == null || attempt.path == null) return false;
        boolean loaded = false;
        String err = "";
        try {
            loaded = nativeInitGpu(attempt.path, WLGPU_TARGET_CUSTOM_ICD);
            err = loaded ? "" : nativeGpuError();
        } finally {
            TurnipStore.finishHostTurnipLoad(ctx, attempt.sha, loaded, err);
        }
        if (!loaded) {
            AppLogStore.append("", AppLogStore.CAT_EVENT, "wayland",
                "Imported host GPU driver failed to load; circuit breaker tripped: "
                + (err != null && !err.isEmpty() ? err : "unknown"));
        }
        return loaded;
    }

    /** Loads Android System Vulkan (Mode 2A) under independent host_sysvk_* breaker (WaylandServer.class -> HOST_SYSVK_LOCK). */
    private static boolean initSystemVulkanHostGpu(Context ctx) {
        synchronized (TurnipStore.HOST_SYSVK_LOCK) {
            TurnipStore.HostSysVkAttempt probeGuard = TurnipStore.beginHostSysVkProbe(ctx);
            if (probeGuard.justTripped) {
                AppLogStore.append("", AppLogStore.CAT_EVENT, "wayland",
                    "System Vulkan crashed on last load; circuit breaker tripped and fell back");
            }
            if (!probeGuard.allowed) return false;
            String probeSummary;
            try {
                probeSummary = probeSystemVulkan();
            } catch (Throwable t) {
                TurnipStore.finishHostSysVkProbe(ctx);
                throw t;
            }
            String fp = TurnipStore.sysVkFingerprint(probeSummary);
            TurnipStore.HostSysVkAttempt loadAttempt = TurnipStore.beginHostSysVkLoad(ctx, fp);
            if (loadAttempt.justTripped) {
                AppLogStore.append("", AppLogStore.CAT_EVENT, "wayland",
                    "System Vulkan crashed on last load; circuit breaker tripped and fell back");
            }
            if (!loadAttempt.allowed) return false;
            boolean loaded = false;
            String err = "";
            try {
                loaded = nativeInitGpu(null, WLGPU_TARGET_SYSVK);
                err = loaded ? "" : nativeGpuError();
            } finally {
                TurnipStore.finishHostSysVkLoad(ctx, loadAttempt.fingerprint, loaded, err);
            }
            if (!loaded) {
                AppLogStore.append("", AppLogStore.CAT_EVENT, "wayland",
                    "System Vulkan failed to initialize; circuit breaker tripped: "
                    + (err != null && !err.isEmpty() ? err : "unknown"));
            }
            return loaded;
        }
    }

    private static void stopInternal() {
        if (!started) return;
        CastServer.stop();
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

    public static Bitmap getWindowIcon(int winId) {
        return WaylandWindowRegistry.getWindowIcon(winId);
    }

    public static String registerActivity(int winId, WaylandActivity act) {
        return WaylandWindowRegistry.registerActivity(winId, act);
    }

    public static void unregisterActivity(int winId, WaylandActivity act) {
        WaylandWindowRegistry.unregisterActivity(winId, act);
    }

    public static String effectiveWindowSize(int winId) {
        return WaylandWindowRegistry.effectiveWindowSize(winId);
    }

    public static int windowClientWidth(int winId) {
        return WaylandWindowRegistry.windowClientWidth(winId);
    }

    public static int windowClientHeight(int winId) {
        return WaylandWindowRegistry.windowClientHeight(winId);
    }

    public static void setLiveWindowSize(int winId, String spec) {
        WaylandWindowRegistry.setLiveWindowSize(winId, spec);
    }

    public static void attachSurface(int winId, Surface surface, int dispW, int dispH,
                              int virtW, int virtH, boolean unmaximized, float density) {
        WaylandWindowRegistry.attachSurface(winId, surface, dispW, dispH, virtW, virtH, unmaximized, density);
    }

    public static void attachSurfaceNative(int winId, Surface surface, int dispW, int dispH,
                                    int virtW, int virtH, int scale120, int flags) {
        if (started) nativeAttachSurface(winId, surface, dispW, dispH, virtW, virtH, scale120, flags);
    }

    public static void applyOrientation(Activity act, String orient, boolean allowReset) {
        WaylandWindowRegistry.applyOrientation(act, orient, allowReset);
    }

    public static void refreshAppOverrides(Instance inst) {
        WaylandWindowRegistry.refreshAppOverrides(inst);
    }

    public static boolean isWindowImeOverlay(Context ctx, int winId) {
        return WaylandWindowRegistry.isWindowImeOverlay(ctx, winId);
    }

    public static String windowAppIdentity(int winId) { return WaylandWindowRegistry.windowAppIdentity(winId); }
    public static String windowAppLabel(int winId) { return WaylandWindowRegistry.windowAppLabel(winId); }
    public static boolean setWindowAppImeMode(Context ctx, int winId, String mode) {
        return WaylandWindowRegistry.setWindowAppImeMode(ctx, winId, mode);
    }

    public static String windowImeLayoutMode(Context ctx, int winId) {
        return WaylandWindowRegistry.windowImeLayoutMode(ctx, winId);
    }

    public static String windowImeAutoShow(Context ctx, int winId) {
        return WaylandWindowRegistry.windowImeAutoShow(ctx, winId);
    }

    public static String windowHwKbdMode(Context ctx, int winId, String displayOverride) {
        return WaylandWindowRegistry.windowHwKbdMode(ctx, winId, displayOverride);
    }

    public static boolean windowHwKbdAutoShow(Context ctx, int winId) {
        return WaylandWindowRegistry.windowHwKbdAutoShow(ctx, winId);
    }

    public static String windowFloatingBtnMode(Context ctx, int winId) {
        return WaylandWindowRegistry.windowFloatingBtnMode(ctx, winId);
    }

    public static String windowImeDismissPolicy(Context ctx, int winId) {
        return WaylandWindowRegistry.windowImeDismissPolicy(ctx, winId);
    }

    public static String windowBackMode(Context ctx, int winId) {
        return WaylandWindowRegistry.windowBackMode(ctx, winId);
    }

    public static boolean hasParentWindow(int winId) {
        return WaylandWindowRegistry.hasParentWindow(winId);
    }

    public static void moveWindowChainToBack(int winId, WaylandActivity act) {
        WaylandTaskController.moveWindowChainToBack(winId, act);
    }

    public static void refreshDisplaySettings() {
        WaylandWindowRegistry.refreshDisplaySettings();
    }

    public static void detachSurface(int winId) {
        if (started) nativeDetachSurface(winId);
    }

    public static boolean detachSurfaceIfMatch(int winId, Surface expectedSurface) {
        return started && winId > 0 && expectedSurface != null && nativeDetachSurfaceIfMatch(winId, expectedSurface);
    }

    public static boolean isWindowImeActive(int winId) {
        return WaylandWindowRegistry.isWindowImeActive(winId);
    }

    public static boolean isWindowPointerLocked(int winId) {
        return WaylandWindowRegistry.isWindowPointerLocked(winId);
    }

    public static boolean openStreamSink(Surface encSurface, int width, int height, int fps) {
        return started && encSurface != null && encSurface.isValid() && width > 0 && height > 0 && fps > 0
            && nativeStreamSinkOpen(encSurface, width, height, fps);
    }
    public static void closeStreamSink() {
        if (started) nativeStreamSinkClose();
    }
    public static boolean setStreamLayout(int layoutEpoch, int[] winIds, int[] tileRects, int[] logicalSizes, int[] scales120) {
        return started && winIds != null && tileRects != null && logicalSizes != null && scales120 != null
            && nativeStreamSetLayout(layoutEpoch, winIds, tileRects, logicalSizes, scales120);
    }
    public static void streamResubmitLast() {
        if (started) nativeStreamResubmitLast();
    }
    public static long streamSubmittedCount() {
        return started ? nativeStreamSubmittedCount() : 0L;
    }
    public static boolean lookupStreamFrameMeta(long ptsUs, long[] outMeta) {
        return started && outMeta != null && outMeta.length >= 2 && nativeStreamLookupMeta(ptsUs, outMeta);
    }
    public static void setStreamPointerLock(int winId, boolean locked) {
        if (started && winId > 0) nativeStreamSetPointerLock(winId, locked);
    }

    public static long openStreamSinkEx(Surface encSurface, Surface cursorParentSurface,
                                        int width, int height, int fps, int mode, long replaceToken) {
        if (!started || encSurface == null || !encSurface.isValid()
                || width <= 0 || height <= 0 || fps <= 0) {
            return 0L;
        }
        return nativeStreamSinkOpenEx(
            encSurface, cursorParentSurface, width, height, fps, mode, replaceToken);
    }

    public static boolean closeStreamSinkToken(long ownerToken, boolean notifyRestore) {
        return closeStreamSinkTokenBounded(ownerToken, notifyRestore, 0);
    }

    public static boolean closeStreamSinkTokenBounded(
            long ownerToken, boolean notifyRestore, int maxWaitMs) {
        if (!started || ownerToken <= 0L) return true;
        return nativeStreamSinkCloseToken(ownerToken, notifyRestore, Math.max(0, maxWaitMs));
    }

    public static boolean setStreamLayoutToken(long ownerToken, int layoutEpoch, int[] winIds,
                                               int[] tileRects, int[] logicalSizes, int[] scales120) {
        return started && ownerToken > 0L
            && winIds != null && tileRects != null && logicalSizes != null && scales120 != null
            && nativeStreamSetLayoutToken(
                ownerToken, layoutEpoch, winIds, tileRects, logicalSizes, scales120);
    }

    public static boolean streamResubmitLastToken(long ownerToken) {
        return started && ownerToken > 0L && nativeStreamResubmitLastToken(ownerToken);
    }

    public static long streamSubmittedCountToken(long ownerToken) {
        return started && ownerToken > 0L ? nativeStreamSubmittedCountToken(ownerToken) : 0L;
    }

    public static boolean lookupStreamFrameMetaToken(long ownerToken, long ptsUs, long[] outMeta) {
        return started && ownerToken > 0L && outMeta != null && outMeta.length >= 2
            && nativeStreamLookupMetaToken(ownerToken, ptsUs, outMeta);
    }

    public static boolean desktopResizeSink(long ownerToken, int width, int height) {
        return started && ownerToken > 0L && width > 0 && height > 0
            && nativeDesktopResizeSink(ownerToken, width, height);
    }

    public static void desktopSetPaused(long ownerToken, boolean paused) {
        if (started && ownerToken > 0L) nativeDesktopSetPaused(ownerToken, paused);
    }

    public static void desktopSetWindows(long ownerToken, int[] winIds, int[] logicalSizes,
                                         int[] scales120, int[] wmStateFlags, int[] culled,
                                         int count, float refreshHz) {
        if (!started || ownerToken <= 0L || count < 0) return;
        if (count > 0 && (winIds == null || logicalSizes == null || scales120 == null
                || wmStateFlags == null || culled == null)) {
            return;
        }
        nativeDesktopSetWindows(
            ownerToken, winIds, logicalSizes, scales120, wmStateFlags, culled, count, refreshHz);
    }

    public static boolean desktopSubmitScene(long ownerToken, int[] intData, float[] floatData,
                                             int layerCount, int clearColorArgb, int layoutEpoch) {
        if (!started || ownerToken <= 0L || layerCount < 0) return false;
        if (layerCount > 0 && (intData == null || floatData == null)) return false;
        return nativeDesktopSubmitScene(
            ownerToken, intData, floatData, layerCount, clearColorArgb, layoutEpoch);
    }

    public static boolean desktopUploadOverlay(long ownerToken, int texId, int width, int height,
                                               int dirtyX, int dirtyY, int dirtyW, int dirtyH,
                                               ByteBuffer rgbaDirectBuf, int byteOffset,
                                               int strideBytes) {
        if (!started || ownerToken <= 0L || texId <= 0 || width <= 0 || height <= 0
                || rgbaDirectBuf == null || !rgbaDirectBuf.isDirect()
                || byteOffset < 0 || strideBytes <= 0) {
            return false;
        }
        return nativeDesktopUploadOverlay(
            ownerToken, texId, width, height, dirtyX, dirtyY, dirtyW, dirtyH,
            rgbaDirectBuf, byteOffset, strideBytes);
    }

    public static void desktopFreeOverlay(long ownerToken, int texId) {
        if (started && ownerToken > 0L && texId >= 0) nativeDesktopFreeOverlay(ownerToken, texId);
    }

    public static void desktopVsync(long ownerToken, long frameTimeNanos) {
        if (started && ownerToken > 0L) nativeDesktopVsync(ownerToken, frameTimeNanos);
    }

    public static void desktopUpdateCursor(long ownerToken, int targetWinId,
                                           float canvasXPx, float canvasYPx,
                                           int cursorShape, boolean visible) {
        if (started && ownerToken > 0L) {
            nativeDesktopUpdateCursor(
                ownerToken, targetWinId, canvasXPx, canvasYPx, cursorShape, visible);
        }
    }

    public static boolean wmIpcStart(long ownerToken, String sockPath,
                                     int canvasW, int canvasH, int densityDpi, int refreshMhz,
                                     int safeL, int safeT, int safeR, int safeB,
                                     int imeBottom, int flags) {
        return started && ownerToken > 0L && sockPath != null && !sockPath.isEmpty()
            && nativeWmIpcStart(ownerToken, sockPath, canvasW, canvasH, densityDpi, refreshMhz,
                                safeL, safeT, safeR, safeB, imeBottom, flags);
    }

    public static void wmIpcStop() {
        if (nativeLoaded) nativeWmIpcStop();
    }

    public static boolean wmIpcIsConnected() {
        return started && nativeWmIpcIsConnected();
    }

    public static boolean wmIpcWantsVsync() {
        return started && nativeWmIpcWantsVsync();
    }

    public static boolean wmIpcGetWindowTransform(int winId, float[] outOffsetScale) {
        return started && winId > 0 && outOffsetScale != null && outOffsetScale.length >= 4
            && nativeWmIpcGetWindowTransform(winId, outOffsetScale);
    }

    public static void wmIpcSendOutput(int canvasW, int canvasH, int densityDpi, int refreshMhz,
                                       int safeL, int safeT, int safeR, int safeB,
                                       int imeBottom, int flags) {
        if (started) {
            nativeWmIpcSendOutput(canvasW, canvasH, densityDpi, refreshMhz,
                                  safeL, safeT, safeR, safeB, imeBottom, flags);
        }
    }

    public static void wmIpcSendWinMeta(boolean isUpdate, int winId, int parentId,
                                        int clientW, int clientH, int flags,
                                        String title, String appId) {
        if (started && winId > 0) {
            nativeWmIpcSendWinMeta(isUpdate, winId, parentId, clientW, clientH, flags,
                                   title != null ? title : "", appId != null ? appId : "");
        }
    }

    public static void wmIpcSendWinClose(int winId) {
        if (started && winId > 0) nativeWmIpcSendWinClose(winId);
    }

    public static void wmIpcSendWinReq(int winId, int reqKind, int arg0, int arg1) {
        if (started && winId > 0) nativeWmIpcSendWinReq(winId, reqKind, arg0, arg1);
    }

    public static void wmIpcSendVsync(long nowNs) {
        if (started) nativeWmIpcSendVsync(nowNs);
    }

    public static void wmIpcSendKey(int timeMs, int evdevKey, int state,
                                    int modsDepressed, int modsLocked) {
        if (started) nativeWmIpcSendKey(timeMs, evdevKey, state, modsDepressed, modsLocked);
    }

    public static void wmIpcSendBack() {
        if (started) nativeWmIpcSendBack();
    }

    public static boolean wmIpcDispatchTouch(int action, int timeMs, int activeId, int count,
                                             int[] pointerIds, float[] xs, float[] ys) {
        return started && nativeWmIpcDispatchTouch(action, timeMs, activeId, count, pointerIds, xs, ys);
    }

    public static boolean wmIpcDispatchPointer(int kind, int timeMs, float x, float y, int arg) {
        return started && nativeWmIpcDispatchPointer(kind, timeMs, x, y, arg);
    }

    public static void updateDisplayInfo(int w, int h, int mmW, int mmH, int scale120, int refreshMhz) {
        if (started && w > 0 && h > 0) {
            nativeUpdateDisplayInfo(w, h, mmW, mmH, scale120, refreshMhz);
        }
    }

    @SuppressWarnings("deprecation")
    public static void restoreDefaultDisplayInfo() {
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
        ViewportLayoutLogic.DisplayRefreshChoice refreshChoice =
            ViewportLayoutLogic.selectPreferredDisplayMode(null, null, ViewportLayoutLogic.DEFAULT_REFRESH_HZ);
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

    public static void setFocus(int winId, boolean focused) {
        if (started) nativeSetFocus(winId, focused);
    }
    public static void setWindowRefreshRate(int winId, float refreshHz) {
        if (started && winId > 0) nativeSetWindowRefreshRate(winId, refreshHz);
    }

    public static void requestClose(int winId) {
        if (started) nativeRequestClose(winId);
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (WaylandWindowRegistry.markCloseRequested(winId)) {
                WaylandWindowRegistry.notifyWindowChanged(winId);
            }
        } else {
            MAIN.post(() -> {
                if (WaylandWindowRegistry.markCloseRequested(winId)) {
                    WaylandWindowRegistry.notifyWindowChanged(winId);
                }
            });
        }
    }

    public static void onVsync(int winId, long frameTimeNanos) {
        if (started) nativeVsync(winId, frameTimeNanos);
    }

    public static void pointer(int winId, int popupId, int kind, int timeMs, float x, float y, int arg) {
        if (!started) return;
        if (kind == 1 || kind == 5) WaylandWindowRegistry.markInteracted(winId);
        nativePointer(winId, popupId, kind, timeMs, x, y, arg);
    }

    public static void pointerRelative(int winId, float dx, float dy, long timeUs) {
        if (started && winId > 0) nativePointerRelative(winId, dx, dy, timeUs);
    }

    public static void unlockPointer(int winId) {
        if (started && winId > 0) nativePointerUnlock(winId);
    }

    public static boolean hasActivePointerConstraint(int winId) {
        return started && winId > 0 && nativeHasActivePointerConstraint(winId);
    }

    public static boolean hasPointerPinch(int winId) {
        return started && winId > 0 && nativeHasPointerPinch(winId);
    }

    public static void pointerGesture(int winId, int popupId, int kind, int phase, int timeMs, int fingers,
                               float x, float y, float dx, float dy, float scale, float rotation) {
        if (!started || winId <= 0) return;
        if (phase == 0) WaylandWindowRegistry.markInteracted(winId);
        nativePointerGesture(winId, popupId, kind, phase, timeMs, fingers, x, y, dx, dy, scale, rotation);
    }

    public static void setSoftCursor(int winId, boolean enabled) {
        if (started && winId > 0) nativeSetSoftCursor(winId, enabled);
    }

    public static void setTabletCursorMode(int mode) {
        if (started) nativeSetTabletCursorMode(mode);
    }

    public static void pointerMoveDelta(int winId, int timeMs, float dxLog, float dyLog) {
        if (started && winId > 0) nativePointerMoveDelta(winId, timeMs, dxLog, dyLog);
    }

    public static void pointerButtonAtCursor(int winId, int timeMs, int button, boolean down) {
        if (!started || winId <= 0) return;
        if (down) WaylandWindowRegistry.markInteracted(winId);
        nativePointerButtonAtCursor(winId, timeMs, button, down);
    }

    public static void pointerAxisAtCursor(int winId, int timeMs, float vAxisLog, float hAxisLog, int axisFlags) {
        if (started && winId > 0) nativePointerAxisAtCursor(winId, timeMs, vAxisLog, hAxisLog, axisFlags);
    }

    public static void pointerCtrlWheelAtCursor(int winId, int timeMs, int discreteSteps) {
        if (!started || winId <= 0 || discreteSteps == 0) return;
        WaylandWindowRegistry.markInteracted(winId);
        nativePointerCtrlWheelAtCursor(winId, timeMs, discreteSteps);
    }

    public static void pointerGestureAtCursor(int winId, int kind, int phase, int timeMs, int fingers,
                                       float dxLog, float dyLog, float scale, float rotation) {
        if (!started || winId <= 0) return;
        if (phase == 0) WaylandWindowRegistry.markInteracted(winId);
        nativePointerGestureAtCursor(winId, kind, phase, timeMs, fingers, dxLog, dyLog, scale, rotation);
    }

    public static boolean getSoftCursorPos(int winId, float[] outXY) {
        if (!started || winId <= 0) {
            if (outXY != null && outXY.length >= 2) { outXY[0] = -1f; outXY[1] = -1f; }
            return false;
        }
        return nativeGetSoftCursorPos(winId, outXY);
    }

    public static boolean hasTouch(int winId) { return started && winId > 0 && nativeHasTouch(winId); }
    public static boolean hasTextInput(int winId) { return started && winId > 0 && nativeHasTextInput(winId); }
    public static boolean hasActiveTextInput(int winId) { return started && winId > 0 && nativeHasActiveTextInput(winId); }
    public static boolean hasTablet(int winId) { return started && winId > 0 && nativeHasTablet(winId); }

    public static int clientPid(int winId) {
        return started && winId > 0 ? nativeClientPid(winId) : 0;
    }

    public static boolean isWindowOpen(int winId) {
        return started && WaylandWindowRegistry.isWindowOpen(winId);
    }

    public static boolean isX11Window(int winId) {
        return WaylandWindowRegistry.isX11Window(winId);
    }

    public static String resolveInstanceIdForWindow(int winId) {
        return WaylandWindowRegistry.resolveInstanceIdForWindow(winId);
    }

    public static String windowTitle(int winId) {
        return WaylandWindowRegistry.windowTitle(winId);
    }

    public static String windowAppId(int winId) {
        return WaylandWindowRegistry.windowAppId(winId);
    }

    public static boolean dndEnter(int winId, float x, float y, String[] mimes) {
        return started && winId > 0 && nativeDndEnter(winId, x, y, mimes);
    }

    public static boolean dndMotion(int winId, int timeMs, float x, float y) {
        return started && winId > 0 && nativeDndMotion(winId, timeMs, x, y);
    }

    public static void dndLeave(int winId) {
        if (started && winId > 0) nativeDndLeave(winId);
    }

    public static boolean dndDrop(int winId, float x, float y, List<DndLogic.PayloadEntry> entries) {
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

    public static void touch(int winId, int popupId, int kind, int timeMs, int pid, float x, float y) {
        if (!started) return;
        if (kind == 0) WaylandWindowRegistry.markInteracted(winId);
        nativeTouch(winId, popupId, kind, timeMs, pid, x, y);
    }

    public static void tablet(int winId, int popupId, int kind, int toolKind, int timeMs,
                       float x, float y, float pressure, float distance,
                       float tiltXDeg, float tiltYDeg, int buttons) {
        if (!started) return;
        if (kind == 1 || buttons != 0) WaylandWindowRegistry.markInteracted(winId);
        nativeTablet(winId, popupId, kind, toolKind, timeMs, x, y, pressure, distance, tiltXDeg, tiltYDeg, buttons);
    }

    public static void key(int winId, int timeMs, int evdevKey, int state, int modsDepressed, int modsLocked) {
        if (!started) return;
        if (state == 1) WaylandWindowRegistry.markInteracted(winId);
        nativeKey(winId, timeMs, evdevKey, state, modsDepressed, modsLocked);
    }

    public static void setVirtualModifiers(int winId, int virtMask) {
        if (!started || winId <= 0) return;
        if (virtMask != 0) WaylandWindowRegistry.markInteracted(winId);
        nativeSetVirtualModifiers(winId, virtMask);
    }

    public static boolean dismissPopups(int winId) { return started && nativeDismissPopups(winId); }

    /**
     * Whether a grabbing (modal) popup such as a menu is open on {@code winId} (any window when
     * {@code winId <= 0}). Ungrabbed popups (tooltips, GTK text-selection handles) do not count:
     * they leave the window underneath interactive.
     */
    public static boolean hasGrabbedPopups(int winId) { return started && nativeHasGrabbedPopups(winId); }

    public static void imeUpdate(int winId, int delBefore, int delAfter,
                          byte[] commitUtf8, byte[] preeditUtf8, int preeditCursor) {
        if (!started) return;
        WaylandWindowRegistry.markInteracted(winId);
        nativeImeUpdate(winId, delBefore, delAfter, commitUtf8, preeditUtf8, preeditCursor);
    }

    public static void setHostClipboardNative(byte[] utf8) {
        if (started) nativeSetHostClipboard(utf8);
    }

    public static void setClipboardDirNative(String dir) {
        if (started) nativeSetClipboardDir(dir);
    }

    public static int selectionGen() {
        return started ? nativeSelectionGen() : 0;
    }

    public static boolean setHostClipboardRichNative(int expectedGen, byte[] utf8,
                                              String[] mimes, String[] filePaths) {
        return started && nativeSetHostClipboardRich(expectedGen, utf8, mimes, filePaths);
    }

    public static void syncClipboardFromAndroid(Context ctx) {
        WaylandClipboardBridge.syncClipboardFromAndroid(ctx);
    }

    public static void setAllowDataControl(boolean allow) {
        if (started) nativeSetAllowDataControl(allow);
    }

    /** Must be called on the main thread while fg is in the foreground. */
    static boolean bringToFront(Activity fg, int winId) {
        return WaylandTaskController.bringToFront(fg, winId, false);
    }

    /** Must be called on the main thread while fg is in the foreground. */
    public static boolean bringToFront(Activity fg, int winId, boolean explicitUserChoice) {
        return WaylandTaskController.bringToFront(fg, winId, explicitUserChoice);
    }

    /** Must be called on the main thread while fg is in the foreground (e.g. ShortcutLaunchActivity). */
    public static boolean launchPendingBalWindow(Activity fg, String instId, String appKey,
                                          String wmClass, String execBase) {
        return WaylandTaskController.launchPendingBalWindow(fg, instId, appKey, wmClass, execBase);
    }

    /** Must be called on the main thread while fg is in the foreground (e.g. ShortcutLaunchActivity). */
    public static boolean activateExistingWindow(Activity fg, String instId, String appKey,
                                          String wmClass, String execBase) {
        return WaylandTaskController.activateExistingWindow(fg, instId, appKey, wmClass, execBase);
    }

    static void refreshNotificationChannel(Context ctx) {
        WaylandTaskController.refreshNotificationChannel(ctx);
    }

    public static void cancelHandoff(WaylandActivity act) {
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

    static void onWindowDecoration(int winId, boolean bound, int clientReqMode, int activeMode) {
        DesktopCallbackListener l = desktopCallbackListener;
        if (l != null) l.onWindowDecoration(winId, bound, clientReqMode, activeMode);
    }

    static void onWindowToplevelRequest(int winId, int reqKind, int arg0, int arg1) {
        DesktopCallbackListener l = desktopCallbackListener;
        if (l != null) l.onWindowToplevelRequest(winId, reqKind, arg0, arg1);
    }

    static void onWindowLimits(int winId, int minWLog, int minHLog, int maxWLog, int maxHLog) {
        DesktopCallbackListener l = desktopCallbackListener;
        if (l != null) l.onWindowLimits(winId, minWLog, minHLog, maxWLog, maxHLog);
    }

    static void onDesktopVsyncRequest() {
        DesktopCallbackListener l = desktopCallbackListener;
        if (l != null) l.onDesktopVsyncRequest();
    }

    static void onWmClientState(boolean connected, String name) {
        WmIpcListener l = wmIpcListener;
        if (l != null) l.onWmClientState(connected, name != null ? name : "");
    }

    static void onWmFocusedWinChanged(int winId) {
        WmIpcListener l = wmIpcListener;
        if (l != null) l.onWmFocusedWinChanged(winId);
    }

    static void onWmWinAction(int winId, int action) {
        WmIpcListener l = wmIpcListener;
        if (l != null) l.onWmWinAction(winId, action);
    }

    static void onWmHostAction(int action, int arg) {
        WmIpcListener l = wmIpcListener;
        if (l != null) l.onWmHostAction(action, arg);
    }

    private static native boolean nativeInitGpu(String driverPath, int targetMode);
    private static native String nativeProbeSystemVulkan();
    private static native int nativeGpuStatus();
    private static native String nativeGpuError();
    private static native String nativeRecentLogs(int maxLines);
    private static native boolean nativeStart(String path, int w, int h, int mmW, int mmH,
                                              int scale120, int refreshMhz, String customTurnipPath);
    private static native void nativeStop();
    private static native boolean nativeAttachSurface(
        int winId, Surface surface, int dispW, int dispH,
        int virtW, int virtH, int scale120, int flags);
    private static native void nativeDetachSurface(int winId);
    private static native boolean nativeDetachSurfaceIfMatch(int winId, Surface expectedSurface);
    private static native boolean nativeStreamSinkOpen(Surface encSurface, int width, int height, int fps);
    private static native void nativeStreamSinkClose();
    private static native boolean nativeStreamSetLayout(int layoutEpoch, int[] winIds, int[] tileRects, int[] logicalSizes, int[] scales120);
    private static native void nativeStreamResubmitLast();
    private static native long nativeStreamSubmittedCount();
    private static native boolean nativeStreamLookupMeta(long ptsUs, long[] outMeta);
    private static native void nativeStreamSetPointerLock(int winId, boolean locked);
    private static native long nativeStreamSinkOpenEx(
        Surface encSurface, Surface cursorParentSurface,
        int width, int height, int fps, int mode, long replaceToken);
    private static native boolean nativeStreamSinkCloseToken(
        long ownerToken, boolean notifyRestore, int maxWaitMs);
    private static native boolean nativeStreamSetLayoutToken(
        long ownerToken, int layoutEpoch, int[] winIds, int[] tileRects, int[] logicalSizes, int[] scales120);
    private static native boolean nativeStreamResubmitLastToken(long ownerToken);
    private static native long nativeStreamSubmittedCountToken(long ownerToken);
    private static native boolean nativeStreamLookupMetaToken(long ownerToken, long ptsUs, long[] outMeta);
    private static native boolean nativeDesktopResizeSink(long ownerToken, int width, int height);
    private static native void nativeDesktopSetPaused(long ownerToken, boolean paused);
    private static native void nativeDesktopSetWindows(
        long ownerToken, int[] winIds, int[] logicalSizes, int[] scales120,
        int[] wmStateFlags, int[] culled, int count, float refreshHz);
    private static native boolean nativeDesktopSubmitScene(
        long ownerToken, int[] intData, float[] floatData,
        int layerCount, int clearColorArgb, int layoutEpoch);
    private static native boolean nativeDesktopUploadOverlay(
        long ownerToken, int texId, int width, int height,
        int dirtyX, int dirtyY, int dirtyW, int dirtyH,
        ByteBuffer rgbaDirectBuf, int byteOffset, int strideBytes);
    private static native void nativeDesktopFreeOverlay(long ownerToken, int texId);
    private static native void nativeDesktopVsync(long ownerToken, long frameTimeNanos);
    private static native void nativeDesktopUpdateCursor(
        long ownerToken, int targetWinId, float canvasXPx, float canvasYPx, int cursorShape, boolean visible);
    private static native boolean nativeWmIpcStart(
        long ownerToken, String sockPath, int canvasW, int canvasH, int densityDpi, int refreshMhz,
        int safeL, int safeT, int safeR, int safeB, int imeBottom, int flags);
    private static native void nativeWmIpcStop();
    private static native boolean nativeWmIpcIsConnected();
    private static native boolean nativeWmIpcWantsVsync();
    private static native boolean nativeWmIpcGetWindowTransform(int winId, float[] outOffsetScale);
    private static native void nativeWmIpcSendOutput(
        int canvasW, int canvasH, int densityDpi, int refreshMhz,
        int safeL, int safeT, int safeR, int safeB, int imeBottom, int flags);
    private static native void nativeWmIpcSendWinMeta(
        boolean isUpdate, int winId, int parentId, int clientW, int clientH, int flags,
        String title, String appId);
    private static native void nativeWmIpcSendWinClose(int winId);
    private static native void nativeWmIpcSendWinReq(int winId, int reqKind, int arg0, int arg1);
    private static native void nativeWmIpcSendVsync(long nowNs);
    private static native void nativeWmIpcSendKey(
        int timeMs, int evdevKey, int state, int modsDepressed, int modsLocked);
    private static native void nativeWmIpcSendBack();
    private static native boolean nativeWmIpcDispatchTouch(
        int action, int timeMs, int activeId, int count,
        int[] pointerIds, float[] xs, float[] ys);
    private static native boolean nativeWmIpcDispatchPointer(
        int kind, int timeMs, float x, float y, int arg);
    private static native void nativeUpdateDisplayInfo(int w, int h, int mmW, int mmH, int scale120, int refreshMhz);
    private static native boolean nativeDismissPopups(int winId);
    private static native boolean nativeHasGrabbedPopups(int winId);
    private static native void nativeSetFocus(int winId, boolean focused);
    private static native void nativeSetWindowRefreshRate(int winId, float refreshHz);
    private static native void nativeRequestClose(int winId);
    private static native void nativeVsync(int winId, long frameTimeNanos);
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
    private static native boolean nativeHasActiveTextInput(int winId);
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

    public static void acquireHud() {
        int c;
        synchronized (HUD_LOCK) {
            c = ++hudActiveCount;
        }
        if (c == 1 && started) nativeSetHudEnabled(true);
    }

    public static void releaseHud() {
        int c;
        synchronized (HUD_LOCK) {
            if (hudActiveCount <= 0) return;
            c = --hudActiveCount;
        }
        if (c == 0 && started) nativeSetHudEnabled(false);
    }

    public static long windowHudStats(int winId) {
        return started && winId > 0 ? nativeWindowHudStats(winId) : 0L;
    }

    private static native void nativeSetAllowDataControl(boolean allow);
    private static native void nativeSetHudEnabled(boolean enabled);
    private static native long nativeWindowHudStats(int winId);
}
