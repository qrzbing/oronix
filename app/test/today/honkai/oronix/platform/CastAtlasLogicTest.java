package today.honkai.oronix.platform;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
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

        /* Dynamic verification against /home/hack/dev/aquicast/spec/vectors/vectors.json if present */
        Path p = Paths.get("/home/hack/dev/aquicast/spec/vectors/vectors.json");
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

    public static void main(String[] args) throws Exception {
        testZeroToFourWindowsPacking();
        test4kOptIn();
        testResizeClampingAndEpochMonotonicity();
        testUvInsetVectors();
        System.out.println("CastAtlasLogicTest: all " + passed + " checks passed");
    }
}
