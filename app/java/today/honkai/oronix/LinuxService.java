package today.honkai.oronix;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import java.io.File;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.platform.AppProcessRunner;
import today.honkai.oronix.platform.AudioFocusController;
import today.honkai.oronix.platform.CastProbeServer;
import today.honkai.oronix.platform.ProcInstanceMapper;
import today.honkai.oronix.platform.SessionManager;
import today.honkai.oronix.platform.TerminalSessionManager;
import today.honkai.oronix.platform.WakeLockController;
import today.honkai.oronix.portal.PortalBridge;

/**
 * Thin Android foreground {@link Service} shell coordinating instance commands, worker serialization,
 * and backward-compatible static facades over {@link SessionManager}, {@link AppProcessRunner},
 * {@link TerminalSessionManager}, {@link WakeLockController}, and {@link ProcInstanceMapper}.
 */
public final class LinuxService extends Service {
    private static final String TAG = "Oronix";

    private static final String ACTION_START = "today.honkai.oronix.START_INSTANCE";
    private static final String ACTION_STOP = "today.honkai.oronix.STOP_INSTANCE";
    private static final String ACTION_RESTART = "today.honkai.oronix.RESTART_INSTANCE";
    private static final String ACTION_STOP_ALL = "today.honkai.oronix.STOP_ALL";
    private static final String ACTION_LAUNCH_APP = "today.honkai.oronix.LAUNCH_APP";
    private static final String ACTION_RESTORE_AUDIO = "today.honkai.oronix.RESTORE_AUDIO";
    private static final String ACTION_CAST_PROBE_START = "today.honkai.oronix.CAST_PROBE_START";
    private static final String ACTION_CAST_PROBE_STOP = "today.honkai.oronix.CAST_PROBE_STOP";
    private static final String ACTION_CAST_PROBE_STATUS = "today.honkai.oronix.CAST_PROBE_STATUS";
    private static final String EXTRA_INSTANCE_ID = "instance_id";
    private static final String EXTRA_APP_KEY = "app_key";
    private static final String EXTRA_LAUNCH_TOKEN = "launch_token";

    public interface LaunchListener {
        void onAppExited(int token, int exitCode, String tail);
        void onLaunchError(int token, String error);
    }

    public static final class RunningAppInfo {
        public final int token, pid;
        public final String instanceId, instanceName, appKey, name, wmClass, execBase;
        public final long startTimeMs;

        public RunningAppInfo(int token, int pid, String instanceId, String instanceName,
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

    public static final class SharedTerminalInfo {
        public final String instanceId, instanceName;
        public final int pid;

        public SharedTerminalInfo(String instanceId, String instanceName, int pid) {
            this.instanceId = instanceId != null ? instanceId : "";
            this.instanceName = instanceName != null ? instanceName : "";
            this.pid = pid;
        }
    }

    private static final class CommandTask implements Runnable {
        private final Runnable body, onAbort;

        CommandTask(Runnable body, Runnable onAbort) {
            this.body = body;
            this.onAbort = onAbort;
        }

        @Override public void run() { body.run(); }
        void abort() { if (onAbort != null) onAbort.run(); }
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile LinuxService instance;

    private final WakeLockController wakeLocks = new WakeLockController();
    private final AudioFocusController audioFocus = new AudioFocusController();
    private ExecutorService worker;
    private volatile boolean destroyed;
    private int inFlightCommands;
    private int latestStartId;

    /* ---------------- Backward-compatible static facades ---------------- */

    public static boolean isCpuWakeLockHeld() { return WakeLockController.isCpuWakeLockHeld(); }
    public static int nextLaunchToken() { return AppProcessRunner.nextLaunchToken(); }
    public static void addStateListener(Runnable r) { SessionManager.addStateListener(r); }
    public static void removeStateListener(Runnable r) { SessionManager.removeStateListener(r); }
    public static void addLaunchListener(LaunchListener l) { AppProcessRunner.addLaunchListener(l); }
    public static void removeLaunchListener(LaunchListener l) { AppProcessRunner.removeLaunchListener(l); }
    public static boolean isRunning(String instanceId) { return SessionManager.isRunning(instanceId); }
    public static int runningCount() { return SessionManager.runningCount(); }
    static int runningAppCount(String instanceId) { return AppProcessRunner.runningAppCount(instanceId); }
    public static List<RunningAppInfo> listRunningApps(String instIdFilter) { return AppProcessRunner.listRunningApps(instIdFilter); }
    public static List<SharedTerminalInfo> listSharedTerminals(String instIdFilter) { return TerminalSessionManager.listSharedTerminals(instIdFilter); }
    static int runningTerminalPid(String instanceId) { return TerminalSessionManager.runningSharedTerminalPid(instanceId); }
    public static boolean closeTerminal(String instanceId) { return TerminalSessionManager.closeSharedTerminal(instanceId); }
    public static int[] protectedPids() { return ProcInstanceMapper.protectedPids(); }
    public static int[] readProcPgidSid(int pid) { return ProcInstanceMapper.readProcPgidSid(pid); }
    static boolean isServiceAlive() { return instance != null; }
    public static String[] sessionBinds(String instanceId) { return SessionManager.sessionBinds(instanceId); }
    public static File sessionRtDir(String instanceId) { return SessionManager.sessionRtDir(instanceId); }
    public static String xwaylandInstanceForPid(int pid) { return ProcInstanceMapper.xwaylandInstanceForPid(pid); }
    public static String instanceIdForPid(int pid) { return ProcInstanceMapper.instanceIdForPid(pid); }
    public static List<String> xwaylandSocketPathsForInstance(String instanceId) { return SessionManager.xwaylandSocketPathsForInstance(instanceId); }
    static List<String> xwaylandSocketPaths(String preferredInstanceId, boolean allowCrossInstanceFallback) {
        return SessionManager.xwaylandSocketPaths(preferredInstanceId, allowCrossInstanceFallback);
    }
    public static String soleRunningInstanceId() { return SessionManager.soleRunningInstanceId(); }
    static void notifyStateChanged() { SessionManager.notifyStateChanged(); }
    public static void cancelLaunch(int token) { AppProcessRunner.stopApp(token); }
    public static boolean stopApp(int token) { return AppProcessRunner.stopApp(token); }
    static void onWaylandRestarted() { if (instance != null) SessionManager.onWaylandRestarted(); }

    public static void syncAudioFocusPolicy() {
        LinuxService svc = instance;
        if (svc != null) svc.audioFocus.onPolicyChanged();
    }

    public static void syncWakeLockState() {
        LinuxService svc = instance;
        if (svc == null) {
            WakeLockController.clearHeldWhenNoService();
            SessionManager.notifyStateChanged();
            return;
        }
        svc.wakeLocks.sync(svc, SessionManager.runningCount() > 0);
        MAIN.post(() -> {
            try {
                if (instance == svc && SessionManager.runningCount() > 0) svc.updateForegroundNotif();
            } catch (Throwable ignored) {}
        });
        SessionManager.notifyStateChanged();
    }

    private static void dispatchAction(Context ctx, String action, String instanceId, boolean foreground) {
        Intent i = new Intent(ctx, LinuxService.class).setAction(action);
        if (instanceId != null) i.putExtra(EXTRA_INSTANCE_ID, instanceId);
        if (foreground) ctx.startForegroundService(i);
        else ctx.startService(i);
    }

    public static void startInstance(Context ctx, String instanceId) { dispatchAction(ctx, ACTION_START, instanceId, true); }
    public static void stopInstance(Context ctx, String instanceId) { if (instance != null) dispatchAction(ctx, ACTION_STOP, instanceId, false); }
    public static void restartInstance(Context ctx, String instanceId) { dispatchAction(ctx, ACTION_RESTART, instanceId, true); }
    static void stopAll(Context ctx) { if (instance != null) dispatchAction(ctx, ACTION_STOP_ALL, null, false); }

    public static void launchApp(Context ctx, String instanceId, String appKey, int token) {
        Intent i = new Intent(ctx, LinuxService.class)
            .setAction(ACTION_LAUNCH_APP)
            .putExtra(EXTRA_INSTANCE_ID, instanceId)
            .putExtra(EXTRA_APP_KEY, appKey)
            .putExtra(EXTRA_LAUNCH_TOKEN, token);
        ctx.startForegroundService(i);
    }

    public static void ensureTerminal(Context ctx, String instanceId, Consumer<String> onUrl) {
        Context appCtx = ctx.getApplicationContext();
        if (instance != null && SessionManager.isRunning(instanceId)) {
            MAIN.post(() -> {
                LinuxService cur = instance;
                if (cur != null && !cur.destroyed && SessionManager.isRunning(instanceId)) {
                    boolean queued = cur.enqueueWorkerTask(() -> {
                        SessionManager.InstanceSession sess = SessionManager.getSession(instanceId);
                        if (sess != null) {
                            String url = TerminalSessionManager.ensureSharedTerminal(cur, sess);
                            MAIN.post(() -> onUrl.accept(url));
                        } else {
                            SessionManager.addPendingTerm(instanceId, onUrl);
                            MAIN.post(() -> startInstance(appCtx, instanceId));
                        }
                    }, () -> MAIN.post(() -> onUrl.accept(null)));
                    if (queued) return;
                }
                SessionManager.addPendingTerm(instanceId, onUrl);
                startInstance(appCtx, instanceId);
            });
            return;
        }
        SessionManager.addPendingTerm(instanceId, onUrl);
        startInstance(ctx, instanceId);
    }

    public static void ensureInstanceRunning(Context ctx, String instanceId, Consumer<Boolean> onReady) {
        if (instance != null && SessionManager.isRunning(instanceId)) {
            MAIN.post(() -> onReady.accept(true));
            return;
        }
        SessionManager.addPendingStart(instanceId, onReady);
        startInstance(ctx, instanceId);
    }

    static void refreshLocale(Context ctx) {
        WakeLockController.refreshChannel(ctx);
        LinuxService svc = instance;
        if (svc != null) {
            MAIN.post(() -> {
                try {
                    if (instance == svc) {
                        svc.updateForegroundNotif();
                        svc.audioFocus.refreshLocale();
                    }
                } catch (Throwable ignored) {}
            });
        }
    }

    /* ---------------- Service Lifecycle & Command Queue ---------------- */

    @Override
    public void onCreate() {
        super.onCreate();
        audioFocus.attach(this, ACTION_RESTORE_AUDIO);
        worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "OronixSvcWorker");
            t.setDaemon(true);
            return t;
        });
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    /** Must be called on the main thread. Returns false without invoking onAbort if shutting down. */
    private boolean enqueueWorkerTask(Runnable task, Runnable onAbort) {
        ExecutorService exec = worker;
        if (destroyed || exec == null || exec.isShutdown()) return false;
        inFlightCommands++;
        CommandTask wrapped = new CommandTask(() -> {
            try {
                if (!destroyed && instance == this) task.run();
                else if (onAbort != null) onAbort.run();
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

    private void enqueueOrAbort(Runnable task, Runnable onAbort) {
        if (!enqueueWorkerTask(task, onAbort)) {
            if (onAbort != null) onAbort.run();
            maybeStopOrRefreshNotif();
        }
    }

    private void onCommandFinished() {
        if (inFlightCommands > 0) inFlightCommands--;
        maybeStopOrRefreshNotif();
    }

    private void maybeStopOrRefreshNotif() {
        if (destroyed || instance != this) return;
        if (SessionManager.runningCount() == 0) {
            if (inFlightCommands == 0 && latestStartId != 0) stopSelfResult(latestStartId);
        } else {
            updateForegroundNotif();
        }
    }

    private void syncRuntimeControllers() {
        wakeLocks.sync(this, SessionManager.runningCount() > 0);
        WakeLockController.syncTelemetrySampler(() -> instance, SessionManager::runningCount);
    }

    private void updateForegroundNotif() {
        WakeLockController.updateForegroundNotification(
            this, SessionManager.snapshotRunningLabels(), ACTION_STOP_ALL);
    }

    private SessionManager.InstanceSession startSessionFor(Instance inst) {
        SessionManager.InstanceSession sess =
            SessionManager.startInstance(this, inst, () -> !destroyed && instance == this);
        if (sess != null) syncRuntimeControllers();
        return sess;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        instance = this;
        latestStartId = startId;
        String action = intent != null ? intent.getAction() : ACTION_STOP_ALL;
        String instId = intent != null ? intent.getStringExtra(EXTRA_INSTANCE_ID) : null;

        if (ACTION_START.equals(action) || ACTION_RESTART.equals(action)
                || ACTION_LAUNCH_APP.equals(action) || ACTION_CAST_PROBE_START.equals(action)) {
            updateForegroundNotif();
        }

        if (ACTION_RESTORE_AUDIO.equals(action)) {
            audioFocus.onUserRestoreAudio();
            maybeStopOrRefreshNotif();
            return START_NOT_STICKY;
        }
        if (ACTION_CAST_PROBE_START.equals(action)) {
            int winId = intent != null ? intent.getIntExtra("win_id", -1) : -1;
            int width = intent != null ? intent.getIntExtra("width", CastProbeServer.DEFAULT_WIDTH) : CastProbeServer.DEFAULT_WIDTH;
            int height = intent != null ? intent.getIntExtra("height", CastProbeServer.DEFAULT_HEIGHT) : CastProbeServer.DEFAULT_HEIGHT;
            int fps = intent != null ? intent.getIntExtra("fps", CastProbeServer.DEFAULT_FPS) : CastProbeServer.DEFAULT_FPS;
            int bitrate = intent != null ? intent.getIntExtra("bitrate", CastProbeServer.DEFAULT_BITRATE) : CastProbeServer.DEFAULT_BITRATE;
            String codec = intent != null ? intent.getStringExtra("codec") : "avc";
            int port = intent != null ? intent.getIntExtra("port", CastProbeServer.DEFAULT_PORT) : CastProbeServer.DEFAULT_PORT;
            enqueueOrAbort(() -> CastProbeServer.start(this, winId, width, height, fps, bitrate, codec, port), null);
            return START_NOT_STICKY;
        }
        if (ACTION_CAST_PROBE_STOP.equals(action)) {
            enqueueOrAbort(CastProbeServer::stop, null);
            return START_NOT_STICKY;
        }
        if (ACTION_CAST_PROBE_STATUS.equals(action)) {
            enqueueOrAbort(CastProbeServer::logStatus, null);
            return START_NOT_STICKY;
        }
        if (ACTION_STOP_ALL.equals(action)) {
            enqueueOrAbort(() -> { CastProbeServer.stop(); SessionManager.stopAll(); syncRuntimeControllers(); }, null);
            return START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(action)) {
            if (instId == null || instId.isEmpty()) maybeStopOrRefreshNotif();
            else enqueueOrAbort(() -> { SessionManager.stopInstance(instId); syncRuntimeControllers(); }, null);
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(action)) {
            if (instId == null || instId.isEmpty()) {
                SessionManager.flushPendingStartFailed(instId);
                maybeStopOrRefreshNotif();
            } else {
                enqueueOrAbort(
                    () -> SessionManager.startAndFlushWaiters(this, instId, () -> !destroyed && instance == this, this::startSessionFor),
                    () -> SessionManager.flushPendingStartFailed(instId));
            }
            return START_NOT_STICKY;
        }
        if (ACTION_RESTART.equals(action)) {
            if (instId == null || instId.isEmpty()) {
                maybeStopOrRefreshNotif();
            } else {
                enqueueOrAbort(() -> {
                    SessionManager.stopInstance(instId);
                    syncRuntimeControllers();
                    if (destroyed || instance != this) return;
                    Instance inst = InstanceStore.find(this, instId);
                    if (inst != null) startSessionFor(inst);
                }, null);
            }
            return START_NOT_STICKY;
        }
        if (ACTION_LAUNCH_APP.equals(action)) {
            String appKey = intent != null ? intent.getStringExtra(EXTRA_APP_KEY) : null;
            int token = intent != null ? intent.getIntExtra(EXTRA_LAUNCH_TOKEN, 0) : 0;
            if (instId == null || instId.isEmpty() || appKey == null || appKey.isEmpty()) {
                AppProcessRunner.notifyLaunchError(token, I18n.t(S.svc_err_inst_not_found, instId != null ? instId : ""));
                maybeStopOrRefreshNotif();
            } else {
                enqueueOrAbort(
                    () -> AppProcessRunner.launchAppByKey(this, instId, appKey, token, this::startSessionFor),
                    () -> AppProcessRunner.notifyLaunchError(token, I18n.t(S.svc_err_inst_start_failed)));
            }
            return START_NOT_STICKY;
        }
        maybeStopOrRefreshNotif();
        return START_NOT_STICKY;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        PortalBridge.notifyThemeChanged(this, newConfig);
    }

    @Override
    public void onDestroy() {
        CastProbeServer.stop();
        List<SessionManager.InstanceSession> leftover = SessionManager.detachAllForDestroy(() -> {
            destroyed = true;
            if (instance == this) { instance = null; return true; }
            return false;
        });
        ExecutorService exec = worker;
        worker = null;
        if (exec != null) {
            for (Runnable r : exec.shutdownNow()) {
                if (r instanceof CommandTask) {
                    try { ((CommandTask) r).abort(); } catch (Throwable ignored) {}
                }
            }
        }
        SessionManager.closeLeftoverAsync(leftover);
        audioFocus.detach();
        wakeLocks.releaseAndClear();
        WakeLockController.syncTelemetrySampler(() -> instance, SessionManager::runningCount);
        SessionManager.notifyStateChanged();
        super.onDestroy();
    }
}
