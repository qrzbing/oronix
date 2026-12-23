package today.honkai.oronix;

import android.app.Activity;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.os.SystemClock;
import android.util.SparseArray;
import android.view.Surface;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Owns Wayland window and popup registries, pending launch metadata, PID/instance resolution,
 * display override inheritance/refresh, surface attach scaling, and window listeners.
 */
final class WaylandWindowRegistry {
    static final SparseArray<WindowEntry> WINDOWS = new SparseArray<>();
    static final SparseArray<Integer> POPUP_WIN = new SparseArray<>();
    static final List<PendingLaunch> PENDING_LAUNCHES = new ArrayList<>();
    static final CopyOnWriteArrayList<WaylandServer.WindowListener> WIN_LISTENERS = new CopyOnWriteArrayList<>();
    private static final ExecutorService INST_RESOLVE_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "WlInstResolve");
        t.setDaemon(true);
        return t;
    });

    private static volatile int openWindowCount = 0;
    private static long nextSurfaceGen = 0L;

    static final class PendingLaunch {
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

    static final class WindowEntry {
        final int winId;
        final String instanceId;
        final String appKey;
        Bitmap icon;
        boolean iconReal;
        String resolvedAppKey = "";
        String iconLookupKey = "";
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
        int modalMode = WaylandServer.MODAL_LEGACY_UNKNOWN;
        boolean legacyLiftDismissed;
        long lastLegacyLiftMs;
        long lastActiveSeq;
        WaylandActivity activity;
        WaylandWindowHost externalHost;
        WaylandWindowHost surfaceOwner;
        long surfaceGen;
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

    static void addWindowListener(WaylandServer.WindowListener l) {
        if (l != null) WIN_LISTENERS.addIfAbsent(l);
    }

    static void removeWindowListener(WaylandServer.WindowListener l) {
        if (l != null) WIN_LISTENERS.remove(l);
    }

    static void notifyWindowChanged(int winId) {
        for (WaylandServer.WindowListener l : WIN_LISTENERS) {
            try { l.onWindowChanged(winId); } catch (Throwable ignored) {}
        }
    }

    static void notifyWindowOpened(int winId, String label, String appId, String logInst) {
        for (WaylandServer.WindowListener l : WIN_LISTENERS) {
            try { l.onWindowOpened(winId, label, appId, logInst); } catch (Throwable ignored) {}
        }
    }

    static void notifyWindowClosed(int winId) {
        for (WaylandServer.WindowListener l : WIN_LISTENERS) {
            try { l.onWindowClosed(winId); } catch (Throwable ignored) {}
        }
    }

    static void notifyWindowActivated(int winId, String appKey, String appId, String instanceId) {
        for (WaylandServer.WindowListener l : WIN_LISTENERS) {
            try { l.onWindowActivated(winId, appKey, appId, instanceId); } catch (Throwable ignored) {}
        }
    }

    static int windowCount() { return openWindowCount; }
    static void resetWindowCount() { openWindowCount = 0; }
    static void syncWindowCount() { openWindowCount = WINDOWS.size(); }

    static WindowEntry getWindowEntry(int winId) {
        return winId > 0 ? WINDOWS.get(winId) : null;
    }

    static boolean hasWindow(int winId) {
        return winId > 0 && WINDOWS.get(winId) != null;
    }

    static WaylandWindowHost resolveHost(WindowEntry e) {
        if (e == null) return null;
        if (e.externalHost != null && e.externalHost.isHostAlive()) return e.externalHost;
        if (e.activity != null && e.activity.isHostAlive()) return e.activity;
        return null;
    }

    static List<ExternalDisplayLogic.WindowNode> snapshotWindowNodes() {
        List<ExternalDisplayLogic.WindowNode> out = new ArrayList<>(WINDOWS.size());
        for (int i = 0; i < WINDOWS.size(); i++) {
            WindowEntry e = WINDOWS.valueAt(i);
            if (e == null || e.winId <= 0) continue;
            out.add(new ExternalDisplayLogic.WindowNode(
                e.winId, e.parentWinId, e.modalMode, e.clientPid, e.isX11, e.lastActiveSeq));
        }
        return out;
    }

    static boolean bindExternalHost(int winId, WaylandWindowHost host) {
        WindowEntry e = winId > 0 ? WINDOWS.get(winId) : null;
        if (e == null || host == null) return false;
        e.externalHost = host;
        WaylandTaskController.cancelLaunchWatchdog(e);
        e.pendingBal = false;
        WaylandTaskController.cancelBalNotif(winId);
        notifyWindowChanged(winId);
        return true;
    }

    static void unbindExternalHost(int winId, WaylandWindowHost host) {
        WindowEntry e = winId > 0 ? WINDOWS.get(winId) : null;
        if (e != null && (host == null || e.externalHost == host)) {
            if (e.externalHost != null) {
                e.externalHost = null;
                notifyWindowChanged(winId);
            }
        }
    }

    static void unbindAllExternalHosts(WaylandWindowHost host) {
        for (int i = 0; i < WINDOWS.size(); i++) {
            WindowEntry e = WINDOWS.valueAt(i);
            if (e != null && e.externalHost != null && (host == null || e.externalHost == host)) {
                e.externalHost = null;
                notifyWindowChanged(e.winId);
            }
        }
    }

    static void detachAllLocalActivitiesForProjection() {
        List<WaylandActivity> toDetach = new ArrayList<>();
        for (int i = 0; i < WINDOWS.size(); i++) {
            WindowEntry e = WINDOWS.valueAt(i);
            if (e == null) continue;
            WaylandTaskController.cancelLaunchWatchdog(e);
            if (e.pendingBal) {
                e.pendingBal = false;
                notifyWindowChanged(e.winId);
            }
            WaylandTaskController.cancelBalNotif(e.winId);
            WaylandActivity act = e.activity;
            if (act != null) {
                if (e.surfaceOwner == act) {
                    Surface localSurf = (act.sv != null && act.sv.getHolder() != null)
                        ? act.sv.getHolder().getSurface() : null;
                    WaylandServer.setSoftCursor(e.winId, false);
                    WaylandServer.setVirtualModifiers(e.winId, 0);
                    WaylandServer.setFocus(e.winId, false);
                    detachSurface(e.winId, act, e.surfaceGen, localSurf);
                }
                toDetach.add(act);
            }
        }
        for (WaylandActivity act : toDetach) {
            act.detachForExternalProjection();
        }
    }

    static void clearPopupsForWindow(int winId) {
        if (winId <= 0) return;
        for (int i = POPUP_WIN.size() - 1; i >= 0; i--) {
            Integer wid = POPUP_WIN.valueAt(i);
            if (wid != null && wid == winId) POPUP_WIN.removeAt(i);
        }
    }

    static String effectiveInstanceId(WindowEntry e) {
        if (e == null) return "";
        return !e.instanceId.isEmpty() ? e.instanceId : e.resolvedInstanceId;
    }

    static String effectiveAppKey(WindowEntry e) {
        if (e == null) return "";
        return !e.appKey.isEmpty() ? e.appKey : (e.resolvedAppKey != null ? e.resolvedAppKey : "");
    }

    private static String normalizeAppId(String appId) {
        if (appId == null) return "";
        String s = appId.trim().toLowerCase(Locale.US);
        if (s.length() > 8 && s.endsWith(".desktop")) {
            s = s.substring(0, s.length() - 8).trim();
        }
        return s;
    }

    private static void syncLocalActivityIcon(WindowEntry e) {
        WaylandActivity act = e != null ? e.activity : null;
        if (act != null && !act.isFinishing() && !act.isDestroyed()) {
            act.updateTitle(e.title);
        }
    }

    private static boolean isDescendantOf(WindowEntry node, int ancWinId) {
        if (node == null || ancWinId <= 0 || node.winId == ancWinId) return false;
        int cur = node.parentWinId;
        int[] visited = new int[8];
        int visCount = 0;
        for (int hop = 0; hop < 8 && cur > 0; hop++) {
            if (cur == ancWinId) return true;
            if (cur == node.winId) return false;
            for (int v = 0; v < visCount; v++) {
                if (visited[v] == cur) return false;
            }
            visited[visCount++] = cur;
            WindowEntry p = WINDOWS.get(cur);
            if (p == null) return false;
            cur = p.parentWinId;
        }
        return false;
    }

    private static int siblingIconMatchRank(WindowEntry e, WindowEntry other) {
        if (e == null || other == null || other == e) return 0;
        String effInst = effectiveInstanceId(e);
        String oInst = effectiveInstanceId(other);
        if (!effInst.isEmpty() && !oInst.isEmpty() && !effInst.equals(oInst)) return 0;

        String effKey = effectiveAppKey(e);
        String oKey = effectiveAppKey(other);
        if (!effKey.isEmpty() && effKey.equalsIgnoreCase(oKey)) return 3;

        String normAid = normalizeAppId(e.appId);
        String oAid = normalizeAppId(other.appId);
        if (!normAid.isEmpty() && normAid.equals(oAid)) return 2;

        if (e.clientPid > 0 && other.clientPid == e.clientPid && !e.isX11 && !other.isX11) {
            boolean conflict = !normAid.isEmpty() && !oAid.isEmpty() && !normAid.equals(oAid);
            if (!conflict) return 1;
        }
        return 0;
    }

    private static void propagateIconToRelatives(WindowEntry src) {
        if (src == null || src.icon == null || !src.iconReal) return;
        String srcKey = effectiveAppKey(src);
        String srcAid = normalizeAppId(src.appId);
        for (int i = 0; i < WINDOWS.size(); i++) {
            WindowEntry other = WINDOWS.valueAt(i);
            if (other == null || other == src || other.iconReal) continue;
            boolean match = siblingIconMatchRank(other, src) > 0;
            if (!match && isDescendantOf(other, src.winId)) {
                String oAid = normalizeAppId(other.appId);
                boolean conflict = !srcAid.isEmpty() && !oAid.isEmpty() && !srcAid.equals(oAid);
                if (!conflict) match = true;
            }
            if (!match) continue;
            other.icon = src.icon;
            other.iconReal = true;
            if (other.appKey.isEmpty() && other.resolvedAppKey.isEmpty() && !srcKey.isEmpty()) {
                other.resolvedAppKey = srcKey;
            }
            syncLocalActivityIcon(other);
            notifyWindowChanged(other.winId);
        }
    }

    /**
     * 4-tier zero-main-thread-I/O window icon resolution (must be called on the main thread).
     * Tier 0: verify existing PendingLaunch bitmap against RAM MEM_ICONS (distinguishing cold monograms).
     * Tier 1: walk parent chain (<= 8 hops, cycle-guarded), preferring iconReal.
     * Tier 2: scan live siblings (same instance): effectiveAppKey > normalized appId > non-X11 clientPid.
     * Tier 3: RAM SCAN_CACHE + MEM_ICONS fast-path; else deduped async worker resolution.
     */
    static void resolveWindowIcon(WindowEntry e) {
        if (e == null) return;
        if (e.icon != null && e.iconReal) return;

        String effInst = effectiveInstanceId(e);
        String effKey = effectiveAppKey(e);
        if (e.icon != null && !e.iconReal && !effInst.isEmpty() && !effKey.isEmpty()) {
            if (AppCatalog.isMemCachedIcon(effInst, effKey, e.icon)) {
                e.iconReal = true;
                return;
            }
        }

        /* Tier 1: parent chain walk (<= 8 hops, cycle-guarded) preferring p.iconReal. */
        WindowEntry bestParent = null;
        int curParent = e.parentWinId;
        int[] visited = new int[8];
        int visCount = 0;
        for (int hop = 0; hop < 8 && curParent > 0; hop++) {
            if (curParent == e.winId) break;
            boolean seen = false;
            for (int v = 0; v < visCount; v++) {
                if (visited[v] == curParent) { seen = true; break; }
            }
            if (seen) break;
            visited[visCount++] = curParent;
            WindowEntry p = WINDOWS.get(curParent);
            if (p == null || p == e) break;
            if (e.appKey.isEmpty() && e.resolvedAppKey.isEmpty()) {
                String pk = effectiveAppKey(p);
                if (!pk.isEmpty()) e.resolvedAppKey = pk;
            }
            if (p.icon != null) {
                if (p.iconReal) {
                    bestParent = p;
                    break;
                }
                if (bestParent == null) bestParent = p;
            }
            curParent = p.parentWinId;
        }
        if (bestParent != null) {
            if (e.appKey.isEmpty() && e.resolvedAppKey.isEmpty()) {
                String pk = effectiveAppKey(bestParent);
                if (!pk.isEmpty()) e.resolvedAppKey = pk;
            }
            if (bestParent.iconReal) {
                e.icon = bestParent.icon;
                e.iconReal = true;
                syncLocalActivityIcon(e);
                return;
            } else if (e.icon == null) {
                e.icon = bestParent.icon;
                syncLocalActivityIcon(e);
            }
        }

        /* Tier 2: live sibling scan (same instance if both non-empty). */
        WindowEntry bestSibling = null;
        int bestRank = 0;
        for (int i = 0; i < WINDOWS.size(); i++) {
            WindowEntry other = WINDOWS.valueAt(i);
            if (other == null || other == e || other.icon == null) continue;
            int rank = siblingIconMatchRank(e, other);
            if (rank <= 0) continue;
            boolean better = bestSibling == null
                || (other.iconReal != bestSibling.iconReal ? other.iconReal
                    : (rank != bestRank ? rank > bestRank
                        : (other.lastActiveSeq != bestSibling.lastActiveSeq
                            ? other.lastActiveSeq > bestSibling.lastActiveSeq
                            : other.winId > bestSibling.winId)));
            if (better) {
                bestSibling = other;
                bestRank = rank;
            }
        }
        if (bestSibling != null) {
            if (e.appKey.isEmpty() && e.resolvedAppKey.isEmpty()) {
                String ok = effectiveAppKey(bestSibling);
                if (!ok.isEmpty()) e.resolvedAppKey = ok;
            }
            if (bestSibling.iconReal) {
                e.icon = bestSibling.icon;
                e.iconReal = true;
                syncLocalActivityIcon(e);
                return;
            } else if (e.icon == null) {
                e.icon = bestSibling.icon;
                syncLocalActivityIcon(e);
            }
        }

        /* Tier 3: RAM SCAN_CACHE + MEM_ICONS fast-path; else deduped async worker lookup. */
        effInst = effectiveInstanceId(e);
        if (effInst.isEmpty()) effInst = resolveWindowInstanceFast(e);
        if (effInst.isEmpty()) return;

        effKey = effectiveAppKey(e);
        if (effKey.isEmpty() && e.appId.isEmpty()) return;

        AppCatalog.LinuxApp cachedApp = AppCatalog.findCachedAppByWindow(effInst, effKey, e.appId);
        if (cachedApp != null) {
            if (e.appKey.isEmpty() && e.resolvedAppKey.isEmpty()
                    && cachedApp.key != null && !cachedApp.key.isEmpty()) {
                e.resolvedAppKey = cachedApp.key;
                effKey = cachedApp.key;
            }
            if (cachedApp.iconName != null && !cachedApp.iconName.isEmpty()) {
                Bitmap mem = AppCatalog.getMemCachedIcon(effInst, cachedApp.iconName);
                if (mem != null) {
                    e.icon = mem;
                    e.iconReal = true;
                    propagateIconToRelatives(e);
                    syncLocalActivityIcon(e);
                    return;
                }
            }
        }

        Context appCtx = WaylandServer.appContext();
        if (appCtx == null) return;
        String lookupKey = effInst + "|" + effKey + "|" + normalizeAppId(e.appId);
        if (lookupKey.equals(e.iconLookupKey)) return;
        e.iconLookupKey = lookupKey;

        final int wid = e.winId;
        final String reqInst = effInst;
        final String reqKey = effKey;
        final String reqAppId = e.appId;
        AppCatalog.resolveRealIconAsync(appCtx, reqInst, reqKey, reqAppId, bmp -> {
            if (bmp == null) return;
            WindowEntry latest = WINDOWS.get(wid);
            if (latest != e || latest.iconReal) return;
            latest.icon = bmp;
            latest.iconReal = true;
            if (latest.appKey.isEmpty() && latest.resolvedAppKey.isEmpty()) {
                AppCatalog.LinuxApp matched = AppCatalog.findCachedAppByWindow(reqInst, reqKey, reqAppId);
                if (matched != null && matched.key != null && !matched.key.isEmpty()) {
                    latest.resolvedAppKey = matched.key;
                }
            }
            propagateIconToRelatives(latest);
            syncLocalActivityIcon(latest);
            notifyWindowChanged(wid);
        });
    }

    /** Fast main-thread instance resolution without scanning /proc/maps; falls back to async PID lookup. */
    static String resolveWindowInstanceFast(WindowEntry e) {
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
        int clientPid = e.clientPid > 0 ? e.clientPid : WaylandServer.clientPid(e.winId);
        if (clientPid > 0) {
            if (e.clientPid <= 0) e.clientPid = clientPid;
            String xwlInst = LinuxService.xwaylandInstanceForPid(clientPid);
            if (!xwlInst.isEmpty()) {
                e.isX11 = true;
                e.resolvedInstanceId = xwlInst;
                return xwlInst;
            }
        }
        if (e.clientSid > 0) {
            String sidInst = LinuxService.xwaylandInstanceForPid(e.clientSid);
            if (!sidInst.isEmpty()) {
                e.isX11 = true;
                e.resolvedInstanceId = sidInst;
                return sidInst;
            }
        }
        String sole = LinuxService.soleRunningInstanceId();
        if (!sole.isEmpty()) {
            e.resolvedInstanceId = sole;
            return sole;
        }
        if (!e.instLookupStarted && clientPid > 0) {
            e.instLookupStarted = true;
            final int pid = clientPid;
            final int wid = e.winId;
            INST_RESOLVE_EXEC.execute(() -> {
                String found = LinuxService.instanceIdForPid(pid);
                if (found == null || found.isEmpty()) return;
                WaylandServer.MAIN.post(() -> {
                    WindowEntry latest = WINDOWS.get(wid);
                    if (latest != e || !latest.resolvedInstanceId.isEmpty()) return;
                    latest.resolvedInstanceId = found;
                    if (latest.appKey.isEmpty() && resolveWindowDisplay(latest)) applyWindowDisplay(latest);
                    if (!latest.iconReal) resolveWindowIcon(latest);
                    notifyWindowChanged(wid);
                });
            });
        }
        return "";
    }

    /** Must be called on the main thread. Returns windows sorted by lastActiveSeq descending. */
    static List<WaylandServer.WindowSnapshot> listWindows(String instIdFilter) {
        List<WaylandServer.WindowSnapshot> out = new ArrayList<>(WINDOWS.size());
        for (int i = 0; i < WINDOWS.size(); i++) {
            WindowEntry e = WINDOWS.valueAt(i);
            String instId = resolveWindowInstanceFast(e);
            if (instIdFilter != null && !instIdFilter.isEmpty() && !instIdFilter.equals(instId)) continue;
            boolean hasAct = e.activity != null && !e.activity.isFinishing() && !e.activity.isDestroyed();
            boolean projected = e.externalHost != null && e.externalHost.isHostAlive()
                && ExternalDisplayController.getInstance().getProjectedWinId() == e.winId;
            out.add(new WaylandServer.WindowSnapshot(e.winId, e.title, e.appId, e.appKey, instId,
                e.parentWinId, e.modalMode, e.clientPid, e.clientPgid, e.clientSid, e.isX11,
                hasAct, projected, e.pendingBal, e.closeRequested, e.lastActiveSeq, e.icon,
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

    static PendingLaunch consumePendingLaunch(String appId) {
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

    static void restorePendingLaunch(PendingLaunch pl) {
        synchronized (PENDING_LAUNCHES) {
            PENDING_LAUNCHES.add(pl);
        }
    }

    static void removePendingLaunch(PendingLaunch pl) {
        synchronized (PENDING_LAUNCHES) {
            PENDING_LAUNCHES.remove(pl);
        }
    }

    static void onServerStarted() {
        WaylandServer.MAIN.post(() -> ExternalDisplayController.getInstance().onWaylandServerStarted());
    }

    static void clearAllOnStop() {
        ExternalDisplayController.getInstance().onWaylandServerStopped();
        POPUP_WIN.clear();
        for (int i = 0; i < WINDOWS.size(); i++) {
            WindowEntry e = WINDOWS.valueAt(i);
            WaylandTaskController.cancelLaunchWatchdog(e);
            WaylandTaskController.cancelBalNotif(e.winId);
            e.externalHost = null;
            e.surfaceOwner = null;
            e.surfaceGen = 0L;
            if (e.activity != null) e.activity.closeFromServer();
        }
        WINDOWS.clear();
    }

    static Bitmap getWindowIcon(int winId) {
        WindowEntry e = WINDOWS.get(winId);
        return e != null ? e.icon : null;
    }

    static String registerActivity(int winId, WaylandActivity act) {
        if (ExternalDisplayController.isProjecting()) {
            return null;
        }
        WindowEntry e = WINDOWS.get(winId);
        if (e == null) {
            return WaylandTaskController.tryRegisterHandoffActivity(winId, act);
        }
        if (e.externalHost != null) {
            return null;
        }
        WaylandTaskController.cancelLaunchWatchdog(e);
        e.activity = act;
        e.pendingBal = false;
        applyOrientation(act, e.orientation, false);
        WaylandTaskController.cancelBalNotif(winId);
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

    static String effectiveWindowSize(WindowEntry e) {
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
        if (e == null || e.externalHost != null) return;
        String effWinSize = effectiveWindowSize(e);
        boolean isLive = e.liveWindowSize != null;
        int appExplicitS120 = e.appScale120;
        int fallbackS120 = e.scale120 > 0 ? e.scale120
            : (density > 0f ? WaylandServer.scale120FromDensity(density) : WaylandServer.dispScale120());
        int s120 = DesktopLogic.effectiveViewportScale120(effWinSize, appExplicitS120, fallbackS120, isLive);
        e.surfaceOwner = e.activity;
        e.surfaceGen = ++nextSurfaceGen;
        WaylandServer.attachSurfaceNative(winId, surface, dispW, dispH, virtW, virtH, s120,
            unmaximized ? WaylandServer.WIN_FLAG_UNMAXIMIZED : 0);
    }

    static long attachExternalSurface(int winId, WaylandWindowHost host, Surface surface,
                                      int dispW, int dispH, int virtW, int virtH, int scale120) {
        WindowEntry e = winId > 0 ? WINDOWS.get(winId) : null;
        if (e == null || host == null || surface == null || !surface.isValid() || dispW <= 0 || dispH <= 0) {
            return 0L;
        }
        if (e.externalHost != host) e.externalHost = host;
        long gen = ++nextSurfaceGen;
        e.surfaceOwner = host;
        e.surfaceGen = gen;
        int s120 = scale120 >= 120 ? scale120 : 120;
        WaylandServer.attachSurfaceNative(winId, surface, dispW, dispH, virtW, virtH, s120,
            WaylandServer.WIN_FLAG_EXTERNAL_VSYNC);
        return gen;
    }

    static boolean detachSurface(int winId, WaylandWindowHost caller, long expectedGen, Surface expectedSurface) {
        if (winId <= 0) return false;
        WindowEntry e = WINDOWS.get(winId);
        if (e == null) {
            return expectedSurface != null && WaylandServer.detachSurfaceIfMatch(winId, expectedSurface);
        }
        if (caller != null && e.surfaceOwner != null && e.surfaceOwner != caller) {
            return false;
        }
        if (expectedGen > 0L && e.surfaceGen != 0L && e.surfaceGen != expectedGen) {
            return false;
        }
        boolean detached;
        if (expectedSurface != null) {
            detached = WaylandServer.detachSurfaceIfMatch(winId, expectedSurface);
        } else {
            WaylandServer.detachSurface(winId);
            detached = true;
        }
        if (caller == null || e.surfaceOwner == caller) {
            boolean matchesGen = expectedGen > 0L && e.surfaceGen == expectedGen;
            if (detached || matchesGen) {
                if (expectedGen <= 0L || e.surfaceGen == expectedGen) {
                    e.surfaceOwner = null;
                    e.surfaceGen = 0L;
                }
            }
        }
        return detached;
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

    static void applyWindowDisplay(WindowEntry e) {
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

    static boolean resolveWindowDisplay(WindowEntry e) {
        Context ctx = WaylandServer.appContext();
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
        WaylandServer.MAIN.post(() -> {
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

    static void refreshDisplaySettings() {
        WaylandServer.MAIN.post(() -> {
            for (int i = 0; i < WINDOWS.size(); i++) {
                WaylandActivity act = WINDOWS.valueAt(i).activity;
                if (act != null && !act.isFinishing() && !act.isDestroyed()) act.applyDisplaySettings();
            }
            ExternalDisplayController.getInstance().onDisplaySettingsChanged();
        });
    }

    static boolean markCloseRequested(int winId) {
        WindowEntry e = WINDOWS.get(winId);
        boolean notify = e != null && !e.closeRequested;
        if (e != null) e.closeRequested = true;
        return notify;
    }

    static void markInteracted(int winId) {
        WindowEntry e = WINDOWS.get(winId);
        if (e != null) e.userInteracted = true;
    }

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

    static boolean isX11Window(int winId) {
        WindowEntry e = winId > 0 ? WINDOWS.get(winId) : null;
        if (e != null && e.isX11) return true;
        int pid = (e != null && e.clientPid > 0) ? e.clientPid : WaylandServer.clientPid(winId);
        boolean x11 = pid > 0 && !LinuxService.xwaylandInstanceForPid(pid).isEmpty();
        if (!x11 && e != null && e.clientSid > 0) {
            x11 = !LinuxService.xwaylandInstanceForPid(e.clientSid).isEmpty();
        }
        if (e != null && x11) e.isX11 = true;
        return x11;
    }

    static String resolveInstanceIdForWindow(int winId) {
        String id = instanceIdForWindow(winId);
        if (!id.isEmpty()) return id;
        WindowEntry e = winId > 0 ? WINDOWS.get(winId) : null;
        if (e != null) {
            id = resolveWindowInstanceFast(e);
            if (!id.isEmpty()) return id;
        } else if (winId > 0) {
            int pid = WaylandServer.clientPid(winId);
            if (pid > 0) {
                id = LinuxService.xwaylandInstanceForPid(pid);
                if (!id.isEmpty()) return id;
            }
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

    static void onWindowTitle(int winId, String title) {
        WaylandServer.MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e == null) return;
            e.title = (title != null && !title.isEmpty()) ? title : ("Linux #" + winId);
            WaylandWindowHost host = resolveHost(e);
            if (host != null) host.onHostTitleChanged(winId, e.title);
            notifyWindowChanged(winId);
        });
    }

    static void onWindowAppId(int winId, String appId) {
        WaylandServer.MAIN.post(() -> {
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
            if (!e.iconReal) resolveWindowIcon(e);
            notifyWindowChanged(winId);
        });
    }

    static void onWindowClientSize(int winId, int w, int h) {
        WaylandServer.MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e == null) return;
            int cw = Math.max(0, w);
            int ch = Math.max(0, h);
            if (e.clientW == cw && e.clientH == ch) return;
            e.clientW = cw;
            e.clientH = ch;
            WaylandWindowHost host = resolveHost(e);
            if (host != null) host.onHostClientSizeChanged(winId, cw, ch);
            notifyWindowChanged(winId);
        });
    }

    static void onRequestVsync(int winId) {
        WaylandServer.MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e == null) return;
            WaylandWindowHost host = resolveHost(e);
            if (host != null) {
                e.vsyncPending = false;
                host.onHostRequestVsync(winId);
            } else {
                e.vsyncPending = true;
            }
        });
    }

    static void onPopupOpen(int popupId, int winId, int x, int y, int w, int h) {
        WaylandServer.MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            WaylandWindowHost host = resolveHost(e);
            if (host == null) return;
            POPUP_WIN.put(popupId, winId);
            host.onHostPopupOpen(winId, popupId, x, y, w, h);
        });
    }

    static void onPopupClose(int popupId) {
        WaylandServer.MAIN.post(() -> {
            Integer wid = POPUP_WIN.get(popupId);
            POPUP_WIN.remove(popupId);
            if (wid == null) return;
            WindowEntry e = WINDOWS.get(wid);
            WaylandWindowHost host = resolveHost(e);
            if (host != null) host.onHostPopupClose(wid, popupId);
        });
    }

    static void onPopupUpdate(int popupId, int x, int y, int w, int h) {
        WaylandServer.MAIN.post(() -> {
            Integer wid = POPUP_WIN.get(popupId);
            if (wid == null) return;
            WindowEntry e = WINDOWS.get(wid);
            WaylandWindowHost host = resolveHost(e);
            if (host != null) host.onHostPopupUpdate(wid, popupId, x, y, w, h);
        });
    }

    static void onPopupRaise(int popupId) {
        WaylandServer.MAIN.post(() -> {
            Integer wid = POPUP_WIN.get(popupId);
            if (wid == null) return;
            WindowEntry e = WINDOWS.get(wid);
            WaylandWindowHost host = resolveHost(e);
            if (host != null) host.onHostPopupRaise(wid, popupId);
        });
    }

    static void onImeState(int winId, int state, int hint, int purpose, int curLogW, int curLogH) {
        WaylandServer.MAIN.post(() -> {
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
            WaylandWindowHost host = resolveHost(e);
            if (host != null) host.onHostImeState(winId, st, hint, purpose, suppressAuto);
        });
    }

    static void onImeSurrounding(int winId, byte[] utf8, int cursorByte, int anchorByte, int cause) {
        WaylandServer.MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            WaylandWindowHost host = resolveHost(e);
            if (host != null) {
                host.onHostImeSurrounding(winId, utf8, cursorByte, anchorByte, cause);
            }
        });
    }

    static void onImeCursor(int winId, int x, int y, int w, int h) {
        WaylandServer.MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            WaylandWindowHost host = resolveHost(e);
            if (host != null) host.onHostImeCursor(winId, x, y, w, h);
        });
    }

    static void onPointerLock(int winId, boolean locked) {
        WaylandServer.MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e == null) return;
            e.pointerLocked = locked;
            WaylandWindowHost host = resolveHost(e);
            if (host != null) host.onHostPointerLockChanged(winId, locked);
        });
    }

    static void onWindowModal(int winId, int modalMode) {
        WaylandServer.MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e == null) return;
            int mode = modalMode == WaylandServer.MODAL_EXPLICIT_TRUE
                ? WaylandServer.MODAL_EXPLICIT_TRUE
                : (modalMode == WaylandServer.MODAL_EXPLICIT_FALSE
                    ? WaylandServer.MODAL_EXPLICIT_FALSE
                    : WaylandServer.MODAL_LEGACY_UNKNOWN);
            if (e.modalMode == mode) return;
            e.modalMode = mode;
            if (mode != WaylandServer.MODAL_LEGACY_UNKNOWN) {
                e.legacyLiftDismissed = false;
                e.lastLegacyLiftMs = 0L;
            }
            WaylandTaskController.onModalChanged(winId, mode);
            notifyWindowChanged(winId);
        });
    }
}
