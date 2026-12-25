package today.honkai.oronix.template;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.JsonStream;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.store.NixStoreLogic;

/**
 * Pure-JVM custom template source model, URL normalization/SSRF validation,
 * scoped preset ID anti-shadowing, JSON codec, and third-party risk inspection
 * (zero Android and zero org.json dependencies).
 */
public final class TemplateSourceLogic {
    public static final String OFFICIAL_SOURCE_ID = "official";
    public static final String OFFICIAL_SOURCE_NAME = "Oronix Official";
    public static final int MAX_CUSTOM_SOURCES = 16;
    static final int MAX_SOURCES_JSON_BYTES = 128 * 1024;
    static final int MAX_SOURCE_ID_LEN = 40;
    static final int MAX_SOURCE_NAME_LEN = 80;
    static final int MAX_URL_LEN = 2048;
    public static final char PRESET_ID_SEP = ':';

    private static final String DEFAULT_GITHUB_BRANCH = "main";
    private static final String DEFAULT_GITHUB_INDEX_PATH = "templates/index.json";
    private static final String PUBLIC_HTTPS_SENTINEL = "https://example.invalid/";

    private TemplateSourceLogic() {}

    /* ======================== SOURCE MODEL ======================== */

    public static final class TemplateSourceSpec {
        public final String id;
        public final String name;
        public final String url;
        public final boolean builtin;

        public TemplateSourceSpec(String id, String name, String url, boolean builtin) {
            this.id = id != null ? id.trim() : "";
            this.name = sanitizeSourceName(name, this.id);
            this.url = builtin ? (url != null ? url.trim() : "") : normalizeCatalogUrl(url);
            this.builtin = builtin;
        }

        public boolean isOfficial() {
            return builtin && OFFICIAL_SOURCE_ID.equals(id);
        }

        public boolean isValidCustom() {
            return !builtin && isValidCustomSourceId(id) && !name.isEmpty() && !url.isEmpty();
        }
    }

    public static TemplateSourceSpec officialSource() {
        return new TemplateSourceSpec(OFFICIAL_SOURCE_ID, OFFICIAL_SOURCE_NAME, TemplateLogic.CATALOG_URL, true);
    }

    /* ======================== SOURCE ID & NAME VALIDATION ======================== */

    /**
     * Validates a custom template source ID: {@code [a-z0-9][a-z0-9_-]{0,39}},
     * never {@code "official"}, {@code "minimal"}, or {@link BuiltinTemplates#ID_MINIMAL}.
     */
    public static boolean isValidCustomSourceId(String raw) {
        if (raw == null || raw.isEmpty() || raw.length() > MAX_SOURCE_ID_LEN) return false;
        if (OFFICIAL_SOURCE_ID.equals(raw) || "minimal".equals(raw) || BuiltinTemplates.isMinimalId(raw)) {
            return false;
        }
        char first = raw.charAt(0);
        if (!((first >= 'a' && first <= 'z') || (first >= '0' && first <= '9'))) return false;
        for (int i = 1; i < raw.length(); i++) {
            char c = raw.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_';
            if (!ok) return false;
        }
        return true;
    }

    /** Matches {@code NixStoreLogic.isValidSourceId} ({@code [a-z0-9][a-z0-9_.-]{0,63}}). */
    public static boolean isValidPackageSourceId(String raw) {
        if (raw == null || raw.isEmpty() || raw.length() > 64) return false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                || (i > 0 && (c == '-' || c == '_' || c == '.'));
            if (!ok) return false;
        }
        return true;
    }

    public static String sanitizeCustomSourceId(String raw) {
        if (raw == null) return "";
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder();
        char prev = 0;
        for (int i = 0; i < lower.length() && sb.length() < MAX_SOURCE_ID_LEN; i++) {
            char c = lower.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                sb.append(c);
                prev = c;
            } else if ((c == '-' || c == '_' || c == ' ' || c == '.' || c == '/')
                    && sb.length() > 0 && prev != '-' && prev != '_') {
                char sep = (c == '_') ? '_' : '-';
                sb.append(sep);
                prev = sep;
            }
        }
        while (sb.length() > 0) {
            char last = sb.charAt(sb.length() - 1);
            if (last == '-' || last == '_') sb.setLength(sb.length() - 1);
            else break;
        }
        String res = sb.toString();
        return isValidCustomSourceId(res) ? res : "";
    }

    public static String allocateCustomSourceId(String preferredName, String normalizedUrl,
                                                List<TemplateSourceSpec> existing) {
        String base = sanitizeCustomSourceId(preferredName);
        if (base.isEmpty()) base = sanitizeCustomSourceId(deriveSourceName(normalizedUrl));
        if (base.isEmpty()) base = "custom";
        Set<String> used = new HashSet<>();
        if (existing != null) {
            for (TemplateSourceSpec s : existing) {
                if (s != null && !s.id.isEmpty()) used.add(s.id);
            }
        }
        if (isValidCustomSourceId(base) && !used.contains(base)) return base;
        for (int n = 2; n < 1000; n++) {
            String suffix = "-" + n;
            String prefix = base.length() + suffix.length() > MAX_SOURCE_ID_LEN
                ? base.substring(0, MAX_SOURCE_ID_LEN - suffix.length()) : base;
            while (prefix.endsWith("-") || prefix.endsWith("_")) {
                prefix = prefix.substring(0, prefix.length() - 1);
            }
            if (prefix.isEmpty()) prefix = "custom";
            String cand = prefix + suffix;
            if (isValidCustomSourceId(cand) && !used.contains(cand)) return cand;
        }
        return "custom-" + (System.currentTimeMillis() % 100000L);
    }

    public static String sanitizeSourceName(String raw, String fallback) {
        StringBuilder sb = new StringBuilder();
        if (raw != null) {
            String t = raw.trim();
            for (int i = 0; i < t.length() && sb.length() < MAX_SOURCE_NAME_LEN; i++) {
                char c = t.charAt(i);
                if (c >= 0x20 && c != 0x7f) sb.append(c);
            }
        }
        String clean = sb.toString().trim();
        if (!clean.isEmpty()) return clean;
        return fallback != null ? fallback.trim() : "";
    }

    /** Derives a human-readable display name from a normalized catalog URL or GitHub shorthand. */
    public static String deriveSourceName(String rawOrUrl) {
        String norm = normalizeCatalogUrl(rawOrUrl);
        if (norm.isEmpty()) return "";
        try {
            URL u = new URL(norm);
            String host = u.getHost() != null ? u.getHost().toLowerCase(Locale.ROOT) : "";
            String path = u.getPath() != null ? u.getPath() : "";
            if ("raw.githubusercontent.com".equals(host) || "github.com".equals(host)) {
                String trimmed = trimSlashes(path);
                String[] segs = trimmed.split("/");
                if (segs.length >= 2 && !segs[0].isEmpty() && !segs[1].isEmpty()) {
                    return sanitizeSourceName(segs[0] + "/" + segs[1], host);
                }
            }
            return sanitizeSourceName(host, "");
        } catch (MalformedURLException e) {
            return "";
        }
    }

    /* ======================== URL NORMALIZATION & SSRF VALIDATION ======================== */

    /**
     * Normalizes a remote template catalog URL or GitHub shorthand into a strictly validated HTTPS URL:
     * <ul>
     *   <li>{@code github:owner/repo} -> {@code https://raw.githubusercontent.com/owner/repo/main/templates/index.json}</li>
     *   <li>{@code github:owner/repo/branch} -> {@code https://raw.githubusercontent.com/owner/repo/branch/templates/index.json}</li>
     *   <li>{@code https://github.com/owner/repo} -> {@code https://raw.githubusercontent.com/owner/repo/main/templates/index.json}</li>
     *   <li>{@code https://github.com/owner/repo/blob/<ref>/<path>} -> {@code https://raw.githubusercontent.com/owner/repo/<ref>/<path>}</li>
     * </ul>
     * Rejects cleartext {@code http://}, URL userinfo ({@code user:pass@}), fragments, backslashes,
     * control characters, path traversal segments, and loopback/unspecified hosts via
     * {@link MirrorLogic#validateHttpRedirect}. Returns {@code ""} if invalid.
     */
    public static String normalizeCatalogUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty() || s.length() > MAX_URL_LEN) return "";
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c >= 0x7f || c == '\\' || c == '"' || c == '\'' || c == '#') return "";
        }

        String candidate;
        if (s.regionMatches(true, 0, "github:", 0, 7)) {
            candidate = expandGithubShorthand(s.substring(7));
            if (candidate.isEmpty()) return "";
        } else if (s.regionMatches(true, 0, "https://", 0, 8)) {
            candidate = "https://" + s.substring(8);
            if (hasAuthorityUserinfo(candidate)) return "";
            String rewritten = maybeRewriteGithubWebUrl(candidate);
            if (rewritten == null) return "";
            candidate = rewritten;
        } else {
            /* Reject cleartext http:// and any non-HTTPS scheme. */
            return "";
        }

        return validateStrictHttpsUrl(candidate);
    }

    private static String expandGithubShorthand(String spec) {
        if (spec == null || spec.isEmpty()) return "";
        if (spec.startsWith("/") || spec.indexOf('?') >= 0 || spec.indexOf('@') >= 0 || spec.indexOf(':') >= 0) {
            return "";
        }
        String trimmed = spec;
        while (trimmed.endsWith("/")) trimmed = trimmed.substring(0, trimmed.length() - 1);
        if (trimmed.isEmpty()) return "";
        String[] parts = trimmed.split("/", -1);
        if (parts.length < 2) return "";

        String owner = parts[0];
        String repo = stripDotGit(parts[1]);
        if (!isValidGithubOwnerOrRepo(owner) || !isValidGithubOwnerOrRepo(repo)) return "";

        if (parts.length == 2) {
            return "https://raw.githubusercontent.com/" + owner + "/" + repo
                + "/" + DEFAULT_GITHUB_BRANCH + "/" + DEFAULT_GITHUB_INDEX_PATH;
        }
        StringBuilder rest = new StringBuilder();
        for (int i = 2; i < parts.length; i++) {
            if (!isValidPathSegment(parts[i])) return "";
            if (i > 2) rest.append('/');
            rest.append(parts[i]);
        }
        if (parts.length > 3 && parts[parts.length - 1].toLowerCase(Locale.ROOT).endsWith(".json")) {
            return "https://raw.githubusercontent.com/" + owner + "/" + repo + "/" + rest;
        }
        return "https://raw.githubusercontent.com/" + owner + "/" + repo
            + "/" + rest + "/" + DEFAULT_GITHUB_INDEX_PATH;
    }

    /**
     * Rewrites {@code https://github.com/owner/repo} and {@code https://github.com/owner/repo/blob/<ref>/<path>}
     * to {@code https://raw.githubusercontent.com/...}. Returns {@code null} on malformed github.com URLs,
     * or the unchanged URL for other HTTPS hosts.
     */
    private static String maybeRewriteGithubWebUrl(String httpsUrl) {
        URL u;
        try {
            u = new URL(httpsUrl);
        } catch (MalformedURLException e) {
            return null;
        }
        String host = u.getHost() != null ? u.getHost().toLowerCase(Locale.ROOT) : "";
        if (!"github.com".equals(host) && !"www.github.com".equals(host)) {
            return httpsUrl;
        }
        if (u.getPort() != -1 || u.getUserInfo() != null) return null;
        String path = u.getPath() != null ? u.getPath() : "";
        String trimmed = trimSlashes(path);
        if (trimmed.isEmpty()) return null;
        String[] parts = trimmed.split("/", -1);
        if (parts.length < 2) return null;

        String owner = parts[0];
        String repo = stripDotGit(parts[1]);
        if (!isValidGithubOwnerOrRepo(owner) || !isValidGithubOwnerOrRepo(repo)) return null;

        String query = u.getQuery();
        if (parts.length == 2) {
            if (query != null && !query.isEmpty()) return null;
            return "https://raw.githubusercontent.com/" + owner + "/" + repo
                + "/" + DEFAULT_GITHUB_BRANCH + "/" + DEFAULT_GITHUB_INDEX_PATH;
        }
        if (parts.length >= 4 && ("blob".equals(parts[2]) || "raw".equals(parts[2]))) {
            if (parts.length < 5) return null; /* requires <ref>/<path> */
            StringBuilder refAndPath = new StringBuilder();
            for (int i = 3; i < parts.length; i++) {
                if (!isValidPathSegment(parts[i])) return null;
                if (i > 3) refAndPath.append('/');
                refAndPath.append(parts[i]);
            }
            return "https://raw.githubusercontent.com/" + owner + "/" + repo + "/" + refAndPath;
        }
        if (parts.length >= 4 && "tree".equals(parts[2])) {
            if (query != null && !query.isEmpty()) return null;
            StringBuilder branch = new StringBuilder();
            for (int i = 3; i < parts.length; i++) {
                if (!isValidPathSegment(parts[i])) return null;
                if (i > 3) branch.append('/');
                branch.append(parts[i]);
            }
            return "https://raw.githubusercontent.com/" + owner + "/" + repo
                + "/" + branch + "/" + DEFAULT_GITHUB_INDEX_PATH;
        }
        return httpsUrl;
    }

    private static String validateStrictHttpsUrl(String candidate) {
        if (candidate == null || candidate.isEmpty() || candidate.length() > MAX_URL_LEN) return "";
        if (!candidate.startsWith("https://")) return "";
        if (hasAuthorityUserinfo(candidate)) return "";

        URL u;
        try {
            u = new URL(candidate);
        } catch (MalformedURLException e) {
            return "";
        }
        if (!"https".equalsIgnoreCase(u.getProtocol())) return "";
        if (u.getUserInfo() != null) return "";
        String host = u.getHost();
        if (host == null || host.trim().isEmpty()) return "";
        int port = u.getPort();
        if (port != -1 && (port < 1 || port > 65535)) return "";
        if (u.getRef() != null) return "";

        String path = u.getPath() != null ? u.getPath() : "";
        if (hasDotDotSegment(path)) return "";

        /* Enforce HTTPS and block loopback / unspecified hosts via MirrorLogic.validateHttpRedirect. */
        if (MirrorLogic.validateHttpRedirect(PUBLIC_HTTPS_SENTINEL, PUBLIC_HTTPS_SENTINEL, candidate) != null) {
            return "";
        }
        String norm = MirrorLogic.normalizeUrl(candidate);
        if (norm.isEmpty() || !norm.startsWith("https://")) return "";
        return norm;
    }

    private static boolean hasAuthorityUserinfo(String url) {
        int start = url.indexOf("://");
        if (start < 0) return true;
        start += 3;
        int end = url.length();
        for (int i = start; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                end = i;
                break;
            }
        }
        for (int i = start; i < end; i++) {
            if (url.charAt(i) == '@') return true;
        }
        return false;
    }

    private static boolean hasDotDotSegment(String path) {
        if (path == null || path.isEmpty()) return false;
        String[] segs = path.split("/");
        for (String seg : segs) {
            if ("..".equals(seg)) return true;
        }
        return false;
    }

    private static String stripDotGit(String repo) {
        if (repo != null && repo.endsWith(".git") && repo.length() > 4) {
            return repo.substring(0, repo.length() - 4);
        }
        return repo != null ? repo : "";
    }

    private static String trimSlashes(String s) {
        if (s == null) return "";
        int a = 0;
        int b = s.length();
        while (a < b && s.charAt(a) == '/') a++;
        while (b > a && s.charAt(b - 1) == '/') b--;
        return s.substring(a, b);
    }

    private static boolean isValidGithubOwnerOrRepo(String seg) {
        if (seg == null || seg.isEmpty() || seg.length() > 100) return false;
        if (".".equals(seg) || "..".equals(seg) || seg.startsWith(".")) return false;
        for (int i = 0; i < seg.length(); i++) {
            char c = seg.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.';
            if (!ok) return false;
        }
        return true;
    }

    private static boolean isValidPathSegment(String seg) {
        if (seg == null || seg.isEmpty() || seg.length() > 128) return false;
        if (".".equals(seg) || "..".equals(seg)) return false;
        for (int i = 0; i < seg.length(); i++) {
            char c = seg.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.' || c == '+';
            if (!ok) return false;
        }
        return true;
    }

    /* ======================== SCOPED PRESET IDS (ANTI-SHADOWING) ======================== */

    /**
     * Scopes a third-party preset ID as {@code <sourceId>:<rawId>}. Official presets keep bare IDs
     * (never containing {@code ':'}), so third-party catalogs can never shadow official presets or minimal.
     */
    public static String scopePresetId(String sourceId, String rawPresetId) {
        if (!isValidCustomSourceId(sourceId) || rawPresetId == null) return "";
        String trimmed = rawPresetId.trim();
        String safe = TemplateLogic.safeTemplateId(trimmed);
        if (safe.isEmpty() || !safe.equals(trimmed) || BuiltinTemplates.isMinimalId(safe)) return "";
        return sourceId + PRESET_ID_SEP + safe;
    }

    public static boolean isScopedPresetId(String presetId) {
        if (presetId == null) return false;
        int sep = presetId.indexOf(PRESET_ID_SEP);
        if (sep <= 0 || sep != presetId.lastIndexOf(PRESET_ID_SEP) || sep >= presetId.length() - 1) {
            return false;
        }
        String srcId = presetId.substring(0, sep);
        String rawId = presetId.substring(sep + 1);
        return isValidCustomSourceId(srcId) && !scopePresetId(srcId, rawId).isEmpty();
    }

    public static String extractSourceIdFromPresetId(String presetId) {
        if (!isScopedPresetId(presetId)) return OFFICIAL_SOURCE_ID;
        return presetId.substring(0, presetId.indexOf(PRESET_ID_SEP));
    }

    /* ======================== CUSTOM SOURCES JSON CODEC ======================== */

    public static String serializeCustomSourcesJson(List<TemplateSourceSpec> sources) {
        StringBuilder sb = new StringBuilder();
        sb.append('[');
        if (sources != null) {
            Set<String> seenIds = new HashSet<>();
            int count = 0;
            for (TemplateSourceSpec src : sources) {
                if (count >= MAX_CUSTOM_SOURCES) break;
                if (src == null || !src.isValidCustom() || !seenIds.add(src.id)) continue;
                if (count > 0) sb.append(',');
                sb.append("{\"id\":").append(JsonStream.quoteJson(src.id))
                    .append(",\"name\":").append(JsonStream.quoteJson(src.name))
                    .append(",\"url\":").append(JsonStream.quoteJson(src.url))
                    .append('}');
                count++;
            }
        }
        sb.append(']');
        return sb.toString();
    }

    public static List<TemplateSourceSpec> parseCustomSourcesJson(String json) {
        List<TemplateSourceSpec> out = new ArrayList<>();
        if (json == null || json.trim().isEmpty()) return out;
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_SOURCES_JSON_BYTES) return out;
        try {
            JsonStream js = new JsonStream(new ByteArrayInputStream(bytes));
            if (js.peekNonWs() != '[') return out;
            js.expect('[');
            Set<String> seenIds = new HashSet<>();
            Set<String> seenUrls = new HashSet<>();
            while (!js.tryConsume(']')) {
                if (js.peekNonWs() == '{' && out.size() < MAX_CUSTOM_SOURCES) {
                    js.expect('{');
                    String id = "", name = "", url = "";
                    while (!js.tryConsume('}')) {
                        String k = js.readString();
                        js.expect(':');
                        if ("id".equals(k) && js.peekNonWs() == '"') id = js.readString();
                        else if ("name".equals(k) && js.peekNonWs() == '"') name = js.readString();
                        else if ("url".equals(k) && js.peekNonWs() == '"') url = js.readString();
                        else js.skipValue(0);
                        if (!js.tryConsume(',')) { js.expect('}'); break; }
                    }
                    TemplateSourceSpec spec = new TemplateSourceSpec(id, name, url, false);
                    if (spec.isValidCustom() && seenIds.add(spec.id) && seenUrls.add(spec.url)) {
                        out.add(spec);
                    }
                } else {
                    js.skipValue(0);
                }
                if (!js.tryConsume(',')) { js.expect(']'); break; }
            }
        } catch (IOException ignored) {
            return new ArrayList<>();
        }
        return out;
    }

    /* ======================== THIRD-PARTY RISK INSPECTION ======================== */

    public static final class CustomAppRisk {
        public final String key;
        public final String name;
        public final String exec;
        public final boolean terminal;
        public final String workDir;

        public CustomAppRisk(String key, String name, String exec, boolean terminal, String workDir) {
            this.key = key != null ? key : "";
            this.name = name != null ? name : "";
            this.exec = exec != null ? exec : "";
            this.terminal = terminal;
            this.workDir = workDir != null ? workDir : "";
        }
    }

    public static final class PresetRiskSummary {
        public final List<CustomAppRisk> customApps;
        public final List<String> extraEnvLines;
        public final List<String> extraArgsEntries;
        public final List<String> unfreePackages;
        public final List<String> customSourcePackages;
        public final List<String> strippedDangerousEnvKeys;

        public PresetRiskSummary(List<CustomAppRisk> customApps,
                                 List<String> extraEnvLines,
                                 List<String> extraArgsEntries,
                                 List<String> unfreePackages,
                                 List<String> customSourcePackages,
                                 List<String> strippedDangerousEnvKeys) {
            this.customApps = Collections.unmodifiableList(new ArrayList<>(customApps));
            this.extraEnvLines = Collections.unmodifiableList(new ArrayList<>(extraEnvLines));
            this.extraArgsEntries = Collections.unmodifiableList(new ArrayList<>(extraArgsEntries));
            this.unfreePackages = Collections.unmodifiableList(new ArrayList<>(unfreePackages));
            this.customSourcePackages = Collections.unmodifiableList(new ArrayList<>(customSourcePackages));
            this.strippedDangerousEnvKeys = Collections.unmodifiableList(new ArrayList<>(strippedDangerousEnvKeys));
        }

        public boolean hasCustomApps() { return !customApps.isEmpty(); }
        public boolean hasExtraEnvOrArgs() { return !extraEnvLines.isEmpty() || !extraArgsEntries.isEmpty(); }
        public boolean hasUnfreePackages() { return !unfreePackages.isEmpty(); }
        public boolean hasCustomSourcePackages() { return !customSourcePackages.isEmpty(); }
        public boolean hasStrippedDangerousEnvKeys() { return !strippedDangerousEnvKeys.isEmpty(); }

        public boolean hasSensitiveItems() {
            return hasCustomApps()
                || hasExtraEnvOrArgs()
                || hasUnfreePackages()
                || hasCustomSourcePackages()
                || hasStrippedDangerousEnvKeys();
        }
    }

    /** Extracts dangerous environment variable keys from raw {@code extraEnv} text into {@code out}. */
    static void collectDangerousEnvKeys(String rawExtraEnv, List<String> out) {
        if (rawExtraEnv == null || rawExtraEnv.trim().isEmpty() || out == null) return;
        for (String raw : rawExtraEnv.split("\\r?\\n")) {
            String s = raw.trim();
            if (s.isEmpty() || s.startsWith("#")) continue;
            String k;
            if (s.startsWith("!")) {
                k = s.substring(1).trim();
            } else if (s.startsWith("unset ") || s.startsWith("unset\t")) {
                k = s.substring(5).trim();
            } else {
                int eq = s.indexOf('=');
                if (eq <= 0) continue;
                k = s.substring(0, eq).trim();
            }
            if (GuestConfigLogic.isValidEnvKey(k) && GuestConfigLogic.isDangerousEnvKey(k) && !out.contains(k)) {
                out.add(k);
            }
        }
    }

    /**
     * Inspects a preset spec and itemizes all sensitive third-party items (custom app launchers,
     * filtered safe extraEnv lines, stripped dangerous env keys, per-app extraArgs, unfree packages,
     * and non-builtin custom Nix source packages).
     */
    public static PresetRiskSummary inspectRisks(TemplateLogic.TemplateSpec spec) {
        if (spec == null) {
            return new PresetRiskSummary(
                Collections.emptyList(), Collections.emptyList(), Collections.emptyList(),
                Collections.emptyList(), Collections.emptyList(), Collections.emptyList());
        }

        List<CustomAppRisk> customApps = new ArrayList<>();
        for (TemplateLogic.TemplateCustomApp ca : spec.customApps) {
            if (ca != null && ca.isValid()) {
                customApps.add(new CustomAppRisk(ca.key, ca.name, ca.exec, ca.terminal, ca.workDir));
            }
        }

        List<String> extraEnvLines = new ArrayList<>();
        LinkedHashSet<String> strippedSet = new LinkedHashSet<>(spec.strippedDangerousEnvKeys);
        List<String> tmpDanger = new ArrayList<>();

        if (spec.extraEnv != null && !spec.extraEnv.trim().isEmpty()) {
            collectDangerousEnvKeys(spec.extraEnv, tmpDanger);
            strippedSet.addAll(tmpDanger);
            String safeInstEnv = GuestConfigLogic.filterSafeExtraEnv(spec.extraEnv);
            if (!safeInstEnv.isEmpty()) {
                for (String line : safeInstEnv.split("\\r?\\n")) {
                    String t = line.trim();
                    if (!t.isEmpty()) extraEnvLines.add(t);
                }
            }
        }

        List<String> extraArgsEntries = new ArrayList<>();
        for (Map.Entry<String, TemplateLogic.TemplateAppOverride> e : spec.appOverrides.entrySet()) {
            String appKey = e.getKey();
            TemplateLogic.TemplateAppOverride ov = e.getValue();
            if (appKey == null || appKey.isEmpty() || ov == null) continue;
            if (ov.extraEnv != null && !ov.extraEnv.trim().isEmpty()) {
                tmpDanger.clear();
                collectDangerousEnvKeys(ov.extraEnv, tmpDanger);
                strippedSet.addAll(tmpDanger);
                String safeAppEnv = GuestConfigLogic.filterSafeExtraEnv(ov.extraEnv);
                if (!safeAppEnv.isEmpty()) {
                    for (String line : safeAppEnv.split("\\r?\\n")) {
                        String t = line.trim();
                        if (!t.isEmpty()) extraEnvLines.add(appKey + ": " + t);
                    }
                }
            }
            if (ov.extraArgs != null && !ov.extraArgs.trim().isEmpty()) {
                extraArgsEntries.add(appKey + ": " + ov.extraArgs.trim());
            }
        }

        List<String> unfreePackages = new ArrayList<>();
        List<String> customSourcePackages = new ArrayList<>();
        for (TemplateLogic.TemplatePkg pkg : spec.packages) {
            if (pkg == null || !pkg.isValid()) continue;
            String ref = pkg.sourceId + "#" + pkg.attr;
            if (pkg.allowUnfree) unfreePackages.add(ref);
            if (!NixStoreLogic.isBuiltinSourceId(pkg.sourceId)) customSourcePackages.add(ref);
        }

        return new PresetRiskSummary(
            customApps, extraEnvLines, extraArgsEntries,
            unfreePackages, customSourcePackages, new ArrayList<>(strippedSet));
    }
}
