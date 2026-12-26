package today.honkai.oronix.core;

import java.util.Collections;
import java.util.Map;

/** Pure-JVM table-driven unit tests for UpdateManifestLogic (schema v1, URL/SHA/rev validation, JsonStream parsing). */
public final class UpdateManifestLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void expectIllegalArg(String json, String msg) {
        try {
            UpdateManifestLogic.UpdateManifest.parse(json);
            throw new AssertionError("FAIL (expected IllegalArgumentException): " + msg);
        } catch (IllegalArgumentException expected) {
            passed++;
        }
    }

    private static final String VALID_REV = "0123456789abcdef0123456789abcdef01234567";
    private static final String VALID_SHA = "ea351ea7b15f25b289879c8d8ae07518ce51b7769a09a7892c75516dd553dcff";
    private static final String UPPER_SHA = "EA351EA7B15F25B289879C8D8AE07518CE51B7769A09A7892C75516DD553DCFF";
    private static final String VALID_APK = "https://github.com/Era-Nova/oronix/releases/download/v1.2.0/oronix-1.2.0.apk";
    private static final String VALID_REL = "https://github.com/Era-Nova/oronix/releases/tag/v1.2.0";

    public static void main(String[] args) {
        testConstants();
        testCommitRevAndSha256Validators();
        testOfficialUrlAllowlistMatrix();
        testParseFullManifestAndForwardCompat();
        testLocalizedSummaryFormats();
        testSecurityValidationInModels();
        testStrictSchemaAndMalformedRejection();

        System.out.println("UpdateManifestLogicTest: " + passed + " checks passed");
    }

    private static void testConstants() {
        check("https://raw.githubusercontent.com/Era-Nova/oronix-packages/master/catalog/updates-v1.json"
            .equals(UpdateManifestLogic.UPDATES_MANIFEST_URL), "official updates manifest URL");
        check(UpdateManifestLogic.SCHEMA_VERSION == 1, "schemaVersion == 1");
        check(UpdateManifestLogic.MAX_MANIFEST_BYTES == 256 * 1024, "MAX_MANIFEST_BYTES == 256 KiB");
        check(UpdateManifestLogic.MAX_APK_BYTES == 64L * 1024L * 1024L, "MAX_APK_BYTES == 64 MiB");

        check("oronix".equals(UpdateManifestLogic.ID_ORONIX), "ID_ORONIX");
        check("keybridge".equals(UpdateManifestLogic.ID_KEYBRIDGE), "ID_KEYBRIDGE");
        check("usbbridge".equals(UpdateManifestLogic.ID_USBBRIDGE), "ID_USBBRIDGE");
        check("aquicast".equals(UpdateManifestLogic.ID_AQUICAST), "ID_AQUICAST");
        check("gpu_driver".equals(UpdateManifestLogic.ID_GPU_DRIVER), "ID_GPU_DRIVER");
        check("managed_base".equals(UpdateManifestLogic.ID_MANAGED_BASE), "ID_MANAGED_BASE");
        check("app_compat".equals(UpdateManifestLogic.ID_APP_COMPAT), "ID_APP_COMPAT");

        check("today.honkai.oronix".equals(UpdateManifestLogic.HOST_PACKAGE), "HOST_PACKAGE");
        check("today.honkai.oronix.keybridge".equals(UpdateManifestLogic.KEYBRIDGE_PACKAGE), "KEYBRIDGE_PACKAGE");
        check(UpdateManifestLogic.HOST_KEYBRIDGE_PROTOCOL_VERSION == 1, "HOST_KEYBRIDGE_PROTOCOL_VERSION == 1");
        check("today.honkai.oronix.usbbridge".equals(UpdateManifestLogic.USBBRIDGE_PACKAGE), "USBBRIDGE_PACKAGE");
        check(UpdateManifestLogic.HOST_USBBRIDGE_PROTOCOL_VERSION == 1, "HOST_USBBRIDGE_PROTOCOL_VERSION == 1");
    }

    private static void testCommitRevAndSha256Validators() {
        Object[][] revCases = {
            { VALID_REV, true, "valid 40-char lowercase hex rev" },
            { "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", true, "all-a 40-char rev" },
            { "0000000000000000000000000000000000000000", true, "all-0 40-char rev" },
            { VALID_REV.toUpperCase(), false, "rejects uppercase hex rev" },
            { VALID_REV.substring(0, 39), false, "rejects 39-char rev" },
            { VALID_REV + "a", false, "rejects 41-char rev" },
            { "g123456789abcdef0123456789abcdef01234567", false, "rejects non-hex char g" },
            { " " + VALID_REV, false, "rejects leading space" },
            { VALID_REV + "\n", false, "rejects trailing newline" },
            { "", false, "rejects empty rev" },
            { null, false, "rejects null rev" }
        };
        for (Object[] tc : revCases) {
            boolean actual = UpdateManifestLogic.isValidCommitRev((String) tc[0]);
            check(actual == (Boolean) tc[1], "isValidCommitRev: " + tc[2]);
        }

        Object[][] shaCases = {
            { VALID_SHA, true, VALID_SHA, "valid 64-char lowercase sha256" },
            { UPPER_SHA, false, VALID_SHA, "uppercase sha256 rejected by strict isValidSha256 but normalized" },
            { "  " + UPPER_SHA + "  ", false, VALID_SHA, "trimmed uppercase sha256 normalized" },
            { "sha256:" + VALID_SHA, false, "", "rejects sha256: prefix" },
            { VALID_SHA.substring(0, 63), false, "", "rejects 63-char sha256" },
            { VALID_SHA + "0", false, "", "rejects 65-char sha256" },
            { "z" + VALID_SHA.substring(1), false, "", "rejects non-hex char z" },
            { "", false, "", "rejects empty sha256" },
            { null, false, "", "rejects null sha256" }
        };
        for (Object[] tc : shaCases) {
            String raw = (String) tc[0];
            check(UpdateManifestLogic.isValidSha256(raw) == (Boolean) tc[1], "isValidSha256: " + tc[3]);
            check(tc[2].equals(UpdateManifestLogic.normalizeSha256(raw)), "normalizeSha256: " + tc[3]);
        }
    }

    private static void testOfficialUrlAllowlistMatrix() {
        /* { url, allowOfficial, allowRelease, label } */
        Object[][] urlCases = {
            { VALID_APK, true, true, "official Era-Nova github release APK download" },
            { VALID_REL, true, true, "official Era-Nova github release tag page" },
            { "https://github.com/Era-Nova/oronix-keyboard/releases/download/v1.0.0/oronix-keybridge-v1.0.0.apk", true, true, "official Era-Nova/oronix-keyboard release APK" },
            { "https://github.com/Era-Nova/oronix-keyboard/releases/tag/v1.0.0", true, true, "official Era-Nova/oronix-keyboard tag page" },
            { "https://github.com/Era-Nova/oronix-usbbridge/releases/download/v0.1.0/oronix-usbbridge-v0.1.0.apk", true, true, "official Era-Nova/oronix-usbbridge release APK" },
            { "https://github.com/Era-Nova/oronix-usbbridge/releases/tag/v0.1.0", true, true, "official Era-Nova/oronix-usbbridge tag page" },
            { "https://github.com/ERA-NOVA/oronix", false, true, "case-insensitive Era-Nova repo root allowed for releaseUrl only" },
            { "https://raw.githubusercontent.com/Era-Nova/oronix-packages/master/apk/kb.apk", true, false, "raw Era-Nova official download" },
            { "https://github.com/era-nova-evil/oronix/releases/download/v1/a.apk", false, false, "rejects Era-Nova owner suffix spoof" },
            { "https://github.com/qrzbing/oronix/releases/download/v0.5.9/oronix-v0.5.9.apk", true, true, "legacy qrzbing github release APK download" },
            { "https://github.com/qrzbing/oronix", false, true, "legacy qrzbing repo root allowed for releaseUrl only" },
            { "https://github.com/qrzbing/oronix/releases", true, true, "legacy qrzbing releases list page" },
            { UpdateManifestLogic.UPDATES_MANIFEST_URL, true, false, "raw.githubusercontent.com official manifest" },
            { "https://raw.githubusercontent.com/qrzbing/oronix-packages/master/apk/kb.apk", true, false, "legacy raw official download" },
            { "https://GITHUB.COM/Era-Nova/oronix/releases/download/v1/a.apk", true, true, "case-insensitive github host" },
            { "http://github.com/qrzbing/oronix/releases/download/v1/a.apk", false, false, "rejects cleartext http" },
            { "http://raw.githubusercontent.com/qrzbing/oronix-packages/master/a.apk", false, false, "rejects cleartext raw http" },
            { "https://user:pass@github.com/qrzbing/oronix/releases/download/v1/a.apk", false, false, "rejects user:pass@" },
            { "https://github.com@evil.com/qrzbing/oronix/a.apk", false, false, "rejects host spoof with @" },
            { "https://github.com/qrzbing/oronix/releases/download/v1/a@b.apk", false, false, "rejects @ anywhere in URL" },
            { "https://github.com.evil.com/qrzbing/oronix/releases/a.apk", false, false, "rejects subdomain spoof" },
            { "https://evil.com/https://github.com/qrzbing/oronix/a.apk", false, false, "rejects prefix in path" },
            { "https://github.com/qrzbing-evil/oronix/releases/download/v1/a.apk", false, false, "rejects owner suffix spoof" },
            { "https://github.com/otheruser/oronix/releases/download/v1/a.apk", false, false, "rejects other github owner" },
            { "https://raw.githubusercontent.com/other/oronix/main/a.apk", false, false, "rejects other raw owner" },
            { "https://127.0.0.1/qrzbing/oronix/a.apk", false, false, "rejects loopback IPv4" },
            { "https://localhost/qrzbing/oronix/a.apk", false, false, "rejects localhost" },
            { "https://[::1]/qrzbing/oronix/a.apk", false, false, "rejects IPv6 loopback" },
            { "https://192.168.1.1/qrzbing/oronix/a.apk", false, false, "rejects private IPv4" },
            { "https://github.com:443/qrzbing/oronix/releases/download/v1/a.apk", false, false, "rejects explicit :443 port" },
            { "https://github.com:8443/qrzbing/oronix/releases/download/v1/a.apk", false, false, "rejects explicit :8443 port" },
            { "https://github.com/qrzbing/oronix/releases/tag/v1#frag", false, false, "rejects fragment #" },
            { "https://github.com/qrzbing/oronix/releases/download/v1\\a.apk", false, false, "rejects backslash" },
            { "https://github.com/qrzbing/oronix/releases/download/v1/a b.apk", false, false, "rejects space" },
            { "https://github.com/qrzbing/oronix/releases/download/v1/a.apk\r\n", false, false, "rejects CRLF" },
            { "https://github.com/qrzbing/oronix/../evil/a.apk", false, false, "rejects .. traversal" },
            { "https://github.com/qrzbing/oronix/./a.apk", false, false, "rejects . segment" },
            { "https://github.com/qrzbing/oronix//releases/a.apk", false, false, "rejects empty // segment" },
            { "https://github.com/qrzbing/oronix/%2e%2e/evil/a.apk", false, false, "rejects %2e encoded traversal" },
            { "https://github.com/qrzbing/oronix/a%2fb.apk", false, false, "rejects %2f encoded slash" },
            { "https://github.com/qrzbing/oronix/a%5cb.apk", false, false, "rejects %5c encoded backslash" },
            { "https://github.com/qrzbing/oronix/a%00.apk", false, false, "rejects %00 NUL byte" },
            { "https://github.com/qrzbing/", false, false, "rejects empty repo path" },
            { "https://github.com/qrzbing/oronix/", false, false, "rejects trailing slash" },
            { "https://github.com/qrzbing/-badrepo/a.apk", false, false, "rejects repo starting with dash" },
            { "", false, false, "rejects empty string" },
            { null, false, false, "rejects null" }
        };
        for (Object[] tc : urlCases) {
            String url = (String) tc[0];
            check(UpdateManifestLogic.isAllowedOfficialUrl(url) == (Boolean) tc[1],
                "isAllowedOfficialUrl: " + tc[3]);
            check(UpdateManifestLogic.isAllowedReleaseUrl(url) == (Boolean) tc[2],
                "isAllowedReleaseUrl: " + tc[3]);
        }
    }

    private static void testParseFullManifestAndForwardCompat() {
        String json = "\uFEFF{\n"
            + "  \"schemaVersion\": 1,\n"
            + "  \"generatedAt\": \"2026-12-25T10:00:00Z\",\n"
            + "  \"futureTopLevelField\": { \"nested\": [1, true, null, \"ignored\"] },\n"
            + "  \"base\": {\n"
            + "    \"rev\": \"" + VALID_REV + "\",\n"
            + "    \"date\": \"2026-12-25\",\n"
            + "    \"summary\": \"Updated managed base packages\",\n"
            + "    \"summaryZh\": \"更新受管基础环境包\",\n"
            + "    \"extraBaseFlag\": true\n"
            + "  },\n"
            + "  \"packages\": {\n"
            + "    \"oronix\": {\n"
            + "      \"packageName\": \"today.honkai.oronix\",\n"
            + "      \"versionCode\": 600,\n"
            + "      \"versionName\": \"0.6.0\",\n"
            + "      \"sha256\": \"" + UPPER_SHA + "\",\n"
            + "      \"sizeBytes\": 14500000,\n"
            + "      \"apkUrl\": \"" + VALID_APK + "\",\n"
            + "      \"releaseUrl\": \"" + VALID_REL + "\",\n"
            + "      \"date\": \"2026-12-25\",\n"
            + "      \"summary\": { \"en\": \"Unified Sources Hub\", \"zh-CN\": \"统一源与组件中心\", \"ja\": \"ignored\" },\n"
            + "      \"unknownPkgArray\": [1, 2, 3]\n"
            + "    },\n"
            + "    \"keybridge\": {\n"
            + "      \"id\": \"keybridge\",\n"
            + "      \"packageName\": \"today.honkai.oronix.keybridge\",\n"
            + "      \"versionCode\": 12,\n"
            + "      \"versionName\": \"1.2.0\",\n"
            + "      \"sha256\": \"" + VALID_SHA + "\",\n"
            + "      \"size\": 450000,\n"
            + "      \"apkUrl\": \"https://github.com/qrzbing/oronix/releases/download/kb-1.2/keybridge.apk\",\n"
            + "      \"releaseUrl\": \"https://github.com/qrzbing/oronix/releases/tag/kb-1.2\",\n"
            + "      \"minHostVersionCode\": 550,\n"
            + "      \"protocolVersion\": 1,\n"
            + "      \"date\": \"2026-12-24\",\n"
            + "      \"summary\": { \"en\": \"Input fix\", \"zh\": \"输入修复\" }\n"
            + "    },\n"
            + "    \"desktop\": {\n"
            + "      \"packageName\": \"today.honkai.oronix.desktop\",\n"
            + "      \"versionCode\": 5,\n"
            + "      \"versionName\": \"0.5.0\",\n"
            + "      \"sha256\": \"" + VALID_SHA + "\",\n"
            + "      \"sizeBytes\": 2200000,\n"
            + "      \"apkUrl\": \"https://github.com/qrzbing/oronix-desktop/releases/download/v0.5.0/desktop.apk\",\n"
            + "      \"releaseUrl\": \"https://github.com/qrzbing/oronix-desktop/releases/tag/v0.5.0\",\n"
            + "      \"minHostVersionCode\": 600,\n"
            + "      \"spiVersion\": 1,\n"
            + "      \"minHostSpiVersion\": 1,\n"
            + "      \"maxHostSpiVersion\": 2,\n"
            + "      \"date\": \"2026-12-25\",\n"
            + "      \"summary\": \"Desktop multi-window\"\n"
            + "    }\n"
            + "  }\n"
            + "}\n";

        UpdateManifestLogic.UpdateManifest m = UpdateManifestLogic.parse(json);
        check(m.schemaVersion == 1, "parsed schemaVersion == 1");
        check("2026-12-25T10:00:00Z".equals(m.generatedAt), "parsed generatedAt");
        check(m.base != null && m.base.isValid(), "parsed valid base release");
        check(VALID_REV.equals(m.base.rev), "parsed base rev");
        check("2026-12-25".equals(m.base.date), "parsed base date");
        check("Updated managed base packages".equals(m.base.summary(false)), "base summary EN");
        check("更新受管基础环境包".equals(m.base.summary(true)), "base summary ZH");

        check(m.packages.size() == 3, "parsed 3 packages");
        UpdateManifestLogic.PackageRelease host = m.packageRelease(UpdateManifestLogic.ID_ORONIX);
        check(host != null && "oronix".equals(host.id), "oronix id defaulted from map key");
        check(UpdateManifestLogic.HOST_PACKAGE.equals(host.packageName), "oronix packageName");
        check(host.versionCode == 600 && "0.6.0".equals(host.versionName), "oronix version");
        check(VALID_SHA.equals(host.sha256), "uppercase sha256 normalized to lowercase");
        check(host.sizeBytes == 14500000L && host.isValidDirectDownload(), "oronix valid direct download");
        check(VALID_APK.equals(host.apkUrl) && VALID_REL.equals(host.releaseUrl), "oronix URLs preserved");
        check("Unified Sources Hub".equals(host.summary(false)), "oronix nested summary EN");
        check("统一源与组件中心".equals(host.summary(true)), "oronix nested summary zh-CN");

        UpdateManifestLogic.PackageRelease kb = m.packageRelease(UpdateManifestLogic.ID_KEYBRIDGE);
        check(kb != null && kb.versionCode == 12 && kb.sizeBytes == 450000L, "keybridge fallback size field supported");
        check(kb.minHostVersionCode == 550 && kb.protocolVersion == 1, "keybridge host/protocol versions");
        check("Input fix".equals(kb.summary(false)) && "输入修复".equals(kb.summary(true)), "keybridge nested zh summary");

        /* Legacy unknown package entry with retired SPI fields is tolerated cleanly for forward/backward compat */
        UpdateManifestLogic.PackageRelease legacy = m.packageRelease("desktop");
        check(legacy != null && legacy.versionCode == 5 && "Desktop multi-window".equals(legacy.summary(true)),
            "legacy desktop entry with retired SPI fields parsed without error and EN-only summary falls back in ZH");

        check(m.packageRelease("nonexistent") == null, "missing package returns null");
        check(m.packageRelease(null) == null, "null package id returns null");

        try {
            m.packages.put("evil", host);
            throw new AssertionError("FAIL: packages map must be unmodifiable");
        } catch (UnsupportedOperationException expected) {
            passed++;
        }
    }

    private static void testLocalizedSummaryFormats() {
        /* Plain string summary + summaryZh override, nested en/zh, and fallback both directions */
        String json = "{\n"
            + "  \"schemaVersion\": 1,\n"
            + "  \"base\": {\n"
            + "    \"rev\": \"" + VALID_REV + "\",\n"
            + "    \"summary\": { \"en\": \"Base EN\", \"zh\": \"基础中文\" }\n"
            + "  },\n"
            + "  \"packages\": {\n"
            + "    \"zh_only\": {\n"
            + "      \"versionCode\": 1,\n"
            + "      \"summaryZh\": \"仅中文说明\"\n"
            + "    },\n"
            + "    \"en_and_zh\": {\n"
            + "      \"versionCode\": 2,\n"
            + "      \"summary\": \"Plain EN\",\n"
            + "      \"summaryZh\": \"独立中文\"\n"
            + "    },\n"
            + "    \"both_zh_variants\": {\n"
            + "      \"versionCode\": 3,\n"
            + "      \"summary\": { \"en\": \"EN\", \"zh\": \"通用中文\", \"zh-CN\": \"简体中文\" }\n"
            + "    }\n"
            + "  }\n"
            + "}";
        UpdateManifestLogic.UpdateManifest m = UpdateManifestLogic.UpdateManifest.parse(json);
        check(m.base != null && "Base EN".equals(m.base.summary(false)) && "基础中文".equals(m.base.summary(true)),
            "base nested summary en/zh");

        UpdateManifestLogic.PackageRelease zhOnly = m.packageRelease("zh_only");
        check("仅中文说明".equals(zhOnly.summary(true)) && "仅中文说明".equals(zhOnly.summary(false)),
            "zh-only summary falls back for EN");

        UpdateManifestLogic.PackageRelease enAndZh = m.packageRelease("en_and_zh");
        check("Plain EN".equals(enAndZh.summary(false)) && "独立中文".equals(enAndZh.summary(true)),
            "plain summary + summaryZh");

        UpdateManifestLogic.PackageRelease bothZh = m.packageRelease("both_zh_variants");
        check("简体中文".equals(bothZh.summary(true)), "zh-CN preferred over generic zh");
    }

    private static void testSecurityValidationInModels() {
        /* Invalid base.rev is ignored -> manifest.base == null */
        String badBaseJson = "{\"schemaVersion\":1,\"base\":{\"rev\":\"ABCDEF0123456789ABCDEF0123456789ABCDEF01\",\"date\":\"2026-12-25\"}}";
        UpdateManifestLogic.UpdateManifest badBase = UpdateManifestLogic.UpdateManifest.parse(badBaseJson);
        check(badBase.base == null, "uppercase base.rev rejected and ignored as null");

        UpdateManifestLogic.BaseRelease directBad = new UpdateManifestLogic.BaseRelease("not-a-sha", "2026-12-25", "hi", "你好");
        check(directBad.rev.isEmpty() && !directBad.isValid(), "direct BaseRelease clears invalid rev");

        /* Untrusted apkUrl & releaseUrl safely cleared to "" */
        String untrustedJson = "{\n"
            + "  \"schemaVersion\": 1,\n"
            + "  \"packages\": {\n"
            + "    \"evil_apk\": {\n"
            + "      \"versionCode\": 10,\n"
            + "      \"versionName\": \"1.0\",\n"
            + "      \"sha256\": \"" + VALID_SHA + "\",\n"
            + "      \"sizeBytes\": 1024,\n"
            + "      \"apkUrl\": \"https://evil.example.com/oronix.apk\",\n"
            + "      \"releaseUrl\": \"https://raw.githubusercontent.com/qrzbing/oronix/master/README.md\"\n"
            + "    },\n"
            + "    \"bad_sha\": {\n"
            + "      \"versionCode\": 11,\n"
            + "      \"sha256\": \"not-hex\",\n"
            + "      \"sizeBytes\": 1024,\n"
            + "      \"apkUrl\": \"" + VALID_APK + "\"\n"
            + "    },\n"
            + "    \"zero_size\": {\n"
            + "      \"versionCode\": 12,\n"
            + "      \"sha256\": \"" + VALID_SHA + "\",\n"
            + "      \"sizeBytes\": 0,\n"
            + "      \"apkUrl\": \"" + VALID_APK + "\"\n"
            + "    },\n"
            + "    \"oversized_apk\": {\n"
            + "      \"versionCode\": 13,\n"
            + "      \"sha256\": \"" + VALID_SHA + "\",\n"
            + "      \"sizeBytes\": " + (UpdateManifestLogic.MAX_APK_BYTES + 1L) + ",\n"
            + "      \"apkUrl\": \"" + VALID_APK + "\"\n"
            + "    },\n"
            + "    \"max_size_ok\": {\n"
            + "      \"versionCode\": 14,\n"
            + "      \"sha256\": \"" + VALID_SHA + "\",\n"
            + "      \"sizeBytes\": " + UpdateManifestLogic.MAX_APK_BYTES + ",\n"
            + "      \"apkUrl\": \"" + VALID_APK + "\"\n"
            + "    },\n"
            + "    \"zero_vercode\": {\n"
            + "      \"versionCode\": 0,\n"
            + "      \"sha256\": \"" + VALID_SHA + "\",\n"
            + "      \"sizeBytes\": 1024,\n"
            + "      \"apkUrl\": \"" + VALID_APK + "\"\n"
            + "    }\n"
            + "  }\n"
            + "}";
        UpdateManifestLogic.UpdateManifest m = UpdateManifestLogic.UpdateManifest.parse(untrustedJson);
        UpdateManifestLogic.PackageRelease evil = m.packageRelease("evil_apk");
        check(evil.apkUrl.isEmpty() && evil.releaseUrl.isEmpty() && !evil.isValidDirectDownload(),
            "untrusted apkUrl and raw releaseUrl cleared to empty");
        UpdateManifestLogic.PackageRelease badSha = m.packageRelease("bad_sha");
        check(badSha.sha256.isEmpty() && !badSha.isValidDirectDownload(),
            "invalid sha256 cleared and direct download disabled");
        check(!m.packageRelease("zero_size").isValidDirectDownload(), "sizeBytes == 0 fails isValidDirectDownload");
        check(!m.packageRelease("oversized_apk").isValidDirectDownload(), "sizeBytes > MAX_APK_BYTES fails isValidDirectDownload");
        check(m.packageRelease("max_size_ok").isValidDirectDownload(), "sizeBytes == MAX_APK_BYTES passes isValidDirectDownload");
        check(!m.packageRelease("zero_vercode").isValidDirectDownload(), "versionCode == 0 fails isValidDirectDownload");

        /* Direct constructor null/negative clamping */
        UpdateManifestLogic.UpdateManifest emptyM = new UpdateManifestLogic.UpdateManifest(
            1, null, directBad, Collections.emptyMap());
        check(emptyM.base == null && emptyM.generatedAt.isEmpty() && emptyM.packages.isEmpty(),
            "UpdateManifest constructor strips invalid base and null fields");
    }

    private static void testStrictSchemaAndMalformedRejection() {
        String[][] badCases = {
            { null, "null input" },
            { "", "empty string" },
            { "   \t\n ", "blank whitespace" },
            { "[]", "array root" },
            { "\"hello\"", "string root" },
            { "{", "truncated object" },
            { "{\"schemaVersion\": 1", "missing closing brace" },
            { "{\"schemaVersion\": 1} trailing", "trailing garbage" },
            { "{}", "missing schemaVersion" },
            { "{\"schemaVersion\": 0}", "schemaVersion 0" },
            { "{\"schemaVersion\": 2}", "schemaVersion 2" },
            { "{\"schemaVersion\": -1}", "negative schemaVersion" },
            { "{\"schemaVersion\": 1.5}", "float schemaVersion" },
            { "{\"schemaVersion\": \"1\"}", "string schemaVersion" },
            { "{\"schemaVersion\": true}", "boolean schemaVersion" },
            { "{\"schemaVersion\": 1, \"packages\": { \"a\": } }", "malformed nested value" }
        };
        for (String[] tc : badCases) {
            expectIllegalArg(tc[0], tc[1]);
        }

        /* Manifest exceeding MAX_MANIFEST_BYTES rejected */
        StringBuilder huge = new StringBuilder(UpdateManifestLogic.MAX_MANIFEST_BYTES + 128);
        huge.append("{\"schemaVersion\":1,\"generatedAt\":\"");
        while (huge.length() <= UpdateManifestLogic.MAX_MANIFEST_BYTES + 16) huge.append('a');
        huge.append("\"}");
        expectIllegalArg(huge.toString(), "manifest exceeding MAX_MANIFEST_BYTES");
    }
}
