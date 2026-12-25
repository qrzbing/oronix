package today.honkai.oronix.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure-JVM GitHub 3-state mirror policy, public mirror cooldown tracker, candidate URL builder,
 * and HTTP 429/403 rate-limit header parser (zero Android or org.json dependencies).
 */
public final class GithubMirrorPolicy {
    private GithubMirrorPolicy() {}

    public static final String GH_MIRROR_MODE_AUTO = "auto";
    public static final String GH_MIRROR_MODE_DIRECT = "direct";
    public static final String GH_MIRROR_MODE_CUSTOM = "custom";

    static final List<String> PUBLIC_GITHUB_MIRRORS = Collections.unmodifiableList(Arrays.asList(
        "https://gh-proxy.com",
        "https://ghfast.top"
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

    /* ======================== RATE-LIMIT HEADER PARSING ======================== */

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
}
