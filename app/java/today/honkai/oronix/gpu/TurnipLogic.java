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
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.store.NixStoreLogic;

/**
 * Pure-JVM Turnip GPU classification, static {@code drivers.json} catalog parser,
 * JSON-driven device recommendation, Host ELF/ZIP validation, and Guest Flake command/GC-root logic
 * (zero Android or org.json dependencies).
 */
public final class TurnipLogic {
    private TurnipLogic() {}

    static final String TURNIP_DEFAULT_REPO = "The412Banner/Banners-Turnip";
    static final int TURNIP_PROBE_BYTES = 1024 * 1024;
    static final long TURNIP_MAX_BYTES = 64L * 1024 * 1024;
    static final String DRIVERS_MANIFEST_URL =
        NixStoreLogic.ORONIX_PACKAGES_RAW_BASE + "/drivers/drivers.json";

    /* ======================== 1. GPU BADGE & ICD CLASSIFICATION ======================== */

    enum HostGpuState { MISSING, BLOCKED, READY_IDLE, ACTIVE_DMABUF, RUNTIME_FAILED }
    enum GuestTurnipSource { NONE, FLAKE_TURNIP, CUSTOM_ICD }
    public enum GpuState { TURNIP_ZINK, TURNIP_VULKAN, MISSING_HOST, MISSING_GUEST, HOST_FAILED, SW_SHM }

    public static final String ORONIX_TURNIP_MARKER_NAME = ".oronix-turnip";
    static final String ORONIX_TURNIP_STORE_TOKEN = "-turnip-oronix-";
    private static final Pattern ICD_LIBRARY_PATH = Pattern.compile("\"library_path\"\\s*:\\s*\"([^\"]+)\"");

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

    public static String gpuBadgeLabel(GpuState state) {
        if (state == null) return "wl_shm";
        switch (state) {
            case TURNIP_ZINK: return "Turnip + Zink";
            case TURNIP_VULKAN: return "Turnip";
            case MISSING_HOST: return I18n.t(S.gpu_badge_missing_host);
            case MISSING_GUEST: return I18n.t(S.gpu_badge_missing_guest);
            case HOST_FAILED: return I18n.t(S.gpu_badge_host_failed);
            case SW_SHM:
            default: return "wl_shm";
        }
    }

    public static String globalGpuBannerLabel(GpuState state, boolean hostActiveDmabuf, String activeHostShortLabel) {
        if (hostActiveDmabuf && (state == GpuState.TURNIP_ZINK || state == GpuState.TURNIP_VULKAN)
                && activeHostShortLabel != null && activeHostShortLabel.startsWith("Turnip")) {
            return activeHostShortLabel;
        }
        return gpuBadgeLabel(state);
    }

    /* ======================== 2. HOST TURNIP FILENAME, ZIP & ELF VALIDATION ======================== */

    private static final Pattern SAFE_HOST_TURNIP_NAME = Pattern.compile(
        "^libvulkan_freedreno(?:-[0-9a-f]{8})?\\.so$");

    static String normalizeTurnipSha(String raw) {
        return raw == null ? "" : MirrorLogic.normalizeSha256Digest(raw);
    }

    static String hostTurnipFileName(String sha256) {
        String norm = normalizeTurnipSha(sha256);
        return norm.length() < 8 ? "libvulkan_freedreno.so" : ("libvulkan_freedreno-" + norm.substring(0, 8) + ".so");
    }

    static boolean isSafeHostTurnipFileName(String name) {
        return name != null && SAFE_HOST_TURNIP_NAME.matcher(name).matches();
    }

    /** Picks the Vulkan driver .so entry from a Host Turnip zip archive, rejecting unsafe paths. */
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
            if ("libvulkan_freedreno.so".equals(bl) && byExact == null) byExact = raw;
            if ((bl.contains("freedreno") || bl.contains("turnip") || bl.contains("vulkan")) && byHint == null) {
                byHint = raw;
            }
        }
        if (byMeta != null) return byMeta;
        if (byExact != null) return byExact;
        if (byHint != null) return byHint;
        return soCount == 1 ? onlySo : null;
    }

    /* shortcut: scans up to 1 MiB for NUL-delimited .dynstr names instead of parsing PT_DYNAMIC,
       and requires EM_AARCH64 since Oronix only supports Turnip on ARM64 Adreno. */
    static String validateHostTurnipElf(byte[] head, int len) {
        int n = head == null ? 0 : Math.min(len, head.length);
        if (n < 64 || head[0] != 0x7f || head[1] != 'E' || head[2] != 'L' || head[3] != 'F') {
            return I18n.t(S.turnip_elf_invalid);
        }
        if (head[4] != 2 || head[5] != 1) return I18n.t(S.turnip_elf_not_64le, "arm64-v8a Android");
        int eType = (head[16] & 0xff) | ((head[17] & 0xff) << 8);
        int eMachine = (head[18] & 0xff) | ((head[19] & 0xff) << 8);
        if (eType != 3) return I18n.t(S.turnip_elf_not_dyn);
        if (eMachine != 183) return I18n.t(S.turnip_elf_not_arm64, "arm64-v8a Android");
        if (containsDynstr(head, n, "libc.so.6") && !containsDynstr(head, n, "liblog.so")
                && !containsDynstr(head, n, "libnativewindow.so")) {
            return I18n.t(S.turnip_elf_host_got_linux);
        }
        boolean hasBionic = containsDynstr(head, n, "liblog.so")
            || containsDynstr(head, n, "libandroid.so")
            || containsDynstr(head, n, "libnativewindow.so")
            || (containsDynstr(head, n, "libc.so") && !containsDynstr(head, n, "libc.so.6"));
        if (!hasBionic) return I18n.t(S.turnip_elf_host_no_bionic);
        if (!containsDynstr(head, n, "HMI") && !containsDynstr(head, n, "vk_icdGetInstanceProcAddr")) {
            return I18n.t(S.turnip_elf_host_no_vulkan);
        }
        return null;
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

    static final class DeviceRules {
        final String adrenoRegex;
        final Pattern compiledAdrenoPattern;
        final List<String> nonAdrenoKeywords;
        final List<AdrenoRule> adrenoRules;
        final List<SocRule> socRules;

        DeviceRules(String adrenoRegex, List<String> nonAdrenoKeywords,
                    List<AdrenoRule> adrenoRules, List<SocRule> socRules) {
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
        }
    }

    static final class DriverAsset {
        final String variant, slug, name, url, sha256, tag, date, flakeAttr, openglDriverAttr;
        final long size;

        DriverAsset(String variant, String slug, String name, String url, String sha256,
                    long size, String tag, String date, String flakeAttr, String openglDriverAttr) {
            this.variant = nn(variant); this.slug = nn(slug); this.name = nn(name);
            this.url = nn(url); this.sha256 = nn(sha256); this.size = Math.max(0L, size);
            this.tag = nn(tag); this.date = nn(date);
            this.flakeAttr = nn(flakeAttr); this.openglDriverAttr = nn(openglDriverAttr);
        }
    }

    static final class VariantRelease {
        final String variant, tag, date, slug, flakeAttr, openglDriverAttr;
        final DriverAsset host, guest;

        VariantRelease(String variant, String tag, String date, String slug,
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

    static final class DriverCatalog {
        final int schemaVersion;
        final String upstreamRepo, generatedAt;
        final List<VariantInfo> variants;
        final Map<String, VariantInfo> variantByName;
        final DeviceRules deviceRules;
        final Map<String, VariantRelease> latest;
        final List<ReleaseEntry> releases;

        DriverCatalog(int schemaVersion, String upstreamRepo, String generatedAt,
                      List<VariantInfo> variants, DeviceRules deviceRules,
                      Map<String, VariantRelease> latest, List<ReleaseEntry> releases) {
            this.schemaVersion = schemaVersion;
            this.upstreamRepo = (upstreamRepo != null && !upstreamRepo.isEmpty()) ? upstreamRepo : TURNIP_DEFAULT_REPO;
            this.generatedAt = nn(generatedAt);
            this.variants = immList(variants);
            Map<String, VariantInfo> vMap = new LinkedHashMap<>();
            for (VariantInfo vi : this.variants) vMap.put(vi.name, vi);
            this.variantByName = Collections.unmodifiableMap(vMap);
            this.deviceRules = deviceRules;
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

        VariantRelease latestFor(String variant) { return variant != null ? latest.get(variant) : null; }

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

        DriverAsset findHostUpdate(String installedRepo, String installedTag, String installedVariant) {
            if (installedTag == null || installedTag.isEmpty() || installedVariant == null || installedVariant.isEmpty()) {
                return null;
            }
            if (!upstreamRepo.equals(installedRepo) && !TURNIP_DEFAULT_REPO.equals(installedRepo)) return null;
            VariantRelease vr = latest.get(installedVariant);
            if (vr == null || vr.host == null || vr.host.tag.isEmpty()) return null;
            return installedTag.equals(vr.host.tag) ? null : vr.host;
        }
    }

    /** Parses static {@code drivers/drivers.json} via NixStoreLogic.JsonStream (zero Android/org.json deps). */
    static DriverCatalog parseDriversCatalog(String json, boolean preferChinese) throws IOException {
        if (json == null || json.trim().isEmpty()) throw new IOException("empty drivers.json");
        NixStoreLogic.JsonStream js = new NixStoreLogic.JsonStream(
            new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
        Map<String, Object> root = asMap(readJsonValue(js, 0));
        if (root == null) throw new IOException("drivers.json root must be object");

        int schemaVersion = (int) longVal(root.get("schemaVersion"), 0L);
        if (schemaVersion != 1) throw new IOException("unsupported drivers.json schemaVersion: " + schemaVersion);
        String upstreamRepo = strVal(root.get("upstreamRepo"));
        String generatedAt = strVal(root.get("generatedAt"));

        List<VariantInfo> variants = new ArrayList<>();
        Map<String, Object> vMap = asMap(root.get("variants"));
        if (vMap != null) {
            for (Map.Entry<String, Object> e : vMap.entrySet()) {
                Map<String, Object> vo = asMap(e.getValue());
                String name = e.getKey().trim();
                if (name.isEmpty() || vo == null) continue;
                Map<String, Object> dMap = asMap(vo.get("description"));
                String en = dMap != null ? strVal(dMap.get("en")) : "";
                String zh = dMap != null ? strVal(dMap.get("zh-CN")) : "";
                String desc = preferChinese ? (!zh.isEmpty() ? zh : en) : (!en.isEmpty() ? en : zh);
                variants.add(new VariantInfo(name, strVal(vo.get("slug")), strVal(vo.get("flakeAttr")),
                    strVal(vo.get("openglDriverAttr")), desc, strList(vo.get("fallbackOrder"))));
            }
        }

        DeviceRules rules = parseDeviceRulesMap(asMap(root.get("deviceRules")));

        Map<String, VariantRelease> latest = new LinkedHashMap<>();
        Map<String, Object> lMap = asMap(root.get("latest"));
        if (lMap != null) {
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
        }

        List<ReleaseEntry> releases = new ArrayList<>();
        List<Object> rList = asList(root.get("releases"));
        if (rList != null) {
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
        }

        if (variants.isEmpty() && latest.isEmpty() && releases.isEmpty()) {
            throw new IOException("empty drivers.json catalog");
        }
        return new DriverCatalog(schemaVersion, upstreamRepo, generatedAt, variants, rules, latest, releases);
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
        return new DeviceRules(strVal(m.get("adrenoRegex")), strList(m.get("nonAdrenoKeywords")), aRules, sRules);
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

    private static Object readJsonValue(NixStoreLogic.JsonStream js, int depth) throws IOException {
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

    private static final String DEFAULT_ADRENO_REGEX = "adreno[^0-9]*([6-9][0-9]{2})";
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
        )
    );

    static String recommendTurnipVariant(String gpuRenderer, String socModel) {
        return recommendTurnipVariant(null, gpuRenderer, socModel, "", "", false);
    }

    static String recommendTurnipVariant(String gpuRenderer, String socModel,
                                         String manufacturer, String brand, boolean isOneUi) {
        return recommendTurnipVariant(null, gpuRenderer, socModel, manufacturer, brand, isOneUi);
    }

    static String recommendTurnipVariant(DeviceRules rules, String gpuRenderer, String socModel,
                                         String manufacturer, String brand, boolean isOneUi) {
        DeviceRules eff = rules != null ? rules : DEFAULT_DEVICE_RULES;
        boolean isSamsung = containsIgnoreCase(manufacturer, "samsung") || containsIgnoreCase(brand, "samsung");
        int adrenoNum = -1;
        if (gpuRenderer != null && !gpuRenderer.isEmpty()) {
            Matcher m = eff.compiledAdrenoPattern.matcher(gpuRenderer);
            if (m.find() && m.groupCount() >= 1) {
                try { adrenoNum = Integer.parseInt(m.group(1)); } catch (NumberFormatException ignored) {}
            } else {
                String gl = gpuRenderer.toLowerCase(Locale.US);
                for (String kw : eff.nonAdrenoKeywords) if (gl.contains(kw)) return "";
            }
        }
        if (adrenoNum >= 0) {
            for (AdrenoRule r : eff.adrenoRules) {
                if ((r.requireSamsung && !isSamsung) || (r.requireOneUi && !isOneUi)) continue;
                boolean match = !r.adrenoNumbers.isEmpty()
                    ? r.adrenoNumbers.contains(adrenoNum)
                    : ((r.minAdreno >= 0 || r.maxAdreno >= 0)
                        && (r.minAdreno < 0 || adrenoNum >= r.minAdreno)
                        && (r.maxAdreno < 0 || adrenoNum <= r.maxAdreno));
                if (match && !r.variant.isEmpty()) return r.variant;
            }
            return "";
        }
        if (socModel != null && !socModel.isEmpty()) {
            String s = socModel.trim().toUpperCase(Locale.US);
            for (SocRule r : eff.socRules) {
                if ((r.requireSamsung && !isSamsung) || (r.requireOneUi && !isOneUi)) continue;
                for (String p : r.prefixes) if (s.startsWith(p) && !r.variant.isEmpty()) return r.variant;
            }
        }
        return "";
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

    static List<String> variantFallbackOrder(DriverCatalog catalog, String recommended) {
        if (recommended == null || recommended.trim().isEmpty()) return Collections.emptyList();
        String rec = recommended.trim();
        if (catalog != null) {
            VariantInfo vi = catalog.findVariant(rec);
            if (vi != null && !vi.fallbackOrder.isEmpty()) return vi.fallbackOrder;
        }
        if ("8G2-OneUI".equals(rec)) return Collections.unmodifiableList(Arrays.asList("8G2-OneUI", "Standard", "Banners-AIO"));
        if ("710-720-Test".equals(rec)) return Collections.unmodifiableList(Arrays.asList("710-720-Test", "Standard"));
        if ("A8xx".equals(rec)) return Collections.unmodifiableList(Arrays.asList("A8xx", "Banners-AIO"));
        if ("Standard".equals(rec)) return Collections.unmodifiableList(Arrays.asList("Standard", "Banners-AIO"));
        Set<String> out = new LinkedHashSet<>(Arrays.asList(rec, "Standard", "Banners-AIO"));
        return Collections.unmodifiableList(new ArrayList<>(out));
    }

    static String pickDefaultVariant(DriverCatalog catalog, String installedVariant,
                                     String recommendedVariant, List<String> availableVariants) {
        if (availableVariants == null || availableVariants.isEmpty()) return "";
        if (installedVariant != null && !installedVariant.isEmpty() && availableVariants.contains(installedVariant)) {
            return installedVariant;
        }
        for (String cand : variantFallbackOrder(catalog, recommendedVariant)) {
            if (availableVariants.contains(cand)) return cand;
        }
        return "";
    }

    private static boolean containsIgnoreCase(String haystack, String needle) {
        return haystack != null && haystack.toLowerCase(Locale.US).contains(needle.toLowerCase(Locale.US));
    }

    /* ======================== 5. GUEST FLAKE COMMANDS & GC-ROOT PARSING ======================== */

    private static final Pattern VALID_OPENGL_DRIVER_ATTR = Pattern.compile("^opengl-driver-turnip-[a-z0-9-]+$");
    private static final Pattern SPLIT_VERSION_TAG = Pattern.compile("-(v[0-9]|\\d+\\.\\d+|\\d{4}-\\d{2}-\\d{2}|\\d{8})");
    private static final List<String> KNOWN_SLUGS_LONGEST_FIRST = Arrays.asList(
        "710-720-test", "banners-aio", "8g2-oneui", "standard", "a8xx");

    public static boolean isValidOpenGlDriverAttr(String attr) {
        return attr != null && attr.length() <= 64 && VALID_OPENGL_DRIVER_ATTR.matcher(attr).matches();
    }

    public static String buildFlakeOpenGlDriverInstallCmd(String safeId, String flakeRef, String openglDriverAttr) {
        if (safeId == null || safeId.trim().isEmpty()) throw new IllegalArgumentException("invalid safeId");
        String cleanRef = NixStoreLogic.normalizeFlakeUrl(flakeRef);
        if (cleanRef.isEmpty()) throw new IllegalArgumentException("invalid flakeRef");
        if (!isValidOpenGlDriverAttr(openglDriverAttr)) {
            throw new IllegalArgumentException("invalid openglDriverAttr: " + openglDriverAttr);
        }
        return buildOpenGlDriverGcCmd(safeId, GuestConfigLogic.shQuote(cleanRef + "#" + openglDriverAttr));
    }

    public static String buildResetOpenGlDriverToMesaCmd(String safeId) {
        if (safeId == null || safeId.trim().isEmpty()) throw new IllegalArgumentException("invalid safeId");
        return buildOpenGlDriverGcCmd(safeId, "path:" + MirrorLogic.FLAKE_DIR_PATH + "#opengl-driver");
    }

    private static String buildOpenGlDriverGcCmd(String safeId, String buildTarget) {
        String gcDir = GuestConfigLogic.shQuote(MirrorLogic.NIX_GCROOTS_ROOT + "/" + safeId);
        return "set -eu\n"
            + NixStoreLogic.NIX_ENV_PREFIX + "\n"
            + "GC=" + gcDir + "\n"
            + "mkdir -p \"$GC\"\n"
            + "OUT=$(nix build --max-jobs 1 --no-link --print-out-paths " + buildTarget + ")\n"
            + "set -- $OUT\n"
            + "[ \"$#\" -eq 1 ] || { echo \"unexpected nix build outputs: $#\" >&2; exit 1; }\n"
            + "ln -sfn \"$1\" \"$GC/opengl-driver\"\n";
    }

    public static final class InstalledGuestInfo {
        final String slug, tag;
        public final boolean isFlakeTurnip;

        InstalledGuestInfo(String slug, String tag, boolean isFlakeTurnip) {
            this.slug = nn(slug); this.tag = nn(tag); this.isFlakeTurnip = isFlakeTurnip;
        }

        String variantName(DriverCatalog catalog) {
            if (slug.isEmpty()) return "";
            if (catalog != null) {
                VariantInfo vi = catalog.findVariantBySlug(slug);
                if (vi != null && !vi.name.isEmpty()) return vi.name;
            }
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
            return !tag.isEmpty() ? tag : "Turnip";
        }
    }

    static InstalledGuestInfo parseInstalledGuestTurnipFromStorePath(String storePath) {
        if (storePath == null || storePath.trim().isEmpty()) return null;
        String s = storePath.trim();
        if (!s.startsWith("/nix/store/")) return null;
        int afterStore = "/nix/store/".length();
        int nextSlash = s.indexOf('/', afterStore);
        String entry = nextSlash > afterStore ? s.substring(afterStore, nextSlash) : s.substring(afterStore);

        int flakeIdx = entry.indexOf(MirrorLogic.EXTERNAL_TURNIP_GL_TOKEN);
        if (flakeIdx >= 0) {
            String rest = entry.substring(flakeIdx + MirrorLogic.EXTERNAL_TURNIP_GL_TOKEN.length());
            if (rest.isEmpty()) return null;
            String[] split = splitSlugAndTag(rest);
            return new InstalledGuestInfo(split[0], split[1], true);
        }
        int legacyIdx = entry.indexOf(ORONIX_TURNIP_STORE_TOKEN);
        if (legacyIdx >= 0) {
            String rest = entry.substring(legacyIdx + ORONIX_TURNIP_STORE_TOKEN.length());
            if (rest.isEmpty()) return null;
            if ("local".equals(rest)) return new InstalledGuestInfo("", "local", false);
            String[] split = splitSlugAndTag(rest);
            return new InstalledGuestInfo(split[0], split[1], false);
        }
        return null;
    }

    private static String[] splitSlugAndTag(String rest) {
        Matcher m = SPLIT_VERSION_TAG.matcher(rest);
        if (m.find() && m.start() > 0) {
            return new String[]{ rest.substring(0, m.start()), rest.substring(m.start() + 1) };
        }
        for (String known : KNOWN_SLUGS_LONGEST_FIRST) {
            if (rest.equals(known)) return new String[]{ known, "" };
            if (rest.startsWith(known + "-") && rest.length() > known.length() + 1) {
                return new String[]{ known, rest.substring(known.length() + 1) };
            }
        }
        int lastDash = rest.lastIndexOf('-');
        if (lastDash > 0 && lastDash + 1 < rest.length()) {
            return new String[]{ rest.substring(0, lastDash), rest.substring(lastDash + 1) };
        }
        return new String[]{ rest, "" };
    }
}
