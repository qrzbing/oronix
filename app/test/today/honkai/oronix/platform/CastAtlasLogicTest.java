package today.honkai.oronix.platform;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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

    private static void checkLayoutsPixelEqual(CastAtlasLogic.AtlasLayout expected,
                                               CastAtlasLogic.AtlasLayout actual, String label) {
        checkEq(expected.canvasW, actual.canvasW, label + " canvasW");
        checkEq(expected.canvasH, actual.canvasH, label + " canvasH");
        checkEq(expected.fps, actual.fps, label + " fps");
        checkEq(expected.gutter, actual.gutter, label + " gutter");
        checkEq(expected.codec, actual.codec, label + " codec");
        checkEq(expected.tiles.size(), actual.tiles.size(), label + " tile count");
        for (int i = 0; i < expected.tiles.size(); i++) {
            CastAtlasLogic.Tile e = expected.tiles.get(i);
            CastAtlasLogic.Tile a = actual.tiles.get(i);
            checkEq(e.winId, a.winId, label + " tile[" + i + "].winId");
            checkEq(e.streamId, a.streamId, label + " tile[" + i + "].streamId");
            checkEq(e.x, a.x, label + " tile[" + i + "].x");
            checkEq(e.y, a.y, label + " tile[" + i + "].y");
            checkEq(e.w, a.w, label + " tile[" + i + "].w");
            checkEq(e.h, a.h, label + " tile[" + i + "].h");
            checkEq(e.lw, a.lw, label + " tile[" + i + "].lw");
            checkEq(e.lh, a.lh, label + " tile[" + i + "].lh");
            checkEq(e.scale120, a.scale120, label + " tile[" + i + "].scale120");
        }
    }

    private static void testFanOutMultiBrowserLayoutAndThermalGuardrail() {
        checkEq(30, CastAtlasLogic.THERMAL_GUARD_4K_FPS, "THERMAL_GUARD_4K_FPS=30");

        /* 1. ClientView sanitization & helpers */
        CastAtlasLogic.ClientView winModeView = new CastAtlasLogic.ClientView(
            "cid1", "window", 1280, 800, 1.5, 2, Arrays.asList(3, 3, 0, -1, 4), 10L);
        check(winModeView.isWindowMode(), "window mode recognized");
        checkEq(1, winModeView.cols, "window mode forces cols=1");
        checkEq(Arrays.asList(3, 4), winModeView.visibleWinIds, "visibleWinIds deduped positive");
        CastAtlasLogic.ViewportSpec vs = winModeView.toViewportSpec();
        check(vs.vw == 1280 && vs.vh == 800 && Math.abs(vs.dpr - 1.5) < 1e-9 && vs.cols == 1
            && vs.visibleWinIds.equals(Arrays.asList(3, 4)), "toViewportSpec matches ClientView");

        CastAtlasLogic.ClientView badView = new CastAtlasLogic.ClientView(
            null, "bogus", -10, -20, Double.NaN, 9, null, 0L);
        check(!badView.isWindowMode() && "workspace".equals(badView.mode) && "".equals(badView.clientId)
            && badView.vw == 0 && badView.vh == 0 && Math.abs(badView.dpr - 1.0) < 1e-9
            && badView.cols == 1 && badView.visibleWinIds.isEmpty(), "ClientView sanitizes invalid fields");

        List<CastAtlasLogic.WindowSpec> six = new ArrayList<>();
        for (int i = 1; i <= 6; i++) {
            six.add(new CastAtlasLogic.WindowSpec(i, "win-" + i, "app-" + i, i == 6 ? 1 : 0, i == 2, i == 3, i == 5));
        }

        /* 2. N=0 delegates to legacy pack() */
        CastAtlasLogic.AtlasLayout n0 = CastAtlasLogic.packFanOut(
            1, six, null, Collections.emptyList(), CastAtlasLogic.DEFAULT_CAPS, CastProtocolLogic.CODEC_H264, 60, false);
        CastAtlasLogic.AtlasLayout legacy4 = CastAtlasLogic.pack(1, six, null, CastProtocolLogic.CODEC_H264, 60, false);
        checkLayoutsPixelEqual(legacy4, n0, "N=0 delegates to pack()");

        /* 3. N=1 (workspace & window, viewport & legacy vw=0) pixel-identical to v1.1 */
        CastAtlasLogic.ClientView n1Ws = new CastAtlasLogic.ClientView(
            "ws1", "workspace", 1440, 900, 2.0, 2, Arrays.asList(1, 2), 1L);
        CastAtlasLogic.AtlasLayout expectedN1Ws = CastAtlasLogic.packViewport(
            1, six, null, n1Ws.toViewportSpec(), CastAtlasLogic.DEFAULT_CAPS, CastProtocolLogic.CODEC_H264, 60, false);
        CastAtlasLogic.AtlasLayout actualN1Ws = CastAtlasLogic.packFanOut(
            1, six, null, Collections.singletonList(n1Ws), CastAtlasLogic.DEFAULT_CAPS, CastProtocolLogic.CODEC_H264, 60, false);
        checkLayoutsPixelEqual(expectedN1Ws, actualN1Ws, "N=1 workspace pixel-identical to packViewport");
        for (CastAtlasLogic.Tile t : actualN1Ws.tiles) {
            check(!t.claimed, "N=1 workspace tile " + t.winId + " not claimed");
        }

        CastAtlasLogic.ClientView n1Win = new CastAtlasLogic.ClientView(
            "vr1", "window", 1600, 1200, 1.5, 2, Collections.singletonList(3), 1L);
        CastAtlasLogic.AtlasLayout expectedN1Win = CastAtlasLogic.packViewport(
            1, six, null, n1Win.toViewportSpec(), CastAtlasLogic.DEFAULT_CAPS, CastProtocolLogic.CODEC_H264, 60, false);
        CastAtlasLogic.AtlasLayout actualN1Win = CastAtlasLogic.packFanOut(
            1, six, null, Collections.singletonList(n1Win), CastAtlasLogic.DEFAULT_CAPS, CastProtocolLogic.CODEC_H264, 60, false);
        checkLayoutsPixelEqual(expectedN1Win, actualN1Win, "N=1 window pixel-identical to packViewport");
        check(actualN1Win.findTile(3).claimed && !actualN1Win.findTile(1).claimed,
            "N=1 window mode marks only claimed winId=3");

        CastAtlasLogic.ClientView n1LegacyNoVp = new CastAtlasLogic.ClientView(
            "old1", "workspace", 0, 0, 1.0, 1, Collections.emptyList(), 1L);
        CastAtlasLogic.AtlasLayout actualN1Legacy = CastAtlasLogic.packFanOut(
            1, six, null, Collections.singletonList(n1LegacyNoVp), CastAtlasLogic.DEFAULT_CAPS, CastProtocolLogic.CODEC_H264, 60, false);
        checkLayoutsPixelEqual(legacy4, actualN1Legacy, "N=1 vw=0 pixel-identical to legacy pack()");

        /* 4. N=2..4 viewing different windows: 2x1 and 2x2 fixed atlases (1440p and 4K) */
        CastAtlasLogic.ClientView vA = new CastAtlasLogic.ClientView("a", "window", 1280, 800, 1.5, 1, Collections.singletonList(1), 40L);
        CastAtlasLogic.ClientView vB = new CastAtlasLogic.ClientView("b", "window", 1280, 800, 2.0, 1, Collections.singletonList(2), 30L);
        CastAtlasLogic.ClientView vC = new CastAtlasLogic.ClientView("c", "window", 1280, 800, 1.0, 1, Collections.singletonList(3), 20L);
        CastAtlasLogic.ClientView vD = new CastAtlasLogic.ClientView("d", "window", 1280, 800, 1.25, 1, Collections.singletonList(4), 10L);

        /* N=2, |V|=2 @ 1440p60 */
        CastAtlasLogic.AtlasLayout f2Auto = CastAtlasLogic.packFanOut(
            1, six, null, Arrays.asList(vA, vB), CastAtlasLogic.DEFAULT_CAPS, CastProtocolLogic.CODEC_H264, 60, false);
        check(f2Auto.canvasW == 2560 && f2Auto.canvasH == 1440 && f2Auto.fps == 60, "N=2 |V|=2 1440p60");
        checkEq(2, f2Auto.visibleCount(), "N=2 visibleCount=2");
        CastAtlasLogic.Tile f2t1 = f2Auto.findTile(1);
        CastAtlasLogic.Tile f2t2 = f2Auto.findTile(2);
        check(f2t1.x == 0 && f2t1.y == 0 && f2t1.w == 1248 && f2t1.h == 1440 && f2t1.scale120 == 180 && f2t1.claimed,
            "1440p 2x1 tile1 1248x1440 scale=1.5 claimed");
        check(f2t2.x == 1312 && f2t2.y == 0 && f2t2.w == 1248 && f2t2.h == 1440 && f2t2.scale120 == 240 && f2t2.claimed,
            "1440p 2x1 tile2 1248x1440 scale=2.0 claimed");
        checkEq(64, f2t2.x - (f2t1.x + f2t1.w), "1440p 2x1 64px gutter");
        check(f2Auto.findTile(3).streamId == 0 && !f2Auto.findTile(3).claimed, "offscreen tile3 culled & unclaimed");

        /* N=2, |V|=2 @ 4K60 */
        CastAtlasLogic.AtlasLayout f24k = CastAtlasLogic.packFanOut(
            1, six, null, Arrays.asList(vA, vB), CastAtlasLogic.DEFAULT_CAPS, CastProtocolLogic.CODEC_HEVC, 60, true);
        check(f24k.canvasW == 3840 && f24k.canvasH == 2160 && f24k.fps == 60, "N=2 |V|=2 4K stays 60fps");
        check(f24k.findTile(1).w == 1888 && f24k.findTile(1).h == 2160
            && f24k.findTile(2).x == 1952 && f24k.findTile(2).w == 1888 && f24k.findTile(2).h == 2160,
            "4K 2x1 cells 1888x2160 with 64px gutter");

        /* N=3, |V|=3 @ 1440p60 and 4K30 thermal wall guardrail */
        CastAtlasLogic.AtlasLayout f3Auto = CastAtlasLogic.packFanOut(
            1, six, null, Arrays.asList(vA, vB, vC), CastAtlasLogic.DEFAULT_CAPS, CastProtocolLogic.CODEC_H264, 60, false);
        check(f3Auto.canvasW == 2560 && f3Auto.canvasH == 1440 && f3Auto.fps == 60, "1440p |V|=3 stays 60fps");
        check(f3Auto.sameCanvas(f2Auto), "1440p |V|=2 -> |V|=3 keeps identical canvas (zero reopen)");
        check(f3Auto.findTile(1).w == 1248 && f3Auto.findTile(1).h == 688
            && f3Auto.findTile(3).x == 0 && f3Auto.findTile(3).y == 752 && f3Auto.findTile(3).h == 688,
            "1440p 2x2 cells 1248x688 with 64px gutters");

        CastAtlasLogic.AtlasLayout f34k = CastAtlasLogic.packFanOut(
            1, six, null, Arrays.asList(vA, vB, vC), CastAtlasLogic.DEFAULT_CAPS, CastProtocolLogic.CODEC_HEVC, 60, true);
        check(f34k.canvasW == 3840 && f34k.canvasH == 2160 && f34k.fps == CastAtlasLogic.THERMAL_GUARD_4K_FPS,
            "4K |V|=3 enforces thermal wall guardrail 30fps");
        check(!f34k.sameCanvas(f24k), "4K 60fps -> 30fps detected as canvas change");
        for (int id : new int[]{1, 2, 3}) {
            CastAtlasLogic.Tile t = f34k.findTile(id);
            check(t.x % 16 == 0 && t.y % 16 == 0 && t.w == 1888 && t.h == 1040 && t.h % 16 == 0
                && t.x + t.w <= 3840 && t.y + t.h <= 2160, "4K 2x2 tile " + id + " macroblock-aligned 1888x1040");
        }
        checkEq(64, f34k.findTile(2).x - (f34k.findTile(1).x + f34k.findTile(1).w), "4K 2x2 h-gutter 64");
        checkEq(64, f34k.findTile(3).y - (f34k.findTile(1).y + f34k.findTile(1).h), "4K 2x2 v-gutter 64");

        /* N=4, |V|=4 @ 1440p60 and 4K30 */
        CastAtlasLogic.AtlasLayout f4Auto = CastAtlasLogic.packFanOut(
            1, six, null, Arrays.asList(vA, vB, vC, vD), CastAtlasLogic.DEFAULT_CAPS, CastProtocolLogic.CODEC_H264, 60, false);
        check(f4Auto.canvasW == 2560 && f4Auto.canvasH == 1440 && f4Auto.fps == 60 && f4Auto.sameCanvas(f2Auto),
            "1440p |V|=4 stays 60fps on same canvas");
        check(f4Auto.findTile(4).x == 1312 && f4Auto.findTile(4).y == 752
            && f4Auto.findTile(4).w == 1248 && f4Auto.findTile(4).h == 688, "1440p |V|=4 bottom-right cell");

        CastAtlasLogic.AtlasLayout f44k = CastAtlasLogic.packFanOut(
            1, six, null, Arrays.asList(vA, vB, vC, vD), CastAtlasLogic.DEFAULT_CAPS, CastProtocolLogic.CODEC_HEVC, 60, true);
        check(f44k.canvasW == 3840 && f44k.canvasH == 2160 && f44k.fps == 30 && f44k.sameCanvas(f34k),
            "4K |V|=4 enforces 30fps and shares canvas with |V|=3");

        /* Direct computeFanOutCanvas checks (idle, |V|=1, |V|=2, |V|>=3, fixedAtlas flag) */
        CastAtlasLogic.FanOutCanvasChoice idleChoice = CastAtlasLogic.computeFanOutCanvas(
            2, 0, vA, true, CastAtlasLogic.DEFAULT_CAPS);
        check(idleChoice.fps == 60 && !idleChoice.fixedAtlas, "N>=2 |V|=0 idle @ 60fps non-fixed");
        CastAtlasLogic.FanOutCanvasChoice oneChoice = CastAtlasLogic.computeFanOutCanvas(
            2, 1, vA, false, CastAtlasLogic.DEFAULT_CAPS);
        CastAtlasLogic.CanvasChoice adaptA = CastAtlasLogic.computeAdaptiveCanvas(
            vA.vw, vA.vh, vA.dpr, false, CastAtlasLogic.DEFAULT_CAPS);
        check(oneChoice.canvasW == adaptA.canvasW && oneChoice.canvasH == adaptA.canvasH
            && oneChoice.scale120 == adaptA.scale120 && oneChoice.fps == 60 && !oneChoice.fixedAtlas,
            "N>=2 |V|=1 matches master computeAdaptiveCanvas @ 60fps");
        CastAtlasLogic.FanOutCanvasChoice two4k = CastAtlasLogic.computeFanOutCanvas(
            2, 2, vA, true, CastAtlasLogic.DEFAULT_CAPS);
        check(two4k.canvasW == 3840 && two4k.canvasH == 2160 && two4k.fps == 60 && two4k.fixedAtlas,
            "computeFanOutCanvas 4K |V|=2 -> 60fps fixedAtlas=true");
        CastAtlasLogic.FanOutCanvasChoice three4k = CastAtlasLogic.computeFanOutCanvas(
            3, 3, vA, true, CastAtlasLogic.DEFAULT_CAPS);
        check(three4k.canvasW == 3840 && three4k.canvasH == 2160 && three4k.fps == 30 && three4k.fixedAtlas,
            "computeFanOutCanvas 4K |V|=3 -> 30fps fixedAtlas=true");

        /* 5. |V| > 4 strict MRU selection, metadata/claimed preservation, and click promotion */
        CastAtlasLogic.ClientView wsHub = new CastAtlasLogic.ClientView("hub", "workspace", 1440, 900, 1.5, 2, Arrays.asList(1, 2), 40L);
        CastAtlasLogic.ClientView vr3 = new CastAtlasLogic.ClientView("vr3", "window", 1280, 800, 1.5, 1, Collections.singletonList(3), 30L);
        CastAtlasLogic.ClientView vr4 = new CastAtlasLogic.ClientView("vr4", "window", 1280, 800, 1.5, 1, Collections.singletonList(4), 20L);
        CastAtlasLogic.ClientView vr5 = new CastAtlasLogic.ClientView("vr5", "window", 1280, 800, 1.5, 1, Collections.singletonList(5), 10L);

        List<Integer> mru1 = CastAtlasLogic.selectFanOutVisibleIds(six, Arrays.asList(vr5, vr4, vr3, wsHub));
        checkEq(Arrays.asList(1, 2, 3, 4), mru1, "MRU selects top 4 by lastInteractSeq desc");

        Set<Integer> claimed1 = CastAtlasLogic.computeClaimedWinIds(six, Arrays.asList(wsHub, vr3, vr4, vr5));
        check(!claimed1.contains(1) && !claimed1.contains(2)
            && claimed1.contains(3) && claimed1.contains(4) && claimed1.contains(5) && !claimed1.contains(6),
            "claimed includes only window-mode live windows (including evicted win5)");

        CastAtlasLogic.Planner planner = new CastAtlasLogic.Planner();
        CastAtlasLogic.AtlasLayout p1 = planner.reconcileFanOut(
            six, Arrays.asList(wsHub, vr3, vr4, vr5), CastProtocolLogic.CODEC_H264, 60, false);
        checkEq(1, p1.epoch, "fanout initial epoch=1");
        checkEq(6, p1.tiles.size(), "all 6 live windows present");
        checkEq(4, p1.visibleCount(), "4 visible slots filled");
        CastAtlasLogic.Tile evicted5 = p1.findTile(5);
        check(evicted5.streamId == 0 && evicted5.x == 0 && evicted5.y == 0 && evicted5.w == 0 && evicted5.h == 0
            && evicted5.lw > 0 && evicted5.lh > 0 && "win-5".equals(evicted5.title)
            && "app-5".equals(evicted5.appId) && evicted5.ptrLocked && evicted5.claimed,
            "evicted 5th window keeps streamId=0, metadata, ptrLocked, and claimed=true");

        /* Clicking between already-visible windows (vr4 seq 20 -> 50) does NOT swap quadrants or bump epoch */
        CastAtlasLogic.ClientView vr4Clicked = new CastAtlasLogic.ClientView("vr4", "window", 1280, 800, 1.5, 1, Collections.singletonList(4), 50L);
        CastAtlasLogic.AtlasLayout p1Stable = planner.reconcileFanOut(
            six, Arrays.asList(wsHub, vr3, vr4Clicked, vr5), CastProtocolLogic.CODEC_H264, 60, false);
        checkEq(1, p1Stable.epoch, "focusing already-visible window keeps epoch=1 (zero tile churn)");
        check(p1Stable.sameGeometry(p1), "stable cell order prevents quadrant swapping on click");

        /* Clicking evicted 5th window (vr5 seq 10 -> 60) promotes win5 into V and evicts LRU (vr3 seq=30) */
        CastAtlasLogic.ClientView vr5Clicked = new CastAtlasLogic.ClientView("vr5", "window", 1280, 800, 1.5, 1, Collections.singletonList(5), 60L);
        CastAtlasLogic.AtlasLayout p2 = planner.reconcileFanOut(
            six, Arrays.asList(wsHub, vr3, vr4Clicked, vr5Clicked), CastProtocolLogic.CODEC_H264, 60, false);
        checkEq(2, p2.epoch, "promoting evicted window bumps epoch=2");
        check(p2.findTile(5).streamId == CastAtlasLogic.STREAM_ID_ATLAS && p2.findTile(5).w == 1248,
            "win5 promoted into visible atlas");
        check(p2.findTile(3).streamId == 0 && p2.findTile(3).claimed,
            "LRU win3 evicted to streamId=0 while keeping claimed=true");

        /* 6. N>=2 watching the SAME 1 window (|V|=1): master viewport & isResizeOwner arbitration */
        CastAtlasLogic.ClientView masterB = new CastAtlasLogic.ClientView("b", "window", 1600, 1000, 2.0, 1, Collections.singletonList(1), 100L);
        CastAtlasLogic.ClientView followerA = new CastAtlasLogic.ClientView("a", "workspace", 1024, 768, 1.0, 1, Collections.singletonList(1), 50L);
        List<CastAtlasLogic.ClientView> sharedWinViews = Arrays.asList(followerA, masterB);

        Map<Integer, CastAtlasLogic.ClientView> owners = CastAtlasLogic.resolveWindowOwners(six, sharedWinViews);
        checkEq("b", owners.get(1).clientId, "resolveWindowOwners picks highest lastInteractSeq");
        check(CastAtlasLogic.isResizeOwner("b", 1, sharedWinViews), "master b owns resize for win1");
        check(!CastAtlasLogic.isResizeOwner("a", 1, sharedWinViews), "follower a blocked from resizing win1");
        check(!CastAtlasLogic.isResizeOwner("unknown", 1, sharedWinViews), "unknown client blocked");
        check(CastAtlasLogic.isResizeOwner("b", 99, sharedWinViews), "unlisted win falls back to top MRU view");
        check(!CastAtlasLogic.isResizeOwner("a", 99, sharedWinViews), "unlisted win rejects non-top view");
        check(!CastAtlasLogic.isResizeOwner("b", 0, sharedWinViews), "invalid winId<=0 rejected");
        check(CastAtlasLogic.isResizeOwner("only", 1, Collections.singletonList(followerA)), "N=1 always allows resize");
        check(CastAtlasLogic.isResizeOwner("any", 1, Collections.emptyList()), "N=0 always allows resize");

        /* Distinct windows: each client owns its own window even if the other has higher global seq */
        check(CastAtlasLogic.isResizeOwner("a", 1, Arrays.asList(vA, vB)), "vA owns win1");
        check(CastAtlasLogic.isResizeOwner("b", 2, Arrays.asList(vA, vB)), "vB owns win2 even with lower seq than vA");
        check(!CastAtlasLogic.isResizeOwner("a", 2, Arrays.asList(vA, vB)), "vA cannot resize vB's win2");

        /* Tie-break on equal lastInteractSeq preserves original list order */
        CastAtlasLogic.ClientView tie1 = new CastAtlasLogic.ClientView("t1", "window", 1280, 800, 1.0, 1, Collections.singletonList(1), 77L);
        CastAtlasLogic.ClientView tie2 = new CastAtlasLogic.ClientView("t2", "window", 1280, 800, 1.0, 1, Collections.singletonList(1), 77L);
        check(CastAtlasLogic.isResizeOwner("t1", 1, Arrays.asList(tie1, tie2)), "stable tie-break picks first view");
        check(!CastAtlasLogic.isResizeOwner("t2", 1, Arrays.asList(tie1, tie2)), "stable tie-break rejects second view");

        CastAtlasLogic.AtlasLayout sameWinLay = CastAtlasLogic.packFanOut(
            1, six, null, sharedWinViews, CastAtlasLogic.DEFAULT_CAPS, CastProtocolLogic.CODEC_H264, 60, false);
        CastAtlasLogic.CanvasChoice expectedMasterB = CastAtlasLogic.computeAdaptiveCanvas(
            1600, 1000, 2.0, false, CastAtlasLogic.DEFAULT_CAPS);
        check(sameWinLay.canvasW == expectedMasterB.canvasW && sameWinLay.canvasH == expectedMasterB.canvasH
            && sameWinLay.fps == 60 && sameWinLay.findTile(1).scale120 == expectedMasterB.scale120,
            "N>=2 |V|=1 uses master viewport via computeAdaptiveCanvas @ 60fps");

        /* Master without viewport (vw=0) falls back to 1080p60 */
        CastAtlasLogic.ClientView noVpMaster = new CastAtlasLogic.ClientView("m0", "window", 0, 0, 1.0, 1, Collections.singletonList(1), 200L);
        CastAtlasLogic.AtlasLayout fallback1080 = CastAtlasLogic.packFanOut(
            1, six, null, Arrays.asList(followerA, noVpMaster), CastAtlasLogic.DEFAULT_CAPS, CastProtocolLogic.CODEC_H264, 60, false);
        check(fallback1080.canvasW == 1920 && fallback1080.canvasH == 1080 && fallback1080.fps == 60,
            "N>=2 |V|=1 with master vw=0 falls back to 1080p60");

        /* 7. Flipping claimed flag alone (workspace -> window on same visible window) bumps epoch */
        CastAtlasLogic.Planner claimPlanner = new CastAtlasLogic.Planner();
        CastAtlasLogic.ClientView c1Ws = new CastAtlasLogic.ClientView("c1", "workspace", 1280, 800, 1.5, 1, Collections.singletonList(1), 20L);
        CastAtlasLogic.ClientView c2Ws = new CastAtlasLogic.ClientView("c2", "workspace", 1280, 800, 1.5, 1, Collections.singletonList(1), 10L);
        CastAtlasLogic.AtlasLayout cp1 = claimPlanner.reconcileFanOut(
            six, Arrays.asList(c1Ws, c2Ws), CastProtocolLogic.CODEC_H264, 60, false);
        checkEq(1, cp1.epoch, "claim test initial epoch=1");
        check(!cp1.findTile(1).claimed, "two workspace views -> claimed=false");

        CastAtlasLogic.ClientView c2Win = new CastAtlasLogic.ClientView("c2", "window", 1280, 800, 1.5, 1, Collections.singletonList(1), 10L);
        CastAtlasLogic.AtlasLayout cp2 = claimPlanner.reconcileFanOut(
            six, Arrays.asList(c1Ws, c2Win), CastProtocolLogic.CODEC_H264, 60, false);
        check(cp2.sameGeometry(cp1), "workspace->window flip on follower keeps identical geometry");
        check(!cp2.sameClaimedState(cp1), "sameClaimedState detects claimed flip");
        checkEq(2, cp2.epoch, "claimed flip alone bumps epoch=2");
        check(cp2.findTile(1).claimed, "win1 now marked claimed=true");

        /* Metadata-only update with unchanged geometry & claimed keeps epoch */
        List<CastAtlasLogic.WindowSpec> sixRenamed = new ArrayList<>(six);
        sixRenamed.set(0, new CastAtlasLogic.WindowSpec(1, "renamed", "app-1", 0, true, true, true));
        CastAtlasLogic.AtlasLayout cp2Meta = claimPlanner.reconcileFanOut(
            sixRenamed, Arrays.asList(c1Ws, c2Win), CastProtocolLogic.CODEC_H264, 60, false);
        checkEq(2, cp2Meta.epoch, "metadata-only update preserves epoch=2");
        checkEq("renamed", cp2Meta.findTile(1).title, "metadata refreshed in fan-out");

        /* Empty visibleWinIds fallback anchors on focused window */
        CastAtlasLogic.ClientView empty1 = new CastAtlasLogic.ClientView("e1", "workspace", 1280, 800, 1.0, 2, Collections.emptyList(), 20L);
        CastAtlasLogic.ClientView empty2 = new CastAtlasLogic.ClientView("e2", "window", 1280, 800, 1.0, 1, Collections.emptyList(), 10L);
        List<Integer> fbIds = CastAtlasLogic.selectFanOutVisibleIds(six, Arrays.asList(empty1, empty2));
        checkEq(Arrays.asList(2, 3), fbIds, "empty visibleWinIds falls back to focused win2 + cols=2 neighbor win3");

        /* Locked canvas override keeps fixed-atlas tiles strictly inside encoder-verified bounds */
        CastAtlasLogic.AtlasLayout lockedDowngrade = CastAtlasLogic.packFanOut(
            1, six, null, Arrays.asList(vA, vB, vC, vD), CastAtlasLogic.DEFAULT_CAPS,
            CastProtocolLogic.CODEC_H264, 60, true, 1920, 1080);
        check(lockedDowngrade.canvasW == 1920 && lockedDowngrade.canvasH == 1080, "locked canvas respected");
        for (int id : new int[]{1, 2, 3, 4}) {
            CastAtlasLogic.Tile t = lockedDowngrade.findTile(id);
            check(t.streamId == CastAtlasLogic.STREAM_ID_ATLAS && t.x >= 0 && t.y >= 0
                && t.x + t.w <= 1920 && t.y + t.h <= 1080, "locked fan-out tile " + id + " fits bounds");
        }
    }

    private static CastAtlasLogic.WindowSpec winWs(int id, String title, boolean focused, int ws) {
        return new CastAtlasLogic.WindowSpec(id, title, title, 0, focused, false, false, ws);
    }

    private static void testWorkspacesV13CoreAndEmptySemantics() {
        /* 1. WindowSpec / Tile / AtlasLayout / ClientView workspace constructors & normalization */
        CastAtlasLogic.WindowSpec wDef = new CastAtlasLogic.WindowSpec(1, "a", "app", 0, true, false);
        checkEq(1, wDef.workspaceId, "6-arg WindowSpec defaults workspaceId=1");
        CastAtlasLogic.WindowSpec w7 = new CastAtlasLogic.WindowSpec(2, "b", "app", 0, false, false, true);
        checkEq(1, w7.workspaceId, "7-arg WindowSpec defaults workspaceId=1");
        CastAtlasLogic.WindowSpec w8Valid = new CastAtlasLogic.WindowSpec(3, "c", "app", 0, false, false, false, 7);
        checkEq(7, w8Valid.workspaceId, "8-arg WindowSpec preserves workspaceId=7");
        CastAtlasLogic.WindowSpec w8Bad = new CastAtlasLogic.WindowSpec(4, "d", "app", 0, false, false, false, 0);
        checkEq(1, w8Bad.workspaceId, "8-arg WindowSpec normalizes 0 -> 1");
        CastAtlasLogic.WindowSpec w8High = new CastAtlasLogic.WindowSpec(5, "e", "app", 0, false, false, false, 12);
        checkEq(1, w8High.workspaceId, "8-arg WindowSpec normalizes 12 -> 1");

        CastAtlasLogic.Tile t14 = new CastAtlasLogic.Tile(1, 1, 0, 0, 100, 100, 100, 100, 120, "a", "a", 0, true, false);
        CastAtlasLogic.Tile t15 = new CastAtlasLogic.Tile(1, 1, 0, 0, 100, 100, 100, 100, 120, "a", "a", 0, true, false, true);
        CastAtlasLogic.Tile t16 = new CastAtlasLogic.Tile(1, 1, 0, 0, 100, 100, 100, 100, 120, "a", "a", 0, true, false, true, true);
        CastAtlasLogic.Tile t17 = new CastAtlasLogic.Tile(1, 1, 0, 0, 100, 100, 100, 100, 120, "a", "a", 0, true, false, true, true, 5);
        CastAtlasLogic.Tile t17Bad = new CastAtlasLogic.Tile(1, 1, 0, 0, 100, 100, 100, 100, 120, "a", "a", 0, true, false, false, false, -2);
        check(t14.workspaceId == 1 && t15.workspaceId == 1 && t16.workspaceId == 1
            && t17.workspaceId == 5 && t17Bad.workspaceId == 1,
            "Tile 14/15/16/17-arg workspaceId defaults & normalization");

        CastAtlasLogic.AtlasLayout lay8 = new CastAtlasLogic.AtlasLayout(
            1, 64, 1, CastProtocolLogic.CODEC_H264, 1920, 1080, 60, Collections.singletonList(t17));
        check(lay8.wsViewers.isEmpty(), "8-arg AtlasLayout defaults empty wsViewers");
        CastAtlasLogic.AtlasLayout lay9 = new CastAtlasLogic.AtlasLayout(
            1, 64, 1, CastProtocolLogic.CODEC_H264, 1920, 1080, 60, Collections.singletonList(t17),
            Arrays.asList(5, null, 0, 10, 2, 5));
        checkEq(Arrays.asList(2, 5, 5), lay9.wsViewers, "9-arg AtlasLayout sorts valid wsViewers with multiplicity");
        boolean unmodWsViewers = false;
        try { lay9.wsViewers.add(1); } catch (UnsupportedOperationException e) { unmodWsViewers = true; }
        check(unmodWsViewers, "AtlasLayout.wsViewers is unmodifiable");

        /* sameWorkspaceState checks */
        CastAtlasLogic.AtlasLayout lay9Same = new CastAtlasLogic.AtlasLayout(
            2, 64, 1, CastProtocolLogic.CODEC_H264, 1920, 1080, 60,
            Collections.singletonList(new CastAtlasLogic.Tile(1, 1, 0, 0, 100, 100, 100, 100, 120, "renamed", "a", 0, false, true, false, false, 5)),
            Arrays.asList(2, 5, 5));
        check(lay9.sameWorkspaceState(lay9Same), "sameWorkspaceState ignores metadata/claimed/epoch");
        check(!lay9.sameWorkspaceState(null), "sameWorkspaceState(null) is false");
        check(!lay9.sameWorkspaceState(lay8), "sameWorkspaceState detects wsViewers diff");
        CastAtlasLogic.AtlasLayout lay9DiffTileWs = new CastAtlasLogic.AtlasLayout(
            1, 64, 1, CastProtocolLogic.CODEC_H264, 1920, 1080, 60,
            Collections.singletonList(t16), Arrays.asList(2, 5, 5));
        check(!lay9.sameWorkspaceState(lay9DiffTileWs), "sameWorkspaceState detects tile workspaceId diff");
        CastAtlasLogic.AtlasLayout lay9DiffMult = new CastAtlasLogic.AtlasLayout(
            1, 64, 1, CastProtocolLogic.CODEC_H264, 1920, 1080, 60,
            Collections.singletonList(t17), Arrays.asList(2, 5));
        check(!lay9.sameWorkspaceState(lay9DiffMult), "sameWorkspaceState detects viewer multiplicity diff");

        CastAtlasLogic.ClientView cv8 = new CastAtlasLogic.ClientView(
            "c1", "workspace", 1440, 900, 2.0, 2, Collections.emptyList(), 10L);
        check(cv8.workspaceId == 1 && !cv8.visibleReported, "8-arg ClientView defaults ws=1, visibleReported=false");
        CastAtlasLogic.ClientView cv10 = new CastAtlasLogic.ClientView(
            "c2", "workspace", 1440, 900, 2.0, 2, Collections.emptyList(), 20L, 4, true);
        check(cv10.workspaceId == 4 && cv10.visibleReported, "10-arg ClientView preserves ws=4, visibleReported=true");
        CastAtlasLogic.ClientView cv10Bad = new CastAtlasLogic.ClientView(
            "c3", "workspace", 1440, 900, 2.0, 2, Collections.emptyList(), 30L, 99, true);
        checkEq(1, cv10Bad.workspaceId, "10-arg ClientView normalizes out-of-range ws -> 1");

        /* 2. pickAutoWorkspace */
        checkEq(1, CastAtlasLogic.pickAutoWorkspace(null), "pickAutoWorkspace(null) -> 1");
        checkEq(1, CastAtlasLogic.pickAutoWorkspace(Collections.emptyList()), "pickAutoWorkspace(empty) -> 1");
        checkEq(2, CastAtlasLogic.pickAutoWorkspace(Collections.singletonList(1)), "pickAutoWorkspace([1]) -> 2");
        checkEq(2, CastAtlasLogic.pickAutoWorkspace(Arrays.asList(1, 3, 4)), "pickAutoWorkspace([1,3,4]) -> 2");
        checkEq(1, CastAtlasLogic.pickAutoWorkspace(Arrays.asList(2, 3)), "pickAutoWorkspace([2,3]) -> 1");
        checkEq(9, CastAtlasLogic.pickAutoWorkspace(Arrays.asList(1, 2, 3, 4, 5, 6, 7, 8)), "pickAutoWorkspace([1..8]) -> 9");
        checkEq(1, CastAtlasLogic.pickAutoWorkspace(Arrays.asList(1, 2, 3, 4, 5, 6, 7, 8, 9)), "pickAutoWorkspace(all 1..9) -> fallback 1");
        checkEq(2, CastAtlasLogic.pickAutoWorkspace(Arrays.asList(null, 0, -5, 10, 99, 1, 1)), "pickAutoWorkspace ignores invalid/null/dups");

        /* 3. collectSortedWsViewers */
        check(CastAtlasLogic.collectSortedWsViewers(null).isEmpty(), "collectSortedWsViewers(null) empty");
        check(CastAtlasLogic.collectSortedWsViewers(Collections.emptyList()).isEmpty(), "collectSortedWsViewers(empty) empty");
        check(CastAtlasLogic.collectSortedWsViewers(Collections.singletonList(null)).isEmpty(), "collectSortedWsViewers([null]) empty");
        List<Integer> sortedViewers = CastAtlasLogic.collectSortedWsViewers(Arrays.asList(
            new CastAtlasLogic.ClientView("a", "workspace", 1280, 800, 1.0, 1, null, 1L, 4, true),
            null,
            new CastAtlasLogic.ClientView("b", "workspace", 1280, 800, 1.0, 1, null, 2L, 1, true),
            new CastAtlasLogic.ClientView("c", "window", 1280, 800, 1.0, 1, null, 3L, 4, true),
            new CastAtlasLogic.ClientView("d", "workspace", 1280, 800, 1.0, 1, null, 4L, 2, false)
        ));
        checkEq(Arrays.asList(1, 2, 4, 4), sortedViewers, "collectSortedWsViewers ascending with multiplicity");
        boolean unmodCollected = false;
        try { sortedViewers.add(3); } catch (UnsupportedOperationException e) { unmodCollected = true; }
        check(unmodCollected, "collectSortedWsViewers returns unmodifiable list");

        /* 4. collectDescendants (trees, cycles, and depth-16 guard) */
        check(CastAtlasLogic.collectDescendants(0, Collections.emptyMap()).isEmpty(), "collectDescendants(0) empty");
        check(CastAtlasLogic.collectDescendants(-1, null).isEmpty(), "collectDescendants(-1) empty");
        checkEq(Collections.singleton(5), CastAtlasLogic.collectDescendants(5, null), "collectDescendants(5, null) -> {5}");
        Map<Integer, Integer> tree = new HashMap<>();
        tree.put(2, 1);
        tree.put(3, 1);
        tree.put(4, 2);
        tree.put(6, 5);
        Set<Integer> desc1 = CastAtlasLogic.collectDescendants(1, tree);
        checkEq(new HashSet<>(Arrays.asList(1, 2, 3, 4)), desc1, "collectDescendants collects full subtree");
        checkEq(new HashSet<>(Arrays.asList(2, 4)), CastAtlasLogic.collectDescendants(2, tree), "collectDescendants subtree of child");
        boolean unmodDesc = false;
        try { desc1.add(99); } catch (UnsupportedOperationException e) { unmodDesc = true; }
        check(unmodDesc, "collectDescendants returns unmodifiable set");

        Map<Integer, Integer> cyclic = new HashMap<>();
        cyclic.put(1, 2);
        cyclic.put(2, 1);
        cyclic.put(3, 3); /* self-loop */
        cyclic.put(4, 5);
        cyclic.put(5, 4); /* disconnected 2-cycle */
        cyclic.put(6, 7);
        cyclic.put(7, 8);
        cyclic.put(8, 7); /* lasso cycle */
        checkEq(new HashSet<>(Arrays.asList(1, 2)), CastAtlasLogic.collectDescendants(1, cyclic),
            "collectDescendants terminates cleanly on direct, self, disconnected, and lasso cycles");

        Map<Integer, Integer> deep = new HashMap<>();
        for (int node = 2; node <= 19; node++) {
            deep.put(node, node - 1); /* 1 <- 2 <- 3 <- ... <- 17 (depth 16) <- 18 (depth 17) <- 19 */
        }
        Set<Integer> descDeep = CastAtlasLogic.collectDescendants(1, deep);
        check(descDeep.contains(1) && descDeep.contains(2) && descDeep.contains(17),
            "collectDescendants includes exact depth-16 descendant (node 17)");
        check(!descDeep.contains(18) && !descDeep.contains(19),
            "collectDescendants enforces max depth 16 (excludes depth 17+)");

        /* 5. resolveParentChainWorkspace (inheritance, cycles, depth-16 guard) */
        Map<Integer, Integer> assigned = new HashMap<>();
        assigned.put(1, 6);
        assigned.put(2, 0); /* invalid -> skipped */
        assigned.put(5, 3);
        checkEq(0, CastAtlasLogic.resolveParentChainWorkspace(0, tree, assigned), "invalid winId -> 0");
        checkEq(0, CastAtlasLogic.resolveParentChainWorkspace(4, null, assigned), "null parentMap -> 0");
        checkEq(0, CastAtlasLogic.resolveParentChainWorkspace(4, tree, null), "null assignedMap -> 0");
        checkEq(6, CastAtlasLogic.resolveParentChainWorkspace(4, tree, assigned),
            "walks past invalid parent 2 (ws=0) to grandparent 1 (ws=6)");
        assigned.put(2, 4);
        checkEq(4, CastAtlasLogic.resolveParentChainWorkspace(4, tree, assigned),
            "nearest valid ancestor wins (parent 2 ws=4 over grandparent 1 ws=6)");
        assigned.put(4, 9);
        checkEq(4, CastAtlasLogic.resolveParentChainWorkspace(4, tree, assigned),
            "starts from parentByWinId.get(winId), ignoring winId's own ws");
        checkEq(0, CastAtlasLogic.resolveParentChainWorkspace(3, cyclic, assigned), "self-loop -> 0");
        Map<Integer, Integer> emptyCycleAssigned = Collections.singletonMap(99, 2);
        checkEq(0, CastAtlasLogic.resolveParentChainWorkspace(4, cyclic, emptyCycleAssigned), "unassigned 2-cycle -> 0");
        checkEq(3, CastAtlasLogic.resolveParentChainWorkspace(4, cyclic, assigned), "2-cycle stops early when parent has valid ws");
        checkEq(0, CastAtlasLogic.resolveParentChainWorkspace(6, cyclic, assigned), "lasso cycle -> 0");

        Map<Integer, Integer> deepAssigned = Collections.singletonMap(1, 8);
        checkEq(8, CastAtlasLogic.resolveParentChainWorkspace(17, deep, deepAssigned),
            "resolveParentChainWorkspace reaches exact depth-16 ancestor");
        checkEq(0, CastAtlasLogic.resolveParentChainWorkspace(18, deep, deepAssigned),
            "resolveParentChainWorkspace stops at max depth 16 (excludes depth 17)");

        /* 6. matchesLaunchHint */
        check(CastAtlasLogic.matchesLaunchHint("foot.desktop", "Foot", "foot", "user@oronix: ~"),
            "matchesLaunchHint foot exact");
        check(CastAtlasLogic.matchesLaunchHint("foot.desktop", "Foot", "footclient", "~"),
            "matchesLaunchHint foot -> footclient prefix");
        check(CastAtlasLogic.matchesLaunchHint("dev.zed.Zed.desktop", "Zed", "dev.zed.Zed", "main.rs"),
            "matchesLaunchHint dev.zed.Zed exact");
        check(CastAtlasLogic.matchesLaunchHint("dev.zed.Zed.desktop", "Zed", "", "project — Zed"),
            "matchesLaunchHint Zed in title");
        check(CastAtlasLogic.matchesLaunchHint("dev.zed.Zed-Nightly.desktop", "Zed Nightly", "dev.zed.Zed", "Zed"),
            "matchesLaunchHint Zed-Nightly -> dev.zed.Zed");
        check(CastAtlasLogic.matchesLaunchHint("org.kde.kate.desktop", "Kate", "org.kde.kate", "Untitled"),
            "matchesLaunchHint org.kde.kate");
        check(CastAtlasLogic.matchesLaunchHint("org.kde.dolphin.desktop", "Dolphin", "dolphin", "Home"),
            "matchesLaunchHint org.kde.dolphin -> dolphin");
        check(CastAtlasLogic.matchesLaunchHint("org.mozilla.firefox.desktop", "Firefox Web Browser", "firefox", "New Tab"),
            "matchesLaunchHint firefox appId");
        check(CastAtlasLogic.matchesLaunchHint("org.mozilla.firefox.desktop", "Firefox", "Navigator", "Mozilla Firefox"),
            "matchesLaunchHint firefox via title");
        check(CastAtlasLogic.matchesLaunchHint("chromium-browser.desktop", "Chromium", "chromium", "New Tab"),
            "matchesLaunchHint chromium-browser -> chromium");
        check(CastAtlasLogic.matchesLaunchHint("wps-office-wps.desktop", "WPS Writer", "wps", "Doc1"),
            "matchesLaunchHint wps-office-wps -> wps");
        check(CastAtlasLogic.matchesLaunchHint("com.spotify.Client.desktop", "Spotify", "spotify", "Music"),
            "matchesLaunchHint com.spotify.Client -> spotify");
        check(CastAtlasLogic.matchesLaunchHint("code.desktop", "Visual Studio Code", "Code", "main.c"),
            "matchesLaunchHint case-insensitive Code");
        check(CastAtlasLogic.matchesLaunchHint("wechat.desktop", "微信", "", "微信聊天"),
            "matchesLaunchHint CJK appName");

        /* Negative & false-positive guards */
        check(!CastAtlasLogic.matchesLaunchHint("foot.desktop", "Foot", "", ""),
            "matchesLaunchHint empty window identifiers -> false");
        check(!CastAtlasLogic.matchesLaunchHint("foot.desktop", "Foot", null, "   "),
            "matchesLaunchHint null/blank window identifiers -> false");
        check(!CastAtlasLogic.matchesLaunchHint("a.desktop", "x", "alpha", "xorg"),
            "matchesLaunchHint hints < 2 chars -> false");
        check(!CastAtlasLogic.matchesLaunchHint("", "", "firefox", "Mozilla Firefox"),
            "matchesLaunchHint empty hints -> false");
        check(!CastAtlasLogic.matchesLaunchHint("org.kde.kate.desktop", "Kate", "org.kde.dolphin", "Home — Dolphin"),
            "matchesLaunchHint strips org.kde. so kate != dolphin");
        check(!CastAtlasLogic.matchesLaunchHint("org.mozilla.firefox.desktop", "Firefox", "org.mozilla.thunderbird", "Inbox"),
            "matchesLaunchHint strips org.mozilla. so firefox != thunderbird");
        check(!CastAtlasLogic.matchesLaunchHint("org.mozilla.firefox.desktop", "Firefox Web Browser", "chromium", "Chromium Web Browser"),
            "matchesLaunchHint ignores generic stop-words web/browser");
        check(!CastAtlasLogic.matchesLaunchHint("dev.zed.Zed.desktop", "Zed", "foot", "Window Resized"),
            "matchesLaunchHint avoids substring match inside unrelated prose word (Resized)");
        check(!CastAtlasLogic.matchesLaunchHint("foot.desktop", "Foot", "firefox", "Mozilla Firefox"),
            "matchesLaunchHint unrelated apps -> false");

        /* 7. Empty-workspace & workspace-scoped anchor semantics (N=1 and N>=2) */
        List<CastAtlasLogic.WindowSpec> mixedWsWins = Arrays.asList(
            winWs(1, "term1", true, 1),
            winWs(2, "term2", false, 1),
            winWs(3, "zed", false, 2)
        );

        /* N=1 explicit visible:[] on empty WS 3 -> all live windows culled, hasVisibleTiles()==false */
        CastAtlasLogic.ClientView n1EmptyExplicit = new CastAtlasLogic.ClientView(
            "c1", "workspace", 1440, 900, 2.0, 2, Collections.emptyList(), 10L, 3, true);
        CastAtlasLogic.AtlasLayout layN1Empty = CastAtlasLogic.packFanOut(
            1, mixedWsWins, null, Collections.singletonList(n1EmptyExplicit),
            CastAtlasLogic.DEFAULT_CAPS, CastProtocolLogic.CODEC_H264, 60, false);
        check(!layN1Empty.hasVisibleTiles() && layN1Empty.visibleCount() == 0,
            "N=1 visibleReported=true + visible=[] -> hasVisibleTiles=false");
        checkEq(3, layN1Empty.tiles.size(), "N=1 empty WS still emits all 3 live windows as culled");
        checkEq(Collections.singletonList(3), layN1Empty.wsViewers, "N=1 empty WS sets wsViewers=[3]");
        check(layN1Empty.findTile(1).streamId == 0 && layN1Empty.findTile(1).workspaceId == 1
            && layN1Empty.findTile(3).streamId == 0 && layN1Empty.findTile(3).workspaceId == 2,
            "N=1 culled tiles preserve workspaceId and streamId=0");

        /* N=1 explicit visible:[99] (all closed) on empty WS 3 -> all culled rather than pulling WS 1 window */
        CastAtlasLogic.ClientView n1StaleExplicit = new CastAtlasLogic.ClientView(
            "c1", "workspace", 1440, 900, 2.0, 2, Collections.singletonList(99), 10L, 3, true);
        CastAtlasLogic.AtlasLayout layN1Stale = CastAtlasLogic.packFanOut(
            1, mixedWsWins, null, Collections.singletonList(n1StaleExplicit),
            CastAtlasLogic.DEFAULT_CAPS, CastProtocolLogic.CODEC_H264, 60, false);
        check(!layN1Stale.hasVisibleTiles() && layN1Stale.tiles.size() == 3,
            "N=1 WS 3 last window closed (visibleReported=true, dead IDs) -> all culled, never pulls WS 1");

        /* N=1 closing focused win1 in multi-window WS 1 ([win1, win2]) -> smoothly falls back to [win2], zero teardown */
        List<CastAtlasLogic.WindowSpec> afterCloseWin1 = Arrays.asList(
            winWs(2, "term2", false, 1),
            winWs(3, "zed", false, 2)
        );
        CastAtlasLogic.ClientView n1Ws1ClosedWin1 = new CastAtlasLogic.ClientView(
            "c1", "workspace", 1440, 900, 2.0, 1, Collections.singletonList(1), 15L, 1, true);
        CastAtlasLogic.AtlasLayout layN1Ws1Fallback = CastAtlasLogic.packFanOut(
            2, afterCloseWin1, null, Collections.singletonList(n1Ws1ClosedWin1),
            CastAtlasLogic.DEFAULT_CAPS, CastProtocolLogic.CODEC_H264, 60, false);
        check(layN1Ws1Fallback.hasVisibleTiles() && layN1Ws1Fallback.visibleCount() == 1,
            "N=1 closing focused win1 in WS 1 falls back to remaining WS 1 win2 (zero teardown)");
        check(layN1Ws1Fallback.findTile(2).streamId == CastAtlasLogic.STREAM_ID_ATLAS
            && layN1Ws1Fallback.findTile(3).streamId == 0,
            "N=1 closed-win fallback selects WS 1 win2 and keeps WS 2 win3 culled");

        /* N=1 closing focused win1 in single-WS [win1, win2] (only win2 remains) -> streams win2 */
        List<CastAtlasLogic.WindowSpec> onlyWin2Left = Collections.singletonList(winWs(2, "term2", false, 1));
        CastAtlasLogic.AtlasLayout layN1SingleWsFallback = CastAtlasLogic.packFanOut(
            2, onlyWin2Left, null, Collections.singletonList(n1Ws1ClosedWin1),
            CastAtlasLogic.DEFAULT_CAPS, CastProtocolLogic.CODEC_H264, 60, false);
        check(layN1SingleWsFallback.hasVisibleTiles() && layN1SingleWsFallback.visibleCount() == 1
            && layN1SingleWsFallback.findTile(2).streamId == CastAtlasLogic.STREAM_ID_ATLAS,
            "N=1 closing focused win1 when only win2 remains in WS 1 stays continuously streamed");

        /* N=1 closing last window win3 in WS 3 while WS 1 still has win1 -> WS 3 empty, sleeps cleanly */
        List<CastAtlasLogic.WindowSpec> onlyWs1Win1 = Collections.singletonList(winWs(1, "term1", true, 1));
        CastAtlasLogic.ClientView n1Ws3ClosedWin3 = new CastAtlasLogic.ClientView(
            "c1", "workspace", 1440, 900, 2.0, 1, Collections.singletonList(3), 15L, 3, true);
        CastAtlasLogic.AtlasLayout layN1Ws3EmptyAfterClose = CastAtlasLogic.packFanOut(
            2, onlyWs1Win1, null, Collections.singletonList(n1Ws3ClosedWin3),
            CastAtlasLogic.DEFAULT_CAPS, CastProtocolLogic.CODEC_H264, 60, false);
        check(!layN1Ws3EmptyAfterClose.hasVisibleTiles() && layN1Ws3EmptyAfterClose.tiles.size() == 1
            && layN1Ws3EmptyAfterClose.findTile(1).streamId == 0,
            "N=1 closing last win3 in WS 3 emits culled win1 (hasVisibleTiles=false, never pulls WS 1)");

        /* N=1 mode=window with closed pinned win1 -> stays all-culled (never hijacks remaining WS 1 win2) */
        CastAtlasLogic.ClientView n1WinModeDead = new CastAtlasLogic.ClientView(
            "vr1", "window", 1440, 900, 2.0, 1, Collections.singletonList(1), 15L, 1, true);
        CastAtlasLogic.AtlasLayout layN1WinModeDead = CastAtlasLogic.packFanOut(
            2, onlyWin2Left, null, Collections.singletonList(n1WinModeDead),
            CastAtlasLogic.DEFAULT_CAPS, CastProtocolLogic.CODEC_H264, 60, false);
        check(!layN1WinModeDead.hasVisibleTiles() && layN1WinModeDead.findTile(2).streamId == 0,
            "N=1 mode=window with dead pinned winId stays all-culled");

        /* N=2 Browser 1 on WS 1 ([win1, win2], visible=[1]) + Browser 2 on empty WS 2 (visible=[]), win1 closes -> [win2] */
        CastAtlasLogic.ClientView n2Ws1Closed = new CastAtlasLogic.ClientView(
            "b1", "workspace", 1440, 900, 2.0, 1, Collections.singletonList(1), 20L, 1, true);
        CastAtlasLogic.ClientView n2Ws2Empty = new CastAtlasLogic.ClientView(
            "b2", "workspace", 1280, 800, 1.5, 1, Collections.emptyList(), 30L, 2, true);
        checkEq(Collections.singletonList(2),
            CastAtlasLogic.selectFanOutVisibleIds(onlyWin2Left, Arrays.asList(n2Ws1Closed, n2Ws2Empty)),
            "N=2 selectFanOutVisibleIds falls back to remaining WS 1 win2 when Browser 1's win1 closes");
        CastAtlasLogic.AtlasLayout layN2CloseFallback = CastAtlasLogic.packFanOut(
            2, onlyWin2Left, null, Arrays.asList(n2Ws1Closed, n2Ws2Empty),
            CastAtlasLogic.DEFAULT_CAPS, CastProtocolLogic.CODEC_H264, 60, false);
        check(layN2CloseFallback.hasVisibleTiles() && layN2CloseFallback.visibleCount() == 1
            && layN2CloseFallback.findTile(2).streamId == CastAtlasLogic.STREAM_ID_ATLAS,
            "N=2 packFanOut keeps win2 continuously streamed when Browser 1's win1 closes (zero teardown)");
        checkEq(Arrays.asList(1, 2), layN2CloseFallback.wsViewers, "N=2 close fallback keeps wsViewers=[1,2]");

        /* N=2 mode=window with dead pinned winId + Browser 2 empty WS 2 -> stays all-culled */
        check(CastAtlasLogic.selectFanOutVisibleIds(onlyWin2Left, Arrays.asList(n1WinModeDead, n2Ws2Empty)).isEmpty(),
            "N=2 mode=window dead winId + empty WS 2 returns empty visibleIds");
        CastAtlasLogic.AtlasLayout layN2WinModeDead = CastAtlasLogic.packFanOut(
            2, onlyWin2Left, null, Arrays.asList(n1WinModeDead, n2Ws2Empty),
            CastAtlasLogic.DEFAULT_CAPS, CastProtocolLogic.CODEC_H264, 60, false);
        check(!layN2WinModeDead.hasVisibleTiles() && layN2WinModeDead.findTile(2).streamId == 0,
            "N=2 mode=window dead winId + empty WS 2 stays all-culled");

        /* N=1 initial handshake (visibleReported=false) on empty WS 3 -> does NOT pull WS 1 window! */
        CastAtlasLogic.ClientView n1InitEmptyWs = new CastAtlasLogic.ClientView(
            "c1", "workspace", 1440, 900, 2.0, 2, Collections.emptyList(), 10L, 3, false);
        CastAtlasLogic.AtlasLayout layN1InitEmpty = CastAtlasLogic.packFanOut(
            1, mixedWsWins, null, Collections.singletonList(n1InitEmptyWs),
            CastAtlasLogic.DEFAULT_CAPS, CastProtocolLogic.CODEC_H264, 60, false);
        check(!layN1InitEmpty.hasVisibleTiles() && layN1InitEmpty.tiles.size() == 3
            && Collections.singletonList(3).equals(layN1InitEmpty.wsViewers),
            "N=1 initial handshake on empty WS 3 does NOT pull WS 1/WS 2 windows");

        /* N=1 initial handshake (visibleReported=false) on populated WS 2 with cols=2 -> ONLY WS 2 win3 visible */
        CastAtlasLogic.ClientView n1InitWs2 = new CastAtlasLogic.ClientView(
            "c1", "workspace", 1440, 900, 2.0, 2, Collections.emptyList(), 10L, 2, false);
        CastAtlasLogic.AtlasLayout layN1InitWs2 = CastAtlasLogic.packFanOut(
            1, mixedWsWins, null, Collections.singletonList(n1InitWs2),
            CastAtlasLogic.DEFAULT_CAPS, CastProtocolLogic.CODEC_H264, 60, false);
        check(layN1InitWs2.hasVisibleTiles() && layN1InitWs2.visibleCount() == 1,
            "N=1 initial handshake on WS 2 shows only WS 2's 1 window");
        check(layN1InitWs2.findTile(3).streamId == CastAtlasLogic.STREAM_ID_ATLAS
            && layN1InitWs2.findTile(1).streamId == 0 && layN1InitWs2.findTile(2).streamId == 0,
            "N=1 WS 2 anchor does NOT pull WS 1 windows into column 2");
        checkEq(Collections.singletonList(2), layN1InitWs2.wsViewers, "N=1 WS 2 sets wsViewers=[2]");

        /* N=1 initial handshake on WS 2 with vw=0 (legacy no viewport) + mixed workspaces */
        CastAtlasLogic.ClientView n1InitWs2NoVp = new CastAtlasLogic.ClientView(
            "c1", "workspace", 0, 0, 1.0, 1, Collections.emptyList(), 10L, 2, false);
        CastAtlasLogic.AtlasLayout layN1NoVpMixed = CastAtlasLogic.packFanOut(
            1, mixedWsWins, null, Collections.singletonList(n1InitWs2NoVp),
            CastAtlasLogic.DEFAULT_CAPS, CastProtocolLogic.CODEC_H264, 60, false);
        check(layN1NoVpMixed.visibleCount() == 1 && layN1NoVpMixed.findTile(3).streamId == 1
            && layN1NoVpMixed.findTile(1).streamId == 0 && layN1NoVpMixed.findTile(2).streamId == 0,
            "N=1 vw=0 mixed WS shows only WS 2 and culls WS 1");

        /* N=1 v1.1 pixel-identical preservation when all live windows belong to single.workspaceId */
        List<CastAtlasLogic.WindowSpec> ws1Only = Arrays.asList(
            winWs(1, "a", true, 1), winWs(2, "b", false, 1), winWs(3, "c", false, 1));
        CastAtlasLogic.ClientView n1V11 = new CastAtlasLogic.ClientView(
            "legacy", "workspace", 1440, 900, 2.0, 2, Collections.emptyList(), 1L);
        CastAtlasLogic.AtlasLayout expectedV11 = CastAtlasLogic.packViewport(
            1, ws1Only, null, n1V11.toViewportSpec(), CastAtlasLogic.DEFAULT_CAPS, CastProtocolLogic.CODEC_H264, 60, false);
        CastAtlasLogic.AtlasLayout actualV11 = CastAtlasLogic.packFanOut(
            1, ws1Only, null, Collections.singletonList(n1V11), CastAtlasLogic.DEFAULT_CAPS, CastProtocolLogic.CODEC_H264, 60, false);
        checkLayoutsPixelEqual(expectedV11, actualV11, "N=1 legacy v1.1 pixel-identical preservation");
        checkEq(Collections.singletonList(1), actualV11.wsViewers, "N=1 legacy still tags wsViewers=[1]");

        /* N>=2: both clients on empty workspaces (visibleReported=true, visible=[]) -> all culled, zero NPE/IOOB */
        CastAtlasLogic.ClientView n2EmptyA = new CastAtlasLogic.ClientView(
            "a", "workspace", 1440, 900, 2.0, 2, Collections.emptyList(), 20L, 4, true);
        CastAtlasLogic.ClientView n2EmptyB = new CastAtlasLogic.ClientView(
            "b", "workspace", 1280, 800, 1.5, 1, Collections.emptyList(), 10L, 3, true);
        check(CastAtlasLogic.selectFanOutVisibleIds(mixedWsWins, Arrays.asList(n2EmptyA, n2EmptyB)).isEmpty(),
            "N=2 all visibleReported=true + visible=[] -> selectFanOutVisibleIds returns empty");
        CastAtlasLogic.AtlasLayout layN2Empty = CastAtlasLogic.packFanOut(
            1, mixedWsWins, null, Arrays.asList(n2EmptyA, n2EmptyB),
            CastAtlasLogic.DEFAULT_CAPS, CastProtocolLogic.CODEC_H264, 60, false);
        check(!layN2Empty.hasVisibleTiles() && layN2Empty.visibleCount() == 0 && layN2Empty.tiles.size() == 3,
            "N=2 both empty workspaces -> all 3 windows culled, hasVisibleTiles=false");
        checkEq(Arrays.asList(3, 4), layN2Empty.wsViewers, "N=2 empty workspaces sorted wsViewers=[3,4]");
        check(layN2Empty.findTile(1).workspaceId == 1 && layN2Empty.findTile(3).workspaceId == 2
            && layN2Empty.findTile(1).lw > 0 && layN2Empty.findTile(1).lh > 0,
            "N=2 all-culled tiles preserve workspaceId and positive logical dimensions");

        /* N>=2: both clients unreported on empty WS 4 & WS 5 -> all culled (never pulls WS 1/2!) */
        CastAtlasLogic.ClientView n2UnrepA = new CastAtlasLogic.ClientView(
            "a", "workspace", 1440, 900, 2.0, 2, Collections.emptyList(), 20L, 4, false);
        CastAtlasLogic.ClientView n2UnrepB = new CastAtlasLogic.ClientView(
            "b", "workspace", 1280, 800, 1.5, 1, Collections.emptyList(), 10L, 5, false);
        check(CastAtlasLogic.selectFanOutVisibleIds(mixedWsWins, Arrays.asList(n2UnrepA, n2UnrepB)).isEmpty(),
            "N=2 both unreported on empty workspaces -> empty visibleIds");
        CastAtlasLogic.AtlasLayout layN2UnrepEmpty = CastAtlasLogic.packFanOut(
            1, mixedWsWins, null, Arrays.asList(n2UnrepA, n2UnrepB),
            CastAtlasLogic.DEFAULT_CAPS, CastProtocolLogic.CODEC_H264, 60, false);
        check(!layN2UnrepEmpty.hasVisibleTiles() && Arrays.asList(4, 5).equals(layN2UnrepEmpty.wsViewers),
            "N=2 both unreported empty workspaces -> all culled");

        /* N>=2: higher-MRU unreported on empty WS 4, lower-MRU unreported on populated WS 1 -> anchors on WS 1 */
        CastAtlasLogic.ClientView n2UnrepWs1 = new CastAtlasLogic.ClientView(
            "b", "workspace", 1280, 800, 1.5, 2, Collections.emptyList(), 10L, 1, false);
        checkEq(Arrays.asList(1, 2),
            CastAtlasLogic.selectFanOutVisibleIds(mixedWsWins, Arrays.asList(n2UnrepA, n2UnrepWs1)),
            "N=2 skips empty unreported WS 4 and anchors on next unreported WS 1");

        /* N>=2: empty live window list preserves wsViewers */
        CastAtlasLogic.AtlasLayout layN2NoWins = CastAtlasLogic.packFanOut(
            1, Collections.emptyList(), null, Arrays.asList(n2EmptyA, n2EmptyB),
            CastAtlasLogic.DEFAULT_CAPS, CastProtocolLogic.CODEC_H264, 60, false);
        check(layN2NoWins.tiles.isEmpty() && Arrays.asList(3, 4).equals(layN2NoWins.wsViewers),
            "N=2 zero live windows still sets wsViewers=[3,4]");

        /* 8. Planner.reconcileFanOut epoch bumps on ws and wsViewers changes */
        CastAtlasLogic.Planner planner = new CastAtlasLogic.Planner();
        CastAtlasLogic.ClientView pViewA = new CastAtlasLogic.ClientView(
            "pa", "workspace", 1440, 900, 1.5, 1, Collections.singletonList(1), 20L, 1, true);
        CastAtlasLogic.ClientView pViewB = new CastAtlasLogic.ClientView(
            "pb", "workspace", 1440, 900, 1.5, 1, Collections.singletonList(3), 10L, 2, true);

        CastAtlasLogic.AtlasLayout r1 = planner.reconcileFanOut(
            mixedWsWins, Arrays.asList(pViewA, pViewB), CastProtocolLogic.CODEC_H264, 60, false);
        checkEq(1, r1.epoch, "ws planner initial epoch=1");
        checkEq(Arrays.asList(1, 2), r1.wsViewers, "ws planner initial wsViewers=[1,2]");
        checkEq(1, r1.findTile(2).workspaceId, "culled win2 initially on ws=1");

        /* Moving culled win2 from ws=1 -> ws=4 keeps identical geometry & claimed, MUST bump epoch! */
        List<CastAtlasLogic.WindowSpec> movedCulled = Arrays.asList(
            winWs(1, "term1", true, 1),
            winWs(2, "term2", false, 4),
            winWs(3, "zed", false, 2)
        );
        CastAtlasLogic.AtlasLayout r2 = planner.reconcileFanOut(
            movedCulled, Arrays.asList(pViewA, pViewB), CastProtocolLogic.CODEC_H264, 60, false);
        check(r2.sameGeometry(r1) && r2.sameClaimedState(r1) && !r2.sameWorkspaceState(r1),
            "moving culled win2 ws=1->4 changes only workspaceState");
        checkEq(2, r2.epoch, "tile workspaceId change bumps epoch=2");
        checkEq(4, r2.findTile(2).workspaceId, "tile2 workspaceId updated to 4");
        checkEq(Arrays.asList(1, 2), r2.wsViewers, "wsViewers preserved across epoch bump");

        /* Peer B switching wsViewer from 2 -> 5 with same visible win3 bumps epoch & updates wsViewers! */
        CastAtlasLogic.ClientView pViewBMoved = new CastAtlasLogic.ClientView(
            "pb", "workspace", 1440, 900, 1.5, 1, Collections.singletonList(3), 10L, 5, true);
        CastAtlasLogic.AtlasLayout r3 = planner.reconcileFanOut(
            movedCulled, Arrays.asList(pViewA, pViewBMoved), CastProtocolLogic.CODEC_H264, 60, false);
        check(r3.sameGeometry(r2) && r3.sameClaimedState(r2) && !r3.sameWorkspaceState(r2),
            "peer wsViewer change changes only workspaceState");
        checkEq(3, r3.epoch, "wsViewers change bumps epoch=3");
        checkEq(Arrays.asList(1, 5), r3.wsViewers, "wsViewers updated to [1,5]");

        /* Metadata-only change (title/focused) with same geometry, claimed, ws & wsViewers keeps epoch=3 */
        List<CastAtlasLogic.WindowSpec> metaOnly = Arrays.asList(
            winWs(1, "term1-renamed", false, 1),
            winWs(2, "term2", false, 4),
            winWs(3, "zed-renamed", true, 2)
        );
        CastAtlasLogic.AtlasLayout r3Meta = planner.reconcileFanOut(
            metaOnly, Arrays.asList(pViewA, pViewBMoved), CastProtocolLogic.CODEC_H264, 60, false);
        checkEq(3, r3Meta.epoch, "metadata-only update preserves epoch=3");
        checkEq("term1-renamed", r3Meta.findTile(1).title, "metadata refreshed while preserving epoch");
        checkEq(Arrays.asList(1, 5), r3Meta.wsViewers, "wsViewers intact on metadata-only reconcile");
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
        testFanOutMultiBrowserLayoutAndThermalGuardrail();
        testWorkspacesV13CoreAndEmptySemantics();
        System.out.println("CastAtlasLogicTest: all " + passed + " checks passed");
    }
}
