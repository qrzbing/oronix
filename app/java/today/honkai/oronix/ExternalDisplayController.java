package today.honkai.oronix;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.SparseBooleanArray;
import android.view.Choreographer;
import android.view.Display;
import android.view.Surface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Coordinates external Presentation displays, single-window projection, DisplayManager
 * monitoring, and TouchpadControllerActivity host lifecycle.
 */
final class ExternalDisplayController implements WaylandWindowHost {
    static final String TOUCHPAD_ACTIVITY_CLASS = "today.honkai.oronix.TouchpadControllerActivity";
    static final String EXTRA_DISPLAY_ID = "ext_display_id";
    static final String EXTRA_INITIAL_WIN_ID = "ext_initial_win_id";

    private static final long START_WATCHDOG_MS = 3000L;
    private static final long CYCLE_SNAPSHOT_TIMEOUT_MS = 1200L;

    interface ExternalDisplayListener {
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
    private final SparseBooleanArray projectedPopups = new SparseBooleanArray();

    private Context appCtx;
    private DisplayManager displayManager;
    private boolean displayListenerRegistered = false;

    private volatile List<ExternalDisplayLogic.DisplaySpec> availableDisplays = Collections.emptyList();
    private volatile boolean projecting = false;
    private volatile boolean startingProjection = false;
    private boolean stoppingProjection = false;
    private boolean pendingAutoProject = false;

    private int externalDisplayId = Display.INVALID_DISPLAY;
    private volatile ExternalDisplayLogic.DisplaySpec activeDisplay;
    private volatile ExternalDisplayLogic.ExternalViewport activeViewport;
    private volatile float activeRefreshHz = DesktopLogic.DEFAULT_REFRESH_HZ;
    private volatile int projectedWinId = 0;
    private long activeSurfaceGen = 0L;

    private Activity controllerActivity;
    private TouchpadHostCallback hostCallback;
    private WaylandPresentation presentation;

    private boolean vsyncScheduled = false;
    private int vsyncWinId = 0;
    private List<Integer> cycleSnapshot;
    private long cycleSnapshotMs = 0L;
    private Runnable startWatchdog;

    private final Choreographer.FrameCallback frameCb = frameTimeNanos -> {
        vsyncScheduled = false;
        int wid = vsyncWinId;
        vsyncWinId = 0;
        if (projecting && wid > 0 && wid == projectedWinId) {
            WaylandServer.onVsync(wid, (int) (frameTimeNanos / 1_000_000L));
        }
    };

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override
        public void onDisplayAdded(int displayId) {
            handleDisplayAdded(displayId);
        }

        @Override
        public void onDisplayChanged(int displayId) {
            handleDisplayChanged(displayId);
        }

        @Override
        public void onDisplayRemoved(int displayId) {
            handleDisplayRemoved(displayId);
        }
    };

    private ExternalDisplayController() {}

    static ExternalDisplayController getInstance() { return INSTANCE; }
    static boolean isProjecting() { return INSTANCE.projecting || INSTANCE.startingProjection; }
    static boolean isExternalModeActive() { return isProjecting(); }
    static boolean isExternalDisplayConnected() { return INSTANCE.hasAvailableDisplay(); }

    static boolean isControllerActivity(Activity act) {
        if (act == null) return false;
        if (INSTANCE.controllerActivity == act) return true;
        return TOUCHPAD_ACTIVITY_CLASS.equals(act.getClass().getName());
    }

    private void ensureContext(Context ctx) {
        if (ctx != null) {
            appCtx = ctx.getApplicationContext();
        } else if (appCtx == null) {
            appCtx = WaylandServer.appContext();
        }
        if (displayManager == null && appCtx != null) {
            displayManager = (DisplayManager) appCtx.getSystemService(Context.DISPLAY_SERVICE);
        }
    }

    void ensureMonitoring(Context ctx) {
        ensureContext(ctx);
        refreshAvailableDisplays();
        syncDisplayListener();
    }

    void addListener(ExternalDisplayListener l) {
        if (l == null) return;
        listeners.addIfAbsent(l);
        ensureContext(null);
        refreshAvailableDisplays();
        syncDisplayListener();
    }

    void removeListener(ExternalDisplayListener l) {
        if (l == null) return;
        listeners.remove(l);
        syncDisplayListener();
    }

    private void syncDisplayListener() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            WaylandServer.MAIN.post(this::syncDisplayListener);
            return;
        }
        ensureContext(null);
        boolean need = !listeners.isEmpty() || WaylandServer.isRunning() || projecting || startingProjection;
        if (need && !displayListenerRegistered && displayManager != null) {
            try {
                displayManager.registerDisplayListener(displayListener, WaylandServer.MAIN);
                displayListenerRegistered = true;
                refreshAvailableDisplays();
            } catch (Throwable t) {
                Log.w(WaylandServer.TAG, "registerDisplayListener failed: " + t);
            }
        } else if (!need && displayListenerRegistered && displayManager != null) {
            displayListenerRegistered = false;
            try {
                displayManager.unregisterDisplayListener(displayListener);
            } catch (Throwable ignored) {}
        }
    }

    @SuppressWarnings("deprecation")
    private ExternalDisplayLogic.DisplaySpec buildDisplaySpec(Display d, boolean fromPresentationQuery) {
        if (d == null) return null;
        int id = d.getDisplayId();
        if (id == Display.DEFAULT_DISPLAY || id == Display.INVALID_DISPLAY) return null;
        boolean valid = d.isValid();
        int flags = d.getFlags();
        boolean isPrivate = (flags & Display.FLAG_PRIVATE) != 0;
        boolean isPresentation = fromPresentationQuery || (flags & Display.FLAG_PRESENTATION) != 0;
        String name = d.getName();

        DisplayMetrics dm = new DisplayMetrics();
        try {
            d.getRealMetrics(dm);
        } catch (Throwable ignored) {}
        int physW = dm.widthPixels;
        int physH = dm.heightPixels;
        if (physW <= 0 || physH <= 0) {
            Display.Mode mode = d.getMode();
            if (mode != null && mode.getPhysicalWidth() > 0 && mode.getPhysicalHeight() > 0) {
                physW = mode.getPhysicalWidth();
                physH = mode.getPhysicalHeight();
            }
        }
        DesktopLogic.DisplayRefreshChoice refreshChoice = WaylandServer.queryDisplayRefresh(d);
        float refreshHz = refreshChoice.refreshHz;
        float density = ExternalDisplayLogic.sanitizeExternalDensity(dm.density);
        return new ExternalDisplayLogic.DisplaySpec(
            id, name, physW, physH, refreshHz, density, dm.xdpi, dm.ydpi,
            isPresentation, valid, isPrivate);
    }

    private void refreshAvailableDisplays() {
        ensureContext(null);
        if (displayManager == null) {
            availableDisplays = Collections.emptyList();
            return;
        }
        try {
            Display[] raw = displayManager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION);
            if (raw == null || raw.length == 0) {
                availableDisplays = Collections.emptyList();
                return;
            }
            List<ExternalDisplayLogic.DisplaySpec> out = new ArrayList<>(raw.length);
            for (Display d : raw) {
                ExternalDisplayLogic.DisplaySpec spec = buildDisplaySpec(d, true);
                if (ExternalDisplayLogic.isUsableExternalDisplay(spec)) {
                    out.add(spec);
                }
            }
            availableDisplays = out.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(out);
        } catch (Throwable t) {
            Log.w(WaylandServer.TAG, "Querying presentation displays failed: " + t);
        }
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

    private void handleDisplayAdded(int displayId) {
        refreshAvailableDisplays();
        ExternalDisplayLogic.DisplaySpec added = null;
        for (ExternalDisplayLogic.DisplaySpec spec : availableDisplays) {
            if (spec.displayId == displayId) {
                added = spec;
                break;
            }
        }
        if (added != null) {
            notifyDisplayConnected(added);
            notifyStateChanged();
            if (appCtx != null && Distro.isExtAutoProjectEnabled(appCtx) && !projecting && !startingProjection) {
                Activity fg = WaylandTaskController.foregroundActivity();
                if (fg != null && !fg.isFinishing() && !fg.isDestroyed()) {
                    int initWin = (fg instanceof WaylandActivity && ((WaylandActivity) fg).winId > 0)
                        ? ((WaylandActivity) fg).winId : 0;
                    startProjection(fg, added.displayId, initWin);
                } else {
                    pendingAutoProject = true;
                }
            }
        } else {
            notifyStateChanged();
        }
    }

    private void handleDisplayChanged(int displayId) {
        refreshAvailableDisplays();
        if (projecting && displayId == externalDisplayId) {
            Display d = displayManager != null ? displayManager.getDisplay(displayId) : null;
            if (d == null || !d.isValid()) {
                stopProjectionInternal(true, true);
                return;
            }
            ExternalDisplayLogic.DisplaySpec spec = buildDisplaySpec(d, true);
            if (spec == null || !ExternalDisplayLogic.isUsableExternalDisplay(spec)) {
                stopProjectionInternal(true, true);
                return;
            }
            float hz = spec.refreshHz > 0f ? spec.refreshHz : DesktopLogic.DEFAULT_REFRESH_HZ;
            if (presentation != null) {
                float presHz = presentation.refreshDisplayRate();
                if (presHz > 0f) hz = presHz;
            }
            int surfW = (presentation != null && presentation.getSurfaceWidth() > 0)
                ? presentation.getSurfaceWidth() : spec.physW;
            int surfH = (presentation != null && presentation.getSurfaceHeight() > 0)
                ? presentation.getSurfaceHeight() : spec.physH;
            String mode = appCtx != null ? Distro.getExtResolution(appCtx) : ExternalDisplayLogic.DEFAULT_MODE;
            ExternalDisplayLogic.ExternalViewport newVp =
                ExternalDisplayLogic.computeExternalViewport(mode, surfW, surfH);

            ExternalDisplayLogic.DisplaySpec oldSpec = activeDisplay;
            ExternalDisplayLogic.ExternalViewport oldVp = activeViewport;
            float oldHz = activeRefreshHz;
            boolean vpChanged = oldVp == null
                || oldVp.viewW != newVp.viewW || oldVp.viewH != newVp.viewH
                || oldVp.virtW != newVp.virtW || oldVp.virtH != newVp.virtH
                || oldVp.scale120 != newVp.scale120;
            boolean metricsChanged = vpChanged
                || oldSpec == null || oldSpec.physW != spec.physW || oldSpec.physH != spec.physH
                || Math.abs(oldHz - hz) > 0.5f;

            activeDisplay = spec;
            activeViewport = newVp;
            activeRefreshHz = hz;

            if (presentation != null) {
                presentation.setIdleBadge(formatIdleBadge(spec, newVp, hz));
            }
            if (metricsChanged) {
                pushExternalDisplayInfo(spec, newVp, hz);
                if (projectedWinId > 0) {
                    WaylandServer.setWindowRefreshRate(projectedWinId, hz);
                    if (vpChanged && presentation != null) {
                        Surface s = presentation.getCurrentSurface();
                        if (s != null) {
                            attachProjectedWindowToSurface(projectedWinId, s, surfW, surfH);
                        }
                    }
                }
                TouchpadHostCallback cb = hostCallback;
                if (cb != null) {
                    cb.onExternalMetricsChanged(spec, newVp, hz);
                }
            }
            notifyStateChanged();
        } else {
            notifyStateChanged();
        }
    }

    private void handleDisplayRemoved(int displayId) {
        refreshAvailableDisplays();
        if ((projecting || startingProjection) && displayId == externalDisplayId) {
            stopProjectionInternal(true, true);
            return;
        }
        if (!hasAvailableDisplay()) {
            pendingAutoProject = false;
        }
        notifyStateChanged();
    }

    void onAppForegroundChanged(Activity act, boolean resumed) {
        if (!resumed || act == null || act.isFinishing() || act.isDestroyed()) return;
        if (!pendingAutoProject || projecting || startingProjection) return;
        pendingAutoProject = false;
        ensureContext(act);
        if (appCtx == null || !Distro.isExtAutoProjectEnabled(appCtx)) return;
        refreshAvailableDisplays();
        ExternalDisplayLogic.DisplaySpec best = getPrimaryAvailableDisplay();
        if (best != null) {
            int initWin = (act instanceof WaylandActivity && ((WaylandActivity) act).winId > 0)
                ? ((WaylandActivity) act).winId : 0;
            startProjection(act, best.displayId, initWin);
        }
    }

    List<ExternalDisplayLogic.DisplaySpec> getAvailableDisplays() {
        return availableDisplays;
    }

    boolean hasAvailableDisplay() {
        return !availableDisplays.isEmpty();
    }

    ExternalDisplayLogic.DisplaySpec getPrimaryAvailableDisplay() {
        return ExternalDisplayLogic.selectBestDisplay(availableDisplays, Display.INVALID_DISPLAY);
    }

    ExternalDisplayLogic.DisplaySpec getActiveDisplay() { return activeDisplay; }
    ExternalDisplayLogic.ExternalViewport getActiveViewport() { return activeViewport; }
    float getActiveRefreshHz() { return activeRefreshHz; }
    int getProjectedWinId() { return projectedWinId; }
    boolean hasProjectedPopups() { return projectedPopups.size() > 0; }

    String connectedDisplayLabel() {
        ExternalDisplayLogic.DisplaySpec d = activeDisplay != null ? activeDisplay : getPrimaryAvailableDisplay();
        return d != null ? d.shortLabel() : "";
    }

    int externalDispWidth() {
        ExternalDisplayLogic.ExternalViewport vp = activeViewport;
        if (vp != null && vp.viewW > 0) return vp.viewW;
        ExternalDisplayLogic.DisplaySpec d = activeDisplay;
        return d != null ? d.physW : 0;
    }

    int externalDispHeight() {
        ExternalDisplayLogic.ExternalViewport vp = activeViewport;
        if (vp != null && vp.viewH > 0) return vp.viewH;
        ExternalDisplayLogic.DisplaySpec d = activeDisplay;
        return d != null ? d.physH : 0;
    }

    float externalDispPxPerLogicalPx() {
        ExternalDisplayLogic.ExternalViewport vp = activeViewport;
        return vp != null ? vp.dispPxPerLogicalPx() : 1f;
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
            if ((startingProjection || projecting) && controllerActivity == null) {
                Log.w(WaylandServer.TAG, "TouchpadControllerActivity attach timed out; rolling back projection");
                stopProjectionInternal(true, false);
            }
        };
        startWatchdog = wd;
        WaylandServer.MAIN.postDelayed(wd, START_WATCHDOG_MS);
    }

    private void cancelVsync() {
        if (vsyncScheduled) {
            Choreographer.getInstance().removeFrameCallback(frameCb);
            vsyncScheduled = false;
        }
        vsyncWinId = 0;
    }

    private void scheduleExternalVsync(int winId) {
        if (!projecting || winId <= 0 || winId != projectedWinId) return;
        vsyncWinId = winId;
        if (!vsyncScheduled) {
            vsyncScheduled = true;
            Choreographer.getInstance().postFrameCallback(frameCb);
        }
    }

    private void resetCycleSnapshot() {
        cycleSnapshot = null;
        cycleSnapshotMs = 0L;
    }

    private void pushExternalDisplayInfo(ExternalDisplayLogic.DisplaySpec spec,
                                         ExternalDisplayLogic.ExternalViewport vp,
                                         float refreshHz) {
        if (spec == null || vp == null) return;
        int effW = vp.effectivePhysW();
        int effH = vp.effectivePhysH();
        if (effW <= 0 || effH <= 0) return;
        int[] mm = ExternalDisplayLogic.sanitizePhysicalMetrics(
            spec.physW, spec.physH, effW, effH, vp.scale120, spec.xdpi, spec.ydpi);
        int refreshMhz = Math.round((refreshHz > 0f ? refreshHz : DesktopLogic.DEFAULT_REFRESH_HZ) * 1000f);
        WaylandServer.updateDisplayInfo(effW, effH, mm[0], mm[1], vp.scale120, refreshMhz);
    }

    private static String formatIdleBadge(ExternalDisplayLogic.DisplaySpec spec,
                                          ExternalDisplayLogic.ExternalViewport vp,
                                          float refreshHz) {
        int hz = Math.round(refreshHz > 0f ? refreshHz : DesktopLogic.DEFAULT_REFRESH_HZ);
        if (vp != null && vp.effectivePhysW() > 0 && vp.effectivePhysH() > 0) {
            if (vp.virtW > 0 && vp.virtH > 0 && (vp.virtW != vp.viewW || vp.virtH != vp.viewH)) {
                return vp.virtW + "×" + vp.virtH + " → " + vp.viewW + "×" + vp.viewH + " · " + hz + "Hz";
            }
            if (vp.scale120 > 120) {
                return vp.viewW + "×" + vp.viewH + " (" + vp.logicalW() + "×" + vp.logicalH() + ") · " + hz + "Hz";
            }
            return vp.viewW + "×" + vp.viewH + " · " + hz + "Hz";
        }
        if (spec != null && spec.physW > 0 && spec.physH > 0) {
            return spec.physW + "×" + spec.physH + " · " + hz + "Hz";
        }
        return "";
    }

    private Intent buildControllerIntent(int displayId, int initialWinId) {
        Intent intent = new Intent();
        intent.setClassName(appCtx.getPackageName(), TOUCHPAD_ACTIVITY_CLASS);
        intent.putExtra(EXTRA_DISPLAY_ID, displayId);
        intent.putExtra(EXTRA_INITIAL_WIN_ID, initialWinId);
        intent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        return intent;
    }

    @SuppressWarnings("deprecation")
    void bringControllerToFront(Activity fg) {
        if (fg == null || fg.isFinishing() || fg.isDestroyed()) return;
        Activity ctrl = controllerActivity;
        if (ctrl == fg) return;
        if (ctrl != null && !ctrl.isFinishing() && !ctrl.isDestroyed()) {
            try {
                ActivityManager am = (ActivityManager) fg.getSystemService(Context.ACTIVITY_SERVICE);
                int tid = ctrl.getTaskId();
                if (am != null && tid > 0) {
                    for (ActivityManager.AppTask task : am.getAppTasks()) {
                        ActivityManager.RecentTaskInfo info = task.getTaskInfo();
                        int id = info != null ? (Build.VERSION.SDK_INT >= 29 ? info.taskId : info.id) : -1;
                        if (id == tid) {
                            WaylandClipboardBridge.syncClipboardFromAndroid(fg);
                            task.moveToFront();
                            return;
                        }
                    }
                }
            } catch (Throwable t) {
                Log.w(WaylandServer.TAG, "AppTask.moveToFront(controller) failed: " + t);
            }
        }
        ensureContext(fg);
        if (appCtx == null) return;
        try {
            Intent intent = buildControllerIntent(externalDisplayId, projectedWinId);
            if (fg instanceof WaylandActivity || fg instanceof ShortcutLaunchActivity) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
            WaylandClipboardBridge.syncClipboardFromAndroid(fg);
            fg.startActivity(intent);
        } catch (Throwable t) {
            Log.w(WaylandServer.TAG, "Failed to bring TouchpadControllerActivity to front: " + t);
        }
    }

    boolean startProjection(Activity caller, int displayId, int initialWinId) {
        ensureContext(caller);
        if (appCtx == null) return false;
        ensureMonitoring(appCtx);

        if (projecting || startingProjection) {
            if (displayId <= 0 || displayId == externalDisplayId) {
                if (initialWinId > 0) switchToWindow(initialWinId);
                if (caller != null && !isControllerActivity(caller)) bringControllerToFront(caller);
                return true;
            }
            stopProjectionInternal(false, false);
        }

        refreshAvailableDisplays();
        ExternalDisplayLogic.DisplaySpec chosen =
            ExternalDisplayLogic.selectBestDisplay(availableDisplays, displayId);
        if (chosen == null) return false;
        Display d = displayManager != null ? displayManager.getDisplay(chosen.displayId) : null;
        if (d == null || !d.isValid()) return false;

        List<ExternalDisplayLogic.WindowNode> nodes = WaylandWindowRegistry.snapshotWindowNodes();
        int targetWinId = 0;
        if (initialWinId > 0) {
            targetWinId = ExternalDisplayLogic.resolveProjectionTarget(nodes, initialWinId);
        }
        if (targetWinId <= 0) {
            targetWinId = ExternalDisplayLogic.selectNextProjectedWindow(nodes, 0);
        }

        String resMode = Distro.getExtResolution(appCtx);
        ExternalDisplayLogic.ExternalViewport vp =
            ExternalDisplayLogic.computeExternalViewport(resMode, chosen.physW, chosen.physH);
        float hz = chosen.refreshHz > 0f ? chosen.refreshHz : DesktopLogic.DEFAULT_REFRESH_HZ;

        pendingAutoProject = false;
        startingProjection = true;
        projecting = true;
        PortalBridge.syncFileChooserPolicy(appCtx);
        externalDisplayId = chosen.displayId;
        activeDisplay = chosen;
        activeViewport = vp;
        activeRefreshHz = hz;
        projectedWinId = targetWinId;
        activeSurfaceGen = 0L;
        projectedPopups.clear();
        resetCycleSnapshot();
        syncDisplayListener();

        /* Bind external host BEFORE detaching local WaylandActivity instances so local callbacks cannot clobber it. */
        if (targetWinId > 0) {
            WaylandWindowRegistry.bindExternalHost(targetWinId, this);
        }
        pushExternalDisplayInfo(chosen, vp, hz);

        Intent intent = buildControllerIntent(chosen.displayId, targetWinId);
        Activity launchFrom = (caller != null && !caller.isFinishing() && !caller.isDestroyed())
            ? caller : WaylandTaskController.foregroundActivity();
        try {
            if (launchFrom != null && !launchFrom.isFinishing() && !launchFrom.isDestroyed()) {
                if (launchFrom instanceof WaylandActivity || launchFrom instanceof ShortcutLaunchActivity) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                }
                launchFrom.startActivity(intent);
            } else {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                appCtx.startActivity(intent);
            }
        } catch (Throwable t) {
            Log.w(WaylandServer.TAG, "Failed to launch TouchpadControllerActivity: " + t);
            startingProjection = false;
            projecting = false;
            PortalBridge.syncFileChooserPolicy(appCtx);
            externalDisplayId = Display.INVALID_DISPLAY;
            activeDisplay = null;
            activeViewport = null;
            activeRefreshHz = DesktopLogic.DEFAULT_REFRESH_HZ;
            projectedWinId = 0;
            activeSurfaceGen = 0L;
            if (targetWinId > 0) WaylandWindowRegistry.unbindExternalHost(targetWinId, this);
            WaylandServer.restoreDefaultDisplayInfo();
            syncDisplayListener();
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
        if (controllerAct == null || controllerAct.isFinishing() || controllerAct.isDestroyed()) {
            return false;
        }
        ensureContext(controllerAct);
        ensureMonitoring(appCtx);
        cancelStartWatchdog();

        if (!projecting && !startingProjection) {
            Intent intent = controllerAct.getIntent();
            int intentDisplayId = intent != null ? intent.getIntExtra(EXTRA_DISPLAY_ID, Display.INVALID_DISPLAY) : Display.INVALID_DISPLAY;
            int intentWinId = intent != null ? intent.getIntExtra(EXTRA_INITIAL_WIN_ID, 0) : 0;
            refreshAvailableDisplays();
            ExternalDisplayLogic.DisplaySpec chosen =
                ExternalDisplayLogic.selectBestDisplay(availableDisplays, intentDisplayId);
            if (chosen == null) return false;
            List<ExternalDisplayLogic.WindowNode> nodes = WaylandWindowRegistry.snapshotWindowNodes();
            int targetWinId = intentWinId > 0
                ? ExternalDisplayLogic.resolveProjectionTarget(nodes, intentWinId) : 0;
            if (targetWinId <= 0) {
                targetWinId = ExternalDisplayLogic.selectNextProjectedWindow(nodes, 0);
            }
            projecting = true;
            startingProjection = true;
            PortalBridge.syncFileChooserPolicy(appCtx);
            externalDisplayId = chosen.displayId;
            projectedWinId = targetWinId;
            if (targetWinId > 0) WaylandWindowRegistry.bindExternalHost(targetWinId, this);
            WaylandTaskController.finishHandoffForProjection();
            WaylandWindowRegistry.detachAllLocalActivitiesForProjection();
            syncDisplayListener();
        }

        Display d = displayManager != null ? displayManager.getDisplay(externalDisplayId) : null;
        if (d == null || !d.isValid()) {
            controllerActivity = controllerAct;
            hostCallback = callback;
            stopProjectionInternal(true, true);
            return false;
        }

        if (presentation != null) {
            WaylandPresentation prev = presentation;
            presentation = null;
            int prevWin = prev.getBoundWinId();
            long prevGen = prev.getAttachedSurfaceGen();
            Surface prevSurf = prev.getCurrentSurface();
            if (prevWin > 0) {
                WaylandWindowRegistry.detachSurface(prevWin, this, prevGen, prevSurf);
            }
            prev.setBoundSurfaceState(0, 0L);
            prev.dismissSafe();
            activeSurfaceGen = 0L;
        }

        ExternalDisplayLogic.DisplaySpec spec = buildDisplaySpec(d, true);
        if (spec == null || !ExternalDisplayLogic.isUsableExternalDisplay(spec)) {
            controllerActivity = controllerAct;
            hostCallback = callback;
            stopProjectionInternal(true, true);
            return false;
        }
        String resMode = Distro.getExtResolution(appCtx);
        ExternalDisplayLogic.ExternalViewport vp =
            ExternalDisplayLogic.computeExternalViewport(resMode, spec.physW, spec.physH);
        float hz = spec.refreshHz > 0f ? spec.refreshHz : DesktopLogic.DEFAULT_REFRESH_HZ;

        activeDisplay = spec;
        activeViewport = vp;
        activeRefreshHz = hz;
        controllerActivity = controllerAct;
        hostCallback = callback;

        /* Re-validate projected window against current registry (it may have closed during launch). */
        List<ExternalDisplayLogic.WindowNode> nodes = WaylandWindowRegistry.snapshotWindowNodes();
        int targetWinId = projectedWinId > 0
            ? ExternalDisplayLogic.resolveProjectionTarget(nodes, projectedWinId) : 0;
        if (targetWinId <= 0) {
            targetWinId = ExternalDisplayLogic.selectNextProjectedWindow(nodes, 0);
        }
        if (projectedWinId > 0 && projectedWinId != targetWinId) {
            WaylandWindowRegistry.unbindExternalHost(projectedWinId, this);
        }
        projectedWinId = targetWinId;
        if (targetWinId > 0) {
            WaylandWindowRegistry.bindExternalHost(targetWinId, this);
            WaylandTaskController.markWindowActive(WaylandWindowRegistry.getWindowEntry(targetWinId));
        }

        WaylandPresentation pres = new WaylandPresentation(controllerAct, d, this);
        if (callback != null) {
            String[] labels = callback.getIdleBannerLabels();
            if (labels != null && labels.length >= 2) {
                pres.setIdleLabels(labels[0], labels[1]);
            }
        }
        pres.setIdleBadge(formatIdleBadge(spec, vp, hz));
        pres.setIdleVisible(targetWinId <= 0);
        if (!pres.showSafe()) {
            Log.w(WaylandServer.TAG, "WaylandPresentation.showSafe failed during attachController; rolling back");
            stopProjectionInternal(true, false);
            return false;
        }

        presentation = pres;
        startingProjection = false;
        projecting = true;
        if (pres.getTargetRefreshHz() > 0f) {
            activeRefreshHz = pres.getTargetRefreshHz();
            pres.setIdleBadge(formatIdleBadge(activeDisplay, activeViewport, activeRefreshHz));
        }
        pushExternalDisplayInfo(activeDisplay, activeViewport, activeRefreshHz);

        if (callback != null) {
            callback.onExternalMetricsChanged(activeDisplay, activeViewport, activeRefreshHz);
            notifyCallbackProjectedWindow(targetWinId);
        }

        Surface readySurf = pres.getCurrentSurface();
        if (targetWinId > 0 && readySurf != null) {
            attachProjectedWindowToSurface(targetWinId, readySurf, pres.getSurfaceWidth(), pres.getSurfaceHeight());
        }

        WaylandClipboardBridge.syncClipboardFromAndroid(controllerAct);
        notifyStateChanged();
        return true;
    }

    void onControllerResumed(Activity controllerAct) {
        if (controllerAct == null || controllerAct != controllerActivity || !projecting) return;
        WaylandClipboardBridge.syncClipboardFromAndroid(controllerAct);
        if (projectedWinId > 0) {
            WaylandServer.setFocus(projectedWinId, true);
            WaylandServer.setSoftCursor(projectedWinId, true);
        }
        if (presentation != null && !presentation.isShowing()) {
            if (!presentation.showSafe()) {
                Display d = displayManager != null ? displayManager.getDisplay(externalDisplayId) : null;
                stopProjectionInternal(true, d == null || !d.isValid());
            }
        }
    }

    void onControllerDestroyed(Activity controllerAct, boolean finishing) {
        if (controllerAct == null || controllerAct != controllerActivity) return;
        if (finishing) {
            controllerActivity = null;
            hostCallback = null;
            if (projecting || startingProjection) {
                stopProjectionInternal(true, false);
            }
            return;
        }
        /* Non-finishing destruction (e.g. phone config change): dismiss old Presentation and wait for re-attach. */
        WaylandPresentation oldPres = presentation;
        presentation = null;
        controllerActivity = null;
        hostCallback = null;
        cancelVsync();
        if (oldPres != null) {
            int oldWin = oldPres.getBoundWinId();
            long oldGen = oldPres.getAttachedSurfaceGen();
            Surface oldSurf = oldPres.getCurrentSurface();
            if (oldWin > 0) {
                WaylandWindowRegistry.detachSurface(oldWin, this, oldGen, oldSurf);
            }
            oldPres.setBoundSurfaceState(0, 0L);
            oldPres.dismissSafe();
        }
        activeSurfaceGen = 0L;
        if (projecting) {
            startingProjection = true;
            armStartWatchdog();
        }
    }

    void stopProjection(boolean handbackToPhone) {
        stopProjectionInternal(handbackToPhone, false);
    }

    private void stopProjectionInternal(boolean handbackToPhone, boolean disconnected) {
        if (stoppingProjection) return;
        if (!projecting && !startingProjection && presentation == null && controllerActivity == null) return;
        stoppingProjection = true;
        try {
            cancelStartWatchdog();
            cancelVsync();

            boolean wasStarting = startingProjection;
            int handbackWinId = projectedWinId;
            long detachGen = activeSurfaceGen;
            WaylandPresentation oldPres = presentation;
            Surface oldSurface = oldPres != null ? oldPres.getCurrentSurface() : null;
            Activity oldCtrl = controllerActivity;
            TouchpadHostCallback oldCb = hostCallback;

            projecting = false;
            startingProjection = false;
            PortalBridge.syncFileChooserPolicy(appCtx);
            pendingAutoProject = false;
            externalDisplayId = Display.INVALID_DISPLAY;
            activeDisplay = null;
            activeViewport = null;
            activeRefreshHz = DesktopLogic.DEFAULT_REFRESH_HZ;
            projectedWinId = 0;
            activeSurfaceGen = 0L;
            presentation = null;
            controllerActivity = null;
            hostCallback = null;
            projectedPopups.clear();
            resetCycleSnapshot();

            if (handbackWinId > 0) {
                WaylandServer.setSoftCursor(handbackWinId, false);
                WaylandServer.setVirtualModifiers(handbackWinId, 0);
                WaylandServer.setFocus(handbackWinId, false);
                WaylandWindowRegistry.detachSurface(handbackWinId, this, detachGen, oldSurface);
            }
            WaylandWindowRegistry.unbindAllExternalHosts(this);

            if (oldPres != null) {
                oldPres.setBoundSurfaceState(0, 0L);
                oldPres.dismissSafe();
            }

            WaylandServer.restoreDefaultDisplayInfo();

            /* Perform BAL-safe handback to Display 0 BEFORE finishing TouchpadControllerActivity. */
            if (handbackToPhone && WaylandServer.isRunning()) {
                List<ExternalDisplayLogic.WindowNode> nodes = WaylandWindowRegistry.snapshotWindowNodes();
                int targetHandback = handbackWinId > 0
                    ? ExternalDisplayLogic.resolveProjectionTarget(nodes, handbackWinId) : 0;
                if (targetHandback <= 0) {
                    targetHandback = ExternalDisplayLogic.selectNextProjectedWindow(nodes, 0);
                }
                if (targetHandback > 0) {
                    Activity launcher = pickForegroundLauncher(oldCtrl, wasStarting);
                    if (launcher != null) {
                        boolean ok = WaylandTaskController.bringToFront(launcher, targetHandback, true);
                        if (!ok) {
                            WaylandWindowRegistry.WindowEntry e = WaylandWindowRegistry.getWindowEntry(targetHandback);
                            if (e != null) WaylandTaskController.markPendingBalWithNotif(e);
                        }
                    } else {
                        WaylandWindowRegistry.WindowEntry e = WaylandWindowRegistry.getWindowEntry(targetHandback);
                        if (e != null) WaylandTaskController.markPendingBalWithNotif(e);
                    }
                }
            }

            if (oldCb != null) {
                try { oldCb.onProjectionEnded(disconnected); } catch (Throwable ignored) {}
            }
            if (oldCtrl != null && !oldCtrl.isFinishing() && !oldCtrl.isDestroyed()) {
                oldCtrl.finish();
            }

            syncDisplayListener();
            notifyStateChanged();
        } finally {
            stoppingProjection = false;
        }
    }

    private Activity pickForegroundLauncher(Activity oldCtrl, boolean wasStarting) {
        Activity fg = WaylandTaskController.foregroundActivity();
        if (fg != null && !fg.isFinishing() && !fg.isDestroyed()) return fg;
        if (wasStarting && oldCtrl != null && !oldCtrl.isFinishing() && !oldCtrl.isDestroyed()) {
            return oldCtrl;
        }
        return null;
    }

    private void attachProjectedWindowToSurface(int winId, Surface surface, int width, int height) {
        if (winId <= 0 || surface == null || !surface.isValid() || width <= 0 || height <= 0) return;
        ExternalDisplayLogic.ExternalViewport vp = activeViewport;
        if (vp == null) {
            String mode = appCtx != null ? Distro.getExtResolution(appCtx) : ExternalDisplayLogic.DEFAULT_MODE;
            vp = ExternalDisplayLogic.computeExternalViewport(mode, width, height);
            activeViewport = vp;
        }
        WaylandServer.setWindowRefreshRate(winId, activeRefreshHz);
        long gen = WaylandWindowRegistry.attachExternalSurface(
            winId, this, surface, width, height, vp.virtW, vp.virtH, vp.scale120);
        activeSurfaceGen = gen;
        if (presentation != null) {
            presentation.setBoundSurfaceState(winId, gen);
            presentation.setIdleVisible(false);
        }
        Context clipCtx = controllerActivity != null ? controllerActivity : appCtx;
        if (clipCtx != null) WaylandClipboardBridge.syncClipboardFromAndroid(clipCtx);
        WaylandServer.setFocus(winId, true);
        WaylandServer.setSoftCursor(winId, true);
        WaylandWindowRegistry.WindowEntry e = WaylandWindowRegistry.getWindowEntry(winId);
        if (e != null && e.vsyncPending) {
            e.vsyncPending = false;
            scheduleExternalVsync(winId);
        }
        if (presentation != null) {
            presentation.updateFallbackCursorOverlay();
        }
    }

    private void notifyCallbackProjectedWindow(int winId) {
        TouchpadHostCallback cb = hostCallback;
        if (cb == null) return;
        WaylandWindowRegistry.WindowEntry e = WaylandWindowRegistry.getWindowEntry(winId);
        if (e == null) {
            cb.onProjectedWindowChanged(0, "", 0, 0, 0, false, false);
        } else {
            cb.onProjectedWindowChanged(
                e.winId,
                e.title != null ? e.title : "",
                e.imeState,
                e.imeHint,
                e.imePurpose,
                e.imeSuppressAuto,
                e.pointerLocked);
        }
    }

    boolean switchToWindow(int winId) {
        if (!projecting && !startingProjection) return false;
        int targetWinId = 0;
        if (winId > 0) {
            List<ExternalDisplayLogic.WindowNode> nodes = WaylandWindowRegistry.snapshotWindowNodes();
            targetWinId = ExternalDisplayLogic.resolveProjectionTarget(nodes, winId);
            if (targetWinId <= 0) return false;
        }

        if (targetWinId == projectedWinId) {
            if (targetWinId > 0) {
                WaylandTaskController.markWindowActive(WaylandWindowRegistry.getWindowEntry(targetWinId));
                if (presentation != null && activeSurfaceGen == 0L) {
                    Surface s = presentation.getCurrentSurface();
                    if (s != null) {
                        attachProjectedWindowToSurface(targetWinId, s,
                            presentation.getSurfaceWidth(), presentation.getSurfaceHeight());
                    }
                } else {
                    WaylandServer.setFocus(targetWinId, true);
                    WaylandServer.setSoftCursor(targetWinId, true);
                }
            }
            return true;
        }

        int oldWinId = projectedWinId;
        long oldGen = activeSurfaceGen;
        Surface curSurface = presentation != null ? presentation.getCurrentSurface() : null;
        if (oldWinId > 0) {
            cancelVsync();
            WaylandServer.setSoftCursor(oldWinId, false);
            WaylandServer.setVirtualModifiers(oldWinId, 0);
            WaylandServer.setFocus(oldWinId, false);
            WaylandWindowRegistry.detachSurface(oldWinId, this, oldGen, curSurface);
            WaylandWindowRegistry.unbindExternalHost(oldWinId, this);
        }
        projectedPopups.clear();
        if (presentation != null) {
            presentation.clearLegacyPopups();
            presentation.setBoundSurfaceState(0, 0L);
        }
        activeSurfaceGen = 0L;
        projectedWinId = targetWinId;

        if (targetWinId > 0) {
            WaylandWindowRegistry.WindowEntry entry = WaylandWindowRegistry.getWindowEntry(targetWinId);
            if (entry == null) {
                projectedWinId = 0;
                if (presentation != null) {
                    presentation.setIdleVisible(true);
                    presentation.updateFallbackCursorOverlay();
                }
                notifyCallbackProjectedWindow(0);
                notifyStateChanged();
                return false;
            }
            WaylandTaskController.markWindowActive(entry);
            WaylandWindowRegistry.bindExternalHost(targetWinId, this);
            if (presentation != null) {
                presentation.setIdleVisible(false);
                Surface s = presentation.getCurrentSurface();
                if (s != null) {
                    attachProjectedWindowToSurface(targetWinId, s,
                        presentation.getSurfaceWidth(), presentation.getSurfaceHeight());
                } else {
                    WaylandServer.setWindowRefreshRate(targetWinId, activeRefreshHz);
                    Context clipCtx = controllerActivity != null ? controllerActivity : appCtx;
                    if (clipCtx != null) WaylandClipboardBridge.syncClipboardFromAndroid(clipCtx);
                    WaylandServer.setFocus(targetWinId, true);
                    WaylandServer.setSoftCursor(targetWinId, true);
                }
            }
            notifyCallbackProjectedWindow(targetWinId);
        } else {
            if (presentation != null) {
                presentation.setIdleVisible(true);
                presentation.updateFallbackCursorOverlay();
            }
            notifyCallbackProjectedWindow(0);
        }

        notifyStateChanged();
        if (targetWinId > 0) WaylandWindowRegistry.notifyWindowChanged(targetWinId);
        return true;
    }

    boolean cycleWindow(boolean reverse) {
        if (!projecting) return false;
        List<ExternalDisplayLogic.WindowNode> nodes = WaylandWindowRegistry.snapshotWindowNodes();
        if (nodes.isEmpty()) return false;

        long now = SystemClock.uptimeMillis();
        if (cycleSnapshot == null || cycleSnapshot.isEmpty() || (now - cycleSnapshotMs) > CYCLE_SNAPSHOT_TIMEOUT_MS) {
            cycleSnapshot = new ArrayList<>(ExternalDisplayLogic.buildCycleOrder(nodes));
        } else {
            for (Iterator<Integer> it = cycleSnapshot.iterator(); it.hasNext(); ) {
                Integer id = it.next();
                if (id == null || id <= 0 || ExternalDisplayLogic.resolveProjectionTarget(nodes, id) != id) {
                    it.remove();
                }
            }
            if (cycleSnapshot.isEmpty()) {
                cycleSnapshot = new ArrayList<>(ExternalDisplayLogic.buildCycleOrder(nodes));
            }
        }
        cycleSnapshotMs = now;

        int nextId = ExternalDisplayLogic.cycleProjectedWindow(cycleSnapshot, projectedWinId, reverse);
        if (nextId <= 0) return false;
        if (nextId == projectedWinId) return true;
        return switchToWindow(nextId);
    }

    void onDisplaySettingsChanged() {
        if (!projecting || activeDisplay == null) return;
        ensureContext(null);
        if (appCtx == null) return;

        int surfW = (presentation != null && presentation.getSurfaceWidth() > 0)
            ? presentation.getSurfaceWidth() : activeDisplay.physW;
        int surfH = (presentation != null && presentation.getSurfaceHeight() > 0)
            ? presentation.getSurfaceHeight() : activeDisplay.physH;
        String resMode = Distro.getExtResolution(appCtx);
        ExternalDisplayLogic.ExternalViewport newVp =
            ExternalDisplayLogic.computeExternalViewport(resMode, surfW, surfH);
        ExternalDisplayLogic.ExternalViewport oldVp = activeViewport;
        boolean changed = oldVp == null
            || oldVp.viewW != newVp.viewW || oldVp.viewH != newVp.viewH
            || oldVp.virtW != newVp.virtW || oldVp.virtH != newVp.virtH
            || oldVp.scale120 != newVp.scale120;

        activeViewport = newVp;
        if (presentation != null) {
            presentation.setIdleBadge(formatIdleBadge(activeDisplay, newVp, activeRefreshHz));
        }
        pushExternalDisplayInfo(activeDisplay, newVp, activeRefreshHz);
        if (changed && projectedWinId > 0 && presentation != null) {
            Surface s = presentation.getCurrentSurface();
            if (s != null) {
                attachProjectedWindowToSurface(projectedWinId, s, surfW, surfH);
            }
        }
        TouchpadHostCallback cb = hostCallback;
        if (cb != null) {
            cb.onExternalMetricsChanged(activeDisplay, newVp, activeRefreshHz);
        }
        notifyStateChanged();
    }

    void onDockSettingsChanged() {
        ensureContext(null);
        String pos = appCtx != null ? Distro.getExtDockPos(appCtx) : ExternalDisplayLogic.DEFAULT_DOCK_POS;
        TouchpadHostCallback cb = hostCallback;
        if (cb != null) cb.onDockPositionChanged(pos);
        notifyStateChanged();
    }

    void onHwKbdSettingsChanged() {
        notifyStateChanged();
    }

    void notifySettingsChanged() {
        notifyStateChanged();
    }

    void onWaylandServerStarted() {
        ensureContext(null);
        syncDisplayListener();
        if (projecting && activeDisplay != null && activeViewport != null) {
            pushExternalDisplayInfo(activeDisplay, activeViewport, activeRefreshHz);
        }
    }

    void onWaylandServerStopped() {
        if (projecting || startingProjection) {
            stopProjectionInternal(false, false);
        } else {
            pendingAutoProject = false;
            syncDisplayListener();
        }
    }

    /* --- Window lifecycle hooks from WaylandTaskController --- */

    void onWindowOpenedWhileProjecting(WaylandWindowRegistry.WindowEntry e,
                                       boolean fromPendingLaunch, Activity fg) {
        if ((!projecting && !startingProjection) || e == null) return;
        resetCycleSnapshot();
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
        if (!projecting && !startingProjection) return;
        resetCycleSnapshot();
        if (winId == projectedWinId) {
            cancelVsync();
            projectedWinId = 0;
            activeSurfaceGen = 0L;
            projectedPopups.clear();
            if (presentation != null) {
                presentation.clearLegacyPopups();
                presentation.setBoundSurfaceState(0, 0L);
            }
            List<ExternalDisplayLogic.WindowNode> remaining = WaylandWindowRegistry.snapshotWindowNodes();
            int nextId = ExternalDisplayLogic.selectNextProjectedWindow(remaining, closedParentWinId);
            if (nextId > 0) {
                switchToWindow(nextId);
            } else {
                if (presentation != null) {
                    presentation.setIdleVisible(true);
                    presentation.updateFallbackCursorOverlay();
                }
                notifyCallbackProjectedWindow(0);
                notifyStateChanged();
            }
        } else {
            notifyStateChanged();
        }
    }

    void onWindowHierarchyOrModalChanged(int changedWinId, boolean parentChanged) {
        if ((!projecting && !startingProjection) || projectedWinId <= 0) return;
        resetCycleSnapshot();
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
        if (pres != presentation || !projecting || surface == null || !surface.isValid() || width <= 0 || height <= 0) {
            return;
        }
        String mode = appCtx != null ? Distro.getExtResolution(appCtx) : ExternalDisplayLogic.DEFAULT_MODE;
        ExternalDisplayLogic.ExternalViewport vp =
            ExternalDisplayLogic.computeExternalViewport(mode, width, height);
        float hz = pres.getTargetRefreshHz() > 0f ? pres.getTargetRefreshHz() : activeRefreshHz;
        activeViewport = vp;
        activeRefreshHz = hz;
        pres.setIdleBadge(formatIdleBadge(activeDisplay, vp, hz));
        pushExternalDisplayInfo(activeDisplay, vp, hz);
        TouchpadHostCallback cb = hostCallback;
        if (cb != null) {
            cb.onExternalMetricsChanged(activeDisplay, vp, hz);
        }
        if (projectedWinId > 0) {
            attachProjectedWindowToSurface(projectedWinId, surface, width, height);
        }
    }

    void onPresentationSurfaceDestroyed(WaylandPresentation pres, int oldWinId, long oldGen, Surface surface) {
        cancelVsync();
        if (oldWinId > 0) {
            WaylandWindowRegistry.detachSurface(oldWinId, this, oldGen, surface);
            if (pres == presentation && oldWinId == projectedWinId && oldGen == activeSurfaceGen) {
                activeSurfaceGen = 0L;
            }
        }
    }

    void onPresentationDisplayRemoved(WaylandPresentation pres) {
        if (pres == presentation && (projecting || startingProjection)) {
            stopProjectionInternal(true, true);
        }
    }

    void onPresentationStopped(WaylandPresentation pres) {
        if (pres == presentation && (projecting || startingProjection) && !stoppingProjection) {
            Display d = displayManager != null ? displayManager.getDisplay(externalDisplayId) : null;
            boolean disconnected = (d == null || !d.isValid());
            if (!disconnected && (PortalBridge.hasActivePicker() || WaylandTaskController.foregroundActivity() != null)) {
                return; /* Transient OEM occlusion behind PortalActivity/SAF or in-app Oronix Activity; onControllerResumed() re-shows. */
            }
            stopProjectionInternal(true, disconnected);
        }
    }

    void notifyCursorMoved() {
        if (projecting && projectedWinId > 0 && presentation != null && !WaylandServer.hasSurfaceControl()) {
            presentation.updateFallbackCursorOverlay();
        }
    }

    /* --- WaylandWindowHost implementation --- */

    @Override public boolean isHostAlive() { return projecting || startingProjection; }
    @Override public boolean isExternalHost() { return true; }

    @Override
    public void onHostTitleChanged(int winId, String title) {
        if (winId == projectedWinId && hostCallback != null) {
            hostCallback.onProjectedWindowTitleChanged(winId, title != null ? title : "");
        }
    }

    @Override
    public void onHostClientSizeChanged(int winId, int w, int h) {
        /* External display always maximizes windows to fill the external viewport. */
    }

    @Override
    public void onHostRequestVsync(int winId) {
        if (projecting && winId == projectedWinId) {
            scheduleExternalVsync(winId);
        }
    }

    @Override
    public void onHostPopupOpen(int winId, int popupId, int x, int y, int w, int h) {
        if (!projecting || winId != projectedWinId) return;
        projectedPopups.put(popupId, true);
        if (!WaylandServer.hasSurfaceControl() && presentation != null) {
            presentation.openLegacyPopup(popupId, x, y, w, h);
        }
    }

    @Override
    public void onHostPopupUpdate(int winId, int popupId, int x, int y, int w, int h) {
        if (!projecting || winId != projectedWinId) return;
        if (!WaylandServer.hasSurfaceControl() && presentation != null) {
            presentation.updateLegacyPopup(popupId, x, y, w, h);
        }
    }

    @Override
    public void onHostPopupRaise(int winId, int popupId) {
        if (!projecting || winId != projectedWinId) return;
        if (!WaylandServer.hasSurfaceControl() && presentation != null) {
            presentation.raiseLegacyPopup(popupId);
        }
    }

    @Override
    public void onHostPopupClose(int winId, int popupId) {
        projectedPopups.delete(popupId);
        if (presentation != null) {
            presentation.closeLegacyPopup(popupId);
        }
    }

    @Override
    public void onHostImeState(int winId, int state, int hint, int purpose, boolean suppressAuto) {
        if (winId == projectedWinId && hostCallback != null) {
            hostCallback.onProjectedImeState(winId, state, hint, purpose, suppressAuto);
        }
    }

    @Override
    public void onHostImeSurrounding(int winId, byte[] utf8, int cursorByte, int anchorByte, int cause) {
        if (winId == projectedWinId && hostCallback != null) {
            hostCallback.onProjectedImeSurrounding(winId, utf8, cursorByte, anchorByte, cause);
        }
    }

    @Override
    public void onHostImeCursor(int winId, int x, int y, int w, int h) {
        if (winId == projectedWinId && hostCallback != null) {
            hostCallback.onProjectedImeCursor(winId, x, y, w, h);
        }
    }

    @Override
    public void onHostPointerLockChanged(int winId, boolean locked) {
        if (winId == projectedWinId && hostCallback != null) {
            hostCallback.onProjectedPointerLockChanged(winId, locked);
        }
    }
}
