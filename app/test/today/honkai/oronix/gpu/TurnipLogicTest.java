package today.honkai.oronix.gpu;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.Locale;
import today.honkai.oronix.I18n;
import today.honkai.oronix.core.GuestConfigLogic;

/** Pure-JVM unit tests for slimmed TurnipLogic (GPU badges, SysVk precedence, Host filenames/ZIP, legacy Nix probing). */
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
        testGpuBadgeRoutingAndActionNeeded();
        testSysVkPrecedencePolicy();
        testHostFileNameZipAndFamilyInference();
        testLegacyNixStorePathParsing();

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
            == TurnipLogic.GpuState.MISSING_HOST, "missing host + guest -> MISSING_HOST");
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
            == TurnipLogic.GpuState.TURNIP_ZINK, "ready host + guest + zink -> TURNIP_ZINK");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.ACTIVE_DMABUF, TurnipLogic.GuestTurnipSource.CUSTOM_ICD, false, true)
            == TurnipLogic.GpuState.TURNIP_ZINK, "active host + custom icd + zink -> TURNIP_ZINK");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.ACTIVE_DMABUF, TurnipLogic.GuestTurnipSource.FLAKE_TURNIP, true, false)
            == TurnipLogic.GpuState.TURNIP_VULKAN, "active host + guest + no zink -> TURNIP_VULKAN");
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

        check("".equals(TurnipLogic.hostGpuBackendName(0)), "unavailable -> empty backend");
        check("Turnip".equals(TurnipLogic.hostGpuBackendName(1)), "legacy avail&&mode=0 -> Turnip");
        check("Turnip".equals(TurnipLogic.hostGpuBackendName(1 | (TurnipLogic.WLGPU_MODE_TURNIP << 4))), "mode=1 -> Turnip");
        check("PanVK".equals(TurnipLogic.hostGpuBackendName(1 | (TurnipLogic.WLGPU_MODE_PANVK << 4))), "mode=2 -> PanVK");
        check("Vulkan".equals(TurnipLogic.hostGpuBackendName(1 | (TurnipLogic.WLGPU_MODE_SYSVK << 4) | 128)), "mode=3 -> Vulkan");
        check("Venus".equals(TurnipLogic.hostGpuBackendName(1 | (TurnipLogic.WLGPU_MODE_EXT_AHB << 4))), "mode=4 -> Venus");
        check("ICD".equals(TurnipLogic.hostGpuBackendName(1 | (TurnipLogic.WLGPU_MODE_ICD_EXT << 4))), "mode=5 -> ICD");

        I18n.setLanguage("zh-CN", Locale.SIMPLIFIED_CHINESE);
        check("wl_shm \u00b7 \u7f3a Host".equals(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.MISSING_HOST)), "zh missing host");
        check("wl_shm \u00b7 \u7f3a Guest".equals(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.MISSING_GUEST)), "zh missing guest");
        check("wl_shm \u00b7 \u9a71\u52a8\u5f02\u5e38".equals(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.HOST_FAILED)), "zh host failed");
        I18n.setLanguage("en", Locale.US);
    }

    private static void testGpuBadgeRoutingAndActionNeeded() {
        check(TurnipLogic.GpuState.values().length == 6, "GpuState enum has 6 states");
        check(TurnipLogic.gpuBadgeClickTarget(null) == TurnipLogic.GpuBadgeTarget.HOST_DRIVER, "null -> HOST_DRIVER");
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

        check(!TurnipLogic.isGpuStateActionNeeded(null), "null -> action not needed");
        check(TurnipLogic.isGpuStateActionNeeded(TurnipLogic.GpuState.MISSING_GUEST), "MISSING_GUEST -> action needed");
        check(TurnipLogic.isGpuStateActionNeeded(TurnipLogic.GpuState.MISSING_HOST), "MISSING_HOST -> action needed");
        check(TurnipLogic.isGpuStateActionNeeded(TurnipLogic.GpuState.HOST_FAILED), "HOST_FAILED -> action needed");
        check(TurnipLogic.isGpuStateActionNeeded(TurnipLogic.GpuState.SW_SHM), "SW_SHM -> action needed");
        check(!TurnipLogic.isGpuStateActionNeeded(TurnipLogic.GpuState.TURNIP_ZINK), "TURNIP_ZINK -> action not needed");
        check(!TurnipLogic.isGpuStateActionNeeded(TurnipLogic.GpuState.TURNIP_VULKAN), "TURNIP_VULKAN -> action not needed");
    }

    private static void testSysVkPrecedencePolicy() {
        check(TurnipLogic.shouldPreferSysVkBeforeCustomHost(TurnipLogic.FAMILY_PANVK),
            "1-arg shouldPreferSysVkBeforeCustomHost true for panvk");
        check(!TurnipLogic.shouldPreferSysVkBeforeCustomHost(TurnipLogic.FAMILY_TURNIP),
            "1-arg shouldPreferSysVkBeforeCustomHost false for turnip");
        check(!TurnipLogic.shouldPreferSysVkBeforeCustomHost(""),
            "1-arg shouldPreferSysVkBeforeCustomHost false for empty");

        check(TurnipLogic.shouldPreferSysVkBeforeCustomHost(
            GuestConfigLogic.HOST_GPU_MODE_AUTO, true, TurnipLogic.FAMILY_PANVK, "", ""),
            "auto + eligible + panvk family -> prefer SysVk");
        check(TurnipLogic.shouldPreferSysVkBeforeCustomHost(
            GuestConfigLogic.HOST_GPU_MODE_AUTO, true, "", "PanVK-Universal", ""),
            "auto + eligible + PanVK variant -> prefer SysVk");
        check(TurnipLogic.shouldPreferSysVkBeforeCustomHost(
            GuestConfigLogic.HOST_GPU_MODE_AUTO, true, "", "", "libvulkan_panfrost-1234abcd.so"),
            "auto + eligible + panfrost filename -> prefer SysVk");
        check(!TurnipLogic.shouldPreferSysVkBeforeCustomHost(
            GuestConfigLogic.HOST_GPU_MODE_CUSTOM, true, TurnipLogic.FAMILY_PANVK, "", ""),
            "custom mode never reorders SysVk before custom");
        check(!TurnipLogic.shouldPreferSysVkBeforeCustomHost(
            GuestConfigLogic.HOST_GPU_MODE_AUTO, false, TurnipLogic.FAMILY_PANVK, "", ""),
            "ineligible device never prefers SysVk");
        check(!TurnipLogic.shouldPreferSysVkBeforeCustomHost(
            GuestConfigLogic.HOST_GPU_MODE_AUTO, true, TurnipLogic.FAMILY_TURNIP, "Standard", "libvulkan_freedreno.so"),
            "Adreno Turnip keeps custom-first order");
    }

    private static void testHostFileNameZipAndFamilyInference() {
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

        byte[] panElf = new byte[256];
        byte[] s = "\0libvulkan_panfrost.so\0".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(s, 0, panElf, 100, s.length);
        check(TurnipLogic.FAMILY_PANVK.equals(TurnipLogic.inferFamilyFromElf(panElf, panElf.length, "driver.so")),
            "inferFamilyFromElf detects libvulkan_panfrost.so from dynstr");
        check(TurnipLogic.FAMILY_TURNIP.equals(TurnipLogic.inferFamilyFromElf(new byte[128], 128, "driver.so")),
            "inferFamilyFromElf defaults to turnip");

        check("vulkan.ad07xx.so".equals(TurnipLogic.chooseTurnipZipEntry(
            Arrays.asList("meta.json", "vulkan.ad07xx.so", "other.so"), "vulkan.ad07xx.so")),
            "prefers meta.json libraryName");
        check("libvulkan_freedreno.so".equals(TurnipLogic.chooseTurnipZipEntry(
            Arrays.asList("meta.json", "freedreno_icd.aarch64.json", "libvulkan_freedreno.so"), "")),
            "picks freedreno so");
        check("libvulkan_panfrost.so".equals(TurnipLogic.chooseTurnipZipEntry(
            Arrays.asList("meta.json", "panfrost_icd.aarch64.json", "libvulkan_panfrost.so"), "")),
            "picks panfrost so");
        check(TurnipLogic.chooseTurnipZipEntry(Arrays.asList("../libvulkan_freedreno.so", "meta.json"), "") == null,
            "rejects zip traversal");
        check(TurnipLogic.chooseTurnipZipEntry(Arrays.asList("a.so", "b.so"), "") == null,
            "rejects ambiguous non-vulkan so pair");
    }

    private static void testLegacyNixStorePathParsing() {
        TurnipLogic.InstalledGuestInfo std = TurnipLogic.parseInstalledGuestTurnipFromStorePath(
            "/nix/store/0123456789abcdef0123456789abcdef-oronix-opengl-driver-turnip-standard-v27.0.0-20261223-r2");
        check(std != null && TurnipLogic.FAMILY_TURNIP.equals(std.family)
            && "standard".equals(std.slug) && "v27.0.0-20261223-r2".equals(std.tag)
            && std.isFlakeTurnip && !std.isCustomLocal
            && "Standard".equals(std.variantName())
            && "v27.0.0-20261223-r2 \u00b7 Standard".equals(std.displayName()),
            "parses legacy Turnip opengl-driver store path");

        TurnipLogic.InstalledGuestInfo panvk = TurnipLogic.parseInstalledGuestTurnipFromStorePath(
            "/nix/store/0123456789abcdef0123456789abcdef-oronix-opengl-driver-panvk-universal-panvk-kbase-v26.3.1");
        check(panvk != null && TurnipLogic.FAMILY_PANVK.equals(panvk.family)
            && "universal".equals(panvk.slug) && "panvk-kbase-v26.3.1".equals(panvk.tag)
            && "PanVK-Universal".equals(panvk.variantName()),
            "parses legacy PanVK opengl-driver store path");

        TurnipLogic.InstalledGuestInfo localTurnip = TurnipLogic.parseInstalledGuestTurnipFromStorePath(
            "/nix/store/0123456789abcdef0123456789abcdef-oronix-opengl-driver-turnip-local-a1b2c3d4");
        check(localTurnip != null && localTurnip.isCustomLocal && localTurnip.variantName().isEmpty()
            && "Turnip \u00b7 Local (a1b2c3d4)".equals(localTurnip.displayName()),
            "parses legacy local Turnip store path");

        TurnipLogic.InstalledGuestInfo localPanvk = TurnipLogic.parseInstalledGuestTurnipFromStorePath(
            "/nix/store/0123456789abcdef0123456789abcdef-oronix-opengl-driver-panvk-local-deadbeef");
        check(localPanvk != null && TurnipLogic.FAMILY_PANVK.equals(localPanvk.family)
            && localPanvk.isCustomLocal && "PanVK \u00b7 Local (deadbeef)".equals(localPanvk.displayName()),
            "parses legacy local PanVK store path");

        TurnipLogic.InstalledGuestInfo withGlobal = std.withFromGlobalDefault(true);
        check(withGlobal.fromGlobalDefault && !std.fromGlobalDefault, "withFromGlobalDefault returns updated copy");
        check(TurnipLogic.parseInstalledGuestTurnipFromStorePath("/nix/store/aaa-mesa-26.0.0") == null,
            "stock Mesa store path returns null");
    }
}
