package today.honkai.oronix.platform;

import java.net.InetAddress;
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

        /* github.com release asset URL accepted (both Era-Nova and legacy qrzbing) */
        String ghReleaseUrl = "https://github.com/Era-Nova/aquicast/releases/download/v1.1.0/index.html";
        CastWebLogic.WebManifest mGh = CastWebLogic.parseManifest("{"
            + "\"schemaVersion\":1,\"protocolMajor\":1,\"version\":\"1.1.0\","
            + "\"sha256\":\"" + SHA_B + "\",\"size\":1024,\"url\":\"" + ghReleaseUrl + "\"}");
        check(mGh != null && ghReleaseUrl.equals(mGh.url) && "".equals(mGh.updatedAt),
            "Era-Nova github.com URL accepted and updatedAt optional");
        String legacyRawUrl = "https://raw.githubusercontent.com/qrzbing/aquicast/main/web/dist/index.html";
        CastWebLogic.WebManifest mLegacy = CastWebLogic.parseManifest("{"
            + "\"schemaVersion\":1,\"protocolMajor\":1,\"version\":\"1.1.0\","
            + "\"sha256\":\"" + SHA_B + "\",\"size\":1024,\"url\":\"" + legacyRawUrl + "\"}");
        check(mLegacy != null && legacyRawUrl.equals(mLegacy.url),
            "legacy qrzbing raw URL remains accepted during org migration");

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
        check(CastWebLogic.isAllowedBundleUrl("https://github.com/Era-Nova/aquicast/releases/download/v1/index.html"),
            "Era-Nova github.com release URL allowed");
        check(CastWebLogic.isAllowedBundleUrl("HTTPS://RAW.GITHUBUSERCONTENT.COM/ERA-NOVA/aquicast/main/index.html"),
            "uppercase Era-Nova HTTPS host allowed");
        check(CastWebLogic.isAllowedBundleUrl("https://github.com/qrzbing/aquicast/releases/download/v1/index.html"),
            "legacy qrzbing github.com release URL allowed");
        check(CastWebLogic.isAllowedBundleUrl("HTTPS://RAW.GITHUBUSERCONTENT.COM/qrzbing/aquicast/main/index.html"),
            "legacy uppercase HTTPS host allowed");
        check(!CastWebLogic.isAllowedBundleUrl("https://github.com/Era-Nova-evil/aquicast/releases/download/v1/index.html"),
            "Era-Nova owner suffix spoof rejected");
        check(!CastWebLogic.isAllowedBundleUrl("https://github.com/Era-Nova/aquicast-evil/releases/download/v1/index.html"),
            "Era-Nova repo prefix spoof rejected");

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

        /* Strict repo pinning (qrzbing/aquicast/) & path traversal rejections */
        check(!CastWebLogic.isAllowedBundleUrl("https://raw.githubusercontent.com/other/aquicast/main/index.html"),
            "other GitHub owner rejected");
        check(!CastWebLogic.isAllowedBundleUrl("https://github.com/qrzbing/other-repo/releases/download/v1/index.html"),
            "other repo rejected");
        check(!CastWebLogic.isAllowedBundleUrl("https://github.com/qrzbing/aquicast-evil/releases/download/v1/index.html"),
            "repo prefix spoof rejected");
        check(!CastWebLogic.isAllowedBundleUrl("https://raw.githubusercontent.com/qrzbing/aquicast/"),
            "repo root with empty subpath rejected");
        check(!CastWebLogic.isAllowedBundleUrl("https://raw.githubusercontent.com/qrzbing/aquicast/?x=1"),
            "repo root query-only rejected");
        check(!CastWebLogic.isAllowedBundleUrl("https://raw.githubusercontent.com/qrzbing/aquicast/main/../other/index.html"),
            "dotdot traversal segment rejected");
        check(!CastWebLogic.isAllowedBundleUrl("https://raw.githubusercontent.com/qrzbing/aquicast/.."),
            "trailing dotdot rejected");
        check(!CastWebLogic.isAllowedBundleUrl("https://raw.githubusercontent.com/qrzbing/aquicast/./index.html"),
            "dot segment rejected");
        check(!CastWebLogic.isAllowedBundleUrl("https://raw.githubusercontent.com/qrzbing/aquicast/main/%2e%2e/other/index.html"),
            "percent-encoded dotdot rejected");
        check(!CastWebLogic.isAllowedBundleUrl("https://raw.githubusercontent.com/qrzbing/aquicast/main//index.html"),
            "empty double-slash segment rejected");
        check(!CastWebLogic.isAllowedBundleUrl("https://raw.githubusercontent.com/qrzbing/aquicast/main/index.html "),
            "trailing space rejected");
        check(!CastWebLogic.isAllowedBundleUrl("https://raw.githubusercontent.com/qrzbing/aquicast/main/index.html?a=1@b"),
            "query userinfo @ rejected");
    }

    private static void testHttpsRedirectAndIpSsrfGuards() throws Exception {
        /* Direct GitHub redirect allowlist (allowMirrorHost=false) */
        check(CastWebLogic.isAllowedRedirectUrl(CastWebLogic.MANIFEST_URL, false), "direct manifest URL allowed");
        check(CastWebLogic.isAllowedRedirectUrl("https://objects.githubusercontent.com/github-production-release-asset/1?X-Amz-Signature=abc", false),
            "GitHub objects CDN allowed");
        check(CastWebLogic.isAllowedRedirectUrl("https://release-assets.githubusercontent.com/a/b", false),
            "GitHub release-assets CDN allowed");
        check(CastWebLogic.isAllowedRedirectUrl("https://github.com:443/qrzbing/aquicast/releases/download/v1/index.html", false),
            "explicit HTTPS port 443 allowed");
        check(!CastWebLogic.isAllowedRedirectUrl("https://evil.com/index.html", false),
            "arbitrary HTTPS host blocked when allowMirrorHost=false");
        check(!CastWebLogic.isAllowedRedirectUrl("https://githubusercontent.com.evil.com/a", false),
            "suffix spoof blocked");
        check(!CastWebLogic.isAllowedRedirectUrl("https://1.1.1.1/index.html", false),
            "public IP literal blocked when allowMirrorHost=false");

        /* Mirror redirect allowlist (allowMirrorHost=true): still strictly HTTPS-only & non-local */
        check(CastWebLogic.isAllowedRedirectUrl("https://gh-proxy.com/https://raw.githubusercontent.com/qrzbing/aquicast/main/web/dist/index.html", true),
            "HTTPS mirror allowed when allowMirrorHost=true");
        check(CastWebLogic.isAllowedRedirectUrl("https://cdn.example.org/index.html", true),
            "public HTTPS CDN allowed when allowMirrorHost=true");

        /* Scheme downgrade & SSRF rejections (rejected in BOTH direct and mirror modes) */
        String[] alwaysBlocked = {
            null, "",
            "http://raw.githubusercontent.com/qrzbing/aquicast/main/index.html",
            "http://objects.githubusercontent.com/asset",
            "http://gh-proxy.com/index.html",
            "file:///etc/passwd",
            "https://localhost/index.html",
            "https://foo.localhost/index.html",
            "https://printer.local/index.html",
            "https://metadata.internal/index.html",
            "https://127.0.0.1/index.html",
            "https://127.0.0.1:8443/index.html",
            "https://10.0.0.1/index.html",
            "https://172.16.0.1/index.html",
            "https://172.31.255.254/index.html",
            "https://192.168.1.1/index.html",
            "https://169.254.169.254/latest/meta-data/",
            "https://0.0.0.0/index.html",
            "https://224.0.0.1/index.html",
            "https://[::1]/index.html",
            "https://[fe80::1]/index.html",
            "https://[fc00::1]/index.html",
            "https://2130706433/index.html",
            "https://0x7f000001/index.html",
            "https://0177.0.0.1/index.html",
            "https://127.1/index.html",
            "https://user@raw.githubusercontent.com/a",
            "https://gh-proxy.com:0/a",
            "https://gh-proxy.com:70000/a",
            "https://gh-proxy.com/a\r\nX: 1",
            "https://gh-proxy.com/a#frag"
        };
        for (String bad : alwaysBlocked) {
            check(!CastWebLogic.isAllowedRedirectUrl(bad, false), "direct blocks: " + bad);
            check(!CastWebLogic.isAllowedRedirectUrl(bad, true), "mirror blocks: " + bad);
        }

        /* Resolved InetAddress SSRF checks (IPv4, IPv6, ULA, IPv4-mapped IPv6) */
        check(!CastWebLogic.isSafeRedirectAddress(null), "null InetAddress rejected");
        check(!CastWebLogic.isSafeRedirectAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1})), "127.0.0.1 rejected");
        check(!CastWebLogic.isSafeRedirectAddress(InetAddress.getByAddress(new byte[]{0, 0, 0, 0})), "0.0.0.0 rejected");
        check(!CastWebLogic.isSafeRedirectAddress(InetAddress.getByAddress(new byte[]{10, 0, 0, 1})), "10.0.0.1 rejected");
        check(!CastWebLogic.isSafeRedirectAddress(InetAddress.getByAddress(new byte[]{(byte) 172, 16, 0, 1})), "172.16.0.1 rejected");
        check(!CastWebLogic.isSafeRedirectAddress(InetAddress.getByAddress(new byte[]{(byte) 192, (byte) 168, 1, 1})), "192.168.1.1 rejected");
        check(!CastWebLogic.isSafeRedirectAddress(InetAddress.getByAddress(new byte[]{(byte) 169, (byte) 254, (byte) 169, (byte) 254})), "169.254.169.254 rejected");
        check(!CastWebLogic.isSafeRedirectAddress(InetAddress.getByAddress(new byte[]{(byte) 224, 0, 0, 1})), "224.0.0.1 multicast rejected");
        check(CastWebLogic.isSafeRedirectAddress(InetAddress.getByAddress(new byte[]{(byte) 140, 82, 121, 4})), "public GitHub IPv4 accepted");
        check(CastWebLogic.isSafeRedirectAddress(InetAddress.getByAddress(new byte[]{1, 1, 1, 1})), "1.1.1.1 accepted");

        check(!CastWebLogic.isSafeRedirectAddress(InetAddress.getByAddress(new byte[]{0,0,0,0, 0,0,0,0, 0,0,0,0, 0,0,0,1})), "::1 rejected");
        check(!CastWebLogic.isSafeRedirectAddress(InetAddress.getByAddress(new byte[]{0,0,0,0, 0,0,0,0, 0,0,0,0, 0,0,0,0})), ":: rejected");
        check(!CastWebLogic.isSafeRedirectAddress(InetAddress.getByAddress(new byte[]{(byte) 0xfe, (byte) 0x80, 0,0, 0,0,0,0, 0,0,0,0, 0,0,0,1})), "fe80::1 rejected");
        check(!CastWebLogic.isSafeRedirectAddress(InetAddress.getByAddress(new byte[]{(byte) 0xfc, 0, 0,0, 0,0,0,0, 0,0,0,0, 0,0,0,1})), "fc00::1 ULA rejected");
        check(!CastWebLogic.isSafeRedirectAddress(InetAddress.getByAddress(new byte[]{(byte) 0xfd, 0x12, 0,0, 0,0,0,0, 0,0,0,0, 0,0,0,1})), "fd12::1 ULA rejected");
        check(!CastWebLogic.isSafeRedirectAddress(InetAddress.getByAddress(new byte[]{(byte) 0xff, 2, 0,0, 0,0,0,0, 0,0,0,0, 0,0,0,1})), "ff02::1 multicast rejected");
        check(!CastWebLogic.isSafeRedirectAddress(InetAddress.getByAddress(new byte[]{0,0,0,0, 0,0,0,0, 0,0,(byte)0xff,(byte)0xff, 127,0,0,1})), "::ffff:127.0.0.1 rejected");
        check(!CastWebLogic.isSafeRedirectAddress(InetAddress.getByAddress(new byte[]{0,0,0,0, 0,0,0,0, 0,0,(byte)0xff,(byte)0xff, (byte)192,(byte)168,1,5})), "::ffff:192.168.1.5 rejected");
        check(CastWebLogic.isSafeRedirectAddress(InetAddress.getByAddress(new byte[]{0x26, 0x06, 0x47, 0, 0,0,0,0, 0,0,0,0, 0,0,0,1})), "public IPv6 2606:4700::1 accepted");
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

    public static void main(String[] args) throws Exception {
        testManifestParsingAndProtocolGating();
        testSsrfAndUrlAllowlist();
        testHttpsRedirectAndIpSsrfGuards();
        testInstalledMetaAndUpdateLogic();
        testHtmlBundleValidationAndFallback();
        System.out.println("CastWebLogicTest: all " + passed + " checks passed");
    }
}
