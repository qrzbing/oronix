package today.honkai.oronix.display;

import java.util.List;

/**
 * Pure-JVM unit tests for DesktopWindowManagerLogic.
 */
public final class DesktopWindowManagerLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) {
        testAddCascadeAndWorkArea();
        testFocusZOrderAndModalHierarchy();
        testHitTestingChromeAndResize();
        testDragMoveSnapAndTearOff();
        testResizeConstraintsAndTopClamp();
        testMaximizeMinimizeFullscreenCycle();
        testStableTaskbarOrder();
        testImeWorkAreaRestore();
        System.out.println("DesktopWindowManagerLogicTest: " + passed + " checks passed");
    }

    private static DesktopWindowManagerLogic makeWm() {
        DesktopWindowManagerLogic.ChromeMetrics m = DesktopWindowManagerLogic.ChromeMetrics.forDensity(1.0f);
        return new DesktopWindowManagerLogic(m, 0, 0, 1280, 720, 1280, 800);
    }

    private static void testAddCascadeAndWorkArea() {
        DesktopWindowManagerLogic wm = makeWm();
        DesktopWindowManagerLogic.WinState w1 = wm.addWindow(1, 0, 0, 0, 0);
        DesktopWindowManagerLogic.WinState w2 = wm.addWindow(2, 0, 0, 0, 0);
        check(w1 != null && w2 != null, "two windows added");
        check(w1.zRank == 0 && w2.zRank == 1, "ascending zRank");
        check(w2.x != w1.x || w2.y != w1.y, "cascaded positions differ");
        check(w1.decoY(wm.metrics()) >= 0, "titlebar inside work area top");
        check(wm.topVisibleWinId() == 2, "w2 is topmost");

        wm.updateWorkArea(0, 0, 800, 600, 800, 640);
        check(w1.w <= 800 && w1.h <= 600, "re-clamped on smaller work area");
    }

    private static void testFocusZOrderAndModalHierarchy() {
        DesktopWindowManagerLogic wm = makeWm();
        wm.addWindow(10, 0, 0, 600, 400);
        wm.addWindow(11, 0, 0, 600, 400);
        wm.addWindow(12, 10, DesktopWindowManagerLogic.MODAL_EXPLICIT_TRUE, 360, 220);

        check(wm.getWindow(12).zRank > wm.getWindow(10).zRank, "modal child above parent");
        int focused = wm.focusAndRaise(10);
        check(focused == 12, "focusing parent redirects to blocking modal child");
        List<DesktopWindowManagerLogic.WinState> ord = wm.orderedWindows();
        check(ord.get(ord.size() - 1).winId == 12, "modal child at very top");
        check(ord.get(ord.size() - 2).winId == 10, "parent immediately below modal child");

        int next = wm.removeWindow(12);
        check(next == 10, "closing modal returns focus to parent");
    }

    private static void testHitTestingChromeAndResize() {
        DesktopWindowManagerLogic wm = makeWm();
        DesktopWindowManagerLogic.ChromeMetrics m = wm.metrics();
        DesktopWindowManagerLogic.WinState w1 = wm.addWindow(1, 0, 0, 500, 340);
        w1.x = 200;
        w1.y = 120;

        /* Content hit */
        DesktopWindowManagerLogic.HitResult hc = wm.hitTest(250, 180);
        check(hc.winId == 1 && hc.zone == DesktopWindowManagerLogic.HIT_CONTENT, "content hit");
        check(Math.abs(hc.localX - 50f) < 0.01f && Math.abs(hc.localY - 60f) < 0.01f, "local coords exact");

        /* Titlebar hit */
        DesktopWindowManagerLogic.HitResult ht = wm.hitTest(250, 120 - m.titleBarH / 2f);
        check(ht.winId == 1 && ht.zone == DesktopWindowManagerLogic.HIT_TITLEBAR, "titlebar hit");

        /* Close / Max / Min buttons */
        int right = w1.decoX(m) + w1.decoW(m);
        float btnY = w1.decoY(m) + m.titleBarH / 2f;
        check(wm.hitTest(right - 4, btnY).zone == DesktopWindowManagerLogic.HIT_BTN_CLOSE, "close btn");
        check(wm.hitTest(right - m.btnWidthPx - 4, btnY).zone == DesktopWindowManagerLogic.HIT_BTN_MAX, "max btn");
        check(wm.hitTest(right - m.btnWidthPx * 2 - 4, btnY).zone == DesktopWindowManagerLogic.HIT_BTN_MIN, "min btn");

        /* Bottom-right corner resize */
        DesktopWindowManagerLogic.HitResult hr = wm.hitTest(w1.x + w1.w + 2, w1.y + w1.h + 2);
        check(hr.zone == DesktopWindowManagerLogic.HIT_RESIZE, "corner resize hit");
        check(hr.resizeEdges == (DesktopWindowManagerLogic.EDGE_RIGHT | DesktopWindowManagerLogic.EDGE_BOTTOM),
            "bottom-right edges");

        /* Background miss */
        check(wm.hitTest(10, 10).zone == DesktopWindowManagerLogic.HIT_NONE, "wallpaper hit");
    }

    private static void testDragMoveSnapAndTearOff() {
        DesktopWindowManagerLogic wm = makeWm();
        DesktopWindowManagerLogic.WinState w = wm.addWindow(1, 0, 0, 500, 320);
        w.x = 200;
        w.y = 120;

        check(wm.beginMove(1, 300, 105), "beginMove");
        check(wm.updateDrag(420, 155), "updateDrag moved");
        check(w.x == 320 && w.y == 170, "moved delta applied");

        /* Drag to left edge -> snap preview & commit */
        wm.updateDrag(5, 200);
        check(wm.snapPreview() == DesktopWindowManagerLogic.SNAP_LEFT, "left snap preview");
        check(wm.endDrag(), "endDrag committed snap");
        check(w.snapMode == DesktopWindowManagerLogic.SNAP_LEFT && w.x == 0 && w.w == 640, "snapped left half");

        /* Tear off snapped window */
        check(wm.beginMove(1, 300, 16), "beginMove snapped");
        wm.updateDrag(400, 140);
        check(w.isFloating() && w.w == 500 && w.h == 320, "tear-off restores floating size");
        wm.endDrag();

        /* Drag to top edge -> maximize */
        check(wm.beginMove(1, w.x + 100, w.y - 10), "beginMove for top max");
        wm.updateDrag(500, 2);
        check(wm.snapPreviewMaximize(), "top edge maximize preview");
        check(wm.endDrag(), "endDrag committed maximize");
        check(w.maximized && w.w == 1280, "maximized width");
    }

    private static void testResizeConstraintsAndTopClamp() {
        DesktopWindowManagerLogic wm = makeWm();
        DesktopWindowManagerLogic.WinState w = wm.addWindow(1, 0, 0, 500, 340);
        w.x = 200;
        w.y = 120;
        wm.setWindowSizeConstraints(1, 300, 200, 700, 500);

        check(wm.beginResize(1, DesktopWindowManagerLogic.EDGE_RIGHT | DesktopWindowManagerLogic.EDGE_BOTTOM,
            700, 460), "beginResize BR");
        wm.updateDrag(1200, 1000);
        check(w.w == 700 && w.h == 500, "clamped to maxW/maxH");
        wm.updateDrag(220, 140);
        check(w.w == 300 && w.h == 200, "clamped to minW/minH");
        wm.endDrag();

        /* Top edge resize cannot push titlebar above workY */
        check(wm.beginResize(1, DesktopWindowManagerLogic.EDGE_TOP, 250, w.y - wm.metrics().titleBarH),
            "beginResize top");
        wm.updateDrag(250, -500);
        check(w.decoY(wm.metrics()) >= wm.workY(), "titlebar stays >= workY");
        wm.endDrag();
    }

    private static void testMaximizeMinimizeFullscreenCycle() {
        DesktopWindowManagerLogic wm = makeWm();
        DesktopWindowManagerLogic.WinState w1 = wm.addWindow(1, 0, 0, 500, 340);
        wm.addWindow(2, 0, 0, 500, 340);

        check(wm.setMinimized(2, true), "minimize top window");
        check(wm.topVisibleWinId() == 1, "w1 becomes top visible");
        check(wm.focusAndRaise(2) == 2 && !wm.getWindow(2).minimized, "focus restores minimized window");

        check(wm.setFullscreen(1, true), "fullscreen on");
        check(!w1.hasChrome() && w1.w == 1280 && w1.h == 800, "fullscreen covers screen without chrome");
        check(wm.setFullscreen(1, false), "fullscreen off");
        check(w1.hasChrome() && w1.isFloating(), "restored floating");

        check(wm.cycleNextWindow(2) == 1, "cycle next window");

        /* 3-window Alt+Tab hold preview + Tab + Left/Right arrow loop + commit/cancel */
        wm.addWindow(3, 0, 0, 500, 340); /* zStack bottom->top: [1, 2, 3] */
        wm.resetAltTab();
        int s1 = wm.beginOrStepAltTab(3, false);
        check(wm.isAltTabActive() && s1 == 2, "alt+tab step 1 -> 2, got " + s1);
        int s2 = wm.beginOrStepAltTab(3, false);
        check(s2 == 1, "alt+tab step 2 -> 1 (full loop), got " + s2);
        int s3 = wm.moveAltTabSelection(1); /* Right arrow wraps -> 3 */
        check(s3 == 3, "right arrow wraps -> 3, got " + s3);
        int s4 = wm.moveAltTabSelection(-1); /* Left arrow -> 1 */
        check(s4 == 1, "left arrow steps back -> 1, got " + s4);
        int committed = wm.commitAltTab();
        check(committed == 1 && !wm.isAltTabActive(), "commit returns 1 and ends preview");

        /* Cancel restores origin without switching */
        int p1 = wm.beginOrStepAltTab(1, false);
        check(wm.isAltTabActive() && p1 != 1, "preview active");
        int cancelled = wm.cancelAltTab();
        check(cancelled == 1 && !wm.isAltTabActive(), "cancel returns origin 1");
    }

    private static void testStableTaskbarOrder() {
        DesktopWindowManagerLogic wm = makeWm();
        wm.addWindow(101, 0, 0, 500, 320);
        wm.addWindow(102, 0, 0, 500, 320);
        wm.addWindow(103, 0, 0, 500, 320);

        /* Focus/raise changes Z-order, NOT taskbar creation order */
        wm.focusAndRaise(101);
        wm.focusAndRaise(102);
        wm.setMinimized(101, true);
        wm.focusAndRaise(101);
        List<DesktopWindowManagerLogic.WinState> tb = wm.taskbarWindows();
        check(tb.size() == 3, "taskbar has 3 windows");
        check(tb.get(0).winId == 101 && tb.get(1).winId == 102 && tb.get(2).winId == 103,
            "taskbar order stays stable across focus and minimize");
        List<DesktopWindowManagerLogic.WinState> z = wm.orderedWindows();
        check(z.get(z.size() - 1).winId == 101, "z-order still places focused window on top");

        /* Removing middle window keeps remaining order intact */
        wm.removeWindow(102);
        tb = wm.taskbarWindows();
        check(tb.size() == 2 && tb.get(0).winId == 101 && tb.get(1).winId == 103,
            "removing middle window preserves remaining taskbar order");
    }

    private static void testImeWorkAreaRestore() {
        DesktopWindowManagerLogic wm = makeWm(); /* work: 1280x720 */
        DesktopWindowManagerLogic.WinState w1 = wm.addWindow(201, 0, 0, 600, 480);
        w1.x = 180;
        w1.y = 200;
        DesktopWindowManagerLogic.WinState w2 = wm.addWindow(202, 0, 0, 500, 420);
        w2.x = 520;
        w2.y = 260;

        /* Multi-step IME open shrinks work area (e.g. keyboard rising animation) */
        wm.updateWorkArea(0, 0, 1280, 520, 1280, 800, true);
        wm.updateWorkArea(0, 0, 1280, 360, 1280, 800, true);
        check(w1.y + w1.h <= 360 && w1.h < 480, "w1 pushed/shrunk above virtual keyboard");
        check(w2.y + w2.h <= 360 && w2.h < 420, "w2 pushed/shrunk above virtual keyboard");

        /* User explicitly drags w2 while IME is open -> must keep user's new position */
        check(wm.beginMove(202, w2.x + 40, w2.y - 10), "beginMove w2 under IME");
        wm.updateDrag(w2.x - 100, w2.y - 10);
        wm.endDrag();
        int draggedX = w2.x;
        int draggedY = w2.y;
        int draggedH = w2.h;

        /* New window created while IME is open should not jump on IME close */
        DesktopWindowManagerLogic.WinState w3 = wm.addWindow(203, 0, 0, 360, 220);
        int w3x = w3.x;
        int w3y = w3.y;

        /* IME closes -> untouched w1 restores exact original bounds; w2 & w3 keep theirs */
        wm.updateWorkArea(0, 0, 1280, 720, 1280, 800, false);
        check(w1.x == 180 && w1.y == 200 && w1.w == 600 && w1.h == 480,
            "w1 restored exact pre-IME bounds after keyboard hid");
        check(w2.x == draggedX && w2.y == draggedY && w2.h == draggedH,
            "user-dragged w2 stayed where user placed it");
        check(w3.x == w3x && w3.y == w3y, "window opened during IME stayed put");
    }
}
