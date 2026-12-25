package today.honkai.oronix.platform;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.PtyBridge;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.distro.DesktopEntryLogic;
import today.honkai.oronix.distro.GuestFsSync;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;

/**
 * Launches GUI guest applications, tracks active {@link LinuxService.RunningAppInfo} entries,
 * streams stdout/stderr logs to {@link AppLogStore}, kills process groups, and monitors SIGKILL exits.
 */
public final class AppProcessRunner {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicInteger TOKEN_GEN = new AtomicInteger(1);
    private static final CopyOnWriteArrayList<LinuxService.LaunchListener> LAUNCH_LISTENERS =
        new CopyOnWriteArrayList<>();
    private static final List<RunningApp> RUNNING_APPS = new ArrayList<>();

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

    private AppProcessRunner() {}

    public static int nextLaunchToken() {
        return TOKEN_GEN.getAndIncrement();
    }

    public static void addLaunchListener(LinuxService.LaunchListener l) {
        if (l != null) LAUNCH_LISTENERS.addIfAbsent(l);
    }

    public static void removeLaunchListener(LinuxService.LaunchListener l) {
        if (l != null) LAUNCH_LISTENERS.remove(l);
    }

    public static int runningAppCount(String instanceId) {
        if (instanceId == null || instanceId.isEmpty()) return 0;
        int n = 0;
        synchronized (RUNNING_APPS) {
            for (RunningApp ra : RUNNING_APPS) {
                if (instanceId.equals(ra.instanceId)) n++;
            }
        }
        return n;
    }

    public static List<LinuxService.RunningAppInfo> listRunningApps(String instIdFilter) {
        List<LinuxService.RunningAppInfo> out = new ArrayList<>();
        synchronized (RUNNING_APPS) {
            for (RunningApp ra : RUNNING_APPS) {
                if (instIdFilter != null && !instIdFilter.isEmpty() && !instIdFilter.equals(ra.instanceId)) {
                    continue;
                }
                out.add(new LinuxService.RunningAppInfo(ra.token, ra.pid, ra.instanceId, ra.instanceName,
                    ra.appKey, ra.name, ra.wmClass, ra.execBase, ra.startTimeMs));
            }
        }
        return out;
    }

    public static boolean stopApp(int token) {
        if (token <= 0) return false;
        RunningApp found = null;
        synchronized (RUNNING_APPS) {
            for (RunningApp ra : RUNNING_APPS) {
                if (ra.token == token) { found = ra; break; }
            }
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

    static void stopAllForInstance(String instanceId) {
        if (instanceId == null || instanceId.isEmpty()) return;
        List<RunningApp> appsCopy = new ArrayList<>();
        synchronized (RUNNING_APPS) {
            for (Iterator<RunningApp> it = RUNNING_APPS.iterator(); it.hasNext(); ) {
                RunningApp ra = it.next();
                if (instanceId.equals(ra.instanceId)) {
                    appsCopy.add(ra);
                    it.remove();
                }
            }
        }
        for (RunningApp ra : appsCopy) {
            ra.userStopped = true;
            if (ra.pid > 0) ReliabilityMonitor.markUserKilledPid(ra.pid);
            boolean reapHere = ra.reaped.compareAndSet(false, true);
            PtyBridge.killGroup(ra.pid, reapHere);
        }
    }

    public static void notifyLaunchError(int token, String err) {
        AppLogStore.append("", AppLogStore.CAT_EVENT, "launch", "Launch failed: " + err);
        for (LinuxService.LaunchListener l : LAUNCH_LISTENERS) {
            MAIN.post(() -> { try { l.onLaunchError(token, err); } catch (Throwable ignored) {} });
        }
    }

    public static void launchAppByKey(Context ctx, String instId, String appKey, int token,
                               java.util.function.Function<Instance, SessionManager.InstanceSession> starter) {
        Instance inst = InstanceStore.find(ctx, instId);
        if (inst == null) {
            notifyLaunchError(token, I18n.t(S.svc_err_inst_not_found, instId));
            return;
        }
        AppCatalog.LinuxApp app = AppCatalog.findApp(inst, appKey);
        if (app == null || app.desktopWm) {
            notifyLaunchError(token, I18n.t(S.svc_err_app_not_found, appKey));
            return;
        }
        SessionManager.InstanceSession sess = starter.apply(inst);
        if (sess == null) {
            notifyLaunchError(token, I18n.t(S.svc_err_inst_start_failed));
            return;
        }
        launchApp(ctx, sess, inst, app, token);
    }

    public static void launchApp(Context ctx, SessionManager.InstanceSession sess,
                          Instance inst, AppCatalog.LinuxApp app, int token) {
        sess.ensureRuntimeHealthy(ctx, 1500);
        GuestFsSync.syncGuestTimezone(ctx, new File(sess.rootfs));

        String script = AppCatalog.buildLaunchScript(ctx, inst, app);
        Bitmap icon = AppCatalog.getCachedIcon(ctx, inst, app);
        if (icon == null) icon = AppCatalog.makeMonogram(app.name, 128);
        WaylandServer.registerPendingLaunch(inst.id, app.key, app.wmClass, app.execBase, app.name, icon);

        String janux = ctx.getApplicationInfo().nativeLibraryDir + "/libjanux.so";
        String tag = !app.execBase.isEmpty() ? app.execBase : app.name;
        AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, tag,
            "Launching app: " + app.name + " (" + app.execClean + ")");
        AppLogStore.append(inst.id, AppLogStore.CAT_APP, tag,
            "$ " + DesktopEntryLogic.extractExecLine(script, app.execClean));

        int[] pair = PtyBridge.spawnPipe(
            janux, sess.rootfs, sess.shell, script, sess.binds, sess.fakeRoot, sess.username);
        if (pair == null || pair.length < 2 || pair[0] < 0) {
            notifyLaunchError(token, I18n.t(S.svc_err_spawn_guest));
            return;
        }

        RunningApp ra = new RunningApp(token, pair[1], pair[0], inst.id, inst.name,
            app.key, app.name, app.wmClass, app.execBase, System.currentTimeMillis());
        synchronized (RUNNING_APPS) { RUNNING_APPS.add(ra); }
        SessionManager.notifyStateChanged();
        ReliabilityMonitor.maybeWarnHeavyWorkload(ctx);

        final Context appCtx = ctx.getApplicationContext();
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
            synchronized (RUNNING_APPS) { RUNNING_APPS.remove(ra); }
            AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, tag,
                "App exited: " + app.name + " (code=" + rc + ")");
            String tailSnap;
            synchronized (ra.tail) { tailSnap = ra.tail.toString().trim(); }
            boolean userStop = ra.userStopped || sess.closed || ReliabilityMonitor.wasRecentlyUserKilled(ra.pid);
            if (rc == 137 && !userStop) {
                ReliabilityMonitor.recordSigkill(appCtx, app.name, inst.id, detailed, false, false, tailSnap);
            }
            for (LinuxService.LaunchListener l : LAUNCH_LISTENERS) {
                MAIN.post(() -> { try { l.onAppExited(token, rc, tailSnap); } catch (Throwable ignored) {} });
            }
            SessionManager.notifyStateChanged();
        }, "AppLog-" + tag);
        reader.setDaemon(true);
        reader.start();
    }
}
