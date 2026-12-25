package today.honkai.oronix.platform;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.system.Os;
import android.util.Log;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
import today.honkai.oronix.portal.PortalBridge;

/**
 * Per-instance runtime session registry, shared Wayland/Pulse/Gamepad/Portal/Xwayland lifecycle,
 * pending start/terminal waiter coordination, and teardown cleanup.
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
        final File rtDir;
        final File vinputDir;
        final boolean waylandAcquired;
        final boolean pulseAcquired;
        final boolean gamepadAcquired;
        final boolean gamepadRegistered;
        final PortalBridge.Session portal;
        final XwaylandSupervisor xwayland;
        volatile boolean closed;

        InstanceSession(Instance inst, String[] binds, File rtDir, File vinputDir,
                        boolean waylandAcquired, boolean pulseAcquired,
                        boolean gamepadAcquired, boolean gamepadRegistered,
                        PortalBridge.Session portal, XwaylandSupervisor xwayland) {
            this.id = inst.id;
            this.label = inst.name;
            this.rootfs = inst.rootfsPath;
            this.shell = inst.shell;
            this.fakeRoot = inst.fakeRoot;
            this.username = inst.effectiveUsername();
            this.binds = binds;
            this.rtDir = rtDir;
            this.vinputDir = vinputDir;
            this.waylandAcquired = waylandAcquired;
            this.pulseAcquired = pulseAcquired;
            this.gamepadAcquired = gamepadAcquired;
            this.gamepadRegistered = gamepadRegistered;
            this.portal = portal;
            this.xwayland = xwayland;
        }

        void ensureXwaylandReady(long timeoutMs) {
            if (!closed && xwayland != null) {
                xwayland.ensureReady(timeoutMs);
            }
        }
    }

    private static final Map<String, InstanceSession> SESSIONS = new LinkedHashMap<>();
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

    private static String shortVinputId(String instId) {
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
                                              File rtDir, File vinputDir,
                                              boolean wlOk, boolean paOk, boolean gpOk) {
        List<String> sysBinds = new ArrayList<>();
        String nixBind = SharedNixStore.sharedNixBindSpec(ctx, inst.rootfsDir());
        if (nixBind != null) sysBinds.add(nixBind);
        String sshBind = InstanceProvisioner.sharedSshBindSpec(ctx, inst);
        if (sshBind != null) sysBinds.add(sshBind);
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
        return GuestConfigLogic.mergeBinds(sysBinds, userBinds);
    }

    public static InstanceSession startInstance(Context ctx, Instance inst, BooleanSupplier canCommit) {
        synchronized (SESSIONS) {
            if (!canCommit.getAsBoolean()) return null;
            InstanceSession existing = SESSIONS.get(inst.id);
            if (existing != null) return existing;
        }
        boolean wlOk = false, paOk = false, gpAcquired = false, gpRegistered = false;
        PortalBridge.Session portal = null;
        XwaylandSupervisor xwl = null;
        File rtDir = null;
        File vinputDir = null;
        try {
            File rootDir = inst.rootfsDir();
            if (!rootDir.isDirectory()) throw new IllegalStateException(I18n.t(S.svc_err_root_missing));
            GuestFsSync.syncRuntimeConfig(ctx, inst);
            File wlDir = new File(ctx.getCacheDir(), "wl");
            wlDir.mkdirs();
            try { Os.chmod(wlDir.getPath(), 0700); } catch (Throwable ignored) {}
            wlOk = WaylandServer.acquire(ctx, new File(wlDir, "wayland-0").getAbsolutePath());
            PulseServer.setMicConfig(
                PrefsStore.isMicEffectivelyEnabled(ctx),
                AudioFocusLogic.micPresetNativeCode(PrefsStore.getMicPreset(ctx)));
            paOk = wlOk && PulseServer.acquire(wlDir) > 0;
            File inRoot = new File(ctx.getCacheDir(), "in");
            inRoot.mkdirs();
            try { Os.chmod(inRoot.getPath(), 0700); } catch (Throwable ignored) {}
            vinputDir = new File(inRoot, shortVinputId(inst.id));
            PosixFs.deleteRecursive(vinputDir);
            vinputDir.mkdirs();
            try { Os.chmod(vinputDir.getPath(), 0700); } catch (Throwable ignored) {}
            new File(rootDir, "run/udev/data").mkdirs();
            gpAcquired = GamepadServer.acquire(ctx);
            gpRegistered = gpAcquired && GamepadServer.registerInstance(ctx, inst.id, vinputDir);
            String[] userBinds = inst.effectiveBinds(ctx);
            if (!hasRuntimeBind(userBinds)) {
                String safeId = InstanceStore.sanitizeId(inst.id);
                if (safeId.isEmpty()) safeId = Integer.toHexString(inst.id.hashCode());
                rtDir = new File(new File(ctx.getCacheDir(), "rt"), safeId);
                rtDir.mkdirs();
                try { Os.chmod(rtDir.getPath(), 0700); } catch (Throwable ignored) {}
                XwaylandSupervisor.cleanRuntimeFiles(rtDir);
                new File(rtDir, "oronix-wm.sock").delete();
                PosixFs.deleteRecursive(new File(rtDir, ".sysv"));
                PosixFs.deleteRecursive(new File(rtDir, "dnd"));
                boolean gpuAvail = wlOk && WaylandServer.isGpuAvailable();
                syncDmabufMarker(rtDir, gpuAvail,
                    gpuAvail && WaylandServer.needsGuestPresentSync(),
                    gpuAvail && WaylandServer.hasDmaheapImport());
                syncVgbmWrapper(rtDir, wlOk);
            }
            String[] binds = buildSessionBinds(ctx, inst, userBinds, wlDir, rtDir, vinputDir, wlOk, paOk, gpRegistered);
            String janux = ctx.getApplicationInfo().nativeLibraryDir + "/libjanux.so";
            boolean hasRt = rtDir != null && hasRuntimeBind(binds);
            portal = hasRt ? PortalBridge.start(ctx, inst, janux, rtDir, binds) : null;
            if (wlOk && hasRt) {
                xwl = new XwaylandSupervisor(ctx, inst.id, rootDir, inst.shell, inst.fakeRoot,
                    inst.effectiveUsername(), janux, rtDir, binds);
            }
            boolean xwlOk = xwl != null && xwl.startAndAwait(1500);
            boolean portalOk = portal != null && portal.awaitReady(1000);
            InstanceSession sess = new InstanceSession(inst, binds, rtDir, vinputDir,
                wlOk, paOk, gpAcquired, gpRegistered, portal, xwl);
            synchronized (SESSIONS) {
                if (!canCommit.getAsBoolean()) {
                    throw new InterruptedException("Service destroyed during instance start");
                }
                SESSIONS.put(inst.id, sess);
            }
            String xwlDisp = xwl != null ? xwl.display() : null;
            Log.i(TAG, "Started instance " + inst.id + " wl=" + wlOk + " pa=" + paOk
                + " gp=" + gpRegistered + " portal=" + portalOk + " xwl=" + xwlOk
                + (xwlOk && xwlDisp != null ? "(" + xwlDisp + ")" : ""));
            AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, "instance",
                "Instance started · " + inst.name + " (" + (wlOk ? "Wayland ready" : "no Wayland")
                + (paOk ? " · Audio ready" : "") + (gpRegistered ? " · Gamepad ready" : "")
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
            if (gpRegistered) GamepadServer.unregisterInstance(inst.id);
            if (vinputDir != null) PosixFs.deleteRecursive(vinputDir);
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
            syncVgbmWrapper(sess.rtDir, false);
            XwaylandSupervisor.cleanRuntimeFiles(sess.rtDir);
            new File(sess.rtDir, "oronix-wm.sock").delete();
            PosixFs.deleteRecursive(new File(sess.rtDir, ".sysv"));
            PosixFs.deleteRecursive(new File(sess.rtDir, "dnd"));
        }
        if (sess.gamepadRegistered) GamepadServer.unregisterInstance(sess.id);
        if (sess.vinputDir != null) PosixFs.deleteRecursive(sess.vinputDir);
        if (sess.gamepadAcquired) GamepadServer.release();
        if (sess.pulseAcquired) PulseServer.release();
        if (sess.waylandAcquired) WaylandServer.release();
    }

    public static void onWaylandRestarted() {
        List<InstanceSession> sessions;
        synchronized (SESSIONS) {
            sessions = new ArrayList<>(SESSIONS.values());
        }
        boolean gpuAvail = WaylandServer.isGpuAvailable();
        boolean needsGuestSync = gpuAvail && WaylandServer.needsGuestPresentSync();
        boolean hasDmaheapImport = gpuAvail && WaylandServer.hasDmaheapImport();
        List<InstanceSession> toRespawn = new ArrayList<>();
        for (InstanceSession sess : sessions) {
            if (sess.closed) continue;
            if (sess.rtDir != null) {
                boolean instGpu = sess.waylandAcquired && gpuAvail;
                syncDmabufMarker(sess.rtDir, instGpu, instGpu && needsGuestSync, instGpu && hasDmaheapImport);
            }
            if (!sess.waylandAcquired || sess.xwayland == null) continue;
            sess.xwayland.markUserStoppedForRestart();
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
                    sess.xwayland.respawnAfterWaylandRestart(1500);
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
