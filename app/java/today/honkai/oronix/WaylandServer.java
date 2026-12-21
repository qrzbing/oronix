package today.honkai.oronix;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.SparseArray;
import android.view.Display;
import android.view.Surface;
import android.view.WindowManager;
import android.widget.Toast;
import java.io.File;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Rootless Wayland bridge coordinating libwlbridge.so with one WaylandActivity per xdg_toplevel.
 * Shared across concurrently running Linux instances via reference counting.
 */
final class WaylandServer {
    private static final String TAG = "OronixWL";
    private static final String BAL_CHANNEL_ID = "oronix_wl_win";
    private static final int BAL_NOTIF_BASE = 2000;
    private static final int WIN_FLAG_UNMAXIMIZED = 1;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final SparseArray<WindowEntry> WINDOWS = new SparseArray<>();
    private static final SparseArray<Integer> POPUP_WIN = new SparseArray<>();
    private static final List<PendingLaunch> PENDING_LAUNCHES = new ArrayList<>();
    private static final CopyOnWriteArrayList<WindowListener> WIN_LISTENERS = new CopyOnWriteArrayList<>();

    interface WindowListener {
        void onWindowOpened(int winId, String title, String appId, String instanceId);
        void onWindowClosed(int winId);
        default void onWindowActivated(int winId, String appKey, String appId, String instanceId) {}
        default void onWindowChanged(int winId) {}
    }

    static final class WindowSnapshot {
        final int winId;
        final String title;
        final String appId;
        final String appKey;
        final String instanceId;
        final int parentWinId;
        final int clientPid;
        final int clientPgid;
        final int clientSid;
        final boolean isX11;
        final boolean hasActivity;
        final boolean pendingBal;
        final boolean closeRequested;
        final long lastActiveSeq;
        final Bitmap icon;
        final String windowSize;
        final int clientW;
        final int clientH;

        WindowSnapshot(int winId, String title, String appId, String appKey, String instanceId,
                       int parentWinId, int clientPid, int clientPgid, int clientSid, boolean isX11,
                       boolean hasActivity, boolean pendingBal, boolean closeRequested,
                       long lastActiveSeq, Bitmap icon, String windowSize, int clientW, int clientH) {
            this.winId = winId;
            this.title = title != null ? title : "";
            this.appId = appId != null ? appId : "";
            this.appKey = appKey != null ? appKey : "";
            this.instanceId = instanceId != null ? instanceId : "";
            this.parentWinId = parentWinId;
            this.clientPid = clientPid;
            this.clientPgid = clientPgid;
            this.clientSid = clientSid;
            this.isX11 = isX11;
            this.hasActivity = hasActivity;
            this.pendingBal = pendingBal;
            this.closeRequested = closeRequested;
            this.lastActiveSeq = lastActiveSeq;
            this.icon = icon;
            this.windowSize = windowSize != null ? windowSize : "";
            this.clientW = clientW;
            this.clientH = clientH;
        }
    }

    private static final class PendingLaunch {
        final String instanceId;
        final String appKey;
        final String wmClass;
        final String execBase;
        final String title;
        final Bitmap icon;
        final long ts;

        PendingLaunch(String instanceId, String appKey, String wmClass, String execBase, String title, Bitmap icon) {
            this.instanceId = instanceId != null ? instanceId : "";
            this.appKey = appKey != null ? appKey : "";
            this.wmClass = wmClass != null ? wmClass.toLowerCase(Locale.US) : "";
            this.execBase = execBase != null ? execBase.toLowerCase(Locale.US) : "";
            this.title = title != null ? title : "";
            this.icon = icon;
            this.ts = System.currentTimeMillis();
        }
    }

    private static Context appCtx;
    private static volatile WeakReference<Activity> foregroundRef = new WeakReference<>(null);
    private static Runnable pendingResumeTask;
    private static WeakReference<Activity> pendingResumeAct = new WeakReference<>(null);
    private static volatile int dispScale120 = 120;
    private static volatile float targetRefreshHz = 60f;
    private static volatile int preferredModeId = 0;
    private static volatile boolean started = false;
    private static volatile int lastGpuFlags = -1;
    private static volatile int openWindowCount = 0;
    private static long activeSeq = 0;
    private static final long HANDOFF_HOLD_MS = 3500L;
    private static final long LAUNCH_WATCHDOG_MS = 1500L;
    private static int lastAutoLiftId = 0;
    private static long lastAutoLiftMs = 0L;
    private static int handoffWinId = 0;
    private static String handoffTitle = "";
    private static WaylandActivity handoffActivity = null;
    private static PendingLaunch handoffLaunch = null;
    private static final Runnable handoffTimeoutTask = WaylandServer::finishHandoff;
    private static int refCount = 0;
    private static String lastSocketPath;

    private static ClipboardManager.OnPrimaryClipChangedListener clipListener;
    private static boolean settingClip = false;
    private static long lastWrittenClipTs = -1L;
    private static String lastWrittenClipText = null;
    private static long lastSeenClipTs = -1L;
    private static String lastSeenClipText = null;

    static {
        System.loadLibrary("wlbridge");
    }

    static final class WindowEntry {
        final int winId;
        final String instanceId;
        final String appKey;
        final Bitmap icon;
        final long openTimeMs = SystemClock.uptimeMillis();
        PendingLaunch launchMeta;
        String appId;
        String title;
        int scale120;           /* 0 = system density */
        int appScale120;        /* explicit per-app scale from AppOverride; 0 = inherited */
        String orientation = "";
        String imeMode = "";    /* "" = inherit global | resize | overlay */
        boolean disableAutoIme;
        String backMode = "";   /* "" = inherit global | esc | nav_back | background | double_close | ignore */
        String windowSize = ""; /* resolved from AppOverride / parent / sibling */
        String liveWindowSize;  /* non-null when overridden live from RunningTasksDialog */
        int clientW;
        int clientH;
        int parentWinId;
        long lastActiveSeq;
        WaylandActivity activity;
        boolean vsyncPending;
        boolean pendingBal;
        boolean userInteracted;
        boolean closeRequested;
        int clientPid;
        int clientPgid;
        int clientSid;
        boolean isX11;
        String resolvedInstanceId = "";
        boolean instLookupStarted;
        Runnable launchWatchdog;
        int imeState;
        int imeHint;
        int imePurpose;
        boolean imeSuppressAuto;
        boolean pointerLocked;

        WindowEntry(int winId, String title, String instanceId, String appKey, String appId, Bitmap icon) {
            this.winId = winId;
            this.title = title;
            this.instanceId = instanceId != null ? instanceId : "";
            this.appKey = appKey != null ? appKey : "";
            this.appId = appId != null ? appId : "";
            this.icon = icon;
        }
    }

    static void addWindowListener(WindowListener l) {
        if (l != null) WIN_LISTENERS.addIfAbsent(l);
    }

    static void removeWindowListener(WindowListener l) {
        if (l != null) WIN_LISTENERS.remove(l);
    }

    private static void notifyWindowChanged(int winId) {
        for (WindowListener l : WIN_LISTENERS) {
            try { l.onWindowChanged(winId); } catch (Throwable ignored) {}
        }
    }

    private static void cancelLaunchWatchdog(WindowEntry e) {
        if (e != null && e.launchWatchdog != null) {
            MAIN.removeCallbacks(e.launchWatchdog);
            e.launchWatchdog = null;
        }
    }

    private static String effectiveInstanceId(WindowEntry e) {
        if (e == null) return "";
        return !e.instanceId.isEmpty() ? e.instanceId : e.resolvedInstanceId;
    }

    /** Fast main-thread instance resolution without scanning /proc/maps; falls back to async PID lookup. */
    private static String resolveWindowInstanceFast(WindowEntry e) {
        if (e == null) return "";
        if (!e.instanceId.isEmpty()) return e.instanceId;
        if (!e.resolvedInstanceId.isEmpty()) return e.resolvedInstanceId;
        int cur = e.parentWinId;
        for (int depth = 0; depth < 8 && cur > 0; depth++) {
            WindowEntry p = WINDOWS.get(cur);
            if (p == null || p == e) break;
            String pidInst = effectiveInstanceId(p);
            if (!pidInst.isEmpty()) {
                e.resolvedInstanceId = pidInst;
                return pidInst;
            }
            cur = p.parentWinId;
        }
        if (e.clientPid > 0) {
            String xwlInst = LinuxService.xwaylandInstanceForPid(e.clientPid);
            if (!xwlInst.isEmpty()) {
                e.isX11 = true;
                e.resolvedInstanceId = xwlInst;
                return xwlInst;
            }
        }
        String sole = LinuxService.soleRunningInstanceId();
        if (!sole.isEmpty()) {
            e.resolvedInstanceId = sole;
            return sole;
        }
        if (!e.instLookupStarted && e.clientPid > 0) {
            e.instLookupStarted = true;
            final int pid = e.clientPid;
            final int wid = e.winId;
            Thread t = new Thread(() -> {
                String found = LinuxService.instanceIdForPid(pid);
                if (found == null || found.isEmpty()) return;
                MAIN.post(() -> {
                    WindowEntry latest = WINDOWS.get(wid);
                    if (latest != e || !latest.resolvedInstanceId.isEmpty()) return;
                    latest.resolvedInstanceId = found;
                    if (latest.appKey.isEmpty() && resolveWindowDisplay(latest)) applyWindowDisplay(latest);
                    notifyWindowChanged(wid);
                });
            }, "WlInstResolve-" + wid);
            t.setDaemon(true);
            t.start();
        }
        return "";
    }

    /** Must be called on the main thread. Returns windows sorted by lastActiveSeq descending. */
    static List<WindowSnapshot> listWindows(String instIdFilter) {
        List<WindowSnapshot> out = new ArrayList<>(WINDOWS.size());
        for (int i = 0; i < WINDOWS.size(); i++) {
            WindowEntry e = WINDOWS.valueAt(i);
            String instId = resolveWindowInstanceFast(e);
            if (instIdFilter != null && !instIdFilter.isEmpty() && !instIdFilter.equals(instId)) continue;
            boolean hasAct = e.activity != null && !e.activity.isFinishing() && !e.activity.isDestroyed();
            out.add(new WindowSnapshot(e.winId, e.title, e.appId, e.appKey, instId,
                e.parentWinId, e.clientPid, e.clientPgid, e.clientSid, e.isX11,
                hasAct, e.pendingBal, e.closeRequested, e.lastActiveSeq, e.icon,
                effectiveWindowSize(e), e.clientW, e.clientH));
        }
        out.sort((a, b) -> {
            int cmp = Long.compare(b.lastActiveSeq, a.lastActiveSeq);
            return cmp != 0 ? cmp : Integer.compare(b.winId, a.winId);
        });
        return out;
    }

    static void registerPendingLaunch(String instanceId, String appKey, String wmClass,
                                      String execBase, String title, Bitmap icon) {
        synchronized (PENDING_LAUNCHES) {
            long now = System.currentTimeMillis();
            PENDING_LAUNCHES.removeIf(p -> now - p.ts > 30000L);
            if (PENDING_LAUNCHES.size() >= 8) PENDING_LAUNCHES.remove(0);
            PENDING_LAUNCHES.add(new PendingLaunch(instanceId, appKey, wmClass, execBase, title, icon));
        }
    }

    private static PendingLaunch consumePendingLaunch(String appId) {
        String key = appId != null ? appId.toLowerCase(Locale.US) : "";
        long now = System.currentTimeMillis();
        synchronized (PENDING_LAUNCHES) {
            PENDING_LAUNCHES.removeIf(p -> now - p.ts > 30000L);
            if (!key.isEmpty()) {
                for (Iterator<PendingLaunch> it = PENDING_LAUNCHES.iterator(); it.hasNext(); ) {
                    PendingLaunch p = it.next();
                    if (key.equals(p.wmClass) || key.equals(p.execBase)
                        || (!p.wmClass.isEmpty() && key.contains(p.wmClass))) {
                        it.remove();
                        return p;
                    }
                }
            }
            /* Fallback: match most recent launch within 12s when app_id differs from .desktop metadata */
            for (int i = PENDING_LAUNCHES.size() - 1; i >= 0; i--) {
                PendingLaunch p = PENDING_LAUNCHES.get(i);
                if (now - p.ts <= 12000L) {
                    PENDING_LAUNCHES.remove(i);
                    return p;
                }
            }
        }
        return null;
    }

    static int scale120FromDensity(float density) {
        return Math.max(120, Math.round(density * 120f));
    }

    static float targetRefreshHz() { return targetRefreshHz; }
    static int preferredModeId() { return preferredModeId; }
    static boolean isRunning() { return started; }
    static int windowCount() { return openWindowCount; }

    static boolean hasImportedTurnip(Context ctx) {
        File f = Distro.hostTurnipFile(ctx);
        return f.isFile() && f.length() > 0;
    }

    static synchronized void clearCachedGpuFlags() {
        if (!started) lastGpuFlags = -1;
    }

    static boolean isGpuAvailable() {
        return started && (nativeGpuStatus() & 1) != 0;
    }

    static String gpuShortLabel(Context ctx) {
        int f = started ? nativeGpuStatus() : lastGpuFlags;
        if (f >= 0) {
            if ((f & 1) == 0) return "wl_shm";
            return (f & 2) != 0 ? "Turnip UBWC" : I18n.t(S.wl_gpu_turnip_linear);
        }
        return (hasImportedTurnip(ctx) && Distro.hostTurnipBlockedError(ctx).isEmpty()) ? I18n.t(S.wl_gpu_turnip_ready) : "wl_shm";
    }

    static String gpuStatusLabel(Context ctx) {
        if (!started) {
            String err = Distro.hostTurnipBlockedError(ctx);
            if (!err.isEmpty()) return I18n.t(S.wl_gpu_idle_blocked, err);
            return hasImportedTurnip(ctx) ? I18n.t(S.wl_gpu_idle_installed) : I18n.t(S.wl_gpu_idle_shm);
        }
        int f = nativeGpuStatus();
        lastGpuFlags = f;
        if ((f & 1) == 0) {
            String err = Distro.hostTurnipBlockedError(ctx);
            return err.isEmpty() ? I18n.t(S.wl_gpu_shm_only) : I18n.t(S.wl_gpu_shm_failed, err);
        }
        return "Turnip dmabuf (" + ((f & 2) != 0 ? "UBWC" : "linear")
            + ", " + ((f & 4) != 0 ? "async sync_fd" : "sync fence") + ")";
    }

    static synchronized boolean acquire(Context ctx, String socketPath) {
        lastSocketPath = socketPath;
        if (started) {
            refCount++;
            return true;
        }
        if (startInternal(ctx, socketPath)) {
            refCount = 1;
            AppLogStore.append("", AppLogStore.CAT_EVENT, "wayland",
                "Wayland compositor started (" + gpuStatusLabel(ctx) + ")");
            return true;
        }
        return false;
    }

    static synchronized void release() {
        if (refCount > 0) refCount--;
        if (refCount == 0 && started) {
            stopInternal();
            AppLogStore.append("", AppLogStore.CAT_EVENT, "wayland", "Wayland compositor stopped");
        }
    }

    static synchronized boolean restart(Context ctx) {
        if (refCount <= 0 || lastSocketPath == null) return false;
        stopInternal();
        boolean ok = startInternal(ctx, lastSocketPath);
        AppLogStore.append("", AppLogStore.CAT_EVENT, "wayland",
            ok ? "Wayland compositor restarted" : "Wayland compositor restart failed");
        return ok;
    }

    static Activity foregroundActivity() { return foregroundRef.get(); }

    static void setForeground(Activity a, boolean resumed) {
        /* Clear synchronously on main thread to avoid a 1-frame BAL race when swiping away. */
        if (!resumed && Looper.myLooper() == Looper.getMainLooper()) {
            if (pendingResumeTask != null && pendingResumeAct.get() == a) {
                MAIN.removeCallbacks(pendingResumeTask);
                pendingResumeTask = null;
                pendingResumeAct = new WeakReference<>(null);
            }
            if (foregroundRef.get() == a) foregroundRef = new WeakReference<>(null);
            return;
        }
        Runnable task = () -> {
            Activity cur = foregroundRef.get();
            if (resumed) {
                if (pendingResumeAct.get() == a) {
                    pendingResumeTask = null;
                    pendingResumeAct = new WeakReference<>(null);
                }
                if (a == null || a.isFinishing() || a.isDestroyed()) return;
                foregroundRef = new WeakReference<>(a);
                WindowEntry resumedEntry = null;
                boolean launchedPending = false;
                for (int i = 0; i < WINDOWS.size(); i++) {
                    WindowEntry e = WINDOWS.valueAt(i);
                    if (e.activity == a) {
                        e.lastActiveSeq = ++activeSeq;
                        resumedEntry = e;
                    } else if (e.pendingBal && e.activity == null) {
                        e.pendingBal = false;
                        launchWindow(a, e);
                        if (!e.pendingBal) {
                            launchedPending = true;
                            notifyWindowChanged(e.winId);
                        }
                    }
                }
                if (launchedPending && a == handoffActivity) {
                    finishHandoff();
                } else if (resumedEntry != null && !launchedPending) {
                    maybeLiftChild(a, resumedEntry, true);
                }
            } else if (cur == a) {
                foregroundRef = new WeakReference<>(null);
            }
        };
        if (resumed && Looper.myLooper() == Looper.getMainLooper()) {
            if (pendingResumeTask != null) MAIN.removeCallbacks(pendingResumeTask);
            pendingResumeTask = task;
            pendingResumeAct = new WeakReference<>(a);
        }
        MAIN.post(task);
    }

    @SuppressWarnings("deprecation")
    private static boolean startInternal(Context ctx, String socketPath) {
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
        Distro.HostTurnipAttempt attempt = Distro.beginHostTurnipLoad(appCtx);
        if (attempt != null && attempt.justTripped) {
            AppLogStore.append("", AppLogStore.CAT_EVENT, "wayland",
                "Imported host Turnip crashed on last load; circuit breaker tripped and fell back");
        }
        String customPath = attempt != null ? attempt.path : null;
        boolean ok = false;
        try {
            ok = nativeStart(socketPath, w, h, mmW, mmH, s120, refreshMhz, customPath);
        } finally {
            if (customPath != null) {
                int f = nativeGpuStatus();
                boolean customLoaded = ok && (f & 1) != 0;
                String err = customLoaded ? "" : nativeGpuError();
                Distro.finishHostTurnipLoad(appCtx, attempt.sha, customLoaded, err);
                if (!customLoaded) {
                    AppLogStore.append("", AppLogStore.CAT_EVENT, "wayland",
                        "Imported host Turnip failed to load; circuit breaker tripped: " + (err != null && !err.isEmpty() ? err : "unknown"));
                }
            }
        }
        started = ok;
        if (started) {
            lastGpuFlags = nativeGpuStatus();
            MAIN.post(() -> {
                if (!started || appCtx == null || clipListener != null) return;
                try {
                    ClipboardManager cm = (ClipboardManager) appCtx.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        clipListener = () -> {
                            Activity fg = foregroundRef.get();
                            if (fg instanceof WaylandActivity && fg.hasWindowFocus()) {
                                syncClipboardFromAndroid(fg);
                            }
                        };
                        cm.addPrimaryClipChangedListener(clipListener);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Clipboard listener registration failed: " + t);
                }
            });
        }
        return started;
    }

    private static void stopInternal() {
        if (!started) return;
        started = false;
        nativeStop();
        openWindowCount = 0;
        MAIN.post(() -> {
            if (clipListener != null && appCtx != null) {
                try {
                    ClipboardManager cm = (ClipboardManager) appCtx.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) cm.removePrimaryClipChangedListener(clipListener);
                } catch (Throwable ignored) {}
            }
            clipListener = null;
            lastWrittenClipTs = -1L;
            lastWrittenClipText = null;
            lastSeenClipTs = -1L;
            lastSeenClipText = null;
            POPUP_WIN.clear();
            for (int i = 0; i < WINDOWS.size(); i++) {
                WindowEntry e = WINDOWS.valueAt(i);
                cancelLaunchWatchdog(e);
                cancelBalNotif(e.winId);
                if (e.activity != null) e.activity.closeFromServer();
            }
            WINDOWS.clear();
            finishHandoff();
            lastAutoLiftId = 0;
            lastAutoLiftMs = 0L;
            notifyWindowChanged(0);
        });
    }

    static Bitmap getWindowIcon(int winId) {
        WindowEntry e = WINDOWS.get(winId);
        return e != null ? e.icon : null;
    }

    static String registerActivity(int winId, WaylandActivity act) {
        WindowEntry e = WINDOWS.get(winId);
        if (e == null) {
            if (winId > 0 && winId == handoffWinId) {
                handoffActivity = act;
                act.markHandoffPending();
                return !handoffTitle.isEmpty() ? handoffTitle : ("Linux #" + winId);
            }
            return null;
        }
        cancelLaunchWatchdog(e);
        e.activity = act;
        e.pendingBal = false;
        applyOrientation(act, e.orientation, false);
        cancelBalNotif(winId);
        if (e.vsyncPending) {
            e.vsyncPending = false;
            act.scheduleVsync();
        }
        if (e.imeState != 0) act.onImeState(e.imeState, e.imeHint, e.imePurpose, e.imeSuppressAuto);
        if (e.pointerLocked) act.onPointerLockChanged(true);
        notifyWindowChanged(winId);
        return e.title;
    }

    static void unregisterActivity(int winId, WaylandActivity act) {
        WindowEntry e = WINDOWS.get(winId);
        if (e != null && e.activity == act) {
            e.activity = null;
            notifyWindowChanged(winId);
        }
    }

    private static String effectiveWindowSize(WindowEntry e) {
        if (e == null) return "";
        return e.liveWindowSize != null ? e.liveWindowSize : (e.windowSize != null ? e.windowSize : "");
    }

    static String effectiveWindowSize(int winId) {
        WindowEntry e = winId > 0 ? WINDOWS.get(winId) : null;
        return effectiveWindowSize(e);
    }

    static int windowClientWidth(int winId) {
        WindowEntry e = winId > 0 ? WINDOWS.get(winId) : null;
        return e != null ? e.clientW : 0;
    }

    static int windowClientHeight(int winId) {
        WindowEntry e = winId > 0 ? WINDOWS.get(winId) : null;
        return e != null ? e.clientH : 0;
    }

    static void setLiveWindowSize(int winId, String spec) {
        WindowEntry e = winId > 0 ? WINDOWS.get(winId) : null;
        if (e == null) return;
        e.liveWindowSize = DesktopLogic.normalizeWindowSize(spec);
        applyWindowDisplay(e);
        notifyWindowChanged(winId);
    }

    static void attachSurface(int winId, Surface surface, int dispW, int dispH,
                              int virtW, int virtH, boolean unmaximized, float density) {
        WindowEntry e = WINDOWS.get(winId);
        String effWinSize = effectiveWindowSize(e);
        boolean isLive = e != null && e.liveWindowSize != null;
        int appExplicitS120 = e != null ? e.appScale120 : 0;
        int fallbackS120 = (e != null && e.scale120 > 0) ? e.scale120
            : (density > 0f ? scale120FromDensity(density) : dispScale120);
        int s120 = DesktopLogic.effectiveViewportScale120(effWinSize, appExplicitS120, fallbackS120, isLive);
        nativeAttachSurface(winId, surface, dispW, dispH, virtW, virtH, s120,
            unmaximized ? WIN_FLAG_UNMAXIMIZED : 0);
    }

    static void applyOrientation(Activity act, String orient, boolean allowReset) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        int want;
        if (DesktopLogic.ORIENT_LANDSCAPE.equals(orient)) want = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
        else if (DesktopLogic.ORIENT_PORTRAIT.equals(orient)) want = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT;
        else if (allowReset) want = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
        else return;
        if (act.getRequestedOrientation() != want) act.setRequestedOrientation(want);
    }

    private static void applyWindowDisplay(WindowEntry e) {
        WaylandActivity act = e != null ? e.activity : null;
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        applyOrientation(act, e.orientation, true);
        act.applyDisplaySettings(true);
    }

    private static WindowEntry findRootParent(WindowEntry e) {
        WindowEntry cur = e;
        for (int i = 0; i < WINDOWS.size() && cur != null && cur.parentWinId > 0; i++) {
            WindowEntry p = WINDOWS.get(cur.parentWinId);
            if (p == null || p == e) break;
            cur = p;
        }
        return cur != e ? cur : null;
    }

    private static boolean resolveWindowDisplay(WindowEntry e) {
        Context ctx = appCtx;
        int oldS = e.scale120;
        int oldAppS = e.appScale120;
        String oldO = e.orientation;
        String oldI = e.imeMode;
        boolean oldNoAuto = e.disableAutoIme;
        String oldWs = e.windowSize;
        if (ctx != null && !e.instanceId.isEmpty() && !e.appKey.isEmpty()) {
            Instance inst = InstanceStore.find(ctx, e.instanceId);
            if (inst != null) {
                e.scale120 = inst.effectiveAppScale120(e.appKey);
                e.appScale120 = inst.explicitAppScale120(e.appKey);
                e.orientation = inst.effectiveAppOrientation(e.appKey);
                e.imeMode = inst.effectiveAppImeModeOverride(e.appKey);
                e.disableAutoIme = inst.isAppAutoImeDisabled(e.appKey);
                e.backMode = inst.effectiveAppBackModeOverride(e.appKey);
                e.windowSize = inst.effectiveAppWindowSize(e.appKey);
                return e.scale120 != oldS || e.appScale120 != oldAppS || !e.orientation.equals(oldO)
                    || !e.imeMode.equals(oldI) || e.disableAutoIme != oldNoAuto
                    || !e.windowSize.equals(oldWs);
            }
        }
        int s = oldS;
        int appS = oldAppS;
        String o = oldO;
        String im = oldI;
        boolean noAuto = oldNoAuto;
        String bm = e.backMode;
        String ws = oldWs;
        if (e.parentWinId > 0 && (s == 0 || appS == 0 || o.isEmpty() || im.isEmpty() || !noAuto || bm.isEmpty() || ws.isEmpty())) {
            WindowEntry p = WINDOWS.get(e.parentWinId);
            if (p != null) {
                if (s == 0) s = p.scale120;
                if (appS == 0) appS = p.appScale120;
                if (o.isEmpty()) o = p.orientation;
                if (im.isEmpty()) im = p.imeMode;
                if (!noAuto && p.disableAutoIme) noAuto = true;
                if (bm.isEmpty()) bm = p.backMode;
                if (ws.isEmpty()) ws = p.windowSize;
            }
        }
        if (!e.appId.isEmpty() && (s == 0 || appS == 0 || o.isEmpty() || im.isEmpty() || !noAuto || bm.isEmpty() || ws.isEmpty())) {
            for (int i = 0; i < WINDOWS.size(); i++) {
                WindowEntry other = WINDOWS.valueAt(i);
                if (other == e || other.appId.isEmpty() || !other.appId.equalsIgnoreCase(e.appId)) continue;
                if (!e.instanceId.isEmpty() && !other.instanceId.isEmpty() && !e.instanceId.equals(other.instanceId)) continue;
                if (s == 0 && other.scale120 > 0) s = other.scale120;
                if (appS == 0 && other.appScale120 > 0) appS = other.appScale120;
                if (o.isEmpty() && !other.orientation.isEmpty()) o = other.orientation;
                if (im.isEmpty() && !other.imeMode.isEmpty()) im = other.imeMode;
                if (!noAuto && other.disableAutoIme) noAuto = true;
                if (bm.isEmpty() && !other.backMode.isEmpty()) bm = other.backMode;
                if (ws.isEmpty() && !other.windowSize.isEmpty()) ws = other.windowSize;
            }
        }
        if (ctx != null && (s == 0 || appS == 0 || o.isEmpty() || im.isEmpty() || !noAuto || bm.isEmpty() || ws.isEmpty())) {
            String effInst = effectiveInstanceId(e);
            String targetInst = !effInst.isEmpty() ? effInst : LinuxService.soleRunningInstanceId();
            Instance inst = !targetInst.isEmpty() ? InstanceStore.find(ctx, targetInst) : null;
            if (inst != null) {
                if (!e.appId.isEmpty()) {
                    String bestKey = null;
                    int bestScore = 0;
                    for (Map.Entry<String, Instance.AppOverride> ov : inst.appOverrides.entrySet()) {
                        int sc = DesktopLogic.matchWindowScore(effInst, "", e.appId, inst.id, ov.getKey(), "", "");
                        if (sc > bestScore) { bestScore = sc; bestKey = ov.getKey(); }
                    }
                    if (bestKey != null) {
                        Instance.AppOverride ov = inst.appOverrides.get(bestKey);
                        if (ov != null) {
                            if (s == 0 && ov.scale120 > 0) s = ov.scale120;
                            if (appS == 0 && ov.scale120 > 0) appS = ov.scale120;
                            if (o.isEmpty() && !ov.orientation.isEmpty()) o = ov.orientation;
                            if (im.isEmpty() && !ov.imeMode.isEmpty()) im = ov.imeMode;
                            if (!noAuto && ov.disableAutoIme) noAuto = true;
                            if (bm.isEmpty() && !ov.backMode.isEmpty()) bm = ov.backMode;
                            if (ws.isEmpty() && !ov.windowSize.isEmpty()) ws = DesktopLogic.normalizeWindowSize(ov.windowSize);
                        }
                    }
                }
                if (s == 0 && inst.scale120 > 0) s = inst.scale120;
            }
        }
        e.scale120 = s;
        e.appScale120 = appS;
        e.orientation = o;
        e.imeMode = im;
        e.disableAutoIme = noAuto;
        e.backMode = bm;
        e.windowSize = ws;
        return e.scale120 != oldS || e.appScale120 != oldAppS || !e.orientation.equals(oldO)
            || !e.imeMode.equals(oldI) || e.disableAutoIme != oldNoAuto
            || !e.windowSize.equals(oldWs);
    }

    static void refreshAppOverrides(Instance inst) {
        if (inst == null) return;
        MAIN.post(() -> {
            String sole = LinuxService.soleRunningInstanceId();
            int n = WINDOWS.size();
            WindowEntry[] targets = new WindowEntry[n];
            int[] prevS = new int[n];
            int[] prevAppS = new int[n];
            String[] prevO = new String[n];
            String[] prevI = new String[n];
            boolean[] prevNoAuto = new boolean[n];
            String[] prevWs = new String[n];
            int count = 0;
            for (int i = 0; i < n; i++) {
                WindowEntry e = WINDOWS.valueAt(i);
                WindowEntry root = (e.appKey.isEmpty() && e.parentWinId > 0) ? findRootParent(e) : null;
                String ownerInst = !e.instanceId.isEmpty() ? e.instanceId : (root != null ? root.instanceId : "");
                if (!inst.id.equals(ownerInst) && !(ownerInst.isEmpty() && inst.id.equals(sole))) continue;
                targets[count] = e;
                prevS[count] = e.scale120;
                prevAppS[count] = e.appScale120;
                prevO[count] = e.orientation;
                prevI[count] = e.imeMode;
                prevNoAuto[count] = e.disableAutoIme;
                prevWs[count] = e.windowSize;
                e.scale120 = 0;
                e.appScale120 = 0;
                e.orientation = "";
                e.imeMode = "";
                e.disableAutoIme = false;
                e.backMode = "";
                e.windowSize = "";
                count++;
            }
            for (int pass = 0; pass < 3; pass++) {
                for (int i = 0; i < count; i++) {
                    WindowEntry e = targets[i];
                    boolean isChild = e.appKey.isEmpty() && e.parentWinId > 0;
                    if (pass == 0 && e.appKey.isEmpty()) continue;
                    if (pass == 1 && (!e.appKey.isEmpty() || isChild)) continue;
                    if (pass == 2 && !isChild) continue;
                    resolveWindowDisplay(e);
                }
            }
            for (int i = 0; i < count; i++) {
                WindowEntry e = targets[i];
                boolean wsChanged = !e.windowSize.equals(prevWs[i]);
                if (e.scale120 != prevS[i] || e.appScale120 != prevAppS[i] || !e.orientation.equals(prevO[i])
                        || !e.imeMode.equals(prevI[i]) || e.disableAutoIme != prevNoAuto[i] || wsChanged) {
                    applyWindowDisplay(e);
                    if (wsChanged) notifyWindowChanged(e.winId);
                }
            }
        });
    }

    static boolean isWindowImeOverlay(Context ctx, int winId) {
        WindowEntry e = winId > 0 ? WINDOWS.get(winId) : null;
        return DesktopLogic.isImeOverlay(
            DesktopLogic.resolveImeMode(Distro.getImeMode(ctx), e != null ? e.imeMode : ""));
    }

    static boolean isWindowAutoImeDisabled(int winId) {
        WindowEntry e = winId > 0 ? WINDOWS.get(winId) : null;
        return e != null && e.disableAutoIme;
    }

    static String windowBackMode(Context ctx, int winId) {
        WindowEntry e = winId > 0 ? WINDOWS.get(winId) : null;
        return DesktopLogic.resolveBackMode(Distro.getBackMode(ctx), e != null ? e.backMode : "");
    }

    static boolean hasParentWindow(int winId) {
        WindowEntry e = winId > 0 ? WINDOWS.get(winId) : null;
        return e != null && e.parentWinId > 0 && WINDOWS.get(e.parentWinId) != null;
    }

    static void moveWindowChainToBack(int winId, WaylandActivity act) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        WindowEntry cur = winId > 0 ? WINDOWS.get(winId) : null;
        if (cur != null && cur.parentWinId > 0) {
            /* Prevent parent's onResume -> maybeLiftChild from immediately bouncing this child back up. */
            lastAutoLiftId = winId;
            lastAutoLiftMs = SystemClock.uptimeMillis();
            List<WaylandActivity> ancestors = new ArrayList<>();
            int pid = cur.parentWinId;
            for (int d = 0; d < WINDOWS.size() && pid > 0; d++) {
                WindowEntry p = WINDOWS.get(pid);
                if (p == null || p == cur) break;
                if (p.activity != null && !p.activity.isFinishing() && !p.activity.isDestroyed()) {
                    ancestors.add(p.activity);
                }
                pid = p.parentWinId;
            }
            for (int i = ancestors.size() - 1; i >= 0; i--) {
                try { ancestors.get(i).moveTaskToBack(true); } catch (Throwable ignored) {}
            }
        }
        try { act.moveTaskToBack(true); } catch (Throwable ignored) {}
    }

    static void refreshDisplaySettings() {
        MAIN.post(() -> {
            for (int i = 0; i < WINDOWS.size(); i++) {
                WaylandActivity act = WINDOWS.valueAt(i).activity;
                if (act != null && !act.isFinishing() && !act.isDestroyed()) act.applyDisplaySettings();
            }
        });
    }

    static void detachSurface(int winId) { nativeDetachSurface(winId); }
    static void setFocus(int winId, boolean focused) { nativeSetFocus(winId, focused); }
    static void requestClose(int winId) {
        WindowEntry e = WINDOWS.get(winId);
        boolean notify = e != null && !e.closeRequested;
        if (e != null) e.closeRequested = true;
        nativeRequestClose(winId);
        if (notify) notifyWindowChanged(winId);
    }
    private static void markInteracted(int winId) {
        WindowEntry e = WINDOWS.get(winId);
        if (e != null) e.userInteracted = true;
    }
    static void onVsync(int winId, int timeMs) { nativeVsync(winId, timeMs); }
    static void pointer(int winId, int popupId, int kind, int timeMs, float x, float y, int arg) {
        if (kind == 1 || kind == 5) markInteracted(winId);
        nativePointer(winId, popupId, kind, timeMs, x, y, arg);
    }
    static void pointerRelative(int winId, float dx, float dy, long timeUs) {
        if (started && winId > 0) nativePointerRelative(winId, dx, dy, timeUs);
    }
    static void unlockPointer(int winId) {
        if (started && winId > 0) nativePointerUnlock(winId);
    }
    static boolean hasTouch(int winId) { return started && winId > 0 && nativeHasTouch(winId); }
    static boolean hasTextInput(int winId) { return started && winId > 0 && nativeHasTextInput(winId); }
    static boolean hasTablet(int winId) { return started && winId > 0 && nativeHasTablet(winId); }
    static String instanceIdForWindow(int winId) {
        int cur = winId;
        for (int depth = 0; depth < 8 && cur > 0; depth++) {
            WindowEntry e = WINDOWS.get(cur);
            if (e == null) break;
            String eff = effectiveInstanceId(e);
            if (!eff.isEmpty()) return eff;
            cur = e.parentWinId;
        }
        return "";
    }
    static int clientPid(int winId) {
        return started && winId > 0 ? nativeClientPid(winId) : 0;
    }
    static boolean isX11Window(int winId) {
        WindowEntry e = winId > 0 ? WINDOWS.get(winId) : null;
        if (e != null && e.isX11) return true;
        int pid = (e != null && e.clientPid > 0) ? e.clientPid : clientPid(winId);
        boolean x11 = pid > 0 && !LinuxService.xwaylandInstanceForPid(pid).isEmpty();
        if (e != null && x11) e.isX11 = true;
        return x11;
    }
    static String resolveInstanceIdForWindow(int winId) {
        String id = instanceIdForWindow(winId);
        if (!id.isEmpty()) return id;
        int pid = clientPid(winId);
        if (pid > 0) {
            id = LinuxService.instanceIdForPid(pid);
            if (!id.isEmpty()) return id;
        }
        return LinuxService.soleRunningInstanceId();
    }
    static String windowTitle(int winId) {
        WindowEntry e = winId > 0 ? WINDOWS.get(winId) : null;
        return e != null && e.title != null ? e.title : "";
    }
    static String windowAppId(int winId) {
        WindowEntry e = winId > 0 ? WINDOWS.get(winId) : null;
        return e != null && e.appId != null ? e.appId : "";
    }
    static boolean dndEnter(int winId, float x, float y, String[] mimes) {
        return started && winId > 0 && nativeDndEnter(winId, x, y, mimes);
    }
    static boolean dndMotion(int winId, int timeMs, float x, float y) {
        return started && winId > 0 && nativeDndMotion(winId, timeMs, x, y);
    }
    static void dndLeave(int winId) {
        if (started && winId > 0) nativeDndLeave(winId);
    }
    static boolean dndDrop(int winId, float x, float y, List<DndLogic.PayloadEntry> entries) {
        if (!started || winId <= 0 || entries == null || entries.isEmpty()) return false;
        int n = Math.min(entries.size(), DndLogic.MAX_OFFER_MIMES);
        String[] mimes = new String[n];
        byte[][] payloads = new byte[n][];
        String[] filePaths = new String[n];
        for (int i = 0; i < n; i++) {
            DndLogic.PayloadEntry e = entries.get(i);
            if (e == null) continue;
            mimes[i] = e.mime;
            payloads[i] = e.bytes;
            filePaths[i] = e.file != null ? e.file.getAbsolutePath() : null;
        }
        return nativeDndDrop(winId, x, y, mimes, payloads, filePaths);
    }
    static void touch(int winId, int popupId, int kind, int timeMs, int pid, float x, float y) {
        if (kind == 0) markInteracted(winId);
        nativeTouch(winId, popupId, kind, timeMs, pid, x, y);
    }
    static void tablet(int winId, int popupId, int kind, int toolKind, int timeMs,
                       float x, float y, float pressure, float distance,
                       float tiltXDeg, float tiltYDeg, int buttons) {
        if (kind == 1 || buttons != 0) markInteracted(winId);
        nativeTablet(winId, popupId, kind, toolKind, timeMs, x, y, pressure, distance, tiltXDeg, tiltYDeg, buttons);
    }
    static void key(int winId, int timeMs, int evdevKey, int state, int modsDepressed, int modsLocked) {
        if (state == 1) markInteracted(winId);
        nativeKey(winId, timeMs, evdevKey, state, modsDepressed, modsLocked);
    }
    static void attachPopupSurface(int popupId, Surface surface, int w, int h) {
        nativeAttachPopupSurface(popupId, surface, w, h);
    }
    static void detachPopupSurface(int popupId) { nativeDetachPopupSurface(popupId); }
    static boolean dismissPopups(int winId) { return nativeDismissPopups(winId); }
    static void imeUpdate(int winId, int delBefore, int delAfter,
                          byte[] commitUtf8, byte[] preeditUtf8, int preeditCursor) {
        markInteracted(winId);
        nativeImeUpdate(winId, delBefore, delAfter, commitUtf8, preeditUtf8, preeditCursor);
    }

    private static final String EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE";

    private static boolean isSensitiveClip(ClipDescription desc) {
        if (desc == null) return false;
        PersistableBundle extras = desc.getExtras();
        return extras != null && extras.getBoolean(EXTRA_IS_SENSITIVE, false);
    }

    static void syncClipboardFromAndroid(Context ctx) {
        if (!started || ctx == null || settingClip) return;
        try {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) return;
            ClipData cd = cm.getPrimaryClip();
            if (cd == null || cd.getItemCount() == 0) return;
            ClipDescription desc = cd.getDescription();
            if (isSensitiveClip(desc)) return;
            long ts = desc != null ? desc.getTimestamp() : -1L;
            CharSequence cs = cd.getItemAt(0).coerceToText(ctx);
            String text = cs != null ? cs.toString() : "";
            if (text.equals(lastWrittenClipText) && (ts <= 0L || ts == lastWrittenClipTs)) return;
            if (text.equals(lastSeenClipText) && (ts <= 0L || ts == lastSeenClipTs)) return;
            lastSeenClipTs = ts;
            lastSeenClipText = text;
            nativeSetHostClipboard(text.isEmpty() ? null : text.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) {
            Log.w(TAG, "getPrimaryClip failed: " + t);
        }
    }

    private static Intent buildWindowIntent(Context ctx, int winId) {
        Intent intent = new Intent(ctx, WaylandActivity.class);
        intent.setData(Uri.parse("oronix-wl://win/" + winId));
        intent.putExtra(WaylandActivity.EXTRA_WIN_ID, winId);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT
            | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
            | Intent.FLAG_ACTIVITY_NEW_TASK);
        return intent;
    }

    private static boolean isLiftEligible(WindowEntry e) {
        if (e == null) return false;
        if (e.pendingBal) return true;
        return e.activity != null && !e.activity.isFinishing() && !e.activity.isDestroyed();
    }

    private static boolean isAncestor(int ancId, WindowEntry node) {
        int cur = node != null ? node.parentWinId : 0;
        for (int d = 0; d < WINDOWS.size() && cur > 0; d++) {
            if (cur == ancId) return true;
            WindowEntry p = WINDOWS.get(cur);
            cur = p != null ? p.parentWinId : 0;
        }
        return false;
    }

    private static WindowEntry findTopmostChild(int rootId) {
        int n = WINDOWS.size();
        if (rootId <= 0 || n <= 1) return null;
        int[] ids = new int[n];
        int[] pids = new int[n];
        long[] seqs = new long[n];
        int count = 0;
        for (int i = 0; i < n; i++) {
            WindowEntry e = WINDOWS.valueAt(i);
            if (!isLiftEligible(e)) continue;
            ids[count] = e.winId;
            pids[count] = e.parentWinId;
            seqs[count] = e.lastActiveSeq;
            count++;
        }
        int tid = DesktopLogic.topmostChildWindow(rootId, ids, pids, seqs, count);
        return tid > 0 ? WINDOWS.get(tid) : null;
    }

    /* shortcut: xdg-shell v3 has no modal flag, so any set_parent child stays above its parent;
     * restrict to modal-only if xdg-dialog-v1 is added later. */
    private static boolean maybeLiftChild(Activity fg, WindowEntry parent, boolean notify) {
        if (fg == null || fg.isFinishing() || fg.isDestroyed() || parent == null) return false;
        WindowEntry child = findTopmostChild(parent.winId);
        if (child == null || child == parent || child.activity == fg) return false;
        long now = SystemClock.uptimeMillis();
        if (child.winId == lastAutoLiftId && now - lastAutoLiftMs < 500L) return false;
        lastAutoLiftId = child.winId;
        lastAutoLiftMs = now;
        boolean ok = bringToFront(fg, child);
        if (ok && notify && appCtx != null && child.title != null && !child.title.isEmpty()) {
            Toast.makeText(appCtx, I18n.t(S.wl_toast_switched_child, child.title), Toast.LENGTH_SHORT).show();
        }
        return ok;
    }

    /** Must be called on the main thread while fg is in the foreground. */
    static boolean bringToFront(Activity fg, int winId) {
        WindowEntry e = winId > 0 ? WINDOWS.get(winId) : null;
        return e != null && bringToFront(fg, e);
    }

    @SuppressWarnings("deprecation")
    private static boolean bringToFront(Activity fg, WindowEntry e) {
        if (fg == null || fg.isFinishing() || fg.isDestroyed() || e == null) return false;
        WindowEntry top = findTopmostChild(e.winId);
        if (top != null) e = top;
        e.lastActiveSeq = ++activeSeq;
        WaylandActivity act = e.activity;
        if (act == fg) return true;
        if (act != null && !act.isFinishing() && !act.isDestroyed()) {
            try {
                ActivityManager am = (ActivityManager) fg.getSystemService(Context.ACTIVITY_SERVICE);
                int tid = act.getTaskId();
                if (am != null && tid > 0) {
                    for (ActivityManager.AppTask task : am.getAppTasks()) {
                        ActivityManager.RecentTaskInfo info = task.getTaskInfo();
                        int id = info != null ? (Build.VERSION.SDK_INT >= 29 ? info.taskId : info.id) : -1;
                        if (id == tid) {
                            syncClipboardFromAndroid(fg);
                            task.moveToFront();
                            Log.i(TAG, "Activated window id=" + e.winId + " task=" + tid);
                            return true;
                        }
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "AppTask.moveToFront failed id=" + e.winId + ": " + t);
            }
            /* Omit MULTIPLE_TASK so Android reuses the existing oronix-wl://win/<id> task. */
            try {
                syncClipboardFromAndroid(fg);
                Intent intent = new Intent(fg, WaylandActivity.class);
                intent.setData(Uri.parse("oronix-wl://win/" + e.winId));
                intent.putExtra(WaylandActivity.EXTRA_WIN_ID, e.winId);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                    | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
                fg.startActivity(intent);
                return true;
            } catch (Throwable t) {
                Log.w(TAG, "Fallback activate failed id=" + e.winId + ": " + t);
                return false;
            }
        }
        boolean wasBal = e.pendingBal;
        e.pendingBal = false;
        launchWindow(fg, e);
        if (wasBal != e.pendingBal) notifyWindowChanged(e.winId);
        return !e.pendingBal;
    }

    /** Must be called on the main thread while fg is in the foreground (e.g. ShortcutLaunchActivity). */
    static boolean launchPendingBalWindow(Activity fg, String instId, String appKey,
                                          String wmClass, String execBase) {
        WindowEntry best = null;
        int bestScore = 0;
        for (int i = 0; i < WINDOWS.size(); i++) {
            WindowEntry e = WINDOWS.valueAt(i);
            if (!e.pendingBal || e.activity != null) continue;
            int sc = DesktopLogic.matchWindowScore(
                e.instanceId, e.appKey, e.appId, instId, appKey, wmClass, execBase);
            if (sc > bestScore || (sc > 0 && sc == bestScore && e.lastActiveSeq > best.lastActiveSeq)) {
                best = e;
                bestScore = sc;
            }
        }
        return best != null && bringToFront(fg, best);
    }

    /** Must be called on the main thread while fg is in the foreground (e.g. ShortcutLaunchActivity). */
    static boolean activateExistingWindow(Activity fg, String instId, String appKey,
                                          String wmClass, String execBase) {
        WindowEntry best = null;
        int bestScore = 0;
        for (int i = 0; i < WINDOWS.size(); i++) {
            WindowEntry e = WINDOWS.valueAt(i);
            int sc = DesktopLogic.matchWindowScore(
                e.instanceId, e.appKey, e.appId, instId, appKey, wmClass, execBase);
            if (sc > bestScore || (sc > 0 && sc == bestScore && e.lastActiveSeq > best.lastActiveSeq)) {
                best = e;
                bestScore = sc;
            }
        }
        return best != null && bringToFront(fg, best);
    }

    private static void launchWindow(Activity fg, WindowEntry e) {
        Context ctx = appCtx;
        if (ctx == null) return;
        cancelLaunchWatchdog(e);
        syncClipboardFromAndroid(fg);
        Intent intent = buildWindowIntent(ctx, e.winId);
        try {
            fg.startActivity(intent);
            Log.i(TAG, "Opened window id=" + e.winId + " title=" + e.title);
            Runnable wd = () -> {
                WindowEntry cur = WINDOWS.get(e.winId);
                if (cur != e || cur.activity != null) return;
                cur.launchWatchdog = null;
                if (!cur.pendingBal) {
                    cur.pendingBal = true;
                    Context c = appCtx;
                    if (c != null) postBalNotif(c, cur);
                    AppLogStore.append(effectiveInstanceId(cur), AppLogStore.CAT_EVENT, "wayland",
                        "Window #" + cur.winId + " failed to attach UI (possibly blocked by BAL; notification sent)");
                    notifyWindowChanged(cur.winId);
                }
            };
            e.launchWatchdog = wd;
            MAIN.postDelayed(wd, LAUNCH_WATCHDOG_MS);
        } catch (Throwable t) {
            Log.w(TAG, "Failed to launch WaylandActivity id=" + e.winId + ": " + t);
            e.pendingBal = true;
            postBalNotif(ctx, e);
            notifyWindowChanged(e.winId);
        }
    }

    static void refreshNotificationChannel(Context ctx) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(new NotificationChannel(
                    BAL_CHANNEL_ID, I18n.t(S.wl_notif_channel), NotificationManager.IMPORTANCE_HIGH));
            }
        } catch (Throwable ignored) {}
    }

    private static void postBalNotif(Context ctx, WindowEntry e) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(new NotificationChannel(
                    BAL_CHANNEL_ID, I18n.t(S.wl_notif_channel), NotificationManager.IMPORTANCE_HIGH));
            }
            Intent intent = buildWindowIntent(ctx, e.winId);
            PendingIntent pi = PendingIntent.getActivity(
                ctx, e.winId, intent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            Notification n = new Notification.Builder(ctx, BAL_CHANNEL_ID)
                .setContentTitle(e.title)
                .setContentText(I18n.t(S.wl_notif_tap_open))
                .setSmallIcon(R.drawable.ic_terminal)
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

    private static void beginHandoff(int winId, String title, WaylandActivity act, PendingLaunch meta) {
        finishHandoff();
        handoffWinId = winId;
        handoffTitle = title != null ? title : "";
        handoffActivity = act;
        if (act != null) act.markHandoffPending();
        if (meta != null) {
            PendingLaunch restored = new PendingLaunch(
                meta.instanceId, meta.appKey, meta.wmClass, meta.execBase, meta.title, meta.icon);
            handoffLaunch = restored;
            synchronized (PENDING_LAUNCHES) { PENDING_LAUNCHES.add(restored); }
        }
        MAIN.postDelayed(handoffTimeoutTask, HANDOFF_HOLD_MS);
    }

    private static void finishHandoff() {
        MAIN.removeCallbacks(handoffTimeoutTask);
        WaylandActivity act = handoffActivity;
        PendingLaunch pl = handoffLaunch;
        handoffWinId = 0;
        handoffTitle = "";
        handoffActivity = null;
        handoffLaunch = null;
        if (pl != null) {
            synchronized (PENDING_LAUNCHES) { PENDING_LAUNCHES.remove(pl); }
        }
        if (act != null && !act.isFinishing() && !act.isDestroyed()) {
            act.closeFromServer();
        }
    }

    static void cancelHandoff(WaylandActivity act) {
        if (act != null && act == handoffActivity) {
            handoffActivity = null;
            finishHandoff();
        }
    }

    /* --- Called from native libwlbridge.so --- */

    static void onWindowOpen(int winId, String title, String appId) {
        MAIN.post(() -> {
            PendingLaunch pl = consumePendingLaunch(appId);
            String label = (title != null && !title.isEmpty()) ? title
                : ((appId != null && !appId.isEmpty()) ? appId
                    : ((pl != null && !pl.title.isEmpty()) ? pl.title : "Linux #" + winId));
            String instId = pl != null ? pl.instanceId : "";
            String appKey = pl != null ? pl.appKey : "";
            Bitmap icon = pl != null ? pl.icon : null;
            WindowEntry e = new WindowEntry(winId, label, instId, appKey, appId, icon);
            e.launchMeta = pl;
            e.lastActiveSeq = ++activeSeq;
            e.clientPid = clientPid(winId);
            String xwlInst = e.clientPid > 0 ? LinuxService.xwaylandInstanceForPid(e.clientPid) : "";
            if (!xwlInst.isEmpty()) {
                e.isX11 = true;
                if (e.instanceId.isEmpty()) e.resolvedInstanceId = xwlInst;
            } else if (e.clientPid > 0) {
                int[] ps = LinuxService.readProcPgidSid(e.clientPid);
                if (ps != null) {
                    e.clientPgid = ps[0];
                    e.clientSid = ps[1];
                }
            }
            resolveWindowInstanceFast(e);
            resolveWindowDisplay(e);
            WINDOWS.put(winId, e);
            openWindowCount = WINDOWS.size();
            String logInst = effectiveInstanceId(e);
            AppLogStore.append(logInst, AppLogStore.CAT_EVENT, "wayland",
                "Opened window #" + winId + " · " + label + (appId != null && !appId.isEmpty() ? " (" + appId + ")" : ""));

            Context ctx = appCtx;
            if (ctx != null) {
                Activity fg = foregroundRef.get();
                if (fg != null && !fg.isFinishing()) {
                    launchWindow(fg, e);
                    if (!e.pendingBal && handoffWinId > 0) finishHandoff();
                } else {
                    e.pendingBal = true;
                    postBalNotif(ctx, e);
                    AppLogStore.append(logInst, AppLogStore.CAT_EVENT, "wayland",
                        "Deferred background window #" + winId + " (notification sent)");
                }
            }
            for (WindowListener l : WIN_LISTENERS) {
                try { l.onWindowOpened(winId, label, appId, logInst); } catch (Throwable ignored) {}
            }
            notifyWindowChanged(winId);
        });
    }

    static void onWindowClose(int winId) {
        MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            cancelLaunchWatchdog(e);
            WINDOWS.remove(winId);
            boolean hasNewer = false;
            for (int i = 0; i < WINDOWS.size(); i++) {
                WindowEntry c = WINDOWS.valueAt(i);
                if (c.parentWinId == winId) c.parentWinId = 0;
                if (c.winId > winId && !c.pendingBal) hasNewer = true;
            }
            openWindowCount = WINDOWS.size();
            cancelBalNotif(winId);
            if (e != null) {
                AppLogStore.append(effectiveInstanceId(e), AppLogStore.CAT_EVENT, "wayland", "Closed window #" + winId + " · " + e.title);
                long ageMs = SystemClock.uptimeMillis() - e.openTimeMs;
                boolean fgOrLaunching = (e.activity == null && !e.pendingBal)
                    || (e.activity != null && !e.activity.isFinishing() && !e.activity.isDestroyed()
                        && (e.activity == foregroundRef.get() || !e.activity.hasBeenResumed()));
                if (fgOrLaunching && DesktopLogic.shouldHoldSplashHandoff(
                        e.parentWinId, e.closeRequested, e.userInteracted, ageMs, hasNewer)) {
                    beginHandoff(winId, e.title, e.activity, e.launchMeta);
                } else if (e.activity != null) {
                    e.activity.closeFromServer();
                }
            }
            for (WindowListener l : WIN_LISTENERS) {
                try { l.onWindowClosed(winId); } catch (Throwable ignored) {}
            }
            notifyWindowChanged(winId);
        });
    }

    static void onWindowTitle(int winId, String title) {
        MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e == null) return;
            e.title = (title != null && !title.isEmpty()) ? title : ("Linux #" + winId);
            if (e.activity != null) e.activity.updateTitle(e.title);
            notifyWindowChanged(winId);
        });
    }

    static void onWindowAppId(int winId, String appId) {
        MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e == null) return;
            e.appId = appId != null ? appId : "";
            if (e.appKey.isEmpty() && e.parentWinId <= 0) {
                int prevS = e.scale120;
                int prevAppS = e.appScale120;
                String prevO = e.orientation;
                String prevI = e.imeMode;
                boolean prevNoAuto = e.disableAutoIme;
                String prevWs = e.windowSize;
                e.scale120 = 0;
                e.appScale120 = 0;
                e.orientation = "";
                e.imeMode = "";
                e.disableAutoIme = false;
                e.backMode = "";
                e.windowSize = "";
                resolveWindowDisplay(e);
                if (e.scale120 != prevS || e.appScale120 != prevAppS || !e.orientation.equals(prevO)
                        || !e.imeMode.equals(prevI) || e.disableAutoIme != prevNoAuto
                        || !e.windowSize.equals(prevWs)) {
                    applyWindowDisplay(e);
                }
            }
            notifyWindowChanged(winId);
        });
    }

    static void onWindowActivate(int winId) {
        MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e == null) return;
            if (bringToFront(foregroundRef.get(), e)) {
                for (WindowListener l : WIN_LISTENERS) {
                    try { l.onWindowActivated(winId, e.appKey, e.appId, e.instanceId); } catch (Throwable ignored) {}
                }
            }
        });
    }

    static void onWindowParent(int winId, int parentWinId) {
        MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e == null) return;
            if (parentWinId > 0 && (parentWinId == winId || isAncestor(winId, WINDOWS.get(parentWinId)))) return;
            e.parentWinId = Math.max(0, parentWinId);
            if (e.instanceId.isEmpty() && e.resolvedInstanceId.isEmpty()) resolveWindowInstanceFast(e);
            if (e.appKey.isEmpty() && e.parentWinId > 0) {
                WindowEntry p = WINDOWS.get(e.parentWinId);
                if (p != null) {
                    int ns = p.scale120 > 0 ? p.scale120 : e.scale120;
                    int nas = p.appScale120 > 0 ? p.appScale120 : e.appScale120;
                    String no = !p.orientation.isEmpty() ? p.orientation : e.orientation;
                    String ni = !p.imeMode.isEmpty() ? p.imeMode : e.imeMode;
                    boolean nna = p.disableAutoIme || e.disableAutoIme;
                    String nws = !p.windowSize.isEmpty() ? p.windowSize : e.windowSize;
                    if (e.backMode.isEmpty() && !p.backMode.isEmpty()) e.backMode = p.backMode;
                    if (ns != e.scale120 || nas != e.appScale120 || !no.equals(e.orientation)
                            || !ni.equals(e.imeMode) || nna != e.disableAutoIme || !nws.equals(e.windowSize)) {
                        e.scale120 = ns;
                        e.appScale120 = nas;
                        e.orientation = no;
                        e.imeMode = ni;
                        e.disableAutoIme = nna;
                        e.windowSize = nws;
                        applyWindowDisplay(e);
                    }
                }
            }
            if (e.parentWinId > 0 && isLiftEligible(e)) {
                Activity fg = foregroundRef.get();
                if (fg instanceof WaylandActivity && e.activity != fg) {
                    for (int i = 0; i < WINDOWS.size(); i++) {
                        WindowEntry cur = WINDOWS.valueAt(i);
                        if (cur.activity == fg && isAncestor(cur.winId, e)) {
                            maybeLiftChild(fg, cur, false);
                            break;
                        }
                    }
                }
            }
            notifyWindowChanged(winId);
        });
    }

    static void onWindowClientSize(int winId, int w, int h) {
        MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e == null) return;
            int cw = Math.max(0, w);
            int ch = Math.max(0, h);
            if (e.clientW == cw && e.clientH == ch) return;
            e.clientW = cw;
            e.clientH = ch;
            if (e.activity != null && !e.activity.isFinishing() && !e.activity.isDestroyed()) {
                e.activity.onClientSizeChanged(cw, ch);
            }
            notifyWindowChanged(winId);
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

    static void onPopupOpen(int popupId, int winId, int x, int y, int w, int h) {
        MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e == null || e.activity == null) return;
            POPUP_WIN.put(popupId, winId);
            e.activity.openPopup(popupId, x, y, w, h);
        });
    }

    static void onPopupClose(int popupId) {
        MAIN.post(() -> {
            Integer wid = POPUP_WIN.get(popupId);
            POPUP_WIN.remove(popupId);
            if (wid == null) return;
            WindowEntry e = WINDOWS.get(wid);
            if (e != null && e.activity != null) e.activity.closePopup(popupId);
        });
    }

    static void onPopupUpdate(int popupId, int x, int y, int w, int h) {
        MAIN.post(() -> {
            Integer wid = POPUP_WIN.get(popupId);
            if (wid == null) return;
            WindowEntry e = WINDOWS.get(wid);
            if (e != null && e.activity != null) e.activity.updatePopup(popupId, x, y, w, h);
        });
    }

    static void onPopupRaise(int popupId) {
        MAIN.post(() -> {
            Integer wid = POPUP_WIN.get(popupId);
            if (wid == null) return;
            WindowEntry e = WINDOWS.get(wid);
            if (e != null && e.activity != null) e.activity.raisePopup(popupId);
        });
    }

    static void onGuestClipboard(byte[] utf8) {
        MAIN.post(() -> {
            if (!started || utf8 == null || utf8.length == 0 || appCtx == null) return;
            String text = new String(utf8, StandardCharsets.UTF_8);
            try {
                ClipboardManager cm = (ClipboardManager) appCtx.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm == null) return;
                settingClip = true;
                try {
                    lastWrittenClipText = text;
                    cm.setPrimaryClip(ClipData.newPlainText("Oronix", text));
                    ClipDescription desc = cm.getPrimaryClipDescription();
                    lastWrittenClipTs = desc != null ? desc.getTimestamp() : -1L;
                    lastSeenClipTs = lastWrittenClipTs;
                    lastSeenClipText = text;
                } finally {
                    settingClip = false;
                }
            } catch (Throwable t) {
                Log.w(TAG, "setPrimaryClip failed: " + t);
            }
        });
    }

    static void onImeState(int winId, int state, int hint, int purpose, int curLogW, int curLogH) {
        MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e == null) return;
            int st = state & 3;
            boolean hasSurr = (state & 4) != 0;
            boolean suppressAuto = st != 0
                && DesktopLogic.isNonTextItemViewIme(hasSurr, hint, purpose, curLogW, curLogH);
            e.imeState = st == 0 ? 0 : 1;
            e.imeHint = hint;
            e.imePurpose = purpose;
            e.imeSuppressAuto = suppressAuto;
            if (e.activity != null) e.activity.onImeState(st, hint, purpose, suppressAuto);
        });
    }

    static void onImeSurrounding(int winId, byte[] utf8, int cursorByte, int anchorByte, int cause) {
        MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e != null && e.activity != null) {
                e.activity.onImeSurrounding(utf8, cursorByte, anchorByte, cause);
            }
        });
    }

    static void onImeCursor(int winId, int x, int y, int w, int h) {
        MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e != null && e.activity != null) e.activity.onImeCursor(x, y, w, h);
        });
    }

    static void onPointerLock(int winId, boolean locked) {
        MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e == null) return;
            e.pointerLocked = locked;
            if (e.activity != null) e.activity.onPointerLockChanged(locked);
        });
    }

    private static native int nativeGpuStatus();
    private static native String nativeGpuError();
    private static native boolean nativeStart(String path, int w, int h, int mmW, int mmH,
                                              int scale120, int refreshMhz, String customTurnipPath);
    private static native void nativeStop();
    private static native boolean nativeAttachSurface(
        int winId, Surface surface, int dispW, int dispH,
        int virtW, int virtH, int scale120, int flags);
    private static native void nativeDetachSurface(int winId);
    private static native boolean nativeAttachPopupSurface(int popupId, Surface surface, int w, int h);
    private static native void nativeDetachPopupSurface(int popupId);
    private static native boolean nativeDismissPopups(int winId);
    private static native void nativeSetFocus(int winId, boolean focused);
    private static native void nativeRequestClose(int winId);
    private static native void nativeVsync(int winId, int timeMs);
    private static native void nativePointer(int winId, int popupId, int kind, int timeMs, float x, float y, int arg);
    private static native void nativePointerRelative(int winId, float dx, float dy, long timeUs);
    private static native void nativePointerUnlock(int winId);
    private static native boolean nativeHasTouch(int winId);
    private static native boolean nativeHasTextInput(int winId);
    private static native boolean nativeHasTablet(int winId);
    private static native void nativeTouch(int winId, int popupId, int kind, int timeMs, int pid, float x, float y);
    private static native void nativeTablet(int winId, int popupId, int kind, int toolKind, int timeMs,
                                            float x, float y, float pressure, float distance,
                                            float tiltXDeg, float tiltYDeg, int buttons);
    private static native void nativeKey(int winId, int timeMs, int evdevKey, int state, int modsDepressed, int modsLocked);
    private static native void nativeSetHostClipboard(byte[] utf8);
    private static native void nativeImeUpdate(int winId, int delBefore, int delAfter,
                                               byte[] commitUtf8, byte[] preeditUtf8, int preeditCursor);
    private static native int nativeClientPid(int winId);
    private static native boolean nativeDndEnter(int winId, float x, float y, String[] mimes);
    private static native boolean nativeDndMotion(int winId, int timeMs, float x, float y);
    private static native void nativeDndLeave(int winId);
    private static native boolean nativeDndDrop(int winId, float x, float y,
                                                String[] mimes, byte[][] payloads, String[] filePaths);
}
