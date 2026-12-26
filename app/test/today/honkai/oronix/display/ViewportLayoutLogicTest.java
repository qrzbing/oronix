package today.honkai.oronix.display;

import java.io.File;
import java.util.Locale;
import today.honkai.oronix.I18n;

public final class ViewportLayoutLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) {
        check(ViewportLayoutLogic.computeImePanMargin(800, 24, 96) == 96, "pan margin capped");
        check(ViewportLayoutLogic.computeImePanMargin(200, 24, 96) == 50, "pan margin quarter of band");
        check(ViewportLayoutLogic.computeImePanMargin(40, 24, 96) == 24, "pan margin floor");
        check(ViewportLayoutLogic.computeImePanMargin(-5, 24, 10) == 24, "pan margin degenerate bounds");
        /* Overlay keyboard: caret-follow pan (content 0..1000, keyboard 400 px => visible 0..600) */
        check(ViewportLayoutLogic.computeImeOverlayPan(0, true, 100, 130, 0, 600, 400, 20) == 0,
            "pan: caret above the keyboard needs no shift");
        check(ViewportLayoutLogic.computeImeOverlayPan(0, true, 700, 730, 0, 600, 400, 20) == 150,
            "pan: caret under the keyboard is lifted just above it");
        check(ViewportLayoutLogic.computeImeOverlayPan(150, true, 660, 690, 0, 600, 400, 20) == 150,
            "pan: shift kept while the caret stays visible under it");
        check(ViewportLayoutLogic.computeImeOverlayPan(150, true, 100, 130, 0, 600, 400, 20) == 80,
            "pan: caret scrolled off the top pulls the shift back");
        check(ViewportLayoutLogic.computeImeOverlayPan(0, true, 980, 1000, 0, 600, 400, 20) == 400,
            "pan: never shifts further than the keyboard height");
        check(ViewportLayoutLogic.computeImeOverlayPan(150, true, 700, 730, 0, 600, 0, 20) == 0,
            "pan: keyboard hidden resets the shift");
        check(ViewportLayoutLogic.computeImeOverlayPan(150, false, 0, 0, 0, 600, 400, 20) == 150,
            "pan: caret temporarily unknown keeps the shift");
        check(ViewportLayoutLogic.computeImeOverlayPan(0, false, 0, 0, 0, 600, 400, 20) == 0,
            "pan: a client that never reports a caret is plain overlay");
        check(ViewportLayoutLogic.computeImeOverlayPan(0, true, 100, 900, 0, 600, 400, 20) == 320,
            "pan: a caret taller than the visible area keeps its bottom visible");
        I18n.initFromDirectory(new File("build/i18n-assets/i18n"), "en", Locale.US);

        /* 1. Scale and orientation override helpers */
        check(ViewportLayoutLogic.clampScale120(0) == 0 && ViewportLayoutLogic.clampScale120(-50) == 0, "unset scale stays 0");
        check(ViewportLayoutLogic.clampScale120(60) == 120, "scale floor 1.0x");
        check(ViewportLayoutLogic.clampScale120(240) == 240 && ViewportLayoutLogic.clampScale120(480) == 480, "valid scale preserved");
        check(ViewportLayoutLogic.clampScale120(999) == 720, "scale ceiling 6.0x");
        check(ViewportLayoutLogic.formatScale(120).equals("1.0\u00d7"), "format 1.0x");
        check(ViewportLayoutLogic.formatScale(150).equals("1.25\u00d7"), "format 1.25x");
        check(ViewportLayoutLogic.formatScale(210).equals("1.75\u00d7"), "format 1.75x");
        check(ViewportLayoutLogic.formatScale(300).equals("2.5\u00d7"), "format 2.5x");
        check(ViewportLayoutLogic.normalizeOrientation("landscape").equals("landscape"), "orient landscape");
        check(ViewportLayoutLogic.normalizeOrientation("portrait").equals("portrait"), "orient portrait");
        check(ViewportLayoutLogic.normalizeOrientation("auto").isEmpty() && ViewportLayoutLogic.normalizeOrientation(null).isEmpty(),
            "orient unknown -> empty");
        check(ViewportLayoutLogic.formatLogicalPreview(1440, 3168, 240, "landscape").contains("1584\u00d7720"),
            "preview 2.0x landscape on OnePlus 12");
        check(ViewportLayoutLogic.formatLogicalPreview(1440, 3168, 480, "portrait").contains("360\u00d7792"),
            "preview 4.0x portrait on OnePlus 12");
        check(ViewportLayoutLogic.formatLogicalPreview(1440, 3168, 300, "").contains("576\u00d71267")
            && ViewportLayoutLogic.formatLogicalPreview(1440, 3168, 300, "").contains("1267\u00d7576"),
            "preview 2.5x both orientations");

        /* 2. Status bar mode and cutout threshold */
        check("landscape".equals(ViewportLayoutLogic.normalizeStatusBarMode(null))
            && "landscape".equals(ViewportLayoutLogic.normalizeStatusBarMode("weird"))
            && "show".equals(ViewportLayoutLogic.normalizeStatusBarMode("show"))
            && "hide".equals(ViewportLayoutLogic.normalizeStatusBarMode("hide")), "normalizeStatusBarMode");
        check(ViewportLayoutLogic.shouldHideStatusBar("landscape", true, false)
            && !ViewportLayoutLogic.shouldHideStatusBar("landscape", false, false)
            && !ViewportLayoutLogic.shouldHideStatusBar("landscape", true, true)
            && ViewportLayoutLogic.shouldHideStatusBar("hide", false, false)
            && !ViewportLayoutLogic.shouldHideStatusBar("hide", false, true)
            && !ViewportLayoutLogic.shouldHideStatusBar("show", true, false), "shouldHideStatusBar");
        check(ViewportLayoutLogic.normalizeCutoutMaxDp(-5) == -1
            && ViewportLayoutLogic.normalizeCutoutMaxDp(0) == 0
            && ViewportLayoutLogic.normalizeCutoutMaxDp(48) == 48
            && ViewportLayoutLogic.normalizeCutoutMaxDp(999) == ViewportLayoutLogic.CUTOUT_MAX_DP_LIMIT, "normalizeCutoutMaxDp");
        check(ViewportLayoutLogic.effectiveCutoutInset(110, 0, 2.625f) == 110
            && ViewportLayoutLogic.effectiveCutoutInset(110, -1, 2.625f) == 0
            && ViewportLayoutLogic.effectiveCutoutInset(110, 42, 2.625f) == 0
            && ViewportLayoutLogic.effectiveCutoutInset(111, 42, 2.625f) == 111
            && ViewportLayoutLogic.effectiveCutoutInset(111, 43, 2.625f) == 0
            && ViewportLayoutLogic.effectiveCutoutInset(0, 0, 2.625f) == 0, "effectiveCutoutInset");

        /* 3. Wayland back navigation mode helpers */
        check("esc".equals(ViewportLayoutLogic.normalizeBackMode(null))
            && "esc".equals(ViewportLayoutLogic.normalizeBackMode("bogus"))
            && "esc".equals(ViewportLayoutLogic.normalizeBackMode("esc"))
            && "nav_back".equals(ViewportLayoutLogic.normalizeBackMode("nav_back"))
            && "background".equals(ViewportLayoutLogic.normalizeBackMode("background"))
            && "double_close".equals(ViewportLayoutLogic.normalizeBackMode("double_close"))
            && "ignore".equals(ViewportLayoutLogic.normalizeBackMode("ignore")), "normalizeBackMode");
        check("".equals(ViewportLayoutLogic.normalizeBackModeOverride(null))
            && "".equals(ViewportLayoutLogic.normalizeBackModeOverride("bogus"))
            && "esc".equals(ViewportLayoutLogic.normalizeBackModeOverride("esc"))
            && "nav_back".equals(ViewportLayoutLogic.normalizeBackModeOverride("nav_back"))
            && "background".equals(ViewportLayoutLogic.normalizeBackModeOverride("background"))
            && "double_close".equals(ViewportLayoutLogic.normalizeBackModeOverride("double_close"))
            && "ignore".equals(ViewportLayoutLogic.normalizeBackModeOverride("ignore")), "normalizeBackModeOverride");
        check("nav_back".equals(ViewportLayoutLogic.resolveBackMode("esc", "nav_back"))
            && "esc".equals(ViewportLayoutLogic.resolveBackMode("ignore", "esc"))
            && "background".equals(ViewportLayoutLogic.resolveBackMode("background", ""))
            && "double_close".equals(ViewportLayoutLogic.resolveBackMode("double_close", "bogus"))
            && "esc".equals(ViewportLayoutLogic.resolveBackMode(null, null)), "resolveBackMode");

        /* 4. Viewport windowSize parsing, layout math, effective scale, and formatting */
        check("".equals(ViewportLayoutLogic.normalizeWindowSize(null))
            && "".equals(ViewportLayoutLogic.normalizeWindowSize(""))
            && "".equals(ViewportLayoutLogic.normalizeWindowSize("   "))
            && "".equals(ViewportLayoutLogic.normalizeWindowSize("full"))
            && "".equals(ViewportLayoutLogic.normalizeWindowSize("FULL")), "fullscreen specs normalize to empty");
        for (String preset : ViewportLayoutLogic.WIN_SIZE_PRESETS) {
            check(preset.equals(ViewportLayoutLogic.normalizeWindowSize(preset)), "preset round-trips: " + preset);
        }
        check("800x600".equals(ViewportLayoutLogic.normalizeWindowSize("  800\u00d7600  ")), "unicode multiply normalized");
        check("1280x720@fit".equals(ViewportLayoutLogic.normalizeWindowSize("1280 X 720@FIT")), "uppercase X and @FIT");
        check("client".equals(ViewportLayoutLogic.normalizeWindowSize("CLIENT")), "case-insensitive client");
        check("client@fit".equals(ViewportLayoutLogic.normalizeWindowSize(" Client@Fit ")), "case-insensitive client@fit");
        check("240x240".equals(ViewportLayoutLogic.normalizeWindowSize("240x240")), "lower bound 240");
        check("7680x4320".equals(ViewportLayoutLogic.normalizeWindowSize("7680x4320")), "upper bound 7680");
        check("".equals(ViewportLayoutLogic.normalizeWindowSize("239x600"))
            && "".equals(ViewportLayoutLogic.normalizeWindowSize("800x239"))
            && "".equals(ViewportLayoutLogic.normalizeWindowSize("7681x600"))
            && "".equals(ViewportLayoutLogic.normalizeWindowSize("800x7681"))
            && "".equals(ViewportLayoutLogic.normalizeWindowSize("full@fit"))
            && "".equals(ViewportLayoutLogic.normalizeWindowSize("@fit"))
            && "".equals(ViewportLayoutLogic.normalizeWindowSize("800x600@stretch"))
            && "".equals(ViewportLayoutLogic.normalizeWindowSize("800x600x32"))
            && "".equals(ViewportLayoutLogic.normalizeWindowSize("+800x600"))
            && "".equals(ViewportLayoutLogic.normalizeWindowSize("-800x600"))
            && "".equals(ViewportLayoutLogic.normalizeWindowSize("99999999x600"))
            && "".equals(ViewportLayoutLogic.normalizeWindowSize("bogus")), "invalid windowSize values rejected");

        ViewportLayoutLogic.ViewportSpec sFull = ViewportLayoutLogic.parseWindowSize("");
        check(sFull.isFullscreen() && !sFull.isClientSize() && "".equals(sFull.toCanonicalString()), "parse full");
        ViewportLayoutLogic.ViewportSpec sFixed = ViewportLayoutLogic.parseWindowSize("800x600");
        check(sFixed.mode == ViewportLayoutLogic.ViewportSpec.MODE_FIXED && sFixed.width == 800 && sFixed.height == 600
            && !sFixed.aspectFit && !sFixed.isFullscreen() && !sFixed.isClientSize(), "parse 800x600");
        ViewportLayoutLogic.ViewportSpec sClientFit = ViewportLayoutLogic.parseWindowSize("client@fit");
        check(sClientFit.isClientSize() && sClientFit.aspectFit && "client@fit".equals(sClientFit.toCanonicalString()),
            "parse client@fit");

        ViewportLayoutLogic.ViewportLayout lFull = ViewportLayoutLogic.computeViewportLayout(sFull, 3392, 2400, 800, 600);
        check(lFull.fillParent && !lFull.unmaximized && lFull.viewW == 3392 && lFull.viewH == 2400
            && lFull.virtW == 0 && lFull.virtH == 0, "fullscreen layout");

        ViewportLayoutLogic.ViewportLayout lFixedFit = ViewportLayoutLogic.computeViewportLayout(sFixed, 3392, 2400, 0, 0);
        check(!lFixedFit.fillParent && !lFixedFit.unmaximized && lFixedFit.viewW == 800 && lFixedFit.viewH == 600
            && lFixedFit.virtW == 800 && lFixedFit.virtH == 600, "1:1 fitting layout");

        ViewportLayoutLogic.ViewportLayout lFixedClamp = ViewportLayoutLogic.computeViewportLayout(
            ViewportLayoutLogic.parseWindowSize("1920x1080"), 1080, 2400, 0, 0);
        check(!lFixedClamp.fillParent && !lFixedClamp.unmaximized && lFixedClamp.viewW == 1080 && lFixedClamp.viewH == 1080
            && lFixedClamp.virtW == 1080 && lFixedClamp.virtH == 1080, "1:1 clamped layout");

        ViewportLayoutLogic.ViewportLayout lFixedNoAvail = ViewportLayoutLogic.computeViewportLayout(sFixed, 0, 0, 0, 0);
        check(!lFixedNoAvail.fillParent && lFixedNoAvail.viewW == 800 && lFixedNoAvail.viewH == 600
            && lFixedNoAvail.virtW == 800 && lFixedNoAvail.virtH == 600, "1:1 fallback when avail=0");

        ViewportLayoutLogic.ViewportLayout lFit800 = ViewportLayoutLogic.computeViewportLayout(
            ViewportLayoutLogic.parseWindowSize("800x600@fit"), 3392, 2400, 0, 0);
        check(!lFit800.fillParent && !lFit800.unmaximized && lFit800.viewW == 3200 && lFit800.viewH == 2400
            && lFit800.virtW == 800 && lFit800.virtH == 600,
            "800x600@fit on 3392x2400 -> 3200x2400: " + lFit800.viewW + "x" + lFit800.viewH);

        ViewportLayoutLogic.ViewportLayout lFit720 = ViewportLayoutLogic.computeViewportLayout(
            ViewportLayoutLogic.parseWindowSize("1280x720@fit"), 3392, 2400, 0, 0);
        check(!lFit720.fillParent && !lFit720.unmaximized && lFit720.viewW == 3392 && lFit720.viewH == 1908
            && lFit720.virtW == 1280 && lFit720.virtH == 720,
            "1280x720@fit on 3392x2400 -> 3392x1908: " + lFit720.viewW + "x" + lFit720.viewH);

        ViewportLayoutLogic.ViewportLayout lFit1080Port = ViewportLayoutLogic.computeViewportLayout(
            ViewportLayoutLogic.parseWindowSize("1920x1080@fit"), 1080, 2400, 0, 0);
        check(!lFit1080Port.fillParent && !lFit1080Port.unmaximized && lFit1080Port.viewW == 1080 && lFit1080Port.viewH == 608
            && lFit1080Port.virtW == 1920 && lFit1080Port.virtH == 1080,
            "1920x1080@fit on 1080x2400 -> 1080x608: " + lFit1080Port.viewW + "x" + lFit1080Port.viewH);

        ViewportLayoutLogic.ViewportSpec sClient = ViewportLayoutLogic.parseWindowSize("client");
        ViewportLayoutLogic.ViewportLayout lCliPending = ViewportLayoutLogic.computeViewportLayout(sClient, 3392, 2400, 0, 0);
        check(lCliPending.fillParent && lCliPending.unmaximized && lCliPending.viewW == 3392 && lCliPending.viewH == 2400
            && lCliPending.virtW == 0 && lCliPending.virtH == 0, "client before commit fills parent unmaximized");

        ViewportLayoutLogic.ViewportLayout lCli1to1 = ViewportLayoutLogic.computeViewportLayout(sClient, 3392, 2400, 1024, 768);
        check(!lCli1to1.fillParent && lCli1to1.unmaximized && lCli1to1.viewW == 1024 && lCli1to1.viewH == 768
            && lCli1to1.virtW == 1024 && lCli1to1.virtH == 768, "client 1:1 after commit");

        ViewportLayoutLogic.ViewportLayout lCliOver = ViewportLayoutLogic.computeViewportLayout(sClient, 3392, 2400, 4000, 3000);
        check(!lCliOver.fillParent && lCliOver.unmaximized && lCliOver.viewW == 3200 && lCliOver.viewH == 2400
            && lCliOver.virtW == 4000 && lCliOver.virtH == 3000, "oversized client scales proportionally");

        ViewportLayoutLogic.ViewportLayout lCliFit = ViewportLayoutLogic.computeViewportLayout(sClientFit, 3392, 2400, 800, 600);
        check(!lCliFit.fillParent && lCliFit.unmaximized && lCliFit.viewW == 3200 && lCliFit.viewH == 2400
            && lCliFit.virtW == 800 && lCliFit.virtH == 600, "client@fit scales up proportionally");

        check(ViewportLayoutLogic.effectiveViewportScale120("", 0, 315, false) == 315, "fullscreen inherits fallback scale");
        check(ViewportLayoutLogic.effectiveViewportScale120("", 180, 315, false) == 180, "fullscreen uses app explicit scale");
        check(ViewportLayoutLogic.effectiveViewportScale120("", 0, 315, true) == 315, "live fullscreen restores inherited scale");
        check(ViewportLayoutLogic.effectiveViewportScale120("800x600", 0, 315, false) == 120,
            "custom viewport defaults to 1.0x instead of inheriting 2.63x");
        check(ViewportLayoutLogic.effectiveViewportScale120("800x600@fit", 180, 315, false) == 180,
            "custom viewport honors explicit per-app scale");
        check(ViewportLayoutLogic.effectiveViewportScale120("800x600", 180, 315, true) == 120,
            "live override always enforces 1.0x on custom viewport");
        check(ViewportLayoutLogic.effectiveViewportScale120("client", 0, 315, false) == 120,
            "client viewport defaults to 1.0x when scale inherited");
        check(ViewportLayoutLogic.effectiveViewportScale120("client@fit", 240, 315, true) == 120,
            "live client@fit enforces 1.0x");

        check("".equals(ViewportLayoutLogic.formatWindowSizeShort("")), "short full empty");
        check("800\u00d7600".equals(ViewportLayoutLogic.formatWindowSizeShort("800x600")), "short fixed 1:1");
        check(ViewportLayoutLogic.formatWindowSizeShort("800x600@fit").contains("800\u00d7600"), "short fixed fit");
        check(!ViewportLayoutLogic.formatWindowSizeLabel("").isEmpty()
            && ViewportLayoutLogic.formatWindowSizeLabel("1280x720@fit").contains("1280\u00d7720"), "label formatting");
        check(ViewportLayoutLogic.formatViewportPreview(3392, 2400, 0, 315, "", "800x600@fit").contains("800\u00d7600")
            && ViewportLayoutLogic.formatViewportPreview(3392, 2400, 0, 315, "", "800x600@fit").contains("1.0\u00d7"),
            "viewport preview notes 1.0x default");
        check(ViewportLayoutLogic.formatViewportPreview(3392, 2400, 240, 315, "", "1920x1080").contains("960\u00d7540"),
            "viewport preview computes logical size for explicit 2.0x");

        /* 5. Captured touchpad delta normalization */
        check(Math.abs(ViewportLayoutLogic.touchpadCaptureScale(24.0f, 2400.0f, 100.0f) - 0.5f) < 1e-5f,
            "touchpadCaptureScale prefers positive resolution (12/res)");
        check(Math.abs(ViewportLayoutLogic.touchpadCaptureScale(12.0f, 0.0f, 100.0f) - 1.0f) < 1e-5f,
            "touchpadCaptureScale 12 units/mm yields 1.0x");
        check(Math.abs(ViewportLayoutLogic.touchpadCaptureScale(0.0f, 2400.0f, ViewportLayoutLogic.TOUCHPAD_DEFAULT_WIDTH_MM) - 0.5f) < 1e-5f,
            "touchpadCaptureScale falls back to range/defaultMm for X (100mm)");
        check(Math.abs(ViewportLayoutLogic.touchpadCaptureScale(0.0f, 1300.0f, ViewportLayoutLogic.TOUCHPAD_DEFAULT_HEIGHT_MM) - 0.6f) < 1e-5f,
            "touchpadCaptureScale falls back to range/defaultMm for Y (65mm)");
        check(ViewportLayoutLogic.touchpadCaptureScale(0.0f, 0.0f, 100.0f) == 1.0f,
            "touchpadCaptureScale defaults to 1.0f when res and range absent");
        check(ViewportLayoutLogic.touchpadCaptureScale(-5.0f, -10.0f, 100.0f) == 1.0f,
            "touchpadCaptureScale defaults to 1.0f on negative values");
        check(Math.abs(ViewportLayoutLogic.touchpadCaptureScale(Float.NaN, 1200.0f, 100.0f) - 1.0f) < 1e-5f,
            "touchpadCaptureScale ignores NaN res and uses range");
        check(ViewportLayoutLogic.touchpadCaptureScale(Float.POSITIVE_INFINITY, Float.NaN, 100.0f) == 1.0f,
            "touchpadCaptureScale ignores non-finite values");
        check(ViewportLayoutLogic.touchpadCaptureScale(0.0f, 1200.0f, 0.0f) == 1.0f,
            "touchpadCaptureScale guards zero defaultMm");

        /* 6. Per-display refresh mode selection (LTPO / 4K / 144Hz / NTSC / 240Hz cap / fallbacks) */
        ViewportLayoutLogic.DisplayRefreshChoice ltpo = ViewportLayoutLogic.selectPreferredDisplayMode(
            new ViewportLayoutLogic.DisplayModeSpec(1, 1440, 3168, 60f),
            new ViewportLayoutLogic.DisplayModeSpec[]{
                new ViewportLayoutLogic.DisplayModeSpec(1, 1440, 3168, 60f),
                new ViewportLayoutLogic.DisplayModeSpec(2, 1440, 3168, 120f),
            },
            120f);
        check(ltpo.modeId == 2 && Math.abs(ltpo.refreshHz - 120f) < 1e-3f && ltpo.refreshMhz() == 120000,
            "LTPO selects 120Hz modeId=2 instead of sticking on 60Hz modeId=1: " + ltpo.modeId + "@" + ltpo.refreshHz);

        ViewportLayoutLogic.DisplayRefreshChoice keep4k = ViewportLayoutLogic.selectPreferredDisplayMode(
            new ViewportLayoutLogic.DisplayModeSpec(10, 3840, 2160, 60f),
            new ViewportLayoutLogic.DisplayModeSpec[]{
                new ViewportLayoutLogic.DisplayModeSpec(10, 3840, 2160, 60f),
                new ViewportLayoutLogic.DisplayModeSpec(11, 1920, 1080, 120f),
            },
            60f);
        check(keep4k.modeId == 10 && Math.abs(keep4k.refreshHz - 60f) < 1e-3f && keep4k.refreshMhz() == 60000,
            "4K@60 ignores 1080p@120: " + keep4k.modeId + "@" + keep4k.refreshHz);

        ViewportLayoutLogic.DisplayRefreshChoice qhd144 = ViewportLayoutLogic.selectPreferredDisplayMode(
            new ViewportLayoutLogic.DisplayModeSpec(1, 2560, 1440, 60f),
            new ViewportLayoutLogic.DisplayModeSpec[]{
                new ViewportLayoutLogic.DisplayModeSpec(1, 2560, 1440, 60f),
                new ViewportLayoutLogic.DisplayModeSpec(2, 2560, 1440, 120f),
                new ViewportLayoutLogic.DisplayModeSpec(3, 2560, 1440, 144f),
            },
            60f);
        check(qhd144.modeId == 3 && Math.abs(qhd144.refreshHz - 144f) < 1e-3f && qhd144.refreshMhz() == 144000,
            "1440p picks 144Hz modeId=3: " + qhd144.modeId + "@" + qhd144.refreshHz);

        ViewportLayoutLogic.DisplayRefreshChoice ntsc = ViewportLayoutLogic.selectPreferredDisplayMode(
            new ViewportLayoutLogic.DisplayModeSpec(5, 1920, 1080, 59.94f),
            new ViewportLayoutLogic.DisplayModeSpec[]{
                new ViewportLayoutLogic.DisplayModeSpec(5, 1920, 1080, 59.94f),
                new ViewportLayoutLogic.DisplayModeSpec(6, 1920, 1080, 60.0f),
            },
            60.0f);
        check(ntsc.modeId == 5 && Math.abs(ntsc.refreshHz - 59.94f) < 1e-3f && ntsc.refreshMhz() == 59940,
            "59.94 vs 60.0 stays on current mode within 0.5Hz tolerance");

        ViewportLayoutLogic.DisplayRefreshChoice cap240 = ViewportLayoutLogic.selectPreferredDisplayMode(
            new ViewportLayoutLogic.DisplayModeSpec(1, 1920, 1080, 60f),
            new ViewportLayoutLogic.DisplayModeSpec[]{
                new ViewportLayoutLogic.DisplayModeSpec(1, 1920, 1080, 60f),
                new ViewportLayoutLogic.DisplayModeSpec(2, 1920, 1080, 240f),
                new ViewportLayoutLogic.DisplayModeSpec(3, 1920, 1080, 360f),
            },
            60f);
        check(cap240.modeId == 2 && Math.abs(cap240.refreshHz - 240f) < 1e-3f,
            "240.5Hz cap selects 240Hz and skips 360Hz");

        ViewportLayoutLogic.DisplayRefreshChoice nullCur = ViewportLayoutLogic.selectPreferredDisplayMode(null, null, 90f);
        check(nullCur.modeId == 0 && Math.abs(nullCur.refreshHz - 90f) < 1e-3f && nullCur.refreshMhz() == 90000,
            "null current uses valid fallback");
        ViewportLayoutLogic.DisplayRefreshChoice badFallback = ViewportLayoutLogic.selectPreferredDisplayMode(null, null, Float.NaN);
        check(badFallback.modeId == 0 && Math.abs(badFallback.refreshHz - 60f) < 1e-3f,
            "NaN fallback defaults to 60Hz");
        ViewportLayoutLogic.DisplayRefreshChoice lowFallback = ViewportLayoutLogic.selectPreferredDisplayMode(null, null, 10f);
        ViewportLayoutLogic.DisplayRefreshChoice highFallback = ViewportLayoutLogic.selectPreferredDisplayMode(null, null, 600f);
        check(Math.abs(lowFallback.refreshHz - 60f) < 1e-3f && Math.abs(highFallback.refreshHz - 60f) < 1e-3f,
            "out-of-range fallback defaults to 60Hz");
        ViewportLayoutLogic.DisplayRefreshChoice badEntries = ViewportLayoutLogic.selectPreferredDisplayMode(
            new ViewportLayoutLogic.DisplayModeSpec(-1, 1920, 1080, 0f),
            new ViewportLayoutLogic.DisplayModeSpec[]{
                null,
                new ViewportLayoutLogic.DisplayModeSpec(0, 1920, 1080, 120f),
                new ViewportLayoutLogic.DisplayModeSpec(4, 1920, 1080, Float.NaN),
                new ViewportLayoutLogic.DisplayModeSpec(5, 1920, 1080, 90f),
            },
            75f);
        check(badEntries.modeId == 5 && Math.abs(badEntries.refreshHz - 90f) < 1e-3f,
            "skips null/invalid entries and picks valid 90Hz mode");
        ViewportLayoutLogic.DisplayRefreshChoice negIdOnly = ViewportLayoutLogic.selectPreferredDisplayMode(
            new ViewportLayoutLogic.DisplayModeSpec(-3, 1920, 1080, Float.POSITIVE_INFINITY), null, 75f);
        check(negIdOnly.modeId == 0 && Math.abs(negIdOnly.refreshHz - 75f) < 1e-3f,
            "clamps negative current modeId to 0 and uses valid fallback");

        /* 7. Android 15+ (API 35+) ARR View frame-rate voting & power-savings opt-out policy */
        check(!ViewportLayoutLogic.shouldVoteViewFrameRate(29)
            && !ViewportLayoutLogic.shouldVoteViewFrameRate(34)
            && ViewportLayoutLogic.shouldVoteViewFrameRate(35)
            && ViewportLayoutLogic.shouldVoteViewFrameRate(37),
            "View.setRequestedFrameRate gated to API 35+");
        check(!ViewportLayoutLogic.shouldDisableFrameRatePowerSavings(29)
            && !ViewportLayoutLogic.shouldDisableFrameRatePowerSavings(34)
            && ViewportLayoutLogic.shouldDisableFrameRatePowerSavings(35)
            && ViewportLayoutLogic.shouldDisableFrameRatePowerSavings(37),
            "Window ARR power-savings opt-out gated to API 35+");
        check(Math.abs(ViewportLayoutLogic.selectViewRequestedFrameRate(144.0f) - 144.0f) < 1e-3f
            && Math.abs(ViewportLayoutLogic.selectViewRequestedFrameRate(120.0f) - 120.0f) < 1e-3f
            && Math.abs(ViewportLayoutLogic.selectViewRequestedFrameRate(59.94f) - 59.94f) < 1e-3f,
            "selectViewRequestedFrameRate preserves valid display refresh rates");
        check(ViewportLayoutLogic.selectViewRequestedFrameRate(0f) == ViewportLayoutLogic.VIEW_FRAME_RATE_CATEGORY_HIGH
            && ViewportLayoutLogic.selectViewRequestedFrameRate(-1f) == ViewportLayoutLogic.VIEW_FRAME_RATE_CATEGORY_HIGH
            && ViewportLayoutLogic.selectViewRequestedFrameRate(10f) == ViewportLayoutLogic.VIEW_FRAME_RATE_CATEGORY_HIGH
            && ViewportLayoutLogic.selectViewRequestedFrameRate(600f) == ViewportLayoutLogic.VIEW_FRAME_RATE_CATEGORY_HIGH
            && ViewportLayoutLogic.selectViewRequestedFrameRate(Float.NaN) == ViewportLayoutLogic.VIEW_FRAME_RATE_CATEGORY_HIGH
            && ViewportLayoutLogic.selectViewRequestedFrameRate(Float.POSITIVE_INFINITY) == ViewportLayoutLogic.VIEW_FRAME_RATE_CATEGORY_HIGH,
            "selectViewRequestedFrameRate falls back to CATEGORY_HIGH (-4.0f) on invalid/unresolved Hz");
        check(ViewportLayoutLogic.shouldUpdateFrameRate(0f, 144f, false)
            && ViewportLayoutLogic.shouldUpdateFrameRate(0f, ViewportLayoutLogic.VIEW_FRAME_RATE_CATEGORY_HIGH, false)
            && ViewportLayoutLogic.shouldUpdateFrameRate(ViewportLayoutLogic.VIEW_FRAME_RATE_CATEGORY_HIGH, 144f, false)
            && !ViewportLayoutLogic.shouldUpdateFrameRate(144f, 144.3f, false)
            && ViewportLayoutLogic.shouldUpdateFrameRate(144f, 144.0f, true)
            && ViewportLayoutLogic.shouldUpdateFrameRate(144f, 120f, false)
            && !ViewportLayoutLogic.shouldUpdateFrameRate(144f, 0f, true)
            && !ViewportLayoutLogic.shouldUpdateFrameRate(144f, Float.NaN, true)
            && !ViewportLayoutLogic.shouldUpdateFrameRate(144f, Float.POSITIVE_INFINITY, true)
            && ViewportLayoutLogic.shouldUpdateFrameRate(Float.NaN, 120f, false),
            "shouldUpdateFrameRate deduplicates within 0.5Hz and guards non-finite/zero targets");

        System.out.println("ViewportLayoutLogicTest: " + passed + " checks passed");
    }
}
