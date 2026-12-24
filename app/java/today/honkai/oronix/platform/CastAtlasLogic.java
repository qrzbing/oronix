package today.honkai.oronix.platform;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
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

        public WindowSpec(int winId, String title, String appId, int parentWinId,
                          boolean focused, boolean imeActive) {
            this(winId, title, appId, parentWinId, focused, imeActive, false);
        }

        public WindowSpec(int winId, String title, String appId, int parentWinId,
                          boolean focused, boolean imeActive, boolean ptrLocked) {
            this.winId = winId;
            this.title = title != null ? title : "";
            this.appId = appId != null ? appId : "";
            this.parentWinId = Math.max(0, parentWinId);
            this.focused = focused;
            this.imeActive = imeActive;
            this.ptrLocked = ptrLocked;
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

        public Tile(int winId, int streamId, int x, int y, int w, int h,
                    int lw, int lh, int scale120,
                    String title, String appId, int parentWinId,
                    boolean focused, boolean imeActive) {
            this(winId, streamId, x, y, w, h, lw, lh, scale120,
                title, appId, parentWinId, focused, imeActive, false);
        }

        public Tile(int winId, int streamId, int x, int y, int w, int h,
                    int lw, int lh, int scale120,
                    String title, String appId, int parentWinId,
                    boolean focused, boolean imeActive, boolean ptrLocked) {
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

        public AtlasLayout(int epoch, int gutter, int streamId, String codec,
                           int canvasW, int canvasH, int fps, List<Tile> tiles) {
            this.epoch = epoch;
            this.gutter = gutter;
            this.streamId = streamId;
            this.codec = codec != null ? codec : CastProtocolLogic.CODEC_H264;
            this.canvasW = canvasW;
            this.canvasH = canvasH;
            this.fps = fps;
            this.tiles = tiles != null ? Collections.unmodifiableList(new ArrayList<>(tiles))
                : Collections.emptyList();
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
                lw, lh, scale120, w.title, w.appId, w.parentWinId, w.focused, w.imeActive, w.ptrLocked));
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
                    lw, lh, scale120, w.title, w.appId, w.parentWinId, w.focused, w.imeActive, w.ptrLocked));
            } else {
                tiles.add(new Tile(w.winId, 0, 0, 0, 0, 0,
                    colLw, colLh, target.scale120, w.title, w.appId, w.parentWinId, w.focused, w.imeActive, w.ptrLocked));
            }
        }
        return new AtlasLayout(epoch, GUTTER, STREAM_ID_ATLAS, codec, cw, ch, effFps, tiles);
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
                        candidate.codec, candidate.canvasW, candidate.canvasH, candidate.fps, candidate.tiles);
                current = bumped;
                return bumped;
            }
            /* Geometry unchanged: keep epoch, refresh metadata snapshot */
            current = candidate;
            return candidate;
        }

        private List<WindowSpec> selectOrdered(List<WindowSpec> available) {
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

            int cap = hasViewport() ? MAX_STREAM_WINDOWS : MAX_WINDOWS;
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
