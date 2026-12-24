package today.honkai.oronix.platform;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure-JVM Aquicast v1 dynamic atlas canvas & tile layout planner (zero Android dependencies).
 * Packs 0..4 windows into a 1080p (0..1 win) or 2560x1440 / opt-in 4K (2..4 wins) atlas
 * with 64 px centered black gutters, 16 px macroblock-aligned cells, and clamped resize support.
 */
public final class CastAtlasLogic {
    public static final int MAX_WINDOWS = 4;
    public static final int MAX_STREAM_WINDOWS = 64;
    public static final int STREAM_ID_ATLAS = 1;
    public static final int GUTTER = 64;
    public static final int CANVAS_1080P_W = 1920;
    public static final int CANVAS_1080P_H = 1080;
    public static final int CANVAS_1440P_W = 2560;
    public static final int CANVAS_1440P_H = 1440;
    public static final int CANVAS_4K_W = 3840;
    public static final int CANVAS_4K_H = 2160;
    public static final long MAX_PX_AUTO = 2560L * 1440L;
    public static final long MAX_PX_4K = 3840L * 2160L;
    public static final int DEFAULT_FPS = 60;
    public static final int THERMAL_GUARD_4K_FPS = 30;
    public static final long RESIZE_DEBOUNCE_MS = 200L;
    public static final long VIEWPORT_REOPEN_DEBOUNCE_MS = 600L;
    public static final double REOPEN_MIN_UTIL = 0.50;
    public static final double FAST_SHRINK_MIN_UTIL = 0.55;
    public static final double REOPEN_ASPECT_TOL = 0.08;

    private static final long PX_480P = 640L * 480L;
    private static final long PX_1080P = 1920L * 1080L;
    private static final long PX_1440P = 2560L * 1440L;
    private static final long PX_4K = 3840L * 2160L;

    public static final int MIN_LOGICAL_W = 320;
    public static final int MIN_LOGICAL_H = 240;
    public static final int MIN_SCALE120 = 120;
    public static final int MAX_SCALE120 = 240;

    public static final String RES_CAP_AUTO = "auto";
    public static final String RES_CAP_4K = "4k";

    private CastAtlasLogic() {}

    public static String normalizeResCap(String raw) {
        return raw != null && RES_CAP_4K.equalsIgnoreCase(raw.trim()) ? RES_CAP_4K : RES_CAP_AUTO;
    }

    public static int clampScale120(double scale) {
        if (!Double.isFinite(scale) || scale <= 0.0) return MIN_SCALE120;
        int s120 = (int) Math.round(scale * 120.0);
        return Math.max(MIN_SCALE120, Math.min(MAX_SCALE120, s120));
    }

    public static int recommendedBitrate(int canvasW, int canvasH, boolean hevc) {
        long px = (canvasW > 0 && canvasH > 0) ? (long) canvasW * (long) canvasH : 0L;
        if (px <= PX_480P) return hevc ? 4_000_000 : 6_000_000;
        if (px >= PX_4K) return hevc ? 20_000_000 : 28_000_000;
        if (px <= PX_1080P) {
            return lerpBitrate(px, PX_480P, PX_1080P, hevc ? 4_000_000 : 6_000_000, hevc ? 8_000_000 : 12_000_000);
        }
        if (px <= PX_1440P) {
            return lerpBitrate(px, PX_1080P, PX_1440P, hevc ? 8_000_000 : 12_000_000, hevc ? 12_000_000 : 18_000_000);
        }
        return lerpBitrate(px, PX_1440P, PX_4K, hevc ? 12_000_000 : 18_000_000, hevc ? 20_000_000 : 28_000_000);
    }

    private static int lerpBitrate(long px, long p0, long p1, int b0, int b1) {
        double t = (double) (px - p0) / (double) (p1 - p0);
        return (int) Math.round(b0 + t * (b1 - b0));
    }

    public static final class EncoderCaps {
        public static final EncoderCaps DEFAULT_CAPS = new EncoderCaps(320, 4096, 240, 2160, 16, 16);

        public final int minW;
        public final int maxW;
        public final int minH;
        public final int maxH;
        public final int alignW;
        public final int alignH;

        public EncoderCaps(int minW, int maxW, int minH, int maxH, int alignW, int alignH) {
            this.alignW = Math.max(16, alignW);
            this.alignH = Math.max(16, alignH);
            this.minW = Math.max(64, minW);
            this.minH = Math.max(64, minH);
            this.maxW = Math.max(this.minW, maxW);
            this.maxH = Math.max(this.minH, maxH);
        }
    }

    public static final EncoderCaps DEFAULT_CAPS = EncoderCaps.DEFAULT_CAPS;

    public static final class ViewportSpec {
        public final int vw;
        public final int vh;
        public final double dpr;
        public final int cols;
        public final List<Integer> visibleWinIds;

        public ViewportSpec(int vw, int vh, double dpr, int cols, List<Integer> visibleWinIds) {
            this.vw = Math.max(0, vw);
            this.vh = Math.max(0, vh);
            this.dpr = (Double.isFinite(dpr) && dpr > 0.0) ? dpr : 1.0;
            this.cols = (cols == 2) ? 2 : 1;
            if (visibleWinIds == null || visibleWinIds.isEmpty()) {
                this.visibleWinIds = Collections.emptyList();
            } else {
                List<Integer> dedup = new ArrayList<>();
                Set<Integer> seen = new HashSet<>();
                for (Integer id : visibleWinIds) {
                    if (id != null && id.intValue() > 0 && seen.add(id)) {
                        dedup.add(id);
                        if (dedup.size() >= CastProtocolLogic.MAX_VISIBLE_IDS) break;
                    }
                }
                this.visibleWinIds = dedup.isEmpty()
                    ? Collections.emptyList()
                    : Collections.unmodifiableList(dedup);
            }
        }
    }

    /** Immutable per-session view descriptor for 1-to-N multi-browser fan-out planning. */
    public static final class ClientView {
        public final String clientId;
        public final String mode;
        public final int vw;
        public final int vh;
        public final double dpr;
        public final int cols;
        public final List<Integer> visibleWinIds;
        public final long lastInteractSeq;
        public final int workspaceId;
        public final boolean visibleReported;

        public ClientView(String clientId, String mode, int vw, int vh, double dpr,
                          int cols, List<Integer> visibleWinIds, long lastInteractSeq) {
            this(clientId, mode, vw, vh, dpr, cols, visibleWinIds, lastInteractSeq,
                CastProtocolLogic.DEFAULT_WORKSPACE, false);
        }

        public ClientView(String clientId, String mode, int vw, int vh, double dpr,
                          int cols, List<Integer> visibleWinIds, long lastInteractSeq,
                          int workspaceId, boolean visibleReported) {
            this.clientId = clientId != null ? clientId : "";
            this.mode = CastProtocolLogic.normalizeClientMode(mode);
            this.vw = Math.max(0, vw);
            this.vh = Math.max(0, vh);
            this.dpr = (Double.isFinite(dpr) && dpr > 0.0) ? dpr : 1.0;
            this.cols = CastProtocolLogic.MODE_WINDOW.equals(this.mode) ? 1 : ((cols == 2) ? 2 : 1);
            if (visibleWinIds == null || visibleWinIds.isEmpty()) {
                this.visibleWinIds = Collections.emptyList();
            } else {
                List<Integer> dedup = new ArrayList<>();
                Set<Integer> seen = new HashSet<>();
                for (Integer id : visibleWinIds) {
                    if (id != null && id.intValue() > 0 && seen.add(id)) {
                        dedup.add(id);
                        if (dedup.size() >= CastProtocolLogic.MAX_VISIBLE_IDS) break;
                    }
                }
                this.visibleWinIds = dedup.isEmpty()
                    ? Collections.emptyList()
                    : Collections.unmodifiableList(dedup);
            }
            this.lastInteractSeq = lastInteractSeq;
            this.workspaceId = CastProtocolLogic.normalizeWorkspaceId(workspaceId);
            this.visibleReported = visibleReported;
        }

        public boolean isWindowMode() {
            return CastProtocolLogic.MODE_WINDOW.equals(mode);
        }

        public ViewportSpec toViewportSpec() {
            return new ViewportSpec(vw, vh, dpr, cols, visibleWinIds);
        }
    }

    public static final class CanvasChoice {
        public final int canvasW;
        public final int canvasH;
        public final int scale120;

        public CanvasChoice(int canvasW, int canvasH, int scale120) {
            this.canvasW = canvasW;
            this.canvasH = canvasH;
            this.scale120 = scale120;
        }
    }

    /** Multi-client fan-out canvas and thermal-guardrail fps choice. */
    public static final class FanOutCanvasChoice {
        public final int canvasW;
        public final int canvasH;
        public final int fps;
        public final int scale120;
        public final boolean fixedAtlas;

        public FanOutCanvasChoice(int canvasW, int canvasH, int fps, int scale120, boolean fixedAtlas) {
            this.canvasW = canvasW;
            this.canvasH = canvasH;
            this.fps = fps;
            this.scale120 = scale120;
            this.fixedAtlas = fixedAtlas;
        }
    }

    public static FanOutCanvasChoice computeFanOutCanvas(int clientCount, int visibleCount,
                                                         ClientView masterView, boolean allow4k,
                                                         EncoderCaps caps) {
        return computeFanOutCanvas(clientCount, visibleCount, masterView, allow4k, DEFAULT_FPS, caps);
    }

    /**
     * Computes fan-out canvas size, frame-rate cap (including the 4K 30 fps thermal wall guardrail
     * when {@code N >= 2 && |V| >= 3}), default fractional scale, and whether the canvas is a fixed
     * multi-window atlas tier ({@code fixedAtlas == true} for {@code N >= 2 && |V| >= 2}).
     */
    public static FanOutCanvasChoice computeFanOutCanvas(int clientCount, int visibleCount,
                                                         ClientView masterView, boolean allow4k,
                                                         int baseFps, EncoderCaps caps) {
        int effFps = baseFps > 0 ? baseFps : DEFAULT_FPS;
        if (clientCount <= 0) {
            return new FanOutCanvasChoice(CANVAS_1080P_W, CANVAS_1080P_H, effFps, MIN_SCALE120, false);
        }
        if (clientCount == 1) {
            if (masterView != null && masterView.vw > 0 && masterView.vh > 0) {
                CanvasChoice c = computeAdaptiveCanvas(masterView.vw, masterView.vh, masterView.dpr, allow4k, caps);
                return new FanOutCanvasChoice(c.canvasW, c.canvasH, effFps, c.scale120, false);
            }
            int[] sz = canvasSizeForCount(Math.min(Math.max(0, visibleCount), MAX_WINDOWS), allow4k);
            return new FanOutCanvasChoice(sz[0], sz[1], effFps, MIN_SCALE120, false);
        }
        /* N >= 2 */
        if (visibleCount <= 0) {
            return new FanOutCanvasChoice(CANVAS_1080P_W, CANVAS_1080P_H, effFps, MIN_SCALE120, false);
        }
        if (visibleCount == 1) {
            CanvasChoice c = (masterView != null && masterView.vw > 0 && masterView.vh > 0)
                ? computeAdaptiveCanvas(masterView.vw, masterView.vh, masterView.dpr, allow4k, caps)
                : new CanvasChoice(CANVAS_1080P_W, CANVAS_1080P_H, MIN_SCALE120);
            return new FanOutCanvasChoice(c.canvasW, c.canvasH, effFps, c.scale120, false);
        }
        /* N >= 2 && |V| >= 2: fixed 2x1 or 2x2 atlas tier */
        int rawW = allow4k ? CANVAS_4K_W : CANVAS_1440P_W;
        int rawH = allow4k ? CANVAS_4K_H : CANVAS_1440P_H;
        int[] bounded = clampFixedCanvasToCaps(rawW, rawH, caps);
        int defaultScale120 = (masterView != null) ? clampScale120(masterView.dpr) : MIN_SCALE120;
        int outFps = (visibleCount >= 3 && allow4k) ? Math.min(effFps, THERMAL_GUARD_4K_FPS) : effFps;
        return new FanOutCanvasChoice(bounded[0], bounded[1], outFps, defaultScale120, true);
    }

    private static int[] clampFixedCanvasToCaps(int targetW, int targetH, EncoderCaps caps) {
        EncoderCaps c = (caps != null) ? caps : EncoderCaps.DEFAULT_CAPS;
        int stepW = Math.max(16, c.alignW);
        int stepH = Math.max(16, c.alignH);
        int maxW = alignDown(c.maxW, stepW);
        if (maxW < stepW) maxW = c.maxW;
        int maxH = alignDown(c.maxH, stepH);
        if (maxH < stepH) maxH = c.maxH;
        int rawMinW = Math.min(Math.max(320, c.minW), c.maxW);
        int rawMinH = Math.min(Math.max(240, c.minH), c.maxH);
        int minW = alignUp(rawMinW, stepW);
        if (minW > maxW) minW = maxW;
        int minH = alignUp(rawMinH, stepH);
        if (minH > maxH) minH = maxH;
        int cw = clamp(alignDown(targetW, stepW), minW, maxW);
        int ch = clamp(alignDown(targetH, stepH), minH, maxH);
        return new int[]{cw, ch};
    }

    /**
     * Computes an aspect-matched, encoder-aligned canvas and effective fractional scale for a
     * client CSS viewport {@code (vw, vh)} and {@code dpr}, bounded by thermal pixel budget and {@code caps}.
     */
    public static CanvasChoice computeAdaptiveCanvas(int vw, int vh, double dpr, boolean allow4k, EncoderCaps caps) {
        if (vw <= 0 || vh <= 0) {
            return new CanvasChoice(CANVAS_1080P_W, CANVAS_1080P_H, MIN_SCALE120);
        }
        EncoderCaps c = (caps != null) ? caps : EncoderCaps.DEFAULT_CAPS;
        double effDpr = (!Double.isFinite(dpr) || dpr <= 0.0) ? 1.0 : Math.max(1.0, Math.min(2.0, dpr));
        double pw = vw * effDpr;
        double ph = vh * effDpr;
        double k = 1.0;
        double maxPx = allow4k ? (double) MAX_PX_4K : (double) MAX_PX_AUTO;
        if (pw * ph > maxPx) {
            k = Math.min(k, Math.sqrt(maxPx / (pw * ph)));
        }
        if (pw * k > c.maxW) {
            k = Math.min(k, c.maxW / pw);
        }
        if (ph * k > c.maxH) {
            k = Math.min(k, c.maxH / ph);
        }

        int stepW = Math.max(16, c.alignW);
        int stepH = Math.max(16, c.alignH);
        int maxW = alignDown(c.maxW, stepW);
        if (maxW < stepW) maxW = c.maxW;
        int maxH = alignDown(c.maxH, stepH);
        if (maxH < stepH) maxH = c.maxH;

        int rawMinW = Math.min(Math.max(320, c.minW), c.maxW);
        int rawMinH = Math.min(Math.max(240, c.minH), c.maxH);
        int minW = alignUp(rawMinW, stepW);
        if (minW > maxW) minW = maxW;
        int minH = alignUp(rawMinH, stepH);
        if (minH > maxH) minH = maxH;

        int cw = alignDown((int) Math.floor(pw * k + 1e-6), stepW);
        int ch = alignDown((int) Math.floor(ph * k + 1e-6), stepH);
        cw = clamp(cw, minW, maxW);
        ch = clamp(ch, minH, maxH);

        double effScale = Math.min((double) cw / (double) vw, (double) ch / (double) vh);
        int scale120 = clampScale120(effScale);
        return new CanvasChoice(cw, ch, scale120);
    }

    /**
     * Hysteresis predicate deciding whether the active encoder canvas {@code (curW, curH)} must be
     * reopened for {@code (targetW, targetH)}.
     */
    public static boolean shouldReopenCanvas(int curW, int curH, int targetW, int targetH) {
        if (curW <= 0 || curH <= 0 || targetW <= 0 || targetH <= 0
                || targetW > curW || targetH > curH) {
            return true;
        }
        double u = ((double) targetW * (double) targetH) / ((double) curW * (double) curH);
        if (u < REOPEN_MIN_UTIL) return true;
        double rCur = (double) curW / (double) curH;
        double rTgt = (double) targetW / (double) targetH;
        return Math.abs(rTgt / rCur - 1.0) > REOPEN_ASPECT_TOL;
    }

    /** Half-pixel inset UV bounds matching Aquicast v1 spec §4: [u0, v0, u1, v1]. */
    public static double[] computeUvInset(int texW, int texH, int x, int y, int w, int h) {
        if (texW <= 0 || texH <= 0 || w <= 0 || h <= 0) return new double[]{0.0, 0.0, 1.0, 1.0};
        return new double[]{
            (x + 0.5) / (double) texW,
            (y + 0.5) / (double) texH,
            (x + w - 0.5) / (double) texW,
            (y + h - 0.5) / (double) texH
        };
    }

    public static final class WindowSpec {
        public final int winId;
        public final String title;
        public final String appId;
        public final int parentWinId;
        public final boolean focused;
        public final boolean imeActive;
        public final boolean ptrLocked;
        public final int workspaceId;

        public WindowSpec(int winId, String title, String appId, int parentWinId,
                          boolean focused, boolean imeActive) {
            this(winId, title, appId, parentWinId, focused, imeActive, false,
                CastProtocolLogic.DEFAULT_WORKSPACE);
        }

        public WindowSpec(int winId, String title, String appId, int parentWinId,
                          boolean focused, boolean imeActive, boolean ptrLocked) {
            this(winId, title, appId, parentWinId, focused, imeActive, ptrLocked,
                CastProtocolLogic.DEFAULT_WORKSPACE);
        }

        public WindowSpec(int winId, String title, String appId, int parentWinId,
                          boolean focused, boolean imeActive, boolean ptrLocked, int workspaceId) {
            this.winId = winId;
            this.title = title != null ? title : "";
            this.appId = appId != null ? appId : "";
            this.parentWinId = Math.max(0, parentWinId);
            this.focused = focused;
            this.imeActive = imeActive;
            this.ptrLocked = ptrLocked;
            this.workspaceId = CastProtocolLogic.normalizeWorkspaceId(workspaceId);
        }
    }

    public static final class ResizePref {
        public final int lw;
        public final int lh;
        public final int scale120;

        public ResizePref(int lw, int lh, int scale120) {
            this.lw = Math.max(0, lw);
            this.lh = Math.max(0, lh);
            this.scale120 = Math.max(MIN_SCALE120, Math.min(MAX_SCALE120, scale120));
        }
    }

    public static final class Tile {
        public final int winId;
        public final int streamId;
        public final int x;
        public final int y;
        public final int w;
        public final int h;
        public final int lw;
        public final int lh;
        public final int scale120;
        public final String title;
        public final String appId;
        public final int parentWinId;
        public final boolean focused;
        public final boolean imeActive;
        public final boolean ptrLocked;
        public final boolean claimed;
        public final int workspaceId;

        public Tile(int winId, int streamId, int x, int y, int w, int h,
                    int lw, int lh, int scale120,
                    String title, String appId, int parentWinId,
                    boolean focused, boolean imeActive) {
            this(winId, streamId, x, y, w, h, lw, lh, scale120,
                title, appId, parentWinId, focused, imeActive, false, false,
                CastProtocolLogic.DEFAULT_WORKSPACE);
        }

        public Tile(int winId, int streamId, int x, int y, int w, int h,
                    int lw, int lh, int scale120,
                    String title, String appId, int parentWinId,
                    boolean focused, boolean imeActive, boolean ptrLocked) {
            this(winId, streamId, x, y, w, h, lw, lh, scale120,
                title, appId, parentWinId, focused, imeActive, ptrLocked, false,
                CastProtocolLogic.DEFAULT_WORKSPACE);
        }

        public Tile(int winId, int streamId, int x, int y, int w, int h,
                    int lw, int lh, int scale120,
                    String title, String appId, int parentWinId,
                    boolean focused, boolean imeActive, boolean ptrLocked, boolean claimed) {
            this(winId, streamId, x, y, w, h, lw, lh, scale120,
                title, appId, parentWinId, focused, imeActive, ptrLocked, claimed,
                CastProtocolLogic.DEFAULT_WORKSPACE);
        }

        public Tile(int winId, int streamId, int x, int y, int w, int h,
                    int lw, int lh, int scale120,
                    String title, String appId, int parentWinId,
                    boolean focused, boolean imeActive, boolean ptrLocked, boolean claimed,
                    int workspaceId) {
            this.winId = winId;
            this.streamId = streamId;
            this.x = x;
            this.y = y;
            this.w = w;
            this.h = h;
            this.lw = lw;
            this.lh = lh;
            this.scale120 = scale120;
            this.title = title != null ? title : "";
            this.appId = appId != null ? appId : "";
            this.parentWinId = parentWinId;
            this.focused = focused;
            this.imeActive = imeActive;
            this.ptrLocked = ptrLocked;
            this.claimed = claimed;
            this.workspaceId = CastProtocolLogic.normalizeWorkspaceId(workspaceId);
        }

        public double scale() {
            return scale120 / 120.0;
        }
    }

    public static final class AtlasLayout {
        public final int epoch;
        public final int gutter;
        public final int streamId;
        public final String codec;
        public final int canvasW;
        public final int canvasH;
        public final int fps;
        public final List<Tile> tiles;
        public final List<Integer> wsViewers;

        public AtlasLayout(int epoch, int gutter, int streamId, String codec,
                           int canvasW, int canvasH, int fps, List<Tile> tiles) {
            this(epoch, gutter, streamId, codec, canvasW, canvasH, fps, tiles, Collections.emptyList());
        }

        public AtlasLayout(int epoch, int gutter, int streamId, String codec,
                           int canvasW, int canvasH, int fps, List<Tile> tiles,
                           List<Integer> wsViewers) {
            this.epoch = epoch;
            this.gutter = gutter;
            this.streamId = streamId;
            this.codec = codec != null ? codec : CastProtocolLogic.CODEC_H264;
            this.canvasW = canvasW;
            this.canvasH = canvasH;
            this.fps = fps;
            this.tiles = tiles != null ? Collections.unmodifiableList(new ArrayList<>(tiles))
                : Collections.emptyList();
            if (wsViewers == null || wsViewers.isEmpty()) {
                this.wsViewers = Collections.emptyList();
            } else {
                List<Integer> copy = new ArrayList<>(wsViewers.size());
                for (Integer ws : wsViewers) {
                    if (ws != null && CastProtocolLogic.isValidWorkspaceId(ws.intValue())) {
                        copy.add(ws);
                    }
                }
                if (copy.isEmpty()) {
                    this.wsViewers = Collections.emptyList();
                } else {
                    Collections.sort(copy);
                    this.wsViewers = Collections.unmodifiableList(copy);
                }
            }
        }

        public int[] winIdsArray() {
            int[] out = new int[tiles.size()];
            for (int i = 0; i < tiles.size(); i++) out[i] = tiles.get(i).winId;
            return out;
        }

        public int[] tileRectsArray() {
            int[] out = new int[tiles.size() * 4];
            for (int i = 0; i < tiles.size(); i++) {
                Tile t = tiles.get(i);
                int base = i * 4;
                out[base] = t.x;
                out[base + 1] = t.y;
                out[base + 2] = t.w;
                out[base + 3] = t.h;
            }
            return out;
        }

        public int[] logicalSizesArray() {
            int[] out = new int[tiles.size() * 2];
            for (int i = 0; i < tiles.size(); i++) {
                Tile t = tiles.get(i);
                int base = i * 2;
                out[base] = t.lw;
                out[base + 1] = t.lh;
            }
            return out;
        }

        public int[] scales120Array() {
            int[] out = new int[tiles.size()];
            for (int i = 0; i < tiles.size(); i++) out[i] = tiles.get(i).scale120;
            return out;
        }

        public Tile findTile(int winId) {
            for (Tile t : tiles) {
                if (t.winId == winId) return t;
            }
            return null;
        }

        public boolean hasVisibleTiles() {
            for (Tile t : tiles) {
                if (t.streamId > 0 && t.w > 0 && t.h > 0) return true;
            }
            return false;
        }

        public int visibleCount() {
            int count = 0;
            for (Tile t : tiles) {
                if (t.streamId > 0 && t.w > 0 && t.h > 0) count++;
            }
            return count;
        }

        public boolean sameCanvas(AtlasLayout other) {
            return other != null && canvasW == other.canvasW && canvasH == other.canvasH
                && fps == other.fps && codec.equals(other.codec);
        }

        public boolean sameGeometry(AtlasLayout other) {
            if (!sameCanvas(other) || tiles.size() != other.tiles.size()) return false;
            for (int i = 0; i < tiles.size(); i++) {
                Tile a = tiles.get(i);
                Tile b = other.tiles.get(i);
                if (a.winId != b.winId || a.streamId != b.streamId
                        || a.x != b.x || a.y != b.y || a.w != b.w || a.h != b.h
                        || a.lw != b.lw || a.lh != b.lh || a.scale120 != b.scale120) {
                    return false;
                }
            }
            return true;
        }

        public boolean sameClaimedState(AtlasLayout other) {
            if (other == null || tiles.size() != other.tiles.size()) return false;
            for (int i = 0; i < tiles.size(); i++) {
                Tile a = tiles.get(i);
                Tile b = other.tiles.get(i);
                if (a.winId != b.winId || a.claimed != b.claimed) {
                    return false;
                }
            }
            return true;
        }

        public boolean sameWorkspaceState(AtlasLayout other) {
            if (other == null || tiles.size() != other.tiles.size() || !wsViewers.equals(other.wsViewers)) {
                return false;
            }
            for (int i = 0; i < tiles.size(); i++) {
                Tile a = tiles.get(i);
                Tile b = other.tiles.get(i);
                if (a.winId != b.winId || a.workspaceId != b.workspaceId) {
                    return false;
                }
            }
            return true;
        }
    }

    /** Computes canvas size (w, h) for active window count n (0..4). */
    public static int[] canvasSizeForCount(int count, boolean allow4k) {
        if (count <= 1) return new int[]{CANVAS_1080P_W, CANVAS_1080P_H};
        return allow4k
            ? new int[]{CANVAS_4K_W, CANVAS_4K_H}
            : new int[]{CANVAS_1440P_W, CANVAS_1440P_H};
    }

    /** Stateless pack of up to 4 windows at an explicit epoch. */
    public static AtlasLayout pack(int epoch, List<WindowSpec> windows,
                                   Map<Integer, ResizePref> resizePrefs,
                                   String codec, int fps, boolean allow4k) {
        return pack(epoch, windows, resizePrefs, codec, fps, allow4k, 0, 0);
    }

    /**
     * Stateless pack of up to 4 windows at an explicit epoch, optionally constrained to an
     * encoder-verified canvas {@code (lockedCanvasW, lockedCanvasH)} so tiles never exceed encoder bounds.
     */
    public static AtlasLayout pack(int epoch, List<WindowSpec> windows,
                                   Map<Integer, ResizePref> resizePrefs,
                                   String codec, int fps, boolean allow4k,
                                   int lockedCanvasW, int lockedCanvasH) {
        int n = windows == null ? 0 : Math.min(windows.size(), MAX_WINDOWS);
        int cw;
        int ch;
        if (lockedCanvasW > 0 && lockedCanvasH > 0) {
            cw = lockedCanvasW;
            ch = lockedCanvasH;
        } else {
            int[] canvas = canvasSizeForCount(n, allow4k);
            cw = canvas[0];
            ch = canvas[1];
        }
        int effFps = fps > 0 ? fps : DEFAULT_FPS;
        if (n == 0) {
            return new AtlasLayout(epoch, GUTTER, STREAM_ID_ATLAS, codec, cw, ch, effFps, Collections.emptyList());
        }

        int[][] cells = computeCells(n, cw, ch);
        List<Tile> tiles = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            WindowSpec w = windows.get(i);
            int cx = cells[i][0];
            int cy = cells[i][1];
            int cellW = cells[i][2];
            int cellH = cells[i][3];

            ResizePref pref = resizePrefs != null ? resizePrefs.get(w.winId) : null;
            int scale120 = pref != null ? pref.scale120 : MIN_SCALE120;
            int tileW;
            int tileH;
            int lw;
            int lh;
            if (pref != null && pref.lw > 0 && pref.lh > 0) {
                int maxLw = Math.max(1, (int) Math.floor(cellW * 120.0 / scale120));
                int maxLh = Math.max(1, (int) Math.floor(cellH * 120.0 / scale120));
                int minLw = Math.min(MIN_LOGICAL_W, maxLw);
                int minLh = Math.min(MIN_LOGICAL_H, maxLh);
                int clampedLw = clamp(pref.lw, minLw, maxLw);
                int clampedLh = clamp(pref.lh, minLh, maxLh);
                tileW = clamp(alignEven((int) Math.round(clampedLw * scale120 / 120.0)), 2, cellW);
                tileH = clamp(alignEven((int) Math.round(clampedLh * scale120 / 120.0)), 2, cellH);
                lw = Math.max(1, (int) Math.round(tileW * 120.0 / scale120));
                lh = Math.max(1, (int) Math.round(tileH * 120.0 / scale120));
            } else {
                tileW = cellW;
                tileH = cellH;
                lw = Math.max(1, (int) Math.round(cellW * 120.0 / scale120));
                lh = Math.max(1, (int) Math.round(cellH * 120.0 / scale120));
            }
            tiles.add(new Tile(w.winId, STREAM_ID_ATLAS, cx, cy, tileW, tileH,
                lw, lh, scale120, w.title, w.appId, w.parentWinId, w.focused, w.imeActive, w.ptrLocked,
                false, w.workspaceId));
        }
        return new AtlasLayout(epoch, GUTTER, STREAM_ID_ATLAS, codec, cw, ch, effFps, tiles);
    }

    /** Mode 3 constant-canvas viewport packing (convenience overload with unlocked canvas). */
    public static AtlasLayout packViewport(int epoch, List<WindowSpec> windows,
                                           Map<Integer, ResizePref> resizePrefs,
                                           ViewportSpec viewport, EncoderCaps caps,
                                           String codec, int fps, boolean allow4k) {
        return packViewport(epoch, windows, resizePrefs, viewport, caps, codec, fps, allow4k, 0, 0);
    }

    /**
     * Mode 3 constant-canvas viewport packer: packs up to {@link #MAX_WINDOWS} visible windows into
     * an adaptive viewport-matched canvas (or a locked constant canvas during drag/fast-shrink) while
     * keeping up to {@link #MAX_STREAM_WINDOWS} offscreen windows as culled ({@code streamId=0}) tiles.
     */
    public static AtlasLayout packViewport(int epoch, List<WindowSpec> windows,
                                           Map<Integer, ResizePref> resizePrefs,
                                           ViewportSpec viewport, EncoderCaps caps,
                                           String codec, int fps, boolean allow4k,
                                           int lockedCanvasW, int lockedCanvasH) {
        if (viewport == null || viewport.vw <= 0 || viewport.vh <= 0) {
            return pack(epoch, windows, resizePrefs, codec, fps, allow4k);
        }
        CanvasChoice target = computeAdaptiveCanvas(viewport.vw, viewport.vh, viewport.dpr, allow4k, caps);
        int cw;
        int ch;
        int availW;
        int availH;
        if (lockedCanvasW > 0 && lockedCanvasH > 0) {
            cw = lockedCanvasW;
            ch = lockedCanvasH;
            availW = Math.min(target.canvasW, cw);
            availH = Math.min(target.canvasH, ch);
        } else {
            cw = target.canvasW;
            ch = target.canvasH;
            availW = cw;
            availH = ch;
        }
        int effFps = fps > 0 ? fps : DEFAULT_FPS;

        List<WindowSpec> ordered = new ArrayList<>();
        Map<Integer, WindowSpec> liveById = new HashMap<>();
        if (windows != null) {
            for (WindowSpec w : windows) {
                if (w != null && w.winId > 0 && !liveById.containsKey(w.winId)) {
                    liveById.put(w.winId, w);
                    ordered.add(w);
                    if (ordered.size() >= MAX_STREAM_WINDOWS) break;
                }
            }
        }
        if (ordered.isEmpty()) {
            return new AtlasLayout(epoch, GUTTER, STREAM_ID_ATLAS, codec, cw, ch, effFps, Collections.emptyList());
        }

        List<Integer> visibleIds = selectVisibleWinIds(ordered, liveById, viewport);
        int[][] visibleCells = computeViewportCells(visibleIds.size(), availW, availH);
        Map<Integer, int[]> cellByWinId = new HashMap<>(visibleIds.size() * 2);
        for (int i = 0; i < visibleIds.size(); i++) {
            cellByWinId.put(visibleIds.get(i), visibleCells[i]);
        }

        int[][] colCells = computeViewportCells(viewport.cols, availW, availH);
        int colCellW = colCells[0][2];
        int colCellH = colCells[0][3];
        int colLw = Math.max(1, (int) Math.round(colCellW * 120.0 / target.scale120));
        int colLh = Math.max(1, (int) Math.round(colCellH * 120.0 / target.scale120));

        List<Tile> tiles = new ArrayList<>(ordered.size());
        for (WindowSpec w : ordered) {
            int[] cell = cellByWinId.get(w.winId);
            if (cell != null) {
                int cx = cell[0];
                int cy = cell[1];
                int cellW = cell[2];
                int cellH = cell[3];
                ResizePref pref = resizePrefs != null ? resizePrefs.get(w.winId) : null;
                int scale120;
                int tileW;
                int tileH;
                int lw;
                int lh;
                if (pref != null && pref.lw > 0 && pref.lh > 0) {
                    scale120 = pref.scale120;
                    int maxLw = Math.max(1, (int) Math.floor(cellW * 120.0 / scale120));
                    int maxLh = Math.max(1, (int) Math.floor(cellH * 120.0 / scale120));
                    int minLw = Math.min(MIN_LOGICAL_W, maxLw);
                    int minLh = Math.min(MIN_LOGICAL_H, maxLh);
                    int clampedLw = clamp(pref.lw, minLw, maxLw);
                    int clampedLh = clamp(pref.lh, minLh, maxLh);
                    tileW = clamp(alignEven((int) Math.round(clampedLw * scale120 / 120.0)), 2, cellW);
                    tileH = clamp(alignEven((int) Math.round(clampedLh * scale120 / 120.0)), 2, cellH);
                    lw = Math.max(1, (int) Math.round(tileW * 120.0 / scale120));
                    lh = Math.max(1, (int) Math.round(tileH * 120.0 / scale120));
                } else {
                    scale120 = (pref != null) ? pref.scale120 : target.scale120;
                    tileW = cellW;
                    tileH = cellH;
                    lw = Math.max(1, (int) Math.round(cellW * 120.0 / scale120));
                    lh = Math.max(1, (int) Math.round(cellH * 120.0 / scale120));
                }
                tiles.add(new Tile(w.winId, STREAM_ID_ATLAS, cx, cy, tileW, tileH,
                    lw, lh, scale120, w.title, w.appId, w.parentWinId, w.focused, w.imeActive, w.ptrLocked,
                    false, w.workspaceId));
            } else {
                tiles.add(new Tile(w.winId, 0, 0, 0, 0, 0,
                    colLw, colLh, target.scale120, w.title, w.appId, w.parentWinId, w.focused, w.imeActive, w.ptrLocked,
                    false, w.workspaceId));
            }
        }
        return new AtlasLayout(epoch, GUTTER, STREAM_ID_ATLAS, codec, cw, ch, effFps, tiles);
    }

    private static List<ClientView> sortViewsByMru(List<ClientView> views) {
        if (views == null || views.isEmpty()) return Collections.emptyList();
        List<ClientView> sorted = new ArrayList<>(views.size());
        for (ClientView v : views) {
            if (v != null) sorted.add(v);
        }
        sorted.sort((a, b) -> Long.compare(b.lastInteractSeq, a.lastInteractSeq));
        return sorted;
    }

    private static List<WindowSpec> dedupeLiveWindows(List<WindowSpec> windows,
                                                      Map<Integer, WindowSpec> liveById,
                                                      int cap) {
        List<WindowSpec> ordered = new ArrayList<>();
        if (windows != null) {
            for (WindowSpec w : windows) {
                if (w != null && w.winId > 0 && !liveById.containsKey(w.winId)) {
                    liveById.put(w.winId, w);
                    ordered.add(w);
                    if (ordered.size() >= cap) break;
                }
            }
        }
        return ordered;
    }

    private static final int MAX_PARENT_CHAIN_DEPTH = 16;

    private static final Set<String> REVERSE_DNS_ROOTS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "org", "com", "net", "io", "dev", "app", "me", "co", "de", "eu", "uk", "fr", "cn", "jp",
        "ru", "tv", "cc", "xyz", "info", "edu", "gov", "today", "flatpak", "snap", "local"
    )));

    private static final Set<String> GENERIC_APP_SUFFIXES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "desktop", "app", "client", "gui", "main", "bin", "window", "viewer"
    )));

    private static final Set<String> GENERIC_REVERSE_DNS_VENDORS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "kde", "gnome", "freedesktop", "mozilla", "github", "gitlab", "sourceforge",
        "apache", "google", "microsoft", "apple", "xfce", "lxqt", "mate", "ubuntu", "debian", "fedora"
    )));

    private static final Set<String> GENERIC_HINT_STOPWORDS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "app", "bin", "gui", "web", "browser", "editor", "viewer", "player", "client", "server",
        "desktop", "window", "manager", "office", "system", "settings", "tool", "tools", "utility",
        "file", "files", "text", "media", "image", "video", "audio", "music", "mail", "chat",
        "notes", "reader", "writer", "pro", "lite", "free", "open", "new", "the", "for", "and",
        "gnu", "gtk", "qt5", "qt6", "kde", "gnome", "x11", "wayland", "linux", "nightly", "beta",
        "dev", "canary", "esr", "stable", "launcher"
    )));

    /**
     * Picks the lowest unoccupied workspace ID in {@code [1, 9]} not contained in
     * {@code activePeerWorkspaces} (ignoring null/out-of-range entries; falls back to
     * {@link CastProtocolLogic#DEFAULT_WORKSPACE} if all 9 workspaces are occupied).
     */
    public static int pickAutoWorkspace(Collection<Integer> activePeerWorkspaces) {
        boolean[] occupied = new boolean[CastProtocolLogic.MAX_WORKSPACE + 1];
        if (activePeerWorkspaces != null) {
            for (Integer ws : activePeerWorkspaces) {
                if (ws != null) {
                    int v = ws.intValue();
                    if (CastProtocolLogic.isValidWorkspaceId(v)) {
                        occupied[v] = true;
                    }
                }
            }
        }
        for (int ws = CastProtocolLogic.MIN_WORKSPACE; ws <= CastProtocolLogic.MAX_WORKSPACE; ws++) {
            if (!occupied[ws]) return ws;
        }
        return CastProtocolLogic.DEFAULT_WORKSPACE;
    }

    /**
     * Returns an unmodifiable ascending-sorted list of each non-null view's {@code workspaceId},
     * preserving duplicates/multiplicity so clients can detect peer viewers on the same workspace.
     */
    public static List<Integer> collectSortedWsViewers(List<ClientView> views) {
        if (views == null || views.isEmpty()) return Collections.emptyList();
        List<Integer> out = new ArrayList<>(views.size());
        for (ClientView v : views) {
            if (v != null) {
                out.add(CastProtocolLogic.normalizeWorkspaceId(v.workspaceId));
            }
        }
        if (out.isEmpty()) return Collections.emptyList();
        Collections.sort(out);
        return Collections.unmodifiableList(out);
    }

    /**
     * Cycle-safe (max depth 16) traversal returning an unmodifiable set containing {@code rootWinId}
     * plus all live {@code winId} keys in {@code parentByWinId} whose ancestor chain reaches
     * {@code rootWinId}.
     */
    public static Set<Integer> collectDescendants(int rootWinId, Map<Integer, Integer> parentByWinId) {
        if (rootWinId <= 0) return Collections.emptySet();
        if (parentByWinId == null || parentByWinId.isEmpty()) {
            return Collections.singleton(rootWinId);
        }
        Set<Integer> result = new HashSet<>();
        result.add(rootWinId);
        for (Integer winIdObj : parentByWinId.keySet()) {
            if (winIdObj == null) continue;
            int candidate = winIdObj.intValue();
            if (candidate <= 0 || candidate == rootWinId) continue;
            int cur = candidate;
            Set<Integer> visited = null;
            for (int depth = 0; depth < MAX_PARENT_CHAIN_DEPTH; depth++) {
                Integer parentObj = parentByWinId.get(cur);
                if (parentObj == null) break;
                int pv = parentObj.intValue();
                if (pv <= 0) break;
                if (pv == rootWinId) {
                    result.add(candidate);
                    break;
                }
                if (pv == candidate) break;
                if (visited == null) {
                    visited = new HashSet<>();
                    visited.add(candidate);
                }
                if (!visited.add(pv)) break;
                cur = pv;
            }
        }
        return Collections.unmodifiableSet(result);
    }

    /**
     * Walks {@code parentByWinId} upward (max depth 16, cycle-safe) starting from
     * {@code parentByWinId.get(winId)} and returns the first valid workspace ({@code 1..9})
     * found in {@code assignedWsByWinId}, or {@code 0} if none.
     */
    public static int resolveParentChainWorkspace(int winId,
                                                  Map<Integer, Integer> parentByWinId,
                                                  Map<Integer, Integer> assignedWsByWinId) {
        if (winId <= 0 || parentByWinId == null || parentByWinId.isEmpty()
                || assignedWsByWinId == null || assignedWsByWinId.isEmpty()) {
            return 0;
        }
        int cur = winId;
        Set<Integer> visited = new HashSet<>();
        visited.add(winId);
        for (int depth = 0; depth < MAX_PARENT_CHAIN_DEPTH; depth++) {
            Integer parentObj = parentByWinId.get(cur);
            if (parentObj == null) return 0;
            int parentId = parentObj.intValue();
            if (parentId <= 0 || !visited.add(parentId)) return 0;
            Integer wsObj = assignedWsByWinId.get(parentId);
            if (wsObj != null) {
                int ws = wsObj.intValue();
                if (CastProtocolLogic.isValidWorkspaceId(ws)) return ws;
            }
            cur = parentId;
        }
        return 0;
    }

    /**
     * Case-insensitive normalized token/substring matcher correlating a launched app's
     * {@code appKey}/{@code appName} with a newly mapped window's {@code winAppId}/{@code winTitle}.
     * Strips common reverse-DNS prefixes and {@code .desktop} suffixes; returns {@code false}
     * when window identifiers are empty or normalized hints are shorter than 2 characters.
     */
    public static boolean matchesLaunchHint(String appKey, String appName,
                                            String winAppId, String winTitle) {
        String winIdCore = normalizeClean(extractCoreIdentifier(winAppId));
        String winTitleClean = normalizeClean(winTitle);
        if (winIdCore.isEmpty() && winTitleClean.isEmpty()) return false;

        String keyCore = normalizeClean(extractCoreIdentifier(appKey));
        String nameClean = normalizeClean(appName);
        if (keyCore.length() < 2 && nameClean.length() < 2) return false;

        Set<String> winIdTokens = splitTokens(winIdCore);
        Set<String> winTitleTokens = splitTokens(winTitleClean);
        String winIdCompact = removeSpaces(winIdCore);

        if (keyCore.length() >= 2
                && hintMatchesWindow(keyCore, winIdCore, winIdCompact, winIdTokens, winTitleClean, winTitleTokens)) {
            return true;
        }
        return nameClean.length() >= 2
            && hintMatchesWindow(nameClean, winIdCore, winIdCompact, winIdTokens, winTitleClean, winTitleTokens);
    }

    private static String extractCoreIdentifier(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) return "";
        int slash = s.lastIndexOf('/');
        if (slash >= 0) s = s.substring(slash + 1);
        if (s.endsWith(".desktop")) {
            s = s.substring(0, s.length() - ".desktop".length());
        }
        if (s.isEmpty()) return "";
        if (s.indexOf('.') >= 0) {
            String[] rawParts = s.split("\\.");
            List<String> parts = new ArrayList<>(rawParts.length);
            for (String p : rawParts) {
                if (!p.isEmpty()) parts.add(p);
            }
            if (parts.size() >= 2 && REVERSE_DNS_ROOTS.contains(parts.get(0))) {
                int idx = parts.size() - 1;
                if (idx >= 2 && GENERIC_APP_SUFFIXES.contains(parts.get(idx))
                        && !GENERIC_REVERSE_DNS_VENDORS.contains(parts.get(idx - 1))) {
                    idx--;
                }
                return parts.get(idx);
            }
        }
        return s;
    }

    private static String normalizeClean(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String lower = raw.toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(lower.length());
        boolean prevSpace = true;
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                sb.append(c);
                prevSpace = false;
            } else if (!prevSpace) {
                sb.append(' ');
                prevSpace = true;
            }
        }
        int end = sb.length();
        while (end > 0 && sb.charAt(end - 1) == ' ') end--;
        return end == sb.length() ? sb.toString() : sb.substring(0, end);
    }

    private static String removeSpaces(String clean) {
        if (clean.indexOf(' ') < 0) return clean;
        StringBuilder sb = new StringBuilder(clean.length());
        for (int i = 0; i < clean.length(); i++) {
            char c = clean.charAt(i);
            if (c != ' ') sb.append(c);
        }
        return sb.toString();
    }

    private static boolean isAscii(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) > 0x7f) return false;
        }
        return true;
    }

    private static boolean containsWordSeq(String haystack, String needle) {
        if (haystack.isEmpty() || needle.isEmpty() || needle.length() > haystack.length()) return false;
        int idx = haystack.indexOf(needle);
        while (idx >= 0) {
            boolean leftOk = (idx == 0) || haystack.charAt(idx - 1) == ' ';
            int end = idx + needle.length();
            boolean rightOk = (end == haystack.length()) || haystack.charAt(end) == ' ';
            if (leftOk && rightOk) return true;
            idx = haystack.indexOf(needle, idx + 1);
        }
        return false;
    }

    private static Set<String> splitTokens(String clean) {
        if (clean.isEmpty()) return Collections.emptySet();
        Set<String> tokens = new HashSet<>();
        int start = 0;
        int len = clean.length();
        while (start < len) {
            int sp = clean.indexOf(' ', start);
            int end = sp >= 0 ? sp : len;
            if (end > start) {
                tokens.add(clean.substring(start, end));
            }
            if (sp < 0) break;
            start = sp + 1;
        }
        return tokens;
    }

    private static boolean hintMatchesWindow(String hint, String winIdCore, String winIdCompact,
                                             Set<String> winIdTokens, String winTitleClean,
                                             Set<String> winTitleTokens) {
        String hintCompact = removeSpaces(hint);
        boolean hintNonAscii = !isAscii(hint);
        if (winIdCore.length() >= 2) {
            if (containsWordSeq(winIdCore, hint) || containsWordSeq(hint, winIdCore)) return true;
            if (hintCompact.length() >= 2 && winIdCompact.length() >= 2) {
                if (hintCompact.equals(winIdCompact)) return true;
                int minPrefixLen = (hintNonAscii || !isAscii(winIdCompact)) ? 2 : 3;
                if (hintCompact.length() >= minPrefixLen && winIdCompact.length() >= minPrefixLen
                        && (winIdCompact.startsWith(hintCompact) || hintCompact.startsWith(winIdCompact))) {
                    return true;
                }
            }
        }
        if (winTitleClean.length() >= 2) {
            if (containsWordSeq(winTitleClean, hint)) return true;
            if (hintCompact.length() >= 3 && winTitleTokens.contains(hintCompact)) return true;
            if (hintNonAscii && winTitleClean.contains(hint)) return true;
        }
        Set<String> hintTokens = splitTokens(hint);
        for (String tok : hintTokens) {
            boolean tokNonAscii = !isAscii(tok);
            int minTokLen = tokNonAscii ? 2 : 3;
            if (tok.length() < minTokLen || GENERIC_HINT_STOPWORDS.contains(tok)) continue;
            if (winIdTokens.contains(tok) || winTitleTokens.contains(tok)) return true;
        }
        return false;
    }

    private static List<Integer> selectWorkspaceAnchor(List<WindowSpec> ordered, int workspaceId, int cols) {
        List<WindowSpec> wsWindows = new ArrayList<>();
        for (WindowSpec w : ordered) {
            if (w.workspaceId == workspaceId) {
                wsWindows.add(w);
            }
        }
        if (wsWindows.isEmpty()) return Collections.emptyList();
        int n = wsWindows.size();
        int anchor = n - 1;
        for (int i = 0; i < n; i++) {
            if (wsWindows.get(i).focused) {
                anchor = i;
                break;
            }
        }
        int want = Math.min(Math.max(1, cols), Math.min(MAX_WINDOWS, n));
        int start = (anchor + want <= n) ? anchor : Math.max(0, n - want);
        List<Integer> out = new ArrayList<>(want);
        for (int i = 0; i < want; i++) {
            out.add(wsWindows.get(start + i).winId);
        }
        return Collections.unmodifiableList(out);
    }

    private static boolean allMatchWorkspace(List<WindowSpec> ordered, int workspaceId) {
        for (WindowSpec w : ordered) {
            if (w.workspaceId != workspaceId) return false;
        }
        return true;
    }

    private static boolean hasAnyLiveId(List<Integer> ids, Map<Integer, WindowSpec> liveById) {
        for (int id : ids) {
            if (liveById.containsKey(id)) return true;
        }
        return false;
    }

    private static AtlasLayout withTagsAndViewers(AtlasLayout base, Set<Integer> claimedIds,
                                                  Map<Integer, WindowSpec> liveById,
                                                  List<Integer> wsViewers) {
        List<Tile> tagged = new ArrayList<>(base.tiles.size());
        for (Tile t : base.tiles) {
            WindowSpec w = liveById != null ? liveById.get(t.winId) : null;
            int wsId = w != null ? w.workspaceId : t.workspaceId;
            boolean claimed = claimedIds != null && claimedIds.contains(t.winId);
            tagged.add(new Tile(t.winId, t.streamId, t.x, t.y, t.w, t.h, t.lw, t.lh, t.scale120,
                t.title, t.appId, t.parentWinId, t.focused, t.imeActive, t.ptrLocked, claimed, wsId));
        }
        return new AtlasLayout(base.epoch, base.gutter, base.streamId, base.codec,
            base.canvasW, base.canvasH, base.fps, tagged, wsViewers);
    }

    private static AtlasLayout buildAllCulledLayout(int epoch, List<WindowSpec> ordered,
                                                    Map<Integer, ResizePref> resizePrefs,
                                                    Map<Integer, ClientView> owners,
                                                    Set<Integer> claimedIds,
                                                    List<Integer> wsViewers,
                                                    String codec, int cw, int ch, int fps,
                                                    int refCellW, int refCellH, int defaultScale120,
                                                    boolean respectResizePref) {
        List<Tile> tiles = new ArrayList<>(ordered.size());
        for (WindowSpec w : ordered) {
            boolean claimed = claimedIds != null && claimedIds.contains(w.winId);
            ResizePref pref = respectResizePref && resizePrefs != null ? resizePrefs.get(w.winId) : null;
            ClientView owner = owners != null ? owners.get(w.winId) : null;
            int culledScale120 = (pref != null)
                ? pref.scale120
                : (owner != null ? clampScale120(owner.dpr) : defaultScale120);
            int culledLw;
            int culledLh;
            if (pref != null && pref.lw > 0 && pref.lh > 0) {
                int maxLw = Math.max(1, (int) Math.floor(refCellW * 120.0 / culledScale120));
                int maxLh = Math.max(1, (int) Math.floor(refCellH * 120.0 / culledScale120));
                int minLw = Math.min(MIN_LOGICAL_W, maxLw);
                int minLh = Math.min(MIN_LOGICAL_H, maxLh);
                culledLw = clamp(pref.lw, minLw, maxLw);
                culledLh = clamp(pref.lh, minLh, maxLh);
            } else {
                culledLw = Math.max(1, (int) Math.round(refCellW * 120.0 / culledScale120));
                culledLh = Math.max(1, (int) Math.round(refCellH * 120.0 / culledScale120));
            }
            tiles.add(new Tile(w.winId, 0, 0, 0, 0, 0,
                culledLw, culledLh, culledScale120, w.title, w.appId, w.parentWinId,
                w.focused, w.imeActive, w.ptrLocked, claimed, w.workspaceId));
        }
        return new AtlasLayout(epoch, GUTTER, STREAM_ID_ATLAS, codec, cw, ch, fps, tiles, wsViewers);
    }

    private static AtlasLayout packLegacySubsetWithCulled(int epoch, List<WindowSpec> ordered,
                                                          List<WindowSpec> subset,
                                                          Map<Integer, ResizePref> resizePrefs,
                                                          Set<Integer> claimedIds,
                                                          List<Integer> wsViewers,
                                                          String codec, int baseFps, boolean allow4k,
                                                          int lockedCanvasW, int lockedCanvasH) {
        AtlasLayout packed = pack(epoch, subset, resizePrefs, codec, baseFps, allow4k, lockedCanvasW, lockedCanvasH);
        Map<Integer, Tile> visibleById = new HashMap<>(packed.tiles.size() * 2);
        for (Tile t : packed.tiles) {
            visibleById.put(t.winId, t);
        }
        int refCellW = packed.tiles.isEmpty() ? packed.canvasW : packed.tiles.get(0).w;
        int refCellH = packed.tiles.isEmpty() ? packed.canvasH : packed.tiles.get(0).h;
        int refLw = Math.max(1, (int) Math.round(refCellW * 120.0 / MIN_SCALE120));
        int refLh = Math.max(1, (int) Math.round(refCellH * 120.0 / MIN_SCALE120));
        List<Tile> tiles = new ArrayList<>(ordered.size());
        for (WindowSpec w : ordered) {
            boolean claimed = claimedIds != null && claimedIds.contains(w.winId);
            Tile vis = visibleById.get(w.winId);
            if (vis != null) {
                tiles.add(new Tile(vis.winId, vis.streamId, vis.x, vis.y, vis.w, vis.h,
                    vis.lw, vis.lh, vis.scale120, vis.title, vis.appId, vis.parentWinId,
                    vis.focused, vis.imeActive, vis.ptrLocked, claimed, w.workspaceId));
            } else {
                tiles.add(new Tile(w.winId, 0, 0, 0, 0, 0,
                    refLw, refLh, MIN_SCALE120, w.title, w.appId, w.parentWinId,
                    w.focused, w.imeActive, w.ptrLocked, claimed, w.workspaceId));
            }
        }
        return new AtlasLayout(packed.epoch, packed.gutter, packed.streamId, packed.codec,
            packed.canvasW, packed.canvasH, packed.fps, tiles, wsViewers);
    }

    private static boolean canFallbackToWorkspaceAnchor(ClientView v) {
        if (v == null) return false;
        if (v.isWindowMode()) return !v.visibleReported && v.visibleWinIds.isEmpty();
        return !v.visibleReported || !v.visibleWinIds.isEmpty();
    }

    /**
     * Selects up to {@link #MAX_WINDOWS} visible window IDs from the union of all online client
     * views ordered by {@code lastInteractSeq} descending (stable tie-break on original list order).
     * When no view lists a live window: explicit empty workspaces ({@code visibleReported && visibleWinIds.isEmpty()})
     * and {@code mode="window"} views with closed targets stay empty; unreported views and
     * {@code workspace}-mode views whose previously visible window(s) all closed fall back to
     * anchoring within their workspace.
     */
    public static List<Integer> selectFanOutVisibleIds(List<WindowSpec> available, List<ClientView> views) {
        Map<Integer, WindowSpec> liveById = new HashMap<>();
        List<WindowSpec> ordered = dedupeLiveWindows(available, liveById, MAX_STREAM_WINDOWS);
        if (ordered.isEmpty()) return Collections.emptyList();
        List<ClientView> sorted = sortViewsByMru(views);
        return selectFanOutVisibleIdsSorted(ordered, liveById, sorted);
    }

    private static List<Integer> selectFanOutVisibleIdsSorted(List<WindowSpec> ordered,
                                                              Map<Integer, WindowSpec> liveById,
                                                              List<ClientView> sortedViews) {
        List<Integer> out = new ArrayList<>(MAX_WINDOWS);
        Set<Integer> seen = new HashSet<>();
        for (ClientView v : sortedViews) {
            for (int id : v.visibleWinIds) {
                if (liveById.containsKey(id) && seen.add(id)) {
                    out.add(id);
                    if (out.size() >= MAX_WINDOWS) {
                        return Collections.unmodifiableList(out);
                    }
                }
            }
        }
        if (!out.isEmpty()) return Collections.unmodifiableList(out);

        for (ClientView v : sortedViews) {
            if (!canFallbackToWorkspaceAnchor(v)) continue;
            List<Integer> anchorIds = selectWorkspaceAnchor(ordered, v.workspaceId, v.cols);
            if (!anchorIds.isEmpty()) {
                return anchorIds;
            }
        }
        return Collections.emptyList();
    }

    /**
     * Maps each live window ID explicitly listed in any view's {@code visibleWinIds} to its master
     * (highest-{@code lastInteractSeq}, stable tie-break) {@link ClientView}.
     */
    public static Map<Integer, ClientView> resolveWindowOwners(List<WindowSpec> available,
                                                               List<ClientView> views) {
        Map<Integer, WindowSpec> liveById = new HashMap<>();
        dedupeLiveWindows(available, liveById, MAX_STREAM_WINDOWS);
        if (liveById.isEmpty()) return Collections.emptyMap();
        List<ClientView> sorted = sortViewsByMru(views);
        return resolveWindowOwnersSorted(liveById, sorted);
    }

    private static Map<Integer, ClientView> resolveWindowOwnersSorted(Map<Integer, WindowSpec> liveById,
                                                                      List<ClientView> sortedViews) {
        if (sortedViews.isEmpty() || liveById.isEmpty()) return Collections.emptyMap();
        Map<Integer, ClientView> owners = new HashMap<>();
        for (ClientView v : sortedViews) {
            for (int id : v.visibleWinIds) {
                if (liveById.containsKey(id) && !owners.containsKey(id)) {
                    owners.put(id, v);
                }
            }
        }
        return owners.isEmpty() ? Collections.emptyMap() : Collections.unmodifiableMap(owners);
    }

    /**
     * Returns the set of live window IDs claimed by at least one online {@code mode="window"} view.
     */
    public static Set<Integer> computeClaimedWinIds(List<WindowSpec> available, List<ClientView> views) {
        Map<Integer, WindowSpec> liveById = new HashMap<>();
        dedupeLiveWindows(available, liveById, MAX_STREAM_WINDOWS);
        return computeClaimedWinIdsMap(liveById, views);
    }

    private static Set<Integer> computeClaimedWinIdsMap(Map<Integer, WindowSpec> liveById,
                                                        List<ClientView> views) {
        if (liveById.isEmpty() || views == null || views.isEmpty()) return Collections.emptySet();
        Set<Integer> claimed = new HashSet<>();
        for (ClientView v : views) {
            if (v != null && v.isWindowMode()) {
                for (int id : v.visibleWinIds) {
                    if (liveById.containsKey(id)) claimed.add(id);
                }
            }
        }
        return claimed.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(claimed);
    }

    /**
     * Arbitration guard preventing multi-client resize ping-pong loops (Ruling 4):
     * returns {@code true} iff {@code clientId} matches the highest-{@code lastInteractSeq} view
     * requesting {@code winId} (or {@code views} has &le;1 view, or no view lists {@code winId}
     * and {@code clientId} is the highest-{@code lastInteractSeq} view).
     */
    public static boolean isResizeOwner(String clientId, int winId, List<ClientView> views) {
        if (winId <= 0) return false;
        List<ClientView> sorted = sortViewsByMru(views);
        if (sorted.size() <= 1) return true;
        if (clientId == null) return false;
        for (ClientView v : sorted) {
            if (v.visibleWinIds.contains(winId)) {
                return clientId.equals(v.clientId);
            }
        }
        return clientId.equals(sorted.get(0).clientId);
    }

    /** Multi-browser fan-out packer (convenience overload without locked encoder canvas). */
    public static AtlasLayout packFanOut(int epoch, List<WindowSpec> windows,
                                         Map<Integer, ResizePref> resizePrefs,
                                         List<ClientView> views, EncoderCaps caps,
                                         String codec, int baseFps, boolean allow4k) {
        return packFanOut(epoch, windows, resizePrefs, views, caps, codec, baseFps, allow4k, 0, 0);
    }

    /**
     * Multi-browser 1-to-N fan-out packer:
     * <ul>
     *   <li>{@code N == 0}: delegates to {@link #pack}.</li>
     *   <li>{@code N == 1}: delegates to {@link #packViewport} (or {@link #pack} when viewport is
     *       unspecified) for pixel-identical v1.1 behavior, then tags {@code claimed} flags.</li>
     *   <li>{@code N >= 2}: packs up to 4 MRU visible union windows into an adaptive canvas
     *       ({@code |V| == 1}) or fixed {@code 2x1}/{@code 2x2} atlas ({@code |V| >= 2}) with
     *       4K 30 fps thermal wall guardrail for {@code |V| >= 3}, preserving offscreen windows
     *       as culled ({@code streamId=0}) tiles up to {@link #MAX_STREAM_WINDOWS}.</li>
     * </ul>
     */
    public static AtlasLayout packFanOut(int epoch, List<WindowSpec> windows,
                                         Map<Integer, ResizePref> resizePrefs,
                                         List<ClientView> views, EncoderCaps caps,
                                         String codec, int baseFps, boolean allow4k,
                                         int lockedCanvasW, int lockedCanvasH) {
        List<ClientView> sortedViews = sortViewsByMru(views);
        if (sortedViews.isEmpty()) {
            return pack(epoch, windows, resizePrefs, codec, baseFps, allow4k, lockedCanvasW, lockedCanvasH);
        }
        List<Integer> wsViewers = collectSortedWsViewers(sortedViews);
        if (sortedViews.size() == 1) {
            ClientView single = sortedViews.get(0);
            boolean hasVp = single.vw > 0 && single.vh > 0;
            Map<Integer, WindowSpec> liveById = new HashMap<>();
            List<WindowSpec> ordered = dedupeLiveWindows(windows, liveById, MAX_STREAM_WINDOWS);
            if (ordered.isEmpty()) {
                AtlasLayout emptyBase = hasVp
                    ? packViewport(epoch, windows, resizePrefs, single.toViewportSpec(), caps,
                        codec, baseFps, allow4k, lockedCanvasW, lockedCanvasH)
                    : pack(epoch, windows, resizePrefs, codec, baseFps, allow4k, lockedCanvasW, lockedCanvasH);
                return new AtlasLayout(emptyBase.epoch, emptyBase.gutter, emptyBase.streamId,
                    emptyBase.codec, emptyBase.canvasW, emptyBase.canvasH, emptyBase.fps,
                    emptyBase.tiles, wsViewers);
            }

            Set<Integer> claimedIds = computeClaimedWinIdsMap(liveById, sortedViews);
            int effFps = baseFps > 0 ? baseFps : DEFAULT_FPS;
            boolean emitAllCulled = false;
            AtlasLayout base = null;

            if (!single.visibleWinIds.isEmpty() && hasAnyLiveId(single.visibleWinIds, liveById)) {
                if (hasVp) {
                    base = packViewport(epoch, windows, resizePrefs, single.toViewportSpec(), caps,
                        codec, baseFps, allow4k, lockedCanvasW, lockedCanvasH);
                } else if (single.visibleReported) {
                    List<WindowSpec> visSubset = new ArrayList<>();
                    for (int id : single.visibleWinIds) {
                        WindowSpec w = liveById.get(id);
                        if (w != null) {
                            visSubset.add(w);
                            if (visSubset.size() >= MAX_WINDOWS) break;
                        }
                    }
                    return packLegacySubsetWithCulled(epoch, ordered, visSubset, resizePrefs,
                        claimedIds, wsViewers, codec, baseFps, allow4k, lockedCanvasW, lockedCanvasH);
                } else {
                    base = pack(epoch, windows, resizePrefs, codec, baseFps, allow4k, lockedCanvasW, lockedCanvasH);
                }
            } else if (!canFallbackToWorkspaceAnchor(single)) {
                emitAllCulled = true;
            } else {
                List<Integer> wsAnchor = selectWorkspaceAnchor(ordered, single.workspaceId, single.cols);
                if (wsAnchor.isEmpty()) {
                    emitAllCulled = true;
                } else if (allMatchWorkspace(ordered, single.workspaceId)) {
                    base = hasVp
                        ? packViewport(epoch, windows, resizePrefs, single.toViewportSpec(), caps,
                            codec, baseFps, allow4k, lockedCanvasW, lockedCanvasH)
                        : pack(epoch, windows, resizePrefs, codec, baseFps, allow4k, lockedCanvasW, lockedCanvasH);
                } else if (hasVp) {
                    ViewportSpec seededVp = new ViewportSpec(
                        single.vw, single.vh, single.dpr, single.cols, wsAnchor);
                    base = packViewport(epoch, windows, resizePrefs, seededVp, caps,
                        codec, baseFps, allow4k, lockedCanvasW, lockedCanvasH);
                } else {
                    List<WindowSpec> wsSubset = new ArrayList<>();
                    for (WindowSpec w : ordered) {
                        if (w.workspaceId == single.workspaceId) wsSubset.add(w);
                    }
                    return packLegacySubsetWithCulled(epoch, ordered, wsSubset, resizePrefs,
                        claimedIds, wsViewers, codec, baseFps, allow4k, lockedCanvasW, lockedCanvasH);
                }
            }

            if (emitAllCulled) {
                int cw;
                int ch;
                int refCellW;
                int refCellH;
                int refScale120;
                if (hasVp) {
                    CanvasChoice target = computeAdaptiveCanvas(
                        single.vw, single.vh, single.dpr, allow4k, caps);
                    if (lockedCanvasW > 0 && lockedCanvasH > 0) {
                        cw = lockedCanvasW;
                        ch = lockedCanvasH;
                    } else {
                        cw = target.canvasW;
                        ch = target.canvasH;
                    }
                    int availW = Math.min(target.canvasW, cw);
                    int availH = Math.min(target.canvasH, ch);
                    int[][] colCells = computeViewportCells(single.cols, availW, availH);
                    refCellW = colCells[0][2];
                    refCellH = colCells[0][3];
                    refScale120 = target.scale120;
                } else {
                    int[] sz = (lockedCanvasW > 0 && lockedCanvasH > 0)
                        ? new int[]{lockedCanvasW, lockedCanvasH}
                        : canvasSizeForCount(0, allow4k);
                    cw = sz[0];
                    ch = sz[1];
                    refCellW = cw;
                    refCellH = ch;
                    refScale120 = MIN_SCALE120;
                }
                return buildAllCulledLayout(epoch, ordered, resizePrefs, null, claimedIds, wsViewers,
                    codec, cw, ch, effFps, refCellW, refCellH, refScale120, false);
            }

            return withTagsAndViewers(base, claimedIds, liveById, wsViewers);
        }

        /* N >= 2 */
        Map<Integer, WindowSpec> liveById = new HashMap<>();
        List<WindowSpec> ordered = dedupeLiveWindows(windows, liveById, MAX_STREAM_WINDOWS);
        ClientView topView = sortedViews.get(0);
        if (ordered.isEmpty()) {
            FanOutCanvasChoice idle = computeFanOutCanvas(sortedViews.size(), 0, topView, allow4k, baseFps, caps);
            int cw = (lockedCanvasW > 0 && lockedCanvasH > 0) ? lockedCanvasW : idle.canvasW;
            int ch = (lockedCanvasW > 0 && lockedCanvasH > 0) ? lockedCanvasH : idle.canvasH;
            return new AtlasLayout(epoch, GUTTER, STREAM_ID_ATLAS, codec, cw, ch, idle.fps,
                Collections.emptyList(), wsViewers);
        }

        List<Integer> mruVisibleIds = selectFanOutVisibleIdsSorted(ordered, liveById, sortedViews);
        Map<Integer, ClientView> owners = resolveWindowOwnersSorted(liveById, sortedViews);
        Set<Integer> claimedIds = computeClaimedWinIdsMap(liveById, sortedViews);

        if (mruVisibleIds.isEmpty()) {
            FanOutCanvasChoice idle = computeFanOutCanvas(sortedViews.size(), 0, topView, allow4k, baseFps, caps);
            int cw = (lockedCanvasW > 0 && lockedCanvasH > 0) ? lockedCanvasW : idle.canvasW;
            int ch = (lockedCanvasW > 0 && lockedCanvasH > 0) ? lockedCanvasH : idle.canvasH;
            int refScale120 = topView != null ? clampScale120(topView.dpr) : idle.scale120;
            return buildAllCulledLayout(epoch, ordered, resizePrefs, owners, claimedIds, wsViewers,
                codec, cw, ch, idle.fps, cw, ch, refScale120, true);
        }

        ClientView masterView = topView;
        if (mruVisibleIds.size() == 1) {
            ClientView winOwner = owners.get(mruVisibleIds.get(0));
            if (winOwner != null) masterView = winOwner;
        }
        FanOutCanvasChoice choice = computeFanOutCanvas(
            sortedViews.size(), mruVisibleIds.size(), masterView, allow4k, baseFps, caps);
        int cw;
        int ch;
        int availW;
        int availH;
        if (lockedCanvasW > 0 && lockedCanvasH > 0) {
            cw = lockedCanvasW;
            ch = lockedCanvasH;
            if (choice.fixedAtlas) {
                availW = cw;
                availH = ch;
            } else {
                availW = Math.min(choice.canvasW, cw);
                availH = Math.min(choice.canvasH, ch);
            }
        } else {
            cw = choice.canvasW;
            ch = choice.canvasH;
            availW = cw;
            availH = ch;
        }

        /* Assign atlas cells in stable slot order so clicking between active windows does not swap quadrants */
        Set<Integer> visibleSet = new HashSet<>(mruVisibleIds);
        List<Integer> cellWinIds = new ArrayList<>(mruVisibleIds.size());
        for (WindowSpec w : ordered) {
            if (visibleSet.contains(w.winId)) cellWinIds.add(w.winId);
        }
        int[][] visibleCells = computeCells(cellWinIds.size(), availW, availH);
        Map<Integer, int[]> cellByWinId = new HashMap<>(cellWinIds.size() * 2);
        for (int i = 0; i < cellWinIds.size(); i++) {
            cellByWinId.put(cellWinIds.get(i), visibleCells[i]);
        }
        int refCellW = visibleCells[0][2];
        int refCellH = visibleCells[0][3];

        List<Tile> tiles = new ArrayList<>(ordered.size());
        for (WindowSpec w : ordered) {
            boolean claimed = claimedIds.contains(w.winId);
            int[] cell = cellByWinId.get(w.winId);
            ClientView owner = owners.get(w.winId);
            ResizePref pref = resizePrefs != null ? resizePrefs.get(w.winId) : null;
            if (cell != null) {
                int cx = cell[0];
                int cy = cell[1];
                int cellW = cell[2];
                int cellH = cell[3];
                int defaultScale120 = (cellWinIds.size() == 1)
                    ? choice.scale120
                    : (owner != null ? clampScale120(owner.dpr) : choice.scale120);
                int scale120;
                int tileW;
                int tileH;
                int lw;
                int lh;
                if (pref != null && pref.lw > 0 && pref.lh > 0) {
                    scale120 = pref.scale120;
                    int maxLw = Math.max(1, (int) Math.floor(cellW * 120.0 / scale120));
                    int maxLh = Math.max(1, (int) Math.floor(cellH * 120.0 / scale120));
                    int minLw = Math.min(MIN_LOGICAL_W, maxLw);
                    int minLh = Math.min(MIN_LOGICAL_H, maxLh);
                    int clampedLw = clamp(pref.lw, minLw, maxLw);
                    int clampedLh = clamp(pref.lh, minLh, maxLh);
                    tileW = clamp(alignEven((int) Math.round(clampedLw * scale120 / 120.0)), 2, cellW);
                    tileH = clamp(alignEven((int) Math.round(clampedLh * scale120 / 120.0)), 2, cellH);
                    lw = Math.max(1, (int) Math.round(tileW * 120.0 / scale120));
                    lh = Math.max(1, (int) Math.round(tileH * 120.0 / scale120));
                } else {
                    scale120 = (pref != null) ? pref.scale120 : defaultScale120;
                    tileW = cellW;
                    tileH = cellH;
                    lw = Math.max(1, (int) Math.round(cellW * 120.0 / scale120));
                    lh = Math.max(1, (int) Math.round(cellH * 120.0 / scale120));
                }
                tiles.add(new Tile(w.winId, STREAM_ID_ATLAS, cx, cy, tileW, tileH,
                    lw, lh, scale120, w.title, w.appId, w.parentWinId,
                    w.focused, w.imeActive, w.ptrLocked, claimed, w.workspaceId));
            } else {
                int culledScale120 = (pref != null)
                    ? pref.scale120
                    : (owner != null ? clampScale120(owner.dpr) : choice.scale120);
                int culledLw;
                int culledLh;
                if (pref != null && pref.lw > 0 && pref.lh > 0) {
                    int maxLw = Math.max(1, (int) Math.floor(refCellW * 120.0 / culledScale120));
                    int maxLh = Math.max(1, (int) Math.floor(refCellH * 120.0 / culledScale120));
                    int minLw = Math.min(MIN_LOGICAL_W, maxLw);
                    int minLh = Math.min(MIN_LOGICAL_H, maxLh);
                    culledLw = clamp(pref.lw, minLw, maxLw);
                    culledLh = clamp(pref.lh, minLh, maxLh);
                } else {
                    culledLw = Math.max(1, (int) Math.round(refCellW * 120.0 / culledScale120));
                    culledLh = Math.max(1, (int) Math.round(refCellH * 120.0 / culledScale120));
                }
                tiles.add(new Tile(w.winId, 0, 0, 0, 0, 0,
                    culledLw, culledLh, culledScale120, w.title, w.appId, w.parentWinId,
                    w.focused, w.imeActive, w.ptrLocked, claimed, w.workspaceId));
            }
        }
        return new AtlasLayout(epoch, GUTTER, STREAM_ID_ATLAS, codec, cw, ch, choice.fps, tiles, wsViewers);
    }

    private static List<Integer> selectVisibleWinIds(List<WindowSpec> ordered,
                                                     Map<Integer, WindowSpec> liveById,
                                                     ViewportSpec viewport) {
        List<Integer> out = new ArrayList<>(MAX_WINDOWS);
        if (!viewport.visibleWinIds.isEmpty()) {
            for (int id : viewport.visibleWinIds) {
                if (liveById.containsKey(id)) {
                    out.add(id);
                    if (out.size() >= MAX_WINDOWS) break;
                }
            }
            if (!out.isEmpty()) return out;
        }
        int n = ordered.size();
        int anchor = n - 1;
        for (int i = 0; i < n; i++) {
            if (ordered.get(i).focused) {
                anchor = i;
                break;
            }
        }
        int want = Math.min(viewport.cols, n);
        int start = (anchor + want <= n) ? anchor : Math.max(0, n - want);
        for (int i = 0; i < want; i++) {
            out.add(ordered.get(start + i).winId);
        }
        return out;
    }

    private static int[][] computeViewportCells(int count, int availW, int availH) {
        if (count <= 1) {
            return new int[][]{{0, 0, availW, availH}};
        }
        if (count == 2) {
            if ((long) availW * 10L >= (long) availH * 11L) {
                int cellW = alignTile((availW - GUTTER) / 2, availW);
                int x1 = cellW + GUTTER;
                return new int[][]{
                    {0, 0, cellW, availH},
                    {x1, 0, cellW, availH}
                };
            }
            int cellH = alignTile((availH - GUTTER) / 2, availH);
            int y1 = cellH + GUTTER;
            return new int[][]{
                {0, 0, availW, cellH},
                {0, y1, availW, cellH}
            };
        }
        int cellW = alignTile((availW - GUTTER) / 2, availW);
        int x1 = cellW + GUTTER;
        int cellH = alignTile((availH - GUTTER) / 2, availH);
        int y1 = cellH + GUTTER;
        int[][] grid = new int[][]{
            {0, 0, cellW, cellH},
            {x1, 0, cellW, cellH},
            {0, y1, cellW, cellH},
            {x1, y1, cellW, cellH}
        };
        if (count == 3) {
            return new int[][]{grid[0], grid[1], grid[2]};
        }
        return grid;
    }

    private static int[][] computeCells(int count, int cw, int ch) {
        if (count == 1) {
            return new int[][]{{0, 0, cw, ch}};
        }
        int cellW = align16((cw - GUTTER) / 2);
        int x1 = cellW + GUTTER;
        if (count == 2) {
            return new int[][]{
                {0, 0, cellW, ch},
                {x1, 0, cellW, ch}
            };
        }
        int cellH = align16((ch - GUTTER) / 2);
        int y1 = cellH + GUTTER;
        int[][] grid = new int[][]{
            {0, 0, cellW, cellH},
            {x1, 0, cellW, cellH},
            {0, y1, cellW, cellH},
            {x1, y1, cellW, cellH}
        };
        if (count == 3) {
            return new int[][]{grid[0], grid[1], grid[2]};
        }
        return grid;
    }

    /** Stateful planner preserving stable slot ordering, per-window resize prefs, and monotonic epochs. */
    public static final class Planner {
        private int epoch = 0;
        private final List<Integer> slotOrder = new ArrayList<>(MAX_WINDOWS);
        private final Map<Integer, ResizePref> resizePrefs = new HashMap<>();
        private EncoderCaps encoderCaps = EncoderCaps.DEFAULT_CAPS;
        private ViewportSpec viewport;
        private AtlasLayout current;

        public int currentEpoch() {
            return epoch;
        }

        public AtlasLayout currentLayout() {
            return current;
        }

        public void setEncoderCaps(EncoderCaps caps) {
            this.encoderCaps = (caps != null) ? caps : EncoderCaps.DEFAULT_CAPS;
        }

        public void setViewport(ViewportSpec vp) {
            this.viewport = vp;
        }

        public void clearViewport() {
            this.viewport = null;
        }

        public ViewportSpec getViewport() {
            return viewport;
        }

        public boolean hasViewport() {
            return viewport != null && viewport.vw > 0 && viewport.vh > 0;
        }

        public void setResizeRequest(int winId, int reqLw, int reqLh, double reqScale) {
            if (winId <= 0) return;
            int s120 = reqScale > 0.0 ? clampScale120(reqScale)
                : (resizePrefs.containsKey(winId) ? resizePrefs.get(winId).scale120 : MIN_SCALE120);
            int lw = reqLw > 0 ? reqLw : (resizePrefs.containsKey(winId) ? resizePrefs.get(winId).lw : 0);
            int lh = reqLh > 0 ? reqLh : (resizePrefs.containsKey(winId) ? resizePrefs.get(winId).lh : 0);
            resizePrefs.put(winId, new ResizePref(lw, lh, s120));
        }

        public void clearResizeRequest(int winId) {
            resizePrefs.remove(winId);
        }

        public void reset() {
            slotOrder.clear();
            resizePrefs.clear();
            viewport = null;
            current = null;
        }

        /** Clears only the current layout snapshot while preserving viewport, encoder caps, and slots. */
        public void resetLayoutOnly() {
            current = null;
        }

        /** Always computes a layout and increments epoch monotonically. */
        public AtlasLayout computeNext(List<WindowSpec> available, String codec, int fps, boolean allow4k) {
            List<WindowSpec> ordered = selectOrdered(available);
            AtlasLayout next = hasViewport()
                ? packViewport(++epoch, ordered, resizePrefs, viewport, encoderCaps, codec, fps, allow4k, 0, 0)
                : pack(++epoch, ordered, resizePrefs, codec, fps, allow4k);
            current = next;
            return next;
        }

        /**
         * Reconciles active windows against the current layout. Bumps {@code epoch} ONLY when
         * canvas dimensions, active window set/order, or tile geometry actually changed (or on first call).
         * Returns the active {@link AtlasLayout} (compare {@code next.epoch != prevEpoch} to detect layout change).
         */
        public AtlasLayout reconcile(List<WindowSpec> available, String codec, int fps, boolean allow4k) {
            return reconcile(available, codec, fps, allow4k, 0, 0);
        }

        /**
         * Mode 3 viewport-aware reconcile supporting an optional locked constant canvas
         * {@code (lockedCanvasW, lockedCanvasH)} during drag/fast-shrink without encoder reopen.
         */
        public AtlasLayout reconcile(List<WindowSpec> available, String codec, int fps, boolean allow4k,
                                     int lockedCanvasW, int lockedCanvasH) {
            List<WindowSpec> ordered = selectOrdered(available);
            int probeEpoch = current != null ? current.epoch : 1;
            AtlasLayout candidate = hasViewport()
                ? packViewport(probeEpoch, ordered, resizePrefs, viewport, encoderCaps, codec, fps, allow4k,
                    lockedCanvasW, lockedCanvasH)
                : pack(probeEpoch, ordered, resizePrefs, codec, fps, allow4k, lockedCanvasW, lockedCanvasH);
            if (current == null || !candidate.sameGeometry(current)) {
                int nextEpoch = ++epoch;
                AtlasLayout bumped = (nextEpoch == candidate.epoch)
                    ? candidate
                    : new AtlasLayout(nextEpoch, candidate.gutter, candidate.streamId,
                        candidate.codec, candidate.canvasW, candidate.canvasH, candidate.fps,
                        candidate.tiles, candidate.wsViewers);
                current = bumped;
                return bumped;
            }
            /* Geometry unchanged: keep epoch, refresh metadata snapshot */
            current = candidate;
            return candidate;
        }

        /** Multi-browser fan-out reconcile (convenience overload without locked encoder canvas). */
        public AtlasLayout reconcileFanOut(List<WindowSpec> available, List<ClientView> views,
                                           String codec, int baseFps, boolean allow4k) {
            return reconcileFanOut(available, views, codec, baseFps, allow4k, 0, 0);
        }

        /**
         * Multi-browser 1-to-N fan-out reconcile: bumps {@code epoch} when canvas, tile geometry,
         * any tile's {@code claimed} flag, or workspace state ({@code wsViewers} or tile
         * {@code workspaceId}) changes (or on first call), while preserving stable slot ordering
         * up to {@link #MAX_STREAM_WINDOWS}.
         */
        public AtlasLayout reconcileFanOut(List<WindowSpec> available, List<ClientView> views,
                                           String codec, int baseFps, boolean allow4k,
                                           int lockedCanvasW, int lockedCanvasH) {
            List<ClientView> activeViews = sortViewsByMru(views);
            boolean useStreamCap = activeViews.size() >= 2 || hasViewport();
            if (!useStreamCap) {
                for (ClientView v : activeViews) {
                    if ((v.vw > 0 && v.vh > 0) || v.visibleReported
                            || v.workspaceId != CastProtocolLogic.DEFAULT_WORKSPACE) {
                        useStreamCap = true;
                        break;
                    }
                }
            }
            int cap = useStreamCap ? MAX_STREAM_WINDOWS : MAX_WINDOWS;
            List<WindowSpec> ordered = selectOrdered(available, cap);
            int probeEpoch = current != null ? current.epoch : 1;
            AtlasLayout candidate = packFanOut(probeEpoch, ordered, resizePrefs, activeViews,
                encoderCaps, codec, baseFps, allow4k, lockedCanvasW, lockedCanvasH);
            if (current == null || !candidate.sameGeometry(current)
                    || !candidate.sameClaimedState(current)
                    || !candidate.sameWorkspaceState(current)) {
                int nextEpoch = ++epoch;
                AtlasLayout bumped = (nextEpoch == candidate.epoch)
                    ? candidate
                    : new AtlasLayout(nextEpoch, candidate.gutter, candidate.streamId,
                        candidate.codec, candidate.canvasW, candidate.canvasH, candidate.fps,
                        candidate.tiles, candidate.wsViewers);
                current = bumped;
                return bumped;
            }
            /* Geometry, claimed & workspace state unchanged: keep epoch, refresh metadata snapshot */
            current = candidate;
            return candidate;
        }

        private List<WindowSpec> selectOrdered(List<WindowSpec> available) {
            return selectOrdered(available, hasViewport() ? MAX_STREAM_WINDOWS : MAX_WINDOWS);
        }

        private List<WindowSpec> selectOrdered(List<WindowSpec> available, int cap) {
            Map<Integer, WindowSpec> byId = new HashMap<>();
            List<WindowSpec> input = new ArrayList<>();
            if (available != null) {
                for (WindowSpec w : available) {
                    if (w != null && w.winId > 0 && !byId.containsKey(w.winId)) {
                        byId.put(w.winId, w);
                        input.add(w);
                    }
                }
            }
            /* Prune closed windows from slotOrder and resizePrefs */
            Set<Integer> liveIds = byId.keySet();
            slotOrder.removeIf(id -> !liveIds.contains(id));
            resizePrefs.keySet().removeIf(id -> !liveIds.contains(id));

            while (slotOrder.size() > cap) {
                slotOrder.remove(slotOrder.size() - 1);
            }
            Set<Integer> chosen = new HashSet<>(slotOrder);
            for (WindowSpec w : input) {
                if (slotOrder.size() >= cap) break;
                if (chosen.add(w.winId)) slotOrder.add(w.winId);
            }
            List<WindowSpec> ordered = new ArrayList<>(slotOrder.size());
            for (int id : slotOrder) {
                WindowSpec w = byId.get(id);
                if (w != null) ordered.add(w);
            }
            return ordered;
        }
    }

    private static int align64(int v) {
        return v & ~63;
    }

    private static int align16(int v) {
        return Math.max(16, v & ~15);
    }

    private static int alignTile(int v, int totalDim) {
        if (v <= 0) return 16;
        if (totalDim >= 768) {
            int a64 = align64(v);
            if (a64 >= 64) return a64;
        }
        return align16(v);
    }

    private static int alignDown(int v, int step) {
        if (v <= 0) return 0;
        return (v / step) * step;
    }

    private static int alignUp(int v, int step) {
        if (v <= 0) return step;
        return ((v + step - 1) / step) * step;
    }

    private static int alignEven(int v) {
        return Math.max(2, v & ~1);
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
