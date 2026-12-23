package today.honkai.oronix.x11;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public final class ClipboardLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        boolean eq = (expected == null) ? (actual == null) : expected.equals(actual);
        if (!eq) throw new AssertionError("FAIL: " + msg + " expected=" + expected + " actual=" + actual);
        passed++;
    }

    private static void testConstants() {
        checkEq(1024 * 1024, ClipboardLogic.MAX_TEXT_BYTES, "MAX_TEXT_BYTES");
        checkEq(16 * 1024 * 1024, ClipboardLogic.MAX_IMAGE_BYTES, "MAX_IMAGE_BYTES");
        checkEq(4096, ClipboardLogic.MAX_TRANSCODE_DIM, "MAX_TRANSCODE_DIM");
        checkEq(16_777_216L, ClipboardLogic.MAX_TRANSCODE_PIXELS, "MAX_TRANSCODE_PIXELS");
        checkEq(3, ClipboardLogic.MAX_GUEST_FILES, "MAX_GUEST_FILES");
        checkEq(48L * 1024 * 1024, ClipboardLogic.MAX_GUEST_CACHE_BYTES, "MAX_GUEST_CACHE_BYTES");
    }

    private static void testSelectGuestSyncTarget() {
        ClipboardLogic.SyncTarget t;

        /* Empty / null / non-syncable */
        t = ClipboardLogic.selectGuestSyncTarget(null);
        checkEq(ClipboardLogic.SyncKind.NONE, t.kind, "null offered");
        t = ClipboardLogic.selectGuestSyncTarget(new String[0]);
        checkEq(ClipboardLogic.SyncKind.NONE, t.kind, "empty offered");
        t = ClipboardLogic.selectGuestSyncTarget(new String[]{null, "", "application/pdf", "text/html"});
        checkEq(ClipboardLogic.SyncKind.NONE, t.kind, "html/pdf only");

        /* Plain text priority: text/plain;charset=utf-8 > UTF8_STRING > text/plain */
        t = ClipboardLogic.selectGuestSyncTarget(new String[]{"text/plain", "UTF8_STRING", "text/plain;charset=utf-8"});
        checkEq(ClipboardLogic.SyncKind.TEXT, t.kind, "text priority kind");
        checkEq("text/plain;charset=utf-8", t.rawMime, "utf-8 beats UTF8_STRING and text/plain");

        t = ClipboardLogic.selectGuestSyncTarget(new String[]{"text/plain", "UTF8_STRING"});
        checkEq(ClipboardLogic.SyncKind.TEXT, t.kind, "UTF8_STRING kind");
        checkEq("UTF8_STRING", t.rawMime, "UTF8_STRING beats text/plain");

        t = ClipboardLogic.selectGuestSyncTarget(new String[]{"text/plain"});
        checkEq(ClipboardLogic.SyncKind.TEXT, t.kind, "text/plain kind");
        checkEq("text/plain", t.rawMime, "text/plain exact");

        /* Preserves raw string casing / spacing */
        t = ClipboardLogic.selectGuestSyncTarget(new String[]{"TEXT/PLAIN; charset=UTF-8"});
        checkEq(ClipboardLogic.SyncKind.TEXT, t.kind, "case-insensitive utf-8 kind");
        checkEq("TEXT/PLAIN; charset=UTF-8", t.rawMime, "preserves raw utf-8 mime");
        checkEq("text/plain", t.canonicalMime, "canonical text mime");

        /* Priority 1 text ALWAYS beats Priority 2 image even if image is listed first */
        t = ClipboardLogic.selectGuestSyncTarget(new String[]{"image/png", "image/jpeg", "text/plain"});
        checkEq(ClipboardLogic.SyncKind.TEXT, t.kind, "text beats image regardless of order");
        checkEq("text/plain", t.rawMime, "picked text/plain over image/png");

        /* Browser "Copy Image": text/html + image/png MUST pick image/png (excludes text/html!) */
        t = ClipboardLogic.selectGuestSyncTarget(new String[]{"text/html", "image/png", "image/jpeg"});
        checkEq(ClipboardLogic.SyncKind.IMAGE, t.kind, "browser copy image picks image");
        checkEq("image/png", t.rawMime, "png preferred over jpeg");
        checkEq("image/png", t.canonicalMime, "png canonical");

        /* Raster image priority chain */
        t = ClipboardLogic.selectGuestSyncTarget(new String[]{"image/x-ms-bmp", "image/gif", "image/webp", "image/jpg", "image/jpeg"});
        checkEq(ClipboardLogic.SyncKind.IMAGE, t.kind, "jpeg beats jpg/webp/gif/bmp");
        checkEq("image/jpeg", t.rawMime, "image/jpeg raw");
        checkEq("image/jpeg", t.canonicalMime, "image/jpeg canon");

        t = ClipboardLogic.selectGuestSyncTarget(new String[]{"image/webp", "image/jpg"});
        checkEq(ClipboardLogic.SyncKind.IMAGE, t.kind, "jpg beats webp");
        checkEq("image/jpg", t.rawMime, "preserves raw image/jpg");
        checkEq("image/jpeg", t.canonicalMime, "canonicalizes image/jpg -> image/jpeg");

        t = ClipboardLogic.selectGuestSyncTarget(new String[]{"image/gif", "image/webp"});
        checkEq("image/webp", t.rawMime, "webp beats gif");
        checkEq("image/webp", t.canonicalMime, "webp canon");

        t = ClipboardLogic.selectGuestSyncTarget(new String[]{"image/bmp", "image/gif"});
        checkEq("image/gif", t.rawMime, "gif beats bmp");
        checkEq("image/gif", t.canonicalMime, "gif canon");

        t = ClipboardLogic.selectGuestSyncTarget(new String[]{"image/x-ms-bmp", "image/x-bmp", "image/bmp"});
        checkEq("image/bmp", t.rawMime, "bmp beats x-bmp/x-ms-bmp");
        checkEq("image/bmp", t.canonicalMime, "bmp canon");

        t = ClipboardLogic.selectGuestSyncTarget(new String[]{"image/x-ms-bmp", "image/x-bmp"});
        checkEq("image/x-bmp", t.rawMime, "x-bmp beats x-ms-bmp");
        checkEq("image/bmp", t.canonicalMime, "x-bmp canon");

        t = ClipboardLogic.selectGuestSyncTarget(new String[]{"image/x-ms-bmp"});
        checkEq("image/x-ms-bmp", t.rawMime, "preserves raw x-ms-bmp");
        checkEq("image/bmp", t.canonicalMime, "x-ms-bmp canon");

        /* Excluded formats: SVG, XCF, TIFF, ICO, application/*, non-UTF8 text */
        t = ClipboardLogic.selectGuestSyncTarget(new String[]{
            "image/svg+xml", "image/x-xcf", "image/tiff", "image/x-icon",
            "image/vnd.microsoft.icon", "application/octet-stream", "text/html",
            "text/uri-list", "text/plain;charset=utf-16"
        });
        checkEq(ClipboardLogic.SyncKind.NONE, t.kind, "excludes non-raster and non-plain-text");

        /* 25+ MIMEs with image/png at end */
        String[] many = new String[26];
        for (int i = 0; i < 25; i++) many[i] = "application/x-custom-" + i;
        many[25] = "image/png";
        t = ClipboardLogic.selectGuestSyncTarget(many);
        checkEq(ClipboardLogic.SyncKind.IMAGE, t.kind, "26-mime array selects image/png at end");
        checkEq("image/png", t.rawMime, "26-mime raw");
    }

    private static void testDetectImageMime() {
        checkEq(null, ClipboardLogic.detectImageMime(null, 8), "null header");
        checkEq(null, ClipboardLogic.detectImageMime(new byte[16], 0), "zero len");

        byte[] png = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0};
        checkEq("image/png", ClipboardLogic.detectImageMime(png, png.length), "png");
        checkEq(null, ClipboardLogic.detectImageMime(png, 7), "truncated png");

        byte[] jpg = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0};
        checkEq("image/jpeg", ClipboardLogic.detectImageMime(jpg, jpg.length), "jpeg");
        checkEq(null, ClipboardLogic.detectImageMime(jpg, 2), "truncated jpeg");

        byte[] webp = "RIFF\u0000\u0000\u0000\u0000WEBP".getBytes(StandardCharsets.ISO_8859_1);
        checkEq("image/webp", ClipboardLogic.detectImageMime(webp, webp.length), "webp");
        checkEq(null, ClipboardLogic.detectImageMime(webp, 11), "truncated webp");

        byte[] wav = "RIFF\u0000\u0000\u0000\u0000WAVE".getBytes(StandardCharsets.ISO_8859_1);
        checkEq(null, ClipboardLogic.detectImageMime(wav, wav.length), "RIFF WAVE is NOT webp");

        byte[] gif87 = "GIF87a....".getBytes(StandardCharsets.ISO_8859_1);
        byte[] gif89 = "GIF89a....".getBytes(StandardCharsets.ISO_8859_1);
        byte[] gifBad = "GIF88a....".getBytes(StandardCharsets.ISO_8859_1);
        checkEq("image/gif", ClipboardLogic.detectImageMime(gif87, gif87.length), "GIF87a");
        checkEq("image/gif", ClipboardLogic.detectImageMime(gif89, gif89.length), "GIF89a");
        checkEq(null, ClipboardLogic.detectImageMime(gifBad, gifBad.length), "invalid GIF88a");
        checkEq(null, ClipboardLogic.detectImageMime(gif89, 5), "truncated gif");

        byte[] bmp = {'B', 'M', 0x36, 0x00};
        checkEq("image/bmp", ClipboardLogic.detectImageMime(bmp, bmp.length), "bmp");
        checkEq(null, ClipboardLogic.detectImageMime(bmp, 1), "truncated bmp");

        byte[] heic = "\u0000\u0000\u0000\u0018ftypheic\u0000\u0000\u0000\u0000".getBytes(StandardCharsets.ISO_8859_1);
        byte[] heix = "\u0000\u0000\u0000\u0018ftypheix\u0000\u0000\u0000\u0000".getBytes(StandardCharsets.ISO_8859_1);
        byte[] mif1 = "\u0000\u0000\u0000\u0018ftypmif1\u0000\u0000\u0000\u0000".getBytes(StandardCharsets.ISO_8859_1);
        byte[] mif1Avif = "\u0000\u0000\u0000\u001cftypmif1\u0000\u0000\u0000\u0000avif".getBytes(StandardCharsets.ISO_8859_1);
        byte[] avif = "\u0000\u0000\u0000\u0018ftypavif\u0000\u0000\u0000\u0000".getBytes(StandardCharsets.ISO_8859_1);
        byte[] avis = "\u0000\u0000\u0000\u0018ftypavis\u0000\u0000\u0000\u0000".getBytes(StandardCharsets.ISO_8859_1);
        byte[] mp4 = "\u0000\u0000\u0000\u0018ftypisom\u0000\u0000\u0000\u0000".getBytes(StandardCharsets.ISO_8859_1);
        checkEq("image/heic", ClipboardLogic.detectImageMime(heic, heic.length), "heic");
        checkEq("image/heic", ClipboardLogic.detectImageMime(heix, heix.length), "heix");
        checkEq("image/heic", ClipboardLogic.detectImageMime(mif1, mif1.length), "mif1");
        checkEq("image/avif", ClipboardLogic.detectImageMime(mif1Avif, mif1Avif.length), "mif1 with avif compat");
        checkEq("image/avif", ClipboardLogic.detectImageMime(avif, avif.length), "avif");
        checkEq("image/avif", ClipboardLogic.detectImageMime(avis, avis.length), "avis");
        checkEq(null, ClipboardLogic.detectImageMime(mp4, mp4.length), "mp4 isom rejected");

        byte[] svg = "<svg xmlns=\"http://www.w3.org/2000/svg\"/>".getBytes(StandardCharsets.UTF_8);
        checkEq(null, ClipboardLogic.detectImageMime(svg, svg.length), "svg rejected");
    }

    private static void testExtensions() {
        checkEq("png", ClipboardLogic.extensionForImageMime("image/png"), "png ext");
        checkEq("jpg", ClipboardLogic.extensionForImageMime("image/jpeg"), "jpeg ext");
        checkEq("jpg", ClipboardLogic.extensionForImageMime("image/jpg"), "jpg ext");
        checkEq("webp", ClipboardLogic.extensionForImageMime("image/webp"), "webp ext");
        checkEq("gif", ClipboardLogic.extensionForImageMime("image/gif"), "gif ext");
        checkEq("bmp", ClipboardLogic.extensionForImageMime("image/bmp"), "bmp ext");
        checkEq("bmp", ClipboardLogic.extensionForImageMime("image/x-bmp"), "x-bmp ext");
        checkEq("bmp", ClipboardLogic.extensionForImageMime("image/x-ms-bmp"), "x-ms-bmp ext");
        checkEq("png", ClipboardLogic.extensionForImageMime(" IMAGE/PNG "), "trim/case ext");
        checkEq(null, ClipboardLogic.extensionForImageMime("image/svg+xml"), "svg ext null");
        checkEq(null, ClipboardLogic.extensionForImageMime("text/plain"), "text ext null");
        checkEq(null, ClipboardLogic.extensionForImageMime(null), "null mime ext");

        checkEq("image/png", ClipboardLogic.imageMimeForExtension("png"), "png mime");
        checkEq("image/jpeg", ClipboardLogic.imageMimeForExtension("jpg"), "jpg mime");
        checkEq("image/jpeg", ClipboardLogic.imageMimeForExtension("jpeg"), "jpeg mime");
        checkEq("image/webp", ClipboardLogic.imageMimeForExtension("webp"), "webp mime");
        checkEq("image/gif", ClipboardLogic.imageMimeForExtension("gif"), "gif mime");
        checkEq("image/bmp", ClipboardLogic.imageMimeForExtension("bmp"), "bmp mime");
        checkEq("image/png", ClipboardLogic.imageMimeForExtension("PNG"), "upper ext");
        checkEq(null, ClipboardLogic.imageMimeForExtension("svg"), "svg mime null");
        checkEq(null, ClipboardLogic.imageMimeForExtension(".png"), "dot ext null");
        checkEq(null, ClipboardLogic.imageMimeForExtension(null), "null ext null");
    }

    private static void testComputeSampleSize() {
        checkEq(-1, ClipboardLogic.computeSampleSize(0, 100, 4096, 16_777_216L), "zero width");
        checkEq(-1, ClipboardLogic.computeSampleSize(100, -1, 4096, 16_777_216L), "neg height");
        checkEq(-1, ClipboardLogic.computeSampleSize(100, 100, 0, 16_777_216L), "zero maxDim");
        checkEq(-1, ClipboardLogic.computeSampleSize(100, 100, 4096, 0L), "zero maxPixels");

        checkEq(1, ClipboardLogic.computeSampleSize(1920, 1080, 4096, 16_777_216L), "1080p -> 1");
        checkEq(1, ClipboardLogic.computeSampleSize(4096, 4096, 4096, 16_777_216L), "exact 4096x4096 -> 1");
        checkEq(2, ClipboardLogic.computeSampleSize(4097, 100, 4096, 16_777_216L), "4097x100 -> 2");
        checkEq(2, ClipboardLogic.computeSampleSize(8192, 8192, 4096, 16_777_216L), "8192x8192 -> 2");
        checkEq(4, ClipboardLogic.computeSampleSize(8193, 100, 4096, 16_777_216L), "8193x100 -> 4");
        checkEq(2, ClipboardLogic.computeSampleSize(6000, 6000, 8192, 16_777_216L), "pixel bound 6000x6000 -> 2");
        checkEq(4, ClipboardLogic.computeSampleSize(10000, 10000, 16384, 16_777_216L), "pixel bound 10000x10000 -> 4");
        checkEq(16, ClipboardLogic.computeSampleSize(65536, 65536, 4096, 16_777_216L), "65536x65536 -> 16");
    }

    private static void testBuildHostOfferMimes() {
        checkEq(Arrays.asList("image/png"),
            Arrays.asList(ClipboardLogic.buildHostOfferMimes(true, false, false)), "png only");
        checkEq(Arrays.asList("image/png", "image/jpeg"),
            Arrays.asList(ClipboardLogic.buildHostOfferMimes(true, true, false)), "png + jpeg full-res");
        checkEq(Arrays.asList("image/jpeg", "image/png"),
            Arrays.asList(ClipboardLogic.buildHostOfferMimes(true, true, true)), "jpeg first when png downscaled");
        checkEq(Arrays.asList("image/jpeg"),
            Arrays.asList(ClipboardLogic.buildHostOfferMimes(false, true, false)), "jpeg only");
        checkEq(Arrays.asList("image/jpeg"),
            Arrays.asList(ClipboardLogic.buildHostOfferMimes(false, true, true)), "jpeg only downscaled flag");
        checkEq(Collections.emptyList(),
            Arrays.asList(ClipboardLogic.buildHostOfferMimes(false, false, false)), "neither");
    }

    private static void testParseProviderFileName() {
        String hex16 = "0123456789abcdef";
        String hex32 = "0123456789abcdef0123456789abcdef";

        checkEq("g-" + hex16 + ".png", ClipboardLogic.parseProviderFileName("/clip/g-" + hex16 + ".png"), "leading slash");
        checkEq("g-" + hex16 + ".jpg", ClipboardLogic.parseProviderFileName("clip/g-" + hex16 + ".jpg"), "no leading slash");
        checkEq("g-" + hex32 + ".webp", ClipboardLogic.parseProviderFileName("/clip/g-" + hex32 + ".webp"), "32 hex webp");
        checkEq("g-" + hex16 + ".gif", ClipboardLogic.parseProviderFileName("g-" + hex16 + ".gif"), "filename only gif");

        /* Strict rejections */
        String[] bad = {
            null,
            "",
            "/clip/..",
            "/clip/../g-" + hex16 + ".png",
            "clip/sub/g-" + hex16 + ".png",
            "/clip/g-" + hex16 + ".png/",
            "//clip/g-" + hex16 + ".png",
            "other/g-" + hex16 + ".png",
            "/clip/h-" + hex16 + ".png",
            "h-" + hex16 + ".png",
            "/clip/.g-" + hex16 + ".tmp",
            "/clip/g-" + hex16 + ".tmp",
            "/clip/g-" + hex16 + ".png.tmp",
            "/clip/g-" + hex16 + ".bmp",
            "/clip/g-0123456789ABCDEF.png",
            "/clip/g-" + hex16 + ".PNG",
            "/clip/g-0123456789abcde.png",             /* 15 hex chars */
            "/clip/g-" + hex32 + "0.png",              /* 33 hex chars */
            "/clip/g-0123456789abcdeg.png",            /* non-hex 'g' */
            "/clip/g-" + hex16 + ".png\0extra",
            "clip\\g-" + hex16 + ".png",
        };
        for (String p : bad) {
            checkEq(null, ClipboardLogic.parseProviderFileName(p), "rejects bad path: " + p);
        }
    }

    private static void testSelectEvictions() {
        checkEq(Collections.emptyList(), ClipboardLogic.selectEvictions(null, null, 3, 100), "null list");
        checkEq(Collections.emptyList(), ClipboardLogic.selectEvictions(Collections.emptyList(), "a", 3, 100), "empty list");

        /* Within limits */
        List<ClipboardLogic.FileEntry> small = Arrays.asList(
            new ClipboardLogic.FileEntry("g-a.png", 100, 10),
            new ClipboardLogic.FileEntry("g-b.png", 200, 10),
            new ClipboardLogic.FileEntry("g-c.png", 300, 10)
        );
        checkEq(Collections.emptyList(), ClipboardLogic.selectEvictions(small, "g-c.png", 3, 40), "within limits");

        /* Count limit evicts oldest first */
        List<ClipboardLogic.FileEntry> overCount = Arrays.asList(
            new ClipboardLogic.FileEntry("g-3.png", 300, 10),
            new ClipboardLogic.FileEntry("g-1.png", 100, 10),
            new ClipboardLogic.FileEntry("g-4.png", 400, 10),
            new ClipboardLogic.FileEntry("g-2.png", 200, 10),
            new ClipboardLogic.FileEntry("g-5.png", 500, 10)
        );
        checkEq(Arrays.asList("g-1.png", "g-2.png"),
            ClipboardLogic.selectEvictions(overCount, "g-5.png", 3, 1000), "count eviction oldest first");

        /* keepName is NEVER evicted even if oldest */
        checkEq(Arrays.asList("g-2.png", "g-3.png"),
            ClipboardLogic.selectEvictions(overCount, "g-1.png", 3, 1000), "keepName protected when oldest");

        /* Byte limit evicts even when count <= maxCount */
        List<ClipboardLogic.FileEntry> overBytes = Arrays.asList(
            new ClipboardLogic.FileEntry("g-a.png", 100, 20L * 1024 * 1024),
            new ClipboardLogic.FileEntry("g-b.png", 200, 20L * 1024 * 1024),
            new ClipboardLogic.FileEntry("g-c.png", 300, 20L * 1024 * 1024)
        );
        checkEq(Arrays.asList("g-a.png"),
            ClipboardLogic.selectEvictions(overBytes, "g-c.png", 3, 48L * 1024 * 1024), "byte limit eviction");

        /* Single file over maxBytes still protected if it is keepName */
        List<ClipboardLogic.FileEntry> hugeKeep = new ArrayList<>();
        hugeKeep.add(new ClipboardLogic.FileEntry("g-only.png", 100, 60L * 1024 * 1024));
        checkEq(Collections.emptyList(),
            ClipboardLogic.selectEvictions(hugeKeep, "g-only.png", 3, 48L * 1024 * 1024), "keepName never evicted even if >maxBytes");

        /* Deterministic tie-breaking by name when lastModified equal */
        List<ClipboardLogic.FileEntry> tied = Arrays.asList(
            new ClipboardLogic.FileEntry("g-b.png", 500, 10),
            new ClipboardLogic.FileEntry("g-a.png", 500, 10),
            new ClipboardLogic.FileEntry("g-c.png", 500, 10)
        );
        checkEq(Arrays.asList("g-a.png"),
            ClipboardLogic.selectEvictions(tied, "g-c.png", 2, 100), "tie-break by name");
    }

    private static void testSignaturesAndGuards() {
        checkEq("", ClipboardLogic.mimeSignature(null), "null sig");
        checkEq("", ClipboardLogic.mimeSignature(new String[0]), "empty sig");
        String s1 = ClipboardLogic.mimeSignature(new String[]{"image/png", "text/plain", "image/png"});
        String s2 = ClipboardLogic.mimeSignature(new String[]{"TEXT/PLAIN", " IMAGE/PNG "});
        checkEq(s1, s2, "order-independent deduped normalized mimeSignature");
        check(!s1.equals(ClipboardLogic.mimeSignature(new String[]{"image/jpeg", "text/plain"})), "different mimes differ");

        String own = "today.honkai.oronix.clipboard";
        check(ClipboardLogic.isOwnProviderUri(own, own), "exact own authority");
        check(ClipboardLogic.isOwnProviderUri("0@" + own, own), "user 0 multi-user authority");
        check(ClipboardLogic.isOwnProviderUri("10@" + own, own), "user 10 multi-user authority");
        check(!ClipboardLogic.isOwnProviderUri("evil@" + own, own), "non-numeric user prefix rejected");
        check(!ClipboardLogic.isOwnProviderUri("@" + own, own), "empty user prefix rejected");
        check(!ClipboardLogic.isOwnProviderUri("com.other.provider", own), "other authority rejected");
        check(!ClipboardLogic.isOwnProviderUri(null, own), "null authority rejected");
        check(!ClipboardLogic.isOwnProviderUri(own, null), "null own rejected");

        check(ClipboardLogic.shouldSkipByTimestamp(12345L, "image/png", 12345L, "image/png"), "matching ts + sig skips");
        check(!ClipboardLogic.shouldSkipByTimestamp(12345L, "image/png", 12346L, "image/png"), "different ts does not skip");
        check(!ClipboardLogic.shouldSkipByTimestamp(12345L, "image/jpeg", 12345L, "image/png"), "different sig does not skip");
        check(!ClipboardLogic.shouldSkipByTimestamp(0L, "image/png", 0L, "image/png"), "zero ts does not skip");
        check(!ClipboardLogic.shouldSkipByTimestamp(-1L, "image/png", -1L, "image/png"), "neg ts does not skip");
        check(!ClipboardLogic.shouldSkipByTimestamp(12345L, "image/png", 12345L, null), "null refSig does not skip");
    }

    public static void main(String[] args) {
        testConstants();
        testSelectGuestSyncTarget();
        testDetectImageMime();
        testExtensions();
        testComputeSampleSize();
        testBuildHostOfferMimes();
        testParseProviderFileName();
        testSelectEvictions();
        testSignaturesAndGuards();
        System.out.println("ClipboardLogicTest: " + passed + " checks passed");
    }
}
