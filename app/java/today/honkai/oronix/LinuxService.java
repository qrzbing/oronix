package today.honkai.oronix;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.system.Os;
import android.util.Log;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

public final class LinuxService extends Service {
    private static final String TAG = "Oronix";
    private static final String CHANNEL_ID = "oronix_session";
    private static final int NOTIF_ID = 1001;

    private static final String ACTION_START = "today.honkai.oronix.START_INSTANCE";
    private static final String ACTION_STOP = "today.honkai.oronix.STOP_INSTANCE";
    private static final String ACTION_RESTART = "today.honkai.oronix.RESTART_INSTANCE";
    private static final String ACTION_STOP_ALL = "today.honkai.oronix.STOP_ALL";
    private static final String ACTION_LAUNCH_APP = "today.honkai.oronix.LAUNCH_APP";
    private static final String EXTRA_INSTANCE_ID = "instance_id";
    private static final String EXTRA_APP_KEY = "app_key";
    private static final String EXTRA_LAUNCH_TOKEN = "launch_token";

    interface LaunchListener {
        void onAppExited(int token, int exitCode, String tail);
        void onLaunchError(int token, String error);
    }

    static final class RunningAppInfo {
        final int token;
        final int pid;
        final String instanceId;
        final String instanceName;
        final String appKey;
        final String name;
        final String wmClass;
        final String execBase;
        final long startTimeMs;

        RunningAppInfo(int token, int pid, String instanceId, String instanceName,
                       String appKey, String name, String wmClass, String execBase, long startTimeMs) {
            this.token = token;
            this.pid = pid;
            this.instanceId = instanceId != null ? instanceId : "";
            this.instanceName = instanceName != null ? instanceName : "";
            this.appKey = appKey != null ? appKey : "";
            this.name = name != null ? name : "";
            this.wmClass = wmClass != null ? wmClass : "";
            this.execBase = execBase != null ? execBase : "";
            this.startTimeMs = startTimeMs;
        }
    }

    static final class SharedTerminalInfo {
        final String instanceId;
        final String instanceName;
        final int pid;

        SharedTerminalInfo(String instanceId, String instanceName, int pid) {
            this.instanceId = instanceId != null ? instanceId : "";
            this.instanceName = instanceName != null ? instanceName : "";
            this.pid = pid;
        }
    }

    private static final class RunningApp {
        final int token;
        final int pid;
        final int pipeFd;
        final String instanceId;
        final String instanceName;
        final String appKey;
        final String name;
        final String wmClass;
        final String execBase;
        final long startTimeMs;
        final AtomicBoolean reaped = new AtomicBoolean(false);
        final StringBuilder tail = new StringBuilder();
        volatile boolean userStopped;

        RunningApp(int token, int pid, int pipeFd, String instanceId, String instanceName,
                   String appKey, String name, String wmClass, String execBase, long startTimeMs) {
            this.token = token;
            this.pid = pid;
            this.pipeFd = pipeFd;
            this.instanceId = instanceId != null ? instanceId : "";
            this.instanceName = instanceName != null ? instanceName : "";
            this.appKey = appKey != null ? appKey : "";
            this.name = name != null ? name : "";
            this.wmClass = wmClass != null ? wmClass : "";
            this.execBase = execBase != null ? execBase : "";
            this.startTimeMs = startTimeMs;
        }
    }

    private static final String[] BIN_DIRS = {
        "/usr/bin", "/bin", "/usr/local/bin", "/root/.nix-profile/bin",
        Distro.RUNTIME_STATE + "/bin", "/nix/var/nix/profiles/default/bin"
    };
    private static final String XWL_READY_PREFIX = "Connected to Xwayland on ";
    private static final String XWL_DISPLAY_FILE = "xwayland-display";

    private static String findGuestBin(File rootfs, String name) {
        if (rootfs == null || !rootfs.isDirectory()) return null;
        for (String dir : BIN_DIRS) {
            String cand = dir + "/" + name;
            File f = AppCatalog.resolveGuestPath(rootfs, cand);
            if (f != null && f.isFile()) return cand;
        }
        return null;
    }

    private static void cleanStaleXwlSockets(File rtDir) {
        if (rtDir == null) return;
        File[] files = rtDir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.getName().startsWith("xwls-")) f.delete();
        }
    }

    private static final class XwaylandSession {
        final Context appCtx;
        final String instanceId;
        final File rootfs;
        final File rtDir;
        final File displayFile;
        final int pid;
        final AtomicBoolean reaped = new AtomicBoolean(false);
        final AtomicBoolean closed = new AtomicBoolean(false);
        final CountDownLatch readyLatch = new CountDownLatch(1);
        volatile String display;
        volatile boolean exited;
        volatile boolean userStopped;

        private XwaylandSession(Context appCtx, String instanceId, File rootfs, File rtDir, File displayFile, int pid) {
            this.appCtx = appCtx;
            this.instanceId = instanceId;
            this.rootfs = rootfs;
            this.rtDir = rtDir;
            this.displayFile = displayFile;
            this.pid = pid;
        }

        static XwaylandSession start(Context ctx, String instanceId, File rootfs, String shell, boolean fakeRoot,
                                     String username, String lkernel, File rtDir, String[] binds) {
            String sat = findGuestBin(rootfs, "xwayland-satellite");
            String xwl = sat != null ? findGuestBin(rootfs, "Xwayland") : null;
            if (sat == null || xwl == null) return null;

            File displayFile = new File(rtDir, XWL_DISPLAY_FILE);
            displayFile.delete();
            cleanStaleXwlSockets(rtDir);
            File x11Dir = new File(rootfs, "tmp/.X11-unix");
            x11Dir.mkdirs();
            try { Os.chmod(x11Dir.getPath(), 01777); } catch (Throwable ignored) {}

            String xwlDir = xwl.substring(0, xwl.lastIndexOf('/'));
            String pathPrefix = ("/usr/bin".equals(xwlDir) || "/bin".equals(xwlDir))
                ? "" : ("export PATH=" + DesktopLogic.shQuote(xwlDir) + ":\"$PATH\"; ");
            String cmd = "unset LD_PRELOAD MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER DISPLAY; "
                + pathPrefix + "export RUST_LOG=\"${RUST_LOG:-info}\"; "
                + "exec " + DesktopLogic.shQuote(sat) + " -glamor none -nolisten tcp";
            int[] pair = PtyBridge.spawnPipe(lkernel, rootfs.getAbsolutePath(), shell, cmd, binds, fakeRoot, username);
            if (pair == null || pair.length < 2 || pair[0] < 0) {
                Log.w(TAG, "Failed to spawn xwayland-satellite for " + instanceId);
                return null;
            }

            Context app = ctx != null ? ctx.getApplicationContext() : null;
            XwaylandSession xs = new XwaylandSession(app, instanceId, rootfs, rtDir, displayFile, pair[1]);
            int pipeFd = pair[0];
            Thread reader = new Thread(() -> xs.readLoop(pipeFd), "Xwl-" + instanceId);
            reader.setDaemon(true);
            reader.start();
            return xs;
        }

        void markUserStopped() {
            userStopped = true;
            if (pid > 0) ReliabilityMonitor.markUserKilledPid(pid);
        }

        boolean isDead() { return closed.get() || exited; }

        boolean awaitReady(long timeoutMs) {
            try {
                return readyLatch.await(timeoutMs, TimeUnit.MILLISECONDS) && display != null && !isDead();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return display != null && !isDead();
            }
        }

        private void readLoop(int pipeFd) {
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
                        if (display == null) {
                            String parsed = parseDisplay(line);
                            if (parsed != null && !closed.get()) {
                                writeDisplayFile(parsed);
                                display = parsed;
                                readyLatch.countDown();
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
                long detailed = (reaped.compareAndSet(false, true) && pid > 0)
                    ? PtyBridge.waitPidDetailed(pid) : 0L;
                int rc = PtyBridge.exitCodeOf(detailed);
                if (rc == 137 && !userStopped && !closed.get() && !ReliabilityMonitor.wasRecentlyUserKilled(pid)) {
                    ReliabilityMonitor.recordSigkill(appCtx, "xwayland-satellite", instanceId,
                        detailed, false, false, tail.toString());
                }
                cleanupFiles();
                exited = true;
                readyLatch.countDown();
            }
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

        private void writeDisplayFile(String disp) {
            File tmp = new File(rtDir, XWL_DISPLAY_FILE + ".tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write((disp + "\n").getBytes(StandardCharsets.UTF_8));
            } catch (Throwable t) {
                tmp.delete();
                return;
            }
            if (!tmp.renameTo(displayFile)) tmp.delete();
        }

        String socketPath() {
            String disp = display;
            if (isDead() || disp == null || !disp.startsWith(":")) return null;
            return new File(rootfs, "tmp/.X11-unix/X" + disp.substring(1)).getAbsolutePath();
        }

        private void cleanupFiles() {
            displayFile.delete();
            String disp = display;
            if (disp != null && disp.startsWith(":")) {
                String num = disp.substring(1);
                File sock = new File(rootfs, "tmp/.X11-unix/X" + num);
                X11ImeBridge.closeSocket(sock.getAbsolutePath());
                new File(rootfs, "tmp/.X" + num + "-lock").delete();
                sock.delete();
            }
            cleanStaleXwlSockets(rtDir);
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

    private static final class InstanceSession {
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
        final Object xwlLock = new Object();
        final Object termLock = new Object();
        volatile XwaylandSession xwayland;
        volatile boolean closed;
        int ptyFd = -1;
        int ptyPid = -1;
        TermServer termServer;
        AtomicBoolean termUserStopped;
        final List<RunningApp> apps = new ArrayList<>();

        InstanceSession(Instance inst, String[] binds, File rtDir, File vinputDir,
                        boolean waylandAcquired, boolean pulseAcquired,
                        boolean gamepadAcquired, boolean gamepadRegistered,
                        PortalBridge.Session portal, XwaylandSession xwayland) {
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
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final long TELEMETRY_TICK_MS = 4000L;
    private static volatile boolean telemetryScheduled;
    private static final Runnable TELEMETRY_TICK = new Runnable() {
        @Override public void run() {
            LinuxService svc = instance;
            if (svc == null || runningCount() <= 0) {
                telemetryScheduled = false;
                return;
            }
            ReliabilityMonitor.sampleIfStaleAsync(svc);
            ReliabilityMonitor.sampleComputeHealth(svc);
            MAIN.postDelayed(this, TELEMETRY_TICK_MS);
        }
    };
    private static void syncTelemetrySampler() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            MAIN.post(LinuxService::syncTelemetrySampler);
            return;
        }
        if (instance != null && runningCount() > 0) {
            if (!telemetryScheduled) {
                telemetryScheduled = true;
                MAIN.removeCallbacks(TELEMETRY_TICK);
                MAIN.postDelayed(TELEMETRY_TICK, TELEMETRY_TICK_MS);
            }
        } else {
            telemetryScheduled = false;
            MAIN.removeCallbacks(TELEMETRY_TICK);
        }
    }
    private static final Map<String, InstanceSession> SESSIONS = new LinkedHashMap<>();
    private static final CopyOnWriteArrayList<Runnable> STATE_LISTENERS = new CopyOnWriteArrayList<>();
    private static final CopyOnWriteArrayList<LaunchListener> LAUNCH_LISTENERS = new CopyOnWriteArrayList<>();
    private static final Map<String, List<Consumer<String>>> PENDING_TERMS = new LinkedHashMap<>();
    private static final Map<String, List<Consumer<Boolean>>> PENDING_STARTS = new LinkedHashMap<>();
    private static final AtomicInteger TOKEN_GEN = new AtomicInteger(1);
    private static volatile LinuxService instance;
    private static volatile boolean wakeLockHeld;
    private static final class CommandTask implements Runnable {
        private final Runnable body;
        private final Runnable onAbort;

        CommandTask(Runnable body, Runnable onAbort) {
            this.body = body;
            this.onAbort = onAbort;
        }

        @Override
        public void run() {
            body.run();
        }

        void abort() {
            if (onAbort != null) onAbort.run();
        }
    }

    private final Object wakeLockGuard = new Object();
    private PowerManager.WakeLock cpuWakeLock;
    private WifiManager.WifiLock wifiWakeLock;
    private ExecutorService worker;
    private volatile boolean destroyed;
    private int inFlightCommands;
    private int latestStartId;

    @SuppressWarnings("deprecation")
    private static int wifiLockMode() {
        return Build.VERSION.SDK_INT >= 34
            ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
    }

    static boolean isCpuWakeLockHeld() { return wakeLockHeld; }

    static void syncWakeLockState() {
        LinuxService svc = instance;
        if (svc == null) {
            wakeLockHeld = false;
            notifyStateChanged();
            return;
        }
        svc.syncWakeLock();
        MAIN.post(() -> {
            try {
                if (instance == svc && runningCount() > 0) svc.updateForegroundNotif();
            } catch (Throwable ignored) {}
        });
        notifyStateChanged();
    }

    private void syncWakeLock() {
        boolean want = Distro.isKeepCpuAwakeEnabled(this) && runningCount() > 0;
        synchronized (wakeLockGuard) {
            if (want) {
                try {
                    if (cpuWakeLock == null) {
                        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                        if (pm != null) {
                            cpuWakeLock = pm.newWakeLock(
                                PowerManager.PARTIAL_WAKE_LOCK, "today.honkai.oronix:LinuxCompute");
                            cpuWakeLock.setReferenceCounted(false);
                        }
                    }
                    if (cpuWakeLock != null && !cpuWakeLock.isHeld()) {
                        cpuWakeLock.acquire();
                    }
                    wakeLockHeld = cpuWakeLock != null && cpuWakeLock.isHeld();
                } catch (Throwable t) {
                    Log.w(TAG, "Failed to acquire CPU wake lock: " + t.getMessage());
                    wakeLockHeld = cpuWakeLock != null && cpuWakeLock.isHeld();
                }
                try {
                    if (wifiWakeLock == null) {
                        Context appCtx = getApplicationContext();
                        WifiManager wm = appCtx != null
                            ? (WifiManager) appCtx.getSystemService(Context.WIFI_SERVICE) : null;
                        if (wm != null) {
                            wifiWakeLock = wm.createWifiLock(
                                wifiLockMode(), "today.honkai.oronix:LinuxWifi");
                            wifiWakeLock.setReferenceCounted(false);
                        }
                    }
                    if (wifiWakeLock != null && !wifiWakeLock.isHeld()) {
                        wifiWakeLock.acquire();
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Failed to acquire Wi-Fi lock: " + t.getMessage());
                }
            } else {
                releaseWakeLockLocked();
            }
        }
    }

    private void releaseWakeLockLocked() {
        try {
            if (cpuWakeLock != null && cpuWakeLock.isHeld()) {
                cpuWakeLock.release();
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to release CPU wake lock: " + t.getMessage());
        } finally {
            wakeLockHeld = false;
        }
        try {
            if (wifiWakeLock != null && wifiWakeLock.isHeld()) {
                wifiWakeLock.release();
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to release Wi-Fi lock: " + t.getMessage());
        }
    }

    static int nextLaunchToken() { return TOKEN_GEN.getAndIncrement(); }

    static void addStateListener(Runnable r) { if (r != null) STATE_LISTENERS.addIfAbsent(r); }
    static void removeStateListener(Runnable r) { if (r != null) STATE_LISTENERS.remove(r); }
    static void addLaunchListener(LaunchListener l) { if (l != null) LAUNCH_LISTENERS.addIfAbsent(l); }
    static void removeLaunchListener(LaunchListener l) { if (l != null) LAUNCH_LISTENERS.remove(l); }

    static boolean isRunning(String instanceId) {
        synchronized (SESSIONS) { return SESSIONS.containsKey(instanceId); }
    }

    static int runningCount() {
        synchronized (SESSIONS) { return SESSIONS.size(); }
    }

    static int runningAppCount(String instanceId) {
        InstanceSession s;
        synchronized (SESSIONS) { s = SESSIONS.get(instanceId); }
        if (s == null) return 0;
        synchronized (s.apps) { return s.apps.size(); }
    }

    static List<RunningAppInfo> listRunningApps(String instIdFilter) {
        List<InstanceSession> sessions;
        synchronized (SESSIONS) { sessions = new ArrayList<>(SESSIONS.values()); }
        List<RunningAppInfo> out = new ArrayList<>();
        for (InstanceSession s : sessions) {
            if (instIdFilter != null && !instIdFilter.isEmpty() && !instIdFilter.equals(s.id)) continue;
            synchronized (s.apps) {
                for (RunningApp ra : s.apps) {
                    out.add(new RunningAppInfo(ra.token, ra.pid, ra.instanceId, ra.instanceName,
                        ra.appKey, ra.name, ra.wmClass, ra.execBase, ra.startTimeMs));
                }
            }
        }
        return out;
    }

    static List<SharedTerminalInfo> listSharedTerminals(String instIdFilter) {
        List<InstanceSession> sessions;
        synchronized (SESSIONS) { sessions = new ArrayList<>(SESSIONS.values()); }
        List<SharedTerminalInfo> out = new ArrayList<>();
        for (InstanceSession s : sessions) {
            if (instIdFilter != null && !instIdFilter.isEmpty() && !instIdFilter.equals(s.id)) continue;
            synchronized (s.termLock) {
                if (s.termServer != null && s.termServer.isRunning()) {
                    out.add(new SharedTerminalInfo(s.id, s.label, s.ptyPid));
                }
            }
        }
        return out;
    }

    static int runningTerminalPid(String instanceId) {
        if (instanceId == null || instanceId.isEmpty()) return -1;
        InstanceSession s;
        synchronized (SESSIONS) { s = SESSIONS.get(instanceId); }
        if (s == null) return -1;
        synchronized (s.termLock) {
            return (s.termServer != null && s.termServer.isRunning()) ? s.ptyPid : -1;
        }
    }

    static boolean closeTerminal(String instanceId) {
        if (instanceId == null || instanceId.isEmpty()) return false;
        InstanceSession s;
        synchronized (SESSIONS) { s = SESSIONS.get(instanceId); }
        if (s == null) return false;
        TermServer ts;
        AtomicBoolean termStop;
        int pid, fd;
        synchronized (s.termLock) {
            ts = s.termServer;
            termStop = s.termUserStopped;
            pid = s.ptyPid;
            fd = s.ptyFd;
            s.termServer = null;
            s.termUserStopped = null;
            s.ptyPid = -1;
            s.ptyFd = -1;
        }
        if (termStop != null) termStop.set(true);
        if (pid > 0) ReliabilityMonitor.markUserKilledPid(pid);
        if (ts == null && pid <= 0 && fd < 0) return false;
        TerminalActivity.closeSharedTerminalUi(instanceId);
        notifyStateChanged();
        Thread t = new Thread(() -> {
            if (ts != null) ts.close();
            if (pid > 0) PtyBridge.killGroup(pid, true);
            if (fd >= 0) PtyBridge.closeFd(fd);
            AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "terminal", "Closed terminal session");
            notifyStateChanged();
        }, "CloseTerm-" + instanceId);
        t.setDaemon(true);
        t.start();
        return true;
    }

    /** Returns PIDs that must never be force-killed individually (xwayland-satellite & active terminals). */
    static int[] protectedPids() {
        List<Integer> pids = new ArrayList<>();
        List<InstanceSession> sessions;
        synchronized (SESSIONS) { sessions = new ArrayList<>(SESSIONS.values()); }
        for (InstanceSession s : sessions) {
            XwaylandSession xwl = s.xwayland;
            if (xwl != null && !xwl.isDead() && xwl.pid > 0) pids.add(xwl.pid);
            synchronized (s.termLock) {
                if (s.termServer != null && s.termServer.isRunning() && s.ptyPid > 0) pids.add(s.ptyPid);
            }
        }
        for (int dp : TerminalActivity.dedicatedTerminalPids()) {
            if (dp > 0) pids.add(dp);
        }
        int[] out = new int[pids.size()];
        for (int i = 0; i < pids.size(); i++) out[i] = pids.get(i);
        return out;
    }

    static int[] readProcPgidSid(int pid) {
        if (pid <= 0) return null;
        try (FileInputStream in = new FileInputStream("/proc/" + pid + "/stat")) {
            byte[] buf = new byte[512];
            int n = in.read(buf);
            if (n <= 0) return null;
            return DesktopLogic.parseProcStatPgidSid(new String(buf, 0, n, StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
            return null;
        }
    }

    static boolean isServiceAlive() { return instance != null; }

    static void startInstance(Context ctx, String instanceId) {
        Intent i = new Intent(ctx, LinuxService.class);
        i.setAction(ACTION_START);
        i.putExtra(EXTRA_INSTANCE_ID, instanceId);
        startFg(ctx, i);
    }

    static void stopInstance(Context ctx, String instanceId) {
        if (instance == null) return;
        Intent i = new Intent(ctx, LinuxService.class);
        i.setAction(ACTION_STOP);
        i.putExtra(EXTRA_INSTANCE_ID, instanceId);
        ctx.startService(i);
    }

    static void restartInstance(Context ctx, String instanceId) {
        Intent i = new Intent(ctx, LinuxService.class);
        i.setAction(ACTION_RESTART);
        i.putExtra(EXTRA_INSTANCE_ID, instanceId);
        startFg(ctx, i);
    }

    static void stopAll(Context ctx) {
        if (instance == null) return;
        Intent i = new Intent(ctx, LinuxService.class);
        i.setAction(ACTION_STOP_ALL);
        ctx.startService(i);
    }

    static void cancelLaunch(int token) {
        stopApp(token);
    }

    static boolean stopApp(int token) {
        if (token <= 0) return false;
        RunningApp found = null;
        List<InstanceSession> sessions;
        synchronized (SESSIONS) { sessions = new ArrayList<>(SESSIONS.values()); }
        for (InstanceSession s : sessions) {
            synchronized (s.apps) {
                for (RunningApp ra : s.apps) {
                    if (ra.token == token) { found = ra; break; }
                }
            }
            if (found != null) break;
        }
        if (found == null) return false;
        RunningApp target = found;
        target.userStopped = true;
        if (target.pid > 0) ReliabilityMonitor.markUserKilledPid(target.pid);
        Thread t = new Thread(() -> {
            boolean reapHere = target.reaped.compareAndSet(false, true);
            PtyBridge.killGroup(target.pid, reapHere);
        }, "StopApp-" + target.token);
        t.setDaemon(true);
        t.start();
        return true;
    }

    static void launchApp(Context ctx, String instanceId, String appKey, int token) {
        Intent i = new Intent(ctx, LinuxService.class);
        i.setAction(ACTION_LAUNCH_APP);
        i.putExtra(EXTRA_INSTANCE_ID, instanceId);
        i.putExtra(EXTRA_APP_KEY, appKey);
        i.putExtra(EXTRA_LAUNCH_TOKEN, token);
        startFg(ctx, i);
    }

    static void ensureTerminal(Context ctx, String instanceId, Consumer<String> onUrl) {
        Context appCtx = ctx.getApplicationContext();
        if (instance != null && isRunning(instanceId)) {
            MAIN.post(() -> {
                LinuxService cur = instance;
                if (cur != null && !cur.destroyed && isRunning(instanceId)) {
                    boolean queued = cur.enqueueWorkerTask(() -> {
                        if (isRunning(instanceId)) {
                            String url = cur.ensureTerminalInternal(instanceId);
                            MAIN.post(() -> onUrl.accept(url));
                        } else {
                            synchronized (PENDING_TERMS) {
                                PENDING_TERMS.computeIfAbsent(instanceId, k -> new ArrayList<>()).add(onUrl);
                            }
                            MAIN.post(() -> startInstance(appCtx, instanceId));
                        }
                    }, () -> MAIN.post(() -> onUrl.accept(null)));
                    if (queued) return;
                }
                synchronized (PENDING_TERMS) {
                    PENDING_TERMS.computeIfAbsent(instanceId, k -> new ArrayList<>()).add(onUrl);
                }
                startInstance(appCtx, instanceId);
            });
            return;
        }
        synchronized (PENDING_TERMS) {
            PENDING_TERMS.computeIfAbsent(instanceId, k -> new ArrayList<>()).add(onUrl);
        }
        startInstance(ctx, instanceId);
    }

    static void ensureInstanceRunning(Context ctx, String instanceId, Consumer<Boolean> onReady) {
        if (instance != null && isRunning(instanceId)) {
            MAIN.post(() -> onReady.accept(true));
            return;
        }
        synchronized (PENDING_STARTS) {
            PENDING_STARTS.computeIfAbsent(instanceId, k -> new ArrayList<>()).add(onReady);
        }
        startInstance(ctx, instanceId);
    }

    private static void startFg(Context ctx, Intent i) {
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
        else ctx.startService(i);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "OronixSvcWorker");
            t.setDaemon(true);
            return t;
        });
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    /** Must be called on the main thread. Returns false without invoking onAbort if the service is shutting down. */
    private boolean enqueueWorkerTask(Runnable task, Runnable onAbort) {
        ExecutorService exec = worker;
        if (destroyed || exec == null || exec.isShutdown()) return false;
        inFlightCommands++;
        CommandTask wrapped = new CommandTask(() -> {
            try {
                if (!destroyed && instance == this) {
                    task.run();
                } else if (onAbort != null) {
                    onAbort.run();
                }
            } catch (Throwable t) {
                Log.e(TAG, "Service worker command failed", t);
                if (onAbort != null) onAbort.run();
            } finally {
                MAIN.post(this::onCommandFinished);
            }
        }, onAbort);
        try {
            exec.execute(wrapped);
            return true;
        } catch (RejectedExecutionException e) {
            inFlightCommands--;
            return false;
        }
    }

    private void onCommandFinished() {
        if (inFlightCommands > 0) inFlightCommands--;
        maybeStopOrRefreshNotif();
    }

    private void maybeStopOrRefreshNotif() {
        if (destroyed || instance != this) return;
        if (runningCount() == 0) {
            if (inFlightCommands == 0 && latestStartId != 0) {
                stopSelfResult(latestStartId);
            }
        } else {
            updateForegroundNotif();
        }
    }

    private void handleStartAction(String instId) {
        if (destroyed || instance != this) {
            flushPendingStarts(instId, false);
            flushPendingTerms(instId, null);
            return;
        }
        Instance inst = InstanceStore.find(this, instId);
        if (inst == null) {
            flushPendingStarts(instId, false);
            flushPendingTerms(instId, null);
            return;
        }
        if (startInstanceInternal(inst) != null) {
            flushPendingStarts(instId, true);
            flushPendingTerms(instId, ensureTerminalIfRequested(instId));
        } else {
            flushPendingStarts(instId, false);
            flushPendingTerms(instId, null);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        instance = this;
        latestStartId = startId;
        String action = intent != null ? intent.getAction() : ACTION_STOP_ALL;
        String instId = intent != null ? intent.getStringExtra(EXTRA_INSTANCE_ID) : null;

        if (ACTION_START.equals(action) || ACTION_RESTART.equals(action) || ACTION_LAUNCH_APP.equals(action)) {
            updateForegroundNotif();
        }

        if (ACTION_STOP_ALL.equals(action)) {
            if (!enqueueWorkerTask(this::stopAllInternal, null)) maybeStopOrRefreshNotif();
            return START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(action)) {
            if (instId == null || instId.isEmpty()) {
                maybeStopOrRefreshNotif();
                return START_NOT_STICKY;
            }
            if (!enqueueWorkerTask(() -> stopInstanceInternal(instId), null)) maybeStopOrRefreshNotif();
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(action)) {
            if (instId == null || instId.isEmpty()) {
                flushPendingStarts(instId, false);
                flushPendingTerms(instId, null);
                maybeStopOrRefreshNotif();
                return START_NOT_STICKY;
            }
            Runnable abort = () -> {
                flushPendingStarts(instId, false);
                flushPendingTerms(instId, null);
            };
            if (!enqueueWorkerTask(() -> handleStartAction(instId), abort)) {
                abort.run();
                maybeStopOrRefreshNotif();
            }
            return START_NOT_STICKY;
        }
        if (ACTION_RESTART.equals(action)) {
            if (instId == null || instId.isEmpty()) {
                maybeStopOrRefreshNotif();
                return START_NOT_STICKY;
            }
            if (!enqueueWorkerTask(() -> {
                stopInstanceInternal(instId);
                if (destroyed || instance != this) return;
                Instance inst = InstanceStore.find(this, instId);
                if (inst != null) startInstanceInternal(inst);
            }, null)) {
                maybeStopOrRefreshNotif();
            }
            return START_NOT_STICKY;
        }
        if (ACTION_LAUNCH_APP.equals(action)) {
            String appKey = intent != null ? intent.getStringExtra(EXTRA_APP_KEY) : null;
            int token = intent != null ? intent.getIntExtra(EXTRA_LAUNCH_TOKEN, 0) : 0;
            if (instId == null || instId.isEmpty() || appKey == null || appKey.isEmpty()) {
                notifyLaunchError(token, I18n.t(S.svc_err_inst_not_found, instId != null ? instId : ""));
                maybeStopOrRefreshNotif();
                return START_NOT_STICKY;
            }
            Runnable abort = () -> notifyLaunchError(token, I18n.t(S.svc_err_inst_start_failed));
            if (!enqueueWorkerTask(() -> handleLaunchApp(instId, appKey, token), abort)) {
                abort.run();
                maybeStopOrRefreshNotif();
            }
            return START_NOT_STICKY;
        }
        maybeStopOrRefreshNotif();
        return START_NOT_STICKY;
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
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] dig = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(chars);
            for (int i = 0; i < dig.length && sb.length() < chars; i++) {
                int b = dig[i] & 0xFF;
                sb.append(Character.forDigit(b >>> 4, 16));
                if (sb.length() < chars) sb.append(Character.forDigit(b & 0x0F, 16));
            }
            return sb.toString();
        } catch (Throwable ignored) {
            String h = Integer.toHexString(input.hashCode());
            return h.length() > chars ? h.substring(0, chars) : h;
        }
    }

    private String[] buildSessionBinds(Instance inst, String[] userBinds, File wlDir, File rtDir,
                                       File vinputDir, boolean wlOk, boolean paOk, boolean gpOk) {
        List<String> sysBinds = new ArrayList<>();
        String nixBind = Distro.sharedNixBindSpec(this, inst.rootfsDir());
        if (nixBind != null) sysBinds.add(nixBind);
        if (rtDir != null) {
            new File(inst.rootfsDir(), "run/user/0").mkdirs();
            sysBinds.add(rtDir.getPath() + ":/run/user/0");
            if (wlOk) sysBinds.add(new File(wlDir, "wayland-0").getPath() + ":/run/user/0/wayland-0");
            if (paOk) {
                sysBinds.add(new File(wlDir, PulseServer.COOKIE_NAME).getPath() + ":/run/user/0/" + PulseServer.COOKIE_NAME);
            }
        }
        if (wlOk) {
            File shim = new File(getApplicationInfo().nativeLibraryDir, "libzinkkopper.so");
            if (shim.isFile()) {
                sysBinds.add(shim.getAbsolutePath() + ":" + DesktopLogic.ZINK_SHIM_GUEST);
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
        return DesktopLogic.mergeBinds(sysBinds, userBinds);
    }

    private InstanceSession startInstanceInternal(Instance inst) {
        synchronized (SESSIONS) {
            if (destroyed || instance != this) return null;
            InstanceSession existing = SESSIONS.get(inst.id);
            if (existing != null) return existing;
        }
        boolean wlOk = false, paOk = false, gpAcquired = false, gpRegistered = false;
        PortalBridge.Session portal = null;
        XwaylandSession xwl = null;
        File rtDir = null;
        File vinputDir = null;
        try {
            File rootDir = inst.rootfsDir();
            if (!rootDir.isDirectory()) throw new IllegalStateException(I18n.t(S.svc_err_root_missing));
            Distro.syncRuntimeConfig(this, inst);
            File wlDir = new File(getCacheDir(), "wl");
            wlDir.mkdirs();
            try { Os.chmod(wlDir.getPath(), 0700); } catch (Throwable ignored) {}
            wlOk = WaylandServer.acquire(this, new File(wlDir, "wayland-0").getAbsolutePath());
            paOk = wlOk && PulseServer.acquire(this, wlDir) > 0;
            File inRoot = new File(getCacheDir(), "in");
            inRoot.mkdirs();
            try { Os.chmod(inRoot.getPath(), 0700); } catch (Throwable ignored) {}
            vinputDir = new File(inRoot, shortVinputId(inst.id));
            Distro.deleteRecursive(vinputDir);
            vinputDir.mkdirs();
            try { Os.chmod(vinputDir.getPath(), 0700); } catch (Throwable ignored) {}
            new File(rootDir, "run/udev/data").mkdirs();
            gpAcquired = GamepadServer.acquire(this);
            gpRegistered = gpAcquired && GamepadServer.registerInstance(this, inst.id, vinputDir);
            String[] userBinds = inst.effectiveBinds(this);
            if (!hasRuntimeBind(userBinds)) {
                String safeId = InstanceStore.sanitizeId(inst.id);
                if (safeId.isEmpty()) safeId = Integer.toHexString(inst.id.hashCode());
                rtDir = new File(new File(getCacheDir(), "rt"), safeId);
                rtDir.mkdirs();
                try { Os.chmod(rtDir.getPath(), 0700); } catch (Throwable ignored) {}
                new File(rtDir, XWL_DISPLAY_FILE).delete();
                cleanStaleXwlSockets(rtDir);
                Distro.deleteRecursive(new File(rtDir, ".sysv"));
                Distro.deleteRecursive(new File(rtDir, "dnd"));
            }
            String[] binds = buildSessionBinds(inst, userBinds, wlDir, rtDir, vinputDir, wlOk, paOk, gpRegistered);
            String lkernel = getApplicationInfo().nativeLibraryDir + "/liblkernel.so";
            boolean hasRt = rtDir != null && hasRuntimeBind(binds);
            portal = hasRt ? PortalBridge.start(this, inst, lkernel, rtDir, binds) : null;
            xwl = (wlOk && hasRt)
                ? XwaylandSession.start(this, inst.id, rootDir, inst.shell, inst.fakeRoot,
                    inst.effectiveUsername(), lkernel, rtDir, binds) : null;
            boolean portalOk = portal != null && portal.awaitReady(1000);
            boolean xwlOk = xwl != null && xwl.awaitReady(1500);
            InstanceSession sess = new InstanceSession(inst, binds, rtDir, vinputDir,
                wlOk, paOk, gpAcquired, gpRegistered, portal, xwl);
            synchronized (SESSIONS) {
                if (destroyed || instance != this) {
                    throw new InterruptedException("Service destroyed during instance start");
                }
                SESSIONS.put(inst.id, sess);
            }
            syncTelemetrySampler();
            syncWakeLock();
            Log.i(TAG, "Started instance " + inst.id + " wl=" + wlOk + " pa=" + paOk
                + " gp=" + gpRegistered + " portal=" + portalOk + " xwl=" + xwlOk
                + (xwlOk ? "(" + xwl.display + ")" : ""));
            AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, "instance",
                "Instance started · " + inst.name + " (" + (wlOk ? "Wayland ready" : "no Wayland")
                + (paOk ? " · Audio ready" : "") + (gpRegistered ? " · Gamepad ready" : "")
                + (portalOk ? " · Portal ready" : "")
                + (xwlOk ? " · Xwayland " + xwl.display : "") + ")");
            notifyStateChanged();
            return sess;
        } catch (Throwable t) {
            if (xwl != null) xwl.close();
            if (portal != null) portal.close();
            if (xwl != null || portal != null) {
                PtyBridge.killInstanceProcesses(
                    inst.rootfsPath, rtDir != null ? rtDir.getAbsolutePath() : null);
            }
            if (gpRegistered) GamepadServer.unregisterInstance(inst.id);
            if (vinputDir != null) Distro.deleteRecursive(vinputDir);
            if (gpAcquired) GamepadServer.release();
            if (paOk) PulseServer.release();
            if (wlOk) WaylandServer.release();
            if (destroyed && t instanceof InterruptedException) {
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

    private void stopInstanceInternal(String instId) {
        if (instId == null) return;
        InstanceSession sess;
        synchronized (SESSIONS) {
            sess = SESSIONS.remove(instId);
        }
        if (sess == null) return;
        closeSessionResources(sess);
        syncTelemetrySampler();
        syncWakeLock();
        AppLogStore.append(instId, AppLogStore.CAT_EVENT, "instance", "Instance stopped · " + sess.label);
        notifyStateChanged();
    }

    private void stopAllInternal() {
        List<InstanceSession> copy;
        synchronized (SESSIONS) {
            copy = new ArrayList<>(SESSIONS.values());
            SESSIONS.clear();
        }
        for (InstanceSession s : copy) {
            closeSessionResources(s);
            AppLogStore.append(s.id, AppLogStore.CAT_EVENT, "instance", "Instance stopped · " + s.label);
        }
        syncTelemetrySampler();
        syncWakeLock();
        notifyStateChanged();
    }

    private void closeSessionResources(InstanceSession sess) {
        TerminalActivity.closeSharedTerminalUi(sess.id);
        TermServer ts;
        AtomicBoolean termStop;
        int ptyPid, ptyFd;
        synchronized (sess.termLock) {
            ts = sess.termServer;
            termStop = sess.termUserStopped;
            sess.termServer = null;
            sess.termUserStopped = null;
            ptyPid = sess.ptyPid;
            sess.ptyPid = -1;
            ptyFd = sess.ptyFd;
            sess.ptyFd = -1;
        }
        if (termStop != null) termStop.set(true);
        if (ptyPid > 0) ReliabilityMonitor.markUserKilledPid(ptyPid);
        if (ts != null) ts.close();
        if (ptyPid > 0) PtyBridge.killGroup(ptyPid, true);
        if (ptyFd >= 0) PtyBridge.closeFd(ptyFd);

        List<RunningApp> appsCopy;
        synchronized (sess.apps) {
            appsCopy = new ArrayList<>(sess.apps);
            sess.apps.clear();
        }
        for (RunningApp ra : appsCopy) {
            ra.userStopped = true;
            if (ra.pid > 0) ReliabilityMonitor.markUserKilledPid(ra.pid);
            boolean reapHere = ra.reaped.compareAndSet(false, true);
            PtyBridge.killGroup(ra.pid, reapHere);
        }
        XwaylandSession xwl;
        synchronized (sess.xwlLock) {
            sess.closed = true;
            xwl = sess.xwayland;
            sess.xwayland = null;
        }
        if (xwl != null) xwl.close();
        if (sess.portal != null) sess.portal.close();
        int orphans = PtyBridge.killInstanceProcesses(
            sess.rootfs, sess.rtDir != null ? sess.rtDir.getAbsolutePath() : null);
        if (orphans > 0) {
            Log.i(TAG, "Killed " + orphans + " orphan process(es) for " + sess.id);
            AppLogStore.append(sess.id, AppLogStore.CAT_EVENT, "instance",
                "Cleaned up " + orphans + " orphan process(es)");
        }
        if (sess.rtDir != null) {
            new File(sess.rtDir, XWL_DISPLAY_FILE).delete();
            cleanStaleXwlSockets(sess.rtDir);
            Distro.deleteRecursive(new File(sess.rtDir, ".sysv"));
            Distro.deleteRecursive(new File(sess.rtDir, "dnd"));
        }
        if (sess.gamepadRegistered) GamepadServer.unregisterInstance(sess.id);
        if (sess.vinputDir != null) Distro.deleteRecursive(sess.vinputDir);
        if (sess.gamepadAcquired) GamepadServer.release();
        if (sess.pulseAcquired) PulseServer.release();
        if (sess.waylandAcquired) WaylandServer.release();
    }

    static void onWaylandRestarted() {
        LinuxService svc = instance;
        if (svc == null) return;
        List<InstanceSession> sessions;
        synchronized (SESSIONS) {
            sessions = new ArrayList<>(SESSIONS.values());
        }
        List<InstanceSession> toRespawn = new ArrayList<>();
        for (InstanceSession sess : sessions) {
            if (sess.closed || !sess.waylandAcquired) continue;
            XwaylandSession cur = sess.xwayland;
            if (cur != null) {
                cur.userStopped = true;
                if (cur.pid > 0) ReliabilityMonitor.markUserKilledPid(cur.pid);
            }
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
                    synchronized (sess.xwlLock) {
                        if (sess.closed) continue;
                        XwaylandSession old = sess.xwayland;
                        if (old != null) {
                            old.userStopped = true;
                            if (old.pid > 0) ReliabilityMonitor.markUserKilledPid(old.pid);
                            old.close();
                            sess.xwayland = null;
                        }
                    }
                    if (!sess.closed) svc.ensureXwayland(sess, 1500);
                } catch (Throwable e) {
                    Log.w(TAG, "Failed to respawn Xwayland after Wayland restart for " + sess.id, e);
                }
            }
            notifyStateChanged();
        }, "RespawnXwayland");
        t.setDaemon(true);
        t.start();
        notifyStateChanged();
    }

    private void ensureXwayland(InstanceSession sess, long timeoutMs) {
        if (!sess.waylandAcquired || sess.rtDir == null || !hasRuntimeBind(sess.binds)) return;
        XwaylandSession cur = sess.xwayland;
        if (cur != null && !cur.isDead()) {
            cur.awaitReady(timeoutMs);
            return;
        }
        XwaylandSession started;
        String lkernel = getApplicationInfo().nativeLibraryDir + "/liblkernel.so";
        synchronized (sess.xwlLock) {
            if (sess.closed) return;
            if (sess.xwayland != null && !sess.xwayland.isDead()) {
                started = sess.xwayland;
            } else {
                started = XwaylandSession.start(this, sess.id, new File(sess.rootfs), sess.shell,
                    sess.fakeRoot, sess.username, lkernel, sess.rtDir, sess.binds);
                sess.xwayland = started;
            }
        }
        if (started != null) started.awaitReady(timeoutMs);
    }

    private String ensureTerminalIfRequested(String instId) {
        synchronized (PENDING_TERMS) {
            if (!PENDING_TERMS.containsKey(instId)) return null;
        }
        return ensureTerminalInternal(instId);
    }

    private void flushPendingTerms(String instId, String url) {
        List<Consumer<String>> cbs;
        synchronized (PENDING_TERMS) {
            cbs = PENDING_TERMS.remove(instId);
        }
        if (cbs == null) return;
        for (Consumer<String> cb : cbs) MAIN.post(() -> cb.accept(url));
    }

    private void flushPendingStarts(String instId, boolean ok) {
        List<Consumer<Boolean>> cbs;
        synchronized (PENDING_STARTS) {
            cbs = PENDING_STARTS.remove(instId);
        }
        if (cbs == null) return;
        for (Consumer<Boolean> cb : cbs) MAIN.post(() -> cb.accept(ok));
    }

    private String ensureTerminalInternal(String instId) {
        InstanceSession sess;
        synchronized (SESSIONS) { sess = SESSIONS.get(instId); }
        if (sess == null) return null;
        synchronized (sess.termLock) {
            if (sess.termServer != null && sess.termServer.isRunning() && sess.ptyFd >= 0) {
                return sess.termServer.pageUrl();
            }
            try {
                TermServer prevTs = sess.termServer;
                AtomicBoolean prevStop = sess.termUserStopped;
                sess.termServer = null;
                sess.termUserStopped = null;
                if (prevStop != null) prevStop.set(true);
                if (sess.ptyPid > 0) ReliabilityMonitor.markUserKilledPid(sess.ptyPid);
                if (prevTs != null) prevTs.close();
                if (sess.ptyPid > 0) { PtyBridge.killGroup(sess.ptyPid, true); sess.ptyPid = -1; }
                if (sess.ptyFd >= 0) { PtyBridge.closeFd(sess.ptyFd); sess.ptyFd = -1; }

                Distro.syncGuestTimezone(this, new File(sess.rootfs));
                String lkernel = getApplicationInfo().nativeLibraryDir + "/liblkernel.so";
                int[] res = PtyBridge.spawn(lkernel, sess.rootfs, sess.shell, null, sess.binds, sess.fakeRoot, sess.username, 80, 24);
                if (res == null || res.length < 2 || res[0] < 0) return null;
                sess.ptyFd = res[0];
                sess.ptyPid = res[1];
                final AtomicBoolean termStop = new AtomicBoolean(false);
                final Context appCtx = getApplicationContext();
                TermServer ts = new TermServer(getAssets(), sess.ptyFd);
                ts.setOnExit(() -> {
                    int pid = -1;
                    int fd = -1;
                    boolean changed = false;
                    synchronized (sess.termLock) {
                        if (sess.termServer == ts) {
                            sess.termServer = null;
                            sess.termUserStopped = null;
                            pid = sess.ptyPid; sess.ptyPid = -1;
                            fd = sess.ptyFd; sess.ptyFd = -1;
                            changed = true;
                        }
                    }
                    if (!changed) return;
                    ts.close();
                    long detailed = pid > 0 ? PtyBridge.waitPidDetailed(pid) : 0L;
                    if (fd >= 0) PtyBridge.closeFd(fd);
                    int rc = PtyBridge.exitCodeOf(detailed);
                    boolean userStop = termStop.get() || sess.closed || ReliabilityMonitor.wasRecentlyUserKilled(pid);
                    if (rc == 137 && !userStop) {
                        ReliabilityMonitor.Incident inc = ReliabilityMonitor.recordSigkill(
                            appCtx, I18n.t(S.rel_src_terminal), instId, detailed, true, false, ts.recentTextTail(2048));
                        if (inc != null && inc.diagnosis.verdict != ReliabilityLogic.Verdict.USER_STOPPED) {
                            TerminalActivity.notifySharedTerminalSigkill(instId, inc);
                        }
                    }
                    notifyStateChanged();
                });
                sess.termServer = ts;
                sess.termUserStopped = termStop;
                AppLogStore.append(instId, AppLogStore.CAT_EVENT, "terminal", "Opened terminal session (pid=" + sess.ptyPid + ")");
                notifyStateChanged();
                return ts.pageUrl();
            } catch (Throwable t) {
                Log.e(TAG, "ensureTerminal failed", t);
                AppLogStore.append(instId, AppLogStore.CAT_EVENT, "terminal", "Terminal start failed: " + t.getMessage());
                return null;
            }
        }
    }

    private static final int MAX_CMDLINE_BYTES = 16384;

    /** Returns a dedicated session's binds for launching a one-off Terminal=true app. */
    static String[] sessionBinds(String instanceId) {
        synchronized (SESSIONS) {
            InstanceSession s = SESSIONS.get(instanceId);
            return s != null ? s.binds.clone() : null;
        }
    }

    static File sessionRtDir(String instanceId) {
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
                XwaylandSession xwl = s.xwayland;
                if (xwl != null && !xwl.isDead() && xwl.pid == pid) return s.id;
            }
        }
        return "";
    }

    static String instanceIdForPid(int pid) {
        if (pid <= 0) return "";
        String xwlInst = xwaylandInstanceForPid(pid);
        if (!xwlInst.isEmpty()) return xwlInst;
        List<String[]> cands = new ArrayList<>();
        synchronized (SESSIONS) {
            for (InstanceSession s : SESSIONS.values()) {
                List<String> prefixes = new ArrayList<>(4);
                addPathPrefix(prefixes, s.rtDir != null ? s.rtDir.getAbsolutePath() : null);
                addPathPrefix(prefixes, s.rootfs);
                if (!prefixes.isEmpty()) {
                    String[] entry = new String[1 + prefixes.size()];
                    entry[0] = s.id;
                    for (int i = 0; i < prefixes.size(); i++) entry[1 + i] = prefixes.get(i);
                    cands.add(entry);
                }
            }
        }
        if (cands.isEmpty()) return "";

        /* lkernel unmaps initial argv during userspace execve, so check cmdline, cwd, maps, and fds. */
        byte[] raw = readProcCmdline(pid);
        if (raw != null) {
            int start = 0;
            for (int i = 0; i <= raw.length; i++) {
                if (i == raw.length || raw[i] == 0) {
                    if (i > start) {
                        String tok = new String(raw, start, i - start, StandardCharsets.UTF_8);
                        String hit = matchCandidatePath(cands, tok, true);
                        if (!hit.isEmpty()) return hit;
                    }
                    start = i + 1;
                }
            }
        }
        try {
            String cwd = Os.readlink("/proc/" + pid + "/cwd");
            String hit = matchCandidatePath(cands, cwd, false);
            if (!hit.isEmpty()) return hit;
        } catch (Throwable ignored) {}
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new FileInputStream("/proc/" + pid + "/maps"), StandardCharsets.UTF_8), 8192)) {
            String line;
            while ((line = br.readLine()) != null) {
                int sl = line.indexOf('/');
                if (sl < 0) continue;
                String hit = matchCandidatePath(cands, line.substring(sl), false);
                if (!hit.isEmpty()) return hit;
            }
        } catch (Throwable ignored) {}
        File fdDir = new File("/proc/" + pid + "/fd");
        File[] fds = fdDir.listFiles();
        if (fds != null) {
            for (File f : fds) {
                try {
                    String target = Os.readlink(f.getPath());
                    String hit = matchCandidatePath(cands, target, false);
                    if (!hit.isEmpty()) return hit;
                } catch (Throwable ignored) {}
            }
        }
        return "";
    }

    private static byte[] readProcCmdline(int pid) {
        try (FileInputStream in = new FileInputStream("/proc/" + pid + "/cmdline")) {
            byte[] buf = new byte[MAX_CMDLINE_BYTES];
            int total = 0;
            while (total < buf.length) {
                int r = in.read(buf, total, buf.length - total);
                if (r <= 0) break;
                total += r;
            }
            return total > 0 ? Arrays.copyOf(buf, total) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void addPathPrefix(List<String> out, String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) return;
        String p1 = trimTrailingSlash(rawPath);
        if (p1.length() > 1 && !out.contains(p1)) out.add(p1);
        try {
            String canon = trimTrailingSlash(new File(rawPath).getCanonicalPath());
            if (canon.length() > 1 && !out.contains(canon)) out.add(canon);
        } catch (Throwable ignored) {}
    }

    private static String matchCandidatePath(List<String[]> cands, String path, boolean allowColon) {
        if (path == null || path.isEmpty()) return "";
        for (String[] cand : cands) {
            for (int i = 1; i < cand.length; i++) {
                if (matchesPathBoundary(path, cand[i], allowColon)) return cand[0];
            }
        }
        return "";
    }

    private static boolean matchesPathBoundary(String tok, String prefix, boolean allowColon) {
        if (prefix == null || prefix.length() <= 1 || !tok.startsWith(prefix)) return false;
        if (tok.length() == prefix.length()) return true;
        char next = tok.charAt(prefix.length());
        return next == '/' || (allowColon && next == ':');
    }

    private static String trimTrailingSlash(String p) {
        int end = p.length();
        while (end > 1 && p.charAt(end - 1) == '/') end--;
        return end == p.length() ? p : p.substring(0, end);
    }

    static List<String> xwaylandSocketPathsForInstance(String instanceId) {
        return xwaylandSocketPaths(instanceId, false);
    }

    static List<String> xwaylandSocketPaths(String preferredInstanceId, boolean allowCrossInstanceFallback) {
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

    static String soleRunningInstanceId() {
        synchronized (SESSIONS) {
            return SESSIONS.size() == 1 ? SESSIONS.keySet().iterator().next() : "";
        }
    }

    private void handleLaunchApp(String instId, String appKey, int token) {
        Instance inst = InstanceStore.find(this, instId);
        if (inst == null) {
            notifyLaunchError(token, I18n.t(S.svc_err_inst_not_found, instId));
            return;
        }
        AppCatalog.LinuxApp app = AppCatalog.findApp(inst, appKey);
        if (app == null) {
            notifyLaunchError(token, I18n.t(S.svc_err_app_not_found, appKey));
            return;
        }
        InstanceSession sess = startInstanceInternal(inst);
        if (sess == null) {
            notifyLaunchError(token, I18n.t(S.svc_err_inst_start_failed));
            return;
        }
        ensureXwayland(sess, 1500);
        Distro.syncGuestTimezone(this, new File(sess.rootfs));

        String script = AppCatalog.buildLaunchScript(this, inst, app);
        Bitmap icon = AppCatalog.getCachedIcon(this, inst, app);
        if (icon == null) icon = AppCatalog.makeMonogram(app.name, 128);
        WaylandServer.registerPendingLaunch(inst.id, app.key, app.wmClass, app.execBase, app.name, icon);

        String lkernel = getApplicationInfo().nativeLibraryDir + "/liblkernel.so";
        String tag = !app.execBase.isEmpty() ? app.execBase : app.name;
        AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, tag, "Launching app: " + app.name + " (" + app.execClean + ")");
        AppLogStore.append(inst.id, AppLogStore.CAT_APP, tag, "$ " + DesktopLogic.extractExecLine(script, app.execClean));

        int[] pair = PtyBridge.spawnPipe(lkernel, sess.rootfs, sess.shell, script, sess.binds, sess.fakeRoot, sess.username);
        if (pair == null || pair.length < 2 || pair[0] < 0) {
            notifyLaunchError(token, I18n.t(S.svc_err_spawn_guest));
            return;
        }

        RunningApp ra = new RunningApp(token, pair[1], pair[0], inst.id, inst.name,
            app.key, app.name, app.wmClass, app.execBase, System.currentTimeMillis());
        synchronized (sess.apps) { sess.apps.add(ra); }
        notifyStateChanged();
        ReliabilityMonitor.maybeWarnHeavyWorkload(this);

        final Context appCtx = getApplicationContext();
        Thread reader = new Thread(() -> {
            byte[] buf = new byte[4096];
            StringBuilder lineBuf = new StringBuilder();
            int n;
            while ((n = PtyBridge.readFd(ra.pipeFd, buf)) > 0) {
                ReliabilityMonitor.sampleIfStale(appCtx);
                String chunk = new String(buf, 0, n, StandardCharsets.UTF_8);
                synchronized (ra.tail) {
                    ra.tail.append(chunk);
                    if (ra.tail.length() > 3000) ra.tail.delete(0, ra.tail.length() - 1800);
                }
                lineBuf.append(chunk);
                int nl;
                while ((nl = lineBuf.indexOf("\n")) >= 0) {
                    AppLogStore.append(inst.id, AppLogStore.CAT_APP, tag, lineBuf.substring(0, nl));
                    lineBuf.delete(0, nl + 1);
                }
            }
            if (lineBuf.length() > 0) {
                AppLogStore.append(inst.id, AppLogStore.CAT_APP, tag, lineBuf.toString());
            }
            PtyBridge.closeFd(ra.pipeFd);
            long detailed = ra.reaped.compareAndSet(false, true) ? PtyBridge.waitPidDetailed(ra.pid) : 0L;
            int rc = PtyBridge.exitCodeOf(detailed);
            synchronized (sess.apps) { sess.apps.remove(ra); }
            AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, tag,
                "App exited: " + app.name + " (code=" + rc + ")");
            String tailSnap;
            synchronized (ra.tail) { tailSnap = ra.tail.toString().trim(); }
            boolean userStop = ra.userStopped || sess.closed || ReliabilityMonitor.wasRecentlyUserKilled(ra.pid);
            if (rc == 137 && !userStop) {
                ReliabilityMonitor.recordSigkill(appCtx, app.name, inst.id, detailed, false, false, tailSnap);
            }
            for (LaunchListener l : LAUNCH_LISTENERS) {
                MAIN.post(() -> { try { l.onAppExited(token, rc, tailSnap); } catch (Throwable ignored) {} });
            }
            notifyStateChanged();
        }, "AppLog-" + tag);
        reader.setDaemon(true);
        reader.start();
    }

    private static void notifyLaunchError(int token, String err) {
        AppLogStore.append("", AppLogStore.CAT_EVENT, "launch", "Launch failed: " + err);
        for (LaunchListener l : LAUNCH_LISTENERS) {
            MAIN.post(() -> { try { l.onLaunchError(token, err); } catch (Throwable ignored) {} });
        }
    }

    static void notifyStateChanged() {
        for (Runnable r : STATE_LISTENERS) {
            MAIN.post(() -> { try { r.run(); } catch (Throwable ignored) {} });
        }
    }

    static void refreshLocale(Context ctx) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(new NotificationChannel(
                    CHANNEL_ID, I18n.t(S.svc_notif_channel), NotificationManager.IMPORTANCE_LOW));
            }
        } catch (Throwable ignored) {}
        LinuxService svc = instance;
        if (svc != null) {
            MAIN.post(() -> {
                try {
                    if (instance == svc) svc.updateForegroundNotif();
                } catch (Throwable ignored) {}
            });
        }
    }

    private void updateForegroundNotif() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null && Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(
                CHANNEL_ID, I18n.t(S.svc_notif_channel), NotificationManager.IMPORTANCE_LOW));
        }
        String text;
        boolean hasSessions;
        synchronized (SESSIONS) {
            hasSessions = !SESSIONS.isEmpty();
            if (!hasSessions) {
                text = I18n.t(S.svc_notif_preparing);
            } else if (SESSIONS.size() == 1) {
                text = I18n.t(S.svc_notif_one_running, SESSIONS.values().iterator().next().label);
            } else {
                StringBuilder names = new StringBuilder();
                int idx = 0;
                for (InstanceSession s : SESSIONS.values()) {
                    if (idx++ > 0) names.append(", ");
                    names.append(s.label);
                }
                text = I18n.t(S.svc_notif_multi_running, SESSIONS.size(), names.toString());
            }
        }
        if (wakeLockHeld && hasSessions) {
            text = text + " · " + I18n.t(S.svc_notif_cpu_awake);
        }
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(
            this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Intent stopIntent = new Intent(this, LinuxService.class);
        stopIntent.setAction(ACTION_STOP_ALL);
        PendingIntent stopPi = PendingIntent.getService(
            this, 1, stopIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Notification notif = new Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(I18n.t(S.svc_notif_title))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_terminal)
            .setContentIntent(openPi)
            .addAction(new Notification.Action.Builder(null, I18n.t(S.svc_notif_stop_all), stopPi).build())
            .setOngoing(true)
            .build();

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIF_ID, notif);
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        PortalBridge.notifyThemeChanged(this, newConfig);
    }

    @Override
    public void onDestroy() {
        List<InstanceSession> leftover = null;
        synchronized (SESSIONS) {
            destroyed = true;
            if (instance == this) {
                instance = null;
                if (!SESSIONS.isEmpty()) {
                    leftover = new ArrayList<>(SESSIONS.values());
                    SESSIONS.clear();
                }
            }
        }
        ExecutorService exec = worker;
        worker = null;
        if (exec != null) {
            List<Runnable> dropped = exec.shutdownNow();
            for (Runnable r : dropped) {
                if (r instanceof CommandTask) {
                    try { ((CommandTask) r).abort(); } catch (Throwable ignored) {}
                }
            }
        }
        if (leftover != null) {
            final List<InstanceSession> toClose = leftover;
            Thread cleanup = new Thread(() -> {
                for (InstanceSession s : toClose) {
                    closeSessionResources(s);
                    AppLogStore.append(s.id, AppLogStore.CAT_EVENT, "instance", "Instance stopped · " + s.label);
                }
                notifyStateChanged();
            }, "OronixSvcDestroy");
            cleanup.setDaemon(false);
            cleanup.start();
        }
        synchronized (wakeLockGuard) {
            releaseWakeLockLocked();
            cpuWakeLock = null;
            wifiWakeLock = null;
        }
        syncTelemetrySampler();
        notifyStateChanged();
        super.onDestroy();
    }
}
