package today.honkai.oronix.core;

import java.net.MalformedURLException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;

/** Pure Java Nix mirror presets, config builders, and URL/path helpers (no Android deps). */
public final class MirrorLogic {
    static final String ID_NJU = "nju";
    static final String ID_CERNET = "cernet";
    static final String ID_TUNA = "tuna";
    static final String ID_BFSU = "bfsu";
    static final String ID_USTC = "ustc";
    static final String ID_OFFICIAL = "official";
    public static final String MIRROR_MANUAL = "manual";

    static final String OFFICIAL_NIX = "https://cache.nixos.org";
    static final String OFFICIAL_NIX_CHANNELS = "https://channels.nixos.org";
    static final String OFFICIAL_NIX_KEY = "cache.nixos.org-1:6NCHdD59X431o0gWypbMrAURkbJ16ZPMQFGspcDShjY=";
    static final String OFFICIAL_ALPINE = "https://dl-cdn.alpinelinux.org/alpine";
    public static final String DEFAULT_SOURCE_ID = "nixos-unstable";
    static final int PRIO_MIRROR = 10;
    static final int PRIO_BACKUP_MIRROR = 20;
    static final int PRIO_OFFICIAL = 40;

    static final String NIX_CONF_PATH = "/etc/nix/nix.conf";
    public static final String NIX_LOCAL_CONF_PATH = "/etc/nix/nix.local.conf";
    public static final String NIX_ACCESS_TOKENS_CONF_PATH = "/etc/nix/oronix-access-tokens.conf";
    static final String DBUS_SESSION_CONF_PATH = "/etc/dbus-1/session.conf";
    public static final String NIX_PROFILES_ROOT = "/nix/var/nix/profiles/oronix";
    public static final String NIX_GCROOTS_ROOT = "/nix/var/nix/gcroots/oronix";
    public static final String LEGACY_NIX_PROFILE = "/nix/var/nix/profiles/per-user/root/profile";
    /* Identify as a non-browser downloader so mirrors do not serve HTML browser-verification pages. */
    static final String DEFAULT_USER_AGENT = "Oronix/0.5.11-rc1";
    public static final String ACCEPT_ANY = "*/*";
    public static final String GUEST_OS_RELEASE =
        "NAME=\"Oronix Linux\"\n"
        + "ID=oronix\n"
        + "PRETTY_NAME=\"Oronix Linux\"\n"
        + "HOME_URL=\"https://github.com/Era-Nova/oronix\"\n"
        + "BUG_REPORT_URL=\"https://github.com/Era-Nova/oronix/issues\"\n";

    public static final class ConfigFileSpec {
        public final String label;
        public final String path;

        public ConfigFileSpec(String label, String path) {
            this.label = label;
            this.path = path;
        }
    }

    public static final class MirrorSpec {
        public final String id;
        public final String name;
        public final String baseUrl;
        public final String alpine;
        public final String nix;
        public final boolean builtin;

        public MirrorSpec(String id, String name, String baseUrl, boolean builtin) {
            this(id, name, baseUrl, "", "", builtin);
        }

        public MirrorSpec(String id, String name, String baseUrl, String alpine, String nix, boolean builtin) {
            this.id = id != null ? id.trim() : "";
            this.name = name != null ? name.trim() : this.id;
            this.baseUrl = normalizeUrl(baseUrl);
            this.alpine = normalizeUrl(alpine);
            this.nix = normalizeUrl(nix);
            this.builtin = builtin;
        }

        public boolean hasAnyUrl() {
            return ID_OFFICIAL.equals(id) || !baseUrl.isEmpty() || !alpine.isEmpty() || !nix.isEmpty();
        }
    }

    public static final List<MirrorSpec> BUILTIN = Collections.unmodifiableList(Arrays.asList(
        new MirrorSpec(ID_NJU, "Nanjing University (NJU)", "https://mirrors.nju.edu.cn", true),
        new MirrorSpec(ID_CERNET, "CERNET", "https://mirrors.cernet.edu.cn", true),
        new MirrorSpec(ID_TUNA, "Tsinghua TUNA", "https://mirrors.tuna.tsinghua.edu.cn", true),
        new MirrorSpec(ID_BFSU, "BFSU", "https://mirrors.bfsu.edu.cn", true),
        new MirrorSpec(ID_USTC, "USTC", "https://mirrors.ustc.edu.cn", true),
        new MirrorSpec(ID_OFFICIAL, "Official Upstream", "", true)
    ));

    public static String displayName(MirrorSpec m) {
        if (m == null) return "";
        if (m.builtin) {
            if (ID_NJU.equals(m.id)) return I18n.t(S.mirror_name_nju);
            if (ID_CERNET.equals(m.id)) return I18n.t(S.mirror_name_cernet);
            if (ID_TUNA.equals(m.id)) return I18n.t(S.mirror_name_tuna);
            if (ID_BFSU.equals(m.id)) return I18n.t(S.mirror_name_bfsu);
            if (ID_USTC.equals(m.id)) return I18n.t(S.mirror_name_ustc);
            if (ID_OFFICIAL.equals(m.id)) return I18n.t(S.mirror_name_official);
        }
        return m.name;
    }

    public static String normalizeUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        if (!s.startsWith("http://") && !s.startsWith("https://")) return "";
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c == 0x7f || c == '#' || c == '"' || c == '\'') return "";
        }
        int schemeEnd = s.indexOf("://") + 3;
        while (s.length() > schemeEnd && s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s.length() > schemeEnd ? s : "";
    }

    /**
     * Validates an HTTP redirect hop without performing DNS resolution:
     * - Allows only {@code http://} and {@code https://} schemes with no whitespace/control/backslash chars.
     * - Rejects {@code https://} -> {@code http://} downgrades (both from the initial URL and after an upgrade).
     * - Rejects redirects targeting loopback or unspecified hosts ({@code localhost}, {@code *.localhost},
     *   {@code 127.0.0.0/8}, {@code 0.0.0.0/8}, {@code ::1}, {@code ::}, IPv4-mapped/compatible equivalents,
     *   and alternate numeric IPv4 encodings) unless the initial URL itself targeted loopback.
     * Returns {@code null} when allowed, or a non-empty error message when rejected.
     */
    public static String validateHttpRedirect(String initialUrl, String currentUrl, String nextUrl) {
        if (nextUrl == null || nextUrl.isEmpty() || nextUrl.length() > 4096) {
            return "Unsafe redirect scheme";
        }
        for (int i = 0; i < nextUrl.length(); i++) {
            char c = nextUrl.charAt(i);
            if (c <= 0x20 || c >= 0x7f || c == '\\') {
                return "Unsafe redirect scheme";
            }
        }
        String nextLower = nextUrl.toLowerCase(Locale.US);
        boolean nextHttps = nextLower.startsWith("https://");
        boolean nextHttp = nextLower.startsWith("http://");
        if (!nextHttps && !nextHttp) {
            return "Unsafe redirect scheme";
        }
        boolean requireHttps = (initialUrl != null && initialUrl.toLowerCase(Locale.US).startsWith("https://"))
            || (currentUrl != null && currentUrl.toLowerCase(Locale.US).startsWith("https://"));
        if (requireHttps && nextHttp) {
            return "Unsafe redirect downgrade";
        }
        String nextHost = extractUrlHost(nextUrl);
        if (nextHost.isEmpty()) {
            return "Unsafe redirect host";
        }
        String origHost = extractUrlHost(initialUrl);
        boolean origLoopback = !origHost.isEmpty() && isLoopbackOrUnspecifiedHost(origHost);
        if (!origLoopback && isLoopbackOrUnspecifiedHost(nextHost)) {
            return "Unsafe redirect to loopback";
        }
        return null;
    }

    public static String extractUrlHost(String rawUrl) {
        if (rawUrl == null || rawUrl.isEmpty()) return "";
        try {
            String h = new URL(rawUrl).getHost();
            return h != null ? h.trim() : "";
        } catch (MalformedURLException e) {
            return "";
        }
    }

    public static boolean isLoopbackOrUnspecifiedHost(String rawHost) {
        if (rawHost == null) return true;
        String h = rawHost.trim();
        if (h.startsWith("[") && h.endsWith("]") && h.length() >= 2) {
            h = h.substring(1, h.length() - 1);
        }
        int zone = h.indexOf('%');
        if (zone >= 0) h = h.substring(0, zone);
        h = h.toLowerCase(Locale.ROOT);
        while (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        if (h.isEmpty()) return true;
        if ("localhost".equals(h) || h.endsWith(".localhost")) return true;
        if (h.indexOf(':') >= 0) {
            byte[] ip6 = parseIpv6Bytes(h);
            if (ip6 == null) return true; /* fail closed on malformed IPv6 literal */
            return isLoopbackOrUnspecifiedIpv6(ip6);
        }
        long ip4 = parseInetAtonIpv4(h);
        if (ip4 >= 0L) {
            int firstOctet = (int) ((ip4 >>> 24) & 0xffL);
            return firstOctet == 127 || firstOctet == 0;
        }
        return false;
    }

    private static boolean isLoopbackOrUnspecifiedIpv6(byte[] b) {
        boolean first10Zero = true;
        for (int i = 0; i < 10; i++) {
            if (b[i] != 0) { first10Zero = false; break; }
        }
        if (!first10Zero) return false;
        /* IPv4-mapped ::ffff:a.b.c.d */
        if (b[10] == (byte) 0xff && b[11] == (byte) 0xff) {
            int o0 = b[12] & 0xff;
            return o0 == 127 || o0 == 0;
        }
        if (b[10] != 0 || b[11] != 0) return false;
        /* :: (all zeros) or ::1 (loopback) */
        if (b[12] == 0 && b[13] == 0 && b[14] == 0 && (b[15] == 0 || b[15] == 1)) return true;
        /* Deprecated IPv4-compatible ::a.b.c.d */
        int o0 = b[12] & 0xff;
        return o0 == 127 || o0 == 0;
    }

    private static byte[] parseIpv6Bytes(String s) {
        int dbl = s.indexOf("::");
        if (dbl >= 0 && s.indexOf("::", dbl + 2) >= 0) return null;
        String left = dbl >= 0 ? s.substring(0, dbl) : s;
        String right = dbl >= 0 ? s.substring(dbl + 2) : null;
        int[] leftGroups = parseIpv6Side(left, dbl < 0);
        if (leftGroups == null) return null;
        int[] rightGroups = right != null ? parseIpv6Side(right, true) : new int[0];
        if (rightGroups == null) return null;
        int total = leftGroups.length + rightGroups.length;
        if (dbl >= 0 ? total >= 8 : total != 8) return null;
        byte[] out = new byte[16];
        int idx = 0;
        for (int g : leftGroups) {
            out[idx++] = (byte) ((g >>> 8) & 0xff);
            out[idx++] = (byte) (g & 0xff);
        }
        int zeroGroups = 8 - total;
        idx += zeroGroups * 2;
        for (int g : rightGroups) {
            out[idx++] = (byte) ((g >>> 8) & 0xff);
            out[idx++] = (byte) (g & 0xff);
        }
        return out;
    }

    private static int[] parseIpv6Side(String side, boolean allowIpv4) {
        if (side.isEmpty()) return new int[0];
        String[] toks = side.split(":", -1);
        int extra = 0;
        String last = toks[toks.length - 1];
        boolean hasIp4 = last.indexOf('.') >= 0;
        if (hasIp4 && !allowIpv4) return null;
        if (hasIp4) extra = 1;
        int[] out = new int[toks.length + extra];
        int pos = 0;
        int limit = hasIp4 ? toks.length - 1 : toks.length;
        for (int i = 0; i < limit; i++) {
            String t = toks[i];
            if (t.isEmpty() || t.length() > 4) return null;
            int v = 0;
            for (int j = 0; j < t.length(); j++) {
                int d = Character.digit(t.charAt(j), 16);
                if (d < 0) return null;
                v = (v << 4) | d;
            }
            out[pos++] = v;
        }
        if (hasIp4) {
            String[] q = last.split("\\.", -1);
            if (q.length != 4) return null;
            int[] oct = new int[4];
            for (int i = 0; i < 4; i++) {
                if (q[i].isEmpty() || q[i].length() > 3) return null;
                int v = 0;
                for (int j = 0; j < q[i].length(); j++) {
                    char c = q[i].charAt(j);
                    if (c < '0' || c > '9') return null;
                    v = v * 10 + (c - '0');
                }
                if (v > 255) return null;
                oct[i] = v;
            }
            out[pos++] = (oct[0] << 8) | oct[1];
            out[pos++] = (oct[2] << 8) | oct[3];
        }
        return out;
    }

    /** Parses dotted/shorthand/octal/hex/integer IPv4 literals (inet_aton rules) into unsigned 32-bit, or -1 if not numeric IPv4. */
    private static long parseInetAtonIpv4(String h) {
        String[] parts = h.split("\\.", -1);
        if (parts.length < 1 || parts.length > 4) return -1L;
        long[] vals = new long[parts.length];
        for (int i = 0; i < parts.length; i++) {
            long v = parseIpv4Part(parts[i]);
            if (v < 0L) return -1L;
            vals[i] = v;
        }
        int n = vals.length;
        for (int i = 0; i < n - 1; i++) {
            if (vals[i] > 255L) return -1L;
        }
        long maxLast = n == 1 ? 0xffffffffL : (n == 2 ? 0xffffffL : (n == 3 ? 0xffffL : 255L));
        if (vals[n - 1] > maxLast) return -1L;
        if (n == 1) return vals[0];
        if (n == 2) return (vals[0] << 24) | vals[1];
        if (n == 3) return (vals[0] << 24) | (vals[1] << 16) | vals[2];
        return (vals[0] << 24) | (vals[1] << 16) | (vals[2] << 8) | vals[3];
    }

    private static long parseIpv4Part(String p) {
        if (p.isEmpty() || p.length() > 16) return -1L;
        int radix = 10;
        int start = 0;
        if (p.startsWith("0x") || p.startsWith("0X")) {
            radix = 16;
            start = 2;
        } else if (p.length() > 1 && p.charAt(0) == '0') {
            radix = 8;
            start = 1;
        }
        if (start >= p.length()) return -1L;
        long v = 0L;
        for (int i = start; i < p.length(); i++) {
            int d = Character.digit(p.charAt(i), radix);
            if (d < 0) return -1L;
            v = v * radix + d;
            if (v > 0xffffffffL) return -1L;
        }
        return v;
    }

    static MirrorSpec find(List<MirrorSpec> custom, String id) {
        if (id != null && !id.isEmpty()) {
            for (MirrorSpec m : BUILTIN) {
                if (m.id.equals(id)) return m;
            }
            if (custom != null) {
                for (MirrorSpec m : custom) {
                    if (m.id.equals(id)) return m;
                }
            }
        }
        for (MirrorSpec m : BUILTIN) {
            if (ID_TUNA.equals(m.id)) return m;
        }
        return BUILTIN.get(0);
    }

    public static boolean isBuiltinId(String id) {
        if (id == null) return false;
        for (MirrorSpec m : BUILTIN) if (m.id.equals(id)) return true;
        return false;
    }

    public static String alpineBase(MirrorSpec m) {
        if (m != null && !m.alpine.isEmpty()) return m.alpine;
        if (m != null && !m.baseUrl.isEmpty()) return m.baseUrl + "/alpine";
        return OFFICIAL_ALPINE;
    }

    static String withPriority(String url, int priority) {
        if (url == null || url.isEmpty() || url.contains("priority=")) return url != null ? url : "";
        return url + (url.indexOf('?') >= 0 ? "&priority=" : "?priority=") + priority;
    }

    /** Returns the mirror's own priority-tagged substituter, or "" when using only cache.nixos.org. */
    public static String nixPrimarySubstituter(MirrorSpec m) {
        String primary = "";
        if (m != null && !m.nix.isEmpty()) primary = m.nix;
        else if (m != null && !m.baseUrl.isEmpty()) primary = m.baseUrl + "/nix-channels/store";
        if (primary.isEmpty() || primary.equals(OFFICIAL_NIX) || primary.startsWith(OFFICIAL_NIX + "?")) {
            return "";
        }
        /* Mirrors report Priority: 40 like cache.nixos.org; ?priority=10 keeps Nix on the chosen mirror first. */
        return withPriority(primary, PRIO_MIRROR);
    }

    /** Returns the paired backup domestic mirror id for built-in CN mirrors, or "" for official/custom mirrors. */
    static String backupDomesticMirrorId(MirrorSpec m) {
        if (m == null || !m.builtin) return "";
        if (ID_TUNA.equals(m.id)) return ID_NJU;
        if (ID_BFSU.equals(m.id)) return ID_NJU;
        if (ID_USTC.equals(m.id)) return ID_TUNA;
        if (ID_NJU.equals(m.id)) return ID_TUNA;
        if (ID_CERNET.equals(m.id)) return ID_TUNA;
        return "";
    }

    private static String stripUrlQuery(String url) {
        if (url == null) return "";
        int q = url.indexOf('?');
        return q >= 0 ? url.substring(0, q) : url;
    }

    /** Returns the paired domestic backup substituter tagged at priority=20, or "" if none / duplicate of primary. */
    static String nixBackupSubstituter(MirrorSpec m) {
        String backupId = backupDomesticMirrorId(m);
        if (backupId.isEmpty() || backupId.equals(m.id)) return "";
        MirrorSpec backup = null;
        for (MirrorSpec b : BUILTIN) {
            if (backupId.equals(b.id)) { backup = b; break; }
        }
        if (backup == null) return "";
        String url = !backup.nix.isEmpty() ? backup.nix
            : (!backup.baseUrl.isEmpty() ? backup.baseUrl + "/nix-channels/store" : "");
        if (url.isEmpty() || url.equals(OFFICIAL_NIX) || url.startsWith(OFFICIAL_NIX + "?")) return "";
        String primaryBare = stripUrlQuery(nixPrimarySubstituter(m));
        if (!primaryBare.isEmpty() && primaryBare.equals(stripUrlQuery(url))) return "";
        return withPriority(url, PRIO_BACKUP_MIRROR);
    }

    static String nixSubstituters(MirrorSpec m) {
        String primary = nixPrimarySubstituter(m);
        String off = withPriority(OFFICIAL_NIX, PRIO_OFFICIAL);
        if (primary.isEmpty()) {
            if (m != null && m.nix.startsWith(OFFICIAL_NIX + "?")) return withPriority(m.nix, PRIO_OFFICIAL);
            return off;
        }
        String backup = nixBackupSubstituter(m);
        if (!backup.isEmpty()) {
            return primary + " " + backup + " " + off;
        }
        return primary + " " + off;
    }

    public static String nixChannelUrl(MirrorSpec m, String channel) {
        String ch = (channel != null && !channel.trim().isEmpty()) ? channel.trim() : DEFAULT_SOURCE_ID;
        if (m != null && !m.baseUrl.isEmpty()) return m.baseUrl + "/nix-channels/" + ch;
        if (m != null && !m.nix.isEmpty()) {
            int q = m.nix.indexOf('?');
            String bare = q >= 0 ? m.nix.substring(0, q) : m.nix;
            if (bare.endsWith("/store")) return bare.substring(0, bare.length() - 6) + "/" + ch;
        }
        return OFFICIAL_NIX_CHANNELS + "/" + ch;
    }

    public static String nixSystemForAbi(String abi) {
        if ("arm64-v8a".equals(abi)) return "aarch64-linux";
        if ("x86_64".equals(abi)) return "x86_64-linux";
        return null;
    }

    public static String muslLoaderForAbi(String abi) {
        if ("arm64-v8a".equals(abi)) return "/lib/ld-musl-aarch64.so.1";
        if ("x86_64".equals(abi)) return "/lib/ld-musl-x86_64.so.1";
        return null;
    }

    /**
     * Decides the desired symlink action for a Stage-0/Stage-1 bridged tool (e.g. /usr/bin/ldd, /bin/sh).
     * Returns the new symlink target to write, "" to remove a dangling runtime symlink with no fallback,
     * or null when no change should be made.
     */
    public static String chooseRuntimeToolLink(boolean hasRuntimeTool, String runtimeTarget, String runtimePrefix,
                                        boolean linkExists, String currentTarget, boolean currentBroken,
                                        boolean hasFallback, String fallbackTarget) {
        if (hasRuntimeTool) {
            if (runtimeTarget == null || runtimeTarget.isEmpty()) return null;
            return runtimeTarget.equals(currentTarget) ? null : runtimeTarget;
        }
        boolean pointsToRuntime = currentTarget != null && runtimePrefix != null && !runtimePrefix.isEmpty()
            && currentTarget.startsWith(runtimePrefix);
        boolean needFallback = !linkExists || pointsToRuntime || (currentTarget != null && currentBroken);
        if (!needFallback) return null;
        if (hasFallback && fallbackTarget != null && !fallbackTarget.isEmpty()) {
            return fallbackTarget.equals(currentTarget) ? null : fallbackTarget;
        }
        return pointsToRuntime ? "" : null;
    }

    public static final String EXTRA_CACHE_ID_HONKAI = "honkai";
    public static final ExtraCacheSpec BUILTIN_HONKAI_CACHE = new ExtraCacheSpec(
        EXTRA_CACHE_ID_HONKAI, "Honkai Cachix",
        "https://honkai.cachix.org",
        "honkai.cachix.org-1:pl519y6s+PfkAR9Iqwsy5o5e+wjE2AZZrG9qB0SMrm8=",
        0, true, true);
    static final List<ExtraCacheSpec> BUILTIN_EXTRA_CACHES = Collections.unmodifiableList(
        Collections.singletonList(BUILTIN_HONKAI_CACHE));

    public static final class ExtraCacheSpec {
        public final String id;
        public final String name;
        public final String url;
        public final String publicKey;
        public final int priority;
        public final boolean enabled;
        public final boolean builtin;

        public ExtraCacheSpec(String id, String name, String url, String publicKey, int priority, boolean enabled) {
            this(id, name, url, publicKey, priority, enabled, false);
        }

        public ExtraCacheSpec(String id, String name, String url, String publicKey, int priority, boolean enabled, boolean builtin) {
            this.id = id != null ? id.trim() : "";
            this.name = name != null ? name.trim() : "";
            this.url = normalizeUrl(url);
            this.publicKey = publicKey != null ? publicKey.trim() : "";
            this.priority = priority > 0 && priority <= 1000 ? priority : 0;
            this.enabled = enabled;
            this.builtin = builtin;
        }

        public String displayName() {
            if (!name.isEmpty()) return name;
            if (url.isEmpty()) return id;
            int s = url.indexOf("://");
            return s >= 0 ? url.substring(s + 3) : url;
        }

        public String effectiveUrl() {
            return priority > 0 ? withPriority(url, priority) : url;
        }
    }

    public static boolean isBuiltinExtraCacheId(String id) {
        if (id == null || id.isEmpty()) return false;
        for (ExtraCacheSpec b : BUILTIN_EXTRA_CACHES) if (b.id.equals(id)) return true;
        return false;
    }

    /** Merges built-in extra caches ahead of user-defined caches while preserving persisted toggle/priority overrides. */
    static List<ExtraCacheSpec> mergeExtraCaches(List<ExtraCacheSpec> stored) {
        List<ExtraCacheSpec> out = new ArrayList<>();
        List<ExtraCacheSpec> matched = new ArrayList<>();
        for (ExtraCacheSpec b : BUILTIN_EXTRA_CACHES) {
            ExtraCacheSpec ov = findExtraCacheById(stored, b.id);
            if (ov == null) ov = findExtraCacheByUrl(stored, b.url, null);
            if (ov != null) {
                matched.add(ov);
                out.add(new ExtraCacheSpec(b.id, b.name, b.url, b.publicKey, ov.priority, ov.enabled, true));
            } else {
                out.add(b);
            }
        }
        if (stored != null) {
            for (ExtraCacheSpec c : stored) {
                if (c == null || c.id.isEmpty() || c.url.isEmpty()) continue;
                boolean consumed = false;
                for (ExtraCacheSpec m : matched) {
                    if (m == c) { consumed = true; break; }
                }
                if (!consumed && !isBuiltinExtraCacheId(c.id)) {
                    out.add(new ExtraCacheSpec(c.id, c.name, c.url, c.publicKey, c.priority, c.enabled, false));
                }
            }
        }
        return out;
    }

    public static ExtraCacheSpec findExtraCacheById(List<ExtraCacheSpec> list, String id) {
        if (list == null || id == null || id.isEmpty()) return null;
        for (ExtraCacheSpec c : list) {
            if (c != null && id.equals(c.id)) return c;
        }
        return null;
    }

    public static ExtraCacheSpec findExtraCacheByUrl(List<ExtraCacheSpec> list, String rawUrl, String excludeId) {
        String norm = normalizeUrl(rawUrl);
        if (list == null || norm.isEmpty()) return null;
        for (ExtraCacheSpec c : list) {
            if (c != null && norm.equals(c.url) && !c.id.equals(excludeId)) return c;
        }
        return null;
    }

    public static boolean isValidPublicKey(String raw) {
        if (raw == null) return false;
        String s = raw.trim();
        int colon = s.indexOf(':');
        if (colon <= 0 || colon != s.lastIndexOf(':')) return false;
        if (s.length() - colon - 1 < 16 || s.length() > 256) return false;
        for (int i = 0; i < colon; i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c == 0x7f || c == '#' || c == '"' || c == '\'' || c == '\\') return false;
        }
        for (int i = colon + 1; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9') || c == '+' || c == '/' || c == '=';
            if (!ok) return false;
        }
        return true;
    }

    static String buildNixConf(MirrorSpec m) {
        return buildNixConf(m, null);
    }

    public static String buildNixConf(MirrorSpec m, List<ExtraCacheSpec> extraCaches) {
        StringBuilder sb = new StringBuilder();
        sb.append("experimental-features = nix-command flakes\n")
            .append("sandbox = false\n")
            .append("filter-syscalls = false\n")
            .append("build-users-group =\n")
            .append("auto-optimise-store = false\n")
            .append("connect-timeout = 5\n")
            .append("stalled-download-timeout = 20\n")
            .append("download-attempts = 3\n")
            .append("narinfo-cache-negative-ttl = 60\n")
            .append("substituters = ").append(nixSubstituters(m)).append('\n')
            .append("trusted-public-keys = ").append(OFFICIAL_NIX_KEY).append('\n');
        if (extraCaches != null && !extraCaches.isEmpty()) {
            StringBuilder subs = new StringBuilder();
            StringBuilder keys = new StringBuilder();
            for (ExtraCacheSpec c : extraCaches) {
                if (c == null || !c.enabled || c.url.isEmpty()) continue;
                if (subs.length() > 0) subs.append(' ');
                subs.append(c.effectiveUrl());
                if (isValidPublicKey(c.publicKey)) {
                    if (keys.length() > 0) keys.append(' ');
                    keys.append(c.publicKey);
                }
            }
            if (subs.length() > 0) sb.append("extra-substituters = ").append(subs).append('\n');
            if (keys.length() > 0) sb.append("extra-trusted-public-keys = ").append(keys).append('\n');
        }
        sb.append("!include ").append(NIX_LOCAL_CONF_PATH).append('\n');
        sb.append("!include ").append(NIX_ACCESS_TOKENS_CONF_PATH).append('\n');
        return sb.toString();
    }

    /**
     * Generates {@code /etc/nix/oronix-access-tokens.conf} for Nix's {@code !include}.
     * Uses {@code extra-access-tokens} after {@code nix.local.conf} so per-instance GitHub overrides
     * and non-GitHub hosts (e.g. gitlab.com) in {@code nix.local.conf} are preserved.
     * Returns {@code ""} when no valid GitHub token is configured.
     */
    public static String buildNixAccessTokensConf(String rawGithubToken) {
        String clean = GithubMirrorPolicy.normalizeGithubToken(rawGithubToken);
        if (clean.isEmpty()) return "";
        return "# Managed by Oronix (GitHub Access Token)\n"
            + "extra-access-tokens = github.com=" + clean + "\n";
    }

    /** Minimal pre-runtime fallback /etc/fonts/oronix-fonts.conf (initialized desktop instances use oronix-packages#bases.desktop.fonts-conf). */
    public static String buildDefaultFontsConf(String runtimeState) {
        String rt = (runtimeState != null && !runtimeState.isEmpty())
            ? runtimeState : "/root/.local/state/oronix/runtime";
        return "<?xml version=\"1.0\"?>\n"
            + "<!DOCTYPE fontconfig SYSTEM \"urn:fontconfig:fonts.dtd\">\n"
            + "<fontconfig>\n"
            + "  <dir>/usr/share/fonts/android</dir>\n"
            + "  <dir>~/.nix-profile/share/fonts</dir>\n"
            + "  <dir>~/.local/state/oronix/runtime/share/fonts</dir>\n"
            + "  <dir>/root/.nix-profile/share/fonts</dir>\n"
            + "  <dir>" + rt + "/share/fonts</dir>\n"
            + "  <dir>/usr/share/fonts</dir>\n"
            + "  <dir>/root/.local/share/fonts</dir>\n"
            + "  <dir prefix=\"xdg\">fonts</dir>\n"
            + "  <cachedir prefix=\"xdg\">fontconfig</cachedir>\n"
            + "  <cachedir>/root/.cache/fontconfig</cachedir>\n"
            + "  <include ignore_missing=\"yes\">/root/.nix-profile/etc/fonts/conf.d</include>\n"
            + "  <include ignore_missing=\"yes\">" + rt + "/etc/fonts/conf.d</include>\n"
            + "  <selectfont><rejectfont>\n"
            + "    <glob>/usr/share/fonts/android/CarroisGothicSC*</glob>\n"
            + "    <glob>/usr/share/fonts/android/AndroidClock*</glob>\n"
            + "    <glob>/usr/share/fonts/android/Clockopia*</glob>\n"
            + "    <glob>/usr/share/fonts/android/ComingSoon*</glob>\n"
            + "    <glob>/usr/share/fonts/android/DancingScript*</glob>\n"
            + "    <pattern><patelt name=\"family\"><string>Carrois Gothic SC</string></patelt></pattern>\n"
            + "  </rejectfont></selectfont>\n"
            + "  <match target=\"pattern\">\n"
            + "    <test qual=\"any\" name=\"family\"><string>sans-serif</string></test>\n"
            + "    <edit name=\"family\" mode=\"prepend\" binding=\"strong\"><string>Noto Sans</string><string>Roboto</string><string>Noto Sans CJK SC</string></edit>\n"
            + "  </match>\n"
            + "  <match target=\"pattern\">\n"
            + "    <test qual=\"any\" name=\"family\"><string>serif</string></test>\n"
            + "    <edit name=\"family\" mode=\"prepend\" binding=\"strong\"><string>Noto Serif</string><string>Noto Serif CJK SC</string></edit>\n"
            + "  </match>\n"
            + "  <match target=\"pattern\">\n"
            + "    <test qual=\"any\" name=\"family\"><string>monospace</string></test>\n"
            + "    <edit name=\"family\" mode=\"prepend\" binding=\"strong\"><string>JetBrains Mono</string><string>Droid Sans Mono</string><string>Noto Sans Mono</string><string>Noto Sans Mono CJK SC</string></edit>\n"
            + "  </match>\n"
            + "</fontconfig>\n";
    }

    /** Generates /etc/asound.conf routing ALSA default/pulse devices to Oronix's PulseAudio bridge. */
    public static String buildAlsaConf(String pcmLibPath, String ctlLibPath) {
        if (pcmLibPath == null || pcmLibPath.isEmpty() || pcmLibPath.indexOf('"') >= 0
                || pcmLibPath.indexOf('\n') >= 0 || pcmLibPath.indexOf('\r') >= 0) {
            return "";
        }
        boolean hasCtl = ctlLibPath != null && !ctlLibPath.isEmpty() && ctlLibPath.indexOf('"') < 0
            && ctlLibPath.indexOf('\n') < 0 && ctlLibPath.indexOf('\r') < 0;
        StringBuilder sb = new StringBuilder();
        sb.append("# Managed by Oronix (edit ~/.asoundrc for per-user overrides)\n")
            .append("pcm_type.pulse {\n")
            .append("    lib \"").append(pcmLibPath).append("\"\n")
            .append("}\n");
        if (hasCtl) {
            sb.append("ctl_type.pulse {\n")
                .append("    lib \"").append(ctlLibPath).append("\"\n")
                .append("}\n");
        }
        sb.append("pcm.pulse {\n")
            .append("    type pulse\n")
            .append("    hint {\n")
            .append("        show on\n")
            .append("        description \"PulseAudio Sound Server (Oronix)\"\n")
            .append("    }\n")
            .append("}\n");
        if (hasCtl) {
            sb.append("ctl.pulse {\n")
                .append("    type pulse\n")
                .append("}\n");
        }
        sb.append("pcm.!default {\n")
            .append("    type pulse\n")
            .append("    hint {\n")
            .append("        show on\n")
            .append("        description \"Default ALSA Output (Oronix PulseAudio)\"\n")
            .append("    }\n")
            .append("}\n");
        if (hasCtl) {
            sb.append("ctl.!default {\n")
                .append("    type pulse\n")
                .append("}\n");
        }
        return sb.toString();
    }

    /** Strips self-include lines so nixpkgs's share/dbus-1/session.conf does not loop when copied to /etc. */
    public static String stripDbusSelfInclude(String text) {
        if (text == null || text.isEmpty()) return "";
        boolean trailing = text.endsWith("\n");
        String body = trailing ? text.substring(0, text.length() - 1) : text;
        StringBuilder out = new StringBuilder(text.length());
        boolean first = true;
        for (String raw : body.split("\n", -1)) {
            String line = raw.replace("\r", "");
            if (line.contains(DBUS_SESSION_CONF_PATH)) continue;
            if (!first) out.append('\n');
            first = false;
            out.append(line);
        }
        if (trailing && !first) out.append('\n');
        return out.toString();
    }

    public static String bootstrapDownloadUrl(MirrorSpec m, String abi) {
        String arch;
        if ("arm64-v8a".equals(abi)) arch = "aarch64";
        else if ("x86_64".equals(abi)) arch = "x86_64";
        else return null;
        return alpineBase(m) + "/v3.21/releases/" + arch + "/alpine-minirootfs-3.21.3-" + arch + ".tar.gz";
    }

    static String buildAcceptLanguage(Locale locale) {
        Locale l = locale != null ? locale : Locale.US;
        String lang = l.getLanguage();
        String country = l.getCountry();
        if (lang == null || lang.isEmpty()) return "en-US,en;q=0.9";
        String tag = (country != null && !country.isEmpty()) ? (lang + "-" + country) : lang;
        if ("en".equals(lang)) return tag + (tag.equals("en") ? "" : ",en;q=0.9");
        return tag + (tag.equals(lang) ? "" : "," + lang + ";q=0.9") + ",en-US;q=0.8,en;q=0.7";
    }

    public static String sanitizeHeaderValue(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c >= 0x20 && c < 0x7f) sb.append(c);
        }
        return sb.toString().trim();
    }

    public static String subtitle(MirrorSpec m) {
        if (m == null) return "";
        if (ID_OFFICIAL.equals(m.id)) return I18n.t(S.mirror_sub_official);
        if (!m.baseUrl.isEmpty()) return m.baseUrl;
        if (!m.nix.isEmpty()) return m.nix;
        return !m.alpine.isEmpty() ? m.alpine : I18n.t(S.mirror_sub_custom);
    }

    static boolean isGzipHeader(byte[] head, int len) {
        return head != null && len >= 2 && (head[0] & 0xff) == 0x1f && (head[1] & 0xff) == 0x8b;
    }

    public static boolean isZipHeader(byte[] head, int len) {
        return head != null && len >= 4 && head[0] == 'P' && head[1] == 'K'
            && (head[2] == 3 || head[2] == 5 || head[2] == 7)
            && (head[3] == 4 || head[3] == 6 || head[3] == 8);
    }

    public static String mapGuestNixSubpath(String vpath) {
        if ("/nix".equals(vpath)) return "";
        if (vpath != null && vpath.startsWith("/nix/")) return vpath.substring(5);
        return null;
    }

    public static String nixInstanceProfilePath(String safeId) {
        return NIX_PROFILES_ROOT + "/" + safeId + "/profile";
    }

    public static String nixInstanceGcRootPath(String safeId, String name) {
        return NIX_GCROOTS_ROOT + "/" + safeId + "/" + name;
    }

    public static final String EXTERNAL_TURNIP_GL_TOKEN = "-oronix-opengl-driver-turnip-";
    public static final String EXTERNAL_PANVK_GL_TOKEN = "-oronix-opengl-driver-panvk-";

    private static final Pattern SAFE_NIX_ID = Pattern.compile("^[A-Za-z0-9._-]+$");
    private static final Set<String> BASE_GLUE_DRV_NAMES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "oronix-runtime-desktop",
        "oronix-config-desktop",
        "oronix-runtime-cli",
        "oronix-config-cli",
        "oronix-fonts.conf",
        "oronix-opengl-driver",
        "oronix-nix-ld-libraries",
        "oronix-alsa-pulse",
        "builder.pl"
    )));

    /**
     * Returns true iff every derivation path in {@code toBuild} is a validated {@code /nix/store/<hash>-<name>.drv}
     * whose base name belongs to the closed zero-compile managed base glue allowlist.
     */
    public static boolean isOnlyBaseGlueBuilds(List<String> toBuild) {
        if (toBuild == null || toBuild.isEmpty()) return true;
        for (String drv : toBuild) {
            if (!NixCommonLogic.isValidStorePath(drv) || !drv.endsWith(".drv") || drv.length() <= 48) {
                return false;
            }
            String name = drv.substring(44, drv.length() - 4);
            if (!BASE_GLUE_DRV_NAMES.contains(name)) return false;
        }
        return true;
    }

    /**
     * Two-phase zero-compilation managed base builder targeting {@code path:<oronixPackagesStorePath>#bases.<profile>.*}.
     * <ol>
     *   <li>Dry-runs the base targets, verifies every derivation to be built is in the closed glue allowlist,
     *       and fetches all binary paths strictly with {@code --option max-jobs 0}.</li>
     *   <li>Builds only the tiny allowlisted glue derivations with {@code --max-jobs 1 --offline} (never combining
     *       {@code --max-jobs 1} with {@code --option fallback true}) and links per-instance GC roots.</li>
     * </ol>
     * Preserves externally installed Turnip/PanVK {@code opengl-driver} GC roots on {@code desktop}, and removes
     * stale {@code fonts-conf} when switching to {@code cli}.
     */
    public static String buildManagedBaseInstallCmd(String safeId, String oronixPackagesStorePath,
                                                    String baseProfile, boolean needNetwork) {
        if (safeId == null || safeId.isEmpty() || ".".equals(safeId) || "..".equals(safeId)
                || !SAFE_NIX_ID.matcher(safeId).matches()) {
            throw new IllegalArgumentException("invalid safeId");
        }
        if (!NixCommonLogic.isValidStorePath(oronixPackagesStorePath)) {
            throw new IllegalArgumentException("invalid oronixPackagesStorePath");
        }
        String profile = GuestConfigLogic.normalizeBaseProfile(baseProfile);
        boolean isCli = GuestConfigLogic.BASE_PROFILE_CLI.equals(profile);
        String gcDir = GuestConfigLogic.shQuote(NIX_GCROOTS_ROOT + "/" + safeId);
        String flakeBase = "path:" + oronixPackagesStorePath;
        /* Always relax binary-cache timeouts even when flake inputs are already local:
         * --dry-run and nix-store -r still query remote substituters for binary packages. */
        String timeoutOpts = NixCommonLogic.relaxedFetchTimeoutOpts();

        StringBuilder sb = new StringBuilder();
        sb.append("set -eu\n")
            .append("set -f\n")
            .append(NixCommonLogic.NIX_ENV_PREFIX).append('\n')
            .append("GC=").append(gcDir).append('\n')
            .append("mkdir -p \"$GC\"\n");

        if (isCli) {
            sb.append("set -- ")
                .append(GuestConfigLogic.shQuote(flakeBase + "#bases.cli.runtime")).append(' ')
                .append(GuestConfigLogic.shQuote(flakeBase + "#bases.cli.config")).append('\n');
        } else {
            sb.append("KEEP_EXT_GL=0\n")
                .append("if [ -L \"$GC/opengl-driver\" ]; then\n")
                .append("  GL_TARGET=$(readlink \"$GC/opengl-driver\" 2>/dev/null || true)\n")
                .append("  case \"$GL_TARGET\" in\n")
                .append("    *").append(EXTERNAL_TURNIP_GL_TOKEN).append("*|*")
                .append(EXTERNAL_PANVK_GL_TOKEN).append("*) KEEP_EXT_GL=1 ;;\n")
                .append("  esac\n")
                .append("fi\n")
                .append("if [ \"$KEEP_EXT_GL\" -eq 1 ]; then\n")
                .append("  set -- ")
                .append(GuestConfigLogic.shQuote(flakeBase + "#bases.desktop.runtime")).append(' ')
                .append(GuestConfigLogic.shQuote(flakeBase + "#bases.desktop.config")).append(' ')
                .append(GuestConfigLogic.shQuote(flakeBase + "#bases.desktop.fonts-conf")).append('\n')
                .append("else\n")
                .append("  set -- ")
                .append(GuestConfigLogic.shQuote(flakeBase + "#bases.desktop.runtime")).append(' ')
                .append(GuestConfigLogic.shQuote(flakeBase + "#bases.desktop.config")).append(' ')
                .append(GuestConfigLogic.shQuote(flakeBase + "#bases.desktop.fonts-conf")).append(' ')
                .append(GuestConfigLogic.shQuote(flakeBase + "#bases.desktop.opengl-driver")).append('\n')
                .append("fi\n");
        }

        sb.append("DRY=$(nix build --dry-run --no-link --option flake-registry ''"
                + " --option always-allow-substitutes true").append(timeoutOpts).append(" \"$@\" 2>&1)"
                + " || { rc=$?; printf '%s\\n' \"$DRY\" >&2; exit \"$rc\"; }\n")
            .append("MODE=none\n")
            .append("FETCH_LIST=\"\"\n")
            .append("NL='\n'\n")
            .append("OLD_IFS=$IFS\n")
            .append("IFS=$NL\n")
            .append("for LINE in $DRY; do\n")
            .append("  IFS=$OLD_IFS\n")
            .append("  case \"$LINE\" in\n")
            .append("    \"this derivation will be built:\"|\"these \"*\" derivations will be built:\") MODE=build ;;\n")
            .append("    \"this path will be fetched\"*|\"these \"*\" paths will be fetched\"*) MODE=fetch ;;\n")
            .append("    \"  /nix/store/\"*)\n")
            .append("      P=${LINE#  }\n")
            .append("      BASE=${P#/nix/store/}\n")
            .append("      case \"$BASE\" in */*|*\" \"*) echo \"invalid store path: $P\" >&2; exit 1 ;; esac\n")
            .append("      if [ \"$MODE\" = build ]; then\n")
            .append("        NAME=${BASE#*-}\n")
            .append("        case \"$NAME\" in\n")
            .append("          oronix-runtime-desktop.drv|oronix-config-desktop.drv|oronix-runtime-cli.drv|oronix-config-cli.drv|oronix-fonts.conf.drv|oronix-opengl-driver.drv|oronix-nix-ld-libraries.drv|oronix-alsa-pulse.drv|builder.pl.drv) ;;\n")
            .append("          *) ").append(NixCommonLogic.dryDiagStderrSnippet())
            .append("; echo \"refusing on-device compilation of $P (prebuilt cache miss; check mirrors)\" >&2; exit 1 ;;\n")
            .append("        esac\n")
            .append("      elif [ \"$MODE\" = fetch ]; then\n")
            .append("        FETCH_LIST=\"$FETCH_LIST$P$NL\"\n")
            .append("      fi\n")
            .append("      ;;\n")
            .append("    *) MODE=none ;;\n")
            .append("  esac\n")
            .append("  IFS=$NL\n")
            .append("done\n")
            .append("IFS=$OLD_IFS\n")
            .append("if [ -n \"$FETCH_LIST\" ]; then\n")
            .append("  TARGETS_SAVE=\"\"\n")
            .append("  for T in \"$@\"; do TARGETS_SAVE=\"$TARGETS_SAVE$T$NL\"; done\n")
            .append("  set --\n")
            .append("  IFS=$NL\n")
            .append("  for P in $FETCH_LIST; do\n")
            .append("    [ -n \"$P\" ] && set -- \"$@\" \"$P\"\n")
            .append("  done\n")
            .append("  IFS=$OLD_IFS\n")
            .append("  if [ \"$#\" -gt 0 ]; then\n")
            .append("    nix-store -r --option max-jobs 0 --option always-allow-substitutes true")
            .append(timeoutOpts).append(" \"$@\" >/dev/null\n")
            .append("  fi\n")
            .append("  set --\n")
            .append("  IFS=$NL\n")
            .append("  for T in $TARGETS_SAVE; do\n")
            .append("    [ -n \"$T\" ] && set -- \"$@\" \"$T\"\n")
            .append("  done\n")
            .append("  IFS=$OLD_IFS\n")
            .append("fi\n")
            .append("OUT=$(nix build --max-jobs 1 --offline --no-link --print-out-paths --option flake-registry '' \"$@\")\n")
            .append("set -- $OUT\n");

        if (isCli) {
            sb.append("[ \"$#\" -eq 2 ] || { echo \"unexpected nix build outputs: $#\" >&2; exit 1; }\n")
                .append("ln -sfn \"$1\" \"$GC/runtime\"\n")
                .append("ln -sfn \"$2\" \"$GC/config\"\n")
                .append("rm -f \"$GC/fonts-conf\"\n");
        } else {
            sb.append("if [ \"$KEEP_EXT_GL\" -eq 1 ]; then\n")
                .append("  [ \"$#\" -eq 3 ] || { echo \"unexpected nix build outputs: $#\" >&2; exit 1; }\n")
                .append("  ln -sfn \"$1\" \"$GC/runtime\"\n")
                .append("  ln -sfn \"$2\" \"$GC/config\"\n")
                .append("  ln -sfn \"$3\" \"$GC/fonts-conf\"\n")
                .append("else\n")
                .append("  [ \"$#\" -eq 4 ] || { echo \"unexpected nix build outputs: $#\" >&2; exit 1; }\n")
                .append("  ln -sfn \"$1\" \"$GC/runtime\"\n")
                .append("  ln -sfn \"$2\" \"$GC/config\"\n")
                .append("  ln -sfn \"$3\" \"$GC/fonts-conf\"\n")
                .append("  ln -sfn \"$4\" \"$GC/opengl-driver\"\n")
                .append("fi\n");
        }
        return sb.toString();
    }

    /** Returns the user drop-in profile path ({@code <effectiveHome>/.config/oronix/profile.sh}). */
    public static String userProfilePath(String userHome) {
        return GuestConfigLogic.normalizeHomePath(userHome) + "/" + GuestConfigLogic.USER_PROFILE_REL_PATH;
    }

    public static List<ConfigFileSpec> defaultConfigFiles(String userHome) {
        List<ConfigFileSpec> out = new ArrayList<>();
        out.add(new ConfigFileSpec("nix.local.conf", NIX_LOCAL_CONF_PATH));
        out.add(new ConfigFileSpec("nix.conf", NIX_CONF_PATH));
        out.add(new ConfigFileSpec("profile.sh", userProfilePath(userHome)));
        return out;
    }

    public static boolean isManagedMirrorPath(String vpath) {
        return NIX_CONF_PATH.equals(vpath);
    }

    public static String normalizeGuestPath(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty() || s.indexOf('\0') >= 0 || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0) return "";
        if (s.endsWith("/")) return "";
        if (!s.startsWith("/")) s = "/" + s;
        String norm = GuestConfigLogic.resolveVirtualPath(s, null);
        return (norm == null || "/".equals(norm)) ? "" : norm;
    }

    public static String baseName(String vpath) {
        if (vpath == null || vpath.isEmpty()) return "";
        int slash = vpath.lastIndexOf('/');
        return slash >= 0 ? vpath.substring(slash + 1) : vpath;
    }

    public static String normalizeSha256Digest(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.US);
        if (s.startsWith("sha256:")) s = s.substring(7);
        if (s.length() != 64) return "";
        for (int i = 0; i < 64; i++) {
            char c = s.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!hex) return "";
        }
        return s;
    }

    /** Extracts the ELF64 little-endian e_machine value, or ELF_MACHINE_INVALID (-1) if invalid. */
    public static final int ELF_MACHINE_UNCHECKED = -2;
    public static final int ELF_MACHINE_INVALID = -1;
    public static final int ELF_MACHINE_X86_64 = 62;
    public static final int ELF_MACHINE_AARCH64 = 183;
    public static final String ABI_ARM64 = "arm64-v8a";
    public static final String ABI_X86_64 = "x86_64";
    public static final int ABI_OK = 0;
    public static final int ABI_UNSUPPORTED_ARCH = 1;
    public static final int ABI_TRANSLATED_MISMATCH = 2;
    public static final int ABI_MISSING_JANUX = 3;

    public static final class RuntimeAbiStatus {
        public final int status;
        public final String effectiveAbi;
        public final String kernelAbi;
        public final String packagedJanuxAbi;

        public RuntimeAbiStatus(int status, String effectiveAbi, String kernelAbi, String packagedJanuxAbi) {
            this.status = status;
            this.effectiveAbi = (effectiveAbi != null && !effectiveAbi.trim().isEmpty())
                ? effectiveAbi.trim() : "unknown";
            this.kernelAbi = kernelAbi != null ? kernelAbi.trim() : "";
            this.packagedJanuxAbi = packagedJanuxAbi != null ? packagedJanuxAbi.trim() : "";
        }

        public boolean isSupported() {
            return status == ABI_OK;
        }

        public boolean isTranslatedMismatch() {
            return status == ABI_TRANSLATED_MISMATCH;
        }

        public String diagnosticWarning() {
            if (status == ABI_OK) return "";
            if (status == ABI_TRANSLATED_MISMATCH) {
                String host = !kernelAbi.isEmpty() ? kernelAbi : effectiveAbi;
                return "TRANSLATED_MISMATCH (kernel=" + host + ", janux=" + packagedJanuxAbi + ")";
            }
            if (status == ABI_MISSING_JANUX) {
                return "MISSING_JANUX (abi=" + effectiveAbi + ")";
            }
            return "UNSUPPORTED_ARCH (" + effectiveAbi + ")";
        }
    }

    public static int readElf64Machine(byte[] buf, int len) {
        int n = buf == null ? 0 : Math.min(len, buf.length);
        if (n < 20 || buf[0] != 0x7f || buf[1] != 'E' || buf[2] != 'L' || buf[3] != 'F') {
            return ELF_MACHINE_INVALID;
        }
        if (buf[4] != 2 || buf[5] != 1) return ELF_MACHINE_INVALID;
        return readLe16(buf, 18);
    }

    public static String abiForElfMachine(int eMachine) {
        if (eMachine == ELF_MACHINE_AARCH64) return ABI_ARM64;
        if (eMachine == ELF_MACHINE_X86_64) return ABI_X86_64;
        return "";
    }

    public static String abiForKernelMachine(String utsMachine) {
        if (utsMachine == null) return "";
        String t = utsMachine.trim();
        if (t.isEmpty()) return "";
        String lower = t.toLowerCase(Locale.ROOT);
        if ("aarch64".equals(lower) || "arm64".equals(lower)) return ABI_ARM64;
        if ("x86_64".equals(lower) || "amd64".equals(lower)) return ABI_X86_64;
        if ("armv7l".equals(lower) || "armv8l".equals(lower) || "arm".equals(lower)) return "armeabi-v7a";
        if ("i386".equals(lower) || "i686".equals(lower) || "x86".equals(lower)) return "x86";
        return t;
    }

    /**
     * Evaluates whether the host Linux kernel, Android 64-bit userland, and packaged libjanux.so ELF
     * form a supported native arm64-v8a runtime. Rejects x86_64 emulators running arm64 APKs via
     * binary translation (libndk_translation / libhoudini), 32-bit userlands, and missing libjanux.so.
     */
    public static RuntimeAbiStatus evaluateRuntimeAbi(String kernelMachine, int januxElfMachine,
                                                      String[] supported64BitAbis, String[] supportedAbis) {
        String kernelAbi = abiForKernelMachine(kernelMachine);
        String januxAbi = abiForElfMachine(januxElfMachine);
        boolean has64List = supported64BitAbis != null;
        boolean userlandHasArm64 = containsAbi(supported64BitAbis, ABI_ARM64);

        String effectiveAbi;
        if (ABI_X86_64.equals(kernelAbi)) {
            effectiveAbi = ABI_X86_64;
        } else if (ABI_ARM64.equals(kernelAbi)) {
            effectiveAbi = (!has64List || userlandHasArm64)
                ? ABI_ARM64 : firstNonEmptyAbi(supportedAbis, "armeabi-v7a");
        } else if (!kernelAbi.isEmpty()) {
            effectiveAbi = kernelAbi;
        } else {
            String from64 = firstPreferred64Abi(supported64BitAbis);
            effectiveAbi = !from64.isEmpty() ? from64 : firstNonEmptyAbi(supportedAbis, "unknown");
        }

        int status;
        if (!januxAbi.isEmpty() && !effectiveAbi.isEmpty() && !effectiveAbi.equals(januxAbi)) {
            status = ABI_TRANSLATED_MISMATCH;
        } else if (!ABI_ARM64.equals(effectiveAbi)) {
            status = ABI_UNSUPPORTED_ARCH;
        } else if (januxElfMachine == ELF_MACHINE_UNCHECKED) {
            status = ABI_OK;
        } else if (januxAbi.isEmpty()) {
            status = ABI_MISSING_JANUX;
        } else {
            status = ABI_OK;
        }
        return new RuntimeAbiStatus(status, effectiveAbi, kernelAbi, januxAbi);
    }

    private static boolean containsAbi(String[] list, String target) {
        if (list == null || target == null) return false;
        for (String s : list) {
            if (target.equals(s)) return true;
        }
        return false;
    }

    private static String firstPreferred64Abi(String[] list) {
        if (list == null) return "";
        for (String s : list) {
            if (ABI_ARM64.equals(s) || ABI_X86_64.equals(s)) return s;
        }
        return "";
    }

    private static String firstNonEmptyAbi(String[] list, String fallback) {
        if (list != null) {
            for (String s : list) {
                if (s != null && !s.trim().isEmpty()) return s.trim();
            }
        }
        return fallback;
    }

    /** Extracts the PT_INTERP path from an ELF64 little-endian header buffer, or "" if absent/invalid. */
    public static String readElf64Interp(byte[] buf, int len) {
        int n = buf == null ? 0 : Math.min(len, buf.length);
        if (n < 64 || buf[0] != 0x7f || buf[1] != 'E' || buf[2] != 'L' || buf[3] != 'F') return "";
        if (buf[4] != 2 || buf[5] != 1) return "";
        long phoff = readLe64(buf, 32);
        int phent = readLe16(buf, 54);
        int phnum = readLe16(buf, 56);
        if (phoff < 64 || phent < 56 || phnum <= 0 || phnum > 64) return "";
        for (int i = 0; i < phnum; i++) {
            long off = phoff + (long) i * phent;
            if (off < 0 || off + 56 > n) break;
            int io = (int) off;
            if (readLe32(buf, io) != 3) continue; /* PT_INTERP */
            long pOff = readLe64(buf, io + 8);
            long pFilesz = readLe64(buf, io + 32);
            if (pOff < 0 || pFilesz <= 1 || pFilesz > 512 || pOff > n - pFilesz) return "";
            int start = (int) pOff;
            int end = start + (int) pFilesz;
            while (end > start && buf[end - 1] == 0) end--;
            if (end <= start) return "";
            String s = new String(buf, start, end - start, StandardCharsets.UTF_8);
            return (s.startsWith("/") && s.indexOf('\0') < 0) ? s : "";
        }
        return "";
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
}
