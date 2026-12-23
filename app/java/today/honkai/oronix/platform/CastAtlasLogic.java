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
    public static final int STREAM_ID_ATLAS = 1;
    public static final int GUTTER = 64;
    public static final int CANVAS_1080P_W = 1920;
    public static final int CANVAS_1080P_H = 1080;
    public static final int CANVAS_1440P_W = 2560;
    public static final int CANVAS_1440P_H = 1440;
    public static final int CANVAS_4K_W = 3840;
    public static final int CANVAS_4K_H = 2160;
    public static final int DEFAULT_FPS = 60;
    public static final long RESIZE_DEBOUNCE_MS = 200L;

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
        long px = (long) canvasW * (long) canvasH;
        if (px >= 3840L * 2160L) return hevc ? 20_000_000 : 28_000_000;
        if (px >= 2560L * 1440L) return hevc ? 12_000_000 : 18_000_000;
        return hevc ? 8_000_000 : 12_000_000;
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

        public WindowSpec(int winId, String title, String appId, int parentWinId,
                          boolean focused, boolean imeActive) {
            this.winId = winId;
            this.title = title != null ? title : "";
            this.appId = appId != null ? appId : "";
            this.parentWinId = Math.max(0, parentWinId);
            this.focused = focused;
            this.imeActive = imeActive;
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

        public Tile(int winId, int streamId, int x, int y, int w, int h,
                    int lw, int lh, int scale120,
                    String title, String appId, int parentWinId,
                    boolean focused, boolean imeActive) {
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

        public boolean sameCanvas(AtlasLayout other) {
            return other != null && canvasW == other.canvasW && canvasH == other.canvasH
                && fps == other.fps && codec.equals(other.codec);
        }

        public boolean sameGeometry(AtlasLayout other) {
            if (!sameCanvas(other) || tiles.size() != other.tiles.size()) return false;
            for (int i = 0; i < tiles.size(); i++) {
                Tile a = tiles.get(i);
                Tile b = other.tiles.get(i);
                if (a.winId != b.winId || a.x != b.x || a.y != b.y || a.w != b.w || a.h != b.h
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
        int n = windows == null ? 0 : Math.min(windows.size(), MAX_WINDOWS);
        int[] canvas = canvasSizeForCount(n, allow4k);
        int cw = canvas[0];
        int ch = canvas[1];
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
                lw, lh, scale120, w.title, w.appId, w.parentWinId, w.focused, w.imeActive));
        }
        return new AtlasLayout(epoch, GUTTER, STREAM_ID_ATLAS, codec, cw, ch, effFps, tiles);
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
        private AtlasLayout current;

        public int currentEpoch() {
            return epoch;
        }

        public AtlasLayout currentLayout() {
            return current;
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
            current = null;
        }

        /** Always computes a layout and increments epoch monotonically. */
        public AtlasLayout computeNext(List<WindowSpec> available, String codec, int fps, boolean allow4k) {
            List<WindowSpec> ordered = selectOrdered(available);
            AtlasLayout next = pack(++epoch, ordered, resizePrefs, codec, fps, allow4k);
            current = next;
            return next;
        }

        /**
         * Reconciles active windows against the current layout. Bumps {@code epoch} ONLY when
         * canvas dimensions, active window set/order, or tile geometry actually changed (or on first call).
         * Returns the active {@link AtlasLayout} (compare {@code next.epoch != prevEpoch} to detect layout change).
         */
        public AtlasLayout reconcile(List<WindowSpec> available, String codec, int fps, boolean allow4k) {
            List<WindowSpec> ordered = selectOrdered(available);
            int probeEpoch = current != null ? current.epoch : 1;
            AtlasLayout candidate = pack(probeEpoch, ordered, resizePrefs, codec, fps, allow4k);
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

            Set<Integer> chosen = new HashSet<>(slotOrder);
            for (WindowSpec w : input) {
                if (slotOrder.size() >= MAX_WINDOWS) break;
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

    private static int align16(int v) {
        return Math.max(16, v & ~15);
    }

    private static int alignEven(int v) {
        return Math.max(2, v & ~1);
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
