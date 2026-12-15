package dev.archdroid;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.SparseArray;
import android.view.Display;
import android.view.Surface;
import android.view.WindowManager;
import java.lang.ref.WeakReference;

/**
 * Rootless Wayland bridge coordinating libwlbridge.so with one WaylandActivity per xdg_toplevel.
 */
final class WaylandServer {
    private static final String TAG = "ArchDroidWL";
    private static final String BAL_CHANNEL_ID = "archdroid_wl_win";
    private static final int BAL_NOTIF_BASE = 2000;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final SparseArray<WindowEntry> WINDOWS = new SparseArray<>();

    private static Context appCtx;
    private static WeakReference<Activity> foregroundRef = new WeakReference<>(null);
    private static volatile int dispScale120 = 120;
    private static volatile float targetRefreshHz = 60f;
    private static volatile int preferredModeId = 0;
    private static volatile boolean started = false;

    static {
        System.loadLibrary("wlbridge");
    }

    static final class WindowEntry {
        final int winId;
        String title;
        WaylandActivity activity;
        boolean vsyncPending;
        boolean pendingBal;

        WindowEntry(int winId, String title) {
            this.winId = winId;
            this.title = title;
        }
    }

    static int scale120FromDensity(float density) {
        return Math.max(120, Math.round(density * 120f));
    }

    static float targetRefreshHz() {
        return targetRefreshHz;
    }

    static int preferredModeId() {
        return preferredModeId;
    }

    static boolean isGpuAvailable() {
        return started && (nativeGpuStatus() & 1) != 0;
    }

    static String gpuStatusLabel() {
        if (!started) return "idle (start session to probe)";
        int f = nativeGpuStatus();
        if ((f & 1) == 0) return "wl_shm only (no Turnip ICD in APK)";
        return "Turnip dmabuf (" + ((f & 2) != 0 ? "UBWC" : "linear")
            + ", " + ((f & 4) != 0 ? "async sync_fd" : "sync fence") + ")";
    }

    static void setForeground(Activity a, boolean resumed) {
        MAIN.post(() -> {
            Activity cur = foregroundRef.get();
            if (resumed) {
                foregroundRef = new WeakReference<>(a);
                for (int i = 0; i < WINDOWS.size(); i++) {
                    WindowEntry e = WINDOWS.valueAt(i);
                    if (e.pendingBal && e.activity == null) {
                        e.pendingBal = false;
                        launchWindow(a, e);
                    }
                }
            } else if (cur == a) {
                foregroundRef = new WeakReference<>(null);
            }
        });
    }

    @SuppressWarnings("deprecation")
    static boolean start(Context ctx, String socketPath) {
        appCtx = ctx.getApplicationContext();
        WindowManager wm = (WindowManager) appCtx.getSystemService(Context.WINDOW_SERVICE);
        DisplayMetrics dm = new DisplayMetrics();
        int w = 1920, h = 1080, modeId = 0;
        float bestHz = 60f;
        if (wm != null) {
            Display d = wm.getDefaultDisplay();
            if (d != null) {
                d.getRealMetrics(dm);
                w = dm.widthPixels;
                h = dm.heightPixels;
                float hz = d.getRefreshRate();
                if (hz >= 24f && hz <= 480f) bestHz = hz;
                /* Prefer the highest refresh mode at the current physical resolution (e.g. 120/144 Hz) */
                Display.Mode cur = d.getMode();
                if (cur != null) {
                    int pw = cur.getPhysicalWidth(), ph = cur.getPhysicalHeight();
                    for (Display.Mode m : d.getSupportedModes()) {
                        if (m.getPhysicalWidth() == pw && m.getPhysicalHeight() == ph
                            && m.getRefreshRate() > bestHz + 0.5f && m.getRefreshRate() <= 240.5f) {
                            bestHz = m.getRefreshRate();
                            modeId = m.getModeId();
                        }
                    }
                    if (modeId == 0) modeId = cur.getModeId();
                }
            }
        }
        if (dm.density <= 0f) dm = appCtx.getResources().getDisplayMetrics();
        int s120 = scale120FromDensity(dm.density);
        int refreshMhz = Math.round(bestHz * 1000f);
        int mmW = dm.xdpi > 0f ? Math.round(w * 25.4f / dm.xdpi) : Math.round(w * 25.4f / (dm.density * 160f));
        int mmH = dm.ydpi > 0f ? Math.round(h * 25.4f / dm.ydpi) : Math.round(h * 25.4f / (dm.density * 160f));
        dispScale120 = s120;
        targetRefreshHz = bestHz;
        preferredModeId = modeId;
        started = nativeStart(socketPath, w, h, mmW, mmH, s120, refreshMhz);
        return started;
    }

    static void stop() {
        if (!started) return;
        started = false;
        nativeStop();
        MAIN.post(() -> {
            for (int i = 0; i < WINDOWS.size(); i++) {
                WindowEntry e = WINDOWS.valueAt(i);
                cancelBalNotif(e.winId);
                if (e.activity != null) e.activity.closeFromServer();
            }
            WINDOWS.clear();
        });
    }

    static String registerActivity(int winId, WaylandActivity act) {
        WindowEntry e = WINDOWS.get(winId);
        if (e == null) return null;
        e.activity = act;
        e.pendingBal = false;
        cancelBalNotif(winId);
        if (e.vsyncPending) {
            e.vsyncPending = false;
            act.scheduleVsync();
        }
        return e.title;
    }

    static void unregisterActivity(int winId, WaylandActivity act) {
        WindowEntry e = WINDOWS.get(winId);
        if (e != null && e.activity == act) e.activity = null;
    }

    static void attachSurface(int winId, Surface surface, int w, int h, float density) {
        int s120 = density > 0f ? scale120FromDensity(density) : dispScale120;
        nativeAttachSurface(winId, surface, w, h, s120);
    }

    static void detachSurface(int winId) {
        nativeDetachSurface(winId);
    }

    static void setFocus(int winId, boolean focused) {
        nativeSetFocus(winId, focused);
    }

    static void requestClose(int winId) {
        nativeRequestClose(winId);
    }

    static void onVsync(int winId, int timeMs) {
        nativeVsync(winId, timeMs);
    }

    static void pointer(int winId, int kind, int timeMs, float x, float y, int arg) {
        nativePointer(winId, kind, timeMs, x, y, arg);
    }

    static void touch(int winId, int kind, int timeMs, int pid, float x, float y) {
        nativeTouch(winId, kind, timeMs, pid, x, y);
    }

    static void key(int winId, int timeMs, int evdevKey, int state, int modsDepressed, int modsLocked) {
        nativeKey(winId, timeMs, evdevKey, state, modsDepressed, modsLocked);
    }

    /* --- Called from native libwlbridge.so --- */

    private static Intent buildWindowIntent(Context ctx, int winId) {
        Intent intent = new Intent(ctx, WaylandActivity.class);
        intent.setData(Uri.parse("archdroid-wl://win/" + winId));
        intent.putExtra(WaylandActivity.EXTRA_WIN_ID, winId);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
        return intent;
    }

    private static void launchWindow(Activity fg, WindowEntry e) {
        Context ctx = appCtx;
        if (ctx == null) return;
        Intent intent = buildWindowIntent(ctx, e.winId);
        try {
            fg.startActivity(intent);
            Log.i(TAG, "Opened window id=" + e.winId + " title=" + e.title);
        } catch (Throwable t) {
            Log.w(TAG, "Failed to launch WaylandActivity id=" + e.winId + ": " + t);
            e.pendingBal = true;
            postBalNotif(ctx, e);
        }
    }

    private static void postBalNotif(Context ctx, WindowEntry e) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(new NotificationChannel(
                    BAL_CHANNEL_ID, "Linux Windows", NotificationManager.IMPORTANCE_HIGH));
            }
            Intent intent = buildWindowIntent(ctx, e.winId);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            PendingIntent pi = PendingIntent.getActivity(
                ctx, e.winId, intent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            Notification n = new Notification.Builder(ctx, BAL_CHANNEL_ID)
                .setContentTitle(e.title)
                .setContentText("Tap to open Linux window")
                .setSmallIcon(android.R.drawable.sym_def_app_icon)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build();
            nm.notify(BAL_NOTIF_BASE + e.winId, n);
        } catch (Throwable t) {
            Log.w(TAG, "BAL notif failed: " + t);
        }
    }

    private static void cancelBalNotif(int winId) {
        Context ctx = appCtx;
        if (ctx == null) return;
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(BAL_NOTIF_BASE + winId);
        } catch (Throwable ignored) {}
    }

    static void onWindowOpen(int winId, String title, String appId) {
        MAIN.post(() -> {
            String label = (title != null && !title.isEmpty()) ? title
                : ((appId != null && !appId.isEmpty()) ? appId : "Linux #" + winId);
            WindowEntry e = new WindowEntry(winId, label);
            WINDOWS.put(winId, e);
            Context ctx = appCtx;
            if (ctx == null) return;
            Activity fg = foregroundRef.get();
            if (fg != null && !fg.isFinishing()) {
                launchWindow(fg, e);
            } else {
                /* Android 14+ blocks background startActivity with silent result 102; notify and retry on foreground */
                e.pendingBal = true;
                postBalNotif(ctx, e);
                Log.i(TAG, "Deferred window id=" + winId + " title=" + label + " (background BAL)");
            }
        });
    }

    static void onWindowClose(int winId) {
        MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            WINDOWS.remove(winId);
            cancelBalNotif(winId);
            if (e != null && e.activity != null) e.activity.closeFromServer();
        });
    }

    static void onWindowTitle(int winId, String title) {
        MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e == null) return;
            e.title = (title != null && !title.isEmpty()) ? title : ("Linux #" + winId);
            if (e.activity != null) e.activity.updateTitle(e.title);
        });
    }

    static void onRequestVsync(int winId) {
        MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e == null) return;
            if (e.activity != null) {
                e.vsyncPending = false;
                e.activity.scheduleVsync();
            } else {
                e.vsyncPending = true;
            }
        });
    }

    private static native int nativeGpuStatus();
    private static native boolean nativeStart(String path, int w, int h, int mmW, int mmH, int scale120, int refreshMhz);
    private static native void nativeStop();
    private static native boolean nativeAttachSurface(int winId, Surface surface, int w, int h, int scale120);
    private static native void nativeDetachSurface(int winId);
    private static native void nativeSetFocus(int winId, boolean focused);
    private static native void nativeRequestClose(int winId);
    private static native void nativeVsync(int winId, int timeMs);
    private static native void nativePointer(int winId, int kind, int timeMs, float x, float y, int arg);
    private static native void nativeTouch(int winId, int kind, int timeMs, int pid, float x, float y);
    private static native void nativeKey(int winId, int timeMs, int evdevKey, int state, int modsDepressed, int modsLocked);
}
