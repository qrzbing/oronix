package today.honkai.oronix.gpu;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import today.honkai.oronix.I18n;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.NixCommonLogic;

/** Pure-JVM unit tests for slimmed TurnipLogic (drivers.json catalog, deviceRules, Host ELF/ZIP, Guest Flake). */
public final class TurnipLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static final String SHA_H_STD_NEW = "ea351ea7b15f25b289879c8d8ae07518ce51b7769a09a7892c75516dd553dcff";
    private static final String SHA_G_STD_NEW = "0f11f161a70c1d6bb7749253da519d470d07384dff0ad40448b94c3368bba228";
    private static final String SHA_H_A8_NEW  = "89a0df3a882527048353cece1fde3afccb7a9105458bd28dfaed1e541545fdb0";
    private static final String SHA_G_A8_NEW  = "1b08d5384e6b3c2f2a48812a9821ebe4dc5e37cca4eef8de8f7c744e1edfd90f";
    private static final String SHA_H_AIO_NEW = "d1cddc2fb6cbc51f560737cc636916a50daf7e48d5fae6300947e6c2b3cd6812";
    private static final String SHA_G_AIO_NEW = "56d20ec10fbad158ff5633d977f4c672ade3e98cf5de437b18ef53af9276bc7e";
    private static final String SHA_H_8G2_NEW = "645593a137e0571686db7b6e20c2db74137adf06f4a008263f279dadc85362e8";
    private static final String SHA_G_8G2_NEW = "5932c2926f698e0c9d9b4c2c4dc20f6ba50e608dd8da7f43cd11b43bd1b23b38";
    private static final String SHA_H_710_NEW = "1a08f9759cff09e26576a76d881f802bb4ff6a8cfe07eb9457fdf170faf1b12b";
    private static final String SHA_G_710_NEW = "8e068ba56da50ff0f558f96ce78c2e4dae9b85fdad9c2aac21f914a4adeda670";
    private static final String SHA_H_STD_OLD = "8aee6d4d19b141518109eba4fe6319d6330e968ba8ac58aa90dc7802721c857f";

    /** Realistic fixture matching oronix-packages/drivers/drivers.json exact schema v1. */
    private static final String SAMPLE_DRIVERS_JSON =
        "{\n"
        + "  \"schemaVersion\": 1,\n"
        + "  \"upstreamRepo\": \"The412Banner/Banners-Turnip\",\n"
        + "  \"generatedAt\": \"2026-12-23T01:30:03Z\",\n"
        + "  \"variants\": {\n"
        + "    \"Standard\": {\n"
        + "      \"slug\": \"standard\",\n"
        + "      \"flakeAttr\": \"turnip-standard\",\n"
        + "      \"openglDriverAttr\": \"opengl-driver-turnip-standard\",\n"
        + "      \"description\": {\n"
        + "        \"en\": \"Adreno 6xx / 7xx (Snapdragon 8 Gen 3 & earlier)\",\n"
        + "        \"zh-CN\": \"Adreno 6xx / 7xx（骁龙 8 Gen 3 及更早）\"\n"
        + "      },\n"
        + "      \"fallbackOrder\": [\"Standard\", \"Banners-AIO\"]\n"
        + "    },\n"
        + "    \"A8xx\": {\n"
        + "      \"slug\": \"a8xx\",\n"
        + "      \"flakeAttr\": \"turnip-a8xx\",\n"
        + "      \"openglDriverAttr\": \"opengl-driver-turnip-a8xx\",\n"
        + "      \"description\": {\n"
        + "        \"en\": \"Adreno 8xx (Snapdragon 8 Elite, experimental)\",\n"
        + "        \"zh-CN\": \"Adreno 8xx（骁龙 8 Elite 等，实验性）\"\n"
        + "      },\n"
        + "      \"fallbackOrder\": [\"A8xx\", \"Banners-AIO\"]\n"
        + "    },\n"
        + "    \"Banners-AIO\": {\n"
        + "      \"slug\": \"banners-aio\",\n"
        + "      \"flakeAttr\": \"turnip-banners-aio\",\n"
        + "      \"openglDriverAttr\": \"opengl-driver-turnip-banners-aio\",\n"
        + "      \"description\": {\n"
        + "        \"en\": \"All-in-One Adreno bundle\",\n"
        + "        \"zh-CN\": \"全系 Adreno 合并版\"\n"
        + "      },\n"
        + "      \"fallbackOrder\": [\"Banners-AIO\", \"Standard\"]\n"
        + "    },\n"
        + "    \"8G2-OneUI\": {\n"
        + "      \"slug\": \"8g2-oneui\",\n"
        + "      \"flakeAttr\": \"turnip-8g2-oneui\",\n"
        + "      \"openglDriverAttr\": \"opengl-driver-turnip-8g2-oneui\",\n"
        + "      \"description\": {\n"
        + "        \"en\": \"Snapdragon 8 Gen 2 One UI flicker fix\",\n"
        + "        \"zh-CN\": \"骁龙 8 Gen 2 One UI 闪烁修复\"\n"
        + "      },\n"
        + "      \"fallbackOrder\": [\"8G2-OneUI\", \"Standard\", \"Banners-AIO\"]\n"
        + "    },\n"
        + "    \"710-720-Test\": {\n"
        + "      \"slug\": \"710-720-test\",\n"
        + "      \"flakeAttr\": \"turnip-710-720-test\",\n"
        + "      \"openglDriverAttr\": \"opengl-driver-turnip-710-720-test\",\n"
        + "      \"description\": {\n"
        + "        \"en\": \"Adreno 710 / 720 / 722 (experimental)\",\n"
        + "        \"zh-CN\": \"Adreno 710 / 720 / 722（实验性）\"\n"
        + "      },\n"
        + "      \"fallbackOrder\": [\"710-720-Test\", \"Standard\"]\n"
        + "    }\n"
        + "  },\n"
        + "  \"deviceRules\": {\n"
        + "    \"adrenoRegex\": \"adreno[^0-9]*([6-9][0-9]{2})\",\n"
        + "    \"nonAdrenoKeywords\": [\"mali\", \"immortalis\", \"xclipse\", \"powervr\", \"maleoon\", \"vivante\", \"swiftshader\"],\n"
        + "    \"adrenoRules\": [\n"
        + "      {\"adrenoNumbers\": [740], \"requireSamsung\": true, \"requireOneUi\": true, \"variant\": \"8G2-OneUI\"},\n"
        + "      {\"minAdreno\": 800, \"maxAdreno\": 999, \"variant\": \"A8xx\"},\n"
        + "      {\"adrenoNumbers\": [710, 720, 722], \"variant\": \"710-720-Test\"},\n"
        + "      {\"minAdreno\": 600, \"maxAdreno\": 799, \"variant\": \"Standard\"}\n"
        + "    ],\n"
        + "    \"socRules\": [\n"
        + "      {\"prefixes\": [\"SM8550\", \"QCS8550\", \"QCM8550\"], \"requireSamsung\": true, \"requireOneUi\": true, \"variant\": \"8G2-OneUI\"},\n"
        + "      {\"prefixes\": [\"SM8750\", \"SM8735\", \"SM8850\", \"SM8845\", \"QCS8750\"], \"variant\": \"A8xx\"},\n"
        + "      {\"prefixes\": [\"SM6450\", \"SM7435\", \"SM7550\", \"SM7635\", \"SM7750\"], \"variant\": \"710-720-Test\"},\n"
        + "      {\"prefixes\": [\"SM8650\", \"SM8550\", \"SM8475\", \"QCS8550\"], \"variant\": \"Standard\"}\n"
        + "    ]\n"
        + "  },\n"
        + "  \"latest\": {\n"
        + "    \"Standard\": {\n"
        + "      \"tag\": \"v27.0.0-20261223-r2\", \"date\": \"2026-12-23\", \"slug\": \"standard\",\n"
        + "      \"flakeAttr\": \"turnip-standard\", \"openglDriverAttr\": \"opengl-driver-turnip-standard\",\n"
        + "      \"host\": {\"name\": \"Turnip-v27.0.0-20261223-r2.zip\", \"url\": \"https://github.com/The412Banner/Banners-Turnip/releases/download/v27.0.0-20261223-r2/Turnip-v27.0.0-20261223-r2.zip\", \"sha256\": \"" + SHA_H_STD_NEW + "\", \"size\": 2642456, \"tag\": \"v27.0.0-20261223-r2\", \"date\": \"2026-12-23\"},\n"
        + "      \"guest\": {\"name\": \"Turnip-v27.0.0-20261223-r2-Linux.zip\", \"url\": \"https://github.com/The412Banner/Banners-Turnip/releases/download/v27.0.0-20261223-r2/Turnip-v27.0.0-20261223-r2-Linux.zip\", \"sha256\": \"" + SHA_G_STD_NEW + "\", \"size\": 3220971, \"tag\": \"v27.0.0-20261223-r2\", \"date\": \"2026-12-23\"}\n"
        + "    },\n"
        + "    \"A8xx\": {\n"
        + "      \"tag\": \"v27.0.0-20261223-r2\", \"date\": \"2026-12-23\", \"slug\": \"a8xx\",\n"
        + "      \"flakeAttr\": \"turnip-a8xx\", \"openglDriverAttr\": \"opengl-driver-turnip-a8xx\",\n"
        + "      \"host\": {\"name\": \"Turnip-v27.0.0-20261223-r2-A8xx.zip\", \"url\": \"https://github.com/The412Banner/Banners-Turnip/releases/download/v27.0.0-20261223-r2/Turnip-v27.0.0-20261223-r2-A8xx.zip\", \"sha256\": \"" + SHA_H_A8_NEW + "\", \"size\": 2699943, \"tag\": \"v27.0.0-20261223-r2\", \"date\": \"2026-12-23\"},\n"
        + "      \"guest\": {\"name\": \"Turnip-v27.0.0-20261223-r2-A8xx-Linux.zip\", \"url\": \"https://github.com/The412Banner/Banners-Turnip/releases/download/v27.0.0-20261223-r2/Turnip-v27.0.0-20261223-r2-A8xx-Linux.zip\", \"sha256\": \"" + SHA_G_A8_NEW + "\", \"size\": 3308144, \"tag\": \"v27.0.0-20261223-r2\", \"date\": \"2026-12-23\"}\n"
        + "    },\n"
        + "    \"Banners-AIO\": {\n"
        + "      \"tag\": \"v27.0.0-20261223-r2\", \"date\": \"2026-12-23\", \"slug\": \"banners-aio\",\n"
        + "      \"flakeAttr\": \"turnip-banners-aio\", \"openglDriverAttr\": \"opengl-driver-turnip-banners-aio\",\n"
        + "      \"host\": {\"name\": \"Turnip-v27.0.0-20261223-r2-Banners-AIO.zip\", \"url\": \"https://github.com/The412Banner/Banners-Turnip/releases/download/v27.0.0-20261223-r2/Turnip-v27.0.0-20261223-r2-Banners-AIO.zip\", \"sha256\": \"" + SHA_H_AIO_NEW + "\", \"size\": 2713372, \"tag\": \"v27.0.0-20261223-r2\", \"date\": \"2026-12-23\"},\n"
        + "      \"guest\": {\"name\": \"Turnip-v27.0.0-20261223-r2-Banners-AIO-Linux.zip\", \"url\": \"https://github.com/The412Banner/Banners-Turnip/releases/download/v27.0.0-20261223-r2/Turnip-v27.0.0-20261223-r2-Banners-AIO-Linux.zip\", \"sha256\": \"" + SHA_G_AIO_NEW + "\", \"size\": 3325061, \"tag\": \"v27.0.0-20261223-r2\", \"date\": \"2026-12-23\"}\n"
        + "    },\n"
        + "    \"8G2-OneUI\": {\n"
        + "      \"tag\": \"v27.0.0-20261223-r2\", \"date\": \"2026-12-23\", \"slug\": \"8g2-oneui\",\n"
        + "      \"flakeAttr\": \"turnip-8g2-oneui\", \"openglDriverAttr\": \"opengl-driver-turnip-8g2-oneui\",\n"
        + "      \"host\": {\"name\": \"Turnip-v27.0.0-20261223-r2-8G2-OneUI.zip\", \"url\": \"https://github.com/The412Banner/Banners-Turnip/releases/download/v27.0.0-20261223-r2/Turnip-v27.0.0-20261223-r2-8G2-OneUI.zip\", \"sha256\": \"" + SHA_H_8G2_NEW + "\", \"size\": 2642585, \"tag\": \"v27.0.0-20261223-r2\", \"date\": \"2026-12-23\"},\n"
        + "      \"guest\": {\"name\": \"Turnip-v27.0.0-20261223-r2-8G2-OneUI-Linux.zip\", \"url\": \"https://github.com/The412Banner/Banners-Turnip/releases/download/v27.0.0-20261223-r2/Turnip-v27.0.0-20261223-r2-8G2-OneUI-Linux.zip\", \"sha256\": \"" + SHA_G_8G2_NEW + "\", \"size\": 3221100, \"tag\": \"v27.0.0-20261223-r2\", \"date\": \"2026-12-23\"}\n"
        + "    },\n"
        + "    \"710-720-Test\": {\n"
        + "      \"tag\": \"v27.0.0-20261223-r2\", \"date\": \"2026-12-23\", \"slug\": \"710-720-test\",\n"
        + "      \"flakeAttr\": \"turnip-710-720-test\", \"openglDriverAttr\": \"opengl-driver-turnip-710-720-test\",\n"
        + "      \"host\": {\"name\": \"Turnip-v27.0.0-20261223-r2-710-720-Test.zip\", \"url\": \"https://github.com/The412Banner/Banners-Turnip/releases/download/v27.0.0-20261223-r2/Turnip-v27.0.0-20261223-r2-710-720-Test.zip\", \"sha256\": \"" + SHA_H_710_NEW + "\", \"size\": 2642446, \"tag\": \"v27.0.0-20261223-r2\", \"date\": \"2026-12-23\"},\n"
        + "      \"guest\": {\"name\": \"Turnip-v27.0.0-20261223-r2-710-720-Test-Linux.zip\", \"url\": \"https://github.com/The412Banner/Banners-Turnip/releases/download/v27.0.0-20261223-r2/Turnip-v27.0.0-20261223-r2-710-720-Test-Linux.zip\", \"sha256\": \"" + SHA_G_710_NEW + "\", \"size\": 3221189, \"tag\": \"v27.0.0-20261223-r2\", \"date\": \"2026-12-23\"}\n"
        + "    }\n"
        + "  },\n"
        + "  \"releases\": [\n"
        + "    {\n"
        + "      \"tag\": \"v27.0.0-20261223-r2\", \"date\": \"2026-12-23\",\n"
        + "      \"host\": [\n"
        + "        {\"variant\": \"Standard\", \"slug\": \"standard\", \"name\": \"Turnip-v27.0.0-20261223-r2.zip\", \"url\": \"https://github.com/The412Banner/Banners-Turnip/releases/download/v27.0.0-20261223-r2/Turnip-v27.0.0-20261223-r2.zip\", \"sha256\": \"" + SHA_H_STD_NEW + "\", \"size\": 2642456},\n"
        + "        {\"variant\": \"A8xx\", \"slug\": \"a8xx\", \"name\": \"Turnip-v27.0.0-20261223-r2-A8xx.zip\", \"url\": \"https://github.com/The412Banner/Banners-Turnip/releases/download/v27.0.0-20261223-r2/Turnip-v27.0.0-20261223-r2-A8xx.zip\", \"sha256\": \"" + SHA_H_A8_NEW + "\", \"size\": 2699943}\n"
        + "      ],\n"
        + "      \"guest\": [\n"
        + "        {\"variant\": \"Standard\", \"slug\": \"standard\", \"name\": \"Turnip-v27.0.0-20261223-r2-Linux.zip\", \"url\": \"https://github.com/The412Banner/Banners-Turnip/releases/download/v27.0.0-20261223-r2/Turnip-v27.0.0-20261223-r2-Linux.zip\", \"sha256\": \"" + SHA_G_STD_NEW + "\", \"size\": 3220971, \"flakeAttr\": \"turnip-standard\", \"openglDriverAttr\": \"opengl-driver-turnip-standard\"}\n"
        + "      ]\n"
        + "    },\n"
        + "    {\n"
        + "      \"tag\": \"v27.0.0-20261223\", \"date\": \"2026-12-23\", \"prerelease\": true,\n"
        + "      \"host\": [\n"
        + "        {\"variant\": \"Standard\", \"slug\": \"standard\", \"name\": \"Turnip-v27.0.0-20261223.zip\", \"url\": \"https://github.com/The412Banner/Banners-Turnip/releases/download/v27.0.0-20261223/Turnip-v27.0.0-20261223.zip\", \"sha256\": \"" + SHA_H_STD_OLD + "\", \"size\": 2642457}\n"
        + "      ],\n"
        + "      \"guest\": []\n"
        + "    }\n"
        + "  ]\n"
        + "}\n";

    public static void main(String[] args) throws Exception {
        File i18nDir = new File("build/i18n-assets/i18n");
        if (i18nDir.isDirectory()) {
            I18n.initFromDirectory(i18nDir, I18n.TAG_EN, Locale.US);
        }

        testOronixTurnipIcdDetection();
        testGpuBadgeClassifierMatrix();
        testGlobalGpuClassifierAndLabels();
        testGpuBadgeRoutingAndActionNeeded();
        testHostFileNameZipAndElfValidation();
        testParseDriversCatalog();
        testJsonDrivenDeviceRulesAndFallback();
        testFlakeCommandsAndGcRootParsing();
        testLocalGuestHelpersAndRepackCommands();
        testGuestCatalogHistoryAndUpdates();
        testGuestVariantOrderingAndMismatchGuard();
        testPlanOneTapGpu();
        testPlanOneTapGpuGlobalDefault();

        System.out.println("TurnipLogicTest: " + passed + " checks passed");
    }

    private static void testOronixTurnipIcdDetection() {
        String mesaPath = "/nix/store/aaa111-mesa-25.0.0/share/vulkan/icd.d/freedreno_icd.aarch64.json";
        String mesaJson = "{\"file_format_version\":\"1.0.0\",\"ICD\":{\"library_path\":\"/nix/store/aaa111-mesa-25.0.0/lib/libvulkan_freedreno.so\",\"api_version\":\"1.4.300\"}}";
        check(!TurnipLogic.isOronixTurnipIcd(false, mesaPath, mesaJson),
            "rejects upstream pkgs.mesa DRM-only freedreno ICD");

        String oronixPath = "/nix/store/bbb222-turnip-oronix-standard-v27.0.0/share/vulkan/icd.d/freedreno_icd.aarch64.json";
        String flakeGlPath = "/nix/store/ccc333-oronix-opengl-driver-turnip-standard-v27.0.0/share/vulkan/icd.d/freedreno_icd.aarch64.json";
        String oronixJson = "{\"file_format_version\":\"1.0.0\",\"ICD\":{\"library_path\":\"/nix/store/bbb222-turnip-oronix-standard-v27.0.0/lib/libvulkan_freedreno.so\",\"api_version\":\"1.4.370\"}}";
        check(TurnipLogic.isOronixTurnipIcd(true, mesaPath, mesaJson), "accepts when .oronix-turnip marker exists");
        check(TurnipLogic.isOronixTurnipIcd(false, oronixPath, ""), "accepts resolved path containing -turnip-oronix-");
        check(TurnipLogic.isOronixTurnipIcd(false, flakeGlPath, ""), "accepts resolved path containing -oronix-opengl-driver-turnip-");
        check(TurnipLogic.isOronixTurnipIcd(false, "/run/opengl-driver/share/vulkan/icd.d/freedreno_icd.aarch64.json", oronixJson),
            "accepts JSON library_path containing -turnip-oronix-");
        check(!TurnipLogic.isOronixTurnipIcd(false, null, null), "rejects null path and null json");
        check(!TurnipLogic.isOronixTurnipIcd(false, "/run/opengl-driver/icd.json", "{not json"), "rejects malformed json");

        /* Multi-vendor selectOronixGuestIcd (F6: never match buildEnv parent dir, match per-file package token only) */
        TurnipLogic.IcdCandidate stockMesaFreedreno = new TurnipLogic.IcdCandidate(
            "freedreno_icd.aarch64.json",
            "/run/opengl-driver/share/vulkan/icd.d/freedreno_icd.aarch64.json",
            "/nix/store/aaa111-mesa-26.0.0/share/vulkan/icd.d/freedreno_icd.aarch64.json",
            mesaJson);
        TurnipLogic.IcdCandidate panvkCandidate = new TurnipLogic.IcdCandidate(
            "panfrost_icd.aarch64.json",
            "/run/opengl-driver/share/vulkan/icd.d/panfrost_icd.aarch64.json",
            "/nix/store/ddd444-panvk-oronix-universal-panvk-kbase-v26.3.1/share/vulkan/icd.d/panfrost_icd.aarch64.json",
            "{\"ICD\":{\"library_path\":\"/nix/store/ddd444-panvk-oronix-universal-panvk-kbase-v26.3.1/lib/libvulkan_panfrost.so\"}}");
        TurnipLogic.IcdCandidate lvpCandidate = new TurnipLogic.IcdCandidate(
            "lvp_icd.aarch64.json",
            "/run/opengl-driver/share/vulkan/icd.d/lvp_icd.aarch64.json",
            "/nix/store/ddd444-panvk-oronix-universal/share/vulkan/icd.d/lvp_icd.aarch64.json",
            "");
        TurnipLogic.ResolvedGuestIcd pickedPanvk = TurnipLogic.selectOronixGuestIcd(
            Arrays.asList(stockMesaFreedreno, panvkCandidate, lvpCandidate), "", false);
        check(pickedPanvk != null
            && "/run/opengl-driver/share/vulkan/icd.d/panfrost_icd.aarch64.json".equals(pickedPanvk.guestPath)
            && TurnipLogic.FAMILY_PANVK.equals(pickedPanvk.family),
            "F6: selects panfrost_icd from -panvk-oronix- target and ignores stock Mesa freedreno_icd");

        TurnipLogic.IcdCandidate buildEnvOnlyMesa = new TurnipLogic.IcdCandidate(
            "freedreno_icd.aarch64.json",
            "/run/opengl-driver/share/vulkan/icd.d/freedreno_icd.aarch64.json",
            "/nix/store/ccc333-oronix-opengl-driver-panvk-universal/share/vulkan/icd.d/freedreno_icd.aarch64.json",
            mesaJson);
        check(TurnipLogic.selectOronixGuestIcd(Collections.singletonList(buildEnvOnlyMesa), "", false) == null,
            "F6: never treats outer -oronix-opengl-driver-* buildEnv path as Oronix ICD match");

        TurnipLogic.ResolvedGuestIcd byMarker = TurnipLogic.selectOronixGuestIcd(
            Arrays.asList(stockMesaFreedreno, panvkCandidate), "panfrost_icd.aarch64.json\n", false);
        check(byMarker != null && byMarker.guestPath.endsWith("panfrost_icd.aarch64.json")
            && TurnipLogic.FAMILY_PANVK.equals(byMarker.family), "Rule 1: .oronix-gpu-driver marker wins");
        check(TurnipLogic.selectOronixGuestIcd(Collections.singletonList(lvpCandidate), "lvp_icd.aarch64.json", false) == null,
            "Rule 1: rejects lvp software ICD even if named in marker");
        check(TurnipLogic.selectOronixGuestIcd(Collections.singletonList(stockMesaFreedreno), "../evil.json", false) == null,
            "Rule 1: rejects traversal in marker");

        TurnipLogic.ResolvedGuestIcd byLegacy = TurnipLogic.selectOronixGuestIcd(
            Collections.singletonList(stockMesaFreedreno), "", true);
        check(byLegacy != null && byLegacy.guestPath.endsWith("freedreno_icd.aarch64.json")
            && TurnipLogic.FAMILY_TURNIP.equals(byLegacy.family), "Rule 3: legacy .oronix-turnip marker compat");
    }

    private static void testGpuBadgeClassifierMatrix() {
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.MISSING, TurnipLogic.GuestTurnipSource.NONE, false, true)
            == TurnipLogic.GpuState.SW_SHM, "no host, no guest -> SW_SHM");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.MISSING, TurnipLogic.GuestTurnipSource.FLAKE_TURNIP, true, true)
            == TurnipLogic.GpuState.MISSING_HOST, "missing host + flake guest -> MISSING_HOST");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.MISSING, TurnipLogic.GuestTurnipSource.CUSTOM_ICD, false, true)
            == TurnipLogic.GpuState.MISSING_HOST, "missing host + custom icd -> MISSING_HOST");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.BLOCKED, TurnipLogic.GuestTurnipSource.FLAKE_TURNIP, true, true)
            == TurnipLogic.GpuState.HOST_FAILED, "blocked host -> HOST_FAILED");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.RUNTIME_FAILED, TurnipLogic.GuestTurnipSource.FLAKE_TURNIP, true, true)
            == TurnipLogic.GpuState.HOST_FAILED, "runtime failed host -> HOST_FAILED");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.READY_IDLE, TurnipLogic.GuestTurnipSource.NONE, false, true)
            == TurnipLogic.GpuState.MISSING_GUEST, "ready host + no guest -> MISSING_GUEST");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.ACTIVE_DMABUF, TurnipLogic.GuestTurnipSource.NONE, false, true)
            == TurnipLogic.GpuState.MISSING_GUEST, "active host + no guest -> MISSING_GUEST");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.READY_IDLE, TurnipLogic.GuestTurnipSource.FLAKE_TURNIP, true, true)
            == TurnipLogic.GpuState.TURNIP_ZINK, "ready host + flake guest + zink -> TURNIP_ZINK");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.ACTIVE_DMABUF, TurnipLogic.GuestTurnipSource.CUSTOM_ICD, false, true)
            == TurnipLogic.GpuState.TURNIP_ZINK, "active host + custom icd + zink -> TURNIP_ZINK");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.ACTIVE_DMABUF, TurnipLogic.GuestTurnipSource.FLAKE_TURNIP, true, false)
            == TurnipLogic.GpuState.TURNIP_VULKAN, "active host + flake guest + no zink -> TURNIP_VULKAN");
    }

    private static void testGlobalGpuClassifierAndLabels() {
        check(TurnipLogic.classifyGlobalGpu(TurnipLogic.HostGpuState.MISSING, false, false, true)
            == TurnipLogic.GpuState.SW_SHM, "global: neither installed -> SW_SHM");
        check(TurnipLogic.classifyGlobalGpu(TurnipLogic.HostGpuState.MISSING, false, true, true)
            == TurnipLogic.GpuState.MISSING_HOST, "global: guest only -> MISSING_HOST");
        check(TurnipLogic.classifyGlobalGpu(TurnipLogic.HostGpuState.READY_IDLE, false, false, true)
            == TurnipLogic.GpuState.MISSING_GUEST, "global: host only -> MISSING_GUEST");
        check(TurnipLogic.classifyGlobalGpu(TurnipLogic.HostGpuState.READY_IDLE, false, true, true)
            == TurnipLogic.GpuState.TURNIP_ZINK, "global: host + instance guest + zink -> TURNIP_ZINK");
        check(TurnipLogic.classifyGlobalGpu(TurnipLogic.HostGpuState.READY_IDLE, true, false, false)
            == TurnipLogic.GpuState.TURNIP_VULKAN, "global: host + global custom icd + no zink -> TURNIP_VULKAN");
        check(TurnipLogic.classifyGlobalGpu(TurnipLogic.HostGpuState.BLOCKED, false, true, true)
            == TurnipLogic.GpuState.HOST_FAILED, "global: blocked host -> HOST_FAILED");

        I18n.setLanguage("en", Locale.US);
        check("Turnip + Zink".equals(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.TURNIP_ZINK)), "en TURNIP_ZINK");
        check("Turnip".equals(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.TURNIP_VULKAN)), "en TURNIP_VULKAN");
        check("wl_shm".equals(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.SW_SHM)), "en SW_SHM");
        check(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.MISSING_HOST).contains("wl_shm"), "en missing host");
        check(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.MISSING_GUEST).contains("wl_shm"), "en missing guest");
        check(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.HOST_FAILED).contains("wl_shm"), "en host failed");
        check("Turnip UBWC".equals(TurnipLogic.globalGpuBannerLabel(TurnipLogic.GpuState.TURNIP_ZINK, true, "Turnip UBWC")),
            "active dmabuf banner uses UBWC detail");
        check("PanVK + Zink".equals(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.TURNIP_ZINK, TurnipLogic.FAMILY_PANVK)),
            "PanVK + Zink badge");
        check("PanVK".equals(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.TURNIP_VULKAN, TurnipLogic.FAMILY_PANVK)),
            "PanVK Vulkan-only badge");
        check("Vulkan".equals(TurnipLogic.globalGpuBannerLabel(
            TurnipLogic.GpuState.TURNIP_ZINK, true, "Vulkan", TurnipLogic.FAMILY_PANVK)),
            "active System Vulkan banner uses short label");
        check(TurnipLogic.globalGpuBannerLabel(TurnipLogic.GpuState.MISSING_GUEST, true, "Turnip UBWC").contains("wl_shm"),
            "active dmabuf without guest still shows missing guest");

        /* hostGpuBackendName bit 4..6 decoding */
        check("".equals(TurnipLogic.hostGpuBackendName(0)), "unavailable -> empty backend");
        check("Turnip".equals(TurnipLogic.hostGpuBackendName(1)), "legacy avail&&mode=0 -> Turnip");
        check("Turnip".equals(TurnipLogic.hostGpuBackendName(1 | (TurnipLogic.WLGPU_MODE_TURNIP << 4))), "mode=1 -> Turnip");
        check("PanVK".equals(TurnipLogic.hostGpuBackendName(1 | (TurnipLogic.WLGPU_MODE_PANVK << 4))), "mode=2 -> PanVK");
        check("Vulkan".equals(TurnipLogic.hostGpuBackendName(1 | (TurnipLogic.WLGPU_MODE_SYSVK << 4) | 128)), "mode=3 -> Vulkan");
        check("Venus".equals(TurnipLogic.hostGpuBackendName(1 | (TurnipLogic.WLGPU_MODE_EXT_AHB << 4))), "mode=4 -> Venus");
        check("ICD".equals(TurnipLogic.hostGpuBackendName(1 | (TurnipLogic.WLGPU_MODE_ICD_EXT << 4))), "mode=5 -> ICD");

        I18n.setLanguage("zh-CN", Locale.SIMPLIFIED_CHINESE);
        check("wl_shm · 缺 Host".equals(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.MISSING_HOST)), "zh missing host");
        check("wl_shm · 缺 Guest".equals(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.MISSING_GUEST)), "zh missing guest");
        check("wl_shm · 驱动异常".equals(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.HOST_FAILED)), "zh host failed");
        I18n.setLanguage("en", Locale.US);
    }

    private static void testGpuBadgeRoutingAndActionNeeded() {
        check(TurnipLogic.GpuState.values().length == 6, "GpuState enum has 6 states");

        /* gpuBadgeClickTarget: all 6 states + null */
        check(TurnipLogic.gpuBadgeClickTarget(null) == TurnipLogic.GpuBadgeTarget.HOST_DRIVER,
            "null -> HOST_DRIVER");
        check(TurnipLogic.gpuBadgeClickTarget(TurnipLogic.GpuState.MISSING_HOST) == TurnipLogic.GpuBadgeTarget.HOST_DRIVER,
            "MISSING_HOST -> HOST_DRIVER");
        check(TurnipLogic.gpuBadgeClickTarget(TurnipLogic.GpuState.HOST_FAILED) == TurnipLogic.GpuBadgeTarget.HOST_DRIVER,
            "HOST_FAILED -> HOST_DRIVER");
        check(TurnipLogic.gpuBadgeClickTarget(TurnipLogic.GpuState.SW_SHM) == TurnipLogic.GpuBadgeTarget.HOST_DRIVER,
            "SW_SHM -> HOST_DRIVER");
        check(TurnipLogic.gpuBadgeClickTarget(TurnipLogic.GpuState.MISSING_GUEST) == TurnipLogic.GpuBadgeTarget.GUEST_DRIVER,
            "MISSING_GUEST -> GUEST_DRIVER");
        check(TurnipLogic.gpuBadgeClickTarget(TurnipLogic.GpuState.TURNIP_ZINK) == TurnipLogic.GpuBadgeTarget.GUEST_DRIVER,
            "TURNIP_ZINK -> GUEST_DRIVER");
        check(TurnipLogic.gpuBadgeClickTarget(TurnipLogic.GpuState.TURNIP_VULKAN) == TurnipLogic.GpuBadgeTarget.GUEST_DRIVER,
            "TURNIP_VULKAN -> GUEST_DRIVER");

        /* isGpuStateActionNeeded: all 6 states + null */
        check(!TurnipLogic.isGpuStateActionNeeded(null), "null -> action not needed");
        check(TurnipLogic.isGpuStateActionNeeded(TurnipLogic.GpuState.MISSING_GUEST),
            "MISSING_GUEST -> action needed");
        check(TurnipLogic.isGpuStateActionNeeded(TurnipLogic.GpuState.MISSING_HOST),
            "MISSING_HOST -> action needed");
        check(TurnipLogic.isGpuStateActionNeeded(TurnipLogic.GpuState.HOST_FAILED),
            "HOST_FAILED -> action needed");
        check(TurnipLogic.isGpuStateActionNeeded(TurnipLogic.GpuState.SW_SHM),
            "SW_SHM -> action needed");
        check(!TurnipLogic.isGpuStateActionNeeded(TurnipLogic.GpuState.TURNIP_ZINK),
            "TURNIP_ZINK -> action not needed");
        check(!TurnipLogic.isGpuStateActionNeeded(TurnipLogic.GpuState.TURNIP_VULKAN),
            "TURNIP_VULKAN -> action not needed");
    }

    private static void testHostFileNameZipAndElfValidation() {
        String sha = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789";
        String fn = TurnipLogic.hostTurnipFileName(sha);
        check("libvulkan_freedreno-abcdef01.so".equals(fn), "content-hashed host turnip filename");
        check(TurnipLogic.isSafeHostTurnipFileName(fn), "accepts valid hashed filename");
        check(TurnipLogic.isSafeHostTurnipFileName("libvulkan_freedreno.so"), "accepts legacy filename");
        check(!TurnipLogic.isSafeHostTurnipFileName("../libvulkan_freedreno.so"), "rejects traversal");
        check(!TurnipLogic.isSafeHostTurnipFileName("libvulkan_freedreno-ABCDEF01.so"), "rejects uppercase hex");
        check(!TurnipLogic.isSafeHostTurnipFileName("other.so"), "rejects arbitrary filename");
        check("libvulkan_freedreno.so".equals(TurnipLogic.hostTurnipFileName("bad")), "invalid sha falls back");
        String panFn = TurnipLogic.hostDriverFileName(TurnipLogic.FAMILY_PANVK, sha);
        check("libvulkan_panfrost-abcdef01.so".equals(panFn), "content-hashed host panvk filename");
        check(TurnipLogic.isSafeHostDriverFileName(panFn), "accepts valid hashed panfrost filename");
        check(TurnipLogic.isSafeHostDriverFileName("libvulkan_panfrost.so"), "accepts legacy panfrost filename");
        check(TurnipLogic.FAMILY_PANVK.equals(TurnipLogic.inferFamilyFromFileName("libvulkan_panfrost-abcdef01.so")),
            "infers panvk family from filename");
        check(TurnipLogic.FAMILY_TURNIP.equals(TurnipLogic.inferFamilyFromFileName("libvulkan_freedreno-abcdef01.so")),
            "infers turnip family from filename");

        /* ZIP entry selection */
        check("vulkan.ad07xx.so".equals(TurnipLogic.chooseTurnipZipEntry(
            Arrays.asList("meta.json", "vulkan.ad07xx.so", "other.so"), "vulkan.ad07xx.so")), "prefers meta.json libraryName");
        check("libvulkan_freedreno.so".equals(TurnipLogic.chooseTurnipZipEntry(
            Arrays.asList("meta.json", "freedreno_icd.aarch64.json", "libvulkan_freedreno.so"), "")), "picks freedreno so");
        check("libvulkan_panfrost.so".equals(TurnipLogic.chooseTurnipZipEntry(
            Arrays.asList("meta.json", "panfrost_icd.aarch64.json", "libvulkan_panfrost.so"), "")), "picks panfrost so");
        check(TurnipLogic.chooseTurnipZipEntry(Arrays.asList("../libvulkan_freedreno.so", "meta.json"), "") == null,
            "rejects zip traversal");
        check(TurnipLogic.chooseTurnipZipEntry(Arrays.asList("a.so", "b.so"), "") == null,
            "rejects ambiguous non-vulkan so pair");

        /* Host Android Bionic ELF validation with dynamic page-size PT_LOAD alignment (D6) */
        byte[] glibcElf = makeSyntheticHostElf(4096L, "libc.so.6", "HMI");
        check(TurnipLogic.validateHostTurnipElf(glibcElf, glibcElf.length, 4096L) != null, "host rejects glibc .so");
        byte[] muslElf = makeSyntheticHostElf(4096L, "ld-musl-aarch64.so.1", "HMI");
        check(TurnipLogic.validateHostTurnipElf(muslElf, muslElf.length, 4096L) != null, "host rejects musl .so");

        byte[] bionicNoSym = makeSyntheticHostElf(4096L, "libc.so");
        check(TurnipLogic.validateHostTurnipElf(bionicNoSym, bionicNoSym.length, 4096L) != null,
            "host rejects bionic .so without Vulkan entry symbol");

        byte[] hostHmi4k = makeSyntheticHostElf(4096L, "libc.so", "HMI");
        check(TurnipLogic.validateHostTurnipElf(hostHmi4k, hostHmi4k.length, 4096L) == null,
            "host accepts 4KB-aligned bionic aarch64 .so on 4KB page host");
        String align16Err = TurnipLogic.validateHostTurnipElf(hostHmi4k, hostHmi4k.length, 16384L);
        check(align16Err != null && align16Err.contains("16"),
            "D6: 4KB-aligned .so fails closed on 16KB page host: " + align16Err);

        byte[] hostHmi16k = makeSyntheticHostElf(16384L, "libc.so", "HMI");
        check(TurnipLogic.validateHostTurnipElf(hostHmi16k, hostHmi16k.length, 16384L) == null,
            "D6: 16KB-aligned .so passes on 16KB page host");
        check(TurnipLogic.validateHostTurnipElf(hostHmi16k, hostHmi16k.length, 4096L) == null,
            "16KB-aligned .so also passes on 4KB page host");

        /* P2-1: vaddr % pageSize != offset % pageSize must fail closed */
        byte[] hostMisMod = makeSyntheticHostElf(16384L, "libc.so", "HMI");
        hostMisMod[64 + 8 + 1] = 0x10;  /* p_offset = 0x1000 */
        hostMisMod[64 + 16 + 1] = 0x20; /* p_vaddr = 0x2000 */
        check(TurnipLogic.validateHostTurnipElf(hostMisMod, hostMisMod.length, 16384L) != null,
            "P2-1: ELF with p_vaddr % pageSize != p_offset % pageSize fails closed");

        byte[] hostNoPhdr = new byte[192];
        hostNoPhdr[0] = 0x7f; hostNoPhdr[1] = 'E'; hostNoPhdr[2] = 'L'; hostNoPhdr[3] = 'F';
        hostNoPhdr[4] = 2; hostNoPhdr[5] = 1; hostNoPhdr[16] = 3; hostNoPhdr[18] = (byte) 183;
        byte[] npt = "libc.so\0HMI\0".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(npt, 0, hostNoPhdr, 80, npt.length);
        check(TurnipLogic.validateHostTurnipElf(hostNoPhdr, hostNoPhdr.length, 4096L) != null,
            "D6: ELF missing PT_LOAD fails closed");

        byte[] hostIcd = makeSyntheticHostElf(16384L, "libc.so", "vk_icdGetInstanceProcAddr", "libvulkan_panfrost.so");
        check(TurnipLogic.validateHostTurnipElf(hostIcd, hostIcd.length, 16384L) == null,
            "host accepts bionic aarch64 .so with vk_icdGetInstanceProcAddr");
        check(TurnipLogic.FAMILY_PANVK.equals(TurnipLogic.inferFamilyFromElf(hostIcd, hostIcd.length, "driver.so")),
            "inferFamilyFromElf detects libvulkan_panfrost.so from dynstr");

        byte[] hostX86 = hostHmi4k.clone(); hostX86[18] = 62;
        check(TurnipLogic.validateHostTurnipElf(hostX86, hostX86.length, 4096L) != null, "host rejects x86_64 .so");
        byte[] hostExec = hostHmi4k.clone(); hostExec[16] = 2;
        check(TurnipLogic.validateHostTurnipElf(hostExec, hostExec.length, 4096L) != null, "host rejects ET_EXEC");
        check(TurnipLogic.validateHostTurnipElf(new byte[]{ 'P', 'K', 3, 4 }, 4, 4096L) != null, "host rejects zip bytes");
    }

    private static byte[] makeSyntheticHostElf(long pAlign, String... dynStrings) {
        byte[] elf = new byte[256];
        elf[0] = 0x7f; elf[1] = 'E'; elf[2] = 'L'; elf[3] = 'F';
        elf[4] = 2; elf[5] = 1; /* ELFCLASS64, ELFDATA2LSB */
        elf[16] = 3; /* ET_DYN */
        elf[18] = (byte) 183; /* EM_AARCH64 */
        elf[32] = 64; /* e_phoff = 64 */
        elf[54] = 56; /* e_phentsize = 56 */
        elf[56] = 1;  /* e_phnum = 1 */
        /* PT_LOAD at offset 64 */
        elf[64] = 1; /* p_type = PT_LOAD */
        for (int i = 0; i < 8; i++) {
            elf[64 + 48 + i] = (byte) ((pAlign >>> (i * 8)) & 0xFF);
        }
        int pos = 128;
        for (String s : dynStrings) {
            byte[] b = (s + "\0").getBytes(StandardCharsets.US_ASCII);
            System.arraycopy(b, 0, elf, pos, b.length);
            pos += b.length;
        }
        return elf;
    }

    private static void testParseDriversCatalog() throws Exception {
        check(TurnipLogic.DRIVERS_MANIFEST_URL.equals(
            "https://raw.githubusercontent.com/Era-Nova/oronix-packages/master/drivers/drivers.json"),
            "DRIVERS_MANIFEST_URL points to oronix-packages raw drivers.json");

        TurnipLogic.DriverCatalog catEn = TurnipLogic.parseDriversCatalog(SAMPLE_DRIVERS_JSON, false);
        check(catEn.schemaVersion == 1, "schemaVersion == 1");
        check(TurnipLogic.TURNIP_DEFAULT_REPO.equals(catEn.upstreamRepo), "upstreamRepo parsed");
        check("2026-12-23T01:30:03Z".equals(catEn.generatedAt), "generatedAt parsed");
        check(catEn.variants.size() == 5, "all 5 variants parsed");
        check(catEn.variantDescription("Standard").contains("Adreno 6xx / 7xx")
            && catEn.variantDescription("Standard").contains("Snapdragon 8 Gen 3"), "en description parsed");
        check(catEn.findVariantBySlug("8g2-oneui") != null
            && "8G2-OneUI".equals(catEn.findVariantBySlug("8g2-oneui").name), "findVariantBySlug works");

        TurnipLogic.DriverCatalog catZh = TurnipLogic.parseDriversCatalog(SAMPLE_DRIVERS_JSON, true);
        check(catZh.variantDescription("8G2-OneUI").contains("闪烁修复"), "zh-CN description parsed");
        check(catZh.variantDescription("Banners-AIO").equals("全系 Adreno 合并版"), "zh-CN AIO description");

        check(catEn.latest.size() == 5, "latest map has 5 variants");
        TurnipLogic.VariantRelease stdLatest = catEn.latestFor("Standard");
        check(stdLatest != null && "v27.0.0-20261223-r2".equals(stdLatest.tag)
            && "opengl-driver-turnip-standard".equals(stdLatest.openglDriverAttr), "latest Standard metadata");
        check(stdLatest.host != null && SHA_H_STD_NEW.equals(stdLatest.host.sha256)
            && stdLatest.host.size == 2642456L, "latest Standard host asset");
        check(stdLatest.guest != null && SHA_G_STD_NEW.equals(stdLatest.guest.sha256)
            && stdLatest.guest.size == 3220971L, "latest Standard guest asset");

        check(catEn.releases.size() == 2, "releases array has 2 entries");
        check(!catEn.releases.get(0).prerelease && catEn.releases.get(1).prerelease, "prerelease parsed");
        check(catEn.releases.get(0).findHostAsset("A8xx") != null
            && SHA_H_A8_NEW.equals(catEn.releases.get(0).findHostAsset("A8xx").sha256), "release host asset lookup");
        check(catEn.releases.get(1).findHostAsset("Standard") != null
            && "v27.0.0-20261223".equals(catEn.releases.get(1).findHostAsset("Standard").tag), "release host inherits tag");

        check(catEn.hostVariantNames().equals(Arrays.asList("Standard", "A8xx", "Banners-AIO", "8G2-OneUI", "710-720-Test")),
            "hostVariantNames preserves catalog order");
        check(catEn.guestVariants().size() == 5, "guestVariants returns all 5 valid Flake variants");

        /* Host update detection */
        TurnipLogic.DriverAsset upd = catEn.findHostUpdate(
            TurnipLogic.TURNIP_DEFAULT_REPO, "v27.0.0-20261223", "Standard");
        check(upd != null && "v27.0.0-20261223-r2".equals(upd.tag) && SHA_H_STD_NEW.equals(upd.sha256),
            "findHostUpdate finds newer tag for same variant");
        check(catEn.findHostUpdate(TurnipLogic.TURNIP_DEFAULT_REPO, "v27.0.0-20261223-r2", "Standard") == null,
            "same tag has no update");
        check(catEn.findHostUpdate("", "v27.0.0-20261223", "Standard") == null,
            "custom local import suppresses auto update");
        check(catEn.findHostUpdate(TurnipLogic.TURNIP_DEFAULT_REPO, "v27.0.0-20261223", "UnknownVar") == null,
            "unknown variant has no update");

        /* Malformed & unsupported schema rejections */
        boolean badSchema = false;
        try { TurnipLogic.parseDriversCatalog("{\"schemaVersion\": 99}", false); }
        catch (IOException e) { badSchema = true; }
        check(badSchema, "rejects unsupported schemaVersion");

        boolean emptyJson = false;
        try { TurnipLogic.parseDriversCatalog("", false); }
        catch (IOException e) { emptyJson = true; }
        check(emptyJson, "rejects empty json");
    }

    private static void testJsonDrivenDeviceRulesAndFallback() throws Exception {
        TurnipLogic.DriverCatalog cat = TurnipLogic.parseDriversCatalog(SAMPLE_DRIVERS_JSON, false);
        TurnipLogic.DeviceRules jsonRules = cat.deviceRules;
        check(jsonRules != null && !jsonRules.adrenoRules.isEmpty() && !jsonRules.socRules.isEmpty(),
            "deviceRules parsed from drivers.json");

        /* Run identical recommendation matrix against BOTH JSON rules AND null offline fallback */
        for (TurnipLogic.DeviceRules rules : Arrays.asList(jsonRules, null)) {
            String lbl = rules != null ? "jsonRules" : "offlineFallback";
            check("8G2-OneUI".equals(TurnipLogic.recommendTurnipVariant(
                rules, "Adreno (TM) 740", "SM8550", "samsung", "samsung", true)),
                lbl + ": Samsung S23 One UI Adreno 740 -> 8G2-OneUI");
            check("8G2-OneUI".equals(TurnipLogic.recommendTurnipVariant(
                rules, "", "SM8550-AC", "Samsung", "samsung", true)),
                lbl + ": Samsung S23 One UI SoC fallback -> 8G2-OneUI");
            check("Standard".equals(TurnipLogic.recommendTurnipVariant(
                rules, "Adreno (TM) 740", "SM8550", "samsung", "samsung", false)),
                lbl + ": Samsung S23 AOSP (no One UI) -> Standard");
            check("Standard".equals(TurnipLogic.recommendTurnipVariant(
                rules, "Adreno (TM) 740", "SM8550", "OnePlus", "OnePlus", false)),
                lbl + ": Non-Samsung Adreno 740 -> Standard");
            check("Standard".equals(TurnipLogic.recommendTurnipVariant(
                rules, "Adreno (TM) 750", "SM8650", "samsung", "samsung", true)),
                lbl + ": Samsung S24 One UI Adreno 750 -> Standard");
            check("Standard".equals(TurnipLogic.recommendTurnipVariant(
                rules, "ANGLE (Qualcomm, Adreno (TM) 740, OpenGL ES 3.2)", "", "", "", false)),
                lbl + ": ANGLE-wrapped Adreno 740 -> Standard");
            check("A8xx".equals(TurnipLogic.recommendTurnipVariant(
                rules, "Adreno (TM) 830", "SM8750", "samsung", "samsung", true)),
                lbl + ": Adreno 830 -> A8xx");
            check("A8xx".equals(TurnipLogic.recommendTurnipVariant(
                rules, "Adreno830v2", "", "", "", false)),
                lbl + ": KGSL Adreno830v2 -> A8xx");
            check("710-720-Test".equals(TurnipLogic.recommendTurnipVariant(
                rules, "Adreno (TM) 720", "", "", "", false)),
                lbl + ": Adreno 720 -> 710-720-Test");
            check("710-720-Test".equals(TurnipLogic.recommendTurnipVariant(
                rules, "", "SM7550", "", "", false)),
                lbl + ": SoC SM7550 -> 710-720-Test");
            check("A8xx".equals(TurnipLogic.recommendTurnipVariant(
                rules, "", "SM8750P", "", "", false)),
                lbl + ": SoC SM8750P -> A8xx");
            check(TurnipLogic.recommendTurnipVariant(
                rules, "Adreno (TM) 540", "", "", "", false).isEmpty(),
                lbl + ": Adreno 540 unsupported -> empty");
            check(TurnipLogic.recommendTurnipVariant(
                rules, "", "MT6991", "", "", false).isEmpty(),
                lbl + ": MediaTek SoC -> empty");

            String[][] nonAdrenoDevices = {
                { "Mali-G715-Immortalis MC11", "SM8550" },
                { "Immortalis-G720 MC12", "MT6989" },
                { "Samsung Xclipse 940", "S5E9945" },
                { "PowerVR B-Series BXM-8-256", "" },
                { "Maleoon 910", "Kirin 9000S" },
                { "Android Emulator OpenGL ES Translator (SwiftShader)", "" }
            };
            for (String[] dev : nonAdrenoDevices) {
                String rec = TurnipLogic.recommendTurnipVariant(rules, dev[0], dev[1], "samsung", "samsung", true);
                check(rec.isEmpty(), lbl + ": " + dev[0] + " -> empty");
                check(TurnipLogic.isDetectedNonAdrenoGpu(rules, true, dev[0], rec),
                    lbl + ": " + dev[0] + " detected as non-Adreno");
                check(!TurnipLogic.isDetectedNonAdrenoGpu(rules, false, dev[0], rec),
                    lbl + ": non-arm64 never flags non-Adreno");
            }
            check(!TurnipLogic.isDetectedNonAdrenoGpu(rules, true, "Adreno (TM) 540", ""),
                lbl + ": legacy Adreno 540 does not trigger non-Adreno warning");
            check(!TurnipLogic.isDetectedNonAdrenoGpu(rules, true, "", ""),
                lbl + ": empty renderer does not false-alarm");
        }

        /* Prove dynamic JSON rules (future variant not in hardcoded offline fallback) */
        String dynamicJson = "{"
            + "\"schemaVersion\": 1,"
            + "\"variants\": {\"A9xx\": {\"slug\": \"a9xx\", \"flakeAttr\": \"turnip-a9xx\", \"openglDriverAttr\": \"opengl-driver-turnip-a9xx\", \"description\": {\"en\": \"Next-gen\"}, \"fallbackOrder\": [\"A9xx\", \"A8xx\"]}},"
            + "\"deviceRules\": {"
            + "  \"adrenoRegex\": \"adreno[^0-9]*([6-9][0-9]{2})\","
            + "  \"nonAdrenoKeywords\": [\"custombadgpu\"],"
            + "  \"adrenoRules\": [{\"minAdreno\": 900, \"maxAdreno\": 999, \"variant\": \"A9xx\"}],"
            + "  \"socRules\": [{\"prefixes\": [\"SM9999\"], \"variant\": \"A9xx\"}]"
            + "}}";
        TurnipLogic.DriverCatalog dynCat = TurnipLogic.parseDriversCatalog(dynamicJson, false);
        check("A9xx".equals(TurnipLogic.recommendTurnipVariant(dynCat.deviceRules, "Adreno (TM) 950", "", "", "", false)),
            "dynamic JSON adrenoRule matches future A9xx");
        check("A9xx".equals(TurnipLogic.recommendTurnipVariant(dynCat.deviceRules, "", "SM9999-AB", "", "", false)),
            "dynamic JSON socRule matches future SM9999");
        check(TurnipLogic.recommendTurnipVariant(dynCat.deviceRules, "CustomBadGPU 100", "SM9999", "", "", false).isEmpty(),
            "dynamic JSON nonAdrenoKeywords blocks SoC fallback");
        check(Arrays.asList("A9xx", "A8xx").equals(TurnipLogic.variantFallbackOrder(dynCat, "A9xx")),
            "variantFallbackOrder reads JSON fallbackOrder");

        /* Fallback order & default variant picking */
        check(Arrays.asList("8G2-OneUI", "Standard", "Banners-AIO")
            .equals(TurnipLogic.variantFallbackOrder(cat, "8G2-OneUI")), "catalog 8G2-OneUI fallback order");
        check("Standard".equals(TurnipLogic.pickDefaultVariant(
            cat, "", "8G2-OneUI", Arrays.asList("Standard", "Banners-AIO"))), "falls back 8G2-OneUI -> Standard");
        check("A8xx".equals(TurnipLogic.pickDefaultVariant(
            cat, "A8xx", "Standard", Arrays.asList("Standard", "A8xx"))), "preserves installed variant");

        /* Multi-family drivers.json (schemaVersion=1 + catalogRevision=2 + families.panvk + unsupportedRules + familyRules) */
        String multiFamJson = "{"
            + "\"schemaVersion\": 1, \"catalogRevision\": 2,"
            + "\"upstreamRepo\": \"The412Banner/Banners-Turnip\","
            + "\"variants\": {\"Standard\": {\"slug\": \"standard\", \"flakeAttr\": \"turnip-standard\", \"openglDriverAttr\": \"opengl-driver-turnip-standard\", \"description\": {\"en\": \"Adreno\"}}},"
            + "\"deviceRules\": {"
            + "  \"adrenoRegex\": \"adreno[^0-9]*([6-9][0-9]{2})\","
            + "  \"adrenoRules\": [{\"minAdreno\": 600, \"maxAdreno\": 799, \"variant\": \"Standard\"}],"
            + "  \"socRules\": [{\"prefixes\": [\"SM8650\"], \"variant\": \"Standard\"}],"
            + "  \"unsupportedRules\": ["
            + "    {\"id\": \"mali-v15\", \"rendererRegex\": \"(?:mali|immortalis)[^a-z0-9]*g2(?:[^0-9]|$)\", \"socPrefixes\": [\"XRING O3\", \"XRINGO3\"], \"reason\": {\"en\": \"Mali-G2 v15 unsupported\", \"zh-CN\": \"玄戒 O3 v15 暂不支持\"}},"
            + "    {\"id\": \"maleoon\", \"rendererRegex\": \"maleoon\", \"socPrefixes\": [\"KIRIN9000S\", \"KIRIN9010\"], \"reason\": {\"en\": \"Maleoon unsupported\", \"zh-CN\": \"华为 Maleoon 暂不支持\"}}"
            + "  ],"
            + "  \"familyRules\": ["
            + "    {\"family\": \"panvk\", \"variant\": \"PanVK-Universal\", \"rendererRegex\": \"(?:mali|immortalis)[^a-z0-9]*(?:g1[\\\\s-]*(?:ultra|premium|pro)|g[35679][0-9]{1,2})(?:[^0-9]|$)\", \"socPrefixes\": [\"MT6991\", \"XRING O1\", \"TENSOR G4\"]}"
            + "  ]"
            + "},"
            + "\"families\": {"
            + "  \"panvk\": {"
            + "    \"displayName\": {\"en\": \"PanVK (Mali)\", \"zh-CN\": \"PanVK（Mali / 天玑）\"},"
            + "    \"upstreamRepo\": \"zenithblue-oss/panvk-kbase-android\","
            + "    \"libPrefix\": \"libvulkan_panfrost\","
            + "    \"icdFileName\": \"panfrost_icd.aarch64.json\","
            + "    \"kernelDevice\": \"/dev/mali0\","
            + "    \"variants\": {\"PanVK-Universal\": {\"slug\": \"universal\", \"flakeAttr\": \"panvk-universal\", \"openglDriverAttr\": \"opengl-driver-panvk-universal\", \"description\": {\"en\": \"Mali v6-v14\", \"zh-CN\": \"Mali v6-v14 通用版\"}}},"
            + "    \"latest\": {\"PanVK-Universal\": {\"tag\": \"panvk-kbase-v26.3.1\", \"date\": \"2026-12-20\", \"slug\": \"universal\", \"flakeAttr\": \"panvk-universal\", \"openglDriverAttr\": \"opengl-driver-panvk-universal\","
            + "      \"host\": {\"name\": \"panvk-android.zip\", \"url\": \"https://github.com/zenithblue-oss/panvk-kbase-android/releases/download/v26.3.1/panvk-android.zip\", \"sha256\": \"" + SHA_H_STD_NEW + "\", \"size\": 4100000},"
            + "      \"guest\": {\"name\": \"panvk-linux.zip\", \"url\": \"https://github.com/zenithblue-oss/panvk-kbase-android/releases/download/v26.3.1/panvk-linux.zip\", \"sha256\": \"" + SHA_G_STD_NEW + "\", \"size\": 4200000}}},"
            + "    \"releases\": [{\"tag\": \"panvk-kbase-v26.3.1\", \"date\": \"2026-12-20\", \"host\": [{\"variant\": \"PanVK-Universal\", \"slug\": \"universal\", \"name\": \"panvk-android.zip\", \"url\": \"https://github.com/zenithblue-oss/panvk-kbase-android/releases/download/v26.3.1/panvk-android.zip\", \"sha256\": \"" + SHA_H_STD_NEW + "\", \"size\": 4100000}], \"guest\": []}]"
            + "  }"
            + "}"
            + "}";
        TurnipLogic.DriverCatalog mfCat = TurnipLogic.parseDriversCatalog(multiFamJson, true);
        check(mfCat.catalogRevision == 2 && mfCat.allFamilies().size() == 2, "multi-family catalog parsed 2 families");
        TurnipLogic.DriverFamily panFam = mfCat.family(TurnipLogic.FAMILY_PANVK);
        check(panFam != null && "PanVK（Mali / 天玑）".equals(panFam.displayName)
            && "libvulkan_panfrost".equals(panFam.libPrefix)
            && panFam.guestVariants().size() == 1
            && "opengl-driver-panvk-universal".equals(panFam.guestVariants().get(0).openglDriverAttr),
            "panvk family parsed with localized displayName and guest variants");
        TurnipLogic.DriverAsset panUpd = mfCat.findHostUpdateAcrossFamilies(
            TurnipLogic.FAMILY_PANVK, TurnipLogic.PANVK_DEFAULT_REPO, "panvk-kbase-v26.2.0", "PanVK-Universal");
        check(panUpd != null && "panvk-kbase-v26.3.1".equals(panUpd.tag), "findHostUpdateAcrossFamilies finds PanVK update");

        /* Unified multi-vendor recommendDevice() across JSON rules and offline fallback */
        for (TurnipLogic.DeviceRules r : Arrays.asList(mfCat.deviceRules, null)) {
            String tag = r != null ? "multiJson" : "offline";
            TurnipLogic.DeviceRecommendation o3Gpu = TurnipLogic.recommendDevice(
                r, true, "Mali-G2-Ultra MC16", "XRING O3", "Xiaomi", "Xiaomi", false, true);
            check(o3Gpu.isUnsupportedKnown() && "mali-v15".equals(o3Gpu.unsupportedId)
                && o3Gpu.unsupportedReason.contains("v15"), tag + ": Mali-G2-Ultra v15 blocked");
            TurnipLogic.DeviceRecommendation o3Soc = TurnipLogic.recommendDevice(
                r, true, "", "XRING O3", "Xiaomi", "Xiaomi", false, false);
            check(o3Soc.isUnsupportedKnown() && "mali-v15".equals(o3Soc.unsupportedId), tag + ": XRING O3 SoC blocked");
            TurnipLogic.DeviceRecommendation o3Override = TurnipLogic.recommendDevice(
                r, true, "Immortalis-G2-Ultra", "MT6991", "", "", false, false);
            check(o3Override.isUnsupportedKnown() && "mali-v15".equals(o3Override.unsupportedId),
                tag + ": explicit unsupported renderer beats SoC prefix");

            /* Kirin 9000 (Mali-G78) MUST NOT be false-blocked by Kirin 9000S Maleoon rule! */
            TurnipLogic.DeviceRecommendation k9000 = TurnipLogic.recommendDevice(
                r, true, "Mali-G78", "Kirin 9000", "HUAWEI", "HUAWEI", false, false);
            check(k9000.isSupported() && TurnipLogic.FAMILY_PANVK.equals(k9000.family)
                && "PanVK-Universal".equals(k9000.variant), tag + ": Kirin 9000 Mali-G78 supported via PanVK");
            TurnipLogic.DeviceRecommendation k9000s = TurnipLogic.recommendDevice(
                r, true, "", "Kirin 9000S", "HUAWEI", "HUAWEI", false, false);
            check(k9000s.isUnsupportedKnown() && "maleoon".equals(k9000s.unsupportedId),
                tag + ": Kirin 9000S Maleoon blocked");

            /* Supported Mali / Dimensity / XRING O1 / Tensor G4 -> PanVK-Universal */
            for (String[] maliCase : new String[][]{
                { "Immortalis-G925 MC12", "MT6991" },
                { "Mali-G1-Ultra MC12", "MT6993" },
                { "Immortalis-G720 MC12", "MT6989" },
                { "Mali-G615-MC6", "MT6897" },
                { "", "MT6991" },
                { "", "XRING O1" },
                { "", "Tensor G4" }
            }) {
                TurnipLogic.DeviceRecommendation rec = TurnipLogic.recommendDevice(
                    r, true, maliCase[0], maliCase[1], "", "", false, false);
                check(rec.isSupported() && TurnipLogic.FAMILY_PANVK.equals(rec.family)
                    && "PanVK-Universal".equals(rec.variant),
                    tag + ": " + maliCase[0] + "/" + maliCase[1] + " -> panvk/PanVK-Universal");
            }
        }
        /* Offline fallback additional unsupported classes (legacy Mali, PowerVR, Xclipse, Adreno 5xx) */
        check(TurnipLogic.recommendDevice(null, true, "Mali-T880", "", "", "", false, false).isUnsupportedKnown(),
            "offline: Mali-T880 Midgard blocked");
        check(TurnipLogic.recommendDevice(null, true, "PowerVR D-Series DXT-48-1536", "Tensor G5", "Google", "google", false, false).isUnsupportedKnown(),
            "offline: PowerVR Tensor G5 blocked");
        check(TurnipLogic.recommendDevice(null, true, "", "Tensor G5", "Google", "google", false, false).isUnsupportedKnown(),
            "offline: Tensor G5 SoC blocked");
        check(TurnipLogic.recommendDevice(null, true, "Samsung Xclipse 940", "S5E9945", "samsung", "samsung", true, false).isUnsupportedKnown(),
            "offline: Xclipse blocked");
        check(TurnipLogic.recommendDevice(null, true, "Adreno (TM) 540", "", "", "", false, false).isUnsupportedKnown(),
            "offline: Adreno 540 blocked");

        /* P0-2 & P1-3: auto System Vulkan fail-closed eligibility (only supported non-Turnip families) */
        TurnipLogic.DeviceRecommendation adrenoRec = TurnipLogic.recommendDevice(
            null, true, "Adreno (TM) 750", "SM8650", "", "", false, false);
        TurnipLogic.DeviceRecommendation unknownRec = TurnipLogic.recommendDevice(
            null, true, "", "SM6375", "", "", false, false);
        TurnipLogic.DeviceRecommendation unknownNonAdreno = TurnipLogic.recommendDevice(
            null, true, "UnknownVendor GPU", "", "", "", false, false);
        TurnipLogic.DeviceRecommendation panvkRec = TurnipLogic.recommendDevice(
            null, true, "Mali-G1-Ultra MC12", "MT6993", "", "", false, false);
        TurnipLogic.DeviceRecommendation powerVrRec = TurnipLogic.recommendDevice(
            null, true, "PowerVR D-Series DXT-48-1536", "Tensor G5", "", "", false, false);
        TurnipLogic.DeviceRecommendation xclipseRec = TurnipLogic.recommendDevice(
            null, true, "Samsung Xclipse 940", "S5E9945", "", "", false, false);
        TurnipLogic.DeviceRecommendation maliV15Rec = TurnipLogic.recommendDevice(
            null, true, "Mali-G2-Ultra MC16", "XRING O3", "", "", false, false);
        TurnipLogic.DeviceRecommendation adrenoLegacyRec = TurnipLogic.recommendDevice(
            null, true, "Adreno (TM) 540", "", "", "", false, false);

        check(!TurnipLogic.isAutoSysVkEligible("Adreno (TM) 750", adrenoRec),
            "D3: Adreno 750 never auto-uses SysVk");
        check(!TurnipLogic.isAutoSysVkEligible("", unknownRec),
            "P0-2: empty EGL probe + unlisted Snapdragon SoC fails closed (no SysVk)");
        check(!TurnipLogic.isAutoSysVkEligible("UnknownVendor GPU", unknownNonAdreno),
            "P0-2: UNKNOWN device fails closed in auto mode");
        check(!TurnipLogic.isAutoSysVkEligible("PowerVR D-Series", powerVrRec),
            "P1-3: PowerVR UNSUPPORTED_KNOWN stays wl_shm in auto mode");
        check(!TurnipLogic.isAutoSysVkEligible("Samsung Xclipse 940", xclipseRec),
            "P1-3: Xclipse UNSUPPORTED_KNOWN stays wl_shm in auto mode");
        check(!TurnipLogic.isAutoSysVkEligible("Mali-G2-Ultra", maliV15Rec),
            "P1-3: Mali-G2-Ultra v15 UNSUPPORTED_KNOWN stays wl_shm in auto mode");
        check(!TurnipLogic.isAutoSysVkEligible("Adreno (TM) 540", adrenoLegacyRec),
            "P1-3: Adreno 540 UNSUPPORTED_KNOWN stays wl_shm in auto mode");
        check(!TurnipLogic.isAutoSysVkEligible("Adreno (TM) 750", panvkRec),
            "P0-2: Adreno renderer string always blocks auto SysVk");
        check(TurnipLogic.isAutoSysVkEligible("Mali-G1-Ultra MC12", panvkRec),
            "D3: supported PanVK Mali device eligible for auto SysVk");
        check(TurnipLogic.isAutoSysVkEligible("", panvkRec),
            "D3: SoC-matched PanVK device with empty EGL probe remains eligible");

        /* Phase A: Prefer SysVk over custom Host PanVK in host_gpu_mode="auto" */
        TurnipLogic.DeviceRecommendation xringO1Rec = TurnipLogic.recommendDevice(
            null, true, "Mali-G925-Immortalis MC16", "XRING O1", "Xiaomi", "Xiaomi", false, false);
        check(xringO1Rec.isSupported() && TurnipLogic.FAMILY_PANVK.equals(xringO1Rec.family)
            && TurnipLogic.isAutoSysVkEligible("Mali-G925-Immortalis MC16", xringO1Rec),
            "Xiaomi Pad 7s Pro (Xring O1, Mali-G925-Immortalis MC16) is auto-SysVk eligible");

        /* isPanvkHostDriver detection across catalog + local imports + false-positive guards */
        check(TurnipLogic.isPanvkHostDriver(TurnipLogic.FAMILY_PANVK, "PanVK-Universal", "libvulkan_panfrost-12345678.so"),
            "catalog PanVK host driver detected");
        check(TurnipLogic.isPanvkHostDriver("PANVK", "", ""), "case-insensitive family=PANVK detected");
        check(TurnipLogic.isPanvkHostDriver(" Mali ", "", ""), "family=mali detected");
        check(TurnipLogic.isPanvkHostDriver("", "PanVK-Universal", ""), "variant containing PanVK detected");
        check(TurnipLogic.isPanvkHostDriver("", "", "libvulkan_panfrost.so"), "legacy libvulkan_panfrost.so detected");
        check(TurnipLogic.isPanvkHostDriver("", "", "libvulkan_panfrost-deadbeef.so"), "hashed libvulkan_panfrost detected");
        check(TurnipLogic.isPanvkHostDriver("", "", "/data/user/0/app/files/turnip-host/libvulkan_panfrost-a1b2c3d4.so"),
            "full path to libvulkan_panfrost detected");
        check(TurnipLogic.isPanvkHostDriver("", "", "custom-panvk-local.so"), "locally imported panvk filename detected");
        check(TurnipLogic.isPanvkHostDriver(TurnipLogic.FAMILY_TURNIP, "", "libvulkan_panfrost-a1b2c3d4.so"),
            "panfrost filename overrides stale turnip family");
        check(!TurnipLogic.isPanvkHostDriver(TurnipLogic.FAMILY_TURNIP, "Standard", "libvulkan_freedreno-12345678.so"),
            "Adreno Turnip host driver is NOT PanVK");
        check(!TurnipLogic.isPanvkHostDriver(TurnipLogic.FAMILY_TURNIP, "", "/tmp/panvk-dir/libvulkan_freedreno-12345678.so"),
            "parent directory named panvk does not misclassify freedreno host driver");
        check(!TurnipLogic.isPanvkHostDriver(null, null, null), "null host metadata is not PanVK");
        check(!TurnipLogic.isPanvkHostDriver("", "", ""), "empty host metadata is not PanVK");

        /* shouldPreferSysVkBeforeCustomHost policy matrix */
        check(TurnipLogic.shouldPreferSysVkBeforeCustomHost(
            GuestConfigLogic.HOST_GPU_MODE_AUTO, true,
            TurnipLogic.FAMILY_PANVK, "PanVK-Universal", "libvulkan_panfrost-12345678.so"),
            "auto + autoSysVkEligible + catalog PanVK -> prefers SysVk first");
        check(TurnipLogic.shouldPreferSysVkBeforeCustomHost(
            GuestConfigLogic.HOST_GPU_MODE_AUTO, true,
            "", "", "libvulkan_panfrost-deadbeef.so"),
            "auto + autoSysVkEligible + locally imported libvulkan_panfrost -> prefers SysVk first");
        check(TurnipLogic.shouldPreferSysVkBeforeCustomHost(
            GuestConfigLogic.HOST_GPU_MODE_AUTO, true,
            TurnipLogic.FAMILY_PANVK, "", "custom.so"),
            "auto + autoSysVkEligible + locally imported PanVK family -> prefers SysVk first");
        check(!TurnipLogic.shouldPreferSysVkBeforeCustomHost(
            GuestConfigLogic.HOST_GPU_MODE_AUTO, false,
            TurnipLogic.FAMILY_PANVK, "PanVK-Universal", "libvulkan_panfrost-12345678.so"),
            "auto + NOT autoSysVkEligible -> never prefers SysVk even with PanVK installed");
        check(!TurnipLogic.shouldPreferSysVkBeforeCustomHost(
            GuestConfigLogic.HOST_GPU_MODE_AUTO, true,
            TurnipLogic.FAMILY_TURNIP, "Standard", "libvulkan_freedreno-12345678.so"),
            "auto + Turnip installed -> keeps Custom Turnip first");
        check(!TurnipLogic.shouldPreferSysVkBeforeCustomHost(
            GuestConfigLogic.HOST_GPU_MODE_AUTO, true, "", "", ""),
            "auto + no custom driver installed -> false");
        check(!TurnipLogic.shouldPreferSysVkBeforeCustomHost(
            GuestConfigLogic.HOST_GPU_MODE_CUSTOM, true,
            TurnipLogic.FAMILY_PANVK, "PanVK-Universal", "libvulkan_panfrost-12345678.so"),
            "explicit custom mode NEVER prefers SysVk over Host PanVK");
        check(!TurnipLogic.shouldPreferSysVkBeforeCustomHost(
            GuestConfigLogic.HOST_GPU_MODE_SYSTEM, true,
            TurnipLogic.FAMILY_PANVK, "PanVK-Universal", "libvulkan_panfrost-12345678.so"),
            "explicit system mode returns false (already SysVk-only)");
        check(!TurnipLogic.shouldPreferSysVkBeforeCustomHost(
            GuestConfigLogic.HOST_GPU_MODE_OFF, true,
            TurnipLogic.FAMILY_PANVK, "PanVK-Universal", "libvulkan_panfrost-12345678.so"),
            "off mode returns false");
        check(!TurnipLogic.shouldPreferSysVkBeforeCustomHost(
            null, true, TurnipLogic.FAMILY_PANVK, "PanVK-Universal", "libvulkan_panfrost-12345678.so"),
            "null mode fails closed to false");
        check(!TurnipLogic.shouldPreferSysVkBeforeCustomHost(
            "bogus", true, TurnipLogic.FAMILY_PANVK, "PanVK-Universal", "libvulkan_panfrost-12345678.so"),
            "unknown mode fails closed to false");
        check(!TurnipLogic.shouldPreferSysVkBeforeCustomHost(
            GuestConfigLogic.HOST_GPU_MODE_AUTO,
            TurnipLogic.isAutoSysVkEligible("Adreno (TM) 750", adrenoRec),
            TurnipLogic.FAMILY_TURNIP, "Standard", "libvulkan_freedreno-12345678.so"),
            "end-to-end Adreno 750 + Turnip stays Custom-first");
        check(TurnipLogic.shouldPreferSysVkBeforeCustomHost(
            GuestConfigLogic.HOST_GPU_MODE_AUTO,
            TurnipLogic.isAutoSysVkEligible("Mali-G925-Immortalis MC16", xringO1Rec),
            TurnipLogic.FAMILY_PANVK, "PanVK-Universal", "libvulkan_panfrost-12345678.so"),
            "end-to-end Xring O1 Mali-G925 + PanVK tries SysVk first");
    }

    private static void testFlakeCommandsAndGcRootParsing() throws Exception {
        /* Attr allowlist validation */
        for (String ok : Arrays.asList(
                "opengl-driver-turnip-standard",
                "opengl-driver-turnip-a8xx",
                "opengl-driver-turnip-banners-aio",
                "opengl-driver-turnip-8g2-oneui",
                "opengl-driver-turnip-710-720-test",
                "opengl-driver-panvk-universal")) {
            check(TurnipLogic.isValidOpenGlDriverAttr(ok), "accepts valid attr: " + ok);
        }
        check(TurnipLogic.isValidDriverFlakeAttr("turnip-standard")
            && TurnipLogic.isValidDriverFlakeAttr("panvk-universal")
            && !TurnipLogic.isValidDriverFlakeAttr("mesa"), "isValidDriverFlakeAttr validates turnip/panvk attrs");
        for (String bad : Arrays.asList(
                null, "", "opengl-driver-turnip-", "opengl-driver-panvk-", "opengl-driver", "turnip-standard",
                "opengl-driver-turnip-Standard", "opengl-driver-turnip-a;id",
                "opengl-driver-turnip-$(whoami)", "opengl-driver-turnip-a/b",
                "opengl-driver-turnip-a b", "opengl-driver-turnip-" + "a".repeat(50))) {
            check(!TurnipLogic.isValidOpenGlDriverAttr(bad), "rejects invalid attr: " + bad);
        }

        /* Two-phase zero-compile Flake install command */
        String relaxedOpts = "--option connect-timeout 15 --option stalled-download-timeout 30";
        String installCmd = TurnipLogic.buildFlakeOpenGlDriverInstallCmd(
            "nix-3", NixCommonLogic.ORONIX_PACKAGES_FLAKE_URL, "opengl-driver-turnip-8g2-oneui");
        check(installCmd.contains("nix build --dry-run")
            && installCmd.contains("|| { rc=$?; printf '%s\\n' \"$DRY\" >&2; exit \"$rc\"; }")
            && installCmd.contains("nix-store -r --option max-jobs 0 --option always-allow-substitutes true " + relaxedOpts)
            && installCmd.contains("nix build --max-jobs 1 --offline --no-link --print-out-paths")
            && !installCmd.contains("--option fallback true"),
            "flake cmd uses two-phase zero-compile dry-run + error preservation + relaxed timeouts on both dry-run and nix-store -r + --max-jobs 1 --offline");
        check(installCmd.contains("'github:Era-Nova/oronix-packages#opengl-driver-turnip-8g2-oneui'"),
            "flake cmd quotes flakeRef#attr");
        check(installCmd.contains("'/nix/var/nix/gcroots/oronix/nix-3/opengl-driver'"),
            "flake cmd targets instance gcroot path");
        check(installCmd.contains("mkdir -p \"$(dirname \"$GC_TARGET\")\" && ln -sfn \"$1\" \"$GC_TARGET\""),
            "flake cmd atomically pins opengl-driver");

        String localFlakeRef = NixCommonLogic.buildLocalFlakeRef(
            "/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-source",
            "sha256-HdEanAha7Eka0V3X9gimwgH+rRwNQfgO/2MKego1Xoc=");
        String localInstallCmd = TurnipLogic.buildFlakeOpenGlDriverInstallCmd(
            "nix-3", localFlakeRef, "opengl-driver-turnip-standard");
        int localDryTimeoutIdx = localInstallCmd.indexOf(relaxedOpts);
        int localStoreTimeoutIdx = localInstallCmd.indexOf(relaxedOpts, localDryTimeoutIdx + 1);
        check(localInstallCmd.contains("'" + localFlakeRef + "#opengl-driver-turnip-standard'")
            && localDryTimeoutIdx > 0 && localStoreTimeoutIdx > localDryTimeoutIdx
            && localInstallCmd.contains("nix build --max-jobs 1 --offline --no-link --print-out-paths"),
            "prefetched local path:/nix/store?... flakeRef STILL passes 15s/30s timeouts on BOTH --dry-run and nix-store -r");

        String localRelaxedCmd = TurnipLogic.buildFlakeOpenGlDriverInstallCmd(
            "nix-3", localFlakeRef, "opengl-driver-turnip-standard", true);
        check(localRelaxedCmd.equals(localInstallCmd),
            "forceRelaxTimeouts overload stays compatible and emits identical relaxed timeout flags");

        String panvkInstallCmd = TurnipLogic.buildFlakeOpenGlDriverInstallCmd(
            "nix-3", NixCommonLogic.ORONIX_PACKAGES_FLAKE_URL, "opengl-driver-panvk-universal");
        check(panvkInstallCmd.contains("'github:Era-Nova/oronix-packages#opengl-driver-panvk-universal'")
            && panvkInstallCmd.contains(relaxedOpts),
            "panvk flake cmd quotes panvk attr with relaxed remote timeouts");

        /* Reset to Mesa command (targets managed oronix-packages#bases.desktop.opengl-driver) */
        String resetCmd = TurnipLogic.buildResetOpenGlDriverToMesaCmd(
            "nix-3", "path:/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-source", false);
        int resetDryTimeoutIdx = resetCmd.indexOf(relaxedOpts);
        int resetStoreTimeoutIdx = resetCmd.indexOf(relaxedOpts, resetDryTimeoutIdx + 1);
        check(resetCmd.contains("oronix-opengl-driver.drv")
            && resetDryTimeoutIdx > 0 && resetStoreTimeoutIdx > resetDryTimeoutIdx
            && resetCmd.contains("nix build --max-jobs 1 --offline --no-link --print-out-paths")
            && !resetCmd.contains("--option fallback true"),
            "reset cmd allows *-oronix-opengl-driver.drv, passes relaxed timeouts on both dry-run and nix-store -r for local path, and uses offline buildEnv");
        check(resetCmd.contains("path:/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-source#bases.desktop.opengl-driver"),
            "reset cmd builds managed bases.desktop.opengl-driver");
        check(resetCmd.contains("mkdir -p \"$(dirname \"$GC_TARGET\")\" && ln -sfn \"$1\" \"$GC_TARGET\""),
            "reset cmd atomically pins opengl-driver");
        String resetDefaultCmd = TurnipLogic.buildResetOpenGlDriverToMesaCmd("nix-3");
        check(resetDefaultCmd.contains("'github:Era-Nova/oronix-packages#bases.desktop.opengl-driver'")
            && resetDefaultCmd.contains("--option connect-timeout 15 --option stalled-download-timeout 30"),
            "default reset cmd targets oronix-packages#bases.desktop.opengl-driver with relaxed timeouts");

        if (new File("/bin/sh").canExecute()) {
            check(new ProcessBuilder("/bin/sh", "-n", "-c", installCmd).start().waitFor() == 0,
                "flake install cmd passes sh -n");
            check(new ProcessBuilder("/bin/sh", "-n", "-c", localInstallCmd).start().waitFor() == 0,
                "local path flake install cmd passes sh -n");
            check(new ProcessBuilder("/bin/sh", "-n", "-c", panvkInstallCmd).start().waitFor() == 0,
                "panvk install cmd passes sh -n");
            check(new ProcessBuilder("/bin/sh", "-n", "-c", resetCmd).start().waitFor() == 0,
                "reset mesa cmd passes sh -n");
            verifyOpenGlDriverShellGuardrails(panvkInstallCmd, localInstallCmd, resetCmd);
        }

        /* Injection rejections in command builder */
        boolean rejAttr = false;
        try { TurnipLogic.buildFlakeOpenGlDriverInstallCmd("nix-1", NixCommonLogic.ORONIX_PACKAGES_FLAKE_URL, "bad;rm -rf /"); }
        catch (IllegalArgumentException e) { rejAttr = true; }
        check(rejAttr, "builder rejects invalid openglDriverAttr");

        boolean rejRef = false;
        try { TurnipLogic.buildFlakeOpenGlDriverInstallCmd("nix-1", "github:a/b;id", "opengl-driver-turnip-standard"); }
        catch (IllegalArgumentException e) { rejRef = true; }
        check(rejRef, "builder rejects unsafe flakeRef");

        /* GC-root store path parsing */
        TurnipLogic.DriverCatalog cat = TurnipLogic.parseDriversCatalog(SAMPLE_DRIVERS_JSON, false);
        String[][] cases = {
            { "/nix/store/0123456789abcdef0123456789abcdef-oronix-opengl-driver-turnip-standard-v27.0.0-20261223-r2", "standard", "v27.0.0-20261223-r2", "Standard" },
            { "/nix/store/0123456789abcdef0123456789abcdef-oronix-opengl-driver-turnip-a8xx-v27.0.0-20261223-r2", "a8xx", "v27.0.0-20261223-r2", "A8xx" },
            { "/nix/store/0123456789abcdef0123456789abcdef-oronix-opengl-driver-turnip-banners-aio-v27.0.0-20261223-r2", "banners-aio", "v27.0.0-20261223-r2", "Banners-AIO" },
            { "/nix/store/0123456789abcdef0123456789abcdef-oronix-opengl-driver-turnip-8g2-oneui-v27.0.0-20261223-r2", "8g2-oneui", "v27.0.0-20261223-r2", "8G2-OneUI" },
            { "/nix/store/0123456789abcdef0123456789abcdef-oronix-opengl-driver-turnip-710-720-test-v27.0.0-20261223-r2", "710-720-test", "v27.0.0-20261223-r2", "710-720-Test" },
            { "/nix/store/0123456789abcdef0123456789abcdef-oronix-opengl-driver-turnip-future-gpu-v28.1.0/share/vulkan", "future-gpu", "v28.1.0", "future-gpu" }
        };
        for (String[] c : cases) {
            TurnipLogic.InstalledGuestInfo info = TurnipLogic.parseInstalledGuestTurnipFromStorePath(c[0]);
            check(info != null && info.isFlakeTurnip && c[1].equals(info.slug) && c[2].equals(info.tag),
                "parses flake store path: " + c[1] + " / " + c[2]);
            check(c[3].equals(info.variantName(cat)), "resolves variantName: " + c[3]);
            check((c[2] + " · " + c[3]).equals(info.displayName(cat)), "formats displayName: " + info.displayName(cat));
        }

        TurnipLogic.InstalledGuestInfo panvkInfo = TurnipLogic.parseInstalledGuestTurnipFromStorePath(
            "/nix/store/0123456789abcdef0123456789abcdef-oronix-opengl-driver-panvk-universal-panvk-kbase-v26.3.1");
        check(panvkInfo != null && panvkInfo.isFlakeTurnip
            && TurnipLogic.FAMILY_PANVK.equals(panvkInfo.family)
            && "panvk".equals(panvkInfo.familyPrefix())
            && "universal".equals(panvkInfo.slug)
            && "panvk-kbase-v26.3.1".equals(panvkInfo.tag)
            && "PanVK-Universal".equals(panvkInfo.variantName(cat)),
            "parses PanVK flake store path with family=panvk, slug=universal, tag=panvk-kbase-v26.3.1");

        TurnipLogic.InstalledGuestInfo legacy = TurnipLogic.parseInstalledGuestTurnipFromStorePath(
            "/nix/store/0123456789abcdef0123456789abcdef-turnip-oronix-local");
        check(legacy != null && !legacy.isFlakeTurnip && legacy.slug.isEmpty() && "local".equals(legacy.tag),
            "parses legacy -turnip-oronix-local");

        check(TurnipLogic.parseInstalledGuestTurnipFromStorePath(
            "/nix/store/0123456789abcdef0123456789abcdef-oronix-opengl-driver") == null, "plain Mesa opengl-driver -> null");
        check(TurnipLogic.parseInstalledGuestTurnipFromStorePath(
            "/nix/store/0123456789abcdef0123456789abcdef-mesa-25.0.0") == null, "upstream mesa -> null");
        check(TurnipLogic.parseInstalledGuestTurnipFromStorePath(null) == null, "null -> null");
        check(TurnipLogic.parseInstalledGuestTurnipFromStorePath("/etc/passwd") == null, "non-store path -> null");
    }

    private static void testGuestVariantOrderingAndMismatchGuard() throws Exception {
        TurnipLogic.DriverCatalog cat = TurnipLogic.parseDriversCatalog(SAMPLE_DRIVERS_JSON, false);
        TurnipLogic.DriverFamily turnipFam = cat.family(TurnipLogic.FAMILY_TURNIP);
        List<TurnipLogic.VariantRelease> rawGuest = turnipFam.guestVariants();
        check(rawGuest.size() == 5
            && "Standard".equals(rawGuest.get(0).variant)
            && "710-720-Test".equals(rawGuest.get(4).variant),
            "baseline catalog order has Standard first and 710-720-Test last");

        /* 1. orderGuestVariants pins recommendedVariant first and preserves rest without mutating input */
        List<TurnipLogic.VariantRelease> mutableCopy = new java.util.ArrayList<>(rawGuest);
        List<TurnipLogic.VariantRelease> ordered720 = TurnipLogic.orderGuestVariants(mutableCopy, "710-720-Test", "");
        check(ordered720.size() == 5
            && "710-720-Test".equals(ordered720.get(0).variant)
            && "Standard".equals(ordered720.get(1).variant)
            && "A8xx".equals(ordered720.get(2).variant)
            && "Banners-AIO".equals(ordered720.get(3).variant)
            && "8G2-OneUI".equals(ordered720.get(4).variant),
            "Adreno 720 pins 710-720-Test first and keeps original relative order for remaining variants");
        check("Standard".equals(mutableCopy.get(0).variant) && "710-720-Test".equals(mutableCopy.get(4).variant),
            "orderGuestVariants does not mutate input list");

        boolean unmod = false;
        try { ordered720.clear(); } catch (UnsupportedOperationException e) { unmod = true; }
        check(unmod, "orderGuestVariants returns unmodifiable list");

        List<TurnipLogic.VariantRelease> orderedWithInstalled = turnipFam.orderedGuestVariants("710-720-Test", "8G2-OneUI");
        check("710-720-Test".equals(orderedWithInstalled.get(0).variant)
            && "Standard".equals(orderedWithInstalled.get(1).variant)
            && "8G2-OneUI".equals(orderedWithInstalled.get(4).variant),
            "recommendedVariant takes precedence and preserves relative order even when installedVariant differs");

        List<TurnipLogic.VariantRelease> orderedCaseInsensitive = TurnipLogic.orderGuestVariants(rawGuest, "710-720-test", "");
        check("710-720-Test".equals(orderedCaseInsensitive.get(0).variant),
            "orderGuestVariants matches recommendedVariant case-insensitively");

        List<TurnipLogic.VariantRelease> orderedFallbackInstalled = TurnipLogic.orderGuestVariants(rawGuest, "", "8G2-OneUI");
        check("8G2-OneUI".equals(orderedFallbackInstalled.get(0).variant)
            && "Standard".equals(orderedFallbackInstalled.get(1).variant)
            && "710-720-Test".equals(orderedFallbackInstalled.get(4).variant),
            "without recommendation, installedVariant is pinned first while keeping relative order for rest");

        List<TurnipLogic.VariantRelease> orderedUnmatched = TurnipLogic.orderGuestVariants(rawGuest, "NonExistent", "");
        check("Standard".equals(orderedUnmatched.get(0).variant) && "710-720-Test".equals(orderedUnmatched.get(4).variant),
            "unmatched recommendedVariant preserves original order");
        check(TurnipLogic.orderGuestVariants(null, "Standard", "").isEmpty()
            && TurnipLogic.orderGuestVariants(Collections.emptyList(), "Standard", "").isEmpty(),
            "null/empty input returns empty list");

        /* 2. Adreno 720 (SM7550 / OX-F72A67) variant mismatch evaluation */
        TurnipLogic.DeviceRecommendation rec720 = TurnipLogic.recommendDevice(
            cat.deviceRules, true, "Adreno (TM) 720", "SM7550", "Xiaomi", "Redmi", false, false);
        check(rec720.isSupported() && TurnipLogic.FAMILY_TURNIP.equals(rec720.family)
            && "710-720-Test".equals(rec720.variant), "Adreno 720 recommends turnip/710-720-Test");

        TurnipLogic.VariantMismatch oxMismatch = TurnipLogic.evaluateVariantMismatch(
            rec720, TurnipLogic.FAMILY_TURNIP, "710-720-Test", TurnipLogic.FAMILY_TURNIP, "Standard");
        check(oxMismatch.hasMismatch()
            && oxMismatch.kind == TurnipLogic.VariantMismatchKind.HOST_GUEST_AND_RECOMMENDED_MISMATCH
            && oxMismatch.hostGuestMismatch
            && oxMismatch.guestNotRecommended
            && !oxMismatch.hostNotRecommended
            && "710-720-Test".equals(oxMismatch.recommendedVariant)
            && "710-720-Test".equals(oxMismatch.hostVariant)
            && "Standard".equals(oxMismatch.guestVariant),
            "OX-F72A67: Host 710-720-Test vs Guest Standard flags combined mismatch + guestNotRecommended");

        I18n.setLanguage("en", Locale.US);
        String oxEn = TurnipLogic.formatMismatchSummary(oxMismatch);
        check(oxEn.contains("710-720-Test") && oxEn.contains("Standard") && oxEn.contains("Guest"),
            "EN summary names Host 710-720-Test and Guest Standard: " + oxEn);
        check("HOST_GUEST_AND_RECOMMENDED_MISMATCH (host=710-720-Test, guest=Standard, rec=710-720-Test)"
            .equals(TurnipLogic.formatMismatchDiagnostic(oxMismatch)),
            "formatMismatchDiagnostic emits concise ASCII summary");

        I18n.setLanguage("zh-CN", Locale.SIMPLIFIED_CHINESE);
        String oxZh = TurnipLogic.formatMismatchSummary(oxMismatch);
        check(oxZh.contains("710-720-Test") && oxZh.contains("Standard") && oxZh.contains("客体"),
            "ZH summary names Host 710-720-Test and Guest Standard: " + oxZh);
        I18n.setLanguage("en", Locale.US);

        /* Matched pair & case-insensitive slug match -> NONE */
        check(!TurnipLogic.evaluateVariantMismatch(
            rec720, TurnipLogic.FAMILY_TURNIP, "710-720-Test", TurnipLogic.FAMILY_TURNIP, "710-720-Test").hasMismatch(),
            "Host 710-720-Test + Guest 710-720-Test -> NONE");
        check(!TurnipLogic.evaluateVariantMismatch(
            rec720, TurnipLogic.FAMILY_TURNIP, "710-720-Test", TurnipLogic.FAMILY_TURNIP, "710-720-test").hasMismatch(),
            "case-insensitive slug equality produces no false mismatch");

        /* Reverse combined mismatch: Host Standard, Guest 710-720-Test */
        TurnipLogic.VariantMismatch revMismatch = TurnipLogic.evaluateVariantMismatch(
            rec720, TurnipLogic.FAMILY_TURNIP, "Standard", TurnipLogic.FAMILY_TURNIP, "710-720-Test");
        check(revMismatch.kind == TurnipLogic.VariantMismatchKind.HOST_GUEST_AND_RECOMMENDED_MISMATCH
            && revMismatch.hostGuestMismatch && revMismatch.hostNotRecommended && !revMismatch.guestNotRecommended,
            "Host Standard vs Guest 710-720-Test flags hostNotRecommended + hostGuestMismatch");
        check(TurnipLogic.formatMismatchSummary(revMismatch).contains("Switch Host to 710-720-Test"),
            "reverse mismatch recommends switching Host");

        /* Triple mismatch: Host Standard, Guest Banners-AIO, Rec 710-720-Test */
        TurnipLogic.VariantMismatch triple = TurnipLogic.evaluateVariantMismatch(
            rec720, TurnipLogic.FAMILY_TURNIP, "Standard", TurnipLogic.FAMILY_TURNIP, "Banners-AIO");
        check(triple.kind == TurnipLogic.VariantMismatchKind.HOST_GUEST_AND_RECOMMENDED_MISMATCH
            && triple.hostGuestMismatch && triple.hostNotRecommended && triple.guestNotRecommended,
            "Host Standard + Guest Banners-AIO on Adreno 720 flags all three bits");
        String tripleEn = TurnipLogic.formatMismatchSummary(triple);
        check(tripleEn.contains("Standard") && tripleEn.contains("Banners-AIO") && tripleEn.contains("710-720-Test"),
            "triple mismatch summary mentions host, guest, and recommended");

        /* Both match each other, both differ from recommendation */
        TurnipLogic.VariantMismatch bothWrong = TurnipLogic.evaluateVariantMismatch(
            rec720, TurnipLogic.FAMILY_TURNIP, "Standard", TurnipLogic.FAMILY_TURNIP, "Standard");
        check(bothWrong.kind == TurnipLogic.VariantMismatchKind.BOTH_NOT_RECOMMENDED
            && !bothWrong.hostGuestMismatch && bothWrong.hostNotRecommended && bothWrong.guestNotRecommended,
            "Host Standard + Guest Standard on Adreno 720 -> BOTH_NOT_RECOMMENDED");
        check(TurnipLogic.formatMismatchSummary(bothWrong).contains("Standard")
            && TurnipLogic.formatMismatchSummary(bothWrong).contains("710-720-Test"),
            "BOTH_NOT_RECOMMENDED summary mentions current and recommended");

        /* Single-side mismatches */
        TurnipLogic.VariantMismatch guestOnlyWrong = TurnipLogic.evaluateVariantMismatch(
            rec720, TurnipLogic.FAMILY_TURNIP, "", TurnipLogic.FAMILY_TURNIP, "Standard");
        check(guestOnlyWrong.kind == TurnipLogic.VariantMismatchKind.GUEST_NOT_RECOMMENDED
            && !guestOnlyWrong.hostGuestMismatch && !guestOnlyWrong.hostNotRecommended && guestOnlyWrong.guestNotRecommended,
            "custom imported host (empty variant) + Guest Standard -> GUEST_NOT_RECOMMENDED only");

        TurnipLogic.VariantMismatch hostOnlyWrong = TurnipLogic.evaluateVariantMismatch(
            rec720, TurnipLogic.FAMILY_TURNIP, "Standard", "", "");
        check(hostOnlyWrong.kind == TurnipLogic.VariantMismatchKind.HOST_NOT_RECOMMENDED
            && !hostOnlyWrong.hostGuestMismatch && hostOnlyWrong.hostNotRecommended && !hostOnlyWrong.guestNotRecommended,
            "Host Standard + unset Guest -> HOST_NOT_RECOMMENDED only");

        /* Unknown recommendation + Host/Guest difference -> HOST_GUEST_MISMATCH */
        TurnipLogic.VariantMismatch hgOnly = TurnipLogic.evaluateVariantMismatch(
            TurnipLogic.DeviceRecommendation.unknown(),
            TurnipLogic.FAMILY_TURNIP, "710-720-Test", TurnipLogic.FAMILY_TURNIP, "Standard");
        check(hgOnly.kind == TurnipLogic.VariantMismatchKind.HOST_GUEST_MISMATCH
            && hgOnly.hostGuestMismatch && !hgOnly.hostNotRecommended && !hgOnly.guestNotRecommended,
            "unknown rec + differing Host/Guest -> HOST_GUEST_MISMATCH");
        check(TurnipLogic.formatMismatchSummary(hgOnly).contains("710-720-Test")
            && TurnipLogic.formatMismatchSummary(hgOnly).contains("Standard"),
            "HOST_GUEST_MISMATCH summary mentions both sides");

        /* 3. False-positive avoidance (custom host, unset guest, unsupported/unknown, PanVK, cross-family) */
        check(!TurnipLogic.evaluateVariantMismatch(
            rec720, TurnipLogic.FAMILY_TURNIP, "", TurnipLogic.FAMILY_TURNIP, "710-720-Test").hasMismatch(),
            "custom imported host (empty variant) + recommended Guest -> NONE");
        check(!TurnipLogic.evaluateVariantMismatch(
            rec720, TurnipLogic.FAMILY_TURNIP, "", "", "").hasMismatch(),
            "custom imported host + unset Guest -> NONE");
        check(!TurnipLogic.evaluateVariantMismatch(
            rec720, TurnipLogic.FAMILY_TURNIP, "710-720-Test", "", "").hasMismatch(),
            "recommended Host + unset (stock Mesa) Guest -> NONE");
        TurnipLogic.DeviceRecommendation unsupported = TurnipLogic.recommendDevice(
            null, true, "PowerVR D-Series DXT-48-1536", "Tensor G5", "Google", "google", false, false);
        check(unsupported.isUnsupportedKnown()
            && !TurnipLogic.evaluateVariantMismatch(unsupported, TurnipLogic.FAMILY_TURNIP, "Standard", "", "").hasMismatch(),
            "unsupported device does not trigger variant mismatch false positive");
        check(!TurnipLogic.evaluateVariantMismatch(null, TurnipLogic.FAMILY_TURNIP, "Standard", "", "").hasMismatch(),
            "null recommendation + single side -> NONE");
        TurnipLogic.DeviceRecommendation panvkRec = TurnipLogic.recommendDevice(
            null, true, "Immortalis-G925 MC12", "MT6991", "", "", false, false);
        check(panvkRec.isSupported()
            && !TurnipLogic.evaluateVariantMismatch(
                panvkRec, TurnipLogic.FAMILY_PANVK, "PanVK-Universal", TurnipLogic.FAMILY_PANVK, "PanVK-Universal").hasMismatch()
            && !TurnipLogic.evaluateVariantMismatch(
                panvkRec, "", "", TurnipLogic.FAMILY_PANVK, "PanVK-Universal").hasMismatch(),
            "PanVK matched or System-Vulkan host + PanVK guest -> NONE");
        check(!TurnipLogic.evaluateVariantMismatch(
            panvkRec, TurnipLogic.FAMILY_TURNIP, "Standard", TurnipLogic.FAMILY_PANVK, "PanVK-Universal").hasMismatch(),
            "cross-family Host/Guest does not report same-family variant mismatch");
        check(TurnipLogic.formatMismatchSummary(TurnipLogic.VariantMismatch.NONE).isEmpty()
            && TurnipLogic.formatMismatchDiagnostic(TurnipLogic.VariantMismatch.NONE).isEmpty(),
            "NONE mismatch formats to empty strings");
        check(oxMismatch.sameAs(TurnipLogic.evaluateVariantMismatch(
            rec720, TurnipLogic.FAMILY_TURNIP, "710-720-Test", TurnipLogic.FAMILY_TURNIP, "Standard"))
            && !oxMismatch.sameAs(TurnipLogic.VariantMismatch.NONE),
            "VariantMismatch.sameAs compares all fields accurately");

        /* 4. Install-time variant warnings (Guest & Host) */
        TurnipLogic.VariantMismatch instGuestStd = TurnipLogic.evaluateInstallVariantWarning(
            rec720, false, TurnipLogic.FAMILY_TURNIP, "Standard", TurnipLogic.FAMILY_TURNIP, "710-720-Test");
        check(instGuestStd.kind == TurnipLogic.VariantMismatchKind.HOST_GUEST_AND_RECOMMENDED_MISMATCH
            && instGuestStd.guestNotRecommended && instGuestStd.hostGuestMismatch && !instGuestStd.hostNotRecommended,
            "installing Guest Standard when Host=710-720-Test warns on both rec and host");
        String warnGuestStdEn = TurnipLogic.formatInstallVariantWarning(instGuestStd, false);
        check(warnGuestStdEn.contains("Standard") && warnGuestStdEn.contains("Host") && warnGuestStdEn.contains("710-720-Test"),
            "EN install warning mentions Standard, Host, and 710-720-Test: " + warnGuestStdEn);
        I18n.setLanguage("zh-CN", Locale.SIMPLIFIED_CHINESE);
        String warnGuestStdZh = TurnipLogic.formatInstallVariantWarning(instGuestStd, false);
        check(warnGuestStdZh.contains("Standard") && warnGuestStdZh.contains("宿主") && warnGuestStdZh.contains("710-720-Test"),
            "ZH install warning mentions Standard, 宿主, and 710-720-Test: " + warnGuestStdZh);
        I18n.setLanguage("en", Locale.US);

        /* Installing Guest Standard when Host is Banners-AIO (different from rec 710-720-Test) */
        TurnipLogic.VariantMismatch instGuest3Way = TurnipLogic.evaluateInstallVariantWarning(
            rec720, false, TurnipLogic.FAMILY_TURNIP, "Standard", TurnipLogic.FAMILY_TURNIP, "Banners-AIO");
        String warn3Way = TurnipLogic.formatInstallVariantWarning(instGuest3Way, false);
        check(warn3Way.contains("Standard") && warn3Way.contains("710-720-Test") && warn3Way.contains("Banners-AIO"),
            "3-way install warning lists chosen, rec, and counterpart: " + warn3Way);

        /* Installing recommended Guest 710-720-Test when Host is already 710-720-Test -> no warning */
        TurnipLogic.VariantMismatch instGuestOk = TurnipLogic.evaluateInstallVariantWarning(
            rec720, false, TurnipLogic.FAMILY_TURNIP, "710-720-Test", TurnipLogic.FAMILY_TURNIP, "710-720-Test");
        check(!instGuestOk.hasMismatch() && TurnipLogic.formatInstallVariantWarning(instGuestOk, false).isEmpty(),
            "installing recommended Guest matching Host produces no warning");

        /* Installing recommended Guest 710-720-Test when Host is Standard -> counterpart warning only */
        TurnipLogic.VariantMismatch instGuestFix = TurnipLogic.evaluateInstallVariantWarning(
            rec720, false, TurnipLogic.FAMILY_TURNIP, "710-720-Test", TurnipLogic.FAMILY_TURNIP, "Standard");
        check(instGuestFix.kind == TurnipLogic.VariantMismatchKind.HOST_GUEST_MISMATCH
            && !instGuestFix.guestNotRecommended && instGuestFix.hostGuestMismatch,
            "installing recommended Guest when Host is Standard warns only on Host mismatch");
        String warnFix = TurnipLogic.formatInstallVariantWarning(instGuestFix, false);
        check(warnFix.contains("710-720-Test") && warnFix.contains("Standard") && !warnFix.contains("recommended variant"),
            "counterpart-only warning does not falsely claim chosen variant is unrecommended: " + warnFix);

        /* Installing Guest Standard with custom-imported Host (empty variant) -> rec warning only */
        TurnipLogic.VariantMismatch instGuestCustomHost = TurnipLogic.evaluateInstallVariantWarning(
            rec720, false, TurnipLogic.FAMILY_TURNIP, "Standard", TurnipLogic.FAMILY_TURNIP, "");
        check(instGuestCustomHost.kind == TurnipLogic.VariantMismatchKind.GUEST_NOT_RECOMMENDED
            && !instGuestCustomHost.hostGuestMismatch,
            "custom imported host + Guest Standard warns on rec mismatch only");

        /* Installing Host Standard when Guest is 710-720-Test */
        TurnipLogic.VariantMismatch instHostStd = TurnipLogic.evaluateInstallVariantWarning(
            rec720, true, TurnipLogic.FAMILY_TURNIP, "Standard", TurnipLogic.FAMILY_TURNIP, "710-720-Test");
        check(instHostStd.kind == TurnipLogic.VariantMismatchKind.HOST_GUEST_AND_RECOMMENDED_MISMATCH
            && instHostStd.hostNotRecommended && instHostStd.hostGuestMismatch && !instHostStd.guestNotRecommended,
            "installing Host Standard when Guest=710-720-Test warns on both rec and guest");
        check(TurnipLogic.formatInstallVariantWarning(instHostStd, true).contains("Guest"),
            "Host install warning references Guest counterpart");

        /* Installing Host Standard with no Guest -> HOST_NOT_RECOMMENDED */
        TurnipLogic.VariantMismatch instHostNoGuest = TurnipLogic.evaluateInstallVariantWarning(
            rec720, true, TurnipLogic.FAMILY_TURNIP, "Standard", "", "");
        check(instHostNoGuest.kind == TurnipLogic.VariantMismatchKind.HOST_NOT_RECOMMENDED,
            "installing Host Standard with no Guest warns HOST_NOT_RECOMMENDED");

        /* Cross-family & unsupported & empty install candidates -> NONE */
        check(!TurnipLogic.evaluateInstallVariantWarning(
            panvkRec, false, TurnipLogic.FAMILY_TURNIP, "Standard", "", "").hasMismatch(),
            "cross-family install candidate produces no variant warning (handled by family warning)");
        check(!TurnipLogic.evaluateInstallVariantWarning(
            unsupported, false, TurnipLogic.FAMILY_TURNIP, "Standard", "", "").hasMismatch(),
            "unsupported device with no host produces no variant warning");
        check(!TurnipLogic.evaluateInstallVariantWarning(
            rec720, false, TurnipLogic.FAMILY_TURNIP, "", TurnipLogic.FAMILY_TURNIP, "710-720-Test").hasMismatch(),
            "empty chosenVariant produces NONE");
    }

    private static void verifyOpenGlDriverShellGuardrails(String panvkCmd, String localInstallCmd, String resetCmd) throws Exception {
        java.nio.file.Path tmp = java.nio.file.Files.createTempDirectory("oronix-gldrv-test-");
        try {
            java.nio.file.Path bin = java.nio.file.Files.createDirectory(tmp.resolve("bin"));
            java.nio.file.Path gc = tmp.resolve("gc");
            java.nio.file.Path log = tmp.resolve("calls.log");
            java.nio.file.Path dryFile = tmp.resolve("dry.txt");
            java.nio.file.Path dryRcFile = tmp.resolve("dry.rc");

            String nixStub = "#!/bin/sh\n"
                + "printf 'nix %s\\n' \"$*\" >> " + log + "\n"
                + "case \"$*\" in\n"
                + "  *--dry-run*)\n"
                + "    cat " + dryFile + "\n"
                + "    if [ -f " + dryRcFile + " ]; then exit \"$(cat " + dryRcFile + ")\"; fi\n"
                + "    ;;\n"
                + "  *) printf '/nix/store/11111111111111111111111111111111-oronix-opengl-driver\\n' ;;\n"
                + "esac\n";
            String storeStub = "#!/bin/sh\nprintf 'nix-store %s\\n' \"$*\" >> " + log + "\n";
            java.nio.file.Files.write(bin.resolve("nix"), nixStub.getBytes(StandardCharsets.UTF_8));
            java.nio.file.Files.write(bin.resolve("nix-store"), storeStub.getBytes(StandardCharsets.UTF_8));
            bin.resolve("nix").toFile().setExecutable(true);
            bin.resolve("nix-store").toFile().setExecutable(true);

            String pScript = panvkCmd.replace("'/nix/var/nix/gcroots/oronix/nix-3/opengl-driver'", "'" + gc.resolve("opengl-driver") + "'");
            String lScript = localInstallCmd.replace("'/nix/var/nix/gcroots/oronix/nix-3/opengl-driver'", "'" + gc.resolve("opengl-driver") + "'");
            String rScript = resetCmd.replace("'/nix/var/nix/gcroots/oronix/nix-3/opengl-driver'", "'" + gc.resolve("opengl-driver") + "'");
            String relaxedOpts = "--option connect-timeout 15 --option stalled-download-timeout 30";

            /* 1. Reset to Mesa (buildEnv *-oronix-opengl-driver.drv) succeeds with relaxed timeouts on both commands */
            java.nio.file.Files.write(dryFile, (
                "this derivation will be built:\n"
                + "  /nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-oronix-opengl-driver.drv\n"
                + "this path will be fetched (10 MiB):\n"
                + "  /nix/store/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-mesa-26.0.0\n"
            ).getBytes(StandardCharsets.UTF_8));
            StringBuilder out1 = new StringBuilder();
            check(runStubSh(rScript, bin, out1) == 0, "F5: Reset to Mesa allows *-oronix-opengl-driver.drv");
            String calls1 = new String(java.nio.file.Files.readAllBytes(log), StandardCharsets.UTF_8);
            check(calls1.contains("nix build --dry-run") && calls1.contains(relaxedOpts)
                && calls1.contains("nix-store -r --option max-jobs 0 --option always-allow-substitutes true " + relaxedOpts)
                && calls1.contains("nix build --max-jobs 1 --offline"),
                "Reset to Mesa runs dry-run and nix-store -r max-jobs 0 with 15s/30s timeouts then --offline build: " + calls1);

            /* 2. PanVK buildEnv succeeds */
            java.nio.file.Files.deleteIfExists(log);
            java.nio.file.Files.write(dryFile, (
                "these 2 derivations will be built:\n"
                + "  /nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-builder.pl.drv\n"
                + "  /nix/store/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-oronix-opengl-driver-panvk-universal-panvk-kbase-v26.3.1.drv\n"
                + "this path will be fetched (5 MiB):\n"
                + "  /nix/store/cccccccccccccccccccccccccccccccc-panvk-oronix-universal-panvk-kbase-v26.3.1\n"
            ).getBytes(StandardCharsets.UTF_8));
            check(runStubSh(pScript, bin, new StringBuilder()) == 0, "PanVK buildEnv drv + builder.pl.drv succeeds");

            /* 3. Source compilation drv (*-panvk-oronix-*.drv) is refused BEFORE offline build (clean cache miss: 0 warnings) */
            java.nio.file.Files.deleteIfExists(log);
            java.nio.file.Files.write(dryFile, (
                "these 2 derivations will be built:\n"
                + "  /nix/store/cccccccccccccccccccccccccccccccc-panvk-oronix-universal-panvk-kbase-v26.3.1.drv\n"
                + "  /nix/store/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-oronix-opengl-driver-panvk-universal-panvk-kbase-v26.3.1.drv\n"
            ).getBytes(StandardCharsets.UTF_8));
            StringBuilder out3 = new StringBuilder();
            check(runStubSh(pScript, bin, out3) != 0, "F5: refuses on-device build of *-panvk-oronix-*.drv");
            check(out3.toString().contains("refusing on-device compilation of /nix/store/cccccccccccccccccccccccccccccccc-panvk-oronix-universal-panvk-kbase-v26.3.1.drv")
                && !out3.toString().contains("warning:"),
                "clean cache miss prints refusal without spurious warning lines: " + out3);
            String calls3 = new String(java.nio.file.Files.readAllBytes(log), StandardCharsets.UTF_8);
            check(!calls3.contains("--offline"), "refused drv never reaches nix build --max-jobs 1 --offline");

            /* 4. Prefetched local path:/nix/store?... Turnip buildEnv succeeds and passes relaxed timeouts to both dry-run and nix-store -r */
            java.nio.file.Files.deleteIfExists(log);
            java.nio.file.Files.write(dryFile, (
                "this derivation will be built:\n"
                + "  /nix/store/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-oronix-opengl-driver-turnip-standard-v27.0.0.drv\n"
                + "this path will be fetched (4 MiB):\n"
                + "  /nix/store/cccccccccccccccccccccccccccccccc-turnip-oronix-standard-v27.0.0\n"
            ).getBytes(StandardCharsets.UTF_8));
            check(runStubSh(lScript, bin, new StringBuilder()) == 0, "Prefetched local path:/nix/store?... Turnip buildEnv succeeds");
            String calls4 = new String(java.nio.file.Files.readAllBytes(log), StandardCharsets.UTF_8);
            check(calls4.contains("path:/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-source?narHash=")
                && calls4.contains("#opengl-driver-turnip-standard")
                && calls4.contains("nix build --dry-run --no-link --option flake-registry  --option always-allow-substitutes true " + relaxedOpts)
                && calls4.contains("nix-store -r --option max-jobs 0 --option always-allow-substitutes true " + relaxedOpts)
                && calls4.contains("nix build --max-jobs 1 --offline"),
                "local path flake target passes 15s/30s timeouts to BOTH dry-run and nix-store -r: " + calls4);

            /* 5. Refusing unallowlisted drv passes warning:/error: lines from $DRY to stderr (bounded to 6 lines) */
            java.nio.file.Files.deleteIfExists(log);
            java.nio.file.Files.write(dryFile, (
                "warning: unable to download 'https://honkai.cachix.org/abc.narinfo': Timeout was reached (28) Connection timed out after 15001 milliseconds\n"
                + "error: substituter 'https://honkai.cachix.org' failed\n"
                + "warning: retry 3\n"
                + "warning: retry 4\n"
                + "warning: retry 5\n"
                + "warning: retry 6\n"
                + "warning: retry 7 should be truncated\n"
                + "warning: retry 8 should be truncated\n"
                + "this derivation will be built:\n"
                + "  /nix/store/dddddddddddddddddddddddddddddddd-turnip-oronix-standard-v27.0.0.drv\n"
            ).getBytes(StandardCharsets.UTF_8));
            StringBuilder out5 = new StringBuilder();
            check(runStubSh(lScript, bin, out5) == 1, "local path flake refuses on-device build of *-turnip-oronix-*.drv");
            String err5 = out5.toString();
            check(err5.contains("warning: unable to download 'https://honkai.cachix.org/abc.narinfo': Timeout was reached (28)")
                && err5.contains("error: substituter 'https://honkai.cachix.org' failed")
                && err5.contains("warning: retry 6")
                && !err5.contains("retry 7 should be truncated")
                && !err5.contains("retry 8 should be truncated")
                && err5.contains("refusing on-device compilation of /nix/store/dddddddddddddddddddddddddddddddd-turnip-oronix-standard-v27.0.0.drv"),
                "refusal prints bounded warning/error diagnostics from $DRY before refusal line: " + err5);
            String calls5 = new String(java.nio.file.Files.readAllBytes(log), StandardCharsets.UTF_8);
            check(!calls5.contains("--offline"), "local path refused drv never reaches --offline build");

            /* 6. Non-zero dry-run failure preserves $DRY stderr and propagates exact exit code (1 and 137) */
            java.nio.file.Files.deleteIfExists(log);
            java.nio.file.Files.write(dryFile, (
                "warning: network unreachable\n"
                + "error: flake 'path:/nix/store/aaa' does not provide attribute 'opengl-driver-turnip-standard'\n"
            ).getBytes(StandardCharsets.UTF_8));
            java.nio.file.Files.write(dryRcFile, "1\n".getBytes(StandardCharsets.UTF_8));
            StringBuilder out6 = new StringBuilder();
            check(runStubSh(lScript, bin, out6) == 1, "dry-run exit 1 propagated");
            check(out6.toString().contains("error: flake 'path:/nix/store/aaa' does not provide attribute")
                && out6.toString().contains("warning: network unreachable"),
                "dry-run failure preserves $DRY output on stderr: " + out6);
            String calls6 = new String(java.nio.file.Files.readAllBytes(log), StandardCharsets.UTF_8);
            check(!calls6.contains("nix-store") && !calls6.contains("--offline"),
                "dry-run failure stops immediately");

            java.nio.file.Files.write(dryRcFile, "137\n".getBytes(StandardCharsets.UTF_8));
            StringBuilder out7 = new StringBuilder();
            check(runStubSh(lScript, bin, out7) == 137, "dry-run exit 137 (SIGKILL) propagated intact");
            check(out7.toString().contains("error: flake 'path:/nix/store/aaa'"),
                "dry-run 137 still flushes $DRY diagnostics to stderr");
            java.nio.file.Files.deleteIfExists(dryRcFile);
        } finally {
            deleteRec(tmp.toFile());
        }
    }

    private static int runStubSh(String script, java.nio.file.Path binDir, StringBuilder outBuf) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", script);
        pb.environment().put("PATH", binDir + ":" + pb.environment().getOrDefault("PATH", "/usr/bin:/bin"));
        pb.redirectErrorStream(true);
        Process p = pb.start();
        byte[] bytes = p.getInputStream().readAllBytes();
        if (outBuf != null) outBuf.append(new String(bytes, StandardCharsets.UTF_8));
        return p.waitFor();
    }

    private static void deleteRec(File f) {
        if (f == null) return;
        if (f.isDirectory() && !java.nio.file.Files.isSymbolicLink(f.toPath())) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRec(k);
        }
        f.delete();
    }

    private static void testPlanOneTapGpu() throws Exception {
        /* 1. 1-arg SysVk-first helper matches PanVK/Mali vs Adreno policy */
        check(TurnipLogic.shouldPreferSysVkBeforeCustomHost(TurnipLogic.FAMILY_PANVK),
            "1-arg shouldPreferSysVkBeforeCustomHost true for panvk");
        check(!TurnipLogic.shouldPreferSysVkBeforeCustomHost(TurnipLogic.FAMILY_TURNIP),
            "1-arg shouldPreferSysVkBeforeCustomHost false for turnip");
        check(!TurnipLogic.shouldPreferSysVkBeforeCustomHost(""),
            "1-arg shouldPreferSysVkBeforeCustomHost false for empty");

        /* Multi-family catalog with both Turnip (Adreno) and PanVK (Mali) */
        String multiCatalogJson = SAMPLE_DRIVERS_JSON.substring(0, SAMPLE_DRIVERS_JSON.lastIndexOf('}'))
            + ",\n"
            + "  \"families\": {\n"
            + "    \"panvk\": {\n"
            + "      \"displayName\": { \"en\": \"PanVK (Mali)\", \"zh-CN\": \"PanVK (Mali)\" },\n"
            + "      \"upstreamRepo\": \"qrzbing/oronix-packages\",\n"
            + "      \"libPrefix\": \"libvulkan_panfrost\",\n"
            + "      \"icdFileName\": \"panfrost_icd.aarch64.json\",\n"
            + "      \"kernelDevice\": \"/dev/mali0\",\n"
            + "      \"variants\": {\n"
            + "        \"Universal\": {\n"
            + "          \"slug\": \"universal\",\n"
            + "          \"flakeAttr\": \"panvk-universal\",\n"
            + "          \"openglDriverAttr\": \"opengl-driver-panvk-universal\",\n"
            + "          \"description\": { \"en\": \"Mali Valhall / CSF\" },\n"
            + "          \"fallbackOrder\": [\"Universal\"]\n"
            + "        }\n"
            + "      },\n"
            + "      \"latest\": {\n"
            + "        \"Universal\": {\n"
            + "          \"tag\": \"panvk-v26.3.1\", \"date\": \"2026-12-23\", \"slug\": \"universal\",\n"
            + "          \"flakeAttr\": \"panvk-universal\", \"openglDriverAttr\": \"opengl-driver-panvk-universal\",\n"
            + "          \"host\": {\"name\": \"PanVK-v26.3.1.zip\", \"url\": \"https://github.com/qrzbing/oronix-packages/releases/download/panvk-v26.3.1/PanVK-v26.3.1.zip\", \"sha256\": \"" + SHA_H_STD_NEW + "\", \"size\": 2100000, \"tag\": \"panvk-v26.3.1\", \"date\": \"2026-12-23\"},\n"
            + "          \"guest\": {\"name\": \"PanVK-v26.3.1-Linux.zip\", \"url\": \"https://github.com/qrzbing/oronix-packages/releases/download/panvk-v26.3.1/PanVK-v26.3.1-Linux.zip\", \"sha256\": \"" + SHA_G_STD_NEW + "\", \"size\": 2900000, \"tag\": \"panvk-v26.3.1\", \"date\": \"2026-12-23\"}\n"
            + "        }\n"
            + "      }\n"
            + "    }\n"
            + "  }\n"
            + "}\n";
        TurnipLogic.DriverCatalog catalog = TurnipLogic.parseDriversCatalog(multiCatalogJson, false);
        TurnipLogic.DeviceRecommendation recAdreno = TurnipLogic.DeviceRecommendation.supported(
            TurnipLogic.FAMILY_TURNIP, "Standard");
        TurnipLogic.DeviceRecommendation recPanvk = TurnipLogic.DeviceRecommendation.supported(
            TurnipLogic.FAMILY_PANVK, "Universal");

        /* 2. UNSUPPORTED_DEVICE cases */
        TurnipLogic.OneTapGpuPlan pNullRec = TurnipLogic.planOneTapGpu(
            null, catalog, GuestConfigLogic.HOST_GPU_MODE_AUTO, false, "", "", "", false, false, Collections.emptyList());
        check(pNullRec.actionType == TurnipLogic.OneTapActionType.UNSUPPORTED_DEVICE, "null rec -> UNSUPPORTED_DEVICE");

        TurnipLogic.OneTapGpuPlan pUnknown = TurnipLogic.planOneTapGpu(
            TurnipLogic.DeviceRecommendation.unknown(), catalog, GuestConfigLogic.HOST_GPU_MODE_AUTO,
            false, "", "", "", false, false, Collections.emptyList());
        check(pUnknown.actionType == TurnipLogic.OneTapActionType.UNSUPPORTED_DEVICE, "UNKNOWN rec -> UNSUPPORTED_DEVICE");

        TurnipLogic.OneTapGpuPlan pUnsup = TurnipLogic.planOneTapGpu(
            TurnipLogic.DeviceRecommendation.unsupported("powervr", "Unsupported PowerVR"), catalog,
            GuestConfigLogic.HOST_GPU_MODE_AUTO, false, "", "", "", false, false, Collections.emptyList());
        check(pUnsup.actionType == TurnipLogic.OneTapActionType.UNSUPPORTED_DEVICE, "UNSUPPORTED_KNOWN -> UNSUPPORTED_DEVICE");

        /* 3. HOST_DISABLED even when catalog is null */
        TurnipLogic.OneTapGpuPlan pOff = TurnipLogic.planOneTapGpu(
            recAdreno, null, GuestConfigLogic.HOST_GPU_MODE_OFF, false, "", "", "", false, false, Collections.emptyList());
        check(pOff.actionType == TurnipLogic.OneTapActionType.HOST_DISABLED && !pOff.needsHostAction,
            "HOST_GPU_MODE_OFF -> HOST_DISABLED");

        /* 4. NO_CATALOG cases */
        TurnipLogic.OneTapGpuPlan pNoCat = TurnipLogic.planOneTapGpu(
            recAdreno, null, GuestConfigLogic.HOST_GPU_MODE_AUTO, false, "", "", "", false, false, Collections.emptyList());
        check(pNoCat.actionType == TurnipLogic.OneTapActionType.NO_CATALOG, "null catalog -> NO_CATALOG");

        TurnipLogic.OneTapGpuPlan pMissingFam = TurnipLogic.planOneTapGpu(
            TurnipLogic.DeviceRecommendation.supported("nonexistent_gpu", "Std"), catalog,
            GuestConfigLogic.HOST_GPU_MODE_AUTO, false, "", "", "", false, false, Collections.emptyList());
        check(pMissingFam.actionType == TurnipLogic.OneTapActionType.NO_CATALOG, "missing family -> NO_CATALOG");

        /* 5. Adreno fresh device with mixed instances (Desktop running, CLI, custom ICD, non-Nix) */
        List<TurnipLogic.InstanceGpuCandidate> mixedInstances = Arrays.asList(
            new TurnipLogic.InstanceGpuCandidate("nix-1", "Desktop 1", true, GuestConfigLogic.BASE_PROFILE_DESKTOP, false, true, null),
            new TurnipLogic.InstanceGpuCandidate("nix-2", "CLI Box", true, GuestConfigLogic.BASE_PROFILE_CLI, false, false, null),
            new TurnipLogic.InstanceGpuCandidate("nix-3", "Custom ICD", true, GuestConfigLogic.BASE_PROFILE_DESKTOP, true, false, null),
            new TurnipLogic.InstanceGpuCandidate("root-1", "Ubuntu", false, GuestConfigLogic.BASE_PROFILE_DESKTOP, false, false, null)
        );
        TurnipLogic.OneTapGpuPlan pFresh = TurnipLogic.planOneTapGpu(
            recAdreno, catalog, GuestConfigLogic.HOST_GPU_MODE_AUTO,
            false, "", "", "", false, false, mixedInstances);
        check(pFresh.actionType == TurnipLogic.OneTapActionType.INSTALL_RECOMMENDED
            && TurnipLogic.FAMILY_TURNIP.equals(pFresh.familyId)
            && "Standard".equals(pFresh.targetVariant)
            && pFresh.targetHostAsset != null && pFresh.targetGuestRelease != null
            && pFresh.needsHostAction && !pFresh.hostActionIsUpdate && !pFresh.hostAlreadySysVk
            && pFresh.defaultSelectedInstanceCount == 1 && pFresh.runningSelectedInstanceCount == 1
            && pFresh.hasAnyMissing && !pFresh.hasAnyUpdate
            && pFresh.instanceItems.size() == 4,
            "Adreno fresh device plans Host + Desktop only, excludes CLI/custom_icd/non_nix");
        check(pFresh.instanceItems.get(0).defaultSelected && pFresh.instanceItems.get(0).needsAction
            && !pFresh.instanceItems.get(0).isUpdate && pFresh.instanceItems.get(0).skipReason.isEmpty()
            && "opengl-driver-turnip-standard".equals(pFresh.instanceItems.get(0).targetAttr),
            "desktop candidate selected for install");
        check(!pFresh.instanceItems.get(1).defaultSelected && pFresh.instanceItems.get(1).needsAction
            && "cli".equals(pFresh.instanceItems.get(1).skipReason),
            "CLI candidate without guest defaults unchecked with skipReason=cli");
        check(!pFresh.instanceItems.get(2).defaultSelected && !pFresh.instanceItems.get(2).needsAction
            && "custom_icd".equals(pFresh.instanceItems.get(2).skipReason),
            "custom vkIcd candidate excluded with skipReason=custom_icd");
        check(!pFresh.instanceItems.get(3).defaultSelected && !pFresh.instanceItems.get(3).needsAction
            && "non_nix".equals(pFresh.instanceItems.get(3).skipReason),
            "non-Nix candidate excluded with skipReason=non_nix");

        /* 6. Adreno host up-to-date + new desktop instance missing guest -> SYNC_AND_UPDATE */
        TurnipLogic.InstalledGuestInfo curGuest = new TurnipLogic.InstalledGuestInfo(
            TurnipLogic.FAMILY_TURNIP, "standard", "v27.0.0-20261223-r2", true);
        TurnipLogic.InstalledGuestInfo oldGuest = new TurnipLogic.InstalledGuestInfo(
            TurnipLogic.FAMILY_TURNIP, "standard", "v26.0.0-20260101", true);

        TurnipLogic.OneTapGpuPlan pSyncNew = TurnipLogic.planOneTapGpu(
            recAdreno, catalog, GuestConfigLogic.HOST_GPU_MODE_AUTO,
            true, TurnipLogic.FAMILY_TURNIP, "Standard", "v27.0.0-20261223-r2", false, false,
            Arrays.asList(
                new TurnipLogic.InstanceGpuCandidate("nix-1", "Desk Old", true, "desktop", false, false, curGuest),
                new TurnipLogic.InstanceGpuCandidate("nix-2", "Desk New", true, "desktop", false, false, null)
            ));
        check(pSyncNew.actionType == TurnipLogic.OneTapActionType.SYNC_AND_UPDATE
            && !pSyncNew.needsHostAction && pSyncNew.defaultSelectedInstanceCount == 1
            && pSyncNew.hasAnyMissing && !pSyncNew.hasAnyUpdate
            && "up_to_date".equals(pSyncNew.instanceItems.get(0).skipReason)
            && pSyncNew.instanceItems.get(1).defaultSelected,
            "Host up-to-date + new desktop instance -> SYNC_AND_UPDATE");

        /* 7. Adreno host outdated + CLI instance WITH existing outdated Guest -> both selected as updates */
        TurnipLogic.OneTapGpuPlan pOutdated = TurnipLogic.planOneTapGpu(
            recAdreno, catalog, GuestConfigLogic.HOST_GPU_MODE_AUTO,
            true, TurnipLogic.FAMILY_TURNIP, "Standard", "v26.0.0-20260101", false, false,
            Collections.singletonList(
                new TurnipLogic.InstanceGpuCandidate("cli-gpu", "CLI With GPU", true, "cli", false, false, oldGuest)
            ));
        check(pOutdated.actionType == TurnipLogic.OneTapActionType.SYNC_AND_UPDATE
            && pOutdated.needsHostAction && pOutdated.hostActionIsUpdate
            && pOutdated.defaultSelectedInstanceCount == 1
            && pOutdated.instanceItems.get(0).defaultSelected && pOutdated.instanceItems.get(0).isUpdate
            && pOutdated.hasAnyUpdate && !pOutdated.hasAnyMissing,
            "Host outdated + CLI with existing Guest both planned as updates");

        /* 8. Adreno host breaker tripped -> needsHostAction=true even with matching tag */
        TurnipLogic.OneTapGpuPlan pTripped = TurnipLogic.planOneTapGpu(
            recAdreno, catalog, GuestConfigLogic.HOST_GPU_MODE_AUTO,
            true, TurnipLogic.FAMILY_TURNIP, "Standard", "v27.0.0-20261223-r2", true, false,
            Collections.singletonList(
                new TurnipLogic.InstanceGpuCandidate("nix-1", "Desk", true, "desktop", false, false, curGuest)
            ));
        check(pTripped.needsHostAction && !pTripped.hostActionIsUpdate
            && pTripped.actionType == TurnipLogic.OneTapActionType.INSTALL_RECOMMENDED,
            "tripped Host triggers reinstall");

        /* 9. All up-to-date -> UP_TO_DATE (even with unchecked CLI instance) */
        TurnipLogic.OneTapGpuPlan pAllOk = TurnipLogic.planOneTapGpu(
            recAdreno, catalog, GuestConfigLogic.HOST_GPU_MODE_AUTO,
            true, TurnipLogic.FAMILY_TURNIP, "Standard", "v27.0.0-20261223-r2", false, false,
            Arrays.asList(
                new TurnipLogic.InstanceGpuCandidate("nix-1", "Desk", true, "desktop", false, false, curGuest),
                new TurnipLogic.InstanceGpuCandidate("nix-2", "CLI", true, "cli", false, false, null)
            ));
        check(pAllOk.actionType == TurnipLogic.OneTapActionType.UP_TO_DATE
            && !pAllOk.needsHostAction && pAllOk.defaultSelectedInstanceCount == 0
            && !pAllOk.hasAnyUpdate && !pAllOk.hasAnyMissing,
            "Host + Desktop up-to-date with unchecked CLI -> UP_TO_DATE");

        /* 10. Mali/PanVK in AUTO mode respects SysVk-first precedence */
        TurnipLogic.InstalledGuestInfo curPanvk = new TurnipLogic.InstalledGuestInfo(
            TurnipLogic.FAMILY_PANVK, "universal", "panvk-v26.3.1", true);
        TurnipLogic.OneTapGpuPlan pMaliSysVk = TurnipLogic.planOneTapGpu(
            recPanvk, catalog, GuestConfigLogic.HOST_GPU_MODE_AUTO,
            false, "", "", "", false, true,
            Collections.singletonList(
                new TurnipLogic.InstanceGpuCandidate("mali-1", "Mali Desk", true, "desktop", false, false, null)
            ));
        check(!pMaliSysVk.needsHostAction && pMaliSysVk.hostAlreadySysVk
            && pMaliSysVk.defaultSelectedInstanceCount == 1
            && pMaliSysVk.actionType == TurnipLogic.OneTapActionType.INSTALL_RECOMMENDED,
            "Mali AUTO + sysVkEligibleAndActive skips Host install and installs Guest");

        TurnipLogic.OneTapGpuPlan pMaliSysVkUpToDate = TurnipLogic.planOneTapGpu(
            recPanvk, catalog, GuestConfigLogic.HOST_GPU_MODE_AUTO,
            false, "", "", "", false, true,
            Collections.singletonList(
                new TurnipLogic.InstanceGpuCandidate("mali-1", "Mali Desk", true, "desktop", false, false, curPanvk)
            ));
        check(pMaliSysVkUpToDate.actionType == TurnipLogic.OneTapActionType.UP_TO_DATE
            && !pMaliSysVkUpToDate.needsHostAction && pMaliSysVkUpToDate.hostAlreadySysVk,
            "Mali AUTO + SysVk + Guest up-to-date -> UP_TO_DATE");

        TurnipLogic.OneTapGpuPlan pMaliNoSysVk = TurnipLogic.planOneTapGpu(
            recPanvk, catalog, GuestConfigLogic.HOST_GPU_MODE_AUTO,
            false, "", "", "", false, false, Collections.emptyList());
        check(pMaliNoSysVk.needsHostAction && !pMaliNoSysVk.hostAlreadySysVk
            && pMaliNoSysVk.actionType == TurnipLogic.OneTapActionType.INSTALL_RECOMMENDED,
            "Mali AUTO without SysVk needs Host PanVK install");

        TurnipLogic.OneTapGpuPlan pMaliCustom = TurnipLogic.planOneTapGpu(
            recPanvk, catalog, GuestConfigLogic.HOST_GPU_MODE_CUSTOM,
            false, "", "", "", false, true, Collections.emptyList());
        check(pMaliCustom.needsHostAction && !pMaliCustom.hostAlreadySysVk,
            "Mali CUSTOM mode still plans Host install even when SysVk is active");

        /* 11. HOST_GPU_MODE_SYSTEM skips Host action even on Adreno and still plans Guest sync */
        TurnipLogic.OneTapGpuPlan pSysMode = TurnipLogic.planOneTapGpu(
            recAdreno, catalog, GuestConfigLogic.HOST_GPU_MODE_SYSTEM,
            false, "", "", "", false, false,
            Collections.singletonList(
                new TurnipLogic.InstanceGpuCandidate("nix-1", "Desk", true, "desktop", false, false, oldGuest)
            ));
        check(!pSysMode.needsHostAction && pSysMode.hostAlreadySysVk
            && pSysMode.defaultSelectedInstanceCount == 1
            && pSysMode.actionType == TurnipLogic.OneTapActionType.SYNC_AND_UPDATE,
            "HOST_GPU_MODE_SYSTEM sets hostAlreadySysVk=true and still syncs outdated Guest");

        /* 12. Variant fallbackOrder resolution when recommended variant is absent from latest */
        String fallbackCatalogJson = "{\n"
            + "  \"schemaVersion\": 1,\n"
            + "  \"variants\": {\n"
            + "    \"8G2-OneUI\": { \"slug\": \"8g2-oneui\", \"fallbackOrder\": [\"8G2-OneUI\", \"Standard\"] },\n"
            + "    \"Standard\": { \"slug\": \"standard\", \"fallbackOrder\": [\"Standard\"] }\n"
            + "  },\n"
            + "  \"latest\": {\n"
            + "    \"Standard\": {\n"
            + "      \"tag\": \"v27.0.0\", \"date\": \"2026-12-23\", \"slug\": \"standard\",\n"
            + "      \"flakeAttr\": \"turnip-standard\", \"openglDriverAttr\": \"opengl-driver-turnip-standard\",\n"
            + "      \"host\": {\"name\": \"Turnip.zip\", \"url\": \"https://github.com/The412Banner/Banners-Turnip/releases/download/v27.0.0/Turnip.zip\", \"sha256\": \"" + SHA_H_STD_NEW + "\", \"size\": 1000, \"tag\": \"v27.0.0\"},\n"
            + "      \"guest\": {\"name\": \"Turnip-Linux.zip\", \"url\": \"https://github.com/The412Banner/Banners-Turnip/releases/download/v27.0.0/Turnip-Linux.zip\", \"sha256\": \"" + SHA_G_STD_NEW + "\", \"size\": 1000, \"tag\": \"v27.0.0\"}\n"
            + "    }\n"
            + "  }\n"
            + "}\n";
        TurnipLogic.DriverCatalog fbCatalog = TurnipLogic.parseDriversCatalog(fallbackCatalogJson, false);
        TurnipLogic.OneTapGpuPlan pFallback = TurnipLogic.planOneTapGpu(
            TurnipLogic.DeviceRecommendation.supported(TurnipLogic.FAMILY_TURNIP, "8G2-OneUI"),
            fbCatalog, GuestConfigLogic.HOST_GPU_MODE_AUTO, false, "", "", "", false, false, Collections.emptyList());
        check(pFallback.actionType == TurnipLogic.OneTapActionType.INSTALL_RECOMMENDED
            && "Standard".equals(pFallback.targetVariant) && pFallback.targetHostAsset != null,
            "planOneTapGpu resolves variant fallbackOrder when primary variant missing in latest");
    }

    private static void testLocalGuestHelpersAndRepackCommands() throws Exception {
        /* 1. nixOpenGlDriverGcRootPath */
        check(NixCommonLogic.DEFAULT_OPENGL_DRIVER_GCROOT_PATH.equals(TurnipLogic.nixOpenGlDriverGcRootPath(null))
            && NixCommonLogic.DEFAULT_OPENGL_DRIVER_GCROOT_PATH.equals(TurnipLogic.nixOpenGlDriverGcRootPath(""))
            && NixCommonLogic.DEFAULT_OPENGL_DRIVER_GCROOT_PATH.equals(TurnipLogic.nixOpenGlDriverGcRootPath("   ")),
            "nixOpenGlDriverGcRootPath maps null/blank to default-opengl-driver");
        check("/nix/var/nix/gcroots/oronix/nix-3/opengl-driver".equals(TurnipLogic.nixOpenGlDriverGcRootPath("nix-3"))
            && "/nix/var/nix/gcroots/oronix/my_box.1/opengl-driver".equals(TurnipLogic.nixOpenGlDriverGcRootPath("my_box.1")),
            "nixOpenGlDriverGcRootPath maps valid safeId to per-instance opengl-driver");
        for (String badId : Arrays.asList(".", "..", "a/b", "../evil", "nix 3", " nix-3 ", "a\tb", "a;id", "a".repeat(129))) {
            boolean threw = false;
            try { TurnipLogic.nixOpenGlDriverGcRootPath(badId); }
            catch (IllegalArgumentException e) { threw = true; }
            check(threw, "nixOpenGlDriverGcRootPath rejects invalid safeId: " + badId);
        }

        /* 2. isValidDriverToken */
        for (String ok : Arrays.asList("local", "a1b2c3d4", "a8xx", "v27.0.0-20261223-r2", "panvk-kbase-v26.3.1",
                "27.0+git_1", "a".repeat(96))) {
            check(TurnipLogic.isValidDriverToken(ok), "isValidDriverToken accepts: " + ok);
        }
        for (String bad : Arrays.asList(null, "", ".", "..", "-leading", "a/b", "a b", "a;id", "a\"b", "a$b",
                "中文", "a".repeat(97))) {
            check(!TurnipLogic.isValidDriverToken(bad), "isValidDriverToken rejects: " + bad);
        }

        /* 3. sanitizeLocalImportTag */
        check("a1b2c3d4".equals(TurnipLogic.sanitizeLocalImportTag("A1B2C3D4" + "0".repeat(56)))
            && "deadbeef".equals(TurnipLogic.sanitizeLocalImportTag("  sha256:DEADBEEF" + "f".repeat(56) + " "))
            && TurnipLogic.sanitizeLocalImportTag("short").isEmpty()
            && TurnipLogic.sanitizeLocalImportTag("z".repeat(64)).isEmpty()
            && TurnipLogic.sanitizeLocalImportTag(null).isEmpty()
            && TurnipLogic.sanitizeLocalImportTag("").isEmpty(),
            "sanitizeLocalImportTag normalizes SHA-256 to 8 lowercase hex chars");

        /* 4. sanitizeNixStoreFileName */
        String[][] fnCases = {
            { "Turnip-v27.0.0-Linux.zip", "driver.zip", "Turnip-v27.0.0-Linux.zip" },
            { "My Turnip Driver (测试) v27.zip", "driver.zip", "My_Turnip_Driver______v27.zip" },
            { "...---libvulkan_freedreno.so", "driver.so", "libvulkan_freedreno.so" },
            { "../dir/custom+1.so", "driver.so", "_dir_custom+1.so" },
            { "...", "fallback.zip", "fallback.zip" },
            { "---", "fallback.so", "fallback.so" },
            { "   ", "fallback.zip", "fallback.zip" },
            { "", "fallback.zip", "fallback.zip" },
            { null, "fallback.zip", "fallback.zip" },
            { null, "...", "driver.bin" },
            { null, null, "driver.bin" }
        };
        for (String[] tc : fnCases) {
            String got = TurnipLogic.sanitizeNixStoreFileName(tc[0], tc[1]);
            check(tc[2].equals(got),
                "sanitizeNixStoreFileName(" + tc[0] + ", " + tc[1] + ") -> " + tc[2] + " (got " + got + ")");
        }
        String longZip = TurnipLogic.sanitizeNixStoreFileName("a".repeat(120) + ".zip", "driver.zip");
        check(longZip.length() == 96 && longZip.endsWith(".zip"),
            "sanitizeNixStoreFileName caps >96 chars while preserving .zip: " + longZip.length());
        String longSo = TurnipLogic.sanitizeNixStoreFileName("b".repeat(120) + ".so", "driver.so");
        check(longSo.length() == 96 && longSo.endsWith(".so"),
            "sanitizeNixStoreFileName caps >96 chars while preserving .so: " + longSo.length());
        String longPlain = TurnipLogic.sanitizeNixStoreFileName("c".repeat(120), "driver.bin");
        check(longPlain.length() == 96, "sanitizeNixStoreFileName caps plain >96 chars");

        /* 5. inferLocalGuestFamilyHint (pure filename/zip-entry scan, zero ELF parsing) */
        check(TurnipLogic.FAMILY_TURNIP.equals(TurnipLogic.inferLocalGuestFamilyHint(
            Arrays.asList("freedreno_icd.aarch64.json", "libvulkan_freedreno.so"), "custom.zip")),
            "infers turnip from zip entries");
        check(TurnipLogic.FAMILY_PANVK.equals(TurnipLogic.inferLocalGuestFamilyHint(
            Arrays.asList("panfrost_icd.aarch64.json", "libvulkan_panfrost.so"), "custom.zip")),
            "infers panvk from zip entries");
        check(TurnipLogic.FAMILY_TURNIP.equals(TurnipLogic.inferLocalGuestFamilyHint(
            null, "Turnip-v27.0.0-A8xx-Linux.zip")),
            "infers turnip from filename");
        check(TurnipLogic.FAMILY_PANVK.equals(TurnipLogic.inferLocalGuestFamilyHint(
            Collections.emptyList(), "Mesa-PanVK-v26.3.1.zip")),
            "infers panvk from filename");
        check(TurnipLogic.inferLocalGuestFamilyHint(
            Arrays.asList("libvulkan_freedreno.so", "libvulkan_panfrost.so"), "aio.zip").isEmpty(),
            "ambiguous when zip contains both families");
        check(TurnipLogic.inferLocalGuestFamilyHint(
            Collections.singletonList("libvulkan_panfrost.so"), "turnip-renamed.zip").isEmpty(),
            "ambiguous when filename and zip entry conflict");
        check(TurnipLogic.inferLocalGuestFamilyHint(
            Arrays.asList("meta.json", "vulkan.so"), "custom_driver.zip").isEmpty(),
            "ambiguous when neither family matches");
        check(TurnipLogic.inferLocalGuestFamilyHint(null, null).isEmpty(), "null inputs -> empty hint");

        /* 6. CACHIX_MISS_REPACKABLE_MARKER & InstalledGuestInfo for local-<sha8> */
        check("ORONIX_CACHIX_MISS_REPACKABLE".equals(TurnipLogic.CACHIX_MISS_REPACKABLE_MARKER)
            && TurnipLogic.isCachixMissRepackable("err\nORONIX_CACHIX_MISS_REPACKABLE\n")
            && !TurnipLogic.isCachixMissRepackable("refusing on-device compilation of mesa.drv")
            && !TurnipLogic.isCachixMissRepackable(null),
            "isCachixMissRepackable detects marker accurately");

        TurnipLogic.DriverCatalog cat = TurnipLogic.parseDriversCatalog(SAMPLE_DRIVERS_JSON, false);
        TurnipLogic.InstalledGuestInfo localTurnip = TurnipLogic.parseInstalledGuestTurnipFromStorePath(
            "/nix/store/0123456789abcdef0123456789abcdef-oronix-opengl-driver-turnip-local-a1b2c3d4");
        check(localTurnip != null && localTurnip.isFlakeTurnip && localTurnip.isCustomLocal
            && !localTurnip.fromGlobalDefault
            && TurnipLogic.FAMILY_TURNIP.equals(localTurnip.family)
            && "local".equals(localTurnip.slug) && "a1b2c3d4".equals(localTurnip.tag)
            && localTurnip.variantName(cat).isEmpty()
            && "Turnip · Local (a1b2c3d4)".equals(localTurnip.displayName(cat)),
            "parses -oronix-opengl-driver-turnip-local-<sha8> with empty variantName and Local displayName");

        TurnipLogic.InstalledGuestInfo localPanvk = TurnipLogic.parseInstalledGuestTurnipFromStorePath(
            "/nix/store/0123456789abcdef0123456789abcdef-oronix-opengl-driver-panvk-local-deadbeef");
        check(localPanvk != null && localPanvk.isFlakeTurnip && localPanvk.isCustomLocal
            && TurnipLogic.FAMILY_PANVK.equals(localPanvk.family)
            && "local".equals(localPanvk.slug) && "deadbeef".equals(localPanvk.tag)
            && localPanvk.variantName(cat).isEmpty()
            && "PanVK · Local (deadbeef)".equals(localPanvk.displayName(cat)),
            "parses -oronix-opengl-driver-panvk-local-<sha8>");

        TurnipLogic.InstalledGuestInfo localNoTag = TurnipLogic.parseInstalledGuestTurnipFromStorePath(
            "/nix/store/0123456789abcdef0123456789abcdef-oronix-opengl-driver-turnip-local");
        check(localNoTag != null && localNoTag.isCustomLocal && localNoTag.tag.isEmpty()
            && "Turnip · Local".equals(localNoTag.displayName(cat)),
            "parses tagless -oronix-opengl-driver-turnip-local cleanly");

        TurnipLogic.InstalledGuestInfo fromGlobal = localTurnip.withFromGlobalDefault(true);
        check(fromGlobal.fromGlobalDefault && fromGlobal.isCustomLocal
            && "a1b2c3d4".equals(fromGlobal.tag) && !localTurnip.fromGlobalDefault
            && fromGlobal.withFromGlobalDefault(true) == fromGlobal,
            "withFromGlobalDefault returns copy with toggled flag without mutating original");

        /* Local import never triggers variant mismatch warnings */
        TurnipLogic.DeviceRecommendation rec720 = TurnipLogic.DeviceRecommendation.supported(
            TurnipLogic.FAMILY_TURNIP, "710-720-Test");
        check(!TurnipLogic.evaluateVariantMismatch(
            rec720, TurnipLogic.FAMILY_TURNIP, "710-720-Test",
            localTurnip.family, localTurnip.variantName(cat)).hasMismatch(),
            "local custom guest driver produces zero variant mismatch warnings");

        /* 7. Command builder argument validation & static invariants */
        String storePkgs = "/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-source";
        String globalFastCmd = TurnipLogic.buildFlakeOpenGlDriverInstallCmd(
            null, "path:" + storePkgs, "opengl-driver-turnip-a8xx", false, false);
        String globalAddRepackCmd = TurnipLogic.buildAddFixedAndFlakeRepackCmd(
            null, "path:" + storePkgs, "opengl-driver-turnip-a8xx", "/tmp/Turnip-v27.0.0-A8xx-Linux.zip");
        String instAddRepackCmd = TurnipLogic.buildAddFixedAndFlakeRepackCmd(
            "nix-3", "path:" + storePkgs, "opengl-driver-turnip-a8xx", "/tmp/Turnip-v27.0.0-A8xx-Linux.zip");
        String globalLocalZipCmd = TurnipLogic.buildGuestLocalRepackCmd(
            null, storePkgs, TurnipLogic.FAMILY_TURNIP, "local", "a1b2c3d4", "/tmp/custom_turnip.zip");
        String instLocalSoCmd = TurnipLogic.buildGuestLocalRepackCmd(
            "nix-3", storePkgs, TurnipLogic.FAMILY_PANVK, "local", "deadbeef", "/tmp/sub/libvulkan_panfrost.so");

        for (String cmd : Arrays.asList(globalFastCmd, globalAddRepackCmd, instAddRepackCmd, globalLocalZipCmd, instLocalSoCmd)) {
            check(!cmd.contains("--option fallback true"), "repack/fast cmd NEVER contains --option fallback true");
            check(cmd.contains("--option max-jobs 0") && cmd.contains("--max-jobs 1 --offline"),
                "repack/fast cmd enforces two-phase max-jobs 0 fetch + max-jobs 1 offline");
        }
        check(globalFastCmd.contains("'/nix/var/nix/gcroots/oronix/default-opengl-driver'")
            && globalAddRepackCmd.contains("'/nix/var/nix/gcroots/oronix/default-opengl-driver'")
            && globalLocalZipCmd.contains("'/nix/var/nix/gcroots/oronix/default-opengl-driver'"),
            "null safeIdOrNull targets default-opengl-driver across all command builders");
        check(instAddRepackCmd.contains("'/nix/var/nix/gcroots/oronix/nix-3/opengl-driver'")
            && instLocalSoCmd.contains("'/nix/var/nix/gcroots/oronix/nix-3/opengl-driver'"),
            "non-empty safeId targets per-instance opengl-driver");
        check(globalLocalZipCmd.contains("--impure") && globalLocalZipCmd.contains("mkGuestGpuDriver")
            && globalLocalZipCmd.contains("builtins.storePath") && globalLocalZipCmd.contains("nix-store --add-fixed sha256"),
            "buildGuestLocalRepackCmd invokes --impure mkGuestGpuDriver with builtins.storePath");

        /* Strict rejection matrix for buildGuestLocalRepackCmd & buildAddFixedAndFlakeRepackCmd */
        String[][] badLocalArgs = {
            { "../evil", storePkgs, "turnip", "local", "a1b2c3d4", "/tmp/a.zip" },
            { null, "/tmp/not-store", "turnip", "local", "a1b2c3d4", "/tmp/a.zip" },
            { null, "/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-a\"b", "turnip", "local", "a1b2c3d4", "/tmp/a.zip" },
            { null, "/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-a$b", "turnip", "local", "a1b2c3d4", "/tmp/a.zip" },
            { null, storePkgs, "nvidia", "local", "a1b2c3d4", "/tmp/a.zip" },
            { null, storePkgs, "TURNIP", "local", "a1b2c3d4", "/tmp/a.zip" },
            { null, storePkgs, "turnip", "-bad", "a1b2c3d4", "/tmp/a.zip" },
            { null, storePkgs, "turnip", "local", "../bad", "/tmp/a.zip" },
            { null, storePkgs, "turnip", "local", "a1b2c3d4", "/etc/passwd" },
            { null, storePkgs, "turnip", "local", "a1b2c3d4", "/tmp/../etc/passwd" },
            { null, storePkgs, "turnip", "local", "a1b2c3d4", "/tmp/a b.zip" },
            { null, storePkgs, "turnip", "local", "a1b2c3d4", "/tmp/a;id.zip" },
            { null, storePkgs, "turnip", "local", "a1b2c3d4", "/tmp/" },
            { null, storePkgs, "turnip", "local", "a1b2c3d4", "/tmp/a\0b.zip" }
        };
        for (String[] a : badLocalArgs) {
            boolean threw = false;
            try { TurnipLogic.buildGuestLocalRepackCmd(a[0], a[1], a[2], a[3], a[4], a[5]); }
            catch (IllegalArgumentException e) { threw = true; }
            check(threw, "buildGuestLocalRepackCmd rejects invalid arg combo: " + Arrays.toString(a));
        }
        for (String badStaged : Arrays.asList(null, "", "/etc/a.zip", "/tmp/../a.zip", "/tmp/a b.zip", "/tmp/a;id.zip")) {
            boolean threw = false;
            try {
                TurnipLogic.buildAddFixedAndFlakeRepackCmd(null, "path:" + storePkgs, "opengl-driver-turnip-a8xx", badStaged);
            } catch (IllegalArgumentException e) {
                threw = true;
            }
            check(threw, "buildAddFixedAndFlakeRepackCmd rejects unsafe stagedZipGuestPath: " + badStaged);
        }

        /* 8. Real /bin/sh execution tests with mock nix & nix-store */
        if (new File("/bin/sh").canExecute()) {
            for (String cmd : Arrays.asList(globalFastCmd, globalAddRepackCmd, instAddRepackCmd, globalLocalZipCmd, instLocalSoCmd)) {
                check(new ProcessBuilder("/bin/sh", "-n", "-c", cmd).start().waitFor() == 0,
                    "generated repack/fast script passes sh -n");
            }
            verifyDualPathAndLocalRepackShellBehavior(
                globalFastCmd, globalAddRepackCmd, instAddRepackCmd, globalLocalZipCmd, instLocalSoCmd);
        }
    }

    private static void verifyDualPathAndLocalRepackShellBehavior(
            String globalFastCmd, String globalAddRepackCmd, String instAddRepackCmd,
            String globalLocalZipCmd, String instLocalSoCmd) throws Exception {
        java.nio.file.Path tmp = java.nio.file.Files.createTempDirectory("oronix-repack-test-");
        try {
            java.nio.file.Path bin = java.nio.file.Files.createDirectory(tmp.resolve("bin"));
            java.nio.file.Path gcRootDir = tmp.resolve("gcroots");
            java.nio.file.Path log = tmp.resolve("calls.log");
            java.nio.file.Path dryFile = tmp.resolve("dry.txt");
            java.nio.file.Path outFile = tmp.resolve("out.txt");
            java.nio.file.Path addFixedFile = tmp.resolve("addfixed.txt");

            String nixStub = "#!/bin/sh\n"
                + "printf 'nix %s\\n' \"$*\" >> " + log + "\n"
                + "case \"$*\" in\n"
                + "  *--dry-run*) cat " + dryFile + " ;;\n"
                + "  *) cat " + outFile + " ;;\n"
                + "esac\n";
            String storeStub = "#!/bin/sh\n"
                + "printf 'nix-store %s\\n' \"$*\" >> " + log + "\n"
                + "case \"$1\" in\n"
                + "  --add-fixed) cat " + addFixedFile + " ;;\n"
                + "esac\n";
            java.nio.file.Files.write(bin.resolve("nix"), nixStub.getBytes(StandardCharsets.UTF_8));
            java.nio.file.Files.write(bin.resolve("nix-store"), storeStub.getBytes(StandardCharsets.UTF_8));
            bin.resolve("nix").toFile().setExecutable(true);
            bin.resolve("nix-store").toFile().setExecutable(true);

            java.nio.file.Path defGc = gcRootDir.resolve("default-opengl-driver");
            java.nio.file.Path instGc = gcRootDir.resolve("nix-3").resolve("opengl-driver");

            String fastScript = globalFastCmd.replace("'/nix/var/nix/gcroots/oronix/default-opengl-driver'", "'" + defGc + "'");
            String addGlobalScript = globalAddRepackCmd.replace("'/nix/var/nix/gcroots/oronix/default-opengl-driver'", "'" + defGc + "'");
            String addInstScript = instAddRepackCmd.replace("'/nix/var/nix/gcroots/oronix/nix-3/opengl-driver'", "'" + instGc + "'");
            String localGlobalScript = globalLocalZipCmd.replace("'/nix/var/nix/gcroots/oronix/default-opengl-driver'", "'" + defGc + "'");
            String localInstScript = instLocalSoCmd.replace("'/nix/var/nix/gcroots/oronix/nix-3/opengl-driver'", "'" + instGc + "'");

            /* A. Fast path Cachix hit -> pins default-opengl-driver */
            String outA = "/nix/store/11111111111111111111111111111111-oronix-opengl-driver-turnip-a8xx-v27.0.0";
            java.nio.file.Files.write(outFile, (outA + "\n").getBytes(StandardCharsets.UTF_8));
            java.nio.file.Files.write(dryFile, (
                "this derivation will be built:\n"
                + "  /nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-oronix-opengl-driver-turnip-a8xx-v27.0.0.drv\n"
                + "this path will be fetched (4 MiB):\n"
                + "  /nix/store/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-turnip-oronix-a8xx-v27.0.0\n"
            ).getBytes(StandardCharsets.UTF_8));
            java.nio.file.Files.deleteIfExists(log);
            StringBuilder bufA = new StringBuilder();
            check(runStubSh(fastScript, bin, bufA) == 0, "fast path Cachix hit succeeds: " + bufA);
            check(outA.equals(java.nio.file.Files.readSymbolicLink(defGc).toString()),
                "fast path pins default-opengl-driver atomically");

            /* B. Fast path Cachix miss on Turnip-*.zip.drv + turnip-oronix-a8xx-*.drv -> ORONIX_CACHIX_MISS_REPACKABLE */
            java.nio.file.Files.deleteIfExists(log);
            java.nio.file.Files.write(dryFile, (
                "these 3 derivations will be built:\n"
                + "  /nix/store/11111111111111111111111111111111-Turnip-v27.0.0-A8xx-Linux.zip.drv\n"
                + "  /nix/store/22222222222222222222222222222222-turnip-oronix-a8xx-v27.0.0.drv\n"
                + "  /nix/store/33333333333333333333333333333333-oronix-opengl-driver-turnip-a8xx-v27.0.0.drv\n"
            ).getBytes(StandardCharsets.UTF_8));
            StringBuilder bufB = new StringBuilder();
            check(runStubSh(fastScript, bin, bufB) == 1, "fast path Cachix miss exits 1");
            check(TurnipLogic.isCachixMissRepackable(bufB.toString()),
                "fast path Cachix miss on Turnip zip + turnip-oronix emits ORONIX_CACHIX_MISS_REPACKABLE: " + bufB);
            String callsB = new String(java.nio.file.Files.readAllBytes(log), StandardCharsets.UTF_8);
            check(!callsB.contains("nix-store") && !callsB.contains("--offline"),
                "fast path Cachix miss stops before nix-store -r and --offline");

            /* B2. Fast path Cachix miss on Mesa-PanVK / PanVK / panvk / turnip zip + driver drv -> ORONIX_CACHIX_MISS_REPACKABLE */
            String[][] repackableZips = {
                { "Mesa-PanVK-kbase-v26.3.1.zip.drv", "panvk-oronix-universal-v26.3.1.drv" },
                { "PanVK-v26.3.1-Linux.zip.drv", "panvk-oronix-universal-v26.3.1.drv" },
                { "panvk-v26.3.1-linux.zip.drv", "panvk-oronix-universal-v26.3.1.drv" },
                { "turnip-v27.0.0-linux.zip.drv", "turnip-oronix-standard-v27.0.0.drv" }
            };
            for (String[] pair : repackableZips) {
                java.nio.file.Files.deleteIfExists(log);
                java.nio.file.Files.write(dryFile, (
                    "these 2 derivations will be built:\n"
                    + "  /nix/store/11111111111111111111111111111111-" + pair[0] + "\n"
                    + "  /nix/store/22222222222222222222222222222222-" + pair[1] + "\n"
                ).getBytes(StandardCharsets.UTF_8));
                StringBuilder bufB2 = new StringBuilder();
                check(runStubSh(fastScript, bin, bufB2) == 1 && TurnipLogic.isCachixMissRepackable(bufB2.toString()),
                    "fast path Cachix miss on " + pair[0] + " emits ORONIX_CACHIX_MISS_REPACKABLE");
            }
            check(TurnipLogic.isFlakeAttrMissing(
                    "error: flake 'path:/nix/store/abc-source' does not provide attribute 'packages.aarch64-linux.opengl-driver-turnip-new'")
                && !TurnipLogic.isFlakeAttrMissing("error: network timeout")
                && !TurnipLogic.isFlakeAttrMissing(null),
                "isFlakeAttrMissing detects flake attr skew accurately");

            /* C. Fast path miss with mesa.drv alongside turnip-oronix-a8xx-*.drv (ALL orderings, incl. 2 repackable drvs before mesa.drv) -> NO marker! */
            String[] badCombos = {
                "these 4 derivations will be built:\n"
                    + "  /nix/store/11111111111111111111111111111111-Turnip-v27.0.0-A8xx-Linux.zip.drv\n"
                    + "  /nix/store/22222222222222222222222222222222-turnip-oronix-a8xx-v27.0.0.drv\n"
                    + "  /nix/store/99999999999999999999999999999999-mesa-26.0.0.drv\n"
                    + "  /nix/store/33333333333333333333333333333333-oronix-opengl-driver-turnip-a8xx-v27.0.0.drv\n",
                "these 3 derivations will be built:\n"
                    + "  /nix/store/99999999999999999999999999999999-mesa-26.0.0.drv\n"
                    + "  /nix/store/88888888888888888888888888888888-gcc-14.2.0.drv\n"
                    + "  /nix/store/22222222222222222222222222222222-turnip-oronix-a8xx-v27.0.0.drv\n"
            };
            for (int i = 0; i < badCombos.length; i++) {
                java.nio.file.Files.deleteIfExists(log);
                java.nio.file.Files.write(dryFile, badCombos[i].getBytes(StandardCharsets.UTF_8));
                StringBuilder bufC = new StringBuilder();
                check(runStubSh(fastScript, bin, bufC) == 1, "mesa.drv combo #" + i + " exits 1");
                check(!TurnipLogic.isCachixMissRepackable(bufC.toString())
                    && bufC.toString().contains("mesa-26.0.0.drv"),
                    "mesa.drv combo #" + i + " refuses mesa.drv and MUST NOT emit ORONIX_CACHIX_MISS_REPACKABLE: " + bufC);
            }

            /* D. buildAddFixedAndFlakeRepackCmd: happy path + closed allowlist rejections */
            java.nio.file.Files.write(addFixedFile,
                "/nix/store/55555555555555555555555555555555-Turnip-v27.0.0-A8xx-Linux.zip\n".getBytes(StandardCharsets.UTF_8));
            java.nio.file.Files.write(dryFile, (
                "these 2 derivations will be built:\n"
                + "  /nix/store/22222222222222222222222222222222-turnip-oronix-a8xx-v27.0.0.drv\n"
                + "  /nix/store/33333333333333333333333333333333-oronix-opengl-driver-turnip-a8xx-v27.0.0.drv\n"
                + "these 2 paths will be fetched (8 MiB):\n"
                + "  /nix/store/44444444444444444444444444444444-auto-patchelf-hook\n"
                + "  /nix/store/66666666666666666666666666666666-unzip-6.0\n"
            ).getBytes(StandardCharsets.UTF_8));
            java.nio.file.Files.deleteIfExists(log);
            StringBuilder bufD = new StringBuilder();
            check(runStubSh(addInstScript, bin, bufD) == 0, "buildAddFixedAndFlakeRepackCmd happy path succeeds: " + bufD);
            check(outA.equals(java.nio.file.Files.readSymbolicLink(instGc).toString()),
                "buildAddFixedAndFlakeRepackCmd pins per-instance opengl-driver");
            String callsD = new String(java.nio.file.Files.readAllBytes(log), StandardCharsets.UTF_8);
            check(callsD.contains("nix-store --add-fixed sha256 /tmp/Turnip-v27.0.0-A8xx-Linux.zip")
                && callsD.contains("nix-store -r --option max-jobs 0")
                && callsD.contains("/nix/store/44444444444444444444444444444444-auto-patchelf-hook")
                && callsD.contains("nix build --max-jobs 1 --offline")
                && !callsD.contains("--option fallback true"),
                "buildAddFixedAndFlakeRepackCmd runs add-fixed, max-jobs 0 fetch, then --max-jobs 1 --offline: " + callsD);

            /* D2. buildAddFixedAndFlakeRepackCmd rejects *.zip.drv, mesa.drv, gcc.drv */
            for (String badDrv : Arrays.asList(
                    "/nix/store/11111111111111111111111111111111-Turnip-v27.0.0-A8xx-Linux.zip.drv",
                    "/nix/store/99999999999999999999999999999999-mesa-26.0.0.drv",
                    "/nix/store/88888888888888888888888888888888-gcc-14.2.0.drv")) {
                java.nio.file.Files.deleteIfExists(log);
                java.nio.file.Files.write(dryFile, ("this derivation will be built:\n  " + badDrv + "\n").getBytes(StandardCharsets.UTF_8));
                StringBuilder bufBad = new StringBuilder();
                check(runStubSh(addGlobalScript, bin, bufBad) == 1
                    && !TurnipLogic.isCachixMissRepackable(bufBad.toString())
                    && bufBad.toString().contains("refusing on-device compilation of " + badDrv),
                    "buildAddFixedAndFlakeRepackCmd refuses " + badDrv + ": " + bufBad);
                String callsBad = new String(java.nio.file.Files.readAllBytes(log), StandardCharsets.UTF_8);
                check(!callsBad.contains("--offline") && !callsBad.contains("nix-store -r"),
                    "refused repack drv never calls nix-store -r or --offline");
            }

            /* E. buildGuestLocalRepackCmd: happy path (.zip -> global default, .so -> per-instance) */
            String outLocalTurnip = "/nix/store/77777777777777777777777777777777-oronix-opengl-driver-turnip-local-a1b2c3d4";
            java.nio.file.Files.write(addFixedFile,
                "/nix/store/55555555555555555555555555555555-custom_turnip.zip\n".getBytes(StandardCharsets.UTF_8));
            java.nio.file.Files.write(outFile, (outLocalTurnip + "\n").getBytes(StandardCharsets.UTF_8));
            java.nio.file.Files.write(dryFile, (
                "these 3 derivations will be built:\n"
                + "  /nix/store/11111111111111111111111111111111-builder.pl.drv\n"
                + "  /nix/store/22222222222222222222222222222222-turnip-oronix-local-a1b2c3d4.drv\n"
                + "  /nix/store/33333333333333333333333333333333-oronix-opengl-driver-turnip-local-a1b2c3d4.drv\n"
                + "these 2 paths will be fetched (12 MiB):\n"
                + "  /nix/store/44444444444444444444444444444444-stdenv-no-cc\n"
                + "  /nix/store/66666666666666666666666666666666-auto-patchelf-hook\n"
            ).getBytes(StandardCharsets.UTF_8));
            java.nio.file.Files.deleteIfExists(log);
            StringBuilder bufE = new StringBuilder();
            check(runStubSh(localGlobalScript, bin, bufE) == 0, "buildGuestLocalRepackCmd global zip succeeds: " + bufE);
            check(outLocalTurnip.equals(java.nio.file.Files.readSymbolicLink(defGc).toString()),
                "buildGuestLocalRepackCmd pins default-opengl-driver");
            String callsE = new String(java.nio.file.Files.readAllBytes(log), StandardCharsets.UTF_8);
            check(callsE.contains("nix-store --add-fixed sha256 /tmp/custom_turnip.zip")
                && callsE.contains("nix build --impure --dry-run")
                && callsE.contains("(builtins.getFlake \"path:/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-source\").legacyPackages.aarch64-linux.mkGuestGpuDriver { family = \"turnip\"; slug = \"local\"; tag = \"a1b2c3d4\"; src = builtins.storePath \"/nix/store/55555555555555555555555555555555-custom_turnip.zip\"; }")
                && callsE.contains("nix-store -r --option max-jobs 0")
                && callsE.contains("/nix/store/44444444444444444444444444444444-stdenv-no-cc")
                && callsE.contains("nix build --impure --max-jobs 1 --offline --no-link --print-out-paths")
                && !callsE.contains("--option fallback true"),
                "buildGuestLocalRepackCmd executes exact add-fixed -> --impure dry-run -> max-jobs 0 fetch -> --impure --max-jobs 1 --offline: " + callsE);

            /* E2. PanVK standalone .so -> per-instance */
            String outLocalPanvk = "/nix/store/77777777777777777777777777777777-oronix-opengl-driver-panvk-local-deadbeef";
            java.nio.file.Files.write(addFixedFile,
                "/nix/store/55555555555555555555555555555555-libvulkan_panfrost.so\n".getBytes(StandardCharsets.UTF_8));
            java.nio.file.Files.write(outFile, (outLocalPanvk + "\n").getBytes(StandardCharsets.UTF_8));
            java.nio.file.Files.write(dryFile, (
                "these 2 derivations will be built:\n"
                + "  /nix/store/22222222222222222222222222222222-panvk-oronix-local-deadbeef.drv\n"
                + "  /nix/store/33333333333333333333333333333333-oronix-opengl-driver-panvk-local-deadbeef.drv\n"
            ).getBytes(StandardCharsets.UTF_8));
            java.nio.file.Files.deleteIfExists(log);
            check(runStubSh(localInstScript, bin, new StringBuilder()) == 0,
                "buildGuestLocalRepackCmd per-instance PanVK .so succeeds");
            check(outLocalPanvk.equals(java.nio.file.Files.readSymbolicLink(instGc).toString()),
                "buildGuestLocalRepackCmd pins per-instance PanVK opengl-driver");

            /* E3. buildGuestLocalRepackCmd rejects compilers, tools, *.zip.drv, auto-patchelf-hook.drv */
            for (String badDrv : Arrays.asList(
                    "/nix/store/99999999999999999999999999999999-mesa-26.0.0.drv",
                    "/nix/store/88888888888888888888888888888888-gcc-14.2.0.drv",
                    "/nix/store/77777777777777777777777777777777-llvm-19.1.0.drv",
                    "/nix/store/66666666666666666666666666666666-python3-3.12.8.drv",
                    "/nix/store/55555555555555555555555555555555-binutils-2.43.1.drv",
                    "/nix/store/33333333333333333333333333333333-unzip-6.0.drv",
                    "/nix/store/22222222222222222222222222222222-patchelf-0.15.0.drv",
                    "/nix/store/11111111111111111111111111111111-Turnip-v27.0.0-Linux.zip.drv",
                    "/nix/store/11111111111111111111111111111111-PanVK-v26.3.1-Linux.zip.drv",
                    "/nix/store/44444444444444444444444444444444-auto-patchelf-hook.drv")) {
                java.nio.file.Files.deleteIfExists(log);
                java.nio.file.Files.write(dryFile, ("this derivation will be built:\n  " + badDrv + "\n").getBytes(StandardCharsets.UTF_8));
                StringBuilder bufBad = new StringBuilder();
                check(runStubSh(localGlobalScript, bin, bufBad) == 1
                    && bufBad.toString().contains("refusing on-device compilation of " + badDrv),
                    "buildGuestLocalRepackCmd refuses " + badDrv);
                String callsBad = new String(java.nio.file.Files.readAllBytes(log), StandardCharsets.UTF_8);
                check(!callsBad.contains("--offline") && !callsBad.contains("nix-store -r"),
                    "refused local repack drv never reaches fetch or offline build");
            }

            /* E4. Strict POSIX allowlist rejects malformed nix-store --add-fixed outputs before --expr */
            for (String badSrc : Arrays.asList(
                    "/tmp/not-in-store",
                    "/nix/store/",
                    "/nix/store/abc/def",
                    "/nix/store/nodash",
                    "/nix/store/-leadingdash",
                    "/nix/store/trailingdash-",
                    "/nix/store/.dotprefix-foo",
                    "/nix/store/abc-foo\"injected",
                    "/nix/store/abc-foo'injected",
                    "/nix/store/abc-foo with space",
                    "/nix/store/abc-foo\ttab",
                    "/nix/store/abc-foo\rcr",
                    "/nix/store/abc-foo\\escape",
                    "/nix/store/abc-foo$var",
                    "/nix/store/abc-foo`id`",
                    "/nix/store/abc-foo;id",
                    "/nix/store/abc-foo|cat",
                    "/nix/store/abc-foo\n/nix/store/def-bar")) {
                java.nio.file.Files.deleteIfExists(log);
                java.nio.file.Files.write(addFixedFile, (badSrc + "\n").getBytes(StandardCharsets.UTF_8));
                StringBuilder bufSrc = new StringBuilder();
                check(runStubSh(localGlobalScript, bin, bufSrc) == 1,
                    "rejects malformed --add-fixed output: " + badSrc.replace("\n", "\\n").replace("\r", "\\r"));
                String callsSrc = new String(java.nio.file.Files.readAllBytes(log), StandardCharsets.UTF_8);
                check(!callsSrc.contains("nix build"), "malformed --add-fixed aborts before nix build");
            }
            /* Valid store path with . _ + - chars passes strict allowlist */
            java.nio.file.Files.write(addFixedFile,
                "/nix/store/55555555555555555555555555555555-Turnip_v27.0.0+r2-Linux.zip\n".getBytes(StandardCharsets.UTF_8));
            java.nio.file.Files.write(dryFile, (
                "these 2 derivations will be built:\n"
                + "  /nix/store/22222222222222222222222222222222-turnip-oronix-local-a1b2c3d4.drv\n"
                + "  /nix/store/33333333333333333333333333333333-oronix-opengl-driver-turnip-local-a1b2c3d4.drv\n"
            ).getBytes(StandardCharsets.UTF_8));
            java.nio.file.Files.deleteIfExists(log);
            check(runStubSh(localGlobalScript, bin, new StringBuilder()) == 0,
                "valid --add-fixed store path with ._+ - succeeds");
        } finally {
            deleteRec(tmp.toFile());
        }
    }

    private static void testGuestCatalogHistoryAndUpdates() throws Exception {
        /* Add a historical-only guest variant in releases[] to verify guestVariantNames() collects from both latest and releases */
        String histJson = SAMPLE_DRIVERS_JSON.replace(
            "\"guest\": []",
            "\"guest\": [{\"variant\": \"Legacy-Old\", \"slug\": \"legacy-old\", \"name\": \"Turnip-old-Linux.zip\", "
                + "\"url\": \"https://github.com/The412Banner/Banners-Turnip/releases/download/v27.0.0-20261223/Turnip-old-Linux.zip\", "
                + "\"sha256\": \"" + SHA_G_STD_NEW + "\", \"size\": 1000}]");
        TurnipLogic.DriverCatalog cat = TurnipLogic.parseDriversCatalog(histJson, false);
        TurnipLogic.DriverFamily turnipFam = cat.family(TurnipLogic.FAMILY_TURNIP);

        /* Public ReleaseEntry & DriverFamily.releases access */
        check(turnipFam.releases.size() == 2, "public DriverFamily.releases exposes 2 releases");
        TurnipLogic.ReleaseEntry r0 = turnipFam.releases.get(0);
        TurnipLogic.ReleaseEntry r1 = turnipFam.releases.get(1);
        check("v27.0.0-20261223-r2".equals(r0.tag) && !r0.prerelease
            && r0.hostAssets.size() == 2 && r0.guestAssets.size() == 1
            && r0.findHostAsset("Standard") != null
            && r0.findGuestAsset("Standard") != null
            && r0.findGuestAsset("NonExistent") == null,
            "public ReleaseEntry fields and findHostAsset/findGuestAsset work");
        check(r1.prerelease && r1.findGuestAsset("Legacy-Old") != null,
            "historical release guest asset lookup works");

        /* Symmetric guestVariantNames() */
        List<String> gNames = turnipFam.guestVariantNames();
        check(gNames.equals(Arrays.asList("Standard", "A8xx", "Banners-AIO", "8G2-OneUI", "710-720-Test", "Legacy-Old")),
            "guestVariantNames collects from latest and releases[].guestAssets symmetrically: " + gNames);
        check(cat.guestVariantNames().equals(gNames), "DriverCatalog.guestVariantNames delegates to turnip family");

        /* findGuestUpdate & findGuestUpdateAcrossFamilies */
        TurnipLogic.InstalledGuestInfo oldStd = new TurnipLogic.InstalledGuestInfo(
            TurnipLogic.FAMILY_TURNIP, "standard", "v26.0.0", true);
        TurnipLogic.InstalledGuestInfo curStd = new TurnipLogic.InstalledGuestInfo(
            TurnipLogic.FAMILY_TURNIP, "standard", "v27.0.0-20261223-r2", true);
        TurnipLogic.InstalledGuestInfo localStd = new TurnipLogic.InstalledGuestInfo(
            TurnipLogic.FAMILY_TURNIP, "local", "a1b2c3d4", true, true, false);
        TurnipLogic.InstalledGuestInfo legacyNonFlake = new TurnipLogic.InstalledGuestInfo(
            TurnipLogic.FAMILY_TURNIP, "standard", "v26.0.0", false);
        TurnipLogic.InstalledGuestInfo wrongFam = new TurnipLogic.InstalledGuestInfo(
            TurnipLogic.FAMILY_PANVK, "universal", "panvk-v26.0.0", true);
        TurnipLogic.InstalledGuestInfo unknownSlug = new TurnipLogic.InstalledGuestInfo(
            TurnipLogic.FAMILY_TURNIP, "unknown-var", "v1.0.0", true);

        TurnipLogic.VariantRelease upd = turnipFam.findGuestUpdate(oldStd);
        check(upd != null && "v27.0.0-20261223-r2".equals(upd.tag) && "Standard".equals(upd.variant),
            "findGuestUpdate detects newer release for outdated flake guest");
        check(cat.findGuestUpdateAcrossFamilies(oldStd) != null
            && "v27.0.0-20261223-r2".equals(cat.findGuestUpdateAcrossFamilies(oldStd).tag),
            "findGuestUpdateAcrossFamilies detects newer release");
        check(turnipFam.findGuestUpdate(curStd) == null && cat.findGuestUpdateAcrossFamilies(curStd) == null,
            "up-to-date guest produces null update");
        check(turnipFam.findGuestUpdate(localStd) == null && cat.findGuestUpdateAcrossFamilies(localStd) == null,
            "custom local guest never produces update nag");
        check(turnipFam.findGuestUpdate(legacyNonFlake) == null,
            "non-flake legacy guest produces null update");
        check(turnipFam.findGuestUpdate(wrongFam) == null,
            "wrong family guest produces null update");
        check(turnipFam.findGuestUpdate(unknownSlug) == null,
            "unknown slug produces null update");
        check(turnipFam.findGuestUpdate(null) == null && cat.findGuestUpdateAcrossFamilies(null) == null,
            "null installed guest produces null update");
    }

    private static void testPlanOneTapGpuGlobalDefault() throws Exception {
        String multiCatalogJson = SAMPLE_DRIVERS_JSON.substring(0, SAMPLE_DRIVERS_JSON.lastIndexOf('}'))
            + ",\n"
            + "  \"families\": {\n"
            + "    \"panvk\": {\n"
            + "      \"displayName\": { \"en\": \"PanVK (Mali)\", \"zh-CN\": \"PanVK (Mali)\" },\n"
            + "      \"upstreamRepo\": \"qrzbing/oronix-packages\",\n"
            + "      \"libPrefix\": \"libvulkan_panfrost\",\n"
            + "      \"icdFileName\": \"panfrost_icd.aarch64.json\",\n"
            + "      \"kernelDevice\": \"/dev/mali0\",\n"
            + "      \"variants\": {\n"
            + "        \"Universal\": {\n"
            + "          \"slug\": \"universal\", \"flakeAttr\": \"panvk-universal\",\n"
            + "          \"openglDriverAttr\": \"opengl-driver-panvk-universal\",\n"
            + "          \"description\": { \"en\": \"Mali Valhall / CSF\" }, \"fallbackOrder\": [\"Universal\"]\n"
            + "        }\n"
            + "      },\n"
            + "      \"latest\": {\n"
            + "        \"Universal\": {\n"
            + "          \"tag\": \"panvk-v26.3.1\", \"date\": \"2026-12-23\", \"slug\": \"universal\",\n"
            + "          \"flakeAttr\": \"panvk-universal\", \"openglDriverAttr\": \"opengl-driver-panvk-universal\",\n"
            + "          \"host\": {\"name\": \"PanVK-v26.3.1.zip\", \"url\": \"https://github.com/qrzbing/oronix-packages/releases/download/panvk-v26.3.1/PanVK-v26.3.1.zip\", \"sha256\": \"" + SHA_H_STD_NEW + "\", \"size\": 2100000, \"tag\": \"panvk-v26.3.1\", \"date\": \"2026-12-23\"},\n"
            + "          \"guest\": {\"name\": \"PanVK-v26.3.1-Linux.zip\", \"url\": \"https://github.com/qrzbing/oronix-packages/releases/download/panvk-v26.3.1/PanVK-v26.3.1-Linux.zip\", \"sha256\": \"" + SHA_G_STD_NEW + "\", \"size\": 2900000, \"tag\": \"panvk-v26.3.1\", \"date\": \"2026-12-23\"}\n"
            + "        }\n"
            + "      }\n"
            + "    }\n"
            + "  }\n"
            + "}\n";
        TurnipLogic.DriverCatalog catalog = TurnipLogic.parseDriversCatalog(multiCatalogJson, false);
        TurnipLogic.DeviceRecommendation recAdreno = TurnipLogic.DeviceRecommendation.supported(
            TurnipLogic.FAMILY_TURNIP, "Standard");
        TurnipLogic.DeviceRecommendation recPanvk = TurnipLogic.DeviceRecommendation.supported(
            TurnipLogic.FAMILY_PANVK, "Universal");

        TurnipLogic.InstalledGuestInfo curGuest = new TurnipLogic.InstalledGuestInfo(
            TurnipLogic.FAMILY_TURNIP, "standard", "v27.0.0-20261223-r2", true);
        TurnipLogic.InstalledGuestInfo oldGuest = new TurnipLogic.InstalledGuestInfo(
            TurnipLogic.FAMILY_TURNIP, "standard", "v26.0.0", true);
        TurnipLogic.InstalledGuestInfo wrongVarGuest = new TurnipLogic.InstalledGuestInfo(
            TurnipLogic.FAMILY_TURNIP, "a8xx", "v27.0.0-20261223-r2", true);
        TurnipLogic.InstalledGuestInfo localGuest = new TurnipLogic.InstalledGuestInfo(
            TurnipLogic.FAMILY_TURNIP, "local", "a1b2c3d4", true, true, false);

        /* Verify 7-arg candidate defaults guestGpuMode from baseProfile */
        TurnipLogic.InstanceGpuCandidate cDesk7 = new TurnipLogic.InstanceGpuCandidate(
            "d1", "Desk", true, "desktop", false, false, null);
        TurnipLogic.InstanceGpuCandidate cCli7 = new TurnipLogic.InstanceGpuCandidate(
            "c1", "CLI", true, "cli", false, false, null);
        check(GuestConfigLogic.GUEST_GPU_MODE_DEFAULT.equals(cDesk7.guestGpuMode)
            && GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(cCli7.guestGpuMode),
            "7-arg InstanceGpuCandidate derives guestGpuMode from baseProfile");

        /* 1. Fresh Adreno device: no host, no global default, mixed modes */
        List<TurnipLogic.InstanceGpuCandidate> mixed = Arrays.asList(
            new TurnipLogic.InstanceGpuCandidate("nix-1", "Desk Default", true, "desktop", false, true, null, "default"),
            new TurnipLogic.InstanceGpuCandidate("nix-2", "CLI Mesa", true, "cli", false, false, null, "mesa"),
            new TurnipLogic.InstanceGpuCandidate("nix-3", "Desk OptOut", true, "desktop", false, false, null, "mesa"),
            new TurnipLogic.InstanceGpuCandidate("nix-4", "Custom ICD", true, "desktop", true, false, null, "default"),
            new TurnipLogic.InstanceGpuCandidate("root-1", "Ubuntu", false, "desktop", false, false, null, "default")
        );
        TurnipLogic.OneTapGpuPlan pFresh = TurnipLogic.planOneTapGpu(
            recAdreno, catalog, GuestConfigLogic.HOST_GPU_MODE_AUTO,
            false, "", "", "", false, false, mixed, null);
        check(pFresh.actionType == TurnipLogic.OneTapActionType.INSTALL_RECOMMENDED
            && pFresh.needsHostAction && !pFresh.hostActionIsUpdate
            && pFresh.needsGlobalGuestAction && !pFresh.globalGuestActionIsUpdate
            && !pFresh.hasCustomGlobalGuest && pFresh.currentGlobalGuestSummary.isEmpty()
            && pFresh.defaultFollowingInstanceCount == 1 && pFresh.pinnedOutdatedInstanceCount == 0
            && pFresh.defaultSelectedInstanceCount == 0 && pFresh.runningSelectedInstanceCount == 0
            && pFresh.hasAnyMissing && !pFresh.hasAnyUpdate,
            "fresh global-default plan installs Host + Global Default covering default-following instance");
        check("follows_default".equals(pFresh.instanceItems.get(0).skipReason)
            && !pFresh.instanceItems.get(0).needsAction && !pFresh.instanceItems.get(0).defaultSelected
            && !pFresh.instanceItems.get(0).switchToDefault
            && "default".equals(pFresh.instanceItems.get(0).guestGpuMode),
            "default-mode instance gets follows_default");
        check("cli".equals(pFresh.instanceItems.get(1).skipReason)
            && pFresh.instanceItems.get(1).needsAction && !pFresh.instanceItems.get(1).defaultSelected
            && pFresh.instanceItems.get(1).switchToDefault,
            "CLI mesa instance offers opt-in switchToDefault with skipReason=cli");
        check("mesa_opt_out".equals(pFresh.instanceItems.get(2).skipReason)
            && pFresh.instanceItems.get(2).needsAction && !pFresh.instanceItems.get(2).defaultSelected
            && pFresh.instanceItems.get(2).switchToDefault,
            "desktop mesa instance offers opt-in switchToDefault with skipReason=mesa_opt_out");
        check("custom_icd".equals(pFresh.instanceItems.get(3).skipReason)
            && !pFresh.instanceItems.get(3).needsAction,
            "custom_icd excluded");
        check("non_nix".equals(pFresh.instanceItems.get(4).skipReason)
            && !pFresh.instanceItems.get(4).needsAction,
            "non_nix excluded");

        /* 2. Host up-to-date + missing global default -> SYNC_AND_UPDATE */
        TurnipLogic.OneTapGpuPlan pHostOkNoGlobal = TurnipLogic.planOneTapGpu(
            recAdreno, catalog, GuestConfigLogic.HOST_GPU_MODE_AUTO,
            true, TurnipLogic.FAMILY_TURNIP, "Standard", "v27.0.0-20261223-r2", false, false,
            Collections.singletonList(cDesk7), null);
        check(pHostOkNoGlobal.actionType == TurnipLogic.OneTapActionType.SYNC_AND_UPDATE
            && !pHostOkNoGlobal.needsHostAction
            && pHostOkNoGlobal.needsGlobalGuestAction && !pHostOkNoGlobal.globalGuestActionIsUpdate
            && pHostOkNoGlobal.hasAnyMissing && !pHostOkNoGlobal.hasAnyUpdate,
            "Host up-to-date + missing Global Default -> SYNC_AND_UPDATE");

        /* 3. Host up-to-date + outdated global default -> SYNC_AND_UPDATE with globalGuestActionIsUpdate=true */
        TurnipLogic.OneTapGpuPlan pGlobalOutdated = TurnipLogic.planOneTapGpu(
            recAdreno, catalog, GuestConfigLogic.HOST_GPU_MODE_AUTO,
            true, TurnipLogic.FAMILY_TURNIP, "Standard", "v27.0.0-20261223-r2", false, false,
            Arrays.asList(cDesk7, new TurnipLogic.InstanceGpuCandidate("d2", "Desk 2", true, "desktop", false, false, null, "default")),
            oldGuest);
        check(pGlobalOutdated.actionType == TurnipLogic.OneTapActionType.SYNC_AND_UPDATE
            && pGlobalOutdated.needsGlobalGuestAction && pGlobalOutdated.globalGuestActionIsUpdate
            && pGlobalOutdated.hasAnyUpdate && !pGlobalOutdated.hasAnyMissing
            && pGlobalOutdated.defaultFollowingInstanceCount == 2
            && "v26.0.0 · Standard".equals(pGlobalOutdated.currentGlobalGuestSummary),
            "outdated Global Default sets globalGuestActionIsUpdate=true for all default followers");

        /* 4. Custom local Global Default respected (no nag -> UP_TO_DATE) */
        TurnipLogic.OneTapGpuPlan pCustomGlobal = TurnipLogic.planOneTapGpu(
            recAdreno, catalog, GuestConfigLogic.HOST_GPU_MODE_AUTO,
            true, TurnipLogic.FAMILY_TURNIP, "Standard", "v27.0.0-20261223-r2", false, false,
            Collections.singletonList(cDesk7), localGuest);
        check(pCustomGlobal.actionType == TurnipLogic.OneTapActionType.UP_TO_DATE
            && pCustomGlobal.hasCustomGlobalGuest && !pCustomGlobal.needsGlobalGuestAction
            && "Turnip · Local (a1b2c3d4)".equals(pCustomGlobal.currentGlobalGuestSummary),
            "custom local Global Default is respected without update nag");

        /* 5. Pinned instances: custom_local (opt-in), up_to_date, outdated (selected + switchToDefault), wrong variant (selected + switchToDefault) */
        List<TurnipLogic.InstanceGpuCandidate> pinnedMix = Arrays.asList(
            new TurnipLogic.InstanceGpuCandidate("p1", "Pinned Local", true, "desktop", false, false, localGuest, "pinned"),
            new TurnipLogic.InstanceGpuCandidate("p2", "Pinned Fresh", true, "desktop", false, false, curGuest, "pinned"),
            new TurnipLogic.InstanceGpuCandidate("p3", "Pinned Old", true, "desktop", false, true, oldGuest, "pinned"),
            new TurnipLogic.InstanceGpuCandidate("p4", "Pinned WrongVar", true, "desktop", false, false, wrongVarGuest, "pinned")
        );
        TurnipLogic.OneTapGpuPlan pPinned = TurnipLogic.planOneTapGpu(
            recAdreno, catalog, GuestConfigLogic.HOST_GPU_MODE_AUTO,
            true, TurnipLogic.FAMILY_TURNIP, "Standard", "v27.0.0-20261223-r2", false, false,
            pinnedMix, curGuest);
        check(pPinned.actionType == TurnipLogic.OneTapActionType.SYNC_AND_UPDATE
            && !pPinned.needsHostAction && !pPinned.needsGlobalGuestAction
            && pPinned.pinnedOutdatedInstanceCount == 2
            && pPinned.defaultSelectedInstanceCount == 2 && pPinned.runningSelectedInstanceCount == 1
            && pPinned.hasAnyUpdate && pPinned.hasAnyMissing,
            "outdated/mismatched pinned instances selected for zero-build switchToDefault");
        check("custom_local".equals(pPinned.instanceItems.get(0).skipReason)
            && pPinned.instanceItems.get(0).needsAction && !pPinned.instanceItems.get(0).defaultSelected
            && pPinned.instanceItems.get(0).switchToDefault,
            "pinned custom_local defaults unchecked with switchToDefault=true");
        check("up_to_date".equals(pPinned.instanceItems.get(1).skipReason)
            && !pPinned.instanceItems.get(1).needsAction && !pPinned.instanceItems.get(1).defaultSelected,
            "pinned up_to_date needs no action");
        check(pPinned.instanceItems.get(2).defaultSelected && pPinned.instanceItems.get(2).needsAction
            && pPinned.instanceItems.get(2).isUpdate && pPinned.instanceItems.get(2).switchToDefault,
            "pinned outdated instance selected as update + switchToDefault");
        check(pPinned.instanceItems.get(3).defaultSelected && pPinned.instanceItems.get(3).needsAction
            && !pPinned.instanceItems.get(3).isUpdate && pPinned.instanceItems.get(3).switchToDefault,
            "pinned wrong-variant instance selected as switch + switchToDefault");

        /* 6. All up-to-date with Global Default + CLI + Mesa + Pinned custom_local -> UP_TO_DATE */
        TurnipLogic.OneTapGpuPlan pAllOk = TurnipLogic.planOneTapGpu(
            recAdreno, catalog, GuestConfigLogic.HOST_GPU_MODE_AUTO,
            true, TurnipLogic.FAMILY_TURNIP, "Standard", "v27.0.0-20261223-r2", false, false,
            Arrays.asList(
                cDesk7, cCli7,
                new TurnipLogic.InstanceGpuCandidate("m1", "Desk Mesa", true, "desktop", false, false, null, "mesa"),
                new TurnipLogic.InstanceGpuCandidate("p1", "Pinned Local", true, "desktop", false, false, localGuest, "pinned")),
            curGuest);
        check(pAllOk.actionType == TurnipLogic.OneTapActionType.UP_TO_DATE
            && !pAllOk.needsHostAction && !pAllOk.needsGlobalGuestAction
            && pAllOk.defaultSelectedInstanceCount == 0 && pAllOk.defaultFollowingInstanceCount == 1,
            "Host + Global Default up-to-date with opt-out/custom_local instances -> UP_TO_DATE");

        /* 7. Mali/PanVK AUTO + SysVk active + missing global default -> INSTALL_RECOMMENDED */
        TurnipLogic.OneTapGpuPlan pMali = TurnipLogic.planOneTapGpu(
            recPanvk, catalog, GuestConfigLogic.HOST_GPU_MODE_AUTO,
            false, "", "", "", false, true,
            Collections.singletonList(cDesk7), null);
        check(pMali.actionType == TurnipLogic.OneTapActionType.INSTALL_RECOMMENDED
            && !pMali.needsHostAction && pMali.hostAlreadySysVk
            && pMali.needsGlobalGuestAction && !pMali.globalGuestActionIsUpdate,
            "Mali AUTO + SysVk skips Host and plans Global Default PanVK");

        /* 8. Zero Nix instances -> needsGlobalGuestAction=false */
        TurnipLogic.OneTapGpuPlan pNoNix = TurnipLogic.planOneTapGpu(
            recAdreno, catalog, GuestConfigLogic.HOST_GPU_MODE_AUTO,
            true, TurnipLogic.FAMILY_TURNIP, "Standard", "v27.0.0-20261223-r2", false, false,
            Collections.singletonList(new TurnipLogic.InstanceGpuCandidate("u1", "Ubuntu", false, "desktop", false, false, null)),
            null);
        check(pNoNix.actionType == TurnipLogic.OneTapActionType.UP_TO_DATE && !pNoNix.needsGlobalGuestAction,
            "zero Nix instances skips Global Default Guest action");
    }
}
