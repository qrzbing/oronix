package today.honkai.lgd;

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
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.system.Os;
import android.util.Log;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

public final class LinuxService extends Service {
    private static final String TAG = "LGD";
    private static final String CHANNEL_ID = "lgd_session";
    private static final int NOTIF_ID = 1001;

    private static final String ACTION_START = "today.honkai.lgd.START_INSTANCE";
    private static final String ACTION_STOP = "today.honkai.lgd.STOP_INSTANCE";
    private static final String ACTION_RESTART = "today.honkai.lgd.RESTART_INSTANCE";
    private static final String ACTION_STOP_ALL = "today.honkai.lgd.STOP_ALL";
    private static final String ACTION_LAUNCH_APP = "today.honkai.lgd.LAUNCH_APP";
    private static final String EXTRA_INSTANCE_ID = "instance_id";
    private static final String EXTRA_APP_KEY = "app_key";
    private static final String EXTRA_LAUNCH_TOKEN = "launch_token";

    interface LaunchListener {
        void onAppExited(int token, int exitCode, String tail);
        void onLaunchError(int token, String error);
    }

    private static final class RunningApp {
        final int token;
        final int pid;
        final int pipeFd;
        final String name;
        final AtomicBoolean reaped = new AtomicBoolean(false);
        final StringBuilder tail = new StringBuilder();

        RunningApp(int token, int pid, int pipeFd, String name) {
            this.token = token;
            this.pid = pid;
            this.pipeFd = pipeFd;
            this.name = name;
        }
    }

    private static final class InstanceSession {
        final String id;
        final String label;
        final String rootfs;
        final String shell;
        final boolean fakeRoot;
        final String[] binds;
        final boolean waylandAcquired;
        final boolean pulseAcquired;
        final PortalBridge.Session portal;
        int ptyFd = -1;
        int ptyPid = -1;
        TermServer termServer;
        final List<RunningApp> apps = new ArrayList<>();

        InstanceSession(Instance inst, String[] binds, boolean waylandAcquired, boolean pulseAcquired,
                        PortalBridge.Session portal) {
            this.id = inst.id;
            this.label = inst.name;
            this.rootfs = inst.rootfsPath;
            this.shell = inst.shell;
            this.fakeRoot = inst.fakeRoot;
            this.binds = binds;
            this.waylandAcquired = waylandAcquired;
            this.pulseAcquired = pulseAcquired;
            this.portal = portal;
        }
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Map<String, InstanceSession> SESSIONS = new LinkedHashMap<>();
    private static final CopyOnWriteArrayList<Runnable> STATE_LISTENERS = new CopyOnWriteArrayList<>();
    private static final CopyOnWriteArrayList<LaunchListener> LAUNCH_LISTENERS = new CopyOnWriteArrayList<>();
    private static final Map<String, List<Consumer<String>>> PENDING_TERMS = new LinkedHashMap<>();
    private static final AtomicInteger TOKEN_GEN = new AtomicInteger(1);
    private static volatile LinuxService instance;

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
        synchronized (SESSIONS) {
            InstanceSession s = SESSIONS.get(instanceId);
            return s != null ? s.apps.size() : 0;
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
        if (token <= 0) return;
        RunningApp found = null;
        synchronized (SESSIONS) {
            for (InstanceSession s : SESSIONS.values()) {
                synchronized (s.apps) {
                    for (RunningApp ra : s.apps) {
                        if (ra.token == token) { found = ra; break; }
                    }
                }
                if (found != null) break;
            }
        }
        if (found != null) {
            RunningApp target = found;
            new Thread(() -> {
                boolean reapHere = target.reaped.compareAndSet(false, true);
                PtyBridge.killGroup(target.pid, reapHere);
            }, "CancelApp").start();
        }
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
        LinuxService svc = instance;
        if (svc != null && isRunning(instanceId)) {
            String url = svc.ensureTerminalInternal(instanceId);
            MAIN.post(() -> onUrl.accept(url));
            return;
        }
        synchronized (PENDING_TERMS) {
            PENDING_TERMS.computeIfAbsent(instanceId, k -> new ArrayList<>()).add(onUrl);
        }
        startInstance(ctx, instanceId);
    }

    private static void startFg(Context ctx, Intent i) {
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
        else ctx.startService(i);
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        instance = this;
        String action = intent != null ? intent.getAction() : ACTION_STOP_ALL;
        String instId = intent != null ? intent.getStringExtra(EXTRA_INSTANCE_ID) : null;

        if (ACTION_START.equals(action) || ACTION_RESTART.equals(action) || ACTION_LAUNCH_APP.equals(action)) {
            updateForegroundNotif();
        }

        if (ACTION_STOP_ALL.equals(action)) {
            stopAllInternal();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(action)) {
            stopInstanceInternal(instId);
            if (runningCount() == 0) stopSelf();
            else updateForegroundNotif();
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(action)) {
            Instance inst = InstanceStore.find(this, instId);
            if (inst == null) {
                flushPendingTerms(instId, null);
                if (runningCount() == 0) stopSelf();
                return START_NOT_STICKY;
            }
            if (startInstanceInternal(inst) != null) {
                flushPendingTerms(instId, ensureTerminalIfRequested(instId));
            } else {
                flushPendingTerms(instId, null);
            }
            if (runningCount() == 0) stopSelf();
            else updateForegroundNotif();
            return START_NOT_STICKY;
        }
        if (ACTION_RESTART.equals(action)) {
            stopInstanceInternal(instId);
            Instance inst = InstanceStore.find(this, instId);
            if (inst != null) startInstanceInternal(inst);
            if (runningCount() == 0) stopSelf();
            else updateForegroundNotif();
            return START_NOT_STICKY;
        }
        if (ACTION_LAUNCH_APP.equals(action)) {
            String appKey = intent.getStringExtra(EXTRA_APP_KEY);
            int token = intent.getIntExtra(EXTRA_LAUNCH_TOKEN, 0);
            handleLaunchApp(instId, appKey, token);
            if (runningCount() == 0) stopSelf();
            else updateForegroundNotif();
        }
        return START_NOT_STICKY;
    }

    private static boolean hasRuntimeBind(String[] binds) {
        for (String b : binds) {
            if (b.endsWith(":/run/user/0")) return true;
        }
        return false;
    }

    private String[] buildSessionBinds(Instance inst, File wlDir, File rtDir, boolean wlOk, boolean paOk) {
        List<String> binds = new ArrayList<>(Arrays.asList(inst.effectiveBinds(this)));
        if (rtDir != null) {
            new File(inst.rootfsDir(), "run/user/0").mkdirs();
            if (binds.size() < 16) binds.add(rtDir.getPath() + ":/run/user/0");
            if (wlOk && binds.size() < 16) binds.add(new File(wlDir, "wayland-0").getPath() + ":/run/user/0/wayland-0");
            if (paOk && binds.size() < 16) {
                binds.add(new File(wlDir, PulseServer.COOKIE_NAME).getPath() + ":/run/user/0/" + PulseServer.COOKIE_NAME);
            }
        }
        if (wlOk) {
            File shim = new File(getApplicationInfo().nativeLibraryDir, "libzinkkopper.so");
            if (WaylandServer.isGpuAvailable() && inst.effectiveZink(this)
                && shim.isFile() && binds.size() < 16) {
                binds.add(shim.getAbsolutePath() + ":" + Distro.ZINK_SHIM_GUEST);
            }
        }
        return binds.toArray(new String[0]);
    }

    private InstanceSession startInstanceInternal(Instance inst) {
        synchronized (SESSIONS) {
            InstanceSession existing = SESSIONS.get(inst.id);
            if (existing != null) return existing;
        }
        try {
            File rootDir = inst.rootfsDir();
            if (!rootDir.isDirectory()) throw new IllegalStateException("实例根目录不存在");
            Distro.syncRuntimeConfig(this, inst);
            File wlDir = new File(getCacheDir(), "wl");
            wlDir.mkdirs();
            try { Os.chmod(wlDir.getPath(), 0700); } catch (Throwable ignored) {}
            boolean wlOk = WaylandServer.acquire(this, new File(wlDir, "wayland-0").getAbsolutePath());
            boolean paOk = wlOk && PulseServer.acquire(wlDir) > 0;
            File rtDir = null;
            if (!hasRuntimeBind(inst.effectiveBinds(this))) {
                String safeId = InstanceStore.sanitizeId(inst.id);
                if (safeId.isEmpty()) safeId = Integer.toHexString(inst.id.hashCode());
                rtDir = new File(new File(getCacheDir(), "rt"), safeId);
                rtDir.mkdirs();
                try { Os.chmod(rtDir.getPath(), 0700); } catch (Throwable ignored) {}
            }
            String[] binds = buildSessionBinds(inst, wlDir, rtDir, wlOk, paOk);
            String lkernel = getApplicationInfo().nativeLibraryDir + "/liblkernel.so";
            PortalBridge.Session portal = (rtDir != null && hasRuntimeBind(binds))
                ? PortalBridge.start(this, inst, lkernel, rtDir, binds) : null;
            boolean portalOk = portal != null && portal.awaitReady(1000);
            InstanceSession sess = new InstanceSession(inst, binds, wlOk, paOk, portal);
            synchronized (SESSIONS) {
                SESSIONS.put(inst.id, sess);
            }
            Log.i(TAG, "Started instance " + inst.id + " wl=" + wlOk + " pa=" + paOk + " portal=" + portalOk);
            AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, "instance",
                "实例已启动 · " + inst.name + " (" + (wlOk ? "Wayland 就绪" : "无 Wayland")
                + (paOk ? " · 音频就绪" : "") + (portalOk ? " · Portal 就绪" : "") + ")");
            notifyStateChanged();
            return sess;
        } catch (Throwable t) {
            Log.e(TAG, "Failed to start instance " + inst.id, t);
            AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, "instance",
                "实例启动失败: " + t.getMessage());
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
        AppLogStore.append(instId, AppLogStore.CAT_EVENT, "instance", "实例已关机 · " + sess.label);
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
            AppLogStore.append(s.id, AppLogStore.CAT_EVENT, "instance", "实例已关机 · " + s.label);
        }
        notifyStateChanged();
    }

    private void closeSessionResources(InstanceSession sess) {
        TermServer ts = sess.termServer;
        sess.termServer = null;
        if (ts != null) ts.close();

        int ptyPid = sess.ptyPid;
        sess.ptyPid = -1;
        if (ptyPid > 0) PtyBridge.killGroup(ptyPid, true);

        int ptyFd = sess.ptyFd;
        sess.ptyFd = -1;
        if (ptyFd >= 0) PtyBridge.closeFd(ptyFd);

        List<RunningApp> appsCopy;
        synchronized (sess.apps) {
            appsCopy = new ArrayList<>(sess.apps);
            sess.apps.clear();
        }
        for (RunningApp ra : appsCopy) {
            boolean reapHere = ra.reaped.compareAndSet(false, true);
            PtyBridge.killGroup(ra.pid, reapHere);
        }
        if (sess.portal != null) sess.portal.close();
        if (sess.pulseAcquired) PulseServer.release();
        if (sess.waylandAcquired) WaylandServer.release();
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

    private synchronized String ensureTerminalInternal(String instId) {
        InstanceSession sess;
        synchronized (SESSIONS) { sess = SESSIONS.get(instId); }
        if (sess == null) return null;
        if (sess.termServer != null && sess.termServer.isRunning() && sess.ptyFd >= 0) {
            return sess.termServer.pageUrl();
        }
        try {
            if (sess.termServer != null) { sess.termServer.close(); sess.termServer = null; }
            if (sess.ptyPid > 0) { PtyBridge.killGroup(sess.ptyPid, true); sess.ptyPid = -1; }
            if (sess.ptyFd >= 0) { PtyBridge.closeFd(sess.ptyFd); sess.ptyFd = -1; }

            String lkernel = getApplicationInfo().nativeLibraryDir + "/liblkernel.so";
            int[] res = PtyBridge.spawn(lkernel, sess.rootfs, sess.shell, null, sess.binds, sess.fakeRoot, 80, 24);
            if (res == null || res.length < 2 || res[0] < 0) return null;
            sess.ptyFd = res[0];
            sess.ptyPid = res[1];
            TermServer ts = new TermServer(getAssets(), sess.ptyFd);
            ts.setOnExit(() -> {
                synchronized (LinuxService.this) {
                    if (sess.termServer == ts) {
                        ts.close();
                        sess.termServer = null;
                        int pid = sess.ptyPid; sess.ptyPid = -1;
                        if (pid > 0) PtyBridge.waitPid(pid);
                        int fd = sess.ptyFd; sess.ptyFd = -1;
                        if (fd >= 0) PtyBridge.closeFd(fd);
                    }
                }
            });
            sess.termServer = ts;
            AppLogStore.append(instId, AppLogStore.CAT_EVENT, "terminal", "已打开终端会话 (pid=" + sess.ptyPid + ")");
            return ts.pageUrl();
        } catch (Throwable t) {
            Log.e(TAG, "ensureTerminal failed", t);
            AppLogStore.append(instId, AppLogStore.CAT_EVENT, "terminal", "终端启动失败: " + t.getMessage());
            return null;
        }
    }

    /** Returns a dedicated session's binds for launching a one-off Terminal=true app. */
    static String[] sessionBinds(String instanceId) {
        synchronized (SESSIONS) {
            InstanceSession s = SESSIONS.get(instanceId);
            return s != null ? s.binds.clone() : null;
        }
    }

    private void handleLaunchApp(String instId, String appKey, int token) {
        Instance inst = InstanceStore.find(this, instId);
        if (inst == null) {
            notifyLaunchError(token, "找不到实例: " + instId);
            return;
        }
        AppCatalog.LinuxApp app = AppCatalog.findApp(inst, appKey);
        if (app == null) {
            notifyLaunchError(token, "找不到应用: " + appKey);
            return;
        }
        InstanceSession sess = startInstanceInternal(inst);
        if (sess == null) {
            notifyLaunchError(token, "实例启动失败，请检查日志");
            return;
        }

        String script = AppCatalog.buildLaunchScript(this, inst, app);
        Bitmap icon = AppCatalog.getCachedIcon(this, inst, app);
        if (icon == null) icon = AppCatalog.makeMonogram(app.name, 128);
        WaylandServer.registerPendingLaunch(inst.id, app.wmClass, app.execBase, app.name, icon);

        String lkernel = getApplicationInfo().nativeLibraryDir + "/liblkernel.so";
        String tag = !app.execBase.isEmpty() ? app.execBase : app.name;
        AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, tag, "启动应用: " + app.name + " (" + app.execClean + ")");
        AppLogStore.append(inst.id, AppLogStore.CAT_APP, tag, "$ " + app.execClean);

        int[] pair = PtyBridge.spawnPipe(lkernel, sess.rootfs, sess.shell, script, sess.binds, sess.fakeRoot);
        if (pair == null || pair.length < 2 || pair[0] < 0) {
            notifyLaunchError(token, "创建客体进程失败");
            return;
        }

        RunningApp ra = new RunningApp(token, pair[1], pair[0], app.name);
        synchronized (sess.apps) { sess.apps.add(ra); }
        notifyStateChanged();

        Thread reader = new Thread(() -> {
            byte[] buf = new byte[4096];
            StringBuilder lineBuf = new StringBuilder();
            int n;
            while ((n = PtyBridge.readFd(ra.pipeFd, buf)) > 0) {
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
            int rc = ra.reaped.compareAndSet(false, true) ? PtyBridge.waitPid(ra.pid) : 0;
            synchronized (sess.apps) { sess.apps.remove(ra); }
            AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, tag,
                "应用退出: " + app.name + " (code=" + rc + ")");
            String tailSnap;
            synchronized (ra.tail) { tailSnap = ra.tail.toString().trim(); }
            for (LaunchListener l : LAUNCH_LISTENERS) {
                MAIN.post(() -> { try { l.onAppExited(token, rc, tailSnap); } catch (Throwable ignored) {} });
            }
            notifyStateChanged();
        }, "AppLog-" + tag);
        reader.setDaemon(true);
        reader.start();
    }

    private static void notifyLaunchError(int token, String err) {
        AppLogStore.append("", AppLogStore.CAT_EVENT, "launch", "启动失败: " + err);
        for (LaunchListener l : LAUNCH_LISTENERS) {
            MAIN.post(() -> { try { l.onLaunchError(token, err); } catch (Throwable ignored) {} });
        }
    }

    private static void notifyStateChanged() {
        for (Runnable r : STATE_LISTENERS) {
            MAIN.post(() -> { try { r.run(); } catch (Throwable ignored) {} });
        }
    }

    private void updateForegroundNotif() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null && Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(
                CHANNEL_ID, "Linux 实例服务", NotificationManager.IMPORTANCE_LOW));
        }
        String text;
        synchronized (SESSIONS) {
            if (SESSIONS.isEmpty()) {
                text = "正在准备 Linux 实例...";
            } else if (SESSIONS.size() == 1) {
                text = SESSIONS.values().iterator().next().label + " 运行中";
            } else {
                StringBuilder sb = new StringBuilder();
                sb.append(SESSIONS.size()).append(" 个实例运行中 · ");
                int idx = 0;
                for (InstanceSession s : SESSIONS.values()) {
                    if (idx++ > 0) sb.append(", ");
                    sb.append(s.label);
                }
                text = sb.toString();
            }
        }
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(
            this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Intent stopIntent = new Intent(this, LinuxService.class);
        stopIntent.setAction(ACTION_STOP_ALL);
        PendingIntent stopPi = PendingIntent.getService(
            this, 1, stopIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Notification notif = new Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("LGD 运行中")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_terminal)
            .setContentIntent(openPi)
            .addAction(new Notification.Action.Builder(null, "全部停止", stopPi).build())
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
        stopAllInternal();
        if (instance == this) instance = null;
        super.onDestroy();
    }
}
