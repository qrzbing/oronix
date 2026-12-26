package today.honkai.oronix.gpu;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.MirrorLogic;

/**
 * Pure-JVM GPU UI state/badge classification, Host backend decoding, filename/ZIP helpers,
 * and read-only legacy Nix {@code /run/opengl-driver} fallback probing (zero Android deps).
 *
 * <p>Catalog v2 parsing, ECDSA verification, device rule matching, and one-tap planning live in
 * {@link GpuCatalogLogic}; ELF64 validation lives in {@link Elf64InspectLogic}.
 */
public final class TurnipLogic {
    private TurnipLogic() {}

    public static final String FAMILY_TURNIP = "turnip";
    public static final String FAMILY_PANVK = "panvk";
    public static final int WLGPU_MODE_NONE    = 0;
    public static final int WLGPU_MODE_TURNIP  = 1;
    public static final int WLGPU_MODE_PANVK   = 2;
    public static final int WLGPU_MODE_SYSVK   = 3;
    public static final int WLGPU_MODE_EXT_AHB = 4;
    public static final int WLGPU_MODE_ICD_EXT = 5;
    static final int TURNIP_PROBE_BYTES = 1024 * 1024;

    /* ======================== 1. GPU BADGE & LEGACY ICD CLASSIFICATION ======================== */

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
     * Read-only legacy fallback selecting an Oronix-managed guest Vulkan ICD from
     * {@code /run/opengl-driver/share/vulkan/icd.d/*.json} for unmigrated instances.
     */
    public static ResolvedGuestIcd selectOronixGuestIcd(List<IcdCandidate> candidates,
                                                        String gpuMarkerContent,
                                                        boolean hasLegacyTurnipMarker) {
        if (candidates == null || candidates.isEmpty()) return null;
        List<IcdCandidate> sorted = new ArrayList<>(candidates);
        sorted.sort((a, b) -> nn(a != null ? a.fileName : "").compareTo(nn(b != null ? b.fileName : "")));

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
     * Decides whether {@code host_gpu_mode="auto"} should try Android System Vulkan (Mode 2A)
     * before an installed custom Host Vulkan ICD (true for PanVK/Mali, false for Adreno Turnip).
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

    /* ======================== 2. HOST DRIVER FILENAME & RAW ZIP HELPERS ======================== */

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

    /** Picks the Vulkan driver .so entry from a raw upstream/AdrenoTools zip archive, rejecting unsafe paths. */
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

    /* ======================== 3. READ-ONLY LEGACY NIX GUEST DRIVER PARSING ======================== */

    private static final Pattern SPLIT_VERSION_TAG = Pattern.compile("-(panvk-|v[0-9]|\\d+\\.\\d+|\\d{4}-\\d{2}-\\d{2}|\\d{8})");
    private static final List<String> KNOWN_SLUGS_LONGEST_FIRST = Arrays.asList(
        "710-720-test", "banners-aio", "8g2-oneui", "universal", "kirin990", "standard", "a8xx", "local");

    public static final class InstalledGuestInfo {
        public final String family;
        public final String slug, tag;
        public final boolean isFlakeTurnip;
        public final boolean isCustomLocal;
        public final boolean fromGlobalDefault;

        public InstalledGuestInfo(String slug, String tag, boolean isFlakeTurnip) {
            this(FAMILY_TURNIP, slug, tag, isFlakeTurnip, false, false);
        }

        public InstalledGuestInfo(String family, String slug, String tag, boolean isFlakeTurnip) {
            this(family, slug, tag, isFlakeTurnip, false, false);
        }

        public InstalledGuestInfo(String family, String slug, String tag, boolean isFlakeTurnip,
                                  boolean isCustomLocal, boolean fromGlobalDefault) {
            this.family = !nn(family).isEmpty() ? family.toLowerCase(Locale.US) : FAMILY_TURNIP;
            this.slug = nn(slug);
            this.tag = nn(tag);
            this.isFlakeTurnip = isFlakeTurnip;
            this.isCustomLocal = isCustomLocal;
            this.fromGlobalDefault = fromGlobalDefault;
        }

        public InstalledGuestInfo withFromGlobalDefault(boolean fromGlobalDefault) {
            if (this.fromGlobalDefault == fromGlobalDefault) return this;
            return new InstalledGuestInfo(family, slug, tag, isFlakeTurnip, isCustomLocal, fromGlobalDefault);
        }

        public String familyPrefix() {
            return FAMILY_PANVK.equals(family) ? FAMILY_PANVK : FAMILY_TURNIP;
        }

        public String variantName() {
            return variantName(null);
        }

        public String variantName(GpuCatalogLogic.CatalogV2 catalog) {
            if (isCustomLocal || slug.isEmpty()) return "";
            if (catalog != null) {
                String chId = familyPrefix() + "/" + slug;
                GpuCatalogLogic.GpuChannel ch = catalog.channel(chId);
                if (ch != null && !ch.displayName.isEmpty()) return ch.displayName;
            }
            if (FAMILY_PANVK.equals(family) && "universal".equals(slug)) return "PanVK-Universal";
            if (FAMILY_PANVK.equals(family) && "kirin990".equals(slug)) return "PanVK-Kirin990";
            if ("standard".equals(slug)) return "Standard";
            if ("a8xx".equals(slug)) return "A8xx";
            if ("banners-aio".equals(slug)) return "Banners-AIO";
            if ("8g2-oneui".equals(slug)) return "8G2-OneUI";
            if ("710-720-test".equals(slug)) return "710-720-Test";
            return slug;
        }

        public String displayName() {
            return displayName(null);
        }

        public String displayName(GpuCatalogLogic.CatalogV2 catalog) {
            if (isCustomLocal) {
                return familyShortName(family) + " \u00b7 Local" + (tag.isEmpty() ? "" : (" (" + tag + ")"));
            }
            String vName = variantName(catalog);
            if (!tag.isEmpty() && !vName.isEmpty()) return tag + " \u00b7 " + vName;
            if (!vName.isEmpty()) return vName;
            return !tag.isEmpty() ? tag : familyShortName(family);
        }
    }

    public static InstalledGuestInfo parseInstalledGuestTurnipFromStorePath(String storePath) {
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
            return new InstalledGuestInfo(FAMILY_PANVK, split[0], split[1], true, "local".equals(split[0]), false);
        }
        int turnipFlakeIdx = entry.indexOf(MirrorLogic.EXTERNAL_TURNIP_GL_TOKEN);
        if (turnipFlakeIdx >= 0) {
            String rest = entry.substring(turnipFlakeIdx + MirrorLogic.EXTERNAL_TURNIP_GL_TOKEN.length());
            if (rest.isEmpty()) return null;
            String[] split = splitSlugAndTag(rest);
            return new InstalledGuestInfo(FAMILY_TURNIP, split[0], split[1], true, "local".equals(split[0]), false);
        }
        int legacyPanvkIdx = entry.indexOf(ORONIX_PANVK_STORE_TOKEN);
        if (legacyPanvkIdx >= 0) {
            String rest = entry.substring(legacyPanvkIdx + ORONIX_PANVK_STORE_TOKEN.length());
            if (rest.isEmpty()) return null;
            if ("local".equals(rest)) return new InstalledGuestInfo(FAMILY_PANVK, "", "local", false);
            String[] split = splitSlugAndTag(rest);
            return new InstalledGuestInfo(FAMILY_PANVK, split[0], split[1], false, "local".equals(split[0]), false);
        }
        int legacyIdx = entry.indexOf(ORONIX_TURNIP_STORE_TOKEN);
        if (legacyIdx >= 0) {
            String rest = entry.substring(legacyIdx + ORONIX_TURNIP_STORE_TOKEN.length());
            if (rest.isEmpty()) return null;
            if ("local".equals(rest)) return new InstalledGuestInfo(FAMILY_TURNIP, "", "local", false);
            String[] split = splitSlugAndTag(rest);
            return new InstalledGuestInfo(FAMILY_TURNIP, split[0], split[1], false, "local".equals(split[0]), false);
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

    private static String nn(String s) {
        return s != null ? s : "";
    }
}
