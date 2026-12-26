package today.honkai.oronix.core;

import java.util.List;

/** Pure-JVM unit tests for GithubMirrorPolicy (zero Android or JUnit dependencies). */
public final class GithubMirrorPolicyTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) {
        testApplyGithubMirror();
        testMigrationAndCnPreference();
        testCandidateUrls();
        testMirrorCooldown();
        testRateLimitHeaders();
        testGithubTokenNormalizationAndMasking();
        testShouldAttachGithubToken();
        testParseRateLimitStatus();
        System.out.println("GithubMirrorPolicyTest: " + passed + " checks passed");
    }

    private static void testApplyGithubMirror() {
        String ghDl = "https://github.com/The412Banner/Banners-Turnip/releases/download/v1/Turnip-v1.zip";
        String rawUrl = "https://raw.githubusercontent.com/qrzbing/oronix-packages/master/drivers/drivers.json";
        String gistUrl = "https://gist.githubusercontent.com/user/id/raw/template.json";
        String apiUrl = "https://api.github.com/repos/qrzbing/oronix-packages/releases";

        check(ghDl.equals(GithubMirrorPolicy.applyGithubMirror(ghDl, "")), "empty mirror keeps url");
        check(ghDl.equals(GithubMirrorPolicy.applyGithubMirror(ghDl, "not-a-url")), "invalid mirror keeps url");
        check(("https://gh.example.com/" + ghDl).equals(
            GithubMirrorPolicy.applyGithubMirror(ghDl, "https://gh.example.com/")),
            "ghproxy mirror strips trailing slash");
        check(("https://gh.example.com/p/" + apiUrl).equals(
            GithubMirrorPolicy.applyGithubMirror(apiUrl, "https://gh.example.com/p/")),
            "ghproxy applies to api.github.com");
        check(("https://gh.example.com/" + rawUrl).equals(
            GithubMirrorPolicy.applyGithubMirror(rawUrl, "https://gh.example.com")),
            "ghproxy applies to raw.githubusercontent.com");
        check(("https://gh.example.com/" + gistUrl).equals(
            GithubMirrorPolicy.applyGithubMirror(gistUrl, "https://gh.example.com")),
            "ghproxy applies to gist.githubusercontent.com");
        check("https://example.org/a.zip".equals(
            GithubMirrorPolicy.applyGithubMirror("https://example.org/a.zip", "https://gh.example.com")),
            "mirror ignores non-github hosts");
        check(GithubMirrorPolicy.applyGithubMirror("not-a-url", "https://gh.example.com").isEmpty(),
            "invalid target url returns empty");
    }

    private static void testMigrationAndCnPreference() {
        check(GithubMirrorPolicy.MIRROR_CONNECT_TIMEOUT_MS == 8000, "connect timeout constant");
        check(GithubMirrorPolicy.PUBLIC_GITHUB_MIRRORS.size() == 2
            && "https://hk.gh-proxy.org".equals(GithubMirrorPolicy.PUBLIC_GITHUB_MIRRORS.get(0))
            && "https://gh-proxy.com".equals(GithubMirrorPolicy.PUBLIC_GITHUB_MIRRORS.get(1)),
            "public github mirrors order");
        check(GithubMirrorPolicy.isPublicGithubMirror("https://hk.gh-proxy.org/")
            && GithubMirrorPolicy.isPublicGithubMirror("https://gh-proxy.com")
            && !GithubMirrorPolicy.isPublicGithubMirror("https://custom.mirror")
            && !GithubMirrorPolicy.isPublicGithubMirror(""),
            "isPublicGithubMirror recognizes normalized public mirrors only");

        /* 3-state migration */
        check(GithubMirrorPolicy.GH_MIRROR_MODE_AUTO.equals(
            GithubMirrorPolicy.migrateGithubMirrorMode(false, "", false, null)),
            "fresh install -> auto");
        check(GithubMirrorPolicy.GH_MIRROR_MODE_AUTO.equals(
            GithubMirrorPolicy.migrateGithubMirrorMode(false, "", true, null)),
            "legacy null -> auto");
        check(GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT.equals(
            GithubMirrorPolicy.migrateGithubMirrorMode(false, "", true, "")),
            "legacy empty string -> direct");
        check(GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM.equals(
            GithubMirrorPolicy.migrateGithubMirrorMode(false, "", true, "https://gh.example.com")),
            "legacy custom URL -> custom");
        check(GithubMirrorPolicy.GH_MIRROR_MODE_AUTO.equals(
            GithubMirrorPolicy.migrateGithubMirrorMode(true, "auto", true, "https://gh.example.com")),
            "explicit auto overrides old custom url");
        check(GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT.equals(
            GithubMirrorPolicy.migrateGithubMirrorMode(true, "direct", false, null)),
            "explicit direct stays direct");
        check(GithubMirrorPolicy.GH_MIRROR_MODE_AUTO.equals(
            GithubMirrorPolicy.migrateGithubMirrorMode(true, "custom", true, "")),
            "custom mode with empty url falls back to auto");

        /* CN mirror preference */
        check(GithubMirrorPolicy.shouldPreferCnMirror(GithubMirrorPolicy.GH_MIRROR_MODE_AUTO, true, ""),
            "auto + zh + no proxy -> prefer CN mirror");
        check(!GithubMirrorPolicy.shouldPreferCnMirror(GithubMirrorPolicy.GH_MIRROR_MODE_AUTO, true, "127.0.0.1:7890"),
            "auto + zh + proxy -> direct via proxy");
        check(!GithubMirrorPolicy.shouldPreferCnMirror(GithubMirrorPolicy.GH_MIRROR_MODE_AUTO, false, ""),
            "auto + en + no proxy -> direct");
        check(!GithubMirrorPolicy.shouldPreferCnMirror(GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT, true, ""),
            "direct + zh -> direct");
        check(!GithubMirrorPolicy.shouldPreferCnMirror(GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM, true, ""),
            "custom + zh -> custom mirror");
    }

    private static void testCandidateUrls() {
        String dl = "https://github.com/qrzbing/oronix-packages/releases/download/v1/asset.zip";
        GithubMirrorPolicy.MirrorCooldown cd = new GithubMirrorPolicy.MirrorCooldown();
        List<GithubMirrorPolicy.CandidateUrl> cnAuto = GithubMirrorPolicy.buildGithubCandidateUrls(
            dl, GithubMirrorPolicy.GH_MIRROR_MODE_AUTO, "", true, "", cd, 1000L);
        check(cnAuto.size() == 3
            && cnAuto.get(0).url.equals("https://hk.gh-proxy.org/" + dl) && cnAuto.get(0).isMirrored()
            && cnAuto.get(1).url.equals("https://gh-proxy.com/" + dl) && cnAuto.get(1).isMirrored()
            && cnAuto.get(2).url.equals(dl) && !cnAuto.get(2).isMirrored(),
            "CN auto candidates: hk.gh-proxy.org -> gh-proxy.com -> direct");

        List<GithubMirrorPolicy.CandidateUrl> enAuto = GithubMirrorPolicy.buildGithubCandidateUrls(
            dl, GithubMirrorPolicy.GH_MIRROR_MODE_AUTO, "", false, "", cd, 1000L);
        check(enAuto.size() == 1 && enAuto.get(0).url.equals(dl), "EN auto -> direct only");

        List<GithubMirrorPolicy.CandidateUrl> cnProxy = GithubMirrorPolicy.buildGithubCandidateUrls(
            dl, GithubMirrorPolicy.GH_MIRROR_MODE_AUTO, "", true, "127.0.0.1:7890", cd, 1000L);
        check(cnProxy.size() == 1 && cnProxy.get(0).url.equals(dl), "CN auto with proxy -> direct only");

        List<GithubMirrorPolicy.CandidateUrl> direct = GithubMirrorPolicy.buildGithubCandidateUrls(
            dl, GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT, "https://custom.mirror", true, "", cd, 1000L);
        check(direct.size() == 1 && direct.get(0).url.equals(dl), "direct mode -> direct only");

        List<GithubMirrorPolicy.CandidateUrl> custom = GithubMirrorPolicy.buildGithubCandidateUrls(
            dl, GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM, "https://custom.mirror/", false, "", cd, 1000L);
        check(custom.size() == 2
            && custom.get(0).url.equals("https://custom.mirror/" + dl)
            && custom.get(1).url.equals(dl),
            "custom mode -> custom mirror then direct fallback");

        List<GithubMirrorPolicy.CandidateUrl> nonGh = GithubMirrorPolicy.buildGithubCandidateUrls(
            "https://example.org/file.json", GithubMirrorPolicy.GH_MIRROR_MODE_AUTO, "", true, "", cd, 1000L);
        check(nonGh.size() == 1 && nonGh.get(0).url.equals("https://example.org/file.json"),
            "non-GitHub URL untouched");

        /* hasMirroredCandidate and GitHub flake archive URLs */
        check(GithubMirrorPolicy.hasMirroredCandidate(cnAuto), "CN auto has mirrored candidate");
        check(GithubMirrorPolicy.hasMirroredCandidate(custom), "custom mode has mirrored candidate");
        check(!GithubMirrorPolicy.hasMirroredCandidate(enAuto), "EN auto has no mirrored candidate");
        check(!GithubMirrorPolicy.hasMirroredCandidate(cnProxy), "CN auto with proxy has no mirrored candidate");
        check(!GithubMirrorPolicy.hasMirroredCandidate(direct), "direct mode has no mirrored candidate");
        check(!GithubMirrorPolicy.hasMirroredCandidate(nonGh), "non-GitHub URL has no mirrored candidate");
        check(!GithubMirrorPolicy.hasMirroredCandidate(null), "null candidates -> false");

        String archiveUrl = "https://github.com/qrzbing/oronix-packages/archive/HEAD.tar.gz";
        List<GithubMirrorPolicy.CandidateUrl> archiveCands = GithubMirrorPolicy.buildGithubCandidateUrls(
            archiveUrl, GithubMirrorPolicy.GH_MIRROR_MODE_AUTO, "", true, "", cd, 1000L);
        check(archiveCands.size() == 3
            && archiveCands.get(0).url.equals("https://hk.gh-proxy.org/" + archiveUrl) && archiveCands.get(0).isMirrored()
            && archiveCands.get(1).url.equals("https://gh-proxy.com/" + archiveUrl) && archiveCands.get(1).isMirrored()
            && archiveCands.get(2).url.equals(archiveUrl) && !archiveCands.get(2).isMirrored(),
            "GitHub archive tarball URL uses public mirror failover");
    }

    private static void testMirrorCooldown() {
        GithubMirrorPolicy.MirrorCooldown cd = new GithubMirrorPolicy.MirrorCooldown();
        String m1 = "https://hk.gh-proxy.org";
        String m2 = "https://gh-proxy.com";
        String dl = "https://raw.githubusercontent.com/qrzbing/oronix-packages/master/drivers/drivers.json";
        long t0 = 1_000_000L;

        check(!cd.isInCooldown(m1, t0), "initially healthy");
        check(m1.equals(GithubMirrorPolicy.firstHealthyPublicMirror(cd, t0)), "first healthy is m1");
        cd.recordFailure(m1, t0);
        check(cd.isInCooldown(m1, t0 + 5L * 60L * 1000L), "in cooldown at +5m");
        check(!cd.isInCooldown(m2, t0 + 5L * 60L * 1000L), "other mirror unaffected");
        check(m2.equals(GithubMirrorPolicy.firstHealthyPublicMirror(cd, t0 + 5L * 60L * 1000L)),
            "first healthy skips cooled-down m1");

        List<GithubMirrorPolicy.CandidateUrl> during = GithubMirrorPolicy.buildGithubCandidateUrls(
            dl, GithubMirrorPolicy.GH_MIRROR_MODE_AUTO, "", true, "", cd, t0 + 5L * 60L * 1000L);
        check(during.size() == 2 && during.get(0).mirrorPrefix.equals(m2) && !during.get(1).isMirrored(),
            "skips cooled-down mirror");

        cd.recordFailure(m2, t0);
        check(GithubMirrorPolicy.firstHealthyPublicMirror(cd, t0 + 1000L).isEmpty(),
            "returns empty when all public mirrors in cooldown");

        check(!cd.isInCooldown(m1, t0 + GithubMirrorPolicy.MIRROR_COOLDOWN_MS), "cooldown expires at +10m");
        List<GithubMirrorPolicy.CandidateUrl> after = GithubMirrorPolicy.buildGithubCandidateUrls(
            dl, GithubMirrorPolicy.GH_MIRROR_MODE_AUTO, "", true, "", cd, t0 + GithubMirrorPolicy.MIRROR_COOLDOWN_MS);
        check(after.size() == 3 && after.get(0).mirrorPrefix.equals(m1), "restores mirror after 10m");

        cd.recordFailure(m2, t0);
        cd.recordSuccess(m2);
        check(!cd.isInCooldown(m2, t0 + 1000L), "recordSuccess clears cooldown immediately");

        cd.recordFailure(m1, t0);
        cd.clear();
        check(!cd.isInCooldown(m1, t0 + 1000L), "clear resets all cooldown entries");
    }

    private static void testRateLimitHeaders() {
        check(GithubMirrorPolicy.isRateLimitedResponse(429, null, null), "429 is rate-limited");
        check(GithubMirrorPolicy.isRateLimitedResponse(403, "0", null), "403 remaining=0 is rate-limited");
        check(GithubMirrorPolicy.isRateLimitedResponse(403, "50", "120"), "403 with Retry-After is rate-limited");
        check(!GithubMirrorPolicy.isRateLimitedResponse(403, "50", ""), "403 with remaining>0 and no Retry-After is not");
        check(!GithubMirrorPolicy.isRateLimitedResponse(404, "0", "10"), "404 is not rate-limited");

        check(GithubMirrorPolicy.parseRateLimitWaitSeconds("45", "9999999999", 1000L) == 45L, "prefers Retry-After");
        check(GithubMirrorPolicy.parseRateLimitWaitSeconds("", "1600", 1000L) == 600L, "uses X-RateLimit-Reset diff");
        check(GithubMirrorPolicy.parseRateLimitWaitSeconds("bad", "900", 1000L) == 0L, "past reset yields 0");
        check("45s".equals(GithubMirrorPolicy.formatWaitDuration(45L)), "formats seconds");
        check("10m".equals(GithubMirrorPolicy.formatWaitDuration(600L)), "formats minutes");
        check(GithubMirrorPolicy.formatWaitDuration(0L).isEmpty(), "0s formats empty");
    }

    private static void testGithubTokenNormalizationAndMasking() {
        String classic = "ghp_1234567890abcdef1234567890ABCDEF1234";
        String fine = "github_pat_11AAAAAAA0123456789_abcdefghijklmnopQRSTUVWX1234";
        check(classic.equals(GithubMirrorPolicy.normalizeGithubToken(classic)), "accepts classic PAT");
        check(fine.equals(GithubMirrorPolicy.normalizeGithubToken("  " + fine + "\n")), "accepts fine-grained PAT with whitespace");
        check(classic.equals(GithubMirrorPolicy.normalizeGithubToken("github.com=" + classic)), "strips github.com= prefix");
        check(classic.equals(GithubMirrorPolicy.normalizeGithubToken("Bearer " + classic)), "strips Bearer prefix");
        check(classic.equals(GithubMirrorPolicy.normalizeGithubToken("token " + classic)), "strips token prefix");
        check("0123456789abcdef0123456789abcdef01234567".equals(
            GithubMirrorPolicy.normalizeGithubToken("0123456789abcdef0123456789abcdef01234567")),
            "accepts legacy 40-hex token");

        /* Reject invalid / unsafe tokens */
        check(GithubMirrorPolicy.normalizeGithubToken(null).isEmpty(), "null rejected");
        check(GithubMirrorPolicy.normalizeGithubToken("").isEmpty(), "empty rejected");
        check(GithubMirrorPolicy.normalizeGithubToken("short").isEmpty(), "too short rejected");
        check(GithubMirrorPolicy.normalizeGithubToken("ghp_abc def12345").isEmpty(), "embedded space rejected");
        check(GithubMirrorPolicy.normalizeGithubToken("ghp_abc\ndef12345").isEmpty(), "newline injection rejected");
        check(GithubMirrorPolicy.normalizeGithubToken("ghp_abc#comment123").isEmpty(), "nix comment # rejected");
        check(GithubMirrorPolicy.normalizeGithubToken("ghp_abc=def12345").isEmpty(), "extra = rejected");
        check(GithubMirrorPolicy.normalizeGithubToken("ghp_abc\"def12345").isEmpty(), "quote rejected");
        check(GithubMirrorPolicy.normalizeGithubToken("ghp_abc/def12345").isEmpty(), "slash rejected");
        StringBuilder tooLong = new StringBuilder();
        for (int i = 0; i < 513; i++) tooLong.append('a');
        check(GithubMirrorPolicy.normalizeGithubToken(tooLong.toString()).isEmpty(), "over 512 chars rejected");

        /* Masking for UI subtitles */
        check("ghp_\u2022\u2022\u2022\u20221234".equals(GithubMirrorPolicy.maskGithubToken(classic)), "masks classic PAT");
        check("github_pat_\u2022\u2022\u2022\u20221234".equals(GithubMirrorPolicy.maskGithubToken(fine)), "masks fine-grained PAT");
        check("0123\u2022\u2022\u2022\u20224567".equals(
            GithubMirrorPolicy.maskGithubToken("0123456789abcdef0123456789abcdef01234567")),
            "masks generic long token");
        check("\u2022\u2022\u2022\u20225678".equals(GithubMirrorPolicy.maskGithubToken("12345678")),
            "masks 8-char token");
        check(GithubMirrorPolicy.maskGithubToken("bad token").isEmpty(), "invalid token masks to empty");
    }

    private static void testShouldAttachGithubToken() {
        /* Allowed: direct HTTPS first-party GitHub hosts on default port */
        check(GithubMirrorPolicy.shouldAttachGithubToken("https://api.github.com/repos/qrzbing/oronix/releases"),
            "allows api.github.com");
        check(GithubMirrorPolicy.shouldAttachGithubToken("https://github.com/qrzbing/oronix-packages/archive/HEAD.tar.gz"),
            "allows github.com");
        check(GithubMirrorPolicy.shouldAttachGithubToken("https://codeload.github.com/qrzbing/oronix-packages/tar.gz/master"),
            "allows codeload.github.com");
        check(GithubMirrorPolicy.shouldAttachGithubToken("https://raw.githubusercontent.com/qrzbing/oronix-packages/master/drivers/drivers.json"),
            "allows raw.githubusercontent.com");
        check(GithubMirrorPolicy.shouldAttachGithubToken("https://gist.githubusercontent.com/user/id/raw/file"),
            "allows gist.githubusercontent.com");
        check(GithubMirrorPolicy.shouldAttachGithubToken("https://api.github.com:443/rate_limit"),
            "allows explicit :443");

        /* Rejected: mirrors, HTTP downgrade, object storage CDNs, spoofed hosts, userinfo, non-443 ports */
        check(!GithubMirrorPolicy.shouldAttachGithubToken(
            "https://gh-proxy.com/https://github.com/qrzbing/oronix-packages/archive/HEAD.tar.gz"),
            "never attaches token to public mirror gh-proxy.com");
        check(!GithubMirrorPolicy.shouldAttachGithubToken(
            "https://hk.gh-proxy.org/https://raw.githubusercontent.com/Era-Nova/oronix-gpu/main/catalog/v2/index.json"),
            "never attaches token to public mirror hk.gh-proxy.org");
        check(!GithubMirrorPolicy.shouldAttachGithubToken(
            "https://mirror.example.com/https://github.com/qrzbing/oronix-packages/archive/HEAD.tar.gz"),
            "never attaches token to custom mirror");
        check(!GithubMirrorPolicy.shouldAttachGithubToken("http://github.com/qrzbing/oronix-packages/archive/HEAD.tar.gz"),
            "never attaches token over cleartext http");
        check(!GithubMirrorPolicy.shouldAttachGithubToken("https://objects.githubusercontent.com/github-production-release-asset/123?sig=abc"),
            "never attaches token to presigned objects.githubusercontent.com");
        check(!GithubMirrorPolicy.shouldAttachGithubToken("https://release-assets.githubusercontent.com/file.zip?sig=abc"),
            "never attaches token to presigned release-assets.githubusercontent.com");
        check(!GithubMirrorPolicy.shouldAttachGithubToken("https://evil-github.com/repo"),
            "rejects suffix-spoofed host");
        check(!GithubMirrorPolicy.shouldAttachGithubToken("https://github.com.evil.org/repo"),
            "rejects prefix-spoofed host");
        check(!GithubMirrorPolicy.shouldAttachGithubToken("https://user@github.com/qrzbing/oronix"),
            "rejects URL with userinfo");
        check(!GithubMirrorPolicy.shouldAttachGithubToken("https://github.com:8443/qrzbing/oronix"),
            "rejects non-443 port");
        check(!GithubMirrorPolicy.shouldAttachGithubToken("https://cache.nixos.org/abc.narinfo"),
            "rejects non-github host");
        check(!GithubMirrorPolicy.shouldAttachGithubToken(""), "rejects empty url");
    }

    private static void testParseRateLimitStatus() {
        GithubMirrorPolicy.RateLimitStatus okHdr = GithubMirrorPolicy.parseRateLimitStatus(
            200, "5000", "4998", "2800", null, null, 1000L);
        check(okHdr.isValid() && !okHdr.isUnauthorized() && !okHdr.isRateLimited()
            && okHdr.limit == 5000 && okHdr.remaining == 4998 && okHdr.resetWaitSec == 1800L,
            "parses 200 rate-limit headers");

        String body = "{\"resources\":{\"core\":{\"limit\":5000,\"remaining\":4321,\"reset\":2200}}}";
        GithubMirrorPolicy.RateLimitStatus okBody = GithubMirrorPolicy.parseRateLimitStatus(
            200, null, null, null, null, body, 1000L);
        check(okBody.isValid() && okBody.limit == 5000 && okBody.remaining == 4321 && okBody.resetWaitSec == 1200L,
            "falls back to JSON resources.core when headers absent");

        GithubMirrorPolicy.RateLimitStatus unauth = GithubMirrorPolicy.parseRateLimitStatus(
            401, null, null, null, null, null, 1000L);
        check(!unauth.isValid() && unauth.isUnauthorized() && !unauth.isRateLimited(),
            "classifies 401 unauthorized");

        GithubMirrorPolicy.RateLimitStatus lim403 = GithubMirrorPolicy.parseRateLimitStatus(
            403, "5000", "0", "1900", null, null, 1000L);
        check(!lim403.isValid() && lim403.isRateLimited() && lim403.resetWaitSec == 900L,
            "classifies 403 remaining=0 as rate-limited");

        GithubMirrorPolicy.RateLimitStatus lim429 = GithubMirrorPolicy.parseRateLimitStatus(
            429, null, null, null, "120", null, 1000L);
        check(lim429.isRateLimited() && lim429.resetWaitSec == 120L,
            "classifies 429 with Retry-After as rate-limited");
    }
}
