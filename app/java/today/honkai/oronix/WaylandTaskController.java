package today.honkai.oronix;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.SparseArray;
import android.widget.Toast;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

/**
 * Coordinates Android multi-task lifecycle for Wayland windows: foreground tracking,
 * parent-child task lifting, bring-to-front, BAL watchdog/notifications, and splash handoff.
 */
final class WaylandTaskController {
    private static final String BAL_CHANNEL_ID = "oronix_wl_win";
    private static final int BAL_NOTIF_BASE = 2000;
    private static final long HANDOFF_HOLD_MS = 3500L;
    private static final long LAUNCH_WATCHDOG_MS = 1500L;

    private static volatile WeakReference<Activity> foregroundRef = new WeakReference<>(null);
    private static Runnable pendingResumeTask;
    private static WeakReference<Activity> pendingResumeAct = new WeakReference<>(null);
    private static long activeSeq = 0;
    private static int lastAutoLiftId = 0;
    private static long lastAutoLiftMs = 0L;
    private static int handoffWinId = 0;
    private static String handoffTitle = "";
    private static WaylandActivity handoffActivity = null;
    private static WaylandWindowRegistry.PendingLaunch handoffLaunch = null;
    private static final Runnable handoffTimeoutTask = WaylandTaskController::finishHandoff;

    static Activity foregroundActivity() {
        return foregroundRef.get();
    }

    static void setForeground(Activity a, boolean resumed) {
        /* Clear synchronously on main thread to avoid a 1-frame BAL race when swiping away. */
        if (!resumed && Looper.myLooper() == Looper.getMainLooper()) {
            if (pendingResumeTask != null && pendingResumeAct.get() == a) {
                WaylandServer.MAIN.removeCallbacks(pendingResumeTask);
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
                WaylandWindowRegistry.WindowEntry resumedEntry = null;
                boolean launchedPending = false;
                SparseArray<WaylandWindowRegistry.WindowEntry> windows = WaylandWindowRegistry.WINDOWS;
                for (int i = 0; i < windows.size(); i++) {
                    WaylandWindowRegistry.WindowEntry e = windows.valueAt(i);
                    if (e.activity == a) {
                        e.lastActiveSeq = ++activeSeq;
                        resumedEntry = e;
                    } else if (e.pendingBal && e.activity == null) {
                        e.pendingBal = false;
                        launchWindow(a, e);
                        if (!e.pendingBal) {
                            launchedPending = true;
                            WaylandWindowRegistry.notifyWindowChanged(e.winId);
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
            if (pendingResumeTask != null) WaylandServer.MAIN.removeCallbacks(pendingResumeTask);
            pendingResumeTask = task;
            pendingResumeAct = new WeakReference<>(a);
        }
        WaylandServer.MAIN.post(task);
    }

    static void cancelLaunchWatchdog(WaylandWindowRegistry.WindowEntry e) {
        if (e != null && e.launchWatchdog != null) {
            WaylandServer.MAIN.removeCallbacks(e.launchWatchdog);
            e.launchWatchdog = null;
        }
    }

    static void moveWindowChainToBack(int winId, WaylandActivity act) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        SparseArray<WaylandWindowRegistry.WindowEntry> windows = WaylandWindowRegistry.WINDOWS;
        WaylandWindowRegistry.WindowEntry cur = winId > 0 ? windows.get(winId) : null;
        if (cur != null && cur.parentWinId > 0) {
            /* Prevent parent's onResume -> maybeLiftChild from immediately bouncing this child back up. */
            lastAutoLiftId = winId;
            lastAutoLiftMs = SystemClock.uptimeMillis();
            List<WaylandActivity> ancestors = new ArrayList<>();
            int pid = cur.parentWinId;
            for (int d = 0; d < windows.size() && pid > 0; d++) {
                WaylandWindowRegistry.WindowEntry p = windows.get(pid);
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

    private static Intent buildWindowIntent(Context ctx, int winId) {
        Intent intent = new Intent(ctx, WaylandActivity.class);
        intent.setData(Uri.parse("oronix-wl://win/" + winId));
        intent.putExtra(WaylandActivity.EXTRA_WIN_ID, winId);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT
            | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
            | Intent.FLAG_ACTIVITY_NEW_TASK);
        return intent;
    }

    private static boolean isLiftEligible(WaylandWindowRegistry.WindowEntry e) {
        if (e == null) return false;
        if (e.pendingBal) return true;
        return e.activity != null && !e.activity.isFinishing() && !e.activity.isDestroyed();
    }

    private static boolean isAncestor(int ancId, WaylandWindowRegistry.WindowEntry node) {
        SparseArray<WaylandWindowRegistry.WindowEntry> windows = WaylandWindowRegistry.WINDOWS;
        int cur = node != null ? node.parentWinId : 0;
        for (int d = 0; d < windows.size() && cur > 0; d++) {
            if (cur == ancId) return true;
            WaylandWindowRegistry.WindowEntry p = windows.get(cur);
            cur = p != null ? p.parentWinId : 0;
        }
        return false;
    }

    private static WaylandWindowRegistry.WindowEntry findTopmostChild(int rootId) {
        SparseArray<WaylandWindowRegistry.WindowEntry> windows = WaylandWindowRegistry.WINDOWS;
        int n = windows.size();
        if (rootId <= 0 || n <= 1) return null;
        int[] ids = new int[n];
        int[] pids = new int[n];
        long[] seqs = new long[n];
        int count = 0;
        for (int i = 0; i < n; i++) {
            WaylandWindowRegistry.WindowEntry e = windows.valueAt(i);
            if (!isLiftEligible(e)) continue;
            ids[count] = e.winId;
            pids[count] = e.parentWinId;
            seqs[count] = e.lastActiveSeq;
            count++;
        }
        int tid = DesktopLogic.topmostChildWindow(rootId, ids, pids, seqs, count);
        return tid > 0 ? windows.get(tid) : null;
    }

    /* shortcut: xdg-shell v3 has no modal flag, so any set_parent child stays above its parent;
     * restrict to modal-only if xdg-dialog-v1 is added later. */
    private static boolean maybeLiftChild(Activity fg, WaylandWindowRegistry.WindowEntry parent, boolean notify) {
        if (fg == null || fg.isFinishing() || fg.isDestroyed() || parent == null) return false;
        WaylandWindowRegistry.WindowEntry child = findTopmostChild(parent.winId);
        if (child == null || child == parent || child.activity == fg) return false;
        long now = SystemClock.uptimeMillis();
        if (child.winId == lastAutoLiftId && now - lastAutoLiftMs < 500L) return false;
        lastAutoLiftId = child.winId;
        lastAutoLiftMs = now;
        boolean ok = bringToFront(fg, child);
        Context appCtx = WaylandServer.appContext();
        if (ok && notify && appCtx != null && child.title != null && !child.title.isEmpty()) {
            Toast.makeText(appCtx, I18n.t(S.wl_toast_switched_child, child.title), Toast.LENGTH_SHORT).show();
        }
        return ok;
    }

    /** Must be called on the main thread while fg is in the foreground. */
    static boolean bringToFront(Activity fg, int winId) {
        WaylandWindowRegistry.WindowEntry e = winId > 0 ? WaylandWindowRegistry.WINDOWS.get(winId) : null;
        return e != null && bringToFront(fg, e);
    }

    @SuppressWarnings("deprecation")
    private static boolean bringToFront(Activity fg, WaylandWindowRegistry.WindowEntry e) {
        if (fg == null || fg.isFinishing() || fg.isDestroyed() || e == null) return false;
        WaylandWindowRegistry.WindowEntry top = findTopmostChild(e.winId);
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
                            WaylandClipboardBridge.syncClipboardFromAndroid(fg);
                            task.moveToFront();
                            Log.i(WaylandServer.TAG, "Activated window id=" + e.winId + " task=" + tid);
                            return true;
                        }
                    }
                }
            } catch (Throwable t) {
                Log.w(WaylandServer.TAG, "AppTask.moveToFront failed id=" + e.winId + ": " + t);
            }
            /* Omit MULTIPLE_TASK so Android reuses the existing oronix-wl://win/<id> task. */
            try {
                WaylandClipboardBridge.syncClipboardFromAndroid(fg);
                Intent intent = new Intent(fg, WaylandActivity.class);
                intent.setData(Uri.parse("oronix-wl://win/" + e.winId));
                intent.putExtra(WaylandActivity.EXTRA_WIN_ID, e.winId);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                    | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
                fg.startActivity(intent);
                return true;
            } catch (Throwable t) {
                Log.w(WaylandServer.TAG, "Fallback activate failed id=" + e.winId + ": " + t);
                return false;
            }
        }
        boolean wasBal = e.pendingBal;
        e.pendingBal = false;
        launchWindow(fg, e);
        if (wasBal != e.pendingBal) WaylandWindowRegistry.notifyWindowChanged(e.winId);
        return !e.pendingBal;
    }

    /** Must be called on the main thread while fg is in the foreground (e.g. ShortcutLaunchActivity). */
    static boolean launchPendingBalWindow(Activity fg, String instId, String appKey,
                                          String wmClass, String execBase) {
        SparseArray<WaylandWindowRegistry.WindowEntry> windows = WaylandWindowRegistry.WINDOWS;
        WaylandWindowRegistry.WindowEntry best = null;
        int bestScore = 0;
        for (int i = 0; i < windows.size(); i++) {
            WaylandWindowRegistry.WindowEntry e = windows.valueAt(i);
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
        SparseArray<WaylandWindowRegistry.WindowEntry> windows = WaylandWindowRegistry.WINDOWS;
        WaylandWindowRegistry.WindowEntry best = null;
        int bestScore = 0;
        for (int i = 0; i < windows.size(); i++) {
            WaylandWindowRegistry.WindowEntry e = windows.valueAt(i);
            int sc = DesktopLogic.matchWindowScore(
                e.instanceId, e.appKey, e.appId, instId, appKey, wmClass, execBase);
            if (sc > bestScore || (sc > 0 && sc == bestScore && e.lastActiveSeq > best.lastActiveSeq)) {
                best = e;
                bestScore = sc;
            }
        }
        return best != null && bringToFront(fg, best);
    }

    private static void launchWindow(Activity fg, WaylandWindowRegistry.WindowEntry e) {
        Context ctx = WaylandServer.appContext();
        if (ctx == null) return;
        cancelLaunchWatchdog(e);
        WaylandClipboardBridge.syncClipboardFromAndroid(fg);
        Intent intent = buildWindowIntent(ctx, e.winId);
        try {
            fg.startActivity(intent);
            Log.i(WaylandServer.TAG, "Opened window id=" + e.winId + " title=" + e.title);
            Runnable wd = () -> {
                WaylandWindowRegistry.WindowEntry cur = WaylandWindowRegistry.WINDOWS.get(e.winId);
                if (cur != e || cur.activity != null) return;
                cur.launchWatchdog = null;
                if (!cur.pendingBal) {
                    cur.pendingBal = true;
                    Context c = WaylandServer.appContext();
                    if (c != null) postBalNotif(c, cur);
                    AppLogStore.append(WaylandWindowRegistry.effectiveInstanceId(cur), AppLogStore.CAT_EVENT, "wayland",
                        "Window #" + cur.winId + " failed to attach UI (possibly blocked by BAL; notification sent)");
                    WaylandWindowRegistry.notifyWindowChanged(cur.winId);
                }
            };
            e.launchWatchdog = wd;
            WaylandServer.MAIN.postDelayed(wd, LAUNCH_WATCHDOG_MS);
        } catch (Throwable t) {
            Log.w(WaylandServer.TAG, "Failed to launch WaylandActivity id=" + e.winId + ": " + t);
            e.pendingBal = true;
            postBalNotif(ctx, e);
            WaylandWindowRegistry.notifyWindowChanged(e.winId);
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

    private static void postBalNotif(Context ctx, WaylandWindowRegistry.WindowEntry e) {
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
            Log.w(WaylandServer.TAG, "BAL notif failed: " + t);
        }
    }

    static void cancelBalNotif(int winId) {
        Context ctx = WaylandServer.appContext();
        if (ctx == null) return;
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(BAL_NOTIF_BASE + winId);
        } catch (Throwable ignored) {}
    }

    private static void beginHandoff(int winId, String title, WaylandActivity act,
                                     WaylandWindowRegistry.PendingLaunch meta) {
        finishHandoff();
        handoffWinId = winId;
        handoffTitle = title != null ? title : "";
        handoffActivity = act;
        if (act != null) act.markHandoffPending();
        if (meta != null) {
            WaylandWindowRegistry.PendingLaunch restored = new WaylandWindowRegistry.PendingLaunch(
                meta.instanceId, meta.appKey, meta.wmClass, meta.execBase, meta.title, meta.icon);
            handoffLaunch = restored;
            WaylandWindowRegistry.restorePendingLaunch(restored);
        }
        WaylandServer.MAIN.postDelayed(handoffTimeoutTask, HANDOFF_HOLD_MS);
    }

    private static void finishHandoff() {
        WaylandServer.MAIN.removeCallbacks(handoffTimeoutTask);
        WaylandActivity act = handoffActivity;
        WaylandWindowRegistry.PendingLaunch pl = handoffLaunch;
        handoffWinId = 0;
        handoffTitle = "";
        handoffActivity = null;
        handoffLaunch = null;
        if (pl != null) {
            WaylandWindowRegistry.removePendingLaunch(pl);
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

    static String tryRegisterHandoffActivity(int winId, WaylandActivity act) {
        if (winId > 0 && winId == handoffWinId) {
            handoffActivity = act;
            act.markHandoffPending();
            return !handoffTitle.isEmpty() ? handoffTitle : ("Linux #" + winId);
        }
        return null;
    }

    static void resetOnStop() {
        finishHandoff();
        lastAutoLiftId = 0;
        lastAutoLiftMs = 0L;
    }

    static void onWindowOpen(int winId, String title, String appId) {
        WaylandServer.MAIN.post(() -> {
            WaylandWindowRegistry.PendingLaunch pl = WaylandWindowRegistry.consumePendingLaunch(appId);
            String label = (title != null && !title.isEmpty()) ? title
                : ((appId != null && !appId.isEmpty()) ? appId
                    : ((pl != null && !pl.title.isEmpty()) ? pl.title : "Linux #" + winId));
            String instId = pl != null ? pl.instanceId : "";
            String appKey = pl != null ? pl.appKey : "";
            Bitmap icon = pl != null ? pl.icon : null;
            WaylandWindowRegistry.WindowEntry e = new WaylandWindowRegistry.WindowEntry(
                winId, label, instId, appKey, appId, icon);
            e.launchMeta = pl;
            e.lastActiveSeq = ++activeSeq;
            e.clientPid = WaylandServer.clientPid(winId);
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
            WaylandWindowRegistry.resolveWindowInstanceFast(e);
            WaylandWindowRegistry.resolveWindowDisplay(e);
            WaylandWindowRegistry.WINDOWS.put(winId, e);
            WaylandWindowRegistry.syncWindowCount();
            String logInst = WaylandWindowRegistry.effectiveInstanceId(e);
            AppLogStore.append(logInst, AppLogStore.CAT_EVENT, "wayland",
                "Opened window #" + winId + " · " + label + (appId != null && !appId.isEmpty() ? " (" + appId + ")" : ""));

            Context ctx = WaylandServer.appContext();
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
            WaylandWindowRegistry.notifyWindowOpened(winId, label, appId, logInst);
            WaylandWindowRegistry.notifyWindowChanged(winId);
        });
    }

    static void onWindowClose(int winId) {
        WaylandServer.MAIN.post(() -> {
            SparseArray<WaylandWindowRegistry.WindowEntry> windows = WaylandWindowRegistry.WINDOWS;
            WaylandWindowRegistry.WindowEntry e = windows.get(winId);
            cancelLaunchWatchdog(e);
            windows.remove(winId);
            boolean hasNewer = false;
            for (int i = 0; i < windows.size(); i++) {
                WaylandWindowRegistry.WindowEntry c = windows.valueAt(i);
                if (c.parentWinId == winId) c.parentWinId = 0;
                if (c.winId > winId && !c.pendingBal) hasNewer = true;
            }
            WaylandWindowRegistry.syncWindowCount();
            cancelBalNotif(winId);
            if (e != null) {
                AppLogStore.append(WaylandWindowRegistry.effectiveInstanceId(e), AppLogStore.CAT_EVENT, "wayland",
                    "Closed window #" + winId + " · " + e.title);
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
            WaylandWindowRegistry.notifyWindowClosed(winId);
            WaylandWindowRegistry.notifyWindowChanged(winId);
        });
    }

    static void onWindowActivate(int winId) {
        WaylandServer.MAIN.post(() -> {
            WaylandWindowRegistry.WindowEntry e = WaylandWindowRegistry.WINDOWS.get(winId);
            if (e == null) return;
            if (bringToFront(foregroundRef.get(), e)) {
                WaylandWindowRegistry.notifyWindowActivated(winId, e.appKey, e.appId, e.instanceId);
            }
        });
    }

    static void onWindowParent(int winId, int parentWinId) {
        WaylandServer.MAIN.post(() -> {
            SparseArray<WaylandWindowRegistry.WindowEntry> windows = WaylandWindowRegistry.WINDOWS;
            WaylandWindowRegistry.WindowEntry e = windows.get(winId);
            if (e == null) return;
            if (parentWinId > 0 && (parentWinId == winId || isAncestor(winId, windows.get(parentWinId)))) return;
            e.parentWinId = Math.max(0, parentWinId);
            if (e.instanceId.isEmpty() && e.resolvedInstanceId.isEmpty()) WaylandWindowRegistry.resolveWindowInstanceFast(e);
            if (e.appKey.isEmpty() && e.parentWinId > 0) {
                WaylandWindowRegistry.WindowEntry p = windows.get(e.parentWinId);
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
                        WaylandWindowRegistry.applyWindowDisplay(e);
                    }
                }
            }
            if (e.parentWinId > 0 && isLiftEligible(e)) {
                Activity fg = foregroundRef.get();
                if (fg instanceof WaylandActivity && e.activity != fg) {
                    for (int i = 0; i < windows.size(); i++) {
                        WaylandWindowRegistry.WindowEntry cur = windows.valueAt(i);
                        if (cur.activity == fg && isAncestor(cur.winId, e)) {
                            maybeLiftChild(fg, cur, false);
                            break;
                        }
                    }
                }
            }
            WaylandWindowRegistry.notifyWindowChanged(winId);
        });
    }
}
