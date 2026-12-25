package today.honkai.oronix.display;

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
public final class ExternalDisplayLogic {
    public static final String MODE_AUTO      = "auto";
    public static final String MODE_NATIVE_1X = "native_1x";
    public static final String MODE_NATIVE_2X = "native_2x";
    public static final String MODE_1080P_FIT = "1080p_fit";
    public static final String MODE_720P_FIT  = "720p_fit";
    static final String DEFAULT_MODE   = MODE_AUTO;

    public static final String EXT_MODE_AUTO           = "auto";
    public static final String EXT_MODE_PRESENTATION   = "presentation";
    public static final String EXT_MODE_NATIVE_DESKTOP = "native_desktop";
    public static final String DEFAULT_EXT_MODE        = EXT_MODE_AUTO;

    public static final int WIDE_LANDSCAPE_MIN_WIDTH_DP = 640;

    public static final String DOCK_POS_BOTTOM  = "bottom";
    public static final String DOCK_POS_TOP     = "top";
    public static final String DOCK_POS_LEFT    = "left";
    public static final String DOCK_POS_RIGHT   = "right";
    static final String DEFAULT_DOCK_POS = DOCK_POS_BOTTOM;
    public static final String[] DOCK_POSITIONS = {
        DOCK_POS_BOTTOM, DOCK_POS_TOP, DOCK_POS_LEFT, DOCK_POS_RIGHT
    };

    public static final String HW_KBD_DIRECT      = "direct";
    public static final String HW_KBD_ANDROID_IME = "android_ime";
    public static final String DEFAULT_HW_KBD_MODE = HW_KBD_DIRECT;

    public static final String FILE_DIALOG_LINUX_NATIVE = "linux_native";
    public static final String FILE_DIALOG_ANDROID_SAF  = "android_saf";
    public static final String DEFAULT_FILE_DIALOG_MODE = FILE_DIALOG_LINUX_NATIVE;

    static final int DOCK_ACT_SWITCH      = 1;
    static final int DOCK_ACT_CLOSE       = 2;

    static final int DOCK_GROUP_WINDOW   = 0;
    static final int DOCK_GROUP_DANGER   = 1;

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

    public static final int RECOVERY_NONE     = 0;
    public static final int RECOVERY_EXTERNAL = 1;
    public static final int RECOVERY_LOCAL    = 2;
    public static final int RECOVERY_DESKTOP  = 3;

    public static final class DisplaySpec {
        final int displayId;
        final String name;
        public final int physW;
        final int physH;
        final float refreshHz;
        final float density;
        final float xdpi;
        final float ydpi;
        final boolean presentation;
        final boolean valid;
        final boolean isPrivate;

        public DisplaySpec(int displayId, String name, int physW, int physH, float refreshHz,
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

        public String shortLabel() {
            int hz = Math.round(refreshHz > 0f ? refreshHz : 60f);
            if (!name.isEmpty()) {
                return name + " (" + physW + "×" + physH + " · " + hz + "Hz)";
            }
            return physW + "×" + physH + " · " + hz + "Hz";
        }
    }

    public static final class ExternalViewport {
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

        public int effectivePhysW() { return (virtW > 0 && virtH > 0) ? virtW : viewW; }
        public int effectivePhysH() { return (virtW > 0 && virtH > 0) ? virtH : viewH; }

        public int logicalW() {
            int pw = effectivePhysW();
            return pw > 0 ? Math.max(1, (int) (((long) pw * 120L + scale120 / 2L) / scale120)) : 0;
        }

        public int logicalH() {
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

    static final class DockWindowInfo {
        final int winId;
        final String title;
        final String appId;
        final String appKey;
        final int parentWinId;
        final boolean isModal;
        final boolean isActive;

        DockWindowInfo(int winId, String title, String appId, String appKey,
                       int parentWinId, boolean isModal, boolean isActive) {
            this.winId = winId;
            this.title = title != null ? title : "";
            this.appId = appId != null ? appId : "";
            this.appKey = appKey != null ? appKey : "";
            this.parentWinId = Math.max(0, parentWinId);
            this.isModal = isModal;
            this.isActive = isActive;
        }
    }

    static final class DockMenuAction {
        final int id;
        final int group;
        final boolean checked;
        final boolean enabled;
        final boolean destructive;
        final String payload;

        DockMenuAction(int id, int group, boolean checked, boolean enabled,
                       boolean destructive, String payload) {
            this.id = id;
            this.group = group;
            this.checked = checked;
            this.enabled = enabled;
            this.destructive = destructive;
            this.payload = payload != null ? payload : "";
        }
    }

    static final class LauncherInstanceInfo {
        final String id;
        final String name;
        final boolean running;

        LauncherInstanceInfo(String id, String name, boolean running) {
            this.id = id != null ? id : "";
            this.name = name != null ? name : "";
            this.running = running;
        }
    }

    public static String normalizeResMode(String raw) {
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

    public static String normalizeDockPos(String raw) {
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

    public static String normalizeExtDisplayMode(String raw) {
        if (raw == null) return DEFAULT_EXT_MODE;
        String s = raw.trim().toLowerCase(Locale.US);
        switch (s) {
            case EXT_MODE_PRESENTATION:   return EXT_MODE_PRESENTATION;
            case EXT_MODE_NATIVE_DESKTOP: return EXT_MODE_NATIVE_DESKTOP;
            case EXT_MODE_AUTO:
            default:                      return EXT_MODE_AUTO;
        }
    }

    /**
     * Decides whether auto-projection should yield to the system's native multi-window desktop
     * (e.g. Samsung DeX, Android 15-16 Desktop Windowing, ChromeOS) using zero-reflection signals.
     */
    public static boolean shouldAutoYieldToNativeDesktop(String mode,
                                                         boolean uiModeDesk,
                                                         boolean hasPcFeature,
                                                         boolean fgOnExternalDisplay,
                                                         boolean fgInFreeformOrMultiWindow) {
        String norm = normalizeExtDisplayMode(mode);
        if (EXT_MODE_PRESENTATION.equals(norm)) return false;
        if (EXT_MODE_NATIVE_DESKTOP.equals(norm)) return true;
        return uiModeDesk || hasPcFeature || fgOnExternalDisplay || fgInFreeformOrMultiWindow;
    }

    public static boolean isWideLandscapeLayout(int screenWidthDp, boolean isLandscape) {
        return isLandscape && screenWidthDp >= WIDE_LANDSCAPE_MIN_WIDTH_DP;
    }

    public static String normalizeHwKbdMode(String raw) {
        if (raw == null) return DEFAULT_HW_KBD_MODE;
        String s = raw.trim().toLowerCase(Locale.US);
        return HW_KBD_ANDROID_IME.equals(s) ? HW_KBD_ANDROID_IME : HW_KBD_DIRECT;
    }

    public static String normalizeFileDialogMode(String raw) {
        if (raw == null) return DEFAULT_FILE_DIALOG_MODE;
        String s = raw.trim().toLowerCase(Locale.US);
        return FILE_DIALOG_ANDROID_SAF.equals(s) ? FILE_DIALOG_ANDROID_SAF : FILE_DIALOG_LINUX_NATIVE;
    }

    /** Migrates legacy per-projection file dialog pref into the global mode (defaulting to Linux native). */
    public static String migrateFileDialogMode(boolean hasGlobalKey, String globalVal,
                                               boolean hasLegacyExtKey, String legacyExtVal) {
        if (hasGlobalKey) return normalizeFileDialogMode(globalVal);
        if (hasLegacyExtKey) return normalizeFileDialogMode(legacyExtVal);
        return DEFAULT_FILE_DIALOG_MODE;
    }

    /**
     * External Presentation projection owns its bound window exclusively; Aquicast must not
     * steal an externally hosted window's ANativeWindow surface.
     */
    public static boolean shouldExcludeWindowFromCast(boolean externallyHosted) {
        return shouldExcludeWindowFromCast(externallyHosted, false);
    }

    /**
     * Excludes windows currently owned by single-window external Presentation projection or
     * by an active local Desktop plugin session from Aquicast atlas adoption.
     */
    public static boolean shouldExcludeWindowFromCast(boolean externallyHosted, boolean desktopHosted) {
        return externallyHosted || desktopHosted;
    }

    /**
     * When external projection stops, avoid spawning a local Display-0 WaylandActivity if an
     * Aquicast client is connected and has atlas capacity to absorb the unprojected window(s).
     */
    public static boolean shouldHandbackToLocalPhone(boolean castConnected, boolean castCanAccept) {
        return !(castConnected && castCanAccept);
    }

    /**
     * Decides whether a newly opened Wayland window should route to the local Desktop plugin host
     * instead of spawning a standalone Rootless {@code WaylandActivity}:
     * <ul>
     *   <li>Single-window External Display projection keeps {@code OWNER_NONE} priority and coexists with Aquicast.</li>
     *   <li>An already-active local Desktop host always absorbs new non-external windows.</li>
     *   <li>Cold-starting local Desktop requires desktop mode enabled, plugin verified/not tripped,
     *       and no Aquicast client actively accepting windows.</li>
     * </ul>
     */
    public static boolean shouldRouteWindowToLocalDesktop(boolean desktopModeEnabled,
                                                          boolean desktopHostActive,
                                                          boolean desktopPluginReady,
                                                          boolean externalProjecting,
                                                          boolean castConnected,
                                                          boolean castCanAccept) {
        if (externalProjecting) return false;
        if (desktopHostActive) return true;
        if (!desktopModeEnabled || !desktopPluginReady) return false;
        return !(castConnected && castCanAccept);
    }

    /**
     * Returns true when a newly opened (or pending-BAL) window should cold-launch
     * {@code DesktopHostActivity} rather than routing into an already-active desktop host.
     */
    public static boolean shouldColdLaunchDesktopActivity(boolean desktopModeEnabled,
                                                          boolean desktopHostActive,
                                                          boolean desktopPluginReady,
                                                          boolean externalProjecting,
                                                          boolean castConnected,
                                                          boolean castCanAccept) {
        return !desktopHostActive
            && shouldRouteWindowToLocalDesktop(
                desktopModeEnabled, false, desktopPluginReady,
                externalProjecting, castConnected, castCanAccept);
    }

    /**
     * Chooses which host should reattach a window's surface after Aquicast releases it:
     * still streaming -> none; alive external host -> external; else alive local activity -> local.
     */
    public static int postStreamRecoveryTarget(boolean streaming,
                                               boolean externalHostAlive,
                                               boolean localActivityAlive) {
        return postStreamRecoveryTarget(streaming, externalHostAlive, false, localActivityAlive);
    }

    /**
     * Chooses which host should reattach a window's surface after Aquicast releases it:
     * still streaming -> none; alive external host -> external; alive local desktop -> desktop;
     * else alive local Rootless activity -> local.
     */
    public static int postStreamRecoveryTarget(boolean streaming,
                                               boolean externalHostAlive,
                                               boolean desktopHostAlive,
                                               boolean localActivityAlive) {
        if (streaming) return RECOVERY_NONE;
        if (externalHostAlive) return RECOVERY_EXTERNAL;
        if (desktopHostAlive) return RECOVERY_DESKTOP;
        if (localActivityAlive) return RECOVERY_LOCAL;
        return RECOVERY_NONE;
    }

    static boolean isVerticalDock(String pos) {
        String norm = normalizeDockPos(pos);
        return DOCK_POS_LEFT.equals(norm) || DOCK_POS_RIGHT.equals(norm);
    }

    static boolean shouldShowDock(int windowCount, String dockPos, boolean isLandscape, boolean imeVisible) {
        return shouldShowDock(windowCount, dockPos, isLandscape, false, imeVisible);
    }

    static boolean shouldShowDock(int windowCount, String dockPos, boolean isLandscape,
                                  boolean wideLandscape, boolean imeVisible) {
        if (windowCount <= 0) return false;
        if (!imeVisible) return true;
        if (isLandscape) return wideLandscape && isVerticalDock(dockPos);
        return !DOCK_POS_BOTTOM.equals(normalizeDockPos(dockPos));
    }

    private static final String SEP_EM_DASH = " \u2014 ";
    private static final String SEP_EN_DASH = " \u2013 ";
    private static final String SEP_HYPHEN  = " - ";
    private static final String SEP_COLON   = ": ";

    private static final class TitleSplit {
        final String left;
        final String right;
        final boolean colon;

        TitleSplit(String left, String right, boolean colon) {
            this.left = left;
            this.right = right;
            this.colon = colon;
        }
    }

    private static TitleSplit splitLastSep(String s, String sep) {
        int from = s.length();
        while (from > 0) {
            int idx = s.lastIndexOf(sep, from - 1);
            if (idx < 0) return null;
            String left = s.substring(0, idx).trim();
            String right = s.substring(idx + sep.length()).trim();
            if (!left.isEmpty() && !right.isEmpty()) {
                return new TitleSplit(left, right, false);
            }
            from = idx;
        }
        return null;
    }

    private static TitleSplit splitFirstColon(String s) {
        int from = 0;
        while (from < s.length()) {
            int idx = s.indexOf(SEP_COLON, from);
            if (idx < 0) return null;
            String left = s.substring(0, idx).trim();
            String right = s.substring(idx + SEP_COLON.length()).trim();
            if (!left.isEmpty() && !right.isEmpty()) {
                return new TitleSplit(left, right, true);
            }
            from = idx + SEP_COLON.length();
        }
        return null;
    }

    private static TitleSplit splitDashOnly(String s) {
        if (s == null || s.isEmpty()) return null;
        TitleSplit sp = splitLastSep(s, SEP_EM_DASH);
        if (sp != null) return sp;
        sp = splitLastSep(s, SEP_EN_DASH);
        if (sp != null) return sp;
        return splitLastSep(s, SEP_HYPHEN);
    }

    private static TitleSplit splitTitle(String title) {
        if (title == null) return null;
        String s = title.trim();
        if (s.isEmpty()) return null;
        TitleSplit dash = splitDashOnly(s);
        if (dash != null) return dash;
        return splitFirstColon(s);
    }

    private static String normalizeAppToken(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.US);
        if (s.length() > 8 && s.endsWith(".desktop")) {
            s = s.substring(0, s.length() - 8).trim();
        }
        return s;
    }

    private static String prettifyAppId(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        if (s.length() > 8 && s.regionMatches(true, s.length() - 8, ".desktop", 0, 8)) {
            s = s.substring(0, s.length() - 8).trim();
        }
        if (s.isEmpty()) return "";
        String[] parts = s.split("\\.");
        String seg = "";
        for (int i = parts.length - 1; i >= 0; i--) {
            String p = parts[i].trim();
            if (!p.isEmpty()) {
                seg = p;
                break;
            }
        }
        if (seg.isEmpty()) return "";
        int cp = seg.codePointAt(0);
        int upper = Character.toUpperCase(cp);
        if (upper != cp) {
            return new String(Character.toChars(upper)) + seg.substring(Character.charCount(cp));
        }
        return seg;
    }

    private static boolean hasAlphaNum(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            if (Character.isLetterOrDigit(cp)) return true;
            i += Character.charCount(cp);
        }
        return false;
    }

    private static String fallbackAppLabel(DockWindowInfo win) {
        String pretty = prettifyAppId(win.appId);
        if (!pretty.isEmpty()) return pretty;
        pretty = prettifyAppId(win.appKey);
        if (!pretty.isEmpty()) return pretty;
        return "#" + win.winId;
    }

    private static String singleWindowLabel(DockWindowInfo win) {
        if (win == null) return "";
        String t = win.title.trim();
        if (!t.isEmpty()) {
            TitleSplit sp = splitTitle(t);
            if (sp != null) {
                return sp.colon ? sp.left : sp.right;
            }
            if ((t.equalsIgnoreCase(win.appId) || t.equalsIgnoreCase(win.appKey)) && t.indexOf('.') >= 0) {
                String pretty = prettifyAppId(t);
                if (!pretty.isEmpty()) return pretty;
            }
            return t;
        }
        return fallbackAppLabel(win);
    }

    static String dockMonogramSeed(DockWindowInfo win) {
        if (win == null) return "L";
        String t = win.title.trim();
        if (!t.isEmpty()) {
            TitleSplit sp = splitTitle(t);
            if (sp != null) {
                String appSide = sp.colon ? sp.left : sp.right;
                if (hasAlphaNum(appSide)) return appSide;
            }
        }
        String fromId = prettifyAppId(win.appId);
        if (!fromId.isEmpty() && hasAlphaNum(fromId)) return fromId;
        String fromKey = prettifyAppId(win.appKey);
        if (!fromKey.isEmpty() && hasAlphaNum(fromKey)) return fromKey;
        if (!t.isEmpty() && !t.startsWith("/") && !t.startsWith("~") && hasAlphaNum(t)) {
            return t;
        }
        return win.winId > 0 ? ("#" + win.winId) : "L";
    }

    private static String resolveGroupKey(int idx, List<DockWindowInfo> windows,
                                          Map<Integer, Integer> idToIndex,
                                          String[] memo, Set<Integer> visiting) {
        if (memo[idx] != null) return memo[idx];
        DockWindowInfo w = windows.get(idx);
        if (w == null) {
            memo[idx] = "#null:" + idx;
            return memo[idx];
        }
        String aid = normalizeAppToken(w.appId);
        if (!aid.isEmpty()) {
            memo[idx] = "a:" + aid;
            return memo[idx];
        }
        String ak = normalizeAppToken(w.appKey);
        if (!ak.isEmpty()) {
            memo[idx] = "a:" + ak;
            return memo[idx];
        }
        if (w.parentWinId > 0) {
            Integer pIdx = idToIndex.get(w.parentWinId);
            if (pIdx != null && pIdx != idx && visiting.add(idx)) {
                try {
                    String pk = resolveGroupKey(pIdx, windows, idToIndex, memo, visiting);
                    if (pk != null && !pk.isEmpty()) {
                        memo[idx] = pk;
                        return pk;
                    }
                } finally {
                    visiting.remove(idx);
                }
            }
        }
        TitleSplit sp = splitTitle(w.title);
        if (sp != null) {
            String token = (sp.colon ? sp.left : sp.right).toLowerCase(Locale.US);
            memo[idx] = (sp.colon ? "c:" : "t:") + token;
            return memo[idx];
        }
        memo[idx] = "#w:" + w.winId;
        return memo[idx];
    }

    private static void stripSharedTrailingDashSuffix(List<Integer> subsetIndices, String[] labels) {
        if (subsetIndices.size() < 2) return;
        for (int iter = 0; iter < 4; iter++) {
            String sharedRight = null;
            String[] nextLefts = new String[subsetIndices.size()];
            boolean allMatch = true;
            for (int j = 0; j < subsetIndices.size(); j++) {
                String cur = labels[subsetIndices.get(j)];
                TitleSplit sp = splitDashOnly(cur);
                if (sp == null) {
                    allMatch = false;
                    break;
                }
                if (sharedRight == null) {
                    sharedRight = sp.right;
                } else if (!sharedRight.equalsIgnoreCase(sp.right)) {
                    allMatch = false;
                    break;
                }
                nextLefts[j] = sp.left;
            }
            if (!allMatch || sharedRight == null) break;
            for (int j = 0; j < subsetIndices.size(); j++) {
                labels[subsetIndices.get(j)] = nextLefts[j];
            }
        }
    }

    static List<String> computeDockLabels(List<DockWindowInfo> windows) {
        if (windows == null || windows.isEmpty()) return Collections.emptyList();
        int n = windows.size();
        Map<Integer, Integer> idToIndex = new HashMap<>(n * 2);
        for (int i = 0; i < n; i++) {
            DockWindowInfo w = windows.get(i);
            if (w != null && w.winId > 0 && !idToIndex.containsKey(w.winId)) {
                idToIndex.put(w.winId, i);
            }
        }

        String[] groupKeys = new String[n];
        Set<Integer> visiting = new HashSet<>();
        Map<String, List<Integer>> groups = new HashMap<>();
        for (int i = 0; i < n; i++) {
            String gk = resolveGroupKey(i, windows, idToIndex, groupKeys, visiting);
            groups.computeIfAbsent(gk, k -> new ArrayList<>()).add(i);
        }

        String[] out = new String[n];
        for (List<Integer> grp : groups.values()) {
            if (grp.size() == 1) {
                int idx = grp.get(0);
                out[idx] = singleWindowLabel(windows.get(idx));
                continue;
            }
            List<Integer> nonModal = new ArrayList<>(grp.size());
            for (int idx : grp) {
                DockWindowInfo w = windows.get(idx);
                if (w == null) {
                    out[idx] = "";
                    continue;
                }
                String t = w.title.trim();
                if (t.isEmpty()) {
                    out[idx] = fallbackAppLabel(w);
                } else {
                    TitleSplit sp = splitTitle(t);
                    out[idx] = sp != null ? (sp.colon ? sp.right : sp.left) : t;
                }
                if (!w.isModal) nonModal.add(idx);
            }
            if (nonModal.size() >= 2) {
                stripSharedTrailingDashSuffix(nonModal, out);
            } else {
                stripSharedTrailingDashSuffix(grp, out);
            }

            Map<String, Integer> seenCount = new HashMap<>();
            Set<String> usedLabels = new HashSet<>();
            for (int idx : grp) {
                String base = out[idx] != null ? out[idx] : "";
                int count = seenCount.getOrDefault(base, 0) + 1;
                seenCount.put(base, count);
                if (count == 1 && !usedLabels.contains(base)) {
                    usedLabels.add(base);
                    out[idx] = base;
                } else {
                    int suffix = Math.max(2, count);
                    String cand = base + " #" + suffix;
                    while (usedLabels.contains(cand)) {
                        suffix++;
                        cand = base + " #" + suffix;
                    }
                    usedLabels.add(cand);
                    out[idx] = cand;
                }
            }
        }

        List<String> res = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            res.add(out[i] != null ? out[i] : "");
        }
        return res;
    }

    static List<DockMenuAction> buildDockWindowActions(DockWindowInfo win) {
        boolean validWin = win != null && win.winId > 0;
        boolean active = validWin && win.isActive;
        List<DockMenuAction> out = new ArrayList<>(2);
        out.add(new DockMenuAction(DOCK_ACT_SWITCH, DOCK_GROUP_WINDOW, active, validWin, false, ""));
        out.add(new DockMenuAction(DOCK_ACT_CLOSE, DOCK_GROUP_DANGER, false, validWin, true, ""));
        return Collections.unmodifiableList(out);
    }

    static List<LauncherInstanceInfo> orderLauncherInstances(List<LauncherInstanceInfo> instances) {
        if (instances == null || instances.isEmpty()) return Collections.emptyList();
        List<LauncherInstanceInfo> running = new ArrayList<>(instances.size());
        List<LauncherInstanceInfo> stopped = new ArrayList<>(instances.size());
        for (LauncherInstanceInfo inst : instances) {
            if (inst == null || inst.id.isEmpty()) continue;
            if (inst.running) running.add(inst);
            else stopped.add(inst);
        }
        running.addAll(stopped);
        return Collections.unmodifiableList(running);
    }

    private static LauncherInstanceInfo findLauncherInstance(List<LauncherInstanceInfo> instances, String id) {
        if (instances == null || id == null || id.isEmpty()) return null;
        for (LauncherInstanceInfo inst : instances) {
            if (inst != null && id.equals(inst.id)) return inst;
        }
        return null;
    }

    /**
     * Picks the default instance for the Start Menu: prefers a running instance matching
     * the active window, then last selected running instance, then the first running instance,
     * falling back to stopped active/last-selected/first installed instance.
     */
    static String selectDefaultLauncherInstanceId(List<LauncherInstanceInfo> instances,
                                                  String activeWindowInstanceId,
                                                  String lastSelectedInstanceId) {
        if (instances == null || instances.isEmpty()) return "";
        LauncherInstanceInfo activeInst = findLauncherInstance(instances, activeWindowInstanceId);
        if (activeInst != null && activeInst.running) return activeInst.id;

        LauncherInstanceInfo lastInst = findLauncherInstance(instances, lastSelectedInstanceId);
        if (lastInst != null && lastInst.running) return lastInst.id;

        for (LauncherInstanceInfo inst : instances) {
            if (inst != null && !inst.id.isEmpty() && inst.running) return inst.id;
        }
        if (activeInst != null) return activeInst.id;
        if (lastInst != null) return lastInst.id;
        for (LauncherInstanceInfo inst : instances) {
            if (inst != null && !inst.id.isEmpty()) return inst.id;
        }
        return "";
    }

    /**
     * Pre-focuses the Start Menu search box on open only when search is visible and a physical
     * keyboard is active (so CJK hardware IME can start composing from the very first keystroke
     * without popping the soft keyboard on touch-only devices).
     */
    static boolean shouldStartMenuPreFocusSearch(boolean searchVisible, boolean hwKeyboardActive) {
        return searchVisible && hwKeyboardActive;
    }

    /**
     * Fallback type-to-search trigger when the Start Menu is open without search focus (e.g. an
     * unrecognized BT/HID keyboard or after tapping blank space in the card). Allows Shift,
     * CapsLock, and NumLock, while ignoring virtual keyboards, Ctrl/Alt/Meta/Sym/Function combos,
     * Space, and non-printable control keys (except Backspace and combining dead keys).
     */
    static boolean shouldStartMenuAutoFocusSearch(boolean showing,
                                                  boolean searchVisible,
                                                  boolean searchFocused,
                                                  boolean isVirtualKeyboard,
                                                  boolean isActionDown,
                                                  boolean hasDisallowedMods,
                                                  boolean isBackspace,
                                                  boolean isPrintableNonSpace,
                                                  boolean isCombiningAccent) {
        return showing
            && searchVisible
            && !searchFocused
            && !isVirtualKeyboard
            && isActionDown
            && !hasDisallowedMods
            && (isBackspace || isPrintableNonSpace || isCombiningAccent);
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
