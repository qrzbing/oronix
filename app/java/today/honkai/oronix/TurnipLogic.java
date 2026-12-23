package today.honkai.oronix;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-JVM Turnip GPU classification, guest opengl-driver sync state machine,
 * Samsung 8G2-OneUI recommendation/fallback chain, GitHub mirror/cooldown policy,
 * and Atom XML / expanded_assets HTML parsers (zero Android or org.json dependencies).
 */
final class TurnipLogic {
    private TurnipLogic() {}

    /* ======================== 1. GPU BADGE & ICD CLASSIFICATION ======================== */

    enum HostGpuState {
        MISSING,
        API_UNSUPPORTED,
        BLOCKED,
        READY_IDLE,
        ACTIVE_DMABUF,
        RUNTIME_FAILED
    }

    enum GuestTurnipSource {
        NONE,
        SHARED,
        INSTANCE_OVERRIDE,
        CUSTOM_ICD
    }

    /** 8-state truthful GPU classification for instance cards, detail hero, and global banner. */
    enum GpuState {
        TURNIP_ZINK,
        TURNIP_VULKAN,
        GUEST_PENDING_SYNC,
        MISSING_HOST,
        MISSING_GUEST,
        HOST_FAILED,
        HOST_API_UNSUPPORTED,
        SW_SHM
    }

    static final String ORONIX_TURNIP_MARKER_NAME = ".oronix-turnip";
    static final String ORONIX_TURNIP_STORE_TOKEN = "-turnip-oronix-";

    private static final Pattern ICD_LIBRARY_PATH = Pattern.compile(
        "\"library_path\"\\s*:\\s*\"([^\"]+)\"");

    /**
     * Verifies whether a resolved /run/opengl-driver Vulkan ICD belongs to Oronix's KGSL Turnip
     * derivation rather than upstream pkgs.mesa's DRM-only freedreno ICD.
     */
    static boolean isOronixTurnipIcd(boolean hasMarkerFile, String resolvedPath, String icdJson) {
        if (hasMarkerFile) return true;
        if (resolvedPath != null && resolvedPath.contains(ORONIX_TURNIP_STORE_TOKEN)) return true;
        if (icdJson != null && !icdJson.isEmpty()) {
            Matcher m = ICD_LIBRARY_PATH.matcher(icdJson);
            if (m.find()) {
                String libPath = m.group(1);
                return libPath != null && libPath.contains(ORONIX_TURNIP_STORE_TOKEN);
            }
        }
        return false;
    }

    static GpuState classifyInstanceGpu(HostGpuState host, GuestTurnipSource guest,
                                        boolean guestBuiltInOpenGlDriver,
                                        boolean guestTurnipDirty,
                                        boolean zinkEnabled) {
        HostGpuState h = host != null ? host : HostGpuState.MISSING;
        GuestTurnipSource g = guest != null ? guest : GuestTurnipSource.NONE;

        if (h == HostGpuState.API_UNSUPPORTED) return GpuState.HOST_API_UNSUPPORTED;
        if (h == HostGpuState.BLOCKED || h == HostGpuState.RUNTIME_FAILED) return GpuState.HOST_FAILED;

        boolean hasGuestConfig = g != GuestTurnipSource.NONE;
        boolean hasGuestEffective = hasGuestConfig || guestBuiltInOpenGlDriver;
        if (h == HostGpuState.MISSING) {
            return hasGuestEffective ? GpuState.MISSING_HOST : GpuState.SW_SHM;
        }

        /* Host is READY_IDLE or ACTIVE_DMABUF */
        if (g == GuestTurnipSource.CUSTOM_ICD) {
            return zinkEnabled ? GpuState.TURNIP_ZINK : GpuState.TURNIP_VULKAN;
        }
        if (guestTurnipDirty) {
            return GpuState.GUEST_PENDING_SYNC;
        }
        if (!hasGuestConfig && !guestBuiltInOpenGlDriver) {
            return GpuState.MISSING_GUEST;
        }
        if (hasGuestConfig && !guestBuiltInOpenGlDriver) {
            return GpuState.GUEST_PENDING_SYNC;
        }
        return zinkEnabled ? GpuState.TURNIP_ZINK : GpuState.TURNIP_VULKAN;
    }

    static GpuState classifyGlobalGpu(HostGpuState host, boolean hasSharedGuestTurnip,
                                      boolean hasGlobalCustomIcd, boolean anyInstanceTurnipReady,
                                      boolean anyInstanceTurnipDirty, boolean zinkEnabled) {
        HostGpuState h = host != null ? host : HostGpuState.MISSING;
        if (h == HostGpuState.API_UNSUPPORTED) return GpuState.HOST_API_UNSUPPORTED;
        if (h == HostGpuState.BLOCKED || h == HostGpuState.RUNTIME_FAILED) return GpuState.HOST_FAILED;

        boolean hasAnyGuest = hasSharedGuestTurnip || hasGlobalCustomIcd
            || anyInstanceTurnipReady || anyInstanceTurnipDirty;
        if (h == HostGpuState.MISSING) {
            return hasAnyGuest ? GpuState.MISSING_HOST : GpuState.SW_SHM;
        }

        if (hasGlobalCustomIcd || anyInstanceTurnipReady) {
            return zinkEnabled ? GpuState.TURNIP_ZINK : GpuState.TURNIP_VULKAN;
        }
        if (anyInstanceTurnipDirty) {
            return GpuState.GUEST_PENDING_SYNC;
        }
        if (hasSharedGuestTurnip) {
            return zinkEnabled ? GpuState.TURNIP_ZINK : GpuState.TURNIP_VULKAN;
        }
        return GpuState.MISSING_GUEST;
    }

    static String gpuBadgeLabel(GpuState state) {
        if (state == null) return "wl_shm";
        switch (state) {
            case TURNIP_ZINK: return "Turnip + Zink";
            case TURNIP_VULKAN: return "Turnip";
            case GUEST_PENDING_SYNC: return I18n.t(S.gpu_badge_pending_sync);
            case MISSING_HOST: return I18n.t(S.gpu_badge_missing_host);
            case MISSING_GUEST: return I18n.t(S.gpu_badge_missing_guest);
            case HOST_FAILED: return I18n.t(S.gpu_badge_host_failed);
            case HOST_API_UNSUPPORTED: return I18n.t(S.gpu_badge_api_unsupported);
            case SW_SHM:
            default: return "wl_shm";
        }
    }

    static String globalGpuBannerLabel(GpuState state, boolean hostActiveDmabuf, String activeHostShortLabel) {
        if (hostActiveDmabuf && (state == GpuState.TURNIP_ZINK || state == GpuState.TURNIP_VULKAN)
                && activeHostShortLabel != null && activeHostShortLabel.startsWith("Turnip")) {
            return activeHostShortLabel;
        }
        return gpuBadgeLabel(state);
    }

    /* ======================== 2. GUEST TURNIP SYNC HASH & COMMAND ======================== */

    static final String TURNIP_SHA_NONE = "none";

    enum TurnipSyncState {
        CLEAN,
        NEED_ADD,
        NEED_UPDATE,
        NEED_REMOVE;

        boolean isDirty() {
            return this != CLEAN;
        }
    }

    static String normalizeTurnipSha(String raw) {
        if (raw == null) return "";
        return MirrorLogic.normalizeSha256Digest(raw);
    }

    static String normalizeTurnipStateToken(String raw) {
        if (raw == null) return "";
        String t = raw.trim().toLowerCase(Locale.US);
        if (TURNIP_SHA_NONE.equals(t)) return TURNIP_SHA_NONE;
        return MirrorLogic.normalizeSha256Digest(t);
    }

    /**
     * Classifies whether an instance's /run/opengl-driver needs a lightweight #opengl-driver sync.
     * Supports add, upgrade, remove, and legacy instances without .applied-turnip-sha256.
     */
    static TurnipSyncState classifyGuestTurnipSync(String desiredTurnipSha, String appliedTurnipSha,
                                                   boolean builtInOpenGlDriver, boolean hasRuntime) {
        if (!hasRuntime) return TurnipSyncState.CLEAN;
        String desiredNorm = normalizeTurnipSha(desiredTurnipSha);
        String desired = desiredNorm.isEmpty() ? TURNIP_SHA_NONE : desiredNorm;
        String applied = normalizeTurnipStateToken(appliedTurnipSha);

        if (TURNIP_SHA_NONE.equals(desired)) {
            return builtInOpenGlDriver ? TurnipSyncState.NEED_REMOVE : TurnipSyncState.CLEAN;
        }
        if (!builtInOpenGlDriver) {
            return TurnipSyncState.NEED_ADD;
        }
        /* desired is a 64-hex sha and builtInOpenGlDriver is true */
        if (applied.isEmpty()) {
            /* Legacy instance built before .applied-turnip-sha256 existed; avoid false-nagging on untouched instances. */
            return TurnipSyncState.CLEAN;
        }
        if (desired.equals(applied)) {
            return TurnipSyncState.CLEAN;
        }
        if (TURNIP_SHA_NONE.equals(applied)) {
            return TurnipSyncState.NEED_ADD;
        }
        return TurnipSyncState.NEED_UPDATE;
    }

    /** Lightweight Nix command rebuilding ONLY #opengl-driver and atomically updating its GC root. */
    static String buildOpenGlDriverInstallCmd(String safeId) {
        String gcDir = DesktopLogic.shQuote(MirrorLogic.NIX_GCROOTS_ROOT + "/" + safeId);
        return "set -eu\n"
            + "export NIX_REMOTE= SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt"
            + " NIX_SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt\n"
            + "GC=" + gcDir + "\n"
            + "mkdir -p \"$GC\"\n"
            + "OUT=$(nix build --max-jobs 1 --no-link --print-out-paths"
            + " path:" + MirrorLogic.FLAKE_DIR_PATH + "#opengl-driver)\n"
            + "set -- $OUT\n"
            + "[ \"$#\" -eq 1 ] || { echo \"unexpected nix build outputs: $#\" >&2; exit 1; }\n"
            + "ln -sfn \"$1\" \"$GC/opengl-driver\"\n";
    }

    /* Content-hashed host Turnip filename helpers so Android Bionic dlopen() bypasses stale path caching. */
    private static final Pattern SAFE_HOST_TURNIP_NAME = Pattern.compile(
        "^libvulkan_freedreno(?:-[0-9a-f]{8})?\\.so$");

    static String hostTurnipFileName(String sha256) {
        String norm = normalizeTurnipSha(sha256);
        if (norm.length() < 8) return "libvulkan_freedreno.so";
        return "libvulkan_freedreno-" + norm.substring(0, 8) + ".so";
    }

    static boolean isSafeHostTurnipFileName(String name) {
        return name != null && SAFE_HOST_TURNIP_NAME.matcher(name).matches();
    }

    /* ======================== 3. SAMSUNG 8G2-ONEUI & FALLBACK CHAIN ======================== */

    private static final Pattern ADRENO_NUM = Pattern.compile(
        "adreno[^0-9]*([6-9][0-9]{2})", Pattern.CASE_INSENSITIVE);
    private static final List<String> SOC_A8XX = Arrays.asList(
        "SM8750", "SM8735", "SM8850", "SM8845", "QCS8750");
    private static final List<String> SOC_710_720 = Arrays.asList(
        "SM6450", "SM7435", "SM7550", "SM7635", "SM7750");
    private static final List<String> SOC_8G2 = Arrays.asList(
        "SM8550", "QCS8550", "QCM8550");
    private static final List<String> SOC_STD = Arrays.asList(
        "SM8650", "SM8635", "SM8550", "SM8475", "SM8450", "SM8350", "SM8250", "SM8150",
        "SM7675", "SM7475", "SM7450", "SM7325", "SM7250", "SM7150", "SM7125", "QCS8550", "QCM8550");

    static String recommendTurnipVariant(String gpuRenderer, String socModel) {
        return recommendTurnipVariant(gpuRenderer, socModel, "", "", false);
    }

    static String recommendTurnipVariant(String gpuRenderer, String socModel,
                                         String manufacturer, String brand, boolean isOneUi) {
        boolean isSamsung = containsIgnoreCase(manufacturer, "samsung")
            || containsIgnoreCase(brand, "samsung");
        int adrenoNum = -1;
        if (gpuRenderer != null && !gpuRenderer.isEmpty()) {
            Matcher m = ADRENO_NUM.matcher(gpuRenderer);
            if (m.find()) {
                adrenoNum = Integer.parseInt(m.group(1));
            } else {
                String gl = gpuRenderer.toLowerCase(Locale.US);
                if (gl.contains("mali") || gl.contains("immortalis") || gl.contains("xclipse")
                        || gl.contains("powervr") || gl.contains("maleoon") || gl.contains("vivante")
                        || gl.contains("swiftshader")) {
                    return "";
                }
            }
        }
        if (adrenoNum >= 0) {
            if (adrenoNum == 740 && isSamsung && isOneUi) return "8G2-OneUI";
            if (adrenoNum >= 800) return "A8xx";
            if (adrenoNum == 710 || adrenoNum == 720 || adrenoNum == 722) return "710-720-Test";
            return "Standard";
        }
        if (socModel != null && !socModel.isEmpty()) {
            String s = socModel.trim().toUpperCase(Locale.US);
            if (isSamsung && isOneUi) {
                for (String p : SOC_8G2) if (s.startsWith(p)) return "8G2-OneUI";
            }
            for (String p : SOC_A8XX) if (s.startsWith(p)) return "A8xx";
            for (String p : SOC_710_720) if (s.startsWith(p)) return "710-720-Test";
            for (String p : SOC_STD) if (s.startsWith(p)) return "Standard";
        }
        return "";
    }

    static List<String> turnipVariantFallbackOrder(String recommended) {
        if (recommended == null || recommended.trim().isEmpty()) {
            return Collections.emptyList();
        }
        String rec = recommended.trim();
        if ("8G2-OneUI".equals(rec)) {
            return Collections.unmodifiableList(Arrays.asList("8G2-OneUI", "Standard", "Banners-AIO"));
        }
        if ("710-720-Test".equals(rec)) {
            return Collections.unmodifiableList(Arrays.asList("710-720-Test", "Standard"));
        }
        if ("A8xx".equals(rec)) {
            return Collections.unmodifiableList(Arrays.asList("A8xx", "Banners-AIO"));
        }
        if ("Standard".equals(rec)) {
            return Collections.unmodifiableList(Arrays.asList("Standard", "Banners-AIO"));
        }
        Set<String> out = new LinkedHashSet<>();
        out.add(rec);
        out.add("Standard");
        out.add("Banners-AIO");
        return Collections.unmodifiableList(new ArrayList<>(out));
    }

    static String pickDefaultVariant(String installedVariant, String recommendedVariant,
                                     List<String> availableVariants) {
        if (availableVariants == null || availableVariants.isEmpty()) return "";
        if (installedVariant != null && !installedVariant.isEmpty()
                && availableVariants.contains(installedVariant)) {
            return installedVariant;
        }
        for (String cand : turnipVariantFallbackOrder(recommendedVariant)) {
            if (availableVariants.contains(cand)) return cand;
        }
        return "";
    }

    private static boolean containsIgnoreCase(String haystack, String needle) {
        return haystack != null && haystack.toLowerCase(Locale.US).contains(needle.toLowerCase(Locale.US));
    }

    /* ======================== 4. GITHUB 3-STATE MIRROR & COOLDOWN ======================== */

    static final String GH_MIRROR_MODE_AUTO = "auto";
    static final String GH_MIRROR_MODE_DIRECT = "direct";
    static final String GH_MIRROR_MODE_CUSTOM = "custom";

    static final List<String> DEFAULT_CN_GH_MIRRORS = Collections.unmodifiableList(Arrays.asList(
        "https://gh-proxy.com",
        "https://ghfast.top"
    ));

    static final long MIRROR_COOLDOWN_MS = 10L * 60L * 1000L;
    static final int MIRROR_CONNECT_TIMEOUT_MS = 8000;
    static final String TURNIP_RELEASES_ATOM_URL =
        "https://github.com/" + MirrorLogic.TURNIP_DEFAULT_REPO + "/releases.atom";

    static final class MirrorCooldown {
        private final Map<String, Long> failedAtMs = new HashMap<>();

        synchronized void recordFailure(String mirrorPrefix, long nowMs) {
            String key = MirrorLogic.normalizeUrl(mirrorPrefix);
            if (!key.isEmpty()) failedAtMs.put(key, nowMs);
        }

        synchronized void recordSuccess(String mirrorPrefix) {
            String key = MirrorLogic.normalizeUrl(mirrorPrefix);
            if (!key.isEmpty()) failedAtMs.remove(key);
        }

        synchronized boolean isInCooldown(String mirrorPrefix, long nowMs) {
            String key = MirrorLogic.normalizeUrl(mirrorPrefix);
            if (key.isEmpty()) return false;
            Long ts = failedAtMs.get(key);
            if (ts == null) return false;
            if (nowMs < ts || nowMs - ts >= MIRROR_COOLDOWN_MS) {
                failedAtMs.remove(key);
                return false;
            }
            return true;
        }

        synchronized void clear() {
            failedAtMs.clear();
        }
    }

    static final MirrorCooldown SHARED_MIRROR_COOLDOWN = new MirrorCooldown();

    static boolean isPublicGithubMirror(String prefix) {
        String norm = MirrorLogic.normalizeUrl(prefix);
        return !norm.isEmpty() && DEFAULT_CN_GH_MIRRORS.contains(norm);
    }

    static String firstHealthyPublicMirror(MirrorCooldown cooldown, long nowMs) {
        for (String m : DEFAULT_CN_GH_MIRRORS) {
            if (cooldown == null || !cooldown.isInCooldown(m, nowMs)) return m;
        }
        return "";
    }

    /**
     * Lossless 3-state GitHub mirror migration:
     * - If KEY_GITHUB_MIRROR_MODE is absent: legacy null -> auto, legacy "" -> direct, non-empty -> custom.
     * - If KEY_GITHUB_MIRROR_MODE is present: validates mode ("custom" requires valid URL, else falls back to auto).
     */
    static String migrateGithubMirrorMode(boolean hasModeKey, String storedMode,
                                          boolean hasLegacyKey, String legacyMirrorRaw) {
        if (hasModeKey) {
            if (GH_MIRROR_MODE_DIRECT.equals(storedMode)) return GH_MIRROR_MODE_DIRECT;
            if (GH_MIRROR_MODE_CUSTOM.equals(storedMode)) {
                return MirrorLogic.normalizeUrl(legacyMirrorRaw).isEmpty()
                    ? GH_MIRROR_MODE_AUTO : GH_MIRROR_MODE_CUSTOM;
            }
            return GH_MIRROR_MODE_AUTO;
        }
        if (!hasLegacyKey || legacyMirrorRaw == null) return GH_MIRROR_MODE_AUTO;
        if (legacyMirrorRaw.trim().isEmpty()) return GH_MIRROR_MODE_DIRECT;
        return MirrorLogic.normalizeUrl(legacyMirrorRaw).isEmpty()
            ? GH_MIRROR_MODE_DIRECT : GH_MIRROR_MODE_CUSTOM;
    }

    static boolean shouldPreferCnAtomListing(String mirrorMode, boolean isChinese, String effectiveProxy) {
        boolean noProxy = effectiveProxy == null || effectiveProxy.trim().isEmpty();
        return GH_MIRROR_MODE_AUTO.equals(mirrorMode) && isChinese && noProxy;
    }

    static final class CandidateUrl {
        final String url;
        final String mirrorPrefix;

        CandidateUrl(String url, String mirrorPrefix) {
            this.url = url;
            this.mirrorPrefix = mirrorPrefix != null ? mirrorPrefix : "";
        }

        boolean isMirrored() {
            return !mirrorPrefix.isEmpty();
        }
    }

    static List<CandidateUrl> buildGithubCandidateUrls(String targetUrl, String mirrorMode,
                                                       String customMirror, boolean isChinese,
                                                       String effectiveProxy, MirrorCooldown cooldown,
                                                       long nowMs) {
        String clean = MirrorLogic.normalizeUrl(targetUrl);
        if (clean.isEmpty()) return Collections.emptyList();
        boolean isGh = clean.startsWith("https://github.com/")
            || clean.startsWith("https://api.github.com/")
            || clean.startsWith("https://raw.githubusercontent.com/")
            || clean.startsWith("https://gist.githubusercontent.com/");
        if (!isGh) {
            return Collections.singletonList(new CandidateUrl(clean, ""));
        }
        List<CandidateUrl> out = new ArrayList<>();
        if (GH_MIRROR_MODE_CUSTOM.equals(mirrorMode)) {
            String normCustom = MirrorLogic.normalizeUrl(customMirror);
            if (!normCustom.isEmpty()) {
                out.add(new CandidateUrl(MirrorLogic.applyGithubMirror(clean, normCustom), normCustom));
            }
            out.add(new CandidateUrl(clean, ""));
            return out;
        }
        if (GH_MIRROR_MODE_AUTO.equals(mirrorMode)
                && isChinese
                && (effectiveProxy == null || effectiveProxy.trim().isEmpty())) {
            for (String m : DEFAULT_CN_GH_MIRRORS) {
                if (cooldown == null || !cooldown.isInCooldown(m, nowMs)) {
                    out.add(new CandidateUrl(MirrorLogic.applyGithubMirror(clean, m), m));
                }
            }
            out.add(new CandidateUrl(clean, ""));
            return out;
        }
        out.add(new CandidateUrl(clean, ""));
        return out;
    }

    static String turnipExpandedAssetsUrl(String tag) {
        if (tag == null) return "";
        String t = tag.trim();
        if (t.isEmpty() || t.contains("/") || t.contains("\\") || t.contains("..")
                || t.indexOf('\0') >= 0 || t.indexOf('\n') >= 0 || t.indexOf('\r') >= 0) {
            return "";
        }
        return "https://github.com/" + MirrorLogic.TURNIP_DEFAULT_REPO
            + "/releases/expanded_assets/" + encodePathSegment(t);
    }

    private static String encodePathSegment(String s) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(bytes.length);
        final char[] hex = "0123456789ABCDEF".toCharArray();
        for (byte b : bytes) {
            int c = b & 0xff;
            boolean unreserved = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9') || c == '-' || c == '.' || c == '_' || c == '~';
            if (unreserved) {
                sb.append((char) c);
            } else {
                sb.append('%').append(hex[(c >>> 4) & 0xf]).append(hex[c & 0xf]);
            }
        }
        return sb.toString();
    }

    /* ======================== 5. RATE-LIMIT HEADER PARSING ======================== */

    static boolean isRateLimitedResponse(int httpCode, String rateLimitRemaining, String retryAfter) {
        if (httpCode == 429) return true;
        if (httpCode != 403) return false;
        String rem = rateLimitRemaining != null ? rateLimitRemaining.trim() : "";
        if ("0".equals(rem)) return true;
        String ra = retryAfter != null ? retryAfter.trim() : "";
        return !ra.isEmpty();
    }

    static long parseRateLimitWaitSeconds(String retryAfter, String rateLimitReset, long nowEpochSec) {
        if (retryAfter != null) {
            String ra = retryAfter.trim();
            if (!ra.isEmpty()) {
                try {
                    long v = Long.parseLong(ra);
                    if (v > 0L) return Math.min(v, 86400L);
                } catch (NumberFormatException ignored) {}
            }
        }
        if (rateLimitReset != null) {
            String rr = rateLimitReset.trim();
            if (!rr.isEmpty()) {
                try {
                    long epoch = Long.parseLong(rr);
                    long diff = epoch - nowEpochSec;
                    if (diff > 0L) return Math.min(diff, 86400L);
                } catch (NumberFormatException ignored) {}
            }
        }
        return 0L;
    }

    static String formatWaitDuration(long seconds) {
        if (seconds <= 0L) return "";
        if (seconds < 60L) return seconds + "s";
        long mins = (seconds + 59L) / 60L;
        return mins + "m";
    }

    /* ======================== 6. ATOM XML & EXPANDED_ASSETS HTML PARSERS ======================== */

    static final class AtomReleaseEntry {
        final String tag;
        final String date;

        AtomReleaseEntry(String tag, String date) {
            this.tag = tag;
            this.date = date != null ? date : "";
        }
    }

    static final class TurnipAsset {
        final String name;
        final String variant;
        final String downloadUrl;
        final String sha256;
        final long size;

        TurnipAsset(String name, String variant, String downloadUrl, String sha256, long size) {
            this.name = name;
            this.variant = variant;
            this.downloadUrl = downloadUrl;
            this.sha256 = sha256 != null ? sha256 : "";
            this.size = Math.max(0L, size);
        }
    }

    static final class TurnipRelease {
        final String tag;
        final String date;
        final List<TurnipAsset> assets;

        TurnipRelease(String tag, String date, List<TurnipAsset> assets) {
            this.tag = tag;
            this.date = date != null ? date : "";
            this.assets = assets;
        }

        TurnipAsset findVariant(String variant) {
            if (assets == null || variant == null) return null;
            for (TurnipAsset a : assets) {
                if (a != null && variant.equals(a.variant)) return a;
            }
            return null;
        }

        List<String> variantNames() {
            List<String> out = new ArrayList<>(assets.size());
            for (TurnipAsset a : assets) out.add(a.variant);
            return out;
        }
    }

    private static final Pattern ATOM_ENTRY_RE = Pattern.compile(
        "<entry\\b[^>]*>(.*?)</entry>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern ATOM_LINK_HREF_RE = Pattern.compile(
        "<link\\b[^>]*\\bhref\\s*=\\s*[\"']([^\"']+)[\"']", Pattern.CASE_INSENSITIVE);
    private static final Pattern ATOM_ID_RE = Pattern.compile(
        "<id\\b[^>]*>(.*?)</id>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern ATOM_UPDATED_RE = Pattern.compile(
        "<(?:updated|published)\\b[^>]*>(.*?)</(?:updated|published)>",
        Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern ISO_DATE_PREFIX = Pattern.compile("^(\\d{4}-\\d{2}-\\d{2})");

    /** Parses GitHub releases.atom feed into ordered (tag, YYYY-MM-DD) entries. */
    static List<AtomReleaseEntry> parseReleasesAtom(String xml, int maxEntries) {
        if (xml == null || xml.isEmpty() || maxEntries <= 0) return Collections.emptyList();
        List<AtomReleaseEntry> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        Matcher em = ATOM_ENTRY_RE.matcher(xml);
        while (em.find() && out.size() < maxEntries) {
            String body = em.group(1);
            String tag = extractTagFromAtomEntry(body);
            if (tag.isEmpty() || !seen.add(tag)) continue;
            String date = "";
            Matcher dm = ATOM_UPDATED_RE.matcher(body);
            if (dm.find()) {
                String rawDate = unescapeXml(dm.group(1)).trim();
                Matcher iso = ISO_DATE_PREFIX.matcher(rawDate);
                if (iso.find()) date = iso.group(1);
            }
            out.add(new AtomReleaseEntry(tag, date));
        }
        return out;
    }

    private static String extractTagFromAtomEntry(String entryBody) {
        Matcher lm = ATOM_LINK_HREF_RE.matcher(entryBody);
        while (lm.find()) {
            String href = unescapeXml(lm.group(1)).trim();
            int idx = href.indexOf("/releases/tag/");
            if (idx >= 0) {
                String tail = href.substring(idx + "/releases/tag/".length());
                int q = tail.indexOf('?');
                if (q >= 0) tail = tail.substring(0, q);
                int h = tail.indexOf('#');
                if (h >= 0) tail = tail.substring(0, h);
                while (tail.endsWith("/")) tail = tail.substring(0, tail.length() - 1);
                String decoded = decodePercentUtf8(tail).trim();
                if (!decoded.isEmpty() && !decoded.contains("/") && !decoded.contains("..")) {
                    return decoded;
                }
            }
        }
        Matcher im = ATOM_ID_RE.matcher(entryBody);
        if (im.find()) {
            String id = unescapeXml(im.group(1)).trim();
            int slash = id.lastIndexOf('/');
            if (slash >= 0 && slash + 1 < id.length()) {
                String tail = decodePercentUtf8(id.substring(slash + 1)).trim();
                if (!tail.isEmpty() && !tail.contains("..")) return tail;
            }
        }
        return "";
    }

    private static final Pattern HTML_LI_RE = Pattern.compile(
        "<li\\b[^>]*>(.*?)</li>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern HTML_HREF_RE = Pattern.compile(
        "href\\s*=\\s*[\"']([^\"']+/releases/download/[^\"']+)[\"']", Pattern.CASE_INSENSITIVE);
    private static final Pattern HTML_SHA256_RE = Pattern.compile(
        "sha256:([0-9a-fA-F]{64})");
    private static final Pattern HTML_SIZE_RE = Pattern.compile(
        "(?<![0-9A-Za-z.])(\\d+(?:\\.\\d+)?)\\s*(Bytes|Byte|B|KB|KiB|MB|MiB|GB|GiB)(?![A-Za-z])");

    /**
     * Parses GitHub's /releases/expanded_assets/<tag> HTML fragment into TurnipAsset items.
     * Supports relative and full GitHub download links, optional sha256 digests, and human sizes.
     */
    static List<TurnipAsset> parseExpandedAssetsHtml(String html, String repo, String tag, boolean host) {
        if (html == null || html.isEmpty() || repo == null || repo.isEmpty() || tag == null || tag.isEmpty()) {
            return Collections.emptyList();
        }
        String repoPath = "/" + repo.toLowerCase(Locale.US) + "/releases/download/";
        Map<String, TurnipAsset> byName = new LinkedHashMap<>();

        Matcher liMatcher = HTML_LI_RE.matcher(html);
        boolean foundLi = false;
        while (liMatcher.find()) {
            foundLi = true;
            extractAssetFromFragment(liMatcher.group(1), repoPath, tag, host, true, byName);
        }
        if (!foundLi) {
            extractAssetFromFragment(html, repoPath, tag, host, false, byName);
        }

        List<TurnipAsset> out = new ArrayList<>(byName.values());
        out.sort(Comparator.comparingInt((TurnipAsset a) -> MirrorLogic.turnipVariantRank(a.variant))
            .thenComparing(a -> a.variant, String.CASE_INSENSITIVE_ORDER));
        return out;
    }

    private static void extractAssetFromFragment(String frag, String repoPathLower, String tag,
                                                 boolean host, boolean singleRow, Map<String, TurnipAsset> out) {
        Matcher hm = HTML_HREF_RE.matcher(frag);
        String fragSha = "";
        long fragSize = 0L;
        if (singleRow) {
            Matcher sm = HTML_SHA256_RE.matcher(frag);
            if (sm.find()) {
                fragSha = MirrorLogic.normalizeSha256Digest(sm.group(1));
            }
            fragSize = parseFirstSizeBytes(frag);
        }

        while (hm.find()) {
            String rawHref = unescapeXml(hm.group(1)).trim();
            int q = rawHref.indexOf('?');
            if (q >= 0) rawHref = rawHref.substring(0, q);
            String relPath;
            if (rawHref.startsWith("https://github.com/")) {
                relPath = rawHref.substring("https://github.com".length());
            } else if (rawHref.startsWith("/")) {
                relPath = rawHref;
            } else {
                continue;
            }
            if (!relPath.toLowerCase(Locale.US).startsWith(repoPathLower)) continue;
            int lastSlash = relPath.lastIndexOf('/');
            if (lastSlash < 0 || lastSlash + 1 >= relPath.length()) continue;
            String fileName = decodePercentUtf8(relPath.substring(lastSlash + 1)).trim();
            String variant = MirrorLogic.classifyTurnipVariant(fileName, tag, host);
            if (variant == null) continue;
            String fullUrl = MirrorLogic.normalizeUrl("https://github.com" + relPath);
            if (!fullUrl.startsWith("https://github.com/")) continue;
            if (!out.containsKey(fileName)) {
                out.put(fileName, new TurnipAsset(fileName, variant, fullUrl, fragSha, fragSize));
            }
        }
    }

    static long parseHumanSizeBytes(String text) {
        if (text == null || text.isEmpty()) return 0L;
        Matcher m = HTML_SIZE_RE.matcher(text);
        if (!m.find()) return 0L;
        return computeSizeBytes(m.group(1), m.group(2));
    }

    private static long parseFirstSizeBytes(String frag) {
        /* Strip tags so attribute values don't interfere, then find size token. */
        String plain = frag.replaceAll("<[^>]+>", " ");
        Matcher m = HTML_SIZE_RE.matcher(plain);
        long best = 0L;
        while (m.find()) {
            long val = computeSizeBytes(m.group(1), m.group(2));
            if (val > 0L) best = val;
        }
        return best;
    }

    private static long computeSizeBytes(String numStr, String unit) {
        try {
            double v = Double.parseDouble(numStr);
            if (v <= 0 || Double.isNaN(v) || Double.isInfinite(v)) return 0L;
            double mult;
            switch (unit) {
                case "KB": case "KiB": mult = 1024.0; break;
                case "MB": case "MiB": mult = 1024.0 * 1024.0; break;
                case "GB": case "GiB": mult = 1024.0 * 1024.0 * 1024.0; break;
                default: mult = 1.0; break;
            }
            return Math.round(v * mult);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    static String unescapeXml(String s) {
        if (s == null || s.indexOf('&') < 0) return s != null ? s : "";
        StringBuilder sb = new StringBuilder(s.length());
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '&') {
                int semi = s.indexOf(';', i + 1);
                if (semi > i + 1 && semi - i <= 12) {
                    String ent = s.substring(i + 1, semi);
                    if ("amp".equals(ent)) { sb.append('&'); i = semi + 1; continue; }
                    if ("lt".equals(ent)) { sb.append('<'); i = semi + 1; continue; }
                    if ("gt".equals(ent)) { sb.append('>'); i = semi + 1; continue; }
                    if ("quot".equals(ent)) { sb.append('"'); i = semi + 1; continue; }
                    if ("apos".equals(ent)) { sb.append('\''); i = semi + 1; continue; }
                    if (ent.startsWith("#")) {
                        try {
                            int cp = (ent.length() > 1 && (ent.charAt(1) == 'x' || ent.charAt(1) == 'X'))
                                ? Integer.parseInt(ent.substring(2), 16)
                                : Integer.parseInt(ent.substring(1), 10);
                            if (cp > 0 && cp <= 0x10FFFF) {
                                sb.append(Character.toChars(cp));
                                i = semi + 1;
                                continue;
                            }
                        } catch (NumberFormatException ignored) {}
                    }
                }
            }
            sb.append(c);
            i++;
        }
        return sb.toString();
    }

    static String decodePercentUtf8(String s) {
        if (s == null || s.indexOf('%') < 0) return s != null ? s : "";
        byte[] buf = new byte[s.length()];
        int len = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < s.length()) {
                int hi = hexDigit(s.charAt(i + 1));
                int lo = hexDigit(s.charAt(i + 2));
                if (hi >= 0 && lo >= 0) {
                    if (len >= buf.length) {
                        buf = Arrays.copyOf(buf, Math.max(16, buf.length * 2));
                    }
                    buf[len++] = (byte) ((hi << 4) | lo);
                    i += 2;
                    continue;
                }
            }
            byte[] utf = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
            if (len + utf.length > buf.length) {
                buf = Arrays.copyOf(buf, Math.max(buf.length * 2, len + utf.length));
            }
            System.arraycopy(utf, 0, buf, len, utf.length);
            len += utf.length;
        }
        return new String(buf, 0, len, StandardCharsets.UTF_8);
    }

    private static int hexDigit(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    /* ======================== 7. DUAL-SIDE SAME-TAG SELECTION & CLASSIFICATION ======================== */

    static final class DualTurnipPair {
        final String tag;
        final String date;
        final String variant;
        final TurnipAsset hostAsset;
        final TurnipAsset guestAsset;
        final boolean usedFallbackVariant;

        DualTurnipPair(String tag, String date, String variant,
                       TurnipAsset hostAsset, TurnipAsset guestAsset,
                       boolean usedFallbackVariant) {
            this.tag = tag != null ? tag : "";
            this.date = date != null ? date : "";
            this.variant = variant != null ? variant : "";
            this.hostAsset = hostAsset;
            this.guestAsset = guestAsset;
            this.usedFallbackVariant = usedFallbackVariant;
        }

        long totalSize() {
            long h = hostAsset != null ? Math.max(0L, hostAsset.size) : 0L;
            long g = guestAsset != null ? Math.max(0L, guestAsset.size) : 0L;
            return h + g;
        }
    }

    enum DualInstallAction {
        INSTALL_BOTH,
        UPDATE_BOTH,
        ALIGN_PAIR,
        ALREADY_CURRENT
    }

    /**
     * Picks the newest same-tag (Host + Guest) Turnip pair matching the deduplicated variant preference
     * chain: preferredVariant -> turnipVariantFallbackOrder(recommendedVariant) -> Standard -> Banners-AIO.
     */
    static DualTurnipPair selectDualTurnipPair(List<TurnipRelease> hostReleases,
                                               List<TurnipRelease> guestReleases,
                                               String preferredVariant,
                                               String recommendedVariant) {
        if (hostReleases == null || hostReleases.isEmpty()
                || guestReleases == null || guestReleases.isEmpty()) {
            return null;
        }
        Map<String, TurnipRelease> guestByTag = new HashMap<>();
        for (TurnipRelease g : guestReleases) {
            if (g != null && g.tag != null && !g.tag.isEmpty() && !guestByTag.containsKey(g.tag)) {
                guestByTag.put(g.tag, g);
            }
        }
        if (guestByTag.isEmpty()) return null;

        String pref = preferredVariant != null ? preferredVariant.trim() : "";
        String rec = recommendedVariant != null ? recommendedVariant.trim() : "";
        Set<String> variantOrder = new LinkedHashSet<>();
        if (!pref.isEmpty()) variantOrder.add(pref);
        for (String v : turnipVariantFallbackOrder(rec)) {
            if (v != null && !v.isEmpty()) variantOrder.add(v);
        }
        variantOrder.add("Standard");
        variantOrder.add("Banners-AIO");

        String primaryWant = !pref.isEmpty() ? pref : rec;
        for (String variant : variantOrder) {
            for (TurnipRelease hostRel : hostReleases) {
                if (hostRel == null || hostRel.tag == null || hostRel.tag.isEmpty()) continue;
                TurnipRelease guestRel = guestByTag.get(hostRel.tag);
                if (guestRel == null) continue;
                TurnipAsset hostAsset = hostRel.findVariant(variant);
                TurnipAsset guestAsset = guestRel.findVariant(variant);
                if (hostAsset != null && guestAsset != null) {
                    String date = (hostRel.date != null && !hostRel.date.isEmpty())
                        ? hostRel.date
                        : (guestRel.date != null ? guestRel.date : "");
                    boolean usedFallback = !primaryWant.isEmpty() && !primaryWant.equals(variant);
                    return new DualTurnipPair(hostRel.tag, date, variant, hostAsset, guestAsset, usedFallback);
                }
            }
        }
        return null;
    }

    /**
     * Returns whether the prominent one-tap dual setup card should be offered.
     * On arm64 devices with no recommended Turnip variant (e.g. Mali / Immortalis / Xclipse /
     * PowerVR / Maleoon / unknown GPUs), suppress the card unless a Turnip driver is already
     * installed or the user explicitly picked a variant chip.
     */
    static boolean shouldOfferDualSetup(boolean isArm64, String recommendedVariant,
                                        boolean hostInstalled, boolean guestInstalled,
                                        boolean userPickedVariant) {
        if (!isArm64) return false;
        if (recommendedVariant != null && !recommendedVariant.trim().isEmpty()) return true;
        return hostInstalled || guestInstalled || userPickedVariant;
    }

    /**
     * Non-Adreno-aware overload: on positively detected non-Adreno GPUs (Mali / Immortalis /
     * Xclipse / PowerVR / Maleoon / SwiftShader), tapping a variant filter chip merely to
     * browse releases never enables the One-Tap Dual Setup CTA unless a driver is already
     * installed.
     */
    static boolean shouldOfferDualSetup(boolean isArm64, String gpuRenderer, String recommendedVariant,
                                        boolean hostInstalled, boolean guestInstalled,
                                        boolean userPickedVariant) {
        boolean explicitChoice = userPickedVariant
            && !isDetectedNonAdrenoGpu(isArm64, gpuRenderer, recommendedVariant);
        return shouldOfferDualSetup(isArm64, recommendedVariant, hostInstalled, guestInstalled, explicitChoice);
    }

    /**
     * Returns whether an auto-dual launch intent should auto-open the dual-install confirmation.
     * Requires a recognized arm64 Adreno recommended variant so non-Adreno devices never
     * auto-prompt into an incompatible install.
     */
    static boolean shouldAutoTriggerDualSetup(boolean isArm64, String recommendedVariant) {
        return isArm64 && recommendedVariant != null && !recommendedVariant.trim().isEmpty();
    }

    /**
     * Returns true when a probed GPU renderer string identifies a non-Adreno GPU on arm64 and no
     * Turnip variant is recommended.
     */
    static boolean isDetectedNonAdrenoGpu(boolean isArm64, String gpuRenderer, String recommendedVariant) {
        if (!isArm64) return false;
        if (recommendedVariant != null && !recommendedVariant.trim().isEmpty()) return false;
        if (gpuRenderer == null || gpuRenderer.trim().isEmpty()) return false;
        return !gpuRenderer.toLowerCase(Locale.US).contains("adreno");
    }

    static DualInstallAction classifyDualInstallAction(boolean hostInstalled, String hostRepo,
                                                       String hostTag, String hostVariant,
                                                       boolean guestInstalled, String guestRepo,
                                                       String guestTag, String guestVariant,
                                                       DualTurnipPair pair) {
        if (pair == null) return DualInstallAction.ALREADY_CURRENT;
        if (!hostInstalled && !guestInstalled) return DualInstallAction.INSTALL_BOTH;
        String hRepo = hostRepo != null ? hostRepo : "";
        String hTag = hostTag != null ? hostTag : "";
        String hVar = hostVariant != null ? hostVariant : "";
        String gRepo = guestRepo != null ? guestRepo : "";
        String gTag = guestTag != null ? guestTag : "";
        String gVar = guestVariant != null ? guestVariant : "";
        boolean hostDefault = hostInstalled && MirrorLogic.TURNIP_DEFAULT_REPO.equals(hRepo)
            && !hTag.isEmpty() && !hVar.isEmpty();
        boolean guestDefault = guestInstalled && MirrorLogic.TURNIP_DEFAULT_REPO.equals(gRepo)
            && !gTag.isEmpty() && !gVar.isEmpty();
        if (hostDefault && guestDefault
                && pair.tag.equals(hTag) && pair.variant.equals(hVar)
                && pair.tag.equals(gTag) && pair.variant.equals(gVar)) {
            return DualInstallAction.ALREADY_CURRENT;
        }
        if (hostDefault && guestDefault
                && hTag.equals(gTag) && hVar.equals(gVar)
                && !pair.tag.equals(hTag)) {
            return DualInstallAction.UPDATE_BOTH;
        }
        return DualInstallAction.ALIGN_PAIR;
    }
}
