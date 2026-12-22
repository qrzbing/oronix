package today.honkai.oronix;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure-JVM external display resolution policy, display selection, physical metrics
 * sanitization, and window projection routing logic.
 * Zero android.* imports and zero I18n/S dependencies.
 */
final class ExternalDisplayLogic {
    static final String MODE_AUTO      = "auto";
    static final String MODE_NATIVE_1X = "native_1x";
    static final String MODE_NATIVE_2X = "native_2x";
    static final String MODE_1080P_FIT = "1080p_fit";
    static final String MODE_720P_FIT  = "720p_fit";
    static final String DEFAULT_MODE   = MODE_AUTO;

    static final String[] RES_MODES = {
        MODE_AUTO, MODE_NATIVE_1X, MODE_NATIVE_2X, MODE_1080P_FIT, MODE_720P_FIT
    };

    static final String DOCK_POS_BOTTOM  = "bottom";
    static final String DOCK_POS_TOP     = "top";
    static final String DOCK_POS_LEFT    = "left";
    static final String DOCK_POS_RIGHT   = "right";
    static final String DEFAULT_DOCK_POS = DOCK_POS_BOTTOM;
    static final String[] DOCK_POSITIONS = {
        DOCK_POS_BOTTOM, DOCK_POS_TOP, DOCK_POS_LEFT, DOCK_POS_RIGHT
    };

    static final String HW_KBD_DIRECT      = "direct";
    static final String HW_KBD_ANDROID_IME = "android_ime";
    static final String DEFAULT_HW_KBD_MODE = HW_KBD_DIRECT;

    static final String FILE_DIALOG_LINUX_NATIVE = "linux_native";
    static final String FILE_DIALOG_ANDROID_SAF  = "android_saf";
    static final String DEFAULT_FILE_DIALOG_MODE = FILE_DIALOG_LINUX_NATIVE;

    static final int MAX_VIRT_LONG_PX = 4096;
    static final int MIN_USABLE_DISPLAY_PX = 240;
    static final int MIN_PHYSICAL_MM = 100;
    static final int MAX_PHYSICAL_MM = 3000;
    static final float MIN_TRUSTED_DPI = 60f;
    static final float MAX_TRUSTED_DPI = 320f;
    static final float MIN_TRUSTED_DIAG_IN = 5f;
    static final float MAX_TRUSTED_DIAG_IN = 120f;
    static final float FALLBACK_LOGICAL_DPI = 96f;
    static final float DEFAULT_REFRESH_HZ = 60f;
    static final float MIN_DENSITY = 0.5f;
    static final float MAX_DENSITY = 4.0f;

    /* Mirrors WaylandServer.MODAL_* without depending on WaylandServer (pure JVM). */
    static final int MODAL_LEGACY_UNKNOWN = 0;
    static final int MODAL_EXPLICIT_FALSE = 1;
    static final int MODAL_EXPLICIT_TRUE  = 2;

    static final class DisplaySpec {
        final int displayId;
        final String name;
        final int physW;
        final int physH;
        final float refreshHz;
        final float density;
        final float xdpi;
        final float ydpi;
        final boolean presentation;
        final boolean valid;
        final boolean isPrivate;

        DisplaySpec(int displayId, String name, int physW, int physH, float refreshHz,
                    float density, float xdpi, float ydpi,
                    boolean presentation, boolean valid, boolean isPrivate) {
            this.displayId = displayId;
            this.name = name != null ? name : "";
            this.physW = physW;
            this.physH = physH;
            this.refreshHz = refreshHz;
            this.density = density;
            this.xdpi = xdpi;
            this.ydpi = ydpi;
            this.presentation = presentation;
            this.valid = valid;
            this.isPrivate = isPrivate;
        }

        String shortLabel() {
            int hz = Math.round(refreshHz > 0f ? refreshHz : 60f);
            if (!name.isEmpty()) {
                return name + " (" + physW + "×" + physH + " · " + hz + "Hz)";
            }
            return physW + "×" + physH + " · " + hz + "Hz";
        }
    }

    static final class ExternalViewport {
        final int viewW;
        final int viewH;
        final int virtW;
        final int virtH;
        final int scale120;
        final boolean fillParent;

        ExternalViewport(int viewW, int viewH, int virtW, int virtH, int scale120, boolean fillParent) {
            this.viewW = viewW;
            this.viewH = viewH;
            this.virtW = virtW;
            this.virtH = virtH;
            this.scale120 = scale120 > 0 ? scale120 : 120;
            this.fillParent = fillParent;
        }

        int effectivePhysW() { return (virtW > 0 && virtH > 0) ? virtW : viewW; }
        int effectivePhysH() { return (virtW > 0 && virtH > 0) ? virtH : viewH; }

        int logicalW() {
            int pw = effectivePhysW();
            return pw > 0 ? Math.max(1, (int) (((long) pw * 120L + scale120 / 2L) / scale120)) : 0;
        }

        int logicalH() {
            int ph = effectivePhysH();
            return ph > 0 ? Math.max(1, (int) (((long) ph * 120L + scale120 / 2L) / scale120)) : 0;
        }

        float dispPxPerLogicalPx() {
            float scale = Math.max(120, scale120) / 120.0f;
            float stretch = (virtW > 0 && viewW > 0) ? ((float) viewW / (float) virtW) : 1.0f;
            return Math.max(0.5f, scale * stretch);
        }
    }

    static final class WindowNode {
        final int winId;
        final int parentWinId;
        final int modalMode;
        final int clientPid;
        final boolean isX11;
        final long lastActiveSeq;

        WindowNode(int winId, int parentWinId, int modalMode, int clientPid, boolean isX11, long lastActiveSeq) {
            this.winId = winId;
            this.parentWinId = Math.max(0, parentWinId);
            this.modalMode = modalMode;
            this.clientPid = clientPid;
            this.isX11 = isX11;
            this.lastActiveSeq = lastActiveSeq;
        }
    }

    static String normalizeResMode(String raw) {
        if (raw == null) return DEFAULT_MODE;
        String s = raw.trim().toLowerCase(Locale.US);
        switch (s) {
            case MODE_NATIVE_1X: return MODE_NATIVE_1X;
            case MODE_NATIVE_2X: return MODE_NATIVE_2X;
            case MODE_1080P_FIT: return MODE_1080P_FIT;
            case MODE_720P_FIT:  return MODE_720P_FIT;
            case MODE_AUTO:
            default:             return MODE_AUTO;
        }
    }

    static String normalizeDockPos(String raw) {
        if (raw == null) return DEFAULT_DOCK_POS;
        String s = raw.trim().toLowerCase(Locale.US);
        switch (s) {
            case DOCK_POS_TOP:    return DOCK_POS_TOP;
            case DOCK_POS_LEFT:   return DOCK_POS_LEFT;
            case DOCK_POS_RIGHT:  return DOCK_POS_RIGHT;
            case DOCK_POS_BOTTOM:
            default:              return DOCK_POS_BOTTOM;
        }
    }

    static String normalizeHwKbdMode(String raw) {
        if (raw == null) return DEFAULT_HW_KBD_MODE;
        String s = raw.trim().toLowerCase(Locale.US);
        return HW_KBD_ANDROID_IME.equals(s) ? HW_KBD_ANDROID_IME : HW_KBD_DIRECT;
    }

    static String normalizeFileDialogMode(String raw) {
        if (raw == null) return DEFAULT_FILE_DIALOG_MODE;
        String s = raw.trim().toLowerCase(Locale.US);
        return FILE_DIALOG_ANDROID_SAF.equals(s) ? FILE_DIALOG_ANDROID_SAF : FILE_DIALOG_LINUX_NATIVE;
    }

    static boolean shouldHidePortalFileChooser(boolean projecting, String mode) {
        return projecting && FILE_DIALOG_LINUX_NATIVE.equals(normalizeFileDialogMode(mode));
    }

    /**
     * Overflow-safe nearest-even scaling: round_even(numerator / denominator).
     * Assumes numerator > 0 and denominator > 0.
     */
    private static int roundEvenRatio(long numerator, long denominator) {
        if (numerator <= 0L || denominator <= 0L) return 2;
        long den2 = denominator * 2L;
        long halfSteps = (numerator + denominator) / den2;
        long res = halfSteps * 2L;
        if (res < 2L) return 2;
        if (res > Integer.MAX_VALUE) return Integer.MAX_VALUE - 1;
        return (int) res;
    }

    /**
     * Aspect-preserving short-side cap viewport calculation (always fillParent = true, zero black bars).
     */
    private static ExternalViewport computeShortSideCapViewport(int physW, int physH, int capShort) {
        boolean landscape = physW >= physH;
        int shortSide = landscape ? physH : physW;
        int longSide = landscape ? physW : physH;
        if (shortSide <= capShort) {
            return new ExternalViewport(physW, physH, 0, 0, 120, true);
        }
        int virtShort = (capShort / 2) * 2;
        if (virtShort < 2) virtShort = 2;
        int virtLong = roundEvenRatio((long) longSide * (long) virtShort, (long) shortSide);
        if (virtLong > MAX_VIRT_LONG_PX) {
            virtLong = MAX_VIRT_LONG_PX;
            virtShort = roundEvenRatio((long) shortSide * (long) MAX_VIRT_LONG_PX, (long) longSide);
            if (virtShort > capShort) virtShort = (capShort / 2) * 2;
            if (virtShort < 2) virtShort = 2;
        }
        int vw = landscape ? virtLong : virtShort;
        int vh = landscape ? virtShort : virtLong;
        if (vw >= physW && vh >= physH) {
            return new ExternalViewport(physW, physH, 0, 0, 120, true);
        }
        return new ExternalViewport(physW, physH, vw, vh, 120, true);
    }

    static ExternalViewport computeExternalViewport(String mode, int physW, int physH) {
        if (physW <= 0 || physH <= 0) {
            return new ExternalViewport(Math.max(0, physW), Math.max(0, physH), 0, 0, 120, true);
        }
        String norm = normalizeResMode(mode);
        switch (norm) {
            case MODE_NATIVE_1X:
                return new ExternalViewport(physW, physH, 0, 0, 120, true);
            case MODE_NATIVE_2X:
                return new ExternalViewport(physW, physH, 0, 0, 240, true);
            case MODE_1080P_FIT:
                return computeShortSideCapViewport(physW, physH, 1080);
            case MODE_720P_FIT:
                return computeShortSideCapViewport(physW, physH, 720);
            case MODE_AUTO:
            default: {
                int shortSide = Math.min(physW, physH);
                if (shortSide <= 1080) {
                    return new ExternalViewport(physW, physH, 0, 0, 120, true);
                }
                return computeShortSideCapViewport(physW, physH, 1080);
            }
        }
    }

    static boolean isSimulatedOverlayName(String name) {
        if (name == null) return false;
        String s = name.trim().toLowerCase(Locale.US);
        return s.startsWith("overlay #")
            || s.startsWith("overlay#")
            || s.equals("overlay")
            || s.contains("simulated");
    }

    /**
     * Returns true for any valid, non-default, non-private Presentation display with sane dimensions.
     * Simulated secondary overlay displays ("Overlay #1", etc.) are ALWAYS usable.
     */
    static boolean isUsableExternalDisplay(DisplaySpec d) {
        if (d == null) return false;
        if (d.displayId <= 0) return false;
        if (!d.valid || d.isPrivate || !d.presentation) return false;
        return d.physW >= MIN_USABLE_DISPLAY_PX && d.physH >= MIN_USABLE_DISPLAY_PX;
    }

    private static float effectiveRefreshHz(DisplaySpec d) {
        return (d != null && Float.isFinite(d.refreshHz) && d.refreshHz > 0f)
            ? d.refreshHz : DEFAULT_REFRESH_HZ;
    }

    private static boolean isBetterDisplay(DisplaySpec candidate, DisplaySpec current) {
        if (current == null) return true;
        boolean candSim = isSimulatedOverlayName(candidate.name);
        boolean curSim = isSimulatedOverlayName(current.name);
        if (candSim != curSim) return !candSim;

        boolean candLand = candidate.physW >= candidate.physH;
        boolean curLand = current.physW >= current.physH;
        if (candLand != curLand) return candLand;

        float candHz = effectiveRefreshHz(candidate);
        float curHz = effectiveRefreshHz(current);
        if (Math.abs(candHz - curHz) > 0.5f) return candHz > curHz;

        long candArea = (long) candidate.physW * (long) candidate.physH;
        long curArea = (long) current.physW * (long) current.physH;
        if (candArea != curArea) return candArea > curArea;

        return candidate.displayId < current.displayId;
    }

    /**
     * Picks {@code preferredDisplayId} if usable; otherwise selects the best usable display by:
     * hardware > simulated overlay, landscape > portrait, higher Hz, larger area, lower displayId.
     */
    static DisplaySpec selectBestDisplay(List<DisplaySpec> displays, int preferredDisplayId) {
        if (displays == null || displays.isEmpty()) return null;
        if (preferredDisplayId > 0) {
            for (DisplaySpec d : displays) {
                if (d != null && d.displayId == preferredDisplayId && isUsableExternalDisplay(d)) {
                    return d;
                }
            }
        }
        DisplaySpec best = null;
        for (DisplaySpec d : displays) {
            if (!isUsableExternalDisplay(d)) continue;
            if (isBetterDisplay(d, best)) best = d;
        }
        return best;
    }

    static float sanitizeExternalDensity(float density) {
        if (!Float.isFinite(density) || density <= 0f) return 1.0f;
        if (density < MIN_DENSITY) return MIN_DENSITY;
        if (density > MAX_DENSITY) return MAX_DENSITY;
        return density;
    }

    private static int clampMm(long mm) {
        if (mm < MIN_PHYSICAL_MM) return MIN_PHYSICAL_MM;
        if (mm > MAX_PHYSICAL_MM) return MAX_PHYSICAL_MM;
        return (int) mm;
    }

    /**
     * Computes sanitized physical display dimensions [mmW, mmH] clamped to [100, 3000].
     * Uses reported (xdpi, ydpi) against (physW, physH) only when both DPI values fall in
     * [60, 320] and the resulting diagonal falls in [5, 120] inches; otherwise falls back to
     * desktop 96-DPI-per-logical-pixel metrics derived from (effW, effH, scale120).
     */
    static int[] sanitizePhysicalMetrics(int physW, int physH, int effW, int effH,
                                         int scale120, float xdpi, float ydpi) {
        boolean dpiTrusted = physW > 0 && physH > 0
            && Float.isFinite(xdpi) && Float.isFinite(ydpi)
            && xdpi >= MIN_TRUSTED_DPI && xdpi <= MAX_TRUSTED_DPI
            && ydpi >= MIN_TRUSTED_DPI && ydpi <= MAX_TRUSTED_DPI;
        if (dpiTrusted) {
            double inW = (double) physW / (double) xdpi;
            double inH = (double) physH / (double) ydpi;
            double diagIn = Math.hypot(inW, inH);
            if (Double.isFinite(diagIn) && diagIn >= MIN_TRUSTED_DIAG_IN && diagIn <= MAX_TRUSTED_DIAG_IN) {
                return new int[]{
                    clampMm(Math.round(inW * 25.4)),
                    clampMm(Math.round(inH * 25.4))
                };
            }
        }
        int fw = effW > 0 ? effW : (physW > 0 ? physW : 1920);
        int fh = effH > 0 ? effH : (physH > 0 ? physH : 1080);
        double scale = Math.max(120, scale120) / 120.0;
        double effDpi = FALLBACK_LOGICAL_DPI * scale;
        return new int[]{
            clampMm(Math.round(((double) fw / effDpi) * 25.4)),
            clampMm(Math.round(((double) fh / effDpi) * 25.4))
        };
    }

    private static Map<Integer, WindowNode> indexNodes(List<WindowNode> nodes) {
        Map<Integer, WindowNode> map = new HashMap<>();
        if (nodes == null) return map;
        for (WindowNode n : nodes) {
            if (n != null && n.winId > 0) map.put(n.winId, n);
        }
        return map;
    }

    private static boolean isMoreRecent(WindowNode a, WindowNode b) {
        if (b == null) return true;
        if (a.lastActiveSeq != b.lastActiveSeq) return a.lastActiveSeq > b.lastActiveSeq;
        return a.winId > b.winId;
    }

    /**
     * Descends explicit window-modal children (parentWinId == cur && modalMode == MODAL_EXPLICIT_TRUE),
     * returning the deepest topmost modal descendant, or {@code rootId} if none exists.
     */
    private static int descendExplicitModalChain(List<WindowNode> nodes, int rootId) {
        int cur = rootId;
        Set<Integer> visited = new HashSet<>();
        visited.add(rootId);
        int limit = nodes.size();
        for (int depth = 0; depth < limit; depth++) {
            WindowNode bestChild = null;
            for (WindowNode n : nodes) {
                if (n == null || n.winId <= 0 || visited.contains(n.winId)) continue;
                if (n.parentWinId == cur && n.modalMode == MODAL_EXPLICIT_TRUE) {
                    if (isMoreRecent(n, bestChild)) bestChild = n;
                }
            }
            if (bestChild == null) break;
            visited.add(bestChild.winId);
            cur = bestChild.winId;
        }
        return cur;
    }

    /** Returns true if {@code ancWinId} is a strict ancestor of {@code childWinId} in {@code nodes}. */
    static boolean isAncestor(List<WindowNode> nodes, int ancWinId, int childWinId) {
        if (nodes == null || ancWinId <= 0 || childWinId <= 0 || ancWinId == childWinId) return false;
        Map<Integer, WindowNode> map = indexNodes(nodes);
        WindowNode cur = map.get(childWinId);
        Set<Integer> visited = new HashSet<>();
        visited.add(childWinId);
        while (cur != null && cur.parentWinId > 0) {
            int pid = cur.parentWinId;
            if (pid == ancWinId) return true;
            if (!visited.add(pid)) return false;
            cur = map.get(pid);
        }
        return false;
    }

    /**
     * Resolves the effective projection target for {@code requestedWinId}:
     * 1) Descends explicit window-modal children ({@code MODAL_EXPLICIT_TRUE});
     * 2) If none and {@code requested} is non-X11 with {@code clientPid > 0} and not itself
     *    explicitly modal, checks for a same-PID top-level app-modal sibling and descends its chain;
     * 3) Returns 0 when {@code requestedWinId} is not present in {@code nodes}.
     */
    static int resolveProjectionTarget(List<WindowNode> nodes, int requestedWinId) {
        if (nodes == null || nodes.isEmpty() || requestedWinId <= 0) return 0;
        Map<Integer, WindowNode> map = indexNodes(nodes);
        WindowNode req = map.get(requestedWinId);
        if (req == null) return 0;

        int childModal = descendExplicitModalChain(nodes, requestedWinId);
        if (childModal != requestedWinId) return childModal;

        if (!req.isX11 && req.clientPid > 0 && req.modalMode != MODAL_EXPLICIT_TRUE) {
            WindowNode appModal = null;
            for (WindowNode n : nodes) {
                if (n == null || n.winId <= 0 || n.winId == req.winId) continue;
                if (n.isX11 || n.clientPid != req.clientPid) continue;
                if (n.parentWinId != 0 || n.modalMode != MODAL_EXPLICIT_TRUE) continue;
                if (isMoreRecent(n, appModal)) appModal = n;
            }
            if (appModal != null) {
                return descendExplicitModalChain(nodes, appModal.winId);
            }
        }
        return requestedWinId;
    }

    /**
     * Selects the next window to project after the active projected window closes:
     * parent chain priority -> MRU fallback -> 0 (idle).
     */
    static int selectNextProjectedWindow(List<WindowNode> remaining, int closedParentWinId) {
        if (remaining == null || remaining.isEmpty()) return 0;
        Map<Integer, WindowNode> map = indexNodes(remaining);
        if (map.isEmpty()) return 0;

        if (closedParentWinId > 0) {
            int cur = closedParentWinId;
            Set<Integer> visited = new HashSet<>();
            while (cur > 0 && visited.add(cur)) {
                WindowNode p = map.get(cur);
                if (p != null) {
                    int resolved = resolveProjectionTarget(remaining, p.winId);
                    if (resolved > 0) return resolved;
                    cur = p.parentWinId;
                } else {
                    break;
                }
            }
        }

        WindowNode mru = null;
        for (WindowNode n : remaining) {
            if (n == null || n.winId <= 0) continue;
            if (isMoreRecent(n, mru)) mru = n;
        }
        return mru != null ? resolveProjectionTarget(remaining, mru.winId) : 0;
    }

    /**
     * Decides whether a newly opened window should become the active projected window.
     */
    static boolean shouldAutoProjectNewWindow(List<WindowNode> nodes,
                                              int currentProjectedWinId,
                                              WindowNode newNode,
                                              boolean fromPendingLaunch,
                                              boolean hasForegroundOronix) {
        if (newNode == null || newNode.winId <= 0) return false;
        if (currentProjectedWinId <= 0) return true;
        if (newNode.winId == currentProjectedWinId) return true;
        if (fromPendingLaunch) return true;
        if (nodes != null && resolveProjectionTarget(nodes, currentProjectedWinId) == newNode.winId) {
            return true;
        }
        if (newNode.parentWinId > 0) {
            return newNode.parentWinId == currentProjectedWinId
                || (nodes != null && isAncestor(nodes, currentProjectedWinId, newNode.winId));
        }
        return hasForegroundOronix;
    }

    /**
     * Builds the Alt+Tab cycle order sorted by MRU descending, filtering out any window
     * currently blocked by an explicit modal dialog so Alt+Tab / Alt+Shift+Tab cannot loop.
     */
    static List<Integer> buildCycleOrder(List<WindowNode> nodes) {
        if (nodes == null || nodes.isEmpty()) return Collections.emptyList();
        List<WindowNode> sorted = new ArrayList<>(nodes.size());
        Set<Integer> seenIds = new HashSet<>();
        for (WindowNode n : nodes) {
            if (n != null && n.winId > 0 && seenIds.add(n.winId)) {
                sorted.add(n);
            }
        }
        if (sorted.isEmpty()) return Collections.emptyList();
        sorted.sort((a, b) -> {
            int cmp = Long.compare(b.lastActiveSeq, a.lastActiveSeq);
            return cmp != 0 ? cmp : Integer.compare(b.winId, a.winId);
        });
        List<Integer> order = new ArrayList<>(sorted.size());
        for (WindowNode n : sorted) {
            if (resolveProjectionTarget(sorted, n.winId) == n.winId) {
                order.add(n.winId);
            }
        }
        if (order.isEmpty()) {
            order.add(sorted.get(0).winId);
        }
        return order;
    }

    /**
     * Cycles forward or backward through a pre-built (snapshot) cycle order.
     */
    static int cycleProjectedWindow(List<Integer> cycleOrder, int currentWinId, boolean reverse) {
        if (cycleOrder == null || cycleOrder.isEmpty()) return 0;
        int n = cycleOrder.size();
        if (n == 1) return cycleOrder.get(0);
        int idx = -1;
        for (int i = 0; i < n; i++) {
            Integer id = cycleOrder.get(i);
            if (id != null && id == currentWinId) {
                idx = i;
                break;
            }
        }
        if (idx < 0) {
            return reverse ? cycleOrder.get(n - 1) : cycleOrder.get(0);
        }
        int nextIdx = reverse ? (idx - 1 + n) % n : (idx + 1) % n;
        Integer next = cycleOrder.get(nextIdx);
        return next != null ? next : 0;
    }

    private ExternalDisplayLogic() {}
}
