package today.honkai.oronix.platform;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import today.honkai.oronix.GamepadServer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.PtyBridge;
import today.honkai.oronix.PulseServer;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.distro.GuestFsSync;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.distro.SharedNixStore;
import today.honkai.oronix.gpu.GuestGpuStore;
import today.honkai.oronix.portal.PortalBridge;
import today.honkai.oronix.usb.UsbServer;
import today.honkai.oronix.usb.UsbStorageLogic;
import today.honkai.oronix.usb.UsbStorageManager;

/**
 * Per-instance runtime session registry, shared Wayland/Pulse/Gamepad/USB/Portal/Xwayland
 * lifecycle, pending start/terminal waiter coordination, and teardown cleanup.
 */
public final class SessionManager {
    private static final String TAG = "Oronix";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    static final class InstancePathSpec {
        final String instanceId;
        final String rtDirPath;
        final String rootfsPath;

        InstancePathSpec(String instanceId, String rtDirPath, String rootfsPath) {
            this.instanceId = instanceId;
            this.rtDirPath = rtDirPath;
            this.rootfsPath = rootfsPath;
        }
    }

    public static final class LaunchParams {
        public final String instanceId;
        public final String rootfs;
        public final File rtDir;
        public final String[] binds;
        public final String shell;
        public final boolean fakeRoot;
        public final String username;

        LaunchParams(String instanceId, String rootfs, File rtDir, String[] binds,
                     String shell, boolean fakeRoot, String username) {
            this.instanceId = instanceId;
            this.rootfs = rootfs;
            this.rtDir = rtDir;
            this.binds = binds;
            this.shell = shell;
            this.fakeRoot = fakeRoot;
            this.username = username;
        }
    }

    public static final class InstanceSession {
        final String id;
        final String label;
        final String rootfs;
        final String shell;
        final boolean fakeRoot;
        final String username;
        final String[] binds;
        final String runtimeId;
        final File rtDir;
        final File vinputDir;
        final File vusbDir;
        final File usbStorageDir;
        final boolean waylandAcquired;
        final boolean pulseAcquired;
        final boolean gamepadAcquired;
        final boolean gamepadRegistered;
        final boolean usbAcquired;
        final boolean usbRegistered;
        final boolean usbStorageRegistered;
        final PortalBridge.Session portal;
        final XwaylandSupervisor xwayland;
        volatile boolean closed;

        InstanceSession(Instance inst, String[] binds, String runtimeId, File rtDir,
                        File vinputDir, File vusbDir, File usbStorageDir,
                        boolean waylandAcquired, boolean pulseAcquired,
                        boolean gamepadAcquired, boolean gamepadRegistered,
                        boolean usbAcquired, boolean usbRegistered,
                        boolean usbStorageRegistered,
                        PortalBridge.Session portal, XwaylandSupervisor xwayland) {
            this.id = inst.id;
            this.label = inst.name;
            this.rootfs = inst.rootfsPath;
            this.shell = inst.shell;
            this.fakeRoot = inst.fakeRoot;
            this.username = inst.effectiveUsername();
            this.binds = binds;
            this.runtimeId = runtimeId;
            this.rtDir = rtDir;
            this.vinputDir = vinputDir;
            this.vusbDir = vusbDir;
            this.usbStorageDir = usbStorageDir;
            this.waylandAcquired = waylandAcquired;
            this.pulseAcquired = pulseAcquired;
            this.gamepadAcquired = gamepadAcquired;
            this.gamepadRegistered = gamepadRegistered;
            this.usbAcquired = usbAcquired;
            this.usbRegistered = usbRegistered;
            this.usbStorageRegistered = usbStorageRegistered;
            this.portal = portal;
            this.xwayland = xwayland;
        }

        void ensureXwaylandReady(long timeoutMs) {
            if (!closed && xwayland != null) {
                xwayland.ensureReady(timeoutMs);
            }
        }

        /**
         * Lightweight pre-spawn health check and self-healing for host Wayland socket,
         * per-instance {@code rtDir} / dmabuf / vgbm markers, and {@code xwayland-satellite}.
         */
        void ensureRuntimeHealthy(Context ctx, long xwlTimeoutMs) {
            if (closed || ctx == null) return;
            Context appCtx = ctx.getApplicationContext();
            boolean restartedWayland = false;
            if (waylandAcquired) {
                String sockPath = WaylandServer.socketPath();
                File sockFile = (sockPath != null && !sockPath.isEmpty())
                    ? new File(sockPath) : waylandSocketFile(appCtx);
                if (!WaylandServer.isRunning() || !isUnixSocketPresent(sockFile)) {
                    restartedWayland = WaylandServer.restartIfUnhealthy(appCtx, id);
                }
            }
            if (rtDir != null) {
                boolean rtWasMissing = !rtDir.isDirectory() || PosixFs.isSymlink(rtDir);
                if (rtWasMissing) {
                    Log.w(TAG, "Runtime dir missing on host for " + id + " (" + rtDir + "); recreating");
                    AppLogStore.append(id, AppLogStore.CAT_EVENT, "instance",
                        "Runtime dir missing on host; recreating");
                    ensurePrivateRuntimeDir(rtDir);
                } else {
                    try { Os.chmod(rtDir.getPath(), 0700); } catch (Throwable ignored) {}
                }
                boolean gpuAvail = waylandAcquired && WaylandServer.isGpuAvailable();
                boolean needsSync = gpuAvail && WaylandServer.needsGuestPresentSync();
                boolean hasDmaheap = gpuAvail && WaylandServer.hasDmaheapImport();
                boolean needSyncMarkers = rtWasMissing || restartedWayland
                    || (gpuAvail && !new File(rtDir, GuestConfigLogic.WL_DMABUF_MARKER).isFile())
                    || (needsSync && !new File(rtDir, GuestConfigLogic.WL_DMABUF_NOSYNC_MARKER).isFile())
                    || (hasDmaheap && !new File(rtDir, GuestConfigLogic.WL_DMABUF_HEAP_MARKER).isFile());
                if (needSyncMarkers) {
                    syncDmabufMarker(rtDir, gpuAvail, needsSync, hasDmaheap);
                }
                if (waylandAcquired && (rtWasMissing
                        || !new File(new File(rtDir, "bin"), GuestConfigLogic.VGBM_WRAPPER_NAME).isFile())) {
                    syncVgbmWrapper(rtDir, true);
                }
                boolean wantUsbSdlHid = usbRegistered
                    && PrefsStore.isUsbBridgeEnabled(appCtx)
                    && PrefsStore.isUsbSdlHidLibusbEnabled(appCtx)
                    && UsbServer.isRunning();
                boolean hasUsbSdlHid = new File(rtDir, GuestConfigLogic.USB_SDL_HID_MARKER).isFile();
                if (rtWasMissing || wantUsbSdlHid != hasUsbSdlHid) {
                    syncUsbSdlHidMarker(rtDir, wantUsbSdlHid);
                }
            }
            if (xwlTimeoutMs >= 0L) {
                ensureXwaylandReady(xwlTimeoutMs);
            }
        }
    }

    private static final Map<String, InstanceSession> SESSIONS = new LinkedHashMap<>();
    private static final Object RUNTIME_FS_LOCK = new Object();
    private static final Map<String, Integer> ACTIVE_RUNTIME_IDS = new HashMap<>();
    private static final CopyOnWriteArrayList<Runnable> STATE_LISTENERS = new CopyOnWriteArrayList<>();
    private static final Map<String, List<Consumer<String>>> PENDING_TERMS = new LinkedHashMap<>();
    private static final Map<String, List<Consumer<Boolean>>> PENDING_STARTS = new LinkedHashMap<>();

    private SessionManager() {}

    public static void addStateListener(Runnable r) { if (r != null) STATE_LISTENERS.addIfAbsent(r); }
    public static void removeStateListener(Runnable r) { if (r != null) STATE_LISTENERS.remove(r); }

    public static void notifyStateChanged() {
        for (Runnable r : STATE_LISTENERS) {
            MAIN.post(() -> { try { r.run(); } catch (Throwable ignored) {} });
        }
    }

    public static boolean isRunning(String instanceId) {
        synchronized (SESSIONS) { return SESSIONS.containsKey(instanceId); }
    }

    public static int runningCount() {
        synchronized (SESSIONS) { return SESSIONS.size(); }
    }

    public static InstanceSession getSession(String instanceId) {
        if (instanceId == null || instanceId.isEmpty()) return null;
        synchronized (SESSIONS) { return SESSIONS.get(instanceId); }
    }

    public static InstanceSession getRunningSession(String instanceId) {
        if (instanceId == null || instanceId.isEmpty()) return null;
        synchronized (SESSIONS) {
            InstanceSession s = SESSIONS.get(instanceId);
            return (s != null && !s.closed) ? s : null;
        }
    }

    public static List<String> snapshotRunningLabels() {
        synchronized (SESSIONS) {
            List<String> labels = new ArrayList<>(SESSIONS.size());
            for (InstanceSession s : SESSIONS.values()) labels.add(s.label);
            return labels;
        }
    }

    public static String soleRunningInstanceId() {
        synchronized (SESSIONS) {
            return SESSIONS.size() == 1 ? SESSIONS.keySet().iterator().next() : "";
        }
    }

    public static List<String> snapshotRunningInstanceIds() {
        synchronized (SESSIONS) {
            return new ArrayList<>(SESSIONS.keySet());
        }
    }

    public static LaunchParams getLaunchParams(String instanceId) {
        if (instanceId == null || instanceId.isEmpty()) return null;
        synchronized (SESSIONS) {
            InstanceSession s = SESSIONS.get(instanceId);
            if (s == null || s.closed) return null;
            return new LaunchParams(
                s.id, s.rootfs, s.rtDir, s.binds != null ? s.binds.clone() : new String[0],
                s.shell, s.fakeRoot, s.username);
        }
    }

    public static String[] sessionBinds(String instanceId) {
        synchronized (SESSIONS) {
            InstanceSession s = SESSIONS.get(instanceId);
            return s != null ? s.binds.clone() : null;
        }
    }

    public static File sessionRtDir(String instanceId) {
        if (instanceId == null || instanceId.isEmpty()) return null;
        synchronized (SESSIONS) {
            InstanceSession s = SESSIONS.get(instanceId);
            return s != null ? s.rtDir : null;
        }
    }

    static String xwaylandInstanceForPid(int pid) {
        if (pid <= 0) return "";
        synchronized (SESSIONS) {
            for (InstanceSession s : SESSIONS.values()) {
                if (s.xwayland != null && s.xwayland.activePid() == pid) return s.id;
            }
        }
        return "";
    }

    static int[] activeXwaylandPids() {
        List<Integer> pids = new ArrayList<>();
        synchronized (SESSIONS) {
            for (InstanceSession s : SESSIONS.values()) {
                int p = s.xwayland != null ? s.xwayland.activePid() : -1;
                if (p > 0) pids.add(p);
            }
        }
        int[] out = new int[pids.size()];
        for (int i = 0; i < pids.size(); i++) out[i] = pids.get(i);
        return out;
    }

    static List<InstancePathSpec> snapshotPathSpecs() {
        List<InstancePathSpec> out = new ArrayList<>();
        synchronized (SESSIONS) {
            for (InstanceSession s : SESSIONS.values()) {
                out.add(new InstancePathSpec(
                    s.id, s.rtDir != null ? s.rtDir.getAbsolutePath() : null, s.rootfs));
            }
        }
        return out;
    }

    public static List<String> xwaylandSocketPathsForInstance(String instanceId) {
        return xwaylandSocketPaths(instanceId, false);
    }

    public static List<String> xwaylandSocketPaths(String preferredInstanceId, boolean allowCrossInstanceFallback) {
        List<String> out = new ArrayList<>();
        synchronized (SESSIONS) {
            if (preferredInstanceId != null && !preferredInstanceId.isEmpty()) {
                InstanceSession pref = SESSIONS.get(preferredInstanceId);
                String sp = pref != null && pref.xwayland != null ? pref.xwayland.socketPath() : null;
                if (sp != null) out.add(sp);
                return out;
            }
            if (!allowCrossInstanceFallback) return out;
            for (InstanceSession s : SESSIONS.values()) {
                String sp = s.xwayland != null ? s.xwayland.socketPath() : null;
                if (sp != null && !out.contains(sp)) out.add(sp);
            }
        }
        return out;
    }

    /* ---------------- Pending Start / Terminal Waiters ---------------- */

    public static void addPendingTerm(String instId, Consumer<String> onUrl) {
        synchronized (PENDING_TERMS) {
            PENDING_TERMS.computeIfAbsent(instId, k -> new ArrayList<>()).add(onUrl);
        }
    }

    static boolean hasPendingTerms(String instId) {
        synchronized (PENDING_TERMS) {
            return PENDING_TERMS.containsKey(instId);
        }
    }

    static void flushPendingTerms(String instId, String url) {
        List<Consumer<String>> cbs;
        synchronized (PENDING_TERMS) {
            cbs = PENDING_TERMS.remove(instId);
        }
        if (cbs == null) return;
        for (Consumer<String> cb : cbs) MAIN.post(() -> cb.accept(url));
    }

    public static void addPendingStart(String instId, Consumer<Boolean> onReady) {
        synchronized (PENDING_STARTS) {
            PENDING_STARTS.computeIfAbsent(instId, k -> new ArrayList<>()).add(onReady);
        }
    }

    static void flushPendingStarts(String instId, boolean ok) {
        List<Consumer<Boolean>> cbs;
        synchronized (PENDING_STARTS) {
            cbs = PENDING_STARTS.remove(instId);
        }
        if (cbs == null) return;
        for (Consumer<Boolean> cb : cbs) MAIN.post(() -> cb.accept(ok));
    }

    /* ---------------- Runtime IPC Directory Management & Probes ---------------- */

    private static File runtimeRoot(Context ctx) {
        Context app = ctx.getApplicationContext();
        File base = app.getNoBackupFilesDir();
        return base != null ? base : app.getFilesDir();
    }

    private static File waylandDir(Context ctx) {
        return new File(runtimeRoot(ctx), "wl");
    }

    private static File waylandSocketFile(Context ctx) {
        return new File(waylandDir(ctx), "wayland-0");
    }

    private static File rtRootDir(Context ctx) {
        return new File(runtimeRoot(ctx), "rt");
    }

    private static File vinputRootDir(Context ctx) {
        return new File(runtimeRoot(ctx), "in");
    }

    private static File vusbRootDir(Context ctx) {
        return new File(runtimeRoot(ctx), "vusb");
    }

    private static File usbStorageRootDir(Context ctx) {
        return new File(runtimeRoot(ctx), "usb-storage");
    }

    private static boolean isUnixSocketPresent(File f) {
        if (f == null) return false;
        try {
            return OsConstants.S_ISSOCK(Os.lstat(f.getPath()).st_mode);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean ensurePrivateRuntimeDir(File dir) {
        if (dir == null) return false;
        if (PosixFs.ensurePrivateDirNoFollow(dir, 0700)) return true;
        if (PosixFs.existsLstat(dir)) {
            PosixFs.deleteRecursive(dir);
            if (PosixFs.ensurePrivateDirNoFollow(dir, 0700)) return true;
        }
        dir.mkdirs();
        try { Os.chmod(dir.getPath(), 0700); } catch (Throwable ignored) {}
        return dir.isDirectory() && !PosixFs.isSymlink(dir);
    }

    private static void acquireRuntimeId(String runtimeId) {
        if (runtimeId == null || runtimeId.isEmpty()) return;
        synchronized (RUNTIME_FS_LOCK) {
            Integer cur = ACTIVE_RUNTIME_IDS.get(runtimeId);
            ACTIVE_RUNTIME_IDS.put(runtimeId, cur != null ? (cur + 1) : 1);
        }
    }

    private static void releaseRuntimeId(String runtimeId) {
        if (runtimeId == null || runtimeId.isEmpty()) return;
        synchronized (RUNTIME_FS_LOCK) {
            Integer cur = ACTIVE_RUNTIME_IDS.get(runtimeId);
            if (cur == null || cur <= 1) ACTIVE_RUNTIME_IDS.remove(runtimeId);
            else ACTIVE_RUNTIME_IDS.put(runtimeId, cur - 1);
        }
    }

    /**
     * Removes legacy {@code cache/{wl,rt,in}} directories and stale {@code no_backup/{rt,in,wl}}
     * remnants from prior crashed processes without touching any active or starting sessions.
     */
    public static void cleanupStaleRuntimeDirsAsync(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        Thread t = new Thread(() -> cleanupStaleRuntimeDirs(app), "OronixRtCleanup");
        t.setDaemon(true);
        t.start();
    }

    static void cleanupStaleRuntimeDirs(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        synchronized (RUNTIME_FS_LOCK) {
            /* Legacy cache/{wl,rt,in} are never used by active sessions and are always safe to prune. */
            File cacheDir = app.getCacheDir();
            if (cacheDir != null) {
                for (String sub : new String[]{ "wl", "rt", "in" }) {
                    File legacy = new File(cacheDir, sub);
                    if (PosixFs.existsLstat(legacy)) {
                        PosixFs.deleteRecursive(legacy);
                    }
                }
            }
            Set<String> activeIds = new HashSet<>(ACTIVE_RUNTIME_IDS.keySet());
            synchronized (SESSIONS) {
                for (InstanceSession s : SESSIONS.values()) {
                    if (s.runtimeId != null && !s.runtimeId.isEmpty()) activeIds.add(s.runtimeId);
                    if (s.rtDir != null) activeIds.add(s.rtDir.getName());
                    if (s.vinputDir != null) activeIds.add(s.vinputDir.getName());
                    if (s.vusbDir != null) activeIds.add(s.vusbDir.getName());
                    if (s.usbStorageDir != null) activeIds.add(s.usbStorageDir.getName());
                }
            }
            pruneInactiveChildren(rtRootDir(app), activeIds);
            pruneInactiveChildren(vinputRootDir(app), activeIds);
            pruneInactiveChildren(vusbRootDir(app), activeIds);
            pruneInactiveChildren(usbStorageRootDir(app), activeIds);
            if (activeIds.isEmpty() && !WaylandServer.isRunning() && !PulseServer.isRunning()) {
                File wl = waylandDir(app);
                File[] kids = (wl.isDirectory() && !PosixFs.isSymlink(wl)) ? wl.listFiles() : null;
                if (kids != null) {
                    for (File k : kids) PosixFs.deleteRecursive(k);
                }
            }
        }
    }

    private static void pruneInactiveChildren(File root, Set<String> activeIds) {
        if (root == null || !root.isDirectory() || PosixFs.isSymlink(root)) return;
        File[] kids = root.listFiles();
        if (kids == null) return;
        for (File child : kids) {
            if (!activeIds.contains(child.getName())) {
                PosixFs.deleteRecursive(child);
            }
        }
    }

    static boolean isWaylandSocketPresent(Context ctx) {
        if (ctx == null) return false;
        String sockPath = WaylandServer.socketPath();
        File f = (sockPath != null && !sockPath.isEmpty())
            ? new File(sockPath) : waylandSocketFile(ctx);
        return isUnixSocketPresent(f);
    }

    static DiagnosticsLogic.RuntimeProbe probeInstanceRuntime(String instId) {
        InstanceSession sess = getRunningSession(instId);
        if (sess == null) return null;
        if (sess.rtDir == null) {
            return new DiagnosticsLogic.RuntimeProbe(false, false, false, false, false, false, false, false);
        }
        boolean rtExists = sess.rtDir.isDirectory() && !PosixFs.isSymlink(sess.rtDir);
        boolean xwlExpected = sess.xwayland != null && sess.xwayland.display() != null;
        boolean xwlDisplayExists = rtExists && new File(sess.rtDir, XwaylandSupervisor.XWL_DISPLAY_FILE).isFile();
        boolean portalExpected = sess.portal != null && sess.portal.isReady();
        boolean busExists = rtExists && isUnixSocketPresent(new File(sess.rtDir, "bus"));
        boolean dmabufExpected = sess.waylandAcquired && WaylandServer.isGpuAvailable();
        boolean dmabufExists = rtExists && new File(sess.rtDir, GuestConfigLogic.WL_DMABUF_MARKER).isFile();
        return new DiagnosticsLogic.RuntimeProbe(
            true, rtExists, xwlExpected, xwlDisplayExists, portalExpected, busExists, dmabufExpected, dmabufExists);
    }

    /* ---------------- Instance Session Lifecycle ---------------- */

    private static void syncRuntimeFlagFile(File rtDir, String name, boolean active) {
        File f = new File(rtDir, name);
        if (active) {
            try {
                PosixFs.writeTextIfChanged(f, "1\n");
            } catch (Throwable e) {
                Log.w(TAG, "Failed to write " + name + " marker in " + rtDir, e);
                AppLogStore.append("", AppLogStore.CAT_EVENT, "instance",
                    "Failed to write " + name + " marker: " + e.getMessage());
            }
        } else if (f.exists()) {
            f.delete();
        }
    }

    private static void syncDmabufMarker(File rtDir, boolean gpuAvailable,
                                         boolean needsGuestSync, boolean hasDmaheapImport) {
        if (rtDir == null || !rtDir.isDirectory()) return;
        syncRuntimeFlagFile(rtDir, GuestConfigLogic.WL_DMABUF_MARKER, gpuAvailable);
        syncRuntimeFlagFile(rtDir, GuestConfigLogic.WL_DMABUF_NOSYNC_MARKER, gpuAvailable && needsGuestSync);
        syncRuntimeFlagFile(rtDir, GuestConfigLogic.WL_DMABUF_HEAP_MARKER, gpuAvailable && hasDmaheapImport);
    }

    private static void syncUsbSdlHidMarker(File rtDir, boolean active) {
        if (rtDir == null || !rtDir.isDirectory()) return;
        syncRuntimeFlagFile(rtDir, GuestConfigLogic.USB_SDL_HID_MARKER, active);
    }

    /**
     * Synchronizes {@code <rtDir>/usb-sdl-hid} across all currently running instances so toggling
     * SDL HID via libusb (or triggering the USB kill-switch) takes effect immediately for newly
     * launched games and emulators without disturbing existing processes.
     */
    public static void syncUsbSdlHidMarkerAll(Context ctx) {
        boolean want = ctx != null
            && PrefsStore.isUsbBridgeEnabled(ctx)
            && PrefsStore.isUsbSdlHidLibusbEnabled(ctx)
            && UsbServer.isRunning();
        List<InstanceSession> sessions;
        synchronized (SESSIONS) {
            sessions = new ArrayList<>(SESSIONS.values());
        }
        for (InstanceSession sess : sessions) {
            if (sess == null || sess.closed || sess.rtDir == null) continue;
            syncUsbSdlHidMarker(sess.rtDir, want && sess.usbRegistered);
        }
    }

    private static void syncVgbmWrapper(File rtDir, boolean active) {
        if (rtDir == null || !rtDir.isDirectory()) return;
        File binDir = new File(rtDir, "bin");
        File wrapper = new File(binDir, GuestConfigLogic.VGBM_WRAPPER_NAME);
        if (active) {
            try {
                binDir.mkdirs();
                PosixFs.writeTextIfChanged(wrapper, GuestConfigLogic.buildVgbmWrapperScript());
                Os.chmod(wrapper.getPath(), 0755);
            } catch (Throwable e) {
                Log.w(TAG, "Failed to write " + GuestConfigLogic.VGBM_WRAPPER_NAME + " wrapper in " + binDir, e);
            }
        } else if (wrapper.exists()) {
            wrapper.delete();
        }
    }

    private static boolean hasRuntimeBind(String[] binds) {
        for (String b : binds) {
            if (b.endsWith(":/run/user/0")) return true;
        }
        return false;
    }

    private static String shortRuntimeId(String instId) {
        String raw = instId != null ? instId : "";
        String safe = InstanceStore.sanitizeId(raw);
        if (!safe.isEmpty() && safe.length() <= 20 && safe.equals(raw)) {
            return safe;
        }
        String hex = shortSha256Hex(raw, 8);
        if (safe.isEmpty()) return "i" + hex;
        int keep = Math.min(safe.length(), 11);
        while (keep > 0 && safe.charAt(keep - 1) == '-') keep--;
        return keep > 0 ? (safe.substring(0, keep) + "-" + hex) : ("i" + hex);
    }

    private static String shortSha256Hex(String input, int chars) {
        String full = PosixFs.sha256Hex(input.getBytes(StandardCharsets.UTF_8));
        if (!full.isEmpty()) return full.length() > chars ? full.substring(0, chars) : full;
        String h = Integer.toHexString(input.hashCode());
        return h.length() > chars ? h.substring(0, chars) : h;
    }

    private static String[] buildSessionBinds(Context ctx, Instance inst, String[] userBinds, File wlDir,
                                              File rtDir, File vinputDir, File vusbDir, File usbStorageDir,
                                              boolean wlOk, boolean paOk, boolean gpOk, boolean usbOk,
                                              boolean usbStorageOk) {
        List<String> sysBinds = new ArrayList<>();
        String nixBind = SharedNixStore.sharedNixBindSpec(ctx, inst.rootfsDir());
        if (nixBind != null) sysBinds.add(nixBind);
        String sshBind = InstanceProvisioner.sharedSshBindSpec(ctx, inst);
        if (sshBind != null) sysBinds.add(sshBind);
        String gpuBind = GuestGpuStore.guestGpuBindSpec(ctx, inst.rootfsDir());
        if (gpuBind != null) sysBinds.add(gpuBind);
        if (rtDir != null) {
            new File(inst.rootfsDir(), "run/user/0").mkdirs();
            sysBinds.add(rtDir.getPath() + ":/run/user/0");
            if (wlOk) sysBinds.add(new File(wlDir, "wayland-0").getPath() + ":/run/user/0/wayland-0");
            if (paOk) {
                sysBinds.add(new File(wlDir, PulseServer.COOKIE_NAME).getPath()
                    + ":/run/user/0/" + PulseServer.COOKIE_NAME);
            }
        }
        if (wlOk) {
            String nativeLibDir = ctx.getApplicationInfo().nativeLibraryDir;
            File shim = new File(nativeLibDir, "libzinkkopper.so");
            if (shim.isFile()) {
                sysBinds.add(shim.getAbsolutePath() + ":" + GuestConfigLogic.ZINK_SHIM_GUEST);
            }
            File vgbmShim = new File(nativeLibDir, "libvgbm.so");
            if (vgbmShim.isFile()) {
                sysBinds.add(vgbmShim.getAbsolutePath() + ":" + GuestConfigLogic.VGBM_SHIM_GUEST);
            }
        }
        if (gpOk && vinputDir != null) {
            new File(inst.rootfsDir(), "run/udev/data").mkdirs();
            sysBinds.add(new File(vinputDir, "dev").getPath() + ":/dev/input");
            sysBinds.add(new File(vinputDir, "sys-class-input").getPath() + ":/sys/class/input");
            sysBinds.add(new File(vinputDir, "sys-dev-input").getPath() + ":/sys/devices/virtual/input");
            sysBinds.add(new File(vinputDir, "sys-dev-char").getPath() + ":/sys/dev/char");
            sysBinds.add(new File(vinputDir, "udev-data").getPath() + ":/run/udev/data");
        }
        if (usbOk && vusbDir != null) {
            new File(inst.rootfsDir(), "dev/bus/usb").mkdirs();
            new File(inst.rootfsDir(), "sys/bus/usb/devices").mkdirs();
            sysBinds.add(new File(vusbDir, "dev").getPath() + ":/dev/bus/usb");
            sysBinds.add(new File(vusbDir, "sys-dev-usb").getPath() + ":/sys/devices/virtual/usb");
            sysBinds.add(new File(vusbDir, "sys-usb-devices").getPath() + ":/sys/bus/usb/devices");
            if (rtDir != null) {
                sysBinds.add(new File(vusbDir, "ctl").getPath() + ":/run/user/0/usb.sock");
            }
            if (!gpOk || vinputDir == null) {
                new File(inst.rootfsDir(), "run/udev/data").mkdirs();
                sysBinds.add(new File(vusbDir, "sys-dev-char").getPath() + ":/sys/dev/char");
                sysBinds.add(new File(vusbDir, "udev-data").getPath() + ":/run/udev/data");
            }
        }
        if (usbStorageOk && usbStorageDir != null && UsbStorageLogic.canAutoBindUsbStorage(userBinds)) {
            new File(inst.rootfsDir(), "mnt/usb").mkdirs();
            new File(inst.rootfsDir(), "mnt/.android-storage").mkdirs();
            sysBinds.add(UsbStorageLogic.HOST_STORAGE_ROOT + ":" + UsbStorageLogic.GUEST_STORAGE_BACKING_DIR);
            sysBinds.add(usbStorageDir.getPath() + ":" + UsbStorageLogic.GUEST_MOUNT_DIR);
        }
        return GuestConfigLogic.mergeBinds(sysBinds, userBinds);
    }

    public static InstanceSession startInstance(Context ctx, Instance inst, BooleanSupplier canCommit) {
        synchronized (SESSIONS) {
            if (!canCommit.getAsBoolean()) return null;
            InstanceSession existing = SESSIONS.get(inst.id);
            if (existing != null) return existing;
        }
        boolean wlOk = false, paOk = false, gpAcquired = false, gpRegistered = false;
        boolean usbAcquired = false, usbRegistered = false, usbStorageRegistered = false;
        PortalBridge.Session portal = null;
        XwaylandSupervisor xwl = null;
        File rtDir = null;
        File vinputDir = null;
        File vusbDir = null;
        File usbStorageDir = null;
        String runtimeId = shortRuntimeId(inst.id);
        acquireRuntimeId(runtimeId);
        try {
            File rootDir = inst.rootfsDir();
            if (!rootDir.isDirectory()) throw new IllegalStateException(I18n.t(S.svc_err_root_missing));
            GuestFsSync.syncRuntimeConfig(ctx, inst);
            File wlDir = waylandDir(ctx);
            ensurePrivateRuntimeDir(wlDir);
            wlOk = WaylandServer.acquire(ctx, new File(wlDir, "wayland-0").getAbsolutePath());
            PulseServer.setMicConfig(
                PrefsStore.isMicEffectivelyEnabled(ctx),
                AudioFocusLogic.micPresetNativeCode(PrefsStore.getMicPreset(ctx)));
            paOk = wlOk && PulseServer.acquire(wlDir) > 0;
            File inRoot = vinputRootDir(ctx);
            ensurePrivateRuntimeDir(inRoot);
            vinputDir = new File(inRoot, runtimeId);
            PosixFs.deleteRecursive(vinputDir);
            ensurePrivateRuntimeDir(vinputDir);
            new File(rootDir, "run/udev/data").mkdirs();
            gpAcquired = GamepadServer.acquire(ctx);
            gpRegistered = gpAcquired && GamepadServer.registerInstance(ctx, inst.id, vinputDir);
            String[] userBinds = inst.effectiveBinds(ctx);
            boolean usbBridgeEnabled = PrefsStore.isUsbBridgeEnabled(ctx);
            if (usbBridgeEnabled) {
                File vusbRoot = vusbRootDir(ctx);
                ensurePrivateRuntimeDir(vusbRoot);
                vusbDir = new File(vusbRoot, runtimeId);
                PosixFs.deleteRecursive(vusbDir);
                ensurePrivateRuntimeDir(vusbDir);
                File udevDataDir = (gpRegistered && vinputDir != null)
                    ? new File(vinputDir, "udev-data")
                    : new File(vusbDir, "udev-data");
                File sysDevCharDir = (gpRegistered && vinputDir != null)
                    ? new File(vinputDir, "sys-dev-char")
                    : new File(vusbDir, "sys-dev-char");
                UsbServer.acquire(ctx);
                usbAcquired = true;
                usbRegistered = UsbServer.registerInstance(ctx, inst.id, vusbDir, udevDataDir, sysDevCharDir);
                if (!usbRegistered) {
                    UsbServer.release();
                    usbAcquired = false;
                    PosixFs.deleteRecursive(vusbDir);
                    vusbDir = null;
                }
            }
            if (UsbStorageLogic.shouldBindUsbStorage(
                    usbBridgeEnabled,
                    PrefsStore.isUsbStorageMountEnabled(ctx),
                    UsbStorageManager.hasStoragePermission(ctx))
                    && UsbStorageLogic.canAutoBindUsbStorage(userBinds)) {
                File usbStorRoot = usbStorageRootDir(ctx);
                ensurePrivateRuntimeDir(usbStorRoot);
                usbStorageDir = new File(usbStorRoot, runtimeId);
                PosixFs.deleteRecursive(usbStorageDir);
                ensurePrivateRuntimeDir(usbStorageDir);
                usbStorageRegistered = UsbStorageManager.registerInstance(ctx, inst.id, usbStorageDir);
                if (!usbStorageRegistered) {
                    PosixFs.deleteRecursive(usbStorageDir);
                    usbStorageDir = null;
                }
            }
            if (!hasRuntimeBind(userBinds)) {
                File rtRoot = rtRootDir(ctx);
                ensurePrivateRuntimeDir(rtRoot);
                rtDir = new File(rtRoot, runtimeId);
                ensurePrivateRuntimeDir(rtDir);
                XwaylandSupervisor.cleanRuntimeFiles(rtDir);
                new File(rtDir, "oronix-wm.sock").delete();
                PosixFs.deleteRecursive(new File(rtDir, ".sysv"));
                PosixFs.deleteRecursive(new File(rtDir, "dnd"));
                boolean gpuAvail = wlOk && WaylandServer.isGpuAvailable();
                syncDmabufMarker(rtDir, gpuAvail,
                    gpuAvail && WaylandServer.needsGuestPresentSync(),
                    gpuAvail && WaylandServer.hasDmaheapImport());
                syncUsbSdlHidMarker(rtDir,
                    usbRegistered
                        && PrefsStore.isUsbBridgeEnabled(ctx)
                        && PrefsStore.isUsbSdlHidLibusbEnabled(ctx)
                        && UsbServer.isRunning());
                syncVgbmWrapper(rtDir, wlOk);
            }
            String[] binds = buildSessionBinds(
                ctx, inst, userBinds, wlDir, rtDir, vinputDir, vusbDir, usbStorageDir,
                wlOk, paOk, gpRegistered, usbRegistered, usbStorageRegistered);
            String janux = ctx.getApplicationInfo().nativeLibraryDir + "/libjanux.so";
            boolean hasRt = rtDir != null && hasRuntimeBind(binds);
            portal = hasRt ? PortalBridge.start(ctx, inst, janux, rtDir, binds) : null;
            if (wlOk && hasRt) {
                xwl = new XwaylandSupervisor(ctx, inst.id, rootDir, inst.shell, inst.fakeRoot,
                    inst.effectiveUsername(), janux, rtDir, binds);
            }
            boolean xwlOk = xwl != null && xwl.startAndAwait(1500);
            boolean portalOk = portal != null && portal.awaitReady(1000);
            InstanceSession sess = new InstanceSession(inst, binds, runtimeId, rtDir,
                vinputDir, vusbDir, usbStorageDir, wlOk, paOk, gpAcquired, gpRegistered,
                usbAcquired, usbRegistered, usbStorageRegistered, portal, xwl);
            synchronized (SESSIONS) {
                if (!canCommit.getAsBoolean()) {
                    throw new InterruptedException("Service destroyed during instance start");
                }
                SESSIONS.put(inst.id, sess);
            }
            String xwlDisp = xwl != null ? xwl.display() : null;
            Log.i(TAG, "Started instance " + inst.id + " wl=" + wlOk + " pa=" + paOk
                + " gp=" + gpRegistered + " usb=" + usbRegistered + " usbStor=" + usbStorageRegistered
                + " portal=" + portalOk + " xwl=" + xwlOk
                + (xwlOk && xwlDisp != null ? "(" + xwlDisp + ")" : ""));
            AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, "instance",
                "Instance started · " + inst.name + " (" + (wlOk ? "Wayland ready" : "no Wayland")
                + (paOk ? " · Audio ready" : "") + (gpRegistered ? " · Gamepad ready" : "")
                + (usbRegistered ? " · USB ready" : "")
                + (usbStorageRegistered ? " · USB-Storage ready" : "")
                + (portalOk ? " · Portal ready" : "")
                + (xwlOk && xwlDisp != null ? " · Xwayland " + xwlDisp : "") + ")");
            notifyStateChanged();
            return sess;
        } catch (Throwable t) {
            if (xwl != null) xwl.close();
            if (portal != null) portal.close();
            if ((xwl != null && xwl.hadSpawnAttempt()) || portal != null) {
                PtyBridge.killInstanceProcesses(
                    inst.rootfsPath, rtDir != null ? rtDir.getAbsolutePath() : null);
            }
            if (rtDir != null) PosixFs.deleteRecursive(rtDir);
            if (usbStorageRegistered) UsbStorageManager.unregisterInstance(inst.id);
            if (usbStorageDir != null) PosixFs.deleteRecursive(usbStorageDir);
            if (usbRegistered) UsbServer.unregisterInstance(inst.id);
            if (vusbDir != null) PosixFs.deleteRecursive(vusbDir);
            if (gpRegistered) GamepadServer.unregisterInstance(inst.id);
            if (vinputDir != null) PosixFs.deleteRecursive(vinputDir);
            releaseRuntimeId(runtimeId);
            if (usbAcquired) UsbServer.release();
            if (gpAcquired) GamepadServer.release();
            if (paOk) PulseServer.release();
            if (wlOk) WaylandServer.release();
            if (!canCommit.getAsBoolean() && t instanceof InterruptedException) {
                Log.i(TAG, "Aborted starting instance " + inst.id + " because service was destroyed");
            } else {
                Log.e(TAG, "Failed to start instance " + inst.id, t);
                AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, "instance",
                    "Instance start failed: " + t.getMessage());
            }
            notifyStateChanged();
            return null;
        }
    }

    public static boolean stopInstance(String instId) {
        if (instId == null) return false;
        InstanceSession sess;
        synchronized (SESSIONS) {
            sess = SESSIONS.remove(instId);
        }
        if (sess == null) return false;
        closeSessionResources(sess);
        AppLogStore.append(instId, AppLogStore.CAT_EVENT, "instance", "Instance stopped · " + sess.label);
        notifyStateChanged();
        return true;
    }

    public static void stopAll() {
        List<InstanceSession> copy;
        synchronized (SESSIONS) {
            copy = new ArrayList<>(SESSIONS.values());
            SESSIONS.clear();
        }
        for (InstanceSession s : copy) {
            closeSessionResources(s);
            AppLogStore.append(s.id, AppLogStore.CAT_EVENT, "instance", "Instance stopped · " + s.label);
        }
        notifyStateChanged();
    }

    public static List<InstanceSession> detachAllForDestroy(BooleanSupplier onDestroyUnderLock) {
        synchronized (SESSIONS) {
            if (!onDestroyUnderLock.getAsBoolean() || SESSIONS.isEmpty()) return null;
            List<InstanceSession> leftover = new ArrayList<>(SESSIONS.values());
            SESSIONS.clear();
            return leftover;
        }
    }

    public static void flushPendingStartFailed(String instId) {
        flushPendingStarts(instId, false);
        flushPendingTerms(instId, null);
    }

    public static void startAndFlushWaiters(Context ctx, String instId, BooleanSupplier isActive,
                                     java.util.function.Function<Instance, InstanceSession> starter) {
        if (!isActive.getAsBoolean()) {
            flushPendingStartFailed(instId);
            return;
        }
        Instance inst = InstanceStore.find(ctx, instId);
        if (inst == null) {
            flushPendingStartFailed(instId);
            return;
        }
        InstanceSession sess = starter.apply(inst);
        if (sess != null) {
            flushPendingStarts(instId, true);
            String url = hasPendingTerms(instId) ? TerminalSessionManager.ensureSharedTerminal(ctx, sess) : null;
            flushPendingTerms(instId, url);
        } else {
            flushPendingStartFailed(instId);
        }
    }

    public static void closeLeftoverAsync(List<InstanceSession> leftover) {
        if (leftover == null || leftover.isEmpty()) return;
        Thread cleanup = new Thread(() -> {
            for (InstanceSession s : leftover) {
                closeSessionResources(s);
                AppLogStore.append(s.id, AppLogStore.CAT_EVENT, "instance", "Instance stopped · " + s.label);
            }
            notifyStateChanged();
        }, "OronixSvcDestroy");
        cleanup.setDaemon(false);
        cleanup.start();
    }

    static void closeSessionResources(InstanceSession sess) {
        sess.closed = true;
        TerminalSessionManager.closeInstanceTerminals(sess.id);
        AppProcessRunner.stopAllForInstance(sess.id);
        if (sess.xwayland != null) sess.xwayland.close();
        if (sess.portal != null) sess.portal.close();
        int orphans = PtyBridge.killInstanceProcesses(
            sess.rootfs, sess.rtDir != null ? sess.rtDir.getAbsolutePath() : null);
        if (orphans > 0) {
            Log.i(TAG, "Killed " + orphans + " orphan process(es) for " + sess.id);
            AppLogStore.append(sess.id, AppLogStore.CAT_EVENT, "instance",
                "Cleaned up " + orphans + " orphan process(es)");
        }
        if (sess.rtDir != null) {
            syncDmabufMarker(sess.rtDir, false, false, false);
            syncUsbSdlHidMarker(sess.rtDir, false);
            syncVgbmWrapper(sess.rtDir, false);
            XwaylandSupervisor.cleanRuntimeFiles(sess.rtDir);
            new File(sess.rtDir, "oronix-wm.sock").delete();
            PosixFs.deleteRecursive(new File(sess.rtDir, ".sysv"));
            PosixFs.deleteRecursive(new File(sess.rtDir, "dnd"));
            PosixFs.deleteRecursive(sess.rtDir);
        }
        if (sess.usbStorageRegistered) UsbStorageManager.unregisterInstance(sess.id);
        if (sess.usbStorageDir != null) PosixFs.deleteRecursive(sess.usbStorageDir);
        if (sess.usbRegistered) UsbServer.unregisterInstance(sess.id);
        if (sess.vusbDir != null) PosixFs.deleteRecursive(sess.vusbDir);
        if (sess.gamepadRegistered) GamepadServer.unregisterInstance(sess.id);
        if (sess.vinputDir != null) PosixFs.deleteRecursive(sess.vinputDir);
        releaseRuntimeId(sess.runtimeId);
        if (sess.usbAcquired) UsbServer.release();
        if (sess.gamepadAcquired) GamepadServer.release();
        if (sess.pulseAcquired) PulseServer.release();
        if (sess.waylandAcquired) WaylandServer.release();
    }

    /**
     * Marks active {@code xwayland-satellite} processes as intentionally stopped before
     * {@link WaylandServer} tears down client sockets during a compositor restart, preventing
     * benign {@code BrokenPipe} ({@code code=101}) exits from logging false-alarm warnings or
     * incrementing crash backoff.
     *
     * <p>Lock order: invoked under {@code WaylandServer.class}; acquires {@code SESSIONS} briefly
     * (snapshot only, released before iterating), then {@code XwaylandSupervisor.lock} ->
     * {@code ReliabilityMonitor.USER_KILL_LOCK}. None of those locks ever acquire
     * {@code WaylandServer.class}.
     */
    public static void onBeforeWaylandRestart() {
        List<InstanceSession> sessions;
        synchronized (SESSIONS) {
            sessions = new ArrayList<>(SESSIONS.values());
        }
        for (InstanceSession sess : sessions) {
            if (sess.closed || !sess.waylandAcquired || sess.xwayland == null) continue;
            sess.xwayland.markUserStoppedBeforeWaylandRestart();
        }
    }

    public static void onWaylandRestarted() {
        List<InstanceSession> sessions;
        synchronized (SESSIONS) {
            sessions = new ArrayList<>(SESSIONS.values());
        }
        long waylandGen = WaylandServer.startGeneration();
        boolean gpuAvail = WaylandServer.isGpuAvailable();
        boolean needsGuestSync = gpuAvail && WaylandServer.needsGuestPresentSync();
        boolean hasDmaheapImport = gpuAvail && WaylandServer.hasDmaheapImport();
        List<InstanceSession> toRespawn = new ArrayList<>();
        for (InstanceSession sess : sessions) {
            if (sess.closed) continue;
            if (sess.rtDir != null) {
                ensurePrivateRuntimeDir(sess.rtDir);
                boolean instGpu = sess.waylandAcquired && gpuAvail;
                syncDmabufMarker(sess.rtDir, instGpu, instGpu && needsGuestSync, instGpu && hasDmaheapImport);
                syncVgbmWrapper(sess.rtDir, sess.waylandAcquired);
            }
            if (!sess.waylandAcquired || sess.xwayland == null) continue;
            sess.xwayland.markUserStoppedForRestart(waylandGen);
            toRespawn.add(sess);
        }
        if (toRespawn.isEmpty()) {
            notifyStateChanged();
            return;
        }
        Thread t = new Thread(() -> {
            for (InstanceSession sess : toRespawn) {
                if (sess.closed) continue;
                try {
                    sess.xwayland.respawnAfterWaylandRestart(1500, waylandGen);
                } catch (Throwable e) {
                    Log.w(TAG, "Failed to respawn Xwayland after Wayland restart for " + sess.id, e);
                    AppLogStore.append(sess.id, AppLogStore.CAT_EVENT, "xwayland",
                        "Failed to respawn Xwayland after Wayland restart: " + e.getMessage());
                }
            }
            notifyStateChanged();
        }, "RespawnXwayland");
        t.setDaemon(true);
        t.start();
        notifyStateChanged();
    }
}
