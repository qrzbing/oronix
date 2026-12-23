package today.honkai.oronix;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Pure Java declarative install-template model, JSON codec, URL resolver, and safe archive reader (no Android deps). */
final class TemplateLogic {
    static final int SCHEMA_VERSION = 1;
    static final String BUILTIN_ID_MINIMAL = BuiltinTemplates.ID_MINIMAL;
    static final String BUILTIN_ID_KDE_DESKTOP = BuiltinTemplates.ID_KDE_DESKTOP;
    static final String BUILTIN_ID_GPU_BENCHMARK = BuiltinTemplates.ID_GPU_BENCHMARK;
    static final String BUILTIN_ID_CREATIVE_SUITE = BuiltinTemplates.ID_CREATIVE_SUITE;
    static final String BUILTIN_ID_DEV_WORKSPACE = BuiltinTemplates.ID_DEV_WORKSPACE;
    static final String BUILTIN_ID_LOCAL_VULKAN_AI = BuiltinTemplates.ID_LOCAL_VULKAN_AI;
    static final String BUILTIN_ID_WPS_OFFICE = BuiltinTemplates.ID_WPS_OFFICE;
    static final String BUILTIN_ID_BOX64_WINE = BuiltinTemplates.ID_BOX64_WINE;
    static final Set<String> BUILTIN_IDS = BuiltinTemplates.BUILTIN_IDS;
    static final String REMOTE_KIND_JSON = "json";
    static final String REMOTE_KIND_ARCHIVE = "archive";

    static final int ENTRY_REGULAR = 0;
    static final int ENTRY_DIR = 1;
    static final int ENTRY_SYMLINK = 2;
    static final int ENTRY_HARDLINK = 3;
    static final int ENTRY_OTHER = 4;

    static final int MAX_TEMPLATE_JSON_BYTES = 2 * 1024 * 1024;
    static final long MAX_ARCHIVE_COMPRESSED_BYTES = 16L * 1024 * 1024;
    static final long MAX_ARCHIVE_UNCOMPRESSED_BYTES = 64L * 1024 * 1024;
    static final int MAX_ARCHIVE_FILES = 4096;
    static final int MAX_ARCHIVE_TEMPLATES = 32;

    static final class TemplatePkg {
        final String sourceId;
        final String attr;
        final boolean allowUnfree;
        final boolean allowLocalBuild;
        final List<String> systems;

        TemplatePkg(String sourceId, String attr, boolean allowUnfree, boolean allowLocalBuild, List<String> systems) {
            String sid = sourceId != null ? sourceId.trim() : "";
            this.sourceId = NixStoreLogic.isValidSourceId(sid) ? sid : NixStoreLogic.DEFAULT_SOURCE_ID;
            String rawAttr = attr != null ? attr.trim() : "";
            this.attr = NixStoreLogic.stripSystemAttrPrefix(rawAttr);
            this.allowUnfree = allowUnfree;
            this.allowLocalBuild = allowLocalBuild;
            if (systems == null || systems.isEmpty()) {
                this.systems = Collections.emptyList();
            } else {
                LinkedHashSet<String> clean = new LinkedHashSet<>();
                for (String s : systems) {
                    if (s == null) continue;
                    String t = s.trim();
                    if (!t.isEmpty() && t.length() <= 64 && t.contains("-")) clean.add(t);
                }
                this.systems = Collections.unmodifiableList(new ArrayList<>(clean));
            }
        }

        boolean isValid() {
            return NixStoreLogic.isValidAttr(attr);
        }

        boolean supportsSystem(String nixSystem) {
            if (systems.isEmpty()) return true;
            return nixSystem != null && !nixSystem.isEmpty() && systems.contains(nixSystem);
        }
    }

    static final class TemplateSource {
        final String id;
        final String name;
        final String flakeUrl;
        final String indexUrl;
        final String attrStripPrefix;
        final String cacheId;

        TemplateSource(String id, String name, String flakeUrl, String indexUrl, String attrStripPrefix, String cacheId) {
            String sid = NixStoreLogic.sanitizeSourceId(id);
            this.id = (!sid.isEmpty() && !NixStoreLogic.isBuiltinSourceId(sid)) ? sid : "";
            String nm = name != null ? name.trim() : "";
            this.name = !nm.isEmpty() ? nm : this.id;
            String normFlake = NixStoreLogic.normalizeFlakeUrl(flakeUrl);
            /* Reject local path: flakes in portable templates so remote templates cannot probe host paths. */
            this.flakeUrl = (!normFlake.isEmpty() && !normFlake.startsWith("path:")) ? normFlake : "";
            this.indexUrl = MirrorLogic.normalizeUrl(indexUrl);
            this.attrStripPrefix = attrStripPrefix != null ? attrStripPrefix.trim() : "";
            this.cacheId = cacheId != null ? cacheId.trim() : "";
        }

        boolean isValid() {
            return !id.isEmpty() && !flakeUrl.isEmpty();
        }

        NixStoreLogic.SourceSpec toSourceSpec(String resolvedCacheId) {
            return new NixStoreLogic.SourceSpec(
                id, name, NixStoreLogic.SOURCE_TYPE_FLAKE, flakeUrl, indexUrl, attrStripPrefix,
                resolvedCacheId != null ? resolvedCacheId : cacheId, false);
        }
    }

    static final class TemplateCache {
        final String id;
        final String name;
        final String url;
        final String publicKey;
        final int priority;

        TemplateCache(String id, String name, String url, String publicKey, int priority) {
            this.id = safeTemplateId(id);
            this.name = name != null ? name.trim() : "";
            this.url = MirrorLogic.normalizeUrl(url);
            String pk = publicKey != null ? publicKey.trim() : "";
            this.publicKey = MirrorLogic.isValidPublicKey(pk) ? pk : "";
            this.priority = (priority >= 1 && priority <= 1000) ? priority : 0;
        }

        boolean isValid() {
            return !url.isEmpty() && !publicKey.isEmpty();
        }

        String displayName() {
            if (!name.isEmpty()) return name;
            int s = url.indexOf("://");
            return s >= 0 ? url.substring(s + 3) : (!id.isEmpty() ? id : url);
        }
    }

    static final class TemplateAppOverride {
        String extraArgs = "";
        String extraEnv = "";
        Boolean compatGlycin;
        Boolean compatSandbox;
        int scale120;
        String orientation = "";
        String imeMode = "";
        boolean disableAutoIme;
        String backMode = "";
        String windowSize = "";
        String recipe = "";
        boolean hidden;

        boolean isEmpty() {
            return (extraArgs == null || extraArgs.trim().isEmpty())
                && (extraEnv == null || extraEnv.trim().isEmpty())
                && compatGlycin == null && compatSandbox == null
                && scale120 <= 0
                && (orientation == null || orientation.isEmpty())
                && (imeMode == null || imeMode.isEmpty())
                && !disableAutoIme
                && (backMode == null || backMode.isEmpty())
                && (windowSize == null || windowSize.isEmpty())
                && (recipe == null || recipe.isEmpty())
                && !hidden;
        }

        TemplateAppOverride copy() {
            TemplateAppOverride c = new TemplateAppOverride();
            c.extraArgs = extraArgs;
            c.extraEnv = extraEnv;
            c.compatGlycin = compatGlycin;
            c.compatSandbox = compatSandbox;
            c.scale120 = scale120;
            c.orientation = orientation;
            c.imeMode = imeMode;
            c.disableAutoIme = disableAutoIme;
            c.backMode = backMode;
            c.windowSize = DesktopLogic.normalizeWindowSize(windowSize);
            c.recipe = recipe;
            c.hidden = hidden;
            return c;
        }
    }

    static final class TemplateCustomApp {
        final String key;
        final String name;
        final String exec;
        final boolean terminal;
        final String workDir;

        TemplateCustomApp(String key, String name, String exec, boolean terminal, String workDir) {
            this.key = key != null ? key.trim() : "";
            this.name = name != null ? name.trim() : "";
            this.exec = exec != null ? exec.trim() : "";
            this.terminal = terminal;
            this.workDir = workDir != null ? workDir.trim() : "";
        }

        boolean isValid() {
            return !key.isEmpty() && !name.isEmpty() && !exec.isEmpty();
        }
    }

    static final class TemplateSpec {
        int schemaVersion = SCHEMA_VERSION;
        String id = "";
        String name = "";
        String description = "";
        String author = "";
        boolean builtin;
        boolean nameWasDefaulted;
        String remoteUrl = "";
        String remoteKind = "";
        String remoteEtag = "";
        String remoteLastModified = "";
        String remoteEntryPath = "";
        long updatedAtMs;
        final List<TemplatePkg> packages = new ArrayList<>();
        final List<TemplateSource> sources = new ArrayList<>();
        final List<TemplateCache> extraCaches = new ArrayList<>();

        /* Optional portable instance settings (never machine-bound paths/proxies/mirrors/binds). */
        String username = "";
        Boolean fakeRoot;
        String lang = "";
        Boolean zink;
        Boolean compatGlycin;
        Boolean compatSandbox;
        String shell = "";
        int scale120;
        final Map<String, TemplateAppOverride> appOverrides = new LinkedHashMap<>();
        final List<TemplateCustomApp> customApps = new ArrayList<>();

        boolean isRemote() {
            return !builtin && remoteUrl != null && !remoteUrl.isEmpty();
        }

        boolean hasPortableSettings() {
            return (lang != null && !lang.isEmpty())
                || zink != null || compatGlycin != null || compatSandbox != null
                || (shell != null && !shell.isEmpty())
                || scale120 > 0
                || !appOverrides.isEmpty()
                || !customApps.isEmpty();
        }

        boolean hasAnythingToApply() {
            return !packages.isEmpty() || !sources.isEmpty() || !extraCaches.isEmpty() || hasPortableSettings();
        }
    }

    static final class ExportInput {
        String templateId = "";
        String templateName = "";
        String description = "";
        String author = "";
        String username = "";
        boolean fakeRoot = true;
        String lang = "";
        Boolean zink;
        Boolean compatGlycin;
        Boolean compatSandbox;
        String shell = "";
        int scale120;
        final Map<String, TemplateAppOverride> appOverrides = new LinkedHashMap<>();
        final List<TemplateCustomApp> customApps = new ArrayList<>();
        List<NixStoreLogic.InstalledPkg> installed = Collections.emptyList();
        List<NixStoreLogic.SourceSpec> allSources = Collections.emptyList();
        List<MirrorLogic.ExtraCacheSpec> allCaches = Collections.emptyList();
        long nowMs;
    }

    static final class ExportReport {
        final TemplateSpec template;
        final int exportedPkgCount;
        final List<String> skippedItems;

        ExportReport(TemplateSpec template, int exportedPkgCount, List<String> skippedItems) {
            this.template = template;
            this.exportedPkgCount = exportedPkgCount;
            this.skippedItems = Collections.unmodifiableList(new ArrayList<>(skippedItems));
        }
    }

    static final class ResolvedRemote {
        final String originalUrl;
        final String fetchUrl;
        final String kind;
        final String archiveFormat;
        final String suggestedName;

        ResolvedRemote(String originalUrl, String fetchUrl, String kind, String archiveFormat, String suggestedName) {
            this.originalUrl = originalUrl;
            this.fetchUrl = fetchUrl;
            this.kind = kind;
            this.archiveFormat = archiveFormat;
            this.suggestedName = suggestedName;
        }
    }

    static final class SystemFilterResult {
        final List<TemplatePkg> supported;
        final List<TemplatePkg> skippedUnsupported;

        SystemFilterResult(List<TemplatePkg> supported, List<TemplatePkg> skippedUnsupported) {
            this.supported = Collections.unmodifiableList(supported);
            this.skippedUnsupported = Collections.unmodifiableList(skippedUnsupported);
        }
    }

    static final class MissingFilterResult {
        final List<TemplatePkg> missing;
        final List<TemplatePkg> alreadyInstalled;

        MissingFilterResult(List<TemplatePkg> missing, List<TemplatePkg> alreadyInstalled) {
            this.missing = Collections.unmodifiableList(missing);
            this.alreadyInstalled = Collections.unmodifiableList(alreadyInstalled);
        }
    }

    /* ======================== BUILT-IN TEMPLATES ======================== */

    static List<TemplateSpec> builtinTemplates() {
        List<TemplateSpec> fresh = BuiltinTemplates.all();
        List<TemplateSpec> copies = new ArrayList<>(fresh.size());
        for (TemplateSpec b : fresh) copies.add(copySpec(b, true));
        return copies;
    }

    static boolean isBuiltinId(String id) {
        return BuiltinTemplates.isBuiltinId(id);
    }

    static TemplateSpec findBuiltin(String id) {
        TemplateSpec b = BuiltinTemplates.find(id);
        return b != null ? copySpec(b, true) : null;
    }

    /**
     * Finds currently disabled binary caches linked to sources referenced by this template's packages
     * (e.g. built-in {@code qrzbing-nur-packages -> honkai}), excluding URLs already queued for approval.
     */
    static List<TemplateCache> collectDisabledLinkedCaches(TemplateSpec template,
                                                           String nixSystem,
                                                           List<NixStoreLogic.SourceSpec> curSources,
                                                           List<MirrorLogic.ExtraCacheSpec> curCaches,
                                                           Map<String, String> sourceIdMap,
                                                           List<TemplateCache> alreadyPending) {
        List<TemplateCache> out = new ArrayList<>();
        if (template == null || curSources == null || curCaches == null) return out;
        Map<String, NixStoreLogic.SourceSpec> sourceById = new HashMap<>();
        for (NixStoreLogic.SourceSpec s : curSources) {
            if (s != null && !s.id.isEmpty()) sourceById.put(s.id, s);
        }
        Map<String, TemplateSource> pendingSourceById = new HashMap<>();
        for (TemplateSource ts : template.sources) {
            if (ts != null && ts.isValid()) pendingSourceById.put(ts.id, ts);
        }
        Set<String> seenUrls = new HashSet<>();
        if (alreadyPending != null) {
            for (TemplateCache tc : alreadyPending) {
                if (tc != null && !tc.url.isEmpty()) seenUrls.add(tc.url);
            }
        }
        List<TemplatePkg> pkgs = (nixSystem != null && !nixSystem.isEmpty())
            ? filterPackagesForSystem(template.packages, nixSystem).supported
            : template.packages;
        for (TemplatePkg pkg : pkgs) {
            if (pkg == null || !pkg.isValid()) continue;
            String effSid = (sourceIdMap != null && sourceIdMap.containsKey(pkg.sourceId))
                ? sourceIdMap.get(pkg.sourceId) : pkg.sourceId;
            String cacheId = "";
            NixStoreLogic.SourceSpec spec = sourceById.get(effSid);
            if (spec != null) {
                cacheId = spec.cacheId;
            } else {
                TemplateSource ts = pendingSourceById.get(pkg.sourceId);
                if (ts != null) cacheId = ts.cacheId;
            }
            if (cacheId.isEmpty()) continue;
            MirrorLogic.ExtraCacheSpec cache = MirrorLogic.findExtraCacheById(curCaches, cacheId);
            if (cache == null || cache.enabled || cache.url.isEmpty() || !MirrorLogic.isValidPublicKey(cache.publicKey)) {
                continue;
            }
            if (!seenUrls.add(cache.url)) continue;
            TemplateCache tc = new TemplateCache(cache.id, cache.displayName(), cache.url, cache.publicKey, cache.priority);
            if (tc.isValid()) out.add(tc);
        }
        return out;
    }

    /** Lists launch-command overrides and custom app exec lines that require explicit user trust on non-builtin templates. */
    static List<String> collectExecutableOverrides(TemplateSpec template) {
        List<String> lines = new ArrayList<>();
        if (template == null) return lines;
        for (Map.Entry<String, TemplateAppOverride> e : template.appOverrides.entrySet()) {
            TemplateAppOverride ov = e.getValue();
            if (ov == null) continue;
            boolean hasArgs = ov.extraArgs != null && !ov.extraArgs.trim().isEmpty();
            boolean hasEnv = ov.extraEnv != null && !ov.extraEnv.trim().isEmpty();
            if (!hasArgs && !hasEnv) continue;
            StringBuilder sb = new StringBuilder(e.getKey());
            if (hasArgs) sb.append("\n  extraArgs: ").append(ov.extraArgs.trim());
            if (hasEnv) sb.append("\n  extraEnv: ").append(ov.extraEnv.trim().replace("\n", "; "));
            lines.add(sb.toString());
        }
        for (TemplateCustomApp ca : template.customApps) {
            if (ca == null || !ca.isValid()) continue;
            lines.add(ca.name + " (" + ca.key + ")\n  exec: " + ca.exec
                + (ca.workDir != null && !ca.workDir.isEmpty() ? ("\n  workDir: " + ca.workDir) : ""));
        }
        return lines;
    }

    /* ======================== ID & FIELD VALIDATION ======================== */

    static String safeTemplateId(String raw) {
        if (raw == null) return "";
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder();
        char prev = 0;
        for (int i = 0; i < lower.length() && sb.length() < 64; i++) {
            char c = lower.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                sb.append(c);
                prev = c;
            } else if ((c == '-' || c == '_' || c == ' ' || c == '.') && sb.length() > 0 && prev != '-' && prev != '_') {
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
        return sb.toString();
    }

    static String sanitizeShell(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty() || !s.startsWith("/") || s.length() > 128) return "";
        if (s.contains("..") || s.indexOf(':') >= 0) return "";
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c == 0x7f || c == '"' || c == '\'' || c == ';' || c == '|' || c == '&' || c == '$') {
                return "";
            }
        }
        return s;
    }

    static TemplateSpec duplicateTemplate(TemplateSpec src, String newId, String newName, long nowMs) {
        TemplateSpec copy = copySpec(src, false);
        String cid = safeTemplateId(newId);
        if (cid.isEmpty() || isBuiltinId(cid)) cid = "tpl-" + (nowMs > 0 ? (nowMs % 1000000L) : 1L);
        copy.id = cid;
        copy.name = (newName != null && !newName.trim().isEmpty())
            ? newName.trim()
            : (src != null ? I18n.t(S.tpl_copy_suffix, src.name) : I18n.t(S.tpl_new_name));
        copy.builtin = false;
        copy.remoteUrl = "";
        copy.remoteKind = "";
        copy.remoteEtag = "";
        copy.remoteLastModified = "";
        copy.remoteEntryPath = "";
        copy.updatedAtMs = nowMs;
        return copy;
    }

    private static TemplateSpec copySpec(TemplateSpec src, boolean keepMeta) {
        TemplateSpec dst = new TemplateSpec();
        if (src == null) return dst;
        dst.schemaVersion = SCHEMA_VERSION;
        dst.id = src.id;
        dst.name = src.name;
        dst.description = src.description;
        dst.author = src.author;
        dst.builtin = keepMeta && src.builtin;
        if (keepMeta) {
            dst.remoteUrl = src.remoteUrl;
            dst.remoteKind = src.remoteKind;
            dst.remoteEtag = src.remoteEtag;
            dst.remoteLastModified = src.remoteLastModified;
            dst.remoteEntryPath = src.remoteEntryPath;
        }
        dst.updatedAtMs = src.updatedAtMs;
        dst.packages.addAll(src.packages);
        dst.sources.addAll(src.sources);
        dst.extraCaches.addAll(src.extraCaches);
        dst.username = src.username;
        dst.fakeRoot = src.fakeRoot;
        dst.lang = src.lang;
        dst.zink = src.zink;
        dst.compatGlycin = src.compatGlycin;
        dst.compatSandbox = src.compatSandbox;
        dst.shell = src.shell;
        dst.scale120 = src.scale120;
        for (Map.Entry<String, TemplateAppOverride> e : src.appOverrides.entrySet()) {
            if (!e.getValue().isEmpty()) dst.appOverrides.put(e.getKey(), e.getValue().copy());
        }
        dst.customApps.addAll(src.customApps);
        return dst;
    }

    /* ======================== PACKAGE FILTERING & MERGE ======================== */

    static SystemFilterResult filterPackagesForSystem(List<TemplatePkg> pkgs, String nixSystem) {
        List<TemplatePkg> ok = new ArrayList<>();
        List<TemplatePkg> skip = new ArrayList<>();
        if (pkgs != null) {
            for (TemplatePkg p : pkgs) {
                if (p == null || !p.isValid()) continue;
                if (p.supportsSystem(nixSystem)) ok.add(p);
                else skip.add(p);
            }
        }
        return new SystemFilterResult(ok, skip);
    }

    static Set<String> collectInstalledAttrs(List<NixStoreLogic.InstalledPkg> installed) {
        Set<String> out = new HashSet<>();
        if (installed == null) return out;
        for (NixStoreLogic.InstalledPkg p : installed) {
            if (p == null) continue;
            if (!p.manifestAttrPath.isEmpty()) out.add(NixStoreLogic.stripSystemAttrPrefix(p.manifestAttrPath));
            if (!p.attr.isEmpty()) out.add(NixStoreLogic.stripSystemAttrPrefix(p.attr));
            if (!p.profileKey.isEmpty() && !p.isManaged() && p.manifestAttrPath.isEmpty()) out.add(p.profileKey);
        }
        return out;
    }

    /**
     * Permits {@code --max-jobs 1} ONLY for trusted zero-compile glue packages (e.g. {@code box64-wine},
     * {@code preset-*}, {@code gpu-tools}, {@code ai-tools}, {@code fonts-conf}) from built-in
     * {@code oronix-packages} when dry-run confirms every build item is official Oronix glue
     * (upstream deps 100% substituted from binary cache).
     */
    static boolean canBuildOronixGlue(TemplatePkg pkg, NixStoreLogic.SourceSpec spec, List<String> toBuild) {
        if (pkg == null || !pkg.allowLocalBuild || !pkg.isValid()) return false;
        if (!NixStoreLogic.isBuiltinOronixPackagesSource(spec)) return false;
        if (!NixStoreLogic.isTrustedOronixGlueAttr(pkg.attr)) return false;
        return NixStoreLogic.isOnlyOronixGlueBuilds(toBuild);
    }

    /**
     * Full verified Oronix glue guard requiring a complete, non-truncated dry-run plan whose build list
     * contains only allowlisted zero-compile Oronix glue derivations.
     */
    static boolean canBuildOronixGlue(TemplatePkg pkg, NixStoreLogic.SourceSpec spec,
                                      NixStoreLogic.DryRunPlan plan) {
        if (pkg == null || !pkg.allowLocalBuild || !pkg.isValid() || plan == null) {
            return false;
        }
        if (!NixStoreLogic.isBuiltinOronixPackagesSource(spec)) return false;
        if (!NixStoreLogic.isTrustedOronixGlueAttr(pkg.attr)) return false;
        return plan.isOnlyOronixGlueBuilds();
    }

    static MissingFilterResult selectMissingPackages(List<TemplatePkg> desired, Set<String> installedAttrs) {
        List<TemplatePkg> missing = new ArrayList<>();
        List<TemplatePkg> already = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (desired != null) {
            for (TemplatePkg p : desired) {
                if (p == null || !p.isValid()) continue;
                String dedupKey = p.sourceId + "#" + p.attr;
                if (!seen.add(dedupKey)) continue;
                if (installedAttrs != null && installedAttrs.contains(p.attr)) already.add(p);
                else missing.add(p);
            }
        }
        return new MissingFilterResult(missing, already);
    }

    /* ======================== INSTANCE EXPORT SANITIZATION ======================== */

    static ExportReport exportFromInstance(ExportInput in) {
        TemplateSpec spec = new TemplateSpec();
        spec.schemaVersion = SCHEMA_VERSION;
        String name = (in != null && in.templateName != null && !in.templateName.trim().isEmpty())
            ? in.templateName.trim() : I18n.t(S.tpl_export_default_name);
        String id = safeTemplateId(in != null && !in.templateId.isEmpty() ? in.templateId : name);
        if (id.isEmpty() || isBuiltinId(id)) id = "export-" + ((in != null && in.nowMs > 0) ? (in.nowMs % 1000000L) : 1L);
        spec.id = id;
        spec.name = name;
        spec.description = (in != null && in.description != null) ? in.description.trim() : "";
        spec.author = (in != null && in.author != null) ? in.author.trim() : "";
        spec.updatedAtMs = in != null ? in.nowMs : 0L;

        if (in != null) {
            spec.fakeRoot = in.fakeRoot;
            spec.username = in.fakeRoot ? "" : DesktopLogic.sanitizeUsername(in.username);
            spec.lang = DesktopLogic.sanitizeLang(in.lang);
            spec.zink = in.zink;
            spec.compatGlycin = in.compatGlycin;
            spec.compatSandbox = in.compatSandbox;
            String sh = sanitizeShell(in.shell);
            if (!sh.isEmpty() && !"/bin/bash".equals(sh)) spec.shell = sh;
            spec.scale120 = DesktopLogic.clampScale120(in.scale120);
            for (Map.Entry<String, TemplateAppOverride> e : in.appOverrides.entrySet()) {
                if (e.getKey() != null && !e.getKey().trim().isEmpty() && e.getValue() != null && !e.getValue().isEmpty()) {
                    spec.appOverrides.put(e.getKey().trim(), e.getValue().copy());
                }
            }
            for (TemplateCustomApp ca : in.customApps) {
                if (ca != null && ca.isValid()) spec.customApps.add(ca);
            }
        }

        Map<String, NixStoreLogic.SourceSpec> sourceById = new HashMap<>();
        List<NixStoreLogic.SourceSpec> allSources = (in != null && in.allSources != null) ? in.allSources : Collections.emptyList();
        for (NixStoreLogic.SourceSpec s : allSources) {
            if (s != null && !s.id.isEmpty()) sourceById.put(s.id, s);
        }
        Map<String, MirrorLogic.ExtraCacheSpec> cacheById = new HashMap<>();
        List<MirrorLogic.ExtraCacheSpec> allCaches = (in != null && in.allCaches != null) ? in.allCaches : Collections.emptyList();
        for (MirrorLogic.ExtraCacheSpec c : allCaches) {
            if (c != null && !c.id.isEmpty()) cacheById.put(c.id, c);
        }

        List<String> skipped = new ArrayList<>();
        Set<String> pkgKeys = new HashSet<>();
        Map<String, TemplateSource> exportedSources = new LinkedHashMap<>();
        Map<String, TemplateCache> exportedCaches = new LinkedHashMap<>();

        List<NixStoreLogic.InstalledPkg> installed = (in != null && in.installed != null) ? in.installed : Collections.emptyList();
        for (NixStoreLogic.InstalledPkg pkg : installed) {
            if (pkg == null) continue;
            if (pkg.isManaged()) {
                String attr = NixStoreLogic.stripSystemAttrPrefix(pkg.attr);
                NixStoreLogic.SourceSpec srcSpec = sourceById.get(pkg.sourceId);
                if (srcSpec != null && srcSpec.isFlake() && srcSpec.flakeUrl.startsWith("path:")) {
                    skipped.add(I18n.t(S.tpl_skip_local_source, attr, srcSpec.flakeUrl));
                    continue;
                }
                if (!NixStoreLogic.isValidAttr(attr)) {
                    skipped.add(I18n.t(S.tpl_skip_invalid_attr, pkg.displayTitle()));
                    continue;
                }
                String sid = pkg.sourceId;
                if (pkgKeys.add(sid + "#" + attr)) {
                    boolean allowGlue = NixStoreLogic.isBuiltinOronixPackagesSource(srcSpec)
                        && NixStoreLogic.isTrustedOronixGlueAttr(attr);
                    List<String> sys = (allowGlue && ("box64-wine".equals(attr) || "preset-box64-wine".equals(attr)))
                        ? Collections.singletonList("aarch64-linux") : null;
                    spec.packages.add(new TemplatePkg(sid, attr, pkg.unfree, allowGlue, sys));
                }
                if (srcSpec != null && !srcSpec.builtin) {
                    addExportedSourceAndCache(srcSpec, cacheById, exportedSources, exportedCaches);
                }
            } else {
                String mAttr = NixStoreLogic.stripSystemAttrPrefix(pkg.manifestAttrPath);
                String mUrl = pkg.manifestUrl != null ? pkg.manifestUrl.trim() : "";
                if (mAttr.isEmpty() || !NixStoreLogic.isValidAttr(mAttr)) {
                    skipped.add(I18n.t(S.tpl_skip_imperative, pkg.displayTitle()));
                    continue;
                }
                if (mUrl.startsWith("path:")) {
                    skipped.add(I18n.t(S.tpl_skip_local_path, mAttr, mUrl));
                    continue;
                }
                if (mUrl.isEmpty() || isNixpkgsManifestUrl(mUrl)) {
                    String sid = NixStoreLogic.DEFAULT_SOURCE_ID;
                    if (pkgKeys.add(sid + "#" + mAttr)) {
                        spec.packages.add(new TemplatePkg(sid, mAttr, pkg.unfree, false, null));
                    }
                    continue;
                }
                NixStoreLogic.SourceSpec matched = matchSourceByManifestUrl(allSources, mUrl);
                if (matched != null) {
                    if (matched.isFlake() && matched.flakeUrl.startsWith("path:")) {
                        skipped.add(I18n.t(S.tpl_skip_local_source, mAttr, matched.flakeUrl));
                        continue;
                    }
                    if (pkgKeys.add(matched.id + "#" + mAttr)) {
                        boolean allowGlue = NixStoreLogic.isBuiltinOronixPackagesSource(matched)
                            && NixStoreLogic.isTrustedOronixGlueAttr(mAttr);
                        List<String> sys = (allowGlue && ("box64-wine".equals(mAttr) || "preset-box64-wine".equals(mAttr)))
                            ? Collections.singletonList("aarch64-linux") : null;
                        spec.packages.add(new TemplatePkg(matched.id, mAttr, pkg.unfree, allowGlue, sys));
                    }
                    if (!matched.builtin) {
                        addExportedSourceAndCache(matched, cacheById, exportedSources, exportedCaches);
                    }
                    continue;
                }
                String cleanFlake = cleanPortableFlakeUrl(mUrl);
                if (!cleanFlake.isEmpty()) {
                    String sid = deriveSourceIdFromFlakeUrl(cleanFlake, sourceById.keySet(), exportedSources.keySet());
                    TemplateSource ts = new TemplateSource(sid, sid, cleanFlake, "", "", "");
                    if (ts.isValid()) {
                        exportedSources.putIfAbsent(ts.id, ts);
                        if (pkgKeys.add(ts.id + "#" + mAttr)) {
                            spec.packages.add(new TemplatePkg(ts.id, mAttr, pkg.unfree, false, null));
                        }
                        continue;
                    }
                }
                skipped.add(I18n.t(S.tpl_skip_non_portable_src, mAttr, mUrl));
            }
        }

        spec.sources.addAll(exportedSources.values());
        spec.extraCaches.addAll(exportedCaches.values());
        return new ExportReport(spec, spec.packages.size(), skipped);
    }

    private static void addExportedSourceAndCache(NixStoreLogic.SourceSpec srcSpec,
                                                  Map<String, MirrorLogic.ExtraCacheSpec> cacheById,
                                                  Map<String, TemplateSource> exportedSources,
                                                  Map<String, TemplateCache> exportedCaches) {
        if (srcSpec == null || srcSpec.builtin || !srcSpec.isFlake()) return;
        String cid = srcSpec.cacheId;
        if (cid != null && !cid.isEmpty()) {
            MirrorLogic.ExtraCacheSpec cache = cacheById.get(cid);
            if (cache != null && !cache.builtin) {
                TemplateCache tc = new TemplateCache(cache.id, cache.name, cache.url, cache.publicKey, cache.priority);
                if (tc.isValid()) exportedCaches.putIfAbsent(tc.url, tc);
            }
        }
        TemplateSource ts = new TemplateSource(
            srcSpec.id, srcSpec.name, srcSpec.flakeUrl, srcSpec.indexUrl, srcSpec.attrStripPrefix, cid);
        if (ts.isValid()) exportedSources.putIfAbsent(ts.id, ts);
    }

    private static boolean isNixpkgsManifestUrl(String url) {
        String lower = url.toLowerCase(Locale.ROOT);
        return lower.equals("flake:nixpkgs")
            || lower.startsWith("flake:nixpkgs/")
            || lower.startsWith("github:nixos/nixpkgs")
            || lower.startsWith("https://github.com/nixos/nixpkgs")
            || lower.contains("channels.nixos.org/nixos")
            || lower.contains("/nix-channels/nixos");
    }

    private static NixStoreLogic.SourceSpec matchSourceByManifestUrl(List<NixStoreLogic.SourceSpec> sources, String url) {
        String cleaned = cleanPortableFlakeUrl(url).toLowerCase(Locale.ROOT);
        String rawLower = url.toLowerCase(Locale.ROOT);
        for (NixStoreLogic.SourceSpec s : sources) {
            if (s == null || !s.isFlake() || s.flakeUrl.isEmpty()) continue;
            String fl = s.flakeUrl.toLowerCase(Locale.ROOT);
            if (rawLower.equals(fl) || rawLower.startsWith(fl + "/") || rawLower.startsWith(fl + "?")
                || (!cleaned.isEmpty() && (cleaned.equals(fl) || cleaned.startsWith(fl + "/")))) {
                return s;
            }
        }
        return null;
    }

    private static String cleanPortableFlakeUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        int q = s.indexOf('?');
        if (q > 0) s = s.substring(0, q);
        String norm = NixStoreLogic.normalizeFlakeUrl(s);
        if (norm.isEmpty() || norm.startsWith("path:")) return "";
        /* Strip pinned 40-char commit rev suffix on github:/gitlab: refs so exported templates track the repo cleanly. */
        if (norm.startsWith("github:") || norm.startsWith("gitlab:")) {
            int lastSlash = norm.lastIndexOf('/');
            if (lastSlash > 7 && NixStoreLogic.isValidRev(norm.substring(lastSlash + 1))) {
                norm = norm.substring(0, lastSlash);
            }
        }
        return norm;
    }

    private static String deriveSourceIdFromFlakeUrl(String flakeUrl, Set<String> usedA, Set<String> usedB) {
        String s = flakeUrl;
        int colon = s.indexOf("://");
        if (colon >= 0) s = s.substring(colon + 3);
        else if (s.indexOf(':') >= 0) s = s.substring(s.indexOf(':') + 1);
        String base = NixStoreLogic.sanitizeSourceId(s);
        if (base.isEmpty() || NixStoreLogic.isBuiltinSourceId(base)) base = "flake";
        String cand = base;
        int n = 2;
        while (NixStoreLogic.isBuiltinSourceId(cand) || usedA.contains(cand) || usedB.contains(cand)) {
            cand = base + "-" + (n++);
        }
        return cand;
    }

    /* ======================== REMOTE URL NORMALIZATION ======================== */

    static ResolvedRemote resolveRemoteUrl(String rawUrl, String githubMirrorPrefix) {
        String norm = MirrorLogic.normalizeUrl(rawUrl);
        if (norm.isEmpty()) return null;
        URI uri;
        try {
            uri = URI.create(norm);
        } catch (IllegalArgumentException e) {
            return null;
        }
        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
        if (!"http".equals(scheme) && !"https".equals(scheme)) return null;
        String host = uri.getHost() != null ? uri.getHost().toLowerCase(Locale.ROOT) : "";
        if (host.isEmpty()) return null;
        int port = uri.getPort();
        String origin = scheme + "://" + host + (port > 0 ? (":" + port) : "");
        String path = uri.getRawPath() != null ? uri.getRawPath() : "";
        while (path.endsWith("/") && path.length() > 1) path = path.substring(0, path.length() - 1);
        if (path.contains("..")) return null;
        String pathLower = path.toLowerCase(Locale.ROOT);

        /* 1. Explicit archive URLs */
        if (pathLower.endsWith(".tar.gz") || pathLower.endsWith(".tgz")) {
            String fetch = GithubMirrorPolicy.applyGithubMirror(norm, githubMirrorPrefix);
            return new ResolvedRemote(norm, fetch, REMOTE_KIND_ARCHIVE, "tar.gz", suggestNameFromPath(path, host));
        }
        if (pathLower.endsWith(".zip")) {
            String fetch = GithubMirrorPolicy.applyGithubMirror(norm, githubMirrorPrefix);
            return new ResolvedRemote(norm, fetch, REMOTE_KIND_ARCHIVE, "zip", suggestNameFromPath(path, host));
        }

        /* 2. Raw GitHub / Gist single-file JSON */
        if ("raw.githubusercontent.com".equals(host) || "gist.githubusercontent.com".equals(host)) {
            String fetch = GithubMirrorPolicy.applyGithubMirror(norm, githubMirrorPrefix);
            return new ResolvedRemote(norm, fetch, REMOTE_KIND_JSON, "", suggestNameFromPath(path, host));
        }

        String[] segs = splitNonEmptyPath(path);

        /* 3. GitHub blob .json -> raw.githubusercontent.com */
        if ("github.com".equals(host) && segs.length >= 5 && "blob".equals(segs[2]) && pathLower.endsWith(".json")) {
            StringBuilder raw = new StringBuilder("https://raw.githubusercontent.com/");
            raw.append(segs[0]).append('/').append(stripGitSuffix(segs[1]));
            for (int i = 3; i < segs.length; i++) raw.append('/').append(segs[i]);
            String rawStr = raw.toString();
            String fetch = GithubMirrorPolicy.applyGithubMirror(rawStr, githubMirrorPrefix);
            return new ResolvedRemote(norm, fetch, REMOTE_KIND_JSON, "", suggestNameFromPath(path, segs[1]));
        }

        /* 4. GitLab blob .json -> /-/raw/... */
        int glBlobIdx = indexOfPair(segs, "-", "blob");
        if (glBlobIdx >= 2 && glBlobIdx + 3 < segs.length && pathLower.endsWith(".json")) {
            StringBuilder raw = new StringBuilder(origin);
            for (int i = 0; i < glBlobIdx; i++) raw.append('/').append(segs[i]);
            raw.append("/-/raw");
            for (int i = glBlobIdx + 2; i < segs.length; i++) raw.append('/').append(segs[i]);
            return new ResolvedRemote(norm, raw.toString(), REMOTE_KIND_JSON, "", suggestNameFromPath(path, segs[glBlobIdx - 1]));
        }

        /* 5. Any direct .json URL */
        if (pathLower.endsWith(".json")) {
            String fetch = GithubMirrorPolicy.applyGithubMirror(norm, githubMirrorPrefix);
            return new ResolvedRemote(norm, fetch, REMOTE_KIND_JSON, "", suggestNameFromPath(path, host));
        }

        /* 6. GitHub repo URL: /owner/repo or /owner/repo/tree/<ref...> */
        if ("github.com".equals(host) && segs.length >= 2) {
            String owner = segs[0];
            String repo = stripGitSuffix(segs[1]);
            if (!owner.isEmpty() && !repo.isEmpty()) {
                String ref = "HEAD";
                if (segs.length >= 4 && "tree".equals(segs[2])) {
                    ref = joinSegments(segs, 3, segs.length);
                } else if (segs.length != 2) {
                    return null;
                }
                String archiveUrl = "https://github.com/" + owner + "/" + repo + "/archive/" + ref + ".tar.gz";
                String fetch = GithubMirrorPolicy.applyGithubMirror(archiveUrl, githubMirrorPrefix);
                return new ResolvedRemote(norm, fetch, REMOTE_KIND_ARCHIVE, "tar.gz", owner + "/" + repo);
            }
        }

        /* 7. GitLab repo URL: gitlab.com/group.../repo or /-/tree/<ref...> */
        int glTreeIdx = indexOfPair(segs, "-", "tree");
        if (glTreeIdx >= 2 && glTreeIdx + 2 < segs.length) {
            String ref = joinSegments(segs, glTreeIdx + 2, segs.length);
            String repo = stripGitSuffix(segs[glTreeIdx - 1]);
            StringBuilder base = new StringBuilder(origin);
            for (int i = 0; i < glTreeIdx - 1; i++) base.append('/').append(segs[i]);
            base.append('/').append(repo);
            String safeRef = ref.replace('/', '-');
            String archiveUrl = base + "/-/archive/" + ref + "/" + repo + "-" + safeRef + ".tar.gz";
            return new ResolvedRemote(norm, archiveUrl, REMOTE_KIND_ARCHIVE, "tar.gz", segs[glTreeIdx - 2] + "/" + repo);
        }
        if (("gitlab.com".equals(host) || host.startsWith("gitlab.")) && segs.length >= 2 && indexOfSegment(segs, "-") < 0) {
            String repo = stripGitSuffix(segs[segs.length - 1]);
            StringBuilder base = new StringBuilder(origin);
            for (int i = 0; i < segs.length - 1; i++) base.append('/').append(segs[i]);
            base.append('/').append(repo);
            String archiveUrl = base + "/-/archive/HEAD/" + repo + "-HEAD.tar.gz";
            return new ResolvedRemote(norm, archiveUrl, REMOTE_KIND_ARCHIVE, "tar.gz", segs[segs.length - 2] + "/" + repo);
        }

        /* 8. Gitea / Forgejo / Codeberg repo URL: /owner/repo[/src/branch|tag|commit/<ref>] */
        if (segs.length >= 5 && "src".equals(segs[2])
                && ("branch".equals(segs[3]) || "tag".equals(segs[3]) || "commit".equals(segs[3]))) {
            String owner = segs[0];
            String repo = stripGitSuffix(segs[1]);
            String ref = joinSegments(segs, 4, segs.length);
            String archiveUrl = origin + "/" + owner + "/" + repo + "/archive/" + ref + ".tar.gz";
            return new ResolvedRemote(norm, archiveUrl, REMOTE_KIND_ARCHIVE, "tar.gz", owner + "/" + repo);
        }
        if (("codeberg.org".equals(host) || host.startsWith("gitea.") || host.startsWith("forgejo."))
                && segs.length == 2) {
            String owner = segs[0];
            String repo = stripGitSuffix(segs[1]);
            String archiveUrl = origin + "/" + owner + "/" + repo + "/archive/HEAD.tar.gz";
            return new ResolvedRemote(norm, archiveUrl, REMOTE_KIND_ARCHIVE, "tar.gz", owner + "/" + repo);
        }

        /* 9. Generic HTTP(S) endpoint treated as single JSON (Stream magic bytes can still auto-detect archives). */
        return new ResolvedRemote(norm, norm, REMOTE_KIND_JSON, "", suggestNameFromPath(path, host));
    }

    private static String[] splitNonEmptyPath(String path) {
        if (path == null || path.isEmpty()) return new String[0];
        String[] raw = path.split("/");
        List<String> out = new ArrayList<>();
        for (String s : raw) {
            if (!s.isEmpty()) out.add(s);
        }
        return out.toArray(new String[0]);
    }

    private static String stripGitSuffix(String repo) {
        return (repo != null && repo.endsWith(".git") && repo.length() > 4)
            ? repo.substring(0, repo.length() - 4) : (repo != null ? repo : "");
    }

    private static int indexOfSegment(String[] segs, String target) {
        for (int i = 0; i < segs.length; i++) if (target.equals(segs[i])) return i;
        return -1;
    }

    private static int indexOfPair(String[] segs, String a, String b) {
        for (int i = 0; i + 1 < segs.length; i++) {
            if (a.equals(segs[i]) && b.equals(segs[i + 1])) return i;
        }
        return -1;
    }

    private static String joinSegments(String[] segs, int from, int to) {
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < to; i++) {
            if (i > from) sb.append('/');
            sb.append(segs[i]);
        }
        return sb.toString();
    }

    private static String suggestNameFromPath(String path, String fallback) {
        String base = MirrorLogic.baseName(path);
        if (base.isEmpty()) return fallback;
        String lower = base.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".oronix-template.json")) base = base.substring(0, base.length() - 21);
        else if (lower.endsWith(".tar.gz")) base = base.substring(0, base.length() - 7);
        else if (lower.endsWith(".json")) base = base.substring(0, base.length() - 5);
        else if (lower.endsWith(".tgz") || lower.endsWith(".zip")) base = base.substring(0, base.length() - 4);
        return base.isEmpty() ? fallback : base;
    }

    /* ======================== SAFE ARCHIVE VALIDATION & IN-MEMORY READERS ======================== */

    /**
     * Strictly validates an archive entry before reading it into memory:
     * - Regular file only (rejects symlink, hardlink, directory, device, FIFO).
     * - Rejects absolute paths, Windows drives, backslashes, NUL bytes, '..' traversal, and hidden segments.
     * - Enforces MAX_TEMPLATE_JSON_BYTES cap.
     * - Matches only oronix-template.json, *.oronix-template.json, or templates/*.json (at root or under 1 top dir).
     */
    static boolean isSafeArchiveTemplateEntry(String entryName, int entryType, long size) {
        if (entryType != ENTRY_REGULAR) return false;
        if (size < 0 || size > MAX_TEMPLATE_JSON_BYTES) return false;
        String norm = normalizeSafeArchiveRelPath(entryName);
        if (norm == null) return false;
        String[] segs = norm.split("/");
        if (matchesTemplateLayout(segs, 0)) return true;
        return segs.length >= 2 && matchesTemplateLayout(segs, 1);
    }

    static String normalizeSafeArchiveRelPath(String entryName) {
        if (entryName == null || entryName.isEmpty() || entryName.length() > 512) return null;
        if (entryName.indexOf('\0') >= 0 || entryName.indexOf('\\') >= 0) return null;
        if (entryName.startsWith("/") || entryName.endsWith("/")) return null;
        String p = entryName;
        while (p.startsWith("./")) p = p.substring(2);
        if (p.isEmpty()) return null;
        String[] segs = p.split("/", -1);
        if (segs.length == 0 || segs.length > 8) return null;
        for (int i = 0; i < segs.length; i++) {
            String s = segs[i];
            if (s.isEmpty() || ".".equals(s) || "..".equals(s)) return null;
            if (s.startsWith(".")) return null;
            if (i == 0 && s.indexOf(':') >= 0) return null;
            for (int j = 0; j < s.length(); j++) {
                if (s.charAt(j) < 0x20 || s.charAt(j) == 0x7f) return null;
            }
        }
        return p;
    }

    private static boolean matchesTemplateLayout(String[] segs, int offset) {
        int rem = segs.length - offset;
        if (rem == 1) {
            String f = segs[offset].toLowerCase(Locale.ROOT);
            return "oronix-template.json".equals(f)
                || (f.endsWith(".oronix-template.json") && f.length() > 21);
        }
        if (rem == 2) {
            String dir = segs[offset].toLowerCase(Locale.ROOT);
            String f = segs[offset + 1].toLowerCase(Locale.ROOT);
            return "templates".equals(dir) && f.endsWith(".json") && f.length() > 5;
        }
        return false;
    }

    private static final class CappedInputStream extends FilterInputStream {
        private final long maxBytes;
        private long readBytes;

        CappedInputStream(InputStream in, long maxBytes) {
            super(in);
            this.maxBytes = maxBytes;
        }

        @Override public int read() throws IOException {
            int b = super.read();
            if (b >= 0 && ++readBytes > maxBytes) throw new IOException(I18n.t(S.tpl_err_archive_size));
            return b;
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) {
                readBytes += n;
                if (readBytes > maxBytes) throw new IOException(I18n.t(S.tpl_err_archive_size));
            }
            return n;
        }
    }

    /** Safely reads template JSON entries from a .tar.gz stream purely in memory without touching the filesystem. */
    static List<TemplateSpec> readTemplatesFromTarGz(InputStream rawIn, String remoteUrl,
                                                     String etag, String lastModified, long nowMs) throws IOException {
        List<TemplateSpec> out = new ArrayList<>();
        int entries = 0;
        long totalJsonBytes = 0;
        byte[] hdr = new byte[512];
        byte[] skipBuf = new byte[16384];

        try (GZIPInputStream gis = new GZIPInputStream(new CappedInputStream(rawIn, MAX_ARCHIVE_COMPRESSED_BYTES), 32768);
             InputStream in = new CappedInputStream(gis, MAX_ARCHIVE_UNCOMPRESSED_BYTES)) {
            String nextLongName = null;
            String paxPath = null;
            long paxSize = -1;

            while (readTarBlock(in, hdr)) {
                if (isZeroBlock(hdr)) break;
                if (++entries > MAX_ARCHIVE_FILES) throw new IOException(I18n.t(S.tpl_err_archive_files, MAX_ARCHIVE_FILES));

                byte typeByte = hdr[156];
                long size = parseTarOctal(hdr, 124, 12);
                if (size < 0) throw new IOException(I18n.t(S.tpl_err_archive_entry_size));
                String name = parseTarString(hdr, 0, 100);
                String prefix = parseTarString(hdr, 345, 155);
                if (!prefix.isEmpty()) name = prefix + "/" + name;

                if (typeByte == 'L') {
                    if (size < 0 || size > 4096) { skipTarEntry(in, size, skipBuf); continue; }
                    byte[] data = readTarExact(in, (int) size);
                    skipTarPadding(in, size);
                    nextLongName = trimNull(new String(data, StandardCharsets.UTF_8));
                    continue;
                }
                if (typeByte == 'K') {
                    skipTarEntry(in, size, skipBuf);
                    continue;
                }
                if (typeByte == 'x' || typeByte == 'g') {
                    if (size < 0 || size > 65536) { skipTarEntry(in, size, skipBuf); continue; }
                    byte[] data = readTarExact(in, (int) size);
                    skipTarPadding(in, size);
                    if (typeByte == 'x') {
                        int i = 0;
                        while (i < data.length) {
                            int sp = i;
                            while (sp < data.length && data[sp] != ' ') sp++;
                            if (sp <= i || sp >= data.length) break;
                            int recLen;
                            try {
                                recLen = Integer.parseInt(new String(data, i, sp - i, StandardCharsets.US_ASCII));
                            } catch (NumberFormatException e) { break; }
                            if (recLen <= 0 || i + recLen > data.length) break;
                            int recEnd = i + recLen;
                            if (recEnd > sp + 1 && data[recEnd - 1] == '\n') recEnd--;
                            String rec = new String(data, sp + 1, recEnd - (sp + 1), StandardCharsets.UTF_8);
                            int eq = rec.indexOf('=');
                            if (eq > 0) {
                                String k = rec.substring(0, eq);
                                String v = rec.substring(eq + 1);
                                if ("path".equals(k)) paxPath = v;
                                else if ("size".equals(k)) {
                                    try { paxSize = Long.parseLong(v); } catch (NumberFormatException ignored) {}
                                }
                            }
                            i += recLen;
                        }
                    }
                    continue;
                }

                if (nextLongName != null) { name = nextLongName; nextLongName = null; }
                if (paxPath != null) { name = paxPath; paxPath = null; }
                if (paxSize >= 0) { size = paxSize; paxSize = -1; }
                if (size < 0) throw new IOException(I18n.t(S.tpl_err_archive_entry_size));

                int entryType = tarTypeToEntryType(typeByte);
                if (!isSafeArchiveTemplateEntry(name, entryType, size)) {
                    skipTarEntry(in, size, skipBuf);
                    continue;
                }
                if (out.size() >= MAX_ARCHIVE_TEMPLATES) {
                    skipTarEntry(in, size, skipBuf);
                    continue;
                }
                if (totalJsonBytes + size > MAX_TEMPLATE_JSON_BYTES) {
                    throw new IOException(I18n.t(S.tpl_err_archive_json_total));
                }
                byte[] jsonBytes = readTarExact(in, (int) size);
                skipTarPadding(in, size);
                totalJsonBytes += jsonBytes.length;

                String rel = normalizeSafeArchiveRelPath(name);
                try {
                    TemplateSpec spec = parseTemplateJson(new String(jsonBytes, StandardCharsets.UTF_8));
                    attachRemoteMeta(spec, remoteUrl, REMOTE_KIND_ARCHIVE, etag, lastModified, rel, nowMs);
                    out.add(spec);
                } catch (IOException ignored) {
                    /* Ignore non-Oronix JSON files that do not match schemaVersion: 1. */
                }
            }
        }
        if (out.isEmpty()) {
            throw new IOException(I18n.t(S.tpl_err_archive_no_valid));
        }
        return out;
    }

    /** Safely reads template JSON entries from a .zip stream purely in memory without touching the filesystem. */
    static List<TemplateSpec> readTemplatesFromZip(InputStream rawIn, String remoteUrl,
                                                   String etag, String lastModified, long nowMs) throws IOException {
        List<TemplateSpec> out = new ArrayList<>();
        int entries = 0;
        long totalJsonBytes = 0;
        long totalUncompressed = 0;
        byte[] buf = new byte[16384];

        try (ZipInputStream zis = new ZipInputStream(new CappedInputStream(rawIn, MAX_ARCHIVE_COMPRESSED_BYTES))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                if (++entries > MAX_ARCHIVE_FILES) throw new IOException(I18n.t(S.tpl_err_archive_files, MAX_ARCHIVE_FILES));
                String name = e.getName();
                int entryType = e.isDirectory() ? ENTRY_DIR : ENTRY_REGULAR;
                long reportedSize = e.getSize();
                if (!isSafeArchiveTemplateEntry(name, entryType, reportedSize >= 0 ? reportedSize : 0L)) {
                    int n;
                    while ((n = zis.read(buf)) > 0) {
                        totalUncompressed += n;
                        if (totalUncompressed > MAX_ARCHIVE_UNCOMPRESSED_BYTES) {
                            throw new IOException(I18n.t(S.tpl_err_archive_uncompressed));
                        }
                    }
                    zis.closeEntry();
                    continue;
                }
                if (out.size() >= MAX_ARCHIVE_TEMPLATES) {
                    zis.closeEntry();
                    break;
                }
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                int n;
                while ((n = zis.read(buf)) > 0) {
                    totalUncompressed += n;
                    totalJsonBytes += n;
                    if (totalUncompressed > MAX_ARCHIVE_UNCOMPRESSED_BYTES || bos.size() + n > MAX_TEMPLATE_JSON_BYTES
                            || totalJsonBytes > MAX_TEMPLATE_JSON_BYTES) {
                        throw new IOException(I18n.t(S.tpl_err_archive_json_size));
                    }
                    bos.write(buf, 0, n);
                }
                zis.closeEntry();
                String rel = normalizeSafeArchiveRelPath(name);
                try {
                    TemplateSpec spec = parseTemplateJson(bos.toString(StandardCharsets.UTF_8.name()));
                    attachRemoteMeta(spec, remoteUrl, REMOTE_KIND_ARCHIVE, etag, lastModified, rel, nowMs);
                    out.add(spec);
                } catch (IOException ignored) {}
            }
        }
        if (out.isEmpty()) {
            throw new IOException(I18n.t(S.tpl_err_archive_no_valid));
        }
        return out;
    }

    static void attachRemoteMeta(TemplateSpec spec, String remoteUrl, String remoteKind,
                                 String etag, String lastModified, String entryPath, long nowMs) {
        if (spec == null) return;
        spec.builtin = false;
        spec.remoteUrl = remoteUrl != null ? remoteUrl.trim() : "";
        spec.remoteKind = REMOTE_KIND_ARCHIVE.equals(remoteKind) ? REMOTE_KIND_ARCHIVE : REMOTE_KIND_JSON;
        spec.remoteEtag = MirrorLogic.sanitizeHeaderValue(etag);
        spec.remoteLastModified = MirrorLogic.sanitizeHeaderValue(lastModified);
        spec.remoteEntryPath = entryPath != null ? entryPath : "";
        spec.updatedAtMs = nowMs;
    }

    private static int tarTypeToEntryType(byte typeByte) {
        if (typeByte == '0' || typeByte == 0) return ENTRY_REGULAR;
        if (typeByte == '5') return ENTRY_DIR;
        if (typeByte == '2') return ENTRY_SYMLINK;
        if (typeByte == '1') return ENTRY_HARDLINK;
        return ENTRY_OTHER;
    }

    private static boolean readTarBlock(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) return false;
            off += n;
        }
        return true;
    }

    private static byte[] readTarExact(InputStream in, int size) throws IOException {
        byte[] out = new byte[size];
        int off = 0;
        while (off < size) {
            int n = in.read(out, off, size - off);
            if (n < 0) throw new EOFException(I18n.t(S.tpl_err_archive_truncated));
            off += n;
        }
        return out;
    }

    private static void skipTarEntry(InputStream in, long size, byte[] scratch) throws IOException {
        if (size <= 0) return;
        long rem = size;
        while (rem > 0) {
            int n = in.read(scratch, 0, (int) Math.min(rem, scratch.length));
            if (n < 0) throw new EOFException(I18n.t(S.tpl_err_archive_truncated));
            rem -= n;
        }
        skipTarPadding(in, size);
    }

    private static void skipTarPadding(InputStream in, long size) throws IOException {
        long pad = (512 - (size % 512)) % 512;
        while (pad > 0) {
            if (in.read() < 0) break;
            pad--;
        }
    }

    private static boolean isZeroBlock(byte[] b) {
        for (byte v : b) if (v != 0) return false;
        return true;
    }

    private static String parseTarString(byte[] b, int off, int len) {
        int end = off;
        int lim = off + len;
        while (end < lim && b[end] != 0) end++;
        return new String(b, off, end - off, StandardCharsets.UTF_8);
    }

    private static String trimNull(String s) {
        int i = s.indexOf('\0');
        return i >= 0 ? s.substring(0, i) : s;
    }

    private static long parseTarOctal(byte[] b, int off, int len) {
        long v = 0;
        int i = off, lim = off + len;
        while (i < lim && (b[i] == ' ' || b[i] == 0)) i++;
        if (i < lim && (b[i] & 0x80) != 0) {
            v = b[i++] & 0x7f;
            while (i < lim) v = (v << 8) | (b[i++] & 0xff);
            return v;
        }
        while (i < lim && b[i] >= '0' && b[i] <= '7') v = (v << 3) + (b[i++] - '0');
        return v;
    }

    /* ======================== PURE-JAVA JSON CODEC ======================== */

    static String serializeTemplateJson(TemplateSpec spec, boolean includeLocalMeta) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\n");
        sb.append("  \"schemaVersion\": ").append(SCHEMA_VERSION);
        if (spec.id != null && !spec.id.isEmpty()) {
            sb.append(",\n  \"id\": ").append(NixStoreLogic.jsonStr(spec.id));
        }
        sb.append(",\n  \"name\": ").append(NixStoreLogic.jsonStr(spec.name != null ? spec.name : ""));
        if (spec.description != null && !spec.description.isEmpty()) {
            sb.append(",\n  \"description\": ").append(NixStoreLogic.jsonStr(spec.description));
        }
        if (spec.author != null && !spec.author.isEmpty()) {
            sb.append(",\n  \"author\": ").append(NixStoreLogic.jsonStr(spec.author));
        }
        if (spec.updatedAtMs > 0) {
            sb.append(",\n  \"updatedAtMs\": ").append(spec.updatedAtMs);
        }
        if (includeLocalMeta) {
            if (spec.builtin) sb.append(",\n  \"builtin\": true");
            if (spec.remoteUrl != null && !spec.remoteUrl.isEmpty()) {
                sb.append(",\n  \"remoteUrl\": ").append(NixStoreLogic.jsonStr(spec.remoteUrl));
            }
            if (spec.remoteKind != null && !spec.remoteKind.isEmpty()) {
                sb.append(",\n  \"remoteKind\": ").append(NixStoreLogic.jsonStr(spec.remoteKind));
            }
            if (spec.remoteEtag != null && !spec.remoteEtag.isEmpty()) {
                sb.append(",\n  \"remoteEtag\": ").append(NixStoreLogic.jsonStr(spec.remoteEtag));
            }
            if (spec.remoteLastModified != null && !spec.remoteLastModified.isEmpty()) {
                sb.append(",\n  \"remoteLastModified\": ").append(NixStoreLogic.jsonStr(spec.remoteLastModified));
            }
            if (spec.remoteEntryPath != null && !spec.remoteEntryPath.isEmpty()) {
                sb.append(",\n  \"remoteEntryPath\": ").append(NixStoreLogic.jsonStr(spec.remoteEntryPath));
            }
        }

        sb.append(",\n  \"packages\": [");
        boolean firstPkg = true;
        for (TemplatePkg p : spec.packages) {
            if (p == null || !p.isValid()) continue;
            sb.append(firstPkg ? "\n" : ",\n");
            firstPkg = false;
            sb.append("    {\"sourceId\": ").append(NixStoreLogic.jsonStr(p.sourceId))
                .append(", \"attr\": ").append(NixStoreLogic.jsonStr(p.attr));
            if (p.allowUnfree) sb.append(", \"allowUnfree\": true");
            if (!p.systems.isEmpty()) {
                sb.append(", \"systems\": [");
                for (int i = 0; i < p.systems.size(); i++) {
                    if (i > 0) sb.append(", ");
                    sb.append(NixStoreLogic.jsonStr(p.systems.get(i)));
                }
                sb.append(']');
            }
            sb.append('}');
        }
        sb.append(firstPkg ? "]" : "\n  ]");

        if (!spec.sources.isEmpty()) {
            sb.append(",\n  \"sources\": [");
            boolean first = true;
            for (TemplateSource s : spec.sources) {
                if (s == null || !s.isValid()) continue;
                sb.append(first ? "\n" : ",\n");
                first = false;
                sb.append("    {\"id\": ").append(NixStoreLogic.jsonStr(s.id))
                    .append(", \"name\": ").append(NixStoreLogic.jsonStr(s.name))
                    .append(", \"flakeUrl\": ").append(NixStoreLogic.jsonStr(s.flakeUrl));
                if (!s.indexUrl.isEmpty()) sb.append(", \"indexUrl\": ").append(NixStoreLogic.jsonStr(s.indexUrl));
                if (!s.attrStripPrefix.isEmpty()) sb.append(", \"attrStripPrefix\": ").append(NixStoreLogic.jsonStr(s.attrStripPrefix));
                if (!s.cacheId.isEmpty()) sb.append(", \"cacheId\": ").append(NixStoreLogic.jsonStr(s.cacheId));
                sb.append('}');
            }
            sb.append(first ? "]" : "\n  ]");
        }

        if (!spec.extraCaches.isEmpty()) {
            sb.append(",\n  \"extraCaches\": [");
            boolean first = true;
            for (TemplateCache c : spec.extraCaches) {
                if (c == null || !c.isValid()) continue;
                sb.append(first ? "\n" : ",\n");
                first = false;
                sb.append("    {");
                boolean f = true;
                if (!c.id.isEmpty()) { sb.append("\"id\": ").append(NixStoreLogic.jsonStr(c.id)); f = false; }
                if (!c.name.isEmpty()) { if (!f) sb.append(", "); sb.append("\"name\": ").append(NixStoreLogic.jsonStr(c.name)); f = false; }
                if (!f) sb.append(", ");
                sb.append("\"url\": ").append(NixStoreLogic.jsonStr(c.url))
                    .append(", \"publicKey\": ").append(NixStoreLogic.jsonStr(c.publicKey));
                if (c.priority > 0) sb.append(", \"priority\": ").append(c.priority);
                sb.append('}');
            }
            sb.append(first ? "]" : "\n  ]");
        }

        if (hasInstanceSection(spec)) {
            sb.append(",\n  \"instance\": {");
            boolean first = true;
            if (spec.fakeRoot != null) {
                sb.append("\n    \"fakeRoot\": ").append(spec.fakeRoot.booleanValue());
                first = false;
            }
            if (spec.username != null && !spec.username.isEmpty()) {
                sb.append(first ? "\n" : ",\n").append("    \"username\": ").append(NixStoreLogic.jsonStr(spec.username));
                first = false;
            }
            if (spec.lang != null && !spec.lang.isEmpty()) {
                sb.append(first ? "\n" : ",\n").append("    \"lang\": ").append(NixStoreLogic.jsonStr(spec.lang));
                first = false;
            }
            if (spec.zink != null) {
                sb.append(first ? "\n" : ",\n").append("    \"zink\": ").append(spec.zink.booleanValue());
                first = false;
            }
            if (spec.compatGlycin != null) {
                sb.append(first ? "\n" : ",\n").append("    \"compatGlycin\": ").append(spec.compatGlycin.booleanValue());
                first = false;
            }
            if (spec.compatSandbox != null) {
                sb.append(first ? "\n" : ",\n").append("    \"compatSandbox\": ").append(spec.compatSandbox.booleanValue());
                first = false;
            }
            if (spec.shell != null && !spec.shell.isEmpty()) {
                sb.append(first ? "\n" : ",\n").append("    \"shell\": ").append(NixStoreLogic.jsonStr(spec.shell));
                first = false;
            }
            if (spec.scale120 > 0) {
                sb.append(first ? "\n" : ",\n").append("    \"scale120\": ").append(DesktopLogic.clampScale120(spec.scale120));
            }
            sb.append("\n  }");
        }

        if (!spec.appOverrides.isEmpty()) {
            StringBuilder ovBuf = new StringBuilder();
            boolean first = true;
            for (Map.Entry<String, TemplateAppOverride> e : spec.appOverrides.entrySet()) {
                TemplateAppOverride ov = e.getValue();
                if (e.getKey() == null || e.getKey().isEmpty() || ov == null || ov.isEmpty()) continue;
                ovBuf.append(first ? "\n" : ",\n");
                first = false;
                ovBuf.append("    ").append(NixStoreLogic.jsonStr(e.getKey())).append(": {");
                appendAppOverrideFields(ovBuf, ov);
                ovBuf.append('}');
            }
            if (!first) {
                sb.append(",\n  \"appOverrides\": {").append(ovBuf).append("\n  }");
            }
        }

        if (!spec.customApps.isEmpty()) {
            StringBuilder caBuf = new StringBuilder();
            boolean first = true;
            for (TemplateCustomApp ca : spec.customApps) {
                if (ca == null || !ca.isValid()) continue;
                caBuf.append(first ? "\n" : ",\n");
                first = false;
                caBuf.append("    {\"key\": ").append(NixStoreLogic.jsonStr(ca.key))
                    .append(", \"name\": ").append(NixStoreLogic.jsonStr(ca.name))
                    .append(", \"exec\": ").append(NixStoreLogic.jsonStr(ca.exec));
                if (ca.terminal) caBuf.append(", \"terminal\": true");
                if (!ca.workDir.isEmpty()) caBuf.append(", \"workDir\": ").append(NixStoreLogic.jsonStr(ca.workDir));
                caBuf.append('}');
            }
            if (!first) {
                sb.append(",\n  \"customApps\": [").append(caBuf).append("\n  ]");
            }
        }

        sb.append("\n}\n");
        return sb.toString();
    }

    private static boolean hasInstanceSection(TemplateSpec s) {
        return s.fakeRoot != null || (s.username != null && !s.username.isEmpty())
            || (s.lang != null && !s.lang.isEmpty())
            || s.zink != null || s.compatGlycin != null || s.compatSandbox != null
            || (s.shell != null && !s.shell.isEmpty()) || s.scale120 > 0;
    }

    private static void appendAppOverrideFields(StringBuilder sb, TemplateAppOverride ov) {
        boolean first = true;
        if (ov.extraArgs != null && !ov.extraArgs.isEmpty()) {
            sb.append("\"extraArgs\": ").append(NixStoreLogic.jsonStr(ov.extraArgs));
            first = false;
        }
        if (ov.extraEnv != null && !ov.extraEnv.isEmpty()) {
            if (!first) sb.append(", ");
            sb.append("\"extraEnv\": ").append(NixStoreLogic.jsonStr(ov.extraEnv));
            first = false;
        }
        if (ov.compatGlycin != null) {
            if (!first) sb.append(", ");
            sb.append("\"compatGlycin\": ").append(ov.compatGlycin.booleanValue());
            first = false;
        }
        if (ov.compatSandbox != null) {
            if (!first) sb.append(", ");
            sb.append("\"compatSandbox\": ").append(ov.compatSandbox.booleanValue());
            first = false;
        }
        if (ov.scale120 > 0) {
            if (!first) sb.append(", ");
            sb.append("\"scale120\": ").append(DesktopLogic.clampScale120(ov.scale120));
            first = false;
        }
        if (ov.orientation != null && !ov.orientation.isEmpty()) {
            if (!first) sb.append(", ");
            sb.append("\"orientation\": ").append(NixStoreLogic.jsonStr(ov.orientation));
            first = false;
        }
        if (ov.imeMode != null && !ov.imeMode.isEmpty()) {
            if (!first) sb.append(", ");
            sb.append("\"imeMode\": ").append(NixStoreLogic.jsonStr(ov.imeMode));
            first = false;
        }
        if (ov.disableAutoIme) {
            if (!first) sb.append(", ");
            sb.append("\"disableAutoIme\": true");
            first = false;
        }
        if (ov.backMode != null && !ov.backMode.isEmpty()) {
            if (!first) sb.append(", ");
            sb.append("\"backMode\": ").append(NixStoreLogic.jsonStr(ov.backMode));
            first = false;
        }
        String ws = DesktopLogic.normalizeWindowSize(ov.windowSize);
        if (!ws.isEmpty()) {
            if (!first) sb.append(", ");
            sb.append("\"windowSize\": ").append(NixStoreLogic.jsonStr(ws));
            first = false;
        }
        if (ov.recipe != null && !ov.recipe.isEmpty()) {
            if (!first) sb.append(", ");
            sb.append("\"recipe\": ").append(NixStoreLogic.jsonStr(ov.recipe));
            first = false;
        }
        if (ov.hidden) {
            if (!first) sb.append(", ");
            sb.append("\"hidden\": true");
        }
    }

    static TemplateSpec parseTemplateJson(String json) throws IOException {
        if (json == null || json.trim().isEmpty()) throw new IOException(I18n.t(S.tpl_err_json_empty));
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_TEMPLATE_JSON_BYTES) throw new IOException(I18n.t(S.tpl_err_json_too_large));

        NixStoreLogic.JsonStream js = new NixStoreLogic.JsonStream(new ByteArrayInputStream(bytes));
        js.expect('{');
        TemplateSpec spec = new TemplateSpec();
        int schemaVer = -1;

        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("schemaVersion".equals(k)) {
                schemaVer = (int) js.readLongOrSkip();
            } else if ("id".equals(k) && js.peekNonWs() == '"') {
                spec.id = safeTemplateId(js.readString());
            } else if ("name".equals(k) && js.peekNonWs() == '"') {
                spec.name = js.readString().trim();
            } else if ("description".equals(k) && js.peekNonWs() == '"') {
                spec.description = js.readString().trim();
            } else if ("author".equals(k) && js.peekNonWs() == '"') {
                spec.author = js.readString().trim();
            } else if ("builtin".equals(k)) {
                js.readBooleanOrSkip(); /* Never trust serialized builtin flag from external JSON. */
            } else if ("remoteUrl".equals(k) && js.peekNonWs() == '"') {
                spec.remoteUrl = MirrorLogic.normalizeUrl(js.readString());
            } else if ("remoteKind".equals(k) && js.peekNonWs() == '"') {
                String rk = js.readString().trim();
                spec.remoteKind = REMOTE_KIND_ARCHIVE.equals(rk) ? REMOTE_KIND_ARCHIVE
                    : (REMOTE_KIND_JSON.equals(rk) ? REMOTE_KIND_JSON : "");
            } else if ("remoteEtag".equals(k) && js.peekNonWs() == '"') {
                spec.remoteEtag = MirrorLogic.sanitizeHeaderValue(js.readString());
            } else if ("remoteLastModified".equals(k) && js.peekNonWs() == '"') {
                spec.remoteLastModified = MirrorLogic.sanitizeHeaderValue(js.readString());
            } else if ("remoteEntryPath".equals(k) && js.peekNonWs() == '"') {
                String rel = normalizeSafeArchiveRelPath(js.readString());
                spec.remoteEntryPath = rel != null ? rel : "";
            } else if ("updatedAtMs".equals(k)) {
                spec.updatedAtMs = Math.max(0L, js.readLongOrSkip());
            } else if ("packages".equals(k) && js.peekNonWs() == '[') {
                readPackages(js, spec.packages);
            } else if ("sources".equals(k) && js.peekNonWs() == '[') {
                readSources(js, spec.sources);
            } else if ("extraCaches".equals(k) && js.peekNonWs() == '[') {
                readCaches(js, spec.extraCaches);
            } else if ("instance".equals(k) && js.peekNonWs() == '{') {
                readInstanceFields(js, spec);
            } else if ("appOverrides".equals(k) && js.peekNonWs() == '{') {
                readAppOverrides(js, spec.appOverrides);
            } else if ("customApps".equals(k) && js.peekNonWs() == '[') {
                readCustomApps(js, spec.customApps);
            } else if (!tryReadInstanceField(js, k, spec)) {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
        if (schemaVer != SCHEMA_VERSION) {
            throw new IOException(schemaVer < 0
                ? I18n.t(S.tpl_err_schema_missing)
                : I18n.t(S.tpl_err_schema_unsupported, schemaVer));
        }
        if (spec.name.isEmpty()) {
            if (!spec.id.isEmpty()) {
                spec.name = spec.id;
            } else {
                spec.name = I18n.t(S.tpl_unnamed);
                spec.nameWasDefaulted = true;
            }
        }
        if (spec.id.isEmpty() || isBuiltinId(spec.id)) {
            spec.id = safeTemplateId(spec.name);
            if (isBuiltinId(spec.id)) spec.id = "";
        }
        return spec;
    }

    private static Boolean readNullableBool(NixStoreLogic.JsonStream js) throws IOException {
        int b = js.peekNonWs();
        if (b == 't' || b == 'f') return js.readBooleanOrSkip();
        js.skipValue(0);
        return null;
    }

    private static void readInstanceFields(NixStoreLogic.JsonStream js, TemplateSpec spec) throws IOException {
        js.expect('{');
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if (!tryReadInstanceField(js, k, spec)) js.skipValue(0);
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
    }

    private static boolean tryReadInstanceField(NixStoreLogic.JsonStream js, String k, TemplateSpec spec) throws IOException {
        if ("username".equals(k)) {
            if (js.peekNonWs() == '"') spec.username = DesktopLogic.sanitizeUsername(js.readString());
            else js.skipValue(0);
            return true;
        }
        if ("fakeRoot".equals(k)) {
            spec.fakeRoot = readNullableBool(js);
            return true;
        }
        if ("lang".equals(k)) {
            if (js.peekNonWs() == '"') spec.lang = DesktopLogic.sanitizeLang(js.readString());
            else js.skipValue(0);
            return true;
        }
        if ("zink".equals(k)) {
            spec.zink = readNullableBool(js);
            return true;
        }
        if ("compatGlycin".equals(k)) {
            spec.compatGlycin = readNullableBool(js);
            return true;
        }
        if ("compatSandbox".equals(k)) {
            spec.compatSandbox = readNullableBool(js);
            return true;
        }
        if ("shell".equals(k)) {
            if (js.peekNonWs() == '"') spec.shell = sanitizeShell(js.readString());
            else js.skipValue(0);
            return true;
        }
        if ("scale120".equals(k)) {
            spec.scale120 = DesktopLogic.clampScale120((int) js.readLongOrSkip());
            return true;
        }
        return false;
    }

    private static void readPackages(NixStoreLogic.JsonStream js, List<TemplatePkg> out) throws IOException {
        js.expect('[');
        Set<String> seen = new HashSet<>();
        while (!js.tryConsume(']')) {
            int c = js.peekNonWs();
            if (c == '"') {
                String attr = js.readString();
                TemplatePkg pkg = new TemplatePkg(NixStoreLogic.DEFAULT_SOURCE_ID, attr, false, false, null);
                if (pkg.isValid() && seen.add(pkg.sourceId + "#" + pkg.attr)) out.add(pkg);
            } else if (c == '{') {
                js.expect('{');
                String sid = NixStoreLogic.DEFAULT_SOURCE_ID, attr = "";
                boolean unfree = false;
                List<String> systems = new ArrayList<>();
                while (!js.tryConsume('}')) {
                    String k = js.readString();
                    js.expect(':');
                    if ("sourceId".equals(k) && js.peekNonWs() == '"') sid = js.readString();
                    else if ("attr".equals(k) && js.peekNonWs() == '"') attr = js.readString();
                    else if ("allowUnfree".equals(k)) unfree = js.readBooleanOrSkip();
                    else if ("allowLocalBuild".equals(k)) js.readBooleanOrSkip(); /* Never trust allowLocalBuild from external JSON. */
                    else if ("systems".equals(k) && js.peekNonWs() == '[') {
                        js.expect('[');
                        while (!js.tryConsume(']')) {
                            if (js.peekNonWs() == '"') systems.add(js.readString());
                            else js.skipValue(0);
                            if (!js.tryConsume(',')) { js.expect(']'); break; }
                        }
                    } else js.skipValue(0);
                    if (!js.tryConsume(',')) { js.expect('}'); break; }
                }
                String sidTrim = sid != null ? sid.trim() : "";
                String normSid = NixStoreLogic.isValidSourceId(sidTrim) ? sidTrim : NixStoreLogic.DEFAULT_SOURCE_ID;
                String normAttr = NixStoreLogic.stripSystemAttrPrefix(attr != null ? attr.trim() : "");
                boolean localBuild = NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID.equals(normSid)
                    && NixStoreLogic.isTrustedOronixGlueAttr(normAttr);
                TemplatePkg pkg = new TemplatePkg(sid, attr, unfree, localBuild, systems);
                if (pkg.isValid() && seen.add(pkg.sourceId + "#" + pkg.attr)) out.add(pkg);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect(']'); break; }
        }
    }

    private static void readSources(NixStoreLogic.JsonStream js, List<TemplateSource> out) throws IOException {
        js.expect('[');
        Set<String> seen = new HashSet<>();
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
                TemplateSource ts = new TemplateSource(id, name, flakeUrl, indexUrl, strip, cacheId);
                if (ts.isValid() && seen.add(ts.id)) out.add(ts);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect(']'); break; }
        }
    }

    private static void readCaches(NixStoreLogic.JsonStream js, List<TemplateCache> out) throws IOException {
        js.expect('[');
        Set<String> seen = new HashSet<>();
        while (!js.tryConsume(']')) {
            if (js.peekNonWs() == '{') {
                js.expect('{');
                String id = "", name = "", url = "", pubKey = "";
                int prio = 0;
                while (!js.tryConsume('}')) {
                    String k = js.readString();
                    js.expect(':');
                    if ("id".equals(k) && js.peekNonWs() == '"') id = js.readString();
                    else if ("name".equals(k) && js.peekNonWs() == '"') name = js.readString();
                    else if ("url".equals(k) && js.peekNonWs() == '"') url = js.readString();
                    else if ("publicKey".equals(k) && js.peekNonWs() == '"') pubKey = js.readString();
                    else if ("priority".equals(k)) prio = (int) js.readLongOrSkip();
                    else js.skipValue(0);
                    if (!js.tryConsume(',')) { js.expect('}'); break; }
                }
                TemplateCache tc = new TemplateCache(id, name, url, pubKey, prio);
                if (tc.isValid() && seen.add(tc.url)) out.add(tc);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect(']'); break; }
        }
    }

    private static void readAppOverrides(NixStoreLogic.JsonStream js, Map<String, TemplateAppOverride> out) throws IOException {
        js.expect('{');
        while (!js.tryConsume('}')) {
            String appKey = js.readString().trim();
            js.expect(':');
            if (!appKey.isEmpty() && js.peekNonWs() == '{') {
                js.expect('{');
                TemplateAppOverride ov = new TemplateAppOverride();
                while (!js.tryConsume('}')) {
                    String fk = js.readString();
                    js.expect(':');
                    if ("extraArgs".equals(fk) && js.peekNonWs() == '"') ov.extraArgs = js.readString();
                    else if ("extraEnv".equals(fk) && js.peekNonWs() == '"') ov.extraEnv = js.readString();
                    else if ("compatGlycin".equals(fk)) ov.compatGlycin = readNullableBool(js);
                    else if ("compatSandbox".equals(fk)) ov.compatSandbox = readNullableBool(js);
                    else if ("scale120".equals(fk)) ov.scale120 = DesktopLogic.clampScale120((int) js.readLongOrSkip());
                    else if ("orientation".equals(fk) && js.peekNonWs() == '"') ov.orientation = DesktopLogic.normalizeOrientation(js.readString());
                    else if ("imeMode".equals(fk) && js.peekNonWs() == '"') ov.imeMode = DesktopLogic.normalizeImeModeOverride(js.readString());
                    else if ("disableAutoIme".equals(fk)) ov.disableAutoIme = js.readBooleanOrSkip();
                    else if ("backMode".equals(fk) && js.peekNonWs() == '"') ov.backMode = DesktopLogic.normalizeBackModeOverride(js.readString());
                    else if ("windowSize".equals(fk) && js.peekNonWs() == '"') ov.windowSize = DesktopLogic.normalizeWindowSize(js.readString());
                    else if ("recipe".equals(fk) && js.peekNonWs() == '"') ov.recipe = DesktopLogic.normalizeRecipeOverride(js.readString());
                    else if ("hidden".equals(fk)) ov.hidden = js.readBooleanOrSkip();
                    else js.skipValue(0);
                    if (!js.tryConsume(',')) { js.expect('}'); break; }
                }
                if (!ov.isEmpty()) out.put(appKey, ov);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
    }

    private static void readCustomApps(NixStoreLogic.JsonStream js, List<TemplateCustomApp> out) throws IOException {
        js.expect('[');
        Set<String> seen = new HashSet<>();
        while (!js.tryConsume(']')) {
            if (js.peekNonWs() == '{') {
                js.expect('{');
                String key = "", name = "", exec = "", workDir = "";
                boolean terminal = false;
                while (!js.tryConsume('}')) {
                    String fk = js.readString();
                    js.expect(':');
                    if ("key".equals(fk) && js.peekNonWs() == '"') key = js.readString();
                    else if ("name".equals(fk) && js.peekNonWs() == '"') name = js.readString();
                    else if ("exec".equals(fk) && js.peekNonWs() == '"') exec = js.readString();
                    else if ("workDir".equals(fk) && js.peekNonWs() == '"') workDir = js.readString();
                    else if ("terminal".equals(fk)) terminal = js.readBooleanOrSkip();
                    else js.skipValue(0);
                    if (!js.tryConsume(',')) { js.expect('}'); break; }
                }
                TemplateCustomApp ca = new TemplateCustomApp(key, name, exec, terminal, workDir);
                if (ca.isValid() && seen.add(ca.key)) out.add(ca);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect(']'); break; }
        }
    }
}
