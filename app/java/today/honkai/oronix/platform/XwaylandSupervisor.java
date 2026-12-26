package today.honkai.oronix.platform;

import android.content.Context;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import today.honkai.oronix.PtyBridge;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.GuestPathResolver;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.x11.X11ImeBridge;

/**
 * Per-instance {@code xwayland-satellite} display server supervisor: startup, display discovery,
 * crash monitoring with bounded restart backoff, Wayland-restart recovery, and teardown.
 */
final class XwaylandSupervisor {
    private static final String TAG = "Oronix";
    private static final String XWL_READY_PREFIX = "Connected to Xwayland on ";
    static final String XWL_DISPLAY_FILE = "xwayland-display";
    private static final long CRASH_UPTIME_RESET_MS = 10_000L;
    private static final long[] RESTART_BACKOFF_MS = { 250L, 500L, 1000L, 2000L };

    private static final String[] BIN_DIRS = {
        "/usr/bin", "/bin", "/usr/local/bin", "/root/.nix-profile/bin",
        InstanceProvisioner.RUNTIME_STATE + "/bin", "/nix/var/nix/profiles/default/bin"
    };

    private static final class ProcessState {
        final Context appCtx;
        final String instanceId;
        final File rootfs;
        final File rtDir;
        final File displayFile;
        final int pid;
        final long waylandGen;
        final long startElapsedMs;
        final AtomicBoolean reaped = new AtomicBoolean(false);
        final AtomicBoolean closed = new AtomicBoolean(false);
        final CountDownLatch readyLatch = new CountDownLatch(1);
        volatile String display;
        volatile boolean exited;
        volatile boolean userStopped;
        volatile boolean needsRespawn;

        ProcessState(Context appCtx, String instanceId, File rootfs, File rtDir, File displayFile,
                     int pid, long waylandGen) {
            this.appCtx = appCtx;
            this.instanceId = instanceId;
            this.rootfs = rootfs;
            this.rtDir = rtDir;
            this.displayFile = displayFile;
            this.pid = pid;
            this.waylandGen = waylandGen;
            this.startElapsedMs = SystemClock.elapsedRealtime();
        }

        void markUserStopped() {
            userStopped = true;
            if (pid > 0) ReliabilityMonitor.markUserKilledPid(pid);
        }

        boolean isDead() {
            return closed.get() || exited;
        }

        boolean awaitReady(long timeoutMs) {
            try {
                return readyLatch.await(Math.max(0L, timeoutMs), TimeUnit.MILLISECONDS)
                    && display != null && !isDead();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return display != null && !isDead();
            }
        }

        String socketPath() {
            String disp = display;
            if (isDead() || disp == null || !disp.startsWith(":")) return null;
            return new File(rootfs, "tmp/.X11-unix/X" + disp.substring(1)).getAbsolutePath();
        }

        void writeDisplayFile(String disp) {
            if (rtDir != null && !rtDir.isDirectory()) {
                rtDir.mkdirs();
                try { Os.chmod(rtDir.getPath(), 0700); } catch (Throwable ignored) {}
            }
            File tmp = new File(rtDir, XWL_DISPLAY_FILE + ".tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write((disp + "\n").getBytes(StandardCharsets.UTF_8));
            } catch (Throwable t) {
                tmp.delete();
                return;
            }
            if (!tmp.renameTo(displayFile)) tmp.delete();
        }

        void cleanupFiles() {
            displayFile.delete();
            String disp = display;
            if (disp != null && disp.startsWith(":")) {
                String num = disp.substring(1);
                File sock = new File(rootfs, "tmp/.X11-unix/X" + num);
                X11ImeBridge.closeSocket(sock.getAbsolutePath());
                new File(rootfs, "tmp/.X" + num + "-lock").delete();
                sock.delete();
            }
            cleanStaleSockets(rtDir);
        }

        void close() {
            markUserStopped();
            if (!closed.compareAndSet(false, true)) return;
            exited = true;
            readyLatch.countDown();
            if (reaped.compareAndSet(false, true) && pid > 0) PtyBridge.killGroup(pid, true);
            cleanupFiles();
        }
    }

    private final Context appCtx;
    private final String instanceId;
    private final File rootfs;
    private final String shell;
    private final boolean fakeRoot;
    private final String username;
    private final String janux;
    private final File rtDir;
    private final String[] binds;
    private final Object lock = new Object();

    private volatile ProcessState current;
    private volatile boolean closed;
    private volatile boolean spawnedAny;
    private int consecutiveCrashes;
    private long nextRestartAllowedElapsedMs;

    XwaylandSupervisor(Context ctx, String instanceId, File rootfs, String shell, boolean fakeRoot,
                       String username, String janux, File rtDir, String[] binds) {
        this.appCtx = ctx != null ? ctx.getApplicationContext() : null;
        this.instanceId = instanceId;
        this.rootfs = rootfs;
        this.shell = shell;
        this.fakeRoot = fakeRoot;
        this.username = username;
        this.janux = janux;
        this.rtDir = rtDir;
        this.binds = binds;
    }

    static String findGuestBin(File rootfs, String name) {
        if (rootfs == null || !rootfs.isDirectory()) return null;
        for (String dir : BIN_DIRS) {
            String cand = dir + "/" + name;
            File f = GuestPathResolver.resolveGuestPath(rootfs, cand);
            if (f != null && f.isFile()) return cand;
        }
        return null;
    }

    static void cleanStaleSockets(File rtDir) {
        if (rtDir == null) return;
        File[] files = rtDir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.getName().startsWith("xwls-")) f.delete();
        }
    }

    static void cleanRuntimeFiles(File rtDir) {
        if (rtDir == null) return;
        new File(rtDir, XWL_DISPLAY_FILE).delete();
        cleanStaleSockets(rtDir);
    }

    private static String parseDisplay(String line) {
        int idx = line.indexOf(XWL_READY_PREFIX);
        if (idx < 0) return null;
        int p = idx + XWL_READY_PREFIX.length();
        if (p >= line.length() || line.charAt(p) != ':') return null;
        int end = p + 1;
        while (end < line.length() && Character.isDigit(line.charAt(end)) && end - p <= 5) end++;
        return end > p + 1 ? line.substring(p, end) : null;
    }

    private static boolean isUnixSocketPresent(String path) {
        if (path == null || path.isEmpty()) return false;
        try {
            return OsConstants.S_ISSOCK(Os.lstat(path).st_mode);
        } catch (Throwable ignored) {
            return false;
        }
    }

    boolean hadSpawnAttempt() {
        return spawnedAny;
    }

    boolean startAndAwait(long timeoutMs) {
        return ensureReady(timeoutMs);
    }

    private static boolean needsRespawnFor(ProcessState ps, long curWaylandGen) {
        return ps != null && (ps.needsRespawn || ps.waylandGen < curWaylandGen);
    }

    boolean ensureReady(long timeoutMs) {
        if (closed || rtDir == null) return false;
        boolean skipBackoff = false;
        long wlGen = WaylandServer.startGeneration();
        ProcessState cur = current;
        if (cur != null && !cur.isDead() && !needsRespawnFor(cur, wlGen)) {
            if (!cur.awaitReady(timeoutMs)) return false;
            wlGen = WaylandServer.startGeneration();
            if (!needsRespawnFor(cur, wlGen)) {
                String disp = cur.display;
                if (disp == null || disp.isEmpty()) return false;
                String sockPath = cur.socketPath();
                if (!isUnixSocketPresent(sockPath)) {
                    Log.w(TAG, "Xwayland socket missing on host (" + disp + ", " + sockPath
                        + ") for " + instanceId + "; respawning xwayland-satellite");
                    AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "xwayland",
                        "Xwayland socket missing on host (" + disp + "); respawning xwayland-satellite");
                    synchronized (lock) {
                        if (closed) return false;
                        if (current == cur) {
                            cur.close();
                            current = null;
                            consecutiveCrashes = 0;
                            nextRestartAllowedElapsedMs = 0L;
                        }
                    }
                    skipBackoff = true;
                } else {
                    if (!cur.displayFile.isFile() || cur.displayFile.length() < 2L) {
                        cur.writeDisplayFile(disp);
                        Log.w(TAG, "Restored missing xwayland-display (" + disp + ") for " + instanceId);
                        AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "xwayland",
                            "Restored missing xwayland-display (" + disp + ")");
                    }
                    return true;
                }
            } else {
                skipBackoff = true;
            }
        } else if (cur != null && needsRespawnFor(cur, wlGen)) {
            skipBackoff = true;
        }

        long backoffWaitMs = 0L;
        if (!skipBackoff) {
            synchronized (lock) {
                if (closed) return false;
                backoffWaitMs = nextRestartAllowedElapsedMs - SystemClock.elapsedRealtime();
            }
        }
        long remainingMs = timeoutMs;
        if (backoffWaitMs > 0L && remainingMs > 0L) {
            long sleepMs = Math.min(backoffWaitMs, Math.max(0L, remainingMs / 2));
            if (sleepMs > 0L) {
                try {
                    Thread.sleep(sleepMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                remainingMs = Math.max(0L, remainingMs - sleepMs);
            }
        }

        ProcessState started;
        synchronized (lock) {
            if (closed) return false;
            long curWlGen = WaylandServer.startGeneration();
            if (current != null && !current.isDead() && !needsRespawnFor(current, curWlGen)) {
                started = current;
            } else {
                if (current != null && needsRespawnFor(current, curWlGen)) {
                    current.close();
                    current = null;
                    consecutiveCrashes = 0;
                    nextRestartAllowedElapsedMs = 0L;
                }
                started = spawnLocked();
                current = started;
            }
        }
        return started != null && started.awaitReady(remainingMs);
    }

    private ProcessState spawnLocked() {
        String sat = findGuestBin(rootfs, "xwayland-satellite");
        String xwl = sat != null ? findGuestBin(rootfs, "Xwayland") : null;
        if (sat == null || xwl == null) return null;

        if (!rtDir.isDirectory()) {
            rtDir.mkdirs();
            try { Os.chmod(rtDir.getPath(), 0700); } catch (Throwable ignored) {}
        }
        File displayFile = new File(rtDir, XWL_DISPLAY_FILE);
        displayFile.delete();
        cleanStaleSockets(rtDir);
        File x11Dir = new File(rootfs, "tmp/.X11-unix");
        x11Dir.mkdirs();
        try { Os.chmod(x11Dir.getPath(), 01777); } catch (Throwable ignored) {}

        String xwlDir = xwl.substring(0, xwl.lastIndexOf('/'));
        String pathPrefix = ("/usr/bin".equals(xwlDir) || "/bin".equals(xwlDir))
            ? "" : ("export PATH=" + GuestConfigLogic.shQuote(xwlDir) + ":\"$PATH\"; ");
        String cmd = "unset LD_PRELOAD MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER DISPLAY; "
            + "export ORONIX_DISABLE_ZINK_SHIM=1; "
            + pathPrefix + "export RUST_LOG=\"${RUST_LOG:-info}\"; "
            + "exec " + GuestConfigLogic.shQuote(sat) + " -glamor none -nolisten tcp";
        long waylandGen = WaylandServer.startGeneration();
        int[] pair = PtyBridge.spawnPipe(janux, rootfs.getAbsolutePath(), shell, cmd, binds, fakeRoot, username);
        if (pair == null || pair.length < 2 || pair[0] < 0) {
            Log.w(TAG, "Failed to spawn xwayland-satellite for " + instanceId);
            return null;
        }
        spawnedAny = true;
        ProcessState ps = new ProcessState(appCtx, instanceId, rootfs, rtDir, displayFile, pair[1], waylandGen);
        int pipeFd = pair[0];
        Thread reader = new Thread(() -> readLoop(ps, pipeFd), "Xwl-" + instanceId);
        reader.setDaemon(true);
        reader.start();
        return ps;
    }

    private void readLoop(ProcessState ps, int pipeFd) {
        byte[] buf = new byte[2048];
        StringBuilder lineBuf = new StringBuilder();
        StringBuilder tail = new StringBuilder();
        try {
            int n;
            while ((n = PtyBridge.readFd(pipeFd, buf)) > 0) {
                lineBuf.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                int nl;
                while ((nl = lineBuf.indexOf("\n")) >= 0) {
                    String line = lineBuf.substring(0, nl).trim();
                    lineBuf.delete(0, nl + 1);
                    if (line.isEmpty()) continue;
                    if (ps.display == null) {
                        String parsed = parseDisplay(line);
                        if (parsed != null && !ps.closed.get()) {
                            ps.writeDisplayFile(parsed);
                            ps.display = parsed;
                            ps.readyLatch.countDown();
                        }
                    }
                    AppLogStore.append(instanceId, AppLogStore.CAT_APP, "xwayland", line);
                    if (tail.length() > 1500) tail.delete(0, tail.length() - 900);
                    if (tail.length() > 0) tail.append('\n');
                    tail.append(line);
                }
            }
        } finally {
            PtyBridge.closeFd(pipeFd);
            long detailed = (ps.reaped.compareAndSet(false, true) && ps.pid > 0)
                ? PtyBridge.waitPidDetailed(ps.pid) : 0L;
            int rc = PtyBridge.exitCodeOf(detailed);
            boolean unexpected = !ps.userStopped && !ps.closed.get() && !closed;
            if (unexpected) {
                recordCrashBackoff(ps, rc);
                if (rc == 137 && !ReliabilityMonitor.wasRecentlyUserKilled(ps.pid)) {
                    ReliabilityMonitor.recordSigkill(ps.appCtx, "xwayland-satellite", instanceId,
                        detailed, false, false, tail.toString());
                }
            }
            ps.cleanupFiles();
            ps.exited = true;
            ps.readyLatch.countDown();
        }
    }

    private void recordCrashBackoff(ProcessState ps, int rc) {
        long now = SystemClock.elapsedRealtime();
        long uptimeMs = Math.max(0L, now - ps.startElapsedMs);
        int crashes;
        synchronized (lock) {
            if (uptimeMs >= CRASH_UPTIME_RESET_MS) {
                consecutiveCrashes = 1;
            } else {
                consecutiveCrashes = Math.min(consecutiveCrashes + 1, RESTART_BACKOFF_MS.length);
            }
            crashes = consecutiveCrashes;
            long backoff = RESTART_BACKOFF_MS[Math.min(crashes - 1, RESTART_BACKOFF_MS.length - 1)];
            nextRestartAllowedElapsedMs = now + backoff;
        }
        Log.w(TAG, "xwayland-satellite exited unexpectedly for " + instanceId
            + " (code=" + rc + ", crashes=" + crashes + ")");
        AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "xwayland",
            "xwayland-satellite exited unexpectedly (code=" + rc + ")");
    }

    void markUserStoppedBeforeWaylandRestart() {
        synchronized (lock) {
            consecutiveCrashes = 0;
            nextRestartAllowedElapsedMs = 0L;
            ProcessState cur = current;
            if (cur != null) {
                cur.markUserStopped();
            }
        }
    }

    void markUserStoppedForRestart(long waylandGen) {
        synchronized (lock) {
            consecutiveCrashes = 0;
            nextRestartAllowedElapsedMs = 0L;
            ProcessState cur = current;
            if (cur != null && cur.waylandGen < waylandGen) {
                cur.markUserStopped();
                cur.needsRespawn = true;
            }
        }
    }

    void respawnAfterWaylandRestart(long timeoutMs, long waylandGen) {
        synchronized (lock) {
            if (closed) return;
            consecutiveCrashes = 0;
            nextRestartAllowedElapsedMs = 0L;
            ProcessState old = current;
            if (old != null) {
                if (!old.needsRespawn && !old.isDead() && old.waylandGen >= waylandGen) {
                    /* Already freshly respawned by a concurrent ensureReady() after Wayland restart. */
                    return;
                }
                old.close();
                current = null;
            }
        }
        if (!closed) ensureReady(timeoutMs);
    }

    int activePid() {
        ProcessState cur = current;
        return (cur != null && !cur.isDead() && cur.pid > 0) ? cur.pid : -1;
    }

    String display() {
        ProcessState cur = current;
        return (cur != null && !cur.isDead()) ? cur.display : null;
    }

    String socketPath() {
        ProcessState cur = current;
        return cur != null ? cur.socketPath() : null;
    }

    void close() {
        ProcessState old;
        synchronized (lock) {
            closed = true;
            old = current;
            current = null;
        }
        if (old != null) old.close();
    }
}
