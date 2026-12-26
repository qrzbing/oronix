package today.honkai.oronix.gpu;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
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

/**
 * Pure-JVM engine for {@code Era-Nova/oronix-gpu} Catalog v2 and Oronix Driver Spec v1
 * (zero Android dependencies, zero org.json dependencies).
 *
 * <p>Provides:
 * <ul>
 *   <li>Pinned ECDSA P-256 ({@code SHA256withECDSA}) catalog signature verification</li>
 *   <li>Official release URL &amp; closed safe GPU environment variable allowlists</li>
 *   <li>{@link JsonStream}-based parsers for {@code catalog/v2/index.json}, offline
 *       {@code rules-seed.json}, and Spec v1 {@code oronix-driver.json}</li>
 *   <li>Data-driven device rule matching with exact parity to {@code scripts/match_device.py}</li>
 *   <li>Guest pack path &amp; ICD JSON materialization, logical-channel update resolution,
 *       and unified one-tap GPU setup/sync planning</li>
 * </ul>
 */
public final class GpuCatalogLogic {
    private GpuCatalogLogic() {}

    /* ======================== 1. TRUST, URL & PACK CONSTANTS ======================== */

    public static final int CATALOG_SCHEMA_VERSION = 2;
    public static final int PACK_SCHEMA_VERSION = 1;

    public static final String CATALOG_PUBKEY_K1_SPKI_B64 =
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEbpobz9ReiX/YOJHl9pXDEP8wUdF9XBbdWCvzp0YuIUSATr6yxmCYiHGA60PGgjUyBMMpxyJzF/xd+FzM8dQyCw==";
    public static final String CATALOG_PUBKEY_K2_SPKI_B64 =
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE4Aa/RUr91rbsR7iZ6uuIz8mxh2Eoxe4nc82mGngb9QZdqsIuNmCU/ao2PFAyvrwJkROJ/hby2NtgqHUXX6tfWw==";
    public static final List<String> PINNED_CATALOG_PUBKEYS_SPKI_B64 = Collections.unmodifiableList(
        Arrays.asList(CATALOG_PUBKEY_K1_SPKI_B64, CATALOG_PUBKEY_K2_SPKI_B64));

    public static final String OFFICIAL_CATALOG_INDEX_URL =
        "https://raw.githubusercontent.com/Era-Nova/oronix-gpu/main/catalog/v2/index.json";
    public static final String OFFICIAL_CATALOG_SIG_URL =
        "https://raw.githubusercontent.com/Era-Nova/oronix-gpu/main/catalog/v2/index.json.sig";
    public static final String OFFICIAL_RELEASE_PREFIX =
        "https://github.com/Era-Nova/oronix-gpu/releases/download/";

    public static final int MAX_CATALOG_BYTES = 2 * 1024 * 1024;
    public static final long MAX_PACK_BYTES = 128L * 1024L * 1024L;
    public static final int MAX_PACK_ENTRIES = 32;

    public static final String GUEST_GPU_MOUNT_POINT = "/run/oronix/gpu";
    public static final String GUEST_GPU_CURRENT_ICD = "/run/oronix/gpu/current/icd.json";
    public static final List<String> REQUIRED_WSI_SENTINEL_LIBS = Collections.unmodifiableList(
        Arrays.asList(
            "libdrm.so.2",
            "libwayland-client.so.0",
            "libxcb-dri3.so.0",
            "libX11-xcb.so.1",
            "libxshmfence.so.1"
        ));

    public static final String TARGET_HOST = "host";
    public static final String TARGET_GUEST = "guest";
    public static final String TARGET_UNIFIED = "unified";

    public static final List<String> SAFE_GPU_ENV_PREFIXES = Collections.unmodifiableList(
        Arrays.asList(
            "TU_",
            "FD_",
            "IR3_",
            "PAN_",
            "PANVK_",
            "PANFROST_",
            "RADV_",
            "MESA_VK_",
            "MESA_SHADER_",
            "ZINK_",
            "DRI_"
        ));
    public static final Set<String> SAFE_GPU_ENV_EXACT = Collections.unmodifiableSet(
        new LinkedHashSet<>(Collections.singletonList("VK_LOADER_DEBUG")));

    private static final Pattern ENV_KEY_RE = Pattern.compile("^[A-Z][A-Z0-9_]{1,63}$");
    private static final Pattern ENV_VAL_RE = Pattern.compile("^[A-Za-z0-9_.,:/=+-]{1,256}$");
    private static final Pattern HEX64_RE = Pattern.compile("^[0-9a-f]{64}$");
    private static final Pattern SEMVER_RE = Pattern.compile("^[0-9]+\\.[0-9]+\\.[0-9]+$");
    private static final Pattern MIN_GLIBC_RE = Pattern.compile("^[0-9]+\\.[0-9]+(\\.[0-9]+)?$");
    private static final Pattern PACK_ID_RE = Pattern.compile("^[a-z0-9][a-z0-9._-]{2,95}$");
    private static final Pattern FAMILY_ID_RE = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,23}$");
    private static final Pattern CHANNEL_ID_RE = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,23}/[a-z0-9][a-z0-9._-]{0,47}$");
    private static final Pattern VULKAN_LIB_NAME_RE = Pattern.compile("^libvulkan_[a-z0-9_]+\\.so$");
    private static final Pattern HOST_LIB_PATH_RE = Pattern.compile("^host/libvulkan_[a-z0-9_]+\\.so$");
    private static final Pattern GUEST_LIB_PATH_RE = Pattern.compile("^guest/lib/libvulkan_[a-z0-9_]+\\.so$");
    private static final Pattern B64_SINGLE_LINE_RE = Pattern.compile("^[A-Za-z0-9+/]+={0,2}$");

    private static final int MAX_REGEX_LEN = 256;
    private static final BigInteger P256_ORDER = new BigInteger(
        "FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16);

    /* ======================== 2. ECDSA P-256 VERIFICATION ======================== */

    /**
     * Validates that {@code der} is a strictly canonical ASN.1 DER-encoded ECDSA P-256 signature
     * ({@code SEQUENCE { INTEGER r, INTEGER s }}) with short-form minimal lengths, minimal positive
     * integer encodings, {@code 0 < r < n}, {@code 0 < s < n}, and zero trailing bytes.
     */
    public static boolean isCanonicalP256DerSignature(byte[] der) {
        if (der == null || der.length < 8 || der.length > 72) return false;
        if ((der[0] & 0xff) != 0x30) return false;
        int seqLen = der[1] & 0xff;
        if ((seqLen & 0x80) != 0 || 2 + seqLen != der.length) return false;
        int pos = validateDerP256Scalar(der, 2);
        if (pos < 0) return false;
        pos = validateDerP256Scalar(der, pos);
        return pos == der.length;
    }

    private static int validateDerP256Scalar(byte[] der, int pos) {
        if (pos + 2 > der.length || (der[pos] & 0xff) != 0x02) return -1;
        int len = der[pos + 1] & 0xff;
        if ((len & 0x80) != 0 || len < 1 || len > 33) return -1;
        int valStart = pos + 2;
        if (valStart + len > der.length) return -1;
        int first = der[valStart] & 0xff;
        if ((first & 0x80) != 0) return -1;
        if (len > 1 && first == 0x00 && ((der[valStart + 1] & 0x80) == 0)) return -1;
        if (len == 33 && first != 0x00) return -1;
        BigInteger scalar = new BigInteger(1, Arrays.copyOfRange(der, valStart, valStart + len));
        if (scalar.signum() <= 0 || scalar.compareTo(P256_ORDER) >= 0) return -1;
        return valStart + len;
    }

    /**
     * Verifies a detached Base64 ASN.1 DER {@code SHA256withECDSA} signature over the exact
     * UTF-8 bytes of {@code catalog/v2/index.json} against the pinned Era-Nova P-256 keys.
     */
    public static boolean verifyCatalogSignature(byte[] indexUtf8Bytes, String sigBase64) {
        return verifyCatalogSignature(indexUtf8Bytes, sigBase64, PINNED_CATALOG_PUBKEYS_SPKI_B64);
    }

    /**
     * Verifies a detached Base64 ASN.1 DER {@code SHA256withECDSA} signature against a caller-provided
     * list of X.509 SubjectPublicKeyInfo (SPKI) Base64-encoded EC P-256 public keys.
     */
    public static boolean verifyCatalogSignature(byte[] indexUtf8Bytes,
                                                 String sigBase64,
                                                 List<String> spkiBase64Keys) {
        if (indexUtf8Bytes == null || indexUtf8Bytes.length == 0 || indexUtf8Bytes.length > MAX_CATALOG_BYTES) {
            return false;
        }
        if (sigBase64 == null || sigBase64.length() > 1024 || spkiBase64Keys == null || spkiBase64Keys.isEmpty()) {
            return false;
        }
        for (int i = 0; i < sigBase64.length(); i++) {
            char c = sigBase64.charAt(i);
            if ((c < 0x20 && c != '\n' && c != '\r' && c != '\t') || c >= 0x7f) {
                return false;
            }
        }
        String trimmedSig = sigBase64.trim();
        if (trimmedSig.isEmpty() || trimmedSig.length() > 512
                || (trimmedSig.length() % 4) != 0
                || !B64_SINGLE_LINE_RE.matcher(trimmedSig).matches()) {
            return false;
        }
        final byte[] derSig;
        try {
            derSig = Base64.getDecoder().decode(trimmedSig);
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (!Base64.getEncoder().encodeToString(derSig).equals(trimmedSig)) {
            return false;
        }
        if (!isCanonicalP256DerSignature(derSig)) {
            return false;
        }

        final KeyFactory kf;
        try {
            kf = KeyFactory.getInstance("EC");
        } catch (GeneralSecurityException e) {
            return false;
        }

        for (String spkiB64 : spkiBase64Keys) {
            if (spkiB64 == null) continue;
            String cleanKey = spkiB64.trim();
            if (cleanKey.isEmpty() || !B64_SINGLE_LINE_RE.matcher(cleanKey).matches()) continue;
            try {
                byte[] spkiBytes = Base64.getDecoder().decode(cleanKey);
                PublicKey pubKey = kf.generatePublic(new X509EncodedKeySpec(spkiBytes));
                Signature verifier = Signature.getInstance("SHA256withECDSA");
                verifier.initVerify(pubKey);
                verifier.update(indexUtf8Bytes);
                if (verifier.verify(derSig)) {
                    return true;
                }
            } catch (GeneralSecurityException | IllegalArgumentException ignored) {
                /* Try next pinned key */
            }
        }
        return false;
    }

    /* ======================== 3. URL, SHA-256 & SAFE ENV VALIDATION ======================== */

    public static boolean isValidSha256Hex(String sha256) {
        return sha256 != null && HEX64_RE.matcher(sha256).matches();
    }

    public static boolean isOfficialGpuReleaseUrl(String url) {
        if (url == null || url.length() <= OFFICIAL_RELEASE_PREFIX.length() || url.length() > 1024) {
            return false;
        }
        if (!url.startsWith(OFFICIAL_RELEASE_PREFIX)) return false;
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c <= ' ' || c == 0x7f || c == '\\' || c == '@' || c == '?' || c == '#') {
                return false;
            }
        }
        String lower = url.toLowerCase(Locale.US);
        if (lower.contains("..") || lower.contains("%2e") || lower.contains("%2f") || lower.contains("%5c")) {
            return false;
        }
        String rest = url.substring(OFFICIAL_RELEASE_PREFIX.length());
        int slash = rest.indexOf('/');
        if (slash <= 0 || slash == rest.length() - 1) return false;
        if (rest.contains("//")) return false;
        for (String seg : rest.split("/", -1)) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) return false;
        }
        try {
            URI u = URI.create(url);
            return "https".equals(u.getScheme())
                && "github.com".equals(u.getHost())
                && u.getUserInfo() == null
                && u.getPort() == -1
                && u.getRawQuery() == null
                && u.getRawFragment() == null
                && u.getRawPath() != null
                && u.getRawPath().startsWith("/Era-Nova/oronix-gpu/releases/download/");
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public static boolean isSafeGpuEnvKey(String key) {
        if (key == null || !ENV_KEY_RE.matcher(key).matches()) return false;
        if (SAFE_GPU_ENV_EXACT.contains(key)) return true;
        for (String prefix : SAFE_GPU_ENV_PREFIXES) {
            if (key.startsWith(prefix)) return true;
        }
        return false;
    }

    public static boolean isSafeGpuEnvValue(String value) {
        return value != null && ENV_VAL_RE.matcher(value).matches();
    }

    /** Filters an environment map through the closed safe GPU env-var allowlist. */
    public static Map<String, String> filterSafeGpuEnv(Map<String, String> raw) {
        if (raw == null || raw.isEmpty()) return Collections.emptyMap();
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : raw.entrySet()) {
            String k = e.getKey();
            String v = e.getValue();
            if (isSafeGpuEnvKey(k) && isSafeGpuEnvValue(v)) {
                out.put(k, v);
            }
        }
        return out.isEmpty() ? Collections.emptyMap() : Collections.unmodifiableMap(out);
    }

    /**
     * Resolves merged, closed-allowlist-filtered Guest GPU environment variables in precedence order:
     * family {@code defaultGuestEnv} &lt; channel {@code guestEnv} &lt; channel quirks &lt; {@code extraQuirkIds}.
     */
    public static Map<String, String> resolveEffectiveGuestEnv(CatalogV2 catalog,
                                                               String channelId,
                                                               List<String> extraQuirkIds) {
        if (catalog == null) return Collections.emptyMap();
        Map<String, String> merged = new LinkedHashMap<>();
        GpuChannel ch = catalog.channel(channelId);
        if (ch != null) {
            GpuFamily fam = catalog.family(ch.family);
            if (fam != null) merged.putAll(fam.defaultGuestEnv);
            merged.putAll(ch.guestEnv);
            for (String qid : ch.quirks) {
                GpuQuirk q = catalog.quirk(qid);
                if (q != null) merged.putAll(q.guestEnv);
            }
        }
        if (extraQuirkIds != null) {
            for (String qid : extraQuirkIds) {
                GpuQuirk q = catalog.quirk(qid);
                if (q != null) merged.putAll(q.guestEnv);
            }
        }
        return filterSafeGpuEnv(merged);
    }

    /* ======================== 4. DATA MODELS ======================== */

    public static final class HostPolicy {
        public static final HostPolicy DEFAULT = new HostPolicy(false, false);

        public final boolean autoSysVkEligible;
        public final boolean preferSysVkBeforeCustomHost;

        public HostPolicy(boolean autoSysVkEligible, boolean preferSysVkBeforeCustomHost) {
            this.autoSysVkEligible = autoSysVkEligible;
            this.preferSysVkBeforeCustomHost = preferSysVkBeforeCustomHost;
        }
    }

    public static final class GpuFamily {
        public final String id;
        public final String displayNameEn;
        public final String displayNameZh;
        public final String hostBackend;
        public final HostPolicy hostPolicy;
        public final String hostLibPrefix;
        public final String guestLibName;
        public final String icdFileName;
        public final List<String> kernelDevices;
        public final List<String> requiredHostCaps;
        public final Map<String, String> defaultGuestEnv;

        public GpuFamily(String id,
                         String displayNameEn,
                         String displayNameZh,
                         String hostBackend,
                         HostPolicy hostPolicy,
                         String hostLibPrefix,
                         String guestLibName,
                         String icdFileName,
                         List<String> kernelDevices,
                         List<String> requiredHostCaps,
                         Map<String, String> defaultGuestEnv) {
            this.id = nn(id);
            this.displayNameEn = nn(displayNameEn);
            this.displayNameZh = nn(displayNameZh);
            this.hostBackend = nn(hostBackend);
            this.hostPolicy = hostPolicy != null ? hostPolicy : HostPolicy.DEFAULT;
            this.hostLibPrefix = nn(hostLibPrefix);
            this.guestLibName = nn(guestLibName);
            this.icdFileName = nn(icdFileName);
            this.kernelDevices = immList(kernelDevices);
            this.requiredHostCaps = immList(requiredHostCaps);
            this.defaultGuestEnv = filterSafeGpuEnv(defaultGuestEnv);
        }

        public String displayName(boolean isChinese) {
            return (isChinese && !displayNameZh.isEmpty()) ? displayNameZh : displayNameEn;
        }
    }

    public static final class GpuChannel {
        public final String id;
        public final String family;
        public final String slug;
        public final String displayName;
        public final String descriptionEn;
        public final String descriptionZh;
        public final String status;
        public final String yankReason;
        public final boolean experimental;
        public final List<String> targets;
        public final List<String> fallbackChannels;
        public final Map<String, String> guestEnv;
        public final List<String> quirks;
        public final String latestReleaseId;
        public final List<String> releaseIds;

        public GpuChannel(String id,
                          String family,
                          String slug,
                          String displayName,
                          String descriptionEn,
                          String descriptionZh,
                          String status,
                          String yankReason,
                          boolean experimental,
                          List<String> targets,
                          List<String> fallbackChannels,
                          Map<String, String> guestEnv,
                          List<String> quirks,
                          String latestReleaseId,
                          List<String> releaseIds) {
            this.id = nn(id);
            this.family = nn(family);
            this.slug = nn(slug);
            this.displayName = nn(displayName);
            this.descriptionEn = nn(descriptionEn);
            this.descriptionZh = nn(descriptionZh);
            this.status = nn(status);
            this.yankReason = nn(yankReason);
            this.experimental = experimental;
            this.targets = immList(targets);
            this.fallbackChannels = immList(fallbackChannels);
            this.guestEnv = filterSafeGpuEnv(guestEnv);
            this.quirks = immList(quirks);
            this.latestReleaseId = nn(latestReleaseId);
            this.releaseIds = immList(releaseIds);
        }

        public boolean isYanked() {
            return "yanked".equalsIgnoreCase(status);
        }

        public boolean supportsTarget(String target) {
            if (target == null || target.isEmpty()) return !targets.isEmpty();
            for (String t : targets) {
                if (target.equalsIgnoreCase(t)) return true;
            }
            return false;
        }

        public String description(boolean isChinese) {
            return (isChinese && !descriptionZh.isEmpty()) ? descriptionZh : descriptionEn;
        }
    }

    public static final class GpuQuirk {
        public final String id;
        public final Boolean autoSysVkEligibleOverride;
        public final Boolean preferSysVkBeforeCustomHostOverride;
        public final Map<String, String> guestEnv;
        public final int minHostVersionCode;
        public final String noticeEn;
        public final String noticeZh;

        public GpuQuirk(String id,
                        Boolean autoSysVkEligibleOverride,
                        Boolean preferSysVkBeforeCustomHostOverride,
                        Map<String, String> guestEnv,
                        int minHostVersionCode,
                        String noticeEn,
                        String noticeZh) {
            this.id = nn(id);
            this.autoSysVkEligibleOverride = autoSysVkEligibleOverride;
            this.preferSysVkBeforeCustomHostOverride = preferSysVkBeforeCustomHostOverride;
            this.guestEnv = filterSafeGpuEnv(guestEnv);
            this.minHostVersionCode = Math.max(0, minHostVersionCode);
            this.noticeEn = nn(noticeEn);
            this.noticeZh = nn(noticeZh);
        }

        public String notice(boolean isChinese) {
            return (isChinese && !noticeZh.isEmpty()) ? noticeZh : noticeEn;
        }
    }

    public static final class DeviceRuleWhen {
        public final boolean allOf;
        public final String rendererRegex;
        public final List<Integer> adrenoExact;
        public final int adrenoRangeMin;
        public final int adrenoRangeMax;
        public final List<String> socPrefixes;
        public final List<String> manufacturers;
        public final Boolean requireOneUi;
        public final List<String> kernelDevicesPresent;

        public DeviceRuleWhen(boolean allOf,
                              String rendererRegex,
                              List<Integer> adrenoExact,
                              int adrenoRangeMin,
                              int adrenoRangeMax,
                              List<String> socPrefixes,
                              List<String> manufacturers,
                              Boolean requireOneUi,
                              List<String> kernelDevicesPresent) {
            this.allOf = allOf;
            this.rendererRegex = nn(rendererRegex);
            this.adrenoExact = immList(adrenoExact);
            this.adrenoRangeMin = adrenoRangeMin;
            this.adrenoRangeMax = adrenoRangeMax;
            this.socPrefixes = immList(socPrefixes);
            this.manufacturers = immList(manufacturers);
            this.requireOneUi = requireOneUi;
            this.kernelDevicesPresent = immList(kernelDevicesPresent);
        }

        public boolean hasAdrenoRange() {
            return adrenoRangeMin >= 0 && adrenoRangeMax >= adrenoRangeMin;
        }
    }

    public static final class DeviceRule {
        public final String id;
        public final String action;
        public final DeviceRuleWhen when;
        public final String channel;
        public final List<String> quirks;
        public final String reasonEn;
        public final String reasonZh;

        public DeviceRule(String id,
                          String action,
                          DeviceRuleWhen when,
                          String channel,
                          List<String> quirks,
                          String reasonEn,
                          String reasonZh) {
            this.id = nn(id);
            this.action = nn(action);
            this.when = when;
            this.channel = nn(channel);
            this.quirks = immList(quirks);
            this.reasonEn = nn(reasonEn);
            this.reasonZh = nn(reasonZh);
        }
    }

    public static final class ReleaseAsset {
        public final String name;
        public final String url;
        public final String sha256;
        public final long size;
        public final int minApi;
        public final boolean needsLibHardware;
        public final String minGlibc;

        public ReleaseAsset(String name,
                            String url,
                            String sha256,
                            long size,
                            int minApi,
                            boolean needsLibHardware,
                            String minGlibc) {
            this.name = nn(name);
            this.url = nn(url);
            this.sha256 = nn(sha256);
            this.size = size;
            this.minApi = Math.max(0, minApi);
            this.needsLibHardware = needsLibHardware;
            this.minGlibc = nn(minGlibc);
        }
    }

    public static final class ReleaseProvenance {
        public final String recipeId;
        public final String kind;
        public final String upstreamRepo;
        public final String upstreamTag;
        public final String upstreamRef;
        public final String mesaCommit;
        public final String releaseTag;

        public ReleaseProvenance(String recipeId,
                                 String kind,
                                 String upstreamRepo,
                                 String upstreamTag,
                                 String upstreamRef,
                                 String mesaCommit,
                                 String releaseTag) {
            this.recipeId = nn(recipeId);
            this.kind = nn(kind);
            this.upstreamRepo = nn(upstreamRepo);
            this.upstreamTag = nn(upstreamTag);
            this.upstreamRef = nn(upstreamRef);
            this.mesaCommit = nn(mesaCommit);
            this.releaseTag = nn(releaseTag);
        }
    }

    public static final class ReleaseEntry {
        public final String id;
        public final String channel;
        public final String tag;
        public final String date;
        public final String status;
        public final String yankReason;
        public final int minHostVersionCode;
        public final String vulkanApiVersion;
        public final ReleaseProvenance provenance;
        public final ReleaseAsset host;
        public final ReleaseAsset guest;
        public final ReleaseAsset unified;

        public ReleaseEntry(String id,
                            String channel,
                            String tag,
                            String date,
                            String status,
                            String yankReason,
                            int minHostVersionCode,
                            String vulkanApiVersion,
                            ReleaseProvenance provenance,
                            ReleaseAsset host,
                            ReleaseAsset guest,
                            ReleaseAsset unified) {
            this.id = nn(id);
            this.channel = nn(channel);
            this.tag = nn(tag);
            this.date = nn(date);
            this.status = status != null && !status.isEmpty() ? status : "available";
            this.yankReason = nn(yankReason);
            this.minHostVersionCode = Math.max(0, minHostVersionCode);
            this.vulkanApiVersion = nn(vulkanApiVersion);
            this.provenance = provenance;
            this.host = host;
            this.guest = guest;
            this.unified = unified;
        }

        public boolean isYanked() {
            return "yanked".equalsIgnoreCase(status);
        }

        public ReleaseAsset assetForTarget(String target) {
            if (TARGET_HOST.equalsIgnoreCase(target)) {
                return host != null ? host : unified;
            }
            if (TARGET_GUEST.equalsIgnoreCase(target)) {
                return guest != null ? guest : unified;
            }
            if (TARGET_UNIFIED.equalsIgnoreCase(target)) {
                return unified;
            }
            if (unified != null) return unified;
            return host != null ? host : guest;
        }
    }

    public static final class CatalogV2 {
        public final int schemaVersion;
        public final long catalogSeq;
        public final String generatedAt;
        public final int minHostVersionCode;
        public final String officialReleasePrefix;
        public final Map<String, GpuFamily> families;
        public final Map<String, GpuChannel> channels;
        public final Map<String, GpuQuirk> quirks;
        public final String adrenoRegex;
        public final List<DeviceRule> deviceRules;
        public final Map<String, ReleaseEntry> releases;

        public CatalogV2(int schemaVersion,
                         long catalogSeq,
                         String generatedAt,
                         int minHostVersionCode,
                         String officialReleasePrefix,
                         Map<String, GpuFamily> families,
                         Map<String, GpuChannel> channels,
                         Map<String, GpuQuirk> quirks,
                         String adrenoRegex,
                         List<DeviceRule> deviceRules,
                         Map<String, ReleaseEntry> releases) {
            this.schemaVersion = schemaVersion;
            this.catalogSeq = Math.max(0L, catalogSeq);
            this.generatedAt = nn(generatedAt);
            this.minHostVersionCode = Math.max(0, minHostVersionCode);
            this.officialReleasePrefix = nn(officialReleasePrefix);
            this.families = immMap(families);
            this.channels = immMap(channels);
            this.quirks = immMap(quirks);
            this.adrenoRegex = nn(adrenoRegex);
            this.deviceRules = immList(deviceRules);
            this.releases = immMap(releases);
        }

        public boolean isRulesSeedOnly() {
            return releases.isEmpty() && generatedAt.isEmpty();
        }

        public GpuFamily family(String familyId) {
            return familyId != null ? families.get(familyId) : null;
        }

        public GpuChannel channel(String channelId) {
            return channelId != null ? channels.get(channelId) : null;
        }

        public GpuQuirk quirk(String quirkId) {
            return quirkId != null ? quirks.get(quirkId) : null;
        }

        public ReleaseEntry release(String releaseId) {
            return releaseId != null ? releases.get(releaseId) : null;
        }

        public List<ReleaseEntry> releasesForChannel(String channelId) {
            GpuChannel ch = channel(channelId);
            if (ch == null) return Collections.emptyList();
            List<ReleaseEntry> out = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (String rid : ch.releaseIds) {
                ReleaseEntry re = releases.get(rid);
                if (re != null && seen.add(rid)) out.add(re);
            }
            return Collections.unmodifiableList(out);
        }
    }

    /* ======================== 5. SPEC V1 PACK MANIFEST MODELS ======================== */

    public static final class PackUpstream {
        public final String repo;
        public final String tag;
        public final String sourceUrl;

        public PackUpstream(String repo, String tag, String sourceUrl) {
            this.repo = nn(repo);
            this.tag = nn(tag);
            this.sourceUrl = nn(sourceUrl);
        }
    }

    public static final class PackHostSection {
        public final String libraryPath;
        public final String soname;
        public final String sha256;
        public final int minApi;
        public final List<String> entryPoints;
        public final boolean needsLibHardware;

        public PackHostSection(String libraryPath,
                               String soname,
                               String sha256,
                               int minApi,
                               List<String> entryPoints,
                               boolean needsLibHardware) {
            this.libraryPath = nn(libraryPath);
            this.soname = nn(soname);
            this.sha256 = nn(sha256);
            this.minApi = minApi;
            this.entryPoints = immList(entryPoints);
            this.needsLibHardware = needsLibHardware;
        }
    }

    public static final class PackGuestSection {
        public final String icdJsonPath;
        public final String libraryPath;
        public final String soname;
        public final String sha256;
        public final String minGlibc;
        public final String runpath;
        public final List<String> entryPoints;

        public PackGuestSection(String icdJsonPath,
                                String libraryPath,
                                String soname,
                                String sha256,
                                String minGlibc,
                                String runpath,
                                List<String> entryPoints) {
            this.icdJsonPath = nn(icdJsonPath);
            this.libraryPath = nn(libraryPath);
            this.soname = nn(soname);
            this.sha256 = nn(sha256);
            this.minGlibc = nn(minGlibc);
            this.runpath = nn(runpath);
            this.entryPoints = immList(entryPoints);
        }
    }

    public static final class PackManifest {
        public final int schemaVersion;
        public final String id;
        public final String family;
        public final String channel;
        public final String target;
        public final String arch;
        public final String version;
        public final String vulkanApiVersion;
        public final String license;
        public final PackUpstream upstream;
        public final PackHostSection host;
        public final PackGuestSection guest;

        public PackManifest(int schemaVersion,
                            String id,
                            String family,
                            String channel,
                            String target,
                            String arch,
                            String version,
                            String vulkanApiVersion,
                            String license,
                            PackUpstream upstream,
                            PackHostSection host,
                            PackGuestSection guest) {
            this.schemaVersion = schemaVersion;
            this.id = nn(id);
            this.family = nn(family);
            this.channel = nn(channel);
            this.target = nn(target);
            this.arch = nn(arch);
            this.version = nn(version);
            this.vulkanApiVersion = nn(vulkanApiVersion);
            this.license = nn(license);
            this.upstream = upstream;
            this.host = host;
            this.guest = guest;
        }
    }

    /* ======================== 6. JSONSTREAM PARSERS ======================== */

    /**
     * Parses either a full {@code catalog/v2/index.json} or a compact offline
     * {@code rules-seed.json} using {@link JsonStream}.
     *
     * <p>Enforces {@code schemaVersion == 2}, {@code officialReleasePrefix}, and filters out
     * any release artifact whose URL fails {@link #isOfficialGpuReleaseUrl(String)}, SHA-256
     * fails {@link #isValidSha256Hex(String)}, or size is out of range.
     */
    public static CatalogV2 parseCatalog(String json) {
        if (json == null || json.trim().isEmpty()) {
            throw new IllegalArgumentException("Catalog JSON is empty");
        }
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_CATALOG_BYTES) {
            throw new IllegalArgumentException("Catalog JSON exceeds max size (" + bytes.length + " bytes)");
        }
        try {
            JsonStream js = new JsonStream(new ByteArrayInputStream(bytes));
            js.expect('{');
            int schemaVersion = 0;
            long catalogSeq = 0L;
            String generatedAt = "";
            int minHostVersionCode = 0;
            String officialReleasePrefix = "";
            Map<String, GpuFamily> families = new LinkedHashMap<>();
            Map<String, GpuChannel> channels = new LinkedHashMap<>();
            Map<String, GpuQuirk> quirks = new LinkedHashMap<>();
            String adrenoRegex = "";
            List<DeviceRule> deviceRules = new ArrayList<>();
            Map<String, ReleaseEntry> releases = new LinkedHashMap<>();

            while (!js.tryConsume('}')) {
                String key = js.readString();
                js.expect(':');
                switch (key) {
                    case "schemaVersion":
                        schemaVersion = (int) js.readLongOrSkip();
                        break;
                    case "catalogSeq":
                        catalogSeq = js.readLongOrSkip();
                        break;
                    case "generatedAt":
                        generatedAt = readStringOrEmpty(js);
                        break;
                    case "minHostVersionCode":
                        minHostVersionCode = (int) js.readLongOrSkip();
                        break;
                    case "officialReleasePrefix":
                        officialReleasePrefix = readStringOrEmpty(js);
                        break;
                    case "families":
                        families = parseFamiliesObject(js);
                        break;
                    case "channels":
                        channels = parseChannelsObject(js);
                        break;
                    case "quirks":
                        quirks = parseQuirksObject(js);
                        break;
                    case "adrenoRegex":
                        adrenoRegex = readStringOrEmpty(js);
                        break;
                    case "deviceRules":
                        deviceRules = parseDeviceRulesArray(js);
                        break;
                    case "releases":
                        releases = parseReleasesObject(js);
                        break;
                    default:
                        js.skipValue(0);
                        break;
                }
                if (!js.tryConsume(',')) {
                    js.expect('}');
                    break;
                }
            }

            if (schemaVersion != CATALOG_SCHEMA_VERSION) {
                throw new IllegalArgumentException(
                    "Unsupported catalog schemaVersion: " + schemaVersion + " (expected 2)");
            }
            if (!OFFICIAL_RELEASE_PREFIX.equals(officialReleasePrefix)) {
                throw new IllegalArgumentException(
                    "Invalid officialReleasePrefix: " + officialReleasePrefix);
            }
            return new CatalogV2(
                schemaVersion,
                catalogSeq,
                generatedAt,
                minHostVersionCode,
                officialReleasePrefix,
                families,
                channels,
                quirks,
                adrenoRegex,
                deviceRules,
                releases
            );
        } catch (IOException e) {
            throw new IllegalArgumentException("Malformed catalog JSON: " + e.getMessage(), e);
        }
    }

    /**
     * Parses and validates an Oronix Driver Spec v1 {@code oronix-driver.json} bundle manifest.
     */
    public static PackManifest parsePackManifest(String json) {
        if (json == null || json.trim().isEmpty()) {
            throw new IllegalArgumentException("Pack manifest JSON is empty");
        }
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 256 * 1024) {
            throw new IllegalArgumentException("Pack manifest JSON too large (" + bytes.length + " bytes)");
        }
        try {
            JsonStream js = new JsonStream(new ByteArrayInputStream(bytes));
            js.expect('{');
            int schemaVersion = 0;
            String id = "";
            String family = "";
            String channel = "";
            String target = "";
            String arch = "";
            String version = "";
            String vulkanApiVersion = "";
            String license = "";
            PackUpstream upstream = null;
            PackHostSection host = null;
            PackGuestSection guest = null;

            while (!js.tryConsume('}')) {
                String key = js.readString();
                js.expect(':');
                switch (key) {
                    case "schemaVersion":
                        schemaVersion = (int) js.readLongOrSkip();
                        break;
                    case "id":
                        id = readStringOrEmpty(js);
                        break;
                    case "family":
                        family = readStringOrEmpty(js);
                        break;
                    case "channel":
                        channel = readStringOrEmpty(js);
                        break;
                    case "target":
                        target = readStringOrEmpty(js);
                        break;
                    case "arch":
                        arch = readStringOrEmpty(js);
                        break;
                    case "version":
                        version = readStringOrEmpty(js);
                        break;
                    case "vulkanApiVersion":
                        vulkanApiVersion = readStringOrEmpty(js);
                        break;
                    case "license":
                        license = readStringOrEmpty(js);
                        break;
                    case "upstream":
                        upstream = parsePackUpstream(js);
                        break;
                    case "host":
                        host = parsePackHost(js);
                        break;
                    case "guest":
                        guest = parsePackGuest(js);
                        break;
                    default:
                        js.skipValue(0);
                        break;
                }
                if (!js.tryConsume(',')) {
                    js.expect('}');
                    break;
                }
            }

            if (schemaVersion != PACK_SCHEMA_VERSION) {
                throw new IllegalArgumentException(
                    "Unsupported pack schemaVersion: " + schemaVersion + " (expected 1)");
            }
            if (!isValidPackId(id)) {
                throw new IllegalArgumentException("Invalid pack id: " + id);
            }
            if (!FAMILY_ID_RE.matcher(family).matches()) {
                throw new IllegalArgumentException("Invalid pack family: " + family);
            }
            if (!CHANNEL_ID_RE.matcher(channel).matches()) {
                throw new IllegalArgumentException("Invalid pack channel: " + channel);
            }
            if (!TARGET_HOST.equals(target) && !TARGET_GUEST.equals(target) && !TARGET_UNIFIED.equals(target)) {
                throw new IllegalArgumentException("Invalid pack target: " + target);
            }
            if (!"aarch64".equals(arch)) {
                throw new IllegalArgumentException("Unsupported pack arch: " + arch + " (expected aarch64)");
            }
            if (version.isEmpty() || version.length() > 80) {
                throw new IllegalArgumentException("Invalid pack version: " + version);
            }
            if (!SEMVER_RE.matcher(vulkanApiVersion).matches()) {
                throw new IllegalArgumentException("Invalid vulkanApiVersion: " + vulkanApiVersion);
            }
            if (license.trim().isEmpty() || license.length() > 64) {
                throw new IllegalArgumentException("Invalid pack license: " + license);
            }
            if (upstream == null || upstream.repo.isEmpty() || upstream.tag.isEmpty()) {
                throw new IllegalArgumentException("Pack manifest missing required upstream.repo/tag");
            }
            if (!upstream.sourceUrl.isEmpty() && !upstream.sourceUrl.startsWith("https://")) {
                throw new IllegalArgumentException("Invalid upstream.sourceUrl: " + upstream.sourceUrl);
            }

            boolean needHost = TARGET_HOST.equals(target) || TARGET_UNIFIED.equals(target);
            boolean needGuest = TARGET_GUEST.equals(target) || TARGET_UNIFIED.equals(target);
            if (needHost) {
                if (host == null) {
                    throw new IllegalArgumentException("Pack manifest missing 'host' section for target=" + target);
                }
                if (!HOST_LIB_PATH_RE.matcher(host.libraryPath).matches()) {
                    throw new IllegalArgumentException("Invalid host.libraryPath: " + host.libraryPath);
                }
                if (!isValidSha256Hex(host.sha256)) {
                    throw new IllegalArgumentException("Invalid host.sha256: " + host.sha256);
                }
                if (host.minApi < 28 || host.minApi > 40) {
                    throw new IllegalArgumentException("Invalid host.minApi: " + host.minApi);
                }
                if (host.entryPoints.isEmpty()) {
                    throw new IllegalArgumentException("host.entryPoints must not be empty");
                }
            }
            if (needGuest) {
                if (guest == null) {
                    throw new IllegalArgumentException("Pack manifest missing 'guest' section for target=" + target);
                }
                if (!"guest/icd.json".equals(guest.icdJsonPath)) {
                    throw new IllegalArgumentException("Invalid guest.icdJsonPath: " + guest.icdJsonPath);
                }
                if (!GUEST_LIB_PATH_RE.matcher(guest.libraryPath).matches()) {
                    throw new IllegalArgumentException("Invalid guest.libraryPath: " + guest.libraryPath);
                }
                if (!isValidSha256Hex(guest.sha256)) {
                    throw new IllegalArgumentException("Invalid guest.sha256: " + guest.sha256);
                }
                if (!MIN_GLIBC_RE.matcher(guest.minGlibc).matches()) {
                    throw new IllegalArgumentException("Invalid guest.minGlibc: " + guest.minGlibc);
                }
                if (guest.entryPoints.isEmpty()) {
                    throw new IllegalArgumentException("guest.entryPoints must not be empty");
                }
            }

            return new PackManifest(
                schemaVersion, id, family, channel, target, arch,
                version, vulkanApiVersion, license, upstream, host, guest);
        } catch (IOException e) {
            throw new IllegalArgumentException("Malformed pack manifest JSON: " + e.getMessage(), e);
        }
    }

    /* ======================== 7. DEVICE MATCHING ENGINE ======================== */

    public static final class DeviceProbeInput {
        public final boolean isArm64;
        public final String renderer;
        public final String soc;
        public final String manufacturer;
        public final String brand;
        public final boolean isOneUi;
        /** Nullable: {@code null} means probe omitted kernel device data (skips {@code kernelDevicesPresent}). */
        public final List<String> kernelDevices;

        public DeviceProbeInput(boolean isArm64,
                                String renderer,
                                String soc,
                                String manufacturer,
                                String brand,
                                boolean isOneUi,
                                List<String> kernelDevices) {
            this.isArm64 = isArm64;
            this.renderer = nn(renderer);
            this.soc = nn(soc);
            this.manufacturer = nn(manufacturer);
            this.brand = nn(brand);
            this.isOneUi = isOneUi;
            this.kernelDevices = kernelDevices == null
                ? null
                : Collections.unmodifiableList(new ArrayList<>(kernelDevices));
        }
    }

    public static final class DeviceMatchResult {
        public final boolean supported;
        public final String action;
        public final String ruleId;
        public final String channelId;
        public final String familyId;
        public final List<String> quirkIds;
        public final String reasonEn;
        public final String reasonZh;
        public final HostPolicy effectiveHostPolicy;
        public final Map<String, String> effectiveGuestEnv;
        public final List<String> noticesEn;
        public final List<String> noticesZh;

        public DeviceMatchResult(boolean supported,
                                 String ruleId,
                                 String channelId,
                                 String familyId,
                                 List<String> quirkIds,
                                 String reasonEn,
                                 String reasonZh,
                                 HostPolicy effectiveHostPolicy,
                                 Map<String, String> effectiveGuestEnv,
                                 List<String> noticesEn,
                                 List<String> noticesZh) {
            this.supported = supported;
            this.ruleId = nn(ruleId);
            this.channelId = nn(channelId);
            this.familyId = nn(familyId);
            this.quirkIds = immList(quirkIds);
            this.reasonEn = nn(reasonEn);
            this.reasonZh = nn(reasonZh);
            this.effectiveHostPolicy = effectiveHostPolicy != null ? effectiveHostPolicy : HostPolicy.DEFAULT;
            this.effectiveGuestEnv = filterSafeGpuEnv(effectiveGuestEnv);
            this.noticesEn = immList(noticesEn);
            this.noticesZh = immList(noticesZh);
            if (supported) {
                this.action = "recommend";
            } else if (!this.ruleId.isEmpty() || !this.reasonEn.isEmpty() || !this.reasonZh.isEmpty()) {
                this.action = "unsupported";
            } else {
                this.action = "unknown";
            }
        }

        public boolean isExplicitlyUnsupported() {
            return "unsupported".equals(action);
        }

        public boolean isUnknown() {
            return "unknown".equals(action);
        }

        public String reason(boolean isChinese) {
            return (isChinese && !reasonZh.isEmpty()) ? reasonZh : reasonEn;
        }

        public List<String> notices(boolean isChinese) {
            return isChinese ? noticesZh : noticesEn;
        }
    }

    /**
     * Evaluates {@code catalog.deviceRules} strictly in order (first match wins), with exact
     * matching semantics matching {@code oronix-gpu/scripts/match_device.py}.
     */
    public static DeviceMatchResult matchDevice(CatalogV2 catalog, DeviceProbeInput probe) {
        if (probe == null) {
            return unknownMatch();
        }
        if (!probe.isArm64) {
            return new DeviceMatchResult(
                false,
                "non-arm64-unsupported",
                "",
                "",
                Collections.emptyList(),
                "Non-ARM64 architecture is not supported for hardware Vulkan passthrough.",
                "非 ARM64 架构不支持硬件 Vulkan 直通驱动。",
                HostPolicy.DEFAULT,
                Collections.emptyMap(),
                Collections.emptyList(),
                Collections.emptyList());
        }
        if (catalog == null || catalog.deviceRules.isEmpty()) {
            return unknownMatch();
        }

        Integer adrenoNum = extractAdrenoNumber(probe.renderer, catalog.adrenoRegex);
        for (DeviceRule rule : catalog.deviceRules) {
            if (ruleMatches(rule, probe, adrenoNum)) {
                if ("unsupported".equals(rule.action)) {
                    return new DeviceMatchResult(
                        false,
                        rule.id,
                        "",
                        "",
                        Collections.emptyList(),
                        rule.reasonEn,
                        rule.reasonZh,
                        HostPolicy.DEFAULT,
                        Collections.emptyMap(),
                        Collections.emptyList(),
                        Collections.emptyList());
                }
                if ("recommend".equals(rule.action)) {
                    return buildRecommendMatch(catalog, rule);
                }
            }
        }
        return unknownMatch();
    }

    private static DeviceMatchResult unknownMatch() {
        return new DeviceMatchResult(
            false, "", "", "",
            Collections.emptyList(), "", "",
            HostPolicy.DEFAULT, Collections.emptyMap(),
            Collections.emptyList(), Collections.emptyList());
    }

    private static DeviceMatchResult buildRecommendMatch(CatalogV2 catalog, DeviceRule rule) {
        String chId = rule.channel;
        GpuChannel ch = catalog.channel(chId);
        String famId = ch != null ? ch.family : "";
        GpuFamily fam = catalog.family(famId);

        Set<String> mergedQuirks = new LinkedHashSet<>();
        if (ch != null) mergedQuirks.addAll(ch.quirks);
        mergedQuirks.addAll(rule.quirks);
        List<String> quirkList = new ArrayList<>(mergedQuirks);

        boolean autoSysVk = fam != null && fam.hostPolicy.autoSysVkEligible;
        boolean preferSysVk = fam != null && fam.hostPolicy.preferSysVkBeforeCustomHost;
        List<String> noticesEn = new ArrayList<>();
        List<String> noticesZh = new ArrayList<>();

        for (String qid : quirkList) {
            GpuQuirk q = catalog.quirk(qid);
            if (q == null) continue;
            if (q.autoSysVkEligibleOverride != null) {
                autoSysVk = q.autoSysVkEligibleOverride.booleanValue();
            }
            if (q.preferSysVkBeforeCustomHostOverride != null) {
                preferSysVk = q.preferSysVkBeforeCustomHostOverride.booleanValue();
            }
            if (!q.noticeEn.isEmpty()) noticesEn.add(q.noticeEn);
            if (!q.noticeZh.isEmpty()) noticesZh.add(q.noticeZh);
        }

        HostPolicy effectivePolicy = new HostPolicy(autoSysVk, preferSysVk);
        Map<String, String> effectiveEnv = resolveEffectiveGuestEnv(catalog, chId, rule.quirks);

        return new DeviceMatchResult(
            true,
            rule.id,
            chId,
            famId,
            quirkList,
            "",
            "",
            effectivePolicy,
            effectiveEnv,
            noticesEn,
            noticesZh);
    }

    private static Integer extractAdrenoNumber(String renderer, String adrenoRegex) {
        if (renderer == null || renderer.isEmpty() || adrenoRegex == null || adrenoRegex.isEmpty()) {
            return null;
        }
        if (adrenoRegex.length() > MAX_REGEX_LEN) return null;
        try {
            Pattern p = Pattern.compile(adrenoRegex, Pattern.CASE_INSENSITIVE);
            Matcher m = p.matcher(renderer);
            if (!m.find() || m.groupCount() < 1) return null;
            return Integer.valueOf(m.group(1));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean socMatchesPrefix(String socUpper, List<String> prefixes) {
        if (socUpper.isEmpty() || prefixes.isEmpty()) return false;
        for (String raw : prefixes) {
            if (raw == null) continue;
            String pref = raw.trim().toUpperCase(Locale.US);
            if (pref.isEmpty()) continue;
            if (socUpper.equals(pref) || socUpper.startsWith(pref)) {
                return true;
            }
        }
        return false;
    }

    private static boolean ruleMatches(DeviceRule rule, DeviceProbeInput probe, Integer adrenoNum) {
        if (rule == null || rule.when == null) return false;
        DeviceRuleWhen when = rule.when;

        /* 1. Hard constraints (always ANDed when specified) */
        if (!when.manufacturers.isEmpty()) {
            String mfr = probe.manufacturer.trim().toLowerCase(Locale.US);
            String brd = probe.brand.trim().toLowerCase(Locale.US);
            boolean matchedMfr = false;
            for (String allowed : when.manufacturers) {
                String norm = nn(allowed).trim().toLowerCase(Locale.US);
                if (norm.isEmpty()) continue;
                if ((!mfr.isEmpty() && mfr.equals(norm)) || (!brd.isEmpty() && brd.equals(norm))) {
                    matchedMfr = true;
                    break;
                }
            }
            if (!matchedMfr) return false;
        }

        if (when.requireOneUi != null) {
            if (probe.isOneUi != when.requireOneUi.booleanValue()) return false;
        }

        if (!when.kernelDevicesPresent.isEmpty() && probe.kernelDevices != null) {
            Set<String> present = new HashSet<>(probe.kernelDevices);
            for (String reqDev : when.kernelDevicesPresent) {
                if (!present.contains(reqDev)) return false;
            }
        }

        /* 2. Hardware predicates (OR by default; AND when allOf == true) */
        List<Boolean> preds = new ArrayList<>(4);
        if (!when.rendererRegex.isEmpty()) {
            boolean m = false;
            if (!probe.renderer.isEmpty() && when.rendererRegex.length() <= MAX_REGEX_LEN) {
                try {
                    m = Pattern.compile(when.rendererRegex, Pattern.CASE_INSENSITIVE)
                        .matcher(probe.renderer)
                        .find();
                } catch (RuntimeException ignored) {
                    m = false;
                }
            }
            preds.add(m);
        }

        if (!when.adrenoExact.isEmpty()) {
            preds.add(adrenoNum != null && when.adrenoExact.contains(adrenoNum));
        }

        if (when.hasAdrenoRange()) {
            preds.add(adrenoNum != null
                && adrenoNum.intValue() >= when.adrenoRangeMin
                && adrenoNum.intValue() <= when.adrenoRangeMax);
        }

        if (!when.socPrefixes.isEmpty()) {
            String socUpper = probe.soc.trim().toUpperCase(Locale.US);
            preds.add(socMatchesPrefix(socUpper, when.socPrefixes));
        }

        if (preds.isEmpty()) return false;
        if (when.allOf) {
            for (Boolean b : preds) {
                if (!b.booleanValue()) return false;
            }
            return true;
        }
        for (Boolean b : preds) {
            if (b.booleanValue()) return true;
        }
        return false;
    }

    /* ======================== 8. PACK PATHS & ICD MATERIALIZATION ======================== */

    public static boolean isValidPackId(String id) {
        return id != null && !id.contains("..") && PACK_ID_RE.matcher(id).matches();
    }

    public static boolean isValidVulkanLibFileName(String libFileName) {
        return libFileName != null && VULKAN_LIB_NAME_RE.matcher(libFileName).matches();
    }

    public static String guestPackIcdPath(String packId) {
        if (!isValidPackId(packId)) {
            throw new IllegalArgumentException("Invalid packId: " + packId);
        }
        return GUEST_GPU_MOUNT_POINT + "/packs/" + packId + "/icd.json";
    }

    public static String guestPackLibPath(String packId, String libFileName) {
        if (!isValidPackId(packId)) {
            throw new IllegalArgumentException("Invalid packId: " + packId);
        }
        if (!isValidVulkanLibFileName(libFileName)) {
            throw new IllegalArgumentException("Invalid Vulkan library filename: " + libFileName);
        }
        return GUEST_GPU_MOUNT_POINT + "/packs/" + packId + "/lib/" + libFileName;
    }

    /**
     * Rewrites a Spec v1 Guest {@code icd.json} so {@code ICD.library_path} points to the
     * immutable mounted pack path {@code /run/oronix/gpu/packs/<packId>/lib/<libFileName>},
     * cleanly preserving {@code file_format_version} and {@code ICD.api_version}.
     */
    public static String materializeGuestIcdJson(String originalIcdJson, String packId, String libFileName) {
        String absLibPath = guestPackLibPath(packId, libFileName);
        String fileFormatVersion = "1.0.0";
        String apiVersion = "1.4.370";

        if (originalIcdJson != null && !originalIcdJson.trim().isEmpty()) {
            byte[] bytes = originalIcdJson.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > 64 * 1024) {
                throw new IllegalArgumentException("ICD JSON exceeds max size");
            }
            try {
                JsonStream js = new JsonStream(new ByteArrayInputStream(bytes));
                js.expect('{');
                boolean foundIcd = false;
                while (!js.tryConsume('}')) {
                    String key = js.readString();
                    js.expect(':');
                    if ("file_format_version".equals(key)) {
                        String v = readStringOrEmpty(js);
                        if (SEMVER_RE.matcher(v).matches()) fileFormatVersion = v;
                    } else if ("ICD".equals(key) && js.peekNonWs() == '{') {
                        foundIcd = true;
                        js.expect('{');
                        while (!js.tryConsume('}')) {
                            String ik = js.readString();
                            js.expect(':');
                            if ("api_version".equals(ik)) {
                                String v = readStringOrEmpty(js);
                                if (SEMVER_RE.matcher(v).matches()) apiVersion = v;
                            } else {
                                js.skipValue(0);
                            }
                            if (!js.tryConsume(',')) {
                                js.expect('}');
                                break;
                            }
                        }
                    } else {
                        js.skipValue(0);
                    }
                    if (!js.tryConsume(',')) {
                        js.expect('}');
                        break;
                    }
                }
                if (!foundIcd) {
                    throw new IllegalArgumentException("ICD JSON missing 'ICD' object");
                }
            } catch (IOException e) {
                throw new IllegalArgumentException("Malformed ICD JSON: " + e.getMessage(), e);
            }
        }

        return "{\n"
            + "  \"file_format_version\": " + JsonStream.quoteJson(fileFormatVersion) + ",\n"
            + "  \"ICD\": {\n"
            + "    \"library_path\": " + JsonStream.quoteJson(absLibPath) + ",\n"
            + "    \"api_version\": " + JsonStream.quoteJson(apiVersion) + "\n"
            + "  }\n"
            + "}\n";
    }

    /* ======================== 9. RELEASE & CHANNEL UPDATE RESOLUTION ======================== */

    /**
     * Finds the latest compatible release for {@code channelId} and {@code target}
     * ({@code "host"}, {@code "guest"}, or {@code "unified"}), following {@code fallbackChannels}.
     */
    public static ReleaseEntry findLatestCompatibleRelease(CatalogV2 cat,
                                                           String channelId,
                                                           String target,
                                                           int deviceSdkInt,
                                                           int hostVersionCode) {
        return findLatestCompatibleRelease(cat, channelId, target, deviceSdkInt, hostVersionCode, true);
    }

    /**
     * Finds the latest compatible release for {@code channelId} and {@code target},
     * skipping yanked channels/releases, releases with {@code minHostVersionCode > hostVersionCode},
     * and Host/Unified assets with {@code minApi > deviceSdkInt}.
     */
    public static ReleaseEntry findLatestCompatibleRelease(CatalogV2 cat,
                                                           String channelId,
                                                           String target,
                                                           int deviceSdkInt,
                                                           int hostVersionCode,
                                                           boolean followFallbacks) {
        if (cat == null || channelId == null || channelId.isEmpty()) return null;

        List<String> candidateChannels = new ArrayList<>();
        Set<String> seenChannels = new HashSet<>();
        if (seenChannels.add(channelId)) candidateChannels.add(channelId);
        if (followFallbacks) {
            GpuChannel primary = cat.channel(channelId);
            if (primary != null) {
                for (String fb : primary.fallbackChannels) {
                    if (fb != null && !fb.isEmpty() && seenChannels.add(fb)) {
                        candidateChannels.add(fb);
                    }
                }
            }
        }

        for (String cid : candidateChannels) {
            GpuChannel ch = cat.channel(cid);
            if (ch == null || ch.isYanked()) continue;

            List<String> relIds = new ArrayList<>();
            Set<String> seenRels = new HashSet<>();
            if (!ch.latestReleaseId.isEmpty() && seenRels.add(ch.latestReleaseId)) {
                relIds.add(ch.latestReleaseId);
            }
            for (String rid : ch.releaseIds) {
                if (rid != null && !rid.isEmpty() && seenRels.add(rid)) {
                    relIds.add(rid);
                }
            }

            for (String rid : relIds) {
                ReleaseEntry rel = cat.release(rid);
                if (isReleaseCompatible(cat, rel, target, deviceSdkInt, hostVersionCode)) {
                    return rel;
                }
            }
        }
        return null;
    }

    private static boolean isReleaseCompatible(CatalogV2 cat,
                                               ReleaseEntry rel,
                                               String target,
                                               int deviceSdkInt,
                                               int hostVersionCode) {
        if (rel == null || rel.isYanked()) return false;
        int effectiveMinHost = rel.minHostVersionCode > 0 ? rel.minHostVersionCode : cat.minHostVersionCode;
        if (hostVersionCode > 0 && effectiveMinHost > hostVersionCode) return false;

        ReleaseAsset asset = rel.assetForTarget(target);
        if (asset == null) return false;
        boolean checkApi = TARGET_HOST.equalsIgnoreCase(target) || TARGET_UNIFIED.equalsIgnoreCase(target);
        if (checkApi && deviceSdkInt > 0 && asset.minApi > deviceSdkInt) return false;
        return true;
    }

    public static final class ChannelUpdateResult {
        public final boolean updateAvailable;
        public final boolean installedYanked;
        public final String yankReason;
        public final String installedChannelId;
        public final String targetChannelId;
        public final String installedVersion;
        public final String latestVersion;
        public final ReleaseEntry targetRelease;
        public final ReleaseAsset targetAsset;

        public ChannelUpdateResult(boolean updateAvailable,
                                   boolean installedYanked,
                                   String yankReason,
                                   String installedChannelId,
                                   String targetChannelId,
                                   String installedVersion,
                                   String latestVersion,
                                   ReleaseEntry targetRelease,
                                   ReleaseAsset targetAsset) {
            this.updateAvailable = updateAvailable;
            this.installedYanked = installedYanked;
            this.yankReason = nn(yankReason);
            this.installedChannelId = nn(installedChannelId);
            this.targetChannelId = nn(targetChannelId);
            this.installedVersion = nn(installedVersion);
            this.latestVersion = nn(latestVersion);
            this.targetRelease = targetRelease;
            this.targetAsset = targetAsset;
        }
    }

    /**
     * Checks whether a newer compatible release exists for an installed logical {@code channelId}
     * (completely decoupled from upstream repository names).
     */
    public static ChannelUpdateResult findChannelUpdate(CatalogV2 cat,
                                                        String installedChannelId,
                                                        String installedVersion,
                                                        String installedSha256,
                                                        String target,
                                                        int deviceSdkInt,
                                                        int hostVersionCode) {
        String instCh = nn(installedChannelId);
        String instVer = nn(installedVersion);
        String instSha = nn(installedSha256).trim().toLowerCase(Locale.US);
        if (cat == null || instCh.isEmpty()) {
            return new ChannelUpdateResult(false, false, "", instCh, instCh, instVer, "", null, null);
        }

        boolean yanked = false;
        String yankReason = "";
        GpuChannel curCh = cat.channel(instCh);
        if (curCh != null && curCh.isYanked()) {
            yanked = true;
            yankReason = curCh.yankReason;
        } else if (!instVer.isEmpty()) {
            ReleaseEntry curRel = cat.release(instCh + "@" + instVer);
            if (curRel != null && curRel.isYanked()) {
                yanked = true;
                yankReason = curRel.yankReason;
            }
        }

        /* Prefer exact channel; fall back only if the installed channel itself was yanked. */
        ReleaseEntry latest = findLatestCompatibleRelease(
            cat, instCh, target, deviceSdkInt, hostVersionCode, yanked);
        if (latest == null) {
            return new ChannelUpdateResult(false, yanked, yankReason, instCh, instCh, instVer, "", null, null);
        }
        ReleaseAsset asset = latest.assetForTarget(target);
        if (asset == null) {
            return new ChannelUpdateResult(false, yanked, yankReason, instCh, latest.channel, instVer, "", null, null);
        }

        boolean sameInstalled;
        if (isValidSha256Hex(instSha)) {
            sameInstalled = instSha.equals(asset.sha256);
        } else {
            sameInstalled = !instVer.isEmpty()
                && instVer.equals(latest.tag)
                && instCh.equals(latest.channel);
        }

        boolean updateAvailable = !sameInstalled || yanked;
        return new ChannelUpdateResult(
            updateAvailable,
            yanked,
            yankReason,
            instCh,
            latest.channel,
            instVer,
            latest.tag,
            latest,
            asset);
    }

    /* ======================== 10. UNIFIED ONE-TAP GPU PLANNER ======================== */

    public enum OneTapActionType {
        UNSUPPORTED_DEVICE,
        HOST_DISABLED,
        NO_CATALOG,
        INCOMPATIBLE_API,
        UP_TO_DATE,
        INSTALL_RECOMMENDED,
        SYNC_AND_UPDATE
    }

    public static final class InstalledDriverState {
        public final boolean installed;
        public final String channelId;
        public final String version;
        public final String sha256;
        public final boolean isCustomLocal;

        public InstalledDriverState(boolean installed,
                                    String channelId,
                                    String version,
                                    String sha256,
                                    boolean isCustomLocal) {
            this.installed = installed;
            this.channelId = nn(channelId);
            this.version = nn(version);
            this.sha256 = nn(sha256).trim().toLowerCase(Locale.US);
            this.isCustomLocal = isCustomLocal;
        }

        public static InstalledDriverState none() {
            return new InstalledDriverState(false, "", "", "", false);
        }
    }

    public static final class OneTapGpuInput {
        public final DeviceMatchResult match;
        public final String hostGpuMode;
        public final int deviceSdkInt;
        public final int hostVersionCode;
        public final boolean sysVkEligible;
        public final boolean sysVkTripped;
        public final boolean hostTripped;
        public final InstalledDriverState installedHost;
        public final InstalledDriverState installedGlobalGuest;
        public final boolean hasAnyGuestConsumer;
        public final boolean anyInstanceMissingWsiLibs;

        public OneTapGpuInput(DeviceMatchResult match,
                              String hostGpuMode,
                              int deviceSdkInt,
                              int hostVersionCode,
                              boolean sysVkEligible,
                              boolean sysVkTripped,
                              boolean hostTripped,
                              InstalledDriverState installedHost,
                              InstalledDriverState installedGlobalGuest,
                              boolean hasAnyGuestConsumer,
                              boolean anyInstanceMissingWsiLibs) {
            this.match = match;
            this.hostGpuMode = nn(hostGpuMode);
            this.deviceSdkInt = deviceSdkInt;
            this.hostVersionCode = hostVersionCode;
            this.sysVkEligible = sysVkEligible;
            this.sysVkTripped = sysVkTripped;
            this.hostTripped = hostTripped;
            this.installedHost = installedHost != null ? installedHost : InstalledDriverState.none();
            this.installedGlobalGuest = installedGlobalGuest != null
                ? installedGlobalGuest : InstalledDriverState.none();
            this.hasAnyGuestConsumer = hasAnyGuestConsumer;
            this.anyInstanceMissingWsiLibs = anyInstanceMissingWsiLibs;
        }
    }

    public static final class OneTapGpuPlan {
        public final OneTapActionType actionType;
        public final String familyId;
        public final String familyDisplayNameEn;
        public final String familyDisplayNameZh;
        public final String recommendedChannelId;
        public final String resolvedHostChannelId;
        public final String resolvedGuestChannelId;
        public final ReleaseEntry targetHostRelease;
        public final ReleaseAsset targetHostAsset;
        public final ReleaseEntry targetGuestRelease;
        public final ReleaseAsset targetGuestAsset;
        public final boolean useUnifiedDownload;
        public final ReleaseAsset unifiedAsset;
        public final boolean needsHostAction;
        public final boolean hostActionIsUpdate;
        public final boolean hostAlreadySysVk;
        public final boolean hostBlockedByMinApi;
        public final int requiredHostMinApi;
        public final boolean needsGuestAction;
        public final boolean guestActionIsUpdate;
        public final boolean guestPreservedCustomLocal;
        public final boolean hostOnlyChannel;
        public final boolean anyInstanceMissingWsiLibs;
        public final HostPolicy effectiveHostPolicy;
        public final Map<String, String> effectiveGuestEnv;
        public final List<String> noticesEn;
        public final List<String> noticesZh;

        public OneTapGpuPlan(OneTapActionType actionType,
                             String familyId,
                             String familyDisplayNameEn,
                             String familyDisplayNameZh,
                             String recommendedChannelId,
                             String resolvedHostChannelId,
                             String resolvedGuestChannelId,
                             ReleaseEntry targetHostRelease,
                             ReleaseAsset targetHostAsset,
                             ReleaseEntry targetGuestRelease,
                             ReleaseAsset targetGuestAsset,
                             boolean useUnifiedDownload,
                             ReleaseAsset unifiedAsset,
                             boolean needsHostAction,
                             boolean hostActionIsUpdate,
                             boolean hostAlreadySysVk,
                             boolean hostBlockedByMinApi,
                             int requiredHostMinApi,
                             boolean needsGuestAction,
                             boolean guestActionIsUpdate,
                             boolean guestPreservedCustomLocal,
                             boolean hostOnlyChannel,
                             boolean anyInstanceMissingWsiLibs,
                             HostPolicy effectiveHostPolicy,
                             Map<String, String> effectiveGuestEnv,
                             List<String> noticesEn,
                             List<String> noticesZh) {
            this.actionType = actionType != null ? actionType : OneTapActionType.UNSUPPORTED_DEVICE;
            this.familyId = nn(familyId);
            this.familyDisplayNameEn = nn(familyDisplayNameEn);
            this.familyDisplayNameZh = nn(familyDisplayNameZh);
            this.recommendedChannelId = nn(recommendedChannelId);
            this.resolvedHostChannelId = nn(resolvedHostChannelId);
            this.resolvedGuestChannelId = nn(resolvedGuestChannelId);
            this.targetHostRelease = targetHostRelease;
            this.targetHostAsset = targetHostAsset;
            this.targetGuestRelease = targetGuestRelease;
            this.targetGuestAsset = targetGuestAsset;
            this.useUnifiedDownload = useUnifiedDownload;
            this.unifiedAsset = unifiedAsset;
            this.needsHostAction = needsHostAction;
            this.hostActionIsUpdate = hostActionIsUpdate;
            this.hostAlreadySysVk = hostAlreadySysVk;
            this.hostBlockedByMinApi = hostBlockedByMinApi;
            this.requiredHostMinApi = Math.max(0, requiredHostMinApi);
            this.needsGuestAction = needsGuestAction;
            this.guestActionIsUpdate = guestActionIsUpdate;
            this.guestPreservedCustomLocal = guestPreservedCustomLocal;
            this.hostOnlyChannel = hostOnlyChannel;
            this.anyInstanceMissingWsiLibs = anyInstanceMissingWsiLibs;
            this.effectiveHostPolicy = effectiveHostPolicy != null ? effectiveHostPolicy : HostPolicy.DEFAULT;
            this.effectiveGuestEnv = filterSafeGpuEnv(effectiveGuestEnv);
            this.noticesEn = immList(noticesEn);
            this.noticesZh = immList(noticesZh);
        }

        public String familyDisplayName(boolean isChinese) {
            return (isChinese && !familyDisplayNameZh.isEmpty()) ? familyDisplayNameZh : familyDisplayNameEn;
        }
    }

    /**
     * Unified Catalog v2 one-tap GPU setup/sync planner.
     *
     * <p>Honors {@code hostGpuMode}, family/quirk {@code preferSysVkBeforeCustomHost},
     * {@code sysVkEligible}/{@code sysVkTripped}/{@code hostTripped} circuit breakers,
     * Host-only channels (falling back for Guest via {@code fallbackChannels}),
     * {@code unified} vs split downloads, Host {@code minApi} checks, custom local driver
     * preservation, and the Option A {@code anyInstanceMissingWsiLibs} sentinel flag.
     */
    public static OneTapGpuPlan planOneTapGpu(CatalogV2 catalog, OneTapGpuInput input) {
        if (input == null || input.match == null || !input.match.supported) {
            return new OneTapGpuPlan(
                OneTapActionType.UNSUPPORTED_DEVICE,
                "", "", "", "", "", "",
                null, null, null, null,
                false, null,
                false, false, false, false, 0,
                false, false, false, false,
                input != null && input.anyInstanceMissingWsiLibs,
                HostPolicy.DEFAULT, Collections.emptyMap(),
                input != null && input.match != null ? input.match.noticesEn : Collections.emptyList(),
                input != null && input.match != null ? input.match.noticesZh : Collections.emptyList());
        }

        DeviceMatchResult match = input.match;
        GpuFamily fam = catalog != null ? catalog.family(match.familyId) : null;
        String famEn = fam != null ? fam.displayNameEn : match.familyId;
        String famZh = fam != null ? fam.displayNameZh : match.familyId;
        String normMode = GuestConfigLogic.normalizeHostGpuMode(input.hostGpuMode);

        if (GuestConfigLogic.HOST_GPU_MODE_OFF.equals(normMode)) {
            return new OneTapGpuPlan(
                OneTapActionType.HOST_DISABLED,
                match.familyId, famEn, famZh, match.channelId, "", "",
                null, null, null, null,
                false, null,
                false, false, false, false, 0,
                false, false, false, false,
                input.anyInstanceMissingWsiLibs,
                match.effectiveHostPolicy, match.effectiveGuestEnv,
                match.noticesEn, match.noticesZh);
        }

        if (catalog == null || catalog.releases.isEmpty()) {
            return new OneTapGpuPlan(
                OneTapActionType.NO_CATALOG,
                match.familyId, famEn, famZh, match.channelId, "", "",
                null, null, null, null,
                false, null,
                false, false, false, false, 0,
                false, false, false, false,
                input.anyInstanceMissingWsiLibs,
                match.effectiveHostPolicy, match.effectiveGuestEnv,
                match.noticesEn, match.noticesZh);
        }

        GpuChannel recChannel = catalog.channel(match.channelId);
        boolean hostOnlyChannel = recChannel != null && !recChannel.supportsTarget(TARGET_GUEST);
        HostPolicy hp = match.effectiveHostPolicy;
        boolean sysVkUsable = input.sysVkEligible && !input.sysVkTripped;

        /* 1. Host side */
        boolean hostAlreadySysVk = false;
        boolean needsHostAction = false;
        boolean hostActionIsUpdate = false;
        boolean hostBlockedByMinApi = false;
        int requiredHostMinApi = 0;
        ReleaseEntry targetHostRelease = null;
        ReleaseAsset targetHostAsset = null;
        String resolvedHostChannelId = "";

        if (GuestConfigLogic.HOST_GPU_MODE_SYSTEM.equals(normMode)) {
            hostAlreadySysVk = true;
        } else if (GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(normMode)
                && hp.autoSysVkEligible
                && hp.preferSysVkBeforeCustomHost
                && sysVkUsable) {
            hostAlreadySysVk = true;
        } else {
            targetHostRelease = findLatestCompatibleRelease(
                catalog, match.channelId, TARGET_HOST, input.deviceSdkInt, input.hostVersionCode, true);
            if (targetHostRelease == null && input.deviceSdkInt > 0) {
                requiredHostMinApi = findMinimumHostMinApi(catalog, match.channelId, input.hostVersionCode);
                if (requiredHostMinApi > input.deviceSdkInt) {
                    hostBlockedByMinApi = true;
                }
            }
            if (targetHostRelease != null) {
                resolvedHostChannelId = targetHostRelease.channel;
                targetHostAsset = targetHostRelease.assetForTarget(TARGET_HOST);
                InstalledDriverState curH = input.installedHost;
                if (curH.installed && !input.hostTripped) {
                    if (curH.isCustomLocal) {
                        needsHostAction = false;
                    } else if (matchesInstalledAsset(curH, targetHostRelease, targetHostAsset)) {
                        needsHostAction = false;
                    } else {
                        needsHostAction = true;
                        hostActionIsUpdate = curH.channelId.equals(targetHostRelease.channel);
                    }
                } else {
                    needsHostAction = true;
                    hostActionIsUpdate = curH.installed && curH.channelId.equals(targetHostRelease.channel);
                }
            }
        }

        /* 2. Guest side */
        boolean needsGuestAction = false;
        boolean guestActionIsUpdate = false;
        boolean guestPreservedCustomLocal = false;
        ReleaseEntry targetGuestRelease = null;
        ReleaseAsset targetGuestAsset = null;
        String resolvedGuestChannelId = "";

        if (input.hasAnyGuestConsumer) {
            targetGuestRelease = findLatestCompatibleRelease(
                catalog, match.channelId, TARGET_GUEST, input.deviceSdkInt, input.hostVersionCode, true);
            if (targetGuestRelease != null) {
                resolvedGuestChannelId = targetGuestRelease.channel;
                targetGuestAsset = targetGuestRelease.assetForTarget(TARGET_GUEST);
                InstalledDriverState curG = input.installedGlobalGuest;
                if (curG.installed && curG.isCustomLocal) {
                    guestPreservedCustomLocal = true;
                    needsGuestAction = false;
                } else if (curG.installed && matchesInstalledAsset(curG, targetGuestRelease, targetGuestAsset)) {
                    needsGuestAction = false;
                } else {
                    needsGuestAction = true;
                    guestActionIsUpdate = curG.installed && curG.channelId.equals(targetGuestRelease.channel);
                }
            }
        }

        /* 3. Unified vs split download */
        boolean useUnifiedDownload = false;
        ReleaseAsset unifiedAsset = null;
        if (needsHostAction && needsGuestAction
                && targetHostRelease != null && targetGuestRelease != null
                && targetHostRelease.id.equals(targetGuestRelease.id)
                && targetHostRelease.unified != null
                && (input.deviceSdkInt <= 0 || targetHostRelease.unified.minApi <= input.deviceSdkInt)) {
            useUnifiedDownload = true;
            unifiedAsset = targetHostRelease.unified;
        } else if (needsHostAction && !needsGuestAction
                && targetHostRelease != null && targetHostAsset != null
                && targetHostAsset == targetHostRelease.unified) {
            useUnifiedDownload = true;
            unifiedAsset = targetHostRelease.unified;
        } else if (!needsHostAction && needsGuestAction
                && targetGuestRelease != null && targetGuestAsset != null
                && targetGuestAsset == targetGuestRelease.unified) {
            useUnifiedDownload = true;
            unifiedAsset = targetGuestRelease.unified;
        }

        /* 4. Final action classification */
        OneTapActionType actionType;
        if (hostBlockedByMinApi && !hostAlreadySysVk
                && (!input.installedHost.installed || input.hostTripped)) {
            actionType = OneTapActionType.INCOMPATIBLE_API;
        } else if (!hostAlreadySysVk && targetHostRelease == null && targetGuestRelease == null) {
            actionType = hostBlockedByMinApi ? OneTapActionType.INCOMPATIBLE_API : OneTapActionType.NO_CATALOG;
        } else if (!needsHostAction && !needsGuestAction) {
            actionType = OneTapActionType.UP_TO_DATE;
        } else if (hostActionIsUpdate || guestActionIsUpdate
                || (input.installedHost.installed && needsGuestAction)
                || (input.installedGlobalGuest.installed && needsHostAction)) {
            actionType = OneTapActionType.SYNC_AND_UPDATE;
        } else {
            actionType = OneTapActionType.INSTALL_RECOMMENDED;
        }

        return new OneTapGpuPlan(
            actionType,
            match.familyId,
            famEn,
            famZh,
            match.channelId,
            resolvedHostChannelId,
            resolvedGuestChannelId,
            targetHostRelease,
            targetHostAsset,
            targetGuestRelease,
            targetGuestAsset,
            useUnifiedDownload,
            unifiedAsset,
            needsHostAction,
            hostActionIsUpdate,
            hostAlreadySysVk,
            hostBlockedByMinApi,
            requiredHostMinApi,
            needsGuestAction,
            guestActionIsUpdate,
            guestPreservedCustomLocal,
            hostOnlyChannel,
            input.anyInstanceMissingWsiLibs,
            hp,
            match.effectiveGuestEnv,
            match.noticesEn,
            match.noticesZh);
    }

    private static boolean matchesInstalledAsset(InstalledDriverState cur,
                                                 ReleaseEntry targetRelease,
                                                 ReleaseAsset targetAsset) {
        if (!cur.installed || targetRelease == null || targetAsset == null) return false;
        if (isValidSha256Hex(cur.sha256)) {
            return cur.sha256.equals(targetAsset.sha256);
        }
        return !cur.version.isEmpty()
            && cur.version.equals(targetRelease.tag)
            && cur.channelId.equals(targetRelease.channel);
    }

    private static int findMinimumHostMinApi(CatalogV2 cat, String channelId, int hostVersionCode) {
        int lowest = 0;
        List<String> candidateChannels = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (seen.add(channelId)) candidateChannels.add(channelId);
        GpuChannel primary = cat.channel(channelId);
        if (primary != null) {
            for (String fb : primary.fallbackChannels) {
                if (fb != null && !fb.isEmpty() && seen.add(fb)) candidateChannels.add(fb);
            }
        }
        for (String cid : candidateChannels) {
            GpuChannel ch = cat.channel(cid);
            if (ch == null || ch.isYanked()) continue;
            List<String> relIds = new ArrayList<>();
            Set<String> seenRels = new HashSet<>();
            if (!ch.latestReleaseId.isEmpty() && seenRels.add(ch.latestReleaseId)) {
                relIds.add(ch.latestReleaseId);
            }
            for (String rid : ch.releaseIds) {
                if (rid != null && !rid.isEmpty() && seenRels.add(rid)) relIds.add(rid);
            }
            for (String rid : relIds) {
                ReleaseEntry rel = cat.release(rid);
                if (rel == null || rel.isYanked()) continue;
                int effHost = rel.minHostVersionCode > 0 ? rel.minHostVersionCode : cat.minHostVersionCode;
                if (hostVersionCode > 0 && effHost > hostVersionCode) continue;
                ReleaseAsset asset = rel.assetForTarget(TARGET_HOST);
                if (asset != null && asset.minApi > 0) {
                    if (lowest == 0 || asset.minApi < lowest) lowest = asset.minApi;
                }
            }
        }
        return lowest;
    }

    /* ======================== 11. CHANNEL DISPLAY & MISMATCH EVALUATION ======================== */

    /** Resolves a concise human-readable label for a Catalog v2 logical channel ID. */
    public static String channelDisplayName(CatalogV2 catalog, String channelId) {
        String cid = nn(channelId).trim();
        if (cid.isEmpty()) return "";
        if (catalog != null) {
            GpuChannel ch = catalog.channel(cid);
            if (ch != null && !ch.displayName.isEmpty()) return ch.displayName;
        }
        int slash = cid.indexOf('/');
        return (slash >= 0 && slash + 1 < cid.length()) ? cid.substring(slash + 1) : cid;
    }

    public enum ChannelMismatchKind {
        NONE,
        HOST_NOT_RECOMMENDED,
        GUEST_NOT_RECOMMENDED,
        BOTH_NOT_RECOMMENDED,
        HOST_GUEST_MISMATCH,
        HOST_GUEST_AND_RECOMMENDED_MISMATCH
    }

    public static final class ChannelMismatch {
        public static final ChannelMismatch NONE = new ChannelMismatch(
            ChannelMismatchKind.NONE, false, false, false, "", "", "", "", "", "");

        public final ChannelMismatchKind kind;
        public final boolean hostGuestMismatch;
        public final boolean hostNotRecommended;
        public final boolean guestNotRecommended;
        public final String recommendedFamily;
        public final String recommendedChannelId;
        public final String hostFamily;
        public final String hostChannelId;
        public final String guestFamily;
        public final String guestChannelId;

        public ChannelMismatch(ChannelMismatchKind kind,
                               boolean hostGuestMismatch,
                               boolean hostNotRecommended,
                               boolean guestNotRecommended,
                               String recommendedFamily,
                               String recommendedChannelId,
                               String hostFamily,
                               String hostChannelId,
                               String guestFamily,
                               String guestChannelId) {
            this.kind = kind != null ? kind : ChannelMismatchKind.NONE;
            this.hostGuestMismatch = hostGuestMismatch;
            this.hostNotRecommended = hostNotRecommended;
            this.guestNotRecommended = guestNotRecommended;
            this.recommendedFamily = nn(recommendedFamily);
            this.recommendedChannelId = nn(recommendedChannelId);
            this.hostFamily = nn(hostFamily);
            this.hostChannelId = nn(hostChannelId);
            this.guestFamily = nn(guestFamily);
            this.guestChannelId = nn(guestChannelId);
        }

        public boolean hasMismatch() {
            return kind != ChannelMismatchKind.NONE;
        }

        public boolean sameAs(ChannelMismatch o) {
            if (this == o) return true;
            if (o == null) return false;
            return kind == o.kind
                && hostGuestMismatch == o.hostGuestMismatch
                && hostNotRecommended == o.hostNotRecommended
                && guestNotRecommended == o.guestNotRecommended
                && recommendedFamily.equals(o.recommendedFamily)
                && recommendedChannelId.equals(o.recommendedChannelId)
                && hostFamily.equals(o.hostFamily)
                && hostChannelId.equals(o.hostChannelId)
                && guestFamily.equals(o.guestFamily)
                && guestChannelId.equals(o.guestChannelId);
        }
    }

    /**
     * Evaluates installed Host and Guest Catalog v2 logical channels against each other (within
     * the same family) and against the device's matched recommendation. Empty channels (custom
     * local imports, System Vulkan host, Stock Mesa, or custom {@code VK_DRIVER_FILES}) and
     * Host-only channels paired with their declared fallback channel never trigger false positives.
     */
    public static ChannelMismatch evaluateChannelMismatch(CatalogV2 catalog,
                                                          DeviceMatchResult match,
                                                          String hostFamily, String hostChannelId,
                                                          String guestFamily, String guestChannelId) {
        boolean hasRec = match != null && match.supported
            && !match.familyId.trim().isEmpty() && !match.channelId.trim().isEmpty();
        String recFam = hasRec ? match.familyId.trim().toLowerCase(Locale.US) : "";
        String recCh = hasRec ? match.channelId.trim() : "";

        String hFam = nn(hostFamily).trim().toLowerCase(Locale.US);
        String hCh = nn(hostChannelId).trim();
        String gFam = nn(guestFamily).trim().toLowerCase(Locale.US);
        String gCh = nn(guestChannelId).trim();

        boolean hasHost = !hFam.isEmpty() && !hCh.isEmpty();
        boolean hasGuest = !gFam.isEmpty() && !gCh.isEmpty();

        boolean hostOnlyPairedWithFallback = false;
        if (hasHost && hasGuest && catalog != null) {
            GpuChannel hMeta = catalog.channel(hCh);
            if (hMeta != null && !hMeta.supportsTarget(TARGET_GUEST)
                    && (hMeta.fallbackChannels.contains(gCh) || (hasRec && recCh.equals(gCh)))) {
                hostOnlyPairedWithFallback = true;
            }
        }

        boolean guestUsesRecFallbackForHostOnly = false;
        if (hasRec && hasGuest && catalog != null) {
            GpuChannel rMeta = catalog.channel(recCh);
            if (rMeta != null && !rMeta.supportsTarget(TARGET_GUEST) && rMeta.fallbackChannels.contains(gCh)) {
                guestUsesRecFallbackForHostOnly = true;
            }
        }

        boolean hostGuestMismatch = hasHost && hasGuest && hFam.equals(gFam)
            && !hCh.equals(gCh) && !hostOnlyPairedWithFallback;
        boolean hostNotRec = hasRec && hasHost && recFam.equals(hFam) && !recCh.equals(hCh);
        boolean guestNotRec = hasRec && hasGuest && recFam.equals(gFam)
            && !recCh.equals(gCh) && !guestUsesRecFallbackForHostOnly;

        if (!hostGuestMismatch && !hostNotRec && !guestNotRec) {
            return ChannelMismatch.NONE;
        }
        ChannelMismatchKind kind;
        if (hostGuestMismatch && (hostNotRec || guestNotRec)) {
            kind = ChannelMismatchKind.HOST_GUEST_AND_RECOMMENDED_MISMATCH;
        } else if (hostGuestMismatch) {
            kind = ChannelMismatchKind.HOST_GUEST_MISMATCH;
        } else if (hostNotRec && guestNotRec) {
            kind = ChannelMismatchKind.BOTH_NOT_RECOMMENDED;
        } else if (guestNotRec) {
            kind = ChannelMismatchKind.GUEST_NOT_RECOMMENDED;
        } else {
            kind = ChannelMismatchKind.HOST_NOT_RECOMMENDED;
        }
        return new ChannelMismatch(kind, hostGuestMismatch, hostNotRec, guestNotRec,
            recFam, recCh, hasHost ? hFam : "", hasHost ? hCh : "",
            hasGuest ? gFam : "", hasGuest ? gCh : "");
    }

    /** Formats a localized user-facing summary for an installed {@link ChannelMismatch}. */
    public static String formatChannelMismatchSummary(CatalogV2 catalog, ChannelMismatch m) {
        if (m == null || !m.hasMismatch()) return "";
        String hostLbl = channelDisplayName(catalog, m.hostChannelId);
        String guestLbl = channelDisplayName(catalog, m.guestChannelId);
        String recLbl = channelDisplayName(catalog, m.recommendedChannelId);
        switch (m.kind) {
            case HOST_GUEST_AND_RECOMMENDED_MISMATCH:
                if (m.guestNotRecommended && !m.hostNotRecommended) {
                    return I18n.t(S.turnip_channel_mismatch_guest_vs_host_rec, hostLbl, guestLbl);
                }
                if (m.hostNotRecommended && !m.guestNotRecommended) {
                    return I18n.t(S.turnip_channel_mismatch_host_vs_guest_rec, guestLbl, hostLbl);
                }
                return I18n.t(S.turnip_channel_mismatch_host_guest_rec, hostLbl, guestLbl, recLbl);
            case HOST_GUEST_MISMATCH:
                return I18n.t(S.turnip_channel_mismatch_host_guest, hostLbl, guestLbl);
            case BOTH_NOT_RECOMMENDED:
                return I18n.t(S.turnip_channel_mismatch_both_not_rec, guestLbl, recLbl);
            case GUEST_NOT_RECOMMENDED:
                return I18n.t(S.turnip_channel_mismatch_guest_not_rec, guestLbl, recLbl);
            case HOST_NOT_RECOMMENDED:
                return I18n.t(S.turnip_channel_mismatch_host_not_rec, hostLbl, recLbl);
            case NONE:
            default:
                return "";
        }
    }

    /** Formats a concise locale-independent ASCII diagnostic token string for {@link ChannelMismatch}. */
    public static String formatChannelMismatchDiagnostic(ChannelMismatch m) {
        if (m == null || !m.hasMismatch()) return "";
        StringBuilder sb = new StringBuilder(m.kind.name()).append(" (");
        boolean first = true;
        if (!m.hostChannelId.isEmpty()) {
            sb.append("host=").append(m.hostChannelId);
            first = false;
        }
        if (!m.guestChannelId.isEmpty()) {
            if (!first) sb.append(", ");
            sb.append("guest=").append(m.guestChannelId);
            first = false;
        }
        if (!m.recommendedChannelId.isEmpty()) {
            if (!first) sb.append(", ");
            sb.append("rec=").append(m.recommendedChannelId);
        }
        return sb.append(')').toString();
    }

    /* ======================== INTERNAL JSON PARSING HELPERS ======================== */

    private static Map<String, GpuFamily> parseFamiliesObject(JsonStream js) throws IOException {
        Map<String, GpuFamily> out = new LinkedHashMap<>();
        if (js.peekNonWs() != '{') {
            js.skipValue(0);
            return out;
        }
        js.expect('{');
        while (!js.tryConsume('}')) {
            String fid = js.readString();
            js.expect(':');
            if (js.peekNonWs() == '{') {
                out.put(fid, parseFamily(fid, js));
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
        return out;
    }

    private static GpuFamily parseFamily(String id, JsonStream js) throws IOException {
        js.expect('{');
        String displayNameEn = "";
        String displayNameZh = "";
        String hostBackend = "";
        HostPolicy hostPolicy = HostPolicy.DEFAULT;
        String hostLibPrefix = "";
        String guestLibName = "";
        String icdFileName = "";
        List<String> kernelDevices = Collections.emptyList();
        List<String> requiredHostCaps = Collections.emptyList();
        Map<String, String> defaultGuestEnv = Collections.emptyMap();

        while (!js.tryConsume('}')) {
            String key = js.readString();
            js.expect(':');
            switch (key) {
                case "displayName": {
                    String[] loc = parseLocalizedText(js);
                    displayNameEn = loc[0];
                    displayNameZh = loc[1];
                    break;
                }
                case "hostBackend":
                    hostBackend = readStringOrEmpty(js);
                    break;
                case "hostPolicy":
                    hostPolicy = parseHostPolicy(js);
                    break;
                case "hostLibPrefix":
                    hostLibPrefix = readStringOrEmpty(js);
                    break;
                case "guestLibName":
                    guestLibName = readStringOrEmpty(js);
                    break;
                case "icdFileName":
                    icdFileName = readStringOrEmpty(js);
                    break;
                case "kernelDevices":
                    kernelDevices = readStringList(js);
                    break;
                case "requiredHostCaps":
                    requiredHostCaps = readStringList(js);
                    break;
                case "defaultGuestEnv":
                    defaultGuestEnv = readStringMap(js);
                    break;
                default:
                    js.skipValue(0);
                    break;
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
        return new GpuFamily(
            id, displayNameEn, displayNameZh, hostBackend, hostPolicy,
            hostLibPrefix, guestLibName, icdFileName,
            kernelDevices, requiredHostCaps, defaultGuestEnv);
    }

    private static HostPolicy parseHostPolicy(JsonStream js) throws IOException {
        if (js.peekNonWs() != '{') {
            js.skipValue(0);
            return HostPolicy.DEFAULT;
        }
        js.expect('{');
        boolean autoSysVk = false;
        boolean preferSysVk = false;
        while (!js.tryConsume('}')) {
            String key = js.readString();
            js.expect(':');
            if ("autoSysVkEligible".equals(key)) {
                autoSysVk = js.readBooleanOrSkip();
            } else if ("preferSysVkBeforeCustomHost".equals(key)) {
                preferSysVk = js.readBooleanOrSkip();
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
        return new HostPolicy(autoSysVk, preferSysVk);
    }

    private static Map<String, GpuChannel> parseChannelsObject(JsonStream js) throws IOException {
        Map<String, GpuChannel> out = new LinkedHashMap<>();
        if (js.peekNonWs() != '{') {
            js.skipValue(0);
            return out;
        }
        js.expect('{');
        while (!js.tryConsume('}')) {
            String cid = js.readString();
            js.expect(':');
            if (js.peekNonWs() == '{') {
                out.put(cid, parseChannel(cid, js));
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
        return out;
    }

    private static GpuChannel parseChannel(String id, JsonStream js) throws IOException {
        js.expect('{');
        String family = "";
        String slug = "";
        String displayName = "";
        String descEn = "";
        String descZh = "";
        String status = "";
        String yankReason = "";
        boolean experimental = false;
        List<String> targets = Collections.emptyList();
        List<String> fallbackChannels = Collections.emptyList();
        Map<String, String> guestEnv = Collections.emptyMap();
        List<String> quirks = Collections.emptyList();
        String latestReleaseId = "";
        List<String> releaseIds = Collections.emptyList();

        while (!js.tryConsume('}')) {
            String key = js.readString();
            js.expect(':');
            switch (key) {
                case "family":
                    family = readStringOrEmpty(js);
                    break;
                case "slug":
                    slug = readStringOrEmpty(js);
                    break;
                case "displayName":
                    displayName = readStringOrEmpty(js);
                    break;
                case "description": {
                    String[] loc = parseLocalizedText(js);
                    descEn = loc[0];
                    descZh = loc[1];
                    break;
                }
                case "status":
                    status = readStringOrEmpty(js);
                    break;
                case "yankReason":
                    yankReason = readStringOrEmpty(js);
                    break;
                case "experimental":
                    experimental = js.readBooleanOrSkip();
                    break;
                case "targets":
                    targets = readStringList(js);
                    break;
                case "fallbackChannels":
                    fallbackChannels = readStringList(js);
                    break;
                case "guestEnv":
                    guestEnv = readStringMap(js);
                    break;
                case "quirks":
                    quirks = readStringList(js);
                    break;
                case "latestReleaseId":
                    latestReleaseId = readStringOrEmpty(js);
                    break;
                case "releaseIds":
                    releaseIds = readStringList(js);
                    break;
                default:
                    js.skipValue(0);
                    break;
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
        return new GpuChannel(
            id, family, slug, displayName, descEn, descZh,
            status, yankReason, experimental, targets, fallbackChannels,
            guestEnv, quirks, latestReleaseId, releaseIds);
    }

    private static Map<String, GpuQuirk> parseQuirksObject(JsonStream js) throws IOException {
        Map<String, GpuQuirk> out = new LinkedHashMap<>();
        if (js.peekNonWs() != '{') {
            js.skipValue(0);
            return out;
        }
        js.expect('{');
        while (!js.tryConsume('}')) {
            String qid = js.readString();
            js.expect(':');
            if (js.peekNonWs() == '{') {
                out.put(qid, parseQuirk(qid, js));
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
        return out;
    }

    private static GpuQuirk parseQuirk(String id, JsonStream js) throws IOException {
        js.expect('{');
        Boolean autoSysVkOverride = null;
        Boolean preferSysVkOverride = null;
        Map<String, String> guestEnv = Collections.emptyMap();
        int minHostVersionCode = 0;
        String noticeEn = "";
        String noticeZh = "";

        while (!js.tryConsume('}')) {
            String key = js.readString();
            js.expect(':');
            switch (key) {
                case "hostPolicyOverride":
                    if (js.peekNonWs() == '{') {
                        js.expect('{');
                        while (!js.tryConsume('}')) {
                            String pk = js.readString();
                            js.expect(':');
                            if ("autoSysVkEligible".equals(pk) && isBooleanStart(js.peekNonWs())) {
                                autoSysVkOverride = Boolean.valueOf(js.readBooleanOrSkip());
                            } else if ("preferSysVkBeforeCustomHost".equals(pk) && isBooleanStart(js.peekNonWs())) {
                                preferSysVkOverride = Boolean.valueOf(js.readBooleanOrSkip());
                            } else {
                                js.skipValue(0);
                            }
                            if (!js.tryConsume(',')) {
                                js.expect('}');
                                break;
                            }
                        }
                    } else {
                        js.skipValue(0);
                    }
                    break;
                case "guestEnv":
                    guestEnv = readStringMap(js);
                    break;
                case "compat":
                    if (js.peekNonWs() == '{') {
                        js.expect('{');
                        while (!js.tryConsume('}')) {
                            String ck = js.readString();
                            js.expect(':');
                            if ("minHostVersionCode".equals(ck)) {
                                minHostVersionCode = (int) js.readLongOrSkip();
                            } else {
                                js.skipValue(0);
                            }
                            if (!js.tryConsume(',')) {
                                js.expect('}');
                                break;
                            }
                        }
                    } else {
                        js.skipValue(0);
                    }
                    break;
                case "notice": {
                    String[] loc = parseLocalizedText(js);
                    noticeEn = loc[0];
                    noticeZh = loc[1];
                    break;
                }
                default:
                    js.skipValue(0);
                    break;
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
        return new GpuQuirk(
            id, autoSysVkOverride, preferSysVkOverride, guestEnv,
            minHostVersionCode, noticeEn, noticeZh);
    }

    private static List<DeviceRule> parseDeviceRulesArray(JsonStream js) throws IOException {
        List<DeviceRule> out = new ArrayList<>();
        if (js.peekNonWs() != '[') {
            js.skipValue(0);
            return out;
        }
        js.expect('[');
        while (!js.tryConsume(']')) {
            if (js.peekNonWs() == '{') {
                DeviceRule rule = parseDeviceRule(js);
                if (rule != null) out.add(rule);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) {
                js.expect(']');
                break;
            }
        }
        return out;
    }

    private static DeviceRule parseDeviceRule(JsonStream js) throws IOException {
        js.expect('{');
        String id = "";
        String action = "";
        DeviceRuleWhen when = null;
        String channel = "";
        List<String> quirks = Collections.emptyList();
        String reasonEn = "";
        String reasonZh = "";

        while (!js.tryConsume('}')) {
            String key = js.readString();
            js.expect(':');
            switch (key) {
                case "id":
                    id = readStringOrEmpty(js);
                    break;
                case "action":
                    action = readStringOrEmpty(js);
                    break;
                case "when":
                    when = parseDeviceRuleWhen(js);
                    break;
                case "channel":
                    channel = readStringOrEmpty(js);
                    break;
                case "quirks":
                    quirks = readStringList(js);
                    break;
                case "reason": {
                    String[] loc = parseLocalizedText(js);
                    reasonEn = loc[0];
                    reasonZh = loc[1];
                    break;
                }
                default:
                    js.skipValue(0);
                    break;
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
        if (id.isEmpty() || action.isEmpty() || when == null) return null;
        return new DeviceRule(id, action, when, channel, quirks, reasonEn, reasonZh);
    }

    private static DeviceRuleWhen parseDeviceRuleWhen(JsonStream js) throws IOException {
        if (js.peekNonWs() != '{') {
            js.skipValue(0);
            return null;
        }
        js.expect('{');
        boolean allOf = false;
        String rendererRegex = "";
        List<Integer> adrenoExact = Collections.emptyList();
        int adrenoRangeMin = -1;
        int adrenoRangeMax = -1;
        List<String> socPrefixes = Collections.emptyList();
        List<String> manufacturers = Collections.emptyList();
        Boolean requireOneUi = null;
        List<String> kernelDevicesPresent = Collections.emptyList();

        while (!js.tryConsume('}')) {
            String key = js.readString();
            js.expect(':');
            switch (key) {
                case "allOf":
                    allOf = js.readBooleanOrSkip();
                    break;
                case "rendererRegex":
                    rendererRegex = readStringOrEmpty(js);
                    break;
                case "adrenoExact":
                    adrenoExact = readIntList(js);
                    break;
                case "adrenoRange": {
                    List<Integer> range = readIntList(js);
                    if (range.size() == 2) {
                        adrenoRangeMin = range.get(0).intValue();
                        adrenoRangeMax = range.get(1).intValue();
                    }
                    break;
                }
                case "socPrefixes":
                    socPrefixes = readStringList(js);
                    break;
                case "manufacturers":
                    manufacturers = readStringList(js);
                    break;
                case "requireOneUi":
                    if (isBooleanStart(js.peekNonWs())) {
                        requireOneUi = Boolean.valueOf(js.readBooleanOrSkip());
                    } else {
                        js.skipValue(0);
                    }
                    break;
                case "kernelDevicesPresent":
                    kernelDevicesPresent = readStringList(js);
                    break;
                default:
                    js.skipValue(0);
                    break;
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
        return new DeviceRuleWhen(
            allOf, rendererRegex, adrenoExact, adrenoRangeMin, adrenoRangeMax,
            socPrefixes, manufacturers, requireOneUi, kernelDevicesPresent);
    }

    private static Map<String, ReleaseEntry> parseReleasesObject(JsonStream js) throws IOException {
        Map<String, ReleaseEntry> out = new LinkedHashMap<>();
        if (js.peekNonWs() != '{') {
            js.skipValue(0);
            return out;
        }
        js.expect('{');
        while (!js.tryConsume('}')) {
            String rid = js.readString();
            js.expect(':');
            if (js.peekNonWs() == '{') {
                ReleaseEntry entry = parseReleaseEntry(rid, js);
                if (entry != null) out.put(rid, entry);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
        return out;
    }

    private static ReleaseEntry parseReleaseEntry(String id, JsonStream js) throws IOException {
        js.expect('{');
        String channel = "";
        String tag = "";
        String date = "";
        String status = "available";
        String yankReason = "";
        int minHostVersionCode = 0;
        String vulkanApiVersion = "";
        ReleaseProvenance provenance = null;
        ReleaseAsset host = null;
        ReleaseAsset guest = null;
        ReleaseAsset unified = null;

        while (!js.tryConsume('}')) {
            String key = js.readString();
            js.expect(':');
            switch (key) {
                case "channel":
                    channel = readStringOrEmpty(js);
                    break;
                case "tag":
                    tag = readStringOrEmpty(js);
                    break;
                case "date":
                    date = readStringOrEmpty(js);
                    break;
                case "status":
                    status = readStringOrEmpty(js);
                    break;
                case "yankReason":
                    yankReason = readStringOrEmpty(js);
                    break;
                case "minHostVersionCode":
                    minHostVersionCode = (int) js.readLongOrSkip();
                    break;
                case "vulkanApiVersion":
                    vulkanApiVersion = readStringOrEmpty(js);
                    break;
                case "provenance":
                    provenance = parseProvenance(js);
                    break;
                case "host":
                    host = parseValidatedReleaseAsset(js);
                    break;
                case "guest":
                    guest = parseValidatedReleaseAsset(js);
                    break;
                case "unified":
                    unified = parseValidatedReleaseAsset(js);
                    break;
                default:
                    js.skipValue(0);
                    break;
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }

        if (channel.isEmpty() || tag.isEmpty()) return null;
        if (host == null && guest == null && unified == null) return null;
        return new ReleaseEntry(
            id, channel, tag, date, status, yankReason, minHostVersionCode,
            vulkanApiVersion, provenance, host, guest, unified);
    }

    private static ReleaseAsset parseValidatedReleaseAsset(JsonStream js) throws IOException {
        if (js.peekNonWs() != '{') {
            js.skipValue(0);
            return null;
        }
        js.expect('{');
        String name = "";
        String url = "";
        String sha256 = "";
        long size = 0L;
        int minApi = 0;
        boolean needsLibHardware = false;
        String minGlibc = "";

        while (!js.tryConsume('}')) {
            String key = js.readString();
            js.expect(':');
            switch (key) {
                case "name":
                    name = readStringOrEmpty(js);
                    break;
                case "url":
                    url = readStringOrEmpty(js);
                    break;
                case "sha256":
                    sha256 = readStringOrEmpty(js);
                    break;
                case "size":
                    size = js.readLongOrSkip();
                    break;
                case "minApi":
                    minApi = (int) js.readLongOrSkip();
                    break;
                case "needsLibHardware":
                    needsLibHardware = js.readBooleanOrSkip();
                    break;
                case "minGlibc":
                    minGlibc = readStringOrEmpty(js);
                    break;
                default:
                    js.skipValue(0);
                    break;
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }

        if (!isOfficialGpuReleaseUrl(url) || !isValidSha256Hex(sha256)
                || size <= 0L || size > MAX_PACK_BYTES) {
            return null;
        }
        return new ReleaseAsset(name, url, sha256, size, minApi, needsLibHardware, minGlibc);
    }

    private static ReleaseProvenance parseProvenance(JsonStream js) throws IOException {
        if (js.peekNonWs() != '{') {
            js.skipValue(0);
            return null;
        }
        js.expect('{');
        String recipeId = "";
        String kind = "";
        String upstreamRepo = "";
        String upstreamTag = "";
        String upstreamRef = "";
        String mesaCommit = "";
        String releaseTag = "";

        while (!js.tryConsume('}')) {
            String key = js.readString();
            js.expect(':');
            switch (key) {
                case "recipeId":
                    recipeId = readStringOrEmpty(js);
                    break;
                case "kind":
                    kind = readStringOrEmpty(js);
                    break;
                case "upstreamRepo":
                    upstreamRepo = readStringOrEmpty(js);
                    break;
                case "upstreamTag":
                    upstreamTag = readStringOrEmpty(js);
                    break;
                case "upstreamRef":
                    upstreamRef = readStringOrEmpty(js);
                    break;
                case "mesaCommit":
                    mesaCommit = readStringOrEmpty(js);
                    break;
                case "releaseTag":
                    releaseTag = readStringOrEmpty(js);
                    break;
                default:
                    js.skipValue(0);
                    break;
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
        return new ReleaseProvenance(
            recipeId, kind, upstreamRepo, upstreamTag, upstreamRef, mesaCommit, releaseTag);
    }

    private static PackUpstream parsePackUpstream(JsonStream js) throws IOException {
        if (js.peekNonWs() != '{') {
            js.skipValue(0);
            return null;
        }
        js.expect('{');
        String repo = "";
        String tag = "";
        String sourceUrl = "";
        while (!js.tryConsume('}')) {
            String key = js.readString();
            js.expect(':');
            switch (key) {
                case "repo":
                    repo = readStringOrEmpty(js);
                    break;
                case "tag":
                    tag = readStringOrEmpty(js);
                    break;
                case "sourceUrl":
                    sourceUrl = readStringOrEmpty(js);
                    break;
                default:
                    js.skipValue(0);
                    break;
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
        return new PackUpstream(repo, tag, sourceUrl);
    }

    private static PackHostSection parsePackHost(JsonStream js) throws IOException {
        if (js.peekNonWs() != '{') {
            js.skipValue(0);
            return null;
        }
        js.expect('{');
        String libraryPath = "";
        String soname = "";
        String sha256 = "";
        int minApi = 0;
        List<String> entryPoints = Collections.emptyList();
        boolean needsLibHardware = false;
        while (!js.tryConsume('}')) {
            String key = js.readString();
            js.expect(':');
            switch (key) {
                case "libraryPath":
                    libraryPath = readStringOrEmpty(js);
                    break;
                case "soname":
                    soname = readStringOrEmpty(js);
                    break;
                case "sha256":
                    sha256 = readStringOrEmpty(js);
                    break;
                case "minApi":
                    minApi = (int) js.readLongOrSkip();
                    break;
                case "entryPoints":
                    entryPoints = readStringList(js);
                    break;
                case "needsLibHardware":
                    needsLibHardware = js.readBooleanOrSkip();
                    break;
                default:
                    js.skipValue(0);
                    break;
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
        return new PackHostSection(libraryPath, soname, sha256, minApi, entryPoints, needsLibHardware);
    }

    private static PackGuestSection parsePackGuest(JsonStream js) throws IOException {
        if (js.peekNonWs() != '{') {
            js.skipValue(0);
            return null;
        }
        js.expect('{');
        String icdJsonPath = "";
        String libraryPath = "";
        String soname = "";
        String sha256 = "";
        String minGlibc = "";
        String runpath = "";
        List<String> entryPoints = Collections.emptyList();
        while (!js.tryConsume('}')) {
            String key = js.readString();
            js.expect(':');
            switch (key) {
                case "icdJsonPath":
                    icdJsonPath = readStringOrEmpty(js);
                    break;
                case "libraryPath":
                    libraryPath = readStringOrEmpty(js);
                    break;
                case "soname":
                    soname = readStringOrEmpty(js);
                    break;
                case "sha256":
                    sha256 = readStringOrEmpty(js);
                    break;
                case "minGlibc":
                    minGlibc = readStringOrEmpty(js);
                    break;
                case "runpath":
                    runpath = readStringOrEmpty(js);
                    break;
                case "entryPoints":
                    entryPoints = readStringList(js);
                    break;
                default:
                    js.skipValue(0);
                    break;
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
        return new PackGuestSection(icdJsonPath, libraryPath, soname, sha256, minGlibc, runpath, entryPoints);
    }

    private static String[] parseLocalizedText(JsonStream js) throws IOException {
        int b = js.peekNonWs();
        if (b == '"') {
            String s = js.readString();
            return new String[]{ s, s };
        }
        if (b != '{') {
            js.skipValue(0);
            return new String[]{ "", "" };
        }
        js.expect('{');
        String en = "";
        String zh = "";
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("en".equals(k)) {
                en = readStringOrEmpty(js);
            } else if ("zh-CN".equals(k) || "zh".equals(k)) {
                zh = readStringOrEmpty(js);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
        return new String[]{ en, zh };
    }

    private static String readStringOrEmpty(JsonStream js) throws IOException {
        if (js.peekNonWs() == '"') return js.readString();
        js.skipValue(0);
        return "";
    }

    private static List<String> readStringList(JsonStream js) throws IOException {
        List<String> out = new ArrayList<>();
        if (js.peekNonWs() != '[') {
            js.skipValue(0);
            return out;
        }
        js.expect('[');
        while (!js.tryConsume(']')) {
            if (js.peekNonWs() == '"') {
                out.add(js.readString());
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) {
                js.expect(']');
                break;
            }
        }
        return out;
    }

    private static List<Integer> readIntList(JsonStream js) throws IOException {
        List<Integer> out = new ArrayList<>();
        if (js.peekNonWs() != '[') {
            js.skipValue(0);
            return out;
        }
        js.expect('[');
        while (!js.tryConsume(']')) {
            int b = js.peekNonWs();
            if ((b >= '0' && b <= '9') || b == '-') {
                out.add(Integer.valueOf((int) js.readLongOrSkip()));
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) {
                js.expect(']');
                break;
            }
        }
        return out;
    }

    private static Map<String, String> readStringMap(JsonStream js) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        if (js.peekNonWs() != '{') {
            js.skipValue(0);
            return out;
        }
        js.expect('{');
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if (js.peekNonWs() == '"') {
                out.put(k, js.readString());
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
        return out;
    }

    private static boolean isBooleanStart(int ch) {
        return ch == 't' || ch == 'f';
    }

    private static String nn(String s) {
        return s != null ? s : "";
    }

    private static <T> List<T> immList(List<T> src) {
        if (src == null || src.isEmpty()) return Collections.emptyList();
        return Collections.unmodifiableList(new ArrayList<>(src));
    }

    private static <K, V> Map<K, V> immMap(Map<K, V> src) {
        if (src == null || src.isEmpty()) return Collections.emptyMap();
        return Collections.unmodifiableMap(new LinkedHashMap<>(src));
    }
}
