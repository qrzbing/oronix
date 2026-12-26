package today.honkai.oronix.display;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.os.Looper;
import android.os.SystemClock;
import android.util.SparseArray;
import android.view.Surface;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.input.ImePolicyLogic;

/**
 * Owns Wayland window and popup registries, pending launch metadata, PID/instance resolution,
 * surface ownership/generation tracking, and window listeners. Delegates icon resolution to
 * WindowIconResolver and per-window display override inheritance to WindowDisplayOverrides.
 */
public final class WaylandWindowRegistry {
    static final SparseArray<WindowEntry> WINDOWS = new SparseArray<>();
    static final SparseArray<Integer> POPUP_WIN = new SparseArray<>();
    static final List<PendingLaunch> PENDING_LAUNCHES = new ArrayList<>();
    static final CopyOnWriteArrayList<WaylandServer.WindowListener> WIN_LISTENERS = new CopyOnWriteArrayList<>();

    private static final ExecutorService INST_RESOLVE_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "WlInstResolve");
        t.setDaemon(true);
        return t;
    });

    public interface DesktopHostBridge {
        boolean isDesktopHostAlive();
        default boolean isDesktopResumed() { return false; }
        Activity getDesktopHostActivity();
        default String getDesktopInstanceId() { return ""; }
        default boolean acceptsWindowForInstance(String winInstId) { return true; }
        void onDesktopWindowOpened(int winId);
        void onDesktopWindowMetaChanged(int winId);
        void onDesktopWindowClientSizeChanged(int winId, int clientW, int clientH);
        void onDesktopWindowClosed(int winId);
        void onDesktopWindowActivateRequested(int winId);
        void onDesktopPopupOpened(int winId, int popupId, int x, int y, int w, int h);
        void onDesktopPopupClosed(int winId, int popupId);
        void onDesktopImeState(int winId, int state, int hint, int purpose, boolean suppressAuto);
        void onDesktopImeSurrounding(int winId, byte[] utf8, int cursorByte, int anchorByte, int cause);
        void onDesktopImeCursor(int winId, int x, int y, int w, int h);
        void onDesktopPointerLockChanged(int winId, boolean locked);
        void onDesktopReattachWindow(int winId);
        void onDesktopDisplaySettingsChanged();
        void onDesktopServerStopped();
    }

    private static final WindowIconResolver ICON_RESOLVER = new WindowIconResolver(new WindowIconResolver.Host() {
        @Override public WindowEntry getWindow(int winId) { return getWindowEntry(winId); }
        @Override public int windowCount() { return WINDOWS.size(); }
        @Override public WindowEntry windowAt(int index) { return WINDOWS.valueAt(index); }
        @Override public String resolveInstanceFast(WindowEntry entry) { return resolveWindowInstanceFast(entry); }
        @Override public void onWindowIconUpdated(WindowEntry entry, boolean notifyListeners) {
            if (entry != null && entry.icon != null) entry.iconGen++;
            syncLocalActivityIcon(entry);
            if (entry != null) {
                DesktopHostBridge dh = activeDesktopHost();
                if (dh != null && entry.externalHost == null && !isStreamingWindow(entry.winId)) {
                    dh.onDesktopWindowMetaChanged(entry.winId);
                }
            }
            if (notifyListeners && entry != null) notifyWindowChanged(entry.winId);
        }
    });

    private static final class WinX11Meta {
        final boolean isX11;
        final String instId;
        final String title;
        final String appId;
        final int clientW;
        final int clientH;

        WinX11Meta(boolean isX11, String instId, String title, String appId, int clientW, int clientH) {
            this.isX11 = isX11;
            this.instId = instId != null ? instId : "";
            this.title = title != null ? title : "";
            this.appId = appId != null ? appId : "";
            this.clientW = Math.max(0, clientW);
            this.clientH = Math.max(0, clientH);
        }
    }

    private static volatile int openWindowCount = 0;
    private static volatile DesktopHostBridge desktopHost = null;
    private static final Set<Integer> STREAMING_WIN_IDS = ConcurrentHashMap.newKeySet();
    private static final ConcurrentHashMap<Integer, WinX11Meta> WIN_X11_CACHE = new ConcurrentHashMap<>();
    private static long nextSurfaceGen = 0L;

    static final class PendingLaunch {
        final String instanceId, appKey, wmClass, execBase, title;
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
        final String instanceId, appKey;
        final long openTimeMs = SystemClock.uptimeMillis();
        final WindowDisplayOverrides display = new WindowDisplayOverrides();
        Bitmap icon;
        boolean iconReal;
        int iconGen;
        String resolvedAppKey = "", iconLookupKey = "", resolvedInstanceId = "";
        PendingLaunch launchMeta;
        String appId, title;
        int clientW, clientH, parentWinId;
        int modalMode = WaylandServer.MODAL_LEGACY_UNKNOWN;
        boolean legacyLiftDismissed, vsyncPending, pendingBal, userInteracted, closeRequested;
        boolean isX11, instLookupStarted, imeSuppressAuto;
        long lastLegacyLiftMs, lastActiveSeq, surfaceGen;
        int clientPid, clientPgid, clientSid, imeHint, imePurpose;
        volatile int imeState;
        volatile boolean pointerLocked;
        WaylandActivity activity;
        WaylandWindowHost externalHost, surfaceOwner;
        Runnable launchWatchdog;

        WindowEntry(int winId, String title, String instanceId, String appKey, String appId, Bitmap icon) {
            this.winId = winId;
            this.title = title;
            this.instanceId = instanceId != null ? instanceId : "";
            this.appKey = appKey != null ? appKey : "";
            this.appId = appId != null ? appId : "";
            this.icon = icon;
            this.iconGen = icon != null ? 1 : 0;
        }
    }

    public static void addWindowListener(WaylandServer.WindowListener l) { if (l != null) WIN_LISTENERS.addIfAbsent(l); }
    public static void removeWindowListener(WaylandServer.WindowListener l) { if (l != null) WIN_LISTENERS.remove(l); }
    public static void notifyWindowChanged(int winId) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            WaylandServer.MAIN.post(() -> notifyWindowChanged(winId));
            return;
        }
        for (WaylandServer.WindowListener l : WIN_LISTENERS) {
            try { l.onWindowChanged(winId); } catch (Throwable ignored) {}
        }
    }
    static void notifyWindowOpened(int winId, String label, String appId, String logInst) { for (WaylandServer.WindowListener l : WIN_LISTENERS) { try { l.onWindowOpened(winId, label, appId, logInst); } catch (Throwable ignored) {} } }
    static void notifyWindowClosed(int winId) { for (WaylandServer.WindowListener l : WIN_LISTENERS) { try { l.onWindowClosed(winId); } catch (Throwable ignored) {} } }
    static void notifyWindowActivated(int winId, String appKey, String appId, String instanceId) { for (WaylandServer.WindowListener l : WIN_LISTENERS) { try { l.onWindowActivated(winId, appKey, appId, instanceId); } catch (Throwable ignored) {} } }

    public static int windowCount() { return openWindowCount; }
    public static void resetWindowCount() { openWindowCount = 0; }
    static void syncWindowCount() { openWindowCount = WINDOWS.size(); }
    static WindowEntry getWindowEntry(int winId) { return winId > 0 ? WINDOWS.get(winId) : null; }
    static boolean hasWindow(int winId) { return winId > 0 && WINDOWS.get(winId) != null; }
    public static boolean isWindowOpen(int winId) {
        if (winId <= 0) return false;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            return WIN_X11_CACHE.containsKey(winId);
        }
        return WINDOWS.get(winId) != null;
    }
    public static Bitmap getWindowIcon(int winId) { WindowEntry e = WINDOWS.get(winId); return e != null ? e.icon : null; }
    public static int getWindowIconGen(int winId) { WindowEntry e = WINDOWS.get(winId); return e != null ? e.iconGen : 0; }
    public static int getWindowImeState(int winId) { WindowEntry e = WINDOWS.get(winId); return e != null ? e.imeState : 0; }
    public static int getWindowImeHint(int winId) { WindowEntry e = WINDOWS.get(winId); return e != null ? e.imeHint : 0; }
    public static int getWindowImePurpose(int winId) { WindowEntry e = WINDOWS.get(winId); return e != null ? e.imePurpose : 0; }
    public static boolean isWindowImeSuppressAuto(int winId) { WindowEntry e = WINDOWS.get(winId); return e != null && e.imeSuppressAuto; }

    public static void registerDesktopHost(DesktopHostBridge host) {
        desktopHost = host;
    }

    public static void unregisterDesktopHost(DesktopHostBridge host) {
        if (host == null || desktopHost == host) {
            desktopHost = null;
        }
    }

    public static DesktopHostBridge activeDesktopHost() {
        DesktopHostBridge h = desktopHost;
        return (h != null && h.isDesktopHostAlive()) ? h : null;
    }

    public static boolean isDesktopHostActive() {
        return activeDesktopHost() != null;
    }

    public static boolean isDesktopHosted(int winId) {
        DesktopHostBridge dh = activeDesktopHost();
        if (dh == null) return false;
        WindowEntry e = getWindowEntry(winId);
        return e != null && e.externalHost == null && !isStreamingWindow(winId)
            && dh.acceptsWindowForInstance(resolveWindowInstanceFast(e));
    }
    public static String windowTitle(int winId) {
        if (winId <= 0) return "";
        if (Looper.myLooper() != Looper.getMainLooper()) {
            WinX11Meta meta = WIN_X11_CACHE.get(winId);
            return meta != null ? meta.title : "";
        }
        WindowEntry e = getWindowEntry(winId);
        return e != null && e.title != null ? e.title : "";
    }
    public static String windowAppId(int winId) {
        if (winId <= 0) return "";
        if (Looper.myLooper() != Looper.getMainLooper()) {
            WinX11Meta meta = WIN_X11_CACHE.get(winId);
            return meta != null ? meta.appId : "";
        }
        WindowEntry e = getWindowEntry(winId);
        return e != null && e.appId != null ? e.appId : "";
    }
    public static int windowClientWidth(int winId) {
        if (winId <= 0) return 0;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            WinX11Meta meta = WIN_X11_CACHE.get(winId);
            return meta != null ? meta.clientW : 0;
        }
        WindowEntry e = getWindowEntry(winId);
        return e != null ? e.clientW : 0;
    }
    public static int windowClientHeight(int winId) {
        if (winId <= 0) return 0;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            WinX11Meta meta = WIN_X11_CACHE.get(winId);
            return meta != null ? meta.clientH : 0;
        }
        WindowEntry e = getWindowEntry(winId);
        return e != null ? e.clientH : 0;
    }
    public static boolean hasParentWindow(int winId) { WindowEntry e = getWindowEntry(winId); return e != null && e.parentWinId > 0 && WINDOWS.get(e.parentWinId) != null; }
    static String effectiveInstanceId(WindowEntry e) { return e == null ? "" : (!e.instanceId.isEmpty() ? e.instanceId : e.resolvedInstanceId); }
    static String effectiveAppKey(WindowEntry e) { return e == null ? "" : (!e.appKey.isEmpty() ? e.appKey : (e.resolvedAppKey != null ? e.resolvedAppKey : "")); }
    public static String effectiveWindowSize(WindowEntry e) { return e != null ? e.display.effectiveWindowSize() : ""; }
    public static String effectiveWindowSize(int winId) { return effectiveWindowSize(getWindowEntry(winId)); }
    static void resolveWindowIcon(WindowEntry e) { ICON_RESOLVER.resolve(e); }
    static boolean resolveWindowDisplay(WindowEntry e) { return WindowDisplayOverrides.resolve(e, WINDOWS); }
    public static void applyOrientation(Activity act, String orient, boolean allowReset) { WindowDisplayOverrides.applyOrientation(act, orient, allowReset); }
    static void applyWindowDisplay(WindowEntry e) { WindowDisplayOverrides.applyWindowDisplay(e); }
    public static boolean isWindowImeOverlay(Context ctx, int winId) { return WindowDisplayOverrides.isWindowImeOverlay(ctx, getWindowEntry(winId)); }
    public static String windowImeLayoutMode(Context ctx, int winId) { return WindowDisplayOverrides.resolveWindowImeLayoutMode(ctx, getWindowEntry(winId)); }
    public static String windowImeAutoShow(Context ctx, int winId) { return WindowDisplayOverrides.resolveWindowImeAutoShow(ctx, getWindowEntry(winId)); }
    public static String windowHwKbdMode(Context ctx, int winId, String displayOverride) { return WindowDisplayOverrides.resolveWindowHwKbdMode(ctx, getWindowEntry(winId), displayOverride); }
    public static boolean windowHwKbdAutoShow(Context ctx, int winId) { return WindowDisplayOverrides.resolveWindowHwKbdAutoShow(ctx, getWindowEntry(winId)); }
    public static String windowFloatingBtnMode(Context ctx, int winId) { return WindowDisplayOverrides.resolveWindowFloatingBtnMode(ctx, getWindowEntry(winId)); }
    public static String windowImeDismissPolicy(Context ctx, int winId) { return WindowDisplayOverrides.resolveWindowImeDismissPolicy(ctx, getWindowEntry(winId)); }
    public static boolean isWindowImeActive(int winId) { WindowEntry e = getWindowEntry(winId); return e != null && e.imeState > 0; }
    public static boolean isWindowPointerLocked(int winId) { WindowEntry e = getWindowEntry(winId); return e != null && e.pointerLocked; }
    public static String windowBackMode(Context ctx, int winId) { return WindowDisplayOverrides.resolveWindowBackMode(ctx, getWindowEntry(winId)); }
    public static void markInteracted(int winId) {
        if (Looper.myLooper() != Looper.getMainLooper()) return;
        WindowEntry e = WINDOWS.get(winId);
        if (e != null) e.userInteracted = true;
    }

    public static boolean markCloseRequested(int winId) {
        if (Looper.myLooper() != Looper.getMainLooper()) return false;
        WindowEntry e = WINDOWS.get(winId);
        boolean notify = e != null && !e.closeRequested;
        if (e != null) e.closeRequested = true;
        return notify;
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
            if (e != null && e.winId > 0) {
                out.add(new ExternalDisplayLogic.WindowNode(
                    e.winId, e.parentWinId, e.modalMode, e.clientPid, e.isX11, e.lastActiveSeq));
            }
        }
        return out;
    }

    public static boolean isExternallyHosted(int winId) {
        WindowEntry e = getWindowEntry(winId);
        return e != null && e.externalHost != null;
    }

    static boolean bindExternalHost(int winId, WaylandWindowHost host) {
        WindowEntry e = getWindowEntry(winId);
        if (e == null || host == null) return false;
        e.externalHost = host;
        STREAMING_WIN_IDS.remove(winId);
        WaylandTaskController.cancelLaunchWatchdog(e);
        e.pendingBal = false;
        WaylandTaskController.cancelBalNotif(winId);
        notifyWindowChanged(winId);
        return true;
    }

    static void unbindExternalHost(int winId, WaylandWindowHost host) {
        WindowEntry e = getWindowEntry(winId);
        if (e != null && e.externalHost != null && (host == null || e.externalHost == host)) {
            e.externalHost = null;
            notifyWindowChanged(winId);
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
        detachLocalActivitiesForHost(null);
    }

    private static void detachLocalActivitiesForHost(String instanceIdFilter) {
        List<WaylandActivity> toDetach = new ArrayList<>();
        for (int i = 0; i < WINDOWS.size(); i++) {
            WindowEntry e = WINDOWS.valueAt(i);
            if (e == null) continue;
            if (instanceIdFilter != null && !instanceIdFilter.isEmpty()) {
                String widInst = resolveWindowInstanceFast(e);
                if (!widInst.isEmpty() && !instanceIdFilter.equals(widInst)) continue;
            }
            WaylandTaskController.cancelLaunchWatchdog(e);
            if (e.pendingBal) { e.pendingBal = false; notifyWindowChanged(e.winId); }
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
        for (WaylandActivity act : toDetach) act.detachForExternalProjection();
    }

    public static void detachAllLocalActivitiesForDesktop() {
        detachAllLocalActivitiesForDesktop(null);
    }

    public static void detachAllLocalActivitiesForDesktop(String instanceIdFilter) {
        WaylandTaskController.finishHandoffForProjection();
        detachLocalActivitiesForHost(instanceIdFilter);
    }

    static void clearPopupsForWindow(int winId) {
        if (winId <= 0) return;
        for (int i = POPUP_WIN.size() - 1; i >= 0; i--) {
            Integer wid = POPUP_WIN.valueAt(i);
            if (wid != null && wid == winId) POPUP_WIN.removeAt(i);
        }
    }

    private static void syncLocalActivityIcon(WindowEntry e) {
        WaylandActivity act = e != null ? e.activity : null;
        if (act != null && !act.isFinishing() && !act.isDestroyed()) act.updateTitle(e.title);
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
            if (!pidInst.isEmpty()) { e.resolvedInstanceId = pidInst; syncX11WindowCache(e); return pidInst; }
            cur = p.parentWinId;
        }
        int clientPid = e.clientPid > 0 ? e.clientPid : WaylandServer.clientPid(e.winId);
        if (clientPid > 0) {
            if (e.clientPid <= 0) e.clientPid = clientPid;
            String xwlInst = LinuxService.xwaylandInstanceForPid(clientPid);
            if (!xwlInst.isEmpty()) {
                e.isX11 = true;
                e.resolvedInstanceId = xwlInst;
                syncX11WindowCache(e);
                return xwlInst;
            }
        }
        if (e.clientSid > 0) {
            String sidInst = LinuxService.xwaylandInstanceForPid(e.clientSid);
            if (!sidInst.isEmpty()) {
                e.isX11 = true;
                e.resolvedInstanceId = sidInst;
                syncX11WindowCache(e);
                return sidInst;
            }
        }
        String sole = LinuxService.soleRunningInstanceId();
        if (!sole.isEmpty()) { e.resolvedInstanceId = sole; syncX11WindowCache(e); return sole; }
        if (!e.instLookupStarted && clientPid > 0) {
            e.instLookupStarted = true;
            final int pid = clientPid, wid = e.winId;
            INST_RESOLVE_EXEC.execute(() -> {
                String found = LinuxService.instanceIdForPid(pid);
                if (found == null || found.isEmpty()) return;
                WaylandServer.MAIN.post(() -> {
                    WindowEntry latest = WINDOWS.get(wid);
                    if (latest != e || !latest.resolvedInstanceId.isEmpty()) return;
                    latest.resolvedInstanceId = found;
                    syncX11WindowCache(latest);
                    if (latest.appKey.isEmpty() && resolveWindowDisplay(latest)) applyWindowDisplay(latest);
                    if (!latest.iconReal) resolveWindowIcon(latest);
                    notifyWindowChanged(wid);
                });
            });
        }
        return "";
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

    static void syncX11WindowCache(WindowEntry e) {
        if (e == null || e.winId <= 0) return;
        WIN_X11_CACHE.put(e.winId, new WinX11Meta(
            e.isX11, effectiveInstanceId(e), e.title, e.appId, e.clientW, e.clientH));
    }

    static void removeX11WindowCache(int winId) {
        if (winId > 0) WIN_X11_CACHE.remove(winId);
    }

    private static String probeX11InstanceByClientPid(int winId) {
        if (winId <= 0) return "";
        int pid = WaylandServer.clientPid(winId);
        if (pid <= 0) return "";
        String inst = LinuxService.xwaylandInstanceForPid(pid);
        if (!inst.isEmpty()) return inst;
        int[] ps = LinuxService.readProcPgidSid(pid);
        if (ps != null && ps.length >= 2 && ps[1] > 0) {
            inst = LinuxService.xwaylandInstanceForPid(ps[1]);
            if (!inst.isEmpty()) return inst;
        }
        return "";
    }

    public static boolean isX11Window(int winId) {
        if (winId <= 0) return false;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            WinX11Meta meta = WIN_X11_CACHE.get(winId);
            if (meta != null) return meta.isX11;
            return !probeX11InstanceByClientPid(winId).isEmpty();
        }
        WindowEntry e = getWindowEntry(winId);
        if (e != null && e.isX11) {
            syncX11WindowCache(e);
            return true;
        }
        int pid = (e != null && e.clientPid > 0) ? e.clientPid : WaylandServer.clientPid(winId);
        String xwlInst = pid > 0 ? LinuxService.xwaylandInstanceForPid(pid) : "";
        boolean x11 = !xwlInst.isEmpty();
        if (!x11 && e != null && e.clientSid > 0) {
            xwlInst = LinuxService.xwaylandInstanceForPid(e.clientSid);
            x11 = !xwlInst.isEmpty();
        }
        if (e != null && x11) {
            e.isX11 = true;
            if (e.instanceId.isEmpty() && e.resolvedInstanceId.isEmpty() && !xwlInst.isEmpty()) {
                e.resolvedInstanceId = xwlInst;
            }
            syncX11WindowCache(e);
        }
        return x11;
    }

    public static String resolveInstanceIdForWindow(int winId) {
        if (winId <= 0) return LinuxService.soleRunningInstanceId();
        if (Looper.myLooper() != Looper.getMainLooper()) {
            WinX11Meta meta = WIN_X11_CACHE.get(winId);
            if (meta != null && !meta.instId.isEmpty()) return meta.instId;
            String probed = probeX11InstanceByClientPid(winId);
            if (!probed.isEmpty()) return probed;
            return LinuxService.soleRunningInstanceId();
        }
        String id = instanceIdForWindow(winId);
        if (!id.isEmpty()) return id;
        WindowEntry e = getWindowEntry(winId);
        if (e != null) {
            id = resolveWindowInstanceFast(e);
            if (!id.isEmpty()) return id;
        } else if (winId > 0) {
            String probed = probeX11InstanceByClientPid(winId);
            if (!probed.isEmpty()) return probed;
        }
        return LinuxService.soleRunningInstanceId();
    }

    /** Must be called on the main thread. Returns a single window snapshot or null if not open. */
    public static WaylandServer.WindowSnapshot getWindowSnapshot(int winId) {
        WindowEntry e = getWindowEntry(winId);
        if (e == null) return null;
        String instId = resolveWindowInstanceFast(e);
        boolean hasAct = e.activity != null && !e.activity.isFinishing() && !e.activity.isDestroyed();
        boolean projected = e.externalHost != null && e.externalHost.isHostAlive()
            && ExternalDisplayController.getInstance().getProjectedWinId() == e.winId;
        return new WaylandServer.WindowSnapshot(e.winId, e.title, e.appId, e.appKey, instId,
            e.parentWinId, e.modalMode, e.clientPid, e.clientPgid, e.clientSid, e.isX11,
            hasAct, projected, e.pendingBal, e.closeRequested, e.lastActiveSeq, e.icon,
            effectiveWindowSize(e), e.clientW, e.clientH);
    }

    /** Must be called on the main thread. Returns windows sorted by lastActiveSeq descending. */
    public static List<WaylandServer.WindowSnapshot> listWindows(String instIdFilter) {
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

    public static void registerPendingLaunch(String instanceId, String appKey, String wmClass,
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
                if (now - p.ts <= 12000L) { PENDING_LAUNCHES.remove(i); return p; }
            }
        }
        return null;
    }

    static void restorePendingLaunch(PendingLaunch pl) { synchronized (PENDING_LAUNCHES) { PENDING_LAUNCHES.add(pl); } }
    static void removePendingLaunch(PendingLaunch pl) { synchronized (PENDING_LAUNCHES) { PENDING_LAUNCHES.remove(pl); } }

    public static void onServerStarted() {
        WaylandServer.MAIN.post(() -> ExternalDisplayController.getInstance().onWaylandServerStarted());
    }

    public static void clearAllOnStop() {
        DesktopHostBridge dh = desktopHost;
        STREAMING_WIN_IDS.clear();
        WIN_X11_CACHE.clear();
        ExternalDisplayController.getInstance().onWaylandServerStopped();
        ICON_RESOLVER.clearCache();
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
        if (dh != null) {
            try { dh.onDesktopServerStopped(); } catch (Throwable ignored) {}
        }
    }

    public static String registerActivity(int winId, WaylandActivity act) {
        if (ExternalDisplayController.isProjecting() || isDesktopHosted(winId) || isStreamingWindow(winId)) return null;
        WindowEntry e = WINDOWS.get(winId);
        if (e == null) return WaylandTaskController.tryRegisterHandoffActivity(winId, act);
        if (e.externalHost != null) return null;
        WaylandTaskController.cancelLaunchWatchdog(e);
        e.activity = act;
        e.pendingBal = false;
        applyOrientation(act, e.display.orientation, false);
        WaylandTaskController.cancelBalNotif(winId);
        if (e.vsyncPending) { e.vsyncPending = false; act.scheduleVsync(); }
        if (e.imeState != 0) act.onImeState(e.imeState, e.imeHint, e.imePurpose, e.imeSuppressAuto);
        if (e.pointerLocked) act.onPointerLockChanged(true);
        notifyWindowChanged(winId);
        return e.title;
    }

    public static void unregisterActivity(int winId, WaylandActivity act) {
        WindowEntry e = WINDOWS.get(winId);
        if (e != null && e.activity == act) { e.activity = null; notifyWindowChanged(winId); }
    }

    public static void setLiveWindowSize(int winId, String spec) {
        WindowEntry e = getWindowEntry(winId);
        if (e == null) return;
        e.display.setLiveWindowSize(spec);
        applyWindowDisplay(e);
        notifyWindowChanged(winId);
    }

    public static void markStreamingWindow(int winId) {
        if (winId > 0) STREAMING_WIN_IDS.add(winId);
    }

    public static void unmarkStreamingWindow(int winId) {
        if (winId > 0) STREAMING_WIN_IDS.remove(winId);
    }

    public static void setStreamingWindows(Collection<Integer> winIds) {
        List<Integer> prev = new ArrayList<>(STREAMING_WIN_IDS);
        List<Integer> next = new ArrayList<>();
        STREAMING_WIN_IDS.clear();
        if (winIds != null) {
            for (Integer id : winIds) {
                if (id != null && id > 0) {
                    STREAMING_WIN_IDS.add(id);
                    next.add(id);
                }
            }
        }
        if (prev.isEmpty() && next.isEmpty()) return;
        WaylandServer.MAIN.post(() -> {
            for (int winId : next) {
                if (!isStreamingWindow(winId)) continue;
                WindowEntry e = WINDOWS.get(winId);
                if (e == null) continue;
                DesktopHostBridge dh = activeDesktopHost();
                boolean desktopOwns = dh != null && dh.acceptsWindowForInstance(resolveWindowInstanceFast(e));
                if (ExternalDisplayLogic.shouldExcludeWindowFromCast(
                        e.externalHost != null, desktopOwns)) {
                    STREAMING_WIN_IDS.remove(winId);
                    notifyWindowChanged(winId);
                    continue;
                }
                WaylandTaskController.cancelLaunchWatchdog(e);
                WaylandTaskController.cancelBalNotif(winId);
                e.pendingBal = false;
                WaylandActivity act = e.activity;
                if (act != null) {
                    e.activity = null;
                    act.detachForExternalProjection();
                }
                notifyWindowChanged(winId);
            }
            for (int oldId : prev) {
                if (!isStreamingWindow(oldId) && WINDOWS.get(oldId) != null) {
                    notifyWindowChanged(oldId);
                }
            }
        });
    }

    public static void clearStreamingWindows() {
        if (STREAMING_WIN_IDS.isEmpty()) return;
        List<Integer> prev = new ArrayList<>(STREAMING_WIN_IDS);
        STREAMING_WIN_IDS.clear();
        WaylandServer.MAIN.post(() -> {
            for (int winId : prev) {
                if (WINDOWS.get(winId) != null) notifyWindowChanged(winId);
            }
        });
    }

    public static boolean isStreamingWindow(int winId) {
        return winId > 0 && STREAMING_WIN_IDS.contains(winId);
    }

    public static void reattachLocalWindows(Collection<Integer> winIds) {
        if (winIds == null || winIds.isEmpty()) return;
        List<Integer> copy = new ArrayList<>(winIds);
        WaylandServer.MAIN.post(() -> {
            for (int winId : copy) {
                WindowEntry e = WINDOWS.get(winId);
                if (e == null) continue;
                boolean streaming = isStreamingWindow(winId);
                WaylandWindowHost extHost = e.externalHost;
                DesktopHostBridge dh = activeDesktopHost();
                WaylandActivity act = e.activity;
                boolean desktopOwns = extHost == null && dh != null
                    && dh.acceptsWindowForInstance(resolveWindowInstanceFast(e));
                int target = ExternalDisplayLogic.postStreamRecoveryTarget(
                    streaming,
                    extHost != null && extHost.isHostAlive(),
                    desktopOwns,
                    extHost == null && !desktopOwns && act != null && act.isHostAlive());
                if (streaming) continue;
                WaylandServer.dismissPopups(winId);
                clearPopupsForWindow(winId);
                if (target == ExternalDisplayLogic.RECOVERY_EXTERNAL) {
                    extHost.onHostReattachSurface(winId);
                } else if (target == ExternalDisplayLogic.RECOVERY_DESKTOP) {
                    dh.onDesktopReattachWindow(winId);
                } else if (target == ExternalDisplayLogic.RECOVERY_LOCAL) {
                    act.reattachSurface();
                }
            }
        });
    }

    public static void attachSurface(int winId, Surface surface, int dispW, int dispH,
                              int virtW, int virtH, boolean unmaximized, float density) {
        WindowEntry e = WINDOWS.get(winId);
        if (e == null || e.externalHost != null || isDesktopHosted(winId) || isStreamingWindow(winId)) return;
        e.surfaceOwner = e.activity;
        e.surfaceGen = ++nextSurfaceGen;
        WaylandServer.attachSurfaceNative(winId, surface, dispW, dispH, virtW, virtH,
            e.display.effectiveSurfaceScale120(density),
            unmaximized ? WaylandServer.WIN_FLAG_UNMAXIMIZED : 0);
    }

    static long attachExternalSurface(int winId, WaylandWindowHost host, Surface surface,
                                      int dispW, int dispH, int virtW, int virtH, int scale120) {
        WindowEntry e = getWindowEntry(winId);
        if (e == null || host == null || surface == null || !surface.isValid() || dispW <= 0 || dispH <= 0) return 0L;
        if (e.externalHost != host) e.externalHost = host;
        STREAMING_WIN_IDS.remove(winId);
        long gen = ++nextSurfaceGen;
        e.surfaceOwner = host;
        e.surfaceGen = gen;
        WaylandServer.attachSurfaceNative(winId, surface, dispW, dispH, virtW, virtH,
            scale120 >= 120 ? scale120 : 120, WaylandServer.WIN_FLAG_EXTERNAL_VSYNC);
        return gen;
    }

    static boolean detachSurface(int winId, WaylandWindowHost caller, long expectedGen, Surface expectedSurface) {
        if (winId <= 0) return false;
        WindowEntry e = WINDOWS.get(winId);
        if (e == null) return expectedSurface != null && WaylandServer.detachSurfaceIfMatch(winId, expectedSurface);
        if (caller != null && e.surfaceOwner != null && e.surfaceOwner != caller) return false;
        if (expectedGen > 0L && e.surfaceGen != 0L && e.surfaceGen != expectedGen) return false;
        boolean detached = expectedSurface != null
            ? WaylandServer.detachSurfaceIfMatch(winId, expectedSurface)
            : detachSurfaceDirect(winId);
        if (caller == null || e.surfaceOwner == caller) {
            boolean matchesGen = expectedGen > 0L && e.surfaceGen == expectedGen;
            if ((detached || matchesGen) && (expectedGen <= 0L || e.surfaceGen == expectedGen)) {
                e.surfaceOwner = null;
                e.surfaceGen = 0L;
            }
        }
        return detached;
    }

    private static boolean detachSurfaceDirect(int winId) {
        WaylandServer.detachSurface(winId);
        return true;
    }

    /** {@code instanceId/appKey} of the app owning {@code winId}, or "" when it is not a known app. */
    public static String windowAppIdentity(int winId) {
        WindowEntry e = getWindowEntry(winId);
        String inst = effectiveInstanceId(e), key = effectiveAppKey(e);
        return (e == null || inst == null || inst.isEmpty() || key.isEmpty()) ? "" : inst + "/" + key;
    }

    /** User-facing name of the app owning {@code winId} (falls back to the window title). */
    public static String windowAppLabel(int winId) {
        WindowEntry e = getWindowEntry(winId);
        if (e == null) return "";
        String inst = effectiveInstanceId(e), key = effectiveAppKey(e);
        if (inst != null && !inst.isEmpty() && !key.isEmpty()) {
            AppCatalog.LinuxApp app = AppCatalog.findCachedApp(inst, key);
            if (app != null && app.name != null && !app.name.isEmpty()) return app.name;
        }
        return e.title != null ? e.title : "";
    }

    /**
     * Persists a per-app soft-keyboard layout override ("" / resize / overlay) for the app owning
     * {@code winId} and re-applies it to its open windows. False when the window has no known app.
     */
    public static boolean setWindowAppImeMode(Context ctx, int winId, String mode) {
        WindowEntry e = getWindowEntry(winId);
        String instId = effectiveInstanceId(e), key = effectiveAppKey(e);
        if (ctx == null || e == null || instId == null || instId.isEmpty() || key.isEmpty()) return false;
        Instance inst = InstanceStore.find(ctx, instId);
        if (inst == null) return false;
        Instance.AppOverride ov = inst.appOverrides.get(key);
        if (ov == null) {
            ov = new Instance.AppOverride();
            inst.appOverrides.put(key, ov);
        }
        ov.imeMode = ImePolicyLogic.normalizeImeModeOverride(mode);
        InstanceStore.save(ctx);
        refreshAppOverrides(inst);
        return true;
    }

    public static void refreshAppOverrides(Instance inst) {
        if (inst == null) return;
        WaylandServer.MAIN.post(() -> WindowDisplayOverrides.refreshInstanceOverrides(
            inst, WINDOWS, WaylandWindowRegistry::applyWindowDisplay, WaylandWindowRegistry::notifyWindowChanged));
    }

    public static void refreshDisplaySettings() {
        WaylandServer.MAIN.post(() -> {
            for (int i = 0; i < WINDOWS.size(); i++) {
                WaylandActivity act = WINDOWS.valueAt(i).activity;
                if (act != null && !act.isFinishing() && !act.isDestroyed()) act.applyDisplaySettings();
            }
            ExternalDisplayController.getInstance().onDisplaySettingsChanged();
            DesktopHostBridge dh = activeDesktopHost();
            if (dh != null) dh.onDesktopDisplaySettingsChanged();
        });
    }

    public static void onWindowTitle(int winId, String title) {
        WaylandServer.MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e == null) return;
            e.title = (title != null && !title.isEmpty()) ? title : ("Linux #" + winId);
            syncX11WindowCache(e);
            WaylandWindowHost host = resolveHost(e);
            if (host != null) {
                host.onHostTitleChanged(winId, e.title);
            } else {
                DesktopHostBridge dh = activeDesktopHost();
                if (dh != null && e.externalHost == null && !isStreamingWindow(winId)) {
                    dh.onDesktopWindowMetaChanged(winId);
                }
            }
            notifyWindowChanged(winId);
        });
    }

    public static void onWindowAppId(int winId, String appId) {
        WaylandServer.MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e == null) return;
            e.appId = appId != null ? appId : "";
            syncX11WindowCache(e);
            WindowDisplayOverrides.resolveOnAppIdChanged(e, WINDOWS, WaylandWindowRegistry::applyWindowDisplay);
            if (!e.iconReal) resolveWindowIcon(e);
            DesktopHostBridge dh = activeDesktopHost();
            if (dh != null && e.externalHost == null && !isStreamingWindow(winId)) {
                dh.onDesktopWindowMetaChanged(winId);
            }
            notifyWindowChanged(winId);
        });
    }

    public static void onWindowClientSize(int winId, int w, int h) {
        WaylandServer.MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e == null) return;
            int cw = Math.max(0, w), ch = Math.max(0, h);
            if (e.clientW == cw && e.clientH == ch) return;
            e.clientW = cw;
            e.clientH = ch;
            syncX11WindowCache(e);
            WaylandWindowHost host = resolveHost(e);
            if (host != null) {
                host.onHostClientSizeChanged(winId, cw, ch);
            } else {
                DesktopHostBridge dh = activeDesktopHost();
                if (dh != null && e.externalHost == null && !isStreamingWindow(winId)) {
                    dh.onDesktopWindowClientSizeChanged(winId, cw, ch);
                }
            }
            notifyWindowChanged(winId);
        });
    }

    public static void onRequestVsync(int winId) {
        WaylandServer.MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e == null) return;
            WaylandWindowHost host = resolveHost(e);
            if (host != null) { e.vsyncPending = false; host.onHostRequestVsync(winId); }
            else e.vsyncPending = true;
        });
    }

    public static void onPopupOpen(int popupId, int winId, int x, int y, int w, int h) {
        WaylandServer.MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            WaylandWindowHost host = resolveHost(e);
            if (host != null) {
                POPUP_WIN.put(popupId, winId);
                host.onHostPopupOpen(winId, popupId, x, y, w, h);
                return;
            }
            DesktopHostBridge dh = activeDesktopHost();
            if (dh != null && e != null && e.externalHost == null && !isStreamingWindow(winId)) {
                POPUP_WIN.put(popupId, winId);
                dh.onDesktopPopupOpened(winId, popupId, x, y, w, h);
            }
        });
    }

    public static void onPopupClose(int popupId) {
        WaylandServer.MAIN.post(() -> {
            Integer wid = POPUP_WIN.get(popupId);
            POPUP_WIN.remove(popupId);
            if (wid == null) return;
            WindowEntry e = WINDOWS.get(wid);
            WaylandWindowHost host = resolveHost(e);
            if (host != null) {
                host.onHostPopupClose(wid, popupId);
                return;
            }
            DesktopHostBridge dh = activeDesktopHost();
            if (dh != null) dh.onDesktopPopupClosed(wid, popupId);
        });
    }

    public static void onImeState(int winId, int state, int hint, int purpose, int curLogW, int curLogH) {
        WaylandServer.MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e == null) return;
            int st = state & 3;
            boolean suppressAuto = st != 0
                && ImePolicyLogic.isNonTextItemViewIme((state & 4) != 0, hint, purpose, curLogW, curLogH);
            int nextState = st == 0 ? 0 : 1;
            boolean changed = e.imeState != nextState;
            e.imeState = nextState;
            e.imeHint = hint;
            e.imePurpose = purpose;
            e.imeSuppressAuto = suppressAuto;
            WaylandWindowHost host = resolveHost(e);
            if (host != null) {
                host.onHostImeState(winId, st, hint, purpose, suppressAuto);
            } else {
                DesktopHostBridge dh = activeDesktopHost();
                if (dh != null && e.externalHost == null && !isStreamingWindow(winId)) {
                    dh.onDesktopImeState(winId, st, hint, purpose, suppressAuto);
                }
            }
            if (changed && isStreamingWindow(winId)) notifyWindowChanged(winId);
        });
    }

    public static void onImeSurrounding(int winId, byte[] utf8, int cursorByte, int anchorByte, int cause) {
        WaylandServer.MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            WaylandWindowHost host = resolveHost(e);
            if (host != null) {
                host.onHostImeSurrounding(winId, utf8, cursorByte, anchorByte, cause);
            } else {
                DesktopHostBridge dh = activeDesktopHost();
                if (dh != null && e != null && e.externalHost == null && !isStreamingWindow(winId)) {
                    dh.onDesktopImeSurrounding(winId, utf8, cursorByte, anchorByte, cause);
                }
            }
        });
    }

    public static void onImeCursor(int winId, int x, int y, int w, int h) {
        WaylandServer.MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            WaylandWindowHost host = resolveHost(e);
            if (host != null) {
                host.onHostImeCursor(winId, x, y, w, h);
            } else {
                DesktopHostBridge dh = activeDesktopHost();
                if (dh != null && e != null && e.externalHost == null && !isStreamingWindow(winId)) {
                    dh.onDesktopImeCursor(winId, x, y, w, h);
                }
            }
        });
    }

    public static void onPointerLock(int winId, boolean locked) {
        WaylandServer.MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e == null) return;
            boolean changed = e.pointerLocked != locked;
            e.pointerLocked = locked;
            boolean streaming = isStreamingWindow(winId);
            if (!streaming) {
                WaylandWindowHost host = resolveHost(e);
                if (host != null) {
                    host.onHostPointerLockChanged(winId, locked);
                } else {
                    DesktopHostBridge dh = activeDesktopHost();
                    if (dh != null && e.externalHost == null) {
                        dh.onDesktopPointerLockChanged(winId, locked);
                    }
                }
            }
            if (changed && streaming) notifyWindowChanged(winId);
        });
    }

    public static void onWindowModal(int winId, int modalMode) {
        WaylandServer.MAIN.post(() -> {
            WindowEntry e = WINDOWS.get(winId);
            if (e == null) return;
            int mode = modalMode == WaylandServer.MODAL_EXPLICIT_TRUE ? WaylandServer.MODAL_EXPLICIT_TRUE
                : (modalMode == WaylandServer.MODAL_EXPLICIT_FALSE ? WaylandServer.MODAL_EXPLICIT_FALSE
                    : WaylandServer.MODAL_LEGACY_UNKNOWN);
            if (e.modalMode == mode) return;
            e.modalMode = mode;
            if (mode != WaylandServer.MODAL_LEGACY_UNKNOWN) {
                e.legacyLiftDismissed = false;
                e.lastLegacyLiftMs = 0L;
            }
            WaylandTaskController.onModalChanged(winId, mode);
            DesktopHostBridge dh = activeDesktopHost();
            if (dh != null && e.externalHost == null && !isStreamingWindow(winId)) {
                dh.onDesktopWindowMetaChanged(winId);
            }
            notifyWindowChanged(winId);
        });
    }
}
