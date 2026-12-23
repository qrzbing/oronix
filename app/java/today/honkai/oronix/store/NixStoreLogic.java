package today.honkai.oronix.store;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.IntConsumer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.MirrorLogic;

/** Pure Java Nix store logic: source locks, streaming packages.json trimmer, TSV search, and CLI parsers. */
public final class NixStoreLogic {
    public static final String DEFAULT_SOURCE_ID = MirrorLogic.DEFAULT_SOURCE_ID;
    public static final String QRZ_NUR_SOURCE_ID = "qrzbing-nur-packages";
    static final String QRZ_NUR_SOURCE_NAME = "qrzbing/nur-packages";
    static final String QRZ_NUR_FLAKE_URL = "github:qrzbing/nur-packages";
    public static final String ORONIX_PACKAGES_SOURCE_ID = "oronix-packages";
    static final String ORONIX_PACKAGES_SOURCE_NAME = "Oronix Packages";
    public static final String ORONIX_PACKAGES_FLAKE_URL = "github:qrzbing/oronix-packages";
    public static final String ORONIX_PACKAGES_RAW_BASE = "https://raw.githubusercontent.com/qrzbing/oronix-packages/master";
    public static final String ORONIX_PACKAGES_INDEX_URL = ORONIX_PACKAGES_RAW_BASE + "/store/index.json";
    public static final String QRZ_NUR_INDEX_URL = "https://raw.githubusercontent.com/qrzbing/nur-packages/main/store/index.json";
    static final int MAX_ORONIX_GLUE_BUILDS = 24;
    private static final Set<String> TRUSTED_ORONIX_GLUE_ATTRS = Collections.unmodifiableSet(
        new HashSet<>(Arrays.asList("box64-wine", "fonts-conf", "gpu-tools", "ai-tools")));
    /* Closed allowlist of zero-compilation glue derivations from built-in github:qrzbing/oronix-packages. */
    private static final Set<String> ORONIX_GLUE_DRV_NAMES = Collections.unmodifiableSet(
        new HashSet<>(Arrays.asList(
            "oronix-box64-wine",
            "oronix-box64-a64-libs",
            "oronix-box64-x64-libs",
            "oronix-box64",
            "oronix-wine",
            "oronix-dxvk-setup",
            "oronix-wine-aliases",
            "oronix-wine-run",
            "oronix-wine-dxvk",
            "oronix-gpu-tools",
            "oronix-gpu-info",
            "oronix-ai-tools",
            "oronix-ai-devices",
            "oronix-llama-webui",
            "oronix-fonts.conf",
            "builder.pl")));
    static final String SOURCE_TYPE_CHANNEL = "channel";
    static final String SOURCE_TYPE_FLAKE = "flake";
    /* Keep in sync with app/assets/nix/flake.lock (verified by NixStoreLogicTest). */
    static final String DEFAULT_REV = "39b5f66b5e5b20ccd09f8bb68dfb44126068fe94";
    static final String DEFAULT_NAR_HASH = "sha256-vrZ57D6py3H5lm1PIVOoIsn2MKetRMkXCz/YKuyb19A=";
    static final String DEFAULT_STORE_PATH = "/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-source";
    static final int MAX_SOURCE_HISTORY = 10;
    static final int MAX_PKG_HISTORY = 5;

    static final String NIXPKGS_GCROOT_PREFIX = "nixpkgs-";
    static final String STORE_PATH_MARKER = "ORONIX_STORE_PATH=";
    public static final String NIX_ENV_PREFIX =
        "export NIX_REMOTE= SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt"
        + " NIX_SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt";

    private static final byte[] K_PACKAGES = utf8("packages");
    private static final byte[] K_PNAME = utf8("pname");
    private static final byte[] K_VERSION = utf8("version");
    private static final byte[] K_META = utf8("meta");
    private static final byte[] K_DESC = utf8("description");
    private static final byte[] K_UNFREE = utf8("unfree");
    private static final byte[] K_BROKEN = utf8("broken");
    private static final byte[] K_PLATFORMS = utf8("platforms");

    private static final int JSON_MAX_DEPTH = 64;
    private static final String NIX32_ALPHABET = "0123456789abcdfghijklmnpqrsvwxyz";

    public static final class SourceSpec {
        public final String id;
        public final String name;
        final String type;
        final String flakeUrl;
        final String indexUrl;
        final String attrStripPrefix;
        public final String cacheId;
        final boolean builtin;

        public SourceSpec(String id, String name, String type, String flakeUrl,
                   String indexUrl, String attrStripPrefix, String cacheId, boolean builtin) {
            this.id = id != null ? id.trim() : "";
            this.name = (name != null && !name.trim().isEmpty()) ? name.trim() : this.id;
            this.type = SOURCE_TYPE_CHANNEL.equals(type) ? SOURCE_TYPE_CHANNEL : SOURCE_TYPE_FLAKE;
            boolean flake = SOURCE_TYPE_FLAKE.equals(this.type);
            this.flakeUrl = flake ? normalizeFlakeUrl(flakeUrl) : "";
            this.indexUrl = MirrorLogic.normalizeUrl(indexUrl);
            this.attrStripPrefix = attrStripPrefix != null ? attrStripPrefix.trim() : "";
            this.cacheId = (flake && cacheId != null) ? cacheId.trim() : "";
            this.builtin = builtin;
        }

        boolean isChannel() { return SOURCE_TYPE_CHANNEL.equals(type); }
        public boolean isFlake() { return SOURCE_TYPE_FLAKE.equals(type); }

        boolean indexConfigChanged(SourceSpec other) {
            if (other == null) return true;
            return !flakeUrl.equals(other.flakeUrl)
                || !indexUrl.equals(other.indexUrl)
                || !attrStripPrefix.equals(other.attrStripPrefix);
        }

        static SourceSpec nixosUnstable() {
            return new SourceSpec(DEFAULT_SOURCE_ID, DEFAULT_SOURCE_ID, SOURCE_TYPE_CHANNEL, "", "", "", "", true);
        }

        static SourceSpec qrzNur() {
            return new SourceSpec(QRZ_NUR_SOURCE_ID, QRZ_NUR_SOURCE_NAME, SOURCE_TYPE_FLAKE,
                QRZ_NUR_FLAKE_URL, QRZ_NUR_INDEX_URL, "", MirrorLogic.EXTRA_CACHE_ID_HONKAI, true);
        }

        static SourceSpec oronixPackages() {
            return new SourceSpec(ORONIX_PACKAGES_SOURCE_ID, ORONIX_PACKAGES_SOURCE_NAME, SOURCE_TYPE_FLAKE,
                ORONIX_PACKAGES_FLAKE_URL, ORONIX_PACKAGES_INDEX_URL, "", MirrorLogic.EXTRA_CACHE_ID_HONKAI, true);
        }
    }

    public static List<SourceSpec> builtinSources() {
        return Collections.unmodifiableList(Arrays.asList(
            SourceSpec.nixosUnstable(),
            SourceSpec.oronixPackages(),
            SourceSpec.qrzNur()));
    }

    static boolean isBuiltinOronixPackagesSource(SourceSpec spec) {
        return spec != null && spec.builtin && spec.isFlake()
            && ORONIX_PACKAGES_SOURCE_ID.equals(spec.id)
            && ORONIX_PACKAGES_FLAKE_URL.equals(spec.flakeUrl);
    }

    private static boolean isValidPresetSlug(String s, String prefix, int maxLen) {
        if (s == null || !s.startsWith(prefix) || s.length() <= prefix.length() || s.length() > maxLen) {
            return false;
        }
        for (int i = prefix.length(); i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-';
            if (!ok) return false;
        }
        return true;
    }

    public static boolean isTrustedOronixGlueAttr(String attr) {
        if (attr == null || attr.isEmpty()) return false;
        String base = stripSystemAttrPrefix(attr.trim());
        if (TRUSTED_ORONIX_GLUE_ATTRS.contains(base)) return true;
        return isValidPresetSlug(base, "preset-", 64);
    }

    private static boolean isAllowedOronixGlueDrvName(String name) {
        if (name == null || name.isEmpty()) return false;
        if (ORONIX_GLUE_DRV_NAMES.contains(name)) return true;
        if (isValidPresetSlug(name, "oronix-preset-", 71)) return true;
        if (name.startsWith("oronix-box64-")) {
            String ver = name.substring("oronix-box64-".length());
            if (ver.isEmpty() || ver.length() > 64) return false;
            char first = ver.charAt(0);
            if (first < '0' || first > '9') return false;
            for (int i = 1; i < ver.length(); i++) {
                char c = ver.charAt(i);
                boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z') || c == '.' || c == '_' || c == '+' || c == '-';
                if (!ok) return false;
            }
            return true;
        }
        return false;
    }

    /**
     * Returns true when every derivation in {@code toBuild} is a valid {@code .drv} store path
     * matching our closed allowlist of official zero-compile Oronix glue derivations (plus nixpkgs's
     * {@code builder.pl}), guarding against accidental or tampered on-device C/C++ builds.
     */
    public static boolean isOnlyOronixGlueBuilds(List<String> toBuild) {
        if (toBuild == null || toBuild.isEmpty() || toBuild.size() > MAX_ORONIX_GLUE_BUILDS) return false;
        for (String drv : toBuild) {
            if (!isValidStorePath(drv) || !drv.endsWith(".drv")) return false;
            if (!isAllowedOronixGlueDrvName(drvDisplayName(drv))) return false;
        }
        return true;
    }

    static boolean isOnlyOronixGlueBuilds(DryRunPlan plan) {
        return plan != null && plan.isOnlyOronixGlueBuilds();
    }

    public static boolean isBuiltinSourceId(String id) {
        if (id == null || id.isEmpty()) return false;
        for (SourceSpec s : builtinSources()) {
            if (s.id.equals(id)) return true;
        }
        return false;
    }

    /** Returns the non-FHS base attr for nixpkgs *-fhs / *-fhsenv wrappers, or "" otherwise. */
    static String fhsBaseAttr(String attr) {
        if (attr == null) return "";
        if (attr.endsWith("-fhs") && attr.length() > 4) return attr.substring(0, attr.length() - 4);
        if (attr.endsWith("-fhsenv") && attr.length() > 7) return attr.substring(0, attr.length() - 7);
        return "";
    }

    static int countSourcesUsingCache(List<SourceSpec> sources, String cacheId, String excludeSourceId) {
        if (sources == null || cacheId == null || cacheId.isEmpty()) return 0;
        int n = 0;
        for (SourceSpec s : sources) {
            if (s != null && cacheId.equals(s.cacheId) && !s.id.equals(excludeSourceId)) n++;
        }
        return n;
    }

    static final class FlakeMeta {
        final String rev;
        final String narHash;
        final String storePath;
        final String lockedUrl;
        final List<String> inputStorePaths;

        FlakeMeta(String rev, String narHash, String storePath, String lockedUrl) {
            this(rev, narHash, storePath, lockedUrl, Collections.emptyList());
        }

        FlakeMeta(String rev, String narHash, String storePath, String lockedUrl, List<String> inputStorePaths) {
            this.rev = rev != null ? rev : "";
            this.narHash = narHash != null ? narHash : "";
            this.storePath = storePath != null ? storePath : "";
            this.lockedUrl = normalizeFlakeUrl(lockedUrl);
            this.inputStorePaths = inputStorePaths != null
                ? Collections.unmodifiableList(new ArrayList<>(inputStorePaths))
                : Collections.emptyList();
        }
    }

    static final class SourceRev {
        final String rev;
        final String narHash;
        final String storePath;
        final String lockedUrl;
        final long updatedAtMs;

        SourceRev(String rev, String narHash, String storePath, String lockedUrl, long updatedAtMs) {
            this.rev = rev != null ? rev : "";
            this.narHash = narHash != null ? narHash : "";
            this.storePath = storePath != null ? storePath : "";
            this.lockedUrl = normalizeFlakeUrl(lockedUrl);
            this.updatedAtMs = updatedAtMs;
        }

        String shortRev() { return NixStoreLogic.shortRev(rev); }

        boolean isRemoteRefetchable() { return !lockedUrl.isEmpty() && !lockedUrl.startsWith("path:"); }

        String localFlakeRef() {
            if (!isValidStorePath(storePath) || !isValidNarHash(narHash)) return "";
            return "path:" + storePath + "?narHash=" + encodeQueryValue(narHash);
        }
    }

    public static final class SourceState {
        final String sourceId;
        final String rev;
        final String narHash;
        final String storePath;
        final String lockedUrl;
        final long updatedAtMs;
        final List<SourceRev> history;

        SourceState(String sourceId, String rev, String narHash, String storePath, long updatedAtMs) {
            this(sourceId, rev, narHash, storePath, "", updatedAtMs, Collections.emptyList());
        }

        SourceState(String sourceId, String rev, String narHash, String storePath,
                    String lockedUrl, long updatedAtMs, List<SourceRev> history) {
            this.sourceId = sourceId != null ? sourceId : "";
            this.rev = rev != null ? rev : "";
            this.narHash = narHash != null ? narHash : "";
            this.storePath = storePath != null ? storePath : "";
            this.lockedUrl = normalizeFlakeUrl(lockedUrl);
            this.updatedAtMs = updatedAtMs;
            this.history = history != null ? Collections.unmodifiableList(new ArrayList<>(history)) : Collections.emptyList();
        }

        SourceRev toRev() {
            return new SourceRev(rev, narHash, storePath, lockedUrl, updatedAtMs);
        }

        int historyIndexOf(String targetRev) {
            if (targetRev == null || targetRev.isEmpty()) return -1;
            for (int i = 0; i < history.size(); i++) {
                if (targetRev.equals(history.get(i).rev)) return i;
            }
            return -1;
        }

        SourceRev findHistory(String targetRev) {
            int idx = historyIndexOf(targetRev);
            return idx >= 0 ? history.get(idx) : null;
        }

        static SourceState defaultFor(String sourceId) {
            String sid = isValidSourceId(sourceId) ? sourceId : DEFAULT_SOURCE_ID;
            if (DEFAULT_SOURCE_ID.equals(sid)) {
                return new SourceState(sid, DEFAULT_REV, DEFAULT_NAR_HASH, DEFAULT_STORE_PATH, 0L);
            }
            return new SourceState(sid, "", "", "", 0L);
        }

        String shortRev() {
            return NixStoreLogic.shortRev(rev);
        }

        /** Prefer local path+narHash so Nix never queries GitHub or re-hashes the whole nixpkgs tree. */
        String flakeRef(boolean storePathExists) {
            if (!isValidNarHash(narHash)) return "";
            String encHash = encodeQueryValue(narHash);
            if (storePathExists && isValidStorePath(storePath)) {
                return "path:" + storePath + "?narHash=" + encHash;
            }
            if (DEFAULT_SOURCE_ID.equals(sourceId) && DEFAULT_REV.equals(rev) && DEFAULT_NAR_HASH.equals(narHash)) {
                return "github:NixOS/nixpkgs/" + rev + "?narHash=" + encHash;
            }
            return "";
        }
    }

    /** Advances or switches a source state, keeping up to MAX_SOURCE_HISTORY unique prior revisions newest-first. */
    static SourceState pushSourceRev(SourceState cur, SourceRev next) {
        String sid = cur != null ? cur.sourceId : DEFAULT_SOURCE_ID;
        List<SourceRev> hist = new ArrayList<>();
        HashSet<String> seen = new HashSet<>();
        if (next != null && !next.rev.isEmpty()) seen.add(next.rev);
        if (cur != null && !cur.rev.isEmpty() && isValidStorePath(cur.storePath) && seen.add(cur.rev)) {
            hist.add(cur.toRev());
        }
        if (cur != null) {
            for (SourceRev h : cur.history) {
                if (hist.size() >= MAX_SOURCE_HISTORY) break;
                if (h != null && !h.rev.isEmpty() && seen.add(h.rev)) hist.add(h);
            }
        }
        String r = next != null ? next.rev : "";
        String nh = next != null ? next.narHash : "";
        String sp = next != null ? next.storePath : "";
        String lu = next != null ? next.lockedUrl : "";
        long ts = next != null ? next.updatedAtMs : 0L;
        if (cur != null && r.equals(cur.rev)) {
            if (lu.isEmpty()) lu = cur.lockedUrl;
        }
        return new SourceState(sid, r, nh, sp, lu, ts, hist);
    }

    static final class PkgRow {
        final String attr;
        final String pname;
        final String version;
        final boolean unfree;
        final String description;

        PkgRow(String attr, String pname, String version, boolean unfree, String description) {
            this.attr = attr;
            this.pname = pname;
            this.version = version;
            this.unfree = unfree;
            this.description = description;
        }
    }

    static final class SearchResult {
        final List<PkgRow> rows;
        final int totalMatches;

        SearchResult(List<PkgRow> rows, int totalMatches) {
            this.rows = rows;
            this.totalMatches = totalMatches;
        }
    }

    public static final class DryRunPlan {
        public final List<String> toBuild;
        public final List<String> toFetch;
        public final List<String> skippedCaches;
        public final String fetchSummary;
        public final boolean unfreeBlocked;
        public final String error;
        public final boolean usedFallback;
        final int exitCode;
        public final int declaredBuildCount;
        public final boolean truncated;

        public DryRunPlan(List<String> toBuild, List<String> toFetch, List<String> skippedCaches,
                   String fetchSummary, boolean unfreeBlocked, String error, boolean usedFallback) {
            this(toBuild, toFetch, skippedCaches, fetchSummary, unfreeBlocked, error, usedFallback,
                (error != null && !error.isEmpty()) ? 1 : 0, -1, false);
        }

        public DryRunPlan(List<String> toBuild, List<String> toFetch, List<String> skippedCaches,
                   String fetchSummary, boolean unfreeBlocked, String error, boolean usedFallback,
                   int exitCode) {
            this(toBuild, toFetch, skippedCaches, fetchSummary, unfreeBlocked, error, usedFallback,
                exitCode, -1, false);
        }

        public DryRunPlan(List<String> toBuild, List<String> toFetch, List<String> skippedCaches,
                   String fetchSummary, boolean unfreeBlocked, String error, boolean usedFallback,
                   int exitCode, int declaredBuildCount, boolean truncated) {
            this.toBuild = toBuild;
            this.toFetch = toFetch;
            this.skippedCaches = skippedCaches != null ? skippedCaches : Collections.emptyList();
            this.fetchSummary = fetchSummary != null ? fetchSummary : "";
            this.unfreeBlocked = unfreeBlocked;
            this.error = error != null ? error : "";
            this.usedFallback = usedFallback;
            this.exitCode = exitCode;
            this.declaredBuildCount = declaredBuildCount;
            this.truncated = truncated;
        }

        public boolean isCacheHit() {
            return error.isEmpty() && !unfreeBlocked && !truncated && toBuild.isEmpty();
        }

        boolean isOnlyOronixGlueBuilds() {
            return error.isEmpty() && !unfreeBlocked && !truncated
                && NixStoreLogic.isOnlyOronixGlueBuilds(toBuild);
        }

        public boolean isAlreadyInStore() {
            return isCacheHit() && toFetch.isEmpty();
        }
    }

    static final class PrefetchResult {
        final String storePath;
        final String narHash;

        PrefetchResult(String storePath, String narHash) {
            this.storePath = storePath;
            this.narHash = narHash;
        }
    }

    static final class ProfileElem {
        final String key;
        final String attrPath;
        final String url;
        final List<String> storePaths;

        ProfileElem(String key, String attrPath, List<String> storePaths) {
            this(key, attrPath, "", storePaths);
        }

        ProfileElem(String key, String attrPath, String url, List<String> storePaths) {
            this.key = key;
            this.attrPath = attrPath != null ? attrPath : "";
            this.url = url != null ? url.trim() : "";
            this.storePaths = storePaths != null ? storePaths : Collections.emptyList();
        }

        String firstStorePath() {
            return storePaths.isEmpty() ? "" : storePaths.get(0);
        }

        String primaryStorePath() {
            String p = pickPrimaryStorePath(storePaths);
            return !p.isEmpty() ? p : firstStorePath();
        }
    }

    static final class PkgVersion {
        final String sourceId;
        final String attr;
        final String rev;
        final String sourceRef;
        final String lockedUrl;
        final String storePath;
        final String version;
        final boolean unfree;
        final long installedAtMs;

        PkgVersion(String sourceId, String attr, String rev, String sourceRef, String lockedUrl,
                   String storePath, String version, boolean unfree, long installedAtMs) {
            this.sourceId = sourceId != null ? sourceId : "";
            this.attr = attr != null ? attr : "";
            this.rev = rev != null ? rev : "";
            this.sourceRef = sourceRef != null ? sourceRef.trim() : "";
            this.lockedUrl = normalizeFlakeUrl(lockedUrl);
            this.storePath = storePath != null ? storePath.trim() : "";
            this.version = version != null ? version.trim() : "";
            this.unfree = unfree;
            this.installedAtMs = installedAtMs;
        }

        String displayVersion() {
            return !version.isEmpty() ? version : storePathDisplayName(storePath);
        }

        boolean isRemoteRefetchable() {
            return !lockedUrl.isEmpty() && !lockedUrl.startsWith("path:") && isValidAttr(attr);
        }

        /** Returns the /nix/store/... path embedded in an immutable path: sourceRef, or "". */
        String immutableSourceStorePath() {
            return extractImmutableSourceStorePath(sourceRef);
        }
    }

    /** Returns the /nix/store/... path embedded in an immutable path: sourceRef, or "". */
    static String extractImmutableSourceStorePath(String sourceRef) {
        if (sourceRef == null || !sourceRef.startsWith("path:/nix/store/")) return "";
        int q = sourceRef.indexOf('?');
        String sp = q > 5 ? sourceRef.substring(5, q) : sourceRef.substring(5);
        return isValidStorePath(sp) ? sp : "";
    }

    public static final class InstalledPkg {
        final String sourceId;
        public final String attr;
        final String rev;
        final String storePath;
        final List<String> desktopKeys;
        public final String profileKey;
        final String version;
        final String sourceRef;
        final String lockedUrl;
        final boolean unfree;
        final List<PkgVersion> history;
        public final String manifestAttrPath;
        final String manifestUrl;

        public InstalledPkg(String sourceId, String attr, String rev, String storePath,
                     List<String> desktopKeys, String profileKey) {
            this(sourceId, attr, rev, storePath, desktopKeys, profileKey,
                "", "", "", false, Collections.emptyList(), "", "");
        }

        public InstalledPkg(String sourceId, String attr, String rev, String storePath,
                     List<String> desktopKeys, String profileKey, String version,
                     String sourceRef, String lockedUrl, boolean unfree, List<PkgVersion> history) {
            this(sourceId, attr, rev, storePath, desktopKeys, profileKey,
                version, sourceRef, lockedUrl, unfree, history, "", "");
        }

        public InstalledPkg(String sourceId, String attr, String rev, String storePath,
                     List<String> desktopKeys, String profileKey, String version,
                     String sourceRef, String lockedUrl, boolean unfree, List<PkgVersion> history,
                     String manifestAttrPath, String manifestUrl) {
            this.sourceId = sourceId != null ? sourceId : "";
            this.attr = attr != null ? attr : "";
            this.rev = rev != null ? rev : "";
            this.storePath = storePath != null ? storePath : "";
            this.desktopKeys = desktopKeys != null ? desktopKeys : Collections.emptyList();
            this.profileKey = profileKey != null ? profileKey : "";
            this.version = version != null ? version.trim() : "";
            this.sourceRef = sourceRef != null ? sourceRef.trim() : "";
            this.lockedUrl = normalizeFlakeUrl(lockedUrl);
            this.unfree = unfree;
            this.history = history != null ? Collections.unmodifiableList(new ArrayList<>(history)) : Collections.emptyList();
            this.manifestAttrPath = manifestAttrPath != null ? manifestAttrPath.trim() : "";
            this.manifestUrl = manifestUrl != null ? manifestUrl.trim() : "";
        }

        public boolean isManaged() {
            return !sourceId.isEmpty();
        }

        String displayTitle() {
            return !attr.isEmpty() ? attr : profileKey;
        }

        PkgVersion toVersion(long installedAtMs) {
            return new PkgVersion(sourceId, attr, rev, sourceRef, lockedUrl, storePath, version, unfree, installedAtMs);
        }

        /** Returns the /nix/store/... path embedded in an immutable path: sourceRef, or "". */
        String immutableSourceStorePath() {
            return extractImmutableSourceStorePath(sourceRef);
        }
    }

    static List<PkgVersion> pushPkgHistory(InstalledPkg prev, String newStorePath, long replacedAtMs) {
        if (prev == null) return Collections.emptyList();
        List<PkgVersion> out = new ArrayList<>();
        HashSet<String> seen = new HashSet<>();
        if (newStorePath != null && !newStorePath.isEmpty()) seen.add(newStorePath);
        if (!prev.storePath.isEmpty() && seen.add(prev.storePath)) {
            out.add(prev.toVersion(replacedAtMs));
        }
        for (PkgVersion h : prev.history) {
            if (out.size() >= MAX_PKG_HISTORY) break;
            if (h != null && !h.storePath.isEmpty() && seen.add(h.storePath)) out.add(h);
        }
        return out;
    }

    static List<PkgVersion> mergePkgHistory(InstalledPkg pkg, List<PkgVersion> fromProfiles, int limit) {
        List<PkgVersion> out = new ArrayList<>();
        HashSet<String> seen = new HashSet<>();
        if (pkg != null && !pkg.storePath.isEmpty()) seen.add(pkg.storePath);
        int cap = Math.max(1, limit);
        if (pkg != null) {
            for (PkgVersion h : pkg.history) {
                if (out.size() >= cap) return out;
                if (h != null && !h.storePath.isEmpty() && seen.add(h.storePath)) out.add(h);
            }
        }
        if (fromProfiles != null) {
            for (PkgVersion h : fromProfiles) {
                if (out.size() >= cap) return out;
                if (h != null && !h.storePath.isEmpty() && seen.add(h.storePath)) out.add(h);
            }
        }
        return out;
    }

    static boolean shouldSkipRevDiffUpdate(InstalledPkg pkg, SourceSpec spec, SourceState state) {
        if (pkg == null || state == null) return true;
        if (state.rev.isEmpty() || state.rev.equals(pkg.rev)) return true;
        String srcSp = pkg.immutableSourceStorePath();
        if (!srcSp.isEmpty() && !state.storePath.isEmpty() && srcSp.equals(state.storePath)) {
            return true;
        }
        return false;
    }

    static boolean isSameVersion(InstalledPkg pkg, PkgRow row) {
        if (pkg == null || row == null) return false;
        if (!pkg.version.isEmpty()) return pkg.version.equals(row.version);
        if (row.version.isEmpty()) return false;
        return storePathDisplayName(pkg.storePath).endsWith("-" + row.version);
    }

    public static final class UpdateCandidate {
        public final InstalledPkg pkg;
        public final SourceSpec spec;
        public final SourceState state;
        public final PkgRow row;
        public final boolean sameVersion;
        public final boolean isForward;

        public UpdateCandidate(InstalledPkg pkg, SourceSpec spec, SourceState state,
                               PkgRow row, boolean sameVersion, boolean isForward) {
            this.pkg = pkg;
            this.spec = spec;
            this.state = state;
            this.row = row;
            this.sameVersion = sameVersion;
            this.isForward = isForward;
        }
    }

    public static final class UpdateSummary {
        public final List<UpdateCandidate> forwardUpgrades;
        public final List<UpdateCandidate> sameVersionRebuilds;
        public final List<UpdateCandidate> downgrades;

        public UpdateSummary(List<UpdateCandidate> forwardUpgrades,
                             List<UpdateCandidate> sameVersionRebuilds,
                             List<UpdateCandidate> downgrades) {
            this.forwardUpgrades = forwardUpgrades != null
                ? Collections.unmodifiableList(new ArrayList<>(forwardUpgrades)) : Collections.emptyList();
            this.sameVersionRebuilds = sameVersionRebuilds != null
                ? Collections.unmodifiableList(new ArrayList<>(sameVersionRebuilds)) : Collections.emptyList();
            this.downgrades = downgrades != null
                ? Collections.unmodifiableList(new ArrayList<>(downgrades)) : Collections.emptyList();
        }

        public int forwardCount() { return forwardUpgrades.size(); }
        public int rebuildCount() { return sameVersionRebuilds.size(); }
        public int downgradeCount() { return downgrades.size(); }
        public boolean hasAnyForward() { return !forwardUpgrades.isEmpty() || !sameVersionRebuilds.isEmpty(); }
    }

    /**
     * Classifies installed package updates into:
     * - forwardUpgrades: version changed and source moved forward (default Update All target)
     * - sameVersionRebuilds: same version and source moved forward (opt-in rebuilds)
     * - downgrades: source moved backward / switched away (excluded from Update All)
     */
    public static UpdateSummary classifyUpdates(List<UpdateCandidate> candidates) {
        List<UpdateCandidate> forward = new ArrayList<>();
        List<UpdateCandidate> rebuilds = new ArrayList<>();
        List<UpdateCandidate> downgrades = new ArrayList<>();
        if (candidates != null) {
            Set<String> seen = new HashSet<>();
            for (UpdateCandidate c : candidates) {
                if (c == null || c.pkg == null || !c.pkg.isManaged() || c.pkg.attr.isEmpty()
                        || c.spec == null || c.state == null || c.row == null) {
                    continue;
                }
                String key = !c.pkg.profileKey.isEmpty()
                    ? c.pkg.profileKey : (c.pkg.sourceId + "#" + c.pkg.attr);
                if (!seen.add(key)) continue;
                if (!c.isForward) {
                    downgrades.add(c);
                } else if (c.sameVersion) {
                    rebuilds.add(c);
                } else {
                    forward.add(c);
                }
            }
        }
        Comparator<UpdateCandidate> byTitle = Comparator.comparing(
            c -> c.pkg.displayTitle().toLowerCase(Locale.ROOT));
        forward.sort(byTitle);
        rebuilds.sort(byTitle);
        downgrades.sort(byTitle);
        return new UpdateSummary(forward, rebuilds, downgrades);
    }

    /**
     * Parses Nix dry-run download size text such as "0.46 MiB download, 1.52 MiB unpacked" into bytes,
     * returning -1 if empty or unparseable.
     */
    static long parseFetchDownloadBytes(String fetchSummary) {
        if (fetchSummary == null) return -1L;
        String s = fetchSummary.trim();
        if (s.isEmpty()) return -1L;
        int dlIdx = s.toLowerCase(Locale.ROOT).indexOf("download");
        String part = dlIdx > 0 ? s.substring(0, dlIdx).trim() : s;
        String[] toks = part.split("\\s+");
        if (toks.length < 2) return -1L;
        double val;
        try {
            val = Double.parseDouble(toks[0]);
        } catch (NumberFormatException e) {
            return -1L;
        }
        if (Double.isNaN(val) || Double.isInfinite(val) || val < 0.0) return -1L;
        String unit = toks[1].toLowerCase(Locale.ROOT);
        double mult;
        if ("b".equals(unit)) mult = 1.0;
        else if ("kib".equals(unit) || "kb".equals(unit) || "k".equals(unit)) mult = 1024.0;
        else if ("mib".equals(unit) || "mb".equals(unit) || "m".equals(unit)) mult = 1024.0 * 1024.0;
        else if ("gib".equals(unit) || "gb".equals(unit) || "g".equals(unit)) mult = 1024.0 * 1024.0 * 1024.0;
        else if ("tib".equals(unit) || "tb".equals(unit) || "t".equals(unit)) mult = 1024.0 * 1024.0 * 1024.0 * 1024.0;
        else return -1L;
        double bytes = val * mult;
        if (bytes >= (double) Long.MAX_VALUE) return Long.MAX_VALUE;
        return Math.round(bytes);
    }

    static String formatBinaryBytes(long bytes) {
        if (bytes <= 0L) return "0 B";
        if (bytes < 1024L) return bytes + " B";
        double kib = bytes / 1024.0;
        if (kib < 1024.0) return String.format(Locale.US, "%.1f KiB", kib);
        double mib = kib / 1024.0;
        if (mib < 1024.0) return String.format(Locale.US, "%.1f MiB", mib);
        double gib = mib / 1024.0;
        return String.format(Locale.US, "%.2f GiB", gib);
    }

    public static String stripSystemAttrPrefix(String attrPath) {
        if (attrPath == null || attrPath.isEmpty()) return "";
        String rest = null;
        if (attrPath.startsWith("packages.")) rest = attrPath.substring(9);
        else if (attrPath.startsWith("legacyPackages.")) rest = attrPath.substring(15);
        if (rest != null) {
            int dot = rest.indexOf('.');
            if (dot > 0 && rest.substring(0, dot).contains("-") && dot + 1 < rest.length()) {
                return rest.substring(dot + 1);
            }
        }
        return attrPath;
    }

    static String stripSystemAttrPrefix(String attrPath, String system) {
        if (attrPath == null || attrPath.isEmpty()) return "";
        if (system != null && !system.isEmpty()) {
            String p = "packages." + system + ".";
            if (attrPath.startsWith(p)) return attrPath.substring(p.length());
            String l = "legacyPackages." + system + ".";
            if (attrPath.startsWith(l)) return attrPath.substring(l.length());
            return attrPath;
        }
        return stripSystemAttrPrefix(attrPath);
    }

    /* ======================== VALIDATION & FORMATTING ======================== */

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static boolean isValidSourceId(String s) {
        if (s == null || s.isEmpty() || s.length() > 64) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                || (i > 0 && (c == '-' || c == '_' || c == '.'));
            if (!ok) return false;
        }
        return true;
    }

    static boolean isValidRev(String s) {
        if (s == null || s.length() != 40) return false;
        for (int i = 0; i < 40; i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    static String parseGitRevision(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.ROOT);
        return isValidRev(s) ? s : "";
    }

    static boolean isValidNarHash(String s) {
        if (s == null || !s.startsWith("sha256-") || s.length() != 51) return false;
        for (int i = 7; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9') || c == '+' || c == '/' || c == '=';
            if (!ok) return false;
        }
        return true;
    }

    /** Computes Nix's content-addressed recursive store path for a locked flake input's SRI SHA-256 narHash. */
    static String fixedOutputSourceStorePath(String narHash, String name) {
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
                .digest(utf8("source:sha256:" + hex + ":/nix/store:" + effName));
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

    public static boolean isValidStorePath(String s) {
        if (s == null || !s.startsWith("/nix/store/") || s.length() <= 44 || s.length() > 512) return false;
        if (s.charAt(43) != '-') return false;
        for (int i = 11; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c == 0x7f || c == '/') return false;
        }
        return true;
    }

    public static boolean isValidAttr(String s) {
        if (s == null || s.isEmpty() || s.length() > 256) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c == 0x7f || c == '#' || c == '^') return false;
        }
        return true;
    }

    static String shortRev(String rev) {
        if (rev == null || rev.isEmpty()) return I18n.t(S.nix_rev_unpinned);
        return rev.length() > 8 ? rev.substring(0, 8) : rev;
    }

    static String encodeQueryValue(String s) {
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

    static String sanitizeSourceId(String raw) {
        if (raw == null) return "";
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lower.length() && sb.length() < 48; i++) {
            char c = lower.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                || (sb.length() > 0 && (c == '-' || c == '_' || c == '.'))) {
                sb.append(c);
            } else if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '-') {
                sb.append('-');
            }
        }
        while (sb.length() > 0 && sb.charAt(sb.length() - 1) == '-') sb.setLength(sb.length() - 1);
        return sb.toString();
    }

    static String sanitizeRevTag(String rev) {
        if (rev == null || rev.isEmpty()) return "latest";
        String s = rev.length() > 8 ? rev.substring(0, 8) : rev;
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.') {
                sb.append(c);
            }
        }
        return sb.length() > 0 ? sb.toString() : "latest";
    }

    static String indexFileName(String sourceId, String rev, String system) {
        String sid = isValidSourceId(sourceId) ? sourceId : DEFAULT_SOURCE_ID;
        return "index-" + sid + "-" + sanitizeRevTag(rev) + "-" + system + ".tsv";
    }

    static String indexFilePrefix(String sourceId) {
        String sid = isValidSourceId(sourceId) ? sourceId : DEFAULT_SOURCE_ID;
        return "index-" + sid + "-";
    }

    static String storePathDisplayName(String path) {
        if (path == null) return "";
        String s = path.startsWith("/nix/store/") ? path.substring(11) : path;
        if (s.length() > 33 && s.charAt(32) == '-') s = s.substring(33);
        return s;
    }

    static String drvDisplayName(String drvPath) {
        String s = storePathDisplayName(drvPath);
        return s.endsWith(".drv") ? s.substring(0, s.length() - 4) : s;
    }

    static String stripAnsi(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String s = raw.replaceAll("\u001b\\][^\u0007\u001b]*(?:\u0007|\u001b\\\\)", "");
        s = s.replaceAll("\u001b\\[[0-9;?]*[A-Za-z]", "");
        return s.replace("\r", "");
    }

    static String sanitizeTsv(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder sb = null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\t' || c == '\n' || c == '\r' || c == '\0') {
                if (sb == null) {
                    sb = new StringBuilder(s.length());
                    sb.append(s, 0, i);
                }
                sb.append(' ');
            } else if (sb != null) {
                sb.append(c);
            }
        }
        return (sb != null ? sb.toString() : s).trim();
    }

    /* ======================== STREAMING PACKAGES.JSON TRIMMER ======================== */

    /**
     * Streams nixpkgs's ~400 MB packages.json directly into a compact TSV (attr, pname, version, unfree, description)
     * using constant memory.
     */
    static int trimPackagesJson(InputStream in, OutputStream out, String targetSystem,
                                IntConsumer onProgress) throws IOException {
        return trimPackagesJson(in, out, targetSystem, "", false, onProgress);
    }

    /**
     * Streams nixpkgs's packages.json ({"packages":{...}}), NUR's flat packages.json ({"nur.repos...":{...}}),
     * or `nix search --json` output ({"packages.<sys>.<attr>":{...}}) into a compact TSV using constant memory.
     */
    static int trimPackagesJson(InputStream in, OutputStream out, String targetSystem,
                                String attrStripPrefix, boolean allowFlatRoot,
                                IntConsumer onProgress) throws IOException {
        if (targetSystem == null || targetSystem.isEmpty()) throw new IOException("missing targetSystem");
        byte[] targetBytes = utf8(targetSystem);
        TargetPlatform target = TargetPlatform.forSystem(targetSystem);
        String strip = attrStripPrefix != null ? attrStripPrefix : "";
        String pkgSysPrefix = "packages." + targetSystem + ".";
        String legSysPrefix = "legacyPackages." + targetSystem + ".";
        JsonStream js = new JsonStream(in);
        BufferedOutputStream bos = new BufferedOutputStream(out, 65536);
        byte[] nl = { '\n' };
        /* Stage packages.<sys> / legacyPackages.<sys> rows so packages wins over legacyPackages (matching `nix build flake#attr`),
         * while keeping nixpkgs (~400 MB) and unprefixed flat JSON streaming with zero buffering. */
        LinkedHashMap<String, String> staged = null;
        HashSet<String> stagedFromPkg = null;

        js.expect('{');
        boolean foundPackages = false;
        int written = 0;
        int seen = 0;
        while (!js.tryConsume('}')) {
            if (js.readStringBytes() < 0) throw new EOFException("unexpected EOF in root");
            boolean isPkgs = js.bufEquals(K_PACKAGES);
            String rootKey = isPkgs ? null : (allowFlatRoot ? js.bufString() : null);
            js.expect(':');
            if (isPkgs && js.peekNonWs() == '{') {
                foundPackages = true;
                js.expect('{');
                while (!js.tryConsume('}')) {
                    if (js.readStringBytes() < 0) throw new EOFException("unexpected EOF in packages");
                    String rawKey = js.bufString();
                    boolean fromPkg = allowFlatRoot && rawKey.startsWith(pkgSysPrefix);
                    boolean fromLeg = allowFlatRoot && !fromPkg && rawKey.startsWith(legSysPrefix);
                    String attr = normalizeIndexAttr(rawKey, pkgSysPrefix, legSysPrefix, strip);
                    js.expect(':');
                    if (attr == null || (fromLeg && stagedFromPkg != null && stagedFromPkg.contains(attr))) {
                        js.skipValue(0);
                    } else if (fromPkg || fromLeg) {
                        if (staged == null) { staged = new LinkedHashMap<>(); stagedFromPkg = new HashSet<>(); }
                        String line = parsePackageLine(js, attr, targetBytes, target);
                        if (fromPkg) {
                            stagedFromPkg.add(attr);
                            if (line != null) staged.put(attr, line);
                            else staged.remove(attr);
                        } else if (line != null) {
                            staged.putIfAbsent(attr, line);
                        }
                    } else {
                        String line = parsePackageLine(js, attr, targetBytes, target);
                        if (line != null) { bos.write(utf8(line)); bos.write(nl); written++; }
                    }
                    seen++;
                    if (onProgress != null && (seen & 0x3fff) == 0) {
                        onProgress.accept(written + (staged != null ? staged.size() : 0));
                    }
                    if (!js.tryConsume(',')) {
                        js.expect('}');
                        break;
                    }
                }
            } else if (allowFlatRoot && js.peekNonWs() == '{') {
                boolean fromPkg = rootKey != null && rootKey.startsWith(pkgSysPrefix);
                boolean fromLeg = !fromPkg && rootKey != null && rootKey.startsWith(legSysPrefix);
                String attr = normalizeIndexAttr(rootKey, pkgSysPrefix, legSysPrefix, strip);
                if (attr == null || (fromLeg && stagedFromPkg != null && stagedFromPkg.contains(attr))) {
                    js.skipValue(0);
                } else if (fromPkg || fromLeg) {
                    if (staged == null) { staged = new LinkedHashMap<>(); stagedFromPkg = new HashSet<>(); }
                    String line = parsePackageLine(js, attr, targetBytes, target);
                    if (fromPkg) {
                        stagedFromPkg.add(attr);
                        if (line != null) staged.put(attr, line);
                        else staged.remove(attr);
                    } else if (line != null) {
                        staged.putIfAbsent(attr, line);
                    }
                } else {
                    String line = parsePackageLine(js, attr, targetBytes, target);
                    if (line != null) { bos.write(utf8(line)); bos.write(nl); written++; }
                }
                seen++;
                if (onProgress != null && (seen & 0x3fff) == 0) {
                    onProgress.accept(written + (staged != null ? staged.size() : 0));
                }
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
        if (!foundPackages && !allowFlatRoot) throw new IOException(I18n.t(S.nix_err_packages_missing));
        if (staged != null) {
            for (String line : staged.values()) {
                bos.write(utf8(line));
                bos.write(nl);
                written++;
            }
        }
        bos.flush();
        if (onProgress != null) onProgress.accept(written);
        return written;
    }

    private static String normalizeIndexAttr(String raw, String pkgSysPrefix, String legSysPrefix, String strip) {
        if (raw == null || raw.isEmpty()) return null;
        String s = raw;
        if (s.startsWith(pkgSysPrefix)) s = s.substring(pkgSysPrefix.length());
        else if (s.startsWith(legSysPrefix)) s = s.substring(legSysPrefix.length());
        else if (s.startsWith("packages.") || s.startsWith("legacyPackages.")) {
            int d1 = s.indexOf('.');
            int d2 = s.indexOf('.', d1 + 1);
            if (d2 > d1 + 1 && s.substring(d1 + 1, d2).contains("-")) return null;
        }
        if (!strip.isEmpty() && s.startsWith(strip)) s = s.substring(strip.length());
        return s.isEmpty() ? null : s;
    }

    private static String parsePackageLine(JsonStream js, String attr, byte[] targetBytes,
                                           TargetPlatform target) throws IOException {
        if (js.peekNonWs() != '{') {
            js.skipValue(0);
            return null;
        }
        js.expect('{');
        String pname = "";
        String version = "";
        String desc = "";
        boolean unfree = false;
        boolean broken = false;
        boolean hasPlatforms = false;
        boolean platformMatch = false;

        while (!js.tryConsume('}')) {
            js.readStringBytes();
            boolean isPname = js.bufEquals(K_PNAME);
            boolean isVersion = !isPname && js.bufEquals(K_VERSION);
            boolean isTopDesc = !isPname && !isVersion && js.bufEquals(K_DESC);
            boolean isMeta = !isPname && !isVersion && !isTopDesc && js.bufEquals(K_META);
            js.expect(':');
            if (isPname && js.peekNonWs() == '"') {
                js.readStringBytes();
                pname = js.bufString();
            } else if (isVersion && js.peekNonWs() == '"') {
                js.readStringBytes();
                version = js.bufString();
            } else if (isTopDesc && js.peekNonWs() == '"') {
                js.readStringBytes();
                if (desc.isEmpty()) desc = js.bufString();
            } else if (isMeta && js.peekNonWs() == '{') {
                js.expect('{');
                while (!js.tryConsume('}')) {
                    js.readStringBytes();
                    boolean isDesc = js.bufEquals(K_DESC);
                    boolean isUnfree = !isDesc && js.bufEquals(K_UNFREE);
                    boolean isBroken = !isDesc && !isUnfree && js.bufEquals(K_BROKEN);
                    boolean isPlat = !isDesc && !isUnfree && !isBroken && js.bufEquals(K_PLATFORMS);
                    js.expect(':');
                    if (isDesc && js.peekNonWs() == '"') {
                        js.readStringBytes();
                        desc = js.bufString();
                    } else if (isUnfree) {
                        unfree = js.readBooleanOrSkip();
                    } else if (isBroken) {
                        broken = js.readBooleanOrSkip();
                    } else if (isPlat && js.peekNonWs() == '[') {
                        hasPlatforms = true;
                        platformMatch = readPlatformsMatch(js, targetBytes, target);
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
        /* Do not filter on meta.available/unsupported: Hydra evaluates packages.json on x86_64-linux only. */
        if (broken || (hasPlatforms && !platformMatch) || !isValidAttr(attr)) return null;
        String cleanAttr = sanitizeTsv(attr);
        if (cleanAttr.isEmpty()) return null;
        String cleanPname = sanitizeTsv(pname);
        if (cleanPname.isEmpty()) cleanPname = cleanAttr;
        return cleanAttr + '\t' + cleanPname + '\t' + sanitizeTsv(version) + '\t'
            + (unfree ? '1' : '0') + '\t' + sanitizeTsv(desc);
    }

    private static final class TargetPlatform {
        final String cpuName, cpuFamily, kernelName, execFormat, abiName;
        final int cpuBits;

        private TargetPlatform(String cpuName, String cpuFamily, int cpuBits,
                               String kernelName, String execFormat, String abiName) {
            this.cpuName = cpuName;
            this.cpuFamily = cpuFamily;
            this.cpuBits = cpuBits;
            this.kernelName = kernelName;
            this.execFormat = execFormat;
            this.abiName = abiName;
        }

        static TargetPlatform forSystem(String system) {
            if ("aarch64-linux".equals(system)) return new TargetPlatform("aarch64", "arm", 64, "linux", "elf", "gnu");
            if ("x86_64-linux".equals(system)) return new TargetPlatform("x86_64", "x86", 64, "linux", "elf", "gnu");
            int dash = system.indexOf('-');
            String cpu = dash > 0 ? system.substring(0, dash) : system;
            String kernel = dash > 0 ? system.substring(dash + 1) : "";
            return new TargetPlatform(cpu, "", 0, kernel, "", "");
        }
    }

    private static boolean readPlatformsMatch(JsonStream js, byte[] targetBytes,
                                              TargetPlatform target) throws IOException {
        js.expect('[');
        boolean matched = false;
        while (!js.tryConsume(']')) {
            int c = js.peekNonWs();
            if (!matched && c == '"') {
                js.readStringBytes();
                if (js.bufEquals(targetBytes)) matched = true;
            } else if (!matched && c == '{') {
                if (matchPlatformObject(js, target)) matched = true;
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) {
                js.expect(']');
                break;
            }
        }
        return matched;
    }

    /* Matches Nix lib.systems.inspect attrset patterns; every present constraint must match. */
    private static boolean matchPlatformObject(JsonStream js, TargetPlatform t) throws IOException {
        js.expect('{');
        boolean ok = true;
        while (!js.tryConsume('}')) {
            String key = js.readString();
            js.expect(':');
            if ("cpu".equals(key) && js.peekNonWs() == '{') {
                if (!matchCpu(js, t)) ok = false;
            } else if ("kernel".equals(key) && js.peekNonWs() == '{') {
                if (!matchKernel(js, t)) ok = false;
            } else if ("abi".equals(key) && js.peekNonWs() == '{') {
                if (!matchAbi(js, t)) ok = false;
            } else {
                ok = false;
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
        return ok;
    }

    private static boolean matchCpu(JsonStream js, TargetPlatform t) throws IOException {
        js.expect('{');
        boolean ok = true;
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("name".equals(k) && js.peekNonWs() == '"') {
                if (!t.cpuName.equals(js.readString())) ok = false;
            } else if ("family".equals(k) && js.peekNonWs() == '"') {
                if (t.cpuFamily.isEmpty() || !t.cpuFamily.equals(js.readString())) ok = false;
            } else if ("bits".equals(k) && js.peekNonWs() >= '0' && js.peekNonWs() <= '9') {
                if (t.cpuBits == 0 || js.readLongOrSkip() != t.cpuBits) ok = false;
            } else {
                ok = false;
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
        return ok;
    }

    private static boolean matchKernel(JsonStream js, TargetPlatform t) throws IOException {
        js.expect('{');
        boolean ok = true;
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("name".equals(k) && js.peekNonWs() == '"') {
                if (!t.kernelName.equals(js.readString())) ok = false;
            } else if ("execFormat".equals(k) && js.peekNonWs() == '{') {
                if (!matchSingleName(js, t.execFormat)) ok = false;
            } else if ("families".equals(k) && js.peekNonWs() == '{') {
                js.expect('{');
                if (!js.tryConsume('}')) {
                    ok = false;
                    while (true) {
                        js.readString();
                        js.expect(':');
                        js.skipValue(0);
                        if (!js.tryConsume(',')) { js.expect('}'); break; }
                    }
                }
            } else {
                ok = false;
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
        return ok;
    }

    private static boolean matchAbi(JsonStream js, TargetPlatform t) throws IOException {
        return matchSingleName(js, t.abiName);
    }

    private static boolean matchSingleName(JsonStream js, String expected) throws IOException {
        js.expect('{');
        boolean ok = true;
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("name".equals(k) && js.peekNonWs() == '"') {
                if (expected.isEmpty() || !expected.equals(js.readString())) ok = false;
            } else {
                ok = false;
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
        return ok;
    }

    /* ======================== TSV INDEX SEARCH ======================== */

    static PkgRow parseTsvLine(String line) {
        if (line == null || line.isEmpty()) return null;
        int t1 = line.indexOf('\t');
        if (t1 <= 0) return null;
        int t2 = line.indexOf('\t', t1 + 1);
        if (t2 < 0) return null;
        int t3 = line.indexOf('\t', t2 + 1);
        if (t3 < 0) return null;
        int t4 = line.indexOf('\t', t3 + 1);
        if (t4 < 0) return null;
        String attr = line.substring(0, t1);
        String pname = line.substring(t1 + 1, t2);
        String version = line.substring(t2 + 1, t3);
        boolean unfree = (t4 - t3 == 2 && line.charAt(t3 + 1) == '1');
        String desc = line.substring(t4 + 1);
        return new PkgRow(attr, pname, version, unfree, desc);
    }

    static int countLines(InputStream in) throws IOException {
        byte[] buf = new byte[65536];
        int count = 0;
        int n;
        while ((n = in.read(buf)) > 0) {
            for (int i = 0; i < n; i++) if (buf[i] == '\n') count++;
        }
        return count;
    }

    static Map<String, PkgRow> lookupAttrsInIndex(InputStream in, java.util.Set<String> attrs) throws IOException {
        Map<String, PkgRow> out = new HashMap<>();
        if (in == null || attrs == null || attrs.isEmpty()) return out;
        BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8), 65536);
        String line;
        while ((line = br.readLine()) != null) {
            int t1 = line.indexOf('\t');
            if (t1 <= 0) continue;
            String attr = line.substring(0, t1);
            if (!attrs.contains(attr)) continue;
            PkgRow row = parseTsvLine(line);
            if (row != null) {
                out.put(attr, row);
                if (out.size() >= attrs.size()) break;
            }
        }
        return out;
    }

    static SearchResult searchIndex(InputStream in, String rawQuery, int limit) throws IOException {
        int cap = Math.max(1, limit);
        String q = rawQuery != null ? rawQuery.trim().toLowerCase(Locale.ROOT) : "";
        if (q.isEmpty()) return new SearchResult(Collections.emptyList(), 0);
        String[] tokens = q.split("\\s+");
        String first = tokens[0];
        @SuppressWarnings("unchecked")
        List<PkgRow>[] tiers = new List[]{
            new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>()
        };
        int total = 0;

        BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8), 65536);
        String line;
        while ((line = br.readLine()) != null) {
            if (!containsIgnoreCase(line, first)) continue;
            PkgRow row = parseTsvLine(line);
            if (row == null) continue;
            int tier = matchTier(row, q, tokens);
            if (tier < 0) continue;
            total++;
            if (tiers[tier].size() < cap) tiers[tier].add(row);
        }

        List<PkgRow> out = new ArrayList<>(Math.min(cap, total));
        for (int t = 0; t < tiers.length && out.size() < cap; t++) {
            for (PkgRow r : tiers[t]) {
                out.add(r);
                if (out.size() >= cap) break;
            }
        }
        return new SearchResult(out, total);
    }

    private static int matchTier(PkgRow row, String q, String[] tokens) {
        String a = row.attr.toLowerCase(Locale.ROOT);
        String p = row.pname.toLowerCase(Locale.ROOT);
        if (a.equals(q)) return 0;
        if (p.equals(q)) return 1;
        if (a.startsWith(q) || p.startsWith(q)) return 2;
        boolean allInName = true;
        for (String tok : tokens) {
            if (!a.contains(tok) && !p.contains(tok)) {
                allInName = false;
                break;
            }
        }
        if (allInName) return 3;
        String d = row.description.toLowerCase(Locale.ROOT);
        for (String tok : tokens) {
            if (!a.contains(tok) && !p.contains(tok) && !d.contains(tok)) return -1;
        }
        return 4;
    }

    private static boolean containsIgnoreCase(String hay, String lowerNeedle) {
        int nlen = lowerNeedle.length();
        int max = hay.length() - nlen;
        if (nlen == 0) return true;
        if (max < 0) return false;
        char c0 = lowerNeedle.charAt(0);
        for (int i = 0; i <= max; i++) {
            if (toLowerFast(hay.charAt(i)) != c0) continue;
            int j = 1;
            while (j < nlen && toLowerFast(hay.charAt(i + j)) == lowerNeedle.charAt(j)) j++;
            if (j == nlen) return true;
        }
        return false;
    }

    private static char toLowerFast(char c) {
        if (c >= 'A' && c <= 'Z') return (char) (c + 32);
        return c < 128 ? c : Character.toLowerCase(c);
    }

    /* ======================== COMMAND BUILDERS & OUTPUT PARSERS ======================== */

    static String buildPrefetchTarballCmd(String guestTarPath, String name) {
        return "set -eu\n"
            + NIX_ENV_PREFIX + "\n"
            + "nix store prefetch-file --unpack --json --name " + GuestConfigLogic.shQuote(name)
            + " " + GuestConfigLogic.shQuote("file://" + guestTarPath) + "\n";
    }

    static String buildFlakeMetadataCmd(String flakeUrl) {
        if (flakeUrl == null || flakeUrl.isEmpty()) throw new IllegalArgumentException("empty flakeUrl");
        /* --refresh bypasses Nix's default 1-hour tarball-ttl so updated remote commits appear immediately. */
        return "set -eu\n"
            + NIX_ENV_PREFIX + "\n"
            + "nix flake metadata --refresh --json --no-write-lock-file --option flake-registry '' "
            + GuestConfigLogic.shQuote(flakeUrl) + "\n";
    }

    static String buildOfflineFlakeMetadataCmd(String flakeUrl) {
        if (flakeUrl == null || flakeUrl.isEmpty()) throw new IllegalArgumentException("empty flakeUrl");
        return "set -eu\n"
            + NIX_ENV_PREFIX + "\n"
            + "nix flake metadata --offline --json --no-write-lock-file --option flake-registry '' "
            + GuestConfigLogic.shQuote(flakeUrl) + "\n";
    }

    static String buildFlakeSearchCmd(String flakeRef, String guestOutPath) {
        if (flakeRef == null || flakeRef.isEmpty()) throw new IllegalArgumentException("empty flakeRef");
        if (guestOutPath == null || guestOutPath.isEmpty()) throw new IllegalArgumentException("empty guestOutPath");
        return "set -eu\n"
            + NIX_ENV_PREFIX + "\n"
            + "NIXPKGS_ALLOW_UNFREE=1 nix search --json --no-write-lock-file --option flake-registry '' "
            + GuestConfigLogic.shQuote(flakeRef) + " '^' > " + GuestConfigLogic.shQuote(guestOutPath) + "\n";
    }

    /** Opportunistically substitutes locked flake inputs before `nix search` (whose readOnlyMode disables substitution). */
    static String buildPrefetchStorePathsCmd(List<String> storePaths, String substitutersOrNull) {
        if (storePaths == null || storePaths.isEmpty()) return "";
        StringBuilder paths = new StringBuilder();
        for (String p : storePaths) {
            if (!isValidStorePath(p)) continue;
            paths.append(' ').append(GuestConfigLogic.shQuote(p));
        }
        if (paths.length() == 0) return "";
        StringBuilder sb = new StringBuilder();
        sb.append(NIX_ENV_PREFIX).append('\n');
        sb.append("nix-store -r --ignore-unknown --option max-jobs 0 --option fallback true"
            + " --option connect-timeout 3 --option download-attempts 1");
        if (substitutersOrNull != null && !substitutersOrNull.isEmpty()) {
            sb.append(" --option substituters ").append(GuestConfigLogic.shQuote(substitutersOrNull))
                .append(" --option extra-substituters ''");
        }
        sb.append(paths).append(" >/dev/null || true\n");
        return sb.toString();
    }

    static String buildDryRunCmd(String flakeRef, String attr, String substitutersOrNull, boolean allowUnfree) {
        if (flakeRef == null || flakeRef.isEmpty()) throw new IllegalArgumentException("empty flakeRef");
        if (!isValidAttr(attr)) throw new IllegalArgumentException("invalid attr: " + attr);
        boolean primaryOnlyStage = substitutersOrNull != null && !substitutersOrNull.isEmpty();
        StringBuilder sb = new StringBuilder();
        sb.append(NIX_ENV_PREFIX).append('\n');
        if (allowUnfree) sb.append("NIXPKGS_ALLOW_UNFREE=1 ");
        /* fallback=true on --dry-run skips unreachable caches (e.g. cache.nixos.org without proxy) instead of aborting.
         * always-allow-substitutes=true fetches cached symlinkJoin/wrapQtAppsHook wrappers (e.g. prismlauncher, krita)
         * instead of flagging them as local builds and pulling hundreds of build-time -dev dependencies.
         * Stage 1 (primary mirror) stays snappy (5s / 1 attempt); Stage 2 (fallback chain incl. cache.nixos.org) uses 8s / 2 attempts. */
        sb.append("nix build --dry-run --no-link --option flake-registry ''"
            + " --option always-allow-substitutes true"
            + " --option fallback true --option connect-timeout ")
            .append(primaryOnlyStage ? "5 --option download-attempts 1" : "8 --option download-attempts 2");
        if (allowUnfree) sb.append(" --impure");
        if (primaryOnlyStage) {
            sb.append(" --option substituters ").append(GuestConfigLogic.shQuote(substitutersOrNull))
                .append(" --option extra-substituters ''");
        }
        sb.append(' ').append(GuestConfigLogic.shQuote(flakeRef + "#" + attr)).append('\n');
        return sb.toString();
    }

    /**
     * Returns true when a Stage-1 (primary-only) dry-run error is fatal (e.g. SIGKILL/signal) or a deterministic
     * Nix evaluation/attribute/platform/broken error that cannot be resolved by trying fallback substituters.
     * Transient HTTP/network/missing-narinfo/missing-nar errors return false so Stage 2 fallback runs.
     */
    static boolean isFatalOrEvalProbeError(DryRunPlan plan) {
        if (plan == null || plan.error.isEmpty()) return false;
        if (plan.exitCode > 128) return true;
        String lower = plan.error.toLowerCase(Locale.ROOT);
        return lower.contains("does not provide attribute")
            || (lower.contains("attribute ") && lower.contains("missing"))
            || lower.contains("is marked as broken")
            || lower.contains("is not available on the requested hostplatform")
            || lower.contains("is marked as insecure")
            || lower.contains("because it has an unfree license")
            || lower.contains("refusing to evaluate")
            || lower.contains("infinite recursion encountered")
            || lower.contains("syntax error")
            || (lower.contains("assertion ") && lower.contains("failed"))
            || lower.contains("cannot coerce ")
            || lower.contains("undefined variable")
            || lower.contains("has been removed")
            || lower.contains("does not contain a 'flake.nix'");
    }

    /**
     * Builds/fetches first (so a failed fetch never drops the old version), then installs the flake target
     * offline so multi-output packages (e.g. out + man) stay grouped in a single manifest element.
     */
    static String buildInstallCmd(String safeId, String flakeRef, String attr,
                                  boolean allowLocalBuild, boolean allowUnfree,
                                  String substitutersOrNull, boolean allowFallback,
                                  String replaceProfileKey, String existingStorePath) {
        return buildInstallCmd(safeId, flakeRef, attr, allowLocalBuild, false, null,
            allowUnfree, substitutersOrNull, allowFallback, replaceProfileKey, existingStorePath);
    }

    /**
     * Two-phase-capable install builder:
     * - When {@code allowLocalBuild && localGlueOffline}, pre-realizes upstream {@code preFetchPaths}
     *   with {@code --max-jobs 0} (aborting immediately on cache miss or network error) and then builds
     *   the verified local glue derivation with {@code --max-jobs 1 --offline}.
     * - NEVER combines {@code --max-jobs 1} with {@code --option fallback true}.
     */
    static String buildInstallCmd(String safeId, String flakeRef, String attr,
                                  boolean allowLocalBuild, boolean localGlueOffline,
                                  List<String> preFetchPaths, boolean allowUnfree,
                                  String substitutersOrNull, boolean allowFallback,
                                  String replaceProfileKey, String existingStorePath) {
        if (flakeRef == null || flakeRef.isEmpty()) throw new IllegalArgumentException("empty flakeRef");
        if (!isValidAttr(attr)) throw new IllegalArgumentException("invalid attr: " + attr);
        String profile = MirrorLogic.nixInstanceProfilePath(safeId);
        String target = GuestConfigLogic.shQuote(flakeRef + "#" + attr);
        boolean twoPhaseOffline = allowLocalBuild && localGlueOffline;
        StringBuilder sb = new StringBuilder();
        sb.append("set -eu\n");
        sb.append(NIX_ENV_PREFIX).append('\n');
        sb.append("PROF=").append(GuestConfigLogic.shQuote(profile)).append('\n');
        sb.append("mkdir -p \"$(dirname \"$PROF\")\"\n");
        if (twoPhaseOffline) {
            if (preFetchPaths != null && !preFetchPaths.isEmpty()) {
                StringBuilder fetchArgs = new StringBuilder();
                for (String p : preFetchPaths) {
                    if (isValidStorePath(p) && !p.endsWith(".drv")) {
                        fetchArgs.append(' ').append(GuestConfigLogic.shQuote(p));
                    }
                }
                if (fetchArgs.length() > 0) {
                    /* Always preserve nix.conf priority-ordered fallback substituters during install (never strip them). */
                    sb.append("nix-store -r --option max-jobs 0 --option always-allow-substitutes true");
                    if (allowFallback) {
                        sb.append(" --option fallback true --option connect-timeout 8 --option download-attempts 2");
                    }
                    sb.append(fetchArgs).append(" >/dev/null\n");
                }
            }
            sb.append("OUT=$(");
            if (allowUnfree) sb.append("NIXPKGS_ALLOW_UNFREE=1 ");
            sb.append("nix build --max-jobs 1 --offline --no-link --print-out-paths --option flake-registry ''");
            if (allowUnfree) sb.append(" --impure");
            sb.append(' ').append(target).append(")\n");
        } else {
            sb.append("OUT=$(");
            if (allowUnfree) sb.append("NIXPKGS_ALLOW_UNFREE=1 ");
            sb.append("nix build --max-jobs ").append(allowLocalBuild ? '1' : '0')
                .append(" --no-link --print-out-paths --option flake-registry ''"
                    + " --option always-allow-substitutes true");
            if (allowUnfree) sb.append(" --impure");
            if (allowFallback && !allowLocalBuild) {
                /* NEVER combine --max-jobs 1 with --option fallback true; strictly bounded by --max-jobs 0. */
                sb.append(" --option fallback true --option connect-timeout 8 --option download-attempts 2");
            }
            /* Never override --option substituters / --option extra-substituters here: rely on nix.conf's
             * priority ordering (primary -> backup domestic -> cache.nixos.org + extra caches) so a missing
             * .nar.xz payload on the primary mirror falls back cleanly instead of failing the install. */
            sb.append(' ').append(target).append(")\n");
        }
        sb.append("set -- $OUT\n");
        sb.append("[ \"$#\" -ge 1 ] || { echo \"nix build returned no valid store path\" >&2; exit 1; }\n");
        sb.append("PRIMARY=\"$1\"\n");
        sb.append("for p in \"$@\"; do case \"$p\" in *-man|*-doc|*-dev|*-info|*-debug) ;; *) PRIMARY=\"$p\"; break ;; esac; done\n");
        StringBuilder inst = new StringBuilder();
        if (allowUnfree) inst.append("NIXPKGS_ALLOW_UNFREE=1 ");
        inst.append("nix profile install --max-jobs 0 --offline --option flake-registry ''");
        if (allowUnfree) inst.append(" --impure");
        inst.append(" --profile \"$PROF\" ").append(target);
        if (replaceProfileKey != null && !replaceProfileKey.isEmpty() && isValidStorePath(existingStorePath)) {
            sb.append("if [ \"$PRIMARY\" != ").append(GuestConfigLogic.shQuote(existingStorePath)).append(" ]; then\n");
            sb.append("  nix profile remove --profile \"$PROF\" ").append(GuestConfigLogic.shQuote(replaceProfileKey)).append(" || true\n");
            sb.append("  ").append(inst).append('\n');
            sb.append("fi\n");
        } else {
            sb.append(inst).append('\n');
        }
        sb.append("for p in \"$@\"; do printf '").append(STORE_PATH_MARKER).append("%s\\n' \"$p\"; done\n");
        return sb.toString();
    }

    static String buildRestoreFlakeCmd(String safeId, String flakeRef, String attr,
                                       boolean allowUnfree, String replaceProfileKey) {
        if (flakeRef == null || flakeRef.isEmpty()) throw new IllegalArgumentException("empty flakeRef");
        if (!isValidAttr(attr)) throw new IllegalArgumentException("invalid attr: " + attr);
        String profile = MirrorLogic.nixInstanceProfilePath(safeId);
        String target = GuestConfigLogic.shQuote(flakeRef + "#" + attr);
        String env = allowUnfree ? "NIXPKGS_ALLOW_UNFREE=1 " : "";
        String imp = allowUnfree ? " --impure" : "";
        StringBuilder sb = new StringBuilder();
        sb.append("set -eu\n").append(NIX_ENV_PREFIX).append('\n');
        sb.append("PROF=").append(GuestConfigLogic.shQuote(profile)).append('\n');
        sb.append("mkdir -p \"$(dirname \"$PROF\")\"\n");
        sb.append("OUT=$(").append(env).append("nix build --max-jobs 0 --offline --no-link --print-out-paths"
            + " --option flake-registry ''").append(imp).append(' ').append(target).append(")\n");
        sb.append("set -- $OUT\n");
        sb.append("[ \"$#\" -ge 1 ] || { echo \"nix build returned no valid store path\" >&2; exit 1; }\n");
        if (replaceProfileKey != null && !replaceProfileKey.isEmpty()) {
            sb.append("nix profile remove --profile \"$PROF\" ").append(GuestConfigLogic.shQuote(replaceProfileKey)).append(" || true\n");
        }
        sb.append(env).append("nix profile install --max-jobs 0 --offline --option flake-registry ''")
            .append(imp).append(" --profile \"$PROF\" ").append(target).append('\n');
        sb.append("for p in \"$@\"; do printf '").append(STORE_PATH_MARKER).append("%s\\n' \"$p\"; done\n");
        return sb.toString();
    }

    static String buildInstallStorePathCmd(String safeId, String storePath, String replaceProfileKey) {
        if (!isValidStorePath(storePath)) throw new IllegalArgumentException("invalid storePath");
        String profile = MirrorLogic.nixInstanceProfilePath(safeId);
        StringBuilder sb = new StringBuilder();
        sb.append("set -eu\n").append(NIX_ENV_PREFIX).append('\n');
        sb.append("PROF=").append(GuestConfigLogic.shQuote(profile)).append('\n');
        sb.append("mkdir -p \"$(dirname \"$PROF\")\"\n");
        if (replaceProfileKey != null && !replaceProfileKey.isEmpty()) {
            sb.append("nix profile remove --profile \"$PROF\" ").append(GuestConfigLogic.shQuote(replaceProfileKey)).append(" || true\n");
        }
        sb.append("nix profile install --max-jobs 0 --offline --option flake-registry '' --profile \"$PROF\" ")
            .append(GuestConfigLogic.shQuote(storePath)).append('\n');
        sb.append("printf '").append(STORE_PATH_MARKER).append("%s\\n' ").append(GuestConfigLogic.shQuote(storePath)).append('\n');
        return sb.toString();
    }

    static String buildRemoveCmd(String safeId, String profileKey) {
        if (profileKey == null || profileKey.isEmpty() || profileKey.indexOf('\n') >= 0 || profileKey.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("invalid profileKey");
        }
        String profile = MirrorLogic.nixInstanceProfilePath(safeId);
        return "set -eu\n"
            + NIX_ENV_PREFIX + "\n"
            + "nix profile remove --profile " + GuestConfigLogic.shQuote(profile)
            + " " + GuestConfigLogic.shQuote(profileKey) + "\n";
    }

    private static int parsePositiveCount(String raw) {
        if (raw == null || raw.isEmpty() || raw.length() > 9) return -1;
        int val = 0;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c < '0' || c > '9') return -1;
            val = val * 10 + (c - '0');
        }
        return val > 0 ? val : -1;
    }

    static DryRunPlan parseDryRun(int exitCode, String rawOutput, boolean usedFallback) {
        String clean = stripAnsi(rawOutput);
        List<String> toBuild = new ArrayList<>();
        List<String> toFetch = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        String fetchSummary = "";
        int mode = 0; /* 0 = none, 1 = build, 2 = fetch */
        int declaredBuildCount = -1;
        boolean buildHeaderMalformed = false;
        String lastError = "";
        final String disablePrefix = "disabling binary cache '";
        final String buildManySuffix = " derivations will be built:";

        for (String line : clean.split("\n", -1)) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                mode = 0;
                continue;
            }
            if (trimmed.startsWith(disablePrefix)) {
                int end = trimmed.indexOf('\'', disablePrefix.length());
                if (end > disablePrefix.length()) {
                    String host = trimmed.substring(disablePrefix.length(), end)
                        .replaceFirst("^https?://", "");
                    int q = host.indexOf('?');
                    if (q >= 0) host = host.substring(0, q);
                    if (!host.isEmpty() && !skipped.contains(host)) skipped.add(host);
                }
                mode = 0;
                continue;
            }
            if (trimmed.equals("this derivation will be built:")) {
                if (declaredBuildCount < 0) declaredBuildCount = 1;
                else if (declaredBuildCount < Integer.MAX_VALUE) declaredBuildCount++;
                else buildHeaderMalformed = true;
                mode = 1;
                continue;
            }
            if (trimmed.startsWith("these ") && trimmed.endsWith(buildManySuffix)) {
                int n = parsePositiveCount(trimmed.substring(6, trimmed.length() - buildManySuffix.length()).trim());
                if (n > 0 && (declaredBuildCount < 0 || declaredBuildCount <= Integer.MAX_VALUE - n)) {
                    declaredBuildCount = (declaredBuildCount < 0 ? 0 : declaredBuildCount) + n;
                } else {
                    buildHeaderMalformed = true;
                }
                mode = 1;
                continue;
            }
            if ((trimmed.startsWith("this path will be fetched")
                    || (trimmed.startsWith("these ") && trimmed.contains(" paths will be fetched")))
                    && trimmed.endsWith(":")) {
                mode = 2;
                int lp = trimmed.indexOf('(');
                int rp = trimmed.lastIndexOf(')');
                if (lp >= 0 && rp > lp) fetchSummary = trimmed.substring(lp + 1, rp).trim();
                continue;
            }
            if (mode != 0 && (line.startsWith("  ") || line.startsWith("\t")) && trimmed.startsWith("/nix/store/")) {
                if (mode == 1) toBuild.add(trimmed);
                else toFetch.add(trimmed);
                continue;
            }
            mode = 0;
            if (trimmed.startsWith("error:")) {
                String msg = trimmed.substring(6).trim();
                if (!msg.isEmpty()) lastError = msg;
            }
        }

        if (exitCode != 0) {
            boolean unfree = clean.contains("because it has an unfree license");
            if (unfree) {
                return new DryRunPlan(Collections.emptyList(), Collections.emptyList(), skipped, "", true, "", usedFallback, exitCode);
            }
            String err;
            if (exitCode == 137) {
                err = extractError(exitCode, rawOutput);
            } else {
                err = !lastError.isEmpty() ? lastError : tailNonEmpty(clean, 300);
                if (err.isEmpty()) err = I18n.t(S.nix_err_exit_code, exitCode);
            }
            return new DryRunPlan(Collections.emptyList(), Collections.emptyList(), skipped, "", false, err, usedFallback, exitCode);
        }
        boolean truncated = buildHeaderMalformed || (declaredBuildCount >= 0 && toBuild.size() != declaredBuildCount);
        return new DryRunPlan(toBuild, toFetch, skipped, fetchSummary, false, "", usedFallback, exitCode,
            declaredBuildCount, truncated);
    }

    static List<String> extractStorePathMarkers(String rawOutput) {
        String clean = stripAnsi(rawOutput);
        List<String> out = new ArrayList<>();
        for (String line : clean.split("\n", -1)) {
            String t = line.trim();
            if (t.startsWith(STORE_PATH_MARKER)) {
                String cand = t.substring(STORE_PATH_MARKER.length()).trim();
                if (isValidStorePath(cand) && !out.contains(cand)) out.add(cand);
            }
        }
        return out;
    }

    static String pickPrimaryStorePath(List<String> paths) {
        if (paths == null || paths.isEmpty()) return "";
        for (String p : paths) {
            if (!isValidStorePath(p)) continue;
            if (!p.endsWith("-man") && !p.endsWith("-doc") && !p.endsWith("-dev")
                    && !p.endsWith("-info") && !p.endsWith("-debug")) {
                return p;
            }
        }
        for (String p : paths) {
            if (isValidStorePath(p)) return p;
        }
        return "";
    }

    static String extractStorePathMarker(String rawOutput) {
        return pickPrimaryStorePath(extractStorePathMarkers(rawOutput));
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

    /** Extracts hash and storePath from nix store prefetch-file --json (ignoring stderr warning lines). */
    static PrefetchResult parsePrefetchJson(String rawOutput) throws IOException {
        String clean = stripAnsi(rawOutput);
        String[] lines = clean.split("\n", -1);
        for (int i = lines.length - 1; i >= 0; i--) {
            String t = lines[i].trim();
            if (!t.startsWith("{") || !t.endsWith("}")) continue;
            try {
                JsonStream js = new JsonStream(new ByteArrayInputStream(utf8(t)));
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

    /** Parses nix flake metadata --json (ignoring stderr warning lines before the JSON object). */
    static FlakeMeta parseFlakeMetadataJson(String rawOutput) throws IOException {
        String clean = stripAnsi(rawOutput);
        int start = clean.startsWith("{") ? 0 : clean.indexOf("\n{");
        if (start >= 0 && clean.charAt(start) == '\n') start++;
        int end = clean.lastIndexOf('}');
        if (start < 0 || end <= start) {
            throw new IOException(I18n.t(S.nix_err_parse_flake_meta, tailNonEmpty(clean, 200)));
        }
        String sub = clean.substring(start, end + 1);
        JsonStream js = new JsonStream(new ByteArrayInputStream(utf8(sub)));
        js.expect('{');
        String path = "", rev = "", lockedRev = "", narHash = "", lockedUrl = "";
        long lastModified = 0L;
        List<String> inputStorePaths = Collections.emptyList();
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("path".equals(k) && js.peekNonWs() == '"') path = js.readString();
            else if ("revision".equals(k) && js.peekNonWs() == '"') rev = js.readString();
            else if ("url".equals(k) && js.peekNonWs() == '"') lockedUrl = js.readString();
            else if ("locked".equals(k) && js.peekNonWs() == '{') {
                js.expect('{');
                while (!js.tryConsume('}')) {
                    String lk = js.readString();
                    js.expect(':');
                    if ("rev".equals(lk) && js.peekNonWs() == '"') lockedRev = js.readString();
                    else if ("narHash".equals(lk) && js.peekNonWs() == '"') narHash = js.readString();
                    else if ("lastModified".equals(lk)) lastModified = js.readLongOrSkip();
                    else js.skipValue(0);
                    if (!js.tryConsume(',')) { js.expect('}'); break; }
                }
            } else if ("locks".equals(k) && js.peekNonWs() == '{') {
                inputStorePaths = parseLockInputStorePaths(js);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
        String finalRev = !rev.isEmpty() ? rev : (!lockedRev.isEmpty() ? lockedRev
            : (lastModified > 0 ? ("lm" + lastModified) : "local"));
        return new FlakeMeta(finalRev, isValidNarHash(narHash) ? narHash : "",
            isValidStorePath(path) ? path : "", lockedUrl, inputStorePaths);
    }

    static List<String> parseFlakeLockInputStorePaths(String json) {
        if (json == null || json.trim().isEmpty()) return Collections.emptyList();
        try {
            return parseLockInputStorePaths(new JsonStream(new ByteArrayInputStream(utf8(json))));
        } catch (IOException e) {
            return Collections.emptyList();
        }
    }

    private static List<String> parseLockInputStorePaths(JsonStream js) throws IOException {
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

    static List<SourceSpec> parseCustomSourcesJson(String json) {
        List<SourceSpec> out = new ArrayList<>();
        if (json == null || json.trim().isEmpty()) return out;
        try {
            JsonStream js = new JsonStream(new ByteArrayInputStream(utf8(json)));
            js.expect('[');
            while (!js.tryConsume(']')) {
                if (js.peekNonWs() == '{') {
                    js.expect('{');
                    String id = "", name = "", flakeUrl = "", indexUrl = "", strip = "", cacheId = "";
                    while (!js.tryConsume('}')) {
                        String k = js.readString();
                        js.expect(':');
                        if ("id".equals(k) && js.peekNonWs() == '"') id = js.readString();
                        else if ("name".equals(k) && js.peekNonWs() == '"') name = js.readString();
                        else if ("flakeUrl".equals(k) && js.peekNonWs() == '"') flakeUrl = js.readString();
                        else if ("indexUrl".equals(k) && js.peekNonWs() == '"') indexUrl = js.readString();
                        else if ("attrStripPrefix".equals(k) && js.peekNonWs() == '"') strip = js.readString();
                        else if ("cacheId".equals(k) && js.peekNonWs() == '"') cacheId = js.readString();
                        else js.skipValue(0);
                        if (!js.tryConsume(',')) { js.expect('}'); break; }
                    }
                    if (isValidSourceId(id) && !isBuiltinSourceId(id)) {
                        SourceSpec sp = new SourceSpec(id, name, SOURCE_TYPE_FLAKE, flakeUrl, indexUrl, strip, cacheId, false);
                        if (!sp.flakeUrl.isEmpty()) out.add(sp);
                    }
                } else {
                    js.skipValue(0);
                }
                if (!js.tryConsume(',')) { js.expect(']'); break; }
            }
        } catch (IOException ignored) {}
        return out;
    }

    static String serializeCustomSourcesJson(List<SourceSpec> list) {
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        if (list != null) {
            for (SourceSpec s : list) {
                if (s == null || s.builtin || !isValidSourceId(s.id) || s.flakeUrl.isEmpty()) continue;
                if (!first) sb.append(',');
                first = false;
                sb.append("{\"id\":").append(jsonStr(s.id))
                    .append(",\"name\":").append(jsonStr(s.name))
                    .append(",\"flakeUrl\":").append(jsonStr(s.flakeUrl));
                if (!s.indexUrl.isEmpty()) sb.append(",\"indexUrl\":").append(jsonStr(s.indexUrl));
                if (!s.attrStripPrefix.isEmpty()) sb.append(",\"attrStripPrefix\":").append(jsonStr(s.attrStripPrefix));
                if (!s.cacheId.isEmpty()) sb.append(",\"cacheId\":").append(jsonStr(s.cacheId));
                sb.append('}');
            }
        }
        return sb.append(']').toString();
    }

    /* ======================== JSON STATE (SOURCES / MANIFEST / INSTALLED) ======================== */

    static Map<String, SourceState> parseSourcesJson(String json) {
        Map<String, SourceState> out = new LinkedHashMap<>();
        if (json == null || json.trim().isEmpty()) return out;
        try {
            JsonStream js = new JsonStream(new ByteArrayInputStream(utf8(json)));
            js.expect('{');
            while (!js.tryConsume('}')) {
                String sid = js.readString();
                js.expect(':');
                if (js.peekNonWs() == '{' && isValidSourceId(sid)) {
                    js.expect('{');
                    String rev = "", hash = "", sp = "", lockedUrl = "";
                    long ts = 0L;
                    List<SourceRev> hist = new ArrayList<>();
                    while (!js.tryConsume('}')) {
                        String k = js.readString();
                        js.expect(':');
                        if ("rev".equals(k) && js.peekNonWs() == '"') rev = js.readString();
                        else if ("narHash".equals(k) && js.peekNonWs() == '"') hash = js.readString();
                        else if ("storePath".equals(k) && js.peekNonWs() == '"') sp = js.readString();
                        else if ("lockedUrl".equals(k) && js.peekNonWs() == '"') lockedUrl = js.readString();
                        else if ("updatedAtMs".equals(k)) ts = js.readLongOrSkip();
                        else if ("history".equals(k) && js.peekNonWs() == '[') {
                            js.expect('[');
                            while (!js.tryConsume(']')) {
                                if (js.peekNonWs() == '{') {
                                    SourceRev hr = readSourceRev(js);
                                    if (hr != null && hist.size() < MAX_SOURCE_HISTORY) hist.add(hr);
                                } else js.skipValue(0);
                                if (!js.tryConsume(',')) { js.expect(']'); break; }
                            }
                        } else js.skipValue(0);
                        if (!js.tryConsume(',')) { js.expect('}'); break; }
                    }
                    out.put(sid, new SourceState(sid, rev, hash, sp, lockedUrl, ts, hist));
                } else {
                    js.skipValue(0);
                }
                if (!js.tryConsume(',')) { js.expect('}'); break; }
            }
        } catch (IOException ignored) {}
        return out;
    }

    static String serializeSourcesJson(Map<String, SourceState> map) {
        StringBuilder sb = new StringBuilder("{\n");
        boolean first = true;
        if (map != null) {
            for (SourceState s : map.values()) {
                if (!isValidSourceId(s.sourceId)) continue;
                if (!first) sb.append(",\n");
                first = false;
                sb.append("  ").append(jsonStr(s.sourceId)).append(": {");
                appendSourceRevFields(sb, s.toRev());
                if (!s.history.isEmpty()) {
                    sb.append(",\"history\":[");
                    for (int i = 0; i < s.history.size(); i++) {
                        if (i > 0) sb.append(',');
                        sb.append('{');
                        appendSourceRevFields(sb, s.history.get(i));
                        sb.append('}');
                    }
                    sb.append(']');
                }
                sb.append('}');
            }
        }
        sb.append("\n}\n");
        return sb.toString();
    }

    private static SourceRev readSourceRev(JsonStream js) throws IOException {
        js.expect('{');
        String rev = "", hash = "", sp = "", lockedUrl = "";
        long ts = 0L;
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("rev".equals(k) && js.peekNonWs() == '"') rev = js.readString();
            else if ("narHash".equals(k) && js.peekNonWs() == '"') hash = js.readString();
            else if ("storePath".equals(k) && js.peekNonWs() == '"') sp = js.readString();
            else if ("lockedUrl".equals(k) && js.peekNonWs() == '"') lockedUrl = js.readString();
            else if ("updatedAtMs".equals(k)) ts = js.readLongOrSkip();
            else js.skipValue(0);
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
        return !rev.isEmpty() ? new SourceRev(rev, hash, sp, lockedUrl, ts) : null;
    }

    private static void appendSourceRevFields(StringBuilder sb, SourceRev r) {
        sb.append("\"rev\":").append(jsonStr(r.rev))
            .append(",\"narHash\":").append(jsonStr(r.narHash))
            .append(",\"storePath\":").append(jsonStr(r.storePath));
        if (!r.lockedUrl.isEmpty()) sb.append(",\"lockedUrl\":").append(jsonStr(r.lockedUrl));
        sb.append(",\"updatedAtMs\":").append(r.updatedAtMs);
    }

    /** Parses Nix 2.23 profile manifest.json (version 3) elements map without spawning nix. */
    static Map<String, ProfileElem> parseManifestJson(String json) {
        Map<String, ProfileElem> out = new LinkedHashMap<>();
        if (json == null || json.trim().isEmpty()) return out;
        try {
            JsonStream js = new JsonStream(new ByteArrayInputStream(utf8(json)));
            js.expect('{');
            while (!js.tryConsume('}')) {
                String k = js.readString();
                js.expect(':');
                if ("elements".equals(k) && js.peekNonWs() == '{') {
                    js.expect('{');
                    while (!js.tryConsume('}')) {
                        String ek = js.readString();
                        js.expect(':');
                        if (js.peekNonWs() == '{') {
                            js.expect('{');
                            String attrPath = "", url = "", origUrl = "";
                            List<String> sps = new ArrayList<>();
                            boolean active = true;
                            while (!js.tryConsume('}')) {
                                String fk = js.readString();
                                js.expect(':');
                                if ("attrPath".equals(fk) && js.peekNonWs() == '"') attrPath = js.readString();
                                else if ("url".equals(fk) && js.peekNonWs() == '"') url = js.readString();
                                else if ("originalUrl".equals(fk) && js.peekNonWs() == '"') origUrl = js.readString();
                                else if ("active".equals(fk)) active = js.readBooleanOrSkip();
                                else if ("storePaths".equals(fk) && js.peekNonWs() == '[') {
                                    js.expect('[');
                                    while (!js.tryConsume(']')) {
                                        if (js.peekNonWs() == '"') sps.add(js.readString());
                                        else js.skipValue(0);
                                        if (!js.tryConsume(',')) { js.expect(']'); break; }
                                    }
                                } else js.skipValue(0);
                                if (!js.tryConsume(',')) { js.expect('}'); break; }
                            }
                            if (url.isEmpty()) url = origUrl;
                            if (active && !ek.isEmpty()) out.put(ek, new ProfileElem(ek, attrPath, url, sps));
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

    static List<InstalledPkg> parseInstalledJson(String json) {
        List<InstalledPkg> out = new ArrayList<>();
        if (json == null || json.trim().isEmpty()) return out;
        try {
            JsonStream js = new JsonStream(new ByteArrayInputStream(utf8(json)));
            js.expect('[');
            while (!js.tryConsume(']')) {
                if (js.peekNonWs() == '{') {
                    js.expect('{');
                    String sid = "", attr = "", rev = "", sp = "", pk = "", ver = "", sref = "", lurl = "";
                    boolean unfree = false;
                    List<String> dks = new ArrayList<>();
                    List<PkgVersion> hist = new ArrayList<>();
                    while (!js.tryConsume('}')) {
                        String k = js.readString();
                        js.expect(':');
                        if ("sourceId".equals(k) && js.peekNonWs() == '"') sid = js.readString();
                        else if ("attr".equals(k) && js.peekNonWs() == '"') attr = js.readString();
                        else if ("rev".equals(k) && js.peekNonWs() == '"') rev = js.readString();
                        else if ("storePath".equals(k) && js.peekNonWs() == '"') sp = js.readString();
                        else if ("profileKey".equals(k) && js.peekNonWs() == '"') pk = js.readString();
                        else if ("version".equals(k) && js.peekNonWs() == '"') ver = js.readString();
                        else if ("sourceRef".equals(k) && js.peekNonWs() == '"') sref = js.readString();
                        else if ("lockedUrl".equals(k) && js.peekNonWs() == '"') lurl = js.readString();
                        else if ("unfree".equals(k)) unfree = js.readBooleanOrSkip();
                        else if ("desktopKeys".equals(k) && js.peekNonWs() == '[') {
                            js.expect('[');
                            while (!js.tryConsume(']')) {
                                if (js.peekNonWs() == '"') dks.add(js.readString());
                                else js.skipValue(0);
                                if (!js.tryConsume(',')) { js.expect(']'); break; }
                            }
                        } else if ("history".equals(k) && js.peekNonWs() == '[') {
                            js.expect('[');
                            while (!js.tryConsume(']')) {
                                if (js.peekNonWs() == '{') {
                                    PkgVersion pv = readPkgVersion(js);
                                    if (pv != null && hist.size() < MAX_PKG_HISTORY) hist.add(pv);
                                } else js.skipValue(0);
                                if (!js.tryConsume(',')) { js.expect(']'); break; }
                            }
                        } else js.skipValue(0);
                        if (!js.tryConsume(',')) { js.expect('}'); break; }
                    }
                    if (!attr.isEmpty() || !sp.isEmpty() || !pk.isEmpty()) {
                        out.add(new InstalledPkg(sid, attr, rev, sp, dks, pk, ver, sref, lurl, unfree, hist));
                    }
                } else {
                    js.skipValue(0);
                }
                if (!js.tryConsume(',')) { js.expect(']'); break; }
            }
        } catch (IOException ignored) {}
        return out;
    }

    static String serializeInstalledJson(List<InstalledPkg> list) {
        StringBuilder sb = new StringBuilder("[\n");
        boolean first = true;
        if (list != null) {
            for (InstalledPkg p : list) {
                if (!first) sb.append(",\n");
                first = false;
                sb.append("  {\"sourceId\":").append(jsonStr(p.sourceId))
                    .append(",\"attr\":").append(jsonStr(p.attr))
                    .append(",\"rev\":").append(jsonStr(p.rev))
                    .append(",\"storePath\":").append(jsonStr(p.storePath))
                    .append(",\"profileKey\":").append(jsonStr(p.profileKey));
                if (!p.version.isEmpty()) sb.append(",\"version\":").append(jsonStr(p.version));
                if (!p.sourceRef.isEmpty()) sb.append(",\"sourceRef\":").append(jsonStr(p.sourceRef));
                if (!p.lockedUrl.isEmpty()) sb.append(",\"lockedUrl\":").append(jsonStr(p.lockedUrl));
                if (p.unfree) sb.append(",\"unfree\":true");
                sb.append(",\"desktopKeys\":[");
                for (int i = 0; i < p.desktopKeys.size(); i++) {
                    if (i > 0) sb.append(',');
                    sb.append(jsonStr(p.desktopKeys.get(i)));
                }
                sb.append(']');
                if (!p.history.isEmpty()) {
                    sb.append(",\"history\":[");
                    for (int i = 0; i < p.history.size(); i++) {
                        if (i > 0) sb.append(',');
                        PkgVersion h = p.history.get(i);
                        sb.append("{\"sourceId\":").append(jsonStr(h.sourceId))
                            .append(",\"attr\":").append(jsonStr(h.attr))
                            .append(",\"rev\":").append(jsonStr(h.rev))
                            .append(",\"storePath\":").append(jsonStr(h.storePath));
                        if (!h.version.isEmpty()) sb.append(",\"version\":").append(jsonStr(h.version));
                        if (!h.sourceRef.isEmpty()) sb.append(",\"sourceRef\":").append(jsonStr(h.sourceRef));
                        if (!h.lockedUrl.isEmpty()) sb.append(",\"lockedUrl\":").append(jsonStr(h.lockedUrl));
                        if (h.unfree) sb.append(",\"unfree\":true");
                        if (h.installedAtMs > 0) sb.append(",\"installedAtMs\":").append(h.installedAtMs);
                        sb.append('}');
                    }
                    sb.append(']');
                }
                sb.append('}');
            }
        }
        sb.append("\n]\n");
        return sb.toString();
    }

    private static PkgVersion readPkgVersion(JsonStream js) throws IOException {
        js.expect('{');
        String sid = "", attr = "", rev = "", sref = "", lurl = "", sp = "", ver = "";
        boolean unfree = false;
        long ts = 0L;
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("sourceId".equals(k) && js.peekNonWs() == '"') sid = js.readString();
            else if ("attr".equals(k) && js.peekNonWs() == '"') attr = js.readString();
            else if ("rev".equals(k) && js.peekNonWs() == '"') rev = js.readString();
            else if ("sourceRef".equals(k) && js.peekNonWs() == '"') sref = js.readString();
            else if ("lockedUrl".equals(k) && js.peekNonWs() == '"') lurl = js.readString();
            else if ("storePath".equals(k) && js.peekNonWs() == '"') sp = js.readString();
            else if ("version".equals(k) && js.peekNonWs() == '"') ver = js.readString();
            else if ("unfree".equals(k)) unfree = js.readBooleanOrSkip();
            else if ("installedAtMs".equals(k)) ts = js.readLongOrSkip();
            else js.skipValue(0);
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
        return !sp.isEmpty() ? new PkgVersion(sid, attr, rev, sref, lurl, sp, ver, unfree, ts) : null;
    }

    /** Reconciles installed.json against the live profile manifest so CLI additions/removals stay accurate. */
    static List<InstalledPkg> mergeInstalled(List<InstalledPkg> saved, Map<String, ProfileElem> manifest) {
        Map<String, ProfileElem> live = manifest != null ? manifest : Collections.emptyMap();
        Map<String, String> byStorePath = new HashMap<>();
        for (ProfileElem e : live.values()) {
            for (String sp : e.storePaths) byStorePath.putIfAbsent(sp, e.key);
        }
        List<InstalledPkg> out = new ArrayList<>();
        Map<String, Boolean> claimed = new HashMap<>();
        if (saved != null) {
            for (InstalledPkg p : saved) {
                String liveKey = null;
                if (!p.profileKey.isEmpty() && live.containsKey(p.profileKey)) liveKey = p.profileKey;
                else if (!p.storePath.isEmpty()) liveKey = byStorePath.get(p.storePath);
                if (liveKey == null || claimed.containsKey(liveKey)) continue;
                claimed.put(liveKey, Boolean.TRUE);
                ProfileElem le = live.get(liveKey);
                String sp = (le != null && !le.storePaths.contains(p.storePath) && !le.primaryStorePath().isEmpty())
                    ? le.primaryStorePath() : p.storePath;
                String mAttr = le != null ? stripSystemAttrPrefix(le.attrPath) : "";
                String mUrl = le != null ? le.url : "";
                out.add(new InstalledPkg(p.sourceId, p.attr, p.rev, sp, p.desktopKeys, liveKey,
                    p.version, p.sourceRef, p.lockedUrl, p.unfree, p.history, mAttr, mUrl));
            }
        }
        for (ProfileElem e : live.values()) {
            if (claimed.containsKey(e.key)) continue;
            String mAttr = stripSystemAttrPrefix(e.attrPath);
            String displayAttr = !mAttr.isEmpty() ? mAttr : e.key;
            out.add(new InstalledPkg("", displayAttr, "", e.primaryStorePath(), Collections.emptyList(), e.key,
                "", "", "", false, Collections.emptyList(), mAttr, e.url));
        }
        out.sort(Comparator.comparing((InstalledPkg p) -> !p.isManaged())
            .thenComparing(p -> p.displayTitle().toLowerCase(Locale.ROOT)));
        return out;
    }

    static String jsonStr(String s) {
        if (s == null) return "\"\"";
        StringBuilder sb = new StringBuilder(s.length() + 4);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"') sb.append("\\\"");
            else if (c == '\\') sb.append("\\\\");
            else if (c == '\n') sb.append("\\n");
            else if (c == '\r') sb.append("\\r");
            else if (c == '\t') sb.append("\\t");
            else if (c < 0x20) sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
            else sb.append(c);
        }
        sb.append('"');
        return sb.toString();
    }

    /* ======================== MINIMAL BYTE-BUFFERED JSON STREAM ======================== */

    public static final class JsonStream {
        private final InputStream in;
        private final byte[] io = new byte[65536];
        private int pos, len;
        private byte[] str = new byte[4096];
        private int strLen;

        public JsonStream(InputStream in) {
            this.in = in;
        }

        private int nextByte() throws IOException {
            if (pos >= len) {
                len = in.read(io, 0, io.length);
                pos = 0;
                if (len <= 0) {
                    len = 0;
                    return -1;
                }
            }
            return io[pos++] & 0xff;
        }

        public int peekNonWs() throws IOException {
            while (true) {
                while (pos < len) {
                    int b = io[pos] & 0xff;
                    if (b > ' ' || (b != ' ' && b != '\n' && b != '\r' && b != '\t')) return b;
                    pos++;
                }
                len = in.read(io, 0, io.length);
                pos = 0;
                if (len <= 0) {
                    len = 0;
                    return -1;
                }
            }
        }

        public boolean tryConsume(char expected) throws IOException {
            if (peekNonWs() == expected) {
                pos++;
                return true;
            }
            return false;
        }

        public void expect(char expected) throws IOException {
            int b = peekNonWs();
            if (b != expected) {
                throw new IOException("expected '" + expected + "' got " + (b < 0 ? "EOF" : ("'" + (char) b + "'")));
            }
            pos++;
        }

        private void appendByte(int b) {
            if (strLen >= str.length) str = Arrays.copyOf(str, str.length * 2);
            str[strLen++] = (byte) b;
        }

        private void appendUtf8CodePoint(int cp) {
            if (cp < 0x80) {
                appendByte(cp);
            } else if (cp < 0x800) {
                appendByte(0xc0 | (cp >> 6));
                appendByte(0x80 | (cp & 0x3f));
            } else if (cp < 0x10000) {
                appendByte(0xe0 | (cp >> 12));
                appendByte(0x80 | ((cp >> 6) & 0x3f));
                appendByte(0x80 | (cp & 0x3f));
            } else {
                appendByte(0xf0 | (cp >> 18));
                appendByte(0x80 | ((cp >> 12) & 0x3f));
                appendByte(0x80 | ((cp >> 6) & 0x3f));
                appendByte(0x80 | (cp & 0x3f));
            }
        }

        private int readHex4() throws IOException {
            int v = 0;
            for (int i = 0; i < 4; i++) {
                int c = nextByte();
                if (c < 0) throw new EOFException("truncated \\u escape");
                int d = (c >= '0' && c <= '9') ? (c - '0')
                    : (c >= 'a' && c <= 'f') ? (c - 'a' + 10)
                    : (c >= 'A' && c <= 'F') ? (c - 'A' + 10) : -1;
                if (d < 0) throw new IOException("invalid hex in \\u escape");
                v = (v << 4) | d;
            }
            return v;
        }

        int readStringBytes() throws IOException {
            expect('"');
            strLen = 0;
            while (true) {
                int start = pos;
                while (pos < len) {
                    int b = io[pos] & 0xff;
                    if (b == '"' || b == '\\') break;
                    pos++;
                }
                int chunk = pos - start;
                if (chunk > 0) {
                    if (strLen + chunk > str.length) {
                        int cap = str.length;
                        while (cap < strLen + chunk) cap *= 2;
                        str = Arrays.copyOf(str, cap);
                    }
                    System.arraycopy(io, start, str, strLen, chunk);
                    strLen += chunk;
                }
                if (pos >= len) {
                    if (nextByte() < 0) throw new EOFException("unterminated string");
                    pos--;
                    continue;
                }
                int b = io[pos++] & 0xff;
                if (b == '"') return strLen;
                int esc = nextByte();
                if (esc < 0) throw new EOFException("unterminated escape");
                switch (esc) {
                    case '"': case '\\': case '/': appendByte(esc); break;
                    case 'b': appendByte('\b'); break;
                    case 'f': appendByte('\f'); break;
                    case 'n': appendByte('\n'); break;
                    case 'r': appendByte('\r'); break;
                    case 't': appendByte('\t'); break;
                    case 'u': {
                        int u1 = readHex4();
                        if (u1 >= 0xd800 && u1 <= 0xdbff) {
                            if (nextByte() == '\\' && nextByte() == 'u') {
                                int u2 = readHex4();
                                if (u2 >= 0xdc00 && u2 <= 0xdfff) {
                                    appendUtf8CodePoint(0x10000 + ((u1 - 0xd800) << 10) + (u2 - 0xdc00));
                                } else {
                                    appendUtf8CodePoint(0xfffd);
                                }
                            } else {
                                throw new IOException("invalid surrogate pair");
                            }
                        } else {
                            appendUtf8CodePoint(u1);
                        }
                        break;
                    }
                    default: throw new IOException("invalid escape \\" + (char) esc);
                }
            }
        }

        public String readString() throws IOException {
            readStringBytes();
            return bufString();
        }

        boolean bufEquals(byte[] expected) {
            if (strLen != expected.length) return false;
            for (int i = 0; i < strLen; i++) if (str[i] != expected[i]) return false;
            return true;
        }

        String bufString() {
            return strLen == 0 ? "" : new String(str, 0, strLen, StandardCharsets.UTF_8);
        }

        public boolean readBooleanOrSkip() throws IOException {
            int b = peekNonWs();
            if (b == 't') {
                expectLiteral("true");
                return true;
            }
            if (b == 'f') {
                expectLiteral("false");
                return false;
            }
            skipValue(0);
            return false;
        }

        public long readLongOrSkip() throws IOException {
            int b = peekNonWs();
            if ((b >= '0' && b <= '9') || b == '-') {
                StringBuilder sb = new StringBuilder(20);
                while (true) {
                    int c = peekNonWsRaw();
                    if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') {
                        sb.append((char) c);
                        pos++;
                    } else break;
                }
                try { return Long.parseLong(sb.toString()); } catch (NumberFormatException e) { return 0L; }
            }
            skipValue(0);
            return 0L;
        }

        private int peekNonWsRaw() throws IOException {
            if (pos >= len) {
                len = in.read(io, 0, io.length);
                pos = 0;
                if (len <= 0) { len = 0; return -1; }
            }
            return io[pos] & 0xff;
        }

        private void expectLiteral(String lit) throws IOException {
            for (int i = 0; i < lit.length(); i++) {
                if (nextByte() != lit.charAt(i)) throw new IOException("expected " + lit);
            }
        }

        private void skipString() throws IOException {
            pos++; /* consume opening quote */
            while (true) {
                while (pos < len) {
                    int b = io[pos++] & 0xff;
                    if (b == '"') return;
                    if (b == '\\') {
                        if (nextByte() < 0) throw new EOFException("unterminated escape");
                    }
                }
                if (nextByte() < 0) throw new EOFException("unterminated string");
                pos--;
            }
        }

        public void skipValue(int depth) throws IOException {
            if (depth > JSON_MAX_DEPTH) throw new IOException("JSON nesting too deep");
            int b = peekNonWs();
            if (b < 0) throw new EOFException("unexpected EOF");
            if (b == '"') {
                skipString();
            } else if (b == '{') {
                pos++;
                while (!tryConsume('}')) {
                    if (peekNonWs() != '"') throw new IOException("expected object key");
                    skipString();
                    expect(':');
                    skipValue(depth + 1);
                    if (!tryConsume(',')) { expect('}'); break; }
                }
            } else if (b == '[') {
                pos++;
                while (!tryConsume(']')) {
                    skipValue(depth + 1);
                    if (!tryConsume(',')) { expect(']'); break; }
                }
            } else if (b == 't') {
                expectLiteral("true");
            } else if (b == 'f') {
                expectLiteral("false");
            } else if (b == 'n') {
                expectLiteral("null");
            } else if (b == '-' || (b >= '0' && b <= '9')) {
                while (true) {
                    int c = peekNonWsRaw();
                    if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') {
                        pos++;
                    } else break;
                }
            } else {
                throw new IOException("unexpected JSON byte: " + (char) b);
            }
        }
    }
}
