package today.honkai.oronix.platform;

import java.nio.charset.StandardCharsets;

public final class CastWebLogicTest {
    private static int passed = 0;

    private static final String SHA_A =
        "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String SHA_B =
        "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";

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

    private static void testManifestParsingAndProtocolGating() {
        String validRaw = "{"
            + "\"schemaVersion\":1,"
            + "\"protocolMajor\":1,"
            + "\"version\":\"1.1.0\","
            + "\"sha256\":\"SHA256:" + SHA_A.toUpperCase() + "\","
            + "\"size\":42100,"
            + "\"url\":\"" + CastWebLogic.DEFAULT_BUNDLE_URL + "\","
            + "\"updatedAt\":\"2026-12-24T12:00:00Z\","
            + "\"extraUnknown\":{\"nested\":[1,2,3]}"
            + "}";
        CastWebLogic.WebManifest m = CastWebLogic.parseManifest(validRaw);
        check(m != null, "valid v1 manifest parses");
        checkEq(1, m.schemaVersion, "manifest.schemaVersion");
        checkEq(1, m.protocolMajor, "manifest.protocolMajor");
        checkEq("1.1.0", m.version, "manifest.version");
        checkEq(SHA_A, m.sha256, "manifest.sha256 normalized lowercase without prefix");
        checkEq(42100L, m.size, "manifest.size");
        checkEq(CastWebLogic.DEFAULT_BUNDLE_URL, m.url, "manifest.url");
        checkEq("2026-12-24T12:00:00Z", m.updatedAt, "manifest.updatedAt");

        /* github.com release asset URL accepted */
        String ghReleaseUrl = "https://github.com/qrzbing/aquicast/releases/download/v1.1.0/index.html";
        CastWebLogic.WebManifest mGh = CastWebLogic.parseManifest("{"
            + "\"schemaVersion\":1,\"protocolMajor\":1,\"version\":\"1.1.0\","
            + "\"sha256\":\"" + SHA_B + "\",\"size\":1024,\"url\":\"" + ghReleaseUrl + "\"}");
        check(mGh != null && ghReleaseUrl.equals(mGh.url) && "".equals(mGh.updatedAt),
            "github.com URL accepted and updatedAt optional");

        /* protocolMajor == 2 MUST be rejected */
        String v2Json = "{"
            + "\"schemaVersion\":1,\"protocolMajor\":2,\"version\":\"2.0.0\","
            + "\"sha256\":\"" + SHA_A + "\",\"size\":1024,\"url\":\"" + CastWebLogic.DEFAULT_BUNDLE_URL + "\"}";
        check(CastWebLogic.parseManifest(v2Json) == null, "protocolMajor=2 rejected");

        /* schemaVersion != 1 rejected */
        String badSchema = v2Json.replace("\"schemaVersion\":1,\"protocolMajor\":2", "\"schemaVersion\":2,\"protocolMajor\":1");
        check(CastWebLogic.parseManifest(badSchema) == null, "schemaVersion=2 rejected");

        /* Bad version, sha256, size, url, malformed JSON */
        check(CastWebLogic.parseManifest(validRaw.replace("\"1.1.0\"", "\"\"")) == null, "empty version rejected");
        check(CastWebLogic.parseManifest(validRaw.replace("\"1.1.0\"", "\"1.1\\n0\"")) == null, "control char version rejected");
        StringBuilder v65 = new StringBuilder(65);
        for (int i = 0; i < 65; i++) v65.append('1');
        check(CastWebLogic.parseManifest(validRaw.replace("\"1.1.0\"", "\"" + v65 + "\"")) == null, "65-char version rejected");
        check(CastWebLogic.parseManifest(validRaw.replace(SHA_A.toUpperCase(), "deadbeef")) == null, "short sha256 rejected");
        check(CastWebLogic.parseManifest(validRaw.replace("42100", "0")) == null, "size=0 rejected");
        check(CastWebLogic.parseManifest(validRaw.replace("42100", "-10")) == null, "negative size rejected");
        check(CastWebLogic.parseManifest(validRaw.replace("42100", String.valueOf(CastWebLogic.MAX_BUNDLE_BYTES + 1))) == null,
            "size > MAX_BUNDLE_BYTES rejected");
        check(CastWebLogic.parseManifest(validRaw.replace(CastWebLogic.DEFAULT_BUNDLE_URL, "https://evil.com/index.html")) == null,
            "evil bundle URL rejected");
        check(CastWebLogic.parseManifest(null) == null, "null manifest rejected");
        check(CastWebLogic.parseManifest("") == null, "empty manifest rejected");
        check(CastWebLogic.parseManifest("[]") == null, "array manifest rejected");
        check(CastWebLogic.parseManifest(validRaw + " trailing") == null, "trailing garbage rejected");

        /* Oversized manifest (>32 KiB) rejected */
        StringBuilder huge = new StringBuilder(CastWebLogic.MAX_MANIFEST_BYTES + 64);
        huge.append("{\"schemaVersion\":1,\"protocolMajor\":1,\"version\":\"1\",\"sha256\":\"").append(SHA_A)
            .append("\",\"size\":10,\"url\":\"").append(CastWebLogic.DEFAULT_BUNDLE_URL).append("\",\"pad\":\"");
        while (huge.length() <= CastWebLogic.MAX_MANIFEST_BYTES) huge.append('x');
        huge.append("\"}");
        check(CastWebLogic.parseManifest(huge.toString()) == null, "oversized manifest rejected");
    }

    private static void testSsrfAndUrlAllowlist() {
        check(CastWebLogic.isAllowedBundleUrl(CastWebLogic.MANIFEST_URL), "MANIFEST_URL allowed");
        check(CastWebLogic.isAllowedBundleUrl(CastWebLogic.DEFAULT_BUNDLE_URL), "DEFAULT_BUNDLE_URL allowed");
        check(CastWebLogic.isAllowedBundleUrl("https://github.com/qrzbing/aquicast/releases/download/v1/index.html"),
            "github.com release URL allowed");
        check(CastWebLogic.isAllowedBundleUrl("HTTPS://RAW.GITHUBUSERCONTENT.COM/qrzbing/aquicast/main/index.html"),
            "uppercase HTTPS host allowed");

        /* SSRF & scheme/authority bypass rejections */
        check(!CastWebLogic.isAllowedBundleUrl(null), "null rejected");
        check(!CastWebLogic.isAllowedBundleUrl(""), "empty rejected");
        check(!CastWebLogic.isAllowedBundleUrl("http://raw.githubusercontent.com/qrzbing/aquicast/main/index.html"),
            "plain HTTP rejected");
        check(!CastWebLogic.isAllowedBundleUrl("http://github.com/qrzbing/aquicast/index.html"),
            "plain HTTP github rejected");
        check(!CastWebLogic.isAllowedBundleUrl("file:///etc/passwd"), "file:// rejected");
        check(!CastWebLogic.isAllowedBundleUrl("https://127.0.0.1/index.html"), "loopback IP rejected");
        check(!CastWebLogic.isAllowedBundleUrl("https://169.254.169.254/latest/meta-data/"), "cloud metadata IP rejected");
        check(!CastWebLogic.isAllowedBundleUrl("https://evil.com/index.html"), "arbitrary domain rejected");
        check(!CastWebLogic.isAllowedBundleUrl("https://raw.githubusercontent.com.evil.com/a/b"), "subdomain spoof rejected");
        check(!CastWebLogic.isAllowedBundleUrl("https://github.com.evil.com/a/b"), "github subdomain spoof rejected");
        check(!CastWebLogic.isAllowedBundleUrl("https://raw.githubusercontent.com@evil.com/index.html"), "userinfo @ spoof rejected");
        check(!CastWebLogic.isAllowedBundleUrl("https://user:pass@github.com/qrzbing/a"), "userinfo credentials rejected");
        check(!CastWebLogic.isAllowedBundleUrl("https://github.com/a/b?x=1@evil"), "@ anywhere rejected");
        check(!CastWebLogic.isAllowedBundleUrl("https://github.com/"), "empty path rejected");
        check(!CastWebLogic.isAllowedBundleUrl("https://raw.githubusercontent.com/"), "raw empty path rejected");
        check(!CastWebLogic.isAllowedBundleUrl("https://github.com/?foo=bar"), "query-only path rejected");
        check(!CastWebLogic.isAllowedBundleUrl("https://github.com//evil"), "leading double slash rejected");
        check(!CastWebLogic.isAllowedBundleUrl("https://github.com/a b"), "whitespace rejected");
        check(!CastWebLogic.isAllowedBundleUrl(" https://github.com/a/b"), "leading space rejected");
        check(!CastWebLogic.isAllowedBundleUrl("https://github.com/a\r\nX: 1"), "CRLF rejected");
        check(!CastWebLogic.isAllowedBundleUrl("https://github.com/a\\b"), "backslash rejected");
        check(!CastWebLogic.isAllowedBundleUrl("https://github.com/a#frag"), "fragment rejected");
    }

    private static void testInstalledMetaAndUpdateLogic() {
        CastWebLogic.WebManifest remote = new CastWebLogic.WebManifest(
            1, 1, "1.1.0", SHA_A, 20480, CastWebLogic.DEFAULT_BUNDLE_URL, "2026-12-24");

        check(CastWebLogic.isUpdateAvailable(null, remote), "null installed -> update available");
        check(!CastWebLogic.isUpdateAvailable(null, null), "null remote -> no update");

        CastWebLogic.InstalledWebMeta same = new CastWebLogic.InstalledWebMeta(
            "1.1.0", SHA_A.toUpperCase(), 20480, 1, "2026-12-24", 1735000000000L);
        check(!CastWebLogic.isUpdateAvailable(same, remote), "matching sha & protocol -> up to date");

        CastWebLogic.InstalledWebMeta diffSha = new CastWebLogic.InstalledWebMeta(
            "1.0.0", SHA_B, 18000, 1, "2026-12-01", 1734000000000L);
        check(CastWebLogic.isUpdateAvailable(diffSha, remote), "different sha -> update available");

        CastWebLogic.InstalledWebMeta diffProto = new CastWebLogic.InstalledWebMeta(
            "1.1.0", SHA_A, 20480, 2, "2026-12-24", 1735000000000L);
        check(CastWebLogic.isUpdateAvailable(diffProto, remote), "protocolMajor mismatch -> update available");

        /* Serialize / parse roundtrip */
        String json = CastWebLogic.serializeInstalledMeta(same);
        CastWebLogic.InstalledWebMeta parsed = CastWebLogic.parseInstalledMeta(json);
        check(parsed != null, "installed meta roundtrip parses");
        checkEq("1.1.0", parsed.version, "roundtrip version");
        checkEq(SHA_A, parsed.sha256, "roundtrip sha256 normalized");
        checkEq(20480L, parsed.size, "roundtrip size");
        checkEq(1, parsed.protocolMajor, "roundtrip protocolMajor");
        checkEq("2026-12-24", parsed.updatedAt, "roundtrip updatedAt");
        checkEq(1735000000000L, parsed.installedAtMs, "roundtrip installedAtMs");
        checkEq("", CastWebLogic.serializeInstalledMeta(null), "null meta serializes empty");
        check(CastWebLogic.parseInstalledMeta("") == null, "empty installed meta rejected");
        check(CastWebLogic.parseInstalledMeta("{\"version\":\"1\",\"sha256\":\"bad\",\"size\":10,\"protocolMajor\":1}") == null,
            "invalid sha256 in installed meta rejected");
    }

    private static void testHtmlBundleValidationAndFallback() {
        check(CastWebLogic.isValidHtmlBundle("<!doctype html><html></html>".getBytes(StandardCharsets.UTF_8)),
            "lowercase doctype valid");
        check(CastWebLogic.isValidHtmlBundle("  \r\n\t<!DOCTYPE HTML>\n<body>ok</body>".getBytes(StandardCharsets.UTF_8)),
            "whitespace + uppercase DOCTYPE valid");
        check(CastWebLogic.isValidHtmlBundle("<HTML lang=\"en\"><body>hi</body></HTML>".getBytes(StandardCharsets.UTF_8)),
            "<HTML prefix valid");

        byte[] bomPrefix = new byte[]{(byte) 0xef, (byte) 0xbb, (byte) 0xbf};
        byte[] body = " <!doctype html><title>x</title>".getBytes(StandardCharsets.UTF_8);
        byte[] withBom = new byte[bomPrefix.length + body.length];
        System.arraycopy(bomPrefix, 0, withBom, 0, bomPrefix.length);
        System.arraycopy(body, 0, withBom, bomPrefix.length, body.length);
        check(CastWebLogic.isValidHtmlBundle(withBom), "UTF-8 BOM + whitespace + doctype valid");

        check(!CastWebLogic.isValidHtmlBundle(null), "null bundle rejected");
        check(!CastWebLogic.isValidHtmlBundle(new byte[0]), "empty bundle rejected");
        check(!CastWebLogic.isValidHtmlBundle(new byte[CastWebLogic.MAX_BUNDLE_BYTES + 1]), "oversized bundle rejected");
        check(!CastWebLogic.isValidHtmlBundle("404: Not Found".getBytes(StandardCharsets.UTF_8)), "plain text 404 rejected");
        check(!CastWebLogic.isValidHtmlBundle("{\"error\":\"rate_limit\"}".getBytes(StandardCharsets.UTF_8)), "JSON error rejected");
        check(!CastWebLogic.isValidHtmlBundle(new byte[]{0x7f, 'E', 'L', 'F', 2, 1}), "ELF binary rejected");

        /* Setup fallback HTML (EN + ZH, local + LAN) */
        byte[] enLocal = CastWebLogic.buildSetupFallbackHtml(false, 18765, false);
        byte[] zhLan = CastWebLogic.buildSetupFallbackHtml(true, 19999, true);
        check(CastWebLogic.isValidHtmlBundle(enLocal), "EN fallback is valid HTML bundle");
        check(CastWebLogic.isValidHtmlBundle(zhLan), "ZH fallback is valid HTML bundle");
        check(enLocal.length >= 800 && enLocal.length <= 3072, "EN fallback ~1.5KB self-contained");
        check(zhLan.length >= 800 && zhLan.length <= 3072, "ZH fallback ~1.5KB self-contained");

        String enStr = new String(enLocal, StandardCharsets.UTF_8);
        String zhStr = new String(zhLan, StandardCharsets.UTF_8);
        check(enStr.contains("Oronix → Settings → Aquicast") && enStr.contains("127.0.0.1:18765")
            && enStr.contains("Reload"), "EN fallback instructions & port");
        check(zhStr.contains("Oronix → 设置 → Aquicast") && zhStr.contains("19999")
            && zhStr.contains("LAN") && zhStr.contains("刷新页面"), "ZH fallback instructions & LAN port");
        check(!enStr.contains("http://") && !enStr.contains("https://"), "EN fallback zero external URLs");
        check(!zhStr.contains("http://") && !zhStr.contains("https://"), "ZH fallback zero external URLs");
    }

    public static void main(String[] args) {
        testManifestParsingAndProtocolGating();
        testSsrfAndUrlAllowlist();
        testInstalledMetaAndUpdateLogic();
        testHtmlBundleValidationAndFallback();
        System.out.println("CastWebLogicTest: all " + passed + " checks passed");
    }
}
