package today.honkai.oronix.platform;

import android.app.Activity;
import android.content.Context;
import android.net.Uri;
import android.util.Log;
import java.io.File;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import today.honkai.oronix.I18n;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.PtyBridge;
import today.honkai.oronix.S;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.distro.GuestFsSync;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.SharedNixStore;
import today.honkai.oronix.gpu.GuestGpuStore;

/**
 * Owns shared per-instance shell PTYs and dedicated CLI app PTY sessions ({@code Terminal=true})
 * along with their {@link TermServer} instances and UI registration hooks.
 *
 * Separating PTY lifecycle from {@link TerminalActivity} eliminates {@code LinuxService -> TerminalActivity}
 * upward static calls and ensures Activity recreation (e.g. hardware keyboard hotplug or config changes)
 * detaches/reattaches the WebView without terminating running CLI processes.
 */
public final class TerminalSessionManager {
    private static final String TAG = "Oronix";

    interface SharedTerminalUi {
        String instanceId();
        Activity activity();
        boolean isAlive();
        void closeUi();
        void onSigkill(ReliabilityMonitor.Incident inc);
    }

    interface DedicatedTerminalUi {
        int termId();
        Activity activity();
        boolean isAlive();
        void onReady(String instanceId, String pageUrl);
        void onStartFailed(String statusText, String toastText);
        void onExited(ReliabilityMonitor.Incident sigkillIncident);
        void closeFromManager();
    }

    static final class DedicatedLaunchTarget {
        final int termId;
        final String instanceId;
        final String appKey;
        final Uri intentData;
        final Activity aliveActivity;

        DedicatedLaunchTarget(int termId, String instanceId, String appKey, Uri intentData, Activity aliveActivity) {
            this.termId = termId;
            this.instanceId = instanceId;
            this.appKey = appKey;
            this.intentData = intentData;
            this.aliveActivity = aliveActivity;
        }
    }

    private static final class SharedSession {
        final String instanceId;
        final String instanceLabel;
        final Object lock = new Object();
        int ptyFd = -1;
        int ptyPid = -1;
        TermServer termServer;
        AtomicBoolean userStopped;

        SharedSession(String instanceId, String instanceLabel) {
            this.instanceId = instanceId;
            this.instanceLabel = instanceLabel != null ? instanceLabel : "";
        }
    }

    private static final class DedicatedSession {
        final int termId;
        final String instanceId;
        final String appKey;
        final String title;
        final Uri intentData;
        final Object lock = new Object();
        final AtomicBoolean cleaned = new AtomicBoolean(false);
        final AtomicBoolean reaped = new AtomicBoolean(false);
        int fd = -1;
        volatile int pid = -1;
        TermServer server;
        volatile String pageUrl;
        volatile String startError;
        volatile String startErrorToast;
        volatile ReliabilityMonitor.Incident sigkillIncident;
        volatile boolean exited;
        volatile boolean userStopped;
        WeakReference<DedicatedTerminalUi> uiRef;

        DedicatedSession(int termId, String instanceId, String appKey, String title,
                         Uri intentData, DedicatedTerminalUi ui) {
            this.termId = termId;
            this.instanceId = instanceId;
            this.appKey = appKey;
            this.title = title;
            this.intentData = intentData;
            this.uiRef = ui != null ? new WeakReference<>(ui) : null;
        }

        DedicatedTerminalUi currentAliveUi() {
            WeakReference<DedicatedTerminalUi> ref;
            synchronized (lock) { ref = uiRef; }
            if (ref == null) return null;
            DedicatedTerminalUi ui = ref.get();
            return (ui != null && ui.isAlive()) ? ui : null;
        }

        void closeAsync() {
            if (!cleaned.compareAndSet(false, true)) return;
            userStopped = true;
            exited = true;
            TermServer ts;
            int p;
            int f;
            synchronized (lock) {
                ts = server;
                p = pid;
                f = fd;
                server = null;
                pid = -1;
                fd = -1;
            }
            if (p > 0) ReliabilityMonitor.markUserKilledPid(p);
            if (ts == null && p <= 0 && f < 0) return;
            Thread t = new Thread(() -> {
                if (ts != null) ts.close();
                boolean reapHere = reaped.compareAndSet(false, true);
                if (p > 0) PtyBridge.killGroup(p, reapHere);
                if (f >= 0) PtyBridge.closeFd(f);
            }, "CloseDedicatedTerm");
            t.setDaemon(true);
            t.start();
        }

        void closeSync() {
            if (!cleaned.compareAndSet(false, true)) return;
            userStopped = true;
            exited = true;
            TermServer ts;
            int p;
            int f;
            synchronized (lock) {
                ts = server;
                p = pid;
                f = fd;
                server = null;
                pid = -1;
                fd = -1;
            }
            if (p > 0) ReliabilityMonitor.markUserKilledPid(p);
            if (ts != null) ts.close();
            boolean reapHere = reaped.compareAndSet(false, true);
            if (p > 0) PtyBridge.killGroup(p, reapHere);
            if (f >= 0) PtyBridge.closeFd(f);
        }
    }

    private static final AtomicInteger NEXT_TERM_ID = new AtomicInteger(1);
    private static final Map<String, SharedSession> SHARED_SESSIONS = new LinkedHashMap<>();
    private static final List<SharedTerminalUi> SHARED_UIS = new ArrayList<>();
    private static final List<DedicatedSession> DEDICATED_SESSIONS = new ArrayList<>();

    private TerminalSessionManager() {}

    static int allocateTermId() {
        return NEXT_TERM_ID.getAndIncrement();
    }

    /* ---------------- Shared Terminal UI Registry ---------------- */

    static void registerSharedUi(SharedTerminalUi ui) {
        if (ui == null) return;
        synchronized (SHARED_UIS) {
            SHARED_UIS.add(ui);
        }
    }

    static void unregisterSharedUi(SharedTerminalUi ui) {
        if (ui == null) return;
        synchronized (SHARED_UIS) {
            SHARED_UIS.remove(ui);
        }
    }

    static Activity findAliveSharedActivity(String instId) {
        if (instId == null || instId.isEmpty()) return null;
        Activity found = null;
        synchronized (SHARED_UIS) {
            for (Iterator<SharedTerminalUi> it = SHARED_UIS.iterator(); it.hasNext(); ) {
                SharedTerminalUi ui = it.next();
                if (!ui.isAlive()) { it.remove(); continue; }
                if (instId.equals(ui.instanceId())) found = ui.activity();
            }
        }
        return found;
    }

    static void closeSharedTerminalUi(String instId) {
        if (instId == null || instId.isEmpty()) return;
        List<SharedTerminalUi> targets = new ArrayList<>();
        synchronized (SHARED_UIS) {
            for (Iterator<SharedTerminalUi> it = SHARED_UIS.iterator(); it.hasNext(); ) {
                SharedTerminalUi ui = it.next();
                if (!ui.isAlive()) { it.remove(); continue; }
                if (instId.equals(ui.instanceId())) targets.add(ui);
            }
        }
        for (SharedTerminalUi ui : targets) ui.closeUi();
    }

    static void notifySharedTerminalSigkill(String instId, ReliabilityMonitor.Incident inc) {
        if (instId == null || instId.isEmpty() || inc == null) return;
        List<SharedTerminalUi> targets = new ArrayList<>();
        synchronized (SHARED_UIS) {
            for (Iterator<SharedTerminalUi> it = SHARED_UIS.iterator(); it.hasNext(); ) {
                SharedTerminalUi ui = it.next();
                if (!ui.isAlive()) { it.remove(); continue; }
                if (instId.equals(ui.instanceId())) targets.add(ui);
            }
        }
        for (SharedTerminalUi ui : targets) ui.onSigkill(inc);
    }

    /* ---------------- Shared Per-Instance Terminal PTY Ownership ---------------- */

    public static String ensureSharedTerminal(Context ctx, SessionManager.InstanceSession sess) {
        if (ctx == null || sess == null) return null;
        SharedSession shared;
        synchronized (SHARED_SESSIONS) {
            shared = SHARED_SESSIONS.get(sess.id);
            if (shared == null) {
                shared = new SharedSession(sess.id, sess.label);
                SHARED_SESSIONS.put(sess.id, shared);
            }
        }
        final SharedSession s = shared;
        synchronized (s.lock) {
            if (sess.closed) return null;
            if (s.termServer != null && s.termServer.isRunning() && s.ptyFd >= 0) {
                return s.termServer.pageUrl();
            }
            try {
                TermServer prevTs = s.termServer;
                AtomicBoolean prevStop = s.userStopped;
                s.termServer = null;
                s.userStopped = null;
                if (prevStop != null) prevStop.set(true);
                if (s.ptyPid > 0) ReliabilityMonitor.markUserKilledPid(s.ptyPid);
                if (prevTs != null) prevTs.close();
                if (s.ptyPid > 0) { PtyBridge.killGroup(s.ptyPid, true); s.ptyPid = -1; }
                if (s.ptyFd >= 0) { PtyBridge.closeFd(s.ptyFd); s.ptyFd = -1; }

                Context appCtx = ctx.getApplicationContext();
                sess.ensureRuntimeHealthy(appCtx, 1500);
                GuestFsSync.syncGuestTimezone(appCtx, new File(sess.rootfs));
                String janux = appCtx.getApplicationInfo().nativeLibraryDir + "/libjanux.so";
                int[] res = PtyBridge.spawn(
                    janux, sess.rootfs, sess.shell, null, sess.binds, sess.fakeRoot, sess.username, 80, 24);
                if (res == null || res.length < 2 || res[0] < 0) return null;
                s.ptyFd = res[0];
                s.ptyPid = res[1];
                final AtomicBoolean termStop = new AtomicBoolean(false);
                final TermServer ts = new TermServer(appCtx.getAssets(), s.ptyFd);
                ts.setOnExit(() -> {
                    int pid = -1;
                    int fd = -1;
                    boolean changed = false;
                    synchronized (s.lock) {
                        if (s.termServer == ts) {
                            s.termServer = null;
                            s.userStopped = null;
                            pid = s.ptyPid; s.ptyPid = -1;
                            fd = s.ptyFd; s.ptyFd = -1;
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
                            appCtx, I18n.t(S.rel_src_terminal), sess.id, detailed, true, false, ts.recentTextTail(2048));
                        if (inc != null && inc.diagnosis.verdict != ReliabilityLogic.Verdict.USER_STOPPED) {
                            notifySharedTerminalSigkill(sess.id, inc);
                        }
                    }
                    SessionManager.notifyStateChanged();
                });
                s.termServer = ts;
                s.userStopped = termStop;
                AppLogStore.append(sess.id, AppLogStore.CAT_EVENT, "terminal",
                    "Opened terminal session (pid=" + s.ptyPid + ")");
                SessionManager.notifyStateChanged();
                return ts.pageUrl();
            } catch (Throwable t) {
                Log.e(TAG, "ensureTerminal failed", t);
                AppLogStore.append(sess.id, AppLogStore.CAT_EVENT, "terminal",
                    "Terminal start failed: " + t.getMessage());
                return null;
            }
        }
    }

    public static List<LinuxService.SharedTerminalInfo> listSharedTerminals(String instIdFilter) {
        List<SharedSession> copy;
        synchronized (SHARED_SESSIONS) { copy = new ArrayList<>(SHARED_SESSIONS.values()); }
        List<LinuxService.SharedTerminalInfo> out = new ArrayList<>();
        for (SharedSession s : copy) {
            if (instIdFilter != null && !instIdFilter.isEmpty() && !instIdFilter.equals(s.instanceId)) continue;
            synchronized (s.lock) {
                if (s.termServer != null && s.termServer.isRunning()) {
                    out.add(new LinuxService.SharedTerminalInfo(s.instanceId, s.instanceLabel, s.ptyPid));
                }
            }
        }
        return out;
    }

    public static int runningSharedTerminalPid(String instanceId) {
        if (instanceId == null || instanceId.isEmpty()) return -1;
        SharedSession s;
        synchronized (SHARED_SESSIONS) { s = SHARED_SESSIONS.get(instanceId); }
        if (s == null) return -1;
        synchronized (s.lock) {
            return (s.termServer != null && s.termServer.isRunning()) ? s.ptyPid : -1;
        }
    }

    static int[] sharedTerminalPids() {
        List<SharedSession> copy;
        synchronized (SHARED_SESSIONS) { copy = new ArrayList<>(SHARED_SESSIONS.values()); }
        List<Integer> pids = new ArrayList<>();
        for (SharedSession s : copy) {
            synchronized (s.lock) {
                if (s.termServer != null && s.termServer.isRunning() && s.ptyPid > 0) {
                    pids.add(s.ptyPid);
                }
            }
        }
        int[] out = new int[pids.size()];
        for (int i = 0; i < pids.size(); i++) out[i] = pids.get(i);
        return out;
    }

    public static boolean closeSharedTerminal(String instanceId) {
        if (instanceId == null || instanceId.isEmpty()) return false;
        SharedSession s;
        synchronized (SHARED_SESSIONS) { s = SHARED_SESSIONS.get(instanceId); }
        if (s == null) return false;
        TermServer ts;
        AtomicBoolean termStop;
        int pid, fd;
        synchronized (s.lock) {
            ts = s.termServer;
            termStop = s.userStopped;
            pid = s.ptyPid;
            fd = s.ptyFd;
            s.termServer = null;
            s.userStopped = null;
            s.ptyPid = -1;
            s.ptyFd = -1;
        }
        if (termStop != null) termStop.set(true);
        if (pid > 0) ReliabilityMonitor.markUserKilledPid(pid);
        if (ts == null && pid <= 0 && fd < 0) return false;
        closeSharedTerminalUi(instanceId);
        SessionManager.notifyStateChanged();
        Thread t = new Thread(() -> {
            if (ts != null) ts.close();
            if (pid > 0) PtyBridge.killGroup(pid, true);
            if (fd >= 0) PtyBridge.closeFd(fd);
            AppLogStore.append(instanceId, AppLogStore.CAT_EVENT, "terminal", "Closed terminal session");
            SessionManager.notifyStateChanged();
        }, "CloseTerm-" + instanceId);
        t.setDaemon(true);
        t.start();
        return true;
    }

    static void closeInstanceTerminals(String instanceId) {
        if (instanceId == null || instanceId.isEmpty()) return;
        closeSharedTerminalUi(instanceId);
        SharedSession s;
        synchronized (SHARED_SESSIONS) { s = SHARED_SESSIONS.remove(instanceId); }
        if (s != null) {
            TermServer ts;
            AtomicBoolean termStop;
            int ptyPid, ptyFd;
            synchronized (s.lock) {
                ts = s.termServer;
                termStop = s.userStopped;
                s.termServer = null;
                s.userStopped = null;
                ptyPid = s.ptyPid;
                s.ptyPid = -1;
                ptyFd = s.ptyFd;
                s.ptyFd = -1;
            }
            if (termStop != null) termStop.set(true);
            if (ptyPid > 0) ReliabilityMonitor.markUserKilledPid(ptyPid);
            if (ts != null) ts.close();
            if (ptyPid > 0) PtyBridge.killGroup(ptyPid, true);
            if (ptyFd >= 0) PtyBridge.closeFd(ptyFd);
        }

        List<DedicatedSession> toClose = new ArrayList<>();
        synchronized (DEDICATED_SESSIONS) {
            for (Iterator<DedicatedSession> it = DEDICATED_SESSIONS.iterator(); it.hasNext(); ) {
                DedicatedSession ds = it.next();
                if (instanceId.equals(ds.instanceId)) {
                    it.remove();
                    toClose.add(ds);
                }
            }
        }
        for (DedicatedSession ds : toClose) {
            DedicatedTerminalUi ui = ds.currentAliveUi();
            ds.closeSync();
            if (ui != null) ui.closeFromManager();
        }
    }

    /* ---------------- Dedicated CLI PTY Session Ownership ---------------- */

    static void attachOrStartDedicated(Context ctx, int termId, Instance inst, AppCatalog.LinuxApp app,
                                       Uri intentData, DedicatedTerminalUi ui) {
        if (ctx == null || inst == null || app == null || ui == null) return;
        DedicatedSession existing = null;
        DedicatedSession created = null;
        synchronized (DEDICATED_SESSIONS) {
            for (DedicatedSession ds : DEDICATED_SESSIONS) {
                if (ds.termId == termId && !ds.cleaned.get()) {
                    existing = ds;
                    break;
                }
            }
            if (existing == null) {
                created = new DedicatedSession(termId, inst.id, app.key, app.name, intentData, ui);
                DEDICATED_SESSIONS.add(created);
            }
        }

        if (existing != null) {
            String url;
            boolean exited;
            String err;
            String errToast;
            ReliabilityMonitor.Incident inc;
            synchronized (existing.lock) {
                existing.uiRef = new WeakReference<>(ui);
                url = existing.pageUrl;
                exited = existing.exited;
                err = existing.startError;
                errToast = existing.startErrorToast;
                inc = existing.sigkillIncident;
            }
            if (url != null && !exited) {
                ui.onReady(existing.instanceId, url);
            }
            if (exited) {
                ui.onExited(inc);
            } else if (err != null) {
                ui.onStartFailed(err, errToast);
            }
            return;
        }

        SessionManager.notifyStateChanged();
        ReliabilityMonitor.maybeWarnHeavyWorkload(ctx);
        String script = AppCatalog.buildLaunchScript(ctx, inst, app);
        startDedicatedScript(ctx.getApplicationContext(), created, inst, script);
    }

    private static void startDedicatedScript(Context appCtx, DedicatedSession sess, Instance inst, String script) {
        final String srcLabel = (sess.title != null && !sess.title.isEmpty())
            ? sess.title
            : ((sess.appKey != null && !sess.appKey.isEmpty()) ? sess.appKey : I18n.t(S.rel_src_terminal));
        LinuxService.ensureInstanceRunning(appCtx, inst.id, ok -> {
            if (sess.cleaned.get()) return;
            if (!ok && !SessionManager.isRunning(inst.id)) {
                String status = I18n.t(S.term_start_failed);
                String toast = I18n.t(S.term_err_open_instance);
                synchronized (sess.lock) {
                    sess.exited = true;
                    sess.startError = status;
                    sess.startErrorToast = toast;
                }
                AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, "terminal",
                    "Dedicated terminal failed to open instance: " + srcLabel);
                SessionManager.notifyStateChanged();
                DedicatedTerminalUi ui = sess.currentAliveUi();
                if (ui != null) ui.onStartFailed(status, toast);
                return;
            }
            Thread spawner = new Thread(() -> {
                if (sess.cleaned.get()) return;
                try {
                    SessionManager.InstanceSession runningSess = SessionManager.getRunningSession(inst.id);
                    if (runningSess != null) {
                        runningSess.ensureRuntimeHealthy(appCtx, 1500);
                    }
                    if (sess.cleaned.get()) return;
                    GuestFsSync.syncGuestTimezone(appCtx, new File(inst.rootfsPath));
                    String[] binds = SessionManager.sessionBinds(inst.id);
                    if (binds == null) {
                        List<String> sysBinds = new ArrayList<>(3);
                        String nixBind = SharedNixStore.sharedNixBindSpec(appCtx, inst.rootfsDir());
                        if (nixBind != null) sysBinds.add(nixBind);
                        String sshBind = InstanceProvisioner.sharedSshBindSpec(appCtx, inst);
                        if (sshBind != null) sysBinds.add(sshBind);
                        String gpuBind = GuestGpuStore.guestGpuBindSpec(appCtx, inst.rootfsDir());
                        if (gpuBind != null) sysBinds.add(gpuBind);
                        binds = GuestConfigLogic.mergeBinds(sysBinds, inst.effectiveBinds(appCtx));
                    }
                    String janux = appCtx.getApplicationInfo().nativeLibraryDir + "/libjanux.so";
                    int[] res = PtyBridge.spawn(
                        janux, inst.rootfsPath, inst.shell, script, binds, inst.fakeRoot, inst.effectiveUsername(), 80, 24);
                    if (res == null || res.length < 2 || res[0] < 0) {
                        String status = I18n.t(S.term_start_failed);
                        synchronized (sess.lock) {
                            sess.exited = true;
                            sess.startError = status;
                        }
                        AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, "terminal",
                            "Dedicated terminal spawn failed: " + srcLabel);
                        SessionManager.notifyStateChanged();
                        DedicatedTerminalUi ui = sess.currentAliveUi();
                        if (ui != null) ui.onStartFailed(status, null);
                        return;
                    }

                    int fd = res[0];
                    int pid = res[1];
                    final TermServer ts;
                    synchronized (sess.lock) {
                        if (sess.cleaned.get()) {
                            PtyBridge.killGroup(pid, true);
                            PtyBridge.closeFd(fd);
                            return;
                        }
                        ts = new TermServer(appCtx.getAssets(), fd);
                        sess.fd = fd;
                        sess.pid = pid;
                        sess.server = ts;
                        sess.pageUrl = ts.pageUrl();
                        sess.reaped.set(false);
                        sess.userStopped = false;
                    }

                    AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, "terminal",
                        "Opened dedicated terminal: " + srcLabel + " (pid=" + pid + ")");
                    ts.setOnExit(() -> {
                        int fdToClose = -1;
                        TermServer srvToClose = null;
                        synchronized (sess.lock) {
                            sess.exited = true;
                            if (sess.server == ts) {
                                srvToClose = sess.server;
                                sess.server = null;
                                fdToClose = sess.fd;
                                sess.fd = -1;
                            }
                        }
                        if (srvToClose != null) srvToClose.close();
                        long detailed = (sess.reaped.compareAndSet(false, true) && pid > 0)
                            ? PtyBridge.waitPidDetailed(pid) : 0L;
                        if (fdToClose >= 0) PtyBridge.closeFd(fdToClose);
                        int rc = PtyBridge.exitCodeOf(detailed);
                        boolean userStop = sess.userStopped || ReliabilityMonitor.wasRecentlyUserKilled(pid);
                        AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, "terminal",
                            "Dedicated terminal exited: " + srcLabel + " (code=" + rc
                            + (userStop ? ", userStopped" : "") + ")");
                        if (rc != 0 && !userStop) {
                            List<String> tailLines = DiagnosticsLogic.extractBoundedTailLines(
                                ts.recentTextTail(1024), 15, 240);
                            for (String line : tailLines) {
                                AppLogStore.append(inst.id, AppLogStore.CAT_APP, srcLabel, line);
                            }
                        }
                        ReliabilityMonitor.Incident inc = null;
                        if (rc == 137 && !userStop) {
                            inc = ReliabilityMonitor.recordSigkill(
                                appCtx, srcLabel, inst.id, detailed, true, false, ts.recentTextTail(2048));
                        }
                        synchronized (sess.lock) { sess.sigkillIncident = inc; }
                        SessionManager.notifyStateChanged();
                        DedicatedTerminalUi curUi = sess.currentAliveUi();
                        if (curUi != null) {
                            curUi.onExited(inc);
                        }
                    });

                    SessionManager.notifyStateChanged();
                    DedicatedTerminalUi ui = sess.currentAliveUi();
                    if (ui != null && !sess.exited) ui.onReady(inst.id, sess.pageUrl);
                } catch (Throwable t) {
                    Log.e(TAG, "startDedicatedScript failed for " + srcLabel, t);
                    String errMsg = (t.getMessage() != null && !t.getMessage().isEmpty())
                        ? t.getMessage() : t.getClass().getSimpleName();
                    AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, "terminal",
                        "Dedicated terminal start failed (" + srcLabel + "): " + errMsg);
                    String status = I18n.t(S.term_start_failed_detail, t.getMessage());
                    synchronized (sess.lock) {
                        sess.exited = true;
                        sess.startError = status;
                    }
                    SessionManager.notifyStateChanged();
                    DedicatedTerminalUi ui = sess.currentAliveUi();
                    if (ui != null) ui.onStartFailed(status, null);
                }
            }, "StartDedicatedTerm-" + sess.termId);
            spawner.setDaemon(true);
            spawner.start();
        });
    }

    /**
     * Detaches a {@link TerminalActivity} instance from its dedicated CLI session.
     * When {@code userFinished} is false (e.g. hardware keyboard hotplug / configuration change /
     * Activity recreation), the PTY process and {@link TermServer} remain alive for reattachment.
     */
    static void detachDedicatedUi(int termId, DedicatedTerminalUi ui, boolean userFinished) {
        if (termId <= 0) return;
        if (userFinished) {
            closeDedicatedTerminal(termId);
            return;
        }
        synchronized (DEDICATED_SESSIONS) {
            for (DedicatedSession ds : DEDICATED_SESSIONS) {
                if (ds.termId == termId) {
                    synchronized (ds.lock) {
                        if (ds.uiRef != null && ds.uiRef.get() == ui) {
                            ds.uiRef = null;
                        }
                    }
                    break;
                }
            }
        }
    }

    static List<TerminalActivity.DedicatedTerminalInfo> listDedicatedTerminals(String instIdFilter) {
        List<TerminalActivity.DedicatedTerminalInfo> out = new ArrayList<>();
        synchronized (DEDICATED_SESSIONS) {
            for (Iterator<DedicatedSession> it = DEDICATED_SESSIONS.iterator(); it.hasNext(); ) {
                DedicatedSession e = it.next();
                if (e.cleaned.get()) {
                    it.remove();
                    continue;
                }
                if (e.exited) {
                    if (e.currentAliveUi() == null) it.remove();
                    continue;
                }
                if (instIdFilter != null && !instIdFilter.isEmpty() && !instIdFilter.equals(e.instanceId)) continue;
                out.add(new TerminalActivity.DedicatedTerminalInfo(e.termId, e.instanceId, e.appKey, e.title, e.pid));
            }
        }
        return out;
    }

    static int[] dedicatedTerminalPids() {
        List<Integer> pids = new ArrayList<>();
        synchronized (DEDICATED_SESSIONS) {
            for (Iterator<DedicatedSession> it = DEDICATED_SESSIONS.iterator(); it.hasNext(); ) {
                DedicatedSession e = it.next();
                if (e.cleaned.get()) {
                    it.remove();
                    continue;
                }
                if (!e.exited && e.pid > 0) pids.add(e.pid);
            }
        }
        int[] out = new int[pids.size()];
        for (int i = 0; i < pids.size(); i++) out[i] = pids.get(i);
        return out;
    }

    static DedicatedLaunchTarget findDedicatedForBringToFront(int termId) {
        if (termId <= 0) return null;
        synchronized (DEDICATED_SESSIONS) {
            for (Iterator<DedicatedSession> it = DEDICATED_SESSIONS.iterator(); it.hasNext(); ) {
                DedicatedSession e = it.next();
                if (e.cleaned.get()) { it.remove(); continue; }
                if (e.termId == termId) {
                    DedicatedTerminalUi ui = e.currentAliveUi();
                    Activity act = ui != null ? ui.activity() : null;
                    if (e.exited && act == null) {
                        it.remove();
                        return null;
                    }
                    return new DedicatedLaunchTarget(e.termId, e.instanceId, e.appKey, e.intentData, act);
                }
            }
        }
        return null;
    }

    static boolean closeDedicatedTerminal(int termId) {
        if (termId <= 0) return false;
        DedicatedSession removed = null;
        synchronized (DEDICATED_SESSIONS) {
            for (Iterator<DedicatedSession> it = DEDICATED_SESSIONS.iterator(); it.hasNext(); ) {
                DedicatedSession e = it.next();
                if (e.termId == termId) {
                    removed = e;
                    it.remove();
                    break;
                }
            }
        }
        if (removed == null) return false;
        DedicatedTerminalUi ui = removed.currentAliveUi();
        removed.closeAsync();
        if (ui != null) ui.closeFromManager();
        SessionManager.notifyStateChanged();
        return true;
    }
}
