package today.honkai.oronix.display;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Pure-JVM floating + snapped + maximized window manager for Oronix's native single-window
 * ASurfaceControl desktop mode (zero Android dependencies).
 */
public final class DesktopWindowManagerLogic {
    public static final int SNAP_NONE = 0;
    public static final int SNAP_LEFT = 1;
    public static final int SNAP_RIGHT = 2;

    public static final int HIT_NONE = 0;
    public static final int HIT_CONTENT = 1;
    public static final int HIT_TITLEBAR = 2;
    public static final int HIT_BTN_CLOSE = 3;
    public static final int HIT_BTN_MAX = 4;
    public static final int HIT_BTN_MIN = 5;
    public static final int HIT_RESIZE = 6;

    /* Matches Wayland xdg_toplevel.resize_edge bitmask */
    public static final int EDGE_TOP = 1;
    public static final int EDGE_BOTTOM = 2;
    public static final int EDGE_LEFT = 4;
    public static final int EDGE_RIGHT = 8;

    public static final int DRAG_NONE = 0;
    public static final int DRAG_MOVE = 1;
    public static final int DRAG_RESIZE = 2;

    public static final int MODAL_EXPLICIT_TRUE = 2;
    public static final long ALT_TAB_GRACE_MS = 1200L;

    public static final class ChromeMetrics {
        public final int titleBarH;
        public final int borderPx;
        public final int resizeGrabPx;
        public final int btnWidthPx;
        public final int minW;
        public final int minH;
        public final int snapEdgePx;
        public final int cascadeStepPx;

        public ChromeMetrics(int titleBarH, int borderPx, int resizeGrabPx, int btnWidthPx,
                             int minW, int minH, int snapEdgePx, int cascadeStepPx) {
            this.titleBarH = Math.max(16, titleBarH);
            this.borderPx = Math.max(1, borderPx);
            this.resizeGrabPx = Math.max(this.borderPx, resizeGrabPx);
            this.btnWidthPx = Math.max(16, btnWidthPx);
            this.minW = Math.max(120, minW);
            this.minH = Math.max(80, minH);
            this.snapEdgePx = Math.max(8, snapEdgePx);
            this.cascadeStepPx = Math.max(12, cascadeStepPx);
        }

        public static ChromeMetrics forDensity(float density) {
            float d = Float.isFinite(density) && density >= 0.75f ? Math.min(density, 5.0f) : 1.0f;
            return new ChromeMetrics(
                Math.round(32f * d),
                Math.max(2, Math.round(2f * d)),
                Math.max(10, Math.round(12f * d)),
                Math.round(34f * d),
                Math.round(260f * d),
                Math.round(180f * d),
                Math.round(20f * d),
                Math.round(28f * d)
            );
        }
    }

    public static final class WinState {
        public final int winId;
        public int parentWinId;
        public int modalMode;
        public int x, y, w, h;
        public int restoreX, restoreY, restoreW, restoreH;
        public boolean hasRestore;
        public int preImeX, preImeY, preImeW, preImeH;
        public boolean hasPreIme;
        public int minW, minH, maxW, maxH;
        public boolean maximized;
        public boolean minimized;
        public boolean fullscreen;
        public int snapMode = SNAP_NONE;
        public int zRank;

        WinState(int winId) {
            this.winId = winId;
        }

        public boolean isFloating() {
            return !maximized && !fullscreen && snapMode == SNAP_NONE;
        }

        public boolean hasChrome() {
            return !fullscreen;
        }

        public int decoX(ChromeMetrics m) {
            return isFloating() ? (x - m.borderPx) : x;
        }

        public int decoY(ChromeMetrics m) {
            return hasChrome() ? (y - m.titleBarH) : y;
        }

        public int decoW(ChromeMetrics m) {
            return isFloating() ? (w + m.borderPx * 2) : w;
        }

        public int decoH(ChromeMetrics m) {
            if (!hasChrome()) return h;
            return isFloating() ? (h + m.titleBarH + m.borderPx) : (h + m.titleBarH);
        }
    }

    public static final class HitResult {
        public final int winId;
        public final int zone;
        public final int resizeEdges;
        public final float localX;
        public final float localY;

        public HitResult(int winId, int zone, int resizeEdges, float localX, float localY) {
            this.winId = winId;
            this.zone = zone;
            this.resizeEdges = resizeEdges;
            this.localX = localX;
            this.localY = localY;
        }
    }

    private final ChromeMetrics metrics;
    private final List<WinState> zStack = new ArrayList<>();
    private final List<WinState> taskbarOrder = new ArrayList<>();
    private int workX, workY, workW, workH;
    private int screenW, screenH;
    private int cascadeIndex = 0;
    private boolean imeInsetActive = false;

    private int dragMode = DRAG_NONE;
    private int dragWinId = 0;
    private int dragEdges = 0;
    private float dragStartX, dragStartY;
    private int dragOrigX, dragOrigY, dragOrigW, dragOrigH;
    private int snapPreview = SNAP_NONE;
    private boolean snapPreviewMax = false;
    private final List<Integer> altTabOrder = new ArrayList<>();
    private int altTabIndex = -1;
    private int altTabOriginWinId = 0;
    private boolean altTabActive = false;

    public DesktopWindowManagerLogic(ChromeMetrics metrics,
                                     int workX, int workY, int workW, int workH,
                                     int screenW, int screenH) {
        this.metrics = metrics != null ? metrics : ChromeMetrics.forDensity(1.0f);
        updateWorkArea(workX, workY, workW, workH, screenW, screenH);
    }

    public ChromeMetrics metrics() {
        return metrics;
    }

    public int workX() { return workX; }
    public int workY() { return workY; }
    public int workW() { return workW; }
    public int workH() { return workH; }
    public int screenW() { return screenW; }
    public int screenH() { return screenH; }

    public int dragMode() { return dragMode; }
    public int dragWinId() { return dragWinId; }
    public int snapPreview() { return snapPreview; }
    public boolean snapPreviewMaximize() { return snapPreviewMax; }

    public int windowCount() {
        return zStack.size();
    }

    public WinState getWindow(int winId) {
        for (int i = 0; i < zStack.size(); i++) {
            WinState s = zStack.get(i);
            if (s.winId == winId) return s;
        }
        return null;
    }

    /** Returns windows ordered bottom-to-top (matching ascending zRank). */
    public List<WinState> orderedWindows() {
        return Collections.unmodifiableList(zStack);
    }

    /** Returns windows in stable creation order for taskbar rendering (never reordered on focus). */
    public List<WinState> taskbarWindows() {
        return Collections.unmodifiableList(taskbarOrder);
    }

    public int topVisibleWinId() {
        for (int i = zStack.size() - 1; i >= 0; i--) {
            WinState s = zStack.get(i);
            if (!s.minimized) return s.winId;
        }
        return 0;
    }

    public void updateWorkArea(int wx, int wy, int ww, int wh, int sw, int sh) {
        updateWorkArea(wx, wy, ww, wh, sw, sh, imeInsetActive);
    }

    /**
     * Updates the desktop work area. When {@code imeOpen} transitions from false to true, floating
     * windows snapshot their pre-IME bounds; when {@code imeOpen} returns to false, untouched
     * floating windows restore their pre-IME position and size (clamped to the current work area).
     */
    public void updateWorkArea(int wx, int wy, int ww, int wh, int sw, int sh, boolean imeOpen) {
        if (!imeInsetActive && imeOpen) {
            imeInsetActive = true;
            for (int i = 0; i < zStack.size(); i++) {
                WinState s = zStack.get(i);
                if (s.isFloating()) {
                    s.preImeX = s.x;
                    s.preImeY = s.y;
                    s.preImeW = s.w;
                    s.preImeH = s.h;
                    s.hasPreIme = true;
                } else {
                    s.hasPreIme = false;
                }
            }
        }
        this.screenW = Math.max(320, sw);
        this.screenH = Math.max(240, sh);
        this.workX = Math.max(0, wx);
        this.workY = Math.max(0, wy);
        this.workW = Math.max(240, Math.min(ww, this.screenW - this.workX));
        this.workH = Math.max(180, Math.min(wh, this.screenH - this.workY));
        if (imeInsetActive && !imeOpen) {
            imeInsetActive = false;
            for (int i = 0; i < zStack.size(); i++) {
                WinState s = zStack.get(i);
                if (s.hasPreIme) {
                    if (s.isFloating()) {
                        s.x = s.preImeX;
                        s.y = s.preImeY;
                        s.w = s.preImeW;
                        s.h = s.preImeH;
                    }
                    s.hasPreIme = false;
                }
            }
        }
        for (int i = 0; i < zStack.size(); i++) {
            refitWindow(zStack.get(i));
        }
    }

    public WinState addWindow(int winId, int parentWinId, int modalMode, int clientW, int clientH) {
        if (winId <= 0) return null;
        WinState existing = getWindow(winId);
        if (existing != null) {
            existing.parentWinId = parentWinId;
            existing.modalMode = modalMode;
            focusAndRaise(winId);
            return existing;
        }

        WinState s = new WinState(winId);
        s.parentWinId = parentWinId;
        s.modalMode = modalMode;

        int maxContentW = Math.max(effectiveMinW(s), workW - metrics.borderPx * 2);
        int maxContentH = Math.max(effectiveMinH(s), workH - metrics.titleBarH - metrics.borderPx);
        int defW = (clientW >= effectiveMinW(s) && clientW <= maxContentW)
            ? clientW : clamp(Math.round(workW * 0.72f), effectiveMinW(s), maxContentW);
        int defH = (clientH >= effectiveMinH(s) && clientH <= maxContentH)
            ? clientH : clamp(Math.round(workH * 0.76f) - metrics.titleBarH, effectiveMinH(s), maxContentH);

        WinState parent = parentWinId > 0 ? getWindow(parentWinId) : null;
        int px;
        int py;
        if (parent != null && !parent.minimized) {
            if (clientW <= 0 && clientH <= 0) {
                defW = clamp(Math.round(parent.w * 0.78f), effectiveMinW(s), maxContentW);
                defH = clamp(Math.round(parent.h * 0.78f), effectiveMinH(s), maxContentH);
            }
            px = parent.x + (parent.w - defW) / 2;
            py = parent.y + (parent.h - defH) / 2;
        } else {
            int slots = Math.max(1, Math.min(6, Math.min(
                Math.max(1, (maxContentW - defW) / metrics.cascadeStepPx + 1),
                Math.max(1, (maxContentH - defH) / metrics.cascadeStepPx + 1))));
            int step = cascadeIndex % slots;
            cascadeIndex++;
            int baseX = workX + metrics.borderPx + Math.max(0, (maxContentW - defW) / 2)
                - ((slots - 1) * metrics.cascadeStepPx) / 2;
            int baseY = workY + metrics.titleBarH + Math.max(0, (maxContentH - defH) / 2)
                - ((slots - 1) * metrics.cascadeStepPx) / 2;
            px = baseX + step * metrics.cascadeStepPx;
            py = baseY + step * metrics.cascadeStepPx;
        }

        s.w = clampContentW(s, defW);
        s.h = clampContentH(s, defH);
        s.x = clampFloatingX(px, s.w);
        s.y = clampFloatingY(py, s.h);
        saveRestore(s);

        zStack.add(s);
        taskbarOrder.add(s);
        enforceParentOrdering();
        reindexZ();
        return s;
    }

    public int removeWindow(int winId) {
        if (dragWinId == winId) cancelDrag();
        resetAltTab();
        for (int i = 0; i < zStack.size(); i++) {
            WinState s = zStack.get(i);
            if (s.parentWinId == winId) s.parentWinId = 0;
        }
        for (int i = 0; i < zStack.size(); i++) {
            if (zStack.get(i).winId == winId) {
                zStack.remove(i);
                break;
            }
        }
        for (int i = 0; i < taskbarOrder.size(); i++) {
            if (taskbarOrder.get(i).winId == winId) {
                taskbarOrder.remove(i);
                break;
            }
        }
        reindexZ();
        return topVisibleWinId();
    }

    public void setWindowHierarchy(int winId, int parentWinId, int modalMode) {
        WinState s = getWindow(winId);
        if (s == null) return;
        if (parentWinId == winId || isDescendant(parentWinId, winId)) {
            parentWinId = 0;
        }
        s.parentWinId = Math.max(0, parentWinId);
        s.modalMode = modalMode;
        enforceParentOrdering();
        reindexZ();
    }

    public void setWindowSizeConstraints(int winId, int minW, int minH, int maxW, int maxH) {
        WinState s = getWindow(winId);
        if (s == null) return;
        if (minW >= 0) s.minW = minW;
        if (minH >= 0) s.minH = minH;
        if (maxW >= 0) s.maxW = maxW;
        if (maxH >= 0) s.maxH = maxH;
        if (s.isFloating()) {
            s.w = clampContentW(s, s.w);
            s.h = clampContentH(s, s.h);
            s.x = clampFloatingX(s.x, s.w);
            s.y = clampFloatingY(s.y, s.h);
        }
    }

    /**
     * Raises {@code winId} (and any owned modal/transient descendants above it) to the top of the
     * Z-stack, restoring it if minimized. Returns the actual topmost window ID to focus (which is
     * a blocking modal child if one exists for {@code winId}).
     */
    public int focusAndRaise(int winId) {
        WinState target = getWindow(winId);
        if (target == null) return topVisibleWinId();
        if (target.minimized) target.minimized = false;

        List<WinState> group = new ArrayList<>();
        group.add(target);
        collectDescendants(winId, group);

        for (int i = 0; i < group.size(); i++) {
            WinState g = group.get(i);
            if (g.minimized && g.modalMode == MODAL_EXPLICIT_TRUE) g.minimized = false;
            zStack.remove(g);
        }
        for (int i = 0; i < group.size(); i++) {
            zStack.add(group.get(i));
        }
        enforceParentOrdering();
        reindexZ();

        int blockingModal = findTopmostModalDescendant(winId);
        return blockingModal > 0 ? blockingModal : winId;
    }

    public boolean setMinimized(int winId, boolean minimized) {
        WinState s = getWindow(winId);
        if (s == null || s.minimized == minimized) return false;
        if (dragWinId == winId && minimized) cancelDrag();
        s.minimized = minimized;
        if (!minimized) {
            focusAndRaise(winId);
        }
        return true;
    }

    public boolean setMaximized(int winId, boolean maximized) {
        WinState s = getWindow(winId);
        if (s == null) return false;
        if (s.fullscreen && !maximized) s.fullscreen = false;
        if (s.maximized == maximized && s.snapMode == SNAP_NONE) return false;
        if (maximized) {
            if (s.isFloating()) saveRestore(s);
            s.hasPreIme = false;
            s.minimized = false;
            s.fullscreen = false;
            s.snapMode = SNAP_NONE;
            s.maximized = true;
            applyMaximizedBounds(s);
        } else {
            s.hasPreIme = false;
            s.maximized = false;
            s.snapMode = SNAP_NONE;
            applyRestoreBounds(s);
        }
        return true;
    }

    public boolean toggleMaximize(int winId) {
        WinState s = getWindow(winId);
        if (s == null) return false;
        return setMaximized(winId, !s.maximized);
    }

    public boolean setFullscreen(int winId, boolean fullscreen) {
        WinState s = getWindow(winId);
        if (s == null || s.fullscreen == fullscreen) return false;
        if (fullscreen) {
            if (s.isFloating()) saveRestore(s);
            s.hasPreIme = false;
            s.minimized = false;
            s.fullscreen = true;
            s.x = 0;
            s.y = 0;
            s.w = screenW;
            s.h = screenH;
        } else {
            s.hasPreIme = false;
            s.fullscreen = false;
            if (s.maximized) {
                applyMaximizedBounds(s);
            } else if (s.snapMode != SNAP_NONE) {
                applySnapBounds(s);
            } else {
                applyRestoreBounds(s);
            }
        }
        return true;
    }

    public boolean snapWindow(int winId, int snapMode) {
        WinState s = getWindow(winId);
        if (s == null) return false;
        if (snapMode != SNAP_LEFT && snapMode != SNAP_RIGHT) {
            if (s.snapMode == SNAP_NONE) return false;
            s.hasPreIme = false;
            s.snapMode = SNAP_NONE;
            applyRestoreBounds(s);
            return true;
        }
        if (s.isFloating()) saveRestore(s);
        s.hasPreIme = false;
        s.minimized = false;
        s.fullscreen = false;
        s.maximized = false;
        s.snapMode = snapMode;
        applySnapBounds(s);
        return true;
    }

    public HitResult hitTest(float px, float py) {
        for (int i = zStack.size() - 1; i >= 0; i--) {
            WinState s = zStack.get(i);
            if (s.minimized) continue;

            if (!s.hasChrome()) {
                if (px >= s.x && px < s.x + s.w && py >= s.y && py < s.y + s.h) {
                    return new HitResult(s.winId, HIT_CONTENT, 0, px - s.x, py - s.y);
                }
                continue;
            }

            int dx = s.decoX(metrics);
            int dy = s.decoY(metrics);
            int dw = s.decoW(metrics);
            int dh = s.decoH(metrics);

            int pad = s.isFloating() ? Math.max(0, metrics.resizeGrabPx - metrics.borderPx) : 0;
            if (px < dx - pad || px >= dx + dw + pad || py < dy - pad || py >= dy + dh + pad) {
                continue;
            }

            /* 1. Titlebar buttons (right side: [Min][Max][Close]) */
            if (px >= dx && px < dx + dw && py >= dy && py < s.y) {
                int rightEdge = dx + dw;
                if (px >= rightEdge - metrics.btnWidthPx) {
                    return new HitResult(s.winId, HIT_BTN_CLOSE, 0, px - dx, py - dy);
                }
                if (px >= rightEdge - metrics.btnWidthPx * 2) {
                    return new HitResult(s.winId, HIT_BTN_MAX, 0, px - dx, py - dy);
                }
                if (px >= rightEdge - metrics.btnWidthPx * 3) {
                    return new HitResult(s.winId, HIT_BTN_MIN, 0, px - dx, py - dy);
                }
                /* Top resize edge only in top few pixels of floating window */
                if (s.isFloating() && py < dy + Math.max(metrics.borderPx * 2, metrics.resizeGrabPx / 2)) {
                    int edges = EDGE_TOP;
                    if (px < dx + metrics.resizeGrabPx) edges |= EDGE_LEFT;
                    else if (px >= dx + dw - metrics.resizeGrabPx) edges |= EDGE_RIGHT;
                    return new HitResult(s.winId, HIT_RESIZE, edges, px - s.x, py - s.y);
                }
                return new HitResult(s.winId, HIT_TITLEBAR, 0, px - dx, py - dy);
            }

            /* 2. Floating resize edges/corners outside content area */
            if (s.isFloating()) {
                int edges = 0;
                if (px < s.x) edges |= EDGE_LEFT;
                else if (px >= s.x + s.w) edges |= EDGE_RIGHT;
                if (py < dy + metrics.borderPx) edges |= EDGE_TOP;
                else if (py >= s.y + s.h) edges |= EDGE_BOTTOM;
                if (edges != 0) {
                    /* Expand corner hit zones along adjacent border */
                    if ((edges & (EDGE_LEFT | EDGE_RIGHT)) != 0) {
                        if (py < dy + metrics.resizeGrabPx) edges |= EDGE_TOP;
                        else if (py >= dy + dh - metrics.resizeGrabPx) edges |= EDGE_BOTTOM;
                    }
                    if ((edges & (EDGE_TOP | EDGE_BOTTOM)) != 0) {
                        if (px < dx + metrics.resizeGrabPx) edges |= EDGE_LEFT;
                        else if (px >= dx + dw - metrics.resizeGrabPx) edges |= EDGE_RIGHT;
                    }
                    return new HitResult(s.winId, HIT_RESIZE, edges, px - s.x, py - s.y);
                }
            }

            /* 3. Client content rect */
            if (px >= s.x && px < s.x + s.w && py >= s.y && py < s.y + s.h) {
                return new HitResult(s.winId, HIT_CONTENT, 0, px - s.x, py - s.y);
            }
        }
        return new HitResult(0, HIT_NONE, 0, px, py);
    }

    public boolean beginMove(int winId, float startX, float startY) {
        WinState s = getWindow(winId);
        if (s == null || s.minimized || s.fullscreen) return false;
        dragMode = DRAG_MOVE;
        dragWinId = winId;
        dragEdges = 0;
        dragStartX = startX;
        dragStartY = startY;
        dragOrigX = s.x;
        dragOrigY = s.y;
        dragOrigW = s.w;
        dragOrigH = s.h;
        snapPreview = SNAP_NONE;
        snapPreviewMax = false;
        return true;
    }

    public boolean beginResize(int winId, int edges, float startX, float startY) {
        WinState s = getWindow(winId);
        if (s == null || s.minimized || !s.isFloating() || edges == 0) return false;
        dragMode = DRAG_RESIZE;
        dragWinId = winId;
        dragEdges = edges & (EDGE_TOP | EDGE_BOTTOM | EDGE_LEFT | EDGE_RIGHT);
        if (dragEdges == 0) return false;
        dragStartX = startX;
        dragStartY = startY;
        dragOrigX = s.x;
        dragOrigY = s.y;
        dragOrigW = s.w;
        dragOrigH = s.h;
        snapPreview = SNAP_NONE;
        snapPreviewMax = false;
        return true;
    }

    public boolean updateDrag(float curX, float curY) {
        if (dragMode == DRAG_NONE) return false;
        WinState s = getWindow(dragWinId);
        if (s == null) {
            cancelDrag();
            return false;
        }
        int dx = Math.round(curX - dragStartX);
        int dy = Math.round(curY - dragStartY);

        if (dragMode == DRAG_MOVE) {
            if (!s.isFloating() && (Math.abs(dx) > 12 || Math.abs(dy) > 12)) {
                /* Tear off maximized/snapped window centered horizontally under pointer */
                float frac = dragOrigW > 0 ? clampFloat((dragStartX - dragOrigX) / dragOrigW, 0.15f, 0.85f) : 0.5f;
                s.maximized = false;
                s.snapMode = SNAP_NONE;
                applyRestoreBounds(s);
                dragOrigW = s.w;
                dragOrigH = s.h;
                dragOrigX = Math.round(curX - frac * s.w);
                dragOrigY = Math.round(curY + metrics.titleBarH / 2f);
                dragStartX = curX;
                dragStartY = curY;
                dx = 0;
                dy = 0;
            }
            if (!s.isFloating()) return false;

            int nx = clampFloatingX(dragOrigX + dx, s.w);
            int ny = clampFloatingY(dragOrigY + dy, s.h);
            boolean changed = (nx != s.x || ny != s.y);
            s.x = nx;
            s.y = ny;
            if (changed) s.hasPreIme = false;
            saveRestore(s);

            if (curX <= workX + metrics.snapEdgePx) {
                snapPreview = SNAP_LEFT;
                snapPreviewMax = false;
            } else if (curX >= workX + workW - metrics.snapEdgePx) {
                snapPreview = SNAP_RIGHT;
                snapPreviewMax = false;
            } else if (curY <= workY + metrics.snapEdgePx / 2) {
                snapPreview = SNAP_NONE;
                snapPreviewMax = true;
            } else {
                snapPreview = SNAP_NONE;
                snapPreviewMax = false;
            }
            return changed;
        }

        if (dragMode == DRAG_RESIZE) {
            int nx = dragOrigX;
            int ny = dragOrigY;
            int nw = dragOrigW;
            int nh = dragOrigH;
            int minW = effectiveMinW(s);
            int minH = effectiveMinH(s);
            int maxW = effectiveMaxW(s);
            int maxH = effectiveMaxH(s);

            if ((dragEdges & EDGE_RIGHT) != 0) {
                nw = clamp(dragOrigW + dx, minW, Math.min(maxW, workX + workW - nx));
            }
            if ((dragEdges & EDGE_LEFT) != 0) {
                int right = dragOrigX + dragOrigW;
                int availW = Math.max(minW, right - workX);
                nw = clamp(dragOrigW - dx, minW, Math.min(maxW, availW));
                nx = right - nw;
            }
            if ((dragEdges & EDGE_BOTTOM) != 0) {
                nh = clamp(dragOrigH + dy, minH, Math.min(maxH, workY + workH - ny));
            }
            if ((dragEdges & EDGE_TOP) != 0) {
                int bottom = dragOrigY + dragOrigH;
                int minTopY = workY + metrics.titleBarH;
                int desiredY = Math.max(minTopY, dragOrigY + dy);
                nh = clamp(bottom - desiredY, minH, maxH);
                ny = bottom - nh;
                if (ny < minTopY) {
                    ny = minTopY;
                    nh = Math.max(minH, bottom - ny);
                }
            }
            nx = evenFloor(nx);
            ny = evenFloor(ny);
            nw = Math.max(minW, evenFloor(nw));
            nh = Math.max(minH, evenFloor(nh));

            boolean changed = (nx != s.x || ny != s.y || nw != s.w || nh != s.h);
            s.x = nx;
            s.y = ny;
            s.w = nw;
            s.h = nh;
            if (changed) s.hasPreIme = false;
            saveRestore(s);
            return changed;
        }
        return false;
    }

    /** Finishes drag and applies any edge-snap or top-edge maximize. Returns true if layout snapped. */
    public boolean endDrag() {
        if (dragMode == DRAG_NONE) return false;
        int wid = dragWinId;
        int mode = dragMode;
        int snap = snapPreview;
        boolean max = snapPreviewMax;
        cancelDrag();
        if (mode == DRAG_MOVE) {
            if (max) return setMaximized(wid, true);
            if (snap != SNAP_NONE) return snapWindow(wid, snap);
        }
        return false;
    }

    public void cancelDrag() {
        dragMode = DRAG_NONE;
        dragWinId = 0;
        dragEdges = 0;
        snapPreview = SNAP_NONE;
        snapPreviewMax = false;
    }

    public int cycleNextWindow(int currentWinId) {
        return beginOrStepAltTab(currentWinId, false);
    }

    /**
     * Begins or steps an Alt+Tab preview session over a frozen MRU snapshot of all open windows.
     * Selection stays in preview mode until {@link #commitAltTab()} (Alt release / Enter) or
     * {@link #cancelAltTab()} (Esc), and supports Left/Right arrow navigation via
     * {@link #moveAltTabSelection(int)}.
     */
    public int beginOrStepAltTab(int currentWinId, boolean reverse) {
        if (zStack.isEmpty()) {
            resetAltTab();
            return 0;
        }
        if (zStack.size() == 1) {
            resetAltTab();
            return zStack.get(0).winId;
        }
        for (int i = altTabOrder.size() - 1; i >= 0; i--) {
            if (getWindow(altTabOrder.get(i)) == null) {
                altTabOrder.remove(i);
            }
        }
        if (!altTabActive || altTabOrder.size() != zStack.size()
                || altTabIndex < 0 || altTabIndex >= altTabOrder.size()) {
            altTabOrder.clear();
            altTabOriginWinId = currentWinId;
            if (currentWinId > 0 && getWindow(currentWinId) != null) {
                altTabOrder.add(currentWinId);
            }
            for (int i = zStack.size() - 1; i >= 0; i--) {
                int wid = zStack.get(i).winId;
                if (wid != currentWinId) altTabOrder.add(wid);
            }
            altTabIndex = 0;
            altTabActive = true;
        }
        return moveAltTabSelection(reverse ? -1 : 1);
    }

    /** Moves Alt+Tab preview highlight left (delta < 0) or right (delta > 0) in a full loop. */
    public int moveAltTabSelection(int delta) {
        if (!altTabActive || altTabOrder.isEmpty()) return 0;
        int n = altTabOrder.size();
        int step = delta % n;
        altTabIndex = (altTabIndex + step + n) % n;
        return altTabOrder.get(altTabIndex);
    }

    /** Commits the active Alt+Tab preview and returns the selected winId (0 if none). */
    public int commitAltTab() {
        int chosen = altTabSelectedWinId();
        resetAltTab();
        return chosen;
    }

    /** Cancels the active Alt+Tab preview without switching; returns the original winId. */
    public int cancelAltTab() {
        int orig = altTabOriginWinId;
        resetAltTab();
        return orig;
    }

    public boolean isAltTabActive() {
        return altTabActive && !altTabOrder.isEmpty();
    }

    public int altTabSelectedWinId() {
        if (!altTabActive || altTabIndex < 0 || altTabIndex >= altTabOrder.size()) return 0;
        return altTabOrder.get(altTabIndex);
    }

    public void resetAltTab() {
        altTabOrder.clear();
        altTabIndex = -1;
        altTabOriginWinId = 0;
        altTabActive = false;
    }

    public List<Integer> altTabSnapshot() {
        return Collections.unmodifiableList(altTabOrder);
    }

    public int altTabSelectedIndex() {
        return altTabIndex;
    }

    /* --- Internal helpers --- */

    private void refitWindow(WinState s) {
        if (s.fullscreen) {
            s.x = 0;
            s.y = 0;
            s.w = screenW;
            s.h = screenH;
        } else if (s.maximized) {
            applyMaximizedBounds(s);
        } else if (s.snapMode != SNAP_NONE) {
            applySnapBounds(s);
        } else {
            s.w = clampContentW(s, s.w);
            s.h = clampContentH(s, s.h);
            s.x = clampFloatingX(s.x, s.w);
            s.y = clampFloatingY(s.y, s.h);
        }
    }

    private void applyMaximizedBounds(WinState s) {
        s.x = workX;
        s.y = workY + metrics.titleBarH;
        s.w = Math.max(120, workW);
        s.h = Math.max(80, workH - metrics.titleBarH);
    }

    private void applySnapBounds(WinState s) {
        int halfW = Math.max(120, workW / 2);
        s.y = workY + metrics.titleBarH;
        s.h = Math.max(80, workH - metrics.titleBarH);
        if (s.snapMode == SNAP_LEFT) {
            s.x = workX;
            s.w = halfW;
        } else {
            s.x = workX + halfW;
            s.w = Math.max(120, workW - halfW);
        }
    }

    private void saveRestore(WinState s) {
        if (s.hasPreIme) {
            s.restoreX = s.preImeX;
            s.restoreY = s.preImeY;
            s.restoreW = s.preImeW;
            s.restoreH = s.preImeH;
        } else {
            s.restoreX = s.x;
            s.restoreY = s.y;
            s.restoreW = s.w;
            s.restoreH = s.h;
        }
        s.hasRestore = true;
    }

    private void applyRestoreBounds(WinState s) {
        if (s.hasRestore && s.restoreW > 0 && s.restoreH > 0) {
            s.w = clampContentW(s, s.restoreW);
            s.h = clampContentH(s, s.restoreH);
            s.x = clampFloatingX(s.restoreX, s.w);
            s.y = clampFloatingY(s.restoreY, s.h);
        } else {
            s.w = clampContentW(s, Math.round(workW * 0.72f));
            s.h = clampContentH(s, Math.round(workH * 0.76f) - metrics.titleBarH);
            s.x = clampFloatingX(workX + (workW - s.w) / 2, s.w);
            s.y = clampFloatingY(workY + metrics.titleBarH + (workH - metrics.titleBarH - s.h) / 2, s.h);
        }
    }

    private int effectiveMinW(WinState s) {
        int lim = Math.max(120, workW - metrics.borderPx * 2);
        int base = s.minW > 0 ? Math.max(120, s.minW) : metrics.minW;
        return Math.min(base, lim);
    }

    private int effectiveMinH(WinState s) {
        int lim = Math.max(80, workH - metrics.titleBarH - metrics.borderPx);
        int base = s.minH > 0 ? Math.max(80, s.minH) : metrics.minH;
        return Math.min(base, lim);
    }

    private int effectiveMaxW(WinState s) {
        int workLim = Math.max(effectiveMinW(s), workW);
        return s.maxW > 0 ? clamp(s.maxW, effectiveMinW(s), workLim) : workLim;
    }

    private int effectiveMaxH(WinState s) {
        int workLim = Math.max(effectiveMinH(s), workH - metrics.titleBarH);
        return s.maxH > 0 ? clamp(s.maxH, effectiveMinH(s), workLim) : workLim;
    }

    private int clampContentW(WinState s, int w) {
        return clamp(w, effectiveMinW(s), effectiveMaxW(s));
    }

    private int clampContentH(WinState s, int h) {
        return clamp(h, effectiveMinH(s), effectiveMaxH(s));
    }

    private int clampFloatingX(int x, int w) {
        /* Keep floating windows fully inside visible work area & 2px-aligned to avoid
         * Qualcomm SDM ROT_90 inline-rotator off-screen / odd-coordinate HWC corruption. */
        int minX = workX + metrics.borderPx;
        int maxX = Math.max(minX, workX + workW - w - metrics.borderPx);
        return evenFloor(clamp(x, minX, maxX));
    }

    private int clampFloatingY(int y, int h) {
        int minY = workY + metrics.titleBarH;
        int maxY = Math.max(minY, workY + workH - h - metrics.borderPx);
        return evenFloor(clamp(y, minY, maxY));
    }

    private static int evenFloor(int v) {
        return v & ~1;
    }

    private boolean isDescendant(int nodeId, int possibleAncestorId) {
        int cur = nodeId;
        for (int d = 0; d < zStack.size() && cur > 0; d++) {
            if (cur == possibleAncestorId) return true;
            WinState s = getWindow(cur);
            cur = s != null ? s.parentWinId : 0;
        }
        return false;
    }

    private void collectDescendants(int parentId, List<WinState> out) {
        for (int i = 0; i < zStack.size(); i++) {
            WinState s = zStack.get(i);
            if (s.parentWinId == parentId && !out.contains(s)) {
                out.add(s);
                collectDescendants(s.winId, out);
            }
        }
    }

    private int findTopmostModalDescendant(int parentId) {
        int best = 0;
        for (int i = zStack.size() - 1; i >= 0; i--) {
            WinState s = zStack.get(i);
            if (s.minimized) continue;
            if (s.modalMode == MODAL_EXPLICIT_TRUE && s.winId != parentId && isDescendant(s.winId, parentId)) {
                best = s.winId;
                break;
            }
        }
        return best;
    }

    private void enforceParentOrdering() {
        for (int pass = 0; pass < zStack.size(); pass++) {
            boolean moved = false;
            for (int i = 0; i < zStack.size(); i++) {
                WinState child = zStack.get(i);
                if (child.parentWinId <= 0) continue;
                int pidx = -1;
                for (int j = 0; j < zStack.size(); j++) {
                    if (zStack.get(j).winId == child.parentWinId) {
                        pidx = j;
                        break;
                    }
                }
                if (pidx > i) {
                    zStack.remove(i);
                    zStack.add(pidx, child);
                    moved = true;
                    break;
                }
            }
            if (!moved) break;
        }
    }

    private void reindexZ() {
        for (int i = 0; i < zStack.size(); i++) {
            zStack.get(i).zRank = i;
        }
    }

    private static int clamp(int v, int lo, int hi) {
        if (hi < lo) return lo;
        return Math.max(lo, Math.min(hi, v));
    }

    private static float clampFloat(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
