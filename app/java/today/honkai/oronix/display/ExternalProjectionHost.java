package today.honkai.oronix.display;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.util.Log;
import android.util.SparseBooleanArray;
import android.view.Choreographer;
import android.view.Display;
import android.view.Surface;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import today.honkai.oronix.ShortcutLaunchActivity;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.x11.WaylandClipboardBridge;

/**
 * Owns active WaylandPresentation lifecycle, external surface attach/detach, resolution and
 * refresh-rate coordination, Choreographer vsync scheduling, dock settings dispatch, and
 * TouchpadControllerActivity launch/bring-to-front helpers.
 */
final class ExternalProjectionHost {
    static final class TeardownSnapshot {
        final long detachGen;
        final WaylandPresentation oldPres;
        final Surface oldSurface;

        TeardownSnapshot(long detachGen, WaylandPresentation oldPres, Surface oldSurface) {
            this.detachGen = detachGen;
            this.oldPres = oldPres;
            this.oldSurface = oldSurface;
        }
    }

    private final ExternalDisplayController owner;
    private final SparseBooleanArray projectedPopups = new SparseBooleanArray();

    private int externalDisplayId = Display.INVALID_DISPLAY;
    private volatile ExternalDisplayLogic.DisplaySpec activeDisplay;
    private volatile ExternalDisplayLogic.ExternalViewport activeViewport;
    private volatile float activeRefreshHz = ViewportLayoutLogic.DEFAULT_REFRESH_HZ;
    private long activeSurfaceGen = 0L;
    private WaylandPresentation presentation;

    private boolean vsyncScheduled = false;
    private int vsyncWinId = 0;
    private List<Integer> cycleSnapshot;
    private long cycleSnapshotMs = 0L;
    private final Choreographer.FrameCallback frameCb;

    ExternalProjectionHost(ExternalDisplayController owner) {
        this.owner = owner;
        this.frameCb = frameTimeNanos -> {
            vsyncScheduled = false;
            int wid = vsyncWinId;
            vsyncWinId = 0;
            if (this.owner.isProjectionActive() && wid > 0 && wid == this.owner.getProjectedWinId()) {
                WaylandServer.onVsync(wid, (int) (frameTimeNanos / 1_000_000L));
            }
        };
    }

    void resetCycleSnapshot() {
        cycleSnapshot = null;
        cycleSnapshotMs = 0L;
    }

    int selectNextCycleWindow(List<ExternalDisplayLogic.WindowNode> nodes, int projectedWinId,
                              boolean reverse, long nowMs, long timeoutMs) {
        if (nodes == null || nodes.isEmpty()) return 0;
        if (cycleSnapshot == null || cycleSnapshot.isEmpty() || (nowMs - cycleSnapshotMs) > timeoutMs) {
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
        cycleSnapshotMs = nowMs;
        return ExternalDisplayLogic.cycleProjectedWindow(cycleSnapshot, projectedWinId, reverse);
    }

    int getExternalDisplayId() { return externalDisplayId; }
    ExternalDisplayLogic.DisplaySpec getActiveDisplay() { return activeDisplay; }
    ExternalDisplayLogic.ExternalViewport getActiveViewport() { return activeViewport; }
    float getActiveRefreshHz() { return activeRefreshHz; }
    boolean hasPresentation() { return presentation != null; }
    boolean isCurrentPresentation(WaylandPresentation pres) { return pres != null && pres == presentation; }
    boolean hasProjectedPopups() { return projectedPopups.size() > 0; }

    void onPopupOpen(int popupId) { projectedPopups.put(popupId, true); }
    void onPopupClose(int popupId) { projectedPopups.delete(popupId); }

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

    void initSession(int displayId, ExternalDisplayLogic.DisplaySpec spec,
                     ExternalDisplayLogic.ExternalViewport vp, float refreshHz) {
        externalDisplayId = displayId;
        activeDisplay = spec;
        activeViewport = vp;
        activeRefreshHz = refreshHz;
        activeSurfaceGen = 0L;
        projectedPopups.clear();
    }

    void resetSessionFields() {
        externalDisplayId = Display.INVALID_DISPLAY;
        activeDisplay = null;
        activeViewport = null;
        activeRefreshHz = ViewportLayoutLogic.DEFAULT_REFRESH_HZ;
        activeSurfaceGen = 0L;
        presentation = null;
        projectedPopups.clear();
    }

    void cancelVsync() {
        if (vsyncScheduled) {
            Choreographer.getInstance().removeFrameCallback(frameCb);
            vsyncScheduled = false;
        }
        vsyncWinId = 0;
    }

    void scheduleVsync(int winId) {
        if (!owner.isProjectionActive() || winId <= 0 || winId != owner.getProjectedWinId()) return;
        vsyncWinId = winId;
        if (!vsyncScheduled) {
            vsyncScheduled = true;
            Choreographer.getInstance().postFrameCallback(frameCb);
        }
    }

    void pushExternalDisplayInfo(ExternalDisplayLogic.DisplaySpec spec,
                                 ExternalDisplayLogic.ExternalViewport vp,
                                 float refreshHz) {
        if (spec == null || vp == null) return;
        int effW = vp.effectivePhysW();
        int effH = vp.effectivePhysH();
        if (effW <= 0 || effH <= 0) return;
        int[] mm = ExternalDisplayLogic.sanitizePhysicalMetrics(
            spec.physW, spec.physH, effW, effH, vp.scale120, spec.xdpi, spec.ydpi);
        int refreshMhz = Math.round((refreshHz > 0f ? refreshHz : ViewportLayoutLogic.DEFAULT_REFRESH_HZ) * 1000f);
        WaylandServer.updateDisplayInfo(effW, effH, mm[0], mm[1], vp.scale120, refreshMhz);
    }

    void pushActiveDisplayInfo() {
        if (activeDisplay != null && activeViewport != null) {
            pushExternalDisplayInfo(activeDisplay, activeViewport, activeRefreshHz);
        }
    }

    static String formatIdleBadge(ExternalDisplayLogic.DisplaySpec spec,
                                  ExternalDisplayLogic.ExternalViewport vp,
                                  float refreshHz) {
        int hz = Math.round(refreshHz > 0f ? refreshHz : ViewportLayoutLogic.DEFAULT_REFRESH_HZ);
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

    void dismissCurrentPresentation() {
        WaylandPresentation prev = presentation;
        presentation = null;
        if (prev != null) {
            int prevWin = prev.getBoundWinId();
            long prevGen = prev.getAttachedSurfaceGen();
            Surface prevSurf = prev.getCurrentSurface();
            if (prevWin > 0) {
                WaylandWindowRegistry.detachSurface(prevWin, owner, prevGen, prevSurf);
            }
            prev.setBoundSurfaceState(0, 0L);
            prev.dismissSafe();
        }
        activeSurfaceGen = 0L;
    }

    boolean showPresentation(Activity controllerAct, Display display,
                             ExternalDisplayLogic.DisplaySpec spec,
                             ExternalDisplayLogic.ExternalViewport vp, float hz,
                             int targetWinId, ExternalDisplayController.TouchpadHostCallback callback) {
        dismissCurrentPresentation();
        activeDisplay = spec;
        activeViewport = vp;
        activeRefreshHz = hz;

        WaylandPresentation pres = new WaylandPresentation(controllerAct, display, owner);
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
            return false;
        }

        presentation = pres;
        if (pres.getTargetRefreshHz() > 0f) {
            activeRefreshHz = pres.getTargetRefreshHz();
            pres.setIdleBadge(formatIdleBadge(activeDisplay, activeViewport, activeRefreshHz));
        }
        pushExternalDisplayInfo(activeDisplay, activeViewport, activeRefreshHz);
        return true;
    }

    boolean ensureShowingOnResume() {
        if (presentation != null && !presentation.isShowing()) {
            return presentation.showSafe();
        }
        return true;
    }

    void attachReadySurfaceIfAvailable(Context appCtx, Activity controllerAct, int targetWinId) {
        if (presentation == null || targetWinId <= 0) return;
        Surface readySurf = presentation.getCurrentSurface();
        if (readySurf != null) {
            attachProjectedWindowToSurface(
                appCtx, controllerAct, targetWinId, readySurf,
                presentation.getSurfaceWidth(), presentation.getSurfaceHeight());
        }
    }

    void reattachProjectedSurface(Context appCtx, Activity controllerAct, int winId) {
        if (presentation == null || winId <= 0) return;
        Surface s = presentation.getCurrentSurface();
        int w = presentation.getSurfaceWidth();
        int h = presentation.getSurfaceHeight();
        if (s != null && s.isValid() && w > 0 && h > 0) {
            attachProjectedWindowToSurface(appCtx, controllerAct, winId, s, w, h);
        }
    }

    void attachProjectedWindowToSurface(Context appCtx, Activity controllerAct,
                                        int winId, Surface surface, int width, int height) {
        if (winId <= 0 || surface == null || !surface.isValid() || width <= 0 || height <= 0) return;
        ExternalDisplayLogic.ExternalViewport vp = activeViewport;
        if (vp == null) {
            String mode = appCtx != null ? PrefsStore.getExtResolution(appCtx) : ExternalDisplayLogic.DEFAULT_MODE;
            vp = ExternalDisplayLogic.computeExternalViewport(mode, width, height);
            activeViewport = vp;
        }
        WaylandServer.setWindowRefreshRate(winId, activeRefreshHz);
        long gen = WaylandWindowRegistry.attachExternalSurface(
            winId, owner, surface, width, height, vp.virtW, vp.virtH, vp.scale120);
        activeSurfaceGen = gen;
        if (presentation != null) {
            presentation.setBoundSurfaceState(winId, gen);
            presentation.setIdleVisible(false);
        }
        Context clipCtx = controllerAct != null ? controllerAct : appCtx;
        if (clipCtx != null) WaylandClipboardBridge.syncClipboardFromAndroid(clipCtx);
        WaylandServer.setFocus(winId, true);
        WaylandServer.setSoftCursor(winId, true);
        WaylandWindowRegistry.WindowEntry e = WaylandWindowRegistry.getWindowEntry(winId);
        if (e != null && e.vsyncPending) {
            e.vsyncPending = false;
            scheduleVsync(winId);
        }
    }

    void focusOrAttachExistingWindow(Context appCtx, Activity controllerAct, int targetWinId) {
        if (presentation != null && activeSurfaceGen == 0L) {
            Surface s = presentation.getCurrentSurface();
            if (s != null) {
                attachProjectedWindowToSurface(appCtx, controllerAct, targetWinId, s,
                    presentation.getSurfaceWidth(), presentation.getSurfaceHeight());
            }
        } else {
            WaylandServer.setFocus(targetWinId, true);
            WaylandServer.setSoftCursor(targetWinId, true);
        }
    }

    void detachProjectedWindow(int oldWinId) {
        long oldGen = activeSurfaceGen;
        Surface curSurface = presentation != null ? presentation.getCurrentSurface() : null;
        if (oldWinId > 0) {
            cancelVsync();
            WaylandServer.setSoftCursor(oldWinId, false);
            WaylandServer.setVirtualModifiers(oldWinId, 0);
            WaylandServer.setFocus(oldWinId, false);
            WaylandWindowRegistry.detachSurface(oldWinId, owner, oldGen, curSurface);
            WaylandWindowRegistry.unbindExternalHost(oldWinId, owner);
        }
        projectedPopups.clear();
        if (presentation != null) presentation.setBoundSurfaceState(0, 0L);
        activeSurfaceGen = 0L;
    }

    void bindSwitchedWindow(Context appCtx, Activity controllerAct, int targetWinId) {
        if (presentation == null) return;
        presentation.setIdleVisible(false);
        Surface s = presentation.getCurrentSurface();
        if (s != null) {
            attachProjectedWindowToSurface(appCtx, controllerAct, targetWinId, s,
                presentation.getSurfaceWidth(), presentation.getSurfaceHeight());
        } else {
            WaylandServer.setWindowRefreshRate(targetWinId, activeRefreshHz);
            Context clipCtx = controllerAct != null ? controllerAct : appCtx;
            if (clipCtx != null) WaylandClipboardBridge.syncClipboardFromAndroid(clipCtx);
            WaylandServer.setFocus(targetWinId, true);
            WaylandServer.setSoftCursor(targetWinId, true);
        }
    }

    void resetForClosedProjectedWindow() {
        cancelVsync();
        activeSurfaceGen = 0L;
        projectedPopups.clear();
        if (presentation != null) presentation.setBoundSurfaceState(0, 0L);
    }

    void setIdleVisible(boolean idle) {
        if (presentation != null) presentation.setIdleVisible(idle);
    }

    TeardownSnapshot snapshotAndResetForStop() {
        cancelVsync();
        WaylandPresentation oldPres = presentation;
        Surface oldSurface = oldPres != null ? oldPres.getCurrentSurface() : null;
        TeardownSnapshot snap = new TeardownSnapshot(activeSurfaceGen, oldPres, oldSurface);
        resetSessionFields();
        return snap;
    }

    void finishStopTeardown(int handbackWinId, TeardownSnapshot snap) {
        if (handbackWinId > 0) {
            WaylandServer.setSoftCursor(handbackWinId, false);
            WaylandServer.setVirtualModifiers(handbackWinId, 0);
            WaylandServer.setFocus(handbackWinId, false);
            WaylandWindowRegistry.detachSurface(handbackWinId, owner, snap.detachGen, snap.oldSurface);
        }
        WaylandWindowRegistry.unbindAllExternalHosts(owner);
        if (snap.oldPres != null) {
            snap.oldPres.setBoundSurfaceState(0, 0L);
            snap.oldPres.dismissSafe();
        }
        WaylandServer.restoreDefaultDisplayInfo();
    }

    void applyDisplayChanged(Context appCtx, Activity controllerAct,
                             ExternalDisplayLogic.DisplaySpec spec, int projectedWinId,
                             ExternalDisplayController.TouchpadHostCallback cb) {
        float hz = spec.refreshHz > 0f ? spec.refreshHz : ViewportLayoutLogic.DEFAULT_REFRESH_HZ;
        if (presentation != null) {
            float presHz = presentation.refreshDisplayRate();
            if (presHz > 0f) hz = presHz;
        }
        int surfW = (presentation != null && presentation.getSurfaceWidth() > 0)
            ? presentation.getSurfaceWidth() : spec.physW;
        int surfH = (presentation != null && presentation.getSurfaceHeight() > 0)
            ? presentation.getSurfaceHeight() : spec.physH;
        String mode = appCtx != null ? PrefsStore.getExtResolution(appCtx) : ExternalDisplayLogic.DEFAULT_MODE;
        ExternalDisplayLogic.ExternalViewport newVp =
            ExternalDisplayLogic.computeExternalViewport(mode, surfW, surfH);

        ExternalDisplayLogic.DisplaySpec oldSpec = activeDisplay;
        ExternalDisplayLogic.ExternalViewport oldVp = activeViewport;
        float oldHz = activeRefreshHz;
        boolean vpChanged = viewportDiffers(oldVp, newVp);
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
                        attachProjectedWindowToSurface(appCtx, controllerAct, projectedWinId, s, surfW, surfH);
                    }
                }
            }
            if (cb != null) cb.onExternalMetricsChanged(spec, newVp, hz);
        }
    }

    void applyDisplaySettingsChanged(Context appCtx, Activity controllerAct,
                                     int projectedWinId, ExternalDisplayController.TouchpadHostCallback cb) {
        if (activeDisplay == null || appCtx == null) return;
        int surfW = (presentation != null && presentation.getSurfaceWidth() > 0)
            ? presentation.getSurfaceWidth() : activeDisplay.physW;
        int surfH = (presentation != null && presentation.getSurfaceHeight() > 0)
            ? presentation.getSurfaceHeight() : activeDisplay.physH;
        String resMode = PrefsStore.getExtResolution(appCtx);
        ExternalDisplayLogic.ExternalViewport newVp =
            ExternalDisplayLogic.computeExternalViewport(resMode, surfW, surfH);
        boolean changed = viewportDiffers(activeViewport, newVp);

        activeViewport = newVp;
        if (presentation != null) {
            presentation.setIdleBadge(formatIdleBadge(activeDisplay, newVp, activeRefreshHz));
        }
        pushExternalDisplayInfo(activeDisplay, newVp, activeRefreshHz);
        if (changed && projectedWinId > 0 && presentation != null) {
            Surface s = presentation.getCurrentSurface();
            if (s != null) {
                attachProjectedWindowToSurface(appCtx, controllerAct, projectedWinId, s, surfW, surfH);
            }
        }
        if (cb != null) cb.onExternalMetricsChanged(activeDisplay, newVp, activeRefreshHz);
    }

    void onPresentationSurfaceChanged(WaylandPresentation pres, Surface surface, int width, int height,
                                      Context appCtx, Activity controllerAct, int projectedWinId,
                                      ExternalDisplayController.TouchpadHostCallback cb) {
        if (pres != presentation || !owner.isProjectionActive()
                || surface == null || !surface.isValid() || width <= 0 || height <= 0) {
            return;
        }
        String mode = appCtx != null ? PrefsStore.getExtResolution(appCtx) : ExternalDisplayLogic.DEFAULT_MODE;
        ExternalDisplayLogic.ExternalViewport vp =
            ExternalDisplayLogic.computeExternalViewport(mode, width, height);
        float hz = pres.getTargetRefreshHz() > 0f ? pres.getTargetRefreshHz() : activeRefreshHz;
        activeViewport = vp;
        activeRefreshHz = hz;
        pres.setIdleBadge(formatIdleBadge(activeDisplay, vp, hz));
        pushExternalDisplayInfo(activeDisplay, vp, hz);
        if (cb != null) cb.onExternalMetricsChanged(activeDisplay, vp, hz);
        if (projectedWinId > 0) {
            attachProjectedWindowToSurface(appCtx, controllerAct, projectedWinId, surface, width, height);
        }
    }

    void onPresentationSurfaceDestroyed(WaylandPresentation pres, int oldWinId, long oldGen,
                                        Surface surface, int projectedWinId) {
        cancelVsync();
        if (oldWinId > 0) {
            WaylandWindowRegistry.detachSurface(oldWinId, owner, oldGen, surface);
            if (pres == presentation && oldWinId == projectedWinId && oldGen == activeSurfaceGen) {
                activeSurfaceGen = 0L;
            }
        }
    }

    void dispatchDockSettingsChanged(Context appCtx, ExternalDisplayController.TouchpadHostCallback cb) {
        String pos = appCtx != null ? PrefsStore.getExtDockPos(appCtx) : ExternalDisplayLogic.DEFAULT_DOCK_POS;
        if (cb != null) cb.onDockPositionChanged(pos);
    }

    static Intent buildControllerIntent(Context appCtx, int displayId, int initialWinId) {
        Intent intent = new Intent();
        intent.setClassName(appCtx.getPackageName(), ExternalDisplayController.TOUCHPAD_ACTIVITY_CLASS);
        intent.putExtra(ExternalDisplayController.EXTRA_DISPLAY_ID, displayId);
        intent.putExtra(ExternalDisplayController.EXTRA_INITIAL_WIN_ID, initialWinId);
        intent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        return intent;
    }

    static boolean launchControllerActivity(Context appCtx, Activity caller, int displayId, int targetWinId) {
        Intent intent = buildControllerIntent(appCtx, displayId, targetWinId);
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
            return true;
        } catch (Throwable t) {
            Log.w(WaylandServer.TAG, "Failed to launch TouchpadControllerActivity: " + t);
            return false;
        }
    }

    void bringControllerToFront(Context appCtx, Activity fg, Activity ctrl, int projectedWinId) {
        if (fg == null || fg.isFinishing() || fg.isDestroyed() || ctrl == fg) return;
        if (ctrl != null && !ctrl.isFinishing() && !ctrl.isDestroyed()) {
            try {
                ActivityManager am = (ActivityManager) fg.getSystemService(Context.ACTIVITY_SERVICE);
                int tid = ctrl.getTaskId();
                if (am != null && tid > 0) {
                    for (ActivityManager.AppTask task : am.getAppTasks()) {
                        ActivityManager.RecentTaskInfo info = task.getTaskInfo();
                        int id = info != null ? info.taskId : -1;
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
        if (appCtx == null) return;
        try {
            Intent intent = buildControllerIntent(appCtx, externalDisplayId, projectedWinId);
            if (fg instanceof WaylandActivity || fg instanceof ShortcutLaunchActivity) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
            WaylandClipboardBridge.syncClipboardFromAndroid(fg);
            fg.startActivity(intent);
        } catch (Throwable t) {
            Log.w(WaylandServer.TAG, "Failed to bring TouchpadControllerActivity to front: " + t);
        }
    }

    private static boolean viewportDiffers(ExternalDisplayLogic.ExternalViewport a,
                                           ExternalDisplayLogic.ExternalViewport b) {
        return a == null || b == null
            || a.viewW != b.viewW || a.viewH != b.viewH
            || a.virtW != b.virtW || a.virtH != b.virtH
            || a.scale120 != b.scale120;
    }
}
