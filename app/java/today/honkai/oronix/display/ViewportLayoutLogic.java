package today.honkai.oronix.display;

import java.util.Locale;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;

/**
 * Pure-JVM viewport layout, scale, orientation, status-bar/cutout policy, back navigation policy,
 * LTPO display refresh mode selection, and captured touchpad delta scaling (zero Android deps).
 */
public final class ViewportLayoutLogic {
    public static final int[] SCALE_PRESETS_120 = { 120, 150, 180, 210, 240, 300, 360, 420, 480 };
    public static final String ORIENT_LANDSCAPE = "landscape";
    public static final String ORIENT_PORTRAIT = "portrait";

    static final String WIN_SIZE_FULL = "";
    static final String WIN_SIZE_CLIENT = "client";
    static final String WIN_SIZE_CLIENT_FIT = "client@fit";
    public static final int WIN_SIZE_MIN_PX = 240;
    public static final int WIN_SIZE_MAX_PX = 7680;
    public static final String[] WIN_SIZE_PRESETS = {
        WIN_SIZE_FULL,
        "800x600",
        "800x600@fit",
        "1280x720",
        "1280x720@fit",
        "1920x1080",
        "1920x1080@fit",
        WIN_SIZE_CLIENT,
        WIN_SIZE_CLIENT_FIT
    };

    public static final String STATUS_BAR_SHOW = "show";
    public static final String STATUS_BAR_LANDSCAPE = "landscape";
    public static final String STATUS_BAR_HIDE = "hide";
    public static final String BACK_MODE_ESC = "esc";
    public static final String BACK_MODE_NAV_BACK = "nav_back";
    public static final String BACK_MODE_BACKGROUND = "background";
    public static final String BACK_MODE_DOUBLE_CLOSE = "double_close";
    public static final String BACK_MODE_IGNORE = "ignore";
    public static final int CUTOUT_IGNORE_ALL = -1;
    public static final int CUTOUT_MAX_DP_LIMIT = 200;

    static final float MIN_VALID_REFRESH_HZ = 24f;
    static final float MAX_VALID_REFRESH_HZ = 480f;
    static final float MAX_PREFERRED_REFRESH_HZ = 240.5f;
    public static final float DEFAULT_REFRESH_HZ = 60f;
    /** Matches View.REQUESTED_FRAME_RATE_CATEGORY_HIGH (-4.0f) introduced in Android 15 (API 35). */
    static final float VIEW_FRAME_RATE_CATEGORY_HIGH = -4.0f;
    static final int ARR_VIEW_VOTE_MIN_SDK = 35;

    static final float TOUCHPAD_CAPTURE_UNITS_PER_MM = 12.0f;
    public static final float TOUCHPAD_DEFAULT_WIDTH_MM = 100.0f;
    public static final float TOUCHPAD_DEFAULT_HEIGHT_MM = 65.0f;

    private ViewportLayoutLogic() {}

    public static class ViewportSpec {
        static final int MODE_FULL = 0;
        public static final int MODE_FIXED = 1;
        static final int MODE_CLIENT = 2;

        public final int mode;
        public final int width;
        public final int height;
        public final boolean aspectFit;

        public ViewportSpec(int mode, int width, int height, boolean aspectFit) {
            this.mode = mode;
            this.width = width;
            this.height = height;
            this.aspectFit = aspectFit;
        }

        public boolean isFullscreen() { return mode == MODE_FULL; }
        public boolean isClientSize() { return mode == MODE_CLIENT; }

        String toCanonicalString() {
            if (mode == MODE_CLIENT) return aspectFit ? WIN_SIZE_CLIENT_FIT : WIN_SIZE_CLIENT;
            if (mode == MODE_FIXED && width >= WIN_SIZE_MIN_PX && width <= WIN_SIZE_MAX_PX
                    && height >= WIN_SIZE_MIN_PX && height <= WIN_SIZE_MAX_PX) {
                return width + "x" + height + (aspectFit ? "@fit" : "");
            }
            return WIN_SIZE_FULL;
        }
    }

    static class ViewportLayout {
        final int viewW;
        final int viewH;
        final int virtW;
        final int virtH;
        final boolean fillParent;
        final boolean unmaximized;

        ViewportLayout(int viewW, int viewH, int virtW, int virtH, boolean fillParent, boolean unmaximized) {
            this.viewW = viewW;
            this.viewH = viewH;
            this.virtW = virtW;
            this.virtH = virtH;
            this.fillParent = fillParent;
            this.unmaximized = unmaximized;
        }
    }

    private static final ViewportSpec VIEWPORT_FULL = new ViewportSpec(ViewportSpec.MODE_FULL, 0, 0, false);
    private static final ViewportSpec VIEWPORT_CLIENT = new ViewportSpec(ViewportSpec.MODE_CLIENT, 0, 0, false);
    private static final ViewportSpec VIEWPORT_CLIENT_FIT = new ViewportSpec(ViewportSpec.MODE_CLIENT, 0, 0, true);

    public static ViewportSpec parseWindowSize(String raw) {
        if (raw == null) return VIEWPORT_FULL;
        String s = raw.trim();
        if (s.isEmpty() || "full".equalsIgnoreCase(s)) return VIEWPORT_FULL;
        boolean fit = false;
        String lower = s.toLowerCase(Locale.US);
        if (lower.endsWith("@fit")) {
            fit = true;
            s = s.substring(0, s.length() - 4).trim();
            lower = s.toLowerCase(Locale.US);
        }
        if (s.isEmpty() || "full".equals(lower)) return VIEWPORT_FULL;
        if (WIN_SIZE_CLIENT.equals(lower)) return fit ? VIEWPORT_CLIENT_FIT : VIEWPORT_CLIENT;
        int sep = -1;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == 'x' || c == 'X' || c == '\u00d7') {
                if (sep >= 0) return VIEWPORT_FULL;
                sep = i;
            }
        }
        if (sep <= 0 || sep >= s.length() - 1) return VIEWPORT_FULL;
        int w = parseBoundedPx(s.substring(0, sep).trim());
        int h = parseBoundedPx(s.substring(sep + 1).trim());
        if (w < 0 || h < 0) return VIEWPORT_FULL;
        return new ViewportSpec(ViewportSpec.MODE_FIXED, w, h, fit);
    }

    private static int parseBoundedPx(String s) {
        if (s.isEmpty() || s.length() > 5) return -1;
        int v = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return -1;
            v = v * 10 + (c - '0');
        }
        return (v >= WIN_SIZE_MIN_PX && v <= WIN_SIZE_MAX_PX) ? v : -1;
    }

    public static String normalizeWindowSize(String raw) {
        return parseWindowSize(raw).toCanonicalString();
    }

    private static int[] fitAspect(int srcW, int srcH, int availW, int availH) {
        if (availW <= 0 || availH <= 0) return new int[]{ srcW, srcH };
        if ((long) availW * srcH <= (long) availH * srcW) {
            int h = Math.max(1, (int) (((long) availW * srcH + srcW / 2L) / srcW));
            return new int[]{ availW, Math.min(availH, h) };
        }
        int w = Math.max(1, (int) (((long) availH * srcW + srcH / 2L) / srcH));
        return new int[]{ Math.min(availW, w), availH };
    }

    static ViewportLayout computeViewportLayout(ViewportSpec spec, int availW, int availH, int clientW, int clientH) {
        if (spec == null || spec.isFullscreen()) {
            return new ViewportLayout(Math.max(0, availW), Math.max(0, availH), 0, 0, true, false);
        }
        if (spec.mode == ViewportSpec.MODE_FIXED) {
            if (!spec.aspectFit) {
                int vw = (availW > 0 && availH > 0) ? Math.min(spec.width, availW) : spec.width;
                int vh = (availW > 0 && availH > 0) ? Math.min(spec.height, availH) : spec.height;
                return new ViewportLayout(vw, vh, vw, vh, false, false);
            }
            int[] fit = fitAspect(spec.width, spec.height, availW, availH);
            return new ViewportLayout(fit[0], fit[1], spec.width, spec.height, false, false);
        }
        /* MODE_CLIENT */
        if (clientW <= 0 || clientH <= 0) {
            return new ViewportLayout(Math.max(0, availW), Math.max(0, availH), 0, 0, true, true);
        }
        if (!spec.aspectFit && ((availW <= 0 || availH <= 0) || (clientW <= availW && clientH <= availH))) {
            return new ViewportLayout(clientW, clientH, clientW, clientH, false, true);
        }
        int[] fit = fitAspect(clientW, clientH, availW, availH);
        return new ViewportLayout(fit[0], fit[1], clientW, clientH, false, true);
    }

    static int effectiveViewportScale120(String windowSize, int appExplicitScale120,
                                         int fallbackScale120, boolean liveOverride) {
        int fallback = fallbackScale120 > 0 ? clampScale120(fallbackScale120) : 120;
        if (parseWindowSize(windowSize).isFullscreen()) {
            return appExplicitScale120 > 0 ? clampScale120(appExplicitScale120) : fallback;
        }
        if (liveOverride) return 120;
        return appExplicitScale120 > 0 ? clampScale120(appExplicitScale120) : 120;
    }

    public static String formatWindowSizeShort(String raw) {
        ViewportSpec s = parseWindowSize(raw);
        if (s.isFullscreen()) return "";
        if (s.mode == ViewportSpec.MODE_CLIENT) {
            return I18n.t(s.aspectFit ? S.desktop_winsize_short_client_fit : S.desktop_winsize_short_client);
        }
        return s.aspectFit
            ? I18n.t(S.desktop_winsize_short_fit, s.width, s.height)
            : (s.width + "\u00d7" + s.height);
    }

    public static String formatWindowSizeLabel(String raw) {
        ViewportSpec s = parseWindowSize(raw);
        if (s.isFullscreen()) return I18n.t(S.desktop_winsize_full);
        if (s.mode == ViewportSpec.MODE_CLIENT) {
            return I18n.t(s.aspectFit ? S.desktop_winsize_client_fit : S.desktop_winsize_client);
        }
        return I18n.t(s.aspectFit ? S.desktop_winsize_fixed_fit : S.desktop_winsize_fixed_1to1, s.width, s.height);
    }

    public static String formatViewportPreview(int physW, int physH, int appExplicitScale120,
                                        int fallbackScale120, String orient, String windowSize) {
        ViewportSpec spec = parseWindowSize(windowSize);
        int effS = effectiveViewportScale120(windowSize, appExplicitScale120, fallbackScale120, false);
        if (spec.isFullscreen()) {
            return formatLogicalPreview(physW, physH, effS, orient);
        }
        String scaleNote = appExplicitScale120 <= 0
            ? I18n.t(S.desktop_preview_scale_default_1x) : formatScale(effS);
        if (spec.isClientSize()) {
            String modeLbl = I18n.t(spec.aspectFit ? S.desktop_winsize_mode_fit : S.desktop_winsize_mode_1to1);
            return I18n.t(S.desktop_preview_client, modeLbl, scaleNote);
        }
        int lw = Math.max(1, (int) (((long) spec.width * 120L + effS / 2) / effS));
        int lh = Math.max(1, (int) (((long) spec.height * 120L + effS / 2) / effS));
        return I18n.t(spec.aspectFit ? S.desktop_preview_fixed_fit : S.desktop_preview_fixed_1to1,
            spec.width, spec.height, lw, lh, scaleNote);
    }

    /** Returns 0 for unset/inherit, otherwise clamps wp_fractional_scale_v1 units to [1.0x, 6.0x]. */
    public static int clampScale120(int s120) {
        if (s120 <= 0) return 0;
        return Math.max(120, Math.min(720, s120));
    }

    public static String normalizeOrientation(String v) {
        if (ORIENT_LANDSCAPE.equals(v)) return ORIENT_LANDSCAPE;
        if (ORIENT_PORTRAIT.equals(v)) return ORIENT_PORTRAIT;
        return "";
    }

    public static String normalizeBackMode(String v) {
        if (BACK_MODE_NAV_BACK.equals(v)) return BACK_MODE_NAV_BACK;
        if (BACK_MODE_BACKGROUND.equals(v)) return BACK_MODE_BACKGROUND;
        if (BACK_MODE_DOUBLE_CLOSE.equals(v)) return BACK_MODE_DOUBLE_CLOSE;
        if (BACK_MODE_IGNORE.equals(v)) return BACK_MODE_IGNORE;
        return BACK_MODE_ESC;
    }

    public static String normalizeBackModeOverride(String v) {
        if (BACK_MODE_ESC.equals(v)) return BACK_MODE_ESC;
        if (BACK_MODE_NAV_BACK.equals(v)) return BACK_MODE_NAV_BACK;
        if (BACK_MODE_BACKGROUND.equals(v)) return BACK_MODE_BACKGROUND;
        if (BACK_MODE_DOUBLE_CLOSE.equals(v)) return BACK_MODE_DOUBLE_CLOSE;
        if (BACK_MODE_IGNORE.equals(v)) return BACK_MODE_IGNORE;
        return "";
    }

    static String resolveBackMode(String globalMode, String appOverride) {
        String ov = normalizeBackModeOverride(appOverride);
        return !ov.isEmpty() ? ov : normalizeBackMode(globalMode);
    }

    public static String normalizeStatusBarMode(String v) {
        if (STATUS_BAR_SHOW.equals(v)) return STATUS_BAR_SHOW;
        if (STATUS_BAR_HIDE.equals(v)) return STATUS_BAR_HIDE;
        return STATUS_BAR_LANDSCAPE;
    }

    static boolean shouldHideStatusBar(String mode, boolean landscape, boolean multiWindow) {
        if (multiWindow) return false;
        String m = normalizeStatusBarMode(mode);
        return STATUS_BAR_HIDE.equals(m) || (STATUS_BAR_LANDSCAPE.equals(m) && landscape);
    }

    /** -1 = ignore all cutouts, 0 = always avoid, >0 = ignore edges with inset <= dp (clamped to 200). */
    public static int normalizeCutoutMaxDp(int dp) {
        if (dp < 0) return CUTOUT_IGNORE_ALL;
        return Math.min(CUTOUT_MAX_DP_LIMIT, dp);
    }

    static int effectiveCutoutInset(int insetPx, int maxIgnoreDp, float density) {
        if (insetPx <= 0) return 0;
        int limit = normalizeCutoutMaxDp(maxIgnoreDp);
        if (limit == CUTOUT_IGNORE_ALL) return 0;
        if (limit == 0 || density <= 0f) return insetPx;
        return insetPx <= Math.round(limit * density) ? 0 : insetPx;
    }

    public static String formatScale(int s120) {
        int s = s120 > 0 ? s120 : 120;
        double v = s / 120.0;
        String t = String.format(Locale.US, "%.2f", v);
        if (t.endsWith("0")) t = t.substring(0, t.length() - 1);
        return t + "\u00d7";
    }

    public static String formatLogicalPreview(int physW, int physH, int s120, String orient) {
        if (physW <= 0 || physH <= 0) return "";
        int s = s120 > 0 ? s120 : 120;
        int lw = Math.max(1, (int) (((long) physW * 120L + s / 2) / s));
        int lh = Math.max(1, (int) (((long) physH * 120L + s / 2) / s));
        if (ORIENT_LANDSCAPE.equals(orient)) {
            return I18n.t(S.desktop_preview_landscape, Math.max(lw, lh), Math.min(lw, lh));
        }
        if (ORIENT_PORTRAIT.equals(orient)) {
            return I18n.t(S.desktop_preview_portrait, Math.min(lw, lh), Math.max(lw, lh));
        }
        int shortSide = Math.min(lw, lh), longSide = Math.max(lw, lh);
        return I18n.t(S.desktop_preview_both, shortSide, longSide, longSide, shortSide);
    }

    public static class DisplayModeSpec {
        final int modeId;
        final int physW;
        final int physH;
        final float refreshHz;

        public DisplayModeSpec(int modeId, int physW, int physH, float refreshHz) {
            this.modeId = modeId;
            this.physW = physW;
            this.physH = physH;
            this.refreshHz = refreshHz;
        }
    }

    public static class DisplayRefreshChoice {
        final int modeId;
        public final float refreshHz;

        DisplayRefreshChoice(int modeId, float refreshHz) {
            this.modeId = modeId;
            this.refreshHz = refreshHz;
        }

        public int refreshMhz() {
            return Math.round(refreshHz * 1000f);
        }
    }

    private static boolean isValidRefreshHz(float hz) {
        return Float.isFinite(hz) && hz >= MIN_VALID_REFRESH_HZ && hz <= MAX_VALID_REFRESH_HZ;
    }

    /**
     * Selects the highest-refresh display mode matching {@code current}'s physical resolution
     * (capped at {@value #MAX_PREFERRED_REFRESH_HZ} Hz), seeding from {@code current.refreshHz}
     * rather than {@code Display.getRefreshRate()} so LTPO displays do not lock onto a 60 Hz mode.
     */
    public static DisplayRefreshChoice selectPreferredDisplayMode(DisplayModeSpec current,
                                                           DisplayModeSpec[] supported,
                                                           float fallbackRefreshHz) {
        float fallback = isValidRefreshHz(fallbackRefreshHz) ? fallbackRefreshHz : DEFAULT_REFRESH_HZ;
        if (current == null) {
            return new DisplayRefreshChoice(0, fallback);
        }
        int bestModeId = Math.max(0, current.modeId);
        float bestHz = isValidRefreshHz(current.refreshHz) ? current.refreshHz : fallback;
        if (supported != null) {
            for (DisplayModeSpec m : supported) {
                if (m == null || m.modeId <= 0) continue;
                if (m.physW != current.physW || m.physH != current.physH) continue;
                if (!isValidRefreshHz(m.refreshHz) || m.refreshHz > MAX_PREFERRED_REFRESH_HZ) continue;
                if (m.refreshHz > bestHz + 0.5f) {
                    bestHz = m.refreshHz;
                    bestModeId = m.modeId;
                }
            }
        }
        return new DisplayRefreshChoice(bestModeId, bestHz);
    }

    /** Android 15+ (API 35+) enables View-level frame-rate voting for Adaptive Refresh Rate (ARR). */
    static boolean shouldVoteViewFrameRate(int sdkInt) {
        return sdkInt >= ARR_VIEW_VOTE_MIN_SDK;
    }

    /**
     * Android 15+ (API 35+) enables ViewRootImpl Toolkit Frame Rate power-savings balancing by default,
     * which downclocks windows whose Android View tree is idle (no View redraws / touch input) even
     * while child ASurfaceControl layers render continuously. Opt Wayland viewport windows out.
     */
    static boolean shouldDisableFrameRatePowerSavings(int sdkInt) {
        return sdkInt >= ARR_VIEW_VOTE_MIN_SDK;
    }

    /**
     * Returns the float vote to pass to View.setRequestedFrameRate(float) on API 35+.
     * Uses the resolved peak display Hz when valid (so OEM ARR tiers that cap CATEGORY_HIGH at
     * 90/120 Hz still honor 144 Hz panels) and falls back to VIEW_FRAME_RATE_CATEGORY_HIGH (-4.0f).
     */
    static float selectViewRequestedFrameRate(float targetRefreshHz) {
        return isValidRefreshHz(targetRefreshHz) ? targetRefreshHz : VIEW_FRAME_RATE_CATEGORY_HIGH;
    }

    /**
     * Deduplicates Surface/View frame-rate votes within a 0.5 Hz tolerance (avoiding redundant
     * Binder/ViewRootImpl churn and API 35+ View setRequestedFrameRate logcat spam).
     */
    static boolean shouldUpdateFrameRate(float appliedRate, float desiredRate, boolean force) {
        if (!Float.isFinite(desiredRate) || desiredRate == 0f) return false;
        if (force || !Float.isFinite(appliedRate) || appliedRate == 0f) return true;
        return Math.abs(appliedRate - desiredRate) > 0.5f;
    }

    /**
     * Normalizes captured Android SOURCE_TOUCHPAD finger deltas to 12.0 logical units/mm so
     * touchpad deltas match mouse counts regardless of physical touchpad resolution.
     */
    public static float touchpadCaptureScale(float res, float range, float defaultMm) {
        if (Float.isFinite(res) && res > 0f) {
            return TOUCHPAD_CAPTURE_UNITS_PER_MM / res;
        }
        if (Float.isFinite(range) && range > 0f && Float.isFinite(defaultMm) && defaultMm > 0f) {
            float unitsPerMm = range / defaultMm;
            if (Float.isFinite(unitsPerMm) && unitsPerMm > 0f) {
                return TOUCHPAD_CAPTURE_UNITS_PER_MM / unitsPerMm;
            }
        }
        return 1.0f;
    }

    /**
     * Overlay soft-keyboard layout: how far (px, {@code >= 0}) the guest surface is shifted up so
     * the text caret stays visible above the keyboard. The guest window itself is never resized,
     * so showing or hiding the keyboard cannot disturb the client (a resize makes Chromium/Electron
     * close menus and re-focus the editor, which re-shows the keyboard).
     * <p>All coordinates are in the host content area with no shift applied. The current shift is
     * kept whenever the caret is already fully visible under it (no jitter while typing), and a
     * client that reports no caret leaves the shift untouched (plain overlay when it never does).
     */
    /**
     * Breathing room kept between the caret and the keyboard (and the top edge) in Pan layout:
     * a quarter of the visible band, so the line being typed sits clear of the keyboard with a
     * few lines of context below it, bounded so small and huge bands both stay sensible.
     */
    public static int computeImePanMargin(int visibleBandPx, int minPx, int maxPx) {
        int lo = Math.max(0, minPx);
        int hi = Math.max(lo, maxPx);
        return Math.max(lo, Math.min(visibleBandPx / 4, hi));
    }

    public static int computeImeOverlayPan(int currentPanPx, boolean hasCaret,
                                           int caretTopPx, int caretBottomPx,
                                           int visibleTopPx, int visibleBottomPx,
                                           int imeInsetPx, int marginPx) {
        if (imeInsetPx <= 0) return 0;
        int cur = Math.max(0, Math.min(currentPanPx, imeInsetPx));
        if (!hasCaret) return cur;
        int margin = Math.max(0, marginPx);
        int minPan = caretBottomPx + margin - visibleBottomPx;  /* reveal the caret's bottom edge */
        int maxPan = caretTopPx - margin - visibleTopPx;        /* keep the caret's top edge on screen */
        int pan = Math.max(minPan, Math.min(cur, maxPan));
        return Math.max(0, Math.min(pan, imeInsetPx));
    }
}
