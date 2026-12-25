package today.honkai.oronix.desktop;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.PtyBridge;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.platform.ReliabilityMonitor;
import today.honkai.oronix.platform.SessionManager;

/**
 * Per-instance external desktop WM process supervisor: spawns the configured Linux WM binary
 * inside {@code instanceId} via {@link PtyBridge#spawnPipe}, pipes logs to {@link AppLogStore},
 * applies bounded crash-restart backoff (max 3 rapid crashes), and supports {@code manual}
 * socket attach mode without spawning a child process.
 */
final class DesktopWmSupervisor {
    private static final String TAG = "OronixDesktopWM";

    enum State {
        IDLE,
        STARTING,
        RUNNING,
        WAITING_MANUAL,
        RESTARTING,
        CRASHED,
        FAILED,
        STOPPED
    }

    interface Listener {
        void onStatusChanged(State state, String detail);
    }

    private static final class ProcessState {
        final int pid;
        final long startElapsedMs;
        final AtomicBoolean reaped = new AtomicBoolean(false);
        volatile boolean userStopped;

        ProcessState(int pid, long startElapsedMs) {
            this.pid = pid;
            this.startElapsedMs = startElapsedMs;
        }
    }

    private final Context appCtx;
    private final String instanceId;
    private final String desktopWm;
    private final Listener listener;
    private final Object lock = new Object();

    private ProcessState current;
    private Runnable pendingRestartTask;
    private volatile boolean stopped = true;
    private volatile int generation = 0;
    private int consecutiveCrashes = 0;

    DesktopWmSupervisor(Context ctx, String instanceId, String desktopWm, Listener listener) {
        this.appCtx = ctx.getApplicationContext();
        this.instanceId = instanceId != null ? instanceId : "";
        this.desktopWm = DesktopWmLogic.normalizeDesktopWm(desktopWm);
        this.listener = listener;
    }

    String getHostSocketPath() {
        File rtDir = LinuxService.sessionRtDir(instanceId);
        if (rtDir == null || !rtDir.isDirectory()) return null;
        return new File(rtDir, DesktopWmLogic.SOCKET_NAME).getAbsolutePath();
    }

    void start() {
        ProcessState prev;
        int gen;
        synchronized (lock) {
            cancelPendingRestartLocked();
            prev = current;
            current = null;
            stopped = false;
            consecutiveCrashes = 0;
            gen = ++generation;
        }
        killProcessAsync(prev);

        if (DesktopWmLogic.isManual(desktopWm)) {
            notifyStatus(gen, State.WAITING_MANUAL, DesktopWmLogic.GUEST_SOCKET_PATH);
            return;
        }
        if (!DesktopWmLogic.isEnabled(desktopWm)) {
            notifyStatus(gen, State.FAILED, "wm_disabled");
            return;
        }
        notifyStatus(gen, State.STARTING, desktopWm);
        spawnAsync(gen);
    }

    void retry() {
        start();
    }

    void stop() {
        ProcessState prev;
        synchronized (lock) {
            stopped = true;
            generation++;
            cancelPendingRestartLocked();
            prev = current;
            current = null;
        }
        killProcessAsync(prev);
    }

    private void cancelPendingRestartLocked() {
        if (pendingRestartTask != null) {
            WaylandServer.MAIN.removeCallbacks(pendingRestartTask);
            pendingRestartTask = null;
        }
    }

    private void killProcessAsync(ProcessState ps) {
        if (ps == null || ps.pid <= 0) return;
        ps.userStopped = true;
        ReliabilityMonitor.markUserKilledPid(ps.pid);
        if (!ps.reaped.compareAndSet(false, true)) return;
        final int pid = ps.pid;
        DesktopHostActivity.DESKTOP_EXEC.execute(() -> {
            try {
                PtyBridge.killGroup(pid, true);
            } catch (Throwable ignored) {}
        });
    }

    private void spawnAsync(int gen) {
        DesktopHostActivity.DESKTOP_EXEC.execute(() -> {
            if (stopped || gen != generation) return;
            SessionManager.LaunchParams lp = LinuxService.sessionLaunchParams(instanceId);
            if (lp == null || lp.rtDir == null || !lp.rtDir.isDirectory()) {
                AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "wm",
                    "Cannot start WM '" + desktopWm + "': instance session not running");
                notifyStatus(gen, State.FAILED, "instance_not_running");
                return;
            }
            String cmd = DesktopWmLogic.buildLaunchCommand(desktopWm, DesktopWmLogic.GUEST_SOCKET_PATH);
            if (cmd.isEmpty()) {
                AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "wm",
                    "Invalid WM launch command: " + desktopWm);
                notifyStatus(gen, State.FAILED, "invalid_command");
                return;
            }
            String janux = appCtx.getApplicationInfo().nativeLibraryDir + "/libjanux.so";
            int[] pair = PtyBridge.spawnPipe(
                janux, lp.rootfs, lp.shell, cmd, lp.binds, lp.fakeRoot, lp.username);
            if (pair == null || pair.length < 2 || pair[0] < 0 || pair[1] <= 0) {
                Log.w(TAG, "Failed to spawn WM '" + desktopWm + "' for instance " + instanceId);
                AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "wm",
                    "Failed to spawn WM: " + desktopWm);
                notifyStatus(gen, State.FAILED, "spawn_failed");
                return;
            }
            int pipeFd = pair[0];
            ProcessState ps = new ProcessState(pair[1], SystemClock.elapsedRealtime());
            synchronized (lock) {
                if (stopped || gen != generation) {
                    PtyBridge.closeFd(pipeFd);
                    killProcessAsync(ps);
                    return;
                }
                current = ps;
            }
            AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "wm",
                "Started WM (pid=" + ps.pid + "): " + desktopWm);
            notifyStatus(gen, State.RUNNING, desktopWm);
            Thread reader = new Thread(() -> readLoop(gen, ps, pipeFd), "OronixWM-" + instanceId);
            reader.setDaemon(true);
            reader.start();
        });
    }

    private void readLoop(int gen, ProcessState ps, int pipeFd) {
        byte[] buf = new byte[2048];
        StringBuilder lineBuf = new StringBuilder();
        String lastLine = "";
        try {
            int n;
            while ((n = PtyBridge.readFd(pipeFd, buf)) > 0) {
                lineBuf.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                int nl;
                while ((nl = lineBuf.indexOf("\n")) >= 0) {
                    String line = lineBuf.substring(0, nl).trim();
                    lineBuf.delete(0, nl + 1);
                    if (line.isEmpty()) continue;
                    lastLine = line;
                    AppLogStore.append(instanceId, AppLogStore.CAT_APP, "wm", line);
                }
            }
            String rem = lineBuf.toString().trim();
            if (!rem.isEmpty()) {
                lastLine = rem;
                AppLogStore.append(instanceId, AppLogStore.CAT_APP, "wm", rem);
            }
        } finally {
            PtyBridge.closeFd(pipeFd);
            long detailed = (ps.reaped.compareAndSet(false, true) && ps.pid > 0)
                ? PtyBridge.waitPidDetailed(ps.pid) : 0L;
            int rc = PtyBridge.exitCodeOf(detailed);
            synchronized (lock) {
                if (current == ps) current = null;
            }
            if (stopped || ps.userStopped || gen != generation) return;

            long uptimeMs = Math.max(0L, SystemClock.elapsedRealtime() - ps.startElapsedMs);
            int crashes;
            long backoffMs;
            synchronized (lock) {
                if (stopped || gen != generation) return;
                consecutiveCrashes = DesktopWmLogic.updateCrashCount(consecutiveCrashes, uptimeMs);
                crashes = consecutiveCrashes;
                backoffMs = DesktopWmLogic.nextBackoffMs(crashes);
            }
            String detail = "exit " + rc + (lastLine.isEmpty() ? "" : (" · " + truncate(lastLine, 96)));
            Log.w(TAG, "WM '" + desktopWm + "' exited for " + instanceId + " (" + detail + ", crashes=" + crashes + ")");
            AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "wm",
                "WM exited unexpectedly (" + detail + ", crashes=" + crashes + ")");

            if (DesktopWmLogic.shouldStopRestarting(crashes)) {
                notifyStatus(gen, State.CRASHED, detail);
                return;
            }
            notifyStatus(gen, State.RESTARTING, detail);
            Runnable restartTask = () -> {
                synchronized (lock) {
                    if (stopped || gen != generation) return;
                    pendingRestartTask = null;
                }
                notifyStatus(gen, State.STARTING, desktopWm);
                spawnAsync(gen);
            };
            synchronized (lock) {
                if (stopped || gen != generation) return;
                cancelPendingRestartLocked();
                pendingRestartTask = restartTask;
                WaylandServer.MAIN.postDelayed(restartTask, backoffMs);
            }
        }
    }

    private void notifyStatus(int gen, State state, String detail) {
        if (listener == null) return;
        String d = detail != null ? detail : "";
        WaylandServer.MAIN.post(() -> {
            if (!stopped && gen == generation) {
                listener.onStatusChanged(state, d);
            }
        });
    }

    private static String truncate(String s, int max) {
        return s.length() > max ? (s.substring(0, max) + "\u2026") : s;
    }
}
