package today.honkai.oronix;

import java.io.File;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Pure-JVM unit tests for TurnipLogic (zero Android or JUnit dependencies). */
public final class TurnipLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) {
        File i18nDir = new File("build/i18n-assets/i18n");
        if (i18nDir.isDirectory()) {
            I18n.initFromDirectory(i18nDir, I18n.TAG_EN, Locale.US);
        }

        testOronixTurnipIcdDetection();
        testGpuBadgeClassifierMatrix();
        testGlobalGpuClassifierAndLabels();
        testGuestTurnipSyncStateMachine();
        testOpenGlDriverCmdAndHostFileName();
        testSamsung8G2OneUiAndFallback();
        testGithubMirrorMigrationAndCandidates();
        testMirrorCooldown();
        testRateLimitHeaders();
        testAtomAndExpandedAssetsParsers();
        testSelectDualTurnipPair();
        testClassifyDualInstallAction();
        testShouldOfferDualSetupAndNonAdreno();

        System.out.println("TurnipLogicTest: " + passed + " checks passed");
    }

    private static void testOronixTurnipIcdDetection() {
        String mesaPath = "/nix/store/aaa111-mesa-25.0.0/share/vulkan/icd.d/freedreno_icd.aarch64.json";
        String mesaJson = "{\"file_format_version\":\"1.0.0\",\"ICD\":{\"library_path\":\"/nix/store/aaa111-mesa-25.0.0/lib/libvulkan_freedreno.so\",\"api_version\":\"1.4.300\"}}";
        check(!TurnipLogic.isOronixTurnipIcd(false, mesaPath, mesaJson),
            "rejects upstream pkgs.mesa DRM-only freedreno ICD");

        String oronixPath = "/nix/store/bbb222-turnip-oronix-local/share/vulkan/icd.d/freedreno_icd.aarch64.json";
        String oronixJson = "{\"file_format_version\":\"1.0.0\",\"ICD\":{\"library_path\":\"/nix/store/bbb222-turnip-oronix-local/lib/libvulkan_freedreno.so\",\"api_version\":\"1.4.370\"}}";
        check(TurnipLogic.isOronixTurnipIcd(true, mesaPath, mesaJson),
            "accepts when .oronix-turnip marker exists");
        check(TurnipLogic.isOronixTurnipIcd(false, oronixPath, ""),
            "accepts resolved path containing -turnip-oronix-");
        check(TurnipLogic.isOronixTurnipIcd(false, "/run/opengl-driver/share/vulkan/icd.d/freedreno_icd.aarch64.json", oronixJson),
            "accepts JSON library_path containing -turnip-oronix-");
        check(!TurnipLogic.isOronixTurnipIcd(false, null, null),
            "rejects null path and null json");
        check(!TurnipLogic.isOronixTurnipIcd(false, "/run/opengl-driver/icd.json", "{not json"),
            "rejects malformed json without marker");
    }

    private static void testGpuBadgeClassifierMatrix() {
        /* 1. SW_SHM: Host missing + Guest none + not built-in */
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.MISSING, TurnipLogic.GuestTurnipSource.NONE, false, false, true)
            == TurnipLogic.GpuState.SW_SHM, "no host, no guest -> SW_SHM");

        /* 2. MISSING_HOST: Host missing + Guest shared / instance / custom / built-in */
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.MISSING, TurnipLogic.GuestTurnipSource.SHARED, true, false, true)
            == TurnipLogic.GpuState.MISSING_HOST, "missing host + built-in shared guest -> MISSING_HOST");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.MISSING, TurnipLogic.GuestTurnipSource.SHARED, false, true, true)
            == TurnipLogic.GpuState.MISSING_HOST, "missing host + dirty shared guest -> MISSING_HOST");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.MISSING, TurnipLogic.GuestTurnipSource.INSTANCE_OVERRIDE, true, false, false)
            == TurnipLogic.GpuState.MISSING_HOST, "missing host + instance override -> MISSING_HOST");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.MISSING, TurnipLogic.GuestTurnipSource.CUSTOM_ICD, false, false, true)
            == TurnipLogic.GpuState.MISSING_HOST, "missing host + custom icd -> MISSING_HOST");

        /* 3. HOST_API_UNSUPPORTED: API < 29 */
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.API_UNSUPPORTED, TurnipLogic.GuestTurnipSource.SHARED, true, false, true)
            == TurnipLogic.GpuState.HOST_API_UNSUPPORTED, "api<29 -> HOST_API_UNSUPPORTED");

        /* 4. HOST_FAILED: Host blocked or runtime failed */
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.BLOCKED, TurnipLogic.GuestTurnipSource.SHARED, true, false, true)
            == TurnipLogic.GpuState.HOST_FAILED, "blocked host -> HOST_FAILED");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.RUNTIME_FAILED, TurnipLogic.GuestTurnipSource.SHARED, true, false, true)
            == TurnipLogic.GpuState.HOST_FAILED, "runtime failed host -> HOST_FAILED");

        /* 5. MISSING_GUEST: Host ready/active + no guest */
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.READY_IDLE, TurnipLogic.GuestTurnipSource.NONE, false, false, true)
            == TurnipLogic.GpuState.MISSING_GUEST, "ready host + no guest -> MISSING_GUEST");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.ACTIVE_DMABUF, TurnipLogic.GuestTurnipSource.NONE, false, false, true)
            == TurnipLogic.GpuState.MISSING_GUEST, "active host + no guest -> MISSING_GUEST");

        /* 6. GUEST_PENDING_SYNC: Host ready/active + guest dirty or not built in */
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.READY_IDLE, TurnipLogic.GuestTurnipSource.SHARED, false, true, true)
            == TurnipLogic.GpuState.GUEST_PENDING_SYNC, "ready host + guest not built in -> GUEST_PENDING_SYNC");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.ACTIVE_DMABUF, TurnipLogic.GuestTurnipSource.SHARED, true, true, true)
            == TurnipLogic.GpuState.GUEST_PENDING_SYNC, "active host + guest upgraded dirty -> GUEST_PENDING_SYNC");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.READY_IDLE, TurnipLogic.GuestTurnipSource.NONE, true, true, true)
            == TurnipLogic.GpuState.GUEST_PENDING_SYNC, "ready host + guest removed dirty -> GUEST_PENDING_SYNC");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.READY_IDLE, TurnipLogic.GuestTurnipSource.INSTANCE_OVERRIDE, false, false, true)
            == TurnipLogic.GpuState.GUEST_PENDING_SYNC, "ready host + instance override not built in -> GUEST_PENDING_SYNC");

        /* 7. TURNIP_ZINK: Host ready/active + Guest built-in clean or custom ICD + Zink ON */
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.READY_IDLE, TurnipLogic.GuestTurnipSource.SHARED, true, false, true)
            == TurnipLogic.GpuState.TURNIP_ZINK, "ready host + clean guest + zink -> TURNIP_ZINK");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.ACTIVE_DMABUF, TurnipLogic.GuestTurnipSource.INSTANCE_OVERRIDE, true, false, true)
            == TurnipLogic.GpuState.TURNIP_ZINK, "active host + clean override + zink -> TURNIP_ZINK");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.ACTIVE_DMABUF, TurnipLogic.GuestTurnipSource.CUSTOM_ICD, false, false, true)
            == TurnipLogic.GpuState.TURNIP_ZINK, "active host + custom icd + zink -> TURNIP_ZINK");

        /* 8. TURNIP_VULKAN: Host ready/active + Guest ready + Zink OFF */
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.ACTIVE_DMABUF, TurnipLogic.GuestTurnipSource.SHARED, true, false, false)
            == TurnipLogic.GpuState.TURNIP_VULKAN, "active host + clean guest + no zink -> TURNIP_VULKAN");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.READY_IDLE, TurnipLogic.GuestTurnipSource.CUSTOM_ICD, false, false, false)
            == TurnipLogic.GpuState.TURNIP_VULKAN, "ready host + custom icd + no zink -> TURNIP_VULKAN");
    }

    private static void testGlobalGpuClassifierAndLabels() {
        check(TurnipLogic.classifyGlobalGpu(TurnipLogic.HostGpuState.MISSING, false, false, false, false, true)
            == TurnipLogic.GpuState.SW_SHM, "global: neither installed -> SW_SHM");
        check(TurnipLogic.classifyGlobalGpu(TurnipLogic.HostGpuState.MISSING, true, false, false, false, true)
            == TurnipLogic.GpuState.MISSING_HOST, "global: shared guest only -> MISSING_HOST");
        check(TurnipLogic.classifyGlobalGpu(TurnipLogic.HostGpuState.READY_IDLE, false, false, false, false, true)
            == TurnipLogic.GpuState.MISSING_GUEST, "global: host only -> MISSING_GUEST");
        check(TurnipLogic.classifyGlobalGpu(TurnipLogic.HostGpuState.READY_IDLE, true, false, false, true, true)
            == TurnipLogic.GpuState.GUEST_PENDING_SYNC, "global: host ready + all instances dirty -> GUEST_PENDING_SYNC");
        check(TurnipLogic.classifyGlobalGpu(TurnipLogic.HostGpuState.READY_IDLE, true, false, true, true, true)
            == TurnipLogic.GpuState.TURNIP_ZINK, "global: host ready + at least one instance ready -> TURNIP_ZINK");
        check(TurnipLogic.classifyGlobalGpu(TurnipLogic.HostGpuState.READY_IDLE, true, false, false, false, true)
            == TurnipLogic.GpuState.TURNIP_ZINK, "global: host + shared guest with 0 instances -> TURNIP_ZINK");
        check(TurnipLogic.classifyGlobalGpu(TurnipLogic.HostGpuState.BLOCKED, true, false, true, false, true)
            == TurnipLogic.GpuState.HOST_FAILED, "global: blocked host -> HOST_FAILED");
        check(TurnipLogic.classifyGlobalGpu(TurnipLogic.HostGpuState.API_UNSUPPORTED, true, false, true, false, true)
            == TurnipLogic.GpuState.HOST_API_UNSUPPORTED, "global: api<29 -> HOST_API_UNSUPPORTED");

        /* Labels in English & Chinese */
        I18n.setLanguage("en", Locale.US);
        check("Turnip + Zink".equals(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.TURNIP_ZINK)), "en TURNIP_ZINK");
        check("Turnip".equals(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.TURNIP_VULKAN)), "en TURNIP_VULKAN");
        check("wl_shm".equals(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.SW_SHM)), "en SW_SHM");
        check(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.GUEST_PENDING_SYNC).contains("Turnip"), "en pending sync");
        check(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.MISSING_HOST).contains("wl_shm"), "en missing host");
        check(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.MISSING_GUEST).contains("wl_shm"), "en missing guest");
        check(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.HOST_FAILED).contains("wl_shm"), "en host failed");
        check("Turnip UBWC".equals(TurnipLogic.globalGpuBannerLabel(TurnipLogic.GpuState.TURNIP_ZINK, true, "Turnip UBWC")),
            "active dmabuf banner uses UBWC detail");
        check(TurnipLogic.globalGpuBannerLabel(TurnipLogic.GpuState.MISSING_GUEST, true, "Turnip UBWC").contains("wl_shm"),
            "active dmabuf without guest still shows missing guest");

        I18n.setLanguage("zh-CN", Locale.SIMPLIFIED_CHINESE);
        check("Turnip · 待同步".equals(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.GUEST_PENDING_SYNC)), "zh pending sync");
        check("wl_shm · 缺 Host".equals(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.MISSING_HOST)), "zh missing host");
        check("wl_shm · 缺 Guest".equals(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.MISSING_GUEST)), "zh missing guest");
        check("wl_shm · 驱动异常".equals(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.HOST_FAILED)), "zh host failed");
        I18n.setLanguage("en", Locale.US);
    }

    private static void testGuestTurnipSyncStateMachine() {
        String sha1 = "1".repeat(64);
        String sha2 = "2".repeat(64);

        /* Before runtime installed -> always CLEAN */
        check(TurnipLogic.classifyGuestTurnipSync(sha1, "none", false, false) == TurnipLogic.TurnipSyncState.CLEAN,
            "no runtime -> CLEAN");

        /* Normal lifecycle: add -> synced -> upgrade -> synced -> remove -> synced */
        check(TurnipLogic.classifyGuestTurnipSync(sha1, "none", false, true) == TurnipLogic.TurnipSyncState.NEED_ADD,
            "added turnip -> NEED_ADD");
        check(TurnipLogic.classifyGuestTurnipSync(sha1, sha1, true, true) == TurnipLogic.TurnipSyncState.CLEAN,
            "matching applied sha -> CLEAN");
        check(TurnipLogic.classifyGuestTurnipSync(sha2, sha1, true, true) == TurnipLogic.TurnipSyncState.NEED_UPDATE,
            "changed sha -> NEED_UPDATE");
        check(TurnipLogic.classifyGuestTurnipSync("", sha2, true, true) == TurnipLogic.TurnipSyncState.NEED_REMOVE,
            "removed turnip while built in -> NEED_REMOVE");
        check(TurnipLogic.classifyGuestTurnipSync("", "none", false, true) == TurnipLogic.TurnipSyncState.CLEAN,
            "removed and synced -> CLEAN");

        /* Added then removed before syncing -> CLEAN */
        check(TurnipLogic.classifyGuestTurnipSync("", "none", false, true) == TurnipLogic.TurnipSyncState.CLEAN,
            "never built in + desired none -> CLEAN");
        check(TurnipLogic.classifyGuestTurnipSync("", sha1, false, true) == TurnipLogic.TurnipSyncState.CLEAN,
            "not built in + desired none -> CLEAN even if stale applied sha");

        /* Applied matches sha1, but opengl-driver missing turnip -> NEED_ADD */
        check(TurnipLogic.classifyGuestTurnipSync(sha1, sha1, false, true) == TurnipLogic.TurnipSyncState.NEED_ADD,
            "applied matches sha but opengl-driver lacks turnip -> NEED_ADD");

        /* Legacy instances lacking .applied-turnip-sha256 */
        check(TurnipLogic.classifyGuestTurnipSync("", "", false, true) == TurnipLogic.TurnipSyncState.CLEAN,
            "legacy without turnip & desired none -> CLEAN");
        check(TurnipLogic.classifyGuestTurnipSync(sha1, "", false, true) == TurnipLogic.TurnipSyncState.NEED_ADD,
            "legacy without turnip & newly installed turnip -> NEED_ADD");
        check(TurnipLogic.classifyGuestTurnipSync("", "", true, true) == TurnipLogic.TurnipSyncState.NEED_REMOVE,
            "legacy with built-in turnip & user removed turnip -> NEED_REMOVE");
        check(TurnipLogic.classifyGuestTurnipSync(sha1, "", true, true) == TurnipLogic.TurnipSyncState.CLEAN,
            "legacy with built-in turnip & untouched file -> CLEAN");
    }

    private static void testOpenGlDriverCmdAndHostFileName() {
        String cmd = TurnipLogic.buildOpenGlDriverInstallCmd("nix-3");
        check(cmd.contains("--max-jobs 1 --no-link --print-out-paths"), "uses nix build flags");
        check(cmd.contains("path:/etc/oronix/flake#opengl-driver"), "builds opengl-driver target");
        check(!cmd.contains("#runtime") && !cmd.contains("#fonts-conf"), "does not rebuild runtime or fonts-conf");
        check(cmd.contains("/nix/var/nix/gcroots/oronix/nix-3"), "updates instance gcroot dir");
        check(cmd.contains("ln -sfn \"$1\" \"$GC/opengl-driver\""), "atomically links opengl-driver gcroot");

        String sha = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789";
        String fn = TurnipLogic.hostTurnipFileName(sha);
        check("libvulkan_freedreno-abcdef01.so".equals(fn), "content-hashed host turnip filename");
        check(TurnipLogic.isSafeHostTurnipFileName(fn), "accepts valid hashed filename");
        check(TurnipLogic.isSafeHostTurnipFileName("libvulkan_freedreno.so"), "accepts legacy filename");
        check(!TurnipLogic.isSafeHostTurnipFileName("../libvulkan_freedreno.so"), "rejects traversal");
        check(!TurnipLogic.isSafeHostTurnipFileName("libvulkan_freedreno-ABCDEF01.so"), "rejects uppercase hex");
        check(!TurnipLogic.isSafeHostTurnipFileName("other.so"), "rejects arbitrary filename");
        check("libvulkan_freedreno.so".equals(TurnipLogic.hostTurnipFileName("bad")), "invalid sha falls back to default name");
    }

    private static void testSamsung8G2OneUiAndFallback() {
        /* S23 One UI -> 8G2-OneUI */
        check("8G2-OneUI".equals(TurnipLogic.recommendTurnipVariant(
            "Adreno (TM) 740", "SM8550", "samsung", "samsung", true)),
            "Samsung S23 One UI Adreno 740 -> 8G2-OneUI");
        check("8G2-OneUI".equals(TurnipLogic.recommendTurnipVariant(
            "", "SM8550-AC", "Samsung", "samsung", true)),
            "Samsung S23 One UI SoC fallback -> 8G2-OneUI");
        check("8G2-OneUI".equals(TurnipLogic.recommendTurnipVariant(
            "", "QCS8550", "Qualcomm", "samsung", true)),
            "Samsung brand QCS8550 One UI -> 8G2-OneUI");

        /* S23 on AOSP/LineageOS (not One UI) -> Standard */
        check("Standard".equals(TurnipLogic.recommendTurnipVariant(
            "Adreno (TM) 740", "SM8550", "samsung", "samsung", false)),
            "Samsung S23 AOSP (no One UI) -> Standard");

        /* S24 (8 Gen 3 / Adreno 750) One UI -> Standard */
        check("Standard".equals(TurnipLogic.recommendTurnipVariant(
            "Adreno (TM) 750", "SM8650", "samsung", "samsung", true)),
            "Samsung S24 One UI Adreno 750 -> Standard");

        /* S25 (8 Elite / Adreno 830) One UI -> A8xx */
        check("A8xx".equals(TurnipLogic.recommendTurnipVariant(
            "Adreno (TM) 830", "SM8750", "samsung", "samsung", true)),
            "Samsung S25 One UI Adreno 830 -> A8xx");

        /* Samsung Mali / Xclipse -> unsupported empty */
        check(TurnipLogic.recommendTurnipVariant(
            "Mali-G715-Immortalis MC11", "SM8550", "samsung", "samsung", true).isEmpty(),
            "Mali overrides SM8550 -> empty");
        check(TurnipLogic.recommendTurnipVariant(
            "Samsung Xclipse 940", "", "samsung", "samsung", true).isEmpty(),
            "Xclipse -> empty");

        /* Non-Samsung 8 Gen 2 -> Standard */
        check("Standard".equals(TurnipLogic.recommendTurnipVariant(
            "Adreno (TM) 740", "SM8550", "OnePlus", "OnePlus", false)),
            "OnePlus 11 Adreno 740 -> Standard");

        /* Fallback orders */
        check(Arrays.asList("8G2-OneUI", "Standard", "Banners-AIO")
            .equals(TurnipLogic.turnipVariantFallbackOrder("8G2-OneUI")), "8G2-OneUI fallback order");
        check(Arrays.asList("710-720-Test", "Standard")
            .equals(TurnipLogic.turnipVariantFallbackOrder("710-720-Test")), "710-720-Test fallback order");
        check(Arrays.asList("A8xx", "Banners-AIO")
            .equals(TurnipLogic.turnipVariantFallbackOrder("A8xx")), "A8xx fallback order");
        check(Arrays.asList("Standard", "Banners-AIO")
            .equals(TurnipLogic.turnipVariantFallbackOrder("Standard")), "Standard fallback order");
        check(TurnipLogic.turnipVariantFallbackOrder("").isEmpty(), "empty rec -> empty fallback");

        /* Default variant picking with fallback */
        check("8G2-OneUI".equals(TurnipLogic.pickDefaultVariant(
            "", "8G2-OneUI", Arrays.asList("Standard", "8G2-OneUI", "Banners-AIO"))),
            "picks 8G2-OneUI when available");
        check("Standard".equals(TurnipLogic.pickDefaultVariant(
            "", "8G2-OneUI", Arrays.asList("Standard", "Banners-AIO"))),
            "falls back from 8G2-OneUI to Standard");
        check("Banners-AIO".equals(TurnipLogic.pickDefaultVariant(
            "", "8G2-OneUI", Collections.singletonList("Banners-AIO"))),
            "falls back from 8G2-OneUI to Banners-AIO");
        check("A8xx".equals(TurnipLogic.pickDefaultVariant(
            "A8xx", "Standard", Arrays.asList("Standard", "A8xx"))),
            "preserves installed variant when present");
    }

    private static void testGithubMirrorMigrationAndCandidates() {
        /* 3-state migration */
        check(TurnipLogic.GH_MIRROR_MODE_AUTO.equals(
            TurnipLogic.migrateGithubMirrorMode(false, "", false, null)),
            "fresh install -> auto");
        check(TurnipLogic.GH_MIRROR_MODE_AUTO.equals(
            TurnipLogic.migrateGithubMirrorMode(false, "", true, null)),
            "legacy null -> auto");
        check(TurnipLogic.GH_MIRROR_MODE_DIRECT.equals(
            TurnipLogic.migrateGithubMirrorMode(false, "", true, "")),
            "legacy empty string -> direct");
        check(TurnipLogic.GH_MIRROR_MODE_CUSTOM.equals(
            TurnipLogic.migrateGithubMirrorMode(false, "", true, "https://gh.example.com")),
            "legacy custom URL -> custom");
        check(TurnipLogic.GH_MIRROR_MODE_AUTO.equals(
            TurnipLogic.migrateGithubMirrorMode(true, "auto", true, "https://gh.example.com")),
            "explicit auto overrides old custom url");
        check(TurnipLogic.GH_MIRROR_MODE_DIRECT.equals(
            TurnipLogic.migrateGithubMirrorMode(true, "direct", false, null)),
            "explicit direct stays direct");
        check(TurnipLogic.GH_MIRROR_MODE_AUTO.equals(
            TurnipLogic.migrateGithubMirrorMode(true, "custom", true, "")),
            "custom mode with empty url falls back to auto");

        /* CN Atom preference */
        check(TurnipLogic.shouldPreferCnAtomListing(TurnipLogic.GH_MIRROR_MODE_AUTO, true, ""),
            "auto + zh + no proxy -> prefer Atom");
        check(!TurnipLogic.shouldPreferCnAtomListing(TurnipLogic.GH_MIRROR_MODE_AUTO, true, "127.0.0.1:7890"),
            "auto + zh + proxy -> REST API via proxy");
        check(!TurnipLogic.shouldPreferCnAtomListing(TurnipLogic.GH_MIRROR_MODE_AUTO, false, ""),
            "auto + en + no proxy -> REST API");
        check(!TurnipLogic.shouldPreferCnAtomListing(TurnipLogic.GH_MIRROR_MODE_DIRECT, true, ""),
            "direct + zh -> REST API");
        check(!TurnipLogic.shouldPreferCnAtomListing(TurnipLogic.GH_MIRROR_MODE_CUSTOM, true, ""),
            "custom + zh -> REST API");

        /* Candidate URLs */
        String dl = "https://github.com/The412Banner/Banners-Turnip/releases/download/v1/Turnip-v1.zip";
        TurnipLogic.MirrorCooldown cd = new TurnipLogic.MirrorCooldown();
        List<TurnipLogic.CandidateUrl> cnAuto = TurnipLogic.buildGithubCandidateUrls(
            dl, TurnipLogic.GH_MIRROR_MODE_AUTO, "", true, "", cd, 1000L);
        check(cnAuto.size() == 3
            && cnAuto.get(0).url.equals("https://gh-proxy.com/" + dl)
            && cnAuto.get(1).url.equals("https://ghfast.top/" + dl)
            && cnAuto.get(2).url.equals(dl) && !cnAuto.get(2).isMirrored(),
            "CN auto candidates: gh-proxy -> ghfast -> direct");

        List<TurnipLogic.CandidateUrl> enAuto = TurnipLogic.buildGithubCandidateUrls(
            dl, TurnipLogic.GH_MIRROR_MODE_AUTO, "", false, "", cd, 1000L);
        check(enAuto.size() == 1 && enAuto.get(0).url.equals(dl), "EN auto -> direct only");

        List<TurnipLogic.CandidateUrl> cnProxy = TurnipLogic.buildGithubCandidateUrls(
            dl, TurnipLogic.GH_MIRROR_MODE_AUTO, "", true, "127.0.0.1:7890", cd, 1000L);
        check(cnProxy.size() == 1 && cnProxy.get(0).url.equals(dl), "CN auto with proxy -> direct only");

        List<TurnipLogic.CandidateUrl> direct = TurnipLogic.buildGithubCandidateUrls(
            dl, TurnipLogic.GH_MIRROR_MODE_DIRECT, "https://custom.mirror", true, "", cd, 1000L);
        check(direct.size() == 1 && direct.get(0).url.equals(dl), "direct mode -> direct only");

        List<TurnipLogic.CandidateUrl> custom = TurnipLogic.buildGithubCandidateUrls(
            dl, TurnipLogic.GH_MIRROR_MODE_CUSTOM, "https://custom.mirror/", false, "", cd, 1000L);
        check(custom.size() == 2
            && custom.get(0).url.equals("https://custom.mirror/" + dl)
            && custom.get(1).url.equals(dl),
            "custom mode -> custom mirror then direct fallback");

        List<TurnipLogic.CandidateUrl> nonGh = TurnipLogic.buildGithubCandidateUrls(
            "https://example.org/file.json", TurnipLogic.GH_MIRROR_MODE_AUTO, "", true, "", cd, 1000L);
        check(nonGh.size() == 1 && nonGh.get(0).url.equals("https://example.org/file.json"),
            "non-GitHub URL untouched");

        check("https://github.com/The412Banner/Banners-Turnip/releases/expanded_assets/v27.0.0-20261217"
            .equals(TurnipLogic.turnipExpandedAssetsUrl("v27.0.0-20261217")),
            "builds expanded_assets url");
        check(TurnipLogic.turnipExpandedAssetsUrl("../evil").isEmpty(), "rejects traversal in tag");
    }

    private static void testMirrorCooldown() {
        TurnipLogic.MirrorCooldown cd = new TurnipLogic.MirrorCooldown();
        String m1 = "https://gh-proxy.com";
        String m2 = "https://ghfast.top";
        String dl = TurnipLogic.TURNIP_RELEASES_ATOM_URL;
        long t0 = 1_000_000L;

        check(!cd.isInCooldown(m1, t0), "initially healthy");
        cd.recordFailure(m1, t0);
        check(cd.isInCooldown(m1, t0 + 5L * 60L * 1000L), "in cooldown at +5m");
        check(!cd.isInCooldown(m2, t0 + 5L * 60L * 1000L), "other mirror unaffected");

        List<TurnipLogic.CandidateUrl> during = TurnipLogic.buildGithubCandidateUrls(
            dl, TurnipLogic.GH_MIRROR_MODE_AUTO, "", true, "", cd, t0 + 5L * 60L * 1000L);
        check(during.size() == 2 && during.get(0).mirrorPrefix.equals(m2) && !during.get(1).isMirrored(),
            "skips cooled-down mirror");

        check(!cd.isInCooldown(m1, t0 + TurnipLogic.MIRROR_COOLDOWN_MS), "cooldown expires at +10m");
        List<TurnipLogic.CandidateUrl> after = TurnipLogic.buildGithubCandidateUrls(
            dl, TurnipLogic.GH_MIRROR_MODE_AUTO, "", true, "", cd, t0 + TurnipLogic.MIRROR_COOLDOWN_MS);
        check(after.size() == 3 && after.get(0).mirrorPrefix.equals(m1), "restores mirror after 10m");

        cd.recordFailure(m2, t0);
        cd.recordSuccess(m2);
        check(!cd.isInCooldown(m2, t0 + 1000L), "recordSuccess clears cooldown immediately");
    }

    private static void testRateLimitHeaders() {
        check(TurnipLogic.isRateLimitedResponse(429, null, null), "429 is rate-limited");
        check(TurnipLogic.isRateLimitedResponse(403, "0", null), "403 remaining=0 is rate-limited");
        check(TurnipLogic.isRateLimitedResponse(403, "50", "120"), "403 with Retry-After is rate-limited");
        check(!TurnipLogic.isRateLimitedResponse(403, "50", ""), "403 with remaining>0 and no Retry-After is not");
        check(!TurnipLogic.isRateLimitedResponse(404, "0", "10"), "404 is not rate-limited");

        check(TurnipLogic.parseRateLimitWaitSeconds("45", "9999999999", 1000L) == 45L, "prefers Retry-After");
        check(TurnipLogic.parseRateLimitWaitSeconds("", "1600", 1000L) == 600L, "uses X-RateLimit-Reset diff");
        check(TurnipLogic.parseRateLimitWaitSeconds("bad", "900", 1000L) == 0L, "past reset yields 0");
        check("45s".equals(TurnipLogic.formatWaitDuration(45L)), "formats seconds");
        check("10m".equals(TurnipLogic.formatWaitDuration(600L)), "formats minutes");
    }

    private static void testAtomAndExpandedAssetsParsers() {
        String atomXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<feed xmlns=\"http://www.w3.org/2005/Atom\">\n"
            + "  <entry>\n"
            + "    <id>tag:github.com,2008:Repository/123/v27.0.0-20261217</id>\n"
            + "    <updated>2026-12-17T08:15:00Z</updated>\n"
            + "    <link rel=\"alternate\" type=\"text/html\" href=\"https://github.com/The412Banner/Banners-Turnip/releases/tag/v27.0.0-20261217\"/>\n"
            + "    <title>Turnip v27.0.0-20261217</title>\n"
            + "  </entry>\n"
            + "  <entry>\n"
            + "    <id>tag:github.com,2008:Repository/123/v27.0.0-20261217</id>\n"
            + "    <updated>2026-12-17T08:15:00Z</updated>\n"
            + "    <link rel=\"alternate\" href=\"https://github.com/The412Banner/Banners-Turnip/releases/tag/v27.0.0-20261217\"/>\n"
            + "  </entry>\n"
            + "  <entry>\n"
            + "    <id>tag:github.com,2008:Repository/123/v27.0.0-20261216</id>\n"
            + "    <published>2026-12-16T22:00:00Z</published>\n"
            + "  </entry>\n"
            + "  <entry>\n"
            + "    <id>tag:github.com,2008:Repository/123/v27.0.0-20261215</id>\n"
            + "    <updated>2026-12-15T10:00:00Z</updated>\n"
            + "    <link href=\"https://github.com/The412Banner/Banners-Turnip/releases/tag/v27.0.0-20261215?foo=1&amp;bar=2\"/>\n"
            + "  </entry>\n"
            + "</feed>";

        List<TurnipLogic.AtomReleaseEntry> entries = TurnipLogic.parseReleasesAtom(atomXml, 2);
        check(entries.size() == 2, "respects maxEntries and deduplicates");
        check("v27.0.0-20261217".equals(entries.get(0).tag) && "2026-12-17".equals(entries.get(0).date),
            "parses first entry tag and date");
        check("v27.0.0-20261216".equals(entries.get(1).tag) && "2026-12-16".equals(entries.get(1).date),
            "falls back to <id> and <published>");

        List<TurnipLogic.AtomReleaseEntry> allEntries = TurnipLogic.parseReleasesAtom(atomXml, 10);
        check(allEntries.size() == 3 && "v27.0.0-20261215".equals(allEntries.get(2).tag),
            "strips query params & XML entities from tag link");

        String shaA = "a".repeat(64);
        String shaB = "b".repeat(64);
        String tag = "v27.0.0-20261217";
        String html = "<ul class=\"Box\">\n"
            + "  <li class=\"Box-row\">\n"
            + "    <a href=\"/The412Banner/Banners-Turnip/releases/download/" + tag + "/Turnip-" + tag + "-8G2-OneUI.zip\">8G2</a>\n"
            + "    <clipboard-copy value=\"sha256:" + shaA + "\"></clipboard-copy>\n"
            + "    <span>1.50 MB</span>\n"
            + "  </li>\n"
            + "  <li class=\"Box-row\">\n"
            + "    <a href=\"/The412Banner/Banners-Turnip/releases/download/" + tag + "/Turnip-" + tag + ".zip\">Std</a>\n"
            + "    <span>1.42 MB</span>\n"
            + "  </li>\n"
            + "  <li class=\"Box-row\">\n"
            + "    <a href=\"https://github.com/The412Banner/Banners-Turnip/releases/download/" + tag + "/Turnip-" + tag + "-A8xx-Linux.zip\">A8xx Linux</a>\n"
            + "    <span>sha256:" + shaB + "</span>\n"
            + "    <span>2.0 MB</span>\n"
            + "  </li>\n"
            + "  <li class=\"Box-row\">\n"
            + "    <a href=\"/The412Banner/Banners-Turnip/releases/download/" + tag + "/Turnip-" + tag + "-Wayland.zip\">Wayland</a>\n"
            + "    <span>1.1 MB</span>\n"
            + "  </li>\n"
            + "  <li class=\"Box-row\">\n"
            + "    <a href=\"https://evil.example.com/The412Banner/Banners-Turnip/releases/download/" + tag + "/Turnip-" + tag + "-Fake.zip\">Fake</a>\n"
            + "  </li>\n"
            + "</ul>";

        List<TurnipLogic.TurnipAsset> hostAssets = TurnipLogic.parseExpandedAssetsHtml(
            html, MirrorLogic.TURNIP_DEFAULT_REPO, tag, true);
        check(hostAssets.size() == 2, "parses 2 host assets (ignores linux, wayland, third-party host)");
        check("Standard".equals(hostAssets.get(0).variant)
            && hostAssets.get(0).downloadUrl.equals("https://github.com/The412Banner/Banners-Turnip/releases/download/" + tag + "/Turnip-" + tag + ".zip")
            && hostAssets.get(0).size > 1_400_000L,
            "sorts Standard first and parses size");
        check("8G2-OneUI".equals(hostAssets.get(1).variant)
            && shaA.equals(hostAssets.get(1).sha256)
            && hostAssets.get(1).size == Math.round(1.50 * 1024 * 1024),
            "parses 8G2-OneUI variant, sha256, and exact MB size");

        List<TurnipLogic.TurnipAsset> guestAssets = TurnipLogic.parseExpandedAssetsHtml(
            html, MirrorLogic.TURNIP_DEFAULT_REPO, tag, false);
        check(guestAssets.size() == 1
            && "A8xx".equals(guestAssets.get(0).variant)
            && shaB.equals(guestAssets.get(0).sha256)
            && guestAssets.get(0).size == 2L * 1024L * 1024L,
            "parses guest Linux asset from full GitHub URL with sha256 and size");

        check(TurnipLogic.parseHumanSizeBytes("512 KB") == 512L * 1024L, "parses KB");
        check(TurnipLogic.parseHumanSizeBytes("1024 Bytes") == 1024L, "parses Bytes");
        check(TurnipLogic.parseExpandedAssetsHtml("<html>no assets</html>", MirrorLogic.TURNIP_DEFAULT_REPO, tag, true).isEmpty(),
            "empty HTML returns empty list");
    }

    private static TurnipLogic.TurnipAsset mkAsset(String variant, boolean host, long size) {
        String name = "Turnip-" + variant + (host ? ".zip" : "-Linux.zip");
        return new TurnipLogic.TurnipAsset(name, variant,
            "https://github.com/The412Banner/Banners-Turnip/releases/download/v/" + name, "", size);
    }

    private static TurnipLogic.TurnipRelease mkRel(String tag, String date, TurnipLogic.TurnipAsset... assets) {
        return new TurnipLogic.TurnipRelease(tag, date, Arrays.asList(assets));
    }

    private static void testSelectDualTurnipPair() {
        /* Null / empty inputs */
        check(TurnipLogic.selectDualTurnipPair(null, null, "", "") == null, "null lists -> null");
        check(TurnipLogic.selectDualTurnipPair(Collections.emptyList(), Collections.emptyList(), "", "Standard") == null,
            "empty lists -> null");

        TurnipLogic.TurnipRelease hNew = mkRel("v27.0.2", "2026-12-20",
            mkAsset("Standard", true, 1_500_000L), mkAsset("Banners-AIO", true, 1_800_000L));
        TurnipLogic.TurnipRelease hMid = mkRel("v27.0.1", "2026-12-18",
            mkAsset("Standard", true, 1_400_000L), mkAsset("8G2-OneUI", true, 1_600_000L));
        TurnipLogic.TurnipRelease hOld = mkRel("v27.0.0", "2026-12-15",
            mkAsset("8G2-OneUI", true, 1_550_000L), mkAsset("Banners-AIO", true, 1_750_000L));

        TurnipLogic.TurnipRelease gNew = mkRel("v27.0.2", "2026-12-20",
            mkAsset("Standard", false, 2_100_000L));
        TurnipLogic.TurnipRelease gMidHostOnly8g2 = mkRel("v27.0.1", "2026-12-18",
            mkAsset("Standard", false, 2_000_000L));
        TurnipLogic.TurnipRelease gOld = mkRel("v27.0.0", "2026-12-15",
            mkAsset("8G2-OneUI", false, 2_200_000L), mkAsset("Banners-AIO", false, 2_300_000L));

        /* 1. 8G2-OneUI recommended falls back to older tag where BOTH host and guest have 8G2-OneUI */
        TurnipLogic.DualTurnipPair p8g2 = TurnipLogic.selectDualTurnipPair(
            Arrays.asList(hNew, hMid, hOld),
            Arrays.asList(gNew, gMidHostOnly8g2, gOld),
            "", "8G2-OneUI");
        check(p8g2 != null, "8G2-OneUI finds older matching tag pair");
        check("v27.0.0".equals(p8g2.tag) && "2026-12-15".equals(p8g2.date), "picks v27.0.0 with matching 8G2-OneUI");
        check("8G2-OneUI".equals(p8g2.variant) && !p8g2.usedFallbackVariant, "exact recommended variant -> usedFallbackVariant=false");
        check(p8g2.hostAsset.name.endsWith(".zip") && !p8g2.hostAsset.name.endsWith("-Linux.zip"), "host asset matches");
        check(p8g2.guestAsset.name.endsWith("-Linux.zip"), "guest asset matches");
        check(p8g2.totalSize() == 1_550_000L + 2_200_000L, "totalSize sums host and guest");

        /* 2. 8G2-OneUI absent on guest across all tags -> falls back to Standard on newest tag */
        TurnipLogic.DualTurnipPair p8g2Fb = TurnipLogic.selectDualTurnipPair(
            Arrays.asList(hNew, hMid),
            Arrays.asList(gNew, gMidHostOnly8g2),
            "", "8G2-OneUI");
        check(p8g2Fb != null && "v27.0.2".equals(p8g2Fb.tag) && "Standard".equals(p8g2Fb.variant),
            "8G2-OneUI falls back to Standard on newest tag");
        check(p8g2Fb.usedFallbackVariant, "fallback from 8G2-OneUI to Standard sets usedFallbackVariant=true");

        /* 3. A8xx fallback order prefers Banners-AIO before Standard */
        TurnipLogic.TurnipRelease hA8 = mkRel("v27.0.3", "2026-12-21",
            mkAsset("Standard", true, 1_000L), mkAsset("Banners-AIO", true, 2_000L), mkAsset("A8xx", true, 3_000L));
        TurnipLogic.TurnipRelease gA8 = mkRel("v27.0.3", "2026-12-21",
            mkAsset("Standard", false, 4_000L), mkAsset("Banners-AIO", false, 5_000L));
        TurnipLogic.DualTurnipPair pA8Fb = TurnipLogic.selectDualTurnipPair(
            Collections.singletonList(hA8), Collections.singletonList(gA8), "", "A8xx");
        check(pA8Fb != null && "Banners-AIO".equals(pA8Fb.variant) && pA8Fb.usedFallbackVariant,
            "A8xx fallback order prefers Banners-AIO over Standard");

        /* 4. Mismatched tags skipped; no overlapping tag -> null */
        TurnipLogic.TurnipRelease hOnly = mkRel("v27.9.9", "2026-12-22", mkAsset("Standard", true, 1_000L));
        TurnipLogic.TurnipRelease gDiff = mkRel("v27.8.8", "2026-12-21", mkAsset("Standard", false, 1_000L));
        check(TurnipLogic.selectDualTurnipPair(
            Collections.singletonList(hOnly), Collections.singletonList(gDiff), "", "Standard") == null,
            "disjoint tags return null");
        TurnipLogic.DualTurnipPair pSkip = TurnipLogic.selectDualTurnipPair(
            Arrays.asList(hOnly, hNew), Arrays.asList(gDiff, gNew), "", "Standard");
        check(pSkip != null && "v27.0.2".equals(pSkip.tag) && "Standard".equals(pSkip.variant)
            && !pSkip.usedFallbackVariant, "skips unmatched newer tag and pairs overlapping tag");

        /* 5. Preferred variant overrides recommended when available, and sets fallback when unavailable */
        TurnipLogic.DualTurnipPair pPref = TurnipLogic.selectDualTurnipPair(
            Arrays.asList(hNew, hOld), Arrays.asList(gNew, gOld), "Banners-AIO", "Standard");
        check(pPref != null && "v27.0.0".equals(pPref.tag) && "Banners-AIO".equals(pPref.variant)
            && !pPref.usedFallbackVariant, "preferred Banners-AIO beats recommended Standard");
        TurnipLogic.DualTurnipPair pPrefFb = TurnipLogic.selectDualTurnipPair(
            Collections.singletonList(hNew), Collections.singletonList(gNew), "A8xx", "Standard");
        check(pPrefFb != null && "Standard".equals(pPrefFb.variant) && pPrefFb.usedFallbackVariant,
            "unavailable preferred A8xx falls back to Standard with usedFallbackVariant=true");

        /* 6. Empty preferred and recommended -> Standard/Banners-AIO with usedFallbackVariant=false */
        TurnipLogic.DualTurnipPair pNoRec = TurnipLogic.selectDualTurnipPair(
            Collections.singletonList(hNew), Collections.singletonList(gNew), "", "");
        check(pNoRec != null && "Standard".equals(pNoRec.variant) && !pNoRec.usedFallbackVariant,
            "empty pref & rec picks Standard without fallback flag");

        /* 7. Date falls back to guestRel.date when hostRel.date is empty */
        TurnipLogic.TurnipRelease hNoDate = mkRel("v27.0.2", "", mkAsset("Standard", true, 1_000L));
        TurnipLogic.DualTurnipPair pDateFb = TurnipLogic.selectDualTurnipPair(
            Collections.singletonList(hNoDate), Collections.singletonList(gNew), "", "");
        check(pDateFb != null && "2026-12-20".equals(pDateFb.date), "uses guest date if host date empty");

        /* 8. Unrequested experimental variant alone returns null */
        TurnipLogic.TurnipRelease hExp = mkRel("v27.0.2", "2026-12-20", mkAsset("710-720-Test", true, 1_000L));
        TurnipLogic.TurnipRelease gExp = mkRel("v27.0.2", "2026-12-20", mkAsset("710-720-Test", false, 1_000L));
        check(TurnipLogic.selectDualTurnipPair(
            Collections.singletonList(hExp), Collections.singletonList(gExp), "", "") == null,
            "does not auto-select unrequested 710-720-Test variant");
    }

    private static void testClassifyDualInstallAction() {
        String repo = MirrorLogic.TURNIP_DEFAULT_REPO;
        TurnipLogic.DualTurnipPair pair = new TurnipLogic.DualTurnipPair(
            "v27.0.2", "2026-12-20", "Standard",
            mkAsset("Standard", true, 1_500_000L), mkAsset("Standard", false, 2_100_000L), false);

        /* Null pair */
        check(TurnipLogic.classifyDualInstallAction(false, "", "", "", false, "", "", "", null)
            == TurnipLogic.DualInstallAction.ALREADY_CURRENT, "null pair -> ALREADY_CURRENT");

        /* Neither installed -> INSTALL_BOTH */
        check(TurnipLogic.classifyDualInstallAction(false, "", "", "", false, "", "", "", pair)
            == TurnipLogic.DualInstallAction.INSTALL_BOTH, "neither installed -> INSTALL_BOTH");
        check(TurnipLogic.classifyDualInstallAction(false, null, null, null, false, null, null, null, pair)
            == TurnipLogic.DualInstallAction.INSTALL_BOTH, "neither installed with nulls -> INSTALL_BOTH");

        /* Exact match on both -> ALREADY_CURRENT */
        check(TurnipLogic.classifyDualInstallAction(true, repo, "v27.0.2", "Standard",
                true, repo, "v27.0.2", "Standard", pair)
            == TurnipLogic.DualInstallAction.ALREADY_CURRENT, "both match pair -> ALREADY_CURRENT");

        /* Both installed and aligned on older tag -> UPDATE_BOTH */
        check(TurnipLogic.classifyDualInstallAction(true, repo, "v27.0.1", "Standard",
                true, repo, "v27.0.1", "Standard", pair)
            == TurnipLogic.DualInstallAction.UPDATE_BOTH, "both aligned on older tag -> UPDATE_BOTH");
        check(TurnipLogic.classifyDualInstallAction(true, repo, "v27.0.1", "8G2-OneUI",
                true, repo, "v27.0.1", "8G2-OneUI", pair)
            == TurnipLogic.DualInstallAction.UPDATE_BOTH, "both aligned on older tag with other variant -> UPDATE_BOTH");

        /* Only one side installed -> ALIGN_PAIR */
        check(TurnipLogic.classifyDualInstallAction(true, repo, "v27.0.2", "Standard",
                false, "", "", "", pair)
            == TurnipLogic.DualInstallAction.ALIGN_PAIR, "only host installed -> ALIGN_PAIR");
        check(TurnipLogic.classifyDualInstallAction(false, "", "", "",
                true, repo, "v27.0.2", "Standard", pair)
            == TurnipLogic.DualInstallAction.ALIGN_PAIR, "only guest installed -> ALIGN_PAIR");

        /* Both installed but mismatched tags or variants -> ALIGN_PAIR */
        check(TurnipLogic.classifyDualInstallAction(true, repo, "v27.0.2", "Standard",
                true, repo, "v27.0.1", "Standard", pair)
            == TurnipLogic.DualInstallAction.ALIGN_PAIR, "mismatched tags -> ALIGN_PAIR");
        check(TurnipLogic.classifyDualInstallAction(true, repo, "v27.0.2", "Standard",
                true, repo, "v27.0.2", "A8xx", pair)
            == TurnipLogic.DualInstallAction.ALIGN_PAIR, "mismatched variants -> ALIGN_PAIR");
        check(TurnipLogic.classifyDualInstallAction(true, repo, "v27.0.2", "A8xx",
                true, repo, "v27.0.2", "A8xx", pair)
            == TurnipLogic.DualInstallAction.ALIGN_PAIR, "same tag different target variant -> ALIGN_PAIR");

        /* Custom / non-default repo builds -> ALIGN_PAIR */
        check(TurnipLogic.classifyDualInstallAction(true, "", "", "",
                true, repo, "v27.0.1", "Standard", pair)
            == TurnipLogic.DualInstallAction.ALIGN_PAIR, "custom host + default guest -> ALIGN_PAIR");
        check(TurnipLogic.classifyDualInstallAction(true, "", "", "",
                true, "", "", "", pair)
            == TurnipLogic.DualInstallAction.ALIGN_PAIR, "both custom -> ALIGN_PAIR");
    }

    private static void testShouldOfferDualSetupAndNonAdreno() {
        /* Non-arm64 never offers dual setup or auto-triggers, nor flags non-Adreno arm64 banner */
        check(!TurnipLogic.shouldOfferDualSetup(false, "Standard", false, false, false),
            "non-arm64 with rec -> false");
        check(!TurnipLogic.shouldOfferDualSetup(false, "", true, true, true),
            "non-arm64 even when installed & picked -> false");
        check(!TurnipLogic.shouldAutoTriggerDualSetup(false, "Standard"),
            "non-arm64 never auto-triggers dual setup");
        check(!TurnipLogic.isDetectedNonAdrenoGpu(false, "Mali-G715", ""),
            "non-arm64 does not trigger arm64 non-Adreno notice");

        /* arm64 with recognized Adreno recommended variant -> always offers & allows auto-trigger */
        for (String rec : Arrays.asList("Standard", "8G2-OneUI", "A8xx", "710-720-Test")) {
            check(TurnipLogic.shouldOfferDualSetup(true, rec, false, false, false),
                "arm64 with rec=" + rec + " offers dual setup");
            check(TurnipLogic.shouldAutoTriggerDualSetup(true, rec),
                "arm64 with rec=" + rec + " allows autoDual");
        }

        /* arm64 without recommended variant (null/empty/blank) -> suppressed unless installed or user picked */
        check(!TurnipLogic.shouldOfferDualSetup(true, "", false, false, false),
            "arm64 empty rec + fresh -> suppressed");
        check(!TurnipLogic.shouldOfferDualSetup(true, null, false, false, false),
            "arm64 null rec + fresh -> suppressed");
        check(!TurnipLogic.shouldOfferDualSetup(true, "   ", false, false, false),
            "arm64 blank rec + fresh -> suppressed");
        check(!TurnipLogic.shouldAutoTriggerDualSetup(true, ""),
            "arm64 empty rec never auto-triggers dual setup");
        check(!TurnipLogic.shouldAutoTriggerDualSetup(true, null),
            "arm64 null rec never auto-triggers dual setup");
        check(!TurnipLogic.shouldAutoTriggerDualSetup(true, "  "),
            "arm64 blank rec never auto-triggers dual setup");

        /* Explicit user choice or pre-existing driver keeps manual dual setup card available */
        check(TurnipLogic.shouldOfferDualSetup(true, "", true, false, false),
            "arm64 empty rec + hostInstalled -> allowed");
        check(TurnipLogic.shouldOfferDualSetup(true, "", false, true, false),
            "arm64 empty rec + guestInstalled -> allowed");
        check(TurnipLogic.shouldOfferDualSetup(true, "", false, false, true),
            "arm64 empty rec + userPickedVariant -> allowed");

        /* End-to-end non-Adreno GPU detection matrix */
        String[][] nonAdrenoDevices = {
            { "Mali-G715-Immortalis MC11", "Tensor G4" },
            { "Immortalis-G720 MC12", "MT6989" },
            { "Samsung Xclipse 940", "S5E9945" },
            { "PowerVR B-Series BXM-8-256", "" },
            { "Maleoon 910", "Kirin 9000S" },
            { "Mali-G78", "EXYNOS2100" },
            { "Android Emulator OpenGL ES Translator (SwiftShader)", "" }
        };
        for (String[] dev : nonAdrenoDevices) {
            String rec = TurnipLogic.recommendTurnipVariant(dev[0], dev[1]);
            check(rec.isEmpty(), dev[0] + " recommends empty variant");
            check(!TurnipLogic.shouldOfferDualSetup(true, rec, false, false, false),
                dev[0] + " suppresses dual setup card");
            check(!TurnipLogic.shouldOfferDualSetup(true, dev[0], rec, false, false, true),
                dev[0] + " suppresses dual setup card even after tapping a variant filter chip");
            check(TurnipLogic.shouldOfferDualSetup(true, dev[0], rec, true, false, false),
                dev[0] + " still allows dual setup card if host Turnip already installed");
            check(TurnipLogic.shouldOfferDualSetup(true, dev[0], rec, false, true, true),
                dev[0] + " still allows dual setup card if guest Turnip already installed");
            check(!TurnipLogic.shouldAutoTriggerDualSetup(true, rec),
                dev[0] + " suppresses autoDual prompt");
            check(TurnipLogic.isDetectedNonAdrenoGpu(true, dev[0], rec),
                dev[0] + " triggers non-Adreno compatibility notice");
        }

        /* Adreno GPUs do not trigger non-Adreno notice */
        String rec740 = TurnipLogic.recommendTurnipVariant("Adreno (TM) 740", "SM8550");
        check("Standard".equals(rec740), "Adreno 740 -> Standard");
        check(!TurnipLogic.isDetectedNonAdrenoGpu(true, "Adreno (TM) 740", rec740),
            "Adreno 740 is not non-Adreno");
        check(TurnipLogic.shouldOfferDualSetup(true, rec740, false, false, false),
            "Adreno 740 offers dual setup");
        check(TurnipLogic.shouldOfferDualSetup(true, "Adreno (TM) 740", rec740, false, false, false),
            "Adreno 740 offers dual setup (gpuRenderer-aware overload)");
        check(TurnipLogic.shouldAutoTriggerDualSetup(true, rec740),
            "Adreno 740 allows autoDual");

        /* Unprobed / unknown GPU and legacy Adreno 5xx */
        check(!TurnipLogic.isDetectedNonAdrenoGpu(true, "", ""),
            "unprobed empty renderer does not false-alarm non-Adreno notice");
        check(!TurnipLogic.isDetectedNonAdrenoGpu(true, null, ""),
            "null renderer does not false-alarm non-Adreno notice");
        check(!TurnipLogic.isDetectedNonAdrenoGpu(true, "Adreno (TM) 540", ""),
            "legacy Adreno 540 does not trigger non-Adreno notice");
        check(!TurnipLogic.shouldOfferDualSetup(true, "", false, false, false),
            "legacy/unknown without rec still suppresses dual setup card");
        check(TurnipLogic.shouldOfferDualSetup(true, "", "", false, false, true),
            "unprobed GPU still permits explicit variant chip choice");
        check(TurnipLogic.shouldOfferDualSetup(true, "Adreno (TM) 540", "", false, false, true),
            "legacy Adreno 540 still permits explicit variant chip choice");
        check(!TurnipLogic.shouldOfferDualSetup(false, "Adreno (TM) 740", "Standard", true, true, true),
            "non-arm64 always returns false (gpuRenderer-aware overload)");
    }
}
