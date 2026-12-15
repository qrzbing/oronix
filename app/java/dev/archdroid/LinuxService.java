package dev.archdroid;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.system.Os;
import android.util.Log;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class LinuxService extends Service {
    private static final String TAG = "ArchDroid";
    private static final String CHANNEL_ID = "archdroid_session";
    private static final int NOTIF_ID = 1001;
    static final String ACTION_START = "dev.archdroid.START";
    static final String ACTION_STOP = "dev.archdroid.STOP";
    static final String EXTRA_DISTRO_ID = "distro_id";
    static final String EXTRA_DISTRO_LABEL = "distro_label";
    static final String EXTRA_ROOTFS = "rootfs";
    static final String EXTRA_SHELL = "shell";

    interface StateListener {
        void onSessionState(boolean running, String distroId, String termUrl, String error);
    }

    private static volatile LinuxService instance;
    private static volatile StateListener listener;

    private int ptyFd = -1;
    private int childPid = -1;
    private String activeDistroId;
    private TermServer termServer;

    static void setListener(StateListener l) {
        listener = l;
        LinuxService s = instance;
        if (l != null && s != null && s.isRunning()) {
            l.onSessionState(true, s.activeDistroId, s.termServer.pageUrl(), null);
        }
    }

    static boolean isSessionRunning() {
        LinuxService s = instance;
        return s != null && s.isRunning();
    }

    static String activeUrl() {
        LinuxService s = instance;
        return (s != null && s.isRunning()) ? s.termServer.pageUrl() : null;
    }

    static String currentDistroId() {
        LinuxService s = instance;
        return (s != null && s.isRunning()) ? s.activeDistroId : null;
    }

    private boolean isRunning() {
        return ptyFd >= 0 && termServer != null;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            stopSession();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(intent.getAction())) {
            String distroId = intent.getStringExtra(EXTRA_DISTRO_ID);
            String label = intent.getStringExtra(EXTRA_DISTRO_LABEL);
            String rootfs = intent.getStringExtra(EXTRA_ROOTFS);
            String shell = intent.getStringExtra(EXTRA_SHELL);
            startForegroundNotif(label != null ? label : "Linux");
            startSession(distroId, rootfs, shell);
        }
        return START_NOT_STICKY;
    }

    private void startSession(String distroId, String rootfs, String shell) {
        stopSession();
        instance = this;
        try {
            File rootDir = new File(rootfs);
            Distro.syncRuntimeConfig(this, distroId, rootDir);
            List<String> binds = new ArrayList<>(Arrays.asList(Distro.getBinds(this)));
            File wlDir = new File(getCacheDir(), "wl");
            wlDir.mkdirs();
            try { Os.chmod(wlDir.getPath(), 0700); } catch (Throwable ignored) {}
            if (WaylandServer.start(this, new File(wlDir, "wayland-0").getAbsolutePath())) {
                new File(rootDir, "run/user/0").mkdirs();
                boolean hasRuntime = false;
                for (String b : binds) {
                    if (b.endsWith(":/run/user/0")) { hasRuntime = true; break; }
                }
                if (!hasRuntime && binds.size() < 16) binds.add(wlDir.getPath() + ":/run/user/0");
                File shim = new File(getApplicationInfo().nativeLibraryDir, "libzinkkopper.so");
                if (WaylandServer.isGpuAvailable() && Distro.isZinkEnabled(this)
                    && shim.isFile() && binds.size() < 16) {
                    binds.add(shim.getAbsolutePath() + ":" + Distro.ZINK_SHIM_GUEST);
                }
            }
            String lkernel = getApplicationInfo().nativeLibraryDir + "/liblkernel.so";
            int[] res = PtyBridge.spawn(lkernel, rootfs, shell, binds.toArray(new String[0]), 80, 24);
            if (res == null || res.length < 2 || res[0] < 0) {
                throw new RuntimeException("PtyBridge.spawn failed for " + lkernel);
            }
            ptyFd = res[0];
            childPid = res[1];
            activeDistroId = distroId;
            termServer = new TermServer(getAssets(), ptyFd);
            Log.i(TAG, "Started session pid=" + childPid + " url=" + termServer.pageUrl());
            notifyState(true, distroId, termServer.pageUrl(), null);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to start session", t);
            stopSession();
            notifyState(false, distroId, null, t.getMessage());
            stopSelf();
        }
    }

    private void stopSession() {
        TermServer ts = termServer;
        termServer = null;
        if (ts != null) ts.close();

        int pid = childPid;
        childPid = -1;
        if (pid > 0) PtyBridge.killGroup(pid);

        WaylandServer.stop();

        int fd = ptyFd;
        ptyFd = -1;
        if (fd >= 0) PtyBridge.closeFd(fd);

        String prev = activeDistroId;
        activeDistroId = null;
        notifyState(false, prev, null, null);
    }

    private static void notifyState(boolean running, String distroId, String url, String err) {
        StateListener l = listener;
        if (l != null) l.onSessionState(running, distroId, url, err);
    }

    private void startForegroundNotif(String label) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null && Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "Linux Session", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(
            this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Intent stopIntent = new Intent(this, LinuxService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(
            this, 1, stopIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Notification notif = new Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("ArchDroid running")
            .setContentText(label + " active (tap to return)")
            .setSmallIcon(android.R.drawable.sym_def_app_icon)
            .setContentIntent(openPi)
            .addAction(new Notification.Action.Builder(null, "Stop", stopPi).build())
            .setOngoing(true)
            .build();

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIF_ID, notif);
        }
    }

    @Override
    public void onDestroy() {
        stopSession();
        if (instance == this) instance = null;
        super.onDestroy();
    }
}
