package today.honkai.oronix.gpu;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.JsonStream;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.NixCommonLogic;

/**
 * Pure-JVM Turnip GPU classification, static {@code drivers.json} catalog parser,
 * JSON-driven device recommendation, Host ELF/ZIP validation, and Guest Flake command/GC-root logic
 * (zero Android or org.json dependencies).
 */
public final class TurnipLogic {
    private TurnipLogic() {}

    static final String TURNIP_DEFAULT_REPO = "The412Banner/Banners-Turnip";
    static final String PANVK_DEFAULT_REPO = "zenithblue-oss/panvk-kbase-android";
    public static final String FAMILY_TURNIP = "turnip";
    public static final String FAMILY_PANVK = "panvk";
    public static final int WLGPU_MODE_NONE    = 0;
    public static final int WLGPU_MODE_TURNIP  = 1;
    public static final int WLGPU_MODE_PANVK   = 2;
    public static final int WLGPU_MODE_SYSVK   = 3;
    public static final int WLGPU_MODE_EXT_AHB = 4;
    public static final int WLGPU_MODE_ICD_EXT = 5;
    static final int TURNIP_PROBE_BYTES = 1024 * 1024;
    static final long TURNIP_MAX_BYTES = 64L * 1024 * 1024;
    static final String DRIVERS_MANIFEST_URL =
        NixCommonLogic.ORONIX_PACKAGES_RAW_BASE + "/drivers/drivers.json";

    /* ======================== 1. GPU BADGE & ICD CLASSIFICATION ======================== */

    public enum HostGpuState { MISSING, BLOCKED, READY_IDLE, ACTIVE_DMABUF, RUNTIME_FAILED }
    enum GuestTurnipSource { NONE, FLAKE_TURNIP, CUSTOM_ICD }
    public enum GpuState { TURNIP_ZINK, TURNIP_VULKAN, MISSING_HOST, MISSING_GUEST, HOST_FAILED, SW_SHM }
    public enum GpuBadgeTarget { HOST_DRIVER, GUEST_DRIVER }

    public static final String ORONIX_TURNIP_MARKER_NAME = ".oronix-turnip";
    public static final String ORONIX_GPU_MARKER_NAME = ".oronix-gpu-driver";
    static final String ORONIX_TURNIP_STORE_TOKEN = "-turnip-oronix-";
    static final String ORONIX_PANVK_STORE_TOKEN = "-panvk-oronix-";
    private static final Pattern ICD_LIBRARY_PATH = Pattern.compile("\"library_path\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern SAFE_ICD_JSON_NAME = Pattern.compile("^[a-z0-9_.-]+\\.json$");

    public static final class IcdCandidate {
        public final String fileName, guestPath, resolvedPath, icdJson;

        public IcdCandidate(String fileName, String guestPath, String resolvedPath, String icdJson) {
            this.fileName = nn(fileName);
            this.guestPath = nn(guestPath);
            this.resolvedPath = nn(resolvedPath);
            this.icdJson = nn(icdJson);
        }
    }

    public static final class ResolvedGuestIcd {
        public final String guestPath;
        public final String family;

        public ResolvedGuestIcd(String guestPath, String family) {
            this.guestPath = nn(guestPath);
            this.family = nn(family);
        }
    }

    static boolean isOronixTurnipIcd(boolean hasMarkerFile, String resolvedPath, String icdJson) {
        if (hasMarkerFile) return true;
        if (resolvedPath != null && (resolvedPath.contains(ORONIX_TURNIP_STORE_TOKEN)
                || resolvedPath.contains(MirrorLogic.EXTERNAL_TURNIP_GL_TOKEN))) {
            return true;
        }
        if (icdJson != null && !icdJson.isEmpty()) {
            Matcher m = ICD_LIBRARY_PATH.matcher(icdJson);
            if (m.find()) {
                String libPath = m.group(1);
                return libPath != null && libPath.contains(ORONIX_TURNIP_STORE_TOKEN);
            }
        }
        return false;
    }

    private static boolean isSoftwareIcdName(String fileName) {
        String l = nn(fileName).toLowerCase(Locale.US);
        return l.startsWith("lvp_") || l.startsWith("lvp.") || l.startsWith("swrast");
    }

    private static String extractIcdLibraryPath(String icdJson) {
        if (icdJson == null || icdJson.isEmpty()) return "";
        Matcher m = ICD_LIBRARY_PATH.matcher(icdJson);
        return m.find() ? nn(m.group(1)) : "";
    }

    /**
     * Selects an Oronix-managed guest Vulkan ICD from {@code /run/opengl-driver/share/vulkan/icd.d/*.json}.
     * Matches package-level store tokens ({@code -panvk-oronix-} / {@code -turnip-oronix-}) on each file's
     * resolved symlink target or {@code library_path}, never the parent {@code -oronix-opengl-driver-} buildEnv dir.
     */
    public static ResolvedGuestIcd selectOronixGuestIcd(List<IcdCandidate> candidates,
                                                        String gpuMarkerContent,
                                                        boolean hasLegacyTurnipMarker) {
        if (candidates == null || candidates.isEmpty()) return null;
        List<IcdCandidate> sorted = new ArrayList<>(candidates);
        sorted.sort((a, b) -> nn(a != null ? a.fileName : "").compareTo(nn(b != null ? b.fileName : "")));

        /* Rule 1: explicit .oronix-gpu-driver marker naming canonical ICD JSON file */
        if (gpuMarkerContent != null && !gpuMarkerContent.trim().isEmpty()) {
            String firstLine = gpuMarkerContent.trim();
            int nl = firstLine.indexOf('\n');
            if (nl >= 0) firstLine = firstLine.substring(0, nl).trim();
            if (SAFE_ICD_JSON_NAME.matcher(firstLine).matches()
                    && !firstLine.contains("..") && !isSoftwareIcdName(firstLine)) {
                for (IcdCandidate c : sorted) {
                    if (c != null && firstLine.equals(c.fileName) && !c.guestPath.isEmpty()) {
                        String libPath = extractIcdLibraryPath(c.icdJson);
                        String fam = inferFamilyFromFileName(c.resolvedPath + " " + libPath + " " + c.fileName);
                        return new ResolvedGuestIcd(c.guestPath, fam);
                    }
                }
            }
        }

        /* Rule 2: per-file symlink target or library_path package-level store token */
        for (IcdCandidate c : sorted) {
            if (c == null || c.guestPath.isEmpty() || isSoftwareIcdName(c.fileName)) continue;
            String libPath = extractIcdLibraryPath(c.icdJson);
            if (c.resolvedPath.contains(ORONIX_PANVK_STORE_TOKEN) || libPath.contains(ORONIX_PANVK_STORE_TOKEN)) {
                return new ResolvedGuestIcd(c.guestPath, FAMILY_PANVK);
            }
            if (c.resolvedPath.contains(ORONIX_TURNIP_STORE_TOKEN) || libPath.contains(ORONIX_TURNIP_STORE_TOKEN)) {
                return new ResolvedGuestIcd(c.guestPath, FAMILY_TURNIP);
            }
        }

        /* Rule 3: legacy .oronix-turnip marker compatibility */
        if (hasLegacyTurnipMarker) {
            for (IcdCandidate c : sorted) {
                if (c != null && "freedreno_icd.aarch64.json".equals(c.fileName) && !c.guestPath.isEmpty()) {
                    return new ResolvedGuestIcd(c.guestPath, FAMILY_TURNIP);
                }
            }
        }
        return null;
    }

    /**
     * Pure-JVM auto-SysVk eligibility rule (D3 + P0-2/P1-3 fail-closed):
     * Adreno, empty/unknown renderer, and UNSUPPORTED_KNOWN devices stay on wl_shm in "auto" mode;
     * only supported non-Turnip families (e.g. Mali/PanVK) silently try Android System Vulkan.
     */
    public static boolean isAutoSysVkEligible(String gpuRenderer, DeviceRecommendation rec) {
        if (gpuRenderer != null && gpuRenderer.toLowerCase(Locale.US).contains("adreno")) return false;
        return rec != null && rec.isSupported() && !FAMILY_TURNIP.equals(rec.family);
    }

    /**
     * Detects whether an installed custom Host Vulkan driver belongs to the Mali/PanVK family
     * from persisted metadata (family, variant, or managed/imported filename).
     */
    public static boolean isPanvkHostDriver(String hostFamily, String hostVariant, String hostFileName) {
        String fam = nn(hostFamily).trim().toLowerCase(Locale.US);
        if (FAMILY_PANVK.equals(fam) || "mali".equals(fam)) return true;
        String var = nn(hostVariant).trim().toLowerCase(Locale.US);
        if (var.contains("panvk") || var.contains("panfrost") || var.contains("mali")) return true;
        String base = MirrorLogic.baseName(nn(hostFileName).replace('\\', '/')).trim().toLowerCase(Locale.US);
        return base.contains("panfrost") || base.contains("panvk") || base.contains("mali");
    }

    /**
     * Pure-JVM policy deciding whether {@code host_gpu_mode="auto"} should try Android System Vulkan
     * (Mode 2A) before an installed custom Host Vulkan ICD.
     *
     * <p>Returns {@code true} only in {@code auto} mode when the device is auto-SysVk eligible
     * AND the installed custom Host driver is PanVK/Mali, so OEM System Vulkan takes precedence
     * over Host PanVK (with fallback to Host PanVK if SysVk fails or its circuit breaker is tripped).
     * Adreno Turnip retains Custom-first ordering; {@code custom}, {@code system}, and {@code off}
     * modes never reorder.
     */
    public static boolean shouldPreferSysVkBeforeCustomHost(String family) {
        return isPanvkHostDriver(family, "", "");
    }

    public static boolean shouldPreferSysVkBeforeCustomHost(String hostGpuMode,
                                                            boolean autoSysVkEligible,
                                                            String hostFamily,
                                                            String hostVariant,
                                                            String hostFileName) {
        if (!GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(hostGpuMode)) return false;
        if (!autoSysVkEligible) return false;
        return isPanvkHostDriver(hostFamily, hostVariant, hostFileName);
    }

    /** Decodes 3-bit {@code WLGPU_MODE_*} from {@code nativeGpuStatus()} bits 4..6 (compat: avail&&mode==0 -> Turnip). */
    public static String hostGpuBackendName(int gpuStatusFlags) {
        if ((gpuStatusFlags & 1) == 0) return "";
        int mode = (gpuStatusFlags >>> 4) & 7;
        switch (mode) {
            case WLGPU_MODE_PANVK: return "PanVK";
            case WLGPU_MODE_SYSVK: return "Vulkan";
            case WLGPU_MODE_EXT_AHB: return "Venus";
            case WLGPU_MODE_ICD_EXT: return "ICD";
            case WLGPU_MODE_TURNIP:
            case WLGPU_MODE_NONE:
            default:
                return "Turnip";
        }
    }

    static GpuState classifyInstanceGpu(HostGpuState host, GuestTurnipSource guest,
                                        boolean guestBuiltInOpenGlDriver, boolean zinkEnabled) {
        HostGpuState h = host != null ? host : HostGpuState.MISSING;
        GuestTurnipSource g = guest != null ? guest : GuestTurnipSource.NONE;
        if (h == HostGpuState.BLOCKED || h == HostGpuState.RUNTIME_FAILED) return GpuState.HOST_FAILED;
        boolean hasGuest = (g != GuestTurnipSource.NONE) || guestBuiltInOpenGlDriver;
        if (h == HostGpuState.MISSING) return hasGuest ? GpuState.MISSING_HOST : GpuState.SW_SHM;
        if (!hasGuest) return GpuState.MISSING_GUEST;
        return zinkEnabled ? GpuState.TURNIP_ZINK : GpuState.TURNIP_VULKAN;
    }

    static GpuState classifyGlobalGpu(HostGpuState host, boolean hasGlobalCustomIcd,
                                      boolean anyInstanceTurnipReady, boolean zinkEnabled) {
        HostGpuState h = host != null ? host : HostGpuState.MISSING;
        if (h == HostGpuState.BLOCKED || h == HostGpuState.RUNTIME_FAILED) return GpuState.HOST_FAILED;
        boolean hasAnyGuest = hasGlobalCustomIcd || anyInstanceTurnipReady;
        if (h == HostGpuState.MISSING) return hasAnyGuest ? GpuState.MISSING_HOST : GpuState.SW_SHM;
        if (!hasAnyGuest) return GpuState.MISSING_GUEST;
        return zinkEnabled ? GpuState.TURNIP_ZINK : GpuState.TURNIP_VULKAN;
    }

    public static String familyShortName(String family) {
        if (FAMILY_PANVK.equalsIgnoreCase(nn(family))) return "PanVK";
        if ("vulkan".equalsIgnoreCase(nn(family))) return "Vulkan";
        return "Turnip";
    }

    public static String gpuBadgeLabel(GpuState state) {
        return gpuBadgeLabel(state, FAMILY_TURNIP);
    }

    public static String gpuBadgeLabel(GpuState state, String family) {
        if (state == null) return "wl_shm";
        String drv = familyShortName(family);
        switch (state) {
            case TURNIP_ZINK: return drv + " + Zink";
            case TURNIP_VULKAN: return drv;
            case MISSING_HOST: return I18n.t(S.gpu_badge_missing_host);
            case MISSING_GUEST: return I18n.t(S.gpu_badge_missing_guest);
            case HOST_FAILED: return I18n.t(S.gpu_badge_host_failed);
            case SW_SHM:
            default: return "wl_shm";
        }
    }

    public static String globalGpuBannerLabel(GpuState state, boolean hostActiveDmabuf, String activeHostShortLabel) {
        return globalGpuBannerLabel(state, hostActiveDmabuf, activeHostShortLabel, FAMILY_TURNIP);
    }

    public static String globalGpuBannerLabel(GpuState state, boolean hostActiveDmabuf,
                                              String activeHostShortLabel, String family) {
        if (hostActiveDmabuf && (state == GpuState.TURNIP_ZINK || state == GpuState.TURNIP_VULKAN)
                && activeHostShortLabel != null && !activeHostShortLabel.isEmpty()
                && !"wl_shm".equals(activeHostShortLabel)) {
            return activeHostShortLabel;
        }
        return gpuBadgeLabel(state, family);
    }

    public static GpuBadgeTarget gpuBadgeClickTarget(GpuState state) {
        if (state == null) return GpuBadgeTarget.HOST_DRIVER;
        switch (state) {
            case MISSING_GUEST:
            case TURNIP_ZINK:
            case TURNIP_VULKAN:
                return GpuBadgeTarget.GUEST_DRIVER;
            case MISSING_HOST:
            case HOST_FAILED:
            case SW_SHM:
            default:
                return GpuBadgeTarget.HOST_DRIVER;
        }
    }

    public static boolean isGpuStateActionNeeded(GpuState state) {
        if (state == null) return false;
        switch (state) {
            case MISSING_GUEST:
            case MISSING_HOST:
            case HOST_FAILED:
            case SW_SHM:
                return true;
            case TURNIP_ZINK:
            case TURNIP_VULKAN:
            default:
                return false;
        }
    }

    /* ======================== 2. HOST DRIVER FILENAME, ZIP & ELF VALIDATION ======================== */

    private static final Pattern SAFE_HOST_DRIVER_NAME = Pattern.compile(
        "^libvulkan_(?:freedreno|panfrost)(?:-[0-9a-f]{8})?\\.so$");

    static String normalizeTurnipSha(String raw) {
        return raw == null ? "" : MirrorLogic.normalizeSha256Digest(raw);
    }

    static String hostDriverFileName(String family, String sha256) {
        String prefix = FAMILY_PANVK.equals(family) ? "libvulkan_panfrost" : "libvulkan_freedreno";
        String norm = normalizeTurnipSha(sha256);
        return norm.length() < 8 ? (prefix + ".so") : (prefix + "-" + norm.substring(0, 8) + ".so");
    }

    static String hostTurnipFileName(String sha256) {
        return hostDriverFileName(FAMILY_TURNIP, sha256);
    }

    static boolean isSafeHostDriverFileName(String name) {
        return name != null && SAFE_HOST_DRIVER_NAME.matcher(name).matches();
    }

    static boolean isSafeHostTurnipFileName(String name) {
        return isSafeHostDriverFileName(name);
    }

    static String inferFamilyFromFileName(String name) {
        String l = nn(name).toLowerCase(Locale.US);
        return (l.contains("panfrost") || l.contains("panvk")) ? FAMILY_PANVK : FAMILY_TURNIP;
    }

    static String inferFamilyFromElf(byte[] head, int len, String nameHint) {
        String hint = nn(nameHint).toLowerCase(Locale.US);
        if (hint.contains("panfrost") || hint.contains("panvk")) return FAMILY_PANVK;
        if (hint.contains("freedreno") || hint.contains("turnip")) return FAMILY_TURNIP;
        int n = head == null ? 0 : Math.min(len, head.length);
        if (n >= 64 && containsDynstr(head, n, "libvulkan_panfrost.so")) return FAMILY_PANVK;
        return FAMILY_TURNIP;
    }

    /** Picks the Vulkan driver .so entry from a Host driver zip archive, rejecting unsafe paths. */
    static String chooseTurnipZipEntry(List<String> entries, String metaLibraryName) {
        if (entries == null || entries.isEmpty()) return null;
        String wantBase = (metaLibraryName != null && metaLibraryName.toLowerCase(Locale.US).endsWith(".so"))
            ? MirrorLogic.baseName(metaLibraryName.replace('\\', '/')) : "";
        String byMeta = null, byExact = null, byHint = null, onlySo = null;
        int soCount = 0;
        for (String raw : entries) {
            if (raw == null || raw.isEmpty() || raw.endsWith("/") || raw.indexOf('\0') >= 0) continue;
            String norm = raw.replace('\\', '/');
            if (norm.startsWith("/") || norm.equals("..") || norm.startsWith("../")
                || norm.endsWith("/..") || norm.contains("/../")) continue;
            String base = MirrorLogic.baseName(norm);
            String bl = base.toLowerCase(Locale.US);
            if (!bl.endsWith(".so")) continue;
            soCount++;
            if (onlySo == null) onlySo = raw;
            if (!wantBase.isEmpty() && base.equals(wantBase) && byMeta == null) byMeta = raw;
            if (("libvulkan_freedreno.so".equals(bl) || "libvulkan_panfrost.so".equals(bl)) && byExact == null) {
                byExact = raw;
            }
            if ((bl.contains("freedreno") || bl.contains("panfrost") || bl.contains("turnip")
                    || bl.contains("panvk") || bl.contains("vulkan")) && byHint == null) {
                byHint = raw;
            }
        }
        if (byMeta != null) return byMeta;
        if (byExact != null) return byExact;
        if (byHint != null) return byHint;
        return soCount == 1 ? onlySo : null;
    }

    /* shortcut: scans up to 1 MiB for NUL-delimited .dynstr names instead of parsing PT_DYNAMIC,
       and requires EM_AARCH64 since Oronix only supports host Vulkan ICDs on ARM64 Android. */
    static String validateHostTurnipElf(byte[] head, int len) {
        return validateHostTurnipElf(head, len, 4096L);
    }

    static String validateHostTurnipElf(byte[] head, int len, long hostPageSize) {
        int n = head == null ? 0 : Math.min(len, head.length);
        if (n < 64 || head[0] != 0x7f || head[1] != 'E' || head[2] != 'L' || head[3] != 'F') {
            return I18n.t(S.turnip_elf_invalid);
        }
        if (head[4] != 2 || head[5] != 1) return I18n.t(S.turnip_elf_not_64le, "arm64-v8a Android");
        int eType = readLe16(head, 16);
        int eMachine = readLe16(head, 18);
        if (eType != 3) return I18n.t(S.turnip_elf_not_dyn);
        if (eMachine != 183) return I18n.t(S.turnip_elf_not_arm64, "arm64-v8a Android");

        String alignErr = validateElfPtLoadAlignment(head, n, hostPageSize);
        if (alignErr != null) return alignErr;

        boolean hasLinuxLibc = containsDynstr(head, n, "libc.so.6")
            || containsDynstr(head, n, "ld-linux-aarch64.so.1")
            || containsDynstr(head, n, "libc.musl-aarch64.so.1")
            || containsDynstr(head, n, "ld-musl-aarch64.so.1");
        if (hasLinuxLibc && !containsDynstr(head, n, "liblog.so")
                && !containsDynstr(head, n, "libnativewindow.so")) {
            return I18n.t(S.turnip_elf_host_got_linux);
        }
        boolean hasBionic = containsDynstr(head, n, "liblog.so")
            || containsDynstr(head, n, "libandroid.so")
            || containsDynstr(head, n, "libnativewindow.so")
            || (containsDynstr(head, n, "libc.so") && !hasLinuxLibc);
        if (!hasBionic) return I18n.t(S.turnip_elf_host_no_bionic);
        if (!containsDynstr(head, n, "HMI") && !containsDynstr(head, n, "vk_icdGetInstanceProcAddr")) {
            return I18n.t(S.turnip_elf_host_no_vulkan);
        }
        return null;
    }

    private static String validateElfPtLoadAlignment(byte[] buf, int n, long hostPageSize) {
        long reqAlign = hostPageSize >= 4096L ? hostPageSize : 4096L;
        long phoff = readLe64(buf, 32);
        int phent = readLe16(buf, 54);
        int phnum = readLe16(buf, 56);
        if (phoff < 64L || phent < 56 || phnum <= 0 || phnum > 128) {
            return I18n.t(S.turnip_elf_invalid);
        }
        long tableEnd = phoff + (long) phent * phnum;
        if (tableEnd < phoff || tableEnd > n) {
            return I18n.t(S.turnip_elf_invalid);
        }
        int loadCount = 0;
        for (int i = 0; i < phnum; i++) {
            int io = (int) (phoff + (long) i * phent);
            if (readLe32(buf, io) != 1) continue; /* PT_LOAD */
            loadCount++;
            long pOffset = readLe64(buf, io + 8);
            long pVaddr = readLe64(buf, io + 16);
            long pAlign = readLe64(buf, io + 48);
            if (pAlign < 4096L || (pAlign & (pAlign - 1L)) != 0L) {
                return I18n.t(S.turnip_elf_invalid);
            }
            if (pAlign < reqAlign) {
                return I18n.t(S.turnip_elf_page_align, pAlign / 1024L, reqAlign / 1024L);
            }
            if (Long.remainderUnsigned(pVaddr, reqAlign) != Long.remainderUnsigned(pOffset, reqAlign)) {
                return I18n.t(S.turnip_elf_invalid);
            }
        }
        return loadCount > 0 ? null : I18n.t(S.turnip_elf_invalid);
    }

    private static int readLe16(byte[] b, int o) {
        return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8);
    }

    private static int readLe32(byte[] b, int o) {
        return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8)
            | ((b[o + 2] & 0xff) << 16) | ((b[o + 3] & 0xff) << 24);
    }

    private static long readLe64(byte[] b, int o) {
        return (readLe32(b, o) & 0xffffffffL) | ((long) readLe32(b, o + 4) << 32);
    }

    private static boolean containsDynstr(byte[] buf, int len, String name) {
        int m = name.length();
        for (int i = 0, limit = len - m - 1; i <= limit; i++) {
            if (i > 0 && buf[i - 1] != 0) continue;
            if ((buf[i] & 0xff) != name.charAt(0) || buf[i + m] != 0) continue;
            boolean ok = true;
            for (int j = 1; j < m; j++) {
                if ((buf[i + j] & 0xff) != name.charAt(j)) { ok = false; break; }
            }
            if (ok) return true;
        }
        return false;
    }

    /* ======================== 3. STATIC DRIVERS.JSON CATALOG MODEL & PARSER ======================== */

    static final class VariantInfo {
        final String name, slug, flakeAttr, openglDriverAttr, description;
        final List<String> fallbackOrder;

        VariantInfo(String name, String slug, String flakeAttr, String openglDriverAttr,
                    String description, List<String> fallbackOrder) {
            this.name = nn(name); this.slug = nn(slug);
            this.flakeAttr = nn(flakeAttr); this.openglDriverAttr = nn(openglDriverAttr);
            this.description = nn(description);
            this.fallbackOrder = immList(fallbackOrder);
        }
    }

    static final class AdrenoRule {
        final List<Integer> adrenoNumbers;
        final int minAdreno, maxAdreno;
        final boolean requireSamsung, requireOneUi;
        final String variant;

        AdrenoRule(List<Integer> nums, int minA, int maxA, boolean reqSam, boolean reqOneUi, String variant) {
            this.adrenoNumbers = immList(nums);
            this.minAdreno = minA; this.maxAdreno = maxA;
            this.requireSamsung = reqSam; this.requireOneUi = reqOneUi;
            this.variant = nn(variant);
        }
    }

    static final class SocRule {
        final List<String> prefixes;
        final boolean requireSamsung, requireOneUi;
        final String variant;

        SocRule(List<String> prefixes, boolean reqSam, boolean reqOneUi, String variant) {
            List<String> norm = new ArrayList<>();
            if (prefixes != null) {
                for (String p : prefixes) if (p != null && !p.trim().isEmpty()) norm.add(p.trim().toUpperCase(Locale.US));
            }
            this.prefixes = Collections.unmodifiableList(norm);
            this.requireSamsung = reqSam; this.requireOneUi = reqOneUi;
            this.variant = nn(variant);
        }
    }

    static final class UnsupportedRule {
        final String id;
        final String rendererRegex;
        final Pattern compiledPattern;
        final List<String> socPrefixes;
        final String reasonEn;
        final String reasonZh;

        UnsupportedRule(String id, String rendererRegex, List<String> socPrefixes, String reasonEn, String reasonZh) {
            this.id = nn(id);
            this.rendererRegex = nn(rendererRegex).trim();
            Pattern pat = null;
            if (!this.rendererRegex.isEmpty()) {
                try { pat = Pattern.compile(this.rendererRegex, Pattern.CASE_INSENSITIVE); }
                catch (Throwable ignored) {}
            }
            this.compiledPattern = pat;
            this.socPrefixes = normalizeSocPrefixes(socPrefixes);
            this.reasonEn = nn(reasonEn);
            this.reasonZh = nn(reasonZh);
        }

        String localizedReason(boolean preferChinese) {
            return preferChinese ? (!reasonZh.isEmpty() ? reasonZh : reasonEn) : (!reasonEn.isEmpty() ? reasonEn : reasonZh);
        }
    }

    static final class FamilyRule {
        final String family;
        final String variant;
        final String rendererRegex;
        final Pattern compiledPattern;
        final List<String> socPrefixes;

        FamilyRule(String family, String variant, String rendererRegex, List<String> socPrefixes) {
            this.family = nn(family).toLowerCase(Locale.US);
            this.variant = nn(variant);
            this.rendererRegex = nn(rendererRegex).trim();
            Pattern pat = null;
            if (!this.rendererRegex.isEmpty()) {
                try { pat = Pattern.compile(this.rendererRegex, Pattern.CASE_INSENSITIVE); }
                catch (Throwable ignored) {}
            }
            this.compiledPattern = pat;
            this.socPrefixes = normalizeSocPrefixes(socPrefixes);
        }
    }

    private static List<String> normalizeSocPrefixes(List<String> prefixes) {
        List<String> norm = new ArrayList<>();
        if (prefixes != null) {
            for (String p : prefixes) {
                if (p != null && !p.trim().isEmpty()) norm.add(p.trim().toUpperCase(Locale.US));
            }
        }
        return Collections.unmodifiableList(norm);
    }

    static final class DeviceRules {
        final String adrenoRegex;
        final Pattern compiledAdrenoPattern;
        final List<String> nonAdrenoKeywords;
        final List<AdrenoRule> adrenoRules;
        final List<SocRule> socRules;
        final List<UnsupportedRule> unsupportedRules;
        final List<FamilyRule> familyRules;

        DeviceRules(String adrenoRegex, List<String> nonAdrenoKeywords,
                    List<AdrenoRule> adrenoRules, List<SocRule> socRules) {
            this(adrenoRegex, nonAdrenoKeywords, adrenoRules, socRules,
                DEFAULT_UNSUPPORTED_RULES, DEFAULT_FAMILY_RULES);
        }

        DeviceRules(String adrenoRegex, List<String> nonAdrenoKeywords,
                    List<AdrenoRule> adrenoRules, List<SocRule> socRules,
                    List<UnsupportedRule> unsupportedRules, List<FamilyRule> familyRules) {
            String rx = (adrenoRegex != null && !adrenoRegex.trim().isEmpty()) ? adrenoRegex.trim() : DEFAULT_ADRENO_REGEX;
            Pattern pat;
            try { pat = Pattern.compile(rx, Pattern.CASE_INSENSITIVE); }
            catch (Throwable ignored) { rx = DEFAULT_ADRENO_REGEX; pat = Pattern.compile(rx, Pattern.CASE_INSENSITIVE); }
            this.adrenoRegex = rx;
            this.compiledAdrenoPattern = pat;
            List<String> kw = new ArrayList<>();
            if (nonAdrenoKeywords != null) {
                for (String k : nonAdrenoKeywords) if (k != null && !k.trim().isEmpty()) kw.add(k.trim().toLowerCase(Locale.US));
            }
            this.nonAdrenoKeywords = Collections.unmodifiableList(kw);
            this.adrenoRules = immList(adrenoRules);
            this.socRules = immList(socRules);
            this.unsupportedRules = immList(unsupportedRules);
            this.familyRules = immList(familyRules);
        }
    }

    public static final class DriverAsset {
        public final String variant, slug, name, url, sha256, tag, date, flakeAttr, openglDriverAttr;
        public final long size;

        public DriverAsset(String variant, String slug, String name, String url, String sha256,
                           long size, String tag, String date, String flakeAttr, String openglDriverAttr) {
            this.variant = nn(variant); this.slug = nn(slug); this.name = nn(name);
            this.url = nn(url); this.sha256 = nn(sha256); this.size = Math.max(0L, size);
            this.tag = nn(tag); this.date = nn(date);
            this.flakeAttr = nn(flakeAttr); this.openglDriverAttr = nn(openglDriverAttr);
        }
    }

    public static final class VariantRelease {
        public final String variant, tag, date, slug, flakeAttr, openglDriverAttr;
        public final DriverAsset host, guest;

        public VariantRelease(String variant, String tag, String date, String slug,
                              String flakeAttr, String openglDriverAttr, DriverAsset host, DriverAsset guest) {
            this.variant = nn(variant); this.tag = nn(tag); this.date = nn(date);
            this.slug = nn(slug); this.flakeAttr = nn(flakeAttr); this.openglDriverAttr = nn(openglDriverAttr);
            this.host = host; this.guest = guest;
        }
    }

    static final class ReleaseEntry {
        final String tag, date;
        final boolean prerelease;
        final List<DriverAsset> hostAssets, guestAssets;

        ReleaseEntry(String tag, String date, boolean prerelease,
                     List<DriverAsset> hostAssets, List<DriverAsset> guestAssets) {
            this.tag = nn(tag); this.date = nn(date); this.prerelease = prerelease;
            this.hostAssets = immList(hostAssets);
            this.guestAssets = immList(guestAssets);
        }

        DriverAsset findHostAsset(String variant) {
            if (variant == null) return null;
            for (DriverAsset a : hostAssets) if (variant.equals(a.variant)) return a;
            return null;
        }

        DriverAsset findGuestAsset(String variant) {
            if (variant == null) return null;
            for (DriverAsset a : guestAssets) if (variant.equals(a.variant)) return a;
            return null;
        }
    }

    public static final class DriverFamily {
        public final String id, displayName, upstreamRepo, libPrefix, icdFileName, kernelDevice;
        final List<VariantInfo> variants;
        final Map<String, VariantInfo> variantByName;
        final Map<String, VariantRelease> latest;
        final List<ReleaseEntry> releases;

        DriverFamily(String id, String displayName, String upstreamRepo, String libPrefix,
                     String icdFileName, String kernelDevice, List<VariantInfo> variants,
                     Map<String, VariantRelease> latest, List<ReleaseEntry> releases) {
            this.id = nn(id).toLowerCase(Locale.US);
            this.displayName = !nn(displayName).isEmpty() ? displayName : familyShortName(this.id);
            this.upstreamRepo = !nn(upstreamRepo).isEmpty() ? upstreamRepo
                : (FAMILY_PANVK.equals(this.id) ? PANVK_DEFAULT_REPO : TURNIP_DEFAULT_REPO);
            this.libPrefix = !nn(libPrefix).isEmpty() ? libPrefix
                : (FAMILY_PANVK.equals(this.id) ? "libvulkan_panfrost" : "libvulkan_freedreno");
            this.icdFileName = !nn(icdFileName).isEmpty() ? icdFileName
                : (FAMILY_PANVK.equals(this.id) ? "panfrost_icd.aarch64.json" : "freedreno_icd.aarch64.json");
            this.kernelDevice = !nn(kernelDevice).isEmpty() ? kernelDevice
                : (FAMILY_PANVK.equals(this.id) ? "/dev/mali0" : "/dev/kgsl-3d0");
            this.variants = immList(variants);
            Map<String, VariantInfo> vMap = new LinkedHashMap<>();
            for (VariantInfo vi : this.variants) vMap.put(vi.name, vi);
            this.variantByName = Collections.unmodifiableMap(vMap);
            this.latest = latest != null ? Collections.unmodifiableMap(new LinkedHashMap<>(latest)) : Collections.emptyMap();
            this.releases = immList(releases);
        }

        VariantInfo findVariant(String name) { return name != null ? variantByName.get(name) : null; }

        VariantInfo findVariantBySlug(String slug) {
            if (slug == null || slug.isEmpty()) return null;
            for (VariantInfo vi : variants) if (slug.equals(vi.slug)) return vi;
            return null;
        }

        String variantDescription(String name) {
            VariantInfo vi = findVariant(name);
            return vi != null ? vi.description : "";
        }

        public VariantRelease latestFor(String variant) { return variant != null ? latest.get(variant) : null; }

        List<String> hostVariantNames() {
            Set<String> out = new LinkedHashSet<>();
            for (VariantInfo vi : variants) {
                VariantRelease vr = latest.get(vi.name);
                if (vr != null && vr.host != null) out.add(vi.name);
            }
            for (ReleaseEntry r : releases) {
                for (DriverAsset a : r.hostAssets) if (!a.variant.isEmpty()) out.add(a.variant);
            }
            return Collections.unmodifiableList(new ArrayList<>(out));
        }

        List<VariantRelease> guestVariants() {
            List<VariantRelease> out = new ArrayList<>();
            for (VariantInfo vi : variants) {
                VariantRelease vr = latest.get(vi.name);
                if (vr != null && vr.guest != null && isValidOpenGlDriverAttr(vr.openglDriverAttr)) out.add(vr);
            }
            for (VariantRelease vr : latest.values()) {
                if (vr.guest != null && isValidOpenGlDriverAttr(vr.openglDriverAttr)
                        && !variantByName.containsKey(vr.variant)) {
                    out.add(vr);
                }
            }
            return Collections.unmodifiableList(out);
        }

        List<VariantRelease> orderedGuestVariants(String recommendedVariant, String installedVariant) {
            return TurnipLogic.orderGuestVariants(guestVariants(), recommendedVariant, installedVariant);
        }

        public DriverAsset findHostUpdate(String installedRepo, String installedTag, String installedVariant) {
            if (installedTag == null || installedTag.isEmpty() || installedVariant == null || installedVariant.isEmpty()) {
                return null;
            }
            String defRepo = FAMILY_PANVK.equals(id) ? PANVK_DEFAULT_REPO : TURNIP_DEFAULT_REPO;
            if (!upstreamRepo.equals(installedRepo) && !defRepo.equals(installedRepo)) return null;
            VariantRelease vr = latest.get(installedVariant);
            if (vr == null || vr.host == null || vr.host.tag.isEmpty()) return null;
            return installedTag.equals(vr.host.tag) ? null : vr.host;
        }
    }

    public static final class DriverCatalog {
        final int schemaVersion;
        final int catalogRevision;
        public final String upstreamRepo, generatedAt;
        final List<VariantInfo> variants;
        final Map<String, VariantInfo> variantByName;
        final DeviceRules deviceRules;
        final Map<String, VariantRelease> latest;
        final List<ReleaseEntry> releases;
        final Map<String, DriverFamily> families;

        DriverCatalog(int schemaVersion, String upstreamRepo, String generatedAt,
                      List<VariantInfo> variants, DeviceRules deviceRules,
                      Map<String, VariantRelease> latest, List<ReleaseEntry> releases) {
            this(schemaVersion, 1, upstreamRepo, generatedAt, variants, deviceRules, latest, releases, null);
        }

        DriverCatalog(int schemaVersion, int catalogRevision, String upstreamRepo, String generatedAt,
                      List<VariantInfo> variants, DeviceRules deviceRules,
                      Map<String, VariantRelease> latest, List<ReleaseEntry> releases,
                      Map<String, DriverFamily> extraFamilies) {
            this.schemaVersion = schemaVersion;
            this.catalogRevision = Math.max(1, catalogRevision);
            this.upstreamRepo = (upstreamRepo != null && !upstreamRepo.isEmpty()) ? upstreamRepo : TURNIP_DEFAULT_REPO;
            this.generatedAt = nn(generatedAt);
            this.variants = immList(variants);
            Map<String, VariantInfo> vMap = new LinkedHashMap<>();
            for (VariantInfo vi : this.variants) vMap.put(vi.name, vi);
            this.variantByName = Collections.unmodifiableMap(vMap);
            this.deviceRules = deviceRules;
            this.latest = latest != null ? Collections.unmodifiableMap(new LinkedHashMap<>(latest)) : Collections.emptyMap();
            this.releases = immList(releases);

            Map<String, DriverFamily> famMap = new LinkedHashMap<>();
            if (!this.variants.isEmpty() || !this.latest.isEmpty() || !this.releases.isEmpty()) {
                famMap.put(FAMILY_TURNIP, new DriverFamily(
                    FAMILY_TURNIP, "Turnip (Adreno)", this.upstreamRepo,
                    "libvulkan_freedreno", "freedreno_icd.aarch64.json", "/dev/kgsl-3d0",
                    this.variants, this.latest, this.releases));
            }
            if (extraFamilies != null) {
                for (Map.Entry<String, DriverFamily> e : extraFamilies.entrySet()) {
                    if (e.getKey() != null && !e.getKey().isEmpty() && e.getValue() != null) {
                        famMap.put(e.getKey().toLowerCase(Locale.US), e.getValue());
                    }
                }
            }
            this.families = Collections.unmodifiableMap(famMap);
        }

        public DriverFamily family(String familyId) {
            if (familyId == null || familyId.trim().isEmpty()) return families.get(FAMILY_TURNIP);
            return families.get(familyId.trim().toLowerCase(Locale.US));
        }

        public DriverFamily familyOrDefault(String familyId) {
            DriverFamily f = family(familyId);
            if (f != null) return f;
            DriverFamily t = families.get(FAMILY_TURNIP);
            if (t != null) return t;
            return families.isEmpty() ? null : families.values().iterator().next();
        }

        public List<DriverFamily> allFamilies() {
            return Collections.unmodifiableList(new ArrayList<>(families.values()));
        }

        VariantInfo findVariantAcrossFamilies(String familyId, String slug) {
            if (slug == null || slug.isEmpty()) return null;
            if (familyId != null && !familyId.isEmpty()) {
                DriverFamily f = family(familyId);
                if (f != null) {
                    VariantInfo vi = f.findVariantBySlug(slug);
                    if (vi != null) return vi;
                }
            }
            for (DriverFamily f : families.values()) {
                VariantInfo vi = f.findVariantBySlug(slug);
                if (vi != null) return vi;
            }
            return null;
        }

        public DriverAsset findHostUpdateAcrossFamilies(String familyId, String installedRepo,
                                                 String installedTag, String installedVariant) {
            if (familyId != null && !familyId.isEmpty()) {
                DriverFamily f = family(familyId);
                if (f != null) {
                    DriverAsset upd = f.findHostUpdate(installedRepo, installedTag, installedVariant);
                    if (upd != null) return upd;
                }
            }
            for (DriverFamily f : families.values()) {
                DriverAsset upd = f.findHostUpdate(installedRepo, installedTag, installedVariant);
                if (upd != null) return upd;
            }
            return null;
        }

        VariantInfo findVariant(String name) {
            DriverFamily f = family(FAMILY_TURNIP);
            return f != null ? f.findVariant(name) : null;
        }

        VariantInfo findVariantBySlug(String slug) {
            DriverFamily f = family(FAMILY_TURNIP);
            return f != null ? f.findVariantBySlug(slug) : null;
        }

        String variantDescription(String name) {
            DriverFamily f = family(FAMILY_TURNIP);
            return f != null ? f.variantDescription(name) : "";
        }

        VariantRelease latestFor(String variant) {
            DriverFamily f = family(FAMILY_TURNIP);
            return f != null ? f.latestFor(variant) : null;
        }

        List<String> hostVariantNames() {
            DriverFamily f = family(FAMILY_TURNIP);
            return f != null ? f.hostVariantNames() : Collections.emptyList();
        }

        List<VariantRelease> guestVariants() {
            DriverFamily f = family(FAMILY_TURNIP);
            return f != null ? f.guestVariants() : Collections.emptyList();
        }

        List<VariantRelease> orderedGuestVariants(String recommendedVariant, String installedVariant) {
            return TurnipLogic.orderGuestVariants(guestVariants(), recommendedVariant, installedVariant);
        }

        public DriverAsset findHostUpdate(String installedRepo, String installedTag, String installedVariant) {
            DriverFamily f = family(FAMILY_TURNIP);
            return f != null ? f.findHostUpdate(installedRepo, installedTag, installedVariant) : null;
        }
    }

    /** Parses static {@code drivers/drivers.json} via core JsonStream (zero Android/org.json deps). */
    static DriverCatalog parseDriversCatalog(String json, boolean preferChinese) throws IOException {
        if (json == null || json.trim().isEmpty()) throw new IOException("empty drivers.json");
        JsonStream js = new JsonStream(
            new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
        Map<String, Object> root = asMap(readJsonValue(js, 0));
        if (root == null) throw new IOException("drivers.json root must be object");

        int schemaVersion = (int) longVal(root.get("schemaVersion"), 0L);
        if (schemaVersion != 1) throw new IOException("unsupported drivers.json schemaVersion: " + schemaVersion);
        int catalogRevision = (int) longVal(root.get("catalogRevision"), 1L);
        String upstreamRepo = strVal(root.get("upstreamRepo"));
        String generatedAt = strVal(root.get("generatedAt"));

        List<VariantInfo> variants = parseVariantsMap(asMap(root.get("variants")), preferChinese);
        DeviceRules rules = parseDeviceRulesMap(asMap(root.get("deviceRules")));
        Map<String, VariantRelease> latest = parseLatestMap(asMap(root.get("latest")));
        List<ReleaseEntry> releases = parseReleasesList(asList(root.get("releases")));

        Map<String, DriverFamily> extraFamilies = new LinkedHashMap<>();
        Map<String, Object> fMap = asMap(root.get("families"));
        if (fMap != null) {
            for (Map.Entry<String, Object> e : fMap.entrySet()) {
                String famId = e.getKey().trim().toLowerCase(Locale.US);
                Map<String, Object> fo = asMap(e.getValue());
                if (famId.isEmpty() || fo == null) continue;
                String dispName = localizedText(fo.get("displayName"), preferChinese);
                List<VariantInfo> fVars = parseVariantsMap(asMap(fo.get("variants")), preferChinese);
                Map<String, VariantRelease> fLatest = parseLatestMap(asMap(fo.get("latest")));
                List<ReleaseEntry> fRels = parseReleasesList(asList(fo.get("releases")));
                if (!fVars.isEmpty() || !fLatest.isEmpty() || !fRels.isEmpty()) {
                    extraFamilies.put(famId, new DriverFamily(
                        famId, dispName, strVal(fo.get("upstreamRepo")), strVal(fo.get("libPrefix")),
                        strVal(fo.get("icdFileName")), strVal(fo.get("kernelDevice")),
                        fVars, fLatest, fRels));
                }
            }
        }

        if (variants.isEmpty() && latest.isEmpty() && releases.isEmpty() && extraFamilies.isEmpty()) {
            throw new IOException("empty drivers.json catalog");
        }
        return new DriverCatalog(schemaVersion, catalogRevision, upstreamRepo, generatedAt,
            variants, rules, latest, releases, extraFamilies);
    }

    private static List<VariantInfo> parseVariantsMap(Map<String, Object> vMap, boolean preferChinese) {
        List<VariantInfo> variants = new ArrayList<>();
        if (vMap == null) return variants;
        for (Map.Entry<String, Object> e : vMap.entrySet()) {
            Map<String, Object> vo = asMap(e.getValue());
            String name = e.getKey().trim();
            if (name.isEmpty() || vo == null) continue;
            String desc = localizedText(vo.get("description"), preferChinese);
            variants.add(new VariantInfo(name, strVal(vo.get("slug")), strVal(vo.get("flakeAttr")),
                strVal(vo.get("openglDriverAttr")), desc, strList(vo.get("fallbackOrder"))));
        }
        return variants;
    }

    private static Map<String, VariantRelease> parseLatestMap(Map<String, Object> lMap) {
        Map<String, VariantRelease> latest = new LinkedHashMap<>();
        if (lMap == null) return latest;
        for (Map.Entry<String, Object> e : lMap.entrySet()) {
            Map<String, Object> lo = asMap(e.getValue());
            String varName = e.getKey().trim();
            if (varName.isEmpty() || lo == null) continue;
            String tag = strVal(lo.get("tag")), date = strVal(lo.get("date")), slug = strVal(lo.get("slug"));
            String flakeAttr = strVal(lo.get("flakeAttr")), glAttr = strVal(lo.get("openglDriverAttr"));
            DriverAsset host = parseAssetMap(asMap(lo.get("host")), varName, slug, tag, date, "", "");
            DriverAsset guest = parseAssetMap(asMap(lo.get("guest")), varName, slug, tag, date, flakeAttr, glAttr);
            if (host != null || guest != null) {
                latest.put(varName, new VariantRelease(varName, tag, date, slug, flakeAttr, glAttr, host, guest));
            }
        }
        return latest;
    }

    private static List<ReleaseEntry> parseReleasesList(List<Object> rList) {
        List<ReleaseEntry> releases = new ArrayList<>();
        if (rList == null) return releases;
        for (Object item : rList) {
            Map<String, Object> ro = asMap(item);
            if (ro == null) continue;
            String tag = strVal(ro.get("tag")), date = strVal(ro.get("date"));
            if (tag.isEmpty()) continue;
            boolean pre = boolVal(ro.get("prerelease"));
            List<DriverAsset> hosts = parseAssetList(asList(ro.get("host")), tag, date);
            List<DriverAsset> guests = parseAssetList(asList(ro.get("guest")), tag, date);
            if (!hosts.isEmpty() || !guests.isEmpty()) {
                releases.add(new ReleaseEntry(tag, date, pre, hosts, guests));
            }
        }
        return releases;
    }

    private static String localizedText(Object val, boolean preferChinese) {
        if (val instanceof String) return ((String) val).trim();
        Map<String, Object> m = asMap(val);
        if (m == null) return "";
        String en = strVal(m.get("en"));
        String zh = strVal(m.get("zh-CN"));
        return preferChinese ? (!zh.isEmpty() ? zh : en) : (!en.isEmpty() ? en : zh);
    }

    private static DeviceRules parseDeviceRulesMap(Map<String, Object> m) {
        if (m == null) return null;
        List<AdrenoRule> aRules = new ArrayList<>();
        List<Object> rawA = asList(m.get("adrenoRules"));
        if (rawA != null) {
            for (Object o : rawA) {
                Map<String, Object> r = asMap(o);
                if (r == null) continue;
                List<Integer> nums = new ArrayList<>();
                List<Object> rawNums = asList(r.get("adrenoNumbers"));
                if (rawNums != null) {
                    for (Object n : rawNums) if (n instanceof Long) nums.add(((Long) n).intValue());
                }
                aRules.add(new AdrenoRule(nums, (int) longVal(r.get("minAdreno"), -1L),
                    (int) longVal(r.get("maxAdreno"), -1L), boolVal(r.get("requireSamsung")),
                    boolVal(r.get("requireOneUi")), strVal(r.get("variant"))));
            }
        }
        List<SocRule> sRules = new ArrayList<>();
        List<Object> rawS = asList(m.get("socRules"));
        if (rawS != null) {
            for (Object o : rawS) {
                Map<String, Object> r = asMap(o);
                if (r == null) continue;
                sRules.add(new SocRule(strList(r.get("prefixes")), boolVal(r.get("requireSamsung")),
                    boolVal(r.get("requireOneUi")), strVal(r.get("variant"))));
            }
        }
        List<UnsupportedRule> uRules;
        if (m.containsKey("unsupportedRules")) {
            uRules = new ArrayList<>();
            List<Object> rawU = asList(m.get("unsupportedRules"));
            if (rawU != null) {
                for (Object o : rawU) {
                    Map<String, Object> r = asMap(o);
                    if (r == null) continue;
                    Object reasonObj = r.get("reason");
                    String rEn = "", rZh = "";
                    if (reasonObj instanceof String) {
                        rEn = rZh = ((String) reasonObj).trim();
                    } else {
                        Map<String, Object> rm = asMap(reasonObj);
                        if (rm != null) {
                            rEn = strVal(rm.get("en"));
                            rZh = strVal(rm.get("zh-CN"));
                        }
                    }
                    uRules.add(new UnsupportedRule(
                        strVal(r.get("id")), strVal(r.get("rendererRegex")),
                        strList(r.get("socPrefixes")), rEn, rZh));
                }
            }
        } else {
            uRules = DEFAULT_UNSUPPORTED_RULES;
        }
        List<FamilyRule> fRules;
        if (m.containsKey("familyRules")) {
            fRules = new ArrayList<>();
            List<Object> rawF = asList(m.get("familyRules"));
            if (rawF != null) {
                for (Object o : rawF) {
                    Map<String, Object> r = asMap(o);
                    if (r == null) continue;
                    String fam = strVal(r.get("family"));
                    String var = strVal(r.get("variant"));
                    if (!fam.isEmpty() && !var.isEmpty()) {
                        fRules.add(new FamilyRule(fam, var, strVal(r.get("rendererRegex")), strList(r.get("socPrefixes"))));
                    }
                }
            }
        } else {
            fRules = DEFAULT_FAMILY_RULES;
        }
        return new DeviceRules(strVal(m.get("adrenoRegex")), strList(m.get("nonAdrenoKeywords")),
            aRules, sRules, uRules, fRules);
    }

    private static List<DriverAsset> parseAssetList(List<Object> raw, String defTag, String defDate) {
        if (raw == null) return Collections.emptyList();
        List<DriverAsset> out = new ArrayList<>();
        for (Object o : raw) {
            DriverAsset a = parseAssetMap(asMap(o), "", "", defTag, defDate, "", "");
            if (a != null) out.add(a);
        }
        return out;
    }

    private static DriverAsset parseAssetMap(Map<String, Object> m, String defVar, String defSlug,
                                             String defTag, String defDate, String defFlake, String defGl) {
        if (m == null) return null;
        String name = strVal(m.get("name"));
        String url = MirrorLogic.normalizeUrl(strVal(m.get("url")));
        if (name.isEmpty() || !url.startsWith("https://")) return null;
        String var = orDef(strVal(m.get("variant")), defVar);
        String slug = orDef(strVal(m.get("slug")), defSlug);
        String tag = orDef(strVal(m.get("tag")), defTag);
        String date = orDef(strVal(m.get("date")), defDate);
        String flake = orDef(strVal(m.get("flakeAttr")), defFlake);
        String gl = orDef(strVal(m.get("openglDriverAttr")), defGl);
        String sha = MirrorLogic.normalizeSha256Digest(strVal(m.get("sha256")));
        return new DriverAsset(var, slug, name, url, sha, longVal(m.get("size"), 0L), tag, date, flake, gl);
    }

    private static Object readJsonValue(JsonStream js, int depth) throws IOException {
        if (depth > 32) throw new IOException("JSON nesting too deep");
        int b = js.peekNonWs();
        if (b == '"') return js.readString();
        if (b == '{') {
            js.expect('{');
            Map<String, Object> map = new LinkedHashMap<>();
            while (!js.tryConsume('}')) {
                String k = js.readString();
                js.expect(':');
                map.put(k, readJsonValue(js, depth + 1));
                if (!js.tryConsume(',')) { js.expect('}'); break; }
            }
            return map;
        }
        if (b == '[') {
            js.expect('[');
            List<Object> list = new ArrayList<>();
            while (!js.tryConsume(']')) {
                list.add(readJsonValue(js, depth + 1));
                if (!js.tryConsume(',')) { js.expect(']'); break; }
            }
            return list;
        }
        if (b == 't' || b == 'f') return js.readBooleanOrSkip();
        if (b == '-' || (b >= '0' && b <= '9')) return js.readLongOrSkip();
        js.skipValue(depth);
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) { return o instanceof Map ? (Map<String, Object>) o : null; }
    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object o) { return o instanceof List ? (List<Object>) o : null; }
    private static String strVal(Object o) { return o instanceof String ? ((String) o).trim() : ""; }
    private static long longVal(Object o, long def) { return o instanceof Long ? (Long) o : def; }
    private static boolean boolVal(Object o) { return Boolean.TRUE.equals(o); }
    private static String orDef(String v, String def) { return !v.isEmpty() ? v : def; }
    private static String nn(String s) { return s != null ? s : ""; }
    private static <T> List<T> immList(List<T> l) {
        return l != null ? Collections.unmodifiableList(new ArrayList<>(l)) : Collections.emptyList();
    }

    private static List<String> strList(Object o) {
        List<Object> raw = asList(o);
        if (raw == null) return Collections.emptyList();
        List<String> out = new ArrayList<>(raw.size());
        for (Object item : raw) { String s = strVal(item); if (!s.isEmpty()) out.add(s); }
        return out;
    }

    /* ======================== 4. JSON-DRIVEN DEVICE RECOMMENDATION & FALLBACK ======================== */

    public enum DeviceSupport { SUPPORTED, UNSUPPORTED_KNOWN, UNKNOWN }

    public static final class DeviceRecommendation {
        public final DeviceSupport status;
        public final String family;
        public final String variant;
        public final String unsupportedId;
        public final String unsupportedReason;

        public DeviceRecommendation(DeviceSupport status, String family, String variant,
                                    String unsupportedId, String unsupportedReason) {
            this.status = status != null ? status : DeviceSupport.UNKNOWN;
            this.family = nn(family);
            this.variant = nn(variant);
            this.unsupportedId = nn(unsupportedId);
            this.unsupportedReason = nn(unsupportedReason);
        }

        public boolean isSupported() {
            return status == DeviceSupport.SUPPORTED && !variant.isEmpty();
        }

        public boolean isUnsupportedKnown() {
            return status == DeviceSupport.UNSUPPORTED_KNOWN;
        }

        public static DeviceRecommendation unknown() {
            return new DeviceRecommendation(DeviceSupport.UNKNOWN, "", "", "", "");
        }

        public static DeviceRecommendation supported(String family, String variant) {
            return new DeviceRecommendation(DeviceSupport.SUPPORTED, family, variant, "", "");
        }

        public static DeviceRecommendation unsupported(String id, String reason) {
            return new DeviceRecommendation(DeviceSupport.UNSUPPORTED_KNOWN, "", "", id, reason);
        }
    }

    private static final String DEFAULT_ADRENO_REGEX = "adreno[^0-9]*([6-9][0-9]{2})";
    private static final List<UnsupportedRule> DEFAULT_UNSUPPORTED_RULES = Collections.unmodifiableList(Arrays.asList(
        new UnsupportedRule(
            "mali-v15",
            "(?:mali|immortalis)[^a-z0-9]*g2(?:[^0-9]|$)",
            Arrays.asList("XRING O3", "XRINGO3"),
            "Mali-G2 (Arch v15) is not yet supported by PanVK (v6–v14 only); avoid installing PanVK to prevent black screens or crashes.",
            "Mali-G2（Arch v15，如玄戒 O3）暂未被 PanVK 支持（当前仅支持 v6–v14），请勿安装 PanVK 以免黑屏或闪退。"),
        new UnsupportedRule(
            "mali-legacy",
            "mali[^a-z0-9]*(?:t[678][0-9]{2}|[234][057]0)(?:[^0-9]|$)",
            Collections.emptyList(),
            "Legacy Mali Utgard/Midgard GPUs (pre-Bifrost) have no PanVK Vulkan driver.",
            "早期 Mali Utgard / Midgard GPU（Bifrost 之前架构）不支持 PanVK 驱动。"),
        new UnsupportedRule(
            "powervr",
            "(?:powervr|img\\s*(?:dxt|bxm|bxs|cxt|ge|gm|rogue))",
            Arrays.asList("TENSOR G5", "MT6855"),
            "PowerVR GPUs (e.g. Pixel 10 Tensor G5) have no open-source Linux direct-passthrough Vulkan driver yet; use wl_shm software rendering.",
            "PowerVR GPU（如 Pixel 10 Tensor G5）目前尚无开源 Linux 直通 Vulkan 驱动，当前将使用 wl_shm 软件呈现。"),
        new UnsupportedRule(
            "xclipse",
            "xclipse",
            Arrays.asList("S5E9925", "S5E9945", "S5E9955", "S5E8845", "S5E8855"),
            "Samsung Xclipse (RDNA) is not yet supported for direct passthrough; use wl_shm for now.",
            "三星 Xclipse（RDNA）暂不支持直通加速，当前请使用 wl_shm。"),
        new UnsupportedRule(
            "maleoon",
            "maleoon",
            Arrays.asList("KIRIN9000S", "KIRIN9010", "KIRIN9020"),
            "Huawei Maleoon GPUs have no open-source Vulkan passthrough driver; use wl_shm software rendering.",
            "华为 Maleoon GPU 尚无开源 Vulkan 直通驱动，当前将使用 wl_shm 软件呈现。"),
        new UnsupportedRule(
            "adreno-legacy",
            "adreno[^0-9]*([1-5][0-9]{2})",
            Collections.emptyList(),
            "Adreno 5xx and earlier GPUs are not supported by Turnip (Adreno 6xx+ required).",
            "Adreno 5xx 及更早 GPU 不受 Turnip 支持（需 Adreno 6xx 及以上）。"),
        new UnsupportedRule(
            "software",
            "(?:swiftshader|llvmpipe|softpipe|vivante)",
            Collections.emptyList(),
            "Software or unsupported GPU detected; hardware Vulkan passthrough is unavailable.",
            "检测到软件渲染器或不支持的 GPU，无法启用硬件 Vulkan 直通。")
    ));
    private static final List<FamilyRule> DEFAULT_FAMILY_RULES = Collections.unmodifiableList(Collections.singletonList(
        new FamilyRule(
            FAMILY_PANVK,
            "PanVK-Universal",
            "(?:mali|immortalis)[^a-z0-9]*(?:g1[\\s-]*(?:ultra|premium|pro)|g[35679][0-9]{1,2})(?:[^0-9]|$)",
            Arrays.asList(
                "MT6993", "MT6991", "MT6989", "MT6985", "MT6983",
                "MT6899", "MT6897", "MT6895", "MT6893", "MT6886", "MT6878", "MT6877",
                "XRING O1", "XRINGO1",
                "GS101", "GS201", "TENSOR G1", "TENSOR G2", "TENSOR G3", "TENSOR G4",
                "S5E9840", "S5E9830", "S5E8835", "S5E8825"))
    ));
    private static final DeviceRules DEFAULT_DEVICE_RULES = new DeviceRules(
        DEFAULT_ADRENO_REGEX,
        Arrays.asList("mali", "immortalis", "xclipse", "powervr", "maleoon", "vivante", "swiftshader"),
        Arrays.asList(
            new AdrenoRule(Collections.singletonList(740), -1, -1, true, true, "8G2-OneUI"),
            new AdrenoRule(Collections.emptyList(), 800, 999, false, false, "A8xx"),
            new AdrenoRule(Arrays.asList(710, 720, 722), -1, -1, false, false, "710-720-Test"),
            new AdrenoRule(Collections.emptyList(), 600, 799, false, false, "Standard")
        ),
        Arrays.asList(
            new SocRule(Arrays.asList("SM8550", "QCS8550", "QCM8550"), true, true, "8G2-OneUI"),
            new SocRule(Arrays.asList("SM8750", "SM8735", "SM8850", "SM8845", "QCS8750"), false, false, "A8xx"),
            new SocRule(Arrays.asList("SM6450", "SM7435", "SM7550", "SM7635", "SM7750"), false, false, "710-720-Test"),
            new SocRule(Arrays.asList(
                "SM8650", "SM8635", "SM8550", "SM8475", "SM8450", "SM8350", "SM8250", "SM8150",
                "SM7675", "SM7475", "SM7450", "SM7325", "SM7250", "SM7150", "SM7125", "QCS8550", "QCM8550"),
                false, false, "Standard")
        ),
        DEFAULT_UNSUPPORTED_RULES,
        DEFAULT_FAMILY_RULES
    );

    private static boolean socMatchesPrefix(String socUpper, String socCompact, List<String> prefixes) {
        if (prefixes == null || prefixes.isEmpty()) return false;
        for (String p : prefixes) {
            if (p == null || p.isEmpty()) continue;
            if (socUpper.startsWith(p) || socCompact.startsWith(p.replace(" ", ""))) return true;
        }
        return false;
    }

    /**
     * Unified multi-vendor GPU recommendation engine.
     * Strict evaluation order: unsupportedRules (highest priority) -> Adreno/Turnip -> familyRules (PanVK).
     * When {@code gpuRenderer} is non-empty, {@code GL_RENDERER} is authoritative and never falls back to SoC prefixes.
     */
    public static DeviceRecommendation recommendDevice(DeviceRules rules, boolean isArm64, String gpuRenderer,
                                                       String socModel, String manufacturer, String brand,
                                                       boolean isOneUi, boolean preferChinese) {
        if (!isArm64) return DeviceRecommendation.unknown();
        DeviceRules eff = rules != null ? rules : DEFAULT_DEVICE_RULES;
        boolean isSamsung = containsIgnoreCase(manufacturer, "samsung") || containsIgnoreCase(brand, "samsung");
        String gpu = gpuRenderer != null ? gpuRenderer.trim() : "";

        if (!gpu.isEmpty()) {
            /* Step 2a: explicit unsupported GPUs (e.g. Mali-G2-Ultra v15, legacy Mali, PowerVR, Xclipse, Maleoon) */
            for (UnsupportedRule u : eff.unsupportedRules) {
                if (u.compiledPattern != null && u.compiledPattern.matcher(gpu).find()) {
                    return DeviceRecommendation.unsupported(u.id, u.localizedReason(preferChinese));
                }
            }
            /* Step 2b: Adreno -> Turnip */
            Matcher am = eff.compiledAdrenoPattern.matcher(gpu);
            if (am.find() && am.groupCount() >= 1) {
                int adrenoNum = -1;
                try { adrenoNum = Integer.parseInt(am.group(1)); } catch (NumberFormatException ignored) {}
                if (adrenoNum >= 0) {
                    for (AdrenoRule r : eff.adrenoRules) {
                        if ((r.requireSamsung && !isSamsung) || (r.requireOneUi && !isOneUi)) continue;
                        boolean match = !r.adrenoNumbers.isEmpty()
                            ? r.adrenoNumbers.contains(adrenoNum)
                            : ((r.minAdreno >= 0 || r.maxAdreno >= 0)
                                && (r.minAdreno < 0 || adrenoNum >= r.minAdreno)
                                && (r.maxAdreno < 0 || adrenoNum <= r.maxAdreno));
                        if (match && !r.variant.isEmpty()) {
                            return DeviceRecommendation.supported(FAMILY_TURNIP, r.variant);
                        }
                    }
                    return DeviceRecommendation.unknown();
                }
            }
            /* Step 2c: Non-Adreno supported families (PanVK for Mali/Immortalis v6-v14) */
            for (FamilyRule f : eff.familyRules) {
                if (f.compiledPattern != null && f.compiledPattern.matcher(gpu).find()
                        && !f.family.isEmpty() && !f.variant.isEmpty()) {
                    return DeviceRecommendation.supported(f.family, f.variant);
                }
            }
            /* Step 2d: Explicit non-empty unknown renderer never falls back to SoC rules */
            return DeviceRecommendation.unsupported("unknown", "");
        }

        /* Step 3: Synchronous pre-EGL phase (gpuRenderer empty) -> SoC prefix matching */
        String soc = socModel != null ? socModel.trim() : "";
        if (!soc.isEmpty()) {
            String socUpper = soc.toUpperCase(Locale.US);
            String socCompact = socUpper.replace(" ", "");
            for (UnsupportedRule u : eff.unsupportedRules) {
                if (socMatchesPrefix(socUpper, socCompact, u.socPrefixes)) {
                    return DeviceRecommendation.unsupported(u.id, u.localizedReason(preferChinese));
                }
            }
            for (SocRule r : eff.socRules) {
                if ((r.requireSamsung && !isSamsung) || (r.requireOneUi && !isOneUi)) continue;
                if (socMatchesPrefix(socUpper, socCompact, r.prefixes) && !r.variant.isEmpty()) {
                    return DeviceRecommendation.supported(FAMILY_TURNIP, r.variant);
                }
            }
            for (FamilyRule f : eff.familyRules) {
                if (socMatchesPrefix(socUpper, socCompact, f.socPrefixes)
                        && !f.family.isEmpty() && !f.variant.isEmpty()) {
                    return DeviceRecommendation.supported(f.family, f.variant);
                }
            }
        }
        return DeviceRecommendation.unknown();
    }

    static String recommendTurnipVariant(String gpuRenderer, String socModel) {
        return recommendTurnipVariant(null, gpuRenderer, socModel, "", "", false);
    }

    static String recommendTurnipVariant(String gpuRenderer, String socModel,
                                         String manufacturer, String brand, boolean isOneUi) {
        return recommendTurnipVariant(null, gpuRenderer, socModel, manufacturer, brand, isOneUi);
    }

    static String recommendTurnipVariant(DeviceRules rules, String gpuRenderer, String socModel,
                                         String manufacturer, String brand, boolean isOneUi) {
        DeviceRecommendation rec = recommendDevice(rules, true, gpuRenderer, socModel,
            manufacturer, brand, isOneUi, false);
        return (rec.isSupported() && FAMILY_TURNIP.equals(rec.family)) ? rec.variant : "";
    }

    static boolean isDetectedNonAdrenoGpu(boolean isArm64, String gpuRenderer, String recommendedVariant) {
        return isDetectedNonAdrenoGpu(null, isArm64, gpuRenderer, recommendedVariant);
    }

    static boolean isDetectedNonAdrenoGpu(DeviceRules rules, boolean isArm64,
                                          String gpuRenderer, String recommendedVariant) {
        if (!isArm64 || (recommendedVariant != null && !recommendedVariant.trim().isEmpty())
                || gpuRenderer == null || gpuRenderer.trim().isEmpty()) {
            return false;
        }
        String gl = gpuRenderer.toLowerCase(Locale.US);
        DeviceRules eff = rules != null ? rules : DEFAULT_DEVICE_RULES;
        for (String kw : eff.nonAdrenoKeywords) if (gl.contains(kw)) return true;
        return !gl.contains("adreno");
    }

    static List<String> variantFallbackOrder(DriverFamily family, String recommended) {
        if (recommended == null || recommended.trim().isEmpty()) return Collections.emptyList();
        String rec = recommended.trim();
        if (family != null) {
            VariantInfo vi = family.findVariant(rec);
            if (vi != null && !vi.fallbackOrder.isEmpty()) return vi.fallbackOrder;
            if (FAMILY_PANVK.equals(family.id)) return Collections.singletonList(rec);
        }
        if ("PanVK-Universal".equals(rec)) return Collections.singletonList(rec);
        if ("8G2-OneUI".equals(rec)) return Collections.unmodifiableList(Arrays.asList("8G2-OneUI", "Standard", "Banners-AIO"));
        if ("710-720-Test".equals(rec)) return Collections.unmodifiableList(Arrays.asList("710-720-Test", "Standard"));
        if ("A8xx".equals(rec)) return Collections.unmodifiableList(Arrays.asList("A8xx", "Banners-AIO"));
        if ("Standard".equals(rec)) return Collections.unmodifiableList(Arrays.asList("Standard", "Banners-AIO"));
        Set<String> out = new LinkedHashSet<>(Arrays.asList(rec, "Standard", "Banners-AIO"));
        return Collections.unmodifiableList(new ArrayList<>(out));
    }

    static List<String> variantFallbackOrder(DriverCatalog catalog, String recommended) {
        return variantFallbackOrder(catalog != null ? catalog.family(FAMILY_TURNIP) : null, recommended);
    }

    static String pickDefaultVariant(DriverFamily family, String installedVariant,
                                     String recommendedVariant, List<String> availableVariants) {
        if (availableVariants == null || availableVariants.isEmpty()) return "";
        if (installedVariant != null && !installedVariant.isEmpty() && availableVariants.contains(installedVariant)) {
            return installedVariant;
        }
        for (String cand : variantFallbackOrder(family, recommendedVariant)) {
            if (availableVariants.contains(cand)) return cand;
        }
        return "";
    }

    static String pickDefaultVariant(DriverCatalog catalog, String installedVariant,
                                     String recommendedVariant, List<String> availableVariants) {
        return pickDefaultVariant(catalog != null ? catalog.family(FAMILY_TURNIP) : null,
            installedVariant, recommendedVariant, availableVariants);
    }

    /**
     * Orders Guest Flake variants for display without mutating {@code variants}:
     * pins {@code recommendedVariant} first when non-empty and present (falling back to
     * {@code installedVariant} only when no recommended variant matched), keeping original
     * relative order for all remaining entries.
     */
    static List<VariantRelease> orderGuestVariants(List<VariantRelease> variants,
                                                   String recommendedVariant,
                                                   String installedVariant) {
        if (variants == null || variants.isEmpty()) return Collections.emptyList();
        String rec = nn(recommendedVariant).trim();
        String inst = nn(installedVariant).trim();
        int pinIdx = -1;
        if (!rec.isEmpty()) {
            for (int i = 0; i < variants.size(); i++) {
                VariantRelease vr = variants.get(i);
                if (vr != null && rec.equalsIgnoreCase(vr.variant)) {
                    pinIdx = i;
                    break;
                }
            }
        }
        if (pinIdx < 0 && !inst.isEmpty()) {
            for (int i = 0; i < variants.size(); i++) {
                VariantRelease vr = variants.get(i);
                if (vr != null && inst.equalsIgnoreCase(vr.variant)) {
                    pinIdx = i;
                    break;
                }
            }
        }
        List<VariantRelease> out = new ArrayList<>(variants.size());
        if (pinIdx >= 0) out.add(variants.get(pinIdx));
        for (int i = 0; i < variants.size(); i++) {
            if (i == pinIdx) continue;
            VariantRelease vr = variants.get(i);
            if (vr != null) out.add(vr);
        }
        return Collections.unmodifiableList(out);
    }

    /* ======================== 4b. HOST / GUEST / RECOMMENDED VARIANT MISMATCH ======================== */

    public enum VariantMismatchKind {
        NONE,
        HOST_GUEST_MISMATCH,
        GUEST_NOT_RECOMMENDED,
        HOST_NOT_RECOMMENDED,
        BOTH_NOT_RECOMMENDED,
        HOST_GUEST_AND_RECOMMENDED_MISMATCH
    }

    public static final class VariantMismatch {
        public static final VariantMismatch NONE = new VariantMismatch(
            VariantMismatchKind.NONE, false, false, false, "", "", "", "", "", "");

        public final VariantMismatchKind kind;
        public final boolean hostGuestMismatch;
        public final boolean hostNotRecommended;
        public final boolean guestNotRecommended;
        public final String recommendedFamily;
        public final String recommendedVariant;
        public final String hostFamily;
        public final String hostVariant;
        public final String guestFamily;
        public final String guestVariant;

        public VariantMismatch(VariantMismatchKind kind,
                               boolean hostGuestMismatch,
                               boolean hostNotRecommended,
                               boolean guestNotRecommended,
                               String recommendedFamily,
                               String recommendedVariant,
                               String hostFamily,
                               String hostVariant,
                               String guestFamily,
                               String guestVariant) {
            this.kind = kind != null ? kind : VariantMismatchKind.NONE;
            this.hostGuestMismatch = hostGuestMismatch;
            this.hostNotRecommended = hostNotRecommended;
            this.guestNotRecommended = guestNotRecommended;
            this.recommendedFamily = nn(recommendedFamily);
            this.recommendedVariant = nn(recommendedVariant);
            this.hostFamily = nn(hostFamily);
            this.hostVariant = nn(hostVariant);
            this.guestFamily = nn(guestFamily);
            this.guestVariant = nn(guestVariant);
        }

        public boolean hasMismatch() {
            return kind != VariantMismatchKind.NONE;
        }

        public boolean sameAs(VariantMismatch o) {
            if (this == o) return true;
            if (o == null) return false;
            return kind == o.kind
                && hostGuestMismatch == o.hostGuestMismatch
                && hostNotRecommended == o.hostNotRecommended
                && guestNotRecommended == o.guestNotRecommended
                && recommendedFamily.equals(o.recommendedFamily)
                && recommendedVariant.equals(o.recommendedVariant)
                && hostFamily.equals(o.hostFamily)
                && hostVariant.equals(o.hostVariant)
                && guestFamily.equals(o.guestFamily)
                && guestVariant.equals(o.guestVariant);
        }
    }

    /**
     * Evaluates installed Host and Guest driver variants against each other (within the same family)
     * and against the device's recommended variant (when {@code rec.isSupported()}).
     * Empty variants (custom local host imports, unset/stock-Mesa guest, custom VK_DRIVER_FILES)
     * and unsupported/unknown recommendations never trigger false positives.
     */
    public static VariantMismatch evaluateVariantMismatch(DeviceRecommendation rec,
                                                          String hostFamily, String hostVariant,
                                                          String guestFamily, String guestVariant) {
        boolean hasRec = rec != null && rec.isSupported()
            && !rec.family.trim().isEmpty() && !rec.variant.trim().isEmpty();
        String recFam = hasRec ? rec.family.trim().toLowerCase(Locale.US) : "";
        String recVar = hasRec ? rec.variant.trim() : "";

        String hFam = nn(hostFamily).trim().toLowerCase(Locale.US);
        String hVar = nn(hostVariant).trim();
        String gFam = nn(guestFamily).trim().toLowerCase(Locale.US);
        String gVar = nn(guestVariant).trim();

        boolean hasHost = !hFam.isEmpty() && !hVar.isEmpty();
        boolean hasGuest = !gFam.isEmpty() && !gVar.isEmpty();

        boolean hostGuestMismatch = hasHost && hasGuest && hFam.equals(gFam) && !hVar.equalsIgnoreCase(gVar);
        boolean hostNotRec = hasRec && hasHost && recFam.equals(hFam) && !recVar.equalsIgnoreCase(hVar);
        boolean guestNotRec = hasRec && hasGuest && recFam.equals(gFam) && !recVar.equalsIgnoreCase(gVar);

        return buildVariantMismatch(hostGuestMismatch, hostNotRec, guestNotRec,
            recFam, recVar, hasHost ? hFam : "", hasHost ? hVar : "",
            hasGuest ? gFam : "", hasGuest ? gVar : "");
    }

    /**
     * Evaluates a single-side install candidate (Host or Guest) against both the device's recommended
     * variant (same family) and the already-installed counterpart (Host when installing Guest, or Guest
     * when installing Host).
     */
    public static VariantMismatch evaluateInstallVariantWarning(DeviceRecommendation rec,
                                                                boolean isHost,
                                                                String famId,
                                                                String chosenVariant,
                                                                String counterpartFamily,
                                                                String counterpartVariant) {
        String fam = nn(famId).trim().toLowerCase(Locale.US);
        String chosen = nn(chosenVariant).trim();
        if (fam.isEmpty() || chosen.isEmpty()) return VariantMismatch.NONE;

        boolean hasRec = rec != null && rec.isSupported()
            && !rec.family.trim().isEmpty() && !rec.variant.trim().isEmpty();
        String recFam = hasRec ? rec.family.trim().toLowerCase(Locale.US) : "";
        String recVar = hasRec ? rec.variant.trim() : "";

        String cpFam = nn(counterpartFamily).trim().toLowerCase(Locale.US);
        String cpVar = nn(counterpartVariant).trim();
        boolean hasCp = !cpFam.isEmpty() && !cpVar.isEmpty();

        boolean chosenNotRec = hasRec && recFam.equals(fam) && !recVar.equalsIgnoreCase(chosen);
        boolean hostGuestMismatch = hasCp && cpFam.equals(fam) && !cpVar.equalsIgnoreCase(chosen);

        String hFam = isHost ? fam : (hasCp ? cpFam : "");
        String hVar = isHost ? chosen : (hasCp ? cpVar : "");
        String gFam = isHost ? (hasCp ? cpFam : "") : fam;
        String gVar = isHost ? (hasCp ? cpVar : "") : chosen;

        return buildVariantMismatch(hostGuestMismatch,
            isHost && chosenNotRec, !isHost && chosenNotRec,
            recFam, recVar, hFam, hVar, gFam, gVar);
    }

    private static VariantMismatch buildVariantMismatch(boolean hostGuestMismatch,
                                                        boolean hostNotRec,
                                                        boolean guestNotRec,
                                                        String recFam, String recVar,
                                                        String hFam, String hVar,
                                                        String gFam, String gVar) {
        if (!hostGuestMismatch && !hostNotRec && !guestNotRec) return VariantMismatch.NONE;
        VariantMismatchKind kind;
        if (hostGuestMismatch && (hostNotRec || guestNotRec)) {
            kind = VariantMismatchKind.HOST_GUEST_AND_RECOMMENDED_MISMATCH;
        } else if (hostGuestMismatch) {
            kind = VariantMismatchKind.HOST_GUEST_MISMATCH;
        } else if (hostNotRec && guestNotRec) {
            kind = VariantMismatchKind.BOTH_NOT_RECOMMENDED;
        } else if (guestNotRec) {
            kind = VariantMismatchKind.GUEST_NOT_RECOMMENDED;
        } else {
            kind = VariantMismatchKind.HOST_NOT_RECOMMENDED;
        }
        return new VariantMismatch(kind, hostGuestMismatch, hostNotRec, guestNotRec,
            recFam, recVar, hFam, hVar, gFam, gVar);
    }

    /** Formats a localized user-facing banner summary for an installed-state {@link VariantMismatch}. */
    public static String formatMismatchSummary(VariantMismatch m) {
        if (m == null || !m.hasMismatch()) return "";
        switch (m.kind) {
            case HOST_GUEST_AND_RECOMMENDED_MISMATCH:
                if (m.guestNotRecommended && !m.hostNotRecommended) {
                    return I18n.t(S.turnip_variant_mismatch_guest_vs_host_rec, m.hostVariant, m.guestVariant);
                }
                if (m.hostNotRecommended && !m.guestNotRecommended) {
                    return I18n.t(S.turnip_variant_mismatch_host_vs_guest_rec, m.guestVariant, m.hostVariant);
                }
                return I18n.t(S.turnip_variant_mismatch_host_guest_rec,
                    m.hostVariant, m.guestVariant, m.recommendedVariant);
            case HOST_GUEST_MISMATCH:
                return I18n.t(S.turnip_variant_mismatch_host_guest, m.hostVariant, m.guestVariant);
            case BOTH_NOT_RECOMMENDED:
                return I18n.t(S.turnip_variant_mismatch_both_not_rec, m.guestVariant, m.recommendedVariant);
            case GUEST_NOT_RECOMMENDED:
                return I18n.t(S.turnip_variant_mismatch_guest_not_rec, m.guestVariant, m.recommendedVariant);
            case HOST_NOT_RECOMMENDED:
                return I18n.t(S.turnip_variant_mismatch_host_not_rec, m.hostVariant, m.recommendedVariant);
            case NONE:
            default:
                return "";
        }
    }

    /** Formats a localized install-confirmation warning for a candidate Host or Guest variant. */
    public static String formatInstallVariantWarning(VariantMismatch m, boolean isHost) {
        if (m == null || !m.hasMismatch()) return "";
        String chosen = isHost ? m.hostVariant : m.guestVariant;
        String cpVar = isHost ? m.guestVariant : m.hostVariant;
        boolean chosenNotRec = isHost ? m.hostNotRecommended : m.guestNotRecommended;
        String cpSide = I18n.t(isHost ? S.turnip_side_guest_short : S.turnip_side_host_short);
        if (chosenNotRec && m.hostGuestMismatch) {
            if (!m.recommendedVariant.isEmpty() && m.recommendedVariant.equalsIgnoreCase(cpVar)) {
                return I18n.t(S.turnip_variant_warn_install_both_same, chosen, cpSide, cpVar);
            }
            return I18n.t(S.turnip_variant_warn_install_both, chosen, m.recommendedVariant, cpSide, cpVar);
        }
        if (chosenNotRec) {
            return I18n.t(S.turnip_variant_warn_install_not_rec, chosen, m.recommendedVariant);
        }
        if (m.hostGuestMismatch) {
            return I18n.t(S.turnip_variant_warn_install_counterpart, chosen, cpSide, cpVar);
        }
        return "";
    }

    /** Formats a concise locale-independent diagnostic token string for reports/logs. */
    public static String formatMismatchDiagnostic(VariantMismatch m) {
        if (m == null || !m.hasMismatch()) return "";
        StringBuilder sb = new StringBuilder(m.kind.name()).append(" (");
        boolean first = true;
        if (!m.hostVariant.isEmpty()) {
            sb.append("host=").append(m.hostVariant);
            first = false;
        }
        if (!m.guestVariant.isEmpty()) {
            if (!first) sb.append(", ");
            sb.append("guest=").append(m.guestVariant);
            first = false;
        }
        if (!m.recommendedVariant.isEmpty()) {
            if (!first) sb.append(", ");
            sb.append("rec=").append(m.recommendedVariant);
        }
        return sb.append(')').toString();
    }

    private static boolean containsIgnoreCase(String haystack, String needle) {
        return haystack != null && haystack.toLowerCase(Locale.US).contains(needle.toLowerCase(Locale.US));
    }

    /* ======================== 5. GUEST FLAKE COMMANDS & GC-ROOT PARSING ======================== */

    private static final Pattern VALID_OPENGL_DRIVER_ATTR = Pattern.compile("^opengl-driver-(?:turnip|panvk)-[a-z0-9-]+$");
    private static final Pattern VALID_DRIVER_FLAKE_ATTR = Pattern.compile("^(?:turnip|panvk)-[a-z0-9-]+$");
    private static final Pattern SPLIT_VERSION_TAG = Pattern.compile("-(panvk-|v[0-9]|\\d+\\.\\d+|\\d{4}-\\d{2}-\\d{2}|\\d{8})");
    private static final List<String> KNOWN_SLUGS_LONGEST_FIRST = Arrays.asList(
        "710-720-test", "banners-aio", "8g2-oneui", "universal", "standard", "a8xx");

    public static boolean isValidOpenGlDriverAttr(String attr) {
        return attr != null && attr.length() <= 64 && VALID_OPENGL_DRIVER_ATTR.matcher(attr).matches();
    }

    public static boolean isValidDriverFlakeAttr(String attr) {
        return attr != null && attr.length() <= 64 && VALID_DRIVER_FLAKE_ATTR.matcher(attr).matches();
    }

    public static String buildFlakeOpenGlDriverInstallCmd(String safeId, String flakeRef, String openglDriverAttr) {
        return buildFlakeOpenGlDriverInstallCmd(safeId, flakeRef, openglDriverAttr, false);
    }

    public static String buildFlakeOpenGlDriverInstallCmd(String safeId, String flakeRef, String openglDriverAttr,
                                                          boolean forceRelaxTimeouts) {
        if (safeId == null || safeId.trim().isEmpty()) throw new IllegalArgumentException("invalid safeId");
        String cleanRef = NixCommonLogic.normalizeFlakeUrl(flakeRef);
        if (cleanRef.isEmpty()) throw new IllegalArgumentException("invalid flakeRef");
        if (!isValidOpenGlDriverAttr(openglDriverAttr)) {
            throw new IllegalArgumentException("invalid openglDriverAttr: " + openglDriverAttr);
        }
        return buildOpenGlDriverGcCmd(safeId, GuestConfigLogic.shQuote(cleanRef + "#" + openglDriverAttr), forceRelaxTimeouts);
    }

    public static String buildResetOpenGlDriverToMesaCmd(String safeId) {
        return buildResetOpenGlDriverToMesaCmd(safeId, NixCommonLogic.ORONIX_PACKAGES_FLAKE_URL, false);
    }

    public static String buildResetOpenGlDriverToMesaCmd(String safeId, String flakeRef, boolean forceRelaxTimeouts) {
        if (safeId == null || safeId.trim().isEmpty()) throw new IllegalArgumentException("invalid safeId");
        String cleanRef = NixCommonLogic.normalizeFlakeUrl(flakeRef);
        if (cleanRef.isEmpty()) throw new IllegalArgumentException("invalid flakeRef");
        return buildOpenGlDriverGcCmd(safeId,
            GuestConfigLogic.shQuote(cleanRef + "#bases.desktop.opengl-driver"), forceRelaxTimeouts);
    }

    /**
     * Two-phase zero-compilation opengl-driver builder:
     * 1. Dry-run and verify every derivation to be built is a pure {@code buildEnv} / {@code builder.pl}
     *    (including {@code *-oronix-opengl-driver.drv} for Reset to Mesa), then pre-fetch all binary paths
     *    strictly with {@code --option max-jobs 0}.
     * 2. Assemble the {@code buildEnv} symlink tree with {@code --max-jobs 1 --offline} (never combining
     *    {@code --max-jobs 1} with {@code --option fallback true}) and atomically pin {@code $GC/opengl-driver}.
     */
    private static String buildOpenGlDriverGcCmd(String safeId, String buildTarget, boolean forceRelaxTimeouts) {
        String gcDir = GuestConfigLogic.shQuote(MirrorLogic.NIX_GCROOTS_ROOT + "/" + safeId);
        /* Always relax binary-cache timeouts even for prefetched path: targets: --dry-run and
         * nix-store -r still query remote substituters (e.g. honkai.cachix.org, cache.nixos.org). */
        String timeoutOpts = NixCommonLogic.relaxedFetchTimeoutOpts();
        return "set -eu\n"
            + "set -f\n"
            + NixCommonLogic.NIX_ENV_PREFIX + "\n"
            + "GC=" + gcDir + "\n"
            + "mkdir -p \"$GC\"\n"
            + "DRY=$(nix build --dry-run --no-link --option flake-registry ''"
            + " --option always-allow-substitutes true" + timeoutOpts + " " + buildTarget + " 2>&1)"
            + " || { rc=$?; printf '%s\\n' \"$DRY\" >&2; exit \"$rc\"; }\n"
            + "MODE=none\n"
            + "FETCH_LIST=\"\"\n"
            + "NL='\n'\n"
            + "OLD_IFS=$IFS\n"
            + "IFS=$NL\n"
            + "for LINE in $DRY; do\n"
            + "  IFS=$OLD_IFS\n"
            + "  case \"$LINE\" in\n"
            + "    \"this derivation will be built:\"|\"these \"*\" derivations will be built:\") MODE=build ;;\n"
            + "    \"this path will be fetched\"*|\"these \"*\" paths will be fetched\"*) MODE=fetch ;;\n"
            + "    \"  /nix/store/\"*)\n"
            + "      P=${LINE#  }\n"
            + "      BASE=${P#/nix/store/}\n"
            + "      case \"$BASE\" in */*|*\" \"*) echo \"invalid store path: $P\" >&2; exit 1 ;; esac\n"
            + "      if [ \"$MODE\" = build ]; then\n"
            + "        NAME=${BASE#*-}\n"
            + "        case \"$NAME\" in\n"
            + "          oronix-opengl-driver.drv|oronix-opengl-driver-turnip-*.drv|oronix-opengl-driver-panvk-*.drv|builder.pl.drv) ;;\n"
            + "          *) " + NixCommonLogic.dryDiagStderrSnippet()
            + "; echo \"refusing on-device compilation of $P (prebuilt cache miss; enable Honkai Cachix or check mirrors)\" >&2; exit 1 ;;\n"
            + "        esac\n"
            + "      elif [ \"$MODE\" = fetch ]; then\n"
            + "        FETCH_LIST=\"$FETCH_LIST$P$NL\"\n"
            + "      fi\n"
            + "      ;;\n"
            + "    *) MODE=none ;;\n"
            + "  esac\n"
            + "  IFS=$NL\n"
            + "done\n"
            + "IFS=$OLD_IFS\n"
            + "if [ -n \"$FETCH_LIST\" ]; then\n"
            + "  set --\n"
            + "  IFS=$NL\n"
            + "  for P in $FETCH_LIST; do\n"
            + "    [ -n \"$P\" ] && set -- \"$@\" \"$P\"\n"
            + "  done\n"
            + "  IFS=$OLD_IFS\n"
            + "  if [ \"$#\" -gt 0 ]; then\n"
            + "    nix-store -r --option max-jobs 0 --option always-allow-substitutes true"
            + timeoutOpts + " \"$@\" >/dev/null\n"
            + "  fi\n"
            + "fi\n"
            + "OUT=$(nix build --max-jobs 1 --offline --no-link --print-out-paths --option flake-registry '' " + buildTarget + ")\n"
            + "set -- $OUT\n"
            + "[ \"$#\" -eq 1 ] || { echo \"unexpected nix build outputs: $#\" >&2; exit 1; }\n"
            + "ln -sfn \"$1\" \"$GC/opengl-driver\"\n";
    }

    public static final class InstalledGuestInfo {
        public final String family;
        public final String slug, tag;
        public final boolean isFlakeTurnip;

        public InstalledGuestInfo(String slug, String tag, boolean isFlakeTurnip) {
            this(FAMILY_TURNIP, slug, tag, isFlakeTurnip);
        }

        public InstalledGuestInfo(String family, String slug, String tag, boolean isFlakeTurnip) {
            this.family = !nn(family).isEmpty() ? family.toLowerCase(Locale.US) : FAMILY_TURNIP;
            this.slug = nn(slug); this.tag = nn(tag); this.isFlakeTurnip = isFlakeTurnip;
        }

        public String familyPrefix() {
            return FAMILY_PANVK.equals(family) ? FAMILY_PANVK : FAMILY_TURNIP;
        }

        public String variantName(DriverCatalog catalog) {
            if (slug.isEmpty()) return "";
            if (catalog != null) {
                VariantInfo vi = catalog.findVariantAcrossFamilies(family, slug);
                if (vi != null && !vi.name.isEmpty()) return vi.name;
            }
            if (FAMILY_PANVK.equals(family) && "universal".equals(slug)) return "PanVK-Universal";
            if ("standard".equals(slug)) return "Standard";
            if ("a8xx".equals(slug)) return "A8xx";
            if ("banners-aio".equals(slug)) return "Banners-AIO";
            if ("8g2-oneui".equals(slug)) return "8G2-OneUI";
            if ("710-720-test".equals(slug)) return "710-720-Test";
            return slug;
        }

        public String displayName(DriverCatalog catalog) {
            String vName = variantName(catalog);
            if (!tag.isEmpty() && !vName.isEmpty()) return tag + " · " + vName;
            if (!vName.isEmpty()) return vName;
            return !tag.isEmpty() ? tag : familyShortName(family);
        }
    }

    static InstalledGuestInfo parseInstalledGuestTurnipFromStorePath(String storePath) {
        if (storePath == null || storePath.trim().isEmpty()) return null;
        String s = storePath.trim();
        if (!s.startsWith("/nix/store/")) return null;
        int afterStore = "/nix/store/".length();
        int nextSlash = s.indexOf('/', afterStore);
        String entry = nextSlash > afterStore ? s.substring(afterStore, nextSlash) : s.substring(afterStore);

        int panvkFlakeIdx = entry.indexOf(MirrorLogic.EXTERNAL_PANVK_GL_TOKEN);
        if (panvkFlakeIdx >= 0) {
            String rest = entry.substring(panvkFlakeIdx + MirrorLogic.EXTERNAL_PANVK_GL_TOKEN.length());
            if (rest.isEmpty()) return null;
            String[] split = splitSlugAndTag(rest);
            return new InstalledGuestInfo(FAMILY_PANVK, split[0], split[1], true);
        }
        int turnipFlakeIdx = entry.indexOf(MirrorLogic.EXTERNAL_TURNIP_GL_TOKEN);
        if (turnipFlakeIdx >= 0) {
            String rest = entry.substring(turnipFlakeIdx + MirrorLogic.EXTERNAL_TURNIP_GL_TOKEN.length());
            if (rest.isEmpty()) return null;
            String[] split = splitSlugAndTag(rest);
            return new InstalledGuestInfo(FAMILY_TURNIP, split[0], split[1], true);
        }
        int legacyPanvkIdx = entry.indexOf(ORONIX_PANVK_STORE_TOKEN);
        if (legacyPanvkIdx >= 0) {
            String rest = entry.substring(legacyPanvkIdx + ORONIX_PANVK_STORE_TOKEN.length());
            if (rest.isEmpty()) return null;
            if ("local".equals(rest)) return new InstalledGuestInfo(FAMILY_PANVK, "", "local", false);
            String[] split = splitSlugAndTag(rest);
            return new InstalledGuestInfo(FAMILY_PANVK, split[0], split[1], false);
        }
        int legacyIdx = entry.indexOf(ORONIX_TURNIP_STORE_TOKEN);
        if (legacyIdx >= 0) {
            String rest = entry.substring(legacyIdx + ORONIX_TURNIP_STORE_TOKEN.length());
            if (rest.isEmpty()) return null;
            if ("local".equals(rest)) return new InstalledGuestInfo(FAMILY_TURNIP, "", "local", false);
            String[] split = splitSlugAndTag(rest);
            return new InstalledGuestInfo(FAMILY_TURNIP, split[0], split[1], false);
        }
        return null;
    }

    private static String[] splitSlugAndTag(String rest) {
        for (String known : KNOWN_SLUGS_LONGEST_FIRST) {
            if (rest.equals(known)) return new String[]{ known, "" };
            if (rest.startsWith(known + "-") && rest.length() > known.length() + 1) {
                return new String[]{ known, rest.substring(known.length() + 1) };
            }
        }
        Matcher m = SPLIT_VERSION_TAG.matcher(rest);
        if (m.find() && m.start() > 0) {
            return new String[]{ rest.substring(0, m.start()), rest.substring(m.start() + 1) };
        }
        int lastDash = rest.lastIndexOf('-');
        if (lastDash > 0 && lastDash + 1 < rest.length()) {
            return new String[]{ rest.substring(0, lastDash), rest.substring(lastDash + 1) };
        }
        return new String[]{ rest, "" };
    }

    /* ======================== 6. ONE-TAP GPU SETUP & MULTI-INSTANCE SYNC PLANNER ======================== */

    public enum OneTapActionType {
        UP_TO_DATE,
        INSTALL_RECOMMENDED,
        SYNC_AND_UPDATE,
        UNSUPPORTED_DEVICE,
        HOST_DISABLED,
        NO_CATALOG
    }

    public static final class InstanceGpuCandidate {
        public final String instanceId;
        public final String instanceName;
        public final boolean isNix;
        public final String baseProfile;
        public final boolean hasCustomVkIcd;
        public final boolean isRunning;
        public final InstalledGuestInfo installedGuest;

        public InstanceGpuCandidate(String instanceId,
                                    String instanceName,
                                    boolean isNix,
                                    String baseProfile,
                                    boolean hasCustomVkIcd,
                                    boolean isRunning,
                                    InstalledGuestInfo installedGuest) {
            this.instanceId = nn(instanceId);
            this.instanceName = nn(instanceName);
            this.isNix = isNix;
            this.baseProfile = nn(baseProfile);
            this.hasCustomVkIcd = hasCustomVkIcd;
            this.isRunning = isRunning;
            this.installedGuest = installedGuest;
        }
    }

    public static final class InstanceGpuPlanItem {
        public final String instanceId;
        public final String instanceName;
        public final boolean defaultSelected;
        public final boolean needsAction;
        public final boolean isUpdate;
        public final boolean isRunning;
        public final String currentSummary;
        public final String targetTag;
        public final String targetAttr;
        public final String skipReason;

        public InstanceGpuPlanItem(String instanceId,
                                   String instanceName,
                                   boolean defaultSelected,
                                   boolean needsAction,
                                   boolean isUpdate,
                                   boolean isRunning,
                                   String currentSummary,
                                   String targetTag,
                                   String targetAttr,
                                   String skipReason) {
            this.instanceId = nn(instanceId);
            this.instanceName = nn(instanceName);
            this.defaultSelected = defaultSelected;
            this.needsAction = needsAction;
            this.isUpdate = isUpdate;
            this.isRunning = isRunning;
            this.currentSummary = nn(currentSummary);
            this.targetTag = nn(targetTag);
            this.targetAttr = nn(targetAttr);
            this.skipReason = nn(skipReason);
        }
    }

    public static final class OneTapGpuPlan {
        public final OneTapActionType actionType;
        public final String familyId;
        public final String familyDisplayName;
        public final String targetVariant;
        public final DriverAsset targetHostAsset;
        public final VariantRelease targetGuestRelease;
        public final boolean needsHostAction;
        public final boolean hostActionIsUpdate;
        public final boolean hostAlreadySysVk;
        public final List<InstanceGpuPlanItem> instanceItems;
        public final int defaultSelectedInstanceCount;
        public final int runningSelectedInstanceCount;
        public final boolean hasAnyUpdate;
        public final boolean hasAnyMissing;

        public OneTapGpuPlan(OneTapActionType actionType,
                             String familyId,
                             String familyDisplayName,
                             String targetVariant,
                             DriverAsset targetHostAsset,
                             VariantRelease targetGuestRelease,
                             boolean needsHostAction,
                             boolean hostActionIsUpdate,
                             boolean hostAlreadySysVk,
                             List<InstanceGpuPlanItem> instanceItems,
                             int defaultSelectedInstanceCount,
                             int runningSelectedInstanceCount,
                             boolean hasAnyUpdate,
                             boolean hasAnyMissing) {
            this.actionType = actionType != null ? actionType : OneTapActionType.UNSUPPORTED_DEVICE;
            this.familyId = nn(familyId);
            this.familyDisplayName = nn(familyDisplayName);
            this.targetVariant = nn(targetVariant);
            this.targetHostAsset = targetHostAsset;
            this.targetGuestRelease = targetGuestRelease;
            this.needsHostAction = needsHostAction;
            this.hostActionIsUpdate = hostActionIsUpdate;
            this.hostAlreadySysVk = hostAlreadySysVk;
            this.instanceItems = immList(instanceItems);
            this.defaultSelectedInstanceCount = Math.max(0, defaultSelectedInstanceCount);
            this.runningSelectedInstanceCount = Math.max(0, runningSelectedInstanceCount);
            this.hasAnyUpdate = hasAnyUpdate;
            this.hasAnyMissing = hasAnyMissing;
        }
    }

    /**
     * Pure-JVM planner for one-tap Host + multi-instance Guest GPU driver installation and sync.
     * Respects {@code hostGpuMode} ({@code off} / {@code system} / {@code auto} / {@code custom}),
     * Mali/PanVK System Vulkan precedence in {@code auto} mode, custom {@code vkIcd} opt-out,
     * non-Nix exclusion, and CLI-instance opt-in defaults.
     */
    public static OneTapGpuPlan planOneTapGpu(DeviceRecommendation rec,
                                              DriverCatalog catalog,
                                              String hostGpuMode,
                                              boolean hasHostFile,
                                              String hostFamily,
                                              String hostVariant,
                                              String hostTag,
                                              boolean hostTripped,
                                              boolean sysVkEligibleAndActive,
                                              List<InstanceGpuCandidate> instances) {
        if (rec == null || !rec.isSupported()) {
            return new OneTapGpuPlan(
                OneTapActionType.UNSUPPORTED_DEVICE, "", "", "",
                null, null, false, false, false,
                Collections.emptyList(), 0, 0, false, false);
        }

        String recFamId = rec.family.trim().toLowerCase(Locale.US);
        DriverFamily catFam = catalog != null ? catalog.family(recFamId) : null;
        String famDisp = catFam != null ? catFam.displayName : familyShortName(recFamId);
        String normMode = GuestConfigLogic.normalizeHostGpuMode(hostGpuMode);

        if (GuestConfigLogic.HOST_GPU_MODE_OFF.equals(normMode)) {
            return new OneTapGpuPlan(
                OneTapActionType.HOST_DISABLED, recFamId, famDisp, rec.variant,
                null, null, false, false, false,
                Collections.emptyList(), 0, 0, false, false);
        }

        if (catalog == null || catFam == null) {
            return new OneTapGpuPlan(
                OneTapActionType.NO_CATALOG, recFamId, famDisp, rec.variant,
                null, null, false, false, false,
                Collections.emptyList(), 0, 0, false, false);
        }

        /* Resolve recommended variant (or catalog fallback order) to latest Host + Guest release. */
        VariantRelease targetRelease = null;
        String resolvedVariant = rec.variant;
        List<String> order = variantFallbackOrder(catFam, rec.variant);
        for (String cand : order) {
            VariantRelease vr = catFam.latestFor(cand);
            if (vr != null && (vr.host != null || (vr.guest != null && isValidOpenGlDriverAttr(vr.openglDriverAttr)))) {
                targetRelease = vr;
                resolvedVariant = cand;
                break;
            }
        }
        if (targetRelease == null) {
            return new OneTapGpuPlan(
                OneTapActionType.NO_CATALOG, recFamId, famDisp, rec.variant,
                null, null, false, false, false,
                Collections.emptyList(), 0, 0, false, false);
        }

        DriverAsset targetHostAsset = targetRelease.host;
        VariantRelease targetGuestRelease = (targetRelease.guest != null
            && isValidOpenGlDriverAttr(targetRelease.openglDriverAttr)) ? targetRelease : null;

        String targetHostTag = targetHostAsset != null
            ? (!targetHostAsset.tag.isEmpty() ? targetHostAsset.tag : targetRelease.tag) : "";
        String targetGuestTag = targetGuestRelease != null
            ? (!targetGuestRelease.tag.isEmpty() ? targetGuestRelease.tag
                : (targetGuestRelease.guest != null ? targetGuestRelease.guest.tag : "")) : "";
        String targetGuestAttr = targetGuestRelease != null ? targetGuestRelease.openglDriverAttr : "";
        String targetSlug = targetGuestRelease != null ? targetGuestRelease.slug : "";
        if (targetSlug.isEmpty()) {
            VariantInfo vi = catFam.findVariant(resolvedVariant);
            if (vi != null) targetSlug = vi.slug;
        }

        /* Host action planning. */
        boolean needsHostAction = false;
        boolean hostActionIsUpdate = false;
        boolean hostAlreadySysVk = false;

        if (GuestConfigLogic.HOST_GPU_MODE_SYSTEM.equals(normMode)) {
            needsHostAction = false;
            hostAlreadySysVk = true;
        } else if (GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(normMode)
                && shouldPreferSysVkBeforeCustomHost(recFamId)
                && sysVkEligibleAndActive) {
            needsHostAction = false;
            hostAlreadySysVk = true;
        } else {
            String hFam = nn(hostFamily).trim().toLowerCase(Locale.US);
            String hVar = nn(hostVariant).trim();
            String hTag = nn(hostTag).trim();
            boolean sameFamily = !hFam.isEmpty() && hFam.equals(recFamId);
            boolean sameVariant = !hVar.isEmpty() && hVar.equalsIgnoreCase(resolvedVariant);
            boolean sameTag = !hTag.isEmpty() && !targetHostTag.isEmpty() && hTag.equals(targetHostTag);
            if (hasHostFile && !hostTripped && sameFamily && sameVariant && sameTag) {
                needsHostAction = false;
            } else if (targetHostAsset != null) {
                needsHostAction = true;
                hostActionIsUpdate = hasHostFile && sameFamily && sameVariant && !sameTag;
            }
        }

        /* Per-instance Guest classification. */
        List<InstanceGpuPlanItem> items = new ArrayList<>();
        int defaultSelectedCount = 0;
        int runningSelectedCount = 0;
        boolean anySelectedUpdate = false;
        boolean anySelectedMissing = false;

        if (instances != null) {
            for (InstanceGpuCandidate c : instances) {
                if (c == null) continue;
                String currentSummary = c.installedGuest != null ? c.installedGuest.displayName(catalog) : "";
                if (!c.isNix) {
                    items.add(new InstanceGpuPlanItem(
                        c.instanceId, c.instanceName, false, false, false, c.isRunning,
                        currentSummary, targetGuestTag, targetGuestAttr, "non_nix"));
                    continue;
                }
                if (c.hasCustomVkIcd) {
                    items.add(new InstanceGpuPlanItem(
                        c.instanceId, c.instanceName, false, false, false, c.isRunning,
                        currentSummary, targetGuestTag, targetGuestAttr, "custom_icd"));
                    continue;
                }
                if (targetGuestRelease == null) {
                    items.add(new InstanceGpuPlanItem(
                        c.instanceId, c.instanceName, false, false, false, c.isRunning,
                        currentSummary, "", "", ""));
                    continue;
                }

                boolean sameFam = c.installedGuest != null && recFamId.equalsIgnoreCase(c.installedGuest.family);
                boolean sameSlug = c.installedGuest != null
                    && !targetSlug.isEmpty() && targetSlug.equalsIgnoreCase(c.installedGuest.slug);
                boolean sameTag = c.installedGuest != null
                    && !targetGuestTag.isEmpty() && targetGuestTag.equals(c.installedGuest.tag);

                if (sameFam && sameSlug && sameTag) {
                    items.add(new InstanceGpuPlanItem(
                        c.instanceId, c.instanceName, false, false, false, c.isRunning,
                        currentSummary, targetGuestTag, targetGuestAttr, "up_to_date"));
                    continue;
                }

                boolean isCliProfile = GuestConfigLogic.BASE_PROFILE_CLI.equals(
                    GuestConfigLogic.normalizeBaseProfile(c.baseProfile));
                if (isCliProfile && c.installedGuest == null) {
                    items.add(new InstanceGpuPlanItem(
                        c.instanceId, c.instanceName, false, true, false, c.isRunning,
                        currentSummary, targetGuestTag, targetGuestAttr, "cli"));
                    continue;
                }

                boolean isUpdate = c.installedGuest != null && sameFam && sameSlug;
                items.add(new InstanceGpuPlanItem(
                    c.instanceId, c.instanceName, true, true, isUpdate, c.isRunning,
                    currentSummary, targetGuestTag, targetGuestAttr, ""));
                defaultSelectedCount++;
                if (c.isRunning) runningSelectedCount++;
                if (isUpdate) anySelectedUpdate = true;
                else anySelectedMissing = true;
            }
        }

        boolean hasAnyUpdate = hostActionIsUpdate || anySelectedUpdate;
        boolean hasAnyMissing = (needsHostAction && !hostActionIsUpdate) || anySelectedMissing;

        OneTapActionType actionType;
        if (!needsHostAction && defaultSelectedCount == 0) {
            actionType = OneTapActionType.UP_TO_DATE;
        } else if (hostActionIsUpdate || anySelectedUpdate || (hasHostFile && defaultSelectedCount > 0)) {
            actionType = OneTapActionType.SYNC_AND_UPDATE;
        } else {
            actionType = OneTapActionType.INSTALL_RECOMMENDED;
        }

        return new OneTapGpuPlan(
            actionType, recFamId, famDisp, resolvedVariant,
            targetHostAsset, targetGuestRelease,
            needsHostAction, hostActionIsUpdate, hostAlreadySysVk,
            items, defaultSelectedCount, runningSelectedCount,
            hasAnyUpdate, hasAnyMissing);
    }
}
