package today.honkai.oronix.display;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.Surface;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import today.honkai.oronix.ShortcutLaunchActivity;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.platform.CastServer;
import today.honkai.oronix.portal.PortalBridge;
import today.honkai.oronix.x11.WaylandClipboardBridge;

/**
 * Coordinates external Presentation display state transitions, single-window projection,
 * window switching/cycling, and TouchpadControllerActivity lifecycle via an explicit State machine.
 */
public final class ExternalDisplayController implements WaylandWindowHost {
    static final String TOUCHPAD_ACTIVITY_CLASS = "today.honkai.oronix.display.TouchpadControllerActivity";
    static final String EXTRA_DISPLAY_ID = "ext_display_id";
    static final String EXTRA_INITIAL_WIN_ID = "ext_initial_win_id";

    private static final long START_WATCHDOG_MS = 3000L;
    private static final long CYCLE_SNAPSHOT_TIMEOUT_MS = 1200L;

    enum State {
        IDLE,
        PENDING_AUTO,
        STARTING,
        PROJECTING,
        STOPPING
    }

    public interface ExternalDisplayListener {
        void onExternalStateChanged();
        default void onExternalDisplayConnected(ExternalDisplayLogic.DisplaySpec display) {}
    }

    interface TouchpadHostCallback {
        void onProjectedWindowChanged(int winId, String title,
                                      int cachedImeState, int cachedImeHint,
                                      int cachedImePurpose, boolean cachedImeSuppressAuto,
                                      boolean cachedPointerLocked);
        void onProjectedWindowTitleChanged(int winId, String title);
        void onExternalMetricsChanged(ExternalDisplayLogic.DisplaySpec display,
                                      ExternalDisplayLogic.ExternalViewport viewport,
                                      float refreshHz);
        void onProjectedImeState(int winId, int state, int hint, int purpose, boolean suppressAuto);
        void onProjectedImeSurrounding(int winId, byte[] utf8, int cursorByte, int anchorByte, int cause);
        void onProjectedImeCursor(int winId, int x, int y, int w, int h);
        void onProjectedPointerLockChanged(int winId, boolean locked);
        void onProjectionEnded(boolean disconnected);
        default String[] getIdleBannerLabels() { return null; }
        default void onDockPositionChanged(String dockPos) {}
    }

    private static final ExternalDisplayController INSTANCE = new ExternalDisplayController();

    private final CopyOnWriteArrayList<ExternalDisplayListener> listeners = new CopyOnWriteArrayList<>();
    private final ExternalDisplayMonitor monitor;
    private final ExternalProjectionHost projectionHost;

    private volatile State state = State.IDLE;
    private volatile int projectedWinId = 0;

    private Activity controllerActivity;
    private TouchpadHostCallback hostCallback;
    private Runnable startWatchdog;

    private ExternalDisplayController() {
        this.projectionHost = new ExternalProjectionHost(this);
        this.monitor = new ExternalDisplayMonitor(new ExternalDisplayMonitor.Listener() {
            @Override public boolean shouldKeepListening() {
                return !listeners.isEmpty() || WaylandServer.isRunning() || isProjectionActive();
            }
            @Override public void onDisplayAdded(int id, ExternalDisplayLogic.DisplaySpec spec) { handleDisplayAdded(spec); }
            @Override public void onDisplayChanged(int id) { handleDisplayChanged(id); }
            @Override public void onDisplayRemoved(int id) { handleDisplayRemoved(id); }
        });
    }

    public static ExternalDisplayController getInstance() { return INSTANCE; }
    public static boolean isProjecting() { return INSTANCE.isProjectionActive(); }

    boolean isProjectionActive() {
        State s = state;
        return s == State.STARTING || s == State.PROJECTING;
    }

    public static boolean isControllerActivity(Activity act) {
        if (act == null) return false;
        return INSTANCE.controllerActivity == act || TOUCHPAD_ACTIVITY_CLASS.equals(act.getClass().getName());
    }

    public void ensureMonitoring(Context ctx) { monitor.ensureMonitoring(ctx); }

    public void addListener(ExternalDisplayListener l) {
        if (l == null) return;
        listeners.addIfAbsent(l);
        monitor.ensureMonitoring(null);
    }

    public void removeListener(ExternalDisplayListener l) {
        if (l == null) return;
        listeners.remove(l);
        monitor.syncListener();
    }

    private void notifyStateChanged() {
        for (ExternalDisplayListener l : listeners) {
            try { l.onExternalStateChanged(); } catch (Throwable ignored) {}
        }
    }

    private void notifyDisplayConnected(ExternalDisplayLogic.DisplaySpec spec) {
        if (spec == null) return;
        for (ExternalDisplayListener l : listeners) {
            try { l.onExternalDisplayConnected(spec); } catch (Throwable ignored) {}
        }
    }

    boolean shouldAutoYieldToNativeDesktop(Activity fg) {
        Context appCtx = monitor.ensureContext(fg);
        if (appCtx == null) return false;
        String mode = PrefsStore.getExtDisplayMode(appCtx);
        boolean uiModeDesk = isUiModeDesk(appCtx) || (fg != null && isUiModeDesk(fg));
        boolean hasPcFeature = hasPcSystemFeature(appCtx);
        boolean fgOnExt = fg != null
            && WaylandTaskController.activityDisplayId(fg) != Display.DEFAULT_DISPLAY;
        boolean fgMultiWin = fg != null && fg.isInMultiWindowMode();
        return ExternalDisplayLogic.shouldAutoYieldToNativeDesktop(
            mode, uiModeDesk, hasPcFeature, fgOnExt, fgMultiWin);
    }

    private static boolean isUiModeDesk(Context ctx) {
        try {
            Configuration cfg = ctx != null && ctx.getResources() != null
                ? ctx.getResources().getConfiguration() : null;
            return cfg != null
                && (cfg.uiMode & Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_DESK;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean hasPcSystemFeature(Context ctx) {
        try {
            PackageManager pm = ctx != null ? ctx.getPackageManager() : null;
            return pm != null && pm.hasSystemFeature(PackageManager.FEATURE_PC);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void handleDisplayAdded(ExternalDisplayLogic.DisplaySpec added) {
        if (added != null) {
            notifyDisplayConnected(added);
            notifyStateChanged();
            Context appCtx = monitor.getAppContext();
            if (appCtx != null && PrefsStore.isExtAutoProjectEnabled(appCtx)
                    && (state == State.IDLE || state == State.PENDING_AUTO)) {
                Activity fg = WaylandTaskController.foregroundActivity();
                if (shouldAutoYieldToNativeDesktop(fg)) {
                    state = State.IDLE;
                    Log.i(WaylandServer.TAG, "Auto-project yielded to native desktop mode");
                    return;
                }
                if (fg != null && !fg.isFinishing() && !fg.isDestroyed()) {
                    int initWin = (fg instanceof WaylandActivity && ((WaylandActivity) fg).winId > 0)
                        ? ((WaylandActivity) fg).winId : 0;
                    startProjection(fg, added.displayId, initWin);
                } else {
                    state = State.PENDING_AUTO;
                }
            }
        } else {
            notifyStateChanged();
        }
    }

    private void handleDisplayChanged(int displayId) {
        if (isProjectionActive() && displayId == projectionHost.getExternalDisplayId()) {
            Display d = monitor.getValidDisplay(displayId);
            ExternalDisplayLogic.DisplaySpec spec = d != null ? monitor.buildDisplaySpec(d, true) : null;
            if (spec == null || !ExternalDisplayLogic.isUsableExternalDisplay(spec)) {
                stopProjectionInternal(true, true);
                return;
            }
            projectionHost.applyDisplayChanged(
                monitor.getAppContext(), controllerActivity, spec, projectedWinId, hostCallback);
        }
        notifyStateChanged();
    }

    private void handleDisplayRemoved(int displayId) {
        if (isProjectionActive() && displayId == projectionHost.getExternalDisplayId()) {
            stopProjectionInternal(true, true);
            return;
        }
        if (!monitor.hasAvailableDisplay() && state == State.PENDING_AUTO) {
            state = State.IDLE;
        }
        notifyStateChanged();
    }

    void onAppForegroundChanged(Activity act, boolean resumed) {
        if (!resumed || act == null || act.isFinishing() || act.isDestroyed() || state != State.PENDING_AUTO) return;
        state = State.IDLE;
        Context appCtx = monitor.ensureContext(act);
        if (appCtx == null || !PrefsStore.isExtAutoProjectEnabled(appCtx)) return;
        if (shouldAutoYieldToNativeDesktop(act)) {
            Log.i(WaylandServer.TAG, "Pending auto-project yielded to native desktop mode");
            return;
        }
        monitor.refreshAvailableDisplays();
        ExternalDisplayLogic.DisplaySpec best = monitor.getPrimaryAvailableDisplay();
        if (best != null) {
            int initWin = (act instanceof WaylandActivity && ((WaylandActivity) act).winId > 0)
                ? ((WaylandActivity) act).winId : 0;
            startProjection(act, best.displayId, initWin);
        }
    }

    public boolean hasAvailableDisplay() { return monitor.hasAvailableDisplay(); }
    public ExternalDisplayLogic.DisplaySpec getPrimaryAvailableDisplay() { return monitor.getPrimaryAvailableDisplay(); }
    public ExternalDisplayLogic.DisplaySpec getActiveDisplay() { return projectionHost.getActiveDisplay(); }
    public ExternalDisplayLogic.ExternalViewport getActiveViewport() { return projectionHost.getActiveViewport(); }
    int getProjectedWinId() { return projectedWinId; }
    boolean hasProjectedPopups() { return projectionHost.hasProjectedPopups(); }
    int externalDispWidth() { return projectionHost.externalDispWidth(); }
    int externalDispHeight() { return projectionHost.externalDispHeight(); }
    float externalDispPxPerLogicalPx() { return projectionHost.externalDispPxPerLogicalPx(); }

    public String connectedDisplayLabel() {
        ExternalDisplayLogic.DisplaySpec d = projectionHost.getActiveDisplay();
        if (d == null) d = monitor.getPrimaryAvailableDisplay();
        return d != null ? d.shortLabel() : "";
    }

    private void cancelStartWatchdog() {
        if (startWatchdog != null) {
            WaylandServer.MAIN.removeCallbacks(startWatchdog);
            startWatchdog = null;
        }
    }

    private void armStartWatchdog() {
        cancelStartWatchdog();
        Runnable wd = () -> {
            startWatchdog = null;
            if (isProjectionActive() && controllerActivity == null) {
                Log.w(WaylandServer.TAG, "TouchpadControllerActivity attach timed out; rolling back projection");
                stopProjectionInternal(true, false);
            }
        };
        startWatchdog = wd;
        WaylandServer.MAIN.postDelayed(wd, START_WATCHDOG_MS);
    }

    private int resolveTargetWindow(int preferredWinId) {
        List<ExternalDisplayLogic.WindowNode> nodes = WaylandWindowRegistry.snapshotWindowNodes();
        int targetWinId = preferredWinId > 0
            ? ExternalDisplayLogic.resolveProjectionTarget(nodes, preferredWinId) : 0;
        return targetWinId > 0 ? targetWinId : ExternalDisplayLogic.selectNextProjectedWindow(nodes, 0);
    }

    private void beginStartingSession(Context appCtx, int displayId, ExternalDisplayLogic.DisplaySpec spec,
                                      ExternalDisplayLogic.ExternalViewport vp, float hz, int targetWinId) {
        state = State.STARTING;
        PortalBridge.syncFileChooserPolicy(appCtx);
        projectionHost.initSession(displayId, spec, vp, hz);
        projectedWinId = targetWinId;
        projectionHost.resetCycleSnapshot();
        monitor.syncListener();
        if (targetWinId > 0) WaylandWindowRegistry.bindExternalHost(targetWinId, this);
    }

    void bringControllerToFront(Activity fg) {
        projectionHost.bringControllerToFront(monitor.ensureContext(fg), fg, controllerActivity, projectedWinId);
    }

    public boolean startProjection(Activity caller, int displayId, int initialWinId) {
        if (state == State.STOPPING) return false;
        Context appCtx = monitor.ensureContext(caller);
        if (appCtx == null) return false;
        monitor.ensureMonitoring(appCtx);

        if (isProjectionActive()) {
            if (displayId <= 0 || displayId == projectionHost.getExternalDisplayId()) {
                if (initialWinId > 0) switchToWindow(initialWinId);
                if (caller != null && !isControllerActivity(caller)) bringControllerToFront(caller);
                return true;
            }
            stopProjectionInternal(false, false);
        }

        monitor.refreshAvailableDisplays();
        ExternalDisplayLogic.DisplaySpec chosen = monitor.selectBestDisplay(displayId);
        if (chosen == null || !monitor.isDisplayValid(chosen.displayId)) return false;

        int targetWinId = resolveTargetWindow(initialWinId);
        ExternalDisplayLogic.ExternalViewport vp = ExternalDisplayLogic.computeExternalViewport(
            PrefsStore.getExtResolution(appCtx), chosen.physW, chosen.physH);
        float hz = chosen.refreshHz > 0f ? chosen.refreshHz : ViewportLayoutLogic.DEFAULT_REFRESH_HZ;

        /* Bind external host BEFORE detaching local WaylandActivity instances so local callbacks cannot clobber it. */
        beginStartingSession(appCtx, chosen.displayId, chosen, vp, hz, targetWinId);
        projectionHost.pushExternalDisplayInfo(chosen, vp, hz);

        if (!ExternalProjectionHost.launchControllerActivity(appCtx, caller, chosen.displayId, targetWinId)) {
            state = State.IDLE;
            PortalBridge.syncFileChooserPolicy(appCtx);
            projectionHost.resetSessionFields();
            projectedWinId = 0;
            if (targetWinId > 0) WaylandWindowRegistry.unbindExternalHost(targetWinId, this);
            WaylandServer.restoreDefaultDisplayInfo();
            monitor.syncListener();
            notifyStateChanged();
            return false;
        }

        WaylandTaskController.finishHandoffForProjection();
        WaylandWindowRegistry.detachAllLocalActivitiesForProjection();
        armStartWatchdog();
        notifyStateChanged();
        return true;
    }

    boolean attachController(Activity controllerAct, TouchpadHostCallback callback) {
        if (state == State.STOPPING || controllerAct == null
                || controllerAct.isFinishing() || controllerAct.isDestroyed()) {
            return false;
        }
        Context appCtx = monitor.ensureContext(controllerAct);
        monitor.ensureMonitoring(appCtx);
        cancelStartWatchdog();

        if (!isProjectionActive()) {
            Intent intent = controllerAct.getIntent();
            int intentDisplayId = intent != null
                ? intent.getIntExtra(EXTRA_DISPLAY_ID, Display.INVALID_DISPLAY) : Display.INVALID_DISPLAY;
            int intentWinId = intent != null ? intent.getIntExtra(EXTRA_INITIAL_WIN_ID, 0) : 0;
            monitor.refreshAvailableDisplays();
            ExternalDisplayLogic.DisplaySpec chosen = monitor.selectBestDisplay(intentDisplayId);
            if (chosen == null) return false;
            beginStartingSession(appCtx, chosen.displayId, null, null,
                ViewportLayoutLogic.DEFAULT_REFRESH_HZ, resolveTargetWindow(intentWinId));
            WaylandTaskController.finishHandoffForProjection();
            WaylandWindowRegistry.detachAllLocalActivitiesForProjection();
        }

        Display d = monitor.getValidDisplay(projectionHost.getExternalDisplayId());
        if (d == null) {
            controllerActivity = controllerAct;
            hostCallback = callback;
            stopProjectionInternal(true, true);
            return false;
        }

        projectionHost.dismissCurrentPresentation();
        ExternalDisplayLogic.DisplaySpec spec = monitor.buildDisplaySpec(d, true);
        if (spec == null || !ExternalDisplayLogic.isUsableExternalDisplay(spec)) {
            controllerActivity = controllerAct;
            hostCallback = callback;
            stopProjectionInternal(true, true);
            return false;
        }
        ExternalDisplayLogic.ExternalViewport vp = ExternalDisplayLogic.computeExternalViewport(
            PrefsStore.getExtResolution(appCtx), spec.physW, spec.physH);
        float hz = spec.refreshHz > 0f ? spec.refreshHz : ViewportLayoutLogic.DEFAULT_REFRESH_HZ;

        controllerActivity = controllerAct;
        hostCallback = callback;

        /* Re-validate projected window against current registry (it may have closed during launch). */
        int targetWinId = resolveTargetWindow(projectedWinId);
        if (projectedWinId > 0 && projectedWinId != targetWinId) {
            WaylandWindowRegistry.unbindExternalHost(projectedWinId, this);
        }
        projectedWinId = targetWinId;
        if (targetWinId > 0) {
            WaylandWindowRegistry.bindExternalHost(targetWinId, this);
            WaylandTaskController.markWindowActive(WaylandWindowRegistry.getWindowEntry(targetWinId));
        }

        if (!projectionHost.showPresentation(controllerAct, d, spec, vp, hz, targetWinId, callback)) {
            stopProjectionInternal(true, false);
            return false;
        }

        state = State.PROJECTING;
        if (callback != null) {
            callback.onExternalMetricsChanged(
                projectionHost.getActiveDisplay(), projectionHost.getActiveViewport(),
                projectionHost.getActiveRefreshHz());
            notifyCallbackProjectedWindow(targetWinId);
        }
        projectionHost.attachReadySurfaceIfAvailable(appCtx, controllerAct, targetWinId);
        WaylandClipboardBridge.syncClipboardFromAndroid(controllerAct);
        notifyStateChanged();
        return true;
    }

    void onControllerResumed(Activity controllerAct) {
        if (controllerAct == null || controllerAct != controllerActivity || !isProjectionActive()) return;
        WaylandClipboardBridge.syncClipboardFromAndroid(controllerAct);
        if (projectedWinId > 0) {
            WaylandServer.setFocus(projectedWinId, true);
            WaylandServer.setSoftCursor(projectedWinId, true);
        }
        if (!projectionHost.ensureShowingOnResume()) {
            stopProjectionInternal(true, !monitor.isDisplayValid(projectionHost.getExternalDisplayId()));
        }
    }

    void onControllerDestroyed(Activity controllerAct, boolean finishing) {
        if (controllerAct == null || controllerAct != controllerActivity) return;
        if (finishing) {
            controllerActivity = null;
            hostCallback = null;
            if (isProjectionActive()) stopProjectionInternal(true, false);
            return;
        }
        /* Non-finishing destruction (e.g. phone config change): dismiss old Presentation and wait for re-attach. */
        controllerActivity = null;
        hostCallback = null;
        projectionHost.cancelVsync();
        projectionHost.dismissCurrentPresentation();
        if (isProjectionActive()) {
            state = State.STARTING;
            armStartWatchdog();
        }
    }

    public void stopProjection(boolean handbackToPhone) {
        stopProjectionInternal(handbackToPhone, false);
    }

    private void stopProjectionInternal(boolean handbackToPhone, boolean disconnected) {
        if (state == State.STOPPING) return;
        if (!isProjectionActive() && !projectionHost.hasPresentation() && controllerActivity == null) return;
        boolean wasStarting = (state == State.STARTING);
        state = State.STOPPING;
        try {
            cancelStartWatchdog();
            int handbackWinId = projectedWinId;
            Activity oldCtrl = controllerActivity;
            TouchpadHostCallback oldCb = hostCallback;
            ExternalProjectionHost.TeardownSnapshot snap = projectionHost.snapshotAndResetForStop();

            PortalBridge.syncFileChooserPolicy(monitor.getAppContext());
            projectedWinId = 0;
            controllerActivity = null;
            hostCallback = null;
            projectionHost.resetCycleSnapshot();
            projectionHost.finishStopTeardown(handbackWinId, snap);

            /* Perform BAL-safe handback to Display 0 BEFORE finishing TouchpadControllerActivity. */
            if (handbackToPhone && WaylandServer.isRunning()) {
                handbackToPhoneDisplay(handbackWinId, oldCtrl, wasStarting);
            }
            if (oldCb != null) {
                try { oldCb.onProjectionEnded(disconnected); } catch (Throwable ignored) {}
            }
            if (oldCtrl != null && !oldCtrl.isFinishing() && !oldCtrl.isDestroyed()) {
                oldCtrl.finish();
            }
        } finally {
            if (state == State.STOPPING) state = State.IDLE;
        }
        monitor.syncListener();
        notifyStateChanged();
    }

    private void handbackToPhoneDisplay(int handbackWinId, Activity oldCtrl, boolean wasStarting) {
        int targetHandback = resolveTargetWindow(handbackWinId);
        if (targetHandback <= 0) return;
        if (!ExternalDisplayLogic.shouldHandbackToLocalPhone(
                CastServer.isClientConnected(),
                CastServer.canAcceptWindowCount(WaylandWindowRegistry.windowCount()))) {
            return;
        }
        Activity launcher = pickForegroundLauncher(oldCtrl, wasStarting);
        if (launcher == null || !WaylandTaskController.bringToFront(launcher, targetHandback, true)) {
            WaylandWindowRegistry.WindowEntry e = WaylandWindowRegistry.getWindowEntry(targetHandback);
            if (e != null) WaylandTaskController.markPendingBalWithNotif(e);
        }
    }

    private Activity pickForegroundLauncher(Activity oldCtrl, boolean wasStarting) {
        Activity fg = WaylandTaskController.foregroundActivity();
        if (fg != null && !fg.isFinishing() && !fg.isDestroyed()) return fg;
        return (wasStarting && oldCtrl != null && !oldCtrl.isFinishing() && !oldCtrl.isDestroyed()) ? oldCtrl : null;
    }

    private void notifyCallbackProjectedWindow(int winId) {
        TouchpadHostCallback cb = hostCallback;
        if (cb == null) return;
        WaylandWindowRegistry.WindowEntry e = WaylandWindowRegistry.getWindowEntry(winId);
        if (e == null) {
            cb.onProjectedWindowChanged(0, "", 0, 0, 0, false, false);
        } else {
            cb.onProjectedWindowChanged(
                e.winId, e.title != null ? e.title : "",
                e.imeState, e.imeHint, e.imePurpose, e.imeSuppressAuto, e.pointerLocked);
        }
    }

    public boolean switchToWindow(int winId) {
        if (!isProjectionActive()) return false;
        int targetWinId = 0;
        if (winId > 0) {
            List<ExternalDisplayLogic.WindowNode> nodes = WaylandWindowRegistry.snapshotWindowNodes();
            targetWinId = ExternalDisplayLogic.resolveProjectionTarget(nodes, winId);
            if (targetWinId <= 0) return false;
        }

        if (targetWinId == projectedWinId) {
            if (targetWinId > 0) {
                WaylandTaskController.markWindowActive(WaylandWindowRegistry.getWindowEntry(targetWinId));
                projectionHost.focusOrAttachExistingWindow(monitor.getAppContext(), controllerActivity, targetWinId);
            }
            return true;
        }

        projectionHost.detachProjectedWindow(projectedWinId);
        projectedWinId = targetWinId;

        if (targetWinId > 0) {
            WaylandWindowRegistry.WindowEntry entry = WaylandWindowRegistry.getWindowEntry(targetWinId);
            if (entry == null) {
                projectedWinId = 0;
                projectionHost.setIdleVisible(true);
                notifyCallbackProjectedWindow(0);
                notifyStateChanged();
                return false;
            }
            WaylandTaskController.markWindowActive(entry);
            WaylandWindowRegistry.bindExternalHost(targetWinId, this);
            projectionHost.bindSwitchedWindow(monitor.getAppContext(), controllerActivity, targetWinId);
            notifyCallbackProjectedWindow(targetWinId);
        } else {
            projectionHost.setIdleVisible(true);
            notifyCallbackProjectedWindow(0);
        }

        notifyStateChanged();
        if (targetWinId > 0) WaylandWindowRegistry.notifyWindowChanged(targetWinId);
        return true;
    }

    boolean cycleWindow(boolean reverse) {
        if (!isProjectionActive()) return false;
        List<ExternalDisplayLogic.WindowNode> nodes = WaylandWindowRegistry.snapshotWindowNodes();
        int nextId = projectionHost.selectNextCycleWindow(
            nodes, projectedWinId, reverse, SystemClock.uptimeMillis(), CYCLE_SNAPSHOT_TIMEOUT_MS);
        return nextId > 0 && (nextId == projectedWinId || switchToWindow(nextId));
    }

    public void onDisplaySettingsChanged() {
        if (!isProjectionActive() || projectionHost.getActiveDisplay() == null) return;
        Context appCtx = monitor.ensureContext(null);
        if (appCtx == null) return;
        projectionHost.applyDisplaySettingsChanged(appCtx, controllerActivity, projectedWinId, hostCallback);
        notifyStateChanged();
    }

    public void onDockSettingsChanged() {
        projectionHost.dispatchDockSettingsChanged(monitor.ensureContext(null), hostCallback);
        notifyStateChanged();
    }

    public void onHwKbdSettingsChanged() { notifyStateChanged(); }
    public void notifySettingsChanged() { notifyStateChanged(); }

    void onWaylandServerStarted() {
        monitor.ensureContext(null);
        monitor.syncListener();
        if (isProjectionActive()) projectionHost.pushActiveDisplayInfo();
    }

    void onWaylandServerStopped() {
        if (isProjectionActive()) {
            stopProjectionInternal(false, false);
        } else {
            if (state == State.PENDING_AUTO) state = State.IDLE;
            monitor.syncListener();
        }
    }

    /* --- Window lifecycle hooks from WaylandTaskController --- */

    void onWindowOpenedWhileProjecting(WaylandWindowRegistry.WindowEntry e,
                                       boolean fromPendingLaunch, Activity fg) {
        if (!isProjectionActive() || e == null) return;
        projectionHost.resetCycleSnapshot();
        List<ExternalDisplayLogic.WindowNode> nodes = WaylandWindowRegistry.snapshotWindowNodes();
        ExternalDisplayLogic.WindowNode newNode = new ExternalDisplayLogic.WindowNode(
            e.winId, e.parentWinId, e.modalMode, e.clientPid, e.isX11, e.lastActiveSeq);
        boolean hasFgOronix = fg != null && !fg.isFinishing() && !fg.isDestroyed();
        if (ExternalDisplayLogic.shouldAutoProjectNewWindow(
                nodes, projectedWinId, newNode, fromPendingLaunch, hasFgOronix)) {
            switchToWindow(e.winId);
            if (fg instanceof ShortcutLaunchActivity && !fg.isFinishing() && !fg.isDestroyed()) {
                bringControllerToFront(fg);
            }
        } else {
            notifyStateChanged();
        }
    }

    void onWindowClosedWhileProjecting(int winId, int closedParentWinId) {
        if (!isProjectionActive()) return;
        projectionHost.resetCycleSnapshot();
        if (winId == projectedWinId) {
            projectedWinId = 0;
            projectionHost.resetForClosedProjectedWindow();
            List<ExternalDisplayLogic.WindowNode> remaining = WaylandWindowRegistry.snapshotWindowNodes();
            int nextId = ExternalDisplayLogic.selectNextProjectedWindow(remaining, closedParentWinId);
            if (nextId > 0) {
                switchToWindow(nextId);
            } else {
                projectionHost.setIdleVisible(true);
                notifyCallbackProjectedWindow(0);
                notifyStateChanged();
            }
        } else {
            notifyStateChanged();
        }
    }

    void onWindowHierarchyOrModalChanged(int changedWinId, boolean parentChanged) {
        if (!isProjectionActive() || projectedWinId <= 0) return;
        projectionHost.resetCycleSnapshot();
        List<ExternalDisplayLogic.WindowNode> nodes = WaylandWindowRegistry.snapshotWindowNodes();
        int target = ExternalDisplayLogic.resolveProjectionTarget(nodes, projectedWinId);
        if (target > 0 && target != projectedWinId) {
            switchToWindow(target);
            return;
        }
        if (parentChanged && changedWinId > 0 && changedWinId != projectedWinId) {
            WaylandWindowRegistry.WindowEntry e = WaylandWindowRegistry.getWindowEntry(changedWinId);
            if (e != null && e.modalMode == WaylandServer.MODAL_LEGACY_UNKNOWN
                    && ExternalDisplayLogic.isAncestor(nodes, projectedWinId, changedWinId)) {
                switchToWindow(changedWinId);
            }
        }
    }

    /* --- Callbacks from WaylandPresentation --- */

    void onPresentationSurfaceChanged(WaylandPresentation pres, Surface surface, int width, int height) {
        projectionHost.onPresentationSurfaceChanged(
            pres, surface, width, height, monitor.getAppContext(), controllerActivity, projectedWinId, hostCallback);
    }

    void onPresentationSurfaceDestroyed(WaylandPresentation pres, int oldWinId, long oldGen, Surface surface) {
        projectionHost.onPresentationSurfaceDestroyed(pres, oldWinId, oldGen, surface, projectedWinId);
    }

    void onPresentationDisplayRemoved(WaylandPresentation pres) {
        if (projectionHost.isCurrentPresentation(pres) && isProjectionActive()) stopProjectionInternal(true, true);
    }

    void onPresentationStopped(WaylandPresentation pres) {
        if (projectionHost.isCurrentPresentation(pres) && isProjectionActive()) {
            boolean disconnected = !monitor.isDisplayValid(projectionHost.getExternalDisplayId());
            if (!disconnected && (PortalBridge.hasActivePicker() || WaylandTaskController.foregroundActivity() != null)) {
                return; /* Transient OEM occlusion behind PortalActivity/SAF or in-app Oronix Activity; onControllerResumed() re-shows. */
            }
            stopProjectionInternal(true, disconnected);
        }
    }

    /* --- WaylandWindowHost implementation --- */

    @Override public boolean isHostAlive() { return isProjectionActive(); }
    @Override public void onHostTitleChanged(int w, String t) { if (w == projectedWinId && hostCallback != null) hostCallback.onProjectedWindowTitleChanged(w, t != null ? t : ""); }
    @Override public void onHostClientSizeChanged(int w, int cw, int ch) { /* External display always maximizes windows. */ }
    @Override public void onHostRequestVsync(int w) { if (isProjectionActive() && w == projectedWinId) projectionHost.scheduleVsync(w); }
    @Override public void onHostPopupOpen(int w, int pid, int x, int y, int pw, int ph) { if (isProjectionActive() && w == projectedWinId) projectionHost.onPopupOpen(pid); }
    @Override public void onHostPopupClose(int w, int pid) { projectionHost.onPopupClose(pid); }
    @Override public void onHostImeState(int w, int s, int h, int p, boolean sup) { if (w == projectedWinId && hostCallback != null) hostCallback.onProjectedImeState(w, s, h, p, sup); }
    @Override public void onHostImeSurrounding(int w, byte[] u, int c, int a, int cs) { if (w == projectedWinId && hostCallback != null) hostCallback.onProjectedImeSurrounding(w, u, c, a, cs); }
    @Override public void onHostImeCursor(int w, int x, int y, int cw, int ch) { if (w == projectedWinId && hostCallback != null) hostCallback.onProjectedImeCursor(w, x, y, cw, ch); }
    @Override public void onHostPointerLockChanged(int w, boolean locked) { if (w == projectedWinId && hostCallback != null) hostCallback.onProjectedPointerLockChanged(w, locked); }
    @Override public void onHostReattachSurface(int winId) {
        if (isProjectionActive() && winId > 0 && winId == projectedWinId) {
            projectionHost.reattachProjectedSurface(monitor.getAppContext(), controllerActivity, winId);
        }
    }
}
