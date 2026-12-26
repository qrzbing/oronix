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

    public static final String ORONIX_PACKAGES_FLAKE_URL = "github:Era-Nova/oronix-packages";
    public static final String LEGACY_ORONIX_PACKAGES_FLAKE_URL = "github:qrzbing/oronix-packages";
    public static final String ORONIX_PACKAGES_RAW_BASE =
        "https://raw.githubusercontent.com/Era-Nova/oronix-packages/master";

    /** Accepts both the current {@code Era-Nova/oronix-packages} and legacy {@code qrzbing/oronix-packages} flake refs. */
    public static boolean isOfficialOronixPackagesFlakeUrl(String flakeUrl) {
        String norm = normalizeFlakeUrl(flakeUrl);
        return ORONIX_PACKAGES_FLAKE_URL.equalsIgnoreCase(norm)
            || LEGACY_ORONIX_PACKAGES_FLAKE_URL.equalsIgnoreCase(norm);
    }
    public static final String NIXPKGS_GCROOT_PREFIX = "nixpkgs-";
    public static final String BASE_ORONIX_PACKAGES_GCROOT_NAME = "base-oronix-packages";
    public static final String DEFAULT_OPENGL_DRIVER_GCROOT_NAME = "default-opengl-driver";
    public static final String DEFAULT_OPENGL_DRIVER_GCROOT_PATH =
        MirrorLogic.NIX_GCROOTS_ROOT + "/" + DEFAULT_OPENGL_DRIVER_GCROOT_NAME;
    public static final String NIX_ENV_PREFIX =
        "export NIX_REMOTE= SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt"
        + " NIX_SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt";
    public static final long MAX_FLAKE_TARBALL_BYTES = 64L * 1024L * 1024L;
    public static final int FLAKE_FETCH_CONNECT_TIMEOUT_SEC = 15;
    public static final int FLAKE_FETCH_STALLED_TIMEOUT_SEC = 30;
    public static final int DEFAULT_PROFILE_PRIORITY = 5;
    public static final int MIN_PROFILE_PRIORITY = -1_000_000;
    public static final int MAX_PROFILE_PRIORITY = 1_000_000;

    /** Structured details parsed from a {@code nix profile install/add} file-collision error. */
    public static final class ProfileConflict {
        public final String existingFilePath;
        public final String newFilePath;
        public final String relativePath;
        public final String existingStorePath;
        public final String existingPkgName;
        public final String newStorePath;
        public final String newPkgName;
        public final String existingProfileKey;
        public final int conflictPriority;
        public final boolean hasConflictPriority;
        public final int prioritizeNewPriority;
        public final int prioritizeExistingPriority;

        public ProfileConflict(String existingFilePath, String newFilePath, String relativePath,
                               String existingStorePath, String existingPkgName,
                               String newStorePath, String newPkgName,
                               String existingProfileKey, int conflictPriority,
                               boolean hasConflictPriority, int prioritizeNewPriority,
                               int prioritizeExistingPriority) {
            this.existingFilePath = existingFilePath != null ? existingFilePath : "";
            this.newFilePath = newFilePath != null ? newFilePath : "";
            this.relativePath = relativePath != null ? relativePath : "";
            this.existingStorePath = existingStorePath != null ? existingStorePath : "";
            this.existingPkgName = existingPkgName != null ? existingPkgName : "";
            this.newStorePath = newStorePath != null ? newStorePath : "";
            this.newPkgName = newPkgName != null ? newPkgName : "";
            this.existingProfileKey = existingProfileKey != null ? existingProfileKey : "";
            this.conflictPriority = conflictPriority;
            this.hasConflictPriority = hasConflictPriority;
            this.prioritizeNewPriority = prioritizeNewPriority;
            this.prioritizeExistingPriority = prioritizeExistingPriority;
        }

        public String displayFile() {
            if (!relativePath.isEmpty()) return relativePath;
            if (!existingFilePath.isEmpty()) return existingFilePath;
            return newFilePath;
        }

        public String formatSummary() {
            StringBuilder sb = new StringBuilder();
            sb.append("An existing package already provides the following file");
            String file = displayFile();
            if (!file.isEmpty()) sb.append(": ").append(file);
            String existingLabel = !existingPkgName.isEmpty() ? existingPkgName
                : (!existingProfileKey.isEmpty() ? existingProfileKey : existingStorePath);
            if (!existingLabel.isEmpty()) {
                sb.append("\nExisting: ").append(existingLabel);
                if (hasConflictPriority) sb.append(" (priority ").append(conflictPriority).append(')');
            }
            String newLabel = !newPkgName.isEmpty() ? newPkgName : newStorePath;
            if (!newLabel.isEmpty()) {
                sb.append("\nNew: ").append(newLabel);
            }
            return sb.toString();
        }
    }

    /** Relaxed remote binary-cache / flake timeout flags (overrides {@code nix.conf}'s 5s default). */
    public static String relaxedFetchTimeoutOpts() {
        return " --option connect-timeout " + FLAKE_FETCH_CONNECT_TIMEOUT_SEC
            + " --option stalled-download-timeout " + FLAKE_FETCH_STALLED_TIMEOUT_SEC;
    }

    /**
     * POSIX {@code sh} snippet emitting up to 6 {@code warning:}/{@code error:} lines from {@code $DRY}
     * to stderr (safe under {@code set -eu} and {@code set -f}) so cache timeouts remain visible on refusal.
     */
    public static String dryDiagStderrSnippet() {
        return "W_CNT=0; IFS=$NL; for WLINE in $DRY; do "
            + "case \"$WLINE\" in "
            + "warning:*|error:*|Warning:*|Error:*|*\"warning:\"*|*\"error:\"*) "
            + "printf '%s\\n' \"$WLINE\" >&2; W_CNT=$((W_CNT + 1)); "
            + "if [ \"$W_CNT\" -ge 6 ]; then break; fi ;; "
            + "esac; done; IFS=$OLD_IFS";
    }

    private static final String NIX32_ALPHABET = "0123456789abcdfghijklmnpqrsvwxyz";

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

    /** A locked {@code type="github"} node parsed from a {@code flake.lock} file. */
    public static final class LockedGithubInput {
        public final String nodeName;
        public final String owner;
        public final String repo;
        public final String rev;
        public final String narHash;
        public final String name;
        public final String storePath;

        public LockedGithubInput(String nodeName, String owner, String repo, String rev,
                                 String narHash, String name, String storePath) {
            this.nodeName = nodeName != null ? nodeName : "";
            this.owner = owner != null ? owner : "";
            this.repo = repo != null ? repo : "";
            this.rev = rev != null ? rev : "";
            this.narHash = narHash != null ? narHash : "";
            this.name = (name != null && !name.isEmpty()) ? name : "source";
            this.storePath = storePath != null ? storePath : "";
        }

        public String lockedFlakeUrl() {
            if (!isValidGithubOwner(owner) || !isValidGithubRepo(repo)
                    || !isValidRev(rev) || !isValidNarHash(narHash)) {
                return "";
            }
            return "github:" + owner + "/" + repo + "/" + rev + "?narHash=" + encodeQueryValue(narHash);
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

    /** Builds a direct {@code nix flake metadata --refresh --json} command for fallback resolution. */
    public static String buildFlakeMetadataCmd(String flakeUrl) {
        String norm = normalizeFlakeUrl(flakeUrl);
        if (norm.isEmpty()) throw new IllegalArgumentException("invalid flakeUrl");
        return "set -eu\n"
            + NIX_ENV_PREFIX + "\n"
            + "nix flake metadata --refresh --json --option flake-registry ''"
            + " --option connect-timeout " + FLAKE_FETCH_CONNECT_TIMEOUT_SEC
            + " --option stalled-download-timeout " + FLAKE_FETCH_STALLED_TIMEOUT_SEC
            + " " + GuestConfigLogic.shQuote(norm) + "\n";
    }

    /** Extracts a validated {@code /nix/store/...} {@code path} from {@code nix flake metadata --json} output. */
    public static String parseFlakeMetadataStorePath(String rawOutput) {
        String clean = stripAnsi(rawOutput);
        int start = clean.indexOf('{');
        int end = clean.lastIndexOf('}');
        if (start < 0 || end <= start) return "";
        String body = clean.substring(start, end + 1);
        try {
            JsonStream js = new JsonStream(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
            js.expect('{');
            String path = "";
            while (!js.tryConsume('}')) {
                String k = js.readString();
                js.expect(':');
                if ("path".equals(k) && js.peekNonWs() == '"') path = js.readString();
                else js.skipValue(0);
                if (!js.tryConsume(',')) {
                    js.expect('}');
                    break;
                }
            }
            return isValidStorePath(path) ? path : "";
        } catch (IOException ignored) {
            return "";
        }
    }

    /**
     * Extracts a validated 40-hex lowercase commit SHA from {@code nix flake metadata --json} output,
     * checking top-level {@code "revision"} first and falling back to {@code "locked"."rev"}.
     */
    public static String parseFlakeMetadataRev(String rawOutput) {
        String clean = stripAnsi(rawOutput);
        int start = clean.indexOf('{');
        int end = clean.lastIndexOf('}');
        if (start < 0 || end <= start) return "";
        String body = clean.substring(start, end + 1);
        try {
            JsonStream js = new JsonStream(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
            js.expect('{');
            String topRev = "";
            String lockedRev = "";
            while (!js.tryConsume('}')) {
                String k = js.readString();
                js.expect(':');
                if ("revision".equals(k) && js.peekNonWs() == '"') {
                    topRev = js.readString();
                } else if ("locked".equals(k) && js.peekNonWs() == '{') {
                    js.expect('{');
                    while (!js.tryConsume('}')) {
                        String lk = js.readString();
                        js.expect(':');
                        if ("rev".equals(lk) && js.peekNonWs() == '"') {
                            lockedRev = js.readString();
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
            String normTop = topRev.trim().toLowerCase(Locale.ROOT);
            if (isValidRev(normTop)) return normTop;
            String normLocked = lockedRev.trim().toLowerCase(Locale.ROOT);
            return isValidRev(normLocked) ? normLocked : "";
        } catch (IOException ignored) {
            return "";
        }
    }

    /** Extracts locked {@code type="github"} inputs (deduplicated by store path) from a {@code flake.lock} JSON document. */
    public static List<LockedGithubInput> parseFlakeLockGithubInputs(String json) {
        if (json == null || json.trim().isEmpty()) return Collections.emptyList();
        try {
            return parseLockGithubInputs(new JsonStream(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8))));
        } catch (IOException e) {
            return Collections.emptyList();
        }
    }

    public static List<LockedGithubInput> parseLockGithubInputs(JsonStream js) throws IOException {
        Map<String, LockedGithubInput> byStorePath = new LinkedHashMap<>();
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
                                String lowerRev = rev.trim().toLowerCase(Locale.ROOT);
                                if ("github".equals(type) && isValidGithubOwner(owner) && isValidGithubRepo(repo)
                                        && isValidRev(lowerRev) && isValidNarHash(nh)) {
                                    String effName = name.isEmpty() ? "source" : name;
                                    String sp = fixedOutputSourceStorePath(nh, effName);
                                    if (!sp.isEmpty() && !byStorePath.containsKey(sp)) {
                                        byStorePath.put(sp, new LockedGithubInput(
                                            nodeName, owner, repo, lowerRev, nh, effName, sp));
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
        return new ArrayList<>(byStorePath.values());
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

    public static String stripAnsi(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String s = raw.replaceAll("\u001b\\][^\u0007\u001b]*(?:\u0007|\u001b\\\\)", "");
        s = s.replaceAll("\u001b\\[[0-9;?]*[A-Za-z]", "");
        return s.replace("\r", "");
    }

    public static int clampProfilePriority(long raw) {
        if (raw < MIN_PROFILE_PRIORITY) return MIN_PROFILE_PRIORITY;
        if (raw > MAX_PROFILE_PRIORITY) return MAX_PROFILE_PRIORITY;
        return (int) raw;
    }

    /**
     * Parses Nix's multi-line {@code nix profile install/add} file-collision error output,
     * returning {@code null} when the output does not describe a profile file conflict.
     */
    public static ProfileConflict parseProfileConflict(String rawOutput) {
        String clean = stripAnsi(rawOutput);
        if (clean.isEmpty()) return null;
        String[] lines = clean.split("\n", -1);
        final String header = "An existing package already provides the following file:";
        int startIdx = -1;
        for (int i = lines.length - 1; i >= 0; i--) {
            if (lines[i].contains(header)) {
                startIdx = i;
                break;
            }
        }
        if (startIdx < 0) return null;

        String existingFile = "";
        String newFile = "";
        String existingKey = "";
        int conflictPrio = DEFAULT_PROFILE_PRIORITY;
        boolean hasConflictPrio = false;
        Integer parsedNewPrio = null;
        Integer parsedExistingPrio = null;
        int sec = 1; /* 1=existingFile, 2=newFile, 3=removeCmd, 4=prioNew, 5=prioExisting */

        for (int i = startIdx + 1; i < lines.length; i++) {
            String t = lines[i].trim();
            if (t.isEmpty()) continue;
            if (t.startsWith("error:")) break;
            if (t.equals("This is the conflicting file from the new package:")) {
                sec = 2;
                continue;
            }
            if (t.equals("To remove the existing package:")) {
                sec = 3;
                continue;
            }
            if (t.startsWith("The conflicting packages have a priority of ")) {
                Integer p = parseLeadingInt(t.substring("The conflicting packages have a priority of ".length()));
                if (p != null) {
                    conflictPrio = p;
                    hasConflictPrio = true;
                }
                sec = 0;
                continue;
            }
            if (t.equals("To prioritise the new package:") || t.equals("To prioritize the new package:")) {
                sec = 4;
                continue;
            }
            if (t.equals("To prioritise the existing package:") || t.equals("To prioritize the existing package:")) {
                sec = 5;
                continue;
            }
            if (sec == 1 && existingFile.isEmpty() && t.startsWith("/")) {
                existingFile = t;
                sec = 0;
            } else if (sec == 2 && newFile.isEmpty() && t.startsWith("/")) {
                newFile = t;
                sec = 0;
            } else if (sec == 3 && existingKey.isEmpty() && t.startsWith("nix profile remove ")) {
                existingKey = extractLastProfileArg(t.substring("nix profile remove ".length()));
                sec = 0;
            } else if (sec == 4 && parsedNewPrio == null) {
                Integer p = extractPriorityFlag(t);
                if (p != null) parsedNewPrio = p;
                sec = 0;
            } else if (sec == 5 && parsedExistingPrio == null) {
                Integer p = extractPriorityFlag(t);
                if (p != null) parsedExistingPrio = p;
                sec = 0;
            }
        }

        if (existingFile.isEmpty() && newFile.isEmpty()) return null;
        String[] existingParts = splitStoreFilePath(existingFile);
        String[] newParts = splitStoreFilePath(newFile);
        String relPath = !existingParts[2].isEmpty() ? existingParts[2] : newParts[2];
        int prioNew = parsedNewPrio != null ? parsedNewPrio : clampProfilePriority((long) conflictPrio - 1L);
        int prioExisting = parsedExistingPrio != null ? parsedExistingPrio : clampProfilePriority((long) conflictPrio + 1L);
        return new ProfileConflict(
            existingFile, newFile, relPath,
            existingParts[0], existingParts[1],
            newParts[0], newParts[1],
            existingKey, conflictPrio, hasConflictPrio, prioNew, prioExisting);
    }

    private static String[] splitStoreFilePath(String path) {
        if (path == null || !path.startsWith("/nix/store/")) return new String[]{ "", "", "" };
        int slash = path.indexOf('/', 11);
        String storePath = slash > 0 ? path.substring(0, slash) : path;
        String rel = (slash > 0 && slash + 1 < path.length()) ? path.substring(slash + 1) : "";
        if (!isValidStorePath(storePath)) return new String[]{ "", "", "" };
        return new String[]{ storePath, storePath.substring(44), rel };
    }

    private static String extractLastProfileArg(String rest) {
        if (rest == null) return "";
        String s = rest.trim();
        if (s.isEmpty()) return "";
        int lastWs = s.lastIndexOf(' ');
        String tok = lastWs >= 0 ? s.substring(lastWs + 1).trim() : s;
        if (tok.length() >= 2 && ((tok.startsWith("'") && tok.endsWith("'"))
                || (tok.startsWith("\"") && tok.endsWith("\"")))) {
            tok = tok.substring(1, tok.length() - 1);
        }
        return tok;
    }

    private static Integer extractPriorityFlag(String line) {
        if (line == null) return null;
        int idx = line.indexOf("--priority");
        if (idx < 0) return null;
        int after = idx + "--priority".length();
        if (after >= line.length()) return null;
        char sep = line.charAt(after);
        if (sep != ' ' && sep != '\t' && sep != '=') return null;
        return parseLeadingInt(line.substring(after + 1).trim());
    }

    private static Integer parseLeadingInt(String s) {
        if (s == null || s.isEmpty()) return null;
        int i = 0;
        int len = s.length();
        boolean neg = false;
        if (s.charAt(0) == '-') {
            neg = true;
            i = 1;
        } else if (s.charAt(0) == '+') {
            i = 1;
        }
        int startDigits = i;
        while (i < len && s.charAt(i) >= '0' && s.charAt(i) <= '9' && (i - startDigits) < 12) i++;
        if (i == startDigits) return null;
        try {
            long val = Long.parseLong(s.substring(0, i));
            return clampProfilePriority(val);
        } catch (NumberFormatException e) {
            return neg ? MIN_PROFILE_PRIORITY : MAX_PROFILE_PRIORITY;
        }
    }

    private static int leadingIndent(String line) {
        int n = 0;
        while (n < line.length()) {
            char c = line.charAt(n);
            if (c == ' ') n++;
            else if (c == '\t') n += 2;
            else break;
        }
        return n;
    }

    public static String extractError(int exitCode, String rawOutput) {
        String clean = stripAnsi(rawOutput);
        ProfileConflict conflict = parseProfileConflict(clean);
        String base;
        if (conflict != null) {
            base = conflict.formatSummary();
        } else {
            String[] lines = clean.split("\n", -1);
            int lastErrIdx = -1;
            int lastErrIndent = 0;
            String lastErr = "";
            for (int i = 0; i < lines.length; i++) {
                String t = lines[i].trim();
                if (t.startsWith("error:")) {
                    String m = t.substring(6).trim();
                    if (!m.isEmpty()) {
                        lastErrIdx = i;
                        lastErrIndent = leadingIndent(lines[i]);
                        lastErr = m;
                    }
                }
            }
            if (lastErrIdx >= 0) {
                if (lastErr.endsWith(":") || lastErr.endsWith(";")) {
                    StringBuilder sb = new StringBuilder(lastErr);
                    int added = 0;
                    for (int i = lastErrIdx + 1; i < lines.length && added < 5; i++) {
                        String t = lines[i].trim();
                        if (t.isEmpty()) continue;
                        if (leadingIndent(lines[i]) <= lastErrIndent
                                || t.startsWith("error:") || t.startsWith("warning:")) {
                            break;
                        }
                        if (sb.length() + 1 + t.length() > 480) {
                            if (added == 0) {
                                int avail = Math.max(0, 479 - sb.length());
                                if (avail > 8) sb.append('\n').append(t, 0, Math.min(t.length(), avail)).append('…');
                            }
                            break;
                        }
                        sb.append('\n').append(t);
                        added++;
                    }
                    base = sb.toString();
                } else {
                    base = lastErr;
                }
            } else {
                base = tailNonEmpty(clean, 320);
            }
        }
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
