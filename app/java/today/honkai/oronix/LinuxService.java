package today.honkai.oronix;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;
import java.io.File;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.platform.AppProcessRunner;
import today.honkai.oronix.platform.AudioFocusController;
import today.honkai.oronix.platform.AudioFocusLogic;
import today.honkai.oronix.platform.CastServer;
import today.honkai.oronix.platform.ProcInstanceMapper;
import today.honkai.oronix.platform.SessionManager;
import today.honkai.oronix.platform.TerminalSessionManager;
import today.honkai.oronix.platform.WakeLockController;
import today.honkai.oronix.portal.PortalBridge;
import today.honkai.oronix.ui.SettingsSectionActivity;
import today.honkai.oronix.usb.UsbBridgeClient;
import today.honkai.oronix.usb.UsbServer;
import today.honkai.oronix.usb.UsbStorageManager;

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
    private static final String ACTION_DISABLE_MIC = "today.honkai.oronix.DISABLE_MIC";
    private static final String ACTION_DISABLE_USB = "today.honkai.oronix.DISABLE_USB";
    private static final String ACTION_CAST_START = "today.honkai.oronix.CAST_START";
    private static final String ACTION_CAST_STOP = "today.honkai.oronix.CAST_STOP";
    private static final int NOTIF_ID_CAST = 1003;
    private static final int REQ_CAST_OPEN = 3;
    private static final int REQ_CAST_STOP = 4;
    private static final String EXTRA_INSTANCE_ID = "instance_id";
    private static final String EXTRA_APP_KEY = "app_key";
    private static final String EXTRA_LAUNCH_TOKEN = "launch_token";
    private static final String EXTRA_ALLOW_LAN_HTTP = "allow_lan_http";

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
    private static volatile boolean micFgsDeferred;

    private final WakeLockController wakeLocks = new WakeLockController();
    private final AudioFocusController audioFocus = new AudioFocusController();
    private final Runnable castStatusListener = this::onCastStatusChanged;
    private final PulseServer.ActiveStreamsListener recordStreamsListener = this::onRecordStreamsChanged;
    private final UsbServer.StatusListener usbStatusListener = this::onUsbStatusChanged;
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
    public static SessionManager.LaunchParams sessionLaunchParams(String instanceId) { return SessionManager.getLaunchParams(instanceId); }
    public static List<String> runningInstanceIds() { return SessionManager.snapshotRunningInstanceIds(); }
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
    static void onBeforeWaylandRestart() { if (instance != null) SessionManager.onBeforeWaylandRestart(); }
    static void onWaylandRestarted() { if (instance != null) SessionManager.onWaylandRestarted(); }

    public static void syncAudioFocusPolicy() {
        LinuxService svc = instance;
        if (svc != null) svc.audioFocus.onPolicyChanged();
    }

    public static boolean isMicFgsDeferred() {
        return micFgsDeferred;
    }

    public static void syncMicPolicy(Context ctx) {
        Context app = ctx != null ? ctx.getApplicationContext() : instance;
        if (app == null) return;
        boolean wantMic = PrefsStore.isMicEffectivelyEnabled(app);
        int preset = AudioFocusLogic.micPresetNativeCode(PrefsStore.getMicPreset(app));
        LinuxService svc = instance;

        if (!wantMic) {
            /* Disable PulseAudio mic FIRST so AAudio capture stops immediately before demoting FGS. */
            micFgsDeferred = false;
            PulseServer.setMicConfig(false, preset);
            if (svc != null && !svc.destroyed) {
                Runnable demote = () -> {
                    try {
                        if (instance == svc && !svc.destroyed
                                && (SessionManager.runningCount() > 0 || svc.inFlightCommands > 0)) {
                            svc.updateForegroundNotif(false);
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "Failed to demote microphone FGS: " + t.getMessage());
                    }
                };
                if (Looper.myLooper() == Looper.getMainLooper()) demote.run();
                else MAIN.post(demote);
            }
            return;
        }

        if (svc == null || svc.destroyed) {
            micFgsDeferred = false;
            PulseServer.setMicConfig(true, preset);
            return;
        }

        /* Promote FGS BEFORE exposing oronix-source so clients never open AAudio ahead of FGS. */
        Runnable promote = () -> {
            try {
                if (instance != svc || svc.destroyed) return;
                boolean micOk = true;
                if (SessionManager.runningCount() > 0 || svc.inFlightCommands > 0) {
                    micOk = svc.updateForegroundNotif(false);
                }
                micFgsDeferred = !micOk;
                PulseServer.setMicConfig(micOk, preset);
            } catch (Throwable t) {
                Log.w(TAG, "Failed to promote microphone FGS: " + t.getMessage());
                micFgsDeferred = true;
                PulseServer.setMicConfig(false, preset);
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) promote.run();
        else MAIN.post(promote);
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
                if (instance == svc && SessionManager.runningCount() > 0) svc.updateForegroundNotif(false);
            } catch (Throwable t) {
                Log.w(TAG, "syncWakeLockState notif update failed: " + t.getMessage());
            }
        });
        SessionManager.notifyStateChanged();
    }

    public static void syncUsbNotifState() {
        LinuxService svc = instance;
        if (svc != null && !svc.destroyed) {
            svc.onUsbStatusChanged();
        }
    }

    public static void disableUsbNow(Context ctx) {
        Context app = ctx != null ? ctx.getApplicationContext() : instance;
        if (app == null) return;
        PrefsStore.setUsbBridgeEnabled(app, false);
        UsbBridgeClient.getInstance().onConfigChanged(app);
        UsbServer.disconnectAllSessions();
        UsbStorageManager.disconnectAllSessions();
        SessionManager.syncUsbSdlHidMarkerAll(app);
        AppLogStore.append("", AppLogStore.CAT_EVENT, "UsbServer",
            "USB Bridge disconnected via notification kill-switch");
        syncUsbNotifState();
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
    public static void startCast(Context ctx) { dispatchAction(ctx, ACTION_CAST_START, null, true); }
    public static void stopCast(Context ctx) {
        if (instance != null) dispatchAction(ctx, ACTION_CAST_STOP, null, false);
        else CastServer.stop();
    }

    public static void launchApp(Context ctx, String instanceId, String appKey, int token) {
        Intent i = new Intent(ctx, LinuxService.class)
            .setAction(ACTION_LAUNCH_APP)
            .putExtra(EXTRA_INSTANCE_ID, instanceId)
            .putExtra(EXTRA_APP_KEY, appKey)
            .putExtra(EXTRA_LAUNCH_TOKEN, token);
        ctx.startForegroundService(i);
    }

    /**
     * Launches a visible GUI app on {@code OronixSvcWorker} ONLY if {@code instId} is already
     * running (never cold-starts the instance or forces an uncached catalog rescan).
     */
    public static boolean launchAppIfRunning(Context ctx, String instId, String appKey) {
        if (ctx == null || instId == null || instId.isEmpty() || appKey == null || appKey.isEmpty()) {
            return false;
        }
        LinuxService svc = instance;
        if (svc == null || svc.destroyed || SessionManager.getRunningSession(instId) == null) {
            return false;
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return svc.enqueueWorkerTask(() -> {
                SessionManager.InstanceSession sess = SessionManager.getRunningSession(instId);
                if (sess == null) return;
                Instance inst = InstanceStore.find(svc, instId);
                AppCatalog.LinuxApp app = AppCatalog.findAppNoRescan(inst, appKey);
                if (inst == null || app == null || app.terminal || app.desktopWm || !AppCatalog.isVisible(inst, app)) return;
                AppProcessRunner.launchApp(svc, sess, inst, app, AppProcessRunner.nextLaunchToken());
            }, null);
        }
        CountDownLatch latch = new CountDownLatch(1);
        AtomicBoolean done = new AtomicBoolean(false);
        AtomicBoolean ok = new AtomicBoolean(false);
        MAIN.post(() -> {
            LinuxService cur = instance;
            if (cur == null || cur.destroyed) {
                latch.countDown();
                return;
            }
            boolean queued = cur.enqueueWorkerTask(() -> {
                SessionManager.InstanceSession sess = SessionManager.getRunningSession(instId);
                if (sess == null) {
                    latch.countDown();
                    return;
                }
                Instance inst = InstanceStore.find(cur, instId);
                AppCatalog.LinuxApp app = AppCatalog.findAppNoRescan(inst, appKey);
                if (inst == null || app == null || app.terminal || app.desktopWm || !AppCatalog.isVisible(inst, app)) {
                    latch.countDown();
                    return;
                }
                if (!done.compareAndSet(false, true)) {
                    latch.countDown();
                    return;
                }
                ok.set(true);
                latch.countDown();
                AppProcessRunner.launchApp(cur, sess, inst, app, AppProcessRunner.nextLaunchToken());
            }, latch::countDown);
            if (!queued) latch.countDown();
        });
        try {
            latch.await(2500L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        done.compareAndSet(false, true);
        return ok.get();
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
                        svc.updateForegroundNotif(false);
                        svc.audioFocus.refreshLocale();
                        svc.syncCastNotification();
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "refreshLocale failed: " + t.getMessage());
                }
            });
        }
    }

    /* ---------------- Service Lifecycle & Command Queue ---------------- */

    @Override
    public void onCreate() {
        super.onCreate();
        audioFocus.attach(this, ACTION_RESTORE_AUDIO);
        PulseServer.addActiveRecordStreamsListener(recordStreamsListener);
        UsbServer.addStatusListener(usbStatusListener);
        syncMicPolicy(this);
        CastServer.addStatusListener(castStatusListener);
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
            updateForegroundNotif(false);
        }
    }

    private void syncRuntimeControllers() {
        wakeLocks.sync(this, SessionManager.runningCount() > 0);
        WakeLockController.syncTelemetrySampler(() -> instance, SessionManager::runningCount);
    }

    private boolean updateForegroundNotif(boolean forceStartForeground) {
        boolean wantMic = PrefsStore.isMicEffectivelyEnabled(this);
        boolean recording = wantMic && PulseServer.hasActiveRecordStreams();
        boolean showUsb = PrefsStore.isUsbBridgeEnabled(this)
            && SessionManager.runningCount() > 0
            && UsbServer.activeInstanceCount() > 0;
        int usbAuthCount = showUsb ? UsbServer.authorizedDeviceCount() : 0;
        boolean micOk = WakeLockController.updateForegroundNotification(
            this, SessionManager.snapshotRunningLabels(), ACTION_STOP_ALL,
            ACTION_DISABLE_MIC, wantMic, recording,
            ACTION_DISABLE_USB, showUsb, usbAuthCount, forceStartForeground);
        if (wantMic && !micOk) {
            micFgsDeferred = true;
            PulseServer.setMicConfig(false, AudioFocusLogic.micPresetNativeCode(PrefsStore.getMicPreset(this)));
        }
        return micOk;
    }

    private void onRecordStreamsChanged(boolean active) {
        MAIN.post(() -> {
            try {
                if (instance == this && !destroyed && SessionManager.runningCount() > 0) {
                    updateForegroundNotif(false);
                }
            } catch (Throwable t) {
                Log.w(TAG, "onRecordStreamsChanged notif update failed: " + t.getMessage());
            }
        });
    }

    private void onUsbStatusChanged() {
        MAIN.post(() -> {
            try {
                if (instance == this && !destroyed && SessionManager.runningCount() > 0) {
                    updateForegroundNotif(false);
                }
            } catch (Throwable t) {
                Log.w(TAG, "onUsbStatusChanged notif update failed: " + t.getMessage());
            }
        });
    }

    private void onCastStatusChanged() {
        if (destroyed || instance != this) return;
        syncCastNotification();
        PortalBridge.syncFileChooserPolicy(this);
    }

    private void syncCastNotification() {
        if (destroyed || instance != this) return;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (!CastServer.isRunning()) {
                nm.cancel(NOTIF_ID_CAST);
                return;
            }
            WakeLockController.refreshChannel(this);
            Intent openIntent = SettingsSectionActivity.intent(this, SettingsSectionActivity.SECTION_AQUICAST);
            openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent openPi = PendingIntent.getActivity(
                this, REQ_CAST_OPEN, openIntent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            Intent stopIntent = new Intent(this, LinuxService.class).setAction(ACTION_CAST_STOP);
            PendingIntent stopPi = PendingIntent.getService(
                this, REQ_CAST_STOP, stopIntent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            int port = CastServer.activePort();
            boolean lan = CastServer.isLanHttpActive();
            int clientCount = CastServer.connectedClientCount();
            boolean connected = clientCount > 0;
            String peer = CastServer.connectedPeerAddress();
            String lanIp = CastServer.cachedLanIp();
            String lanHost = !lanIp.isEmpty() ? lanIp : "0.0.0.0";
            String body;
            if (connected) {
                String peerDisplay = !peer.isEmpty() ? peer : lanHost;
                if (clientCount > 1) {
                    if (lan) {
                        body = I18n.t(S.svc_notif_cast_connected_remote_multi, clientCount, peerDisplay, port);
                    } else if (!peer.isEmpty() && CastServer.isRemoteClientConnected()) {
                        body = I18n.t(S.svc_notif_cast_connected_peer_multi, clientCount, peer, port);
                    } else {
                        body = I18n.t(S.svc_notif_cast_connected_multi, port, clientCount);
                    }
                } else {
                    if (lan) {
                        body = I18n.t(S.svc_notif_cast_connected_remote, peerDisplay, port);
                    } else if (!peer.isEmpty() && CastServer.isRemoteClientConnected()) {
                        body = I18n.t(S.svc_notif_cast_connected_peer, peer, port);
                    } else {
                        body = I18n.t(S.svc_notif_cast_connected, port);
                    }
                }
            } else if (lan) {
                body = I18n.t(S.svc_notif_cast_listening_lan, lanHost, port);
            } else {
                body = I18n.t(S.svc_notif_cast_listening, port);
            }
            Notification notif = new Notification.Builder(this, WakeLockController.CHANNEL_ID)
                .setContentTitle(I18n.t(S.svc_notif_cast_title))
                .setContentText(body)
                .setSmallIcon(R.drawable.ic_display)
                .setContentIntent(openPi)
                .addAction(new Notification.Action.Builder(null, I18n.t(S.svc_notif_cast_stop), stopPi).build())
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build();
            nm.notify(NOTIF_ID_CAST, notif);
        } catch (Throwable t) {
            Log.w(TAG, "syncCastNotification failed: " + t.getMessage());
        }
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
                || ACTION_LAUNCH_APP.equals(action) || ACTION_CAST_START.equals(action)) {
            boolean micOk = updateForegroundNotif(true);
            boolean wantMic = PrefsStore.isMicEffectivelyEnabled(this);
            micFgsDeferred = wantMic && !micOk;
            PulseServer.setMicConfig(wantMic && micOk,
                AudioFocusLogic.micPresetNativeCode(PrefsStore.getMicPreset(this)));
        }

        if (ACTION_DISABLE_MIC.equals(action)) {
            PrefsStore.setMicEnabled(this, false);
            Toast.makeText(this, I18n.t(S.svc_notif_mic_disabled_toast), Toast.LENGTH_SHORT).show();
            maybeStopOrRefreshNotif();
            return START_NOT_STICKY;
        }
        if (ACTION_DISABLE_USB.equals(action)) {
            disableUsbNow(this);
            Toast.makeText(this, I18n.t(S.svc_notif_usb_disabled_toast), Toast.LENGTH_SHORT).show();
            maybeStopOrRefreshNotif();
            return START_NOT_STICKY;
        }
        if (ACTION_RESTORE_AUDIO.equals(action)) {
            audioFocus.onUserRestoreAudio();
            maybeStopOrRefreshNotif();
            return START_NOT_STICKY;
        }
        if (ACTION_CAST_START.equals(action)) {
            boolean hasLanExtra = intent != null && intent.hasExtra(EXTRA_ALLOW_LAN_HTTP);
            boolean allowLan = hasLanExtra && intent.getBooleanExtra(EXTRA_ALLOW_LAN_HTTP, false);
            enqueueOrAbort(() -> {
                if (hasLanExtra) CastServer.start(this, allowLan);
                else CastServer.start(this);
            }, null);
            return START_NOT_STICKY;
        }
        if (ACTION_CAST_STOP.equals(action)) {
            enqueueOrAbort(CastServer::stop, null);
            return START_NOT_STICKY;
        }
        if (ACTION_STOP_ALL.equals(action)) {
            enqueueOrAbort(() -> { CastServer.stop(); SessionManager.stopAll(); syncRuntimeControllers(); }, null);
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
        PulseServer.removeActiveRecordStreamsListener(recordStreamsListener);
        UsbServer.removeStatusListener(usbStatusListener);
        CastServer.removeStatusListener(castStatusListener);
        CastServer.stop();
        micFgsDeferred = false;
        WakeLockController.resetForegroundState();
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID_CAST);
        } catch (Throwable ignored) {}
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
