package today.honkai.oronix.display;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public final class ExternalDisplayLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void checkEq(int actual, int expected, String msg) {
        if (actual != expected) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static void checkEq(String actual, String expected, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static void checkNear(float actual, float expected, float eps, String msg) {
        if (!Float.isFinite(actual) || Math.abs(actual - expected) > eps) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static void testViewportPolicy() {
        checkEq(ExternalDisplayLogic.normalizeResMode(null), ExternalDisplayLogic.MODE_AUTO, "null mode -> auto");
        checkEq(ExternalDisplayLogic.normalizeResMode("  NATIVE_2X "), ExternalDisplayLogic.MODE_NATIVE_2X, "trim/lower mode");
        checkEq(ExternalDisplayLogic.normalizeResMode("bogus"), ExternalDisplayLogic.MODE_AUTO, "unknown mode -> auto");

        /* 1080p under AUTO -> native 1x */
        ExternalDisplayLogic.ExternalViewport vp = ExternalDisplayLogic.computeExternalViewport(
            ExternalDisplayLogic.MODE_AUTO, 1920, 1080);
        checkEq(vp.viewW, 1920, "1080p auto viewW");
        checkEq(vp.viewH, 1080, "1080p auto viewH");
        checkEq(vp.virtW, 0, "1080p auto virtW");
        checkEq(vp.virtH, 0, "1080p auto virtH");
        checkEq(vp.scale120, 120, "1080p auto scale120");
        check(vp.fillParent, "1080p auto fillParent");
        checkEq(vp.effectivePhysW(), 1920, "1080p auto effW");
        checkEq(vp.logicalW(), 1920, "1080p auto logW");
        checkNear(vp.dispPxPerLogicalPx(), 1.0f, 0.001f, "1080p auto dplp");

        /* 4K under AUTO -> short-side 1080 cap (1920x1080) */
        vp = ExternalDisplayLogic.computeExternalViewport(ExternalDisplayLogic.MODE_AUTO, 3840, 2160);
        checkEq(vp.virtW, 1920, "4K auto virtW");
        checkEq(vp.virtH, 1080, "4K auto virtH");
        checkEq(vp.scale120, 120, "4K auto scale120");
        check(vp.fillParent, "4K auto fillParent");
        checkEq(vp.effectivePhysW(), 1920, "4K auto effW");
        checkEq(vp.logicalW(), 1920, "4K auto logW");
        checkNear(vp.dispPxPerLogicalPx(), 2.0f, 0.001f, "4K auto dplp");

        /* 4K under NATIVE_1X -> native 1x */
        vp = ExternalDisplayLogic.computeExternalViewport(ExternalDisplayLogic.MODE_NATIVE_1X, 3840, 2160);
        checkEq(vp.virtW, 0, "4K native1x virtW");
        checkEq(vp.virtH, 0, "4K native1x virtH");
        checkEq(vp.scale120, 120, "4K native1x scale120");
        checkEq(vp.logicalW(), 3840, "4K native1x logW");
        checkNear(vp.dispPxPerLogicalPx(), 1.0f, 0.001f, "4K native1x dplp");

        /* 4K under NATIVE_2X -> native 2x */
        vp = ExternalDisplayLogic.computeExternalViewport(ExternalDisplayLogic.MODE_NATIVE_2X, 3840, 2160);
        checkEq(vp.virtW, 0, "4K native2x virtW");
        checkEq(vp.virtH, 0, "4K native2x virtH");
        checkEq(vp.scale120, 240, "4K native2x scale120");
        checkEq(vp.logicalW(), 1920, "4K native2x logW");
        checkEq(vp.logicalH(), 1080, "4K native2x logH");
        checkNear(vp.dispPxPerLogicalPx(), 2.0f, 0.001f, "4K native2x dplp");

        /* 21:9 ultrawide 3440x1440 under 1080P_FIT -> 2580x1080 (zero black bars, even dims) */
        vp = ExternalDisplayLogic.computeExternalViewport(ExternalDisplayLogic.MODE_1080P_FIT, 3440, 1440);
        checkEq(vp.virtW, 2580, "3440x1440 1080p_fit virtW");
        checkEq(vp.virtH, 1080, "3440x1440 1080p_fit virtH");
        check(vp.fillParent, "3440x1440 fillParent");
        check((vp.virtW & 1) == 0 && (vp.virtH & 1) == 0, "3440x1440 even dims");

        /* Portrait 4K 2160x3840 under 1080P_FIT -> 1080x1920 */
        vp = ExternalDisplayLogic.computeExternalViewport(ExternalDisplayLogic.MODE_1080P_FIT, 2160, 3840);
        checkEq(vp.virtW, 1080, "portrait 4K virtW");
        checkEq(vp.virtH, 1920, "portrait 4K virtH");

        /* Never upscale when shortSide <= cap */
        vp = ExternalDisplayLogic.computeExternalViewport(ExternalDisplayLogic.MODE_1080P_FIT, 1280, 720);
        checkEq(vp.virtW, 0, "720p under 1080p_fit no upscale W");
        checkEq(vp.virtH, 0, "720p under 1080p_fit no upscale H");
        vp = ExternalDisplayLogic.computeExternalViewport(ExternalDisplayLogic.MODE_720P_FIT, 1280, 720);
        checkEq(vp.virtW, 0, "720p under 720p_fit no upscale W");
        checkEq(vp.virtH, 0, "720p under 720p_fit no upscale H");

        /* 1080p under 720P_FIT -> 1280x720 */
        vp = ExternalDisplayLogic.computeExternalViewport(ExternalDisplayLogic.MODE_720P_FIT, 1920, 1080);
        checkEq(vp.virtW, 1280, "1080p 720p_fit virtW");
        checkEq(vp.virtH, 720, "1080p 720p_fit virtH");
        checkNear(vp.dispPxPerLogicalPx(), 1.5f, 0.001f, "1080p 720p_fit dplp");

        /* Super-ultrawide MAX_VIRT_LONG_PX=4096 clamp preserving aspect */
        vp = ExternalDisplayLogic.computeExternalViewport(ExternalDisplayLogic.MODE_1080P_FIT, 10000, 2000);
        checkEq(vp.virtW, ExternalDisplayLogic.MAX_VIRT_LONG_PX, "super-ultrawide long clamped to 4096");
        check(vp.virtH > 0 && vp.virtH <= 1080 && (vp.virtH & 1) == 0, "super-ultrawide short scaled even");
        checkNear((float) vp.virtW / vp.virtH, 5.0f, 0.05f, "super-ultrawide preserves aspect");

        /* Overflow-safe huge dimensions */
        vp = ExternalDisplayLogic.computeExternalViewport(ExternalDisplayLogic.MODE_1080P_FIT, 2_000_000_000, 10_000);
        checkEq(vp.virtW, ExternalDisplayLogic.MAX_VIRT_LONG_PX, "huge dim overflow-safe clamp");
        check(vp.virtH >= 2 && (vp.virtH & 1) == 0, "huge dim even short");

        /* Zero/negative dims safe */
        vp = ExternalDisplayLogic.computeExternalViewport(ExternalDisplayLogic.MODE_AUTO, 0, -5);
        checkEq(vp.viewW, 0, "zero viewW");
        checkEq(vp.viewH, 0, "neg viewH clamped");
        checkEq(vp.virtW, 0, "zero virtW");
    }

    private static void testDisplaySelection() {
        check(ExternalDisplayLogic.isSimulatedOverlayName("Overlay #1"), "Overlay #1 simulated");
        check(ExternalDisplayLogic.isSimulatedOverlayName("  overlay#2 "), "overlay#2 simulated");
        check(ExternalDisplayLogic.isSimulatedOverlayName("Simulated Secondary"), "Simulated name");
        check(!ExternalDisplayLogic.isSimulatedOverlayName("HDMI Screen"), "HDMI not simulated");
        check(!ExternalDisplayLogic.isSimulatedOverlayName(null), "null not simulated");

        ExternalDisplayLogic.DisplaySpec builtin = new ExternalDisplayLogic.DisplaySpec(
            0, "Built-in Screen", 2400, 1080, 120f, 2.75f, 400f, 400f, true, true, false);
        check(!ExternalDisplayLogic.isUsableExternalDisplay(builtin), "display 0 not external");

        ExternalDisplayLogic.DisplaySpec priv = new ExternalDisplayLogic.DisplaySpec(
            2, "scrcpy", 1920, 1080, 60f, 1f, 96f, 96f, true, true, true);
        check(!ExternalDisplayLogic.isUsableExternalDisplay(priv), "private display unusable");

        ExternalDisplayLogic.DisplaySpec nonPres = new ExternalDisplayLogic.DisplaySpec(
            3, "Virtual", 1920, 1080, 60f, 1f, 96f, 96f, false, true, false);
        check(!ExternalDisplayLogic.isUsableExternalDisplay(nonPres), "non-presentation unusable");

        ExternalDisplayLogic.DisplaySpec invalid = new ExternalDisplayLogic.DisplaySpec(
            4, "HDMI", 1920, 1080, 60f, 1f, 96f, 96f, true, false, false);
        check(!ExternalDisplayLogic.isUsableExternalDisplay(invalid), "invalid display unusable");

        ExternalDisplayLogic.DisplaySpec sim = new ExternalDisplayLogic.DisplaySpec(
            5, "Overlay #1", 1920, 1080, 60f, 1f, 160f, 160f, true, true, false);
        check(ExternalDisplayLogic.isUsableExternalDisplay(sim), "simulated overlay ALWAYS usable");
        checkEq(sim.shortLabel(), "Overlay #1 (1920×1080 · 60Hz)", "shortLabel with name");

        ExternalDisplayLogic.DisplaySpec unnamed = new ExternalDisplayLogic.DisplaySpec(
            6, "", 2560, 1440, 144f, 1f, 109f, 109f, true, true, false);
        checkEq(unnamed.shortLabel(), "2560×1440 · 144Hz", "shortLabel without name");

        /* Priority: hardware > simulated overlay */
        ExternalDisplayLogic.DisplaySpec hwPortrait = new ExternalDisplayLogic.DisplaySpec(
            7, "USB-C Portrait", 1080, 1920, 60f, 1f, 96f, 96f, true, true, false);
        ExternalDisplayLogic.DisplaySpec sim4k120 = new ExternalDisplayLogic.DisplaySpec(
            8, "Overlay #2", 3840, 2160, 120f, 2f, 160f, 160f, true, true, false);
        ExternalDisplayLogic.DisplaySpec picked = ExternalDisplayLogic.selectBestDisplay(
            Arrays.asList(sim4k120, hwPortrait), -1);
        checkEq(picked.displayId, 7, "hardware beats simulated overlay");

        /* Priority: landscape > portrait */
        ExternalDisplayLogic.DisplaySpec hwLand60 = new ExternalDisplayLogic.DisplaySpec(
            9, "HDMI 1080p", 1920, 1080, 60f, 1f, 96f, 96f, true, true, false);
        picked = ExternalDisplayLogic.selectBestDisplay(Arrays.asList(hwPortrait, hwLand60), -1);
        checkEq(picked.displayId, 9, "landscape beats portrait");

        /* Priority: higher Hz > larger area */
        ExternalDisplayLogic.DisplaySpec hw1080p120 = new ExternalDisplayLogic.DisplaySpec(
            10, "HDMI 120Hz", 1920, 1080, 120f, 1f, 96f, 96f, true, true, false);
        ExternalDisplayLogic.DisplaySpec hw4k60 = new ExternalDisplayLogic.DisplaySpec(
            11, "HDMI 4K", 3840, 2160, 60f, 2f, 160f, 160f, true, true, false);
        picked = ExternalDisplayLogic.selectBestDisplay(Arrays.asList(hw4k60, hw1080p120), -1);
        checkEq(picked.displayId, 10, "higher Hz beats lower Hz");

        /* Priority: same Hz (within 0.5Hz) -> larger area */
        ExternalDisplayLogic.DisplaySpec hw1080p5994 = new ExternalDisplayLogic.DisplaySpec(
            12, "HDMI 59.94", 1920, 1080, 59.94f, 1f, 96f, 96f, true, true, false);
        picked = ExternalDisplayLogic.selectBestDisplay(Arrays.asList(hw1080p5994, hw4k60), -1);
        checkEq(picked.displayId, 11, "larger area wins when Hz within 0.5Hz");

        /* Preferred display ID wins when usable, ignored when unusable */
        picked = ExternalDisplayLogic.selectBestDisplay(Arrays.asList(hw1080p120, sim4k120), 8);
        checkEq(picked.displayId, 8, "preferred displayId wins even if simulated");
        picked = ExternalDisplayLogic.selectBestDisplay(Arrays.asList(priv, sim), 2);
        checkEq(picked.displayId, 5, "unusable preferred falls back to usable simulated");
    }

    private static void testPhysicalMetricsSanitization() {
        checkNear(ExternalDisplayLogic.sanitizeExternalDensity(Float.NaN), 1.0f, 0.001f, "NaN density -> 1");
        checkNear(ExternalDisplayLogic.sanitizeExternalDensity(0f), 1.0f, 0.001f, "0 density -> 1");
        checkNear(ExternalDisplayLogic.sanitizeExternalDensity(-3f), 1.0f, 0.001f, "neg density -> 1");
        checkNear(ExternalDisplayLogic.sanitizeExternalDensity(0.1f), 0.5f, 0.001f, "low density clamped 0.5");
        checkNear(ExternalDisplayLogic.sanitizeExternalDensity(9.0f), 4.0f, 0.001f, "high density clamped 4.0");
        checkNear(ExternalDisplayLogic.sanitizeExternalDensity(1.5f), 1.5f, 0.001f, "valid density preserved");

        /* Valid 27" 4K monitor (~163 DPI) -> trusted */
        int[] mm = ExternalDisplayLogic.sanitizePhysicalMetrics(3840, 2160, 1920, 1080, 120, 163f, 163f);
        checkEq(mm[0], 598, "27in 4K trusted mmW");
        checkEq(mm[1], 337, "27in 4K trusted mmH");

        /* Phone-cloned DPI (440 DPI > 320) -> rejected, fallback to 96 DPI logical (1920x1080@1x -> 508x286) */
        mm = ExternalDisplayLogic.sanitizePhysicalMetrics(1920, 1080, 1920, 1080, 120, 440f, 440f);
        checkEq(mm[0], 508, "phone-cloned DPI fallback mmW");
        checkEq(mm[1], 286, "phone-cloned DPI fallback mmH");

        /* 4K@2x fallback with bogus DPI (0) -> 192 DPI -> 508x286 */
        mm = ExternalDisplayLogic.sanitizePhysicalMetrics(3840, 2160, 3840, 2160, 240, 0f, Float.NaN);
        checkEq(mm[0], 508, "4K@2x fallback mmW");
        checkEq(mm[1], 286, "4K@2x fallback mmH");

        /* Too-small diagonal (< 5 in): 720x480 at 300 DPI -> diag 2.88in -> rejected */
        mm = ExternalDisplayLogic.sanitizePhysicalMetrics(720, 480, 720, 480, 120, 300f, 300f);
        checkEq(mm[0], 191, "tiny diagonal rejected -> 96dpi mmW");
        checkEq(mm[1], 127, "tiny diagonal rejected -> 96dpi mmH");

        /* Too-large diagonal (> 120 in): 7680x4320 at 60 DPI -> diag 146.9in -> rejected */
        mm = ExternalDisplayLogic.sanitizePhysicalMetrics(7680, 4320, 1920, 1080, 120, 60f, 60f);
        checkEq(mm[0], 508, "huge diagonal rejected -> fallback mmW");
        checkEq(mm[1], 286, "huge diagonal rejected -> fallback mmH");

        /* Clamping to [100, 3000] */
        mm = ExternalDisplayLogic.sanitizePhysicalMetrics(240, 240, 240, 240, 120, 0f, 0f);
        checkEq(mm[0], 100, "mm clamped min 100");
        checkEq(mm[1], 100, "mmH clamped min 100");
        mm = ExternalDisplayLogic.sanitizePhysicalMetrics(15000, 15000, 15000, 15000, 120, 0f, 0f);
        checkEq(mm[0], 3000, "mm clamped max 3000");
        checkEq(mm[1], 3000, "mmH clamped max 3000");
    }

    private static void testResolveProjectionTarget() {
        ExternalDisplayLogic.WindowNode root = new ExternalDisplayLogic.WindowNode(
            1, 0, ExternalDisplayLogic.MODAL_EXPLICIT_FALSE, 100, false, 10);
        ExternalDisplayLogic.WindowNode legacyChild = new ExternalDisplayLogic.WindowNode(
            2, 1, ExternalDisplayLogic.MODAL_LEGACY_UNKNOWN, 100, false, 15);
        ExternalDisplayLogic.WindowNode modal1 = new ExternalDisplayLogic.WindowNode(
            3, 1, ExternalDisplayLogic.MODAL_EXPLICIT_TRUE, 100, false, 20);
        ExternalDisplayLogic.WindowNode modal2 = new ExternalDisplayLogic.WindowNode(
            4, 3, ExternalDisplayLogic.MODAL_EXPLICIT_TRUE, 100, false, 25);

        /* Legacy child does not block explicit request for parent */
        checkEq(ExternalDisplayLogic.resolveProjectionTarget(Arrays.asList(root, legacyChild), 1), 1,
            "legacy child does not block parent");

        /* Multi-level explicit modal chain resolves to deepest modal */
        checkEq(ExternalDisplayLogic.resolveProjectionTarget(Arrays.asList(root, legacyChild, modal1, modal2), 1), 4,
            "multi-level modal chain resolves to leaf");

        /* Non-X11 same-PID app-modal sibling resolves to app-modal */
        ExternalDisplayLogic.WindowNode appModal = new ExternalDisplayLogic.WindowNode(
            5, 0, ExternalDisplayLogic.MODAL_EXPLICIT_TRUE, 100, false, 30);
        checkEq(ExternalDisplayLogic.resolveProjectionTarget(Arrays.asList(root, appModal), 1), 5,
            "non-X11 same-PID app-modal blocks sibling");

        /* X11 same-PID does NOT cross-block unrelated app windows sharing xwayland-satellite PID */
        ExternalDisplayLogic.WindowNode x1 = new ExternalDisplayLogic.WindowNode(
            10, 0, ExternalDisplayLogic.MODAL_EXPLICIT_FALSE, 500, true, 10);
        ExternalDisplayLogic.WindowNode x2 = new ExternalDisplayLogic.WindowNode(
            11, 0, ExternalDisplayLogic.MODAL_EXPLICIT_TRUE, 500, true, 20);
        checkEq(ExternalDisplayLogic.resolveProjectionTarget(Arrays.asList(x1, x2), 10), 10,
            "X11 same-PID does not app-modal cross-block");

        /* Cycle guard */
        ExternalDisplayLogic.WindowNode cycA = new ExternalDisplayLogic.WindowNode(
            20, 21, ExternalDisplayLogic.MODAL_EXPLICIT_TRUE, 200, false, 10);
        ExternalDisplayLogic.WindowNode cycB = new ExternalDisplayLogic.WindowNode(
            21, 20, ExternalDisplayLogic.MODAL_EXPLICIT_TRUE, 200, false, 20);
        int cycRes = ExternalDisplayLogic.resolveProjectionTarget(Arrays.asList(cycA, cycB), 20);
        check(cycRes == 20 || cycRes == 21, "cycle guard terminates cleanly");

        /* Missing ID -> 0 */
        checkEq(ExternalDisplayLogic.resolveProjectionTarget(Arrays.asList(root), 999), 0, "missing id -> 0");
    }

    private static void testSelectNextProjectedWindow() {
        ExternalDisplayLogic.WindowNode parent = new ExternalDisplayLogic.WindowNode(
            1, 0, ExternalDisplayLogic.MODAL_LEGACY_UNKNOWN, 100, false, 10);
        ExternalDisplayLogic.WindowNode otherMru = new ExternalDisplayLogic.WindowNode(
            2, 0, ExternalDisplayLogic.MODAL_LEGACY_UNKNOWN, 200, false, 50);

        /* Parent priority beats higher MRU unrelated window */
        checkEq(ExternalDisplayLogic.selectNextProjectedWindow(Arrays.asList(parent, otherMru), 1), 1,
            "closed dialog returns to parent over MRU");

        /* Parent still blocked by another explicit modal -> lands on that modal */
        ExternalDisplayLogic.WindowNode siblingModal = new ExternalDisplayLogic.WindowNode(
            3, 1, ExternalDisplayLogic.MODAL_EXPLICIT_TRUE, 100, false, 30);
        checkEq(ExternalDisplayLogic.selectNextProjectedWindow(Arrays.asList(parent, otherMru, siblingModal), 1), 3,
            "parent priority respects remaining modal");

        /* Missing parent -> MRU fallback */
        checkEq(ExternalDisplayLogic.selectNextProjectedWindow(Arrays.asList(parent, otherMru), 99), 2,
            "missing parent falls back to MRU");

        /* Empty remaining -> 0 (idle) */
        checkEq(ExternalDisplayLogic.selectNextProjectedWindow(Collections.emptyList(), 1), 0,
            "empty remaining -> idle 0");
    }

    private static void testAutoProjectNewWindow() {
        ExternalDisplayLogic.WindowNode active = new ExternalDisplayLogic.WindowNode(
            1, 0, ExternalDisplayLogic.MODAL_LEGACY_UNKNOWN, 100, false, 10);
        ExternalDisplayLogic.WindowNode other = new ExternalDisplayLogic.WindowNode(
            2, 0, ExternalDisplayLogic.MODAL_LEGACY_UNKNOWN, 200, false, 5);
        ExternalDisplayLogic.WindowNode childOfActive = new ExternalDisplayLogic.WindowNode(
            3, 1, ExternalDisplayLogic.MODAL_LEGACY_UNKNOWN, 100, false, 20);
        ExternalDisplayLogic.WindowNode childOfOther = new ExternalDisplayLogic.WindowNode(
            4, 2, ExternalDisplayLogic.MODAL_LEGACY_UNKNOWN, 200, false, 21);
        ExternalDisplayLogic.WindowNode topNew = new ExternalDisplayLogic.WindowNode(
            5, 0, ExternalDisplayLogic.MODAL_LEGACY_UNKNOWN, 300, false, 22);
        ExternalDisplayLogic.WindowNode appModalOfActive = new ExternalDisplayLogic.WindowNode(
            6, 0, ExternalDisplayLogic.MODAL_EXPLICIT_TRUE, 100, false, 23);

        /* Idle monitor -> always auto-project */
        check(ExternalDisplayLogic.shouldAutoProjectNewWindow(
            Arrays.asList(topNew), 0, topNew, false, false), "idle auto-projects");

        /* Pending launch -> always auto-project */
        check(ExternalDisplayLogic.shouldAutoProjectNewWindow(
            Arrays.asList(active, topNew), 1, topNew, true, false), "pending launch auto-projects");

        /* Child of active window -> auto-projects even without FG */
        check(ExternalDisplayLogic.shouldAutoProjectNewWindow(
            Arrays.asList(active, childOfActive), 1, childOfActive, false, false), "child of active projects");

        /* Child of OTHER background window -> does NOT hijack active */
        check(!ExternalDisplayLogic.shouldAutoProjectNewWindow(
            Arrays.asList(active, other, childOfOther), 1, childOfOther, false, true), "child of other does not hijack");

        /* Explicit app-modal of active window -> projects even without FG */
        check(ExternalDisplayLogic.shouldAutoProjectNewWindow(
            Arrays.asList(active, appModalOfActive), 1, appModalOfActive, false, false), "app-modal of active projects");

        /* Unrelated top-level: projects when Oronix FG, suppressed when background */
        check(ExternalDisplayLogic.shouldAutoProjectNewWindow(
            Arrays.asList(active, topNew), 1, topNew, false, true), "top-level with Oronix FG projects");
        check(!ExternalDisplayLogic.shouldAutoProjectNewWindow(
            Arrays.asList(active, topNew), 1, topNew, false, false), "top-level in background suppressed");
    }

    private static void testCycleOrderAndAltTab() {
        ExternalDisplayLogic.WindowNode parent = new ExternalDisplayLogic.WindowNode(
            1, 0, ExternalDisplayLogic.MODAL_EXPLICIT_FALSE, 100, false, 10);
        ExternalDisplayLogic.WindowNode modal = new ExternalDisplayLogic.WindowNode(
            2, 1, ExternalDisplayLogic.MODAL_EXPLICIT_TRUE, 100, false, 30);
        ExternalDisplayLogic.WindowNode browser = new ExternalDisplayLogic.WindowNode(
            3, 0, ExternalDisplayLogic.MODAL_LEGACY_UNKNOWN, 200, false, 20);
        ExternalDisplayLogic.WindowNode editor = new ExternalDisplayLogic.WindowNode(
            4, 0, ExternalDisplayLogic.MODAL_LEGACY_UNKNOWN, 300, false, 5);

        /* Parent 1 is modal-blocked by 2, so buildCycleOrder MUST exclude 1 to prevent Alt+Tab loops */
        List<Integer> order = ExternalDisplayLogic.buildCycleOrder(Arrays.asList(parent, modal, browser, editor));
        checkEq(order.size(), 3, "modal-blocked parent filtered from cycle order");
        checkEq(order.get(0), 2, "cycle[0] = MRU modal 2");
        checkEq(order.get(1), 3, "cycle[1] = browser 3");
        checkEq(order.get(2), 4, "cycle[2] = editor 4");

        /* Forward cycling wraps around cleanly with zero modal trap */
        checkEq(ExternalDisplayLogic.cycleProjectedWindow(order, 2, false), 3, "forward 2->3");
        checkEq(ExternalDisplayLogic.cycleProjectedWindow(order, 3, false), 4, "forward 3->4");
        checkEq(ExternalDisplayLogic.cycleProjectedWindow(order, 4, false), 2, "forward 4->2 wrap");

        /* Reverse cycling wraps around cleanly with zero modal trap */
        checkEq(ExternalDisplayLogic.cycleProjectedWindow(order, 2, true), 4, "reverse 2->4 wrap");
        checkEq(ExternalDisplayLogic.cycleProjectedWindow(order, 4, true), 3, "reverse 4->3");
        checkEq(ExternalDisplayLogic.cycleProjectedWindow(order, 3, true), 2, "reverse 3->2");

        /* Single window & empty list & unknown current */
        checkEq(ExternalDisplayLogic.cycleProjectedWindow(Collections.singletonList(7), 7, false), 7, "single window");
        checkEq(ExternalDisplayLogic.cycleProjectedWindow(Collections.emptyList(), 7, false), 0, "empty order -> 0");
        checkEq(ExternalDisplayLogic.cycleProjectedWindow(order, 99, false), 2, "unknown current forward -> first");
        checkEq(ExternalDisplayLogic.cycleProjectedWindow(order, 99, true), 4, "unknown current reverse -> last");
    }

    private static void testDockPositionAndVisibility() {
        /* Normalization */
        checkEq(ExternalDisplayLogic.normalizeDockPos(null), ExternalDisplayLogic.DOCK_POS_BOTTOM, "null dockPos -> bottom");
        checkEq(ExternalDisplayLogic.normalizeDockPos(""), ExternalDisplayLogic.DOCK_POS_BOTTOM, "empty dockPos -> bottom");
        checkEq(ExternalDisplayLogic.normalizeDockPos("  TOP "), ExternalDisplayLogic.DOCK_POS_TOP, "trim/lower top");
        checkEq(ExternalDisplayLogic.normalizeDockPos("Left"), ExternalDisplayLogic.DOCK_POS_LEFT, "case left");
        checkEq(ExternalDisplayLogic.normalizeDockPos("RIGHT"), ExternalDisplayLogic.DOCK_POS_RIGHT, "case right");
        checkEq(ExternalDisplayLogic.normalizeDockPos("bottom"), ExternalDisplayLogic.DOCK_POS_BOTTOM, "bottom");
        checkEq(ExternalDisplayLogic.normalizeDockPos("diagonal"), ExternalDisplayLogic.DOCK_POS_BOTTOM, "unknown -> bottom");

        /* Vertical vs horizontal */
        check(!ExternalDisplayLogic.isVerticalDock(ExternalDisplayLogic.DOCK_POS_BOTTOM), "bottom not vertical");
        check(!ExternalDisplayLogic.isVerticalDock(ExternalDisplayLogic.DOCK_POS_TOP), "top not vertical");
        check(!ExternalDisplayLogic.isVerticalDock(null), "null (bottom) not vertical");
        check(ExternalDisplayLogic.isVerticalDock(ExternalDisplayLogic.DOCK_POS_LEFT), "left vertical");
        check(ExternalDisplayLogic.isVerticalDock(ExternalDisplayLogic.DOCK_POS_RIGHT), "right vertical");
        check(ExternalDisplayLogic.isVerticalDock("  LEFT "), "trimmed left vertical");

        /* shouldShowDock: windowCount <= 0 always hidden across all 4 edges */
        for (String pos : ExternalDisplayLogic.DOCK_POSITIONS) {
            check(!ExternalDisplayLogic.shouldShowDock(0, pos, false, false), "0 wins portrait no-ime " + pos);
            check(!ExternalDisplayLogic.shouldShowDock(-1, pos, true, false), "-1 wins landscape no-ime " + pos);
            check(!ExternalDisplayLogic.shouldShowDock(0, pos, false, true), "0 wins portrait ime " + pos);
            check(!ExternalDisplayLogic.shouldShowDock(0, pos, true, true), "0 wins landscape ime " + pos);
        }

        /* shouldShowDock: IME hidden -> shown on all 4 edges in both portrait & landscape */
        for (String pos : ExternalDisplayLogic.DOCK_POSITIONS) {
            check(ExternalDisplayLogic.shouldShowDock(1, pos, false, false), "portrait no-ime " + pos);
            check(ExternalDisplayLogic.shouldShowDock(3, pos, true, false), "landscape no-ime " + pos);
        }

        /* shouldShowDock: landscape + IME -> hidden on ALL 4 edges in narrow mode */
        for (String pos : ExternalDisplayLogic.DOCK_POSITIONS) {
            check(!ExternalDisplayLogic.shouldShowDock(2, pos, true, true), "landscape + ime hides " + pos);
            check(!ExternalDisplayLogic.shouldShowDock(2, pos, true, false, true), "narrow landscape + ime hides " + pos);
        }

        /* shouldShowDock: wide landscape + IME -> preserves left/right vertical dock, hides top/bottom */
        check(ExternalDisplayLogic.shouldShowDock(2, ExternalDisplayLogic.DOCK_POS_LEFT, true, true, true),
            "wide landscape + ime keeps left dock");
        check(ExternalDisplayLogic.shouldShowDock(2, ExternalDisplayLogic.DOCK_POS_RIGHT, true, true, true),
            "wide landscape + ime keeps right dock");
        check(!ExternalDisplayLogic.shouldShowDock(2, ExternalDisplayLogic.DOCK_POS_BOTTOM, true, true, true),
            "wide landscape + ime hides bottom dock");
        check(!ExternalDisplayLogic.shouldShowDock(2, ExternalDisplayLogic.DOCK_POS_TOP, true, true, true),
            "wide landscape + ime hides top dock");

        /* isWideLandscapeLayout */
        check(!ExternalDisplayLogic.isWideLandscapeLayout(640, false), "portrait 640dp not wide landscape");
        check(!ExternalDisplayLogic.isWideLandscapeLayout(639, true), "landscape 639dp not wide landscape");
        check(ExternalDisplayLogic.isWideLandscapeLayout(640, true), "landscape 640dp is wide landscape");
        check(ExternalDisplayLogic.isWideLandscapeLayout(900, true), "landscape 900dp is wide landscape");

        /* shouldShowDock: portrait + IME -> hides ONLY bottom (and invalid/null), keeps top/left/right */
        check(!ExternalDisplayLogic.shouldShowDock(2, ExternalDisplayLogic.DOCK_POS_BOTTOM, false, true),
            "portrait + ime hides bottom");
        check(!ExternalDisplayLogic.shouldShowDock(2, null, false, true),
            "portrait + ime hides null (normalized bottom)");
        check(ExternalDisplayLogic.shouldShowDock(2, ExternalDisplayLogic.DOCK_POS_TOP, false, true),
            "portrait + ime keeps top");
        check(ExternalDisplayLogic.shouldShowDock(2, ExternalDisplayLogic.DOCK_POS_LEFT, false, true),
            "portrait + ime keeps left");
        check(ExternalDisplayLogic.shouldShowDock(2, ExternalDisplayLogic.DOCK_POS_RIGHT, false, true),
            "portrait + ime keeps right");
    }

    private static void testDockLabelsAndDisambiguation() {
        checkEq(ExternalDisplayLogic.computeDockLabels(null).size(), 0, "null list -> empty");
        checkEq(ExternalDisplayLogic.computeDockLabels(Collections.emptyList()).size(), 0, "empty list -> empty");

        /* Single Dolphin window -> clean app name */
        ExternalDisplayLogic.DockWindowInfo dolphin1 = new ExternalDisplayLogic.DockWindowInfo(
            1, "Home \u2014 Dolphin", "org.kde.dolphin", "org.kde.dolphin.desktop", 0, false, true);
        List<String> singleDolphin = ExternalDisplayLogic.computeDockLabels(Collections.singletonList(dolphin1));
        checkEq(singleDolphin.size(), 1, "single dolphin size");
        checkEq(singleDolphin.get(0), "Dolphin", "single dolphin extracts app name");
        checkEq(ExternalDisplayLogic.dockMonogramSeed(dolphin1), "Dolphin", "monogram seed single dolphin");

        /* Multi Dolphin where win #2 has missing appKey -> same group via normalized appId! */
        ExternalDisplayLogic.DockWindowInfo dolphin2 = new ExternalDisplayLogic.DockWindowInfo(
            2, "/ \u2014 Dolphin", "org.kde.dolphin", "", 0, false, false);
        List<String> multiDolphin = ExternalDisplayLogic.computeDockLabels(Arrays.asList(dolphin1, dolphin2));
        checkEq(multiDolphin.size(), 2, "multi dolphin size");
        checkEq(multiDolphin.get(0), "Home", "multi dolphin[0]");
        checkEq(multiDolphin.get(1), "/", "multi dolphin[1]");
        checkEq(ExternalDisplayLogic.dockMonogramSeed(dolphin2), "Dolphin", "monogram seed for '/ — Dolphin' is Dolphin, never '/'");

        /* Raw '/' title with appId fallback -> monogram seed never raw '/' */
        ExternalDisplayLogic.DockWindowInfo rawSlashWithId = new ExternalDisplayLogic.DockWindowInfo(
            3, "/", "org.kde.dolphin", "", 0, false, false);
        checkEq(ExternalDisplayLogic.dockMonogramSeed(rawSlashWithId), "Dolphin", "raw slash falls back to appId");
        ExternalDisplayLogic.DockWindowInfo rawSlashNoId = new ExternalDisplayLogic.DockWindowInfo(
            4, "/", "", "", 0, false, false);
        check(!"/".equals(ExternalDisplayLogic.dockMonogramSeed(rawSlashNoId)), "raw slash without appId never '/'");

        /* VS Code shared workspace strip */
        ExternalDisplayLogic.DockWindowInfo code1 = new ExternalDisplayLogic.DockWindowInfo(
            10, "Main.java - wmdroid - Visual Studio Code", "code", "code.desktop", 0, false, true);
        ExternalDisplayLogic.DockWindowInfo code2 = new ExternalDisplayLogic.DockWindowInfo(
            11, "Test.java - wmdroid - Visual Studio Code", "code", "", 0, false, false);
        List<String> codeLabels = ExternalDisplayLogic.computeDockLabels(Arrays.asList(code1, code2));
        checkEq(codeLabels.get(0), "Main.java", "vscode shared workspace stripped[0]");
        checkEq(codeLabels.get(1), "Test.java", "vscode shared workspace stripped[1]");
        checkEq(ExternalDisplayLogic.dockMonogramSeed(code1), "Visual Studio Code", "vscode monogram seed");

        /* En-dash separator (single & multi) */
        ExternalDisplayLogic.DockWindowInfo kate1 = new ExternalDisplayLogic.DockWindowInfo(
            20, "Notes \u2013 Kate", "org.kde.kate", "org.kde.kate.desktop", 0, false, true);
        ExternalDisplayLogic.DockWindowInfo kate2 = new ExternalDisplayLogic.DockWindowInfo(
            21, "TODO \u2013 Kate", "org.kde.kate.desktop", "", 0, false, false);
        checkEq(ExternalDisplayLogic.computeDockLabels(Collections.singletonList(kate1)).get(0), "Kate", "en-dash single");
        List<String> kateLabels = ExternalDisplayLogic.computeDockLabels(Arrays.asList(kate1, kate2));
        checkEq(kateLabels.get(0), "Notes", "en-dash multi[0]");
        checkEq(kateLabels.get(1), "TODO", "en-dash multi[1]");

        /* Colon prefix (single & multi) */
        ExternalDisplayLogic.DockWindowInfo termSingle = new ExternalDisplayLogic.DockWindowInfo(
            30, "Terminal: /home/user", "org.gnome.Terminal", "", 0, false, true);
        checkEq(ExternalDisplayLogic.computeDockLabels(Collections.singletonList(termSingle)).get(0),
            "Terminal", "colon single extracts app name");
        checkEq(ExternalDisplayLogic.dockMonogramSeed(termSingle), "Terminal", "colon monogram seed");
        ExternalDisplayLogic.DockWindowInfo term1 = new ExternalDisplayLogic.DockWindowInfo(
            31, "Terminal: ~", "foot", "", 0, false, true);
        ExternalDisplayLogic.DockWindowInfo term2 = new ExternalDisplayLogic.DockWindowInfo(
            32, "Terminal: /etc", "foot", "", 0, false, false);
        List<String> termLabels = ExternalDisplayLogic.computeDockLabels(Arrays.asList(term1, term2));
        checkEq(termLabels.get(0), "~", "colon multi[0]");
        checkEq(termLabels.get(1), "/etc", "colon multi[1]");

        /* Identical title collision fallback appends " #2", " #3" */
        ExternalDisplayLogic.DockWindowInfo dup1 = new ExternalDisplayLogic.DockWindowInfo(
            40, "Home \u2014 Dolphin", "org.kde.dolphin", "org.kde.dolphin.desktop", 0, false, true);
        ExternalDisplayLogic.DockWindowInfo dup2 = new ExternalDisplayLogic.DockWindowInfo(
            41, "Home \u2014 Dolphin", "org.kde.dolphin", "", 0, false, false);
        ExternalDisplayLogic.DockWindowInfo dup3 = new ExternalDisplayLogic.DockWindowInfo(
            42, "Home \u2014 Dolphin", "org.kde.dolphin", "", 0, false, false);
        List<String> dupLabels = ExternalDisplayLogic.computeDockLabels(Arrays.asList(dup1, dup2, dup3));
        checkEq(dupLabels.get(0), "Home", "collision[0]");
        checkEq(dupLabels.get(1), "Home #2", "collision[1] -> #2");
        checkEq(dupLabels.get(2), "Home #3", "collision[2] -> #3");

        /* Empty title fallbacks: appId last dot-segment -> appKey last dot-segment -> #winId */
        ExternalDisplayLogic.DockWindowInfo emptyWithId = new ExternalDisplayLogic.DockWindowInfo(
            50, "", "org.kde.dolphin", "", 0, false, false);
        ExternalDisplayLogic.DockWindowInfo emptyWithKey = new ExternalDisplayLogic.DockWindowInfo(
            51, "", "", "org.kde.konsole.desktop", 0, false, false);
        ExternalDisplayLogic.DockWindowInfo emptyBare = new ExternalDisplayLogic.DockWindowInfo(
            52, "", "", "", 0, false, false);
        List<String> emptyLabels = ExternalDisplayLogic.computeDockLabels(
            Arrays.asList(emptyWithId, emptyWithKey, emptyBare));
        checkEq(emptyLabels.get(0), "Dolphin", "empty title -> prettified appId");
        checkEq(emptyLabels.get(1), "Konsole", "empty title -> prettified appKey");
        checkEq(emptyLabels.get(2), "#52", "empty title bare -> #winId");

        /* Parent group inheritance + trailing dash fallback without appId/appKey */
        ExternalDisplayLogic.DockWindowInfo parentWin = new ExternalDisplayLogic.DockWindowInfo(
            60, "Home \u2014 Dolphin", "org.kde.dolphin", "org.kde.dolphin.desktop", 0, false, false);
        ExternalDisplayLogic.DockWindowInfo childModal = new ExternalDisplayLogic.DockWindowInfo(
            61, "Open File", "", "", 60, true, true);
        List<String> pcLabels = ExternalDisplayLogic.computeDockLabels(Arrays.asList(parentWin, childModal));
        checkEq(pcLabels.get(0), "Home", "parent grouped with child dialog");
        checkEq(pcLabels.get(1), "Open File", "child modal keeps dialog title");

        ExternalDisplayLogic.DockWindowInfo dashOnly1 = new ExternalDisplayLogic.DockWindowInfo(
            70, "Report.odt \u2014 LibreOffice", "", "", 0, false, true);
        ExternalDisplayLogic.DockWindowInfo dashOnly2 = new ExternalDisplayLogic.DockWindowInfo(
            71, "Budget.ods \u2014 LibreOffice", "", "", 0, false, false);
        List<String> dashLabels = ExternalDisplayLogic.computeDockLabels(Arrays.asList(dashOnly1, dashOnly2));
        checkEq(dashLabels.get(0), "Report.odt", "trailing dash group fallback[0]");
        checkEq(dashLabels.get(1), "Budget.ods", "trailing dash group fallback[1]");
    }

    private static void testDockActions() {
        ExternalDisplayLogic.DockWindowInfo activeWin = new ExternalDisplayLogic.DockWindowInfo(
            1, "Home \u2014 Dolphin", "org.kde.dolphin", "org.kde.dolphin.desktop", 0, false, true);
        List<ExternalDisplayLogic.DockMenuAction> acts =
            ExternalDisplayLogic.buildDockWindowActions(activeWin);
        checkEq(acts.size(), 2, "2 dock window actions (position configured only in Settings)");

        checkEq(acts.get(0).id, ExternalDisplayLogic.DOCK_ACT_SWITCH, "act[0] = SWITCH");
        checkEq(acts.get(0).group, ExternalDisplayLogic.DOCK_GROUP_WINDOW, "act[0] group WINDOW");
        check(acts.get(0).checked, "act[0] checked when active");
        check(acts.get(0).enabled, "act[0] enabled");
        check(!acts.get(0).destructive, "act[0] not destructive");

        checkEq(acts.get(1).id, ExternalDisplayLogic.DOCK_ACT_CLOSE, "act[1] = CLOSE");
        checkEq(acts.get(1).group, ExternalDisplayLogic.DOCK_GROUP_DANGER, "act[1] group DANGER");
        check(!acts.get(1).checked, "act[1] not checked");
        check(acts.get(1).enabled, "act[1] enabled");
        check(acts.get(1).destructive, "act[1] destructive");

        /* Inactive window & invalid window */
        ExternalDisplayLogic.DockWindowInfo inactiveWin = new ExternalDisplayLogic.DockWindowInfo(
            2, "Kate", "org.kde.kate", "", 0, false, false);
        List<ExternalDisplayLogic.DockMenuAction> acts2 =
            ExternalDisplayLogic.buildDockWindowActions(inactiveWin);
        checkEq(acts2.size(), 2, "inactive window has 2 actions");
        check(!acts2.get(0).checked, "SWITCH unchecked when inactive");
        check(acts2.get(0).enabled, "SWITCH enabled when valid winId");

        List<ExternalDisplayLogic.DockMenuAction> actsNull =
            ExternalDisplayLogic.buildDockWindowActions(null);
        checkEq(actsNull.size(), 2, "null window returns disabled actions");
        check(!actsNull.get(0).enabled, "SWITCH disabled for null");
        check(!actsNull.get(1).enabled, "CLOSE disabled for null");
    }

    private static void testLauncherInstanceSelection() {
        checkEq(ExternalDisplayLogic.orderLauncherInstances(null).size(), 0, "null instances -> empty");
        checkEq(ExternalDisplayLogic.orderLauncherInstances(Collections.emptyList()).size(), 0, "empty instances -> empty");
        checkEq(ExternalDisplayLogic.selectDefaultLauncherInstanceId(null, "a", "b"), "", "null instances -> empty id");

        ExternalDisplayLogic.LauncherInstanceInfo stopped1 =
            new ExternalDisplayLogic.LauncherInstanceInfo("dev", "Dev", false);
        ExternalDisplayLogic.LauncherInstanceInfo running1 =
            new ExternalDisplayLogic.LauncherInstanceInfo("nix", "Nix", true);
        ExternalDisplayLogic.LauncherInstanceInfo stopped2 =
            new ExternalDisplayLogic.LauncherInstanceInfo("art", "Art", false);
        ExternalDisplayLogic.LauncherInstanceInfo running2 =
            new ExternalDisplayLogic.LauncherInstanceInfo("work", "Work", true);
        ExternalDisplayLogic.LauncherInstanceInfo emptyId =
            new ExternalDisplayLogic.LauncherInstanceInfo("", "Bad", true);

        List<ExternalDisplayLogic.LauncherInstanceInfo> raw =
            Arrays.asList(stopped1, running1, null, emptyId, stopped2, running2);

        /* Ordering: running first (preserving order), then stopped (preserving order), filtering invalid */
        List<ExternalDisplayLogic.LauncherInstanceInfo> ordered =
            ExternalDisplayLogic.orderLauncherInstances(raw);
        checkEq(ordered.size(), 4, "ordered filters null/empty");
        checkEq(ordered.get(0).id, "nix", "ordered[0] first running");
        checkEq(ordered.get(1).id, "work", "ordered[1] second running");
        checkEq(ordered.get(2).id, "dev", "ordered[2] first stopped");
        checkEq(ordered.get(3).id, "art", "ordered[3] second stopped");

        /* Default selection: prefers running active-window instance over last-selected & first-running */
        checkEq(ExternalDisplayLogic.selectDefaultLauncherInstanceId(ordered, "work", "nix"), "work",
            "active running instance wins");
        /* Active window instance stopped or missing -> prefers last-selected running instance */
        checkEq(ExternalDisplayLogic.selectDefaultLauncherInstanceId(ordered, "dev", "work"), "work",
            "running last-selected beats stopped active");
        checkEq(ExternalDisplayLogic.selectDefaultLauncherInstanceId(ordered, "", "work"), "work",
            "running last-selected when no active window");
        /* Neither active nor last-selected is running -> first running instance */
        checkEq(ExternalDisplayLogic.selectDefaultLauncherInstanceId(ordered, "dev", "art"), "nix",
            "first running beats stopped active & last");
        checkEq(ExternalDisplayLogic.selectDefaultLauncherInstanceId(ordered, "", ""), "nix",
            "first running when no hints");

        /* All instances stopped -> falls back to active, then last-selected, then first installed */
        List<ExternalDisplayLogic.LauncherInstanceInfo> allStopped = Arrays.asList(stopped1, stopped2);
        checkEq(ExternalDisplayLogic.selectDefaultLauncherInstanceId(allStopped, "art", "dev"), "art",
            "all stopped: active window instance");
        checkEq(ExternalDisplayLogic.selectDefaultLauncherInstanceId(allStopped, "", "art"), "art",
            "all stopped: last-selected instance");
        checkEq(ExternalDisplayLogic.selectDefaultLauncherInstanceId(allStopped, "missing", "missing2"), "dev",
            "all stopped: first installed fallback");
    }

    private static void testHwKbdAndFileDialogModes() {
        /* normalizeHwKbdMode */
        checkEq(ExternalDisplayLogic.normalizeHwKbdMode(null), ExternalDisplayLogic.HW_KBD_DIRECT, "null hwKbd -> direct");
        checkEq(ExternalDisplayLogic.normalizeHwKbdMode(""), ExternalDisplayLogic.HW_KBD_DIRECT, "empty hwKbd -> direct");
        checkEq(ExternalDisplayLogic.normalizeHwKbdMode("DIRECT"), ExternalDisplayLogic.HW_KBD_DIRECT, "direct");
        checkEq(ExternalDisplayLogic.normalizeHwKbdMode("  ANDROID_IME "), ExternalDisplayLogic.HW_KBD_ANDROID_IME,
            "trim/lower android_ime");
        checkEq(ExternalDisplayLogic.normalizeHwKbdMode("bogus"), ExternalDisplayLogic.HW_KBD_DIRECT, "bogus -> direct");

        /* normalizeFileDialogMode */
        checkEq(ExternalDisplayLogic.normalizeFileDialogMode(null), ExternalDisplayLogic.FILE_DIALOG_LINUX_NATIVE,
            "null fileDialog -> linux_native");
        checkEq(ExternalDisplayLogic.normalizeFileDialogMode("  LINUX_NATIVE "), ExternalDisplayLogic.FILE_DIALOG_LINUX_NATIVE,
            "trim/lower linux_native");
        checkEq(ExternalDisplayLogic.normalizeFileDialogMode("android_saf"), ExternalDisplayLogic.FILE_DIALOG_ANDROID_SAF,
            "android_saf");
        checkEq(ExternalDisplayLogic.normalizeFileDialogMode("  ANDROID_SAF "), ExternalDisplayLogic.FILE_DIALOG_ANDROID_SAF,
            "trim/lower android_saf");
        checkEq(ExternalDisplayLogic.normalizeFileDialogMode("unknown"), ExternalDisplayLogic.FILE_DIALOG_LINUX_NATIVE,
            "unknown -> linux_native");

        /* migrateFileDialogMode */
        checkEq(ExternalDisplayLogic.migrateFileDialogMode(false, "", false, ""),
            ExternalDisplayLogic.FILE_DIALOG_LINUX_NATIVE, "fresh install defaults to linux_native");
        checkEq(ExternalDisplayLogic.migrateFileDialogMode(false, "", true, ExternalDisplayLogic.FILE_DIALOG_ANDROID_SAF),
            ExternalDisplayLogic.FILE_DIALOG_ANDROID_SAF, "legacy android_saf preserved on migration");
        checkEq(ExternalDisplayLogic.migrateFileDialogMode(false, "", true, ExternalDisplayLogic.FILE_DIALOG_LINUX_NATIVE),
            ExternalDisplayLogic.FILE_DIALOG_LINUX_NATIVE, "legacy linux_native preserved on migration");
        checkEq(ExternalDisplayLogic.migrateFileDialogMode(true, ExternalDisplayLogic.FILE_DIALOG_LINUX_NATIVE,
                true, ExternalDisplayLogic.FILE_DIALOG_ANDROID_SAF),
            ExternalDisplayLogic.FILE_DIALOG_LINUX_NATIVE, "global key overrides legacy key");
        checkEq(ExternalDisplayLogic.migrateFileDialogMode(true, ExternalDisplayLogic.FILE_DIALOG_ANDROID_SAF,
                false, ""),
            ExternalDisplayLogic.FILE_DIALOG_ANDROID_SAF, "global android_saf honored");
        checkEq(ExternalDisplayLogic.migrateFileDialogMode(true, "bogus", true, ExternalDisplayLogic.FILE_DIALOG_ANDROID_SAF),
            ExternalDisplayLogic.FILE_DIALOG_LINUX_NATIVE, "invalid global normalizes to linux_native");

        /* Modal file-dialog lifting matrix for GTK4, Qt6, GTK3, and Chromium/Electron */
        ExternalDisplayLogic.WindowNode unrelatedHighMru = new ExternalDisplayLogic.WindowNode(
            99, 0, ExternalDisplayLogic.MODAL_EXPLICIT_FALSE, 999, false, 1000);

        /* 1. GTK4 (Wayland xdg-dialog-v1 window-modal: parentWinId=main, MODAL_EXPLICIT_TRUE) */
        ExternalDisplayLogic.WindowNode gtk4Main = new ExternalDisplayLogic.WindowNode(
            101, 0, ExternalDisplayLogic.MODAL_EXPLICIT_FALSE, 1001, false, 10);
        ExternalDisplayLogic.WindowNode gtk4Dlg = new ExternalDisplayLogic.WindowNode(
            102, 101, ExternalDisplayLogic.MODAL_EXPLICIT_TRUE, 1001, false, 20);
        List<ExternalDisplayLogic.WindowNode> gtk4Nodes = Arrays.asList(gtk4Main, gtk4Dlg, unrelatedHighMru);
        checkEq(ExternalDisplayLogic.resolveProjectionTarget(gtk4Nodes, 101), 102, "GTK4 file dialog lifts parent");
        check(ExternalDisplayLogic.shouldAutoProjectNewWindow(gtk4Nodes, 101, gtk4Dlg, false, false),
            "GTK4 file dialog auto-projects");
        checkEq(ExternalDisplayLogic.selectNextProjectedWindow(Arrays.asList(gtk4Main, unrelatedHighMru), 101), 101,
            "GTK4 dialog close returns to main window over higher-MRU unrelated");

        /* 2. Qt6 (Wayland app-modal QFileDialog: parentWinId=0, same PID, !isX11, MODAL_EXPLICIT_TRUE) */
        ExternalDisplayLogic.WindowNode qt6Main = new ExternalDisplayLogic.WindowNode(
            201, 0, ExternalDisplayLogic.MODAL_EXPLICIT_FALSE, 2001, false, 10);
        ExternalDisplayLogic.WindowNode qt6AppModal = new ExternalDisplayLogic.WindowNode(
            202, 0, ExternalDisplayLogic.MODAL_EXPLICIT_TRUE, 2001, false, 20);
        List<ExternalDisplayLogic.WindowNode> qt6Nodes = Arrays.asList(qt6Main, qt6AppModal, unrelatedHighMru);
        checkEq(ExternalDisplayLogic.resolveProjectionTarget(qt6Nodes, 201), 202, "Qt6 app-modal QFileDialog lifts parent");
        check(ExternalDisplayLogic.shouldAutoProjectNewWindow(qt6Nodes, 201, qt6AppModal, false, false),
            "Qt6 app-modal QFileDialog auto-projects");

        /* 3. GTK3 (Wayland child without xdg-dialog-v1: parentWinId=main, MODAL_LEGACY_UNKNOWN) */
        ExternalDisplayLogic.WindowNode gtk3Main = new ExternalDisplayLogic.WindowNode(
            301, 0, ExternalDisplayLogic.MODAL_LEGACY_UNKNOWN, 3001, false, 10);
        ExternalDisplayLogic.WindowNode gtk3Dlg = new ExternalDisplayLogic.WindowNode(
            302, 301, ExternalDisplayLogic.MODAL_LEGACY_UNKNOWN, 3001, false, 20);
        List<ExternalDisplayLogic.WindowNode> gtk3Nodes = Arrays.asList(gtk3Main, gtk3Dlg, unrelatedHighMru);
        check(ExternalDisplayLogic.shouldAutoProjectNewWindow(gtk3Nodes, 301, gtk3Dlg, false, false),
            "GTK3 child file dialog auto-projects");
        checkEq(ExternalDisplayLogic.resolveProjectionTarget(gtk3Nodes, 301), 301,
            "GTK3 legacy child allows explicit switch back to parent");
        checkEq(ExternalDisplayLogic.selectNextProjectedWindow(Arrays.asList(gtk3Main, unrelatedHighMru), 301), 301,
            "GTK3 dialog close returns to parent");

        /* 4. Chromium/Electron (both Wayland & X11 window-modal lift parent; unrelated X11 sharing xwayland PID never cross-blocks) */
        ExternalDisplayLogic.WindowNode chromeMain = new ExternalDisplayLogic.WindowNode(
            401, 0, ExternalDisplayLogic.MODAL_EXPLICIT_FALSE, 4001, true, 10);
        ExternalDisplayLogic.WindowNode chromeDlg = new ExternalDisplayLogic.WindowNode(
            402, 401, ExternalDisplayLogic.MODAL_EXPLICIT_TRUE, 4001, true, 20);
        ExternalDisplayLogic.WindowNode otherX11App = new ExternalDisplayLogic.WindowNode(
            403, 0, ExternalDisplayLogic.MODAL_EXPLICIT_FALSE, 4001, true, 15);
        ExternalDisplayLogic.WindowNode otherX11AppModal = new ExternalDisplayLogic.WindowNode(
            404, 0, ExternalDisplayLogic.MODAL_EXPLICIT_TRUE, 4001, true, 25);
        List<ExternalDisplayLogic.WindowNode> chromeNodes = Arrays.asList(
            chromeMain, chromeDlg, otherX11App, otherX11AppModal);
        checkEq(ExternalDisplayLogic.resolveProjectionTarget(chromeNodes, 401), 402,
            "Chromium X11 window-modal file dialog lifts its parent");
        check(ExternalDisplayLogic.shouldAutoProjectNewWindow(chromeNodes, 401, chromeDlg, false, false),
            "Chromium X11 window-modal file dialog auto-projects");
        checkEq(ExternalDisplayLogic.resolveProjectionTarget(chromeNodes, 403), 403,
            "Unrelated X11 window sharing xwayland PID is never hijacked by parentless X11 modal");
    }

    private static void testDesktopModeAutoYield() {
        checkEq(ExternalDisplayLogic.normalizeExtDisplayMode(null), ExternalDisplayLogic.EXT_MODE_AUTO,
            "null extMode -> auto");
        checkEq(ExternalDisplayLogic.normalizeExtDisplayMode("  PRESENTATION "), ExternalDisplayLogic.EXT_MODE_PRESENTATION,
            "trim/lower presentation");
        checkEq(ExternalDisplayLogic.normalizeExtDisplayMode("NATIVE_DESKTOP"), ExternalDisplayLogic.EXT_MODE_NATIVE_DESKTOP,
            "trim/lower native_desktop");
        checkEq(ExternalDisplayLogic.normalizeExtDisplayMode("bogus"), ExternalDisplayLogic.EXT_MODE_AUTO,
            "unknown extMode -> auto");

        /* AUTO mode yields iff any standard desktop/multi-window signal is true */
        check(!ExternalDisplayLogic.shouldAutoYieldToNativeDesktop(
            ExternalDisplayLogic.EXT_MODE_AUTO, false, false, false, false),
            "auto + plain phone -> do not yield");
        check(ExternalDisplayLogic.shouldAutoYieldToNativeDesktop(
            ExternalDisplayLogic.EXT_MODE_AUTO, true, false, false, false),
            "auto + UI_MODE_TYPE_DESK -> yield");
        check(ExternalDisplayLogic.shouldAutoYieldToNativeDesktop(
            ExternalDisplayLogic.EXT_MODE_AUTO, false, true, false, false),
            "auto + FEATURE_PC -> yield");
        check(ExternalDisplayLogic.shouldAutoYieldToNativeDesktop(
            ExternalDisplayLogic.EXT_MODE_AUTO, false, false, true, false),
            "auto + fg on external display -> yield");
        check(ExternalDisplayLogic.shouldAutoYieldToNativeDesktop(
            ExternalDisplayLogic.EXT_MODE_AUTO, false, false, false, true),
            "auto + fg in freeform/multi-window -> yield");
        check(ExternalDisplayLogic.shouldAutoYieldToNativeDesktop(
            null, true, false, false, false),
            "null mode normalizes to auto and yields on DESK");

        /* PRESENTATION mode never auto-yields */
        check(!ExternalDisplayLogic.shouldAutoYieldToNativeDesktop(
            ExternalDisplayLogic.EXT_MODE_PRESENTATION, true, true, true, true),
            "presentation force mode never yields");

        /* NATIVE_DESKTOP mode always yields */
        check(ExternalDisplayLogic.shouldAutoYieldToNativeDesktop(
            ExternalDisplayLogic.EXT_MODE_NATIVE_DESKTOP, false, false, false, false),
            "native_desktop mode always yields");
    }

    private static void testCastConflictPolicy() {
        /* Recovery target constants */
        checkEq(ExternalDisplayLogic.RECOVERY_NONE, 0, "RECOVERY_NONE == 0");
        checkEq(ExternalDisplayLogic.RECOVERY_EXTERNAL, 1, "RECOVERY_EXTERNAL == 1");
        checkEq(ExternalDisplayLogic.RECOVERY_LOCAL, 2, "RECOVERY_LOCAL == 2");
        checkEq(ExternalDisplayLogic.RECOVERY_DESKTOP, 3, "RECOVERY_DESKTOP == 3");

        /* shouldExcludeWindowFromCast (1-arg and 2-arg) */
        check(ExternalDisplayLogic.shouldExcludeWindowFromCast(true),
            "externally hosted window excluded from cast");
        check(!ExternalDisplayLogic.shouldExcludeWindowFromCast(false),
            "non-external window eligible for cast");
        check(!ExternalDisplayLogic.shouldExcludeWindowFromCast(false, false),
            "plain local window eligible for cast");
        check(ExternalDisplayLogic.shouldExcludeWindowFromCast(true, false),
            "external window excluded from cast (2-arg)");
        check(ExternalDisplayLogic.shouldExcludeWindowFromCast(false, true),
            "desktop-hosted window excluded from cast (2-arg)");
        check(ExternalDisplayLogic.shouldExcludeWindowFromCast(true, true),
            "external + desktop excluded from cast (2-arg)");

        /* shouldHandbackToLocalPhone: all 4 truth-table cases */
        check(ExternalDisplayLogic.shouldHandbackToLocalPhone(false, false),
            "no cast connected -> handback to phone");
        check(ExternalDisplayLogic.shouldHandbackToLocalPhone(false, true),
            "cast disconnected even if canAccept=true -> handback to phone");
        check(ExternalDisplayLogic.shouldHandbackToLocalPhone(true, false),
            "cast connected but full -> handback to phone");
        check(!ExternalDisplayLogic.shouldHandbackToLocalPhone(true, true),
            "cast connected with capacity -> skip local phone handback");

        /* postStreamRecoveryTarget: all 8 truth-table cases */
        checkEq(ExternalDisplayLogic.postStreamRecoveryTarget(true, false, false),
            ExternalDisplayLogic.RECOVERY_NONE, "still streaming (no hosts) -> none");
        checkEq(ExternalDisplayLogic.postStreamRecoveryTarget(true, false, true),
            ExternalDisplayLogic.RECOVERY_NONE, "still streaming (local alive) -> none");
        checkEq(ExternalDisplayLogic.postStreamRecoveryTarget(true, true, false),
            ExternalDisplayLogic.RECOVERY_NONE, "still streaming (external alive) -> none");
        checkEq(ExternalDisplayLogic.postStreamRecoveryTarget(true, true, true),
            ExternalDisplayLogic.RECOVERY_NONE, "still streaming (both alive) -> none");

        checkEq(ExternalDisplayLogic.postStreamRecoveryTarget(false, true, false),
            ExternalDisplayLogic.RECOVERY_EXTERNAL, "post-stream external alive -> external");
        checkEq(ExternalDisplayLogic.postStreamRecoveryTarget(false, true, true),
            ExternalDisplayLogic.RECOVERY_EXTERNAL, "post-stream both alive -> external takes precedence");
        checkEq(ExternalDisplayLogic.postStreamRecoveryTarget(false, false, true),
            ExternalDisplayLogic.RECOVERY_LOCAL, "post-stream local alive -> local");
        checkEq(ExternalDisplayLogic.postStreamRecoveryTarget(false, false, false),
            ExternalDisplayLogic.RECOVERY_NONE, "post-stream no live host -> none");

        /* 4-arg postStreamRecoveryTarget: exhaustive 16-case truth table */
        for (int mask = 0; mask < 16; mask++) {
            boolean streaming = (mask & 1) != 0;
            boolean extAlive = (mask & 2) != 0;
            boolean deskAlive = (mask & 4) != 0;
            boolean locAlive = (mask & 8) != 0;
            int expected = streaming ? ExternalDisplayLogic.RECOVERY_NONE
                : (extAlive ? ExternalDisplayLogic.RECOVERY_EXTERNAL
                    : (deskAlive ? ExternalDisplayLogic.RECOVERY_DESKTOP
                        : (locAlive ? ExternalDisplayLogic.RECOVERY_LOCAL
                            : ExternalDisplayLogic.RECOVERY_NONE)));
            checkEq(ExternalDisplayLogic.postStreamRecoveryTarget(streaming, extAlive, deskAlive, locAlive),
                expected, "postStreamRecoveryTarget 4-arg mask=" + mask);
        }
    }

    private static void testLocalDesktopRoutingAndConcurrency() {
        /* Named scenarios (D2 #6: single-window external stays OWNER_NONE and coexists with Aquicast) */
        check(!ExternalDisplayLogic.shouldRouteWindowToLocalDesktop(false, false, false, false, false, false),
            "desktop off + no plugin -> Rootless 1:1");
        check(!ExternalDisplayLogic.shouldRouteWindowToLocalDesktop(false, false, true, false, false, false),
            "desktop off even with plugin ready -> Rootless 1:1");
        check(!ExternalDisplayLogic.shouldRouteWindowToLocalDesktop(true, false, false, false, false, false),
            "desktop on but plugin missing/tripped -> Rootless 1:1");
        check(ExternalDisplayLogic.shouldRouteWindowToLocalDesktop(true, false, true, false, false, false),
            "desktop on + plugin ready + no cast/ext -> route to local desktop");
        check(ExternalDisplayLogic.shouldColdLaunchDesktopActivity(true, false, true, false, false, false),
            "cold launch DesktopHostActivity on first window");
        check(!ExternalDisplayLogic.shouldRouteWindowToLocalDesktop(true, true, true, true, false, false),
            "single-window external projection keeps priority over local desktop");
        check(!ExternalDisplayLogic.shouldRouteWindowToLocalDesktop(true, false, true, false, true, true),
            "connected Aquicast with capacity wins over cold-start local desktop");
        check(ExternalDisplayLogic.shouldRouteWindowToLocalDesktop(true, false, true, false, true, false),
            "full Aquicast falls back to cold-start local desktop when enabled & ready");
        check(ExternalDisplayLogic.shouldRouteWindowToLocalDesktop(false, true, false, false, true, true),
            "already-active local desktop absorbs new non-external windows over Aquicast");
        check(!ExternalDisplayLogic.shouldColdLaunchDesktopActivity(true, true, true, false, false, false),
            "already-active desktop does not cold-launch");

        /* Exhaustive 64-case truth table */
        for (int mask = 0; mask < 64; mask++) {
            boolean enabled = (mask & 1) != 0;
            boolean active = (mask & 2) != 0;
            boolean ready = (mask & 4) != 0;
            boolean extProj = (mask & 8) != 0;
            boolean castConn = (mask & 16) != 0;
            boolean castAccept = (mask & 32) != 0;
            boolean expectedRoute = !extProj && (active || (enabled && ready && !(castConn && castAccept)));
            boolean actualRoute = ExternalDisplayLogic.shouldRouteWindowToLocalDesktop(
                enabled, active, ready, extProj, castConn, castAccept);
            check(actualRoute == expectedRoute, "shouldRouteWindowToLocalDesktop mask=" + mask);
            boolean actualCold = ExternalDisplayLogic.shouldColdLaunchDesktopActivity(
                enabled, active, ready, extProj, castConn, castAccept);
            check(actualCold == (!active && expectedRoute), "shouldColdLaunchDesktopActivity mask=" + mask);
        }
    }

    private static void testStartMenuDirectTypingPolicy() {
        /* shouldStartMenuPreFocusSearch: all 4 truth-table cases */
        check(ExternalDisplayLogic.shouldStartMenuPreFocusSearch(true, true),
            "preFocus: search visible + hw keyboard -> true");
        check(!ExternalDisplayLogic.shouldStartMenuPreFocusSearch(true, false),
            "preFocus: touch-only must not pre-focus search");
        check(!ExternalDisplayLogic.shouldStartMenuPreFocusSearch(false, true),
            "preFocus: hidden search (no instances) -> false");
        check(!ExternalDisplayLogic.shouldStartMenuPreFocusSearch(false, false),
            "preFocus: hidden search + touch-only -> false");

        /* shouldStartMenuAutoFocusSearch: named real-world scenarios */
        check(ExternalDisplayLogic.shouldStartMenuAutoFocusSearch(
                true, true, false, false, true, false, false, true, false),
            "autoFocus: printable non-space (including Shift+letter) triggers focus");
        check(ExternalDisplayLogic.shouldStartMenuAutoFocusSearch(
                true, true, false, false, true, false, true, false, false),
            "autoFocus: backspace triggers focus");
        check(ExternalDisplayLogic.shouldStartMenuAutoFocusSearch(
                true, true, false, false, true, false, false, false, true),
            "autoFocus: dead-key combining accent triggers focus");
        check(!ExternalDisplayLogic.shouldStartMenuAutoFocusSearch(
                false, true, false, false, true, false, false, true, false),
            "autoFocus: menu closed -> false");
        check(!ExternalDisplayLogic.shouldStartMenuAutoFocusSearch(
                true, false, false, false, true, false, false, true, false),
            "autoFocus: search hidden -> false");
        check(!ExternalDisplayLogic.shouldStartMenuAutoFocusSearch(
                true, true, true, false, true, false, false, true, false),
            "autoFocus: search already focused -> false");
        check(!ExternalDisplayLogic.shouldStartMenuAutoFocusSearch(
                true, true, false, true, true, false, false, true, false),
            "autoFocus: virtual keyboard ignored -> false");
        check(!ExternalDisplayLogic.shouldStartMenuAutoFocusSearch(
                true, true, false, false, false, false, false, true, false),
            "autoFocus: ACTION_UP ignored -> false");
        check(!ExternalDisplayLogic.shouldStartMenuAutoFocusSearch(
                true, true, false, false, true, true, false, true, false),
            "autoFocus: disallowed modifiers (Ctrl/Alt/Meta/Sym/Fn) ignored -> false");
        check(!ExternalDisplayLogic.shouldStartMenuAutoFocusSearch(
                true, true, false, false, true, false, false, false, false),
            "autoFocus: Space/Enter/arrows/non-printable ignored -> false");

        /* Exhaustive 9-bit truth table (512 combinations) */
        for (int mask = 0; mask < 512; mask++) {
            boolean showing = (mask & 1) != 0;
            boolean searchVisible = (mask & 2) != 0;
            boolean searchFocused = (mask & 4) != 0;
            boolean isVirtual = (mask & 8) != 0;
            boolean isDown = (mask & 16) != 0;
            boolean disallowedMods = (mask & 32) != 0;
            boolean isBackspace = (mask & 64) != 0;
            boolean isPrintableNonSpace = (mask & 128) != 0;
            boolean isCombining = (mask & 256) != 0;
            boolean expected = showing && searchVisible && !searchFocused && !isVirtual
                && isDown && !disallowedMods
                && (isBackspace || isPrintableNonSpace || isCombining);
            boolean actual = ExternalDisplayLogic.shouldStartMenuAutoFocusSearch(
                showing, searchVisible, searchFocused, isVirtual,
                isDown, disallowedMods, isBackspace, isPrintableNonSpace, isCombining);
            check(actual == expected, "autoFocus truth table mask=" + mask);
        }
    }

    public static void main(String[] args) {
        testViewportPolicy();
        testDisplaySelection();
        testPhysicalMetricsSanitization();
        testResolveProjectionTarget();
        testSelectNextProjectedWindow();
        testAutoProjectNewWindow();
        testCycleOrderAndAltTab();
        testDockPositionAndVisibility();
        testDockLabelsAndDisambiguation();
        testDockActions();
        testLauncherInstanceSelection();
        testHwKbdAndFileDialogModes();
        testDesktopModeAutoYield();
        testCastConflictPolicy();
        testLocalDesktopRoutingAndConcurrency();
        testStartMenuDirectTypingPolicy();
        System.out.println("ExternalDisplayLogicTest: " + passed + " checks passed");
    }
}
