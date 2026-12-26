package today.honkai.oronix.core;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-JVM unified update manifest schema (v1), streaming {@link JsonStream} parser,
 * and strict URL / SHA-256 / commit-rev validators shared by the Sources & Extensions Hub,
 * companion APK installer, and managed base updater (zero {@code android.*} or {@code org.json.*}).
 */
public final class UpdateManifestLogic {
    private UpdateManifestLogic() {}

    public static final String UPDATES_MANIFEST_URL =
        NixCommonLogic.ORONIX_PACKAGES_RAW_BASE + "/catalog/updates-v1.json";
    public static final String ORONIX_RELEASE_META_URL =
        "https://raw.githubusercontent.com/Era-Nova/oronix/release-meta/release-manifest.json";
    public static final String KEYBRIDGE_RELEASE_META_URL =
        "https://raw.githubusercontent.com/Era-Nova/oronix-keyboard/release-meta/release-manifest.json";
    public static final String USBBRIDGE_RELEASE_META_URL =
        "https://raw.githubusercontent.com/Era-Nova/oronix-usbbridge/release-meta/release-manifest.json";
    public static final int SCHEMA_VERSION = 1;
    public static final int MAX_MANIFEST_BYTES = 256 * 1024;
    public static final int MAX_SINGLE_MANIFEST_BYTES = 32 * 1024;
    public static final long MAX_APK_BYTES = 64L * 1024L * 1024L;

    /* Canonical Hub component IDs. */
    public static final String ID_ORONIX = "oronix";
    public static final String ID_KEYBRIDGE = "keybridge";
    public static final String ID_USBBRIDGE = "usbbridge";
    public static final String ID_AQUICAST = "aquicast";
    public static final String ID_GPU_DRIVER = "gpu_driver";
    public static final String ID_MANAGED_BASE = "managed_base";
    public static final String ID_APP_COMPAT = "app_compat";

    /* Companion package & protocol compatibility constants. */
    public static final String HOST_PACKAGE = "today.honkai.oronix";
    public static final String KEYBRIDGE_PACKAGE = "today.honkai.oronix.keybridge";
    public static final int HOST_KEYBRIDGE_PROTOCOL_VERSION = 1;
    public static final String USBBRIDGE_PACKAGE = "today.honkai.oronix.usbbridge";
    public static final int HOST_USBBRIDGE_PROTOCOL_VERSION = 1;

    /* All prefixes MUST stay lowercase because validateOfficialUrl matches against lower = url.toLowerCase(Locale.ROOT). */
    private static final String PREFIX_GITHUB_ERA_NOVA = "https://github.com/era-nova/";
    private static final String PREFIX_RAW_ERA_NOVA = "https://raw.githubusercontent.com/era-nova/";
    private static final String PREFIX_GITHUB_LEGACY = "https://github.com/qrzbing/";
    private static final String PREFIX_RAW_LEGACY = "https://raw.githubusercontent.com/qrzbing/";
    private static final int MAX_URL_LEN = 2048;
    private static final int MAX_PACKAGE_ENTRIES = 64;

    /* ======================== PUBLIC VALIDATORS ======================== */

    /** Returns the canonical single-hop raw {@code release-meta} URL for an APK component ID, or {@code ""}. */
    public static String releaseMetaUrlForId(String id) {
        if (ID_ORONIX.equals(id)) return ORONIX_RELEASE_META_URL;
        if (ID_KEYBRIDGE.equals(id)) return KEYBRIDGE_RELEASE_META_URL;
        if (ID_USBBRIDGE.equals(id)) return USBBRIDGE_RELEASE_META_URL;
        return "";
    }

    /** Returns the expected canonical Android package name for an APK component ID, or {@code ""}. */
    public static String expectedPackageNameForId(String id) {
        if (ID_ORONIX.equals(id)) return HOST_PACKAGE;
        if (ID_KEYBRIDGE.equals(id)) return KEYBRIDGE_PACKAGE;
        if (ID_USBBRIDGE.equals(id)) return USBBRIDGE_PACKAGE;
        return "";
    }

    /**
     * Selects the preferred {@link PackageRelease} between a direct per-repo {@code release-meta}
     * entry and a legacy {@code updates-v1.json} fallback. Ignores null or {@code versionCode <= 0}
     * entries; when both are valid, higher {@code versionCode} wins, and on equal
     * {@code versionCode} prefers {@code direct} unless {@code direct} lacks a valid direct
     * download while {@code legacyFallback} provides one.
     */
    public static PackageRelease selectPreferredPackageRelease(PackageRelease direct,
                                                               PackageRelease legacyFallback) {
        boolean directValid = direct != null && direct.versionCode > 0;
        boolean legacyValid = legacyFallback != null && legacyFallback.versionCode > 0;
        if (directValid && legacyValid) {
            if (direct.versionCode > legacyFallback.versionCode) return direct;
            if (direct.versionCode < legacyFallback.versionCode) return legacyFallback;
            if (!direct.isValidDirectDownload() && legacyFallback.isValidDirectDownload()) {
                return legacyFallback;
            }
            return direct;
        }
        if (directValid) return direct;
        if (legacyValid) return legacyFallback;
        return null;
    }

    /** Strict 40-character lowercase hex Git commit SHA validation. */
    public static boolean isValidCommitRev(String rev) {
        if (rev == null || rev.length() != 40) return false;
        for (int i = 0; i < 40; i++) {
            char c = rev.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    /** Strict 64-character lowercase hex SHA-256 validation. */
    public static boolean isValidSha256(String hex) {
        if (hex == null || hex.length() != 64) return false;
        for (int i = 0; i < 64; i++) {
            char c = hex.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    /**
     * Validates and normalizes a 64-character hex SHA-256 digest to strict lowercase hex.
     * Returns {@code ""} if {@code raw} is null, wrong length, or contains non-hex characters.
     */
    public static String normalizeSha256(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.length() != 64) return "";
        StringBuilder sb = new StringBuilder(64);
        for (int i = 0; i < 64; i++) {
            char c = s.charAt(i);
            if ((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')) {
                sb.append(c);
            } else if (c >= 'A' && c <= 'F') {
                sb.append((char) (c - 'A' + 'a'));
            } else {
                return "";
            }
        }
        return sb.toString();
    }

    /**
     * Validates an official GitHub download URL: strictly HTTPS-only, zero userinfo/control/
     * fragment/traversal chars, non-loopback host, and strictly allowlisted to
     * {@code https://github.com/Era-Nova/} / {@code https://raw.githubusercontent.com/Era-Nova/}
     * (plus legacy {@code qrzbing/} during org migration) with a valid {@code <repo>/<path>} subpath.
     */
    public static boolean isAllowedOfficialUrl(String url) {
        return validateOfficialUrl(url, true, 2);
    }

    /**
     * Validates an official GitHub release page URL: strictly HTTPS-only, zero userinfo/control/
     * fragment/traversal chars, and strictly allowlisted to {@code https://github.com/Era-Nova/}
     * (plus legacy {@code qrzbing/} during org migration).
     */
    public static boolean isAllowedReleaseUrl(String url) {
        return validateOfficialUrl(url, false, 1);
    }

    private static boolean validateOfficialUrl(String url, boolean allowRawHost, int minSubSegments) {
        if (url == null || url.isEmpty() || url.length() > MAX_URL_LEN) return false;
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c <= 0x20 || c >= 0x7f || c == '@' || c == '\\' || c == '#' || c == '"' || c == '\'') {
                return false;
            }
        }
        String lower = url.toLowerCase(Locale.ROOT);
        int pathStart;
        String expectedHost;
        if (lower.startsWith(PREFIX_GITHUB_ERA_NOVA)) {
            pathStart = PREFIX_GITHUB_ERA_NOVA.length();
            expectedHost = "github.com";
        } else if (lower.startsWith(PREFIX_GITHUB_LEGACY)) {
            pathStart = PREFIX_GITHUB_LEGACY.length();
            expectedHost = "github.com";
        } else if (allowRawHost && lower.startsWith(PREFIX_RAW_ERA_NOVA)) {
            pathStart = PREFIX_RAW_ERA_NOVA.length();
            expectedHost = "raw.githubusercontent.com";
        } else if (allowRawHost && lower.startsWith(PREFIX_RAW_LEGACY)) {
            pathStart = PREFIX_RAW_LEGACY.length();
            expectedHost = "raw.githubusercontent.com";
        } else {
            return false;
        }
        if (pathStart >= url.length()) return false;

        /* Structural URL parsing & SSRF defense-in-depth. */
        URL u;
        try {
            u = new URL(url);
        } catch (MalformedURLException e) {
            return false;
        }
        if (!"https".equalsIgnoreCase(u.getProtocol())) return false;
        if (u.getUserInfo() != null) return false;
        if (u.getPort() != -1) return false;
        String host = u.getHost();
        if (host == null || !expectedHost.equalsIgnoreCase(host)) return false;
        if (MirrorLogic.isLoopbackOrUnspecifiedHost(host)) return false;
        if (MirrorLogic.validateHttpRedirect("https://github.com/", "https://github.com/", url) != null) {
            return false;
        }

        String rest = url.substring(pathStart);
        int q = rest.indexOf('?');
        String subPath = q >= 0 ? rest.substring(0, q) : rest;
        if (subPath.isEmpty() || subPath.startsWith("/") || subPath.endsWith("/")) return false;
        String lowerSub = subPath.toLowerCase(Locale.ROOT);
        if (lowerSub.contains("%2e") || lowerSub.contains("%2f")
                || lowerSub.contains("%5c") || lowerSub.contains("%00")) {
            return false;
        }

        String[] segs = subPath.split("/", -1);
        if (segs.length < minSubSegments) return false;
        if (!isSafeRepoIdent(segs[0])) return false;
        for (String seg : segs) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) return false;
        }
        return true;
    }

    private static boolean isSafeRepoIdent(String s) {
        if (s == null || s.isEmpty() || s.length() > 100) return false;
        if (".".equals(s) || "..".equals(s) || s.contains("..")) return false;
        char first = s.charAt(0);
        if (first == '.' || first == '-') return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.';
            if (!ok) return false;
        }
        return true;
    }

    /* ======================== IMMUTABLE DATA MODELS ======================== */

    public static final class BaseRelease {
        public final String rev;
        public final String date;
        public final String summaryEn;
        public final String summaryZh;

        public BaseRelease(String rev, String date, String summaryEn, String summaryZh) {
            String trimmedRev = rev != null ? rev.trim() : "";
            this.rev = isValidCommitRev(trimmedRev) ? trimmedRev : "";
            this.date = sanitizeSingleLine(date, 64);
            this.summaryEn = sanitizeShortText(summaryEn, 512);
            this.summaryZh = sanitizeShortText(summaryZh, 512);
        }

        public boolean isValid() {
            return isValidCommitRev(rev);
        }

        public String summary(boolean zh) {
            return zh
                ? (!summaryZh.isEmpty() ? summaryZh : summaryEn)
                : (!summaryEn.isEmpty() ? summaryEn : summaryZh);
        }
    }

    public static final class PackageRelease {
        public final String id;
        public final String packageName;
        public final int versionCode;
        public final String versionName;
        public final String sha256;
        public final long sizeBytes;
        public final String apkUrl;
        public final String releaseUrl;
        public final int minHostVersionCode;
        public final int protocolVersion;
        public final String date;
        public final String summaryEn;
        public final String summaryZh;

        public PackageRelease(String id, String packageName, int versionCode, String versionName,
                              String sha256, long sizeBytes, String apkUrl, String releaseUrl,
                              int minHostVersionCode, int protocolVersion,
                              String date, String summaryEn, String summaryZh) {
            this.id = sanitizeSingleLine(id, 64);
            this.packageName = sanitizeSingleLine(packageName, 128);
            this.versionCode = Math.max(0, versionCode);
            this.versionName = sanitizeSingleLine(versionName, 64);
            this.sha256 = normalizeSha256(sha256);
            this.sizeBytes = sizeBytes > 0L ? sizeBytes : 0L;
            String cleanApk = apkUrl != null ? apkUrl.trim() : "";
            this.apkUrl = isAllowedOfficialUrl(cleanApk) ? cleanApk : "";
            String cleanRel = releaseUrl != null ? releaseUrl.trim() : "";
            this.releaseUrl = isAllowedReleaseUrl(cleanRel) ? cleanRel : "";
            this.minHostVersionCode = Math.max(0, minHostVersionCode);
            this.protocolVersion = Math.max(0, protocolVersion);
            this.date = sanitizeSingleLine(date, 64);
            this.summaryEn = sanitizeShortText(summaryEn, 512);
            this.summaryZh = sanitizeShortText(summaryZh, 512);
        }

        public boolean isValidDirectDownload() {
            return versionCode > 0
                && !apkUrl.isEmpty()
                && isValidSha256(sha256)
                && sizeBytes > 0L
                && sizeBytes <= MAX_APK_BYTES;
        }

        public String summary(boolean zh) {
            return zh
                ? (!summaryZh.isEmpty() ? summaryZh : summaryEn)
                : (!summaryEn.isEmpty() ? summaryEn : summaryZh);
        }
    }

    public static final class UpdateManifest {
        public final int schemaVersion;
        public final String generatedAt;
        public final BaseRelease base;
        public final Map<String, PackageRelease> packages;

        public UpdateManifest(int schemaVersion, String generatedAt, BaseRelease base,
                              Map<String, PackageRelease> packages) {
            this.schemaVersion = schemaVersion;
            this.generatedAt = sanitizeSingleLine(generatedAt, 64);
            this.base = (base != null && base.isValid()) ? base : null;
            Map<String, PackageRelease> copy = new LinkedHashMap<>();
            if (packages != null) {
                for (Map.Entry<String, PackageRelease> e : packages.entrySet()) {
                    if (e.getKey() != null && !e.getKey().trim().isEmpty() && e.getValue() != null) {
                        copy.put(e.getKey().trim(), e.getValue());
                    }
                }
            }
            this.packages = Collections.unmodifiableMap(copy);
        }

        public PackageRelease packageRelease(String id) {
            if (id == null) return null;
            return packages.get(id);
        }

        /**
         * Parses an {@code updates-v1.json} manifest via {@link JsonStream}.
         * Enforces strict {@code schemaVersion == 1}, size <= {@link #MAX_MANIFEST_BYTES},
         * and rejects malformed JSON or trailing tokens with {@link IllegalArgumentException}.
         * Unknown fields are gracefully skipped for forward compatibility.
         */
        public static UpdateManifest parse(String json) {
            if (json == null || json.trim().isEmpty()) {
                throw new IllegalArgumentException("empty updates manifest");
            }
            String src = json.startsWith("\uFEFF") ? json.substring(1) : json;
            byte[] raw = src.getBytes(StandardCharsets.UTF_8);
            if (raw.length > MAX_MANIFEST_BYTES) {
                throw new IllegalArgumentException("updates manifest exceeds " + MAX_MANIFEST_BYTES + " bytes");
            }
            try {
                JsonStream js = new JsonStream(new ByteArrayInputStream(raw));
                if (js.peekNonWs() != '{') {
                    throw new IllegalArgumentException("updates manifest root must be a JSON object");
                }
                js.expect('{');

                boolean hasSchemaVersion = false;
                int schemaVersion = -1;
                String generatedAt = "";
                BaseRelease base = null;
                Map<String, PackageRelease> packages = new LinkedHashMap<>();

                while (!js.tryConsume('}')) {
                    String k = js.readString();
                    js.expect(':');
                    if ("schemaVersion".equals(k)) {
                        hasSchemaVersion = true;
                        schemaVersion = readStrictInt(js);
                    } else if ("generatedAt".equals(k)) {
                        generatedAt = readStringOrSkip(js);
                    } else if ("base".equals(k)) {
                        if (js.peekNonWs() == '{') {
                            base = parseBaseObject(js);
                        } else {
                            js.skipValue(0);
                        }
                    } else if ("packages".equals(k)) {
                        if (js.peekNonWs() == '{') {
                            parsePackagesMap(js, packages);
                        } else {
                            js.skipValue(0);
                        }
                    } else {
                        js.skipValue(0);
                    }
                    if (!js.tryConsume(',')) {
                        js.expect('}');
                        break;
                    }
                }
                if (js.peekNonWs() >= 0) {
                    throw new IllegalArgumentException("trailing data after updates manifest JSON");
                }
                if (!hasSchemaVersion || schemaVersion != SCHEMA_VERSION) {
                    throw new IllegalArgumentException("unsupported updates manifest schemaVersion: " + schemaVersion);
                }
                return new UpdateManifest(schemaVersion, generatedAt, base, packages);
            } catch (IllegalArgumentException e) {
                throw e;
            } catch (IOException e) {
                throw new IllegalArgumentException("malformed updates manifest JSON: " + e.getMessage(), e);
            }
        }
    }

    /** Convenience alias delegating to {@link UpdateManifest#parse(String)}. */
    public static UpdateManifest parse(String json) {
        return UpdateManifest.parse(json);
    }

    /**
     * Parses a per-repository single-package {@code release-manifest.json} (schema v1) via
     * {@link JsonStream}. Enforces strict {@code schemaVersion == 1}, UTF-8 byte length
     * {@code <= MAX_SINGLE_MANIFEST_BYTES}, zero trailing tokens, strict {@code id} and
     * {@code packageName} equality against expected values, and {@code versionCode > 0}.
     * Unknown top-level fields are gracefully skipped for forward compatibility.
     */
    public static PackageRelease parseSinglePackageManifest(String json,
                                                            String expectedId,
                                                            String expectedPackageName) {
        String expId = expectedId != null ? expectedId.trim() : "";
        String expPkg = expectedPackageName != null ? expectedPackageName.trim() : "";
        if (expId.isEmpty() || expPkg.isEmpty()) {
            throw new IllegalArgumentException("expectedId and expectedPackageName must be non-empty");
        }
        if (json == null || json.trim().isEmpty()) {
            throw new IllegalArgumentException("empty release manifest");
        }
        String src = json.startsWith("\uFEFF") ? json.substring(1) : json;
        byte[] raw = src.getBytes(StandardCharsets.UTF_8);
        if (raw.length > MAX_SINGLE_MANIFEST_BYTES) {
            throw new IllegalArgumentException(
                "release manifest exceeds " + MAX_SINGLE_MANIFEST_BYTES + " bytes");
        }
        try {
            JsonStream js = new JsonStream(new ByteArrayInputStream(raw));
            if (js.peekNonWs() != '{') {
                throw new IllegalArgumentException("release manifest root must be a JSON object");
            }
            js.expect('{');

            boolean hasSchemaVersion = false;
            int schemaVersion = -1;
            PackageFields fields = new PackageFields();

            while (!js.tryConsume('}')) {
                String k = js.readString();
                js.expect(':');
                if ("schemaVersion".equals(k)) {
                    hasSchemaVersion = true;
                    schemaVersion = readStrictInt(js);
                } else if (!fields.readField(k, js)) {
                    js.skipValue(0);
                }
                if (!js.tryConsume(',')) {
                    js.expect('}');
                    break;
                }
            }
            if (js.peekNonWs() >= 0) {
                throw new IllegalArgumentException("trailing data after release manifest JSON");
            }
            if (!hasSchemaVersion || schemaVersion != SCHEMA_VERSION) {
                throw new IllegalArgumentException(
                    "unsupported release manifest schemaVersion: " + schemaVersion);
            }
            PackageRelease pkg = fields.build("");
            if (!expId.equals(pkg.id)) {
                throw new IllegalArgumentException("release manifest id mismatch: " + pkg.id);
            }
            if (!expPkg.equals(pkg.packageName)) {
                throw new IllegalArgumentException(
                    "release manifest packageName mismatch: " + pkg.packageName);
            }
            if (pkg.versionCode <= 0) {
                throw new IllegalArgumentException("release manifest versionCode must be positive");
            }
            return pkg;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (IOException e) {
            throw new IllegalArgumentException("malformed release manifest JSON: " + e.getMessage(), e);
        }
    }

    /* ======================== STREAMING PARSER HELPERS ======================== */

    private static BaseRelease parseBaseObject(JsonStream js) throws IOException {
        js.expect('{');
        String rev = "";
        String date = "";
        String summaryEn = "";
        String summaryZh = "";

        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("rev".equals(k)) {
                rev = readStringOrSkip(js);
            } else if ("date".equals(k)) {
                date = readStringOrSkip(js);
            } else if ("summary".equals(k)) {
                String[] loc = readLocalizedSummary(js);
                if (!loc[0].isEmpty()) summaryEn = loc[0];
                if (!loc[1].isEmpty()) summaryZh = loc[1];
            } else if ("summaryEn".equals(k)) {
                String s = readStringOrSkip(js);
                if (!s.isEmpty()) summaryEn = s;
            } else if ("summaryZh".equals(k)) {
                String s = readStringOrSkip(js);
                if (!s.isEmpty()) summaryZh = s;
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
        String cleanRev = rev.trim();
        if (!isValidCommitRev(cleanRev)) return null;
        return new BaseRelease(cleanRev, date, summaryEn, summaryZh);
    }

    private static void parsePackagesMap(JsonStream js, Map<String, PackageRelease> out) throws IOException {
        js.expect('{');
        while (!js.tryConsume('}')) {
            String key = sanitizeSingleLine(js.readString(), 64);
            js.expect(':');
            if (!key.isEmpty() && out.size() < MAX_PACKAGE_ENTRIES && js.peekNonWs() == '{') {
                PackageRelease pkg = parsePackageObject(js, key);
                if (pkg != null) out.put(key, pkg);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
    }

    private static final class PackageFields {
        String explicitId = "";
        String packageName = "";
        int versionCode = 0;
        String versionName = "";
        String sha256 = "";
        long sizeBytes = 0L;
        boolean hasSizeBytes = false;
        long fallbackSize = 0L;
        String apkUrl = "";
        String releaseUrl = "";
        int minHostVersionCode = 0;
        int protocolVersion = 0;
        String date = "";
        String summaryEn = "";
        String summaryZh = "";

        boolean readField(String k, JsonStream js) throws IOException {
            if ("id".equals(k)) {
                explicitId = sanitizeSingleLine(readStringOrSkip(js), 64);
                return true;
            }
            if ("packageName".equals(k)) {
                packageName = readStringOrSkip(js);
                return true;
            }
            if ("versionCode".equals(k)) {
                versionCode = readNonNegativeInt(js);
                return true;
            }
            if ("versionName".equals(k)) {
                versionName = readStringOrSkip(js);
                return true;
            }
            if ("sha256".equals(k)) {
                sha256 = readStringOrSkip(js);
                return true;
            }
            if ("sizeBytes".equals(k)) {
                hasSizeBytes = true;
                sizeBytes = readNonNegativeLong(js);
                return true;
            }
            if ("size".equals(k)) {
                fallbackSize = readNonNegativeLong(js);
                return true;
            }
            if ("apkUrl".equals(k)) {
                apkUrl = readStringOrSkip(js);
                return true;
            }
            if ("releaseUrl".equals(k)) {
                releaseUrl = readStringOrSkip(js);
                return true;
            }
            if ("minHostVersionCode".equals(k)) {
                minHostVersionCode = readNonNegativeInt(js);
                return true;
            }
            if ("protocolVersion".equals(k)) {
                protocolVersion = readNonNegativeInt(js);
                return true;
            }
            if ("date".equals(k)) {
                date = readStringOrSkip(js);
                return true;
            }
            if ("summary".equals(k)) {
                String[] loc = readLocalizedSummary(js);
                if (!loc[0].isEmpty()) summaryEn = loc[0];
                if (!loc[1].isEmpty()) summaryZh = loc[1];
                return true;
            }
            if ("summaryEn".equals(k)) {
                String s = readStringOrSkip(js);
                if (!s.isEmpty()) summaryEn = s;
                return true;
            }
            if ("summaryZh".equals(k)) {
                String s = readStringOrSkip(js);
                if (!s.isEmpty()) summaryZh = s;
                return true;
            }
            return false;
        }

        PackageRelease build(String defaultId) {
            String effId = !explicitId.isEmpty() ? explicitId : defaultId;
            long effSize = hasSizeBytes ? sizeBytes : fallbackSize;
            return new PackageRelease(
                effId, packageName, versionCode, versionName,
                sha256, effSize, apkUrl, releaseUrl,
                minHostVersionCode, protocolVersion,
                date, summaryEn, summaryZh);
        }
    }

    private static PackageRelease parsePackageObject(JsonStream js, String mapKey) throws IOException {
        js.expect('{');
        PackageFields fields = new PackageFields();

        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if (!fields.readField(k, js)) {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
        return fields.build(mapKey);
    }

    /**
     * Reads either a plain string (returned as {@code [en, ""]}) or a localized map
     * {@code {"en": "...", "zh": "..."}} / {@code {"en": "...", "zh-CN": "..."}}.
     */
    private static String[] readLocalizedSummary(JsonStream js) throws IOException {
        int b = js.peekNonWs();
        if (b == '"') {
            return new String[]{ js.readString().trim(), "" };
        }
        if (b != '{') {
            js.skipValue(0);
            return new String[]{ "", "" };
        }
        js.expect('{');
        String en = "";
        String zhCn = "";
        String zhAny = "";
        while (!js.tryConsume('}')) {
            String lang = js.readString().trim();
            js.expect(':');
            if (js.peekNonWs() == '"') {
                String val = js.readString().trim();
                if (!val.isEmpty()) {
                    if ("en".equalsIgnoreCase(lang)) {
                        en = val;
                    } else if ("zh-CN".equalsIgnoreCase(lang)) {
                        zhCn = val;
                    } else if ("zh".equalsIgnoreCase(lang)
                            || lang.toLowerCase(Locale.ROOT).startsWith("zh-")) {
                        if (zhAny.isEmpty()) zhAny = val;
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
        String zh = !zhCn.isEmpty() ? zhCn : zhAny;
        return new String[]{ en, zh };
    }

    private static String readStringOrSkip(JsonStream js) throws IOException {
        if (js.peekNonWs() == '"') return js.readString();
        js.skipValue(0);
        return "";
    }

    private static int readStrictInt(JsonStream js) throws IOException {
        int b = js.peekNonWs();
        if ((b >= '0' && b <= '9') || b == '-') {
            long v = js.readLongOrSkip();
            if (v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE) return (int) v;
            return -1;
        }
        js.skipValue(0);
        return -1;
    }

    private static int readNonNegativeInt(JsonStream js) throws IOException {
        int b = js.peekNonWs();
        if ((b >= '0' && b <= '9') || b == '-') {
            long v = js.readLongOrSkip();
            if (v <= 0L) return 0;
            return v > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) v;
        }
        js.skipValue(0);
        return 0;
    }

    private static long readNonNegativeLong(JsonStream js) throws IOException {
        int b = js.peekNonWs();
        if ((b >= '0' && b <= '9') || b == '-') {
            long v = js.readLongOrSkip();
            return v > 0L ? v : 0L;
        }
        js.skipValue(0);
        return 0L;
    }

    private static String sanitizeSingleLine(String raw, int maxLen) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(Math.min(s.length(), maxLen));
        for (int i = 0; i < s.length() && sb.length() < maxLen; i++) {
            char c = s.charAt(i);
            if (c >= 0x20 && c != 0x7f) sb.append(c);
        }
        return sb.toString().trim();
    }

    private static String sanitizeShortText(String raw, int maxLen) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(Math.min(s.length(), maxLen));
        for (int i = 0; i < s.length() && sb.length() < maxLen; i++) {
            char c = s.charAt(i);
            if (c == '\n' || (c >= 0x20 && c != 0x7f)) sb.append(c);
        }
        return sb.toString().trim();
    }
}
