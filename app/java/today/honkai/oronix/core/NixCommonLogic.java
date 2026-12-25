package today.honkai.oronix.core;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;

/** Pure-JVM Nix constants, GitHub flake parsing, prefetch/lock helpers, and validation/error helpers shared across core, distro, gpu, and store. */
public final class NixCommonLogic {
    private NixCommonLogic() {}

    public static final String ORONIX_PACKAGES_FLAKE_URL = "github:qrzbing/oronix-packages";
    public static final String ORONIX_PACKAGES_RAW_BASE =
        "https://raw.githubusercontent.com/qrzbing/oronix-packages/master";
    public static final String NIXPKGS_GCROOT_PREFIX = "nixpkgs-";
    public static final String GPU_ORONIX_PACKAGES_GCROOT_NAME = "gpu-oronix-packages";
    public static final String NIX_ENV_PREFIX =
        "export NIX_REMOTE= SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt"
        + " NIX_SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt";
    public static final long MAX_FLAKE_TARBALL_BYTES = 64L * 1024L * 1024L;
    public static final int FLAKE_FETCH_CONNECT_TIMEOUT_SEC = 15;
    public static final int FLAKE_FETCH_STALLED_TIMEOUT_SEC = 30;

    private static final String NIX32_ALPHABET = "0123456789abcdfghijklmnpqrsvwxyz";

    public static final class LockedGithubInput {
        public final String nodeName;
        public final String owner;
        public final String repo;
        public final String rev;
        public final String narHash;
        public final String storePath;
        public final String flakeUrl;

        public LockedGithubInput(String nodeName, String owner, String repo, String rev,
                                 String narHash, String storePath, String flakeUrl) {
            this.nodeName = nodeName != null ? nodeName : "";
            this.owner = owner != null ? owner : "";
            this.repo = repo != null ? repo : "";
            this.rev = rev != null ? rev : "";
            this.narHash = narHash != null ? narHash : "";
            this.storePath = storePath != null ? storePath : "";
            this.flakeUrl = flakeUrl != null ? flakeUrl : "";
        }
    }

    public static final class PrefetchResult {
        public final String storePath;
        public final String narHash;

        public PrefetchResult(String storePath, String narHash) {
            this.storePath = storePath != null ? storePath : "";
            this.narHash = narHash != null ? narHash : "";
        }
    }

    public static final class GithubFlakeRef {
        public final String owner;
        public final String repo;
        public final String ref;
        public final String narHash;

        public GithubFlakeRef(String owner, String repo, String ref, String narHash) {
            this.owner = owner != null ? owner : "";
            this.repo = repo != null ? repo : "";
            this.ref = ref != null ? ref : "";
            this.narHash = narHash != null ? narHash : "";
        }

        public String archiveUrl() {
            return buildGithubArchiveUrl(owner, repo, ref);
        }

        public String lockedFlakeUrl(String commitRev) {
            return lockedFlakeUrl(commitRev, "");
        }

        public String lockedFlakeUrl(String commitRev, String narHash) {
            if (commitRev == null) return "";
            String lower = commitRev.trim().toLowerCase(Locale.ROOT);
            if (!isValidRev(lower) || !isValidGithubOwner(owner) || !isValidGithubRepo(repo)) return "";
            String base = "github:" + owner + "/" + repo + "/" + lower;
            if (isValidNarHash(narHash)) {
                return base + "?narHash=" + encodeQueryValue(narHash);
            }
            return base;
        }
    }

    public static boolean isValidStorePath(String s) {
        if (s == null || !s.startsWith("/nix/store/") || s.length() <= 44 || s.length() > 512) return false;
        if (s.charAt(43) != '-') return false;
        for (int i = 11; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c == 0x7f || c == '/') return false;
        }
        return true;
    }

    public static boolean isValidRev(String s) {
        if (s == null || s.length() != 40) return false;
        for (int i = 0; i < 40; i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    public static boolean isValidNarHash(String s) {
        if (s == null || !s.startsWith("sha256-") || s.length() != 51) return false;
        for (int i = 7; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9') || c == '+' || c == '/' || c == '=';
            if (!ok) return false;
        }
        return true;
    }

    public static String encodeQueryValue(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '+') sb.append("%2B");
            else if (c == '=') sb.append("%3D");
            else if (c == '&') sb.append("%26");
            else if (c == '#') sb.append("%23");
            else sb.append(c);
        }
        return sb.toString();
    }

    public static String buildLocalFlakeRef(String storePath, String narHash) {
        if (!isValidStorePath(storePath) || !isValidNarHash(narHash)) return "";
        return "path:" + storePath + "?narHash=" + encodeQueryValue(narHash);
    }

    /** Deterministic content-addressed fallback rev derived from a verified {@code /nix/store/<hash>-...} path. */
    public static String fallbackRevFromStorePath(String storePath) {
        if (!isValidStorePath(storePath)) return "";
        return "nar-" + storePath.substring(11, 27);
    }

    public static String normalizeFlakeUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 512) return "";
        boolean okPrefix = s.startsWith("github:") || s.startsWith("gitlab:") || s.startsWith("sourcehut:")
            || s.startsWith("git+https://") || s.startsWith("git+http://")
            || s.startsWith("tarball+https://") || s.startsWith("tarball+http://")
            || s.startsWith("https://") || s.startsWith("http://") || s.startsWith("path:/");
        if (!okPrefix) return "";
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c == 0x7f || c == '#' || c == '"' || c == '\''
                || c == '$' || c == '`' || c == ';' || c == '|' || c == '<' || c == '>') {
                return "";
            }
        }
        return s;
    }

    /**
     * Parses a supported {@code github:<owner>/<repo>[/<ref>][?<query>]} flake reference.
     * Supports optional {@code ?ref=...}, {@code ?rev=<40-hex>}, and {@code ?narHash=<sri>} query
     * parameters; rejects unsupported parameters (e.g. {@code dir=}, {@code host=}, {@code submodules=})
     * and invalid/traversal inputs by returning {@code null}.
     */
    public static GithubFlakeRef parseGithubFlakeRef(String flakeUrl) {
        String norm = normalizeFlakeUrl(flakeUrl);
        if (!norm.startsWith("github:")) return null;
        String rest = norm.substring(7);
        int qIdx = rest.indexOf('?');
        String pathPart = qIdx >= 0 ? rest.substring(0, qIdx) : rest;
        String queryPart = qIdx >= 0 ? rest.substring(qIdx + 1) : null;

        String[] parts = pathPart.split("/", -1);
        if (parts.length < 2 || parts.length > 3) return null;
        String owner = parts[0];
        String repo = parts[1];
        String pathRef = parts.length == 3 ? parts[2] : "";
        if (!isValidGithubOwner(owner) || !isValidGithubRepo(repo)) return null;
        if (parts.length == 3 && !isValidGithubRef(pathRef)) return null;

        String qRef = "";
        String qRev = "";
        String qNarHash = "";
        if (queryPart != null) {
            if (queryPart.isEmpty()) return null;
            String[] pairs = queryPart.split("&", -1);
            for (String pair : pairs) {
                int eq = pair.indexOf('=');
                if (eq <= 0 || eq >= pair.length() - 1) return null;
                String k = pair.substring(0, eq);
                String v = pair.substring(eq + 1);
                if ("ref".equals(k)) {
                    if (!pathRef.isEmpty() || !qRef.isEmpty() || !qRev.isEmpty()) return null;
                    String decodedRef = decodeSlashesOnly(v);
                    if (!isValidGithubRef(decodedRef)) return null;
                    qRef = decodedRef;
                } else if ("rev".equals(k)) {
                    if (!pathRef.isEmpty() || !qRev.isEmpty() || !qRef.isEmpty()) return null;
                    String lowerRev = v.toLowerCase(Locale.ROOT);
                    if (!isValidRev(lowerRev)) return null;
                    qRev = lowerRev;
                } else if ("narHash".equals(k)) {
                    if (!qNarHash.isEmpty()) return null;
                    String decodedHash = decodeNarHashQueryValue(v);
                    if (!isValidNarHash(decodedHash)) return null;
                    qNarHash = decodedHash;
                } else {
                    return null;
                }
            }
        }
        String effectiveRef = !pathRef.isEmpty() ? pathRef : (!qRev.isEmpty() ? qRev : qRef);
        return new GithubFlakeRef(owner, repo, effectiveRef, qNarHash);
    }

    public static String buildGithubArchiveUrl(String owner, String repo, String ref) {
        if (!isValidGithubOwner(owner) || !isValidGithubRepo(repo)) return "";
        String effRef = ref != null ? ref : "";
        if (!effRef.isEmpty() && !isValidGithubRef(effRef)) return "";
        return "https://github.com/" + owner + "/" + repo + "/archive/"
            + (effRef.isEmpty() ? "HEAD" : effRef) + ".tar.gz";
    }

    static boolean isValidGithubOwner(String s) {
        if (s == null || s.isEmpty() || s.length() > 100) return false;
        if (s.charAt(0) == '-' || s.charAt(s.length() - 1) == '-') return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9') || c == '-' || c == '_';
            if (!ok) return false;
        }
        return true;
    }

    static boolean isValidGithubRepo(String s) {
        if (s == null || s.isEmpty() || s.length() > 100) return false;
        if (".".equals(s) || "..".equals(s) || s.contains("..")) return false;
        char first = s.charAt(0);
        if (first == '-' || first == '.') return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.';
            if (!ok) return false;
        }
        return true;
    }

    static boolean isValidGithubRef(String s) {
        if (s == null || s.isEmpty() || s.length() > 200) return false;
        if (s.startsWith("/") || s.endsWith("/") || s.contains("//") || s.contains("..")) return false;
        String[] segs = s.split("/", -1);
        for (String seg : segs) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) return false;
            if (seg.charAt(0) == '.' || seg.charAt(0) == '-' || seg.endsWith(".") || seg.endsWith(".lock")) {
                return false;
            }
            for (int i = 0; i < seg.length(); i++) {
                char c = seg.charAt(i);
                boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.' || c == '+';
                if (!ok) return false;
            }
        }
        return true;
    }

    private static String decodeSlashesOnly(String raw) {
        if (raw == null || raw.indexOf('%') < 0) return raw != null ? raw : "";
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '%') {
                if (i + 2 < raw.length() && raw.charAt(i + 1) == '2'
                        && (raw.charAt(i + 2) == 'F' || raw.charAt(i + 2) == 'f')) {
                    sb.append('/');
                    i += 2;
                } else {
                    return "";
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String decodeNarHashQueryValue(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        if (raw.indexOf('%') < 0) return raw;
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '%') {
                if (i + 2 >= raw.length()) return "";
                String hex = raw.substring(i + 1, i + 3).toUpperCase(Locale.ROOT);
                if ("2B".equals(hex)) sb.append('+');
                else if ("2F".equals(hex)) sb.append('/');
                else if ("3D".equals(hex)) sb.append('=');
                else return "";
                i += 2;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** Extracts the 40-hex commit SHA from a GitHub {@code .tar.gz} archive stream, or {@code ""} if absent/invalid. */
    public static String extractGithubArchiveRev(InputStream gzStream) {
        return TarGzLogic.extractGithubArchiveRev(gzStream);
    }

    /** Extracts the 40-hex commit SHA from a GitHub {@code .tar.gz} byte buffer, or {@code ""} if absent/invalid. */
    public static String extractGithubArchiveRev(byte[] gzBytes) {
        if (gzBytes == null || gzBytes.length == 0) return "";
        return TarGzLogic.extractGithubArchiveRev(new ByteArrayInputStream(gzBytes));
    }

    public static String buildPrefetchTarballCmd(String guestTarPath, String name) {
        if (guestTarPath == null || guestTarPath.trim().isEmpty()
                || guestTarPath.indexOf('\0') >= 0 || guestTarPath.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("invalid guestTarPath");
        }
        if (name == null || name.trim().isEmpty()
                || name.indexOf('\0') >= 0 || name.indexOf('\n') >= 0 || name.indexOf('/') >= 0) {
            throw new IllegalArgumentException("invalid prefetch name");
        }
        return "set -eu\n"
            + NIX_ENV_PREFIX + "\n"
            + "nix store prefetch-file --unpack --json --name " + GuestConfigLogic.shQuote(name)
            + " " + GuestConfigLogic.shQuote("file://" + guestTarPath) + "\n";
    }

    /** Opportunistically substitutes locked flake inputs from binary caches before evaluating a local flake. */
    public static String buildPrefetchStorePathsCmd(List<String> storePaths, String substitutersOrNull) {
        if (storePaths == null || storePaths.isEmpty()) return "";
        StringBuilder paths = new StringBuilder();
        for (String p : storePaths) {
            if (!isValidStorePath(p)) continue;
            paths.append(' ').append(GuestConfigLogic.shQuote(p));
        }
        if (paths.length() == 0) return "";
        StringBuilder sb = new StringBuilder();
        sb.append(NIX_ENV_PREFIX).append('\n');
        sb.append("rc=0\n");
        sb.append("nix-store -r --ignore-unknown --option max-jobs 0 --option fallback true"
            + " --option connect-timeout 3 --option download-attempts 1");
        if (substitutersOrNull != null && !substitutersOrNull.isEmpty()) {
            sb.append(" --option substituters ").append(GuestConfigLogic.shQuote(substitutersOrNull))
                .append(" --option extra-substituters ''");
        }
        sb.append(paths).append(" >/dev/null || rc=$?\n");
        sb.append("[ \"$rc\" -eq 137 ] && exit 137\n");
        sb.append("exit 0\n");
        return sb.toString();
    }

    /** Extracts hash and storePath from {@code nix store prefetch-file --json} (ignoring stderr warning lines). */
    public static PrefetchResult parsePrefetchJson(String rawOutput) throws IOException {
        String clean = stripAnsi(rawOutput);
        String[] lines = clean.split("\n", -1);
        for (int i = lines.length - 1; i >= 0; i--) {
            String t = lines[i].trim();
            if (!t.startsWith("{") || !t.endsWith("}")) continue;
            try {
                JsonStream js = new JsonStream(new ByteArrayInputStream(t.getBytes(StandardCharsets.UTF_8)));
                js.expect('{');
                String hash = "", sp = "";
                while (!js.tryConsume('}')) {
                    String k = js.readString();
                    js.expect(':');
                    if ("hash".equals(k) && js.peekNonWs() == '"') hash = js.readString();
                    else if ("storePath".equals(k) && js.peekNonWs() == '"') sp = js.readString();
                    else js.skipValue(0);
                    if (!js.tryConsume(',')) {
                        js.expect('}');
                        break;
                    }
                }
                if (isValidNarHash(hash) && isValidStorePath(sp)) return new PrefetchResult(sp, hash);
            } catch (IOException ignored) {}
        }
        throw new IOException(I18n.t(S.nix_err_parse_prefetch, tailNonEmpty(clean, 200)));
    }

    /** Computes Nix's content-addressed recursive store path for a locked flake input's SRI SHA-256 narHash. */
    public static String fixedOutputSourceStorePath(String narHash, String name) {
        if (!isValidNarHash(narHash)) return "";
        String effName = (name == null || name.isEmpty()) ? "source" : name;
        if (effName.length() > 211 || ".".equals(effName) || "..".equals(effName)) return "";
        for (int i = 0; i < effName.length(); i++) {
            char c = effName.charAt(i);
            if (c <= 0x20 || c == 0x7f || c == '/') return "";
        }
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(narHash.substring(7));
        } catch (IllegalArgumentException e) {
            return "";
        }
        if (raw.length != 32) return "";
        StringBuilder hex = new StringBuilder(64);
        for (byte b : raw) hex.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        byte[] digest;
        try {
            digest = MessageDigest.getInstance("SHA-256")
                .digest(("source:sha256:" + hex + ":/nix/store:" + effName).getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            return "";
        }
        byte[] folded = new byte[20];
        for (int i = 0; i < digest.length; i++) folded[i % 20] ^= digest[i];
        StringBuilder b32 = new StringBuilder(32);
        for (int i = 31; i >= 0; i--) {
            int bit = i * 5;
            int idx = bit / 8;
            int shift = bit % 8;
            int c = (folded[idx] & 0xff) >>> shift;
            if (idx + 1 < folded.length) c |= (folded[idx + 1] & 0xff) << (8 - shift);
            b32.append(NIX32_ALPHABET.charAt(c & 0x1f));
        }
        String sp = "/nix/store/" + b32 + "-" + effName;
        return isValidStorePath(sp) ? sp : "";
    }

    public static List<String> parseFlakeLockInputStorePaths(String json) {
        if (json == null || json.trim().isEmpty()) return Collections.emptyList();
        try {
            return parseLockInputStorePaths(new JsonStream(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8))));
        } catch (IOException e) {
            return Collections.emptyList();
        }
    }

    public static List<String> parseLockInputStorePaths(JsonStream js) throws IOException {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        js.expect('{');
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("nodes".equals(k) && js.peekNonWs() == '{') {
                js.expect('{');
                while (!js.tryConsume('}')) {
                    js.readString();
                    js.expect(':');
                    if (js.peekNonWs() == '{') {
                        js.expect('{');
                        while (!js.tryConsume('}')) {
                            String nk = js.readString();
                            js.expect(':');
                            if ("locked".equals(nk) && js.peekNonWs() == '{') {
                                js.expect('{');
                                String nh = "", name = "", type = "";
                                while (!js.tryConsume('}')) {
                                    String lk = js.readString();
                                    js.expect(':');
                                    if ("narHash".equals(lk) && js.peekNonWs() == '"') nh = js.readString();
                                    else if ("name".equals(lk) && js.peekNonWs() == '"') name = js.readString();
                                    else if ("type".equals(lk) && js.peekNonWs() == '"') type = js.readString();
                                    else js.skipValue(0);
                                    if (!js.tryConsume(',')) { js.expect('}'); break; }
                                }
                                if (!"path".equals(type)) {
                                    String sp = fixedOutputSourceStorePath(nh, name);
                                    if (!sp.isEmpty()) out.add(sp);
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
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
        return new ArrayList<>(out);
    }

    /** Extracts locked {@code type = "github"} inputs from a flake.lock JSON document (deduplicated by storePath). */
    public static List<LockedGithubInput> parseFlakeLockGithubInputs(String json) {
        if (json == null || json.trim().isEmpty()) return Collections.emptyList();
        try {
            JsonStream js = new JsonStream(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
            List<LockedGithubInput> out = new ArrayList<>();
            LinkedHashSet<String> seenStorePaths = new LinkedHashSet<>();
            js.expect('{');
            while (!js.tryConsume('}')) {
                String k = js.readString();
                js.expect(':');
                if ("nodes".equals(k) && js.peekNonWs() == '{') {
                    js.expect('{');
                    while (!js.tryConsume('}')) {
                        String nodeName = js.readString();
                        js.expect(':');
                        if (js.peekNonWs() == '{') {
                            js.expect('{');
                            while (!js.tryConsume('}')) {
                                String nk = js.readString();
                                js.expect(':');
                                if ("locked".equals(nk) && js.peekNonWs() == '{') {
                                    js.expect('{');
                                    String type = "", owner = "", repo = "", rev = "", nh = "", name = "";
                                    while (!js.tryConsume('}')) {
                                        String lk = js.readString();
                                        js.expect(':');
                                        if ("type".equals(lk) && js.peekNonWs() == '"') type = js.readString();
                                        else if ("owner".equals(lk) && js.peekNonWs() == '"') owner = js.readString();
                                        else if ("repo".equals(lk) && js.peekNonWs() == '"') repo = js.readString();
                                        else if ("rev".equals(lk) && js.peekNonWs() == '"') rev = js.readString();
                                        else if ("narHash".equals(lk) && js.peekNonWs() == '"') nh = js.readString();
                                        else if ("name".equals(lk) && js.peekNonWs() == '"') name = js.readString();
                                        else js.skipValue(0);
                                        if (!js.tryConsume(',')) { js.expect('}'); break; }
                                    }
                                    String revLower = rev.trim().toLowerCase(Locale.ROOT);
                                    if ("github".equals(type) && isValidGithubOwner(owner) && isValidGithubRepo(repo)
                                            && isValidRev(revLower) && isValidNarHash(nh)) {
                                        String sp = fixedOutputSourceStorePath(nh, name);
                                        String url = new GithubFlakeRef(owner, repo, "", "").lockedFlakeUrl(revLower, nh);
                                        if (!sp.isEmpty() && !url.isEmpty() && seenStorePaths.add(sp)) {
                                            out.add(new LockedGithubInput(nodeName, owner, repo, revLower, nh, sp, url));
                                        }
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
                } else {
                    js.skipValue(0);
                }
                if (!js.tryConsume(',')) { js.expect('}'); break; }
            }
            return out;
        } catch (IOException e) {
            return Collections.emptyList();
        }
    }

    /**
     * Updates {@code nodes.<nodeName>.locked} ({@code rev}, {@code narHash}, {@code lastModified}) in a
     * {@code flake.lock} JSON document for a matching {@code type = "github"} owner/repo node.
     * Preserves all other nodes, follows, and fields. Returns {@code null} if {@code lockJson} is invalid
     * or {@code nodeName} does not match the expected GitHub repository.
     */
    @SuppressWarnings("unchecked")
    public static String updateFlakeLockGithubInput(String lockJson, String nodeName, String owner, String repo,
                                                    String newRev, String newNarHash, long newLastModified) {
        if (lockJson == null || lockJson.trim().isEmpty()
                || nodeName == null || nodeName.trim().isEmpty()
                || !isValidGithubOwner(owner) || !isValidGithubRepo(repo)
                || !isValidNarHash(newNarHash) || newLastModified < 0L) {
            return null;
        }
        String revLower = newRev != null ? newRev.trim().toLowerCase(Locale.ROOT) : "";
        if (!isValidRev(revLower)) return null;
        try {
            JsonStream js = new JsonStream(new ByteArrayInputStream(lockJson.getBytes(StandardCharsets.UTF_8)));
            Object rootObj = readJsonValue(js, 0);
            if (!(rootObj instanceof Map)) return null;
            Map<String, Object> root = (Map<String, Object>) rootObj;
            Object nodesObj = root.get("nodes");
            if (!(nodesObj instanceof Map)) return null;
            Map<String, Object> nodes = (Map<String, Object>) nodesObj;
            Object nodeObj = nodes.get(nodeName);
            if (!(nodeObj instanceof Map)) return null;
            Map<String, Object> node = (Map<String, Object>) nodeObj;
            Object lockedObj = node.get("locked");
            if (!(lockedObj instanceof Map)) return null;
            Map<String, Object> locked = (Map<String, Object>) lockedObj;
            if (!"github".equals(locked.get("type"))) return null;
            Object curOwner = locked.get("owner");
            Object curRepo = locked.get("repo");
            if (!(curOwner instanceof String) || !(curRepo instanceof String)) return null;
            if (!owner.equalsIgnoreCase((String) curOwner) || !repo.equalsIgnoreCase((String) curRepo)) return null;
            if (revLower.equals(locked.get("rev")) && newNarHash.equals(locked.get("narHash"))) {
                return lockJson;
            }
            locked.put("rev", revLower);
            locked.put("narHash", newNarHash);
            locked.put("lastModified", new JsonNumberRaw(Long.toString(newLastModified)));
            locked.remove("revCount");
            StringBuilder out = new StringBuilder(lockJson.length() + 64);
            writeJsonValue(out, root, 0);
            out.append('\n');
            return out.toString();
        } catch (IOException e) {
            return null;
        }
    }

    /** Builds a {@code nix flake update} command targeting a single input inside {@code flakeDirPath}. */
    public static String buildUpdateFlakeInputCmd(String flakeDirPath, String inputName, boolean forceRelaxTimeouts) {
        if (flakeDirPath == null || !flakeDirPath.startsWith("/")
                || flakeDirPath.indexOf('\0') >= 0 || flakeDirPath.indexOf('\n') >= 0 || flakeDirPath.indexOf('\r') >= 0) {
            throw new IllegalArgumentException("invalid flakeDirPath");
        }
        if (!isValidFlakeInputName(inputName)) {
            throw new IllegalArgumentException("invalid inputName");
        }
        String timeoutOpts = forceRelaxTimeouts
            ? (" --option connect-timeout " + FLAKE_FETCH_CONNECT_TIMEOUT_SEC
                + " --option stalled-download-timeout " + FLAKE_FETCH_STALLED_TIMEOUT_SEC)
            : "";
        return "set -eu\n"
            + NIX_ENV_PREFIX + "\n"
            + "nix flake update --option flake-registry ''" + timeoutOpts
            + " --flake " + GuestConfigLogic.shQuote("path:" + flakeDirPath)
            + " " + GuestConfigLogic.shQuote(inputName) + "\n";
    }

    public static boolean isValidFlakeInputName(String name) {
        if (name == null || name.isEmpty() || name.length() > 64) return false;
        if (".".equals(name) || "..".equals(name)) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.';
            if (!ok) return false;
        }
        return true;
    }

    private static final class JsonNumberRaw {
        final String raw;
        JsonNumberRaw(String raw) { this.raw = raw; }
    }

    private static final Object JSON_NULL = new Object();

    private static Object readJsonValue(JsonStream js, int depth) throws IOException {
        if (depth > 32) throw new IOException("JSON nesting too deep");
        int b = js.peekNonWs();
        if (b < 0) throw new IOException("unexpected EOF");
        if (b == '"') return js.readString();
        if (b == '{') {
            js.expect('{');
            LinkedHashMap<String, Object> m = new LinkedHashMap<>();
            while (!js.tryConsume('}')) {
                String k = js.readString();
                js.expect(':');
                m.put(k, readJsonValue(js, depth + 1));
                if (!js.tryConsume(',')) { js.expect('}'); break; }
            }
            return m;
        }
        if (b == '[') {
            js.expect('[');
            ArrayList<Object> arr = new ArrayList<>();
            while (!js.tryConsume(']')) {
                arr.add(readJsonValue(js, depth + 1));
                if (!js.tryConsume(',')) { js.expect(']'); break; }
            }
            return arr;
        }
        if (b == 't' || b == 'f') return js.readBooleanOrSkip();
        if (b == 'n') {
            js.skipValue(depth);
            return JSON_NULL;
        }
        if (b == '-' || (b >= '0' && b <= '9')) {
            return new JsonNumberRaw(js.readNumberRaw());
        }
        throw new IOException("unexpected JSON token: " + (char) b);
    }

    @SuppressWarnings("unchecked")
    private static void writeJsonValue(StringBuilder sb, Object val, int indent) {
        if (val == null || val == JSON_NULL) {
            sb.append("null");
        } else if (val instanceof String) {
            appendJsonString(sb, (String) val);
        } else if (val instanceof Boolean) {
            sb.append(((Boolean) val) ? "true" : "false");
        } else if (val instanceof JsonNumberRaw) {
            sb.append(((JsonNumberRaw) val).raw);
        } else if (val instanceof Map) {
            Map<String, Object> m = (Map<String, Object>) val;
            if (m.isEmpty()) { sb.append("{}"); return; }
            sb.append("{\n");
            int i = 0, n = m.size();
            for (Map.Entry<String, Object> e : m.entrySet()) {
                appendIndent(sb, indent + 2);
                appendJsonString(sb, e.getKey());
                sb.append(": ");
                writeJsonValue(sb, e.getValue(), indent + 2);
                if (++i < n) sb.append(',');
                sb.append('\n');
            }
            appendIndent(sb, indent);
            sb.append('}');
        } else if (val instanceof List) {
            List<Object> l = (List<Object>) val;
            if (l.isEmpty()) { sb.append("[]"); return; }
            sb.append("[\n");
            for (int i = 0; i < l.size(); i++) {
                appendIndent(sb, indent + 2);
                writeJsonValue(sb, l.get(i), indent + 2);
                if (i + 1 < l.size()) sb.append(',');
                sb.append('\n');
            }
            appendIndent(sb, indent);
            sb.append(']');
        }
    }

    private static void appendIndent(StringBuilder sb, int n) {
        for (int i = 0; i < n; i++) sb.append(' ');
    }

    private static void appendJsonString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"') sb.append("\\\"");
            else if (c == '\\') sb.append("\\\\");
            else if (c == '\b') sb.append("\\b");
            else if (c == '\f') sb.append("\\f");
            else if (c == '\n') sb.append("\\n");
            else if (c == '\r') sb.append("\\r");
            else if (c == '\t') sb.append("\\t");
            else if (c < 0x20) sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
            else sb.append(c);
        }
        sb.append('"');
    }

    public static String stripAnsi(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String s = raw.replaceAll("\u001b\\][^\u0007\u001b]*(?:\u0007|\u001b\\\\)", "");
        s = s.replaceAll("\u001b\\[[0-9;?]*[A-Za-z]", "");
        return s.replace("\r", "");
    }

    public static String extractError(int exitCode, String rawOutput) {
        String clean = stripAnsi(rawOutput);
        String lastErr = "";
        for (String line : clean.split("\n", -1)) {
            String t = line.trim();
            if (t.startsWith("error:")) {
                String m = t.substring(6).trim();
                if (!m.isEmpty()) lastErr = m;
            }
        }
        String base = !lastErr.isEmpty() ? lastErr : tailNonEmpty(clean, 320);
        if (exitCode == 137) {
            String marker = "exit 137 (SIGKILL)";
            if (base.isEmpty()) return marker;
            if (!base.contains("137") && !base.toLowerCase(Locale.ROOT).contains("sigkill")) {
                return marker + ": " + base;
            }
            return base;
        }
        return !base.isEmpty() ? base : I18n.t(S.nix_err_cmd_failed, exitCode);
    }

    private static String tailNonEmpty(String s, int maxLen) {
        String t = s != null ? s.trim() : "";
        return t.length() <= maxLen ? t : t.substring(t.length() - maxLen);
    }
}
