package today.honkai.oronix;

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

    public static void main(String[] args) {
        testViewportPolicy();
        testDisplaySelection();
        testPhysicalMetricsSanitization();
        testResolveProjectionTarget();
        testSelectNextProjectedWindow();
        testAutoProjectNewWindow();
        testCycleOrderAndAltTab();
        System.out.println("ExternalDisplayLogicTest: " + passed + " checks passed");
    }
}
