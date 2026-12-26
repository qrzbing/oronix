package today.honkai.oronix.display;

import android.app.Activity;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.util.SparseArray;
import android.view.Display;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.input.ImePolicyLogic;

/**
 * 7-field per-window display override store and unified inheritance resolver.
 *
 * Unifies resolution across window open, parent assignment, appId updates, async PID resolution,
 * and live instance override refreshes with one consistent priority hierarchy for all 7 fields
 * (scale120, appScale120, orientation, imeMode, disableAutoIme, backMode, windowSize):
 *   Tier 0: exact Instance AppOverride lookup when (instanceId, appKey) are known;
 *   Tier 1: nearest non-empty value along the parent/ancestor chain (cycle-guarded);
 *   Tier 2: live sibling with matching appId in the same instance;
 *   Tier 3: fuzzy AppOverride match by appId + instance-level scale120 fallback.
 */
final class WindowDisplayOverrides {
    private static final int MAX_ANCESTOR_HOPS = 8;

    int scale120;           /* 0 = system density */
    int appScale120;        /* explicit per-app scale from AppOverride; 0 = inherited */
    String orientation = ""; /* "" | landscape | portrait */
    String imeMode = "";    /* "" = inherit global | resize | overlay */
    boolean disableAutoIme;
    String imeAutoPopup = ""; /* "" = inherit global | focus | tap | manual */
    String hwKbdMode = "";    /* "" = inherit global/display | android_ime | direct */
    String hwKbdAutoShow = "";   /* "" = inherit global | on | off */
    String floatingBtnMode = ""; /* "" = inherit global | auto | always | never */
    String imeDismissPolicy = "";   /* "" = inherit global | latch | auto_reset */
    String backMode = "";   /* "" = inherit global | esc | nav_back | background | double_close | ignore */
    String windowSize = ""; /* resolved from AppOverride / parent / sibling */
    String liveWindowSize;  /* non-null when overridden live from RunningTasksDialog */

    /** Immutable snapshot of all 7 resolved fields, distinguishing visual/IME changes from backMode-only changes. */
    static final class Snapshot {
        final int scale120;
        final int appScale120;
        final String orientation;
        final String imeMode;
        final boolean disableAutoIme;
        final String imeAutoPopup;
        final String hwKbdMode;
        final String hwKbdAutoShow;
        final String floatingBtnMode;
        final String imeDismissPolicy;
        final String backMode;
        final String windowSize;

        Snapshot(WindowDisplayOverrides d) {
            this.scale120 = d.scale120;
            this.appScale120 = d.appScale120;
            this.orientation = d.orientation;
            this.imeMode = d.imeMode;
            this.disableAutoIme = d.disableAutoIme;
            this.imeAutoPopup = d.imeAutoPopup;
            this.hwKbdMode = d.hwKbdMode;
            this.hwKbdAutoShow = d.hwKbdAutoShow;
            this.floatingBtnMode = d.floatingBtnMode;
            this.imeDismissPolicy = d.imeDismissPolicy;
            this.backMode = d.backMode;
            this.windowSize = d.windowSize;
        }

        boolean displayDiffersFrom(WindowDisplayOverrides d) {
            return d.scale120 != scale120
                || d.appScale120 != appScale120
                || !d.orientation.equals(orientation)
                || !d.imeMode.equals(imeMode)
                || d.disableAutoIme != disableAutoIme
                || !d.imeAutoPopup.equals(imeAutoPopup)
                || !d.hwKbdMode.equals(hwKbdMode)
                || !d.hwKbdAutoShow.equals(hwKbdAutoShow)
                || !d.floatingBtnMode.equals(floatingBtnMode)
                || !d.imeDismissPolicy.equals(imeDismissPolicy)
                || !d.windowSize.equals(windowSize);
        }

        boolean anyDiffersFrom(WindowDisplayOverrides d) {
            return displayDiffersFrom(d) || !d.backMode.equals(backMode);
        }

        boolean windowSizeDiffersFrom(WindowDisplayOverrides d) {
            return !d.windowSize.equals(windowSize);
        }
    }

    void resetResolved() {
        scale120 = 0;
        appScale120 = 0;
        orientation = "";
        imeMode = "";
        disableAutoIme = false;
        imeAutoPopup = "";
        hwKbdMode = "";
        hwKbdAutoShow = "";
        floatingBtnMode = "";
        imeDismissPolicy = "";
        backMode = "";
        windowSize = "";
    }

    boolean allFilled() {
        return scale120 > 0
            && appScale120 > 0
            && !orientation.isEmpty()
            && !imeMode.isEmpty()
            && !imeAutoPopup.isEmpty()
            && !hwKbdMode.isEmpty()
            && !hwKbdAutoShow.isEmpty()
            && !floatingBtnMode.isEmpty()
            && !imeDismissPolicy.isEmpty()
            && !backMode.isEmpty()
            && !windowSize.isEmpty();
    }

    void applyFromInstance(Instance inst, String appKey) {
        scale120 = inst.effectiveAppScale120(appKey);
        appScale120 = inst.explicitAppScale120(appKey);
        orientation = inst.effectiveAppOrientation(appKey);
        imeMode = inst.effectiveAppImeModeOverride(appKey);
        disableAutoIme = inst.isAppAutoImeDisabled(appKey);
        imeAutoPopup = inst.effectiveAppImeAutoPopupOverride(appKey);
        hwKbdMode = inst.effectiveAppHwKbdModeOverride(appKey);
        hwKbdAutoShow = inst.effectiveAppHwKbdAutoShowOverride(appKey);
        floatingBtnMode = inst.effectiveAppFloatingBtnModeOverride(appKey);
        imeDismissPolicy = inst.effectiveAppImeDismissPolicyOverride(appKey);
        backMode = inst.effectiveAppBackModeOverride(appKey);
        windowSize = inst.effectiveAppWindowSize(appKey);
    }

    void fillMissingFrom(WindowDisplayOverrides src) {
        if (src == null) return;
        if (scale120 == 0 && src.scale120 > 0) scale120 = src.scale120;
        if (appScale120 == 0 && src.appScale120 > 0) appScale120 = src.appScale120;
        if (orientation.isEmpty() && !src.orientation.isEmpty()) orientation = src.orientation;
        if (imeMode.isEmpty() && !src.imeMode.isEmpty()) imeMode = src.imeMode;
        if (!disableAutoIme && src.disableAutoIme) disableAutoIme = true;
        if (imeAutoPopup.isEmpty() && !src.imeAutoPopup.isEmpty()) imeAutoPopup = src.imeAutoPopup;
        if (hwKbdMode.isEmpty() && !src.hwKbdMode.isEmpty()) hwKbdMode = src.hwKbdMode;
        if (hwKbdAutoShow.isEmpty() && !src.hwKbdAutoShow.isEmpty()) hwKbdAutoShow = src.hwKbdAutoShow;
        if (floatingBtnMode.isEmpty() && !src.floatingBtnMode.isEmpty()) floatingBtnMode = src.floatingBtnMode;
        if (imeDismissPolicy.isEmpty() && !src.imeDismissPolicy.isEmpty()) imeDismissPolicy = src.imeDismissPolicy;
        if (backMode.isEmpty() && !src.backMode.isEmpty()) backMode = src.backMode;
        if (windowSize.isEmpty() && !src.windowSize.isEmpty()) windowSize = src.windowSize;
    }

    void fillMissingFromAppOverride(Instance.AppOverride ov) {
        if (ov == null) return;
        if (scale120 == 0 && ov.scale120 > 0) scale120 = ov.scale120;
        if (appScale120 == 0 && ov.scale120 > 0) appScale120 = ov.scale120;
        if (orientation.isEmpty() && ov.orientation != null && !ov.orientation.isEmpty()) orientation = ov.orientation;
        if (imeMode.isEmpty() && ov.imeMode != null && !ov.imeMode.isEmpty()) imeMode = ov.imeMode;
        if (!disableAutoIme && ov.disableAutoIme) disableAutoIme = true;
        if (imeAutoPopup.isEmpty()) {
            String ap = ImePolicyLogic.normalizeAutoShowOverride(ov.imeAutoPopup);
            if (!ap.isEmpty()) imeAutoPopup = ap;
            else if (ov.disableAutoIme) imeAutoPopup = ImePolicyLogic.AUTO_SHOW_TAP;
        }
        if (hwKbdMode.isEmpty() && ov.hwKbdMode != null && !ov.hwKbdMode.isEmpty()) {
            hwKbdMode = ImePolicyLogic.normalizeHwKbdModeOverride(ov.hwKbdMode);
        }
        if (hwKbdAutoShow.isEmpty() && ov.hwKbdAutoShow != null && !ov.hwKbdAutoShow.isEmpty()) {
            hwKbdAutoShow = ImePolicyLogic.normalizeAutoPopupOverride(ov.hwKbdAutoShow);
        }
        if (floatingBtnMode.isEmpty() && ov.floatingBtnMode != null && !ov.floatingBtnMode.isEmpty()) {
            floatingBtnMode = ImePolicyLogic.normalizeFloatingBtnModeOverride(ov.floatingBtnMode);
        }
        if (imeDismissPolicy.isEmpty() && ov.imeDismissPolicy != null && !ov.imeDismissPolicy.isEmpty()) {
            imeDismissPolicy = ImePolicyLogic.normalizeDismissPolicyOverride(ov.imeDismissPolicy);
        }
        if (backMode.isEmpty() && ov.backMode != null && !ov.backMode.isEmpty()) backMode = ov.backMode;
        if (windowSize.isEmpty() && ov.windowSize != null && !ov.windowSize.isEmpty()) {
            windowSize = ViewportLayoutLogic.normalizeWindowSize(ov.windowSize);
        }
    }

    String effectiveWindowSize() {
        return liveWindowSize != null ? liveWindowSize : (windowSize != null ? windowSize : "");
    }

    boolean isLiveWindowSize() {
        return liveWindowSize != null;
    }

    void setLiveWindowSize(String spec) {
        liveWindowSize = ViewportLayoutLogic.normalizeWindowSize(spec);
    }

    int effectiveSurfaceScale120(float density) {
        int fallbackS120 = scale120 > 0 ? scale120
            : (density > 0f ? WaylandServer.scale120FromDensity(density) : WaylandServer.dispScale120());
        return ViewportLayoutLogic.effectiveViewportScale120(
            effectiveWindowSize(), appScale120, fallbackS120, isLiveWindowSize());
    }

    static void applyWindowDisplay(WaylandWindowRegistry.WindowEntry e) {
        WaylandActivity act = e != null ? e.activity : null;
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        applyOrientation(act, e.display.orientation, true);
        act.applyDisplaySettings(true);
    }

    static boolean isWindowImeOverlay(Context ctx, WaylandWindowRegistry.WindowEntry e) {
        return ImePolicyLogic.isImeOverlay(resolveWindowImeLayoutMode(ctx, e));
    }

    static String resolveWindowImeLayoutMode(Context ctx, WaylandWindowRegistry.WindowEntry e) {
        return ImePolicyLogic.resolveImeMode(PrefsStore.getImeMode(ctx), e != null ? e.display.imeMode : "");
    }

    static String resolveWindowImeAutoShow(Context ctx, WaylandWindowRegistry.WindowEntry e) {
        return ImePolicyLogic.resolveAutoShow(
            PrefsStore.getImeAutoShow(ctx),
            e != null ? e.display.imeAutoPopup : "",
            e != null && e.display.disableAutoIme);
    }

    static String resolveWindowHwKbdMode(Context ctx, WaylandWindowRegistry.WindowEntry e, String displayOverride) {
        return ImePolicyLogic.resolveHwKbdMode(
            PrefsStore.getLocalHwKbdMode(ctx),
            displayOverride,
            e != null ? e.display.hwKbdMode : "");
    }

    static boolean resolveWindowHwKbdAutoShow(Context ctx, WaylandWindowRegistry.WindowEntry e) {
        return ImePolicyLogic.resolveHwKbdAutoShow(
            PrefsStore.isHwKbdAutoShowImeEnabled(ctx),
            e != null ? e.display.hwKbdAutoShow : "");
    }

    static String resolveWindowFloatingBtnMode(Context ctx, WaylandWindowRegistry.WindowEntry e) {
        return ImePolicyLogic.resolveFloatingBtnMode(
            PrefsStore.getImeFloatingBtnMode(ctx),
            e != null ? e.display.floatingBtnMode : "");
    }

    static String resolveWindowImeDismissPolicy(Context ctx, WaylandWindowRegistry.WindowEntry e) {
        return ImePolicyLogic.resolveDismissPolicy(
            PrefsStore.getImeDismissPolicy(ctx),
            e != null ? e.display.imeDismissPolicy : "");
    }

    static String resolveWindowBackMode(Context ctx, WaylandWindowRegistry.WindowEntry e) {
        return ViewportLayoutLogic.resolveBackMode(
            PrefsStore.getBackMode(ctx), e != null ? e.display.backMode : "");
    }

    static void applyOrientation(Activity act, String orient, boolean allowReset) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        if (act.isInMultiWindowMode()
                || WaylandTaskController.activityDisplayId(act) != Display.DEFAULT_DISPLAY) {
            if (allowReset && act.getRequestedOrientation() != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) {
                act.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
            }
            return;
        }
        int want;
        if (ViewportLayoutLogic.ORIENT_LANDSCAPE.equals(orient)) {
            want = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
        } else if (ViewportLayoutLogic.ORIENT_PORTRAIT.equals(orient)) {
            want = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT;
        } else if (allowReset) {
            want = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
        } else {
            return;
        }
        if (act.getRequestedOrientation() != want) act.setRequestedOrientation(want);
    }

    static boolean resolve(WaylandWindowRegistry.WindowEntry e,
                           SparseArray<WaylandWindowRegistry.WindowEntry> windows) {
        return resolveInternal(e, windows, false);
    }

    static boolean resolveFresh(WaylandWindowRegistry.WindowEntry e,
                                SparseArray<WaylandWindowRegistry.WindowEntry> windows) {
        return resolveInternal(e, windows, true);
    }

    /**
     * Re-resolves a window (and any appKey-less descendants) after its parent changes,
     * applying the unified precedence hierarchy uniformly to all 7 fields including backMode.
     */
    static void resolveOnParentAssigned(WaylandWindowRegistry.WindowEntry e,
                                        SparseArray<WaylandWindowRegistry.WindowEntry> windows,
                                        Consumer<WaylandWindowRegistry.WindowEntry> onDisplayChanged) {
        if (e == null || !e.appKey.isEmpty() || e.parentWinId <= 0) return;
        Snapshot before = new Snapshot(e.display);
        boolean displayChanged = resolveFresh(e, windows);
        if (displayChanged) onDisplayChanged.accept(e);
        if (before.anyDiffersFrom(e.display)) propagateToDescendants(e, windows, onDisplayChanged);
    }

    /** Re-resolves a window after appId arrives, preserving parent precedence over sibling/appId fallbacks. */
    static void resolveOnAppIdChanged(WaylandWindowRegistry.WindowEntry e,
                                      SparseArray<WaylandWindowRegistry.WindowEntry> windows,
                                      Consumer<WaylandWindowRegistry.WindowEntry> onDisplayChanged) {
        if (e == null || !e.appKey.isEmpty()) return;
        Snapshot before = new Snapshot(e.display);
        boolean displayChanged = resolveFresh(e, windows);
        if (displayChanged) onDisplayChanged.accept(e);
        if (before.anyDiffersFrom(e.display)) propagateToDescendants(e, windows, onDisplayChanged);
    }

    static void refreshInstanceOverrides(Instance inst,
                                         SparseArray<WaylandWindowRegistry.WindowEntry> windows,
                                         Consumer<WaylandWindowRegistry.WindowEntry> onDisplayChanged,
                                         IntConsumer onWindowSizeChanged) {
        if (inst == null) return;
        String sole = LinuxService.soleRunningInstanceId();
        int n = windows.size();
        List<WaylandWindowRegistry.WindowEntry> targets = new ArrayList<>(n);
        List<Snapshot> prevSnapshots = new ArrayList<>(n);

        for (int i = 0; i < n; i++) {
            WaylandWindowRegistry.WindowEntry e = windows.valueAt(i);
            if (e == null) continue;
            WaylandWindowRegistry.WindowEntry root =
                (e.appKey.isEmpty() && e.parentWinId > 0) ? findRootParent(e, windows) : null;
            String ownerInst = !e.instanceId.isEmpty() ? e.instanceId : (root != null ? root.instanceId : "");
            if (!inst.id.equals(ownerInst) && !(ownerInst.isEmpty() && inst.id.equals(sole))) continue;
            targets.add(e);
            prevSnapshots.add(new Snapshot(e.display));
            e.display.resetResolved();
        }

        List<WaylandWindowRegistry.WindowEntry> children = new ArrayList<>();
        for (int pass = 0; pass < 2; pass++) {
            for (WaylandWindowRegistry.WindowEntry e : targets) {
                boolean isChild = e.appKey.isEmpty() && e.parentWinId > 0;
                if (pass == 0) {
                    if (!e.appKey.isEmpty()) resolve(e, windows);
                } else {
                    if (e.appKey.isEmpty() && !isChild) resolve(e, windows);
                    else if (isChild) children.add(e);
                }
            }
        }
        /* Resolve children in ascending ancestor-depth order so root -> child -> grandchild is deterministic. */
        children.sort(Comparator.comparingInt(c -> ancestorDepth(c, windows)));
        for (WaylandWindowRegistry.WindowEntry child : children) {
            resolve(child, windows);
        }

        for (int i = 0; i < targets.size(); i++) {
            WaylandWindowRegistry.WindowEntry e = targets.get(i);
            Snapshot prev = prevSnapshots.get(i);
            boolean wsChanged = prev.windowSizeDiffersFrom(e.display);
            if (prev.displayDiffersFrom(e.display)) {
                onDisplayChanged.accept(e);
                if (wsChanged) onWindowSizeChanged.accept(e.winId);
            }
        }
    }

    private static boolean resolveInternal(WaylandWindowRegistry.WindowEntry e,
                                           SparseArray<WaylandWindowRegistry.WindowEntry> windows,
                                           boolean resetFirst) {
        if (e == null) return false;
        WindowDisplayOverrides d = e.display;
        Snapshot before = new Snapshot(d);
        if (resetFirst) d.resetResolved();

        Context ctx = WaylandServer.appContext();
        /* Tier 0: authoritative Instance lookup when (instanceId, appKey) are known. */
        if (ctx != null && !e.instanceId.isEmpty() && !e.appKey.isEmpty()) {
            Instance inst = InstanceStore.find(ctx, e.instanceId);
            if (inst != null) {
                d.applyFromInstance(inst, e.appKey);
                return before.displayDiffersFrom(d);
            }
        }

        /* Tier 1: walk parent/ancestor chain (cycle-guarded) for all 7 fields uniformly. */
        if (e.parentWinId > 0 && !d.allFilled()) {
            int cur = e.parentWinId;
            int[] visited = new int[MAX_ANCESTOR_HOPS];
            int visCount = 0;
            for (int hop = 0; hop < MAX_ANCESTOR_HOPS && cur > 0 && !d.allFilled(); hop++) {
                if (cur == e.winId) break;
                boolean seen = false;
                for (int v = 0; v < visCount; v++) {
                    if (visited[v] == cur) { seen = true; break; }
                }
                if (seen) break;
                visited[visCount++] = cur;
                WaylandWindowRegistry.WindowEntry p = windows.get(cur);
                if (p == null || p == e) break;
                d.fillMissingFrom(p.display);
                cur = p.parentWinId;
            }
        }

        /* Tier 2: live sibling with matching appId in the same instance. */
        if (!e.appId.isEmpty() && !d.allFilled()) {
            for (int i = 0; i < windows.size() && !d.allFilled(); i++) {
                WaylandWindowRegistry.WindowEntry other = windows.valueAt(i);
                if (other == null || other == e || other.appId.isEmpty()
                        || !other.appId.equalsIgnoreCase(e.appId)) {
                    continue;
                }
                if (!e.instanceId.isEmpty() && !other.instanceId.isEmpty()
                        && !e.instanceId.equals(other.instanceId)) {
                    continue;
                }
                d.fillMissingFrom(other.display);
            }
        }

        /* Tier 3: fuzzy AppOverride match by appId + instance-level scale120 fallback. */
        if (ctx != null && !d.allFilled()) {
            String effInst = WaylandWindowRegistry.effectiveInstanceId(e);
            String targetInst = !effInst.isEmpty() ? effInst : LinuxService.soleRunningInstanceId();
            Instance inst = !targetInst.isEmpty() ? InstanceStore.find(ctx, targetInst) : null;
            if (inst != null) {
                if (!e.appId.isEmpty()) {
                    String bestKey = null;
                    int bestScore = 0;
                    for (Map.Entry<String, Instance.AppOverride> ov : inst.appOverrides.entrySet()) {
                        int sc = WindowTaskMatcher.matchWindowScore(
                            effInst, "", e.appId, inst.id, ov.getKey(), "", "");
                        if (sc > bestScore) {
                            bestScore = sc;
                            bestKey = ov.getKey();
                        }
                    }
                    if (bestKey != null) {
                        d.fillMissingFromAppOverride(inst.appOverrides.get(bestKey));
                    }
                }
                if (d.scale120 == 0 && inst.scale120 > 0) d.scale120 = inst.scale120;
            }
        }

        return before.displayDiffersFrom(d);
    }

    private static void propagateToDescendants(WaylandWindowRegistry.WindowEntry root,
                                               SparseArray<WaylandWindowRegistry.WindowEntry> windows,
                                               Consumer<WaylandWindowRegistry.WindowEntry> onDisplayChanged) {
        List<WaylandWindowRegistry.WindowEntry> descendants = new ArrayList<>();
        for (int i = 0; i < windows.size(); i++) {
            WaylandWindowRegistry.WindowEntry c = windows.valueAt(i);
            if (c != null && c != root && c.appKey.isEmpty() && isDescendantOf(c, root.winId, windows)) {
                descendants.add(c);
            }
        }
        if (descendants.isEmpty()) return;
        descendants.sort(Comparator.comparingInt(c -> ancestorDepth(c, windows)));
        for (WaylandWindowRegistry.WindowEntry c : descendants) {
            if (resolveFresh(c, windows)) {
                onDisplayChanged.accept(c);
            }
        }
    }

    private static boolean isDescendantOf(WaylandWindowRegistry.WindowEntry node, int ancWinId,
                                          SparseArray<WaylandWindowRegistry.WindowEntry> windows) {
        int cur = node.parentWinId;
        int[] visited = new int[MAX_ANCESTOR_HOPS];
        int visCount = 0;
        for (int hop = 0; hop < MAX_ANCESTOR_HOPS && cur > 0; hop++) {
            if (cur == ancWinId) return true;
            if (cur == node.winId) return false;
            for (int v = 0; v < visCount; v++) {
                if (visited[v] == cur) return false;
            }
            visited[visCount++] = cur;
            WaylandWindowRegistry.WindowEntry p = windows.get(cur);
            if (p == null) return false;
            cur = p.parentWinId;
        }
        return false;
    }

    private static int ancestorDepth(WaylandWindowRegistry.WindowEntry node,
                                     SparseArray<WaylandWindowRegistry.WindowEntry> windows) {
        int depth = 0;
        int cur = node != null ? node.parentWinId : 0;
        int[] visited = new int[MAX_ANCESTOR_HOPS];
        int visCount = 0;
        while (depth < MAX_ANCESTOR_HOPS && cur > 0) {
            if (cur == node.winId) break;
            boolean seen = false;
            for (int v = 0; v < visCount; v++) {
                if (visited[v] == cur) { seen = true; break; }
            }
            if (seen) break;
            visited[visCount++] = cur;
            WaylandWindowRegistry.WindowEntry p = windows.get(cur);
            if (p == null) break;
            depth++;
            cur = p.parentWinId;
        }
        return depth;
    }

    private static WaylandWindowRegistry.WindowEntry findRootParent(
            WaylandWindowRegistry.WindowEntry e,
            SparseArray<WaylandWindowRegistry.WindowEntry> windows) {
        WaylandWindowRegistry.WindowEntry cur = e;
        for (int i = 0; i < windows.size() && cur != null && cur.parentWinId > 0; i++) {
            WaylandWindowRegistry.WindowEntry p = windows.get(cur.parentWinId);
            if (p == null || p == e) break;
            cur = p;
        }
        return cur != e ? cur : null;
    }
}
