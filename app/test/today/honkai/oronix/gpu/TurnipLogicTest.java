package today.honkai.oronix.gpu;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import today.honkai.oronix.I18n;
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
        testHostFileNameZipAndElfValidation();
        testParseDriversCatalog();
        testJsonDrivenDeviceRulesAndFallback();
        testFlakeCommandsAndGcRootParsing();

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
        check(TurnipLogic.globalGpuBannerLabel(TurnipLogic.GpuState.MISSING_GUEST, true, "Turnip UBWC").contains("wl_shm"),
            "active dmabuf without guest still shows missing guest");

        I18n.setLanguage("zh-CN", Locale.SIMPLIFIED_CHINESE);
        check("wl_shm · 缺 Host".equals(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.MISSING_HOST)), "zh missing host");
        check("wl_shm · 缺 Guest".equals(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.MISSING_GUEST)), "zh missing guest");
        check("wl_shm · 驱动异常".equals(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.HOST_FAILED)), "zh host failed");
        I18n.setLanguage("en", Locale.US);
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

        /* ZIP entry selection */
        check("vulkan.ad07xx.so".equals(TurnipLogic.chooseTurnipZipEntry(
            Arrays.asList("meta.json", "vulkan.ad07xx.so", "other.so"), "vulkan.ad07xx.so")), "prefers meta.json libraryName");
        check("libvulkan_freedreno.so".equals(TurnipLogic.chooseTurnipZipEntry(
            Arrays.asList("meta.json", "freedreno_icd.aarch64.json", "libvulkan_freedreno.so"), "")), "picks freedreno so");
        check(TurnipLogic.chooseTurnipZipEntry(Arrays.asList("../libvulkan_freedreno.so", "meta.json"), "") == null,
            "rejects zip traversal");
        check(TurnipLogic.chooseTurnipZipEntry(Arrays.asList("a.so", "b.so"), "") == null,
            "rejects ambiguous non-vulkan so pair");

        /* Host Android Bionic ELF validation */
        byte[] glibcElf = new byte[128];
        glibcElf[0] = 0x7f; glibcElf[1] = 'E'; glibcElf[2] = 'L'; glibcElf[3] = 'F';
        glibcElf[4] = 2; glibcElf[5] = 1; glibcElf[16] = 3; glibcElf[18] = (byte) 183;
        byte[] glibcTag = "libc.so.6\0".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(glibcTag, 0, glibcElf, 80, glibcTag.length);
        check(TurnipLogic.validateHostTurnipElf(glibcElf, glibcElf.length) != null, "host rejects glibc .so");

        byte[] bionicNoSym = new byte[128];
        System.arraycopy(glibcElf, 0, bionicNoSym, 0, 64);
        byte[] libcTag = "libc.so\0".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(libcTag, 0, bionicNoSym, 70, libcTag.length);
        check(TurnipLogic.validateHostTurnipElf(bionicNoSym, bionicNoSym.length) != null,
            "host rejects bionic .so without Vulkan entry symbol");

        byte[] hostHmi = bionicNoSym.clone();
        byte[] hmiTag = "HMI\0".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(hmiTag, 0, hostHmi, 90, hmiTag.length);
        check(TurnipLogic.validateHostTurnipElf(hostHmi, hostHmi.length) == null, "host accepts bionic aarch64 .so with HMI");

        byte[] hostIcd = bionicNoSym.clone();
        byte[] icdTag = "vk_icdGetInstanceProcAddr\0".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(icdTag, 0, hostIcd, 90, icdTag.length);
        check(TurnipLogic.validateHostTurnipElf(hostIcd, hostIcd.length) == null,
            "host accepts bionic aarch64 .so with vk_icdGetInstanceProcAddr");

        byte[] hostX86 = hostHmi.clone(); hostX86[18] = 62;
        check(TurnipLogic.validateHostTurnipElf(hostX86, hostX86.length) != null, "host rejects x86_64 .so");
        byte[] hostExec = hostHmi.clone(); hostExec[16] = 2;
        check(TurnipLogic.validateHostTurnipElf(hostExec, hostExec.length) != null, "host rejects ET_EXEC");
        check(TurnipLogic.validateHostTurnipElf(new byte[]{ 'P', 'K', 3, 4 }, 4) != null, "host rejects zip bytes");
    }

    private static void testParseDriversCatalog() throws Exception {
        check(TurnipLogic.DRIVERS_MANIFEST_URL.equals(
            "https://raw.githubusercontent.com/qrzbing/oronix-packages/master/drivers/drivers.json"),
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
    }

    private static void testFlakeCommandsAndGcRootParsing() throws Exception {
        /* Attr allowlist validation */
        for (String ok : Arrays.asList(
                "opengl-driver-turnip-standard",
                "opengl-driver-turnip-a8xx",
                "opengl-driver-turnip-banners-aio",
                "opengl-driver-turnip-8g2-oneui",
                "opengl-driver-turnip-710-720-test")) {
            check(TurnipLogic.isValidOpenGlDriverAttr(ok), "accepts valid attr: " + ok);
        }
        for (String bad : Arrays.asList(
                null, "", "opengl-driver-turnip-", "opengl-driver", "turnip-standard",
                "opengl-driver-turnip-Standard", "opengl-driver-turnip-a;id",
                "opengl-driver-turnip-$(whoami)", "opengl-driver-turnip-a/b",
                "opengl-driver-turnip-a b", "opengl-driver-turnip-" + "a".repeat(50))) {
            check(!TurnipLogic.isValidOpenGlDriverAttr(bad), "rejects invalid attr: " + bad);
        }

        /* Flake install command */
        String installCmd = TurnipLogic.buildFlakeOpenGlDriverInstallCmd(
            "nix-3", NixCommonLogic.ORONIX_PACKAGES_FLAKE_URL, "opengl-driver-turnip-8g2-oneui");
        check(installCmd.contains("--max-jobs 1 --no-link --print-out-paths"), "flake cmd uses nix build flags");
        check(installCmd.contains("'github:qrzbing/oronix-packages#opengl-driver-turnip-8g2-oneui'"),
            "flake cmd quotes flakeRef#attr");
        check(installCmd.contains("/nix/var/nix/gcroots/oronix/nix-3"), "flake cmd targets instance gcroot dir");
        check(installCmd.contains("ln -sfn \"$1\" \"$GC/opengl-driver\""), "flake cmd atomically pins opengl-driver");

        /* Reset to Mesa command */
        String resetCmd = TurnipLogic.buildResetOpenGlDriverToMesaCmd("nix-3");
        check(resetCmd.contains("--max-jobs 1 --no-link --print-out-paths"), "reset cmd uses nix build flags");
        check(resetCmd.contains("path:/etc/oronix/flake#opengl-driver"), "reset cmd builds stock Mesa opengl-driver");
        check(resetCmd.contains("ln -sfn \"$1\" \"$GC/opengl-driver\""), "reset cmd atomically pins opengl-driver");

        if (new File("/bin/sh").canExecute()) {
            check(new ProcessBuilder("/bin/sh", "-n", "-c", installCmd).start().waitFor() == 0,
                "flake install cmd passes sh -n");
            check(new ProcessBuilder("/bin/sh", "-n", "-c", resetCmd).start().waitFor() == 0,
                "reset mesa cmd passes sh -n");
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
}
