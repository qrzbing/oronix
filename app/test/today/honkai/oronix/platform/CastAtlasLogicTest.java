package today.honkai.oronix.platform;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import today.honkai.oronix.core.JsonStream;

public final class CastAtlasLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static void checkClose(double expected, double actual, String msg) {
        if (Math.abs(expected - actual) > 1e-12) {
            throw new AssertionError("FAIL: " + msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
        passed++;
    }

    private static CastAtlasLogic.WindowSpec win(int id, String title) {
        return new CastAtlasLogic.WindowSpec(id, title, title, 0, id == 1, false);
    }

    private static void testZeroToFourWindowsPacking() {
        /* 0 windows -> 1920x1080 idle, empty tiles */
        CastAtlasLogic.AtlasLayout l0 = CastAtlasLogic.pack(1, Collections.emptyList(), null, "avc1.640033", 60, false);
        checkEq(1920, l0.canvasW, "0-win canvasW");
        checkEq(1080, l0.canvasH, "0-win canvasH");
        checkEq(0, l0.tiles.size(), "0-win empty tiles");
        checkEq(0, l0.winIdsArray().length, "0-win JNI arrays empty");

        /* 1 window -> 1920x1080 full single tile */
        CastAtlasLogic.AtlasLayout l1 = CastAtlasLogic.pack(2, Collections.singletonList(win(10, "foot")), null, "avc1.640033", 60, false);
        checkEq(1920, l1.canvasW, "1-win canvasW");
        checkEq(1080, l1.canvasH, "1-win canvasH");
        checkEq(1, l1.tiles.size(), "1-win count");
        CastAtlasLogic.Tile t0 = l1.tiles.get(0);
        check(t0.x == 0 && t0.y == 0 && t0.w == 1920 && t0.h == 1080 && t0.lw == 1920 && t0.lh == 1080 && t0.scale120 == 120,
            "1-win full 1080p tile");

        /* 2 windows (default 1440p) -> 2x1 horizontal split with 64px centered black gutter */
        CastAtlasLogic.AtlasLayout l2 = CastAtlasLogic.pack(3, Arrays.asList(win(1, "a"), win(2, "b")), null, "avc1.640033", 60, false);
        checkEq(2560, l2.canvasW, "2-win canvasW");
        checkEq(1440, l2.canvasH, "2-win canvasH");
        checkEq(2, l2.tiles.size(), "2-win count");
        check(l2.tiles.get(0).x == 0 && l2.tiles.get(0).y == 0 && l2.tiles.get(0).w == 1248 && l2.tiles.get(0).h == 1440, "2-win tile0");
        check(l2.tiles.get(1).x == 1312 && l2.tiles.get(1).y == 0 && l2.tiles.get(1).w == 1248 && l2.tiles.get(1).h == 1440, "2-win tile1");
        checkEq(64, l2.tiles.get(1).x - (l2.tiles.get(0).x + l2.tiles.get(0).w), "2-win gutter 64");

        /* 3 windows (default 1440p) -> 2x2 grid first 3 slots */
        CastAtlasLogic.AtlasLayout l3 = CastAtlasLogic.pack(4, Arrays.asList(win(1, "a"), win(2, "b"), win(3, "c")), null, "avc1.640033", 60, false);
        checkEq(2560, l3.canvasW, "3-win canvasW");
        checkEq(1440, l3.canvasH, "3-win canvasH");
        checkEq(3, l3.tiles.size(), "3-win count");
        check(l3.tiles.get(2).x == 0 && l3.tiles.get(2).y == 752 && l3.tiles.get(2).w == 1248 && l3.tiles.get(2).h == 688, "3-win tile2");

        /* 4 windows (default 1440p) -> exact vectors.json 2x2 grid */
        CastAtlasLogic.AtlasLayout l4 = CastAtlasLogic.pack(5,
            Arrays.asList(win(1, "a"), win(2, "b"), win(3, "c"), win(4, "d"), win(5, "extra")),
            null, "hvc1.1.6.L123.B0", 60, false);
        checkEq(4, l4.tiles.size(), "capped at 4 windows");
        int[] rects = l4.tileRectsArray();
        int[] expectedRects = {
            0, 0, 1248, 688,
            1312, 0, 1248, 688,
            0, 752, 1248, 688,
            1312, 752, 1248, 688
        };
        check(Arrays.equals(expectedRects, rects), "4-win exact vectors.json rects");
        check(Arrays.equals(new int[]{1, 2, 3, 4}, l4.winIdsArray()), "4-win winIds");
        check(Arrays.equals(new int[]{1248, 688, 1248, 688, 1248, 688, 1248, 688}, l4.logicalSizesArray()), "4-win logicalSizes");
        check(Arrays.equals(new int[]{120, 120, 120, 120}, l4.scales120Array()), "4-win scales120");
    }

    private static void test4kOptIn() {
        /* 1 window stays 1080p even if allow4k=true */
        CastAtlasLogic.AtlasLayout l1 = CastAtlasLogic.pack(1, Collections.singletonList(win(1, "a")), null, "avc1.640033", 60, true);
        checkEq(1920, l1.canvasW, "1-win stays 1080p under 4K opt-in");
        checkEq(1080, l1.canvasH, "1-win height 1080");

        /* 2 windows under allow4k=true -> 3840x2160 */
        CastAtlasLogic.AtlasLayout l2 = CastAtlasLogic.pack(2, Arrays.asList(win(1, "a"), win(2, "b")), null, "hvc1.1.6.L123.B0", 60, true);
        checkEq(3840, l2.canvasW, "2-win 4K canvasW");
        checkEq(2160, l2.canvasH, "2-win 4K canvasH");
        checkEq(64, l2.tiles.get(1).x - (l2.tiles.get(0).x + l2.tiles.get(0).w), "4K 2x1 64px gutter");
        check(l2.tiles.get(1).x + l2.tiles.get(1).w <= 3840, "4K 2x1 within bounds");

        /* 4 windows under allow4k=true -> 3840x2160 with >=64px gutters & 16px alignment */
        CastAtlasLogic.AtlasLayout l4 = CastAtlasLogic.pack(3,
            Arrays.asList(win(1, "a"), win(2, "b"), win(3, "c"), win(4, "d")),
            null, "hvc1.1.6.L123.B0", 60, true);
        checkEq(3840, l4.canvasW, "4-win 4K canvasW");
        checkEq(2160, l4.canvasH, "4-win 4K canvasH");
        for (CastAtlasLogic.Tile t : l4.tiles) {
            check(t.x % 16 == 0 && t.y % 16 == 0 && t.w % 16 == 0 && t.h % 16 == 0, "4K tile 16px aligned");
            check(t.x + t.w <= 3840 && t.y + t.h <= 2160, "4K tile in canvas bounds");
        }
        check(l4.tiles.get(1).x - (l4.tiles.get(0).x + l4.tiles.get(0).w) >= 64, "4K h-gutter >= 64");
        check(l4.tiles.get(2).y - (l4.tiles.get(0).y + l4.tiles.get(0).h) >= 64, "4K v-gutter >= 64");
    }

    private static void testResizeClampingAndEpochMonotonicity() {
        CastAtlasLogic.Planner planner = new CastAtlasLogic.Planner();
        List<CastAtlasLogic.WindowSpec> one = Collections.singletonList(win(1, "foot"));
        CastAtlasLogic.AtlasLayout a1 = planner.reconcile(one, "avc1.640033", 60, false);
        checkEq(1, a1.epoch, "initial epoch=1");

        /* Metadata-only change (title/imeActive) does NOT bump epoch */
        List<CastAtlasLogic.WindowSpec> oneRenamed = Collections.singletonList(
            new CastAtlasLogic.WindowSpec(1, "nvim", "foot", 0, true, true));
        CastAtlasLogic.AtlasLayout a1Meta = planner.reconcile(oneRenamed, "avc1.640033", 60, false);
        checkEq(1, a1Meta.epoch, "metadata-only keeps epoch=1");
        checkEq("nvim", a1Meta.tiles.get(0).title, "metadata refreshed");
        check(a1Meta.tiles.get(0).imeActive, "imeActive refreshed");

        /* Resize within 1080p cell with scale=1.5 */
        planner.setResizeRequest(1, 1000, 600, 1.5);
        CastAtlasLogic.AtlasLayout a2 = planner.reconcile(oneRenamed, "avc1.640033", 60, false);
        checkEq(2, a2.epoch, "resize bumps epoch=2");
        CastAtlasLogic.Tile rt = a2.tiles.get(0);
        checkEq(180, rt.scale120, "scale 1.5 -> 180");
        checkEq(1500, rt.w, "phys w = 1000 * 1.5");
        checkEq(900, rt.h, "phys h = 600 * 1.5");
        checkEq(1000, rt.lw, "logical w = 1000");
        checkEq(600, rt.lh, "logical h = 600");

        /* Oversized request clamped to cell bounds; scale clamped to [1.0, 2.0] */
        planner.setResizeRequest(1, 9999, 9999, 5.0);
        CastAtlasLogic.AtlasLayout a3 = planner.reconcile(oneRenamed, "avc1.640033", 60, false);
        checkEq(3, a3.epoch, "oversize clamp bumps epoch=3");
        CastAtlasLogic.Tile ct = a3.tiles.get(0);
        checkEq(240, ct.scale120, "scale clamped to 2.0 (240)");
        check(ct.w <= 1920 && ct.h <= 1080, "clamped physical inside 1080p cell");
        checkEq(960, ct.lw, "logical w clamped to 1920/2");
        checkEq(540, ct.lh, "logical h clamped to 1080/2");

        /* Tiny request clamped to minimum 320x240 */
        planner.setResizeRequest(1, 50, 40, 0.5);
        CastAtlasLogic.AtlasLayout a4 = planner.reconcile(oneRenamed, "avc1.640033", 60, false);
        checkEq(4, a4.epoch, "tiny clamp bumps epoch=4");
        checkEq(120, a4.tiles.get(0).scale120, "scale clamped up to 1.0");
        checkEq(320, a4.tiles.get(0).lw, "min logical w 320");
        checkEq(240, a4.tiles.get(0).lh, "min logical h 240");

        /* Opening window 2 preserves window 1 in slot 0 even if input order flips */
        CastAtlasLogic.AtlasLayout a5 = planner.reconcile(
            Arrays.asList(win(2, "firefox"), win(1, "nvim")), "avc1.640033", 60, false);
        checkEq(5, a5.epoch, "2nd window bumps epoch=5");
        checkEq(2560, a5.canvasW, "switched to 1440p");
        checkEq(1, a5.tiles.get(0).winId, "slot 0 stays win 1");
        checkEq(2, a5.tiles.get(1).winId, "slot 1 gets win 2");

        /* computeNext always increments monotonically */
        CastAtlasLogic.AtlasLayout a6 = planner.computeNext(Arrays.asList(win(2, "firefox"), win(1, "nvim")), "avc1.640033", 60, false);
        checkEq(6, a6.epoch, "computeNext increments epoch=6");
    }

    private static void testUvInsetVectors() throws IOException {
        /* Inline assertions matching vectors.json */
        double[] tl = CastAtlasLogic.computeUvInset(2560, 1440, 0, 0, 1248, 688);
        checkClose(0.0001953125, tl[0], "tl u0");
        checkClose(0.00034722222222222224, tl[1], "tl v0");
        checkClose(0.4873046875, tl[2], "tl u1");
        checkClose(0.4774305555555556, tl[3], "tl v1");

        double[] br = CastAtlasLogic.computeUvInset(2560, 1440, 1312, 752, 1248, 688);
        checkClose(0.5126953125, br[0], "br u0");
        checkClose(0.5225694444444444, br[1], "br v0");
        checkClose(0.9998046875, br[2], "br u1");
        checkClose(0.9996527777777778, br[3], "br v1");

        /* Dynamic verification against sibling ../aquicast/spec/vectors/vectors.json if present */
        Path p = Paths.get("../aquicast/spec/vectors/vectors.json");
        if (!Files.isRegularFile(p)) return;
        JsonStream js = new JsonStream(new ByteArrayInputStream(Files.readAllBytes(p)));
        js.expect('{');
        int checked = 0;
        while (!js.tryConsume('}')) {
            String key = js.readString();
            js.expect(':');
            if ("uvInset".equals(key)) {
                js.expect('[');
                while (!js.tryConsume(']')) {
                    js.expect('{');
                    int texW = 0, texH = 0, x = 0, y = 0, w = 0, h = 0;
                    double u0 = 0, v0 = 0, u1 = 0, v1 = 0;
                    String name = "";
                    while (!js.tryConsume('}')) {
                        String fk = js.readString();
                        js.expect(':');
                        switch (fk) {
                            case "name": name = js.readString(); break;
                            case "texW": texW = (int) js.readLongOrSkip(); break;
                            case "texH": texH = (int) js.readLongOrSkip(); break;
                            case "x":    x = (int) js.readLongOrSkip(); break;
                            case "y":    y = (int) js.readLongOrSkip(); break;
                            case "w":    w = (int) js.readLongOrSkip(); break;
                            case "h":    h = (int) js.readLongOrSkip(); break;
                            case "u0":   u0 = js.readDoubleOrSkip(); break;
                            case "v0":   v0 = js.readDoubleOrSkip(); break;
                            case "u1":   u1 = js.readDoubleOrSkip(); break;
                            case "v1":   v1 = js.readDoubleOrSkip(); break;
                            default:     js.skipValue(0); break;
                        }
                        if (!js.tryConsume(',')) { js.expect('}'); break; }
                    }
                    double[] uv = CastAtlasLogic.computeUvInset(texW, texH, x, y, w, h);
                    checkClose(u0, uv[0], "vectors.json uvInset " + name + " u0");
                    checkClose(v0, uv[1], "vectors.json uvInset " + name + " v0");
                    checkClose(u1, uv[2], "vectors.json uvInset " + name + " u1");
                    checkClose(v1, uv[3], "vectors.json uvInset " + name + " v1");
                    checked++;
                    if (!js.tryConsume(',')) { js.expect(']'); break; }
                }
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
        checkEq(3, checked, "vectors.json uvInset count");
    }

    private static CastAtlasLogic.WindowSpec winFocused(int id, String title, boolean focused) {
        return new CastAtlasLogic.WindowSpec(id, title, title, 0, focused, false);
    }

    private static void testRecommendedBitrateAnchorsAndInterpolation() {
        /* Exact anchors */
        checkEq(4_000_000, CastAtlasLogic.recommendedBitrate(640, 480, true), "480p HEVC 4M");
        checkEq(6_000_000, CastAtlasLogic.recommendedBitrate(640, 480, false), "480p H264 6M");
        checkEq(4_000_000, CastAtlasLogic.recommendedBitrate(320, 240, true), "<480p clamps HEVC 4M");
        checkEq(6_000_000, CastAtlasLogic.recommendedBitrate(0, 0, false), "0px clamps H264 6M");
        checkEq(8_000_000, CastAtlasLogic.recommendedBitrate(1920, 1080, true), "1080p HEVC 8M exact");
        checkEq(12_000_000, CastAtlasLogic.recommendedBitrate(1920, 1080, false), "1080p H264 12M exact");
        checkEq(12_000_000, CastAtlasLogic.recommendedBitrate(2560, 1440, true), "1440p HEVC 12M exact");
        checkEq(18_000_000, CastAtlasLogic.recommendedBitrate(2560, 1440, false), "1440p H264 18M exact");
        checkEq(20_000_000, CastAtlasLogic.recommendedBitrate(3840, 2160, true), "4K HEVC 20M exact");
        checkEq(28_000_000, CastAtlasLogic.recommendedBitrate(3840, 2160, false), "4K H264 28M exact");
        checkEq(20_000_000, CastAtlasLogic.recommendedBitrate(4096, 2160, true), ">4K caps HEVC 20M");

        /* Smooth monotonic interpolation */
        int b720Hevc = CastAtlasLogic.recommendedBitrate(1280, 720, true);
        int b720Avc = CastAtlasLogic.recommendedBitrate(1280, 720, false);
        check(b720Hevc > 4_000_000 && b720Hevc < 8_000_000, "720p HEVC smoothly between 4M and 8M");
        check(b720Avc > 6_000_000 && b720Avc < 12_000_000, "720p H264 smoothly between 6M and 12M");

        int bMidHevc = CastAtlasLogic.recommendedBitrate(2240, 1260, true);
        check(bMidHevc > 8_000_000 && bMidHevc < 12_000_000, "1080p..1440p HEVC smoothly interpolated");
        int bHiAvc = CastAtlasLogic.recommendedBitrate(3200, 1800, false);
        check(bHiAvc > 18_000_000 && bHiAvc < 28_000_000, "1440p..4K H264 smoothly interpolated");
    }

    private static void testAdaptiveCanvasDeviceProfilesAndHysteresis() {
        CastAtlasLogic.EncoderCaps def = CastAtlasLogic.EncoderCaps.DEFAULT_CAPS;
        check(def.minW == 320 && def.maxW == 4096 && def.minH == 240 && def.maxH == 2160
            && def.alignW == 16 && def.alignH == 16, "DEFAULT_CAPS values");

        /* Sanitization of bad EncoderCaps */
        CastAtlasLogic.EncoderCaps san = new CastAtlasLogic.EncoderCaps(10, 50, 20, 30, 4, 8);
        check(san.minW == 64 && san.maxW == 64 && san.minH == 64 && san.maxH == 64
            && san.alignW == 16 && san.alignH == 16, "EncoderCaps sanitizes bounds and align");

        /* Invalid viewport falls back to 1080p 1x */
        CastAtlasLogic.CanvasChoice inv = CastAtlasLogic.computeAdaptiveCanvas(0, 900, 2.0, false, def);
        check(inv.canvasW == 1920 && inv.canvasH == 1080 && inv.scale120 == 120, "invalid vw -> 1080p");

        /* 1. 16:10 laptop (1440x900 @ dpr=2.0) */
        CastAtlasLogic.CanvasChoice lapAuto = CastAtlasLogic.computeAdaptiveCanvas(1440, 900, 2.0, false, def);
        check(lapAuto.canvasW % 16 == 0 && lapAuto.canvasH % 16 == 0, "laptop 16:10 aligned to 16");
        check((long) lapAuto.canvasW * lapAuto.canvasH <= CastAtlasLogic.MAX_PX_AUTO, "laptop auto within pixel budget");
        check(Math.abs(((double) lapAuto.canvasW / lapAuto.canvasH) / (1440.0 / 900.0) - 1.0) < 0.02,
            "laptop 16:10 preserves aspect ratio");
        check(lapAuto.scale120 > 180 && lapAuto.scale120 <= 240, "laptop 16:10 HiDPI scale120");
        CastAtlasLogic.CanvasChoice lap4k = CastAtlasLogic.computeAdaptiveCanvas(1440, 900, 2.0, true, def);
        checkEq(2880, lap4k.canvasW, "laptop 16:10 4K Retina width (16px aligned)");
        checkEq(1792, lap4k.canvasH, "laptop 16:10 4K Retina height aligned down to 16 (1800 -> 1792)");
        checkEq(239, lap4k.scale120, "laptop 16:10 4K scale120 (min(2880/1440, 1792/900)*120)");

        /* 2. 21:9 ultrawide (2560x1080 @ 1.0 and 3440x1440 @ 1.0) */
        CastAtlasLogic.CanvasChoice uw1080 = CastAtlasLogic.computeAdaptiveCanvas(2560, 1080, 1.0, false, def);
        checkEq(2560, uw1080.canvasW, "21:9 2560x1080 width");
        checkEq(1072, uw1080.canvasH, "21:9 2560x1080 height aligned down to 16");
        checkEq(120, uw1080.scale120, "21:9 1x scale120");
        CastAtlasLogic.CanvasChoice uw1440Auto = CastAtlasLogic.computeAdaptiveCanvas(3440, 1440, 1.0, false, def);
        check((long) uw1440Auto.canvasW * uw1440Auto.canvasH <= CastAtlasLogic.MAX_PX_AUTO, "3440x1440 auto within budget");
        check(Math.abs(((double) uw1440Auto.canvasW / uw1440Auto.canvasH) / (3440.0 / 1440.0) - 1.0) < 0.02,
            "3440x1440 auto preserves 21:9 aspect");
        CastAtlasLogic.CanvasChoice uw14404k = CastAtlasLogic.computeAdaptiveCanvas(3440, 1440, 1.0, true, def);
        checkEq(3440, uw14404k.canvasW, "3440x1440 4K full width");
        checkEq(1440, uw14404k.canvasH, "3440x1440 4K full height");

        /* 3. 9:10 half-screen vertical split (960x1080 @ 1.0) */
        CastAtlasLogic.CanvasChoice half = CastAtlasLogic.computeAdaptiveCanvas(960, 1080, 1.0, false, def);
        checkEq(960, half.canvasW, "9:10 half-screen width");
        checkEq(1072, half.canvasH, "9:10 half-screen height");

        /* 4. iPad Air landscape (1180x820 @ 2.0) & portrait (820x1180 @ 2.0 hitting maxH=2160) */
        CastAtlasLogic.CanvasChoice ipadLand = CastAtlasLogic.computeAdaptiveCanvas(1180, 820, 2.0, false, def);
        check((long) ipadLand.canvasW * ipadLand.canvasH <= CastAtlasLogic.MAX_PX_AUTO, "iPad Air landscape budget");
        check(ipadLand.canvasW > ipadLand.canvasH && ipadLand.canvasW % 16 == 0 && ipadLand.canvasH % 16 == 0,
            "iPad Air landscape aligned");
        CastAtlasLogic.CanvasChoice ipadPort = CastAtlasLogic.computeAdaptiveCanvas(820, 1180, 2.0, false, def);
        check(ipadPort.canvasH <= def.maxH && ipadPort.canvasW <= def.maxW, "iPad Air portrait within maxH");
        check(Math.abs(((double) ipadPort.canvasW / ipadPort.canvasH) / (820.0 / 1180.0) - 1.0) < 0.02,
            "iPad Air portrait preserves aspect under maxH cap");

        /* 5. VR 4:3 (1600x1200 @ 1.5) */
        CastAtlasLogic.CanvasChoice vr = CastAtlasLogic.computeAdaptiveCanvas(1600, 1200, 1.5, false, def);
        check((long) vr.canvasW * vr.canvasH <= CastAtlasLogic.MAX_PX_AUTO, "VR 4:3 within auto budget");
        check(Math.abs(((double) vr.canvasW / vr.canvasH) / (4.0 / 3.0) - 1.0) < 0.02, "VR 4:3 aspect preserved");

        /* 6. Custom 64px aligned caps */
        CastAtlasLogic.EncoderCaps c64 = new CastAtlasLogic.EncoderCaps(320, 2000, 240, 1500, 64, 64);
        CastAtlasLogic.CanvasChoice ch64 = CastAtlasLogic.computeAdaptiveCanvas(1920, 1080, 2.0, true, c64);
        check(ch64.canvasW % 64 == 0 && ch64.canvasH % 64 == 0, "custom 64px alignment");
        check(ch64.canvasW <= 2000 && ch64.canvasH <= 1500, "never exceeds custom caps.maxW/maxH");

        /* 7. shouldReopenCanvas hysteresis */
        check(CastAtlasLogic.shouldReopenCanvas(0, 0, 1920, 1080), "zero cur -> reopen");
        check(CastAtlasLogic.shouldReopenCanvas(1920, 1080, 0, 1080), "zero target -> reopen");
        check(CastAtlasLogic.shouldReopenCanvas(1920, 1080, 1936, 1080), "grow width -> reopen");
        check(CastAtlasLogic.shouldReopenCanvas(1920, 1080, 1920, 1096), "grow height -> reopen");
        check(!CastAtlasLogic.shouldReopenCanvas(2416, 1504, 2416, 1504), "exact match -> no reopen");
        check(!CastAtlasLogic.shouldReopenCanvas(2416, 1504, 1936, 1200), "mild shrink (u=0.64, same aspect) -> no reopen");
        check(CastAtlasLogic.shouldReopenCanvas(2416, 1504, 1600, 992), "heavy shrink (u<0.50) -> reopen");
        check(CastAtlasLogic.shouldReopenCanvas(2416, 1504, 1600, 1504), "aspect shift >8% -> reopen");
    }

    private static void testMode3ConstantCanvasAndCulling() {
        CastAtlasLogic.Planner planner = new CastAtlasLogic.Planner();
        check(!planner.hasViewport() && planner.getViewport() == null, "planner starts without viewport");

        /* 6 open windows on 16:10 laptop (1440x900 @ dpr=2.0) */
        List<CastAtlasLogic.WindowSpec> six = new ArrayList<>();
        for (int i = 1; i <= 6; i++) {
            six.add(winFocused(i, "win-" + i, i == 3));
        }

        /* 1-col mode with explicit visible=[1]: canvas stays constant 2416x1504, 5 offscreen windows culled */
        planner.setViewport(new CastAtlasLogic.ViewportSpec(1440, 900, 2.0, 1, Collections.singletonList(1)));
        check(planner.hasViewport(), "planner hasViewport");
        CastAtlasLogic.AtlasLayout l1 = planner.reconcile(six, CastProtocolLogic.CODEC_H264, 60, false);
        checkEq(1, l1.epoch, "mode3 initial epoch=1");
        checkEq(6, l1.tiles.size(), "all 6 windows preserved in tiles");
        check(l1.hasVisibleTiles(), "hasVisibleTiles true");
        checkEq(1, l1.visibleCount(), "1 visible tile in 1-col");
        CastAtlasLogic.Tile t1 = l1.tiles.get(0);
        check(t1.winId == 1 && t1.streamId == CastAtlasLogic.STREAM_ID_ATLAS
            && t1.x == 0 && t1.y == 0 && t1.w == l1.canvasW && t1.h == l1.canvasH,
            "win1 fills 1-col canvas");
        for (int i = 1; i < 6; i++) {
            CastAtlasLogic.Tile culled = l1.tiles.get(i);
            check(culled.winId == i + 1 && culled.streamId == 0
                && culled.x == 0 && culled.y == 0 && culled.w == 0 && culled.h == 0,
                "win " + (i + 1) + " culled in order");
            checkEq(t1.lw, culled.lw, "culled 1-col logical width matches column");
            checkEq(t1.lh, culled.lh, "culled 1-col logical height matches column");
            checkEq(t1.scale120, culled.scale120, "culled scale120 matches viewport");
        }

        /* Constant-canvas 1 <-> 2 col switch: SAME canvasW/canvasH, epoch bumps, 64px CTU-aligned cells */
        planner.setViewport(new CastAtlasLogic.ViewportSpec(1440, 900, 2.0, 2, Arrays.asList(1, 2)));
        CastAtlasLogic.AtlasLayout l2 = planner.reconcile(six, CastProtocolLogic.CODEC_H264, 60, false);
        check(l2.sameCanvas(l1), "1->2 col switch keeps EXACT same canvas (zero encoder reopen)");
        checkEq(2, l2.epoch, "1->2 col switch bumps epoch=2");
        checkEq(6, l2.tiles.size(), "still all 6 windows");
        checkEq(2, l2.visibleCount(), "2 visible tiles");
        CastAtlasLogic.Tile v1 = l2.tiles.get(0);
        CastAtlasLogic.Tile v2 = l2.tiles.get(1);
        check(v1.streamId == 1 && v2.streamId == 1, "win1 & win2 visible");
        check(v1.w % 64 == 0 && v2.x % 64 == 0, "CTU 64px aligned horizontal 2x1 cells");
        checkEq(64, v2.x - (v1.x + v1.w), "64px gutter between columns");
        check(v2.x + v2.w <= l2.canvasW && v1.h == l2.canvasH && v2.h == l2.canvasH, "2x1 fits canvas");
        CastAtlasLogic.Tile c3 = l2.tiles.get(2);
        check(c3.streamId == 0 && c3.lw == v1.lw && c3.lh == v1.lh, "culled window logical size matches 2-col width");

        /* Scroll active set from [1, 2] -> [2, 3]: same canvas, epoch bumps, slotOrder stays [1..6] */
        planner.setViewport(new CastAtlasLogic.ViewportSpec(1440, 900, 2.0, 2, Arrays.asList(2, 3)));
        CastAtlasLogic.AtlasLayout l3 = planner.reconcile(six, CastProtocolLogic.CODEC_H264, 60, false);
        check(l3.sameCanvas(l2), "scroll keeps constant canvas");
        checkEq(3, l3.epoch, "visible<->culled transition bumps epoch=3");
        check(Arrays.equals(new int[]{1, 2, 3, 4, 5, 6}, l3.winIdsArray()), "slotOrder preserved [1..6]");
        check(l3.findTile(1).streamId == 0 && l3.findTile(2).streamId == 1 && l3.findTile(3).streamId == 1,
            "win1 culled, win2 left, win3 right");
        check(l3.findTile(2).x == 0 && l3.findTile(3).x == l3.findTile(2).w + 64, "win2 left slot, win3 right slot");

        /* Closing visible windows [2, 3] falls back to cols=2 anchored on focused/rightmost */
        List<CastAtlasLogic.WindowSpec> remaining = Arrays.asList(
            winFocused(1, "w1", false), winFocused(4, "w4", false),
            winFocused(5, "w5", false), winFocused(6, "w6", false));
        CastAtlasLogic.AtlasLayout l4 = planner.reconcile(remaining, CastProtocolLogic.CODEC_H264, 60, false);
        checkEq(4, l4.epoch, "closing visible windows bumps epoch");
        checkEq(2, l4.visibleCount(), "fallback picks cols=2 visible");
        check(l4.findTile(5).streamId == 1 && l4.findTile(6).streamId == 1,
            "unfocused fallback selects rightmost 2 windows [5, 6]");

        /* Empty visibleWinIds with focused middle window anchors on focused window */
        planner.setViewport(new CastAtlasLogic.ViewportSpec(1440, 900, 2.0, 2, Collections.emptyList()));
        List<CastAtlasLogic.WindowSpec> focusedMid = Arrays.asList(
            winFocused(1, "w1", false), winFocused(4, "w4", true),
            winFocused(5, "w5", false), winFocused(6, "w6", false));
        CastAtlasLogic.AtlasLayout l5 = planner.reconcile(focusedMid, CastProtocolLogic.CODEC_H264, 60, false);
        check(l5.findTile(4).streamId == 1 && l5.findTile(5).streamId == 1,
            "empty visible anchors on focused win4 + neighbor win5");

        /* Locked constant canvas during fast-shrink: canvas stays lockedW x lockedH, tiles pack inside target */
        int lockedW = l5.canvasW;
        int lockedH = l5.canvasH;
        planner.setViewport(new CastAtlasLogic.ViewportSpec(1100, 700, 2.0, 1, Collections.singletonList(4)));
        CastAtlasLogic.AtlasLayout lShrink = planner.reconcile(
            focusedMid, CastProtocolLogic.CODEC_H264, 60, false, lockedW, lockedH);
        checkEq(lockedW, lShrink.canvasW, "locked canvasW preserved on fast-shrink");
        checkEq(lockedH, lShrink.canvasH, "locked canvasH preserved on fast-shrink");
        CastAtlasLogic.CanvasChoice shrinkTarget = CastAtlasLogic.computeAdaptiveCanvas(
            1100, 700, 2.0, false, CastAtlasLogic.EncoderCaps.DEFAULT_CAPS);
        checkEq(Math.min(shrinkTarget.canvasW, lockedW), lShrink.findTile(4).w, "tile packs to target availW");
        checkEq(Math.min(shrinkTarget.canvasH, lockedH), lShrink.findTile(4).h, "tile packs to target availH");

        /* Portrait / 9:10 half-screen 2-window split uses vertical 1x2 */
        CastAtlasLogic.ViewportSpec tallVp = new CastAtlasLogic.ViewportSpec(960, 1080, 1.0, 2, Arrays.asList(1, 4));
        CastAtlasLogic.AtlasLayout lTall = CastAtlasLogic.packViewport(
            1, focusedMid, null, tallVp, CastAtlasLogic.EncoderCaps.DEFAULT_CAPS, CastProtocolLogic.CODEC_H264, 60, false);
        CastAtlasLogic.Tile top = lTall.findTile(1);
        CastAtlasLogic.Tile bot = lTall.findTile(4);
        check(top.x == 0 && top.y == 0 && bot.x == 0 && bot.y == top.h + 64, "9:10 portrait splits vertically 1x2");
        check(top.w == lTall.canvasW && bot.w == lTall.canvasW && bot.y + bot.h <= lTall.canvasH, "1x2 spans width");

        /* 4 visible windows use 2x2 with 64px gutters */
        CastAtlasLogic.ViewportSpec quadVp = new CastAtlasLogic.ViewportSpec(1440, 900, 2.0, 2, Arrays.asList(1, 4, 5, 6));
        CastAtlasLogic.AtlasLayout lQuad = CastAtlasLogic.packViewport(
            1, focusedMid, null, quadVp, CastAtlasLogic.EncoderCaps.DEFAULT_CAPS, CastProtocolLogic.CODEC_H264, 60, false);
        checkEq(4, lQuad.visibleCount(), "4 visible windows");
        checkEq(64, lQuad.findTile(4).x - (lQuad.findTile(1).x + lQuad.findTile(1).w), "2x2 h-gutter 64");
        checkEq(64, lQuad.findTile(5).y - (lQuad.findTile(1).y + lQuad.findTile(1).h), "2x2 v-gutter 64");

        /* clearViewport returns to legacy v1.0 behavior (capped at 4 windows) */
        planner.clearViewport();
        check(!planner.hasViewport(), "clearViewport clears viewport");
        CastAtlasLogic.AtlasLayout legacy = planner.reconcile(six, CastProtocolLogic.CODEC_H264, 60, false);
        checkEq(4, legacy.tiles.size(), "legacy mode caps at 4 windows");
        checkEq(2560, legacy.canvasW, "legacy 4-win canvas 1440p");

        /* MAX_STREAM_WINDOWS (64) cap + ResizePref inside Mode 3 + setEncoderCaps + reset */
        planner.setEncoderCaps(new CastAtlasLogic.EncoderCaps(320, 2048, 240, 1536, 32, 32));
        planner.setViewport(new CastAtlasLogic.ViewportSpec(1440, 900, 2.0, 2, Arrays.asList(1, 2)));
        planner.setResizeRequest(1, 600, 500, 1.5);
        List<CastAtlasLogic.WindowSpec> seventy = new ArrayList<>(70);
        for (int i = 1; i <= 70; i++) seventy.add(winFocused(i, "w" + i, i == 1));
        CastAtlasLogic.AtlasLayout lCap = planner.reconcile(seventy, CastProtocolLogic.CODEC_H264, 60, true);
        checkEq(CastAtlasLogic.MAX_STREAM_WINDOWS, lCap.tiles.size(), "Mode 3 caps tracked windows at 64");
        checkEq(2, lCap.visibleCount(), "Mode 3 still renders only 2 visible");
        check(lCap.canvasW <= 2048 && lCap.canvasH <= 1536 && lCap.canvasW % 32 == 0 && lCap.canvasH % 32 == 0,
            "Planner respects setEncoderCaps");
        CastAtlasLogic.Tile resized = lCap.findTile(1);
        check(resized.streamId == 1 && resized.scale120 == 180 && resized.lw == 600 && resized.lh == 500,
            "Mode 3 visible tile respects ResizePref");

        /* resetLayoutOnly preserves viewport & encoderCaps while clearing currentLayout so retry bumps epoch */
        int epochBeforeFail = lCap.epoch;
        planner.resetLayoutOnly();
        check(planner.hasViewport() && planner.currentLayout() == null,
            "resetLayoutOnly clears currentLayout but preserves viewport");
        CastAtlasLogic.AtlasLayout lRetry = planner.reconcile(seventy, CastProtocolLogic.CODEC_H264, 60, true);
        check(lRetry.epoch > epochBeforeFail, "retry reconcile after resetLayoutOnly bumps epoch");
        check(lRetry.canvasW <= 2048 && lRetry.canvasH <= 1536 && lRetry.canvasW % 32 == 0 && lRetry.canvasH % 32 == 0,
            "resetLayoutOnly preserves encoderCaps");

        /* Legacy v1.0 locked canvas shrink: tiles NEVER exceed encoder-verified canvas bounds */
        planner.clearViewport();
        planner.resetLayoutOnly();
        List<CastAtlasLogic.WindowSpec> four = Arrays.asList(
            win(1, "a"), win(2, "b"), win(3, "c"), win(4, "d"));
        CastAtlasLogic.AtlasLayout lShrunk = planner.reconcile(
            four, CastProtocolLogic.CODEC_H264, 60, true, 1280, 720);
        checkEq(1280, lShrunk.canvasW, "legacy locked shrink canvasW == encW");
        checkEq(720, lShrunk.canvasH, "legacy locked shrink canvasH == encH");
        checkEq(4, lShrunk.tiles.size(), "legacy locked shrink keeps all 4 tiles");
        for (CastAtlasLogic.Tile t : lShrunk.tiles) {
            check(t.x >= 0 && t.y >= 0 && t.w > 0 && t.h > 0
                && t.x + t.w <= 1280 && t.y + t.h <= 720,
                "legacy locked shrink tile within 1280x720 bounds");
        }
        check(lShrunk.tiles.get(1).x - (lShrunk.tiles.get(0).x + lShrunk.tiles.get(0).w) >= 64,
            "legacy locked shrink preserves 64px h-gutter");
        check(lShrunk.tiles.get(2).y - (lShrunk.tiles.get(0).y + lShrunk.tiles.get(0).h) >= 64,
            "legacy locked shrink preserves 64px v-gutter");

        planner.reset();
        check(!planner.hasViewport() && planner.currentLayout() == null, "reset clears viewport and layout");
    }

    private static void testPointerLockPropagationAndMetadataEpoch() {
        /* Default constructors set ptrLocked=false; extended constructors preserve ptrLocked */
        CastAtlasLogic.WindowSpec defWin = new CastAtlasLogic.WindowSpec(1, "a", "app", 0, true, false);
        check(!defWin.ptrLocked, "6-arg WindowSpec defaults ptrLocked=false");
        CastAtlasLogic.WindowSpec lockedWin = new CastAtlasLogic.WindowSpec(2, "fps", "game", 0, true, false, true);
        check(lockedWin.ptrLocked, "7-arg WindowSpec preserves ptrLocked=true");

        CastAtlasLogic.Tile defTile = new CastAtlasLogic.Tile(1, 1, 0, 0, 100, 100, 100, 100, 120, "a", "app", 0, true, false);
        check(!defTile.ptrLocked, "14-arg Tile defaults ptrLocked=false");
        CastAtlasLogic.Tile lockedTile = new CastAtlasLogic.Tile(2, 1, 0, 0, 100, 100, 100, 100, 120, "fps", "game", 0, true, false, true);
        check(lockedTile.ptrLocked, "15-arg Tile preserves ptrLocked=true");

        /* Legacy pack propagates ptrLocked */
        CastAtlasLogic.AtlasLayout legacyPacked = CastAtlasLogic.pack(1,
            Arrays.asList(defWin, lockedWin), null, CastProtocolLogic.CODEC_H264, 60, false);
        check(!legacyPacked.findTile(1).ptrLocked, "pack propagates ptrLocked=false");
        check(legacyPacked.findTile(2).ptrLocked, "pack propagates ptrLocked=true");

        /* Mode 3 packViewport propagates ptrLocked to both visible AND culled tiles */
        List<CastAtlasLogic.WindowSpec> vpWins = Arrays.asList(
            new CastAtlasLogic.WindowSpec(1, "vis-locked", "game1", 0, true, false, true),
            new CastAtlasLogic.WindowSpec(2, "vis-free", "term", 0, false, false, false),
            new CastAtlasLogic.WindowSpec(3, "culled-locked", "game2", 0, false, false, true),
            new CastAtlasLogic.WindowSpec(4, "culled-free", "notes", 0, false, false, false)
        );
        CastAtlasLogic.ViewportSpec vp = new CastAtlasLogic.ViewportSpec(1440, 900, 2.0, 2, Arrays.asList(1, 2));
        CastAtlasLogic.AtlasLayout vpPacked = CastAtlasLogic.packViewport(
            1, vpWins, null, vp, CastAtlasLogic.EncoderCaps.DEFAULT_CAPS, CastProtocolLogic.CODEC_H264, 60, false);
        check(vpPacked.findTile(1).streamId == CastAtlasLogic.STREAM_ID_ATLAS && vpPacked.findTile(1).ptrLocked,
            "packViewport propagates ptrLocked=true on visible tile");
        check(vpPacked.findTile(2).streamId == CastAtlasLogic.STREAM_ID_ATLAS && !vpPacked.findTile(2).ptrLocked,
            "packViewport propagates ptrLocked=false on visible tile");
        check(vpPacked.findTile(3).streamId == 0 && vpPacked.findTile(3).ptrLocked,
            "packViewport propagates ptrLocked=true on culled tile");
        check(vpPacked.findTile(4).streamId == 0 && !vpPacked.findTile(4).ptrLocked,
            "packViewport propagates ptrLocked=false on culled tile");

        /* Planner.reconcile (legacy): toggling ptrLocked alone does NOT bump epoch */
        CastAtlasLogic.Planner legacyPlanner = new CastAtlasLogic.Planner();
        CastAtlasLogic.AtlasLayout r1 = legacyPlanner.reconcile(
            Collections.singletonList(new CastAtlasLogic.WindowSpec(1, "game", "game", 0, true, false, false)),
            CastProtocolLogic.CODEC_H264, 60, false);
        checkEq(1, r1.epoch, "legacy initial epoch=1");
        check(!r1.findTile(1).ptrLocked, "legacy initial ptrLocked=false");

        CastAtlasLogic.AtlasLayout r2 = legacyPlanner.reconcile(
            Collections.singletonList(new CastAtlasLogic.WindowSpec(1, "game", "game", 0, true, false, true)),
            CastProtocolLogic.CODEC_H264, 60, false);
        checkEq(1, r2.epoch, "legacy ptrLocked true keeps epoch=1");
        check(r2.sameGeometry(r1), "ptrLocked change keeps sameGeometry");
        check(r2.findTile(1).ptrLocked, "legacy tile ptrLocked updated to true");

        CastAtlasLogic.AtlasLayout r3 = legacyPlanner.reconcile(
            Collections.singletonList(new CastAtlasLogic.WindowSpec(1, "game", "game", 0, true, false, false)),
            CastProtocolLogic.CODEC_H264, 60, false);
        checkEq(1, r3.epoch, "legacy ptrLocked false keeps epoch=1");
        check(!r3.findTile(1).ptrLocked, "legacy tile ptrLocked updated to false");

        /* Planner.reconcile (Mode 3 viewport): toggling ptrLocked on visible & culled does NOT bump epoch */
        CastAtlasLogic.Planner vpPlanner = new CastAtlasLogic.Planner();
        vpPlanner.setViewport(new CastAtlasLogic.ViewportSpec(1440, 900, 2.0, 1, Collections.singletonList(1)));
        CastAtlasLogic.AtlasLayout m1 = vpPlanner.reconcile(Arrays.asList(
            new CastAtlasLogic.WindowSpec(1, "game", "game", 0, true, false, false),
            new CastAtlasLogic.WindowSpec(2, "bg", "bg", 0, false, false, false)
        ), CastProtocolLogic.CODEC_H264, 60, false);
        checkEq(1, m1.epoch, "mode3 ptrLock initial epoch=1");
        check(!m1.findTile(1).ptrLocked && !m1.findTile(2).ptrLocked, "mode3 initial ptrLocked=false");

        CastAtlasLogic.AtlasLayout m2 = vpPlanner.reconcile(Arrays.asList(
            new CastAtlasLogic.WindowSpec(1, "game", "game", 0, true, false, true),
            new CastAtlasLogic.WindowSpec(2, "bg", "bg", 0, false, false, true)
        ), CastProtocolLogic.CODEC_H264, 60, false);
        checkEq(1, m2.epoch, "mode3 ptrLocked toggle keeps epoch=1");
        check(m2.findTile(1).streamId == CastAtlasLogic.STREAM_ID_ATLAS && m2.findTile(1).ptrLocked,
            "mode3 visible tile ptrLocked refreshed to true");
        check(m2.findTile(2).streamId == 0 && m2.findTile(2).ptrLocked,
            "mode3 culled tile ptrLocked refreshed to true");
    }

    public static void main(String[] args) throws Exception {
        testZeroToFourWindowsPacking();
        test4kOptIn();
        testResizeClampingAndEpochMonotonicity();
        testUvInsetVectors();
        testRecommendedBitrateAnchorsAndInterpolation();
        testAdaptiveCanvasDeviceProfilesAndHysteresis();
        testMode3ConstantCanvasAndCulling();
        testPointerLockPropagationAndMetadataEpoch();
        System.out.println("CastAtlasLogicTest: all " + passed + " checks passed");
    }
}
