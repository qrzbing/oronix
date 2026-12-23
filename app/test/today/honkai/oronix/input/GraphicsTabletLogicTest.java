package today.honkai.oronix.input;

import today.honkai.oronix.display.ExternalDisplayLogic;
public final class GraphicsTabletLogicTest {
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

    private static void testConstantsAndNormalizers() {
        /* Mode constants & normalizeMode */
        checkEq(GraphicsTabletLogic.DEFAULT_MODE, GraphicsTabletLogic.MODE_HYBRID, "default mode is hybrid");
        checkEq(GraphicsTabletLogic.MODES.length, 3, "3 tablet modes");
        checkEq(GraphicsTabletLogic.MODES[0], GraphicsTabletLogic.MODE_HYBRID, "modes[0]");
        checkEq(GraphicsTabletLogic.MODES[1], GraphicsTabletLogic.MODE_PEN_ONLY, "modes[1]");
        checkEq(GraphicsTabletLogic.MODES[2], GraphicsTabletLogic.MODE_OFF, "modes[2]");

        checkEq(GraphicsTabletLogic.normalizeMode(null), GraphicsTabletLogic.MODE_HYBRID, "null mode -> hybrid");
        checkEq(GraphicsTabletLogic.normalizeMode(""), GraphicsTabletLogic.MODE_HYBRID, "empty mode -> hybrid");
        checkEq(GraphicsTabletLogic.normalizeMode("  OFF "), GraphicsTabletLogic.MODE_OFF, "trim/lower off");
        checkEq(GraphicsTabletLogic.normalizeMode("Pen_Only"), GraphicsTabletLogic.MODE_PEN_ONLY, "case pen_only");
        checkEq(GraphicsTabletLogic.normalizeMode("  HYBRID\t"), GraphicsTabletLogic.MODE_HYBRID, "trim/lower hybrid");
        checkEq(GraphicsTabletLogic.normalizeMode("unknown"), GraphicsTabletLogic.MODE_HYBRID, "unknown -> hybrid");

        /* Cursor style constants, normalizer, native int */
        checkEq(GraphicsTabletLogic.DEFAULT_CURSOR_STYLE, GraphicsTabletLogic.CURSOR_AUTO, "default cursor auto");
        checkEq(GraphicsTabletLogic.CURSOR_STYLES.length, 2, "2 cursor styles");
        checkEq(GraphicsTabletLogic.CURSOR_STYLES[0], GraphicsTabletLogic.CURSOR_AUTO, "cursor[0]");
        checkEq(GraphicsTabletLogic.CURSOR_STYLES[1], GraphicsTabletLogic.CURSOR_RETICLE, "cursor[1]");

        checkEq(GraphicsTabletLogic.normalizeCursorStyle(null), GraphicsTabletLogic.CURSOR_AUTO, "null cursor -> auto");
        checkEq(GraphicsTabletLogic.normalizeCursorStyle(""), GraphicsTabletLogic.CURSOR_AUTO, "empty cursor -> auto");
        checkEq(GraphicsTabletLogic.normalizeCursorStyle("  RETICLE "), GraphicsTabletLogic.CURSOR_RETICLE, "trim/lower reticle");
        checkEq(GraphicsTabletLogic.normalizeCursorStyle("AUTO"), GraphicsTabletLogic.CURSOR_AUTO, "upper auto");
        checkEq(GraphicsTabletLogic.normalizeCursorStyle("bogus"), GraphicsTabletLogic.CURSOR_AUTO, "bogus -> auto");

        checkEq(GraphicsTabletLogic.cursorStyleToNativeInt(GraphicsTabletLogic.CURSOR_AUTO), 0, "auto -> 0");
        checkEq(GraphicsTabletLogic.cursorStyleToNativeInt(GraphicsTabletLogic.CURSOR_RETICLE), 1, "reticle -> 1");
        checkEq(GraphicsTabletLogic.cursorStyleToNativeInt("  RETICLE "), 1, "trimmed reticle -> 1");
        checkEq(GraphicsTabletLogic.cursorStyleToNativeInt(null), 0, "null cursor -> 0");
        checkEq(GraphicsTabletLogic.cursorStyleToNativeInt("bogus"), 0, "bogus cursor -> 0");

        /* Area scale clamping & percent */
        checkNear(GraphicsTabletLogic.MIN_AREA_SCALE, 0.35f, 1e-6f, "min area scale");
        checkNear(GraphicsTabletLogic.MAX_AREA_SCALE, 1.0f, 1e-6f, "max area scale");
        checkNear(GraphicsTabletLogic.DEFAULT_AREA_SCALE, 1.0f, 1e-6f, "default area scale");
        checkEq(GraphicsTabletLogic.AREA_SCALE_PRESETS.length, 3, "3 area presets");
        checkNear(GraphicsTabletLogic.AREA_SCALE_PRESETS[0], 1.0f, 1e-6f, "preset 1.0");
        checkNear(GraphicsTabletLogic.AREA_SCALE_PRESETS[1], 0.75f, 1e-6f, "preset 0.75");
        checkNear(GraphicsTabletLogic.AREA_SCALE_PRESETS[2], 0.50f, 1e-6f, "preset 0.50");

        checkNear(GraphicsTabletLogic.clampAreaScale(Float.NaN), 1.0f, 1e-6f, "NaN scale -> default");
        checkNear(GraphicsTabletLogic.clampAreaScale(Float.POSITIVE_INFINITY), 1.0f, 1e-6f, "+Inf scale -> default");
        checkNear(GraphicsTabletLogic.clampAreaScale(Float.NEGATIVE_INFINITY), 1.0f, 1e-6f, "-Inf scale -> default");
        checkNear(GraphicsTabletLogic.clampAreaScale(-1.0f), 0.35f, 1e-6f, "neg scale -> min");
        checkNear(GraphicsTabletLogic.clampAreaScale(0.10f), 0.35f, 1e-6f, "low scale -> min");
        checkNear(GraphicsTabletLogic.clampAreaScale(0.35f), 0.35f, 1e-6f, "exact min");
        checkNear(GraphicsTabletLogic.clampAreaScale(0.75f), 0.75f, 1e-6f, "mid scale");
        checkNear(GraphicsTabletLogic.clampAreaScale(1.0f), 1.0f, 1e-6f, "exact max");
        checkNear(GraphicsTabletLogic.clampAreaScale(1.5f), 1.0f, 1e-6f, "high scale -> max");

        checkEq(GraphicsTabletLogic.areaScalePercent(1.0f), 100, "100%");
        checkEq(GraphicsTabletLogic.areaScalePercent(0.75f), 75, "75%");
        checkEq(GraphicsTabletLogic.areaScalePercent(0.50f), 50, "50%");
        checkEq(GraphicsTabletLogic.areaScalePercent(0.35f), 35, "35%");
        checkEq(GraphicsTabletLogic.areaScalePercent(0.1f), 35, "clamped low 35%");
        checkEq(GraphicsTabletLogic.areaScalePercent(2.0f), 100, "clamped high 100%");
        checkEq(GraphicsTabletLogic.areaScalePercent(Float.NaN), 100, "NaN -> 100%");
        checkEq(GraphicsTabletLogic.areaScalePercent(0.666f), 67, "rounded 67%");

        /* Default booleans */
        check(GraphicsTabletLogic.DEFAULT_FORCE_PROPORTIONS, "default force proportions true");
        check(!GraphicsTabletLogic.DEFAULT_LEFT_HANDED, "default left handed false");
        check(GraphicsTabletLogic.DEFAULT_HIDE_DOCK_IN_PEN_ONLY, "default hide dock in pen_only true");
    }

    private static void testModeResolutionTruthTables() {
        String[] modes = {
            GraphicsTabletLogic.MODE_OFF,
            GraphicsTabletLogic.MODE_HYBRID,
            GraphicsTabletLogic.MODE_PEN_ONLY,
            "  PEN_ONLY ",
            null,
            "bogus"
        };

        /* Exhaustive shouldShowTabletControls */
        for (int hw = 0; hw <= 1; hw++) {
            boolean hwDet = hw == 1;
            for (int seen = 0; seen <= 1; seen++) {
                boolean everSeen = seen == 1;
                for (String m : modes) {
                    boolean expected = hwDet || everSeen
                        || GraphicsTabletLogic.MODE_PEN_ONLY.equals(GraphicsTabletLogic.normalizeMode(m));
                    check(GraphicsTabletLogic.shouldShowTabletControls(hwDet, everSeen, m) == expected,
                        "shouldShowTabletControls(" + hwDet + "," + everSeen + "," + m + ")");
                }
            }
        }

        /* Exhaustive resolveEffectiveMode */
        for (int locked = 0; locked <= 1; locked++) {
            boolean penOnlyLocked = locked == 1;
            for (int avail = 0; avail <= 1; avail++) {
                boolean stylusAvailable = avail == 1;
                for (String m : modes) {
                    String expected;
                    if (penOnlyLocked) {
                        expected = GraphicsTabletLogic.MODE_PEN_ONLY;
                    } else if (!stylusAvailable) {
                        expected = GraphicsTabletLogic.MODE_OFF;
                    } else {
                        expected = GraphicsTabletLogic.normalizeMode(m);
                    }
                    checkEq(GraphicsTabletLogic.resolveEffectiveMode(m, penOnlyLocked, stylusAvailable),
                        expected,
                        "resolveEffectiveMode(" + m + "," + penOnlyLocked + "," + stylusAvailable + ")");
                }
            }
        }

        /* isTabletInputActive, isPenOnlyMode, shouldHideDock */
        check(GraphicsTabletLogic.isTabletInputActive(GraphicsTabletLogic.MODE_HYBRID), "hybrid active");
        check(GraphicsTabletLogic.isTabletInputActive(GraphicsTabletLogic.MODE_PEN_ONLY), "pen_only active");
        check(GraphicsTabletLogic.isTabletInputActive("  HYBRID "), "trimmed hybrid active");
        check(!GraphicsTabletLogic.isTabletInputActive(GraphicsTabletLogic.MODE_OFF), "off inactive");
        check(!GraphicsTabletLogic.isTabletInputActive(null), "null inactive");
        check(!GraphicsTabletLogic.isTabletInputActive("bogus"), "bogus inactive");

        check(GraphicsTabletLogic.isPenOnlyMode(GraphicsTabletLogic.MODE_PEN_ONLY), "pen_only is pen_only");
        check(GraphicsTabletLogic.isPenOnlyMode("  PEN_ONLY "), "trimmed pen_only");
        check(!GraphicsTabletLogic.isPenOnlyMode(GraphicsTabletLogic.MODE_HYBRID), "hybrid not pen_only");
        check(!GraphicsTabletLogic.isPenOnlyMode(GraphicsTabletLogic.MODE_OFF), "off not pen_only");
        check(!GraphicsTabletLogic.isPenOnlyMode(null), "null not pen_only");
        check(!GraphicsTabletLogic.isPenOnlyMode("bogus"), "bogus not pen_only");

        check(GraphicsTabletLogic.shouldHideDock(GraphicsTabletLogic.MODE_PEN_ONLY, true), "hide dock in pen_only when enabled");
        check(!GraphicsTabletLogic.shouldHideDock(GraphicsTabletLogic.MODE_PEN_ONLY, false), "keep dock in pen_only when disabled");
        check(!GraphicsTabletLogic.shouldHideDock(GraphicsTabletLogic.MODE_HYBRID, true), "keep dock in hybrid");
        check(!GraphicsTabletLogic.shouldHideDock(GraphicsTabletLogic.MODE_OFF, true), "keep dock in off");
        check(!GraphicsTabletLogic.shouldHideDock(null, true), "keep dock for null mode");
    }

    private static void testDockAwarePadInsets() {
        int[] out = new int[4];

        /* Bottom dock visible */
        GraphicsTabletLogic.computePadInsetsForDock(ExternalDisplayLogic.DOCK_POS_BOTTOM, 96, true, 24, out);
        checkEq(out[0], 24, "bottom dock L");
        checkEq(out[1], 24, "bottom dock T");
        checkEq(out[2], 24, "bottom dock R");
        checkEq(out[3], 120, "bottom dock B");

        /* Top dock visible (case/trim via ExternalDisplayLogic.normalizeDockPos) */
        GraphicsTabletLogic.computePadInsetsForDock("  TOP ", 80, true, 16, out);
        checkEq(out[0], 16, "top dock L");
        checkEq(out[1], 96, "top dock T");
        checkEq(out[2], 16, "top dock R");
        checkEq(out[3], 16, "top dock B");

        /* Left dock visible */
        GraphicsTabletLogic.computePadInsetsForDock(ExternalDisplayLogic.DOCK_POS_LEFT, 104, true, 20, out);
        checkEq(out[0], 124, "left dock L");
        checkEq(out[1], 20, "left dock T");
        checkEq(out[2], 20, "left dock R");
        checkEq(out[3], 20, "left dock B");

        /* Right dock visible */
        GraphicsTabletLogic.computePadInsetsForDock(ExternalDisplayLogic.DOCK_POS_RIGHT, 104, true, 20, out);
        checkEq(out[0], 20, "right dock L");
        checkEq(out[1], 20, "right dock T");
        checkEq(out[2], 124, "right dock R");
        checkEq(out[3], 20, "right dock B");

        /* Null / bogus dockPos defaults to bottom */
        GraphicsTabletLogic.computePadInsetsForDock(null, 60, true, 10, out);
        checkEq(out[3], 70, "null dockPos -> bottom");
        GraphicsTabletLogic.computePadInsetsForDock("diagonal", 60, true, 10, out);
        checkEq(out[3], 70, "bogus dockPos -> bottom");

        /* Dock hidden or non-positive clearance -> uniform base edge margin */
        GraphicsTabletLogic.computePadInsetsForDock(ExternalDisplayLogic.DOCK_POS_LEFT, 104, false, 24, out);
        checkEq(out[0], 24, "hidden dock L");
        checkEq(out[1], 24, "hidden dock T");
        checkEq(out[2], 24, "hidden dock R");
        checkEq(out[3], 24, "hidden dock B");

        GraphicsTabletLogic.computePadInsetsForDock(ExternalDisplayLogic.DOCK_POS_TOP, 0, true, 24, out);
        checkEq(out[1], 24, "zero clearance");
        GraphicsTabletLogic.computePadInsetsForDock(ExternalDisplayLogic.DOCK_POS_TOP, -50, true, -10, out);
        checkEq(out[0], 0, "neg margin clamped L");
        checkEq(out[1], 0, "neg margin/clearance clamped T");
        checkEq(out[2], 0, "neg margin clamped R");
        checkEq(out[3], 0, "neg margin clamped B");

        /* Null / short output array safe */
        GraphicsTabletLogic.computePadInsetsForDock(ExternalDisplayLogic.DOCK_POS_BOTTOM, 80, true, 10, null);
        GraphicsTabletLogic.computePadInsetsForDock(ExternalDisplayLogic.DOCK_POS_BOTTOM, 80, true, 10, new int[3]);
    }

    private static void testActiveRectAspectRatioAndCircleVerification() {
        GraphicsTabletLogic.ActiveRect r = new GraphicsTabletLogic.ActiveRect();
        check(!r.valid, "initial rect invalid");
        checkNear(r.width(), 0f, 1e-6f, "initial width 0");
        checkNear(r.height(), 0f, 1e-6f, "initial height 0");
        check(!r.contains(0f, 0f), "invalid rect contains(0,0) false");

        /* OnePlus Pad 7:5 (3000x2120) -> 16:9 (1920x1080), forceProportions=true, scale=1.0 */
        check(GraphicsTabletLogic.computeActiveRect(3000, 2120, 0, 0, 0, 0, 1920, 1080, true, 1.0f, r),
            "OnePlus Pad 7:5 -> 16:9 valid");
        check(r.valid, "rect valid");
        checkNear(r.left, 0f, 1e-3f, "7:5->16:9 left");
        checkNear(r.right, 3000f, 1e-3f, "7:5->16:9 right");
        checkNear(r.width(), 3000f, 1e-3f, "7:5->16:9 width");
        checkNear(r.height(), 1687.5f, 1e-3f, "7:5->16:9 height");
        checkNear(r.top, 216.25f, 1e-3f, "7:5->16:9 centered top");
        checkNear(r.bottom, 1903.75f, 1e-3f, "7:5->16:9 centered bottom");
        checkNear(r.width() / r.height(), 1920f / 1080f, 1e-5f, "7:5->16:9 exact 16:9 aspect");

        /* Circle-stays-circle verification on 3000x2120 -> 1920x1080 */
        float padCx = (r.left + r.right) * 0.5f;
        float padCy = (r.top + r.bottom) * 0.5f;
        float padRadius = 500f;
        float[] extCenter = new float[2];
        float[] extPt = new float[2];
        check(GraphicsTabletLogic.mapPadToExternal(padCx, padCy, r, 1920, 1080, false, extCenter),
            "circle center maps inside");
        float expectedExtRadius = padRadius * (1920f / 3000f);
        float minR = Float.MAX_VALUE;
        float maxR = 0f;
        for (int deg = 0; deg < 360; deg += 15) {
            double rad = Math.toRadians(deg);
            float px = padCx + (float) (padRadius * Math.cos(rad));
            float py = padCy + (float) (padRadius * Math.sin(rad));
            check(GraphicsTabletLogic.mapPadToExternal(px, py, r, 1920, 1080, false, extPt),
                "circle point deg=" + deg + " inside");
            float dist = (float) Math.hypot(extPt[0] - extCenter[0], extPt[1] - extCenter[1]);
            if (dist < minR) minR = dist;
            if (dist > maxR) maxR = dist;
        }
        /* Max eccentricity from discrete [0, W-1]/[0, H-1] endpoint mapping is < 0.25 px (< 0.1%) */
        check((maxR - minR) / expectedExtRadius < 0.002f,
            "circle stays circular on 16:9 (minR=" + minR + ", maxR=" + maxR + ")");

        /* Portrait external (1080x1920) on landscape pad (3000x2120) -> pillarboxed */
        check(GraphicsTabletLogic.computeActiveRect(3000, 2120, 0, 0, 0, 0, 1080, 1920, true, 1.0f, r),
            "landscape pad -> portrait ext valid");
        checkNear(r.height(), 2120f, 1e-3f, "portrait ext full height");
        checkNear(r.width(), 1192.5f, 1e-3f, "portrait ext pillarbox width");
        checkNear(r.left, (3000f - 1192.5f) * 0.5f, 1e-3f, "portrait ext centered X");
        checkNear(r.width() / r.height(), 1080f / 1920f, 1e-5f, "portrait ext aspect");

        /* With dock insets + areaScale (0.75 and 0.50) centered in usable box */
        int[] insets = new int[4];
        GraphicsTabletLogic.computePadInsetsForDock(ExternalDisplayLogic.DOCK_POS_BOTTOM, 120, true, 24, insets);
        check(GraphicsTabletLogic.computeActiveRect(3000, 2120,
            insets[0], insets[1], insets[2], insets[3], 1920, 1080, true, 1.0f, r), "inset full scale");
        float fullW = r.width();
        float fullH = r.height();
        float usableCx = (insets[0] + (3000f - insets[2])) * 0.5f;
        float usableCy = (insets[1] + (2120f - insets[3])) * 0.5f;
        checkNear((r.left + r.right) * 0.5f, usableCx, 1e-2f, "inset rect centered X");
        checkNear((r.top + r.bottom) * 0.5f, usableCy, 1e-2f, "inset rect centered Y");
        check(r.left >= insets[0] - 1e-3f && r.right <= 3000f - insets[2] + 1e-3f
            && r.top >= insets[1] - 1e-3f && r.bottom <= 2120f - insets[3] + 1e-3f,
            "inset rect fits within usable box");

        for (float scale : new float[]{ 0.75f, 0.50f, 0.35f }) {
            check(GraphicsTabletLogic.computeActiveRect(3000, 2120,
                insets[0], insets[1], insets[2], insets[3], 1920, 1080, true, scale, r),
                "scaled rect " + scale);
            checkNear(r.width(), fullW * scale, 1e-2f, "scaled width " + scale);
            checkNear(r.height(), fullH * scale, 1e-2f, "scaled height " + scale);
            checkNear((r.left + r.right) * 0.5f, usableCx, 1e-2f, "scaled center X " + scale);
            checkNear((r.top + r.bottom) * 0.5f, usableCy, 1e-2f, "scaled center Y " + scale);
            checkNear(r.width() / r.height(), 1920f / 1080f, 1e-4f, "scaled preserves 16:9 " + scale);
        }

        /* Out-of-range & NaN areaScale clamped cleanly */
        check(GraphicsTabletLogic.computeActiveRect(3000, 2120,
            insets[0], insets[1], insets[2], insets[3], 1920, 1080, true, 0.1f, r), "low scale clamped");
        checkNear(r.width(), fullW * 0.35f, 1e-2f, "low scale uses 0.35");
        check(GraphicsTabletLogic.computeActiveRect(3000, 2120,
            insets[0], insets[1], insets[2], insets[3], 1920, 1080, true, Float.NaN, r), "NaN scale defaults");
        checkNear(r.width(), fullW, 1e-2f, "NaN scale uses 1.0");

        /* forceProportions = false fills full usable box */
        check(GraphicsTabletLogic.computeActiveRect(3000, 2120,
            24, 24, 24, 144, 1920, 1080, false, 1.0f, r), "stretch mode valid");
        checkNear(r.left, 24f, 1e-3f, "stretch L");
        checkNear(r.top, 24f, 1e-3f, "stretch T");
        checkNear(r.right, 2976f, 1e-3f, "stretch R");
        checkNear(r.bottom, 1976f, 1e-3f, "stretch B");

        check(GraphicsTabletLogic.computeActiveRect(3000, 2120,
            24, 24, 24, 144, 1920, 1080, false, 0.5f, r), "stretch 50% valid");
        checkNear(r.width(), (3000f - 48f) * 0.5f, 1e-2f, "stretch 50% W");
        checkNear(r.height(), (2120f - 168f) * 0.5f, 1e-2f, "stretch 50% H");

        /* ActiveRect.contains & reset */
        check(r.contains(r.left, r.top), "contains top-left");
        check(r.contains(r.right, r.bottom), "contains bottom-right");
        check(!r.contains(r.left - 0.1f, r.top), "outside left");
        check(!r.contains(r.left, r.bottom + 0.1f), "outside bottom");
        check(!r.contains(Float.NaN, r.top), "NaN not contained");

        /* Degenerate / invalid bounds reset previously valid ActiveRect */
        check(!GraphicsTabletLogic.computeActiveRect(100, 100, 50, 0, 49, 0, 1920, 1080, true, 1.0f, r),
            "usableW == 1 rejected");
        check(!r.valid && r.width() == 0f && r.height() == 0f, "rejected rect reset");

        check(GraphicsTabletLogic.computeActiveRect(100, 100, 0, 0, 0, 0, 1920, 1080, true, 1.0f, r),
            "re-populate valid rect");
        check(!GraphicsTabletLogic.computeActiveRect(100, 100, 0, 50, 0, 50, 1920, 1080, true, 1.0f, r),
            "usableH == 0 rejected");
        check(!r.valid, "usableH == 0 resets rect");

        check(!GraphicsTabletLogic.computeActiveRect(0, 1000, 0, 0, 0, 0, 1920, 1080, true, 1.0f, r), "padW=0");
        check(!GraphicsTabletLogic.computeActiveRect(1000, -5, 0, 0, 0, 0, 1920, 1080, true, 1.0f, r), "padH<0");
        check(!GraphicsTabletLogic.computeActiveRect(1000, 1000, 0, 0, 0, 0, 0, 1080, true, 1.0f, r), "extW=0");
        check(!GraphicsTabletLogic.computeActiveRect(1000, 1000, 0, 0, 0, 0, 1920, -1, true, 1.0f, r), "extH<0");
        check(!GraphicsTabletLogic.computeActiveRect(1000, 1000, 0, 0, 0, 0, 1920, 1080, true, 1.0f, null), "null out");

        /* Negative insets clamped to 0 so rect never escapes pad */
        check(GraphicsTabletLogic.computeActiveRect(1000, 500, -20, -30, -40, -50, 1000, 500, false, 1.0f, r),
            "neg insets clamped");
        checkNear(r.left, 0f, 1e-4f, "neg inset L=0");
        checkNear(r.top, 0f, 1e-4f, "neg inset T=0");
        checkNear(r.right, 1000f, 1e-4f, "neg inset R=1000");
        checkNear(r.bottom, 500f, 1e-4f, "neg inset B=500");
    }

    private static void testCoordinateMappingLeftHandedAndRoundTrip() {
        GraphicsTabletLogic.ActiveRect r = new GraphicsTabletLogic.ActiveRect();
        check(GraphicsTabletLogic.computeActiveRect(3000, 2120, 24, 24, 24, 144, 1920, 1080, true, 0.75f, r),
            "setup rect");
        float[] ext = new float[2];
        float[] pad = new float[2];

        /* Corners right-handed */
        check(GraphicsTabletLogic.mapPadToExternal(r.left, r.top, r, 1920, 1080, false, ext), "TL inside");
        checkNear(ext[0], 0f, 1e-4f, "TL extX");
        checkNear(ext[1], 0f, 1e-4f, "TL extY");

        check(GraphicsTabletLogic.mapPadToExternal(r.right, r.bottom, r, 1920, 1080, false, ext), "BR inside");
        checkNear(ext[0], 1919f, 1e-4f, "BR extX");
        checkNear(ext[1], 1079f, 1e-4f, "BR extY");

        /* Corners left-handed (180 deg flip) */
        check(GraphicsTabletLogic.mapPadToExternal(r.left, r.top, r, 1920, 1080, true, ext), "LH TL inside");
        checkNear(ext[0], 1919f, 1e-4f, "LH TL -> ext BR X");
        checkNear(ext[1], 1079f, 1e-4f, "LH TL -> ext BR Y");

        check(GraphicsTabletLogic.mapPadToExternal(r.right, r.bottom, r, 1920, 1080, true, ext), "LH BR inside");
        checkNear(ext[0], 0f, 1e-4f, "LH BR -> ext TL X");
        checkNear(ext[1], 0f, 1e-4f, "LH BR -> ext TL Y");

        float qx = r.left + r.width() * 0.25f;
        float qy = r.top + r.height() * 0.75f;
        check(GraphicsTabletLogic.mapPadToExternal(qx, qy, r, 1920, 1080, true, ext), "LH quarter inside");
        checkNear(ext[0], 0.75f * 1919f, 1e-3f, "LH quarter extX");
        checkNear(ext[1], 0.25f * 1079f, 1e-3f, "LH quarter extY");

        /* Clamping outside rect returns false but writes clamped coordinates */
        check(!GraphicsTabletLogic.mapPadToExternal(r.left - 100f, r.bottom + 50f, r, 1920, 1080, false, ext),
            "outside returns false");
        checkNear(ext[0], 0f, 1e-4f, "outside clamped left -> 0");
        checkNear(ext[1], 1079f, 1e-4f, "outside clamped bottom -> 1079");

        check(!GraphicsTabletLogic.mapPadToExternal(r.left - 100f, r.bottom + 50f, r, 1920, 1080, true, ext),
            "LH outside returns false");
        checkNear(ext[0], 1919f, 1e-4f, "LH outside clamped left -> 1919");
        checkNear(ext[1], 0f, 1e-4f, "LH outside clamped bottom -> 0");

        /* Round-trip grid (both right-handed and left-handed) + monotonicity */
        for (int lh = 0; lh <= 1; lh++) {
            boolean leftHanded = lh == 1;
            float prevExtX = leftHanded ? Float.MAX_VALUE : -1f;
            for (int ix = 0; ix <= 10; ix++) {
                float u = ix / 10f;
                float px = r.left + u * r.width();
                for (int iy = 0; iy <= 10; iy++) {
                    float v = iy / 10f;
                    float py = r.top + v * r.height();
                    check(GraphicsTabletLogic.mapPadToExternal(px, py, r, 1920, 1080, leftHanded, ext),
                        "fwd grid (" + ix + "," + iy + ") lh=" + leftHanded);
                    check(GraphicsTabletLogic.mapExternalToPad(ext[0], ext[1], r, 1920, 1080, leftHanded, pad),
                        "inv grid (" + ix + "," + iy + ") lh=" + leftHanded);
                    checkNear(pad[0], px, 1e-2f, "roundtrip X (" + ix + "," + iy + ") lh=" + leftHanded);
                    checkNear(pad[1], py, 1e-2f, "roundtrip Y (" + ix + "," + iy + ") lh=" + leftHanded);
                    if (iy == 0) {
                        if (leftHanded) {
                            check(ext[0] < prevExtX, "LH strictly decreasing X");
                        } else {
                            check(ext[0] > prevExtX, "RH strictly increasing X");
                        }
                        prevExtX = ext[0];
                    }
                }
            }
        }

        /* mapExternalToPad outside display clamps and returns false */
        check(!GraphicsTabletLogic.mapExternalToPad(-10f, 2000f, r, 1920, 1080, false, pad),
            "inv outside returns false");
        checkNear(pad[0], r.left, 1e-3f, "inv clamped left");
        checkNear(pad[1], r.bottom, 1e-3f, "inv clamped bottom");

        check(!GraphicsTabletLogic.mapExternalToPad(-10f, 2000f, r, 1920, 1080, true, pad),
            "LH inv outside returns false");
        checkNear(pad[0], r.right, 1e-3f, "LH inv clamped right");
        checkNear(pad[1], r.top, 1e-3f, "LH inv clamped top");

        /* Single-pixel external display (1x1) */
        check(GraphicsTabletLogic.mapPadToExternal(r.left + 10f, r.top + 10f, r, 1, 1, false, ext), "1x1 fwd");
        checkNear(ext[0], 0f, 1e-6f, "1x1 extX=0");
        checkNear(ext[1], 0f, 1e-6f, "1x1 extY=0");
        check(GraphicsTabletLogic.mapExternalToPad(0f, 0f, r, 1, 1, false, pad), "1x1 inv inside");
        check(r.contains(pad[0], pad[1]), "1x1 inv inside rect");
        check(!GraphicsTabletLogic.mapExternalToPad(1f, 0f, r, 1, 1, false, pad), "1x1 inv outside");

        /* Invalid arguments rejected without modifying sentinel outputs */
        ext[0] = -99f;
        ext[1] = -88f;
        GraphicsTabletLogic.ActiveRect invalid = new GraphicsTabletLogic.ActiveRect();
        check(!GraphicsTabletLogic.mapPadToExternal(100f, 100f, null, 1920, 1080, false, ext), "null rect");
        check(!GraphicsTabletLogic.mapPadToExternal(100f, 100f, invalid, 1920, 1080, false, ext), "invalid rect");
        check(!GraphicsTabletLogic.mapPadToExternal(100f, 100f, r, 0, 1080, false, ext), "extW=0");
        check(!GraphicsTabletLogic.mapPadToExternal(100f, 100f, r, 1920, -1, false, ext), "extH<0");
        check(!GraphicsTabletLogic.mapPadToExternal(Float.NaN, 100f, r, 1920, 1080, false, ext), "NaN padX");
        check(!GraphicsTabletLogic.mapPadToExternal(100f, Float.POSITIVE_INFINITY, r, 1920, 1080, false, ext), "Inf padY");
        check(!GraphicsTabletLogic.mapPadToExternal(100f, 100f, r, 1920, 1080, false, null), "null out");
        check(!GraphicsTabletLogic.mapPadToExternal(100f, 100f, r, 1920, 1080, false, new float[1]), "short out");
        checkNear(ext[0], -99f, 1e-6f, "rejected fwd preserves out[0]");
        checkNear(ext[1], -88f, 1e-6f, "rejected fwd preserves out[1]");

        pad[0] = -77f;
        pad[1] = -66f;
        check(!GraphicsTabletLogic.mapExternalToPad(100f, 100f, null, 1920, 1080, false, pad), "inv null rect");
        check(!GraphicsTabletLogic.mapExternalToPad(100f, 100f, invalid, 1920, 1080, false, pad), "inv invalid rect");
        check(!GraphicsTabletLogic.mapExternalToPad(Float.NaN, 100f, r, 1920, 1080, false, pad), "inv NaN extX");
        check(!GraphicsTabletLogic.mapExternalToPad(100f, Float.NEGATIVE_INFINITY, r, 1920, 1080, false, pad), "inv -Inf extY");
        check(!GraphicsTabletLogic.mapExternalToPad(100f, 100f, r, 1920, 0, false, pad), "inv extH=0");
        checkNear(pad[0], -77f, 1e-6f, "rejected inv preserves out[0]");
        checkNear(pad[1], -66f, 1e-6f, "rejected inv preserves out[1]");
    }

    private static void testTiltPressureDistanceAndMargin() {
        /* adjustTiltForLeftHanded */
        float[] tilt = { 15.5f, -32.25f };
        GraphicsTabletLogic.adjustTiltForLeftHanded(false, tilt);
        checkNear(tilt[0], 15.5f, 1e-6f, "RH tiltX unchanged");
        checkNear(tilt[1], -32.25f, 1e-6f, "RH tiltY unchanged");

        GraphicsTabletLogic.adjustTiltForLeftHanded(true, tilt);
        checkNear(tilt[0], -15.5f, 1e-6f, "LH tiltX negated");
        checkNear(tilt[1], 32.25f, 1e-6f, "LH tiltY negated");

        GraphicsTabletLogic.adjustTiltForLeftHanded(true, tilt);
        checkNear(tilt[0], 15.5f, 1e-6f, "LH double negate restores X");
        checkNear(tilt[1], -32.25f, 1e-6f, "LH double negate restores Y");

        float[] badTilt = { Float.NaN, Float.POSITIVE_INFINITY };
        GraphicsTabletLogic.adjustTiltForLeftHanded(false, badTilt);
        checkNear(badTilt[0], 0f, 1e-6f, "RH NaN tilt -> 0");
        checkNear(badTilt[1], 0f, 1e-6f, "RH +Inf tilt -> 0");

        float[] zeroAndInf = { 0f, Float.NEGATIVE_INFINITY };
        GraphicsTabletLogic.adjustTiltForLeftHanded(true, zeroAndInf);
        check(Float.floatToRawIntBits(zeroAndInf[0]) == Float.floatToRawIntBits(0f), "LH 0f stays +0f");
        checkNear(zeroAndInf[1], 0f, 1e-6f, "LH -Inf tilt -> 0");

        GraphicsTabletLogic.adjustTiltForLeftHanded(true, null);
        GraphicsTabletLogic.adjustTiltForLeftHanded(true, new float[1]);

        /* stylusTiltToDeg: spherical Android tilt -> Wayland planar tilt_x / tilt_y */
        float[] spTilt = new float[2];
        GraphicsTabletLogic.stylusTiltToDeg(0f, 0f, spTilt);
        checkNear(spTilt[0], 0f, 1e-4f, "vertical stylus tiltX");
        checkNear(spTilt[1], 0f, 1e-4f, "vertical stylus tiltY");
        float deg30 = (float) Math.toRadians(30.0);
        GraphicsTabletLogic.stylusTiltToDeg(deg30, (float) (Math.PI * 0.5), spTilt);
        checkNear(spTilt[0], 30f, 1e-3f, "tilted right (+X) X");
        checkNear(spTilt[1], 0f, 1e-3f, "tilted right (+X) Y");
        GraphicsTabletLogic.stylusTiltToDeg(deg30, (float) (-Math.PI * 0.5), spTilt);
        checkNear(spTilt[0], -30f, 1e-3f, "tilted left (-X) X");
        checkNear(spTilt[1], 0f, 1e-3f, "tilted left (-X) Y");
        GraphicsTabletLogic.stylusTiltToDeg(deg30, 0f, spTilt);
        checkNear(spTilt[0], 0f, 1e-3f, "tilted screen-up (-Y) X");
        checkNear(spTilt[1], -30f, 1e-3f, "tilted screen-up (-Y) Y");
        GraphicsTabletLogic.stylusTiltToDeg(deg30, (float) Math.PI, spTilt);
        checkNear(spTilt[0], 0f, 1e-3f, "tilted screen-down (+Y) X");
        checkNear(spTilt[1], 30f, 1e-3f, "tilted screen-down (+Y) Y");
        GraphicsTabletLogic.stylusTiltToDeg(Float.NaN, Float.NaN, spTilt);
        check(spTilt[0] == 0f && spTilt[1] == 0f, "NaN tilt guarded");
        GraphicsTabletLogic.stylusTiltToDeg((float) (Math.PI * 0.5), (float) (Math.PI * 0.25), spTilt);
        checkNear(spTilt[0], 90f, 1e-3f, "flat 90 deg tiltX clamped");
        checkNear(spTilt[1], -90f, 1e-3f, "flat 90 deg tiltY clamped");
        GraphicsTabletLogic.stylusTiltToDeg(deg30, 0f, null);
        GraphicsTabletLogic.stylusTiltToDeg(deg30, 0f, new float[1]);

        /* sanitizePressure */
        checkNear(GraphicsTabletLogic.sanitizePressure(Float.NaN), 0f, 1e-6f, "NaN pressure -> 0");
        checkNear(GraphicsTabletLogic.sanitizePressure(Float.POSITIVE_INFINITY), 0f, 1e-6f, "+Inf pressure -> 0");
        checkNear(GraphicsTabletLogic.sanitizePressure(Float.NEGATIVE_INFINITY), 0f, 1e-6f, "-Inf pressure -> 0");
        checkNear(GraphicsTabletLogic.sanitizePressure(-0.5f), 0f, 1e-6f, "neg pressure -> 0");
        check(Float.floatToRawIntBits(GraphicsTabletLogic.sanitizePressure(-0.0f)) == Float.floatToRawIntBits(0f),
            "-0.0 pressure -> +0.0");
        checkNear(GraphicsTabletLogic.sanitizePressure(0f), 0f, 1e-6f, "0 pressure");
        checkNear(GraphicsTabletLogic.sanitizePressure(0.42f), 0.42f, 1e-6f, "mid pressure");
        checkNear(GraphicsTabletLogic.sanitizePressure(1.0f), 1.0f, 1e-6f, "1.0 pressure");
        checkNear(GraphicsTabletLogic.sanitizePressure(1.8f), 1.0f, 1e-6f, ">1 pressure clamped");

        /* normalizeHoverDistance */
        checkNear(GraphicsTabletLogic.normalizeHoverDistance(Float.NaN, 20f), 0f, 1e-6f, "NaN dist -> 0");
        checkNear(GraphicsTabletLogic.normalizeHoverDistance(Float.POSITIVE_INFINITY, 20f), 0f, 1e-6f, "+Inf dist -> 0");
        checkNear(GraphicsTabletLogic.normalizeHoverDistance(-1f, 20f), 0f, 1e-6f, "neg dist -> 0");
        checkNear(GraphicsTabletLogic.normalizeHoverDistance(0f, 20f), 0f, 1e-6f, "0 dist -> 0");
        checkNear(GraphicsTabletLogic.normalizeHoverDistance(10f, 20f), 0.5f, 1e-6f, "10/20 -> 0.5");
        checkNear(GraphicsTabletLogic.normalizeHoverDistance(30f, 20f), 1.0f, 1e-6f, "30/20 -> 1.0");
        checkNear(GraphicsTabletLogic.normalizeHoverDistance(0.6f, 1.0f), 0.6f, 1e-6f, "axisMax=1 no div");
        checkNear(GraphicsTabletLogic.normalizeHoverDistance(0.6f, 0f), 0.6f, 1e-6f, "axisMax=0 no div");
        checkNear(GraphicsTabletLogic.normalizeHoverDistance(0.6f, Float.NaN), 0.6f, 1e-6f, "axisMax=NaN no div");
        checkNear(GraphicsTabletLogic.normalizeHoverDistance(0.6f, Float.POSITIVE_INFINITY), 0.6f, 1e-6f, "axisMax=+Inf no div");
        checkNear(GraphicsTabletLogic.normalizeHoverDistance(2.5f, 0.5f), 1.0f, 1e-6f, "unscaled >1 clamped to 1");

        /* isWithinActiveMargin */
        GraphicsTabletLogic.ActiveRect r = new GraphicsTabletLogic.ActiveRect();
        check(GraphicsTabletLogic.computeActiveRect(1000, 800, 100, 100, 100, 100, 800, 600, false, 1.0f, r),
            "margin rect");
        /* rect is [100, 100, 900, 700] */
        check(GraphicsTabletLogic.isWithinActiveMargin(500f, 400f, r, 0f), "center tol=0");
        check(GraphicsTabletLogic.isWithinActiveMargin(100f, 100f, r, -10f), "corner neg tol clamped to 0");
        check(!GraphicsTabletLogic.isWithinActiveMargin(99f, 400f, r, 0f), "outside tol=0");
        check(GraphicsTabletLogic.isWithinActiveMargin(80f, 400f, r, 20f), "exact left margin");
        check(GraphicsTabletLogic.isWithinActiveMargin(920f, 720f, r, 20f), "exact bottom-right margin");
        check(!GraphicsTabletLogic.isWithinActiveMargin(79.9f, 400f, r, 20f), "past left margin");
        check(!GraphicsTabletLogic.isWithinActiveMargin(500f, 720.1f, r, 20f), "past bottom margin");
        check(!GraphicsTabletLogic.isWithinActiveMargin(Float.NaN, 400f, r, 20f), "NaN coord");
        check(!GraphicsTabletLogic.isWithinActiveMargin(500f, Float.POSITIVE_INFINITY, r, 20f), "Inf coord");
        check(GraphicsTabletLogic.isWithinActiveMargin(500f, 400f, r, Float.NaN), "NaN tol -> 0, interior still true");
        check(!GraphicsTabletLogic.isWithinActiveMargin(99f, 400f, r, Float.NaN), "NaN tol -> 0, exterior false");
        check(!GraphicsTabletLogic.isWithinActiveMargin(500f, 400f, null, 20f), "null rect");
        r.reset();
        check(!GraphicsTabletLogic.isWithinActiveMargin(0f, 0f, r, 20f), "reset invalid rect");
    }

    public static void main(String[] args) {
        testConstantsAndNormalizers();
        testModeResolutionTruthTables();
        testDockAwarePadInsets();
        testActiveRectAspectRatioAndCircleVerification();
        testCoordinateMappingLeftHandedAndRoundTrip();
        testTiltPressureDistanceAndMargin();
        System.out.println("GraphicsTabletLogicTest: " + passed + " checks passed");
    }
}
