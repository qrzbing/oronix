package today.honkai.oronix.template;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.NixCommonLogic;
import today.honkai.oronix.display.ViewportLayoutLogic;
import today.honkai.oronix.distro.DesktopEntryLogic;
import today.honkai.oronix.input.ImePolicyLogic;
import today.honkai.oronix.store.NixStoreLogic;

/** Pure-JVM official presets catalog model, JSON parser, and package/cache filtering helpers (zero Android deps). */
public final class TemplateLogic {
    static final int SCHEMA_VERSION = 1;
    public static final String BUILTIN_ID_MINIMAL = BuiltinTemplates.ID_MINIMAL;
    public static final String PRESET_ID_STARTER = "starter-desktop";
    public static final String SIZE_TIER_LIGHT = "light";
    public static final String SIZE_TIER_MEDIUM = "medium";
    public static final String SIZE_TIER_LARGE = "large";
    private static final List<String> QUICK_START_IDS = Collections.unmodifiableList(Arrays.asList(
        PRESET_ID_STARTER, "dev-workspace", "creative-suite", "gpu-benchmark"));
    static final String CATALOG_URL = NixStoreLogic.ORONIX_PACKAGES_RAW_BASE + "/templates/index.json";
    static final int MAX_CATALOG_JSON_BYTES = 2 * 1024 * 1024;
    static final int MAX_CATALOG_PRESETS = 64;
    static final int MAX_PRESET_PACKAGES = 32;
    static final int MAX_PRESET_OVERRIDES = 64;
    static final int MAX_PRESET_CUSTOM_APPS = 32;

    private static final String OFFICIAL_AUTHOR = "Oronix";

    private TemplateLogic() {}

    static final class TemplatePkg {
        final String sourceId;
        final String attr;
        final boolean allowUnfree;
        final boolean allowLocalBuild;
        final List<String> systems;

        TemplatePkg(String sourceId, String attr, boolean allowUnfree, boolean allowLocalBuild, List<String> systems) {
            this(sourceId, attr, allowUnfree, allowLocalBuild, systems, false);
        }

        TemplatePkg(String sourceId, String attr, boolean allowUnfree, boolean allowLocalBuild,
                    List<String> systems, boolean allowCustomSourceId) {
            String sid = sourceId != null ? sourceId.trim() : "";
            boolean isBuiltin = NixStoreLogic.isBuiltinSourceId(sid);
            boolean allowed = isBuiltin || (allowCustomSourceId && TemplateSourceLogic.isValidPackageSourceId(sid));
            this.sourceId = allowed ? sid : "";
            String rawAttr = attr != null ? attr.trim() : "";
            this.attr = NixStoreLogic.stripSystemAttrPrefix(rawAttr);
            this.allowUnfree = allowUnfree;
            this.allowLocalBuild = allowLocalBuild
                && isBuiltin
                && NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID.equals(this.sourceId)
                && NixStoreLogic.isTrustedOronixGlueAttr(this.attr);
            this.systems = sanitizeSystems(systems);
        }

        boolean isValid() {
            return !sourceId.isEmpty()
                && TemplateSourceLogic.isValidPackageSourceId(sourceId)
                && NixStoreLogic.isValidAttr(attr);
        }

        boolean supportsSystem(String nixSystem) {
            if (systems.isEmpty()) return true;
            return nixSystem != null && !nixSystem.isEmpty() && systems.contains(nixSystem);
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
        String imeAutoPopup = "";
        String hwKbdMode = "";
        String hwKbdAutoShow = "";
        String floatingBtnMode = "";
        String imeDismissPolicy = "";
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
                && (imeAutoPopup == null || imeAutoPopup.isEmpty())
                && (hwKbdMode == null || hwKbdMode.isEmpty())
                && (hwKbdAutoShow == null || hwKbdAutoShow.isEmpty())
                && (floatingBtnMode == null || floatingBtnMode.isEmpty())
                && (imeDismissPolicy == null || imeDismissPolicy.isEmpty())
                && (backMode == null || backMode.isEmpty())
                && (windowSize == null || windowSize.isEmpty())
                && (recipe == null || recipe.isEmpty())
                && !hidden;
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

    public static final class TemplateSpec {
        int schemaVersion = SCHEMA_VERSION;
        public String id = "";
        public String name = "";
        public String description = "";
        String author = OFFICIAL_AUTHOR;
        public String suggestedName = "";
        public String sizeTier = "";
        String flakeAttr = "";
        boolean builtin;
        public String sourceId = TemplateSourceLogic.OFFICIAL_SOURCE_ID;
        public String sourceName = "";
        public boolean official = true;
        boolean allowVerifiedOronixGlue;
        public final List<String> systems = new ArrayList<>();
        final List<TemplatePkg> packages = new ArrayList<>();
        final List<String> strippedDangerousEnvKeys = new ArrayList<>();

        /* Optional portable instance settings. */
        public String baseProfile = "";
        public String extraEnv = "";
        public String username = "";
        public Boolean fakeRoot;
        String lang = "";
        Boolean zink;
        Boolean compatGlycin;
        Boolean compatSandbox;
        String shell = "";
        int scale120;
        final Map<String, TemplateAppOverride> appOverrides = new LinkedHashMap<>();
        final List<TemplateCustomApp> customApps = new ArrayList<>();

        public boolean supportsSystem(String nixSystem) {
            if (systems.isEmpty()) return true;
            return nixSystem != null && !nixSystem.isEmpty() && systems.contains(nixSystem);
        }

        public boolean hasBaseInstanceSettings() {
            return (baseProfile != null && !baseProfile.isEmpty())
                || (extraEnv != null && !extraEnv.trim().isEmpty())
                || (lang != null && !lang.isEmpty())
                || zink != null || compatGlycin != null || compatSandbox != null
                || (shell != null && !shell.isEmpty())
                || scale120 > 0;
        }

        public boolean hasAppCustomizations() {
            return !appOverrides.isEmpty() || !customApps.isEmpty();
        }

        public boolean hasPortableSettings() {
            return hasBaseInstanceSettings() || hasAppCustomizations();
        }

        public boolean hasAnythingToApply() {
            return !packages.isEmpty() || hasPortableSettings();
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

    private static List<String> sanitizeSystems(List<String> raw) {
        if (raw == null || raw.isEmpty()) return Collections.emptyList();
        LinkedHashSet<String> clean = new LinkedHashSet<>();
        for (String s : raw) {
            if (s == null) continue;
            String t = s.trim();
            if (t.isEmpty() || t.length() > 64 || !t.contains("-")) continue;
            boolean ok = true;
            for (int i = 0; i < t.length(); i++) {
                char c = t.charAt(i);
                if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_')) {
                    ok = false;
                    break;
                }
            }
            if (ok) clean.add(t);
        }
        return clean.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(clean));
    }

    private static String sanitizeShortText(String raw, int maxLen) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder();
        String s = raw.trim();
        for (int i = 0; i < s.length() && sb.length() < maxLen; i++) {
            char c = s.charAt(i);
            if (c >= 0x20 && c != 0x7f) sb.append(c);
        }
        return sb.toString().trim();
    }

    public static String normalizeSizeTier(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (SIZE_TIER_LIGHT.equals(s) || SIZE_TIER_MEDIUM.equals(s) || SIZE_TIER_LARGE.equals(s)) {
            return s;
        }
        return "";
    }

    /** Parses an optional preset baseProfile field ({@code "desktop"} / {@code "cli"}), or {@code ""} if absent/invalid. */
    public static String parseOptionalBaseProfile(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (GuestConfigLogic.BASE_PROFILE_DESKTOP.equals(s)) return GuestConfigLogic.BASE_PROFILE_DESKTOP;
        if (GuestConfigLogic.BASE_PROFILE_CLI.equals(s)) return GuestConfigLogic.BASE_PROFILE_CLI;
        return "";
    }

    /** Incrementally merges safe {@code extraEnv} lines into an instance's existing {@code extraEnv} text. */
    public static String mergeExtraEnv(String existing, String incoming) {
        String inc = incoming != null ? incoming.trim() : "";
        String cur = existing != null ? existing : "";
        if (inc.isEmpty()) return cur;
        if (cur.trim().isEmpty()) return inc;
        Set<String> seenLines = new HashSet<>();
        StringBuilder out = new StringBuilder();
        for (String line : cur.split("\\r?\\n")) {
            String t = line.trim();
            if (!t.isEmpty()) seenLines.add(t);
            if (out.length() > 0) out.append('\n');
            out.append(line);
        }
        for (String line : inc.split("\\r?\\n")) {
            String t = line.trim();
            if (t.isEmpty() || seenLines.contains(t)) continue;
            seenLines.add(t);
            if (out.length() > 0) out.append('\n');
            out.append(t);
        }
        return out.toString();
    }

    public static String formatSizeTierLabel(String sizeTier) {
        String norm = normalizeSizeTier(sizeTier);
        if (SIZE_TIER_LIGHT.equals(norm)) return I18n.t(S.tpl_size_light);
        if (SIZE_TIER_MEDIUM.equals(norm)) return I18n.t(S.tpl_size_medium);
        if (SIZE_TIER_LARGE.equals(norm)) return I18n.t(S.tpl_size_large);
        return "";
    }

    /**
     * Selects the default preset ID for CreateInstance:
     * {@code starter-desktop} if present and supported on {@code nixSystem},
     * else the first non-minimal official preset supported on {@code nixSystem},
     * else {@link BuiltinTemplates#ID_MINIMAL}.
     */
    public static String selectDefaultPresetId(List<TemplateSpec> presets, String nixSystem) {
        String firstSupported = "";
        if (presets != null) {
            for (TemplateSpec spec : presets) {
                if (spec == null || !spec.official || spec.id.isEmpty() || BuiltinTemplates.isMinimalId(spec.id)) continue;
                if (!spec.supportsSystem(nixSystem)) continue;
                if (PRESET_ID_STARTER.equals(spec.id)) return spec.id;
                if (firstSupported.isEmpty()) firstSupported = spec.id;
            }
        }
        return !firstSupported.isEmpty() ? firstSupported : BuiltinTemplates.ID_MINIMAL;
    }

    /**
     * Picks up to {@code limit} curated quick-start official presets supported on {@code nixSystem},
     * preferring starter-desktop, dev-workspace, creative-suite, and gpu-benchmark with graceful fallback.
     */
    public static List<TemplateSpec> selectQuickStartPresets(List<TemplateSpec> presets,
                                                             String nixSystem, int limit) {
        if (presets == null || presets.isEmpty() || limit <= 0) return Collections.emptyList();
        Map<String, TemplateSpec> byId = new LinkedHashMap<>();
        for (TemplateSpec spec : presets) {
            if (spec == null || !spec.official || spec.id.isEmpty() || BuiltinTemplates.isMinimalId(spec.id)) continue;
            if (!spec.supportsSystem(nixSystem)) continue;
            byId.putIfAbsent(spec.id, spec);
        }
        List<TemplateSpec> out = new ArrayList<>(Math.min(limit, byId.size()));
        Set<String> picked = new HashSet<>();
        for (String id : QUICK_START_IDS) {
            if (out.size() >= limit) break;
            TemplateSpec spec = byId.get(id);
            if (spec != null && picked.add(spec.id)) out.add(spec);
        }
        for (TemplateSpec spec : byId.values()) {
            if (out.size() >= limit) break;
            if (picked.add(spec.id)) out.add(spec);
        }
        return out;
    }

    /**
     * Returns true when a preflighted package is green-light eligible:
     * zero error, zero unfree consent required, non-truncated, and either a pure binary cache hit
     * or an official allowlisted zero-compile Oronix glue build.
     */
    public static boolean isGreenLightItem(TemplatePkg pkg, NixStoreLogic.DryRunPlan plan,
                                           boolean requiresUnfreeConsent, boolean verifiedOronixGlue) {
        if (pkg == null || !pkg.isValid() || plan == null) return false;
        if (requiresUnfreeConsent || pkg.allowUnfree || plan.unfreeBlocked) return false;
        if (!plan.error.isEmpty() || plan.truncated) return false;
        if (plan.toBuild.isEmpty()) return plan.isCacheHit();
        return pkg.allowLocalBuild && verifiedOronixGlue
            && NixStoreLogic.isOnlyOronixGlueBuilds(plan.toBuild);
    }

    /**
     * Determines whether a preset installation can skip the intermediate preflight confirmation dialog
     * and proceed directly into installation. Non-official presets NEVER auto-install.
     */
    public static boolean isGreenLightAutoInstall(boolean isOfficial,
                                                  boolean isNewInstance,
                                                  int totalToInstall,
                                                  int greenLightReadyCount,
                                                  int unfreeCount,
                                                  int needsBuildCount,
                                                  int errorCount,
                                                  int skippedUnsupportedCount,
                                                  boolean hasBlockingWarnings) {
        return isOfficial
            && isNewInstance
            && totalToInstall > 0
            && greenLightReadyCount == totalToInstall
            && unfreeCount == 0
            && needsBuildCount == 0
            && errorCount == 0
            && skippedUnsupportedCount == 0
            && !hasBlockingWarnings;
    }

    /** Official-preset convenience overload for {@link #isGreenLightAutoInstall(boolean, boolean, int, int, int, int, int, int, boolean)}. */
    public static boolean isGreenLightAutoInstall(boolean isNewInstance,
                                                  int totalToInstall,
                                                  int greenLightReadyCount,
                                                  int unfreeCount,
                                                  int needsBuildCount,
                                                  int errorCount,
                                                  int skippedUnsupportedCount,
                                                  boolean hasBlockingWarnings) {
        return isGreenLightAutoInstall(true, isNewInstance, totalToInstall, greenLightReadyCount,
            unfreeCount, needsBuildCount, errorCount, skippedUnsupportedCount, hasBlockingWarnings);
    }

    /**
     * Returns true when a completed green-light auto-install on a newly-created instance
     * can show a concise Toast instead of the blocking completion summary dialog.
     */
    public static boolean shouldSkipSummaryDialog(boolean greenLightAutoInstall,
                                                  boolean cancelled,
                                                  int succeededCount,
                                                  int failedCount,
                                                  int skippedCount) {
        return greenLightAutoInstall
            && !cancelled
            && succeededCount > 0
            && failedCount == 0
            && skippedCount == 0;
    }

    /**
     * Returns true when a newly created instance may apply package-dependent app customizations
     * immediately before preflight (only for settings-only presets with no packages).
     */
    public static boolean shouldApplyAppCustomizationsImmediately(TemplateSpec template,
                                                                  boolean isNewInstance) {
        return isNewInstance
            && template != null
            && template.packages.isEmpty()
            && template.hasAppCustomizations();
    }

    /**
     * Returns true when package-dependent app customizations ({@code appOverrides} / {@code customApps})
     * may be applied on the "no missing packages" path. Settings-only presets always qualify;
     * package presets require at least one supported package to already be installed so
     * all-unsupported-architecture presets never inject broken launchers.
     */
    public static boolean shouldApplyAppCustomizationsWhenNoMissing(TemplateSpec template,
                                                                    int alreadyInstalledCount) {
        if (template == null || !template.hasAppCustomizations()) return false;
        return template.packages.isEmpty() || alreadyInstalledCount > 0;
    }

    /**
     * Returns true when deferred app customizations ({@code appOverrides} / {@code customApps})
     * should be applied after a batch install (or retry) pass completes.
     */
    public static boolean shouldApplyAppCustomizationsAfterBatch(TemplateSpec template,
                                                                 boolean wantAppCustomizations,
                                                                 boolean alreadyApplied,
                                                                 int succeededCount,
                                                                 int alreadyInstalledCount) {
        if (!wantAppCustomizations || alreadyApplied) return false;
        if (template == null || !template.hasAppCustomizations()) return false;
        return succeededCount > 0 || alreadyInstalledCount > 0;
    }

    /**
     * Returns true when the preflight confirmation dialog for an existing instance should show
     * the "Also merge template instance settings" checkbox.
     */
    public static boolean shouldShowMergeSettingsCheckbox(TemplateSpec template,
                                                          boolean isNewInstance,
                                                          int readyCount,
                                                          int unfreeCount,
                                                          int alreadyInstalledCount) {
        if (isNewInstance || template == null) return false;
        if (template.hasBaseInstanceSettings()) return true;
        return template.hasAppCustomizations()
            && (readyCount > 0 || unfreeCount > 0 || alreadyInstalledCount > 0);
    }

    /**
     * Returns true when "Merge Settings Only" can run with 0 packages queued for install:
     * requires either base instance settings or eligible app customizations (at least one
     * preset package already installed).
     */
    public static boolean canMergeSettingsWithoutInstall(TemplateSpec template,
                                                         int alreadyInstalledCount) {
        if (template == null) return false;
        return template.hasBaseInstanceSettings()
            || shouldApplyAppCustomizationsWhenNoMissing(template, alreadyInstalledCount);
    }

    /**
     * Returns true when merging settings in the preflight confirmation dialog will include
     * package-dependent app customizations (either immediately because packages are already
     * installed, or deferred until batch install succeeds because {@code selectedInstallCount > 0}).
     */
    public static boolean willMergeIncludeAppCustomizations(TemplateSpec template,
                                                            int selectedInstallCount,
                                                            int alreadyInstalledCount) {
        if (template == null || !template.hasAppCustomizations()) return false;
        return template.packages.isEmpty() || selectedInstallCount > 0 || alreadyInstalledCount > 0;
    }

    /* ======================== PACKAGE & CACHE FILTERING ======================== */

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

    /**
     * Finds currently disabled binary caches linked to built-in sources referenced by this preset's
     * packages (e.g. {@code oronix-packages} / {@code qrzbing-nur-packages} -> {@code honkai}).
     */
    static List<MirrorLogic.ExtraCacheSpec> collectDisabledLinkedCaches(TemplateSpec template,
                                                                        String nixSystem,
                                                                        List<NixStoreLogic.SourceSpec> curSources,
                                                                        List<MirrorLogic.ExtraCacheSpec> curCaches) {
        List<MirrorLogic.ExtraCacheSpec> out = new ArrayList<>();
        if (template == null || curSources == null || curCaches == null) return out;
        Map<String, NixStoreLogic.SourceSpec> sourceById = new HashMap<>();
        for (NixStoreLogic.SourceSpec s : curSources) {
            if (s != null && !s.id.isEmpty()) sourceById.put(s.id, s);
        }
        Set<String> seenIds = new HashSet<>();
        List<TemplatePkg> pkgs = (nixSystem != null && !nixSystem.isEmpty())
            ? filterPackagesForSystem(template.packages, nixSystem).supported
            : template.packages;
        for (TemplatePkg pkg : pkgs) {
            if (pkg == null || !pkg.isValid()) continue;
            NixStoreLogic.SourceSpec spec = sourceById.get(pkg.sourceId);
            if (spec == null || spec.cacheId.isEmpty()) continue;
            MirrorLogic.ExtraCacheSpec cache = MirrorLogic.findExtraCacheById(curCaches, spec.cacheId);
            if (cache == null || cache.enabled || cache.url.isEmpty() || !MirrorLogic.isValidPublicKey(cache.publicKey)) {
                continue;
            }
            if (seenIds.add(cache.id)) out.add(cache);
        }
        return out;
    }

    /** Formats a concise package summary shared by Presets browser, CreateInstance, and InstanceDetail. */
    public static String formatPackageSummary(TemplateSpec spec) {
        if (spec == null || spec.packages.isEmpty()) return I18n.t(S.tpl_summary_zero);
        int n = spec.packages.size();
        StringBuilder sb = new StringBuilder();
        int show = Math.min(3, n);
        for (int i = 0; i < show; i++) {
            if (i > 0) sb.append(", ");
            sb.append(spec.packages.get(i).attr);
        }
        String listStr = n > show ? I18n.t(S.tpl_summary_more, sb.toString()) : sb.toString();
        return I18n.p(S.tpl_summary_some_one, S.tpl_summary_some_other, n, n, listStr);
    }

    /**
     * Creates a filtered copy of {@code src}, optionally omitting custom app launchers and/or
     * custom environment variables &amp; CLI arguments (used after third-party preset security review).
     */
    public static TemplateSpec copySpecWithOptions(TemplateSpec src,
                                                   boolean includeCustomApps,
                                                   boolean includeExtraEnvAndArgs) {
        if (src == null) return null;
        TemplateSpec dst = new TemplateSpec();
        dst.schemaVersion = src.schemaVersion;
        dst.id = src.id;
        dst.name = src.name;
        dst.description = src.description;
        dst.author = src.author;
        dst.suggestedName = src.suggestedName;
        dst.sizeTier = src.sizeTier;
        dst.flakeAttr = src.flakeAttr;
        dst.builtin = src.builtin;
        dst.sourceId = src.sourceId;
        dst.sourceName = src.sourceName;
        dst.official = src.official;
        dst.systems.addAll(src.systems);
        for (TemplatePkg pkg : src.packages) {
            if (pkg == null || !pkg.isValid()) continue;
            dst.packages.add(new TemplatePkg(
                pkg.sourceId, pkg.attr, pkg.allowUnfree,
                src.official && pkg.allowLocalBuild, pkg.systems, !src.official));
        }
        dst.strippedDangerousEnvKeys.addAll(src.strippedDangerousEnvKeys);

        dst.baseProfile = src.baseProfile;
        dst.extraEnv = includeExtraEnvAndArgs
            ? GuestConfigLogic.filterSafeExtraEnv(src.extraEnv) : "";
        dst.username = src.username;
        dst.fakeRoot = src.fakeRoot;
        dst.lang = src.lang;
        dst.zink = src.zink;
        dst.compatGlycin = src.compatGlycin;
        dst.compatSandbox = src.compatSandbox;
        dst.shell = src.shell;
        dst.scale120 = src.scale120;

        for (Map.Entry<String, TemplateAppOverride> e : src.appOverrides.entrySet()) {
            String appKey = e.getKey();
            TemplateAppOverride ov = e.getValue();
            if (appKey == null || appKey.isEmpty() || ov == null) continue;
            TemplateAppOverride copy = new TemplateAppOverride();
            copy.extraArgs = includeExtraEnvAndArgs && ov.extraArgs != null ? ov.extraArgs : "";
            copy.extraEnv = includeExtraEnvAndArgs
                ? (src.official ? (ov.extraEnv != null ? ov.extraEnv : "") : GuestConfigLogic.filterSafeExtraEnv(ov.extraEnv))
                : "";
            copy.compatGlycin = ov.compatGlycin;
            copy.compatSandbox = ov.compatSandbox;
            copy.scale120 = ov.scale120;
            copy.orientation = ov.orientation;
            copy.imeMode = ov.imeMode;
            copy.disableAutoIme = ov.disableAutoIme;
            copy.backMode = ov.backMode;
            copy.windowSize = ov.windowSize;
            copy.recipe = ov.recipe;
            copy.hidden = ov.hidden;
            if (!copy.isEmpty()) dst.appOverrides.put(appKey, copy);
        }

        if (includeCustomApps) {
            for (TemplateCustomApp ca : src.customApps) {
                if (ca != null && ca.isValid()) {
                    dst.customApps.add(new TemplateCustomApp(ca.key, ca.name, ca.exec, ca.terminal, ca.workDir));
                }
            }
        }
        return dst;
    }

    /* ======================== OFFICIAL & CUSTOM CATALOG JSON PARSERS ======================== */

    /**
     * Parses {@code presets-index.json} from official {@code github:qrzbing/oronix-packages}
     * into validated {@link TemplateSpec} entries localized for {@code preferChinese}.
     */
    static List<TemplateSpec> parseCatalogJson(String json, boolean preferChinese) throws IOException {
        return parseCatalogInternal(json, preferChinese, null, null);
    }

    /**
     * Parses a third-party template catalog JSON under strict security isolation:
     * scoped preset IDs ({@code <sourceId>:<rawId>}), {@code official = false},
     * unconditional {@code allowLocalBuild = false}, dangerous env stripping across both
     * {@code instance.extraEnv} and {@code appOverrides.*.extraEnv}, and package {@code sourceId}
     * restricted to built-in sources plus user-configured {@code knownSourceIds}.
     */
    public static List<TemplateSpec> parseCustomCatalogJson(String json, boolean preferChinese,
                                                            TemplateSourceLogic.TemplateSourceSpec source,
                                                            Set<String> knownSourceIds) throws IOException {
        if (source == null || !source.isValidCustom()) {
            throw new IOException(I18n.t(S.tpl_err_custom_catalog_invalid));
        }
        return parseCatalogInternal(json, preferChinese, source, knownSourceIds);
    }

    private static List<TemplateSpec> parseCatalogInternal(String json, boolean preferChinese,
                                                           TemplateSourceLogic.TemplateSourceSpec customSource,
                                                           Set<String> knownSourceIds) throws IOException {
        boolean official = customSource == null;
        if (json == null || json.trim().isEmpty()) throw new IOException(I18n.t(S.tpl_err_json_empty));
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_CATALOG_JSON_BYTES) throw new IOException(I18n.t(S.tpl_err_json_too_large));

        NixStoreLogic.JsonStream js = new NixStoreLogic.JsonStream(new ByteArrayInputStream(bytes));
        js.expect('{');
        int schemaVer = -1;
        boolean hasPresets = false;
        List<TemplateSpec> presets = new ArrayList<>();

        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("schemaVersion".equals(k)) {
                schemaVer = (int) js.readLongOrSkip();
            } else if ("flakeRepo".equals(k)) {
                if (official) {
                    if (js.peekNonWs() == '"') {
                        String flakeRepo = NixStoreLogic.normalizeFlakeUrl(js.readString());
                        if (!NixCommonLogic.isOfficialOronixPackagesFlakeUrl(flakeRepo)) {
                            throw new IOException(I18n.t(S.tpl_err_catalog_invalid));
                        }
                    } else {
                        throw new IOException(I18n.t(S.tpl_err_catalog_invalid));
                    }
                } else {
                    js.skipValue(0);
                }
            } else if ("presets".equals(k) && js.peekNonWs() == '[') {
                hasPresets = true;
                readCatalogPresets(js, preferChinese, customSource, knownSourceIds, presets);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) {
                js.expect('}');
                break;
            }
        }
        if (js.peekNonWs() >= 0) {
            throw new IOException(I18n.t(official ? S.tpl_err_catalog_invalid : S.tpl_err_custom_catalog_invalid));
        }
        if (schemaVer != SCHEMA_VERSION) {
            throw new IOException(schemaVer < 0
                ? I18n.t(S.tpl_err_schema_missing)
                : I18n.t(S.tpl_err_schema_unsupported, schemaVer));
        }
        if (!hasPresets || presets.isEmpty()) {
            throw new IOException(I18n.t(official ? S.tpl_err_catalog_invalid : S.tpl_err_custom_catalog_invalid));
        }
        return presets;
    }

    private static void readCatalogPresets(NixStoreLogic.JsonStream js, boolean preferChinese,
                                           TemplateSourceLogic.TemplateSourceSpec customSource,
                                           Set<String> knownSourceIds,
                                           List<TemplateSpec> out) throws IOException {
        js.expect('[');
        Set<String> seenIds = new HashSet<>();
        while (!js.tryConsume(']')) {
            if (js.peekNonWs() == '{' && out.size() < MAX_CATALOG_PRESETS) {
                TemplateSpec spec = readCatalogPreset(js, preferChinese, customSource, knownSourceIds);
                if (spec != null && !spec.id.isEmpty() && !BuiltinTemplates.isMinimalId(spec.id)
                        && seenIds.add(spec.id)) {
                    out.add(spec);
                }
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect(']'); break; }
        }
    }

    private static TemplateSpec readCatalogPreset(NixStoreLogic.JsonStream js, boolean preferChinese,
                                                  TemplateSourceLogic.TemplateSourceSpec customSource,
                                                  Set<String> knownSourceIds) throws IOException {
        boolean official = customSource == null;
        js.expect('{');
        TemplateSpec spec = new TemplateSpec();
        spec.official = official;
        spec.builtin = official;
        spec.sourceId = official ? TemplateSourceLogic.OFFICIAL_SOURCE_ID : customSource.id;
        spec.sourceName = official ? TemplateSourceLogic.OFFICIAL_SOURCE_NAME : customSource.name;
        spec.author = official ? OFFICIAL_AUTHOR : customSource.name;
        boolean validId = false;
        String rawSafeId = "";
        int[] pkgRawCount = { 0 };
        List<TemplatePkg> rawPkgs = new ArrayList<>();

        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("id".equals(k) && js.peekNonWs() == '"') {
                String raw = js.readString().trim();
                String safe = safeTemplateId(raw);
                validId = !safe.isEmpty() && safe.equals(raw) && !BuiltinTemplates.isMinimalId(safe);
                rawSafeId = validId ? safe : "";
            } else if ("name".equals(k)) {
                spec.name = sanitizeShortText(readLocalizedText(js, preferChinese), 200);
            } else if ("description".equals(k)) {
                spec.description = sanitizeShortText(readLocalizedText(js, preferChinese), 1000);
            } else if ("author".equals(k) && !official && js.peekNonWs() == '"') {
                String a = sanitizeShortText(js.readString(), 80);
                if (!a.isEmpty()) spec.author = a;
            } else if ("suggestedName".equals(k) && js.peekNonWs() == '"') {
                spec.suggestedName = sanitizeShortText(js.readString(), 64);
            } else if ("sizeTier".equals(k) && js.peekNonWs() == '"') {
                spec.sizeTier = normalizeSizeTier(js.readString());
            } else if ("baseProfile".equals(k) && js.peekNonWs() == '"') {
                String bp = parseOptionalBaseProfile(js.readString());
                if (!bp.isEmpty()) spec.baseProfile = bp;
            } else if ("systems".equals(k) && js.peekNonWs() == '[') {
                spec.systems.clear();
                spec.systems.addAll(readSystemsArray(js));
            } else if ("flakeAttr".equals(k) && js.peekNonWs() == '"') {
                String attr = NixStoreLogic.stripSystemAttrPrefix(js.readString().trim());
                if (NixStoreLogic.isValidAttr(attr)) spec.flakeAttr = attr;
            } else if ("packages".equals(k) && js.peekNonWs() == '[') {
                readPackages(js, rawPkgs, pkgRawCount, official, knownSourceIds);
            } else if ("instance".equals(k) && js.peekNonWs() == '{') {
                readInstanceFields(js, spec, official);
            } else if ("appOverrides".equals(k) && js.peekNonWs() == '{') {
                readAppOverrides(js, spec, official);
            } else if ("customApps".equals(k) && js.peekNonWs() == '[') {
                readCustomApps(js, spec.customApps);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }

        if (!validId) return null;
        spec.id = official ? rawSafeId : TemplateSourceLogic.scopePresetId(customSource.id, rawSafeId);
        if (spec.id.isEmpty()) return null;
        if (pkgRawCount[0] > 0 && rawPkgs.isEmpty()) return null;

        for (TemplatePkg pkg : rawPkgs) {
            if (pkg.systems.isEmpty() && !spec.systems.isEmpty()) {
                spec.packages.add(new TemplatePkg(pkg.sourceId, pkg.attr, pkg.allowUnfree,
                    official && pkg.allowLocalBuild, spec.systems, !official));
            } else {
                spec.packages.add(pkg);
            }
        }
        if (!spec.hasAnythingToApply()) return null;
        if (spec.name.isEmpty()) spec.name = rawSafeId;
        return spec;
    }

    private static String readLocalizedText(NixStoreLogic.JsonStream js, boolean preferChinese) throws IOException {
        int b = js.peekNonWs();
        if (b == '"') return js.readString().trim();
        if (b != '{') {
            js.skipValue(0);
            return "";
        }
        js.expect('{');
        String en = "", zhCn = "", zhAny = "", first = "";
        while (!js.tryConsume('}')) {
            String langKey = js.readString().trim();
            js.expect(':');
            if (js.peekNonWs() == '"') {
                String val = js.readString().trim();
                if (!val.isEmpty()) {
                    if (first.isEmpty()) first = val;
                    if ("en".equalsIgnoreCase(langKey)) en = val;
                    else if ("zh-CN".equalsIgnoreCase(langKey)) zhCn = val;
                    else if (zhAny.isEmpty() && ("zh".equalsIgnoreCase(langKey)
                            || langKey.toLowerCase(Locale.ROOT).startsWith("zh-"))) {
                        zhAny = val;
                    }
                }
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
        if (preferChinese) {
            if (!zhCn.isEmpty()) return zhCn;
            if (!zhAny.isEmpty()) return zhAny;
        }
        return !en.isEmpty() ? en : first;
    }

    private static List<String> readSystemsArray(NixStoreLogic.JsonStream js) throws IOException {
        js.expect('[');
        List<String> raw = new ArrayList<>();
        while (!js.tryConsume(']')) {
            if (js.peekNonWs() == '"' && raw.size() < 16) raw.add(js.readString());
            else js.skipValue(0);
            if (!js.tryConsume(',')) { js.expect(']'); break; }
        }
        return sanitizeSystems(raw);
    }

    private static Boolean readNullableBool(NixStoreLogic.JsonStream js) throws IOException {
        int b = js.peekNonWs();
        if (b == 't' || b == 'f') return js.readBooleanOrSkip();
        js.skipValue(0);
        return null;
    }

    private static void readInstanceFields(NixStoreLogic.JsonStream js, TemplateSpec spec,
                                           boolean official) throws IOException {
        js.expect('{');
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("username".equals(k) && js.peekNonWs() == '"') {
                spec.username = GuestConfigLogic.sanitizeUsername(js.readString());
            } else if ("baseProfile".equals(k) && js.peekNonWs() == '"') {
                String bp = parseOptionalBaseProfile(js.readString());
                if (!bp.isEmpty()) spec.baseProfile = bp;
            } else if ("extraEnv".equals(k) && js.peekNonWs() == '"') {
                String rawEnv = js.readString();
                if (!official) {
                    TemplateSourceLogic.collectDangerousEnvKeys(rawEnv, spec.strippedDangerousEnvKeys);
                }
                spec.extraEnv = GuestConfigLogic.filterSafeExtraEnv(rawEnv);
            } else if ("fakeRoot".equals(k)) {
                spec.fakeRoot = readNullableBool(js);
            } else if ("lang".equals(k) && js.peekNonWs() == '"') {
                spec.lang = GuestConfigLogic.sanitizeLang(js.readString());
            } else if ("zink".equals(k)) {
                spec.zink = readNullableBool(js);
            } else if ("compatGlycin".equals(k)) {
                spec.compatGlycin = readNullableBool(js);
            } else if ("compatSandbox".equals(k)) {
                spec.compatSandbox = readNullableBool(js);
            } else if ("shell".equals(k) && js.peekNonWs() == '"') {
                spec.shell = sanitizeShell(js.readString());
            } else if ("scale120".equals(k)) {
                spec.scale120 = ViewportLayoutLogic.clampScale120((int) js.readLongOrSkip());
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
    }

    private static void readPackages(NixStoreLogic.JsonStream js, List<TemplatePkg> out,
                                     int[] rawCount, boolean official,
                                     Set<String> knownSourceIds) throws IOException {
        js.expect('[');
        Set<String> seen = new HashSet<>();
        while (!js.tryConsume(']')) {
            rawCount[0]++;
            if (js.peekNonWs() == '{' && out.size() < MAX_PRESET_PACKAGES) {
                js.expect('{');
                String sid = NixStoreLogic.DEFAULT_SOURCE_ID;
                String attr = "";
                boolean unfree = false;
                List<String> systems = Collections.emptyList();
                while (!js.tryConsume('}')) {
                    String k = js.readString();
                    js.expect(':');
                    if ("sourceId".equals(k)) {
                        if (js.peekNonWs() == '"') sid = js.readString().trim();
                        else { js.skipValue(0); sid = ""; }
                    } else if ("attr".equals(k) && js.peekNonWs() == '"') {
                        attr = js.readString();
                    } else if ("allowUnfree".equals(k)) {
                        unfree = js.readBooleanOrSkip();
                    } else if ("allowLocalBuild".equals(k)) {
                        js.readBooleanOrSkip(); /* Never trust allowLocalBuild from JSON. */
                    } else if ("systems".equals(k) && js.peekNonWs() == '[') {
                        systems = readSystemsArray(js);
                    } else {
                        js.skipValue(0);
                    }
                    if (!js.tryConsume(',')) { js.expect('}'); break; }
                }
                boolean isBuiltinSid = NixStoreLogic.isBuiltinSourceId(sid);
                boolean allowCustomSid = !official && !isBuiltinSid
                    && knownSourceIds != null && knownSourceIds.contains(sid)
                    && TemplateSourceLogic.isValidPackageSourceId(sid);
                String normAttr = NixStoreLogic.stripSystemAttrPrefix(attr != null ? attr.trim() : "");
                /* SECURITY INVARIANT 1: allowLocalBuild is UNCONDITIONALLY false for non-official catalogs. */
                boolean localBuild = official
                    && NixStoreLogic.ORONIX_PACKAGES_SOURCE_ID.equals(sid)
                    && NixStoreLogic.isTrustedOronixGlueAttr(normAttr);
                if (isBuiltinSid || allowCustomSid) {
                    TemplatePkg pkg = new TemplatePkg(sid, attr, unfree, localBuild, systems, allowCustomSid);
                    if (pkg.isValid() && seen.add(pkg.sourceId + "#" + pkg.attr)) out.add(pkg);
                }
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect(']'); break; }
        }
    }

    private static void readAppOverrides(NixStoreLogic.JsonStream js, TemplateSpec spec,
                                         boolean official) throws IOException {
        Map<String, TemplateAppOverride> out = spec.appOverrides;
        js.expect('{');
        while (!js.tryConsume('}')) {
            String appKey = js.readString().trim();
            js.expect(':');
            if (!appKey.isEmpty() && out.size() < MAX_PRESET_OVERRIDES && js.peekNonWs() == '{') {
                js.expect('{');
                TemplateAppOverride ov = new TemplateAppOverride();
                while (!js.tryConsume('}')) {
                    String fk = js.readString();
                    js.expect(':');
                    if ("extraArgs".equals(fk) && js.peekNonWs() == '"') {
                        String rawArgs = js.readString();
                        ov.extraArgs = official ? rawArgs : sanitizeShortText(rawArgs, 512);
                    } else if ("extraEnv".equals(fk) && js.peekNonWs() == '"') {
                        String rawEnv = js.readString();
                        if (!official) {
                            TemplateSourceLogic.collectDangerousEnvKeys(rawEnv, spec.strippedDangerousEnvKeys);
                            ov.extraEnv = GuestConfigLogic.filterSafeExtraEnv(rawEnv);
                        } else {
                            ov.extraEnv = rawEnv;
                        }
                    } else if ("compatGlycin".equals(fk)) ov.compatGlycin = readNullableBool(js);
                    else if ("compatSandbox".equals(fk)) ov.compatSandbox = readNullableBool(js);
                    else if ("scale120".equals(fk)) ov.scale120 = ViewportLayoutLogic.clampScale120((int) js.readLongOrSkip());
                    else if ("orientation".equals(fk) && js.peekNonWs() == '"') ov.orientation = ViewportLayoutLogic.normalizeOrientation(js.readString());
                    else if ("imeMode".equals(fk) && js.peekNonWs() == '"') ov.imeMode = ImePolicyLogic.normalizeImeModeOverride(js.readString());
                    else if ("disableAutoIme".equals(fk)) ov.disableAutoIme = js.readBooleanOrSkip();
                    else if ("backMode".equals(fk) && js.peekNonWs() == '"') ov.backMode = ViewportLayoutLogic.normalizeBackModeOverride(js.readString());
                    else if ("windowSize".equals(fk) && js.peekNonWs() == '"') ov.windowSize = ViewportLayoutLogic.normalizeWindowSize(js.readString());
                    else if ("recipe".equals(fk) && js.peekNonWs() == '"') ov.recipe = DesktopEntryLogic.normalizeRecipeOverride(js.readString());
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
            if (js.peekNonWs() == '{' && out.size() < MAX_PRESET_CUSTOM_APPS) {
                js.expect('{');
                String key = "", name = "", exec = "", workDir = "";
                boolean terminal = false;
                while (!js.tryConsume('}')) {
                    String fk = js.readString();
                    js.expect(':');
                    if ("key".equals(fk) && js.peekNonWs() == '"') key = sanitizeShortText(js.readString(), 128);
                    else if ("name".equals(fk) && js.peekNonWs() == '"') name = sanitizeShortText(js.readString(), 128);
                    else if ("exec".equals(fk) && js.peekNonWs() == '"') exec = sanitizeShortText(js.readString(), 512);
                    else if ("workDir".equals(fk) && js.peekNonWs() == '"') workDir = sanitizeShortText(js.readString(), 256);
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
