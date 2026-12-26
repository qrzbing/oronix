package today.honkai.oronix.core;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-JVM GitHub 3-state mirror policy, public mirror cooldown tracker, candidate URL builder,
 * custom GitHub token validation/scope guards, and HTTP 429/403 rate-limit header parser
 * (zero Android or org.json dependencies).
 */
public final class GithubMirrorPolicy {
    private GithubMirrorPolicy() {}

    public static final String GH_MIRROR_MODE_AUTO = "auto";
    public static final String GH_MIRROR_MODE_DIRECT = "direct";
    public static final String GH_MIRROR_MODE_CUSTOM = "custom";

    static final List<String> PUBLIC_GITHUB_MIRRORS = Collections.unmodifiableList(Arrays.asList(
        "https://hk.gh-proxy.org",
        "https://gh-proxy.com"
    ));

    static final long MIRROR_COOLDOWN_MS = 10L * 60L * 1000L;
    public static final int MIRROR_CONNECT_TIMEOUT_MS = 8000;

    public static final class MirrorCooldown {
        private final Map<String, Long> failedAtMs = new HashMap<>();

        public synchronized void recordFailure(String mirrorPrefix, long nowMs) {
            String key = MirrorLogic.normalizeUrl(mirrorPrefix);
            if (!key.isEmpty()) failedAtMs.put(key, nowMs);
        }

        public synchronized void recordSuccess(String mirrorPrefix) {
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

    public static final MirrorCooldown SHARED_MIRROR_COOLDOWN = new MirrorCooldown();

    public static final class CandidateUrl {
        public final String url;
        public final String mirrorPrefix;

        public CandidateUrl(String url, String mirrorPrefix) {
            this.url = url;
            this.mirrorPrefix = mirrorPrefix != null ? mirrorPrefix : "";
        }

        public boolean isMirrored() {
            return !mirrorPrefix.isEmpty();
        }
    }

    private static boolean isGithubHostUrl(String cleanUrl) {
        return cleanUrl.startsWith("https://github.com/")
            || cleanUrl.startsWith("https://api.github.com/")
            || cleanUrl.startsWith("https://raw.githubusercontent.com/")
            || cleanUrl.startsWith("https://gist.githubusercontent.com/");
    }

    /** Rewrites a GitHub HTTPS URL through an optional ghproxy-style prefix ({@code <prefix>/https://...}). */
    static String applyGithubMirror(String url, String mirrorPrefix) {
        String cleanUrl = MirrorLogic.normalizeUrl(url);
        if (cleanUrl.isEmpty()) return "";
        String prefix = MirrorLogic.normalizeUrl(mirrorPrefix);
        if (prefix.isEmpty()) return cleanUrl;
        if (!isGithubHostUrl(cleanUrl)) {
            return cleanUrl;
        }
        return prefix + "/" + cleanUrl;
    }

    public static boolean isPublicGithubMirror(String prefix) {
        String norm = MirrorLogic.normalizeUrl(prefix);
        return !norm.isEmpty() && PUBLIC_GITHUB_MIRRORS.contains(norm);
    }

    static String firstHealthyPublicMirror(MirrorCooldown cooldown, long nowMs) {
        for (String m : PUBLIC_GITHUB_MIRRORS) {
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

    public static boolean shouldPreferCnMirror(String mirrorMode, boolean isChinese, String effectiveProxy) {
        boolean noProxy = effectiveProxy == null || effectiveProxy.trim().isEmpty();
        return GH_MIRROR_MODE_AUTO.equals(mirrorMode) && isChinese && noProxy;
    }

    public static boolean hasMirroredCandidate(List<CandidateUrl> candidates) {
        if (candidates == null) return false;
        for (CandidateUrl c : candidates) {
            if (c != null && c.isMirrored()) return true;
        }
        return false;
    }

    static List<CandidateUrl> buildGithubCandidateUrls(String targetUrl, String mirrorMode,
                                                       String customMirror, boolean isChinese,
                                                       String effectiveProxy, MirrorCooldown cooldown,
                                                       long nowMs) {
        String clean = MirrorLogic.normalizeUrl(targetUrl);
        if (clean.isEmpty()) return Collections.emptyList();
        if (!isGithubHostUrl(clean)) {
            return Collections.singletonList(new CandidateUrl(clean, ""));
        }
        List<CandidateUrl> out = new ArrayList<>();
        if (GH_MIRROR_MODE_CUSTOM.equals(mirrorMode)) {
            String normCustom = MirrorLogic.normalizeUrl(customMirror);
            if (!normCustom.isEmpty()) {
                out.add(new CandidateUrl(applyGithubMirror(clean, normCustom), normCustom));
            }
            out.add(new CandidateUrl(clean, ""));
            return out;
        }
        if (shouldPreferCnMirror(mirrorMode, isChinese, effectiveProxy)) {
            for (String m : PUBLIC_GITHUB_MIRRORS) {
                if (cooldown == null || !cooldown.isInCooldown(m, nowMs)) {
                    out.add(new CandidateUrl(applyGithubMirror(clean, m), m));
                }
            }
            out.add(new CandidateUrl(clean, ""));
            return out;
        }
        out.add(new CandidateUrl(clean, ""));
        return out;
    }

    /* ======================== CUSTOM GITHUB TOKEN & RATE-LIMIT PROBING ======================== */

    public static final String GITHUB_RATE_LIMIT_URL = "https://api.github.com/rate_limit";
    private static final int MIN_TOKEN_LEN = 8;
    private static final int MAX_TOKEN_LEN = 512;
    private static final String[] KNOWN_TOKEN_PREFIXES = {
        "github_pat_", "ghp_", "gho_", "ghu_", "ghs_", "ghr_"
    };

    /**
     * Validates and normalizes a user-supplied GitHub Personal Access Token.
     * Strips optional {@code github.com=}, {@code Bearer }, or {@code token } prefixes for copy-paste
     * convenience, then enforces length 8..512 and strict ASCII {@code [A-Za-z0-9._-]} characters
     * (rejecting whitespace, CR/LF, {@code #}, {@code =}, quotes, and slashes for safe HTTP header
     * and {@code nix.conf} serialization). Returns {@code ""} if empty or invalid.
     */
    public static String normalizeGithubToken(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        if (s.regionMatches(true, 0, "github.com=", 0, 11)) {
            s = s.substring(11).trim();
        } else if (s.regionMatches(true, 0, "bearer ", 0, 7)) {
            s = s.substring(7).trim();
        } else if (s.regionMatches(true, 0, "token ", 0, 6)) {
            s = s.substring(6).trim();
        }
        if (s.length() < MIN_TOKEN_LEN || s.length() > MAX_TOKEN_LEN) return "";
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.';
            if (!ok) return "";
        }
        return s;
    }

    /** Formats a UI-only masked summary such as {@code ghp_••••1234} (never use in diagnostics). */
    public static String maskGithubToken(String raw) {
        String clean = normalizeGithubToken(raw);
        if (clean.isEmpty()) return "";
        String tail = clean.substring(clean.length() - 4);
        for (String pfx : KNOWN_TOKEN_PREFIXES) {
            if (clean.startsWith(pfx) && clean.length() > pfx.length() + 4) {
                return pfx + "\u2022\u2022\u2022\u2022" + tail;
            }
        }
        if (clean.length() >= 10) {
            return clean.substring(0, 4) + "\u2022\u2022\u2022\u2022" + tail;
        }
        return "\u2022\u2022\u2022\u2022" + tail;
    }

    /**
     * Strict per-hop guard controlling when {@code Authorization: Bearer <token>} may be attached.
     * Allows ONLY direct HTTPS requests to first-party GitHub hosts on default port 443 with no
     * URL userinfo. Rejects all HTTP URLs, public/custom mirrors, third-party redirect targets,
     * and GitHub presigned object-storage CDNs ({@code objects.githubusercontent.com},
     * {@code release-assets.githubusercontent.com}).
     */
    public static boolean shouldAttachGithubToken(String urlStr) {
        String clean = MirrorLogic.normalizeUrl(urlStr);
        if (clean.isEmpty()) return false;
        URL u;
        try {
            u = new URL(clean);
        } catch (MalformedURLException e) {
            return false;
        }
        if (!"https".equalsIgnoreCase(u.getProtocol())) return false;
        if (u.getUserInfo() != null) return false;
        int port = u.getPort();
        if (port != -1 && port != 443) return false;
        String host = u.getHost();
        if (host == null || host.isEmpty()) return false;
        String lower = host.toLowerCase(Locale.ROOT);
        return "api.github.com".equals(lower)
            || "github.com".equals(lower)
            || "codeload.github.com".equals(lower)
            || "raw.githubusercontent.com".equals(lower)
            || "gist.githubusercontent.com".equals(lower);
    }

    public static final class RateLimitStatus {
        public final int httpCode;
        public final int limit;
        public final int remaining;
        public final long resetWaitSec;

        public RateLimitStatus(int httpCode, int limit, int remaining, long resetWaitSec) {
            this.httpCode = httpCode;
            this.limit = limit;
            this.remaining = remaining;
            this.resetWaitSec = Math.max(0L, resetWaitSec);
        }

        public boolean isValid() { return httpCode == 200; }
        public boolean isUnauthorized() { return httpCode == 401; }
        public boolean isRateLimited() { return httpCode == 429 || (httpCode == 403 && (remaining == 0 || resetWaitSec > 0L)); }
    }

    public static RateLimitStatus parseRateLimitStatus(int httpCode, String limitHdr, String remainingHdr,
                                                       String resetHdr, String retryAfterHdr,
                                                       String bodyJsonOrNull, long nowEpochSec) {
        int limit = parseNonNegativeInt(limitHdr, -1);
        int remaining = parseNonNegativeInt(remainingHdr, -1);
        long waitSec = parseRateLimitWaitSeconds(retryAfterHdr, resetHdr, nowEpochSec);
        if (httpCode == 200 && (limit < 0 || remaining < 0) && bodyJsonOrNull != null && !bodyJsonOrNull.isEmpty()) {
            long[] core = parseCoreRateLimitJson(bodyJsonOrNull);
            if (limit < 0 && core[0] >= 0L && core[0] <= Integer.MAX_VALUE) limit = (int) core[0];
            if (remaining < 0 && core[1] >= 0L && core[1] <= Integer.MAX_VALUE) remaining = (int) core[1];
            if (waitSec <= 0L && core[2] > nowEpochSec) {
                waitSec = Math.min(core[2] - nowEpochSec, 86400L);
            }
        }
        return new RateLimitStatus(httpCode, limit, remaining, waitSec);
    }

    private static int parseNonNegativeInt(String raw, int fallback) {
        if (raw == null) return fallback;
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 10) return fallback;
        try {
            int v = Integer.parseInt(s);
            return v >= 0 ? v : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static long[] parseCoreRateLimitJson(String json) {
        long[] out = { -1L, -1L, -1L };
        try {
            JsonStream js = new JsonStream(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
            if (js.peekNonWs() != '{') return out;
            js.expect('{');
            while (!js.tryConsume('}')) {
                String k = js.readString();
                js.expect(':');
                if ("resources".equals(k) && js.peekNonWs() == '{') {
                    js.expect('{');
                    while (!js.tryConsume('}')) {
                        String rk = js.readString();
                        js.expect(':');
                        if ("core".equals(rk) && js.peekNonWs() == '{') {
                            js.expect('{');
                            while (!js.tryConsume('}')) {
                                String ck = js.readString();
                                js.expect(':');
                                if ("limit".equals(ck)) out[0] = js.readLongOrSkip();
                                else if ("remaining".equals(ck)) out[1] = js.readLongOrSkip();
                                else if ("reset".equals(ck)) out[2] = js.readLongOrSkip();
                                else js.skipValue(0);
                                if (!js.tryConsume(',')) { js.expect('}'); break; }
                            }
                        } else {
                            js.skipValue(0);
                        }
                        if (!js.tryConsume(',')) { js.expect('}'); break; }
                    }
                } else {
                    js.skipValue(0);
                }
                if (!js.tryConsume(',')) { js.expect('}'); break; }
            }
        } catch (IOException ignored) {}
        return out;
    }

    /* ======================== RATE-LIMIT HEADER PARSING ======================== */

    public static boolean isRateLimitedResponse(int httpCode, String rateLimitRemaining, String retryAfter) {
        if (httpCode == 429) return true;
        if (httpCode != 403) return false;
        String rem = rateLimitRemaining != null ? rateLimitRemaining.trim() : "";
        if ("0".equals(rem)) return true;
        String ra = retryAfter != null ? retryAfter.trim() : "";
        return !ra.isEmpty();
    }

    public static long parseRateLimitWaitSeconds(String retryAfter, String rateLimitReset, long nowEpochSec) {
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

    public static String formatWaitDuration(long seconds) {
        if (seconds <= 0L) return "";
        if (seconds < 60L) return seconds + "s";
        long mins = (seconds + 59L) / 60L;
        return mins + "m";
    }
}
